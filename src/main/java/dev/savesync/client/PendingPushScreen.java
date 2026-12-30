package dev.savesync.client;

import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.PendingPush;
import dev.savesync.mod.SaveSyncRuntime;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * T14 分片推送 journal 提示界面（纯客户端；不 startSync、不 openWorld）：
 *
 * <ul>
 *   <li><b>“分片推送未完成”</b>（journal phase ∈ ACTIVE/TIMED_OUT/INTERRUPTED/FAILED 且无活跃 helper）：
 *       显示已推 k/N 批、剩余 m 批 X MB、预计继续推送时间；按钮仅「继续推送并返回」「取消推送」（+ Esc 返回，不改 journal）。
 *       继续 → 后台启动 resume helper（{@code --resume --timeout-seconds <HelperTimeouts.resumePushSeconds(remainingBytes)>}），
 *       不等待完成，立即返回存档列表；下次点击该存档时 resume helper 为活跃写者 → 进入冲突界面（可等待/取消后台推送）。
 *       取消 → 无活跃 helper 时 `PushJournal.markCancelled`（phase→CANCELLED）并返回列表；不打开世界。</li>
 *   <li><b>“上次取消尚未完成”</b>（journal phase == CANCEL_PENDING）：
 *       按钮「继续取消并返回」：helper 仍存活 → 再发 control 取消请求并等待 ack ≤ `HelperTimeouts.cancelSeconds(remainingBytes)` 秒；
 *       无 helper → `PushJournal.markCancelled` 确认取消完成；无论确认成功/再次超时都返回存档列表（不打开世界）；
 *       再次超时保持 CANCEL_PENDING（下次点击仍显示本界面）。</li>
 * </ul>
 *
 * <p>取消边界（界面说明）：已成功推送的批次无法 force 撤回；取消只中止当前与后续批次；本地提交保留；下次正常门禁/autoPush 可能补推剩余本地提交。
 */
public final class PendingPushScreen extends Screen {
    /** 界面阶段。 */
    enum Phase {
        /** 展示未完成/取消待确认说明与主按钮。 */
        CHOICE,
        /** “继续取消”：已写 control，非阻塞轮询 ack/state/journal，≤ cancelSeconds。 */
        CANCEL_WORKING,
        /** 启动 resume/写 journal 失败：显示原因与“重试/返回”。 */
        FAILED
    }

    /** 门禁会话（存档/返回界面；本界面不会 startSync/openWorld）。 */
    private final OpenGateCoordinator.Session session;
    /** 是否“上次取消尚未完成”模式（journal=CANCEL_PENDING）。 */
    private boolean cancelPending;
    /** 当前 journal 快照。 */
    private PushJournal.Plan journal;
    /** 当前阶段。 */
    private Phase phase = Phase.CHOICE;
    /** 标题/正文。 */
    private String titleText;
    private String detailText;
    /** “继续取消”请求 id / 截止时间 / 总等待毫秒。 */
    private String requestId;
    private long cancelDeadlineNanos;
    private long cancelTotalMs;
    private long nextPollNanos;
    /** FAILED 时“重试”对应的动作：resume / cancel / continue-cancel。 */
    private String retryAction = "resume";
    /** 是否正在 init() 内。 */
    private boolean initializing;

    /**
     * 构造界面。
     *
     * @param session       门禁会话
     * @param journal       journal 快照（非 null）
     * @param cancelPending true=上次取消尚未完成（CANCEL_PENDING）；false=分片推送未完成
     */
    public PendingPushScreen(OpenGateCoordinator.Session session, PushJournal.Plan journal, boolean cancelPending) {
        super(Component.literal("SaveSync · 分片推送"));
        this.session = session;
        this.journal = journal;
        this.cancelPending = cancelPending;
        this.titleText = cancelPending ? "上次取消尚未完成" : "分片推送未完成";
        this.detailText = buildChoiceDetail();
    }

