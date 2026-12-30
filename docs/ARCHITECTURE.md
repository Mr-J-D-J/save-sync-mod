# SaveSync 架构设计（ARCHITECTURE）

> 版本：v0.9（2026-12-29，architect）。项目：`E:\JavaProjects\save-sync-mod`（modId `savesync`，包根 `dev.savesync`）。目标：Minecraft 1.21.1 + NeoForge 21.1.268 + Java 21。
> 配套：`docs/CONTRACT.md`（API/字段/决策表权威）、`docs/EVENT-TIMING.md`（NeoForge/MC 源码实证与 Mixin 细节）、`docs/TEST-PLAN.md`（test-dev 验收）、`docs/CORE-NOTES.md` / `docs/MOD-NOTES.md`（实现备注）。
> 本文解释“为什么这样设计”和整体验收矩阵；签名细节以 CONTRACT 为准。

---

## 1. 目标与非目标

**目标**
1. 朋友轮流共用一个存档：打开世界前自动把本地存档更新到 GitHub 存档仓库（默认 `Structure-1`；**用户 2026-12-29 决定该仓为公开仓**）最新；退出世界并完全释放文件后自动 commit + push 回去；push 失败保留本地提交、下次补推。
2. 保持 demo 已验证的核心细节：Git 子进程、非交互 HTTPS token（`GIT_CONFIG_COUNT` 环境注入，不落盘/不进 argv）、工作区 tree hash、大文件内容寻址分片、分批 commit+push、失败逐提交补推、UTF-8/中文路径、`--pathspec-from-file=- --pathspec-file-nul`。
3. **新需求（本轮）**：扫描所有存档 → 有 `.git` 才继续 → remote 属于配置 allowlist 才纳入同步；否则只展示、绝不修改。**默认 allowlist 为存档仓库 `https://github.com/Mr-J-D-J/Structure-1.git`**（用户 2026-12-29 决定为**公开仓**；token 仅对该仓有效、对模组源码仓失效；README 记录可见性与 GitHub 限制）；模组源码仓 `save-sync-mod` 只放代码、不在默认 allowlist，仅保留在 `KNOWN_PUBLIC_REPOS` 保护列表。`allowPublicRemoteSync` 仅针对 known-public（模组源码仓），默认 allowlist 里的 Structure-1 按普通仓正常同步、不被默认拦。模组可在 Mods 菜单 Config 或 TOML 配置 allowlist。
4. **安全优先**：世界未完全关闭不 pull/reset；退出后完全保存并释放 `session.lock` 再 push；不静默覆盖本地脏改动；世界打开期间禁止改档；token 不泄露；后台线程、UI 不阻塞、可取消/关闭不挂起游戏。

**非目标（MVP 不做）**
- 通用 Git 客户端/GitHub 建仓/PR/冲突合并 UI；不自动解决二进制 `.mca` 冲突（报错并保留 stash/提交）。
- Git LFS；远端单写者锁（群聊约定；远端锁列为后续增强）；多人同时编辑。
- 专用服务器（本模组纯客户端；`@Mod(dist=CLIENT)`）；Realms/第三方服务器存档；新世界创建时的同步（`createFreshLevel` 不拦截）；云盘/多 remote 同步。
- 自动 `git init` 或替用户创建仓库：`init` 仅对已有 `.git` 且 allowlist 命中的仓显式运行。

---

## 2. 总体架构

```text
┌──────────────────────────── Minecraft 客户端（NeoForge 1.21.1）────────────────────────────┐
│  Mixin: WorldOpenFlowsMixin (HEAD, cancel)                                                   │
│    └─ SaveSyncOpenGate: 拦截“打开世界” → 自建 Loading/Confirm/Error Screen → 异步同步 → 放行  │
│                                                                                              │
│  NeoForge 事件：ServerStoppedEvent（保存+锁释放后）→ 调度 autoPush                           │
│                 RegisterClientCommandsEvent → /savesync …                                    │
│                 ModConfigEvent.Loading/Reloading → 刷新策略缓存                              │
│  Mods 菜单 Config：IConfigScreenFactory → ConfigurationScreen（读 savesync-common.toml）     │
│  SaveSyncScreen（可选）：扫描结果列表、pull/push/retry/init 按钮（受管才可操作）              │
│                                                                                              │
│  mod 侧：TokenProvider（env/独立文件→Supplier<String>）、ScanRoots（gameDir/saves + PCL    │
│          versions/*/saves + extra）、SaveSyncRuntime（单线程 worker、缓存 SyncService、状态） │
│          Config → SyncConfig 映射、聊天/日志提示、shutdown hook 有界等待                       │
└──────────────────────────────────────────────┬───────────────────────────────────────────────┘
                                               │ 仅调用 core 公开 API（§3）
┌──────────────────────────────────────────────▼───────────────────────────────────────────────┐
│  dev.savesync.core（纯 Java 21，无 MC/NeoForge 依赖，可独立单测/验收）                        │
│  扫描/白名单（mod-dev 落盘）：RemotePolicy · SaveScanner · SaveEntry · SaveKind · GitConfigReader │
│  编排（core-dev）：SyncService（每存档一实例，互斥锁，卫兵+状态机+pushPending+init）           │
│  引擎：SyncEngine（状态判定/动作）· GitClient（子进程/env/临时 index/tree hash）              │
│        LargeFileChunker（分片/还原/manifest/exclude）· PushBatcher（分批/补推）               │
│        ManagedExcludes（受管排除标记块/untrack）· SaveLock（静态 per-path ReentrantLock）      │
│        Log / SecretRedactor（脱敏）· Json · Change · GitResult / GitError                     │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
```

### 2.1 数据流（一次完整生命周期）

1. **扫描**：`SaveScanner.scanRoots([...])`（只读）→ `List<SaveEntry>`；每项分类 `MANAGED` / `NO_GIT` / `REMOTE_NOT_ALLOWED` / `PUSH_BLOCKED_PUBLIC_REPO` / `PROBE_ERROR`。仅 `MANAGED` 可进入后续。
2. **打开受管世界**：Mixin HEAD 拦截 → `SaveSyncOpenGate` → 后台 `SyncService.startSync(SyncOptions.defaults())`：
   - 卫兵（closed/lock/受管重校验/worldActive/session.lock）→ fetch → 补缺失大文件 → 计算状态 → 按 `DirtyDecision` 执行。允许进入时主线程放行原版 `openWorld`（bypass 重入），置 `worldActive=true`；需确认时弹自建确认界面；拒绝时不放行。
3. **游玩**：Minecraft 持有 `session.lock`，`worldActive=true`；任何对当前存档的 mutating core 调用都被拒绝（`BLOCKED_WORLD_OPEN`）；`/savesync status|scan|list` 可读。
4. **退出世界**：`ServerStoppedEvent`（vanilla 已完成保存并 `storageSource.close()` 释放锁）→ 服务器线程只做 `setWorldActive(false)` + `worker.submit(autoPush)` → 后台：
   - 补推遗留提交 → `ensureManagedExcludes` → `syncLargeFiles` → 算 tree → 分批 add/commit/push；失败保留本地 commit；结果回主线程聊天/日志。
5. **退出游戏**：shutdown hook 等 worker 空闲（≤20s）→ 完成或中断（本地 commit 保留，下次补推）。

### 2.2 状态机（稳定语义名）

`SyncState`：`UP_TO_DATE_CLEAN`（prompt CASE 1 / demo CASE 3）、`UP_TO_DATE_DIRTY`（CASE 2 / demo CASE 4）、`BEHIND_CLEAN`（CASE 3 / demo CASE 1）、`BEHIND_DIRTY`（CASE 4 / demo CASE 2）、`HISTORY_MATCH`（CASE OTHER）、`AHEAD`、`DIVERGED`、`ERROR`。**编号冲突**：prompt 4.2 为权威；demo README 编号仅历史参考；代码/日志只用语义名（必要时标注 “prompt CASE n” / “demo CASE n”）。

判定：
```text
fetch --prune origin <branch> → restoreLargeFiles(false)（只补缺失）
localHead/remoteHead/headTree/worktreeTree/largeDirty → dirty = tree 不同 || largeDirty 非空
behind = local!=remote && isAncestor(local, remote)
ahead  = local!=remote && isAncestor(remote, local)
matchesHistory = localHistoryTrees.contains(worktreeTree) && largeDirty.isEmpty()
```
分类优先级：`local==remote` → CLEAN/DIRTY；`behind` → CLEAN / `!matchesHistory`→BEHIND_DIRTY / `matchesHistory`→HISTORY_MATCH；`ahead`→AHEAD；否则 DIVERGED。

**安全决策矩阵（默认从不自动破坏本地改动/提交）**：

| 状态 | 默认 ASK | force=true | KEEP_LOCAL | FORCE_MERGE | OVERWRITE_LOCAL |
|---|---|---|---|---|---|
| UP_TO_DATE_CLEAN | NO_OP | NO_OP | NO_OP | NO_OP | NO_OP |
| UP_TO_DATE_DIRTY | **NEEDS_CONFIRM（零改动）** | OVERWRITTEN_LOCAL | KEPT_LOCAL | KEPT_LOCAL（不破坏） | OVERWRITTEN_LOCAL |
| BEHIND_CLEAN | FAST_FORWARDED | 同左 | 同左 | 同左 | 同左 |
| BEHIND_DIRTY | **NEEDS_CONFIRM（零改动）** | FORCE_MERGED（冲突→ERROR/STASH_CONFLICT，保留 stash） | KEPT_LOCAL | FORCE_MERGED | OVERWRITTEN_LOCAL |
| HISTORY_MATCH | KEPT_LOCAL + warning | KEPT_LOCAL（force 不强制） | KEPT_LOCAL | FORCE_MERGED（仅显式） | OVERWRITTEN_LOCAL（仅显式） |
| AHEAD | 尝试补推：AHEAD_PUSHED / AHEAD_PENDING；**永不 reset** | 同左 | 同左 | 同左 | 同左 |
| DIVERGED | DIVERGED_REFUSED | 同左 | 同左 | 同左 | 同左 |
| ERROR | ERROR + 具体 code | 同左 | 同左 | 同左 | 同左 |

- `FORCE_MERGE`：`stash push --include-untracked -m save-sync-auto-stash-<UTC>` → `reset --hard origin/branch` → `stash pop`；冲突时**保留 stash**、报 `STASH_CONFLICT`、禁止进入世界直到手动处理；成功后 `restoreLargeFiles(false)`（保留本地已修改的大文件）。
- `OVERWRITE_LOCAL`：`reset --hard origin/branch` → `clean -fd`（**不用 `-x`**）→ `restoreLargeFiles(true)`；是唯一会丢弃本地未提交改动的路径，必须明确选择/显式 `--overwrite`，UI 二次确认。
- `FAST_FORWARDED`：`merge --ff-only origin/branch` → `restoreLargeFiles(true)`。
- `HISTORY_MATCH`：按 prompt “跳过并提示”：默认 `KEPT_LOCAL` + warning；`enterWorldAllowed=true`，自动流程不弹确认；用户可显式 `--merge`/`--overwrite`。
- `NEEDS_CONFIRM`：零改动；`enterWorldAllowed=false`；UI 选择后**重新调用** `startSync(decision)` 重 fetch 重算（避免确认期间远端变化造成 TOCTOU）。
- `AHEAD` 先逐提交补推（`rev-list --reverse origin/branch..HEAD` → `<sha>:refs/heads/branch`）；成功 `AHEAD_PUSHED`；失败 `AHEAD_PENDING`（本地最新，允许进入并警告）；任何 decision 都不 reset ahead。
- `enterWorldAllowed=true` 仅 `{NO_OP, FAST_FORWARDED, FORCE_MERGED, OVERWRITTEN_LOCAL, KEPT_LOCAL, AHEAD_PUSHED, AHEAD_PENDING}`；其余为 false；DIVERGED/ERROR 时 mod 可提供“仍要进入（不同步）”的显式风险选项，core 永不自动放行。

