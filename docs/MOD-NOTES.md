# SaveSync 模组说明（MOD-NOTES）

适用范围：NeoForge 1.21.1 / 21.1.268、Java 21、`modId=savesync`、`mod version 0.1.0`（单人客户端自动同步 + 手动命令/界面）。
本文只描述 **mod 侧**（`dev.savesync` 除 `core` 包外的生产代码、客户端、Mixin、资源）与使用方式；core 的同步状态机、分片/分批、排除规则细节见 `docs/CONTRACT.md`、`docs/ARCHITECTURE.md`、`docs/EVENT-TIMING.md` 与 core-h 的 `docs/CORE-NOTES.md`（若尚未落盘，以 core-h 交接报告和 `test-logs/` 为准）。存档仓库的初始化/导入由 seeder-h 负责（`docs/SAVE-REPO-IMPORT.md`；若尚未落盘，以 seeder-h 报告和 `test-logs/seed/` 为准）。

---

## 1. 交付物与安装

| 项目 | 路径 / 说明 |
|---|---|
| 构建产物 | `build/libs/savesync-0.1.0.jar`（普通 jar，不 jarJar 任何依赖；Mixin 注解仅 `compileOnly`） |
| 安装位置 | `<实例>/mods/savesync-0.1.0.jar` |
| 配置文件 | `<实例>/config/savesync-common.toml`（NeoForge `ModConfig.Type.COMMON`；首次启动自动生成，值=默认值） |
| 日志文件 | `<实例>/logs/savesync.log`（UTF-8，已脱敏；含 `[CORE]` 过程行与 `[INFO]/[WARN]/[ERROR]` 摘要） |
| 游戏日志 | `<实例>/logs/latest.log` / 启动 stdout；过滤 `[SaveSync]` 或 `de.sa.SaveSyncMod` |
| 语言文件 | jar 内 `assets/savesync/lang/zh_cn.json`、`en_us.json`（键完全对齐；配置界面与标题/暂停按钮） |
| Mixin 配置 | jar 内 `savesync.mixins.json`（仅 `client` 列表：`WorldOpenFlowsMixin`），`META-INF/neoforge.mods.toml` 的 `[[mixins]] config="savesync.mixins.json"` 已打包（见 §11 验证） |

构建（本机镜像环境；正常网络去掉 `-I` 即可）：

```powershell
$env:JAVA_HOME='D:\JDK\jdk-21.0.11.10-hotspot'
.\gradlew.bat -I .\tools\init-mirrors.gradle compileJava jar --console=plain
```

构建后可用 `jar tf build/libs/savesync-0.1.0.jar` 确认包含 `savesync.mixins.json`、`assets/savesync/lang/*.json`、`dev/savesync/mixin/WorldOpenFlowsMixin.class`、`dev/savesync/client/*.class` 及打包后的 `META-INF/neoforge.mods.toml`（含 `[[mixins]]`，描述已展开为 gradle.properties 的最终文案）。

### 1.1 代码组成（mod 侧）

| 文件 | 职责 |
|---|---|
| `SaveSyncMod` | 公共入口：注册 COMMON 配置、创建/安装 `SaveSyncRuntime`、注册 `/savesync` 命令；仅客户端在 `FMLCommonSetupEvent` 调 `runtime.start()` |
| `client/SaveSyncClient` | **仅 `Dist.CLIENT`**：`IConfigScreenFactory`（Mods 菜单 Config）、标题/暂停菜单按钮、聊天反馈（切主线程）、`ServerStoppedEvent` → `runtime.onWorldStopped(saveDir)` |
| `client/SaveSyncScreen` | 存档管理界面：扫描分类列表 + 拉取/推送/重试/初始化；脏工作区确认（强制合并/覆盖二次确认/保留本地/取消） |
| `client/SyncGateScreen` | 打开受管世界前的同步门禁界面：同步中 / 脏工作区确认 / 错误（重试、返回、仅白名单情形可“仍要进入（不同步）”） |
| `client/OpenGateCoordinator` | 门禁状态机：Mixin 拦截 → 后台 `startSync` → 结果决策 → `enterWorld` → 重入放行；取消/失败/离线跳过复位 |
| `mixin/WorldOpenFlowsMixin` | 注入 `WorldOpenFlows.openWorld(String, Runnable)` HEAD（`cancellable`、`require = 0`），调用 `OpenGateCoordinator.tryIntercept` |
| `mod/SaveSyncRuntime` | 运行时编排：单 worker 串行、服务缓存、扫描快照、世界会话、`onWorldStopped`、启动补推、shutdown hook、日志/反馈 |
| `mod/SaveSyncConfig` / `SyncSettings` | TOML 键定义 / 不可变配置快照与策略映射 |
| `mod/TokenProvider` | token 读取（env → 系统属性 → 独立文件），不打印、不落日志、拒绝读取位于存档/扫描根内的 token 文件 |
| `mod/ScanRoots` / `ScanSnapshot` / `ScannedSave` / `SaveSelector` | 扫描根解析（当前实例 + PCL 多版本 + 额外目录）、快照、选择器（名称/1 起始序号/路径） |
| `mod/OpenPolicy` | 门禁纯逻辑决策：PROCEED / NEEDS_CONFIRM / BLOCKED；强制合并/覆盖/保留本地可用性；**离线继续白名单** |
| `mod/SyncMessages` | core DTO → 中文反馈文本（结果/推送/初始化/状态） |
| `mod/SaveSyncCommands` | `/savesync help|status|scan|list|pull|push|retry|init|config` |

线程模型：客户端主线程/服务器线程只做状态判断与提交，**不做 Git/哈希/网络**；所有同步/扫描在唯一的守护 worker 线程（`savesync-worker`）串行执行；聊天反馈由 `FeedbackSink` 切回客户端主线程（`Minecraft.execute`）；`ServerStoppedEvent` 监听器在**服务器线程直接**调 `runtime.onWorldStopped`（不经过 `mc.execute`，避免直接退出游戏时任务队列不 drain 而丢失自动推送）。

---

## 2. 安全边界与默认仓库（重要）

- **默认受管白名单（`remotes.managedRemotes`）只有一个：默认公开存档仓 `https://github.com/Mr-J-D-J/Structure-1.git`**（`RemotePolicy.DEFAULT_SAVE_REPO`；所有者明确选择公开存档，**不属于** `known-public`，按普通 allowlist 仓正常同步）。注意：推到该仓的存档内容对可访问该仓的人公开可见（适用 GitHub 仓库的使用/大小限制）。
- **模组源码仓 `https://github.com/Mr-J-D-J/save-sync-mod.git` 属于 `known-public`（`RemotePolicy.KNOWN_PUBLIC_REPOS`，当前唯一成员）**：
  - **不在**默认 `managedRemotes` 里；
  - 即使被手动写进 `managedRemotes`，默认（`security.allowPublicRemoteSync=false`）也会被归类为 `公开/禁写仓库`，**拒绝 pull/push/init**；
  - 只有显式把 `allowPublicRemoteSync` 设为 `true` 才会解除对 known-public（模组源码仓）的写保护 —— 不建议把存档推进代码仓；
  - `pushBlockedRemotes` 里的仓库在任何开关下都**永远禁写**（优先于 allowlist 与 `allowPublicRemoteSync`）。
