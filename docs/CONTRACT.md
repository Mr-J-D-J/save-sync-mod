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
includePclVersionSaves = false # 2026-12-30 起默认 false（PCL 跨版本扫描默认关闭）；显式 true 才扫 PCL 同级 versions/*/saves 与 <gameDir>/versions/*/saves。默认扫描根 = <gameDir>/saves + extraSaveRoots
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
startupTimeoutSeconds = 20   # 2026-12-30 新增：打开受管世界前门禁「更新检查」单次尝试总预算（秒），5–300；到点自动中止并显示「无法连接 GitHub」（重试/返回，不打开世界）；CONFIRM/ERROR 不计时

[helper]                      # 2026-12-30 新增：独立 post-exit helper 进程（进入受管世界成功后启动）
enabled = true               # 是否启动 helper；false 时仅进程内 ServerStoppedEvent autoPush + shutdown hook 兜底（退回标题即推）
pollSeconds = 15             # 轮询游戏进程是否退出的间隔（秒），5–120；父进程已死立即处理
timeoutSeconds = 3600        # T14 新增：helper 总超时（秒），60–86400；到点自动 cancelRunning + 落盘 + 自关

[archive]                     # T20 新增：归档重开（Archive & Reopen）
enabled = true               # 是否启用归档重开；false 时命令禁用、不做 seq 预检/不提示 ADOPT；进行中的 op 仍被挡到终态
chunkTimeoutSeconds = 1800   # 游戏进程退出后 worker 每步/每片/每轮询超时（秒），60–7200；父进程存活时不设超时；超时保存 state 退出、下次续跑（不判失败、不改 main）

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
- `autoPull=false`：不拦截打开世界（不自动 fetch/reset）；仍可手动 `/savesync pull`。**2026-12-30 起**：打开受管存档前仍会先做 helper 冲突检查/未完成 journal 检查（在 `autoPull` 判断之前）；无冲突时直接放行原版（不 startSync、不启 helper），退回标题仍由进程内 `ServerStoppedEvent` autoPush 兜底（`enabled && autoPush` 且非离线跳过）。
- `autoPush=false`：退出世界不自动 push（也不启动 helper）；保留手动 `/savesync push`/`retry`。
- **配置键总数（2026-12-30 最终）**：**32 个** = 原 26 + `[git].startupTimeoutSeconds`、`[helper].enabled`、`[helper].pollSeconds`、`[helper].timeoutSeconds`（T14）+ `[archive].enabled`、`[archive].chunkTimeoutSeconds`（T20）。`[helper]` 是独立 TOML 节；a summary 中 `helper.enabled` 的 `enabled` 与 `[general].enabled` 撞名，`ConfigurationScreen` 用显式 `.translation(...)`（`savesync.configuration.<section>[.<key>]`）避免回退到局部 key（zh/en 各 97 键（见 MOD-NOTES §8.4））。
- **2026-12-30 追加语义**（门禁 20s/取消/超时、helper、冲突 IPC、journal/续推/续取消）见 §11。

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
| 2026-12-30 | v0.10.0（T10–T13） | 用户追加：① `[scan].includePclVersionSaves` 默认 **false**；② 门禁 `[git].startupTimeoutSeconds` 默认 **20**（5–300）+ 阶段文字/进度条/倒计时 + 取消确认窗口 + 超时/连接失败「无法连接 GitHub」警告（重试/返回，不打开世界；CONFIRM/ERROR 不计时）；③ 独立 helper 进程 `[helper].enabled=true`、`pollSeconds=15`（5–120）：进入受管世界成功后启动、轮询游戏进程退出后 `autoPush` + 系统托盘通知，进程内 `ServerStoppedEvent`/shutdown hook 仅兜底；④ 后台推送冲突保护：本机文件 IPC（`config/savesync/helpers/`）+ 冲突界面（等待/取消后台推送，ack 4s 超时仍禁入）；**最终流程**：helper 存活时退回标题不做进程内推送，等游戏进程退出后由 helper 推送。语义见 §11。 |
| 2026-12-30 | v0.11.0（T14） | 用户追加：`[helper].timeoutSeconds` 默认 **3600**（60–86400）总超时自动 `cancelRunning`+落盘+自关；分片推送 journal `<save>/.git/savesync/push-journal.json`（记录批次 commit SHA/状态/字节，不存内容、不污染工作区）；重开时按 journal 状态显示「分片推送未完成」（继续推送并返回/取消推送）或「上次取消尚未完成」（继续取消并返回）；`HelperTimeouts` 按大小估算续推/取消时限。语义见 §11.5。 |

未决（谁定/何时）：
- `status()` 在 `origin/<branch>` 缺失时的 errorCode 二选一（建议 `FETCH_FAILED`/`UNBORN_HEAD`，core-dev 在 CORE-NOTES 定）。
- `init`/`pushPending` 对“远端分支尚不存在”的处理（core-dev 按 §5.3 实现并记录）。
- `gitExecutable` 自定义路径：core 默认固定 `git`（与 demo 一致）；mod 的 `git.gitExecutable` 可先保留但标注“保留键，不生效”，或 core `SyncConfig` 加可选字段后实现（P2）。
- 事件拦截最终采用方案（Mixin vs Screen hook）由 `EVENT-TIMING.md` 的实证结果决定；若只能安全实现“拦截打开世界前”的某一种，另一路径必须安全降级（不 pull）且提示手动，不得在打开时同步。
- Mixin/事件方案若需调整 `SyncService` 交互（如预检接口），以本契约最小增量新增方法，不破坏已有签名。

---

## 11. 2026-12-30 追加需求（v0.10.0 T10–T13 / v0.11.0 T14）

> 本节是 2026-12-30 用户追加需求的权威语义摘要；实现细节见 `MOD-NOTES.md`、`HELPER-NOTES.md`、`ARCHITECTURE.md`、`EVENT-TIMING.md`；验证状态以 `TEST-REPORT.md`、`E2E-REPORT.md`、`docs/logs/build-release.log` 为准。**新增配置键 4 个**：`[git].startupTimeoutSeconds`、`[helper].enabled`、`[helper].pollSeconds`、`[helper].timeoutSeconds`（共 30 键）。

### 11.1 扫描默认（T10）

