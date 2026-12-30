package dev.savesync.client;

import dev.savesync.mod.SaveSyncRuntime;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * T16 归档序号不一致界面（门禁预检：remoteSeq &gt; localSeq）：远端已归档重开，本地是旧历史/旧序号。
 *
 * <p>显示存档名、remote/local seq、远端单提交短 SHA、覆盖会丢弃本地历史/未同步改动的警告，以及“旧存档会自动备份到
 * saves 外（savesync-archive-backups）”。按钮「取消（返回存档列表）」（不做任何修改）与「强行覆盖本地并继续」
 * （{@code enqueueAdopt} + {@code ensureArchiveWorker} → 返回列表；之后点该存档被 {@link ArchiveBlockScreen} 挡到终态）。
 * 入队/启动失败红字显示、不静默；若已入队但 worker 启动失败，主按钮变为「重试启动 worker」（不重复 enqueue）。
 * 不做 5 秒倒计时（确认窗仅用于 ARCHIVE 目标确认）。</p>
 */
public final class ArchiveMismatchScreen extends Screen {
    /** 门禁会话。 */
    private final OpenGateCoordinator.Session session;
    /** 远端归档序号。 */
    private final int remoteSeq;
    /** 本地归档序号。 */
    private final int localSeq;
    /** 远端 main 单提交 SHA。 */
    private final String remoteMainSha;
    /** 目标分支。 */
    private final String branch;
    /** 错误文本（红字；null=无错误）。 */
    private String errorText;
    /** 是否已入队但 worker 启动失败（主按钮改为重试启动 worker）。 */
    private boolean enqueuedButWorkerFailed;
    /** 正在执行入队/启动（防重入）。 */
    private boolean busy;
    /** 主按钮（文案随状态变化）。 */
    private Button primaryButton;

    /**
     * 构造不一致界面。
     *
     * @param session       门禁会话
     * @param remoteSeq     远端归档序号
     * @param localSeq      本地归档序号
     * @param remoteMainSha 远端 main 单提交 SHA
     * @param branch        目标分支
     */
    public ArchiveMismatchScreen(OpenGateCoordinator.Session session, int remoteSeq, int localSeq,
                                 String remoteMainSha, String branch) {
        super(Component.literal("SaveSync · 远程已归档重开"));
        this.session = session;
        this.remoteSeq = remoteSeq;
        this.localSeq = localSeq;
        this.remoteMainSha = remoteMainSha == null ? "" : remoteMainSha;
        this.branch = branch == null || branch.isBlank() ? "main" : branch;
    }

    /**
     * @return 短 SHA（前 10 位；空则 "（未知）"）
     */
    private String shortSha() {
        if (remoteMainSha.isBlank()) {
            return "（未知）";
        }
        return remoteMainSha.length() <= 10 ? remoteMainSha : remoteMainSha.substring(0, 10);
    }

    /**
     * 说明正文。
     *
     * @return 中文说明
     */
    private String buildDetail() {
        String name = session == null || session.save == null ? "?" : session.save.name();
        return "存档 [" + name + "] 的远端已归档重开：\n"
                + "  远端归档序号：" + remoteSeq + "　　本地归档序号：" + localSeq + "\n"
                + "  远端 " + branch + " 单提交：" + shortSha() + "（40 位 SHA：" + (remoteMainSha.isBlank() ? "未知" : remoteMainSha) + "）\n\n"
                + "这说明其它设备（或你先前的一次归档重开）已把远端历史重写为归档单提交；本地仍是旧历史/旧序号。\n"
                + "若继续使用本地旧历史：会与远端分叉/冲突；**本地未同步的提交与未提交改动不会被保留到新历史**，可能被远端归档覆盖。\n\n"
                + "·「取消（返回存档列表）」：不做任何修改，返回世界列表；下次点击该存档仍会提示。\n"
                + "·「强行覆盖本地并继续」：在后台下载远端归档单提交并覆盖本地（ADOPT）。**旧本地存档会自动整目录备份到 saves 外**"
                + "（<gameDir>/savesync-archive-backups/，不会丢数据）；期间该存档被锁定不能进入；完成后重新点击该存档即可进入（归档序号对齐后走正常门禁）。\n"
                + "· ADOPT 确认后不可取消；worker 独立运行，游戏退出后可继续；中断/超时会自动续跑，失败会尽量回滚旧存档。";
    }

    /**
     * 初始化控件。
     */
    @Override
    protected void init() {
        int cx = this.width / 2;
        int y = Math.min(this.height - 64, this.height / 2 + 20);
        this.addRenderableWidget(Button.builder(Component.literal("取消（返回存档列表）"), b -> cancel())
                .bounds(cx - 230, y, 220, 20).build());
        Button primary = Button.builder(Component.literal(primaryLabel()), b -> primaryAction())
                .bounds(cx + 10, y, 220, 20).build();
        this.primaryButton = primary;
        this.addRenderableWidget(primary);
    }

    /**
     * @return 主按钮文案
     */
    private String primaryLabel() {
        return enqueuedButWorkerFailed ? "重试启动 worker" : "强行覆盖本地并继续";
    }

