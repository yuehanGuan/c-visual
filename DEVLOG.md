# DEVLOG · C/C++ 代码可视化

> **单一指挥文件。新会话只读本文件就能接手，不需要聊天历史。**
> 历史日志在 `logs/`，坑的全文在 `docs/PITFALLS.md`，数据契约在 `docs/TRACE_SCHEMA.md`。

- 项目根：`cppviz/`
- 版本：v2.7.2（2026-12-03，修 lldb/inferior 进程泄漏 + 发布 v1.1.3）
- 最后验证：`./smoke.sh` → **PASS**（2026-12-03 00:40，含新增 K5 残留回归项）

---

## 0. 角色与派单规矩（AI 必读，违反就是白干）

### 0.1 你的角色
**你是架构师 + 验收者，不写项目代码。** 所有代码由 openclaw 执行：

```bash
export PATH="$HOME/.npm-global/bin:$PATH"
openclaw agent --agent main --session-key <唯一名字> --thinking off \
  --message-file orders/<单子>.md --timeout 600 > out/oc-<名字>.log 2>&1
```

写完代码后**你必须自己验收**（跑命令、量 DOM、截图），不能相信 agent 的自我汇报。

### 0.2 派单五条硬规矩（从 30+ 次失败里换来的）

| # | 规矩 | 不遵守的后果 |
|---|---|---|
| 1 | **必须带 `--thinking off`** | 默认思考吃掉 8192 输出预算 → `content=[]` 整轮作废 |
| 2 | **单 ≤ 2–3 个文件** | 超出必撞输出上限 |
| 3 | **单条工具调用 ≤ 40 行**，禁止"一次写完整个文件" | 同上 |
| 4 | **派单前 `pkill -9 -f "openclaw agent"`** | 残留进程占住会话 → 新单直接 `aborted` |
| 5 | **不让 agent 自己验证**；验收命令由你在派单后自己跑 | 它跑会卡死的测试会把整轮拖死 |

### 0.3 派单写法
- 把已知事实**直接写进单子**（例如"`fn` 形如 `fib(int)`"），**禁止让它去探索**——探索会吃光输出预算。
- 给它**逐次工具调用的清单**（"第 1 次调用做 X，第 2 次做 Y"）。
- 极度复杂时压到极限写法："**只做 2 处 edit、不许读文件、不许跑命令**"，这招成功过。
- 模板见 `orders/README.md`。

### 0.4 每轮收工必须回写
1. 本文件 §1（当前状态）
2. 本文件 §7 顶部加一条 ≤5 行日志
3. 发现新坑 → 追加到 `docs/PITFALLS.md`（编号接着 K53 往后编）

---

## 1. 当前状态

- **能用了**：`./run.sh` 启动，浏览器自动打开，输入任意 C++ 代码 → 逐行回放 + 内存图
- **T-1 已完成**：B1/B2 已修；**T-3 完成**；新增 T-3.7 trace 体积治理；T-4 候选见 §5
- **阻塞**：无
- **已知 bug**：0 个（B1/B2/B3 全部修复）
- **环境**：macOS 26.2 arm64｜Apple clang 17｜lldb 17｜JDK 21.0.13（`/opt/homebrew/opt/openjdk@21`）
- **代码规模**：Java 918 行｜前端 2581 行（含 html/css）｜Python（tracer）769 行
- **累计 token**：约 **2.24M 净内容** / 约 6.4M 原始

---

## 2. 项目锚点

### 2.1 一句话
把 C++ 代码一行一行执行给学生看，同时把**栈帧、变量地址、数组/容器内容、指针指向、递归结构**画出来。
目标用户是**初学者**：他们写得出代码，但不知道代码到底做了什么。

### 2.2 技术栈（已定死，不要改）
- 后端：Java 21，**JDK 内置 `com.sun.net.httpserver`**，零第三方依赖，`javac` + `jar`，无 Maven
- 前端：原生 HTML/CSS/ES2020，**零构建、零 CDN**，SVG 画内存图
- tracer：**LLDB 内嵌 Python**（`tracer/tracer.py`），逐行断点导出 JSONL
- 未做打包（用户明确说不用打包）

### 2.3 运行与验证
```bash
cd cppviz
./run.sh          # 构建 + 启动 + 开浏览器，stdout 会打印 VIZ_PORT
./smoke.sh        # 全链路验收，必须 PASS
```

### 2.4 目录
```
src/main/java/dev/cppviz/    Main(路由) Json CompileService TraceEngine LldbEngine RunService
src/main/resources/web/      index.html style.css app.js(播放器) memory.js(SVG内存图)
                             editor.js(代码高亮) views.js(兜底) calltree.js(调用树)
tracer/tracer.py             LLDB 内嵌 Python，逐行断点 → JSONL
docs/TRACE_SCHEMA.md         数据契约（引擎 ↔ UI）
docs/PITFALLS.md             坑 K1–K53
orders/                      派单文件 + README(模板)
samples/                     basic vector recursion compile_error stl qs glob maponly
logs/                        归档日志 + 截图
```

### 2.5 数据流
```
代码 → clang++ -g -O0 → lldb + tracer.py（只给用户自己的 .cpp 下断点）
     → JSONL（meta / step / end）→ Java 落盘 ~/.cppviz/runs/<id>/trace.jsonl
     → 前端 fetch → 按 kind 渲染
```

