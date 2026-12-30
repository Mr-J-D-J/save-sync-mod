# SaveSync 后台推送助手（PushHelper）与取消/状态 IPC/推送 journal 说明（HELPER-NOTES）

> 覆盖 task-9（独立 post-exit helper + 取消当前同步）、task-13（`HelperIpc` 状态/取消 IPC、冲突门禁数据面）、
> task-14（`PushJournal`、总超时、`--resume` 续推、取消超时→`CANCEL_PENDING`/继续取消、`HelperTimeouts`）。
> 写作用域：`src/main/java/dev/savesync/helper/**`、`src/main/java/dev/savesync/core/**`（最小改动）、
> `src/test/java/dev/savesync/helper/**`、`src/test/java/dev/savesync/core/**`、`test-logs/helper/**`、本文。
> 模组侧的冲突门禁 UI/配置（`[helper].timeoutSeconds` 等）见 `MOD-NOTES.md`；本文只描述 helper/core 实际实现与协议。
> 最后更新：2026-12-30 15:20（core-h）。

## 1. 文件与职责

| 文件 | 职责 |
|---|---|
| `helper/PushHelperMain` | 独立进程入口 `main` + 可测试 `run(args,out,err)`：参数→日志/托盘→（可选 IPC）state+watcher→等待父进程或 `--resume`→token→`SyncService.autoPush(PushProgress)`→journal/state/ack/通知→dwell→exit |
| `helper/HelperOptions` | CLI 解析/校验/默认值/`--help`；`toSyncConfig(tokenSupplier)`；`effectiveJournalFile()` |
| `helper/HelperLog` | 线程安全日志：`--log-file` 追加 UTF-8 + 控制台镜像；行格式 `[UTC ISO] [LEVEL] [STAGE=...] msg`（无 stage 省略）；所有文本经 `Log.sanitize` |
| `helper/TokenSource` | token：env 优先，否则 token-file 首条非空非 `#` 行；UTF-8 BOM 兼容；缺失/空/超 64KiB→null（不抛） |
| `helper/ParentWatch` | `ProcessHandle` 父进程存活检测（启动时刻防 PID 复用）；`waitForExit` 启动即检查、已死立即返回 |
| `helper/TrayNotifier` | `java.awt.SystemTray`+自绘 32×32 图标+`TrayIcon.displayMessage`；失败/headless/`--tray false` → `traySupported=false` 仅日志；通知失败不影响结果/退出码 |
| `helper/HelperIpc` | 本机文件 IPC 协议：`repoKey`、state/control/ack 路径、`State/Control/Ack` record、读/原子写、`writeControl`、`writeState/writeAck`、常量（`markCancelled/markResuming` 属于 `PushJournal`） |
| `helper/HelperState` | helper 侧 state 状态机：原子写、2s 心跳、终态落盘；`onCancelRequest`（WAITING 直接终态/可取消运行中）；ack 写入 |
| `helper/HelperTimeouts` | 共享超时公式：`resumePushSeconds`、`cancelSeconds`、`clampTimeoutSeconds` + 常量 |
| `helper/PushJournal` | journal 数据/文件：`Plan`/`Batch` record、`read/write/defaultFile/fileFor/markCancelled/markResuming/isUnfinished/isCancelPending`、phase 常量 |
| `helper/JournalTracker` | union 内部类（包级）：实现 `core.PushProgress`，维护 journal 内存态并在每次变更原子写；resume 合并旧批；`complete/finishPhase/markCancelPending/cancelBudgetMs` |
| `core/PushProgress` | 进度钩子接口（`onPlanned/onBatchCommitted/onBatchPushed`，默认空实现） |
| `core/SyncService.autoPush(PushProgress)` | 新重载（旧 `autoPush()` 等价 null）；卫兵/锁/取消语义不变 |
| `core/PushBatcher` | 计划/commit/push 时回调 `PushProgress`；取消时结果构造用缓存 `lastLocalHead/lastRemoteHead` + `safeTryRevParse`（见 CORE-NOTES §8） |
| `core/SyncService.cancelRunning()` | 取消当前 startSync/autoPush/pushPending/initManagedSave（不永久关闭；随后可重试） |
| `core/GitClient.CancelToken` | 区分 `close()` 永久取消与 `cancelRunning()` 单次取消；`end()` 清本次中断标记 |

## 2. 启动方式（模组如何调用）

同一个 `savesync` jar 内、**零外部依赖**（只 JDK + `dev.savesync.core`）；模组可从 classloader 定位 jar/classes 根，
用 `java -cp <jar 或 build/classes/java/main> dev.savesync.helper.PushHelperMain ...` 启动。也可只用 main classes 目录启动
（本 harness 即如此：`-cp <main classes> dev.savesync.helper.PushHelperMain`）。

模组启动时（已由 mod 侧实现，见 MOD-NOTES）建议附加紧凑 JVM 参数：
`-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`（本 harness 全程使用；实测见 §9）。

### 2.1 正常模式（等待游戏退出）

```
--repo <abs> --parent-pid <current game pid> [--interval-seconds 15]
[--branch main] [--allowed-remote URL]... [--push-blocked-remote URL]...
[--allow-public-remote-sync true|false] [--token-env SAVESYNC_GITHUB_TOKEN] [--token-file <abs>]
[--author-name SaveSync] [--author-email savesync@localhost]
[--chunk-threshold-bytes N] [--chunk-size-bytes N] [--push-batch-bytes N] [--push-batch-max-files N]
[--exclude RULE]... [--log-file <abs>] [--state-dir <abs>] [--journal-file <abs>]
[--timeout-seconds 3600] [--resume] [--tray true|false] [--dwell-seconds 6] [--help|-h]
```

- 必填：`--repo`（**绝对路径**）、`--parent-pid`（>0；正常模式=当前游戏进程 PID，`--resume` 也传当前游戏 PID）。
- 两种写法均接受：`--key value` 与 `--key=value`；`--resume` 是布尔开关（裸写；`--resume=true|false` 也接受）；`--help`/`-h` 优先处理（exit 0）。
- 可重复：`--allowed-remote`、`--push-blocked-remote`、`--exclude`。**未传 `--allowed-remote` = `SyncConfig` 默认 allowlist**（[Structure-1]）；传了 = 只用传入列表。
- 默认值：`--interval-seconds 15`（5..120）；`--branch main`；`--allow-public-remote-sync false`；`--token-env SAVESYNC_GITHUB_TOKEN`；`--author-name SaveSync`；`--author-email savesync@localhost`；chunk/push 阈值/batch 上限未传 = SyncConfig 默认（40MiB/20MiB/512MiB/1500）；`--tray true`；`--dwell-seconds 6`（0..120）；`--timeout-seconds 3600`（CLI 5..86400；配置 60..86400）；`--state-dir` 未传 = **不启用 IPC**（无 state/control/ack/watcher）；`--journal-file` 未传 = `<repo>/.git/savesync/push-journal.json`。
- 非法/未知参数：stderr（UTF-8）打印错误 + 用法摘要，**exit 2**（不启动同步）。`--repo` 必须是绝对路径。
- 父进程监控：启动立即检查（已死 → 立即处理，不等待 interval）；存活 → 每 `interval` 秒 `ProcessHandle.isAlive()` + 启动时刻比对（防 PID 复用）；父进程真正退出后才开始同步（**不含在 JVM shutdown hook 期间**——进程仍存活）。
- 退出码：**0** = autoPush 成功（含 noChanges）或经 control 请求的取消；**1** = 非取消失败 / 总超时 / 取消未确认 / 外部中断；**2** = 参数/配置非法；**3** = 未预期内部错误。托盘失败永不影响退出码。

