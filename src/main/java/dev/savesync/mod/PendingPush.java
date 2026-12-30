package dev.savesync.mod;

import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import java.util.Locale;

/**
 * T14 分片推送 journal 的纯逻辑/展示辅助（无 Minecraft 依赖，可单测）。
 *
 * <p>负责：
 * <ul>
 *   <li>判定门禁该显示哪种 journal 界面：{@link #needsCancelPendingScreen(PushJournal.Plan)}（phase=CANCEL_PENDING，
 *       优先级最高）与 {@link #needsUnfinishedScreen(PushJournal.Plan)}（ACTIVE/TIMED_OUT/INTERRUPTED/FAILED 且无活跃 helper）；</li>
 *   <li>把 journal 转成“已推 k/N 批，剩余 m 批约 X，预计继续推送约 T”等中文摘要；</li>
 *   <li>按剩余字节用共享 {@link HelperTimeouts} 估算：resume 总时限 `resumePushSeconds`、继续取消等待 `cancelSeconds`。</li>
 * </ul>
 *
 * <p>边界：已成功推送（PUSHED）的批次无法 force 撤回；取消只中止当前与后续批次；本地提交保留；下次正常门禁/autoPush 可能继续补推剩余本地提交。
 * 终态 COMPLETED/CANCELLED 的旧 journal 保留在磁盘（不删除），门禁读取时忽略；只有未完成/取消待确认的 plan 会挡门禁或弹界面。
 */
public final class PendingPush {
    /** 工具类，禁止实例化。 */
    private PendingPush() {
    }

    /**
     * 是否应先显示“上次取消尚未完成”界面（journal.phase == CANCEL_PENDING；门禁顺序第一优先）。
     *
     * @param plan journal（可为 null）
     * @return CANCEL_PENDING 返回 true
     */
    public static boolean needsCancelPendingScreen(PushJournal.Plan plan) {
        return plan != null && plan.isCancelPending();
    }

    /**
     * 是否应显示“分片推送未完成”界面（非 CANCEL_PENDING 的未完成 plan：ACTIVE/TIMED_OUT/INTERRUPTED/FAILED；
     * 调用方需先确认无活跃 helper）。
     *
     * @param plan journal（可为 null）
     * @return 未完成且非 CANCEL_PENDING 返回 true
     */
    public static boolean needsUnfinishedScreen(PushJournal.Plan plan) {
        return plan != null && plan.isUnfinished() && !plan.isCancelPending();
    }

    /**
     * journal phase → 中文标签。
     *
     * @param phase phase（可为 null/未知）
     * @return 中文标签
     */
    public static String phaseLabel(String phase) {
        if (phase == null || phase.isBlank()) {
            return "未知状态";
        }
        return switch (phase) {
            case PushJournal.PHASE_ACTIVE -> "进行中";
            case PushJournal.PHASE_TIMED_OUT -> "后台推送超时（未完成）";
            case PushJournal.PHASE_INTERRUPTED -> "被中断（未完成）";
            case PushJournal.PHASE_CANCEL_PENDING -> "取消尚未确认";
            case PushJournal.PHASE_CANCELLED -> "已取消";
            case PushJournal.PHASE_COMPLETED -> "已完成";
            case PushJournal.PHASE_FAILED -> "失败（未完成）";
            default -> phase;
        };
    }

    /**
     * 剩余字节（用 journal 的 remainingBytes；null 安全，负数按 0）。
     *
     * @param plan journal（可为 null）
     * @return 剩余字节
     */
    public static long remainingBytes(PushJournal.Plan plan) {
        return plan == null ? 0L : Math.max(0L, plan.remainingBytes());
    }

    /**
     * resume 总时限（秒）= {@link HelperTimeouts#resumePushSeconds(long)}（按剩余字节：30 + ceil(bytes/512KiB)，clamp 30–3600）。
     *
     * @param plan journal（可为 null）
     * @return 秒数
     */
    public static int resumeTimeoutSeconds(PushJournal.Plan plan) {
        return HelperTimeouts.resumePushSeconds(remainingBytes(plan));
    }

    /**
     * 「继续取消」等待 ack 的上限（毫秒）= {@link HelperTimeouts#cancelSeconds(long)}（20 + ceil(bytes/16MiB)，clamp 20–180）秒。
     *
     * @param plan journal（可为 null）
     * @return 毫秒
     */
    public static long cancelTimeoutMs(PushJournal.Plan plan) {
        return HelperTimeouts.cancelSeconds(remainingBytes(plan)) * 1000L;
    }

    /**
     * 字节数转中文可读文本（B / KiB / MiB / GiB）。
     *
     * @param bytes 字节（负数按 0）
     * @return 可读文本
     */
    public static String formatBytes(long bytes) {
        long b = Math.max(0L, bytes);
        if (b < 1024L) {
            return b + " B";
        }
        double kib = b / 1024.0;
        if (kib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KiB", kib);
        }
        double mib = kib / 1024.0;
        if (mib < 1024.0) {
            return String.format(Locale.ROOT, "%.1f MiB", mib);
        }
        return String.format(Locale.ROOT, "%.2f GiB", mib / 1024.0);
    }

    /**
     * 秒数转中文可读时长（“45 秒”/“1 分 30 秒”/“1 小时 2 分”）。
     *
     * @param seconds 秒（负数按 0）
     * @return 可读文本
     */
    public static String formatDuration(int seconds) {
        int s = Math.max(0, seconds);
        if (s < 60) {
            return s + " 秒";
        }
        int m = s / 60;
        int rem = s % 60;
        if (m < 60) {
            return rem == 0 ? m + " 分钟" : m + " 分 " + rem + " 秒";
        }
        int h = m / 60;
        int mm = m % 60;
        return mm == 0 ? h + " 小时" : h + " 小时 " + mm + " 分";
    }

    /**
     * 未完成/取消待确认计划的摘要：“已推 k/N 批，剩余 m 批约 X，预计继续推送约 T”。
     *
     * @param plan journal（可为 null）
     * @return 中文摘要
     */
    public static String summary(PushJournal.Plan plan) {
        if (plan == null) {
            return "（无分片推送记录）";
        }
        int planned = Math.max(0, plan.plannedBatches());
        int pushed = Math.max(0, plan.pushedBatches());
        int pending = Math.max(0, plan.pendingBatches());
        return "已推 " + pushed + "/" + planned + " 批，剩余 " + pending + " 批约 " + formatBytes(remainingBytes(plan))
                + "，预计继续推送约 " + formatDuration(resumeTimeoutSeconds(plan));
    }

    /**
     * 取消待确认时的摘要：“已推 k/N 批，剩余 m 批约 X；继续取消最长等待 T”。
     *
     * @param plan journal（可为 null）
     * @return 中文摘要
     */
    public static String cancelSummary(PushJournal.Plan plan) {
        if (plan == null) {
            return "（无分片推送记录）";
        }
        int planned = Math.max(0, plan.plannedBatches());
        int pushed = Math.max(0, plan.pushedBatches());
        int pending = Math.max(0, plan.pendingBatches());
        return "已推 " + pushed + "/" + planned + " 批，剩余 " + pending + " 批约 " + formatBytes(remainingBytes(plan))
                + "；继续取消最长等待 " + formatDuration((int) (cancelTimeoutMs(plan) / 1000L));
    }
}
