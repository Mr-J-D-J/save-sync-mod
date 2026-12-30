# 归档重开（Archive & Reopen，T17）独立验收报告

> 作者：test-h（独立验收）；时间：2026-12-30 20:35–21:xx（Asia/Shanghai）；契约：`docs/ARCHIVE-REOPEN.md` v1（T15–T21）。
> 被测源码冻结：`dev.savesync.archive` core-h 20:56:46；`dev.savesync.mod/client` mod-h 21:05:08（仅 `ArchiveLauncher` TLS/truststore 收尾）；测试源码（本报告）21:14 冻结。候选 jar：`acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`（527,719 B，21:14:47，含 core+mod 冻结版）。
>
> **本报告只覆盖 test-h 的独立验收**（本地 bare remote + 独立实现的 JDK `HttpServer` mock GitHub API + 独立 JVM 启动真实 `ArchiveWorkerMain`）。**真实 GitHub Actions / Release 分片/附件/zip 内容由 workflow-h 线上实测**（`docs/ARCHIVE-WORKFLOW-NOTES.md`）；**core-h 自己的 `ArchiveWorkerHarnessMain` 9/9**（`test-logs/archive/run-20261230-205731/`）是开发自测，不替代本报告；**游戏内命令/门禁屏/5s 确认/托盘气泡/实机重开**由 e2e-h 实机（`docs/E2E-REPORT.md`）与 mod 单测覆盖。三者分开标注，不混写为“已通过”。

## 0. 结论摘要

- **独立验收：Archive 组 3 个测试类 / 22 个用例 / 22 PASS / 0 fail / 0 error / 0 skipped**（`test-logs/archive-reopen/acceptance/run-archive-final-211215.log`，BUILD SUCCESSFUL in 1m58s；22 份用例证据 `test-logs/archive-reopen/acceptance/evidence/testh-archive-final-211215/cases/`）。
- **未发现 archive 实现（core-h）或 mod 归档纯逻辑（mod-h）的产品缺陷**。首轮 `run-main-205623.log` 的 7 个失败全部归因为测试侧/并发构建：2 个是 builder-h 20:56:56 重建候选 jar 时清/重编 `build/classes/java/main` 撞上我 20:56:23–20:57:17 的运行（worker 启动即 `ClassNotFoundException`/`未找到 ArchiveWorkerMain 编译产物`），5 个是我的断言/夹具假设错误；逐项见 §4。
- **jar 级独立 CLI（PASS）**：用候选 jar `acd654c0…` 作为 worker 子进程 classpath（`SAVESYNC_ARCHIVE_CLASSPATH=build/libs/savesync-0.1.0.jar`）重跑 `--help`、ARCHIVE 全流程成功、run 失败清理+重试 → `run-jar-cli-211518.log` BUILD SUCCESSFUL 18s、3/3 PASS；另直接 `java -cp build/libs/savesync-0.1.0.jar dev.savesync.archive.ArchiveWorkerMain --help` → exit 0、3158 字节中文用法（`jar-cli-help-211703.txt`）。详见 §2.4。
- **全量回归（test-h 独占运行）**：`test-logs/archive-reopen/acceptance/run-full-211711.log` = **BUILD SUCCESSFUL in 8m 38s；38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**（acceptance 73 + core 39 + helper 20 + mod 88 + Smoke 2；旧 159 基线 +63 tests/+10 suites）→ §6.1。
- **最终 clean build（builder-h）**：`gradlew clean build --no-build-cache` → **BUILD SUCCESSFUL in 8m 31s，exit 0；38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**；最终 jar `build/libs/savesync-0.1.0.jar` 527,719 B / 21:27:18 / **SHA-256 `acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（与候选 acd654c0 字节一致）；`docs/logs/build-release.log` 新段（T15–T21）已记录；验收证据 `test-logs/acceptance/20261230-132721/cases/`（73 份）→ §6.2。
- **真实 Actions 线上实测（workflow-h，独立于本报告）**：真实 run 共 7 次（`docs/ARCHIVE-WORKFLOW-NOTES.md` §10 + `test-logs/archive-workflow/real/run1..run7`）——**run2 `52757949599` success**（e2e 真实归档 1 片 1,951,189B + SUMS 81B，release 503958906，独立 48/48 核对）、**run3 `52757490592` success**（`test-` 前缀 tag、part_mib=1 → 2 片 1,048,576+902,613B + SUMS 162B，下载两片重算 sha、合并 sha=summary、zip testzip/23 files/排除项，34/34 PASS）、**run7 `52759531930` success**（main 全量树 root C `2faf4798…`、part_mib=64 → 24 片 23×67,108,864+11,988,422B + SUMS 1,944B，archive 1,555,492,294B sha256 `f3890b3a…`，release 503972127，package 61s/upload 267s/全 run 449s，34/34 PASS）；run1/run4/run5/run6 为真实失败/清理路径（untagged draft bug→fallback cleanup verified；part_mib=2000 拒绝；source_ref 不存在；tag 已存在拒绝覆盖，均无副作用）；最终远端仅 main@`384914aa…`，releases/tags/archive refs=0。**缺口**：run7 的 24 片本机全量下载重组未完成（release 在下载中 13:37:37Z 被清理；part-001 已核对，其余 404），由 run 内 `unzip -tq` + 重组 sha + API digest 全量对照 + run3/run2 全链下载覆盖。详见 §6.3。
- 限制（未由 test-h 覆盖）：真实 Actions/zip/附件字节、真实 GitHub API 鉴权/权限、真实 Structure-1、游戏内 UI/命令/5s 按钮/托盘气泡视觉、父进程存活时的“不设超时”24h 语义等，见 §7。

## 1. 口径与边界（独立验收 vs 其他角色）

| 角色/产物 | 范围 | 与本报告的关系 |
| --- | --- | --- |
| **test-h（本报告）** | 本地 bare remote + 独立 mock GitHub API（JDK `HttpServer`，127.0.0.1 随机端口，记录全部请求）+ 独立 JVM 真实 `ArchiveWorkerMain`（classpath 仅 `build/classes/java/main` 或候选 jar）；小仓库夹具（含项目真实 `.github/workflows/savesync-archive.yml` 内容） | **独立于 core-h 的 `ArchiveWorkerHarnessMain`**，不复制其脚本/断言；验证 worker 状态机、git 历史/树/staging/force push/本地 reset、release 元数据校验、失败清理、超时/强杀续跑、队列串行、ADOPT 备份/替换/回滚保护、纯逻辑契约 |
| core-h `ArchiveWorkerHarnessMain` 9/9 + JUnit `dev.savesync.archive.*`（16） | 开发自测（mock API + 本地 bare；`test-logs/archive/run-20261230-205731/`；`logs/archive-harness-04.log`、`logs/all-unit-archive.log` 42/42） | 开发自证/单元级；本报告不引用其结论作为独立证据 |
| mod-h 纯逻辑单测 `Archive{ConfirmTiming,GatePolicy,CommandPolicy,Launcher}Test` | 5s 倒计时、门禁/命令策略、启动器参数（`test-logs/t16-mod-unit-tests-standalone.log` 88/88 独立 runner） | 开发自证；本报告 G-05 对同一纯逻辑做**独立断言**（不照抄其单测数值） |
| **workflow-h 真实 Actions** | `.github/workflows/savesync-archive.yml` 真实 dispatch/run、分片 zip（`<seq>-part-NNN.zip`）、`SHA256SUMS`、release notes、tag 指向 C、失败清理；真实 Structure-1 临时 ref/tag 测试（不改 main） | **真实附件字节/zip 排除 `.git/.github/seq`、校验和、真实 Git tag、真实 API 字段/权限/分页/限流**等只能由 workflow-h 线上实测；本报告 mock 仅验证 worker 发出的 dispatch inputs/run 轮询/release 资产名与状态判断，不验证 zip 内容 |
| **e2e-h 实机** | `/savesync archive` 命令输入、5s 按钮、确认窗、门禁 Block/Checking/Mismatch 屏、ADOPT 流程、托盘气泡视觉、重启自动续跑/helper 互斥等 | test-h 未做 GUI 自动化；G-05 仅验证纯逻辑（`ArchiveGatePolicy`/`ArchiveCommandPolicy`/`ArchiveConfirmTiming`/`ArchiveLauncher`），D-03 验证 `enqueueArchive` 的 helper/journal 拒绝 |

**不触网**：mock 仅绑定 `127.0.0.1` 随机端口；git 远端为本地 bare（`E:\save-sync-mod-test\work\<run>\archive\...`）；token 为假 canary（`ghp_ARCHIVEcanary…`）；未访问真实 GitHub、未改 D/E 正式存档。测试全部 `extends AcceptanceTestBase` + `@Tag("acceptance")`：受 E 盘测试根 `assumeTrue` 保护（Linux CI 无 `E:\save-sync-mod-test` 时 skipped，不失败）；自写 git hook 设 POSIX exec 位；`--tray false`；java 用 `java.home`；mock 端口随机、用后关闭；夹具在 `finally` 清理（22 用例运行后 `work/<run>/archive` 无残留）。

## 2. 独立验收实现

### 2.1 新增测试源码（test-h 写作用域）

| 文件 | 作用 |
| --- | --- |
| `src/test/java/dev/savesync/acceptance/ArchiveMockGitHub.java` | 独立实现的 GitHub API mock（JDK `com.sun.net.httpserver.HttpServer`，仅 127.0.0.1 随机端口）。支持：`POST /repos/{o}/{r}/actions/workflows/{wf}/dispatches`（记录 body/inputs，204）；`GET .../actions/workflows/{wf}/runs?per_page=50` 与回退 `GET .../actions/runs?event=workflow_dispatch&per_page=50`；`GET .../actions/runs/{id}`（按 `pollsBeforeTerminal` 先 in_progress 后终态）；`GET .../releases/tags/{tag}`（404/200；可缺省附件、缺 SHA256SUMS、改 part 数/大小）；`GET .../releases`；`GET /repos/{o}/{r}`；`DELETE .../releases/{id}`、`DELETE .../git/refs/tags/{tag}`（失败清理 best-effort，204）。行为开关：`conclusion`（success/failure/timed_out/cancelled/空=永不完成）、`pollsBeforeTerminal`、`createReleaseOnSuccess`、`partCount`、`omitPartIndex`、`sumsFile`、`responseDelayMs`、`dispatchHttpError`、`releaseHttpError`、`seedPreexistingRun` 等。请求记录仅保存 `hasAuth` 布尔（**不存 Authorization/token 值**）。 |
| `src/test/java/dev/savesync/acceptance/ArchiveReopenSupport.java` | 夹具：本地 bare + 小存档仓库（`level.dat`、`region/r.0.0.mca`、`data/中文文件.txt`、真实 workflow 文件、`savesync-archive-seq.txt`=seq、10 个 `data/part-NN.txt` 小文件；local==remote、clean；user.name=`SaveSync`）；token canary 文件（位于 caseDir 之外）；`installUpdateHook` 记录每次 ref 更新（old/new/ref）作为独立 push oracle；worker 独立 JVM 启动（`-Dfile.encoding=UTF-8`，仅 main classes 或 `SAVESYNC_ARCHIVE_CLASSPATH` 指定的候选 jar；`--no-parent-wait --tray false --api-base 127.0.0.1:<port> --owner Owner --repo Repo --part-mib 2 --chunk-bytes 120 --poll-ms 40 --allowed-remote <bare> --allow-public-remote-sync false --branch main --dispatch-ref main --timeout-seconds 180`）；`waitOp`/`waitTerminal` 轮询 state；`lsRemoteRef`/`stagingRefs`/`remoteSeq`；token canary 泄漏扫描（caseDir 全部文本（含 log/op.json/console）；mock 仅记 hasAuth）等。 |
| `src/test/java/dev/savesync/acceptance/ArchiveReopenAcceptanceTest.java` | 13 用例：A0、A-01、B-01、B-02、C-01、C-02、C-03、D-01、D-02、D-03、D-04、F-01、F-02（§3）。 |
| `src/test/java/dev/savesync/acceptance/ArchiveAdoptAcceptanceTest.java` | 4 用例：E-01..E-04（§3）。 |
| `src/test/java/dev/savesync/acceptance/ArchiveContractAcceptanceTest.java` | 5 用例：G-01..G-05（§3）。 |

### 2.2 worker 启动方式（真实独立 JVM）

```
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
  -cp <build/classes/java/main | 候选 jar>
  dev.savesync.archive.ArchiveWorkerMain
  --game-dir <case>/game --parent-pid 0 --no-parent-wait --timeout-seconds 180
  --token-file <case 外 canary 文件> --token-env SAVESYNC_ARCHIVE_TEST_UNUSED_ENV --tray false
  --workflow savesync-archive.yml --api-base http://127.0.0.1:<port> --owner Owner --repo Repo
  --part-mib 2 --chunk-bytes 120 --poll-ms 40 --allowed-remote <bare> --allow-public-remote-sync false
  --branch main --dispatch-ref main --log-file <case>/worker.log --dwell-seconds 0
  [--timeout-seconds 2 --poll-ms 80]（C-02 超时用例）