**退出推送（autoPush）顺序**：卫兵 →（若有遗留提交）逐提交补推，失败即停并返回 `pendingRemaining>0` → `ensureManagedExcludes` → `syncLargeFiles` → tree 比较 → 无变化成功返回 → `ensureIdentity` → `listUncommittedChanges` → `planBatches`（按字节/文件数贪心）→ 每批 `add -A --pathspec-from-file=- --pathspec-file-nul` → `diff --cached --quiet` → `commit` → `push --progress origin <branch>`；任一批 push 失败：停、保留已建 commit（含失败批的 commit）、返回 `success=false`、`pendingRemaining=rev-list 计数`、`errorCode=PUSH_FAILED/NON_FAST_FORWARD/AUTH_FAILED`；不 `--force`、不 reset、不丢工作区。下次 `autoPush`/`pushPending` 先补推。
**UNBORN/首次**：`initManagedSave()` 显式：写 `.gitignore`/exclude → 分片 → commit（可分批）→ 首次 `push HEAD:refs/heads/<branch>`，后续 `<sha>:refs/heads/<branch>`；失败保留本地 commit；`pushPending` 支持“远端分支尚不存在”（对 `rev-list --reverse HEAD` 逐提交推送）。已有 HEAD 的 `init` 只做排除/untrack 卫生，不自动 commit/push。

### 2.3 大文件分片与排除（含 voxy 冲突裁决）

- **voxy 安全优先（lead 裁决）**：`voxy/` 整目录默认排除，**连分片也不允许进入 `.sync-chunks`**。`syncLargeFiles` 只扫描“不命中受管排除规则（含 extra）”的 `>= chunkThresholdBytes` 常规文件，`voxy/` 目录剪枝不遍历；`restoreLargeFiles` 不处理命中排除规则的 manifest（历史遗留 voxy manifest 清理并 warning，不还原）；`computeWorktreeTree` 的临时 index 忽略它们；`findDirtyLargeFiles` 忽略。因此 prompt 4.5 的 64.62MB `voxy/.../000323.sst` 分片验收改用**同一内容复制到非排除路径**（如 `region/big-test.sst` / `E:\save-sync-large-test`）；另测 voxy 下大文件零上传/零 chunks/零 manifest。可提供 `SyncConfig` 测试专用非默认开关（默认 false，不暴露为 TOML），生产路径不启用。
- 分片：`>= 40 MiB` 自动分片；块 ≤ 20 MiB；`.sync-chunks/objects/<sha256>`、`.sync-chunks/manifests/<id>.json`（`version=1,id,original_path,size,sha256,chunk_size,chunks[]`）；原文件保留但 `/relpath` 进 `.git/info/exclude` 并 `git rm --cached`；`.sync-chunks` 自身必须可跟踪（内建 `!.sync-chunks/` 保护；extra 规则不得命中它）。
- 已有 HEAD 误跟踪处理：`ensureManagedExcludes()` 写 `.gitignore` 受管标记块（`# >>> SaveSync managed >>>` …）+ `.git/info/exclude` 标记块（保留用户内容、幂等）；用 `git ls-files -z -ci --exclude-standard` 找已跟踪且命中排除的文件 → `git rm --cached`（保留工作区）→ 进入下一次 autoPush 的 commit（从 HEAD 移除）；若只有删除被暂存也会提交。`computeWorktreeTree` 临时 index 在 `read-tree HEAD` 后也把这些已跟踪排除路径从临时 index 移除再 `add -A`，避免误判 dirty。
- `.git/info/exclude` 由 `startSync` 也确保写入（本地 git 元数据，不改工作区、不提交；避免首次受管时 voxy 被计入 worktreeTree 误判 dirty）；`.gitignore` 只在 `autoPush`/`init` 写并提交。
- 内建排除（固定，配置不可删）：`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`（可加 `.DS_Store`、`Thumbs.db`）。`extraExcludeRules`/`extraPatterns` 追加；命中 `.sync-chunks`/`.git` 的规则忽略并 warning。
- `syncLargeFiles` 其余：删除已消失/缩小 manifest 并解除 exclude；已有 manifest 且整文件 sha256 匹配且对象齐 → 只确保 exclude/untrack；否则重切；`pruneUnreferencedChunks` 清旧对象。`restoreLargeFiles(overwrite=false)` 只补缺失，已存在但不同 → 保留（`largeDirty`）；`overwrite=true` 才覆盖（CASE 3 干净快进 / 显式 OVERWRITE_LOCAL）。
- 分片不减少历史总量：旧分片/旧提交仍累积；长期需 GC/基线重置（已知限制）。

### 2.4 受管扫描与 allowlist（本轮新需求核心）

- **扫描根**：`<gameDir>/saves/*`；PCL2 若 `gameDir` 位于 `.../versions/<name>` 则 `versions/*/saves/*`；`scan.extraSaveRoots`。mod 的 `ScanRoots` 负责根枚举，core `SaveScanner` 负责判定。
- **只读铁律**：扫描不创建/修改/删除任何文件；不 `git init`、不 fetch、不写 config/index；无 `.git` 不运行 git；有 `.git` 也仅只读（当前实现：mod-dev 的 `SaveScanner` 只解析 `.git/config`（`GitConfigReader`），不执行 git 命令，更安全）。任何探测不确定 → `PROBE_ERROR`（不判 MANAGED）。
- **分类**（`SaveKind`）：`MANAGED` / `NO_GIT` / `REMOTE_NOT_ALLOWED` / `PUSH_BLOCKED_PUBLIC_REPO` / `PROBE_ERROR`。仅 `MANAGED` 展示可操作；其余只展示；即使误调用，`SyncService` 每次操作前在锁内重读实际 fetch URL + push URL（`git remote get-url --all origin` / `--push origin`）再过 `RemotePolicy.classify`，不符即 `REFUSED_*`。**必须同时校验 fetch 与 push URL**（防 `remote.origin.pushurl` 指到公开仓/非 allowlist 地址）。
- **URL 规范化**：scheme 统一 https、host 小写、去 userinfo/默认端口/尾 `/`/`.git`；`git@github.com:o/r.git`、`ssh://git@github.com:22/o/r.git`、`git://...`、`https://user@github.com/...` 与 `https://github.com/o/r` 等价（github.com 的 owner/repo 小写）；本地绝对路径/`file://` → `file:///e:/...`（盘符小写）；相对本地路径、含密码/控制字符 → `canonicalize` 返回 null（不安全，不可受管）。`SaveEntry.originUrl/pushUrl` 是**脱敏** URL（不输出密码/token）；日志/UI 不显示 userinfo 密码。
- **默认 allowlist 与公开仓闸（最终决定：用户 2026-12-29 决定 Structure-1 公开）**：
  - 默认 `managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]`（`RemotePolicy.DEFAULT_SAVE_REPO`，公开存档仓，用户知情决定）；默认 `pushBlockedRemotes = []`；默认 `allowPublicRemoteSync = false`；`KNOWN_PUBLIC_REPOS` 硬编码只含模组源码仓 `save-sync-mod` URL（**不在默认 allowlist，也不含 Structure-1**）。
  - origin = Structure-1（含 SSH/大小写变体）→ 默认 `MANAGED`（普通 allowlist 仓，**不得被 `allowPublicRemoteSync=false` 误拦**；公开是用户明确决定，README 记录 GitHub 可见性/体积/推送限制）。
  - origin = 模组源码仓 `save-sync-mod`（known-public）→ `PUSH_BLOCKED_PUBLIC_REPO`，**只展示、拒绝 pull/push/init**（即使不在 allowlist 也按此更严档展示；不会把存档写进模组源码仓）。
  - `allowPublicRemoteSync=true`（用户显式）+ `save-sync-mod` URL 加入 `managedRemotes`：known-public 按普通 allowlist 仓处理，可 pull/init/push（仍不能被 `pushBlockedRemotes` 命中）。该开关**不作用于 Structure-1**（它本来就不是 known-public）。
  - `pushBlockedRemotes` 是显式拒绝列表，任何 flag 下都优先拦截（fetch/push 命中即 `PUSH_BLOCKED_PUBLIC_REPO`）。
  - 判定顺序（`RemotePolicy.classify`）：空/不可规范化→`REMOTE_NOT_ALLOWED`；显式 deny 命中→`PUSH_BLOCKED_PUBLIC_REPO`；`!allowPublic` 且 known-public 命中→`PUSH_BLOCKED_PUBLIC_REPO`；fetch 或 push 不在 allowlist→`REMOTE_NOT_ALLOWED`；否则 `MANAGED`。
  - `SyncService` 另：`config.remote != null` 时规范化须等于实际 fetch URL，否则 `NOT_MANAGED`。
- **安全边界测试重点**：默认配置下模组源码仓目录 → 只展示/零同步；默认配置下 Structure-1 URL → `MANAGED`（公开仓但普通 allowlist；本地 bare 等价/测试仓验证，不向真实 Structure-1 做未授权破坏性测试）；显式 `allowPublicRemoteSync=true` + 本地 bare 模拟 `save-sync-mod` 仓 → 可同步（不对真实模组源码仓写入）；pushurl 指向 `save-sync-mod`/非 allowlist → 拒绝，指向 Structure-1 → 允许；非 allowlist origin → 不 fetch、不写 `.gitignore`/exclude、文件树不变；无 `.git` → 不创建任何东西；URL 带 token/密码 → 拒绝且不回显。

### 2.5 认证与 token 安全

- core：`SyncConfig.tokenSupplier`（`Supplier<String>`）只在构造联网 `https` git 子进程 env 时调用；env：`GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`GIT_ASKPASS=""`、`LC_ALL=C`、`GIT_CONFIG_COUNT=1`、`GIT_CONFIG_KEY_0=http.https://<host>/.extraHeader`（host 取实际 URL）、`GIT_CONFIG_VALUE_0=AUTHORIZATION: basic <base64(user:token)>`；**不进 argv、`.git/config`、日志、异常、DTO、UI**。空 token → `AUTH_MISSING`（不发网络请求）。`file://`/本地 bare 不注入、不需 token（便于测试）。
- mod：`TokenProvider` 解析顺序：专用环境变量 `SAVESYNC_GITHUB_TOKEN`（键名可配）→ 独立文件 `<gameDir>/config/savesync-token.txt`（UTF-8 trim、单行、大小上限；拒绝位于任何存档根内/符号链接指向存档内 → 视为未配置并 WARN）。不硬编码、不写 TOML、不显示在 Config GUI/聊天/日志；Config GUI 只显示来源/是否已配置。开发/验收用 `E:\save-sync-mod-secrets\github-token.txt` 由脚本静默注入 env（不 echo、不落日志、不写仓库/文档）。本任务（architect）未读取任何 token 值。
- 脱敏：`SecretRedactor`/`Log.sanitize` 覆盖 `AUTHORIZATION: basic …`、`Basic <b64>`、`GIT_CONFIG_VALUE_0=…`、`ghp_…`、`github_pat_…`、`token=…`、以及传入的 token 原文；git stderr 进 UI/日志前先脱敏+截断。实现验收：对含 token 的模拟 stderr/env 做脱敏单测 + 全日志 grep 无敏感串。

### 2.6 配置与用户交互

- TOML `config/savesync-common.toml`（`ModConfig.Type.COMMON`）：`[general]`（enabled/autoPull/autoPush/notifyInChat）、`[remotes]`（branch/managedRemotes/pushBlockedRemotes）、`[security]`（allowPublicRemoteSync=false）、`[scan]`、`[dirty]`（sameCommit=confirm、behind=confirm）、`[git]`（authUsername、tokenEnv、tokenFile、超时）、`[storage]`（阈值 MiB）、`[exclude]`（extraPatterns）、`[ui]`。完整键表/CONTRACT §8.1。**无 token 值键**。
- Mods 菜单 Config：`IConfigScreenFactory` → `ConfigurationScreen(container, parent)`（21.1.1/268 可用；EVENT-TIMING §4）。配置保存后读取 `.get()` 即时生效；`RemotePolicy`/`SyncService` 在配置重载时重建（进行中的操作仍持旧配置快照，完成后下次生效）。
- 自动策略：`dirty.sameCommit`/`dirty.behind` 默认 `confirm` → `NEEDS_CONFIRM` 弹确认界面；配置为 `force_merge`/`overwrite_local` 即用户明确授权自动执行（日志/聊天明确 warning）；`keep_local` 跳过拉取并进入。默认绝不自动丢弃。
- 命令：`/savesync status|scan|list|pull|push|retry|init`（`RegisterClientCommandsEvent` → 客户端命令，异步；对当前打开世界存档 mutating 被拒；其它存档按 core 卫兵/session.lock 校验）。标题界面用自建 `SaveSyncScreen`（可选/建议），世界内 `/savesync` 也可用；世界列表无需 ScreenEvent 刷新（EVENT-TIMING §5–6）。
- 世界打开前 UI：`SaveSyncLoadingScreen`（非阻塞）→ `NEEDS_CONFIRM` 时 `SaveSyncConfirmScreen`（默认按钮“取消/返回”；危险操作二次确认并明示“将丢弃本地未提交改动/将 stash 并合并”）；错误界面提供返回/重试；`DIVERGED` 可选择“仍要进入（不同步，不推荐）”。
- 用户首次配置流程（README）：① 用存档仓 `https://github.com/Mr-J-D-J/Structure-1.git`（**公开仓，用户知情决定**；Fine-grained token 仅该仓 Contents RW，对模组源码仓无效；README 记录可见性与 GitHub 限制；若换别的仓，把 URL 加入 `[remotes].managedRemotes` 并确保不在 `pushBlockedRemotes`）；② 在存档目录准备好 `.git`/origin 指向该仓（手动 `git clone` 或 `git init`+`git remote add origin`；本模组不自动建仓/不自动 init 无 `.git` 存档）；③ 放 token 到 env 或 `config/savesync-token.txt`；④ 启动 → 扫描显示 MANAGED → `/savesync init`（首次）→ 正常开世界。

