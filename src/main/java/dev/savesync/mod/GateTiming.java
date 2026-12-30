package dev.savesync.mod;

/**
 * 打开受管世界门禁（{@code OpenGateCoordinator}/{@code SyncGateScreen}）的倒计时、伪进度与阶段文案的纯逻辑。
 *
 * <p><b>无 Minecraft 依赖</b>，可独立单测。约定：
 * <ul>
 *   <li>超时预算 {@code [git].startupTimeoutSeconds}（默认 20 s，有效 5–300 s；越界回退默认值）是
 *       <b>单次 PROGRESS（更新检查/拉取）尝试</b>的总预算：每次 {@code startPull}（首次、重试、用户确认策略后的重新拉取、
 *       配置的危险策略自动重拉）都以“当前纳秒 + 预算”重新计算 deadline（新 generation/新截止时间）；</li>
 *   <li>倒计时 {@code 剩余 N 秒} 向上取整；阶段与进度条是<b>按等待时间估算</b>的伪进度（不是真实下载字节进度）；</li>
 *   <li>进入 CONFIRM（CASE 2/4 用户选择）/ERROR 阶段不计时（调用方把 deadline 清零）；取消确认窗期间暂停，剩余时间保留。</li>
 * </ul>
 */
public final class GateTiming {
    /** 默认门禁超时（秒）。 */
    public static final int DEFAULT_STARTUP_TIMEOUT_SECONDS = SyncSettings.DEFAULT_STARTUP_TIMEOUT_SECONDS;
    /** 门禁超时下限（秒）。 */
    public static final int MIN_STARTUP_TIMEOUT_SECONDS = SyncSettings.MIN_STARTUP_TIMEOUT_SECONDS;
    /** 门禁超时上限（秒）。 */
    public static final int MAX_STARTUP_TIMEOUT_SECONDS = SyncSettings.MAX_STARTUP_TIMEOUT_SECONDS;
    /** 默认 helper 轮询间隔（秒）。 */
    public static final int DEFAULT_HELPER_POLL_SECONDS = SyncSettings.DEFAULT_HELPER_POLL_SECONDS;
    /** helper 轮询下限（秒）。 */
    public static final int MIN_HELPER_POLL_SECONDS = SyncSettings.MIN_HELPER_POLL_SECONDS;
    /** helper 轮询上限（秒）。 */
    public static final int MAX_HELPER_POLL_SECONDS = SyncSettings.MAX_HELPER_POLL_SECONDS;
    /** 阶段数（3 个按等待时间划分的伪阶段）。 */
    public static final int STAGE_COUNT = 3;
    /** 阶段 2 起始比例（1/3）。 */
    public static final double STAGE2_FRACTION = 1.0 / 3.0;
    /** 阶段 3 起始比例（0.72）。 */
    public static final double STAGE3_FRACTION = 0.72;

    /** 工具类，禁止实例化。 */
    private GateTiming() {
    }

    /**
     * 规范化门禁超时秒数：有效范围 5–300，越界/非法回退默认 20。
     *
     * @param timeoutSeconds 原始值
     * @return 合法秒数
     */
    public static int clampTimeoutSeconds(int timeoutSeconds) {
        return timeoutSeconds >= MIN_STARTUP_TIMEOUT_SECONDS && timeoutSeconds <= MAX_STARTUP_TIMEOUT_SECONDS
                ? timeoutSeconds : DEFAULT_STARTUP_TIMEOUT_SECONDS;
    }

    /**
     * 规范化 helper 轮询秒数：有效范围 5–120，越界/非法回退默认 15。
     *
     * @param pollSeconds 原始值
     * @return 合法秒数
     */
    public static int clampPollSeconds(int pollSeconds) {
        return pollSeconds >= MIN_HELPER_POLL_SECONDS && pollSeconds <= MAX_HELPER_POLL_SECONDS
                ? pollSeconds : DEFAULT_HELPER_POLL_SECONDS;
    }

    /**
     * 计算一次 PROGRESS 尝试的截止纳秒时间。
     *
     * @param nowNanos       当前 {@link System#nanoTime()}（或单测注入值）
     * @param timeoutSeconds 超时预算（秒；非法值按 {@link #clampTimeoutSeconds(int)} 处理）
     * @return 截止纳秒时间
     */
    public static long newDeadlineNanos(long nowNanos, int timeoutSeconds) {
        return nowNanos + (long) clampTimeoutSeconds(timeoutSeconds) * 1_000_000_000L;
    }

