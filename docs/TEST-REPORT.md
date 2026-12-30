# SaveSync 独立验收测试报告（TEST-REPORT）

- 版本：v1.2（2026-12-30 21:xx 追加 T17 归档重开独立验收；§1–§9 为首轮 2026-12-29 v1.0 记录；T11–T14 追加部分见 §0；**T17 归档重开独立验收另见 `docs/ARCHIVE-TEST-REPORT.md`**）
- T17 归档重开（2026-12-30，见 `docs/ARCHIVE-TEST-REPORT.md`）：独立验收新增 22 测（`ArchiveReopenAcceptanceTest` 13 + `ArchiveAdoptAcceptanceTest` 4 + `ArchiveContractAcceptanceTest` 5，本地 bare + 独立 mock GitHub API + 独立 JVM worker）全部 PASS；**全量 `gradlew test`（`test-logs/archive-reopen/acceptance/run-full-211711.log`）= 38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**（acceptance 73 + core 39 + helper 20 + mod 88 + Smoke 2；旧 159 基线 +63）。最终 clean build 以 builder-h `docs/logs/build-release.log` 新段为准（详见 ARCHIVE-TEST-REPORT §6）。
- 被测对象：`E:\JavaProjects\save-sync-mod`（NeoForge 21.1.268 / MC 1.21.1，JDK 21）
- 验收口径：需求 prompt §4.2–4.7 + `docs/CONTRACT.md` v0.9.3（默认 allowlist=公开存档仓 `Mr-J-D-J/Structure-1`；`known-public` 仅源码仓 `save-sync-mod`；`voxy/` 彻底排除、大文件零上传零分片）
- 独立原则：验收测试只通过公开 API（`SaveScanner`/`RemotePolicy`/`ScanRoots`/`SyncService` 等）驱动被测实现；期望值来自 prompt/契约而非实现；用系统 `git` CLI、裸仓 `update` hook 日志、独立 SHA-256 作 oracle；不改生产代码；不改真实只读数据；不输出 token。
- 首轮（2026-12-29）结论：**全量 GREEN — 75 tests / 0 failures / 0 errors / 0 skipped**（acceptance 28 + core 17 + mod 28 + Smoke 2）。
- 追加验收（2026-12-30，T11/T13/T14，见 §0）：验收用例扩至 **51**（A7+B16+C3+D2+E5+F7+G4+H4+J1+K1+L1；F 组 = F-01..F-06 + F-08 共 7 个）；全量在 T14 源码上跑出 `run-full3-135215.log` = 155 tests / 154 pass / 1 fail（唯一失败 G-02 为测试时序 oracle，已改确定性 marker 后 `run-g-140235.log` PASS；G-03 PASS；G-04 远端对账 bug 由 core-h 18:02+18:05 修复后 G 组 4/4 PASS，`run-g5-180549.log`；最终以 builder-h `clean build` 全量日志为准，见 §0.6）。

## 0. 2026-12-30 追加验收（T11/T13/T14：新默认/门禁计时/独立 helper/IPC 冲突/journal 超时续推）

### 0.1 范围与口径

- 用户追加需求：① PCL 跨版本扫描默认关闭（`[scan].includePclVersionSaves=false`）；② 门禁 `[git].startupTimeoutSeconds=20`、倒计时/进度条/取消警告/超时“无法连接 GitHub”提示；③ 独立 helper 子进程（进入受管世界成功后启动，轮询游戏进程退出后提交推送+右下角托盘通知）；④ 后台推送冲突保护（本机文件 IPC：state/control/ack、helper 活跃冲突界面、等待/取消后台推送）；⑤ 分片推送 journal + helper 总超时自动关闭 + 续推/续取消（`[helper].timeoutSeconds=3600`、`--timeout-seconds/--journal-file/--resume`、`[helper].enabled=true`/`pollSeconds=15`）；⑥ fresh-config 首次启动 NPE 修复回归。
- 独立验收：不依赖 core-h/mod-h 自证。helper 以**独立 JVM + 仅 `build/classes/java/main` classpath** 启动最终编译产物 `dev.savesync.helper.PushHelperMain`（同时证明 helper 为纯 Java、不依赖 MC/NeoForge），dummy 长睡眠 PowerShell 进程作“游戏进程”，本地 bare 作远端；门禁/journal/IPC 的纯逻辑直接调用公开 API（`GateTiming`/`OpenPolicy`/`HelperConflict`/`HelperLauncher`/`PendingPush`/`PushJournal`/`HelperTimeouts`/`HelperIpc`）。
- 测试源码（test-h 写作用域，未改生产代码）：新增 `acceptance/{HelperCliAcceptanceTest,HelperIpcAcceptanceTest,CancelRunningAcceptanceTest,NewDefaultsAndGateAcceptanceTest,PushJournalResumeAcceptanceTest}.java`；更新 `ScanAllowlistAcceptanceTest`（3 个夹具 helper 改包内可见、A-02 文案“公开存档仓 Structure-1”）；`AcceptanceTestBase`/`AcceptanceSupport` 无新增改动（沿用上轮）。core/helper/mod 测试均为 core-h/mod-h 编写，不计入本报告“独立验收”但计入全量计数。
- 环境：Windows；JDK 21；git 2.54.0.windows.1；E 盘测试根 `E:\save-sync-mod-test`（夹具仅小 bare/clone；G-03 的 hook 进程树与 G-04 的 post-receive 窗口均有限时等待；测试后清理）；本机桌面会话 `SystemTray` 可用（`traySupported=true` 实测）。

### 0.2 全量结果与计数（T14 源码，2026-12-30）

**`test-logs/run-full3-135215.log`（RUN=`testh-final2-135215`，9m42s，155 tests / 154 passed / 1 failed / 0 skipped）**

| 套件 | 测试数 | 通过 | 失败 | 说明 |
| --- | ---: | ---: | ---: | --- |
| acceptance A 扫描/白名单 | 7 | 7 | 0 | 沿用上轮；A-02 文案更新为“公开存档仓 Structure-1” |
| acceptance B 状态机/安全/锁 | 16 | 16 | 0 | 回归通过 |
| acceptance C 分片 | 3 | 3 | 0 | 回归通过 |
| acceptance D 排除/误跟踪 | 2 | 2 | 0 | 回归通过 |
| **acceptance E helper CLI** | 5 | 5 | 0 | T11：E-01..E-05（见 §0.3） |
| **acceptance F 新默认/门禁/冲突** | 7 | 7 | 0 | T11+T13+T14：F-01..F-06 + F-08（F-08 为该轮之后补入，见 §0.3；无 F-07） |
| **acceptance G cancelRunning** | 2 | 1 | 1 | G-01 PASS；**G-02 失败=测试时序 oracle**（见 §0.5；已修，`run-g-140235.log` 通过；G-03 新增后见 §0.4） |
| **acceptance H helper IPC** | 4 | 4 | 0 | T13：I-01..I-04 |
| **acceptance J/K/L journal 超时续推** | 3 | 3 | 0 | T14：J-01、K-01、L-01 |
| core 单测（BatchingAndToken 4 / CancelRunning 4 / ExcludesAndChunking 3 / StateMachine 10） | 21 | 21 | 0 | core-h 测试；含 T14 取消/进程树/对账新增（最终 clean build 时另含 CancelTreeKillAndRaceCoreTest 2 → 23，见 §0.6） |
| helper 单测（HelperIpc 5 / HelperJournal 5 / HelperOptions 5 / TokenSource 5） | 20 | 20 | 0 | core-h 测试 |
| mod 单测（GateTiming 6 / HelperConflict 11 / HelperLauncher 8 / OpenPolicy 6 / PendingPush 8 / SaveSelector 5 / ScanRoots 5 / SyncSettings 7 / TokenProvider 7） | 63 | 63 | 0 | mod-h 测试；含 T11/T13/T14 新键/纯逻辑 |
| Smoke | 2 | 2 | 0 | 回归通过 |
| **合计（run-full3）** | **155** | **154** | **1** | 唯一失败 G-02 已定位为测试固定 1500ms 取消过早；确定性修复后 G 组见 §0.4 |

G-02 确定性修复 + G-03/G-04 增补后验收用例总数 = **51**（A7+B16+C3+D2+E5+F7+G4+H4+J1+K1+L1 = 51）；**最终 `clean build --no-build-cache` 全量 = 159 tests / 0 failures / 0 errors / 0 skipped**（acceptance 51 + core 23 + helper 20 + mod 63 + Smoke 2；见 §0.6）。

### 0.3 覆盖矩阵（独立验收新增用例）

**E 组 helper 独立进程（`HelperCliAcceptanceTest`，5/5 PASS；`run-t11b-132005.log`、`run-full3-135215.log`）**

| 用例 | 覆盖与证据 |
| --- | --- |
| E-01 父活不推送→父死推送+token 不泄漏+tray 降级 | dummy 父进程存活 7.5s（>1 个轮询周期）期间 helper 不退出、不 commit、不 push；杀死父进程后 helper 退出 0 并提交+ff 推送，本地=远端、push 链连续；token 文件（UTF-8 BOM+注释+尾换行）解析成功 `tokenPresent=true`，canary 不在 argv/helper 日志/console/`.git/config`/bare config；`--tray false` 记录 `traySupported=false`；`[STAGE=WAIT]/[GAME_EXITED]/[SYNC_BEGIN]/[SYNC_DONE] success=true/[SYNC_OK]/[DONE] exitCode=0`；`--exclude custom-cache/` 生效、`logs/` 排除、原文件保留工作区 |
| E-02 父已死立即处理+无 token | 父进程先被杀；`--interval-seconds 120` 下 **2102ms** 即完成（不等待整周期）；不传 token 文件/不设 token 环境变量时本地 bare 仍 exit 0、`tokenPresent=false`、推送成功 |
| E-03 `--help` | exit 0；列出全部 18 个关键 flag 与用法/退出码；`-Dfile.encoding=UTF-8` 下中文正常 |
| E-04 失败分支 | (a) allowlist 不匹配（非受管）：exit **1**、`NOT_MANAGED`、零 push、零 commit、本地改动保留；(b) 远端不可达：exit **1**、`PUSH_FAILED/FETCH_FAILED/GIT_FAILED/GIT_TIMEOUT` 之一、离线 bare main 不变、本地 marker/修改保留；日志 `[STAGE=SYNC_FAILED]/[DONE] exitCode=1` |
| E-05 `--tray true` | exit 0、本地=远端；`traySupported=true` 实测（本机桌面会话）；通知失败不得影响结果/退出码 |

