# SaveSync 实机客户端 E2E 报告（NeoForge 1.21.1 / 真实 Minecraft 客户端）

> **最终状态（2026-12-29 20:10 +08:00，BLOCKED 结项版）**：
> - **A（受管世界打开前自动拉取）：PASS** —— 真实 `-test` 客户端、候选 jar `2FD8EE8E`（19:23:16），证据见 §4。最终 jar `FE21ACD6` 未及复测。
> - **B（真实客户端退出世界→autoPush→远端新 commit）：BLOCKED（用户主动锁屏）** —— 已进世界并暂停，未执行退出世界；autoPush 未触发。非 UI 运行夹具 33/33 PASS 仅作交叉证据（§5.1），不替代。
> - **C（非受管世界不被拦截/操作）：PARTIAL** —— 启动扫描分类正确 + 打开 SyncE2E 期间 `PlainWorld`/`OtherRemoteWorld` 0 变化、0 .git 变化（§6）；带模组实际进入两世界未做（锁屏）。
> - **D（命令/Config 界面）：BLOCKED（锁屏）** —— 未开始；quickPlay 路径绕过标题界面，需另起不带 quickPlay 的运行。
> - **基线烟测：PASS**（旧占位 jar，进/退 PlainWorld；§3）。
> - 证据与复现脚本已归档（§8、§10）；解锁后可续跑。
>
> 最后更新：2026-12-29 20:10 +08:00（桌面锁屏持续中；游戏 pid 14104 保持暂停未杀、未重启；remote `savesync-e2e.git` 仍 `edc35cf`）。
> **最终 jar（已定型、尚未安装/复测）**：`build/libs/savesync-0.1.0.jar`，2026-12-29 19:56:11、253149 B、SHA-256 `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`；builder-h 全量 75/75 测试绿，已随 main commit `e0156624c7b7fc6d5b0da67ea92941cd1d4f2941` 入库；副本 `E:\save-sync-mod-test\e2e\jars\savesync-0.1.0-FE21ACD6.jar`。当前 `-test\mods` 与运行中的 pid 14104 仍是**旧候选** `2FD8EE8E`（19:23:16、251838 B）；本报告 A 的 PASS 属于该候选，不是最终包。

## 0. 结项结论（一句话）

在真实 Minecraft 1.21.1 / NeoForge 21.1.268 的 `-test` 实例上，**“打开受管存档前自动 fetch + fast-forward、marker 在 `session.lock` 创建前落盘、随后才加载世界”已实测通过（A PASS，候选 jar 2FD8EE8E）**；由于用户在进入世界后主动锁定 Windows 桌面（Win32 前台为 `LockApp | Windows 默认锁屏界面`，而 `cua.getCapabilities().sessionLocked` 误报 false），按约定立即停止一切 UI/键鼠输入、不绕过锁屏、不强杀游戏进程，因此 **B（退出→autoPush）、D（命令/配置界面）未执行，C 仅完成扫描与未触碰证明**；最终 jar `FE21ACD6` 未及实机复测。解锁后可按 §5/§6/§7/§10 继续，预计 10–15 分钟补齐并重跑最终包。

## 1. 结论汇总（当前）

| 项 | 内容 | 结论 | 证据 |
|---|---|---|---|
| 基线 | `-test` 实例（79 mods）启动、quickPlay 进入 `PlainWorld`、Esc 暂停、保存并退回标题、退出游戏 | **PASS** | §3、`test-logs/e2e/runs/baseline-02/` |
| A | 受管 `SyncE2E` 打开前自动 fetch + 快进合并：远端 marker 到达、HEAD=远端、随后才加载世界 | **PASS**（jar 2FD8EE8E，首轮实测） | §4、`test-logs/e2e/runs/e2e-sync-01/` |
| A-补充 | 世界打开期间（SaveSync 归因）无 git 写 | **PASS**（`.git` 对象/refs/logs 最后写入 19:27:57，早于世界加载 19:28:09；index 的额外 mtime 由 mod-h 外部只读 `git status` 刷新 stat cache 引起，已定位，不计为 SaveSync 写） | §4.5 |
| B | 退出世界后 autoPush 等 `session.lock` → commit → push → 远端 main 新提交、本地 clean、无禁传文件 | **BLOCKED（锁屏）**：已进世界且暂停，尚未执行“保存并退回到标题屏幕”，autoPush 未触发 | §5 |
| C | 非受管 `PlainWorld`（无 .git）与 `OtherRemoteWorld`（origin 不在 allowlist）不被拦截/不被操作 | **PARTIAL**：启动扫描已正确分类且二者在扫描+打开 SyncE2E 期间 0 文件变化、0 .git 变化；带模组实际进入这两个世界尚未做（锁屏） | §4.6、§6 |
| D | `/savesync status\|scan\|pull\|push\|retry` 命令与 Mods 菜单 Config 界面可达 | **BLOCKED（锁屏）**：未开始；quickPlay 路径绕过标题界面，需另起不带 quickPlay 的运行 | §7 |
| E | 证据归档、脚本、可复现步骤 | **PASS（持续补充）** | §2、§8 |

