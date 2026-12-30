# SaveSync 实机客户端 E2E 报告（NeoForge 1.21.1 / 真实 Minecraft 客户端）

> **最新状态（2026-12-30 21:37 +08:00）— T19/T20 归档重开（§16）**
>
> - **最终 jar `ACD654C0…`**（527,719B，最终 clean build **21:27:18**，SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`，与测试候选 21:14:47 字节一致；222/222 tests / 38 suites / 8m31s；**最终 jar 实测（CLI worker 路径）**）：**真实 GitHub 归档 CLI PASS**（run 52757949599 success；C `adf4db23…`；tag `0-adf4db…-SaveSync-2026-12-30-21.15`；release 503958906；assets 校验/zip/排除=0；archive-e2e=C；main `384914aa…` 未动；本地=C/seq1/clean/root 单提交；workflow-h 独立 48/48）；**真实 ADOPT CLI PASS**（旧 `ArchiveOldLocal` 备份至 saves 外，新=C/seq1/clean）；run1（workflow v2 draft-id bug）worker 失败清理 PASS；**UI 交互（/savesync archive、5s 确认、Block、Mismatch/ADOPT 屏、进入）因桌面持续锁屏 = BLOCKED 未执行**；测试 release/tag/分支与 -test 测试数据已清理（§16.7）。
>
> **历史记录：2026-12-30 18:23 最终发布 C88F1EC6（T9–T14，§14–§15；此后 T19 见 §16）**
>
> - **旧最终 jar `FE21ACD6` 基线 A/B/C/D：PASS（§12，保留）**。
> - **新需求（§14 + §15）**：① fresh-install 无 config 首次启动 NPE（旧 FE21ACD6/5CC9F63F 复现）已修复；**最终 jar C88F1EC6 实机 fresh-config PASS**（18:09:04 生成 8327B 默认配置：includePclVersionSaves=false、startupTimeoutSeconds=20、helper enabled=true/pollSeconds=15/timeoutSeconds=3600、sameCommit/behind=confirm）；② 门禁 20s 倒计时/进度条/取消确认/继续等待/取消返回/“无法连接 GitHub”超时警告 **PASS（5E9E1F12 实机；T10 代码后续未改）**；③ helper 独占（回标题不进程内推、退出游戏后独立 commit+push）**PASS（5CC9F63F `e6259d9`；EC4F24BC `ca4cbe5e`）**；托盘 `traySupported=true`/`trayShown=true` 日志证实、气泡视觉未验证；④ 慢推冲突界面/等待/再次点击冲突/取消 ack UI/返回/取消后再进入 **PASS（EC4F24BC）**，但该候选暴露发布阻断 bug：**取消回执 CANCELLED 后 git push 进程树未死，14:00:51 远端与 origin/main 仍被更新为 2097c330**；core-h 已修（杀整棵进程树 + ls-remote 实际远端对账）；**自动化 G-03/G-04 PASS（`test-logs/run-g5-180549.log`，G 4/4）+ 159/159 绿**；**该修复的最终实机慢推取消复测（120s pre-receive→冲突取消→等过 hook 时长验证远端/origin 不变 + state/journal 对账）因 18:13 桌面再次锁屏未完成 → BLOCKED / 待解锁复测**；⑤ T14 TIMED_OUT/journal“分片推送未完成”/CANCEL_PENDING“继续取消”/ACK ALREADY_DONE/续推 实机场景 **未完成（待测）**；⑥ 最终 jar 的 A 实机 **PASS**（`e2e-fix-c01`：18:11:35 fetch→18:11:36 `BEHIND_CLEAN d336b3d0→7d786a56`→FAST_FORWARDED→进入世界；helper pid 11204 启动、`traySupported=true`、WAITING_FOR_GAME_EXIT）；**锁屏瞬间现场：游戏 pid 21968 仍在世界内（18:11:49 加载完成）、helper 11204 WAITING、慢 pre-receive 120s hook 已装（18:11:00）但未触发（无 push 开始）、remote main 仍 7d786a56**；按约定锁屏后未再发 UI 输入、未强杀。解锁后按 §15.4 续跑/或安全收尾。
>
> **新需求实测摘要（详见 §14、§15）：** 见上方“最终状态”与 §15；历史候选（5CC9F63F/5E9E1F12/EC4F24BC）逐项 PASS 与两个阻断 bug 的发现/修复证据保留于 §14 与 `test-logs/e2e/final/NEW-*`。
>
> **旧最终 jar `FE21ACD6`（19:56:11 / 253149 B / 75 测试绿 / main `e015662`）基线复测 — 全部实测：**
> - **A（打开受管世界前自动拉取）：PASS** — `e2e-final-01`：12:59:04 fetch → 12:59:05 `BEHIND_CLEAN 58d471e1→60f91af5` → `FAST_FORWARDED`；marker/refs 12:59:05.900；`进入受管世界` 12:59:06；`session.lock` 12:59:06.283；世界加载 12:59:24.643。⇒ §12.1
> - **B（正常退出→autoPush→远端新 commit）：PASS（两次）** — ① 13:02:53 世界关闭→13:02:55 END(17 files)→commit `ff18631d`→13:02:57 `PUSH_DONE`→推送成功；本地=origin/main=bare=`ff18631d`，status clean，禁传 0。② 再次启动 `UP_TO_DATE_CLEAN ff18631d` 进入成功；13:15:57 退出→commit `29bae270`→13:16:01 push 成功，本地=远端=`29bae270`，clean。⇒ §12.2
> - **C（非受管不被拦截/操作）：PASS** — `PlainWorld`（无 .git）实际进入无门禁、退出日志“忽略自动推送”、83→90 文件（19 项 vanilla 保存，同 baseline-02）、无 .git；`OtherRemoteWorld` 实际进入无门禁、退出同忽略、84→91 文件（19 项 vanilla）、**`.git` 0 文件变化（含 index）**、HEAD/origin/other bare main 均不变。⇒ §12.3
> - **D（命令/界面）：PASS（含 1 个 UI 文案小瑕疵）** — 标题 `SaveSync 存档同步` 按钮→存档屏（7 存档分类、SyncE2E 受管）；暂停菜单 `SaveSync` 按钮；`模组→SaveSync→配置→SaveSync 公共配置→general 编辑` 可达；`/savesync status|scan|list|config` 回显正常；世界内 `pull/push/retry` 正确拒绝。**小瑕疵**：Config 屏分组/选项标题显示未翻译 key `savesync.configuration.*`（tooltip/值已中文化）。⇒ §12.4、§12.5
> - **旧候选 `2FD8EE8E` 的 B：PASS（用户 12-30 12:50 解锁后正常退出世界触发）** — commit `b42afda8`（18 files/195 insertions），本地=origin/main=bare，clean，禁传 0；日志尾部因进程随后结束缺少 PUSH_DONE/已退出，详见 §12.6。
> - **旧 12-29 锁屏期间结论**：A PASS（候选 2FD8EE8E）；B/D BLOCKED、C PARTIAL。该历史记录保留于 §4–§7，现已被 §12 的解锁后续测取代。
> - **2026-12-30 用户新增需求**（① includePclVersionSaves 默认 false；② 门禁 20s 超时/倒计时/进度条/取消确认+警告；③ helper 独立进程退出后自动推送+托盘通知；④ 新游戏点同一受管存档时的后台同步冲突界面/取消/回执）：**FE21ACD6 为改动前基线，尚未实测新版**；新版 jar 到位后按 §13 执行并更新本表。旧最终 jar 的 A/B/C/D 结论仅对 FE21ACD6 有效。

## 0. 结论演进（最新）

- 2026-12-29 20:10（历史）：候选 `2FD8EE8E` 的 A PASS；因用户主动锁屏，B/D BLOCKED、C PARTIAL。
- 2026-12-30 12:50（用户解锁后正常退出世界）：候选 `2FD8EE8E` 的 **B 由真实客户端触发成功**（`b42afda`），补齐了 A+B 的候选证据。
- 2026-12-30 12:58–13:16：干净重置后用旧最终 jar **`FE21ACD6`** 完整实测 **A/B/C/D 全部 PASS**（B 两次、C 两个对照世界、D 命令+三个界面）；证据见 §12 与 `test-logs/e2e/final/`（`FE21ACD6-analysis.json`、`F01-*`/`F02-*`/`FC*` JPG、`FE21ACD6-*.log/txt`）。
- 下一步：等 builder-h 新版 jar（含 2026-12-30 四项新需求），按 §13 复测后更新报告；**task-6 尚未最终完成**。

## 1. 结论汇总（FE21ACD6 基线，2026-12-30）

| 项 | 内容 | 结论 | 证据 |
|---|---|---|---|
| 基线 | `-test` 实例（79→80 mods）启动、quickPlay 进世界、Esc/保存并退回标题/退出游戏 | **PASS** | §3、§12.1、`runs/baseline-02/` |
| A | 受管 `SyncE2E` 打开前自动 fetch + 快进合并；marker/HEAD 就绪早于 `session.lock`/世界加载 | **PASS**（候选 2FD8EE8E 及最终 FE21ACD6） | §4、§12.1、`runs/{e2e-sync-01,e2e-final-01}/` |
| A2 | 再次启动自动拉取（已最新→UP_TO_DATE_CLEAN 进入；世界打开期间 0 git 写） | **PASS**（FE21ACD6） | §12.2、`runs/e2e-final-02/` |
| B | 正常退出→autoPush→commit+push→远端 main 新提交、本地 clean、禁传 0 | **PASS**（候选 2FD8EE8E 一次；FE21ACD6 两次） | §12.2、§12.6、`runs/e2e-final-01,02/`、`preserved/candidate-2FD8EE8E/` |
| C | 非受管 `PlainWorld`/`OtherRemoteWorld` 实际进入不被拦截、退出不被操作 | **PASS**（FE21ACD6） | §12.3、`runs/e2e-final-c-{plain,other}/` |
| D | `/savesync status\|scan\|list\|pull\|push\|retry\|config` 回显 + 标题/暂停按钮、Mods→Config 界面 | **PASS**（Config 标签未翻译小瑕疵见 §12.5） | §12.4、`runs/e2e-final-01,02/` |
| E | 证据归档、脚本、可复现步骤 | **PASS** | §8、§10、`test-logs/e2e/final/` |
| 新需求①–④（2026-12-30） | 默认跨版本扫描/门禁 20s 超时与取消/helper/冲突界面 | **未执行（待新版 jar）** | §13 |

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

---

## 12. 2026-12-30 解锁后续测：旧候选 B + FE21ACD6 完整基线复测（A/B/C/D）

> 背景：用户于 2026-12-30 上午解锁桌面并正常退出旧候选实例的世界 → 旧候选 B 成功；随后用 builder-h 最终定型的 **FE21ACD6**（19:56:11 / 253149 B / 75 测试绿 / main `e015662`）经 `Setup-E2E.ps1 -ModJar` 干净重置（新 `SyncE2E` 58d471e1 落后新 bare remote 60f91af5 一个 marker 提交）后，完成 A/B/C/D 全套基线实测。**FE21ACD6 是 2026-12-30 新需求（默认 includePclVersionSaves=false、门禁 20s 超时/取消、helper 独立推送、冲突界面）提出前的基线，不包含新功能；新功能待新 jar 另测（§13）。**

### 12.1 A（FE21ACD6，首次启动）

Run `e2e-final-01`：`Launch-TestInstance.ps1 -RunId e2e-final-01 -World SyncE2E`；12:58:22 启动，pid 3376；装 `-test\mods\savesync-0.1.0.jar` = FE21ACD6（已核对 SHA-256）。`showLoadWarnings=false` 使 quickPlay 无需点警告页。

| 本地时间 | 事件 | 证据 |
|---|---|---|
| 12:58:55 | 启动扫描：`共 7 个存档：受管 1，未受管（远程不匹配）1，公开/禁写仓库 0，未接管（无 .git）5，探测失败 0` | savesync.log / latest.log |
| 12:59:04 | `[CORE] [STARTUP] fetch origin main ...` | savesync.log |
| 12:59:05 | `state=BEHIND_CLEAN local=58d471e1 remote=60f91af5 dirty=false behind=true ahead=false matchesHistory=true largeDirty=0`；`BEHIND_CLEAN → FAST_FORWARDED（merge --ff-only + restoreLargeFiles(overwrite=true)）`；`refs/heads/main` 与 `e2e-remote-marker.txt` 均 12:59:05.900 | savesync.log / `.git` mtime / marker |
| 12:59:06 | `[SaveSync] 进入受管世界：…\saves\SyncE2E`；`session.lock` 12:59:06.283 | latest.log / mtime |
| 12:59:24.643 | `Time from main menu to in-game was 14.16s`；`Total time to load game and open world was 57.22s` | latest.log |

- pre 快照（12:58:20）：本地 HEAD `58d471e179b645527c9559ac643d881c8ed86d79`、远端 `60f91af5967da560d4770cc1738ee460625166e3`、marker 不存在；in-world 快照（13:01:54）：HEAD=`origin/main`=远端=`60f91af5…`、marker 存在、远端 83 files、forbidden 0。→ `state/{pre,in-world}/state.json`。
- **世界打开期间自动路径无 git 写**：`e2e-final-02` 的干净窗口测得：第二次启动所有 `.git` 写入（FETCH_HEAD 12:12:04.835、objects 12:12:05.5xx、最多至 13:12:05.757）均早于 `进入受管世界` 13:12:06.122 与 `session.lock` 13:12:06.152、世界加载 13:12:23.541；此后 in-world 无任何 `.git` 文件变化（见 §12.2）。第一次 run 的 in-world 期间我们执行了 `/savesync status`（见 §12.5 备注：计算 worktree tree 会在 `.git/objects` 写不可达 tree 对象、不改 refs/HEAD/暂存区）。

### 12.2 B（FE21ACD6，两次正常退出）+ A2（再次启动自动拉取）

**第一次退出**（`e2e-final-01`，title 界面用鼠标点击“保存并退回到标题屏幕” `[775,680]`）：

| 时间 | 事件 |
|---|---|
| 13:02:52.591 | latest.log `Stopping singleplayer server as player logged out` |
| 13:02:52.671 | `Stopping server` |
| 13:02:53.304 | `ThreadedAnvilChunkStorage: All dimensions are saved`（SyncE2E/DIM1/DIM-1 均 `All chunks are saved` 13:02:53.300） |
| 13:02:53.338 | `[SaveSync] [SyncE2E] 世界已关闭，开始后台自动提交与推送…` |
| 13:02:55 | `[END] working_tree=91a4f06a…`、`head_tree=71edd9dc…`、`待提交文件数=17，共 1 批` |
| 13:02:55 | `[PUSH_BATCH] batch 1/1: files=17 bytes=14978814 (14.28 MiB) commit=ff18631d` |
| 13:02:57 | `[PUSH] 60f91af..ff18631 HEAD -> main`；`[PUSH_DONE] origin HEAD:refs/heads/main elapsed=1.36s` |
| 13:02:57 | `[END] 完成: 提交并推送完成：新建 1 个提交、推送 1 个新批次`；`[INFO] [SyncE2E] 推送：成功（新提交 1 个，推送批次 1/1，补推遗留 0 个；耗时 4178 ms）` |

- 事后快照（13:03:21）：本地 HEAD=`ff18631d14fa64292abcca374a786f83357663fd`=origin/main=bare remote main；`git status --porcelain` 空；远端 89 files、禁传 0；commit `Auto sync batch 1/1 2026-12-30T05:02:55Z`，17 files changed / 195 insertions（level.dat、region/*.mca、playerdata、stats、advancements、serverconfig 等）。

**再次启动**（`e2e-final-02`，13:11:22 启动，pid 24724）：

- 13:11:55 启动扫描（同上 1/1/5）；13:12:04 `fetch origin main`；13:12:05 `state=UP_TO_DATE_CLEAN local=ff18631d remote=ff18631d dirty=false behind=false ahead=false`；13:12:06 `进入受管世界`（`session.lock` 13:12:06.152）；13:12:23.541 世界加载完成（56.29s）。→ **再次启动自动 fetch + 门禁放行 PASS**。
- 干净窗口期间（before-chat 快照 13:12:48）：`gitWritesAfterWorldOpen=[]`（≥13:12:06.160 的 `.git` 变更 0）；执行 `list/config/pull(拒绝)/push(拒绝)/retry(拒绝)` 后 after-chat 快照（13:15:40）：`.git` 文件数 129→129、变更 0。→ **自动路径世界打开期间无 git 写；只读命令/拒绝路径也无 .git 写**。

**第二次退出**（title 界面回到后）：

| 时间 | 事件 |
|---|---|
| 13:15:56.543 | `Stopping singleplayer server as player logged out` |
| 13:15:57.248 | `All dimensions are saved` |
| 13:15:57.278 | `[SaveSync] [SyncE2E] 世界已关闭，开始后台自动提交与推送…` |
| 13:15:58–59 | `[END] working_tree=3a17e26e… head_tree=91a4f06a… 待提交文件数=15，共 1 批`；`[PUSH_BATCH] batch 1/1: files=15 bytes=14978012 commit=29bae270` |
| 13:16:01 | `[PUSH] ff18631..29bae27 HEAD -> main`；`[PUSH_DONE] elapsed=1.19s`；`[END] 完成…`；`推送：成功（新提交 1 个，推送批次 1/1，补推遗留 0 个；耗时 4134 ms）` |

- 事后快照（13:16:37）：本地=origin/main=bare=`29bae2708c2cc72ad4442e22ff1aa67264719ab6`，status clean，远端 89 files、禁传 0。
- 随后在 title 点“退出游戏”`[905,725]`：13:16:4x 窗口消失、无 java 残留；savesync.log 出现 `客户端退出：等待后台同步任务最多 20000 ms …` → `SaveSync 已退出。`。

### 12.3 C（FE21ACD6，两个非受管世界实际进入）

**PlainWorld（无 .git）** — Run `e2e-final-c-plain`（pid 19692，13:06:36 启动，13:07:36 世界加载完成）：
- 启动扫描：受管 1、远程不匹配 1、无 .git 5；日志**没有** `进入受管世界`；正常进入世界（截图 `FC1-plainworld-inworld.jpg`）。
- 通过 pause 菜单“保存并退回到标题屏幕”退出：13:08:00.752 `Stopping singleplayer server as player logged out` → 13:08:01.496 `All dimensions are saved` → 13:08:01.535 `[SaveSync] 服务器已停止：该存档不是受管存档或未经受管门禁（忽略自动推送）：…\saves\PlainWorld`；无 `世界已关闭，开始后台自动提交与推送…`、无 commit/push。
- pre→post 清单：83→90 文件、19 项变化（新增 advancements/playerdata/stats、level.dat、region/*.mca 等，与 baseline-02 的 vanilla 保存集合一致）；`PlainWorld\.git` 不存在；remote main 不变 `ff18631d`。

**OtherRemoteWorld（origin 不在 allowlist）** — Run `e2e-final-c-other`（pid 16832，13:09:06 启动，13:10:06 世界加载完成）：
- 启动扫描同上（`未受管（远程不匹配）1`）；无 `进入受管世界`；正常进入（`FC2-otherremote-inworld.jpg`）。
- 退出：13:10:21.293 `Stopping singleplayer server as player logged out` → 13:10:22.008 `All dimensions are saved` → 13:10:22.047 `[SaveSync] 服务器已停止：该存档不是受管存档或未经受管门禁（忽略自动推送）：…\saves\OtherRemoteWorld`；无 autoPush/commit/push。
- pre→post 清单：工作区 84→91 文件、19 项变化（vanilla 保存）；**`.git` 全部文件（含 index/objects/refs/logs/config）快照 0 变化（87→87）**；HEAD=`c6e0ccea91a6d87d01a9a89fb6cb27424409d6e8` 不变；origin 不变；`other-not-managed.git` main 不变；`savesync-e2e.git` main 不变。

证据：`runs/e2e-final-c-{plain,other}/state/{pre,post}/state.json`、`analysis` 合并于 `final/FE21ACD6-analysis.json`（`C_plainworld`、`C_otherworld`）。

### 12.4 D（FE21ACD6，界面与命令）

界面（`e2e-final-01` 标题/暂停/Mods；截图压成 JPG 存 `final/F01-d-*.jpg`）：
- 标题界面左下：`SaveSync 存档同步` 按钮（`ui-10-title.png`）→ 点击打开 **`SaveSync 存档同步` 屏**：`共 7 个存档：受管 1，未受管（远程不匹配）1，公开/禁写仓库 0，未接管（无 .git）5，探测失败 0`；列表 1 Arnis World 1/2/3（未纳入·无 .git）、4 OtherRemoteWorld（未纳入·远程不在 allowlist）、5 PlainWorld（未纳入·无 .git）、6 SyncE2E（受管·可同步）。选中 SyncE2E 显示 `origin 命中 allowlist，可同步（fetch 与 push URL 均受管）`、拉取/推送/重试/初始化按钮可用（`ui-11/12-*.png` → `F01-d-savesync-screen*.jpg`）。
- 暂停菜单左下 `SaveSync` 按钮可见（`ui-02-pause-menu.png` → `F01-d-pause-menu-savesync-button.jpg`）。
- `模组`（title `[775,622]`）→ 模组屏 → 搜索框点击后逐键输入 `SaveSync`（因用户正在用电脑，typeText 多次 `USER_ACTIVE`，改用 `pressKey` 逐字符成功）→ 列表仅 SaveSync 0.1.0 → 选中（右侧显示 版本 0.1.0 / 模组ID savesync / 状态 loaded / 作者 Mr-J-D-J / MIT / 英文描述）→ `配置` → **`SaveSync 公共配置`**（9 个分组条目）→ 第一项 `编辑…` 进入 general 子页，显示开关值为 `开`、tooltip 中文（“总开关；false 时关闭自动拉取/自动推送与世界打开拦截，并隐藏标题/暂停菜单入口；手动 /savesync 命令仍可显式执行。”）→ `取消` 返回 → `完成` 回 Mods → `完成` 回标题。

命令（`e2e-final-01` 与 `e2e-final-02` 世界内聊天栏；全部截图见 `final/F01-d-*.jpg`、`F02-d-*.jpg`）：

| 命令 | 实际回显（截图要点） |
|---|---|
| `/savesync status` | 状态摘要：`enabled=true, autoPull=true, autoPush=true, branch=main, allowPublicRemoteSync=false`；`sameCommit=confirm, behind=confirm`；当前世界=`…\SyncE2E`；扫描 7（1/1/0/5/0）；`[SyncE2E] 已是最新但工作区有未提交改动（NONE）：本地与远端同一提交，但工作区有未提交改动；HEAD 60f91af5；远端 60f91af5；世界打开中` |
| `/savesync scan` | `扫描完成：共 7 个存档：受管 1，未受管（远程不匹配）1，公开/禁写仓库 0，未接管（无 .git）5，探测失败 0`；根目录=当前实例 saves；提示用 list |
| `/savesync list` | 7 个存档逐条列出：PlainWorld「未纳入·无 .git（仅展示）」、OtherRemoteWorld「未纳入·远程不在 allowlist」、SyncE2E「受管·可同步」+ origin allowlist 说明等（完整内容见 `F02-d-list-full.jpg`） |
| `/savesync config` | 配置摘要 + token 来源（token 文件不存在，不显示 token）+ `日志文件：…\logs\savesync.log` + `配置文件：…\config\savesync-common.toml（也可在 Mods 菜单 → SaveSync → Config 中修改）` |
| `/savesync pull SyncE2E`（世界内） | 红色：`存档「SyncE2E」当前正在世界中打开；禁止拉取/覆盖/重置。请先退出世界，再执行 /savesync pull。` |
| `/savesync push SyncE2E`（世界内） | 红色：`存档「SyncE2E」当前正在世界中打开；禁止提交/推送。请先退出世界，等待自动推送或稍后手动 push。` |
| `/savesync retry`（世界内） | 红色：`存档「SyncE2E」当前正在世界中打开；禁止补推。请先退出世界。` |

说明：`pull/push/retry` 在“世界打开期间”被正确拒绝；回标题后聊天栏不可用，退出后的实际 autoPush 已由 §12.2 验证。`status` 与 `list` 的只读查询在打开期间可用。

### 12.5 本轮发现的观察/小问题（均已如实记录）

1. **Config 界面标签未翻译（cosmetic，建议修）**：`SaveSync 公共配置` 的分组标题显示 `savesync.configuration.gene…`/`remo…`/`scan…`/`dirty…`/`git…`/`stor…`/`excl…`/`ui…`/`secu…`；general 子页选项标题 `savesync.configuration.enab…`/`auto…` 等；而 tooltip 与“开/关”值已中文化。推测 `lang` 缺少 NeoForge ConfigurationScreen 使用的 `savesync.configuration.*` 键（或键名不匹配）。功能不受影响。证据：`F01-d-config-screen.jpg`、`F01-d-config-general-edit.jpg`。
2. **`/savesync status` 的只读实现会写不可达 tree 对象**：第一次 run 执行 status 时（13:00:02）`.git/objects` 新增若干 tree 对象（`git write-tree` 计算 worktree tree 的副产物；refs/HEAD/暂存区不变、不产生 commit/push）；第二次 run 中因对象已存在，before/after-chat 的 `.git` 文件哈希完全一致（0 变化）。属只读 API 的良性副作用，报告如实说明：**“自动路径世界打开期间无 git 写”成立；手动 status 可能写 dangling tree objects**。
3. **`typeText` 间歇 `USER_ACTIVE`**：期间用户正在使用电脑触发 cua 的输入静默保护；重试或逐键 `pressKey` 后可继续，非模组/游戏问题。
4. 旧候选 `2FD8EE8E` 的 autoPush 日志尾部缺失：见 §12.6。

### 12.6 旧候选 2FD8EE8E 的 B 证据（用户 12-30 12:50 退出世界触发）

- 用户解锁后于 12:50 正常退出世界。`latest.log`：12:50:12.607 `Stopping singleplayer server as player logged out` → 12:50:12.688 `Stopping server` → 12:50:13.346 `All dimensions are saved` → 12:50:13.383 `[SaveSync] [SyncE2E] 世界已关闭，开始后台自动提交与推送…` → 12:50:14.366 `Stopping!`（用户随即退出游戏）。
- `savesync.log`：12:50:13 `世界已关闭…` → 12:50:14 `[END] working_tree=39625e47… head_tree=f64eebdd… 待提交文件数=18，共 1 批` → 12:50:15 `[PUSH_BATCH] batch 1/1: files=18 bytes=14978826 commit=b42afda8`。
- git：本地 HEAD `b42afda8f2f8ed4446bf4368483947d43e34a0d9` = `origin/main` = bare remote main；`git status --porcelain` 空；commit `Auto sync batch 1/1 2026-12-30T04:50:15Z`，18 files changed / 195 insertions；远端 main ref 文件 mtime 12:50:16；本地/远端树禁传路径 0；remote 文件 83→90。→ **B PASS（旧候选）**。
- **日志尾部缺失说明**：候选 `savesync.log` 止于 12:50:15 的 `PUSH_BATCH`，没有后续 `PUSH_DONE`/`[END] 完成`/`SaveSync 已退出。而 remote ref 12:50:16 已更新且本地 clean。结合 `latest.log` 12:50:14.366 `Stopping!`，最合理解释：shutdown hook 已启动提交并 spawn `git push` 子进程；游戏进程在 push 进行中被结束（JVM 未及写尾部日志），git 子进程随后完成 push。**不据此声称“正常关闭并完整落日志”**；旧候选 B 以 git 状态/远端为证，FE21ACD6 的两次 B 均有完整 END/PUSH_DONE/已退出日志（§12.2）。建议 core-h/mod-h 关注：若用户快速退出游戏（出现 Stopping! 后立刻结束进程），shutdown hook 的等待可能被外部终止截断，尾部日志缺失但已启动的 push 可能继续；是否需在启动 push 前/后更早落盘关键状态，可评估。
- 证据归档：`E:\save-sync-mod-test\e2e\preserved\candidate-2FD8EE8E\`（`candidate-main.bundle` 14.7MB 含 b42afda 历史、`candidate-B-commit-stat.txt`、`savesync.log`、`state-post.json`）；`test-logs/e2e/runs/e2e-sync-01/post-unlock/`；精选副本在 `final/candidate-2FD8EE8E-*`。

### 12.7 结项时的测试环境状态（供后续新版 E2E 接手）

- 无 java 残留；`-test\mods\savesync-0.1.0.jar` = FE21ACD6；`-test\config\neoforge-client.toml` 仍 `showLoadWarnings=false`（结束后恢复）；`savesync-common.toml` 为 Setup 写入 + NeoForge 重写注释版（关键值 enabled/autoPull/autoPush=true, branch=main, managedRemotes=本地 bare, includePclVersionSaves=false）。
- E2E 数据（FE21ACD6 基线结束时）：`SyncE2E` HEAD=远端=29bae270（clean）；`PlainWorld` 90 files 无 .git（vanilla 保存后）；`OtherRemoteWorld` 91 files、HEAD c6e0ccea（`.git` 未动、工作区 vanilla 保存后 dirty）；`other-not-managed.git` main c6e0ccea；`savesync-e2e.git` main 29bae270（89 files）。旧候选证据目录保留于 preserved/。E 盘约 0.85–0.9GB 空闲，`test-logs/e2e/final/` 现约 2.7MB（43 文件）。
- 复跑：`Setup-E2E.ps1 -ModJar <new jar>` 会清空/重建 SyncE2E、PlainWorld、OtherRemoteWorld、两个 bare remote、device-b（旧 FE21ACD6 的 29bae270 日志与 state 已存 runs/ 与 final/，如需保留 git 历史可先 `git bundle create` 备份）。

## 13. 2026-12-30 新需求 E2E 计划（待新版 jar；当前全部“未执行”）

> 以 lead 转达的用户新增需求为准；具体配置键/UI 文案/helper IPC 以 mod-h/core-h 落盘的新版代码为准。下列为准备脚本/步骤；在实测前一律标“未执行/待验证”，不写入 PASS。

| 编号 | 场景 | 计划复现方式 | 判定证据 |
|---|---|---|---|
| N1 | `includePclVersionSaves` 默认 false：默认扫描不含跨版本存档 | 检查新默认 config 与 `/savesync scan|list` 统计（当前实例仅 saves/ 下 7 个）；如有必要放一个跨版本 save 目录验证不被默认扫描 | 配置/日志/截图 |
| N2 | 门禁 20s 超时/倒计时/进度条 | 正常本地 bare：quickPlay 受管世界，入口截屏倒计时/进度条（可加慢 hook 让 fetch 耗时数秒便于截屏）；超时：本地 TcpListener 黑洞（accept 后不响应）作为 `http://127.0.0.1:<port>/repo.git`，加入 `managedRemotes`/改 origin 命中 allowlist；或新配置的短超时/不可达 remote，使门禁在 20s 处进入超时 | 截图（倒计时/进度/超时警告“无法连接 GitHub”）、savesync.log、不入世界 |
| N3 | 门禁取消 + 确认/警告 | 在 N2 慢/超时门禁界面点“取消”（看是否二次确认/警告）→ 确认后应中止等待、return 存档列表/标题、不打开世界、无 git 修改；重试可再次进入 | 截图、日志、git 快照 |
| N4 | helper 独立进程：进入受管世界后启动、退出世界→回标题（**helper 独占：不进程内 autoPush**）→退出游戏进程→helper 检测父进程退出后独立 commit+push、托盘通知 | 进入后查 `Get-CimInstance Win32_Process` 出现 `PushHelperMain`（`--parent-pid <game pid>`、`--state-dir`、`--log-file`）；`savesync.log` 有 `helper 已启动：pid=…`；退世界回标题时应出现 `已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush`（**没有** `世界已关闭，开始后台自动提交与推送…`），远端此时不应前进；点“退出游戏”结束进程后 helper 轮询（默认 15s，可配 `helper.pollSeconds=5`）→ `GAME_EXITED→SYNC_BEGIN/PUSHING→DONE`，远端 main 前进、本地 clean；再查 `savesync-helper.log` 的 `traySupported=`/notify 行（托盘气泡窗口截图不可得时以日志/进程为证并标“视觉未验证”） | 进程快照、`logs/savesync-helper.log`、`config/savesync/helpers/<key>.state.json`、savesync.log、git |
| N5 | 冲突界面：helper 推送中重新启动游戏点同一存档 | bare remote `hooks/pre-receive` sleep 90–120s（`Enable-SlowPush.ps1`）；旧游戏进世界→退世界回标题（helper 存活，跳过进程内 autoPush）→退出游戏进程→helper `PUSHING`（慢 hook 使 push 持续）→立刻启动新游戏实例并打开 SyncE2E（quickPlay 或标题点存档）→应显示“该存档正在后台同步推送”冲突界面（`HelperConflictScreen`）；① 等待→不打开世界、返回列表/标题（本局自己的 helper 不算冲突；旧游戏 pid 的 helper 才算）；② 再次点击→「取消后台推送」→写 `config/savesync/helpers/<key>.control.json`→helper 回 `<key>.ack.json`（CANCELLED/ALREADY_DONE，4s ack 超时）→回执/托盘通知→helper 终止→再次点击进入成功；核对取消后本地提交保留、已推批次不撤回；另测“已完成”路径（push 先完成→ACK ALREADY_DONE/界面 COMPLETED）| 截图、helper state/ack、savesync.log（`发现后台同步 helper…`/`已请求取消…`/`收到回执…`）、进程、git |
| N6 | ack 超时/已完成 UI | 由取消/推送完成时序观察回执；若界面有 ack 超时/已完成状态则截图 | 截图/日志 |
| N7 | 回归：A/B/C/D 不退化 | 用新版 jar 重跑 `Setup-E2E`→`e2e-new-01`（A→UI 退出→B）→ `PlainWorld`/`OtherRemoteWorld` → 标题按钮/Config/命令 | 同 §12 |

