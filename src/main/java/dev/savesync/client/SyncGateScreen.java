package dev.savesync.client;

import dev.savesync.core.SyncResult;
import dev.savesync.mod.OpenPolicy;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * 打开受管世界前的同步门禁界面（纯客户端）：同步中 / 脏工作区确认 / 错误与离线跳过。
 *
 * <p>按钮行为全部委托给 {@link OpenGateCoordinator}；所有文字中文；任何操作都不阻塞渲染线程。
 */
public final class SyncGateScreen extends Screen {
    /** 当前阶段。 */
    enum Phase {
        /** 后台同步中。 */
        PROGRESS,
        /** 等待用户决定如何处理本地未提交改动。 */
        CONFIRM,
        /** 错误/拒绝/分叉；可重试、返回或显式离线跳过。 */
        ERROR
    }

    /** 门禁会话。 */
    private final OpenGateCoordinator.Session session;
    /** 当前阶段。 */
    private Phase phase = Phase.PROGRESS;
    /** 标题（中文）。 */
    private String titleText = "正在同步存档…";
    /** 详情（中文，可多行）。 */
    private String detailText = "后台检查本地与远端状态；世界尚未打开，可随时取消。";
    /** CONFIRM/ERROR 阶段的 core 结果（可为 null）。 */
    private SyncResult result;
    /** 是否已触发首次拉取。 */
    private boolean started;
    /** 是否正在 init() 内部（避免重入 rebuildWidgets）。 */
    private boolean initializing;

    /**
     * 构造门禁界面。
     *
     * @param session 会话
     */
    public SyncGateScreen(OpenGateCoordinator.Session session) {
        super(Component.literal("SaveSync · 同步存档"));
        this.session = session;
    }

    /**
     * 初始化控件；首次初始化时启动后台拉取。
     */
    @Override
    protected void init() {
        initializing = true;
        try {
            buildButtons();
            if (!started) {
                started = true;
                OpenGateCoordinator.startPull(session, this, dev.savesync.core.SyncOptions.defaults());
            }
        } finally {
            initializing = false;
        }
    }