**四条铁律**
1. **只给用户自己的源文件下断点**，头文件一律不下 → `sort()` 之类自动变成一步，STL 不会烧光步数预算
2. **存语义视图不存内存视图**（`kind:"seq"` + items，不是 `_M_start`）
3. **录制与回放分离**（一次运行一份 trace，前端只播放）
4. **`opaque` 兜底永不崩**，但见 §4-B2 的渲染瑕疵

---

## 3. 已实现（全部经实测验收）

| 能力 | 状态 | 关键证据 |
|---|---|---|
| 标量 / 一维数组 / 二维数组 | ✅ | 数组就地展开成带下标的格子 |
| `vector` | ✅ | 栈上控制块 + 堆上缓冲 + 箭头 + `capacity` 虚线空位 |
| `struct` / `class` | ✅ | `{ v = 3, next = → null }` |
| 指针 / 链表 | ✅ | 栈内指针连到目标行；`new` 出来的 Node/树节点进「堆（数据区）」平铺（`v=2 · next → 0x…`），循环链表按访问集去重 |
| 全局变量 | ✅ | `g_count @ 0x000` 独立地址段；库内部静态量已过滤 |
| `map` | ✅ | `{ apple: 3, banana: 5 }`，**按 key 排序** |
| `set` | ✅ | `{ 1, 2, 3 }`（插入顺序 3,1,2，显示自动有序） |
| `pair` | ✅ | `( 7, 8 )` |
| `queue` / `stack` | ✅ | `[ 1 | 2 | 3 ]` / `[ 10 | 20 ]` |
| 递归栈帧 | ✅ | 多层帧 + 地址随深度递增 |
| 压栈/返回过渡 | ✅ | 新帧淡入（−6px）+ 左侧 accent 条；返回描边淡回 +「返回」标签 |
| 循环折叠 | ✅ | **周期检测**（不是"连续同行"）：40 次循环 84 步 → 1 段「×40」 |
| 变化摘要（diff） | ✅ | 顶部 chip `s: 1 → 3` |
| 堆区平面视图 | ✅ | 每个缓冲一行：`v int[5] · cap 8 · 0x940` + 格子（替换原 sparkline 轨迹） |
| 递归调用树 | ✅ | `main → fib(int) n=4 → n=3 → n=2 → n=1×2` |
| 程序输出 | ✅ | 按步显示已打印部分（每 8 步 flush 一次）；可填「期望输出」自动对比 |
| 编译错误 | ✅ | 行号标红 + 中文提示 |
| 编译超时 | ✅ | 弹窗（10s） |
| TLE / 崩溃 | ✅ | 截断保留 trace 并自动定位最后 200 步（10×）；崩溃行标红 + banner 指明行号 |
| 类型名归一化 | ✅ | `map<string, int>` / `queue<int>` / `set<int>` |

**实测数据**：启动 ~1.6s + **约 3ms/步**；5000 步 ≈ 17s。

---

## 4. bug 账（B1/B2/B3 全部已修）

### B1 · 声明步守卫按 depth 记账，递归下张冠李戴（✅ 已修，T-1）
原报"`_cur_depth` 少了 `global`"只是表层：模块级 `_cur_depth` 恒为 0 确实会让
`_frame_vars` 统一按"深度 0"取 `_prev_vars`，但补上 `global` 也**不能**修好——真正
的根因是**守卫表按帧序号 depth 记账**，而递归压栈时所有旧帧的 depth 都会 +1：
新帧继承父帧的"已见变量"集合 → 守卫被跳过，未构造的 `std::map` 被当已构造读
（实测幽灵 `size: 1876945921` 的假元素），父帧反而误显示"声明中"。
修法（`tracer/tracer.py`）：`_frame_key()` 用 `frame.GetCFA()`（canonical frame address）作键；
`_dump_frames` 收尾删掉本步已不在栈上的键 → 返回后复用同一栈地址的新调用从空集开始。
派单与验收：`orders/T1-b1-frame-guard.md` → `orders/T1b-frame-key-cfa.md`（GetFP 在叶子函数里会撞车，已改 GetCFA）。

### B2 · opaque 节点 value 是空串（✅ 已修，真因是 stdout 编码）
现象：守卫产出的 `"value": "（声明中，下一步展开）"` 到 trace 里变成 `""`。
真因：**不是守卫的问题**。Java 的 `LldbEngine` 起 lldb 时设了 `LC_ALL=C`，
LLDB 内嵌 Python 的 `sys.stdout` 于是变成 **US-ASCII + errors="ignore"**；
`_emit` 里 `json.dumps(..., ensure_ascii=False)` 输出的中文被**静默丢弃**
（不是替换成 `?`，是直接消失），JSON 仍是合法的空串。
复现：同一个 tracer，`LC_ALL=C lldb ...` 出空串，去掉 `LC_ALL=C` 就正常。
修法：把整行编码成 UTF-8 写 `sys.stdout.buffer`，异常时退回 `ensure_ascii=True`。

### B3 · 断点路径：realpath 反而让 `/tmp` 源码断点全失效（✅ 已修，T-4.3）
原 `bootstrap()` 直接用 `os.path.realpath(VIZ_SRC)`，`/tmp/xxx.cpp` 被换成
`/private/tmp/xxx.cpp`，而二进制调试信息里是 `/tmp/xxx.cpp` → **断点 0 个、0 步**。
修法：保留 `raw_src = abspath(...)`，建断点时先试 `abspath`、`placed == 0` 再试 `realpath`，
meta 里记 `srcUsed` 便于排查。实测 `/tmp` 源码：断点 4、步数 4。
（K30 的旧结论"用 realpath"正是这个坑的来源，已改写。）

