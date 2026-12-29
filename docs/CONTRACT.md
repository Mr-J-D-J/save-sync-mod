# SaveSync 接口契约（CONTRACT）

> 版本：v0.9 草稿（2026-12-29，architect）
> 适用：`E:\JavaProjects\save-sync-mod`（modId `savesync`，包根 `dev.savesync`，MC 1.21.1 / NeoForge 21.1.268 / Java 21）
> 读者：core-dev（`dev.savesync.core`）、mod-dev（`dev.savesync` 其余包）、test-dev（独立验收）、lead（集成）。
> 本文件是 **core 与 mod 之间的唯一接口依据**。先按本文件实现；如果实现中发现必须偏差，先消息 architect + lead + 对方，并在此文件“变更记录”登记（可先改代码，但 30 分钟内必须回写本文件，不能两边各写各的）。
> 相关文档：`docs/EVENT-TIMING.md`（NeoForge 生命周期实证结论）、`docs/ARCHITECTURE.md`（总体架构、状态机、测试矩阵）。

---

## 0. 一页结论（TL;DR）

1. **包边界**：所有纯 Java、无 Minecraft 依赖的代码（Git、分片、分批、状态机、**存档扫描、URL 规范化、allowlist 判定**）都在 `dev.savesync.core`；NeoForge 集成（Mod 主类、TOML、命令、Screen、Mixin/事件、token 读取、线程池、聊天提示）在 `dev.savesync` 的其它子包。`core` **禁止** import `net.minecraft.*` / `net.neoforged.*` / `com.mojang.*`。
2. **入口**：`dev.savesync.core.SyncService`，构造 `new SyncService(SyncConfig)`，**一个受管存档一个实例**（mod 侧按存档真实路径缓存）。全部方法是阻塞式同步方法，mod 必须在后台线程调用。
3. **新需求（扫描/allowlist）**：`SaveScanner` + `RemotePolicy` 也在 core。判定顺序：无 `.git` → `NO_GIT`（只展示）；有 `.git` 但 fetch/push URL 任一不满足 allowlist → `REMOTE_NOT_ALLOWED`（只展示、绝不动）；命中“公开/禁写仓库” → `PUSH_BLOCKED_PUBLIC_REPO`（只展示、拒绝一切同步）；全部满足 → `MANAGED`。**扫描只读**，不 `git init`、不 fetch、不写任何文件。
4. **默认 allowlist 与公开仓安全闸（最终默认值，2026-12-29 用户决定）**：默认 `managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]`（`RemotePolicy.DEFAULT_SAVE_REPO`；**用户明确决定 Structure-1 为公开存档仓库**，token 仅对 Structure-1 有效、对模组源码仓 `save-sync-mod` 已失效；README 记录其可见性与 GitHub 限制）。模组源码仓 `save-sync-mod` 只放代码，不在默认 allowlist。`pushBlockedRemotes` 默认为**空**；另有 `allowPublicRemoteSync` 开关（`SyncConfig` / `RemotePolicy` 构造参数 / TOML `[security].allowPublicRemoteSync`，**默认 false**），**仅针对 `KNOWN_PUBLIC_REPOS` 列表（当前只含模组源码仓 `save-sync-mod`）**。`KNOWN_PUBLIC_REPOS` 仍硬编码含 `save-sync-mod` URL，**不含 Structure-1**；默认 allowlist 也不含 `save-sync-mod`。判定：`allowPublicRemoteSync=false`（默认）时，origin（fetch 或 push URL）命中 known-public（即 `save-sync-mod`）→ `PUSH_BLOCKED_PUBLIC_REPO`（只展示、拒绝 pull/push/init）；Structure-1 不在 known-public → 按普通 allowlist 仓正常同步（**不得被 allowPublic 默认值误拦**）。用户显式设 `true` 且把 `save-sync-mod` 加入 `managedRemotes` 后，它按**普通 allowlist 仓库**处理，可 pull/init/push。`pushBlockedRemotes` 是显式拒绝列表：只要命中（无论 `allowPublicRemoteSync` 取值）→ `PUSH_BLOCKED_PUBLIC_REPO`。**默认 allowlist 命中（Structure-1）即视为受管；其他仓库必须由用户显式加入 allowlist；“命中 allowlist”是必要条件，公开/禁写检查是第二道闸（当前只拦模组源码仓）。**
5. **状态机语义名**（不用有歧义的 CASE 数字做代码名）：`UP_TO_DATE_CLEAN`（prompt CASE 1 / demo CASE 3）、`UP_TO_DATE_DIRTY`（prompt CASE 2 / demo CASE 4）、`BEHIND_CLEAN`（prompt CASE 3 / demo CASE 1）、`BEHIND_DIRTY`（prompt CASE 4 / demo CASE 2）、`HISTORY_MATCH`（prompt CASE OTHER 的 behind+dirty+matches_history）、`AHEAD`、`DIVERGED`、`ERROR`。**prompt 4.2 的编号是权威**；demo README 编号只作历史参考，代码里不出现 "case1/case2" 字面。
6. **默认安全策略**：任何会覆盖/丢弃本地未提交改动或本地未推提交的动作，**默认都不发生**。`startSync(DEFAULT)` 在 `UP_TO_DATE_DIRTY` / `BEHIND_DIRTY` 返回 `NEEDS_CONFIRM` 且**零文件改动**；只有显式选择 `FORCE_MERGE`（仅 `BEHIND_DIRTY`，stash→reset→pop，冲突保留 stash 并报错）或 `OVERWRITE_LOCAL`（明确丢弃本地未提交改动）才执行。`AHEAD`、`DIVERGED`、`HISTORY_MATCH` 永不自动 reset。`force=true` 只是明确选择“强制”的快捷方式，映射见 §4.3。
7. **安全时机**：拉取/reset 只允许在“目标世界未打开、`session.lock` 可独占、未被标记 worldActive”时发生；push 只在世界关闭、集成服务器停止、`session.lock` 释放后发生。core 侧有 `setWorldActive(true/false)` + `session.lock` 探测双保险；事件/拦截点见 `EVENT-TIMING.md`。**世界打开期间禁止对当前存档调用任何 mutating core 方法。**
8. **token**：core 只通过 `SyncConfig.tokenSupplier` 拿 token，且只在构造联网 git 子进程环境变量时调用一次；写入 `GIT_CONFIG_VALUE_0` 环境变量（`http.https://<host>/.extraHeader`），**绝不**进 argv、`.git/config`、日志、异常消息、返回值。mod 侧 `TokenProvider` 从专用环境变量 `SAVESYNC_GITHUB_TOKEN` 或独立 token 文件读取，**不硬编码、不打印、不放进存档目录**。配置文件/TOML 里没有 token 值键。
9. **init 定位**：`initManagedSave()` 属于 core 公开 API（P1，时间不够可先返回 `NOT_IMPLEMENTED` 并回归 P2，但签名保留）。**只显式调用**：扫描/自动打开世界绝不会 init 无 `.git` 的存档。仅处理“已有 `.git` 且 origin 命中 allowlist 且可写”的仓：UNBORN 首次建基线并推送；已有 HEAD 的仓只做 `.gitignore`/exclude/误跟踪清理（untrack），不自动 commit/push。无 `.git` 一律 `NOT_A_REPOSITORY`，不替用户 `git init`。对公开仓 init：默认（`allowPublicRemoteSync=false`）→ `PUSH_BLOCKED_PUBLIC_REPO`；显式开启后才允许。
10. **推送失败**：已创建的本地 commit 保留；`pushPending()` 先逐 commit 补推；`autoPush()` 先补推遗留再分片再分批 commit+push；任何 push 失败停在当批并返回 `success=false` + `pendingRemaining>0`，永不 reset/丢弃本地提交。
11. **voxy 彻底排除（安全优先，lead 裁决）**：`voxy/` 默认**整目录排除**——不进 `.gitignore` 跟踪、不进 commit、**连大文件分片也不得进入 `.sync-chunks`**（`syncLargeFiles` 扫描时必须跳过被排除路径；`restoreLargeFiles` 不得为被排除路径还原/写文件；曾存在的 voxy manifest 不生效并 warning）。因此 prompt 4.5 的 64.62MB `voxy/.../000323.sst` 分片验收改为：把同一文件（同 SHA-256）放到**非排除路径**（如 `region/big-test.sst` 或测试专用副本）验证 4 片/还原/最大 blob；另用 `voxy/` 下的大文件验证**零上传、零 chunks、零 manifest**。可提供显式**非默认**测试开关（如 `SyncConfig.includeExcludedLargeFilesForTests=false`，仅测试代码用；开启时在结果 warnings/日志中明确警告），默认配置与生产代码路径绝不启用。

---

## 1. 模块与包布局

```text
E:\JavaProjects\save-sync-mod
├─ src/main/java/dev/savesync/
│  ├─ SaveSyncMod.java                  # @Mod("savesync")，mod 入口（builder 建占位，mod-dev 接管）
│  ├─ core/                             # 纯 Java，无 MC/NeoForge 依赖
│  │  ├─ Git/状态机/分片/分批：core-dev 所有
│  │  │  ├─ SyncConfig.java  SyncService.java  SyncOptions.java
│  │  │  ├─ SyncState.java  SyncOutcome.java  DirtyDecision.java  SyncErrorCode.java
│  │  │  ├─ SyncStatus.java  SyncResult.java  PushResult.java  InitResult.java  SyncException.java
│  │  ├─ 扫描/白名单（纯 Java，mod-dev 落盘，core-dev 的 SyncService 复用）：
│  │  │  ├─ RemotePolicy.java  SaveScanner.java  SaveEntry.java  SaveKind.java  SyncErrorCode.java
│  │  ├─ GitClient.java  GitResult.java  GitError.java  LargeFileChunker.java  PushBatcher.java
│  │  ├─ SyncEngine.java  ManagedExcludes.java  Log.java  Json.java  Change.java  SaveLock.java
│  │  └─ …（内部类可自由增删，只要 §3 的 public API 不变）
│  └─ （mod-dev 所有，建议而非强制）config/ runtime/ command/ client/ mixin/ …
├─ src/main/resources/…                  # neoforge.mods.toml、savesync.mixins.json、lang、assets
├─ src/test/java/dev/savesync/core/**    # core-dev
├─ src/test/java/dev/savesync/mod/**     # mod-dev 的纯逻辑单测
├─ src/test/java/dev/savesync/acceptance/** + scripts/acceptance/** # test-dev
└─ docs/（architect：ARCHITECTURE.md / CONTRACT.md / EVENT-TIMING.md；core-dev：CORE-NOTES.md；mod-dev：MOD-NOTES.md；test-dev：TEST-PLAN.md / TEST-REPORT.md）
```

约定：
- **扫描/URL 匹配器归属（2026-12-29 决定）**：`RemotePolicy`、`SaveScanner`、`SaveEntry`、`SaveKind` 与 `SyncErrorCode` 由 **mod-dev** 实现并落盘到 `dev.savesync.core`（纯 Java、无 MC 依赖，便于 core-dev 的 `SyncService` 复用与 test-dev 单测）；core-dev 的 `SyncService` 直接使用它们做每次操作前的实际 remote 再校验。其余 core 类（`SyncService`、`GitClient`、`LargeFileChunker`、`PushBatcher`、`ManagedExcludes` 等）由 core-dev 所有。两边改这些共享类型前先通知对方。
- 包名 `dev.savesync.core` 下类名为 public；DTO 字段用 `public final`（不可变快照），集合字段返回不可变副本或至少不暴露可变内部状态。服务方法用 camelCase。
- core 的公开 API 以 **§3 的签名**为准；`§3.6` 列出的底层类（`GitClient` 等）是 core-dev 实现自主区，签名允许按 `CORE-NOTES.md` 微调，**mod 不得直接依赖**（mod 只允许用 `SyncService` + §3.1–3.5 的类型 + `RemotePolicy`/`SaveScanner`）。
- 现有 demo 的 `com.savesyncdemo.*` 不进入模组；移植到 `dev.savesync.core`。`RuntimeSimulator` 不进生产代码（仅测试可用）。
- 配置/命令/界面/事件/mixin 的类名属 mod 内部实现，本契约只约束**行为与 TOML 键名**（§8）。

---

## 2. 新需求：扫描全部存档 → `.git` → allowlist → 仅受管同步

### 2.1 扫描根（mod 负责枚举，core 负责判定）

- 默认根 1：`<gameDir>/saves/`（只取直接子目录；忽略文件、`saves/.sync-backup` 等隐藏/辅助目录）。
- 默认根 2（PCL2 多版本，可配置）：若 `gameDir` 形如 `<...>/versions/<versionName>`，则同级 `versions/*/saves/` 全部作为根；或由配置 `scan.extraSaveRoots` 显式给出。
- 额外根：配置 `scan.extraSaveRoots`（绝对路径；支持 `~` 不必须）。
- **只读探测**：任何情况下扫描都不得创建/修改/删除文件，不得 `git init`、fetch、gc、写 config、写 index。允许的唯一 git 调用：`git -C <save> remote get-url --all origin`、`git -C <save> remote get-url --push origin`（只读；`--push` 在未配置 pushurl 时返回 fetch URL）。若连 `.git` 都不存在，**不得**调用 git。
- 去重：按 `saveDir.toRealPath()`（失败退 `toAbsolutePath().normalize()`）去重；同一存档只出现一次。
- 结果排序：按根顺序，再按目录名（不区分大小写）字典序。

