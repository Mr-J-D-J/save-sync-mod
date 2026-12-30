package dev.savesync.archive;

import dev.savesync.core.Log;
import dev.savesync.helper.HelperLog;
import dev.savesync.helper.TokenSource;
import dev.savesync.helper.TrayNotifier;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * 归档重开后台 worker 入口（独立 JVM；{@code docs/ARCHIVE-REOPEN.md §3}）。
 *
 * <p>启动（模组 {@code ArchiveLauncher}）：</p>
 * <pre>
 * java -Xms16m -Xmx96m ... -cp &lt;jar&gt; dev.savesync.archive.ArchiveWorkerMain
 *   --game-dir &lt;abs&gt; --parent-pid &lt;pid&gt; --timeout-seconds &lt;N&gt;
 *   --token-file &lt;abs&gt; --token-env &lt;NAME&gt; --tray true --workflow savesync-archive.yml
 *   --branch &lt;targetBranch&gt; --dispatch-ref main
 *   --allowed-remote &lt;url-or-local-path&gt; [--allowed-remote ...]
 * </pre>
 * <p>行为：获取 {@code <stateDir>/worker.lock}（短重试；抢不到即退出 0）→ 扫描 stateDir 非终态 op（createdAtMs 升序）
 * 单进程串行处理 → 全部终态/无待办/软超时后释放锁退出。父进程存活时步骤不设超时；父进程退出后每步/每片
 * {@code --timeout-seconds}（软超时：保存 state、保持 active、exit 0，下次续跑）。</p>
 * <p>退出码：0=队列已处理/无待办/软超时（可续）；2=参数错误；1=未预期异常/启动失败。
 * <b>token 只从 {@code --token-file}/{@code --token-env} 读取并注册脱敏；绝不进 argv 输出/日志/state。</b></p>
 */
public final class ArchiveWorkerMain {
    /** 抢锁短重试：30 次 × 200ms = 6s。 */
    private static final int LOCK_RETRIES = 30;
    /** 抢锁重试间隔。 */
    private static final long LOCK_RETRY_MS = 200L;

    private ArchiveWorkerMain() {
    }