脚本准备：慢推送用 bare repo `hooks/pre-receive`（需可执行的 shell 脚本；Windows Git Bash 的 sh 执行；写入 `sleep 45` 并 touch 标记文件）；若 hook 不生效则改用 `pre-push` 客户端 hook 或本地 HTTP 慢代理。黑洞端口用 PowerShell `TcpListener` 循环 `AcceptTcpClient()` 后保持连接不写响应（后台 job）。

---

## 14. 2026-12-30 新需求 E2E（T9 helper / T10 门禁 20s / T13 冲突 / T14 journal；候选 jar 5CC9F63F、5E9E1F12、EC4F24BC）

> 说明：§12 的 **FE21ACD6 基线（A/B/C/D）结论不受影响**。本节记录用户 2026-12-30 新增需求（① `includePclVersionSaves` 默认 false；② 门禁 20s 超时/倒计时/进度条/取消确认+警告；③ helper 独立进程退出后自动推送+托盘通知；④ 重开点击同受管存档的后台推送冲突 UI/等待/取消回执；⑤ T14 journal/续推/续取消/helper 总超时）在真实 `-test` 客户端的实测。**截至 14:10，EC4F24BC 的取消路径存在发布阻断 bug（core-h 修复中），T14 journal 场景尚未实测；task-6 未完成。**

