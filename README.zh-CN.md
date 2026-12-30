# SaveSync（中文说明）

> **⚠ 备份删除通知（2026-12-30 22:00）**：按用户要求，`D:\save-sync-backup-20261230\`（含 D 存档临时备份、`Structure-1-pre-archive-20261230.bundle`、旧 JAR 备份）及当日 D 盘测试临时目录已删除；用户自备网盘存档备份。本文/报告中凡提到该备份路径“存在/可用于回滚”的，仅作历史记录，**该本地备份现已不存在**。详见 [docs/BACKUP-REMOVAL-20261230.md](docs/BACKUP-REMOVAL-20261230.md)。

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
9. [归档重开（Archive & Reopen）](#归档重开archive--reopen)
10. [状态机：打开世界时会发生什么](#状态机打开世界时会发生什么)
11. [大文件分片、排除规则与分批推送](#大文件分片排除规则与分批推送)
12. [故障排查](#故障排查)
13. [限制、风险与已知边界](#限制风险与已知边界)
14. [已知未验证项](#已知未验证项)
15. [从源码构建（开发者）](#从源码构建开发者)
16. [文档与证据索引](#文档与证据索引)
17. [许可证](#许可证)

---

## 这是什么

SaveSync 把「共享存档」当成一个普通的 Git 仓库来同步：

- **打开世界之前**：SaveSync 在客户端拦下 `WorldOpenFlows.openWorld`（`HEAD` 注入的 Mixin 门禁），先 `fetch`，再根据本地/远端状态做安全快进或弹确认；**世界尚未打开**。门禁带 **20 秒倒计时 + 进度条 + 阶段文字**（`[git].startupTimeoutSeconds` 默认 20）：点「取消」先弹确认警告；20 秒内没完成就自动中止并显示「**无法连接 GitHub**」警告，只能「重试」或「返回存档列表」，**不会打开世界**。
- **世界打开期间**：不执行任何 Git 写操作（不 commit、不 push、不 reset、不改 `.git/index`）。
- **进入受管世界之后**：启动一个**独立的 helper 小进程**（`[helper].enabled=true`，默认每 15 秒轮询一次）。当**游戏进程退出**（包括强制结束/崩溃）后，由它在游戏进程之外完成 `commit` + 分批 `push`，并在 Windows 右下角弹出**系统托盘通知**（启动等待 / 游戏已退出正在推送 / 已推送 N 个提交 / 无需推送 / 失败且本地保留）。
- **退出世界之后 / 退出游戏之后**：进入受管世界时启动的 helper 仍存活时，退回标题**不立即**做进程内推送，而是等**游戏进程退出**后由 helper 完成 `commit` + 分批 `push` 并弹托盘通知；只有 helper 未启动或已异常退出（终态）时，`ServerStoppedEvent` 的进程内 autoPush 才兜底（返回标题即收尾）。失败时**本地提交保留**，可 `/savesync retry` 或下次启动自动补推。
- **只碰受管存档**：默认只扫描「当前实例 `saves/` + 额外根目录」；PCL 其他版本的 `versions/*/saves` **默认不扫描**（`[scan].includePclVersionSaves=false`，需要时手动开启）。只有「有 `.git` 且 `origin` 命中白名单」的存档才受管。**不自动 `git init`，也不把未受管世界自动纳入同步。**

### 功能一览

| 功能 | 说明 |
| --- | --- |
| 只读扫描 + 分类 | **默认只扫当前实例 `saves/` 与 `extraSaveRoots`**；PCL 其他版本 `versions/*/saves` 默认关闭（`[scan].includePclVersionSaves=false`，显式 `true` 才扫）。每个存档归为：受管 / 未受管（远程不匹配）/ 公开·禁写仓库 / 未接管（无 `.git`）/ 探测失败 |
| 门禁 20 秒超时与取消确认 | PROGRESS 阶段显示**阶段文字 + 进度条 + 剩余 N 秒倒计时**（`[git].startupTimeoutSeconds` 默认 20，范围 5–300；按等待时间估算、非真实下载字节）；点「取消」先弹确认警告（中止/继续等待）；超时或连不上 GitHub 显示「**无法连接 GitHub**」警告，只能重试或返回、**不打开世界**；CASE 2/4 确认阶段不计时 |
| 独立 helper + 托盘通知 | 进入受管世界成功后启动独立 JVM 的 `dev.savesync.helper.PushHelperMain`（`[helper].enabled=true`，`[helper].pollSeconds=15`，范围 5–120）；**正常流程**：退回标题不推送，等**游戏进程退出**后由 helper 独立 `autoPush` 收尾并在右下角系统托盘通知各阶段（`[helper].timeoutSeconds=3600`，60–86400 总超时自动中止并保留本地提交）；仅 helper 未启动/已异常退出时 `ServerStoppedEvent` 进程内 autoPush 兜底；AWT 托盘需桌面会话，无托盘/headless 时仅写 helper 日志；`autoPull=false`/`enabled=false`/`autoPush=false`/离线跳过时不启动 helper |
| 分片推送 journal 与续推/续取消 | helper 分批推送时写 `<存档>/.git/savesync/push-journal.json`（批次 commit SHA/状态/字节，不含存档内容/token、不进工作区）；超时/中断/取消待确认后重开该存档 → 「分片推送未完成」（已推 k/N 批、剩余 m 批 X MB；「继续推送并返回」/「取消推送」）或「上次取消尚未完成」（「继续取消并返回」）；**已推批次不可 force 撤回，只中止当前/后续批次，本地提交保留，下次正常门禁可能补推剩余本地提交** |
| 归档重开（Archive & Reopen） | `/savesync archive <存档名>`（只能在**别的世界**内；5 秒确认窗、确认后不可取消）：把受管存档当前快照构造成**无父单提交 C**，经 GitHub Actions 打包成 Release 分片 `<seq>-part-001.zip`… + `<seq>-SHA256SUMS.txt`（`.github/workflows/savesync-archive.yml`、zip 排除 `.git`/`.github`/seq 文件/voxy 等），Release 就绪后**单提交强推** `main`=C；归档序号 `savesync-archive-seq.txt`（默认 0，成功后 C 内 `seq+1`）；tag `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`（`tagUser`=`git config user.name`，当前 `SaveSync`，**不是 GitHub 登录名**）；独立 worker 串行队列、游戏退出后每步超时 `[archive].chunkTimeoutSeconds`（默认 1800，60–7200）可续跑；其他设备 remote seq 更高 → 「取消」或「强行覆盖本地并继续」（自动备份旧存档到 `<gameDir>/savesync-archive-backups/`）。详见[归档重开](#归档重开archive--reopen) |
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

> 最后更新：2026-12-30 21:45 +08:00。**最终验证状态一律以
> [docs/TEST-REPORT.md](docs/TEST-REPORT.md)（v1.1）、[docs/E2E-REPORT.md](docs/E2E-REPORT.md)（§12 旧基线、§14 历史候选、§15 最终 jar；18:36 终稿 88,179 B / SHA-256 `281D34DD…`）、[docs/HELPER-NOTES.md](docs/HELPER-NOTES.md) §10、[docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) 和最新 `docs/logs/build-release.log` 为准**；本节只做摘要。**最终 clean build 已 159/159 全绿；E2E 实机复测范围与尚未完成项见下方「已知未验证项」——不把“未完成实机复测”写成通过。**

| 项目 | 当前状态（截至上述时间） | 证据 |
| --- | --- | --- |
| 2026-12-29 交付基线（旧包 `FE21ACD6`） | `main` 到 `3acb762`（含 `20001ec` CI 记录）；旧包 `savesync-0.1.0.jar`：19:56:11 构建、253,149 B、SHA-256 `FE21ACD6F56EF89B36E1961D2D5E923E3DF3CA17EA524C46729B71B7B98E5AF3`、94 条目 / 79 `.class`；旧包全量 **13 suites / 75 tests / 75 passed / 0 failed / 0 skipped**、`clean build --no-build-cache` 4m 23s；CI #6/#7 SUCCESS。**这是 12-29 的 75/75 包，不含 12-30 新功能** | `docs/logs/build-release.log`（旧段）、`docs/TEST-REPORT.md`（12-29 版）、`git log` |
| **2026-12-30 最终交付（T9–T14 新版本）** | **最终源码冻结 18:05:34**；**最终 jar** `build/libs/savesync-0.1.0.jar`：**392,151 B**、18:08:43、**SHA-256 `C88F1EC68A75C40C91EFFD8EA46330F104F92E1BCD9C2168E73CC17101531094`**（128 条目 / 112 `.class`；lang zh/en 98/98；30 个配置键；含 helper 11 文件、`HelperConflictScreen`/`PendingPushScreen`/`GateTiming`/`HelperLauncher`/`HelperConflict`/`PushJournal`/`JournalTracker`/`HelperTimeouts`/`PushProgress`/`PushResult.outcomeUnknown`）。**最终 clean build**（真实执行 `--no-build-cache`，18:08:37–18:15:55，`BUILD SUCCESSFUL in 7m 18s`，exit 0）：**159 tests / 159 passed / 0 failed / 0 errors / 0 skipped / 28 suites** = acceptance 51（A7+B16+C3+D2+E5+F7+G4+H4+J/K/L 3）+ core 23 + helper 20 + mod 63 + Smoke 2。证据：`docs/logs/build-release.log` 新版本段（18:17 更新，46.5KB）、`test-logs/acceptance/20261230-100846/cases/`（本次 clean build 的 51 份用例）、`test-logs/run-g5-180549.log`、`test-logs/helper/run-20261230-180710/` | `docs/logs/build-release.log` 最新段、`docs/TEST-REPORT.md` v1.1 §0、`test-logs/acceptance/20261230-100846/`、`test-logs/run-g5-180549.log`。**远端成果提交 main `18158fc`**（链 `3acb762→703514c→7397395→007c006→14caf76→992b554→b34291d→f3d865b→18158fc`；**CI #13 SUCCESS**，artifact 解包 jar=392,151 B / SHA `C88F1EC6…` 与本地一致；其后 `940d13c` 与本 docs-only 提交仅补 E2E §15 终稿/状态表，不改代码或 jar；详见 `git log`、`build-release.log`） |
| **2026-12-30 追加（T15–T21）：归档重开（Archive & Reopen）** | **实现已落盘、最终 clean build 222/222（38 suites）、真实非 main 分支归档+ADOPT CLI 已 PASS；UI 实机 BLOCKED（截至 21:50）**：归档重开（`/savesync archive` 命令、5 s 确认窗、两阶段：Actions zip 分片发布 Release → 单提交强推 C、`savesync-archive-seq.txt`、tag `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`、独立 worker 队列/续跑/超时、Block/Checking/Mismatch 屏、ADOPT 自动备份、`[archive]` 2 键→共 32 键、lang zh/en 105 键、workflow 模板 `scripts/archive-workflow/savesync-archive.yml`）。`compileJava` GREEN（20:49）、mod 单测 88/88、T16 夹具 49/49、`archive-compileTest` GREEN；**最终 jar `ACD654C073A1…`（527,719 B / 21:27:18 / SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`，167 entries / 150 classes；与 21:14:47 候选字节一致；含 Windows TLS truststore 修复）**；**已见自动化**：core archive 单测 16/16（合并 42/42）、`ArchiveWorkerHarnessMain` 9/9 场景 / 140 checks（`test-logs/archive/run-20261230-205731/`）；**test-h 独立验收 22/22 PASS**（`run-archive-final-211215.log`，BUILD SUCCESSFUL 1m58s：`ArchiveContract` 5 + `ArchiveReopen` 13（含 F-01/F-02 队列串行/崩溃重启续跑）+ `ArchiveAdopt` 4；此前 `run-archive-all-210650` 20/20；首轮 15/7 为并发构建假失败＋夹具问题、非产品 bug）；**jar 级 CLI（`run-jar-cli-211518.log`，jar=`ACD654C0…`）BUILD SUCCESSFUL**；**test-h 全量 `run-full-211711.log` = 38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped（BUILD SUCCESSFUL 8m38s；组成：acceptance 73（旧 51 + Archive 22）+ core 39（旧 23 + archive 16）+ helper 20 + mod 88 + Smoke 2；相对旧 159/28 = +63 tests / +10 suites）**；**builder 最终 clean build 完成（21:27:10–21:35:42，`BUILD SUCCESSFUL in 8m 31s`，EXIT 0）：222/222、38 suites**（见「2026-12-30 晚 最终交付」行）；**最终 main/CI 以 `build-release.log` 最新段与仓库 main 最新提交为准**；**首次真实 dispatch 已执行**（`archive-e2e` 非 main 分支；run `52755356828`：Checkout/Validate/Fetch/Package 成功产出 `0-part-001.zip` 1,951,189 B + `0-SHA256SUMS.txt`；**Publish 因 workflow v2 draft-id bug 失败**→trap 清理半成品；worker 失败路径正确：op=FAILED、staging 删、main `b3e7d01`/archive-e2e `510c9b7` 未动、本地 clean、托盘 `trayShown=true`）——workflow-h 已定稿 **v3**（49,120 B / `a8e74d6d…`：先建 tag→C、`POST /releases` 建 draft 从响应取 id、python3 流式上传并校验、发布）；seeder 已推 **Structure-1 main=`384914aa02bd0093fc212f02fdcf97568ac7d24e`**（v3 workflow；E/D `HEAD=384914a` clean；archive-e2e 重建 `8a734831`）；**e2e run2 `52757949599` = COMPLETED（真实非 main 分支 `archive-e2e`，candidate jar `ACD654C0…`，CLI worker 路径）**：C=`adf4db23610d6ab88edd612851bb8c786b03eb20`、tag=`0-adf4db23…-SaveSync-2026-12-30-21.15`、release id `503958906`（published）、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 一致、zip 23 文件/排除违规 0、`archive-e2e`=C、**main `384914a` 未变**、staging 清理、本地 HEAD=C/seq=1/clean/单 root、`RELEASE_READY→FORCE_PUSH→FINALIZE→COMPLETED→trayShown=true→DONE`；**真实 ADOPT（CLI worker 路径）= PASS**：`ArchiveOldLocal`（旧 HEAD `bc9f08af…`/seq0）→ 备份 `savesync-archive-backups/ArchiveOldLocal-seq0-20261230-212314`（78 files、旧 marker 哈希一致）→ 换入 C/seq1（旧 marker 不在、单 root、clean）、trayShown=true（`run3-cli-adopt`）；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）；**UI 实机全部未执行（BLOCKED by lock screen，20:13/20:39 起）**：命令校验/5s 确认窗/取消/Block 屏/Mismatch/ADOPT 屏/进入重开存档/`archive.enabled=false`/`autoPull=false` 边角/托盘气泡视觉；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；worker JVM 直连 api.github.com 的 PKIX 已由 mod-h 加 Windows truststore 参数（21:05 候选；首跑用 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` 绕过，环境/依赖类非逻辑 bug）。**最终以 E2E-REPORT §16 为准**。**最终新 main/CI/jar SHA/新测试总数以 `docs/logs/build-release.log` 最新段、`docs/ARCHIVE-TEST-REPORT.md`、`docs/TEST-REPORT.md` 为准——不提前写通过** | `docs/ARCHIVE-REOPEN.md`、`docs/ARCHIVE-CORE-NOTES.md`、`docs/ARCHIVE-WORKFLOW-NOTES.md`、`docs/ARCHIVE-TEST-REPORT.md`、`docs/MOD-NOTES.md`（T16 增补）、`test-logs/t16-*`、`test-logs/archive/`、`build-release.log` 最新段 |
| **2026-12-30 晚 最终交付（T15–T21 归档重开）** | **最终 jar = `build/libs/savesync-0.1.0.jar`：527,719 B、21:27:18、SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（167 entries / 150 classes；lang 105/105；32 键；与 21:14:47 候选字节一致 = e2e-h 实测候选）；**最终 clean build**（`--no-build-cache`，21:27:10–21:35:42，`BUILD SUCCESSFUL in 8m 31s`，EXIT 0）：**222 tests / 222 passed / 0 failed / 0 errors / 0 skipped / 38 suites**（acceptance 73 = 旧 51 + ArchiveReopen 13 + ArchiveAdopt 4 + ArchiveContract 5；core 39 = 旧 23 + ArchiveNaming 3 + ArchiveRemote 4 + ArchiveStore 9；helper 20；mod 88；Smoke 2；相对旧 159/28 = +63 tests / +10 suites）；源码冻结：core-h 20:56:46、mod-h 21:05:08；证据：`docs/logs/build-release.log` 新段（21:37，91.5KB）、`test-logs/acceptance/20261230-132721/cases/`（73 份）、`test-logs/archive-reopen/acceptance/run-full-211711.log`；**最终 main/CI 以 `build-release.log` 最新段与仓库 main 最新提交为准** | `docs/logs/build-release.log` 最新段、`docs/ARCHIVE-TEST-REPORT.md`、`docs/TEST-REPORT.md` v1.2、`test-logs/acceptance/20261230-132721/` |
| 旧包实机 E2E（2026-12-30 解锁复测，`FE21ACD6`） | **A PASS、B PASS（两次）、C PASS、D 基本 PASS**（Config 屏分组/选项标题曾显示未翻译 key `savesync.configuration.*`，tooltip/值已中文；新 jar 已补 `.translation` + lang 已补全（zh/en 语言文件已补全，键数以实际文件为准），**待新 E2E 复测**）；旧候选 `2FD8EE8E` 的 A/B 也 PASS | [docs/E2E-REPORT.md](docs/E2E-REPORT.md) §12、`test-logs/e2e/final/`、`test-logs/e2e/runs/e2e-final-*` |
| 2026-12-30 追加需求（T10–T14）实现 | **已落盘、源码冻结 18:05:34、最终 clean build 通过**（159/159，见上「最终交付」行）：新增 4 键（共 30 键）、门禁 20s 倒计时/取消/超时、独立 helper + 托盘、冲突 IPC、journal/续推/续取消、`[helper].timeoutSeconds`、取消进程树+只读对账语义；最终 jar `C88F1EC6…`（392,151 B / 18:08:43） | `src/`、`docs/MOD-NOTES.md`、`docs/HELPER-NOTES.md`、`docs/CORE-NOTES.md`、`docs/logs/build-release.log` 最新段 |
| T10–T14 自动化测试（2026-12-30） | **最终全量 GREEN**：clean build（`--no-build-cache`，18:08:37–18:15:55）**159 tests / 159 passed / 0 failed / 0 errors / 0 skipped / 28 suites**（acceptance 51 + core 23 + helper 20 + mod 63 + Smoke 2；`BUILD SUCCESSFUL in 7m 18s`）。G 组 **G-01..G-04 全 PASS**（`run-g5-180549`：G-03 慢 pre-receive 取消→等过 hook 远端/origin 不变、无残留进程、本地提交保留、重试成功；G-04 post-receive 对账为已推送→重试 noChanges 不重复 push）；helper CLI harness **8/8**（`run-20261230-180710`）；helper 单测 20/20、core 取消 6/6、T14 验收 J/K/L 3/3、T14 mod-h harness 39/39、T13 47/47、runtime 33/33、mod 63/63（以 TEST-REPORT 为准）。历史：`run-full3-135215.log` 155/154/1（仅 G-02 测试时序 oracle，已改确定性 marker） | `docs/logs/build-release.log` 最新段、`docs/TEST-REPORT.md` §0.2–§0.6、`test-logs/acceptance/20261230-100846/cases/`、`run-g5-180549.log`、`test-logs/helper/run-20261230-180710/` |
| 新功能实机 E2E（`5CC9F63F`/`5E9E1F12`/`EC4F24BC`/`C88F1EC6`；[E2E-REPORT §14–§15](docs/E2E-REPORT.md)） | **已实机 PASS（旧候选/最终候选）**：**旧最终包 `FE21ACD6` 基线 A/B/C/D PASS**；新功能在 `5CC9F63F`/`5E9E1F12`/`EC4F24BC` 上：fresh-install 默认配置生成（旧包/5CC9 首启 NPE 已修；5E9E/EC4F 生成 8327B）、N1 默认扫描、Config 界面翻译（无 raw key）、T10 门禁 20s 倒计时/伪进度条/取消确认/继续等待/取消中止/超时「无法连接 GitHub」（5E9E1F12；AUTH_MISSING 错误屏也测）、helper 独占独立推送（退世界不推；退出游戏后 `GAME_EXITED→SYNC_DONE`、`PUSH_DONE`、`trayShown=true`、`DONE exit0`）、冲突界面/等待/再次冲突/取消 ack/返回/重新进入 UI。**最终候选 `C88F1EC6` 实机已完成**：**fresh-config PASS**（18:09:04 生成默认 TOML 8327B）；**A（打开前自动拉取）+ helper 启动 PASS**（`e2e-fix-c01`：local `d336b3d0`→`BEHIND_CLEAN`→`FAST_FORWARDED` remote `7d786a56`→`进入受管世界`；`helper 已启动：pid=11204，parentPid=21968，pollSeconds=15`；state `WAITING_FOR_GAME_EXIT`、`traySupported=true`）。**🚨→已修复**：`EC4F24BC` 曾复现「慢 `pre-receive`（180 s）取消回执 CANCELLED 后实际 `git push` 未终止、hook 结束后远端/本地 `origin/main` 仍更新（14:00:51→`2097c330`）」发布阻断 bug（§14.8）；core-h 修复（递归杀进程树 + 只读对账 + `outcomeUnknown`），G-03/G-04 自动化回归 PASS。**⚠ 最终 jar 的 180 s 慢推取消实机复测 = BLOCKED（18:13 起桌面持续锁屏，未执行；e2e-h 18:36 安全收尾：仅终止测试 helper 11204/游戏 21968、移除 slow hook、清 helper state、SyncE2E reset+clean 到 `7d786a56`、无 game/helper 进程残留）；T14 `TIMED_OUT`/journal/续推/续取消/ACK 超时实机未执行；最终 jar 上 helper 完整独占推送未跑完（仅启动+WAITING；完整流程在 5CC9/EC4F 实机 PASS）；`outcomeUnknown` 无真实网络故障 E2E；托盘气泡仅日志 `traySupported/trayShown=true`，视觉未验证**。最终报告：E2E-REPORT §15（18:36，88,179 B / SHA-256 `281D34DD…`）、`test-logs/e2e/final/` | [docs/E2E-REPORT.md](docs/E2E-REPORT.md) §12/§14/§15、`test-logs/e2e/runs/e2e-new-*`/`e2e-fix-*`、`test-logs/e2e/final/NEW-*` |
| `Structure-1` 首次导入（E 盘实验副本） | **导入已完成**：seeder 6/6 批全部推送，`main = 4678a4d6a8b195671701c01f4c3bbe8a9bf76e4a`；4231 个候选文件 / 2,190,312,624 B（2,088.84 MiB）；最大 blob 16.19 MiB；禁传路径 0；远端 `main` = 本地 HEAD；仓库 `public`、默认分支 `main`、仅 `main` 分支 | [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md)、`test-logs/seed/state.json`、`test-logs/seed/verify.*` |
| 真实 HTTPS + token 写入 `Structure-1` | 由 seeder 的临时 probe 分支推送/删除与 6 批全量导入证明（**不是**模组运行时 E2E）；E2E 的自动拉取/推送用本地 bare remote、不带 token | `test-logs/seed/probe.log`、`test-logs/seed/import.log`、`test-logs/seed/verify.log` |
| 模组运行时经真实 GitHub HTTPS 完成 fetch/push | **未验证**（待验证/待复测）；真实 HTTPS token 写入只由脚本与探针证明 | [docs/E2E-REPORT.md](docs/E2E-REPORT.md) |
| D 盘原始存档适配 | **已完成（2026-12-30 18:22–18:24）**：先只读备份（`D:\save-sync-backup-20261230\联机`，4294 文件 / 3,079,692,805 B，全量 SHA-256 逐文件一致）；仅新增 `.git`（1613 文件 / 2083 MiB）与 `.gitignore`，原 4294 个存档文件一字节未改；`git status` clean、`HEAD=4678a4d`、`git fsck` 通过；正式实例安装最终 jar `C88F1EC6…` 并静默复制 token；**未首次启动正式游戏**（待用户启动验收） | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)、`test-logs/d-adapt/report.md`、`dgo-*.json` |

**不要把这些结论混为一谈**：导入完成 ≠ 全部实机 E2E 通过；脚本用 token 推送成功 ≠ 模组运行时已经端到端验证过真实 GitHub；旧包 `FE21ACD6` 的 A/B/C/D PASS 只对 12-29 的 75/75 包有效，**不等于 T10–T14 新功能（20s 门禁/helper/冲突/journal）已实测通过**；`traySupported/trayShown=true` 是 helper 自报的日志值，不等于 Windows 气泡已被人眼确认；新 jar 的最终测试/E2E/审计状态以最新报告与 `build-release.log` 为准。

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
| **打开受管世界前** | 客户端 Mixin 拦截 `WorldOpenFlows.openWorld`（HEAD） | 进入门禁界面：`fetch` → 判定状态 → 安全快进 / 弹确认 / 报错。带 **20 秒倒计时/进度条/阶段文字/取消确认/超时警告**（见下）。**未受管世界直接放行**，不弹门禁。`autoPull=false` 或 `enabled=false` 时不拦门禁（因此也不会启动 helper） |
| **进入受管世界成功后** | 门禁**在线放行**（`PROCEED`，非离线跳过）且原版 `openWorld` 调用成功 | 启动独立 JVM 的 helper 进程（需 `enabled=true && autoPush=true && helper.enabled=true`），按**存档绝对路径**去重（同一局游戏同一存档只启动一次）；`autoPull=false`/离线跳过/关闭自动推送时不启动（保留进程内兜底） |
| 世界打开期间 | — | 不执行任何 Git 写；对当前存档的 pull/push/retry/init 一律拒绝（只读 `status`/`scan`/`list`/`config` 可用）；helper 只在**游戏进程退出后**才动作 |
| **退出世界后（退回标题）** | `ServerStoppedEvent`（集成服务器完全停止、存档保存、`session.lock` 释放） | 若该存档的 helper **已启动且仍存活** → **不做进程内 autoPush**，交给 helper 在**游戏进程退出后**提交推送（日志 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`）；若 helper **未启动或已死/已终态** → 进程内 `autoPush` 兜底（`autoPush=true && enabled=true`，非离线跳过）；离线跳过会话不推；非受管存档忽略 |
| **游戏进程退出后（独立 helper）** | helper 每 `pollSeconds`（默认 15 秒）检查游戏进程 PID；启动时先立即检查一次；父进程已死立即处理 | 父进程退出 → helper 调 `autoPush`（提交/分批推送/无变化）→ 系统托盘通知各阶段 → `dwell` 后退出（`exit 0` 成功 / `1` 失败本地保留）；这是**正常路径的推送执行者**（helper 启用且存活时） |
| 退出游戏时（进程内） | JVM shutdown hook | 最多等后台任务 20 秒（+1.5 秒收尾）；helper 存活时通常没有进程内推送任务；兜底场景（helper 未启动/已死）若进程内在推，超时中断后**本地提交保留**；helper 存活时它在进程退出后接着补推/收尾 |
| 手动 | `/savesync pull|push|retry|init`、界面按钮 | 仅受管；世界内对当前存档拒绝；默认同样不静默覆盖 |

