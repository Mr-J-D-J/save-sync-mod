# 归档重开（T15）：core/worker 实现说明与测试证据

> Owner：core-h。契约：`docs/ARCHIVE-REOPEN.md`（v1，外部约定不变；本文件记录实际实现、可注入接口、mock API 契约、测试证据与已知限制）。
> 代码：`src/main/java/dev/savesync/archive/**`（12 类）；测试：`src/test/java/dev/savesync/archive/**`（3 个 JUnit 单测类 + 1 个独立 harness main）。
> 最后源码时间：2026-12-30 20:58（见 §10）；**未改** `mod/client/**`、Structure-1、D/E 存档、workflow/构建文件。

## 1. 包与类一览（`dev.savesync.archive`）

| 类 | 职责 |
|---|---|
| `ArchiveException` | checked 异常；`getMessage()` 中文、已脱敏（可直接给聊天栏红字/通知）。`ArchiveTimeoutException`（软超时：保存 state 退出可续）、`ArchiveTransientException`（可重试网络/远端失败：保持 active 退出可续）均继承它。 |
| `ArchiveOp` | 不可变 op 状态（JSON map 视图）；phase/mode 常量、getters、`active()/completed()/failed()/cancelled()/terminal()`、`with(k,v)`。 |
| `ArchiveStore` | op 文件原子读写、`enqueueArchive/enqueueAdopt`、`list/listActive`、`read`、`peekNextSeq/peekTagTemplate`、`workerAlive/workerPid`、路径 helper、本地入队校验。 |
| `ArchiveRemote` | 读远端 main SHA + `savesync-archive-seq.txt`（本地 bare：`git ls-remote` + `git -C <origin> show`，不 fetch；GitHub：REST `GET /git/ref/heads/<branch>` + `GET /contents/savesync-archive-seq.txt` raw；不 fetch 全仓）；`readLocalSeq`；`parseGitHub`；`RemoteInfo{seq,mainSha,seqPresent}`。 |
| `ArchiveNaming` | 固定名字规则：`savesync-archive-seq.txt`、`savesync-archive.yml`、tag `<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>`、release 附件 `<seq>-part-NNN.zip`/`<seq>-SHA256SUMS.txt`、run-name `SaveSync Archive <tag>`、tagUser 清洗、tag 长度 ≤99。 |
| `ArchiveWorkerOptions` | CLI 解析/默认值/`--help`/父进程存活与每步超时（`stepTimeoutSeconds()`）。 |
| `ArchiveWorkerMain` | 后台 worker 入口：日志/Token/托盘初始化、`worker.lock` 短重试、串行队列循环、退出码。 |
| `ArchiveEngine` | 核心状态机：ARCHIVE（PREPARING 构造 C → UPLOADING_CHUNKS 确定性分片链 → DISPATCHED/WAITING_RELEASE → RELEASE_READY → FORCE_PUSHING/FINALIZING → COMPLETED）与 ADOPT（clone→校验→备份→换入→校验/回滚）。 |
| `ArchiveGit` | git 子进程执行器：超时/中断时**强杀整棵进程树**；token 仅经 env `GIT_CONFIG_COUNT/KEY_0/VALUE_0=http.https://github.com/.extraHeader` 注入（不入 argv/日志）；`git.net` 网络失败→`ArchiveTransientException`。 |
| `ArchiveApi` | GitHub REST 客户端（JDK HttpClient，无新依赖）：查找 run、dispatch、查 run、查 release、删 release/tag（best-effort）。 |

## 2. 公开 API（供 mod-h / 测试；仅可兼容扩展）