### 2.2 `SaveKind`（扫描分类，`dev.savesync.core.SaveKind`）

| 枚举值 | 条件 | 允许的操作 | UI/命令呈现 |
|---|---|---|---|
| `MANAGED` | 有 `.git`；fetch URL 规范化后 ∈ allowlist；push URL 规范化后 ∈ allowlist；不命中 `pushBlockedRemotes`；且（不命中 known-public 或 `allowPublicRemoteSync=true`） | 全部同步（pull/auto push/retry/init） | “受管 · 可同步” |
| `NO_GIT` | 目录存在但无 `.git` | **无，只展示**；除非用户显式执行 `/savesync init`（MVP 仍拒绝，见 §5.3） | “未纳入 · 无 .git（仅展示）” |
| `REMOTE_NOT_ALLOWED` | 有 `.git`，但 origin 缺失 / fetch URL 不在 allowlist / push URL 不在 allowlist | **无，只展示**；绝不 fetch/reset/commit/push/写 .gitignore | “未纳入 · 远程不在 allowlist（仅展示）” |
| `PUSH_BLOCKED_PUBLIC_REPO` | 有 `.git`，且（fetch 或 push URL）命中 `pushBlockedRemotes`（显式拒绝，始终生效），**或**命中 known-public 且 `allowPublicRemoteSync=false`（默认）。即使该 URL 不在 allowlist，也按此档更严格展示（`classify` 顺序见 §2.3） | **无，拒绝一切同步（含 pull 和 init）**；只展示 | “公开/禁写仓库 · 拒绝同步（仅展示）” |
| `PROBE_ERROR` | 有/疑似 `.git` 但探测抛错（git 不可用、`.git` 损坏、URL 非法空） | 无，只展示错误原因 | “探测失败（仅展示）” |

> 关键：`PUSH_BLOCKED_PUBLIC_REPO` 是比 allowlist 更严的第二道闸，**只作用于 `KNOWN_PUBLIC_REPOS`（当前仅模组源码仓 `save-sync-mod`）与显式 `pushBlockedRemotes`**。默认配置（`managedRemotes=[Structure-1]`、`pushBlockedRemotes=[]`、`allowPublicRemoteSync=false`）下：origin=Structure-1 → 默认 `MANAGED`（公开存档仓，用户知情决定，按普通 allowlist 仓同步）；origin=模组源码仓 `save-sync-mod` → 落在 `PUSH_BLOCKED_PUBLIC_REPO`（只展示、拒绝同步，不会把存档推入模组源码仓）。只有用户显式把 `allowPublicRemoteSync` 设为 `true` 且把 `save-sync-mod` 加入 `managedRemotes`（且不在 `pushBlockedRemotes` 内）时，它才像普通 allowlist 仓一样可 pull/init/push。`pushBlockedRemotes` 是显式拒绝列表，始终优先。

### 2.3 URL 规范化与 allowlist（`RemotePolicy`）

必须支持并测试：

| 原始 remote 写法 | 规范化 key（示例） |
|---|---|
| `https://github.com/Mr-J-D-J/Structure-1.git`、`git@github.com:Mr-J-D-J/Structure-1.git`、`ssh://git@github.com:22/Mr-J-D-J/Structure-1.git`、大小写变体 | `https://github.com/mr-j-d-j/structure-1`（**默认 allowlist 目标**） |
| `https://github.com/Mr-J-D-J/save-sync-mod.git` | `https://github.com/mr-j-d-j/save-sync-mod` |
| `https://github.com/Mr-J-D-J/save-sync-mod`、末尾 `/`、`https://user@github.com/...`、`https://token@github.com/...`（userinfo 一律丢弃） | 同上 |
| `git@github.com:Mr-J-D-J/save-sync-mod.git`（scp-like） | 同上 |
| `ssh://git@github.com:22/Mr-J-D-J/save-sync-mod.git`、`ssh://git@github.com/Mr-J-D-J/save-sync-mod` | 同上 |
| `git://github.com/...` | 同上（仅用于比对；不建议用于同步） |
| `https://GitHub.com/Mr-J-D-J/Save-Sync-Mod.git` | 同上（scheme/host 小写；github.com 的 owner/repo 小写） |
| `https://github.com:443/...` | 去掉默认端口 |
| 本地绝对路径 `E:\tmp\remote.git` 或 `file:///E:/tmp/remote.git` 或 `E:/tmp/remote.git` | `file:///e:/tmp/remote.git`（盘符小写、反斜杠转 `/`、路径保留大小写，Windows 下匹配不区分大小写） |
| 其它 `https://host/path` | `https://<lower host>[:port]/<path 去 .git 去尾 />`，host 非 github 时 path 保留大小写（host 为 `github.com` 时 path 小写） |

规则：
- 空/纯空白/含控制字符/含内嵌密码的 URL：`canonicalize` 返回 `null`（视为不可用；`classify` 归 `REMOTE_NOT_ALLOWED` 或 `PROBE_ERROR`，不得当 allowlisted）。URL 里带密码/token 的 remote 一律拒绝同步（扫描可在 reason 中提示“含凭据，不安全”，但**不得把原始 URL 的 userinfo 写日志/返回 UI**；`originUrl` 用于诊断时应剥离 userinfo）。**重要**：`SaveEntry.originUrl`/`pushUrl` 必须是“脱敏 URL”（去掉 userinfo 中的密码；用户名可保留或一并去掉），防止日志泄露；core 内部保留原始用于子进程。
- 本地路径只允许：绝对路径、`file://` URI；只有显式写进 `managedRemotes` 才允许（默认 allowlist 无本地路径）。相对路径不允许（返回 null）。
- `RemotePolicy` 构造时把 allowlist / pushBlocked 全部规范化去重；非法条目忽略并保留原样仅用于诊断（建议构造器不抛异常，`SyncConfig` 校验时报 `INVALID_CONFIG`）。
- **默认 allowlist（`DEFAULT_SAVE_REPO`）**：`https://github.com/Mr-J-D-J/Structure-1.git`（**公开存档仓，用户明确决定**；不属于 known-public）。`RemotePolicy.defaults()` / `SyncConfig` 默认 `allowedRemotes` 均为它；`pushBlockedRemotes=[]`、`allowPublicRemoteSync=false`。模组源码仓 `save-sync-mod` **不在**默认 allowlist 内（只在 `KNOWN_PUBLIC_REPOS` 保护列表中，`allowPublicRemoteSync` 仅作用于它）。
- **`KNOWN_PUBLIC_REPOS` 硬编码**：`{"https://github.com/Mr-J-D-J/save-sync-mod.git"}` 规范化后为 `https://github.com/mr-j-d-j/save-sync-mod`。它默认被安全闸拦截（`allowPublicRemoteSync=false` → `PUSH_BLOCKED_PUBLIC_REPO`，即使不在 allowlist 也如此）；显式 `allowPublicRemoteSync=true` 且加入 `managedRemotes` 时才按普通 allowlist 仓库处理（仍需在 `managedRemotes` 中，且不能被 `pushBlockedRemotes` 命中）。**不再存在“无论配置如何都禁写”的硬编码规则**（2026-12-29 lead 裁决）。
- `classify(fetchUrl, pushUrl)` 判定顺序（实现须一致）：
  1. fetch/push 任一为空或不可规范化 → `REMOTE_NOT_ALLOWED`；
  2. fetch 或 push 命中 `pushBlockedRemotes`（显式拒绝列表）→ `PUSH_BLOCKED_PUBLIC_REPO`（无论 `allowPublicRemoteSync`）；
  3. `!allowPublicRemoteSync` 且（fetch 或 push 命中 `KNOWN_PUBLIC_REPOS`）→ `PUSH_BLOCKED_PUBLIC_REPO`；
  4. fetch 或 push 不在 `allowedRemotes` → `REMOTE_NOT_ALLOWED`；
  5. 否则 `MANAGED`。
- `allowPublicRemoteSync=true` 只是解除 known-public 默认闸；`allowedRemotes` 仍是必要条件，`pushBlockedRemotes` 仍最高优先。
- 未配置 pushurl 时，`git remote get-url --push origin` 返回 fetch URL；core 以它作为 push 目标校验。配置了不同的 `remote.origin.pushurl` 而其未 allowlist 或命中禁写 → 不得 `MANAGED`（fetch 命中但 push 不合法 → `REMOTE_NOT_ALLOWED` 或若 push 命中禁写 → `PUSH_BLOCKED_PUBLIC_REPO`）。
- **始终校验实际 origin**：`SyncService` 每次联网/写操作前都在锁内重新读取实际 remote 并过 `RemotePolicy`（防止构造后 origin 被改）；不一致/不合法 → 对应 `REFUSED_NOT_MANAGED` / `REFUSED_PUSH_BLOCKED`。
- `SyncConfig.remote` 若非 null：规范化后必须等于实际 fetch URL，否则视为 `NOT_MANAGED`（防配置与仓不一致）。

### 2.4 `RemotePolicy` / `SaveScanner` / `SaveEntry` 公开签名

```java
package dev.savesync.core;

public final class RemotePolicy {
    /** 默认存档仓库（2026-12-29 用户决定为公开仓；默认 allowlist 唯一成员；不属于 KNOWN_PUBLIC_REPOS）。 */
    public static final String DEFAULT_SAVE_REPO = "https://github.com/Mr-J-D-J/Structure-1.git";
    /** 公开模组代码仓；known-public 保护列表成员（默认 allowlist 不含它）。 */
    public static final String DEFAULT_PUBLIC_MOD_REPO = "https://github.com/Mr-J-D-J/save-sync-mod.git";
    public static final List<String> KNOWN_PUBLIC_REPOS = List.of(DEFAULT_PUBLIC_MOD_REPO);

    public RemotePolicy(List<String> allowedRemotes, List<String> pushBlockedRemotes);              // allowPublicRemoteSync=false
    public RemotePolicy(List<String> allowedRemotes, List<String> pushBlockedRemotes, boolean allowPublicRemoteSync);
    public static RemotePolicy defaults();      // allowed=[DEFAULT_SAVE_REPO], pushBlocked=[], allowPublicRemoteSync=false
    public static String canonicalize(String rawUrl);   // null if unusable
    public static boolean sameRemote(String a, String b);
    public List<String> allowedRemotes();       // 规范化后的只读列表
    public List<String> pushBlockedRemotes();   // 规范化后的只读列表
    public boolean allowPublicRemoteSync();     // 默认 false
    public boolean isAllowed(String rawUrl);
    public boolean isKnownPublic(String rawUrl);
    public boolean isPushBlocked(String rawUrl);        // pushBlockedRemotes ∪ (!allowPublicRemoteSync ? KNOWN_PUBLIC_REPOS : ∅)
    public SaveKind classify(String fetchUrl, String pushUrl); // 无 .git 判断不在这里，由 SaveScanner 先行处理
}

public final class SaveEntry {
    public final Path saveDir;               // 绝对规范路径（不要求 realpath 存在）
    public final String displayName;         // saveDir.getFileName().toString()（可为中文）
    public final SaveKind kind;
    public final boolean managed;            // kind == MANAGED
    public final boolean pushAllowed;        // kind == MANAGED（等价，语义化）
    public final boolean hasGit;             // saveDir/.git 存在（目录或文件）
    public final String originUrl;           // 脱敏后的 fetch URL；可 null（缺失/不可读）
    public final String pushUrl;             // 脱敏后的 push URL；可 null
    public final String canonicalRemote;     // null if none/unparseable
    public final String canonicalPushRemote;
    public final String reason;              // 中文短说明（不带 token/密码）
    public final SyncErrorCode errorCode;    // 正常为 NONE；PROBE_ERROR 时给出
    public final String headCommit;          // 可 null：不要求扫描时探测；若填则为完整或短 SHA（建议 null，保持扫描快）
}

public final class SaveScanner {
    public SaveScanner(RemotePolicy policy);
    public SaveEntry inspect(Path saveDir);                // 单个存档，只读，永不抛（内部异常→PROBE_ERROR）
    public List<SaveEntry> scan(Path savesDir);            // 直接子目录（隐藏目录跳过），只读，排序稳定
    public List<SaveEntry> scanRoots(List<Path> savesRoots); // 多根 + 去重；不存在的根跳过
}
```

`SaveScanner` 只读铁律：不得写任何东西；不得对 `NO_GIT` 目录启动 git；对 `REMOTE_NOT_ALLOWED` 存档也只允许执行 `remote get-url`；不得 fetch / status / checkout / init。测试用 `DirectorySnapshot` 对比扫描前后文件树+`.git` mtime 可验证。

---

## 3. core 公开 API（`dev.savesync.core`）

> 以下所有类型 `public`。以字段 `public final` 为标准；允许另加 getter，但字段名不可变。

### 3.1 `SyncConfig`