---

## 5. 下一步（按顺序，一单一件事）

### T-13 修复 lldb 残留 inferior ✅ 已完成（2026-12-03，v1.1.3）
- **现象**：机器上一个 `a.out` 连续 7 天 14 小时打满一个核，父进程已是 launchd（K5 的活样本）。
  用户温度常年 78°C、热点 95°C（MacBook Air，无风扇）。
- **真因**：旧 `killTree` 只做 `process.descendants().forEach(destroyForcibly)`。
  一是这个流是惰性遍历，边杀边遍历会漏；二是**父进程（lldb）先死时 `descendants()` 直接为空**，
  已被 launchd 收养的 inferior 永远够不着。而 Java 进程退出时不会回收子进程，关掉应用就漏一个。
- **修法**（`LldbEngine`）：
  1. 先把 `descendants()` 收进 `List` 快照，倒序（深的先杀）再杀父进程；
  2. 按本次运行的 exe 路径（`~/.cppviz/runs/<id>/a.out`，每次唯一）扫描 `allProcesses()`
     兜底，专门抓"父进程已死、被 launchd 收养"的孤儿；无匹配时立即返回，干净运行不多花时间；
  3. 新增 JVM shutdown hook，持 `LIVE` 表跟踪在跑的 lldb，关应用/Ctrl-C 时先杀树再退出。
- **复现与验收**：
  - 旧版：追踪中 `kill -TERM` 服务端 → 残留 `lldb` + `a.out` 两个进程（实测）
  - 新版：同样操作 → 残留 0
  - `smoke.sh` 新增回归项「no leaked lldb/inferior after truncation」，全量 **PASS**
- **发布**：v1.1.3（附带 `PITFALLS.md` K5 的修法登记）

### T-1 修 B1 ✅ 已完成（2026-11-24）
- 真根因不是"少个 global"：守卫表按帧序号 depth 记账，递归压栈时旧帧 depth 全部 +1，
  新帧继承父帧"已见集合"→ 未构造容器被当已构造读（幽灵 map `size: 1876945921`），父帧误显"声明中"
- 修法：`_frame_key`（GetCFA）+ `_dump_frames` 收尾清理已出栈的键
- 顺带确认 B2 同源已修（见 §4），T-2 不需要了
- 验收：`./smoke.sh` PASS；递归+map 专项 18 步无幽灵 size；`tests/calltree_trace_test.js` PASS

### T-2 ~~若 B2 仍在，专项排查~~ ✅ 已取消
B2 真因已定位（`LC_ALL=C` → 内嵌 Python 丢弃非 ASCII，见 §4），无需包装器。

### T-3.7 trace 体积治理 ✅ 已完成（2026-11-24）
- 触发：`int a[2000]` + 300 步的 trace 有 **5.0 MB**（每节点 2000 个元素），画布还会画 2000 个格子
- tracer：数组/二维数组/vector/deque 每节点最多 200 项、二维每行最多 50 列、string 最多 200 字符；
  `size` 仍是真实长度，超限节点带 `truncated: true` → 同用例 trace **5.0 MB → 597 KB**
- 画布：单元格上限按可用宽度算（640px 容器约 11 个），不再画出屏幕
- 验收：`smoke.sh` PASS（23:04）；无头浏览器 `.cell` 11 个、SVG 宽 595

### 使用文档（2026-11-25）
- 新增 `docs/manual.md`（185 行）：安装/界面/快速上手/功能详解/快捷键/支持写法/FAQ/隐私
- README 加手册入口 + 「快速上手（5 步）」；截图 `docs/images/overview.png`
- 手册内容按真实 UI 核对：←/→/空格/Tab 快捷键、折叠、期望输出、历史/导出、上限（32 帧/64 堆对象）

### 发布 v1.0.0（2026-11-25）
- GitHub：https://github.com/yuehanGuan/c-visual （public，MIT）
- Release：https://github.com/yuehanGuan/c-visual/releases/tag/v1.0.0
  - `c-visual-1.0.0.dmg`（57M，已从 Release 下载并挂载实测：页面标题/运行正常）
  - `c-visual-windows.zip`（53M，CI 构建通过；Windows 运行时未真机验证）
- CI：`.github/workflows/release.yml` 绿灯（macOS dmg + Windows zip + Release 自动挂载）
- 修过：macos-14 label → macos-latest；jar 文件名去中文（Windows jar 工具崩）；Windows 应用名改 ASCII（jpackage 拒绝中文）

### P 打包（2026-11-25，用户："做 windows 和 mac 双版本的包，上架 github"）
- 应用改名 **c可视**（网页标题/品牌、.app 名）；发布文件名用 ASCII：`c-visual-<ver>.dmg`、`c-visual-windows.zip`
- tracer 打进 jar，启动时从 classpath 解到 `~/.cppviz/tracer.py`；`a.exe`（Windows）+ lldb `-o` 路径加引号
- `package.sh`（jpackage app-image + dmg）已在本机产出并实测：`dist/out/c可视.app`（161M，任意目录可启动）、`c-visual-1.0.0.dmg`（55M）
- `package.ps1`（Windows app-image + zip）与 `.github/workflows/release.yml`（push `v*` 自动构建两端并挂 Release）已就绪，Windows 运行时未在真机验证
- 仓库仍无 remote，`gh` 未登录 → 上架待用户提供 GitHub 授权/仓库