- `[scan].includePclVersionSaves` 默认 **false**：默认只扫 `<gameDir>/saves` + `extraSaveRoots`；显式 `true` 才扫 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves`。旧 TOML 中保留的 `true` 仍生效。
- 其余扫描/分类/allowlist 语义不变（§2、§8.2）。

### 11.2 门禁：20 秒更新检查、倒计时/进度条、取消确认、超时警告（T10）

- **计时**：`[git].startupTimeoutSeconds` 默认 **20**（范围 5–300），是**单次 PROGRESS 更新检查尝试的总预算**，每次 `startPull` 进入 PROGRESS 时起算（首次门禁、重试、用户选定策略后的重拉、危险策略自动重拉各自新 deadline + 新 generation）。**CONFIRM（CASE 2/4 用户选择）与 ERROR 阶段不计时**（进入即清 deadline）；取消确认框显示期间**暂停计时**，选「继续等待」从剩余时间继续（不重置）；确认中止则结束。
- **PROGRESS 展示**（纯逻辑 `mod/GateTiming`）：标题「正在检查并同步存档…」（重拉时「正在应用所选策略并重新校验…」）；副标题「后台连接远端并评估本地/远端状态；世界尚未打开，可随时取消。」；阶段按已用时间比例：`<1/3` →「阶段 1/3 · 正在连接远端并检查更新（fetch）…」，`<0.72` →「阶段 2/3 · 正在核对本地与远端存档状态…」，否则「阶段 3/3 · 正在应用更新并校验文件…」；进度条 = 已用时间/总预算（0–100%，**按等待时间估算，非真实下载字节进度**，界面小字「进度按等待时间估算，非真实下载字节进度」）；倒计时「剩余 N 秒」（向上取整）；按钮「取消」。
- **取消**：PROGRESS 点「取消」/Esc → 先暂停计时并弹警告确认窗，标题「中止同步并返回存档列表？」，正文说明“将中止本次更新检查/同步并返回存档列表，不会打开世界。若更新已应用，已完成的部分会保留在存档目录中（不会回滚）。选择“继续等待”可回到同步界面继续倒计时。”；按钮「中止并返回存档列表」/「继续等待」。确认 → 标记 cancelled、generation++、deadline=0、调用 `runtime.cancelRunning(save)`（→ core `SyncService.cancelRunning()`），忽略迟到结果，回原界面并执行原版 `onFail` 刷新列表；**不打开世界、`worldActive` 不残留**。继续等待 → 从暂停处恢复剩余预算。
- **超时**（到 deadline 仍在 PROGRESS）：自动 `cancelRunning`、generation++、deadline=0；ERROR 屏标题 **「无法连接 GitHub」**，正文「N 秒内未完成更新检查，请检查网络后重试。\n已自动中止本次更新检查（不会打开世界）。\n若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。」（`cancelRunning=false` 时追加“后台操作可能仍在收尾…”提示）；按钮仅「重试」「返回存档列表」；**不提供**「仍要进入」，**不打开世界**；不置 cancelled，允许重试。
- **连接失败/超时错误**：`ERROR` 且 `errorCode ∈ {FETCH_FAILED, GIT_TIMEOUT}`（`OpenPolicy.isConnectionFailure`）→ 标题「无法连接 GitHub」，正文前缀「无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。」+ core message/warnings + “默认不会进入世界，也不会再改动存档。你可以重试或返回存档列表。”；**保留**既有离线跳过（`仍要进入（不同步，不推荐；本次不自动推送）`，仅 fetch 阶段白名单；离线会话不自动 push、不启动 helper）。其他错误标题见 `blockedTitle`（分叉/BUSY/占用/禁写/未受管等），默认「无法安全同步此存档」。
- **重试**：新 generation + 新 deadline（重新读取 `startupTimeoutSeconds`）；上一操作尚未收尾时 core 返回 BUSY → ERROR 标题「上一同步操作仍在收尾（BUSY）」+ 提示稍候再点「重试」，可反复重试不卡死。`onTimeout` 后不置 cancelled。
- **`SyncService.cancelRunning()`**：`public boolean cancelRunning()`；线程安全取消当前正在执行的 `startSync`/`autoPush`/`pushPending`/`initManagedSave` 的 Git 子进程/等待（复用 CancelToken；`status` 不参与；空闲/仅 status → `false`）；一次取消只影响当前调用，**不关闭 service**、不永久禁用，取消后服务仍可重试/新调用（取消中断标记复位）。取消结果：`startSync` → `errorCode=CANCELLED`（若在 AHEAD 补推阶段被取消 → `outcome=AHEAD_PENDING` + `CANCELLED`，本地提交保留）；`autoPush` → `success=false, errorCode=CANCELLED`，已建本地 commit 保留；`pushPending` → 抛 `SyncException(CANCELLED)`；`init` → `success=false, errorCode=CANCELLED`。取消后立即重试可能短暂 BUSY，稍候即可。20 秒时钟在 mod 侧；core 不内置。
- 日志：`打开前更新检查超时（N 秒）：已请求中止后台操作，cancelRunning=…；不会打开世界 [存档]`、`打开前同步已取消（用户中止/返回）：[存档] 已请求中止后台操作，cancelRunning=…；不会进入世界`、`打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [存档]`。

### 11.3 独立 helper 进程与托盘通知（T10）

- **主类**：`dev.savesync.helper.PushHelperMain`（同一模组 JAR，纯 JDK + core，无 MC 依赖）。
- **启动**：门禁**在线放行**且原版 `openWorld` 返回成功后；条件 `enabled && autoPush && helper.enabled`；`Offline` 跳过、`autoPull=false`、`enabled=false`、`autoPush=false`、启动失败 → 不启动。按**存档绝对路径**在**本 JVM 会话**内去重：仅当已启动的 helper **仍实际存活**时跳过；helper 已死/已取消（终态）后再次进入同一存档会重新启动。不同受管存档各自一个 helper。
- **如何启动（`mod/HelperLauncher`）**：当前 JVM 的 `java`：优先 `<java.home>/bin/javaw.exe`（Windows，避免控制台窗），其次 `java.exe`/`java`，回退 PATH 的 `java`；`-cp` 当前模组 JAR/classes；`stdout/stderr=Redirect.DISCARD`、`stdin` 关闭、不 `waitFor`（detach；Process 句柄仅用于存活检查）；**不打印完整 argv**（避免 managedRemotes 等意外含凭据）。
- **参数**（`HelperOptions`；`--key value` 与 `--key=value` 均可；未知参数/非法值 exit 2）：`--repo <abs>`、`--parent-pid <long>` 必填；`--interval-seconds`（默认 15，5–120）；`--branch`（main）；`--allowed-remote`*、`--push-blocked-remote`*、`--allow-public-remote-sync`（默认 false）；`--token-env`（默认 `SAVESYNC_GITHUB_TOKEN`）、`--token-file`；`--author-name`（SaveSync）、`--author-email`（savesync@localhost）；`--chunk-threshold-bytes`/`--chunk-size-bytes`/`--push-batch-bytes`/`--push-batch-max-files`；`--exclude`*；`--log-file`；`--state-dir <abs>`（`<gameDir>/config/savesync/helpers`）；`--tray`（默认 true）；`--dwell-seconds`（默认 6，0–120）；T14：`--timeout-seconds`（默认 3600，60–86400）、`--journal-file <abs>`、`--resume`（不等待 parent 退出、立即续推；见 §11.5）。`--help`/`-h` 打印用法并 exit 0。
- **token**：`--token-env` 非空优先，否则 `--token-file` 首条非空非 `#` 行（UTF-8 BOM 兼容；≥8 KiB 可拒绝；缺失/空→无 token，本地 bare 可用，HTTPS 才 `AUTH_MISSING`）；token 值不进 argv/日志/通知/state/ack/仓库 config；只经 `SyncConfig.tokenSupplier` 注入 git 子进程 env；日志脱敏。
- **父进程检测**：`ProcessHandle.of(pid)` + `isAlive()` + 启动时刻（`Instant`）防 PID 复用；启动立即检查一次（父已死立即处理），否则每 interval 轮询。
- **托盘**：`java.awt.SystemTray` + 自绘 32×32 图标 + `TrayIcon.displayMessage`；阶段通知：启动等待 / 游戏已退出正在提交推送 / 成功已推送 N 提交 / 无需推送 / 失败本地保留 / 后台同步已取消 / 后台推送超时（T14）等；无托盘/headless/不支持/AWT 异常 → 只写日志 `traySupported=false`，**永不影响同步结果与退出码**；`--tray true` 且托盘实际可用时，最终通知后 sleep `--dwell-seconds`（默认 6）再退出；`--tray false`/不可用时不 sleep。
- **退出码**：`0` 成功（含 noChanges / 取消被确认）；`1` autoPush 失败且非用户取消（本地提交保留）；`2` 参数/配置非法；`3` 未预期异常。
- **日志**：`<gameDir>/logs/savesync-helper.log`（追加 UTF-8；核心日志同文件）：`[UTC] [LEVEL] [STAGE=WAIT|GAME_EXITED|SYNC_BEGIN|SYNC_DONE|DONE] …`、`traySupported=true|false`、`notify` 行；失败提示本地提交保留。
- **退出世界（`SaveSyncRuntime.onWorldStopped`，lead 最终裁决）**：`isHelperStarted(stopped)`（**实际存活**：Process.isAlive 或 state `gamePid==当前JVM pid && 非终态 && helperPid 存活/startInstant 匹配`）为真 → 只复位 worldActive/会话，**跳过进程内 autoPush**；chat `[名] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送（若 helper 异常退出，下次启动/退出仍会补推）。`；log `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`。helper 未启动/已死/已取消终态/`autoPull=false`（无 helper）→ 原流程：chat `世界已关闭，开始后台自动提交与推送…` + 进程内 `autoPush()` 兜底。离线跳过 → 不推；`enabled=false`/`autoPush=false` → 不推（提示自动推送未启用）。helper 存活时正常退出不出现 `世界已关闭，开始后台自动提交与推送…`。
- **游戏进程退出后**：helper 检测到父进程退出 → `autoPush`（提交/分批推送/无变化）→ 托盘通知 → dwell → 退出；**正常路径由 helper 执行推送**。强杀/崩溃：helper 存活时仍推送磁盘上已保存数据；helper 未启动则无补推。
- **shutdown hook**：仍有界等待（最多 20 s + 1.5 s 收尾）；helper 存活时通常无待处理进程内 autoPush 任务；兜底场景（helper 未启动/已死）若进程内在推，超时中断、本地提交保留、下次续推。
- **启动补推**：若存在**外部旧游戏遗留的活跃 helper**（`blockingHelperState`）→ 跳过该存档，log `启动补推跳过：后台 helper 正在处理该存档（…）`；否则原行为。
- **跨进程并发**：**没有跨进程文件锁**；正常流程只有一个写者（helper）；手工多 helper 或异常重叠时可能重复通知/一方 `NON_FAST_FORWARD`/`PUSH_FAILED`（exit 1，本地提交保留），不丢数据、不强推。
- **`autoPull=false` / `enabled=false`**：不启动 helper；退回标题仍由进程内 autoPush 兜底（`enabled && autoPush` 且非离线跳过）；强杀/崩溃无补推。`helper.enabled=false`：不启动 helper，退回标题进程内 autoPush 兜底（即“退回标题即推送”）。`autoPush=false`：不启动 helper 且不自动推送。