**F 组 新默认/门禁计时/helper 启动参数/连接失败/冲突（`NewDefaultsAndGateAcceptanceTest`，7/7 PASS：F-01..F-06 + F-08；`run-t11b`、`run-t14c`、`run-f08-135132.log`、`run-full3`）**

| 用例 | 覆盖与证据 |
| --- | --- |
| F-01 新默认 | `SyncSettings.defaults()`：`includePclVersionSaves=false`、`startupTimeoutSeconds=20`、`helperEnabled=true`、`helperPollSeconds=15`、`helperTimeoutSeconds=3600`；旧默认回归（includeGameSaves=true、autoPull/autoPush=true、allowlist=[Structure-1]、allowPublic=false、fetch 300/push 1800、分片 40/20MiB、分批 512MiB/1500、策略 confirm）；`SaveSyncConfig.java` 源审计：`.define("includePclVersionSaves", false)`、`defineInRange("startupTimeoutSeconds", DEFAULT=20,5,300)`、`[helper].enabled=true`（`.define("enabled", true)`）、`defineInRange("pollSeconds", DEFAULT=15,5,120)`、`HELPER_TIMEOUT_SECONDS`+`defineInRange("timeoutSeconds", DEFAULT=3600,60,86_400)` |
| F-02 默认关闭 PCL 跨版本 | 用 `SyncSettings.defaults()` 字段驱动 `ScanRoots.resolve(currentGd, includeGameSaves=true, includePclVersionSaves=false, extraRoots=[])` → 仅 1 个根/当前实例 2 存档（联机 MANAGED、本地未纳管 NO_GIT），PCL 其他版本存档不出现；显式 `includePclVersionSaves=true` → 2 根/4 存档（其他版本 MANAGED、公开仓 PUSH_BLOCKED）；夹具只读 |
| F-03 GateTiming | 20s 截止=`now+20e9`；`remainingSeconds` 向上取整（20s/19.1s→20、1ms→1、到期/超时→0 不为负）、`remainingMillis`（20_000/19_100/1/0）、进度 0/0.5/1 封顶封底、三阶段阈值（0.33→0、0.34→1、0.71→1、0.72→2）、`stageLabel(-3)==stageLabel(0)`、`stageLabel(99)==stageLabel(2)`、文案互异；`barWidth` 0/满/半/越界/NaN；`clampTimeoutSeconds` 0/4/5/300/301、`clampPollSeconds` 0/4/5/120/121 边界；自定义 7s 预算同样正确 |
| F-04 连接失败分类 | `OpenPolicy.isConnectionFailure`：仅 `(ERROR,FETCH_FAILED)`、`(ERROR,GIT_TIMEOUT)` 为 true；PUSH_FAILED/AUTH_FAILED/RESTORE_FAILED/CANCELLED/NONE 及所有非 ERROR outcome 为 false；null 安全 |
| F-05 HelperLauncher 命令 | 普通 `buildCommand`：`javaExe -cp cp PushHelperMain` + `--repo --parent-pid --interval-seconds --branch --allowed-remote* --push-blocked-remote* --allow-public-remote-sync --token-env --token-file(绝对) --author-name/email --chunk-threshold-bytes 41943040 --chunk-size-bytes 20971520 --push-batch-bytes 536870912 --push-batch-max-files 1500 --exclude* --log-file <gameDir>/logs/savesync-helper.log --state-dir <gameDir>/config/savesync/helpers --journal-file <repo>/.git/savesync/push-journal.json --timeout-seconds 3600 --tray true`（无 `--resume`、argv 无 token 值）；自定义配置值透传（interval 42/timeout 1800/自定义 token 文件绝对化/无额外 exclude）；非法值回退（startup=1→20、poll=1000→15、timeout=10→3600）；`buildResumeCommand` 含 `--resume`、估算 `--timeout-seconds 55`、journal-file 等与普通一致 |
| F-06 HelperConflict 纯逻辑 | 仅“外部+存活+非终态”挡门禁；own WAITING 不挡；**T14 `isActiveBlocker`：本进程自己的 GAME_EXITED/SYNC_BEGIN/PUSHING（resume helper）也挡**；终态 DONE/NO_CHANGES/CANCELLED/FAILED 不挡（含 final=false 但 phase 终态）；已退出 pid 不挡；PID 启动时刻差 >10s 视为复用/已死；`helperStartInstantMs=0` 仅按 pid；心跳 60s 过期但存活非终态仍挡（保守）；helperPid<=0/gamePid<=0/null 边界；`heartbeatStale` 10s 边界；8 个 phase 中文标签互异/null/未知；心跳年龄“刚刚/5 秒前/2 分钟前”；ack `isAckSuccess`(CANCELLED/ALREADY_DONE)/`isAckFailure`(CANCEL_FAILED/NOT_RUNNING)/`isAckMatch`（requestId 不匹配/空/null 拒绝）；`normalizeStatus`；`summary`（null/阶段/pid/心跳/已请求取消/120 字符截断+省略号） |
| F-08 fresh-config NPE 回归 | `SaveSyncConfig.java` 无生效 `defineInList(...)`（`List.of(...)::contains` 对缺省 null 会 NPE；测试自检 `List.of(...).contains(null)` 确实抛 NPE）；sameCommit/behind 为 `.define(..., v -> v instanceof String s && SyncSettings.*_VALUES.contains(s))` null-safe validator；语义验证：null/非字符串/空串/非法值→false，`confirm` 及所有合法值→true；默认 `sameCommitPolicy/behindPolicy=confirm` 合法；测试 classpath 不含 ModConfigSpec（反射探测记录），真实 fresh boot 首次生成默认 TOML 不崩由 e2e-h 实机验证（其报告记录默认配置已生成成功） |

**G 组 cancelRunning 独立验收（`CancelRunningAcceptanceTest`，G-01..G-04）**

| 用例 | 覆盖与证据 |
| --- | --- |
| G-01 慢 fetch 中取消 | `remote.origin.uploadpack` 慢包装（先 touch marker 再 sleep 15）→ 等 marker 出现（fetch 已进入 upload-pack）后 `cancelRunning()` 返回 true；**568ms** 内中断 worker；`state=ERROR/outcome=ERROR/error=CANCELLED/enter=false`；零副作用（HEAD/origin-main/远端/stash/push 日志不变）；空闲 false；解除包装后同一 service 重试 `BEHIND_CLEAN/FAST_FORWARDED` |
| G-02 慢 push 中取消（**确定性 marker**） | `remote.origin.receivepack` 慢包装（先 touch `slow-push.started` 再 sleep 15）；等 marker（receive-pack 已被调用 = commit 必已完成）后 `cancelRunning()`→true；**2344ms** 内返回 `success=false/error=CANCELLED/commitsCreated=1/batchesPushed=0/pendingRemaining=1`；本地提交保留、远端不变、push 日志为空、工作区干净；解除包装后重试补推成功（不重做提交） |
| G-03 慢 pre-receive 取消（E2E 真 bug 回归，`run-g2-140640.log` PASS） | bare `hooks/pre-receive` 记录 sh pid+sleep pid+marker 后 `sleep 6`；`cancelRunning()` 后 worker 迅速返回 `CANCELLED/commits=1/batchesPushed=0/pendingRemaining=1`；**继续等 9s（>6s sleep）**：远端 main 仍==base、`origin/main` 仍==base、update hook 日志为空；hook(sh) 与 sleep 子进程 pid 均不存活；无任何命令行含 `hooks/pre-receive`/bare 路径的残留 `git-receive-pack`/sh/sleep 进程；本地提交与文件保留；删除 hook 后同一 service 重试成功：远端==本地、push 链恰 1 次（base→localHead） |
| G-04 远端已更新后取消（对账回归） | bare `hooks/post-receive` `sleep 3` 拉宽“远端 ref 已更新但 `git push` 尚未返回”窗口；等 update hook 记录且远端 main 已前进（=本地 HEAD）后 `cancelRunning()` 返回 true；期望远端对账为已推送：`remote main==本地 HEAD`、恰 1 次已接受 push、`origin/main` 对账到本地 HEAD、**不得返回 `CANCELLED + pendingRemaining≥1`**（应 success/NONE 或 CANCELLED 但 pendingRemaining=0 且 batchesPushed≥1）；重试 `autoPush` → success+noChanges、`commitsCreated=0/pendingPushed=0`、push 记录不增。**结果：首跑 FAIL（对账无法读取远端→回退旧 origin tracking，见 §0.4）；core-h 修复（`buildEnvironment` 取 origin URL 不再受取消 token 影响，18:02:16 `GitClient` + 18:05 对账基线/`outcomeUnknown`）后 `run-g4-180519.log`/`run-g5-180549.log` PASS（`success=true/NONE/commits=1/batchesPushed=1/pendingRemaining=0`、`origin/main` 对账=local=head）** |

**H 组 IPC 契约与冲突取消（`HelperIpcAcceptanceTest`，4/4 PASS；`run-ipc-132423`、`run-ipc4-132850`、`run-full3`）**