### 2.2 `--resume` 续推模式

- 跳过等待父进程：**立即**续推；仍要求 `--parent-pid`（传当前游戏 pid；写入 state 的 `gamePid` 供门禁判定活跃写者），`--state-dir` 建议传（否则无 state/ack；journal 仍写）。
- 启动即写 state：初始 phase=`PUSHING`（**不写 WAITING**）→ 读/写 journal：有旧 journal 时沿用 `runId/planId/createdAt`、保留 `PUSHED` 与 `COMMITTED`（sha 非空）批、丢弃无 sha 的 `PENDING` 批，置 `ACTIVE`；无旧 journal 则新建。然后正常 `autoPush`：先补推 `origin/main..HEAD` 未推提交（旧的 COMMITTED 批 → 按 sha 标 PUSHED），再对剩余工作区改动提交新批并推送（新批追加进 journal）。**已 PUSHED 的提交不会再推**；同 sha 重复 push 是 git no-op，也安全。
- `--resume` 时 0 批可推也一定把 journal 写 `COMPLETED`，不残留 `ACTIVE`。
- 建议 `--timeout-seconds <HelperTimeouts.resumePushSeconds(journal.remainingBytes())>`；其余 push 配置与正常模式相同。`--resume` 时 `--interval-seconds` 被忽略。
- 退出/通知与正常模式一致（成功通知“同步完成/无需推送”；超时/取消同 §5）。
- **不实现** `--resume-plan-id` / `--run-id`。

## 3. 本机文件 IPC（task-13；`HelperIpc`）

不开放网络端口。目录：模组传 `--state-dir <abs>` = `HelperIpc.helpersDir(gameDir)` = `<gameDir>/config/savesync/helpers`（helper 自动建目录；建不了 → exit 2）。

### 3.1 repoKey（两边必须调用同一函数）

`HelperIpc.repoKey(Path repo)`：`repo.toAbsolutePath().normalize()` → 可访问则 `toRealPath()`（失败回退 normalize）→ 反斜杠转 `/` → **Windows 下整体 `toLowerCase(Locale.ROOT)`** → UTF-8 字节 SHA-256 → 前 16 位小写 hex。Linux/macOS 保留大小写。
`HelperIpc.normalizeRepoPath(repo)` 返回同一规范化路径字符串（正斜杠）。**模组与 helper 都调用 `HelperIpc.repoKey`**；不要各自拼。

文件：`<key>.state.json`（helper 写；2s 心跳）、`<key>.control.json`（模组写）、`<key>.ack.json`（helper 写）。`stateFile/controlFile/ackFile(Path stateDir, String key)`、`*FileFor(stateDir, repo)`。

### 3.2 state.json 字段（稳定契约；全部经 `Json.stringify` pretty 写，原子替换）

`helperPid`(number), `gamePid`(number), `repoPath`(string), `repoName`(string), `phase`(string), `message`(string，脱敏截断 ≤500), `updatedAtMs`(number, epoch ms), `startedAtMs`(number), `final`(boolean), `cancelRequested`(boolean), `helperStartInstantMs`(number, 0=未知，供 PID 复用校验), `commitsCreated`, `batchesPlanned`, `batchesPushed`, `pendingPushed`, `pendingRemaining`(number), `errorCode`(string，"NONE"/枚举名), `localHead`/`remoteHead`(string 40hex 或 null)。**不含 token/凭据**。
phase 枚举：`WAITING_FOR_GAME_EXIT | GAME_EXITED | SYNC_BEGIN | PUSHING | DONE | NO_CHANGES | CANCELLED | FAILED`。终态：`DONE, NO_CHANGES, CANCELLED, FAILED`（`final=true` 且 `isFinal()` 识别）。
- `WAITING_FOR_GAME_EXIT`：正常模式启动即写，心跳续写，直到父进程退出/取消。
- `GAME_EXITED` → `SYNC_BEGIN` → `PUSHING`：开始同步的过渡阶段（`--resume` 初始即 `PUSHING`，不再写 WAITING；`GAME_EXITED` 只在正常模式父进程退出时短暂出现）。
- 终态：`DONE`（有新提交/补推成功）、`NO_CHANGES`（成功且无新提交/无补推）、`CANCELLED`（等待阶段取消或同步中取消确认/外部中断）、`FAILED`（非取消失败/超时/取消未确认/配置或未预期错误）。
- 退出码与 phase：`DONE/NO_CHANGES`→0；`CANCELLED` 经 control 取消→0、外部中断→1；`FAILED`→1（配置非法→2，未预期异常→3；均为终态 FAILED 或 CANCELLED 视路径而定，见 §5）。
- mod 活跃写者判定：`state!=null && isHelperAlive(state) && !state.isFinal() && !(phase==WAITING_FOR_GAME_EXIT && gamePid==currentPid)`。`SYNC_BEGIN/GAME_EXITED/PUSHING` 无论 gamePid 都算活跃（`--resume` 的 gamePid=当前 pid → 算活跃，挡再次进入）；`WAITING` 仅 `gamePid != 当前 pid` 算（旧游戏 helper 仍在等旧父进程退出——其实旧父已死则很快会走，但门禁用当前 pid 区分）；终态/死 PID 不算。心跳旧但 pid 存活仍建议保守算冲突（`HEARTBEAT_STALE_MS=10000` 仅参考）。
- `helperStartInstantMs`：模组若用 `ProcessHandle.of(helperPid).info().startInstant()` 比对，容差建议 ±2s（不同平台 ms 精度/取整）；不比对则 pid 存活即视为活跃。

### 3.3 control.json / ack.json

- control（模组写）：`{ "requestId": "<uuid/string>", "action": "cancel", "requestedAtMs": <epoch ms> }`。用 `HelperIpc.writeControl(stateDir, key, requestId)`（`requestId` null→自动 UUID）或自写原子 JSON；`HelperIpc.newRequestId()` 可用。**旧会话残留规则（2026-12-30 L-01 修复后）**：`requestedAtMs < 本次 helper 的 startedAtMs` 的 control 一律忽略（`CONTROL_STALE_TOLERANCE_MS = 0`）；只有 helper 写出 state **之后**写入的 control 才算本次请求（模组总是先看到 state 才写 control，故合法请求 `requestedAtMs >= startedAtMs`）。因此：取消确认后立即 `--resume`（上一轮 control.json 仍在 state-dir）或取消后马上新开 helper，都不会再把旧取消当成本次请求；同一 `requestId` 只处理一次。模组仍可在 launch resume/新 helper 前清理旧 control 作为双保险（非必需）。日志：`[STAGE=CANCEL] ignored stale control requestId=... requestedAtMs=... startedAtMs=...`。
- ack（helper 写）：`{ "requestId", "status", "message", "updatedAtMs" }`；status ∈ `CANCELLED | ALREADY_DONE | NOT_RUNNING | CANCEL_FAILED`。模组按 `requestId` 匹配（旧 ack 忽略）。helper 每次启动会尽力删除旧 ack（避免上一会话回执被误读）；终态/最后 ack 保留在磁盘（不自动清理）。
- watcher：daemon 线程，`CONTROL_POLL_INTERVAL_MS=300`ms，从 helper 启动即轮询（有 `--state-dir` 时）。