### T-12 P1 全部完成（2026-11-25）
1. **历史运行列表** ✅
   - 后端：每次运行写 `meta.txt`（created/steps/outcome/truncated/lines），
     `GET /api/runs` 列表（含主代码首行预览）、`GET /api/runs/<id>`（代码 + 输出）
   - 前端：左栏「历史运行」折叠面板，展开时拉列表；点一条 → 载入代码 + trace + 输出并回放
   - 验收：27 条历史、点开状态"已载入历史"、步数/代码/输出都对
2. **代码持久化 + 导出** ✅
   - 编辑器内容存 `cppviz.code`（输入防抖 500ms、运行前也存），刷新自动恢复（深链示例优先）
   - 工具条「导出」：下载当前 trace 的 `trace.jsonl`
   - 验收：刷新后代码恢复；导出后状态栏显示 `已导出 <id>.jsonl`
3. **输出按步显示** ✅
   - tracer 每 8 步 `fflush((void*)0)`（`setvbuf(stdout)` 在 lldb 表达式里不可用——`stdout/cstdio` 未声明），
     每步带 `out` 字节数；前端按字节截取输出前缀，最后一步显示完整输出
   - 代价：深递归 2002 步 17.6s → 20.8s（仍 < 30s 超时）
   - 验收：5 行输出在第 8 步显示前 3 行、最后一步显示全部；旧 trace 无 `out` 字段时保持原行为

### T-11 P0-2 / P0-3 ✅ 已完成（2026-11-25）
- **崩溃行标红**：crash 时把最后一步的行传给 `CppEditor.setErrorLines`，banner 改成
  「崩溃发生在第 N 行附近（已标红）」
- **深栈截断提示**：`_dump_frames` 返回 `framesTruncated`（走到 32 帧上限且未遇到栈底），
  step 带标记，记忆图标题右侧显示「仅显示最近 32 层」
- **期望输出对比**：输入面板下加「期望输出（可选）」，运行后「程序输出」标题右侧显示
  `✓ 输出一致` 或 `✗ 第 N 行不一致（少/多 X 行）`；内容存 localStorage，切示例时带默认值
  （「读入求和」自带 `6`）

### T-10 P0-1 堆对象可视化 ✅ 已完成（2026-11-25）
- 起因：链表程序 `new` 出来的 3 个 Node 在 trace 里 **0 个堆块**，`head` 指向的地址界面不存在
- tracer：从"用户指针变量 + 记录的指针字段"出发，沿指针走（`_expand_heap`，上限 64 节点 +
  访问集去重，循环链表会停），把用户 struct/class 作为 `kind:"record"` 堆块写进 `step.heap`
- 前端：堆面板渲染记录块 `head Node · 0x… · 2 字段` / `v=2 · next → 0x…`；地址不再截短；
  超过 64 个显示"（只显示前 64 个堆对象）"；指针指向堆对象时不再画 `?` miss
- 验收：3 节点链表 / 5 节点二叉树 / 循环链表（2 块不重复）/ 200 节点链表（64 块 + 提示，2.9s）

### T-9 洛谷风格压测（2026-11-25，用户要求"用大量竞赛题测有没有 bug"）
- 25 题语料（A+B、排序、背包、八皇后、迷宫、BFS、并查集、堆、KMP、高精、map、二维 vector、
  string、EOF、T 组数据、C++17、深递归、大数组、死循环…），逐题比对原生输出：**23/25 一致**
- 修 **B4：深递归每步全栈展开** —— `_dump_frames` 调 `thread.GetNumFrames()` 会把整条栈
  展开一遍；`f(2000)` 48.5s → 25.5s；配合帧上限 64→32 → **17.6s / 8.1MB**（原 30s 超时只到 1459 步）
- 修 **B5：全局变量在每一层帧重复** —— 八皇后 `a/b/c/d` 全局数组 × 8 层帧 ≈ 960 项/步；
  改为只在最内层帧带 statics：n=6 用例 **3.6MB/7.7s → 0.9MB/3.4s**，n=8 从 30s 超时变为按预算截断
- 已知限制（非 bug）：① 整段程序写一行时行断点只触发一次（K17），死循环会走 idle 超时；
  ② 截断/超时时程序 stdout 缓冲未刷出，输出面板为空（K46）

### T-8.1 深栈布局 + 记忆视图缩放（2026-11-25，用户反馈"栈深了图特别小"）
- 真因不是"图变小"，而是**被挤没**：42 层递归时调用树长到 840px，把记忆区挤到 24px；
  SVG 作为 flex 子项又被 `flex-shrink` 压到 **高度 0**
- 修：`.frames { min-height: 220px }`、`.frames .mem { flex: 0 0 auto }`、
  `#calltree { max-height: 180px; overflow: auto }` → 实测 42 层时记忆区 249px、SVG 3310px 可滚动
- 新增缩放：面板头 `− 100% ＋`，100–200%（步进 25），缩放 SVG 视口（viewBox 不变），
  localStorage 持久化；实测 125% → 4138px、150% → 4965px，刷新后仍保留

### T-7.1 输入数据入口（2026-11-25，用户反馈"竞赛有输入，现在做不到"）
- 实测 scanf / cin 读 stdin 本来就通（输入 `3 / 1 2 3` → 输出 6），问题在"入口太隐蔽 + 没有读输入的示例"
- stdin 面板默认展开、改名「输入数据（stdin）」；新增示例「读入求和」，选中即填入 `3 / 1 2 3`
- 深链 `#sample=sum` 同样会填默认输入（`SAMPLE_STDIN` 表）

