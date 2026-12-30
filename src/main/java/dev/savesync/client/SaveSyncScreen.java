package dev.savesync.client;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.InitResult;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncException;
import dev.savesync.core.SyncOptions;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.mod.OpenPolicy;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.mod.ArchiveGatePolicy;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.ScanSnapshot;
import dev.savesync.mod.SyncMessages;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * SaveSync 存档管理界面（纯客户端；中文）。
 *
 * <p>扫描并展示所有存档的只读分类（受管 / 未受管 / 公开或禁写仓库 / 无 .git / 探测失败）与原因；
 * 仅对受管存档启用「拉取所选 / 推送所选 / 重试所选 / 初始化所选」。非受管存档只能查看，任何按钮均禁用。
 * 这个世界打开期间，对当前世界对应存档的操作按钮禁用并提示；其他存档允许操作（core 另有 session.lock 兜底）。
 *
 * <p>脏工作区拉取默认不覆盖：若返回 {@code NEEDS_CONFIRM}，界面会显示「强制合并 / 覆盖本地（危险，二次确认）/
 * 保留本地 / 取消」选项，绝不静默丢弃本地改动。
 */
public final class SaveSyncScreen extends Screen {
    /** 每行高度。 */
    private static final int ROW_H = 22;
    /** 返回的父界面。 */
    private final Screen parent;
    /** 最近一次扫描快照（null 表示尚未扫描完成）。 */
    private ScanSnapshot snapshot;
    /** 当前选中的行（-1 表示未选中）。 */
    private int selectedIndex = -1;
    /** 当前页（0 起始）。 */
    private int page;
    /** 是否正在扫描。 */
    private boolean scanning;
    /** 是否已经发起过首次扫描。 */
    private boolean scanRequested;
    /** 最近一次操作的状态文本（显示在界面内；同时 core 结果也写入日志）。 */
    private String statusText;
    /** 等待用户确认的拉取结果（NEEDS_CONFIRM 时非 null）。 */
    private SyncResult pendingConfirm;
    /** 等待确认对应的存档路径（避免切换选中行后误操作）。 */
    private java.nio.file.Path pendingConfirmPath;
    /** 当前可见行数（随窗口尺寸变化，在 init 中更新）。 */
    private int visibleRows = 5;

    /**
     * 构造界面。
     *
     * @param parent 父界面（关闭时返回；可为 null）
     */
    public SaveSyncScreen(Screen parent) {
        super(Component.translatable("savesync.screen.title"));
        this.parent = parent;
    }

    /**
     * 启动或重建界面控件；首次打开时异步扫描。
     */
    @Override
    protected void init() {
        visibleRows = Math.max(2, Math.min(8, (this.height - 150) / ROW_H));
        List<ScannedSave> saves = snapshot == null ? List.of() : snapshot.saves();
        if (selectedIndex >= saves.size()) {
            selectedIndex = saves.isEmpty() ? -1 : saves.size() - 1;
        }
        if (selectedIndex < 0 && !saves.isEmpty()) {
            selectedIndex = 0;
        }
        int maxPage = Math.max(0, (saves.size() - 1) / visibleRows);
        page = Math.max(0, Math.min(page, maxPage));
        buildButtons(saves);
        if (!scanRequested) {
            scanRequested = true;
            requestScan();
        }
    }

