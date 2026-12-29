package dev.savesync.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 每存档互斥锁与 Minecraft {@code session.lock} 探测（CONTRACT §3.4 / §7）。
 *
 * <p>进程内互斥：以 {@code repo.toRealPath()}（失败退 {@code toAbsolutePath().normalize()}）为 key 的
 * 静态公平 {@link ReentrantLock} 表；同一存档同一时刻只允许一个 mutating 操作（startSync/autoPush/
 * pushPending/initManagedSave）。不同 {@link SyncService} 实例共享同一把锁。</p>
 *
 * <p>{@code session.lock} 探测：Minecraft 打开世界时会对存档根目录下的 {@code session.lock} 持有 OS 文件锁。
 * 这里用 {@code FileChannel.open(session.lock, CREATE, WRITE)} + {@code tryLock()} 做写探测：
 * 拿到独占锁说明世界未打开（立即 release/close）；{@code tryLock()} 返回 null 或抛出
 * {@link OverlappingFileLockException} 说明被占用（含同 JVM 内 Minecraft 持有的情况）。
 * 若文件不存在，写探测会创建一个 0 字节占位文件（受管排除规则忽略 {@code session.lock}），
 * 这是探测唯一允许的写；本类绝不删除或改写 session.lock 的内容。</p>
 */
public final class SaveLock {
    /** 每存档互斥锁表（key 为规范化路径）。 */
    private static final ConcurrentHashMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    /** 等待 session.lock 时的轮询间隔（毫秒）。 */
    public static final long POLL_INTERVAL_MILLIS = 200L;

    /** 工具类禁止实例化。 */
    private SaveLock() {
    }

    /**
     * 获得指定存档的进程内互斥锁（不存在则创建公平锁）。
     *
     * @param repo 存档根目录
     * @return 公平 {@link ReentrantLock}
     */
    public static ReentrantLock forRepo(Path repo) {
        Path key = lockKey(repo);
        return LOCKS.computeIfAbsent(key, k -> new ReentrantLock(true));
    }

    /**
     * 计算锁 key：优先 {@code toRealPath()}，失败退 {@code toAbsolutePath().normalize()}。
     *
     * @param repo 存档根目录
     * @return 规范化 key
     */
    public static Path lockKey(Path repo) {
        Path absolute = repo.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException | RuntimeException ex) {
            return absolute;
        }
    }

    /**
     * 写探测 {@code session.lock} 是否可独占（供 startSync 立即探测）。
     *
     * <p>可能创建 0 字节 {@code session.lock}。任何 IO 异常/被占用均视为“不可独占”（返回 false），
     * 由调用方映射为 {@link SyncErrorCode#SESSION_LOCK_HELD}。</p>
     *
     * @param repo 存档根目录
     * @return 可独占地拿到锁返回 true；被占用或探测失败返回 false
     */
    public static boolean probeExclusive(Path repo) {
        return probe(repo, true, 0L);
    }

    /**
     * 在超时时间内轮询写探测 {@code session.lock}（供 autoPush/pushPending/initManagedSave 使用）。
     *
     * @param repo        存档根目录
     * @param waitMillis  最多等待毫秒数（0 表示只探测一次）
     * @return 在超时前可独占返回 true；否则 false
     */
    public static boolean waitExclusive(Path repo, long waitMillis) {
        return probe(repo, true, Math.max(0L, waitMillis));
    }

    /**
     * 只读探测 {@code session.lock} 是否被占用（供 status 使用；不创建文件）。
     *
     * <p>文件不存在 → false；存在时以 WRITE 打开并尝试独占锁（不写内容、不改 mtime）：
     * 拿到锁 → false（未占用）；拿不到/异常 → true。IO 异常保守返回 false（未探测）。</p>
     *
     * @param repo 存档根目录
     * @return 被占用返回 true
     */
    public static boolean isLockedReadOnly(Path repo) {
        Path lockFile = repo.resolve("session.lock");
        if (!Files.isRegularFile(lockFile)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException ex) {
                return true;
            } catch (IOException ex) {
                return false;
            }
            if (lock == null) {
                return true;
            }
            try {
                lock.release();
            } catch (IOException ignored) {
                // 释放失败不影响判断；channel 关闭时释放。
            }
            return false;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 探测实现：在 waitMillis 内每 {@link #POLL_INTERVAL_MILLIS} 毫秒重试一次。
     *
     * @param repo       存档根目录
     * @param create     是否允许创建 0 字节 session.lock（写探测 true；只读探测 false）
     * @param waitMillis 最长等待
     * @return 可独占返回 true
     */
    private static boolean probe(Path repo, boolean create, long waitMillis) {
        Path lockFile = repo.resolve("session.lock");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (true) {
            if (tryProbeOnce(lockFile, create)) {
                return true;
            }
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0L) {
                return false;
            }
            try {
                Thread.sleep(Math.min(POLL_INTERVAL_MILLIS, remaining));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * 单次探测：打开 session.lock 并 tryLock，拿到即释放并关闭。
     *
     * @param lockFile session.lock 路径
     * @param create   是否允许创建 0 字节文件
     * @return 可独占返回 true
     */
    private static boolean tryProbeOnce(Path lockFile, boolean create) {
        try {
            FileChannel channel = create
                    ? FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                    : FileChannel.open(lockFile, StandardOpenOption.WRITE);
            try (channel) {
                FileLock lock;
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException ex) {
                    return false;
                } catch (IOException ex) {
                    return false;
                }
                if (lock == null) {
                    return false;
                }
                try {
                    lock.release();
                } catch (IOException ignored) {
                    // 释放失败不影响“可拿到锁”的结论。
                }
                return true;
            }
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }
}
