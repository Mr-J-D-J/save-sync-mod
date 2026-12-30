# SaveSync 模组说明（MOD-NOTES）

适用范围：NeoForge 1.21.1 / 21.1.268、Java 21、`modId=savesync`、`mod version 0.1.0`（单人客户端自动同步 + 手动命令/界面）。
本文只描述 **mod 侧**（`dev.savesync` 除 `core` 包外的生产代码、客户端、Mixin、资源）与使用方式；core 的同步状态机、分片/分批、排除规则细节见 `docs/CONTRACT.md`、`docs/ARCHITECTURE.md`、`docs/EVENT-TIMING.md` 与 core-h 的 `docs/CORE-NOTES.md`（若尚未落盘，以 core-h 交接报告和 `test-logs/` 为准）。存档仓库的初始化/导入由 seeder-h 负责（`docs/SAVE-REPO-IMPORT.md`；若尚未落盘，以 seeder-h 报告和 `test-logs/seed/` 为准）。

> **2026-12-30 更新（T10 + T13 + T14 + 翻译修复 + fresh-config 修复 + 轻量 helper + T16 归档重开；已落盘）**：① `[scan].includePclVersionSaves` 默认改为 **false**（只扫当前实例 saves + `extraSaveRoots`；显式 true 才扫 PCL 其他版本）；② 门禁新增 `[git].startupTimeoutSeconds`（默认 **20 s**，5–300）：PROGRESS 显示阶段文字 + 按等待时间估算的伪进度条 + “剩余 N 秒”，到点自动中止并弹“无法连接 GitHub”警告（重试/返回，不打开世界）；点“取消”先暂停计时并弹确认窗，确认后调 core `cancelRunning()` 中止并返回；确认策略（CASE 2/4）与错误阶段不计时；③ 进入受管世界成功后启动独立 helper 进程（`[helper].enabled=true`、`pollSeconds=15`，5–120）：监控游戏进程退出后在独立进程中 autoPush 并弹右下角托盘通知；**helper 存活时 `onWorldStopped` 不再做进程内 autoPush（交给 helper，lead 裁决）**，helper 未启动/已死/终态时保留进程内 `ServerStoppedEvent` autoPush + shutdown hook 兜底；helper 用轻量 JVM 参数（`-Xms16m -Xmx64m …SerialGC`；实测 WS ~92–97MB / Private ~87–90MB，默认 JVM 对照 Private ~650MB）；④ 新增 **后台推送冲突门禁**（T13/T14）：新游戏要进入某受管存档时先查 journal/helper state；活跃写者 helper（`PUSHING/SYNC_BEGIN/GAME_EXITED` 无论 gamePid；`WAITING` 仅 gamePid≠当前）→ 冲突界面（等待 / 取消后台推送）；本进程自己的 WAITING helper 不算冲突；⑤ **T14 分片推送 journal/总超时/续推/续取消**：新增 `[helper].timeoutSeconds`（默认 3600，60–86400；总键 **30**）；journal `<save>/.git/savesync/push-journal.json`；门禁顺序 ① CANCEL_PENDING→“上次取消尚未完成” ② 活跃 helper→冲突 ③ 未完成 journal→“分片推送未完成”（继续推送并返回/取消推送） ④ 原门禁；⑥ 配置界面翻译修复：`SaveSyncConfig` 每个 section/value 显式 `.translation(...)`，lang zh/en 各 **97 键**（分组标题/按钮/tooltip + 全部选项）；⑦ **fresh-config 首启 NPE 修复**：`sameCommit`/`behind` 改 null-safe `.define(...)`（原 `defineInList(List.of(...))` 在无 config 首启时 NPE）；⑧ **取消真 bug（E2E 13:59 发现，发布阻断）**：旧 `GitClient.destroy` 只杀顶层 git，子进程继续致“已取消但远端随后更新”→ core-h 改为进程树终止 + 只读对账（remote 已含 HEAD→成功/COMPLETED/ALREADY_DONE；部分→CANCELLED 如实计数；对账不确定→不应宣称已取消，见 §9.4/§10.1）；mod 侧冲突界面改为以 journal 终态为准 + 4s 主等待+4s 清理/对账宽限（§8.5）。**新增键**：`[git].startupTimeoutSeconds`、`[helper].enabled`、`[helper].pollSeconds`、`[helper].timeoutSeconds`（共 30 键）。**⑨ T16 归档重开（Archive & Reopen）**：新增 `[archive].enabled=true`、`[archive].chunkTimeoutSeconds=1800`（60–7200；总键 **32**；lang zh/en 各 **105** 键）；命令 `/savesync archive <存档名>`（别名 `archive-reopen`，仅世界内且目标≠当前世界）；确认窗 `ArchiveConfirmScreen`（「继续」5000ms 后才可点、显示倒计时；确认后不可取消）、`ArchiveBlockScreen`（活跃归档 op 最高优先 Block，任何开关都挡）、`ArchiveMismatchScreen`（remoteSeq>localSeq：取消 / 强行覆盖本地→ADOPT）；`ArchiveCheckingScreen` 异步只读预检（不阻塞渲染线程；失败交回原门禁）；`ArchiveLauncher`（detach worker，轻量 `-Xmx96m`；**仅 Windows** worker JVM 加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` 以使用系统证书库，实测无参数 PKIX 失败/加参数 200）；`OpenGateCoordinator` 门禁顺序 **⓪ 活跃 archive op → ① CANCEL_PENDING → ② 活跃 helper → ③ 未完成 journal → ④ archive 预检 → ⑤ 原门禁**。详见 §4、§7.7–§7.11、§8.5–§8.9、§9.3–§9.5；实机 E2E 最终状态以 `docs/E2E-REPORT.md` 为准。

---

## 1. 交付物与安装

| 项目 | 路径 / 说明 |
|---|---|
| 构建产物 | `build/libs/savesync-0.1.0.jar`（普通 jar，不 jarJar 任何依赖；Mixin 注解仅 `compileOnly`） |
| 安装位置 | `<实例>/mods/savesync-0.1.0.jar` |
| 配置文件 | `<实例>/config/savesync-common.toml`（NeoForge `ModConfig.Type.COMMON`；首次启动自动生成，值=默认值） |
| 日志文件 | `<实例>/logs/savesync.log`（UTF-8，已脱敏；含 `[CORE]` 过程行与 `[INFO]/[WARN]/[ERROR]` 摘要） |
| helper 日志 | `<实例>/logs/savesync-helper.log`（独立 helper 进程：`[STAGE=WAIT/GAME_EXITED/SYNC_BEGIN/SYNC_DONE/DONE]`、`traySupported=`、通知行；追加 UTF-8，已脱敏） |
| helper IPC 目录 | `<实例>/config/savesync/helpers/`：`<key>.state.json`（helper 写：phase/心跳/final/helperPid/gamePid…）、`<key>.control.json`（模组写：取消请求）、`<key>.ack.json`（helper 写：取消回执）；key=`HelperIpc.repoKey(repo)`（16 hex）；不含 token/凭据 |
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
| `client/HelperConflictScreen` | **T13** 后台推送冲突界面：CONFLICT（等待/取消后台推送）→ REQUESTING（写 control、tick 非阻塞轮询 ack ≤4 s）→ CANCELLED / COMPLETED / FAILED；不 startSync、不 openWorld、不自动进入世界 |
| `mixin/WorldOpenFlowsMixin` | 注入 `WorldOpenFlows.openWorld(String, Runnable)` HEAD（`cancellable`、`require = 0`），调用 `OpenGateCoordinator.tryIntercept` |
| `mod/SaveSyncRuntime` | 运行时编排：单 worker 串行、服务缓存、扫描快照、世界会话、`onWorldStopped`（helper 存活→交给 helper；否则进程内兜底）、启动补推（外部 helper 活跃则跳过该存档）、shutdown hook、日志/反馈；`startHelperForWorld`/`isHelperStarted`（实际存活）/`cancelRunning`/`helperStateDir`/`readHelperState`/`blockingHelperState`/`helperActivityLabel`/`requestHelperCancel`/`readHelperAck` |
| `mod/SaveSyncConfig` / `SyncSettings` | TOML 键定义（每 section/value `.translation(...)` 绑定 Config 界面翻译键）/ 不可变配置快照与策略映射（末尾组件 `startupTimeoutSeconds, helperEnabled, helperPollSeconds`） |
| `mod/GateTiming` | **T10** 门禁倒计时/伪进度/阶段文案纯逻辑（deadline、剩余毫秒/秒向上取整、已用/预算比例、阶段 0/1/2、条宽、超时/轮询范围规范化） |
| `mod/HelperLauncher` | **T10** 独立 helper 启动器：`--repo/--parent-pid/...` 全量 CLI 拼装（含 `--state-dir`、`--tray true`、不传 `--dwell-seconds`）、当前 JVM java（Windows 优先 `javaw.exe`）、classpath 定位（资源/CodeSource/java.class.path/mods）、detach（DISCARD stdout/stderr、关闭 stdin、不 waitFor）、返回 `Process` 句柄；token 值绝不进 argv |
| `mod/HelperConflict` | **T13** 冲突判定纯逻辑：`isForeignActive`（非终态 + `gamePid != 当前 pid` + helperPid 存活且启动时刻匹配防 PID 复用）、`isOwnHelper`、心跳仅警告（10 s）、phase 中文标签、ack 状态语义（CANCELLED/ALREADY_DONE 成功；CANCEL_FAILED/NOT_RUNNING 失败）、`ACK_TIMEOUT_MS=4000`/`ACK_POLL_INTERVAL_MS=150` |
| `mod/TokenProvider` | token 读取（env → 系统属性 → 独立文件），不打印、不落日志、拒绝读取位于存档/扫描根内的 token 文件 |
| `mod/ScanRoots` / `ScanSnapshot` / `ScannedSave` / `SaveSelector` | 扫描根解析（当前实例 + PCL 多版本 + 额外目录）、快照、选择器（名称/1 起始序号/路径） |
| `mod/OpenPolicy` | 门禁纯逻辑决策：PROCEED / NEEDS_CONFIRM / BLOCKED；强制合并/覆盖/保留本地可用性；**离线继续白名单** |
| `mod/SyncMessages` | core DTO → 中文反馈文本（结果/推送/初始化/状态） |
| `mod/SaveSyncCommands` | `/savesync help|status|scan|list|pull|push|retry|init|config` |

线程模型：客户端主线程/服务器线程只做状态判断与提交，**不做 Git/哈希/网络**；所有同步/扫描在唯一的守护 worker 线程（`savesync-worker`）串行执行；聊天反馈由 `FeedbackSink` 切回客户端主线程（`Minecraft.execute`）；`ServerStoppedEvent` 监听器在**服务器线程直接**调 `runtime.onWorldStopped`（不经过 `mc.execute`，避免直接退出游戏时任务队列不 drain 而丢失自动推送）。门禁的倒计时/进度在客户端 `tick()`/`render()` 中按 `System.nanoTime()` 计算；冲突界面的 ack 轮询在 `tick()` 中每 150 ms 读一次小 JSON（非阻塞主线程、≤4 s），不另起线程。独立 helper 是**另一个 JVM 进程**（detach），只在游戏进程退出后 autoPush，不占游戏线程。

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
2. 其他版本（`scan.includePclVersionSaves`，**默认 `false`（2026-12-30 起）**；显式设为 `true` 才扫描）：
   - 若 `gameDir` 位于 `.../versions/<版本>`（PCL2 布局），扫描 `versions/*/saves` 的全部同级版本；
   - 另外扫描 `<gameDir>/versions/*/saves`（官方启动器布局）；
3. `scan.extraSaveRoots`：每个条目是一个 **saves 目录**（直接包含各存档文件夹），相对路径相对 `gameDir`；不存在/不是目录 → 告警并忽略，不报错。

根目录按绝对规范路径去重（Windows 大小写不敏感），当前实例永远排最前；每个存档归属“最深的匹配根”。`gameDir` 在正式环境是 `.minecraft`，在开发环境是 `run/`；PCL 的 `versions/<版本>` 实例可直接作为 `gameDir`。

> **默认 `includePclVersionSaves=false`**：只扫当前实例 `<gameDir>/saves` 与 `extraSaveRoots`（快速、不会列出其他版本的一堆无关存档）。需要跨版本展示 PCL 其他版本的存档时，在配置里显式设为 `true`（只读扫描；可能很多）。`includeGameSaves` 仍默认 `true`。E2E 测试实例即使用默认（只扫当前实例 7 个存档）。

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
| `includePclVersionSaves` | **`false`** | 默认不扫其他版本（只扫当前实例 + 额外目录）；显式 `true` 才扫描 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves` |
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
| `startupTimeoutSeconds` | `20`（5–300） | **T10** 打开受管世界门禁“更新检查/拉取”单次尝试的总超时（秒）；到点自动中止当前网络操作并提示“无法连接 GitHub”；确认策略（CASE 2/4）/错误等用户交互阶段不计时。每次 `startPull`（首次/重试/确认后重拉/危险策略自动重拉）重新计时；取消确认窗期间暂停、选“继续等待”从剩余时间继续 |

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

### `[helper]`（T10 新增；独立 post-exit helper 进程）

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `helper.enabled` | `true` | — | 进入受管世界成功后是否启动独立 helper 进程（还要求 `enabled && autoPush` 且经门禁**在线放行**、非离线跳过）。`false` 时不启 helper，仅依赖进程内 `ServerStoppedEvent` autoPush / 启动补推。`autoPull=false` 时门禁不拦截 → 不启 helper（保留进程内兜底）；`autoPush=false`/`enabled=false` 也不启 helper |
| `helper.pollSeconds` | `15` | 5–120 | helper 轮询游戏进程是否退出的间隔（秒）；父进程退出后最多约该秒数内开始 autoPush；`--interval-seconds` 传给 helper |
| `helper.timeoutSeconds`（T14） | `3600` | 60–86400 | helper 从“实际开始同步”起算的总时限（不含 WAITING）；到点取消当前/后续批次 → journal `TIMED_OUT`、state FAILED、托盘通知、自行退出；resume 时改用 `HelperTimeouts.resumePushSeconds`（30–3600）而非此配置；`--timeout-seconds` 传给 helper |

### `[archive]`（T16 新增；归档重开 Archive & Reopen）

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `archive.enabled` | `true` | — | 是否启用归档重开。`false` 时 `/savesync archive` 命令红字禁用（不显示确认窗）、门禁**不做**远端 seq 预检/不提示 ADOPT；**门禁仍阻挡进行中的归档/覆盖 op（`ArchiveBlockScreen`）**；已有 active op 仍由 worker（不受开关控制）继续处理，游戏启动时仍会 ensureWorker 续跑 |
| `archive.chunkTimeoutSeconds` | `1800` | 60–7200 | 归档 worker 在**游戏进程退出后**每个分片/步骤的超时（秒）；父进程存活时不设超时；到点保存 state 退出（保持 active，不误报失败），下次 worker 启动/游戏重启自动续跑；`--timeout-seconds` 传给 worker |

> **配置键总数**：**32** 个（原 26 + T10/T14 `startupTimeoutSeconds`、`helper.enabled`、`helper.pollSeconds`、`helper.timeoutSeconds` + T16 `archive.enabled`、`archive.chunkTimeoutSeconds`）。ack 等待固定 4 s+4 s 宽限、IPC 目录固定 `<gameDir>/config/savesync/helpers`、归档状态目录固定 `<gameDir>/config/savesync/archive`（均无配置键）。**配置界面翻译**：`SaveSyncConfig` 对每个 section 与每个值显式调用 `Builder.translation("savesync.configuration.<section>[.<key>]")`（NeoForge 未声明时会回退局部键 `savesync.configuration.<key>`，既与 lang 不匹配又会让 `enabled` 与 `helper.enabled` 撞键——即 2026-12-29 E2E 看到的未翻译 key 问题）；lang 同时提供分组标题 `savesync.configuration.<section>`、分组按钮 `.button` 与分组提示 `.tooltip`（10 组 ×3），zh_cn/en_us 各 96 键、键集合一致。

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
| `/savesync config` | 当前配置摘要（含 archive enabled/chunkTimeoutSeconds）、归一化 allowlist/禁写名单、token 来源（**不显示 token 值**）、日志/配置文件路径 |
| `/savesync archive <存档>`（别名 `/savesync archive-reopen <存档>`）（T16） | 归档重开：仅世界内、目标不能是当前打开世界；校验受管/无活跃 archive op/活跃 helper/未完成 journal 后**仅打开确认窗**（不入队不写文件）；确认窗 5 秒后「继续」→ 入队 QUEUED + 启 worker；详见 §7.11/§8.7 |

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
   - **T13 先查后台 helper 冲突**（在 `autoPullEnabled()` 判断之前、在 `startSync`/`openWorld` 之前）：该受管存档存在外部活跃 helper → 取消本次原版调用，显示 `HelperConflictScreen`（§8.5/§7.9），**不 startSync**；无冲突才继续；
   - 命中受管存档且 `enabled && autoPull` → 取消本次原版调用，显示 `SyncGateScreen`（“正在检查并同步存档…”），后台 worker 调 `startSync(SyncOptions.defaults())`。
3. 结果回主线程：
   - `PROCEED`（`NO_OP` / `FAST_FORWARDED` / `FORCE_MERGED` / `OVERWRITTEN_LOCAL` / `KEPT_LOCAL` / `AHEAD_PUSHED` / `AHEAD_PENDING`，且 `enterWorldAllowed`）→ `runtime.enterWorld(save, offline=false)` 置 `worldActive=true` → 以重入标记（`ThreadLocal BYPASS`）重调同一个 `openWorld`，Mixin 放行原版；`KEPT_LOCAL`/`AHEAD_PENDING`/`FORCE_MERGED`/`OVERWRITTEN_LOCAL` 在聊天栏给 ⚠ 警告。原版 `openWorld` 调用返回正常后 → `runtime.startHelperForWorld(save)` 启动独立 helper（§7.8；仅在线放行；失败只 WARN）。
   - `NEEDS_CONFIRM` → 若 `dirty.*` 配置为 `confirm`（默认）：显示确认界面（按钮见 §8）；若配置为 `keep_local`/`force_merge`/`overwrite_local`：按配置执行（危险策略会先 ⚠ 警告）。
   - `BLOCKED`（ERROR / DIVERGED_REFUSED / REFUSED_* / BLOCKED_WORLD_OPEN / BUSY / CANCELLED 等）→ 错误界面；**默认不进入世界**；可重试或返回。其中 `ERROR` 且错误码 `FETCH_FAILED`/`GIT_TIMEOUT` → 标题 **“无法连接 GitHub”**、正文前缀“无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。”；`ERROR+BUSY` → 标题“上一同步操作仍在收尾（BUSY）”，提示稍候重试（不卡死）。离线跳过按钮仍只在既有白名单（`DIVERGED_REFUSED` 或 fetch 阶段错误码）出现。
4. 取消/Esc/返回：PROGRESS 阶段先暂停计时并弹警告确认窗（§7.7）；确认后调 `runtime.cancelRunning(save)`（core `SyncService.cancelRunning()` 中止在途 Git 子进程/等待，不永久关闭 service）→ 回到点击“玩”之前的界面并调用原版 `onFail` 刷新列表；后台结果按 generation/cancelled 丢弃；不打开世界、不写档。CONFIRM/ERROR 阶段按“取消/返回”直接回列表（不弹确认）。
5. 放行后原版 `openWorld` 若抛异常或 `onFail` 被调用：`runtime.abortEnterWorld` 复位 `worldActive`，不触发自动推送；界面显示错误。
6. 门禁**永远不会在世界打开期间**执行 pull/reset/commit：同步全部发生在原版 `openWorld` 真正开始之前。
7. **PROGRESS 体验（T10）**：标题 + 阶段说明（按已用时间比例：`<1/3` → “阶段 1/3 · 正在连接远端并检查更新（fetch）…”，`<0.72` → “阶段 2/3 · 正在核对本地与远端存档状态…”，否则 “阶段 3/3 · 正在应用更新并校验文件…”）+ **伪进度条**（填充=`已用时间/总预算`，0–100%，橙色 ≥85%）+ **“剩余 N 秒”**（向上取整，≤5 秒变橙）+ 小字“进度按等待时间估算，非真实下载字节进度”。进度/倒计时每帧由 `System.nanoTime()` 与 `session.deadlineNanos` 直接计算（`GateTiming`），不重建控件也持续变化；**不是真实字节进度**。时序/超时/取消细节见 §7.7。

`--quickPlaySingleplayer` 会绕过标题界面，因此标题按钮/Mods 菜单 Config 不在该路径上出现（见 §9 验证方式）。

### 7.2 退出世界后：自动提交与推送（`autoPush=true` 且 `enabled=true`）

触发点：`ServerStoppedEvent`（集成服务器已完全停止、存档保存完成、`session.lock` 释放；NeoForge 在服务器线程派发）。`SaveSyncClient.onServerStopped` 读取 `server.getWorldPath(LevelResource.ROOT)`，**直接**调用 `runtime.onWorldStopped(saveDir)`（不经 `mc.execute`；直接退出游戏时主线程任务队列可能不会被 drain，走主线程会丢自动推送）。

`onWorldStopped(stopped)` 顺序：

1. `synchronized` 复位会话：`activeSave` 对应服务 `setWorldActive(false)`、清 `activeSave/worldSessionOpen/offlineSession`（若 stopped 与记录不一致会 WARN，并按实际 stopped 继续处理；只清理不匹配记录的服务）；
2. 用扫描快照 `managedByDir(stopped)` 兜底解析受管存档（Windows 大小写不敏感匹配）；
3. 分支：
   - **本次经门禁跟踪**（`tracked`，包括自动拉取会话）：
     - `offline=true`（用户显式“仍要进入（不同步）”）→ 跳过自动推送，聊天 WARN 提示“避免扩大分叉；可手动 `/savesync push <名>`”；
     - `enabled && autoPush` 且 **`isHelperStarted(stopped)` 为真**（本存档独立 helper 已启动且**实际存活**）→ **不做进程内 autoPush**：只复位状态并交给 helper。聊天 INFO：`[名] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送（若 helper 异常退出，下次启动/退出仍会补推）。`；`savesync.log` INFO：`退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`；`remember` 摘要 `[名] 退出世界（交给独立 helper 在游戏进程退出后提交推送）`。**不会**出现 `世界已关闭，开始后台自动提交与推送…`。之后游戏进程真正退出 → helper 检测到并 autoPush（§7.8）。
     - `enabled && autoPush` 且 helper 未启动/已死/已取消终态（或 `autoPull=false` 从未启动 helper）→ 提交 worker 任务 `autoPush()`（**进程内兜底**，原行为：聊天 `世界已关闭，开始后台自动提交与推送…`）；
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

### 7.7 门禁 20 秒超时、倒计时、伪进度、取消确认（T10）