### 11.4 后台推送冲突保护（本机文件 IPC，T13）

- **IPC 目录**：`<gameDir>/config/savesync/helpers/`（本机文件，**不开放网络端口**）；`<key>` = 仓库绝对路径规范化后的 SHA-256 前 16 位 hex（`HelperIpc.repoKey`，Windows 路径大小写/realpath 规范化由共享实现统一）。
- **文件**（临时文件 + 原子移动；`HelperIpc` 不写 token/敏感信息）：
  - `<key>.state.json`：`helperPid`、`gamePid`、`repoPath`、`repoName`、`phase` ∈ {`WAITING_FOR_GAME_EXIT`,`GAME_EXITED`,`SYNC_BEGIN`,`PUSHING`,`DONE`,`NO_CHANGES`,`CANCELLED`,`FAILED`}、`message`、`updatedAtMs`、`startedAtMs`、`final`、`cancelRequested`、可选 `batch`/`commits`/`pending`/`errorCode`；helper 约每 2 s 心跳续写。
  - `<key>.control.json`（mod 写）：`{requestId, action:"cancel", requestedAtMs}`。
  - `<key>.ack.json`（helper 写）：`{requestId, status:"CANCELLED"|"ALREADY_DONE"|"NOT_RUNNING"|"CANCEL_FAILED", message, updatedAtMs}`。