```

- 子进程 env 清除 `GIT_DIR/GIT_WORK_TREE/GIT_INDEX_FILE/GIT_CONFIG_*` 与 `SAVESYNC_GITHUB_TOKEN` 等，确保 token 只来自 `--token-file`；`GIT_TERMINAL_PROMPT=0`。
- 夹具用真实 `.github/workflows/savesync-archive.yml` 内容写入每个存档（`workflowContent()` 读项目文件；缺失时占位），验证其随 C 保留。
- `chunk-bytes 120` + 10 个小文件 → 分片计划 **3 片**（chunk1=workflow 大文件独占；chunk2/3=小文件贪心切分）；`part-mib 2` 仅作为 dispatch input 透传验证（mock 附件数由 behavior 控制，不依赖 part_mib）。
- 独立 oracle：bare `hooks/update` 日志（`old new ref`）验证 staging 逐片推送链、force main（old=初始 main、new=C、C 非旧 main 后代）、删 temp ref；`hooks/pre-receive` 计数器（第 2 次 push sleep 8s）制造 C-01 的“第 1 片已成功、第 2 片在途”窗口。

### 2.3 与真实环境的差异（mock 不证明什么）

- mock 只验证 worker 发出的请求路径/方法/inputs 与对 **run 状态、release 存在性、资产名（`<seq>-part-*.zip` + `<seq>-SHA256SUMS.txt`）** 的反应；**不生成/不下载 zip、不校验 SHA256SUMS 内容、不创建真实 git tag/release、不执行 workflow**。附件真实字节、zip 排除项（`.git/`、`.github/`、`savesync-archive-seq.txt`）、`SHA256SUMS` 格式、release notes、tag 指向 C、真实 API 的 `digest`/分页/限流/权限错误等由 workflow-h 真实验证。
- C-01 的强杀是 `Process.destroyForcibly()`（模拟崩溃/被杀），不是 Windows Job/服务管理器杀进程树；被杀后可能残留的子 `git push` 由慢 hook 自然完成（或被 worker 续跑幂等处理），测试对两种结果都接受（以“每片 commit 至多推进一次 + 最终完成”为断言）。
- 父进程存活时 worker “每步不设超时（24h+）”、`--dwell-seconds` 气泡、`--tray true` 系统托盘仅由 e2e-h 实机/其他测试覆盖；本报告 worker 全部 `--no-parent-wait --tray false`（验证 `traySupported=false` 降级日志）。
- mock 不验证 GitHub API 鉴权失败分支（401/403/404/422 硬失败清理）；core-h `ArchiveWorkerHarnessMain`/单测与 workflow-h 真实 API 覆盖；本报告只验证成功 2xx 与 `conclusion=failure`/release 缺失等业务失败。
- `outcomeUnknown`/CANCEL_PENDING 属 push helper（T14），不属于 archive；archive 的“预确认取消/未开始 CANCELLED”由 mod 确认窗/E2E 覆盖（worker 无取消入口）。

### 2.4 jar 级独立 CLI（候选 jar `acd654c0…`，21:14:47 / 527,719 B）

- 目的：验证**最终打包产物**（`build/libs/savesync-0.1.0.jar`，167 entries / 150 classes，含 `dev/savesync/archive/**`、mod `Archive*` 类）本身可作为独立 `ArchiveWorkerMain` 运行，而不仅是 `build/classes/java/main`。
- 方式：`SAVESYNC_ARCHIVE_CLASSPATH=<jar 绝对路径>` 环境变量 → `ArchiveReopenSupport.mainClassesDir()` 改用该 jar 作为 worker 子进程 `-cp`；gradle 测试 JVM 自身仍加载 `build/classes`（调用 `ArchiveStore.enqueueArchive` 等 API）。运行：
  - `gradlew test --tests ArchiveReopenAcceptanceTest.a00* --tests ...a01* --tests ...b01*`（**A0 `--help`/用法、A-01 mock ARCHIVE 全流程成功、B-01 run 失败→FAILED+清理+重试成功**）；
  - 直接：`java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp build/libs/savesync-0.1.0.jar dev.savesync.archive.ArchiveWorkerMain --help`（PowerShell 中 JVM 参数必须加引号，否则 PowerShell 拆参导致 `ClassNotFoundException: .encoding=UTF-8`；首次直接调用 `jar-cli-help-211518.txt` 即此 shell 假失败，**非 jar 问题**；加引号后 `jar-cli-help-211703.txt` exit 0、3158 字节）。
- 结果：`test-logs/archive-reopen/acceptance/run-jar-cli-211518.log`（RUN=`testh-archive-jar-211518`，**3 tests / 3 PASS / BUILD SUCCESSFUL in 18s**；证据 `evidence/testh-archive-jar-211518/cases/` 3 份）；`jar-cli-meta-211703.txt` 记录 jar SHA-256=`acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`、`helpExit=0`、`helpBytes=3158`、中文用法首行 `SaveSync Archive Worker (dev.savesync.archive.ArchiveWorkerMain)`。
- 覆盖：jar 内 `ArchiveWorkerMain --help`/未知参数 exit 2；jar 版 worker 对 mock API 的 ARCHIVE 全流程（root C/tree/staging 3 片/force main/release 校验/本地 reset/seq/token 不泄漏）；jar 版 run failure→FAILED、main 不变、staging 清理、重试成功。A 组/E 组等其余用例由 `build/classes` worker 覆盖（同一源码、同一 main 流程；jar 不再重复跑全部 22 个）。

## 3. 用例与结果（最终整组：22/22 PASS）

日志：`test-logs/archive-reopen/acceptance/run-archive-final-211215.log`（RUN=`testh-archive-final-211215`，3 suites / 22 tests / 22 passed / 0 failed / 0 errors / 0 skipped，1m58s）。证据目录：`test-logs/archive-reopen/acceptance/evidence/testh-archive-final-211215/cases/`（22 份）。

### 3.1 A 组：ARCHIVE 全流程成功

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **A0** `--help`/用法 | 独立 JVM `ArchiveWorkerMain --help` → exit 0，列出 `--game-dir/--parent-pid/--timeout-seconds/--token-file/--token-env/--tray/--workflow/--branch/--dispatch-ref/--allowed-remote/--allow-public-remote-sync/--api-base/--owner/--repo/--part-mib/--chunk-bytes/--poll-ms/--log-file/--no-parent-wait/--dwell-seconds/--help`；未知参数 → exit 2 + 用法摘要（stderr）；缺 `--game-dir` → exit 2。 |
| **A-01** ARCHIVE 全流程成功 | 入队：QUEUED/seq=0/reservedSeq=0/branch=main/runId=UUID/active；`tagName` 在 QUEUED 时为 null（PREPARING 生成，见 §5）。worker exit 0 → **COMPLETED**、failureReason=null、`targetSha`=40hex、tag=`0-<C>-SaveSync-<yyyy-MM-dd-HH.mm>`（本地时区，<100）、`stagingRef=refs/savesync-archive/<runId>`、plannedChunks=3、chunksPushed=3、chunkShas=3 个 40hex、stagingFinalPushed=true、dispatchSent=true、dispatchAttempts≥1、githubRunId>0、releaseId>0、releaseUrl 非空。<br>**C**：`cat-file -p C` 无 `parent` 行；`rev-list --count C`=1；tree 含 `.github/workflows/savesync-archive.yml`、`savesync-archive-seq.txt`、`level.dat`、`region/r.0.0.mca`、`data/中文文件.txt`、`data/part-01..10.txt`；无 `.git`/临时 index；`C:seq`=`1`；`C:.github/workflows/…` 内容=项目真实 workflow（随重开保留）；`C:level.dat`=归档时快照。<br>**staging/force oracle（bare update hook）**：staging ref 共 4 次推进 = chunkShas[0..2]（old=0→chunk1→chunk2→chunk3，连续）+ 最后 new=C；`refs/heads/main` 恰 1 次 old=初始 main → new=C（C 非旧 main 后代 → 真 force 覆盖）；main push 在所有 staging push 之后；随后 1 次删 staging ref（old=C→new=0）；结束后 `ls-remote refs/savesync-archive/*` 为空。<br>**mock API**：dispatches=1，路径 `/repos/Owner/Repo/actions/workflows/savesync-archive.yml/dispatches`，body `ref=main`；inputs：`target_sha=C`、`source_ref=refs/savesync-archive/<runId>`、`archive_seq=0`、`tag_name=tag`、`requester=SaveSync`、`part_mib=2`、`run_id=runId`；带 `Authorization`（hasAuth）；runs=1，display_title=`SaveSync Archive <tag>`、head_sha=C、polls≥2；release(tag)：draft=false、target_commitish=C、assets 含 `0-part-001.zip`、`0-part-002.zip`、`0-SHA256SUMS.txt`；worker 有 GET release-by-tag 与 GET run 详情。<br>**本地最终**：HEAD=C、`rev-list --count HEAD`=1、`savesync-archive-seq.txt`=`1`、远端 main 的 seq 也=1、clean、工作区内容=C 快照、旧 HEAD 不再是 C 祖先、workflow 文件仍在工作区；无 staging 残留、无 tmp 残留；token canary 不出现在 worker argv/日志/op.json/console/任何 caseDir 文本；op.json 含 phase=COMPLETED/targetSha/chunkShas/runId/releaseId|releaseUrl；日志含 `ARCHIVE_PREPARE`、`C 构造完成`、`UPLOAD_CHUNK`、`UPLOAD_FINAL`、`RELEASE_READY`、`FORCE_PUSH`、`COMPLETED`、`traySupported=false`。实测：`C root=596daed2`、tag=`0-596daed28e30c9473944173f88c0253eb5d48320-SaveSync-2026-12-30-21.12`、stagedChunks=3、stagingPushes=4、mainForcePush `35a944b6→C`。 |

### 3.2 B 组：Release 失败（不进入 FORCE_PUSHING、main/本地不变、清理）

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **B-01** run conclusion=failure → FAILED、清理、重试成功 | mock `conclusion=failure`、不建 release。worker exit 0（队列处理完；失败体现在 op）→ op **FAILED**/failed=true/active=false/failureReason 含 workflow/conclusion/失败、日志 `FAILED`+`traySupported=false`；main 仍=初始 SHA、远端 seq=0、无 release、无 staging ref 残留、update hook 无 `refs/heads/main` 更新（仅 staging 推送+删除）、本地 HEAD/seq(0)/工作区内容不变、`rev-list --count HEAD`=1（旧历史未变）、clean；dispatches=1、runs=1(conclusion=failure)；token 不泄漏。<br>**重试**：同存档再 `enqueueArchive` → QUEUED seq=0（失败不改本地 seq；新 runId）→ worker exit 0 → COMPLETED、main=C2、本地 HEAD=C2、seq=1、tag `0-<C2>-…`、release 存在；整个失败+重试过程 main 更新恰 1 次（失败流程零 main push）；dispatches=2；无 staging 残留；clean。 |
| **B-02** run success 但 release 不可用 | 三子场景，各自 worker exit 0 → op **FAILED**、failureReason 命中“release/不存在/缺少/分片/校验和/SHA256SUMS”之一、日志含 FAILED、**不得进入 FORCE_PUSHING**（日志无 `FORCE_PUSH`）、main 仍初始 SHA、本地 HEAD/seq(0) 不变、staging ref 清理、无 main push、无残留 release、clean、token 不泄漏：<br>① mock 不建 release（run success）→ 宽限重试后 FAILED（`release 不存在`）；② release 只有 SHA256SUMS、缺 part（partCount=1/omitPartIndex=1）→ FAILED（缺分片）；③ release 只有 part、缺 SHA256SUMS → FAILED（缺校验和）。 |

