package dev.cppviz;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs lldb with the Python tracer and forwards {@code VIZ } records to a file.
 *
 * <p>Two lldb behaviours drive the watchdog design:
 * <ul>
 *   <li>A crashing program makes lldb stall after the stop, so the driver's
 *       trailing {@code finish()} command never runs. Waiting for a fixed
 *       wall-clock budget would therefore burn the whole budget on every crash.</li>
 *   <li>A healthy program emits a record every few milliseconds.</li>
 * </ul>
 * So the watchdog is an <em>idle</em> timeout: no new record for
 * {@link #IDLE_TIMEOUT_MS} means the engine is stuck. The crash is then
 * recognised from lldb's own stop message in the captured output.
 */
public final class LldbEngine implements TraceEngine {

    private static final long IDLE_TIMEOUT_MS = 5_000;
    // Cold start: Defender scans lldb.exe on first launch, which used to
    // exceed IDLE_TIMEOUT_MS and turn a healthy start into a false crash.
    private static final long FIRST_RECORD_TIMEOUT_MS = 20_000;
    private static final int TAIL_LINES = 40;

    /**
     * Traces currently in flight, mapped to the binary lldb is debugging.
     *
     * <p>Without this, quitting the app (or Ctrl-C on the dev server) leaves
     * lldb and its inferior running: the JVM dies, nothing reaps the child,
     * and an infinite-loop program keeps a core pegged forever.  See
     * {@code PITFALLS.md} K5.
     */
    private static final Map<Process, Path> LIVE = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LIVE.forEach((process, exe) -> killTree(process, exe));
            LIVE.clear();
        }, "trace-shutdown"));
    }

    private final Path tracerScript;

    public LldbEngine(Path tracerScript) {
        this.tracerScript = tracerScript.toAbsolutePath();
    }

    @Override
    public String name() {
        return "lldb";
    }

    @Override
    public Result trace(Path exe, Path source, Path stdinFile, Path traceOut,
                        int maxSteps, int timeoutSeconds) throws Exception {
        Path programOut = traceOut.resolveSibling(traceOut.getFileName() + ".program.txt");

        String lldb = Toolchain.lldb();
        if (lldb == null) {
            return new Result(0, "error", false, -1, Toolchain.lldbHint());
        }

        // lldb 的 `command script import` 在 Windows 上吃不下带空格的绝对路径
        // （加引号也没用：整条命令仍会按空格被拆碎，报 "'Guan\.cppviz\tracer.py' does not exist"）。
        // 打包版把 tracer 放在 %USERPROFILE%\.cppviz 下，用户名带空格是常态，所以把
        // tracer 复制进本次运行目录，用相对文件名导入 —— 运行目录带空格没关系，
        // 那是 argv，不参与 lldb 的命令行解析。
        String importArg = "\"" + Toolchain.commandPath(tracerScript) + "\"";
        try {
            Path local = exe.getParent().resolve("tracer.py");
            Files.copy(tracerScript, local, StandardCopyOption.REPLACE_EXISTING);
            importArg = local.getFileName().toString();
        } catch (IOException ignored) {
            // 复制失败才退回绝对路径（路径不含空格时仍然可用）
        }

        List<String> cmd = List.of(
                lldb, "-b",
                "-o", "settings set target.output-path " + Toolchain.commandPath(programOut),
                "-o", "command script import " + importArg,
                "-o", "script import tracer; tracer.bootstrap()",
                "-o", "run",
                "-o", "script import tracer; tracer.finish()",
                "--", exe.toString());

        ProcessBuilder builder = new ProcessBuilder(cmd)
                .directory(exe.getParent().toFile())
                .redirectErrorStream(true);
        builder.environment().put("LC_ALL", "C");
        Toolchain.applyEnv(builder.environment());
        builder.environment().put("VIZ_SRC", source.toAbsolutePath().toString());
        builder.environment().put("VIZ_MAX_STEPS", String.valueOf(maxSteps));
        builder.environment().put("VIZ_OUT", programOut.toString());
        if (stdinFile != null) {
            builder.environment().put("VIZ_STDIN", stdinFile.toAbsolutePath().toString());
        }

        Process process = builder.start();
        LIVE.put(process, exe);
        AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
        // Until the first VIZ record lands we are still paying lldb's cold start,
        // so the idle budget starts out much wider than the steady-state one.
        AtomicBoolean sawRecord = new AtomicBoolean(false);
        AtomicBoolean idleKilled = new AtomicBoolean(false);
        long hardDeadline = System.currentTimeMillis() + timeoutSeconds * 1000L;

        Thread watchdog = new Thread(() -> {
            while (process.isAlive()) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException interrupted) {
                    return;
                }
                long now = System.currentTimeMillis();
                long budget = sawRecord.get() ? IDLE_TIMEOUT_MS : FIRST_RECORD_TIMEOUT_MS;
                boolean idle = now - lastActivity.get() > budget;
                if (idle || now > hardDeadline) {
                    idleKilled.set(true);
                    killTree(process, exe);
                    return;
                }
            }
        }, "trace-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        int steps = 0;
        String reason = "ok";
        int exitCode = -1;
        String error = null;
        Deque<String> tail = new ArrayDeque<>();
        boolean crashSeen = false;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
             Writer out = Files.newBufferedWriter(traceOut, StandardCharsets.UTF_8)) {

            String line;
            while ((line = reader.readLine()) != null) {
                lastActivity.set(System.currentTimeMillis());

                if (!line.startsWith("VIZ ")) {
                    // Keep a short tail of lldb's own output: it is how a crash
                    // is told apart from a plain hang. React immediately when
                    // the stop reason is a fatal signal, instead of idling out.
                    tail.addLast(line);
                    if (tail.size() > TAIL_LINES) {
                        tail.removeFirst();
                    }
                    if (looksLikeCrash(line)) {
                        crashSeen = true;
                        killTree(process, exe);
                        break;
                    }
                    continue;
                }

                String payload = line.substring(4);
                sawRecord.set(true);
                out.write(payload);
                out.write('\n');

                if (payload.contains("\"t\": \"step\"")) {
                    steps++;
                } else if (payload.contains("\"t\": \"end\"")) {
                    // Trust the record count over the engine's own tally.
                    int declared = intField(payload, "steps", steps);
                    steps = Math.max(steps, declared);
                    reason = textField(payload, "reason", reason);
                    exitCode = intField(payload, "exit", exitCode);
                    lastActivity.set(Long.MAX_VALUE / 2);
                } else if (payload.contains("\"t\": \"meta\"") && payload.contains("\"error\"")) {
                    error = payload;
                }
            }
        } finally {
            LIVE.remove(process);
            killTree(process, exe);
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                // lldb ignored SIGKILL (rare) — try the tree once more so the
                // inferior cannot survive its parent.
                killTree(process, exe);
            }
        }

        if (crashSeen || looksLikeCrash(String.join("\n", tail))) {
            return new Result(steps, "crash", false, exitCode, null);
        }
        if (error != null) {
            return new Result(steps, "error", false, exitCode, error);
        }
        if (idleKilled.get()) {
            return new Result(steps, "timeout", true, exitCode, null);
        }
        return new Result(steps, reason, false, exitCode, null);
    }

    private static boolean looksLikeCrash(String text) {
        return text.contains("EXC_BAD_ACCESS")
                || text.contains("EXC_BAD_INSTRUCTION")
                || text.contains("EXC_ARITHMETIC")
                || text.contains("SIGSEGV")
                || text.contains("SIGBUS")
                || text.contains("SIGFPE")
                || text.contains("SIGABRT")
                || text.contains("0xc0000005")   // 越界 / 空指针
                || text.contains("0xc000001d")   // 非法指令
                || text.contains("0xc0000094")   // 整数除零
                || text.contains("0xc0000096")   // 特权指令
                || text.contains("0xc00000fd")   // 栈溢出
                || text.contains("0xc0000374")   // 堆破坏
                || text.contains("0xc0000409");  // 栈缓冲溢出
    }

    private static void killTree(Process process, Path exe) {
        if (process == null) {
            return;
        }
        // Snapshot first: descendants() is a lazy walk over a live tree, and
        // killing members while walking can skip the ones behind them.
        List<ProcessHandle> tree = new ArrayList<>();
        try {
            process.descendants().forEach(tree::add);
        } catch (RuntimeException ignored) {
            // The process died mid-walk; the parent kill below still runs.
        }
        for (int i = tree.size() - 1; i >= 0; i--) {
            tree.get(i).destroyForcibly();
        }
        process.destroyForcibly();
        killRunBinary(exe);
    }

    /**
     * Kills anything still running the compiled program of this run.
     *
     * <p>This is the case that actually leaked: lldb dies first, the inferior
     * is re-parented to launchd, and {@code descendants()} of a dead process
     * is empty — so the tree walk alone cannot reach it.  The executable path
     * is unique per run ({@code ~/.cppviz/runs/<id>/a.out}), so a command-line
     * scan finds the orphan even after its parent is gone.  Returns without
     * sleeping when there is nothing to do, so a clean run pays microseconds
     * rather than a fixed delay.
     */
    private static void killRunBinary(Path exe) {
        if (exe == null) {
            return;
        }
        String needle = exe.toAbsolutePath().toString();
        for (int pass = 0; pass < 2; pass++) {
            boolean found = false;
            try {
                for (ProcessHandle handle : (Iterable<ProcessHandle>) ProcessHandle.allProcesses()::iterator) {
                    if (handle.info().commandLine().orElse("").contains(needle)) {
                        handle.destroyForcibly();
                        found = true;
                    }
                }
            } catch (RuntimeException inaccessible) {
                return;
            }
            if (!found) {
                return;
            }
            try {
                Thread.sleep(80);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static int intField(String payload, String field, int fallback) {
        var matcher = java.util.regex.Pattern
                .compile("\"" + field + "\":\\s*(-?\\d+)").matcher(payload);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : fallback;
    }

    private static String textField(String payload, String field, String fallback) {
        var matcher = java.util.regex.Pattern
                .compile("\"" + field + "\":\\s*\"([^\"]*)\"").matcher(payload);
        return matcher.find() ? matcher.group(1) : fallback;
    }
}
