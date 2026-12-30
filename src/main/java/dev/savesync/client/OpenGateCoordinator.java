package dev.savesync.client;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOptions;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncState;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveRemote;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.ArchiveGatePolicy;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.GateTiming;
import dev.savesync.mod.OpenPolicy;
import dev.savesync.mod.PendingPush;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.SyncSettings;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * 「打开受管世界前自动拉取」的客户端协调器（仅在客户端加载）。
 *
 * <p>与 {@code dev.savesync.mixin.WorldOpenFlowsMixin} 配合：
 * <ol>
 *   <li>Mixin 在 {@code WorldOpenFlows.openWorld(String, Runnable)} HEAD 调用 {@link #tryIntercept}；
 *       仅当存档是受管且 {@code enabled && autoPull} 时返回 true 并取消原版调用，切到 {@link SyncGateScreen}；</li>
 *   <li>后台（worker 线程）调用 core {@code startSync(SyncOptions.defaults())}；结果回主线程后：
 *       安全结果→放行；{@code NEEDS_CONFIRM}→按配置策略（confirm 时弹选择界面）；错误/分叉/拒绝→错误界面
 *       （重试 / 返回 / 仅白名单情形可离线跳过）；</li>
 *   <li>放行时先 {@code runtime.enterWorld(save, offline)} 置 worldActive=true，再以重入标记重调同一个
 *       {@code openWorld}（Mixin 见重入标记直接放行原版逻辑）；打开失败经 wrapped onFail 复位 worldActive；
 *       在线放行且原版 {@code openWorld} 返回正常后启动独立 helper 进程（离线跳过/autoPull=false 不启动）；</li>
 *   <li><b>20 秒门禁体验（{@code [git].startupTimeoutSeconds}）</b>：PROGRESS 阶段有倒计时/进度条/伪阶段（见
 *       {@link GateTiming}）；每次 {@code startPull} 用新 generation + 新截止时间；到点由 {@link #onTimeout}
 *       自动 {@code cancelRunning} 并显示“无法连接 GitHub”（重试/返回，不打开世界）；点“取消”先暂停计时并弹
 *       确认窗，确认后 {@code cancelRunning} 并返回列表；“继续等待”从暂停处继续倒计时；CONFIRM（CASE 2/4 用户选择）
 *       与 ERROR 阶段不计时；取消/超时后迟到结果按 generation/cancelled 丢弃，绝不进入世界或残留 worldActive。</li>
 * </ol>
 *
 * <p><b>不卡死保证：</b>所有入口 try/catch；任何异常/不支持的情况都放行原版或不阻塞主线程；
 * 取消/离线跳过/超时均有明确出口；同步仅发生在世界未打开时。
 */
public final class OpenGateCoordinator {
    /** 重入标记：放行后重调 openWorld 时，Mixin 不再拦截（仅主线程）。 */
    private static final ThreadLocal<Boolean> BYPASS = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 工具类，禁止实例化。 */
    private OpenGateCoordinator() {
    }

    /**
     * 一次打开世界门禁会话的状态。
     */
    public static final class Session {
        /** 原版 WorldOpenFlows 实例（用于放行时重调 openWorld）。 */
        final WorldOpenFlows flows;
        /** 世界目录名（LevelSummary.getLevelId()）。 */
        final String worldName;
        /** 原版 onFail 回调（取消/打开失败时刷新列表）。 */
        final Runnable onFail;
        /** 点击“玩”之前的界面（取消时返回）。 */
        final Screen previousScreen;
        /** 受管存档条目。 */
        final ScannedSave save;
        /** 是否已取消（忽略后续后台结果；取消/超时/正常结束时置位）。 */
        boolean cancelled;
        /** 是否离线跳过（不同步进入；退出后不自动 push、不启动 helper）。 */
        boolean offline;
        /** 请求代次：新的拉取请求递增；旧结果被忽略。 */
        int generation;
        /** 最近一次阻塞结果（用于离线跳过前的安全复核；可为 null）。 */
        SyncResult lastResult;
        /** 单次 PROGRESS 的总超时（秒）与毫秒（来自 [git].startupTimeoutSeconds；每次 startPull 重新读取）。 */
        int timeoutSeconds = GateTiming.DEFAULT_STARTUP_TIMEOUT_SECONDS;
        /** 单次 PROGRESS 的总超时（毫秒）。 */
        long timeoutMs = GateTiming.DEFAULT_STARTUP_TIMEOUT_SECONDS * 1000L;
        /** 当前 PROGRESS 的截止纳秒时间；0 = 未计时/已暂停/已离开 PROGRESS（CONFIRM/ERROR/结束）。 */
        long deadlineNanos;
        /** 暂停计时（取消确认窗）时保存的剩余纳秒；选“继续等待”时据此恢复。 */
        long pausedRemainingNanos;
        /** 取消确认窗是否正在显示（防重入/防 tick 超时）。 */
        boolean dialogOpen;

        /**
         * 构造会话。
         *
         * @param flows          原版流程对象
         * @param worldName      世界目录名
         * @param onFail         原版失败回调
         * @param previousScreen 之前界面
         * @param save           受管存档
         */
        Session(WorldOpenFlows flows, String worldName, Runnable onFail, Screen previousScreen, ScannedSave save) {
            this.flows = flows;
            this.worldName = worldName;
            this.onFail = onFail;
            this.previousScreen = previousScreen;
            this.save = save;
        }
    }

    /**
     * 由 Mixin 在 {@code openWorld} 的 HEAD 调用（主线程，必须极快、无阻塞 I/O）。
     *
     * <p>返回 true 表示已接管（原版调用被取消，正在显示同步界面）；false 表示放行原版。
     *
     * @param flows     原版 WorldOpenFlows 实例
     * @param worldName 世界目录名
     * @param onFail    原版 onFail 回调
     * @return true=已拦截，false=放行
     */
    public static boolean tryIntercept(WorldOpenFlows flows, String worldName, Runnable onFail) {
        try {
            if (Boolean.TRUE.equals(BYPASS.get())) {
                return false;
            }
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime == null || runtime.isClosed()) {
                return false;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || worldName == null || worldName.isBlank()) {
                return false;
            }
            Path saveDir = mc.gameDirectory.toPath().resolve("saves").resolve(worldName).toAbsolutePath().normalize();
            ScannedSave save = runtime.managedByDir(saveDir);
            if (save == null) {
                // 未受管 / 未扫描到（例如缓存尚未就绪）：安全降级——不拦截、不 pull，原版照常打开。
                return false;
            }
            // T16+T14 门禁顺序：⓪ 活跃 archive op（Block，最高优先，任何开关都挡）→ ① journal CANCEL_PENDING →
            // ② 活跃 helper 冲突 → ③ 未完成 journal → ④ 归档序号远端预检（仅 archive.enabled && 原门禁会运行；异步）→ ⑤ 原同步门禁。
            // ⓪①②③ 都在 startSync / openWorld 之前；是数据完整性闸门：即使 autoPull=false 或 enabled=false 也会检查。
            ArchiveOp activeArchive = null;
            try {
                activeArchive = runtime.archiveOp(save);
            } catch (Throwable t) {
                activeArchive = null;
            }
            if (ArchiveGatePolicy.shouldBlock(activeArchive)) {
                Session archiveSession = new Session(flows, worldName, onFail, mc.screen, save);
                archiveSession.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
                archiveSession.timeoutMs = archiveSession.timeoutSeconds * 1000L;
                runtime.logWarn("发现活跃归档重开操作（不 startSync、不 openWorld，显示归档进行中界面）：[" + save.name() + "] "
                        + ArchiveGatePolicy.modeLabel(activeArchive.mode()) + "，阶段=" + ArchiveGatePolicy.phaseLabel(activeArchive.phase())
                        + "，seq=" + activeArchive.seq() + "，reservedSeq=" + activeArchive.reservedSeq()
                        + "，tag=" + activeArchive.tagName() + "；归档/覆盖期间不可进入、不可打断");
                mc.setScreen(new ArchiveBlockScreen(archiveSession, activeArchive));
                return true;
            }
            PushJournal.Plan journal = null;
            try {
                journal = runtime.readPushJournal(save);
            } catch (Throwable t) {
                journal = null;
            }
            // ① 上次取消尚未完成（CANCEL_PENDING 优先于活跃 helper 冲突：此时 journal 尚未确认取消）。
            if (journal != null && PendingPush.needsCancelPendingScreen(journal)) {
                Session cancelSession = new Session(flows, worldName, onFail, mc.screen, save);
                cancelSession.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
                cancelSession.timeoutMs = cancelSession.timeoutSeconds * 1000L;
                runtime.logWarn("发现上次取消尚未完成的分片推送（journal phase=CANCEL_PENDING；"
                        + PendingPush.cancelSummary(journal) + "）：显示“上次取消尚未完成”界面，暂不进入（不 startSync、不 openWorld）：["
                        + save.name() + "]");
                mc.setScreen(new PendingPushScreen(cancelSession, journal, true));
                return true;
            }
            // ② 活跃写者 helper 冲突（T14：PUSHING/SYNC_BEGIN/GAME_EXITED 无论 gamePid；本进程自己的 WAITING 不算）。
            try {
                HelperIpc.State blocking = runtime.blockingHelperState(save);
                if (blocking != null) {
                    Session conflictSession = new Session(flows, worldName, onFail, mc.screen, save);
                    conflictSession.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
                    conflictSession.timeoutMs = conflictSession.timeoutSeconds * 1000L;
                    runtime.logWarn("发现后台同步 helper 正在处理该存档（不 startSync、不 openWorld，先显示冲突界面）：["
                            + save.name() + "] " + HelperConflict.summary(blocking, System.currentTimeMillis()));
                    mc.setScreen(new HelperConflictScreen(conflictSession, blocking));
                    return true;
                }
            } catch (Throwable t) {
                // 冲突检查异常：记录并继续按原门禁（旧版无 state 的 helper 本就不会产生冲突；不能因此卡死打开世界）。
                try {
                    runtime.logWarn("后台 helper 冲突检查异常（按原门禁继续）："
                            + t.getClass().getSimpleName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                    // 忽略。
                }
            }
            // ③ 无活跃 helper，但存在未完成的分片推送 journal（ACTIVE/TIMED_OUT/INTERRUPTED/FAILED）。
            if (journal != null && PendingPush.needsUnfinishedScreen(journal)) {
                Session pendingSession = new Session(flows, worldName, onFail, mc.screen, save);
                pendingSession.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
                pendingSession.timeoutMs = pendingSession.timeoutSeconds * 1000L;
                runtime.logWarn("发现未完成的分片推送（journal phase=" + journal.phase() + "；" + PendingPush.summary(journal)
                        + "）：无活跃 helper，显示“分片推送未完成”界面（不 startSync、不 openWorld）：[" + save.name() + "]");
                mc.setScreen(new PendingPushScreen(pendingSession, journal, false));
                return true;
            }
            // ④ T16 归档序号远端预检：仅在 archive.enabled 且原门禁会运行（autoPullEnabled）时异步进行；
            // 不阻塞渲染线程；失败/超时交回原同步门禁（其 20s 检查会显示连接错误/超时），绝不直接 openWorld。
            try {
                boolean gateWillRun = runtime.autoPullEnabled();
                boolean archiveOn = runtime.settings().archiveEnabled();
                if (ArchiveGatePolicy.shouldPrecheck(archiveOn, gateWillRun)) {
                    Session preSession = new Session(flows, worldName, onFail, mc.screen, save);
                    preSession.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
                    preSession.timeoutMs = preSession.timeoutSeconds * 1000L;
                    mc.setScreen(new ArchiveCheckingScreen(preSession));
                    return true;
                }
            } catch (Throwable t) {
                try {
                    runtime.logWarn("归档序号预检调度异常（按原门禁继续）：" + t.getClass().getSimpleName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                    // 忽略。
                }
            }
            if (!runtime.autoPullEnabled()) {
                // 无 journal 未完成/冲突且未启用自动拉取：不拦截、不 startSync、不启动 helper；原版直接打开（保留进程内 autoPush 兜底）。
                return false;
            }
            Session session = new Session(flows, worldName, onFail, mc.screen, save);
            // 读取本次门禁的更新检查超时预算（[git].startupTimeoutSeconds，默认 20，有效 5–300）。
            session.timeoutSeconds = GateTiming.clampTimeoutSeconds(runtime.settings().startupTimeoutSeconds());
            session.timeoutMs = session.timeoutSeconds * 1000L;
            openNormalSyncGate(session, mc);
            return true;
        } catch (Throwable t) {
            // 任何异常都必须放行，绝不卡死游戏。
            log("打开世界门禁异常（已安全放行原版流程）：" + t);
            BYPASS.remove();
            return false;
        }
    }

    /**
     * 发起一次后台拉取（由门禁界面初始化或用户选择/重试触发）。
     *
     * <p>每次调用：generation 递增、读取最新 {@code startupTimeoutSeconds} 并以“现在 + 预算”重置 deadline；排队中的旧任务若在
     * 开始前发现 generation 已变/已取消则直接跳过（不会在超时/取消后偷偷触碰存档）。
     *
     * @param session 会话
     * @param screen  门禁界面
     * @param options core 同步选项
     */
    static void startPull(Session session, SyncGateScreen screen, SyncOptions options) {
        if (session.cancelled) {
            return;
        }
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime == null || runtime.isClosed()) {
            session.deadlineNanos = 0L;
            screen.showError("SaveSync 不可用", "运行时已关闭；未修改存档。请返回后重试。", null);
            return;
        }
        SyncSettings live = runtime.settings();
        session.timeoutSeconds = GateTiming.clampTimeoutSeconds(live.startupTimeoutSeconds());
        session.timeoutMs = session.timeoutSeconds * 1000L;
        final int generation = ++session.generation;
        session.pausedRemainingNanos = 0L;
        session.deadlineNanos = GateTiming.newDeadlineNanos(System.nanoTime(), session.timeoutSeconds);
        boolean choosing = options.dirtyDecision != DirtyDecision.ASK || options.force;
        screen.showProgress(choosing ? "正在应用所选策略并重新校验…" : "正在检查并同步存档…",
                choosing
                        ? "后台重新 fetch 并核对最新状态；不会在世界打开期间改动存档。"
                        : "后台连接远端并评估本地/远端状态；世界尚未打开，可随时取消。");
        runtime.submit("打开前同步", session.save.path(), () -> {
            // 排队中的旧任务：若开始执行前已被取消/超时/被新 generation 取代，直接跳过（绝不触碰存档）。
            if (session.cancelled || session.generation != generation) {
                return;
            }
            SyncResult result = null;
            String error = null;
            try {
                result = runtime.pullBlocking(session.save, options);
            } catch (Throwable t) {
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
                runtime.logError("打开前同步异常：" + error);
            }
            final SyncResult finalResult = result;
            final String finalError = error;
            try {
                Minecraft.getInstance().execute(() -> handleResult(session, screen, generation, finalResult, finalError));
            } catch (Throwable t) {
                runtime.logError("无法把同步结果回传主线程：" + t);
            }
        });
    }

    /**
     * 主线程处理一次拉取结果（仅当 generation 匹配、未取消且界面仍是本门禁时生效）。
     *
     * @param session    会话
     * @param screen     门禁界面
     * @param generation 请求代次
     * @param result     core 结果（可能 null）
     * @param error      异常信息（可能 null）
     */
    private static void handleResult(Session session, SyncGateScreen screen, int generation,
                                     SyncResult result, String error) {
        if (session.cancelled || generation != session.generation) {
            // 已取消/已超时/已被新请求取代：迟到结果直接丢弃，绝不进入世界。
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != screen) {
            // 界面已被替换（用户离开）：不再自动打开世界。
            session.cancelled = true;
            session.deadlineNanos = 0L;
            return;
        }
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime == null) {
            session.deadlineNanos = 0L;
            screen.showError("SaveSync 不可用", "运行时已关闭；未修改存档。", null);
            return;
        }
        if (error != null || result == null) {
            session.deadlineNanos = 0L;
            screen.showError("同步发生异常", "未能完成同步：" + (error == null ? "未知错误" : error)
                    + "\n默认不会进入世界。可重试、返回，或显式选择离线跳过（不同步进入）。", null);
            return;
        }
        OpenPolicy.Action action = OpenPolicy.decide(result.outcome, result.enterWorldAllowed);
        if (action == OpenPolicy.Action.PROCEED) {
            session.deadlineNanos = 0L;
            session.pausedRemainingNanos = 0L;
            if (OpenPolicy.warnsAfterProceed(result.outcome)) {
                runtime.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name() + "] " + result.message);
            }
            proceed(session, screen, result);
            return;
        }
        if (action == OpenPolicy.Action.NEEDS_CONFIRM) {
            SyncSettings settings = runtime.settings();
            DirtyDecision configured = settings.decisionFor(result.state);
            if (configured != DirtyDecision.ASK) {
                boolean destructive = configured == DirtyDecision.FORCE_MERGE
                        || configured == DirtyDecision.OVERWRITE_LOCAL;
                if (destructive) {
                    runtime.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name()
                            + "] 配置的 dirty 策略为 " + configured + "（危险显式配置），正在按配置执行："
                            + "本地未提交改动可能被合并或覆盖。");
                }
                // 自动重拉：startPull 会重置 deadline 与 generation。
                startPull(session, screen, SyncOptions.of(configured));
                return;
            }
            // CASE 2/4 等用户选择：用户交互阶段不计时（清 deadline；选定后 startPull 重新计时）。
            session.deadlineNanos = 0L;
            session.pausedRemainingNanos = 0L;
            screen.showConfirm(result);
            return;
        }
        // BLOCKED：进入错误阶段（不计时）。
        session.deadlineNanos = 0L;
        session.pausedRemainingNanos = 0L;
        session.lastResult = result;
        if (result.outcome == SyncOutcome.ERROR && result.errorCode == SyncErrorCode.BUSY) {
            SaveSyncRuntime rt = SaveSyncRuntime.get();
            if (rt != null) {
                rt.logWarn("打开前同步未完成：上一操作仍在收尾（BUSY），可稍候重试 [" + session.save.name() + "]");
            }
        }
        screen.showError(blockedTitle(result), blockedDetail(result), result);
    }

    /**
     * 用户在确认界面选择「强制合并（stash→reset→stash pop）」。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onConfirmForceMerge(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        startPull(session, screen, SyncOptions.of(DirtyDecision.FORCE_MERGE));
    }

    /**
     * 用户在确认界面选择「保留本地并进入（不拉取）」。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onConfirmKeepLocal(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        startPull(session, screen, SyncOptions.of(DirtyDecision.KEEP_LOCAL));
    }

    /**
     * 用户在确认界面选择「覆盖本地（丢弃未提交改动）」——必须经过二次危险确认。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onConfirmOverwrite(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ConfirmScreen danger = new ConfirmScreen(confirmed -> {
            mc.setScreen(screen);
            if (confirmed && !session.cancelled) {
                startPull(session, screen, SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL));
            }
        },
                Component.literal("确认覆盖本地未提交改动？"),
                Component.literal("这会永久丢弃本存档中尚未提交的本地修改（包括新建筑与进度），并用远端版本替换。\n"
                        + "此操作不可撤销。仅在确认本地改动不再需要时继续。\n\n"
                        + "若只是暂时不想拉取，请返回并选择「保留本地并进入」。"),
                Component.literal("确认覆盖（丢弃本地改动）"),
                CommonComponents.GUI_CANCEL);
        mc.setScreen(danger);
    }

    /**
     * PROGRESS 阶段点击“取消”/按 Esc：暂停倒计时并弹出警告确认窗。
     *
     * <p>确认 → {@link #onCancel}（中止后台、返回列表、不打开世界）；“继续等待” → 从暂停处继续剩余倒计时（不重置预算）。
     * 确认窗显示期间不计时（不调用 tick）。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onCancelRequested(Session session, SyncGateScreen screen) {
        if (session.cancelled || session.dialogOpen) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        long now = System.nanoTime();
        if (session.deadlineNanos != 0L) {
            session.pausedRemainingNanos = Math.max(0L, session.deadlineNanos - now);
            session.deadlineNanos = 0L;
        }
        session.dialogOpen = true;
        ConfirmScreen confirm = new ConfirmScreen(confirmed -> {
            session.dialogOpen = false;
            if (session.cancelled) {
                return;
            }
            if (confirmed) {
                onCancel(session, screen);
            } else {
                // 继续等待：从暂停处继续倒计时（剩余为 0 时回到界面后 tick 会立即判定超时）。
                long remaining = session.pausedRemainingNanos;
                session.pausedRemainingNanos = 0L;
                session.deadlineNanos = remaining > 0L ? System.nanoTime() + remaining : System.nanoTime();
                mc.setScreen(screen);
            }
        },
                Component.literal("中止同步并返回存档列表？"),
                Component.literal("将中止本次更新检查/同步并返回存档列表，不会打开世界。\n"
                        + "若更新已应用，已完成的部分会保留在存档目录中（不会回滚）。\n\n"
                        + "选择“继续等待”可回到同步界面继续倒计时。"),
                Component.literal("中止并返回存档列表"),
                Component.literal("继续等待"));
        mc.setScreen(confirm);
    }

    /**
     * 错误阶段的「重试」：新 generation + 新截止时间（重新读取 startupTimeoutSeconds）；若上一操作仍在收尾（BUSY），
     * core 会返回 BUSY，错误界面会提示稍候再试，可反复重试，不卡死。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onRetry(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        session.offline = false;
        session.lastResult = null;
        startPull(session, screen, SyncOptions.defaults());
    }

    /**
     * 取消/返回：中止后台操作并回到之前的界面、调用原版 onFail 刷新列表；迟到结果按 cancelled/generation 丢弃。
     *
     * <p>用于：取消确认窗点“中止并返回存档列表”、CONFIRM 阶段“取消并返回存档列表”、ERROR 阶段“返回存档列表”。
     * 会调用 {@code runtime.cancelRunning(save)}（core 的 {@code SyncService.cancelRunning()}）中止在途 Git 操作。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onCancel(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        session.cancelled = true;
        session.generation++;
        session.deadlineNanos = 0L;
        session.pausedRemainingNanos = 0L;
        session.dialogOpen = false;
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime != null) {
            boolean cancelRequested = false;
            try {
                cancelRequested = runtime.cancelRunning(session.save.path());
            } catch (Throwable t) {
                runtime.logWarn("取消打开前同步时调用 cancelRunning 异常（忽略）：" + t.getClass().getSimpleName());
            }
            runtime.logInfo("打开前同步已取消（用户中止/返回）：[" + session.save.name()
                    + "] 已请求中止后台操作，cancelRunning=" + cancelRequested + "；不会进入世界");
        }
        returnToWorldList(session, screen);
    }

    /**
     * 超时处理（由 {@link SyncGateScreen#tick()} 在 PROGRESS 达到 deadline 时调用，仅一次）：
     * 清除 deadline、generation++ 使在途/迟到结果失效、调用 {@code cancelRunning} 中止当前网络操作，显示
     * “无法连接 GitHub”警告（重试/返回存档列表；不打开世界、不改存档）。不置 cancelled，允许从警告界面重试。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onTimeout(Session session, SyncGateScreen screen) {
        if (session.cancelled || session.dialogOpen || session.deadlineNanos == 0L) {
            return;
        }
        if (screen == null || !screen.isProgressPhase()) {
            session.deadlineNanos = 0L;
            return;
        }
        session.deadlineNanos = 0L;
        session.pausedRemainingNanos = 0L;
        // 使在途/迟到结果失效（handleResult 按 generation 丢弃）；不置 cancelled，允许重试。
        session.generation++;
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        boolean cancelRequested = false;
        if (runtime != null) {
            try {
                cancelRequested = runtime.cancelRunning(session.save.path());
            } catch (Throwable t) {
                runtime.logWarn("超时取消时调用 cancelRunning 异常（忽略）：" + t.getClass().getSimpleName());
            }
            runtime.logWarn("打开前更新检查超时（" + session.timeoutSeconds + " 秒）：已请求中止后台操作，cancelRunning="
                    + cancelRequested + "；不会打开世界 [" + session.save.name() + "]");
            runtime.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name() + "] 无法连接 GitHub："
                    + session.timeoutSeconds + " 秒内未完成更新检查，已中止本次同步；未打开世界。");
        }
        String detail = session.timeoutSeconds + " 秒内未完成更新检查，请检查网络后重试。\n"
                + "已自动中止本次更新检查（不会打开世界）。\n"
                + "若更新已应用，已完成的部分会保留在存档中；未完成的拉取不会生效。";
        if (!cancelRequested) {
            detail += "\n（后台操作可能仍在收尾；重试时若提示“上一操作仍在收尾（BUSY）”，请稍候再试。）";
        }
        screen.showError("无法连接 GitHub", detail, null);
    }

    /**
     * 冲突界面「等待（返回存档列表）」：<b>不取消</b>后台 helper，不进入世界，直接回到原界面并刷新列表。
     * 稍后重新点击该存档会重新检查 state：helper 终态/退出后自动放行（按原门禁）。
     *
     * @param session 会话
     */
    static void onConflictWait(Session session) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null) {
                HelperIpc.State st = runtime.readHelperState(session.save);
                runtime.logInfo("后台同步冲突：用户选择等待（不取消后台 helper、不进入世界），返回世界列表：["
                        + session.save.name() + "] " + HelperConflict.summary(st, System.currentTimeMillis()));
            }
        } catch (Throwable ignored) {
            // 日志失败不影响返回列表。
        }
        session.cancelled = true;
        returnToWorldList(session, null);
    }

    /**
     * 离开冲突界面并返回世界列表（不打开世界；已写入的取消请求仍由 helper 侧处理）。
     *
     * @param session 会话
     * @param reason  日志原因
     */
    static void onConflictLeave(Session session, String reason) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null) {
                runtime.logInfo("后台同步冲突：离开冲突界面（" + (reason == null ? "" : reason)
                        + "），返回世界列表（未打开世界）：[" + session.save.name() + "]");
            }
        } catch (Throwable ignored) {
            // 日志失败不影响返回列表。
        }
        session.cancelled = true;
        returnToWorldList(session, null);
    }

    /**
     * T14：离开“分片推送未完成 / 上次取消尚未完成”界面并返回世界列表（不打开世界、不 startSync）。
     *
     * @param session 会话
     * @param reason  日志原因（resume 已启动 / 取消推送完成 / 继续取消结果 / Esc 等）
     */
    static void onPendingPushLeave(Session session, String reason) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null && session != null && session.save != null) {
                runtime.logInfo("分片推送处理：离开界面并返回世界列表（未打开世界）：[" + session.save.name() + "] "
                        + (reason == null ? "" : reason));
            }
        } catch (Throwable ignored) {
            // 日志失败不影响返回列表。
        }
        if (session != null) {
            session.cancelled = true;
        }
        returnToWorldList(session, null);
    }

    /**
     * 打开原同步门禁（{@link SyncGateScreen}）：由原门禁路径或归档序号预检通过/失败后调用。
     * 新建会话或预检会话均可；{@code SyncGateScreen.init()} 会调用 {@link #startPull} 设置新的 generation 与 deadline。
     *
     * @param session 会话
     * @param mc      客户端
     */
    private static void openNormalSyncGate(Session session, Minecraft mc) {
        if (mc == null || session == null) {
            return;
        }
        session.cancelled = false;
        session.deadlineNanos = 0L;
        SyncGateScreen gate = new SyncGateScreen(session);
        mc.setScreen(gate);
    }

    /**
     * T16：启动归档序号远端预检（后台守护线程，不阻塞客户端主线程/渲染线程；只读 {@code ArchiveRemote.read}）。
     *
     * <p>结果回到客户端主线程 {@link #onArchivePrecheckResult}：若用户在等待期间取消/离开（session.cancelled 或
     * generation 变化/界面已不是本预检屏）→ 丢弃迟到结果，不打开世界、不 startSync、无 worldActive 残留。
     * 预检失败/异常 → 交回原同步门禁（其 fetch 的 20s 超时/连接错误流程照旧，不误开）。
     *
     * @param session 门禁会话
     * @param screen  预检等待界面
     */
    static void startArchivePrecheck(Session session, ArchiveCheckingScreen screen) {
        if (session == null || session.cancelled) {
            return;
        }
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        Minecraft mc = Minecraft.getInstance();
        if (runtime == null || mc == null) {
            return;
        }
        final int generation = ++session.generation;
        final ScannedSave save = session.save;
        final String branch = runtime.settings().branch();
        String tokenFileArg = null;
        try {
            Path tf = runtime.tokenProvider(runtime.settings()).resolveTokenFile();
            tokenFileArg = tf == null ? null : tf.toString();
        } catch (RuntimeException e) {
            tokenFileArg = null;
        }
        final String tokenArg = tokenFileArg;
        runtime.logInfo("归档序号预检开始（只读远端查询，后台线程；不下载内容、不阻塞渲染线程）：[" + save.name() + "] repo="
                + save.path() + " branch=" + branch);
        Thread t = new Thread(() -> {
            ArchiveRemote.RemoteInfo info = null;
            Throwable err = null;
            try {
                info = ArchiveRemote.read(save.path(), branch, tokenArg);
            } catch (Throwable e) {
                err = e;
            }
            final ArchiveRemote.RemoteInfo finfo = info;
            final Throwable ferr = err;
            try {
                mc.execute(() -> onArchivePrecheckResult(session, screen, generation, finfo, ferr));
            } catch (Throwable ignored) {
                // 客户端已关闭：忽略。
            }
        }, "savesync-archive-precheck");
        t.setDaemon(true);
        t.start();
    }

    /**
     * T16：归档序号预检结果（客户端主线程）。
     *
     * @param session    门禁会话
     * @param screen     预检等待界面
     * @param generation 发起预检时的 generation
     * @param info       远端信息（失败/异常时可能 null）
     * @param err        预检异常（可 null）
     */
    static void onArchivePrecheckResult(Session session, ArchiveCheckingScreen screen, int generation,
                                        ArchiveRemote.RemoteInfo info, Throwable err) {
        Minecraft mc = Minecraft.getInstance();
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (mc == null || runtime == null || session == null) {
            return;
        }
        if (session.cancelled || generation != session.generation || mc.screen != screen) {
            // 迟到结果：用户已取消/已离开（或界面已变）→ 丢弃；不打开世界、不 startSync、无 worldActive 残留。
            try {
                runtime.logInfo("归档序号预检结果迟到（已取消/界面已变化），丢弃：[" + session.save.name() + "] info="
                        + (info == null ? "null" : "seq=" + info.seq) + (err == null ? "" : " err=" + shortMsg(err)));
            } catch (Throwable ignored) {
                // 忽略。
            }
            return;
        }
        if (err != null || info == null) {
            runtime.logWarn("归档序号预检失败（交回原同步门禁/连接错误处理，不误开）：[" + session.save.name() + "] "
                    + (err == null ? "info=null" : shortMsg(err)));
            openNormalSyncGate(session, mc);
            return;
        }
        int localSeq;
        try {
            localSeq = ArchiveRemote.readLocalSeq(session.save.path());
        } catch (RuntimeException e) {
            localSeq = runtime.archiveLocalSeq(session.save);
        }
        SyncSettings live = runtime.settings();
        ArchiveGatePolicy.PrecheckOutcome outcome = ArchiveGatePolicy.precheck(live.archiveEnabled(), info.seq, localSeq,
                info.seqPresent);
        String remoteShort = info.mainSha == null ? "?" : (info.mainSha.length() <= 10 ? info.mainSha : info.mainSha.substring(0, 10));
        if (outcome == ArchiveGatePolicy.PrecheckOutcome.MISMATCH) {
            runtime.logWarn("归档序号不一致（远端已归档重开）：[" + session.save.name() + "] remoteSeq=" + info.seq
                    + "（seqPresent=" + info.seqPresent + "） localSeq=" + localSeq + " remoteMain=" + remoteShort
                    + " branch=" + live.branch() + " → 显示 ArchiveMismatchScreen（不 startSync、不 openWorld）");
            mc.setScreen(new ArchiveMismatchScreen(session, info.seq, localSeq, info.mainSha, live.branch()));
            return;
        }
        runtime.logInfo("归档序号预检通过（" + outcome + "）：[" + session.save.name() + "] remoteSeq=" + info.seq
                + "（seqPresent=" + info.seqPresent + "） localSeq=" + localSeq + " → 继续原同步门禁");
        openNormalSyncGate(session, mc);
    }

    /**
     * T16：预检等待界面取消（按钮/Esc/关闭）：cancelled=true、generation+1（使迟到预检结果失效），返回世界列表；
     * 不 startSync、不 openWorld、无 worldActive 残留。
     *
     * @param session 门禁会话
     */
    static void onArchiveCheckingCancel(Session session) {
        if (session == null) {
            return;
        }
        session.cancelled = true;
        session.generation++;
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null) {
                runtime.logInfo("归档序号预检：用户取消（返回存档列表），丢弃迟到结果、不打开世界：[" + session.save.name() + "]");
            }
        } catch (Throwable ignored) {
            // 日志失败不影响返回。
        }
        returnToWorldList(session, null);
    }

    /**
     * T16：从归档相关界面（Block / Mismatch / 预检取消）返回世界列表，不打开世界；置 cancelled 使迟到结果失效。
     *
     * @param session 门禁会话
     * @param reason  日志原因
     */
    static void onArchiveLeave(Session session, String reason) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null && session != null && session.save != null) {
                runtime.logInfo("归档重开门禁：离开界面并返回世界列表（未打开世界）：[" + session.save.name() + "] "
                        + (reason == null ? "" : reason));
            }
        } catch (Throwable ignored) {
            // 忽略。
        }
        if (session != null) {
            session.cancelled = true;
        }
        returnToWorldList(session, null);
    }

    /**
     * 异常短消息（日志用；脱敏由日志层处理）。
     *
     * @param t 异常
     * @return 简短说明
     */
    private static String shortMsg(Throwable t) {
        if (t == null) {
            return "";
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    /**
     * 错误界面的「仍要进入（不同步，不推荐）」：显式离线跳过；本次会话跳过自动 push 且不启动 helper。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onOfflineProceed(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        SyncResult last = session.lastResult;
        if (last == null || !OpenPolicy.allowsOfflineProceed(last.outcome, last.errorCode)) {
            // 安全复核：当前结果不允许离线跳过（BUSY/锁占用/写盘半完成/拒绝类等），忽略并提示重试或返回。
            try {
                Minecraft.getInstance().setScreen(screen);
                screen.showError("当前状态不允许离线跳过", "该结果可能仍有后台写盘/同步在占用此存档，"
                        + "或属于拒绝/半完成状态；为避免损坏存档，请重试或返回存档列表。", last);
            } catch (Throwable ignored) {
                // 保持原界面。
            }
            return;
        }
        session.offline = true;
        session.deadlineNanos = 0L;
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime != null) {
            runtime.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name()
                    + "] 已选择不同步直接进入：本次退出世界后不会自动推送（避免扩大分叉），也不会启动 helper；"
                    + "如需同步请在退出后手动 /savesync status / retry / push。");
            runtime.logInfo("离线跳过进入（不同步、不自动推送、不启动 helper）：[" + session.save.name() + "]");
        }
        proceed(session, screen, null);
    }

    /**
     * 放行：置 worldActive → 以重入标记重调原版 openWorld。打开失败时复位 worldActive 并显示错误界面；
     * 在线放行且原版 {@code openWorld} 调用返回正常后启动独立 helper（离线跳过不启动）。
     *
     * @param session 会话
     * @param screen  门禁界面
     * @param result  成功的 core 结果（离线跳过时为 null）
     */
    private static void proceed(Session session, SyncGateScreen screen, SyncResult result) {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        Minecraft mc = Minecraft.getInstance();
        if (runtime == null || mc == null) {
            screen.showError("SaveSync 不可用", "运行时已关闭；未打开世界。", result);
            return;
        }
        session.deadlineNanos = 0L;
        runtime.enterWorld(session.save.path(), session.offline);
        Runnable wrappedOnFail = () -> {
            try {
                runtime.abortEnterWorld(session.save.path());
            } catch (Throwable t) {
                log("复位 worldActive 失败：" + t);
            }
            try {
                if (session.onFail != null) {
                    session.onFail.run();
                }
            } catch (Throwable t) {
                log("原版 onFail 失败：" + t);
            }
        };
        BYPASS.set(Boolean.TRUE);
        try {
            session.flows.openWorld(session.worldName, wrappedOnFail);
            // 在线放行且原版 openWorld 调用返回正常：启动独立 helper（失败只记 warning，绝不影响进世界）。
            if (!session.offline) {
                try {
                    runtime.startHelperForWorld(session.save);
                } catch (Throwable t) {
                    runtime.logWarn("helper 启动接线异常（已忽略，保留进程内 autoPush 兜底）："
                            + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            BYPASS.remove();
            try {
                runtime.abortEnterWorld(session.save.path());
            } catch (Throwable ignored) {
                // 已尽力。
            }
            runtime.logError("打开世界失败（已复位 worldActive）：" + t);
            try {
                mc.setScreen(screen);
                screen.showError("打开世界失败", "原版打开流程抛出异常：" + t.getMessage()
                        + "\n已复位同步状态，未自动推送。可重试或返回存档列表。", null);
            } catch (Throwable ignored) {
                // 无法显示界面时由原版异常处理接管。
            }
        } finally {
            BYPASS.remove();
        }
    }

    /**
     * 回到点击“玩”之前的界面并调用原版 onFail 刷新列表（忽略后台结果）。
     *
     * @param session 会话
     * @param screen  门禁界面（null 时仅清理）
     */
    private static void returnToWorldList(Session session, SyncGateScreen screen) {
        Minecraft mc = Minecraft.getInstance();
        BYPASS.remove();
        try {
            if (mc != null) {
                if (session.previousScreen != null) {
                    mc.setScreen(session.previousScreen);
                } else {
                    mc.setScreen(null);
                }
            }
        } catch (Throwable t) {
            log("返回界面失败：" + t);
        }
        try {
            if (session.onFail != null) {
                session.onFail.run();
            }
        } catch (Throwable t) {
            log("调用原版 onFail 失败：" + t);
        }
    }

    /**
     * 阻塞结果的标题。
     *
     * @param result core 结果
     * @return 中文标题
     */
    private static String blockedTitle(SyncResult result) {
        if (OpenPolicy.isConnectionFailure(result.outcome, result.errorCode)) {
            return "无法连接 GitHub";
        }
        if (result.outcome == SyncOutcome.ERROR && result.errorCode == SyncErrorCode.BUSY) {
            return "上一同步操作仍在收尾（BUSY）";
        }
        if (result.state == SyncState.DIVERGED) {
            return "本地与远端已分叉（禁止自动重置）";
        }
        if (result.outcome == SyncOutcome.BLOCKED_WORLD_OPEN) {
            return "存档正被占用或世界状态未释放";
        }
        if (result.outcome == SyncOutcome.BUSY) {
            return "已有同步操作正在进行";
        }
        if (result.outcome == SyncOutcome.REFUSED_PUSH_BLOCKED) {
            return "公开/禁写仓库：拒绝同步";
        }
        if (result.outcome == SyncOutcome.REFUSED_NOT_MANAGED) {
            return "不是受管仓库：拒绝同步";
        }
        return "无法安全同步此存档";
    }

    /**
     * 阻塞结果的详细说明。
     *
     * @param result core 结果
     * @return 中文详情
     */
    private static String blockedDetail(SyncResult result) {
        StringBuilder sb = new StringBuilder();
        if (OpenPolicy.isConnectionFailure(result.outcome, result.errorCode)) {
            sb.append("无法连接 GitHub：更新检查失败（网络连接失败或超时），请检查网络后重试。\n");
        } else if (result.outcome == SyncOutcome.ERROR && result.errorCode == SyncErrorCode.BUSY) {
            sb.append("上一个同步操作尚未完全退出（BUSY）；请稍候再点“重试”（会重新计时并重新检查），不会卡死。\n");
        }
        if (result.message != null && !result.message.isBlank()) {
            sb.append(result.message);
        }
        if (!result.warnings.isEmpty()) {
            for (String w : result.warnings) {
                sb.append("\n⚠ ").append(w);
            }
        }
        sb.append("\n\n默认不会进入世界，也不会再改动存档。你可以重试或返回存档列表。");
        if (OpenPolicy.allowsOfflineProceed(result.outcome, result.errorCode)) {
            sb.append("若明确知情，也可选择「仍要进入（不同步）」——该选择本次退出后不会自动推送，也不会启动 helper，"
                    + "下次同步前请先手动处理。");
        } else {
            sb.append("当前结果不允许离线跳过（避免在仍有后台写盘/半完成状态时打开世界）。");
        }
        if (result.errorCode != null && result.errorCode != SyncErrorCode.NONE) {
            sb.append("\n错误码：").append(result.errorCode);
        }
        return sb.toString();
    }

    /**
     * 记录错误日志（不抛异常）。
     *
     * @param message 消息
     */
    private static void log(String message) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime != null) {
                runtime.logError(message);
            }
        } catch (Throwable ignored) {
            // 日志失败不影响放行。
        }
    }
}
