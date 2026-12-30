# SaveSync 核心（`dev.savesync.core`）实现说明与验证记录（CORE-NOTES）

> 写作用域：`src/main/java/dev/savesync/core/**`、`src/test/java/dev/savesync/core/**`、本文件。
> 接口契约以 `docs/CONTRACT.md` 为准；本文记录**实际实现选择、与契约的边界/差异、core-h 接手后修复的真实缺陷、测试命令与真实结果、已知风险**。
> 最后更新：2026-12-29 19:55（core-h）。

## 1. 文件与职责

| 文件 | 职责 |
|---|---|
| `SyncService` | 模组唯一入口：卫兵、每存档锁、`status/startSync/autoPush/pushPending/initManagedSave/close`、结果组装 |
| `SyncEngine` | 只读状态判定（`evaluate`/`classify`）、`fastForward`、`forceMerge`、`overwriteLocal` |
| `PushBatcher` | `autoPush`/初始化：补推遗留 → 排除/untrack → 分片 → 分批 add/commit/push；失败保留提交 |
| `GitClient` | 非交互 git 子进程、UTF-8/NUL 协议、认证 env 注入、临时 index 计算 worktree tree、错误分类、取消 |
| `ManagedExcludes` | 受管内建规则/追加规则、`.gitignore` + `.git/info/exclude` 标记块写入、已跟踪误排除识别与 untrack |
| `LargeFileChunker` | 内容寻址分片、manifest、还原/校验、过期清理、voxy 等排除路径永不参与 |
| `SyncConfig` | 配置默认值/校验/追加规则清洗（`configWarnings`） |
| `SyncState/SyncOutcome/SyncErrorCode/DirtyDecision/SyncOptions` | 枚举与决策 |
| `SyncStatus/SyncResult/PushResult/InitResult/Change/SyncException/SyncErrorCode` 等 | DTO/异常 |
| `SaveLock` | 进程内每存档公平锁（`ConcurrentHashMap<Path, ReentrantLock>`）+ `session.lock` 探测/等待 |
| `Log`、`SecretRedactor` | 日志输出、token/header 脱敏与截断 |
| `RemotePolicy/SaveScanner/SaveEntry/SaveKind/GitConfigReader` | 由 mod-dev 维护（同包但不在 core-h 写作用域；本文不改其语义） |
| `Json` | core 内部极简 JSON（manifest 读写） |

## 2. 公开 API 速查（实际签名）

模组只应 import：`SyncService, SyncConfig, SyncOptions, DirtyDecision, SyncState, SyncOutcome, SyncErrorCode, SyncStatus, SyncResult, PushResult, InitResult, SyncException, RemotePolicy, SaveScanner, SaveEntry, SaveKind`。

```java
SyncService svc = new SyncService(SyncConfig.builder(repo)
        .branch("main").allowedRemotes(List.of(...)).pushBlockedRemotes(List.of())
        .allowPublicRemoteSync(false).tokenSupplier(...)
        .authorName("...").authorEmail("...")
        .chunkThresholdBytes(40L*1024*1024).chunkSizeBytes(20L*1024*1024)
        .pushBatchBytes(512L*1024*1024).pushBatchMaxFiles(1500)
        .extraExcludeRules(List.of()).lockWaitMillis(10_000).build());

SyncStatus   status();                 // 纯本地只读，不联网、不拿写锁
SyncStatus   status(boolean fetch);    // 扩展：fetch=true 先 fetch --prune（仅更新 remote refs），再评估；占 tryLock
SyncResult   startSync(SyncOptions options); // null 等价 DEFAULT
PushResult   autoPush();               // 先补推遗留 → 排除/untrack → 分片 → 分批 commit+push
int          pushPending();            // 只补推遗留；失败抛 SyncException
InitResult   initManagedSave();        // 已有 HEAD：只做排除/untrack + 分片，不自动 commit/push
void         setWorldActive(boolean); boolean isWorldActive();
void         close(); boolean isClosed();
```

内部/测试可用：`GitClient`（`buildEnvironment/buildCommand/ignoredPaths/computeWorktreeTree/listUncommittedChanges/...`）、
`PushBatcher.planBatches`、`LargeFileChunker`（`Manifest/loadManifests/restoreLargeFiles/findDirtyLargeFiles/syncLargeFiles`）、
`ManagedExcludes`（`matchesRule/matchesAny/isUnsafeExtraRule/ensure*`）、`Log.sanitize/registerSecret/clearSecrets`。

## 3. 关键实现语义（实际行为）

### 3.1 卫兵顺序（`SyncService.guard`）

`closed → tryLock(每存档) → repo/.git 存在 → 重新读取实际 fetch/push URL 过 RemotePolicy → worldActive → session.lock 探测`。

- `startSync`：`session.lock` **立即探测**；`autoPush/pushPending/initManagedSave`：在 `lockWaitMillis` 内每 200ms 轮询，超时 `SESSION_LOCK_HELD`。
- `worldActive=true` 时所有 mutating 立即 `BLOCKED_WORLD_OPEN/WORLD_OPEN`，**在 fetch/evaluate 之前**，因此 `SyncResult.state=ERROR`（状态尚未判定；不是 UP_TO_DATE_*）。
- 卫兵失败不 fetch、不 restore、不写工作区/真实 index；`session.lock` 探测可能创建 0 字节占位文件（被内建规则忽略，探测结束即释放 OS 文件锁）。
- 公开仓/禁写：`RemotePolicy.classify` 返回 `PUSH_BLOCKED_PUBLIC_REPO` → `REFUSED_PUSH_BLOCKED`；若 `allowPublicRemoteSync=true` 且已加入 allowlist 且不在 `pushBlockedRemotes`，按普通仓处理。
- `checkRemote` 用 `git remote get-url --all origin` / `--push origin`：fetch 或 push 缺失 → `NOT_MANAGED`；push URL 缺省回退 fetch；**所有** fetch/push URL 必须非禁写且命中 allowlist；`config.remote != null` 时必须与第一个 fetch URL `sameRemote`。
- `status()` 不拿写锁、不联网、不写 `.git/info/exclude`；remote 不合法时 `state=ERROR` + 对应 `errorCode`，`managed/pushBlocked` 如实（公开仓：`managed=false,pushBlocked=true`）。

### 3.2 只读性与 `GIT_OPTIONAL_LOCKS=0`（core-h 修复）