- **预算**：`[git].startupTimeoutSeconds`（默认 **20**，范围 5–300，TOML 越界由 NeoForge 校正；`SyncSettings` 越界回退 20）。**单次 PROGRESS（更新检查/拉取）尝试的总预算**：首次门禁、重试、用户在 CONFIRM 选择策略后的重拉、配置的危险策略自动重拉，各自在 `startPull` 时以“`System.nanoTime()` + 预算”重新计算 `deadlineNanos` 并递增 `session.generation`（新期限/新代次）。
- **不计时的阶段**：CONFIRM（CASE 2/4 用户选择）与 ERROR 阶段进入时即清 `deadline`；取消确认窗显示期间暂停计时（保存 `pausedRemainingNanos`，选“继续等待”从剩余时间继续，不重置为完整预算）；重试重新计时。
- **PROGRESS 显示**：标题（“正在检查并同步存档…”；策略重拉时“正在应用所选策略并重新校验…”）+ 阶段文字（按已用时间比例 `<1/3` → “阶段 1/3 · 正在连接远端并检查更新（fetch）…”；`<0.72` → “阶段 2/3 · 正在核对本地与远端存档状态…”；否则 “阶段 3/3 · 正在应用更新并校验文件…”）+ **伪进度条**（填充=`已用时间/总预算`，0–100%，≥85% 变橙）+ **“剩余 N 秒”**（向上取整，≤5 秒变橙）+ 小字“进度按等待时间估算，非真实下载字节进度”。均由 `GateTiming` 从 `Session.deadlineNanos` 实时计算（每帧 `render`/`tick`，不重建控件）；**不是真实字节进度**。
- **超时**：`SyncGateScreen.tick()` 在 PROGRESS 到达 deadline 时调用 `OpenGateCoordinator.onTimeout`（仅一次）：清 deadline、`generation++`（使在途/排队结果作废）、`runtime.cancelRunning(save)`（core `SyncService.cancelRunning()`：取消当前 Git 子进程/等待，不永久关闭 service）→ ERROR 屏：标题 **“无法连接 GitHub”**；正文 `N 秒内未完成更新检查，请检查网络后重试。\n已自动中止本次更新检查（不会打开世界）。\n若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。`（`cancelRunning` 返回 false 时追加“后台操作可能仍在收尾；重试若提示 BUSY 请稍候”）；按钮仅 **“重试”**、**“返回存档列表”**（result=null，**不提供“仍要进入”**）；日志 WARN `打开前更新检查超时（N 秒）：已请求中止后台操作，cancelRunning=…；不会打开世界 [名]` + 聊天 WARN。
- **连接失败/超时错误**：`OpenPolicy.isConnectionFailure(outcome,errorCode)` = `ERROR && (FETCH_FAILED || GIT_TIMEOUT)` → ERROR 标题同为 **“无法连接 GitHub”**，正文前缀“无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。”+ core 消息/告警；既有离线跳过按钮仍仅在白名单（`DIVERGED_REFUSED` 或 fetch 阶段错误码）出现（离线会话 `offline=true`：退出不自动推送、不启 helper、提示手动处理）。`BUSY` → 标题“上一同步操作仍在收尾（BUSY）”，提示稍候重试（反复重试不卡死）；`DIVERGED_REFUSED`→“本地与远端已分叉（禁止自动重置）”；`BLOCKED_WORLD_OPEN`/拒绝类各按文案提示。
- **取消**：PROGRESS 点“取消”或按 Esc → **先暂停计时并弹警告确认窗**（`ConfirmScreen`）：标题“中止同步并返回存档列表？”；正文“将中止本次更新检查/同步并返回存档列表，不会打开世界。\n若更新已应用，已完成的部分会保留在存档目录中（不会回滚）。\n\n选择“继续等待”可回到同步界面继续倒计时。”；按钮 **“中止并返回存档列表”** / **“继续等待”**。确认 → `onCancel`：`cancelled=true`、`generation++`、deadline=0、`runtime.cancelRunning(save)`、日志 INFO `打开前同步已取消（用户中止/返回）：[名] 已请求中止后台操作，cancelRunning=…；不会进入世界` → 恢复原界面并调原版 `onFail` 刷新列表。CONFIRM/ERROR 的“取消/返回”不弹确认窗（无在途网络操作），`onCancel` 同样 `cancelRunning`（幂等）。
- **迟到结果/排队任务**：`handleResult` 仅在 `!session.cancelled && generation == session.generation && mc.screen == screen` 时生效；取消/超时后旧结果丢弃，绝不 `enterWorld`，无 `worldActive` 残留（`enterWorld` 只在 PROCEED 时调用；`openWorld` 抛异常/`onFail` → `abortEnterWorld` 复位）。`startPull` 提交给 worker 的任务在**开始执行前**检查 `session.cancelled || session.generation != generation` → 取消/超时/被新请求取代的排队旧任务直接跳过，不触碰存档（在途任务由 `cancelRunning` 中止）。
- **重试**：`onRetry` 清 `lastResult/offline` → `startPull(defaults)`：新 generation + 新 deadline（重新读取最新 `startupTimeoutSeconds`）；若上一操作尚未收尾，core 返回 `BUSY` → 错误屏提示稍候再试；`inFlight` 用唯一 `Flight(label,token)`，旧任务收尾不会误删新任务的“忙”标记；worker 任务开始 `Thread.interrupted()` 清残留中断标志。
- 纯逻辑：`GateTiming`（`newDeadlineNanos/remainingMillis/remainingSeconds/progressFraction/stageIndex/stageLabel/barWidth/countdownLabel/clampTimeoutSeconds/clampPollSeconds`）；单测 `GateTimingTest` 6 项。

### 7.8 独立 helper 进程（T10 启动；T14 总超时/journal/resume）

**启动条件**：`enabled && autoPush && helper.enabled`，且门禁**在线 PROCEED**、原版 `openWorld` 调用返回正常 → `runtime.startHelperForWorld(save)`；离线跳过、`autoPull=false`（无门禁）、`enabled=false`、`autoPush=false`、`helper.enabled=false` 均**不启动** helper。启动失败只 `logWarn`（`helper 启动失败/异常（保留进程内 autoPush/ServerStoppedEvent 兜底，不影响进入世界）…`），不影响进入世界。

**启动方式**（`HelperLauncher`）：`java <轻量 JVM 参数> -cp <当前模组 jar/classes> dev.savesync.helper.PushHelperMain --repo <abs> --parent-pid <当前JVM pid> --interval-seconds <pollSeconds> --branch <branch> --allowed-remote <每条 managedRemotes> --push-blocked-remote <每条> --allow-public-remote-sync true|false --token-env <tokenEnv> --token-file <绝对路径，为空则不传> --author-name SaveSync --author-email savesync@localhost --chunk-threshold-bytes <字节> --chunk-size-bytes <字节> --push-batch-bytes <字节> --push-batch-max-files <N> --exclude <每条 extraPatterns> --log-file <gameDir>/logs/savesync-helper.log --journal-file <repo>/.git/savesync/push-journal.json --timeout-seconds <秒> --state-dir <gameDir>/config/savesync/helpers --tray true`；`--dwell-seconds` 不传（helper 默认 6 s，仅托盘成功显示后等待）。`--resume` 时额外加 `--resume`，`--timeout-seconds` = `HelperTimeouts.resumePushSeconds(remainingBytes)`，`--parent-pid` 仍为当前游戏 pid。
- **java**：`<java.home>/bin/javaw.exe`（Windows，无控制台闪窗；否则 `java.exe`/`java`，再退 PATH `java`）。
- **classpath**：优先 classloader 资源 `dev/savesync/helper/PushHelperMain.class` 定位当前 jar/classes 根；回退本类 CodeSource、`java.class.path` 中含 helper 的条目、`<gameDir>/mods/savesync*.jar`。helper 零外部依赖（JDK + 同 jar 的 `dev.savesync.core`/`helper`）。
- **轻量 JVM 参数**（`HelperLauncher.HELPER_JVM_ARGS`，普通与 resume 两处，位于 `-cp` 之前）：`-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`。实测见 §9.3。
- **detach**：`ProcessBuilder` 启动；`stdout/stderr = Redirect.DISCARD`；stdin 关闭；**不 waitFor**；保存 `Process` 句柄仅用于存活判断。helper 脱离游戏线程，不占游戏线程。
- **去重**：按存档绝对路径（`helperProcesses`/`helperStarted`）在**本 JVM 会话**内去重——`isHelperStarted(path)` 仅当 helper **实际存活且未终态**时为真（`Process.isAlive()` 且 state 非终态；或 state `gamePid==当前 pid && 非终态 && helperPid 存活/startInstant 匹配`）；helper 终态后即便进程仍在通知/dwell 6 s 内也返回 false；同一存档只启动一个；已死/被取消后再次进入可重新启动。不同受管存档各自一个 helper（各自仓库，不冲突）。
- **进程与通知**：helper 轮询 `parent-pid`（`--interval-seconds`=pollSeconds，默认 15，5–120；启动即查，父进程退出后最多约该秒数内检测；`ProcessHandle.isAlive` + 启动时刻防 PID 复用）；**父进程在 shutdown hook 期间仍算 alive**。通知（系统托盘，右下角；无托盘/headless 时只写日志 `traySupported=false`）：“游戏运行中，退出后自动提交推送” → 退出后“游戏已退出，正在提交推送…” → 成功“已推送 N 个提交/无需推送”/失败“同步失败，本地提交已保留（错误码/摘要）”/超时“后台推送超时，未完成批次已保留”/取消“后台同步已取消”等；通知后 dwell 6 s 自行退出。**helper 成功/超时/取消确认完成后均自行退出**（exit 0 成功或经 control 取消；exit 1 非取消失败/超时/取消未确认；exit 2 参数；exit 3 未预期）。日志 `logs/savesync-helper.log`（`STAGE=WAIT/GAME_EXITED/SYNC_BEGIN/PUSHING/SYNC_DONE/DONE`、`STAGE=TIMEOUT`、`STAGE=RESUME`、`[JOURNAL]`、`traySupported=`、`[NOTIFY]` 行；已脱敏；token 值不进 argv/日志）。
- **与进程内 autoPush 的关系（lead 裁决，helper 独占）**：helper 已启动且**仍存活（未终态）**时，`ServerStoppedEvent → onWorldStopped` **不再做进程内 autoPush**：只复位会话并交给 helper（聊天 `[名] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送（若 helper 异常退出，下次启动/退出仍会补推）。`；日志 INFO `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`）。因此正常“退回标题”暂不推送；**退出游戏进程后由 helper 独立 commit+push**。helper **未启动/已死/已被取消（终态）** → 走原进程内 autoPush 兜底（`世界已关闭，开始后台自动提交与推送…`，shutdown hook 最多等 20 s）。`autoPull=false` 无 helper → 始终进程内兜底；离线跳过不自动推。进程内 autoPush 只在父 JVM 存活期执行，helper autoPush 只在父进程真正终止后执行 → 正常生命周期**顺序执行不并发**；无跨进程文件锁，若历史上旧补偿逻辑与新实例并发（理论），先到者成功、后到者 noChanges 或失败保留本地提交，不丢数据不 force。
- **启动补推**：`runtime.start()` 对每个受管存档先查 `blockingHelperState`（外部活跃 helper）与 journal；有外部活跃 helper → 日志 `启动补推跳过：后台 helper 正在处理该存档（…）`；journal 未完成/取消待确认 → 日志 `启动补推跳过：存在未完成的分片推送记录（…）`；均跳过该存档补推（避免并发写）；其余保留原 AHEAD 补推。
- **E2E/使用建议**：要证明“helper 独立推送”，在受管世界内直接结束游戏进程（强杀/关窗）→ 无进程内 autoPush → helper 检测父进程退出后独立推送；正常“退到标题后退出游戏”则由 helper 在进程退出后接管（进程内已跳过）。

### 7.9 后台推送冲突门禁（T13；T14 活跃写者规则更新）

**IPC（`dev.savesync.helper.HelperIpc`，模组与 helper 共用）**：目录 `<gameDir>/config/savesync/helpers/`（`--state-dir`）；`key = HelperIpc.repoKey(repo)` = 规范化 repo 路径（`toAbsolutePath().normalize()` → 可访问时 `toRealPath()` → `/` → Windows 下整体小写）的 UTF-8 SHA-256 前 16 位小写 hex。
- `<key>.state.json`（helper 写，~2 s 心跳/阶段变化时原子写）：`helperPid, gamePid, repoPath, repoName, phase, message, updatedAtMs, startedAtMs, final, cancelRequested, helperStartInstantMs, commitsCreated, batchesPlanned, batchesPushed, pendingPushed, pendingRemaining, errorCode, localHead, remoteHead`。phase：`WAITING_FOR_GAME_EXIT | GAME_EXITED | SYNC_BEGIN | PUSHING | DONE | NO_CHANGES | CANCELLED | FAILED`；终态 `DONE/NO_CHANGES/CANCELLED/FAILED`（`final=true`）。
- `<key>.control.json`（模组写）：`{requestId, action:"cancel", requestedAtMs}`（`HelperIpc.writeControl`，原子写）；`<key>.ack.json`（helper 写）：`{requestId, status:"CANCELLED"|"ALREADY_DONE"|"NOT_RUNNING"|"CANCEL_FAILED", message, updatedAtMs}`。helper watcher 约 300 ms 轮询 control；同 requestId 只处理一次；终态 state/ack 保留在磁盘（不自动清理；门禁按 phase/final 忽略）。
- 文件均原子写、小 JSON；**不含 token/凭据**（message 经 `Log.sanitize`）。

**何时算冲突（`HelperConflict.isActiveBlocker(state, 当前 JVM pid)`，T14 规则）**：`state != null && !state.isFinal() && helperPid 存活（ProcessHandle.isAlive；helperStartInstantMs>0 时与 OS 启动时刻比对，差 >10 s 视为 PID 复用→已死）` 且 **不是“本进程自己的 `WAITING_FOR_GAME_EXIT` helper”**。即：
- `PUSHING` / `SYNC_BEGIN` / `GAME_EXITED`：**无论 `gamePid` 是否当前进程**都算活跃写者 → 挡（含「继续推送并返回」启动的 resume helper：`gamePid==当前 pid`、初始 phase=`PUSHING`）；
- `WAITING_FOR_GAME_EXIT`：仅 `gamePid != 当前 pid`（旧游戏遗留）挡；`gamePid == 当前 pid`（本局进入世界后启动、等待本进程退出）**不挡** → 退回标题后再进同一存档正常放行、不重复启动 helper；
- 终态 / helperPid 不存活 / 无 state / PID 复用 → 不挡，按后续 journal/原门禁。
- **心跳 >10 s 未更新仅警告，仍保守按冲突处理**（只要 helperPid 存活且非终态）。helper 释放/退出后下次点击自动放行。
- 纯逻辑：`HelperConflict`；单测 `HelperConflictTest` 11 项。

**门禁顺序（`OpenGateCoordinator.tryIntercept`，Mixin 在 `openWorld` HEAD 调；均在 `startSync`/`openWorld` 之前；①②③ 即使 `autoPull=false` 或 `enabled=false` 也检查，前提是存档在扫描快照中为受管）**：
1. **journal `CANCEL_PENDING`** → `PendingPushScreen(cancelPending=true)`（§8.6）；
2. **活跃写者 helper** → `HelperConflictScreen`（§8.5）：不 startSync、不 openWorld；日志 WARN `发现后台同步 helper 正在处理该存档（不 startSync、不 openWorld，先显示冲突界面）：[名] 阶段=…（…）；helperPid=…，gamePid=…，最近心跳=…，[已请求取消]，消息=…`；
3. **无活跃 helper 且 journal 未完成**（`PushJournal.isUnfinished`：ACTIVE/TIMED_OUT/INTERRUPTED/FAILED，且非 CANCEL_PENDING）→ `PendingPushScreen(cancelPending=false)`（§8.6）；日志 WARN `发现未完成的分片推送（journal phase=…；已推 k/N 批，剩余 m 批约 X，预计继续推送约 T）：无活跃 helper，显示“分片推送未完成”界面（不 startSync、不 openWorld）：[名]`；
4. 否则：若 `enabled && autoPull` → 原 `SyncGateScreen`（§7.1/§7.7）；否则放行原版（`autoPull=false` 或 `enabled=false` 无 journal/冲突时不拦截、不 startSync、不启 helper）。
- 本进程自己的 WAITING helper 不挡（②跳过）；resume helper 在 PUSHING/SYNC_BEGIN 时被②挡住 → 用户「继续推送并返回」后再次点击同存档进入冲突界面（可等待/取消后台推送）。
- 极短窗口：resume helper 刚启动、state 尚未落盘但 journal 已被 `markResuming` 置 ACTIVE（无活跃 helper）→ 可能再次显示③“未完成”界面；再点继续即可（helper 启动即写 state，窗口通常 <300 ms）；不会损坏/重复提交（同 PATCH 幂等由 core 保证；mod 侧 `startResumeHelper` 启动前若发现已有活跃 helper 则直接返回列表）。
- **手动操作守卫（T13/T14）**：`/savesync pull|push|retry|init` 对存在活跃 helper 或未完成 journal（含 CANCEL_PENDING）的存档拒绝并提示；`retry` 无参时跳过此类存档；`SaveSyncScreen` 对这类存档禁用手动拉取/推送/重试/初始化并在行内显示 `· 后台同步中（阶段）` / `· 分片推送未完成（已推 k/N 批）` / `· 上次取消尚未完成`。
- 门禁检查读取 state/journal 是主线程小文件读；异常一律降级继续（不卡死打开世界）。`ManagedByDir` 未命中（未受管/快照无此存档）→ 不拦截、不查。

### 7.10 分片推送 journal 与“继续推送/取消推送/继续取消”（T14）

**journal 文件**：`<save>/.git/savesync/push-journal.json`（**在 `.git` 内，不污染工作区**；`PushJournal.defaultFile/fileFor(repo)`；helper `--journal-file` 可覆盖；mod 通过 `-journal-file` 显式传同路径）。字段：`version(1), repo, branch, runId, planId(=runId), createdAt, updatedAt, phase, plannedBatches, plannedBytes, totalBytes(=plannedBytes), pushedBatches, pushedBytes, pendingBatches, remainingBytes, batches[{index,sha,files,bytes,state,pushedAtMs}], lastError`；phase ∈ `ACTIVE | TIMED_OUT | INTERRUPTED | CANCEL_PENDING | CANCELLED | COMPLETED | FAILED`；batch state ∈ `PENDING | COMMITTED | PUSHED | CANCELLED`。原子写；不含 token/凭据；小文件。
- 写入时机（helper/core 的 `JournalTracker` + `PushProgress`）：开始实际同步 → （resume 沿用旧 `runId/createdAt` 与 PUSHED/COMMITTED 批，丢弃 PENDING 重新规划；fresh 新 runId 覆盖新计划）`ACTIVE`；每批 commit 后该批 `COMMITTED`+sha；push 成功 → `PUSHED`+pushedAtMs 并累计 `pushedBatches/pushedBytes`、`pendingBatches=planned-pushed`、`remainingBytes=max(0,plannedBytes-pushedBytes)`；全部成功 → `COMPLETED`（pending=0/remaining=0）；总超时 → `TIMED_OUT`；非取消失败 → `FAILED`+lastError；取消请求到达 → **立即 `CANCEL_PENDING`**（随后确认完成→`CANCELLED`，或取消预算超时→保持 `CANCEL_PENDING`）；外部中断→`INTERRUPTED`。**已 PUSHED 批不再重推**（resume 走正常 autoPush：`origin/main..HEAD` 只含未推提交 + 对剩余工作区提交新批）；0 批可推的 resume 也写 `COMPLETED`，不残留 ACTIVE。
- **终态 journal（COMPLETED/CANCELLED）保留在磁盘不删除**；门禁读到终态忽略（继续走原门禁/后续正常同步）。下一次 fresh 同步会覆盖新计划。`Cancel` 边界：已成功推送的批次**无法 force 撤回**；取消只中止当前与后续批次；本地提交保留；下次正常门禁/autoPush 可能补推剩余本地提交（要彻底不自动推可设 `autoPush=false` 或不启动 helper）。
- **门禁判定**（`PendingPush`，§7.9 顺序）：`needsCancelPendingScreen(plan)`=phase CANCEL_PENDING；`needsUnfinishedScreen(plan)`=`isUnfinished && !isCancelPending`；`summary(plan)`=`已推 k/N 批，剩余 m 批约 X，预计继续推送约 T`；`resumeTimeoutSeconds`=`HelperTimeouts.resumePushSeconds(remainingBytes)`=`clamp(30+ceil(bytes/524288),30,3600)` 秒；`cancelTimeoutMs`=`HelperTimeouts.cancelSeconds(remainingBytes)*1000`=`clamp(20+ceil(bytes/(16*1024*1024)),20,180)` 秒（**正字节数向上取整：如 600 B → 21 秒**）；`formatBytes`（B/KiB/MiB/GiB）、`formatDuration`。
- **「继续推送并返回」**（未完成界面）：`runtime.startResumeHelper(save)` → `HelperLauncher.launchResume(gameDir,s,repo,当前pid, resumePushSeconds(remainingBytes))`（`--resume --timeout-seconds N --journal-file … --state-dir …`，detach）；成功后 `PushJournal.markResuming(file)`（ACTIVE，占位）并立刻返回存档列表（聊天 INFO：已在后台继续推送…）；失败留在界面显示 `无法启动后台续推`（journal 未改，可重试/返回）。resume helper 启动即写 state `PUSHING`（gamePid=当前）→ 下次点击该存档被②判冲突（可等待/取消后台推送）；resume 期间 `startResumeHelper`/界面不会重复启动（有活跃 helper 时门禁先走②）。
- **「取消推送」**（未完成界面；此时按门禁顺序③应无活跃 helper）：`runtime.markPushJournalCancelled(save, reason)` → `PushJournal.markCancelled(file, reason)`（phase→CANCELLED，未 PUSHED 批→CANCELLED，pending/remaining→0，lastError=reason；已推批计数保留）→ 返回列表；失败留在界面提示 `无法取消未完成的分片推送`。若此刻发现 helper 已活跃 → 不改 journal，返回列表并提示重进走冲突界面。
- **「继续取消并返回」**（CANCEL_PENDING 界面；2026-12-30 取消语义修复后）：重新读 journal/state：若 journal 已非 CANCEL_PENDING（helper 已完成收尾/已是终态）→ 按终态给准确结果并返回列表（`COMPLETED`→聊天“后台同步已完成（远端已包含本次提交）”；`CANCELLED`→“后台同步已取消（已确认进行中批次未写入远端）”；其它→“后台推送已结束但未完成”）；若 helper 仍存活非终态 → `runtime.requestHelperCancel(save)`（写 control）→ 界面 `正在确认取消后台推送…`（正文说明后台先清理推送进程树并只读对账远端，等待 `cancelSeconds` ≤cancelSeconds，覆盖清树/对账耗时），`tick` 每 150 ms 非阻塞轮询：① journal 离开 CANCEL_PENDING → 按上述终态结果返回；② 匹配 ack `CANCELLED`/`ALREADY_DONE`：先复核 journal 是否已终态（是→按终态）；若 helper 已退出且 journal 仍 `CANCEL_PENDING`：`CANCELLED` → `markCancelled` 补标→返回；`ALREADY_DONE` → **不误标 CANCELLED**（保留 journal，聊天/日志说明，返回后门禁按 journal 复核）；若 helper 仍存活 → 继续等 journal 落盘；③ 无匹配 ack 且 helper 已死/终态 → 先复核 journal 终态；仍 `CANCEL_PENDING` → `markCancelled` 确认取消→返回；④ 到达 `cancelSeconds(remainingBytes)` 先最后复读 ack/journal；仍非终态或 ack `CANCEL_FAILED`/`NOT_RUNNING` → 保持 `CANCEL_PENDING`、日志/聊天（“后台可能仍在清理进程树/只读对账；不会宣称已取消”）、返回列表（下次点击仍显示“上次取消尚未完成”）。若 helper 已死/无活跃 helper → 直接 `markCancelled` 确认取消→返回列表。**所有结果都返回列表、不自动 open**；用户重新点击该存档才会重新走门禁（终态后放行/正常门禁）。
  - 说明：`markCancelled` 仅用于“无活跃 helper/已退出且 journal 仍 pending”的确认；核心对账（`PushBatcher.reconcileCancelled`）若确认远端已含本地 HEAD，helper 会写 `COMPLETED`+ack `ALREADY_DONE`，此时绝不走 CANCELLED。`CANCELLED` 的语义=**进程树已清理 + 只读对账确认进行中的批次未写入远端**（之前已 PUSHED 的旧批保留计数 k/N；无法 force 撤回）；对账无法确认的边界见 §9.4/§10.1。