### T-6 布局调整（2026-11-25，用户反馈"轨迹没用，砍掉换堆数据平铺"）
1. **砍掉轨迹面板** ✅ 已完成
   - `timeline.js` 删除（171 行），`index.html` 移除脚本与 `#timeline`
   - 原区域改为「堆（数据区）」面板：每个堆缓冲一行
     `v  int[5] · cap 8 · 0x940` + 整行格子（复用 `renderCells`，含 capacity 虚位与变化高亮）
   - 变量名靠 `dataAddr` 反查，代替原来的长箭头；栈画布只画帧与指针箭头
   - 验收：递归示例显示"（当前没有堆数据）"；vector 第 4/12 步分别 1 行 1 格 / 1 行 5 格

### T-5.2 vector 堆块箭头压字 ✅ 已完成（用户反馈"vector 压栈那块还是有点问题"）
- 箭头尖原本落在"最后一格右边缘"，9px 箭头盖住格子文字（`10`→`1`、`20`→`2`）
  → 终点右移 14px 并夹在画布内
- 箭头起点与右对齐的地址文字同 x（`cardW - 26`）→ 线直接压在 `0xc00` 上
  → 起点移到卡片边框 `cardW - 14`
- 曲线控制点原本 `dir * 16`（目标在左时先往左拐）→ 改为两端都朝右出、右侧进块
- 验收：`0xcd0` 文字右端 525、箭头起点 537（12px 间隙）；格子 `10`/`20` 完整可见

### T-5 动画视觉（2026-11-24，用户反馈"太粗糙/要更平面化"）
1. **压栈/返回动画平面化** ✅ 已完成（T-5.1）
   - 入场位移 −14px → −6px、`cubic-bezier(.2,.7,.3,1)`；新增左侧 3px accent 强调条（从上方长出）
   - 返回：去掉绿色发光描边，改 accent 描边 + 轻微底色淡回（0.38s）
   - 帧头加方向标签：`压栈 · 栈深 0` / `返回 · 栈深 0`
   - 验收：无头 Chrome 冻结 40/120/80ms 中间态；真应用 DOM 里 `.frame-accent`=1、标签正确

### T-4 健壮性（M3 遗留）
1. **程序输出与时间轴对齐** ❌ 阻塞（2026-11-24 实测）
   - tracer 每步读 `target.output-path` 文件大小：**5 步全程 0 字节**，程序退出才写入 10 字节
   - 原因：stdout 重定向到文件是**全缓冲**，`printf` 在缓冲区里直到 fflush/exit
   - 可行但高风险的方向：在 lldb 里对 inferior 调 `setvbuf(stdout, 0, _IONBF, 0)`，或走 pty；
     两条都会碰"在停止的进程里调函数"，暂不做
2. **深递归/栈溢出提示** ✅ 已完成（2026-11-24，T-4.2）
   - 最后一帧栈 ≥16 层且 ≥80% 同名函数时，在超时/崩溃 banner 后补
     " 栈上至少有 64 层 deep(int)，看起来是递归太深 / 栈溢出。"
   - 实测：`char buf[1<<16]` 无限递归 → `runtime_timeout` + 64 层 deep(int) → 提示正确；
     空指针崩溃（帧数少）不触发，仍是通用文案
3. **B3 `realpath`** ✅ 已完成（2026-11-24，T-4.3）
   - 建断点先试 `abspath`，`placed == 0` 再试 `realpath`；meta 增加 `srcUsed`
   - 实测 `/tmp/b3/src.cpp`（调试信息写的是 `/tmp` 形式）：断点 4、4 步；普通路径不受影响

### T-3.8 单步按钮可读 + 0.25× ✅ 已完成（2026-11-24，用户反馈）
- `◀` / `▶` 两个裸三角和「播放」太像 → 改成「◀ 上一步 / 下一步 ▶」，`white-space: nowrap`
- 速度新增 0.25×（1800ms/步），配合 220ms 的压栈动画能看清
- 实测：连点 3 次下一步 → idx 1→4；0.25× 播放 1.8s 才前进 1 步

### T-3 优化候选（按价值排序）
1. **指针箭头视觉增强** ✅ 已完成（2026-11-24，T-3.1）
   - `stroke-width` 1.5→2.4、opacity .85→.95、marker 7→9px、青/紫提亮、标签加暗色描边
   - 曲线外扩 `R+14`→`R+24`，44px 边距里不再像小钩子
   - 新增内置示例「指针 swap」（`app.js` SAMPLES + 下拉项，8 步）：两条跨帧箭头，实测 `ptrDrawn=2 / ptrMiss=0`
   - 验收：无头 Chrome 截图 + DOM 指标（stroke 2.4px / marker 9 / drawn 2）+ `smoke.sh` PASS
2. **`}` 行高亮** ✅ 已完成（2026-11-24，T-3.2）
   - `editor.js` 新增 `describeBraces()`：大括号栈 + 构造识别（for/while/do/if/else/switch/struct/class/namespace/函数）
   - 播放时显示 `← for 循环（第 6 行）` 这类归属提示；只对"整行只有 `}`/`};`"生效
   - 扫描前剥掉字符串/字符字面量与 `//`、`/* */` 注释，`printf("}")` 不会打乱栈
   - 新增 `tests/brace_hint_test.js`（10 组用例）并接入 `smoke.sh`；无头浏览器实测第 8 行提示