| 用例 | 覆盖与证据 |
| --- | --- |
| I-01 HelperIpc 契约 | `helpersDir=<gameDir>/config/savesync/helpers`；`repoKey`=16 hex 稳定、正反斜杠/绝对相对/`..` 归一/Windows 大小写等价、不同目录不同 key、中文保留；state/control/ack 文件 `<key>.*.json`；`FINAL_PHASES=4`、`PHASES=8`、心跳 2s/轮询 300ms/过期 10s；State 19 字段 roundtrip（PUSHED/COMMITTED/PENDING 批、sha/pushedAtMs、final 字段名）；原子写无 `.tmp-*` 残留；缺失/损坏 JSON→null 不抛；control `action=cancel`；ack 4 种 status roundtrip |
| I-02 WAITING 取消 | dummy 父进程存活期间 helper state `WAITING_FOR_GAME_EXIT/final=false/cancelRequested=false`、helperPid/gamePid/repoPath(repoName=device-b)/helperStartInstantMs 正确；2.6s 后 `updatedAtMs` 刷新（心跳）；写 control → ack `CANCELLED`（requestId 匹配）、state `CANCELLED/final=true/cancelRequested=true`、helper exit **0**；终态后心跳停止；**未执行 autoPush**：零提交零推送、远端不变、本地修改/未跟踪文件保留；`[STAGE=WAIT]/CANCEL/CANCELLED/[DONE] exitCode=0` |
| I-03 PUSHING 取消（首批已推后取消第二批） | 计数器式慢 receive-pack（首批快、第 2 批起 sleep 15）；首批已接受后写 control → **1.6–2s 内** ack `CANCELLED`、state `CANCELLED/final/errorCode=CANCELLED/commits=2/batchesPushed=1/pendingRemaining=1/localHead=HEAD/remoteHead=远端`、exit **0**；本地 `base..HEAD` 提交数=commits；远端=首批 commit 且为本地 HEAD 祖先（连续 ff，已推不回滚/不重写）；本地全部文件保留（含未提交剩余批）；日志 `CANCELLED/localCommitsKept`；解除慢包装重试 `autoPush` → 剩余批+剩余改动全部推完、push 链从 base 连续 ff、已推首批不重复（SHA 作为 new 仅一次、pushedAtMs 不变）、最终远端树含 `.gitignore,level.dat,batch-a/b/c`、本地干净 |
| I-04 ALREADY_DONE / NOT_RUNNING / 退出后无 ack | 同步完成且 helper 在 `--tray true --dwell-seconds 10` 窗口内：control cancel → ack `ALREADY_DONE`（requestId 匹配）、state 仍 DONE、localHead/errorCode 不变、`cancelRequested` 不被置真、exit 0；非 `cancel` action（`pause`）→ ack `NOT_RUNNING`、终态仍 DONE；helper 退出后写新 control → 无新 ack（读到仍是旧 requestId 的 ack），state 保持 final=true/终态（mod 应凭 state.final/pid 存活放行，不等 ack） |

**J/K/L 组 分片推送 journal/超时/续推/续取消（`PushJournalResumeAcceptanceTest`，3/3 PASS；`run-t14c-134956.log`、`run-full3`、`run-g-140235.log`）**

| 用例 | 覆盖与证据 |
| --- | --- |
| J-01 journal 契约+PendingPush+HelperTimeouts | `PushJournal.defaultFile=<repo>/.git/savesync/push-journal.json`、`VERSION=1`、7 phase/4 batch state；`newPlan`（ACTIVE/0 批/runId=planId/createdAt=updatedAt/非终态）；多批 Plan（b1 PUSHED sha+bytes+pushedAtMs、b2 COMMITTED sha、b3 PENDING null；planned=3/plannedBytes=400/pushed=1/pushedBytes=100/pending=2/remaining=300）roundtrip；JSON 字段名（含 `"final"`、`batches[].pushedAtMs/sha`）；原子写无 tmp；lastError 中 canary 脱敏且 journal 无 token；缺失/损坏/非法 phase→null；`isUnfinished`=ACTIVE/TIMED_OUT/INTERRUPTED/FAILED/CANCEL_PENDING，`isFinal`=COMPLETED/CANCELLED；`PendingPush.needsCancelPendingScreen` 仅 CANCEL_PENDING（优先于未完成界面）、`needsUnfinishedScreen` 其余 4 个未完成 phase；`remainingBytes` null 安全；`resumeTimeoutSeconds`=公式（300B→31s、0B→30s）、`cancelTimeoutMs`=公式（300B→21s、0B→20s）；`summary`“已推 1/3 批，剩余 2 批约 300 B，预计继续推送约 31 秒”、`cancelSummary`“…继续取消最长等待 21 秒”、null 占位；`formatBytes`(0/1023/1024/1536/1MiB/3GiB)、`formatDuration`(0/45/60/90/3600/3660)、7 phase 中文标签/未知；`markCancelled`：PUSHED 保留（sha/bytes 不变）、COMMITTED/PENDING→CANCELLED（保留 sha）、pending/remaining 归零、lastError 写入原因；缺失→false；`markResuming`：TIMED_OUT→ACTIVE，沿用 runId/planId/createdAt、批次状态保留；`HelperTimeouts`：常量 3600/60/86400/5；resume `clamp(30+ceil(bytes/524288),30,3600)` 边界（0→30、1→31、512KiB→31、+1→32、20×→50、3570×→3600、5000×→3600、1TiB→3600、3569×→3599）；cancel `clamp(20+ceil(bytes/16MiB),20,180)` 边界（0→20、1→21、16MiB→21、+1→22、160MiB→30、160×16MiB→180、500×→180、159×→179）；`clampTimeoutSeconds` 0/59→60、60、3600、86400、90000→86400 |
| K-01 总超时自动关闭→续推 | **计数器式慢 receive-pack**（第 1 次快→首批成功；第 2 次起 `sleep 15`）。`--timeout-seconds 10`：helper 在 **10965ms** 自动退出 **exit 1**；journal `TIMED_OUT planned=5 pushed=1 pending=4 plannedBytes=264 pushedBytes=192 remaining=72`、batch1 `PUSHED`（sha 192B、pushedAtMs>0）、batch2 `COMMITTED`（sha、pushedAtMs=0）；state `FAILED final errorCode=CANCELLED cancelRequested=false commits=2 batchesPushed=1 pendingRemaining=1 localHead≠remoteHead`；远端 main=首批 commit、push 链 1 次、本地领先且首批为 HEAD 祖先；本地全部文件保留；journal 位于 `.git` 不跟踪/不进远端树/不入 status；日志 `[TIMEOUT]/总超时/TIMED_OUT/[DONE] exitCode=1/traySupported=false` 无 token。解除慢包装后 `--resume --timeout-seconds 60`（不等待父进程；沿用默认 journal）：**exit 0**、日志 resume 语义、`[DONE] exitCode=0`；journal **`COMPLETED planned=3 pushed=3 pending=0 remaining=0 plannedBytes=pushedBytes=264`**（保留 2 批 + 剩余改动 1 批全部 PUSHED，每批 sha+pushedAtMs）；`runId/planId/createdAt` 沿用、batch1 sha & pushedAtMs 原样保留；push 记录 3 次=连续 ff 链（首批仅作 new 一次、不重推）；远端=本地、树含 `.gitignore,level.dat,batch-a/b/c`；state 终态 DONE/error NONE/pendingRemaining 0/localHead=remoteHead=实际 HEAD；本地干净 |
| L-01 取消→journal→续推 + CANCEL_PENDING 续取消 | 计数器式慢 receive-pack 第 2 批 sleep 15 期间写 control：ack `CANCELLED`、exit **0**；journal **`CANCELLED planned=5 pushed=1 pending=4 pushedBytes=192? remaining=79`**（已推首批 PUSHED 保留；未推 batch2 保持 `COMMITTED`+sha+未删本地提交；`pending/remaining` 计数保留；`lastError` 含取消）；state `CANCELLED final cancelRequested=true errorCode=CANCELLED commits=2 batchesPushed=1 pendingRemaining=1 localHead=HEAD/remoteHead=首批`；远端=首批、本地领先、首批为 HEAD 祖先。**保留旧 `control.json` 与旧 ack 直接 `--resume`**：日志出现 `ignored stale control`（回归 core-h 将陈旧判定改为 `requestedAtMs < startedAtMs` 一律忽略、`CONTROL_STALE_TOLERANCE_MS=0`）；exit 0；journal **`COMPLETED planned=3 pushed=3 pending=0 remaining=0`**，runId 沿用；push 链恰 3 次连续 ff（首批 SHA 作 new 仅一次、被取消的 batch2 只补推一次）；远端=本地、树含全部文件、本地干净。`CANCEL_PENDING` 续取消纯逻辑：`needsCancelPendingScreen=true`、`needsUnfinishedScreen=false`；旧 requestId ack 不匹配新请求、`CANCEL_FAILED`/`NOT_RUNNING` 不算成功（仍禁止进入）、仅匹配的 CANCELLED/ALREADY_DONE 才算确认；helper 已死→`markCancelled` 返回 true → phase `CANCELLED`、PUSHED 批保留、COMMITTED/PENDING→CANCELLED、pending/remaining 归零、原因写入 lastError、两界面均不再提示 |

### 0.4 本轮发现/修复的缺陷

1. **【T14 真 bug，E2E 实测 + G-03 独立回归】取消时只杀顶层 git，慢 pre-receive 的 `git-receive-pack`/hook `sh`/`sleep` 子进程继续运行，hook 结束后远端 main 仍被“迟到更新”**。
   - 修复（core-h）：`GitClient.destroy` 改为多轮快照 `process.descendants()` → 逆序先杀后代再杀顶层 → 有界等待（≤~5s）确认整棵树退出并补杀；`PushBatcher.reconcileCancelled`（取消/超时后只读对账：`cleanupLsRemoteHead`=`git ls-remote origin refs/heads/<branch>`、`cleanupCountCommitsAfter`、`cleanupUpdateRemoteTracking`），远端已包含本地 HEAD 时按已推送成功处理（不重复推）。
   - 复测：**G-03 PASS**（`run-g2-140640.log`）：取消后等 9s 远端/origin 未动、hook/sleep pid 均已死、无残留进程、重试恰好 1 次 push。G-01/G-02 回归仍 PASS。