- **冲突判定（`mod/HelperConflict.isActiveBlocker`，T14 活跃写者规则）**：`state` 可解析 + 非终态（`final=false` 且 phase ∉ `{DONE,NO_CHANGES,CANCELLED,FAILED}`）+ `helperPid` 存活（ProcessHandle.isAlive + 启动时刻容差 10 s 防 PID 复用）+ **不是（`WAITING_FOR_GAME_EXIT` 且 `gamePid == 当前 JVM pid`）**。即：旧游戏遗留的 `WAITING`（gamePid≠当前）挡；任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING` **无论 gamePid 是否当前进程都挡**（含本进程刚启动的 resume helper）；本进程自己的 `WAITING_FOR_GAME_EXIT` 不挡（退回标题后再进同一存档正常放行、不重复启动）；终态 / helperPid 死 / PID 复用 / 无 state / 旧版无 state → 放行原门禁。**心跳 >10 s 仅警告，仍保守阻挡**。
- **门禁顺序**：`WorldOpenFlows.openWorld` HEAD → `OpenGateCoordinator.tryIntercept` → 受管且已扫描 → **先查 journal/helper**（§11.5）→ **冲突检查在 `autoPullEnabled()` 判断之前**（`autoPull=false`/`enabled=false` 仍会先查）→ 有外部活跃 helper → 显示 `HelperConflictScreen`，**不 startSync、不 openWorld** → 无冲突才继续原门禁/直接放行。
- **冲突界面**（`HelperConflictScreen`，标题 `SaveSync · 后台同步冲突`；窗口标题「存档正在后台同步推送」）：正文「存档 [X] 正在后台同步推送（阶段：<中文阶段>），为避免读写冲突，暂不能进入。」+ `后台 helper：PID …，最近心跳 …` + message + 心跳>10s 警告 + 两条选择的后果与取消边界；按钮 **「等待（返回存档列表）」** / **「取消后台推送」**；Esc/关闭 = 等待（不取消 helper）→ 回原界面 + `onFail` 刷新列表。
- **取消流程（2026-12-30 取消语义修复后）**：点「取消后台推送」→ 立即原子写 `<key>.control.json`（`requestId=HelperIpc.newRequestId()`）→ 阶段 REQUESTING：「正在请求取消后台推送…」+ requestId + 边界；正文说明**后台将先清理推送进程树并只读对账远端**，再回执“已取消”（确认进行中批次未写入远端）或“已完成”（远端已包含本次提交）。主等待 `ACK_TIMEOUT_MS=4000`；到期时若 helper 仍存活且 journal 仍为 `CANCEL_PENDING`/`ACTIVE`（清理/对账中）→ 再宽限 `ACK_GRACE_MS=4000`（总 **≤8 s**，无配置键），不提前判失败/不提前宣称已取消。底部动态：前 4 s「等待取消回执：剩余 X.X 秒（最长 4 秒）」；宽限期「后台正在清理/对账，继续等待取消回执：剩余 X.X 秒（宽限至 8 秒）」。按钮「返回存档列表」（离开不撤销请求；helper 仍处理 control；重进重新检查）。非阻塞 tick 每约 150 ms 读 ack/state/journal；**所有结果不自动 openWorld**。
  - **`CANCELLED` 且 journal 终态 `CANCELLED`**（或 journal 已 `CANCELLED`）→ 标题「后台同步已取消」；正文「已确认取消：后台已清理推送进程树并只读对账远端，进行中的批次未写入远端；当前与后续批次已中止。（journal=CANCELLED；已推 k/N 批保留）…已成功推送的批次无法撤回（不会 force 回滚）；本地提交会保留，下次游戏退出/启动或 autoPush 时会继续推送。请点击“返回存档列表”，稍后重新点击该存档即可进入。」；按钮仅「返回存档列表」。**若 ack `CANCELLED` 但 journal 仍 `CANCEL_PENDING`/`ACTIVE` 或缺失（回执与落盘不一致）→ 不宣称已取消**：显示「后台同步已结束」（待门禁复核），返回后重新点击按 journal 终态处理。
  - **`ALREADY_DONE` 且 journal `COMPLETED`**（或 ack `CANCELLED` 但 journal `COMPLETED`）→ 标题「后台同步已完成」（`journal=COMPLETED；已推 k/N 批、pending=0；远端已包含本次提交/无未完成批次`）；journal `TIMED_OUT`/`INTERRUPTED`/`FAILED` → 「后台同步已结束（未完成）」；helper 已终态/退出且无匹配 ack → 按 journal 终态给上述结果，否则「后台同步已结束」（待门禁复核；journal 仍 `CANCEL_PENDING` 时提示下次显示「上次取消尚未完成」）；按钮仅「返回存档列表」。
  - **`CANCEL_FAILED`/`NOT_RUNNING`（且 journal 未终态）、写 control 失败（「取消后台推送请求发送失败」）、或总等 8 s 仍无匹配 ack 且 journal 仍非终态** → 标题「取消后台推送未确认」；**仍禁止进入**；提示“未宣称已取消；journal 可能保持 `CANCEL_PENDING`；返回后重新点击该存档将显示‘上次取消尚未完成’，可继续取消（等待上限按 `cancelSeconds`，覆盖清理/对账）”；按钮「重试取消」（新 requestId + 新期限；若 helper 已终态/死或 journal 终态 → 按终态显示）/「返回存档列表」。
- **helper 取消行为（`HelperState`/`PushHelperMain`；取消语义修复后）**：独立 daemon cancel-watcher 约每 300 ms 轮询 control。`WAITING_FOR_GAME_EXIT` 收到取消 → 直接终态 `CANCELLED` + ack `CANCELLED`，**不执行 autoPush**，通知“后台同步已取消”；已进入 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING` → 记 `cancelRequested=true`、journal 立即 `CANCEL_PENDING`、`cancelRunning()` **递归杀 Git 进程树并等待整树退出**，随后**只读对账远端**（`PushBatcher.reconcileCancelled`）：远端已包含本地 HEAD/该批 → journal `COMPLETED` + ack **`ALREADY_DONE`**、state `DONE`/`NO_CHANGES`、exit 0；确认进行中批次未写入远端 → journal `CANCELLED` + ack **`CANCELLED`**、state `CANCELLED`、exit 0；**超预算未完成/无法确认** → journal 保持 `CANCEL_PENDING`、ack **`CANCEL_FAILED`**、state `FAILED`、通知「取消超时，尚未确认完成；未完成批次已保留。」、exit 1。终态收到取消 → ack `ALREADY_DONE`；非 cancel action → ack `NOT_RUNNING`。**`CANCELLED` 的语义 = 进程树已清理 + 只读对账确认进行中批次未写入远端**（此前已 `PUSHED` 的旧批保留计数 k/N，不可 force 撤回）。
- **取消边界**：已成功推送的批次**不可 force 撤回**（不重写远端已推历史）；只中止**当前与后续批次**；已创建的本地提交保留、下次 `autoPush`/`AHEAD`/`retry` 续推；已应用的拉取更新不回滚。若 autoPush 在取消到达前已全部成功 → 回执 `ALREADY_DONE`（视为已完成，不能“取消”）。取消/超时**不回滚**。
- **手动命令与界面**：若存在活跃写者 helper **或未完成/取消待确认 journal**（`ACTIVE`/`TIMED_OUT`/`INTERRUPTED`/`FAILED`/`CANCEL_PENDING`），`/savesync pull|push|retry|init` 拒绝并提示“有后台 helper 正在处理（<阶段>，helperPid=…）；为避免读写冲突，暂不能执行…”等；`retry` 无参时跳过这类存档；`SaveSyncScreen` 行内追加 `· 后台同步中（<阶段>）`（存活非终态 helper，含本局 WAITING）/ `· 分片推送未完成（已推 k/N 批）` / `· 上次取消尚未完成` 并禁用手动按钮；启动补推遇到外部活跃 helper 或未完成 journal 也跳过该存档（`启动补推跳过：后台 helper 正在处理该存档…` / `启动补推跳过：存在未完成的分片推送记录…`）。
- **覆盖范围**：仅同机、同 `gameDir`、同 Windows 用户；不同实例/不同游戏目录不互通（单写者约定仍适用）；未受管/未扫到不拦截；state 文件不是安全边界（同用户可伪造；真正写入仍受 core 校验）。