- `security.allowPublicRemoteSync` **只作用于 known-public 列表（当前仅模组源码仓 `save-sync-mod`）**，不会拦默认 allowlist 中的公开存档仓 Structure-1（其 `false` 时 Structure-1 仍是 `MANAGED`，可正常 pull/push）。
- 只有 `origin` 的 **fetch URL 与 push URL 都命中 allowlist 且未被禁写** 的存档才是 `MANAGED`（受管）；其余存档**只读展示、绝不修改**。
- 没有 `.git` 的存档**不会自动 `git init`**；`/savesync init` 也只接受已受管存档（不会自动建仓/改 remote）。
- 非受管存档、world 打开中的存档、PUBLIC/禁写仓：所有同步按钮禁用；命令也拒绝（core 侧另有 `worldActive` + `session.lock` 双保险）。
- 目录/远端归一化由 core `RemotePolicy` 完成：HTTPS 带/不带 `.git`、用户名、大小写，SSH `git@host:owner/repo`、`ssh://`（含端口），`git://`，以及本地绝对路径 / `file:///`（便于测试与本地 bare 远端）。含密码/ token 的 URL 直接判为不可用（`null`），不会进入仓库身份或日志。**提交远程时请不要把 token 写进 remote URL**（用 §6 的 token 机制）。

---

## 3. 扫描范围与分类

扫描根（`ScanRoots.resolve`，全部只读，不创建/不修改目录）：

1. 当前实例：`<gameDir>/saves`（`scan.includeGameSaves`，默认 `true`）；
2. 其他版本（`scan.includePclVersionSaves`，默认 `true`）：
   - 若 `gameDir` 位于 `.../versions/<版本>`（PCL2 布局），扫描 `versions/*/saves` 的全部同级版本；
   - 另外扫描 `<gameDir>/versions/*/saves`（官方启动器布局）；
3. `scan.extraSaveRoots`：每个条目是一个 **saves 目录**（直接包含各存档文件夹），相对路径相对 `gameDir`；不存在/不是目录 → 告警并忽略，不报错。

根目录按绝对规范路径去重（Windows 大小写不敏感），当前实例永远排最前；每个存档归属“最深的匹配根”。`gameDir` 在正式环境是 `.minecraft`，在开发环境是 `run/`；PCL 的 `versions/<版本>` 实例可直接作为 `gameDir`。

> 默认 `includePclVersionSaves=true` 会扫到 PCL 下所有其他版本的 saves（可能很多、且与当前存档无关）。E2E 测试实例为减少干扰设为 `false`（只扫当前实例 7 个存档）。真实使用可保留默认，或设为 `false` 只扫当前实例 + `extraSaveRoots`。

`/savesync list` 与界面把每个存档归为五类之一（`SaveKind`）：

| 分类 | 含义 | 可操作 |
|---|---|---|
| `受管 · 可同步`（MANAGED） | 有 `.git`，`origin` fetch+push URL 均命中 allowlist 且未禁写 | 是（唯一可同步类别） |
| `未接管 · 无 .git` | 目录存在但没有 `.git` | 否，仅展示 |
| `未接管 · 远程不在 allowlist` | 有 `.git` 但 origin 缺失/不匹配/探测失败于策略 | 否，绝不触碰（不 fetch、不 pull、不 push、不 init） |
| `公开/禁写仓库 · 拒绝写入` | 命中 allowlist 但属于 known-public（模组源码仓）或 `pushBlockedRemotes` | 否，仅展示 |
| `探测失败（仅展示）` | 疑似 `.git` 但 git 不可用/损坏/URL 非法等 | 否，仅展示原因 |

只有 `MANAGED` 会出现在 `managedSaves()`，用于门禁、自动推送兜底与启动补推。

---

## 4. 配置键（`config/savesync-common.toml`）

值每次操作重新读取快照（`SaveSyncConfig.snapshot()`），因此**保存配置（或改 TOML）后下一次门禁/操作即生效，无需重启**；已打开的世界会话沿用进入时的状态。配置界面：**Mods → SaveSync → Config**（NeoForge `ConfigurationScreen`，键 `savesync.configuration.*`，中英 lang 已提供）。

### `[general]`

| 键 | 默认 | 说明 |
|---|---|---|
| `enabled` | `true` | 总开关。`false`：不自动拉取、不自动推送、不拦截打开世界，并隐藏标题/暂停菜单入口；**手动 `/savesync pull|push|retry|init` 仍可显式执行**（`status/scan/list/config` 始终只读可用） |
| `autoPull` | `true` | 打开受管存档世界前自动 fetch + 安全拉取（世界尚未打开时执行；失败/脏工作区不自动进入） |
| `autoPush` | `true` | 受管世界退出、集成服务器完全停止且 `session.lock` 释放后自动 commit + push（**不依赖 `autoPull` 是否开启**，见 §7.3） |
| `notifyInChat` | `true` | 聊天栏提示进度/结果（同时写日志）。`ERROR` 级别始终尝试提示；在标题界面/无玩家时只写日志 |

### `[remotes]`

| 键 | 默认 | 说明 |
|---|---|---|
| `branch` | `"main"` | 同步分支（`origin/<branch>`） |
| `managedRemotes` | `["https://github.com/Mr-J-D-J/Structure-1.git"]` | 受管仓库白名单（allowlist）。默认含公开存档仓 Structure-1（所有者明确选择公开）；可追加其他存档仓（公开或私有均可，只要在 allowlist 中；HTTPS/SSH 写法均可）；本地 bare/测试可填绝对路径或 `file:///...`；非法条目忽略并告警 |
| `pushBlockedRemotes` | `[]` | 额外禁写名单；任何情况下都优先拒绝写入（即使 `allowPublicRemoteSync=true`） |

### `[scan]`

