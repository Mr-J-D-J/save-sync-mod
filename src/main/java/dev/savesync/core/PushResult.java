package dev.savesync.core;

import java.util.List;

/**
 * {@link SyncService#autoPush()} 的结果（CONTRACT §3.3）。不可变，消息已脱敏。
 *
 * <p>失败时 {@link #success} 为 false 且 {@link #pendingRemaining} 必须 &gt; 0（或按已知待推数），
 * 绝不假装成功；已创建的本地 commit 永久保留，等待 {@link SyncService#pushPending()} 补推。</p>
 */
public final class PushResult {
    /** 是否全部完成（errorCode==NONE && pendingRemaining==0）。 */
    public final boolean success;
    /** 无新提交且无待补推（本次没有 push 任何提交）时为 true。 */
    public final boolean noChanges;
    /** 本次先补推的遗留提交数。 */
    public final int pendingPushed;
    /** 本次新建 commit 数（不含补推）。 */
    public final int commitsCreated;
    /** 本次计划的新 commit 批次数（0 表示无新变化）。 */
    public final int batchesPlanned;
    /** 本次成功 push 的新批次数（不含遗留补推）。 */
    public final int batchesPushed;
    /** 结束时 origin/branch..HEAD 未推提交数；失败时 &gt;=1（除非确知为 0 且已成功）。 */
    public final int pendingRemaining;
    /** 结束时本地 HEAD（可 null）。 */
    public final String localHead;
    /** 结束时本地缓存的 origin/branch（可 null）。 */
    public final String remoteHead;
    /** 错误码；成功为 NONE。 */
    public final SyncErrorCode errorCode;
    /** 中文摘要（已脱敏）。 */
    public final String message;
    /** 警告列表（不可变，非 null）。 */
    public final List<String> warnings;
    /** 本次调用耗时（毫秒）。 */
    public final long elapsedMs;

    /**
     * 构造结果（包内使用）。
     *
     * @param success          是否成功
     * @param noChanges        是否无变化
     * @param pendingPushed    补推数
     * @param commitsCreated   新建提交数
     * @param batchesPlanned   计划批次数
     * @param batchesPushed    成功推送的新批次数
     * @param pendingRemaining 待推剩余数
     * @param localHead        本地 HEAD
     * @param remoteHead       远端 HEAD
     * @param errorCode        错误码
     * @param message          摘要
     * @param warnings         警告
     * @param elapsedMs        耗时
     */
    PushResult(boolean success, boolean noChanges, int pendingPushed, int commitsCreated, int batchesPlanned,
               int batchesPushed, int pendingRemaining, String localHead, String remoteHead,
               SyncErrorCode errorCode, String message, List<String> warnings, long elapsedMs) {
        this.success = success;
        this.noChanges = noChanges;
        this.pendingPushed = Math.max(0, pendingPushed);
        this.commitsCreated = Math.max(0, commitsCreated);
        this.batchesPlanned = Math.max(0, batchesPlanned);
        this.batchesPushed = Math.max(0, batchesPushed);
        this.pendingRemaining = Math.max(0, pendingRemaining);
        this.localHead = localHead;
        this.remoteHead = remoteHead;
        this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
        this.message = message == null ? "" : message;
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        this.elapsedMs = elapsedMs;
    }
}