- 纯逻辑：`PendingPush`；单测 `PendingPushTest` 8 项（phase 分类、摘要/估算、字节/时长格式、`markCancelled` 真实 journal、CANCEL_PENDING 保持、文件位置）；T14 夹具实测见 §9.3。

### 7.11 T16 归档重开（Archive & Reopen）模组集成（契约 `docs/ARCHIVE-REOPEN.md` v1）

> 范围：mod 侧命令/3+1 个屏幕/门禁接线/配置/lang/Launcher/守卫；`dev.savesync.archive/**`（`ArchiveStore/ArchiveOp/ArchiveRemote/ArchiveException/ArchiveWorkerMain` 等）与 helper/core 由 core-h；workflow 由 workflow-h；Structure-1/E/D 由 seeder-h。**未启动真实 worker / 未触网**的 mod 侧夹具见 §9.5；真实 worker+mock API/真实 E2E 由 test-h/e2e-h 验证。

- **配置**：`[archive].enabled=true`、`[archive].chunkTimeoutSeconds=1800`（范围 60–7200，越界 `SyncSettings` 回退 1800）。总键 **32**（30→32）；`SyncSettings` 末尾组件 `archiveEnabled()`、`archiveChunkTimeoutSeconds()`（所有 `new SyncSettings(...)` 构造需补两参；`defaults()` 含 `true,1800`；常量 `DEFAULT/MIN/MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS`）。`SaveSyncConfig`：`ARCHIVE_ENABLED`、`ARCHIVE_CHUNK_TIMEOUT_SECONDS`；`[archive]` 分组带 `.translation("savesync.configuration.archive[...]")`；lang zh/en 各 **105** 键（旧 98 + 7）。`/savesync config` 输出 archive 行。
- **命令**（`SaveSyncCommands`）：`/savesync archive <存档名>` 与别名 `/savesync archive-reopen <存档名>`（greedy string；支持存档名/1 起始序号/完整路径）。在 worker 线程 `scanNow` + `SaveSelector` + 用户态判定（不阻塞服务器/客户端线程）；错误经聊天栏**红字**（`sendFailure`），不开窗、不写文件。校验顺序（`ArchiveCommandPolicy.check`）：`DISABLED`（`[archive].enabled=false`）→ `NOT_IN_WORLD`（须在打开的世界内：`runtime.activeSave()!=null && worldSessionOpen()`）→ `NO_TARGET` → `TARGET_NOT_FOUND` → `TARGET_NOT_MANAGED` → `TARGET_IS_CURRENT_WORLD`（目标路径==当前打开世界）→ `ALREADY_ARCHIVING`（目标有活跃 archive op）→ `ACTIVE_HELPER`（`blockingHelperState!=null`）→ `UNFINISHED_JOURNAL`（`readPushJournal` 未完成/取消待确认）。全部通过仅记录日志并经反射调用 `client.ArchiveClientBridge.openConfirm(save)`（`Minecraft.execute` 切客户端主线程）打开 `ArchiveConfirmScreen`——此时**不入队、不启动 worker、不修改任何文件**。红字原文见 §8.7–8.9 与 `ArchiveCommandPolicy.message`；帮助新增两行（`/savesync archive <存档>`、`/savesync archive-reopen <存档>`）。
- **预览（不联网）**：`runtime.archiveLocalSeq(save)`=`ArchiveRemote.readLocalSeq`（根目录 `savesync-archive-seq.txt`；缺失/非法→0，不抛）；`archiveNextSeq`=`ArchiveStore.peekNextSeq(gameDir,saveDir)`=max(本地 seq, 旧 op 的 reservedSeq/seq，含失败预留)；`archiveTagPreview`=`ArchiveStore.peekTagTemplate`（tagUser=存档仓 `git config user.name` 规范化、缺省 `SaveSync`；返回如 `0-<C_sha>-SaveSync-2026-12-30-21.30`；`<C_sha>`/时间由 worker 构造 C 时确定，实际以 worker 为准）。确认窗显示“当前本地 seq → 本次分配 seq（新单提交内 seq 写入 next+1）”与 tag 预览模板。
- **确认窗**（`ArchiveConfirmScreen`，§8.7）：5 秒强制等待由纯逻辑 `ArchiveConfirmTiming`（`HOLD_MS=5000`；`deadlineNanos(start)`、`remainingMs/Seconds` 向上取整、`canContinue(deadline,now)`、`buttonLabel`=`继续（N 秒）`/`继续`、`countdownLabel`）驱动；**从窗口创建起算**、不因重绘/鼠标重置；Esc/取消仅关闭。点「继续」→ `runtime.startArchive(save)`：`ArchiveStore.enqueueArchive(gameDir, saveDir, saveName, settings.branch())`（**传 `[remotes].branch`**，可非 main 测试分支；写入 QUEUED op；ArchiveException 中文直接红字）→ `ensureArchiveWorker(settings)`。成功→聊天 INFO 归档已开始 + 关闭；失败分两类：入队失败（无 op → 红字 `归档重开未能开始`，可重试确认）、已入队但 worker 未起（目标已 Block；红字 `归档任务已入队，但后台 worker 未启动`；可「重试启动 worker」仅 `ensureArchiveWorker`，不重复 enqueue）；错误同时写 ERROR 聊天。**确认后没有取消入口**。
- **门禁顺序**（`OpenGateCoordinator.tryIntercept`，均先于 `startSync`/`openWorld`）：**⓪ 活跃 archive op → `ArchiveBlockScreen`（最高优先；`ArchiveGatePolicy.isActiveOp(op)`=op.active()（非终态 QUEUED/PREPARING/UPLOADING_CHUNKS/DISPATCHED/WAITING_RELEASE/RELEASE_READY/FORCE_PUSHING/FINALIZING）；**无论 `archive.enabled`、`autoPull`、`enabled` 如何都挡**）→ ① journal CANCEL_PENDING（不变）→ ② 活跃 helper（不变）→ ③ 未完成 journal（不变）→ ④ **archive 序号预检**（仅 `ArchiveGatePolicy.shouldPrecheck(archiveEnabled, autoPullEnabled())`；即 `archive.enabled && enabled && autoPull`）→ ⑤ 原 `SyncGateScreen`（20s/取消/确认/白名单离线等不变）**。`archive.enabled=false`：命令禁用、不做④预检/不提示 ADOPT、**⓪ 仍挡活跃 op**；①–③不变。`autoPull=false`：⓪–③仍查（Block/CANCEL_PENDING/helper/journal），不做④，随后按原逻辑放行原版（进程内 autoPush 兜底）。
- **④ 预检（异步）**：显示 `ArchiveCheckingScreen`（可取消）；`OpenGateCoordinator.startArchivePrecheck` 在**守护线程** `savesync-archive-precheck` 调用 `ArchiveRemote.read(saveDir, branch, tokenFile==null?null:tokenFile.toString())`（只读；本地 ls-remote ≤20s / GitHub API connect 5s/request 15s，core-h 实现；不占客户端主线程/不占同步 worker）+ `ArchiveRemote.readLocalSeq`。结果 `mc.execute` 回客户端主线程 `onArchivePrecheckResult`：若 `session.cancelled || generation 变化 || mc.screen != 预检屏` → **丢弃迟到结果**（不 openWorld/不 startSync/无 worldActive 残留）。异常/`info==null` → WARN 日志 `归档序号预检失败（交回原同步门禁/连接错误处理，不误开）` → `openNormalSyncGate`（原 20s 门禁；网络问题由其显示“无法连接 GitHub”/超时；**绝不直接打开世界**）。`remoteSeq > localSeq` → WARN + `ArchiveMismatchScreen`（不 startSync）。相等/均 0/无 seq（legacy）/local 更大 → INFO 预检通过 → 原 `SyncGateScreen`（其 `init→startPull` 设置新 generation 与 20s deadline；预检耗时不计入 20s）。预检取消：`onArchiveCheckingCancel` → `cancelled=true`、`generation++`、INFO 日志、`returnToWorldList`（`previousScreen` + `onFail` 刷新）；不设 `worldActive`。`onArchiveLeave` 用于 Block/Mismatch/预检离开，同样只返回列表。
- **Mismatch（§8.9）**：显示 remote/local seq、远端单提交短/全 SHA、警告（远端已归档重开；继续本地旧历史会分叉/覆盖、本地未同步提交与未提交改动不会保留到新历史）、旧存档自动备份到 saves 外；按钮「取消（返回存档列表）」（不做修改）/「强行覆盖本地并继续」→ `runtime.startAdopt(save, remoteSeq, remoteMainSha)`：`ArchiveStore.enqueueAdopt(..., remoteSeq, remoteMainSha, settings.branch())` → `ensureArchiveWorker` → 聊天 INFO + 返回列表；之后点该存档走 `ArchiveBlockScreen` 直到 COMPLETED（之后 seq 对齐走原门禁）。入队失败红字；已入队但 worker 失败→主按钮变「重试启动 worker」（不重复 enqueue）；Esc/关闭=取消。无 5s 倒计时（仅 Archive 确认窗有）。
- **Worker 启动**（`ArchiveLauncher`）：轻量 JVM `-Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`（`ARCHIVE_JVM_ARGS`，位于 `-cp` 前）；**仅 Windows** 在其后、`-cp` 前追加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`（`WINDOWS_TLS_TRUSTSTORE_ARG`；`jvmArgs()` = `ARCHIVE_JVM_ARGS` + 条件追加；`isWindows()` 按 `os.name`；Linux/macOS 不加；helper Launcher 不加）——Windows 上 JDK HttpClient 直连 GitHub API 的证书链走系统证书库（企业代理/本地根证书只在 Windows 证书库、JDK cacerts 不含时避免 `PKIX path building failed`）；已实测：同 JDK21 无参数 `PKIX path building failed` → 加参数 `status=200`（`test-logs/mod-h-tls-probe.log`）；worker `--help` 带该参数正常。企业代理需自定义 CA 仍失败时可用 `JAVA_TOOL_OPTIONS`（如 `-Djavax.net.ssl.trustStore=…`）或导入系统信任库（worker 不读取 token 文件内容到日志）；`java <jvm> -cp <当前 jar/classes> dev.savesync.archive.ArchiveWorkerMain --game-dir <abs> --parent-pid <当前pid> --timeout-seconds <archiveChunkTimeoutSeconds> --token-env <env名> [--token-file <abs>] --tray true --workflow savesync-archive.yml --branch <settings.branch> --dispatch-ref main --allowed-remote <每个 managedRemotes> [--push-blocked-remote <每个 pushBlockedRemotes>] --allow-public-remote-sync true|false`；cwd=gameDir、stdout/stderr DISCARD、关 stdin、**不 waitFor**；日志 `<gameDir>/logs/savesync-archive.log`（worker 自写，不传 `--log-file`）；token 值绝不进 argv（`--token-env` + `--token-file` 绝对路径；tokenFile 为空则省略该参数）。**测试环境钩子**（仅当环境变量存在：`SAVESYNC_ARCHIVE_API_BASE`→`--api-base`、`_OWNER`→`--owner`、`_REPO`→`--repo`、`_PART_MIB`→`--part-mib`、`_POLL_SECONDS`→`--poll-seconds`、`_DISPATCH_REF` 覆盖默认 main；正常游戏不设 → argv 与契约一致）；本地 bare/mock GitHub API 测试用；正常读取 origin 推导 owner/repo。
- **ensureWorker/去重/续跑**：`runtime.ensureArchiveWorker(settings)`（synchronized）先 `ArchiveStore.workerAlive(gameDir)`（`worker.lock` tryLock；`<stateDir>/worker.lock` 两行 pid/时间）→ 有活 worker 直接返回（`alreadyAlive=true, started=false`；不重复 spawn）；否则 `ArchiveLauncher.launch`。调用点：确认归档/ADOPT（`startArchive`/`startAdopt`）与 **`SaveSyncRuntime.start()` 启动扫描后若 `ArchiveStore.listActive(gameDir)` 非空自动 `ensureArchiveWorker`（重启/中断后自动续跑）**。当前 `op` 状态在 `<gameDir>/config/savesync/archive/<repoKey>.op.json`（core-h `ArchiveStore`；worker 唯一真相；不含 token）。
- **其它联动**：`SaveSyncRuntime` 新增 `archiveOp(ScannedSave|Path)`、`archiveActive`、`archiveActivityLabel`（活跃时 `归档重开中（<phaseLabel>）`/`正在覆盖本地（<phaseLabel>）`）、`archiveLocalSeq/archiveNextSeq/archiveTagPreview/archiveWorkerAlive/archiveWorkerLogFile`、`startArchive/startAdopt/ensureArchiveWorker`、`ArchiveStartResult(ok,enqueued,workerStarted,workerAlreadyAlive,op,pid,message)`、`EnsureWorkerResult`。`SaveSyncScreen`：行内 `· 归档重开中（阶段）`/`· 正在覆盖本地（阶段）`；选中 hint 提示不可进入/不可打断；归档活跃时手动拉取/推送/重试/初始化按钮禁用并由 `guardAction` 拒绝；`/savesync pull|push|retry|init` 拒绝（红字）；`retryAll` 跳过。`start()` 启动补推跳过活跃 archive op 存档；`onWorldStopped` 若存档活跃归档→跳过进程内 autoPush（WARN/聊天）避免干扰 worker；`startHelperForWorld` 遇活跃归档不启动 helper。`archive.enabled=false`：`start()` 不因开关跳过 ensureWorker（已入队 active op 仍需续跑；worker 本身无开关）。`ArchiveConfirmScreen` 经 `ArchiveClientBridge` 打开（命令走反射，避免专用服务器加载客户端类）；`OpenGateCoordinator` 直接使用三个客户端屏幕（其本身只在客户端加载）。
- **已知边界/限制**：见 §10.2。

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

### 8.3 门禁界面（`SyncGateScreen`，2026-12-30 T10 重写）

- **PROGRESS**：标题“正在检查并同步存档…”（策略重拉时“正在应用所选策略并重新校验…”）+ 阶段文字 + 伪进度条 + “剩余 N 秒” + 估算小字（§7.7）；按钮 **“取消”**。`tick()` 到 deadline → 超时流程。
- **取消确认窗**（PROGRESS 点“取消”或 Esc）：标题“中止同步并返回存档列表？”；正文“将中止本次更新检查/同步并返回存档列表，不会打开世界。\n若更新已应用，已完成的部分会保留在存档目录中（不会回滚）。\n\n选择“继续等待”可回到同步界面继续倒计时。”；按钮 **“中止并返回存档列表”**（→ `onCancel`：中止后台+返回列表）/ **“继续等待”**（→ 回到 PROGRESS，从暂停处继续剩余倒计时）。确认窗期间不计时。
- **CONFIRM**（CASE 2/4 用户选择；**不计时**）：标题“检测到本地存档有未提交改动”；按钮同 §8.2 确认行（按 state 可用性显示：强制合并/覆盖本地（二次危险确认）/保留本地并进入/取消并返回存档列表）；点取消→返回列表。
- **ERROR**（**不计时**）：标题按原因：`FETCH_FAILED`/`GIT_TIMEOUT` 或超时 → **“无法连接 GitHub”**；`BUSY` → “上一同步操作仍在收尾（BUSY）”；`DIVERGED` → “本地与远端已分叉（禁止自动重置）”；`BLOCKED_WORLD_OPEN`/`BUSY`/`REFUSED_*` 各按文案；其他 → “无法安全同步此存档”。正文为原因/告警/错误码 + 离线跳过说明；按钮 **“重试”**（`onRetry`：新 generation+新 deadline）/ **“返回存档列表”**（`onCancel`）；**仅**当 `OpenPolicy.allowsOfflineProceed(outcome,errorCode)` 为真（`DIVERGED_REFUSED` 或 fetch 阶段错误码；超时/异常 result=null 时不提供）才多出 **“仍要进入（不同步，不推荐；本次不自动推送）”**。
- **Esc / 关闭**：PROGRESS 阶段 = 弹出取消确认窗（暂停计时）；CONFIRM/ERROR 阶段 = 直接取消并返回（调用原版 `onFail` 刷新列表，不弹确认）。
- 只在世界尚未打开时显示，`isPauseScreen=false`；所有结果按钮“返回/取消”均不打开世界、`worldActive` 无残留。

### 8.4 Mods 菜单配置界面

`SaveSyncClient` 构造器注册 `IConfigScreenFactory` → `ConfigurationScreen::new`（NeoForge 21.1.268 的 `createScreen(ModContainer, Screen)` 构造器方法引用，编译通过）。**仅 `@Mod(..., dist = Dist.CLIENT)` 的客户端类引用 `ConfigurationScreen`/`IConfigScreenFactory`**，专用服务器不会加载这些类（无 dist 崩溃风险；`SaveSyncMod` 本身不引用任何客户端类）。翻译键：`savesync.configuration.title`、`savesync.configuration.section.savesync.common.toml.title`（及裸 `.section.savesync.common.toml` 按钮键）、`savesync.configuration.<section>`（分组标题）、`savesync.configuration.<section>.button`（分组按钮）、`savesync.configuration.<section>.tooltip`、`savesync.configuration.<section>.<key>` 与 `.tooltip`（已按 21.1.268 `ConfigurationScreen`/`ConfigurationSectionScreen` 源码核对）。打开方式：主菜单 **Mods → SaveSync → Config**（仅 COMMON 一个配置 → 自动进入“SaveSync 公共配置”分组页）。
- **2026-12-30 未翻译 key 修复**：NeoForge 的 `ConfigurationSectionScreen.getTranslationKey(key)` 对未显式声明 `Builder.translation(...)` 的项回退到 `modId + ".configuration." + 局部键名`（**不带 section 前缀**）→ 旧实现标题显示 `savesync.configuration.enabled` 等原文（tooltip 因回退 TOML 中文注释才看似正常），且 `[general].enabled` 与 `[helper].enabled` 会撞键。现 `SaveSyncConfig` 对每个 section（`push` 前）与每个值（`define*` 前）显式 `.translation("savesync.configuration.<section>[.<key>]")`，并补齐 10 个分组的标题/按钮/tooltip 与全部选项标题/tooltip（zh_cn/en_us **各 97 键**、键集合一致；`helper.timeoutSeconds` 新增 2 键 + 上述分组键）。新 jar 需实机复核 Mods → SaveSync → 配置 界面全部中文、无 `savesync.configuration.` 原文。

### 8.5 后台推送冲突界面（`HelperConflictScreen`，T13；T14 活跃写者规则沿用）

出现在门禁顺序②（外部活跃 helper，或本进程 resume helper 正在 PUSHING/SYNC_BEGIN）：不 startSync、不 openWorld。
- **CONFLICT**：标题 **“存档正在后台同步推送”**；正文 `存档 [X] 正在后台同步推送（阶段：<中文阶段>），为避免读写冲突，暂不能进入。` + `后台 helper：PID …，最近心跳 …`（+ message；心跳 >10 s 追加 ⚠ 保守提示）+ 两条选择的后果与取消边界（已成功推送批次无法 force 撤回；只中止当前与后续批次；本地提交保留，下次退出/启动或 autoPush 续推）；按钮 **“等待（返回存档列表）”**（不改 state、不取消 helper，直接回原界面 + 原版 onFail 刷新列表）与 **“取消后台推送”**；Esc/关闭 = 等待。日志 `后台同步冲突：用户选择等待（不取消后台 helper、不进入世界），返回世界列表：[名] …`。
- **REQUESTING**（点取消后，2026-12-30 取消语义修复）：`requestHelperCancel` 原子写 `<key>.control.json` → 标题 **“正在请求取消后台推送…”**；正文：后台将**先清理推送进程树并只读对账远端**，再回执“已取消”（确认进行中的批次未写入远端）或“已完成”（远端已包含本次提交）；主等待 `ACK_TIMEOUT_MS=4000` ms；**到期时若 helper 仍存活且 journal 仍为 `CANCEL_PENDING`/`ACTIVE`（清理/对账中），再宽限 `ACK_GRACE_MS=4000` ms（总 ≤8 s）**，不提前判失败/不提前宣称“已取消”；底部动态：前 4 s `等待取消回执：剩余 X.X 秒（最长 4 秒）`，宽限期 `后台正在清理/对账，继续等待取消回执：剩余 X.X 秒（宽限至 8 秒）`；按钮 **“返回存档列表”**（离开不撤销请求；helper 仍处理 control；重进重新检查）。`tick` 每 150 ms 非阻塞读 ack/state/journal：ack → `onAck`；helper 已终态/退出 → 按 journal 终态或“已结束（待门禁复核）”；journal 已终态 → 按终态结果。**不宣称超过已验证范围**（`ACK_TIMEOUT_MS`/`ACK_GRACE_MS` 无配置键；与 `HelperTimeouts.cancelSeconds` 是两套：冲突界面总等 ≤8 s，超时回列表；若 journal 仍 `CANCEL_PENDING` → 下次点击先走“上次取消尚未完成”界面，按 `cancelSeconds` 继续取消）。
- **CANCELLED（“后台同步已取消”）**：仅当 **ack `CANCELLED`（匹配 requestId）且 journal 终态为 `CANCELLED`**，或 journal 已 `CANCELLED`（helper 退出/ack 缺失）→ 标题 **“后台同步已取消”**；正文：`已确认取消：后台已清理推送进程树并只读对账远端，进行中的批次未写入远端；当前与后续批次已中止。（journal=CANCELLED；已推 k/N 批保留）\n\n已成功推送的批次无法撤回（不会 force 回滚）；本地提交会保留，下次游戏退出/启动或 autoPush 时会继续推送。\n请点击“返回存档列表”，稍后重新点击该存档即可进入。`；按钮仅 **“返回存档列表”**。若 ack `CANCELLED` 但 journal 仍为 `CANCEL_PENDING`/`ACTIVE` 或缺失（回执与落盘不一致）→ **不宣称已取消**：显示 **“后台同步已结束”**（待门禁复核），返回后重新点击由门禁按 journal 终态处理（仍 pending → “上次取消尚未完成”）。
- **COMPLETED（“后台同步已完成”/“后台同步已结束（未完成）”）**：ack `ALREADY_DONE` 且 journal `COMPLETED`（或 ack `CANCELLED` 但 journal `COMPLETED` —— 以实际为准）→ 标题 **“后台同步已完成”**，正文含 `journal=COMPLETED；已推 k/N 批、pending=0；远端已包含本次提交/无未完成批次`；journal `TIMED_OUT`/`INTERRUPTED`/`FAILED` → 标题 **“后台同步已结束（未完成）”**（返回后重新点击显示“分片推送未完成”）；helper 已终态/退出且无匹配 ack 时同样按 journal 终态给上述结果，否则标题 **“后台同步已结束”**（待门禁复核；journal 仍 `CANCEL_PENDING` 时提示“上次取消尚未完成”）；按钮仅 **“返回存档列表”**；均不自动 open。`finishCancelled`/`resolveFromJournal` 分别写日志 `后台同步冲突处理结果（… journal CANCELLED/COMPLETED/…）：[名] …`。
- **FAILED**：ack `CANCEL_FAILED`/`NOT_RUNNING`（且 journal 未终态）、写 control 失败、或**总等待 8 s（4 s+4 s 宽限）后仍无匹配 ack 且 journal 仍非终态** → 标题 **“取消后台推送未确认”**（写 control 失败时“取消后台推送请求发送失败”）；仍禁止进入；提示“未宣称已取消；journal 可能保持 CANCEL_PENDING；返回后重新点击该存档将显示‘上次取消尚未完成’，可继续取消（等待上限按 `cancelSeconds`，覆盖清理/对账）”；按钮 **“重试取消”**（新 requestId + 新期限；若 helper 已终态/死或 journal 终态 → 按终态显示）/ **“返回存档列表”**。日志：`取消后台推送未确认（等待 8 秒超时，含清理/对账宽限）：[名] journal=…；…`（WARN）、`取消后台推送：主等待 4 秒内未收到回执，但 helper 仍存活且 journal=… → 继续等待宽限至多 4 秒：[名]`（INFO）、`收到取消后台推送回执：requestId=…，status=…，journal=…`（INFO）、`后台同步冲突处理结果/未确认（原因）：[名] …`、`已请求取消后台推送：requestId=…`、`写入后台取消请求失败（control.json）`。`onConflictWait/Leave` 日志见 §7.9/§11。**所有结果均不自动 openWorld**；返回列表后重新点击才重新走门禁（helper 终态后②放行→③或原门禁）。
- 取消边界文案：已推批次不可 force 撤回、只停当前/后续、本地提交保留、下次续推；**“已取消”仅在后台清理进程树并只读对账确认进行中批次未写入远端后显示**（详见 §9.4）。

### 8.6 分片推送界面（`PendingPushScreen`，T14）

- **未完成**（门禁顺序③）：标题 **“分片推送未完成”**；正文：`存档 [X] 的分片推送上次未完成（状态：<中文阶段>；已推 k/N 批，剩余 m 批约 X，预计继续推送约 T）。为避免读写冲突，暂不能进入该存档。` + 「继续推送并返回」（后台 `--resume` 立即续推，不等待完成，立即回列表；期间再点走冲突界面）/「取消推送」（不续推，journal→CANCELLED；已推批次不可撤回；本地提交保留；之后正常同步可能补推）/ Esc（仅返回不改 journal）。按钮 **“继续推送并返回”**、**“取消推送”**。
- **上次取消尚未完成**（门禁顺序①，journal=CANCEL_PENDING）：标题 **“上次取消尚未完成”**；正文含 `状态：CANCEL_PENDING；已推 k/N 批，剩余 m 批约 X；继续取消最长等待 T` + 继续取消说明（helper 仍存活→再发取消并等 ≤cancelSeconds；helper 已退出→确认取消完成 journal→CANCELLED；无论确认/再次超时都回列表；再次超时保持 CANCEL_PENDING，下次仍本界面）+ 边界。按钮 **“继续取消并返回”**。
- **正在确认取消后台推送…**（点继续取消后）：正文含 requestId、最长等待秒数、“无论确认与否都会返回存档列表，不会打开世界”；底部动态 `等待取消回执：剩余 X.X 秒（最长 N 秒）`；按钮 **“返回存档列表”**（离开时请求保留，helper 仍处理；下次点击重新检查）。确认完成/helper 退出/journal 离开 CANCEL_PENDING → 写日志/聊天 → **自动返回列表**；超时/CANCEL_FAILED/NOT_RUNNING → 保持 CANCEL_PENDING → 自动返回列表。
- **失败**：`无法启动后台续推` / `无法取消未完成的分片推送` / `无法继续取消` / `无法发送取消请求` / `无法确认取消完成`；按钮 **“重试”** + **“返回存档列表”**；仍不打开世界。
- 日志见 §7.10/§11；所有路径不 startSync、不 openWorld、不自动进入世界。

### 8.7 归档重开确认窗（`ArchiveConfirmScreen`，T16）

由 `/savesync archive <存档>`（别名 `archive-reopen`）校验通过后经 `ArchiveClientBridge.openConfirm` 打开（仅客户端主线程；世界继续运行 `isPauseScreen=false`）；**打开前不入队、不写文件、不启 worker**。标题 **`归档重开确认（ARCHIVE）`**：
- 正文：`目标存档：[X]`；`当前本地归档序号：<local>　→　本次分配 seq=<next>（新单提交内的 savesync-archive-seq.txt 写入 <next+1>）`；`预计 tag：<next>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`（`tagUser`=存档仓 git user.name 规范化、缺省 SaveSync；`<C_sha>` 由 worker 构造单提交 C 后确定；时间为发起时本机本地时间；实际 tag 以 worker 为准）；**两阶段流程**：`① 归档：构造无父单提交 C（当前存档快照 + workflow + seq），分片上传到临时 ref，触发 GitHub Actions 生成 Release（多个 ≤2 GiB 附件 + SHA256SUMS）。只有 Release 成功产出后才进入下一步；本阶段失败/超时不会改动远端 <branch>，也不会重置本地。` `② 重开：确认 Release 就绪后，用单提交 C 强制推送覆盖 origin/<branch>（FORCE_PUSHING，不可取消），随后把本地 main 重置到 C 并校验工作区一致；旧历史不再保留在 <branch>（归档 Release 即备份）。`；**重要**：`确认后【不可取消】；归档/覆盖期间该存档被门禁锁定，不能进入，也不会启动后台推送 helper。` / `worker 是独立进程：游戏退出/被杀后会继续；若 worker 中断/超时，重启游戏或再次操作会自动续跑（state 幂等恢复）。` / `要求：本地工作区必须 clean…本地不能落后/分叉于远端；目标不能是当前打开的世界。` / `其他设备下次进入该存档时会看到“远程已归档重开”，可选择取消或强行覆盖本地（旧存档自动备份到 saves 外）。` / `点「取消」或 Esc 不会做任何修改。`
- 按钮 **`取消`** 与 **`继续（N 秒）`**（N=5→1；到期显示 **`继续`** 并启用）。**5000 ms 从窗口创建起算**（`ArchiveConfirmTiming.deadlineNanos(startNanos)`；不因重绘/鼠标/失焦重置）；`tick()` 每秒按剩余秒更新文案与 `active`。底部倒计时：`请先阅读以上说明：「继续」按钮还需等待 N 秒才可点击（防止误触）。` → 到期 `已可点击「继续」；确认后将立即开始，且没有取消入口。`；footer `SaveSync 归档重开 · 目标存档[X] · 确认前未做任何修改`。
- **Esc / 取消 / 关闭**：仅关闭返回游戏（`setScreen(null)`），不做任何修改。
- **确认**（按钮启用后点「继续」）：`runtime.startArchive(save)` → `ArchiveStore.enqueueArchive(gameDir, saveDir, saveName, settings.branch())` → `ensureArchiveWorker`。
  - 成功：聊天 INFO `[X] 归档重开已开始（ARCHIVE，seq=<seq>）：<归档任务已入队；后台 worker 已启动（PID …）| 已有后台 worker 在运行（PID …）>；后台将先发布 Release，成功后才强推单提交；期间该存档不可进入、确认后不可取消；游戏退出后可续跑；日志：<gameDir>/logs/savesync-archive.log`；关闭窗口。
  - 入队失败（`ArchiveException` 中文）：进入 ERROR 阶段，红字标题 **`归档重开未能开始`** + 原因；按钮 **`重试`**（满足 5s 后重新确认，不重复入队）/**`关闭`**；同时聊天 ERROR `[X] 归档重开未开始：<原因>`。无 op 写入，未修改存档。
  - 已入队但 worker 启动失败：ERROR 标题 **`归档任务已入队，但后台 worker 未启动`** + 原因；说明 QUEUED 已写入、目标已进入归档保护（Block）；按钮 **`重试启动 worker`**（仅 `ensureArchiveWorker`，**不重复 enqueue**；成功→聊天 INFO+关闭）/**`关闭`**（op 保留，目标仍 Block；可重启游戏自动续跑）；同时聊天 ERROR。
  - 确认后无取消入口（错误界面的「重试/关闭」不是取消归档）。
- 纯逻辑：`ArchiveConfirmTiming`；单测 `ArchiveConfirmTimingTest` 6 项。确认窗无重试后重置 5s 的绕过（入队失败重试须已过原 deadline）。

### 8.8 归档进行中拦截界面（`ArchiveBlockScreen`，T16，门禁最高优先）

目标存档存在非终态 archive op（ARCHIVE 或 ADOPT）时在 `OpenGateCoordinator.tryIntercept` 最前显示（任何开关都挡）；**不 startSync、不 openWorld、无取消/重试**。标题 **`该存档正在归档重开，不能进入`**；正文：`存档 [X] 正在归档重开（<模式中文>，阶段：<phase中文>）。不能进入，也不可打断。` + 现有 seq/tag/进度 message（若有）+ `归档模式：先上传分片并发布 Release；只有 Release 成功产出后才会强推单提交（失败不改 main、不重置本地）。` / `覆盖本地（ADOPT）：下载远端单提交覆盖本地；旧存档会先备份到 saves 外（savesync-archive-backups），期间同样锁定。` / `该过程不可取消；请等待其完成（COMPLETED）或失败（FAILED）——之后重新点击该存档即可继续。` / `不要强杀 worker/删除 config/savesync/archive 下的状态文件；若 worker 被中断或超时，重启游戏/再次操作会自动续跑未完成步骤。` / `归档日志：<gameDir>/logs/savesync-archive.log`；**唯一按钮 `返回存档列表`**；Esc/关闭=同返回（`onArchiveLeave`：`cancelled=true`→`returnToWorldList`，INFO 日志 `归档重开门禁：离开界面并返回世界列表（未打开世界）…`）；footer `SaveSync 归档重开保护 · 存档[X] · 世界尚未打开`。
- 入口处 `ArchiveGatePolicy.shouldBlock(op)`：`op != null && (op.active() || isActivePhase(op.phase()))`；phase 集见 §7.11；终态 COMPLETED/FAILED/CANCELLED → 不挡。`archive.enabled=false` 时仍挡。op 读取异常按无 op（不因此卡死；日志/后续原门禁）。

### 8.9 归档序号不一致界面（`ArchiveMismatchScreen`）与预检等待界面（`ArchiveCheckingScreen`）

- **`ArchiveCheckingScreen`**（门禁④ 预检等待；仅 `archive.enabled && autoPullEnabled()`）：标题 `正在检查归档序号…`；正文 `正在向远端只读查询该存档的归档序号（不下载存档内容、不修改本地、不启动同步）。若远端归档序号更高，会提示“远程已归档重开”，由你选择取消或强行覆盖本地；若序号一致/无归档序号（legacy），继续原有更新检查；若查询失败/超时，将交回原有同步门禁处理（不会直接打开世界）。`；按钮 **`取消（返回存档列表）`**；Esc/关闭=取消（`onArchiveCheckingCancel`：`cancelled=true`、`generation++`、迟到结果丢弃、返回列表；不打开世界）。无倒计时（只读查询由 core 的 ls-remote/HTTP 超时约束；可随时取消）。预检完成结果（主线程 `onArchivePrecheckResult`）：MISMATCH→Mismatch 屏；否则/失败→`SyncGateScreen`（原 20s 门禁；失败日志 WARN `归档序号预检失败（交回原同步门禁/连接错误处理，不误开）：[名] …`）。成功日志 INFO `归档序号预检通过（…）：[名] remoteSeq=…（seqPresent=…） localSeq=… → 继续原同步门禁`；MISMATCH 日志 WARN `归档序号不一致（远端已归档重开）：[名] remoteSeq=… localSeq=… remoteMain=… branch=… → 显示 ArchiveMismatchScreen（不 startSync、不 openWorld）`。
- **`ArchiveMismatchScreen`**：标题 **`远程已归档重开（归档序号不一致）`**；正文：
  `存档 [X] 的远端已归档重开：`
  `  远端归档序号：<r>　　本地归档序号：<l>`
  `  远端 <branch> 单提交：<短sha>（40 位 SHA：<full>）`
  `这说明其它设备（或你先前的一次归档重开）已把远端历史重写为归档单提交；本地仍是旧历史/旧序号。若继续使用本地旧历史：会与远端分叉/冲突；本地未同步的提交与未提交改动不会被保留到新历史，可能被远端归档覆盖。`
  `·「取消（返回存档列表）」：不做任何修改，返回世界列表；下次点击该存档仍会提示。`
  `·「强行覆盖本地并继续」：在后台下载远端归档单提交并覆盖本地（ADOPT）。旧本地存档会自动整目录备份到 saves 外（<gameDir>/savesync-archive-backups/，不会丢数据）；期间该存档被锁定不能进入；完成后重新点击该存档即可进入（归档序号对齐后走正常门禁）。`
  `· ADOPT 确认后不可取消；worker 独立运行，游戏退出后可继续；中断/超时会自动续跑，失败会尽量回滚旧存档。`
  按钮 **`取消（返回存档列表）`**、**`强行覆盖本地并继续`**；无 5 秒倒计时；Esc/关闭=取消（返回列表、未入队）。强行覆盖：`runtime.startAdopt(session.save, remoteSeq, remoteMainSha)`（`ArchiveStore.enqueueAdopt(..., settings.branch())` + `ensureArchiveWorker`）→ 成功聊天 INFO `[X] 已开始覆盖本地（ADOPT，remoteSeq=<r>）：<…>；旧存档将自动备份到 saves 外；期间该存档不可进入，完成后重新点击即可进入。` + `onArchiveLeave` 返回列表；入队/启动失败→界面红字 `⚠ <reason>` + 聊天 ERROR（不返回列表、不静默；可重试）；若已入队仅 worker 启动失败→主按钮变 **`重试启动 worker`**（仅 `ensureArchiveWorker`，不重复 enqueue；成功→聊天 INFO+返回列表）。
- `OpenGateCoordinator.onArchiveLeave(session, reason)`：`cancelled=true` + INFO 日志 `归档重开门禁：离开界面并返回世界列表（未打开世界）：[名] <reason>` → 原界面+`onFail` 刷新列表；不设 worldActive。`onArchiveWait` 无（Block 没有等待/取消选项，仅返回）。

---

## 9. 验证记录（2026-12-29 首轮 + 2026-12-30 T10/T13/T14/T16）

### 9.1 构建/打包（2026-12-29 首轮；12-30 T10–T14 见 §9.3）

- `compileJava`（JDK 21，`-I tools/init-mirrors.gradle`）：**GREEN**。改动前 `build/classes/java/main` 清空后 `compileJava FROM-CACHE`（同一源码输入此前编译成功）；本次修复后再次实编 `compileJava` **GREEN**（`BUILD SUCCESSFUL`，`1 executed`，见 `test-logs/compile-modh-*.log`）。
- `jar` 内容核对：`savesync.mixins.json`、`assets/savesync/lang/{zh_cn,en_us}.json`、`dev/savesync/mixin/WorldOpenFlowsMixin.class`、`dev/savesync/client/*.class`、`dev/savesync/SaveSyncMod.class` 均在包内；**打包后的 `META-INF/neoforge.mods.toml` 含 `[[mixins]] config="savesync.mixins.json"`**（已解包核对）。
- lang（**2026-12-29 首轮**）：`zh_cn`/`en_us` 各 59 键，键集合完全一致；JSON 可解析。**12-30 T10–T14 后为各 98 键（新增 4 配置键 + 分组翻译等；见 §8.4/§9.3）；T16 后为各 105 键（+7 archive 分组/工具键；见 §9.5）**。
- `grep` 审计：mod/client/mixin 无 `System.out`/`printStackTrace`/硬编码 token；`Resolved.toString()` 掩码。
- **mod 侧纯逻辑单测（2026-12-29 首轮）**（`src/test/java/dev/savesync/mod/**`，JUnit 5，独立于 Minecraft/worker）：`gradlew test --tests "dev.savesync.mod.*"` → **28/28 PASS**（`OpenPolicyTest` 5、`SyncSettingsTest` 6、`ScanRootsTest` 5、`TokenProviderTest` 7、`SaveSelectorTest` 5），日志 `test-logs/mod-unit-test.log`。**12-30 T10–T14 后为 9 类 63/63 PASS（含新增 GateTiming/HelperLauncher/HelperConflict/PendingPush 与断言更新），见 §9.3**。首轮覆盖：离线继续白名单（仅 `DIVERGED_REFUSED` + 5 个 fetch 类错误码；其余错误码/outcome 全拒绝）、确认行按钮可用性、默认 allowlist/config 归一化/危险策略检测、扫描根（当前实例/PCL 同级与嵌套 versions/额外目录/去重/告警/只读不建目录）、token 优先级/解析/存档内拒绝/大小上限/脱敏、选择器（序号/名称/路径/重名/越界）。
- **运行时夹具（真实 git + 本地 bare remote，不依赖 MC/JUnit）**：`test-logs/mod-h-runtime-harness/RuntimeHarness.java`，日志 `test-logs/mod-h-runtime-harness.log` → **33/33 PASS**。用当前 core+mod 源码（javac 编译）直接驱动 `SaveSyncRuntime.scanNow/enterWorld/onWorldStopped`：
  - **A `autoPull=false`、未经门禁（不调 `enterWorld`）→ `onWorldStopped` → `managedByDir` 兜底 `autoPush`**：远端 main 前进、远端树含世界改动、本地 HEAD==远端、`savesync.log` 记“受管存档未经门禁跟踪…按 autoPush 配置处理”、聊天栏“世界已关闭，开始后台自动提交与推送…”/“推送：成功”；
  - **B 经门禁跟踪（`enterWorld(false)`）→ `onWorldStopped`**：复位会话（`worldSessionOpen/activeSave==null`）+ 自动推送，不走兜底分支；
  - **C 离线跳过（`enterWorld(true)`）**：`onWorldStopped` 后远端/本地 HEAD 均不变、改动保留在工作区未提交、聊天栏 WARN 离线跳过；
  - **D 非受管（无 `.git`）**：忽略（无聊天输出、远端不变、文件未动）；**E `autoPush=false`**：不推不提交、提示含 `enabled=true，autoPush=false`；**F `enabled=false`**：不推、门禁禁用、提示含 `enabled=false，autoPush=true`。
  - 复跑：`javac -encoding UTF-8 -cp <slf4j-api.jar> -d test-logs/mod-h-runtime-harness/classes <core/*.java + 9 个 mod 类 + RuntimeHarness.java>`，`java -cp "classes;<slf4j-api.jar>" RuntimeHarness E:/save-sync-mod-test/work/modh-runtime-harness`（详见 `test-logs/mod-h-runtime-harness.log` 头部 `HARNESS work=`）。该夹具**不是**真实客户端 `ServerStoppedEvent` 的替代，仅验证 mod 侧退出编排 + core 真实 git 行为。
- **shutdown hook 有界等待实测**（`test-logs/mod-h-runtime-harness/ShutdownBoundHarness.java`，日志 `test-logs/mod-h-shutdown-harness.log`）：提交 60 s 模拟慢任务后 `System.exit(0)` → `MAIN_EXIT_REQUEST_AT=1798544445954`、`WORKER_INTERRUPTED_AT=1798544466005`（20.05 s 后中断）、进程总耗时 **20.7 s**（而非 60 s）；`savesync.log` 依次记录 `客户端退出：等待后台同步任务最多 20000 ms …` → `退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）` → `SaveSync 已退出。`

### 9.2 实机 E2E 首轮（2026-12-29，锁屏结项；已过时——12-30 解锁后复测见 §9.3 与 `docs/E2E-REPORT.md` §12–§14）

> **历史记录**：本节是 12-29 19:40 首轮锁屏时的状态（当时 B/D 因锁屏 BLOCKED、C PARTIAL、最终 jar 复测待做），**已被 12-30 的解锁复测取代**：旧最终 jar `FE21ACD6` 解锁后 A/B/C/D 实测通过（A/B/C PASS、D 基本 PASS，仅 Config 翻译小瑕疵后修复）；新 jar 的 20s 门禁/helper/冲突/journal/fresh-config 以 §9.3 与 `docs/E2E-REPORT.md` 为准。

**首轮已确认（`test-logs/e2e/runs/e2e-sync-01/` + 实例 `logs/savesync.log`）**：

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

### 9.3 2026-12-30 第二轮验证（T10 门禁体验 / T13 冲突门禁 / T14 journal+resume+取消 / 翻译 / 轻量 helper）

> 实机 E2E 的最终结果以 `docs/E2E-REPORT.md`（e2e-h 维护）与 `test-logs/e2e/` 为准；本节只记录 mod-h 负责的编译/单测/夹具/内存实测与截至当时的状态，不把计划当实测。

**编译/打包（静态）**
- `compileJava` GREEN：`test-logs/t10-compile-4.log`（13:26 T10+T13）、`t14-compile-2.log`（13:42 fresh-config 修复）、`t14-compile-3.log`（13:50 最终；`compileJava` 由 builder/test-h 的并发构建在 13:49:55 编入 `isHelperStarted` 终态修正后为 UP-TO-DATE）。`compileTestJava` GREEN（`t14-compileTest.log` 13:46）。
- 候选 jar：`build/libs/savesync-0.1.0.jar` 13:42:58 / 383239 B / SHA-256 前缀 `5E9E1F12B609` 含 `PendingPush(Screen)/HelperConflict(Screen)/HelperLauncher/GateTiming/PushJournal/JournalTracker/HelperTimeouts/PushProgress` 等条目；**但早于 13:49:18 的 `isHelperStarted` 终态修正**。**builder-h 13:52:04 重建为 383292 B / SHA-256 前缀 `EC4F24BC74D8`（含 13:49:18 修正；13:52:05 `compile-new-135205`）**——最终交付 SHA 以 builder-h 通知与 `docs/E2E-REPORT.md`/`docs/TEST-REPORT.md` 为准。
- fresh-config 根因与修复：`sameCommit`/`behind` 原用 `defineInList(..., List.of(...))`，NeoForge `createDefaultConfig` 对缺失键传 null → `ImmutableList.indexOf(null)` NPE（旧 FE21ACD6 也中招，仅“无 `savesync-common.toml` 首次启动”触发）。已改为 null-safe `.define(...)`（13:42:09）；审计无其它 `defineInList`/不可变集合 validator。**真实客户端 fresh-install 复测由 e2e-h 用新 jar 执行**（见 E2E 报告）。

**mod 单测 63/63 PASS**（`gradlew test --tests "dev.savesync.mod.*"`，`test-logs/t14-mod-unit-tests.log` 13:51；`build/test-results/test/TEST-dev.savesync.mod.*.xml`）：`GateTimingTest` 6、`HelperConflictTest` 11、`HelperLauncherTest` 8、`OpenPolicyTest` 6、`PendingPushTest` 8、`SaveSelectorTest` 5、`ScanRootsTest` 5、`SyncSettingsTest` 7、`TokenProviderTest` 7。覆盖：T10 默认值（PCL=false/startup=20/helper=true/15/timeout=3600）、范围回退、`GateTiming` 倒计时/伪进度/阶段（负值夹到阶段1）/条宽、连接失败判定、`HelperLauncher` 全量 argv（含 `--state-dir`/`--journal-file`/`--timeout-seconds`/`--resume`/轻量 JVM 参数位置）、`isActiveBlocker` 新活跃写者规则（own PUSHING 挡、own WAITING 不挡、终态/死/PID复用不挡）、journal phase 分类/摘要/字节与时长/估算、`PushJournal.markCancelled` 真实文件（TIMED_OUT→CANCELLED、缺失/损坏→false 不抛）、CANCEL_PENDING 保持等。

**运行时夹具（纯 Java + 真实 git/本地 bare/真实 helper 子进程，不经 Gradle/Minecraft）**
- **T10 回归 `RuntimeHarness` 33/33 PASS**（`test-logs/mod-h-runtime-harness.log`）：`autoPull=false` 无 helper→进程内兜底推送、`enterWorld(false/true)`、离线跳过、非受管忽略、`autoPush=false`/`enabled=false` 提示与实际值。
- **T13 `T13HelperHarness` 47/47 PASS**（`test-logs/mod-h-t13-harness.log`，13:51 对最终源码复跑）：真实 helper 启动→`--state-dir` 下 `WAITING_FOR_GAME_EXIT` state（helperPid/gamePid/startInstant 匹配）→`isHelperStarted` true、自有 WAITING 不挡；`onWorldStopped` **跳过进程内 autoPush**（无“开始后台自动提交与推送”、聊天“已交给独立 helper”、日志“跳过进程内 autoPush”、远端/本地 HEAD 未变、改动仍未提交）；`requestHelperCancel` 写 control → 真实 helper watcher 回 ack `CANCELLED`、state 终态 `CANCELLED`、进程退出、`isHelperStarted` false；随后 `onWorldStopped` **走进程内 autoPush 兜底**并推送成功（远端含被延迟的改动）；外部活跃 helper（fake state）触发 `blockingHelperState` 非空、终态/已死/own WAITING/own final 不挡、PID 复用不挡；匹配/过期 requestId 的 ack 读取。
- **T14 `T14Harness` 39/39 PASS**（`test-logs/mod-h-t14-harness.log`，13:50）：真实多批（`pushBatchMaxFiles=2`，6 文件 → 多批）+ 慢 `pre-receive` hook（首推快/后续 sleep 12s）+ helper `--timeout-seconds 5`（resume 模式仿真短总超时）：journal `TIMED_OUT`，`planned=4 / pushed=2 / pending=2 / remainingBytes=92`（已推 2/4 批），helper 自行退出；无活跃 helper 时 `blockingHelperState==null`、`needsUnfinishedScreen=true`、`pushJournalLabel="分片推送未完成（已推 2/4 批）"`、`summary="已推 2/4 批，剩余 2 批约 92 B，预计继续推送约 31 秒"`、`resumeTimeoutSeconds==HelperTimeouts.resumePushSeconds(92)==31`；`startResumeHelper` → `resume timeoutSeconds=31`、journal ACTIVE/state PUSHING 快速出现、**resume helper（gamePid==当前 pid）被 `blockingHelperState`/`isActiveBlocker` 判活跃写者**、completes→journal `COMPLETED`（pushed==planned、pending 0/remaining 0）、remote==local、6 文件均在远端；清除 hook 后另一轮 always-slow：`TIMED_OUT` 无新批推成功（pushed 保留旧计数、planned 增加、pending≥2）；把 phase 改写为 `CANCEL_PENDING` → `needsCancelPendingScreen=true`、`needsUnfinishedScreen=false`、label=`上次取消尚未完成`；无活跃 helper `markPushJournalCancelled` → `CANCELLED`、label null、remote 未变、本地提交保留；journal 在 `<repo>/.git/savesync/push-journal.json` 且无 token/Authorization。
- **shutdown hook 有界**（§9.1，`mod-h-shutdown-harness.log`）：60 s 模拟慢任务→退出请求后 20.05 s 中断、JVM 20.7 s 退出；savesync.log 记录等待 20000 ms→超时中断→已退出。（T10 后 helper 存活时退出世界不再提交进程内 autoPush，该 hook 通常无待处理任务；helper 不可用/已死时照旧。）
- **T14 发现并修复的真实 mod bug**：`isHelperStarted` 原只看 `Process.isAlive()`；helper 写终态后还有通知+6 s dwell→期间用户进入世界再退出会误判“helper 仍在待推送”而跳过进程内 autoPush（`p` 仍活着，state 已 final）。已改为：state 已终态即返回 false（不看进程存活）；夹具 T14 2.11 / 2.2 / 1.11 等由此在夹具修正（等 helper 真正退出再启动下一个）后通过。同时发现 helper 终态退出时会重写自己的最终 journal——正常门禁/去重下不会与下一 helper 重叠（夹具需等 helper 真正退出）；已在 core-h 的 helper 行为中确认，极端并发另有边界说明（§10）。
- helper 夹具/脚本：`test-logs/mod-h-runtime-harness/{RuntimeHarness,T13HelperHarness,T14Harness,Measure-Helper.ps1,ShutdownBoundHarness}.java`；日志 `test-logs/mod-h-*.log`。运行方式见各自头部注释（`javac -cp build/classes/java/main:<slf4j>` → `java -cp "<harness classes>;build/classes/java/main;<slf4j>" T14Harness E:/save-sync-mod-test/work/modh-runtime-harness`）。

**helper 轻量内存实测**（`test-logs/mod-h-helper-memory-slim.log` / `-default.log`；脚本 `Measure-Helper.ps1`：dummy 长睡眠父进程 → helper `WAITING`（`tray=true`）采样 → 修改存档 → 杀父进程 → helper 独立 `autoPush` → 采样至退出；`traySupported=true`、exit 0、远端前进、日志 `STAGE=WAIT/GAME_EXITED/SYNC_*`）：
| 模式 | WAITING 峰值 WorkingSet / Private | 同步+退出阶段峰值 WorkingSet / Private |
|---|---|---|
| **轻量 JVM 参数**（`-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`） | **87.6 MB / 84.5 MB** | **93.5 MB / 87.6 MB** |
| 默认 JVM 参数对照 | 98.1 MB / **650.3 MB** | 112.4 MB / **656.3 MB** |
→ 轻量参数将 helper 私有提交内存约 **656 MB → 88 MB（−87%）**、工作集峰值 ~94 MB；功能（tray 通知、JSON/journal、autoPush）正常。用户先前观察到的“近 1 GB”主要是默认 JVM 的大堆预留/提交（Private），并非 helper 业务占用。
- **最终候选 jar 复测**（`test-logs/mod-h-helper-memory-jar.log`，`-Classpath build\libs\savesync-0.1.0.jar`，EC4F24BC 13:52:04）：WAITING 峰值 WS **91.5 MB** / Private **86.5 MB**；同步+退出阶段峰值 WS **97.4 MB** / Private **89.5 MB**；`traySupported=true`、exit 0、远端前进（push 成功）。与 classes 测量一致（~90 MB 级，Private ~87–90 MB）。

**2026-12-30 实机 E2E 状态（截至本文件更新；最终以 `docs/E2E-REPORT.md` 为准）**
- 旧最终 jar `FE21ACD6` 解锁后基线 A/B/C/D 全 PASS（真实 autoPush/退出后推送、非受管不触碰；仅 Config 标题显示原 key 的 cosmetic 问题 → 13:2x 用 `.translation(...)` 修复）；并发现“无 `savesync-common.toml` 首次启动 NPE”（旧 jar 也复现）→ 13:42:09 修复。
- **fresh-install 修复已在真实客户端复测**（`test-logs/e2e/runs/e2e-new-03-freshconfig/`）：缺失 config 启动到标题不崩，NeoForge 生成默认配置（`generated-default.toml`）含 `includePclVersionSaves=false`、`sameCommit/behind="confirm"`、`startupTimeoutSeconds=20`、`[helper] enabled=true/pollSeconds=15/timeoutSeconds=3600`、`managedRemotes` 保留。
- **T10 门禁真实客户端已验证（截图+日志）**：`e2e-new-gate-cancel/`（`gate-01-progress.png`、`gate-02-progress-after-retry.png`、`gate-03-before-cancel-click.png`、`gate-04-cancel-confirm-dialog.png`、`gate-05-resumed-after-continue-wait.png`、`gate-06-after-confirm-cancel.png`；`savesync-after-cancel.log`：`打开前同步已取消（用户中止/返回）：[SyncE2E] 已请求中止后台操作，cancelRunning=true；不会进入世界`）；`e2e-new-gate-timeout/`（`gate-01-progress-early.png` … `gate-04-timeout-warning.png`、`gate-05-after-return-to-list.png`；`savesync-after-timeout.log`：`WARN 打开前更新检查超时（20 秒）：已请求中止后台操作，cancelRunning=true；不会打开世界 [SyncE2E]` + `WARN [SyncE2E] 无法连接 GitHub：20 秒内未完成更新检查，已中止本次同步；未打开世界。`）；20 s 倒计时/阶段/进度条/取消确认窗/超时警告的视觉与交互细节见 e2e 报告。
- **T13 冲突 / T14 journal 实机**：`e2e-new-c01`、`e2e-new-c02` 等已启动（`test-logs/e2e/runs/`）；最终结论待 e2e-h 的 `docs/E2E-REPORT.md` 更新。helper 托盘视觉（cua 只能截窗口，托盘气泡不可视）以 `savesync-helper.log` 的 `traySupported=true`/`[NOTIFY] … trayShown=true` 为日志证据、必要时如实标“视觉未验证”。

### 9.4 发布阻断：取消后台推送后远端仍更新（E2E 13:59 发现）与修复状态（18:10 更新）

**现象（`test-logs/e2e/runs/e2e-new-c02/cancel-evidence/`、`docs/E2E-REPORT.md` §14.8）**：慢 `pre-receive`（180 s）阻塞 push（commit `2097c330`）；13:59:50 冲突界面取消；helper `cancelRunning confirmed`（<0.9 s）→ `autoPush 失败 code=CANCELLED, batchesPushed=0, pendingRemaining=1` → `state CANCELLED/final`、`journal CANCELLED/pushedBatches=0/pending=1`、ack `CANCELLED`、13:59:56 helper 退出；但 14:00:51 hook `END pass` 后 bare `main` 由 `e6259d97→2097c330`、本地 `origin/main` 也于 14:00:51 `update by push` → **被取消的 push 实际完成**。接口/回执/UI“已取消、0 批已推、1 批待推、已中止当前与后续批次”**与事实不符**。

**根因（lead/core-h 确认）**：旧 `GitClient.destroy(process)` 仅 `process.destroyForcibly()` 顶层 git；Windows 下 `git push` 派生的子进程（git-push/git-receive-pack/`sh`/hook/`sleep`）继续运行，取消返回后 hook 结束仍更新 refs。`cancelRunning`/超时对 push 的“确认”只证明顶层进程被杀，不证明进程树退出。

**core-h 修复（18:05 落盘；G-03/G-04/G-05 已通过 test-h 回归）**：
- `GitClient.destroy`：3 轮 `ProcessHandle.descendants()` 枚举→逆序先杀后代→杀顶层→有界等待整棵树退出（最多约 5 s；期间补杀存活后代）；`fetch`/`push`/`ls-remote` 等所有 git 子进程共用。
- 只读对账（忽略 `cancelToken`/中断、不改工作区/HEAD）：`cleanupTryRevParse`、`cleanupLsRemoteHead(branch)`（`git ls-remote origin refs/heads/<branch>`）、`cleanupCountPendingCommits`、`cleanupCountCommitsAfter(remoteSha)`（`rev-list --count <sha>..HEAD`）、`cleanupUpdateRemoteTracking(branch, sha)`（校正 `refs/remotes/origin/<branch>`）。
- `PushBatcher.reconcileCancelled`：`catch GitError` 且 `code==CANCELLED` 时先对账（`hasPushWork` 才做）：**远端已包含本地 HEAD（未推=0）→ 返回 `success=true, errorCode=NONE, pendingRemaining=0, remoteHead=远端真实 SHA`**，`onBatchPushed(0, remoteSha)` 标 PUSHED、更新跟踪引用、warning/日志“取消/超时对账：已推送成功”；**部分已推（0<未推）→ 返回 `success=false, errorCode=CANCELLED`，修正 `batchesPushed/pendingRemaining/remoteHead`**（`onBatchPushed(0, remoteSha)` 标已推批、`cleanupUpdateRemoteTracking`）；远端未前进→ CANCELLED 真实未推数；`ls-remote` 失败则回退 `origin/<branch>` 并在 warnings 注明“远端可能仍会完成在途推送，next fetch/status 校正”；无法对账→ 返回 null（调用方保守 CANCELLED）。
- helper 侧（`PushHelperMain` 13:48 未再改，现有分支已覆盖）：`r.success` → `journal COMPLETED`、state `DONE/NO_CHANGES`、`ack ALREADY_DONE`（若收到取消）、exit 0；`cancelRequested && (cancelConfirmed || code==CANCELLED)` → journal `CANCELLED`（`JournalTracker.finishPhase` 保留 pushed/pending 真实计数）、state `CANCELLED`、ack `CANCELLED`、exit 0；`JournalTracker.onBatchPushed` 按 sha 匹配 COMMITTED 批→PUSHED（或追加），因此对账后 `pushedBatches/pendingBatches/remainingBytes` 与事实一致。**即：取消期间/之后发现已推成功 → 结果为 COMPLETED/ALREADY_DONE（非 CANCELLED）**。
- **G-03/G-04/G-05 回归（test-h；`run-g4-180519.log` 18:05、`run-g5-180549.log` 18:06）**：**G-03** 慢 pre-receive（sleep 6）期间取消 → 杀进程树+对账：等过 hook sleep 后 remote main 与 origin/main 均未被迟到更新、update hook 无记录、无残留 receive-pack/hook/sleep 进程、本地提交保留、移除 hook 后重试成功 **PASSED**；**G-04** 远端 main 已更新后取消（post-receive sleep 3 窗口）→ 对账为已推送：remote main==本地 HEAD、origin/main 更新、不返回 CANCELLED+待推、重试 autoPush 为 noChanges 且不重复 push **PASSED**（18:02 时 `run-g3-140842` 曾失败：`取消对账：远端 main=b040eedb，本地 HEAD=6ceba69e，未推 1 个提交` → 对账拿到旧远端/回退；**真实根因（core-h 18:12 确认）**：`cleanupLsRemoteHead` 走 `run(network=true)` → `buildEnvironment` → `httpsHosts()` → `remoteUrls()` 被 cancelToken 拒绝（取消后 token 已置位）→ ls-remote **永远返回 null** → 回退旧 `origin/<branch>` 跟踪引用 → 误判“未推 1”；修复：`remoteGetUrls` 改为 ignoreCancel 的只读查询（`GitClient` 18:02:16）；之后 G-04 通过。core-h 自测：G-03/G-04 同型 2 例 + 原 4 例 = **6/6**、helper harness **8/8**（`run-20261230-180710`）、test-h G 组 **4/4**（`run-g5-180549`））；**G-05** 同批 G 组 G-01/G-02 仍 PASS。**结论：取消真 bug 的 core 修复已通过 test-h G 组回归（G-01..G-05）；实机由 e2e 用新 jar 复测。**
- **对账“不确定”→ 已按建议落盘（core-h 18:05）**：`PushResult` 新增 `public final boolean outcomeUnknown`；`reconcileCancelled` 在“`ls-remote` 失败且仅本地跟踪引用显示未推/无法计数”时返回 `CANCELLED + outcomeUnknown=true`（warnings 注明“远端是否已收到本次提交未确认，不宣称已取消”）、`ls-remote` 与跟踪引用均不可用返回 null（同理由）；`PushHelperMain`：`cancelRequested && r.outcomeUnknown` → `tracker.markCancelPending()` + `finishPhase(CANCEL_PENDING, "取消未确认：远端状态无法对账（ls-remote/跟踪引用不可用）；未完成批次已保留，下次可继续取消")`、state 终态 `FAILED`（"取消未确认：远端状态无法对账；未完成批次已保留（journal=CANCEL_PENDING）"）、`ack=CANCEL_FAILED`（"取消未确认：远端状态无法对账，下次可继续取消"）、通知“取消未确认”、exit 1；超时分支 state message 附“远端状态未确认（对账失败）”。**因此 `ack=CANCELLED + journal=CANCELLED` 仅在确认远端未包含进行中批次时出现；取消/超时若实际已推送 → `success=true` → journal COMPLETED/state DONE/ack ALREADY_DONE；取消未确认 → ack CANCEL_FAILED + journal CANCEL_PENDING → mod 显示“取消后台推送未确认”/下次“上次取消尚未完成→继续取消”。** 与 mod UI（14:07–14:08）完全一致，无需再改文案。

**mod 侧配合（14:07–14:08 落盘；18:02 复验 `compileJava` GREEN + 单测 63/63 PASS，`t14-resume-compile.log`/`t14-resume-mod-tests.log`）**：
- `HelperConflict.ACK_GRACE_MS=4000`（主 4 s + 宽限 4 s；总 ≤8 s）；`HelperConflictTest` 增加常量断言。
- `HelperConflictScreen`：REQUESTING 期间每 150 ms 非阻塞读 **ack/state/journal**；主 4 s 到期若 helper 仍存活且 journal 仍 `CANCEL_PENDING`/`ACTIVE` → 继续宽限至多 4 s（底部显示 `后台正在清理/对账，继续等待取消回执：剩余 X.X 秒（宽限至 8 秒）`），期间收到 ack 或 journal 终态立即按实际结果显示；到期仍非终态才 FAILED“取消后台推送未确认”（提示 journal 可能 CANCEL_PENDING，返回后“继续取消”按 `cancelSeconds` 等待）。`onAck` 以 journal 为准：ack `CANCELLED`+journal `CANCELLED`→“后台同步已取消”（文案明确“已清理进程树并只读对账远端，进行中批次未写入远端；已推 k/N 批保留”）；journal `COMPLETED`→“后台同步已完成”（即使 ack CANCELLED）；ack `CANCELLED` 而 journal 仍 pending/active/缺失→“后台同步已结束（待门禁复核）”，不宣称已取消；ack `ALREADY_DONE`→按 journal 终态（通常 COMPLETED→“已完成”）；`CANCEL_FAILED`/`NOT_RUNNING` 但 journal 已终态→以 journal 为准；helper 已终态/退出且无 ack→journal 终态优先，否则“已结束（待门禁复核）”；`TIMED_OUT/INTERRUPTED/FAILED`→“后台同步已结束（未完成）”，返回后重新点击显示“分片推送未完成”。
- `PendingPushScreen`：“继续取消并返回”先读 journal 终态（`COMPLETED`→“后台同步已完成（远端已包含本次提交）”；`CANCELLED`→“后台同步已取消（已确认进行中批次未写入远端）”；其它→“已结束但未完成”）；等待 `cancelSeconds(remainingBytes)`（20–180 s，覆盖清理/对账）；deadline 到达先最后复读 ack/journal；收到 `ALREADY_DONE` 而 journal 仍 `CANCEL_PENDING` 时**不 markCancelled 误标**（聊天提示由门禁按 journal 复核）；收到 `CANCELLED` 且 helper 已退出、journal 仍 pending → 补标 CANCELLED。
- 文案：`PendingPushScreen`/`HelperConflictScreen` 不再使用“已中止当前与后续批次”作为唯一断语；明确“已取消”= 清理进程树 + 只读对账确认；`CANCEL_PENDING`/`CANCEL_FAILED`/超时=未确认（保持 CANCEL_PENDING，下次继续取消）。

**18:08 验证（最终树）**：mod 侧 14:07–14:08 改动后 `compileJava`+`compileTestJava` GREEN（18:02、18:07；`t14-resume-compile.log`/`t14-resume-compile2.log`），`test --tests "dev.savesync.mod.*"` **63/63 PASS**（`t14-resume-mod-tests.log` 18:02、18:07；9 类 0 失败）；core-h 18:05 落 `outcomeUnknown` 后 `compileJava` UP-TO-DATE（已由并发构建编入当前树），mod 单测再跑 63/63 PASS。`EC4F24BC`（13:52:04）**不含** 14:07+ 取消 UI/宽限改动、且早于 core-h 清树/对账修复 → **不作最终交付**；新 jar 由 builder-h 用当前树重建（含 core-h 18:05 + mod 14:08），e2e 按 `docs/E2E-REPORT.md` §14.10 重测（慢 pre-receive 90–180 s→取消→等 hook 时长→bare main 不得出现该提交；COMPLETED/ALREADY_DONE 路径；CANCEL_PENDING→继续取消；对账不确定→ack CANCEL_FAILED+journal CANCEL_PENDING；TIMED_OUT/journal 场景）。**当前状态（18:10）：mod src 已冻结（14:08 后未再改）；等 builder 新 jar → e2e 实机复测 → docs-h/test-h 最终报告。**

---

### 9.5 2026-12-30 T16 归档重开（mod 侧）验证

> 真实 worker+mock GitHub API / ADOPT 的独立验收见 `docs/TEST-REPORT.md`（test-h）、实机 E2E 见 `docs/E2E-REPORT.md`（e2e-h）；本节只记 mod 侧编译/单测/夹具（**不启动真实 worker、不触网、不碰 Structure-1/D/E**）。

- **编译**：`gradlew compileJava` **GREEN**（`test-logs/t16-compile-1.log` 20:49:15 首次；**TLS 改动后 `test-logs/t16-compile-tls.log` 21:05:11 GREEN**）。`compileTestJava` 在 20:49–20:54 因 test-h 验收文件（`NewDefaultsAndGateAcceptanceTest` 32 参、`ArchiveReopenAcceptanceTest` `Map.of`>10 对、`ArchiveAdoptAcceptanceTest` 与 support 签名）暂红——**非 mod 源码问题**；test-h 20:55:46 `archive-compiletest-205546.log` 修复 GREEN，进入 Archive 验收运行（我未并发跑 gradle test）。21:04–21:05 TLS 改动曾撞上 test-h 21:04:51 运行（首次漏 `Locale` import，21:05:08 修复，`t16-compile-tls.log` GREEN）；已通知 test-h 重跑，mod `src/main` **再次冻结于 21:05:08**。
- **mod 单测 88/88 PASS**（独立 JUnit Platform Launcher；`test-logs/t16-mod-unit-tests-standalone.log` 21:05；standalone 原因=test-h 当时正占 gradle test；待其结束后以 `gradlew test --tests "dev.savesync.mod.*"` 官方结果为准）：13 个测试类——旧 9 类 63 项全部保持 PASS（`SyncSettingsTest` 7→8：+archive 默认/范围/开关；其余构造补齐 32 参）+ 新 4 类 **25** 项：`ArchiveConfirmTimingTest`(6：5000ms 常量/边界/向上取整/按钮与倒计时文案/不重置)、`ArchiveGatePolicyTest`(6：active phase 全矩阵/终态不挡/自启开关/`shouldPrecheck`/`isMismatch`/legacy/`precheck` 矩阵/phase&mode 文案/tag 预览)、`ArchiveCommandPolicyTest`(6：全部拒绝原因与优先级/通过/中文消息)、`ArchiveLauncherTest`(**7**：完整 argv 契约/轻量 JVM 参数位置/token 不泄露/无 token-file 省略/测试 env 钩子/超时夹取/日志与常量 + **Windows-only TLS 参数断言（`isWindows()` 守卫：Windows 必须含且位于 `-cp` 前；Linux/macOS 必须不含；`cpIdx == 1 + jvmArgs().size()`，CI 不受影响）**)。**TLS 实测**：`test-logs/mod-h-tls-probe.log`（同 JDK21：无参数 `PKIX path building failed`；`-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` → `TLS_PROBE_OK status=200`）；worker `--help` 用 `jvmArgs()` 启动正常。**有代表性断言**：`shouldBlock(active)=true` 且 `shouldPrecheck(false,true)=false`（`enabled=false` 仍 Block、但不预检）；`ALREADY_ARCHIVING`、`TARGET_IS_CURRENT_WORLD`、`DISABLED` 等；`buildCommand` 必含 `--game-dir/--parent-pid/--timeout-seconds 1800/--token-env/--token-file(abs)/--tray true/--workflow savesync-archive.yml/--branch archive-e2e/--dispatch-ref main/--allowed-remote*（全量）`、`-Xmx96m` 等位于 `-cp` 前；正常无 `--api-base/--owner/--repo/--part-mib/--poll-seconds`。
- **T16 集成夹具 `T16ArchiveHarness` 49/49 PASS**（`test-logs/mod-h-t16-harness.log`；`test-logs/mod-h-runtime-harness/T16ArchiveHarness.java`；真实临时 git/本地 bare + 真实 `ArchiveStore` 文件 + 真实 `SaveSyncRuntime`；**不启动 worker**：用 `worker.lock` FileLock 模拟已有活 worker，验证 `ensureArchiveWorker` 不 spawn）：
  - 预览：初始 `localSeq=0`/`peekNextSeq=0`/`peekTagTemplate="0-<C_sha>-SaveSync-…"`（tagUser 取存档仓 `git config user.name`）；
  - **真实 `ArchiveStore.enqueueArchive(..., "archive-e2e")`** → `QUEUED/active`、`mode=ARCHIVE`、`branch=archive-e2e`、`seq=0`；`runtime.archiveOp` 读到、`archiveActive=true`、`archiveActivityLabel="归档重开中（排队等待（QUEUED））"`；`ArchiveGatePolicy.shouldBlock=true`；**`archive.enabled=false` 下仍 Block 且不预检**；命令校验 `DISABLED/ALREADY_ARCHIVING/TARGET_IS_CURRENT_WORLD` 正确；
  - 已有活跃 op 时 `runtime.startArchive` → `ok=false,enqueued=false`（`ArchiveException` 中文消息，未 spawn worker）；直接重复 `enqueueArchive` 抛 `ArchiveException`；
  - 测试持有 `worker.lock` FileLock → `ArchiveStore.workerAlive=true`、`runtime.archiveWorkerAlive=true`、`ensureArchiveWorker` → `ok=true,started=false,alreadyAlive=true`、无 worker 日志（未 spawn）；
  - `ArchiveStore.write` 依次置 PREPARING/UPLOADING_CHUNKS/DISPATCHED/WAITING_RELEASE/RELEASE_READY/FORCE_PUSHING/FINALIZING → 均 active/Block/label；COMPLETED/FAILED/CANCELLED → inactive、label null、不 Block；
  - 持锁时 `runtime.startArchive` → 真实 enqueue 成功且 ensureWorker 见活 worker → `ok=true,enqueued=true,workerAlreadyAlive=true,workerStarted=false`、op QUEUED active、无日志（未 spawn）；随后置 COMPLETED 清理；
  - 持锁时 `runtime.startAdopt(sc, 7, <40hex>)` → `ok=true,enqueued=true,workerAlreadyAlive=true`；op `mode=ADOPT/remoteSeq=7/remoteMainSha/…branch=archive-e2e`、label `正在覆盖本地（排队等待（QUEUED））`、Block（enabled=false 也 Block）；FINALIZING 仍 active；COMPLETED 解除；非法 `remoteSeq=-1` 抛 `ArchiveException`；无 op 存档 `ArchiveStore.read=null`；op 文件在 `<gameDir>/config/savesync/archive/<repoKey>.op.json`。
- **未在 mod 夹具覆盖（由 test-h/e2e-h 负责）**：真实 `ArchiveWorkerMain` 上传/Release/dispatch/force-push/ADOPT 备份与回滚（mock GitHub API + 本地 bare）、真实客户端 UI 交互（命令输入→确认窗 5s 倒计时→Block→COMPLETED 进入；ADOPT 的选择/覆盖/备份）、worker 重启续跑、真实 Structure-1 非 main 测试分支 E2E。**test-h 独立验收进展（XML）**：20:55 修好 compileTestJava 后首轮 20/20（Contract 5、Reopen 11、Adopt 4）；补 F-01/F-02 后 21:14:15 重跑 **22/22 PASS**（`ArchiveContractAcceptanceTest` 5/5、`ArchiveReopenAcceptanceTest` 13/13、`ArchiveAdoptAcceptanceTest` 4/4；0 fail/0 err）；jar 级 CLI/全量待其后。**候选 jar 状态**：**新候选 `ACD654C073A1`（21:14:47 / 527719 B）**——javap 确认含 `ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG="...WINDOWS-ROOT"`/`jvmArgs()`/`isWindows()`、`ArchiveWorkerMain`、T16 全部 mod 类；此前 `617444C55682`（20:56:56）不含 21:05 TLS 改动、`671F874606A1`/`EC4F24BC` 更旧，均作废。**`src/main` mod 侧最终冻结 21:05:08**（此后仅 docs/tests/test-logs）。**test-h 独立验收报告 `docs/ARCHIVE-TEST-REPORT.md`（21:20）**：Archive 组 22/22 PASS（0 fail/0 err；`test-logs/archive-reopen/acceptance/run-archive-final-211215.log`）、jar 级独立 CLI PASS（`run-jar-cli-211518.log`）、**未发现 archive 实现或 mod 归档纯逻辑缺陷**；全量回归与最终 clean build 待其 §6 回填。

---

## 10. 已知限制与未验证风险（如实）

1. **仅单人集成服务器（客户端）自动同步**：`ServerStoppedEvent` 监听器在 `SaveSyncClient`（客户端专属）；专用服务器/多人联机（非集成服务器）/Realms 不自动拉取/推送；手动命令在单人集成服务器可用。
2. **Mixin 是唯一自动拉取入口**：目标方法签名若在其它 1.21.1 版本/映射下变化，或注入被其它 mod 干扰，`require = 0` 会静默跳过（不崩溃），自动拉取失效 → 退化为手动命令/界面。本次已在实机确认注入生效（门禁日志与自动拉取发生）。`savesync.mixins.json` 无 refmap（1.21.1 NeoForge 运行时用 Mojang 名），依赖 NeoForge 的 Mixin 服务。
3. **退出触发（T10/T13/T14 起）**：`ServerStoppedEvent` 仍只在正常退出世界（保存并退出到标题/正常关游戏）触发；**12-30 起**：若本存档 helper 已启动且存活，退出世界时进程内 autoPush 被跳过、交给 helper，**即使游戏进程随后被强制结束/崩溃，helper 也会检测父进程退出并 autoPush 已保存的数据**（未保存到磁盘的世界改动本身仍会丢，这是 Minecraft 保存语义，不是推送问题）；若 helper 未启动/已死/被取消（如 `autoPull=false`、`helper.enabled=false`、先被取消），强制结束进程/崩溃**不会**触发自动推送——未提交改动仍在本地，下次正常退出世界/启动/手动 push 时提交（`autoPush`/`enabled` 启用时）。若用户只回到标题而未退出游戏，helper 仍在等待，不会推送（此时可正常重进存档；要立刻推送可退出游戏让 helper 收尾，或手动 `/savesync push`）。
4. **shutdown hook 有界**：最多等 20 s（+1.5 s 收尾）。超大存档首推/慢网若超过 20 s 会被中断，本地提交保留，下次启动（或手动 retry）补推；**钩子被强制终止（如任务管理器杀进程/系统关机超时）时未完成的 push 不保证完成**，但不会丢本地提交。
5. **扫描快照时效**：门禁与 `autoPull=false` 的自动推送兜底依赖最近一次扫描快照。游戏运行中**新加入/新克隆**的受管存档，需先 `/savesync scan`（或重开世界列表/标题界面/存档管理界面触发刷新）再打开；否则该次打开不会自动拉取，若未经门禁且快照无此存档，退出时也不会兜底自动推送。新世界/未扫描存档在 `managedByDir` 未命中时按非受管处理（只读、不触碰）。
6. **`git` 必须在 PATH**：`git.gitExecutable` 是保留键不生效；git 不可用 → 相关存档显示 `探测失败` 或同步报 `GIT_NOT_FOUND`。
7. **`enabled=false` 的语义**：只关自动流程与 UI 入口，不拦手动命令（已在 lang/注释/本节写明；若需要“总开关也禁手动命令”，请提需求，改动很小）。
8. **危险 dirty 策略**（`overwrite_local`/`force_merge`）是显式配置；`confirm` 默认不会自动覆盖；`--overwrite`/`--force` 通过命令即视为明确授权。`force_merge` 冲突时 core 保留 stash 并停止（不丢本地改动），但需用户手动处理；未做真实 GUI 冲突路径自动化。
9. **离线继续白名单的边界**：`DIVERGED_REFUSED` 或 `ERROR` 且错误码属于 fetch 阶段（`FETCH_FAILED`/`AUTH_MISSING`/`AUTH_FAILED`/`GIT_NOT_FOUND`/`GIT_TIMEOUT`）才可在门禁错误界面选择“仍要进入（不同步）”；该会话 `offline=true`，退出后**不会**自动推送（防扩大分叉），并提示手动处理。`BUSY`/`BLOCKED_WORLD_OPEN`/`STASH_*`/`RESTORE_FAILED`/`CHUNK_FAILED`/`EXCLUDES_FAILED`/`CANCELLED`/`SHUTDOWN`/`REFUSED_*`/其它错误一律不提供离线进入。理论边界：`GIT_TIMEOUT`/`AUTH_*` 在 core 正常路径只由 fetch 分类产生（其它阶段错误码为 `GIT_FAILED`/`STASH_CONFLICT` 等）；若未来 core 让其它阶段复用这些错误码，需同步收紧 `OpenPolicy` 白名单。异常抛出（`error != null`，result=null）时不提供离线跳过按钮。
10. **GitHub 仓库体量/配额**：单人存档仓库若接近 GitHub 建议的 1 GB / 限制 2 GB（或单文件/单次 push 限制），需靠 `storage.*` 分片/分批并关注远端配额；真实 Structure-1 导入/远端核对见 `docs/SAVE-REPO-IMPORT.md`。本模组不上传 voxy/logs/session.lock 等；`.sync-chunks/` 须保持可跟踪。
11. **界面坐标**：标题/暂停按钮固定在左下（8, height-52 / height-28）；在按钮极多的整合包可能与其他 mod 按钮视觉重叠（仅外观；本次 E2E 实例未出现功能影响）。`SaveSyncScreen` 在小窗口下内容可能截断（已提示看日志）。
12. **真实 HTTPS token 推送**：E2E 只用了本地 bare（无需 token）；真实 GitHub HTTPS 认证由 test-h 的 `auth-probe` / seeder 验证，结论见 `test-logs/acceptance/` 与 `docs/SAVE-REPO-IMPORT.md`。本模组侧只保证 token 读取/传递/脱敏路径。
13. **`includePclVersionSaves` 默认 `false`（2026-12-30 起）**：默认只扫当前实例 `<gameDir>/saves` 与 `extraSaveRoots`；只有显式设为 `true` 才会扫描 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves`（会展示大量其他版本的存档，只读；不需要就别开）。
14. **无自动 `git init`/clone/首次导入**：需先用 git 克隆/初始化存档仓并把存档仓 URL 加入 `managedRemotes`（或使用默认 allowlist 中的公开存档仓 Structure-1）；导入见 `docs/SAVE-REPO-IMPORT.md`。
15. **只读 git 命令与 `.git/index` 的 stat cache**：core 的 `status`/`evaluate` 等只读命令会调 `git status` 一类命令；默认 git 会“opportunistic index refresh”重写 `.git/index`（内容/暂存区不变，只更新 stat cache，mtime 变）。core-h 已在 `GitClient` 统一给所有子进程加 `GIT_OPTIONAL_LOCKS=0`，SaveSync 自己的只读命令不再改写 index。**外部手工/诊断执行的 `git status` 若未加 `GIT_OPTIONAL_LOCKS=0`** 仍可能刷新该存档的 `.git/index` mtime（本次 E2E 的 19:28:28 误报即 mod-h 诊断 `git status` 所致，非产品写入）；验收若以 index hash/mtime 作断言，请加 `GIT_OPTIONAL_LOCKS=0`。

### 10.1 2026-12-30 新增限制/边界（T10/T13/T14，如实）

15. **helper 运行环境**：helper 是同一 mod jar 内的纯 Java 主类（`dev.savesync.helper.PushHelperMain`），用当前 JVM 的 `java.home`（Windows 优先 `javaw.exe`）与同一 jar/classes 作为 `-cp` 启动；需要可用的 JDK/JRE（与游戏同一 `java.home`）与同一份 mod jar/classes（classpath 定位失败 → 启动失败仅 WARN，进程内兜底照旧）。系统托盘/通知（AWT `SystemTray`）需要桌面会话；headless/无托盘时 helper 自行回退只写日志（`traySupported=false`，通知仍写 `[NOTIFY]` 行），退出码不受影响。托盘气泡/图标不保证在所有 Windows 主题/多显示器下可见；以 `savesync-helper.log` 的 `traySupported=true`+`[NOTIFY] ... trayShown=true` 为可观测证据（视觉显示由 e2e 报告为准）。
16. **helper 超时语义/精度**：`[helper].timeoutSeconds`（默认 3600，60–86400，配置值；helper CLI 允许 5..86400 供仿真）是 helper **从“实际开始同步”起算**的总时限，**不含** `WAITING_FOR_GAME_EXIT`（长游戏不会提前超时）；resume 的 `--timeout-seconds` 不是配置值而是按剩余字节估算的 `HelperTimeouts.resumePushSeconds`（30–3600 秒）。超时/取消以秒级墙钟近似；到达时调用 `cancelRunning` 并尽量确认，正在 `git push` 的批次可能停在 `COMMITTED`（未 PUSHED），已 `PUSHED` 的批次已到远端不可撤；`plannedBytes` 是工作区文件字节估算（非 git 对象字节），`remainingBytes = max(0, plannedBytes - pushedBytes)` 仅用于显示/估算时长；resume 累计保留旧 `PUSHED` 批（`plannedBatches`/`pushedBatches` 为累计值，故“已推 k/N 批”可跨续推累计）。
17. **T14 取消边界（2026-12-30 取消语义修复后；原“提前宣称已中止”已废止）**：取消只中止**当前与后续批次**；已成功推送（PUSHED）的批次无法 force 撤回/回滚；本地提交保留；下次正常门禁/autoPush/续推可能继续补推剩余本地提交（要彻底不自动推：`autoPush=false` 或 `helper.enabled=false`，并手动 `retry`/`push` 处理）。「取消推送」（未完成界面）只把 journal 标 `CANCELLED`（未 PUSHED 批→CANCELLED、pending/remaining→0）并保留本地提交，不删本地提交、不删 journal 文件（终态保留、门禁忽略，下次 fresh 同步覆盖）。`CANCEL_PENDING` 取消超时后**不会自动**变成 CANCELLED——必须用户再次“继续取消并返回”，且无活跃 helper（或 helper 退出/终态）时才由 mod `markCancelled` 确认。
   - **“已取消”的成立条件（发布阻断修复）**：helper 回 `ack=CANCELLED` + `journal=CANCELLED` 必须同时满足 (a) **推送进程树已终止**（core `GitClient.destroy` 递归 `ProcessHandle.descendants()` 先杀后代、再杀顶层，3 轮新后代捕获 + 最多约 5 s 有界等待全部退出；覆盖 `git push` 的 `git-push`/`git-receive-pack`/`sh`/hook/`sleep` 子进程）；(b) **只读对账**（忽略 cancelToken）：`git ls-remote origin refs/heads/<branch>` 取远端真实 SHA + `rev-list --count <remote>..HEAD`：
     * 远端已包含本地 HEAD（未推=0）→ **不是 CANCELLED**：按成功返回（`PushResult.success=true/NONE`，`pendingPushed/commitsCreated/batchesPushed` 如实）→ helper `r.success` → `journal COMPLETED` + `state DONE/NO_CHANGES` + `ack ALREADY_DONE` + exit 0；本地跟踪引用校正到远端 SHA；不重复推。
     * 远端前进但仍有未推提交（部分成功）→ `CANCELLED`，但 `batchesPushed/pendingRemaining/remoteHead` 按实际修正（`onBatchPushed(0, remoteSha)` 让 journal 把该批标 PUSHED；中间态 `batchesPushed` 为近似：按 `commitsCreated - pendingFinal`）；journal `CANCELLED` 保留 `pushedBatches=k` 与 `pending` 计数；本地跟踪引用校正。
     * 远端未前进 / 未确认 → 见下一条“对账不确定”。
   - **对账不确定（未确认）——已落盘（core-h 18:05）**：`ls-remote` 失败/超时且仅本地 `origin/<branch>` 跟踪引用显示未推（或两者都不可用）时，`PushBatcher` 返回 `CANCELLED + outcomeUnknown=true`（`PushResult.outcomeUnknown`；warnings 注明远端是否已收到未确认）；helper `cancelRequested && outcomeUnknown` → `ack=CANCEL_FAILED`、journal 保持/写 `CANCEL_PENDING`（pending/remaining 保留）、state 终态 `FAILED`（message 含“取消未确认：远端状态无法对账…（journal=CANCEL_PENDING）”）、通知“取消未确认”、exit 1；**不宣称已取消**。mod UI 据此：冲突界面超时/`CANCEL_FAILED`→“取消后台推送未确认”（不宣称已取消，提示 journal 可能 CANCEL_PENDING，返回后“上次取消尚未完成→继续取消”）；若 helper 已退出且 journal 仍 `CANCEL_PENDING` → “后台同步已结束（待门禁复核）”，不显示已取消。mod 仅在 `ack=CANCELLED` 且 `journal=CANCELLED`（或 journal `CANCELLED` 终态）时显示“后台同步已取消（已确认…只读对账远端）”，ack 与 journal 不一致/缺失时显示“待门禁复核”，**不提前宣称已中止**。**边界**：若对账不确定后 helper 已退出，用户点“继续取消并返回”时 mod 按 T14“无活跃 helper → markCancelled 确认取消完成”（此时无进程再写远端；此前在途 push 是否已落盘由下次 fetch/门禁以远端为准；聊天会说明已推批次无法撤回/本地提交保留）。
   - **E2E 13:59 事故（根因已修，G 组回归通过，待新 jar 实机复测）**：旧 `GitClient.destroy` 只杀顶层 git；取消后 ack CANCELLED/journal CANCELLED/state CANCELLED/0 批已推/helper 13:59:56 退出，但 `git-receive-pack`+`sh+sleep 180` 子进程存活，14:00:51 hook END 后 bare `main` 由 `e6259d97→2097c330`、本地 `origin/main` 同样 `update by push` → 被取消的 push 实际完成。证据 `test-logs/e2e/runs/e2e-new-c02/cancel-evidence/`；修复：`GitClient.destroy` 递归杀进程树+有界等退出（~5 s）+ `PushBatcher.reconcileCancelled` 只读对账 + `PushResult.outcomeUnknown` + helper 按对账结果分流（§9.4）；test-h `run-g4`/`run-g5`（18:05–18:06）G-01..G-05 PASS。旧 `EC4F24BC` jar 因此**不作最终交付**；新 jar 待 builder 重建后 e2e 实机复测。
18. **两套取消等待（更新）**：冲突界面（T13）主等 **4 s**（`HelperConflict.ACK_TIMEOUT_MS`）+ **宽限 4 s**（`HelperConflict.ACK_GRACE_MS`，仅当 helper 仍存活且 journal 仍 `CANCEL_PENDING`/`ACTIVE` 时；总 ≤8 s，宽限期底部显示“后台正在清理/对账，继续等待取消回执：剩余 X.X 秒（宽限至 8 秒）”）；到期仍无终态才 FAILED「取消后台推送未确认」。helper watcher 的取消预算为 `cancelSeconds(remainingBytes)`（**20–180 s**；从收到 control 起算；`GitClient.destroy` 清树最多 ~5 s + `ls-remote` 对账 20 s 超时均计入预算；到期未返回 → `CANCEL_PENDING`+`ack CANCEL_FAILED`+state FAILED+exit 1，诚实保留供下次“继续取消”）。`PendingPushScreen`“继续取消并返回”等待 `cancelSeconds(remainingBytes)` ms（在 deadline 先最后复读 ack/journal；journal 终态优先：`COMPLETED`→“后台同步已完成”，`CANCELLED`→“后台同步已取消”，其它→“结束但未完成”）。`ack=CANCEL_FAILED`/`NOT_RUNNING` 时保持 `CANCEL_PENDING`；`ack=CANCELLED` 且 helper 已退出而 journal 仍 pending → mod 补标 `CANCELLED`（仅当回执 CANCELLED）；`ack=ALREADY_DONE` 而 journal 仍 pending → **不误标 CANCELLED**，返回后由门禁按 journal 复核。
19. **resume/续推**：`--resume` 启动即写 state `PUSHING`（gamePid=当前 pid）并设置 journal `ACTIVE`，随后正常 `autoPush`（先补推 journal 中 `COMMITTED` 未推送的提交，再为剩余工作区改动创建新批）；不会重推已 `PUSHED` 提交；0 批可推也会写 `COMPLETED`。resume 期间若用户再次点击同存档 → 活跃写者规则（PUSHING/SYNC_BEGIN 无论 gamePid）挡住 → 冲突界面。极短窗口：helper 进程刚启动、state 尚未写出时（典型 <300 ms；mod 已先 `markResuming` 使 journal 为 ACTIVE），再次点击可能仍显示“分片推送未完成”；再点“继续推送并返回”即可（core 的 autoPush 幂等：已推提交在 `origin/main..HEAD` 之外不会重推；`startResumeHelper` 发现已有活跃 helper 会直接返回列表）。没有 `--resume-plan-id`；resume 沿用旧 journal 的 `runId/createdAt`；上一次 `PUSHED/COMMITTED` 保留、`PENDING` 丢弃重新规划。
20. **journal 与仓库状态**：journal 位于 `<save>/.git/savesync/push-journal.json`（`.git` 内，不污染工作区、不会被提交；删除 `.git` 即丢记录）；终态（COMPLETED/CANCELLED）保留不删；若用户手动清理/替换 `.git` 或把存档搬到别处，旧 journal/state/helper key 不再匹配（新路径重新开始）。journal 的计数/字节为估算；对“未提交剩余批”的精确字节未做逐文件持久化（按规划时统计，resume 时重新规划剩余工作区）——主路径可靠，边角精度有限（与 T14 允许的简化一致）。若某存档有未完成 journal，**启动补推/手动 pull|push|retry|init/界面手动按钮均跳过或拒绝该存档**，须通过进入该存档时的“继续推送/取消推送/继续取消”处理。
21. **跨进程/实例边界**：helper 无跨进程文件锁、mod 无跨 JVM 锁；按 `repoKey` 的 IPC 目录在**各 gameDir** 下（`<gameDir>/config/savesync/helpers`）。同一 gameDir 的单游戏实例由门禁/去重/“进程内只在父 JVM 存活期、helper 只在父进程退出后”的时序保证顺序执行；**用 extraSaveRoots 让两个不同 gameDir 的实例管理同一存档路径、或同一实例启动多个游戏进程**时，两边 IPC 目录不同，冲突门禁看不到对方 helper → 不支持，可能并发 push（先到成功、后到 noChanges 或失败保留本地提交，不丢数据不 force）。上一实例 helper 的终态 state/journal 保留，会在下次点击时被忽略（终态）。极端情况下旧 helper 退出时重写其最终 journal（dwell 后）若与下一 helper 的 journal 写入重叠，可能短暂回退 journal 内容；正常门禁（终态不挡且不触发续推）与 mod 去重下不会启动两个同仓 helper 同时同步；若发生，以最终 COMPLETED/后续 autoPush 结果为准。
22. **`autoPull=false` / `enabled=false` 与 T13/T14**：两者仍会做 journal/活跃 helper 检查（在 `autoPullEnabled()` 之前；前提：存档在扫描快照里为 `MANAGED`）；有未完成 journal 或活跃 helper 时仍显示相应界面/阻止进入。但 `autoPull=false` 时门禁不 PROCEED → **不启动 helper**（无 post-exit helper；退出世界时若有 foreign 活跃 helper 或未完成 journal 会跳过进程内 autoPush；否则进程内 autoPush 兜底）；`enabled=false` 无自动推送/无 helper。未受管/未扫描到的存档完全不走这些检查（只读分类规则不变）。
23. **`helper.enabled=false` / `autoPush=false`**：本局不启动 helper → 不产生新 journal；退出世界走进程内 autoPush（原行为）；但若旧游戏曾启用 helper 并留下活跃 helper/未完成 journal，仍会触发冲突/未完成/继续取消界面（保护数据）。`helper.enabled=false` 不取消旧 helper（需要时在冲突界面取消/等待）。
24. **helper 轻量内存**：`-Xmx64m`/`MaxMetaspaceSize=64m` 对当前功能（json/journal/单次 autoPush/托盘）实测充足（峰值 Private ~88 MB、WorkingSet ~94 MB）；若未来 helper 增加功能出现 OOM，可放宽到 `-Xmx96m -XX:MaxMetaspaceSize=80m`（`HelperLauncher.HELPER_JVM_ARGS`）。实测数字随 JDK/OS/页缓存/托盘实现浮动；未在无桌面/纯 headless 服务器验证托盘（helper 仅客户端启动；无桌面会回退 `traySupported=false`）。
25. **fresh-config 修复的实机确认**：旧 jar 在无 `savesync-common.toml` 首次启动必崩（`ImmutableList.indexOf(null)` NPE）；修复（13:42:09）已编译并由 e2e-h 用新 jar 复测（见 E2E 报告）；若旧版本曾生成损坏/半截默认配置，删除 `savesync-common.toml` 让 NeoForge 重新生成即可（或保留现有配置由 NeoForge 自动补齐新键）。
26. **T10/T13/T14 UI 的真实客户端验证**：门禁 20 s 倒计时/进度条/取消确认窗/“无法连接 GitHub”、冲突界面等待/取消/ack 超时、分片推送未完成/上次取消尚未完成/继续取消等待等界面行为以 `docs/E2E-REPORT.md` 为准；mod-h 的纯逻辑/编排夹具与单测不能替代真实客户端 GUI 自动化（尤其托盘视觉、倒计时动画、ConfirmScreen 交互）。

### 10.2 T16 归档重开新增限制/边界（如实）

27. **`archive.enabled=false`**：`/savesync archive` 红字禁用（即使在世界内/目标有效）；门禁**仍 Block 活跃 archive op**（含旧的/进行中的 ADOPT），但**不做**远端 seq 预检、**不提示** ADOPT；已有 active op 的游戏启动仍会 `ensureArchiveWorker` 让 worker 续跑（worker 无此开关）。`autoPull=false`：⓪–③仍查（活跃 op Block/CANCEL_PENDING/helper/journal），不做④预检，之后按原逻辑放行原版（进程内 autoPush 兜底）；`enabled=false` 同理（除 active op 外不拦截）。
28. **预检失败语义**：`ArchiveRemote.read` 抛 `ArchiveException`/返回 null → WARN 日志后**交回原 `SyncGateScreen`**（不是直接打开世界；其 fetch 的 20s 超时/连接失败会显示“无法连接 GitHub”/超时错误）。若仅归档序号读取失败（例如 GitHub API 限流/raw 失败）而普通 git fetch 正常，则原门禁可能成功进入——此时归档序号未被核对（“交回原门禁”的契约允许；不是“未同步直接进入”）。预检没有独立倒计时（只读查询受 core 的 ls-remote ≤20s / API connect 5s/request 15s 约束）；等待界面随时可取消（取消后迟到结果 `session.cancelled/generation` 丢弃，不 openWorld、不设 worldActive）。预检不占同步 worker 线程（独立 daemon 线程）。
29. **Block/Mismatch/Confirm 的取消与重试边界**：Block 屏**只有「返回存档列表」**（无重试/取消/重启 worker 按钮）；若 archive op 活跃但 worker 已死/被杀/超时（state 保持 active 同 phase），用户返回列表后再次点击仍是 Block——**恢复靠重启游戏（`start()` 自动 `ensureArchiveWorker`）或再次 `/savesync archive`/ADOPT 入队尝试（通常被 active op 拒绝，日志/红字）**；worker 自身有 `worker.lock` 去重与队列续跑；模组不会在 Block 屏自动重启 worker。Confirm 的「重试/重试启动 worker」仅在入队失败/worker 启动失败时出现（入队失败重试须 5s 已过；已入队只重试 ensureWorker，不重复 enqueue）；确认成功后没有任何取消入口。Mismatch 无 5s 倒计时（仅 Archive 确认窗有）；ADOPT 入队后不可取消，旧存档备份/替换由 worker 完成（`<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>`；失败尽量回滚）。
30. **状态/失败可见性**：`op.json` 是唯一真相（`ArchiveStore.read` 无/损坏→null→不 Block；读异常按无 op 降级）。终态 op 文件保留（不自动清理）；`FAILED` 后下次点击不再 Block，若 seq 仍不匹配（如 ADOPT 失败）会再次显示 Mismatch；归档 FAILED（如本地 dirty/落后/Release 失败）不重置本地、不改 main（`failureReason` 在 op/日志/托盘；模组不弹专门失败对话框；用户从 Block 解除后可重新点击/尝试，或看 `logs/savesync-archive.log`/tray 通知）。`archiveNextSeq` 含上次失败 op 的 `reservedSeq/seq`（失败可留空号，契约允许）。`ArchiveMismatch` 判定仅 `remoteSeq > localSeq`；`localSeq > remoteSeq` 不提示覆盖本地（走原门禁；worker PREPARING 若发现本地落后/分叉会 FAILED，无远端副作用）。
31. **worker 环境/依赖**：worker 为独立 JVM，需当前 jar 含 `dev.savesync.archive.ArchiveWorkerMain`（classpath 定位复用 `HelperLauncher.resolveClasspath`，与 helper 同 jar/classes）；JDK HttpClient + git 子进程；轻量 JVM `-Xmx96m`（core-h 另有 worker 内存目标 <150MB；mod 侧未单独测 worker 内存）。**Windows TLS 生产兼容**：仅 Windows 的 worker JVM 参数追加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`（`ArchiveLauncher.jvmArgs()`；`ARCHIVE_JVM_ARGS` 7 项不变，追加在 `-cp` 前；Linux/macOS 不加；helper 不加）；原因=生产由 PCL 启动无 `JAVA_TOOL_OPTIONS`，系统代理/本地根证书只在 Windows 证书库、JDK cacerts 不含 → 否则 `PKIX path building failed`；实测同 JDK21 无参数失败、加参数 `status=200`（`test-logs/mod-h-tls-probe.log`）；`ArchiveLauncherTest` 的 Windows 断言用 `isWindows()` 守卫、`-cp` 索引用 `1+jvmArgs().size()`（Linux CI 不受影响）。若企业代理需自定义 CA 仍失败：可设 `JAVA_TOOL_OPTIONS`（如 `-Djavax.net.ssl.trustStore=<p12/jks>` 等）或把 CA 导入系统信任库（Windows 证书库）；worker 不把 token 文件内容写入日志/state；`--token-file`/`--token-env` 仅传递。测试 env 钩子（`SAVESYNC_ARCHIVE_{API_BASE,OWNER,REPO,PART_MIB,POLL_SECONDS,DISPATCH_REF}`）仅用于本地 bare/mock API/测试分片；正常游戏不设置时 argv 为契约默认（owner/repo 从 origin 推导、part 1800MiB、dispatch-ref main）。E2E 用非 main 测试分支：`settings.branch`（`[remotes].branch`）→ 预检 `ArchiveRemote.read(repo, branch, …)`、`enqueue*(..., branch)`、`--branch`；`--dispatch-ref` 固定 `main`（workflow 需在默认分支存在）；测试可通过 env 覆盖 dispatch-ref。worker 启动成功≠任务成功（以 op 终态为准）；worker 可能因锁竞争/配置错误立即退出，op 保持 active→Block；恢复同上。
32. **未验证/由他人覆盖**：真实 `ArchiveWorkerMain` 的 Release 上传、dispatch、轮询、force-push、ADOPT 备份/替换/回滚与幂等续跑（core-h 单测/harness；test-h 验收 + mock API；e2e-h 实机）；真实客户端 T16 UI 自动化（命令输入、5s 倒计时按钮禁用/启用、Block/Mismatch/Confirm 视觉与点击、存档列表标记）；真实 Structure-1 非 main 分支 E2E（lead 批准）；worker 在无桌面/托盘不可用的行为（`traySupported=false` 回退日志，core-h 实现）。T16 的 `ArchiveOp.active()` 等语义以 core-h 实现为准；若后续 core 改 `active()`/phase 列表，`ArchiveGatePolicy.isActivePhase` 需同步（当前双判定：`op.active() || isActivePhase(op.phase())`）。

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

### 11.1 2026-12-30 新增日志标记（T10/T13/T14）

`savesync.log`（`<gameDir>/logs/savesync.log`）：
- **门禁（T10）**：`打开前更新检查超时（N 秒）：已请求中止后台操作，cancelRunning=true|false；不会打开世界 [名]`；`打开前同步已取消（用户中止/返回）：[名] 已请求中止后台操作，cancelRunning=…；不会进入世界`；`打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [名]`；`打开前同步异常：…`；`无法把同步结果回传主线程：…`；WARN `无法连接 GitHub` 的聊天摘要与普通结果文本。`GateTiming` 不写日志（纯计算）；界面文字见 §8.3。
- **helper/退出（T10）**：`helper 未启动（enabled=…，autoPush=…，helper.enabled=…）：[名] <path>`；`helper 已在本会话启动过且仍存活，跳过重复启动：[名] <path>`；`helper 已启动：pid=…，parentPid=…，pollSeconds=…，repo=[名] <path>，日志=…，stateDir=…，tray=true（helper 无托盘时自行回退日志）`；`helper 启动失败/异常（保留进程内 autoPush/ServerStoppedEvent 兜底，不影响进入世界）：…`；`退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`（聊天 `[名] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送（若 helper 异常退出，下次启动/退出仍会补推）。`）；`退出世界：本存档 helper 已终态/已死亡 → 进程内 autoPush 兜底`（原聊天 `世界已关闭，开始后台自动提交与推送…`）；`启动补推跳过：后台 helper 正在处理该存档（阶段=…；helperPid=…；gamePid=…；最近心跳=…）：[名]`。
- **冲突门禁（T13/T14）**：`发现后台同步 helper 正在处理该存档（不 startSync、不 openWorld，先显示冲突界面）：[名] 阶段=…（…）；helperPid=…，gamePid=…，最近心跳=…`；`后台同步冲突：用户选择等待（不取消后台 helper、不进入世界），返回世界列表：[名] …`；`后台同步冲突：离开冲突界面（<原因>），返回世界列表（未打开世界）：[名]`；`已请求取消后台推送：requestId=…，repo=[名] <path>，stateKey=<key>`；`收到取消后台推送回执：requestId=…，status=…，message=…`；`写入后台取消请求失败（control.json）：…`；`取消后台推送未确认（ack 超时 4 秒）：[名] 阶段=…；helperPid=…`；`后台同步冲突处理结果（<原因>）：[名] <标题>`；`后台同步冲突处理未确认（<原因>）：[名] 取消后台推送未确认`；`后台 helper 冲突检查异常（按原门禁继续）：…`。
- **journal/续推/续取消（T14）**：`发现上次取消尚未完成的分片推送（journal phase=CANCEL_PENDING；已推 k/N 批，剩余 m 批约 X；继续取消最长等待 T）：显示“上次取消尚未完成”界面，暂不进入（不 startSync、不 openWorld）：[名]`；`发现未完成的分片推送（journal phase=…；已推 k/N 批，剩余 m 批约 X，预计继续推送约 T）：无活跃 helper，显示“分片推送未完成”界面（不 startSync、不 openWorld）：[名]`；`已启动后台续推 helper（--resume）：pid=…，timeoutSeconds=…，remainingBytes=…，journalPhase→ACTIVE=true|false，repo=[名] <path>，日志=…`；`启动后台续推 helper 失败/异常（journal 保留…）：…`；`已取消未完成的分片推送计划（journal→CANCELLED）：[名] <file>，原因=…`；`标记 journal 为 CANCELLED 失败/异常…`；`继续取消：journal 已离开 CANCEL_PENDING（phase=…）→ 确认完成；返回存档列表：[名]`；`收到取消后台推送回执（继续取消）：requestId=…，status=…，message=…`；`继续取消未确认（ack status=…）：journal 保持 CANCEL_PENDING；返回存档列表：[名]`；`继续取消未确认（等待 N 秒超时）：journal 保持 CANCEL_PENDING，helper 仍存活；返回存档列表：[名]`；`分片推送处理：离开界面并返回世界列表（未打开世界）：[名] <reason>`；`分片推送处理失败（<标题>）：[名] …`；`启动补推跳过：存在未完成的分片推送记录（journal phase=…；已推 k/N 批，剩余 m 批约 X，预计继续推送约 T）：[名]；请进入该存档时选择“继续推送并返回/取消推送/继续取消并返回”`。
- **命令/界面守卫**：`/savesync pull|push|retry|init` 拒绝文本含 `有后台 helper 正在处理（阶段，helperPid=…）；为避免读写冲突，暂不能执行 …` 或 `有未完成的分片推送记录（分片推送未完成… / 上次取消尚未完成）；…`。
- **helper 日志**（`<gameDir>/logs/savesync-helper.log`）：`helper started pid=… timeoutSeconds=… resume=… journalFile=…`；`[STAGE=WAIT]`/`[STAGE=RESUME]`/`[STAGE=GAME_EXITED]`/`[STAGE=SYNC_BEGIN]`/`[STAGE=PUSHING]`/`[STAGE=TIMEOUT]`/`[STAGE=SYNC_DONE]`/`[STAGE=SYNC_OK]`/`[STAGE=SYNC_FAILED]`/`[STAGE=DWELL]`/`[STAGE=DONE]`；`[JOURNAL] new runId=…` / `[JOURNAL] resume runId=… keptBatches=… pushed=…`；`[NOTIFY] title=… | body=… | trayShown=true|false`；`traySupported=true|false`；超时文案含“后台推送超时，未完成批次已保留”；取消超时含“取消超时/尚未确认完成”。
- **journal 文件**：`<repo>/.git/savesync/push-journal.json`；state/control/ack：`<gameDir>/config/savesync/helpers/<key>.{state,control,ack}.json`（`key=HelperIpc.repoKey(repo)` 16 hex）。
- **取消语义修复（2026-12-30 傍晚，mod+core）**：mod `savesync.log`：`取消后台推送：主等待 4 秒内未收到回执，但 helper 仍存活且 journal=<phase>（清理进程树/只读对账中）→ 继续等待宽限至多 4 秒：[名]`（INFO，进入宽限）；`取消后台推送未确认（等待 8 秒超时，含清理/对账宽限）：[名] journal=<phase>；阶段=…`（WARN）；`收到取消后台推送回执：requestId=…，status=…，journal=<phase>[，message=…]`（INFO；新增 `journal=`）；`后台同步冲突处理结果（<原因>）：[名] 后台同步已取消|后台同步已完成|后台同步已结束（未完成）`（INFO）；`后台同步冲突处理未确认（<原因>）：[名] …`（WARN）；`继续取消：journal 已离开 CANCEL_PENDING（phase=…）→ 确认完成；返回存档列表`、`收到取消后台推送回执（继续取消）：requestId=…，status=…`、`继续取消：收到回执 ALREADY_DONE，但 journal 仍为 CANCEL_PENDING（未落盘终态）；不擅自标 CANCELLED，返回列表由门禁复核`、`继续取消未确认（ack status=…）：journal 保持 CANCEL_PENDING；返回存档列表`、`继续取消未确认（等待 N 秒超时）：journal 保持 CANCEL_PENDING，helper 仍存活（可能仍在清理进程树/只读对账）；返回存档列表`。core/helper 日志（`savesync.log` 的 `[CORE]`/`[END]` 与 `savesync-helper.log`）：`取消/超时对账：推送已在远端完成（remote=<sha> 已包含本地 HEAD）；按已推送成功处理，不重复推`、`取消/超时对账：远端已包含本地 HEAD（remote=<sha>），按成功返回（helper 将报 DONE/ALREADY_DONE + journal COMPLETED）`、`取消/超时对账：远端已前进到 <sha>（已推部分保留），仍有 N 个未推提交`、`取消对账：远端 main=<sha>，本地 HEAD=<sha>，未推 N 个提交`、`取消/超时：远端对账失败（网络/认证/无远端引用）；暂以本地跟踪引用为准，远端可能仍会完成在途推送，下次 fetch/status 会校正`；helper：`[STAGE=CANCEL] cancel budget=Ns (HelperTimeouts.cancelSeconds(remainingBytes)); will exit 1 with CANCEL_PENDING+CANCEL_FAILED if unfinished`、`[STAGE=CANCEL] cancelRunning confirmed for requestId=…` / `cancelRunning not confirmed (autoPush may have finished) requestId=…`、`[STAGE=CANCELLED] autoPush cancelled by control request; errorCode=CANCELLED …`、`[CANCEL_TIMEOUT] 取消超时，尚未确认完成…`、`[STAGE=CANCELLED] cancel requested but autoPush already succeeded; ack=ALREADY_DONE phase=…`。**对账不确定（outcomeUnknown，core-h 18:05）日志**：core `取消/超时：远端对账失败…` / `取消/超时：远端状态未确认（ls-remote 失败，仅本地跟踪引用显示仍有未推）；…outcomeUnknown=true → helper 将报 CANCEL_FAILED 并保持 journal CANCEL_PENDING，不宣称已取消` / `取消对账失败：远端状态未确认（ls-remote/跟踪引用均不可用）；outcomeUnknown=true`；helper `[SYNC_FAILED] 取消后远端状态未确认（对账失败）；不宣称已取消: errorCode=… commitsCreated=… pendingRemaining=…; journal=CANCEL_PENDING ack=CANCEL_FAILED exit=1; message=…`；helper `[NOTIFY] title=SaveSync 取消未确认 | body=取消未确认：远端状态无法对账；未完成批次已保留…`；helper `[STAGE=FAILED]`/`[STAGE=DONE] exitCode=1`；state 终态 `FAILED` "取消未确认：远端状态无法对账；未完成批次已保留（journal=CANCEL_PENDING）"；ack `CANCEL_FAILED` "取消未确认：远端状态无法对账，下次可继续取消"；journal 保持 `CANCEL_PENDING`。完整以 core-h/helper 实际输出为准（见 `docs/HELPER-NOTES.md`、`docs/CORE-NOTES.md`）。

### 11.2 2026-12-30 T16 新增日志标记（归档重开）

`savesync.log`（mod；`<gameDir>/logs/savesync.log`）：
- 命令：`命令 /savesync archive 拒绝（<DISABLED|NOT_IN_WORLD|NO_TARGET|TARGET_NOT_FOUND|TARGET_NOT_MANAGED|TARGET_IS_CURRENT_WORLD|ALREADY_ARCHIVING|ACTIVE_HELPER|UNFINISHED_JOURNAL>）：目标参数=…，当前世界=…，inWorld=…，archive.enabled=…`；详细拒绝时含 `managed=…，targetIsCurrent=…，activeArchiveOp=…，activeHelper=…，unfinishedJournal=…`；通过：`命令 /savesync archive：目标校验通过（受管、非当前世界、无活跃 archive op/helper/未完成 journal）→ 打开确认窗（未修改任何文件、未入队、未启动 worker）：[名] 当前世界=[…] 本地 seq=… 预览 seq=… tag 预览=…`。
- 入队/worker：`归档重开已入队（ARCHIVE|ADOPT）：[名] op=QUEUED seq=… reservedSeq=… save=… branch=…`；`归档重开入队失败（ARCHIVE|ADOPT）：[名] <ArchiveException中文>`；`归档重开入队异常（…）：…`；`归档重开已开始（ARCHIVE）：[名] seq=…；<结果>`；`归档重开 ADOPT 已开始：[名] remoteSeq=… remoteMainSha=<短sha>；<结果>`；`覆盖本地（ADOPT）未能开始：[名] <原因>`；`归档重开 ADOPT worker 重试启动成功/失败…`；`归档 worker 已在运行（workerAlive=true，pid=…），不重复启动`；`归档 worker 已启动：pid=…，parentPid=…，chunkTimeoutSeconds=…，branch=…，日志=…（token 值不进 argv；--token-file=…）`；`归档 worker 启动失败：…`；`检查归档 worker 存活异常（继续尝试启动）：…`；`解析归档 worker token 文件路径失败（将仅用 --token-env）：…`；`发现 N 个未完成的归档重开操作，确保后台 worker 运行（自动续跑）：[save:MODE:PHASE, …]`；`启动时检查未完成归档操作异常：…`。
- 门禁：`发现活跃归档重开操作（不 startSync、不 openWorld，显示归档进行中界面）：[名] <模式>，阶段=<phase>，seq=…，reservedSeq=…，tag=…；归档/覆盖期间不可进入、不可打断`；`归档序号预检开始（只读远端查询，后台线程；不下载内容、不阻塞渲染线程）：[名] repo=… branch=…`；`归档序号预检失败（交回原同步门禁/连接错误处理，不误开）：[名] <异常>`；`归档序号不一致（远端已归档重开）：[名] remoteSeq=…（seqPresent=…） localSeq=… remoteMain=<短sha> branch=… → 显示 ArchiveMismatchScreen（不 startSync、不 openWorld）`；`归档序号预检通过（<LEGACY_OR_EQUAL>）：[名] remoteSeq=…（seqPresent=…） localSeq=… → 继续原同步门禁`；`归档序号预检结果迟到（已取消/界面已变化），丢弃：[名] info=… err=…`；`归档序号预检：用户取消（返回存档列表），丢弃迟到结果、不打开世界：[名]`；`归档重开门禁：离开界面并返回世界列表（未打开世界）：[名] <reason>`；`归档序号预检调度异常（按原门禁继续）：…`。
- 其它 hook：`启动补推跳过：该存档正在归档重开（<phase>）：[名]`；`helper 未启动：该存档正在归档重开（<phase>），归档/覆盖期间不启动后台推送 helper：[名]`；`退出世界：该存档正在归档重开（<phase>）；跳过进程内 autoPush，避免干扰归档/覆盖：[名]`；`启动时若发现 active op …`（见上）；`/savesync pull|push|retry|init` 拒绝文本含 `正在归档重开（<mode>，阶段：<phase>）；归档/覆盖期间不可进入、不可打断，暂不能执行 <op>…`。
- 聊天栏：命令红字拒绝（`ArchiveCommandPolicy.message`）；确认开始 INFO（`归档重开已开始（ARCHIVE，seq=…）：…`）/失败 ERROR（`归档重开未开始：…`）；ADOPT 开始 INFO（`已开始覆盖本地（ADOPT，remoteSeq=…）：…`）/失败 ERROR（`覆盖本地（ADOPT）未能开始：…`）；退出跳过 autoPush WARN；`/savesync config` 的 archive 行。
- **worker 日志**（`<gameDir>/logs/savesync-archive.log`）与托盘通知由 core-h 的 `ArchiveWorkerMain` 输出（见 `docs/HELPER-NOTES.md`/`docs/CORE-NOTES.md` 与 `docs/E2E-REPORT.md`）；op 状态看 `<gameDir>/config/savesync/archive/<repoKey>.op.json`（`phase/subStage/message/failureReason/tagName/targetSha/backupPath/...`）。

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

### 12.1 2026-12-30 追加改动（T10 门禁/helper + T13 冲突门禁 + T14 journal + Config 翻译 + 轻量 helper）

> src/main 最终冻结 **13:49:18**（`SaveSyncRuntime.isHelperStarted` 终态修正）。以下均为 mod 侧（`src/main/java/dev/savesync/{mod,client}`、lang、测试与夹具）；`core/**`、`helper/**` 由 core-h（T9/T14）改动，未在此列。

| 文件 | 改动 |
|---|---|
| `mod/SyncSettings.java` | 末尾新增组件 `startupTimeoutSeconds, helperEnabled, helperPollSeconds, helperTimeoutSeconds`（含常量/范围/越界回退默认：20、true、15、3600）；`includePclVersionSaves` 默认 **false** |
| `mod/SaveSyncConfig.java` | 新键 `[git].startupTimeoutSeconds`(20,5–300)、`[helper].enabled`(true)、`[helper].pollSeconds`(15,5–120)、`[helper].timeoutSeconds`(3600,60–86400)（共 **30** 键）；`includePclVersionSaves` 默认 false + 注释；**每个 section/value 显式 `.translation("savesync.configuration.<section>[.<key>]")`**；**fresh-config 修复**：`sameCommit`/`behind` 由 `defineInList(List.of(...))` 改 null-safe `.define(...)` |
| `mod/GateTiming.java`（新） | 门禁倒计时/伪进度/阶段/条宽/范围规范化纯逻辑；`stageLabel` 负值/0→阶段1、1→阶段2、≥2→阶段3 |
| `mod/HelperLauncher.java`（新） | helper argv 全量拼装（`--state-dir`、`--journal-file`、`--timeout-seconds`、`--resume`、`--tray true`、不传 `--dwell-seconds`）；`buildCommand`/`buildResumeCommand`/`launch`/`launchResume`；`HELPER_JVM_ARGS` 轻量 JVM 参数（普通+resume，位于 `-cp` 前）；java/classpath 解析；detach（DISCARD、关 stdin、返回 Process）；token 值不进 argv |
| `mod/HelperConflict.java`（新） | `isActiveBlocker`（T14 规则：PUSHING/SYNC_BEGIN/GAME_EXITED 无论 gamePid；WAITING 仅 gamePid≠当前；终态/死/PID 复用不挡）、`isForeignActive` 兼容别名、`isOwnHelper`、`isHelperAlive`、`heartbeatStale`(10s 仅警告)、`phaseLabel`、ack 语义、`ACK_TIMEOUT_MS=4000`/`ACK_GRACE_MS=4000`（取消修复：主等待 4 s + 清理/对账宽限 4 s，总 ≤8 s）/`ACK_POLL_INTERVAL_MS=150`、`summary`/`describeHeartbeatAge` |
| `mod/PendingPush.java`（新） | T14 journal 纯逻辑：`needsCancelPendingScreen`/`needsUnfinishedScreen`、`phaseLabel`、`remainingBytes`、`resumeTimeoutSeconds`、`cancelTimeoutMs`、`formatBytes`、`formatDuration`、`summary`、`cancelSummary` |
| `mod/OpenPolicy.java` | 新增 `isConnectionFailure`（仅 ERROR+FETCH_FAILED/GIT_TIMEOUT） |
| `mod/SaveSyncRuntime.java` | `startHelperForWorld`/`isHelperStarted`（**实际存活且未终态**；终态 dwell 期间返回 false；已死/取消可重启；`helperProcesses` 句柄）/`cancelRunning`/`helperStateDir`/`readHelperState`/`blockingHelperState`（isActiveBlocker）/`liveHelperState`/`helperActivityLabel`/`requestHelperCancel`/`readHelperAck`/`pushJournalFile`/`readPushJournal`/`markPushJournalCancelled`/`startResumeHelper`/`pushJournalLabel`；`onWorldStopped`：**helper 存活→只复位+交给 helper，跳过进程内 autoPush**；helper 未启动/已死/终态→进程内兜底；启动补推跳过外部活跃 helper 或未完成 journal；`submit` 唯一 `Flight(label,token)`+任务开始 `Thread.interrupted()` |
| `client/SyncGateScreen.java` | 重写：PROGRESS 标题/阶段/伪进度条/“剩余 N 秒”/估算说明；`tick()` 到点 `onTimeout`；按钮“取消”/Esc→取消确认；CONFIRM；ERROR 按钮“重试”“返回存档列表”（仅白名单“仍要进入”）；超时限时/连接失败标题“无法连接 GitHub” |
| `client/OpenGateCoordinator.java` | 重写：每次 `startPull` 新 generation+新 deadline、排队旧任务开始前检查跳过、超时/取消 `runtime.cancelRunning(save)`、确认取消窗暂停/恢复、CONFIRM/ERROR 不计时、`onRetry`、`onTimeout`；**门禁顺序①journal CANCEL_PENDING→②活跃 helper→③未完成 journal→④原门禁**（①②③ 在 autoPullEnabled 之前）；`onConflictWait/Leave`、`onPendingPushLeave`；`proceed` 在开世界成功后（非 offline）`startHelperForWorld` |
| `client/HelperConflictScreen.java`（新） | CONFLICT/REQUESTING/CANCELLED/COMPLETED/FAILED；等待/取消后台推送；**取消语义修复（14:07）**：REQUESTING 读 ack/state/journal，主 4 s + 宽限 4 s（helper 存活且 journal 仍 CANCEL_PENDING/ACTIVE 时；底部动态剩余/宽限至 8 s），到期仍非终态才 FAILED；`onAck`/超时/helper 退出均**以 journal 终态为准**（CANCELLED 仅 ack CANCELLED+journal CANCELLED 或 journal CANCELLED；COMPLETED→“后台同步已完成”；journal 未完成终态→“后台同步已结束（未完成）”；ack CANCELLED 而 journal pending/active/缺失→“后台同步已结束（待门禁复核）”，不宣称已取消）；`finishCancelled`/`resolveFromJournal`/`resolveAfterHelperGone`；不自动 open |
| `client/PendingPushScreen.java`（新） | 未完成（继续推送并返回/取消推送）与上次取消尚未完成（继续取消并返回）：CHOICE/CANCEL_WORKING/FAILED；`startResumeHelper` 后返回列表；cancelSeconds 非阻塞 ack 轮询；**取消语义修复（14:08）**：继续取消先读 journal 终态（COMPLETED→“已完成（远端已包含本次提交）”、CANCELLED→“已取消（已确认进行中批次未写入远端）”、其它→“结束但未完成”）；deadline 前最后复读 ack/journal；ack `ALREADY_DONE` 而 journal 仍 CANCEL_PENDING 时**不 markCancelled 误标**（交回门禁复核）；ack `CANCELLED`+helper 已退出+journal 仍 pending → 补标 CANCELLED；超时文案说明后台可能仍在清理/对账；不自动 open |
| **取消真 bug 配合（2026-12-30 傍晚，发布阻断）** | `mod/HelperConflict.java`（`ACK_GRACE_MS=4000`）、`client/HelperConflictScreen.java`、`client/PendingPushScreen.java`：取消前后语义改为“以 journal 终态为准、未确认不宣称已取消”、4 s+4 s 宽限、继续取消覆盖清树/只读对账；配合 core-h `GitClient` 进程树终止 + `PushBatcher.reconcileCancelled` 只读对账（remote 已含 HEAD→success→COMPLETED/ALREADY_DONE；部分→CANCELLED+真实 k/N/pending；对账不确定→待 core-h 最终口径）。详见 §9.4/§10.1 #17–#18。 |
| `client/SaveSyncScreen.java` | 行内/提示显示 `后台同步中（阶段）`、`分片推送未完成（已推 k/N 批）`、`上次取消尚未完成`；外部活跃 helper 或未完成 journal 时禁用手动操作并提示；空扫描提示默认 PCL 关闭 |
| `mod/SaveSyncCommands.java` | `pull/push/retry/init` 对活跃 helper 或未完成 journal（含 CANCEL_PENDING）拒绝并提示；retry-all 跳过；`helperActivityLabel/pushJournalLabel` 等 |
| `assets/savesync/lang/{zh_cn,en_us}.json` | **T10–T14 后各 98 键**（键集合一致；T16 后各 **105** 键，见 §12.2）：新增 `startupTimeoutSeconds`/`helper.enabled`/`helper.pollSeconds`/`helper.timeoutSeconds` + tooltip；10 个分组 `savesync.configuration.<section>`/`.button`/`.tooltip`；`savesync.configuration.section.savesync.common.toml`；更新 PCL 默认关闭等文案 |
| `src/test/java/dev/savesync/mod/**` | 新增 `GateTimingTest`(6)、`HelperLauncherTest`(8)、`HelperConflictTest`(11)、`PendingPushTest`(8)；更新 `SyncSettingsTest`(7)、`OpenPolicyTest`(6)（`HelperConflictTest`/`HelperLauncherTest` 为 T10 新增并随 T13/T14 扩充）→ mod 单测 9 类 63 项 |
| `test-logs/mod-h-runtime-harness/**`、`test-logs/mod-h-*.log` | 夹具：`RuntimeHarness`(33)、`T13HelperHarness`(47)、`T14Harness`(39)、`ShutdownBoundHarness`（20.7s 有界）、`Measure-Helper.ps1`（slim/default 内存实测）；日志见 §9 |

**未改动**：`SaveSyncClient`（T10–T14 未改；`ServerStoppedEvent` 仍服务器线程直调 `onWorldStopped`）、`WorldOpenFlowsMixin`、`TokenProvider`、`SaveSyncMod`、`savesync.mixins.json`、`neoforge.mods.toml`、`core/**`、`helper/**`（core/helper 由 core-h 改：`GitClient`/`PushBatcher`/`PushHelperMain` 等；取消修复期间 core-h 修改 `GitClient.java`、`PushBatcher.java`）。
**冻结与最终 jar**：src/main 于 13:49:18 冻结；**2026-12-30 14:07–14:08 解冻修复取消语义/宽限**（`HelperConflict.java`、`HelperConflictScreen.java`、`PendingPushScreen.java`）→ 18:02 复验 `compileJava` GREEN + mod 单测 63/63 PASS。候选 `5E9E1F12B609`（13:42:58）、`EC4F24BC74D8`（13:52:04）均早于取消修复，**不作最终交付**；最终 jar 由 builder-h 在 core-h 完成进程树清理+对账（G-04/对账不确定口径）后重建，SHA 以 builder-h 通知与 `docs/E2E-REPORT.md`/`docs/TEST-REPORT.md` 为准。**当前状态（18:10）：等待 core-h G-04 对账修复与新 jar；e2e 重测慢推取消；暂不发布。**

### 12.2 2026-12-30 T16 归档重开（Archive & Reopen，mod 侧）改动摘要

> 契约 `docs/ARCHIVE-REOPEN.md` v1（T15–T21）；mod 范围 `mod/**`、`client/**`、lang、`src/test/java/dev/savesync/mod/**`、`docs/MOD-NOTES.md`。**未改** `dev.savesync.archive/**`、helper/core、结构仓库/D/E 存档。**mod `src/main` 最后改动 20:46:41**；`compileJava` GREEN `test-logs/t16-compile-1.log` 20:49:15。

| 文件 | 改动 |
|---|---|
| `mod/SyncSettings.java` | 末尾追加 `archiveEnabled`、`archiveChunkTimeoutSeconds`（32 参）；常量 `DEFAULT/MIN/MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS`=1800/60/7200；越界回退 1800；`defaults()` 追加 `true,1800` |
| `mod/SaveSyncConfig.java` | 新键 `[archive].enabled=true`、`[archive].chunkTimeoutSeconds=1800`（60–7200）；`ARCHIVE_ENABLED`/`ARCHIVE_CHUNK_TIMEOUT_SECONDS` 字段；`[archive]` 分组 `.translation(LANG_PREFIX+"archive")` 与所有值 `.translation(...)`；`snapshot()` 追加两值；总键 **32** |
| `assets/savesync/lang/{zh_cn,en_us}.json` | 各 **105 键**（旧 98 + 7：`savesync.configuration.archive`、`.button`、`.tooltip`、`.enabled`、`.enabled.tooltip`、`.chunkTimeoutSeconds`、`.chunkTimeoutSeconds.tooltip`）；键集合一致（已用 `ConvertFrom-Json` 校验 105 键） |
| `mod/ArchiveConfirmTiming.java`（新） | 纯逻辑：`HOLD_MS=5000`、`startNanos/deadlineNanos/remainingMs/remainingSeconds/canContinue/buttonLabel/countdownLabel`（向上取整；从窗口创建起算） |
| `mod/ArchiveGatePolicy.java`（新） | 纯逻辑：`PrecheckOutcome{DISABLED,LEGACY_OR_EQUAL,MISMATCH}`、`isActivePhase/isActiveOp/shouldBlock`（非终态；与 enabled/autoPull 无关）、`shouldPrecheck(archiveEnabled, autoPullEnabled)`、`isMismatch`、`isLegacy`、`precheck(archiveEnabled, remoteSeq, localSeq, remoteSeqPresent)`、`phaseLabel/modeLabel/tagPreviewText` |
| `mod/ArchiveCommandPolicy.java`（新） | 纯逻辑：`Error` 9 种 + `check(...)`（DISABLED→NOT_IN_WORLD→NO_TARGET→TARGET_NOT_FOUND→TARGET_NOT_MANAGED→TARGET_IS_CURRENT_WORLD→ALREADY_ARCHIVING→ACTIVE_HELPER→UNFINISHED_JOURNAL）、`message(...)` 中文红字、`usage()` |
| `mod/ArchiveLauncher.java`（新） | worker argv 拼装（`ARCHIVE_JVM_ARGS` 轻量 `-Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`；**仅 Windows** `jvmArgs()` 追加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`（`WINDOWS_TLS_TRUSTSTORE_ARG`/`isWindows()`；位于 `-cp` 前；Linux/macOS 不加）；`--game-dir/--parent-pid/--timeout-seconds/--token-env/--token-file/--tray true/--workflow/--branch/--dispatch-ref/--allowed-remote*/--push-blocked-remote*/--allow-public-remote-sync`；测试 env 钩子 `SAVESYNC_ARCHIVE_{API_BASE,OWNER,REPO,PART_MIB,POLL_SECONDS,DISPATCH_REF}`；`buildCommand` 两重载、`launch` detach、`logFile`、`MAIN_CLASS/WORKFLOW_FILE/DEFAULT_DISPATCH_REF`） |
| `mod/SaveSyncRuntime.java` | 新增 `archiveOp(ScannedSave|Path)`、`archiveActive`、`archiveLocalSeq/archiveNextSeq/archiveTagPreview`、`archiveWorkerAlive/archiveWorkerLogFile/archiveActivityLabel`、`ensureArchiveWorker`、`startArchive/startAdopt`（`enqueueArchive/enqueueAdopt(..., settings.branch())` + ensureWorker；`ArchiveStartResult`/`EnsureWorkerResult`）；`start()` 启动扫描后若有 `ArchiveStore.listActive` → 自动 ensureWorker 续跑；启动补推/退出 autoPush/`startHelperForWorld` 遇活跃归档跳过；`archiveWorkerProcess` 诊断句柄 |
| `mod/SaveSyncCommands.java` | 注册 `/savesync archive <存档>` 与别名 `archive-reopen`（greedy 参数；worker 线程校验；错误红字；通过→反射 `ArchiveClientBridge.openConfirm`；`openArchiveConfirmOnClient`）；archive 方法/`ArchiveCommandPolicy`；帮助两行；`/savesync config` archive 行；`rejectIfBackgroundHelperBusy` 增活跃归档拒绝（pull/push/retry/init 共用） |
| `client/ArchiveConfirmScreen.java`（新） | 5s 倒计时（`ArchiveConfirmTiming`）；两阶段说明/目标名/seq/tag 预览/边界；`取消`/`继续（N 秒）`→`继续`；Esc/取消仅关闭；确认→`startArchive`；成功聊天 INFO+关闭；失败红字 ERROR 阶段（`重试`/`重试启动 worker`/`关闭`）+ERROR 聊天；`isPauseScreen=false` |
| `client/ArchiveBlockScreen.java`（新） | 活跃归档 op 最高优先 Block；标题 `该存档正在归档重开，不能进入`；唯一 `返回存档列表`；Esc/关闭同返回；不 startSync/openWorld |
| `client/ArchiveMismatchScreen.java`（新） | remoteSeq>localSeq 提示；`取消（返回存档列表）`/`强行覆盖本地并继续`（`startAdopt`）；已入队但 worker 失败→`重试启动 worker`；红字错误；Esc/关闭=取消；无 5s 倒计时 |
| `client/ArchiveCheckingScreen.java`（新） | 异步预检等待屏；`取消（返回存档列表）`/Esc → `onArchiveCheckingCancel`；启动 `startArchivePrecheck`（仅一次） |
| `client/ArchiveClientBridge.java`（新） | 客户端桥：`openConfirm(ScannedSave)` → `Minecraft.execute(() -> setScreen(new ArchiveConfirmScreen(save)))`（命令经反射调用，避免专用服务器加载客户端类） |
| `client/OpenGateCoordinator.java` | `tryIntercept` 新顺序：**⓪ 活跃 archive op→Block → ① journal CANCEL_PENDING → ② 活跃 helper → ③ 未完成 journal → ④ archive 预检（仅 `archive.enabled && autoPullEnabled()`）→ ⑤ 原门禁**；`startArchivePrecheck`（daemon 线程 `ArchiveRemote.read(repo,branch,tokenFileString)`）、`onArchivePrecheckResult`（迟到丢弃；失败→`openNormalSyncGate`；MISMATCH→Mismatch；否则原门禁）、`onArchiveCheckingCancel`、`onArchiveLeave`、`openNormalSyncGate`、`shortMsg`；`openNormalSyncGate` 清 `cancelled/deadline` 后创建 `SyncGateScreen`（原 20s/取消/确认流程不变） |
| `client/SaveSyncScreen.java` | 行内 `· 归档重开中（<phase>）`/`· 正在覆盖本地（<phase>）`；选中 hint 归档不可进入提示；`archiveBusy` 时手动按钮 `actionEnabled=false`；`guardAction` 活跃归档拒绝并提示；原有 helper/journal/世界打开禁用不变 |
| `src/test/java/dev/savesync/mod/Archive{ConfirmTiming,GatePolicy,CommandPolicy,Launcher}Test.java`（新） | 24 项纯逻辑单测（6/6/6/5）；更新 `SyncSettingsTest`（+archive 默认/范围/开关；8 项）、`HelperLauncherTest`（32 参）→ mod 单测 13 类 **87** 项 |
| `test-logs/mod-h-runtime-harness/T16ArchiveHarness.java`（新） | mod 侧 T16 集成夹具 49/49（见 §9.5）；`RuntimeHarness/T13HelperHarness/T14Harness/ShutdownBoundHarness` 构造器补 32 参（旧夹具仍可用于回归） |
| `docs/MOD-NOTES.md` | 顶部总述 + §4 `[archive]` 表/总键 32 + §5 命令 + §7.11 + §8.7–8.9 + §9.5 + §10.2 + §11.2 + 本节；lang 计数校准为 T14 后 98、T16 后 105；旧 §9.1 的“97 键”已纠正 |

**未改动（T16）**：`dev.savesync.archive/**`（core-h）、`core/**`、`helper/**`、`mixin/**`、`TokenProvider`、`SaveSyncClient`、`SaveSyncMod`、`savesync.mixins.json`、`neoforge.mods.toml`、`docs/*` 其它 owner 文件、Structure-1/E/D 存档。
**冻结与候选 jar**：mod `src/main` **最终冻结 21:05:08**（TLS 生产兼容：仅 Windows worker JVM 加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` + `Locale` import；`t16-compile-tls.log` 21:05:11 GREEN；此后仅 `src/test/java/dev/savesync/mod/**`、`test-logs/**`、`docs/MOD-NOTES.md`）；**不再改 main**（若有必须修复先发 lead+builder+test-h）。**新候选 `ACD654C073A1`（21:14:47 / 527719 B）**由 builder 用当前树重建（core-h 20:56:46 冻结 + mod 21:05:08 TLS；javap 确认 `WINDOWS_TLS_TRUSTSTORE_ARG`/`jvmArgs()`/`isWindows()` 与 `ArchiveWorkerMain` 均在包内）；此前 `617444C5`/`671F8746`/`EC4F24BC` 作废，最终以 builder 通知与 clean build 为准。**待办**：test-h 全量回归（含 mod 88 项；Archive 验收 22/22 PASS + jar 级 CLI PASS 见 `docs/ARCHIVE-TEST-REPORT.md`）、e2e-h 用新 jar 实机（真实 GitHub HTTPS 不再需 `JAVA_TOOL_OPTIONS`；确认窗 5s/Block/Mismatch/ADOPT/真实 worker+非 main 测试分支）、builder 最终 clean build/CI；官方 `gradlew test --tests "dev.savesync.mod.*"` 独立 JUnit **88/88** 已 PASS、T16 夹具 49/49，官方 XML 由全量覆盖。