    /**
     * 按当前状态构建按钮。
     *
     * @param saves 当前快照的存档列表
     */
    private void buildButtons(List<ScannedSave> saves) {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        if (runtime == null) {
            return;
        }
        // 存档行按钮。
        int start = page * visibleRows;
        int end = Math.min(saves.size(), start + visibleRows);
        for (int i = start; i < end; i++) {
            ScannedSave save = saves.get(i);
            String prefix = i == selectedIndex ? "▶ " : "   ";
            // task-13 加分项：列表直接标出“后台同步中”（helper 存活且非终态；含本局 helper 等待游戏退出）。
            String activity = "";
            try {
                String act = runtime.helperActivityLabel(save.path());
                if (act != null && !act.isBlank()) {
                    activity += "  · " + act;
                }
                // T14：分片推送未完成 / 上次取消尚未完成 的 journal 标记。
                String jl = runtime.pushJournalLabel(save.path());
                if (jl != null && !jl.isBlank()) {
                    activity += "  · " + jl;
                }
                // T16：归档重开/覆盖本地进行中的标记（门禁 Block / 手动操作禁用）。
                String al = runtime.archiveActivityLabel(save.path());
                if (al != null && !al.isBlank()) {
                    activity += "  · " + al;
                }
            } catch (RuntimeException ignored) {
                // 状态读取失败不影响列表。
            }
            String label = prefix + (i + 1) + ". " + save.name() + "  [" + save.kind().label() + "]  · "
                    + save.rootLabel() + activity;
            final int index = i;
            Button row = Button.builder(Component.literal(label), b -> {
                        selectedIndex = index;
                        if (pendingConfirm != null && !save.path().equals(pendingConfirmPath)) {
                            pendingConfirm = null;
                            pendingConfirmPath = null;
                        }
                        rebuildIfCurrent();
                    })
                    .bounds(16, 48 + (i - start) * ROW_H, Math.max(120, this.width - 32), 20)
                    .build();
            row.setTooltip(Tooltip.create(Component.literal(save.entry().reason)));
            this.addRenderableWidget(row);
        }

        ScannedSave selected = selected();
        boolean hasSelection = selected != null;
        boolean busy = hasSelection && runtime.isBusy(selected.path());
        boolean worldLocked = hasSelection && runtime.isActiveWorldSave(selected.path());
        // task-13：外部旧游戏遗留的活跃 helper 正在提交/推送该存档时，禁用手动改档操作（避免跨进程并发写）。
        boolean helperBusy = hasSelection && runtime.blockingHelperState(selected) != null;
        // T14：journal 未完成 / 取消待确认时也禁用手动改档操作（应由进入该存档时的提示界面处理）。
        boolean journalPending = hasSelection && runtime.pushJournalLabel(selected.path()) != null;
        // T16：归档重开/覆盖本地进行中 → 禁用手动改档操作（由归档流程独占；完成/失败后再操作）。
        boolean archiveBusy = hasSelection && runtime.archiveActive(selected);
        boolean actionEnabled = hasSelection && selected.managed() && !busy && !worldLocked && !helperBusy && !journalPending
                && !archiveBusy;
        boolean confirming = pendingConfirm != null && hasSelection && selected.path().equals(pendingConfirmPath);

        int row1Y = this.height - 50;
        int row2Y = this.height - 26;
        int margin = 16;
        int gap = 4;
        int fullW = this.width - margin * 2;
        int quarterW = (fullW - gap * 3) / 4;
        int quarterX0 = margin;
        int quarterX1 = quarterX0 + quarterW + gap;
        int quarterX2 = quarterX1 + quarterW + gap;
        int quarterX3 = quarterX2 + quarterW + gap;

        if (confirming) {
            // 脏工作区确认行：绝不静默覆盖。
            int x = margin;
            int each = (fullW - gap * 3) / 4;
            if (OpenPolicy.allowsForceMerge(pendingConfirm.state)) {
                addAction("强制合并", x, row1Y, each,
                        "stash 本地改动 → 对齐远端 → 尝试恢复（冲突时保留 stash 并停止）",
                        b -> chooseDirty(DirtyDecision.FORCE_MERGE), true);
            }
            // 无论是否提供“强制合并”，都要为每个实际添加/预留的按钮推进 x，
            // 否则 BEHIND_DIRTY / HISTORY_MATCH 下“覆盖本地”会与“强制合并”重叠、后续按钮整体左移。
            x += each + gap;
            if (OpenPolicy.allowsOverwrite(pendingConfirm.state)) {
                addAction("覆盖本地(危险)", x, row1Y, each,
                        "丢弃本地未提交改动并对齐远端（会二次确认）",
                        b -> chooseDirty(DirtyDecision.OVERWRITE_LOCAL), true);
            }
            x += each + gap;
            if (OpenPolicy.allowsKeepLocal(pendingConfirm.state)) {
                addAction("保留本地", x, row1Y, each,
                        "不拉取远端；保留本地存档并退出确认状态",
                        b -> chooseDirty(DirtyDecision.KEEP_LOCAL), true);
            }
            x += each + gap;
            addAction("取消", x, row1Y, each, "取消本次拉取，不改动任何文件", b -> {
                pendingConfirm = null;
                pendingConfirmPath = null;
                statusText = "已取消拉取（未改动任何文件）。";
                rebuildIfCurrent();
            }, true);
            // 第二行：重新扫描 / 关闭。
            addAction("重新扫描", quarterX0, row2Y, quarterW, "只读重新扫描所有存档根目录",
                    b -> requestScan(), !scanning);
            addAction("关闭", quarterX3, row2Y, quarterW, "返回上一界面", b -> onClose(), true);
            return;
        }

        addAction("拉取所选", quarterX0, row1Y, quarterW,
                "先 fetch 再安全评估本地/远端状态（默认不覆盖本地改动）", b -> beginPull(null), actionEnabled);
        addAction("推送所选", quarterX1, row1Y, quarterW,
                "提交并推送本地改动（仅受管；世界打开时禁止）", b -> beginPush(), actionEnabled);
        addAction("重试所选", quarterX2, row1Y, quarterW,
                "补推上次失败遗留的本地提交", b -> beginRetry(), actionEnabled);
        addAction("初始化所选", quarterX3, row1Y, quarterW,
                "显式初始化：仅受管仓库的排除清理/首次基线；不会自动 git init", b -> beginInit(), actionEnabled);

        addAction("上一页", quarterX0, row2Y, quarterW, "上一页", b -> {
            if (page > 0) {
                page--;
                rebuildIfCurrent();
            }
        }, page > 0);
        addAction("下一页", quarterX1, row2Y, quarterW, "下一页", b -> {
            if ((page + 1) * visibleRows < saves.size()) {
                page++;
                rebuildIfCurrent();
            }
        }, (page + 1) * visibleRows < saves.size());
        addAction("重新扫描", quarterX2, row2Y, quarterW, "只读重新扫描所有存档根目录",
                b -> requestScan(), !scanning);
        addAction("关闭", quarterX3, row2Y, quarterW, "返回上一界面", b -> onClose(), true);
    }

