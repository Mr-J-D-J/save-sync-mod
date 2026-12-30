package dev.savesync.mod;

import dev.savesync.helper.HelperIpc;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/**
 * 后台 helper 冲突判定纯逻辑（task-13；无 Minecraft 依赖，可单测）。
 *
 * <p><b>何时算冲突（禁止进入该存档）</b>（2026-12-30 T14 更新）：
 * <ul>
 *   <li>{@code state.json} 存在且可解析；</li>
 *   <li>不是终态（{@code final=false} 且 phase ∉ {DONE, NO_CHANGES, CANCELLED, FAILED}）；</li>
 *   <li>纯“等待本进程退出”的本局 helper 不算：仅当 phase={@code WAITING_FOR_GAME_EXIT} 且
 *       {@code state.gamePid == 当前 JVM pid} 时不挡（它等的是<b>本进程</b>退出，不会与本局读写冲突；
 *       退回标题后再次进入同一存档应正常放行且不重复启动 helper）；</li>
 *   <li><b>其余非终态 + 存活 helper 一律算活跃写者</b>：{@code PUSHING}/{@code SYNC_BEGIN}/{@code GAME_EXITED}
 *       无论 {@code gamePid} 是否当前进程都挡（例如「继续推送并返回」启动的 resume helper：{@code gamePid==当前 pid}、
 *       phase=PUSHING/SYNC_BEGIN，正在写同一仓库）；终态或已死 helper 不挡。</li>
 *   <li>{@code helperPid} 进程仍存活（{@link ProcessHandle#isAlive()}）；若 state 带 {@code helperStartInstantMs>0}，
 *       再与操作系统记录的进程启动时刻比对（容差见 {@link #PID_START_TOLERANCE_MS}）防 PID 复用；明显不符视为已死。</li>
 * </ul>
 *
 * <p><b>保守策略</b>：helper 进程存活且非终态时，即使心跳超过 {@link HelperIpc#HEARTBEAT_STALE_MS}（10 s）未更新，
 * 仍视为冲突（心跳旧只加警告）；只有 helperPid 不存活 / 终态 / 无 state 才放行走原门禁。残留的终态 state 不挡门禁
 * （helper 正常退出后用户再次点击同一存档应直接进入）。旧版 helper（无 state）→ 无 state → 不冲突。
 *
 * <p><b>取消回执</b>：{@code CANCELLED}/{@code ALREADY_DONE} 为成功结果（可返回列表后重新点击进入）；
 * {@code CANCEL_FAILED}/{@code NOT_RUNNING} 或 4 秒内无匹配 requestId 的 ack → 仍禁止进入，提示稍后重试。
 * 取消边界：已成功推送的批次不能 force 撤回；只中止当前与后续批次，本地提交保留，下次 AHEAD/autoPush 续推。
 */
public final class HelperConflict {
    /** 取消请求 ack 主等待上限（毫秒；3–5 s 区间取 4 s）。 */
    public static final long ACK_TIMEOUT_MS = 4_000L;
    /**
     * 取消确认宽限（毫秒，T14 发布阻断修复）：主等待 4 s 到期后，若 helper 仍存活且 journal 仍为
     * {@code CANCEL_PENDING}/{@code ACTIVE}（正在清理推送进程树并只读对账远端，见 core 的进程树终止+对账），
     * 冲突界面继续等待至多 4 s（总计 ≤8 s）再判“未确认”；期间收到 ack 或 journal 终态则按实际结果显示。
     * 绝不提前宣称“已取消/已中止”。
     */
    public static final long ACK_GRACE_MS = 4_000L;
    /** ack 轮询间隔（毫秒）。 */
    public static final long ACK_POLL_INTERVAL_MS = 150L;
    /** PID 启动时刻比对容差（毫秒）。 */
    public static final long PID_START_TOLERANCE_MS = 10_000L;

    /** 工具类，禁止实例化。 */
    private HelperConflict() {
    }