### 14.1 测试的 jar 与结论

| Jar | 构建/SHA-256 | T14 前/后 | 本轮实测用途 |
|---|---|---|---|
| `5CC9F63F…` | 13:29:30 / 341942B / `5CC9F63F67116BC1BBC5DE1DAF32E8195CA86FA3F7DA35C177D82DCC682665A5` | T14 前（T9/T10/T13） | helper 独占独立推送（PASS）、Config 翻译（PASS）、**fresh-config 启动崩溃复现** |
| `5E9E1F12…` | 13:42:58 / 383239B / `5E9E1F12B6095B47BC8DCA25EA3DAED8B8A9935B8616DD475D06563994B538D1` | T14 + fresh-config 修复 | fresh-config 生成（PASS）、门禁 20s 倒计时/进度/取消确认/取消/超时（PASS） |
| `EC4F24BC…` | 13:52:04 / 383292B / `EC4F24BC74D8135579DD8B43F9FC1F0F25DF6977EE72852D3998389FFE6E319D` | T14 + `isHelperStarted` 终态修正（**当前最终候选**） | fresh-config（PASS）、helper 独占独立推送（PASS）、慢推冲突/等待/取消回执/再进入（冲突与取消 UI PASS；**取消未终止实际 push = 阻断 BUG**）；T14 journal 待复测 |

证据目录：`test-logs/e2e/runs/{e2e-new-00d-config-existing,e2e-new-01,e2e-new-02-freshconfig,e2e-new-03-freshconfig,e2e-new-gate-cancel,e2e-new-gate-timeout,e2e-new-c01,e2e-new-c02}/`；精选压缩件 `test-logs/e2e/final/NEW-*`（18 张 JPG + 日志/state/journal + `NEW-analysis.json`）。

### 14.2 Fresh-install 配置生成（新功能前置）— **发现并修复；最终候选 PASS**