    /**
     * 添加操作按钮。
     *
     * @param text   文本
     * @param x      x
     * @param y      y
     * @param width  宽
     * @param tip    悬停提示
     * @param action 动作
     * @param active 是否启用
     */
    private void addAction(String text, int x, int y, int width, String tip, Button.OnPress action, boolean active) {
        Button button = Button.builder(Component.literal(text), action).bounds(x, y, Math.max(40, width), 20).build();
        button.active = active;
        if (tip != null) {
            button.setTooltip(Tooltip.create(Component.literal(tip)));
        }
        this.addRenderableWidget(button);
    }

    /**
     * @return 当前选中的存档；无则 null
     */
    private ScannedSave selected() {
        if (snapshot == null || selectedIndex < 0 || selectedIndex >= snapshot.saves().size()) {
            return null;
        }
        return snapshot.saves().get(selectedIndex);
    }

    /**
     * 仅当本界面仍是当前界面时重建控件（主线程）。
     */
    private void rebuildIfCurrent() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.screen == this) {
                this.rebuildWidgets();
            }
        } catch (RuntimeException ignored) {
            // 重建失败不阻塞。
        }
    }

    /**
     * 发起只读重新扫描（worker 线程；完成后回主线程重建）。
     */
    private void requestScan() {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        Minecraft mc = Minecraft.getInstance();
        if (runtime == null || mc == null) {
            return;
        }
        scanning = true;
        statusText = "正在只读扫描所有存档…";
        rebuildIfCurrent();
        runtime.scanAsync(snap -> mc.execute(() -> {
            this.snapshot = snap;
            this.scanning = false;
            if (this.statusText != null && this.statusText.startsWith("正在只读扫描")) {
                this.statusText = null;
            }
            List<ScannedSave> saves = snap.saves();
            if (selectedIndex >= saves.size()) {
                selectedIndex = saves.isEmpty() ? -1 : saves.size() - 1;
            }
            if (selectedIndex < 0 && !saves.isEmpty()) {
                selectedIndex = 0;
            }
            int maxPage = Math.max(0, (saves.size() - 1) / visibleRows);
            page = Math.max(0, Math.min(page, maxPage));
            rebuildIfCurrent();
        }));
    }

    /**
     * 发起拉取；options 为 null 时等价默认（ASK）。
     *
     * @param options 同步选项；null=默认
     */
    private void beginPull(SyncOptions options) {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        ScannedSave save = selected();
        if (runtime == null || save == null) {
            return;
        }
        if (!guardAction(runtime, save)) {
            return;
        }
        SyncOptions effective = options == null ? SyncOptions.defaults() : options;
        pendingConfirm = null;
        pendingConfirmPath = null;
        statusText = "正在拉取 [" + save.name() + "]…（后台执行，不会阻塞界面）";
        rebuildIfCurrent();
        Minecraft mc = Minecraft.getInstance();
        runtime.submit("手动拉取", save.path(), () -> {
            SyncResult r = null;
            String err = null;
            try {
                r = runtime.pullBlocking(save, effective);
            } catch (Throwable t) {
                err = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            final SyncResult fr = r;
            final String fe = err;
            mc.execute(() -> {
                handlePullFinished(save, fr, fe);
            });
        });
    }

    /**
     * 处理拉取完成结果（主线程）：NEEDS_CONFIRM 进入确认行；其余显示结果文本。
     *
     * @param save 存档
     * @param r    core 结果（可能 null）
     * @param err  异常文本（可能 null）
     */
    private void handlePullFinished(ScannedSave save, SyncResult r, String err) {
        if (err != null || r == null) {
            statusText = "[" + save.name() + "] 拉取异常：" + (err == null ? "未知错误" : err) + "\n未确认成功；请查看日志与 /savesync status。";
            pendingConfirm = null;
            pendingConfirmPath = null;
            rebuildIfCurrent();
            return;
        }
        if (r.outcome == SyncOutcome.NEEDS_CONFIRM) {
            pendingConfirm = r;
            pendingConfirmPath = save.path();
            statusText = "[" + save.name() + "] 检测到本地未提交改动/本地落后；请选择下方处理方式（不会静默覆盖）。";
            rebuildIfCurrent();
            return;
        }
        pendingConfirm = null;
        pendingConfirmPath = null;
        statusText = String.join("\n", SyncMessages.syncResult(save, r));
        rebuildIfCurrent();
    }

    /**
     * 用户确认脏策略后的动作。
     *
     * @param decision core 脏策略
     */
    private void chooseDirty(DirtyDecision decision) {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        ScannedSave save = selected();
        if (runtime == null || save == null || pendingConfirm == null) {
            return;
        }
        if (decision == DirtyDecision.OVERWRITE_LOCAL) {
            Minecraft mc = Minecraft.getInstance();
            mc.setScreen(new ConfirmScreen(confirmed -> {
                mc.setScreen(this);
                if (confirmed) {
                    beginPull(SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL));
                }
            },
                    Component.literal("确认覆盖本地未提交改动？"),
                    Component.literal("存档 [" + save.name() + "] 中尚未提交的本地修改（包括新建筑与进度）将被永久丢弃，"
                            + "并用远端版本替换。\n此操作不可撤销。仅在确认本地改动不再需要时继续。\n\n"
                            + "若只是暂时不拉取，请返回并选择「保留本地」。"),
                    Component.literal("确认覆盖（丢弃本地改动）"),
                    CommonComponents.GUI_CANCEL));
            return;
        }
        beginPull(SyncOptions.of(decision));
    }

    /**
     * 发起手动推送（autoPush）。
     */
    private void beginPush() {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        ScannedSave save = selected();
        if (runtime == null || save == null || !guardAction(runtime, save)) {
            return;
        }
        pendingConfirm = null;
        pendingConfirmPath = null;
        statusText = "正在提交并推送 [" + save.name() + "]…";
        rebuildIfCurrent();
        Minecraft mc = Minecraft.getInstance();
        runtime.submit("手动推送", save.path(), () -> {
            PushResult r = null;
            String err = null;
            try {
                r = runtime.pushBlocking(save);
            } catch (Throwable t) {
                err = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            final PushResult fr = r;
            final String fe = err;
            mc.execute(() -> {
                if (fe != null || fr == null) {
                    statusText = "[" + save.name() + "] 推送异常：" + (fe == null ? "未知错误" : fe)
                            + "\n本地提交不会丢失；请查看日志后重试。";
                } else {
                    statusText = String.join("\n", SyncMessages.pushResult(save, fr));
                }
                rebuildIfCurrent();
            });
        });
    }

    /**
     * 发起重试补推（pushPending）。
     */
    private void beginRetry() {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        ScannedSave save = selected();
        if (runtime == null || save == null || !guardAction(runtime, save)) {
            return;
        }
        pendingConfirm = null;
        pendingConfirmPath = null;
        statusText = "正在补推 [" + save.name() + "] 的遗留本地提交…";
        rebuildIfCurrent();
        Minecraft mc = Minecraft.getInstance();
        runtime.submit("重试补推", save.path(), () -> {
            String text;
            try {
                int n = runtime.pushPendingBlocking(save);
                if (n > 0) {
                    text = "[" + save.name() + "] 补推成功：已推送 " + n + " 个遗留本地提交。";
                } else {
                    text = "[" + save.name() + "] 没有遗留未推提交；若本地有未提交改动，请用「推送所选」。";
                }
            } catch (SyncException e) {
                text = "[" + save.name() + "] 补推失败（" + e.code + "）：" + e.getMessage()
                        + "\n本地提交仍保留。请检查网络/认证后重试；如尚未初始化，请先尝试「初始化所选」。";
            } catch (Throwable t) {
                text = "[" + save.name() + "] 补推异常：" + t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            final String ft = text;
            mc.execute(() -> {
                statusText = ft;
                rebuildIfCurrent();
            });
        });
    }

    /**
     * 发起显式初始化（initManagedSave）。
     */
    private void beginInit() {
        SaveSyncRuntime runtime = SaveSyncRuntime.get();
        ScannedSave save = selected();
        if (runtime == null || save == null || !guardAction(runtime, save)) {
            return;
        }
        pendingConfirm = null;
        pendingConfirmPath = null;
        statusText = "正在初始化/清理 [" + save.name() + "] 的受管排除规则…";
        rebuildIfCurrent();
        Minecraft mc = Minecraft.getInstance();
        runtime.submit("初始化受管存档", save.path(), () -> {
            InitResult r = null;
            String err = null;
            try {
                r = runtime.initBlocking(save);
            } catch (Throwable t) {
                err = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            final InitResult fr = r;
            final String fe = err;
            mc.execute(() -> {
                if (fe != null || fr == null) {
                    statusText = "[" + save.name() + "] 初始化异常：" + (fe == null ? "未知错误" : fe);
                } else {
                    statusText = String.join("\n", SyncMessages.initResult(save, fr));
                }
                rebuildIfCurrent();
            });
        });
    }

    /**
     * 操作前守卫：非受管 / 忙碌 / 当前打开世界存档 → 显示提示并拒绝。
     *
     * @param runtime 运行时
     * @param save    选中的存档
     * @return 允许继续返回 true
     */
    private boolean guardAction(SaveSyncRuntime runtime, ScannedSave save) {
        if (!save.managed()) {
            statusText = "存档 [" + save.name() + "] 不是受管存档（" + save.kind().label() + "），仅展示，不能同步。\n原因："
                    + save.entry().reason;
            rebuildIfCurrent();
            return false;
        }
        if (runtime.isBusy(save.path())) {
            statusText = "存档 [" + save.name() + "] 有操作正在进行：" + runtime.busyLabel(save.path()) + "；请稍候。";
            rebuildIfCurrent();
            return false;
        }
        if (runtime.isActiveWorldSave(save.path())) {
            statusText = "存档 [" + save.name() + "] 当前正在世界中打开；为保护存档，禁止拉取/推送/初始化。请先退出世界。";
            rebuildIfCurrent();
            return false;
        }
        if (runtime.archiveActive(save)) {
            ArchiveOp aop = runtime.archiveOp(save);
            statusText = "存档 [" + save.name() + "] 正在归档重开（" + ArchiveGatePolicy.modeLabel(aop == null ? null : aop.mode())
                    + "，阶段：" + ArchiveGatePolicy.phaseLabel(aop == null ? null : aop.phase())
                    + "）；归档/覆盖期间不可进入、不可打断，暂不能手动拉取/推送/重试/初始化。\n请等待其完成（COMPLETED）或失败（FAILED）后再试。";
            rebuildIfCurrent();
            return false;
        }
        if (runtime.blockingHelperState(save) != null) {
            statusText = "存档 [" + save.name() + "] 有后台 helper 正在提交/推送（"
                    + runtime.helperActivityLabel(save.path()) + "）；为避免跨进程读写冲突，暂不能手动拉取/推送/重试/初始化。\n请稍候；进入该存档时门禁会提示“等待/取消后台推送”。";
            rebuildIfCurrent();
            return false;
        }
        String journalLabel = runtime.pushJournalLabel(save.path());
        if (journalLabel != null) {
            statusText = "存档 [" + save.name() + "] 有未完成的分片推送记录：" + journalLabel
                    + "；为避免冲突，暂不能手动拉取/推送/重试/初始化。\n请进入该存档时在提示界面选择“继续推送并返回” / “取消推送” / “继续取消并返回”。";
            rebuildIfCurrent();
            return false;
        }
        return true;
    }

    /**
     * 渲染界面。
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
        guiGraphics.drawCenteredString(this.font, "SaveSync 存档同步", cx, 10, 0xFFFFFFFF);
        String summary = snapshot == null ? "正在扫描存档…" : snapshot.summary();
        guiGraphics.drawCenteredString(this.font,
                this.font.plainSubstrByWidth(summary, Math.max(120, this.width - 32)), cx, 23, 0xFFB8D8FF);

        List<ScannedSave> saves = snapshot == null ? List.of() : snapshot.saves();
        if (snapshot != null && saves.isEmpty()) {
            guiGraphics.drawCenteredString(this.font,
                    "未发现存档。默认只扫描当前实例 saves 与 extraSaveRoots（PCL 其他版本需开启 scan.includePclVersionSaves）；",
                    cx, 64, 0xFFFFD866);
            guiGraphics.drawCenteredString(this.font,
                    "请把世界放入当前实例的 saves 目录，或把额外 saves 目录加入扫描范围 / 显式开启 PCL 扫描后点击「重新扫描」。",
                    cx, 78, 0xFFBFBFBF);
        }
        ScannedSave selected = selected();
        int detailTop = 48 + visibleRows * ROW_H + 6;
        int buttonTop = this.height - 56;
        int y = detailTop;
        if (selected != null) {
            y = drawWrapped(guiGraphics, "路径：" + selected.path(), cx, y, Math.max(120, this.width - 32),
                    0xFFBFBFBF, buttonTop, 2);
            String origin = selected.entry().originUrl == null ? "（无）" : selected.entry().originUrl;
            y = drawWrapped(guiGraphics, "origin：" + origin, cx, y, Math.max(120, this.width - 32),
                    0xFFBFBFBF, buttonTop, 1);
            y = drawWrapped(guiGraphics, "判定：" + selected.entry().reason, cx, y, Math.max(120, this.width - 32),
                    0xFFE0E0E0, buttonTop, 2);
        }
        // 操作结果/状态文本：尽量完整显示，剩余空间不足时截断并提示看日志。
        if (statusText != null && !statusText.isBlank()) {
            int maxWidth = Math.max(160, this.width - 32);
            int avail = Math.max(0, buttonTop - (y + 4));
            int lineH = 10;
            int maxLines = Math.max(0, Math.min(6, avail / lineH));
            if (maxLines > 0) {
                List<FormattedCharSequence> lines = this.font.split(Component.literal(statusText), maxWidth);
                int drawn = 0;
                int sy = y + 4;
                for (FormattedCharSequence line : lines) {
                    if (drawn >= maxLines) {
                        break;
                    }
                    guiGraphics.drawCenteredString(this.font, line, cx, sy, 0xFFE8E8B0);
                    sy += lineH;
                    drawn++;
                }
                if (lines.size() > drawn) {
                    guiGraphics.drawCenteredString(this.font,
                            this.font.plainSubstrByWidth("…（内容较长，完整信息见 logs/savesync.log 或聊天栏）", maxWidth),
                            cx, sy, 0xFF9A9A9A);
                }
            }
        } else if (selected != null) {
            String hint;
            if (!selected.managed()) {
                hint = "此存档不是受管存档：仅展示，没有可用同步操作。";
            } else if (SaveSyncRuntime.get() != null && SaveSyncRuntime.get().isActiveWorldSave(selected.path())) {
                hint = "此存档当前正在世界中打开：禁止拉取/推送/初始化；请退出世界后再操作。";
    } else if (SaveSyncRuntime.get() != null && SaveSyncRuntime.get().isBusy(selected.path())) {
        hint = "此存档有操作正在进行：" + SaveSyncRuntime.get().busyLabel(selected.path());
    } else if (SaveSyncRuntime.get() != null && SaveSyncRuntime.get().archiveActivityLabel(selected.path()) != null) {
        hint = "此存档" + SaveSyncRuntime.get().archiveActivityLabel(selected.path())
                + "：不可进入、不可打断；请等待归档/覆盖完成（或失败）后再点击该存档。";
    } else if (SaveSyncRuntime.get() != null && SaveSyncRuntime.get().helperActivityLabel(selected.path()) != null) {
                hint = "此存档有后台 helper 正在运行：" + SaveSyncRuntime.get().helperActivityLabel(selected.path())
                        + "；进入前会先检查冲突，可能需要等待或取消后台推送。";
            } else if (SaveSyncRuntime.get() != null && SaveSyncRuntime.get().pushJournalLabel(selected.path()) != null) {
                hint = "此存档有分片推送记录：" + SaveSyncRuntime.get().pushJournalLabel(selected.path())
                        + "；进入前会提示“继续推送并返回/取消推送”（或“继续取消并返回”），不会直接打开世界。";
            } else {
                hint = "受管存档：可拉取/推送/重试/初始化；遇到本地脏改动会先要求确认，不会静默覆盖。";
            }
            drawWrapped(guiGraphics, hint, cx, y + 2, Math.max(120, this.width - 32), 0xFF9FD89F, buttonTop, 2);
        }
    }

    /**
     * 居中绘制一段可自动换行的文本，最多 maxLines 行，不超过 limitY。
     *
     * @param g        绘制上下文
     * @param text     文本
     * @param cx       中心 x
     * @param y        起始 y
     * @param maxWidth 最大宽度
     * @param color    颜色
     * @param limitY   不得超出的 y
     * @param maxLines 最大行数
     * @return 下一个可用 y
     */
    private int drawWrapped(GuiGraphics g, String text, int cx, int y, int maxWidth, int color, int limitY, int maxLines) {
        if (text == null || text.isBlank()) {
            return y;
        }
        List<FormattedCharSequence> lines = this.font.split(Component.literal(text), maxWidth);
        int drawn = 0;
        for (FormattedCharSequence line : lines) {
            if (drawn >= maxLines || y + 9 > limitY) {
                break;
            }
            g.drawCenteredString(this.font, line, cx, y, color);
            y += 10;
            drawn++;
        }
        return y;
    }

    /**
     * 关闭并返回父界面。
     */
    @Override
    public void onClose() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.setScreen(parent);
        }
    }
}