    /**
     * CHOICE 阶段正文。
     *
     * @return 中文说明
     */
    private String buildChoiceDetail() {
        String name = session.save.name();
        if (cancelPending) {
            long waitSec = PendingPush.cancelTimeoutMs(journal) / 1000L;
            return "存档 [" + name + "] 的上次后台推送取消尚未确认完成（状态：CANCEL_PENDING；" + PendingPush.cancelSummary(journal) + "）。\n"
                    + "为避免读写冲突，暂不能进入该存档。\n\n"
                    + "·「继续取消并返回」：若后台 helper 仍在运行，会再次发送取消请求并最多等待 " + waitSec + " 秒确认（后台先清理推送进程树、只读对账远端；"
                    + "确认进行中的批次未写入远端才回执 CANCELLED；若远端实际已收到本次提交则按已完成处理，journal=COMPLETED）；"
                    + "若 helper 已退出，则确认取消完成并把 journal 标为 CANCELLED。\n"
                    + "· 无论是否确认成功都会返回存档列表，不会打开世界；若再次超时，journal 保持 CANCEL_PENDING，下次点击该存档仍显示本界面。\n"
                    + "边界：已成功推送的批次无法撤回（不会 force 回滚）；取消只中止当前与后续批次；本地提交保留，下次正常同步/autoPush 可能继续补推。";
        }
        String phase = PendingPush.phaseLabel(journal.phase());
        return "存档 [" + name + "] 的分片推送上次未完成（状态：" + phase + "；" + PendingPush.summary(journal) + "）。\n"
                + "为避免读写冲突，暂不能进入该存档。\n\n"
                + "·「继续推送并返回」：在后台启动 helper 续推剩余批次（--resume；不等待完成，立即返回存档列表）；"
                + "期间再次点击该存档会显示“存档正在后台同步推送”冲突界面（可等待或取消后台推送）。\n"
                + "·「取消推送」：不再续推剩余批次，把本次未完成计划标记为已取消（journal→CANCELLED）并返回存档列表；"
                + "已成功推送的批次无法撤回（不会 force 回滚），本地提交保留（之后正常同步/autoPush 可能补推剩余本地提交）。\n"
                + "· 按 Esc / 关闭：仅返回存档列表，不改变 journal（下次点击仍显示本界面）。";
    }

    /**
     * 初始化控件。
     */
    @Override
    protected void init() {
        initializing = true;
        try {
            buildButtons();
        } finally {
            initializing = false;
        }
    }

    /**
     * 按阶段构建按钮。
     */
    private void buildButtons() {
        int cx = this.width / 2;
        int y = Math.min(this.height - 100, this.height / 2 + 8);
        switch (phase) {
            case CHOICE -> {
                if (cancelPending) {
                    addButton("继续取消并返回", cx - 160, y, 320, 20, b -> continueCancel(), true);
                } else {
                    addButton("继续推送并返回", cx - 160, y, 320, 20, b -> resumePush(), true);
                    y += 24;
                    addButton("取消推送", cx - 160, y, 320, 20, b -> cancelPush(), true);
                }
            }
            case CANCEL_WORKING -> addButton("返回存档列表", cx - 150, y, 300, 20,
                    b -> leave("继续取消等待中离开"), true);
            case FAILED -> {
                addButton("重试", cx - 150, y, 300, 20, b -> retryFailed(), true);
                y += 24;
                addButton("返回存档列表", cx - 150, y, 300, 20, b -> leave("失败后返回"), true);
            }
            default -> {
            }
        }
    }

    /**
     * 添加按钮。
     */
    private void addButton(String text, int x, int y, int width, int height, Button.OnPress action, boolean active) {
        Button button = Button.builder(Component.literal(text), action).bounds(x, y, width, height).build();
        button.active = active;
        this.addRenderableWidget(button);
    }

    /**
     * “重试”按失败前的动作重试。
     */
    private void retryFailed() {
        switch (retryAction) {
            case "cancel" -> cancelPush();
            case "continue-cancel" -> continueCancel();
            default -> resumePush();
        }
    }