| 键 | 默认 | 说明 |
|---|---|---|
| `includeGameSaves` | `true` | 扫描 `<gameDir>/saves` |
| `includePclVersionSaves` | `true` | 扫描 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves` |
| `extraSaveRoots` | `[]` | 额外 saves 目录列表（每个条目直接包含存档文件夹）；相对 `gameDir`；不存在则告警忽略 |

### `[dirty]`（默认安全：不静默丢弃/覆盖本地未提交改动）

| 键 | 默认 | 可选值 | 说明 |
|---|---|---|---|
| `sameCommit` | `"confirm"` | `confirm` / `keep_local` / `overwrite_local` | 本地==远端但工作区脏（CASE 2）时：`confirm`=弹确认；`keep_local`=保留本地不拉取并进入；`overwrite_local`=丢弃本地未提交改动对齐远端（危险） |
| `behind` | `"confirm"` | `confirm` / `keep_local` / `force_merge` / `overwrite_local` | 本地落后远端且脏（CASE 4）：`confirm`=弹确认；`keep_local`=保留本地不拉取；`force_merge`=stash→reset→stash pop（冲突时保留 stash 并停止，不丢数据，危险）；`overwrite_local`=丢弃本地改动对齐远端（危险） |

- `confirm` 时门禁界面会展示“强制合并 / 覆盖本地（危险，二次确认）/ 保留本地并进入 / 取消并返回”；界面**绝不静默覆盖**；须在配置里显式改成危险策略才会自动执行，执行前会在聊天栏/日志给出 ⚠ 警告。
- 未知值回退 `confirm`；`hasDestructiveAutoPolicy()` 会在 `/savesync config` 输出 ⚠。
- `HISTORY_MATCH`（工作区=本地历史旧树且本地落后）默认不自动改动，返回 `KEPT_LOCAL` 并提示；可手动 `--merge`/`--overwrite`。

### `[git]`

| 键 | 默认 | 说明 |
|---|---|---|
| `authUsername` | `"x-access-token"` | HTTP Basic 用户名（GitHub fine-grained token 可任意非空） |
| `tokenEnv` | `"SAVESYNC_GITHUB_TOKEN"` | 读取 token 的环境变量名（最高优先级） |
| `tokenFile` | `"config/savesync-token.txt"` | 独立 token 文件（相对 `gameDir` 或绝对路径）。**不得位于任何扫描根/存档目录内**，否则拒绝读取；≤8 KiB；取第一行非空且非 `#` 注释内容；UTF-8（可带 BOM） |
| `gitExecutable` | `"git"` | **保留键**：当前 core 固定使用 PATH 中的 `git`，此值暂不生效 |
| `fetchTimeoutSeconds` | `300`（30–3600） | fetch 超时 |
| `pushTimeoutSeconds` | `1800`（60–7200） | 单批 push 超时 |

### `[storage]`（MiB；换算为字节防溢出）

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `largeFileThresholdMiB` | `40` | 1–4096 | ≥ 该大小的非排除文件走内容寻址分片上传（manifest 在 `.sync-chunks/`） |
| `chunkSizeMiB` | `20` | 1–1024 | 单块大小（应小于分片阈值） |
| `pushBatchMiB` | `512` | 1–4096 | 单批 commit+push 字节上限（远低于 GitHub 2 GiB/次限制） |
| `pushBatchMaxFiles` | `1500` | 1–1000000 | 单批 commit+push 文件数上限 |

### `[exclude]`、`[ui]`、`[security]`

| 键 | 默认 | 说明 |
|---|---|---|
| `exclude.extraPatterns` | `[]` | 追加 gitignore 风格排除；内建排除（`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.log`、`*.tmp`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db` 等）不可删除；不要排除 `.sync-chunks/` |
| `ui.showTitleScreenButton` | `true` | 标题界面左下“SaveSync 存档同步”按钮（`enabled=false` 时隐藏） |
| `ui.showPauseMenuButton` | `true` | 暂停菜单“SaveSync”按钮（世界打开时当前存档只读） |
| `security.allowPublicRemoteSync` | `false` | 是否解除 known-public 硬闸（**只影响模组源码仓 `save-sync-mod`**，不影响 allowlist 中的公开存档仓 Structure-1）；开启后还须把 `save-sync-mod` 加入 allowlist 才会向其同步，不建议 |

> 重要：**`savesync-common.toml` 中没有任何 token 值键**。不要手工把 token 写进 TOML/remote URL/命令参数。

---

## 5. 命令（`/savesync`，单人/局域网集成服务器；OP/单人作弊均可）

命令只做解析与提交；同步在 worker 线程执行，结果经服务器线程回到聊天栏。**世界打开期间**对当前世界对应存档的 `pull/push/retry/init` 会被拒绝（“当前正在世界中打开”）；`status/scan/list/config` 只读可用；其他存档仍可操作。

| 命令 | 行为 |
|---|---|
| `/savesync` 或 `/savesync help` | 帮助 |
| `/savesync status [存档]` | 只读：配置摘要、当前受管世界/离线会话、最近操作摘要、扫描统计；指定存档时给其本地状态（不联网；core `status()`） |
| `/savesync scan` | 只读重新扫描全部扫描根，更新快照（门禁/自动推送兜底/界面共用） |
| `/savesync list` | 重新扫描并逐条列出分类、根目录标签、原因、origin（脱敏） |
| `/savesync pull [存档] [--merge\|--overwrite\|--keep-local\|--force]` | fetch + 安全评估/拉取（仅受管；默认遇脏工作区需确认） |
| `/savesync push [存档]` | 提交并推送本地改动（`autoPush`；仅受管；世界打开时禁止） |
| `/savesync retry [存档]` | 补推上次失败遗留的本地提交（`pushPending`）；无参且当前无打开世界 → 对所有受管存档尝试；无遗留时会提示改用 `push` |
| `/savesync init <存档>`（或当前打开世界对应存档） | 显式初始化/受管排除清理/首次基线（仅已受管仓库；不自动 `git init`、不改 remote） |
| `/savesync config` | 当前配置摘要、归一化 allowlist/禁写名单、token 来源（**不显示 token 值**）、日志/配置文件路径 |

**存档选择器**（`pull/push/retry/init` 的“存档”参数）：

- 纯数字 → `1..N` 的 **1 起始序号**（与 `/savesync list` 的顺序一致，按根顺序 + 根内名称排序）；
- 含 `/`、`\` 或 `:` → 路径（相对路径相对 `gameDir`）；
- 其他 → 存档名（大小写不敏感）；重名时返回错误并列出候选序号/路径，**绝不随便选第一个**；
- 省略时：当前打开的受管世界对应存档（`pull/push/retry/init`）；`pull` 在无打开世界时必须指定；`retry` 无打开世界且无参 → 全部受管存档；`init` 无打开世界且无参 → 报错提示指定。

`pull` 标志映射（`SyncOptions`）：

| 标志 | 有效决策 | 说明 |
|---|---|---|
| 无 | `ASK`（受配置 `dirty.*` 影响） | 安全默认：脏工作区返回 `NEEDS_CONFIRM` 且零改动 |
| `--keep-local` | `KEEP_LOCAL` | 不拉取、保留本地并提示；可继续进入（退出后 push 可能因分叉失败，安全保留提交） |
| `--merge` | `FORCE_MERGE` | `BEHIND_DIRTY`/`HISTORY_MATCH` 时 stash→reset→stash pop；冲突保留 stash 并停止（`STASH_CONFLICT`） |
| `--overwrite` | `OVERWRITE_LOCAL` | 丢弃本地未提交改动对齐远端（危险；命令即明确授权，无二次确认） |
| `--force` | `force=true` 快捷方式 | 仅 `BEHIND_DIRTY`→`FORCE_MERGE`、`UP_TO_DATE_DIRTY`→`OVERWRITE_LOCAL`；其他状态不产生强制动作 |

标志只能选一个；未知 `--xxx` 报错。

示例：

```
/savesync list
/savesync status SyncE2E
/savesync pull SyncE2E
/savesync pull SyncE2E --keep-local
/savesync push SyncE2E
/savesync retry
/savesync config
```

命令的聊天回显只出现在客户端聊天栏（需截图/自动化取证）；core 动作、扫描、门禁、自动推送摘要同时写入 `<实例>/logs/savesync.log`。

---

## 6. Token 配置与安全

读取顺序（命中即停，`TokenProvider`）：

1. 环境变量 `general.tokenEnv`（默认 `SAVESYNC_GITHUB_TOKEN`）；
2. JVM 系统属性 `savesync.githubToken`（可选，便于本地调试；**不推荐**：会出现在进程参数里）；
3. token 文件 `general.tokenFile`（默认 `<gameDir>/config/savesync-token.txt`）。

token 文件要求：≤ 8 KiB、UTF-8（可带 BOM）、第一行非空且非 `#` 注释的文本即 token（trim 后不得含空白/控制字符）；**必须位于所有扫描根/存档目录之外**，否则拒绝读取并在 `/savesync config` 中给出警告。默认位置 `<gameDir>/config/savesync-token.txt` 位于存档之外，符合要求。建议权限仅当前用户可读，并确保**永不进入任何 git 仓库**（仓库根 `.gitignore` 已忽略 `*token*.txt`、`*.token`、`*secret*` 等；实例侧请自行确保不提交）。