### 11.5 分片推送 journal、helper 总超时、续推/续取消（T14；实现语义）

- **新配置**：`[helper].timeoutSeconds` 默认 **3600**（范围 60–86400）——helper **单次同步总超时**。**从 helper 实际开始同步（父进程退出后 / `--resume` 启动）起算，不含 `WAITING_FOR_GAME_EXIT` 阶段**；CLI `--timeout-seconds` 允许 5–86400（仅测试/E2E 仿真缩短）。到点 → 自动 `cancelRunning()` → autoPush 返回后写 journal **`TIMED_OUT`**、state 终态 **`FAILED`**（message 含超时）、托盘「后台推送超时，未完成批次已保留」→ helper 自行退出（**exit 1**）。成功/取消/失败/超时等终态后 helper 均自行退出。
- **PushJournal**：`<save>/.git/savesync/push-journal.json`（`PushJournal.defaultFile(repo)`；小 JSON、原子写 temp+ATOMIC_MOVE/回退 REPLACE、**不存存档内容/token**，在 `.git` 内、不进工作区、不被提交）。字段：`version`、`repo`、`branch`、`runId`、`planId`、`createdAt`、`updatedAt`、`phase` ∈ {`ACTIVE`,`TIMED_OUT`,`INTERRUPTED`,`CANCEL_PENDING`,`CANCELLED`,`COMPLETED`,`FAILED`}、`plannedBatches`、`plannedBytes`、`totalBytes`、`pushedBatches`、`pushedBytes`、`pendingBatches`、`remainingBytes`（= max(0, plannedBytes − pushedBytes)）、`batches[]`（`{index, sha?, files, bytes, state∈{PENDING,COMMITTED,PUSHED,CANCELLED}, pushedAtMs?}`）、`lastError`（**没有 timeoutScale 字段**）。每批 commit 后写 `sha/COMMITTED`，push 成功后标 `PUSHED` 并累计；超时/取消/失败落盘；已 `PUSHED` 不重推；**未用 git ancestry 重建**——依赖 `origin/main..HEAD` 与每次 push 成功后同步的 `refs/remotes/origin/<branch>`（同 sha 重推亦 no-op）。`markCancelled(file[,reason])`/`markResuming(file)` 供模组在无活跃 helper 时确认取消/占位。
  - `isUnfinished()` = phase ∈ {`ACTIVE`,`TIMED_OUT`,`INTERRUPTED`,`FAILED`,`CANCEL_PENDING`}；`isCancelPending()` = phase == `CANCEL_PENDING`。**终态 `COMPLETED`/`CANCELLED` 的 journal 保留在磁盘（不删除），门禁读取时忽略**；只有未完成/取消待确认的 plan 会挡门禁或弹界面；journal 随 `.git` 走。下次 fresh 同步会用新 `runId` 覆盖旧 journal；`--resume` 沿用旧 `runId`/`createdAt`；`markCancelled` 只标未 `PUSHED` 批为 `CANCELLED` 并清零 pending（不删文件）。