    /**
     * 主按钮动作：未入队→enqueueAdopt+ensureWorker；已入队但 worker 未起→仅 ensureWorker。
     */
    private void primaryAction() {
        if (busy) {
            return;
        }
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt == null) {
            fail("SaveSync 运行时不可用；未做任何修改。");
            return;
        }
        String name = session == null || session.save == null ? "?" : session.save.name();
        busy = true;
        try {
            if (enqueuedButWorkerFailed) {
                SaveSyncRuntime.EnsureWorkerResult w = rt.ensureArchiveWorker(rt.settings());
                if (w.ok()) {
                    rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + name + "] 覆盖本地（ADOPT）worker 已启动（"
                            + (w.alreadyAlive() ? "已有 worker 在运行" : "PID " + w.pid())
                            + "）；旧存档将备份到 saves 外；期间该存档不可进入，完成后重新点击即可进入。");
                    rt.logInfo("归档重开 ADOPT worker 重试启动成功：[" + name + "] " + w.message());
                    OpenGateCoordinator.onArchiveLeave(session, "ADOPT 已入队，worker 重试启动成功");
                } else {
                    fail("已入队但 worker 仍启动失败：" + w.message() + "；目标存档保持归档保护（不可进入），可重试或重启游戏自动续跑。");
                }
                return;
            }
            SaveSyncRuntime.ArchiveStartResult r = rt.startAdopt(session.save, remoteSeq, remoteMainSha);
            if (r.ok()) {
                rt.chat(SaveSyncRuntime.FeedbackKind.INFO, "[" + name + "] 已开始覆盖本地（ADOPT，remoteSeq=" + remoteSeq
                        + "）：" + r.message() + "；旧存档将自动备份到 saves 外；期间该存档不可进入，完成后重新点击即可进入。");
                rt.logInfo("归档重开 ADOPT 已开始：[" + name + "] remoteSeq=" + remoteSeq + " remoteMainSha=" + shortSha()
                        + "；" + r.message());
                OpenGateCoordinator.onArchiveLeave(session, "已入队 ADOPT 并确保 worker（remoteSeq=" + remoteSeq + "）");
            } else {
                this.enqueuedButWorkerFailed = r.enqueued();
                fail(r.message());
            }
        } finally {
            busy = false;
        }
    }

    /**
     * 显示红字错误（不静默）；若已入队则把主按钮改为重试 worker。
     */
    private void fail(String text) {
        this.errorText = text == null || text.isBlank() ? "操作失败（原因未知）" : text;
        SaveSyncRuntime rt = SaveSyncRuntime.get();
        if (rt != null) {
            String name = session == null || session.save == null ? "?" : session.save.name();
            rt.chat(SaveSyncRuntime.FeedbackKind.ERROR, "[" + name + "] 覆盖本地（ADOPT）未能开始：" + this.errorText);
            rt.logWarn("覆盖本地（ADOPT）未能开始：[" + name + "] " + this.errorText);
        }
        rebuildIfCurrent();
    }

    /**
     * 取消：返回列表，不做任何修改。
     */
    private void cancel() {
        if (busy) {
            return;
        }
        OpenGateCoordinator.onArchiveLeave(session, "取消覆盖本地（ADOPT 未入队），返回世界列表");
    }

    /**
     * 若仍是当前界面则重建控件。
     */
    private void rebuildIfCurrent() {
        try {
            if (this.minecraft != null && this.minecraft.screen == this) {
                this.rebuildWidgets();
            }
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }

    /**
     * Esc/关闭 = 取消（仅当未入队成功；若已入队 worker 失败则仍只返回列表，目标任务由 worker 续跑）。
     */
    @Override
    public void onClose() {
        if (busy) {
            return;
        }
        OpenGateCoordinator.onArchiveLeave(session, "关闭/ Esc 离开归档序号不一致界面（返回世界列表）");
    }

    /**
     * 渲染标题/说明/错误红字/按钮。
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        guiGraphics.drawCenteredString(this.font, "远程已归档重开（归档序号不一致）", cx, 18, 0xFFFFD866);
        int buttonTop = Math.min(this.height - 64, this.height / 2 + 20) - 8;
        int maxWidth = Math.max(220, this.width - 64);
        int y = 40;
        for (FormattedCharSequence line : this.font.split(Component.literal(buildDetail()), maxWidth)) {
            if (y + 9 > buttonTop) {
                break;
            }
            guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
            y += 11;
        }
        if (errorText != null && !errorText.isBlank()) {
            String err = "⚠ " + errorText;
            List<FormattedCharSequence> errLines = this.font.split(Component.literal(err), maxWidth);
            int ey = buttonTop - 12 - Math.min(errLines.size(), 4) * 11;
            for (FormattedCharSequence line : errLines) {
                if (ey + 9 > buttonTop) {
                    break;
                }
                guiGraphics.drawCenteredString(this.font, line, cx, ey, 0xFFFF6B6B);
                ey += 11;
            }
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 归档重开 · 存档[" + (session == null || session.save == null ? "?" : session.save.name())
                        + "] · 世界尚未打开", cx, this.height - 14, 0xFF9A9A9A);
    }

    /**
     * @return 不暂停游戏（世界尚未打开）
     */
    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