```java
public final class SyncConfig {
    public final Path repo;                      // 存档根（绝对规范路径）
    public final String branch;                  // 默认 "main"；非空
    public final String remote;                  // 可 null：null=使用实际 origin；非 null 时必须与实际 fetch URL 规范化后相等
    public final List<String> allowedRemotes;    // 默认 [DEFAULT_SAVE_REPO] = [https://github.com/Mr-J-D-J/Structure-1.git]
    public final List<String> pushBlockedRemotes;// 默认 []（显式拒绝列表，始终阻止 pull/push/init）
    public final boolean allowPublicRemoteSync;  // 默认 false。false 时 known-public 仓库→PUSH_BLOCKED_PUBLIC_REPO；true 时按普通 allowlist 仓（仍受 pushBlockedRemotes 约束）
    public final String authUsername;            // 默认 "x-access-token"（GitHub fine-grained token 的 Basic 用户名可任意非空）
    public final Supplier<String> tokenSupplier; // 可 null（仅本地/file 远程测试）；联网 https 命令前取一次；不得记录/缓存到磁盘
    public final String authorName;              // 默认 "SaveSync"
    public final String authorEmail;             // 默认 "savesync@localhost"
    public final long chunkThresholdBytes;       // 默认 40 MiB = 41_943_040
    public final long chunkSizeBytes;            // 默认 20 MiB = 20_971_520
    public final long pushBatchBytes;            // 默认 512 MiB = 536_870_912
    public final int pushBatchMaxFiles;           // 默认 1500
    public final List<String> extraExcludeRules;// 追加排除模式（gitignore 风格，默认空）；不得命中 .sync-chunks
    public final int gitTimeoutSeconds;          // 默认 180；本地命令超时
    public final int fetchTimeoutSeconds;        // 默认 300
    public final int pushTimeoutSeconds;         // 默认 1800（每次单批 push）
    public final long lockWaitMillis;            // autoPush/pushPending 等待 session.lock 释放的上限，默认 10_000；startSync 不等待

    public static Builder builder(Path repo);
    public static SyncConfig defaults(Path repo); // builder(repo).build()

    public static final class Builder {
        public Builder branch(String branch);
        public Builder remote(String remote);                 // 可 null
        public Builder allowedRemotes(List<String> remotes);
        public Builder pushBlockedRemotes(List<String> remotes);
        public Builder allowPublicRemoteSync(boolean allow);
        public Builder authUsername(String username);
        public Builder tokenSupplier(Supplier<String> tokenSupplier);
        public Builder authorName(String name);
        public Builder authorEmail(String email);
        public Builder chunkThresholdBytes(long bytes);
        public Builder chunkSizeBytes(long bytes);
        public Builder pushBatchBytes(long bytes);
        public Builder pushBatchMaxFiles(int maxFiles);
        public Builder extraExcludeRules(List<String> rules);
        public Builder gitTimeoutSeconds(int seconds);
        public Builder fetchTimeoutSeconds(int seconds);
        public Builder pushTimeoutSeconds(int seconds);
        public Builder lockWaitMillis(long millis);
        public SyncConfig build();   // 校验：repo 非空；branch 非空；阈值 >0 且 chunkSize < chunkThreshold（建议）；非法抛 IllegalArgumentException
    }
}
```

- `allowedRemotes` 为空时：任何远程都不受管（安全默认）。`RemotePolicy.defaults()` 对应默认配置（allowed=[Structure-1 公开存档仓]、pushBlocked=[]、allowPublicRemoteSync=false；模组源码仓只在 known-public 保护列表）。`SyncService` 构造时用 `new RemotePolicy(config.allowedRemotes, config.pushBlockedRemotes, config.allowPublicRemoteSync)`（或缓存；配置变化时重建 `SyncService`）。
- 阈值常量建议公开：`SyncConfig.MIB`、`DEFAULT_CHUNK_THRESHOLD_BYTES` 等可加，不强制。
- `tokenSupplier.get()` 返回 `null`/空白 → 联网前失败 `AUTH_MISSING`（不得发网络请求）。异常从 supplier 抛出 → 包装 `AUTH_MISSING`，消息不得带 token。
- `extraExcludeRules` 与内建排除合并；若规则可能命中 `.sync-chunks` 或 `.git`，构造/首次使用时在 warnings 里报告并忽略该条（`.sync-chunks` 必须可跟踪）。实现可用 `git check-ignore` 验证或简单前缀判断。
- **TOML 映射由 mod 完成**；core 不读 TOML。

### 3.2 枚举

```java
public enum SyncState {
    UP_TO_DATE_CLEAN,   // prompt CASE 1 = demo CASE 3：local==remote && !dirty
    UP_TO_DATE_DIRTY,   // prompt CASE 2 = demo CASE 4：local==remote && dirty
    BEHIND_CLEAN,       // prompt CASE 3 = demo CASE 1：behind && !dirty
    BEHIND_DIRTY,       // prompt CASE 4 = demo CASE 2：behind && dirty && !matchesHistory
    AHEAD,              // local 领先 remote（可能同时 dirty；以 dirty 字段表示）
    DIVERGED,           // 分叉
    HISTORY_MATCH,      // prompt CASE OTHER：behind && dirty && matchesHistory
    ERROR               // 探测/操作失败（非正常状态）；errorCode 给出原因
}

public enum SyncOutcome {
    NO_OP,                 // 不需要动作（已最新/无变化）
    FAST_FORWARDED,        // BEHIND_CLEAN 已 ff 更新并 restore(overwrite=true)
    FORCE_MERGED,          // BEHIND_DIRTY + FORCE_MERGE：stash→reset→stash pop 成功
    OVERWRITTEN_LOCAL,     // 显式 OVERWRITE_LOCAL：丢弃本地未提交改动并对齐远端
    KEPT_LOCAL,            // 策略为保留本地：未改任何文件（含 HISTORY_MATCH 默认、ASK 之外的非破坏选择）
    NEEDS_CONFIRM,         // 需要用户选择；未改任何文件
    AHEAD_PUSHED,          // AHEAD 的遗留提交已全部补推成功
    AHEAD_PENDING,         // AHEAD 的遗留提交未能全部推送；本地未动，pendingCommits>0
    DIVERGED_REFUSED,      // 分叉：拒绝自动处理，未改任何文件
    REFUSED_NOT_MANAGED,   // 实际 origin 不在 allowlist / 不是受管仓：未执行任何 git 写操作
    REFUSED_PUSH_BLOCKED,  // 目标属于公开/禁写仓库：拒绝 push/init/commit
    BLOCKED_WORLD_OPEN,    // worldActive 或 session.lock 被占用：未执行任何写操作
    BUSY,                  // 同存档已有同步操作正在执行：未执行
    CANCELLED,             // 被 close()/interrupt 中止；调用方自行决定状态
    ERROR                  // 其他错误；见 errorCode
}

public enum DirtyDecision {
    ASK,             // 默认。UP_TO_DATE_DIRTY / BEHIND_DIRTY → NEEDS_CONFIRM（零改动）
    KEEP_LOCAL,      // 不拉取、不覆盖；保留本地工作区（允许进入世界，但提示可能后续 push 被拒）
    FORCE_MERGE,     // 仅 BEHIND_DIRTY：stash -u → reset --hard origin/branch → stash pop；冲突保留 stash + 报错
    OVERWRITE_LOCAL  // 明确丢弃本地未提交改动：reset --hard origin/branch + clean -fd + restoreLargeFiles(true)
}

public enum SyncErrorCode {
    NONE,
    NOT_A_REPOSITORY,        // 无 .git
    UNBORN_HEAD,             // 有 .git 无任何 commit（需 init）
    NOT_MANAGED,             // origin 不在 allowlist / 与 config.remote 不符
    PUSH_BLOCKED_PUBLIC_REPO,// known-public 或 pushBlocked 目标
    INVALID_CONFIG,
    GIT_NOT_FOUND,           // 无法启动 git
    GIT_FAILED,              // 本地 git 非零退出
    GIT_TIMEOUT,
    AUTH_MISSING,            // tokenSupplier 无值
    AUTH_FAILED,             // 401/403/认证失败（脱敏）
    FETCH_FAILED,            // fetch 失败（含网络）
    PUSH_FAILED,             // push 失败（非 non-ff 的其它原因）
    NON_FAST_FORWARD,        // push 被拒：远端有新提交（本地提交保留）
    DIVERGED,
    STASH_FAILED,
    STASH_CONFLICT,          // stash pop 冲突；stash 保留
    RESTORE_FAILED,
    CHUNK_FAILED,
    EXCLUDES_FAILED,         // .gitignore/.git/info/exclude 或 untrack 失败
    WORLD_OPEN,              // worldActive==true
    SESSION_LOCK_HELD,       // session.lock 探测失败/被占用
    BUSY,
    CANCELLED,
    SHUTDOWN,
    NOT_IMPLEMENTED,
    IO_ERROR,
    UNKNOWN
}
```

> `SyncState` 只表达“判定结果”；`ERROR` 时 `errorCode != NONE`。`HISTORY_MATCH` 优先于 `BEHIND_DIRTY`：`behind && dirty && matchesHistory` → `HISTORY_MATCH`；`behind && dirty && !matchesHistory` → `BEHIND_DIRTY`。`AHEAD` 判定先于 dirty 细分（ahead 时 state=AHEAD，dirty 字段另行表示）。`local==remote` 时优先 `UP_TO_DATE_*`。

### 3.3 DTO（`SyncStatus` / `SyncOptions` / `SyncResult` / `PushResult` / `InitResult` / `SyncException`）

```java
public final class SyncStatus {
    public final SyncState state;
    public final SyncErrorCode errorCode;      // NONE if ok
    public final String message;               // 中文可读摘要（脱敏）
    public final boolean managed;
    public final boolean pushBlocked;
    public final boolean dirty;
    public final List<String> largeDirty;      // 非 null，不可变
    public final String localHead;             // 可 null
    public final String remoteHead;            // 可 null（本地缓存的 origin/branch，不联网）
    public final String headTree;              // 可 null
    public final String worktreeTree;          // 可 null
    public final boolean behind;
    public final boolean ahead;
    public final boolean matchesHistory;
    public final boolean worldActive;          // 读取时该 service 的 worldActive
    public final boolean sessionLocked;        // 只读探测（不得长时间阻塞/创建文件？允许 read-only 检查；实现可为“未探测=false”）
    public boolean needsConfirmation() { return state == SyncState.UP_TO_DATE_DIRTY || state == SyncState.BEHIND_DIRTY; }
}

public final class SyncOptions {
    public static final SyncOptions DEFAULT;            // decision=ASK, force=false
    public final DirtyDecision dirtyDecision;           // 非 null，默认 ASK
    public final boolean force;                         // 快捷方式：仅当 dirtyDecision==ASK 时生效；见 §4.3
    public static SyncOptions defaults();               // 新对象（等价 DEFAULT）
    public static SyncOptions of(DirtyDecision decision);
    public static SyncOptions force();                  // dirtyDecision=ASK, force=true
}

public final class SyncResult {
    public final SyncState state;              // 本次判定出的状态（动作前）
    public final SyncOutcome outcome;
    public final SyncErrorCode errorCode;      // NONE 或具体错误
    public final String message;               // 中文摘要（脱敏）
    public final List<String> warnings;        // 非 null，不可变
    public final boolean managed;
    public final boolean pushBlocked;
    public final boolean dirty;
    public final List<String> largeDirty;      // 非 null
    public final String localHead;             // 可 null
    public final String remoteHead;            // 可 null
    public final String headTree;              // 可 null
    public final String worktreeTree;          // 可 null
    public final boolean behind;
    public final boolean ahead;
    public final boolean matchesHistory;
    public final boolean stashCreated;         // FORCE_MERGE 是否创建了 stash
    public final String stashMessage;          // 可 null（不是 token）
    public final int pendingCommits;           // 操作结束时 origin/branch..HEAD 未推提交数（未知/未联网=0）
    public final boolean enterWorldAllowed;    // 见 §4.4
    public final long elapsedMs;
    public boolean needsConfirmation() { return outcome == SyncOutcome.NEEDS_CONFIRM; }
}

public final class PushResult {
    public final boolean success;              // 全部已完成：无遗留/无失败
    public final boolean noChanges;            // 无新提交且无待补推（工作区与 HEAD 一致）；success 时可能为 true
    public final int pendingPushed;            // 本次先补推的遗留提交数
    public final int commitsCreated;           // 本次新建 commit 数
    public final int batchesPlanned;           // 本次计划新 commit 批次数（0 表示无新变化）
    public final int batchesPushed;            // 本次成功 push 的新批次数（含补推之外的）
    public final int pendingRemaining;         // 结束时 origin/branch..HEAD 未推提交数（尽力统计；失败时 >0）
    public final String localHead;             // 可 null
    public final String remoteHead;            // 可 null（结束时 origin/branch）
    public final SyncErrorCode errorCode;      // NONE if success
    public final String message;               // 中文摘要（脱敏）
    public final List<String> warnings;
    public final long elapsedMs;
}

public final class InitResult {
    public final boolean success;
    public final boolean alreadyInitialized;   // 已有 HEAD：本次只做 exclude/untrack 卫生，不自动 commit/push
    public final int commitsCreated;
    public final int commitsPushed;
    public final int pendingRemaining;
    public final String message;
    public final List<String> warnings;
    public final SyncErrorCode errorCode;
    public final long elapsedMs;
}

public final class SyncException extends RuntimeException {
    public final SyncErrorCode code;
    public SyncException(SyncErrorCode code, String message);
    public SyncException(SyncErrorCode code, String message, Throwable cause);
    // getMessage() 必须已脱敏：不得含 token / Authorization / Basic header / 完整 env 值
}
```