### 2.7 线程/并发/取消

- core：全部阻塞同步；`SyncService` 每存档静态 `ReentrantLock`（`SaveLock`）`tryLock` → 拿不到 `BUSY`（不排队）；`status()` 只读无锁；`SaveScanner` 只读。`SyncService.close()`：closed=true、中断当前执行线程、`GitClient` 销毁子进程、后续调用 `SHUTDOWN`；幂等；`close()` 自身有界（≤2s）。
- mod：单线程 daemon worker（`SaveSyncRuntime`）串行执行所有 core 操作（简单、避免 UI 并发/跨存档争用）；UI/聊天/放行/切屏一律 `Minecraft.getInstance().execute(...)` 回主线程；`startSync` 等绝不在 render/server 线程调用。
- 打开流程放行：Mixin HEAD 只提交任务；`worker` 完成后回主线程；`startSync` 在 worker 上；`worldActive` 在放行前主线程设置，`ServerStoppedEvent` 复位；`BUSY` 时提示“上次同步进行中”并给“重试”，不放行。
- 关闭：shutdown hook `awaitIdleForExit(20s)`（可由配置调）；超时 `service.close()` 中断 git；本地已建 commit 保留、下次 `pushPending`；从世界退回标题不等待，后台跑；再开世界 `BUSY` 提示。
- 取消：`close()`/线程中断 → `GitClient` `destroyForcibly`（`waitFor ≤5s`）→ 结果 `CANCELLED`/`SHUTDOWN`；不得把未完成说成成功。

### 2.8 init 与误跟踪（MVP 定位）

- `initManagedSave()` 显式调用（core API P1；`/savesync init` 若时间不够可先报“暂未开放”，但 P0 的 startSync/autoPush/pushPending 必须完整）。
- 无 `.git`：**拒绝**（`NOT_A_REPOSITORY`），不自动 `git init`——这是扫描/自动流程绝不修改未纳入存档红线的一部分。
- 已有 `.git` + allowlist 且可写（默认排除 known-public 模组源码仓；Structure-1 可写）：UNBORN → 写 `.gitignore`/exclude → 分片 → 分批 commit → 首次 push；失败保留 commit + pendingRemaining。已有 HEAD → 只 `ensureManagedExcludes`（untrack 已跟踪排除路径 + 写受管 `.gitignore` 块）+ `syncLargeFiles`；不自动 commit/push；返回 `alreadyInitialized=true`，提示运行 push。
- 历史已跟踪 `voxy/`/`logs/`：`autoPush`/`init` 的 `ensureManagedExcludes` 会 untrack；下一次提交把删除写入；工作区文件保留；此后不再上传。

---

## 3. 安全/正确性不变量（实现与验收共同遵守）

1. 任何 mutating core 操作前：closed→锁→`.git` 存在→实际 fetch+push URL 受管/非禁写→`worldActive==false`→`session.lock` 可独占（`startSync` 立即、`autoPush`/`pushPending`/`init` 轮询 ≤`lockWaitMillis`）。失败零改动（唯一允许：探测创建 0 字节 `session.lock`）。
2. 世界未关闭绝不 pull/reset/clean/stash/commit/push；vanilla 保存并释放锁后才（`ServerStoppedEvent`）push。
3. 默认 `ASK` 在 CASE 2/4 零改动；`OVERWRITE_LOCAL` 是唯一允许丢弃本地未提交改动的路径且必须显式；`FORCE_MERGE` 冲突保留 stash；`AHEAD`/`DIVERGED`/`HISTORY_MATCH` 不被 `force` 自动重置。
4. push 失败不丢本地 commit/工作区；永不 `--force` push；`pushPending` 逐提交推。
5. 扫描只读、非 MANAGED 绝不修改；`voxy/` 永不上传/不分片；`.sync-chunks` 必须可跟踪。
6. token 不入 argv/`.git/config`/日志/异常/UI/仓库；`originUrl` 脱敏；不读不打印 `Config.java`/`OVERVIEW.md`/secrets 的 token 值。
7. 世界打开期间 UI 线程不阻塞；关闭/取消有界；每存档互斥；`BUSY` 不排队不并发。
8. 排除路径的新增/修改不影响 `dirty` 判定（`voxy`、`session.lock`、`logs`、大文件原件）。

---

## 4. 测试与验收矩阵（给 test-dev 独立验收；与 `TEST-PLAN.md` 对齐）

> 环境：JDK 21（`D:\JDK\jdk-21.0.11.10-hotspot`）、Gradle wrapper、git 2.x。**测试数据分工（用户 2026-12-29 澄清）**：实机测试实例改用 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`（不动正式实例）；E 盘 `E:\save-sync-save-copy\联机` 先作为**存档仓库（git 根）实验**（可写，但破坏性操作前先做小副本）；D 盘原始存档 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` **最后阶段才适配，且必须先备份/只读校验**。E 盘空间紧张（约 3 GB 级）：**不要复制 2.8 GB 完整存档**；用 `E:\save-sync-save-copy\联机`（实验仓）、`E:\save-sync-large-test` 子集（664 文件/317.9 MB）、或新建小副本/临时 bare 仓（`E:\save-sync-mod-test`，测完清理）。64.62MB 测试文件：`E:\save-sync-save-copy\联机\voxy\2aa037cca4bfa663215bfbe4cb97d4e4\storage\000323.sst`（SHA-256 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`）——**复制到测试仓非排除路径**用于分片验收；不要修改原副本。测试用 git 身份用仓库级 `-c user.name/email` 或 `ensureIdentity`；本地 bare remote 不依赖网络/token。真实 GitHub 仅做非破坏性 `ls-remote` 或 lead 明确授权的小型测试仓；token 由脚本从 secrets 注入 env，不输出。

### 4.1 扫描 / allowlist / 安全边界（S）

| ID | 场景 | 期望 | 验证 |
|---|---|---|---|
| S1 | 目录无 `.git` | `NO_GIT`；扫描前后目录树/文件哈希完全一致；未创建 `.git`；不运行 git | `SaveScanner.inspect` + 快照 diff |
| S2 | 有 `.git`，origin 为本地 bare 且已加入 allowlist | `MANAGED`，`managed=true`,`pushAllowed=true` | 单测 |
| S3 | 有 `.git`，origin 未加入 allowlist | `REMOTE_NOT_ALLOWED`；`startSync` 也不得 fetch/写任何文件 | 调用 core + 快照 + 远端 reflog 不变 |
| S4 | 有 `.git`，无 origin | `REMOTE_NOT_ALLOWED` | 单测 |
| S5 | 默认配置 + origin=`https://github.com/Mr-J-D-J/save-sync-mod.git`（`/git`、`git@github.com:`、`ssh://git@github.com:22/`、大小写、`user@` 变体） | 默认 allowlist **不含**它；分类 `PUSH_BLOCKED_PUBLIC_REPO`（known-public 安全闸）；`startSync/autoPush/pushPending/initManagedSave` 全部拒绝且零 commit/push | 默认 `RemotePolicy.defaults()` + core 调用 + 本地 inspect |
| S5b | 默认配置 + origin=`https://github.com/Mr-J-D-J/Structure-1.git`（HTTPS/SSH/大小写变体；本地 bare 等价或测试仓小副本） | 默认 allowlist 含它且**不在 known-public** → `MANAGED`；`allowPublicRemoteSync=false` 不拦它；可受管同步（破坏性测试只用本地 bare 等价/小副本） | `RemotePolicy.defaults()` + 本地 bare |
| S6 | 默认配置 + `pushBlockedRemotes=[]`、显式 `allowPublicRemoteSync=true` + `save-sync-mod` URL 加入 allowlist | `MANAGED`（用本地 bare 模拟，不对真实模组源码仓写）；若再列入 `pushBlockedRemotes` → 仍 `PUSH_BLOCKED_PUBLIC_REPO`；若未加入 allowlist（即使 allowPublic=true）→ `REMOTE_NOT_ALLOWED`；`allowPublic=false` 时即使加入 allowlist 也 `PUSH_BLOCKED_PUBLIC_REPO` | 单测/本地 bare + `file://` 用 URL 等价规则仅测策略；不实际 push 真实 `save-sync-mod` |
| S7 | fetch URL 合法但 `remote.origin.pushurl` 指向 `save-sync-mod`/非 allowlist | `PUSH_BLOCKED_PUBLIC_REPO` / `REMOTE_NOT_ALLOWED`；push 拒绝；pushurl 指向 Structure-1 则允许 | 本地 bare + `git remote set-url --push` |
| S8 | URL 规范化矩阵（§CONTRACT 2.3 全表） | 等价 key 一致；相对路径/含密码/控制字符→null；`file:///E:/x` 与 `E:\x` 一致 | `RemotePolicy.canonicalize/sameRemote` 参数化测试 |
| S9 | `.git` 为文件（worktree/submodule 指向 gitdir）、`gitdir:`、多 `url=`、includeIf/损坏 config | 正确解析或 `PROBE_ERROR`；绝不误判 MANAGED | `SaveScanner` 单测 |
| S10 | 中文目录名 `联机`、PCL 多版本根、重复根/不存在根 | 路径正确；去重；排序稳定；扫描只读 | `scanRoots` 单测 |
| S11 | 修改 `managedRemotes` 后重建 policy/扫描 | 新结果生效；之前 MANAGED 移除后拒绝同步 | 单测/命令验证 |
| S12 | `origin` URL 含 token/密码 | 不判 MANAGED；`originUrl` 脱敏；日志/异常无凭据 | 单测 + 日志 grep |

### 4.2 状态机（C，按 **prompt 4.2** 编号）

