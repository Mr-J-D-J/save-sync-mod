package dev.savesync.client;

import dev.savesync.mod.ArchiveConfirmTiming;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.SyncSettings;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * T16 归档重开确认窗（由世界内命令 {@code /savesync archive <存档名>} 通过 {@code ArchiveClientBridge} 打开；仅客户端）。
 *
 * <p>显示目标存档名、当前/本次归档序号、tag 预览模板、两阶段流程（先上传分片并发布 Release；**Release 成功后才**强推
 * 单提交并重置本地 main）、确认后不可取消、进程退出后可续跑、Release 失败不改 main/不重置本地等说明。
 * 按钮「取消」「继续」：**「继续」从窗口创建起 5000 ms 后才可点击**（{@link ArchiveConfirmTiming}，显示倒计时秒数）；
 * 取消/Esc 仅关闭窗口、不做任何修改。确认后调用 {@link SaveSyncRuntime#startArchive(ScannedSave)}（入队 QUEUED +
 * 启动 worker 进程），成功后聊天提示并关闭；失败（入队或 worker 启动失败）在本界面红字显示且聊天 ERROR，不静默。
 * 确认后没有取消入口。</p>
 */
public final class ArchiveConfirmScreen extends Screen {
    /** 界面阶段。 */
    enum Phase {
        /** 阅读说明 + 5 秒倒计时，可取消/关闭。 */
        READY,
        /** 入队/启动 worker 失败（红字；可重试/关闭）。 */
        ERROR
    }

    /** 目标受管存档。 */
    private final ScannedSave save;
    /** 当前本地归档序号（展示用）。 */
    private final int localSeq;
    /** 本次将分配的归档序号（= peekNextSeq，含失败预留）。 */
    private final int nextSeq;
    /** tag 预览模板（{@code <seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>}）。 */
    private final String tagPreview;
    /** 目标分支。 */
    private final String branch;
    /** 「继续」可点击的纳秒 deadline（窗口创建即计时；不因重绘重置）。 */
    private final long deadlineNanos;
    /** 当前阶段。 */
    private Phase phase = Phase.READY;
    /** 错误标题/正文（ERROR 阶段）。 */
    private String errorTitle = "";
    private String errorText = "";
    /** 是否已成功入队但 worker 启动失败（重试只 ensureWorker，不重复 enqueue）。 */
    private boolean enqueuedButWorkerFailed;
    /** 本次是否已入队（决定错误文案与重试动作）。 */
    private boolean enqueued;
    /** 正在执行确认（防重复点击）。 */
    private boolean busy;
    /** 「继续」按钮（READY 阶段每秒更新文案/可用性）。 */
    private Button continueButton;
    /** 上次渲染时的倒计时秒数（-1=未初始化）。 */
    private int lastRemainingSeconds = -1;

    /**
     * 构造确认窗（从当前运行时读取 seq/tag 预览；不写任何文件）。
     *
     * @param save 目标受管存档（非当前世界）
     */
    public ArchiveConfirmScreen(ScannedSave save) {
        super(Component.literal("SaveSync · 归档重开确认"));
        this.save = save;
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        this.localSeq = rt == null ? 0 : rt.archiveLocalSeq(save);
        this.nextSeq = rt == null ? 0 : rt.archiveNextSeq(save);
        this.tagPreview = rt == null ? null : rt.archiveTagPreview(save);
        this.branch = rt == null ? "main" : rt.settings().branch();
        this.deadlineNanos = ArchiveConfirmTiming.deadlineNanos(ArchiveConfirmTiming.startNanos());
    }

    /**
     * 说明正文（目标名/序号/tag 预览/两阶段/不可取消/可续跑/失败不重置）。
     *
     * @return 中文说明
     */
    private String buildBody() {
        String tagLine = tagPreview == null || tagPreview.isBlank()
                ? nextSeq + "-<C_sha>-<git user.name>-<yyyy-MM-dd-HH.mm>" : tagPreview;
        return "目标存档：" + save.name() + "\n"
                + "当前本地归档序号：" + localSeq + "　→　本次分配 seq=" + nextSeq
                + "（新单提交内的 savesync-archive-seq.txt 写入 " + (nextSeq + 1) + "）\n"
                + "预计 tag：" + tagLine + "\n（<C_sha> 由 worker 构造单提交 C 后确定；时间为发起时本机本地时间；实际 tag 以 worker 为准）\n\n"
                + "两阶段流程（确认后在后台独立 worker 进程执行）：\n"
                + "  ① 归档：构造无父单提交 C（当前存档快照 + workflow + seq），分片上传到临时 ref，触发 GitHub Actions 生成 Release（多个 ≤2 GiB 附件 + SHA256SUMS）。只有 Release 成功产出后才进入下一步；本阶段失败/超时不会改动远端 " + branch + "，也不会重置本地。\n"
                + "  ② 重开：确认 Release 就绪后，用单提交 C 强制推送覆盖 origin/" + branch + "（FORCE_PUSHING，不可取消），随后把本地 main 重置到 C 并校验工作区一致；旧历史不再保留在 " + branch + "（归档 Release 即备份）。\n\n"
                + "重要：\n"
                + "· 确认后【不可取消】；归档/覆盖期间该存档被门禁锁定，不能进入，也不会启动后台推送 helper。\n"
                + "· worker 是独立进程：游戏退出/被杀后会继续；若 worker 中断/超时，重启游戏或再次操作会自动续跑（state 幂等恢复）。\n"
                + "· 要求：本地工作区必须 clean（有未提交改动会失败并提示先同步）；本地不能落后/分叉于远端；目标不能是当前打开的世界。\n"
                + "· 其他设备下次进入该存档时会看到“远程已归档重开”，可选择取消或强行覆盖本地（旧存档自动备份到 saves 外）。\n"
                + "· 点「取消」或 Esc 不会做任何修改。";
    }

    /**
     * 初始化控件。
     */
    @Override
    protected void init() {
        buildButtons();
    }

    /**
     * 按阶段构建按钮。
     */
    private void buildButtons() {
        this.continueButton = null;
        int cx = this.width / 2;
        int y = this.height - 54;
        if (phase == Phase.READY) {
            addButton("取消", cx - 160, y, 150, 20, b -> closeWithoutChange());
            long now = System.nanoTime();
            Button cont = Button.builder(Component.literal(ArchiveConfirmTiming.buttonLabel(deadlineNanos, now)),
                    b -> confirm()).bounds(cx + 10, y, 150, 20).build();
            boolean can = ArchiveConfirmTiming.canContinue(deadlineNanos, now);
            cont.active = can;
            this.continueButton = cont;
            this.addRenderableWidget(cont);
            this.lastRemainingSeconds = ArchiveConfirmTiming.remainingSeconds(deadlineNanos, now);
        } else {
            addButton(enqueuedButWorkerFailed ? "重试启动 worker" : "重试", cx - 160, y, 150, 20, b -> retry());
            addButton("关闭", cx + 10, y, 150, 20, b -> closeWithoutChange());
        }
    }

    /**
     * 添加按钮。
     */
    private void addButton(String text, int x, int y, int w, int h, Button.OnPress action) {
        this.addRenderableWidget(Button.builder(Component.literal(text), action).bounds(x, y, w, h).build());
    }

    /**
     * 每秒更新「继续」按钮文案与可用性（不重建控件；不重置计时）。
     */
    @Override
    public void tick() {
        super.tick();
        if (phase != Phase.READY || continueButton == null) {
            return;
        }
        long now = System.nanoTime();
        int sec = ArchiveConfirmTiming.remainingSeconds(deadlineNanos, now);
        if (sec != lastRemainingSeconds) {
            lastRemainingSeconds = sec;
            continueButton.setMessage(Component.literal(ArchiveConfirmTiming.buttonLabel(deadlineNanos, now)));
            continueButton.active = ArchiveConfirmTiming.canContinue(deadlineNanos, now);
        }
    }

    /**
     * 点「继续」：入队 ARCHIVE（QUEUED）并启动 worker；成功→聊天提示+关闭；失败→本界面红字+ERROR 聊天。
     */
    private void confirm() {
        if (busy || phase != Phase.READY || !ArchiveConfirmTiming.canContinue(deadlineNanos, System.nanoTime())) {
            return;
        }
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            showError(false, "归档重开未能开始", "SaveSync 运行时不可用；未做任何修改。");
            return;
        }
        busy = true;
        try {
            SaveSyncRuntime.ArchiveStartResult r = rt.startArchive(save);
            if (r.ok()) {
                String seq = r.op() == null ? String.valueOf(nextSeq) : String.valueOf(r.op().seq());
                rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + save.name() + "] 归档重开已开始（ARCHIVE，seq=" + seq + "）："
                        + r.message() + "；后台将先发布 Release，成功后才强推单提交；期间该存档不可进入、确认后不可取消；"
                        + "游戏退出后可续跑；日志：" + rt.archiveWorkerLogFile());
                rt.logInfo("归档重开已开始（ARCHIVE）：[" + save.name() + "] seq=" + seq + "；" + r.message());
                closeScreen();
            } else {
                rt.chat(SaveSyncRuntime.FeedbackKind.ERROR, "[" + save.name() + "] 归档重开未开始：" + r.message());
                showError(r.enqueued(), r.enqueued() ? "归档任务已入队，但后台 worker 未启动" : "归档重开未能开始", r.message());
            }
        } finally {
            busy = false;
        }
    }

    /**
     * ERROR 重试：已入队（worker 失败）→ 只 ensureArchiveWorker；未入队（enqueue 失败）→ 重新 confirm。
     */
    private void retry() {
        if (busy || phase != Phase.ERROR) {
            return;
        }
        if (!enqueued) {
            this.phase = Phase.READY;
            rebuildIfCurrent();
            confirm();
            return;
        }
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            showError(true, "归档任务已入队，但后台 worker 未启动", "SaveSync 运行时不可用；无法重试启动 worker。");
            return;
        }
        busy = true;
        try {
            SaveSyncRuntime.EnsureWorkerResult w = rt.ensureArchiveWorker(rt.settings());
            if (w.ok()) {
                rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + save.name() + "] 归档重开 worker 已启动（"
                        + (w.alreadyAlive() ? "已有 worker 在运行" : "PID " + w.pid()) + "）；目标存档保持归档保护，完成后可进入。");
                closeScreen();
            } else {
                rt.chat(SaveSyncRuntime.FeedbackKind.ERROR, "[" + save.name() + "] 归档 worker 仍启动失败：" + w.message());
                showError(true, "归档任务已入队，但后台 worker 仍未启动", w.message());
            }
        } finally {
            busy = false;
        }
    }

    /**
     * 切到 ERROR 阶段并显示红字（不静默）。
     */
    private void showError(boolean enqueued, String title, String text) {
        this.enqueued = enqueued;
        this.enqueuedButWorkerFailed = enqueued;
        this.phase = Phase.ERROR;
        this.errorTitle = title == null ? "归档重开未能开始" : title;
        this.errorText = text == null ? "" : text;
        rebuildIfCurrent();
    }

    /**
     * 若自身仍是当前界面则重建控件。
     */
    private void rebuildIfCurrent() {
        try {
            if (this.minecraft != null && this.minecraft.screen == this) {
                this.rebuildWidgets();
            }
        } catch (RuntimeException ignored) {
            // 重建失败不阻塞。
        }
    }

    /**
     * 取消/Esc/关闭：仅关闭窗口返回游戏，不做任何修改。
     */
    private void closeWithoutChange() {
        if (busy) {
            return;
        }
        closeScreen();
    }

    /**
     * 关闭当前界面回到游戏（命令打开的窗口；无父界面）。
     */
    private void closeScreen() {
        try {
            if (this.minecraft != null) {
                this.minecraft.setScreen(null);
            }
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }

    /**
     * Esc / 关闭：仅关闭窗口返回游戏（不做任何修改；确认成功/入队失败已单独处理）。
     */
    @Override
    public void onClose() {
        closeWithoutChange();
    }

    /**
     * 渲染标题、说明、错误红字、倒计时与按钮。
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int buttonTop = this.height - 58;
        if (phase == Phase.READY) {
            guiGraphics.drawCenteredString(this.font, "归档重开确认（ARCHIVE）", cx, 14, 0xFFFFD866);
            int y = 32;
            int maxWidth = Math.max(220, this.width - 64);
            List<FormattedCharSequence> lines = this.font.split(Component.literal(buildBody()), maxWidth);
            for (FormattedCharSequence line : lines) {
                if (y + 9 > buttonTop) {
                    break;
                }
                guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
                y += 11;
            }
            String countdown = ArchiveConfirmTiming.countdownLabel(deadlineNanos, System.nanoTime());
            guiGraphics.drawCenteredString(this.font, countdown, cx, this.height - 28,
                    ArchiveConfirmTiming.canContinue(deadlineNanos, System.nanoTime()) ? 0xFF9FD89F : 0xFFFFD866);
        } else {
            guiGraphics.drawCenteredString(this.font, errorTitle, cx, 40, 0xFFFF6B6B);
            int y = 64;
            int maxWidth = Math.max(220, this.width - 64);
            List<FormattedCharSequence> lines = this.font.split(Component.literal(
                    (errorText == null || errorText.isBlank() ? "（无错误详情）" : errorText)
                            + "\n\n" + (enqueued
                            ? "归档任务已写入队列（QUEUED），目标存档已进入归档保护（门禁会 Block，不能进入）；"
                            + "可点「重试启动 worker」或重启游戏自动续跑；归档/覆盖完成或失败后目标解除锁定。"
                            : "未写入任何归档任务、未修改存档；可点「重试」再次确认（或「关闭」返回游戏）。")),
                    maxWidth);
            for (FormattedCharSequence line : lines) {
                if (y + 9 > buttonTop) {
                    break;
                }
                guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFFFB0B0);
                y += 11;
            }
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 归档重开 · 目标存档[" + save.name() + "] · 确认前未做任何修改", cx, this.height - 14, 0xFF9A9A9A);
    }

    /**
     * @return 不暂停游戏（世界继续运行；窗口内只是阅读/确认）
     */
    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