安全保证（代码级）：

- 没有任何硬编码 token；不读取 `E:\save-sync-mod-secrets` 等外部 secrets 目录（除非用户显式把 `tokenFile` 指过去，或由外部脚本把 token 注入环境变量/JVM 属性）；
- token 只交给 core 的 `tokenSupplier`，由 core 通过 `GIT_CONFIG_COUNT` + `http.extraHeader` 注入 git 子进程（不进 argv、不进 `.git/config`、不进日志/聊天）；`TokenProvider.Resolved.toString()` 掩码为 `token=***`；
- `/savesync config` 只输出“已配置（来源：环境变量 X / token 文件 <路径>）”或“未配置（已检查 …）”以及告警文本；
- 所有进入日志/聊天的文本经 `Log.sanitize` 脱敏；token 文件内容/异常不会拼进返回值。

开发/CI 注入方式：由外部脚本从安全存储读出 token，仅放进**子进程环境变量** `SAVESYNC_GITHUB_TOKEN`（不要写进仓库、命令历史、日志、TOML 或 remote URL）。本地 bare 远端、SSH 远端无需 token。

---

## 7. 自动同步时机与行为（重点）

### 7.1 打开受管世界前：自动拉取门禁（`autoPull=true` 且 `enabled=true`）

1. `--quickPlaySingleplayer <世界>` 或世界列表点击“玩”最终都调用 `WorldOpenFlows.openWorld(String worldName, Runnable onFail)`（1.21.1 源码已核对：`QuickPlay.joinSingleplayerWorld` → `minecraft.createWorldOpenFlows().openWorld(levelName, ...)`）。
2. `WorldOpenFlowsMixin` 在方法 **HEAD**（`forceSetScreen(GenericMessageScreen)` 之前、`createWorldAccess`/`LevelStorageAccess`/`session.lock` 之前）调用 `OpenGateCoordinator.tryIntercept`：
   - 非受管 / 未命中扫描快照 / `autoPull` 关闭 / `enabled=false` / 重入放行 / 任何异常 → 返回 `false`，**原版流程原样继续**（安全降级，不阻塞打开世界）；
   - 命中受管存档 → 取消本次原版调用，显示 `SyncGateScreen`（“正在同步存档…”），后台 worker 调 `startSync(SyncOptions.defaults())`。
3. 结果回主线程：
   - `PROCEED`（`NO_OP` / `FAST_FORWARDED` / `FORCE_MERGED` / `OVERWRITTEN_LOCAL` / `KEPT_LOCAL` / `AHEAD_PUSHED` / `AHEAD_PENDING`，且 `enterWorldAllowed`）→ `runtime.enterWorld(save, offline=false)` 置 `worldActive=true` → 以重入标记（`ThreadLocal BYPASS`）重调同一个 `openWorld`，Mixin 放行原版；`KEPT_LOCAL`/`AHEAD_PENDING`/`FORCE_MERGED`/`OVERWRITTEN_LOCAL` 在聊天栏给 ⚠ 警告。
   - `NEEDS_CONFIRM` → 若 `dirty.*` 配置为 `confirm`（默认）：显示确认界面（按钮见 §8）；若配置为 `keep_local`/`force_merge`/`overwrite_local`：按配置执行（危险策略会先 ⚠ 警告）。
   - `BLOCKED`（ERROR / DIVERGED_REFUSED / REFUSED_* / BLOCKED_WORLD_OPEN / BUSY / CANCELLED 等）→ 错误界面；**默认不进入世界**；可重试或返回。
4. 取消/Esc/返回：回到点击“玩”之前的界面并调用原版 `onFail` 刷新列表；后台结果按 generation 丢弃；不打开世界、不写档。
5. 放行后原版 `openWorld` 若抛异常或 `onFail` 被调用：`runtime.abortEnterWorld` 复位 `worldActive`，不触发自动推送；界面显示错误。
6. 门禁**永远不会在世界打开期间**执行 pull/reset/commit：同步全部发生在原版 `openWorld` 真正开始之前。

`--quickPlaySingleplayer` 会绕过标题界面，因此标题按钮/Mods 菜单 Config 不在该路径上出现（见 §9 验证方式）。

### 7.2 退出世界后：自动提交与推送（`autoPush=true` 且 `enabled=true`）

触发点：`ServerStoppedEvent`（集成服务器已完全停止、存档保存完成、`session.lock` 释放；NeoForge 在服务器线程派发）。`SaveSyncClient.onServerStopped` 读取 `server.getWorldPath(LevelResource.ROOT)`，**直接**调用 `runtime.onWorldStopped(saveDir)`（不经 `mc.execute`；直接退出游戏时主线程任务队列可能不会被 drain，走主线程会丢自动推送）。

`onWorldStopped(stopped)` 顺序：

1. `synchronized` 复位会话：`activeSave` 对应服务 `setWorldActive(false)`、清 `activeSave/worldSessionOpen/offlineSession`（若 stopped 与记录不一致会 WARN，并按实际 stopped 继续处理；只清理不匹配记录的服务）；
2. 用扫描快照 `managedByDir(stopped)` 兜底解析受管存档（Windows 大小写不敏感匹配）；
3. 分支：
   - **本次经门禁跟踪**（`tracked`，包括自动拉取会话）：
     - `offline=true`（用户显式“仍要进入（不同步）”）→ 跳过自动推送，聊天 WARN 提示“避免扩大分叉；可手动 `/savesync push <名>`”；
     - `enabled && autoPush` → 提交 worker 任务 `autoPush()`；
     - 否则 → 聊天提示自动推送未启用（含 `enabled`/`autoPush` 值），记录摘要，不推送。
   - **未经门禁跟踪**（`autoPull=false`，或 Mixin 未生效/缓存未命中，或任何原因没走 `enterWorld`）：若 `managedByDir(stopped)` 判定该存档仍是受管 → 记录 INFO “受管存档未经门禁跟踪（autoPull=false 或门禁未生效）；按 autoPush 配置处理” → 若 `enabled && autoPush` 同样走 `autoPush()`；否则提示未启用。**这就是 `autoPull=false, autoPush=true` 也能自动推送的兜底**（见 §11 实机验证）。
   - **非受管/未命中快照**（无 `.git`、远程不匹配、公开禁写、探测失败，或扫描快照里没有）→ 记录 INFO 忽略，不推送，不触碰该存档。