- **BUG（旧 FE21ACD6 与 5CC9F63F 均复现，既有缺陷）**：当 `-test\config` 中不存在 `savesync-common.toml`（全新安装/删配置）时，客户端启动期崩溃，config 不会生成、到不了标题。崩溃：`java.lang.NullPointerException at net.neoforged.neoforge.common.ModConfigSpec$ValueSpec.test(ModConfigSpec.java:1120)` ← `ModConfigSpec.correct` ← `ConfigTracker.createDefaultConfig(ConfigTracker.java:224)`。根因（mod-h 确认）：`defineInList("sameCommit"/"behind", …)` 的 validator `List.of(...)::contains` 对缺失键传入的 `null` 调 `ImmutableList.indexOf(null)` → NPE；只在“缺键生成默认”时触发。证据：`runs/e2e-new-00-config/crash/`（5CC9F63F 首次）、`e2e-new-00b-config/crash/`（清空 config 重试）、`e2e-new-00c-oldjar-default/crash/`（旧 FE21ACD6 同样失败）。
- **修复后验证**：
  - `5E9E1F12`（`e2e-new-02-freshconfig`）：删除全部 savesync 配置后启动不再崩溃；13:45:33 生成 `savesync-common.toml` 8327B、10 个 section；关键默认值：`managedRemotes=["https://github.com/Mr-J-D-J/Structure-1.git"]`、`includePclVersionSaves=false`、`sameCommit="confirm"`、`behind="confirm"`、`startupTimeoutSeconds=20`、`[helper] enabled=true, pollSeconds=15, timeoutSeconds=3600`；到标题。
  - `EC4F24BC`（`e2e-new-03-freshconfig`）：同样删除配置后启动，13:54:10 生成 8327B 默认配置，不崩、无新 crash report；默认值同上（`includePclVersionSaves=false, sameCommit/behind=confirm, startupTimeoutSeconds=20, pollSeconds=15, timeoutSeconds=3600`）；截图 `NEW-03-fresh-config-installed-list.jpg`。
  - **结论：fresh-install 默认配置生成 BUG 已修复，5E9E1F12/EC4F24BC PASS**。默认配置生成后 `managedRemotes` 是默认 Structure-1；E2E 后续把 `managedRemotes` 改为本地 bare（其余保留默认）继续测试。

### 14.3 N1 默认扫描（`includePclVersionSaves=false`）— **PASS（配置+启动扫描）**

- 生成的默认配置 `includePclVersionSaves=false`（§14.2）。
- 所有新 jar 启动扫描均为 `共 7 个存档：受管 1（本地 bare 时）/未受管（远程不匹配）1/无 .git 5`（7 个 = 当前 `-test\saves` 下的 7 个世界）；未出现跨版本世界。注：本轮未在 `/savesync scan` 的命令回显里重新核对“根目录仅当前实例”（旧 jar 曾见 `根目录：当前实例 → …\saves`），该命令级核对记为可选补测项。

### 14.4 Config 界面翻译修复 — **PASS**

- `模组 → SaveSync → 配置 → SaveSync 公共配置`：分组标题 `常规…`、`远程仓库与分支…`、`扫描范围…`、`脏工作区策略…`、`Git 认证与超时…`、`分片与分批阈值…`、`额外排除规则…`、`界面按钮…`、`安全边界…`（第 10 组 helper 在滚动区下方，截图未含；lang 各 98 键、配置 `[helper]` 三键已落盘）；按钮 `打开…设置…`；进入“常规”：`启用 SaveSync`、`打开世界前自动拉取`、`退出世界后自动推送`、`聊天栏提示`，值 `开`，中文 tooltip，无 `savesync.configuration.*` 原文。截图：`runs/e2e-new-00d-config-existing/{config-list.png,config-general-edit.png}` → `NEW-01/02-*.jpg`。修前旧 FE21ACD6 的 raw-key 现象记录于 §12.5，已解决。

### 14.5 门禁 20s：倒计时/进度条/取消确认/继续等待/取消中止/超时警告 — **PASS（5E9E1F12；T10 代码在 EC4F24BC 未改，未重复跑）**

触发环境：`managedRemotes` 与 `SyncE2E` origin 改为 `https://127.0.0.1:19418/repo.git`；本机 `Start-BlackholePort.ps1 -Port 19418`（accept 连接后永不响应，黑洞日志有 `ACCEPTED`）；因 HTTPS 远程需 token，在 `-test\config\savesync-token.txt` 写入**纯假占位串**（`e2e-dummy-token-…`，仅发往本机黑洞，非真实凭据；测试后删除）。`startupTimeoutSeconds=20`（默认）。

- **无 token 错误屏（顺带）**：未放 token 时 fetch 立即因 TokenProvider 拒绝：`无法安全同步此存档 / fetch 失败（未修改本地 HEAD/工作区，可重试）：未配置 GitHub token... 错误码 AUTH_MISSING`，按钮 `重试 / 返回存档列表 / 仍要进入（不同步，不推荐）`。截图 `NEW-04-gate-auth-missing.jpg`。
- **倒计时 + 进度条（e2e-new-gate-cancel）**：假 token + 点“重试”→ 13:49:08 fetch → 黑洞 ACCEPTED 13:49:09 → 截图 `NEW-05-gate-progress-18s-stage1.jpg`：`正在检查并同步存档…`、`阶段 1/3 · 正在连接远端并检查更新（fetch）…`、进度条约 20%、`剩余 18 秒`、`进度按等待时间估算，非真实下载字节进度`、`取消` 按钮、底部 `SaveSync 自动同步门禁 · 存档[SyncE2E] · 世界尚未打开`。
- **取消确认 + 继续等待 + 真正取消**：点 `取消` → 确认窗 `中止同步并返回存档列表？` 说明“不会打开世界；若更新已应用已完成部分保留（不会回滚）；选择‘继续等待’可回到同步界面继续倒计时”，按钮 `中止并返回存档列表` / `继续等待`（`NEW-06-gate-cancel-confirm-dialog.jpg`）→ 点“继续等待”恢复：`阶段 3/3 · 正在应用更新并校验文件…`、`剩余 3 秒`、进度约 93%（`NEW-07-gate-resumed-3s-stage3.jpg`；证明确认窗期间暂停计时、继续从暂停处恢复）→ 再点 `取消` → `中止并返回存档列表` → 回到标题（`NEW-08-gate-after-confirm-cancel-title.jpg`）。日志 13:49:43 `打开前同步已取消（用户中止/返回）：[SyncE2E] 已请求中止后台操作，cancelRunning=true；不会进入世界`；**无** `进入受管世界`/世界加载；HEAD 仍 `e6259d97`、status clean、远端未变；未启动 helper。
- **20s 超时 → `无法连接 GitHub`（e2e-new-gate-timeout，同一游戏实例世界列表双击 SyncE2E 行进入；13:51:32 fetch，黑洞 ACCEPTED 13:51:32.868）**：截图 `NEW-09`（阶段1/3，剩余18秒）、`NEW-10`（阶段3/3，剩余5秒）、`NEW-11-gate-timeout-github-unreachable.jpg`：红色 `无法连接 GitHub`；正文 `20 秒内未完成更新检查，请检查网络后重试。已自动中止本次更新检查（不会打开世界）。若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。`；按钮仅 `重试` / `返回存档列表`（**无**“仍要进入”）。13:51:52（正好 20s）日志：`[WARN] 打开前更新检查超时（20 秒）：已请求中止后台操作，cancelRunning=true；不会打开世界 [SyncE2E]` + `[WARN] [SyncE2E] 无法连接 GitHub：20 秒内未完成更新检查，已中止本次同步；未打开世界。` 点“返回存档列表”回到 `选择世界` 屏（`NEW-17` 前一步截图 `gate-05-after-return-to-list.png`）；HEAD 未变、status clean。→ **超时/取消/警告/不进入/返回 全部 PASS**。
- 注：单次点击世界列表行后立刻点“进入选中的世界”未触发进入（按钮可能尚未生效）；**双击 SyncE2E 行可稳定进入**（后续冲突场景也用双击）。非模组问题，仅自动化操作记录。

### 14.6 N4 helper 独占 + 独立推送 + 托盘日志 — **PASS（5CC9F63F 与 EC4F24BC 各一次）**

**5CC9F63F（e2e-new-01）**：13:42:06 fetch → 13:42:07 `BEHIND_CLEAN 54c3e861→160de424`/`FAST_FORWARDED` → 进入世界；13:42:12 `helper 已启动：pid=22828，parentPid=22112，pollSeconds=15，…`（进程 `javaw.exe -cp …savesync-0.1.0.jar dev.savesync.helper.PushHelperMain --repo … --parent-pid 22112 --interval-seconds 15 --state-dir …\config\savesync\helpers --tray true`；state `config/savesync/helpers/294f7ea84b010583.state.json`，phase=`WAITING_FOR_GAME_EXIT`）；helper 日志 `helper started … intervalSeconds=15 tray=true dwellSeconds=6`、`traySupported=true`、`[NOTIFY] … trayShown=true`、`[STAGE=WAIT]`。
- **退世界回标题（13:43:18）**：latest/savesync.log：`世界已关闭；已交给独立 helper，待游戏进程退出后提交推送…` + `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper…跳过进程内 autoPush`；**没有** `世界已关闭，开始后台自动提交与推送…`；remote 仍 160de424、helper 仍 WAITING/存活（`NEW-12-helper-exclusive-title-after-savequit.jpg`）。
- **点“退出游戏”（13:43:53 `Stopping!`）**：helper 13:43:58 `[STAGE=GAME_EXITED] parentPid=22112 is no longer alive` → NOTIFY → `[STAGE=SYNC_BEGIN]` → `[STAGE=PUSHING]` → `[END] 17 files` → 13:44:00 `PUSH 160de42..e6259d9 HEAD -> main` / `PUSH_DONE` / `[END] 完成` → `[STAGE=SYNC_DONE] commitsCreated=1 batchesPushed=1 pendingRemaining=0 localHead=e6259d97 remoteHead=e6259d97` → `SYNC_OK` → `[NOTIFY] title=SaveSync 同步完成 | body=已提交并推送 1 个提交。 | trayShown=true` → `[STAGE=DWELL] 6s` → `[STAGE=DONE] exitCode=0 traySupported=true`；helper 进程退出。git：本地=origin/main=bare=`e6259d97`，status clean；远端 89 files、禁传 0。证据 `runs/e2e-new-01/helper/`。

**EC4F24BC（e2e-new-c02 复入 + 14:03:59 退世界、14:04:11 退出游戏）**：新 helper pid 3248（`started` 日志含 `timeoutSeconds=3600 resume=false journal=…`；启动时 `[STAGE=CANCEL] ignored stale control requestId=…` 正确忽略旧取消请求）；退世界 14:03:59 同样 `已交给独立 helper…跳过进程内 autoPush`；退出游戏后 14:04:21 `GAME_EXITED` → 14:04:23 commit `ca4cbe5e`（14 files）→ 14:04:25 `PUSH 2097c33..ca4cbe5 HEAD -> main` → `SYNC_DONE/SYNC_OK` → NOTIFY trayShown=true → `DONE exitCode=0` 14:04:31；本地=origin/main=bare=`ca4cbe5e`，status clean，禁传 0。证据 `runs/e2e-new-c02/helper-final/`、`NEW-helper-EC4F24BC-c01c02.log`。

**托盘**：helper 日志 `traySupported=true`、每次 `[NOTIFY] … trayShown=true`（等待/游戏退出/同步完成/已取消/同步失败等通知）；**cua 只能截应用窗口，无法截取系统托盘气泡** → 记为“日志证实已调用托盘显示（trayShown=true）、视觉未验证”。`taskkill`/强杀游戏路径未作为必测项（按 lead 最终裁决，helper 独占正常回标题→退出游戏路径已充分证明独立推送）。

### 14.7 N5 慢推送冲突 + 等待/再次点击/取消回执/再进入（EC4F24BC）