补充约定：
- `SyncStatus`/`SyncResult` 中所有可空字符串字段用 `null` 表示未知/不适用，不用空串；`largeDirty`、`warnings` 永不为 null。
- 错误消息中的 git stderr 必须脱敏（见 §6.3），截断到合理长度（建议 ≤ 2000 字符）再返回，避免把整段含 header 的输出带出。
- `PushResult.success`：`errorCode==NONE && pendingRemaining==0`。若 `pendingRemaining` 无法统计（例如 fetch 都没通），失败时填 ≥1 或按已知待推数，不得填 0 假装成功。

### 3.4 `SyncService`

```java
public final class SyncService {
    public SyncService(SyncConfig config);                 // 不联网、不写文件；仅保存配置
    public SyncConfig config();
    public Path repo();

    /** 设置“该存档所在世界当前是否打开”。mod 在进入世界前/退出后调用；一般单存档单实例。
     *  true 时所有 mutating 方法（startSync/autoPush/pushPending/initManagedSave）立即拒绝，不做任何写操作。
     *  默认 false。 */
    public void setWorldActive(boolean active);
    public boolean isWorldActive();

    /** 只读本地探测：不联网、不改文件、不拿写锁（可随时调用，含 UI 线程但建议仍后台）。 */
    public SyncStatus status();

    /** 启动同步：校验受管+安全 → 可选 fetch → restore 缺失大文件 → 计算状态 → 按 options 执行。
     *  阻塞；必须后台线程调用；每次调用拿每存档互斥锁（tryLock，拿不到→outcome=BUSY/errorCode=BUSY）。 */
    public SyncResult startSync(SyncOptions options);

    /** 退出世界后的自动收尾：校验受管/禁写/worldActive=false/session.lock → 补推 → 分片 → 分批 commit+push。
     *  阻塞；不抛预期异常（以 PushResult 表达）。 */
    public PushResult autoPush();

    /** 只补推遗留提交（rev-list --reverse origin/branch..HEAD，逐提交 <sha>:refs/heads/<branch>）。
     *  返回成功推送的提交数；失败抛 SyncException（code=PUSH_FAILED/NON_FAST_FORWARD/AUTH_FAILED…）。
     *  阻塞；校验受管/禁写/worldActive=false/session.lock。 */
    public int pushPending();

    /** 显式初始化（§5.3）：仅 .git 存在且受管可写；不自动调用。阻塞。 */
    public InitResult initManagedSave();

    /** 关闭/取消：置 closed，中断正在执行的线程并销毁 git 子进程（≤2s 尽力而为）；后续调用立即返回 ERROR/SHUTDOWN 或抛 SyncException(SHUTDOWN)。
     *  幂等。mod 在客户端停止时调用。 */
    public void close();
    public boolean isClosed();
}
```

行为规范：

- **`SyncService` 构造不校验文件系统**（可在扫描后对任意路径构造，但操作时会返回 `REFUSED_NOT_MANAGED`/`NOT_A_REPOSITORY` 等）。构造不联网、不创建目录。
- **每存档互斥**：以 `repo.toRealPath()`（失败退 normalize+absolute）为 key 的进程内锁（静态 `ConcurrentHashMap<Path, ReentrantLock>`，公平锁）；`startSync`/`autoPush`/`pushPending`/`initManagedSave` 用 `tryLock`，拿不到立即返回 BUSY（不排队等待；mod UI 显示“同步进行中”）。`close()` 不等待锁。
- **每次 mutating 调用的卫兵顺序**（顺序固定，写进测试）：
  1. `closed` → `SHUTDOWN`；
  2. 每存档 `tryLock` → 失败 `BUSY`；
  3. 实际 repo 存在、`.git` 存在 → 否则 `NOT_A_REPOSITORY`；
  4. 重新读实际 fetch/push URL（`git remote get-url --all origin` / `--push origin`）并过 `RemotePolicy.classify(fetch, push)`：`PUSH_BLOCKED_PUBLIC_REPO` → `REFUSED_PUSH_BLOCKED` / `errorCode=PUSH_BLOCKED_PUBLIC_REPO`（默认 `allowPublicRemoteSync=false` 时包括 known-public 公开仓；`pushBlockedRemotes` 命中始终如此）；`REMOTE_NOT_ALLOWED` 或 `config.remote!=null` 且不等 → `REFUSED_NOT_MANAGED` / `NOT_MANAGED`。**对 `autoPush`/`pushPending`/`initManagedSave` 而言 push 被禁即拒绝；对 `startSync` 而言 fetch 或 push 任一被禁即拒绝（默认不允许把公开仓当存档仓同步；`allowPublicRemoteSync=true` 显式放开后按普通仓处理）**；
  5. `worldActive==true` → `BLOCKED_WORLD_OPEN` / `WORLD_OPEN`（对所有 mutating；`status()` 不受限）；
  6. `session.lock` 探测：`startSync` 立即探测，被占 → `BLOCKED_WORLD_OPEN` / `SESSION_LOCK_HELD`；`autoPush`/`pushPending`/`initManagedSave` 在 `lockWaitMillis` 内轮询（200ms 间隔）直到可独占或超时 → 超时返回 `SESSION_LOCK_HELD`。探测方式：`FileChannel.open(<repo>/session.lock, CREATE, WRITE)` + `tryLock()`，拿到后立即 release/close；捕获 `OverlappingFileLockException` 或 `tryLock()==null` 视为被占。若 `session.lock` 不存在，探测会创建一个 0 字节占位文件（无害；MC 自己会写；被排除规则忽略）。**不要把 `session.lock` 当普通文件 restore/删除**。`status()` 可不做写探测（字段 `sessionLocked` 可保守填 false 或只检查 `worldActive`）。
  7. 进入业务逻辑。
  - 卫兵失败时 **不得** fetch、不得 restore、不得写任何文件（第 6 步创建的 0 字节 session.lock 除外）。
- **`status()`**：不拿写锁、不联网；若 repo/.git 不存在 → `ERROR` + `NOT_A_REPOSITORY`；若实际 origin 不合法 → `state=ERROR, errorCode=NOT_MANAGED 或 PUSH_BLOCKED_PUBLIC_REPO, managed/pushBlocked 如实`；若 UNBORN → `ERROR/UNBORN_HEAD`；否则计算状态（`origin/<branch>` 不存在 → `ERROR` + `FETCH_FAILED` 或 `UNBORN_HEAD`，按实现选一并写 CORE-NOTES；建议 `UNBORN_HEAD` 仅当 HEAD 无 commit，`origin/<branch>` 缺失但本地有 HEAD → `ERROR/FETCH_FAILED` message “尚未 fetch 或远端无分支”）。`status()` 绝不恢复大文件、绝不写 `.git/info/exclude`。
  - 注意：`status()` 计算 `worktreeTree` 需要临时 index，会在 `.git/` 下短暂创建 `sync-demo-index-*` 临时文件并删除，**不改工作区/真实 index**；这是允许的（扫描器 SaveScanner 则不调用 status）。
- **`startSync` 步骤**（在卫兵之后，持锁执行；设 `deadline` 时注意超时）：
  1. `fetch --prune origin <branch>`（网络、非交互、超时 `fetchTimeoutSeconds`；认证失败/网络失败 → `state=ERROR, errorCode=FETCH_FAILED/AUTH_FAILED`，零工作区改动；**不得**在 fetch 失败时 reset 或 commit）；
  2. `restoreLargeFiles(false)`：按本地 manifest 还原缺失的大文件（只补缺失；已有但不同 → 保留为 `largeDirty`）；确保 manifest 路径加入 `.git/info/exclude`；失败 → `ERROR/RESTORE_FAILED`；
  3. 计算 `localHead, remoteHead, headTree, worktreeTree, largeDirty, dirty, behind, ahead, matchesHistory`；`dirty = (worktreeTree != headTree) || !largeDirty.isEmpty()`；`matchesHistory = localHistoryTrees().contains(worktreeTree) && largeDirty.isEmpty()`；`behind = localHead != remoteHead && isAncestor(localHead, remoteHead)`；`ahead = localHead != remoteHead && isAncestor(remoteHead, localHead)`；若 `localHead==remoteHead` 则 behind=ahead=false。若 `remoteHead` 不存在 → `ERROR/FETCH_FAILED`（或 UNBORN 视实现，见 CORE-NOTES）。
  4. 状态分类与动作严格按 §4.3 表。
  5. 任何失败：已发生的文件改动（如 ff 后 restore 失败）如实报告 `ERROR` + 具体 errorCode，不假装回滚；`message` 写清当前 HEAD/状态。
- **`autoPush` 步骤**（持锁，卫兵已过；**先尝试补推遗留，再做新提交**）：
  1. `pending = rev-list --reverse origin/<branch>..HEAD`（若 `origin/<branch>` 不存在，给出 `ERROR/FETCH_FAILED` 或 `UNBORN_HEAD`，不推送）；
  2. 对每个 pending：`push --progress origin <sha>:refs/heads/<branch>`（超时 `pushTimeoutSeconds`）；失败 → 立即停，返回 `PushResult{success=false, pendingPushed=i, commitsCreated=0, pendingRemaining=pending.size-i, errorCode=classifyPush(stderr), message}`；**不得**继续 commit/重置；成功则累计 `pendingPushed`。
  3. `ensureManagedExcludes()` + `chunker.syncLargeFiles()`：写 `.gitignore` 受管标记块、`.git/info/exclude` 标记块、untrack 已跟踪的受管排除路径（`git rm --cached`，保留工作区文件并记录 warnings）、大文件分片/manifest/exclude/untrack/prune；失败 → `PushResult{success=false, errorCode=CHUNK_FAILED/EXCLUDES_FAILED, pendingRemaining=…}`（可能已有 pending 被推）。注意 `.sync-chunks/` 必须保持可跟踪（不被排除）。
  4. `worktreeTree` vs `HEAD^{tree}`：相等 → `PushResult{success=true, noChanges=true, pendingPushed=pendingPushed, commitsCreated=0, pendingRemaining=0, errorCode=NONE}`；
  5. 否则 `ensureIdentity`（仅当 repo 未配置 user.name/email 时 `git config --local` 写入 config.authorName/authorEmail）→ `listUncommittedChanges()`（`git -c status.renames=false status --porcelain=v1 -z --untracked-files=all`；按 path 排序；`!!` 跳过；删除 0 字节）→ `planBatches(changes, pushBatchBytes, pushBatchMaxFiles)`（贪心；超限单文件独占一批并 warning）→ 逐批：
     a. `git add -A --pathspec-from-file=- --pathspec-file-nul`（UTF-8 + NUL 的 stdin）；
     b. `git diff --cached --quiet`：0 → 跳过该批；
     c. `git commit -m "Auto sync batch i/N <UTC>"`（UTF-8；author 由 ensureIdentity 保证）；
     d. 记录 commitsCreated；`git push --progress origin <branch>`（或 `HEAD:refs/heads/<branch>`，同一语义；用 `branch` 名需保证当前 HEAD 即该 branch，core 应校验或直接用 `HEAD:refs/heads/<branch>` safer）；
     e. push 失败 → 停止后续批次；返回 `success=false, commitsCreated, batchesPushed, pendingRemaining=rev-list 计数, errorCode=classifyPush`；已创建 commit 保留；剩余未提交变化仍在工作区；`message` 提示可 `retry`；
     成功 → 下一批。批间可响应中断/close（每批开始前检查）。
  6. 全部成功 → `success=true, pendingRemaining=0, commitsCreated=总批数?`（注意：commitsCreated = 新建提交数，包括无变化跳过的批不计），`errorCode=NONE`。
  - `autoPush` **不 fetch**；远端要是已有新提交，push 会被判 `NON_FAST_FORWARD`（stderr 匹配 `non-fast-forward|fetch first|rejected|\[rejected\]` 等），本地 commit 保留。**绝不** `--force` push。
  - `pushPending()` 卫兵/锁同 autoPush；`lockWaitMillis` 轮询；只做上面的 1、2 步，返回成功推送数；失败 `throw SyncException(code, …)`；成功后 `pendingRemaining=0`。
- **`initManagedSave()`**：见 §5.3。
- 取消：若线程被 interrupt 或 `close()` 触发，`GitClient` 必须 `destroyForcibly` 子进程并把 interrupt 状态恢复/传递；mutating 方法返回 `outcome=CANCELLED`/`errorCode=CANCELLED`（或 `SHUTDOWN`）或 `PushResult.success=false, errorCode=CANCELLED`，不得把未完成动作说成成功。

### 3.5 异常约定