4. worker 执行 `service.autoPush()`：core 内部等待 `session.lock` 释放、受管排除、分片、分批 commit+push；不 fetch、不 force push。成功：聊天 SUCCESS + `pushResult` 文本；失败：聊天 ERROR + 错误码与“本地提交已保留；可 `/savesync retry`”，保留本地提交以便下次启动补推或手动 retry。

### 7.3 `autoPull` / `autoPush` 组合矩阵

| enabled | autoPull | autoPush | 行为 |
|---|---|---|---|
| true | true | true | 默认：门禁拉取 → 进入 → 退出后自动推送 |
| true | true | false | 门禁拉取 → 进入 → 退出后提示“自动推送未启用”，不推送（可手动 push） |
| true | false | true | 无门禁直接进世界；退出后按 `managedByDir` 兜底自动推送（前提：该受管存档已在扫描快照中） |
| true | false | false | 纯手动：命令/界面操作 |
| false | 任意 | 任意 | 无门禁、无自动推送、隐藏 UI 入口；`/savesync pull|push|retry|init` 仍可显式执行 |

### 7.4 启动补推（`runtime.start()`，仅客户端 `FMLCommonSetupEvent`）

1. 提交“启动扫描”：`scanNow()` → 记录“启动扫描完成：共 N 个存档：受管 …”与告警；
2. 若 `enabled && autoPush`：逐个受管存档取本地状态；若为 `AHEAD`（有遗留本地提交未推）→ `pushPending()` 补推；成功聊天 SUCCESS“启动时已补推上次遗留的 K 个本地提交”；失败 WARN 提示可 `/savesync retry`；
3. 专用服务器不调用 `runtime.start()`（`SaveSyncMod` 判断 `Dist.CLIENT`）；客户端/服务端共用类可正常加载，服务端不会自动同步。

### 7.5 进程退出：shutdown hook（**有界等待**）

`SaveSyncRuntime` 构造时注册 `savesync-shutdown` 钩子（`onJvmShutdown`）：

1. `worker.shutdown()` → `awaitTermination(EXIT_WAIT_MILLIS = 20_000 ms)` 等待已提交任务（例如刚退出世界触发的自动推送）完成；
2. 超时 → 写日志 WARN“退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）”→ `shutdownNow()` 中断 → 再等最多 1.5 s；
3. `closeServices()` 关闭所有 core `SyncService`（幂等）；写“SaveSync 已退出。”；
4. 已 `closed`/重复触发直接返回；`shutdown()`（主动关闭）另有限 3 s 等待。

因此退出游戏最多等待约 20 s + 1.5 s + 收尾；**本地提交不丢**，未推完的下次启动（或 `/savesync retry`）补推。若自动推送耗时超过 20 s（大存档首推/慢网），钩子会中断它；下次正常启动/退出会继续补推。（实测：提交 60 s 模拟慢任务后退出，JVM 在退出请求后 **20.7 s** 退出并记录超时中断；见 §9.1。）

### 7.6 并发/重入保护

- 单 worker 串行：不会同时跑两个 git 写操作；`inFlight` 标记按存档路径记录“排队/执行中”，UI 与 `guardAction` 据此禁用重复操作；core 对同一存档另有 `ReentrantLock`（`BUSY`）。
- 门禁非重入：`ThreadLocal BYPASS` 仅放行重调的那一次 `openWorld`，`finally` 清理；取消/异常都清理；generation 递增丢弃过期结果。
- `serviceForPath`：配置变化时重建 `SyncService`（保留 `worldActive`），旧服务关闭；同一存档的拉取与退出推送使用同一缓存服务。
- `worldActive` + `SaveLock`（core）双保险：即使绕过 UI/命令直接调用，世界打开中或 `session.lock` 被占用也会被 core 拒绝（`BLOCKED_WORLD_OPEN`）。

---

## 8. 界面

### 8.1 标题界面 / 暂停菜单

- 标题界面左下 `SaveSync 存档同步`（`ui.showTitleScreenButton`，`enabled=false` 时隐藏；tooltip 说明）；每次标题界面初始化会后台刷新扫描快照。
- 暂停菜单左下 `SaveSync`（`ui.showPauseMenuButton`）：世界打开时可查看状态，但**对当前世界对应存档的拉取/推送/重试/初始化按钮禁用**并提示先退出世界；其他存档仍可操作。
- 标题/世界列表界面初始化时会 `scanAsync` 刷新缓存，确保点击“玩”之前门禁命中最新分类。

### 8.2 存档管理界面（`SaveSyncScreen`）

- 顶部统计（受管/未受管/公开禁写/无 .git/探测失败）；每行：序号、存档名、分类、根标签；选中行显示路径、origin（脱敏）、判定原因。
- 按钮：`拉取所选`、`推送所选`、`重试所选`、`初始化所选`、`上一页/下一页`、`重新扫描`、`关闭`；非受管/忙碌/当前打开世界存档的按钮禁用并显示原因。
- 拉取结果 `NEEDS_CONFIRM`：底部切为确认行 **`强制合并`、`覆盖本地(危险)`、`保留本地`、`取消`**（`BEHIND_DIRTY`/`HISTORY_MATCH` 才有强制合并；`UP_TO_DATE_DIRTY` 无强制合并；覆盖本地走二次危险确认）。每个按钮独占一个槽位（2026-12-29 修复过 BEHIND_DIRTY/HISTORY_MATCH 下强制合并与覆盖本地重叠的问题）。
- 结果/错误文本显示在界面（过长时提示看 `logs/savesync.log`）；不阻塞渲染线程。

### 8.3 门禁界面（`SyncGateScreen`）

- 阶段 `PROGRESS`（“正在同步存档…”，按钮“取消并返回”）→ `CONFIRM`（“检测到本地存档有未提交改动”；按钮同 §8.2 确认行，按 state 可用性显示）或 `ERROR`（标题/详情/错误码；“重试同步”“返回存档列表”；**仅**当 `OpenPolicy.allowsOfflineProceed(outcome,errorCode)` 为真时才多出“仍要进入（不同步，不推荐；本次不自动推送）”）。
- Esc / 关闭 = 取消并返回（调用原版 `onFail` 刷新列表）。
- 只在世界尚未打开时显示，`isPauseScreen=false`。

### 8.4 Mods 菜单配置界面

