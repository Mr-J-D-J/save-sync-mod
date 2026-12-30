package dev.savesync.helper;

import dev.savesync.core.Log;
import dev.savesync.core.PushProgress;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * helper 侧 {@link PushJournal} 的内存状态 + {@link PushProgress} 实现（task-14）。
 *
 * <p>线程安全（{@code synchronized}）：core 的 {@link PushProgress} 回调在同步线程调用；取消 watcher / 主流程
 * 也会更新 phase。每次变更立即原子写 journal 文件（失败只记 WARN，不影响同步）。</p>
 *
 * <p>resume 语义：{@code resume=true} 时沿用旧 journal 的 {@code runId/planId/createdAt}，保留 sha 非空且未
 * CANCELLED 的批（PUSHED/COMMITTED），丢弃无 sha 的 PENDING 批（由本次正常 autoPush 重新规划/提交）；
 * 置 phase=ACTIVE。之后 core 补推旧 COMMITTED 提交时通过 {@code onBatchPushed(0, sha, ...)} 按 sha 标 PUSHED，
 * 新批次通过 onPlanned/onBatchCommitted/onBatchPushed 追加；已 PUSHED 的提交不会被重新推送。</p>
 */
final class JournalTracker implements PushProgress {
    private final Path file;
    private final Path repo;
    private final String branch;
    private final HelperLog log;
    private final String runId;
    private final String planId;
    private final long createdAt;
    private final List<PushJournal.Batch> batches = new ArrayList<>();
    private int plannedBatches;
    private long plannedBytes;
    private String phase = PushJournal.PHASE_ACTIVE;
    private String lastError;
    private boolean closed;

    /**
     * 构造：resume 时读旧 journal（缺失/损坏则等同 fresh）；fresh 时新建 runId。
     *
     * @param file   journal 文件
     * @param repo   仓库根
     * @param branch 分支
     * @param resume 是否续推
     * @param log    日志
     */
    JournalTracker(Path file, Path repo, String branch, boolean resume, HelperLog log) {
        this.file = file.toAbsolutePath().normalize();
        this.repo = repo;
        this.branch = branch == null ? "main" : branch;
        this.log = log;
        long now = System.currentTimeMillis();
        PushJournal.Plan old = resume ? PushJournal.read(this.file) : null;
        if (old != null) {
            this.runId = old.runId() == null || old.runId().isBlank() ? HelperIpc.newRequestId() : old.runId();
            this.planId = old.planId() == null || old.planId().isBlank() ? this.runId : old.planId();
            this.createdAt = old.createdAt() > 0 ? old.createdAt() : now;
            for (PushJournal.Batch b : old.batches()) {
                if (b.sha() != null && !b.sha().isBlank() && !PushJournal.BATCH_CANCELLED.equals(b.state())) {
                    boolean pushed = PushJournal.BATCH_PUSHED.equals(b.state());
                    batches.add(new PushJournal.Batch(b.index(), b.sha(), b.files(), b.bytes(),
                            pushed ? PushJournal.BATCH_PUSHED : PushJournal.BATCH_COMMITTED,
                            pushed ? b.pushedAtMs() : 0L));
                }
            }
            batches.sort(Comparator.comparingInt(PushJournal.Batch::index));
            this.plannedBatches = batches.size();
            this.plannedBytes = sumBytes(batches);
            this.phase = PushJournal.PHASE_ACTIVE;
            this.lastError = null;
            writeQuietly("resume");
            if (log != null) {
                log.info(null, "[JOURNAL] resume runId=" + runId + " keptBatches=" + batches.size()
                        + " pushed=" + countPushed() + " file=" + this.file);
            }
        } else {
            this.runId = HelperIpc.newRequestId();
            this.planId = this.runId;
            this.createdAt = now;
            this.plannedBatches = 0;
            this.plannedBytes = 0L;
            this.phase = PushJournal.PHASE_ACTIVE;
            writeQuietly("new");
            if (log != null) {
                log.info(null, "[JOURNAL] new runId=" + runId + " file=" + this.file);
            }
        }
    }

    /** 当前 phase。 */
    synchronized String phase() {
        return phase;
    }

    /** 当前快照。 */
    synchronized PushJournal.Plan snapshot() {
        return build(System.currentTimeMillis());
    }

    /** core 计划回调：本次计划的新批次数/字节（追加在 resume 保留批之后计数）。 */
    @Override
    public synchronized void onPlanned(int newBatches, long newBytes) {
        if (closed) {
            return;
        }
        this.plannedBatches = batches.size() + Math.max(0, newBatches);
        this.plannedBytes = sumBytes(batches) + Math.max(0L, newBytes);
        writeQuietly("planned");
    }

    /** core 批 commit 回调：upsert 批记录为 COMMITTED。 */
    @Override
    public synchronized void onBatchCommitted(int index, String sha, int files, long bytes) {
        if (closed || sha == null || sha.isBlank()) {
            return;
        }
        for (int i = 0; i < batches.size(); i++) {
            PushJournal.Batch b = batches.get(i);
            if (sha.equals(b.sha())) {
                if (!b.isPushed()) {
                    batches.set(i, new PushJournal.Batch(b.index(), sha, Math.max(files, b.files()),
                            Math.max(bytes, b.bytes()), PushJournal.BATCH_COMMITTED, 0L));
                }
                if (plannedBatches < batches.size()) {
                    plannedBatches = batches.size();
                }
                if (plannedBytes < sumBytes(batches)) {
                    plannedBytes = sumBytes(batches);
                }
                writeQuietly("committed");
                return;
            }
        }
        int nextIndex = batches.size() + 1;
        for (PushJournal.Batch b : batches) {
            nextIndex = Math.max(nextIndex, b.index() + 1);
        }
        batches.add(new PushJournal.Batch(nextIndex, sha, files, bytes, PushJournal.BATCH_COMMITTED, 0L));
        if (plannedBatches < batches.size()) {
            plannedBatches = batches.size();
        }
        if (plannedBytes < sumBytes(batches)) {
            plannedBytes = sumBytes(batches);
        }
        writeQuietly("committed");
    }