- `startSync`、`autoPush`、`status`、`initManagedSave`：**预期失败用返回值表达**（`ERROR` / `success=false`），不向 mod 抛异常；仅 `IllegalArgumentException`（配置非法）等编程错误可抛。
- `pushPending()`：返回 int；失败抛 `SyncException`（`code` 明确；`getMessage()` 已脱敏）。
- `SyncException` 也必须被 core 内部用于 Git 失败；`GitError` 若保留应继承 `SyncException` 或仅在 core 内部使用（不暴露给 mod）。
- 绝不在异常/消息中包含 token、`AUTHORIZATION`、`GIT_CONFIG_VALUE_0`、完整 env、remote userinfo 密码。统一经 `Log.sanitize()`/脱敏函数处理。

### 3.6 core 内部/测试可用类（名字供参考，非 mod 契约）

`GitClient`、`GitResult`、`LargeFileChunker`、`PushBatcher`、`SyncEngine`、`ManagedExcludes`、`SaveLock`、`Log`、`Json`、`Change`。core-dev 可在 `docs/CORE-NOTES.md` 记录实际签名；test-dev 可依赖这些做独立验收（若签名变化以 CORE-NOTES 为准）。**mod 只 import**：`SyncService, SyncConfig, SyncOptions, DirtyDecision, SyncState, SyncOutcome, SyncErrorCode, SyncStatus, SyncResult, PushResult, InitResult, SyncException, RemotePolicy, SaveScanner, SaveEntry, SaveKind`。

---

## 4. 状态机与安全策略（权威语义）

### 4.1 稳定语义名 vs prompt 4.2 vs demo（编号冲突说明）

prompt 4.2 的分支描述与 demo `SyncEngine`/README 的 CASE 编号**不同**：

| 稳定语义名（代码枚举） | prompt 4.2 编号 | demo README / SyncEngine 编号 | 定义 |
|---|---|---|---|
| `UP_TO_DATE_CLEAN` | **CASE 1** | CASE 3 (`same_commit_clean`) | `local==remote && !dirty` |
| `UP_TO_DATE_DIRTY` | **CASE 2** | CASE 4 (`same_commit_dirty`) | `local==remote && dirty` |
| `BEHIND_CLEAN` | **CASE 3** | CASE 1 (`behind_clean`) | `behind && !dirty` |
| `BEHIND_DIRTY` | **CASE 4** | CASE 2 (`behind_dirty_unknown`) | `behind && dirty && !matchesHistory` |
| `HISTORY_MATCH` | CASE OTHER（behind+dirty+matches_history） | `other` | `behind && dirty && matchesHistory` |
| `AHEAD` | CASE OTHER (ahead) | `other` | `ahead`（dirty 可为 true） |
| `DIVERGED` | CASE OTHER (diverged) | `other` | 非 ahead/behind 且 local≠remote |

**文档/UI/测试中引用 CASE 时一律标注是 prompt 4.2 还是 demo**；代码、枚举、日志、issue 只用语义名。本文默认 “CASE N” 指 prompt 4.2。test-dev 的验收矩阵按 prompt 编号：`CASE 1 → UP_TO_DATE_CLEAN`、`CASE 2 → UP_TO_DATE_DIRTY`、`CASE 3 → BEHIND_CLEAN`、`CASE 4 → BEHIND_DIRTY`。

### 4.2 计算的精确定义

```text
fetch --prune origin <branch>
restoreLargeFiles(overwrite=false)              # 只补缺失大文件；不改已存在且不同的大文件
localHead  = rev-parse HEAD
remoteHead = rev-parse origin/<branch>
headTree   = rev-parse HEAD^{tree}
worktreeTree = computeWorktreeTree()            # 临时 GIT_INDEX_FILE；read-tree HEAD；add -A -- .；write-tree
largeDirty = findDirtyLargeFiles()              # manifest 路径存在但 sha256/大小与 manifest 不同
dirty = (worktreeTree != headTree) || !largeDirty.isEmpty()
behind = localHead != remoteHead && isAncestor(localHead, remoteHead)
ahead  = localHead != remoteHead && isAncestor(remoteHead, localHead)
matchesHistory = localHistoryTrees().contains(worktreeTree) && largeDirty.isEmpty()
```

注意 `computeWorktreeTree` 用的临时 index 必须放在 `.git/` 内并清理（`.lock` 一并删）；`git add -A` 遵守 `.gitignore` 与 `.git/info/exclude`，所以被排除的 `voxy/`、`session.lock`、大文件原文件不会让工作区变 dirty。`restoreLargeFiles` 在大文件缺失时会写工作区（补缺失），故 `startSync` 必须已通过世界未打开+锁探测卫兵。

### 4.3 动作决策表（`startSync(options)`）

有效决策：
```text
effective = options.dirtyDecision != ASK ? options.dirtyDecision
          : (options.force ? (state == BEHIND_DIRTY ? FORCE_MERGE : state == UP_TO_DATE_DIRTY ? OVERWRITE_LOCAL : ASK)
                           : ASK)
```
（`force=true` 在 `HISTORY_MATCH`、`AHEAD`、`DIVERGED` 上**不产生任何强制动作**。）

| 状态 | `ASK, force=false`（默认） | `ASK, force=true` | `KEEP_LOCAL` | `FORCE_MERGE` | `OVERWRITE_LOCAL` |
|---|---|---|---|---|---|
| `UP_TO_DATE_CLEAN` | `NO_OP`；无改动；允许进入 | 同左 | 同左 | 同左 | 同左 |
| `UP_TO_DATE_DIRTY`（prompt CASE 2） | **`NEEDS_CONFIRM`**；零改动；`enterWorldAllowed=false` | `OVERWRITTEN_LOCAL`（明确丢弃本地未提交改动，见下） | `KEPT_LOCAL`；零改动；允许进入（warning） | `KEPT_LOCAL`（无远端差异可合并，不做破坏动作；warning） | `OVERWRITTEN_LOCAL` |
| `BEHIND_CLEAN`（prompt CASE 3） | `FAST_FORWARDED`；`merge --ff-only origin/branch` → `restoreLargeFiles(true)` | 同左 | 同左（干净工作区无本地改动可保留，自动安全快进） | 同左 | 同左 |
| `BEHIND_DIRTY`（prompt CASE 4） | **`NEEDS_CONFIRM`**；零改动；`enterWorldAllowed=false` | `FORCE_MERGED`（stash→reset→pop；冲突→`ERROR/STASH_CONFLICT`，stash 保留，`enterWorldAllowed=false`） | `KEPT_LOCAL`；零改动；允许进入（warning：远端有更新，直接玩可能导致之后 push 被拒，建议退出后手动处理） | `FORCE_MERGED`（同上；冲突保留 stash） | `OVERWRITTEN_LOCAL`（明确丢弃本地全部未提交改动；warning 必须写明） |
| `HISTORY_MATCH` | `KEPT_LOCAL`；零改动；warning；允许进入（`enterWorldAllowed=true`，自动流程**不**升级为确认弹窗，符合 prompt“跳过并提示”） | `KEPT_LOCAL`（force 不强制） | `KEPT_LOCAL` | `FORCE_MERGED`（用户显式要求时允许：stash→reset→pop；仅当显式 decision=FORCE_MERGE） | `OVERWRITTEN_LOCAL`（仅显式） |
| `AHEAD` | 尝试补推遗留提交：成功→`AHEAD_PUSHED`，失败→`AHEAD_PENDING`；**永不 reset/覆盖本地提交** | 同左 | 同左 | 同左 | 同左（任何 decision 都不丢弃 ahead 的本地提交；如实现选择把显式 OVERWRITE 视为“用户要求与远端对齐”，也必须先拒绝并返回 `AHEAD_PENDING`/warning；**MVP：一律不 reset ahead**） |
| `DIVERGED` | `DIVERGED_REFUSED`；零改动；`errorCode=DIVERGED`；`enterWorldAllowed=false` | 同左 | 同左 | 同左 | 同左（MVP 不支持自动处理，全部拒绝） |
| `ERROR`（探测失败） | `ERROR` + 具体 errorCode；零改动；`enterWorldAllowed=false` | 同左 | 同左 | 同左 | 同左 |

动作细则：

- **`FAST_FORWARDED`**：`git merge --ff-only origin/<branch>`；成功后 `restoreLargeFiles(overwrite=true)`（远端新 manifest 覆盖本地大文件）；再 `pruneUnreferencedChunks` 可选（不要求）。结果 `state=BEHIND_CLEAN`（动作前状态），`errorCode=NONE`，`enterWorldAllowed=true`。注意 ff 前 `restoreLargeFiles(false)` 已补缺失；ff 后覆盖。
- **`FORCE_MERGED`**（仅 `BEHIND_DIRTY` / 显式 `HISTORY_MATCH`）：
  1. `stash push --include-untracked -m "save-sync-auto-stash-<UTC>"`；失败 → `ERROR/STASH_FAILED`（未 reset，零文件改动；若 stash 已创建但命令异常，报告实际状态）。成功判断：退出码 0；输出含 `No local changes to save` → `stashCreated=false`（继续 reset 也无所谓，本地无 tracked 改动；但 largeDirty 可能仍在）。
  2. `git reset --hard origin/<branch>`；失败 → `ERROR`（stash 保留；message 指明 stash）。
  3. 若 `stashCreated`：`git stash pop`；非 0 → **`ERROR/STASH_CONFLICT`**，`stashCreated=true`，`stashMessage` 保留，**不得 `stash drop`/`stash clear`**；`message` 提示“本地改动已保留在 git stash（stash@{0}），请手动处理”；`enterWorldAllowed=false`。pop 成功继续。
  4. `restoreLargeFiles(false)`（只补缺失；本地已修改的大文件保留 → 后续 `largeDirty` 仍 true，这是设计：大文件无冲突合并能力）。
  5. 结果 `outcome=FORCE_MERGED`；若 restore 失败 → `ERROR/RESTORE_FAILED`（reset/pop 已完成，如实报告）；`enterWorldAllowed` 仅在完全成功时为 true。注意：`FORCE_MERGED` 成功但 `largeDirty` 仍可能存在（本地修改的超阈值大文件未被 stash，保留）；不是错误，warning 说明“本地大文件已保留，将在退出时重新分片上传”。
- **`OVERWRITTEN_LOCAL`**（`UP_TO_DATE_DIRTY` 或 `BEHIND_DIRTY` 显式选择）：
  - 顺序：`git reset --hard origin/<branch>` → `git clean -fd`（**不得 `-x`**，保留 ignored 文件如原大文件/`.sync-chunks` 里被 ignore 的？`.sync-chunks` 被跟踪，reset 会恢复；未被跟踪的新对象被 clean 掉属预期）→ `restoreLargeFiles(overwrite=true)`（丢弃本地大文件修改，按远端 manifest 覆盖；远端无 manifest 的本地大文件原文件若被 ignore 会留下但不会上传——warning 说明？按 demo `clean -fd` 不删 ignored；可保留。若该文件与远端无关，后续 `syncLargeFiles` 会把它当新大文件分片上传；可接受。更严格可显式删除 `.sync-chunks` 中未跟踪对象后 prune；不强制）。
  - 结果 `outcome=OVERWRITTEN_LOCAL, errorCode=NONE`；任何一步失败 → `ERROR/<code>`，如实报告。`enterWorldAllowed` 仅完全成功为 true。
  - 警告：这是**唯一**允许丢弃本地未提交改动的路径，必须由用户明确选择（UI 二次确认文案）或显式 `--overwrite` 命令参数；配置里 `overwrite_local` 必须被日志/UI 明示为危险。
- **`AHEAD`**：
  - 先执行 `pushPending` 逻辑（逐提交推送）；成功 → `AHEAD_PUSHED`，`pendingCommits=0`，warning 可选；失败 → `AHEAD_PENDING`，`errorCode=PUSH_FAILED/NON_FAST_FORWARD/AUTH_FAILED/…`，`pendingCommits` 剩余；`enterWorldAllowed=true`（本地最新，允许进入；warning 提示 push 未完成、退出后会再试/可 retry）。**`state` 仍为 `AHEAD`（动作前判定）**。
  - `AHEAD` 且 dirty：仍先补推；补推成功后本地仍 AHEAD（有未提交改动）；允许进入。
  - 不执行 fetch 后 reset；若 fetch 后判定为 `DIVERGED`，走 DIVERGED 分支。