```java
// ArchiveException extends Exception（checked；getMessage() 中文已脱敏）
// 常量：ArchiveOp.MODE_ARCHIVE="ARCHIVE" / MODE_ADOPT="ADOPT"
// PHASE_*: QUEUED, PREPARING, UPLOADING_CHUNKS, DISPATCHED, WAITING_RELEASE, RELEASE_READY,
//          FORCE_PUSHING, FINALIZING, COMPLETED, FAILED, CANCELLED

Path ArchiveStore.stateDir(Path gameDir);                 // <gameDir>/config/savesync/archive
Path ArchiveStore.workerLockFile(Path gameDir);           // <stateDir>/worker.lock
Path ArchiveStore.workerLogFile(Path gameDir);            // <gameDir>/logs/savesync-archive.log
Path ArchiveStore.backupsDir(Path gameDir);               // <gameDir>/savesync-archive-backups
Path ArchiveStore.tmpDir(Path gameDir);                   // <gameDir>/savesync-archive-tmp
Path ArchiveStore.opFile(Path gameDir, Path repoOrSaveDir); // <stateDir>/<HelperIpc.repoKey(saveDir)>.op.json
ArchiveOp ArchiveStore.read(Path gameDir, Path repoOrSaveDir); // 缺失/损坏/非法 → null（不抛）
ArchiveOp ArchiveStore.readFile(Path opFile);
List<ArchiveOp> ArchiveStore.list(Path gameDir);          // createdAtMs 升序（同值按 runId），含终态
List<ArchiveOp> ArchiveStore.listActive(Path gameDir);    // 仅 active
void ArchiveStore.write(Path gameDir, ArchiveOp op) throws ArchiveException; // 原子写；脱敏 failureReason/message
ArchiveOp ArchiveStore.enqueueArchive(Path gameDir, Path saveDir, String saveName) throws ArchiveException;
ArchiveOp ArchiveStore.enqueueArchive(Path gameDir, Path saveDir, String saveName, String branch) throws ArchiveException;
ArchiveOp ArchiveStore.enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq,
                                    String remoteMainSha) throws ArchiveException;
ArchiveOp ArchiveStore.enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq,
                                    String remoteMainSha, String branch) throws ArchiveException;
int  ArchiveStore.peekNextSeq(Path gameDir, Path saveDir);   // max(本地 seq 文件, 旧 op reservedSeq/seq)
String ArchiveStore.peekTagTemplate(Path gameDir, Path saveDir); // 如 0-<C_sha>-SaveSync-2026-12-30-20.55
boolean ArchiveStore.workerAlive(Path gameDir);           // tryLock 探测；不抛
long ArchiveStore.workerPid(Path gameDir);                // lock 第 1 行 pid；缺失/非法 → -1
void ArchiveStore.checkNoActiveHelperOrJournal(Path gameDir, Path saveDir) throws ArchiveException;

// ArchiveOp getters（契约必需 + worker 诊断）
repoPath(), saveName(), mode(), phase(), seq(), tagName(), targetSha(), runId(), backupPath(), failureReason(),
createdAtMs(), updatedAtMs(), active(), completed(), failed(), cancelled(), terminal()
额外：reservedSeq(), branch(), stagingRef(), subStage(), tmpPath(), remoteSeq(), remoteMainSha(), partMib(),
chunkBytes(), plannedChunks(), chunksPushed(), chunkShas(), stagingFinalPushed(), dispatchSent(),
dispatchAttempts(), lastDispatchAtMs(), githubRunId(), releaseId(), releaseUrl(), localSeqBefore(),
message(), tagUser(), requesterRaw(), originUrl(), owner(), repo(), runUrl(), toMap()

// ArchiveRemote
ArchiveRemote.RemoteInfo { public final int seq; public final String mainSha; public final boolean seqPresent; }
RemoteInfo ArchiveRemote.read(Path repo, String branch, String tokenFile) throws ArchiveException;
RemoteInfo ArchiveRemote.read(Path repo, String branch, String tokenFile, String apiBase) throws ArchiveException;
int ArchiveRemote.readLocalSeq(Path repo);               // 缺失/非法/负 → 0；不抛
String[] ArchiveRemote.parseGitHub(String url);          // [owner,repo] 或 null
```

- **`tokenFile` 是 `String`**（可 null；不要传 Path；有 `apiBase` 重载）。env `SAVESYNC_GITHUB_TOKEN` 优先于文件；文件容忍 BOM/`#` 注释/空行；token 仅用于 `Authorization: Bearer` 与 git env。
- `enqueue*`：本地校验并抛 `ArchiveException`——`saveDir` 存在且含 `.git`、无 active op、无活跃 helper（state 非终态且 pid 活）、无未完成 push journal；**不联网**。ARCHIVE 的 seq 预留=`max(本地 seq 文件, 旧 op reservedSeq/seq)`；ADOPT 的 seq=远端 seq，校验 `remoteSeq>=0`、`remoteMainSha` 40 位小写 hex；`branch` 不传时检测存档当前分支（失败回退 `main`）。
- `read` 缺失/损坏/非法 phase/mode → null；`list` 忽略损坏文件。

## 3. Worker CLI（`dev.savesync.archive.ArchiveWorkerMain`）

正式启动（模组 `ArchiveLauncher`）：

```
java <light jvm: -Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC
     -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8> -cp <jar> dev.savesync.archive.ArchiveWorkerMain
  --game-dir <abs> --parent-pid <pid> --timeout-seconds <N>
  --token-file <abs> --token-env <NAME> --tray true --workflow savesync-archive.yml
  --branch <targetBranch> --dispatch-ref main
  --allowed-remote <managedRemote> [--allowed-remote ...]
  [--push-blocked-remote <url> ...] [--allow-public-remote-sync true|false]
```

