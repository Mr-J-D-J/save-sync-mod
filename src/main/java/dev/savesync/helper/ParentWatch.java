package dev.savesync.helper;

import java.time.Instant;
import java.util.Optional;

/**
 * 父进程（游戏 JVM）存活检测：{@link ProcessHandle} + 启动时间防 PID 复用。
 *
 * <p>不持有父进程句柄/不向其发信号；仅查询 OS 进程表。父进程不存在或已退出 → {@code false}。
 * 启动时记录父进程的启动时刻（若可取得）；后续每次检查若 PID 仍在但启动时刻不同，视为原父进程已退出
 * 且 PID 已被复用（返回 false）。</p>
 */
public final class ParentWatch {
    private ParentWatch() {
    }

    /**
     * 读取某 PID 的启动时刻（用于防 PID 复用）；进程不存在/系统不提供时返回 null。
     *
     * @param pid 进程号
     * @return 启动时刻或 null
     */
    public static Instant startInstant(long pid) {
        if (pid <= 0) {
            return null;
        }
        try {
            return ProcessHandle.of(pid).flatMap(h -> h.info().startInstant()).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 判断父进程是否仍存活（启动时间不匹配视为已退出）。
     *
     * @param pid         父进程 PID
     * @param initialStart 启动时记录的父进程启动时刻（可 null）
     * @return 存活返回 true
     */
    public static boolean isAlive(long pid, Instant initialStart) {
        if (pid <= 0) {
            return false;
        }
        try {
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isEmpty() || !handle.get().isAlive()) {
                return false;
            }
            if (initialStart != null) {
                Instant now = handle.get().info().startInstant().orElse(null);
                if (now != null && !now.equals(initialStart)) {
                    // PID 被复用：原父进程已退出。
                    return false;
                }
            }
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 若父进程存活则阻塞轮询，直到其退出或线程被中断。
     *
     * <p>启动时先检查一次：父进程已死则立即返回（不睡眠）。存活时每 {@code intervalSeconds} 秒检查一次。</p>
     *
     * @param pid             父进程 PID
     * @param intervalSeconds 轮询间隔（秒）
     * @param initialStart    启动时记录的启动时刻（可 null）
     * @param onWait          首次确认仍存活时回调（可 null；用于记录日志）
     * @return true=父进程已退出；false=等待被中断
     */
    public static boolean waitForExit(long pid, int intervalSeconds, Instant initialStart, Runnable onWait) {
        boolean first = true;
        while (isAlive(pid, initialStart)) {
            if (first && onWait != null) {
                try {
                    onWait.run();
                } catch (RuntimeException ignored) {
                    // 回调失败不影响监控。
                }
            }
            first = false;
            try {
                Thread.sleep(Math.max(1, intervalSeconds) * 1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
}