    /**
     * 入口。
     *
     * @param args argv
     */
    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /**
     * 可测试入口（不调用 System.exit）。
     *
     * @param args argv
     * @param out  stdout
     * @param err  stderr
     * @return 退出码（0/1/2）
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        ArchiveWorkerOptions opts;
        try {
            opts = ArchiveWorkerOptions.parse(args);
        } catch (ArchiveException ex) {
            err.println("参数错误: " + Log.sanitize(ex.getMessage()));
            err.println(ArchiveWorkerOptions.helpText());
            return 2;
        }
        if (opts.help) {
            out.println(ArchiveWorkerOptions.helpText());
            return 0;
        }
        HelperLog log = null;
        TrayNotifier tray = null;
        FileChannel lockCh = null;
        FileLock lock = null;
        try {
            Path logFile = opts.logFileResolved();
            try {
                if (logFile.getParent() != null) {
                    Files.createDirectories(logFile.getParent());
                }
                log = new HelperLog(logFile, out);
            } catch (IOException ex) {
                err.println("无法打开归档 worker 日志 " + logFile + ": " + ex.getMessage());
                return 1;
            }
            log.info("BOOT", "ArchiveWorkerMain pid=" + ProcessHandle.current().pid() + " gameDir=" + opts.gameDir
                    + " parentPid=" + opts.parentPid + " timeoutSeconds=" + opts.timeoutSeconds
                    + " parentAlive=" + opts.parentAlive() + " tray=" + opts.tray
                    + " workflow=" + opts.workflow + " branch=" + (opts.branch == null ? "(op/default)" : opts.branch)
                    + " dispatchRef=" + opts.dispatchRef + " apiBase=" + opts.apiBase
                    + " allowedRemotes=" + opts.allowedRemotes.size() + " pollMs=" + opts.pollMs
                    + " partMib=" + opts.partMib + " chunkBytes=" + opts.chunkBytes);
            // token 只读入内存；TokenSource.load(envName, tokenFile) 不在日志打印 token。
            String tokenEnv = opts.tokenEnv == null ? "" : opts.tokenEnv.trim();
            Path tf = null;
            if (opts.tokenFile != null && !opts.tokenFile.isBlank() && !"-".equals(opts.tokenFile.trim())) {
                tf = Path.of(opts.tokenFile.trim());
            }
            String token = null;
            try {
                token = TokenSource.load(tokenEnv.isEmpty() ? "__SAVESYNC_DISABLED_TOKEN_ENV__" : tokenEnv, tf);
            } catch (RuntimeException ex) {
                log.warn("TOKEN", "读取 token 失败（按无 token 继续；公开仓/本地 bare 仍可用）: "
                        + Log.sanitize(String.valueOf(ex.getMessage())));
            }
            if (token != null && !token.isBlank()) {
                Log.registerSecret(token);
                log.info("TOKEN", "token 已加载（来源=" + (tf == null ? "env:" + tokenEnv : "file+env:" + tokenEnv)
                        + "；不打印内容）");
            } else {
                log.info("TOKEN", "未配置 token（仅公开仓/本地 bare 可用）");
            }
            tray = new TrayNotifier(opts.tray, log);
            ArchiveEngine engine = new ArchiveEngine(opts, log, tray, token);

            // ---- worker.lock：短重试；已有活 worker → 退出 0（它处理队列） ----
            Path lockPath = ArchiveStore.workerLockFile(opts.gameDir);
            try {
                Files.createDirectories(lockPath.getParent());
            } catch (IOException ex) {
                log.error("LOCK", "无法创建 stateDir: " + Log.sanitize(String.valueOf(ex.getMessage())));
                return 1;
            }
            for (int i = 0; i < LOCK_RETRIES; i++) {
                try {
                    lockCh = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    try {
                        lock = lockCh.tryLock();
                    } catch (OverlappingFileLockException ex) {
                        lock = null;
                    }
                    if (lock != null) {
                        break;
                    }
                    lockCh.close();
                    lockCh = null;
                } catch (IOException ex) {
                    log.warn("LOCK", "尝试获取 worker.lock 失败: " + Log.sanitize(String.valueOf(ex.getMessage())));
                }
                try {
                    Thread.sleep(LOCK_RETRY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (lock == null) {
                log.info("LOCK", "已有活跃 worker 持有 worker.lock（重试 " + LOCK_RETRIES + " 次未获得）；本进程退出 0，由持有者处理队列");
                return 0;
            }
            String lockInfo = ProcessHandle.current().pid() + "\n" + System.currentTimeMillis() + "\n";
            try {
                lockCh.truncate(0);
                lockCh.position(0);
                lockCh.write(ByteBuffer.wrap(lockInfo.getBytes(StandardCharsets.UTF_8)));
                lockCh.force(true);
            } catch (IOException ex) {
                log.warn("LOCK", "写 worker.lock 信息失败（忽略）: " + Log.sanitize(String.valueOf(ex.getMessage())));
            }
            log.info("LOCK", "已获得 worker.lock（pid=" + ProcessHandle.current().pid() + "）");

            // ---- 串行队列：反复扫描 active op，按 createdAtMs 升序 ----
            int processed = 0;
            while (true) {
                List<ArchiveOp> active = ArchiveStore.listActive(opts.gameDir);
                if (active.isEmpty()) {
                    break;
                }
                ArchiveOp op = active.get(0);
                log.info("QUEUE", "处理 active op(" + active.size() + " 个排队中): save=" + op.saveName() + " mode=" + op.mode()
                        + " phase=" + op.phase() + " seq=" + op.seq() + " createdAtMs=" + op.createdAtMs());
                ArchiveEngine.Outcome outcome = engine.process(op);
                processed++;
                if (outcome == ArchiveEngine.Outcome.SOFT) {
                    log.warn("QUEUE", "op=" + op.saveName() + " 软失败/超时：保持 active 退出，等待下次续跑");
                    break;
                }
                // 安全阀：若终态处理后仍 active（异常状态），退出避免空转。
                ArchiveOp again = ArchiveStore.readFile(ArchiveStore.opFile(opts.gameDir, Path.of(op.repoPath())));
                if (again != null && again.active()) {
                    log.warn("QUEUE", "op=" + op.saveName() + " 处理后仍为 active（phase=" + again.phase() + "）；退出等待续跑");
                    break;
                }
            }
            log.info("DONE", "worker 队列处理结束：本次处理 " + processed + " 个 op；无待办/软失败退出 0");
            if (opts.dwellSeconds > 0) {
                try {
                    Thread.sleep(opts.dwellSeconds * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            return 0;
        } catch (RuntimeException ex) {
            if (log != null) {
                log.error("FATAL", "未预期异常: " + ex.getClass().getSimpleName() + ": " + Log.sanitize(String.valueOf(ex.getMessage())));
            } else {
                err.println("未预期异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            return 1;
        } finally {
            if (lock != null) {
                try {
                    lock.release();
                } catch (IOException ignored) {
                    // 忽略。
                }
            }
            if (lockCh != null) {
                try {
                    lockCh.close();
                } catch (IOException ignored) {
                    // 忽略。
                }
            }
            if (tray != null) {
                try {
                    tray.close();
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
            if (log != null) {
                try {
                    log.close();
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
        }
    }
}