2. **【T14 真 bug（对账实现缺陷），core-h 已修并复测 PASS】G-04：远端 main 已更新为本地 HEAD 后再取消，`reconcileCancelled` 曾返回 `CANCELLED/pendingRemaining=1` 且报“远端 main=旧值”。**
   - 证据（`run-g3-140842.log`）：取消前/后 `bareMain=localHead=lsRemote=6ceba69e`、`originMain=b040eedb`（未更新）；但结果 message 为“取消对账：远端 main=b040eedb，本地 HEAD=6ceba69e，未推 1 个提交”——对账未采用 `ls-remote` 实际远端而落回旧 `origin/main` 跟踪引用。**根因**：`buildEnvironment(network=true)` 构造网络 env 时读取 origin URL 走的是受 `cancelToken` 影响的 git 调用，取消后取 URL 失败 → 对账 `ls-remote` 失败（`remoteKnownByLsRemote=false`）→ 回退旧 tracking。
   - 修复（core-h，18:02:16 `GitClient.java`）：取消后的只读对账（`cleanupLsRemoteHead` 等 `ignoreCancel=true`）构造网络 env 时也能读取 origin URL（不受取消 token 影响），对账使用真实 `git ls-remote origin refs/heads/<branch>`；远端已包含本地 HEAD → 按已推送成功返回并 `cleanupUpdateRemoteTracking` 对齐 `origin/main`。
   - 复测（`run-g4-180519.log`、`run-g5-180549.log` G 组 4/4 PASS）：取消前 `bareMain=localHead=lsRemote=f4886ea7`、`originMain=base`；post-receive 窗口 `cancelRunning()` 返回 true；autoPush 返回 **`success=true/error=NONE/commits=1/batchesPushed=1/pendingRemaining=0`**；`origin/main` 已对账等于 local=remote；重试 `autoPush` → `success=true/noChanges=true/commits=0/pendingPushed=0/pendingRemaining=0`、push 记录仍 1 次；本地干净。
3. **【T13 边界，core-h 已修】陈旧 `control.json` 在取消后 2s 内立刻 `--resume` 时被新 helper 当作本次取消**（`requestedAtMs < startedAtMs - 2000ms` 旧容差过窄）。修复：`CONTROL_STALE_TOLERANCE_MS=0`，`requestedAtMs < startedAtMs` 一律忽略（合法请求在 helper 写出 state 之后写入 → `requestedAtMs >= startedAtMs` 不受影响）；helper 日志 `ignored stale control`。复测：L-01 保留旧 control 直接 `--resume` → COMPLETED，回归通过。
4. **【T13 小 gap，core-h 已修】`autoPush` 的 `PushResult.localHead/remoteHead` 在取消/失败时曾为 null**（PushBatcher 只在成功分支外未填）；已填（PUSHED 首批/本地 HEAD 等），I-03 现断言 `state.localHead=HEAD、remoteHead=远端` 通过。
5. **【fresh-config NPE，mod-h 已修】`SaveSyncConfig` 两处 `defineInList(..., List.of(...))` 在 NeoForge 生成缺省配置时对 null 调 `ImmutableCollections.contains(null)` → 首次启动 NPE**。修复：改为 `.define(..., v -> v instanceof String s && SyncSettings.*_VALUES.contains(s))` null-safe 显式 validator（14:42 落盘）。复测：F-08 源审计+语义回归 PASS；e2e-h 实机 fresh 启动已生成默认配置成功（其报告为准）。

### 0.5 本轮测试侧缺陷与夹具修正（非产品问题）

| 现象 | 根因 | 修正 |
| --- | --- | --- |
| E-03 `--help` 中文断言失败 | 直接 `exec(java ... --help)` 时 Windows 默认 stdout 编码 GBK，被 UTF-8 解码成乱码（ASCII flag 仍匹配） | 加 `-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8` |
| F-02 联机 expected MANAGED got REMOTE_NOT_ALLOWED | 用了 `RemotePolicy.defaults()`（仅 Structure-1），而夹具是本地 bare | 显式 `RemotePolicy(List.of(bare, PUBLIC), List.of(PUBLIC), false)` |
| G-01/G-02 高负载下 `commitsCreated=0`（run-full3 唯一失败） | 固定 `cancelWhileRunning(minDelay=1500ms)` 在并行负载下早于 autoPush 到达 push（卡在 `git diff --cached --quiet` 尚未 commit）→ commits=0 合法；G-01 同理时序敏感 | 慢包装脚本首行写 marker（`touch slow-fetch.started`/`slow-push.started`），测试轮询 marker 出现（= 已进入 upload-pack/receive-pack）后才 `cancelRunning()`；G-02 取消时 commit 必已创建 → `commitsCreated>=1` 与机器速度无关（`run-g-140235.log` PASS：568ms/2344ms） |
| K-01 超时早于首批（pushed=0）/批次假设 ≥4 | 固定 sleep+timeout 竞态；resume 未传 `--push-batch-max-files 1`（默认 50）使剩余改动合并成 1 批 → 总 planned=3（保留 2+1） | 改**计数器式慢 receive-pack**（第 1 次快、第 2 次起 sleep 15），timeout=10s → 确定首批 PUSHED、第二批 COMMITTED；断言按实际 planned=3/pushed=3；补 `--push-batch-max-files` 等 |
| L-01 取消后立即 resume 仍是 CANCELLED / push 次数 4≠3 | ① 旧 control 2s 容差（产品边界，core-h 已修）；② sleep 4 慢包装的孤儿/取消竞态造成额外 push 记录（t14b） | ① 保留旧 control 回归新容差（断言 `ignored stale control`）；② 计数器式慢包装 → push 链恰 3 次：`b6b0→9bde→aa41→ff60` 中含首批一次、批次 2 补推一次、新批一次；core-h 确认 resume 语义=pushPending 1 次+新批 1 次+取消前 1 次=3 次 |
| J-01 `resumePushSeconds(300)=30`/`cancelTimeoutMs=20000` | 未按公式：bytes>0 需 +ceil；300B→resume 31s、cancel 21s；0B 才 30s/20s | 按公式改期望（31/21），摘要文案同步；`resumeTimeoutSeconds(null)=30`、`cancelTimeoutMs(null)=20000` |
| F-05 旧断言不含 `--state-dir/--journal-file/--timeout-seconds/--resume` | T13/T14 新增启动参数 | 增加对应断言与 `buildResumeCommand` 验证；`--dwell-seconds` 仍不传（helper 默认 6）；`settings(...)` 补 `helperTimeoutSeconds`（31 参） |
| F-06 `summary` 截断断言失败 | `"长消息".repeat(40)`=120 字符未超过 120 截断阈值；且总长含前缀不能与原文比长度 | 改 `repeat(50)`=150 字符；断言含前 120 字符+`…`、不含未截断完整消息 |
| F-03 `stageLabel(-3)` 期望与实现不一致 | 原实现 `default→阶段3`；mod-h 已改成 `stage<=0→阶段1、1→阶段2、≥2→阶段3` | 测试补 `stageLabel(-3)==stageLabel(0)`、`stageLabel(99)==stageLabel(2)`；`run-full3` PASS |
| F-08 无法直接实例化 `SaveSyncConfig` | 测试 classpath 不含 NeoForge `ModConfigSpec`（编译期 `无法访问 ModConfigSpec`） | 改源审计（无生效 `defineInList`、null-safe validator 文本）+ 语义等价验证（旧 `List.of.contains(null)` 确实 NPE、新 validator null→false/合法→true）；反射探测记录不可加载；真实 fresh boot 由 e2e-h 实机 |
| `run-full2-133016` 的 2 个失败 | ① `HelperIpcTest` class 13:28:52 早于源码 13:30:22（陈旧编译的中间版）；② `GateTimingTest` 期望 `stageLabel(-3)`→阶段1 而当时实现返回阶段3 | 属于队友测试在 T14 编辑期间中间态；最终 run-full3 中二者均 PASS |
| `run-full2` 的首轮失败（CRLF/.git mtime 等） | 见 §5（首轮记录）；T14 前 `cloneRepo -c core.autocrlf=false`、snapshot 排除 `.git` 目录自身等修复沿用 | 沿用通过 |

### 0.6 最终全量（builder-h `clean build`）与复测状态

- **G 组复测（core-h 修复后）**：`run-g4-180519.log`（G-04 PASS）、`run-g5-180549.log`（**G-01..G-04 4/4 PASS**，BUILD SUCCESSFUL 35s；证据 `test-logs/acceptance/testh-g5-180549/cases/`）。
- **最终 clean build 全量（builder-h 执行，最终证据）**：`gradlew clean build -I tools/init-mirrors.gradle --no-build-cache --console=plain`（18:08:37 启动）→ **159 tests / 0 failures / 0 errors / 0 skipped**（28 个 suite；test-h 在构建结束后从 `build/test-results/test/TEST-*.xml` 独立汇总）：acceptance **51**（A7+B16+C3+D2+E5+F7+G4+H4+J1+K1+L1）+ core **23**（BatchingAndToken 4 + CancelRunning 4 + CancelTreeKillAndRace 2 + ExcludesAndChunking 3 + StateMachine 10）+ helper **20**（HelperIpc 5 + HelperJournal 5 + HelperOptions 5 + TokenSource 5）+ mod **63**（GateTiming 6 + HelperConflict 11 + HelperLauncher 8 + OpenPolicy 6 + PendingPush 8 + SaveSelector 5 + ScanRoots 5 + SyncSettings 7 + TokenProvider 7）+ Smoke **2**。clean build 验收证据目录 `test-logs/acceptance/20261230-100846/cases/`（builder 未注入 SAVESYNC_ACCEPTANCE_RUN，RUN_ID 取 UTC 时间戳；51 份用例日志，含 G-01..G-04 全 PASS、F-08、K-01、L-01）。**最终 build 日志：`docs/logs/build-release.log`（18:17:13，脱敏）头部记录：`BUILD SUCCESSFUL in 7m 18s, exit code 0`、`28 suites / 159 tests / 159 passed / 0 failed / 0 errors / 0 skipped`；`Artifact: build/libs/savesync-0.1.0.jar (392151 bytes)`，**SHA-256 `c88f1ec68a75c40c91effd8ea46330f104f92e1bcd9c2168e73cc17101531094`**（18:08:43，与 18:07:49 候选 jar 字节一致）。说明：该文件同时保留 2026-12-29 首轮 75 tests 的历史段（尾部的 `4m 23s` 一段为首轮记录），以头部 T9–T14 段为准。
- 已确认的中间结果：`run-full3-135215.log` 155/154/1（唯一失败 G-02 测试时序，已修）；`run-g-140235.log` G-01/G-02/L-01 PASS；`run-g2-140640.log` G-01/G-02/G-03 PASS、G-04 FAIL（对账）；`run-g3-140842.log` G-04 复跑同因 FAIL（附 `before/after cancel` 远端状态证据）；`run-g4-180519.log`/`run-g5-180549.log` G-04/G 组 PASS。