| ID | 初始 | options | 期望 |
|---|---|---|---|
| C1 | prompt CASE 1：`local==remote`，worktree 干净 | DEFAULT | `UP_TO_DATE_CLEAN` / `NO_OP`；零改动；`enterWorldAllowed=true` |
| C2 | prompt CASE 2：`local==remote`，有未提交修改/未跟踪（含大文件 largeDirty） | DEFAULT / ASK | `UP_TO_DATE_DIRTY` / `NEEDS_CONFIRM`；**文件树零改动**；`enterWorldAllowed=false` |
| C2b | 同 C2 | `force=true` 或 `OVERWRITE_LOCAL` | `OVERWRITTEN_LOCAL`；本地 marker 被丢弃；工作区=远端树；`restoreLargeFiles(true)` 生效 |
| C2c | 同 C2 | `KEEP_LOCAL` | `KEPT_LOCAL`；marker 保留；零改动；允许进入 |
| C3 | prompt CASE 3：本地落后远端，干净（含本地缺大文件） | DEFAULT | `BEHIND_CLEAN` / `FAST_FORWARDED`；HEAD=远端；缺失大文件还原（SHA 一致）；多余旧 manifest 清理；允许进入 |
| C4 | prompt CASE 4：落后 + 本地脏（未提交修改/未跟踪/新提交前 marker，且不匹配历史） | DEFAULT / ASK | `BEHIND_DIRTY` / `NEEDS_CONFIRM`；零改动 |
| C4b | 同 C4 | `FORCE_MERGE` 或 `force=true` | `FORCE_MERGED`；HEAD=远端；本地 marker 保留（stash pop 成功）；`stashCreated=true`；`restoreLargeFiles(false)` 不覆盖本地修改的大文件（largeDirty 保留/warning） |
| C4c | 同 C4，构造 pop 冲突（远端改同一文本行且本地也改） | `FORCE_MERGE` | `ERROR` / `STASH_CONFLICT`；**`git stash list` 仍含该 stash**；未 drop；`enterWorldAllowed=false` |
| C4d | 同 C4 | `OVERWRITE_LOCAL` | `OVERWRITTEN_LOCAL`；本地改动丢弃；HEAD=远端；工作区/大文件=远端 |
| C4e | 同 C4 | `KEEP_LOCAL` | `KEPT_LOCAL`；零改动；warning |
| C5 | `behind && dirty && matchesHistory`（工作区=某旧提交 tree，无 largeDirty） | DEFAULT | `HISTORY_MATCH` / `KEPT_LOCAL` + warning；零改动；允许进入；`force=true` 仍不强制（KEPT_LOCAL） |
| C5b | 同 C5 | `OVERWRITE_LOCAL` / `FORCE_MERGE` | 显式允许：分别 OVERWRITTEN_LOCAL / FORCE_MERGED |
| C6 | `ahead`（本地有未推 commit，工作区干净） | 任意 | 先补推：成功 `AHEAD` / `AHEAD_PUSHED`（remote=local，`pendingCommits=0`）；不 reset；失败（断网/远端移动/只读）→ `AHEAD_PENDING` + errorCode；本地提交/工作区不变 |
| C6b | `ahead` 且 dirty | 任意 | 同样补推；不重置本地提交；允许进入（AHEAD_PENDING 带 warning）；后续 autoPush 快进推送 |
| C7 | `diverged`（本地和远端各有对方没有的 commit） | DEFAULT / force / OVERWRITE_LOCAL / FORCE_MERGE | 全部 `DIVERGED_REFUSED`；零改动；`enterWorldAllowed=false`；**不得 reset/rebase/force push** |
| C8 | `UP_TO_DATE_DIRTY` + `FORCE_MERGE` | — | `KEPT_LOCAL`（无远端差异可合并；不破坏） |
| C9 | 卫兵：`worldActive=true` 或 `session.lock` 被另一进程/线程锁住 | 任意 | `BLOCKED_WORLD_OPEN`（`WORLD_OPEN` / `SESSION_LOCK_HELD`）；零改动 |
| C10 | 同存档并发 `startSync` | 第 2 个 | `BUSY`；不并发写 |
| C11 | 未受管 origin / 公开仓默认 | 任意 | `REFUSED_NOT_MANAGED` / `REFUSED_PUSH_BLOCKED`；零改动 |
| C12 | fetch 失败（远端不可达/认证错/超时） | 任意 | `ERROR` + `FETCH_FAILED`/`AUTH_FAILED`/`AUTH_MISSING`/`GIT_TIMEOUT`；零改动；无 commit |
| C13 | 关闭后调用 | — | `CANCELLED`/`SHUTDOWN`；不挂起；子进程被杀 |

### 4.3 退出推送 / 补推 / 首次 init（P / I）

| ID | 场景 | 期望 |
|---|---|---|
| P1 | 干净仓库退出，工作区无变化 | `autoPush`：`success=true,noChanges=true,commitsCreated=0,pendingRemaining=0`；无 commit/push |
| P2 | 修改/新增/删除/中文路径/空格路径 | 正常 commit+push；远端 HEAD 更新；工作区干净（status 无变化） |
| P3 | 超过 `pushBatchBytes`/`pushBatchMaxFiles`（如 64 MiB 或 3 文件/批） | 多批：每批独立 commit + push，批次字节/文件数 ≤ 上限（单文件超限独占并 warning）；远端线性 fast-forward；`commitsCreated=batches`；`pendingRemaining=0` |
| P4 | 某批 push 失败（如本地 bare 设为拒绝/断网/remote 设为只读） | 停止；已建 commit 保留；`success=false,pendingRemaining>0,errorCode=PUSH_FAILED/NON_FAST_FORWARD`；未提交变化仍在工作区；**无 reset**；恢复后 `pushPending`/`autoPush` 先逐提交补推，最终 `pendingRemaining=0`，无重复/丢提交 |
| P5 | remote 有新提交（他人先 push）时 autoPush | push 被拒 `NON_FAST_FORWARD`；本地 commit 保留；不 force；下次 startSync 判 `DIVERGED` 并拒绝自动处理（人工） |
| P6 | 已有遗留 commit + 新工作区变化 | 先逐提交补推遗留，再分片/分批；`pendingPushed>0`；最终全推 |
| P7 | `pushPending` 无远端分支（UNBORN init 中断） | 能逐提交创建远端分支并补推全部；不丢提交 |
| I1 | UNBORN `.git` + allowlist（本地 bare） + 初始存档 | `initManagedSave`：成功；`.gitignore`/exclude 受管块存在；首批 commit+push；`alreadyInitialized=false`；voxy 不在树；大文件按分片（不在 voxy）；`pendingRemaining=0` |
| I2 | 已有 HEAD 的受管仓，历史误跟踪 `voxy/`、`logs/`、`session.lock`、`*.log` | `init`/`autoPush`：这些路径 `git rm --cached`（工作区文件仍在）；新 commit 不含；之后 `worktreeTree==HEAD^{tree}` 且不用再 untrack；`.sync-chunks` 仍跟踪 |
| I3 | 无 `.git` 存档 | `initManagedSave` → `NOT_A_REPOSITORY`；不创建 `.git` |
| I4 | 公开仓（默认 allowPublic=false） | `initManagedSave` → `PUSH_BLOCKED_PUBLIC_REPO`；零 commit/push |
| I5 | `init` push 失败 | `success=false`、`errorCode=PUSH_FAILED/NON_FAST_FORWARD`、`commitsCreated>0`、`pendingRemaining>0`；本地 commit 保留；后续 `pushPending` 成功 |
| I6 | `init` 时 `session.lock` 被占/世界打开 | `SESSION_LOCK_HELD`/`WORLD_OPEN`；零改动 |

### 4.4 大文件分片 / 排除（L / E）

| ID | 场景 | 期望 |
|---|---|---|
| L1 | 非排除路径 `region/big-test.sst`（67,762,129 B（64.62 MiB），SHA 同 000323.sst；原 64,762,129 为笔误，已按实际文件更正） | `syncLargeFiles` 切 4 片（20+20+20+4.62 MiB）；manifest `version=1,id=sha256(relpath)[:16],original_path,size=67762129,sha256=5d1a7f…,chunk_size=20971520,chunks[4]`；原文件保留但被 exclude/`rm --cached`；HEAD 最大 blob ≤20MiB；原路径不在 HEAD |
| L2 | 删除上述本地原文件（保留 manifest/objects）→ `startSync` | `restoreLargeFiles(false)` 还原；整文件 SHA-256 一致；`worktreeTree` 不含它；状态不因它 dirty |
| L3 | 修改本地大文件（内容不同，未重新分片） | `findDirtyLargeFiles` 报该路径；`dirty=true`；CASE 2/4 判定含 largeDirty；`restoreLargeFiles(false)` 不覆盖；`overwrite=true` 才覆盖为远端 manifest 版本 |
| L4 | 大文件删除/缩小到阈值下 | manifest 删除、exclude 移除、旧 chunks prune；文件按普通文件跟踪 |
| L5 | **`voxy/2aa0.../storage/000323.sst`（64.62MB）在 voxy 目录** | `syncLargeFiles`/`autoPush`/`init`：`voxy/` 零分片对象、零 manifest、零 git 跟踪、零上传；工作区原文件仍在；`.sync-chunks/objects` 不存在其 chunk（不计入）；历史 voxy manifest 被清并 warning |
| L6 | 排除规则全量：新仓放 `voxy/`、`session.lock`、`logs/x.log`、`crash-reports/c.txt`、`a.tmp`、`b.log`、`c.bak`、`level.dat_old` + 核心文件（`level.dat`、`region/`、`DIM-1/`、`DIM1/`、`dimensions/`、`entities/`、`poi/`、`data/`、`playerdata/`、`stats/`、`advancements/`、`datapacks/`、`serverconfig/`） | 排除项不进 `.gitignore` 跟踪/commit/.sync-chunks；核心文件全部进树；`.sync-chunks/` 自身被跟踪；`.gitignore` 受管标记块 + 用户已有内容保留；`.git/info/exclude` 受管块 + 用户行保留 |
| L7 | 历史已跟踪排除路径（`git add -f` 强塞 voxy/logs 进 HEAD） | `computeWorktreeTree` 不因它们 dirty；`autoPush` untrack 后新 commit 不含；工作区保留；后续干净 |
| L8 | `extraExcludeRules` 追加 `*.mca` 或 `.sync-chunks`（恶意/误配） | 追加规则生效（若合法）；命中 `.sync-chunks`/`.git` 的规则被忽略并 warning；`.sync-chunks` 仍可跟踪；`voxy/` 不可通过配置解除排除 |
| L9 | Voxy 大文件与分片互斥：把 voxy 下 64.62MB 文件同时存在 + 非排除路径 64.62MB 文件 | 仅非排除路径分片；voxy 文件零 chunks；restore 永不写 voxy 路径 |

### 4.5 认证 / 脱敏 / 非交互（A）

| ID | 场景 | 期望 |
|---|---|---|
| A1 | 本地 bare remote（`file://`/路径）全流程 | 不要求 token；不注入 auth env；fetch/push 正常（CI 无网可跑） |
| A2 | HTTPS 真实 GitHub（小测试仓/仅 `ls-remote`，token 由 env 注入） | 非交互成功；无 GCM/浏览器弹窗；`GIT_TERMINAL_PROMPT=0` 生效；失败时 stderr 脱敏 |
| A3 | 未配置 token 的 https fetch/push | 立即 `AUTH_MISSING`（不发起网络请求）；不挂起 |
| A4 | 错误 token | `AUTH_FAILED`（脱敏、非无限重试）；零 commit 丢失（本地已有 commit 仍保留） |
| A5 | 含 token 的 stderr/stdout 模拟（`AUTHORIZATION: basic …`、`ghp_`、`github_pat_`、`GIT_CONFIG_VALUE_0=`、token 原文） | 日志/`SyncResult.message`/`SyncException`/UI 均不出现；输出 `<redacted>`/等价 |
| A6 | 检查 `.git/config`、`git log -p`（commands?）、`/proc`/argv | 无 token、无 `AUTHORIZATION`；`git config --get-regexp extraheader` 无；env 仅子进程；remote URL 无 token |
| A7 | token 文件位于存档目录内 / 缺文件 / 多行/空白/空文件 | 拒绝并视为未配置/WARN；不读取为 token；不打印内容 |
| A8 | 全量测试日志/构建产物/仓库 grep token 前缀与已知测试 token 片段 | 零命中（除测试 fixture 的假 token 字符串，且假 token 不写日志） |

### 4.6 并发 / 生命周期 / 界面（T / U，部分需实机）

