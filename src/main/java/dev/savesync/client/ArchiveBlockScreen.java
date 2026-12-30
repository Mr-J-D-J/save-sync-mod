package dev.savesync.client;

import dev.savesync.archive.ArchiveOp;
import dev.savesync.mod.ArchiveGatePolicy;
import dev.savesync.mod.SaveSyncRuntime;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * T16 归档重开进行中拦截界面（门禁最高优先级）：目标存档存在非终态 archive op（ARCHIVE 或 ADOPT）时显示。
 *
 * <p>只显示“该存档正在归档重开（阶段…），不能进入、不可打断”与**唯一按钮「返回存档列表」**；
 * 不 startSync、不 openWorld、不提供取消（确认后的归档/覆盖不可取消）。Esc/关闭同样返回列表。
 * 无论 {@code [archive].enabled}、{@code autoPull}、{@code enabled} 如何都挡。</p>
 */
public final class ArchiveBlockScreen extends Screen {
    /** 门禁会话（返回列表/原界面）。 */
    private final OpenGateCoordinator.Session session;
    /** 活跃归档操作（展示阶段/模式/seq/tag）。 */
    private final ArchiveOp op;
    /** 标题/正文。 */
    private final String titleText;
    private final String detailText;

    /**
     * 构造拦截界面。
     *
     * @param session 门禁会话
     * @param op      活跃 archive op
     */
    public ArchiveBlockScreen(OpenGateCoordinator.Session session, ArchiveOp op) {
        super(Component.literal("SaveSync · 归档重开进行中"));
        this.session = session;
        this.op = op;
        this.titleText = "该存档正在归档重开，不能进入";
        this.detailText = buildDetail(session, op);
    }

    /**
     * 生成说明（存档名/模式/阶段/不可打断/完成后重进/日志位置）。
     *
     * @param session 会话
     * @param op      op（可 null）
     * @return 中文说明
     */
    static String buildDetail(OpenGateCoordinator.Session session, ArchiveOp op) {
        String name = session == null || session.save == null ? "?" : session.save.name();
        String mode = op == null ? "归档重开" : ArchiveGatePolicy.modeLabel(op.mode());
        String phase = op == null ? "未知阶段" : ArchiveGatePolicy.phaseLabel(op.phase());
        StringBuilder sb = new StringBuilder();
        sb.append("存档 [").append(name).append("] 正在归档重开（").append(mode).append("，阶段：").append(phase)
                .append("）。\n不能进入，也不可打断。\n");
        if (op != null) {
            if (op.seq() > 0 || op.reservedSeq() > 0) {
                sb.append("归档序号：").append(op.seq() > 0 ? op.seq() : op.reservedSeq()).append("；");
            }
            if (op.tagName() != null && !op.tagName().isBlank()) {
                sb.append("tag：").append(op.tagName()).append("；");
            }
            if (op.message() != null && !op.message().isBlank()) {
                sb.append("进度：").append(op.message());
            }
            sb.append('\n');
        }
        sb.append("\n· 归档模式：先上传分片并发布 Release；只有 Release 成功产出后才会强推单提交（失败不改 main、不重置本地）。\n");
        sb.append("· 覆盖本地（ADOPT）：下载远端单提交覆盖本地；旧存档会先备份到 saves 外（savesync-archive-backups），期间同样锁定。\n");
        sb.append("· 该过程不可取消；请等待其完成（COMPLETED）或失败（FAILED）——之后重新点击该存档即可继续。\n");
        sb.append("· 不要强杀 worker/删除 config/savesync/archive 下的状态文件；若 worker 被中断或超时，重启游戏/再次操作会自动续跑未完成步骤。\n");
        try {
            SaveSyncRuntime rt = SaveSyncRuntime.get();
            if (rt != null) {
                sb.append("· 归档日志：").append(rt.archiveWorkerLogFile());
            }
        } catch (RuntimeException ignored) {
            // 日志路径仅展示用。
        }
        return sb.toString();
    }

    /**
     * 初始化控件：唯一按钮「返回存档列表」。
     */
    @Override
    protected void init() {
        int cx = this.width / 2;
        int y = Math.min(this.height - 70, this.height / 2 + 24);
        Button back = Button.builder(Component.literal("返回存档列表"), b -> leave())
                .bounds(cx - 150, y, 300, 20).build();
        this.addRenderableWidget(back);
    }

    /**
     * 返回世界列表（不打开世界）。
     */
    private void leave() {
        OpenGateCoordinator.onArchiveLeave(session, "归档重开进行中（" + (op == null ? "?" : op.phase()) + "），返回世界列表");
    }

    /**
     * Esc/关闭 = 返回存档列表。
     */
    @Override
    public void onClose() {
        leave();
    }

    /**
     * 渲染标题/说明/按钮。
     */
    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        guiGraphics.drawCenteredString(this.font, this.titleText, cx, 20, 0xFFFFD866);
        int maxWidth = Math.max(200, this.width - 56);
        int buttonTop = Math.min(this.height - 70, this.height / 2 + 24) - 10;
        List<FormattedCharSequence> lines = this.font.split(Component.literal(this.detailText), maxWidth);
        int y = 44;
        for (FormattedCharSequence line : lines) {
            if (y + 9 > buttonTop) {
                break;
            }
            guiGraphics.drawCenteredString(this.font, line, cx, y, 0xFFE0E0E0);
            y += 11;
        }
        guiGraphics.drawCenteredString(this.font,
                "SaveSync 归档重开保护 · 存档[" + (session == null || session.save == null ? "?" : session.save.name())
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