### 0.7 未覆盖 / 限制（T11/T13/T14）

1. **G-04 已修复并复测 PASS**（`run-g4-180519.log`、`run-g5-180549.log`、最终 clean build 中 G 组 4/4 PASS）；**`outcomeUnknown`（取消后远端状态无法对账 → journal 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state FAILED、exit 1）无独立 CLI 端到端用例**：需同时满足“push 进行中取消 + `ls-remote` 对账失败 + origin 跟踪引用仍旧”，本地 bare 夹具难稳定构造（core-h 的 `CancelRunningCoreTest`/`CancelTreeKillAndRaceCoreTest` 与 helper harness 覆盖核心路径；按“代码+编译+核心路径测试，unknown 无真实网络 E2E”记录，见 `HELPER-NOTES`）。
2. **取消超时强制退出分支**（取消请求到达后超过 `cancelSeconds(remainingBytes)` 仍未完成 → journal 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state FAILED、helper `halt(1)`）：真实 git 在 `cancelRunning()` 下毫秒级中止，无法用“真正卡住 >20s（小夹具预算下限 20s）”在 CLI 层稳定触发；由 helper 单测（`HelperJournalTest`/harness）与纯逻辑（`CANCEL_PENDING` 判定、`markCancelled` 续取消）覆盖；**未做独立 CLI 的强制超时端到端**（若需要，可用 >20s 的外部不可杀远端/hook 仿真，成本高）。
3. **“续取消：helper 仍活跃”再取消的 CLI 路径**：同样依赖 CANCEL_PENDING 残留；独立验收覆盖了其判定/回执语义（helper 活→仍显示继续取消、旧 ack/CANCEL_FAILED 不解除；helper 死→markCancelled 确认），未做“活 helper + CANCEL_PENDING 下再次写 control → CANCELLED”的完整 CLI 时序（helper 侧由 core-h harness 覆盖；e2e-h 真机场景验证 UI 流程）。
4. **托盘通知视觉**：`--tray true` 在本机 `traySupported=true` 且 exit 0、日志记录正常；**气泡实际显示/文案目视未由 test-h 验证**（e2e-h/人工为准）。
5. **门禁 UI 实机**（20s 倒计时/进度条/取消警告/超时“无法连接 GitHub”/冲突界面/未完成提示/继续取消界面）：`GateTiming`/`OpenPolicy`/`PendingPush`/`HelperConflict` 纯逻辑已独立覆盖；`OpenGateCoordinator`/`SyncGateScreen`/`PendingPushScreen`/`HelperConflictScreen` 的渲染与实际按钮操作由 e2e-h 实机验证（`docs/E2E-REPORT.md` 为准），test-h 未做 GUI 自动化。
6. **`autoPull=false` 时不启动 helper**、helper 启动去重、`helper.enabled=false` 等 mod 运行时行为：由 mod 单测/代码审查 + e2e-h；独立验收只测 `HelperLauncher.buildCommand` 与 helper 自身。
7. **fresh boot 首次生成 TOML**：F-08 为源审计+语义验证；真实首次启动不崩由 e2e-h 实测（其报告记录默认配置已生成成功）。
8. **真实 GitHub 写认证**：仍沿用首轮口径（Structure-1 只读 ls-remote 探测 + seeder 实推；未做 pushprobe）；T14 的超时/取消测试均为本地 bare，不触网、不推真实存档。

### 0.8 复现命令（T11/T13/T14）

```powershell
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'; $env:Path = "$env:JAVA_HOME\bin;$env:Path"
cd E:\JavaProjects\save-sync-mod
# 独立验收新增套件（约 3–4 分钟；不含 core/helper/mod 单测）
.\gradlew.bat -I tools/init-mirrors.gradle test `
  --tests "dev.savesync.acceptance.HelperCliAcceptanceTest" `
  --tests "dev.savesync.acceptance.NewDefaultsAndGateAcceptanceTest" `
  --tests "dev.savesync.acceptance.CancelRunningAcceptanceTest" `
  --tests "dev.savesync.acceptance.HelperIpcAcceptanceTest" `
  --tests "dev.savesync.acceptance.PushJournalResumeAcceptanceTest" --console=plain
# 仅 G 组（取消/进程树/对账）
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.CancelRunningAcceptanceTest" --console=plain
# 最终全量（由 builder-h 执行）
.\gradlew.bat -I tools/init-mirrors.gradle clean build --no-build-cache --console=plain
```

### 0.9 本轮证据索引

| 用途 | 路径 |
| --- | --- |
| T14 全量（155/154/1，G-02 时序） | `test-logs/run-full3-135215.log`；证据 `test-logs/acceptance/testh-final2-135215/cases/` |
| T14 前基线全量（136/134/2 中间态） | `test-logs/run-full2-133016.log` |
| T11 新增 12 测全 PASS（E/F/G） | `test-logs/run-t11b-132005.log`；`test-logs/acceptance/testh-t11b-132005/cases/` |
| T13 IPC 首跑/复跑 | `test-logs/run-ipc-132423.log`（3/4）、`run-ipc4-132850.log`（I-03 PASS）、`run-f06-132914.log`（F-06 PASS）、`run-full3`（I-01..I-04 全 PASS） |
| T14 J/K/L 全 PASS（计数器式慢包装） | `test-logs/run-t14c-134956.log`；`test-logs/acceptance/testh-t14c-134956/cases/` |
| F-08 fresh-config 回归 | `test-logs/run-f08-135132.log`；`test-logs/acceptance/testh-f08-135132/cases/` |
| G-01/G-02 确定性 marker 修复+G-03 | `test-logs/run-g-140235.log`（G-01/G-02/L-01）、`run-g2-140640.log`（G-01/G-02/G-03 PASS、G-04 FAIL）；证据 `testh-g-140235`、`testh-g2-140640` |
| G-04 对账失败证据（含 before/after cancel 远端状态） | `test-logs/run-g2-140640.log`、`run-g3-140842.log`；`test-logs/acceptance/testh-g3-140842/cases/CancelRunningAcceptanceTest--g04*.log` |
| G-04 修复后 PASS / G 组 4/4 | `test-logs/run-g4-180519.log`、`test-logs/run-g5-180549.log`；`test-logs/acceptance/testh-g5-180549/cases/` |
| **最终 clean build 全量（159/159 PASS）与最终 jar** | `docs/logs/build-release.log`（头部 T9–T14 段：BUILD SUCCESSFUL 7m18s、28 suites/159 tests/159 passed/0 fail/0 skip、jar SHA-256 `c88f1ec6…1094`）；验收证据 `test-logs/acceptance/20261230-100846/cases/`（51 份）；XML `build/test-results/test/TEST-*.xml`（28 suite） |
| 编译日志（T11/T13/T14） | `test-logs/compile-new-131804.log`、`compile-new-134539.log`、`compile-new-135205.log`、`compile-new-140550.log`、`compile-new-140550.log` 等 |
| core-h helper harness（T14 timeout/resume/cancel，core 侧） | `test-logs/helper/run-20261230-134917/`（8/8；core-h 提供） |
| e2e-h 实机证据（fresh boot、取消晚完成 bug 复现、新门禁） | `test-logs/e2e/final/`、`docs/E2E-REPORT.md`（e2e-h 提供） |

---

## 1. 最终结果汇总（2026-12-29 19:50–19:54）

| 套件 | 测试数 | 通过 | 失败 | 跳过 | 证据日志 |
| --- | ---: | ---: | ---: | ---: | --- |
| A 扫描/白名单/只读（`ScanAllowlistAcceptanceTest`） | 7 | 7 | 0 | 0 | `test-logs/run-full-195008.log`；单套 `run-scan-192808.log`；A-08 复跑 `run-a08-194728.log` |
| B 状态机/安全策略/锁（`SyncStateMachineAcceptanceTest`） | 16 | 16 | 0 | 0 | `run-full-195008.log`；单批 `run-b3-193757.log` |
| C 大文件分片/还原/更新（`ChunkingAcceptanceTest`） | 3 | 3 | 0 | 0 | `run-full-195008.log`；`run-b3-193757.log` |
| D 排除/保留/误跟踪清理（`ExclusionsAcceptanceTest`） | 2 | 2 | 0 | 0 | `run-full-195008.log`；`run-b3-193757.log` |
| core 单测（`dev.savesync.core.*`：BatchingAndToken 4 / ExcludesAndChunking 3 / StateMachine 10） | 17 | 17 | 0 | 0 | `run-full-195008.log` |
| mod 单测（`dev.savesync.mod.*`：OpenPolicy 5 / SaveSelector 5 / ScanRoots 5 / SyncSettings 6 / TokenProvider 7） | 28 | 28 | 0 | 0 | `run-full-195008.log` |
| Smoke（`dev.savesync.SmokeTest`） | 2 | 2 | 0 | 0 | `run-full-195008.log` |
| **合计** | **75** | **75** | **0** | **0** | `test-logs/run-full-195008.log`（BUILD SUCCESSFUL in 4m 19s） |

- 最终全量运行 ID：`testh-final-195008`；28 个验收用例证据日志：`test-logs/acceptance/testh-final-195008/cases/`（每用例一份 `Class--method.log`，含断言前状态、git SHA、push 链、manifest 内容等）。
- 机器可读结果：`build/test-results/test/TEST-*.xml`（本次全量 13 个 suite = acceptance 4 + core 3 + mod 5 + SmokeTest 1，合计 tests=75、failures=0、errors=0、skipped=0；与 `docs/logs/build-release.log` 一致）。
- 运行环境：Windows；`git version 2.54.0.windows.1`；JDK 21（`D:\JDK\jdk-21.0.11.10-hotspot`）；Gradle wrapper 9.8.2 + `-I tools/init-mirrors.gradle`；测试根目录 `E:\save-sync-mod-test`（最终 E 盘剩余 ~930 MB，未复制完整存档）。
- 说明：本机全局 `core.autocrlf=true`，验收夹具 `cloneRepo` 以 `git -c core.autocrlf=false -c core.eol=lf clone` 保持 LF 逐字节一致（见 §5 测试侧缺陷）。

## 2. 覆盖矩阵与关键证据

### A. 扫描 / 白名单 / 只读不变性（7/7 PASS）

| 用例 | 覆盖点 | 结果与关键证据 |
| --- | --- | --- |
| A-01 URL 规范化 | HTTPS/SSH scp/`ssh://`(含默认端口 22)/`github.com/owner/repo` 简写/git://、大小写、userinfo、`.git`/尾斜杠归一；不同仓/前缀伪装不等价；含密码/换行/相对路径 → `null`；`sanitizeForDisplay` 去 userinfo/query | PASS。`canonical(Structure-1)`/`sameRemote` 全变体一致；非法输入全部拒绝 |
| A-02 默认策略与公开仓闸 | 默认 allowlist=Structure-1（公开存档仓，SSH/HTTPS/大小写/userinfo 变体→MANAGED）；`known-public` 仅 `save-sync-mod` → 默认 `PUSH_BLOCKED_PUBLIC_REPO`；`allowPublicRemoteSync=true` 且入 allowlist 才 MANAGED（含 `ssh://…:22/…` 与无端口正向、`ssh://host:owner/repo` 非法端口负向）；`pushBlockedRemotes` 始终优先；空 allowlist 全拒；pushurl 越界/指向 known-public 拒绝 | PASS。证据见 `testh-scan-192808/cases/ScanAllowlistAcceptanceTest--a02_*.log` |
| A-03 自定义白名单 | SSH/HTTPS 变体命中；伪装/越界（前缀、非 allowlist、pushurl 越界）拒绝 | PASS |
| A-06 扫描分类矩阵 | 受管（SSH/HTTPS/file URI）、前缀伪装、pushurl 越界、无 `.git`、空 remote、含密码 URL（分类拒绝 + originUrl/reason/toString 不泄漏密码）、不存在目录→`PROBE_ERROR` 不抛异常；扫描前后含 `.git` 的夹具快照完全不变（只读铁律） | PASS。快照含 `.git` 全部文件 SHA-256 |
| A-07 PCL 多版本扫描根 | 当前实例根排第一；其他版本 `versions/*/saves`；额外中文根；`EmptyVersion`（无 saves）不成根；关闭多版本仅当前根；`.minecraft` 根布局（`saves`+`versions/*/saves`）；6 个存档分类正确；中文目录/中文存档名；根解析+扫描只读（两段快照） | PASS |
| A-08 真实只读目录 | `save-copy\联机` **现为受管 Structure-1 仓**：`inspect`→`MANAGED`/`hasGit=true`/`managed=true`，origin 归一 `https://github.com/mr-j-d-j/structure-1`；工作区 4,555 文件做 SHA 快照（剪枝 `.git/`，不哈希 2.2 GB 对象库），`.git` 关键元数据（HEAD/packed-refs/index/config/refs/heads/main/refs/remotes/origin/main，共 6 项）前后 SHA 指纹一致；父目录扫描 `[联机:MANAGED]`。`large-test`（origin=`save-sync-demo`，非 allowlist）→`REMOTE_NOT_ALLOWED`/`hasGit=true`/`managed=false`，1,375 项全量快照含 `.git` 不变 | PASS（`run-a08-194728.log`，10 s；`testh-a08-194728/cases/…a08*.log`）。保留“若未初始化则 NO_GIT”兼容分支 |
| A-10 allowPublic 开关与扫描器 | 默认 `PUSH_BLOCKED_PUBLIC_REPO`；显式开关+入 allowlist→`MANAGED`（仅策略层，不触网） | PASS |

