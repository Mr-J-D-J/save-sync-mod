package dev.savesync.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 启动阶段状态判定与安全动作实现（CONTRACT §4.2/§4.3）。
 *
 * <p>本类只负责“读状态 → 分类”和三个原子动作：</p>
 * <ul>
 *   <li>{@link #evaluate(Collection)}：只读计算 {@code localHead/remoteHead/headTree/worktreeTree/
 *       largeDirty/dirty/behind/ahead/matchesHistory} 并按 CONTRACT 优先级给出 {@link SyncState}；
 *       不改工作区/真实 index/HEAD、不写 exclude；</li>
 *   <li>{@link #fastForward()}：{@code BEHIND_CLEAN} 的 {@code merge --ff-only} + {@code restoreLargeFiles(true)}；</li>
 *   <li>{@link #forceMerge(String)}：{@code BEHIND_DIRTY}/{@code HISTORY_MATCH} 显式 FORCE_MERGE 的
 *       {@code stash push --include-untracked → reset --hard → stash pop → restoreLargeFiles(false)}；
 *       冲突不丢 stash，返回 {@link SyncErrorCode#STASH_CONFLICT}；</li>
 *   <li>{@link #overwriteLocal()}：显式 OVERWRITE_LOCAL 的
 *       {@code reset --hard origin/branch → clean -fd → restoreLargeFiles(true)}。</li>
 * </ul>
 *
 * <p>调度/卫兵/结果组装在 {@link SyncService}；本类动作直接抛 {@link GitError}（forceMerge 以
 * {@link ForceMergeResult} 返回详细失败信息）。</p>
 */
public final class SyncEngine {
    /** Git 客户端。 */
    private final GitClient git;

    /** 大文件分片器。 */
    private final LargeFileChunker chunker;

    /** 同步分支。 */
    private final String branch;

    /**
     * 构造同步引擎。
     *
     * @param git     Git 客户端
     * @param chunker 大文件分片器
     * @param branch  同步分支
     */
    public SyncEngine(GitClient git, LargeFileChunker chunker, String branch) {
        this.git = git;
        this.chunker = chunker;
        this.branch = branch;
    }

    /**
     * 一次只读状态判定的结果快照（不可变）。
     */
    public static final class Snapshot {
        /** 判定状态；探测失败时为 ERROR。 */
        public final SyncState state;
        /** 错误码（正常为 NONE）。 */
        public final SyncErrorCode errorCode;
        /** 中文摘要（已脱敏）。 */
        public final String message;
        /** 本地 HEAD（可 null）。 */
        public final String localHead;
        /** 远端 origin/branch（可 null）。 */
        public final String remoteHead;
        /** HEAD^{tree}（可 null）。 */
        public final String headTree;
        /** 工作区 tree（可 null；ERROR 时可能为 null）。 */
        public final String worktreeTree;
        /** 工作区是否脏。 */
        public final boolean dirty;
        /** 是否落后。 */
        public final boolean behind;
        /** 是否领先。 */
        public final boolean ahead;
        /** 是否等于历史提交树（且 largeDirty 为空）。 */
        public final boolean matchesHistory;
        /** 脏大文件列表（不可变，非 null）。 */
        public final List<String> largeDirty;

        /**
         * 构造快照。
         *
         * @param state          状态
         * @param errorCode      错误码
         * @param message        摘要
         * @param localHead      本地 HEAD
         * @param remoteHead     远端 HEAD
         * @param headTree       HEAD 树
         * @param worktreeTree   工作区树
         * @param dirty          是否脏
         * @param behind         是否落后
         * @param ahead          是否领先
         * @param matchesHistory 是否历史匹配
         * @param largeDirty     脏大文件
         */
        Snapshot(SyncState state, SyncErrorCode errorCode, String message, String localHead, String remoteHead,
                 String headTree, String worktreeTree, boolean dirty, boolean behind, boolean ahead,
                 boolean matchesHistory, List<String> largeDirty) {
            this.state = state;
            this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
            this.message = message == null ? "" : message;
            this.localHead = localHead;
            this.remoteHead = remoteHead;
            this.headTree = headTree;
            this.worktreeTree = worktreeTree;
            this.dirty = dirty;
            this.behind = behind;
            this.ahead = ahead;
            this.matchesHistory = matchesHistory;
            this.largeDirty = largeDirty == null ? List.of() : List.copyOf(largeDirty);
        }
    }

    /**
     * FORCE_MERGE 的执行结果（不抛冲突异常，便于调用方填充 stash 信息）。
     */
    public static final class ForceMergeResult {
        /** 是否完全成功（stash→reset→pop→restore 全部完成）。 */
        public final boolean success;
        /** 是否创建了 stash（成功 pop 后仍为 true；冲突时 stash 保留）。 */
        public final boolean stashCreated;
        /** 创建 stash 时使用的消息（未创建则为 null）。 */
        public final String stashMessage;
        /** 错误码；成功为 NONE。 */
        public final SyncErrorCode errorCode;
        /** 中文错误/说明（已脱敏；成功为 null）。 */
        public final String message;

        /**
         * 构造结果。
         *
         * @param success      是否成功
         * @param stashCreated 是否创建 stash
         * @param stashMessage stash 消息
         * @param errorCode    错误码
         * @param message      消息
         */
        ForceMergeResult(boolean success, boolean stashCreated, String stashMessage,
                         SyncErrorCode errorCode, String message) {
            this.success = success;
            this.stashCreated = stashCreated;
            this.stashMessage = stashMessage;
            this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
            this.message = message;
        }
    }

    /**
     * 只读评估当前状态（CONTRACT §4.2）。
     *
     * <p>顺序：检查 HEAD → 读 localHead/remoteHead/headTree → 计算 worktreeTree（临时 index）→
     * largeDirty → dirty/behind/ahead/matchesHistory → 分类。不恢复大文件、不写 exclude、不 untrack。</p>
     *
     * @param trackedExcluded 当前已跟踪但按受管规则应排除的路径（从临时 index 中移除；只影响 worktreeTree）
     * @return 状态快照；HEAD 缺失/远端分支缺失/本地 git 失败时为 ERROR
     */
    public Snapshot evaluate(Collection<String> trackedExcluded) {
        try {
            if (!git.hasHead()) {
                return new Snapshot(SyncState.ERROR, SyncErrorCode.UNBORN_HEAD,
                        "仓库尚无任何提交（UNBORN）；请先运行 initManagedSave() 建基线", null, null, null, null,
                        false, false, false, false, List.of());
            }
            String localHead = git.revParse("HEAD");
            String remoteHead = git.tryRevParse("origin/" + branch);
            String headTree = git.revParse("HEAD^{tree}");
            if (remoteHead == null) {
                return new Snapshot(SyncState.ERROR, SyncErrorCode.FETCH_FAILED,
                        "尚未 fetch 或远端无分支 origin/" + branch + "；请先运行 startSync（会 fetch）",
                        localHead, null, headTree, null, false, false, false, false, List.of());
            }
            String worktreeTree = computeWorktreeTree(trackedExcluded);
            List<String> largeDirty = chunker.findDirtyLargeFiles();
            boolean dirty = !worktreeTree.equals(headTree) || !largeDirty.isEmpty();
            boolean behind = false;
            boolean ahead = false;
            if (!localHead.equals(remoteHead)) {
                behind = git.isAncestor(localHead, remoteHead);
                if (!behind) {
                    ahead = git.isAncestor(remoteHead, localHead);
                }
            }
            Set<String> history = git.localHistoryTrees();
            boolean matchesHistory = history.contains(worktreeTree) && largeDirty.isEmpty();
            SyncState state = classify(localHead, remoteHead, dirty, behind, ahead, matchesHistory);
            String message = stateMessage(state, dirty, largeDirty);
            return new Snapshot(state, SyncErrorCode.NONE, message, localHead, remoteHead, headTree, worktreeTree,
                    dirty, behind, ahead, matchesHistory, largeDirty);
        } catch (GitError ex) {
            return new Snapshot(SyncState.ERROR, ex.code == SyncErrorCode.NONE ? SyncErrorCode.GIT_FAILED : ex.code,
                    "状态判定失败: " + ex.getMessage(), null, null, null, null, false, false, false, false, List.of());
        }
    }

    /**
     * 纯分类函数（CONTRACT §4.2 优先级）：{@code local==remote} 优先；{@code ahead} 先于 dirty 细分；
     * {@code HISTORY_MATCH} 优先于 {@code BEHIND_DIRTY}。
     *
     * @param localHead      本地 HEAD
     * @param remoteHead     远端 HEAD
     * @param dirty          是否脏
     * @param behind         是否落后
     * @param ahead          是否领先
     * @param matchesHistory 是否历史匹配
     * @return 状态
     */
    public static SyncState classify(String localHead, String remoteHead, boolean dirty,
                                     boolean behind, boolean ahead, boolean matchesHistory) {
        if (localHead != null && localHead.equals(remoteHead)) {
            return dirty ? SyncState.UP_TO_DATE_DIRTY : SyncState.UP_TO_DATE_CLEAN;
        }
        if (behind) {
            if (!dirty) {
                return SyncState.BEHIND_CLEAN;
            }
            return matchesHistory ? SyncState.HISTORY_MATCH : SyncState.BEHIND_DIRTY;
        }
        if (ahead) {
            return SyncState.AHEAD;
        }
        return SyncState.DIVERGED;
    }

    /**
     * 生成状态的中文摘要。
     *
     * @param state       状态
     * @param dirty       是否脏
     * @param largeDirty  脏大文件
     * @return 中文摘要
     */
    public static String stateMessage(SyncState state, boolean dirty, List<String> largeDirty) {
        int n = largeDirty == null ? 0 : largeDirty.size();
        String tail = n > 0 ? "（另有 " + n + " 个本地大文件与 manifest 不一致，未合并）" : "";
        return switch (state) {
            case UP_TO_DATE_CLEAN -> "已是最新且工作区干净";
            case UP_TO_DATE_DIRTY -> "本地与远端同一提交，但工作区有未提交改动" + tail;
            case BEHIND_CLEAN -> "本地落后远端且工作区干净，可安全快进更新";
            case BEHIND_DIRTY -> "本地落后远端且工作区有未提交改动" + tail;
            case HISTORY_MATCH -> "工作区恰好等于本地历史中某个旧提交的树，且本地落后远端" + tail;
            case AHEAD -> "本地领先远端（有未推送提交）" + (dirty ? "，且工作区有未提交改动" : "");
            case DIVERGED -> "本地与远端已分叉（各自有新提交）";
            case ERROR -> "同步状态探测失败";
            default -> state.label();
        };
    }

    /**
     * 计算工作区 tree（把已跟踪但应排除的路径从临时 index 中移除）。
     *
     * @param trackedExcluded 应排除路径
     * @return 工作区 tree hash
     */
    public String computeWorktreeTree(Collection<String> trackedExcluded) {
        if (trackedExcluded == null || trackedExcluded.isEmpty()) {
            return git.computeWorktreeTree();
        }
        Set<String> set = new HashSet<>(trackedExcluded);
        return git.computeWorktreeTree(set::contains);
    }

    /**
     * BEHIND_CLEAN 的更新动作：{@code merge --ff-only origin/<branch>} → {@code restoreLargeFiles(true)}。
     *
     * @throws GitError 合并或还原失败时
     */
    public void fastForward() {
        Log.log("ACTION", "BEHIND_CLEAN：执行 git merge --ff-only origin/" + branch);
        git.run(List.of("merge", "--ff-only", "origin/" + branch));
        // 更新后远端 manifest 可能变化；干净快进后按新 manifest 覆盖还原大文件。
        chunker.restoreLargeFiles(true);
    }

    /**
     * 显式 OVERWRITE_LOCAL：{@code reset --hard origin/<branch>} → {@code clean -fd}（不带 -x，保留 ignored）
     * → {@code restoreLargeFiles(true)}。
     *
     * @throws GitError 任一步失败时（如实报告；不回滚）
     */
    public void overwriteLocal() {
        Log.log("ACTION", "OVERWRITE_LOCAL：git reset --hard origin/" + branch + " → git clean -fd → restoreLargeFiles(true)");
        git.run(List.of("reset", "--hard", "origin/" + branch));
        GitResult clean = git.run(List.of("clean", "-fd"), false, false, null, 300, null);
        if (clean.exitCode != 0) {
            throw new GitError(SyncErrorCode.GIT_FAILED, "git clean -fd 失败: " + clean.redactedCombined());
        }
        chunker.restoreLargeFiles(true);
    }

    /**
     * 显式 FORCE_MERGE：{@code stash push --include-untracked -m <msg>} → {@code reset --hard origin/<branch>}
     * → {@code stash pop}（冲突保留 stash）→ {@code restoreLargeFiles(false)}。
     *
     * <p>冲突时绝不 {@code stash drop/clear}；stash 留在 {@code stash@{0}}，供用户手动恢复。</p>
     *
     * @param stashMessage stash 消息（如 {@code save-sync-auto-stash-<UTC>}）
     * @return 详细结果（成功/失败、stash 是否创建/保留）
     */
    public ForceMergeResult forceMerge(String stashMessage) {
        String msg = stashMessage == null ? "save-sync-auto-stash-" + Log.utcStamp() : stashMessage;
        String beforeRef;
        try {
            beforeRef = git.tryRevParse("refs/stash");
        } catch (RuntimeException ex) {
            beforeRef = null;
        }
        Log.log("ACTION", "FORCE_MERGE：git stash push --include-untracked → reset --hard origin/" + branch + " → stash pop");
        GitResult stash = git.run(List.of("stash", "push", "--include-untracked", "-m", msg),
                false, false, null, 300, null);
        if (stash.exitCode != 0) {
            return new ForceMergeResult(false, false, null, SyncErrorCode.STASH_FAILED,
                    "git stash 失败（未执行 reset，本地改动仍在工作区）:\n" + stash.redactedCombined());
        }
        String combined = stash.combined();
        boolean noLocalChanges = combined.contains("No local changes to save");
        String afterRef = null;
        try {
            afterRef = git.tryRevParse("refs/stash");
        } catch (RuntimeException ignored) {
            // 仅用于判断是否创建了 stash。
        }
        boolean hasStash = !noLocalChanges || (afterRef != null && !afterRef.equals(beforeRef));
        Log.log("FORCE_MERGE", "stash " + (hasStash ? "created: " + msg : "not needed (no tracked/untracked local changes)"));

        GitResult reset = git.run(List.of("reset", "--hard", "origin/" + branch), false, false, null, 300, null);
        if (reset.exitCode != 0) {
            String detail = "git reset --hard origin/" + branch + " 失败"
                    + (hasStash ? "；本地改动保留在 git stash（" + msg + "）中，请手动处理" : "")
                    + ":\n" + reset.redactedCombined();
            return new ForceMergeResult(false, hasStash, hasStash ? msg : null, SyncErrorCode.GIT_FAILED, detail);
        }

        if (hasStash) {
            GitResult pop = git.run(List.of("stash", "pop"), false, false, null, 300, null);
            if (pop.exitCode != 0) {
                String detail = "强制更新合并出现冲突：本地改动已保留在 git stash（stash@{0}，消息 " + msg
                        + "），请手动处理（如 git stash list / git stash show -p stash@{0}）后再继续；"
                        + "工作区当前停留在 git stash pop 的冲突状态，未自动提交/推送。\n" + pop.redactedCombined();
                return new ForceMergeResult(false, true, msg, SyncErrorCode.STASH_CONFLICT, detail);
            }
        }

        try {
            // 更新后只补缺失大文件；本地已修改的大文件保留（largeDirty 仍可能为 true，由服务端 warning 说明）。
            chunker.restoreLargeFiles(false);
        } catch (GitError ex) {
            return new ForceMergeResult(false, hasStash, hasStash ? msg : null,
                    ex.code == SyncErrorCode.NONE ? SyncErrorCode.RESTORE_FAILED : ex.code,
                    "reset/pop 已完成，但还原缺失大文件失败: " + ex.getMessage());
        }
        return new ForceMergeResult(true, hasStash, hasStash ? msg : null, SyncErrorCode.NONE, null);
    }

    /**
     * 返回一个空的大文件脏列表引用（避免调用方 null 判断）。
     *
     * @return 空列表
     */
    static List<String> emptyLargeDirty() {
        return new ArrayList<>();
    }
}