- **`HISTORY_MATCH` 默认**：`KEPT_LOCAL`，warning 说明“工作区恰好等于本地某个历史提交、且本地落后远端；未自动修改。直接进入后 push 可能被拒；建议退出后用 `/savesync pull --overwrite` 或手动处理后同步”；`errorCode=NONE`，`enterWorldAllowed=true`。
- **`DIVERGED_REFUSED`**：`errorCode=DIVERGED`，`enterWorldAllowed=false`；message 提示“本地与远端已分叉，禁止自动重置；请在退出世界后手动 git 处理（或备份本地存档后重建）”。mod 可在 UI 中给“仍要进入（不同步，不推荐）”的显式选项；core 永不自动放行。
- **`NEEDS_CONFIRM`**：`enterWorldAllowed=false`；message 说明状态与可选动作。mod 弹确认界面，用户选择后再次调用 `startSync`（带 `DirtyDecision`）；重新 fetch 重算状态是预期行为（更安全、防确认期间远端变化）。用户取消 → mod 阻止打开世界（或仅在用户明确选择“保留本地并进入”时走 `KEEP_LOCAL`）。
- **`REFUSED_*` / `BLOCKED_WORLD_OPEN` / `BUSY`**：`enterWorldAllowed=false`；`errorCode` 对应。
- `enterWorldAllowed` 汇总：`true` 仅当 `outcome ∈ {NO_OP, FAST_FORWARDED, FORCE_MERGED, OVERWRITTEN_LOCAL, KEPT_LOCAL, AHEAD_PUSHED, AHEAD_PENDING}`；其余（`NEEDS_CONFIRM, DIVERGED_REFUSED, REFUSED_*, BLOCKED_WORLD_OPEN, BUSY, CANCELLED, ERROR`）为 `false`。`HISTORY_MATCH` 默认 `KEPT_LOCAL`→true。

### 4.4 自动流程 vs 手动 `/savesync pull`

- 自动打开世界前：mod 先 `startSync(DEFAULT)`（`ASK`）。`UP_TO_DATE_CLEAN` / `BEHIND_CLEAN` 自动完成并进入；`NEEDS_CONFIRM` 弹确认；`HISTORY_MATCH` 提示 warning 并进入；`AHEAD` 自动尝试补推；`DIVERGED`/`ERROR` 阻止进入（给错误说明与“不同步强制进入”的显式选项——该选项由 mod 控制，core 只保证不自动放行）。
- 手动 `/savesync pull <save>`：默认等价 `startSync(DEFAULT)`；`--merge` → `DirtyDecision.FORCE_MERGE`；`--overwrite` → `DirtyDecision.OVERWRITE_LOCAL`；`--keep-local` → `KEEP_LOCAL`。当前世界打开时对当前存档调用 → `BLOCKED_WORLD_OPEN`；对其它存档允许（安全性由 session.lock 探测 + allowlist 再校验保证）。
- 手动 `/savesync push <save>` / `retry`：`autoPush()`/`pushPending()`；当前世界打开时→拒绝；世界关闭时允许。

---

## 5. 推送、分片、排除与 init

### 5.1 大文件分片（沿用 demo，不允许改语义）

- 阈值：`chunkThresholdBytes` 默认 40 MiB（`41_943_040`）；单块 `chunkSizeBytes` 默认 20 MiB（`20_971_520`）。
- 目录：`<repo>/.sync-chunks/objects/<chunk_sha256>`（内容寻址，已存在不重写）；`<repo>/.sync-chunks/manifests/<id>.json`，`id = sha256(relPath UTF-8)` 前 16 位 hex；JSON 字段：`version=1, id, original_path, size, sha256, chunk_size, chunks[]`（按顺序）。
- 原始大文件保留在工作区供游戏读取；通过 `.git/info/exclude` 追加 `/相对路径` 排除；若曾被跟踪 `git rm --cached`。`worktreeTree` 不含它；`largeDirty` 单独判断。
- `syncLargeFiles()`（结束阶段）：**先**清理“被受管排除规则命中”的历史 manifest（例如旧版本错误生成的 `voxy/...` manifest）：删除其 manifest 文件并记录 warning，**不得**为该路径做分片/还原；其已存在的旧分片对象在 prune 阶段会因不再被引用而清除（或不影响正确性，但不得新增）。然后删除已删除/缩小到阈值以下的 manifest 并解除 exclude；扫描所有非 `.git`、`.sync-chunks`、`__pycache__`、`build` 且**不命中受管排除规则（含 extra）**的常规文件（`>= 阈值`）；**受管排除目录内（尤其 `voxy/`）的大文件一律跳过：不读、不切块、不写 `.sync-chunks/objects`、不写 manifest、不写 exclude**；已有 manifest 且整文件 sha256 匹配且分片对象存在 → 只确保 exclude/untrack；否则重新分片、写 manifest、exclude、untrack；清理未被任何 manifest 引用的旧分片对象（`pruneUnreferencedChunks`）。`.sync-chunks` 自身必须被跟踪（放 `!.sync-chunks/` 之类保护，禁止被内建/extra 排除命中）。**默认无任何开关可让 `voxy/` 进入分片**；仅当显式非默认测试开关 `includeExcludedLargeFilesForTests=true`（仅测试构造 `SyncConfig` 用，不暴露为 TOML 生产开关）时才允许把排除路径纳入分片，且必须写 warning；默认与生产配置恒为 false。
- `restoreLargeFiles(overwrite)`：遍历 manifest，确保路径被 exclude；文件缺失 → 按 chunks 拼接、逐块校验 sha256、整文件大小+sha256 校验、写临时文件后原子替换；存在且匹配 → 跳过；存在但不匹配且 `overwrite=false` → 保留本地（成为 `largeDirty`）；`overwrite=true` → 覆盖还原。**`restoreLargeFiles` 不得还原被受管排除规则命中的路径**（manifest 理论上不该有；防御：若 manifest.original_path 命中排除规则，忽略并 warning；考虑 voxy 历史 manifest 迁移）。
- 分片/还原不得把 token 写进 manifest 或日志；日志只记录路径/哈希/大小。
- 验收数字（**测试路径改为非排除路径**）：把 `E:\save-sync-save-copy\联机\voxy\2aa037cca4bfa663215bfbe4cb97d4e4\storage\000323.sst`（67,762,129 B（64.62 MiB）；原 64,762,129 为笔误，按实际文件更正；SHA-256 不变 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`）**复制/改放到非排除路径**（如测试仓的 `region/big-test.sst` 或 `bigfiles/000323.sst`；或用 `E:\save-sync-large-test`）→ 4 片（20+20+20+4.62 MiB）、整文件 SHA-256 一致、远端 HEAD 最大 blob ≤ 20 MiB、原文件不被跟踪、删除后能还原同 SHA。**另测**：把同名大文件放在 `voxy/...` 下运行完整 `autoPush`/`init` → `voxy/` 零上传、`.sync-chunks/objects` 中零 voxy 分片、`.sync-chunks/manifests` 中零 voxy manifest、`git ls-files` 无 voxy 路径；工作区 `voxy/` 文件原样保留。不得通过“关闭 voxy 排除”来做 4.5 验收（排除规则不可被配置删除）。

### 5.2 排除规则（内建，不可被配置删除；可追加 extra）

- 内建（`.gitignore` 受管标记块 + `.git/info/exclude` 受管标记块 + core 内部判定共用同一份规则常量 `ManagedExcludes`）：
  ```gitignore
  voxy/
  session.lock
  logs/
  crash-reports/
  *.tmp
  *.log
  *.bak
  level.dat_old
  ```
  可选内建：`mfix_stronghold_cache_v2.nbt`？**不默认排除**（prompt 只是“可选”）；放 `extraExcludeRules` 示例，不默认。`.DS_Store`、`Thumbs.db` 可内建追加（安全，不会影响存档核心）；建议内建加上。
- 标记块（`ManagedExcludes`）：
  ```
  # >>> SaveSync managed >>>
  <rules>
  # <<< SaveSync managed <<<
  ```
  写入 `.gitignore`（若不存在则创建；保留用户内容；幂等；追加在末尾）和 `.git/info/exclude`。`.gitignore` 会被提交（共享规则）；`.git/info/exclude` 仅本地。
- `ensureManagedExcludes()`（`autoPush`/`init` 开头调用；`startSync` 不调用，避免确认前改文件——但 `startSync` 计算 `worktreeTree` 时若 `.gitignore` 缺失，被忽略文件会被 git add -A 计入 + `add -A` 遵守 exclude 文件：`.git/info/exclude` 里也要有规则，否则 `voxy` 会被算进 worktree tree，让 `dirty` 误判。**因此 `startSync` 在 fetch 前也必须在 `.git/info/exclude` 中确保受管规则存在**（这是本地 git 元数据、不碰工作区/isolation；不会使工作区 dirty）。`startSync` 只写 `.git/info/exclude` 标记块，不改 `.gitignore`。若 `.git/info/exclude` 写入失败 → `ERROR/EXCLUDES_FAILED`。这一条修正 demo 依赖 `.gitignore` 的做法，确保首次扫描到受管仓、尚无 `.gitignore` 时 `voxy/` 不被误判 dirty/提交。)
- 已跟踪的受管排除路径（“已有 git 仓误跟踪”）：`git ls-files -z -ci --exclude-standard`（或在 Java 里按规则匹配 `git ls-files -z`）列出；逐一 `git rm --cached --ignore-unmatch -- <path>`（**保留工作区文件**；`voxy/` 用 `-r` 或列全文件逐文件即可）；记录 `warnings` 与日志（数量 + 示例路径）。在 `autoPush` 提交时这些删除会进入新 commit（从 HEAD 移除），从此不再上传。`initManagedSave`（已有 HEAD 时）也执行。若 `.git/info/exclude` 尚未生效前 `ls-files -ci --exclude-standard` 需先写完 exclude/.gitignore 再列。`startSync` 不 untrack（不改 index/HEAD；但会写 `.git/info/exclude`）。注意：若仓库已跟踪 `voxy/` 且当前 `voxy/` 文件在磁盘上，`git add -A` 时因为已跟踪文件不受 ignore 影响仍会被加入 index/commit，除非先 `rm --cached`；因此 `autoPush` 必须先 `ensureManagedExcludes` 再 `listUncommittedChanges`/commit。`startSync` 计算 worktreeTree 时若 HEAD 已跟踪 voxy，则临时 index 用 `read-tree HEAD` 后 `add -A` 仍会包含已跟踪的 voxy（除非先从临时 index rm --cached）；为让 `dirty` 判定不把“已跟踪但按规则应排除”的文件算作内容问题，`computeWorktreeTree` 在 `read-tree HEAD` 后对已跟踪的排除路径执行 `git rm --cached --ignore-unmatch`（仅临时 index）再 `add -A`。这样工作区树反映“清理后应提交的树”，与 autoPush 清理后一致；需在 CORE-NOTES 记录。**（简化实现选项：core-dev 每次 `computeWorktreeTree` 在临时 index 上先 `rm --cached -r --ignore-unmatch -- .`? 那会丢失 HEAD 基线而把全部文件算新增——tree hash 仍会不同；不推荐。按排除路径列表从临时 index 移除即可。）** 此点为易错点，测试要覆盖“历史已跟踪 voxy/logs 的仓”：`autoPush` 后远端树不含这些路径、工作区文件仍在、后续不再 dirty。
- 永不排除：`level.dat`、`region/`、`DIM-1/`、`DIM1/`、`dimensions/`、`entities/`、`poi/`、`data/`、`playerdata/`、`stats/`、`advancements/`、`datapacks/`、`serverconfig/`、`kubejs_persistent_data.nbt` 等；测试确认它们被跟踪。
- 例外：`voxy/` 被内建排除后，`largeFile` 分片/restore 不得触碰（见 5.1）。

### 5.3 `initManagedSave()`（显式 init / 误跟踪清理）

- 调用前提（卫兵之后）：`repo`/`.git` 存在；实际 fetch/push URL 均命中 allowlist 且非禁写（默认 `allowPublicRemoteSync=false` 时 known-public 模组源码仓仍被禁；默认存档仓 Structure-1 是公开仓但在 allowlist 中，不受此限）；`worldActive=false`；`session.lock` 可独占（等待 `lockWaitMillis`）。无 `.git` → `success=false, errorCode=NOT_A_REPOSITORY`，message “不会自动 git init；请先手动创建/克隆存档仓库（默认公开的 Structure-1 或你自选的仓库）并添加受管 origin，再运行 init”。公开/禁写仓 → `PUSH_BLOCKED_PUBLIC_REPO`（`allowPublicRemoteSync=true` 且未列 pushBlockedRemotes 时可 init 公开仓——显式选择）。
- **已有 HEAD**：`alreadyInitialized=true`；执行 `ensureManagedExcludes()`（写 `.gitignore` 标记块 + `.git/info/exclude` + untrack 已跟踪排除路径）；`syncLargeFiles()`（对已存在大文件分片/排除，如需要）；**不自动 commit/push**；`success=true, commitsCreated=0, commitsPushed=0, pendingRemaining=<rev-list count>`；message 提示“已完成排除清理，运行 `/savesync push` 提交这些清理”。失败对应 errorCode。
- **UNBORN（有 `.git` 无 HEAD）**：`ensureManagedExcludes()` → `syncLargeFiles()` → `ensureIdentity` → `git add -A`（受 `.gitignore`/exclude 约束，不能包含 voxy 等）→ `git commit -m "Initial save sync <UTC>"`（或按 pushBatch 分批？初始 commit 单批可能很大；推荐复用分批：把待提交变化按批 commit+push；但第一次 push 无远端分支。`autoPush` 的 `pushPending` 依赖 `origin/<branch>` 存在；UNBORN 时 `rev-list origin/branch..HEAD` 失败。init 需专门逻辑：逐批 commit 后 `git push --progress origin HEAD:refs/heads/<branch>`，后续批 push `<sha>:refs/heads/<branch>`。若首批 push 失败，保留本地 commit，`success=false, errorCode=PUSH_FAILED/NON_FAST_FORWARD/AUTH_FAILED, commitsCreated, pendingRemaining`；下次 `pushPending` 在 `origin/<branch>` 仍不存在时需处理（若本地已有 commit 且远端无分支：把本地全部提交按 `--reverse` 逐 commit 以 `<sha>:refs/heads/<branch>` 推送，第一批创建远端分支）。`pushPending` 要支持“远端分支尚不存在”的场景（`rev-list --reverse <all local commits>` 或若 `origin/<branch>` 缺失用 `git rev-list --reverse HEAD`）。**CORE-NOTES 需写明**。
  - 成功后 `success=true, alreadyInitialized=false, commitsCreated=N, commitsPushed=N, pendingRemaining=0`。
  - `autoPush` 对 UNBORN 仓：`errorCode=UNBORN_HEAD`（不自动 init）。
- 明确不做：GitHub 建仓、`git init` 无 `.git` 的目录、修改 remote、创建 token、删除本地存档、`--force` 推送、清理用户 stash。
- **MVP 结论**：core 必须提供 `initManagedSave()`（P1）；mod 命令 `/savesync init <save>` 若时间不足可返回“暂未开放”，但 P0 不得缺 `autoPush`/`startSync`/`pushPending`。扫描/自动流程永不调用 init。

---

## 6. 认证、token 与日志脱敏

### 6.1 core：环境注入（不落盘、不进 argv）

联网命令（fetch/push/ls-remote 等，且 remote 为 `https://`）构造子进程 env：
```text
GIT_TERMINAL_PROMPT=0
GCM_INTERACTIVE=never
GIT_ASKPASS=""                 # 空串；另建议 GIT_ASKPASS 指向不存在？保持 demo 的空串
LC_ALL=C
GIT_CONFIG_COUNT=1
GIT_CONFIG_KEY_0=http.https://<host>/.extraHeader      # host 由实际 fetch/push URL 解析；github.com 即 http.https://github.com/.extraHeader
GIT_CONFIG_VALUE_0=AUTHORIZATION: basic <base64(authUsername + ":" + token)>
```
- 仅对 `https` remote 注入；`file://`/本地路径/测试 bare 不注入（不强求 token）。http（非 https）建议拒绝或至少不注入以防明文——建议 `REFUSED`/`NOT_MANAGED`（文档：仅 https 或本地路径）。
- **不得**把 token 写入 remote URL（不改 `.git/config`；不补 `https://user:token@`）；`config.remote` 不参与认证 URL。某些实现可能在 `git remote get-url` 返回带用户名 URL；认证靠 header，用户名不影响。
- token 仅 `tokenSupplier.get()` 一次/次网络命令；不得缓存到静态字段/写盘；空/null → `AUTH_MISSING`（不发任何网络请求）；`GIT_CONFIG_VALUE_0` 不得出现在任何日志、`SyncResult.message`、`SyncException`、返回 DTO、`toString()`。
- `git` 子进程 stdout/stderr 用 UTF-8 解码（`LC_ALL=C` 仅影响 git 自身消息，路径输出仍按 UTF-8 处理；demo 已实测中文路径）。
- 所有日志输出走 core `Log`（或 mod 的 slf4j）前必须经 `sanitize()`：至少遮盖 `AUTHORIZATION: basic ...`、`Basic <b64>`、`GIT_CONFIG_VALUE_0=...`、`ghp_...`、`github_pat_...`、`token=...`，以及“原始 token 原文”（若传入脱敏函数）。错误 stderr 传给 mod 前同样脱敏并截断。
- 调试开关不得打印完整 env/命令行；命令行 argv 本身无 token（只 GIT_CONFIG_VALUE_0 env 有）。

