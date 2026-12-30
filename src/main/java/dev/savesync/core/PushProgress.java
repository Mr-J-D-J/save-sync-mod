package dev.savesync.core;

/**
 * {@link PushBatcher}/{@link SyncService#autoPush(PushProgress)} 的分批推送进度观察钩子（task-14）。
 *
 * <p>用于 helper 在 partial push（超时/取消/失败）时把“哪些批次已 commit、哪些已 push 成功”持久化到
 * {@code push-journal.json}。所有回调在同步执行线程内<b>同步</b>调用；实现必须快速、线程安全、不得抛异常
 * （抛出的 {@link RuntimeException} 会被 core 捕获并忽略，不影响同步/结果）。</p>
 *
 * <p>调用次序：{@link #onPlanned}（计划出 N 个新批次后，一次）→ 每批 commit 后 {@link #onBatchCommitted}
 * → 该批 push 成功后 {@link #onBatchPushed}。补推遗留提交（{@code origin/main..HEAD}）只触发
 * {@code onBatchPushed(0, sha, 0, 0)}（{@code index<=0} 表示非本次计划的新批，调用方可按 sha 匹配已有批次）。
 * 无变化/仅补推时可能不触发 {@code onPlanned}。</p>
 */
public interface PushProgress {
    /**
     * 本次计划的新批次数与字节数（已按批次规则分组）。
     *
     * @param plannedBatches 新批次数（含空初始/兜底单批）
     * @param plannedBytes   这些批次对应的工作区文件字节总和（删除/空提交计 0）
     */
    default void onPlanned(int plannedBatches, long plannedBytes) {
    }

    /**
     * 某批已创建本地提交（push 尚未成功）。
     *
     * @param index 批次序号（1-based；≤0 表示补推遗留提交/未知）
     * @param sha   该批 commit SHA
     * @param files 批内文件数
     * @param bytes 批内文件字节数
     */
    default void onBatchCommitted(int index, String sha, int files, long bytes) {
    }

    /**
     * 某批已成功 push 到远端（或补推的遗留提交已成功推送）。
     *
     * @param index 批次序号（1-based；0 表示补推遗留提交）
     * @param sha   已推送的 commit SHA
     * @param files 批内文件数
     * @param bytes 批内文件字节数
     */
    default void onBatchPushed(int index, String sha, int files, long bytes) {
    }
}
