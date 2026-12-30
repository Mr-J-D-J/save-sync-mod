# 归档重开（Archive & Reopen）设计与契约（2026-12-30）

> 用户需求：把当前存档快照归档到 GitHub Release（单个 release 多个 ≤2 GiB 附件），再用**单提交强制推送**覆盖原仓库历史；其他设备通过归档序号检测，选择覆盖本地或取消；命令只能从非目标存档的世界内输入。
> 本文是 T15–T21 的施工契约（v1）。实现可补充字段，但以下文件名、标签规则、状态语义、外部行为必须一致；变更须同步 lead + 相关 owner。

## 1. 固定名字与常量

| 项 | 值 |
|---|---|
| 归档序号文件（存档根目录，受管/随提交） | `savesync-archive-seq.txt`，十进制非负整数，默认 0（缺失/非法按 0 读）；末尾换行可有可无 |
| Workflow 文件（Structure-1 默认分支 `.github/workflows/`，并随每次重开提交保留） | `savesync-archive.yml` |
| Workflow 显示名 / run-name | `SaveSync Archive` / `SaveSync Archive <tag>`（`run-name` 输入，用于按 tag 唯一定位 run） |
| GitHub Release tag | `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`；seq=本次分配序号（旧序号），C_sha=新单提交 C 的 40 位 SHA，tagUser=存档仓 `git config user.name`（当前 `SaveSync`），时间=发起请求时本机本地时间（分钟精度，时区本地） |
| 附件 | 同一个 release 内：`<seq>-part-001.zip`, `<seq>-part-002.zip`, ...（每个 < 2 GiB；默认分片 1800 MiB；`part_mib` 输入仅测试用可调）；`<seq>-SHA256SUMS.txt` |
| 临时 ref | `refs/savesync-archive/<runId>`（runId 为 UUID；成功后删除，失败清理） |
| 归档操作状态目录 | `<gameDir>/config/savesync/archive/`；每存档一个 `<repoKey>.op.json`（repoKey 复用 `HelperIpc.repoKey`）；worker 锁 `worker.lock` |
| Worker 日志 | `<gameDir>/logs/savesync-archive.log`；worker 入口 `dev.savesync.archive.ArchiveWorkerMain` |
| Worker 队列 | 扫描 stateDir 下非终态 op；按 `createdAtMs` 升序**单进程串行**处理；无待办后短暂空转/释放锁退出 |

**tagUser 说明**：用存档仓 `git config user.name`（当前 `SaveSync`；用户确认使用它），不是 GitHub 登录名；不合 tag 字符（空白、`~^:?*[\\`、`..` 等）替换为 `-` 并截断；原始名字写 release notes。当前配置值 `SaveSync` 本身合法。tag 长度 < 100。

## 2. 核心对象 C（单提交）

1. 归档请求来自本地受管存档；`C` 是**无父提交（root/orphan）**的 commit，tree = 当前快照：受管工作树文件 + `.github/workflows/savesync-archive.yml`（保留）+ `savesync-archive-seq.txt`（内容 = `seq+1`），无 `.git`。
2. C 在本地用 git plumbing 构造（临时 index / `write-tree` / `commit-tree`；不 checkout 旧历史到工作区），其 SHA 在发布前已知。tag 名、release、main 最终都指向同一个 C。
3. `seq` 读取：`max(根目录 seq 文件值, 上次失败尝试预留值)`（预留值持久化在 state；失败可留空号；成功时 C 内 seq 文件=分配 seq+1）。首次 = 0 → tag 以 `0-` 开头、zip 前缀 `0`、C 内文件为 `1`。失败/取消：不改变本地根目录 seq 文件，不改变远端 main；C 不发布。
4. 归档 zip 内容 = C 的受管快照，**排除** `.git/`、`.github/`、`savesync-archive-seq.txt`（控制/工具元数据）；voxy/日志/session.lock 等沿用现有受管排除，不在 zip。压缩包是仓库快照（含 `.gitignore` 与分片 `.sync-chunks` 等受管文件），release notes 写恢复方式。
5. 重开成功后本地 main=C 且工作区=C（seq 文件= seq+1）。旧本地历史不再在 main；不保留远端 backup 分支（归档 zip 就是备份；tag 指向 C）。

