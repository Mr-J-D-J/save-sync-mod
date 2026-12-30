package dev.savesync.helper;

import dev.savesync.core.Log;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncConfig;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncService;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SaveSync 独立 post-exit 提交/推送助手（纯 Java，无 Minecraft/NeoForge 依赖；T9+T13+T14）。
 *
 * <p><b>用途</b>：由模组在受管世界打开时另起独立进程（{@code java -cp <savesync.jar> dev.savesync.helper.PushHelperMain ...}），
 * 监控游戏进程（{@code --parent-pid}）而不占用游戏线程；父进程退出后执行一次
 * {@link SyncService#autoPush(PushProgress)}，并通过系统托盘右下角通知结果（无托盘时回退日志）。</p>
 *
 * <p><b>总超时</b>（{@code --timeout-seconds}，默认 3600）：<b>从实际开始同步（父进程退出 / --resume 启动）起算，
 * 不含 WAITING_FOR_GAME_EXIT</b>。到点调用 {@link SyncService#cancelRunning()} 中止当前 Git/后续批次；autoPush
 * 返回后：若已成功 → journal COMPLETED / 正常成功；否则 journal TIMED_OUT、state 终态 FAILED、通知
 * “后台推送超时，未完成批次已保留”、退出 1。helper 所有终态均自行退出（WAITING 除外，等待父进程）。</p>
 *
 * <p><b>推送 journal</b>（{@code --journal-file}，默认 {@code <repo>/.git/savesync/push-journal.json}，见 {@link PushJournal}）：
 * 开始同步时置 ACTIVE；每批 commit 后写 COMMITTED+sha；push 成功后写 PUSHED+pushedAtMs；成功→COMPLETED、
 * 超时→TIMED_OUT、非取消失败→FAILED、外部中断→INTERRUPTED。{@code --resume} 不等待父进程（仍要求
 * {@code --parent-pid}=当前游戏 pid；启动即写 state phase=PUSHING，随后 journal=ACTIVE），沿用旧 runId 与
 * PUSHED/COMMITTED 批，先补推未推提交，再提交剩余工作区改动并分批推送；已 PUSHED 的提交不会再推。</p>
 *
 * <p><b>取消 IPC</b>（{@code --state-dir} + {@link HelperIpc}）：<b>WAITING</b> 阶段收到取消 → 不执行 autoPush、
 * 不改 journal、state=CANCELLED、ack=CANCELLED、exit 0。<b>同步进行中</b>（GAME_EXITED/SYNC_BEGIN/PUSHING）
 * 收到取消 → 立即 journal=CANCEL_PENDING、反复调用 {@code cancelRunning()}；估算时限
 * {@link HelperTimeouts#cancelSeconds(long)}(remainingBytes) 内完成：成功→journal COMPLETED + state DONE/NO_CHANGES
 * + ack ALREADY_DONE + exit 0；失败/被取消→journal CANCELLED + state CANCELLED + ack CANCELLED + exit 0；
 * 超过时限仍未完成 → journal 保持 CANCEL_PENDING、ack CANCEL_FAILED、state 终态 FAILED、通知“取消超时，
 * 尚未确认完成；未完成批次已保留”、helper 自行退出 1（下次模组提示“继续取消”）。已推批次不撤回（不 force）；
 * 只中止当前/后续批次；本地提交/工作区保留。</p>
 *
 * <p><b>退出码</b>：{@code 0}=成功（含无需推送）或经 control 请求的取消；{@code 1}=非取消失败/超时/取消未确认/
 * 外部中断；{@code 2}=参数/配置非法；{@code 3}=未预期内部错误。托盘失败永不影响退出码。</p>
 *
 * <p><b>token 安全</b>：token 只从 {@code --token-env}/{@code --token-file} 读取，经 {@link SyncConfig#tokenSupplier}
 * 由 core 通过 {@code GIT_CONFIG_VALUE_*} 环境变量注入 git 子进程；不进入 argv、日志、通知、state/ack/journal、
 * remote URL 或 {@code .git/config}。</p>
 *
 * <p><b>并发</b>：无跨进程文件锁/单实例锁；单实例/去重由调用方（模组）负责；两个 helper 并发时先到者推送成功，
 * 后到者通常 noChanges 或 push 被拒（本地保留），不丢提交、不 force。</p>
 */
public final class PushHelperMain {
    /** 退出码：成功（含无需推送）或经 control 请求的取消。 */
    public static final int EXIT_OK = 0;
    /** 退出码：非取消失败/超时/取消未确认/外部中断（本地提交/工作区保留）。 */
    public static final int EXIT_SYNC_FAILED = 1;
    /** 退出码：参数/配置非法。 */
    public static final int EXIT_USAGE = 2;
    /** 退出码：未预期内部错误。 */
    public static final int EXIT_INTERNAL = 3;

    private PushHelperMain() {
    }

    /**
     * 进程入口：执行并以退出码 {@code System.exit(code)}。stdout/stderr 统一 UTF-8。
     *
     * @param args CLI 参数
     */
    public static void main(String[] args) {
        PrintStream out;
        PrintStream err;
        try {
            out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
            err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        } catch (RuntimeException ex) {
            out = System.out;
            err = System.err;
        }
        int code = run(args, out, err);
        try {
            out.flush();
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        try {
            err.flush();
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        System.exit(code);
    }

    /**
     * 可测试/可嵌入入口：执行一次 helper 流程并返回退出码（不调用 {@code System.exit}）。
     *
     * @param args 原始 CLI 参数
     * @param out  控制台输出（日志镜像）
     * @param err  错误输出（用法错误/日志或 state 打开失败）
     * @return 退出码（0/1/2/3）
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        String[] a = args == null ? new String[0] : args;
        for (String s : a) {
            if ("--help".equals(s) || "-h".equals(s)) {
                out.println(HelperOptions.usage());
                out.flush();
                return EXIT_OK;
            }
        }
        HelperOptions opt;
        try {
            opt = HelperOptions.parse(a);
        } catch (HelperOptions.UsageException ex) {
            err.println("错误: " + ex.getMessage());
            err.println();
            err.println(HelperOptions.usage());
            err.flush();
            return EXIT_USAGE;
        }
        HelperLog log;
        try {
            log = new HelperLog(opt.logFile, out);
        } catch (IOException ex) {
            err.println("错误: 无法打开日志文件 " + opt.logFile + "（" + ex.getMessage() + "）");
            err.flush();
            return EXIT_USAGE;
        }
        Log.setSink(log::coreLine);

        final Thread mainThread = Thread.currentThread();
        final AtomicReference<SyncService> serviceRef = new AtomicReference<>();
        final AtomicReference<JournalTracker> trackerRef = new AtomicReference<>();
        final AtomicBoolean timeoutFired = new AtomicBoolean(false);
        final Path journalFile = opt.effectiveJournalFile().toAbsolutePath().normalize();
        TrayNotifier tray = null;
        HelperState state = null;
        Thread watcher = null;
        Thread timeoutThread = null;
        SyncService svc = null;
        int exit = EXIT_INTERNAL;
        try {
            log.info(null, "helper started pid=" + ProcessHandle.current().pid() + " parentPid=" + opt.parentPid
                    + " repo=" + opt.repo + " branch=" + opt.branch + " intervalSeconds=" + opt.intervalSeconds
                    + " tray=" + opt.tray + " dwellSeconds=" + opt.dwellSeconds + " timeoutSeconds="
                    + opt.timeoutSeconds + " resume=" + opt.resume + " journalFile=" + journalFile
                    + " logFile=" + opt.logFile + " stateDir=" + opt.stateDir);
            try {
                tray = new TrayNotifier(opt.tray, log);
            } catch (Throwable t) {
                log.warn(null, "托盘初始化异常（忽略，回退日志）: " + t.getClass().getSimpleName());
                tray = null;
            }

            // ---- IPC：state + cancel watcher（仅当 --state-dir 给出）----
            final String ipcKey;
            if (opt.stateDir != null) {
                ipcKey = HelperIpc.repoKey(opt.repo);
                try {
                    String initialPhase = opt.resume ? HelperIpc.PHASE_PUSHING : HelperIpc.PHASE_WAITING_FOR_GAME_EXIT;
                    String initialMsg = opt.resume ? "立即续推（--resume，跳过等待游戏退出）"
                            : "等待游戏退出（后台同步助手已启动）";
                    state = new HelperState(opt.stateDir, ipcKey, opt.repo, opt.parentPid, log, initialPhase, initialMsg);
                } catch (IOException | RuntimeException ex) {
                    log.error(null, "初始化 IPC 状态失败: " + ex.getClass().getSimpleName() + " - "
                            + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 300));
                    err.println("错误: 无法初始化 IPC 状态目录 " + opt.stateDir + "（" + ex.getMessage() + "）");
                    exit = EXIT_USAGE;
                    return exit;
                }
                log.info(null, "ipc enabled key=" + ipcKey + " stateFile=" + HelperIpc.stateFile(opt.stateDir, ipcKey)
                        + " controlFile=" + HelperIpc.controlFile(opt.stateDir, ipcKey)
                        + " ackFile=" + HelperIpc.ackFile(opt.stateDir, ipcKey));
                if (opt.resume) {
                    // resume：state（PUSHING）已先落盘 → 再置 journal ACTIVE，随后立即同步；不写 WAITING。
                    trackerRef.set(new JournalTracker(journalFile, opt.repo, opt.branch, true, log));
                }
                final HelperState st = state;
                final TrayNotifier trayRef = tray;
                watcher = new Thread(() -> watchCancelRequests(opt, ipcKey, st, log, trayRef, serviceRef, trackerRef,
                        mainThread), "savesync-helper-cancel-watcher");
                watcher.setDaemon(true);
                watcher.start();
            } else {
                ipcKey = null;
                if (opt.resume) {
                    trackerRef.set(new JournalTracker(journalFile, opt.repo, opt.branch, true, log));
                }
            }

            boolean resume = opt.resume;
            if (!resume) {
                notifyInfo(tray, "SaveSync", "游戏运行中，退出后将自动提交并推送存档。");

                // ---- 监控父进程 ----
                Instant parentStart = ParentWatch.startInstant(opt.parentPid);
                boolean alive = ParentWatch.isAlive(opt.parentPid, parentStart);
                if (alive) {
                    log.info("WAIT", "parentPid=" + opt.parentPid + " alive; waiting for exit (intervalSeconds="
                            + opt.intervalSeconds + ", parentStart=" + parentStart + ")");
                    ParentWatch.waitForExit(opt.parentPid, opt.intervalSeconds, parentStart, null);
                } else {
                    log.info("WAIT", "parentPid=" + opt.parentPid + " already exited at startup; syncing immediately"
                            + " (parentStart=" + parentStart + ")");
                }

                // 等待阶段被 control 取消：watcher 已写终态 CANCELLED + ack CANCELLED 并中断本线程；journal 不动。
                if (state != null && state.isFinal()) {
                    Thread.interrupted();
                    log.info("CANCELLED", "cancel handled while waiting for game exit; phase=" + state.phase()
                            + "; autoPush not executed; journal unchanged");
                    notifyInfo(tray, "SaveSync", "后台同步已取消。");
                    exit = EXIT_OK;
                    dwell(tray, opt, log);
                    return exit;
                }
                if (alive && Thread.currentThread().isInterrupted()) {
                    // 非 control 的外部中断（例如进程被结束）：不执行同步，写终态避免遗留非终态 state。
                    log.warn("WAIT", "helper interrupted while waiting for parentPid=" + opt.parentPid
                            + "; exiting without sync");
                    Thread.interrupted();
                    if (state != null) {
                        state.finish(HelperIpc.PHASE_CANCELLED, "helper 在等待游戏退出期间被中断，未执行同步", null);
                    }
                    exit = EXIT_OK;
                    return exit;
                }

                log.info("GAME_EXITED", "parentPid=" + opt.parentPid + " is no longer alive");
                if (state != null) {
                    boolean moved = state.transition(HelperIpc.PHASE_GAME_EXITED, "游戏已退出，正在准备提交并推送存档…");
                    if (!moved && state.isFinal()) {
                        // 极小窗口：父进程退出与 control 取消同时发生，watcher 已按 WAITING 取消收尾。
                        Thread.interrupted();
                        log.info("CANCELLED", "cancel handled at game-exit boundary; phase=" + state.phase()
                                + "; autoPush not executed");
                        notifyInfo(tray, "SaveSync", "后台同步已取消。");
                        exit = EXIT_OK;
                        dwell(tray, opt, log);
                        return exit;
                    }
                    if (state.isCancelRequested()) {
                        cancelJournalBeforeSync(journalFile, trackerRef, log);
                        state.finish(HelperIpc.PHASE_CANCELLED, "已取消后台推送（尚未开始 autoPush）", null);
                        state.writePendingAck(HelperIpc.ACK_CANCELLED, "已取消：尚未开始 autoPush");
                        log.info("CANCELLED", "cancel request arrived before autoPush started; autoPush skipped");
                        notifyInfo(tray, "SaveSync", "后台同步已取消。");
                        exit = EXIT_OK;
                        dwell(tray, opt, log);
                        return exit;
                    }
                }
                notifyInfo(tray, "SaveSync", "游戏已退出，正在提交并推送存档…");
            } else {
                // ---- resume：跳过等待父进程，立即续推 ----
                log.info("RESUME", "resume=true; skipping parent wait; parentPid=" + opt.parentPid
                        + " (current game process); journal=" + journalFile);
                if (state != null) {
                    if (state.isFinal()) {
                        Thread.interrupted();
                        log.info("CANCELLED", "resume cancelled before sync; phase=" + state.phase());
                        notifyInfo(tray, "SaveSync", "后台同步已取消。");
                        exit = EXIT_OK;
                        dwell(tray, opt, log);
                        return exit;
                    }
                    if (state.isCancelRequested()) {
                        cancelJournalBeforeSync(journalFile, trackerRef, log);
                        state.finish(HelperIpc.PHASE_CANCELLED, "已取消后台推送（尚未开始 autoPush）", null);
                        state.writePendingAck(HelperIpc.ACK_CANCELLED, "已取消：尚未开始 autoPush");
                        log.info("CANCELLED", "cancel request arrived before resume autoPush; autoPush skipped");
                        notifyInfo(tray, "SaveSync", "后台同步已取消。");
                        exit = EXIT_OK;
                        dwell(tray, opt, log);
                        return exit;
                    }
                }
                notifyInfo(tray, "SaveSync", "正在继续推送未完成的分片…");
            }

            // ---- token（仅在内存；不写日志/argv/配置/state/journal）----
            String token = TokenSource.load(opt.tokenEnv, opt.tokenFile);
            if (token != null) {
                Log.registerSecret(token);
            }
            log.info(null, "tokenSource=" + TokenSource.describe(opt.tokenEnv, opt.tokenFile, token)
                    + " tokenPresent=" + (token != null)
                    + (opt.tokenFile == null ? "" : " tokenFileExists=" + Files.isRegularFile(opt.tokenFile))
                    + (token == null ? " (env " + opt.tokenEnv + " 为空/缺失，且未从 token-file 读到有效行；本地远程不受影响)" : ""));

            // ---- 构建配置 ----
            SyncConfig cfg;
            try {
                final String tokenForSupplier = token;
                cfg = opt.toSyncConfig(tokenForSupplier == null ? null : () -> tokenForSupplier);
            } catch (IllegalArgumentException ex) {
                log.error(null, "配置非法: " + Log.sanitize(ex.getMessage()));
                JournalTracker jt0 = trackerRef.get();
                if (jt0 != null) {
                    jt0.finishPhase(PushJournal.PHASE_FAILED, "配置非法：" + Log.sanitize(ex.getMessage()));
                }
                if (state != null) {
                    state.finish(HelperIpc.PHASE_FAILED, "配置非法：" + Log.sanitize(ex.getMessage()), null);
                    if (state.isCancelRequested()) {
                        state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消失败：配置非法，同步未开始");
                    }
                }
                notifyError(tray, "SaveSync 配置错误", "helper 配置非法：" + Log.sanitize(ex.getMessage()));
                exit = EXIT_USAGE;
                return exit;
            }
            for (String w : cfg.configWarnings) {
                log.warn(null, "configWarning: " + w);
            }

            // ---- journal：fresh 在开始实际同步时新建 ACTIVE（覆盖旧 journal）；resume 已在上面建立 ----
            JournalTracker tracker = trackerRef.get();
            if (tracker == null) {
                tracker = new JournalTracker(journalFile, opt.repo, opt.branch, false, log);
                trackerRef.set(tracker);
            }

            // ---- 总超时定时器：从实际开始同步起算（resume 从启动即计时；不含 WAITING）----
            timeoutThread = startTimeoutThread(opt.timeoutSeconds, state, serviceRef, timeoutFired, log);

            log.info("SYNC_BEGIN", "autoPush branch=" + cfg.branch + " chunkThreshold=" + cfg.chunkThresholdBytes
                    + " chunkSize=" + cfg.chunkSizeBytes + " pushBatchBytes=" + cfg.pushBatchBytes
                    + " pushBatchMaxFiles=" + cfg.pushBatchMaxFiles + " allowedRemotes=" + cfg.allowedRemotes.size()
                    + " pushBlocked=" + cfg.pushBlockedRemotes.size() + " allowPublic=" + cfg.allowPublicRemoteSync
                    + " timeoutSeconds=" + opt.timeoutSeconds + " resume=" + resume);
            svc = new SyncService(cfg);
            serviceRef.set(svc);
            if (state != null) {
                state.transition(HelperIpc.PHASE_SYNC_BEGIN, "正在提交并推送存档…");
                state.transition(HelperIpc.PHASE_PUSHING, "正在提交并推送存档（autoPush 进行中）…");
                log.info("PUSHING", "autoPush 执行中（取消请求将调用 SyncService.cancelRunning）；commits/batches 结果在终态写入");
                if (state.isCancelRequested()) {
                    tracker.finishPhase(PushJournal.PHASE_CANCELLED, "已取消后台推送（尚未开始 autoPush）");
                    state.finish(HelperIpc.PHASE_CANCELLED, "已取消后台推送（尚未开始 autoPush）", null);
                    state.writePendingAck(HelperIpc.ACK_CANCELLED, "已取消：尚未开始 autoPush");
                    log.info("CANCELLED", "cancel request arrived just before autoPush; autoPush skipped");
                    notifyInfo(tray, "SaveSync", "后台同步已取消。");
                    exit = EXIT_OK;
                    dwell(tray, opt, log);
                    return exit;
                }
            }
            if (timeoutFired.get()) {
                log.error("SYNC_FAILED", "总超时到达（" + opt.timeoutSeconds + "s）但 autoPush 尚未开始；不执行 autoPush");
                tracker.finishPhase(PushJournal.PHASE_TIMED_OUT, "总超时（" + opt.timeoutSeconds + "s）到达，尚未开始 autoPush");
                if (state != null) {
                    state.finish(HelperIpc.PHASE_FAILED, "后台推送超时（" + opt.timeoutSeconds
                            + "s），未完成批次已保留", null);
                }
                notifyError(tray, "SaveSync 推送超时", "后台推送超时，未完成批次已保留，可稍后重试。");
                exit = EXIT_SYNC_FAILED;
                return exit;
            }
            PushResult r;
            try {
                r = svc.autoPush(tracker);
            } catch (Throwable t) {
                log.error("SYNC_FAILED", "autoPush 抛出未预期异常: " + t.getClass().getName() + ": "
                        + Log.truncate(Log.sanitize(String.valueOf(t.getMessage())), 800));
                boolean cancelReq = state != null && state.isCancelRequested();
                boolean timedOutHere = timeoutFired.get();
                tracker.finishPhase(timedOutHere ? PushJournal.PHASE_TIMED_OUT : PushJournal.PHASE_FAILED,
                        "autoPush 未预期异常（" + (cancelReq ? "取消请求中" : timedOutHere ? "超时" : "非取消")
                                + "）；本地文件未删除，可稍后重试");
                if (state != null) {
                    state.finish(cancelReq ? HelperIpc.PHASE_CANCELLED : HelperIpc.PHASE_FAILED,
                            "autoPush 出现未预期异常；本地文件未删除，可稍后重试", null);
                    if (cancelReq) {
                        state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消失败：autoPush 异常结束，本地提交保留");
                    }
                }
                notifyError(tray, "SaveSync 同步失败", "同步出现未预期错误；本地文件未删除，可稍后重试。");
                exit = EXIT_INTERNAL;
                return exit;
            }
            if (timeoutThread != null) {
                timeoutThread.interrupt();
            }

            // ---- 结果处理 ----
            log.info("SYNC_DONE", "success=" + r.success + " noChanges=" + r.noChanges + " errorCode=" + r.errorCode
                    + " commitsCreated=" + r.commitsCreated + " batchesPlanned=" + r.batchesPlanned
                    + " batchesPushed=" + r.batchesPushed + " pendingPushed=" + r.pendingPushed
                    + " pendingRemaining=" + r.pendingRemaining + " elapsedMs=" + r.elapsedMs
                    + " localHead=" + shortSha(r.localHead) + " remoteHead=" + shortSha(r.remoteHead));
            log.info("SYNC_DONE", "message=" + oneLine(Log.sanitize(r.message)));
            for (String w : r.warnings) {
                log.warn(null, "syncWarning: " + w);
            }
            boolean cancelRequested = state != null && state.isCancelRequested();
            boolean timedOut = timeoutFired.get();
            boolean nothing = r.noChanges || (r.commitsCreated == 0 && r.pendingPushed == 0);
            SyncErrorCode code = r.errorCode == null ? SyncErrorCode.UNKNOWN : r.errorCode;
            if (r.success) {
                exit = EXIT_OK;
                String finalPhase = nothing ? HelperIpc.PHASE_NO_CHANGES : HelperIpc.PHASE_DONE;
                String finalMsg;
                if (nothing) {
                    finalMsg = "无需推送（存档已是最新）";
                    log.info("SYNC_OK", "noChanges=true pushedCommits=0");
                } else {
                    int total = r.commitsCreated + r.pendingPushed;
                    log.info("SYNC_OK", "noChanges=false commitsCreated=" + r.commitsCreated
                            + " pendingPushed=" + r.pendingPushed + " pushedCommits=" + total);
                    StringBuilder body = new StringBuilder();
                    if (r.commitsCreated > 0) {
                        body.append("已提交并推送 ").append(r.commitsCreated).append(" 个提交");
                    }
                    if (r.pendingPushed > 0) {
                        if (body.length() > 0) {
                            body.append("，");
                        }
                        body.append("补推 ").append(r.pendingPushed).append(" 个遗留提交");
                    }
                    finalMsg = body + "。";
                }
                tracker.complete();
                if (state != null) {
                    state.finish(finalPhase, finalMsg, r);
                    if (cancelRequested) {
                        state.writePendingAck(HelperIpc.ACK_ALREADY_DONE, "后台同步已完成（" + finalPhase
                                + "），取消请求到达时已无未完成同步");
                    }
                }
                if (cancelRequested) {
                    log.info("CANCELLED", "cancel requested but autoPush already succeeded; ack=ALREADY_DONE phase="
                            + finalPhase + " commitsCreated=" + r.commitsCreated + " pendingPushed=" + r.pendingPushed);
                }
                if (timedOut) {
                    log.info("TIMEOUT", "timeout fired but autoPush already succeeded; journal=COMPLETED (success wins)");
                }
                if (nothing) {
                    notifyInfo(tray, "SaveSync", cancelRequested ? "后台同步已完成：存档已是最新，无需推送。" : "存档已是最新，无需推送。");
                } else {
                    notifyInfo(tray, "SaveSync 同步完成", finalMsg + (cancelRequested ? "（取消请求到达时已完成）" : ""));
                }
            } else if (cancelRequested) {
                boolean confirmed = state.cancelConfirmed() || r.errorCode == SyncErrorCode.CANCELLED;
                if (r.outcomeUnknown) {
                    // E2E 修复后的诚实路径：进程树已清理但 ls-remote/跟踪引用都无法确认远端状态（如网络/认证失败）。
                    // 不得宣称“已取消/远端未更新”：journal 保持 CANCEL_PENDING、ack=CANCEL_FAILED、state FAILED。
                    log.error("SYNC_FAILED", "取消后远端状态未确认（对账失败）；不宣称已取消: errorCode=" + code
                            + " commitsCreated=" + r.commitsCreated + " pendingRemaining=" + r.pendingRemaining
                            + "; journal=CANCEL_PENDING ack=CANCEL_FAILED exit=1; message="
                            + oneLine(Log.truncate(Log.sanitize(r.message), 500)));
                    tracker.markCancelPending();
                    tracker.finishPhase(PushJournal.PHASE_CANCEL_PENDING,
                            "取消未确认：远端状态无法对账（ls-remote/跟踪引用不可用）；未完成批次已保留，下次可继续取消");
                    state.finish(HelperIpc.PHASE_FAILED,
                            "取消未确认：远端状态无法对账；未完成批次已保留（journal=CANCEL_PENDING）", r);
                    state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消未确认：远端状态无法对账，下次可继续取消");
                    notifyError(tray, "SaveSync 取消未确认", "取消未确认：远端状态无法对账；未完成批次已保留，可稍后继续取消。");
                    exit = EXIT_SYNC_FAILED;
                } else if (confirmed) {
                    log.info("CANCELLED", "autoPush cancelled by control request; errorCode=" + code
                            + " commitsCreated=" + r.commitsCreated + " batchesPushed=" + r.batchesPushed
                            + " pendingPushed=" + r.pendingPushed + " pendingRemaining=" + r.pendingRemaining
                            + "; localCommitsKept=true");
                    tracker.finishPhase(PushJournal.PHASE_CANCELLED, "已取消后台推送；已推批次与本地提交保留（" + code + "）");
                    state.finish(HelperIpc.PHASE_CANCELLED, "已取消后台推送；已推批次与本地提交保留，可稍后重试（"
                            + code + "）", r);
                    state.writePendingAck(HelperIpc.ACK_CANCELLED, "已取消后台推送；已推批次与本地提交保留（"
                            + r.commitsCreated + " 个本地提交已保留）");
                    notifyInfo(tray, "SaveSync", "已取消后台推送；已推批次与本地提交保留。");
                    exit = EXIT_OK;
                } else {
                    log.error("SYNC_FAILED", "cancel requested but cancelRunning not confirmed; autoPush failed"
                            + " errorCode=" + code + " commitsCreated=" + r.commitsCreated + " pendingRemaining="
                            + r.pendingRemaining + "; ack=CANCEL_FAILED");
                    tracker.finishPhase(PushJournal.PHASE_FAILED, "同步失败（取消请求未能中止，" + code + "）："
                            + oneLine(Log.truncate(Log.sanitize(r.message), 240)));
                    state.finish(HelperIpc.PHASE_FAILED, "同步失败（取消请求未能中止，本地提交保留）："
                            + oneLine(Log.truncate(Log.sanitize(r.message), 240)), r);
                    state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消失败：同步已以错误结束（" + code
                            + "），本地提交保留，可稍后重试");
                    notifyError(tray, "SaveSync 同步失败", "本地提交已保留，可稍后重试（" + code + "）。");
                    exit = EXIT_SYNC_FAILED;
                }
            } else if (timedOut) {
                log.error("SYNC_FAILED", "总超时（" + opt.timeoutSeconds + "s）到达，autoPush 未完成: errorCode=" + code
                        + " commitsCreated=" + r.commitsCreated + " batchesPushed=" + r.batchesPushed
                        + " pendingRemaining=" + r.pendingRemaining + "; journal=TIMED_OUT");
                tracker.finishPhase(PushJournal.PHASE_TIMED_OUT, "总超时（" + opt.timeoutSeconds + "s）；" + code
                        + "；已推 " + r.batchesPushed + "/" + r.batchesPlanned + " 批");
                if (state != null) {
                    state.finish(HelperIpc.PHASE_FAILED, "后台推送超时（" + opt.timeoutSeconds
                            + "s），未完成批次已保留（已推 " + r.batchesPushed + "/" + r.batchesPlanned + " 批）"
                            + (r.outcomeUnknown ? "；远端状态未确认（对账失败）" : ""), r);
                }
                notifyError(tray, "SaveSync 推送超时", "后台推送超时，未完成批次已保留（" + code
                        + "）；可稍后重试或重新进入存档继续推送。");
                exit = EXIT_SYNC_FAILED;
            } else if (r.errorCode == SyncErrorCode.CANCELLED) {
                log.error("SYNC_FAILED", "autoPush 被外部中断（非 control 取消/非超时）; journal=INTERRUPTED errorCode="
                        + code + " commitsCreated=" + r.commitsCreated + " pendingRemaining=" + r.pendingRemaining);
                tracker.finishPhase(PushJournal.PHASE_INTERRUPTED, "同步被外部中断；" + code + "；已推 "
                        + r.batchesPushed + "/" + r.batchesPlanned + " 批");
                if (state != null) {
                    state.finish(HelperIpc.PHASE_CANCELLED, "同步被中断；未完成批次与本地提交已保留，可稍后重试", r);
                }
                notifyInfo(tray, "SaveSync", "同步被中断；未完成批次与本地提交已保留。");
                exit = EXIT_SYNC_FAILED;
            } else {
                log.error("SYNC_FAILED", "errorCode=" + code + " pendingRemaining=" + r.pendingRemaining
                        + " commitsCreated=" + r.commitsCreated + " pendingPushed=" + r.pendingPushed
                        + " localCommitsKept=true; message=" + oneLine(Log.truncate(Log.sanitize(r.message), 800)));
                tracker.finishPhase(PushJournal.PHASE_FAILED, code + ": " + oneLine(Log.truncate(Log.sanitize(r.message), 300)));
                if (state != null) {
                    state.finish(HelperIpc.PHASE_FAILED, "同步失败，本地提交已保留（" + code + "）："
                            + oneLine(Log.truncate(Log.sanitize(r.message), 300)), r);
                }
                String body = "本地提交已保留，可稍后重试（" + code + "）："
                        + oneLine(Log.truncate(Log.sanitize(r.message), 140));
                notifyError(tray, "SaveSync 同步失败", body);
                exit = EXIT_SYNC_FAILED;
            }
            dwell(tray, opt, log);
            return exit;
        } catch (Throwable t) {
            exit = exit == EXIT_USAGE ? EXIT_USAGE : EXIT_INTERNAL;
            try {
                log.error(null, "未预期异常: " + t.getClass().getName() + ": "
                        + Log.truncate(Log.sanitize(String.valueOf(t.getMessage())), 800));
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                JournalTracker jt = trackerRef.get();
                if (jt != null) {
                    jt.finishPhase(PushJournal.PHASE_FAILED, "helper 出现未预期错误；本地文件未删除，可稍后重试");
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                if (state != null && !state.isFinal()) {
                    boolean cancelReq = state.isCancelRequested();
                    state.finish(HelperIpc.PHASE_FAILED, "helper 出现未预期错误；本地文件未删除，可稍后重试", null);
                    if (cancelReq) {
                        state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消失败：helper 异常结束，本地提交保留");
                    }
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                notifyError(tray, "SaveSync 同步失败", "helper 出现未预期错误；本地文件未删除，可稍后重试。");
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            return exit;
        } finally {
            if (timeoutThread != null) {
                timeoutThread.interrupt();
            }
            if (watcher != null) {
                watcher.interrupt();
                try {
                    watcher.join(900L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                if (svc != null) {
                    svc.close();
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                if (tray != null) {
                    tray.close();
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                if (state != null) {
                    state.close();
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            try {
                JournalTracker jt = trackerRef.get();
                if (jt != null) {
                    jt.close();
                }
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            Log.resetSink();
            try {
                log.info("DONE", "exitCode=" + exit + " traySupported=" + (tray != null && tray.supported()));
            } catch (RuntimeException ignored) {
                // 忽略。
            }
            log.close();
        }
    }

    /**
     * 同步尚未开始时被取消：若有 tracker（resume 或已建）→ journal 置 CANCELLED；否则若磁盘已有旧未完成
     * journal → markCancelled（无文件则无操作）。
     */
    private static void cancelJournalBeforeSync(Path journalFile, AtomicReference<JournalTracker> trackerRef,
                                                HelperLog log) {
        try {
            JournalTracker jt = trackerRef.get();
            if (jt != null) {
                jt.finishPhase(PushJournal.PHASE_CANCELLED, "已取消后台推送（尚未开始 autoPush）");
            } else {
                PushJournal.markCancelled(journalFile, "已取消后台推送（尚未开始同步）");
            }
        } catch (RuntimeException ex) {
            log.warn(null, "更新 journal 失败（已忽略）: " + ex.getClass().getSimpleName());
        }
    }

    /**
     * 总超时 daemon：sleep 到点后置 {@code timeoutFired}，重试调用 {@link SyncService#cancelRunning()} 直到确认
     * 或 autoPush 已结束（由主流程根据 timeoutFired + 结果写 journal TIMED_OUT / 成功优先）。
     */
    private static Thread startTimeoutThread(int timeoutSeconds, HelperState state,
                                              AtomicReference<SyncService> serviceRef, AtomicBoolean timeoutFired,
                                              HelperLog log) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(Math.max(1, timeoutSeconds) * 1000L);
            } catch (InterruptedException e) {
                return;
            }
            if (state != null && state.isFinal()) {
                return;
            }
            timeoutFired.set(true);
            log.warn("TIMEOUT", "总超时到达（" + timeoutSeconds + "s）；调用 cancelRunning 中止当前/后续批次 …");
            boolean confirmed = false;
            for (int i = 0; i < 40; i++) {
                if (state != null && state.isFinal()) {
                    break;
                }
                SyncService cur = serviceRef.get();
                boolean ok = false;
                try {
                    if (cur != null) {
                        ok = cur.cancelRunning();
                    }
                } catch (RuntimeException ex) {
                    log.warn("TIMEOUT", "cancelRunning 异常（将重试）: " + ex.getClass().getSimpleName());
                }
                if (ok) {
                    confirmed = true;
                    break;
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException e) {
                    return;
                }
            }
            log.warn("TIMEOUT", confirmed ? "cancelRunning confirmed after timeout"
                    : "timeout cancel not confirmed (autoPush may have finished)");
        }, "savesync-helper-timeout");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * daemon 取消监听线程（250–500ms，实际 300ms）：处理 control cancel 请求；同步进行中时立即把 journal 置
     * CANCEL_PENDING 并调用 cancelRunning；估算取消时限内未完成则强制收尾（CANCEL_PENDING + ack CANCEL_FAILED +
     * state FAILED + 自行 halt 退出 1，下次模组可“继续取消”）。
     */
    private static void watchCancelRequests(HelperOptions opt, String key, HelperState state, HelperLog log,
                                            TrayNotifier tray, AtomicReference<SyncService> serviceRef,
                                            AtomicReference<JournalTracker> trackerRef, Thread mainThread) {
        String lastHandled = null;
        long cancelDeadlineMs = 0L;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (cancelDeadlineMs > 0L) {
                    if (state.isFinal()) {
                        cancelDeadlineMs = 0L;
                    } else if (System.currentTimeMillis() > cancelDeadlineMs) {
                        forceCancelTimeout(state, log, tray, trackerRef);
                        return;
                    }
                }
                HelperIpc.Control ctl = HelperIpc.readControl(opt.stateDir, key);
                if (ctl != null && !ctl.requestId().equals(lastHandled)) {
                    // 旧会话残留：requestedAtMs 早于本次 helper 的 startedAtMs（例如取消确认后立即 --resume 时，
                    // 上一轮取消的 control.json 仍在 state-dir；或取消后很快新开 helper）。必须忽略，
                    // 否则会把旧取消当成新请求（T14 L-01 实锤：--resume 被旧 control 再次取消、journal 停在 CANCELLED）。
                    // 模组在 helper 写出 state 之后才写 control → 合法请求 requestedAtMs >= startedAtMs。
                    if (ctl.requestedAtMs() > 0 && ctl.requestedAtMs() < state.startedAtMs()) {
                        lastHandled = ctl.requestId();
                        log.info("CANCEL", "ignored stale control requestId=" + ctl.requestId()
                                + " requestedAtMs=" + ctl.requestedAtMs() + " startedAtMs=" + state.startedAtMs());
                    } else if (!HelperIpc.ACTION_CANCEL.equals(ctl.action())) {
                        lastHandled = ctl.requestId();
                        try {
                            HelperIpc.writeAck(opt.stateDir, key, new HelperIpc.Ack(ctl.requestId(),
                                    HelperIpc.ACK_NOT_RUNNING, "不支持的 action，未执行取消",
                                    System.currentTimeMillis()));
                        } catch (IOException ignored) {
                            // 回执失败不致命。
                        }
                        log.warn("CANCEL", "unsupported control action=" + Log.truncate(Log.sanitize(ctl.action()), 40)
                                + " requestId=" + ctl.requestId() + "; ack=NOT_RUNNING");
                    } else {
                        lastHandled = ctl.requestId();
                        log.info("CANCEL", "control cancel received requestId=" + ctl.requestId()
                                + " phase=" + state.phase());
                        HelperState.CancelOutcome out = state.onCancelRequest(ctl.requestId());
                        if (out == HelperState.CancelOutcome.WAIT_CANCELLED) {
                            // 等待阶段：state 已终态 CANCELLED + ack CANCELLED；journal 不动；中断主线程等待。
                            mainThread.interrupt();
                        } else if (out == HelperState.CancelOutcome.RUNNING_CANCEL) {
                            JournalTracker jt = trackerRef.get();
                            if (jt != null) {
                                jt.markCancelPending();
                                log.info("CANCEL", "journal phase=CANCEL_PENDING requestId=" + ctl.requestId());
                            }
                            if (cancelDeadlineMs == 0L) {
                                long budgetMs = jt != null ? jt.cancelBudgetMs()
                                        : HelperTimeouts.cancelSeconds(0L) * 1000L;
                                cancelDeadlineMs = System.currentTimeMillis() + budgetMs;
                                log.info("CANCEL", "cancel budget=" + (budgetMs / 1000L)
                                        + "s (HelperTimeouts.cancelSeconds(remainingBytes)); will exit 1 with "
                                        + "CANCEL_PENDING+CANCEL_FAILED if unfinished");
                            }
                            // 反复尝试 cancelRunning，直到确认或 autoPush 已结束（覆盖启动边界窗口）。
                            boolean confirmed = false;
                            for (int attempt = 0; attempt < 20 && !state.isFinal(); attempt++) {
                                SyncService cur = serviceRef.get();
                                boolean ok = false;
                                try {
                                    if (cur != null) {
                                        ok = cur.cancelRunning();
                                    }
                                } catch (RuntimeException ex) {
                                    log.warn("CANCEL", "cancelRunning 异常（将重试）: " + ex.getClass().getSimpleName());
                                }
                                if (ok) {
                                    confirmed = true;
                                    break;
                                }
                                try {
                                    Thread.sleep(100L);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                            state.noteCancelConfirmed(confirmed);
                            log.info("CANCEL", confirmed ? "cancelRunning confirmed for requestId=" + ctl.requestId()
                                    : "cancelRunning not confirmed (autoPush may have finished) requestId=" + ctl.requestId());
                        } else if (out == HelperState.CancelOutcome.ALREADY_DONE) {
                            log.info("CANCEL", "request arrived after sync already finished (phase=" + state.phase()
                                    + "); ack=ALREADY_DONE");
                        }
                    }
                }
            } catch (RuntimeException ex) {
                // watcher 自身异常不得终止监听。
            }
            try {
                Thread.sleep(HelperIpc.CONTROL_POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * 取消估算时限已过但 autoPush 仍未返回：journal 保持 CANCEL_PENDING、ack=CANCEL_FAILED、state 终态 FAILED、
     * 通知后自行退出（halt 1）。下次模组据此显示“继续取消并返回”。
     */
    private static void forceCancelTimeout(HelperState state, HelperLog log, TrayNotifier tray,
                                           AtomicReference<JournalTracker> trackerRef) {
        String msg = "取消超时，尚未确认完成；未完成批次已保留（journal=CANCEL_PENDING），下次可继续取消";
        try {
            JournalTracker jt = trackerRef.get();
            if (jt != null) {
                jt.markCancelPending();
                jt.finishPhase(PushJournal.PHASE_CANCEL_PENDING, msg);
            }
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        try {
            log.error("CANCEL_TIMEOUT", msg);
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        try {
            state.finish(HelperIpc.PHASE_FAILED, msg, null);
            state.writePendingAck(HelperIpc.ACK_CANCEL_FAILED, "取消超时：尚未确认完成，下次可继续取消");
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        try {
            notifyError(tray, "SaveSync 取消超时", "取消超时，尚未确认完成；未完成批次已保留。");
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        // 给托盘 EDT 一点时间显示（同时让日志刷盘）；随后直接终止进程（autoPush 线程若仍卡住也一并结束）。
        try {
            Thread.sleep(350L);
        } catch (InterruptedException ignored) {
            // 忽略。
        }
        try {
            log.info("DONE", "exitCode=1 traySupported=" + (tray != null && tray.supported())
                    + " forcedCancelTimeout=true");
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        log.close();
        Runtime.getRuntime().halt(EXIT_SYNC_FAILED);
    }

    /** 最终通知后按需停留：--tray true 且 --dwell-seconds > 0 时生效（托盘不可用时仅完成收尾停留）。 */
    private static void dwell(TrayNotifier tray, HelperOptions opt, HelperLog log) {
        if (tray != null && opt.tray && opt.dwellSeconds > 0) {
            log.info("DWELL", "waiting " + opt.dwellSeconds + "s (traySupported=" + tray.supported()
                    + ", dwellSeconds=" + opt.dwellSeconds + ")");
            try {
                Thread.sleep(opt.dwellSeconds * 1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void notifyInfo(TrayNotifier tray, String title, String body) {
        if (tray == null) {
            return;
        }
        try {
            tray.info(title, body);
        } catch (Throwable ignored) {
            // 通知失败绝不影响同步/退出码。
        }
    }

    private static void notifyError(TrayNotifier tray, String title, String body) {
        if (tray == null) {
            return;
        }
        try {
            tray.error(title, body);
        } catch (Throwable ignored) {
            // 通知失败绝不影响同步/退出码。
        }
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s*\\R\\s*", " | ").trim();
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "(none)";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }
}
