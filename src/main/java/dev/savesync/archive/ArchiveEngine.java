package dev.savesync.archive;

import dev.savesync.core.Log;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SaveKind;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperLog;
import dev.savesync.helper.PushJournal;
import dev.savesync.helper.TrayNotifier;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 归档重开 worker 的核心状态机（{@code docs/ARCHIVE-REOPEN.md §2–§5}）：
 *
 * <ol>
 *   <li>ARCHIVE：PREPARING（预检 + plumbing 构造 root 单提交 C）→ UPLOADING_CHUNKS（确定性提交链分片推 staging ref）
 *       → DISPATCHED/WAITING_RELEASE（workflow_dispatch + 轮询 run/release）→ RELEASE_READY → FORCE_PUSHING
 *       （force push C 到目标分支 + 本地 reset --hard C + 删 staging ref）→ FINALIZING（校验）→ COMPLETED。</li>
 *   <li>ADOPT：clone --depth 1 --single-branch --branch &lt;branch&gt; 到 tmp → 校验 HEAD/seq/单 root → 旧存档整目录备份
 *       → tmp 换入原路径 → 校验 → COMPLETED；失败尽量回滚旧存档。</li>
 * </ol>
 *
 * <p>软失败（超时 {@link ArchiveTimeoutException} / 可重试 {@link ArchiveTransientException}）保持 op 非终态并保存 state
 * 后返回 {@link Outcome#SOFT}，由 worker 退出，下次按 state 续跑；硬失败 {@link ArchiveException} → FAILED（已做
 * 对应清理/回滚）。<b>不记录 token</b>（日志走 Log.sanitize + registerSecret；state 只含路径/SHA/状态）。</p>
 */
final class ArchiveEngine {
    /** 单次处理结果。 */
    enum Outcome {
        /** 终态（COMPLETED/FAILED）。 */
        TERMINAL,
        /** 软失败/超时：保持 active，保存 state 退出可续。 */
        SOFT
    }

    private final ArchiveWorkerOptions opts;
    private final HelperLog log;
    private final TrayNotifier tray;
    private final ArchiveGit git;
    private final String token;
    private final String tokenFileArg;

    ArchiveEngine(ArchiveWorkerOptions opts, HelperLog log, TrayNotifier tray, String token) {
        this.opts = opts;
        this.log = log;
        this.tray = tray;
        this.token = token;
        this.git = new ArchiveGit(token);
        this.tokenFileArg = opts.tokenFile;
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /**
     * 处理一个 active op；返回 TERMINAL（终态）/ SOFT（保持 active 退出）。
     *
     * @param op active op
     * @return 结果
     */
    Outcome process(ArchiveOp op) {
        long start = System.currentTimeMillis();
        try {
            if (ArchiveOp.MODE_ADOPT.equals(op.mode())) {
                return processAdopt(op);
            }
            return processArchive(op);
        } catch (ArchiveTimeoutException ex) {
            log.warn("TIMEOUT", "步骤超时，保存 state 退出可续: op=" + op.saveName() + " phase=" + op.phase()
                    + " → " + Log.sanitize(ex.getMessage()));
            safeTouch(op);
            return Outcome.SOFT;
        } catch (ArchiveTransientException ex) {
            log.warn("RETRY", "可重试失败，保存 state 退出可续: op=" + op.saveName() + " phase=" + op.phase()
                    + " → " + Log.sanitize(ex.getMessage()));
            safeTouch(op);
            return Outcome.SOFT;
        } catch (ArchiveException ex) {
            ArchiveOp cur = ArchiveStore.readFile(ArchiveStore.opFile(opts.gameDir, Path.of(op.repoPath())));
            if (cur == null || cur.terminal()) {
                cur = op;
            }
            if (ArchiveOp.MODE_ARCHIVE.equals(cur.mode()) && cur.stagingRef() != null) {
                try {
                    Path repo = Path.of(cur.repoPath());
                    if (Files.isDirectory(repo.resolve(".git"))) {
                        cleanupStaging(repo, cur);
                        cleanupRelease(cur);
                    }
                } catch (RuntimeException ignored) {
                    // 清理 best-effort，不掩盖原失败。
                }
            }
            return fail(cur, Log.sanitize(ex.getMessage()), null);
        } catch (RuntimeException ex) {
            ArchiveOp cur = ArchiveStore.readFile(ArchiveStore.opFile(opts.gameDir, Path.of(op.repoPath())));
            if (cur == null || cur.terminal()) {
                cur = op;
            }
            log.error("UNEXPECTED", "未预期异常: " + ex.getClass().getSimpleName() + ": " + Log.sanitize(String.valueOf(ex.getMessage())));
            return fail(cur, "未预期异常: " + ex.getClass().getSimpleName() + ": " + Log.sanitize(String.valueOf(ex.getMessage())), null);
        } finally {
            log.info("DONE", "处理结束 op=" + op.saveName() + " mode=" + op.mode() + " elapsedMs="
                    + (System.currentTimeMillis() - start));
        }
    }

    // ------------------------------------------------------------------
    // 公共小工具
    // ------------------------------------------------------------------

    private long now() {
        return System.currentTimeMillis();
    }

    private int t() {
        return opts.stepTimeoutSeconds();
    }

    private ArchiveOp save(ArchiveOp op, Map<String, Object> updates) {
        Map<String, Object> m = new LinkedHashMap<>(updates);
        m.put("updatedAtMs", now());
        ArchiveOp next = op.with(m);
        try {
            ArchiveStore.write(opts.gameDir, next);
            return next;
        } catch (ArchiveException ex) {
            log.error("STORE", "写 op 状态失败: " + Log.sanitize(ex.getMessage()));
            return next;
        }
    }

    private void safeTouch(ArchiveOp op) {
        ArchiveOp cur = ArchiveStore.readFile(ArchiveStore.opFile(opts.gameDir, Path.of(op.repoPath())));
        if (cur != null && cur.active()) {
            save(cur, Map.of());
        }
    }

    private Outcome fail(ArchiveOp op, String reason, String extra) {
        String r = Log.truncate(Log.sanitize(reason), 500);
        ArchiveOp failed = save(op, Map.of("phase", ArchiveOp.PHASE_FAILED, "failureReason", r,
                "message", r + (extra == null ? "" : "（" + extra + "）")));
        log.error("FAILED", "op=" + failed.saveName() + " mode=" + failed.mode() + " 失败: " + r
                + (extra == null ? "" : "（" + extra + "）"));
        try {
            tray.error("SaveSync 归档重开失败", failed.saveName() + "：" + r);
        } catch (RuntimeException ignored) {
            // 通知失败不影响状态。
        }
        return Outcome.TERMINAL;
    }

    private Outcome fail(ArchiveOp op, String reason) {
        return fail(op, reason, null);
    }

    private void notifyOk(String title, String body) {
        try {
            tray.info(title, body);
        } catch (RuntimeException ignored) {
            // 通知失败不影响状态。
        }
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    // ==================================================================
    // ARCHIVE
    // ==================================================================

    private Outcome processArchive(ArchiveOp op) throws ArchiveException {
        Path repo = Path.of(op.repoPath());
        if (!Files.isDirectory(repo.resolve(".git"))) {
            return fail(op, "目标存档不是 git 仓库（缺少 .git）");
        }
        String phase = op.phase();
        if (ArchiveOp.PHASE_QUEUED.equals(phase) || ArchiveOp.PHASE_PREPARING.equals(phase)) {
            op = prepareArchive(op, repo);
            phase = op.phase();
            if (ArchiveOp.PHASE_FAILED.equals(phase)) {
                return Outcome.TERMINAL;
            }
        }
        if (ArchiveOp.PHASE_UPLOADING_CHUNKS.equals(phase)) {
            op = uploadChunks(op, repo);
            phase = op.phase();
            if (ArchiveOp.PHASE_FAILED.equals(phase)) {
                return Outcome.TERMINAL;
            }
        }
        if (ArchiveOp.PHASE_DISPATCHED.equals(phase) || ArchiveOp.PHASE_WAITING_RELEASE.equals(phase)) {
            op = dispatchAndWait(op, repo);
            phase = op.phase();
            if (ArchiveOp.PHASE_FAILED.equals(phase)) {
                return Outcome.TERMINAL;
            }
        }
        if (ArchiveOp.PHASE_RELEASE_READY.equals(phase) || ArchiveOp.PHASE_FORCE_PUSHING.equals(phase)
                || ArchiveOp.PHASE_FINALIZING.equals(phase)) {
            op = forcePushAndFinalize(op, repo);
            phase = op.phase();
        }
        if (ArchiveOp.PHASE_COMPLETED.equals(phase)) {
            return Outcome.TERMINAL;
        }
        if (ArchiveOp.PHASE_FAILED.equals(phase)) {
            return Outcome.TERMINAL;
        }
        log.info("ARCHIVE", "op=" + op.saveName() + " 当前 phase=" + phase + " 无需动作（等待下次续跑）");
        return Outcome.SOFT;
    }

    private String resolveBranch(ArchiveOp op, Path repo) {
        if (opts.branch != null && !opts.branch.isBlank()) {
            return opts.branch.trim();
        }
        if (op.branch() != null && !op.branch().isBlank()) {
            return op.branch().trim();
        }
        return ArchiveStore.detectBranch(repo);
    }

    private void validateCommon(ArchiveOp op, Path repo, String branch, boolean requireClean) throws ArchiveException {
        String origin = originOf(repo);
        SaveKind kind = classifyManaged(repo, origin);
        // 活跃 helper
        String key = HelperIpc.repoKey(repo);
        HelperIpc.State hs = HelperIpc.readState(HelperIpc.helpersDir(opts.gameDir), key);
        if (hs != null && !hs.isFinal() && pidAlive(hs.helperPid())) {
            throw new ArchiveException("预检失败：该存档有正在运行的后台同步 helper（phase=" + hs.phase() + "）");
        }
        // 未完成 push journal
        PushJournal.Plan plan = PushJournal.readForRepo(repo);
        if (PushJournal.isUnfinished(plan)) {
            throw new ArchiveException("预检失败：该存档有未完成的分片推送（journal=" + plan.phase() + "，pending="
                    + plan.pendingBatches() + "），请先完成/取消");
        }
        // 当前世界/被打开：session.lock 可独占
        if (!sessionLockFree(repo)) {
            throw new ArchiveException("预检失败：目标存档正被占用（session.lock 被锁定/当前世界或未退出）");
        }
        if (requireClean && !worktreeClean(repo)) {
            throw new ArchiveException("预检失败：目标存档工作区不干净（有未提交改动/未跟踪文件）；请先同步/清理后再归档");
        }
        // workflow 文件必须在 HEAD 树中（随 C 保留；且默认分支上需已存在）
        String wf = ".github/workflows/" + opts.workflow;
        ArchiveGit.Result wfR = git.run(repo, t(), null, null, false, "cat-file", "-e", "HEAD:" + wf);
        if (wfR.exit != 0) {
            throw new ArchiveException("预检失败：仓库 HEAD 缺少 workflow 文件 " + wf + "（请先部署/提交 workflow）");
        }
        log.info("PRECHECK", "受管远端通过 kind=" + kind + " branch=" + branch + " workflow=" + wf);
    }

    /**
     * 受管远端校验（RemotePolicy：allowlist + push-blocked + public 开关）；返回分类（通过即 MANAGED）。
     *
     * @param repo   仓库
     * @param origin origin URL
     * @return SaveKind（MANAGED）
     * @throws ArchiveException 非受管
     */
    private SaveKind classifyManaged(Path repo, String origin) throws ArchiveException {
        String fetch = origin;
        ArchiveGit.Result pushR = git.run(repo, t(), null, null, false, "remote", "get-url", "--push", "origin");
        String push = pushR.exit == 0 && !pushR.out().isEmpty() ? pushR.out() : origin;
        List<String> allowed = opts.allowedRemotes.isEmpty() ? List.of(RemotePolicy.DEFAULT_MANAGED_REPO) : opts.allowedRemotes;
        RemotePolicy policy = new RemotePolicy(allowed, opts.pushBlockedRemotes, opts.allowPublicRemoteSync);
        SaveKind kind = policy.classify(fetch, push);
        if (kind != SaveKind.MANAGED) {
            throw new ArchiveException("预检失败：远端不是受管存档仓库（" + kind + "；不在 allowlist 或被阻止）");
        }
        return kind;
    }

    private String originOf(Path repo) throws ArchiveException {
        ArchiveGit.Result r = git.run(repo, t(), null, null, false, "remote", "get-url", "origin");
        if (r.exit != 0 || r.out().isEmpty()) {
            throw new ArchiveException("预检失败：存档没有 origin 远端");
        }
        return r.out();
    }

    private boolean worktreeClean(Path repo) throws ArchiveException {
        ArchiveGit.Result r = git.must(repo, t(), null, null, false, "status", "--porcelain=v1", "--untracked-files=all");
        return r.stdout.trim().isEmpty();
    }

    private boolean sessionLockFree(Path repo) {
        Path lock = repo.resolve("session.lock");
        if (!Files.exists(lock)) {
            return true;
        }
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.WRITE);
             FileLock l = ch.tryLock()) {
            return l != null;
        } catch (OverlappingFileLockException ex) {
            return false;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean pidAlive(long pid) {
        if (pid <= 0) {
            return false;
        }
        try {
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private ArchiveOp prepareArchive(ArchiveOp op, Path repo) throws ArchiveException {
        log.info("ARCHIVE_PREPARE", "开始预检与构造单提交 C: save=" + op.saveName() + " runId=" + op.runId());
        op = save(op, Map.of("phase", ArchiveOp.PHASE_PREPARING, "message", "预检与构造单提交 C"));
        String branch = resolveBranch(op, repo);
        validateCommon(op, repo, branch, true);

        // fetch 目标分支（仅该分支；本地 bare 或 https 走 token env）。
        ArchiveGit.Result lsr = git.netQuiet(repo, t(), "ls-remote", "origin", "refs/heads/" + branch);
        if (lsr.exit != 0) {
            throw new ArchiveTransientException("无法访问远端（ls-remote 失败）: " + lsr.brief());
        }
        if (!hasBranchRef(lsr.stdout, branch)) {
            throw new ArchiveException("预检失败：远端不存在分支 " + branch);
        }
        git.net(repo, t(), null, null, "fetch", "--no-tags", "origin", "refs/heads/" + branch + ":refs/remotes/origin/" + branch);
        String remoteMain = revParse(repo, "refs/remotes/origin/" + branch);
        if (remoteMain == null) {
            throw new ArchiveException("预检失败：fetch 后无法解析远端分支 refs/remotes/origin/" + branch);
        }
        String localHead = revParse(repo, "HEAD");
        if (localHead == null) {
            throw new ArchiveException("预检失败：无法解析本地 HEAD（空仓库？）");
        }
        // 远端 main 必须是本地 HEAD 的祖先（本地不落后、不分叉）。
        ArchiveGit.Result anc = git.run(repo, t(), null, null, false, "merge-base", "--is-ancestor", remoteMain, localHead);
        if (anc.exit != 0) {
            throw new ArchiveException("预检失败：本地落后/分叉（远端 " + shortSha(remoteMain) + " 不是本地 HEAD "
                    + shortSha(localHead) + " 的祖先）；请先同步到最新后再归档");
        }
        if (!worktreeClean(repo)) {
            throw new ArchiveException("预检失败：fetch 后工作区不干净；请先清理");
        }
        String rawUser = ArchiveStore.gitConfigUser(repo);
        String tagUser = ArchiveNaming.sanitizeUser(rawUser);
        String requesterRaw = rawUser == null || rawUser.isBlank() ? tagUser : rawUser.trim();
        if (requesterRaw.length() > 64) {
            requesterRaw = requesterRaw.substring(0, 64);
        }
        requesterRaw = requesterRaw.replaceAll("[\\p{Cntrl}]", "");
        String email = gitConfig(repo, "user.email");
        if (email == null || email.isBlank()) {
            email = "savesync@localhost";
        }
        int rootSeq = ArchiveRemote.readLocalSeq(repo);
        int seq = Math.max(Math.max(rootSeq, op.seq()), op.reservedSeq());
        long createdAt = op.createdAtMs() > 0 ? op.createdAtMs() : now();

        // ---- plumbing：临时 index → tree → root commit C（无父；不 checkout）----
        Path gitDir = repo.resolve(".git");
        Path tmpIndex = gitDir.resolve("savesync-archive-index-" + op.runId() + ".tmp");
        try {
            Files.deleteIfExists(tmpIndex);
            Map<String, String> idxEnv = new LinkedHashMap<>();
            idxEnv.put("GIT_INDEX_FILE", tmpIndex.toString());
            git.must(repo, t(), idxEnv, null, false, "read-tree", "HEAD");
            String seqContent = (seq + 1) + "\n";
            String blob = git.must(repo, t(), null, seqContent, false, "hash-object", "-w", "--stdin").out();
            if (!blob.matches("[0-9a-f]{40}")) {
                throw new ArchiveException("构造 C 失败：hash-object 返回非法 SHA");
            }
            git.must(repo, t(), idxEnv, null, false, "update-index", "--add", "--cacheinfo", "100644", blob,
                    ArchiveNaming.SEQ_FILE);
            String tree = git.must(repo, t(), idxEnv, null, false, "write-tree").out();
            if (!tree.matches("[0-9a-f]{40}")) {
                throw new ArchiveException("构造 C 失败：write-tree 返回非法 SHA");
            }
            String date = (createdAt / 1000L) + " +0000";
            Map<String, String> cEnv = new LinkedHashMap<>();
            cEnv.put("GIT_AUTHOR_NAME", tagUser);
            cEnv.put("GIT_AUTHOR_EMAIL", email);
            cEnv.put("GIT_COMMITTER_NAME", tagUser);
            cEnv.put("GIT_COMMITTER_EMAIL", email);
            cEnv.put("GIT_AUTHOR_DATE", date);
            cEnv.put("GIT_COMMITTER_DATE", date);
            String msg = "SaveSync Archive seq=" + seq + "\n\nrun=" + op.runId() + "\n";
            String c = git.must(repo, t(), cEnv, msg, false, "commit-tree", tree).out();
            if (!c.matches("[0-9a-f]{40}")) {
                throw new ArchiveException("构造 C 失败：commit-tree 返回非法 SHA");
            }
            String tagName = ArchiveNaming.tagName(seq, c, tagUser, createdAt);
            String stagingRef = "refs/savesync-archive/" + op.runId();
            Map<String, Object> up = new LinkedHashMap<>();
            up.put("phase", ArchiveOp.PHASE_UPLOADING_CHUNKS);
            up.put("seq", seq);
            up.put("reservedSeq", Math.max(seq, op.reservedSeq()));
            up.put("localSeqBefore", rootSeq);
            up.put("branch", branch);
            up.put("targetSha", c);
            up.put("treeSha", tree);
            up.put("tagName", tagName);
            up.put("tagUser", tagUser);
            up.put("requesterRaw", requesterRaw);
            up.put("stagingRef", stagingRef);
            up.put("originUrl", originOf(repo));
            up.put("workflow", opts.workflow);
            up.put("partMib", opts.partMib);
            up.put("chunkBytes", opts.chunkBytes);
            up.put("localHeadBefore", localHead);
            up.put("remoteMainBefore", remoteMain);
            up.put("plannedChunks", 0);
            up.put("chunkShas", List.of());
            up.put("chunksPushed", 0);
            up.put("stagingFinalPushed", false);
            up.put("message", "已构造单提交 C=" + shortSha(c) + "，准备分片上传");
            op = save(op, up);
            log.info("ARCHIVE_PREPARE", "C 构造完成: seq=" + seq + " C=" + shortSha(c) + " tree=" + shortSha(tree)
                    + " tag=" + tagName + " branch=" + branch + " local=" + shortSha(localHead) + " remote=" + shortSha(remoteMain));
            return op;
        } catch (IOException ex) {
            throw new ArchiveException("构造 C 失败（临时 index IO）: " + ex.getMessage(), ex);
        } finally {
            try {
                Files.deleteIfExists(tmpIndex);
            } catch (IOException ignored) {
                // 忽略。
            }
        }
    }

    private static boolean hasBranchRef(String lsOut, String branch) {
        String want = "refs/heads/" + branch;
        for (String line : lsOut.split("\\R")) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 2 && want.equals(p[1])) {
                return true;
            }
        }
        return false;
    }

    private String revParse(Path repo, String rev) throws ArchiveException {
        ArchiveGit.Result r = git.run(repo, t(), null, null, false, "rev-parse", "--verify", "-q", rev);
        return r.exit == 0 && !r.out().isEmpty() ? r.out() : null;
    }

    private String gitConfig(Path repo, String key) {
        try {
            ArchiveGit.Result r = git.run(repo, t(), null, null, false, "config", "--get", key);
            return r.exit == 0 && !r.out().isEmpty() ? r.out() : null;
        } catch (ArchiveException ex) {
            return null;
        }
    }

    private static String shortSha(String sha) {
        return sha == null ? "-" : sha.substring(0, Math.min(8, sha.length()));
    }

    // ------------------------------------------------------------------
    // UPLOADING_CHUNKS：确定性分片提交链
    // ------------------------------------------------------------------

    private static final class TreeEntry {
        final String mode;
        final String sha;
        final long size;
        final String path;

        TreeEntry(String mode, String sha, long size, String path) {
            this.mode = mode;
            this.sha = sha;
            this.size = size;
            this.path = path;
        }
    }

    private ArchiveOp uploadChunks(ArchiveOp op, Path repo) throws ArchiveException {
        String c = op.targetSha();
        String stagingRef = op.stagingRef();
        if (c == null || stagingRef == null) {
            throw new ArchiveException("上传阶段缺少 targetSha/stagingRef（state 损坏）");
        }
        long chunkBytes = op.chunkBytes() > 0 ? op.chunkBytes() : opts.chunkBytes;
        List<String> chunkShas = new ArrayList<>(op.chunkShas());
        if (chunkShas.isEmpty()) {
            log.info("UPLOAD_PLAN", "规划分片: C=" + shortSha(c) + " chunkBytes=" + chunkBytes);
            chunkShas = buildChunkPlan(op, repo, c, chunkBytes);
            op = save(op, Map.of("plannedChunks", chunkShas.size(), "chunkShas", chunkShas, "chunksPushed", 0,
                    "message", "已规划 " + chunkShas.size() + " 个分片提交"));
        }
        int n = chunkShas.size();

        // 1) 远端 staging ref 现状：== C → 已完成；== 某片 commit → 跳过该片及之前；未知 → 从 0 开始 force 重推。
        String remoteSha = lsRemoteRef(repo, stagingRef);
        if (c.equals(remoteSha)) {
            log.info("UPLOAD_CHUNK", "staging ref 已指向 C，跳过分片上传: " + shortSha(c));
            return save(op, Map.of("phase", ArchiveOp.PHASE_DISPATCHED, "stagingFinalPushed", true,
                    "chunksPushed", n, "message", "分片已全部在远端，C 已推送 staging ref"));
        }
        int startIdx = 0;
        if (remoteSha != null) {
            int k = chunkShas.indexOf(remoteSha);
            if (k >= 0) {
                startIdx = k + 1;
                log.info("UPLOAD_CHUNK", "远端 staging 已有分片 0.." + k + "（remote=" + shortSha(remoteSha) + "），从第 "
                        + (startIdx + 1) + " 片续传");
            } else {
                log.warn("UPLOAD_CHUNK", "远端 staging 指向未知提交 " + shortSha(remoteSha) + "，从第 1 片强制重推（临时 ref）");
            }
        }
        // 2) 逐片 push（确定性 commit → 重跑 SHA 相同；强制仅用于临时 ref，绝不用于 main）
        for (int i = startIdx; i < n; i++) {
            String sha = chunkShas.get(i);
            log.info("UPLOAD_CHUNK", "推送分片 " + (i + 1) + "/" + n + ": commit=" + shortSha(sha) + " → " + stagingRef);
            git.net(repo, t(), null, null, "push", "--force", "origin", sha + ":" + stagingRef);
            op = save(op, Map.of("chunksPushed", i + 1,
                    "message", "已上传 staging 分片 " + (i + 1) + "/" + n));
            log.info("UPLOAD_CHUNK", "分片 " + (i + 1) + "/" + n + " 完成（已持久化 chunksPushed=" + (i + 1) + "）");
        }
        // 3) 最终把 C 推到 staging ref（对象已齐）
        log.info("UPLOAD_FINAL", "推送单提交 C 到 staging ref: " + shortSha(c) + " → " + stagingRef);
        git.net(repo, t(), null, null, "push", "--force", "origin", c + ":" + stagingRef);
        op = save(op, Map.of("phase", ArchiveOp.PHASE_DISPATCHED, "stagingFinalPushed", true, "chunksPushed", n,
                "message", "分片与 C 已推送到 staging ref（" + n + " 片），准备派发 workflow"));
        log.info("UPLOAD_FINAL", "C 已推送 staging ref（共 " + n + " 片）");
        return op;
    }

    private String lsRemoteRef(Path repo, String ref) throws ArchiveException {
        ArchiveGit.Result r = git.run(repo, t(), null, null, true, "ls-remote", "origin", ref);
        if (r.exit != 0) {
            throw new ArchiveTransientException("ls-remote 失败: " + r.brief());
        }
        for (String line : r.stdout.split("\\R")) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 2 && ref.equals(p[1]) && p[0].matches("[0-9a-f]{40}")) {
                return p[0];
            }
        }
        return null;
    }

    /** 列出 C 树叶子（ls-tree -r -l -z）并按时长分片，构造确定性提交链。 */
    private List<String> buildChunkPlan(ArchiveOp op, Path repo, String c, long chunkBytes) throws ArchiveException {
        ArchiveGit.Result ls = git.must(repo, t(), null, null, false, "ls-tree", "-r", "-l", "-z", c);
        List<TreeEntry> entries = new ArrayList<>();
        for (String rec : ls.stdout.split("\u0000")) {
            if (rec.isEmpty()) {
                continue;
            }
            int tab = rec.indexOf('\t');
            if (tab < 0) {
                continue;
            }
            String meta = rec.substring(0, tab);
            String path = rec.substring(tab + 1);
            String[] p = meta.trim().split("\\s+");
            if (p.length < 4) {
                continue;
            }
            long size;
            try {
                size = Long.parseLong(p[3]);
            } catch (NumberFormatException ex) {
                size = 0L;
            }
            entries.add(new TreeEntry(p[0], p[2], size, path));
        }
        if (entries.isEmpty()) {
            throw new ArchiveException("归档快照为空（C 树没有文件），拒绝归档");
        }
        List<List<Integer>> chunks = new ArrayList<>();
        List<Integer> cur = new ArrayList<>();
        long curBytes = 0;
        for (int i = 0; i < entries.size(); i++) {
            long sz = Math.max(0L, entries.get(i).size);
            if (!cur.isEmpty() && curBytes + sz > chunkBytes) {
                chunks.add(cur);
                cur = new ArrayList<>();
                curBytes = 0;
            }
            cur.add(i);
            curBytes += sz;
        }
        if (!cur.isEmpty()) {
            chunks.add(cur);
        }
        log.info("UPLOAD_PLAN", "tree 叶子 " + entries.size() + " 个，分片 " + chunks.size() + " 片（chunkBytes=" + chunkBytes + "）");

        String tagUser = op.tagUser() != null ? op.tagUser() : ArchiveNaming.sanitizeUser(ArchiveStore.gitConfigUser(repo));
        String email = gitConfig(repo, "user.email");
        if (email == null || email.isBlank()) {
            email = "savesync@localhost";
        }
        long createdAt = op.createdAtMs() > 0 ? op.createdAtMs() : now();
        String date = (createdAt / 1000L) + " +0000";
        Path tmpIndex = repo.resolve(".git").resolve("savesync-archive-index-" + op.runId() + ".tmp");
        List<String> shas = new ArrayList<>();
        String prev = null;
        try {
            for (int ci = 0; ci < chunks.size(); ci++) {
                Files.deleteIfExists(tmpIndex);
                Map<String, String> idxEnv = new LinkedHashMap<>();
                idxEnv.put("GIT_INDEX_FILE", tmpIndex.toString());
                git.must(repo, t(), idxEnv, null, false, "read-tree", c);
                // 删除后续分片的路径（保留 0..ci 累计树；每片 commit 只含前 i 片文件树）。
                StringBuilder del = new StringBuilder();
                for (int cj = ci + 1; cj < chunks.size(); cj++) {
                    for (int idx : chunks.get(cj)) {
                        del.append(entries.get(idx).path).append('\u0000');
                    }
                }
                if (del.length() > 0) {
                    git.must(repo, t(), idxEnv, del.toString(), false, "update-index", "--force-remove", "-z", "--stdin");
                }
                String tree = git.must(repo, t(), idxEnv, null, false, "write-tree").out();
                List<String> args = new ArrayList<>(List.of("commit-tree", tree));
                if (prev != null) {
                    args.add("-p");
                    args.add(prev);
                }
                Map<String, String> cEnv = new LinkedHashMap<>();
                cEnv.put("GIT_AUTHOR_NAME", tagUser);
                cEnv.put("GIT_AUTHOR_EMAIL", email);
                cEnv.put("GIT_COMMITTER_NAME", tagUser);
                cEnv.put("GIT_COMMITTER_EMAIL", email);
                cEnv.put("GIT_AUTHOR_DATE", date);
                cEnv.put("GIT_COMMITTER_DATE", date);
                String msg = "SaveSync Archive staging " + op.runId() + " chunk " + (ci + 1) + "/" + chunks.size() + "\n";
                String commit = git.must(repo, t(), cEnv, msg, false, args.toArray(new String[0])).out();
                if (!commit.matches("[0-9a-f]{40}")) {
                    throw new ArchiveException("构造分片提交失败：commit-tree 返回非法 SHA");
                }
                shas.add(commit);
                prev = commit;
            }
            return shas;
        } catch (IOException ex) {
            throw new ArchiveException("构造分片树失败: " + ex.getMessage(), ex);
        } finally {
            try {
                Files.deleteIfExists(tmpIndex);
            } catch (IOException ignored) {
                // 忽略。
            }
        }
    }

    // ------------------------------------------------------------------
    // DISPATCHED / WAITING_RELEASE
    // ------------------------------------------------------------------

    private ArchiveOp failWorkflowAndCleanup(ArchiveOp op, Path repo, String reason) {
        cleanupStaging(repo, op);
        cleanupRelease(op);
        String r = Log.truncate(Log.sanitize(reason), 500);
        String extra = "已清理 staging ref/半成品 release；远端目标分支未改动（main 未变）";
        ArchiveOp failed = save(op, Map.of("phase", ArchiveOp.PHASE_FAILED, "failureReason", r,
                "message", r + "（" + extra + "）"));
        log.error("FAILED", "op=" + failed.saveName() + " mode=" + failed.mode() + " 失败: " + r + "（" + extra + "）");
        try {
            tray.error("SaveSync 归档重开失败", failed.saveName() + "：" + r);
        } catch (RuntimeException ignored) {
            // 通知失败不影响状态。
        }
        return failed;
    }

    private void cleanupStaging(Path repo, ArchiveOp op) {
        String stagingRef = op.stagingRef();
        if (stagingRef == null || stagingRef.isBlank()) {
            return;
        }
        try {
            ArchiveGit.Result r = git.netQuiet(repo, Math.min(t(), 30), "push", "origin", "--delete", stagingRef);
            log.info("CLEANUP", "删除 staging ref " + stagingRef + " → exit=" + r.exit);
        } catch (RuntimeException ex) {
            log.warn("CLEANUP", "删除 staging ref 异常: " + Log.sanitize(String.valueOf(ex.getMessage())));
        }
    }

    private void cleanupRelease(ArchiveOp op) {
        if (op.tagName() == null || op.owner() == null || op.repo() == null) {
            return;
        }
        try {
            ArchiveApi api = new ArchiveApi(opts.apiBase, op.owner(), op.repo(), token, opts.workflow);
            ArchiveApi.ReleaseInfo rel = api.getReleaseByTag(op.tagName());
            if (rel != null && rel.id > 0) {
                boolean d = api.deleteRelease(rel.id);
                log.info("CLEANUP", "删除半成品 release id=" + rel.id + " → " + d);
            }
            boolean t = api.deleteTagRef(op.tagName());
            log.info("CLEANUP", "删除 release tag ref " + op.tagName() + " → " + t);
        } catch (ArchiveException ex) {
            log.warn("CLEANUP", "清理半成品 release 失败（忽略）: " + Log.sanitize(ex.getMessage()));
        }
    }

    private ArchiveOp dispatchAndWait(ArchiveOp op, Path repo) throws ArchiveException {
        try {
            return dispatchAndWaitInner(op, repo);
        } catch (ArchiveTimeoutException | ArchiveTransientException ex) {
            throw ex;
        } catch (ArchiveException ex) {
            // 硬失败（如 GitHub 401/403/404/422）：清理 staging ref 与半成品 release/tag，再置 FAILED；main 不动。
            ArchiveOp cur = ArchiveStore.readFile(ArchiveStore.opFile(opts.gameDir, Path.of(op.repoPath())));
            if (cur == null || cur.terminal()) {
                cur = op;
            }
            return failWorkflowAndCleanup(cur, repo, "GitHub API/run 阶段失败：" + ex.getMessage());
        }
    }

    private ArchiveOp dispatchAndWaitInner(ArchiveOp op, Path repo) throws ArchiveException {
        String owner = opts.owner;
        String repoName = opts.repo;
        if (owner == null || repoName == null) {
            String origin = op.originUrl() != null ? op.originUrl() : originOf(repo);
            String[] gh = ArchiveRemote.parseGitHub(origin);
            if (gh != null) {
                owner = gh[0];
                repoName = gh[1];
            }
        }
        if (owner == null || repoName == null || owner.isBlank() || repoName.isBlank()) {
            return failWorkflowAndCleanup(op, repo, "无法解析 GitHub owner/repo（origin 非 GitHub 且未传 --owner/--repo）");
        }
        if (op.owner() == null || op.repo() == null) {
            op = save(op, Map.of("owner", owner, "repo", repoName));
        }
        ArchiveApi api = new ArchiveApi(opts.apiBase, owner, repoName, token, opts.workflow);
        String tag = op.tagName();
        String runName = ArchiveNaming.runName(tag);
        long start = now();
        long budgetMs = (long) t() * 1000L;

        // ---- 1) 找已有 run / 必要时 dispatch ----
        ArchiveApi.RunInfo run = null;
        if (op.githubRunId() > 0) {
            run = api.getRun(op.githubRunId());
        }
        if (run == null) {
            run = api.findRun(tag);
        }
        if (run == null) {
            boolean shouldDispatch = op.dispatchAttempts() == 0
                    || (now() - op.lastDispatchAtMs() > 30_000L && op.dispatchAttempts() < 3);
            if (shouldDispatch) {
                Map<String, String> inputs = new LinkedHashMap<>();
                inputs.put("target_sha", op.targetSha());
                inputs.put("source_ref", op.stagingRef());
                inputs.put("archive_seq", String.valueOf(op.seq()));
                inputs.put("tag_name", tag);
                inputs.put("requester", op.requesterRaw() != null && !op.requesterRaw().isBlank()
                        ? op.requesterRaw() : (op.tagUser() == null ? "SaveSync" : op.tagUser()));
                inputs.put("part_mib", String.valueOf(op.partMib() > 0 ? op.partMib() : opts.partMib));
                inputs.put("run_id", op.runId());
                op = save(op, Map.of("phase", ArchiveOp.PHASE_DISPATCHED, "dispatchSent", true,
                        "dispatchAttempts", op.dispatchAttempts() + 1,
                        "lastDispatchAtMs", now(),
                        "message", "已派发 workflow（run-name=" + runName + "）"));
                log.info("DISPATCH", "POST workflow_dispatch ref=" + opts.dispatchRef + " workflow=" + opts.workflow
                        + " target_sha=" + shortSha(op.targetSha()) + " source_ref=" + op.stagingRef()
                        + " archive_seq=" + op.seq() + " tag=" + tag + " part_mib=" + inputs.get("part_mib"));
                api.dispatch(opts.dispatchRef, inputs);
                log.info("DISPATCH", "workflow_dispatch 已接受（HTTP 2xx）；等待 run 出现（run-name=" + runName + "）");
            }
            // 等 run 出现（最多 15s 一轮，再交给外层循环/下次续跑）
            long findDeadline = Math.min(start + budgetMs, now() + Math.min(budgetMs, 15_000L));
            while (run == null) {
                if (now() > start + budgetMs) {
                    throw new ArchiveTimeoutException("等待 workflow run 出现超时（" + t() + "s）；state 已保存可续跑");
                }
                sleep(opts.pollMs);
                run = api.findRun(tag);
                if (run == null && now() > findDeadline) {
                    throw new ArchiveTransientException("已派发 workflow 但未查到 run（run-name=" + runName
                            + "）；state 已保存，下次续跑会复用/重试");
                }
            }
        }
        op = save(op, Map.of("phase", ArchiveOp.PHASE_WAITING_RELEASE, "githubRunId", run.id,
                "runUrl", run.htmlUrl == null ? "" : run.htmlUrl,
                "message", "workflow run 已找到（id=" + run.id + "），等待完成与 release"));
        log.info("WAIT_RELEASE", "找到 run id=" + run.id + " status=" + run.status + " conclusion=" + run.conclusion
                + " title=" + run.displayTitle);

        // ---- 2) 等 run 完成 + release 就绪 ----
        int releaseGraceAfterSuccess = 3;
        int graceLeft = -1;
        while (true) {
            if (now() > start + budgetMs) {
                throw new ArchiveTimeoutException("等待 workflow/release 超时（" + t() + "s）；state 已保存可续跑");
            }
            ArchiveApi.RunInfo cur;
            if (op.githubRunId() > 0) {
                cur = api.getRun(op.githubRunId());
            } else {
                cur = null;
            }
            if (cur == null) {
                cur = api.findRun(tag);
                if (cur != null) {
                    op = save(op, Map.of("githubRunId", cur.id, "runUrl", cur.htmlUrl == null ? "" : cur.htmlUrl));
                }
            }
            if (cur != null && cur.completed()) {
                if (!cur.success()) {
                    String conc = cur.conclusion == null ? "unknown" : cur.conclusion;
                    log.error("WAIT_RELEASE", "workflow run 失败: id=" + cur.id + " status=" + cur.status + " conclusion=" + conc);
                    return failWorkflowAndCleanup(op, repo, "workflow 运行失败（conclusion=" + conc + "，run id=" + cur.id + "）");
                }
                // run success → 查 release（给短暂宽限让 workflow 收尾上传附件）
                ArchiveApi.ReleaseInfo rel = api.getReleaseByTag(tag);
                String missing = releaseProblem(op, rel);
                if (missing == null) {
                    op = save(op, Map.of("phase", ArchiveOp.PHASE_RELEASE_READY,
                            "releaseId", rel.id, "releaseUrl", rel.htmlUrl == null ? "" : rel.htmlUrl,
                            "message", "release 已就绪（id=" + rel.id + "，tag=" + tag + "）"));
                    log.info("RELEASE_READY", "release 就绪 id=" + rel.id + " tag=" + tag + " url=" + rel.htmlUrl
                            + " assets=" + assetNames(rel));
                    break;
                }
                if (graceLeft < 0) {
                    graceLeft = releaseGraceAfterSuccess;
                }
                if (graceLeft-- <= 0) {
                    log.error("WAIT_RELEASE", "workflow run 成功但 release 未就绪/缺附件: " + missing);
                    return failWorkflowAndCleanup(op, repo, "workflow 成功但 " + missing + "（run id=" + cur.id + "）");
                }
                log.warn("WAIT_RELEASE", "run 已成功，release 尚未就绪（" + missing + "），稍后重试（剩余宽限 "
                        + Math.max(0, graceLeft) + " 次）");
            } else if (cur != null) {
                log.info("WAIT_RELEASE", "run id=" + cur.id + " 仍在进行: status=" + cur.status + " conclusion=" + cur.conclusion);
            }
            sleep(opts.pollMs);
        }
        return op;
    }

    private static String assetNames(ArchiveApi.ReleaseInfo rel) {
        List<String> names = new ArrayList<>();
        for (ArchiveApi.Asset a : rel.assets) {
            names.add(a.name);
        }
        return names.toString();
    }

    /** 校验 release 附件：至少一个 {@code <seq>-part-NNN.zip} 且含 {@code <seq>-SHA256SUMS.txt}；合格返回 null，否则问题描述。 */
    private static String releaseProblem(ArchiveOp op, ArchiveApi.ReleaseInfo rel) {
        if (rel == null) {
            return "release 不存在（tag=" + op.tagName() + "）";
        }
        boolean part = false;
        boolean sums = false;
        String prefix = ArchiveNaming.partPrefix(op.seq());
        String sumsName = ArchiveNaming.sumsName(op.seq());
        for (ArchiveApi.Asset a : rel.assets) {
            if (a.name == null) {
                continue;
            }
            if (a.name.startsWith(prefix) && a.name.endsWith(".zip")) {
                part = true;
            }
            if (sumsName.equals(a.name)) {
                sums = true;
            }
        }
        if (!part) {
            return "release 缺少分片附件（" + prefix + "*.zip）";
        }
        if (!sums) {
            return "release 缺少校验和附件（" + sumsName + "）";
        }
        return null;
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // FORCE_PUSHING / FINALIZING
    // ------------------------------------------------------------------

    private ArchiveOp forcePushAndFinalize(ArchiveOp op, Path repo) throws ArchiveException {
        String c = op.targetSha();
        String branch = op.branch() == null || op.branch().isBlank() ? resolveBranch(op, repo) : op.branch();
        String stagingRef = op.stagingRef();
        if (c == null) {
            throw new ArchiveException("force push 阶段缺少 targetSha");
        }
        op = save(op, Map.of("phase", ArchiveOp.PHASE_FORCE_PUSHING, "message", "强制推送 C 到 " + branch));
        log.info("FORCE_PUSH", "开始强制推送 C=" + shortSha(c) + " → refs/heads/" + branch);

        // 1) 先 ls-remote：远端已 == C → 跳过 push（重试幂等）。
        String remoteNow = lsRemoteRef(repo, "refs/heads/" + branch);
        if (!c.equals(remoteNow)) {
            git.net(repo, t(), null, null, "push", "--force", "origin", c + ":refs/heads/" + branch);
            String after = lsRemoteRef(repo, "refs/heads/" + branch);
            if (!c.equals(after)) {
                throw new ArchiveTransientException("force push 后远端分支 " + branch + " 未指向 C（当前 "
                        + shortSha(after) + "）；state 保留可重试");
            }
            log.info("FORCE_PUSH", "force push 成功：远端 " + branch + " → C=" + shortSha(c));
        } else {
            log.info("FORCE_PUSH", "远端分支 " + branch + " 已 == C，跳过重复 push（幂等）");
        }
        op = save(op, Map.of("phase", ArchiveOp.PHASE_FINALIZING, "remoteMainAfter", c,
                "message", "远端已指向 C，本地 reset --hard 并校验"));

        // 2) 本地 reset --hard C（目标存档被 active op 阻挡，不在运行中）。
        git.must(repo, t(), null, null, false, "reset", "--hard", c);
        // 3) 删 staging ref（best-effort；临时 ref；失败不影响主流程/下次清理）。
        if (stagingRef != null && !stagingRef.isBlank()) {
            ArchiveGit.Result del = git.netQuiet(repo, Math.min(t(), 30), "push", "origin", "--delete", stagingRef);
            log.info("FINALIZE", "删除 staging ref " + stagingRef + " → exit=" + del.exit);
        }
        // 4) 校验：HEAD==C、seq 文件==seq+1、工作区 clean。
        String headNow = revParse(repo, "HEAD");
        int seqNow = ArchiveRemote.readLocalSeq(repo);
        boolean clean = worktreeClean(repo);
        String problem = null;
        if (!c.equals(headNow)) {
            problem = "本地 HEAD 未指向 C（" + shortSha(headNow) + "）";
        } else if (seqNow != op.seq() + 1) {
            problem = "本地归档序号文件应为 " + (op.seq() + 1) + "，实际 " + seqNow;
        } else if (!clean) {
            problem = "reset 后工作区不干净";
        }
        if (problem != null) {
            String r = "归档提交已推送但本地校验失败：" + problem;
            fail(op, r, "远端 " + branch + " 已为 C；需人工检查本地存档");
            return save(op, Map.of("phase", ArchiveOp.PHASE_FAILED, "failureReason", r,
                    "message", r + "（远端 " + branch + " 已为 C；需人工检查本地存档）"));
        }
        ArchiveOp done = save(op, Map.of("phase", ArchiveOp.PHASE_COMPLETED,
                "localHeadAfter", c, "seqAfter", seqNow,
                "message", "归档重开完成：seq " + op.seq() + "→" + seqNow + "，单提交 C=" + shortSha(c)
                        + "；release tag=" + op.tagName()));
        log.info("COMPLETED", "ARCHIVE 完成: save=" + done.saveName() + " seq=" + done.seq() + "→" + seqNow
                + " C=" + shortSha(c) + " tag=" + done.tagName() + " release=" + done.releaseUrl());
        notifyOk("SaveSync 归档重开完成", done.saveName() + "：归档 seq=" + done.seq() + " 已发布，存档已重开为单提交。");
        return done;
    }

    // ==================================================================
    // ADOPT
    // ==================================================================

    private Outcome processAdopt(ArchiveOp op) throws ArchiveException {
        Path saveDir = Path.of(op.repoPath());
        Path gameDir = opts.gameDir;
        String branch = resolveBranch(op, saveDir);
        String remoteSha = op.remoteMainSha() != null ? op.remoteMainSha() : op.targetSha();
        int remoteSeq = op.remoteSeq();
        Path tmpRoot = ArchiveStore.tmpDir(gameDir);
        Path tmpPath = op.tmpPath() != null && !op.tmpPath().isBlank()
                ? Path.of(op.tmpPath()) : tmpRoot.resolve(HelperIpc.repoKey(saveDir) + "-" + op.runId());
        String origin = op.originUrl();
        if (origin == null || origin.isBlank()) {
            origin = originOf(saveDir);
        }
        String sub = op.subStage() == null || op.subStage().isBlank() ? "CLONING" : op.subStage();
        Path backupPath = op.backupPath() != null && !op.backupPath().isBlank() ? Path.of(op.backupPath()) : null;
        log.info("ADOPT", "开始采纳: save=" + op.saveName() + " subStage=" + sub + " remoteSeq=" + remoteSeq
                + " remoteMain=" + shortSha(remoteSha) + " branch=" + branch);

            if (ArchiveOp.PHASE_QUEUED.equals(op.phase())) {
                log.info("ADOPT_PRECHECK", "校验 helper/journal/session.lock: save=" + op.saveName());
                try {
                    classifyManaged(saveDir, origin);
                } catch (ArchiveException ex) {
                    cleanupTmp(tmpPath);
                    return fail(op, ex.getMessage());
                }
                try {
                ArchiveStore.checkNoActiveHelperOrJournal(gameDir, saveDir);
            } catch (ArchiveException ex) {
                return fail(op, ex.getMessage());
            }
            if (Files.exists(saveDir) && !sessionLockFree(saveDir)) {
                return fail(op, "预检失败：目标存档正被占用（session.lock 被锁定/当前世界）");
            }
            op = save(op, Map.of("phase", ArchiveOp.PHASE_PREPARING, "originUrl", origin, "branch", branch,
                    "tmpPath", tmpPath.toString(), "targetSha", remoteSha, "remoteMainSha", remoteSha,
                    "subStage", "CLONING", "message", "开始克隆远端归档"));
            sub = "CLONING";
        } else if (!ArchiveOp.PHASE_PREPARING.equals(op.phase()) && !ArchiveOp.PHASE_FINALIZING.equals(op.phase())
                && !ArchiveOp.PHASE_FORCE_PUSHING.equals(op.phase())) {
            return fail(op, "ADOPT 状态异常（phase=" + op.phase() + "）");
        }
        try {
            // ---- CLONING ----
            if ("CLONING".equals(sub)) {
                log.info("ADOPT_CLONE", "git clone --depth 1 --single-branch --branch " + branch + " → " + tmpPath);
                try {
                    if (Files.exists(tmpPath)) {
                        deleteTree(tmpPath);
                    }
                    Files.createDirectories(tmpRoot);
                    git.net(Path.of(".").toAbsolutePath().normalize(), t(), null, null, "clone", "--depth", "1",
                            "--single-branch", "--branch", branch, "--", origin, tmpPath.toString());
                } catch (IOException ex) {
                    throw new ArchiveException("创建临时目录失败: " + ex.getMessage(), ex);
                }
                adoptVerifyClone(op, tmpPath, remoteSha, remoteSeq);
                op = save(op, Map.of("subStage", "CLONED", "tmpPath", tmpPath.toString(), "originUrl", origin,
                        "message", "克隆完成并校验通过，准备备份旧存档"));
                sub = "CLONED";
                log.info("ADOPT_CLONE", "克隆校验通过: HEAD=" + shortSha(remoteSha) + " seq=" + remoteSeq + " 单 root");
            }
            // ---- CLONED → 备份旧存档 ----
            if ("CLONED".equals(sub)) {
                if (backupPath == null) {
                    backupPath = computeBackupPath(gameDir, op, saveDir);
                }
                op = save(op, Map.of("backupPath", backupPath.toString(), "subStage", "BACKING_UP",
                        "message", "备份旧存档到 " + backupPath));
                if (Files.exists(saveDir)) {
                    if (Files.exists(backupPath)) {
                        throw new ArchiveException("备份目标已存在，拒绝覆盖: " + backupPath);
                    }
                    Files.createDirectories(backupPath.getParent());
                    log.info("ADOPT_BACKUP", "旧存档整目录移动: " + saveDir + " → " + backupPath);
                    try {
                        Files.move(saveDir, backupPath, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException atomicEx) {
                        Files.move(saveDir, backupPath);
                    }
                } else {
                    log.info("ADOPT_BACKUP", "旧存档目录已不在原路径（上次已移动），继续: backup=" + backupPath);
                }
                op = save(op, Map.of("subStage", "BACKED_UP", "backupPath", backupPath.toString(),
                        "message", "旧存档已备份，准备换入远端归档"));
                sub = "BACKED_UP";
            }
            // ---- BACKED_UP → 换入 ----
            if ("BACKED_UP".equals(sub)) {
                if (Files.exists(tmpPath)) {
                    if (Files.exists(saveDir)) {
                        // 可能是上次已完成换入（崩溃在写 state 前）：若已是远端 C 则接受，否则报错回滚。
                        String h = gitHeadQuiet(saveDir);
                        if (!remoteSha.equals(h)) {
                            throw new ArchiveException("换入前目标路径已存在且不是远端归档（HEAD=" + shortSha(h) + "）");
                        }
                        log.info("ADOPT_SWAP", "目标路径已是远端归档（上次换入已完成），继续校验");
                    } else {
                        log.info("ADOPT_SWAP", "克隆目录换入原存档路径: " + tmpPath + " → " + saveDir);
                        try {
                            Files.move(tmpPath, saveDir, StandardCopyOption.ATOMIC_MOVE);
                        } catch (IOException atomicEx) {
                            Files.move(tmpPath, saveDir);
                        }
                    }
                } else if (!(Files.exists(saveDir) && remoteSha.equals(gitHeadQuiet(saveDir)))) {
                    throw new ArchiveException("临时克隆目录丢失且目标路径不是远端归档，无法换入");
                }
                op = save(op, Map.of("subStage", "SWAPPED", "message", "已换入远端归档，校验中"));
                sub = "SWAPPED";
            }
            // ---- SWAPPED → 校验 ----
            final ArchiveOp cur = op;
            try {
                String headNow = gitHeadQuiet(saveDir);
                int seqNow = ArchiveRemote.readLocalSeq(saveDir);
                ArchiveGit.Result cnt = git.run(saveDir, t(), null, null, false, "rev-list", "--count", "HEAD");
                int commits = 0;
                try {
                    commits = cnt.exit == 0 ? Integer.parseInt(cnt.out()) : -1;
                } catch (NumberFormatException ignored) {
                    commits = -1;
                }
                boolean clean = worktreeClean(saveDir);
                if (!remoteSha.equals(headNow)) {
                    throw new ArchiveException("采纳校验失败：HEAD=" + shortSha(headNow) + " ≠ 远端 " + shortSha(remoteSha));
                }
                if (seqNow != remoteSeq) {
                    throw new ArchiveException("采纳校验失败：seq=" + seqNow + " ≠ 远端 " + remoteSeq);
                }
                if (commits != 1) {
                    throw new ArchiveException("采纳校验失败：历史不是单 root 提交（commits=" + commits + "）");
                }
                if (!clean) {
                    throw new ArchiveException("采纳校验失败：工作区不干净");
                }
                if (Files.exists(tmpPath)) {
                    deleteTree(tmpPath);
                }
                ArchiveOp done = save(cur, Map.of("phase", ArchiveOp.PHASE_COMPLETED,
                        "localHeadAfter", remoteSha, "seqAfter", seqNow,
                        "message", "已采纳远端归档：seq=" + remoteSeq + "，单提交 " + shortSha(remoteSha)
                                + "；旧存档备份于 " + backupPath));
                log.info("COMPLETED", "ADOPT 完成: save=" + done.saveName() + " seq=" + remoteSeq + " HEAD="
                        + shortSha(remoteSha) + " backup=" + backupPath);
                notifyOk("SaveSync 归档已采纳", done.saveName() + "：已替换为远端归档 seq=" + remoteSeq
                        + "，旧存档已备份。");
                return Outcome.TERMINAL;
            } catch (ArchiveException verifyEx) {
                // 校验/换入失败 → 回滚旧存档（若已备份）。
                String rb = rollbackAdopt(saveDir, backupPath, tmpPath, op);
                return fail(cur, verifyEx.getMessage(), rb);
            }
        } catch (ArchiveTimeoutException | ArchiveTransientException ex) {
            throw ex; // 软失败：state 保留（subStage 已持久化），可续跑。
        } catch (ArchiveException ex) {
            if (backupPath != null && Files.exists(backupPath)) {
                String rb = rollbackAdopt(saveDir, backupPath, tmpPath, op);
                return fail(op, ex.getMessage(), rb);
            }
            cleanupTmp(tmpPath);
            return fail(op, ex.getMessage(), "旧存档未改动");
        } catch (IOException ex) {
            if (backupPath != null && Files.exists(backupPath)) {
                String rb = rollbackAdopt(saveDir, backupPath, tmpPath, op);
                return fail(op, "文件操作失败: " + ex.getMessage(), rb);
            }
            cleanupTmp(tmpPath);
            return fail(op, "文件操作失败: " + ex.getMessage(), "旧存档未改动");
        }
    }

    private void adoptVerifyClone(ArchiveOp op, Path tmp, String remoteSha, int remoteSeq) throws ArchiveException {
        if (!Files.isDirectory(tmp.resolve(".git"))) {
            throw new ArchiveException("克隆校验失败：临时目录不是 git 仓库");
        }
        String h = gitHeadQuiet(tmp);
        if (!remoteSha.equals(h)) {
            throw new ArchiveException("克隆校验失败：HEAD=" + shortSha(h) + " ≠ 远端 main " + shortSha(remoteSha)
                    + "（远端可能已变化，请重新检测）");
        }
        int seq = ArchiveRemote.readLocalSeq(tmp);
        if (seq != remoteSeq) {
            throw new ArchiveException("克隆校验失败：seq 文件=" + seq + " ≠ 远端 seq " + remoteSeq);
        }
        ArchiveGit.Result cnt = git.run(tmp, t(), null, null, false, "rev-list", "--count", "HEAD");
        if (cnt.exit != 0 || !"1".equals(cnt.out())) {
            throw new ArchiveException("克隆校验失败：不是单 root 提交（rev-list --count=" + cnt.out() + "）");
        }
        ArchiveGit.Result ls = git.run(tmp, t(), null, null, false, "ls-tree", "HEAD");
        if (ls.exit != 0 || ls.out().isEmpty()) {
            throw new ArchiveException("克隆校验失败：远端归档树为空");
        }
        if (!worktreeClean(tmp)) {
            throw new ArchiveException("克隆校验失败：克隆工作区不干净");
        }
    }

    private String gitHeadQuiet(Path repo) {
        try {
            ArchiveGit.Result r = git.run(repo, Math.min(t(), 30), null, null, false, "rev-parse", "--verify", "-q", "HEAD");
            return r.exit == 0 ? r.out() : null;
        } catch (ArchiveException ex) {
            return null;
        }
    }

    private Path computeBackupPath(Path gameDir, ArchiveOp op, Path saveDir) {
        Path root = ArchiveStore.backupsDir(gameDir);
        String base = op.saveName() + "-seq" + op.localSeqBefore();
        long ts = op.createdAtMs() > 0 ? op.createdAtMs() : now();
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()));
        Path p = root.resolve(base + "-" + stamp);
        int n = 2;
        while (Files.exists(p)) {
            p = root.resolve(base + "-" + stamp + "-" + n++);
        }
        return p;
    }

    /** 回滚 ADOPT：尽量把旧存档恢复到原路径；返回结果描述。 */
    private String rollbackAdopt(Path saveDir, Path backupPath, Path tmpPath, ArchiveOp op) {
        try {
            if (tmpPath != null && Files.exists(tmpPath)) {
                deleteTree(tmpPath);
            }
            if (saveDir != null && Files.exists(saveDir)) {
                // 当前路径是被换入但校验失败的新内容：移到临时 failed 目录（不直接删除以便诊断）。
                Path failed = (tmpPath != null ? tmpPath : saveDir.resolveSibling(saveDir.getFileName() + ".adopt-failed"))
                        .resolveSibling((tmpPath != null ? tmpPath.getFileName().toString() : saveDir.getFileName().toString()) + ".failed");
                try {
                    deleteTree(failed);
                    Files.move(saveDir, failed);
                } catch (IOException ex) {
                    deleteTree(saveDir);
                }
            }
            if (backupPath != null && Files.exists(backupPath)) {
                try {
                    Files.move(backupPath, saveDir, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicEx) {
                    Files.move(backupPath, saveDir);
                }
                log.warn("ADOPT_ROLLBACK", "已回滚旧存档: " + backupPath + " → " + saveDir);
                return "已回滚旧存档（备份移回原路径）";
            }
            return "未找到旧存档备份，无法回滚";
        } catch (IOException | RuntimeException ex) {
            log.error("ADOPT_ROLLBACK", "回滚失败: " + Log.sanitize(String.valueOf(ex.getMessage())));
            return "回滚失败（旧存档备份仍在 " + backupPath + "）: " + ex.getMessage();
        }
    }

    private void cleanupTmp(Path tmp) {
        if (tmp != null && Files.exists(tmp)) {
            deleteTree(tmp);
        }
    }

    private static void deleteTree(Path p) {
        if (p == null || !Files.exists(p)) {
            return;
        }
        try (java.util.stream.Stream<Path> s = Files.walk(p)) {
            List<Path> all = new ArrayList<>();
            s.forEach(all::add);
            for (int i = all.size() - 1; i >= 0; i--) {
                try {
                    // Windows 只读属性（某些 .git 对象/包文件）会阻止删除：先清只读再删。
                    try {
                        all.get(i).toFile().setWritable(true);
                    } catch (RuntimeException ignored) {
                        // 忽略。
                    }
                    Files.deleteIfExists(all.get(i));
                } catch (IOException ignored) {
                    // 逐个忽略。
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 忽略。
        }
    }
}