## 3. 外部流程（归档请求方，mode=`ARCHIVE`）

阶段（state.phase）：`QUEUED` → `PREPARING` → `UPLOADING_CHUNKS` → `DISPATCHED` → `WAITING_RELEASE` → `RELEASE_READY` → `FORCE_PUSHING` → `FINALIZING` → `COMPLETED`；失败 `FAILED`；预确认取消/未开始 `CANCELLED`。非终态都算 active（挡入口/不可打断）。

1. **确认前**（模组）：`/savesync archive <存档名>`；目标必须是受管、不是当前世界、无 active archive op、无活跃 helper/未完成 journal；错误在聊天栏红字说明、不开窗。
2. **确认窗**（模组）：明确写出目标存档名、模式与后果；按钮「取消」「继续」；「继续」**5000ms 后才可点**（倒计时）；Esc/取消 = 什么也不做。确认后写 op（`QUEUED`，seq 预留）并启动 worker；聊天栏提示已开始；**确认后不可取消**。
3. **Worker（独立 JVM，`ArchiveWorkerMain`）**：参数 `--game-dir <abs> --parent-pid <pid> --timeout-seconds <N> --token-file <abs> --token-env <name> --tray true --workflow savesync-archive.yml [--api-base <url>]`。父进程存活时**不设超时**（每步 timeout 视为无限/24h+）；父进程退出后，从下一分片/步骤开始，每个 chunk/步骤单独重置超时 = `timeoutSeconds`（缺省配置 `[archive].chunkTimeoutSeconds=1800`，范围 60–7200）。超时 → 保存 state 退出（不发失败结论）；下次启动/后续 worker 自动续跑。
4. **PREPARING**：fetch/ls-remote 取远端；验证目标本地可归档（见 §5）；读 seq；构造 C；写 state（targetSha, tagName, runId, stagingRef, chunk plan 等）；不改变 main。失败（含本地落后/分叉、脏到无法归档）→ `FAILED`，通知，**无远端副作用**。
5. **UPLOADING_CHUNKS**：在临时 ref 上分片上传 C 的快照对象，使最终 C 推 temp ref 时对象已齐。分片以提交链实现（每片一个临时 commit，父=上一片；每片一个独立 push，成功即持久化该片 commit SHA 与状态；超时/被杀后重跑：先 `git ls-remote origin <stagingRef>`，若远端已含本片期望 commit → 跳过并记完成；未含 → 重推）。最后把 C 推到 `refs/savesync-archive/<runId>`（对象齐后很快；同样可重试/比对）。任何失败/timeout → state 保留、退出可续。
6. **DISPATCHED/WAITING_RELEASE**：调 GitHub API `POST /repos/{owner}/{repo}/actions/workflows/savesync-archive.yml/dispatches`（`ref`=默认分支，inputs：`target_sha`=C、`source_ref`=stagingRef、`archive_seq`=seq、`tag_name`、`requester`=原始 git user.name、`part_mib`（默认 1800，测试可调）、`run_id`）。先查询是否已有同名 run（`display_title == "SaveSync Archive <tag>"`；manifest 持久化 runId）→ 有则复用不重复派发。轮询 run 状态（~5s）；成功后再 `GET releases/tags/<tag>` 确认 release 存在并校验至少 1 个 `<seq>-part-` 附件；保存 releaseId/url。失败（run conclusion failure/cancelled/timed_out 或 release 不存在）→ 清理 temp ref（及力所能及的半成品 release）→ `FAILED`，通知「归档重开失败：<原因>；未改动 main」；**绝不进入 FORCE_PUSHING**。
7. **RELEASE_READY → FORCE_PUSHING**：`git push --force origin C:refs/heads/<branch>`（C 已存在远端 temp ref，对象已全）。此阶段不可取消、无用户可见取消；父进程死后的超时/被杀按上述重试；重试前先 `ls-remote origin refs/heads/<branch>`：若已是 C → 视为成功跳过；否则重推。成功后本地 `reset --hard C`（仅目标存档，此时目标被挡不可打开；执行前确保无活跃 helper/无打开 world），然后删除 temp ref（best-effort）。任何 step 失败且重试仍失败 → 保持 active/记录，不宣称完成；用户入口继续被挡，重启自动续。
8. **FINALIZING → COMPLETED**：校验本地 HEAD==C、seq 文件=seq+1、工作区 clean；写终态；托盘通知成功；worker 继续队列/退出。COMPLETED 后目标可进入（此时 remote seq == local seq，正常门禁）。