`GitClient.buildEnvironment` 对**所有**子进程环境统一设置 `GIT_OPTIONAL_LOCKS=0`。
原因：`git status`/`diff`/`ls-files` 等默认会做 opportunistic index refresh（把 stat cache 写回 `.git/index`），违反“`status()`/evaluate 不得改文件”，也会让 E2E 误以为世界打开期间被后台偷写。

- 实测（独立探针）：`touch <tracked>` 后不带该 env 的 `git status` 会重写 `.git/index`（hash 变）；带 `GIT_OPTIONAL_LOCKS=0` 则 hash 不变。
- 写操作（`add/commit/reset/stash/merge`）只禁用“可选锁”，必需锁与 `GIT_INDEX_FILE` 显式临时 index 不受影响。
- guest 侧（mod/e2e/验收）若自行调用 `git status` 做诊断，也应带 `GIT_OPTIONAL_LOCKS=0`，否则同样会改 index stat cache（**不是 core 写的**）。

`computeWorktreeTree`：在 `.git/` 下创建 `savesync-index-<pid>-<nano>` 作为 `GIT_INDEX_FILE`：
`read-tree HEAD` →（可选/按谓词）从临时 index `git rm --cached --force --ignore-unmatch` → `git add -A -- .` → `write-tree`；结束删除临时 index 与 `.lock`。不动真实 index/HEAD；临时 index 文件在 `.git/` 内。

### 3.3 `startSync` 流程

`ensureInfoExclude(manifestPaths)`（只写 `.git/info/exclude`，不写 `.gitignore`/工作区）→ `fetch --prune origin <branch>` → `restoreLargeFiles(false)`（只补缺失；排除路径 manifest 不还原）→ 列已跟踪但受管排除的路径（`findTrackedExcluded`，只读）→ `SyncEngine.evaluate` → 按 `options.effectiveDecision(state)` 执行：

- `UP_TO_DATE_CLEAN` → `NO_OP`（不写工作区）。
- `UP_TO_DATE_DIRTY`：`ASK`/`force=false` → `NEEDS_CONFIRM` 零改动；`KEEP_LOCAL`→`KEPT_LOCAL`；`FORCE_MERGE`（该状态无远端差异）→ 降级 `KEPT_LOCAL`；`OVERWRITE_LOCAL`/`ASK+force` → `OVERWRITTEN_LOCAL`。
- `BEHIND_CLEAN` → `merge --ff-only origin/<branch>` + `restoreLargeFiles(true)` → `FAST_FORWARDED`（无 merge commit / 无 stash / 不 push）。
- `BEHIND_DIRTY`：`ASK`→`NEEDS_CONFIRM`；`KEEP_LOCAL`→`KEPT_LOCAL`（不 fetch 结果，不覆盖）；`FORCE_MERGE`/`ASK+force`→`doForceMerge`；`OVERWRITE_LOCAL`→`doOverwrite`。
- `HISTORY_MATCH`：默认 `KEPT_LOCAL`（warning + 允许进入）；`ASK+force` 不强制；仅显式 `FORCE_MERGE`/`OVERWRITE_LOCAL` 生效。
- `AHEAD`：先 `batcher.pushPendingCommits()`（逐提交 `<sha>:refs/heads/<branch>`）；成功 `AHEAD_PUSHED`；失败 `AHEAD_PENDING` + 分类 errorCode + `pendingCommits>=1`，保留全部本地提交，**任何 decision/force 都不 reset ahead**。
- `DIVERGED` → `DIVERGED_REFUSED/DIVERGED`，任何 decision/force 都拒绝。
- `ERROR`（探测失败）→ `ERROR + 具体 errorCode`。

`FORCE_MERGE`（`SyncEngine.forceMerge`）：
1. `stash push --include-untracked -m save-sync-auto-stash-<UTC>`；判断“是否创建 stash”结合输出 `No local changes to save` 与 `refs/stash` 变化。
2. `reset --hard origin/<branch>`；失败保留 stash 并 `GIT_FAILED`。
3. 若创建了 stash：`stash pop`；非 0 → `ERROR/STASH_CONFLICT`，**不 drop/clear**，`stashCreated=true, stashMessage=<msg>`，工作区停在冲突态（含冲突标记）。
4. `restoreLargeFiles(false)`（被 ignore 的大文件不进 stash；本地修改的大文件保留 → 可能仍 `largeDirty`，仅 warning，不报错）。
5. 成功 `FORCE_MERGED`；`stashCreated` 仍为 true（表示本次确实创建过 stash；成功后该 stash 已被 pop 消费）。

`OVERWRITE_LOCAL`：`reset --hard origin/<branch>` → `clean -fd`（**不带 -x**，保留 ignored 原大文件）→ `restoreLargeFiles(true)`。唯一允许丢弃本地未提交改动的路径，必须显式选择。

大文件 manifest 中 `original_path` 命中受管排除规则（如历史 `voxy/...`）：`restoreLargeFiles` 忽略并 warning；`syncLargeFiles` 删除该 manifest 并 warning，不切块、不写 objects、不写 exclude。旧分片对象在 `pruneUnreferencedChunks` 清理。

### 3.4 `autoPush` / 分批 / 补推（`PushBatcher.runPush`）

1. `rev-list --reverse origin/<branch>..HEAD`（`origin/<branch>` 不存在时用 `--reverse HEAD`，支持 init 首批失败后的补推）→ 逐提交 `push --progress origin <sha>:refs/heads/<branch>`；每个成功后 `git update-ref refs/remotes/origin/<branch> <sha>`。**任一失败立即停**：`success=false, pendingPushed=i, commitsCreated=0, pendingRemaining=总数-i, errorCode=classifyPushError`；不得继续 commit。
2. `ensureManagedAndUntrack(manifestPaths)`：写 `.gitignore` + `.git/info/exclude` 受管块；对已跟踪的受管排除/大文件原路径 `git rm --cached --force --ignore-unmatch`（保留工作区）。
3. `syncLargeFiles()`。
4. 计算 **“应提交树”**：`worktreeTree = git.computeWorktreeTree(p -> excludes.isExcluded(p, manifestPaths))`；与 `HEAD^{tree}` 相等 → `success=true, noChanges=(pendingPushed==0), commitsCreated=0`。
5. 否则 `ensureIdentity`（仅缺 `user.name`/`user.email` 时写 repo-local）→ `listUncommittedChanges()`（`git -c status.renames=false status --porcelain=v1 -z --untracked-files=all`，过滤 `!!`，按 path 排序，删除字节 0）→ `planBatches(changes, pushBatchBytes, pushBatchMaxFiles)`（贪心；单文件超 `pushBatchBytes` 独占一批 + warning）。
6. 每批：
   - `git --literal-pathspecs add -A --pathspec-from-file=- --pathspec-file-nul`（UTF-8 + NUL stdin；中文/空格/特殊字符安全；不受 Windows 命令行长度限制）。
   - `git diff --cached --quiet`：0 → 跳过该批。
   - `git commit -m "Auto sync batch i/N <UTC>"`。
   - `git push --progress origin HEAD:refs/heads/<branch>`，成功后 `updateRemoteTracking`。
   - 失败：停止后续批；保留已建 commit（`commitsCreated` 含失败批已建的 commit），`pendingRemaining=rev-list` 剩余数（失败时为 ≥1），`errorCode=classifyPushError`，剩余未提交变化留在工作区；下一次 `pushPending`/`autoPush` 可续。