    /**
     * 按当前阶段构建按钮。
     */
    private void buildButtons() {
        int cx = this.width / 2;
        switch (phase) {
            case PROGRESS -> {
                addButton("取消并返回", cx - 90, Math.min(this.height - 36, this.height / 2 + 56), 180, 20,
                        b -> OpenGateCoordinator.onCancel(session, this), true);
            }
            case CONFIRM -> {
                int y = Math.min(this.height - 118, this.height / 2 + 8);
                int state = result == null ? 0 : 1;
                if (result != null && OpenPolicy.allowsForceMerge(result.state)) {
                    addButton("强制合并（保留本地改动）", cx - 140, y, 280, 20,
                            b -> OpenGateCoordinator.onConfirmForceMerge(session, this), true);
                    y += 24;
                }
                if (result != null && OpenPolicy.allowsOverwrite(result.state)) {
                    addButton("覆盖本地（丢弃未提交改动，危险）", cx - 140, y, 280, 20,
                            b -> OpenGateCoordinator.onConfirmOverwrite(session, this), true);
                    y += 24;
                }
                if (result != null && OpenPolicy.allowsKeepLocal(result.state)) {
                    addButton("保留本地并进入（不拉取，退出后再同步）", cx - 140, y, 280, 20,
                            b -> OpenGateCoordinator.onConfirmKeepLocal(session, this), true);
                    y += 24;
                }
                addButton("取消并返回存档列表", cx - 140, y, 280, 20,
                        b -> OpenGateCoordinator.onCancel(session, this), true);
                if (state == 0) {
                    // 理论上不会进入（CONFIRM 必带 result）；保底返回按钮。
                    addButton("取消并返回", cx - 90, Math.min(this.height - 36, this.height / 2 + 56), 180, 20,
                            b -> OpenGateCoordinator.onCancel(session, this), true);
                }
            }
            case ERROR -> {
                int y = Math.min(this.height - 100, this.height / 2 + 8);
                addButton("重试同步", cx - 150, y, 300, 20,
                        b -> OpenGateCoordinator.onRetry(session, this), true);
                y += 24;
                addButton("返回存档列表", cx - 150, y, 300, 20,
                        b -> OpenGateCoordinator.onCancel(session, this), true);
                if (result != null && OpenPolicy.allowsOfflineProceed(result.outcome, result.errorCode)) {
                    y += 24;
                    addButton("仍要进入（不同步，不推荐；本次不自动推送）", cx - 150, y, 300, 20,
                            b -> OpenGateCoordinator.onOfflineProceed(session, this), true);
                }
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
     * @param action 点击动作
     * @param active 是否可用
     */
    private void addButton(String text, int x, int y, int width, int height,
                           Button.OnPress action, boolean active) {
        Button button = Button.builder(Component.literal(text), action).bounds(x, y, width, height).build();
        button.active = active;
        this.addRenderableWidget(button);
    }

    /**
     * 切到“同步中”阶段（不重建按钮）。
     *
     * @param title  标题
     * @param detail 详情
     */
    void showProgress(String title, String detail) {
        this.phase = Phase.PROGRESS;
        this.titleText = title == null ? "正在同步存档…" : title;
        this.detailText = detail == null ? "" : detail;
        this.result = null;
        rebuildIfCurrent();
    }

    /**
     * 切到“需要确认”阶段。
     *
     * @param r core 结果
     */
    void showConfirm(SyncResult r) {
        this.phase = Phase.CONFIRM;
        this.result = r;
        this.titleText = "检测到本地存档有未提交改动";
        StringBuilder sb = new StringBuilder();
        if (r != null) {
            if (r.message != null && !r.message.isBlank()) {
                sb.append(r.message).append('\n');
            }
            for (String w : r.warnings) {
                sb.append("⚠ ").append(w).append('\n');
            }
            sb.append("默认不会覆盖或丢弃你的本地改动。请明确选择处理方式：\n");
            if (OpenPolicy.allowsForceMerge(r.state)) {
                sb.append("· 强制合并：stash 本地改动 → 对齐远端 → 尝试恢复；冲突时保留 stash 并停止。\n");
            }
            sb.append("· 覆盖本地：丢弃未提交改动并对齐远端（危险，会二次确认）。\n");
            sb.append("· 保留本地并进入：不拉取远端，直接使用本地存档；退出后可能需要手动处理再同步。\n");
            sb.append("· 取消：返回存档列表，不做任何改动。");
        }
        this.detailText = sb.toString();
        rebuildIfCurrent();
    }

    /**
     * 切到“错误/阻塞”阶段。
     *
     * @param title  标题
     * @param detail 详情
     * @param r      core 结果（可为 null）
     */
    void showError(String title, String detail, SyncResult r) {
        this.phase = Phase.ERROR;
        this.result = r;
        this.titleText = title == null ? "无法安全同步此存档" : title;
        this.detailText = detail == null ? "" : detail;
        rebuildIfCurrent();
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
     * 渲染标题、详情与按钮。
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
            case CONFIRM -> 0xFFFFD866;
            case ERROR -> 0xFFFF6B6B;
            default -> 0xFFFFFFFF;
        };
        guiGraphics.drawCenteredString(this.font, this.titleText, cx, 18, titleColor);
        int maxWidth = Math.max(160, this.width - 48);
        List<FormattedCharSequence> lines = this.font.split(Component.literal(this.detailText), maxWidth);
        // 估算按钮起始 y，限制文字不超过按钮区域。
        int limit;
        if (phase == Phase.CONFIRM) {
            limit = Math.min(this.height - 124, this.height / 2 + 4);
        } else if (phase == Phase.ERROR) {
            limit = Math.min(this.height - 104, this.height / 2 + 4);
        } else {
            limit = Math.min(this.height - 44, this.height / 2 + 50);
        }
        int y = 40;
        for (FormattedCharSequence line : lines) {
            if (y + 9 > limit) {
                break;
            }
            guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
            y += 11;
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 自动同步门禁 · 存档[" + session.save.name() + "] · 世界尚未打开", cx, this.height - 14,
                0xFF9A9A9A);
    }

    /**
     * @return 不暂停游戏（此时世界尚未打开）
     */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /**
     * 按 Esc / 关闭按钮即取消并返回。
     */
    @Override
    public void onClose() {
        OpenGateCoordinator.onCancel(session, this);
    }
}