`SaveSyncClient` 构造器注册 `IConfigScreenFactory` → `ConfigurationScreen::new`（NeoForge 21.1.268 的 `createScreen(ModContainer, Screen)` 构造器方法引用，编译通过）。**仅 `@Mod(..., dist = Dist.CLIENT)` 的客户端类引用 `ConfigurationScreen`/`IConfigScreenFactory`**，专用服务器不会加载这些类（无 dist 崩溃风险；`SaveSyncMod` 本身不引用任何客户端类）。翻译键：`savesync.configuration.title`、`savesync.configuration.section.savesync.common.toml.title`、`savesync.configuration.<section>.<key>` 与 `.tooltip`（已按 21.1.268 `ConfigurationScreen` 源码核对）。打开方式：主菜单 **Mods → SaveSync → Config**。

---

## 9. 验证记录（2026-12-29）

### 9.1 构建/打包（静态）

- `compileJava`（JDK 21，`-I tools/init-mirrors.gradle`）：**GREEN**。改动前 `build/classes/java/main` 清空后 `compileJava FROM-CACHE`（同一源码输入此前编译成功）；本次修复后再次实编 `compileJava` **GREEN**（`BUILD SUCCESSFUL`，`1 executed`，见 `test-logs/compile-modh-*.log`）。
- `jar` 内容核对：`savesync.mixins.json`、`assets/savesync/lang/{zh_cn,en_us}.json`、`dev/savesync/mixin/WorldOpenFlowsMixin.class`、`dev/savesync/client/*.class`、`dev/savesync/SaveSyncMod.class` 均在包内；**打包后的 `META-INF/neoforge.mods.toml` 含 `[[mixins]] config="savesync.mixins.json"`**（已解包核对）。
- lang：`zh_cn`/`en_us` 各 59 键，键集合完全一致；JSON 可解析。
- `grep` 审计：mod/client/mixin 无 `System.out`/`printStackTrace`/硬编码 token；`Resolved.toString()` 掩码。
- **mod 侧纯逻辑单测**（`src/test/java/dev/savesync/mod/**`，JUnit 5，独立于 Minecraft/worker）：`gradlew test --tests "dev.savesync.mod.*"` → **28/28 PASS**（`OpenPolicyTest` 5、`SyncSettingsTest` 6、`ScanRootsTest` 5、`TokenProviderTest` 7、`SaveSelectorTest` 5），日志 `test-logs/mod-unit-test.log`，XML `build/test-results/test/TEST-dev.savesync.mod.*.xml`。覆盖：离线继续白名单（仅 `DIVERGED_REFUSED` + 5 个 fetch 类错误码；其余错误码/outcome 全拒绝）、确认行按钮可用性、默认 allowlist/config 归一化/危险策略检测、扫描根（当前实例/PCL 同级与嵌套 versions/额外目录/去重/告警/只读不建目录）、token 优先级/解析/存档内拒绝/大小上限/脱敏、选择器（序号/名称/路径/重名/越界）。
- **运行时夹具（真实 git + 本地 bare remote，不依赖 MC/JUnit）**：`test-logs/mod-h-runtime-harness/RuntimeHarness.java`，日志 `test-logs/mod-h-runtime-harness.log` → **33/33 PASS**。用当前 core+mod 源码（javac 编译）直接驱动 `SaveSyncRuntime.scanNow/enterWorld/onWorldStopped`：
  - **A `autoPull=false`、未经门禁（不调 `enterWorld`）→ `onWorldStopped` → `managedByDir` 兜底 `autoPush`**：远端 main 前进、远端树含世界改动、本地 HEAD==远端、`savesync.log` 记“受管存档未经门禁跟踪…按 autoPush 配置处理”、聊天栏“世界已关闭，开始后台自动提交与推送…”/“推送：成功”；
  - **B 经门禁跟踪（`enterWorld(false)`）→ `onWorldStopped`**：复位会话（`worldSessionOpen/activeSave==null`）+ 自动推送，不走兜底分支；
  - **C 离线跳过（`enterWorld(true)`）**：`onWorldStopped` 后远端/本地 HEAD 均不变、改动保留在工作区未提交、聊天栏 WARN 离线跳过；
  - **D 非受管（无 `.git`）**：忽略（无聊天输出、远端不变、文件未动）；**E `autoPush=false`**：不推不提交、提示含 `enabled=true，autoPush=false`；**F `enabled=false`**：不推、门禁禁用、提示含 `enabled=false，autoPush=true`。
  - 复跑：`javac -encoding UTF-8 -cp <slf4j-api.jar> -d test-logs/mod-h-runtime-harness/classes <core/*.java + 9 个 mod 类 + RuntimeHarness.java>`，`java -cp "classes;<slf4j-api.jar>" RuntimeHarness E:/save-sync-mod-test/work/modh-runtime-harness`（详见 `test-logs/mod-h-runtime-harness.log` 头部 `HARNESS work=`）。该夹具**不是**真实客户端 `ServerStoppedEvent` 的替代，仅验证 mod 侧退出编排 + core 真实 git 行为。
- **shutdown hook 有界等待实测**（`test-logs/mod-h-runtime-harness/ShutdownBoundHarness.java`，日志 `test-logs/mod-h-shutdown-harness.log`）：提交 60 s 模拟慢任务后 `System.exit(0)` → `MAIN_EXIT_REQUEST_AT=1798544445954`、`WORKER_INTERRUPTED_AT=1798544466005`（20.05 s 后中断）、进程总耗时 **20.7 s**（而非 60 s）；`savesync.log` 依次记录 `客户端退出：等待后台同步任务最多 20000 ms …` → `退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）` → `SaveSync 已退出。`

### 9.2 实机 E2E（PCL 1.21.1 NeoForge 21.1.268 测试实例，79 mods）

**已确认（`test-logs/e2e/runs/e2e-sync-01/` + 实例 `logs/savesync.log`）**：

| 检查 | 证据 |
|---|---|
| 模组加载 | stdout `SaveSync 0.1.0 (savesync)`；`[de.sa.SaveSyncMod/] SaveSync loading (modId=savesync, dist=CLIENT)`；`[SaveSync]` 无异常 |
| Mods 发现的 jar | `Found mod file "savesync-0.1.0.jar"` |
| 配置被 NeoForge 规范化 | `Configuration file ...savesync-common.toml is not correct. Correcting`（值保持：`autoPull=true, autoPush=true, managedRemotes=[本地 bare]`；NeoForge 重写注释后的格式，非错误） |
| 启动扫描/白名单 | `启动扫描完成：共 7 个存档：受管 1，未受管（远程不匹配）1，公开/禁写仓库 0，未接管（无 .git）5，探测失败 0` |
| **打开前自动拉取（Mixin 门禁）** | `--quickPlaySingleplayer SyncE2E`：`fetch origin main ...` → `state=BEHIND_CLEAN local=1989bbca remote=edc35cfe` → `BEHIND_CLEAN → FAST_FORWARDED` → `进入受管世界：...\saves\SyncE2E`；本地 HEAD 变为 `edc35cf`（含远端 marker 提交），**发生在进入世界之前**（world 19:28:09 加载） |
| 非受管不触碰 | 扫描归类：1 个远程不匹配 + 5 个无 .git 仅展示；pre→in-world 快照对比：`PlainWorld`/`OtherRemoteWorld` 0 文件变化、0 `.git` 变化；未进入任何同步动作 |

