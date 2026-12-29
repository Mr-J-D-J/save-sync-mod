package dev.savesync.client;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncState;
import dev.savesync.mod.OpenPolicy;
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
 *       （重试 / 返回 / 离线跳过）；</li>
 *   <li>放行时先 {@code runtime.enterWorld(save, offline)} 置 worldActive=true，再以重入标记重调同一个
 *       {@code openWorld}（Mixin 见重入标记直接放行原版逻辑）；打开失败经 wrapped onFail 复位 worldActive。</li>
 * </ol>
 *
 * <p><b>不卡死保证：</b>所有入口 try/catch；任何异常/不支持的情况都放行原版或不阻塞主线程；
 * 取消/离线跳过均有明确出口；同步仅发生在世界未打开时。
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
        /** 是否已取消（忽略后续后台结果）。 */
        boolean cancelled;
        /** 是否离线跳过（不同步进入；退出后不自动 push）。 */
        boolean offline;
        /** 请求代次：新的拉取请求递增，旧结果被忽略。 */
        int generation;
        /** 最近一次阻塞结果（用于离线跳过前的安全复核；可为 null）。 */
        SyncResult lastResult;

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
            if (runtime == null || runtime.isClosed() || !runtime.autoPullEnabled()) {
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
            Session session = new Session(flows, worldName, onFail, mc.screen, save);
            SyncGateScreen screen = new SyncGateScreen(session);
            mc.setScreen(screen);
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
     * @param session 会话
     * @param screen  门禁界面
     * @param options core 同步选项
     */
    static void startPull(Session session, SyncGateScreen screen, dev.savesync.core.SyncOptions options) {
        if (session.cancelled) {
            return;
        }
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime == null || runtime.isClosed()) {
            screen.showError("SaveSync 不可用", "运行时已关闭；未修改存档。请返回后重试。", null);
            return;
        }
        final int generation = ++session.generation;
        boolean choosing = options.dirtyDecision != DirtyDecision.ASK || options.force;
        screen.showProgress(choosing ? "正在应用所选策略并重新校验…" : "正在同步存档…",
                choosing
                        ? "后台重新 fetch 并核对最新状态；不会在世界打开期间改动存档。"
                        : "后台连接远端并评估本地/远端状态；世界尚未打开，可随时取消。");
        runtime.submit("打开前同步", session.save.path(), () -> {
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
     * 主线程处理一次拉取结果。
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
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != screen) {
            // 界面已被替换（用户离开）：不再自动打开世界。
            session.cancelled = true;
            return;
        }
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime == null) {
            screen.showError("SaveSync 不可用", "运行时已关闭；未修改存档。", null);
            return;
        }
        if (error != null || result == null) {
            screen.showError("同步发生异常", "未能完成同步：" + (error == null ? "未知错误" : error)
                    + "\n默认不会进入世界。可重试、返回，或显式选择离线跳过（不同步进入）。", null);
            return;
        }
        OpenPolicy.Action action = OpenPolicy.decide(result.outcome, result.enterWorldAllowed);
        if (action == OpenPolicy.Action.PROCEED) {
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
                startPull(session, screen, dev.savesync.core.SyncOptions.of(configured));
                return;
            }
            screen.showConfirm(result);
            return;
        }
        // BLOCKED
        session.lastResult = result;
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
        startPull(session, screen, dev.savesync.core.SyncOptions.of(DirtyDecision.FORCE_MERGE));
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
        startPull(session, screen, dev.savesync.core.SyncOptions.of(DirtyDecision.KEEP_LOCAL));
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
                startPull(session, screen, dev.savesync.core.SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL));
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
     * 错误界面的「重试」。
     *
     * @param session 会话
     * @param screen  门禁界面
     */
    static void onRetry(Session session, SyncGateScreen screen) {
        if (session.cancelled) {
            return;
        }
        session.offline = false;
        startPull(session, screen, dev.savesync.core.SyncOptions.defaults());
    }

    /**
     * 取消/返回：回到之前的界面并调用原版 onFail 刷新列表；忽略后台结果。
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
        Minecraft mc = Minecraft.getInstance();
        BYPASS.remove();
        try {
            if (session.previousScreen != null) {
                mc.setScreen(session.previousScreen);
            } else {
                mc.setScreen(null);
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
     * 错误界面的「仍要进入（不同步，不推荐）」：显式离线跳过；本次会话跳过自动 push。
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
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime != null) {
            runtime.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name()
                    + "] 已选择不同步直接进入：本次退出世界后不会自动推送（避免扩大分叉）；"
                    + "如需同步请在退出后手动 /savesync status / retry / push。");
        }
        proceed(session, screen, null);
    }

    /**
     * 放行：置 worldActive → 以重入标记重调原版 openWorld。打开失败时复位 worldActive 并显示错误界面。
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
     * 阻塞结果的标题。
     *
     * @param result core 结果
     * @return 中文标题
     */
    private static String blockedTitle(SyncResult result) {
        if (result.state == SyncState.DIVERGED) {
            return "本地与远端已分叉（禁止自动重置）";
        }
        if (result.outcome == dev.savesync.core.SyncOutcome.BLOCKED_WORLD_OPEN) {
            return "存档正被占用或世界状态未释放";
        }
        if (result.outcome == dev.savesync.core.SyncOutcome.BUSY) {
            return "已有同步操作正在进行";
        }
        if (result.outcome == dev.savesync.core.SyncOutcome.REFUSED_PUSH_BLOCKED) {
            return "公开/禁写仓库：拒绝同步";
        }
        if (result.outcome == dev.savesync.core.SyncOutcome.REFUSED_NOT_MANAGED) {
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
            sb.append("若明确知情，也可选择「仍要进入（不同步）」——该选择本次退出后不会自动推送，"
                    + "下次同步前请先手动处理。");
        } else {
            sb.append("当前结果不允许离线跳过（避免在仍有后台写盘/半完成状态时打开世界）。");
        }
        if (result.errorCode != null && result.errorCode != dev.savesync.core.SyncErrorCode.NONE) {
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