**幂等/恢复**：state 每步/每片完成即原子落盘；worker 每次启动读取已有 state 继续。对已完成步骤用远端查询判定（stagingRef SHA、main SHA、tag/release 存在）避免重复 side effects；重复 dispatch 用 run 名唯一性避免；重复 force push 同 C 幂等。

## 4. 其他设备（mode=`ADOPT`，remote seq > local seq）

1. 门禁预检读 remote/latest seq & main sha（不 fetch 全仓）：`ArchiveRemote.read(repo, branch, tokenFile)`；若 `remoteSeq > localSeq` → 显示 `ArchiveMismatchScreen`（存档名、remote seq、local seq、警告）：按钮「取消（返回存档列表）」「强行覆盖本地并继续」。取消不做任何修改。
2. 确认后 enqueue ADOPT（state 记录 remoteSeq、remoteMainSha、runId），启动 worker，返回列表；target 在完成前被 block screen 挡住。
3. Worker ADOPT：`git clone --depth 1 --single-branch --branch <branch> <originUrl> <gameDir>/savesync-archive-tmp/<repoKey>-<runId>`（带 token env；不得改写旧本地仓）；校验 clone HEAD==remoteMainSha、seq==remoteSeq、是单提交 root、内容非空；把旧存档整目录 rename 到 `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>`（**必须备份**）；把 clone 目录 rename 到原 save 路径；清理 state tempPath，标 COMPLETED；托盘通知。任一步中断：state 记录子阶段/backupPath/tmpPath，重启续跑；若已 move 旧存档但新未就位，继续完成或回滚 backup。失败 → 尽量恢复旧存档；`FAILED`；下次点存档仍会再次提示（seq 仍不匹配）。
4. 覆盖成功后 local seq=remoteSeq、HEAD=remoteMainSha、clean；下一次点存档预检相等 → 走正常门禁（应 UP_TO_DATE_CLEAN）。
5. ADOPT 超时/被杀：父进程退出后每步超时；state 持久化；下次启动自动队列续跑；target 全程被挡。
6. ADOPT 不做取消（确认后）；取消只在确认前（返回列表）。

## 5. 归档请求安全前置（worker 必须复核）

- 目标 repo 是受管（origin 命中 allowlist、非 PUSH_BLOCKED）；有 `.git`；当前无 active helper（helper state 非终态/进程活）、无未完成 push journal、无 active archive op；目标非当前打开 world（模组命令已检查；worker 再查 `session.lock` 未被占？至少不写工作区）。
- `git fetch origin <branch>` 或至少 `ls-remote`；验证 **remote main 是本地 HEAD 的祖先**（本地不落后、不分叉）；`local ahead/equal` 允许（归档包含本地新提交）；否则 FAILED 并在 tray 说明“本地落后/分叉，请先同步”。
- 本地工作区必须 clean（`git status --porcelain` 空；或只允许元数据差异，不允许）；若 dirty → FAILED 要求先同步/提交；不自动 stash/提交，避免吞数据。
- 归档本地头 `HEAD` 作为快照基础；若上次失败预留了 seq，用 `max(rootSeq, reservedSeq)`。

## 6. 模组集成（mod-h）