3. **压栈动画** ✅ 已完成（2026-11-24，T-3.3）
   - 帧数变多（压栈）：新的最内层帧 `.frame-in` 从上方 14px 滑入 + 淡入（220ms）
   - 帧数变少（返回）：回到的那一帧 `.frame-return` 边框绿色脉冲（400ms）
   - 只在帧数变化的那步触发；首帧不动画；`prefers-reduced-motion` 下关闭
   - SVG 根加 `data-frame-anim="in|return|none"` 便于验收；实测 push/pop/同帧数三态正确
4. **`~/.cppviz/runs/` 清理策略** ✅ 已完成（2026-11-24，T-3.4）
   - 新增 `POST /api/runs/clear` → `{"cleared": N}`，与 `run()` 共用锁（清空时不会正好在跑）
   - 工具条「清空历史」按钮 + 复用 dialog 做二次确认（新增「取消」，确定后显示"已清空 N 份历史"）
   - 实测：30 份 → 清空后 0 份；旧 traceId 返回 404；清空后再次运行正常
5. **stdin 多组测试数据** ✅ 已完成（2026-11-24，T-3.5，对齐 M3「切换数据集重跑」）
   - stdin 面板加切换条：「测试数据 1..N」下拉 + ＋新建 + 删除（只剩一组时删除禁用）
   - 每组内容存 localStorage（`cppviz.stdinSets`），切换/刷新不丢；输入 250ms 防抖暂存
   - 运行前强制暂存当前组；实测：组1「1 2」→ 输出 3，切到组2「10 20」→ 输出 30，刷新后两组仍在
6. **TLE 回放最后 200 步** ✅ 已完成（2026-11-24，T-3.6）
   - 截断运行时自动跳到「总步数 − 200」，速度切 10×（45ms/步），banner 说明
   - 正常仍从第 1 步开始；实测 450 步截断 → 落在 idx 250、速度 45ms
   - 注意：10× 是全局速度选择，截断后再跑正常程序仍沿用（用户可手动改回）

---

## 6. 关键决策（已定，不再讨论）

| # | 决策 | 结论 |
|---|---|---|
| D1 | 默认步数预算 | 5000（UI 可调，上限 20000） |
| D2 | 语法高亮 | 自写正则，不引 CodeMirror |
| D3 | 编辑器 | 两态切换（编辑=textarea / 回放=高亮 div），不做覆盖层 |
| D5 | 界面语言 | 中文；**不做内嵌浏览器窗口**，用系统浏览器 |
| D6 | 构建 | 无 Maven/Gradle，`javac` + `build.sh` |
| D7 | 调试器 | macOS 用 LLDB（gdb 在 macOS 要 codesign） |
| D8 | 内存图 | SVG，不是 Canvas |
| D10 | 请求体 | `application/x-www-form-urlencoded`；Json 只做序列化，不写解析器 |
| D12 | 不做打包 | 用户明确要求（2026-11-24） |
| D13 | 容器展开 | 必须靠"**声明步不读守卫**"（K31），否则未构造的 `std::map` 会让 formatter 死循环 |

---

## 7. 进度日志（倒序，每条 ≤5 行）

### 2026-11-25 · P-7 打包版 0 步（v2.7.1）
- 现象：打包版跑任何正常程序都 `steps=0 / outcome=crash / 退出码 -1`，源码运行正常。
- 真因：打包版把 tracer 解到 `%USERPROFILE%\.cppviz\tracer.py`；用户名带空格时
  lldb 的 `command script import <绝对路径>` 会被按空格拆碎（`'Guan\.cppviz\tracer.py' does not exist`），
  引号与正斜杠都救不了。源码运行永远走 `./tracer/tracer.py`（无空格），所以测试全绿、用户全红。
- 修法：`LldbEngine` 把 tracer 复制到本次运行目录，用相对文件名导入（`command script import tracer.py`）。
- 验收：`verify-win.ps1` 新增 "CASE packaged-like（tracer 路径带空格）"，旧代码 FAIL / 新代码 PASS；
  打包 zip 从无 tracer 的目录启动，`ok / 5 步 / 输出正确`。

### 2026-11-25 · P-6 Windows 真机修复（v2.7.0）
- 从源码复现：`LldbEngine` 的 `settings set target.output-path "…"` 在带空格路径上被 lldb 拆碎
  （`error: 'test\...' does not exist`，0 条 VIZ）；去掉引号即正常，而 `command script import` 反过来必须带引号。
- Windows lldb 把 CRT 全局（`$xdatasym`/`GS_ContextRecord`/`module_names`）当帧变量（5 步 217KB）；
  改为局部/全局分取 + 全局按"名字是否出现在用户源码"过滤 → 351 B/步，用户全局 `g` 仍保留。
- 崩溃识别补 7 个 SEH 码；新增 `Toolchain`（`CPVIZ_*` → PATH → 常见目录，注入 lldb/python310 目录）；
  首条记录前看门狗 5s→20s（Defender 首扫 lldb.exe 曾误判 crash）。
- 验收：`tools/verify-win.ps1` ALL PASS；`package.ps1` + JDK 21.0.13 打出的 zip 真机跑通。
- 坑：`settings set` 与 `command script import` 的引号要求相反；Windows 上所有全局的 decl 都无效。

### 2026-11-25 · T-12 P1 完成（v2.6.0）
- 历史列表（meta.txt + /api/runs + 点开回放）、代码持久化、导出 trace
- 输出按步：每 8 步 fflush，step 带 out 字节数，前端按前缀显示（深递归 +3s）
- 验收：27 条历史可回放、刷新恢复代码、导出成功、输出逐步出现；smoke PASS（10:58）