### 3.3 C 组：分片上传中断/续跑、超时软失败、幂等跳过

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **C-01** 分片上传中被强杀→续跑跳过远端已有片、不重复 push、dispatch 仅 1 次 | bare `hooks/pre-receive` 计数器：第 2 次 push（=第 2 片）sleep 8s；等 state `chunksPushed≥1` 且 `pre-count≥2`（第 2 片在途）时 `destroyForcibly` worker。被杀时：phase=`UPLOADING_CHUNKS`、chunksPushed=1（<planned 3）、active=true、failureReason=null、**dispatches=0**（尚未派发）；main=初始。等 10s 让在途 git push 结束（或丢弃）+ 删慢 hook；此时 state 仍 UPLOADING_CHUNKS/active、已推片持久化；main 未变。<br>重启 worker → exit 0 → **COMPLETED**；plannedChunks=3、chunksPushed=3、chunkShas=3；本地 HEAD=C、main=C、seq=1、clean、staging refs 空；日志含“**远端 staging 已有分片**”（ls-remote 识别并跳过）；staging push oracle：共 4 次（3 片+C），new 依次=`chunkShas[0], chunkShas[1], chunkShas[2], C`（每片恰一次、无重复）；main 恰 1 次 old=初始→C；**dispatches=1、runs=1、release 存在**；clean；token 不泄漏。实测：被杀时 1/3 片、`stagingPushes=4, dispatch=1, mainPush=1`。 |
| **C-02** WAITING_RELEASE 步骤超时→软失败保留 state→重启复用同名 run 不重复 dispatch | mock run 永不完成（`conclusion=""`，pollsBeforeTerminal=5）；worker `--timeout-seconds 2 --poll-ms 80` → **exit 0**；op 仍 **active**、phase∈{DISPATCHED,WAITING_RELEASE}（实测 `WAITING_RELEASE`）、**非 FAILED**、failureReason=null、dispatchSent=true、githubRunId>0、stagingFinalPushed=true、staging ref=C；dispatches=1、runs=1；main=初始、本地 HEAD/seq(0) 不变；日志含 `TIMEOUT`/超时、`traySupported=false`；无 token 泄漏。<br>恢复 mock 为 success（pollsBeforeTerminal=1）→ 重启 worker → exit 0 → **COMPLETED**、main=C、HEAD=C、seq=1、clean、staging ref 清理；**dispatches 仍=1**（复用同名 run，无重复派发）、runs 仍=1、op.githubRunId 沿用首次 run id、dispatchAttempts≤1、release 存在、main 恰 1 次 force；token 不泄漏。实测：超时 run id=1001；resume 后 dispatch count=1。 |
| **C-03** FORCE_PUSHING 阶段恢复且远端 main 已==C → 跳过 force push（幂等） | 先跑完整 A 流程得 COMPLETED（main=C、HEAD=C、seq=1；dispatches=1）。手工把 op 改回 `phase=FORCE_PUSHING`（无 failureReason）模拟“强制推送/清理前崩溃”；清空 update hook 日志；重启 worker → exit 0 → **COMPLETED**；日志 `远端分支 main 已 == C，跳过重复 push（幂等）`；**期间 0 次 main push**、无实际 staging push（仅允许 best-effort `push --delete` 对已不存在 ref 产生的 old=0/new=0 空 update-hook 记录）；dispatches 仍=1、runs 仍=1；main=C、HEAD=C、seq=1、clean、staging refs 空。 |