7. 全部完成：`remaining=countPendingCommits`；`success = remaining==0`；`noChanges = success && pendingPushed==0 && commitsCreated==0`。
8. **不 fetch、不 `--force`、不 reset/丢弃本地提交**；远端已有新提交时 push 被拒 → `NON_FAST_FORWARD`（或按文本归 `PUSH_FAILED`），本地提交保留。

**历史误跟踪清理的两个关键点（core-h 修复，D-05 实锤）**：

- 旧实现 `computeWorktreeTree()`（无谓词）在 autoPush 的 COMPARE 阶段 `read-tree HEAD` 会把 HEAD 里历史误跟踪的 `voxy/`/`logs/` 等重新放回临时 index，`add -A` 再借“已跟踪”身份保留它们 → 若 `.gitignore` 已与 HEAD 相同，`worktreeTree == HEAD^{tree}` 被误判 `noChanges`，untrack 删除永不提交。现改为传 `excludes.isExcluded(p, manifestPaths)` 谓词，临时 index 始终剔除受管排除路径（`!!` 保护规则仍保留 `.sync-chunks`）。
- `git rm --cached` 后这些路径在工作区仍存在且已被 ignore；分批暂存时对它们执行 `git add -A -- <path>` 会报 `The following paths are ignored by one of your .gitignore files`（`-f` 反而会重新加回）。现每批先 `GitClient.ignoredPaths(paths)`（`git check-ignore --stdin -z`，**不带 `--no-index`**，因此仍被 index 跟踪的文件不会被误判），从 add pathspec 中剔除这些 ignored 路径：它们的删除已在 index 中 staged，随该批 commit 生效；`diff --cached` 仍能看到变化。若某批全部是这种路径，则跳过 `add` 直接 commit 已 staged 的删除。
- 结果：`init` 只 untrack 不提交；`autoPush` 提交删除并 push；远端树不再含这些路径、工作区文件与字节保留；再次 `autoPush` 为 `noChanges`。

### 3.5 `initManagedSave`

- 无 `.git` → `NOT_A_REPOSITORY`（绝不 `git init`/改 remote/建 token）。卫兵同 autoPush（禁写/不匹配/worldActive/session.lock 等待）。
- 已有 HEAD：`alreadyInitialized=true`；`ensureManagedAndUntrack` + `syncLargeFiles`；**不 commit/push**；`commitsCreated=0, commitsPushed=0, pendingRemaining=countPendingCommits`；message 提示运行 `push` 提交清理。
- UNBORN：`ensureManagedAndUntrack` + `syncLargeFiles` → 走 `PushBatcher.runPush(false)`：按批 `commit` 后 `push origin HEAD:refs/heads/<branch>`（首批创建远端分支）；若首批 push 失败，本地 commit 保留，`success=false, commitsCreated, pendingRemaining`；之后 `pushPending()` 在 `origin/<branch>` 不存在时按 `rev-list --reverse HEAD` 逐提交补推。
- 空工作区（无任何非忽略文件）的 UNBORN 会创建空初始提交 `--allow-empty` 以确保远端有分支基线。

### 3.6 大文件分片（默认 40 MiB 阈值 / 20 MiB 分片）

- 目录：`.sync-chunks/objects/<chunk_sha256>`（内容寻址，校验通过且存在不重写）、`.sync-chunks/manifests/<id>.json`，`id = sha256(original_path UTF-8)` 前 16 位 hex；字段 `version=1,id,original_path,size,sha256,chunk_size,chunks[]`。
- 扫描所有非 `.git/.sync-chunks/__pycache__/build` 的常规文件；**受管规则（含 extra）命中的路径一律跳过：不读、不切块、不写 objects/manifest/exclude、不 untrack 进分片**。`.sync-chunks` 通过 `!.sync-chunks/`、`!.sync-chunks/**` 保护且永不被 ignore。
- 原始大文件保留工作区供游戏读取；`.git/info/exclude` 追加 `/相对路径`（特殊字符转义）；曾被跟踪则 `rm --cached`；`worktreeTree` 不含它，`largeDirty` 由 manifest 单独判断（`size`+整文件 sha256 不符）。
- `restoreLargeFiles(overwrite)`：按 chunks 顺序流式拼接、**逐块 SHA-256**、整文件大小+SHA-256 校验；写同目录 `*.sync-restore.tmp` 后原子替换；失败清理临时文件。缺失 → 还原；已存在且匹配 → 跳过；已存在不匹配且 `overwrite=false` → 保留（成为 largeDirty）；`overwrite=true` → 覆盖。manifest 的 `original_path`/chunk 哈希做路径穿越与 64-hex 校验；命中排除规则的历史 manifest 忽略并 warning。
- `syncLargeFiles`：先删“命中受管规则”的历史 manifest（warning，不还原）→ 删除已删除/低于阈值的 manifest 并解除 exclude → 分片新大文件/重分片 sha 变化文件/跳过整文件 sha 与分片均有效的文件（仅确保 exclude/untrack）→ `pruneUnreferencedChunks`。
- 真实验收数据：`E:/save-sync-save-copy/联机/voxy/.../000323.sst`（67,762,129 B，SHA-256 `5d1a7f25…ba47d`）复制到非排除路径 `bigdata/000323.sst` → **4 片**（20 MiB + 20 MiB + 20 MiB + 4,847,569 B），最大 blob = 20 MiB，原文件不跟踪，删除后 `startSync` 还原 SHA 一致。同名文件放 `voxy/...` 时：无 manifest、无 objects、index/远端树无 voxy、工作区原文件字节不变。