- **helper 参数**：`--timeout-seconds N`（默认 3600，5–86400）、`--journal-file <abs>`（默认 `<repo>/.git/savesync/push-journal.json`）、`--resume`（布尔；**仍需 `--repo` 与 `--parent-pid`=当前游戏 pid**；不写 `WAITING`、不等父进程；启动即写 state 初始 phase **`PUSHING`** → journal `ACTIVE` → 立即 `autoPush`；先补推未推提交、再提交剩余工作区改动并推送；用于“继续推送并返回”）；未实现 `--resume-plan-id`/`--run-id`。tray/通知/退出码在 resume 与正常一致。
- **取消 watcher 结果矩阵（helper 侧）**：同步中收到 cancel → **立即** journal `CANCEL_PENDING`、`cancelRunning()`，预算 = `cancelSeconds(remainingBytes)*1000` ms；预算内**成功** → journal `COMPLETED` + ack **`ALREADY_DONE`** + exit 0；预算内失败/被取消 → journal `CANCELLED` + ack **`CANCELLED`** + exit 0；**超预算未完成** → journal 保持 `CANCEL_PENDING`、ack **`CANCEL_FAILED`**、state 终态 **`FAILED`**、通知「取消超时，尚未确认完成；未完成批次已保留。」、helper 自行退出 **exit 1**（下次「继续取消并返回」）。**注意**：该强制超时路径未用真实“卡 >20s”的 Git 做端到端验证（`cancelRunning` 通常毫秒级）；`CANCEL_PENDING`/`markCancelled` 有单测，**取消超时后继续取消为设计+单测路径，E2E 待验证**。
- **journal 精度限制**：journal 不记录每条未提交文件的精确字节/路径（只计划批计数与字节和、已 commit 批的 sha/files/bytes）；未提交剩余批按工作区当时状态重新规划，`remainingBytes` 为估算；`plannedBatches` 在 resume 时按“保留批 + 新规划批”累计，可能与首次计划数不同（批边界随工作区变化）。
- **取消后的远端一致性（2026-12-30 E2E 发现 → core-h 已修复 → G 组回归 PASS → 候选 `C88F1EC6` 实机复测进行中）**：旧候选 `EC4F24BC` 实测：慢 `pre-receive` 期间取消后，`receive-pack`/hook 子进程继续运行，hook 结束后远端 `main` 仍更新（发布阻断 bug）。**修复（18:02/18:05 落盘）**：① 取消时递归杀死 **Git 进程树**并等整树退出；② 取消后做**只读远端对账**（`PushBatcher.reconcileCancelled`：`git ls-remote` + `rev-list <remote>..HEAD`）：远端已包含本地 HEAD/该批（post-receive 窗口/已推成功）→ 对账为已推送：`COMPLETED` + ack `ALREADY_DONE`、`DONE`/`NO_CHANGES`、exit 0，不得出现“已取消 + 仍待推”；确认进行中批次未写入 → `CANCELLED` + ack `CANCELLED`（**部分已推时 `pushedBatches/pendingBatches/remainingBytes` 按实际修正，不是 0**）；**对账不确定（`outcomeUnknown`，如 `ls-remote` 失败）→ ack `CANCEL_FAILED`、journal 保持 `CANCEL_PENDING`、state `FAILED`（“取消未确认：远端状态无法对账；未完成批次已保留”）、exit 1，不宣称已取消**。回归：G-03（慢 pre-receive 取消→等过 hook→远端/origin main 不变、无残留进程、本地提交保留、重试成功）、G-04（post-receive 对账为已推送→重试 noChanges 不重复 push）**均 PASS**（`run-g5-180549`，G-01..G-04 全 PASS）。**以修复后新候选 `C88F1EC6…` 的 E2E 实机复测与最终全量为准；修复前不得声称取消后远端一定不变，实机复测通过前也不写“实机已确认”。**
- **`HelperTimeouts`（mod/helper 共用，纯逻辑）**：`resumePushSeconds(remainingBytes) = clamp(30 + ceil(bytes / 524288), 30, 3600)`（字节每 512 KiB 加 1 秒）；`cancelSeconds(pendingBytes) = clamp(20 + ceil(bytes / (16*1024*1024)), 20, 180)`（每 16 MiB 加 1 秒）。
- **门禁顺序（最终，`OpenGateCoordinator.tryIntercept`）**：点击受管存档 →
  1. 若 journal `phase == CANCEL_PENDING` → **「上次取消尚未完成」**界面（`PendingPushScreen(cancelPending=true)`；窗口标题 `SaveSync · 分片推送`）：按钮「继续取消并返回」——helper 活跃则发取消（新 requestId）并最多等 `cancelSeconds`；无 helper → 把 journal 标 `CANCELLED`；无论结果返回列表（不打开世界）；若再次超时保持 `CANCEL_PENDING` 回列表；Esc/等待中离开也保持待确认；journal 缺失/已终态视为完成返回；写失败 → 「无法继续取消」+「重试」「返回存档列表」。
  2. 否则若存在**活跃写者 helper**（`HelperConflict.isActiveBlocker`：非终态、存活、且不是“本进程自己的 `WAITING`”）：外部遗留 `WAITING` 或任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`（含本进程 resume helper）→ 原冲突界面（等待/取消后台推送；取消 ack 超时则 journal 保持 `CANCEL_PENDING`，回列表；下次点击优先显示「上次取消尚未完成」）。
  3. 否则若 journal 未完成（`ACTIVE`/`TIMED_OUT`/`INTERRUPTED`/`FAILED`，helper 已死/无）→ **「分片推送未完成」**界面（`PendingPushScreen(cancelPending=false)`）：显示「已推 k/N 批，剩余 m 批约 X，预计继续推送约 T」；按钮仅「继续推送并返回」「取消推送」（+Esc 返回不改 journal）。
     - **继续推送并返回**：`runtime.startResumeHelper(save)` → helper `--resume --timeout-seconds <resumePushSeconds> --journal-file <abs> ...`（detach、不等待），返回存档列表；**下次点击走活跃 helper 冲突界面**（resume helper `PUSHING`）；helper 完成后再次点击按终态（完成→正常门禁；再超时/失败→再次本界面）。启动前 journal 已终态/已有活跃 helper → 不改 journal、回列表再点；启动失败 → 「无法启动后台续推」+「重试」「返回存档列表」（journal 不变）。
     - **取消推送**：无活跃 helper → journal 标 `CANCELLED`（未推批→`CANCELLED`，pending/remaining→0）并返回列表，不打开世界（下次正常门禁）；若检测到 helper 活跃 → 不改 journal，回列表重新点击走冲突界面；写失败 → 「无法取消未完成的分片推送」（journal 不变）。
  4. 否则无未完成 journal → 正常同步门禁（`autoPull=false`/`enabled=false` 时在①②③之后直接放行）。
- **边界**：已推批次不可 force 撤回；取消只中止当前/后续批次；本地提交保留；**下次正常门禁/autoPush/`--resume` 可能补推剩余本地提交与剩余工作区改动**（彻底不自动推可关 `autoPush`）；未提交剩余批次的 journal 精确字节可能简化（见测试报告/HELPER-NOTES）。最终 UI 文案/日志以落盘代码与 `HELPER-NOTES.md` 为准。

---

## 12. 2026-12-30 追加需求（v0.12.0 T15–T21）：归档重开（Archive & Reopen）

> **权威契约：[ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md)（v1）+ 实现补充（[ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)）**。本节为 CONTRACT 内的摘要，与实现不一致处以 ARCHIVE-REOPEN.md/实现为准；变更须同步 lead + owner。用户流程见 [USER-GUIDE](USER-GUIDE.md#归档重开archive--reopen)；部署/权限见 [DEPLOYMENT](DEPLOYMENT.md#归档重开archive--reopen部署与仓库设置)、[SECURITY](SECURITY.md#归档重开archive--reopen的安全说明t20)。

### 12.1 配置（+2 键，总 32）

| 键 | 默认 | 范围 | 语义 |
| --- | --- | --- | --- |
| `[archive].enabled` | `true` | — | 是否启用归档重开：`false` 时 `/savesync archive` 提示禁用（聊天栏）、**不做**远端 seq 预检/不提示 ADOPT；**任何非终态 archive op 仍会被 `ArchiveBlockScreen` 挡**（即使 autoPull=false/enabled=false） |
| `[archive].chunkTimeoutSeconds` | `1800` | 60–7200 | worker 在**游戏进程退出后**的每步/每片/每轮询超时（秒）；**父进程存活时不设超时**（约 24 h 上限）；超时→保存 state（保持 active 原 phase）退出，下次续跑（不判失败、不改 main） |

### 12.2 固定名字与命名（`ArchiveNaming`）

- 序号文件：`savesync-archive-seq.txt`（存档根目录、受管/随提交；十进制非负整数，缺失/非法按 0；成功=seq+1；失败/取消不改本地文件、不改 main）。
- Workflow：存档仓默认分支 `.github/workflows/savesync-archive.yml`（name `SaveSync Archive`；run-name `SaveSync Archive <tag>`）；**模组源码仓不保留该 workflow**，模板/参照 `scripts/archive-workflow/savesync-archive.yml`。
- Tag：`<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`；`seq`=本次分配旧序号、`C_sha`=单提交 C 的 40 位小写 SHA、`tagUser`=`git config user.name` 清洗（当前 `SaveSync`；**非 GitHub 登录名**；非法字符→`-`、去首尾、压缩、截断 32、空→`SaveSync`；原始名字写 Release notes `requester`）、时间=发起时本机本地时间（`op.createdAtMs`，分钟精度）。工作流校验允许测试用 `test-<id>-` 前缀。
- Release 资产：`<seq>-part-001.zip`、`<seq>-part-002.zip`…、`<seq>-SHA256SUMS.txt`（`sha256sum` 标准格式，仅列分片）。
- 临时 ref：`refs/savesync-archive/<runId>`（成功后删；失败清理）；stateDir `<gameDir>/config/savesync/archive/`（`<repoKey>.op.json`，`repoKey`=`HelperIpc.repoKey`；`worker.lock` 两行 `pid`/`startedAtMs`；终态 op 保留）；日志 `<gameDir>/logs/savesync-archive.log`；worker 入口 `dev.savesync.archive.ArchiveWorkerMain`；队列：非终态 op 按 `createdAtMs` 升序单进程串行，无待办退出；抢锁失败约 6 s 重试后退出。

### 12.3 单提交 C 与 zip

- C 是**无父（root）commit**：tree = 当前受管工作树 + `.github/workflows/savesync-archive.yml`（保留）+ `savesync-archive-seq.txt`=`seq+1`；不含 `.git`；git plumbing 构造（临时 index/`write-tree`/`commit-tree`），不 checkout 旧历史；SHA 发布前已知；tag/Release/main 最终都指向 C；成功后本地 `reset --hard C`。
- zip = C 的受管快照，**排除 `.git/`、`.github/`、`savesync-archive-seq.txt`**；voxy/日志/session.lock 等沿用受管排除；由 `git archive --format=zip` 生成（含目录条目，非 git bundle）。

### 12.4 `ArchiveOp`（state；无独立 `outcome`/`unknown` 字段）

- `mode`：`ARCHIVE` | `ADOPT`。
- `phase`：`QUEUED`/`PREPARING`/`UPLOADING_CHUNKS`/`DISPATCHED`/`WAITING_RELEASE`/`RELEASE_READY`/`FORCE_PUSHING`/`FINALIZING`/`COMPLETED`/`FAILED`/`CANCELLED`；`active()`=非终态；终态=`COMPLETED`/`FAILED`/`CANCELLED`；终态 op 保留不删。
- 结果语义：**成功=`COMPLETED`；明确失败=`FAILED`+`failureReason`；超时/被杀/可重试网络失败=保持 active 原 phase、不写失败结论**（保存 state 退出→下次续）。`CANCELLED` 仅确认前/未开始。
- 字段（实现补充，详见 ARCHIVE-CORE-NOTES）：`repoPath, saveName, mode, phase, seq, reservedSeq, branch, runId, tagName, targetSha, stagingRef, originUrl, owner, repo, partMib, chunkBytes, plannedChunks, chunkShas, chunksPushed, stagingFinalPushed, dispatchSent, dispatchAttempts, lastDispatchAtMs, githubRunId, runUrl, releaseId, releaseUrl, localSeqBefore, localHeadBefore, remoteMainBefore, localHeadAfter, seqAfter, backupPath, tmpPath, subStage, createdAtMs, updatedAtMs, failureReason, message`。

### 12.5 公开 API（`dev.savesync.archive`，详见 ARCHIVE-REOPEN.md §7 与实现）

```java
public final class ArchiveStore {
  static Path stateDir(Path gameDir);
  static ArchiveOp read(Path gameDir, Path repoOrSaveDir);
  static List<ArchiveOp> list(Path gameDir);
  static ArchiveOp enqueueArchive(Path gameDir, Path saveDir, String saveName) throws ArchiveException;
  static ArchiveOp enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq, String remoteMainSha) throws ArchiveException;
}
public final class ArchiveOp { /* repoPath(), saveName(), mode(), phase(), seq(), reservedSeq(), tagName(), targetSha(), runId(), backupPath(), failureReason(), active(), completed(), failed(), … */ }
public final class ArchiveRemote {
  static final class RemoteInfo { int seq; String mainSha; boolean seqPresent; }
  static RemoteInfo read(Path repo, String branch, String tokenFile) throws ArchiveException;
  static int readLocalSeq(Path repo);
}
```

- worker 正式 argv：`--game-dir <abs> --parent-pid <pid> --timeout-seconds <N> --token-file <abs> --token-env <NAME> --tray true --workflow savesync-archive.yml --branch <目标分支> --dispatch-ref main --allowed-remote <managedRemote>…`（+ `--push-blocked-remote`/`--allow-public-remote-sync`；测试用 `--api-base/--owner/--repo/--part-mib/--chunk-bytes/--poll-ms/--tray false/--no-parent-wait/--log-file/--dwell-seconds`）；token 仅经 `--token-file`/env，不进 argv 输出/日志/state。
- `ArchiveRemote.read`：本地/`file://` origin 用 `git ls-remote` + `git -C <origin> show <sha>:savesync-archive-seq.txt`；GitHub 用 REST `GET /git/ref/heads/<branch>` + `GET /contents/savesync-archive-seq.txt?ref=<branch>`（raw；404→seq=0/absent；认证/网络/分支不存在→`ArchiveException`）；不 fetch 全仓。