| ID | 场景 | 期望 |
|---|---|---|
| T1 | 两线程同时 `startSync` 同存档 | 一成功/一 `BUSY`；无交错写 |
| T2 | `startSync` 进行中 `close()` | git 子进程被杀；≤2s 返回/取消；无残留锁/临时 index；不挂起调用线程 |
| T3 | `startSync` 时持有 `session.lock`（独立进程/Java tryLock 模拟） | `BLOCKED_WORLD_OPEN/SESSION_LOCK_HELD`；零文件改动（除探测文件）；释放后重试成功 |
| T4 | `autoPush` 被外部锁占用后 10s 内释放 | 期间轮询；释放后成功；全程不 push 世界文件半成品 |
| T5 | 重复 `setWorldActive(true)` 后调用所有 mutating | 全部 `BLOCKED_WORLD_OPEN`；`status()` 可调用 |
| T6 | 模拟 worker 长任务 + shutdown hook（单元/集成，或实机关窗口） | 等待 ≤ 配置秒数；完成则远端有提交；超时则本地 commit 保留、下次补推；进程不退不出/不永久卡 |
| T7 | UI 线程调用 `status()`/`SaveScanner`（大存档） | 建议后台；不冻结渲染（实机观察）；`startSync` 绝不在主线程 |
| T8 | 多存档各自 `SyncService` 并发（不同存档） | 互不阻塞（除 worker 串行）；锁 key 不误撞（中文/相对路径） |
| U1 | 默认配置 Mods 菜单 | SaveSync → Config 打开；显示 TOML 各节；修改 `managedRemotes` 保存后生效；不显示 token |
| U2 | `/savesync status`（世界内） | 显示受管状态/当前存档/最近结果；不联网不卡 |
| U3 | `/savesync scan|list` | 列出所有根存档与分类（中文名/路径缩写）；只读 |
| U4 | `/savesync pull <当前存档>`（世界内） | 拒绝并提示“请先退出世界”；文件未变 |
| U5 | `/savesync push|retry <当前存档>`（世界内） | 拒绝（世界打开）；其它存档允许 |
| U6 | `/savesync pull <其它受管存档> --overwrite` | 非当前存档允许；显式丢弃本地改动按 core；用户看到风险提示 |
| U7 | 打开受管世界：正常（已最新/落后干净） | 显示加载同步界面 → 自动放行；进世界前 HEAD 已更新；无 `session.lock` 冲突 |
| U8 | 打开受管世界：CASE 2/4 脏 | 弹确认界面；取消→回存档列表且零改动；选择覆盖/合并→按结果执行/失败提示；不静默丢弃 |
| U9 | 打开非受管/无 .git/公开仓默认存档 | 不弹 SaveSync 界面、不执行 git、不改文件（正常进入 vanilla） |
| U10 | 打开受管但 `autoPull=false` | 不拦截、不同步；可手动 pull；提示自动拉取关闭 |
| U11 | 退出世界 | 自动 push 在后台；聊天/日志提示结果；若 push 慢，回标题后可操作，不冻结 |
| U12 | 关闭窗口退出游戏 | shutdown hook 等 push（若有）；日志显示完成/超时；再启动补推 |
| U13 | 正常世界内玩、无改动退出 | 无空 commit、无 push（`noChanges`） |
| R1 | `gradlew build` | 产 `build/libs/savesync-*.jar`；jar 内 `META-INF/neoforge.mods.toml` 含 `[[mixins]]`、`savesync.mixins.json` 在根；`@Mod` 与依赖正确 |
| R2 | `gradlew runClient` 启动 | 模组加载无 Mixin/配置错误；标题界面正常；日志有 SaveSync 初始化 |
| R3 | 实机 E2E（小测试存档，非完整 2.87GB）：A 改→退→B 打开 | 实测覆盖：同步成功、确认流程、冲突保留、push 失败补推（可用本地 bare 或可控断网） |
| R4 | D 盘原始存档、测试实例 `...\1.21.1-NeoForge_21.1.268-test`、`E:\save-sync-save-copy\联机` | 正式实例与 D 原始存档在最后适配前不被修改（mtime/hash 抽查）；实机用 `-test` 实例；E 副本作为存档仓库实验前先做小副本/备份；破坏性测试只在 `E:\save-sync-mod-test` 或新目录 |
| R5 | 无 token 泄露扫描 | 仓库/日志/文档无真实 token、无 `github_pat_`/`ghp_` 真实值；不读 `Config.java`/`OVERVIEW.md`/secrets |

### 4.7 验收分层建议

1. **core 单元/集成（无 MC）**：S2–S12、C1–C13、P1–P7、I1–I6、L1–L9、A1/A3/A5–A8、T1–T4/T5、E 全部。由 core-dev 自测（`gradlew test`）+ test-dev 独立 harness 复测。
2. **mod 纯逻辑单测**：`RemotePolicy`/`SaveScanner`（S1–S11）、`TokenProvider`（A7）、`ScanRoots`（PCL 推断）、`SaveSyncRuntime` 状态转换/线程（T1/T2/T5/T6 用假 worker）、命令参数解析、配置映射。
3. **实机 E2E（R2/R3/U7–U12/T6/T7）**：`gradlew runClient` 或 PCL 的 21.1.268 实例 + 受管测试存档（建议小型仓库 + 本地 bare remote 不好用于 MC 内网络？可用 `file://` 本地 bare 作为 allowlist 目标，测试完整 autoPull/autoPush 而无需真实 GitHub）。由 lead 安排 e2e 队员执行，并记录日志。

---

## 5. 风险与已知限制

| 风险/限制 | 影响 | 缓解/说明 |
|---|---|---|
| Mixin 拦截客户端 `WorldOpenFlows.openWorld` 依赖 vanilla 方法名/描述符 | MC 升级会失效 | 锁 1.21.1/NeoForge 21.1.268；首次 runClient 验证；Mixin 失败时安全降级（不 pull，不拦截） |
| 首次 21.1.268 实机尚未执行（本机只验证 21.1.265 反编译 + 21.1.268 NeoForge 类） | 事件/注入可能有差异 | E2E 必须跑；记录日志；必要时 diff 21.1.268 MC 反编译 |
| 退出瞬间 `session.lock` 释放时序/Windows 句柄延迟 | push 过早被拒 | `ServerStoppedEvent` 在 `storageSource.close()` 之后 + core 轮询 `lockWaitMillis=10s` + shutdown hook 等待；失败则重试/下次补推 |
| 关闭窗口/崩溃时 autoPush 被中断 | 提交可能未推送 | 已建 commit 保留；下次 `pushPending` 补推；shutdown hook 20s 有界等待；崩溃不保证 |
| 大存档 tree hash/分片耗时长 | 打开前等待较长、退出后 push 长 | 后台线程 + 加载界面提示；`.git/info/exclude` 避免扫 voxy；缓存 mtime 优化列后续；超时可配置 |
| 二进制 `.mca` 冲突不可自动合并 | CASE 4 冲突/ DIVERGED | 默认不自动；stash pop 冲突保留 stash 并阻止进入；DIVERGED 人工处理；文档说明群聊约定单写者 |
| GitHub 仓库增长/历史膨胀（2.87GB 存档，上限/限速） | 长期不可持续 | voxy 排除（省 ~848MB）；分批 push 避免 2GiB 单次；文档提示定期基线重置/GC；非 MVP |
| 把存档推入模组源码仓 `save-sync-mod` / 误开 `allowPublicRemoteSync` | 污染公开源码仓 | 默认 false；默认 allowlist 只含 Structure-1、不含 `save-sync-mod`；known-public 默认只展示拒绝；`pushBlockedRemotes` 可显式拒绝；README/Config 文案警示 |
| Structure-1 为公开仓库（用户知情决定）→ 存档内容对公众可见；GitHub 公开仓 2GB 单 push/100MB 单文件/仓库体积限制同样适用（公开≠无限） | 隐私/体积风险由用户接受 | README 明确记录可见性、token 仅对该仓有效、公开仓限制；voxy 排除 + 分批 push + 控制历史增长；不把它描述为“私有/安全保密” |
| `RemotePolicy` 只解析 `.git/config` 未执行 git | includeIf/相对 gitdir 等复杂配置可能漏判 | 不确定→PROBE_ERROR（宁可不受管）；操作前 core 仍用真实 `git remote get-url` 再校验（canonical 必须 allowlist 且非禁写） |
| Core 对“已跟踪排除文件”的 untrack 与临时 index 细节 | 误判 dirty/上传 voxy | 契约 §5.2；L7/ I2 测试；`startSync` 写 `.git/info/exclude`；`computeWorktreeTree` 临时 index 移除已跟踪排除路径 |
| `init` 分批/远端无分支边界 | 首次 push 复杂 | 契约 §5.3；I1/I5/P7 测试；时间紧可 `/savesync init` 暂缓，但 core 保留 |
| 服务器/多人/Realms 不支持 | 仅单机 | `@Mod(dist=CLIENT)`；文档说明 |
| 真实 GitHub token 测试受限 | 只测本地 bare 无网络全流程 | 非交互认证另做 `ls-remote`/Structure-1 或 lead 授权的小型测试仓（token 仅对 Structure-1 有效、对模组源码仓失效）；本地 bare 覆盖全部同步逻辑 |

---

## 6. 里程碑与分工（与团队任务对齐）

| 任务 | 负责人 | 交付 |
|---|---|---|
| T1 工程/构建 | builder | Gradle 工程、mods.toml/主类、`gradlew build`；之后为 mod-dev 提供 Mixin 注册接口 |
| T2 契约/架构/时机 | architect | `CONTRACT.md`、`ARCHITECTURE.md`、`EVENT-TIMING.md`（本文件） |
| T3 core | core-dev | `dev.savesync.core` Git/分片/分批/状态机/`SyncService`；`CORE-NOTES.md`；单测 |
| T4 mod | mod-dev | 扫描/匹配器（core 包内）、配置/命令/UI/Mixin/生命周期/TokenProvider；`MOD-NOTES.md` |
| T5 验收 | test-dev | 独立 harness、`TEST-PLAN.md`、`TEST-REPORT.md`、test-logs；缺陷反馈与复测 |

集成检查点（lead）：① 契约/团队对齐；② `gradlew build` 通过；③ 本地 bare E2E：扫描→打开前 ff/确认→修改→退出 autoPush→另一“设备”克隆/打开得到更新；④ 实机 runClient 的 Mixin/ServerStopped/shutdown hook；⑤ 安全矩阵（known-public 模组源码仓默认拒绝、Structure-1 公开存档仓默认放行、allowPublic=true 显式放行 `save-sync-mod`、非 allowlist 零修改、token 脱敏）；⑥ 文档/README/测试日志。

---

## 7. 2026-12-30 追加架构：门禁计时/取消、独立 helper、冲突保护与推送 journal（T10–T14）

> 权威语义见 `CONTRACT.md §11`；实现细节见 `MOD-NOTES.md`、`HELPER-NOTES.md`；验证状态见 `TEST-REPORT.md`、`E2E-REPORT.md`、`docs/logs/build-release.log`。本节只给组件、状态机与边界，**不预先声称未实测项通过**。

### 7.1 组件与代码地图

| 层 | 新增/变更 | 职责 |
| --- | --- | --- |
| 配置 | `SaveSyncConfig`、`SyncSettings`、`lang/{zh_cn,en_us}.json` | 新键：`[scan].includePclVersionSaves=false`、`[git].startupTimeoutSeconds=20`（5–300）、`[helper].enabled=true`、`[helper].pollSeconds=15`（5–120）、T14 `[helper].timeoutSeconds=3600`（60–86400）；显式 `.translation(...)` 修复配置界面分组/选项 key（zh/en 各 97 键（见 MOD-NOTES §8.4））；共 30 键 |
| 门禁纯逻辑 | `mod/GateTiming`、`mod/OpenPolicy`（`isConnectionFailure`）、`mod/OpenPolicyTest`、`mod/GateTimingTest` | 截止时间/剩余秒/进度比例/阶段（<1/3、<0.72、其余）/倒计时文案/进度说明；`FETCH_FAILED`/`GIT_TIMEOUT` 归为「无法连接 GitHub」 |
| 门禁 UI/协调 | `client/SyncGateScreen`、`client/OpenGateCoordinator` | PROGRESS 倒计时/进度条/阶段/「取消」；取消确认窗（暂停计时/继续等待）；超时（自动中止→ERROR「无法连接 GitHub」）；重试新 generation/deadline；CONFIRM/ERROR 不计时；在线放行成功后启动 helper；先查冲突/ journal |
| 取消 API | `core/SyncService.cancelRunning()`、`GitClient`（CancelToken 复用） | 取消当前 `startSync`/`autoPush`/`pushPending`/`initManagedSave` 的 Git 子进程/等待；不关闭 service；一次只影响当前调用 |
| helper 进程 | `helper/PushHelperMain`、`HelperOptions`、`HelperLog`、`TokenSource`、`ParentWatch`、`TrayNotifier` | 独立 JVM（纯 JDK+core）：等待父进程退出 → `autoPush` → 托盘通知；`--help`/退出码 0/1/2/3；token 仅 env/文件；托盘失败只写日志 |
| helper IPC/状态 | `helper/HelperIpc`、`helper/HelperState`、`mod/HelperConflict`、`mod/HelperLauncher` | 本机文件 `<key>.state/control/ack.json`（`<gameDir>/config/savesync/helpers`）；心跳 2 s；control 轮询 300 ms；ack 等待 4 s；PID 存活 + 启动时刻防复用；自有/外部 helper 判定；启动参数与 state-dir |
| 冲突 UI | `client/HelperConflictScreen`、`OpenGateCoordinator.onConflictWait/onConflictLeave` | CONFLICT / REQUESTING / CANCELLED / COMPLETED / FAILED 五阶段；等待或取消后台推送；不 startSync/openWorld；不自动打开世界 |
| 运行时 | `SaveSyncRuntime`、`SaveSyncClient`、`SaveSyncScreen`、`SaveSyncCommands`、`OpenGateCoordinator` | `startHelperForWorld`（条件/去重/失败 WARN）；`isHelperStarted`（实际存活）；`onWorldStopped`：helper 存活→跳过进程内推送，否则兜底；`blockingHelperState`/`readHelperState`/`requestHelperCancel`/`readHelperAck`；启动补推跳过外部活跃 helper；手动 pull/push/retry/init 拒绝并提示；`SaveSyncScreen` 的 `· 后台同步中（阶段）` 与按钮禁用 |
| T14（设计基线） | `PushJournal`、`HelperTimeouts`、`PushBatcher`/`SyncService` 进度钩子、helper `--timeout-seconds/--journal-file/--resume`、mod journal 界面 | `<save>/.git/savesync/push-journal.json` 记录每批 commit/状态/字节；helper 总超时自动取消落盘自关；门禁按 journal 显示「上次取消尚未完成」/「分片推送未完成」；续推/取消/续取消；`resumePushSeconds`/`cancelSeconds` 估算 |