- 命令：`/savesync archive <存档名>`（别名可 `/savesync archive-reopen <name>`）。仅世界内；目标=当前世界 → 聊天栏报错「不能在要归档重开的存档内执行…」；未受管/不存在 → 报错。不能有当前 active helper/journal/archive（报错）。
- `ArchiveConfirmScreen`：标题/说明（目标名、seq、tag 预览、两阶段「先发 Release 再强推单提交」、确认后不可取消、游戏进程退出后中断可续、失败不重置）；「继续」倒计时 5s（5000ms）后可点；取消/Esc 返回游戏。确认 → `ArchiveStore.enqueueArchive` → `ArchiveLauncher.ensureWorker` → 聊天提示。若 enqueue/launch 失败 → 红字报错，保持游戏。
- `ArchiveBlockScreen`：门禁最前/在现有 pending 检查前检查 `ArchiveStore.read(gameDir, save)` non-terminal → 只显示「该存档正在归档重开（<阶段>），不能进入，不可打断」+「返回存档列表」；不启动同步、不 openWorld。
- 归档序号比较：在现有三关（CANCEL_PENDING→活跃 helper→未完成 journal）之后、正常 `startSync` 之前，门禁预检 `ArchiveRemote.read`：
  - `remoteSeq > localSeq` → `ArchiveMismatchScreen`（取消 / 强行覆盖本地并继续）；确认覆盖 → enqueue ADOPT → ensureWorker → 返回列表；取消 → 返回列表。期间点该存档走 `ArchiveBlockScreen`（active ADOPT）。
  - 读取失败/无网络：交回原门禁/显示既有「无法连接 GitHub」错误，不要误开。
  - 相等或 legacy(均 0/缺文件) → 原正常门禁。
- 其他设备（E 副本、D 正式实例）也需 `.github/workflows/savesync-archive.yml` + `savesync-archive-seq.txt` 在树中；seeder-h 负责 Structure-1 main 预置 + E/D 同步。
- 配置新增 `[archive].enabled=true`、`chunkTimeoutSeconds=1800`（60–7200）；总计 32 键；lang zh/en 补齐；`/savesync` 帮助加命令；`archive.enabled=false` 时命令提示禁用（门禁仍识别 active/adopt？默认 true）。
- Worker 启动：独立 JVM（仿 `HelperLauncher`，轻量 JVM 参数 `-Xms16m -Xmx96m` 等；worker 用 JDK HttpClient + git 子进程，内存略大于 helper，目标 <150 MB）；classpath 用当前 jar/classes；detach，不 waitFor；`ensureWorker` 若已有活 worker 则不重复启动；所有目标通过 stateDir 队列。
- 托盘通知（worker）：失败/超时/归档成功/覆盖成功；文字包含存档名与原因；`traySupported=false` 回退日志。模组侧聊天/门禁提示由 mod-h 实现。

## 7. 公开 API（core-h 落盘后可按实现细化，但须稳定供 mod-h 使用）

```java
package dev.savesync.archive;
public final class ArchiveStore {
  public static Path stateDir(Path gameDir);
  public static ArchiveOp read(Path gameDir, Path repoOrSaveDir);
  public static java.util.List<ArchiveOp> list(Path gameDir);
  public static ArchiveOp enqueueArchive(Path gameDir, Path saveDir, String saveName) throws ArchiveException;
  public static ArchiveOp enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq, String remoteMainSha) throws ArchiveException;
}
public final class ArchiveOp {
  public String repoPath(); public String saveName(); public String mode(); public String phase();
  public int seq(); public String tagName(); public String targetSha(); public String runId();
  public String backupPath(); public String failureReason(); public long createdAtMs(); public long updatedAtMs();
  public boolean active(); public boolean completed(); public boolean failed();
}
public final class ArchiveRemote {
  public static final class RemoteInfo { public final int seq; public final String mainSha; public final boolean seqPresent; ... }
  public static RemoteInfo read(Path repo, String branch, String tokenFile) throws ArchiveException;
  public static int readLocalSeq(Path repo);
}
```
- `ArchiveWorkerMain` 入口与参数见 §3；`--api-base` 可指向测试 mock；`--tray false` 供测试。具体以 core-h 落盘为准并通知 mod-h。
- core-h 必须提供不启动真实 HTTP 的 core 单元测试 + `ArchiveWorkerMain` 本地 bare + mock GitHub API harness；test-h 独立验收。

## 8. 在线 Workflow（workflow-h）

