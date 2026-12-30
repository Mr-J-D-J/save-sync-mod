package dev.savesync.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * T16 归档序号预检等待界面（后台线程执行 {@code ArchiveRemote.read}，不阻塞客户端主线程/渲染）。
 *
 * <p>预检完成由 {@code OpenGateCoordinator.onArchivePrecheckResult} 处理：mismatch→{@link ArchiveMismatchScreen}；
 * 相等/legacy/失败→原同步门禁（{@link SyncGateScreen}，其 20s 超时/无法连接 GitHub 流程照旧）。用户点「取消（返回存档列表）」
 * 或 Esc/关闭 → {@code onArchiveCheckingCancel}：cancelled=true、generation+1，迟到的预检结果被丢弃，不打开世界、
 * 不启动同步、无 worldActive 残留。</p>
 */
public final class ArchiveCheckingScreen extends Screen {
    /** 门禁会话。 */
    private final OpenGateCoordinator.Session session;
    /** 是否已启动预检（init 只触发一次）。 */
    private boolean started;

    /**
     * 构造等待界面。
     *
     * @param session 门禁会话
     */
    public ArchiveCheckingScreen(OpenGateCoordinator.Session session) {
        super(Component.literal("SaveSync · 归档序号预检"));
        this.session = session;
    }

    /**
     * 初始化：唯一按钮「取消（返回存档列表）」+ 触发后台预检。
     */
    @Override
    protected void init() {
        int cx = this.width / 2;
        int y = Math.min(this.height - 70, this.height / 2 + 24);
        this.addRenderableWidget(Button.builder(Component.literal("取消（返回存档列表）"), b -> cancel())
                .bounds(cx - 150, y, 300, 20).build());
        if (!started) {
            started = true;
            OpenGateCoordinator.startArchivePrecheck(session, this);
        }
    }

    /**
     * 取消：丢弃迟到预检结果、返回列表、不打开世界。
     */
    private void cancel() {
        OpenGateCoordinator.onArchiveCheckingCancel(session);
    }

    /**
     * Esc/关闭 = 取消。
     */
    @Override
    public void onClose() {
        cancel();
    }

    /**
     * 渲染标题/说明/按钮。
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        guiGraphics.drawCenteredString(this.font, "正在检查归档序号…", cx, 24, 0xFFFFD866);
        String detail = "正在向远端只读查询该存档的归档序号（不下载存档内容、不修改本地、不启动同步）。\n"
                + "若远端归档序号更高，会提示“远程已归档重开”，由你选择取消或强行覆盖本地；\n"
                + "若序号一致/无归档序号（legacy），继续原有更新检查；若查询失败/超时，将交回原有同步门禁处理（不会直接打开世界）。";
        int maxWidth = Math.max(220, this.width - 72);
        int y = 54;
        for (var line : this.font.split(Component.literal(detail), maxWidth)) {
            guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
            y += 11;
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