    /**
     * 剩余毫秒（向上取整；已到期返回 0）。
     *
     * @param deadlineNanos 截止纳秒时间
     * @param nowNanos      当前纳秒时间
     * @return 剩余毫秒（≥0）
     */
    public static long remainingMillis(long deadlineNanos, long nowNanos) {
        long rem = deadlineNanos - nowNanos;
        if (rem <= 0L) {
            return 0L;
        }
        return (rem + 999_999L) / 1_000_000L;
    }

    /**
     * “剩余 N 秒”（向上取整；已到期返回 0）。
     *
     * @param deadlineNanos 截止纳秒时间
     * @param nowNanos      当前纳秒时间
     * @return 剩余秒数（≥0）
     */
    public static int remainingSeconds(long deadlineNanos, long nowNanos) {
        long ms = remainingMillis(deadlineNanos, nowNanos);
        return (int) ((ms + 999L) / 1000L);
    }

    /**
     * 已用时间占预算的比例（0.0–1.0），用于“按等待时间估算”的进度条。
     *
     * @param deadlineNanos  截止纳秒时间
     * @param timeoutSeconds 预算秒数（非法值按默认 20）
     * @param nowNanos       当前纳秒时间
     * @return 比例（0.0 起，1.0 封顶）
     */
    public static double progressFraction(long deadlineNanos, int timeoutSeconds, long nowNanos) {
        long timeoutMs = (long) clampTimeoutSeconds(timeoutSeconds) * 1000L;
        long remaining = remainingMillis(deadlineNanos, nowNanos);
        long elapsed = timeoutMs - remaining;
        if (elapsed <= 0L) {
            return 0.0;
        }
        if (elapsed >= timeoutMs) {
            return 1.0;
        }
        return (double) elapsed / (double) timeoutMs;
    }

    /**
     * 按比例得到伪阶段序号（0/1/2）。
     *
     * @param fraction 已用时间比例（可为任意值/NaN）
     * @return 阶段序号 0..2
     */
    public static int stageIndex(double fraction) {
        if (Double.isNaN(fraction) || fraction < STAGE2_FRACTION) {
            return 0;
        }
        if (fraction < STAGE3_FRACTION) {
            return 1;
        }
        return 2;
    }

    /**
     * 阶段说明（明确是“阶段 i/3”，与时间相关；不是真实字节进度）。
     *
     * @param stage 阶段序号（越界按 0/2 处理）
     * @return 中文阶段文案
     */
    public static String stageLabel(int stage) {
        if (stage <= 0) {
            // 越界负值按第一阶段处理（与 stageIndex 的 0..2 语义一致）。
            return "阶段 1/3 · 正在连接远端并检查更新（fetch）…";
        }
        if (stage == 1) {
            return "阶段 2/3 · 正在核对本地与远端存档状态…";
        }
        return "阶段 3/3 · 正在应用更新并校验文件…";
    }

    /**
     * 按比例直接取阶段文案。
     *
     * @param fraction 已用时间比例
     * @return 中文阶段文案
     */
    public static String stageLabelFor(double fraction) {
        return stageLabel(stageIndex(fraction));
    }

    /**
     * 进度条填充宽度（像素）。
     *
     * @param totalWidth 进度条总宽（≤0 返回 0）
     * @param fraction   进度比例（0..1，越界夹紧；NaN 视为 0）
     * @return 填充像素数 0..totalWidth
     */
    public static int barWidth(int totalWidth, double fraction) {
        if (totalWidth <= 0) {
            return 0;
        }
        double f = Double.isNaN(fraction) ? 0.0 : Math.max(0.0, Math.min(1.0, fraction));
        int w = (int) Math.round(totalWidth * f);
        return Math.max(0, Math.min(totalWidth, w));
    }

    /**
     * 倒计时文案：“剩余 N 秒”。
     *
     * @param seconds 剩余秒数（负数按 0）
     * @return 中文文案
     */
    public static String countdownLabel(int seconds) {
        return "剩余 " + Math.max(0, seconds) + " 秒";
    }

    /**
     * @return 伪进度说明小字
     */
    public static String progressNote() {
        return "进度按等待时间估算，非真实下载字节进度";
    }
}