- Structure-1 仓库 `.github/workflows/savesync-archive.yml`；`on: workflow_dispatch` inputs：`target_sha`、`source_ref`、`archive_seq`、`tag_name`、`requester`、`part_mib`（默认 1800）、`run_id`；`permissions: contents: write`；`run-name: SaveSync Archive <tag>`。
- Steps：校验输入（SHA 40hex、tag 安全、ref 以 `refs/savesync-archive/` 开头、seq 数字、tag 与输入一致）；`git fetch origin "$SOURCE_REF"` + `git checkout --detach "$TARGET_SHA"`、验证 `git rev-parse HEAD==target_sha`；`df -h`；`git archive`/zip（排除 `.git`、`.github`、`savesync-archive-seq.txt`）→ `archive.zip`；`split -b <part_mib>MiB` 成 `<seq>-part-001.zip`…；`sha256sum` 生成 `<seq>-SHA256SUMS.txt`；验证每片 <2GiB；校验 tag 不存在；`gh release create "$TAG" --target "$TARGET_SHA"` + `gh release upload`；失败 trap 删除半成品 release/tag（best-effort）；打印 JSON 摘要（asset 名/大小/sha256、release url）。
- release notes：tag、seq、requester、target SHA、创建时间、分片列表、合并恢复说明（`copy /b` 或 `cat parts > save.zip`，解压后放入 saves；提示 voxy 按原规则重建；这是仓库快照 zip）。
- 默认 `GITHUB_TOKEN`（`contents: write`）创建 release/上传；PAT 不进 workflow。
- 验收：真实 dispatch 测试（非 main 重置；使用 test tag + draft/临时 release，随后清理）；验证多片、校验和、失败清理、run 可按 `display_title` 查到；workflow 在默认分支存在后重开提交 C 仍带同一 workflow 文件。
- **测试约束**：真实 Structure-1 测试不得改动 `main`（除非 lead 明确批准最终实测）；使用 `refs/savesync-archive/test-*` 临时 ref + `test-` 前缀 tag/release，测后清理；不改 D/E 存档数据。

## 9. 验收清单（test-h / e2e-h / builder-h）

- core/单元：seq 分配/失败空号/根文件；C 无父、树含 workflow+seq+1、不含 .git；zip 排除项；staging 分片、幂等跳过、崩溃恢复；release 失败无 main 改动/temp ref 清理；workflow success 未生成 release → 失败；force push 后 main=C/tag=C；两设备 remote seq 检测；ADOPT 备份/替换/中断恢复/失败回滚；命令拒绝目标世界；5s 按钮、block/mismatch 判定纯逻辑。
- 独立验收：mock GitHub API 服务器（dispatch、runs、releases、assets、contents）+ 本地 bare remote；真实 Actions workflow 测试另计。
- 实机 E2E（授权/环境允许时）：命令输入 → 警告 5s → 确认 → 后台 → 目标被挡 → 完成可进入；ADOPT 流程（小仓库模拟/真实测试）；失败通知；重启续跑；真实 Structure-1 归档仅在 lead 批准下做。
- 文档：用户指南/部署/安全/架构/契约/测试计划/报告同步；权限说明（Contents/Actions/Workflows R/W + Metadata R；为什么不给 Administration/Secrets 等；tag 用户名为 git user.name=SaveSync 的原因；workflow GITHUB_TOKEN 不接收 PAT）。

---

## 11. 实现同步注记（v1.1，2026-12-30；docs-h 整理，非规范原文）