**截至 19:40 的实机状态**（详见 `docs/E2E-REPORT.md` 与 `test-logs/e2e/`；e2e-h 维护）：

- **B 退出后自动推送（真实客户端）**：**待解锁后执行/暂 BLOCKED**——桌面锁屏发生在世界打开并暂停后，`保存并退回到标题屏幕` 尚未执行，`ServerStoppedEvent` 未触发；游戏进程保持暂停未杀。等价退出编排已由 §9.1 的运行时夹具 A/B/C/D/E/F 用真实 git + 本地 bare remote 验证（33/33），但真实 `ServerStoppedEvent` 到 autoPush 的最后一跳仍以 e2e-h 解锁后的实机结果为准。
- **`autoPull=false, autoPush=true` 实机兜底**：待解锁后单独一轮验证（代码路径 + 夹具 A 已验证）。
- **C 非受管实际进入**：待解锁；目前已验证扫描分类正确、SyncE2E 打开期间两个非受管世界零改动。
- **D 命令回显 / Mods 菜单 Config / 标题按钮**：待解锁（quickPlay 绕过标题界面，需另起不带 quickPlay 的运行）；`ConfigurationScreen` 翻译键已按 21.1.268 源码核对，`IConfigScreenFactory` 编译通过。
- **最终 jar 复测**：E2E 首轮使用的是候选 jar `2FD8EE8E`（19:23:16，不含 SaveSyncScreen 重叠修复与 19:29 文案改动）；最终 jar（`F0667B` 或 builder-h 之后重建）需解锁后复跑 A/B/C/D 并标注最终 SHA。`GIT_OPTIONAL_LOCKS=0` 已由 core-h 落入 `GitClient`（所有 core 子进程），实机效果（`/savesync status` 不再刷新 `.git/index`）待下一轮确认。

> 以上实机验证在**带其它 mod 的 PCL 实例**完成；未在纯原版/其它启动器/专用服务器回归。专用服务器不启用自动同步（设计如此），只验证了公共类可加载。

---

## 10. 已知限制与未验证风险（如实）

1. **仅单人集成服务器（客户端）自动同步**：`ServerStoppedEvent` 监听器在 `SaveSyncClient`（客户端专属）；专用服务器/多人联机（非集成服务器）/Realms 不自动拉取/推送；手动命令在单人集成服务器可用。
2. **Mixin 是唯一自动拉取入口**：目标方法签名若在其它 1.21.1 版本/映射下变化，或注入被其它 mod 干扰，`require = 0` 会静默跳过（不崩溃），自动拉取失效 → 退化为手动命令/界面。本次已在实机确认注入生效（门禁日志与自动拉取发生）。`savesync.mixins.json` 无 refmap（1.21.1 NeoForge 运行时用 Mojang 名），依赖 NeoForge 的 Mixin 服务。
3. **退出触发依赖正常 `ServerStoppedEvent`**：通过“保存并退出到标题屏幕”或正常退出游戏触发；**强制结束进程/崩溃**不会触发自动推送——未提交的工作区改动仍在本地，下次正常退出世界时会提交推送（或手动 `/savesync push`）。
4. **shutdown hook 有界**：最多等 20 s（+1.5 s 收尾）。超大存档首推/慢网若超过 20 s 会被中断，本地提交保留，下次启动（或手动 retry）补推；**钩子被强制终止（如任务管理器杀进程/系统关机超时）时未完成的 push 不保证完成**，但不会丢本地提交。
5. **扫描快照时效**：门禁与 `autoPull=false` 的自动推送兜底依赖最近一次扫描快照。游戏运行中**新加入/新克隆**的受管存档，需先 `/savesync scan`（或重开世界列表/标题界面/存档管理界面触发刷新）再打开；否则该次打开不会自动拉取，若未经门禁且快照无此存档，退出时也不会兜底自动推送。新世界/未扫描存档在 `managedByDir` 未命中时按非受管处理（只读、不触碰）。
6. **`git` 必须在 PATH**：`git.gitExecutable` 是保留键不生效；git 不可用 → 相关存档显示 `探测失败` 或同步报 `GIT_NOT_FOUND`。
7. **`enabled=false` 的语义**：只关自动流程与 UI 入口，不拦手动命令（已在 lang/注释/本节写明；若需要“总开关也禁手动命令”，请提需求，改动很小）。
8. **危险 dirty 策略**（`overwrite_local`/`force_merge`）是显式配置；`confirm` 默认不会自动覆盖；`--overwrite`/`--force` 通过命令即视为明确授权。`force_merge` 冲突时 core 保留 stash 并停止（不丢本地改动），但需用户手动处理；未做真实 GUI 冲突路径自动化。
9. **离线继续白名单的边界**：`DIVERGED_REFUSED` 或 `ERROR` 且错误码属于 fetch 阶段（`FETCH_FAILED`/`AUTH_MISSING`/`AUTH_FAILED`/`GIT_NOT_FOUND`/`GIT_TIMEOUT`）才可在门禁错误界面选择“仍要进入（不同步）”；该会话 `offline=true`，退出后**不会**自动推送（防扩大分叉），并提示手动处理。`BUSY`/`BLOCKED_WORLD_OPEN`/`STASH_*`/`RESTORE_FAILED`/`CHUNK_FAILED`/`EXCLUDES_FAILED`/`CANCELLED`/`SHUTDOWN`/`REFUSED_*`/其它错误一律不提供离线进入。理论边界：`GIT_TIMEOUT`/`AUTH_*` 在 core 正常路径只由 fetch 分类产生（其它阶段错误码为 `GIT_FAILED`/`STASH_CONFLICT` 等）；若未来 core 让其它阶段复用这些错误码，需同步收紧 `OpenPolicy` 白名单。异常抛出（`error != null`，result=null）时不提供离线跳过按钮。
10. **GitHub 仓库体量/配额**：单人存档仓库若接近 GitHub 建议的 1 GB / 限制 2 GB（或单文件/单次 push 限制），需靠 `storage.*` 分片/分批并关注远端配额；真实 Structure-1 导入/远端核对见 `docs/SAVE-REPO-IMPORT.md`。本模组不上传 voxy/logs/session.lock 等；`.sync-chunks/` 须保持可跟踪。
11. **界面坐标**：标题/暂停按钮固定在左下（8, height-52 / height-28）；在按钮极多的整合包可能与其他 mod 按钮视觉重叠（仅外观；本次 E2E 实例未出现功能影响）。`SaveSyncScreen` 在小窗口下内容可能截断（已提示看日志）。
12. **真实 HTTPS token 推送**：E2E 只用了本地 bare（无需 token）；真实 GitHub HTTPS 认证由 test-h 的 `auth-probe` / seeder 验证，结论见 `test-logs/acceptance/` 与 `docs/SAVE-REPO-IMPORT.md`。本模组侧只保证 token 读取/传递/脱敏路径。
13. **`includePclVersionSaves=true` 默认扫描同级版本**：会展示大量其他版本的存档（只读）；如不希望，设 `false`。
14. **无自动 `git init`/clone/首次导入**：需先用 git 克隆/初始化存档仓并把存档仓 URL 加入 `managedRemotes`（或使用默认 allowlist 中的公开存档仓 Structure-1）；导入见 `docs/SAVE-REPO-IMPORT.md`。
15. **只读 git 命令与 `.git/index` 的 stat cache**：core 的 `status`/`evaluate` 等只读命令会调 `git status` 一类命令；默认 git 会“opportunistic index refresh”重写 `.git/index`（内容/暂存区不变，只更新 stat cache，mtime 变）。core-h 已在 `GitClient` 统一给所有子进程加 `GIT_OPTIONAL_LOCKS=0`，SaveSync 自己的只读命令不再改写 index。**外部手工/诊断执行的 `git status` 若未加 `GIT_OPTIONAL_LOCKS=0`** 仍可能刷新该存档的 `.git/index` mtime（本次 E2E 的 19:28:28 误报即 mod-h 诊断 `git status` 所致，非产品写入）；验收若以 index hash/mtime 作断言，请加 `GIT_OPTIONAL_LOCKS=0`。