### 6.2 mod：`TokenProvider`

- 解析顺序：非空环境变量 `git.tokenEnv`（默认 `SAVESYNC_GITHUB_TOKEN`）→ 否则 `git.tokenFile`（默认 `<gameDir>/config/savesync-token.txt`，UTF-8，trim，取第一行非空；大小限制 ≤ 8 KiB；拒绝位于任何存档根内的 token 文件 → 视为未配置并 WARN；不跟随符号链接到别处不必须）。都不存在 → 抛/返回空 → core `AUTH_MISSING`。
- token 值永不写日志、不进聊天、不进 Config GUI 文本、不进命令反馈、不进崩溃报告（不要放进异常 message）；`toString()` 不输出值。
- 配置界面只显示“token 来源：环境变量 SAVESYNC_GITHUB_TOKEN / 文件路径 / 未配置”，不显示内容；不提供把 token 写入 TOML 的键。
- 只读文件权限建议提示：Windows 用户目录 ACL；至少文档说明 token 文件不要提交（`.gitignore` 加 `config/savesync-token.txt` 到模组开发仓；模组运行目录不是仓库）。
- 开发/验收脚本：从 `E:\save-sync-mod-secrets\github-token.txt` 静默读入 env 再启动 runClient（脚本本身不得 echo）；**严禁**把值写进文档/日志/仓库。验收测试不要求真 token 也能做本地 bare 全矩阵；真远端只做非破坏性 `ls-remote`/小型测试仓（由 lead 决定）。

### 6.3 脱敏与日志

- 日志文件：mod 侧建议写到 `<gameDir>/logs/savesync.log`（或游戏日志 logger 带 `[savesync]` 前缀），不包含 token；core 日志默认走可注入 logger？简化：core `Log` 可写 `System.out`/slf4j? core 无 MC 依赖；可用 `java.util.logging` 或回调 `Consumer<String>`；mod 捕获后写 logger。**不得**让 core 直接依赖 log4j。签名由 CORE-NOTES 定。
- 任何返回 UI 的错误消息不得暴露 remote userinfo 密码、token、整段 env。

---

## 7. 线程、并发、取消

- `SyncService` 全部操作是**阻塞同步**（除 `status` 轻量只读、`setWorldActive`、`close`）。mod **禁止**在 render thread / integrated server thread 上调用 `startSync`/`autoPush`/`pushPending`/`initManagedSave`（`status` 也建议后台，尤其大存档计算 tree 需数秒）。
- mod 线程模型：专用守护 `ExecutorService`（单线程或固定 2 线程 + 每存档互斥；推荐单线程 `savesync-worker` 串行处理所有存档操作，简单且避免 UI 并发；耗时的跨存档操作可排队）。UI 线程只提交任务、轮询/接收 `CompletableFuture`/回调，再 `Minecraft.getInstance().execute(...)` 回到主线程改界面/发消息。禁止在后台线程调用 MC 类/发聊天/改 Screen。
- 每存档互斥在 core 内（静态 lock map，`tryLock`）。UI 层另有 `inFlight` 状态展示“同步中”。操作超时由 `git` 子进程超时 + `close()` 中断保证。
- **取消/关闭不挂起游戏**：
  - `SyncService.close()`：置 closed；记录当前执行线程并 `interrupt()`；`GitClient` 在 `InterruptedException`/中断检查时 `destroyForcibly` 子进程并等待 ≤5s；`close()` 自身不阻塞等待长操作（≤2s 尽力）；后续调用立即 `SHUTDOWN`/抛。
  - mod 在客户端停止（`ClientStoppingEvent` 或 `Minecraft.close` 前后可行事件，见 EVENT-TIMING）调用 `runtime.shutdown()`：`executor.shutdownNow()`→ 对每个 service `close()` → `awaitTermination(≤3s)`；若超时直接放弃（子进程已被 destroy），不得无限等待。此时未完成 push 的本地 commit 保留，下次 `pushPending` 补推。
  - 退出世界后的 autoPush 是异步的：不得阻塞 ServerStopped 回调/客户端主线程；玩家可继续操作。若玩家很快退出客户端，shutdown 中断 push → 保留本地提交 → 下次补推。
  - worldActive 置位顺序：准备打开世界前，mod 在后台 `startSync` 成功且决定继续后，在调用原版打开逻辑前 `service.setWorldActive(true)`；世界关闭事件后（lock 已释放或交由 autoPush 等待）`setWorldActive(false)`，再调度 `autoPush`。世界打开期间若误调用任何 mutating 方法 → core 返回 `BLOCKED_WORLD_OPEN`（不会改档）。若玩家崩溃/强杀，下次启动时 `session.lock` 可能残留但 OS 锁已释放（文件锁随进程消亡释放）→ 探测可拿到锁 → 可继续；若 `session.lock` 残留文件不算占用（只看 OS 锁）。
- `status()` 不阻塞写锁；`SaveScanner` 只读可并发。
- mod 必须在 `startSync`/`autoPush`/`pushPending` 前保证同一存档不在另一个操作中（core 会 BUSY 兜底）。

---

## 8. mod 集成契约（行为 + TOML；mod-dev 实现）

### 8.1 配置 TOML：`config/savesync-common.toml`（`ModConfig.Type.COMMON`，`ModConfigSpec`）

> 键名是契约；默认值如下。Mods 菜单 Config 入口打开此配置界面（实现方式见 `EVENT-TIMING.md` §4）。**不包含任何 token 值键**。

```toml
[general]
enabled = true               # 总开关；false 时不做自动同步/不拦截世界打开（手动命令可提示已禁用）
autoPull = true              # 打开受管世界前自动 startSync
autoPush = true              # 退出世界后自动 autoPush
notifyInChat = true          # 聊天栏提示同步结果（UI 线程）

[remotes]
branch = "main"
managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]   # 默认存档仓库（用户决定为公开仓；默认 allowlist 唯一成员；普通 allowlist 仓，不被 allowPublic 默认值阻止）
# 模组源码仓 https://github.com/Mr-J-D-J/save-sync-mod.git 不在默认 allowlist；它是 known-public（默认被安全闸拒绝）
# 如需使用其他存档仓：把其 URL 加进本列表（HTTPS/SSH 写法均可规范化）；加入公开仓前请自行评估可见性与 GitHub 限制
pushBlockedRemotes = []      # 显式拒绝列表（始终阻止 pull/push/init）；默认空
# 本地 bare 测试可把绝对路径 / file:///E:/... 加入 managedRemotes；不写入默认

[security]
allowPublicRemoteSync = false  # 默认 false：仅针对 KNOWN_PUBLIC_REPOS（当前只含模组源码仓 save-sync-mod）——只展示、拒绝一切同步（即使被加入 allowlist）；
                               # 显式 true 且 save-sync-mod URL 在 managedRemotes 内后，它按普通 allowlist 仓库处理，可 pull/init/push（仍受 pushBlockedRemotes 约束）。
                               # 默认存档仓 Structure-1 是公开仓（用户知情决定），不在 KNOWN_PUBLIC_REPOS，不受本开关影响；README 记录可见性与 GitHub 限制。
[scan]
includeGameSaves = true      # <gameDir>/saves
includePclVersionSaves = true # PCL2: versions/*/saves（当 gameDir 位于 versions/<name> 时自动推断）
extraSaveRoots = []          # 额外绝对路径根

[dirty]
sameCommit = "confirm"       # prompt CASE 2：confirm | keep_local | overwrite_local
behind = "confirm"           # prompt CASE 4：confirm | keep_local | force_merge | overwrite_local

[git]
authUsername = "x-access-token"
tokenEnv = "SAVESYNC_GITHUB_TOKEN"
tokenFile = "config/savesync-token.txt"   # 相对 gameDir；必须不在任何存档根内
gitExecutable = "git"        # 可选；若 core 不支持自定义 git 路径可忽略并固定 git
fetchTimeoutSeconds = 300
pushTimeoutSeconds = 1800

[storage]
largeFileThresholdMiB = 40
chunkSizeMiB = 20
pushBatchMiB = 512
pushBatchMaxFiles = 1500

[exclude]
extraPatterns = []           # 追加排除（gitignore 风格）；不得命中 .sync-chunks

[ui]
showTitleScreenButton = true # 标题界面 SaveSync 按钮（打开存档管理界面）
showPauseMenuButton = true   # 暂停菜单 SaveSync 按钮（状态查看；世界打开时禁止 mutating）
```

- 配置加载后 `SyncConfig.allowedRemotes/pushBlockedRemotes` 来自 `[remotes]`；`extraExcludeRules` 来自 `[exclude].extraPatterns`；阈值换算 MiB→bytes（`*1024*1024`）。
- `[dirty].sameCommit` 映射：`confirm→ASK`、`keep_local→KEEP_LOCAL`、`overwrite_local→OVERWRITE_LOCAL`。
- `[dirty].behind` 映射：`confirm→ASK`、`keep_local→KEEP_LOCAL`、`force_merge→FORCE_MERGE`、`overwrite_local→OVERWRITE_LOCAL`。
- 自动流程用对应配置构造 `SyncOptions`；**默认 confirm**。即使配置为 `force_merge`/`overwrite_local`（用户显式改配置），也要在日志/聊天里明确警示“已按配置强制执行会覆盖/合并本地改动的策略”。
- `autoPull=false`：不拦截打开世界（不自动 fetch/reset）；仍可手动 `/savesync pull`。
- `autoPush=false`：退出世界不自动 push；保留手动 `/savesync push`/`retry`。