> 本节把已落盘实现相对 v1 的**补充/差异**汇总，便于阅读契约时对照；权威实现细节见 [ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[MOD-NOTES.md](MOD-NOTES.md)（§7.11、§8.7–8.9、§9.5）、[ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)；用户流程见 [USER-GUIDE](USER-GUIDE.md#归档重开archive--reopen)；验证状态见 [ARCHIVE-TEST-REPORT.md](ARCHIVE-TEST-REPORT.md)、E2E-REPORT、最新 `build-release.log`。**若本节与 §1–§9 冲突，以已落盘实现 + 上述实现笔记为准；未列出的 v1 规则仍适用。**

1. **Worker CLI 补充**（§3.3/§7）：`--game-dir --parent-pid --timeout-seconds --token-file --token-env --tray true --workflow savesync-archive.yml` 之外，正式调用还传 `--branch <目标分支>`（默认 `main`，可 `archive-e2e` 等测试分支）、`--dispatch-ref <dispatch ref>`（默认 `main`，workflow 文件所在分支）、`--allowed-remote <managedRemote>`（可重复；不传则仅 Structure-1）、`--push-blocked-remote`、`--allow-public-remote-sync`；本地 bare/mock 测试用 `--owner/--repo/--api-base/--part-mib/--chunk-bytes/--poll-ms/--tray false/--no-parent-wait/--log-file/--dwell-seconds`；`--api-base` 默认 `https://api.github.com`。mod `ArchiveLauncher` 的测试钩子 env：`SAVESYNC_ARCHIVE_{API_BASE,OWNER,REPO,PART_MIB,POLL_SECONDS,DISPATCH_REF}`（正常游戏不设）。worker 无内置自动续跑/重试循环——超时/被杀后由 mod `ensureWorker`（重启游戏 / 再次操作）或下一个 worker 启动续跑。
2. **分片上传**（§3.5）：分片字节默认 **256 MiB**（`--chunk-bytes`）；分片提交链是**确定性**的（每片临时 commit 含前 i 片累计树）；重跑 `ls-remote stagingRef`：已是 C → 跳过；是某片 commit → 从下一片续；未知 → 从 0 重推（**仅临时 ref 用 force**）。
3. **op JSON 字段补充**（§2/§3；实现见 ARCHIVE-CORE-NOTES §4）：`reservedSeq, branch, stagingRef, originUrl, owner, repo, partMib, chunkBytes, plannedChunks, chunkShas[], chunksPushed, stagingFinalPushed, dispatchSent, dispatchAttempts, lastDispatchAtMs, githubRunId, runUrl, releaseId, releaseUrl, localSeqBefore, tagUser, requesterRaw, subStage, tmpPath, remoteSeq, remoteMainSha, remoteMainAfter, localHeadAfter, seqAfter`（另含 §3 列出的基础字段）；**无 `outcome`/`unknown` 字段**——`COMPLETED` 成功；`FAILED`+`failureReason` 明确失败；**超时/被杀/可重试网络失败=保持 active 原 phase、不写失败结论**；`CANCELLED` 仅确认前/未开始。终态 op 保留不删；同一存档重新归档覆盖 op（新 runId）。
4. **`ArchiveRemote.read` 实现**（§4/§7）：本地/`file://` origin → `git ls-remote` + `git -C <origin> show <sha>:savesync-archive-seq.txt`（不 fetch 全仓）；GitHub → REST `GET /git/ref/heads/<branch>` + `GET /contents/savesync-archive-seq.txt?ref=<branch>`（raw；404 的 seq→0/absent；认证/网络/分支不存在/API 错→`ArchiveException`）；其它远端 → `ls-remote` 取 SHA，seq 尝试本地对象/失败抛错。读取失败由门禁交回原同步门禁（不误开）。
5. **门禁顺序补充**（§6/§7.10/§4.1）：`OpenGateCoordinator.tryIntercept` 实际为 **⓪ 活跃 archive op → `ArchiveBlockScreen`（最高优先；任何开关）→ ① journal `CANCEL_PENDING` → ② 活跃写者 helper → ③ 未完成 journal → ④ `archive.enabled && enabled && autoPull` 时进 `ArchiveCheckingScreen`（异步只读预检；可取消；迟到结果丢弃）→ `remoteSeq > localSeq` → `ArchiveMismatchScreen`；相等/均 0/缺失 seq（legacy）/local 更大 → ⑤；读取失败/超时 → 交回 ⑤（20 s 更新检查会报连接错误/超时，不直接 openWorld）→ ⑤ 原同步门禁**。预检耗时不计入 20 s 预算（SyncGateScreen 重新计时）。`archive.enabled=false` 不做 ④；`autoPull=false`/`enabled=false` 不做 ④，但 ⓪–③ 仍查。
6. **界面（实际落盘）**：`ArchiveConfirmScreen`（窗口 `SaveSync · 归档重开确认`，主标题 `归档重开确认（ARCHIVE）`；按钮 `取消`/`继续（N 秒）`→`继续`；`HOLD_MS=5000` 从建窗起算；仅此屏有 5 s 倒计时）；`ArchiveBlockScreen`（窗口 `SaveSync · 归档重开进行中`，主标题「该存档正在归档重开，不能进入」；正文「存档 [X] 正在归档重开（<模式中文>，阶段：<中文阶段>）。\n不能进入，也不可打断。」+ 归档序号/tag/进度 + 说明；唯一按钮 `返回存档列表`；Esc/关闭同）；`ArchiveMismatchScreen`（窗口 `SaveSync · 远程已归档重开`，主标题「远程已归档重开（归档序号不一致）」；按钮 `取消（返回存档列表）`/`强行覆盖本地并继续`；Esc=取消；**无 5 s**）；`ArchiveCheckingScreen`（窗口 `SaveSync · 归档序号预检`，主标题「正在检查归档序号…」；按钮 `取消（返回存档列表）`；Esc/关闭=取消；**无倒计时**，依赖 core 网络超时）。确认失败两类：入队失败 → 红字标题「归档重开未能开始」+`重试`/`关闭`（可重新确认）；已入队但 worker 未起 → 「归档任务已入队，但后台 worker 未启动」+`重试启动 worker`/`关闭`（不重复入队；目标已 Block）。ADOPT 入队失败/worker 失败同理（Mismatch 屏红字 + `重试启动 worker`）。
7. **`archive.enabled=false` / `autoPull=false`**：`archive.enabled=false` → 命令 DISABLED、不预检/不提示 ADOPT，但 ⓪ 仍 Block 活跃 op、`SaveSyncRuntime.start()` 仍会 ensureWorker 续跑已入队 active op（worker 无开关）；`autoPull=false`/`enabled=false` → ⓪–③ 仍查，不预检。
8. **Worker 启动/锁**（§3.3/§7）：`worker.lock` 为纯文本两行 `pid`\n`startedAtMs`；抢不到锁短重试约 6 s 后 exit 0；队列按 `createdAtMs` 串行；无待办退出；mod `SaveSyncRuntime.start()` 启动扫描发现 `listActive` 非空时自动 `ensureArchiveWorker`（先 `workerAlive`；有活 worker 直接复用不重复 spawn）；`SaveSyncScreen` 行内 `· 归档重开中（阶段）`/`· 正在覆盖本地（阶段）` 并禁用按钮；`/savesync pull|push|retry|init` 拒绝；启动补推/退出自动推送/启动 helper 遇活跃 op 跳过该存档。
9. **ADOPT 细节**（§4）：备份目录 `<gameDir>/savesync-archive-backups/<saveName>-seq<localSeqBefore>-<yyyyMMdd-HHmmss>`（同名加 `-2` 等）；tmp `<gameDir>/savesync-archive-tmp/<repoKey>-<runId>`；`subStage`：`CLONING→CLONED→BACKED_UP→SWAPPED`（内部有 `BACKING_UP` 写 state 过渡）；成功 `COMPLETED`；失败回滚旧存档、`FAILED`；回滚保留 `<tmpPath>.failed` 诊断、备份不自动删；ADOPT 也校验 allowlist/无活跃 helper/journal/session.lock 可锁，**不要求旧存档 clean**（旧存档整目录备份/替换）；确认后不可取消。
10. **失败清理/Release 校验**（§3.6）：worker 只认 **published** Release 且要求至少 1 个 `<seq>-part-*.zip` **且** `<seq>-SHA256SUMS.txt` 存在；不校验每片大小/SHA 内容（workflow 负责）；workflow 失败/无 release/API 硬失败 → 删 staging + best-effort DELETE release/tag → `FAILED`（main 不动）；成功保留 release/tag、删 staging；worker 不建 release。requester 传**原始** `git config user.name`（≤64 字符、去控制字符；Release notes 原样）；tag 用清洗后的 tagUser、长度 1..99。
11. **Workflow 实际（`ARCHIVE-WORKFLOW-NOTES.md`）**：`.github/workflows/savesync-archive.yml`（**v3 最终 49,120 B / sha256 `a8e74d6d334106b79c1ff2a9057fa14687bf0dbed852d1b8603d584b9c4b09ee`**；21:08 定稿；v2 42,348 B/`e28eb4d9…` 已被取代；**模板/参照在模组仓 `scripts/archive-workflow/savesync-archive.yml`，模组仓 `.github/workflows/` 不保留该文件**；Structure-1 main 待 seeder-h 推 v3 新 main）；`permissions: { contents: write }`（仅此一项）；`timeout-minutes: 120`；`concurrency` 同 tag 串行；**v3 发布：先 API 建 tag→C → `POST /releases` 建 draft 并从响应取 id → python3 流式上传资产并校验 → `PATCH draft=false` 发布 → 核对（run success 时 release 必为 published 且资产齐全；工作流不 push 分支、不改 main）**；失败 trap 清理同名 release（含 draft）与仅指向 target 的 tag；`actions/checkout@v4` 唯一外部 action（未 pin SHA）；`part_mib` 1–1999、分片 ≤999。Structure-1 main 截至 21:10 为 `b3e7d01b8f29c00fd6ad129a16983d9afdbbdd17`（`4678a4d→1908cc8→b3e7d01`；其上 workflow 为 v2 42,348 B/`e28eb4d9…`、seq=`0\n`、树 4,233 files / 2,190,354,974 B；E/D `HEAD=b3e7d01` clean）；**v3 workflow（49,120 B/`a8e74d6d…`）待 seeder-h 推新 main（以最终 main 为准）**；测试分支 `archive-e2e`=`510c9b7e…`（仅 e2e；不用于正式）。
12. **配置/语言**（§6）：`[archive].enabled=true`、`[archive].chunkTimeoutSeconds=1800`（60–7200）→ 总键 **32**；lang zh/en 各 **105** 键（旧 98+7）；`/savesync config` 输出 archive 行；帮助新增 `/savesync archive`、`/savesync archive-reopen` 两行。
13. **测试/状态（截至 21:55（最终），以报告为准）**：core archive 单测 16/16（合并 42/42）；`ArchiveWorkerHarnessMain` **9/9 场景 / 140 checks**（`test-logs/archive/run-20261230-205731/`）；mod 单测 88/88、T16 夹具 49/49、TLS 探针 `TLS_PROBE_OK status=200`；独立验收 **22/22 PASS**（`run-archive-final-211215.log` 1m58s；Contract 5 + Reopen 13 含 F-01/F-02 + Adopt 4）+ jar 级 CLI 3/3（`run-jar-cli-211518.log`，jar=`ACD654C0…`）；**真实 GitHub**：run1 `52755356828`（v2）失败于 draft-id bug（worker 失败路径/清理正确、main 未动），v3 修复后 **run2 `52757949599` = COMPLETED**（非 main `archive-e2e`；C=`adf4db23…`、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、Release 503958906 published、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、SHA256 一致、main `384914aa…` 未变、本地 HEAD=C/seq=1/clean、trayShown=true）；**真实 ADOPT（CLI worker 路径）= PASS**（旧 `ArchiveOldLocal` → 备份 `ArchiveOldLocal-seq0-20261230-212314`（78 files、旧 marker 哈希一致）→ 换入 C/seq1、trayShown=true；`run3-cli-adopt`）；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准） 与 `test-small2` 两片 34/34；**全部 UI 实机因桌面锁屏未执行（BLOCKED by lock screen）；正式 main 归档未做；**测后清理已完成（seeder-h `Clear-ArchiveE2E.ps1`，21:35:54）**：删除 release id 503958906、tag `0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15`、临时 ref `refs/savesync-archive/test-big1`、测试分支 `archive-e2e`；AFTER `heads=[refs/heads/main@384914aa02bd0093fc212f02fdcf97568ac7d24e]`、archiveRefs=0、release/tag 清空、cleanup OK；main 未动、E/D 未动（clean）；摘要证据 `test-logs/archive-reopen/platform/cleanup-*.json`；test-h 全量 `run-full-211711.log` = 38 suites/222/222/0/0/0（8m38s）；**builder 最终 clean build 完成（21:27:10–21:35:42，8m31s，EXIT 0）：222/222、38 suites；最终 jar `ACD654C0…`（527,719 B / 21:27:18 / 167 entries / 150 classes；与 21:14:47 候选字节一致）；E2E-REPORT §16 = 108,796 B / SHA `BCADCB90…`**——不预先写通过。