### 3.4 D 组：安全前置（本地落后/分叉、dirty、活跃 helper/journal/重复 op、非受管 origin）

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **D-01** 本地落后 / 分叉 | ①落后：另一 clone 提交并 push 使 bare main=A（local 仍初始）→ enqueue→worker exit 0→op **FAILED**、failureReason 含“落后/分叉”；main 仍=A、本地 HEAD/seq(0) 不变、staging refs 空、dispatches=0、mock **零 API 请求**、update hook 0 次 push、clean；②分叉：remote R 与 local L 各自新增 → FAILED“落后/分叉”，main 仍=R、本地 HEAD=L、seq 不变、staging 空、dispatches=0、push 0、clean。 |
| **D-02** dirty 工作区 | 已跟踪 `level.dat` 修改 + 未跟踪 `dirty-untracked.txt` → enqueue→worker exit 0→**FAILED**“工作区不干净”；不 stash（`stash list` 空）、不 commit（HEAD 不变）、不 reset；`level.dat` 原文与未跟踪文件原样保留、`git status --porcelain` 前后完全一致；main 不变、seq=0、staging 空、dispatches=0、push 0。 |
| **D-03** 入队本地拒绝 | （a）活跃 helper state（非终态+当前 JVM pid 存活）→ `enqueueArchive` 抛 `ArchiveException`（消息含 helper/后台同步），不写 op 文件；终态 helper（final=true）不阻止；（b）未完成 push journal（TIMED_OUT，2 批，pending=1）→ 抛 `ArchiveException`（含 journal/分片推送/后台推送），不写 op；删 journal 后可入队 QUEUED；（c）已有 QUEUED op 再入队 → 抛 `ArchiveException`（已存在/未完成/归档），原 op 不被覆盖、runId 不变；`listActive`=1；（d）把 op 置 FAILED 后可再次入队（新 runId）。 |
| **D-04** 非受管 origin（allowlist 不匹配） | 入队成功（enqueue 不联网校验 allowlist）；worker 仅 `--allowed-remote https://github.com/ExampleOrg/SomeOtherRepo.git`（不含 bare）→ exit 0→**FAILED**，failureReason=`预检失败：远端不是受管存档仓库（…REMOTE_NOT_ALLOWED…）`；main/HEAD/seq(0) 不变、staging refs 空、mock **0 请求**、push 0、clean。 |

### 3.5 E 组：ADOPT（旧设备采纳远端归档）

夹具：bare main = 单提交 root **C + seq=5**（含 workflow、`level.dat=remote-new-level-5`、region、中文文件）；本地旧存档 = 旧历史 **2 提交** + seq=1 + `old-local-level-1`/`old-region-data`/`old-extra.txt`（与远端不同源）。

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **E-01** ADOPT 全流程成功 | `ArchiveRemote.read(local,"main",null)` → `{seq=5, mainSha=C, seqPresent=true}`，localSeq=1（remote>local → mod 应提示 ADOPT）；`enqueueAdopt(...,5,C,"main")` → mode=ADOPT/QUEUED/seq=5/remoteSeq=5/remoteMainSha=C/targetSha=C/localSeqBefore=1/active=true，`listActive=1`（target 被挡依据）。worker exit 0 → **COMPLETED**；`backupPath` 位于 `<gameDir>/savesync-archive-backups/`，名 `联机-seq1-<yyyyMMdd-HHmmss>`；备份含旧 HEAD、旧历史 2 提交、旧 `level.dat`/region/`old-extra.txt`/seq=1、`.git` 完整、工作区 clean；新存档 HEAD=C、`rev-list --count HEAD`=1、seq 文件=`5`、clean、`level.dat`=远端内容（换行归一比较；见 §5）、中文文件、workflow 保留、无 `old-extra.txt`；tmpPath 已移动/清理、`savesync-archive-tmp` 空；ADOPT **0 次 push、0 次 API 请求**；token canary 不在任何文件；日志含 `ADOPT`/`ADOPT_CLONE`/`ADOPT_BACKUP`/`ADOPT_SWAP`/`COMPLETED`/`traySupported=false`；旧 HEAD 与新 C 不同源。实测：C=f3caee8b；备份 `联机-seq1-20261230-211220`（oldHead=6693efb9，2 提交）。 |
| **E-02** clone 校验失败保护 + 重试 | （a）`enqueueAdopt` 传错误 remoteMainSha（`f×40`）→ worker FAILED，failureReason 含校验/HEAD/不一致/不符；旧存档 HEAD/旧历史 2 提交/旧文件/seq=1/clean 全部完好；**未产生备份**（旧存档从未移动）；tmp clone 清理；0 API。（b）传 remoteSeq=9（实际 5）→ FAILED（含 seq/序号/校验）；旧存档同样完好、tmp 清理。（c）随后正确参数重试 → **COMPLETED**；HEAD=C、seq=5、clean；备份存在且旧 HEAD/旧文件（`level.dat`、`old-extra.txt`）完好。 |
| **E-03** 真实强杀（clone 阶段）→ 续跑完成 | 远端放 6 MB blob 拖慢 clone；等 state 进入 ADOPT 且 `subStage=CLONING`/phase=PREPARING 立即 `destroyForcibly` worker（实测在 clone 中强杀成功）。中断后不变量：旧存档仍在原路径且完好，或已在备份且旧内容完好，或新已换入（三者至少其一，旧存档不得丢）。重启 worker → exit 0 → **COMPLETED**；HEAD=C、单提交、seq=5、clean；备份目录存在且 HEAD=旧 HEAD、2 提交、旧 `level.dat`/`old-extra.txt` 完好；tmp 清理；日志含 ADOPT/COMPLETED。 |
| **E-04** 从持久化子阶段确定性续跑 | **A：subStage=CLONED**（tmp 已 clone 校验、旧存档仍在原位，模拟 clone 通过后崩溃）→ worker 备份旧存档→换入 tmp→校验→**COMPLETED**；HEAD=C/seq=5/clean；备份含旧 HEAD/旧历史/旧文件；tmp 移动/清理；日志含 `subStage=CLONED` 或 `ADOPT_BACKUP`、COMPLETED。<br>**B：subStage=BACKED_UP**（旧存档已整目录移到备份、saveDir 不存在，模拟备份后换入前崩溃；tmp 为有效 clone）→ worker 把 tmp 换入原路径→校验→**COMPLETED**；HEAD=C/seq=5/clean；备份保留旧 HEAD/2 提交/旧文件；op.backupPath=该备份；tmp 消失；日志含 `subStage=BACKED_UP` 或 `ADOPT_SWAP`、COMPLETED。 |

### 3.6 F 组：队列（两存档串行、第二 worker 不并发、崩溃重启只续跑剩余 op）

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **F-01** 两存档队列串行 + 第二 worker 不并发 | 同 gameDir 两个不同存档（各自 bare，`--allowed-remote` 两个）：先入队 op1（save1）后 op2（save2）；`listActive` 按 createdAt 升序 = [save1, save2]。启动 worker1，140ms 后并行启动 worker2：worker2 **exit 0**，日志为“已有活跃 worker”或“处理 0 个 op”（不得“处理 active op”）；worker1 exit 0。两 op 均 **COMPLETED**；save1 远端 main=C1、本地 HEAD=C1、seq=1、clean；save2 远端 main=C2、本地 HEAD=C2、seq=1、clean；**dispatches=2**，第 1 次 inputs.target_sha=C1（先入队先处理）、第 2 次=C2；runs=2；两个 release 均存在；两 bare 各 main 恰 1 次 force。 |
| **F-02** 队列崩溃重启只续跑 op2、不重复 dispatch | 同两 op；等 op1 **COMPLETED** 且 op2 **active**（实测 op2 `phase=PREPARING`，`dispatchesBeforeResume=1`）时强杀 worker1；op1 仍 COMPLETED/main=C1/本地已 reset C1。重启 worker → exit 0 → op1 仍 COMPLETED、targetSha 不变（不重做）、**不重复 dispatch**；op2 续跑至 **COMPLETED**（C2）、save2 main=C2/HEAD=C2/seq=1/clean、staging refs 空；**dispatches 总=2**、runs=2、两个 release 均存在；两 bare 各 main 恰 1 次 force；无 token 泄漏。 |

### 3.7 G 组：纯逻辑/契约（不启动 worker）

