package dev.savesync.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 结束阶段的分批提交与推送器（CONTRACT §3.4 autoPush / §5、prompt §4.7）。
 *
 * <p>流程（{@link #autoPush()}）：</p>
 * <ol>
 *   <li>先补推遗留提交：{@code rev-list --reverse origin/<branch>..HEAD}（若 origin 分支尚不存在，
 *       使用 {@code rev-list --reverse HEAD}），逐个 {@code push origin <sha>:refs/heads/<branch>}；</li>
 *   <li>{@code ensureManagedExcludes()}：写 {@code .gitignore} + {@code .git/info/exclude} 受管块，
 *       {@code git rm --cached} 取消跟踪已跟踪的排除路径（保留工作区文件）；</li>
 *   <li>{@code syncLargeFiles()}：分片/还原/清理（voxy 等被排除的大文件绝不参与）；</li>
 *   <li>比较工作区 tree 与 {@code HEAD^{tree}}：相等 → 无变化成功；否则
 *       {@code ensureIdentity} → {@code status -z} → 贪心分批 → 每批
 *       {@code add -A --pathspec-from-file=- --pathspec-file-nul} → {@code diff --cached --quiet}
 *       → {@code commit} → {@code push origin HEAD:refs/heads/<branch>}；</li>
 *   <li>任何 push 失败立即停止后续批次：已创建本地 commit 保留，剩余未提交变化留在工作区，
 *       返回 {@code success=false}、{@code pendingRemaining>0} 与分类后的 errorCode；绝不 force push、
 *       绝不 reset/丢弃本地提交。</li>
 * </ol>
 *
 * <p>本类直接抛出的 {@link GitError} 会在 {@link #autoPush()} 内转为 {@link PushResult}；
 * {@link #pushPendingCommits()} 失败时抛出 {@link SyncException}（错误码已分类）。</p>
 */
public final class PushBatcher {
    /** 配置。 */
    private final SyncConfig config;
    /** Git 客户端。 */
    private final GitClient git;
    /** 分片器（只用于取 manifest 路径与 drainWarnings）。 */
    private final LargeFileChunker chunker;
    /** 受管排除管理器。 */
    private final ManagedExcludes excludes;
    /** 同步分支。 */
    private final String branch;

    /**
     * 构造分批推送器。
     *
     * @param config   同步配置
     * @param git      Git 客户端
     * @param chunker  大文件分片器
     * @param excludes 受管排除管理器
     */
    public PushBatcher(SyncConfig config, GitClient git, LargeFileChunker chunker, ManagedExcludes excludes) {
        this.config = config;
        this.git = git;
        this.chunker = chunker;
        this.excludes = excludes;
        this.branch = config.branch;
    }

    /**
     * 执行一次非交互 git push（带 {@code --progress}），逐行写脱敏日志。
     *
     * @param refspec 推送到 origin 的 refspec（分支名或 {@code sha:refs/heads/branch}）
     * @return 本次 push 耗时（秒）
     * @throws GitError push 失败时（原始错误；由调用方分类）
     */
    public double pushWithLog(String refspec) {
        long started = System.nanoTime();
        GitResult push = git.runNetwork(List.of("push", "--progress", "origin", refspec), config.pushTimeoutSeconds);
        double elapsed = (System.nanoTime() - started) / 1_000_000_000.0;
        String combined = push.stdout + "\n" + push.stderr;
        for (String line : combined.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                Log.log("PUSH", trimmed);
            }
        }
        Log.log("PUSH_DONE", String.format("origin %s elapsed=%.2fs", refspec, elapsed));
        return elapsed;
    }

    /**
     * 只补推遗留提交（不 fetch、不 commit）。
     *
     * <p>若 {@code origin/<branch>} 尚不存在（例如 init 首批 push 失败后重试），
     * {@code rev-list --reverse HEAD} 返回全部本地提交并从旧到新逐提交
     * {@code <sha>:refs/heads/<branch>} 推送（第一个创建远端分支）。</p>
     *
     * @return 本次成功补推的提交数
     * @throws SyncException 失败时（错误码已分类；消息脱敏）
     */
    public int pushPendingCommits() {
        if (!git.hasHead()) {
            throw new SyncException(SyncErrorCode.UNBORN_HEAD, "仓库尚无任何提交（UNBORN），无可补推提交");
        }
        List<String> pending = git.listPendingCommits(branch);
        int pushed = 0;
        for (int i = 0; i < pending.size(); i++) {
            String commit = pending.get(i);
            Log.log("PUSH_BATCH", "resume pending commit " + (i + 1) + "/" + pending.size()
                    + " " + shortSha(commit));
            try {
                pushWithLog(commit + ":refs/heads/" + branch);
            } catch (GitError ex) {
                SyncErrorCode code = GitClient.classifyPushError(ex);
                throw new SyncException(code, "补推遗留提交失败（已成功 " + pushed + "/" + pending.size()
                        + "，本地提交保留）: " + ex.getMessage(), ex);
            }
            git.updateRemoteTracking(branch, commit);
            pushed++;
        }
        if (pushed > 0) {
            Log.log("PUSH_PENDING", "resumed " + pushed + " pending commit(s) to origin/" + branch);
        }
        return pushed;
    }

    /**
     * 贪心装箱：把待提交变化按路径顺序分组为若干批次。
     *
     * <p>每批累计字节 &lt;= maxBytes 且文件数 &lt;= maxFiles；单文件超过 maxBytes 时独占一批并警告
     * （大文件此前应已被分片到 &lt;= 20 MiB）。</p>
     *
     * @param changes  待提交变化列表（按 path 排序）
     * @param maxBytes 每批最多字节数
     * @param maxFiles 每批最多文件数
     * @return 批次列表（每个批次是 Change 列表）
     */
    public List<List<Change>> planBatches(List<Change> changes, long maxBytes, int maxFiles) {
        return planBatches(changes, maxBytes, maxFiles, null);
    }

    /**
     * 贪心装箱（可收集警告）。
     *
     * @param changes  待提交变化列表
     * @param maxBytes 每批最多字节数
     * @param maxFiles 每批最多文件数
     * @param warnings 警告收集列表，可为 null
     * @return 批次列表
     */
    public List<List<Change>> planBatches(List<Change> changes, long maxBytes, int maxFiles, List<String> warnings) {
        List<List<Change>> batches = new ArrayList<>();
        if (changes == null || changes.isEmpty()) {
            return batches;
        }
        List<Change> current = new ArrayList<>();
        long currentBytes = 0L;
        for (Change change : changes) {
            if (!current.isEmpty() && (currentBytes + change.bytes > maxBytes || current.size() >= maxFiles)) {
                batches.add(current);
                current = new ArrayList<>();
                currentBytes = 0L;
            }
            if (current.isEmpty() && change.bytes > maxBytes) {
                String msg = "单文件 " + change.path + " 大小 " + change.bytes
                        + " 字节超过批次阈值 " + maxBytes + "，将独占一批（可能仍触发远端 push 限制）";
                Log.log("WARN", msg);
                if (warnings != null) {
                    warnings.add(msg);
                }
            }
            current.add(change);
            currentBytes += change.bytes;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    /**
     * 结束阶段自动收尾（{@link SyncService#autoPush()} 的业务实现）：补推 → 排除/分片 → 分批提交推送。
     *
     * <p>不 fetch；不 force push；绝不 reset/丢弃本地提交。</p>
     *
     * @return 结果（预期失败以 {@code success=false} 表达）
     */
    public PushResult autoPush() {
        return runPush(true);
    }

    /**
     * init（UNBORN）专用：不做遗留补推，直接做排除/分片/分批提交并推送首批（第一个 push 创建远端分支）。
     *
     * @return 结果（预期失败以 {@code success=false} 表达；本地 commit 保留）
     */
    public PushResult initialCommitAndPush() {
        return runPush(false);
    }

    /**
     * 提交并推送的内部实现。
     *
     * @param resumePending true=autoPush（先补推 origin..HEAD）；false=init 首批（UNBORN 也允许）
     * @return 结果
     */
    private PushResult runPush(boolean resumePending) {
        long startedNanos = System.nanoTime();
        List<String> warnings = new ArrayList<>(config.configWarnings);
        int pendingPushed = 0;
        int commitsCreated = 0;
        int batchesPlanned = 0;
        int batchesPushed = 0;
        String stage = "INIT";
        int knownPending = -1;
        try {
            boolean hasHead = git.hasHead();
            if (!hasHead && resumePending) {
                return pushFailure(SyncErrorCode.UNBORN_HEAD,
                        "仓库尚无任何提交（UNBORN），不会自动初始化；请先运行 initManagedSave()",
                        warnings, startedNanos, 0, 0, 0, 0, 1);
            }
            if (resumePending) {
                stage = "PENDING";
                List<String> pending = git.listPendingCommits(branch);
                knownPending = pending.size();
                for (int i = 0; i < pending.size(); i++) {
                    String commit = pending.get(i);
                    Log.log("PUSH_BATCH", "resume pending commit " + (i + 1) + "/" + pending.size()
                            + " " + shortSha(commit));
                    pushWithLog(commit + ":refs/heads/" + branch);
                    git.updateRemoteTracking(branch, commit);
                    pendingPushed++;
                    knownPending = pending.size() - pendingPushed;
                }
                if (pendingPushed > 0) {
                    Log.log("PUSH_PENDING", "resumed " + pendingPushed + " pending commit(s) to origin/" + branch);
                }
            }

            stage = "EXCLUDES";
            List<String> untracked = excludes.ensureManagedAndUntrack(chunker.manifestPaths());
            if (!untracked.isEmpty()) {
                warnings.add("已从 index 移除 " + untracked.size()
                        + " 个受管排除路径（工作区文件保留，将在本次提交中从远端树删除）: "
                        + ManagedExcludes.sample(untracked));
            }

            stage = "CHUNK";
            chunker.syncLargeFiles();
            warnings.addAll(chunker.drainWarnings());

            stage = "COMPARE";
            boolean headExistsNow = git.hasHead();
            String headTree = headExistsNow ? git.revParse("HEAD^{tree}") : null;
            // “应提交树”：临时 index 中同时剔除受管规则/大文件 manifest 命中的路径。刚被 untrack 的
            // 历史误跟踪路径（voxy/logs/session.lock 等）工作区文件仍在且已被 ignore，但 HEAD 还跟踪着它们；
            // 若只 read-tree HEAD + add -A，它们会借临时 index 的已跟踪身份重新出现，导致清理被误判为
            // “无变化”（noChanges）而不提交删除。按规则剔除后，worktreeTree 才等于清理后的真实待提交树。
            Set<String> manifestPaths = chunker.manifestPaths();
            String worktreeTree = git.computeWorktreeTree(p -> excludes.isExcluded(p, manifestPaths));
            Log.log("END", "working_tree=" + worktreeTree);
            Log.log("END", "head_tree=" + (headTree == null ? "(unborn)" : headTree));
            if (headTree != null && worktreeTree.equals(headTree)) {
                // 无新变化；若此前补推过，pendingRemaining 应为 0。
                int remaining = bestEffortRemaining();
                boolean success = remaining == 0;
                boolean noChanges = success && pendingPushed == 0 && commitsCreated == 0;
                String msg = success
                        ? (noChanges ? "工作区与 HEAD 一致，无新提交/无待补推" : "已完成遗留补推，工作区无新变化")
                        : "工作区与 HEAD 一致，但仍有 " + remaining + " 个未推提交";
                return new PushResult(success, noChanges, pendingPushed, commitsCreated, 0, 0,
                        success ? 0 : Math.max(1, remaining), git.tryRevParse("HEAD"),
                        git.tryRevParse("origin/" + branch), success ? SyncErrorCode.NONE : SyncErrorCode.PUSH_FAILED,
                        msg, warnings, elapsedMs(startedNanos));
            }

            stage = "IDENTITY";
            git.ensureIdentity(config.authorName, config.authorEmail);

            stage = "COMMIT";
            List<Change> changes = git.listUncommittedChanges();
            if (changes.isEmpty()) {
                if (headTree == null) {
                    // UNBORN 且工作区无任何非忽略文件（极端情况）：创建空初始提交，确保远端有分支基线。
                    git.run(List.of("commit", "--allow-empty", "-m", "Initial save sync " + Log.utcNow()));
                    commitsCreated++;
                    batchesPlanned = 1;
                    stage = "PUSH";
                    pushWithLog("HEAD:refs/heads/" + branch);
                    String sha = git.revParse("HEAD");
                    git.updateRemoteTracking(branch, sha);
                    batchesPushed = 1;
                } else {
                    // tree 不同但 status 为空（极少数场景，如子模块/过滤驱动）：退回整批 add -A 兜底。
                    Log.log("WARN", "git status 未列出变化，使用整批 git add -A 兜底");
                    git.run(List.of("add", "-A"));
                    GitResult staged = git.run(List.of("diff", "--cached", "--quiet"), false, false, null, 120, null);
                    if (staged.exitCode == 0) {
                        int remaining = bestEffortRemaining();
                        boolean success = remaining == 0;
                        return new PushResult(success, success && pendingPushed == 0 && commitsCreated == 0,
                                pendingPushed, commitsCreated, 0, 0, success ? 0 : Math.max(1, remaining),
                                git.tryRevParse("HEAD"), git.tryRevParse("origin/" + branch),
                                success ? SyncErrorCode.NONE : SyncErrorCode.PUSH_FAILED,
                                success ? "工作区无实际可提交内容" : "仍有 " + remaining + " 个未推提交",
                                warnings, elapsedMs(startedNanos));
                    }
                    git.run(List.of("commit", "-m", "Auto sync " + Log.utcNow()));
                    commitsCreated++;
                    batchesPlanned = 1;
                    String commit = git.revParse("HEAD");
                    Log.log("PUSH_BATCH", "batch 1/1: fallback add -A commit=" + shortSha(commit));
                    stage = "PUSH";
                    pushWithLog("HEAD:refs/heads/" + branch);
                    git.updateRemoteTracking(branch, commit);
                    batchesPushed = 1;
                }
            } else {
                List<List<Change>> batches = planBatches(changes, config.pushBatchBytes, config.pushBatchMaxFiles, warnings);
                int total = batches.size();
                batchesPlanned = total;
                Log.log("END", "待提交文件数=" + changes.size()
                        + "，单批上限=" + String.format("%.1f", config.pushBatchBytes / (1024.0 * 1024.0)) + " MiB / "
                        + config.pushBatchMaxFiles + " files，共 " + total + " 批");
                for (int index = 0; index < total; index++) {
                    List<Change> batch = batches.get(index);
                    List<String> paths = new ArrayList<>();
                    long batchBytes = 0L;
                    for (Change change : batch) {
                        paths.add(change.path);
                        batchBytes += change.bytes;
                    }
                    stage = "COMMIT";
                    // 只暂存当前批次的路径；UTF-8 + NUL 经 stdin 传入，避免命令行长度限制与中文路径转义问题。
                    // 历史误跟踪的排除路径（如 logs/legacy.log、voxy/legacy-cache.bin）刚被 git rm --cached：
                    // 其删除已 staged 在 index 中；工作区文件仍在且此时被 ignore。git add 对显式 pathspec 的
                    // ignored 路径会直接报错（"The following paths are ignored..."），且 -f 会把它们重新加回。
                    // 因此这里把这些 ignored 路径从 add pathspec 中剔除（删除保留在 index，随本批 commit 生效）。
                    Set<String> ignoredNow = git.ignoredPaths(paths);
                    List<String> stagePaths = new ArrayList<>(paths.size());
                    for (String p : paths) {
                        if (!ignoredNow.contains(p)) {
                            stagePaths.add(p);
                        }
                    }
                    if (!ignoredNow.isEmpty()) {
                        Log.log("PUSH_BATCH", "batch " + (index + 1) + "/" + total + ": " + ignoredNow.size()
                                + " 个已 untrack 的排除路径删除已 staged，跳过 git add: " + ManagedExcludes.sample(new ArrayList<>(ignoredNow)));
                    }
                    if (!stagePaths.isEmpty()) {
                        String stdin = GitClient.joinNul(stagePaths);
                        git.run(List.of("--literal-pathspecs", "add", "-A", "--pathspec-from-file=-", "--pathspec-file-nul"),
                                false, true, null, Math.max(config.gitTimeoutSeconds, 300), stdin);
                    }
                    GitResult staged = git.run(List.of("diff", "--cached", "--quiet"),
                            false, false, null, 120, null);
                    if (staged.exitCode == 0) {
                        Log.log("PUSH_BATCH", "batch " + (index + 1) + "/" + total + ": 暂存区无实际变化，跳过");
                        continue;
                    }
                    String message = "Auto sync batch " + (index + 1) + "/" + total + " " + Log.utcNow();
                    git.run(List.of("commit", "-m", message));
                    String commit = git.revParse("HEAD");
                    commitsCreated++;
                    Log.log("PUSH_BATCH", String.format("batch %d/%d: files=%d bytes=%d (%.2f MiB) commit=%s",
                            index + 1, total, paths.size(), batchBytes, batchBytes / (1024.0 * 1024.0), shortSha(commit)));
                    stage = "PUSH";
                    pushWithLog("HEAD:refs/heads/" + branch);
                    git.updateRemoteTracking(branch, commit);
                    batchesPushed++;
                }
            }

            stage = "VERIFY";
            int remaining = bestEffortRemaining();
            if (remaining < 0) {
                // 无法统计：检查本地/远端 HEAD 是否一致作为兜底。
                String lh = git.tryRevParse("HEAD");
                String rh = git.tryRevParse("origin/" + branch);
                remaining = (lh != null && lh.equals(rh)) ? 0 : 1;
            }
            boolean success = remaining == 0;
            boolean noChanges = success && pendingPushed == 0 && commitsCreated == 0;
            String msg;
            if (success) {
                if (noChanges) {
                    msg = "工作区与 HEAD 一致，无新提交/无待补推";
                } else {
                    msg = "提交并推送完成：新建 " + commitsCreated + " 个提交、推送 " + batchesPushed
                            + " 个新批次" + (pendingPushed > 0 ? "，并补推 " + pendingPushed + " 个遗留提交" : "");
                }
            } else {
                msg = "推送后校验仍有 " + remaining + " 个未推提交；本地提交已保留，可重试 pushPending";
            }
            Log.log("END", success ? ("完成: " + msg) : ("未完全成功: " + msg));
            return new PushResult(success, noChanges, pendingPushed, commitsCreated, batchesPlanned, batchesPushed,
                    success ? 0 : Math.max(1, remaining), git.tryRevParse("HEAD"),
                    git.tryRevParse("origin/" + branch), success ? SyncErrorCode.NONE : SyncErrorCode.PUSH_FAILED,
                    msg, warnings, elapsedMs(startedNanos));
        } catch (GitError ex) {
            SyncErrorCode code = mapFailure(stage, ex);
            int remaining = bestEffortRemaining();
            int knownOutstanding = Math.max(createdCount(commitsCreated, batchesPushed), knownPending);
            if (remaining <= 0) {
                remaining = Math.max(1, knownOutstanding);
            }
            String msg = failureMessage(stage, code, ex, commitsCreated, batchesPushed, remaining);
            Log.log("ERROR", "autoPush 失败 stage=" + stage + " code=" + code + ": " + ex.getMessage());
            return new PushResult(false, false, pendingPushed, commitsCreated, batchesPlanned, batchesPushed,
                    Math.max(1, remaining), git.tryRevParse("HEAD"), git.tryRevParse("origin/" + branch),
                    code, msg, warnings, elapsedMs(startedNanos));
        } catch (SyncException ex) {
            SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.UNKNOWN : ex.code;
            int remaining = Math.max(1, bestEffortRemaining());
            PushResult r = pushFailure(code, "autoPush 失败: " + ex.getMessage(), warnings, startedNanos,
                    pendingPushed, commitsCreated, batchesPlanned, batchesPushed, remaining);
            Log.log("ERROR", r.message);
            return r;
        } catch (RuntimeException ex) {
            int remaining = Math.max(1, bestEffortRemaining());
            PushResult r = pushFailure(SyncErrorCode.UNKNOWN, "autoPush 出现未预期异常: "
                    + ex.getClass().getSimpleName() + ": " + Log.sanitize(ex.getMessage()), warnings, startedNanos,
                    pendingPushed, commitsCreated, batchesPlanned, batchesPushed, remaining);
            Log.log("ERROR", r.message);
            return r;
        }
    }

    /**
     * 映射失败阶段/异常到错误码。
     *
     * @param stage 阶段（INIT/PENDING/EXCLUDES/CHUNK/COMPARE/IDENTITY/COMMIT/PUSH/VERIFY）
     * @param ex    异常
     * @return 错误码
     */
    private static SyncErrorCode mapFailure(String stage, GitError ex) {
        SyncErrorCode base = ex.code;
        if (base == SyncErrorCode.CANCELLED || base == SyncErrorCode.SHUTDOWN || base == SyncErrorCode.AUTH_MISSING
                || base == SyncErrorCode.GIT_NOT_FOUND) {
            return base;
        }
        if (base == SyncErrorCode.EXCLUDES_FAILED || base == SyncErrorCode.CHUNK_FAILED
                || base == SyncErrorCode.RESTORE_FAILED) {
            return base;
        }
        if ("PENDING".equals(stage) || "PUSH".equals(stage)) {
            return GitClient.classifyPushError(ex);
        }
        if ("EXCLUDES".equals(stage)) {
            return SyncErrorCode.EXCLUDES_FAILED;
        }
        if ("CHUNK".equals(stage)) {
            return SyncErrorCode.CHUNK_FAILED;
        }
        if ("COMMIT".equals(stage) || "IDENTITY".equals(stage) || "COMPARE".equals(stage)
                || "VERIFY".equals(stage)) {
            SyncErrorCode byText = GitClient.classifyNetworkText(ex.getMessage());
            return byText == SyncErrorCode.AUTH_FAILED ? SyncErrorCode.AUTH_FAILED : SyncErrorCode.GIT_FAILED;
        }
        return base == SyncErrorCode.NONE ? SyncErrorCode.UNKNOWN : base;
    }

    /**
     * 生成失败消息（含阶段、错误码、保留提示与脱敏后的原因）。
     *
     * @param stage           阶段
     * @param code            错误码
     * @param ex              异常
     * @param commitsCreated  已建 commit 数
     * @param batchesPushed   已推批次
     * @param remaining       待推剩余
     * @return 消息
     */
    private static String failureMessage(String stage, SyncErrorCode code, GitError ex,
                                         int commitsCreated, int batchesPushed, int remaining) {
        StringBuilder sb = new StringBuilder();
        switch (code) {
            case NON_FAST_FORWARD -> sb.append("推送被拒：远端有新提交（non-fast-forward）。本地提交已保留，请先同步/协调后再 retry；不会 force push。");
            case AUTH_FAILED -> sb.append("Git 认证失败（请检查 token 是否有效及 Contents 读写权限）。");
            case AUTH_MISSING -> sb.append("缺少 GitHub token，联网操作已拒绝。");
            case GIT_NOT_FOUND -> sb.append("无法启动 git 可执行文件，请确认已安装 git 并在 PATH 中。");
            case CANCELLED -> sb.append("操作已取消/服务正在关闭；已完成的本地提交保留。");
            case CHUNK_FAILED -> sb.append("大文件分片失败；未完成提交。");
            case RESTORE_FAILED -> sb.append("大文件还原失败；未完成提交。");
            case EXCLUDES_FAILED -> sb.append("受管排除规则写入/untrack 失败；未完成提交。");
            case PUSH_FAILED -> sb.append("推送失败（网络/远端原因）。");
            default -> sb.append("阶段 ").append(stage).append(" 失败（").append(code).append("）。");
        }
        if (commitsCreated > 0) {
            sb.append(" 已创建 ").append(commitsCreated).append(" 个本地提交（已成功推送 ").append(batchesPushed)
                    .append(" 个），剩余 ").append(remaining).append(" 个待推提交保留在本地，可运行 pushPending/autoPush 补推。");
        } else {
            sb.append(" 本地未产生新提交，工作区改动保留。");
        }
        String detail = ex.getMessage();
        if (detail != null && !detail.isBlank()) {
            sb.append("\n原因：").append(Log.truncate(Log.sanitize(detail), 1200));
        }
        return sb.toString();
    }

    /**
     * 尽力统计当前未推提交数（失败返回 -1）。
     *
     * @return 未推数；无法统计返回 -1
     */
    private int bestEffortRemaining() {
        try {
            if (!git.hasHead()) {
                return 0;
            }
            return git.countPendingCommits(branch);
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    /**
     * 已创建但尚未成功推送的提交数（用于失败时 pendingRemaining 兜底）。
     *
     * @param commitsCreated 已创建提交数
     * @param batchesPushed  已推新批次数
     * @return 至少为 0
     */
    private static int createdCount(int commitsCreated, int batchesPushed) {
        return Math.max(0, commitsCreated - batchesPushed);
    }

    /**
     * 构造失败结果（守卫/早期失败用）。
     *
     * @param code            错误码
     * @param message         消息
     * @param warnings        警告
     * @param startedNanos    开始时间
     * @param pendingPushed   已补推数
     * @param commitsCreated  已建提交数
     * @param batchesPlanned  计划批次数
     * @param batchesPushed   已推批次数
     * @param pendingRemaining 待推剩余（失败时 &gt;=1）
     * @return PushResult
     */
    private PushResult pushFailure(SyncErrorCode code, String message, List<String> warnings, long startedNanos,
                                   int pendingPushed, int commitsCreated, int batchesPlanned, int batchesPushed,
                                   int pendingRemaining) {
        return new PushResult(false, false, pendingPushed, commitsCreated, batchesPlanned, batchesPushed,
                Math.max(1, pendingRemaining), safeTryRevParse("HEAD"), safeTryRevParse("origin/" + branch),
                code, message, warnings, elapsedMs(startedNanos));
    }

    /**
     * tryRevParse 的容错封装。
     *
     * @param rev 引用
     * @return SHA 或 null
     */
    private String safeTryRevParse(String rev) {
        try {
            return git.tryRevParse(rev);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 取前 8 位短 SHA（不足则原样返回）。
     *
     * @param sha 完整 SHA
     * @return 短 SHA
     */
    private static String shortSha(String sha) {
        if (sha == null) {
            return "????????";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    /**
     * 计算耗时毫秒。
     *
     * @param startedNanos System.nanoTime() 起点
     * @return 毫秒
     */
    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }
}