> **正常流程（helper 启用且存活）**：退回标题屏幕时**不推送**——helper 继续等待；**退出游戏进程后** helper 检测到父进程退出，再独立 `autoPush` 并通过托盘通知结果。也就是说，**“退回标题”不等于“已推送”，要退出游戏并等托盘/日志确认推送成功**再换人。
>
> **兜底**：若 helper 未启动（`autoPull=false`、`helper.enabled=false`、启动失败等）或已异常退出（终态），退回标题时由进程内 `ServerStoppedEvent` autoPush 兜底（立即收尾）；`autoPush=false`/`enabled=false` 不做自动推送；离线跳过会话不推。
>
> **强杀/崩溃**：不会触发 `ServerStoppedEvent`；若 helper 已启动且存活，它检测到游戏进程退出后仍会独立推送**磁盘上已保存的数据**并通知（未落盘的最后改动仍会丢失，helper 不修复存档）；helper 未启动时只能下次启动补推或手动 `/savesync push`/`retry`。

### 3. 门禁：20 秒倒计时、取消确认与「无法连接 GitHub」

打开受管世界时，在**真正进入世界之前**，门禁按 `[git].startupTimeoutSeconds`（默认 **20 秒**，范围 5–300）做一次「更新检查」：

| 阶段/操作 | 界面与行为 |
| --- | --- |
| **PROGRESS（计时中）** | 标题「正在检查并同步存档…」（重拉时「正在应用所选策略并重新校验…」），副标题「后台连接远端并评估本地/远端状态；世界尚未打开，可随时取消。」；**阶段文字**按已用时间显示 `阶段 1/3 · 正在连接远端并检查更新（fetch）…` → `阶段 2/3 · 正在核对本地与远端存档状态…` → `阶段 3/3 · 正在应用更新并校验文件…`；**进度条**按「已用时间 / 总超时」估算（0–100%，**不是真实下载字节进度**，界面小字为「进度按等待时间估算，非真实下载字节进度」）；下方「**剩余 N 秒**」倒计时（向上取整）；按钮「取消」 |
| **点「取消」** | **不立即中止**：先弹警告确认框「中止同步并返回存档列表？」——说明“会中止本次更新检查/同步并返回存档列表，不会打开世界；若更新已应用，已完成的部分会保留在存档目录中（不会回滚）”；按钮「**中止并返回存档列表**」/「**继续等待**」。确认后调用 core 的 `cancelRunning()` 取消当前 Git 子进程/等待，忽略迟到的结果，返回存档列表（不进入世界）；选「继续等待」则**从剩余时间继续**（不重置倒计时）。确认窗打开期间**暂停计时** |
| **20 秒超时** | 自动中止后台操作，显示 **ERROR 警告：标题「无法连接 GitHub」**，正文为「**N 秒内未完成更新检查，请检查网络后重试。**」（N = 实际配置值）+「已自动中止本次更新检查（不会打开世界）。若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。」（若后台操作可能仍在收尾，会追加提示稍候重试）；按钮只有「**重试**」「**返回存档列表**」——**不提供**「仍要进入」，**不会打开世界** |
| **连接失败/超时错误**（`FETCH_FAILED` / `GIT_TIMEOUT`） | 同样标题「**无法连接 GitHub**」，正文「无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。」+ core 原消息/告警；**保留**「仍要进入（不同步，不推荐；本次不自动推送）」离线跳过（仅 fetch 阶段白名单错误可用；离线会话不自动 push、**不启动 helper**）；按钮「重试」「返回存档列表」 |
| **其他错误/阻塞** | 标题仍为「无法安全同步此存档」，按钮「重试」「返回存档列表」（按既有规则决定是否可离线跳过） |
| **重试** | 每次「重试」都是**新的计时周期**（新的 generation + 新 deadline）；若上一次操作还在收尾会短暂 BUSY，错误屏标题「上一同步操作仍在收尾（BUSY）」+ 正文“上一个同步操作尚未完全退出（BUSY）；请稍候再点“重试”（会重新计时并重新检查），不会卡死。”，可继续点重试，不会卡死 |
| **CONFIRM（CASE 2/4 选择）/ ERROR 阶段** | **不计时**（进入确认或错误界面即清除 deadline）；只有 PROGRESS 的更新检查在倒计时。用户选定策略后的重新拉取是一个**新的 PROGRESS 计时周期** |
| **取消/超时后的状态** | 不会进入世界；`worldActive` 不会残留（只有放行成功才设置并打开世界）；迟到的同步结果被忽略；**已完成的更新（如 ff 已应用）保留、不回滚** |