- **必须**传 `--allowed-remote`（配置的 `managedRemotes` 全量；不传=仅默认 Structure-1 allowlist；本地 bare 夹具必须把 bare 路径作为 `--allowed-remote` 传入）；`--branch`=`[remotes].branch`（可 `archive-e2e`；不传则用 op.branch/当前分支）；`--dispatch-ref` 默认 `main`（workflow_dispatch 的 ref 恒为默认分支）；`--owner/--repo` 可选（默认从 origin URL 解析；本地 bare 测试必须传）；`--token-file` 文件可不存在（无 token → 仅公开仓/本地 bare）。
- 测试/诊断：`--api-base <url>`（默认 `https://api.github.com`）、`--owner`、`--repo`、`--part-mib`（默认 1800）、`--chunk-bytes`（默认 268435456=256 MiB）、`--poll-ms`（默认 1000）、`--poll-seconds`、`--tray false`、`--no-parent-wait`、`--log-file`（默认 `<gameDir>/logs/savesync-archive.log`）、`--dwell-seconds`（默认 0）、`--help`。
- **父进程/超时**：`--parent-pid` 存活且未 `--no-parent-wait` → 每步超时 86400s（视为无限）；父进程退出/`--no-parent-wait` → 每步/每片/每轮询超时=`--timeout-seconds`（默认 1800；1..86400）。超时 → 保存 state（**保持 active 原 phase、不写 FAILED/failureReason**）→ worker exit 0；下次 worker 按 state 续跑。
- **锁**：`<stateDir>/worker.lock`（纯文本两行：`pid\nstartedAtMs\n`）；worker `FileChannel.tryLock()`，抢不到时 30×200ms 短重试后 exit 0（由持有者处理队列）；`ArchiveStore.workerAlive(gameDir)` 供 mod 去重；`workerPid` 读 pid。
- **队列**：反复 `listActive`（createdAtMs 升序）→ 处理第一个 → 终态后继续；软失败/超时立即退出；无待办退出。exit code：`0`=队列已处理/无待办/软超时（state 可续）；`2`=参数错误（stderr 打 usage）；`1`=未预期异常/启动失败。**state 是唯一真相**。
- 日志：`HelperLog` 格式（`[UTC] [LEVEL] [STAGE=...] msg`）；stage：`BOOT/TOKEN/LOCK/QUEUE/ARCHIVE_PREPARE/PRECHECK/UPLOAD_PLAN/UPLOAD_CHUNK/UPLOAD_FINAL/DISPATCH/WAIT_RELEASE/RELEASE_READY/FORCE_PUSH/FINALIZE/COMPLETED/FAILED/TIMEOUT/RETRY/ADOPT/ADOPT_CLONE/ADOPT_BACKUP/ADOPT_SWAP/ADOPT_ROLLBACK/CLEANUP/DONE`。通知走 `helper.TrayNotifier`（`--tray false` 回退日志）。

## 4. op JSON（`<gameDir>/config/savesync/archive/<repoKey>.op.json`）

- 键（全部字符串/数字/布尔/数组；**无 token/凭据**）：`version, repoKey, repoPath, saveName, mode, phase, seq, reservedSeq, branch, runId, localSeqBefore, partMib, chunkBytes, workflow, createdAtMs, updatedAtMs, message`；ARCHIVE worker 追加：`targetSha(C), treeSha, tagName, tagUser, requesterRaw, stagingRef, originUrl, localHeadBefore, remoteMainBefore, plannedChunks, chunkShas[], chunksPushed, stagingFinalPushed, dispatchSent, dispatchAttempts, lastDispatchAtMs, owner, repo, githubRunId, runUrl, releaseId, releaseUrl, remoteMainAfter, localHeadAfter, seqAfter, failureReason`；ADOPT 追加：`remoteSeq, remoteMainSha, targetSha, originUrl, tmpPath, backupPath, subStage, localHeadAfter, seqAfter`。
- `write()` 对 `failureReason`/`message` 做 `Log.sanitize + 截断 500`；原子写（临时文件 + move）。
- **outcome 无单独字段**：成功=`COMPLETED`；明确失败=`FAILED`+`failureReason`；超时/被杀/可重试网络失败=保持 active（原 phase）+ 保存进度（`chunksPushed` 等），不写失败结论。终态 op 保留。

## 5. 阶段与恢复语义

### 5.1 ARCHIVE