### 7.2 门禁时序（T10）

```
WorldOpenFlows.openWorld(name, onFail)  [HEAD, 客户端主线程]
  └─ OpenGateCoordinator.tryIntercept
       ├─ 非受管 / 未扫到 / 重入 BYPASS → 放行原版
       ├─ [T13/T14] journal CANCEL_PENDING → 「上次取消尚未完成」界面（不 startSync/openWorld）
       ├─ [T13/T14] 外部活跃 helper（或 resume helper 写阶段）→ HelperConflictScreen（不 startSync/openWorld）
       ├─ [T14] 未完成 journal（无活跃 helper）→ 「分片推送未完成」界面
       ├─ 无冲突且 autoPull=false/enabled=false → 放行原版（不 startSync，不启 helper）
       └─ 受管 && enabled && autoPull → 取消原版调用，显示 SyncGateScreen(PROGRESS)
            ├─ 读 startupTimeoutSeconds(默认20, 5–300) → deadline = now + budget；generation++
            ├─ 后台 pullBlocking()；UI tick 每帧更新伪进度/阶段/剩余 N 秒
            ├─ 结果回主线程（仅 generation 匹配且未 cancelled）：
            │    PROCEED → enterWorld(worldActive=true) → 原版 openWorld() → 返回成功后 startHelperForWorld()
            │    NEEDS_CONFIRM → 清 deadline → 确认界面（不计时）；用户选定 → 新 startPull（新 deadline/generation）
            │    BLOCKED → 清 deadline → ERROR（不计时；FETCH_FAILED/GIT_TIMEOUT → 「无法连接 GitHub」，可离线跳过）
            ├─ 点取消（PROGRESS）→ 暂停计时 + 确认框：
            │    中止 → cancelled=true; generation++; deadline=0; cancelRunning(); 回列表（不 openWorld）
            │    继续等待 → deadline = now + 剩余
            └─ deadline 到（仅 PROGRESS）→ generation++; deadline=0; cancelRunning();
                  ERROR「无法连接 GitHub」（重试/返回；无「仍要进入」）；不置 cancelled，可重试
```

不变量：只有 `proceed()` 会 `enterWorld`/`openWorld`；取消/超时/迟到结果都不会进入世界；`worldActive` 只在 `enterWorld` 设置并有 `abortEnterWorld`/`onFail` 复位；`openWorld` 抛异常时复位并显示「打开世界失败」；`helper` 只在**在线** `proceed` 且 `openWorld` 返回正常后启动（离线跳过不启动）。CASE 2/4 确认、ERROR 均不计时。

### 7.3 helper 生命周期与「谁在推送」（T10/T13，lead 最终裁决）

```
进入受管世界（在线放行，openWorld 返回） 
  └─ enabled && autoPush && helper.enabled && 未关闭 → HelperLauncher.launch(...)
       去重：isHelperStarted(实际存活) 为真则跳过；已死/已取消 → 允许重新启动
       失败 → logWarn；不影响进入世界；保留进程内兜底
  └─ helper: 写 state WAITING_FOR_GAME_EXIT（心跳 2s）→ 轮询 parent（启动即检，之后每 pollSeconds=15s）
       （cancel watcher 300ms 轮询 control：WAITING 取消→CANCELLED 终态+ack，不 autoPush）
  └─ 退出世界（回标题，ServerStoppedEvent）：
       helper 实际存活 → 只复位 worldActive/会话，跳过进程内 autoPush（日志「已交给独立 helper…」）
       helper 未启动 / 已死 / 已取消终态 → 进程内 autoPush 兜底（原流程）
       offline 跳过 → 不推；enabled=false/autoPush=false → 不推
  └─ 游戏进程退出（正常/强杀/崩溃）→ helper 检测到父进程退出
       → GAME_EXITED → SYNC_BEGIN → autoPush()（分批 commit+push；T14 写 journal）→ SYNC_DONE
       → DONE（成功）/ NO_CHANGES（无变化）/ CANCELLED（取消确认）/ FAILED（失败）
       → 托盘通知（可用时）→ dwell 6s（仅托盘可用时）→ 退出
```

- **shutdown hook**：仅兜底场景可能有进程内 autoPush 任务；最多等 20 s + 1.5 s；helper 存活时通常无任务。
- **并发**：无跨进程锁；正常流程只有一个写者（helper）；手工多 helper 或异常重叠可能重复通知/后到者失败（本地提交保留），不丢数据不强推。
- **`autoPull=false`**：不经过门禁 → 不启 helper → 退回标题进程内 autoPush 兜底；强杀/崩溃无补推；冲突检查仍先做。

### 7.4 helper 状态/取消 IPC 与冲突（T13）

```
<gameDir>/config/savesync/helpers/<key>.{state,control,ack}.json      key = sha256(normalized repo abs path)[:16]
state:  helperPid, gamePid, repoPath, repoName, phase, message, updatedAtMs, startedAtMs, final, cancelRequested, ...
control: {requestId, action:"cancel", requestedAtMs}
ack:     {requestId, status:CANCELLED|ALREADY_DONE|NOT_RUNNING|CANCEL_FAILED, message, updatedAtMs}
```

- **冲突判定**（`HelperConflict.isActiveBlocker`，T14 活跃写者规则）：`state` 存在可解析 & 非终态 & `helperPid` 存活（启动时刻容差 10 s）& **不是（`WAITING_FOR_GAME_EXIT` 且 `gamePid == 当前 JVM pid`）**。即：外部遗留的 `WAITING` 挡；任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING` **无论 gamePid 是否当前进程都挡**（含本进程刚启动的 resume helper）；本进程自己的 `WAITING` helper 不挡（退回标题后再进同一存档正常放行且不重复启动）；终态/helperPid 死/PID 复用/无 state/旧版无 state → 放行。心跳 >10 s 仅警告、仍保守阻挡。
- **门禁顺序**：`CANCEL_PENDING` → 冲突 → 未完成 journal → 正常门禁（详见 `CONTRACT §11.5`）。
- **取消流程（取消语义修复后）**：写 control → REQUESTING「正在请求取消后台推送…」（后台**先清理推送进程树 + 只读对账远端**）；主等 `ACK_TIMEOUT_MS=4000`，到期若 helper 仍存活且 journal 仍 `CANCEL_PENDING`/`ACTIVE` → 宽限 `ACK_GRACE_MS=4000`（总 ≤8 s）；非阻塞 tick 每 150 ms 读 ack/state/journal。结果按 **ack + journal 终态**：`CANCELLED` 且 journal `CANCELLED` → 终态「后台同步已取消」（“已确认取消：后台已清理推送进程树并只读对账远端，进行中的批次未写入远端…”）；`ALREADY_DONE` 且 journal `COMPLETED` → 「后台同步已完成」；journal `TIMED_OUT/INTERRUPTED/FAILED` → 「后台同步已结束（未完成）」；helper 终态/退出按 journal 终态或「后台同步已结束（待门禁复核）」；ack `CANCELLED` 但 journal 未终态/缺失 → **不宣称已取消**（显示「后台同步已结束」待门禁复核）；`CANCEL_FAILED`/`NOT_RUNNING`/写 control 失败/总等 8 s 仍未确认 → 「取消后台推送未确认」（重试取消/返回；仍禁入；journal 可能保持 `CANCEL_PENDING` → 下次「上次取消尚未完成」）。helper watcher：WAITING 取消→不 autoPush；进行中→杀进程树 + 对账，按结果写终态/ack（见 §7.5）。
- **取消边界**：已推批次不可 force 撤回；只中止当前/后续批次；本地提交保留，下次 `autoPush`/`AHEAD`/`retry` 续推；已应用拉取不回滚；**`CANCELLED` 仅在进程树已清理且只读对账确认进行中批次未写入远端时给出**；远端已包含该批 → 对账为已推送（`COMPLETED`/`ALREADY_DONE`）。

### 7.5 T14：journal、总超时、续推/续取消（实现状态机）

```
journal phase:  ACTIVE ──成功──> COMPLETED
                   ├──helper 总超时──> TIMED_OUT（helper 自关；下次点存档→「分片推送未完成」）
                   ├──异常/中断 ──> INTERRUPTED / FAILED（下次→「分片推送未完成」）
                   ├──用户取消（进行中）──> CANCEL_PENDING ──确认完成──> CANCELLED
                   │                         └─取消估算时限内未完成：保持 CANCEL_PENDING，helper 退出
                   └──无 helper 时“取消推送”──> CANCELLED