### 2026-11-25 · T-11 P0 收尾（v2.5.1）
- 崩溃行标红 + banner 指明行号；深栈标题显示「仅显示最近 32 层」
- 期望输出对比：✓ 一致 / ✗ 第 N 行不一致（少/多 X 行），存 localStorage，样例自带
- 验收：崩溃用例 errline=1、f(2000) 截断提示、样例匹配/不匹配状态都对；smoke PASS（10:46）

### 2026-11-25 · T-10 堆对象可视化（v2.5.0）
- 指针沿链走：`new` 的 Node/树节点进 trace（`kind:"record"`，上限 64、带访问集防环）
- 堆面板显示 `v=2 · next → 0x…`、全地址、超限提示；指针指向堆对象不再标 `?`
- 验收：链表 3/二叉树 5/循环链表 2/200 节点 64 块+提示（2.9s）

### 2026-11-25 · T-9 洛谷风格 25 题压测（v2.4.1）
- 语料 25 题，逐题比对原生输出：23 一致，2 为按设计截断（单行死循环、八皇后 n=8 超 5000 步）
- 修 B4 全栈展开（f(2000) 48.5s→17.6s）、B5 全局变量每帧重复（八皇后 n=6 3.6MB→0.9MB）
- 测试集与跑法见 tests/luogu/；已知限制：单行循环、截断时输出丢失

### 2026-11-25 · T-8.1 深栈布局 + 缩放（v2.4.0）
- 真因：深递归时调用树把记忆区挤到 24px，SVG 被 flex-shrink 压成 0 高 → 布局修正
- 记忆视图缩放 `− 100% ＋`（100–200%），SVG 视口缩放、localStorage 记忆
- 实测 42 层：记忆区 249px、SVG 3310px 可滚；125%/150% → 4138/4965px；smoke PASS（09:07）

### 2026-11-25 · T-7.1 输入入口 + 读入求和示例（v2.3.1）
- stdin 面板默认展开、改名「输入数据（stdin）」；示例「读入求和」自带 `3 / 1 2 3`
- 深链 `#sample=sum` 也会填输入；实测选中后运行 → 18 步、输出 6
- smoke PASS（09:00）

### 2026-11-25 · T-6 砍轨迹、改堆区平面视图（v2.3.0）
- 删除 timeline.js（171 行）与 `.timeline` 样式；原位置换成「堆（数据区）」面板
- 每个堆缓冲一行：变量名 + 类型/数量/容量/地址 + 整行格子；栈画布不再画堆块与长箭头
- 验收：vector 第 4/12 步 1 行 1 格 / 1 行 5 格；递归示例显示"没有堆数据"；smoke PASS（08:57）

### 2026-11-25 · T-5.2 vector 堆块箭头（v2.2.6）
- 箭头尖不再盖住最后一格（10/20 恢复完整）；起点从地址文字上移开 12px
- 曲线改为朝右出、右侧进块；顺带修了"目标在左时先往左拐"的控制点
- 验收：DOM 量到文字右端 525 / 起点 537；smoke PASS（00:01）

### 2026-11-24 · T-5.1 动画平面化（v2.2.5）
- 入场改为 −6px + 缓动淡入；左侧 3px accent 条（压栈/返回各长出一次）
- 返回去掉绿色发光，改 accent 描边 + 底色淡回；帧头加「压栈 / 返回」标签
- 验收：冻结 40/120/80ms 截图 + 真应用 DOM（accent=1、标签正确）；smoke PASS

### 2026-11-24 · T-4.3 修 B3（断点路径双候选）（v2.2.4）
- 建断点先试 abspath 再试 realpath；meta 增 `srcUsed`
- 实测 /tmp 源码：断点 4、4 步（修复前 0/0）；普通路径不变

### 2026-11-24 · T-4.2 深递归/栈溢出提示（v2.2.3）
- 末帧 ≥16 层且 ≥80% 同名 → 超时/崩溃 banner 补"递归太深 / 栈溢出"
- 实测：大局部数组无限递归 64 层 deep(int) 命中；空指针崩溃不误报
- T-4.1（输出对齐）实测被 stdio 全缓冲阻塞，已记 K46

### 2026-11-24 · T-3.8 单步按钮 + 0.25×（v2.2.2）
- 上一步/下一步 直接写文字，不再和播放混淆；速度加 0.25×（1800ms/步）
- 验收：CDP 连点 3 次 idx 1→4、回退 →3；0.25× 播放 1.8s 前进 1 步

### 2026-11-24 · T-3.7 trace 体积治理（v2.2.1）
- 容器逐节点上限 200（二维 200×50、string 200），`size` 保留真实值 + `truncated`
- 同用例 trace 5.0 MB → 597 KB；画布单元格按宽度算上限（11 个），不再溢出
- 坑：局部大数组会按元素展开进 trace（K45）

### 2026-11-24 · T-3.6 TLE 尾部回放（v2.2.0）
- 截断运行自动跳到「总步数 − 200」并切 10×（45ms/步），banner 说明
- 实测 450 步截断 → idx=250、speed=45、counter「循环 第 4 行 × 448 次」；普通运行仍 idx=0
- T-3 清单 6 项全部完成；`smoke.sh` PASS（22:38）