> **锁屏说明**：用户按约定锁定屏幕；`cua.getCapabilities()` 仍误报 `sessionLocked=false`，但 Win32 `GetForegroundWindow()` 返回 `LockApp` 的 `Windows 默认锁屏界面`。发现后立即停止所有 cua/输入动作；游戏 pid 14104 保持暂停不杀、不重启。解锁后继续 B/C/D 与最终 jar 复测。

## 2. 环境与方法

- 测试实例（仅此实例，已先备份清单）：`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`
  - 备份/对照：`test-logs/e2e/backup/test-instance-inventory-before.json`、`E:\save-sync-mod-test\e2e\backup\SyncE2E-pre-e2e-01\`（E2E 前 SyncE2E 副本）、`test-logs/e2e/backup/neoforge-client.toml.before-e2e\`。
  - Java：`D:\JDK\jdk-21.0.11.10-hotspot\bin\java.exe`；离线占位账号 `E2EPlayer`、假 UUID `0000000000000000000000000000e2e1`，**不读取 PCL LatestLaunch.bat 或任何 token**。
  - E2E 运行数据：`E:\save-sync-mod-test\e2e\`（bare remote、device-b、manifests、state、backup）；`E` 盘未复制完整存档（仅 27MB 级测试世界）。
- 未触碰正式实例 `1.21.1-NeoForge_21.1.268`、未触碰 `Arnis World 1` 原世界（仅作为只读复制源）、未向任何公开 GitHub 推送。
- 启动器修复：PCL version JSON 中 11 个 library 重复出现，BootstrapLauncher 抛
  `IllegalStateException: Duplicate key ...gson-2.10.1.jar`（baseline-01 于 main 即崩溃，pid 15100 已退出）。
  `scripts/e2e/Launch-TestInstance.ps1` 改为按解析后路径去重（`HashSet`，大小写不敏感）后启动成功。
- 为了让 `--quickPlaySingleplayer` 不被 NeoForge 加载警告页拦停：把 `-test\config\neoforge-client.toml` 的
  `showLoadWarnings` 临时由 `true` 改为 `false`（原文件备份于 `test-logs/e2e/backup/neoforge-client.toml.before-e2e/`）。
  首轮人工测试（baseline-02 / e2e-sync-01）均出现过“未知模组 scalablelux referenced in dependency overrides…”警告页，
  需点击“继续进入主菜单”才能继续；该选项只影响本实例 UI 提示，不影响模组逻辑。E2E 结束后恢复。
- E2E 脚本（均可复现）：
  - `scripts/e2e/Setup-E2E.ps1`：重建 `SyncE2E` / `PlainWorld` / `OtherRemoteWorld`、本地 bare remote、device-b；
  - `scripts/e2e/Launch-TestInstance.ps1`：直读 version JSON 启动 `-test`，支持 `-World`/`-ExtraArgs`/`-RunId`；
  - `scripts/e2e/Capture-E2EState.ps1`：只读取证（HEAD/refs/远端 main/清单/.git 快照/日志副本；`-SafeGit` 时不跑 worktree `git status`）；
  - `scripts/e2e/Wait-DesktopUnlock.ps1`：只读轮询 Win32 前台窗口是否仍为 `LockApp`，用于锁屏期间禁止 UI 操作。
- 客户端窗口自动化：`cua` 窗口级 PostMessage（`pressKey`/`click`/`typeText`）在本机对 Minecraft 有效（见 §3）。
  坐标均基于 1552×959 窗口截图（窗口客户区从标题栏下开始）。

### 测试用远程与初始状态

- 本地 bare remote：`E:\save-sync-mod-test\e2e\remote\savesync-e2e.git`（`main`）。
- `-test\saves\SyncE2E`：受管 git 仓，`origin = E:/save-sync-mod-test/e2e/remote/savesync-e2e.git`；
  E2E 前本地 HEAD `1989bbca90407621319c43e661e5e00900240dc0`，远端 `main` `edc35cfe0d2dbb66cc5f8478bb8ca7f25d07c288`
  （device-b 的 marker 提交 `E2E device-b: add remote-ahead marker`，新增 `e2e-remote-marker.txt`），本地落后 1 个提交、clean。
- `-test\saves\PlainWorld`：无 `.git`。
- `-test\saves\OtherRemoteWorld`：有 `.git`，`origin = E:/save-sync-mod-test/e2e/remote/other-not-managed.git`（不在 allowlist）。
- 配置 `-test\config\savesync-common.toml`：`enabled=true, autoPull=true, autoPush=true, branch="main", managedRemotes=["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]`，`pushBlockedRemotes=[]`。
  - 首次带 jar 启动时 NeoForge 记录 `Configuration file ... is not correct. Correcting` 并用完整注释模板重写该文件；
    重写后关键值保持不变（见 `runs/e2e-sync-01/savesync-common.toml.after-neoforge-corrected`、`analysis-A.json`）。

## 3. 基线烟测（旧占位 jar，不含 SaveSync 功能）

目的：先证明 `-test` 实例在修好启动器后能正常进/退世界、窗口级键鼠有效、quickPlay 参数有效。使用当时 `build/libs` 里的旧占位 jar（无 client/mixin）。

- 运行：`scripts/e2e/Launch-TestInstance.ps1 -RunId baseline-02 -World PlainWorld`，19:21:39 启动，pid 19184。
- 19:22:2x 资源重载完成，NeoForge 加载警告页（人工点“继续进入主菜单”后）→ quickPlay 进入 `PlainWorld`：
  - `latest.log` 19:23:42 `Loaded 3142 advancements`；19:23:57 `Saving and pausing game...`（pause 菜单）。
- 窗口级输入验证：
  - `pressKey('Escape')` 关闭/打开暂停菜单（19:24:30 再次出现 `Saving and pausing game...`）；
  - `click([775,680])` 命中“保存并退回到标题屏幕” → 19:24:42 `Stopping singleplayer server as player logged out` → `Stopping server` → `All chunks are saved` → 19:24:57 `Stopping!`；
  - 标题界面 `click([905,725])` 命中“退出游戏”，进程/窗口正常消失。
- 截图：`test-logs/e2e/runs/baseline-02/`：`inworld-or-gate.png`（暂停菜单，实际进入世界画面见 after-escape）、`after-escape.png`（世界内）、`pause-menu.png`、`after-save-quit.png`（标题界面）。
- `PlainWorld` 受 vanilla 游戏自身保存影响：Setup 的 before 清单 83 文件 → 90 文件、19 项变化（新增玩家 UUID 文件、region/level.dat 等；**无 .git**）。
  明细：`runs/baseline-02/plainworld-baseline-diff.json`。→ 说明“进入世界后文件 0 变化”不可作为非受管判定标准；C 项判定应为“无 .git 新增、无 SaveSync 操作/日志、文件变化仅与 vanilla 基线同类的世界保存”。

## 4. A 项：受管世界打开前自动拉取（实测 PASS，jar 2FD8EE8E）

运行 `e2e-sync-01`：`Launch-TestInstance.ps1 -RunId e2e-sync-01 -World SyncE2E`，19:27:21 启动，pid 14104；
安装 jar：`build/libs/savesync-0.1.0.jar`（19:23:16、251838B、SHA-256 `2fd8ee8e7bea37480d932ef1b664002198ae7b3d2ecdd444c61a0909dc67af8b`，已备份 `test-logs/e2e/backup/savesync-0.1.0-2FD8EE8E.jar`）。
> 注意：这是候选 jar #2，**不是**最终 F0667B 及之后重建的最终包；最终包只改了提示/UI 文案与按钮重叠，主链路相同，但最终提交前仍需用最终包复测（见 §8 待办）。

### 时间线（`logs/savesync.log`、`logs/latest.log`、git 快照）

| 本地时间 | 事件 | 来源 |
|---|---|---|
| 19:27:26 | NeoForge 发现 `savesync-0.1.0.jar`；`SaveSync 0.1.0 (savesync)` 列出 | latest.log |
| 19:27:41 | `SaveSync loading (modId=savesync, dist=CLIENT)` | latest.log |
| 19:27:46 | NeoForge 修正 `savesync-common.toml` 格式（保留 managedRemotes 等值） | latest.log / 配置文件 |
| 19:27:48 | `[SaveSync] 启动扫描完成：共 7 个存档：受管 1，未受管（远程不匹配）1，公开/禁写仓库 0，未接管（无 .git）5，探测失败 0` | latest.log / savesync.log |
| 19:27:56 | `[CORE] [STARTUP] fetch origin main ...`；远端对象/FETCH_HEAD/refs/remotes 写入 | savesync.log / .git mtime |
| 19:27:57 | `state=BEHIND_CLEAN local=1989bbca remote=edc35cfe dirty=false behind=true ahead=false matchesHistory=true`；`BEHIND_CLEAN → FAST_FORWARDED（merge --ff-only + restoreLargeFiles(overwrite=true)）`；`merge --ff-only origin/main`；`refs/heads/main`、`ORIG_HEAD`、`logs/HEAD` 更新；`e2e-remote-marker.txt`（77B，device-b 文案）出现 | savesync.log / .git mtime / 文件 |
| 19:27:58 | `[SaveSync] 进入受管世界：D:\...\saves\SyncE2E`（门禁放行） | latest.log / savesync.log |
| 19:28:09 | `Time from main menu to in-game was 9.33s`；`Total time to load game and open world was 50.81s` | latest.log |
| 19:28:28 / 19:28:52 / 19:31:16 | `.git/index` mtime 刷新 —— **mod-h 排查时从外部执行的只读 `git status --short`**（非 SaveSync、非本脚本；已由 mod-h 逐毫秒确认） | mod-h 确认 |

### 关键断言与证据

1. **启动扫描分类正确**：`受管 1`（SyncE2E）、`未受管（远程不匹配）1`（OtherRemoteWorld）、`未接管（无 .git）5`（PlainWorld + Arnis World 1/2/3 + 测试）、`公开/禁写 0`、`探测失败 0`。→ `runs/e2e-sync-01/analysis-A.json`、`state/in-world/latest.log`。
2. **自动 pull 发生在世界加载前**：fetch 19:27:56 → ff 19:27:57（`refs/heads/main` 19:27:57.758、marker 文件 19:27:57.756、最新 git object 19:27:57.589）→ `进入受管世界` 19:27:58.043 → `session.lock` 创建 19:27:58.068 → 世界真正打开 19:28:09.777（`Total time to load game and open world was 50.81s`）。即 git 合并与 marker 落盘均早于 `session.lock` 创建和世界加载。
3. **本地与远端一致**：in-world 快照（19:29:56 与 19:30:06 两次，`state/in-world/state.json`）：本地 HEAD `edc35cfe0d2dbb66cc5f8478bb8ca7f25d07c288` = `origin/main` = 远端 bare `main`；marker 存在；远端 83 files；无禁传路径（`forbiddenTracked=0`）。
4. **世界打开期间无 SaveSync 归因的 git 写**：
   - pre（19:27:11）→ in-world（19:30:06）`.git` 变更 11 个文件：3 个 objects、`refs/remotes/origin/main`、`logs/refs/remotes/origin/main`、`FETCH_HEAD`、`ORIG_HEAD`、`refs/heads/main`、`logs/HEAD`、`logs/refs/heads/main`、`index`。
   - 除 `index` 外，所有 mtime 都 ≤ 19:27:57.759（世界 19:28:09 加载之前）。
   - `index` 的 mtime 19:28:28 由 mod-h 诊断时外部 `git -C ... status --short`（19:28:28、19:28:52、19:31:16）刷新 stat cache 导致；`savesync.log` 在 19:27:58 后无任何 `[CORE]` 行；`SaveSyncRuntime` 无定时器/GUI 轮询，启动扫描与补推检查在门禁 pull 之前完成；`SaveScanner` 不执行 git。→ 结论：**非世界内 Git 写**；core 已计划加 `GIT_OPTIONAL_LOCKS=0` 防同类外部刷新（非本项失败）。
5. **Mixin 确实拦截了 quickPlay 的 `openWorld`**：`进入受管世界` 只在 OpenGateCoordinator 放行时打印；随后才出现世界加载日志与 marker。无 `savesync.mixins.json`/`WorldOpenFlowsMixin` 相关错误（latest.log 中 mixin 警告均属整合包其他模组缺失兼容类）。

### 尚未验证（A 相关）

- 最终 jar 复测；再次启动的“已最新”路径（第二次打开 SyncE2E 应 fetch 后 NO_OP 或正常 fast-forward 并进入）；
- 失败路径（fetch 失败/分叉）未在本轮触发（不属于本轮已做项）。

## 5. B 项：退出世界后 autoPush（**BLOCKED — 桌面锁屏**）

已发生：
- 19:27:58 进入受管世界后，19:28:09 世界加载完成，integrated server 运行；
- 19:29:03 锁屏前误按一次 Esc（当时 cua 仍报 unlocked，随后才用 Win32 发现锁屏），日志 `Saving and pausing game...`，游戏停在暂停菜单；
- 19:29:56 / 19:30:06 两次 in-world 快照：本地 HEAD=远端=edc35cf，远端 main 未变化（尚无 push），状态未写盘。

未发生（待解锁后执行，预计 5–8 分钟）：
1. 在暂停菜单点击“保存并退回到标题屏幕”（或 Esc→再次 Esc→点击）；等待 `Stopping singleplayer server as player logged out` → `Stopping server` → `All chunks are saved` → `Stopping!`（若直接退出游戏）；
2. 观察 `logs/savesync.log`：`[SaveSync] 世界已关闭，开始后台自动提交与推送…` → `[CORE] [STARTUP?/autoPush] ...` → `commit`/`push` 行/`PUSH_DONE`；并确认 push 发生在 session.lock 释放后；
3. 验证远端 bare `main` 前进（新 SHA ≠ edc35cf）、`git show --stat` 有世界保存改动（level.dat/region 等）、`logs/heads/main` 与 `origin/main` 一致、`git status --porcelain` clean、`forbiddenTracked=0`（无 voxy/session.lock/logs/crash-reports/*.log/level.dat_old/*.tmp/*.bak）、本地 HEAD==远端；
4. 再次启动 quickPlay SyncE2E：应自动 fetch（已最新→NO_OP 或再次安全合并）后进入；验证“再次启动可拉取/进入”；
5. 若自动 push 未触发或失败：记录确切日志；世界未暂停时不要强杀进程（mod-h：强杀不触发 ServerStoppedEvent/autoPush）。必要时用 `/savesync push SyncE2E`、`/savesync retry` 命令补测（需 D 的聊天输入）。

风险/注意：
- `-test\saves` 里其他世界如 `测试` 不在之前 before 清单中，但启动扫描显示 5 个无 .git 世界均“未接管”，不会操作。
- 若解锁后窗口截图仍为白色，先确认前台不含 LockApp；必要时请 lead `cua` 激活窗口（Level 2）。

### 5.1 非 UI 交叉证据（**不能替代**真实客户端 B 项）

锁屏期间 mod-h 用独立运行夹具（真实 `git` + 本地 bare remote，直接驱动 `SaveSyncRuntime.scanNow/enterWorld/onWorldStopped`，编译自当前 core+mod 源码）得到 `test-logs/mod-h-runtime-harness.log`：**33/33 PASS**，覆盖：
- 受管正常路径 `enterWorld(false)` → `onWorldStopped` → autoPush：远端 main 前进、远端树含世界改动、本地 HEAD==远端（B0–B6）；
- `autoPull=false` 未经门禁 → `onWorldStopped` → `managedByDir` 兜底 autoPush，远端新增提交、`savesync.log` 有“受管存档未经门禁跟踪…按 autoPush 配置处理”（A7 等）；
- `enterWorld(true)` 离线跳过：远端/本地 HEAD 均不变、改动保留未提交、WARN 提示（C0–C5）；
- 非受管 `onWorldStopped` 忽略、不改远端/文件（D1–D3）；`autoPush=false`/`enabled=false` 不推且提示（E/F）。
- `ShutdownBoundHarness`：60s 模拟慢任务 + `System.exit` → 20.7s 退出（20.05s 后中断），`savesync.log` 出现等待 20000ms→超时中断→已退出（`test-logs/mod-h-shutdown-harness.log`）。

这些证明运行时编排在测试夹具中按预期工作；**真实客户端的 ServerStoppedEvent→autoPush→push 仍未验证**，待解锁后按上文步骤实测。

## 6. C 项：非受管世界不被拦截/操作（**PARTIAL**）

已证明（离线证据，`runs/e2e-sync-01/analysis-c-controls-pre-vs-inworld.json`）：
- 启动扫描（19:27:48）将 `PlainWorld` 归类“未接管（无 .git）”、`OtherRemoteWorld` 归类“未受管（远程不匹配）”，SyncE2E 为唯一受管；
- 从 pre（19:27:11）到 in-world（19:30:06，SyncE2E 已打开）：
  - `PlainWorld`：文件 90 → 90、内容变化 **0**、无 `.git`；
  - `OtherRemoteWorld`：文件 84 → 84、内容变化 **0**、`.git` 内所有文件哈希 **0 变化**、HEAD `0bcf3d5f…` 不变、origin 不变；
  - `other-not-managed.git` main `0bcf3d5f…` 不变；
  - `savesync-e2e.git` main 仍 `edc35cf…`（此阶段尚无 push）。
- 说明扫描/自动流程没有触碰这两个世界。

待做（锁屏解锁后）：
- `quickPlaySingleplayer PlainWorld`：正常进世界（无 SaveSync 门禁/无 SaveSync 提示）；退出前后对比：无 `.git` 新增、无 SaveSync 对 PlainWorld 的操作日志；文件变化应与 baseline-02 的 vanilla 保存同类（记录清单差异明细），“未受管（无 .git）5”计数仍含 PlainWorld；
- `quickPlaySingleplayer OtherRemoteWorld`：正常进世界；退出后 `.git`（config/index/refs/objects/logs）与 origin/main 全部不变、`other-not-managed.git` main 不变、`git status` 的变动仅为 vanilla 世界保存（若需）；无 SaveSync 的 pull/push/commit 日志。
- 另可在 `/savesync status`/`list` 输出中确认 PlainWorld 显示“未接管（无 .git）”、OtherRemoteWorld 显示“未受管（远程不匹配）”。

## 7. D 项：命令与配置界面（**BLOCKED — 锁屏**）

计划（解锁后）：
- 世界内聊天：按 `t`（或 `/`）→ `typeText` → Enter，逐条执行并截图聊天栏：
  - `/savesync status`（只读；应显示 SyncE2E 状态/受管列表）；
  - `/savesync scan`（或 `/savesync list`，视命令输出）；`/savesync pull SyncE2E`、`/savesync push SyncE2E`、`/savesync retry`：
    世界打开期间对当前存档的 pull/push/retry 应被拒绝（“当前正在世界中打开”之类，准确文案以截图/日志为准），只读 status/scan/list/config 可用；
  - 退出到标题后，可对 SyncE2E 执行 `/savesync push SyncE2E` 或 `retry`（但命令需在世界内聊天栏，标题界面不可用；因此相应补测需止于世界内或由独立测试覆盖）。
- 不带 quickPlay 启动一次（完整标题界面）：截图标题界面 `SaveSync` 按钮；`模组` → 找到 SaveSync → `配置`（IConfigScreenFactory / ConfigurationScreen）→ 截图配置界面（确认 `savesync-common.toml` 各项可见/可读）；返回并正常退出。
- 若窗口级 `typeText` 对聊天输入不可靠：改用逐键 `pressKey` 或如实记录失败点，并用 `logs/savesync.log`/命令回显截图补证；不伪造。

## 8. 证据索引

- `test-logs/e2e/runs/baseline-02/`：`meta.json`、`stdout.log`、`stderr.log`、`latest.log`、`*.png`、`plainworld-baseline-diff.json`、`jstack-1.txt`。
- `test-logs/e2e/runs/e2e-sync-01/`：`meta.json`、`stdout.log`、`stderr.log`、`savesync-common.toml.after-neoforge-corrected`、`neoforge-client.toml.showLoadWarnings-false`、`analysis-A.json`、`analysis-c-controls-pre-vs-inworld.json`、`state/{pre,in-world}/state.json`（+ 日志副本）、`jstack-1.txt`、截图（当前三张因锁屏为白屏，**不能**作为画面证据；已如实标注）。
- `test-logs/e2e/backup/`：`test-instance-inventory-before.json`、`savesync-0.1.0-2FD8EE8E.jar`、`savesync-common.toml.e2e-01`、`neoforge-client.toml.before-e2e/`。
- `E:\save-sync-mod-test\e2e\state\`：`setup.json`、`manifests/`（PlainWorld-before / OtherRemoteWorld-before 原始 before 清单）。
- 说明：`runs/e2e-sync-01/inworld-01.png`、`inworld-or-gate.png`、`after-esc.png` 为锁屏期间 `cua.getScreenshot()` 返回的同一张白屏图（sha256 相同），仅用于记录“截图不可用”，不代表游戏画面。

## 9. 已知风险与待办

1. **最终 jar 未复测**：本轮 A 使用候选 jar `2FD8EE8E`；最终包（F0667B 或之后重建）需在干净重置后复跑 A/B/C/D，报告将标注最终 SHA 与日志。
2. **锁屏阻断**：B/C 完整验证、D 全部待解锁；若持续无法解锁，将如实以 BLOCKED 结项，并保留可一键续跑的脚本与状态。
3. **`-test` 配置改动的恢复**：`showLoadWarnings` 临时置 false；E2E 完成后应恢复原值（备份可用），并保留 `savesync-common.toml` 的 E2E 版本或恢复 Setup 备份。当前 `-test\mods\savesync-0.1.0.jar` 为测试安装，最终是否保留由 lead 决定。
4. **E 盘空间**：仅剩约 3.2GB，`runs` 与 backup 增长需控制（当前 SyncE2E 备份 27MB 级，可接受）。
5. **其他世界**：`测试` 等 578MB 世界未复制、未打开；仅扫描识别为“未接管（无 .git）”。

## 10. 可复现步骤

```powershell
# 0) 前置：确认无 -test 游戏进程；推荐先备份 -test（Setup 会备份清单/config）
# 1) 准备/重置 E2E 数据并把构建好的 jar 装进 -test\mods
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Setup-E2E.ps1' -ModJar 'E:\JavaProjects\save-sync-mod\build\libs\savesync-0.1.0.jar'
# 2) 临时关闭 NeoForge 加载警告页（已备份原文件）；E2E 后恢复
#    -test\config\neoforge-client.toml: showLoadWarnings = false
# 3) 启动 quickPlay 进受管世界
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Launch-TestInstance.ps1' -RunId 'e2e-final-01' -World 'SyncE2E'
# 4) pre 快照（启动前）与 in-world 快照（只读，-SafeGit 不跑 worktree status）
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Capture-E2EState.ps1' -RunId 'e2e-final-01' -Phase 'pre' -SafeGit
& 'E:\JavaProjects\save-sync-mod\scripts\e2e\Capture-E2EState.ps1' -RunId 'e2e-final-01' -Phase 'in-world' -SafeGit
# 5) 读取证据：
#    Get-Content '<-test>\logs\savesync.log' -Encoding UTF8
#    Get-Content '<-test>\logs\latest.log' | Select-String 'SaveSync|open world'
#    git --git-dir='E:\save-sync-mod-test\e2e\remote\savesync-e2e.git' log --oneline -3 main
# 6) 解锁后的 UI 步骤见 §5/§6/§7（Esc→保存并退回到标题屏幕→等待 autoPush；再进 PlainWorld/OtherRemoteWorld/无 quickPlay 标题界面）
```

---

## 11. 交接状态（2026-12-29 20:10 结项时）

- **进程**：`-test` 客户端 pid **14104**（19:27:21 启动，JVM 为 `D:\JDK\jdk-21.0.11.10-hotspot\bin\java.exe`）**仍在运行、停在暂停菜单**（19:29:03 `Saving and pausing game...`，因锁屏前误按一次 Esc），**未杀、未强退、未再发 UI 输入**。解锁后请先操作它：Esc 恢复 → Esc 打开暂停 → 点“保存并退回到标题屏幕”（窗口坐标约 `[775,680]`）→ 观察 `logs/savesync.log` 的 `世界已关闭…`/`[END]`/`[PUSH_BATCH]`/`PUSH_DONE` 与远端 main 前进；这是**旧候选 2FD8EE8E** 的 B 证据。
- **`-test\mods\savesync-0.1.0.jar`**：仍是旧候选 `2FD8EE8E`（251838 B）；最终 jar `FE21ACD6`（253149 B）在 `build/libs` 与 `E:\save-sync-mod-test\e2e\jars\savesync-0.1.0-FE21ACD6.jar`，**未安装**。下次运行前复制覆盖并核对 SHA。
- **`-test\config\neoforge-client.toml`**：`showLoadWarnings` 仍为 `false`（原文件在 `test-logs/e2e/backup/neoforge-client.toml.before-e2e/neoforge-client.toml`）；E2E 全部结束后恢复为 `true`。
- **`-test\config\savesync-common.toml`**：已被 NeoForge 重写为带完整注释的版本，关键值不变（`managedRemotes` 含本地 bare；autoPull/autoPush=true）。
- **E2E 数据**：`SyncE2E` 当前 HEAD=`edc35cf`（已拉取 marker，工作区含世界打开产生的保存改动，未提交）；`savesync-e2e.git` main=`edc35cf`、83 files；`PlainWorld` 90 files 无 .git（被 baseline-02 vanilla 打开过，E2E 前 83 → 90）；`OtherRemoteWorld` 84 files，HEAD=`0bcf3d5f…` 未动；`other-not-managed.git` main=`0bcf3d5f…` 未动。备份：`E:\save-sync-mod-test\e2e\backup\SyncE2E-pre-e2e-01\`、`test-logs/e2e/backup/`。
- **锁屏探测器**：`scripts/e2e/Wait-DesktopUnlock.ps1`（当前后台 watcher 仍在运行，最长 50 分钟；若已超时重跑即可）。`cua.getCapabilities().sessionLocked` 不可信，用 Win32 前台进程 `LockApp` 判断。
- **E 盘**：结项时剩余约 0.9GB；不要复制整存档/大日志；`test-logs/e2e/final/` 约 0.4MB。
- **最终 jar 复测清单（解锁后）**：覆盖 `-test\mods` 为 FE21ACD6 → `Setup-E2E.ps1 -ModJar` 干净重置（或手动复位 SyncE2E/remote/device-b）→ 新建 RunId `e2e-final-01` → 按 §10 跑 A/B；再 `-World PlainWorld`、`-World OtherRemoteWorld` 验证 C；再不带 `-World` 启动验证标题 `SaveSync` 按钮、`模组→SaveSync→配置` 与 `/savesync status|scan|list|pull|push|retry|config`（世界内，只读可用、对当前世界 pull/push/retry 被拒）；最后把新证据加入 `test-logs/e2e/final/` 并更新本报告。

### 汇报给 lead 的结项一句话结论

**A（受管世界打开前自动拉取）已在真实 `-test` 客户端 PASS（候选 jar 2FD8EE8E：19:27:56 fetch → 19:27:57 FAST_FORWARDED/marker → 19:27:58.043 门禁放行 → 19:27:58.068 session.lock → 19:28:09.777 世界加载；HEAD=远端=edc35cf，世界打开期间无 SaveSync 归因 git 写）；B（真实客户端 autoPush）、D（命令/配置界面）因用户主动锁屏 BLOCKED；C 为 PARTIAL（扫描分类正确 + 打开 SyncE2E 期间 PlainWorld/OtherRemoteWorld 0 变化）；最终 jar FE21ACD6 已入库但未及实机复测。** 结项时游戏 pid 14104 保持暂停未杀，解锁后可续跑。