> 20 秒超时是**等待更新检查的总预算**（默认 20 秒），不是 `fetchTimeoutSeconds`（默认 300 秒的 Git 单命令超时）。两者共存：门禁计时到点会主动取消正在进行的操作；大仓库/慢网首次同步若超过 `startupTimeoutSeconds`，会被门禁中止并显示「无法连接 GitHub」——可以重试，或调大 `startupTimeoutSeconds`（5–300）。
>
> 若上一次的门禁操作被取消/超时后仍有后台收尾，重试可能短暂遇到 BUSY；这不是卡死，稍候再点「重试」即可。取消不会删除已下载的对象/已快进的提交。

### 4. 同步状态（prompt CASE 编号）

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

### 5. 独立 helper 进程与系统托盘通知

为了让「退出游戏后才推送/通知」不占用游戏线程、且在**游戏进程已经退出**（包括强退/崩溃）时仍能收尾，SaveSync 在进入受管世界成功后启动一个**独立的 Java 进程**：

- **程序**：`dev.savesync.helper.PushHelperMain`（在同一个模组 JAR 里，纯 JDK + core，不依赖 Minecraft/NeoForge）。用当前 JVM 的 Java（Windows 优先 `java.home\bin\javaw.exe` 避免控制台黑窗，回退 `java.exe`/`java`）启动，`-cp` 指向当前模组 JAR/classes；`stdout/stderr` 丢弃、`stdin` 关闭、不等待子进程（detach）。helper 是轻量 JVM：启动参数 `-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8`；实测工作集约 **44–94 MB**（core-h harness：WAITING ~44、PUSHING ~50、托盘 ~93 MB WS）或 **87.6–97.4 MB**（mod-h slim/候选 jar 实测、含 tray；默认 JVM 对照为 98–112 MB WS / Private 650+ MB）；堆上限 64 MB，远小于主游戏 JVM；只在等待/推送期间存活，终态并通知/dwell 后退出。日志样本：`test-logs/mod-h-helper-memory-*.log`、`test-logs/helper/*/memory-samples.txt`。
- **启动条件**：门禁**在线放行**并成功打开受管世界，且 `[general].enabled=true`、`[general].autoPush=true`、`[helper].enabled=true`。**不启动**的情形：未受管世界（不弹门禁）、`autoPull=false`、`enabled=false`、`autoPush=false`、门禁「仍要进入（不同步）」的离线跳过会话、helper 被禁用、或 `openWorld` 调用失败。
- **去重**：模组按**存档绝对路径**在本局游戏会话内去重——同一存档只启动一个 helper（再次进入同一世界不会重复启动）；不同受管存档各有一个 helper。**没有跨进程文件锁**：不要手工再为同一存档启动第二个 helper，详见下方限制。
- **轮询**：helper 通过 `ProcessHandle` 检查 `--parent-pid`（游戏进程）是否还活着（并核对进程启动时间防 PID 复用）；启动时**立即检查一次**，之后每 `[helper].pollSeconds` 秒（默认 **15**，范围 **5–120**）检查一次。**一旦检测到父进程已退出就立即进入推送**（不再等下一个轮询周期）；因此从退出游戏到开始推送最多约一个 `pollSeconds` 间隔（默认 ≤15 秒），之后还有推送耗时 + 通知停留（托盘可用时 6 秒）。
- **推送**：父进程退出后，helper 用与游戏内相同的参数（`--repo`、分支、allowlist、禁写名单、`allowPublicRemoteSync`、token 环境变量名/token 文件路径、分批/分片阈值、追加排除规则）构造 core 配置并调用 `autoPush()`：提交并分批推送未提交改动/遗留提交；无变化时正常收尾。**token 值绝不进 argv**——只传 `--token-env` 名称与 `--token-file` 路径；helper 自己读环境变量或 token 文件，只在构造 Git 子进程环境时注入；日志脱敏。
- **托盘通知**：helper 用 `java.awt.SystemTray` + 自绘图标 + `TrayIcon.displayMessage` 在 **Windows 右下角**通知各阶段：`已启动，等待游戏退出` → `游戏已退出，正在提交并推送` → `同步成功，已推送 N 个提交` / `无需推送（已是最新）` / `推送失败，本地提交已保留`。`--tray` 默认 true；托盘可用时在最终通知后停留 `--dwell-seconds`（默认 6 秒）再退出，让 Windows 有时间显示气泡。
- **无托盘回退**：headless、无桌面会话、系统托盘不可用或 AWT 异常时，helper **只写日志**（记录 `traySupported=false`），**不影响同步结果和退出码**；`--tray false` 时不弹通知、不停留。
- **退出码**：`0` 成功（含无变化/无需推送）；`1` `autoPush` 失败（本地提交保留，可重试）；`2` 参数/配置非法；`3` 未预期异常。参数非法/未知参数时打印用法并退出 2。
- **日志**：`<游戏目录>/logs/savesync-helper.log`（追加 UTF-8；核心日志也汇入同一文件），关键标记 `STAGE=WAIT / GAME_EXITED / SYNC_BEGIN / SYNC_DONE / DONE` 与 `traySupported=true|false`。独立运行 `java -cp savesync-0.1.0.jar dev.savesync.helper.PushHelperMain --help` 可看完整参数（含 `--tray`、`--dwell-seconds`、`--interval-seconds`、`--log-file` 等）。
- **与进程内推送的关系（2026-12-30 最终流程）**：
  - **helper 已启动且仍存活**（本局在线放行进入、`enabled && autoPush && helper.enabled`、启动成功；`isHelperStarted` 要求**实际存活且非终态**——终态后即便还在通知/dwell 6 秒内也返回 false → 退回标题会走进程内兜底）：退回标题时 `ServerStoppedEvent` 检测到该存档的 helper 仍存活 → **跳过进程内 autoPush**，聊天/日志提示“已交给独立 helper，待游戏进程退出后提交推送”；直到**游戏进程退出**，helper 才 `autoPush` 并通知。正常情况下**只有 helper 在执行推送**，所以“旧游戏退出后 helper 仍在推送、新游戏点同一存档被冲突界面挡住”的场景才会出现。
  - **helper 未启动或已死/已终态**：例如 `autoPull=false`（门禁不拦→不启动 helper）、`[helper].enabled=false`、helper 启动失败、你在世界期间手动取消了 helper（等待阶段取消后已终态）、helper 意外退出——退回标题时由 **进程内 `ServerStoppedEvent` autoPush 兜底**（日志 `世界已关闭，开始后台自动提交与推送…`）；`autoPush=false`/`enabled=false` 不推送；离线跳过不推。
  - **同局再次进入同一存档**：退回标题后自己的 helper 仍存活（`gamePid`=当前进程）→ 冲突检查不挡自己、不重复启动 helper；再次退出时仍交给它，直到游戏进程退出统一收尾。
  - **shutdown hook**：退出游戏时最多等 20 秒（+1.5 秒收尾）；helper 存活时通常没有进程内推送任务；兜底场景若进程内在推，超时中断后本地提交保留，helper 存活时会在进程退出后继续推送，未启动 helper 时靠下次启动/手动 retry。
- **失败不回滚**：helper 推送失败（网络/token/非快进等）只记录失败并保留本地提交，**不会撤销已经推送成功的批次**；下次启动/手动 `/savesync retry` 补推。
- **总超时与自关（T14）**：`[helper].timeoutSeconds` 默认 **3600 秒**（1 小时；范围 60–86400），**从 helper 实际开始同步时起算**（游戏进程退出后 / `--resume` 续推启动时），**不含等待游戏退出的 `WAITING_FOR_GAME_EXIT` 阶段**。到点 → 自动 `cancelRunning()` → journal 标 `TIMED_OUT` → state 终态 `FAILED`、托盘「后台推送超时，未完成批次已保留」→ helper 自行退出（`exit 1`）。成功/取消/失败/超时等**终态后 helper 都自行退出**。
- **helper 取消结果（T14；2026-12-30 取消语义修复后）**：同步中收到取消 → journal **立即** `CANCEL_PENDING` + `cancelRunning()`（杀 **Git 进程树** + 等待整树退出）+ **只读对账远端**，预算 `cancelSeconds(remainingBytes)`（覆盖清树/对账）：
  - 对账确认**远端已包含该批**（post-receive 窗口/推送已被接受）→ journal `COMPLETED` + ack **`ALREADY_DONE`**（exit 0）——**不显示“已取消 + 仍待推”**；
  - 对账确认**进行中批次未写入远端** → journal `CANCELLED` + ack **`CANCELLED`**（exit 0）——**`CANCELLED` 的语义 = 进程树已清理 + 只读对账确认未写入远端**；
  - 预算内失败/被取消且确认未写入 → `CANCELLED` + ack `CANCELLED`；**超预算未完成** → journal 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state `FAILED`、通知「取消超时，尚未确认完成；未完成批次已保留。」、helper 退出（exit 1）；下次点该存档 → 「上次取消尚未完成」。
  - 背景：E2E 曾发现旧候选 `EC4F24BC` 在慢 `pre-receive` 下取消后实际 `git push` 未终止、hook 结束后远端仍更新（发布阻断 BUG）；core-h 已改 GitClient 杀进程树 + `PushBatcher` 只读对账；test-h 的 G-03（慢 pre-receive 取消后远端不变）**PASS**、G-04（post-receive 对账）**修复中**；**G 组与最终全量已 PASS；最终 jar `C88F1EC6` 的慢推取消实机复测因桌面锁屏未完成（待 e2e-h 解锁后的 E2E-REPORT §14 终稿）。**
- **分片推送 journal（T14）**：helper 分批推送时写 `<存档>/.git/savesync/push-journal.json`（小 JSON，在 `.git` 内，**不进工作区、不被提交**；记录 `phase`、`batches[]` 的 commit SHA/状态 `PENDING|COMMITTED|PUSHED|CANCELLED`/文件数/字节/错误摘要等；**不含存档内容与 token**）。每批 commit 后记 `COMMITTED`+SHA，push 成功后标 `PUSHED`；已 `PUSHED` 不重推；终态 `COMPLETED`/`CANCELLED` 的 journal 保留在磁盘但不再挡门禁；取消/超时/失败落盘对应 phase。journal 随 `.git` 走（删 `.git`/换机不带）。
- **重开时的 journal 界面（T14）**：点受管存档先按序判定：① journal `CANCEL_PENDING` → 「**上次取消尚未完成**」（按钮「继续取消并返回」；helper 活跃则再发取消并最多等 `cancelSeconds`，无 helper 则标 `CANCELLED`；再次超时保持 `CANCEL_PENDING`；无论结果都回列表、不打开世界）；② 活跃 helper → 冲突界面；③ 未完成 journal（`ACTIVE`/`TIMED_OUT`/`INTERRUPTED`/`FAILED` 且 helper 已不在）→ 「**分片推送未完成**」（显示「已推 k/N 批，剩余 m 批约 X，预计继续推送约 T」；按钮仅「继续推送并返回」「取消推送」；Esc 返回不改 journal）；④ 正常门禁。
  - **继续推送并返回**：后台启动 `PushHelperMain --resume --timeout-seconds <resumePushSeconds>`（不等待完成，立即回列表；时限按剩余字节 30 + ceil(bytes/512 KiB)，30–3600 秒）。**再次点击该存档 → 活跃 resume helper → 冲突界面**（可等待或取消后台推送；注意本进程自己的 resume helper 处于写阶段也算活跃写者）。helper 完成后再次点击按终态：完成 → 正常门禁；又超时/失败 → 再显示「分片推送未完成」。
  - **取消推送**（无活跃 helper 时）：journal 标 `CANCELLED`（未推批次 → `CANCELLED`）并回列表，**不打开世界**；下次正常门禁。若此时检测到 helper 活跃 → 不改 journal，回列表重新点击走冲突界面。
  - 写/启动失败 → 「无法启动后台续推」/「无法取消未完成的分片推送」+「重试」「返回存档列表」（journal 不变）。
- **超时估算（`HelperTimeouts`，mod 与 helper 共用）**：`resumePushSeconds(bytes)=clamp(30+ceil(bytes/524288),30,3600)`；`cancelSeconds(bytes)=clamp(20+ceil(bytes/(16*1024*1024)),20,180)`。
- **journal 边界**：已推批次不可 force 撤回；取消只中止当前/后续；本地提交保留；**下次正常门禁/autoPush 可能补推剩余本地提交**（续推 `--resume` 也会提交/推送剩余工作区改动）；想彻底不自动推请设 `autoPush=false`（同时不启动 helper，仅手动 push/retry）。