    /**
     * 「继续推送并返回」：启动 resume helper（detach），成功后立即回列表；失败留在本界面可重试。
     */
    private void resumePush() {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("resume", "无法启动后台续推", "SaveSync 运行时不可用，无法启动后台 helper 续推；journal 未改变。\n请稍后重试或返回存档列表。");
            return;
        }
        PushJournal.Plan now = rt.readPushJournal(session.save);
        if (now == null || !now.isUnfinished()) {
            rt.logInfo("分片推送处理：resume 前 journal 已不是未完成状态（" + (now == null ? "null" : now.phase()) + "）：[" + session.save.name() + "]");
            OpenGateCoordinator.onPendingPushLeave(session, "resume 前 journal 已终态/不存在");
            return;
        }
        if (now.isCancelPending()) {
            // 期间被别处置为 CANCEL_PENDING：切到“上次取消尚未完成”模式。
            journal = now;
            cancelPending = true;
            phase = Phase.CHOICE;
            titleText = "上次取消尚未完成";
            detailText = buildChoiceDetail();
            rebuildIfCurrent();
            return;
        }
        if (rt.blockingHelperState(session.save) != null) {
            rt.logInfo("分片推送处理：resume 前发现已有活跃 helper，改为返回列表（再点将进入冲突界面）：[" + session.save.name() + "]");
            OpenGateCoordinator.onPendingPushLeave(session, "resume 前已有活跃 helper");
            return;
        }
        SaveSyncRuntime.ResumeLaunchResult r = rt.startResumeHelper(session.save);
        if (r.ok()) {
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + session.save.name() + "] 已在后台继续推送未完成的分片（剩余 "
                    + PendingPush.formatBytes(PendingPush.remainingBytes(now)) + "，时限约 "
                    + PendingPush.formatDuration(r.timeoutSeconds()) + "）；已返回存档列表；再次点击该存档将显示后台同步冲突界面。");
            OpenGateCoordinator.onPendingPushLeave(session, "已启动 resume helper（pid=" + r.pid() + "，timeoutSeconds=" + r.timeoutSeconds() + "）");
            return;
        }
        fail("resume", "无法启动后台续推",
                "无法启动后台 helper 续推：\n" + r.message()
                        + "\n\njournal 未改变（仍为未完成）；可点“重试”，或返回存档列表稍后再试。");
    }

    /**
     * 「取消推送」：无活跃 helper 时把 journal 标 CANCELLED 并返回列表；若发现 helper 已活跃则不改 journal，返回后重新点击走冲突界面。
     */
    private void cancelPush() {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("cancel", "无法取消未完成的分片推送", "SaveSync 运行时不可用，无法写入 journal；journal 未改变。请稍后重试。");
            return;
        }
        if (rt.liveHelperState(session.save) != null) {
            rt.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + session.save.name() + "] 检测到后台 helper 正在运行；未改变 journal；"
                    + "请返回存档列表后重新点击该存档，在冲突界面选择等待或取消后台推送。");
            OpenGateCoordinator.onPendingPushLeave(session, "取消推送时发现 helper 活跃（未改 journal）");
            return;
        }
        boolean ok = rt.markPushJournalCancelled(session.save, "用户在“分片推送未完成”界面选择取消推送（无活跃 helper）");
        if (ok) {
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + session.save.name() + "] 已取消未完成的分片推送计划（journal→CANCELLED）；"
                    + "已成功推送的批次无法撤回，本地提交保留；已返回存档列表，可重新点击该存档正常进入。");
            OpenGateCoordinator.onPendingPushLeave(session, "取消推送完成（journal→CANCELLED）");
            return;
        }
        fail("cancel", "无法取消未完成的分片推送", "无法写入 journal（标记 CANCELLED 失败，可能文件损坏或磁盘只读）；journal 未被修改。\n请稍后重试，或返回存档列表。");
    }

    /**
     * 「继续取消并返回」：helper 活跃 → 再发取消请求并等待 ack ≤ cancelSeconds；无 helper → markCancelled 确认取消完成。
     */
    private void continueCancel() {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("continue-cancel", "无法继续取消", "SaveSync 运行时不可用，无法确认取消；journal 未改变（仍为 CANCEL_PENDING）。请稍后重试。");
            return;
        }
        PushJournal.Plan now = rt.readPushJournal(session.save);
        if (now == null) {
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + session.save.name() + "] 分片推送记录已不存在/已损坏；视为无未完成推送，已返回存档列表。");
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消：journal 不存在");
            return;
        }
        this.journal = now;
        if (!now.isCancelPending()) {
            if (now.isUnfinished()) {
                // 状态已变为普通未完成：切回未完成模式。
                cancelPending = false;
                phase = Phase.CHOICE;
                titleText = "分片推送未完成";
                detailText = buildChoiceDetail();
                rebuildIfCurrent();
                return;
            }
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + session.save.name() + "] 后台推送记录已是终态（"
                    + PendingPush.phaseLabel(now.phase()) + "），取消/收尾已完成；已返回存档列表，可重新点击该存档正常进入。");
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消：journal 已非 CANCEL_PENDING（" + now.phase() + "）");
            return;
        }
        HelperIpc.State live = rt.liveHelperState(session.save);
        if (live == null) {
            boolean ok = rt.markPushJournalCancelled(session.save, "用户确认继续取消（helper 已退出/无活跃 helper）");
            if (ok) {
                rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + session.save.name() + "] 后台 helper 已退出，已确认取消完成（journal→CANCELLED）；"
                        + "已成功推送的批次无法撤回，本地提交保留；已返回存档列表，可重新点击该存档进入。");
                OpenGateCoordinator.onPendingPushLeave(session, "继续取消：无活跃 helper，已确认取消（journal→CANCELLED）");
            } else {
                fail("continue-cancel", "无法确认取消完成",
                        "后台 helper 已退出，但写入 journal（标记 CANCELLED）失败；journal 仍为 CANCEL_PENDING。\n请稍后重试，或返回存档列表。");
            }
            return;
        }
        SaveSyncRuntime.HelperCancelRequest rr = rt.requestHelperCancel(session.save);
        if (!rr.ok()) {
            fail("continue-cancel", "无法发送取消请求",
                    "写入 control.json 失败：" + rr.error() + "\n后台 helper 仍在运行；journal 仍为 CANCEL_PENDING。请稍后重试。");
            return;
        }
        this.requestId = rr.requestId();
        this.cancelTotalMs = PendingPush.cancelTimeoutMs(now);
        long nowNanos = System.nanoTime();
        this.cancelDeadlineNanos = nowNanos + cancelTotalMs * 1_000_000L;
        this.nextPollNanos = nowNanos + 80_000_000L;
        this.phase = Phase.CANCEL_WORKING;
        this.titleText = "正在确认取消后台推送…";
        this.detailText = "已再次向后台 helper 发送取消请求（requestId=" + requestId + "）。\n"
                + "正在等待取消确认（最长 " + (cancelTotalMs / 1000L) + " 秒；后台会先清理推送进程树并只读对账远端，确认结果才回执）…"
                + "无论确认与否都会返回存档列表，不会打开世界。\n"
                + "边界：已成功推送的批次无法撤回（不会 force 回滚）；取消只中止当前与后续批次；本地提交保留。";
        rebuildIfCurrent();
    }

    /**
     * 客户端 tick：CANCEL_WORKING 阶段每 150 ms 非阻塞轮询 journal/ack/state 并检查 cancelSeconds 超时。
     */
    @Override
    public void tick() {
        super.tick();
        if (phase == Phase.CANCEL_WORKING) {
            long now = System.nanoTime();
            if (now >= nextPollNanos) {
                nextPollNanos = now + HelperConflict.ACK_POLL_INTERVAL_MS * 1_000_000L;
                pollCancel(now);
            }
        }
    }

    /**
     * 轮询继续取消结果。
     *
     * @param nowNanos 当前纳秒时间
     */
    private void pollCancel(long nowNanos) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("continue-cancel", "无法确认取消", "SaveSync 运行时不可用；journal 保持原状。请返回存档列表稍后重试。");
            return;
        }
        String name = session.save.name();
        // 1) journal 已离开 CANCEL_PENDING（helper 已落盘 CANCELLED / COMPLETED / FAILED 等）→ 完成。
        PushJournal.Plan cur = rt.readPushJournal(session.save);
        if (cur != null && !cur.isCancelPending()) {
            rt.logInfo("继续取消：journal 已离开 CANCEL_PENDING（phase=" + cur.phase() + "）→ 确认完成；返回存档列表：[" + name + "]");
            String done;
            if (PushJournal.PHASE_COMPLETED.equals(cur.phase())) {
                done = "后台同步已完成（journal=COMPLETED；远端已包含本次提交；已推 " + Math.max(0, cur.pushedBatches()) + "/"
                        + Math.max(0, cur.plannedBatches()) + " 批）";
            } else if (PushJournal.PHASE_CANCELLED.equals(cur.phase())) {
                done = "后台同步已取消（已确认进行中的批次未写入远端；journal=CANCELLED）";
            } else {
                done = "后台推送已结束但未完成（journal=" + PendingPush.phaseLabel(cur.phase()) + "）";
            }
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + name + "] " + done + "；已返回存档列表，"
                    + (PushJournal.PHASE_CANCELLED.equals(cur.phase()) || PushJournal.PHASE_COMPLETED.equals(cur.phase())
                    ? "可重新点击该存档进入。" : "可重新点击该存档继续处理（未完成将显示“分片推送未完成”）。"));
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消完成（journal phase=" + cur.phase() + "）");
            return;
        }
        // 2) ack
        HelperIpc.Ack ack = rt.readHelperAck(session.save, requestId);
        if (ack != null) {
            String status = HelperConflict.normalizeStatus(ack.status());
            String msg = ack.message() == null ? "" : ack.message().trim();
            rt.logInfo("收到取消后台推送回执（继续取消）：requestId=" + requestId + "，status=" + status
                    + (msg.isEmpty() ? "" : "，message=" + msg));
            if (HelperIpc.ACK_CANCELLED.equals(status) || HelperIpc.ACK_ALREADY_DONE.equals(status)) {
                // 正常时序：helper 先写 journal 终态再写 ack；先复核 journal 是否已落盘终态。
                PushJournal.Plan latest = rt.readPushJournal(session.save);
                if (latest != null && !latest.isCancelPending()) {
                    pollCancel(nowNanos);
                    return;
                }
                HelperIpc.State st = rt.readHelperState(session.save);
                boolean live = st != null && !st.isFinal() && HelperConflict.isHelperAlive(st);
                if (!live) {
                    if (HelperIpc.ACK_ALREADY_DONE.equals(status)) {
                        // “已完成/已结束”不能误标成 CANCELLED：保留 journal，让门禁按事实复核（通常 COMPLETED 即将/已落盘）。
                        rt.logWarn("继续取消：收到回执 ALREADY_DONE，但 journal 仍为 CANCEL_PENDING（未落盘终态）；不擅自标 CANCELLED，返回列表由门禁复核：[" + name + "]");
                        rt.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + name + "] 收到回执 ALREADY_DONE（后台已完成/已结束），但 journal 仍为 CANCEL_PENDING；"
                                + "为避免误标“已取消”，未修改 journal。已返回存档列表；请重新点击该存档，门禁会按 journal/helper 状态复核（预计为已完成或可继续取消）。");
                        OpenGateCoordinator.onPendingPushLeave(session, "继续取消收到 ALREADY_DONE 但 journal 仍 pending（不误标 CANCELLED）");
                        return;
                    }
                    boolean ok = rt.markPushJournalCancelled(session.save, "继续取消确认（ack " + status + "；helper 已终止，journal 补标 CANCELLED）");
                    rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + name + "] 已确认取消完成（回执 " + status + "；helper 已终止；journal→"
                            + (ok ? "CANCELLED" : "CANCEL_PENDING（写入失败，请稍后重试）") + "）；已返回存档列表，可重新点击该存档进入。");
                    OpenGateCoordinator.onPendingPushLeave(session, "继续取消收到 " + status + "，journal 补标=" + ok);
                    return;
                }
                // helper 仍存活且 journal 仍 pending：继续等它落盘终态（清理/对账中；或超时路径处理）。
                return;
            }
            // CANCEL_FAILED / NOT_RUNNING：取消未确认 → 保持 CANCEL_PENDING，返回列表。
            rt.logWarn("继续取消未确认（ack status=" + status + "）：journal 保持 CANCEL_PENDING；返回存档列表：[" + name + "]"
                    + (msg.isEmpty() ? "" : "，message=" + msg));
            rt.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + name + "] 再次取消未确认（回执 " + status
                    + "）；后台可能仍在收尾；未完成记录保持 CANCEL_PENDING，稍后再次点击该存档可继续取消。已返回存档列表。");
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消收到 " + status);
            return;
        }
        // 3) 无匹配 ack：helper 是否仍存活？
        HelperIpc.State st = rt.readHelperState(session.save);
        boolean live = st != null && !st.isFinal() && HelperConflict.isHelperAlive(st);
        if (!live) {
            // 再读一次 ack 防竞态；仍无则无活跃 helper → 确认取消完成（journal→CANCELLED）。
            HelperIpc.Ack again = rt.readHelperAck(session.save, requestId);
            if (again != null) {
                pollCancel(nowNanos);
                return;
            }
            PushJournal.Plan latest = rt.readPushJournal(session.save);
            if (latest != null && !latest.isCancelPending()) {
                pollCancel(nowNanos);
                return;
            }
            boolean ok = rt.markPushJournalCancelled(session.save, "继续取消：helper 已退出且无活跃写者，确认取消完成");
            rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + name + "] 后台 helper 已退出，已确认取消完成（journal→"
                    + (ok ? "CANCELLED" : "CANCEL_PENDING（写入失败）") + "）；已返回存档列表，可重新点击该存档进入。");
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消：helper 已退出，journal 补标=" + ok);
            return;
        }
        // 4) 超时：先最后复核一次 ack/journal（覆盖清理进程树/只读对账收尾的竞态），仍非终态才保持 CANCEL_PENDING 返回列表。
        if (nowNanos >= cancelDeadlineNanos) {
            HelperIpc.Ack lastAck = rt.readHelperAck(session.save, requestId);
            if (lastAck != null) {
                pollCancel(nowNanos);
                return;
            }
            PushJournal.Plan lastJ = rt.readPushJournal(session.save);
            if (lastJ != null && !lastJ.isCancelPending()) {
                pollCancel(nowNanos);
                return;
            }
            rt.logWarn("继续取消未确认（等待 " + (cancelTotalMs / 1000L) + " 秒超时）：journal 保持 CANCEL_PENDING，helper 仍存活（可能仍在清理进程树/只读对账）；"
                    + "返回存档列表：[" + name + "]");
            rt.chat(SaveSyncRuntime.FeedbackKind.WARN, "[" + name + "] 继续取消后台推送未确认（等待 "
                    + (cancelTotalMs / 1000L) + " 秒超时）；后台可能仍在清理推送进程树/只读对账；未完成记录保持 CANCEL_PENDING（不会宣称已取消），"
                    + "稍后再次点击该存档可继续取消。已返回存档列表。");
            OpenGateCoordinator.onPendingPushLeave(session, "继续取消超时（保持 CANCEL_PENDING）");
        }
    }

    /**
     * FAILED 阶段显示。
     *
     * @param action 重试动作
     * @param title  标题
     * @param detail 正文
     */
    private void fail(String action, String title, String detail) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt != null) {
            rt.logWarn("分片推送处理失败（" + title + "）：[" + session.save.name() + "] " + detail.replace('\n', ' '));
        }
        this.retryAction = action;
        this.phase = Phase.FAILED;
        this.titleText = title;
        this.detailText = detail;
        rebuildIfCurrent();
    }

    /**
     * 返回世界列表（不打开世界）。
     *
     * @param reason 日志原因
     */
    private void leave(String reason) {
        OpenGateCoordinator.onPendingPushLeave(session, reason);
    }

    /**
     * 若自身仍是当前界面则重建控件。
     */
    private void rebuildIfCurrent() {
        if (initializing) {
            return;
        }
        try {
            if (this.minecraft != null && this.minecraft.screen == this) {
                this.rebuildWidgets();
            }
        } catch (RuntimeException ignored) {
            // 重建失败不阻塞。
        }
    }

    /**
     * 渲染标题、说明（CANCEL_WORKING 时附剩余等待时间）与按钮。
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int titleColor = switch (phase) {
            case FAILED -> 0xFFFF6B6B;
            case CANCEL_WORKING -> 0xFFFFD866;
            default -> cancelPending ? 0xFFFFD866 : 0xFFB8D8FF;
        };
        guiGraphics.drawCenteredString(this.font, this.titleText, cx, 18, titleColor);
        int maxWidth = Math.max(160, this.width - 48);
        List<FormattedCharSequence> lines = this.font.split(Component.literal(this.detailText), maxWidth);
        int buttonTop = Math.min(this.height - 100, this.height / 2 + 8) - 8;
        int y = 40;
        for (FormattedCharSequence line : lines) {
            if (y + 9 > buttonTop) {
                break;
            }
            guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
            y += 11;
        }
        if (phase == Phase.CANCEL_WORKING) {
            long remainMs = Math.max(0L, (cancelDeadlineNanos - System.nanoTime()) / 1_000_000L);
            String wait = String.format(java.util.Locale.ROOT, "等待取消回执：剩余 %.1f 秒（最长 %d 秒）",
                    remainMs / 1000.0, cancelTotalMs / 1000L);
            guiGraphics.drawCenteredString(this.font, wait, cx, this.height - 34, 0xFFB8D8FF);
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 分片推送记录 · 存档[" + session.save.name() + "] · 世界尚未打开", cx, this.height - 16, 0xFF9A9A9A);
    }

    /**
     * @return 不暂停游戏（世界尚未打开）
     */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /**
     * Esc / 关闭：CHOICE → 返回列表且不改变 journal；CANCEL_WORKING → 离开（请求仍由 helper 处理）；FAILED → 返回。
     */
    @Override
    public void onClose() {
        switch (phase) {
            case CANCEL_WORKING -> leave("继续取消等待中离开");
            case FAILED -> leave("失败后返回");
            default -> leave("Esc/关闭返回（不改变 journal）");
        }
    }
}