### B. 状态机 / 安全策略 / 锁（16/16 PASS）

按 prompt §4.2 语义（UP_TO_DATE_CLEAN=Case1、UP_TO_DATE_DIRTY=Case2、BEHIND_CLEAN=Case3、BEHIND_DIRTY=Case4），用裸仓 `update` hook 记录每次 push 的 `old new ref`，断言连续 fast-forward 链：

| 用例 | 覆盖点与关键断言 | 结果 |
| --- | --- | --- |
| B-01 | up-to-date clean → `UP_TO_DATE_CLEAN`/`NO_OP`；HEAD/提交数/工作区/stash/push 零变化 | PASS |
| B-02 | up-to-date dirty 默认 `NEEDS_CONFIRM` 零覆盖、`KEEP_LOCAL` 零改动、结束 `autoPush` 提交并 ff 推送（本地 marker 保留且进远端树）、显式 `force`→`OVERWRITTEN_LOCAL` 才丢弃且清理未跟踪 marker | PASS |
| B-03 | behind clean → `FAST_FORWARDED`；本地 HEAD=远端提交；仅比 seed 多 1 个提交；父提交=旧 HEAD（非 merge）；新文件到位；无 stash/push | PASS |
| B-04 | behind dirty 默认 `NEEDS_CONFIRM` 不覆盖（远端新文件不得出现、HEAD 不变）；`KEEP_LOCAL`；显式 `OVERWRITE_LOCAL` 才对齐远端并清理 marker；无 stash/push | PASS |
| B-05 | behind dirty + 显式 force（非冲突）→ `FORCE_MERGED`；HEAD=远端、远端新文件到位、本地修改与 marker 保留、stash 已 pop；随后 `autoPush` ff 推送成功 | PASS |
| B-06 | behind dirty + force + stash pop 冲突 → `ERROR/STASH_CONFLICT`；stash 保留且含本地原文 `LOCAL-CONFLICT-LINE`；未跟踪 marker 可恢复（磁盘或 stash^3）；工作区保留冲突内容；远端零变化、无 push | PASS |
| B-07 / B-07b | ahead → `AHEAD_PUSHED`（远端==本地、提交 SHA 不变、一次 ff）；push 被 hook 拒绝 → `AHEAD_PENDING` 保留本地提交，解除拒绝后 `pushPending` 成功且不重做 | PASS |
| B-08 | diverged → `DIVERGED_REFUSED`/`DIVERGED`；HEAD/文件/远端不变、不 push；`force` 同样拒绝 | PASS |
| B-09 | matches_history（工作区=旧提交 tree 且落后）→ `HISTORY_MATCH`/`KEPT_LOCAL` 不覆盖；`force` 不强制 | PASS |
| B-10 | `status()` 只读：本地 dirty 可识别；不联网/不改工作区/不提交；`worldActive` 可观测；`worktreeTree` 与独立 git oracle 一致 | PASS |
| B-11 | fetch 失败（远端目录移走）→ `ERROR/FETCH_FAILED`、零改动；恢复后 `UP_TO_DATE_CLEAN/NO_OP` | PASS |
| B-12 | `worldActive=true` → `startSync`（`ERROR/BLOCKED_WORLD_OPEN/WORLD_OPEN`，CONTRACT §3.4 卫兵 #5 允许）、`autoPush`/`pushPending`/`initManagedSave` 全部拒绝且零改动；`status()` 仍可读；退出世界后 `autoPush` 成功 | PASS |
| B-13 | `session.lock` 被 FileLock 占用 → `startSync` `BLOCKED_WORLD_OPEN/SESSION_LOCK_HELD`；`autoPush` 在 `lockWaitMillis` 内等待后拒绝（实测 ≥300 ms）；释放后恢复 | PASS |
| B-14 | 非受管（无 `.git`/其他 remote/公开仓）拒绝 `startSync`/`autoPush`/`pushPending`/`initManagedSave` 且仓库零写入 | PASS |
| B-15 | `config.remote` 与实际 origin 不一致 → `REFUSED_NOT_MANAGED/NOT_MANAGED` 零改动 | PASS |

### C. 大文件分片（3/3 PASS）

