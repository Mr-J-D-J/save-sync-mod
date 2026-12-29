# SaveSync 安全、隐私与 token 说明（SECURITY）

> 受众：使用者与维护者。本文说明 SaveSync 的凭据处理、公开存档仓的隐私边界、静态审计项与**残余风险**。实现细节以代码为准（`TokenProvider.java`、`GitClient.java`、`SecretRedactor.java`、`Log.java`、`RemotePolicy.java`、`SaveSyncConfig.java`）；部署见 [DEPLOYMENT.md](DEPLOYMENT.md)，操作见 [USER-GUIDE.md](USER-GUIDE.md)。
>
> 最后更新：2026-12-29 20:05 +08:00。静态审计为**发布前在当次工作树/日志/最终 JAR 上执行**的结果；最终审计结论以 lead/发布者的最终审计记录为准。

## 目录

1. [一页结论](#一页结论)
2. [资产与信任边界](#资产与信任边界)
3. [公开存档仓：可见性、隐私与 GitHub 限制](#公开存档仓可见性隐私与-github-限制)
4. [Token 模型与最小权限](#token-模型与最小权限)
5. [Token 的存储位置与读取规则](#token-的存储位置与读取规则)
6. [Token 在运行时的流转与保护](#token-在运行时的流转与保护)
7. [威胁模型与缓解](#威胁模型与缓解)
8. [静态审计项与结果](#静态审计项与结果)
9. [残余风险与未验证项](#残余风险与未验证项)
10. [泄露/事故应急](#泄露事故应急)
11. [发布前安全检查清单](#发布前安全检查清单)

---

## 一页结论

- **存档仓 `Mr-J-D-J/Structure-1` 是公开的**（所有者明确要求）。存档内容、提交历史、旧版本 blob 对任何能访问该仓库的人可见；GitHub 的限制（单文件 100 MiB、单次 push 2 GB、建议 <1 GB、强烈建议 <5 GB、不宜超 10 GB）同样适用。**不要把现实隐私、口令、token 带进这个存档。**
- **Token 只应授权 `Structure-1` 一个仓库**：fine-grained PAT；日常同步要 `Contents: Read and write`（只拉取可用 `Contents: Read-only`）；`Administration` 仅初始化/管理仓库时需要；**不要授权给模组源码仓 `save-sync-mod`**（维护者用 SSH 推源码）。
- **模组运行时对 HTTPS 的 `fetch` 和 `push` 都要求 token**，即使 `Structure-1` 公开也**不会匿名访问**；公开仓的匿名读取只适用于模组之外的手工 `git clone/fetch`。
- **Token 不进**：`savesync-common.toml`（无此键）、remote URL、`.git/config`、argv、日志、聊天、配置界面、模组 JAR、公开包。只从环境变量 / JVM 系统属性 / 独立 token 文件读取，并在子进程环境里通过 `GIT_CONFIG_*` → `http.extraHeader` 注入 Git。
- **开发 token** `E:\save-sync-mod-secrets\github-token.txt`（93 B）只供开发/验收脚本静默读取；**不是模组默认路径**；绝不能进入 Git、日志、文档、截图或分发的包。
- **默认安全策略**：不确定就确认（CASE 2/4 默认 `NEEDS_CONFIRM`、零改动）；`overwrite_local`/`force_merge` 是显式危险配置；`--overwrite`/`--force` 视为用户明确授权；不自动 `git init`、不改 remote、不 force push、不删本地存档、不清理 stash。
- **公开仓的 token 一旦泄露，影响面仅限 Structure-1（若按最小权限配置）**；但公开仓的存档内容泄露无法撤回——已被 clone/fork/缓存的内容删不掉。

---

## 资产与信任边界

| 资产 | 说明 | 主要威胁 |
| --- | --- | --- |
| GitHub token | 对 `Structure-1` 的读写（或只读）凭据；开发 token 还有该仓 admin | 写入仓库/日志/截图/聊天；被同机其他进程读取；权限过大；泄露后被用于改写/删除存档仓 |
| 存档内容（隐私） | 世界数据、玩家名/UUID、坐标、聊天、偏好的 `serverconfig/` 等 | 公开仓导致任何人可见；历史/缓存/镜像保留旧内容；`serverconfig` 可能含 RCON/Web 密码、邮箱等 |
| 存档仓完整性 | `main` 历史（6 个导入提交 + 后续游玩提交） | 误推模组源码仓、force push、分叉、误覆盖本地未提交改动、恶意/错误提交 |
| 本地存档与 `.git` | 工作区、`.git`、`.sync-chunks/`、stash | 误删/误覆盖；磁盘/文件系统损坏；备份不足；**OVERWRITE_LOCAL 的不可撤销丢弃** |
| 本机 secrets 目录 | `E:\save-sync-mod-secrets\github-token.txt` 及脚本环境 | 被复制进仓库/日志；被其他本地用户或恶意软件读取；开发 token 的 admin 权限 |
| 模组 JAR 与构建产物 | 分发用 `savesync-0.1.0.jar` | 被篡改/供应链；从非可信来源下载 |
| 日志与证据 | `logs/savesync.log`、`latest.log`、`test-logs/`、`docs/logs/` | 误写 token/base64；路径/玩家信息/远端 URL 等元数据；崩溃转储 |

**信任边界**

- 模组运行在**单台客户端**上，信任本机操作系统、本机用户账户、JDK、Git 二进制、NeoForge/游戏本体及已安装的其它模组。
- 信任 `managedRemotes` 白名单所指向的仓库及其协作者：拉取下来的存档会被游戏加载；SaveSync 不执行存档仓里的脚本，但存档数据本身（数据包、命令方块、`serverconfig` 等）属于游戏层信任，不在模组防护范围。
- 不信任：任意未列入白名单的 remote（只展示、不操作）；带内嵌凭据的 URL（拒绝/判为不可用）；公开网络上的中间人（使用 HTTPS + GitHub；token 只注入 `https://` 主机）。

---

## 公开存档仓：可见性、隐私与 GitHub 限制

### 事实

- `https://github.com/Mr-J-D-J/Structure-1`：**public**、默认分支 `main`；`Verify-SaveRepo` 记录 GitHub API `private=False, visibility=public, default_branch=main`。用户明确要求公开该存档仓；本文不把它描述为私有/保密。
- 当前内容：`main = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`，6 个提交，**4,231 个文件 / 2,190,312,624 B（2,088.84 MiB）**；包含 `level.dat`、`region/`、`playerdata/`、`stats/`、`advancements/`、`data/`、`serverconfig/` 等存档内容；**不包含** `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`（禁传路径在 index/提交树/公开 clone 树中均为 0）。
- E 盘实验副本原 4,294 个文件未被改动；`voxy/`（46 文件 / 889,263,166 B）仅留在本地，未上传。

### 隐私风险（必须知悉）

1. **公开 = 任何人可浏览、克隆、下载归档**。世界里的玩家名、UUID、坐标、建筑、聊天记录/告示牌/书、进度、统计数据等都可能暴露；不要把这个存档当作私密空间。
2. **`serverconfig/` 等配置可能包含敏感信息**（例如 RCON 密码、Web 管理 token、服主邮箱、第三方模组配置里的 API key）。**本次导入没有做敏感内容审计**（没有逐文件扫描内容），因此无法保证仓库中不存在此类信息。公开前/公开后都应由服主检查 `serverconfig/` 及其他模组配置文件；如含密钥，应在写入存档前移除/改成本地不同步（注意：一旦提交进公开历史，密钥应立即轮换，而不是只删文件）。
3. **Git 历史不可撤回**：每个提交都保留旧版本 blob。即使以后删除文件或把仓库改为私有/删除，已经 clone、fork、缓存、被搜索引擎/存档服务收录的内容仍可能留存。对已推送的密钥应视为已泄露并轮换。
4. **提交元数据**：提交作者是占位身份 `SaveSync <savesync@localhost>`（导入脚本设置）；不会写入真实邮箱；但 commit 时间、消息、文件路径可见。
5. **仓库 `size` API 延迟**：验证时 GitHub API `size_kb=0`（异步统计未刷新），不代表空仓；是否有内容以 `ls-remote`/公开 clone 为准。不要把 API size 当作隐私/内容判断依据。
6. **不要**把 `voxy/` 等本地缓存或日志当成公开内容的一部分；它们被排除，但本地磁盘上仍存在，分享整个实例文件夹/截图时注意。

### GitHub 限制（官方文档口径）

| 限制 | 数值 | 对本项目的意义 |
| --- | --- | --- |
| 单文件硬上限 | **>100 MiB 拒绝推送** | 本模组把 ≥40 MiB 的非排除候选文件分片为 ≤20 MiB 块；当前最大 blob 16.19 MiB；若存档中出现 >100 MiB 且未被排除/分片的文件，推送会被 GitHub 拒绝（模组不会绕过） |
| 单次 push | **>2 GB 拒绝** | 模组按 ≤512 MiB/批推送；seeder 也 ≤512 MiB/批；远低于上限 |
| 仓库体积建议 | **建议 <1 GB；强烈建议 <5 GB；不宜 >10 GB** | 当前约 2.09 GiB 内容（Git 对象总量约 2.03 GiB+），已超过 1 GB 建议值；公开仓同样适用；历史随游玩增长，需持续关注 |
| 官方文档 | <https://docs.github.com/en/repositories/working-with-files/managing-large-files/about-large-files-on-github> | 以 GitHub 当前文档与账号状态为准 |

**缓解**：排除 `voxy/`（通常最大、可重建）、日志、锁、备份、临时文件；大文件分片；分批推送；不要上传整个实例/缓存；定期评估是否新开仓/归档旧历史（模组不做自动历史压缩/清理；重写已共享历史需全员重新 clone 且不得静默 force）。仓库长大后 clone/fetch 变慢属预期；GitHub 可能对超大仓发提醒/限制。

---

## Token 模型与最小权限

### 推荐：GitHub fine-grained personal access token（仅 Structure-1）

| 项 | 建议 |
| --- | --- |
| Token 类型 | Fine-grained personal access token（不是 classic `ghp_` 全权 token） |
| Resource owner | `Mr-J-D-J`（仓库所有者） |
| Repository access | Only select repositories → **仅 `Mr-J-D-J/Structure-1`** |
| Repository permissions | **Contents: Read and write**（日常同步/推送必需；`Metadata: Read-only` 自动附带）；**只拉取不推送的设备**：`Contents: Read-only` 即可 |
| Administration | **仅初始化/管理仓库时需要**（建仓、改默认分支、删探针分支等）。日常 pull/push **不需要**；普通玩家不要授予。本机开发 token 对 Structure-1 有 `admin=true`（验证时 API 返回），因此更要严格保护 |
| Account permissions | 不需要（不要给 email/等无关权限） |
| 有效期 | 设合理过期时间；到期前更新 token 文件/环境变量 |
| 授权范围 | **不要**把 `save-sync-mod`（模组源码仓）加入 Repository access；该仓由维护者 SSH 推送，玩家/模组运行时都不需要访问它 |

- **为什么只给 Structure-1**：最小权限 + 隔离。即使 token 泄露，也只能影响（公开的）存档仓，动不了模组源码仓或其他仓库。用户已把开发 token 的权限限定为仅 Structure-1；对模组仓已失效。
- **只读玩家**：只拉取不推送 → `Contents: Read-only`。但注意**模组运行时仍要求提供 token**（见下）；只读 token 下若 `autoPush=true`，退出后推送会 `AUTH_FAILED`（本地提交保留），所以只读设备建议 `autoPush=false`，或者只用于查看/备份，不参与轮流写。
- **公开仓的匿名**：`Structure-1` 公开，手工 `git clone https://github.com/Mr-J-D-J/Structure-1.git` 可匿名；但模组运行时对 HTTPS 的 fetch/push **一律要求 token**，不做匿名 fetch。需要拉取就放一个只读 token。
- **为什么不要用 classic token**：classic token 往往权限过宽（跨所有仓库）；fine-grained 才能精确限制到 Structure-1 + Contents。若只能用 classic，至少限定 `repo` 范围并接受影响面更大，且不要给 `admin:org`/`delete_repo` 等。

### 开发/验收脚本用的 token

- `E:\save-sync-mod-secrets\github-token.txt`：93 字节、单行、对 Structure-1 有效（验证时 `admin=true`、`push=true`）；**只由脚本**（`Import-SaveRepo.ps1`、`Verify-SaveRepo.ps1`、`auth-probe.ps1` 等）读入进程内存，再经子进程环境注入。
- 该路径 **不是**模组的默认值或回退路径；模组不会去读 `E:\save-sync-mod-secrets`，除非使用者显式把 `[git].tokenFile` 指过去。公开文档/分发包不应出现该路径作为默认；不要把该目录复制进仓库或分享。
- 脚本输出在写日志前脱敏（token 原文、base64、`AUTHORIZATION: basic …`、URL userinfo）；`test-logs/seed/verify.*` 有 `secret.not-in-remote-url-config-or-logs` 检查（通过）。
- 该开发 token 的 `admin=true` 是初始化/清理需要；**不应用于日常玩**；条件允许时轮换为更小权限或缩短有效期。

---

## Token 的存储位置与读取规则

### 读取顺序（`TokenProvider.resolve()`；找到第一个非空值即停止）

1. **环境变量**：名称由 `[git].tokenEnv` 决定，默认 `SAVESYNC_GITHUB_TOKEN`（给启动游戏的进程设置；`trim` 后非空即用）。
2. **JVM 系统属性**：`-Dsavesync.githubToken=…`（固定名 `TokenProvider.SYSTEM_PROPERTY`，可选调试入口；不是常规推荐方式）。
3. **token 文件**：`[git].tokenFile`，默认 `config/savesync-token.txt`（相对 `gameDir`；可绝对路径）。

解析顺序在 `TokenProviderTest` 中有单测（`envHasPriorityOverPropertyAndFile`、`propertyIsSecondThenFile`）。

### Token 文件格式与限制

- UTF-8 文本（**可带 BOM**，代码会去掉开头 `\uFEFF`）；取**第一条非空、非 `#` 注释行**并 `trim`；允许注释/空行/CRLF（`fileAllowsBomCommentsBlankLinesAndCrlf`）。
- 文件大小 **≤ 8 KiB**（`MAX_TOKEN_FILE_BYTES = 8192`）；超限忽略并 WARN。
- 第一行必须是“像 token 的单个值”：不含内部空白/控制字符、长度 ≤ 4096（`isPlausibleToken`）；否则忽略并 WARN。
- **不得位于任何存档目录/扫描根之内**（`protectedRoots`：扫描根与存档目录；`Path.startsWith` 前缀判定）；若在其中，**拒绝读取**并给出警告“token 文件位于存档目录/扫描根内，已拒绝读取（请把 token 放在存档目录之外）”。这样避免 token 随存档被提交/同步。
- 不存在/为空/只有注释/IO 错误：视为未配置（`AUTH_MISSING`）；`lastWarning` 与 `/savesync config` 只显示原因与路径，不回显内容。
- 建议：文件 ACL 仅当前 Windows 用户可读；不要放进 `saves/`、不要放进任何 Git 工作树、不要放进网盘同步目录/共享目录；不要用快捷方式/符号链接把它指向存档内（符号链接/重解析点未专门验证，见残余风险）。

### 绝对不要

- 写进 `savesync-common.toml`（**没有 token 值键**；`[git]` 只有 `tokenEnv`/`tokenFile`/`authUsername` 等名称/路径键）；
- 写进 remote URL（`https://user:token@github.com/…`）——带 userinfo 的 URL 会被拒绝/判为不可用；用 `git remote -v` 确认 `origin` 只有 `https://github.com/Mr-J-D-J/Structure-1.git`；
- 写进 `.git/config`、提交、存档仓、模组源码仓、issue、聊天栏、截图、直播、公开文档；
- 通过命令行参数传给脚本（会被进程列表/历史记录看到）；不要用 `-Dsavesync.githubToken` 做常规方式（JVM 参数在进程列表可见）；
- 把 token 文件放进 `saves/`、`test-logs/`、仓库工作树或公开包。

---

## Token 在运行时的流转与保护

```text
[环境变量 SAVESYNC_GITHUB_TOKEN] ─┐
[JVM 属性 savesync.githubToken]  ─┼─→ TokenProvider.resolve() ─→ Resolved(token, source, location)
[config/savesync-token.txt]      ─┘        （不打印；toString 掩码 ***）
                                              │
                                              ▼ get()（只给 core 的 tokenSupplier；每次网络命令取一次）
                         GitClient.buildEnvironment(network=true)
                           ├─ 仅当实际 fetch/push URL 含 https:// 时注入
                           ├─ 取 token；空/占位符 → AUTH_MISSING（不发起网络请求）
                           ├─ Base64(authUsername + ":" + token)
                           ├─ Log.registerSecret(token); Log.registerSecret(basic)
                           └─ 子进程环境：
                                GIT_TERMINAL_PROMPT=0
                                GCM_INTERACTIVE=never
                                GIT_ASKPASS=""        （不让 git 弹窗/问凭据管理器）
                                LC_ALL=C
                                GIT_OPTIONAL_LOCKS=0  （禁止只读命令顺手刷新 index）
                                GIT_CONFIG_COUNT=N
                                GIT_CONFIG_KEY_i   = http.https://<host>/.extraHeader
                                GIT_CONFIG_VALUE_i = AUTHORIZATION: basic <base64(user:token)>
                                              │
                                              ▼
                         git 子进程（argv 里没有 token；不改 remote；不写 .git/config）
```

**要点**

- **只对 `https://` 远程注入**；本地路径/`file://` 测试 bare 不需要 token；`http://`（明文）不注入 token（不建议使用；以 `https` 为准）。SSH remote 不走 token 注入（需自行配置 SSH；未验证；推荐 HTTPS + token）。
- **token 只在构造联网子进程环境时取一次**；不缓存到静态字段/不写盘；不进入 argv、不进入返回 DTO/`SyncResult.message`/`SyncException`/`toString()`。
- **缺 token/占位符**（`looksLikePlaceholder`）→ `AUTH_MISSING`，不发网络请求；**不匿名 fetch**（即使公开仓）。
- **脱敏**：`Log.registerSecret(token)` 与 `Log.registerSecret(basic)` 登记秘密；`Log.sanitize`/`SecretRedactor` 在写日志、聊天、错误消息前遮盖 token 原文、base64、`AUTHORIZATION: basic …`、`GIT_CONFIG_VALUE_0=…`、`ghp_…`/`github_pat_…` 等模式；`TokenProvider.Resolved.toString()` 固定 `token=***`；`describeSource()` 只返回来源（环境变量名/系统属性名/文件路径）与“已配置/未配置”，不返回值；`/savesync config` 只显示 `token 状态：…`。
- **配置界面**：没有 token 值输入框/键；只读显示 token 来源。`SyncSettings`/`SaveSyncConfig` 无 token 值字段。
- **模组 JAR**：不包含 token、secrets 目录或环境转储；构建自 `src/`，`.gitignore` 拦截 `secrets/`、`*token*.txt`、`.env`、`*.pem`、`*.key` 等。
- **`authUsername`**：默认 `x-access-token`；GitHub fine-grained token 可用任意非空用户名。它不是秘密。
- **仓库侧**：`Structure-1` 的 `origin` 仅 `https://github.com/Mr-J-D-J/Structure-1.git`（无 `@`/token）；seeder 验证 `local.origin-url-token-free`、`secret.not-in-remote-url-config-or-logs` 通过。模组源码仓的 Git 访问由维护者用 SSH（本机开发环境）；不涉及本模组运行时的存档 token。

---

## 威胁模型与缓解

| # | 威胁 | 缓解（已实现/已验证） | 残余风险 |
| --- | --- | --- | --- |
| T1 | token 被写进仓库/日志/聊天/截图/配置 | 无 TOML 键；不进 argv/`.git/config`/JAR；`Resolved.toString` 掩码；脱敏器；`describeSource` 无值；TokenProviderTest 8 项（含 `resolvedToStringAndDescribeSourceNeverContainToken`）；全仓扫描无 token 模式；`.gitignore` 拦截 | 用户手动粘贴/截图；崩溃转储/heap dump、调试器/恶意软件读取内存；同机其他进程读取环境变量；第三方日志/崩溃报告工具 |
| T2 | token 文件被本地其他用户/恶意软件读取 | 支持放在 `config/savesync-token.txt`（在存档/扫描根外）；建议 ACL；文档强调不入库、不共享 | 文件是明文；同用户进程/管理员/恶意软件可读；未实现 DPAPI/系统凭据库加密；备份/网盘可能复制它 |
| T3 | token 文件误放进 `saves/` 随存档被提交/同步 | `TokenProvider` 拒绝读取位于存档/扫描根内的 token 文件；`protectedRoots` 测试 `tokenFileInsideProtectedRootIsRefused` | 若用户把 token 文件放在**未被扫描**的目录但仍被 Git 跟踪/手动提交，模组不会阻止（它只保护读取）；重解析点/符号链接未专门验证 |
| T4 | token 泄露后被用于超出存档仓的范围 | fine-grained 仅授权 `Structure-1`；开发 token 对模组仓已失效；模组仓走 SSH；文档建议不要授权源码仓 | 开发 token 对 Structure-1 有 `admin=true`（可管理该仓）；若泄露可被用于改写/删除公开存档仓；需立即撤销/轮换 |
| T5 | 把存档误推送到模组源码仓（known-public） | `RemotePolicy`：known-public 仅 `save-sync-mod`；`allowPublicRemoteSync=false` 时即使进白名单也 `PUSH_BLOCKED_PUBLIC_REPO`；allowlist 要求 fetch+push 都命中；`pushBlockedRemotes` 永远优先 | 用户显式把开关打开并把源码仓加入 allowlist 时会放行（有意为之，文档警告）；未被白名单/禁写覆盖的其他公开仓不拦（“公开”本身不是禁写条件） |
| T6 | 误覆盖/丢弃本地未提交存档改动 | 默认 `confirm`：CASE 2/4 → `NEEDS_CONFIRM` 零改动；`OVERWRITE_LOCAL` 需界面二次确认或显式 `--overwrite`/`--force`；`FORCE_MERGE` 冲突保留 stash 不丢；`DIVERGED` 拒绝自动处理；世界内禁写；`session.lock` 占用拒绝 | 用户显式选择覆盖/危险配置（`overwrite_local`、`force_merge`）时的丢失是设计行为；无自动备份/回收站；`OVERWRITE_LOCAL` 不可撤销；`git clean -fd` 会删未跟踪但非 ignored 的文件 |
| T7 | 世界打开期间写存档导致损坏/冲突 | 门禁在打开前完成拉取；`worldActive` + `session.lock` 双重守卫；世界内命令拒绝当前存档写；只读命令 `GIT_OPTIONAL_LOCKS=0` 不刷新 index | 其它进程/手动 `git` 命令不受模组控制；强制退出/崩溃不触发 autoPush；外部工具可能同时写 |
| T8 | 远端被他人推进/分叉导致覆盖 | 不 force push；`NON_FAST_FORWARD` 报错；`DIVERGED` 拒绝；`AHEAD` 只补推不 reset | 单写者靠群聊约定，无分布式锁；用户可能手工 `push --force`；公开仓任何人可 fork（不影响上游） |
| T9 | 公开仓泄露存档隐私/密钥 | 公开是所有者明确决定；文档反复告知；排除 `voxy/`、日志、锁、备份；导入只含候选存档文件 | **公开即公开**：玩家数据/聊天/坐标可见；`serverconfig/` 可能含 RCON/Web 密码、邮箱等（**未做内容审计**）；Git 历史旧 blob、fork、缓存、搜索引擎无法撤回；不能仅删文件补救 |
| T10 | 刷爆 GitHub 限制/仓库不可用 | 40 MiB 分片（≤20 MiB/块）、512 MiB/1500 文件分批、排除 voxy、`fetch`/`push` 超时；seeder 空间守卫 | 仓库已约 2.09 GiB（超过 1 GB 建议）；历史持续增长；仍可能触发单文件 100 MiB（未分片的 >100 MiB 文件）、单次 push 2 GB（调大批次）或仓库体积上限；GitHub 可能限速/提醒 |
| T11 | 中间人/明文泄露 token | 仅向 `https://` 主机注入 `Authorization` header；GitHub HTTPS；不使用 `http://`；remote 禁止内嵌凭据 | 本机代理/自定义 CA/被篡改的 Git 或 JDK 可截获；未对代理行为做专项验证；不会把 token 发给非 https 主机 |
| T12 | 供应链/构建篡改 | 源码与构建在版本库内可审计；`docs/logs/build-release.log` 记录 SHA-256；CI 工作流 | JAR 从非官方来源下载/被替换；构建机被入侵；依赖/插件（NeoForge 等）漏洞；本仓库未做依赖漏洞扫描（未验证） |
| T13 | 恶意/错误仓库内容被拉取 | 只操作 allowlist 内的仓库；不自动 `git init`/改 remote；不执行存档内脚本（SaveSync 自身） | 白名单仓库被协作者/攻击者写入恶意存档数据（数据包/命令方块/配置）由游戏加载；请只白名单信任的人；`DIVERGED`/分叉内容不会自动合并，但 `FAST_FORWARD` 会拉取远端新提交 |
| T14 | 日志/证据泄露元数据 | 日志只写路径/哈希/大小/远端 URL（脱敏）；不写 token；`test-logs/` 由脚本脱敏 | 路径含用户名/中文存档名、远端 URL、玩家名可能出现；分享日志前自查；公开仓/issue 勿贴原始日志；崩溃报告可能含环境信息 |

---

## 静态审计项与结果

> 审计时间：2026-12-29 19:40–20:00 +08:00；对象为当前工作树（含未提交文件）与 `test-logs/`。**最终发布前应由 lead/发布者按其清单复核**；本节记录**当次**结果，不替代最终审计。

### A. 工作树与日志的密钥模式扫描

| 检查 | 方法 | 结果 |
| --- | --- | --- |
| token 原文/常见前缀出现在工作树或日志 | 递归扫描 `E:\JavaProjects\save-sync-mod` 下除 `.git/`、`build/`、`.gradle/` 外、<20 MB 的 421 个文件，模式：`github_pat_[A-Za-z0-9_]{30,}`、`ghp_…`、`gho_…`、`ghs_…`、`AUTHORIZATION: basic <base64>`、`GIT_CONFIG_VALUE_0=<base64>`（**只输出命中计数/文件名，不打印匹配值**） | **0 命中**（含 `test-logs/seed/`、`test-logs/e2e/`、`test-logs/acceptance/`、`docs/`） |
| 工作树里存在明文 token 文件 | 按文件名 `*token*` 搜索（排除 `.git/`、`build/`、`.gradle/`） | 只有 `TokenProvider*.java`、`BatchingAndTokenCoreTest.java`、`TokenProviderTest.java` 与编译产物 `.class`；**没有** `savesync-token.txt`/`github-token.txt` 等明文文件 |
| `-test` 实例日志含 token | 扫描 `-test\logs\` 39 个日志文件（<30 MB）同样模式 | **0 命中** |
| `-test` 实例的 `savesync-common.toml` 含 token 值 | 读取检查是否匹配 token 模式 | 否（配置只有 tokenEnv/tokenFile 等键） |
| 已跟踪基线（`git grep HEAD`）含 token 模式 | `git grep -I -n -E <模式> HEAD` | **0 命中** |
| `.git/config`、remote URL 含 token | seeder `Verify-SaveRepo`：`local.origin-url-token-free`、`local.origin-exact`、`secret.not-in-remote-url-config-or-logs` | **PASS**（`origin` 仅 `https://github.com/Mr-J-D-J/Structure-1.git`；token/base64 未出现在 remote URL、`.git/config`、`test-logs/seed/**`） |
| token 文件存在性/大小（不读内容） | `Test-Path` / `Length` | 存在，**93 字节**（仅长度；未读取/未打印内容） |

> 说明：模式扫描不能证明“绝对没有 token”——自定义格式 token、被变形/截断的 base64、记忆中的值等未必命中；本机开发 token 的值从未在本次审计中读取或输出。

### B. 代码级静态审计

| 项 | 位置 | 结果 |
| --- | --- | --- |
| 无硬编码 token / 占位真实值 | `src/main/java/**`、`resources/**` | 未发现 token 字面量；`TokenProvider` 不硬编码；`looksLikePlaceholder` 拒绝占位符；测试使用假 token（`test-token…`） |
| JAR 内容审计 | **最终 JAR** `build/libs/savesync-0.1.0.jar`：19:56:11 构建，**253,149 B**，SHA-256 `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`（以 `build-release.log`/`E2E-REPORT.md` 为准）；另审计 19:27 候选（251,830 B，`F0667B…`）结果相同 | 94 个条目（**79 个 `.class`** + 目录/元数据/资源：`META-INF/MANIFEST.MF`、`META-INF/neoforge.mods.toml`、`savesync.mixins.json`、`assets/savesync/lang/{en_us,zh_cn}.json` 等）；与 `build-release.log` 记录一致；无 token/secret/config 类配置文件条目；对 `.class/.json/.toml/.properties/.txt/.xml` 扫描 token/`AUTHORIZATION: basic` 模式 **0 命中**；未读取/未包含 secrets 目录；**最终 JAR 尚未实机复测** |
| 配置无 token 值键 | `SaveSyncConfig.java`、`SyncSettings.java`、`zh_cn.json`/`en_us.json` | 只有 `tokenEnv`（变量名）、`tokenFile`（路径）、`authUsername`；无 token 值键/输入框 |
| token 解析优先级/边界 | `TokenProvider.java` | env → system property → file；≤8 KiB；BOM/注释/CRLF；inside protected roots 拒绝；`Resolved.toString` 掩码；`describeSource` 只来源；异常不外泄值 |
| 子进程注入不落盘 | `GitClient.buildEnvironment` | 仅 https host 注入 `GIT_CONFIG_*` → `http.https://<host>/.extraHeader`；`GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`GIT_ASKPASS=""`、`GIT_OPTIONAL_LOCKS=0`；token 不进 argv/remote/`.git/config` |
| 日志/消息脱敏 | `Log.java`、`SecretRedactor.java`、`SaveSyncCommands.safe`、`SaveSyncRuntime.safe` | `registerSecret(token/basic)`；`sanitize` 遮盖 token/base64/`AUTHORIZATION: basic`/`GIT_CONFIG_VALUE_0`/`ghp_`/`github_pat_`/URL userinfo；错误 stderr 截断+脱敏；`Resolved.toString` 掩码 |
| 单元测试 | `test-logs/mod-unit-test.log` | **28/28 PASSED**（OpenPolicy 5、SaveSelector 5、ScanRoots 5、SyncSettings 6、TokenProvider 7），其中 `TokenProviderTest` 7 项：`resolvedToStringAndDescribeSourceNeverContainToken`、`nothingConfiguredYieldsEmptyWithoutLeaking`、`oversizedMissingEmptyAndMalformedFilesAreRejected`、`propertyIsSecondThenFile`、`envHasPriorityOverPropertyAndFile`、`fileAllowsBomCommentsBlankLinesAndCrlf`、`tokenFileInsideProtectedRootIsRefused` |
| 危险默认值 | `SyncSettings.defaults()`、`SaveSyncConfig` | `sameCommit=confirm`、`behind=confirm`、`allowPublicRemoteSync=false`、`pushBlockedRemotes=[]`、`managedRemotes=[Structure-1]`；无破坏性默认 |
| 白名单/known-public | `RemotePolicy.java` | 仅 https/https 归一 + SCP 风格；userinfo 含冒号（内嵌密码/token）判不可用；`KNOWN_PUBLIC_REPOS` 仅 `save-sync-mod`；`allowPublicRemoteSync=false` 时 known-public 加入禁写；`pushBlockedRemotes` 永远禁写；`classify` 拒绝 `PUSH_BLOCKED_PUBLIC_REPO`（`ScanAllowlistAcceptanceTest` A-02/A-03 等通过） |
| 排除规则 | `ManagedExcludes.java`（`voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db`；保护 `.sync-chunks/`）；`extraPatterns` 只追加 | 排除不可删；`voxy/` 大文件不分片（C-01 通过）；`git ls-files` 无等价禁传路径（导入验证 0） |
| 危险操作确认 | `OpenPolicy`、`SyncGateScreen`、`SaveSyncScreen`、`SyncEngine`/`SyncService` | CASE 2/4 默认 `NEEDS_CONFIRM` 零改动；`OVERWRITE_LOCAL` 二次确认；`FORCE_MERGE` 冲突保留 stash；`DIVERGED` 拒绝；世界内禁写；离线跳过仅 `DIVERGED_REFUSED` + fetch 阶段错误码 (`FETCH_FAILED/AUTH_MISSING/AUTH_FAILED/GIT_NOT_FOUND/GIT_TIMEOUT`)；离线会话退出不自动 push |
| 脚本脱敏 | `Import-SaveRepo.ps1`、`Verify-SaveRepo.ps1`、`auth-probe.ps1` | token 只从文件读入内存、只经 env 给子进程；输出统一脱敏；不 echo；不写 argv；临时分支探针需批准且删除；`Verify` 断言 seed 日志/配置无 token/base64 |
| GitHub API `size=0` | `SAVE-REPO-IMPORT.md` §7.4 | 记录为统计索引延迟，不解读为空仓；以 clone/树/提交为准 |
| 公开可见性口径 | 本文、README.zh-CN、USER-GUIDE、DEPLOYMENT、SAVE-REPO-IMPORT | 统一为“Structure-1 公开（用户要求）；known-public 仅模组源码仓”；不写“存档仓私有/必须私有/禁止公开 Structure-1” |
| 过时口径 | 见 §9“已知过时表述” | 部分设计/计划文档与测试代码中仍有旧“私有仓”措辞与旧数值（已列清单交 lead；不构成密钥/功能风险） |

### C. 运行时证据（有日志）

| 项 | 结果 | 证据 |
| --- | --- | --- |
| 全量测试 | `run-full-195008.log`：**75/75 PASS**（acceptance 28 + core 17 + mod 28 + smoke 2；0 fail/skip；`BUILD SUCCESSFUL`）；含 TokenProvider/安全/状态机/分片/排除/扫描白名单 | `test-logs/run-full-195008.log`、`test-logs/run-b3-193757.log` |
| 运行时 harness（模组集成层，无 Minecraft 客户端） | **33/33 断言 PASS**（autoPull 开关、跟踪/未跟踪退出 autoPush、离线跳过不推送、非受管忽略、autoPush=false、enabled=false） | `test-logs/mod-h-runtime-harness.log` |
| E2E（本地 bare，无 token） | 未读取/未使用真实 token；离线占位账号 | `test-logs/e2e/`、`scripts/e2e/Launch-TestInstance.ps1` |
| 真实 HTTPS + token 写入 `Structure-1`（脚本侧） | seeder 6 批真实 push 成功；probe 分支推送/删除；verify 确认 token 不泄漏 | `test-logs/seed/{import.log,probe.log,verify.*}`、`SAVE-REPO-IMPORT.md` |
| 模组运行时真实 HTTPS + token | **未验证**（E2E 用本地 bare） | — |
| 公开仓 | `private=False visibility=public`、`default_branch=main`、仅 `main` 分支、4231 文件/2,088.84 MiB、禁传 0 | `test-logs/seed/verify.*` |

---

## 残余风险与未验证项

**安全相关残余风险**

1. **公开存档不可撤回**：任何 clone/fork/缓存/搜索收录都无法撤回；存档中可能已有玩家隐私或 `serverconfig` 中的敏感配置（**未做敏感内容审计**）；如需撤下只能删除仓库并通知协作者。
2. **开发 token 权限较大**：对 Structure-1 有 `admin=true`（验证时）；虽仅限该仓，但泄露后可被用于改写/删除该公开仓。应严格保护并及时轮换；不要用于日常游玩或分享。
3. **token 明文存储**：环境变量/系统属性/token 文件均为明文；没有使用 Windows Credential Manager/DPAPI 加密。同机同用户进程/管理员/恶意软件可读；环境变量被子进程继承；`-Dsavesync.githubToken` 会出现在进程命令行（不推荐）。
4. **token 文件保护仅限路径前缀**：`protectedRoots` 用规范化绝对路径前缀判断；未对符号链接/重解析点/大小写/UNC/挂载点做专项对抗验证（Windows 上 `Path.startsWith` 通常大小写不敏感，但未测试）；token 文件若放在扫描根之外的被跟踪目录仍可能被用户手动提交。
5. **HTTP（明文）远程**：不建议；token 只注入 https；`http://` 远程行为未作为支持路径验证；中间人/代理环境下的安全性依赖系统 HTTPS 与 Git 配置（代理行为未验证）。
6. **SSH 远程**：模组不注入 SSH 凭据；E2E/导入均用 HTTPS（或本地路径）；SSH 认证路径未验证。
7. **恶意本机环境/第三方模组/被篡改的 Git 或 JDK**：可读取 token、篡改存档或日志；超出模组防护范围。
8. **依赖与供应链**：未做依赖漏洞扫描/签名验证；JAR 分发完整性依赖发布渠道与 SHA-256 记录。
9. **日志元数据**：路径、远端 URL、玩家名/存档名可能进入 `logs/savesync.log`、`latest.log`、`test-logs/`；分享前自查。
10. **分叉/强制推送**：模组不 force push，但用户可以手工 `git push --force` 覆盖共享 `main`；协作约定与备份仍必要。
11. **世界内并发**：外部手工 git 命令或其它模组写入不受模组控制；`worldActive`/`session.lock` 只保护模组自身流程。
12. **GitHub 限制/配额**：仓库已约 2.09 GiB（超过 1 GB 建议）；持续增长；未实测上限触发行为；`size` API 延迟导致外部监控可能不准。

**未验证项（安全相关）**

- 模组运行时经真实 GitHub HTTPS（带 token）的 fetch/push；真实 token 只由 seeder/probe 验证。
- 8 项属于“未验证/待复测”的整体验收边界见 [README.zh-CN.md#已知未验证项](../README.zh-CN.md#已知未验证项) 与 [E2E-REPORT.md](E2E-REPORT.md)。
- 锁屏/断网/强退的真实客户端行为尚未完整 E2E（B/C/D BLOCKED/ PARTIAL）。
- D 原始存档适配未执行（适配前不涉及 D 的安全状态变化）。
- 最终 JAR（19:56 构建，SHA-256 `FE21ACD6…`，253,149 B）已按当前产物审计（94 条目、无配置文件类条目、token 模式 0 命中）；若之后再次重建产生新 SHA-256，需对新产物重跑本项；本审计不验证构建可复现性或签名。

**已知过时表述（不构成密钥风险；已列给 lead 处理；本文不复制旧说法）**

- `docs/ARCHITECTURE.md`、`docs/CONTRACT.md`、`docs/EVENT-TIMING.md` 个别历史段落仍有“私有存档仓/请先建私有仓库/私有 Structure-1 测试仓”等旧措辞与 `64,762,129 B` 旧数值。
- `docs/TEST-PLAN.md` 的 F-01/末尾“token 不存在 / 真实 GitHub 认证 BLOCKED”为早期状态，已过时（现 token 已到位、导入完成）。
- `src/test/java/dev/savesync/acceptance/ScanAllowlistAcceptanceTest.java` 的 DisplayName/断言消息里有“私有仓”字样（测试代码，行为为公开仓策略，仅文案过时）；`README.md` 已由 builder-h 按公开仓口径修正。
- 以 [README.zh-CN.md](../README.zh-CN.md)、本文与三份最终报告为准。

---

## 泄露/事故应急

**如果 token 可能泄露（贴到聊天/issue、进入提交、日志外传、文件被复制）：**

1. **立即到 GitHub → Settings → Developer settings → Fine-grained tokens 撤销（Revoke/Delete）该 token**（或在仓库 Settings 中撤销授权）；泄露的 token 视为已失效。若曾在公开渠道出现，GitHub secret scanning 可能已自动撤销——仍要手动确认并换新。
2. 生成**新** token（仍只授权 `Structure-1`、`Contents: Read and write` 或只读；不再需要 admin 就不要给）。
3. 更新本机 token 文件（`config/savesync-token.txt`）或环境变量；若多台设备共用同一个 token，全部更新（或给每台设备单独 token，便于单独撤销）。
4. 检查是否有异常提交/分支：`git -C <save> fetch origin`、`git log --oneline --all`、GitHub 仓库活动/审计（若有 admin token）；`git ls-remote --heads origin` 确认只有 `main`；如有异常提交/force push，先与协作者沟通再处理（不要静默 force 回滚公开历史）。
5. 若 token 被写进了仓库文件/提交：**必须先撤销/轮换**，再清理文件并提交删除（历史里的旧值仍视为已泄露）；若已推到公开仓/被 clone，清理历史也不能挽回，撤销是唯一有效动作。
6. 检查模组日志/配置/`.git/config` 是否含 token：应无；若发现（例如用户手工写进 TOML/remote URL），立即移除并轮换。

**如果公开仓出现不该公开的隐私/密钥：**

1. 涉及**密钥/口令**的（例如 `serverconfig` 里的 RCON 密码、Web token、API key）：立即在对应系统**轮换/更换**这些凭据（视为已泄露）；仅删除文件不够。
2. 决定是否把仓库改为私有/删除：注意已 clone/fork/缓存的内容不会消失；公开仓的“改为私有”不会撤回已获取的内容。与所有协作者沟通，必要时删除仓库并另建。
3. 不要把删除当作补救的唯一手段；保留必要证据，评估影响范围（谁 clone 过、是否被 fork、是否被镜像/搜索收录）。
4. 用户已明确选择公开仓；隐私事件的处理以用户/所有者决定为准。

**如果本地存档损坏/被误覆盖：**

- 立即停止让我/其他进程/游戏继续写该目录；保留现场（不要 `git reset`/不要再提交）。
- 用备份（适配前的 before 备份、E 副本、远端 `main` 历史、`git stash`）恢复；`OVERWRITE_LOCAL` 丢弃的未提交改动没有自动备份，只能靠事先备份/文件恢复工具。
- `FORCE_MERGE` 冲突时改动在 `git stash` 里；不要 `stash drop`。

---

## 发布前安全检查清单

> 供 lead/发布者最终审计使用；✅/结果以最终审计记录为准（本文件在交付时记录当时结果）。

- [ ] `git status`/`git diff` 检查：没有 token、secrets 目录、`savesync-token.txt`、`.env`、`*.pem`、`*.key` 或环境转储进入待提交文件。
- [ ] 待提交内容中无 `github_pat_…`/`ghp_…`/`Authorization: basic …`/`GIT_CONFIG_VALUE_0=…`（用"计数/文件名"扫描，不打印命中值）。
- [ ] `docs/logs/build-release.log` 记录最终 JAR 的 SHA-256；可分发的 JAR 不包含 token/scripts/test-logs。
- [ ] `.gitignore` 仍覆盖 `secrets/`、`*token*.txt`、`*.env`、`*.pem`、`*.key` 等；`E:\save-sync-mod-secrets` 不在仓库内。
- [ ] `README.zh-CN.md`、`docs/USER-GUIDE.md`、`docs/DEPLOYMENT.md`、`docs/SECURITY.md`、`README.md` 的公开仓/token/init/数值口径一致；无“存档仓私有/必须私有/禁止公开 Structure-1”。
- [ ] 测试与验证状态如实：未把 BLOCKED/PARTIAL/待验证写成 PASS；未宣称“全量 2.8 GB 已上传”；未把 API `size=0` 当作空仓/已上传依据。
- [ ] 开发 token 权限/是否轮换已与用户确认；模组源码仓未被该 token 授权；源码仓推送走 SSH。
- [ ] D 原始存档未在未确认时被触碰；正式实例未启用（除非已获批准并按 DEPLOYMENT §7/§8 执行）。
- [ ] 最终审计结论与残余风险由 lead/发布者在报告中签署。

---

相关文档：[README.zh-CN.md](../README.zh-CN.md) · [USER-GUIDE.md](USER-GUIDE.md) · [DEPLOYMENT.md](DEPLOYMENT.md) · [SAVE-REPO-IMPORT.md](SAVE-REPO-IMPORT.md) · [E2E-REPORT.md](E2E-REPORT.md) · [TEST-REPORT.md](TEST-REPORT.md) · [MOD-NOTES.md](MOD-NOTES.md)
