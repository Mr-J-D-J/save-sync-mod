package dev.savesync.mod;

/**
 * T16 归档重开确认窗「继续」按钮的 5 秒强制等待（纯逻辑，无 Minecraft/IO 依赖，可单测）。
 *
 * <p>规则：确认窗打开时记录 {@code startNanos}（或等价 deadline = start + {@link #HOLD_MS} 毫秒）；
 * 在 {@code nowNanos < deadline} 期间「继续」按钮禁用并显示剩余秒数（向上取整）；到期后才可点击。
 * 等待是**从确认窗创建起算**（不是从最后一次渲染/鼠标移动起算），不因窗口重绘/失焦而重置。
 * 取消/Esc 直接关闭窗口，不做任何修改。
 */
public final class ArchiveConfirmTiming {
    /** 「继续」按钮需等待的毫秒数（5000 ms）。 */
    public static final long HOLD_MS = 5_000L;

    /** 工具类，禁止实例化。 */
    private ArchiveConfirmTiming() {
    }

    /**
     * 以“现在”作为确认窗打开时刻的纳秒起点。
     *
     * @return 起点（{@link System#nanoTime()}）
     */
    public static long startNanos() {
        return System.nanoTime();
    }

    /**
     * 由起点计算 deadline（纳秒）。
     *
     * @param startNanos 起点
     * @return deadline 纳秒
     */
    public static long deadlineNanos(long startNanos) {
        return startNanos + HOLD_MS * 1_000_000L;
    }

    /**
     * 距离可点击还剩多少毫秒（向上取整；已到期/超过返回 0）。
     *
     * @param deadlineNanos deadline 纳秒
     * @param nowNanos      当前纳秒
     * @return 剩余毫秒（≥0）
     */
    public static long remainingMs(long deadlineNanos, long nowNanos) {
        long rem = deadlineNanos - nowNanos;
        if (rem <= 0L) {
            return 0L;
        }
        return (rem + 999_999L) / 1_000_000L;
    }

    /**
     * 距离可点击还剩多少秒（向上取整；到期返回 0）。
     *
     * @param deadlineNanos deadline 纳秒
     * @param nowNanos      当前纳秒
     * @return 剩余秒（≥0）
     */
    public static int remainingSeconds(long deadlineNanos, long nowNanos) {
        long ms = remainingMs(deadlineNanos, nowNanos);
        return ms <= 0L ? 0 : (int) ((ms + 999L) / 1000L);
    }

    /**
     * 是否已到 5 秒、可点击「继续」。
     *
     * @param deadlineNanos deadline 纳秒
     * @param nowNanos      当前纳秒
     * @return 可点击返回 true
     */
    public static boolean canContinue(long deadlineNanos, long nowNanos) {
        return nowNanos >= deadlineNanos;
    }

    /**
     * 按钮文案：等待中显示 `继续（N 秒）`，到期显示 `继续`。
     *
     * @param deadlineNanos deadline 纳秒
     * @param nowNanos      当前纳秒
     * @return 按钮文案
     */
    public static String buttonLabel(long deadlineNanos, long nowNanos) {
        if (canContinue(deadlineNanos, nowNanos)) {
            return "继续";
        }
        return "继续（" + remainingSeconds(deadlineNanos, nowNanos) + " 秒）";
    }

    /**
     * 倒计时提示文案。
     *
     * @param deadlineNanos deadline 纳秒
     * @param nowNanos      当前纳秒
     * @return 倒计时提示
     */
    public static String countdownLabel(long deadlineNanos, long nowNanos) {
        if (canContinue(deadlineNanos, nowNanos)) {
            return "已可点击「继续」；确认后将立即开始，且没有取消入口。";
        }
        return "请先阅读以上说明：「继续」按钮还需等待 " + remainingSeconds(deadlineNanos, nowNanos)
                + " 秒才可点击（防止误触）。";
    }
}
