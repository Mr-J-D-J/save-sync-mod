package dev.savesync.core;

import java.util.List;

/**
 * 一次 {@link SyncService#startSync(SyncOptions)} 的结果（CONTRACT §3.3）。不可变。
 *
 * <p>{@link #state} 是<b>动作前</b>判定出的状态；{@link #outcome} 是实际动作/拒绝原因。
 * 动作完成后的最新状态请再调用 {@link SyncService#status()}。
 * 所有消息已脱敏；{@link #warnings} 与 {@link #largeDirty} 永不为 null。</p>
 */
public final class SyncResult {
    /** 动作前判定状态。 */
    public final SyncState state;
    /** 实际动作/结果。 */
    public final SyncOutcome outcome;
    /** 错误码；NONE 表示无错误。 */
    public final SyncErrorCode errorCode;
    /** 中文摘要（已脱敏）。 */
    public final String message;
    /** 警告列表（不可变，非 null）。 */
    public final List<String> warnings;
    /** 实际 origin 是否受管。 */
    public final boolean managed;
    /** 实际 origin 是否被禁写。 */
    public final boolean pushBlocked;
    /** 动作前工作区是否脏。 */
    public final boolean dirty;
    /** 动作前脏大文件列表（不可变，非 null）。 */
    public final List<String> largeDirty;
    /** 动作前本地 HEAD（可 null）。 */
    public final String localHead;
    /** 动作前远端 HEAD（可 null）。 */
    public final String remoteHead;
    /** 动作前 HEAD^{tree}（可 null）。 */
    public final String headTree;
    /** 动作前工作区 tree（可 null）。 */
    public final String worktreeTree;
    /** 动作前是否落后。 */
    public final boolean behind;
    /** 动作前是否领先。 */
    public final boolean ahead;
    /** 动作前是否等于历史提交树。 */
    public final boolean matchesHistory;
    /** FORCE_MERGE 是否创建了 stash（即使随后成功 pop，也为 true；冲突时 stash 保留）。 */
    public final boolean stashCreated;
    /** 创建 stash 时使用的消息（不是 token；可 null）。 */
    public final String stashMessage;
    /** 操作结束时 origin/branch..HEAD 未推提交数（未知/未联网=0）。 */
    public final int pendingCommits;
    /** 是否允许进入世界（按 outcome 汇总，见 {@link SyncOutcome#allowsEnterWorld()}）。 */
    public final boolean enterWorldAllowed;
    /** 本次调用耗时（毫秒）。 */
    public final long elapsedMs;

    /**
     * 构造结果（包内使用）。
     *
     * @param state            动作前状态
     * @param outcome          实际结果
     * @param errorCode        错误码
     * @param message          中文摘要
     * @param warnings         警告
     * @param managed          是否受管
     * @param pushBlocked      是否禁写
     * @param dirty            动作前是否脏
     * @param largeDirty       动作前脏大文件
     * @param localHead        本地 HEAD
     * @param remoteHead       远端 HEAD
     * @param headTree         HEAD 树
     * @param worktreeTree     工作区树
     * @param behind           是否落后
     * @param ahead            是否领先
     * @param matchesHistory   是否等于历史树
     * @param stashCreated     是否创建 stash
     * @param stashMessage     stash 消息
     * @param pendingCommits   未推提交数
     * @param enterWorldAllowed 是否允许进入世界
     * @param elapsedMs        耗时
     */
    SyncResult(SyncState state, SyncOutcome outcome, SyncErrorCode errorCode, String message,
               List<String> warnings, boolean managed, boolean pushBlocked, boolean dirty, List<String> largeDirty,
               String localHead, String remoteHead, String headTree, String worktreeTree, boolean behind,
               boolean ahead, boolean matchesHistory, boolean stashCreated, String stashMessage,
               int pendingCommits, boolean enterWorldAllowed, long elapsedMs) {
        this.state = state == null ? SyncState.ERROR : state;
        this.outcome = outcome == null ? SyncOutcome.ERROR : outcome;
        this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
        this.message = message == null ? "" : message;
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        this.managed = managed;
        this.pushBlocked = pushBlocked;
        this.dirty = dirty;
        this.largeDirty = largeDirty == null ? List.of() : List.copyOf(largeDirty);
        this.localHead = localHead;
        this.remoteHead = remoteHead;
        this.headTree = headTree;
        this.worktreeTree = worktreeTree;
        this.behind = behind;
        this.ahead = ahead;
        this.matchesHistory = matchesHistory;
        this.stashCreated = stashCreated;
        this.stashMessage = stashMessage;
        this.pendingCommits = Math.max(0, pendingCommits);
        this.enterWorldAllowed = enterWorldAllowed;
        this.elapsedMs = elapsedMs;
    }

    /**
     * 是否需要用户确认（outcome == NEEDS_CONFIRM）。
     *
     * @return 需要确认返回 true
     */
    public boolean needsConfirmation() {
        return outcome == SyncOutcome.NEEDS_CONFIRM;
    }

    /**
     * 本次操作是否“无错误/无拒绝”的完成（NEEDS_CONFIRM/KEPT_LOCAL 等安全结果视为 ok；ERROR/
     * DIVERGED_REFUSED/STASH_CONFLICT/REFUSED_* / BLOCKED_* / BUSY / CANCELLED 为 false）。
     *
     * @return 无错误完成返回 true
     */
    public boolean ok() {
        return switch (outcome) {
            case ERROR, DIVERGED_REFUSED, REFUSED_NOT_MANAGED, REFUSED_PUSH_BLOCKED,
                 BLOCKED_WORLD_OPEN, BUSY, CANCELLED -> false;
            default -> true;
        };
    }
}