### 3.4 取消行为矩阵（task-13 + task-14）

| 收到 cancel 时状态 | journal | state 终态 | ack | 通知 | 退出码 |
|---|---|---|---|---|---|
| `WAITING_FOR_GAME_EXIT` | **不动**（不创建/不修改） | `CANCELLED`（final, cancelRequested） | `CANCELLED` | “后台同步已取消。”（tray 标题 SaveSync） | 0 |
| `GAME_EXITED`/`SYNC_BEGIN` 且尚未开始 autoPush | 有旧 journal → `markCancelled`；有 tracker → `CANCELLED`；无文件→无操作 | `CANCELLED` | `CANCELLED` | “后台同步已取消。” | 0 |
| 同步进行中，取消确认（autoPush 返回失败且 errorCode=CANCELLED 或 `cancelRunning()` 曾返回 true） | `CANCELLED`（pending 计数保留，`isUnfinished=false`） | `CANCELLED` | `CANCELLED` | “已取消后台推送；已推批次与本地提交保留。” | 0 |
| 同步进行中，但 autoPush 已成功（取消晚到） | `COMPLETED` | `DONE` 或 `NO_CHANGES` | `ALREADY_DONE` | 成功通知（附“取消请求到达时已完成”） | 0 |
| 同步进行中，收到取消但 `cancelRunning` 未确认且 autoPush 以非 CANCELLED 错误失败 | `FAILED` | `FAILED` | `CANCEL_FAILED` | 失败通知（本地保留可重试） | 1 |
| **取消超时**：超过 `cancelSeconds(remainingBytes)` 仍未完成 | **保持 `CANCEL_PENDING`**（lastError 记“取消超时…”） | 终态 `FAILED`（message：取消超时尚未确认完成；未完成批次已保留） | `CANCEL_FAILED`（“取消超时：尚未确认完成，下次可继续取消”） | “取消超时，尚未确认完成；未完成批次已保留。” | 1（watcher `Runtime.halt(1)` 自行退出） |
| 请求到达时已是终态（含 dwell 中/已完成/已失败） | 不变 | 不变 | `ALREADY_DONE` | 无 | 原退出码 |
| 非 `cancel` action | 不变 | 不变 | `NOT_RUNNING` | 无 | 原退出码 |

补充：
- 取消确认只影响当前/后续批次；**已推批次不撤回（从不 force）**；本地提交/工作区保留。下一次 `startSync`/`autoPush` 或 `--resume` 会补推剩余（`origin/main..HEAD`）。
- 取消超时强制退出：watcher 在 cancel 预算用尽且 state 仍非终态时，写 journal `CANCEL_PENDING`、state `FAILED`、ack `CANCEL_FAILED`、通知、刷日志（`[STAGE=CANCEL_TIMEOUT]` + `[STAGE=DONE] exitCode=1 traySupported=... forcedCancelTimeout=true`），sleep 350ms 后 `Runtime.halt(1)`（不再走 finally；之前每次写入均已 flush）。下次进入时模组见 journal `CANCEL_PENDING` → “上次取消尚未完成”→“继续取消并返回”：若 helper 活跃则再发 control；若无活跃 helper，模组调 `PushJournal.markCancelled(file, reason)` 置 `CANCELLED` 并返回列表；若再超时保持 `CANCEL_PENDING`。
- **取消超时的真实卡住场景未能在本机稳定端到端复现**（`cancelRunning` 通常毫秒级中止 push）；`markCancelled`/`CANCEL_PENDING` 状态机有单测，强制 halt 分支为代码审查+设计保证；test-h/e2e 独立测试可构造更慢 hook/更小 cancel budget 验证（`cancelSeconds` 下限 20s，最小 budget 20s）。

## 4. 推送 journal（task-14；`PushJournal`）

- 文件：`PushJournal.defaultFile(repo)`/`fileFor(repo)` = `<repo>/.git/savesync/push-journal.json`（不污染工作区；helper `--journal-file <abs>` 可覆盖；**模组应显式传 `PushJournal.defaultFile(repo).toAbsolutePath()`**）。原子写（同目录临时文件→ATOMIC_MOVE→回退 REPLACE；重试）；小 JSON，只记 SHA/计数/字节/消息，**不含 token/凭据/大内容**，`lastError` 经 `Log.sanitize` 截断 500。
- JSON：`version`(1), `repo`, `branch`, `runId`, `planId`(=runId), `createdAt`, `updatedAt`, `phase`, `plannedBatches`, `plannedBytes`, `totalBytes`(=plannedBytes), `pushedBatches`, `pushedBytes`, `pendingBatches`, `remainingBytes`, `batches[{index, sha(40hex|null), files, bytes, state, pushedAtMs}]`, `lastError`(string|null)。
- phase：`ACTIVE | TIMED_OUT | INTERRUPTED | CANCEL_PENDING | CANCELLED | COMPLETED | FAILED`。`UNFINISHED_PHASES = {ACTIVE, TIMED_OUT, INTERRUPTED, FAILED, CANCEL_PENDING}`；`TERMINAL_PHASES = {COMPLETED, CANCELLED}`；`isUnfinished()`/`isFinal()`/`isCancelPending()`/`isCompleted()`。批状态：`PENDING | COMMITTED | PUSHED | CANCELLED`（`Batch.isPushed()`）。
- 写时机：helper **实际开始同步**（父进程退出后/`--resume` 启动）时新建（fresh：新 runId；或 resume：沿用旧 runId）→ `ACTIVE`；`onPlanned`→planned*；每批 commit 后 → 追加批 `COMMITTED`+sha；push 成功后 → 该批 `PUSHED`+pushedAtMs、重算累计；成功→`COMPLETED`（pending=0,remaining=0）；非取消/超时失败→`FAILED`；总超时→`TIMED_OUT`；同步中取消→立即 `CANCEL_PENDING`→确认后 `CANCELLED`（pending 保留计数）/超时保持 `CANCEL_PENDING`；外部中断→`INTERRUPTED`。
- `pendingBatches = max(0, plannedBatches - pushedBatches)`；`remainingBytes = max(0, plannedBytes - pushedBytes)`。`plannedBatches/Bytes` 含 resume 保留的 PUSHED/COMMITTED 批 + 本次新规划批（`plannedBytes` 为工作区文件字节和，非 git 对象大小；**未提交的剩余批只按计划字节估算**，不追求逐字节精确）。
- **不重复推已 PUSHED**：每次 push 成功 helper 已通过 core `git update-ref refs/remotes/origin/<branch>` 更新跟踪引用（`PushBatcher.updateRemoteTracking`，取消时已推成功的批也更新过）；resume 的 `autoPush` 走 `origin/main..HEAD`，不含已推提交；journal 中 `onBatchPushed(0, sha)` 按 sha 把旧 COMMITTED 标 PUSHED，新批按 `onPlanned/onBatchCommitted/onBatchPushed` 追加。**不额外用 `git merge-base/ancestry` 重建**（依赖本地 `origin/main` 跟踪引用；若曾被外部改写/丢失，最坏是重复 push 同 sha 的 no-op 或按当前 git 状态重新规划，不丢提交、不 force）。
- 清理/保留：`COMPLETED`/`CANCELLED` 等终态 journal 保留在磁盘（不删除）；模组按 phase 忽略；下一次 fresh helper 开始同步时以新 runId 覆盖；`--resume` 沿用旧 runId/createdAt。`markResuming(file)` 供模组占位把 phase→ACTIVE（保留 runId/批）；`markCancelled(file[,reason])` 供模组在无活跃 helper 时确认取消（phase→CANCELLED、未 PUSHED 批→CANCELLED、pending/remaining=0、已 PUSHED 保留，返回 boolean；缺失/损坏→false 不抛）。
- 未完成判定（模组）：`journal.phase==CANCEL_PENDING` 先走“继续取消”；否则 `PushJournal.isUnfinished(plan)`（ACTIVE/TIMED_OUT/INTERRUPTED/FAILED）且无活跃 helper → 显示“分片推送未完成（已推 k/N 批，剩余 m 批 X MB，预计≈ HelperTimeouts.resumePushSeconds(remainingBytes) 秒）”；`COMPLETED`/`CANCELLED` 忽略；`ACTIVE` 但 helper 活跃 → 走活跃写者冲突界面。

