package dev.savesync.client;

import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.SaveSyncRuntime;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * 后台推送冲突门禁界面（task-13，纯客户端）：旧游戏进程退出后其 helper 仍在后台提交/推送时，新游戏尝试进入同一受管存档
 * → <b>不 startSync、不 openWorld</b>，先显示本界面阻止读写冲突。
 *
 * <p>阶段：
 * <ul>
 *   <li>{@code CONFLICT}：说明“存档 X 正在后台同步推送（阶段…），暂不能进入”；按钮
 *       「等待（返回存档列表）」（不取消 helper，直接回世界列表）与「取消后台推送」（写 control 请求）；
 *       已成功推送批次不可 force 撤回、本地提交保留等边界在此说明；</li>
 *   <li>{@code REQUESTING}：已原子写 {@code <key>.control.json}（{@code HelperIpc.writeControl}），
 *       {@link #tick()} 每 ~150 ms 非阻塞轮询 {@code <key>.ack.json}（不阻塞渲染线程），显示“正在请求取消后台推送…”与剩余等待时间；
 *       主等待 {@link HelperConflict#ACK_TIMEOUT_MS}（4 秒）；到期后若 helper 仍存活且 journal 仍为
 *       {@code CANCEL_PENDING}/{@code ACTIVE}（后台正在清理推送进程树并只读对账远端），再宽限
 *       {@link HelperConflict#ACK_GRACE_MS}（4 秒，总计 ≤8 秒），不提前判失败/不提前宣称“已取消”；</li>
 *   <li>{@code CANCELLED} / {@code COMPLETED}：仅在**确认**后显示——收到 {@code CANCELLED}/{@code ALREADY_DONE} 且与 journal
 *       终态一致（ack CANCELLED + journal CANCELLED = “后台同步已取消”，表示进程树已清理且只读对账确认进行中的批次未写入远端；
 *       journal COMPLETED/ack ALREADY_DONE = “后台同步已完成”）；或 helper 已终态/退出、journal 已终态；
 *       若 ack CANCELLED 但 journal 仍为 {@code CANCEL_PENDING}/{@code ACTIVE} 或缺失 → 不宣称已取消，显示“后台同步已结束（状态以
 *       journal/门禁复核为准）”；按钮仅「返回存档列表」（<b>不自动 open</b>；返回后重新点击该存档，门禁会重新核对）；</li>
 *   <li>{@code FAILED}：ack 超时/回执失败/写 control 失败；<b>仍禁止进入</b>并提示稍后重试；按钮「重试取消」「返回存档列表」。</li>
 * </ul>
 *
 * <p>Esc/关闭：CONFLICT 视为“等待”（不取消 helper）；其他阶段返回世界列表（请求已写入的仍由 helper 处理，下次点击重新检查）。
 */
public final class HelperConflictScreen extends Screen {
    /** 界面阶段。 */
    enum Phase {
        /** 外部活跃 helper 阻塞进入：等待 / 取消后台推送。 */
        CONFLICT,
        /** 已写取消请求，等待 ack（非阻塞轮询，≤4 s）。 */
        REQUESTING,
        /** 已取消（ack CANCELLED）。 */
        CANCELLED,
        /** 后台已结束（ack ALREADY_DONE 或 helper 已终态/退出）。 */
        COMPLETED,
        /** ack 超时/失败：仍禁止进入，可重试取消或返回。 */
        FAILED
    }

    /** 门禁会话（仅用于存档/返回界面；本界面不会调用 startSync / openWorld）。 */
    private final OpenGateCoordinator.Session session;
    /** 当前阶段。 */
    private Phase phase = Phase.CONFLICT;
    /** 最近一次读到的 helper state（展示/日志用）。 */
    private HelperIpc.State state;
    /** 标题/正文。 */
    private String titleText;
    /** 详情（可多行）。 */
    private String detailText;
    /** 本次取消请求 id（REQUESTING 起有效）。 */
    private String requestId;
    /** ack 截止纳秒时间（REQUESTING 有效）。 */
    private long ackDeadlineNanos;
    /** 宽限截止纳秒时间（= ackDeadlineNanos + ACK_GRACE_MS；仅当 helper 仍存活且 journal 仍 pending/active 时使用）。 */
    private long ackFinalDeadlineNanos;
    /** 是否已记录“进入宽限”日志（避免每 tick 重复）。 */
    private boolean graceNotified;
    /** 下次轮询 ack 的纳秒时间。 */
    private long nextPollNanos;
    /** 是否正在 init() 内（避免重入 rebuildWidgets）。 */
    private boolean initializing;

    /**
     * 构造冲突界面（由 {@link OpenGateCoordinator#tryIntercept} 在检测到外部活跃 helper 时调用）。
     *
     * @param session 门禁会话（受管存档、原界面、onFail）
     * @param state   阻塞进入的外部活跃 helper state
     */
    public HelperConflictScreen(OpenGateCoordinator.Session session, HelperIpc.State state) {
        super(Component.literal("SaveSync · 后台同步冲突"));
        this.session = session;
        this.state = state;
        this.titleText = "存档正在后台同步推送";
        this.detailText = buildConflictDetail(state);
    }

    /**
     * 生成 CONFLICT 阶段说明（含阶段、PID、心跳、等待/取消两种选择的后果与取消边界）。
     *
     * @param st helper state
     * @return 中文说明
     */
    private String buildConflictDetail(HelperIpc.State st) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("存档 [").append(session.save.name()).append("] 正在后台同步推送（阶段：")
                .append(HelperConflict.phaseLabel(st.phase())).append("），为避免读写冲突，暂不能进入。\n");
        sb.append("后台 helper：PID ").append(st.helperPid()).append("，最近心跳 ")
                .append(HelperConflict.describeHeartbeatAge(st.updatedAtMs(), now));
        if (st.message() != null && !st.message().isBlank()) {
            sb.append("；").append(st.message());
        }
        sb.append('\n');
        if (HelperConflict.heartbeatStale(st, now)) {
            sb.append("⚠ 后台 helper 心跳已超过 ").append(HelperIpc.HEARTBEAT_STALE_MS / 1000L)
                    .append(" 秒未更新（可能卡住或正在收尾）；仍保守禁止进入。\n");
        }
        sb.append("\n·「等待（返回存档列表）」：不取消后台推送，返回世界列表；稍后重新点击该存档（helper 结束/退出后自动放行）。\n");
        sb.append("·「取消后台推送」：请求中止当前与后续批次。后台会先清理推送进程树并只读对账远端，再回执：")
                .append("确认取消（进行中的批次未写入远端）才显示“后台同步已取消”；若远端已收到本次提交则按已完成处理（“后台同步已完成”）。")
                .append("已成功推送的批次无法撤回（不会 force 回滚）；本地提交会保留，下次游戏退出/启动或 autoPush 时会继续推送。");
        return sb.toString();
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
            case CONFLICT -> {
                addButton("等待（返回存档列表）", cx - 160, y, 320, 20, b -> waitAndReturn(), true);
                y += 24;
                addButton("取消后台推送", cx - 160, y, 320, 20, b -> requestCancel(), true);
            }
            case REQUESTING -> addButton("返回存档列表", cx - 150, y, 300, 20,
                    b -> leave("取消请求等待中离开"), true);
            case CANCELLED, COMPLETED -> addButton("返回存档列表", cx - 150, y, 300, 20,
                    b -> leave("查看取消结果后返回"), true);
            case FAILED -> {
                addButton("重试取消", cx - 150, y, 300, 20, b -> requestCancel(), true);
                y += 24;
                addButton("返回存档列表", cx - 150, y, 300, 20, b -> leave("取消未确认后返回"), true);
            }
            default -> {
            }
        }
    }

    /**
     * 添加按钮。
     *
     * @param text   文本
     * @param x      x
     * @param y      y
     * @param width  宽
     * @param height 高
     * @param action 动作
     * @param active 是否可用
     */
    private void addButton(String text, int x, int y, int width, int height, Button.OnPress action, boolean active) {
        Button button = Button.builder(Component.literal(text), action).bounds(x, y, width, height).build();
        button.active = active;
        this.addRenderableWidget(button);
    }

    /**
     * 客户端 tick：REQUESTING 阶段非阻塞轮询 ack/state/journal；主等待 4 秒 +（必要时）清理/对账宽限 4 秒。文件很小，主线程读取不阻塞渲染。
     */
    @Override
    public void tick() {
        super.tick();
        if (phase == Phase.REQUESTING) {
            long now = System.nanoTime();
            if (now >= nextPollNanos) {
                nextPollNanos = now + HelperConflict.ACK_POLL_INTERVAL_MS * 1_000_000L;
                pollAck(now);
            }
        }
    }

    /**
     * 轮询 ack / 最新 state / journal：收到匹配 ack、helper 已终态/退出或 journal 已终态则按实际结果显示；
     * 主等待 {@link HelperConflict#ACK_TIMEOUT_MS}（4 秒）到期后，若 helper 仍存活且 journal 仍为
     * {@code CANCEL_PENDING}/{@code ACTIVE}，继续宽限 {@link HelperConflict#ACK_GRACE_MS}（4 秒）；总计超时仍非终态才 FAILED
     * （仍禁止进入、保持 CANCEL_PENDING、提示“继续取消”）。**绝不提前宣称“已取消”**。
     *
     * @param nowNanos 当前纳秒时间
     */
    private void pollAck(long nowNanos) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("取消后台推送未确认", "SaveSync 运行时不可用，无法确认后台取消结果；为避免读写冲突，仍禁止进入。请稍后重试。", "runtime 不可用");
            return;
        }
        HelperIpc.Ack ack = rt.readHelperAck(session.save, requestId);
        if (ack != null) {
            onAck(ack);
            return;
        }
        long nowMs = System.currentTimeMillis();
        HelperIpc.State st = rt.readHelperState(session.save);
        boolean helperGone = st == null || st.isFinal() || !HelperConflict.isHelperAlive(st);
        if (helperGone) {
            // 终态/退出与 ack 写入存在极小竞态：再读一次 ack；仍无则按 journal 终态给准确结果，否则“已结束（待门禁复核）”。
            HelperIpc.Ack again = rt.readHelperAck(session.save, requestId);
            if (again != null) {
                onAck(again);
                return;
            }
            this.state = st;
            resolveAfterHelperGone(rt, st, nowMs);
            return;
        }
        this.state = st;
        if (nowNanos < ackDeadlineNanos) {
            return;
        }
        // 主 4 秒到期：先按 journal 终态判定（helper 可能已确认并落盘 CANCELLED/COMPLETED，ack 稍晚才写出）。
        PushJournal.Plan j = readJournalQuietly(rt);
        if (journalIsTerminalOutcome(j)) {
            resolveFromJournal(rt, j, "主等待到期但 journal 已终态");
            return;
        }
        if (nowNanos < ackFinalDeadlineNanos) {
            if (!graceNotified) {
                graceNotified = true;
                rt.logInfo("取消后台推送：主等待 " + (HelperConflict.ACK_TIMEOUT_MS / 1000L) + " 秒内未收到回执，但 helper 仍存活且 journal="
                        + (j == null ? "null" : j.phase()) + "（清理进程树/只读对账中）→ 继续等待宽限至多 "
                        + (HelperConflict.ACK_GRACE_MS / 1000L) + " 秒：[" + session.save.name() + "]");
            }
            return;
        }
        // 总等待（4s+4s）到期：再按 journal 终态判定一次，仍非终态才报未确认。
        PushJournal.Plan lastJ = readJournalQuietly(rt);
        if (journalIsTerminalOutcome(lastJ)) {
            resolveFromJournal(rt, lastJ, "宽限到期但 journal 已终态");
            return;
        }
        rt.logWarn("取消后台推送未确认（等待 " + ((HelperConflict.ACK_TIMEOUT_MS + HelperConflict.ACK_GRACE_MS) / 1000L)
                + " 秒超时，含清理/对账宽限）：[" + session.save.name() + "] journal="
                + (lastJ == null ? "null" : lastJ.phase()) + "；" + HelperConflict.summary(st, nowMs));
        fail("取消后台推送未确认",
                "未在最长 " + ((HelperConflict.ACK_TIMEOUT_MS + HelperConflict.ACK_GRACE_MS) / 1000L)
                        + " 秒内收到后台的明确结果（后台可能仍在清理推送进程树/只读对账远端）。\n"
                        + "为避免读写冲突，仍禁止进入该存档；不会宣称“已取消”。\n"
                        + "若 journal 仍为 CANCEL_PENDING：返回存档列表后重新点击该存档将显示“上次取消尚未完成”，可继续取消（等待上限按 cancelSeconds 计算，覆盖清理/对账耗时）；\n"
                        + "若后台之后确认完成/取消，重新点击时门禁会按 journal 终态放行。\n\n"
                        + "后台状态：" + HelperConflict.phaseLabel(st.phase()) + "（helperPid=" + st.helperPid()
                        + "，最近心跳 " + HelperConflict.describeHeartbeatAge(st.updatedAtMs(), nowMs) + "）"
                        + "；journal=" + (lastJ == null ? "（无）" : lastJ.phase()),
                "等待耗尽（含宽限）");
    }

    /** @return 当前存档的 journal（异常/缺失 → null；不抛）。 */
    private PushJournal.Plan readJournalQuietly(SaveSyncRuntime rt) {
        try {
            return rt.readPushJournal(session.save);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** journal 是否为可据以定论的终态/未完成终态（非 ACTIVE/CANCEL_PENDING）。 */
    private static boolean journalIsTerminalOutcome(PushJournal.Plan j) {
        if (j == null) {
            return false;
        }
        String p = j.phase();
        return PushJournal.PHASE_COMPLETED.equals(p) || PushJournal.PHASE_CANCELLED.equals(p)
                || PushJournal.PHASE_TIMED_OUT.equals(p) || PushJournal.PHASE_INTERRUPTED.equals(p)
                || PushJournal.PHASE_FAILED.equals(p);
    }

    /** helper 已终态/退出、无匹配 ack：按 journal 终态给准确结果；journal 仍 pending/缺失才显示“已结束（待门禁复核）”。 */
    private void resolveAfterHelperGone(SaveSyncRuntime rt, HelperIpc.State st, long nowMs) {
        PushJournal.Plan j = readJournalQuietly(rt);
        if (journalIsTerminalOutcome(j)) {
            resolveFromJournal(rt, j, "helper 已终态/退出且 journal=" + j.phase());
            return;
        }
        String tail;
        if (j != null && j.isCancelPending()) {
            tail = "\n\njournal 仍为 CANCEL_PENDING（取消尚未确认完成）：返回存档列表后重新点击该存档将显示“上次取消尚未完成”，可继续取消。";
        } else {
            tail = "\n\n已成功推送的批次无法撤回；本地提交会保留。\n请返回存档列表后重新点击该存档进入（门禁会重新检查 helper 状态/journal）。";
        }
        finishCompleted("后台同步已结束",
                "已请求取消，但在收到回执前后台 helper 已进入终态/退出：\n"
                        + (st == null ? "（state 已不存在）" : HelperConflict.summary(st, nowMs)) + tail,
                "helper 已终态/退出，无匹配 ack；journal=" + (j == null ? "null" : j.phase()));
    }

    /**
     * 以 journal 终态为准给出结果（不自动打开世界）：COMPLETED→“后台同步已完成”；CANCELLED→“后台同步已取消”（已确认进行中批次
     * 未写入远端）；TIMED_OUT/INTERRUPTED/FAILED→“后台同步已结束（未完成）”。
     */
    private void resolveFromJournal(SaveSyncRuntime rt, PushJournal.Plan j, String reason) {
        String p = j.phase();
        if (PushJournal.PHASE_COMPLETED.equals(p)) {
            finishCompleted("后台同步已完成",
                    "后台记录显示本次推送已完成（journal=COMPLETED；已推 " + j.pushedBatches() + "/" + j.plannedBatches()
                            + " 批、pending=0；远端已包含本次提交/无未完成批次）。\n已成功推送的内容保留。\n"
                            + "请点击“返回存档列表”，稍后重新点击该存档进入（门禁会重新检查 helper 状态）。",
                    reason + "：journal COMPLETED");
            return;
        }
        if (PushJournal.PHASE_CANCELLED.equals(p)) {
            finishCancelled("已确认取消：后台已清理推送进程树并只读对账远端，进行中的批次未写入远端；当前与后续批次已中止。"
                    + "（journal=CANCELLED；已推 " + j.pushedBatches() + "/" + j.plannedBatches() + " 批保留）"
                    + "\n\n已成功推送的批次无法撤回（不会 force 回滚）；本地提交会保留，"
                    + "下次游戏退出/启动或 autoPush 时会继续推送。\n请点击“返回存档列表”，稍后重新点击该存档即可进入。",
                    reason + "：journal CANCELLED");
            return;
        }
        finishCompleted("后台同步已结束（未完成）",
                "后台推送已结束但未完成（journal=" + p + "；已推 " + j.pushedBatches() + "/" + j.plannedBatches()
                        + " 批、剩余 " + j.pendingBatches() + " 批）。\n已成功推送的批次保留；未完成批次与本地提交已保留。\n"
                        + "请返回存档列表后重新点击该存档：将显示“分片推送未完成”，可继续推送或取消推送。",
                reason + "：journal " + p);
    }

    /** 显示“已确认取消”结果（仅 journal=CANCELLED，或 ack CANCELLED 且 journal 亦为 CANCELLED 时使用）。 */
    private void finishCancelled(String detail, String reason) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt != null) {
            rt.logInfo("后台同步冲突处理结果（" + reason + "）：[" + session.save.name() + "] 后台同步已取消");
        }
        this.phase = Phase.CANCELLED;
        this.titleText = "后台同步已取消";
        this.detailText = detail;
        rebuildIfCurrent();
    }

    /**
     * 处理匹配本次 requestId 的 ack。
     *
     * @param ack helper 回执
     */
    private void onAck(HelperIpc.Ack ack) {
        String status = HelperConflict.normalizeStatus(ack.status());
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        String msg = ack.message() == null ? "" : ack.message().trim();
        PushJournal.Plan j = rt == null ? null : readJournalQuietly(rt);
        String jp = j == null ? "null" : j.phase();
        if (rt != null) {
            rt.logInfo("收到取消后台推送回执：requestId=" + requestId + "，status=" + status + "，journal=" + jp
                    + (msg.isEmpty() ? "" : "，message=" + msg));
        }
        if (HelperIpc.ACK_CANCELLED.equals(status)) {
            // 以 journal 终态为准：仅 journal=CANCELLED 才宣称“已取消”（后台已清理进程树+只读对账确认进行中批次未写入远端）；
            // journal=COMPLETED → 已完成；journal 仍 pending/active/缺失 → 不宣称已取消，返回后由门禁按 journal 复核。
            if (j != null && PushJournal.PHASE_COMPLETED.equals(j.phase())) {
                finishCompleted("后台同步已完成",
                        "后台回执 " + status + "，但 journal 显示本次推送已完成（COMPLETED；已推 " + j.pushedBatches() + "/"
                                + j.plannedBatches() + " 批）。以实际结果为准：远端已包含本次提交/无未完成批次。"
                                + (msg.isEmpty() ? "" : "\n后台说明：" + msg)
                                + "\n\n已成功推送的内容保留。\n请点击“返回存档列表”，稍后重新点击该存档进入（门禁会重新检查 helper 状态）。",
                        "ack CANCELLED 但 journal COMPLETED（以 journal 为准）");
                return;
            }
            if (journalIsTerminalOutcome(j)) {
                resolveFromJournal(rt, j, "ack " + status + " 且 journal=" + jp);
                return;
            }
            finishCompleted("后台同步已结束",
                    "已收到后台取消回执（" + status + "），但 journal 尚未落盘终态（" + jp + "）：无法确认进行中的批次是否已写入远端。"
                            + (msg.isEmpty() ? "" : "\n后台说明：" + msg)
                            + "\n\n已成功推送的批次无法撤回；本地提交会保留。\n"
                            + "请点击“返回存档列表”，稍后重新点击该存档：门禁会按 journal 复核（若仍为 CANCEL_PENDING 将显示“上次取消尚未完成”，可继续取消；若已完成/已取消则直接放行）。",
                    "ack CANCELLED 但 journal=" + jp + "（待门禁复核）");
            return;
        }
        if (HelperIpc.ACK_ALREADY_DONE.equals(status)) {
            if (j != null && journalIsTerminalOutcome(j)) {
                resolveFromJournal(rt, j, "ack " + status + " 且 journal=" + jp);
                return;
            }
            if (j != null && (j.isCancelPending() || PushJournal.PHASE_ACTIVE.equals(j.phase()))) {
                finishCompleted("后台同步已结束",
                        "后台回执 " + status + "，但 journal 仍为 " + jp + "（尚未落盘终态）；请返回存档列表后重新点击该存档，门禁会按 journal 复核（必要时继续取消）。"
                                + (msg.isEmpty() ? "" : "\n后台说明：" + msg),
                        "ack " + status + " 但 journal=" + jp);
                return;
            }
            finishCompleted("后台同步已完成",
                    "后台回执 ALREADY_DONE：取消请求到达时同步已完成（已完成推送/无需推送，或已结束；以 journal/门禁复核为准）。"
                            + (msg.isEmpty() ? "" : "\n后台说明：" + msg)
                            + "\n\n已成功推送的内容保留。\n请点击“返回存档列表”，稍后重新点击该存档进入（门禁会重新检查 helper 状态）。",
                    "ALREADY_DONE（无终态 journal）");
            return;
        }
        // CANCEL_FAILED / NOT_RUNNING 等：若 journal 已是明确终态（如 COMPLETED/CANCELLED），以 journal 为准。
        if (j != null && journalIsTerminalOutcome(j)) {
            resolveFromJournal(rt, j, "ack " + status + " 但 journal=" + jp + "（以 journal 为准）");
            return;
        }
        fail("取消后台推送未确认",
                "后台 helper 回执：" + (status.isEmpty() ? "（无状态）" : status)
                        + (msg.isEmpty() ? "" : "（" + msg + "）")
                        + "。\n为避免读写冲突，仍禁止进入该存档；未宣称“已取消”，请稍后重试。\n"
                        + "若取消未在时限内完成，journal 会保持 CANCEL_PENDING：返回存档列表后重新点击该存档将显示“上次取消尚未完成”，可继续取消。",
                "ack 状态 " + status + "；journal=" + jp);
    }

    /**
     * 显示“已完成/已结束”结果（不自动打开世界）。
     *
     * @param title  标题
     * @param detail 正文
     * @param reason 日志原因
     */
    private void finishCompleted(String title, String detail, String reason) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt != null) {
            rt.logInfo("后台同步冲突处理结果（" + reason + "）：[" + session.save.name() + "] " + title);
        }
        this.phase = Phase.COMPLETED;
        this.titleText = title;
        this.detailText = detail;
        rebuildIfCurrent();
    }

    /**
     * 显示失败/未确认（仍禁止进入；可重试取消或返回）。
     *
     * @param title  标题
     * @param detail 正文
     * @param reason 日志原因
     */
    private void fail(String title, String detail, String reason) {
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt != null) {
            rt.logWarn("后台同步冲突处理未确认（" + reason + "）：[" + session.save.name() + "] " + title);
        }
        this.phase = Phase.FAILED;
        this.titleText = title;
        this.detailText = detail;
        rebuildIfCurrent();
    }

    /**
     * 写 control 请求取消并开始非阻塞轮询 ack；若重试前发现 helper 已终态/退出则直接显示已完成。
     */
    private void requestCancel() {
        if (phase == Phase.REQUESTING) {
            return;
        }
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("取消后台推送未确认", "SaveSync 运行时不可用；为避免读写冲突，仍禁止进入。请稍后重试。", "runtime 不可用");
            return;
        }
        long nowMs = System.currentTimeMillis();
        HelperIpc.State fresh = rt.readHelperState(session.save);
        if (fresh == null || fresh.isFinal() || !HelperConflict.isHelperAlive(fresh)) {
            this.state = fresh;
            finishCompleted("后台同步已结束",
                    "后台 helper 已结束/退出：\n"
                            + (fresh == null ? "（state 已不存在）" : HelperConflict.summary(fresh, nowMs))
                            + "\n\n请点击“返回存档列表”，稍后重新点击该存档进入（门禁会重新检查 helper 状态）。",
                    "发取消前 helper 已结束");
            return;
        }
        this.state = fresh;
        SaveSyncRuntime.HelperCancelRequest rr = rt.requestHelperCancel(session.save);
        if (!rr.ok()) {
            fail("取消后台推送请求发送失败",
                    "无法写入取消请求：" + rr.error() + "\n为避免读写冲突，仍禁止进入该存档；请稍后重试。",
                    "写 control 失败");
            return;
        }
        this.requestId = rr.requestId();
        long now = System.nanoTime();
        this.ackDeadlineNanos = now + HelperConflict.ACK_TIMEOUT_MS * 1_000_000L;
        this.ackFinalDeadlineNanos = this.ackDeadlineNanos + HelperConflict.ACK_GRACE_MS * 1_000_000L;
        this.graceNotified = false;
        this.nextPollNanos = now + 80_000_000L;
        this.phase = Phase.REQUESTING;
        this.titleText = "正在请求取消后台推送…";
        this.detailText = "已向后台 helper 发送取消请求（requestId=" + requestId + "）。\n"
                + "后台会先清理推送进程树、只读对账远端，再回执“已取消”（确认进行中的批次未写入远端）或“已完成”（远端已包含本次提交）。\n"
                + "已成功推送的批次无法撤回；将中止当前与后续批次，本地提交会保留；未确认前不会宣称“已取消”。\n"
                + "主等待 " + (HelperConflict.ACK_TIMEOUT_MS / 1000L) + " 秒；若 helper 仍在清理/对账，再宽限 "
                + (HelperConflict.ACK_GRACE_MS / 1000L) + " 秒（最长 "
                + ((HelperConflict.ACK_TIMEOUT_MS + HelperConflict.ACK_GRACE_MS) / 1000L) + " 秒）；期间不会进入世界。";
        rebuildIfCurrent();
    }

    /**
     * 「等待」：不取消后台 helper，直接返回世界列表（不打开世界）。
     */
    private void waitAndReturn() {
        OpenGateCoordinator.onConflictWait(session);
    }

    /**
     * 返回世界列表（不打开世界；已发出的取消请求仍由 helper 侧处理）。
     *
     * @param reason 日志原因
     */
    private void leave(String reason) {
        OpenGateCoordinator.onConflictLeave(session, reason);
    }

    /**
     * 若自身仍是当前界面则重建控件（主线程）。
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
            // 重建失败不阻塞；保留旧控件。
        }
    }

    /**
     * 渲染标题、说明（REQUESTING 时附剩余等待时间）与按钮。
     *
     * @param guiGraphics 绘制上下文
     * @param mouseX      鼠标 x
     * @param mouseY      鼠标 y
     * @param partialTick 部分 tick
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int titleColor = switch (phase) {
            case CONFLICT -> 0xFFFFD866;
            case FAILED -> 0xFFFF6B6B;
            case CANCELLED -> 0xFF9FD89F;
            case COMPLETED -> 0xFFB8D8FF;
            default -> 0xFFFFFFFF;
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
        if (phase == Phase.REQUESTING) {
            long nowNs = System.nanoTime();
            String wait;
            if (nowNs < ackDeadlineNanos) {
                long remainMs = Math.max(0L, (ackDeadlineNanos - nowNs) / 1_000_000L);
                wait = String.format(java.util.Locale.ROOT, "等待取消回执：剩余 %.1f 秒（最长 %d 秒）",
                        remainMs / 1000.0, HelperConflict.ACK_TIMEOUT_MS / 1000L);
            } else {
                long remainMs = Math.max(0L, (ackFinalDeadlineNanos - nowNs) / 1_000_000L);
                wait = String.format(java.util.Locale.ROOT, "后台正在清理/对账，继续等待取消回执：剩余 %.1f 秒（宽限至 %d 秒）",
                        remainMs / 1000.0, (HelperConflict.ACK_TIMEOUT_MS + HelperConflict.ACK_GRACE_MS) / 1000L);
            }
            guiGraphics.drawCenteredString(this.font, wait, cx, this.height - 34, 0xFFB8D8FF);
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 后台同步冲突保护 · 存档[" + session.save.name() + "] · 世界尚未打开", cx, this.height - 16,
                0xFF9A9A9A);
    }

    /**
     * @return 不暂停游戏（世界尚未打开）
     */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /**
     * Esc / 关闭：CONFLICT 视为“等待”（不取消 helper）并返回列表；其余阶段返回列表。
     */
    @Override
    public void onClose() {
        if (phase == Phase.CONFLICT) {
            waitAndReturn();
        } else {
            leave("关闭冲突界面");
        }
    }
}