### 12.6 流程与门禁

- **ARCHIVE**：`/savesync archive <名>` 校验（DISABLED→NOT_IN_WORLD→NO_TARGET→TARGET_NOT_FOUND→TARGET_NOT_MANAGED→TARGET_IS_CURRENT_WORLD→ALREADY_ARCHIVING→ACTIVE_HELPER→UNFINISHED_JOURNAL；红字不开窗）→ `ArchiveConfirmScreen`（5 s：`HOLD_MS=5000` 从建窗起算；按钮 `继续（N 秒）`→`继续`）→ 写 op `QUEUED`（预留 seq）+ 启动 worker；**确认后不可取消** → `PREPARING`（安全前置复核：受管/allowlist、无活跃 helper/journal/session.lock 可锁、worktree clean、HEAD 含 workflow、remote main 是本地 HEAD 祖先；否则 FAILED 无远端副作用；读 seq；构造 C）→ `UPLOADING_CHUNKS`（临时 ref 分片链，`--chunk-bytes` 默认 256 MiB；每片成功落盘；重跑 ls-remote 跳过/续传/从 0；仅临时 ref force）→ `DISPATCHED`/`WAITING_RELEASE`（dispatch workflow，`ref`=dispatch-ref；inputs：`target_sha`=C、`source_ref`=stagingRef、`archive_seq`=seq、`tag_name`、`requester`、`part_mib`、`run_id`；按 display_title `SaveSync Archive <tag>` 复用；轮询约 5 s；成功后查 `releases/tags/<tag>` 且至少 1 个 `<seq>-part-` 附件并校验 part+SHA256SUMS 存在 → `RELEASE_READY`）→ `FORCE_PUSHING`（`git push --force origin C:refs/heads/<branch>`；重试先 ls-remote==C 跳过）→ `FINALIZING`（本地 reset --hard C；校验 HEAD==C/seq==seq+1/clean；删 staging ref best-effort）→ `COMPLETED`。`DISPATCHED`/`WAITING_RELEASE` 失败：清临时 ref/半成品 release/tag → `FAILED`，不改 main，**绝不强推**。
- **ADOPT**（其他设备 remote seq > local seq）：`ArchiveMismatchScreen` → 「强行覆盖本地并继续」→ `enqueueAdopt` + worker → `git clone --depth 1 --single-branch --branch <branch>` 到 `<gameDir>/savesync-archive-tmp/<repoKey>-<runId>` → 校验 HEAD==remoteMainSha、seq==remoteSeq、root、非空 → 旧存档整目录备份 `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>` → 换入 → 校验 → `COMPLETED`；失败回滚；中断续跑；确认后不可取消；备份不自动删除。
- **门禁顺序（`OpenGateCoordinator.tryIntercept`）**：⓪ 活跃 archive op（非终态；任何开关）→ `ArchiveBlockScreen`（最高优先；不 startSync/openWorld）；① journal `CANCEL_PENDING`；② 活跃写者 helper；③ 未完成 journal；④ `archive.enabled && enabled && autoPull` → `ArchiveCheckingScreen`（异步只读 `ArchiveRemote.read`）→ `remoteSeq > localSeq` → `ArchiveMismatchScreen`；相等/均 0/缺失 seq → ⑤；读取失败/超时 → 交回 ⑤（20 s 更新检查会报连接错误/超时，不误开）；预检期间取消 → 回列表；⑤ 原同步门禁。`archive.enabled=false`：不做 ④；`autoPull=false`/`enabled=false`：不做 ④，但 ⓪①②③ 仍执行。
- 手动命令守卫：`/savesync pull|push|retry|init` 对活跃 archive op / 活跃 helper / 未完成 journal 拒绝；`SaveSyncScreen` 归档状态/按钮禁用（以实际实现为准）。