### 3.7 受管排除

- 内建（不可被配置删除）：`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；保护行 `!.sync-chunks/`、`!.sync-chunks/**`。
- 标记块 `# >>> SaveSync managed >>>` … `# <<< SaveSync managed <<<`：`.gitignore`（会提交，共享规则）+ `.git/info/exclude`（本地，另含大文件 manifest 路径）。保留块外用户内容；幂等；重复调用不重写（内容相同）。
- `SyncConfig` 清洗 `extraExcludeRules`：去空/注释；拒绝含换行、`!` 否定、可能命中 `.git`/`.sync-chunks` 的条目并写入 `configWarnings`（会并入 startSync/autoPush/init 结果 warnings）。`ManagedExcludes.isUnsafeExtraRule` 除 probes 外，**根级 `.git`/`.git/...`、`.sync-chunks`/`.sync-chunks/...` 字面量也一律视为危险**（core-h 加固，覆盖 `.sync-chunks/objects/abc`、`.git/config`）。
- `findTrackedExcluded` 基于 `git ls-files -z` + 规则/manifest 路径匹配（不依赖 `check-ignore`，避免 `.gitignore` 尚未写入时漏判）。`startSync` 不改真实 index/HEAD，只在临时 index 移除这些路径后算树（并在 warnings 提示）；`autoPush`/`init` 才安全 untrack 并提交删除。

### 3.8 token / 认证 / 脱敏

- 仅 `https://` remote 需要 token；`buildEnvironment(network=true)` 调 `httpsHosts()` 读取实际 fetch/push URL 的 host[:port]，再取一次 `tokenSupplier.get()`（trim）；空/null/占位符 → `GitError(AUTH_MISSING)`（不会发起网络请求）；provider 抛异常 → `AUTH_MISSING`（消息只含异常类名，不含 token）。
- env：`GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`GIT_ASKPASS=""`、`LC_ALL=C`、`GIT_OPTIONAL_LOCKS=0`；每个 https host 一组 `GIT_CONFIG_KEY_i=http.https://<host>/.extraHeader`、`GIT_CONFIG_VALUE_i=AUTHORIZATION: basic <base64(authUsername:token)>`、`GIT_CONFIG_COUNT=n`。本地路径/`file://` 不索取 token、不注入。
- token 不进 argv（`buildCommand` 只含 `git -C <repo> ...`）、不进 remote URL、不写 `.git/config`；不缓存到静态字段/磁盘。`Log.registerSecret(token)` + `Log.registerSecret(base64)`；所有日志/异常/结果消息经 `Log.sanitize`（另遮盖 `AUTHORIZATION: basic`、`Basic …`、`GIT_CONFIG_VALUE_0=…`、`ghp_…`、`github_pat_…`、`token=…`），并截断（≤2000 字符）。`SyncException` 消息已脱敏。
- 真实 HTTPS 认证链路由 test-h 的 token 脚本验证；core 单测只验证 env 注入/argv/config/日志脱敏/缺失与 provider 异常（不触网）。

### 3.9 取消 / 关闭

`close()`：幂等；置 `closed`，`CancelToken.cancel()` 置取消标志并 `interrupt()` 当前 runner 线程。`GitClient.run` 每 ≤250ms 检查取消/中断，命中即 `destroyForcibly()` 子进程、join 读线程（≤2s 各），抛 `GitError(CANCELLED)`；后续 mutating 立即 `SHUTDOWN`/`CANCELLED`。`startSync/autoPush/status/init` 以返回值表达；`pushPending` 抛 `SyncException`。`close()` 不等待长操作。

## 4. 与 CONTRACT 的边界/实现选择（测试与集成需知）

1. **卫兵失败时 `SyncResult.state = ERROR`**（包括 `BLOCKED_WORLD_OPEN`/`BUSY`/`REFUSED_*`）：状态在 `fetch/evaluate` 之前被拒，尚未判定；`outcome/errorCode` 给出准确原因，`enterWorldAllowed=false`。`worldActive` 下 `startSync` 不会返回 `BEHIND_DIRTY` 等判定态。
2. **`status()` 不写 `.git/info/exclude`**（CONTRACT 要求）。因此对一个从未运行过 `startSync/autoPush/init`、又没有 `.gitignore` 受管块的仓库，若工作区存在 `voxy/` 等文件，`status()` 的 `worktreeTree` 会按 git 当时实际 ignore 规则计算，可能报 `UP_TO_DATE_DIRTY`；一旦首次 `startSync`（写 info/exclude 后评估）或 `autoPush/init`（写 `.gitignore`+info/exclude）即一致。UI 可在首次同步后刷新状态。这是契约的明确取舍，不是误判回归。
3. `origin/<branch>` 缺失但本地有 HEAD：`status/startSync` 判 `ERROR/FETCH_FAILED`（message：尚未 fetch 或远端无分支）；HEAD 无 commit → `ERROR/UNBORN_HEAD`。`pushPending`/`autoPush` 在 `origin/<branch>` 缺失且本地有提交时按全部本地提交补推（支持 init 重试）。
4. `status(boolean fetch)` 是 core 的只读扩展：`fetch=true` 会先 `fetch --prune`（仅更新 remote refs），短暂 `tryLock`（并发 mutating → `BUSY`），允许 worldActive；不写工作区/真实 index/HEAD、不 restore、不写 exclude、不 commit。
5. `FORCE_MERGED` 成功时 `stashCreated=true`（表示创建过 stash，pop 后已自动消费）；`FORCE_MERGED` 后可能仍有 `largeDirty`（被 ignore 的大文件不进 stash），只 warning，不算错误。
6. `autoPush` 首次调用若工作区还没有 `.gitignore` 受管块，会把新建的 `.gitignore` 作为一个普通变化提交（`commitsCreated>=1, noChanges=false`）；之后才可能 `noChanges`。`pushPending()`/`startSync`（AHEAD 路径）不会写 `.gitignore`。
7. 推送失败分类：`AUTH_*` 优先；文本命中 `non-fast-forward|fetch first|updates were rejected|[rejected]|failed to push some refs|...` → `NON_FAST_FORWARD`，否则 `PUSH_FAILED`。注意 `failed to push some refs` 较宽：某些非 non-ff 的远端拒绝（如 hook 拒绝）也会归为 `NON_FAST_FORWARD`；两者都表示“本地提交保留、可补推/协调”，**绝不 force**。测试对 hook 拒绝接受 `NON_FAST_FORWARD` 或 `PUSH_FAILED`。
8. `initManagedSave` 的 UNBORN 分批用 `HEAD:refs/heads/<branch>`；若远端同名分支已存在且历史不相关 → 首批 push 被拒（`NON_FAST_FORWARD/PUSH_FAILED`），本地 commit 保留，不会覆盖远端。
9. 已跟踪排除路径的 untrack 只在 `autoPush/init` 发生；`startSync` 仅 warning + 临时 index 视作已移除（因此 `startSync` 可能在有历史误跟踪的仓上判 `UP_TO_DATE_CLEAN` 而实际 index 仍跟踪它们——`autoPush/init` 才真正清理）。这是 CONTRACT §5.2 的明确分工。
10. 大文件阈值常量：`DEFAULT_CHUNK_THRESHOLD_BYTES=40 MiB=41_943_040`、`DEFAULT_CHUNK_SIZE_BYTES=20 MiB=20_971_520`；`SyncConfig.MIB` 等常量可查源码。`chunkSize` 必须 < `chunkThreshold`（校验）。

## 5. core-h 接手后的修复（真实缺陷）

| # | 文件 | 问题 | 修复 |
|---|---|---|---|
| 1 | `GitClient.buildEnvironment` | 只读 `status()/evaluate()` 的 `git status/ls-files` 会 opportunistic 重写 `.git/index`（世界打开期间也会；违反只读/触发 E2E 误报） | 对所有 core 子进程统一 `GIT_OPTIONAL_LOCKS=0`；单测 `upToDateClean_noOp_andStatusDoesNotRewriteIndex` 验证 hash 不变 |
| 2 | `PushBatcher` + `GitClient.ignoredPaths` | **D-05 真 bug**：历史误跟踪的 `logs/voxy/session.lock/level.dat_old` 经 init `rm --cached` 后，autoPush 分批 `git add -A -- <paths>` 对显式 ignored 路径报 `The following paths are ignored…` → COMMIT 阶段 `GIT_FAILED`，清理无法提交；且 HEAD 历史误跟踪路径在 COMPARE 的临时 index 中“复活”，`.gitignore` 已提交时会把清理误判 `noChanges` | COMPARE 传 `excludes.isExcluded(p, manifestPaths)`；新增 `ignoredPaths` 并从 add pathspec 剔除已 staged 删除的 ignored 路径；`ExcludesAndChunkingCoreTest.pretrackedExcludedFiles…` 覆盖（含 `.gitignore` 已在 HEAD 的关键回归条件） |
| 3 | `ManagedExcludes.isUnsafeExtraRule` | 字面量 `.sync-chunks/objects/abc` 未被判危险（probes 只覆盖 64-hex 示例名），与“不得命中 .sync-chunks”契约不符 | 根级 `.git`/`.git/…`、`.sync-chunks`/`.sync-chunks/…` 直接判危险；测试保留该输入并断言被过滤 + warning |

> 其余在 19:30–19:52 出现的验收/单测失败均为**测试侧问题**（非 core 产品 bug）：系统 gitconfig `core.autocrlf=true` 导致克隆出 CRLF 工作区（clone 需 `-c core.autocrlf=false -c core.eol=lf`）；`snapshot` 未排除 `.git` 目录自身 mtime（fetch 写 FETCH_HEAD）；B-03 提交数公式；B-06 `gitOk().strip()` 丢 stash blob 尾换行；B-12 在 worldActive 卫兵下期望 `BEHIND_DIRTY`；D-01 用真实 gzip `level.dat` 覆盖后却期望文本；以及 core 单测默认 root 与独立 launcher 共用目录造成的并发互删（已改每 JVM 唯一 root）。均由 test-h/我同步修正。

## 6. 测试与真实结果

### 6.1 core 新增单测（`src/test/java/dev/savesync/core/**`，4 文件 17 用例）

| 类 | 用例 | 覆盖 |
|---|---|---|
| `CoreTestSupport` | — | 独立夹具：bare + seed + 两台克隆（强制 LF）、git CLI oracle、update hook（`reject.flag`/`reject-after.txt` 注入 push 拒绝并记录 push 链）、worktree 快照、sha256、每 JVM 唯一 root `E:/save-sync-mod-test/core-h/work/run-<pid>-<millis>`（`-Dsavesync.core.test.root` 可覆盖）、用例结束删除 caseDir（清只读 .git 对象） |
| `StateMachineCoreTest` | 10 | clean NO_OP + index 不变；UP_TO_DATE_DIRTY ASK 零改动/KEEP_LOCAL/autoPush（中文路径）/再次 noChanges/force→OVERWRITTEN_LOCAL；BEHIND_CLEAN 真 ff（无 merge、无 stash、无 push）；BEHIND_DIRTY default/KEEP_LOCAL/FORCE_MERGED（保留本地 edits+marker）→ autoPush 推送链；FORCE_MERGE 冲突→`STASH_CONFLICT`、stash 原文含尾换行、不丢 marker、不 push；AHEAD 补推 + push 被拒→AHEAD_PENDING→解除后 `pushPending` 补推且不重做；DIVERGED 所有 decision/force 拒绝零改动；HISTORY_MATCH 默认与 force 均 KEPT_LOCAL；worldActive 四操作拒绝 + status 可用 + session.lock 占用拒绝/释放后 autoPush 成功；非受管/remote mismatch/公开仓默认禁写/`allowPublicRemoteSync=true` 策略放行（只读 status 验证） |
| `BatchingAndTokenCoreTest` | 4 | `planBatches` 贪心/超限独占+warning/空输入；真实多批 autoPush（`.gitignore` 独占批 + 5 文件按 maxFiles=2 → 4 批），第 2 批 push 被 hook 拒绝→保留 commits、pending、后续 `pushPending` 补推 + `autoPush` 续完剩余批 + 连续 fast-forward push 链 + 最终 clean；token 仅 env 注入（GIT_CONFIG_VALUE_0/KEY/COUNT、各 env）、argv/config/remote 无凭据、`Log.sanitize` 遮盖 token/Authorization/Base64、缺失或 provider 异常→`AUTH_MISSING` 且不泄漏；`SyncConfig` 默认值 + extra 规则清洗（否定/换行/`.git`/`.sync-chunks` 字面量均忽略+warning）+ 受管匹配 voxy/logs 等 |
| `ExcludesAndChunkingCoreTest` | 3 | ① 真实 64.62 MiB sst 放非排除路径 `bigdata/000323.sst`：autoPush 后 manifest 字段/id/4 片/各片字节、objects 存在、原文件不跟踪不 ignore 错、`.sync-chunks` 被跟踪、远端 tree 无原文件、最大 blob=20 MiB、删除后 `startSync` 还原 SHA 一致且无临时文件；② 同名 sst 放 `voxy/...`：无 chunks/manifest、不跟踪、远端无 voxy、最大 blob<1MB、原文件字节不变、后续仅 voxy 变化 noChanges；③ 历史误跟踪 `logs/voxy/session.lock/level.dat_old` + `.gitignore` 已在 HEAD：init 只 untrack 不提交→autoPush 清理提交+push、远端树/ index 无这些路径、工作区文件保留、连续 ff、再 autoPush noChanges |

运行方式（两种）：

```powershell
# 推荐：Gradle（test-h/CI 执行；默认 root 自动每 JVM 唯一，不冲突）
$env:JAVA_HOME='D:\JDK\jdk-21.0.11.10-hotspot'
.\gradlew.bat -I tools\init-mirrors.gradle test --tests "dev.savesync.core.*" --console=plain

# 独立 javac + JUnit launcher（不写 build/，core-h 验证用；脚本在 E:\save-sync-mod-test\core-h\runner\）
# 1) javac core main -> classes-main；2) javac core tests -> classes-coretest；3) RunTests 选择器
powershell -File E:\save-sync-mod-test\core-h\runner\run-core-tests.ps1 -Csv 'dev.savesync.core.StateMachineCoreTest;dev.savesync.core.BatchingAndTokenCoreTest;dev.savesync.core.ExcludesAndChunkingCoreTest' -LogName core-full
```

真实结果（test-h 独占运行的 `gradlew test` 全量，见 `test-logs/run-full-195008.log` 与 `build/test-results/test/TEST-*.xml`）：

| 运行 | 结果 | 日志 |
|---|---|---|
| **全量 `gradlew test`**（13 suites / **75 tests**） | **75 passed, 0 failed, 0 skipped, 0 errors；BUILD SUCCESSFUL in 4m 19s** | `test-logs/run-full-195008.log`、`build/test-results/test/TEST-*.xml` |
| core 单测（17 = StateMachine 10 + Batching/Token 4 + Excludes/Chunking 3） | **17/17 PASSED**（StateMachine 64.1s、Excludes/Chunking 27.0s、Batching/Token 12.9s） | 同上；`TEST-dev.savesync.core.*.xml` |
| 验收 B 状态机 16 | 16/16 PASSED | `run-full-195008.log`（此前 `run-b3-193757.log` 21/21 为 B16+C3+D2） |
| 验收 C 分片 3、D 排除 2 | 5/5 PASSED（含真实 64.62MiB 4 片/≤20MiB/还原/更新/损坏、voxy 排除、D-05 误跟踪清理） | `run-full-195008.log` |
| 验收 A 扫描 7 | 7/7 PASSED（A-08 已按 seeder 初始化后 `联机` 为受管 Structure-1 仓的新前提更新） | `run-full-195008.log` |
| mod 单测 5 类 + Smoke 2 | 5+5+5+6+7+2 = 30/30 PASSED | 同上 |

中间过程（供排障参考）：`run-core-194808.log` 为 test-h 独占的 core-only 首跑：17 tests / 15 passed / 2 failed，两个失败均为本单测自身 oracle 假设错（`loadManifests()` 的 key 是 `original_path` 而非 manifest id；夹具用裸路径 push 未更新 `origin/main` 导致 `init.pendingRemaining` 实为 1），**非产品 bug**；修正测试后在全量 195008 中 17/17 通过。`E:\save-sync-mod-test\core-h\logs\core-light-03.log` 等为 core-h 隔离 root 的过程运行（13/14，唯一失败同为测试断言，已修），仅作过程证据，不替代全量结果。

关键日志目录：`E:\JavaProjects\save-sync-mod\test-logs\`（验收/全量）、`E:\save-sync-mod-test\core-h\logs\`（core-h 独立运行与证据）。

## 7. 已知风险 / 未验证项

- **未在 core 单测中验证**：真实 HTTPS token 认证端到端（仅 env 注入/脱敏单测；真实网络由 test-h 的 token 脚本与 e2e 验证）；`close()` 在 git push/fetch 中途的强制销毁时序（代码路径有取消检查，但无稳定单测）；`BUSY` 跨线程竞争；进程崩溃/强杀后残留 `session.lock` 文件（OS 锁随进程释放，探测只看 OS 锁）。
- `status()` 在首次 `startSync/autoPush/init` 前可能把未受管忽略的 `voxy/` 计入 dirty（见 §4.2）；UI 首次同步后刷新即可。
- Windows 长路径/文件名大小写、Git 版本：`--pathspec-from-file`/`--pathspec-file-nul` 需 git ≥ 2.26（本机 Git 2.54 实测）。`core.longpaths` 需用户环境为长存档路径开启（模组/文档提示）。
- 大文件不是逐字节合并：`FORCE_MERGE` 时被 ignore 的大文件不 stash，本地修改保留并可能在退出后重新分片上传（`largeDirty` warning）。分片阈值/单块大小改动后旧 manifest 会按新参数重分片（`syncLargeFiles` 逻辑）。
- `check-ignore` 跳过策略依赖 `ensureManagedAndUntrack` 先执行；若用户把**非受管**规则命中的已跟踪文件（例如自定义 `.gitignore` 里的 `*.dat`）留在 index，`ignoredPaths` 不会报告 tracked 文件，仍按正常修改暂存（符合 git 语义）。
- 真实 GitHub 仓库大小/推送上限：单批默认 512 MiB/1500 文件，低于 GitHub 推送限制；超大单文件（>100 MiB 且未达分片阈值不可能，阈值 40 MiB 已覆盖）或单批失败会保留本地提交，需按错误提示重试/拆批。
- 时间/磁盘：core 单测大文件测试峰值约 64.62 MiB（原始）+64.62 MiB（objects）+64.62 MiB（还原）+少量文本 ≈ 195 MiB，用例结束删除；E 盘紧张时请单独跑/确认空余 ≥250 MiB。

---

## 8. 追加（2026-12-30）：取消当前同步 API / 推送进度钩子（task-9 + task-13 + task-14）

> 独立 helper 进程、`HelperIpc` 状态/取消 IPC、`PushJournal`/`HelperTimeouts`/超时/续推/续取消的完整协议、
> 实测结果与限制见 **`docs/HELPER-NOTES.md`**；本节只记录 core 包内的最小改动。

### 8.1 `SyncService.cancelRunning()` 与 `GitClient.CancelToken`

- 新增 `public boolean cancelRunning()`：取消**当前正在执行**的 `startSync`/`autoPush`/`pushPending`/`initManagedSave`
  的 git 子进程/等待，**不置 `closed`、不永久关闭**；无运行中操作（含仅 `status()` 在跑）返回 `false` 且不改变状态。
  可跨线程调用；`GitClient` 每 ≤250ms 检查取消，命中即 `destroyForcibly()` 当前 git 子进程并抛
  `GitError(CANCELLED)`（`pushPending` 按契约抛 `SyncException(CANCELLED)`）。
- `CancelToken` 重构：`cancel()`（`close()` 用）永久置位；`cancelRunning()` 只置“本次调用取消”标志并 `interrupt()` 当前 runner，
  返回是否有 runner；`begin()` 清本次标志并登记线程；`end()` 在当前线程被 `cancelRunning()` 取消过时 `Thread.interrupted()`
  清中断标记并复位，**同一 service/同一线程随后可重试成功**（单线程 worker 不会因残留 interrupt 立即 CANCELLED）。
  `isCancelled()` = 永久关闭 ∨ 本次取消。
- 取消结果：`startSync` 不抛异常（fetch 取消→`ERROR/CANCELLED`；AHEAD 补推取消→`AHEAD_PENDING/CANCELLED`、本地提交保留、
  `pendingCommits≥1`）；`autoPush`→`success=false, errorCode=CANCELLED`、已建本地提交保留、`pendingRemaining≥1`；
  `initManagedSave`→`success=false/CANCELLED`；`pushPending`→`SyncException(CANCELLED)`。取消后立刻重试可能 `BUSY`（原调用收尾持锁），稍候即可。
- `PushBatcher` 取消结果修复：取消置位后 `git` 调用会被 `cancel.check()` 拒绝，原 catch/结果构造里的 `git.tryRevParse` 会二次抛
  `CANCELLED` 导致 `SyncService` 外层兜底返回 `commitsCreated=0/pendingRemaining` 错；现全部改用 `safeTryRevParse`，并缓存
  `lastLocalHead/lastRemoteHead`：每批 **commit 后、push 前**更新 `lastLocalHead`（=HEAD）；每次 push 成功/补推成功后更新
  `lastRemoteHead`；补推循环前把 `lastLocalHead` 设为 pending 列表最后一个（=HEAD）。因此取消时 `PushResult.localHead` 仍是
  取消时本地 HEAD（含未推提交）、`remoteHead` 是最后一次成功推送提交；`commitsCreated/batchesPushed/pendingRemaining` 准确。
  取消后 `autoPush` 重试：`origin/main..HEAD` 只含未推提交（已推成功的批已 `update-ref refs/remotes/origin/<branch>`），先补推、再提交剩余批次。
- 已知限制：取消只 `destroyForcibly` 直接 git 子进程；其孙进程（hook 的 sh/sleep、upload-pack 等）可能在 OS 层短暂残留并持有目录/远端锁
  （test-h 观察约 10s），不按进程树强杀（避免误杀凭证助手/远端进程）。

### 8.2 推送进度钩子 `PushProgress` / `SyncService.autoPush(PushProgress)`

- 新增 `dev.savesync.core.PushProgress`（函数式默认空实现接口）：`onPlanned(plannedBatches, plannedBytes)`、
  `onBatchCommitted(index, sha, files, bytes)`、`onBatchPushed(index, sha, files, bytes)`；回调在同步线程同步执行，
  抛出的 `RuntimeException` 由 core 捕获并 WARN，**不影响同步结果**（`safeProgress`）。
- `SyncService.autoPush(PushProgress progress)` 新重载（旧 `autoPush()` 等价传 `null`；卫兵/锁/取消/结果语义完全相同）；
  `PushBatcher.autoPush(PushProgress)`/`runPush(boolean, PushProgress)` 内部回调：计划后 `onPlanned`（新批次数=本次 `planBatches`
  的批数、字节和=`changes` 字节和；空初始/兜底单批 `onPlanned(1,0)`）；每批 `git commit`+`rev-parse` 后、**push 前**
  `onBatchCommitted(index=1-based, sha, files, bytes)`；push 成功后 `onBatchPushed(...)`；补推遗留提交（`origin/main..HEAD`）
  成功后 `onBatchPushed(0, sha, 0, 0)`（0=非本次新批，调用方按 sha 匹配）。`initialCommitAndPush()` 不接钩子。
- 该钩子只供 helper 写 `PushJournal`；模组仍只调用既有公开 API/读 journal 文件（不 import `PushProgress` 亦可）。
  `PushJournal`/`JournalTracker`/`HelperTimeouts` 等位于 `dev.savesync.helper`，详见 `HELPER-NOTES.md`。

### 8.3 本追加的测试与结果

- 新增 `src/test/java/dev/savesync/core/CancelRunningCoreTest.java`（4 例）：空闲 `cancelRunning=false`/不影响后续；
  `startSync` AHEAD 慢 `pre-receive` 取消→`AHEAD_PENDING/CANCELLED` 保留提交→同 service 同线程重试 `AHEAD_PUSHED`；
  `autoPush` 慢推取消→`CANCELLED`、`commitsCreated≥1`、`pendingRemaining≥1`→同线程重试补推成功；
  `pushPending` 取消→`SyncException(CANCELLED)` 后重试成功；`close()` 仍永久 SHUTDOWN。Windows 用 Git for Windows sh
  `sleep/touch`；hook 已设 POSIX 可执行位；测试用标记文件（`slow.started/slow.finished`）避免时序竞态。
- helper 测试/harness 见 `HELPER-NOTES.md` §9：独立 heredoc 单测 24/24（含上述 4 例）与 harness 8/8（含总超时→`TIMED_OUT`→`--resume`→`COMPLETED`、
  WAITING/PUSHING 取消、已推首批保留、失败重试、token canary、64MiB 堆内存采样）。结果文件 `test-logs/helper/run-20261230-134157/`。
- 兼容性：新增重载使方法引用 `svc::autoPush` 产生歧义（`autoPush()` vs `autoPush(PushProgress)`）；测试/调用方改用
  `() -> svc.autoPush()` 或显式 `autoPush((PushProgress) null)`。既有源码二进制行为不变。


### 8.4 2026-12-30 18:05 修复：`cancelRunning` 杀进程树 + 取消/超时后的远端对账（E2E 阻断 bug；G-03/G-04）

> 完整语义矩阵/证据见 `docs/HELPER-NOTES.md` §10；本节只记 core 改动。

- **`GitClient.destroy(Process)`**：由“只 `destroyForcibly()` 顶层进程”改为**杀整棵进程树**：≤3 轮快照 `process.descendants()`（累计 `seen`，逆序先杀后代再杀顶层）→ 父进程退出后对 `seen` 补杀并**有界等待（≤5s）直到顶层与累计后代全部 `!isAlive()`**；关闭 stdin。覆盖取消/超时/中断/输出线程中断所有失败路径。修复 E2E：慢 `pre-receive`（sleep 180）取消后 `git-receive-pack`/hook `sh`/`sleep` 继续运行导致远端 main 稍后被更新。
- **只读对账 API（忽略 cancelToken/残留中断；不动工作区/HEAD/index）**：
  - `cleanupTryRevParse(rev)`、`cleanupCountPendingCommits(branch)`、`cleanupCountCommitsAfter(remoteSha)`（`rev-list --count remoteSha..HEAD`）、`cleanupUpdateRemoteTracking(branch, sha)`（仅更新 `refs/remotes/origin/<branch>`）、`cleanupLsRemoteHead(branch)`（`git ls-remote origin refs/heads/<branch>` 取远端真实 SHA，凭据仍仅 env）。
  - **`remoteGetUrls(push)` 改为 `run(..., ignoreCancel=true)`**：`run(..., network=true)` 的 `buildEnvironment` → `httpsHosts()` → `remoteUrls()` 原先走被取消检查的 `runAllowFailure`，取消后抛 CANCELLED 被 cleanup 吞成 null → `cleanupLsRemoteHead` 永远失败并回退旧 `origin/main`（G-04 直接根因）；改后只读 URL 查询不受取消影响。
  - 新增私有 `run(..., boolean ignoreCancel)` 重载；`run(...)` 旧 6 参签名委托 `ignoreCancel=false`；cleanup 系列内部先 `Thread.interrupted()` 清中断、finally 恢复调用线程中断状态。
- **`PushBatcher.reconcileCancelled`**（`catch (GitError)` 且 `code==CANCELLED` 且已有推送工作）：真实远端 SHA 优先（ls-remote → `rev-list --count remote..HEAD`），ls-remote 失败才回退本地跟踪引用；**`pendingFinal==0 && remoteActual!=null` → `success=true/errorCode=NONE/pendingRemaining=0`**、`batchesPushed=max(batchesPushed, commitsCreated)`、补推计数修正、`cleanupUpdateRemoteTracking` 对齐跟踪引用、`onBatchPushed(0, remoteSha)` 让 journal 标 PUSHED；`pendingFinal>0` → `CANCELLED` 但 `remoteHead/pendingRemaining/batchesPushed/pendingPushed` 按远端实际修正并标记已落地提交；**对账失败/无法确认 → `CANCELLED` + `PushResult.outcomeUnknown=true`**（不宣称已取消）。VERIFY 阶段 `bestEffortRemaining()<0` 时改用 cleanup 对账；取消恰在 push 成功后（如 `onBatchPushed` 回调内触发）仍判成功。
- **`PushResult.outcomeUnknown`**：新 `public final boolean outcomeUnknown`（旧 13 参构造器委托新 14 参构造器，等价 false）；仅取消/超时对账失败时 true。`PushHelperMain`：`outcomeUnknown` → journal 保持 `CANCEL_PENDING`、state `FAILED`（“取消未确认：远端状态无法对账…”）、ack `CANCEL_FAILED`、exit 1；总超时 unknown → `TIMED_OUT` + message 附“远端状态未确认”。（mod 侧按 journal/ack 既有语义处理即可，mod-h 已对齐 `CANCEL_FAILED`/`CANCEL_PENDING`。）
- **测试**：新增 `CancelTreeKillAndRaceCoreTest`（2 例）：① pre-receive `sleep 5` 后 exit 0，取消后等 6.5s 远端/origin 未动、`slow.finished` 不存在、无残留进程、重试恰 1 次被接受 push；② post-receive `sleep 4` 窗口（远端已更新、push 未返回）取消 → `success=true/NONE/pending=0/remoteHead=localHead/batchesPushed=1`、origin 跟踪对齐、等 5s 远端不变且 post 被杀、重试 `noChanges` 不新增 push。`CancelRunningCoreTest` 的 `waitSlowFinished` 改为断言取消后 `slow.finished` 不出现并立即重试（进程树已被杀）。结果：core 取消测试 **6/6**（`core-cancel-all-03.log`）；helper 单测 20/20；harness 8/8（`test-logs/helper/run-20261230-180710/`）；test-h G 组 G-01..G-04 **4/4 PASS**（`run-g5-180549.log`，18:05:51 编译含本次改动）。E2E 复测由 e2e-h 记录。
- **未验证/边界**：HTTPS 远机在取消生效前已收到 pack 的 push 不能撤回（靠 ls-remote 对账按“已推/部分已推”或 `outcomeUnknown`→`CANCEL_FAILED`/`CANCEL_PENDING` 诚实报告）；`outcomeUnknown` 无真实网络故障端到端（代码+字段+helper 分支已编译，G 组覆盖正常/确认路径）；杀树 ≤5s + ls-remote 20s 超时计入取消预算（≥20s），极慢时 watcher `forceCancelTimeout` 走 CANCEL_PENDING+`CANCEL_FAILED`+exit1；G-02 类“commit 前取消”计时测试需 marker 确定性（产品行为正确）。