| phase | 动作（要点） | 失败/恢复 |
|---|---|---|
| `QUEUED` | worker 取 op → 记 `PREPARING` | — |
| `PREPARING` | 预检（见 §5.3）→ `git fetch --no-tags origin refs/heads/<branch>:refs/remotes/origin/<branch>` → 校验 remote main 是本地 HEAD 祖先、worktree clean、HEAD 含 workflow → 读 seq=max(rootSeq, op.seq/reservedSeq) → **plumbing 构造 C**（临时 index `read-tree HEAD` + `hash-object -w` seq=(seq+1)+"\n" + `update-index` + `write-tree` + `commit-tree` 无 `-p`；author/committer=`tagUser`/`git user.email`/date=op.createdAtMs；message `SaveSync Archive seq=<seq>\n\nrun=<runId>\n`；不 checkout）→ tag=`<seq>-<C>-<tagUser>-<yyyy-MM-dd-HH.mm>`（本地时区、op.createdAtMs）→ state：`UPLOADING_CHUNKS` + targetSha/treeSha/tagName/stagingRef 等 | 预检/构 C 硬失败 → `FAILED`（无远端副作用）；fetch 网络失败/超时 → soft 保持 `PREPARING` 可续 |
| `UPLOADING_CHUNKS` | 规划分片（`ls-tree -r -l -z C` 叶子按未压缩字节 ≤`chunkBytes`；单叶子超大单独一片）；每片 commit（确定性：树=前 i 片累计叶子（`read-tree C` + `update-index --force-remove -z` 删后续片路径 + `write-tree`）；首片 root；`-p prev`；固定 author/date/message）→ `chunkShas[]` 写 state；逐片 `git push --force origin <chunk>:<stagingRef>`，每成功一片写 `chunksPushed=i+1`；最后 `git push --force origin <C>:<stagingRef>` → `DISPATCHED` | 每片/最终 push 失败/超时 → soft 保持 `UPLOADING_CHUNKS`；重跑先 `ls-remote stagingRef`：==C → 跳全部；==chunkShas[k] → 从 k+1 续；未知 → 从 0 force 重推（**仅临时 ref 用 force**）；确定性 SHA 保证重算一致 |
| `DISPATCHED` / `WAITING_RELEASE` | 解析 owner/repo → 查已有 run（按 run-name=`SaveSync Archive <tag>`）→ 无则写 `DISPATCHED/dispatchSent/attempts` 后 `POST dispatches`（`ref=--dispatch-ref`，inputs：`target_sha,source_ref,archive_seq,tag_name,requester(原始 user.name≤64),part_mib,run_id`）→ 轮询查 run（写入 `githubRunId/runUrl`→`WAITING_RELEASE`）；`status=completed` 后：失败→清理→`FAILED`；成功→查 `GET /releases/tags/<tag>` 并校验附件（≥1 个 `<seq>-part-*.zip` **且** `<seq>-SHA256SUMS.txt`）→ `RELEASE_READY`（写 releaseId/url） | 网络/5xx/超时 → soft 保持原 phase；401/403/404/422 硬失败 → 清理 staging+半成品 release/tag → `FAILED`；run 失败→清理→`FAILED`；run 成功但 release 未就绪：再轮询最多 3 次（×pollMs），仍缺→清理→`FAILED` |
| `RELEASE_READY` / `FORCE_PUSHING` | 写 `FORCE_PUSHING` → `ls-remote origin refs/heads/<branch>`：若 ==C 跳过 push；否则 `git push --force origin <C>:refs/heads/<branch>` + 再 ls-remote 复核==C（否则 soft）→ 写 `FINALIZING` → `git reset --hard C` → 删 staging ref（best-effort）→ 校验 HEAD==C、seq 文件==seq+1、clean → `COMPLETED` + 通知成功 | push/复核失败/超时 → soft 保持 `FORCE_PUSHING`（重试先 ls-remote，已=C 则跳过 push）；reset 后校验失败 → `FAILED`（message 说明远端已为 C、需人工检查本地）；成功后 **旧历史不在 main**、无 backup 分支 |
| 终态 `COMPLETED` | 本地 main=C、工作区=C、seq 文件=seq+1；C 无父；release/tag 保留（恢复用） | — |

> 排他：`--resume`/jobs 不适用；同一存档 enqueue 拒绝 active op；worker 串行。取消只允许预确认前（`CANCELLED` 仅作终态保留；确认后不可取消，worker 无 cancel 控制）。

### 5.2 ADOPT

`QUEUED` → `PREPARING`（子阶段 `subStage` 持久化可续）：