真实文件：`E:\save-sync-save-copy\联机\voxy\2aa037cca4bfa663215bfbe4cb97d4e4\storage\000323.sst`，67,762,129 B，SHA-256 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`（测试自检一致）。

| 用例 | 覆盖点与关键证据 | 结果 |
| --- | --- | --- |
| C-01 voxy 零上传 | 同一 64.62 MiB sst 放 `voxy/…/000323.sst` + 小 voxy 缓存：`autoPush` 仅提交 `.gitignore`；远端树/index 无任何 `voxy/`、无 `.sync-chunks/`、无原始 sst；`.gitignore`/`.git/info/exclude` 含 `voxy/`；`git check-ignore` 命中；远端最大 blob=178 B（`.gitignore`）；本地 voxy 文件原样保留；二次 `autoPush` `noChanges`、不 push | PASS |
| C-02~04/07 非排除路径分片/还原/损坏 | sst 复制到 `bigdata/000323.sst`：manifest `1fe17346d670774a.json`（version=1, id=sha256(path) 前 16 位, original_path, size=67,762,129, sha256=5d1a…, chunk_size=20,971,520, 4 chunks）；分片大小 20,971,520×3 + 4,847,569 = 67,762,129；分片名=内容 SHA-256；拼接 SHA=整文件 SHA；最大 blob=20,971,520 B（恰 20 MiB，全历史可达 blob）；原始 sst 不在 index/远端树；`.git/info/exclude` 含该路径；删除原文件后 `startSync`→`UP_TO_DATE_CLEAN/NO_OP` 并自动还原同 SHA、无 `.sync-restore.tmp`；篡改首片后 `startSync`→`ERROR/RESTORE_FAILED` 且不产出损坏目标文件、不破坏已有文件；修复分片后恢复 | PASS |
| C-05/06 更新/清理/覆盖语义 | sst 追加 1 字节（67,762,130 B）→ 重新分片（新 manifest sha=`30d43680…`，新第 4 片、旧第 4 片被清理，前 3 片内容寻址去重沿用）；A 推送后 B `startSync`→`BEHIND_CLEAN/FAST_FORWARDED` 且远端大文件按新 manifest 覆盖；本地大文件改脏 → 默认 `UP_TO_DATE_DIRTY/NEEDS_CONFIRM` 不覆盖，显式 `OVERWRITE_LOCAL` 才丢弃并恢复远端 manifest 版本、清理旧分片 | PASS |

### D. 排除 / 保留 / 误跟踪清理（2/2 PASS）

| 用例 | 覆盖点与关键证据 | 结果 |
| --- | --- | --- |
| D-01~04 排除与保留矩阵 | 真实样本（真实 `icon.png`/nbt/json/txt/各目录 mca/dat/toml/中文 `.excraft`/`.dat_old` 等）+ 合成中文路径全部进 index 与远端树；`logs/`、`crash-reports/`、`*.tmp/*.log/*.bak`、`voxy/`（小文件+真实 64.62 MiB sst）、`session.lock`、`level.dat_old`、`.DS_Store` 等全部被忽略且不上传；`.gitignore`/`.git/info/exclude` 含受管标记块及 `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old` 规则；排除文件保留在工作区；远端最大 blob < 2 MB；仅改排除文件 → `noChanges`、0 提交、不 push；改核心文件（`level.dat`、`region/中文区域.mca`）→ 提交并 ff 推送，远端 blob 内容逐字一致 | PASS |
| D-05 历史误跟踪清理 | 裸仓 HEAD 已强制跟踪 `logs/legacy.log`、`voxy/legacy-cache.bin`、`session.lock`、`level.dat_old` 且 `.gitignore` 受管块与 HEAD 一致：`initManagedSave` 成功、`alreadyInitialized=true`、0 commit/0 push、pending=0；`git rm --cached` 移除 4 个路径但工作区文件字节原样保留；随后 `autoPush` 一次成功提交清理（不再被 ignored 路径卡住 `git add`），远端树仅剩 `[.gitignore, level.dat, region/r.0.0.mca]`，清理提交 ff 推送；二次 `autoPush` `noChanges` | PASS（修复后；见 §3 产品缺陷 #1） |

## 3. 发现的产品缺陷（已由 core-h 修复并复测通过）

1. **D-05 历史误跟踪清理导致 `autoPush` 阶段 COMMIT 失败（GIT_FAILED）** — 真实产品 bug，验收发现。
   - 复现（修复前 `run-b2-193445.log` / `testh-b2-193445/cases/ExclusionsAcceptanceTest--d05*.log`）：裸仓历史已 `git add -f` 跟踪 `level.dat_old`、`logs/legacy.log`、`session.lock`、`voxy/legacy-cache.bin`，且 `.gitignore` 已含受管排除规则；`initManagedSave()` 成功 untrack（index 移除、工作区保留）后调用 `autoPush()`，批量暂存执行 `git --literal-pathspecs add -A --pathspec-from-file=- --pathspec-file-nul` 报：
     ```
     The following paths are ignored by one of your .gitignore files:
     level.dat_old
     logs
     session.lock
     voxy
     hint: Use -f if you really want to add them.
     ```
     → `PushResult.success=false, errorCode=GIT_FAILED`，远端仍保留误跟踪路径。
   - 修复（core-h，19:36 落盘）：`GitClient.ignoredPaths(...)`（`git check-ignore --stdin -z`）；`PushBatcher` 暂存前剔除“已被 ignored 的历史路径”（其删除已在 index，随批提交生效）；`autoPush` COMPARE 阶段按受管排除谓词计算 worktree tree，避免 HEAD 历史跟踪的 `voxy/logs` 借临时 index 重新出现而被误判 `noChanges`。
   - 复测：`run-b3-193757.log` D-05 PASS；最终全量 `run-full-195008.log` PASS（证据：legacy `36d428ab…` → cleaned `37df6a16…`，远端树 `[.gitignore, level.dat, region/r.0.0.mca]`）。
2. **`extraExcludeRules` 未拒绝 `.sync-chunks/objects/abc`（受保护目录被额外排除规则命中）** — 由 core-h 的 `BatchingAndTokenCoreTest.syncConfigDefaultsAndExtraExcludeRuleSanitization` 暴露，非本轮 acceptance 用例发现。
   - 现象（`run-full-194220.log`）：期望 `[voxy/, *.log, custom/cache/]`，实际 `[…, .sync-chunks/objects/abc]`。
   - 修复：core-h 加固 `ManagedExcludes.isUnsafeExtraRule`（根级 `.git`/`.git/…`、`.sync-chunks`/`.sync-chunks/…` 一律视为危险，含字面量；通配/嵌套由既有 probes 判）。
   - 复测：`run-core-194808.log` 该用例 PASS；最终全量 `run-full-195008.log` core 17/17 PASS。

> 除上述两项外，验收期间出现的失败均为**测试代码/夹具缺陷或并发运行干扰**，逐项定位与修复见 §5；未发现其他产品逻辑不符合契约之处。B-12 的 `worldActive` 下 `state=ERROR` 与 CONTRACT §3.4 卫兵 #5（“卫兵失败不得 fetch”）一致，已按契约接受 `ERROR` 或如实判定，不视为缺陷。

## 4. 非交互认证与密钥脱敏

- token 文件 `E:\save-sync-mod-secrets\github-token.txt` 存在（脚本仅记录 `present=true length=93`，不输出内容）；脚本 `scripts/acceptance/auth-probe.ps1` 通过 `GIT_CONFIG_COUNT/KEY_0/VALUE_0` 仅向子进程 env 注入 `Authorization: basic base64(x-access-token:token)`，token 不进 argv/日志/文件。
- **对 Structure-1 的真实只读认证探测（最新，19:41:05）**：`test-logs/acceptance/auth/auth-probe-20261229-114105.log`
  - `anonymous-ls-remote exit=0 headLines=1`；`authenticated-ls-remote exit=0 headLines=1`；`authenticated-heads=refs/heads/main`；`RESULT=AUTH_READONLY_PROBE_DONE auth-exit=0 refs=1`。
  - 说明：Structure-1 已公开，匿名 ls-remote 也会成功；本探测只证明 token 被 GitHub 接受用于非交互读取、非交互认证通道可用，不单独证明写权限。
- **写认证证据**：按 lead 口径，使用同一 token 的 seeder 已对 Structure-1 实际推送 6 批成功（`test-logs/seed/`，远端 main=`4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`），可作为真实写认证证据；**本报告未对 Structure-1 执行 `auth-probe.ps1 -Mode pushprobe`（需 lead 明确批准，且不应在验收中推真实存档）**。
- 历史日志 `test-logs/acceptance/auth/auth-probe-20261229-110439.log`：19:04 对 `save-sync-mod` 的 `pushprobe`（临时分支推送→删除、main 不变、RESULT=PUSH_PROBE_PASS）。**仅历史证据**：token 后来仅对 Structure-1 有效，该日志不能证明当前对 save-sync-mod 或 Structure-1 的写权限。
- 脱敏覆盖：A-06 断言含密码 URL 的 `originUrl`/`reason`/`toString()` 不含 `sup3rsecret`；`TokenProviderTest` 7 项（env>property>file 优先级、BOM/注释/CRLF、过大/缺失/空/格式非法拒绝、token 文件位于受保护根时拒绝、`toString`/`describeSource` 不泄漏）；`BatchingAndTokenCoreTest` 验证 token 仅经 env 注入、不进 argv/config/日志，缺失 token 在联网前失败。

## 5. 测试侧缺陷与夹具修正（非产品问题，均已修复并复测）

| 现象（首次失败日志） | 根因 | 修正 |
| --- | --- | --- |
| `compileTestJava` 35 errors（`compile-192108.log`） | ① `StandaloneAcceptanceRunner` 需 junit-platform-launcher 但原为 `testRuntimeOnly`；② `Chunking`/`Exclusions` 缺 `assertClean(Path)`；③ `log(String)` 在静态辅助方法中调用；④ Chunking 测试方法未声明 `throws Exception` | builder-h 将 launcher 改为 `testImplementation`；`AcceptanceTestBase.log` 改 `static`、新增共享 `assertClean`、删除 `SyncStateMachine` 私有重复；Chunking 三个方法 `throws Exception` → `compile-192242.log` GREEN |
| A-02 `expected MANAGED but was REMOTE_NOT_ALLOWED`（`run-scan-192306.log`） | 测试用了非法 URL `ssh://git@github.com:Mr-J-D-J/save-sync-mod.git`（`host:port` 中 owner 被当端口）→ 按 CONTRACT §2.3 应返回 `null` 拒绝 | 改 `ssh://git@github.com:22/…`，另补无端口正向与非法端口负向断言；产品无需改 |
| A-07 `expected 5 but was 6`；`endsWith("1.21.1-Other/saves")`；`ADDED PCL/.minecraft/saves` | 夹具实际 6 个存档（断言列表也列 6 个）；Windows 路径反斜杠与硬编码 `/` 不匹配；`before` 快照后为 `.minecraft` 根布局新建了 `saves` | 期望改 6；用 `Path.endsWith`；把前两段只读断言移到新建 `saves` 之前，`fromMcRoot` 另取 `beforeFromMc` |
| 删除目录 `AccessDeniedException: …\.git\objects\…`（`run-scan-192503.log`）及并发互删 | Windows 上 Git loose object 只读，`Files.delete` 被拒；多进程共用固定用例目录 | `deleteTree` 清 `dos:readonly` + 8 次退避重试 + `visitFileFailed` 重抛；`freshCaseDir` 按 `SAVESYNC_ACCEPTANCE_RUN` 隔离为 `work/<runId>/<suite>/<case>` |
| B-01/03/10/11 等判 `UP_TO_DATE_DIRTY`/`BEHIND_DIRTY`（`run-state-1929.log`，11 败） | 本机全局 `core.autocrlf=true`：`clone` 时把种子 LF 转 CRLF，随后 `configureLocal` 写 `autocrlf=false`，刚克隆即被判 4 文件已修改 | `cloneRepo` 加 `-c core.autocrlf=false -c core.eol=lf`（种子仓 `initRepo` 本就 local autocrlf=false） |
| B-01/02/04/08/09/10 `CHANGED .git before=D|… after=D|…`（`run-state-193005.log`） | `snapshot(repo, ".git/")` 未排除 `.git` 目录自身 mtime，`fetch` 写 FETCH_HEAD/index 刷新导致误报 | `snapshot` 对以 `/` 结尾的排除前缀同时排除目录自身（仅 `.git`，不误伤 `.gitignore`） |
| B-03 `expected:<1> but was:<2>` | 提交数公式多 `+1`（快进后本地=base+A=2，seed=1，差=1） | 改为 `commitCount(b)-commitCount(seed)==1` |
| B-04 `expected:<不存在的远端文件不得出现> but was:<null>`；另一处 `1f4099… vs 19895d…` | `assertEquals(expectedStr, null, actual)` 参数顺序写反；`:241` 过时断言（`remoteBefore` 在 A push 前捕获） | 改 `assertNull(readOrNull(...), msg)`；删除过时 `remoteBefore` 断言 |
| B-06 stash 原文断言差尾换行 | `stashFileContent` 走 `gitOk` 会 `strip()`，与带 `\n` 的原文不等 | 按 `strip()` 后原文比较，另保留 stash patch 内容断言；产品 stash blob 本身完整 |
| B-12 `expected BEHIND_DIRTY but was ERROR` | worldActive 卫兵 #5 不 fetch，返回 `state=ERROR, outcome=BLOCKED_WORLD_OPEN, error=WORLD_OPEN` 符合 CONTRACT §3.4 | 接受 `state∈{ERROR, BEHIND_DIRTY}`，保留 outcome/error/零改动断言 |
| C-02/C-05 `manifest.sha256 expected <5d1a…> but was null` | `parseManifest` 正则键名 `[a-z_]+` 不含数字，匹配不到 `"sha256"` | 改为 `[a-z0-9_]+`（manifest 实际含完整 `sha256`） |
| D-01~04 期望文本 vs 二进制乱码 | 夹具用真实 gzip `level.dat`（18,245 B 二进制）覆盖了合成文本 `base-level\n`，随后又追加文本并期望文本 | 复制列表移除 `level.dat`（保留 base 文本夹具），仍纳入 `trackedSamples` |
| A-08 全量失败（`run-full-194220.log`） | seeder 已把真实 `save-copy\联机` 初始化为受管 Structure-1 仓（`.git` 存在、origin=Structure-1）→ 正确返回 `MANAGED`，旧断言仍期望 `NO_GIT`；且全量快照会哈希 2.2 GB `.git` 对象库 | 按当前态断言 `MANAGED/hasGit=true/managed=true` + `sameRemote(Structure-1)`；工作区快照剪枝 `.git/`，`.git` 仅 6 项关键元数据 SHA 指纹；保留未初始化时 `NO_GIT` 分支 → `run-a08-194728.log` PASS（10 s） |
| core 单测 9 败（`run-full-194220.log`） | 多为 core-h 独立 launcher 与 Gradle worker 并发共用固定 `core-h/work` + 测试 oracle 假设错（`loadManifests()` key 是 `original_path`、裸路径 push 不更新 `origin/main`）+ 1 个真实产品 bug（`extraExcludeRules`，见 §3） | core-h 改每 JVM 唯一 root、`deleteTree` 清只读、修 oracle 期望与 `ManagedExcludes`；`run-core-194808.log` 15/17（余 2 为刚修 oracle 的旧编译）→ 最终全量 core 17/17 PASS |
| `clean`/并行 `gradlew test` 时 `NoSuchFileException: build/test-results/test/binary/in-progress-results-…` | 多个 Gradle/独立 launcher 同时写同一 `build/test-results` | 明确由 test-h 独占 gradle test，builder-h 最终 clean build；最终全量一次通过 |

## 6. 未覆盖 / 限制 / 后续

1. **未单独编写 Batch/Init/Redaction 的验收测试类**（时间原因，test-dev 阶段未落盘）：分批 push 的字节/文件数阈值、超大单文件独占批、失败后补推由 core 单测 `BatchingAndTokenCoreTest`（4 项，全 PASS）与状态机 B-07/B-07b、C-05/06、D-05 间接覆盖；`initManagedSave` 由 D-05 与 `StateMachineCoreTest` 覆盖；token 脱敏由 `TokenProviderTest`（7 项）与 `BatchingAndTokenCoreTest` 覆盖。**未覆盖**：真实 2GB 存档级多批 push 的规模/耗时评估；`init` 对非受管/ unborn/已有 HEAD 的完整独立验收矩阵（部分在 core 单测/状态机 B-14/B-15/D-05）。
2. **真实 GitHub 写认证**：未在验收中向 Structure-1 推送（仅 seeder 实推 + 只读 ls-remote 探测）；`pushprobe` 对 Structure-1 需 lead 明确批准，未重复执行。验收的推送均针对本地 bare 远端（含 update hook 注入失败/记录 push 链）。
3. **游戏内 E2E**（`runClient`/`runServer` 的存档进入/退出时机、UI 提示、`setWorldActive` 真实事件）：由 e2e-h 负责（`test-logs/e2e/`、`scripts/e2e/`），不在本报告范围；截至本报告时 lead 反馈 e2e 的 B/C/D 项因用户锁屏处于 BLOCKED 待解锁。
4. **CI（Ubuntu）**：验收测试依赖本地 E 盘夹具；`AcceptanceTestBase.baseBefore` 已加 `Assumptions.assumeTrue(Files.isDirectory(TEST_ROOT))`，CI 无该目录时所有验收用例 **skipped（不失败）**；4 个验收类均标 `@Tag("acceptance")`，builder-h 可在 CI 按 tag 排除。纯策略 A-01/02/03 在 CI 也会被 base 假设跳过；其策略逻辑由 `dev.savesync.core.*` 单测在 CI 覆盖。
5. **只读真实数据**：A-08 对 `save-copy` 工作区做全量 SHA 快照（4,555 文件，约 10 s），`.git` 只做关键元数据指纹；未对 `.git` 2.2 GB 对象库逐文件哈希；`large-test` 全量快照（1,375 项含 `.git`）。测试期间未修改真实 `save-copy`/`large-test`（A-08 前后快照一致）。
6. **E 盘空间**：验收夹具峰值 <200 MB/轮（Chunking 临时复制 1 个 64.62 MB sst + 分片对象，测后 `deleteTree` 清理）；最终 E 剩余 ~930 MB；`save-copy` 初始化（seeder，~2.2 GB `.git`）在验收期间完成，A-08 已按初始化后状态验证。
7. **不作假通过**：无跳过（skipped=0）出现在最终全量；若 CI 环境无 E 盘，仅接受 JUnit assumption 跳过并在 CI 报告中标明。

## 7. 复现命令

环境（PowerShell，Windows）：

```powershell
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
cd E:\JavaProjects\save-sync-mod
```

全量（最终证据，2026-12-29 19:50–19:54，75 tests / 0 fail）：

```powershell
$env:SAVESYNC_ACCEPTANCE_RUN = 'testh-final-195008'
.\gradlew.bat -I tools/init-mirrors.gradle test --console=plain *> test-logs\run-full-195008.log
```

单套验收（任选）：

```powershell
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ScanAllowlistAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.SyncStateMachineAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ChunkingAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ExclusionsAcceptanceTest" --console=plain
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.core.*" --console=plain
```

只跑某个用例（如 A-08，需真实 `save-copy`/`large-test` 存在）：

```powershell
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.ScanAllowlistAcceptanceTest.a08*" --console=plain
```

只读认证探测（不写远端；输出仅 refs/SHA）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\acceptance\auth-probe.ps1 -Mode readonly -RepoUrl https://github.com/Mr-J-D-J/Structure-1.git
```

## 8. 证据索引

| 用途 | 路径 |
| --- | --- |
| **最终全量日志（75/75 PASS）** | `test-logs/run-full-195008.log`（RUN=`testh-final-195008`） |
| 最终验收逐用例证据（28 份） | `test-logs/acceptance/testh-final-195008/cases/` |
| B/C/D 单批通过日志（21/21） | `test-logs/run-b3-193757.log`；`test-logs/acceptance/testh-b3-193757/cases/` |
| A 全套通过（7/7）与 A-08 复跑 | `test-logs/run-scan-192808.log`、`test-logs/run-a08-194728.log`；对应 `test-logs/acceptance/testh-scan-192808/cases/`、`testh-a08-194728/cases/` |
| D-05 产品 bug 修复前复现 | `test-logs/run-b2-193445.log`；`test-logs/acceptance/testh-b2-193445/cases/ExclusionsAcceptanceTest--d05_*.log` |
| core 单测 17（15/17 中间态→最终 17/17） | `test-logs/run-core-194808.log`（中间）、`run-full-195008.log`（最终） |
| 首次全量（A-08 旧断言 + core 并发） | `test-logs/run-full-194220.log`；`test-logs/acceptance/testh-full-194220/cases/` |
| 认证只读探测（Structure-1，最新） | `test-logs/acceptance/auth/auth-probe-20261229-114105.log` |
| 历史 pushprobe（save-sync-mod，仅历史） | `test-logs/acceptance/auth/auth-probe-20261229-110439.log` |
| 编译日志（失败→修复→GREEN） | `test-logs/compile-192108.log`、`compile-192216.log`、`compile-192242.log`、`compile-final-194214.log` |
| 最终机器可读结果 | `build/test-results/test/TEST-*.xml`（clean build 会重建；日志表见 §1） |
| 测试计划与脚本 | `docs/TEST-PLAN.md`、`scripts/acceptance/auth-probe.ps1`、`compare-snapshots.ps1`、`snapshot-tree.ps1` |
| 测试源码 | `src/test/java/dev/savesync/acceptance/{AcceptanceSupport,AcceptanceTestBase,ScanAllowlistAcceptanceTest,SyncStateMachineAcceptanceTest,ChunkingAcceptanceTest,ExclusionsAcceptanceTest,StandaloneAcceptanceRunner}.java` |

## 9. 交接备注

- test-h 于 19:22 接手 task-5（原 test-dev 停止）；仅修改 `src/test/java/dev/savesync/acceptance/**`、`docs/TEST-REPORT.md`、`test-logs/**`；**未改任何生产代码**（`src/main/**` 的 D-05/PushBatcher/GitClient/ManagedExcludes 修复均为 core-h 完成）。
- `StandaloneAcceptanceRunner` 保留为无 Gradle 的兜底运行器（依赖 builder-h 已加入的 `testImplementation 'org.junit.platform:junit-platform-launcher'`）；本轮全部结果由 Gradle `test` 产生。
- 最终全量由 test-h 独占执行（19:50–19:54，期间无其他 javac/test 进程）；之后停止跑 test，由 builder-h 执行 `gradle clean build` 收尾。`clean` 会清空 `build/test-results`，持久证据以 `test-logs/` 为准。