---

## 11. 故障排查与日志标记

日志文件 `<实例>/logs/savesync.log`（行格式 `yyyy-MM-dd HH:mm:ss [TAG] 文本`，`[CORE]` 为 core 过程，`[INFO]/[WARN]/[ERROR]` 为摘要）：

| 标记 | 含义 |
|---|---|
| `SaveSync loading (modId=savesync, dist=CLIENT)`（游戏日志 `de.sa.SaveSyncMod`） | 公共入口已构造 |
| `启动扫描完成：共 N 个存档：受管 …，未受管（远程不匹配）…，公开/禁写仓库 …，未接管（无 .git）…，探测失败 …` | 启动扫描完成；**受管 0** 通常= `managedRemotes` 没匹配上（检查 origin、清单、本地路径写法） |
| `[CORE] [STARTUP] fetch origin main ...` / `state=BEHIND_CLEAN ...` / `[ACTION] BEHIND_CLEAN → FAST_FORWARDED` | 门禁自动拉取过程 |
| `进入受管世界：<path>` / `进入受管世界：<path>（离线跳过：本次退出后不自动 push）` | 门禁放行并 `enterWorld`（`worldActive=true`） |
| `已撤销进入世界标记：<path>` | 原版打开失败/取消，`worldActive` 已复位 |
| `服务器停止的存档与记录不一致：记录=…，实际=…` | 退出事件路径与进入记录不一致（按实际 stopped 处理，仍按受管兜底） |
| `服务器已停止：受管存档未经门禁跟踪（autoPull=false 或门禁未生效）；按 autoPush 配置处理：<path>` | `autoPull=false`/未走门禁时的 autoPush 兜底生效 |
| `服务器已停止：该存档不是受管存档或未经受管门禁（忽略自动推送）：<path>` | 非受管/快照无记录，不推送 |
| `世界已关闭，开始后台自动提交与推送…` / `已退出世界；自动推送未启用（enabled=…，autoPush=…）…` | 退出后的自动推送分支 |
| `客户端退出：等待后台同步任务最多 20000 ms …` / `退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）` / `SaveSync 已退出。` | shutdown hook（仅写 `savesync.log`，不写游戏日志） |

常见问题：

- **门禁没出现、直接进世界**：检查 `enabled=true`、`autoPull=true`、该存档是否在 `/savesync list` 里为“受管”、扫描是否已刷新（§10.5）；`--quickPlaySingleplayer` 走门禁但绕过标题界面。
- **门禁卡在“正在同步存档…”**：看 `savesync.log` 最后 `[CORE] [STARTUP] fetch ...` 行；网络慢可能等到 `fetchTimeoutSeconds`（默认 300 s）超时后进入错误界面（可重试/离线进入）。可取消并返回。
- **受管 0 / 明明 origin 对却没识别**：`/savesync config` 看归一化后的 `managedRemotes`；确认 origin 的 fetch 与 push URL 都在 allowlist（`git -C <save> remote -v`）；检查是否误把 `save-sync-mod` 当默认仓（它是 known-public，不默认受管）。
- **退出后没自动推送**：看是否正常退出世界（`ServerStoppedEvent`）而非杀进程；`autoPush`/`enabled` 是否 true；存档是否受管且在快照中；`savesync.log` 是否有“服务器已停止…”行；有失败时按提示 `/savesync retry <名>`。
- **push 被拒分叉/非快进**：core 不 force push；本地提交保留；先 `/savesync pull <名>`（脏时按提示选择策略）再 push，或人工处理。
- **`/savesync` 报未知命令**：命令仅在集成服务器/单人世界或局域网主机注册（`RegisterCommandsEvent`）；标题界面不可用。

---

## 12. 本次交接改动摘要（mod-h）

| 文件 | 改动 | 原因 |
|---|---|---|
| `src/main/java/dev/savesync/client/SaveSyncScreen.java` | 确认行按钮布局：每个槽位推进 `x`（强制合并 X0 → 覆盖本地 X1 → 保留本地 X2 → 取消 X3）；强制合并按钮宽度用 `each` | 修复 `BEHIND_DIRTY`/`HISTORY_MATCH` 下“强制合并”与“覆盖本地(危险)”重叠、后续按钮整体左移的真实 UI bug（原 `else` 才推进 x） |
| `src/main/java/dev/savesync/mod/SaveSyncRuntime.java` | `onWorldStopped` 自动推送未启用提示改为含 `enabled=…，autoPush=…` 实际值 | 之前 `enabled=false` 时误显示“autoPush=false” |
| `src/main/java/dev/savesync/mod/SaveSyncConfig.java`、`assets/savesync/lang/{zh_cn,en_us}.json` | `enabled` 说明改为“关闭自动流程/门禁/UI 入口；手动命令仍可显式执行” | 原注释写“手动命令仅提示已禁用”，与实现（手动命令仍可用）不符；按实际行为统一文案 |
| `docs/MOD-NOTES.md` | 新增本文 | 配置/命令/UI/时机/限制/token/公开仓/验证/排障 |

**未改动**（审计确认已符合 P0，无需改）：`SaveSyncMod`（配置/命令/运行时接线）、`SaveSyncClient`（`ServerStoppedEvent` 服务器线程直调 `onWorldStopped`；`IConfigScreenFactory` 仅客户端）、`OpenPolicy`（离线白名单仅 `DIVERGED_REFUSED` + fetch 阶段错误码）、`WorldOpenFlowsMixin`（`require=0` 安全降级）、`TokenProvider`、`savesync.mixins.json`、`neoforge.mods.toml`。

> 交接给 builder-h：上述 Java/lang 改动已落盘（最后编辑时间约 19:30）；`build/libs` 的最终 jar 需由 builder-h 重新构建后再交付/提交（E2E 首轮 `e2e-sync-01` 使用的 251838B jar 只含 `SaveSyncScreen` 修复前的版本，不影响 autoPull/autoPush 主链路）。