    /** core 批 push 成功回调：按 sha 标记 PUSHED（找不到则追加，用于补推旧提交/旧 journal 缺失）。 */
    @Override
    public synchronized void onBatchPushed(int index, String sha, int files, long bytes) {
        if (closed || sha == null || sha.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < batches.size(); i++) {
            PushJournal.Batch b = batches.get(i);
            if (sha.equals(b.sha())) {
                if (!b.isPushed()) {
                    batches.set(i, new PushJournal.Batch(b.index(), sha, b.files() > 0 ? b.files() : files,
                            b.bytes() > 0 ? b.bytes() : bytes, PushJournal.BATCH_PUSHED, now));
                }
                writeQuietly("pushed");
                return;
            }
        }
        int nextIndex = batches.size() + 1;
        for (PushJournal.Batch b : batches) {
            nextIndex = Math.max(nextIndex, b.index() + 1);
        }
        batches.add(new PushJournal.Batch(nextIndex, sha, files, bytes, PushJournal.BATCH_PUSHED, now));
        if (plannedBatches < batches.size()) {
            plannedBatches = batches.size();
        }
        if (plannedBytes < sumBytes(batches)) {
            plannedBytes = sumBytes(batches);
        }
        writeQuietly("pushed");
    }

    /** 置 phase=CANCEL_PENDING（收到取消请求时立即调用；不改变已推批）。 */
    synchronized void markCancelPending() {
        if (closed) {
            return;
        }
        if (PushJournal.PHASE_CANCELLED.equals(phase) || PushJournal.PHASE_COMPLETED.equals(phase)) {
            return;
        }
        this.phase = PushJournal.PHASE_CANCEL_PENDING;
        this.lastError = "取消请求已接收，等待确认完成";
        writeQuietly("cancelPending");
    }

    /** 成功完成：COMPLETED；pending/remaining 归零；已 PUSHED 计数。 */
    synchronized void complete() {
        if (closed) {
            return;
        }
        int pushed = 0;
        long pbytes = 0L;
        for (PushJournal.Batch b : batches) {
            if (b.isPushed()) {
                pushed++;
                pbytes += b.bytes();
            }
        }
        plannedBatches = Math.max(plannedBatches, Math.max(batches.size(), pushed));
        plannedBytes = Math.max(plannedBytes, Math.max(sumBytes(batches), pbytes));
        this.phase = PushJournal.PHASE_COMPLETED;
        this.lastError = null;
        writeQuietly("complete");
    }

    /** 非成功终态：phase ∈ {CANCELLED, TIMED_OUT, FAILED, INTERRUPTED, CANCEL_PENDING}；保留 pending 计数。 */
    synchronized void finishPhase(String newPhase, String error) {
        if (closed) {
            return;
        }
        this.phase = newPhase;
        this.lastError = error;
        writeQuietly("phase=" + newPhase);
    }

    /** 关闭（之后回调忽略；最后写一次当前状态）。 */
    synchronized void close() {
        if (closed) {
            return;
        }
        writeQuietly("close");
        closed = true;
    }

    /** 取消估算预算（毫秒）：基于当前 remainingBytes。 */
    synchronized long cancelBudgetMs() {
        return HelperTimeouts.cancelSeconds(build(System.currentTimeMillis()).remainingBytes()) * 1000L;
    }

    private int countPushed() {
        int n = 0;
        for (PushJournal.Batch b : batches) {
            if (b.isPushed()) {
                n++;
            }
        }
        return n;
    }

    private static long sumBytes(List<PushJournal.Batch> bs) {
        long s = 0L;
        for (PushJournal.Batch b : bs) {
            s += Math.max(0L, b.bytes());
        }
        return s;
    }

    private PushJournal.Plan build(long now) {
        int pushed = 0;
        long pbytes = 0L;
        long bsum = 0L;
        for (PushJournal.Batch b : batches) {
            bsum += Math.max(0L, b.bytes());
            if (b.isPushed()) {
                pushed++;
                pbytes += Math.max(0L, b.bytes());
            }
        }
        int plannedB = Math.max(plannedBatches, Math.max(batches.size(), pushed));
        long plannedBy = Math.max(plannedBytes, Math.max(bsum, pbytes));
        int pendingB = (PushJournal.PHASE_COMPLETED.equals(phase)) ? 0 : Math.max(0, plannedB - pushed);
        long remaining = (PushJournal.PHASE_COMPLETED.equals(phase)) ? 0L : Math.max(0L, plannedBy - pbytes);
        return new PushJournal.Plan(PushJournal.VERSION, HelperIpc.normalizeRepoPath(repo), branch, runId, planId,
                createdAt, now, phase, plannedB, plannedBy, plannedBy, pushed, pbytes, pendingB, remaining,
                List.copyOf(batches), lastError);
    }

    private void writeQuietly(String why) {
        try {
            PushJournal.write(file, build(System.currentTimeMillis()));
        } catch (IOException | RuntimeException ex) {
            if (log != null) {
                try {
                    log.warn(null, "[JOURNAL] 写 journal 失败（已忽略，" + why + "）: "
                            + ex.getClass().getSimpleName() + " - " + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 160));
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
        }
    }
}