batches[i].state: PENDING → COMMITTED（commit 后记录 sha）→ PUSHED（push 成功后；已 PUSHED 不重推）；CANCELLED
```

- **门禁顺序**（`OpenGateCoordinator.tryIntercept` 实测实现）：① journal `CANCEL_PENDING` →「上次取消尚未完成」（`PendingPushScreen(cancelPending=true)`）；② 活跃写者 helper（`isActiveBlocker`，含 resume helper）→ `HelperConflictScreen`；③ 未完成 journal（`PendingPush.needsUnfinishedScreen`：`ACTIVE/TIMED_OUT/INTERRUPTED/FAILED` 且 helper 已死/无）→「分片推送未完成」（`PendingPushScreen(cancelPending=false)`）；④ `autoPull=false`/`enabled=false` → 直接放行；⑤ 正常门禁。①②③ 都在 `startSync`/`openWorld` 之前。
- **journal 文件**：`PushJournal.defaultFile(repo) = <repo>/.git/savesync/push-journal.json`；字段含 `runId/planId/createdAt/updatedAt/phase/planned*/pushed*/pending*/remainingBytes/batches[{index,sha,files,bytes,state,pushedAtMs}]/lastError`（**无 `timeoutScale`**）；`phase` ∈ `ACTIVE/TIMED_OUT/INTERRUPTED/CANCEL_PENDING/CANCELLED/COMPLETED/FAILED`；`isUnfinished()` = `ACTIVE/TIMED_OUT/INTERRUPTED/FAILED/CANCEL_PENDING`；`remainingBytes = max(0, plannedBytes - pushedBytes)`；`HelperTimeouts` 用 `remainingBytes` 估算。终态 `COMPLETED`/`CANCELLED` 的 journal **保留在磁盘、门禁忽略**；下次 fresh 同步用新 `runId` 覆盖，`--resume` 沿用旧 `runId`/`createdAt`。`HelperOptions` 的 `--journal-file` 默认同路径；`--resume` 仍要求 `--repo`/`--parent-pid`（当前游戏 pid），不写 `WAITING`、启动即写 state `PUSHING` → journal `ACTIVE` → 立即续推（先补推未推提交、再提交剩余工作区改动并推送）。未用 git ancestry 重建，依赖 `origin/main..HEAD` + push 成功后同步的 `refs/remotes/origin/<branch>`。
- **总超时/取消的结果落盘（取消语义修复后）**：总超时 → journal `TIMED_OUT`、state `FAILED`、通知「后台推送超时，未完成批次已保留」、exit 1、helper 自关。取消 watcher：journal 立即 `CANCEL_PENDING`、`cancelRunning()` 递归杀 **Git 进程树**并等整树退出 → **只读对账远端**（`PushBatcher.reconcileCancelled`）：远端已包含本地 HEAD/该批 → journal `COMPLETED` + ack `ALREADY_DONE` + exit 0；确认进行中批次未写入远端 → `CANCELLED` + ack `CANCELLED` + exit 0；**超预算/无法确认** → journal 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state `FAILED`、通知「取消超时，尚未确认完成；未完成批次已保留。」、exit 1（强制超时路径为设计+单测，E2E 待验证）。journal 不记录未提交文件的精确字节/路径：`remainingBytes` 为估算、resume 时 `plannedBatches` 可能变化（以 HELPER-NOTES §9.4 为准）。
- **`PendingPushScreen` 阶段**：`CHOICE`（按钮：未完成→「继续推送并返回」「取消推送」；`CANCEL_PENDING`→「继续取消并返回」）、`CANCEL_WORKING`（继续取消已写 control，非阻塞轮询 ack/state/journal ≤ `cancelSeconds`）、`FAILED`（「重试」「返回存档列表」）。Esc/关闭：`CHOICE`=返回列表不改 journal；`CANCEL_WORKING`=离开（仍 pending）；`FAILED`=返回。
- **继续推送并返回**：`runtime.startResumeHelper(save)` → `PushHelperMain --resume --timeout-seconds <HelperTimeouts.resumePushSeconds(remainingBytes)> --journal-file <abs> --state-dir <helpersDir>`（`--repo`/`--parent-pid` 当前进程；detach、不等待）→ 立即返回列表；下次点击看到活跃 resume helper → 冲突界面（`PUSHING`）。若启动前 journal 已终态/已有活跃 helper → 不改 journal/改为返回列表再点（冲突界面）；启动失败 → `FAILED` 屏（journal 不变），可重试。
- **取消推送（无活跃 helper）**：`PushJournal.markCancelled`（phase→`CANCELLED`；未 `PUSHED` 批→`CANCELLED`；pending/remaining→0）并返回列表；不打开世界；下次正常门禁。若取消时发现 helper 活跃 → 不改 journal、返回列表重新点击走冲突界面。写失败 → `FAILED` 屏「无法取消未完成的分片推送」（journal 不变）。
- **上次取消尚未完成**：按钮「继续取消并返回」→ 先重读 journal/state：journal 已非 `CANCEL_PENDING` → 按终态结果返回（`COMPLETED`→已完成；`CANCELLED`→已取消；其它→已结束未完成）；helper 已退出/无活跃 → `markCancelled` 后返回；helper 活跃 → 写 control（新 requestId）→「正在确认取消后台推送…」，等 ack/state/journal ≤ `cancelSeconds(remainingBytes)`（20–180 s，非阻塞；覆盖清树/对账）→ journal 离开 `CANCEL_PENDING` 按终态；ack `CANCELLED`/`ALREADY_DONE` 时复核 journal（helper 已退出且仍 pending：`CANCELLED`→`markCancelled`；**`ALREADY_DONE` 不误标 `CANCELLED`**；helper 存活则继续等落盘）；超时/`CANCEL_FAILED`/`NOT_RUNNING` → 保持 `CANCEL_PENDING`，不宣称已取消，返回列表（下次仍显示本界面）；写失败 → `FAILED`「无法继续取消」。**`markCancelled` 仅用于无活跃 helper/已退出且 journal 仍 pending 的确认；对账确认远端已含本地 HEAD → `COMPLETED`+`ALREADY_DONE`，绝不标 `CANCELLED`。**
- **HelperTimeouts**：`resumePushSeconds = clamp(30+ceil(bytes/524288),30,3600)`；`cancelSeconds = clamp(20+ceil(bytes/(16*1024*1024)),20,180)`；`[helper].timeoutSeconds=3600`（60–86400；CLI `--timeout-seconds` 允许 5–86400 供测试）为 helper 总时限，**从实际开始同步（父进程退出 / `--resume` 启动）起算，不含 WAITING**。
- **边界**：已推批次不可 force 撤回；取消只中止当前/后续；本地提交保留；下次正常门禁/autoPush/`--resume` 可能补推剩余本地提交（彻底不自动推关 `autoPush`）；未提交剩余批次的 journal 精确字节可能简化（以 HELPER-NOTES/TEST-REPORT 为准）；journal 位于 `.git`、随 `.git` 走。
- **取消的远端一致性（E2E 发现缺陷 → 已修复 → G 组回归 PASS → 候选 `C88F1EC6` 实机复测进行中）**：仅取消本地 `git push` 不能保证远端不变——慢 `pre-receive` 的 `receive-pack`/hook 子进程可能继续并在 hook 结束后更新远端 `main`（旧 `EC4F24BC` 实测）。修复：取消时递归杀 **Git 进程树**并等整树退出 + **只读远端对账**（`ls-remote`+`rev-list`）：远端已更新→对账为已推送（`COMPLETED`/`ALREADY_DONE`/exit 0，不得 `CANCELLED`+仍待推；重试 `noChanges` 不重复 push）；确认未写入→`CANCELLED`+`CANCELLED`（部分已推时计数按实际修正）；**对账不确定 `outcomeUnknown` → ack `CANCEL_FAILED`、journal `CANCEL_PENDING`、state `FAILED`、exit 1，不宣称已取消**。回归 G-03（慢 pre-receive：等过 hook 后远端/origin main 不变、无残留进程、本地提交保留、重试成功）**PASS**、G-04（post-receive 窗口对账）**PASS**（`run-g5-180549`）。以新候选 `C88F1EC6…` 的 E2E 实机复测与最终全量为准。

### 7.6 新增测试/验证关注点（待最终报告）

- `GateTimingTest`、`OpenPolicyTest`（连接失败判定、离线白名单）、`SyncSettingsTest`（新默认/范围/helper 开关）、`HelperLauncherTest`、`HelperConflictTest`；
- `CancelRunningAcceptanceTest`（`cancelRunning` 各操作/重试）、`HelperIpcAcceptanceTest`（WAITING/PUSHING 取消、ALREADY_DONE、CANNOT/CANCEL_FAILED）、`NewDefaultsAndGateAcceptanceTest`（默认 PCL=false 等）、T14 journal/resume 测试（以 TEST-REPORT 为准）；
- 运行夹具：`test-logs/mod-h-runtime-harness.log`（33/33）、`test-logs/mod-h-t13-harness.log`（47/47）；`test-logs/helper/`；新版真实客户端 E2E（20s 倒计时/取消/超时、helper 退出推送/托盘、冲突界面、journal 续推/续取消）。
- **未验证项以 TEST-REPORT/E2E-REPORT 为准**：托盘气泡视觉、真实客户端 20s 超时/取消 GUI、helper 在真实游戏退出后的推送、冲突/journal 实机流程、模组运行时真实 GitHub HTTPS 等。

### 7.7 风险与限制（新增）

- AWT 托盘依赖桌面会话；headless/服务端只写日志；
- helper 与游戏是两个 JVM：token 仅 env/文件、不进 argv；同用户进程可读环境/文件；
- 无跨进程锁：依赖 mod 侧按存档去重 + helper 存活判定 + 冲突检查；异常重叠可能重复通知/一方失败，不丢数据；
- 门禁 20s 是等待预算：大仓库首拉/慢网可能超时，可重试或调大（5–300）；超时/取消不回滚已应用更新；
- 冲突/journal 仅同机同 `gameDir` 同用户；不同实例/电脑仍靠单写者约定；
- journal 位于 `.git/savesync/`（不污染工作区、不被提交），但删除 `.git` 或换机不会带走；只记录 SHA/状态/字节，不含存档内容/token；
- 已推批次无法撤回；取消只中止当前/后续；下次正常门禁可能自动补推剩余本地提交（想彻底不自动推：`autoPush=false`）；
- 新版功能实测状态以最终 TEST-REPORT / HELPER-NOTES / E2E-REPORT / 新 jar 记录为准，本节不代表已实测通过。

---

## 8. 2026-12-30 追加架构：归档重开（Archive & Reopen，T15–T21）

> 权威契约：[ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md)（v1；实现补充见 [ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)）；用户流程见 [USER-GUIDE](USER-GUIDE.md#归档重开archive--reopen)；部署/权限见 [DEPLOYMENT](DEPLOYMENT.md#归档重开archive--reopen部署与仓库设置)、[SECURITY](SECURITY.md#归档重开archive--reopen的安全说明t20)。本节只给组件、状态机、不变量与边界；**验证状态以最新报告为准，不预先声称通过**。

### 8.1 组件地图

| 层 | 新增/变更 | 职责 |
| --- | --- | --- |
| 命名/常量 | `archive/ArchiveNaming`、`ArchiveOp`、`ArchiveException` | `savesync-archive-seq.txt`、`savesync-archive.yml`、run-name `SaveSync Archive <tag>`、tag `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`（tagUser=`git config user.name` 清洗；时间=op.createdAtMs 本地时区分钟）、资产 `<seq>-part-NNN.zip`/`<seq>-SHA256SUMS.txt`；mode `ARCHIVE`/`ADOPT`；phase 枚举；op 字段 |
| 存储/队列 | `archive/ArchiveStore` | stateDir `<gameDir>/config/savesync/archive/`、`<repoKey>.op.json`（`HelperIpc.repoKey`）、`worker.lock`（`pid`/`startedAtMs` 两行）、入队/读/列/更新、`enqueueArchive`/`enqueueAdopt`、本地校验（saveDir 存在+`.git`、无 active op/活跃 helper/未完成 journal） |
| 远端预检 | `archive/ArchiveRemote` | `read(repo, branch, tokenFile[, apiBase])`：远端 main SHA + `savesync-archive-seq.txt`——本地 origin（路径/`file://`）用 `git ls-remote` + `git -C <origin> show <sha>:file`；GitHub 用 REST `GET /git/ref/heads/<branch>` + `GET /contents/savesync-archive-seq.txt?ref=<branch>`（raw；404→seq=0/absent；认证/网络/分支不存在→`ArchiveException`）；**不 fetch 全仓**；`readLocalSeq(repo)` 缺失/非法按 0 |
| 归档引擎/worker | `archive/ArchiveEngine`、`ArchiveWorkerMain`（+ helpers）、`JournalTracker` 等 | 独立 JVM：ARCHIVE 两阶段（PREPARING→UPLOADING_CHUNKS→DISPATCHED→WAITING_RELEASE→RELEASE_READY→FORCE_PUSHING→FINALIZING→COMPLETED）、ADOPT（clone/校验/备份/换入/校验）、排队/锁/续跑/超时、GitHub API、git 子进程、托盘通知、日志 `logs/savesync-archive.log`；正式 argv `--game-dir --parent-pid --timeout-seconds --token-file --token-env --tray true --workflow savesync-archive.yml --branch <目标分支> --dispatch-ref main --allowed-remote …`（+ `--push-blocked-remote`/`--allow-public-remote-sync`；测试用 `--api-base/--owner/--repo/--part-mib/--chunk-bytes/--poll-ms/--tray false/--no-parent-wait/--log-file/--dwell-seconds`） |
| mod 纯逻辑 | `mod/ArchiveCommandPolicy`、`ArchiveGatePolicy`、`ArchiveConfirmTiming` | 命令校验顺序/错误消息（DISABLED/NOT_IN_WORLD/NO_TARGET/TARGET_NOT_FOUND/TARGET_NOT_MANAGED/TARGET_IS_CURRENT_WORLD/ALREADY_ARCHIVING/ACTIVE_HELPER/UNFINISHED_JOURNAL）；门禁顺序判定（active op→Block 最高优先；预检仅 `archive.enabled && enabled && autoPull`；MISMATCH 判定）；确认窗 5 s（`HOLD_MS=5000`，从建窗起算；`buttonLabel`「继续（N 秒）」→「继续」；`countdownLabel` 文案） |
| mod 运行时/启动 | `SaveSyncRuntime`、`ArchiveLauncher`、`ArchiveClientBridge`、`SaveSyncCommands`、`SaveSyncScreen`、`OpenGateCoordinator` | `/savesync archive`（+别名 `archive-reopen`）命令；`ArchiveLauncher.ensureWorker`（确认/ADOPT 时与启动扫描到非终态 op 时拉起 worker，单 worker；轻量 JVM）；读取 op/seq、预检结果处理、入队/启动/重试；存档屏归档状态/禁用按钮；门禁整合 |
| client 界面 | `ArchiveConfirmScreen`、`ArchiveBlockScreen`、`ArchiveCheckingScreen`、`ArchiveMismatchScreen`（+ `ArchiveClientBridge`） | 确认窗（目标/local seq→本次 seq/tag 预览/两阶段/后果；「取消」/「继续」5 s）；Block（“该存档正在归档重开，不能进入”，唯一「返回存档列表」）；Checking（「正在检查归档序号…」+「取消（返回存档列表）」）；Mismatch（remote/local seq、远端单提交 SHA、警告；「取消（返回存档列表）」/「强行覆盖本地并继续」；「重试启动 worker」） |
| Workflow | 存档仓 `.github/workflows/savesync-archive.yml`；模板/参照 `scripts/archive-workflow/savesync-archive.yml`（workflow-h 维护）；**模组源码仓不保留该 workflow** | `workflow_dispatch`（v3）：校验→checkout C→`git archive` zip（排除 `.github`/seq）→分片+`SHA256SUMS`→**先 API 建 tag→C → `POST /releases` 建 draft 并从响应取 id → python3 流式上传 → 校验 → 发布 → 核对**；失败 trap 清理（同名 release + 仅指向 target 的 tag）；`permissions: {contents: write}`、`timeout-minutes: 120`、concurrency 同 tag 串行；模板 `scripts/archive-workflow/savesync-archive.yml`（v3 49,120 B/`a8e74d6d…`） |
| 测试/证据 | `archive/{ArchiveStoreTest,ArchiveRemoteTest,ArchiveNamingTest,ArchiveWorkerHarnessMain,…}`、`mod/{ArchiveGatePolicyTest,ArchiveCommandPolicyTest,ArchiveConfirmTimingTest,ArchiveLauncherTest}`、`acceptance/ArchiveReopenAcceptanceTest`+`ArchiveMockGitHub`+`ArchiveReopenSupport`、`test-logs/archive/`、`docs/ARCHIVE-TEST-REPORT.md` | 单测 + mock GitHub API + 本地 bare 的 worker/验收；workflow 真实测试（test- 前缀）；E2E 实机（e2e-h） |