1. `CLONING`：`git clone --depth 1 --single-branch --branch <branch> -- <originUrl> <tmpPath>`；`tmpPath=<gameDir>/savesync-archive-tmp/<repoKey>-<runId>`（先删同名残留）。校验：HEAD==`remoteMainSha`、`readLocalSeq(tmp)==remoteSeq`、`git rev-list --count HEAD == 1`、`ls-tree HEAD` 非空、worktree clean。失败→清理 tmp→`FAILED`（旧存档未动）。通过→`CLONED`。
2. `CLONED`/`BACKING_UP`：计算 `backupPath=<gameDir>/savesync-archive-backups/<saveName>-seq<localSeqBefore>-<yyyyMMdd-HHmmss>`（用 op.createdAtMs；同名自动加 `-2`…）；写 state；若旧 `saveDir` 存在：`Files.move(saveDir, backupPath)`（同盘原子 move，回退普通 move）→ `BACKED_UP`。
3. `BACKED_UP`：若 tmp 存在且 saveDir 不存在 → `Files.move(tmp, saveDir)` → `SWAPPED`；若 saveDir 已是远端 C（上次换入后崩溃）→ 继续校验；tmp 缺失且 saveDir 不是远端 C → 抛“临时克隆目录丢失…”→ 回滚旧存档→`FAILED`。
4. `SWAPPED`/校验：HEAD==remoteMainSha、seq==remoteSeq、`rev-list --count==1`、clean → 清理 tmp → `COMPLETED`；通知“归档已采纳”；**旧备份保留**（不删）。
5. 失败回滚：任一步抛错且 `backupPath` 存在 → `rollbackAdopt`：清理 tmp、把当前 saveDir（若存在，可能是不校验通过的新内容）移到 `<tmpPath>.failed` 或删除、`backupPath → saveDir`；`FAILED` 且 message 附“已回滚旧存档（备份移回原路径）”/“回滚失败（旧存档备份仍在…）”。异常/超时/被杀→soft 保存 subStage 可续。
6. 成功结果：saveDir HEAD=远端 C、seq=remoteSeq、单 root、worktree clean；原旧内容在 backupPath（旧 HEAD/文件/旧 `.git` 完整）；tmp 已清理；远端 main 不变。

### 5.3 预检（worker PREPARING 复核；硬失败→FAILED，无远端副作用）

- 受管：`RemotePolicy(allowedRemotes|默认Structure-1, pushBlocked, allowPublicRemoteSync).classify(fetchUrl,pushUrl)==MANAGED`（ARCHIVE 与 ADOPT 都校验）。
- 无活跃 helper：`HelperIpc.readState(helpersDir(gameDir), repoKey)` 非终态且 `helperPid` 存活 → 失败。
- 无未完成 push journal：`PushJournal.readForRepo(repo)` 且 `PushJournal.isUnfinished(plan)` → 失败。
- 目标不被占用：`session.lock` 可独占（`FileChannel.tryLock`；无锁文件视为可）；被锁/当前世界→失败。
- ARCHIVE：worktree **必须 clean**（`git status --porcelain=v1 --untracked-files=all` 空；不自动 stash/commit/允许元数据差异）；`HEAD:.github/workflows/<workflow>` 存在（`git cat-file -e`）；`origin` 存在；远端分支存在；`remote main` 是本地 HEAD 祖先（`merge-base --is-ancestor`；本地落后/分叉→失败“本地落后/分叉…”；local==remote 或 ahead 允许）。
- ADOPT：不要求旧存档 clean（整目录替换+备份）；不 fetch；要求 origin/受管、无活跃 helper/journal、session.lock 可锁。

## 6. GitHub API / mock 契约（真实结构；测试 mock 按此）

Worker 调用（`--api-base` 前缀；`Authorization: Bearer <token>` 若 token 存在；`Accept: application/vnd.github+json`、`User-Agent: SaveSync-Archive`）：