| 用例 | 关键断言与实测证据 |
| --- | --- |
| **G-01** ArchiveNaming | `sanitizeUser`：`SaveSync` 保持；null/空/全空白→`SaveSync`；去首尾空白；`bad name~^:?*[\\]/x..y@{z` → `bad-name-]-x-y-{z`（Git ref 非法字符 `~^:?*[\/`、空白、`..`、`@{` 均被替换/消除；`]`、`{`、`}` 在 git ref 中合法可保留）；首尾无 `-`/`.`；≤32 字符截断；中文可保留。“联机 存档”去空白。`tagName(7,C,"SaveSync",epoch)` = `7-<C>-SaveSync-<formatTagTime>`，时间 `\d{4}-\d{2}-\d{2}-\d{2}\.\d{2}`；C_sha 大写→小写；非法 tagUser 进 tag 前清洗；超长用户名 + 大 seq 仍 <100。`partName`：`0-part-001.zip`、`7-part-012.zip`（3 位补零）、`1234-part-001.zip`；`sumsName`：`0-SHA256SUMS.txt`、`7-SHA256SUMS.txt`；`partPrefix`；`runName`=`SaveSync Archive <tag>`；`tagFromRunName` 可逆、非前缀/null/无 tag → null；常量 `SEQ_FILE`、`DEFAULT_WORKFLOW`。 |
| **G-02** ArchiveRemote | `readLocalSeq`：缺失 repo/null/不存在目录→0（不抛）；文件 `"0"/"7"/"7\n"/" 12 "/"12\r\n"/"0003"`→0/7/7/12/12/3；`"-3"/"abc"/"3x"/""/"   \n"/超大整数`→0。本地 bare：seq=3 → `{seq=3, mainSha=初始 HEAD, seqPresent=true}`，apiBase 参数对本地 origin 不使用（不触网）；分支不存在 → `ArchiveException`（非空中文）；远端无 seq 文件（legacy）→ `{0, sha, seqPresent=false}`；seq 文件内容非法 → `{0, sha, seqPresent=true}`；无 origin 仓库 → `ArchiveException`。 |
| **G-03** ArchiveStore 路径/seq 预留空号/peek/损坏容忍/list 排序 | 路径：`stateDir=<gameDir>/config/savesync/archive`；`workerLockFile=stateDir/worker.lock`；`workerLogFile=<gameDir>/logs/savesync-archive.log`；`backupsDir=<gameDir>/savesync-archive-backups`；`tmpDir=<gameDir>/savesync-archive-tmp`；`opFile=stateDir/<HelperIpc.repoKey(saveDir)>.op.json`；缺失/损坏 JSON → `read`/`readFile`=null。seq：初始 peek=0、首入队 seq=0/reservedSeq=0；旧失败 op `seq=reservedSeq=5`（根文件仍 0）→ peek=5、`peekTagTemplate`=`5-<C_sha>-SaveSync-<时间>`、新 enqueue seq=5（**失败空号保留不重用**）；根 seq=7 > 旧预留 5 → peek=7、新 enqueue 7；根 seq=2 < 旧预留 9 → peek=9、新 enqueue 9；op 文件消失 → peek=根值 2。`listActive` 仅非终态且按 `createdAtMs` 升序（[save1, save2]）；一个 FAILED 后剩 1；两个终态后空；`list` 含终态（2）。 |
| **G-04** ArchiveOp phase 语义 | 8 个非终态（QUEUED/PREPARING/UPLOADING_CHUNKS/DISPATCHED/WAITING_RELEASE/RELEASE_READY/FORCE_PUSHING/FINALIZING）：active=true/terminal=false/completed=failed=cancelled=false；COMPLETED/FAILED/CANCELLED：terminal=true/active=false 且 completed/failed/cancelled 互斥；`TERMINAL_PHASES=[COMPLETED,FAILED,CANCELLED]`；缺 phase → active=false/terminal=true（不永久挡门禁）；`with()` 不可变；MODE 常量。 |
| **G-05** mod 纯逻辑 | **ArchiveGatePolicy**：8 个非终态 phase `isActivePhase/isActiveOp/shouldBlock`=true（活跃 op 任何开关/autoPull 都挡）；终态/未知/null 不挡；`shouldPrecheck(enabled,autoPull)` 仅两者都 true；`isMismatch(remote>local)`（5>1、1>0 true；相等/反向/0→false）；`isLegacy` 均 ≤0；`precheck`：enabled=false 优先 DISABLED（即使 mismatch）→ MISMATCH（remote>local）→ 其余 LEGACY_OR_EQUAL；`phaseLabel/modeLabel` 中文、非空、ARCHIVE≠ADOPT；`tagPreviewText` 非空。<br>**ArchiveCommandPolicy**：9 个错误按序（DISABLED → NOT_IN_WORLD → NO_TARGET → TARGET_NOT_FOUND → TARGET_NOT_MANAGED → TARGET_IS_CURRENT_WORLD → ALREADY_ARCHIVING → ACTIVE_HELPER → UNFINISHED_JOURNAL → null）；每个 Error 中文文案非空；usage 含 `/savesync archive`。<br>**ArchiveConfirmTiming**：`HOLD_MS=5000`；`deadline=start+5s`；`canContinue` 0/4999ms=false、5000ms/7000ms=true；`remainingMs` 5000/1/0/0（不为负）；`remainingSeconds` 5/1/0；`buttonLabel` 倒计时含“继续”+数字/秒且≠就绪，就绪=`继续`（无数字）；`countdownLabel` 非空。<br>**ArchiveLauncher**：`ARCHIVE_JVM_ARGS` 全含且在 `-cp` 前（Windows 额外 TLS 参数不破坏：`-cp` 动态定位、主类=`dev.savesync.archive.ArchiveWorkerMain`、classpath 透传）；默认 `--game-dir`（绝对归一）、`--parent-pid`、`--timeout-seconds 1800`、`--token-env`、`--token-file`（绝对）、`--tray true`、`--workflow savesync-archive.yml`、`--branch main`、`--dispatch-ref main`、`--allowed-remote <RemotePolicy 默认 Structure-1>`、`--allow-public-remote-sync false`；正常环境不传 `--api-base/--owner/--repo/--part-mib/--poll-seconds`；argv 无 token 值；`logFile=<gameDir>/logs/savesync-archive.log`；自定义 `chunkTimeoutSeconds=600` → `--timeout-seconds 600`；tokenFile=null 不传 `--token-file`；测试 env 钩子 `SAVESYNC_ARCHIVE_{API_BASE,OWNER,REPO,PART_MIB,POLL_SECONDS,DISPATCH_REF}` → `--api-base/--owner/--repo/--part-mib/--poll-seconds/--dispatch-ref` 透传正确。 |

## 4. 首轮失败与归类（均非产品缺陷）

| 运行 | 结果 | 归类/修复 |
| --- | --- | --- |
| `run-contract-205559.log` | 5 tests / 4 pass（G-01 fail） | **测试断言过严**：我断言 sanitize 后仅 `[A-Za-z0-9._-]`，但 git ref 合法字符包含 `]`、`{`、`}`（`bad-name-]-x-y-{z`）；改为断言不含 `~^:?*[\/`、空白、`..`、`@{` → G-01 PASS。 |
| `run-main-205623.log` | 15 tests / 7 fail（A-01、B-02、C-01、C-03、D-01、E-01、E-04） | ① **B-02**（worker exit=1、op 停 QUEUED）与 **C-01**（`未找到 ArchiveWorkerMain 编译产物: build/classes/java/main`）：**builder-h 20:56:56 重建候选 jar 清/重编 `build/classes/java/main` 与我 20:56:23–20:57:17 运行并发** → worker 子进程启动即 ClassNotFound/类缺失（非产品缺陷）；已约定测试/构建互斥，无并发重跑即 PASS。<br>② **A-01**：QUEUED 时 `tagName` 为 null（PREPARING 才生成）→ 我错误断言非空；改为只断言 runId UUID（tag 预览由 G-03 `peekTagTemplate` 覆盖）。<br>③ **E-01**：`git rev-list --count HEAD^` 无父提交自检写法错误（root 无 HEAD^）→ 删除（已断言 count HEAD=1）；另 ADOPT clone 在 Windows 全局 `core.autocrlf=true` 下工作区换行为 CRLF，内容比较需归一换行（`normRead`）。<br>④ **E-04**：`workerArgs(f, null)` 中 `mock.baseUrl()` NPE → mock==null 时占位 api-base（ADOPT 不调 API）。<br>⑤ **C-03**：staging ref 已删时，worker best-effort `git push origin --delete <stagingRef>` 产生 old=0/new=0 空 update-hook 记录 → 我错误断言“无任何 staging 记录”；改为允许无操作删除，仅禁止实际 staging push（new≠0）与 main push。<br>⑥ **D-01**：push-log 中混入 other-device fixture 的 push（worker 前未清空）→ 在 enqueue 前 `clearFile(pushLog)` → 0 push PASS。 |
| `run-archive-210126.log` | 20 tests / 18 pass（E-01、C-01 fail） | 上表 ③（E-01 CRLF）；**C-01**：轮询 `pre-count.txt` 时文件尚未创建，`readText` 抛 `NoSuchFileException` → 改 `readTextQuiet`（缺失返回空串）→ PASS。 |
| `run-fix-210401.log` | 8 tests / 8 PASS（E-01、C-01、G-01..G-05） | 修复验证。 |
| `run-archive-all-210650.log` | 20 tests / 20 PASS（1m39s） | 增补 F-01/F-02 之前的整组绿证据（ArchiveContract 5 + ArchiveReopen 11 + ArchiveAdopt 4）。 |
| 补充 F-01/F-02 时 | 编译失败（测试侧） | 本地 `cleanup(QueueFixture)` 遮蔽静态导入 `cleanup(Fixture)` → 改名 `cleanupQueue`；`stagingRefs(Path)` 重载；PowerShell `Set-Content -Encoding UTF8` 引入 BOM → 用 `UTF8Encoding(false)` 重写（first bytes 112 97 99）。 |
| **`run-archive-final-211215.log`** | **3 suites / 22 tests / 22 PASS**（1m58s） | 最终整组绿（含 F-01/F-02）。 |

