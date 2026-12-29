package dev.savesync.core;

/**
 * 一次启动同步（{@link SyncService#startSync(SyncOptions)}）实际执行的动作结果（CONTRACT §3.2）。
 *
 * <p>与 {@link SyncState} 分离：state 是“动作前判定出的状态”，outcome 是“本次做了什么/为什么没做”。</p>
 */
public enum SyncOutcome {
    /** 不需要动作（已最新且干净，或显式 KEEP_LOCAL 之外的无需操作场景）。 */
    NO_OP,
    /** BEHIND_CLEAN 已快进更新并对齐远端大文件。 */
    FAST_FORWARDED,
    /** BEHIND_DIRTY（或显式 HISTORY_MATCH）+ FORCE_MERGE：stash→reset→stash pop 成功。 */
    FORCE_MERGED,
    /** 显式 OVERWRITE_LOCAL：丢弃本地未提交改动并对齐远端。 */
    OVERWRITTEN_LOCAL,
    /** 策略为保留本地：未改任何文件（含 HISTORY_MATCH 默认、FORCE_MERGE 在无远端差异时的降级等）。 */
    KEPT_LOCAL,
    /** 需要用户选择（ASK/未 force 的脏状态）；未改任何文件。 */
    NEEDS_CONFIRM,
    /** AHEAD 的遗留提交已全部补推成功。 */
    AHEAD_PUSHED,
    /** AHEAD 的遗留提交未能全部推送；本地未动，pendingCommits &gt; 0。 */
    AHEAD_PENDING,
    /** 分叉：拒绝自动处理，未改任何文件。 */
    DIVERGED_REFUSED,
    /** 实际 origin 不在 allowlist / 不是受管仓：未执行任何 git 写操作。 */
    REFUSED_NOT_MANAGED,
    /** 目标属于公开/禁写仓库：拒绝 push/init/commit。 */
    REFUSED_PUSH_BLOCKED,
    /** worldActive 或 session.lock 被占用：未执行任何写操作。 */
    BLOCKED_WORLD_OPEN,
    /** 同存档已有同步操作正在执行：未执行。 */
    BUSY,
    /** 被 close()/interrupt 中止；调用方自行决定状态。 */
    CANCELLED,
    /** 其他错误；见 errorCode。 */
    ERROR;

    /**
     * 该结果是否允许进入世界（CONTRACT §4.3 汇总）。
     *
     * <p>true 仅当 outcome 属于
     * {NO_OP, FAST_FORWARDED, FORCE_MERGED, OVERWRITTEN_LOCAL, KEPT_LOCAL, AHEAD_PUSHED, AHEAD_PENDING}。</p>
     *
     * @return 允许打开世界返回 true
     */
    public boolean allowsEnterWorld() {
        return switch (this) {
            case NO_OP, FAST_FORWARDED, FORCE_MERGED, OVERWRITTEN_LOCAL, KEPT_LOCAL,
                 AHEAD_PUSHED, AHEAD_PENDING -> true;
            default -> false;
        };
    }
}