1. **查 run**：`GET /repos/{owner}/{repo}/actions/workflows/{workflow}/runs?per_page=50`（非 200 回退 `GET /repos/{owner}/{repo}/actions/runs?event=workflow_dispatch&per_page=50`）→ `{"workflow_runs":[{id,status,conclusion,display_title,name,html_url,head_branch}]}`；按 `display_title=="SaveSync Archive <tag>"`（或 `name`；或前缀 `SaveSync Archive ` + 以 tag 结尾）匹配，取 id 最大。
2. **dispatch**：`POST /repos/{owner}/{repo}/actions/workflows/{workflow}/dispatches`，body `{"ref":"<dispatch-ref>","inputs":{"target_sha":"<C>","source_ref":"refs/savesync-archive/<runId>","archive_seq":"<seq>","tag_name":"<tag>","requester":"<raw user.name ≤64>","part_mib":"<N>","run_id":"<runId>"}}` → 2xx（真实 204）。
3. **轮询 run**：`GET /repos/{owner}/{repo}/actions/runs/{id}` → `{id,status,conclusion,display_title,name,html_url,head_branch}`；`status` queued/in_progress/…→继续；`completed`：`conclusion=success`→查 release；否则 FAILED+清理；404→继续等。
4. **release**：`GET /repos/{owner}/{repo}/releases/tags/{tag}` → 200 `{id,tag_name,html_url,assets:[{name,size,browser_download_url}]}`（**仅 published**；draft 对 worker 不可见）；404→未就绪（run 成功后最多再等 3×pollMs，仍缺→FAILED）。校验：至少一个 `name` 匹配 `<seq>-part-*.zip` **且** `name == "<seq>-SHA256SUMS.txt"`。
5. **失败清理**（best-effort，不因清理失败改变结论）：`DELETE /repos/{owner}/{repo}/releases/{id}`、`DELETE /repos/{owner}/{repo}/git/refs/tags/{tag}`；staging ref 用 `git push origin --delete refs/savesync-archive/<runId>`（或 `:<ref>`）。
6. **错误分类**：`401/403`（认证/权限）、`404`（dispatch workflow 不存在）、`422`（参数/权限）→硬失败（清理后 FAILED）；其他非 2xx/5xx/连接异常/超时→`ArchiveTransientException`（soft 保持 active 退出）；`404` run/release = 未就绪（等待）；GitHub 网络/超时按 `--timeout-seconds` 步骤/轮询预算。
7. **worker 不创建 release/tag**：run 的 workflow 负责创建 draft→上传附件→校验→publish；worker 只查询校验/失败删除。tag=`release tag_name`。
8. `ArchiveRemote.read`（预检，独立于 worker 的 API）：GitHub：`GET /repos/{owner}/{repo}/git/ref/heads/{branch}`（→`object.sha`）+ `GET /repos/{owner}/{repo}/contents/savesync-archive-seq.txt?ref={branch}`（`Accept: application/vnd.github.raw+json`；404→seq=0,seqPresent=false）；本地 origin：`git ls-remote <origin> refs/heads/<branch>` + `git -C <origin> show <sha>:file`。

## 7. 输出/通知/清理

- 成功：`COMPLETED`；通知 `SaveSync 归档重开完成` / `SaveSync 归档已采纳`；日志 `[STAGE=COMPLETED]`。
- 失败：`FAILED`+`failureReason`（中文）；通知 `SaveSync 归档重开失败` + `saveName：原因`；日志 `[STAGE=FAILED]`。
- 清理：ARCHIVE 失败（workflow 失败/无 release/API 硬失败/其他硬失败）→ staging ref 删除 + 半成品 release/tag best-effort 删除；成功→仅删 staging ref（release/tag 保留）；ADOPT 失败→tmp 清理/回滚，备份保留（回滚成功则备份移回原路径）；成功→tmp 清理、备份保留。
- 日志/state/op 永不含 token（`ArchiveEngine`/`ArchiveApi`/`ArchiveGit` 不写 token；`Log.registerSecret` 脱敏；harness 断言 canary 不在 log/op）。

## 8. 测试与证据

### 8.1 独立可运行（不依赖真实 GitHub、不触 Structure-1/D/E）

- **JUnit 单测**（`src/test/java/dev/savesync/archive/`）：
  - `ArchiveNamingTest`（3）：tagUser 清洗/截断、tag 格式/长度<100（含超长 user/9 位 seq 极端）、附件名/run-name/tag 提取、时间格式。
  - `ArchiveStoreTest`（7）：phase active/terminal/with 不可变；enqueueArchive QUEUED/文件落盘/active 拒绝/终态后新 runId；seq 预留（root 文件、旧 reserved/seq、失败空号不倒退、root 更新取 max）；缺目录/非 git 拒绝；enqueueAdopt 校验/存储/active 拒绝；缺失/损坏/非法 op read=null/list 忽略；list 排序+含终态；workerLock（workerAlive/pid）；写时脱敏（Bearer/token 不入 op）。
  - `ArchiveRemoteTest`（6，共 16 tests）：readLocalSeq；parseGitHub 各形态；本地 bare（read=ls-remote+show，无 fetch；seq 4→8→缺失 0 false→非法 0 true；分支不存在/无 origin 抛中文）；GitHub mock（ref+raw seq、token 仅 Authorization 头/BOM/注释、404 seq→false、401→ArchiveException、分支 404）。
  - 结果：`E:\save-sync-mod-test\core-h\logs\archive-unit-04.log` → **16/16 PASS**；与既有 helper/core 单测合并 `all-unit-archive.log` → **42/42 PASS**。