## 5. 总超时（task-14）

- 参数 `--timeout-seconds N`：默认 3600；CLI 5..86400（便于 E2E 仿真缩短）；配置 `[helper].timeoutSeconds` 默认 3600、范围 60..86400（模组读取/clamp，用 `HelperTimeouts.clampTimeoutSeconds`）。**计时从实际开始同步起算（正常模式=父进程退出、进入 GAME_EXITED/SYNC_BEGIN；`--resume`=启动即计时），不含 WAITING_FOR_GAME_EXIT**（避免长游戏会话提前把 helper 超时掉）。
- 到点：daemon 超时线程置 `timeoutFired=true`，记录 `[STAGE=TIMEOUT]`，重试 `cancelRunning()`（最多 ~4s，直到确认或 autoPush 结束/state 终态）。autoPush 返回后：
  - 若 `success` → 成功优先：journal `COMPLETED`、state `DONE/NO_CHANGES`、exit 0（日志记 `timeout fired but autoPush already succeeded`）。
  - 若收到 control 取消 → 按 §3.4 取消矩阵（取消优先）。
  - 否则 → journal `TIMED_OUT`（lastError 记总超时+errorCode+已推批）、state 终态 `FAILED`（message：“后台推送超时（Ns），未完成批次已保留（已推 k/N 批）”）、**无 ack**、通知“后台推送超时，未完成批次已保留（…）”、**helper 自行退出 exit 1**；已推批次保留（不撤回）、已 COMMITTED 未推的 sha 留在 journal、未提交改动留在工作区；下次 `--resume` 续推。日志：`[STAGE=TIMEOUT]` → `[STAGE=SYNC_FAILED]` → `[STAGE=DONE] exitCode=1`。
- 超时若在 autoPush 开始前已触发 → 不执行 autoPush，直接 journal `TIMED_OUT` + state `FAILED` + 通知 + exit 1（`SYNC_FAILED` 日志）。

## 6. 通知（`TrayNotifier`）

- `java.awt.SystemTray` + 自绘 32×32 图标（蓝色圆角方块+白“S”）+ `TrayIcon.displayMessage`（`TrayIcon.MessageType.INFO/WARNING/ERROR`），零外部依赖；在 EDT 上调度显示；异常全部吞掉只记日志。
- 阶段通知文案（实际）：启动 → “游戏运行中，退出后将自动提交并推送存档。”；`--resume` → “正在继续推送未完成的分片…”；游戏退出/开始同步 → “游戏已退出，正在提交并推送存档…”；成功有提交 → 标题“SaveSync 同步完成”，body “已提交并推送 N 个提交[，补推 M 个遗留提交]。”；成功无变化（或取消晚到且已成功）→ “存档已是最新，无需推送。”/“后台同步已完成：存档已是最新，无需推送。”；取消确认 → “已取消后台推送；已推批次与本地提交保留。”；取消超时 → 标题“SaveSync 取消超时”，body “取消超时，尚未确认完成；未完成批次已保留。”；总超时 → 标题“SaveSync 推送超时”，body “后台推送超时，未完成批次已保留（<code>）；可稍后重试或重新进入存档继续推送。”；普通失败 → 标题“SaveSync 同步失败”，body “本地提交已保留，可稍后重试（<code>）：<摘要>”；外部中断 → “同步被中断；未完成批次与本地提交已保留。”；WAITING 取消 → “后台同步已取消。”。
- 所有通知同时写日志 `[NOTIFY] title=... | body=... | trayShown=<bool>`；`Log.sanitize` + 截断（title ≤60、body ≤240；单行化）。
- 降级：`--tray false` → 不初始化 AWT，日志 `traySupported=false (disabled by --tray false)`；headless → `traySupported=false (headless environment)`；`SystemTray.isSupported()=false` 或初始化异常 → `traySupported=false (...)`；均只写日志，不影响同步结果与退出码。通知显示异常只记 WARN。
- `--dwell-seconds N`（默认 6，0..120）：仅当 `--tray true` 且 N>0 时，**最终通知后** sleep N 秒再退出（`[STAGE=DWELL]`）；`--tray false` 或 N=0 不等待。托盘不可用但 `--tray true` 仍完成该收尾停留（便于“已完成但仍在 dwell 窗口内可收到取消→ALREADY_DONE”的行为一致）；WAITING 取消/外部中断等提前返回路径在退出前也按同样规则 dwell。`--resume` 同。
- **实测**：本机（Windows 桌面会话）harness `--tray true` 日志 `traySupported=true`，通知 `trayShown=true` 已调用 `displayMessage`；**未能自动截图/目视确认 Windows 右下角气泡实际可见**（由 e2e-h 实机验证；若锁屏/无托盘则只有 `traySupported=false` 日志回退，不假装已显示）。

## 7. token / 脱敏

- 读取：`--token-env`（默认 SAVESYNC_GITHUB_TOKEN）非空（trim、去 BOM）优先；否则 `--token-file`（可不存在）：UTF-8 去 BOM，取第一条 trim 后非空且不以 `#` 开头的行；文件 >64KiB/不可读/空/仅注释 → null（不报错）；本地 bare/非 https 不需要 token；https 时由 core `AUTH_MISSING`。`--token-file`/`--token-env` 均不进 argv 的“值”之外的日志：helper 只记录 `tokenSource=env:<NAME>` / `tokenSource=file:<path>` / `none` 与 `tokenPresent`（不记录值）。
- 使用：`Log.registerSecret(token)`；`SyncConfig.tokenSupplier` 返回 token；core 只在 https 网络命令时经 `GIT_CONFIG_VALUE_0=AUTHORIZATION: basic <base64>` 环境变量注入 git 子进程（不进 git argv/remote URL/.git/config）；日志/state/ack/journal/通知全部经 `Log.sanitize`，不写 token/base64。`token-file` 本身只读、不改写。
- harness 用合成 canary 验证：env canary 与 token-file（BOM+`#` 注释）canary 均不出现在日志/state/ack/journal/stdout；`--help`/usage 不打印 token 值。

## 8. 并发与边界