> 关于「无跨进程锁」：正常流程下推送只由 helper 做（进程内已跳过），所以不存在“进程内与 helper 同时推”的常规竞态。仍可能出现重叠的情形：手工再启动一个 helper；或某个存档 helper 已死但旧进程内任务尚在收尾、同时新 helper 启动等。core 只有**进程内**每存档锁、**没有跨进程文件锁**；两个写者同时跑时通常先到者成功、后到者无变化或因 `.git/index.lock`/非快进而失败（`exit 1`，本地提交保留），可能重复通知，但不会丢数据、不会 force push、不回滚已推提交。最稳妥：不要手工启动第二个 helper；**退出游戏后等托盘通知或 `logs/savesync-helper.log` 的 `STAGE=DONE` 再换人**；若你退回标题后还要继续玩，直接再进同一存档即可（自有 helper 不会被误挡）。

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
| Token | 运行模组访问 HTTPS 仓库**必须**配置 token（见[下一节](#token-放在哪里需要什么权限)）；只拉取可给 Structure-1 的 `Contents: Read-only`，要推送给 `Contents: Read and write`。手工 `git clone` 公开仓可匿名，但**模组不会匿名访问 HTTPS**。helper 也读同一份 token（环境变量或 token 文件；不经 argv） |
| 桌面会话（托盘通知，可选） | helper 的右下角通知使用 AWT `SystemTray`，需要 Windows 交互式桌面会话；headless/无托盘/服务端时 helper **仅写日志**（`traySupported=false`），同步结果不受影响；`[helper].enabled=false` 可完全关闭 helper |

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

> **当前本机状态（2026-12-30 更新）**：E 盘实验副本 `E:\save-sync-save-copy\联机` 已完成初始化与首次导入；D 盘原始存档 `D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268\saves\联机` **已完成适配与校验**（18:22–18:24：备份在 `D:\save-sync-backup-20261230\联机`，仅新增 `.git`/`.gitignore`，原 4294 文件一字节未改，`git status` clean、`HEAD=4678a4d`）；正式实例已装入最终 jar `C88F1EC6…` 与 token，但**尚未首次启动正式游戏、未在运行时开启自动同步**（待用户启动验收）。`-test` 实例（`…\versions\1.21.1-NeoForge_21.1.268-test`）用于实机验证（现为本地 bare 测试配置）。执行记录与回滚见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) 与 `test-logs/d-adapt/report.md`。

---

## 第一次同步（快速开始）

前提：存档已受管（有 `.git` 且 `origin` 在 `managedRemotes`），已在 `mods/` 放入 JAR，token 已配置。以下操作均在一个已适配的实例（如 E 盘实验副本所在实例）中进行：

1. 启动游戏，等标题界面左下角的「SaveSync 存档同步」按钮出现（说明模组已加载、`enabled=true`、`ui.showTitleScreenButton=true`）。
2. 打开存档列表，点击存档的「玩」。若是**受管**存档，会先出现「SaveSync · 同步存档」门禁界面：
   - 正常：显示“正在检查并同步存档…”+ 阶段文字 + 进度条 +「剩余 N 秒」倒计时（默认 20 秒），自动 `fetch` 并快进/无操作后进入世界；
   - **点「取消」**：先弹「中止同步并返回存档列表？」确认框——「中止并返回存档列表」或「继续等待」；确认后中止本次同步并回到列表，不会打开世界（已应用的更新保留、不回滚）；
   - **20 秒内没完成 / 连不上 GitHub**：显示「**无法连接 GitHub**」警告，只能「重试」或「返回存档列表」，不会打开世界；
   - 若本地有未提交改动（CASE 2 / CASE 4）：弹出「检测到本地存档有未提交改动」确认界面，**不会静默覆盖**（此阶段不计时）。按提示选择「强制合并（保留本地改动）」「覆盖本地（丢弃未提交改动，危险）」「保留本地并进入」或「取消并返回存档列表」。详见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#门禁确认界面的三种选择)。
   - 若拉取失败/分叉：显示错误界面，可「重试」「返回存档列表」；只有分叉或 fetch/认证阶段错误时才有「仍要进入（不同步，不推荐；本次不自动推送）」。