- **Worker harness**（`src/test/java/dev/savesync/archive/ArchiveWorkerHarnessMain.java`；**main，不进默认 gradle test**；JDK HttpServer mock API on 127.0.0.1 随机端口 + 本地 bare + 真实 worker 子进程；测试根 `E:\save-sync-mod-test\core-h\archive-work\run-*`；证据 `test-logs/archive/run-<stamp>/`）：
  - 运行：`java -Dfile.encoding=UTF-8 -Dsavesync.archive.main.classes=<main classes> -cp "<archivetest>;<main>" dev.savesync.archive.ArchiveWorkerHarnessMain <evidenceDir>`。
  - **最新结果：`test-logs/archive/run-20261230-205731/` → 9/9 场景 PASS，140 checks**（`E:\save-sync-mod-test\core-h\logs\archive-harness-04.log`）。场景：
    1. `archive_happy_multichunk`（44 checks）：chunkBytes=500 → ≥2 片；C root 无父、tree 含 workflow+seq=1、无 `.git`、保留受管文件；tag=`0-<C>-SaveSync-<yyyy-MM-dd-HH.mm>` <100；push 链 staging=chunkShas+C（每片一次、顺序）、main 仅 1 次 old=base→new=C；chunk 提交 parent 链；旧 base 非 C 祖先；本地 HEAD=C、seq=1、clean；staging ref 删除；dispatch 恰 1 次、ref=main、inputs 全部正确（target_sha/source_ref/archive_seq=0/tag_name/requester=SaveSync/part_mib=1/run_id）；mock 收到 `Authorization: Bearer <canary>`；canary 不在 worker log/op.json；日志含 RELEASE_READY/COMPLETED。
    2. `archive_timeout_resume_idempotent`（23）：pre-receive 第 2 次 staging push sleep 30 + `--timeout-seconds 2 --no-parent-wait` → 超时强杀进程树（`slow.finished` 不出现）、worker exit 0、op 仍 active/`UPLOADING_CHUNKS`/`chunksPushed=1`/无 failureReason、main 仍 base、staging 停在第 1 片、未 dispatch；移除慢 hook 重跑 → 沿用 runId/C、chunk0 不重推（push-log 恰一次）、其余片各一次、最终 main=C、staging 删、dispatch 恰 1 次。
    3. `workflow_failure_cleanup_main_unchanged`（10）：mock run completed/failure 且已建半成品 release → op FAILED、failureReason 含 workflow；main 仍 base、staging 全删、release 被 DELETE、tag 被 DELETE、本地 HEAD=base/clean、token 不泄漏。
    4. `workflow_success_without_release_fails`（6）：mock run success 但无 release → FAILED、failureReason 含 release；main 不变、staging 删、本地 HEAD=base。
    5. `adopt_happy_backup_swap_verify`（18）：旧存档（旧历史/seq0/old.txt）→ clone 远端 root C（seq=2、new-world.txt）→ 备份 `<gameDir>/savesync-archive-backups/World-seq0-<time>`（HEAD=旧 HEAD、含 old.txt）→ saveDir HEAD=C、seq=2、单 root、clean、old.txt 不在/new-world.txt 在、tmp 清理、远端不变、无 dispatch。
    6. `adopt_mismatch_keeps_old_save`（10）：传错 remoteMainSha → FAILED“克隆校验失败”、旧 HEAD/old.txt 原样、未换入 new-world、无备份目录、tmp 清理、远端不变。
    7. `adopt_interrupted_backed_up_rolls_back`（8）：模拟 `BACKED_UP` 且 tmp 丢失 → 旧存档从 backup 移回原路径、FAILED（failureReason 含“临时克隆”、message 含“回滚”）、backup 不再存在、old.txt 恢复。
    8. `queue_two_ops_serial`（9）：同 gameDir 两存档 A/B（createdAt A<B）→ 一个 worker 串行处理两者、均 COMPLETED、dispatch 顺序 A→B、各自 main=C_A/C_B。
    9. `archive_non_main_branch_dispatch_ref_main`（12）：目标分支 `archive-e2e`：dispatch ref=main、force push `refs/heads/archive-e2e`=C、`refs/heads/main` 仍=base、本地 HEAD=C/seq=1、archive-e2e 单 root。
  - 证据目录含每场景 worker stdout、`savesync-archive.log`、op.json、push-log.txt（`run-20261230-205731/`）；更早 `run-20261230-205418` 为同一 9/9（增强前）。
- **未在 harness 覆盖/由独立验收覆盖**：真实 GitHub Actions/Release（workflow-h/e2e-h）；`--api-base` 真实 HTTPS；错误 token 401（JUnit `ArchiveRemoteTest` 覆盖 read 的 401；worker dispatch 401 清理路径未单测）；ADOPT 在 `CLONED`（未备份）后中断续跑（逻辑同 BACKED_UP；BACKED_UP 回滚已测）；worker 被 `kill -9` 硬杀（timeout 强杀 git 进程树已测；硬杀后由 `ls-remote stagingRef` 幂等恢复设计保证）。