- **无跨进程锁/单实例锁**：仅在 core 进程内每存档锁（同 JVM）；helper 与游戏的进程内 autoPush 靠“父进程真正退出后 helper 才同步”在时间上串行（退出到标题时父进程 push 完成→之后退出游戏 helper 通常 noChanges；直接退游戏时 hook 完成或 20s 中断后 helper 补推）。极端重叠（hook 超时残留 git 子进程）→ helper 可能遇 `index.lock`/non-ff → 按失败保留本地提交（journal FAILED，exit 1，可重试/resume）。两个 helper 同时跑同一仓库：先到者推成功，后到者 noChanges 或 push 被拒（本地保留、exit 1），不丢数据、不 force；**去重由模组按存档负责**（T14 的 `--resume` 与正常 helper 也由模组保证同一存档同一时刻只有一个活跃写者；门禁以活跃 helper state 判定）。
- helper 被外部结束（杀进程）：journal 可能停在 `ACTIVE`、state 非终态但 `helperPid` 已死；模组按“ACTIVE 且无活跃 helper → 未完成”提示续推；`--resume` 从 journal 保留的 PUSHED/COMMITTED 继续。
- ~~取消只终止直接 git 子进程~~ **已于 2026-12-30 18:05 修复（见 §10）**：`GitClient.destroy` 现多轮快照 `process.descendants()` → 先 `destroyForcibly` 全部后代（git-receive-pack/git-upload-pack/git-remote-https/hook 的 sh/sleep 等）→ 再杀顶层父进程 → 对累计后代补杀并**有界等待（≤5s）整棵树 `!isAlive()` 才返回**；取消/超时返回 CANCELLED 前还做只读远端对账（`ls-remote`/`rev-list`/跟踪引用校正，忽略 cancelToken），远端已包含本地 HEAD → 按成功（COMPLETED/ALREADY_DONE），仅确认未包含才 CANCELLED；无法确认 → `PushResult.outcomeUnknown=true` → helper 写 ack `CANCEL_FAILED`、journal 保持 `CANCEL_PENDING`、state 终态 `FAILED`（不宣称已取消）。详见 §10。
- 取消后 `autoPush` 结果中 `localHead/remoteHead` 用缓存值填充：取消时 `localHead`=取消时本地 HEAD（最后已创建 commit，含未推批）、`remoteHead`=最后一次成功推送的提交；未创建任何 commit 时可能为 null。正常成功/失败路径同。
- `PushProgress` 回调异常被 core 吞掉（WARN），不影响同步；journal 写失败只 WARN（不阻断同步；随后可能无 journal/resume 信息，模组按“无 journal”走正常门禁）。

## 9. 测试、harness 与真实结果（2026-12-30）

### 9.1 单元测试（`src/test/java/dev/savesync/helper/**` + `core/CancelRunningCoreTest`）

- `HelperJournalTest`（5）：`HelperTimeouts` 公式/边界/clamp（含 1 字节向上取整、超大值不溢出）；`PushJournal` 默认路径、Plan 全字段/批 roundtrip、phase 谓词、`markResuming`、`markCancelled`（保留 PUSHED、未推→CANCELLED、pending/remaining 归零、无文件/损坏返回 false）、原子写无 tmp 残留、JSON 键名。
- `HelperIpcTest`（5）：repoKey 规范化（`.`/`..`/尾斜杠/反斜杠/Windows 大小写）、state 往返/`final` 键/原子写、control/ack 往返与损坏容忍、state/ack 消息 token/base64 脱敏（`GIT_CONFIG_VALUE_*` 模式保守吞到行尾，普通文本前置仍保留）、requestId 唯一。
- `HelperOptionsTest`（5）：最小参数默认、全参数（`--key=value`/重复/覆盖）、`--state-dir` 可选/必须绝对、非法参数矩阵（30+ 例）、usage 含全部 flag/退出码/IPC 说明。
- `TokenSourceTest`（5）：env 优先、空/缺失回退文件、BOM/CRLF/注释/空白、缺失/空/仅注释/超大 → null、describe 只报来源。
- `CancelRunningCoreTest`（4）：空闲 `cancelRunning=false`；`startSync` AHEAD 慢 pre-receive push 中取消→`AHEAD_PENDING/CANCELLED`、保留提交、同 service 同线程重试 `AHEAD_PUSHED`；`autoPush` 慢推取消→`success=false,errorCode=CANCELLED,commitsCreated≥1,pendingRemaining≥1`、同 service 同线程重试补推成功；`pushPending` 取消→`SyncException(CANCELLED)` 后重试成功；`close()` 仍永久 SHUTDOWN。
- 最近一次独立运行（18:05 修复后）：helper 单测 **20/20**（`E:\save-sync-mod-test\core-h\logs\unit-helper-03.log`）+ core 取消测试 **6/6**（`core-cancel-all-03.log`：`CancelRunningCoreTest` 4 + `CancelTreeKillAndRaceCoreTest` 2）= **26/26**。

### 9.2 可执行 harness（`HelperHarnessMain`）

执行（项目根；编译 main + `src/test/java/dev/savesync/helper` 后）：

```
java -Dfile.encoding=UTF-8 -Dsavesync.helper.main.classes=<abs main classes> \
  -cp "<helper test classes>;<main classes>" dev.savesync.helper.HelperHarnessMain <evidenceRunDir>
```

- 真实 dummy 父进程（`DummyParent` Java sleep，独立进程）；真实本地 bare + device-b 克隆；真实 helper 子进程
  （**classpath 仅 main classes**，证明零 MC/外部依赖；JVM 默认 `-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`）；
  慢/拒绝 push 由 bare 的 `pre-receive` hook（`sleep`/`slow.flag`/`reject.flag`）制造；`--tray false` 除 tray 场景外均用。
- **最近一次结果：8/8 PASS**（2026-12-30 18:05 修复后重跑 **`test-logs/helper/run-20261230-180710/`**；更早 13:49 全绿 `run-20261230-134157/` 为过程记录。18:05 后的差异：`pushing_cancel` 取消后 350ms 断言 `slow.finished` **不出现**（慢 hook 进程树被杀），不再等待 hook 自行结束；其余断言/场景同表；内存采样 44/44/50/95MB WS）：

