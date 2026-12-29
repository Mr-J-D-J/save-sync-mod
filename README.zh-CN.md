# SaveSync（中文说明）

**Minecraft 1.21.1 + NeoForge 21.1.268（Java 21）的存档 Git 自动同步模组。**
模组 ID `savesync`，当前版本 `0.1.0`。几个朋友轮流玩同一个存档：**打开受管世界前自动拉取**，**退出世界后自动提交并推送**；没有 `.git` 或远端不在白名单里的存档**只展示、绝不修改**。

- 模组源码仓（公开）：<https://github.com/Mr-J-D-J/save-sync-mod>
- 默认存档仓（**公开**，所有者明确要求）：<https://github.com/Mr-J-D-J/Structure-1>

> **存档仓是公开的。** 放进 `Structure-1` 的世界内容（方块、建筑、玩家数据、聊天/告示牌等）对任何能访问该仓库的人可见，GitHub 的单文件/单次推送/仓库体积限制同样适用。不要把现实中的隐私或敏感信息带进这个公开存档。
>
> 只有**模组源码仓** `Mr-J-D-J/save-sync-mod` 属于 SaveSync 的 *known-public*（默认禁写）保护名单；公开的 `Structure-1` 因为**显式列入白名单**而受管，可以正常 pull/push。详见[配置](#配置)与[docs/SECURITY.md](docs/SECURITY.md)。

- [English README](README.md)（由构建/发布维护者更新）
- 用户手册：[docs/USER-GUIDE.md](docs/USER-GUIDE.md) · 部署与适配：[docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · 安全与隐私：[docs/SECURITY.md](docs/SECURITY.md)

---

## 目录

1. [这是什么](#这是什么)
2. [当前状态与验证边界](#当前状态与验证边界)
3. [工作原理](#工作原理)
4. [环境要求与安装](#环境要求与安装)
5. [第一次同步（快速开始）](#第一次同步快速开始)
6. [配置](#配置)
7. [Token 放在哪里、需要什么权限](#token-放在哪里需要什么权限)
8. [游戏内界面与命令](#游戏内界面与命令)
9. [状态机：打开世界时会发生什么](#状态机打开世界时会发生什么)
10. [大文件分片、排除规则与分批推送](#大文件分片排除规则与分批推送)
11. [故障排查](#故障排查)
12. [限制、风险与已知边界](#限制风险与已知边界)
13. [已知未验证项](#已知未验证项)
14. [从源码构建（开发者）](#从源码构建开发者)
15. [文档与证据索引](#文档与证据索引)
16. [许可证](#许可证)

---

## 这是什么

SaveSync 把「共享存档」当成一个普通的 Git 仓库来同步：

- **打开世界之前**：SaveSync 在客户端拦下 `WorldOpenFlows.openWorld`（`HEAD` 注入的 Mixin 门禁），先 `fetch`，再根据本地/远端状态做安全快进或弹确认；**世界尚未打开**，可随时取消。
- **世界打开期间**：不执行任何 Git 写操作（不 commit、不 push、不 reset、不改 `.git/index`）。
- **退出世界之后**：等集成服务器完全停止（`ServerStoppedEvent`：存档已保存、`session.lock` 已释放），再 `commit` + 分批 `push`。失败时**本地提交保留**，可 `/savesync retry` 或下次启动自动补推。
- **只碰受管存档**：扫描所有存档（当前实例、其他 PCL2 版本、可选的额外根目录），但只有「有 `.git` 且 `origin` 命中白名单」的存档才受管。**不自动 `git init`，也不把未受管世界自动纳入同步。**

### 功能一览

| 功能 | 说明 |
| --- | --- |
| 只读扫描 + 分类 | 当前实例 `saves/`、其他版本 `versions/*/saves`、额外 `extraSaveRoots`；每个存档归为：受管 / 未受管（远程不匹配）/ 公开·禁写仓库 / 未接管（无 `.git`）/ 探测失败 |
| 白名单（allowlist） | `[remotes].managedRemotes`，默认 `["https://github.com/Mr-J-D-J/Structure-1.git"]`；`origin` 的 **fetch 与 push URL 都要命中**才受管。HTTPS / SSH / scp 风格 / 大小写等写法会归一为同一身份 |
| known-public 禁写保护 | 仅 `Mr-J-D-J/save-sync-mod`（模组源码仓）；`allowPublicRemoteSync=false`（默认）时即使写进白名单也拒绝写入；`Structure-1` 不在该名单 |
| 安全状态机 | 干净且最新→不动；落后且干净→`merge --ff-only`；有本地未提交改动→默认弹确认、**绝不静默覆盖**；本地领先→补推遗留提交；历史分叉→拒绝自动 reset 并报错 |
| 正确的生命周期时机 | 打开前门禁拉取；退出集成服务器完全停止后推送；世界打开期间禁写；世界内访问当前存档的 pull/push/retry/init 一律拒绝 |
| 大文件分片 | 非排除文件 **≥ 40 MiB** 时按内容寻址切成 **≤ 20 MiB** 的块存入 `.sync-chunks/objects/`，并写 `.sync-chunks/manifests/*.json`；另一台设备自动还原并校验 SHA-256。原始大文件留在本地、不进 Git |
| 彻底排除 voxy 等 | `voxy/`、`session.lock`、`logs/`、`crash-reports/`、`*.tmp`、`*.log`、`*.bak`、`level.dat_old`、`.DS_Store`、`Thumbs.db` 永远不进新提交；**`voxy/` 内部的大文件连分片都不上传** |
| 分批推送 | 每批最多 **512 MiB / 1500 个文件**（`git add → commit → push` 逐批）；push 失败保留本地提交可 retry；**绝不 force push** |
| 非交互认证 | token 只从环境变量 / JVM 系统属性 / 独立 token 文件读取；只经子进程环境（`GIT_CONFIG_*` → `http.extraHeader`）注入 Git，不进 argv、`.git/config`、日志、聊天或模组 JAR；`GIT_TERMINAL_PROMPT=0` 不弹授权窗 |
| 游戏内操作 | `/savesync` 命令、标题界面与暂停菜单按钮、存档管理与同步门禁界面、Mods → SaveSync → Config 配置界面 |

---

## 当前状态与验证边界

> 最后更新：2026-12-29 20:05 +08:00。**最终验证状态一律以
> [docs/TEST-REPORT.md](docs/TEST-REPORT.md)、[docs/E2E-REPORT.md](docs/E2E-REPORT.md)、[docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) 和最终 jar 记录为准**；本节只做摘要，数字/结论可能随解锁复测和最终构建更新。

| 项目 | 当前状态（截至上述时间） | 证据 |
| --- | --- | --- |
| 同步核心 / 模组 / 界面 / 命令实现 | 已实现并编译打包；**最终 jar**：`build/libs/savesync-0.1.0.jar`（19:56:11 构建，253,149 B，SHA-256 `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`，94 个条目；以 `docs/logs/build-release.log` 记录为准）；**尚未实机复测** | `src/`、`docs/logs/build-release.log`、[docs/E2E-REPORT.md](docs/E2E-REPORT.md) |
| 模组源码仓交付（最终 main 提交） | `main = 20001ec`（`docs: record GitHub Actions CI run #6 success and Linux test scope in build-release.log`；代码/构建/测试提交链 `b8cb227` → `bc02983` → `6e29ccf` → `e015662` → `b6238c9` → `28c271d` → `2661d88` → `20001ec`，后 4 个仅测试/文档/CI 修复）；**最终 jar** `FE21ACD6…`（253,149 B，94 条目 / 79 `.class`）；全量 **13 suites / 75 tests / 75 passed / 0 failed / 0 skipped**；`gradlew clean build --no-build-cache` **BUILD SUCCESSFUL in 4m 23s**，JAR 与启用缓存的 clean build 字节一致。CI run #6（head `2661d88`）与 #7（head `20001ec`）均 SUCCESS；E2E 解锁复测结果将另行记录 | `git log`、`docs/logs/build-release.log`、[docs/TEST-REPORT.md](docs/TEST-REPORT.md) |
| 单元测试（OpenPolicy / SaveSelector / ScanRoots / SyncSettings / TokenProvider） | **PASS**（28 项；全量 75/75 的一部分） | `test-logs/mod-unit-test.log`、`test-logs/run-full-195008.log` |
| 验收与全量测试（acceptance 28 + core 17 + mod 28 + smoke 2） | **PASS**：最终全量 `run-full-195008.log` **75/75，0 failed/skipped**（`BUILD SUCCESSFUL`）；组成：A 扫描/白名单 7、B 状态机 16、C 大文件分片 3、D 排除 2（acceptance 28）+ core 17 + mod 28 + Smoke 2。历史：旧批次 `run-b2-193445` 的 5 项失败含 1 项真实产品缺陷（D-05 历史误跟踪清理时 autoPush 暂存失败，已由 core-h 修复并复测）及其它夹具/并发干扰；另修复 `extraExcludeRules` 未拒绝 `.sync-chunks` 受保护路径的缺陷；修复后 `run-b3-193757` 验收重跑 21/21 PASS | `test-logs/run-full-195008.log`、`test-logs/run-b3-193757.log`、`test-logs/acceptance/testh-final-195008/cases/`、[docs/TEST-REPORT.md](docs/TEST-REPORT.md) |
| 运行时 harness（autoPull 开关、跟踪/未跟踪退出、离线跳过、非受管忽略、autoPush=false、enabled=false） | **PASS**（33/33 断言） | `test-logs/mod-h-runtime-harness.log` |
| 真实客户端 E2E · A：打开受管世界前自动拉取 | **PASS**（**候选 jar** `2FD8EE8E`，19:23 构建；fetch 19:27:56 → `FAST_FORWARDED` 19:27:57 → 门禁放行 19:27:58 → 世界加载 19:28:09；本地 HEAD=远端 `edc35cf`，marker 到达）。**最终 jar `FE21ACD6…` 尚未实机复测** | [docs/E2E-REPORT.md](docs/E2E-REPORT.md)、`test-logs/e2e/runs/e2e-sync-01/` |
| 真实客户端 E2E · B：退出世界后 autoPush；C：非受管世界不被拦截/操作；D：命令与 Mods 配置界面 | **待验证 / BLOCKED**：用户锁屏，B 已进世界待退出，C 仅完成扫描与未触碰证据（PARTIAL），D 未开始；解锁后用最终 jar 复测 | [docs/E2E-REPORT.md](docs/E2E-REPORT.md) |
| `Structure-1` 首次导入（E 盘实验副本） | **导入已完成**：seeder 6/6 批全部推送，`main = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`；4231 个候选文件 / 2,190,312,624 B（2,088.84 MiB）；最大 blob 16.19 MiB；禁传路径 0；远端 `main` = 本地 HEAD；仓库 `public`、默认分支 `main`、仅 `main` 分支 | [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md)、`test-logs/seed/state.json`、`test-logs/seed/verify.*` |
| 真实 HTTPS + token 写入 `Structure-1` | 由 seeder 的临时 probe 分支推送/删除与 6 批全量导入证明（**不是**模组运行时 E2E）；E2E 的自动拉取/推送用本地 bare remote、不带 token | `test-logs/seed/probe.log`、`test-logs/seed/import.log`、`test-logs/seed/verify.log` |
| 模组运行时经真实 GitHub HTTPS 完成 fetch/push | **未验证**（待验证/待复测）；真实 HTTPS token 写入只由脚本与探针证明 | [docs/E2E-REPORT.md](docs/E2E-REPORT.md) |
| D 盘原始存档适配 | **未执行**：待用户最终确认后按 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) 的计划执行 | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) |

**不要把这些结论混为一谈**：导入完成 ≠ 全部实机 E2E 通过；脚本用 token 推送成功 ≠ 模组运行时已经端到端验证过真实 GitHub；E2E 的 A 通过用的是候选 jar `2FD8EE8E`，不等于最终 jar `FE21ACD6…`（含后续提示/布局修复）已复测。

---

## 工作原理

### 1. 扫描与分类（只读）

每次扫描只读探测各个存档（绝不修改未受管存档）：

| 分类 | 判定 | SaveSync 会做什么 |
| --- | --- | --- |
| **受管**（MANAGED） | 有 `.git`；`origin` 的 fetch 与 push URL 都命中 `managedRemotes`；不在 `pushBlockedRemotes`；不是 known-public（或已显式开启 `allowPublicRemoteSync`） | 允许自动/手动 pull、push、retry、init |
| **未受管 · 远程不在 allowlist** | 有 `.git`，但 `origin` 缺失、fetch/push URL 不在白名单、或带内嵌凭据 | **只展示，不修改** |
| **公开/禁写仓库** | 命中 `pushBlockedRemotes`，或 known-public 且 `allowPublicRemoteSync=false` | **只展示，不修改**（拒绝写入） |
| **未接管 · 无 `.git`** | 目录存在但没有 `.git` | **只展示，不修改**；不会自动 `git init`，也不会被自动纳入 |
| **探测失败** | 有疑似 `.git` 但 git 不可用/损坏/URL 非法等 | 只展示原因 |

> ⚠️ **未受管世界不会被自动纳入同步。** 如果存档没有 `.git`，请先手工 `git init`/`git clone` 并把 `origin` 配成白名单里的仓库；只有**已经受管**的仓库才能用 `/savesync init` 做排除清理/首次基线。

### 2. 自动时机

| 时机 | 触发 | 行为 |
| --- | --- | --- |
| 启动后 | 客户端 `FMLCommonSetupEvent` 后后台扫描 | 刷新扫描快照；对状态为 `AHEAD`（有未推遗留提交）的受管存档尝试自动补推（`autoPush=true` 且 `enabled=true`） |
| **打开受管世界前** | 客户端 Mixin 拦截 `WorldOpenFlows.openWorld`（HEAD） | 进入门禁界面：`fetch` → 判定状态 → 安全快进 / 弹确认 / 报错。**未受管世界直接放行**，不弹门禁。`autoPull=false` 或 `enabled=false` 时不拦门禁 |
| 世界打开期间 | — | 不执行任何 Git 写；对当前存档的 pull/push/retry/init 一律拒绝（只读 `status`/`scan`/`list`/`config` 可用） |
| **退出世界后** | `ServerStoppedEvent`（集成服务器完全停止、存档保存、`session.lock` 释放） | `autoPush=true` 且 `enabled=true` 时后台 `autoPush`；若本次是「离线跳过进入」的会话则**不自动推送**；非受管存档忽略 |
| 退出游戏时 | JVM shutdown hook | 最多等后台任务 20 秒（+1.5 秒收尾）；超时中断但**本地提交保留**，下次启动/手动 retry 补推 |
| 手动 | `/savesync pull|push|retry|init`、界面按钮 | 仅受管；世界内对当前存档拒绝；默认同样不静默覆盖 |

> 自动推送依赖**正常退出世界**（“保存并退回到标题屏幕”或正常退出游戏）。**强制结束进程/崩溃**不会触发 `ServerStoppedEvent`；未提交的工作区改动仍在本地，下次正常退出世界时会提交推送，或手动 `/savesync push`。

### 3. 同步状态（prompt CASE 编号）

状态名与 prompt 4.2 的 CASE 编号对应如下（代码/日志只用语义名）：

| 状态 | 条件 | 默认（`confirm` 策略）结果 |
| --- | --- | --- |
| `UP_TO_DATE_CLEAN`（CASE 1） | 本地 = 远端，工作区干净 | `NO_OP`，直接进入 |
| `UP_TO_DATE_DIRTY`（CASE 2） | 本地 = 远端，但工作区有未提交改动 | `NEEDS_CONFIRM`：零改动，弹确认；可选保留本地 / 覆盖本地（危险，二次确认） |
| `BEHIND_CLEAN`（CASE 3） | 本地落后，工作区干净 | `FAST_FORWARDED`：`merge --ff-only origin/main`，再按远端 manifest 还原大文件 |
| `BEHIND_DIRTY`（CASE 4） | 本地落后，且有本地改动（不等于历史提交） | `NEEDS_CONFIRM`：零改动，弹确认；可选**强制合并**（stash → reset → pop，保留本地改动；冲突则保留 stash 并停止）、**覆盖本地**（丢弃未提交改动；危险，二次确认）、**保留本地并进入**（不拉取） |
| `HISTORY_MATCH` | 本地落后，工作区恰好等于本地历史某个旧提交的树 | 默认 `KEPT_LOCAL`（warning 提示后允许进入，不做破坏动作；自动流程不弹确认） |
| `AHEAD` | 本地领先远端（有未推送提交，可能同时有未提交改动） | 尝试补推遗留提交：成功 `AHEAD_PUSHED`，失败 `AHEAD_PENDING` 但允许进入（warning）；**永不 reset/丢弃本地提交** |
| `DIVERGED` | 本地与远端各有新提交（分叉） | `DIVERGED_REFUSED`：零改动，拒绝自动处理；可显式「仍要进入（不同步；本次退出后不自动推送）」或手动处理 |
| `ERROR` | 探测/操作失败（如 `FETCH_FAILED`、`AUTH_MISSING`、`AUTH_FAILED`、`GIT_NOT_FOUND`、`GIT_TIMEOUT`） | 阻止自动进入；仅 fetch/认证阶段错误（上述白名单）或分叉时，门禁提供「仍要进入（不同步；本次退出后不自动推送）」；其余错误（`STASH_*`、`RESTORE_FAILED`、`CHUNK_FAILED`、`EXCLUDES_FAILED` 等）不提供离线进入 |

- **「强制合并」**（仅 `BEHIND_DIRTY`/`HISTORY_MATCH` 且显式选择时）：`stash push --include-untracked` → `reset --hard origin/main` → `stash pop`。**冲突时返回 `STASH_CONFLICT`，stash 保留、不丢弃、不进入世界**；需要手动 `git stash list` / `git stash pop` 处理。
- **「覆盖本地」**是唯一允许丢弃本地未提交改动的路径，必须由用户在界面二次确认（按钮「覆盖本地（丢弃未提交改动，危险）」→ 再确认「确认覆盖（丢弃本地改动）」）或显式命令 `--overwrite` / `--force` 触发。
- 详细操作步骤与各分支的“我该怎么办”见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md)。

---

## 环境要求与安装

### 环境要求

| 项 | 要求 |
| --- | --- |
| Minecraft | **1.21.1** |
| NeoForge | **21.1.268**（Java 21） |
| Java | **21**（游戏运行环境；从源码构建需要 JDK 21） |
| Git | `PATH` 上有 Git 2.x（核心当前固定调用 `PATH` 中的 `git`；`[git].gitExecutable` 是保留键，暂不生效） |
| 存档仓 | 已存在的 Git 存档仓（默认 `https://github.com/Mr-J-D-J/Structure-1.git`，分支 `main`），或你自己加入白名单的其它存档仓 |
| Token | 运行模组访问 HTTPS 仓库**必须**配置 token（见[下一节](#token-放在哪里需要什么权限)）；只拉取可给 Structure-1 的 `Contents: Read-only`，要推送给 `Contents: Read and write`。手工 `git clone` 公开仓可匿名，但**模组不会匿名访问 HTTPS** |

### 安装步骤

1. 取得模组 JAR（`savesync-0.1.0.jar`）：从 `build/libs/`（构建记录与 SHA-256 见 `docs/logs/build-release.log`）或发布页。**不要**把源码仓克隆进 `mods/`。
2. 关闭游戏，把 `savesync-0.1.0.jar` 放进目标实例的 `mods/` 目录（例如 PCL 的 `versions/<版本>/mods/`）。
3. 启动一次游戏。SaveSync 会生成 `<游戏目录>/config/savesync-common.toml`（`<游戏目录>` 即 `gameDir`：PCL 版本隔离下是 `versions/<版本>/`，里面也有 `saves/`、`mods/`、`logs/`）。NeoForge 首次可能记录 `Configuration file ... is not correct. Correcting` 并重写为带完整注释的模板，这是格式规范化，不是错误。
4. **准备 token**（见下一节；推荐 `config/savesync-token.txt` 或环境变量 `SAVESYNC_GITHUB_TOKEN`）。
5. 确认游戏进程的 `PATH` 能找到 `git`（在命令行执行 `git --version`；从快捷方式/PCL 启动时继承系统 PATH）。
6. 确认目标存档是**受管**的：
   - 默认 `managedRemotes` 已包含 `https://github.com/Mr-J-D-J/Structure-1.git`；
   - 存档目录有 `.git`，且 `git -C "<存档目录>" remote -v` 的 fetch 与 push URL 都是 `https://github.com/Mr-J-D-J/Structure-1.git`（SSH 写法亦可归一，但运行时认证只对 HTTPS 注入 token，**推荐用默认 HTTPS**）；
   - 游戏内 `/savesync list` 能看到它显示为「受管」；或看 `logs/savesync.log` 的 `启动扫描完成：… 受管 N …`。
7. 在游戏标题界面左下角应出现「SaveSync 存档同步」按钮；进入存档列表点击「玩」时，受管世界会先经过同步门禁。

> **新设备/新朋友第一次拿到存档**：用普通 Git 把公开存档仓克隆到该实例的 `saves/` 下（例如 `git clone https://github.com/Mr-J-D-J/Structure-1.git "saves/联机"`；公开仓可匿名克隆）。克隆出的目录自带 `.git`、`origin` 就是默认白名单里的 URL，于是受管；首次打开世界时门禁会校验/拉取最新，缺失的大文件从 `.sync-chunks/` 还原。`voxy/` 不在仓库里，由 voxy 模组在本地重新生成（可重建、不影响存档核心）。详见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#首次在新设备上拿到存档)。

> **当前本机状态（2026-12-29）**：E 盘实验副本 `E:\save-sync-save-copy\联机` 已完成初始化与首次导入；D 盘原始存档 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` **尚未适配**，在用户最终确认前不会改动；`-test` 实例（`…\versions\1.21.1-NeoForge_21.1.268-test`）用于实机验证。适配计划与验证方法见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)。

---

## 第一次同步（快速开始）

前提：存档已受管（有 `.git` 且 `origin` 在 `managedRemotes`），已在 `mods/` 放入 JAR，token 已配置。以下操作均在一个已适配的实例（如 E 盘实验副本所在实例）中进行：

1. 启动游戏，等标题界面左下角的「SaveSync 存档同步」按钮出现（说明模组已加载、`enabled=true`、`ui.showTitleScreenButton=true`）。
2. 打开存档列表，点击存档的「玩」。若是**受管**存档，会先出现「SaveSync · 同步存档」门禁界面：
   - 正常：显示“正在同步存档…”，自动 `fetch` 并快进/无操作后进入世界；
   - 若本地有未提交改动（CASE 2 / CASE 4）：弹出「检测到本地存档有未提交改动」确认界面，**不会静默覆盖**。按提示选择「强制合并（保留本地改动）」「覆盖本地（丢弃未提交改动，危险）」「保留本地并进入」或「取消并返回存档列表」。详见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#门禁确认界面的三种选择)。
   - 若拉取失败/分叉：显示错误界面，可「重试同步」「返回存档列表」；只有分叉或 fetch/认证阶段错误时才有「仍要进入（不同步，不推荐；本次不自动推送）」。
3. 正常游玩。**世界打开期间 SaveSync 不会做 Git 写操作**；不要同时手动对这个存档执行 `git` 写命令。
4. 退出世界（暂停菜单 →「保存并退回到标题屏幕」，或正常退出游戏）。等集成服务器完全停止后，SaveSync 自动 `commit` + 分批 `push`。
   - 退回标题界面时聊天栏不显示（玩家不在世界内），**结果写入 `<游戏目录>/logs/savesync.log`**：成功看 `推送：成功（新提交 N 个，推送批次 …）`，失败看 `推送：失败（…）` 与“本地提交已保留”。
   - 也可以重新进入世界后执行 `/savesync status` 查看“最近操作”；或退出游戏时等进程结束（shutdown hook 最多等 20 秒）。
5. **确认本次推送成功后再让别人接手**（单写者约定，见[限制](#限制风险与已知边界)）。失败时按[故障排查](#故障排查)处理。

---

## 配置

配置文件：`<游戏目录>/config/savesync-common.toml`（NeoForge `ModConfig.Type.COMMON`）。
游戏内入口：**Mods → SaveSync → Config**（NeoForge `ConfigurationScreen`；显示中文标签与 tooltip，只读展示 token 来源，**不显示 token 内容**）。
该文件**不包含任何 token 值键**；不要手工把 token 塞进 TOML、remote URL 或存档仓。键名/注释以 `src/main/java/dev/savesync/mod/SaveSyncConfig.java` 生成的文件为准。修改后**新的同步操作**会重新读取配置（无需重启；正在进行的操作不变）。

### 全部配置键（26 个）与默认值

| 键（TOML 节） | 默认值 | 含义 |
| --- | --- | --- |
| `[general].enabled` | `true` | 总开关。`false` 时关闭自动拉取/自动推送、不拦世界打开门禁、隐藏标题/暂停菜单入口；**手动 `/savesync` 命令仍可显式执行** |
| `[general].autoPull` | `true` | 打开受管世界前自动 `fetch` + 安全拉取（世界尚未打开时执行） |
| `[general].autoPush` | `true` | 退出受管世界、集成服务器完全停止且 `session.lock` 释放后自动 `commit` + `push` |
| `[general].notifyInChat` | `true` | 聊天栏提示同步进度与结果（同时写日志；`ERROR` 始终提示；标题界面无玩家时只写日志） |
| `[remotes].branch` | `"main"` | 同步分支（`origin/<branch>`） |
| `[remotes].managedRemotes` | `["https://github.com/Mr-J-D-J/Structure-1.git"]` | 受管白名单（allowlist）。**fetch 与 push URL 均命中**才受管；可追加其他存档仓（公开或私有均可）；HTTPS/SSH/`ssh://`/`git://`/大小写等写法归一；本地 bare 测试可写绝对路径或 `file:///…`；非法条目忽略并告警 |
| `[remotes].pushBlockedRemotes` | `[]` | 额外禁写名单：即使 `allowPublicRemoteSync=true` 也**永远拒绝写入**（优先于 allowlist） |
| `[scan].includeGameSaves` | `true` | 扫描当前实例 `<gameDir>/saves` |
| `[scan].includePclVersionSaves` | `true` | 扫描 PCL2 同级 `versions/*/saves` 以及 `<gameDir>/versions/*/saves`（当 `gameDir` 在 `versions/<版本>` 下） |
| `[scan].extraSaveRoots` | `[]` | 额外存档根目录（每个条目是直接包含存档文件夹的 `saves` 目录；相对路径相对 `gameDir`） |
| `[dirty].sameCommit` | `"confirm"` | CASE 2（本地=远端但脏）自动策略：`confirm` / `keep_local` / `overwrite_local`（危险） |
| `[dirty].behind` | `"confirm"` | CASE 4（本地落后且脏）自动策略：`confirm` / `keep_local` / `force_merge`（危险）/ `overwrite_local`（危险） |
| `[git].authUsername` | `"x-access-token"` | HTTP Basic 用户名；GitHub fine-grained token 可填任意非空值 |
| `[git].tokenEnv` | `"SAVESYNC_GITHUB_TOKEN"` | token 环境变量名（优先于其它来源） |
| `[git].tokenFile` | `"config/savesync-token.txt"` | 独立 token 文件路径（相对 `gameDir` 或绝对路径）；**必须位于所有存档/扫描根之外**，否则拒绝读取 |
| `[git].gitExecutable` | `"git"` | **保留键**：当前 core 固定使用 `PATH` 中的 `git`，此值暂不生效 |
| `[git].fetchTimeoutSeconds` | `300` | `fetch` 超时（秒），范围 30–3600 |
| `[git].pushTimeoutSeconds` | `1800` | 单批 `push` 超时（秒），范围 60–7200 |
| `[storage].largeFileThresholdMiB` | `40` | 大文件分片阈值（MiB）：`>=` 此值且未被排除的文件分片上传，范围 1–4096 |
| `[storage].chunkSizeMiB` | `20` | 单块上限（MiB），应小于分片阈值，范围 1–1024 |
| `[storage].pushBatchMiB` | `512` | 单批 `commit`+`push` 的字节上限（MiB），远低于 GitHub 2 GiB 单次 push 限制，范围 1–4096 |
| `[storage].pushBatchMaxFiles` | `1500` | 单批 `commit`+`push` 的文件数上限，范围 1–1,000,000 |
| `[exclude].extraPatterns` | `[]` | 在内建排除规则之上追加的 gitignore 风格模式；**不能删除内建规则**；不要排除 `.sync-chunks/` |
| `[ui].showTitleScreenButton` | `true` | 标题界面左下角「SaveSync 存档同步」按钮 |
| `[ui].showPauseMenuButton` | `true` | 暂停菜单「SaveSync」按钮（世界打开时只能查看状态） |
| `[security].allowPublicRemoteSync` | `false` | **只控制 known-public 名单**（目前仅模组源码仓 `save-sync-mod`）：`false` 时拒绝向它写入；`true` 才按普通 allowlist 仓库处理。**不影响** allowlist 中的公开存档仓 `Structure-1`；`pushBlockedRemotes` 中的仓库永远禁写 |

> **`allowPublicRemoteSync` 的准确语义**：它不是“允许公开仓”的开关。`Structure-1` 虽然是公开仓，但它是默认 allowlist 里的**存档仓**，不受该开关限制；该开关只针对 *known-public* 的**模组源码仓** `Mr-J-D-J/save-sync-mod`（防误把源码仓当存档仓推送）。请保持默认 `false`。

### 默认配置示例

下面是**默认值**的显式写法（首次启动时 NeoForge 会生成带完整注释的等价文件；**不要把 token 写进这个文件**）：

```toml
[general]
    enabled = true
    autoPull = true
    autoPush = true
    notifyInChat = true

[remotes]
    branch = "main"
    managedRemotes = ["https://github.com/Mr-J-D-J/Structure-1.git"]
    pushBlockedRemotes = []

[scan]
    includeGameSaves = true
    includePclVersionSaves = true
    extraSaveRoots = []

[dirty]
    sameCommit = "confirm"
    behind = "confirm"

[git]
    authUsername = "x-access-token"
    tokenEnv = "SAVESYNC_GITHUB_TOKEN"
    tokenFile = "config/savesync-token.txt"
    gitExecutable = "git"
    fetchTimeoutSeconds = 300
    pushTimeoutSeconds = 1800

[storage]
    largeFileThresholdMiB = 40
    chunkSizeMiB = 20
    pushBatchMiB = 512
    pushBatchMaxFiles = 1500

[exclude]
    extraPatterns = []

[ui]
    showTitleScreenButton = true
    showPauseMenuButton = true

[security]
    allowPublicRemoteSync = false
```

**如果要用自己的存档仓**：把它的 URL 加入 `[remotes].managedRemotes`（默认的 Structure-1 可以保留或移除），把存档的 `origin` 指向它并保证 fetch/push URL 都命中。仓库可以是公开或私有；注意：模组对**所有 HTTPS** 远程都要求 token；`http://` 不建议使用（token 只注入 https；不建议明文）；SSH 远程不走 token 注入（需自行配置 SSH key/agent 且 core 不注入认证；Windows 上默认 SSH 需自行测试，未验证）。本地路径/`file://` 测试 bare 不需要 token。

---

## Token 放在哪里、需要什么权限

### 读取顺序（`TokenProvider`，找到第一个非空值即停止）

| 优先级 | 来源 | 说明 |
| --- | --- | --- |
| 1 | **环境变量**（名称由 `[git].tokenEnv` 决定，默认 `SAVESYNC_GITHUB_TOKEN`） | 给**启动游戏的进程**设置；例如在启动脚本/系统环境变量里设 |
| 2 | **JVM 系统属性** `savesync.githubToken` | 可选调试入口（`-Dsavesync.githubToken=…`，不是常规推荐方式；不要写进共享启动脚本/仓库） |
| 3 | **token 文件**（`[git].tokenFile`，默认 `config/savesync-token.txt`，相对 `gameDir`；可改为绝对路径） | 推荐给普通玩家：放在 `<游戏目录>/config/savesync-token.txt`，与 `savesync-common.toml` 同目录 |

**token 文件规则**：UTF-8（可带 BOM）；取**第一条非空、非 `#` 注释行**并 trim；文件 ≤ 8 KiB；不能含内部空白/控制字符；**若文件位于任何存档目录或扫描根之内会被拒绝读取**（防止 token 随存档被提交/同步）；不要把它放进 `saves/`，不要纳入任何 Git 仓库；建议限制文件 ACL 为当前 Windows 用户可读。文件不存在/为空/超限时视为未配置，`/savesync config` 会显示“未配置（已检查 …）”及原因（不回显内容）。

**不要把 token 写进**：`savesync-common.toml`（没有这个键）、remote URL（`https://user:token@…` 会被拒绝/视为不可用）、存档仓、模组源码仓、聊天栏、issue、截图、日志。`/savesync config`、门禁/管理界面和日志只显示**来源**（环境变量名 / 系统属性名 / token 文件路径）与是否已配置，不显示 token 值。

### 需要什么权限

- 推荐使用 **GitHub fine-grained personal access token**，**只授权 `Mr-J-D-J/Structure-1` 一个仓库**（Resource owner 选仓库所有者，Repository access 选 Only select repositories → `Structure-1`）。
- **Repository permissions**：
  - 要推送（模组正常运行必需）：**Contents: Read and write**（`Metadata: Read-only` 会自动带上）。
  - 只拉取、不推送的玩家：**Contents: Read-only** 即可（模组运行时仍必须提供某个 token，见下）。
  - **Administration**：仅当你让脚本初始化/管理仓库（建仓、改默认分支、删探针分支等）时才需要；日常同步不需要。开发环境里的 seeder/verify 脚本在需要时使用了带管理权限的同仓 token；普通玩家无需 Administration。
- **不要**把 token 授权给模组源码仓 `save-sync-mod`（用户已把 token 限定为仅 Structure-1）；模组源码仓由维护者通过 SSH 推送，普通玩家不需要也不应该拥有它。
- **公开仓与匿名**：`Structure-1` 公开，因此**手工** `git clone https://github.com/Mr-J-D-J/Structure-1.git` 可以匿名；但 **SaveSync 模组运行时对所有 HTTPS `fetch`/`push` 都要求 token**（`GitClient.buildEnvironment` 在缺少 token/占位符时直接返回 `AUTH_MISSING`，不会匿名联网）。所以：普通玩家即使只拉取，也要在模组里放一个只读 token。
- token 只在**子进程环境**里通过 `GIT_CONFIG_COUNT` / `GIT_CONFIG_KEY_0` / `GIT_CONFIG_VALUE_0`（`http.https://<host>/.extraHeader = AUTHORIZATION: basic …`）注入 Git，并配合 `GIT_TERMINAL_PROMPT=0`、`GCM_INTERACTIVE=never`、`GIT_ASKPASS=""`；不进入 argv、`.git/config`、日志或 JAR。
- **不要**在公开聊天、issue、截图、直播里贴出 token；一旦泄露立即到 GitHub 撤销/轮换，并更新本地 token 文件。
- **开发环境说明**：本机 `E:\save-sync-mod-secrets\github-token.txt`（93 字节，可能带 BOM；权限仅 Structure-1）只供 `scripts/e2e/Launch-TestInstance.ps1`、`scripts/save-repo-seed/*.ps1`、`scripts/acceptance/auth-probe.ps1` 等**开发/验收脚本**静默读取并注入子进程；它**不是**模组的默认路径，模组不会去读那里（除非你显式把 `[git].tokenFile` 指过去）。该文件绝不能进入仓库、日志、文档或公开包。

更多安全设计与残余风险见 [docs/SECURITY.md](docs/SECURITY.md)。

---

## 游戏内界面与命令

### 界面入口

| 入口 | 位置 | 行为 |
| --- | --- | --- |
| 标题界面按钮 | 左下角「SaveSync 存档同步」（`ui.showTitleScreenButton`） | 打开「SaveSync 存档同步」界面：扫描所有存档、查看分类与 remote、对所选受管存档执行拉取/推送/重试/初始化 |
| 暂停菜单按钮 | 左下角「SaveSync」（`ui.showPauseMenuButton`） | 打开同一界面；世界打开时**当前存档**的拉取/推送/重试/初始化按钮被禁用并提示先退出世界；其它存档仍可操作 |
| 同步门禁界面 | 打开受管世界时自动出现（标题 `SaveSync · 同步存档`） | 「正在同步存档…」→ 自动进入 / 确认界面 / 错误界面；按钮与行为见上表与 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#门禁确认界面的三种选择) |
| 配置界面 | 主菜单 **Mods → SaveSync → Config** | NeoForge 配置界面，列出全部键与中文 tooltip；不显示 token 值 |

**存档管理界面**要点：顶部统计（受管 / 未受管 / 公开·禁写 / 无 `.git` / 探测失败）；列表每行显示序号、存档名、分类、根标签；选中行显示路径、`origin`、判定原因。按钮：`拉取所选`、`推送所选`、`重试所选`、`初始化所选`、`上一页`/`下一页`、`重新扫描`、`关闭`。非受管/忙碌/当前打开世界的存档按钮禁用并显示原因。拉取遇到脏工作区时，底部显示确认按钮：`强制合并`（仅 `BEHIND_DIRTY`/`HISTORY_MATCH`）、`覆盖本地(危险)`（二次危险确认）、`保留本地`、`取消`。

### 命令

`/savesync` 命令只在**世界内 / 集成服务器**可用（`RegisterCommandsEvent`）；标题界面无法输入命令。所有会读写存档的操作在后台 worker 线程执行，异步回复；结果在聊天栏与 `logs/savesync.log` 中反馈（`notifyInChat` 控制聊天提示；日志始终写）。

| 命令 | 作用 | 世界内对当前存档 |
| --- | --- | --- |
| `/savesync` 或 `/savesync help` | 命令帮助 | 只读，可用 |
| `/savesync status [存档]` | 本地只读状态（不联网）：配置摘要、当前世界、最近操作、扫描统计、受管存档状态（`HEAD`/远端/是否脏/错误码）；指定存档时显示该存档状态（未受管也会说明） | 只读，可用 |
| `/savesync scan` | 重新只读扫描所有根目录，显示统计、根列表、告警 | 只读，可用 |
| `/savesync list` | 重新扫描并逐条列出：序号、名称、分类、路径、`origin`、原因 | 只读，可用 |
| `/savesync pull [存档] [--merge\|--overwrite\|--keep-local\|--force]` | 先 `fetch` 再安全拉取；默认遇脏需确认（`NEEDS_CONFIRM`，不改文件）。`--merge`=强制合并（stash→reset→pop）；`--overwrite`=丢弃本地未提交改动；`--keep-local`=保留本地不拉取；`--force`=对 `BEHIND_DIRTY` 相当于强制合并、对 `UP_TO_DATE_DIRTY` 相当于覆盖本地（分叉/领先/历史匹配上不产生强制动作）。四个标记只能选一个 | **拒绝**（当前世界打开中） |
| `/savesync push [存档]` | 提交并推送本地改动（受管；世界关闭时） | **拒绝** |
| `/savesync retry [存档]` | 补推上次失败遗留的本地提交；无遗留时提示改用 `push`。不指定存档且当前无打开世界时，对**所有受管存档**逐个尝试补推；指定了不存在的名称/序号会报错 | **拒绝** |
| `/savesync init <存档>` | **仅受管仓库**：确保受管排除规则（`.gitignore` + `.git/info/exclude` 标记块）、取消跟踪历史上误跟踪的排除路径（`git rm --cached`，**保留工作区文件**）；对**有 `.git` 但尚无 HEAD（未出生）**的受管仓做首次基线（`add` → 分批 `commit`+`push`）。**不会 `git init`、不会改 remote、不会建仓；无 `.git` 或未受管一律拒绝** | **拒绝** |
| `/savesync config` | 显示生效配置（归一化后的白名单/禁写名单、策略、阈值）、token 来源（不显示值）、日志与配置文件路径 | 只读，可用 |

**存档选择器**：可写存档名（不区分大小写、忽略首尾空白；名字含空格可不加引号）、`/savesync list` 里的 **1 起始序号**、或完整路径；重名会报错并列出候选。`pull`/`push`/`retry`/`init` 省略存档参数时使用**当前打开世界的受管存档**（必须在世界内）；`status` 省略时显示全部受管存档。

> `retry`/`push`/`pull` 的 `--merge`/`--overwrite`/`--keep-local`/`--force` 只在 `pull` 上可用；`--overwrite`/`--force` 视为明确授权，会丢弃/覆盖本地未提交改动，请确认不再需要这些改动。

### `init` 到底做什么（与旧文档的区别）

旧版 README 把 `/savesync init` 说成“把存档目录初始化为受管仓库”，**这是错误的**。按 `CONTRACT §5.3` 与实际实现：

- 调用前提：目录**已经**有 `.git`，实际 fetch/push URL 都命中 allowlist 且未被禁写，世界未打开，`session.lock` 可独占。
- **已有 HEAD**：写受管排除块（`.gitignore` + `.git/info/exclude`）、对已跟踪的排除路径做 `git rm --cached`（保留工作区文件）、必要时对已存在的大文件分片/排除；**不自动 commit/push**（提示你随后 `/savesync push` 提交这些清理）。
- **有 `.git` 但无 HEAD（未出生）**：写排除块 → 大文件分片 → 设置提交身份 → 逐批 `commit` 并 `push` 到 `origin/<branch>`（首批创建远端分支）。
- **不做**：GitHub 建仓、对无 `.git` 的目录 `git init`、修改 remote、创建 token、删除本地存档、`--force` 推送、清理用户 stash。
- 无 `.git` 或 remote 不匹配：`init` 直接拒绝（`NOT_A_REPOSITORY` / 未受管），不会自动纳入同步。

---

## 状态机：打开世界时会发生什么

（与[工作原理](#工作原理)中的表一致；这里给出用户视角的处理建议。）

| 你看到的状态 | 发生了什么 | 你该做什么 |
| --- | --- | --- |
| `UP_TO_DATE_CLEAN` | 自动 `NO_OP` 后进入世界 | 无需操作 |
| `UP_TO_DATE_DIRTY`（CASE 2：有未提交本地改动，比如上次推送没成功/你手动改了存档） | 弹确认，零改动 | 「保留本地并进入」：先玩，退出后按提示处理；确认不需要这些本地改动时选「覆盖本地（危险，二次确认）」；想合并到最新可在退出后手动处理或选…（CASE 2 无强制合并选项，因为远端没有新内容可合并） |
| `BEHIND_CLEAN`（CASE 3） | `FAST_FORWARDED` 后进入 | 无需操作 |
| `BEHIND_DIRTY`（CASE 4：别人推了新内容，你本地又有未提交改动） | 弹确认，零改动 | 推荐「**强制合并（保留本地改动）**」：先 stash 本地改动 → 对齐远端 → 尝试恢复；若无冲突则保留本地改动进入，退出后重新分片/推送。建议先备份存档目录再选。若冲突：停在错误界面，**本地改动保留在 `git stash` 里**（`git stash list` 可见），需手动处理。确认本地改动不再需要时才选「覆盖本地（危险）」。只想先玩可选「保留本地并进入（不拉取）」，退出后**不会**自动合并，下次仍会提示 |
| `HISTORY_MATCH` | 自动 `KEPT_LOCAL` + warning 后允许进入 | 工作区恰好等于某个旧提交；直接进入后 push 可能被拒。建议退出后 `/savesync pull <存档> --overwrite`（丢弃旧工作区、对齐远端）或手动处理 |
| `AHEAD` | 自动尝试补推遗留提交；成功 `AHEAD_PUSHED`，失败 `AHEAD_PENDING` 但允许进入（warning） | 通常无需操作；若补推失败，退出后 `/savesync retry <存档>` 或下次启动自动补推 |
| `DIVERGED` | 拒绝自动处理，零改动 | 手动处理：先备份，再在存档目录 `git fetch` / `git log --oneline --graph --all` 查看；决定保留哪边后人工合并/重置并 `git push`（不要用模组自动覆盖）。或选「仍要进入（不同步，不推荐；本次不自动推送）」把本次游玩留在本地，之后再处理 |
| `ERROR`（`FETCH_FAILED`/`AUTH_MISSING`/`AUTH_FAILED`/`GIT_NOT_FOUND`/`GIT_TIMEOUT`） | 无法联网/认证/找不到 git；工作区未被改动 | 检查网络、token、`PATH` 里的 git 后「重试同步」；或「返回存档列表」。仅这类 fetch/认证阶段错误可「仍要进入（不同步；本次退出后不自动推送）」。离线进入后若本地有改动，退出时不会自动推送，需之后 `/savesync push` |
| `ERROR`（`STASH_CONFLICT`/`RESTORE_FAILED`/`CHUNK_FAILED`/`EXCLUDES_FAILED`/`STASH_FAILED` 等） | 操作中途失败（不会自动放行） | 按界面/日志提示处理；看 `logs/savesync.log`；`STASH_CONFLICT` 时本地改动在 stash 中；必要时先备份存档目录再手动处理 |

**退出后自动推送失败**（`AUTH_FAILED`/`PUSH_FAILED`/`NON_FAST_FORWARD` 等）：本地提交已保留，**不会丢存档**；修好网络/token 后 `/savesync retry <存档>`，或下次启动自动补推。`NON_FAST_FORWARD` 表示远端在你玩的时候前进了（别人推了或你另一台设备推了）——先 `/savesync pull <存档>`（脏时按提示选择策略），再 `/savesync push <存档>`；模组**绝不 force push**，分叉时拒绝自动处理。

逐场景的详细步骤（含双设备轮流、只拉取不推送的机器、push 被拒、锁屏/断网）见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md)。

---

## 大文件分片、排除规则与分批推送

### 大文件分片（`[storage]`）

- 触发：**非排除**的普通文件大小 `>= largeFileThresholdMiB`（默认 **40 MiB**）。
- 切块：按 `chunkSizeMiB`（默认 **20 MiB**）切成顺序块；每块按内容 SHA-256 存入 `<存档>/.sync-chunks/objects/<chunk_sha256>`（内容寻址，已存在不重写）；同时写 `<存档>/.sync-chunks/manifests/<id>.json`（`id = sha256(相对路径 UTF-8)` 前 16 位 hex；字段 `version=1, id, original_path, size, sha256, chunk_size, chunks[]`）。
- 原始大文件**留在本地工作区**供游戏读取，但被 `.git/info/exclude` 排除，不进 Git；`.sync-chunks/` 本身**必须保持可跟踪**（内建排除块带 `!.sync-chunks/`、`!.sync-chunks/**` 保护；不要在 `extraPatterns` 排除它）。
- 另一台设备在 `fetch`/门禁拉取时：按 manifest 把块拼回，逐块校验 + 整文件大小/SHA-256 校验，写临时文件后原子替换；本地已有且匹配则跳过；本地已有但不同且非覆盖模式则保留本地（成为“大文件脏”）。损坏/缺失的块会被检测并报 `CHUNK_FAILED`（不会用坏数据覆盖）。
- 大文件更新：文件内容变化后重新分片、更新 manifest、清理不再被引用的旧分片对象。
- **`voxy/` 内的大文件永远不参与分片**：不读、不切块、不写 `.sync-chunks/objects`、不写 manifest、不写 exclude。即使历史版本错误生成过 voxy 的 manifest，也会在结束阶段被清理/忽略，不会还原或上传。测试用的真实 64.62 MiB `.sst` 是复制到**非排除路径**验证 4 片（20+20+20+4.62 MiB）的；放在 `voxy/` 下的原文件只保留在本地。
- 实测数据（E 盘实验副本）：`voxy/2aa037cc…/storage/000323.sst` 真实大小 **67,762,129 字节（64.62 MiB）**，SHA-256 `5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d`（早期需求文本里的 64,762,129 是笔误）。当前导入的 Structure-1 中**没有** ≥40 MiB 的候选文件（最大 blob 为 `region/r.4.-8.mca` 16.19 MiB），因此本次导入未产生 `.sync-chunks/`；分片/还原逻辑由验收测试（非排除路径的真实 64.62 MiB 文件 → 4 片）验证。

### 内建排除规则（不可删除，可追加）

以下路径/模式永远不进入新提交（同时写入 `.gitignore` 与 `.git/info/exclude` 的 `# >>> SaveSync managed >>>` 标记块）：

```gitignore
voxy/
session.lock
logs/
crash-reports/
*.tmp
*.log
*.bak
level.dat_old
.DS_Store
Thumbs.db
```

- 排除规则由 `ManagedExcludes` 统一维护；`[exclude].extraPatterns` 只是**追加**，不能删除内建规则。
- 永不排除（会正常跟踪）：`level.dat`、`region/`、`DIM-1/`、`DIM1/`、`dimensions/`、`entities/`、`poi/`、`data/`、`playerdata/`、`stats/`、`advancements/`、`datapacks/`、`serverconfig/` 等存档核心内容。
- **历史已误跟踪的排除路径**：`init`（已有 HEAD 时）与 `autoPush` 会 `git rm --cached` 把 `logs/`、`voxy/`、`session.lock` 等从索引中移除（**保留工作区文件**），清理提交随后续 push 推到远端；之后 `voxy/` 等不再进入新提交，也不再让工作区显得“脏”。
- `voxy/` 是可重建的渲染缓存（由 voxy 模组按世界数据重新生成），不同步它可避免每次游玩都产生数百 MB 变化；它仍保留在你的本地磁盘上，不会被删除。
- 不要手动修改 `.gitignore`/`.git/info/exclude` 里的 `# >>> SaveSync managed >>> … # <<< SaveSync managed <<<` 标记块（用户内容与末尾追加保留；标记块由 SaveSync 幂等维护）。

### 分批推送（`[storage]`）

- 每次 `autoPush`/`push`/`init` 把待提交变化按 **≤512 MiB 且 ≤1500 个文件** 切批，每批 `git add`（仅候选路径）→ `git commit` → `git push origin <sha>:refs/heads/<branch>`；逐批成功后继续下一批。
- 任一批失败：停止后续推送，**已创建的本地提交全部保留**；返回 `PushResult`（成功批次数、剩余待推提交数、错误码）；`/savesync retry` 或下次启动补推剩余提交（不会重复提交已完成部分）。
- **不 force push**；远端前进导致非快进时返回 `NON_FAST_FORWARD`，需先 pull 再 push。
- 首次导入由 `scripts/save-repo-seed/Import-SaveRepo.ps1` 完成（与模组 core 相同的排除/分批约束，但脚本按明确候选路径 `git add`，从不对全目录 `git add -A`）；实测 6 批：819 + 159 + 1168 + 236 + 1500 + 349 = 4231 个文件、2,190,312,624 字节（2,088.84 MiB），`main = 4678a4d`。
- **本次导入上传的是非 voxy 的 4231 个文件（2,088.84 MiB），不是整个 3.08 GB 副本**：E 副本共 4,294 个文件 / 3,079,692,805 B，其中 `voxy/` 46 个文件 / 889,263,166 B 以及 `session.lock` 等 18 个文件 / 117,193 B 被排除。

---

## 故障排查

日志：`<游戏目录>/logs/savesync.log`（`[CORE]` 为同步过程，`[INFO]/[WARN]/[ERROR]` 为摘要）；游戏日志 `logs/latest.log` 里有 `[SaveSync]` 行（聊天/摘要）与 `de.sa.SaveSyncMod` 加载行。排查前先 `/savesync config` 看生效配置、白名单归一化结果与 token 来源。

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 标题界面没有 SaveSync 按钮 / 门禁不出现 | `enabled=false`、`ui.showTitleScreenButton=false`、模组未加载、Mixin 未注入（其它模组冲突/目标签名变化，`require=0` 会静默跳过） | 查 `latest.log` 是否有 `SaveSync loading …`、`SaveSync 0.1.0 (savesync)`；`/savesync config` 看 `enabled`；仍不行用 `/savesync pull` 手动（世界内对当前存档不可用，需在标题前/退出后处理） |
| `/savesync list` 里存档是「未接管 · 无 `.git`」 | 存档目录没有 `.git` | 模组不会自动 `git init`；先手工 `git init` 或从 `Structure-1` `git clone`，配好受管 remote 后才受管 |
| 存档是「未受管 · 远程不在 allowlist」 | `origin` 的 fetch 或 push URL 不在 `managedRemotes`（写法不同/多了 `pushurl`/SSH 与 HTTPS 混用） | `/savesync config` 看归一化后的白名单；`git -C "<存档>" remote -v` 核对 fetch 与 push URL 都命中；必要时把正确 URL 加进 `managedRemotes`（重启/新操作生效） |
| 受管 0 / 明明 origin 对却没识别 | 白名单写错（例如把 `save-sync-mod` 当默认仓）、误把源码仓克隆进 `saves/`、URL 带 userinfo | 源码仓是 known-public，默认禁写；把它从 `saves/` 移走，或改回存档仓 URL |
| 显示「公开/禁写仓库」 | 命中了 `pushBlockedRemotes`，或它是 known-public 的模组源码仓且 `allowPublicRemoteSync=false`（默认） | 这不是故障，是防误推保护；不要把存档推到源码仓。若确需放行 known-public（不推荐），显式改开关并确认 |
| 门禁卡在“正在同步存档…” | 网络慢/远端不可达，正在等 `fetch`（`fetchTimeoutSeconds` 默认 300 s）；巨大仓库首次拉取 | 看 `savesync.log` 最后 `[CORE] [STARTUP] fetch …` 行；可「取消并返回」；检查网络与 token；超时后会进错误界面 |
| 报 `AUTH_MISSING` | 没配 token（注意：**即使 Structure-1 公开，模组 HTTPS 访问也要求 token**）、token 文件在扫描根内被拒绝、文件为空/只有注释/超 8 KiB/含空白、或占位符 | `/savesync config` 看 token 来源与警告；按[Token 节](#token-放在哪里需要什么权限)放置；确认文件不在 `saves/` 内 |
| 报 `AUTH_FAILED` | token 过期/无权限/只读 token 却要 push/被限仓 | 到 GitHub 检查 fine-grained token 是否对 `Structure-1` 有 `Contents: Read and write`（只 pull 用 Read-only 即可）；是否只授权了 Structure-1（不要把权限给源码仓）；重新生成并更新文件/环境变量 |
| 报 `GIT_NOT_FOUND` / 探测失败 | `PATH` 没有 git 或损坏 | 装 Git 2.x，确保启动游戏的进程能 `git --version`；`gitExecutable` 是保留键不生效 |
| 报 `FETCH_FAILED` | 断网、DNS/代理、GitHub 不可达、远端不存在/无权限 | 检查网络/代理；`git ls-remote <remote>` 手工验证；恢复后重试（或离线进入，但退出后不会自动推送） |
| 退出后没有自动推送 | 强杀/崩溃（未触发 `ServerStoppedEvent`）；`autoPush=false`/`enabled=false`；离线跳过会话；存档非受管或不在扫描快照（游戏中新克隆的存档未刷新）；上次 push 失败 | 正常退出世界；`/savesync status`/`savesync.log` 看“世界已关闭…”“服务器已停止…”行；`/savesync push <存档>` 或 `retry`；新加入的存档先 `/savesync scan`/重开世界列表刷新 |
| 退回标题界面没看到“推送成功”提示 | 回到标题后玩家不在世界内，聊天栏不显示；结果只写日志 | 看 `logs/savesync.log` 的 `推送：成功`/`推送：失败`；或重新进世界后 `/savesync status` 看“最近操作”；或退出游戏时等进程结束（shutdown hook 最多等 20 秒） |
| push 报 `NON_FAST_FORWARD` / `PUSH_FAILED` | 远端在游玩期间被推进（另一台设备/别人推了），或网络中断；本地提交已保留 | 先 `/savesync pull <存档>`（按提示处理脏工作区）再 `/savesync push <存档>`；或 `retry`；不要 force push |
| 打开时提示本地有未提交改动（CASE 2/4），想保留这些改动 | 上次推送未完成/手动改档/另一台设备的本地改动 | 选「强制合并（保留本地改动）」（仅 CASE 4）或「保留本地并进入」；退出后 `retry`/`push`；先备份存档目录更稳妥 |
| 强制合并冲突（`STASH_CONFLICT`） | 本地改动与远端更新改到同一处 | 本地改动保留在 `git stash`（`git stash list`）；先备份，再在存档目录手工 `git stash pop` 解决冲突，`git add`/`commit`/`push`；不要 `stash drop`；或请维护者协助 |
| 分叉（`DIVERGED`） | 本地和远端各有新提交（没有先 pull 就本地提交，或两台设备同时玩） | 不自动 reset；备份后手工 `git fetch`/`git log --graph --all` 查看并合并/重置，再 push；或临时「仍要进入（不同步）」并之后再处理 |
| `CHUNK_FAILED`/`RESTORE_FAILED` | 分片缺失/损坏、磁盘空间不足、Git 对象损坏 | 看 `savesync.log` 具体路径/块；不要删除 `.sync-chunks/`；从远端重新拉取/在另一台设备保留副本恢复；必要时用备份的存档目录 |
| 日志说“未受管”但确实是默认仓 | 扫描根没包含该存档目录，或快照过期 | `/savesync list` 看“路径/根”；把父目录加入 `scan.extraSaveRoots`；`/savesync scan` 刷新 |
| 门禁/推送卡很久 | 大存档首次 `fetch`/分批 `push`、网络慢；退出时 shutdown hook 只等 20 秒 | 首次导入/首推建议用受控的分批脚本（见 DEPLOYMENT）；游戏退出时若 20 秒内未完成，本地提交保留，下次启动自动补推或 `retry` |

更多日志标记与命令回显说明见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#日志怎么确认成功失败) 与 [docs/MOD-NOTES.md](docs/MOD-NOTES.md)。

---

## 限制、风险与已知边界

### 公开存档仓的可见性与 GitHub 限制

`Structure-1` 是**公开仓库**（所有者明确要求，也与仓库实际可见性一致）。`Verify-SaveRepo` 记录 GitHub API `private=False, visibility=public`。

- **任何人**都能看到存档内容、提交历史、分支/标签等；Git 历史里的旧版本同样可被看到（即使以后删除文件，历史仍可能保留旧 blob）。不要把现实隐私、账号口令、聊天里透露的个人信息带进这个世界；对公开存档的截图/分享要意识到它已公开。
- 当前仓库内容：4231 个文件（2,088.84 MiB；`main = 4678a4d`，6 个提交）；`voxy/`、`session.lock`、`logs/` 等不在仓库里。
- **GitHub 的硬限制与建议**（以 GitHub 官方文档为准）：
  - **单个文件 > 100 MiB**：GitHub 会**拒绝**推送（`pre-receive` 拒绝）；本模组把 ≥40 MiB 的候选文件分片（每块 ≤20 MiB），因此正常不会触发；但**已跟踪的小文件增长到 >100 MiB**、或未分片的外部文件仍可能触发——注意单文件 100 MiB 是硬上限。
  - **单次 push > 2 GB**：GitHub 会拒绝；本模组按 512 MiB/批推送，远低于上限。
  - **仓库体积建议**：GitHub 建议仓库**小于 1 GB**、**强烈建议小于 5 GB**；仓库**不宜超过 10 GB**。公开仓同样适用；存档历史会不断增长（每次提交都保留旧版本），需要关注仓库体积；必要时用新仓库/ squash 历史等人工手段，模组本身不做历史压缩。
  - GitHub 还可能对过大仓库告警/限制；实际配额与行为以 GitHub 当前文档与账号状态为准。
  - 相关官方文档：<https://docs.github.com/en/repositories/working-with-files/managing-large-files/about-large-files-on-github>
- `voxy/` 被排除：它通常很大（E 副本中约占 889 MB），且可重建；不同步它能让仓库保持在可控范围。

### 单写者约定（没有远端分布式锁）

SaveSync **不提供**跨设备的远端锁。多人/多设备轮流玩同一存档时仍需**人为约定**：

> 开始玩之前在群里说一声并先同步 → 玩完正常退出世界，**等自动推送成功**（看 `logs/savesync.log` 的 `推送：成功`，或 `/savesync status` 的“最近操作”/远端提交）→ 再由下一个人打开。

如果有人没同步就本地开玩、或两台设备同时写，历史会 `DIVERGED`；模组会拒绝自动处理、不会静默覆盖任何一边。请先备份再手工处理。详细双设备流程见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#两台设备轮流玩)。

### 其它边界

- **仅单人集成服务器（客户端）自动同步**：自动拉取门禁（客户端 Mixin）与自动推送（`ServerStoppedEvent` 监听器在客户端专属类里）面向单人客户端；专用服务器可加载模组并注册命令，但不自动同步；非集成服务器/Realms 不适用。手动 `/savesync` 命令仅在集成服务器/单人世界内可用（标题界面不可用）。
- **D 盘原始存档 `…\versions\1.21.1-NeoForge_21.1.268\saves\联机` 尚未适配**；在用户最终确认前不要动它。适配计划见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)。
- **Windows 为主要测试平台**；代码是纯 Java + `PATH` 中的 `git`，其它平台理论可用但未验证（换行由仓库级 `core.autocrlf=false` 处理）。
- **门禁是唯一自动拉取入口**：Mixin `require=0`，若被其它模组干扰/签名不符会静默跳过（不崩溃）→ 退化为手动命令/界面；此时 `autoPush=true` 退出仍会兜底尝试推送（但打开前不会自动拉取）。
- **扫描快照时效**：门禁与 `autoPush` 依赖最近一次扫描快照；游戏中新克隆/新加入的受管存档需先 `/savesync scan`（或重开标题/世界列表/管理界面触发刷新）再打开；未在快照中的世界按非受管处理（只读、不触碰）。
- **`enabled=false` 只关自动流程与 UI 入口**，不禁止手动 `/savesync` 命令；需要完全停用请同时不要手动执行命令。
- **不自动 `git init` / 不建 GitHub 仓库 / 不改 remote / 不创建 token**；首次导入与仓库初始化由脚本/人工完成（见 DEPLOYMENT）。
- **不做自动冲突合并**：`force_merge` 的冲突保留在 stash；`DIVERGED` 一律拒绝；需要人工介入。
- **不 force push、不清理用户 stash、不删除本地存档**（`OVERWRITE_LOCAL` 只丢弃未提交的工作区改动，且必须显式选择）。
- **`git` 必须在 `PATH`**；`[git].gitExecutable` 为保留键不生效。
- 标题/暂停按钮固定在左下角（`(8, height-52)` / `(8, height-28)`），按钮很多的整合包可能与其它模组按钮视觉重叠（仅外观）。
- 界面在小窗口下文字可能截断（会提示看 `logs/savesync.log`）。
- **shutdown hook 有界**：退出游戏时最多等 20 秒（+1.5 秒收尾）；超大存档首推或慢网超过 20 秒会被中断，本地提交保留，下次启动/`retry` 补推；任务管理器强杀/系统关机超时不会保证未完成的 push 完成，但不会丢本地提交。
- **真实 GitHub HTTPS 的模组运行时端到端**尚未验证（E2E 用本地 bare remote；真实 HTTPS token 写入由脚本/探针证明）。

---

## 已知未验证项

严格区分「有日志证据」与「未验证」；以下条目在最终验收前属于**未验证/待复测**，不要对外宣称已通过：

1. **真实客户端 E2E 的 B（退出后 autoPush）、C（非受管世界实际进入不被拦截/不写入）、D（命令回显与 Mods 配置界面）**：因用户锁屏处于 **BLOCKED/PARTIAL**，截至最后更新尚未完成；解锁后需复测（[docs/E2E-REPORT.md](docs/E2E-REPORT.md)）。
2. **最终 jar 的实机复测**：E2E 的 A 项使用候选 jar（`2FD8EE8E`，19:23 构建）；最终 jar `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`（19:56 构建，253,149 B）需在解锁后复跑 A/B/C/D。[docs/E2E-REPORT.md](docs/E2E-REPORT.md)、`docs/logs/build-release.log`。
3. **模组运行时经真实 GitHub HTTPS（带 token）对 `Structure-1` 的 fetch/push**：尚未实机验证。真实 HTTPS token 写入由 seeder 的临时 probe 分支推送/删除（`test-logs/seed/probe.log`）与 6 批全量导入（`test-logs/seed/import.log`）证明；E2E 自动同步用本地 bare remote、无 token。
4. **D 盘原始存档的适配**：未执行（待用户最终确认）。D 原始存档当前既没有 `.git` 也没有同步基线。
5. **门禁的脏工作区确认/取消/离线跳过、分叉/失败分支的真实 GUI 自动化**：验收测试在 core 层覆盖（B-02/04/05/06/08/12/13 等）；真实客户端 GUI 自动化尚未做（锁屏）。
6. **`autoPull=false, autoPush=true` 兜底**：运行 harness 已覆盖（`autoPull=false` 时退出仍自动推送），真实客户端未实测。
7. **真实 GitHub API / 仓库配额**：GitHub API 当时对仓库 `size` 返回 0（异常/未更新），故不以 API size 为据；文件数/提交 SHA/禁传路径以本地与 fresh partial clone 核对为准。[docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md)。
8. **多设备真实并发/同时写的冲突处理**：只做单写者约定与本地 bare 双设备模拟，未做公网并发实测。
9. **非 Windows 平台**、**专用服务器自动同步**（设计上不支持）、**SSH remote 的认证注入**（未验证；推荐 HTTPS + token）未验证。
10. **`force_merge` 冲突后的手工恢复流程**：core 验收确认 stash 保留且不丢本地改动；真实客户端冲突路径的 GUI 自动化未做。
11. **e2e 之外的真实存档**：E 盘实验副本已导入且与远端一致；未在正式实例上开启自动同步（D 未适配）。

> 截至最后更新的证据状态：全量测试 `run-full-195008.log` **75/75 PASS**（acceptance 28 + core 17 + mod 28 + smoke 2；0 fail/skip；`BUILD SUCCESSFUL`）；运行时 harness 33/33 PASS；Structure-1 导入 6/6 批完成、`main = 4678a4d`、4231 文件 / 2,088.84 MiB、禁传 0；E2E A PASS（候选 jar `2FD8EE8E`，本地 bare remote）、B/C/D 锁屏待解锁；最终 jar `FE21ACD6…` 复测待做；D 未适配。**以三份最终报告为准。**

---

## 从源码构建（开发者）

需要 JDK 21 与可访问的 Maven 仓库/镜像。

```powershell
# 本机（作者环境）：JDK 21 路径按实际情况调整
$env:JAVA_HOME = 'D:\JDK\jdk-21.0.11.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

# 本机无法直连 maven.neoforged.net 时，仅在本次构建通过 init script 重写 Maven 主机到 NeoForged CDN
.\gradlew.bat -I .\tools\init-mirrors.gradle --console=plain build
```

在能直连 `maven.neoforged.net` 的网络（如 GitHub Actions）不需要 `-I`：

```bash
./gradlew --console=plain build
```

- `build` 编译生产代码、运行 JUnit 5 测试并打出 JAR：`build/libs/savesync-0.1.0.jar`。较重的验收夹具使用真实存档副本与 `E:\save-sync-mod-test` 临时目录；该目录不存在时相关用例按 JUnit assumption 跳过，而不是失败。验收测试可单独用 `--tests` 运行（见 [docs/TEST-PLAN.md](docs/TEST-PLAN.md) 与 `test-logs/run-*.log`）。
- 只要 JAR 可运行 `jar` 或 `build -x test`；常用任务：`test`、`jar`、`compileJava`、`compileTestJava`、`runClient`、`runServer`。
- 最终构建产物、测试汇总与 SHA-256 记录在 [docs/logs/build-release.log](docs/logs/build-release.log)（2026-12-29 20:01 写入）：`gradlew clean build --no-build-cache` 重新编译并重跑 **13 suites / 75 tests / 75 passed / 0 failed / 0 skipped**；JAR 253,149 B、SHA-256 `FE21ACD6…`，与此前启用缓存的 clean build **字节一致**。打包内容核对（`savesync.mixins.json`、`lang`、Mixin/客户端类、`neoforge.mods.toml` 的 `[[mixins]]`）见该日志与 [docs/MOD-NOTES.md](docs/MOD-NOTES.md)。
- 仓库的开发/验证脚本（不打进 JAR）：`scripts/save-repo-seed/`（导入与校验）、`scripts/e2e/`（实机 E2E）、`scripts/acceptance/`（认证探针等）。用法与前置条件见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)。

版本钉选：Minecraft `1.21.1`、NeoForge `21.1.268`、ModDevGradle `2.0.148`、Gradle wrapper `9.8.2`、Java/toolchain `21`、modId/显示名 `savesync` / `SaveSync`、包/入口类 `dev.savesync` / `dev.savesync.SaveSyncMod`、许可证 MIT。

---

## 文档与证据索引

| 文档 | 内容 |
| --- | --- |
| [README.md](README.md) | English README（构建/发布维护者维护） |
| [docs/USER-GUIDE.md](docs/USER-GUIDE.md) | 从安装到第一次同步、双设备轮流、门禁确认三种选择、双设备/断网/锁屏/push 失败怎么办、命令与配置速查、日志排障 |
| [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) | E 盘实验存档初始化与 `Structure-1` 导入流程、`-test` 实例验证、**D 盘原始存档适配的待确认计划**、新设备加入方法、脚本清单 |
| [docs/SECURITY.md](docs/SECURITY.md) | token 威胁模型/存储/权限/脱敏/静态审计项/残余风险/公开存档隐私、GitHub 限制、泄露应急 |
| [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) | `Structure-1` 导入实测：6 批、`main = 4678a4d`、4231 文件/2,088.84 MiB、Verify 报告与已知异常项（API size=0 等） |
| [docs/E2E-REPORT.md](docs/E2E-REPORT.md) | 真实客户端 E2E：A PASS（候选 jar `2FD8EE8E`）、B/C/D 锁屏 BLOCKED、最终 jar `FE21ACD6…` 复测待办 |
| [docs/TEST-REPORT.md](docs/TEST-REPORT.md) | 验收/单元/运行 harness 汇总与旧批次历史 |
| [docs/MOD-NOTES.md](docs/MOD-NOTES.md) | 模组实现笔记：配置/命令/UI/时机/验证记录/限制/排障 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)、[docs/CONTRACT.md](docs/CONTRACT.md)、[docs/EVENT-TIMING.md](docs/EVENT-TIMING.md) | 架构、接口契约（权威语义）、事件时机（设计参考；部分历史段落可能仍带旧“私有仓”措辞，以本 README/SECURITY 与最新报告为准） |
| [docs/TEST-PLAN.md](docs/TEST-PLAN.md) | 验收矩阵与数据校正（真实 `.sst` 大小 67,762,129 B 等；其中早期 token 状态行已过时） |
| `docs/logs/` | 构建/测试日志（`build-baseline.log`、构建后写入的 `build-release.log`、mixin 探测日志） |
| `test-logs/` | 原始证据：`seed/`（导入、verify）、`e2e/`（运行、截图、快照）、`acceptance/`（验收 case 日志）、`mod-unit-test.log`、`run-*.log`、`mod-h-runtime-harness.log` |
| `scripts/save-repo-seed/`、`scripts/e2e/`、`scripts/acceptance/` | 导入/校验、E2E、认证探针脚本（不进 JAR） |

---

## 许可证

[MIT](LICENSE)