**结论：archive 产品实现（core-h）与 mod 归档纯逻辑（mod-h）在本独立验收范围内未发现缺陷。**

## 5. 观察到的契约行为（供文档/排障参考）

1. **`tagName`/`stagingRef` 在 QUEUED 时可为 null**：入队只预留 seq/runId；`tag`（含 C SHA/时间）、stagingRef、chunk 计划在 worker `PREPARING` 后写入 state。命令确认窗/列表的 tag 预览应使用 `ArchiveStore.peekTagTemplate`（`<seq>-<C_sha>-<user>-<yyyy-MM-dd-HH.mm>`），不要读 QUEUED op 的 `tagName`。
2. **失败空号语义**：`enqueueArchive` 的 seq=`max(本地根 seq, 旧 op 的 reservedSeq/seq)`；失败/取消不改本地 seq 文件；若旧 op 已预留更高 seq（如 5），下次入队沿用 5（不重用空号），否则首次失败重试仍用 0（本地根 seq 仍 0）——两种均符合 `ARCHIVE-REOPEN.md §2.3`。G-03 覆盖 0→5→7→9 序列，B-01 覆盖“失败未消耗更高号 → 重试仍 0”。
3. **ADOPT clone 在 Windows `core.autocrlf=true` 下的换行**：worker `git clone --depth 1` 出的新仓库继承全局 autocrlf；远端 LF blob 在工作区可能落为 CRLF（`level.dat` 等）。不属缺陷（内容语义未变、git 仍 clean；备份/旧仓库保留原 `core.autocrlf=false` 配置与 LF 文件）；但依赖字节级换行的工具/用户需知悉，可在旧设备设 `core.autocrlf=false` 或按文本处理。E-01 用换行归一比较；E-02..04 同。
4. **staging 删除 best-effort**：成功后 `git push origin --delete refs/savesync-archive/<runId>`；若 ref 已被清理（如 C-03 恢复场景），可能产生 old=0/new=0 的空 update-hook 记录（无实际变更）；断言/排障时应按 new≠0 过滤真实 push。
5. **软超时**：`--timeout-seconds`（无 `--no-parent-wait` 且父存活时为 24h 语义）在等待 run/release 步骤超时 → worker exit **0**、op 保持 active（WAITING_RELEASE）、不写 failureReason、不发失败通知；下次 worker 启动自动续跑；已 dispatch 的 run 通过 `display_title` 复用（不重复派发）。C-02 实测 timeout=2s → exit 0、dispatch=1；恢复后 dispatch 仍=1。
6. **幂等跳过**：`FORCE_PUSHING` 恢复且远端 main==C → 跳过 force push，仅 reset/校验/清理，日志“远端分支 main 已 == C，跳过重复 push（幂等）”（C-03，0 次 main push）。分片续跑 ls-remote 已有片跳过（C-01 日志“远端 staging 已有分片”）。
7. **队列**：单 worker 持 `worker.lock` 串行处理 `listActive`（createdAtMs 升序）；第二个 worker 抢锁 30×200ms 重试失败 → exit 0 不处理任何 op；若先抢到锁但无待办 → “处理 0 个 op” exit 0（F-01 两者均可接受，断言不得“处理 active op”）。崩溃后重启只续跑剩余 active op（F-02）。
8. **ADOPT 校验失败不产生备份**：clone 校验（HEAD==remoteMainSha、seq==remoteSeq、单 root、clean、非空）在移动旧存档前完成；失败时旧存档原地完好、无 backup、tmp 清理（E-02）。备份命名 `<saveName>-seq<localSeqBefore>-<yyyyMMdd-HHmmss>`；备份本身就是旧存档完整副本（含 `.git` 旧历史）。
9. **`requester` 与 tagUser**：dispatch `inputs.requester`=原始 `git user.name`（截断≤64/去控制字符；SaveSync 时同值）；tag 用清洗后的 tagUser（`ArchiveNaming.sanitizeUser`，≤32）。A-01 实测 requester=`SaveSync`；G-01 覆盖清洗。
10. **tray 降级**：`--tray false` 日志 `traySupported=false`，通知阶段 `trayShown=false`；成功/失败均正常完成（B-01/B-02/A-01/E-01 日志验证）。`--tray true` 气泡视觉未由 test-h 验证（e2e-h）。

## 6. 全量回归与最终 clean build

- **全量（test-h 在冻结源码 + 候选 jar 构建之后运行，独占）**：见 §6.1（待回填日志/计数）。
- **最终 clean build（builder-h）**：见 §6.2（待回填）。
- 旧基线（T11–T14，2026-12-30 18:08）：159 tests / 28 suites / 0 fail（`docs/logs/build-release.log` 头部）；本轮新增：acceptance +22（旧 51→73）、`dev.savesync.archive.*` 新增（core-h 单测）、`dev.savesync.mod.Archive*` +25（6+6+6+7）、mod 旧 63 不变、helper 20、core 旧 23、Smoke 2。最终精确数见 §6.1 XML 汇总。

### 6.1 全量结果（test-h）

**`test-logs/archive-reopen/acceptance/run-full-211711.log`**（RUN=`testh-archive-full-211711`；`gradlew test` 全 suites、独占、无并发构建；**BUILD SUCCESSFUL in 8m 38s**）：

**38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**

| 套件 | suites | tests | 说明 |
| --- | ---: | ---: | --- |
| acceptance（全部） | 13 | **73** | 旧 51（A7+B16+C3+D2+E5+F7+G4+H4+J1+K1+L1，T11–T14 回归全 PASS）+ 本轮 Archive 22（`ArchiveReopenAcceptanceTest` 13 + `ArchiveAdoptAcceptanceTest` 4 + `ArchiveContractAcceptanceTest` 5） |
| core（`dev.savesync.core.*` + `dev.savesync.archive.*`） | 8 | **39** | 旧 core 23（BatchingAndToken 4 / CancelRunning 4 / CancelTreeKillAndRace 2 / ExcludesAndChunking 3 / StateMachine 10）+ core-h 新增 archive 单测 16（`ArchiveNamingTest` 3 + `ArchiveRemoteTest` 4 + `ArchiveStoreTest` 9） |
| helper | 4 | **20** | HelperIpc 5 / HelperJournal 5 / HelperOptions 5 / TokenSource 5（回归） |
| mod | 13 | **88** | 旧 63（9 类）+ 本轮 Archive 纯逻辑 24（`ArchiveConfirmTimingTest` 6 + `ArchiveGatePolicyTest` 6 + `ArchiveCommandPolicyTest` 6 + `ArchiveLauncherTest` 6）+ `SyncSettingsTest` 8（旧 7 + 1 个 archive 默认断言）→ 63+24+1=88 |
| Smoke | 1 | **2** | 回归 |
| **合计** | **38** | **222** | **0 fail / 0 error / 0 skipped** |

- 说明：`ArchiveWorkerHarnessMain` 是 main 工具，Gradle `test` 不自动跑（core-h 自己 9/9 见其 harness）；上表 core 39 仅 JUnit 测试。
- 证据：本轮全量运行的 acceptance 证据目录 `test-logs/archive-reopen/acceptance/evidence/testh-archive-full-211711/cases/`（73 份：旧 51 + Archive 22）；全量日志 `run-full-211711.log`（48 KB）。
- 相比旧基线（159 tests / 28 suites）：+63 tests / +10 suites（acceptance +22、core +16、mod +25：Archive 24 + SyncSettings +1）。
- 说明：test-h 的汇总命令在 builder 启动 `clean` 前后读 XML 得 `suites=38 tests=222 pass=222 fail=0 err=0 skip=0`；builder-h 逐 suite 核对一致（acceptance 73 = 51+22；core 39 = 23+16；helper 20；mod 88；Smoke 2）。`build/test-results` 随 builder clean build 重建，最终 XML 以 clean build 后为准（§6.2）。

### 6.2 最终 clean build 与 jar（builder-h）

