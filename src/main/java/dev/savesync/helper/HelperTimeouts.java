package dev.savesync.helper;

/**
 * helper 超时估算（模组与 helper 共用，task-14；纯 JDK，无状态）。
 *
 * <ul>
 *   <li>总超时：helper 正常启动默认 {@code 3600}s（来自配置 {@code [helper].timeoutSeconds}，范围
 *       {@code 60..86400}；CLI 为便于 E2E 仿真允许 {@code 5..86400}）。helper 的计时<b>从实际开始同步
 *       （父进程退出 / --resume 启动）起算，不含等待游戏退出的 WAITING 阶段</b>。</li>
 *   <li>续推估算：{@link #resumePushSeconds(long)} = {@code clamp(30 + ceil(remainingBytes / 512KiB), 30, 3600)}。</li>
 *   <li>取消估算：{@link #cancelSeconds(long)} = {@code clamp(20 + ceil(pendingBytes / 16MiB), 20, 180)}。</li>
 * </ul>
 */
public final class HelperTimeouts {
    /** 默认总超时（秒）。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 3600;
    /** 配置允许的最小总超时（秒）。 */
    public static final int MIN_TIMEOUT_SECONDS = 60;
    /** 配置允许的最大总超时（秒）。 */
    public static final int MAX_TIMEOUT_SECONDS = 86_400;
    /** CLI 允许的最小总超时（秒；仅用于测试/E2E 仿真缩短）。 */
    public static final int CLI_MIN_TIMEOUT_SECONDS = 5;

    /** 续推基础秒数。 */
    private static final long RESUME_BASE_SECONDS = 30L;
    /** 续推每多少字节加 1 秒（512 KiB）。 */
    private static final long RESUME_BYTES_PER_SECOND = 524_288L;
    /** 续推最大秒数。 */
    private static final long RESUME_MAX_SECONDS = 3_600L;
    /** 取消基础秒数。 */
    private static final long CANCEL_BASE_SECONDS = 20L;
    /** 取消每多少字节加 1 秒（16 MiB）。 */
    private static final long CANCEL_BYTES_PER_SECOND = 16L * 1024L * 1024L;
    /** 取消最大秒数。 */
    private static final long CANCEL_MAX_SECONDS = 180L;

    private HelperTimeouts() {
    }

    /**
     * 续推（--resume）建议总超时：{@code clamp(30 + ceil(remainingBytes / 512KiB), 30, 3600)} 秒。
     *
     * @param remainingBytes 未推字节数（journal.remainingBytes，负值按 0）
     * @return 秒数
     */
    public static int resumePushSeconds(long remainingBytes) {
        long bytes = Math.max(0L, remainingBytes);
        long raw = RESUME_BASE_SECONDS + ceilDiv(bytes, RESUME_BYTES_PER_SECOND);
        return (int) Math.max(RESUME_BASE_SECONDS, Math.min(RESUME_MAX_SECONDS, raw));
    }

    /**
     * 取消等待上限：{@code clamp(20 + ceil(pendingBytes / 16MiB), 20, 180)} 秒。
     *
     * @param pendingBytes 未推字节数（journal.remainingBytes，负值按 0）
     * @return 秒数
     */
    public static int cancelSeconds(long pendingBytes) {
        long bytes = Math.max(0L, pendingBytes);
        long raw = CANCEL_BASE_SECONDS + ceilDiv(bytes, CANCEL_BYTES_PER_SECOND);
        return (int) Math.max(CANCEL_BASE_SECONDS, Math.min(CANCEL_MAX_SECONDS, raw));
    }

    /**
     * 配置值 clamp 到允许范围（60..86400；用于读取配置/正常 helper 启动的兜底；CLI 允许更小的 5..86400 仿真值）。
     *
     * @param seconds 配置值
     * @return clamp 后秒数
     */
    public static int clampTimeoutSeconds(int seconds) {
        return Math.max(MIN_TIMEOUT_SECONDS, Math.min(MAX_TIMEOUT_SECONDS, seconds));
    }

    /**
     * 向上取整除法（a&lt;=0 返回 0）。
     *
     * @param a 被除数
     * @param b 正除数
     * @return ceil(a/b)
     */
    static long ceilDiv(long a, long b) {
        if (a <= 0) {
            return 0L;
        }
        return (a + b - 1) / b;
    }
}