### 12.7 Workflow（存档仓 `.github/workflows/savesync-archive.yml`）

`name: SaveSync Archive`；`run-name: SaveSync Archive <tag>`；仅 `workflow_dispatch`；`permissions: { contents: write }`；`runs-on: ubuntu-latest`；`timeout-minutes: 120`；同 tag concurrency 串行（不取消进行中）；唯一外部 action `actions/checkout@v4`（未 pin SHA）；依赖 python3 标准库（JSON 校验/流式上传/notes）、gh（API；`GH_TOKEN=github.token`）；curl 不再需要。校验 → checkout C（HEAD==target、root commit、含 workflow+seq==seq+1）→ `git archive --format=zip HEAD -- . ':(exclude).github' ':(exclude)savesync-archive-seq.txt'` → 分片 `split` → `SHA256SUMS` → 校验（每片 `< 2,147,483,648` 且 ≤part_mib、片数≤999、cat 重组 SHA 一致、tag/release 不存在）→ **v3 发布：先 API `POST /git/refs` 建 `refs/tags/<tag>`→C → `POST /releases` 建 draft 并直接从响应取 id → python3 流式上传资产（uploads.github.com；先 parts 后 SHA256SUMS；重试 4 次）→ `GET /releases/<id>/assets` 核对 name/size/state/digest → `PATCH draft=false` 发布 → `GET /releases/tags/<tag>` 核对 + `ls-remote tag==C` → 摘要 JSON**；失败 trap 删除同名 release（含 draft/已发布）与**仅指向 target 的 tag**、复查；不删临时 ref（worker 负责）。`GITHUB_TOKEN` 仅 workflow 内使用；PAT 不传入。模板 `scripts/archive-workflow/savesync-archive.yml`（v3 49,120 B/`a8e74d6d…`）。Release notes/恢复步骤详见 ARCHIVE-WORKFLOW-NOTES。

### 12.8 测试/验收与未验证（以报告为准）

- 自动化：`ArchiveStoreTest`/`ArchiveRemoteTest`/`ArchiveNamingTest`、`ArchiveWorkerHarnessMain`（JDK HttpServer mock API + 本地 bare，不触网、不进默认 gradle test）、`ArchiveGatePolicyTest`/`ArchiveCommandPolicyTest`/`ArchiveConfirmTimingTest`/`ArchiveLauncherTest`、`ArchiveReopenAcceptanceTest`（+`ArchiveMockGitHub`/`ArchiveReopenSupport`）；workflow 真实测试（`test-` 前缀 tag/release + `refs/savesync-archive/test-*`，不改 main）；E2E 实机（e2e-h）。
- **真实 Structure-1 正式归档/Release/Actions/force push 仅 lead 批准后执行**；`outcome` 无独立字段；真实 Actions 失败清理/权限/大资产/超时、ADOPT 真实回滚、`actions/checkout@v4` 未 pin 等未完全实测——见 ARCHIVE-TEST-REPORT / ARCHIVE-WORKFLOW-NOTES / E2E-REPORT / 最新报告，不预先写通过。