3. 正常游玩。**世界打开期间 SaveSync 不会做 Git 写操作**；不要同时手动对这个存档执行 `git` 写命令。进入世界成功后，SaveSync 已在后台启动独立 helper（`logs/savesync.log` 的 `helper 已启动：pid=…`；`logs/savesync-helper.log` 出现 `STAGE=WAIT`）。
4. 玩完先「**保存并退回到标题屏幕**」：集成服务器完全停止、存档保存、`session.lock` 释放。**若 helper 已启动且仍存活，这时不会在进程内推送**——日志是 `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<存档路径>`（聊天/摘要：“世界已关闭；已交给独立 helper，待游戏进程退出后提交推送”）。**退出游戏进程后**，helper 才 `commit` + 分批 `push`，并在右下角弹出托盘通知。
   - 正常成功：托盘「同步成功，已推送 N 个提交」；`logs/savesync-helper.log` 有 `STAGE=GAME_EXITED → SYNC_BEGIN → SYNC_DONE → DONE`；`logs/savesync-helper.log`/`logs/savesync.log` 有 `推送：成功（新提交 N 个，推送批次 …）`。无改动时显示「无需推送」。
   - 失败：托盘「推送失败，本地提交已保留」/ helper `exit 1`；本地提交保留，按[故障排查](#故障排查)补推。
   - **只有 helper 未启动或已异常退出时**，退回标题才由进程内 `ServerStoppedEvent` autoPush 兜底（日志 `世界已关闭，开始后台自动提交与推送…`；`logs/savesync.log` 看 `推送：成功`）。`autoPull=false`/`[helper].enabled=false` 属于这种兜底路径。
   - 退回标题时玩家不在世界内，聊天栏看不到结果；以 `logs/savesync.log`、`logs/savesync-helper.log`、托盘通知为准。
5. **确认本次推送成功后再让别人接手**（单写者约定，见[限制](#限制风险与已知边界)）：**退出游戏**并等托盘显示「同步成功，已推送 N 个提交」/「无需推送」，或 `logs/savesync-helper.log` 出现 `STAGE=DONE` 且 `推送：成功`；或 `git ls-remote` 的 `main` 与本地 `HEAD` 一致、`git status --short` 干净。失败时按[故障排查](#故障排查)处理。**只退回标题而不退出游戏时，helper 还没推送——不要在这时让下一个人接手。**

---

## 配置

配置文件：`<游戏目录>/config/savesync-common.toml`（NeoForge `ModConfig.Type.COMMON`）。
游戏内入口：**Mods → SaveSync → Config**（NeoForge `ConfigurationScreen`；显示中文标签与 tooltip，只读展示 token 来源，**不显示 token 内容**）。
该文件**不包含任何 token 值键**；不要手工把 token 塞进 TOML、remote URL 或存档仓。键名/注释以 `src/main/java/dev/savesync/mod/SaveSyncConfig.java` 生成的文件为准。修改后**新的同步操作**会重新读取配置（无需重启；正在进行的操作不变）。

### 全部配置键（32 个：原 26 键 + T10–T14 新增 4 键 + `[archive]` 2 键）与默认值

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
| `[scan].includePclVersionSaves` | **`false`**（2026-12-30 新默认；旧版为 `true`） | **默认不扫** PCL 跨版本存档。显式改为 `true` 才扫描 PCL2 同级 `versions/*/saves` 以及 `<gameDir>/versions/*/saves`（当 `gameDir` 在 `versions/<版本>` 下）。默认扫描范围 = `<gameDir>/saves` + `extraSaveRoots` |
| `[scan].extraSaveRoots` | `[]` | 额外存档根目录（每个条目是直接包含存档文件夹的 `saves` 目录；相对路径相对 `gameDir`） |
| `[dirty].sameCommit` | `"confirm"` | CASE 2（本地=远端但脏）自动策略：`confirm` / `keep_local` / `overwrite_local`（危险） |
| `[dirty].behind` | `"confirm"` | CASE 4（本地落后且脏）自动策略：`confirm` / `keep_local` / `force_merge`（危险）/ `overwrite_local`（危险） |
| `[git].authUsername` | `"x-access-token"` | HTTP Basic 用户名；GitHub fine-grained token 可填任意非空值 |
| `[git].tokenEnv` | `"SAVESYNC_GITHUB_TOKEN"` | token 环境变量名（优先于其它来源） |
| `[git].tokenFile` | `"config/savesync-token.txt"` | 独立 token 文件路径（相对 `gameDir` 或绝对路径）；**必须位于所有存档/扫描根之外**，否则拒绝读取 |
| `[git].gitExecutable` | `"git"` | **保留键**：当前 core 固定使用 `PATH` 中的 `git`，此值暂不生效 |
| `[git].fetchTimeoutSeconds` | `300` | `fetch` 单命令超时（秒），范围 30–3600。**与门禁倒计时不同**：门禁的 `startupTimeoutSeconds` 到点会主动取消该命令 |
| `[git].pushTimeoutSeconds` | `1800` | 单批 `push` 超时（秒），范围 60–7200 |
| `[git].startupTimeoutSeconds`（新增） | **`20`** | 打开受管世界前门禁「更新检查」**单次尝试**的总预算（秒），范围 **5–300**；到点自动中止并显示「无法连接 GitHub」警告；PROGRESS 的倒计时/进度条按它计算；CONFIRM/ERROR 阶段不计时；每次重试/重新拉取都是新周期 |
| `[helper].enabled`（新增） | **`true`** | 是否在进入受管世界成功后启动独立 helper 进程（用于游戏进程退出后收尾推送 + 托盘通知）。`false` 时不启动 helper，仅保留进程内 `ServerStoppedEvent` autoPush 与 shutdown hook 兜底；`autoPull=false`/`enabled=false`/`autoPush=false`/离线跳过时亦不启动 |
| `[helper].pollSeconds`（新增） | **`15`** | helper 轮询游戏进程是否存活的间隔（秒），范围 **5–120**；父进程已退出时立即处理，不再等下一个周期 |
| `[helper].timeoutSeconds`（新增，T14） | **`3600`** | helper **单次同步总超时**（秒，1 小时；范围 **60–86400**）。**从 helper 实际开始同步时起算**（游戏进程退出后 / `--resume` 续推启动时），**不含等待游戏退出的 `WAITING_FOR_GAME_EXIT` 阶段**；到点自动 `cancelRunning()` → journal `TIMED_OUT` → 托盘「后台推送超时，未完成批次已保留」→ helper 自行退出。`--timeout-seconds` 的 CLI 下限为 5（仅供测试/E2E 仿真） |
| `[archive].enabled`（新增，T20） | **`true`** | 是否启用「归档重开」：`false` 时 `/savesync archive` 命令提示禁用、不做远端 seq 预检/不提示 ADOPT；**进行中的归档/覆盖 op 仍会被 `ArchiveBlockScreen` 挡到终态**（数据完整性） |
| `[archive].chunkTimeoutSeconds`（新增，T20） | **`1800`** | 归档 worker 在**游戏进程退出后**的每步/每片/每轮询超时（秒），范围 **60–7200**（默认 30 分钟）；**父进程存活时不设超时**；超时只保存 state（保持 active 原 phase）退出、下次续跑（不判失败、不改 main） |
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
    includePclVersionSaves = false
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
    startupTimeoutSeconds = 20

[helper]
    enabled = true
    pollSeconds = 15
    timeoutSeconds = 3600

[archive]
    enabled = true
    chunkTimeoutSeconds = 1800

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
| 同步门禁界面 | 打开受管世界时自动出现（标题 `SaveSync · 同步存档`） | PROGRESS（阶段文字 + 进度条 + 剩余 N 秒 +「取消」→ 确认框「中止并返回存档列表」/「继续等待」）→ 自动进入 / 确认界面（CASE 2/4，不计时）/ 错误界面（含超时或连接失败的「**无法连接 GitHub**」警告，按钮「重试」「返回存档列表」）；按钮与行为见[§3](#3-门禁20-秒倒计时取消确认与无法连接-github)与 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#门禁确认界面的三种选择) |
| 归档重开界面 | `/savesync archive` 确认窗；点受管存档时归档 op 活跃 / 预检远程 seq 更高 | `ArchiveConfirmScreen`（窗口 `SaveSync · 归档重开确认`：目标名、当前 local seq → 本次 seq、tag 预览、两阶段说明；「取消」/「继续」5 秒后可点）；`ArchiveCheckingScreen`（`SaveSync · 归档序号预检`：「正在检查归档序号…」+「取消（返回存档列表）」）；`ArchiveBlockScreen`（`SaveSync · 归档重开进行中`：「该存档正在归档重开，不能进入」+「返回存档列表」）；`ArchiveMismatchScreen`（`SaveSync · 远程已归档重开`：remote/local seq、远端单提交 SHA、警告；「取消（返回存档列表）」/「强行覆盖本地并继续」→ ADOPT 自动备份旧存档） |
| helper 与托盘通知 | 进入受管世界成功后自动启动（无界面）；右下角系统托盘气泡 + `logs/savesync-helper.log` | 游戏进程退出后独立 `autoPush` 并通知各阶段；无托盘时只写日志；可用 `[helper].enabled=false` 关闭 |
| 配置界面 | 主菜单 **Mods → SaveSync → Config** | NeoForge 配置界面，列出全部键与中文 tooltip；不显示 token 值 |

**存档管理界面**要点：顶部统计（受管 / 未受管 / 公开·禁写 / 无 `.git` / 探测失败）；列表每行显示序号、存档名、分类、根标签；选中行显示路径、`origin`、判定原因。按钮：`拉取所选`、`推送所选`、`重试所选`、`初始化所选`、`上一页`/`下一页`、`重新扫描`、`关闭`。非受管/忙碌/当前打开世界的存档按钮禁用并显示原因。拉取遇到脏工作区时，底部显示确认按钮：`强制合并`（仅 `BEHIND_DIRTY`/`HISTORY_MATCH`）、`覆盖本地(危险)`（二次危险确认）、`保留本地`、`取消`。
**后台 helper / journal 状态**：若某存档有存活的非终态 helper，界面行内追加 `· 后台同步中（阶段）`（含本局自己的 `WAITING_FOR_GAME_EXIT`）；若有未完成 journal，追加 `· 分片推送未完成（已推 k/N 批）` 或 `· 上次取消尚未完成`；这些情况下该存档的手动同步按钮禁用（避免与后台推送/未完成计划并发写），进入时按[冲突保护](#5-独立-helper-进程与系统托盘通知)/journal 界面处理（详见 [USER-GUIDE](docs/USER-GUIDE.md#后台推送期间再次进入同一存档冲突保护)）。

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
| `/savesync archive <存档>`（别名 `archive-reopen`） | **归档重开**（T20）：把目标存档当前快照归档到 GitHub Release（zip 分片）再单提交强推 `main`；**只能在别的世界内**输入（目标=当前世界 → 红字「不能在要归档重开的存档内执行…」）；需目标受管/无活跃 helper/journal/archive op/工作区 clean/不落后不分叉；5 秒确认窗（「继续」5 秒后可点），**确认后不可取消**；详见[归档重开](#归档重开archive--reopen)。`[archive].enabled=false` 时提示禁用 | **拒绝**（当前世界即目标） |
| `/savesync config` | 显示生效配置（归一化后的白名单/禁写名单、策略、阈值）、token 来源（不显示值）、日志与配置文件路径 | 只读，可用 |

**存档选择器**：可写存档名（不区分大小写、忽略首尾空白；名字含空格可不加引号）、`/savesync list` 里的 **1 起始序号**、或完整路径；重名会报错并列出候选。`pull`/`push`/`retry`/`init` 省略存档参数时使用**当前打开世界的受管存档**（必须在世界内）；`status` 省略时显示全部受管存档。

> **后台 helper 正在处理 / 有未完成 journal / 有进行中的归档重开时**：若该存档存在存活的非终态 helper（例如旧游戏退出后 helper 仍在提交/推送），或有未完成/取消待确认的 journal（`分片推送未完成`/`上次取消尚未完成`），或有活跃 archive op（`QUEUED`…`FINALIZING`），`/savesync pull|push|retry|init` 会被拒绝并提示（如“有后台 helper 正在处理（阶段…，helperPid=…）；为避免读写冲突，暂不能执行…”）；改走正常流程：等托盘/日志显示完成，或在存档门禁的冲突界面「等待」/「取消后台推送」，或 journal 界面「继续推送并返回」/「取消推送」/「继续取消并返回」。归档进行中目标被 `ArchiveBlockScreen` 挡住不可进入。`status`/`scan`/`list`/`config` 只读命令仍可用，并会显示后台同步/未完成/归档状态。
>
> **归档重开（`/savesync archive <存档>`）**：只能在**非目标存档**的世界内输入；确认窗「继续」从窗口打开起算需等 5 秒；确认后不可取消、目标被 `ArchiveBlockScreen` 挡住到终态；`[archive].enabled=false` 时命令禁用（仍识别进行中的 op 并挡）。详见[归档重开](#归档重开archive--reopen)。

> `retry`/`push`/`pull` 的 `--merge`/`--overwrite`/`--keep-local`/`--force` 只在 `pull` 上可用；`--overwrite`/`--force` 视为明确授权，会丢弃/覆盖本地未提交改动，请确认不再需要这些改动。

### `init` 到底做什么（与旧文档的区别）

旧版 README 把 `/savesync init` 说成“把存档目录初始化为受管仓库”，**这是错误的**。按 `CONTRACT §5.3` 与实际实现：

- 调用前提：目录**已经**有 `.git`，实际 fetch/push URL 都命中 allowlist 且未被禁写，世界未打开，`session.lock` 可独占。
- **已有 HEAD**：写受管排除块（`.gitignore` + `.git/info/exclude`）、对已跟踪的排除路径做 `git rm --cached`（保留工作区文件）、必要时对已存在的大文件分片/排除；**不自动 commit/push**（提示你随后 `/savesync push` 提交这些清理）。
- **有 `.git` 但无 HEAD（未出生）**：写排除块 → 大文件分片 → 设置提交身份 → 逐批 `commit` 并 `push` 到 `origin/<branch>`（首批创建远端分支）。
- **不做**：GitHub 建仓、对无 `.git` 的目录 `git init`、修改 remote、创建 token、删除本地存档、`--force` 推送、清理用户 stash。
- 无 `.git` 或 remote 不匹配：`init` 直接拒绝（`NOT_A_REPOSITORY` / 未受管），不会自动纳入同步。

---

## 归档重开（Archive & Reopen）

**用途**：把受管存档的当前快照归档到 GitHub Release（单个 release 多个 ≤2 GiB 的 zip 分片），再把存档仓重写成**一个无父提交 C** 并强推 `main`；其他设备通过归档序号检测，选择「强行覆盖本地并继续」（自动备份旧存档）或「取消」。**这是重写历史的不可逆操作**；完整用户操作/合并恢复/FAQ 详见 [USER-GUIDE 归档重开](docs/USER-GUIDE.md#归档重开archive--reopen)，契约见 [docs/ARCHIVE-REOPEN.md](docs/ARCHIVE-REOPEN.md)，Workflow 细节见 [docs/ARCHIVE-WORKFLOW-NOTES.md](docs/ARCHIVE-WORKFLOW-NOTES.md)。

### 一句话流程

1. **命令**：`/savesync archive <存档名>`（别名 `archive-reopen`）。**只能在别的世界内**输入；目标是当前世界会红字「不能在要归档重开的存档内执行…」。目标须受管、无活跃 helper/未完成 journal/active archive op、**工作区 clean**、本地不落后/不分叉（远端 `main` 是本地 `HEAD` 祖先；本地 ahead 允许）。
2. **5 秒确认窗**（`ArchiveConfirmScreen`，窗口 `SaveSync · 归档重开确认`，主标题 `归档重开确认（ARCHIVE）`）：显示目标名、当前本地归档序号 → 本次 `seq`（C 内写 `seq+1`）、tag 预览（`<seq>-<C_sha>-<git user.name>-<yyyy-MM-dd-HH.mm>`）、两阶段与后果（确认后不可取消、目标被挡、退出游戏可续、失败不重置）。「继续」按钮**从窗口打开起算 5 秒后可点**（等待时显示「继续（N 秒）」/「请先阅读以上说明：「继续」按钮还需等待 N 秒才可点击（防止误触）。」；到期提示「已可点击「继续」；确认后将立即开始，且没有取消入口。」）。「取消」/Esc = 什么也不做。
3. **确认后**：写 op（`QUEUED`，预留 seq）→ 启动独立 worker（`dev.savesync.archive.ArchiveWorkerMain`，日志 `logs/savesync-archive.log`，状态目录 `<gameDir>/config/savesync/archive/<repoKey>.op.json`）；**不可取消**；聊天栏提示已开始。目标在整个归档期间被 `ArchiveBlockScreen` 挡住，**不能进入/不可打断**。
4. **阶段 A（不改 main）**：`PREPARING` 构造无父单提交 **C**（tree = 当前受管工作树 + 保留的 `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt`=`seq+1`；不含 `.git`）→ `UPLOADING_CHUNKS` 在临时 ref `refs/savesync-archive/<runId>` 分片上传 C 的对象（分片提交链、**分片默认 256 MiB** `--chunk-bytes`、每片成功持久化、重跑按 `ls-remote` 跳过/续传/从 0 重推；仅临时 ref 用 force）→ `DISPATCHED`/`WAITING_RELEASE` 调 GitHub API 派发 `.github/workflows/savesync-archive.yml`（`ref`=默认分支，inputs：`target_sha`=C、`source_ref`、`archive_seq`=seq、`tag_name`、`requester`=原始 git user.name、`part_mib` 默认 1800、`run_id`；按 `display_title == "SaveSync Archive <tag>"` 复用已有 run 不重复派发；轮询 run 约 5 秒；成功后查 `GET releases/tags/<tag>` 并校验至少 1 个 `<seq>-part-` 附件 → `RELEASE_READY`）。失败（run failure/cancelled/timed_out、Release 不存在、缺 part 或 `SHA256SUMS`）→ 清理临时 ref/半成品 release/tag → `FAILED`，通知「归档重开失败：<原因>；未改动 main」——**绝不强推**。
5. **阶段 B（`RELEASE_READY`→`FORCE_PUSHING`→`FINALIZING`→`COMPLETED`）**：`git push --force origin C:refs/heads/<branch>`（对象已在临时 ref）；成功后本地 `reset --hard C`（目标存档；此时被挡/无 helper/未打开世界）、best-effort 删临时 ref；校验 `HEAD==C`、seq 文件=`seq+1`、工作区 clean → `COMPLETED` → 托盘通知；之后 remote seq == local seq → 正常门禁（`UP_TO_DATE_CLEAN`）。**此阶段不可取消**；重试先 `ls-remote`：main 已是 C → 跳过；失败不宣称完成，保持 active 续跑。旧本地历史不再在 main；不保留 backup 分支（Release zip 是备份、tag 指向 C）。
6. **归档序号文件** `savesync-archive-seq.txt`（存档根目录、受管/随提交）：十进制非负整数，默认 **0**（缺失/非法按 0）；本次用旧序号 `seq` 作 tag/zip 前缀，成功后 C 内/locally=`seq+1`；失败/取消不改本地 seq、不改远端 main、C 不发布（失败可能留空号；下次 `max(根目录值, 预留值)`）。
7. **Tag**：`<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`（时间为发起时本机本地时间 `op.createdAtMs`，分钟精度）。**`tagUser` = 存档仓 `git config user.name`（当前 `SaveSync`），不是 GitHub 登录名/账号名**——需求要求用 git 配置用户名（仓内提交身份是 SaveSync），且不把 GitHub 账号写进 tag（用户已确认）；非法字符替换 `-`、压缩/去首尾、截断 32 字符，空则 `SaveSync`；原始名字写入 Release notes 的 `requester`。workflow run 名 `SaveSync Archive <tag>`。工作流校验允许测试用 `test-<id>-` 前缀；正常归档不带。
8. **Release 附件**：`<seq>-part-001.zip`、`<seq>-part-002.zip`…、`<seq>-SHA256SUMS.txt`（`sha256sum` 标准格式，仅列分片）。zip = C 的受管快照，**排除 `.git/`、`.github/`、`savesync-archive-seq.txt`**；voxy/日志/session.lock 等仍按受管排除；zip **不是** git 仓库（无 `.git`、无 seq、无 voxy）。workflow 过程：校验输入/target 为 root commit/C 含 workflow+seq==seq+1/tag 格式与不存在 → `git archive --format=zip HEAD -- . ':(exclude).github' ':(exclude)savesync-archive-seq.txt'` → `split -b <part_mib>MiB` → `<seq>-SHA256SUMS.txt` → 每片 `0<size<2GiB`、≤999 片 → **v3：先 API 建 `refs/tags/<tag>`→C → `POST /releases` 建 draft 并从响应取 id → python3 流式上传资产并校验（name/size/state/digest）→ `PATCH draft=false` 发布 → 核对 `releases/tags/<tag>` + `ls-remote` tag==C**（run success 时 release 必为 published 且资产齐全；工作流不 push 分支/不改 main；依赖 python3 标准库 + gh API，curl 不再需要）；失败 trap 删除同名 release（含 draft/已发布），仅当 tag 指向 target 才删 tag。
9. **合并恢复**：下载同一 Release 的**全部**分片 + `SHA256SUMS` → 校验（`sha256sum -c <seq>-SHA256SUMS.txt`）→ 合并（Windows cmd：`copy /b 0-part-001.zip+0-part-002.zip+0-part-003.zip save.zip`；Git Bash/Linux/macOS：`cat 0-part-001.zip 0-part-002.zip 0-part-003.zip > save.zip`）→ 校验合并后 zip → `unzip` → 放到 `<游戏目录>/saves/<存档名>/`（先备份；`level.dat` 在根）→ `voxy/` 按原规则重建（zip 不含）。手工恢复没有 `.git`；用于同步/多人轮玩推荐用 ADOPT 或按 DEPLOYMENT 重新接入。
10. **其他设备（ADOPT）**：门禁预检读远端 seq/main（不 fetch 全仓；`ArchiveRemote.read`）；`remoteSeq > localSeq` → `ArchiveMismatchScreen`（存档名、remote seq、local seq、警告）：「取消（返回存档列表）」（不改任何东西）或「强行覆盖本地并继续」→ 入队 `ADOPT` → worker `git clone --depth 1 --single-branch --branch <branch>` 到 `<gameDir>/savesync-archive-tmp/<repoKey>-<runId>`（不改写旧本地仓）→ 校验 clone HEAD==remoteMainSha/seq==remoteSeq/单提交 root/非空 → **旧存档整目录备份**到 `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>` → 换入 clone → 校验 → `COMPLETED` → 托盘通知。任一步中断可续；失败尽量回滚旧存档并 `FAILED`；**确认后不可取消**；备份不自动删除。成功后 local seq=remoteSeq、HEAD=remoteMainSha、clean；下次预检相等 → 正常门禁。
11. **门禁顺序**：⓪ **活跃 archive op（任何非终态）→ `ArchiveBlockScreen`（最高优先级；即使 `archive.enabled=false`/`autoPull=false`/`enabled=false` 也挡）**：标题「该存档正在归档重开，不能进入」（窗口 `SaveSync · 归档重开进行中`）；正文「存档 [X] 正在归档重开（<模式中文>，阶段：<中文阶段>）。不能进入，也不可打断。」+ 归档序号/tag/进度 + 说明；按钮只有「返回存档列表」；不 startSync、不 openWorld；① `CANCEL_PENDING`；② 活跃写者 helper 冲突；③ 未完成 journal（原顺序）；④ 若 `archive.enabled=true` 且原门禁会运行（`enabled && autoPull`）：先进 `ArchiveCheckingScreen`（窗口 `SaveSync · 归档重开 · 存档[X] · 世界尚未打开`；标题「正在检查归档序号…」；「取消（返回存档列表）」）；后台只读预检 `ArchiveRemote.read` → `remoteSeq > localSeq` → `ArchiveMismatchScreen`（窗口 `SaveSync · 远程已归档重开`，主标题「远程已归档重开（归档序号不一致）」；「取消（返回存档列表）」/「强行覆盖本地并继续」）；相等/均 0/缺失 seq → 正常门禁；读取失败/超时 → 交回原门禁（不误开）；预检期间取消 → 回列表不打开；⑤ 原同步门禁。`archive.enabled=false`：命令禁用，仍识别 active op 并挡，不做 seq 预检/不提示 ADOPT。`autoPull=false`：不做 seq 预检，但 active op 仍挡。
12. **失败/空号/续跑**：`ArchiveOp` **没有独立 `outcome`/`unknown` 字段**——结果用 `phase`+`failureReason`/`message` 表达：`COMPLETED` 成功；`FAILED` 明确失败（写 `failureReason`、托盘/日志）；**超时/被杀/可重试网络失败 = 保持 active 原 phase、不写失败结论**，保存 state 退出，下次续。`FAILED` 为终态不自动续，重新执行命令重试；强推前失败保证 main 未动（强推后按 `ls-remote`/state 判断）。**游戏进程存活时 worker 不设超时**；**退出后**从下一步起每步/每片/每轮询超时 `[archive].chunkTimeoutSeconds`（默认 1800 秒，60–7200）；超时只保存 state（active 原 phase）退出。`worker.lock`（pid/startedAtMs）保证单 worker；队列按 `createdAtMs` 升序串行；无待办退出；mod 的 `ArchiveLauncher.ensureWorker` 负责在确认/覆盖时及游戏启动扫描到非终态 op 时拉起（core 不自动拉起）；**游戏完全关闭后无守护进程**，下次启动续；token 用文件最稳。

### 权限与仓库设置（摘要）

- **token**（fine-grained PAT，仅 Structure-1 仓）：**Contents: Read and write**（push/force push/读 Release）、**Actions: Read and write**（workflow dispatch/查 run）、**Workflows: Read and write**（workflow 文件相关）、**Metadata: Read**（基础只读）。**不需要** Administration、Secrets、Variables、Pages、Packages、Pull requests、Issues、Environments、Deployments 等。
- **`GITHUB_TOKEN` 只在 workflow 内使用**（workflow `permissions: { contents: write }`；先建 tag→C、创建 draft Release 并取响应 id、流式上传、发布）；**PAT 不传入 workflow**（workflow 不引用 secrets/PAT；`actions: read` 也不需要——查 run 是 worker 用 PAT 做的）。
- **仓库设置**：Actions 已启用（允许本仓 workflow/`allowed_actions=all`）；**Workflow permissions = Read and write**；**`main` 不能有禁止 force-push 的保护**；默认分支 `main` 含 `.github/workflows/savesync-archive.yml`；每个归档提交 C 保留 `.github`（zip 不含）。**模组源码仓不保留该 workflow**：模板/参照在 `scripts/archive-workflow/savesync-archive.yml`（workflow-h 维护），生效副本在 Structure-1 的 `.github/workflows/`。
- **公开性**：Structure-1 是公开存档仓 → **Release、tag、zip 附件公开可下载**（zip 即存档快照）；token 不写 release/notes/附件/日志/argv/state。

### 限制（摘要）

- GitHub 托管 `ubuntu-latest` runner 磁盘实测 `/dev/root` 145G total / 85G avail（checkout 后；2.19 GB 快照峰值约 6–8 GB，余量充足）；**每次 run 先 clone 默认分支（当前约 1.75 GB）再 fetch target**（小树也要数分钟）；当前规模（Structure-1 受管约 2,088.84 MiB / 4,231 文件）默认 `part_mib=1800` 预计 **2 片**（archive 约 2 GB 级）。
- Release：**单附件 < 2 GiB**（workflow 断言每片 `< 2,147,483,648` 且 ≤ part_mib；`part_mib` 1–1999）、**单 release ≤1000 附件**（分片 ≤999 + SHA256SUMS）；workflow **`timeout-minutes: 120`**（自设）；同名 tag 串行；同名陈旧 draft/tag 会让后续同名归档被拒；`actions/checkout@v4` 未 pin SHA；公开仓标准 runner 免费、受账户并发限制；fine-grained PAT 有过期。
- 不自动 stash/commit 脏工作区；不改写非目标存档；强推前失败不改 main；不保留 backup 分支；zip 不是可继续同步的 git 仓库；**真实 Structure-1 正式归档/Release/Actions/force push 仅在 lead 批准后做**——自动/mock 验证 ≠ 真实 GitHub 端到端（实测范围见 [ARCHIVE-TEST-REPORT.md](docs/ARCHIVE-TEST-REPORT.md) 与最新报告）。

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
| `ERROR`（`FETCH_FAILED`/`AUTH_MISSING`/`AUTH_FAILED`/`GIT_NOT_FOUND`/`GIT_TIMEOUT`） | 无法联网/认证/找不到 git；工作区未被改动。`FETCH_FAILED`/`GIT_TIMEOUT` 的标题为「**无法连接 GitHub**」 | 检查网络、token、`PATH` 里的 git 后「重试」；或「返回存档列表」。仅这类 fetch/认证阶段错误可「仍要进入（不同步；本次退出后不自动推送）」。离线进入后若本地有改动，退出时不会自动推送、**不启动 helper**，需之后 `/savesync push` |
| **门禁 20 秒超时**（不是状态机状态） | 更新检查在 `startupTimeoutSeconds` 内未完成，自动中止后台操作；**不打开世界** | 显示「**无法连接 GitHub**」警告（含「N 秒内未完成更新检查，请检查网络后重试」），只能「重试」（新计时周期）或「返回存档列表」；**没有「仍要进入」**。检查网络/代理/仓库大小，必要时调大 `startupTimeoutSeconds` |
| **用户取消**（不是状态机状态） | 在取消确认框点「中止并返回存档列表」；本次同步被取消、迟到结果被忽略；**不打开世界** | 回到存档列表；已应用的更新保留（不回滚）。可重新点「玩」重试（新计时周期） |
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

日志：`<游戏目录>/logs/savesync.log`（`[CORE]` 为同步过程，`[INFO]/[WARN]/[ERROR]` 为摘要）；`<游戏目录>/logs/savesync-helper.log`（独立 helper 进程的日志：`STAGE=WAIT/GAME_EXITED/SYNC_BEGIN/SYNC_DONE/DONE`、`traySupported=true|false`）；游戏日志 `logs/latest.log` 里有 `[SaveSync]` 行（聊天/摘要）与 `de.sa.SaveSyncMod` 加载行。排查前先 `/savesync config` 看生效配置、白名单归一化结果与 token 来源。

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 标题界面没有 SaveSync 按钮 / 门禁不出现 | `enabled=false`、`ui.showTitleScreenButton=false`、模组未加载、Mixin 未注入（其它模组冲突/目标签名变化，`require=0` 会静默跳过） | 查 `latest.log` 是否有 `SaveSync loading …`、`SaveSync 0.1.0 (savesync)`；`/savesync config` 看 `enabled`；仍不行用 `/savesync pull` 手动（世界内对当前存档不可用，需在标题前/退出后处理） |
| `/savesync list` 里存档是「未接管 · 无 `.git`」 | 存档目录没有 `.git` | 模组不会自动 `git init`；先手工 `git init` 或从 `Structure-1` `git clone`，配好受管 remote 后才受管 |
| 存档是「未受管 · 远程不在 allowlist」 | `origin` 的 fetch 或 push URL 不在 `managedRemotes`（写法不同/多了 `pushurl`/SSH 与 HTTPS 混用） | `/savesync config` 看归一化后的白名单；`git -C "<存档>" remote -v` 核对 fetch 与 push URL 都命中；必要时把正确 URL 加进 `managedRemotes`（重启/新操作生效） |
| 受管 0 / 明明 origin 对却没识别 | 白名单写错（例如把 `save-sync-mod` 当默认仓）、误把源码仓克隆进 `saves/`、URL 带 userinfo | 源码仓是 known-public，默认禁写；把它从 `saves/` 移走，或改回存档仓 URL |
| 显示「公开/禁写仓库」 | 命中了 `pushBlockedRemotes`，或它是 known-public 的模组源码仓且 `allowPublicRemoteSync=false`（默认） | 这不是故障，是防误推保护；不要把存档推到源码仓。若确需放行 known-public（不推荐），显式改开关并确认 |
| 门禁停在“正在检查并同步存档…” / 20 秒后弹「无法连接 GitHub」 | 网络慢/远端不可达/大仓库首次拉取，20 秒内没完成更新检查（`startupTimeoutSeconds` 默认 20，**不是** `fetchTimeoutSeconds` 300） | 看 `savesync.log` 的 `打开前更新检查超时（N 秒）：已请求中止后台操作…` 与 `[CORE] [STARTUP] fetch …`；恢复网络后点「**重试**」（新计时周期）；或调大 `startupTimeoutSeconds`（5–300）；也可点「取消」→ 确认「中止并返回存档列表」。超时/取消都**不会打开世界**，已应用的更新保留、不回滚 |
| 点了「取消」出现确认框，想继续等 | 取消需确认，确认框期间**暂停计时** | 点「**继续等待**」回到同步界面，从**剩余时间**继续倒计时（不重置）；点「中止并返回存档列表」则中止并回列表，不打开世界 |
| 重试时出现标题「上一同步操作仍在收尾（BUSY）」 | 上一轮取消/超时后的后台操作还没完全退出 | 稍候再点「重试」：每次重试都会开新的计时周期；不会卡死。`savesync.log` 有 `打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [存档]` |
| 退出游戏后没看到右下角托盘通知 | 托盘不可用/无桌面会话/headless；Windows 专注助手或通知设置拦截；`[helper].enabled=false`；`autoPush=false`/`enabled=false`；`autoPull=false` 或门禁离线跳过（不启动 helper）；helper 启动失败；未进入受管世界 | 先看 `logs/savesync-helper.log`：`STAGE=…`、`traySupported=true|false`、`helper 已启动：pid=… pollSeconds=…`；**没有气泡也可能已成功推送**（看 `STAGE=SYNC_DONE/DONE` 与 `logs/savesync.log` 的 `推送：成功`）。`autoPull=false` 时不启动 helper 属设计限制，退回标题仍会进程内 autoPush |
| helper 日志里 `STAGE=…` 怎么看 / 如何确认 helper 是否工作 | helper 独立 JVM，运行在后台，不影响游戏 | 进入受管世界后 `logs/savesync.log` 应有 `helper 已启动：pid=… pollSeconds=… repo=… 日志=…`；`logs/savesync-helper.log` 依次出现 `STAGE=WAIT` →（游戏退出后）`GAME_EXITED` → `SYNC_BEGIN` → `SYNC_DONE` → `DONE`；退出码 0=成功/无需推送、1=失败且本地保留、2=参数/配置非法、3=未预期异常 |
| 托盘显示「无需推送」 | helper 退出时没有可提交/可推送的变化：例如本次进入世界后没有改动存档、你已在世界内手动 `/savesync push`、或之前已补推完成（正常） | 无需处理；以 `logs/savesync-helper.log` 的 `STAGE=DONE`/`NO_CHANGES` 为准。若你预期有改动，核对 `git -C "<存档>" status --short` 与 `logs/savesync.log` |
| 同一存档出现两个 helper / 重复通知 | 正常流程只有一个 helper（mod 按存档绝对路径在本局会话内去重，且 helper 存活时退出世界会跳过进程内 autoPush）；**没有跨进程锁**——手工再启动一个 helper、或 helper 异常死亡后又进入世界并重启新 helper 时，可能出现重复通知或后到者失败 | 不要手工为同一存档再启动 helper；退出游戏后等托盘/日志确认。后到者失败时本地提交保留（exit 1），不会丢数据/强推，下次启动或 `/savesync retry` 补推 |
| 退回标题屏幕后还没推送，就点了别人接手 / 关了游戏 | **新流程**：helper 存活时退回标题**不推送**，要等游戏进程退出由 helper 推送（这是为了让“旧游戏退出后 helper 推送中”的冲突保护可生效） | 换人前**退出游戏**并等托盘「同步成功」/`STAGE=DONE`；若想继续玩，直接再点同一存档即可（自有 helper 不挡、不重复启动） |
| 新游戏点同一个存档，弹出「存档正在后台同步推送」 | 旧游戏进程退出后，遗留的 helper 仍在后台提交/推送（活跃写者：外部 `WAITING`，或任意 `GAME_EXITED`/`SYNC_BEGIN`/`PUSHING`，含本进程 resume helper） | 选「等待（返回存档列表）」等 helper 完成后再进；或「取消后台推送」→「正在请求取消后台推送…」（先清进程树+只读对账；主等 4 秒，必要时宽限至 8 秒）→ 结果：仅当 ack `CANCELLED` 且 journal 终态 `CANCELLED` 显示「后台同步已取消」；远端已包含则「后台同步已完成」（`ALREADY_DONE`）；总等 8 秒仍未确认 → 「取消后台推送未确认」，仍禁止进入、可「重试取消」或返回（journal 可能保持 `CANCEL_PENDING`，下次显示「上次取消尚未完成」）。取消只中止当前/后续批次，已推批次与本地提交保留。见 [USER-GUIDE](docs/USER-GUIDE.md#后台推送期间再次进入同一存档冲突保护) |
| 点存档弹出「**分片推送未完成**」（已推 k/N 批，剩余 m 批…） | 上次 helper 分批推送超时（`TIMED_OUT`）/被中断/失败/异常退出（`ACTIVE` 但 helper 已死），且当前无活跃 helper | 「继续推送并返回」：后台启动 resume helper 续推剩余批次（立即回列表；再点该存档会进冲突界面，可等待或取消）；「取消推送」：把计划标 `CANCELLED` 回列表、不打开世界（下次正常门禁）；Esc 返回不改 journal。已推批次不可撤回、本地提交保留、下次正常门禁可能补推剩余本地提交。见 [USER-GUIDE](docs/USER-GUIDE.md#分片推送未完成与上次取消尚未完成journal) |
| 点存档弹出「**上次取消尚未完成**」 | journal 处于 `CANCEL_PENDING`（取消请求已发但未确认完成/上次取消超时；优先级最高，先于冲突界面） | 点「继续取消并返回」：helper 活跃则再发取消并最多等 `cancelSeconds`（20–180 秒，按剩余字节）；helper 已退出则标 `CANCELLED`；无论结果都回列表、不打开世界。再次超时保持 `CANCEL_PENDING`，下次点击仍显示本界面。Esc/等待中离开也仍保持待确认 |
| 退出游戏后过了约 15 秒才推送/才出托盘 | 正常：helper 每 `[helper].pollSeconds`（默认 15 秒）轮询父进程；父进程退出后立即处理，但检测最多需要约一个轮询间隔 | 等托盘/`logs/savesync-helper.log` 的 `STAGE=GAME_EXITED`；想更快可调小 `pollSeconds`（5–120） |
| 托盘显示「后台推送超时，未完成批次已保留」/ helper 因总超时退出 | helper 同步总耗时超过 `[helper].timeoutSeconds`（默认 3600 秒，从实际开始同步起算，不含等待游戏退出）；已自动 `cancelRunning` 并落盘 journal `TIMED_OUT` | 已推批次保留、本地提交保留；重新打开该存档会显示「分片推送未完成」→「继续推送并返回」或「取消推送」；网络慢可调大 `timeoutSeconds`（60–86400）。注意：重新打开时若先走了正常门禁，`autoPush`/`AHEAD` 也可能补推剩余本地提交 |
| helper 推送失败（exit 1） | 网络/token/远端前进（`NON_FAST_FORWARD`）等；已成功推送的批次**不会回滚** | 看 `logs/savesync-helper.log` 的错误与“本地提交保留”提示；修好网络/token 后重启游戏（启动补推）、重新打开该存档让门禁补推，或在别的世界 `/savesync retry <存档>` |
| `/savesync pull|push|retry|init` 被拒绝：“有后台 helper 正在处理（阶段…，helperPid=…）；为避免读写冲突…” | 该存档有存活的非终态 helper（旧游戏退出后还在后台推送，或本局自己的 helper 正在等待/收尾）；存档管理界面同理会禁用按钮 | 等托盘/`savesync-helper.log` 的 `STAGE=DONE` 后重试；或在门禁冲突界面「等待」/「取消后台推送」；启动补推遇到外部活跃 helper 也会跳过（日志 `启动补推跳过：后台 helper 正在处理该存档…`），不会并发写 |
| 其他 PCL 版本的存档不出现在 `/savesync list` | 2026-12-30 起 `[scan].includePclVersionSaves` 默认 **`false`**（只扫当前实例 + `extraSaveRoots`） | 需要时把 `includePclVersionSaves` 改为 `true`（扫 PCL 同级 `versions/*/saves` 与 `<gameDir>/versions/*/saves`），或把对应 `saves` 目录加进 `extraSaveRoots`；再 `/savesync scan` |
| `autoPull=false` 时没有 helper/托盘通知、强杀后也没自动补推 | 门禁不拦截 → 不会在进入世界时启动 helper（设计限制） | 退回标题/正常退出世界仍有进程内 `ServerStoppedEvent` autoPush；强杀/崩溃需下次启动（启动补推）或手动 `/savesync push`/`retry`。想用 helper 请保持 `autoPull=true` 且 `enabled=true`、`autoPush=true`、`helper.enabled=true` |
| 报 `AUTH_MISSING` | 没配 token（注意：**即使 Structure-1 公开，模组 HTTPS 访问也要求 token**）、token 文件在扫描根内被拒绝、文件为空/只有注释/超 8 KiB/含空白、或占位符 | `/savesync config` 看 token 来源与警告；按[Token 节](#token-放在哪里需要什么权限)放置；确认文件不在 `saves/` 内 |
| 报 `AUTH_FAILED` | token 过期/无权限/只读 token 却要 push/被限仓 | 到 GitHub 检查 fine-grained token 是否对 `Structure-1` 有 `Contents: Read and write`（只 pull 用 Read-only 即可）；是否只授权了 Structure-1（不要把权限给源码仓）；重新生成并更新文件/环境变量 |
| 报 `GIT_NOT_FOUND` / 探测失败 | `PATH` 没有 git 或损坏 | 装 Git 2.x，确保启动游戏的进程能 `git --version`；`gitExecutable` 是保留键不生效 |
| 报 `FETCH_FAILED` | 断网、DNS/代理、GitHub 不可达、远端不存在/无权限 | 检查网络/代理；`git ls-remote <remote>` 手工验证；恢复后重试（或离线进入，但退出后不会自动推送） |
| 退出后没有自动推送 | helper 存活时需**退出游戏进程**后才推（只退回标题不推）；强杀/崩溃时 helper 已启动仍会补推；`autoPush=false`/`enabled=false`；离线跳过会话；`autoPull=false` 或 helper 启动失败/已死但进程内兜底也未触发；存档非受管或不在扫描快照；上次 push 失败 | 看 `logs/savesync.log`（`退出世界：本存档 helper 仍存活…跳过进程内 autoPush` / `世界已关闭，开始后台自动提交与推送…`）与 `logs/savesync-helper.log`；确认已**退出游戏**；`/savesync status` 看“最近操作”；`/savesync push <存档>` 或 `retry`；新加入的存档先 `/savesync scan`/重开世界列表刷新；`autoPull=false` 强杀场景只能下次启动补推或手动 |
| 退回标题界面没看到“推送成功”/没有立即推送 | **正常**：helper 存活时退回标题不推送，等游戏进程退出后由 helper 推；聊天栏也不显示（玩家不在世界内） | 退出游戏，等右下角托盘「同步成功/无需推送」或 `logs/savesync-helper.log` 的 `STAGE=DONE`。只有 helper 未启动/已死时才是进程内兜底（看 `logs/savesync.log` 的 `推送：成功`）。重新进世界可用 `/savesync status` 看“最近操作” |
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

> 开始玩之前在群里说一声并先同步 → 玩完**保存并退回到标题屏幕，再退出游戏**（helper 存活时它要等游戏进程退出才推送）→ **等托盘通知/日志确认推送成功**（`logs/savesync-helper.log` 的 `STAGE=DONE`，或兜底场景下 `logs/savesync.log` 的 `推送：成功`；也可用 `git ls-remote` 核对远端 `main`）→ 再由下一个人打开。如果你退回标题后立刻又点了同一存档，SaveSync 会认出这是自己的 helper 而正常放行；如果是**另一个新游戏进程**来点，旧 helper 还在推送时会先弹冲突界面（见 [USER-GUIDE](docs/USER-GUIDE.md#后台推送期间再次进入同一存档冲突保护)）。

如果有人没同步就本地开玩、或两台设备同时写，历史会 `DIVERGED`；模组会拒绝自动处理、不会静默覆盖任何一边。请先备份再手工处理。详细双设备流程见 [docs/USER-GUIDE.md](docs/USER-GUIDE.md#两台设备轮流玩)。

### 其它边界

- **仅单人集成服务器（客户端）自动同步**：自动拉取门禁（客户端 Mixin）、进程内自动推送（`ServerStoppedEvent` 监听器在客户端专属类里）与 helper 启动都面向单人客户端；专用服务器可加载模组并注册命令，但不自动同步、不启动 helper；非集成服务器/Realms 不适用。手动 `/savesync` 命令仅在集成服务器/单人世界内可用（标题界面不可用）。
- **PCL 跨版本扫描默认关闭**：`[scan].includePclVersionSaves=false`（2026-12-30 新默认）。默认只扫当前实例 `saves/` + `extraSaveRoots`；其他 PCL 版本的存档不再自动出现在 `/savesync list` 或门禁判定里。需要时显式改 `true`（或把对应目录加进 `extraSaveRoots`）；旧配置文件若保留 `includePclVersionSaves = true`，仍按 true 生效，请自行确认或改为 `false`。
- **20 秒门禁预算**：`[git].startupTimeoutSeconds` 默认 20 秒是**等待更新检查的总预算**（不是 Git 单命令 `fetchTimeoutSeconds`=300 秒）。大仓库首次拉取/慢网/代理慢可能在 20 秒内完不成 → 显示「无法连接 GitHub」；可重试或调大该值（5–300）。超时/取消**不打开世界**、**不回滚已应用的更新**；取消/超时后迟到的结果被忽略，`worldActive` 不残留；取消确认期间暂停计时，选「继续等待」从剩余时间继续。
- **正常推送由 helper 执行（2026-12-30 最终流程）**：helper 启用且**仍存活**时，退回标题只完成“停服/存盘/释放 session.lock”，**不做进程内推送**；等**游戏进程退出**后由独立 helper `autoPush`。只有 helper **未启动或已异常退出（终态）**时，才由进程内 `ServerStoppedEvent` autoPush 兜底（退回标题即收尾）。`autoPush=false`/`enabled=false` 不自动推送（也不启动 helper）；离线跳过不推、不启动 helper。
- **helper 的启动前提**：只有门禁在线放行并成功进入受管世界、且 `enabled=true && autoPush=true && helper.enabled=true` 才启动。`autoPull=false`、`enabled=false`、`autoPush=false`、离线跳过（「仍要进入」）、未受管世界、`openWorld` 失败都**不会启动 helper**；`autoPull=false` 或 `helper.enabled=false` 时退回标题/正常退出世界仍有进程内 autoPush 兜底（**强杀/崩溃则无人补推**，需下次启动或手动 push/retry）；`autoPush=false`/`enabled=false` 无自动推送。
- **helper 无跨进程锁**：模组只按存档绝对路径在**本局会话内**去重（同存档只启动一个）；core 只有进程内每存档锁，**没有跨进程文件锁**。两个 helper 同时为同一存档收尾时：先到者推送成功，后到者通常无变化或 `NON_FAST_FORWARD`/`PUSH_FAILED`（本地提交保留、exit 1）；可能重复通知，但不会丢数据、不会 force push、不回滚已推提交。不要手工再为同一存档启动第二个 helper。
- **托盘通知需要桌面会话**：helper 的右下角通知使用 AWT `SystemTray`，需 Windows 交互式桌面会话；headless/无托盘/服务端只写 `logs/savesync-helper.log`（`traySupported=false`），不影响同步结果或退出码；`--tray false` 不通知也不停留。Windows 专注助手/通知设置/勿扰模式可能抑制托盘气泡；气泡可能包含存档名/提交数（见 [SECURITY.md](docs/SECURITY.md)）。helper 与游戏是**不同 JVM**：游戏退出（含强退/崩溃）后 helper 仍会运行到收尾（dwell 默认 6 秒后退出）；helper 自身被杀/启动失败时本地提交保留，靠下次启动/手动 retry。
- **helper 只推磁盘上已保存的数据**：强杀/崩溃时尚未落盘的世界改动会丢失，helper 不做存档修复；它检测到父进程退出后会提交推送当时磁盘上的工作区。仍建议正常保存退出。
- **`[helper]` 与 `[general]` 的联动**：`autoPush=false` 视为关闭自动推送（不启动 helper，也不做进程内退出自动推送）；只保留手动 `/savesync push`/`retry`。`[helper].enabled=false` 只关闭 helper，进程内 autoPush 仍生效。`[helper].pollSeconds` 越小越及时，但轮询越频繁（5–120，默认 15）；`[helper].timeoutSeconds` 是单次同步总时限（60–86400，默认 3600；从实际开始同步起算、不含等待游戏退出），不是“等游戏退出”的时限。
- **分片推送 journal 的位置与边界（T14）**：`<存档>/.git/savesync/push-journal.json` 在 `.git` 内、不进工作区、不被提交、不含存档内容/token；随 `.git` 走（删 `.git`/换机/仅拷工作区不会带走）；终态 `COMPLETED`/`CANCELLED` 留在磁盘但不再挡门禁。**不要手工编辑 journal**；若 `.git/savesync/` 被删，未完成记录丢失 → 门禁按正常流程处理（已推提交不会重推，剩余本地提交可能被正常 autoPush 补推）。续推 helper 与正常 helper 一样会按当前配置/排除/分批规则提交并推送剩余工作区改动。
- **journal 界面/续取消的等待**： 「继续取消并返回」最多等 `cancelSeconds`（20–180 秒，按剩余字节）；超时保持 `CANCEL_PENDING` 回列表，需下次再点继续取消；「继续推送并返回」的 resume helper 总时限按 `resumePushSeconds`（30–3600 秒）计算；两者都不阻塞渲染线程、都不自动打开世界。取消/超时**不会回滚已推批次或已应用拉取**；已创建的本地提交保留；下次正常门禁/autoPush/`--resume` 可能补推剩余本地提交（彻底不自动推设 `autoPush=false`）。
- **D 盘原始存档 `…\versions\1.21.1-NeoForge_21.1.268\saves\联机` 已于 2026-12-30 18:22–18:24 适配**：先全量只读备份到 `D:\save-sync-backup-20261230\联机`，仅新增 `.git` 与 `.gitignore`，原 4294 文件全量 SHA-256 未变；正式实例已装最终 jar `C88F1EC6…` + token，**未首次启动正式游戏**。不要重复执行适配/不要 `reset`/`clean`；回滚与执行记录见 [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) 与 `test-logs/d-adapt/report.md`。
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
- **shutdown hook 有界**：退出游戏时最多等 20 秒（+1.5 秒收尾）。helper 存活时通常没有进程内推送任务，退出很快；兜底场景（helper 未启动/已死）若进程内 autoPush 还在跑，超过 20 秒会被中断、本地提交保留，下次启动/`retry` 补推；helper 存活时它在游戏进程退出后继续推送。任务管理器强杀/系统关机超时不会保证未完成的 push 完成，但不会丢本地提交。
- **冲突保护只覆盖同机同 `gameDir`**：`<gameDir>/config/savesync/helpers/` 的本机状态只在同一 Windows 用户、同一游戏目录内生效；两台不同实例/不同游戏目录（含两台电脑）不互通，单写者约定仍适用。`autoPull=false`/`enabled=false` 时仍会先查冲突（若旧 helper 活跃则弹冲突界面），但进入后不启动新 helper。冲突检查要求该受管存档已在扫描快照中（未受管/未扫到不拦截）。
- **归档重开（T20）的边界**：worker 访问 GitHub API 走系统代理时，**Windows 上 worker JVM 自动追加 `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT`**（`ArchiveLauncher`；无需配置；Linux/macOS 不加）；企业自签 CA 仍失败时设 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=<路径>` 或把 CA 导入系统信任库（`test-logs/mod-h-tls-probe.log`：无参数 PKIX 失败、加参数 `TLS_PROBE_OK status=200`）；强推会把 `main` 重写为单提交 C（旧历史不再在 main 上；归档 Release zip 是恢复依据、tag 指向 C；不保留 backup 分支）；公开仓的 Release/tag/zip 公开可见；其他设备需 ADOPT（自动备份旧存档到 `<gameDir>/savesync-archive-backups/`，确认后不可取消、备份不自动删除）；`savesync-archive-seq.txt` 缺失/非法按 0；失败可能留空号；zip 排除 `.git`/`.github`/seq/voxy/受管排除，**不是** git 仓库；worker 在游戏完全关闭后无常驻守护，下次启动游戏才续；父进程存活时不设超时、退出后每步 `chunkTimeoutSeconds`（默认 1800，60–7200）；GitHub runner 磁盘实测 145G total / 85G avail（checkout 后）、单附件 <2 GiB、单 release ≤1000 附件、workflow `timeout-minutes: 120`；同名陈旧 draft/tag 会拒绝后续同名归档；**真实 Structure-1 正式归档/Release/Actions/force push 仅在 lead 批准后执行**（实测范围见 ARCHIVE-TEST-REPORT / E2E-REPORT）。
- **真实 GitHub HTTPS 的模组运行时端到端**尚未验证（E2E 用本地 bare remote；真实 HTTPS token 写入由脚本/探针证明）。

---

## 已知未验证项

严格区分「有日志证据」与「未验证」；以下条目在最终验收前属于**未验证/待复测**，不要对外宣称已通过。**最终以 [docs/TEST-REPORT.md](docs/TEST-REPORT.md)（v1.1，2026-12-30 18:15）、[docs/E2E-REPORT.md](docs/E2E-REPORT.md)（§14，e2e-h 最终版为准）、[docs/HELPER-NOTES.md](docs/HELPER-NOTES.md) §10、`docs/logs/build-release.log` 最新段为准**（本节截至 2026-12-30 18:20）。

1. **⚠ 慢推取消的最终 jar 实机复测（BLOCKED by lock screen / 未执行）**：E2E 在旧候选 `EC4F24BC` 上发现慢 `pre-receive`（180 s）取消后 `git push` 未终止、hook 结束后远端仍更新（发布阻断 bug）；**已修复**（递归杀进程树 + 只读对账 + `outcomeUnknown`），**自动化回归 G-03/G-04 PASS**（`run-g5-180549`：G-03 等过 hook 远端/origin 不变+无残留进程+重试成功；G-04 post-receive 对账为已推送+重试 noChanges 不重推）。**最终 jar `C88F1EC6…` 的 180 s 慢推取消实机复测 = BLOCKED/未执行**：18:11 已装 slow hook 并起 A/helper（helper 11204 `WAITING`、`traySupported=true`），但 18:13 起桌面持续锁屏 → 按约定停止 UI 输入；e2e-h 18:36 按 lead 指示**安全收尾**（仅终止测试 helper 11204 / Minecraft 21968、移除 slow hook、清 helper state、SyncE2E reset+clean 至 `7d786a56`、无 game/helper 进程残留、E 约 846MB）；解锁后可按 E2E-REPORT §15.4 重新准备再跑。`outcomeUnknown` 无真实网络故障端到端。**不得写“取消实机全部 PASS”**；以 E2E-REPORT §15.7–§15.8 为准。
2. **T10–T14 新功能真实客户端 E2E 的已覆盖/未覆盖范围（[E2E-REPORT §14–§15](docs/E2E-REPORT.md) 18:36 终稿）**：**已实机 PASS（旧候选 `5CC9F63F`/`5E9E1F12`/`EC4F24BC`）**：fresh-install 默认配置生成（旧 FE21/5CC9 首启 NPE 已修）、N1 默认扫描、Config 翻译、T10 门禁 20 s（倒计时/进度条/取消确认/继续等待/取消中止/超时「无法连接 GitHub」；AUTH_MISSING 错误屏）、helper 独占独立推送（`trayShown=true` 仅日志）、冲突界面/等待/再次冲突/取消 ack/返回/重新进入 UI；**最终候选 `C88F1EC6…`（18:08:43 / 392,151 B）实机已完成**：**fresh-config PASS**（18:09:04 生成默认 TOML 8327B：`includePclVersionSaves=false`、`sameCommit/behind=confirm`、`startupTimeoutSeconds=20`、helper `enabled=true/pollSeconds=15/timeoutSeconds=3600`）、**A 自动拉取 + helper 启动 PASS**（`e2e-fix-c01`：`BEHIND_CLEAN local=d336b3d0 remote=7d786a56`→`FAST_FORWARDED`→`进入受管世界`；`helper 已启动：pid=11204，parentPid=21968，pollSeconds=15`；state `WAITING_FOR_GAME_EXIT`、`traySupported=true`；18:11:49 世界加载完成）。**未完成/未执行**：最终 jar 慢推取消实机复测（锁屏 BLOCKED）、取消后重开 AHEAD 续推、T14 `TIMED_OUT`→「分片推送未完成」→继续推送并返回→冲突→完成、`CANCEL_PENDING`→「继续取消」、ACK `ALREADY_DONE`/超时-`FAILED` 重试、最终 jar 上 helper 完整正常独占推送（仅启动+WAITING；完整流程已在 5CC9/EC4F PASS）、`isHelperStarted` 终态修复、新 jar 下 PlainWorld/OtherRemoteWorld 实际进入回归（旧 FE21 C PASS 仍有效；新 jar 启动扫描分类正确）。
3. **托盘气泡视觉未验证**：helper 日志 `traySupported=true`、`[NOTIFY] trayShown=true` 仅表示 `SystemTray` 可用且已调用 `displayMessage`；**Windows 气泡是否真正显示未经人眼/截图确认**（cua 仅窗口截图）。headless/无托盘只写日志（`traySupported=false`）。
4. **取消超时强制退出 / 续取消活跃 helper 的 CLI 端到端**：`CANCEL_PENDING`/`markCancelled`/outcomeUnknown、cancel watcher 超预算分支（ack `CANCEL_FAILED`、state `FAILED`、exit 1、journal `CANCEL_PENDING`）由 helper 单测/harness/纯逻辑覆盖；未用真实“卡 >20 s”的 Git 做独立 CLI 端到端；真实客户端「继续取消并返回」待 e2e 复测。
5. **模组运行时经真实 GitHub HTTPS（带 token）对 `Structure-1` 的 fetch/push**：尚未实机验证。真实 HTTPS token 写入由 seeder 的临时 probe 分支推送/删除（`test-logs/seed/probe.log`）与 6 批全量导入（`test-logs/seed/import.log`）证明；E2E 自动同步用本地 bare remote、无 token。
6. **D 盘原始存档的适配**：**已执行**（2026-12-30 18:22–18:24）：备份+`.git`/`.gitignore` 复制+全量校验通过，原 4294 文件未改；正式实例已装最终 jar `C88F1EC6…` 与 token。**未完成**：正式游戏首次启动/运行时自动同步（首次启动会自动生成默认 `savesync-common.toml`，allowlist=Structure-1；真实 GitHub HTTPS 运行时端到端仍属未验证）。详见 `test-logs/d-adapt/report.md`。
7. **真实客户端上的 `autoPull=false, autoPush=true` 兜底**：运行 harness 已覆盖（`autoPull=false` 时退回标题仍进程内 autoPush）；真实客户端未专项实测。
8. **真实客户端上的 `force_merge` 冲突恢复、`DIVERGED`、离线跳过**：core 验收/harness 覆盖 stash 保留与拒绝逻辑；真实客户端分支自动化未全部做。
9. **真实 GitHub API / 仓库配额**：GitHub API 当时对仓库 `size` 返回 0（异常/未更新），故不以 API size 为据；文件数/提交 SHA/禁传路径以本地与 fresh partial clone 核对为准。[docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md)。
10. **多设备真实并发/同时写的冲突处理**：只做单写者约定与本地 bare 双设备模拟，未做公网并发实测；冲突/journal 保护只覆盖**同机同 `gameDir` 同用户**（不同实例/电脑仍靠约定）。
11. **非 Windows 平台**、**专用服务器自动同步**（设计上不支持）、**SSH remote 的认证注入**（未验证；推荐 HTTPS + token）未验证；helper 的托盘在 Linux/macOS 未验证。
12. **e2e 之外的真实存档**：E 盘实验副本已导入且与远端一致；D 正式存档已适配并装入最终 jar/token（见第 6 条），但**未首次启动正式游戏、未在运行时开启自动同步**（待用户启动验收）。
13. **旧包 `FE21ACD6` 的基线复测（2026-12-30）**：A PASS、B PASS（两次）、C PASS、D 基本 PASS（Config 屏分组/选项标题曾显示未翻译 key `savesync.configuration.*` 的 UI 小瑕疵；新 jar 已补 `.translation` + lang 98/98，e2e 已在 `5E9E1F12` 实测 Config 界面全中文 PASS）。旧包结论仅对 `FE21ACD6` 有效。
14. **最终 JAR 审计**：最终 clean build 由 builder-h 执行（159/159、28 suites）；提交清单/体积/合成 canary 夹具排除由 builder-h 审计（见 `build-release.log` 最新段与提交说明）；`test-logs/helper/**/token/` 是**合成 canary 夹具（非真实 token）**、不入库；最终 JAR 的 token 模式独立重扫以 builder/lead 审计为准。

15. **归档重开（T15–T21）——验证范围与未验证项（截至 21:45，以最终报告为准）**：**已实测**：自动化——core archive 单测 16/16（合并 42/42）、`ArchiveWorkerHarnessMain` 9/9 场景/140 checks；mod 单测 88/88、T16 夹具 49/49、TLS 探针 `TLS_PROBE_OK status=200`；独立验收 22/22（`run-archive-final-211215.log`；Contract 5 + Reopen 13 + Adopt 4）+ jar 级 CLI 3/3（`run-jar-cli-211518.log`，jar=`ACD654C0…`）；**真实 GitHub**：run1 `52755356828`（v2）失败于 draft-id bug（worker 失败路径/清理正确、main 未动），v3 修复后 **run2 `52757949599` = COMPLETED**（非 main 测试分支 `archive-e2e`；Release id 503958906、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 一致、`archive-e2e`=C=`adf4db23…`、main `384914aa…` 未变、本地 HEAD=C/seq=1/clean、trayShown=true）；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）。**真实 ADOPT（CLI worker 路径）= PASS**：`ArchiveOldLocal`（旧 HEAD `bc9f08af…`/seq0、25 tracked、old-local-marker）→ 备份 `savesync-archive-backups/ArchiveOldLocal-seq0-20261230-212314`（78 files、含 `.git`、旧 HEAD/seq/marker 哈希一致）→ 换入 C/seq1（旧 marker 不在、单 root、clean）、trayShown=true（`run3-cli-adopt`）；**未验证/未执行**：**全部 UI 实机**（`/savesync archive` 命令/目标=当前世界报错/5s 确认窗/取消/Block 屏/进入；Mismatch/ADOPT 屏；`archive.enabled=false`/`autoPull=false` 边角；托盘气泡视觉）因桌面锁屏（20:13/20:39 起）**未执行（BLOCKED by lock screen）**——已用 `ArchiveStore.enqueueArchive/enqueueAdopt`+`ArchiveWorkerMain` CLI 等价 op/worker 路径而非 UI；真实**正式 main** 归档/强推未做（仅 `archive-e2e` 测试分支；正式 Structure-1 main 仍 `384914a`，仅 v3 workflow 提交）；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；ADOPT 真实失败回滚未实测；`actions/checkout@v4` 未 pin；classic PAT 组合未测；`outcome` 无独立字段；`ArchiveCheckingScreen` 无倒计时、Block 屏无重试/取消（仅返回列表）、Mismatch 无 5 s；**游戏完全关闭后无常驻守护**（下次启动续）；公开仓 Release/tag/zip 公开可见；ADOPT 备份/临时目录耗磁盘；企业自签 CA 需 `JAVA_TOOL_OPTIONS`/系统信任库（Windows 默认自动 truststore 参数）。**不要写“归档重开 UI 实机/正式 main 归档已通过”**；以 `ARCHIVE-TEST-REPORT.md`、`ARCHIVE-WORKFLOW-NOTES.md`、`E2E-REPORT §16`（108,796 B / SHA-256 `BCADCB90…`）、`build-release.log` 最新段为准；**最终 jar=ACD654C0…（与实测候选一致）**；**所有测试产物已清理（seeder-h 21:35–21:40）**：Structure-1 远端仅 `refs/heads/main@384914aa…`、0 release、0 tag、0 其他分支、0 archive refs、workflows=1（SaveSync Archive）；`test-big1`（24×64MiB 场景、约 1.5 GB 资产、release 503972127，run 52759531930）亦已清理；e2e 的 release 503958906/tag/`archive-e2e`/临时 ref 已清；证据 `test-logs/archive-reopen/platform/`。

> 截至最后更新（2026-12-30 21:50）的证据状态：**T1–T14 交付**——最终 jar `C88F1EC6…`（392,151 B）、clean build 159/159（28 suites）、旧包 E2E A/B/C/D PASS、T14 后 E2E 部分范围与未验证项见上文；**T15–T21 归档重开（新增）**——实现/自动化：core archive 单测 16/16（合并 42/42）、worker harness 9/9（140 checks）、mod 单测 88/88、T16 夹具 49/49、独立验收 22/22（`run-archive-final-211215.log`）、jar CLI 3/3（`run-jar-cli-211518.log`）；**真实 GitHub**：Structure-1 main=`384914aa…`（v3 workflow 49,120 B/`a8e74d6d…`；E/D HEAD=384914aa clean）；e2e run2 `52757949599` = COMPLETED（`archive-e2e` 非 main 分支；C=`adf4db23…`、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、Release id 503958906、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、main `384914a` 未变）；**UI 实机（命令/5s/Block/进入、ADOPT）因桌面锁屏未执行（BLOCKED/待解锁）；正式 main 归档/强推未做；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；全量回归/最终 clean build/新 jar SHA/新 main/CI 待 builder/test-h**——不预先写“全部通过”。Structure-1 导入 6/6 批完成（`main = 4678a4d` 历史；现 `384914aa`）；**D 正式实例已装最终 jar `ACD654C0…`（旧 C88 备份在 D backup）；D 联机 HEAD=384914aa clean、原 4,294 文件哈希=备份、含 workflow v3+seq0、token 在 config、无预置 TOML、正式游戏未首次启动**；E 副本 HEAD=384914aa clean；**所有测试产物已清理（Structure-1 远端仅 main@384914aa、0 release/0 tag/0 其他分支/0 archive refs）**。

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
| [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) | E 盘实验存档初始化与 `Structure-1` 导入流程、`-test` 实例验证、**D 盘原始存档适配的已执行记录/回滚**（原计划保留为审批历史）、新设备加入方法、脚本清单 |
| [docs/SECURITY.md](docs/SECURITY.md) | token 威胁模型/存储/权限/脱敏/静态审计项/残余风险/公开存档隐私、GitHub 限制、泄露应急 |
| [docs/SAVE-REPO-IMPORT.md](docs/SAVE-REPO-IMPORT.md) | `Structure-1` 导入实测：6 批、`main = 4678a4d`、4231 文件/2,088.84 MiB、Verify 报告与已知异常项（API size=0 等） |
| [docs/E2E-REPORT.md](docs/E2E-REPORT.md) | 真实客户端 E2E：§12 旧包 `FE21ACD6` A/B/C/D 复测 PASS；§14–§15 候选/最终 jar `C88F1EC6` 实测（fresh-config、门禁 20s、helper、冲突/取消 UI 等；慢推取消最终实机复测因锁屏 BLOCKED） |
| [docs/ARCHIVE-REOPEN.md](docs/ARCHIVE-REOPEN.md) | **归档重开施工契约 v1**：固定名字/常量、单提交 C、ARCHIVE/ADOPT 流程、安全前置、门禁顺序、API、workflow、验收清单 |
| [docs/ARCHIVE-WORKFLOW-NOTES.md](docs/ARCHIVE-WORKFLOW-NOTES.md) | 归档 Release workflow 说明（输入/输出、分片与校验、失败清理、实测证据、权限、限制与排障；workflow-h） |
| [docs/ARCHIVE-TEST-REPORT.md](docs/ARCHIVE-TEST-REPORT.md) | 归档重开独立验收/测试结果（test-h；含 mock API + 本地 bare、测试范围与未验证项） |
| [docs/ARCHIVE-CORE-NOTES.md](docs/ARCHIVE-CORE-NOTES.md) | 归档重开 core/worker 实现笔记（op 字段全表、阶段、超时、ADOPT、测试证据；core-h） |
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