- 命令：`.\gradlew.bat clean build -I .\tools\init-mirrors.gradle --no-build-cache --console=plain`（21:27:10 起；builder-h 执行；**唯一一次** clean build；期间 test-h 未跑 gradle、未改源码）。
- 结果：**`BUILD SUCCESSFUL in 8m 31s`，exit code 0；38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped**（与 test-h 的 `run-full-211711.log` 222/222 一致；test-h 在 clean build 结束后独立从 `build/test-results/test/TEST-*.xml` 重新汇总：suites=38 tests=222 pass=222 fail=0 err=0 skip=0；逐 suite：acceptance 73（ArchiveReopen 13 + ArchiveAdopt 4 + ArchiveContract 5 + 旧 51）、core 39（archive 16 + 旧 23）、helper 20、mod 88（Archive 24 + SyncSettings 8 + 旧 56）、Smoke 2）。
- **最终产物**：`build/libs/savesync-0.1.0.jar`，527,719 B，21:27:18，SHA-256 **`acd654c073a15f393cc862864acb8a48de4b392b327237c9cd0bd852de52461d`**（= 候选 acd654c0，字节一致；167 entries / 150 classes；含 `dev/savesync/archive/**`、5 个 Archive UI、4 个 mod Archive 纯逻辑类、lang 105/105、配置 32 键）。
- 构建记录：`docs/logs/build-release.log` 新段（头部 T15–T21：`Date 2026-12-30`、`clean build ran 21:27:10-21:35:42`、`Result BUILD SUCCESSFUL in 8m 31s, exit code 0`、`Artifact 527719 bytes`、`SHA-256 acd654c0…`、`Tests 38 suites / 222 tests / 222 passed / 0 failed / 0 errors / 0 skipped`、`Source freeze: core 20:56:46 / mod 21:05:08 / tests 21:14`、142 源文件 build 前后哈希一致）；原始构建输出 `E:\save-sync-mod-test\build-logs\final-clean-build-archive.log`（builder-h）。
- 验收证据：`test-logs/acceptance/20261230-132721/cases/`（73 份；builder-h clean build 未注入 `SAVESYNC_ACCEPTANCE_RUN`，RUN_ID 取 UTC 时间戳 `20261230-132721`；含 Archive 22 份 + 旧 51 份）。
- 备注：`docs/logs/build-release.log` 为累积文件，尾部仍保留更早轮次（2026-12-29 首轮 75 tests 的 `4m 23s` 段）历史记录；以文件**头部 T15–T21 新段**为准。

### 6.3 真实 GitHub Actions 线上实测（workflow-h 提供，**非 test-h 独立结果**，仅引用）

> 以下为 workflow-h 2026-12-30 21:xx 在真实 Structure-1 仓库（临时 `test-` 前缀 tag/release，`main` 未改）的实测摘要，证据以其 `docs/ARCHIVE-WORKFLOW-NOTES.md`（§10 真实 run 清单/§11 mock/§13 未验证项）+ `test-logs/archive-workflow/`（README 索引；`real/run1..run7`；`local-mock/*.log`+`summary.txt` 54 PASS/0 FAIL）为准。test-h 未执行真实 Actions、未触网。

- **真实 run 清单（7 次）**：
  - **run1 `52755356828` failure**：v2 untagged draft bug；fallback cleanup 删 release `503939235`、verified（清理路径真实生效）。
  - **run2 `52757949599` success**：e2e 真实归档——tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、release `503958906`、assets `0-part-001.zip` 1,951,189 B sha256 `2d424584…40b2` + `0-SHA256SUMS.txt` 81 B、archive 1,951,189 B、1 片；独立 **48/48** 核对。
  - **run3 `52757490592` success**（workflow-h）：`test-` tag `test-small2-0-56ba73227d091817e86a51fb9adca67d9de7fcdf-SaveSync-2026-12-30-21.14`；C=`56ba7322…`；archive_seq=0；part_mib=1 → 2 片（1,048,576 B / 902,613 B）+ `0-SHA256SUMS.txt` 162 B；archive.zip 1,951,189 B sha256 `6967c5ed…`；release `503955752`；**34/34 + 下载两片重算 sha、合并 sha=summary、zip testzip/23 files/26 entries/排除项，PASS**（已清理）。
  - **run4 `52758230513` failure**：`part_mib=2000` → `part_mib=2000 rejected: must be 1..1999 MiB…`，无副作用。
  - **run5 `52758230624` failure**：`source_ref` 不存在 → `source_ref does not exist on remote: …`，无副作用。
  - **run6 `52759052548` failure**：已存在 tag → `refusing to overwrite: tag already exists on remote…`；e2e release 字节级未变。
  - **run7 `52759531930` success**：main 全量树 root C `2faf4798…`；part_mib=64 → **24 片**（23×67,108,864 + 11,988,422 B）+ `0-SHA256SUMS.txt` 1,944 B；archive 1,555,492,294 B sha256 `f3890b3a…`；release `503972127`；package 61 s / upload 267 s / 全 run 449 s；**34/34 PASS**。
  - 最终远端：仅 `main@384914aa…`，releases/tags/archive refs = 0（临时测试物已清理）。
  - **如实缺口**：run7 的 24 片本机全量下载重组未完成（release 在下载中 13:37:37Z 被清理；part-001 已核对，其余 404），由 run 内 `unzip -tq` + 重组 sha + API `digest` 全量对照 + run3/run2 全链下载覆盖。
- **v3 真实成功（run3）的发布流程**：a) dispatch `ref=main` → run `display_title`/`name`=`SaveSync Archive <tag>`；b) 校验后 `POST /git/refs` 建 tag → `POST /releases`（draft=true）取 id → `POST uploads.github.com/.../releases/<id>/assets?name=...` → `GET /releases/<id>/assets` 校验 → `PATCH /releases/<id>` `draft=false` 发布 → `GET /releases/tags/<tag>` 与 `GET /git/ref/tags/<tag>` 再校验；c) 成功时 release 必达 `draft:false` 且资产齐全（API `digest` 全有且与 SHA256SUMS 一致）；d) 失败/取消时 workflow 自行按 tag/RELEASE_ID 删 release + 仅当 tag 指向 target 时删 tag（run1 实测 fallback cleanup verified）；worker 仍做 best-effort 清理；e) worker 只认 published release + ≥1 个 `<seq>-part-*.zip` **且** `<seq>-SHA256SUMS.txt`（与 core-h 约定一致，run2/run3/run7 实测成功时两者都在）。
- **v3 工作流实际调用顺序**（workflow-h 实测；与本报告 mock 的 worker 侧调用相互独立）：a) dispatch `ref=main` → run `display_title`/`name`=`SaveSync Archive <tag>`；b) 校验后 `POST /git/refs` 建 tag、`POST /releases`（draft=true）取 id、上传 `POST uploads.github.com/.../releases/<id>/assets?name=...`、`GET /releases/<id>/assets` 校验、`PATCH /releases/<id>` `draft=false` 发布、`GET /releases/tags/<tag>` 与 `GET /git/ref/tags/<tag>` 再校验；c) 成功时 release 必达 `draft:false` 且资产齐全；d) 失败/取消时 workflow 自行按 tag/RELEASE_ID 删 release + 仅当 tag 指向 target 时删 tag；worker 仍做 best-effort 清理；e) worker 只认 published release + ≥1 个 `<seq>-part-*.zip` **且** `<seq>-SHA256SUMS.txt`（与 core-h 约定一致，实测成功时两者都在）。
- 与本报告关系：本报告 mock 验证 worker 发出的 dispatch inputs/run 轮询/release 校验/失败清理**请求契约**；workflow-h 验证真实 workflow 执行、真实附件字节/校验和/发布/tag/清理。两者互补，不互相替代。

## 7. 未覆盖 / 限制（test-h）