| 场景 | 结果 | 关键断言 |
|---|---|---|
| `parent_alive_then_exit` | PASS | 父存活 1.5s 内 remote/HEAD 均未变（不 push/commit）；父自然退出后 helper exit 0，远端=本地 HEAD；state DONE；日志 WAIT/GAME_EXITED/SYNC_BEGIN/PUSHING/SYNC_DONE/SYNC_OK/DONE；journal COMPLETED、pushed=planned、全 PUSHED |
| `waiting_cancel` | PASS | WAITING state 下写 control → ack CANCELLED、state CANCELLED final；无 commit/无 push、工作区保留；**无 journal 文件**；exit 0；日志 `[STAGE=CANCELLED]`、无 `SYNC_BEGIN` |
| `pushing_cancel` | PASS | `--push-batch-max-files 1`：首批(.gitignore) 已推、第 2 批慢 push 中取消 → ack CANCELLED、state CANCELLED、errorCode CANCELLED、commitsCreated≥2、batchesPushed=1、pendingRemaining≥1、exit 0；远端停在首批（已推保留）、本地 HEAD 保留；journal CANCELLED（pushed=1、有 COMMITTED 未推批、lastError 含取消）；**保留旧 control.json 与旧 ack 的情况下立即 `--resume`**（L-01 回归）：旧 control（requestedAtMs < 新 helper startedAtMs）被忽略（日志 `ignored stale control`）、不产生新 ack、状态不被再次取消；resume 补推+续批 → exit 0、journal **COMPLETED**（pending=0、全 PUSHED、runId/createdAt 沿用旧 journal）、远端=HEAD、state DONE |
| `already_done` | PASS | 第二次 helper（clean → NO_CHANGES；`--tray true --dwell-seconds 5` 停留）dwell 中写 control → ack ALREADY_DONE、state 仍 NO_CHANGES/`updatedAtMs` 不变、exit 0；日志 ALREADY_DONE/DWELL；journal 不变 |
| `failure_and_retry` | PASS | 全部 push 被拒 → exit 1、state FAILED、commitsCreated=1/pendingRemaining≥1、远端不变、本地提交与文件保留、无 ack；journal FAILED（COMMITTED 未推批）；解除拒绝再跑 → exit 0、state DONE、pendingPushed=1、远端=HEAD、journal COMPLETED 全 PUSHED |
| `timeout_and_resume` | PASS | `--timeout-seconds 5`、3 批（maxFiles=1）、第 2 批慢 push：总超时到点 cancelRunning → helper 自行 exit 1；journal **TIMED_OUT**（pushed=1/3、有 COMMITTED 未推批、lastError 含超时）；state FAILED（message 含超时/保留、cancelRequested=false）；通知日志“后台推送超时，未完成批次已保留”；远端=首批、本地保留未推 commit；随后 `--resume --timeout-seconds <resumePushSeconds(remaining)>` → exit 0、state DONE、远端=HEAD、journal **COMPLETED**（3/3 全 PUSHED、pending=0/remaining=0、runId/createdAt 沿用旧 journal、旧已推 SHA 仍在且 PUSHED、未重复推）；日志 `[STAGE=RESUME]`/`[JOURNAL] resume runId=…` |
| `tray_and_token_canary` | PASS | `--tray true`（env token）+ `--tray false`（token-file BOM+注释）两次运行：exit 0、推送成功；日志 `traySupported=true`（本机托盘可用）→ 通知 `trayShown=true`；`--tray false` → `traySupported=false` 且无 DWELL；env/file canary 不出现于日志/state/ack/journal/stdout；日志仅 `tokenSource=env:…`/`file:…` + `tokenPresent=true` |
| `usage_and_help` | PASS | `--help` exit 0 且含用法/参数/退出码（UTF-8）；缺必填/相对 `--repo`/未知参数/`--interval-seconds 4` 均 exit 2 + 错误信息 |

### 9.3 内存实测（64MiB 堆限制，`memory-samples.txt`）

helper 子进程 JVM 固定 `-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`：

| 时刻 | WorkingSet | Private |
|---|---|---|
| WAITING（`parent_alive_then_exit`） | ~44 MB | ~44 MB |
| WAITING（`waiting_cancel`） | ~44 MB | ~43 MB |
| PUSHING 慢推中（`pushing_cancel`） | ~50 MB | ~47 MB |
| `--tray true` 终态 dwell 中（AWT SystemTray 已加载，`already_done`） | ~93 MB | ~88 MB |

全部场景无 OOM/无崩溃；64MiB 堆足以支撑 JSON/journal/autoPush/SystemTray 通知。托盘场景因 AWT 原生库/EDT 使进程 WS 升至 ~90MB（仍远低于 1GB；若严格限制常驻内存可在通知完成后尽快退出——helper 终态后仅 dwell 6s 即退出）。建议模组 launcher 使用上述紧凑参数。

### 9.4 未验证/已知限制

- **托盘气泡目视**：本机日志 `traySupported=true` + `trayShown=true`（`displayMessage` 已调用），但无截图/目视确认；锁屏/无托盘环境只有日志回退。真实游戏退出→helper 通知的端到端由 e2e-h 验证。
- **取消超时强制退出路径**未用真实“卡 >20s”的 git 端到端验证（见 §3.4 补充）；单测覆盖 `CANCEL_PENDING`/`markCancelled`，watcher 的 halt 分支为设计+代码保证；test-h/e2e 可用超慢 hook（> cancelSeconds）或缩小预算测试。
- 非 `--resume` 的 fresh helper 会覆盖旧 journal（新 runId）；若旧 journal 是未完成的，fresh run 也会自然补推 `origin/main..HEAD` 并重新规划剩余工作区（等价 resume，但 journal 旧批计数不保留）；模组正常流程应先提示“继续推送”走 `--resume`。
- journal 不记录每条未提交文件的精确字节/路径（只计划批计数与字节和、已 commit 批的 sha/files/bytes）；未提交剩余批按工作区当时状态重新规划，`remainingBytes` 为估算；`plannedBatches` 在 resume 时按“保留批 + 新规划批”累计，可能与首次计划数不同（批边界随工作区变化）。
- `markCancelled` 只把未 PUSHED 批标 CANCELLED 并清零 pending；不删除 journal 文件；模组可保留或自行清理。
- `--resume` 对 `CANCEL_PENDING` journal 不特殊处理（按 resume→ACTIVE 继续推）；模组不应在该 phase 调 `--resume`（应先“继续取消”）。
- 取消后 git 孙进程短暂残留（见 §8）。
- **L-01（已修）**：曾出现“PUSHING 取消→journal CANCELLED→立即 `--resume` 成功补推，但 journal 仍 CANCELLED”。根因不是 resume 不写 COMPLETED，而是旧会话的 `control.json` 仍在 state-dir 且原“2s 容差”（`requestedAtMs < startedAtMs - 2000`）把上一轮取消当成本次 resume 的取消请求 → resume 被立即取消。现规则改为 `requestedAtMs < startedAtMs` 一律忽略（见 §3.3）；harness `pushing_cancel` 已覆盖“CANCELLED→带着旧 control `--resume`→COMPLETED、runId 沿用、旧 control 被忽略”。模组可在 resume 前清旧 control 作双保险（非必需）。真实流程中取消确认后 journal=CANCELLED 是终态不会弹续推，TIMED_OUT 无 control；该边界主要影响“取消后立即续推/立即重开 helper”。
- WAITING 的取消不改旧 journal；若仓里已有旧未完成 journal 且用户新建的 helper 在 WAITING 被取消，旧 journal 保持原样（下次进入仍提示未完成）——符合“未推内容未处理”的语义。
- 本机环境：Windows 10/11 + Git for Windows（sh hook `sleep/touch`）；Linux 下 hook 已设可执行位、Java 逻辑纯 JDK；shell hook 的 `sleep` 在 POSIX 可用。E 盘夹具根 `E:/save-sync-mod-test/core-h/helper-work/run-<pid>-<millis>`，证据 `test-logs/helper/run-<stamp>/`（`run-20261230-134157` 为最新全绿；旧 run 为过程记录）。


---

## 10. 2026-12-30 18:05 修复：取消时强杀进程树 + 取消后远端对账（E2E 阻断 bug；G-03/G-04）

### 10.1 E2E 发现的问题（修复前）

真实游戏 E2E（慢 `pre-receive` hook `sleep 180`）中：新游戏冲突界面点“取消后台推送”→ helper 13:59:50 收到 `cancelRunning confirmed` → autoPush 返回 `CANCELLED`、ack/state/journal 记 0 批已推、helper 退出；但 14:00:51 hook 跑完后**远端 bare main 仍被更新为被取消的提交**、本地 `refs/remotes/origin/main` 也被 `update by push` 更新——即取消只让 autoPush 提前返回，没有真正停止 push。根因两层：

