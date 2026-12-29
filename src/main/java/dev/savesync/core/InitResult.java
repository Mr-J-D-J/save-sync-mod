package dev.savesync.core;

import java.util.List;

/**
 * {@link SyncService#initManagedSave()} 的结果（CONTRACT §3.3）。不可变，消息已脱敏。
 *
 * <p>init 只处理“已有 .git 且受管可写”的仓库：UNBORN 首次建基线并推送；
 * 已有 HEAD 只做排除/误跟踪卫生，不自动 commit/push。无 .git 一律 NOT_A_REPOSITORY。</p>
 */
public final class InitResult {
    /** 是否成功（无错误）。 */
    public final boolean success;
    /** 已有 HEAD：本次只做 exclude/untrack 卫生，未自动 commit/push。 */
    public final boolean alreadyInitialized;
    /** 本次新建 commit 数。 */
    public final int commitsCreated;
    /** 本次成功推送的 commit 数。 */
    public final int commitsPushed;
    /** 结束时本地领先远端的未推提交数。 */
    public final int pendingRemaining;
    /** 中文摘要（已脱敏）。 */
    public final String message;
    /** 警告列表（不可变，非 null）。 */
    public final List<String> warnings;
    /** 错误码；成功为 NONE。 */
    public final SyncErrorCode errorCode;
    /** 本次调用耗时（毫秒）。 */
    public final long elapsedMs;

    /**
     * 构造结果（包内使用）。
     *
     * @param success            是否成功
     * @param alreadyInitialized 是否已有 HEAD
     * @param commitsCreated     新建提交数
     * @param commitsPushed      推送提交数
     * @param pendingRemaining   未推提交数
     * @param message            摘要
     * @param warnings           警告
     * @param errorCode          错误码
     * @param elapsedMs          耗时
     */
    InitResult(boolean success, boolean alreadyInitialized, int commitsCreated, int commitsPushed,
               int pendingRemaining, String message, List<String> warnings, SyncErrorCode errorCode,
               long elapsedMs) {
        this.success = success;
        this.alreadyInitialized = alreadyInitialized;
        this.commitsCreated = Math.max(0, commitsCreated);
        this.commitsPushed = Math.max(0, commitsPushed);
        this.pendingRemaining = Math.max(0, pendingRemaining);
        this.message = message == null ? "" : message;
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
        this.elapsedMs = elapsedMs;
    }
}