## 9. 与 mod-h / e2e-h / workflow-h 的接口约定（已同步）

- mod-h：`ArchiveLauncher` spawn argv 见 §3（**必须带 `--allowed-remote` 全量、`--branch`、`--dispatch-ref main`**）；`ensureWorker` 先 `ArchiveStore.workerAlive(gameDir)`；状态/文案以 op phase + `active()` 为准；`peekNextSeq/peekTagTemplate` 用于确认窗预览；enqueue 抛 `ArchiveException` 中文直显。
- e2e-h：配置 `[remotes].branch="archive-e2e"` → `--branch archive-e2e --dispatch-ref main`；目标分支 HEAD 须含 `.github/workflows/savesync-archive.yml`；worktree clean；`--allowed-remote` 传 Structure-1 HTTPS；token 放文件（`--token-file`）。成功 expect：op `COMPLETED`、`targetSha`=C=`archive-e2e`=`HEAD`、tag `<seq>-<C>-SaveSync-<yyyy-MM-dd-HH.mm>`、release assets `<seq>-part-001.zip`+`<seq>-SHA256SUMS.txt`、main 分支不变（若目标是 archive-e2e 且 main 为默认分支）；staging ref 删除。
- workflow-h（已核 `scripts/archive-workflow/savesync-archive.yml`）：name/run-name、inputs、tag 长度 1..99、source_ref/run_id/archive_seq 正则、资产名、draft→publish、失败清理均与 worker 对齐；`requester` 传**原始** `git user.name`（≤64、无控制字符；tag 用清洗后 tagUser）；worker 轮询 `display_title=="SaveSync Archive <tag>"`。
- test-h：mock API 端点/字段/错误码/清理见 §6；worker CLI 见 §3；fixture 需 `--allowed-remote <barePath> --owner test --repo save --api-base http://127.0.0.1:<port> --tray false --no-parent-wait --poll-ms 30 --chunk-bytes <小> --part-mib 1`；`enqueueArchive(gameDir, saveDir, saveName, branch)`。

## 10. 已知限制 / 未做

- **真实 GitHub Actions/Release/大文件（>2GiB）**：worker 逻辑由 mock 验证；真实 run 的 timing/附件大小/限流/并发由 workflow-h/e2e-h；未做真实 dispatch（按要求不触 Structure-1/main）。
- **超时只按“每步/每片/每轮询”计**（父死时）——长时间运行的 `git clone` 大仓或 GitHub run 排队/运行超过 `--timeout-seconds` 会 soft 退出（保持 active），需再次启动/由模组重试；worker 不自动续跑（无内置重试循环；由 mod `ensureWorker`/用户再次触发/下一个 worker 启动继续）。**没有**“游戏启动自动扫描 op 起 worker”的 core 逻辑（mod 负责）。
- **release 附件校验**：要求至少一个 `<seq>-part-*.zip` + `<seq>-SHA256SUMS.txt`；不校验每个分片大小/校验和内容（workflow 负责；SHA256SUMS 由 workflow 验）。
- **GitHub API 分页**：只取前 50 条 workflow runs（按 run-name 唯一 tag 匹配；同 tag 多次失败/重跑仍能命中最新 id）。
- **dispatch 重试窗口**：POST 网络失败后 `dispatchAttempts≥1` 且 30s 内不再 POST（等/查 run）；30s 后（attempts<3）重 POST；极端“POST 成功但 run 30s 后才出现”可能产生重复 run（run-name 同 tag；worker 复用最新；workflow 有同 tag concurrency / 拒绝覆盖 release 保护）。真实 GitHub 通常秒级出现。
- **ADOPT 换入原子性**：目录 rename（同盘）为主；跨盘回退 copy 未实现（tmp/backup 与 saveDir 都在 gameDir 下，应同盘）。回滚保留 `<tmpPath>.failed`（诊断用）；若回滚也失败，备份保留在 backupPath 并在 message 说明。
- **Linux**：worker 纯 Java + git 子进程（无 Windows 专有 API；文件锁/rename 语义 POSIX 兼容）；harness/ADOPT 未在 Linux CI 默认跑（harness 是 main；单测 Linux 可移植——`ArchiveRemoteTest` 用本地 git 与 127.0.0.1 mock；无 Windows 路径断言）；真实 Windows E2E 为主。
- 未改 `mod/client/**`、`scripts/archive-workflow/**`、`.github/**`、Structure-1/D/E。