1. **只杀了顶层 git**：旧 `GitClient.destroy(Process)` 只 `process.destroyForcibly()` 顶层 `git push`；Windows 上它派生的 `git-receive-pack`/`git send-pack`/`git-remote-https`/hook 的 `sh`/`sleep` 继续运行 → 远端稍后完成 push 并更新本地跟踪引用。
2. **对账时 ls-remote 仍被取消标志拒绝**：取消后 `PushBatcher.reconcileCancelled` 调 `cleanupLsRemoteHead`（`git ls-remote origin refs/heads/<branch>`，`ignoreCancel=true`），但 `GitClient.run(..., network=true)` 的 `buildEnvironment` → `httpsHosts()` → `remoteUrls()` 走的是被取消检查的 `runAllowFailure` → 抛 `CANCELLED` 被 cleanup 吞成 `null` → 回退到**旧的** `origin/main` 跟踪引用（push 未返回时尚未更新）→ 误判“未推 1”。（G-04 现象：外部 `git ls-remote` 前后都是新 SHA，但对账拿到旧 base。）

### 10.2 修复（`GitClient` / `PushBatcher` / `PushResult` / `PushHelperMain`）

- **`GitClient.destroy(Process)` 杀整棵进程树**：多轮（≤3）快照 `process.descendants()`（累计 `seen`，逆序先杀后代）→ `process.destroyForcibly()` 顶层 → 父进程退出后再对 `seen` 补杀并**有界等待（≤5s）直到顶层与所有累计后代 `!isAlive()`** 才返回；关闭 stdin 管道。取消、超时、中断、输出线程中断等所有失败路径都走它。等待期间对仍存活后代重试 `destroyForcibly`。
- **只读对账方法（忽略 cancelToken 与残留中断；不写工作区）**：
  - `cleanupTryRevParse(rev)`、`cleanupCountPendingCommits(branch)`、`cleanupCountCommitsAfter(remoteSha)`（`rev-list --count <remoteSha>..HEAD`）、`cleanupUpdateRemoteTracking(branch, sha)`（`update-ref refs/remotes/origin/<branch>`，仅 `.git` 跟踪引用）、`cleanupLsRemoteHead(branch)`（`git ls-remote origin refs/heads/<branch>` 取远端真实 SHA；凭据仍只经 env 注入）。
  - **`remoteGetUrls(push)` 改为不受 cancelToken 影响**（`run(..., ignoreCancel=true)`）：这是 G-04 的直接根因——`buildEnvironment(network=true)` 的 `httpsHosts()` 依赖它读取 origin URL；若它被取消拒绝，ls-remote 永远失败并回退旧跟踪引用。
- **`PushBatcher.reconcileCancelled(...)`**（`runPush` 的 `catch (GitError)` 中 `code==CANCELLED` 且已有推送工作 `commitsCreated>0 || pendingPushed>0 || batchesPushed>0 || stage∈{PUSH,PENDING}` 时调用）：
  1. `cleanupCountPendingCommits`（跟踪引用）、`cleanupTryRevParse("origin/"+branch)`、`cleanupLsRemoteHead`（真实远端）；
  2. 优先用真实远端 SHA：`pendingFinal = cleanupCountCommitsAfter(remoteActual)`（远端已包含本地 HEAD 或已前进 → 0 或剩余数）；ls-remote 失败才回退本地跟踪引用计数；
  3. **`pendingFinal == 0 && remoteActual != null` → 按成功**：`success=true/noChanges=false/errorCode=NONE/pendingRemaining=0`，`batchesPushed=Math.max(batchesPushed, commitsCreated)`、补推计数相应修正、`localHead=HEAD`、`remoteHead=远端实际 SHA`；`cleanupUpdateRemoteTracking` 把 `origin/<branch>` 对齐到远端实际 SHA（否则重试会误判 pending 重复推）；回调 `onBatchPushed(0, remoteSha)` 让 journal 标 PUSHED；warning 记“取消/超时对账：推送已在远端完成…按已推送成功处理，不重复推”。helper 走 `r.success` → journal `COMPLETED`、state `DONE/NO_CHANGES`、若收到取消请求 → ack `ALREADY_DONE`、exit 0。
  4. **`pendingFinal > 0`（仍有未推）**：返回 `CANCELLED`，但 `remoteHead=远端实际 SHA`、`pendingRemaining=pendingFinal`、已推批/补推计数按远端实际修正（`remoteActual` 比取消前已知远端前进时：`batchesPushed=min(commitsCreated, commitsCreated-pendingFinal)` 或 `pendingPushed += (knownPending - pendingFinal)`，并 `cleanupUpdateRemoteTracking` + `onBatchPushed(0, remoteActual)` 让 journal 标已落地提交 PUSHED）；message 附“取消对账：远端 main=…，本地 HEAD=…，未推 N 个提交”。
  5. **对账失败/未知**：若真实 ls-remote 失败且跟踪引用仍显示未推（或两者都不可用）→ 返回 `CANCELLED` 但 **`PushResult.outcomeUnknown=true`**（`PushResult` 新字段，旧构造器等价 false）；message/warning 明说“远端状态未确认，不宣称已取消”。
- **`PushBatcher` VERIFY 兜底**：`bestEffortRemaining()<0`（取消/中断使普通查询被拒）时改用 `cleanupCountPendingCommits` / `cleanupTryRevParse` 对账；若取消恰在 push 成功之后（如 `onBatchPushed` 回调里触发取消），仍判成功并填真实 SHA。
- **`PushHelperMain` 对 `outcomeUnknown` 的处理**（取消请求分支）：
  - `r.outcomeUnknown` → **不写 CANCELLED**：`tracker.markCancelPending()` + `finishPhase(CANCEL_PENDING, "取消未确认：远端状态无法对账…")`、state 终态 `FAILED`（message 含“取消未确认：远端状态无法对账；未完成批次已保留”）、ack **`CANCEL_FAILED`**（“取消未确认：远端状态无法对账，下次可继续取消”）、通知“取消未确认：远端状态无法对账；未完成批次已保留，可稍后继续取消。”、**exit 1**。下次模组“继续取消”按 `CANCEL_PENDING` 处理。
  - 总超时且 `outcomeUnknown` → journal `TIMED_OUT`、state `FAILED` message 附“远端状态未确认（对账失败）”，exit 1。
- **预算**：取消预算 `cancelSeconds(remainingBytes)`（≥20s）包含杀树（≤5s）+ ls-remote（timeout 20s，通常毫秒级）+ rev-list；若超预算 autoPush 仍未返回，watcher 仍走 `forceCancelTimeout`（CANCEL_PENDING + ack CANCEL_FAILED + state FAILED + halt exit1）——此时不宣称已取消，诚实。

### 10.3 修复后语义（最终）