    /**
     * helper 进程是否仍存活（helperPid>0；ProcessHandle 可查且 isAlive；带 helperStartInstantMs 时防 PID 复用）。
     *
     * @param st helper state（可为 null）
     * @return 存活返回 true
     */
    public static boolean isHelperAlive(HelperIpc.State st) {
        if (st == null) {
            return false;
        }
        long pid = st.helperPid();
        if (pid <= 0L) {
            return false;
        }
        try {
            Optional<ProcessHandle> opt = ProcessHandle.of(pid);
            if (opt.isEmpty() || !opt.get().isAlive()) {
                return false;
            }
            long declaredStart = st.helperStartInstantMs();
            if (declaredStart > 0L) {
                Optional<Instant> actual = opt.get().info().startInstant();
                if (actual.isPresent()) {
                    long diff = Math.abs(actual.get().toEpochMilli() - declaredStart);
                    if (diff > PID_START_TOLERANCE_MS) {
                        // PID 被其它进程复用：原 helper 已死。
                        return false;
                    }
                }
            }
            return true;
        } catch (RuntimeException | LinkageError e) {
            // 查询失败：保守按“不存活”处理（避免永久挡住用户）；日志由调用方记录。
            return false;
        }
    }

    /**
     * 是否为本进程自己启动的 helper（state.gamePid == 当前 JVM pid；gamePid<=0 视为未知=非本进程）。
     *
     * @param st             helper state
     * @param currentGamePid 当前 JVM pid
     * @return 是自有 helper 返回 true
     */
    public static boolean isOwnHelper(HelperIpc.State st, long currentGamePid) {
        return st != null && st.gamePid() > 0L && st.gamePid() == currentGamePid;
    }

    /**
     * 是否为“活跃写者”helper（T14 规则）：非终态 + helperPid 存活 + 不是“本进程自己的 WAITING helper”。
     *
     * <ul>
     *   <li>{@code WAITING_FOR_GAME_EXIT} 且 {@code gamePid == 当前 pid} → 是本局 helper 在等本进程退出 → 不挡；</li>
     *   <li>{@code WAITING_FOR_GAME_EXIT} 且 {@code gamePid != 当前 pid} → 旧游戏遗留 helper → 挡；</li>
     *   <li>{@code GAME_EXITED}/{@code SYNC_BEGIN}/{@code PUSHING} → 无论 gamePid 是否当前都挡（含本进程刚启动的 resume helper）；</li>
     *   <li>终态（DONE/NO_CHANGES/CANCELLED/FAILED）或 helperPid 不存活/PID 复用 → 不挡。</li>
     * </ul>
     *
     * @param st             helper state（可为 null）
     * @param currentGamePid 当前 JVM pid
     * @return 作为活跃写者阻塞进入返回 true
     */
    public static boolean isActiveBlocker(HelperIpc.State st, long currentGamePid) {
        if (st == null || st.isFinal() || !isHelperAlive(st)) {
            return false;
        }
        if (HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(st.phase()) && st.gamePid() == currentGamePid) {
            // 本进程自己的 helper 仅在等待本进程退出，不写仓库 → 不挡。
            return false;
        }
        return true;
    }

    /**
     * 兼容旧名：等价于 {@link #isActiveBlocker(HelperIpc.State, long)}（T14 起也包含本进程的 resume helper
     * PUSHING/SYNC_BEGIN 等活跃写者；仅本进程自己的 WAITING helper 放行）。
     *
     * @param st             helper state（可为 null）
     * @param currentGamePid 当前 JVM pid
     * @return 冲突返回 true
     */
    public static boolean isForeignActive(HelperIpc.State st, long currentGamePid) {
        return isActiveBlocker(st, currentGamePid);
    }

    /**
     * 心跳是否过期（按 task-13 的 10 s 阈值；仅用于警告，不解除冲突）。
     *
     * @param st     helper state
     * @param nowMs  当前 epoch ms
     * @return 过期返回 true
     */
    public static boolean heartbeatStale(HelperIpc.State st, long nowMs) {
        if (st == null) {
            return true;
        }
        return st.updatedAtMs() <= 0L || nowMs - st.updatedAtMs() > HelperIpc.HEARTBEAT_STALE_MS;
    }