1. **真实 GitHub Actions 执行**：workflow 实际运行、分片 zip 生成/合并、`<seq>-part-NNN.zip` 字节、`SHA256SUMS` 内容、release notes、真实 git tag 指向 C、真实 API `digest`/分页/限流/权限错误、失败清理（trap 删除 release/tag）→ **workflow-h 线上实测**（`docs/ARCHIVE-WORKFLOW-NOTES.md`）；本报告 mock 只验证 worker 侧 dispatch/run/release 元数据契约。
2. **真实附件/zip 排除内容**（`.git/`、`.github/`、`savesync-archive-seq.txt`、voxy/日志/session.lock）→ workflow-h；test-h 仅验证 C 树包含 workflow+seq+1 且无 `.git`，未生成 zip。
3. **真实 GitHub API 鉴权/权限**（Contents/Actions/Workflows R/W + Metadata R；401/403/404/422 硬失败清理、5xx 软重试）→ workflow-h 真实验证 + core-h harness/单测；本报告 mock 未模拟鉴权失败。
4. **真实 Structure-1、真实 D/E 存档、真实 `main` 归档**：未做（需 lead 批准；test-h 全程本地 bare 小仓库，不触网、不动正式存档）。
5. **游戏内 UI/命令/5s 按钮/门禁屏/托盘气泡**：`/savesync archive` 命令输入与世界内限制、确认窗 5s 倒计时与“继续”按钮 enabled、Esc/取消、`ArchiveBlockScreen`/`ArchiveCheckingScreen`/`ArchiveMismatchScreen` 渲染与按钮、ADOPT 提示与“强行覆盖本地并继续”、托盘气泡视觉、重启自动启动 worker/续跑、helper 互斥运行时行为 → **e2e-h 实机** + mod-h 单测/夹具；本报告 G-05 仅断言纯逻辑（`ArchiveGatePolicy`/`ArchiveCommandPolicy`/`ArchiveConfirmTiming`/`ArchiveLauncher`），D-03 仅断言 `enqueueArchive` 的 helper/journal 拒绝；D-01/E-01 以 `op.active()`/`listActive` 作为门禁应挡的依据。
6. **父进程存活时“不设超时（24h+）”**：本报告 worker 均 `--no-parent-wait`（每步按 `--timeout-seconds`）；父活/父死切换、`--dwell-seconds` 气泡停留由 e2e-h/core-h harness 覆盖。
7. **`--tray true` 视觉**：仅 `--tray false` 回退验证（`traySupported=false`）；`traySupported=true`/气泡显示由 e2e-h/实机。
8. **C-01 强杀方式**：`Process.destroyForcibly()`（非进程树/Job）；在途子 git push 可能完成或失败，测试接受两者并以幂等结果为准。未模拟断电/磁盘损坏/多个 worker 同时被杀。
9. **ADOPT 失败回滚**（换入后校验失败 → 从备份回滚旧存档）：E-02 覆盖“clone 校验失败在移动前 → 旧存档原地完好”；E-04 覆盖 CLONED/BACKED_UP 续跑成功；**未构造“已换入但校验失败”的回滚路径**（需要注入损坏的 tmp clone 且通过前置校验，或换入后篡改；属 core-h 单测/代码审查覆盖；本报告未做）。E-03 强杀后中断不变量（旧存档在原路径/备份/新已换入三者之一）已验证。
10. **父进程死亡/worker 变孤儿、`--token-env` 从环境读取（非文件）、token 经 git env 注入推送到真实远端**：本报告 token 从 `--token-file` 读取并用于 mock Authorization 头（hasAuth）；push 目标是本地 bare（不鉴权）；真实 HTTPS 推送鉴权由 workflow-h/e2e 实机。
11. **CI Linux**：archive 测试继承 `AcceptanceTestBase`（E 盘测试根 `assumeTrue`）→ Linux CI 跳过，不计入 CI 通过数；Windows 本机 22/22（§3）。未在 Linux 实际运行这些用例；若要在 Linux 启用，需把夹具根从 `E:\save-sync-mod-test` 参数化并重新评估 hook/CRLF/路径差异。
12. **多附件/大文件（>2 GiB、part_mib 1800 实际切分、voxy 大文件分片流）**：未做（小夹具，zip 仅 1–2 个 mock 资产名）；属 workflow-h 真实 Actions。
13. **并发多设备同时归档/ADOPT、服务器端强制推送保护/分支保护**：未覆盖（本地 bare 无保护）；由契约/文档说明与真实环境。
14. **`enqueueAdopt` 的参数信任**：mod 从 `ArchiveRemote.read` 得到 remoteSeq/remoteMainSha 传给 enqueue；worker 再 clone 校验；E-02 覆盖不匹配拒绝；未做 TOCTOU（read 后远端又变）场景——worker 校验 clone HEAD==remoteMainSha 会拒绝，逻辑上安全（core-h 覆盖）。

## 8. 复现命令与证据索引

### 8.1 复现（Windows 本机；需 E 盘测试根可写）

```powershell
$env:JAVA_HOME='D:\JDK\jdk-21.0.11.10-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"
cd E:\JavaProjects\save-sync-mod
# 全 Archive 组（22 测，~2 分钟）
$env:SAVESYNC_ACCEPTANCE_RUN="testh-archive-final-$(Get-Date -Format 'HHmmss')"
$env:SAVESYNC_ACCEPTANCE_EVIDENCE_DIR="$PWD\test-logs\archive-reopen\acceptance\evidence"
.\gradlew.bat -I tools/init-mirrors.gradle test --tests "dev.savesync.acceptance.Archive*" --console=plain
# jar 级 CLI（候选 jar 作 worker classpath；a00/a01/b01）
$env:SAVESYNC_ARCHIVE_CLASSPATH="$PWD\build\libs\savesync-0.1.0.jar"
.\gradlew.bat -I tools/init-mirrors.gradle test `
  --tests "dev.savesync.acceptance.ArchiveReopenAcceptanceTest.a00*" `
  --tests "dev.savesync.acceptance.ArchiveReopenAcceptanceTest.a01*" `
  --tests "dev.savesync.acceptance.ArchiveReopenAcceptanceTest.b01*" --console=plain
```

- 夹具根：`E:\save-sync-mod-test\work\<RUN>\archive\<case>`（每个用例 `finally` 清理）；token canary 文件：`E:\save-sync-mod-test\work\<RUN>\archive-token-<case>.txt`（用例结束删除）。
- 环境：Windows 11；JDK 21.0.11（Temurin）；git 2.54.0.windows.1；Gradle 9.8.2 wrapper；本机 `core.autocrlf=true`（ADOPT 克隆的 CRLF 现象源于此，见 §5.3）。
- 测试不修改真实 `D`/`E` 正式存档（仅 `E:\save-sync-mod-test\work` 下临时目录）。

### 8.2 证据索引（test-h）

| 用途 | 路径 |
| --- | --- |
| **Archive 最终整组 22/22** | `test-logs/archive-reopen/acceptance/run-archive-final-211215.log`（RUN=`testh-archive-final-211215`；22 份证据 `test-logs/archive-reopen/acceptance/evidence/testh-archive-final-211215/cases/`） |
| 增补 F 前 20/20 | `test-logs/archive-reopen/acceptance/run-archive-all-210650.log`（`evidence/testh-archive-all-210650/`，20 份） |
| 修复验证 8/8（E-01/C-01/G-01..05） | `test-logs/archive-reopen/acceptance/run-fix-210401.log`（`evidence/testh-archive-fix-210401/`） |
| 首轮 15/7（并发构建+测试侧） | `test-logs/archive-reopen/acceptance/run-main-205623.log`（`evidence/testh-archive-main-205623/`） |
| 18/20（E-01/C-01 测试侧） | `test-logs/archive-reopen/acceptance/run-archive-210126.log`（`evidence/testh-archive-210126/`） |
| 首轮契约 4/5（G-01 断言过严） | `test-logs/archive-reopen/acceptance/run-contract-205559.log` |
| **jar 级 CLI**（候选 `acd654c0…`：`--help` + mock ARCHIVE 成功 + run 失败清理重试） | `test-logs/archive-reopen/acceptance/run-jar-cli-211518.log`（3/3 PASS，18s；证据 `evidence/testh-archive-jar-211518/cases/`）；`jar-cli-help-211703.txt`（直接 --help exit 0，3158B）、`jar-cli-meta-211703.txt`（SHA/计数）；首唤 `jar-cli-help-211518.txt` 为 PowerShell 拆参假失败（见 §2.4） |
| **全量 gradle test（含旧 159 回归）** | `test-logs/archive-reopen/acceptance/run-full-211711.log`（38 suites / 222 tests / 222 passed / 0 failed；8m38s；RUN=`testh-archive-full-211711`；acceptance 证据 `test-logs/archive-reopen/acceptance/evidence/testh-archive-full-211711/cases/` 73 份） |
| **最终 clean build（222/222，8m31s，jar acd654c0…）** | `docs/logs/build-release.log` 新段（头部 T15–T21）；原始输出 `E:\save-sync-mod-test\build-logs\final-clean-build-archive.log`；验收证据 `test-logs/acceptance/20261230-132721/cases/`（73 份）；XML `build/test-results/test/TEST-*.xml`（38 suite，test-h 独立汇总 222/222） |
| 编译日志（archive 阶段） | `test-logs/archive-reopen/acceptance/compile-*.log`、`archive-compiletest-205546.log`、`test-logs/archive-compile-probe-210627.log` 等 |
| workflow-h 真实 Actions | `docs/ARCHIVE-WORKFLOW-NOTES.md`（workflow-h；真实 run URL/asset 列表/失败清理实测）——与本报告分开 |
| core-h 开发自测 | `test-logs/archive/run-20261230-205731/`、`docs/ARCHIVE-CORE-NOTES.md`——与本报告分开 |
| e2e-h 实机 | `docs/E2E-REPORT.md`、`test-logs/e2e/...`——与本报告分开 |
| 上一轮（T11–T14）独立验收 | `docs/TEST-REPORT.md` §0（159 tests） |

## 9. 结论

在 test-h 独立验收范围内（本地 bare + 独立 mock GitHub API + 独立 JVM worker；A–G 共 22 用例，最终 **22/22 PASS**；jar 级 CLI **3/3 PASS**；全量回归 **222/222**、38 suites；最终 clean build **222/222**、jar `acd654c0…`），**归档重开实现对 `ARCHIVE-REOPEN.md` v1 的核心流程、失败处理、分片续跑、安全前置、ADOPT 备份/替换/续跑、队列串行/崩溃重启、纯逻辑契约均符合预期，未发现产品缺陷**。真实 Actions/zip/附件/真实 API 与游戏内 UI/实机体验以 workflow-h、e2e-h 的独立报告为准，不与本报告混同。