| 取消/超时到达时远端实际 | PushBatcher 结果 | helper 终态 / ack / exit | 重试 / 后续 |
|---|---|---|---|
| **远端已包含本地 HEAD**（含 post-receive 窗口：远端 ref 已更新、push 尚未返回；或取消在 push 成功后才生效） | `success=true, errorCode=NONE, pendingRemaining=0, batchesPushed≥1, localHead=remoteHead=HEAD`；`origin/<branch>` 跟踪引用被校正 | 取消请求已收到 → journal `COMPLETED`、state `DONE`/`NO_CHANGES`、ack `ALREADY_DONE`（“后台同步已完成”）、exit 0；否则按普通成功（无 ack） | `autoPush()` → `noChanges=true, commitsCreated=0, pendingPushed=0`、不新增 push 记录 |
| **远端只前进了一部分**（取消前已有批 PUSHED，当前批已落地，后续未推） | `success=false, errorCode=CANCELLED, remoteHead=远端实际 SHA, pendingRemaining=实际未推数, batchesPushed/pendingPushed 修正`；已落地提交在 journal 标 PUSHED；跟踪引用对齐 | journal `CANCELLED`（pending 计数如实、已推批 PUSHED）、state `CANCELLED`（cancelRequested）、ack `CANCELLED`、exit 0（“已取消后台推送；已推批次与本地提交保留”） | `--resume`/`autoPush` 只推未推提交，不重推已落地批 |
| **远端未包含本次提交**（进程树被杀后确认远端仍为取消前 SHA） | `success=false, errorCode=CANCELLED, pendingRemaining≥1, remoteHead=远端实际 SHA` | journal `CANCELLED`（已推旧批保留）、state `CANCELLED`、ack `CANCELLED`、exit 0 | 本地提交保留；重试/`--resume` 补推 |
| **无法确认**（ls-remote 失败且跟踪引用仍显示未推/不可用） | `success=false, errorCode=CANCELLED, outcomeUnknown=true` | journal 保持 `CANCEL_PENDING`、state `FAILED`（“取消未确认…/远端状态无法对账”）、ack **`CANCEL_FAILED`**、exit 1、通知“取消未确认…” | 下次点击先“继续取消并返回”；无活跃 helper 时模组 `markCancelled` 或重试对账；绝不宣称已取消/未更新 |
| 取消在 commit 之前（stage=COMMIT 等，无 commit/无推送工作） | 原样 `CANCELLED, commitsCreated=0, pendingRemaining=1`（无推送工作，不做对账） | 同上（CANCELLED） | 工作区改动保留（可能已 staged），重试重新提交 |

> 修正：此前 §3.4 表“同步进行中，取消确认 → journal CANCELLED/ack CANCELLED”仅适用于**对账确认远端未包含本次提交**（或部分已推但仍有未推）的情况；若远端已包含本地 HEAD，一律按成功（`COMPLETED`/`ALREADY_DONE`）。§3.4 中“取消超时”行不变。

### 10.4 修复后的测试与证据

- **`src/test/java/dev/savesync/core/CancelTreeKillAndRaceCoreTest.java`（新，2 例，18:05 通过）**：
  - `cancelDuringSlowAcceptPreReceive_killsWholeProcessTree_remoteStaysBase_thenRetryPushes`（G-03 同型）：pre-receive `sleep 5` 后 **exit 0（会接受推送）**；取消后等 **6.5s**（>5s）断言 `slow.finished` 不存在、远端 main 仍 base、`refs/remotes/origin/main` 仍 base、update hook 无记录、本地提交/文件保留、无命令行含夹具路径的残留进程；重试 → `pendingPushed≥1`、远端=本地、恰 1 次被接受 push、不重做提交。
  - `cancelDuringPostReceive_afterRemoteUpdated_reconcilesAsSuccess_thenRetryNoChangesNoExtraPush`（G-04 同型）：post-receive `sleep 4`，等 `post.started` + push-log 记录 + 远端 main==本地 HEAD 后取消 → 结果 `success=true/errorCode=NONE/pendingRemaining=0/remoteHead=localHead/batchesPushed≥1`、`origin/main` 被对账校正、等 5s 后远端不变且 post/sleep 未跑完（被杀）；重试 → `noChanges=true/commitsCreated=0/pendingPushed=0`、push 记录不增。
  - 运行：`E:\save-sync-mod-test\core-h\logs\core-cancel-all-03.log` → core 取消测试 **6/6**（含原 `CancelRunningCoreTest` 4 例：其 `waitSlowFinished` 改为断言取消后 `slow.finished` 不出现并立即重试，因为进程树已被杀）。
- **test-h 独立验收**（`test-logs/run-g4-180519.log`、`run-g5-180549.log`）：G-01..G-04 **4/4 PASS**；G-03 等 9s 远端/origin 未动、hook/sleep 无残留、重试恰 1 次 push；G-04 `success=true/NONE/commits=1/batchesPushed=1/pendingRemaining=0`、`origin/main` 对账=local=remote、重试 `noChanges=true/commits=0/pendingPushed=0`、push 链 1 次。根因确认：`remoteGetUrls` 被 cancel 拒绝 → ls-remote 失败回退旧 tracking（已修）。
- **helper 回归**：单测 20/20；harness **8/8**（`test-logs/helper/run-20261230-180710/`）：`pushing_cancel` 取消后 350ms 断言 `slow.finished` 不出现（慢 hook 被杀，远端停在首批）→ 保留旧 control `--resume` → `COMPLETED`；`timeout_and_resume` 同（TIMED_OUT → resume → COMPLETED）；内存 44/44/50/95MB WS；无 OOM。
- **e2e-h 复测**：以 builder 新候选 jar（含 18:02:16 GitClient + 18:05:34 PushHelperMain/PushBatcher/PushResult）为准——修复前 E2E 慢 pre-receive 180s 取消后远端被迟到更新；修复后应：取消确认后等过 hook 时长远端不再前进；post-receive 已更新窗口取消 → helper 日志/收据/state/journal 应为 `COMPLETED` + `ALREADY_DONE`（“后台同步已完成”）。**e2e 复测结果由 e2e-h 记录于 E2E-REPORT；截至本文件更新时 e2e 尚未回报最终轮**（G-03/G-04 独立验收已覆盖同型场景）。

### 10.5 仍存在/未验证的边界

- **HTTPS/真实远端在取消生效前已收到 pack 的推送无法撤回**：本机可杀本地整个进程树（本地 bare 的 receive-pack/hook 也是本地进程 → 会被杀，G-03 已证）；但若远机 receive-pack 已开始处理，本机杀进程不能撤回远端；此时 ls-remote 对账可能看到远端已前进 → 按“已推送/部分已推”如实报告；若对账当时网络不可用 → `outcomeUnknown` → helper 报 `CANCEL_FAILED`/`CANCEL_PENDING`（不宣称已取消），下次继续取消/重试对账。已推批次不可 force 撤回。
- **`outcomeUnknown` 路径**（ls-remote 与跟踪引用均失败）无真实网络故障端到端验证；代码+`PushResult` 字段+helper 分支已落盘并随 18:05 版编译（test-h G 组覆盖 normal/confirmed 路径）；可用断网/坏 token + 本地慢 hook 模拟验证。
- 杀树最多约 5s + ls-remote 20s 超时会计入取消耗时；取消预算（≥20s）内通常足够；极小预算/极慢网络可能触发 watcher `forceCancelTimeout`（CANCEL_PENDING+`CANCEL_FAILED`+exit1，诚实，不宣称已取消）。
- G-02 类“取消发生在 commit 之前”的计时测试需测试侧用 marker 等 push 真正开始再取消（`cancelWhileRunning` 固定 1.5s 在并行负载下可能落在 `diff --cached`）；产品行为正确（无 commit 时 commitsCreated=0）。test-h 已将 G-02 改为 marker 确定性。