    /**
     * phase → 中文阶段说明。
     *
     * @param phase helper phase（可为 null/未知）
     * @return 中文说明
     */
    public static String phaseLabel(String phase) {
        if (phase == null || phase.isBlank()) {
            return "未知阶段";
        }
        return switch (phase) {
            case HelperIpc.PHASE_WAITING_FOR_GAME_EXIT -> "等待旧游戏进程退出";
            case HelperIpc.PHASE_GAME_EXITED -> "旧游戏已退出，准备同步";
            case HelperIpc.PHASE_SYNC_BEGIN -> "正在准备提交/推送";
            case HelperIpc.PHASE_PUSHING -> "正在提交并推送";
            case HelperIpc.PHASE_DONE -> "已完成推送";
            case HelperIpc.PHASE_NO_CHANGES -> "无需推送";
            case HelperIpc.PHASE_CANCELLED -> "已取消";
            case HelperIpc.PHASE_FAILED -> "失败";
            default -> phase;
        };
    }

    /**
     * 心跳距今描述（“刚刚”/“N 秒前”/“N 分钟前”）。
     *
     * @param updatedAtMs 最近心跳 epoch ms
     * @param nowMs       当前 epoch ms
     * @return 中文描述
     */
    public static String describeHeartbeatAge(long updatedAtMs, long nowMs) {
        if (updatedAtMs <= 0L) {
            return "未知";
        }
        long age = Math.max(0L, nowMs - updatedAtMs);
        if (age < 1500L) {
            return "刚刚";
        }
        if (age < 60_000L) {
            return (age / 1000L) + " 秒前";
        }
        return (age / 60_000L) + " 分钟前";
    }

    /**
     * ack 状态是否为成功结果（CANCELLED / ALREADY_DONE）。
     *
     * @param status ack.status（可为 null）
     * @return 成功返回 true
     */
    public static boolean isAckSuccess(String status) {
        return HelperIpc.ACK_CANCELLED.equals(status) || HelperIpc.ACK_ALREADY_DONE.equals(status);
    }

    /**
     * ack 状态是否为“明确失败/未运行”回执（CANCEL_FAILED / NOT_RUNNING）。
     *
     * @param status ack.status（可为 null）
     * @return 失败回执返回 true
     */
    public static boolean isAckFailure(String status) {
        return HelperIpc.ACK_CANCEL_FAILED.equals(status) || HelperIpc.ACK_NOT_RUNNING.equals(status);
    }

    /**
     * ack 是否匹配本次 requestId。
     *
     * @param ack       ack（可为 null）
     * @param requestId 本次请求 id
     * @return 匹配返回 true
     */
    public static boolean isAckMatch(HelperIpc.Ack ack, String requestId) {
        return ack != null && requestId != null && !requestId.isBlank()
                && requestId.equals(ack.requestId());
    }

    /**
     * state 的单行摘要（日志/UI 用；不含凭据）。
     *
     * @param st    helper state
     * @param nowMs 当前 epoch ms
     * @return 中文摘要
     */
    public static String summary(HelperIpc.State st, long nowMs) {
        if (st == null) {
            return "（无 helper state）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("阶段=").append(phaseLabel(st.phase())).append("（").append(st.phase()).append("）");
        sb.append("，helperPid=").append(st.helperPid()).append("，gamePid=").append(st.gamePid());
        sb.append("，最近心跳=").append(describeHeartbeatAge(st.updatedAtMs(), nowMs));
        if (st.cancelRequested()) {
            sb.append("，已请求取消");
        }
        if (st.message() != null && !st.message().isBlank()) {
            sb.append("，消息=").append(st.message().length() > 120
                    ? st.message().substring(0, 120) + "…" : st.message());
        }
        return sb.toString();
    }

    /**
     * 规范化 ack 状态（大写；未知返回原值）。
     *
     * @param status 原始状态
     * @return 大写状态
     */
    public static String normalizeStatus(String status) {
        return status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
    }
}