### 2026-11-24 · T-3.5 stdin 多组数据（v2.1.5）
- 下拉切换 + 新建/删除，每组独立存 localStorage；运行时自动暂存当前组
- 验收（CDP 真操作）：组1→输出 3、组2→输出 30、刷新后两组都在
- 坑：程序输出只在最后一步显示，读输出前必须把 scrub 拖到最后（K44）

### 2026-11-24 · T-3.4 清空 run 历史（v2.1.4）
- 后端 `POST /api/runs/clear`（共用 lock，返回 cleared 数）；前端「清空历史」+ 二次确认
- 实测 curl：30 → 0 份、旧 trace 404、清空后新 run 正常；CDP 点按钮：取消/确定都按预期
- 坑：复用残留 Chrome 实例会截到 ERR_CONNECTION_REFUSED（K43：先 curl 200 再 CDP）

### 2026-11-24 · T-3.3 压栈/返回过渡（v2.1.3）
- 压栈：最内层帧滑入淡入 220ms；返回：回到的帧绿色描边脉冲 400ms
- 仅在帧数变化时触发，首帧不动画，`prefers-reduced-motion` 关闭
- 验收：`smoke.sh` PASS（22:09）；无头 Chrome 三态 `in/return/none` 全对；
  动画冻结在 100ms 截图（opacity 0.63）与返回帧 stroke 实测 `rgb(58,143,97)`

### 2026-11-24 · T-3.2 `}` 归属提示（v2.1.2）
- `editor.js` 加大括号栈 + 构造识别；提示变成 `← for 循环（第 6 行）`
- 剥字符串/注释再数括号（`printf("}")`、`/* } */` 不再干扰）；单行块不提示
- 新增 `tests/brace_hint_test.js` 并接入 smoke；`smoke.sh` PASS（22:05）
- 坑：前端资源由 `build.sh` 拷进 `out/classes`，改了 src 不重建会看到旧页面（K41）

### 2026-11-24 · T-3.1 指针箭头增强 + swap 示例（v2.1.1）
- 箭头 1.5→2.4px、marker 7→9、青/紫提亮、标签描边、曲线外扩 14→24px
- 新增「指针 swap」示例：跨帧两条箭头，`ptrDrawn=2 / ptrMiss=0`，8 步无垃圾值
- **T-1 修正**：守卫键 `GetFP()`→`GetCFA()`（叶子函数会复用调用者 frame record，FP 撞车）
- 验收：`smoke.sh` PASS（22:01）；calltree 测试 PASS；无头 Chrome 截图比对

### 2026-11-24 · T-1：修 B1，定位 B2 真因（v2.1）
- B1 真根因是"守卫按 depth 记账"，不是缺 global：递归下新帧继承父帧已见集 → 幽灵 map
- 修法：GetCFA 作键 + 每步清理已出栈帧；B2 真因：`LC_ALL=C` 下内嵌 Python 静默丢弃中文
- 验收：`smoke.sh` PASS（2026-11-24 21:51）；递归/map 专项 18 步全对；calltree 测试 PASS
- 下一步：T-3（等用户说"继续优化"）

### 2026-11-24 · 交接（v2.0）
- 完成：类型名归一化（`map<string, int>` 等）、opaque 渲染修复（前端侧）、递归调用树
- 未完成：B1 `_cur_depth` 缺 global、B2 opaque 空值、B3 realpath 方向
- 上轮基线：`smoke.sh` PASS，代码 3708 行
- 下一步：T-1

---

## 8. Token 账

| 阶段 | 净内容 | 原始（×3） |
|---|---|---|
| 需求 + 设计 + M0/M1 | ≈0.55M | ≈1.8M |
| 图形化 + 任意代码 + STL | ≈0.75M | ≈2.2M |
| 折叠 + diff + 轨迹 + 调用树 | ≈0.30M | ≈0.5M |
| T-1 修 B1 / 定位 B2 | ≈0.04M | ≈0.12M |
| T-3.1 箭头 + 示例 | ≈0.03M | ≈0.09M |
| T-3.2 `}` 归属提示 | ≈0.03M | ≈0.09M |
| T-3.3 压栈动画 | ≈0.02M | ≈0.06M |
| T-3.4 清空历史 | ≈0.03M | ≈0.09M |
| T-3.5 stdin 多组 | ≈0.03M | ≈0.09M |
| T-3.6 TLE 尾部 | ≈0.02M | ≈0.06M |
| T-3.7 trace 体积 | ≈0.03M | ≈0.09M |
| T-3.8 单步按钮 | ≈0.01M | ≈0.03M |
| T-4.2 深递归提示 | ≈0.02M | ≈0.06M |
| T-4.3 修 B3 | ≈0.01M | ≈0.03M |
| T-5.1 动画平面化 | ≈0.02M | ≈0.06M |
| T-5.2 vector 箭头 | ≈0.02M | ≈0.06M |
| T-6 堆区平面视图 | ≈0.03M | ≈0.09M |
| T-7.1 输入入口 | ≈0.01M | ≈0.03M |
| T-8.1 深栈+缩放 | ≈0.02M | ≈0.06M |
| T-9 洛谷压测+修复 | ≈0.04M | ≈0.12M |
| T-10 堆对象可视化 | ≈0.04M | ≈0.12M |
| T-11 P0 收尾 | ≈0.04M | ≈0.12M |
| T-12 P1 | ≈0.05M | ≈0.15M |
| **累计** | **≈2.15M** | **≈6.1M** |

**省 token 的关键**：本文件（≈3k token）替代聊天历史（几十 k）；派单前只读 §1/§4/§5 与相关坑。