### 8.2 扫描与存档列表（mod）

- 启动时/手动 `/savesync scan`：枚举根（§2.1）→ `SaveScanner.scanRoots(roots)` → 结果缓存供 UI/命令；重扫即可刷新。**扫描永不修改任何存档**。
- UI/聊天展示至少：存档名、路径（可缩写）、分类（受管/无 .git/远程不在 allowlist/公开仓禁写/探测失败）、原因、当前 HEAD/状态（若受管且有缓存）、可用操作（受管才可 pull/push/retry/init）。**`NO_GIT`/`REMOTE_NOT_ALLOWED`/`PUSH_BLOCKED_PUBLIC_REPO`/`PROBE_ERROR` 只能展示，任何按钮/命令不得对其执行同步或写操作**（每次操作前 core 再校验）。
- 当前世界对应存档的判定：用 integrated server 的存档路径/世界名解析到 scan 列表中的 `saveDir`（规范化路径相等）；不要按显示名模糊匹配。无法解析 → 不自动处理（安全跳过并 WARN）。

### 8.3 命令（Brigadier；注册时机见 EVENT-TIMING）

`/savesync` 根命令（客户端/集成服务器均可，权限默认 0 或 2；单人客户端玩家可用）：

| 子命令 | 行为 |
|---|---|
| `status [save]` | 显示总体：当前世界存档（若有）、扫描分类统计、上次同步结果/进行中状态；`[save]` 可指定名字/序号/路径；只读，可世界内执行 |
| `scan` / `list` | 重新扫描并列出所有存档及分类（只读；世界内可执行） |
| `pull <save> [--merge|--overwrite|--keep-local]` | 后台执行 `startSync(decision)`；目标==当前打开世界存档或世界被标记 → 拒绝并提示先退出世界；否则允许。默认 `ASK`（返回 NEEDS_CONFIRM → 提示用 `/savesync pull <save> --merge/--overwrite` 或 GUI 确认） |
| `push <save>` | 后台 `autoPush()`；当前世界打开时对当前存档拒绝；其它存档允许 |
| `retry [save]` | 对目标执行 `pushPending()` 或（若有未提交变化？）`autoPush()`；语义：**先补推遗留 commit**；无遗留则提示可用 push。当前世界存档打开时拒绝 |
| `init <save>` | 显式 `initManagedSave()`；仅 MANAGED；对公开仓/未受管/无 .git 拒绝；世界打开时拒绝 |

- 所有异步操作：先回复“已开始…”，完成后聊天/日志反馈 `outcome/errorCode/message/耗时/待推数`；**不得在主线程做 Git/哈希**。同一存档在途操作时后续请求提示“同步进行中”（或拒绝）。
- 命令反馈中文（lang 或直接 Component）；不输出 token/完整 remote userinfo。
- 命令操作对象为“当前存档”时可省略 `<save>`；否则给出所有匹配（按目录名，重名用序号/路径提示）。

### 8.4 自动生命周期（细节见 EVENT-TIMING.md）

- **打开世界前**：拦截受管存档的打开流程 → 显示非阻塞加载/同步界面（“正在同步存档…”）→ 后台 `startSync`：
  - 自动放行：`NO_OP/FAST_FORWARDED/AHEAD_PUSHED`（及 `KEPT_LOCAL`、`AHEAD_PENDING` 按 warning 提示）→ 标记 `worldActive=true` → 继续原版打开；
  - `NEEDS_CONFIRM`：切换确认界面（覆盖/合并/保留本地进入/取消，文案明确后果与数据丢失风险）→ 用户选择后后台再次 `startSync(decision)` → 成功放行或按结果处理；
  - `DIVERGED_REFUSED`/`ERROR`/`REFUSED_*`/`BLOCKED_WORLD_OPEN`：显示错误界面，默认不进入；可提供显式“仍要进入（不同步）”按钮（DIVERGED 时文案强调风险），取消则留在存档列表；
  - 任何情况下，`worldActive=true` 在真正进入世界前设置；若自动拉取被禁用或 hook 失败 → 不拦截（安全降级：正常打开，不 pull），并在日志/聊天 WARN 提示“自动拉取未生效，请手动同步”。
- **退出世界后**：`ServerStoppedEvent`（集成服务器完全停止）→ 解析刚才的存档 → 若受管且 `autoPush` → `service.setWorldActive(false)` → 后台等待/调用 `autoPush()` → 聊天/日志反馈；失败保留本地提交，提示 `/savesync retry`。
- **手动/标题界面**：`SaveSync` Screen 列出扫描结果，受管存档可 pull（带确认/选项）/push/retry/init，非受管只展示；世界打开时禁止对当前存档 mutating（按钮禁用或提示）。
- **首次使用**：默认 allowlist 已含存档仓 `https://github.com/Mr-J-D-J/Structure-1.git`（**公开仓，用户知情决定**；README 记录可见性与 GitHub 限制）；origin 指向它的存档直接 `MANAGED`、可正常同步（不被 `allowPublicRemoteSync=false` 误拦）。若使用其他存档仓，用户在 TOML `[remotes].managedRemotes` 加入其 URL（并确认不在 `pushBlockedRemotes`），先把仓库 clone 或 `git init`+`git remote add origin <url>` 到存档目录（本模组不自动建仓/不自动 init 无 `.git` 存档），再用 `/savesync init`（UNBORN）或 `/savesync pull`。默认 allowlist 不含模组源码仓 `save-sync-mod`；origin 指向它的存档只展示/拒绝。

### 8.5 安全边界（验收必测）

1. 默认配置（`managedRemotes=[Structure-1]`、`allowPublicRemoteSync=false`）：(a) origin（fetch 或 push URL）= 模组源码仓 `save-sync-mod` URL（各种书写变体，含 `git@github.com:`、`ssh://`、大小写、`user@`、`/git`）→ 分类 `PUSH_BLOCKED_PUBLIC_REPO`（known-public）；`startSync`/`autoPush`/`pushPending`/`initManagedSave` 全部被拒，**不产生任何 commit/push**；默认 allowlist **不含**它。(b) origin = `https://github.com/Mr-J-D-J/Structure-1.git`（含 SSH/大小写变体）→ 默认 `MANAGED`（**它是公开仓但不在 KNOWN_PUBLIC_REPOS，`allowPublicRemoteSync=false` 不得拦它**；破坏性测试用本地 bare 等价或测试仓/小副本，不对真实 Structure-1 做未授权破坏性写入）。(c) origin = 任意其它 URL → `REMOTE_NOT_ALLOWED`，零改动。**另测**：显式 `allowPublicRemoteSync=true` 并把 `save-sync-mod` URL 加入 allowlist、不在 pushBlockedRemotes 时 → `MANAGED`（仅本地 bare 模拟，不对真实模组源码仓写入）；若同时在 `pushBlockedRemotes` → 仍 `PUSH_BLOCKED_PUBLIC_REPO`。
2. origin 不在 allowlist → 绝不调用 fetch/push/commit，且不写 `.gitignore`/`info/exclude`；扫描前后文件树（含 `.git` 内文件 mtime/内容）不变（`git remote get-url` 不改任何文件；注意 git 可能更新 `~/.config/git`？只读命令不会）。
3. 无 `.git` 的存档 → 任何扫描/自动流程/命令不得创建 `.git` 或写文件（`init` 也拒绝，除非未来明确扩 scope）。
4. pushurl 指向 `save-sync-mod`（known-public）或非 allowlist 地址 → 拒绝（不能只看 fetch URL）；pushurl 指向 Structure-1 允许（默认 allowlist）。
5. remote URL 含 token/密码 → 拒绝同步且不在结果/日志回显凭据；`SaveEntry.originUrl` 脱敏。
6. 世界打开/`session.lock` 被占时调用 mutating → 拒绝，零写（除探测可能创建 0 字节 session.lock）。
7. token 不出现在任何日志/结果/异常/仓库对象（唯一例外：`GIT_CONFIG_VALUE_0` 子进程 env，不可见）。

---

## 9. 验收要点（完整矩阵见 ARCHITECTURE.md §测试矩阵）

- 扫描/白名单矩阵（§8.5 全部 + URL 变体表 + PCL 多版本根 + 中文路径 + 本地 bare）。
- 状态机矩阵按 prompt 4.2：CASE 1–4、`HISTORY_MATCH`、`AHEAD`、`DIVERGED`、`NEEDS_CONFIRM` 零改动、`FORCE_MERGE` 保留 marker、stash 冲突保留 stash、`OVERWRITE_LOCAL` 丢弃 marker、零容忍自动重置。
- 大文件 64.62MB → 4 片 + 还原 + 最大 blob ≤20MiB（**复制到非排除路径**；`voxy/` 下大文件单独验证零 chunks/零上传）；分批 push（缩小阈值）+ 失败补推 + `pendingRemaining`；远程领先被拒 `NON_FAST_FORWARD` 且本地提交保留。
- 排除：新仓 `.gitignore` 生效；`voxy`、`session.lock`、`logs`、`crash-reports`、`*.tmp/*.log/*.bak`、`level.dat_old` 不进树；核心文件进树；**已跟踪排除路径被 untrack（工作区保留）**；`.sync-chunks` 仍跟踪；**`voxy/` 即使含 >=40MiB 大文件也零 chunks、零 manifest、零上传**；历史已跟踪 voxy/logs 的仓在 `autoPush`/`init` 后被 untrack 且新 commit 不含它们。
- 非交互认证：无 GCM/终端弹窗；本地 bare 全流程不依赖网络；真 GitHub 仅 `ls-remote`/小型测试仓（Structure-1 或 lead 授权的小仓；token 仅对 Structure-1 有效、对模组源码仓失效；不做未授权破坏性测试）；日志 grep 无 token/`AUTHORIZATION`/`ghp_`/`github_pat_`。
- UI/事件：实机打开受管世界前同步（或安全降级不 pull）；退出后 push；世界打开期间 `/savesync pull` 被拒；`session.lock` 释放后再 push；退出游戏不挂起。

---

## 10. 变更记录与未决项

| 日期 | 变更 | 说明 |
|---|---|---|
| 2026-12-29 | v0.9 初稿 | 对齐 core-dev 草案命名（`SyncService`/`SyncState`/`SyncResult` 等），新增扫描/allowlist 类型（`RemotePolicy`/`SaveScanner`/`SaveEntry`/`SaveKind`）、`DirtyDecision`、公开仓硬闸、`setWorldActive`、`initManagedSave`、`pushPending` 细节 |
| 2026-12-29 | v0.9.1 | lead 裁决：公开仓不再是不可覆盖硬闸，改为 `allowPublicRemoteSync`（默认 false）+ known-public 集合；默认 `pushBlockedRemotes` 改为 `[]`（显式拒绝列表）；新增 TOML `[security].allowPublicRemoteSync`；`AllowPublicRemoteSync=true` 时 known-public 按普通允写仓处理。voxy 彻底排除（不分片/不还原/不 chunks）写入 §0/§5；扫描/匹配器改由 mod-dev 落 core |
| 2026-12-29 | v0.9.2 | **用户澄清（历史记录；可见性已由同表 v0.9.3 按用户最终决定更正为公开）**：存档仓独立为 `https://github.com/Mr-J-D-J/Structure-1.git`；默认 `managedRemotes` 改为 `[DEFAULT_SAVE_REPO]`（Structure-1），公开模组仓 `save-sync-mod` 移出默认 allowlist、仅保留在 `KNOWN_PUBLIC_REPOS`；`allowPublicRemoteSync` 仍为可选开关（默认 false）。测试：实机实例改 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`；E 盘 `E:\save-sync-save-copy\联机` 先作存档仓库实验，D 原始存档最后适配。 |
| 2026-12-29 | v0.9.3 | **用户最终决定：`Structure-1` 为公开存档仓库**（token 仅对该仓有效、对模组源码仓失效；README 记录可见性/GitHub 限制）。`KNOWN_PUBLIC_REPOS` 只含模组源码仓 `save-sync-mod`；`allowPublicRemoteSync` 仅作用于 known-public；默认 allowlist 中的 Structure-1 按普通仓同步、不被默认拦；默认 allowlist 不含 `save-sync-mod`。 |

未决（谁定/何时）：
- `status()` 在 `origin/<branch>` 缺失时的 errorCode 二选一（建议 `FETCH_FAILED`/`UNBORN_HEAD`，core-dev 在 CORE-NOTES 定）。
- `init`/`pushPending` 对“远端分支尚不存在”的处理（core-dev 按 §5.3 实现并记录）。
- `gitExecutable` 自定义路径：core 默认固定 `git`（与 demo 一致）；mod 的 `git.gitExecutable` 可先保留但标注“保留键，不生效”，或 core `SyncConfig` 加可选字段后实现（P2）。
- 事件拦截最终采用方案（Mixin vs Screen hook）由 `EVENT-TIMING.md` 的实证结果决定；若只能安全实现“拦截打开世界前”的某一种，另一路径必须安全降级（不 pull）且提示手动，不得在打开时同步。
- Mixin/事件方案若需调整 `SyncService` 交互（如预检接口），以本契约最小增量新增方法，不破坏已有签名。
