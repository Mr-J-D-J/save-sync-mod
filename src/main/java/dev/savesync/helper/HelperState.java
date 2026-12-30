package dev.savesync.helper;

import dev.savesync.core.Log;
import dev.savesync.core.PushResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * helper 侧状态机 + 原子 state/ack 写入 + 心跳（供 {@link PushHelperMain}、取消 watcher 使用）。
 *
 * <p>所有状态切换都在同一把锁内完成并立即原子落盘（{@link HelperIpc#writeState}）；心跳线程每
 * {@link HelperIpc#HEARTBEAT_INTERVAL_MS} 毫秒刷新一次 {@code updatedAtMs}（仅非终态）。终态写入后心跳停止。</p>
 *
 * <p>取消请求的处理分两类：</p>
 * <ul>
 *   <li>{@code WAITING_FOR_GAME_EXIT} 阶段收到取消 → 本类内直接终态 {@code CANCELLED} + 回执 {@code CANCELLED}，
 *       返回 {@link CancelOutcome#WAIT_CANCELLED}，主流程被中断后不会执行 autoPush；</li>
 *   <li>已进入 {@code GAME_EXITED/SYNC_BEGIN/PUSHING} → 记录 {@code cancelRequested=true} 并落盘，返回
 *       {@link CancelOutcome#RUNNING_CANCEL}，由 watcher 调 {@code SyncService.cancelRunning()}；最终由主流程
 *       根据 autoPush 结果写终态与 ack（{@code ALREADY_DONE/CANCELLED/CANCEL_FAILED}）。</li>
 * </ul>
 */
final class HelperState implements AutoCloseable {
    /** watcher 处理一条 control 取消请求的结果。 */
    enum CancelOutcome {
        /** 处于等待游戏退出阶段：已直接置 CANCELLED 终态并写 ack；watcher 应中断主线程等待。 */
        WAIT_CANCELLED,
        /** 同步已开始/进行中：已记录 cancelRequested 并落盘；watcher 应调用 cancelRunning 并等待主流程收尾。 */
        RUNNING_CANCEL,
        /** 请求到达时已是终态：已写 ack=ALREADY_DONE，无需取消。 */
        ALREADY_DONE,
        /** 已关闭/无法处理。 */
        IGNORED
    }

    private final Path stateDir;
    private final String key;
    private final HelperLog log;
    private final long helperPid;
    private final long gamePid;
    private final long startedAtMs;
    private final long helperStartInstantMs;
    private final String repoPath;
    private final String repoName;
    private final Object lock = new Object();

    private String phase;
    private String message;
    private boolean finalPhase;
    private boolean cancelRequested;
    private boolean cancelConfirmed;
    private String pendingRequestId;
    private int commitsCreated;
    private int batchesPlanned;
    private int batchesPushed;
    private int pendingPushed;
    private int pendingRemaining;
    private String errorCode = "NONE";
    private String localHead;
    private String remoteHead;
    private boolean closed;
    private Thread heartbeat;

    /**
     * 初始化并立即写首帧 state（等待阶段）；删除旧 ack（避免上一会话回执被误读）；启动心跳线程。
     *
     * @param stateDir  state 目录
     * @param key       repoKey
     * @param repo      仓库路径（用于 repoPath/repoName）
     * @param gamePid   游戏进程 PID
     * @param log       日志
     * @param phase     初始 phase（通常 WAITING_FOR_GAME_EXIT）
     * @param message   初始消息
     * @throws IOException state 写入失败
     */
    HelperState(Path stateDir, String key, Path repo, long gamePid, HelperLog log, String phase, String message)
            throws IOException {
        this.stateDir = stateDir.toAbsolutePath().normalize();
        this.key = key;
        this.log = log;
        this.helperPid = ProcessHandle.current().pid();
        this.gamePid = gamePid;
        this.startedAtMs = System.currentTimeMillis();
        this.helperStartInstantMs = ProcessHandle.current().info().startInstant()
                .map(java.time.Instant::toEpochMilli).orElse(0L);
        this.repoPath = HelperIpc.normalizeRepoPath(repo);
        Path fn = Path.of(this.repoPath).getFileName();
        this.repoName = fn == null ? "" : fn.toString();
        this.phase = phase;
        this.message = message == null ? "" : message;
        Files.createDirectories(this.stateDir);
        try {
            Files.deleteIfExists(HelperIpc.ackFile(this.stateDir, key));
        } catch (IOException ignored) {
            // 旧 ack 清理失败不阻塞：本会话新 ack 会覆盖。
        }
        // 首帧失败直接抛出（调用方按配置/IO 错误处理）。
        HelperIpc.writeState(this.stateDir, key, snapshotLocked(System.currentTimeMillis()));
        this.heartbeat = new Thread(this::heartbeatLoop, "savesync-helper-heartbeat");
        this.heartbeat.setDaemon(true);
        this.heartbeat.start();
    }

    /** 当前 phase。 */
    String phase() {
        synchronized (lock) {
            return phase;
        }
    }

    /** helper 启动时刻（epoch ms；用于忽略旧会话残留的 control 请求）。 */
    long startedAtMs() {
        return startedAtMs;
    }

    /** 是否终态。 */
    boolean isFinal() {
        synchronized (lock) {
            return finalPhase;
        }
    }

    /** 是否已收到取消请求。 */
    boolean isCancelRequested() {
        synchronized (lock) {
            return cancelRequested;
        }
    }

    /** 待回执的取消 requestId（无则 null）。 */
    String pendingRequestId() {
        synchronized (lock) {
            return pendingRequestId;
        }
    }

    /** cancelRunning 是否确认成功（watcher 记录）。 */
    boolean cancelConfirmed() {
        synchronized (lock) {
            return cancelConfirmed;
        }
    }

    /** 记录 cancelRunning 的结果。 */
    void noteCancelConfirmed(boolean confirmed) {
        synchronized (lock) {
            if (confirmed) {
                this.cancelConfirmed = true;
            }
        }
    }

    /** 当前快照（测试/诊断用）。 */
    HelperIpc.State snapshot() {
        synchronized (lock) {
            return snapshotLocked(System.currentTimeMillis());
        }
    }

    /**
     * 主流程阶段切换（非终态）：仅当尚未终态时生效并立即写 state。
     *
     * @param newPhase 新阶段
     * @param newMsg   新消息
     * @return 是否生效（已终态返回 false）
     */
    boolean transition(String newPhase, String newMsg) {
        synchronized (lock) {
            if (finalPhase || closed) {
                return false;
            }
            phase = newPhase;
            message = newMsg == null ? "" : newMsg;
            writeLocked();
            return true;
        }
    }

    /**
     * 主流程以终态收尾并写 state（幂等：若已是终态返回 false，不覆盖）。
     *
     * @param finalPhase 终态 phase
     * @param msg        消息
     * @param result     autoPush 结果（可 null：等待阶段取消的场景）
     * @return 首次写入返回 true
     */
    boolean finish(String finalPhase, String msg, PushResult result) {
        synchronized (lock) {
            if (this.finalPhase || closed) {
                return false;
            }
            this.phase = finalPhase;
            this.message = msg == null ? "" : msg;
            this.finalPhase = true;
            if (result != null) {
                this.commitsCreated = result.commitsCreated;
                this.batchesPlanned = result.batchesPlanned;
                this.batchesPushed = result.batchesPushed;
                this.pendingPushed = result.pendingPushed;
                this.pendingRemaining = result.pendingRemaining;
                this.errorCode = result.errorCode == null ? "UNKNOWN" : result.errorCode.name();
                this.localHead = result.localHead;
                this.remoteHead = result.remoteHead;
            }
            writeLocked();
            return true;
        }
    }

    /**
     * watcher 处理取消请求（原子）：终态 → 写 ack=ALREADY_DONE；等待阶段 → 写 CANCELLED 终态 + ack=CANCELLED；
     * 其它非终态 → 记 cancelRequested 并落盘，返回 RUNNING_CANCEL。
     *
     * @param requestId control 请求 ID
     * @return 处理结果
     */
    CancelOutcome onCancelRequest(String requestId) {
        synchronized (lock) {
            if (closed) {
                return CancelOutcome.IGNORED;
            }
            if (finalPhase) {
                writeAckLocked(requestId, HelperIpc.ACK_ALREADY_DONE, "后台同步已结束（phase=" + phase + "）");
                return CancelOutcome.ALREADY_DONE;
            }
            cancelRequested = true;
            pendingRequestId = requestId;
            if (HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(phase)) {
                phase = HelperIpc.PHASE_CANCELLED;
                message = "后台同步已取消（等待游戏退出阶段收到取消请求，未执行同步）";
                finalPhase = true;
                writeLocked();
                writeAckLocked(requestId, HelperIpc.ACK_CANCELLED, "已取消：游戏退出前收到取消请求，未执行同步");
                return CancelOutcome.WAIT_CANCELLED;
            }
            writeLocked();
            return CancelOutcome.RUNNING_CANCEL;
        }
    }

    /**
     * 写回执（使用当前 pendingRequestId；无则忽略）。
     *
     * @param status  ack 状态
     * @param message 说明（脱敏）
     */
    void writePendingAck(String status, String message) {
        synchronized (lock) {
            if (pendingRequestId == null) {
                return;
            }
            writeAckLocked(pendingRequestId, status, message);
        }
    }

    /** 关闭（停止心跳；不改变已写状态）。 */
    @Override
    public void close() {
        Thread hb;
        synchronized (lock) {
            closed = true;
            hb = heartbeat;
        }
        if (hb != null) {
            hb.interrupt();
            try {
                hb.join(1200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void heartbeatLoop() {
        while (true) {
            try {
                Thread.sleep(HelperIpc.HEARTBEAT_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (lock) {
                if (closed || finalPhase) {
                    return;
                }
                writeLocked();
            }
        }
    }

    private HelperIpc.State snapshotLocked(long now) {
        return new HelperIpc.State(helperPid, gamePid, repoPath, repoName, phase, message, now, startedAtMs,
                finalPhase, cancelRequested, helperStartInstantMs, commitsCreated, batchesPlanned, batchesPushed,
                pendingPushed, pendingRemaining, errorCode, localHead, remoteHead);
    }

    private void writeLocked() {
        try {
            HelperIpc.writeState(stateDir, key, snapshotLocked(System.currentTimeMillis()));
        } catch (IOException | RuntimeException ex) {
            if (log != null) {
                try {
                    log.warn(null, "写 helper state 失败（已忽略，继续同步）: " + ex.getClass().getSimpleName()
                            + " - " + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 200));
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
        }
    }

    private void writeAckLocked(String requestId, String status, String message) {
        try {
            HelperIpc.writeAck(stateDir, key, new HelperIpc.Ack(requestId, status, message, System.currentTimeMillis()));
        } catch (IOException | RuntimeException ex) {
            if (log != null) {
                try {
                    log.warn(null, "写 cancel ack 失败（已忽略）: " + ex.getClass().getSimpleName());
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
        }
    }
}