构造：`Enable-SlowPush.ps1 -DelaySeconds 180` 给 bare `hooks/pre-receive` 装 `sleep 180`（已用临时仓库验证 hook 生效）；`e2e-new-c01` 进世界（pre HEAD=remote=`e6259d97`，13:56:10 fetch/UP_TO_DATE_CLEAN，13:56:12 进入，13:56:16 helper 22948 启动）→ 13:57:09 Esc→“保存并退回到标题屏幕”（日志 `已交给独立 helper…跳过进程内 autoPush`）→ 13:57:33 点击“退出游戏” → helper 13:57:47 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`，创建 journal `.git/savesync/push-journal.json`（runId bcc8052c…），13:57:49 commit `2097c330`（15 files/14.28MiB），13:57:51 `PUSH 2097c33…` 进入 pre-receive（hook START 13:57:51，sleep 至 14:00:51）。

- **新游戏 + 冲突界面**：`e2e-new-c02` 13:57:53 启动；13:58:28 启动扫描 `受管 1/远程不匹配 1/无 .git 5`，启动补推检查 `启动补推跳过：后台 helper 正在处理该存档（阶段=正在提交并推送（PUSHING），helperPid=22948，gamePid=22748，最近心跳=刚刚…）`；13:58:37 双击 SyncE2E → **`SaveSync · 后台同步冲突`**：标题 `存档正在后台同步推送`；正文 `存档 [SyncE2E] 正在后台同步推送（阶段：正在提交并推送），为避免读写冲突，暂不能进入。后台 helper: PID 22948，最近心跳 1 秒前；正在提交并推送存档（autoPush 进行中）…`；说明「等待（返回存档列表）」不取消后台推送，返回世界列表、稍后重新点击（helper 结束/退出后自动放行）；「取消后台推送」请求中止当前与后续批次，已成功推送批次无法撤回（不会 force 回滚），本地提交保留，下次游戏退出/启动或 autoPush 会继续推送；按钮 `等待（返回存档列表）` / `取消后台推送`；底部 `SaveSync 后台同步冲突保护 · 存档[SyncE2E] · 世界尚未打开`。→ 截图 `NEW-13-conflict-screen-helper-pushing.jpg`。
- **等待路径**：点 `等待（返回存档列表）` → 13:59:15 日志 `后台同步冲突：用户选择等待（不取消后台 helper、不进入世界），返回世界列表：[SyncE2E] 阶段=正在提交并推送（PUSHING）…`；界面回到**标题**（因本局由 quickPlay 触发，previousScreen=Title；若从世界列表进入则返回世界列表）→ 截图 `NEW-14-conflict-wait-returned-title.jpg`；未打开世界；helper 仍在推送、未取消。
- **再次点击同一存档**：标题→`单人游戏`→选择世界（SyncE2E 第一行，显示 `Arnis World 1: 肇庆市 / SyncE2E (2026/12/30 13:57)`）→双击 → 13:59:33 再次 `发现后台同步 helper 正在处理该存档…先显示冲突界面` → 第二张冲突界面（`最近心跳 刚刚`，`NEW-15-conflict-screen-second-click.jpg`）。
- **取消后台推送**：点 `取消后台推送` → 13:59:50 `已请求取消后台推送：requestId=98bb6723-c827-4cad-9e93-018a679f7e49，…stateKey=294f7ea84b010583` → **<0.9s** 收到 `status=CANCELLED, message=已取消后台推送；已推批次与本地提交保留（1 个本地提交已保留）` → 界面直接进入 `后台同步已取消`（未捕捉到 REQUESTING 中间帧，因 ack 太快）：`已中止当前与后续批次（后台 helper 回执 CANCELLED）。后台说明：已取消后台推送；已推批次与本地提交保留（1 个本地提交已保留）…请点击“返回存档列表”，稍后重新点击该存档即可进入。` 按钮 `返回存档列表`（截图 `NEW-16-cancel-ack-cancelled-screen.jpg`）。helper 日志：`[STAGE=CANCEL] control cancel received requestId=… phase=PUSHING` → `[STAGE=CANCEL] journal phase=CANCEL_PENDING requestId=…` → `cancel budget=21s` → `cancelRunning confirmed` → `[CORE] [ERROR] autoPush 失败 stage=PUSH code=CANCELLED: 等待 git 进程被中断…` → `SYNC_DONE success=false errorCode=CANCELLED commitsCreated=1 batchesPlanned=1 batchesPushed=0 pendingPushed=0 pendingRemaining=1 elapsedMs=122419 localHead=2097c330 remoteHead=(none)` → `STAGE=CANCELLED … localCommitsKept=true` → `NOTIFY title=SaveSync body=已取消后台推送；已推批次与本地提交保留。 trayShown=true` → DWELL 6s → `DONE exitCode=0` 13:59:56；helper 进程退出。state=`CANCELLED, final=true, commits=1, batchesPushed=0, pendingRemaining=1, errorCode=CANCELLED, localHead=2097c330, remoteHead=(空)`；control/ack 文件与 journal 见 `runs/e2e-new-c02/cancel-evidence/`（`push-journal.CANCELLED.json`: phase=CANCELLED, plannedBatches=1, pushedBatches=0, pendingBatches=1, batches[0].state=COMMITTED）。→ **取消 UI/回执/helper 终止/本地提交保留 PASS**，但见 §14.8 阻断 bug。
- **返回存档列表**：点 `返回存档列表` → 14:00:33 `后台同步冲突：离开冲突界面（查看取消结果后返回），返回世界列表（未打开世界）` → 回到 `选择世界` 屏（因本次从世界列表进入；`NEW-17-after-cancel-return-world-list.jpg`）。

### 14.8 🚨 发布阻断 BUG：取消回执 CANCELLED 后实际 git push 未终止，稍后仍更新远端与本地 origin/main

- 取消时刻（13:59:50）：helper 报 `cancelRunning confirmed`、`autoPush` 以 `CANCELLED` 返回，`batchesPushed=0, pendingRemaining=1, remoteHead=(none)`；state/journal 均为 CANCELLED、0 批已推/1 批待推；helper 13:59:56 退出；UI 显示“后台同步已取消／已中止当前与后续批次／本地提交保留”。
- **但**：`pre-receive` 慢 hook 在 `sleep 180` 结束后 14:00:51 记录 `END … pre-receive pass`；随后 **bare `refs/heads/main` 从 `e6259d97` 变为 `2097c330`（ref mtime 14:00:51）**；本地 `.git/refs/remotes/origin/main` 也在 **14:00:51** 变为 `2097c330`，reflog 记录 `2097c33… update by push`；本地 HEAD=`2097c330`、status clean、`origin/main`=`2097c330`。⇒ 被“取消”的 `git push` 客户端/子进程实际继续运行至 hook 结束并成功推送。
- **根因（lead/core-h 已确认并定位）**：`GitClient` 的 destroy 未杀 git 进程树（`git-receive-pack`/`sh`/`sleep` 继续跑）→ 取消后远端仍被更新；core-h 正在修（需递归 `ProcessHandle.descendants().destroyForcibly()` 并等待，按实际终态写 state/journal/回执；必要时 UI/文档明确“取消不撤销已发送推送”）。
- 证据：`runs/e2e-new-c02/cancel-evidence/`（`294f…state.json/ack/control`、`push-journal.CANCELLED.json`、`savesync-helper.log`、`savesync.log`、`origin-main-reflog.txt`、`origin-main-ref.txt`、`slow-push-hook.log`）；精选 `final/NEW-cancel-*`、`NEW-helper-EC4F24BC-c01c02.log`。
- **T14 关联影响**：取消后远端实际已收到提交、本地 origin/main 亦更新，故“取消后本地保留待推/下次续推/CANCEL_PENDING→继续取消”路径在此环境下被绕过/失真；**T14 journal/续推/续取消/超时场景待 core-h 修复后的新 jar 再实测**。

### 14.9 取消后再次点击进入（user-visible 恢复）— **PASS，但受 §14.8 影响**

- 此时 remote/origin/main/HEAD 已因 bug 变为 `2097c330`；从世界列表双击 SyncE2E：14:03:00 `fetch origin main` → 14:03:01 `UP_TO_DATE_CLEAN local=2097c330 remote=2097c330` → 进入受管世界（`加载地形中…` → 世界内，`NEW-18-reentered-inworld-after-cancel.jpg`）；14:03:05 新 helper pid 3248 启动（`ignored stale control requestId=98bb6723…` 正确忽略旧取消；state WAITING）；且启动日志无冲突/无旧 helper 阻塞（旧 helper 已终态/退出）。→ **取消后重新点击可进入 PASS**；但“本地有 pending 提交→门禁 AHEAD 续推”并未真正走到（远端已被 bug 更新），待修复后复测。

### 14.10 T14 待复测清单（**未执行/待新 jar**；截至 14:10）

1. **取消真正生效**：慢 pre-receive（90–180s）→ 冲突界面取消 → helper 回执/state/journal 与实际一致；等过 hook 时长后 bare main **不得**出现该提交；本地 HEAD 保留该提交、origin/main 不变；helper 终止；`batchesPushed`/`pendingRemaining` 与事实一致；随后重开：门禁 `AHEAD` 续推该提交并进入，本地=远端 clean。
2. **T14 ① CANCEL_PENDING → 「上次取消尚未完成」/「继续取消并返回」**：修复后若取消在 4s ack 内未完成/helper 仍存活，先 4s ack 超时回列表 → 下次点击显示“上次取消尚未完成” → 点继续取消 → 等待回执/超时 → 回列表；超时/CANCEL_FAILED 保持 CANCEL_PENDING；成功/helper 退出后重新点击正常门禁。备选轻量构造（mod-h 建议）：手工写 `config/savesync/helpers/<key>.state.json`（PENDING/CANCEL_PENDING 与存活 PID）+ `push-journal.json`（phase=CANCEL_PENDING）直接测 UI 路径（不经真实慢 push）。
3. **T14 ③ 分片推送未完成（TIMED_OUT/INTERRUPTED/FAILED/ACTIVE journal 且无活跃 helper）**：显示“分片推送未完成 / 已推 k/N 批，剩余 m 批… 预计继续推送约 T”，按钮「继续推送并返回」（`HelperLauncher.launchResume --resume --timeout-seconds … --journal-file …` 后台 helper）与「取消推送」（journal→CANCELLED→回列表）；下次点击→`resume helper`（gamePid=当前、PUSHING）应显示冲突界面；`--resume` 从 CANCELLED/TIMED_OUT 续推修复需验证。构造：`[helper].timeoutSeconds=60` + 慢 hook 等 ~60s helper 总超时；或 core helper CLI `--timeout-seconds 10`（CLI 允许 5..86400）直接对同仓库跑，或写 TIMED_OUT journal 后启动游戏点存档。
4. **已完成/ACK ALREADY_DONE 路径**：push 在取消请求前已完成 → 回执 `ALREADY_DONE` / 界面 COMPLETED（本轮未单独触发；终态后重新点击正常门禁已由 §14.9 覆盖——旧 helper 终态/退出后放行）。
5. **`isHelperStarted` 终态修复**（13:49:18）：helper 已终态但仍在 6s 通知 dwell 时退回世界/重进，不应再被误判“待推送”；新 jar 复测。
6. **回归**：新 jar fresh-config、helper 正常独占推送、EC4F/最终 jar 门禁 20s（T10 在 5E9E 已验证；若最终 jar 有改动需重跑关键项）；新 jar 下 PlainWorld/OtherRemoteWorld 实际进入回归（旧 FE21ACD6 已 PASS，本轮新 jar 仅启动扫描分类验证）。

### 14.11 当前环境/状态（14:10）

- 无 java 游戏进程（c02 已退出、helper 已 DONE）；当前 `-test\mods\savesync-0.1.0.jar` = EC4F24BC；`config\savesync-common.toml` 为 §14.2 默认生成后仅改 `managedRemotes=[本地 bare]`（其余默认：startupTimeoutSeconds=20、helper enabled=true、pollSeconds=15、timeoutSeconds=3600、includePclVersionSaves=false）；`config\savesync-token.txt` 假占位已删；slow hook 已 `Disable-SlowPush` 移除；黑洞 job 已终止；helper state/ack/control 文件来自 c02（已归档到 `runs/e2e-new-c02/helper-final/`、`cancel-evidence/`）；journal `.git/savesync/push-journal.json` 来自 c02 正常推送（已归档）。SyncE2E HEAD=origin/main=bare=`ca4cbe5e`，clean；远端 89 files（含 3 个自动推送提交 2097c330/ca4cbe5e 等）；`-test` 其他世界未动（本轮未进入 PlainWorld/OtherRemoteWorld）。

---

## 15. 最终候选 C88F1EC6（G-03/G-04 修复）与收尾状态（2026-12-30 18:23）

### 15.1 最终 jar 与代码状态

- **最终发布 jar**：`C88F1EC68A75C40C91EFFD8EA46330F104F92E1BCD9C2168E73CC17101531094`，392,151 B，18:08:43（与 18:07:49 候选字节一致）；builder-h 最终 clean build（`--no-build-cache`）**159/159 测试 GREEN、28 suites、7m18s**；已 push，main=`992b554923a4649e61b7ccfd875f4afda00f8ad4`。`-test\mods\savesync-0.1.0.jar` 已装为 C88F1EC6（SHA 已核对）。
- 含：G-03 杀整棵 git 进程树（`GitClient.destroy` 多轮快照 descendants→逆序强杀→有界等待 ≤5s）；G-04 取消后用 `ls-remote` 实际远端对账（不读过时 origin/main；`remoteGetUrls` ignoreCancel）；`PushResult` 对账字段（`outcomeUnknown`）；T14 journal/续推/续取消/超时；T10 门禁 20s；helper 独占；Config 翻译；fresh-config NPE 修复。**EC4F24BC 作废，仅作发现取消 bug 的历史候选记录；5E9E1F12/5CC9F63F 同理仅作历史。**

### 15.2 最终 jar C88F1EC6 实机已完成项

1. **fresh-config 简回归 — PASS**：`e2e-fix-00-freshconfig`（18:08:38 启动，无 config、无 quickPlay）：18:09:04 生成 `savesync-common.toml` 8327B、10 sections；不崩、到标题；默认值：`managedRemotes=["https://github.com/Mr-J-D-J/Structure-1.git"]`、`includePclVersionSaves=false`、`sameCommit="confirm"`、`behind="confirm"`、`startupTimeoutSeconds=20`、`[helper] enabled=true`、`pollSeconds=15`、`timeoutSeconds=3600`。证据：`runs/e2e-fix-00-freshconfig/{generated-default.toml,analysis-freshconfig.json}`、`final/NEW-fresh-default-C88F1EC6-generated.toml`、`final/NEW-C88F1EC6-fresh-analysis.json`；随后退出游戏（18:10:15 `SaveSync 已退出`）。
2. **A（受管世界打开前自动拉取）+ helper 启动 — PASS（C88F1EC6）**：`e2e-fix-c01`（18:11:02 启动，pid 21968；fresh Setup：local d336b3d0 落后 remote 7d786a56 marker）：18:11:26 启动扫描 `受管 1/远程不匹配 1/无 .git 5`；18:11:35 `fetch origin main` → 18:11:36 `BEHIND_CLEAN local=d336b3d0 remote=7d786a56` → `FAST_FORWARDED`/`merge --ff-only` → `进入受管世界`；18:11:39 `helper 已启动：pid=11204，parentPid=21968，pollSeconds=15`；helper 日志 `traySupported=true`、`[NOTIFY]… trayShown=true`、`[STAGE=WAIT]`；state=`WAITING_FOR_GAME_EXIT`；18:11:49 世界加载完成（49.99s）。证据：`final/NEW-C88F1EC6-c01-pull-and-helper.log`、`NEW-C88F1EC6-c01-helper-state-paused.json`、`runs/e2e-fix-c01/state/pre/state.json`、`runs/e2e-fix-c01/evidence/`。
3. 慢 pre-receive hook 120s 已安装（18:11:00，`Enable-SlowPush.ps1 -DelaySeconds 120`）但**尚未触发**：因游戏仍在世界内、helper 仍 WAITING（helper 只在父进程退出后才 autoPush），无 push 开始、无远端更新。

### 15.3 未完成项（锁屏阻断；如实记录）

- **G-03 实机复测（最终 jar 慢 pre-receive 取消）— BLOCKED**：原计划：Esc→“保存并退回到标题屏幕”→退出游戏→helper 检测父进程退出（poll 15s）→提交+push 进入 120s pre-receive→立刻重开 `e2e-fix-c02` 点 SyncE2E→冲突界面→取消→等过原 hook 时长（+10s 余量）验证：bare main 与本地 origin/main 仍=`7d786a56`、无残留 receive-pack/hook/sleep 进程、helper 退出、state/journal 对账一致（CANCELLED / pending 1 / remoteHead=base）、本地新提交保留；随后重开验证 AHEAD 续推进入。
  - 实际：18:13:10 前台 = `LockApp | Windows 默认锁屏界面`（cua 窗口截图为白屏 `f08e1343…`，非游戏画面）；按约定**停止一切 UI 输入**；游戏 pid 21968 留在世界内、helper 11204 WAITING、hook 未触发；**锁屏后未强杀、未再操作**。桌面至 18:23 仍锁屏（`Wait-DesktopUnlock` watcher 运行中）。
- **取消后重开 AHEAD 续推 / T14 TIMED_OUT→“分片推送未完成”→继续推送并返回→冲突→完成 / CANCEL_PENDING→“继续取消” / ACK ALREADY_DONE（已完成）/ ACK 超时-FAILED 重试 — 未实机执行（待解锁/待测）**。
- **helper 完整正常独占推送在 C88F1EC6 上未跑完**（仅启动+WAITING；完整流程已在 5CC9F63F 与 EC4F24BC 实机 PASS——同一 helper 代码路径；最终 jar 增加的是取消/对账修复）；**托盘气泡视觉未验证**（日志 `traySupported=true`/`trayShown=true`）。
- 新 jar 的 C 回归（PlainWorld/OtherRemoteWorld 实际进入）未重跑；启动扫描分类正确（受管 1/远程不匹配 1/无 .git 5）；旧 FE21ACD6 C PASS 仍有效。

### 15.4 解锁后的续跑/收尾步骤（若仍有机会）

**若桌面解锁且现场仍在**（游戏 pid 21968 在暂停/世界内，helper 11204 WAITING，120s hook 已装未触发）：聚焦游戏窗口→Esc→点击“保存并退回到标题屏幕”→确认日志 `已交给独立 helper…跳过进程内 autoPush`、remote 仍 7d786a56→点击“退出游戏”→helper 检测退出（≤15s）→`GAME_EXITED→SYNC_BEGIN→PUSHING`、commit 新 SHA、`PUSH …` 进入 pre-receive（`state/slow-push-hook.log` START）→立即 `Launch-TestInstance.ps1 -RunId e2e-fix-c02 -World SyncE2E`（无 hook 移除！）→等 ~45–50s 至冲突界面（`NEW-13` 样式）→点 `取消后台推送`→等 ≤8s（4s+宽限）至结果屏→核对 ack/state/journal/helper 退出→**等待至 hook START+120s+15s 后**核对 bare main 与本地 origin/main 仍=`7d786a56`、无残留 git receive-pack/sh/sleep；`git -C SyncE2E rev-parse HEAD` 保留新提交、status clean→移除慢 hook（`Disable-SlowPush.ps1`）→点结果屏返回→世界列表双击 SyncE2E→门禁 `AHEAD` 续推→进入→核对本地=origin=bare=新提交 clean→退世界回标题→退出游戏→helper 正常推送→helper DONE exit0、local=remote clean→收尾（见下）。
**若 watcher 到期仍锁屏（安全收尾）**：仅强杀测试进程 `Stop-Process -Id 21968 -Force`（Minecraft -test）与 `Stop-Process -Id 11204 -Force`（helper），确认无 java/javaw 残留；`Disable-SlowPush.ps1` 移除 hook；删假 token（如存在）；`-test\config\savesync-common.toml` 保持 `managedRemotes=[本地 bare]`（或按 lead 决定）；`git -C SyncE2E fetch origin main` 后若工作区/HEAD 与远端不一致（`-test` 世界在锁屏前被打开导致 dirty/本地未提交；HEAD=7d786a56=远端），保持/清理测试改动并以 `git status` 记录；归档 final 并报告“锁屏阻断未复测”。**不影响正式实例/D 原始存档。**

### 15.5 自动化/其他交叉证据（不能替代实机）

- `test-logs/run-g5-180549.log`（已复制到 `final/FINAL-automation-run-g5-180549-G-group.log`）：test-h G 组 4/4 PASS——G-01/02/03（pre-receive 取消后等 9s 远端未动）/G-04（post-receive 窗口取消对账为已推送 success/NONE/pending=0）。
- builder-h：最终 clean build 159/159（28 suites）；mod-h 夹具 39/39、mod 单测 63/63；core-h harness 8/8 + 单测 24/24；fresh-config NPE 回归 F-08 PASS。
- 自动化/夹具覆盖了 G-03/G-04 的逻辑预期，但**最终 jar 的“真实客户端慢推取消→等过 hook 时长→远端/对账”仍待实机复测**（本次锁屏未完成）。

### 15.6 最终证据清单（`test-logs/e2e/final/`，18:23 时 83+ 文件 / ~4.46MB，无 jar/zip）

- 旧基线 FE21ACD6（§12）：`E2E-REPORT.md`、`F01-*`/`F02-*`/`FC*` JPG、`FE21ACD6-analysis.json`、`FE21ACD6-savesync-extract.log`、`FE21ACD6-latest-extract.txt`、`01/02/03-baseline-*.jpg`、`baseline-02-log-extract.txt`、`candidate-2FD8EE8E-*`、`state-*.json(.gz)`、`setup-state.json`、`marker-from-device-b.txt`、`remote-main-sha.txt`、`C-analysis-controls.json`、`A-*`。
- 新需求历史候选（§14）：`NEW-01`…`NEW-18` JPG（Config 翻译、fresh-config、门禁进度/确认/恢复/超时、冲突界面/等待/取消/返回/重入）、`NEW-helper-5CC9F63F-*`、`NEW-helper-EC4F24BC-*`、`NEW-cancel-*`（journal/ack/control/origin reflog/slow hook）、`NEW-fresh-default-*.toml`、`NEW-savesync-extract.log`、`NEW-analysis.json`。
- 最终候选 C88F1EC6（§15）：`NEW-fresh-default-C88F1EC6-generated.toml`、`NEW-C88F1EC6-fresh-analysis.json`、`NEW-C88F1EC6-c01-pull-and-helper.log`、`NEW-C88F1EC6-c01-helper-state-paused.json`、`NEW-C88F1EC6-lockscreen-block.txt`、`NEW-C88F1EC6-final-status.json`、`FINAL-automation-run-g5-180549-G-group.log`；原始 `runs/e2e-fix-00-freshconfig/`、`runs/e2e-fix-c01/`（`state/pre`、`evidence/`）。
- 说明：`test-logs/e2e/runs/` 中未压缩 PNG、`backup/*.jar`、旧 jar 备份、jstack/jvm-args 不纳入提交；`final/` 无 jar/zip。

### 15.7 一句话最终结论

**旧最终 jar FE21ACD6：A/B/C/D 实机全 PASS（§12）。2026-12-30 新需求：门禁 20s 倒计时/进度/取消确认/继续等待/取消返回/超时“无法连接 GitHub”、helper 独立推送（日志托盘）、慢推冲突界面/等待/取消回执 UI、以及 fresh-config 修复均已实机 PASS；开发中发现并修复了两个阻断级问题——fresh-install 无配置 NPE（最终 jar C88F1EC6 实机复测 PASS）与“取消后台推送后 git 进程树未死、远端仍被更新”（EC4F24BC 实机复现，修复后自动化 G-03/G-04 4/4 PASS、159/159 绿，但**最终 jar 的真实客户端慢推取消复测因 18:13 桌面再次锁屏未完成，标 BLOCKED/待解锁**）；T14 journal/续推/续取消/超时实机场景与托盘气泡视觉验证未完成。**


### 15.8 锁屏阻断后的安全收尾（2026-12-30 18:36，最终）

桌面自 18:13 起持续锁屏（lead 18:35 确认仍锁，最终发布已完成：main=`18158fc9f48a371e2a88c58d6e5602869942fe68`、CI #13 SUCCESS、artifact=jar C88F1EC6；builder 已把本报告 §15 终稿入库）。按 lead 指示执行**安全收尾**（仅操作测试进程/测试数据）：

1. **终止测试进程**：确认 pid 身份后，先 `Stop-Process -Id 11204 -Force`（helper javaw，`PushHelperMain`）→ 再 `Stop-Process -Id 21968 -Force`（`-test` Minecraft java，`@runs/e2e-fix-c01/jvm-args.txt`）；仅这两个进程。随后核查：无 `javaw`；无带 `e2e-fix`/`1.21.1-NeoForge_21.1.268-test`/`PushHelperMain` 的 java；仅剩 Gradle daemon pid 868（`org.gradle.launcher.daemon.bootstrap.GradleDaemon`，非游戏/非 helper，未动）。
2. **慢 hook**：`Disable-SlowPush.ps1` 已移除 `savesync-e2e.git/hooks/pre-receive`（`slowHook=False`）；`E:\save-sync-mod-test\e2e\state\slow-push-hook.log` 仅见 `START 18:11:00?` 的安装记录——**实际无 START/END pre-receive 执行记录**（helper 从未开始 push）。
3. **配置/假 token**：`-test\config\savesync-common.toml` 的 `managedRemotes=["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]`（其余保持 C88 默认：includePclVersionSaves=false、startupTimeoutSeconds=20、helper enabled=true、pollSeconds=15、timeoutSeconds=3600）；`config\savesync-token.txt` 不存在（假 token 仅用于 5E9E 门禁测试，早已删除）。
4. **SyncE2E 归位**：强杀时世界在界内（15 项 dirty/未跟踪测试写入）；`git reset --hard HEAD` + `git clean -fd` 清理；移除 `.git/savesync`（无 journal 生成）；最终 `HEAD=origin/main=bare=7d786a563f79240c37938ef4c7a1b63c53b2c39d`、`git status --porcelain` 空、clean。`config\savesync\helpers` 中 c01 的 WAITING state 已归档后删除（`runs/e2e-fix-c01/evidence/`、`final/NEW-C88F1EC6-c01-helper-state-paused.json`）；`logs\savesync-helper.log` 保留（1349B，c01 helper 启动/WAITING 证据）。
5. **结论不变**：**最终 jar C88F1EC6 的 G-03 慢推取消实机复测 = BLOCKED by lock screen / 未执行（已安全清理现场）**；T14 journal/续推/续取消/超时实机 = 未执行。该修复的自动化证据：G-03/G-04 4/4 PASS（`final/FINAL-automation-run-g5-180549-G-group.log`）、最终 clean build 159/159 GREEN；实机复测可在解锁后按 §15.4 用 `Setup-E2E` 重新准备环境再跑（旧现场已收尾，不再保留运行中游戏/helper）。E 盘收尾后约 846MB 空闲。


---


---

## 16. 2026-12-30 晚：归档重开（Archive & Reopen，T19/T20）E2E（CLI 真实 GitHub 流程 PASS；UI 锁屏未执行）

> **状态（21:35 更新）**：**真实 GitHub 流程（worker → Actions → Release → force push → COMPLETED；以及 ADOPT）已用真实 `archive-e2e` 测试分支验证 PASS**（候选 jar `ACD654C0…`，CLI 路径；run2/release 经 workflow-h 独立 48 项核对 PASS）；**桌面自 ~20:13/20:39 起持续锁屏（`LockApp`）→ 所有 UI 实机交互（`/savesync archive` 命令、5s 确认屏、Block 屏、Mismatch/ADOPT 屏、进入重开存档）未执行，标 BLOCKED by lock screen**。本节与 §15（C88F1EC6）为不同功能/不同 jar；§15 不变。
>
> 契约：`docs/ARCHIVE-REOPEN.md` v1（T15–T21）。授权（lead）：真实 Structure-1 **非 main 测试分支 `archive-e2e`**（小型独立 root 树：workflow + seq0 + 紧凑世界快照 25 files/4.33MB）；测试 release/tag `0-<C>-SaveSync-<time>`；**严禁改 main / 碰 E/D 正式存档**；测后清理 test release/tag/分支/临时 refs。真实测试用 `-test` 实例 + 合成存档 `ArchiveE2E` / `ArchiveOldLocal`；真实 token 临时静默放 `-test\config\savesync-token.txt`（不打印/不入日志；测后删）。

### 16.1 被测对象与环境时间线

| 项 | 值 |
|---|---|
| **最终 jar（本轮实测对象）** | **`ACD654C073A15F393CC862864ACB8A48DE4B392B327237C9CD0BD852DE52461D`**（527,719B；最终 clean build 完成 **21:27:18**，与测试候选 21:14:47 **字节一致**；builder-h：**222/222 tests GREEN，38 suites，8m31s**；含 20:54–21:05 archive 核心/worker/screens/命令/门禁 + `ArchiveLauncher` 仅 Windows `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`）。→ **最终 jar 实测（CLI worker 路径）**。此前 `617444C5`（20:56:56）用于 run1 失败复现；`671F8746` 作废。 |
| Structure-1 main（全程未变/未被测试改） | 先 `1908cc8`（v1 workflow）→ `b3e7d01`（v2 校验修复）→ **`384914aa02bd0093fc212f02fdcf97568ac7d24e`**（v3 REST draft/publish 修复；workflow 49,120B / blob `b8b924dc…` / sha256 `a8e74d6d…`）。 |
| 测试分支 `archive-e2e` | v1 `62b78b6`（4.32MB，未用）→ v2 `510c9b7e…`（run1 前）→ v3 **`8a7348317f24946d68eb46915acf3019c1603724`**（run2/ADOPT 前；root 单提交；25 files/4,328,328B；workflow blob `b8b924dc…`；`savesync-archive-seq.txt`=`0\n`；tree `dff1fd3c…`）。run2 成功后 worker force-push 为 C=`adf4db23…`。 |
| 测试存档（仅 `-test\saves`） | `ArchiveE2E`：clone 自 archive-e2e v3（HEAD 8a73483、seq=0、clean）；`ArchiveOldLocal`：独立旧历史（HEAD `bc9f08af…`、seq=0、同 origin/`archive-e2e`、25 tracked、含 `old-local-marker.txt` hash `88266BA6…`）。**E 副本/D 正式未动**（保持 main）。 |
| 配置 | `-test\config\savesync-common.toml` 临时：`managedRemotes=["https://github.com/Mr-J-D-J/Structure-1.git"]`、`branch="archive-e2e"`；原始备份 `test-logs/e2e/backup/savesync-common.toml.before-archive.toml`（测后恢复本地 bare）；假/真 token 仅放在 `-test\config\savesync-token.txt`（测后删）。 |

### 16.2 真实归档 — run1 失败（workflow v2 bug）与 worker 失败路径

- **run1**（CLI worker，jar `617444C5`+env truststore；`ArchiveStore.enqueueArchive` → `ArchiveWorkerMain`；workflow v2 `b3e7d01`；`archive-e2e`=`510c9b7`）：C=`c26db27eee351aa438702b860a55c9e1969a835e`（root；tree e56b08bd；seq0→C 内 `1\n`）；attempted tag `0-c26db27eee351aa438702b860a55c9e1969a835e-SaveSync-2026-12-30-20.58`；staging ref `refs/savesync-archive/b2445f2a-3861-4935-9cc6-c3d6d8dbd07e` 上传 1 片成功；dispatch 成功 → **run 52755356828**（ref=main，display_title 正确）。
- **失败点**：workflow 步骤 Checkout/Validate/Fetch/Package 全 success（zip 1,951,189B、`0-part-001.zip`、`0-SHA256SUMS.txt` 均产出）；**Publish 失败**——v2 用 `gh release create --draft` 产生 untagged draft（URL `…/releases/tag/untagged-8e4ec…`），随后按 `tag_name` 在 releases 列表查不到 draft id：`##[error] could not resolve draft release id for 0-c26db27…-20.58`。workflow fallback cleanup 删除半成品 release id=503939235，日志 `cleanup verified: no release and no tag remain`。
- **worker 失败行为 — PASS**：op `FAILED`、failureReason=`workflow 运行失败（conclusion=failure，run id=52755356828）`；`[STAGE=CLEANUP] 删除 staging ref … exit=0`、删除 tag ref → false（tag 未建）；`[STAGE=FAILED] …（已清理 staging ref/半成品 release；远端目标分支未改动（main 未变））`；`[NOTIFY] SaveSync 归档重开失败 … trayShown=true`；本地 `ArchiveE2E` 仍 HEAD=`510c9b7`、seq=0、clean；远端 main `b3e7d01`、archive-e2e `510c9b7` 未动；无新 commit、无强推。→ 失败/清理行为真实实证。
- **修复**：workflow-h v3（先 `POST /git/refs` 建 tag→C，`POST /releases` 建 draft 直接取响应 id，按 id 上传并校验，`PATCH draft=false`，复核 tag/release/tag→C）；seeder 更新 main→`384914a` 并重建 archive-e2e→`8a73483`；e2e-h 重新 clone 测试存档、清旧 op/worker.lock/log 后重跑 run2。证据：`runs/archive-e2e/run1-failed-state/`、`run-52755356828-logs/`。

### 16.3 真实归档 — run2 **PASS（worker CLI 路径，最终 jar ACD654C0）**

时间线（2026-12-30 本地时间；worker 用 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` 于 CLI 启动，见 §16.5）：enqueue 21:15 → `ARCHIVE_PREPARE`（C=`adf4db23…`；tree `e56b…` 前的新 tree；tag `0-adf4db23…-SaveSync-2026-12-30-21.15`）→ `PRECHECK` 受管/分支/workflow 通过 → `UPLOAD_PLAN` 1 分片（chunkBytes 256MiB；25 tree leaves）→ `UPLOAD_CHUNK` 1/1 → `UPLOAD_FINAL` 推 C 到 staging ref `refs/savesync-archive/beffc790-e42b-4a74-bc27-85c628417c26`（21:16:53）→ `DISPATCH` 21:16:57 → **run 52757949599**（`SaveSync Archive 0-adf4db23…-21.15`，ref=main）→ `WAIT_RELEASE` → **21:18:54 `RELEASE_READY` release id=503958906** → `FORCE_PUSH` 成功 21:19:03（`refs/heads/archive-e2e` → C）→ `FINALIZE` 21:19:06 删除 staging ref exit=0 → **`COMPLETED`（seq 0→1）** → `NOTIFY title=SaveSync 归档重开完成 | body=ArchiveE2E：归档 seq=0 已发布，存档已重开为单提交。 trayShown=true` → `DONE` exit 0（elapsed 165,403ms）。
- **GitHub 端**（e2e-h API 核对 + workflow-h 独立 48 项核对 PASS）：
  - run `52757949599`：conclusion=**success**、head_branch=main、display_title 正确；workflow 日志 SAVESYNC_ARCHIVE_SUMMARY ok=true、tag_sha=target_sha=C、part_count=1、asset_count=2。
  - tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15` → **C=`adf4db23610d6ab88edd612851bb8c786b03eb20`**（`git ls-remote` refs/tags/…==C；仅此 test tag）。
  - release **id=503958906**：draft=false、prerelease=false、tag_name 精确、target_commitish=C、published 2026-12-30T13:18:47Z；assets：`0-part-001.zip` **1,951,189B** / digest `sha256:2d4245848f3590e82a0e0171ab69356796365aa21b6c81c3b80601d5d45740b2`；`0-SHA256SUMS.txt` **81B** / digest `sha256:9145647f…`；内容 `2d4245848f3590e82a0e0171ab69356796365aa21b6c81c3b80601d5d45740b2  0-part-001.zip`。下载后实测 SHA256 与 API digest、SUMS 均一致。
  - **zip**：解压 23 文件 / 4,279,206B（未压缩）== C 树 25 文件减 `.github/workflows/savesync-archive.yml`(49,120B)+`savesync-archive-seq.txt`(2B) 精确相等；**排除违规=0**（无 .git/.github/seq/voxy/session.lock/logs/crash-reports/*.log/*.tmp/*.bak/level.dat_old）；含 `.gitignore`、世界快照（data/region/level.dat 等）。release notes 含 tag/C/requester/archive_seq/恢复说明。
  - **分支**：`archive-e2e` = `adf4db23…`（worker force push）；**main 仍 `384914aa…` 未变**；本 run staging ref 已删（matching-refs 无本 run；workflow-h 的 test-small2 已由 workflow-h 清理）。
- **本地 `ArchiveE2E`**：HEAD=C、branch=`archive-e2e`、`seq=1`、status clean、tracked=25、**仅 1 个 root commit（无父）**、worktree 含 workflow blob `b8b924dc…`、旧历史不在 main、`origin/archive-e2e`=C；op `COMPLETED`，targetSha=C、tagName/releaseId/releaseUrl 正确。
- **证据**：`test-logs/e2e/runs/archive-e2e/run2-cli-archive/`（op.COMPLETED.json、savesync-archive.log、release.json、branches-after.json、run-52757949599.json、run-52757949599-logs/、0-part-001.zip、0-SHA256SUMS.txt、zip-listing.txt）；final 精选 `T19-archive-*`；workflow-h 独立证据 `D:\savesync-work\real\evidence\e2e-run2\`（48/48 PASS）。

### 16.4 真实 ADOPT — CLI worker 路径 **PASS（最终 jar ACD654C0）**

- 以 `ArchiveOldLocal`（旧本地 `bc9f08af`、seq=0、clean、25 tracked、`old-local-marker.txt` hash `88266BA6…`；备份目录当时为空）为旧端；远端 `archive-e2e` 已是 C=`adf4db23…`、seq=1。通过 `ArchiveStore.enqueueAdopt(gameDir, saveDir, "ArchiveOldLocal", remoteSeq=1, remoteMainSha=C, branch="archive-e2e")` 入队（等价 Mismatch 屏“强行覆盖”动作；不触 UI）。
- worker 时间线：21:23:24 `[STAGE=ADOPT]`（remoteSeq=1 remoteMain=C）→ `ADOPT_PRECHECK` 校验 helper/journal/session.lock → `ADOPT_CLONE` `git clone --depth 1 --single-branch --branch archive-e2e` 到 `savesync-archive-tmp/b30b84274f0b8ca1-d9f0ba2d-…` → 21:23:43 克隆校验 HEAD=C seq=1 单 root → `ADOPT_BACKUP` 旧目录整体移动到 `-test\savesync-archive-backups\ArchiveOldLocal-seq0-20261230-212314` → `ADOPT_SWAP` 新克隆换入 `-test\saves\ArchiveOldLocal` → `[STAGE=COMPLETED] ADOPT 完成: save=ArchiveOldLocal seq=1 HEAD=adf4db23 backup=…` → `[NOTIFY] title=SaveSync 归档已采纳 | body=ArchiveOldLocal：已替换为远端归档 seq=1，旧存档已备份。 trayShown=true` → `DONE` exit 0（elapsed 18,882ms）；op `COMPLETED` sub=`SWAPPED`、remoteSeq=1、remoteMainSha/targetSha=C、backupPath/tmpPath 记录、tmp 目录空。
- **核对**：新 `ArchiveOldLocal`：HEAD=C、branch archive-e2e、seq=1、status clean、25 tracked、workflow blob `b8b924dc…`、旧 marker 不在、单 root commit；**备份目录 `ArchiveOldLocal-seq0-20261230-212314`**：78 files、含 `.git`、HEAD=`bc9f08af…`、branch archive-e2e、seq=0、status clean、`old-local-marker.txt` 与 hash 与 ADOPT 前快照**完全一致**；`preHeadMatch=True`、`backupOldMarkerHash == pre.markerHash`。旧历史完整保留在 saves 外。
- 证据：`runs/archive-e2e/run3-cli-adopt/`（pre-adopt-snapshot.json、op.ADOPT.COMPLETED.json、adopt-verification.json、savesync-archive.log）；final `T19-archive-adopt-*`、`T19-archive-pre-adopt-snapshot.json`。

### 16.5 环境/兼容发现（TLS）

- 本机 worker JVM 直连 `api.github.com` 最初报 `PKIX path building failed / unable to find valid certification path`（系统代理/MITM 根证书只在 Windows 证书库，JDK 默认 cacerts 不含）。CLI 测试以 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` 解决（同次 run1/run2 均成功访问 API）。
- mod-h 已在 `ArchiveLauncher` 为 **Windows worker JVM 自动追加** `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`（仅 Windows；Linux/macOS 不加；候选 ACD654C0 起含，探针 `test-logs/mod-h-tls-probe.log` 无参数 PKIX→加参数 200）。**模组经 PCL 启动 worker 时无需额外 env（该路径的 UI 实机未执行，依赖 mod-h 探针与候选字节核对）**；CLI 直启 worker 仍需 env 或手动 `-D`。
- 建议 DEPLOYMENT/FAQ 注明：企业代理/Windows 证书库环境下如出现 PKIX，可设 `JAVA_TOOL_OPTIONS` 或导入 CA；新版 ArchiveLauncher 已自动处理 Windows 根信任库。
- 其他：workflow v3 的 draft 先建 tag→C 再建 release（失败清理只在 tag 仍指向 target 时删）；run2 真实成功已验证此顺序。run 期间曾出现「Publish 步骤日志 JSONDecodeError」但最终 publish OK（workflow-h 已核；仅一次 warning，不影响结果，建议 workflow-h 有空再看该日志噪声）。

### 16.6 未执行 / BLOCKED（如实记录）

> 桌面自 ~20:13 起在多个检查点均为 `LockApp | Windows 默认锁屏界面`（20:36/20:39/20:42/21:24/21:25…；`cua` 窗口截图为白屏，非游戏画面）；按规则锁屏期间不发 UI 输入。以下**均未在本次执行**（不声称 PASS）：
> - `/savesync archive ArchiveE2E` 世界内命令：非目标世界可输入、目标=当前世界聊天栏红字报错、目标受管校验等命令校验/提示。
> - `ArchiveConfirmScreen`：目标名/seq/tag 预览、**「继续」5000ms 倒计时**（<5s 不可点、≥5s 可点）、`取消`/Esc 无副作用。
> - 确认后聊天提示、`ArchiveBlockScreen`（活跃 op 时挡目标/不可打断/唯一“返回存档列表”）、等待 COMPLETED 后进入 `ArchiveE2E`（重开成功世界加载）。
> - `ArchiveMismatchScreen`：进入旧本地 `ArchiveOldLocal` 显示“远程已归档重开（remote seq 1 > local 0）”、取消不改本地、确认“强行覆盖本地并继续”的 UI 触发（ADOPT 语义已由 CLI 等价动作真实验证）、UI 后进入。
> - `archive.enabled=false`、`autoPull=false` 对归档/门禁的影响；`ArchiveCheckingScreen` 归档序号预检屏、失败/断网 UI、托盘气泡视觉（仅日志 `trayShown=true`）；重启续跑/worker 超时中断续跑实机（worker/harness 级由 core-h 9/9 场景覆盖；真实多片由 workflow-h 独立 test-small2 两片验证）。
> - `archive-e2e` 第二次真实归档/第二个 release（若解锁做 UI 才会产生；本次无）。

### 16.7 清理（已执行；21:36 完成）

- **测试 release/tag/分支（远端）**：21:35 仍锁屏（`LockApp`）→ 发 seeder-h “go 清理 run2”；seeder 执行 `Clear-ArchiveE2E.ps1 -ReleaseTags '0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15' -Execute`：删除 release **503958906** → tag `0-adf4db…-21.15` → 分支 `archive-e2e`（保留摘要/核对证据；**main 保持 `384914aa…` 未动**）。21:36 e2e-h API 复核：**branches 仅 `main@384914aa…`**；无 `archive-e2e`；无 `0-adf4db*` tag；无 `refs/savesync-archive/*`；我们的 release 已不存在（仓库另有 workflow-h 的 `test-big1` 负向/多片测试 release `503972127`/tag `test-big1-…-21.26`，已提醒 workflow-h 自行清理，**不属于 T19 e2e 归档**）。E/D 始终 main `384914aa…`，未动。
- **seeder 清理 AFTER（21:35:54）**：`Clear-ArchiveE2E.ps1 -Execute` exit 0、Verified=True；删除 release 503958906 → tag `0-adf4db…-21.15` → `refs/heads/archive-e2e` 成功；同时清掉当时唯一残留 archive ref `refs/savesync-archive/test-big1`（workflow-h 的）。seeder `git ls-remote`/API 复核：**仅 HEAD+refs/heads/main=`384914aa…`**；无 `0-adf4db…` release/tag、无 archive-e2e、无 `refs/savesync-archive/*`；main 前后未变。证据：`test-logs/archive-reopen/platform/{cleanup-evidence.json,cleanup.log,cleanup-targets.json}`（含删除前 release/assets/heads 摘要）。
- ⚠️ 仓库仍留有 **workflow-h 的 `test-big1` 大分片测试 release `503972127` / tag `test-big1-0-2faf4798…-SaveSync-2026-12-30-21.26`**（24×64MiB 分片，共 1,555,494,238B；run 52759531930 success；target `2faf4798…`；**非 T19 e2e 归档**）→ 21:37 lead GO 后 **seeder 已代清**（13:37:31–46Z，exit 0，Verified=True：存 25 assets 摘要 1,555,494,238B → 删 release 503972127 → 删 tag `test-big1-…-21.26`）；**e2e-h 21:40 API 复核最终远端：branches 仅 `main@384914aa…`；releases=0、tags=0、`refs/savesync-archive/*`=0、无 archive-e2e；main 全程未动**；清理摘要证据 `test-logs/archive-reopen/platform/{cleanup-evidence-run2.json,cleanup-evidence-test-big1.json,test-big1-leftover-evidence.json}`。
- **`-test` 侧（21:35:20–21:35:21 完成）**：先归档最终 log/op 到 `test-logs/e2e/runs/archive-e2e/`（`savesync-archive.final.log`、`final-ops/`）；删除 `saves\ArchiveE2E`、`saves\ArchiveOldLocal`、`savesync-archive-backups\ArchiveOldLocal-seq0-20261230-212314`、空的 `savesync-archive-backups` 目录、空的 `savesync-archive-tmp`、`config\savesync\archive\`、`config\savesync-token.txt`；`logs\savesync-archive.log` 移入 run 目录；**config 从 `test-logs/e2e/backup/savesync-common.toml.before-archive.toml` 恢复**：`branch="main"`、`managedRemotes=["E:/save-sync-mod-test/e2e/remote/savesync-e2e.git"]`、`includePclVersionSaves=false`、`startupTimeoutSeconds=20`（归档前原状）；`-test\saves` 回到 7 个世界（Arnis World 1/2/3、OtherRemoteWorld、PlainWorld、SyncE2E、测试）；SyncE2E HEAD=`7d786a56…` clean；无 game/helper/worker java；E 约 793MB 空闲。`-test\mods\savesync-0.1.0.jar` 保持 **ACD654C0**（测试候选；最终 clean build 若同字节则同 SHA，由 builder-h 确认）。
- 未清理/保留：`scripts/e2e/{Archive-GitHub,Prepare-ArchiveE2E}.ps1`、`scripts/e2e/archive-cli/*.java`、世界种子 `E:\save-sync-mod-test\e2e\archive\seed-ArchiveE2E`、release 资产下载 `E:\save-sync-mod-test\e2e\archive\release\`、run 日志/Actions 日志、`final/T19-*`（证据）；seeder 的 `test-logs/archive-reopen/platform/*` 与 workflow-h `D:\savesync-work\real\evidence\e2e-run2\` 为交叉证据。

### 16.8 证据清单（T19，`test-logs/e2e/final/`）

- `T19-archive-verification-summary.json`（全部核对汇总）、`T19-archive-release.json`、`T19-archive-SHA256SUMS.txt`、`T19-archive-zip-listing.txt`、`T19-archive-op-COMPLETED.json`、`T19-archive-worker-run2.log` / `T19-archive-worker-run2-and-adopt.log`。
- run1 失败：`T19-archive-run1-failed-worker.log`、`T19-archive-run1-FAILED-op.json`、`T19-archive-run52755356828-publish-log-tail.txt`。
- ADOPT：`T19-archive-adopt-op-COMPLETED.json`、`T19-archive-adopt-verification.json`、`T19-archive-pre-adopt-snapshot.json`。
- 原始运行目录：`test-logs/e2e/runs/archive-e2e/{run1-failed-state,run-52755356828-logs,run2-cli-archive,run3-cli-adopt}`；脚本：`scripts/e2e/{Archive-GitHub,Prepare-ArchiveE2E}.ps1`、`scripts/e2e/archive-cli/{ArchiveEnqueue,ArchiveEnqueueAdopt}.java`。
- 交叉证据（不替代实机 UI）：workflow-h 独立核对 48/48 PASS（`D:\savesync-work\real\evidence\e2e-run2\`）、workflow-h 真实多片 `test-small2`（2 parts + SHA256SUMS，34/34 API 核对 PASS）、core-h JUnit 42/42 + worker harness 9/9（140 checks，mock API+本地 bare，含 archive-e2e 非 main 分支/失败续跑/超时/ADOPT 回滚）、test-h Archive 独立验收 22/22 / mod 单测 88/88 / T16 夹具 49/49（以 test-h 最终报告为准）。

### 16.9 一句话总结（T19）

**真实 GitHub 归档重开主链路已实测通过**：最终 jar（ACD654C0，clean build 字节一致，222/222）的 Archive worker 对非 main 测试分支 `archive-e2e` 完成 C 构造、staging 分片上传、真实 Actions（workflow v3）、Release（tag/assets/SHA256SUMS）、force push 到 `archive-e2e`=C、FINALIZE/COMPLETED，main 未动；真实 ADOPT 将旧本地存档备份到 saves 外并替换为远端 C/seq1；失败路径（run1 workflow v2 bug）worker 正确 FAILED+清理+不误改本地/远端。**因桌面持续锁屏，所有 UI 交互（`/savesync archive`、5s 确认、Block 屏、Mismatch/ADOPT 屏、UI 触发归档/采纳与进入重开存档）未执行（BLOCKED）**，不能据此声称 UI 实机通过。