### 8.2 状态机

```
ARCHIVE（op.mode=ARCHIVE）:
 QUEUED ──▶ PREPARING ──▶ UPLOADING_CHUNKS ──▶ DISPATCHED ──▶ WAITING_RELEASE ──▶ RELEASE_READY
   │            │                 │                    │                 │                 │
   │            │                 │                    │                 │                 ▼
   │            ▼                 ▼                    ▼                 ▼            FORCE_PUSHING
   │         FAILED            可续/FAILED          可续/FAILED       FAILED(清理)          │
   │        (无副作用)        (state 续跑)          (清理后 FAILED)     不改 main            ▼
   └────────────────────────────────────────────────────────────────────────────────▶ FINALIZING ──▶ COMPLETED
   超时/被杀/可重试网络失败：保持 active 原 phase、保存 state 退出 → 下次 worker 续跑；FAILED 为终态需重跑
ADOPT（op.mode=ADOPT）: QUEUED → PREPARING(校验远端/seq) → UPLOADING?/… → [clone tmp → 校验 → 备份旧存档 → 换入 → 校验] → COMPLETED（失败尽量回滚→FAILED；中断按 subStage/backupPath/tmpPath 续）
```

- **终态**：`COMPLETED` / `FAILED`（`failureReason`）/ `CANCELLED`；`active()`=非终态。**无独立 `outcome`/`unknown` 字段**；成功=COMPLETED、明确失败=FAILED、超时/被杀/可重试网络失败=保持原 phase 不写失败结论。

### 8.3 命名/数据/存储

- **seq**：`savesync-archive-seq.txt`（存档根目录、受管/随提交；默认 0，缺失/非法按 0）。分配 `max(根目录值, 上次失败预留值)`；tag/zip 前缀用旧 `seq`；成功后 C 内/本地=`seq+1`；失败/取消不改本地 seq、不改 main、C 不发布（留空号可能）。
- **C**：无父（root）commit；tree=受管工作树 + `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt`=`seq+1`；不含 `.git`；plumbing 构造（临时 index/`write-tree`/`commit-tree`），不 checkout 旧历史；SHA 发布前已知；tag/release/main 均指向 C。**zip**= C 快照排除 `.git`/`.github`/seq（voxy/日志/session.lock 等随受管排除），`git archive` 生成（含目录条目），非 git bundle。
- **staging**：临时 ref `refs/savesync-archive/<runId>`；分片提交链（每片临时 commit，父=上一片，含累计树；`--chunk-bytes` 默认 256 MiB）；每片 push 成功落盘 SHA；重跑 `ls-remote`：==C 跳过 / ==某片从下一片续 / 未知从 0 重推（仅临时 ref force）；成功后 best-effort 删除。
- **worker/state**：`<gameDir>/config/savesync/archive/<repoKey>.op.json`（终态保留）；`worker.lock`；队列按 `createdAtMs` 升序单进程串行；抢锁失败短重试约 6 s 退出；无待办退出；日志 `logs/savesync-archive.log`。
- **超时**：父进程存活→每步不设超时（约 24 h 上限）；父退出/`--no-parent-wait`→每步/每片/每轮询单独超时=`--timeout-seconds`（= `[archive].chunkTimeoutSeconds`，默认 1800，60–7200）；超时→保存 state（active 原 phase）退出、下次续；**core 不负责游戏启动自动拉起**（mod `ArchiveLauncher` 负责）。
- **ADOPT**：`git clone --depth 1 --single-branch --branch <branch> <originUrl> <gameDir>/savesync-archive-tmp/<repoKey>-<runId>`（token env）→校验 clone HEAD==remoteMainSha、seq==remoteSeq、root、非空→旧存档整目录 rename 到 `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>`→clone rename 到原存档路径→清理 tmp→校验→COMPLETED；失败回滚；备份不自动删除；成功后本地 seq=remoteSeq、HEAD=remoteMainSha、clean。

### 8.4 门禁整合（`OpenGateCoordinator.tryIntercept`）

```
受管存档（扫描快照命中）→
  ⓪ active archive op（非终态；任何开关）           → ArchiveBlockScreen（最高优先；不 startSync/openWorld）
  ① journal CANCEL_PENDING                          → PendingPushScreen(cancelPending=true)
  ② 活跃写者 helper                                  → HelperConflictScreen
  ③ 未完成 journal                                  → PendingPushScreen(cancelPending=false)
  ④ archive.enabled && enabled && autoPull          → ArchiveCheckingScreen（异步只读 ArchiveRemote.read）
       ├─ remoteSeq > localSeq                      → ArchiveMismatchScreen（取消 / 强行覆盖→ADOPT）
       ├─ 相等/均0/缺失 seq                          → 继续 ⑤
       └─ 读取失败/超时                              → 交回 ⑤（20 s 更新检查会报连接错误/超时，不误开）
  ⑤ 原同步门禁（PROGRESS/CONFIRM/ERROR）
```

- `archive.enabled=false`：命令禁用；**active op 仍挡**；不做 ④（不预检/不提示 ADOPT）。`autoPull=false`/`enabled=false`：不做 ④，但 ⓪①②③ 仍执行。
- 预检在后台守护线程（不阻塞渲染），结果回主线程；预检期间取消→回列表。预检**不下载存档内容、不改本地、不 startSync**。`ArchiveCheckingScreen` 有「取消（返回存档列表）」。
- `/savesync pull|push|retry|init` 守卫与 `SaveSyncScreen` 按钮禁用扩展：活跃 archive op（及未完成 journal/活跃 helper）时拒绝/禁用；`SaveSyncScreen` 显示归档中状态（以实际实现为准）。

### 8.5 不变量与安全边界（T20）

1. **main 只在 `FORCE_PUSHING` 改变**；`RELEASE_READY` 之前任何失败/超时/被杀都不改 main（`DISPATCHED`/`WAITING_RELEASE` 失败清理临时 ref/半成品 release/tag，仍不改 main）。
2. **先 Release 后强推**：worker 校验 Release 存在且至少 1 个 `<seq>-part-` 附件（并要求 part+SHA256SUMS 存在）才进入 `FORCE_PUSHING`；workflow 失败/无 release/缺附件 → `FAILED`，不进入强推。
3. **C 一致**：tag、Release、main 最终都指向同一个 C（root commit）；强推后本地 `reset --hard C` 并校验 `HEAD==C`、seq 文件=`seq+1`、clean 才 `COMPLETED`；重试先 `ls-remote`（main==C 跳过）。
4. **seq 单调 + 预留**：失败留空号不回退；成功 `+1`；`remoteSeq > localSeq` 才提示 ADOPT；`savesync-archive-seq.txt` 缺失/非法按 0（legacy）。
5. **ADOPT 先备份再换入**：旧存档整目录备份到 `savesync-archive-backups` 成功后才换入；失败尽量回滚；备份不自动删。
6. **active 即锁**：任何非终态 op 使目标被 `ArchiveBlockScreen` 挡住（即使功能关闭/autoPull=false）；不可打断；终态后放行（`FAILED` 重试；`COMPLETED` 正常门禁）。
7. **模板/生效副本**：真正生效的 workflow 只在存档仓默认分支（Structure-1 `.github/workflows/savesync-archive.yml`）；模组仓只有 `scripts/archive-workflow/savesync-archive.yml` 模板/参照；C 保留 `.github` 使下次归档仍可派发；zip 不含 `.github`。
8. **权限最小化**：fine-grained PAT（仅该仓；Contents/Actions/Workflows R/W + Metadata R）；`GITHUB_TOKEN` 仅 workflow 内（`permissions: {contents: write}`）；PAT 不入 workflow/release/日志/state/argv。

### 8.6 风险与限制（T20；以最新报告为准）

- 真实 GitHub 端到端：真实 Structure-1 正式归档/Release/Actions/force push 仅 lead 批准；自动化覆盖 mock API + 本地 bare 的 worker/队列/恢复/ADOPT/门禁；workflow 真实测试范围（`test-` 前缀 tag/release + `refs/savesync-archive/test-*`，不动 main）见 ARCHIVE-WORKFLOW-NOTES；**未实测项不写成通过**。
- runner 磁盘实测 145G total / 85G avail（checkout 后；早期保守假设 ~14 GB 已由实测更新）、每次 run 先 clone main（~1.75 GB）再 fetch target、job `timeout-minutes: 120`、单附件 <2 GiB、release ≤1000 附件、分片 ≤999、`part_mib` 1–1999；当前约 2 GB 级→2 片；更大规模需评估。
- `actions/checkout@v4` 未 pin SHA；同名陈旧 draft/tag 会拒绝；公开仓 Release 公开可下载；旧历史仅靠 Release zip/tag（删 release 不可恢复）；ADOPT 备份/临时目录耗磁盘；无游戏关闭后的常驻守护（下次游戏启动续）；`FAILED` 终态需重试；`outcome` 无独立字段。
- 测试/证据：`test-logs/archive/`、`ARCHIVE-TEST-REPORT.md`、`ARCHIVE-WORKFLOW-NOTES.md`、`ARCHIVE-CORE-NOTES.md`、E2E-REPORT、`build-release.log` 最新段。

---

## 9. 参考


- 需求：`E:\save-sync-mod-dsh-prompt.md`；demo：`E:\save-sync-demo`（README、SyncEngine、GitClient、LargeFileChunker、PushBatcher）；测试数据：`E:\save-sync-save-copy`、`E:\save-sync-large-test`、`E:\save-sync-java-state`、`E:\save-sync-test-logs`。
- 参考项目：`E:\save-sync-references\worldarchive`（Minecraft 世界退出/锁/作业）、`mineturn-sync`（单写者锁）、`git-chunks`（分批 push）、`GitChunk`（分片清单）、`server_lan_mine_github`、`gitcraft`、`gitbackup_mcdr`、`skeewa`。
- 实证：`docs/EVENT-TIMING.md` 的源码行号/文件路径；AeroChunk 模板；NeoForge 21.1.268 sources。
- 重要：`E:\save-sync-demo\src\main\java\com\savesyncdemo\Config.java` 与 `OVERVIEW.md` 内嵌 token 章节**不读、不复制**；`E:\save-sync-mod-secrets` 不读取（仅脚本静默注入 env）。
