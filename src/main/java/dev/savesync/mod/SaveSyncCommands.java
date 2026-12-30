package dev.savesync.mod;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.savesync.core.InitResult;
import dev.savesync.core.PushResult;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SyncException;
import dev.savesync.core.SyncOptions;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncStatus;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * {@code /savesync} 命令树（Brigadier；客户端/集成服务器可用）。
 *
 * <p>子命令：{@code status [save]}、{@code scan}、{@code list}、{@code pull <save> [--merge|--overwrite|--keep-local|--force]}、
 * {@code push <save>}、{@code retry [save]}、{@code init <save>}、{@code config}。
 *
 * <p>所有会读写存档的操作都在 {@link SaveSyncRuntime} 的 worker 线程执行；命令只做解析与提交，
 * 结果回到服务器线程后再发送聊天反馈，因此不会卡主线程。{@code status}/{@code scan}/{@code list} 只读，世界内可执行；
 * 对当前打开世界的受管存档执行 pull/push/retry/init 会被拒绝（core 也有 worldActive + session.lock 双保险）。
 */
public final class SaveSyncCommands {
    /** 运行时。 */
    private final SaveSyncRuntime runtime;

    /**
     * 构造命令处理器。
     *
     * @param runtime 运行时
     */
    public SaveSyncCommands(SaveSyncRuntime runtime) {
        this.runtime = runtime;
    }

    /**
     * 注册 {@code /savesync} 命令树。
     *
     * @param dispatcher Brigadier 调度器
     */
    public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("savesync")
                .executes(ctx -> help(ctx))
                .then(Commands.literal("help").executes(this::help))
                .then(Commands.literal("status")
                        .executes(ctx -> status(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> status(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("scan").executes(this::scan))
                .then(Commands.literal("list").executes(this::list))
                .then(Commands.literal("pull")
                        .executes(ctx -> pull(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> pull(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("push")
                        .executes(ctx -> push(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> push(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("retry")
                        .executes(ctx -> retry(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> retry(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("init")
                        .executes(ctx -> init(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> init(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("archive")
                        .executes(ctx -> archive(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> archive(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("archive-reopen")
                        .executes(ctx -> archive(ctx, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> archive(ctx, StringArgumentType.getString(ctx, "args")))))
                .then(Commands.literal("config").executes(this::config)));
    }

    // ------------------------------------------------------------------
    // 子命令
    // ------------------------------------------------------------------

    /**
     * 显示帮助。
     *
     * @param ctx 命令上下文
     * @return 1
     */
    private int help(CommandContext<CommandSourceStack> ctx) {
        reply(ctx.getSource(), "SaveSync 命令帮助：\n"
                + "  /savesync status [存档]   查看配置摘要、当前世界与受管存档本地状态（只读，世界内可用）\n"
                + "  /savesync scan            重新扫描所有存档（只读）\n"
                + "  /savesync list            重新扫描并列出存档分类（受管/未受管/公开禁写/无 .git/探测失败）\n"
                + "  /savesync pull [存档] [--merge|--overwrite|--keep-local|--force]   安全拉取（仅受管；默认遇脏工作区需确认）\n"
                + "  /savesync push [存档]     提交并推送本地改动（仅受管；世界打开时禁止）\n"
                + "  /savesync retry [存档]    补推上次失败遗留的本地提交；无遗留时请用 push\n"
                + "  /savesync init <存档>     显式初始化：仅受管仓库的排除清理/首次基线；不自动 git init\n"
                + "  /savesync archive <存档>  归档重开：先上传分片并发布 GitHub Release，成功后才强推单提交覆盖历史（仅世界内、目标≠当前世界；确认窗「继续」5 秒后可点；确认后不可取消）\n"
                + "  /savesync archive-reopen <存档>  同上（别名）\n"
                + "  /savesync config          查看当前配置、token 来源（不显示 token）与日志路径\n"
                + "说明：存档参数可写存档名、1 起始序号或完整路径；省略时使用当前打开世界的受管存档（若在标题/无世界则必须指定）。\n"
                + "安全：只有 origin（fetch 与 push URL）命中 managedRemotes 且非禁写的存档才可操作；known-public（模组源码仓 save-sync-mod）默认禁写。");
        return 1;
    }

    /**
     * {@code /savesync status [save]}：只读本地状态（不联网）。
     *
     * @param ctx  命令上下文
     * @param args 参数（可选存档选择器）
     * @return 1
     */
    private int status(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        String selector = args == null ? "" : args.trim();
        runtime.submit("查询状态", null, () -> {
            SyncSettings s = runtime.settings();
            ScanSnapshot snapshot = runtime.scanNow(s);
            StringBuilder out = new StringBuilder();
            out.append("SaveSync 状态摘要\n");
            out.append("  开关：enabled=").append(s.enabled()).append("，autoPull=").append(s.autoPull())
                    .append("，autoPush=").append(s.autoPush()).append("，branch=").append(s.branch())
                    .append("，allowPublicRemoteSync=").append(s.allowPublicRemoteSync()).append('\n');
            out.append("  策略：sameCommit=").append(s.sameCommitPolicy()).append("，behind=").append(s.behindPolicy()).append('\n');
            Path active = runtime.activeSave();
            out.append("  当前世界：").append(active == null ? "未打开受管世界"
                    : active + (runtime.offlineSession() ? "（离线跳过会话：退出后不自动 push）" : "")).append('\n');
            out.append("  最近操作：").append(runtime.lastOperationSummary()).append('\n');
            out.append("  扫描：").append(snapshot.summary()).append('\n');
            if (selector.isEmpty()) {
                List<ScannedSave> managed = snapshot.managedSaves();
                if (managed.isEmpty()) {
                    out.append("  （没有受管存档：请检查 remotes.managedRemotes 与存档 origin）");
                } else {
                    for (ScannedSave save : managed) {
                        SyncStatus st;
                        try {
                            st = runtime.statusBlocking(save);
                            out.append("  ").append(SyncMessages.statusLine(save, st)).append('\n');
                        } catch (RuntimeException e) {
                            out.append("  [").append(save.name()).append("] 状态查询失败：").append(safe(e.getMessage())).append('\n');
                        }
                        String busy = runtime.busyLabel(save.path());
                        if (busy != null) {
                            out.append("    进行中：").append(busy).append('\n');
                        }
                    }
                }
            } else {
                SaveSelector.Result sel = SaveSelector.select(snapshot, selector, runtime.gameDir());
                if (!sel.ok()) {
                    later(src, false, sel.error());
                    return;
                }
                ScannedSave save = sel.save();
                out.append("  选中：").append(save.summary()).append('\n');
                if (!save.managed()) {
                    out.append("  该存档未受管，仅展示，不会做任何 Git 操作：").append(save.entry().reason).append('\n');
                } else {
                    SyncStatus st = runtime.statusBlocking(save);
                    out.append("  ").append(SyncMessages.statusLine(save, st));
                    String busy = runtime.busyLabel(save.path());
                    if (busy != null) {
                        out.append("\n  进行中：").append(busy);
                    }
                }
            }
            later(src, true, out.toString());
        });
        return 1;
    }

    /**
     * {@code /savesync scan}：只读重新扫描并报告统计/告警。
     *
     * @param ctx 命令上下文
     * @return 1
     */
    private int scan(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        runtime.submit("重新扫描", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            StringBuilder out = new StringBuilder("扫描完成：").append(snapshot.summary());
            for (ScanRoots.ScanRoot root : snapshot.roots()) {
                out.append("\n  根目录：").append(root.label()).append(" → ").append(root.path());
            }
            for (String w : snapshot.warnings()) {
                out.append("\n  ⚠ ").append(w);
            }
            out.append("\n  提示：使用 /savesync list 查看每个存档的详细分类。");
            later(src, true, out.toString());
        });
        return 1;
    }

    /**
     * {@code /savesync list}：只读重新扫描并逐条列出。
     *
     * @param ctx 命令上下文
     * @return 1
     */
    private int list(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        runtime.submit("列出存档", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            StringBuilder out = new StringBuilder("存档列表（").append(snapshot.summary()).append("）");
            List<ScannedSave> saves = snapshot.saves();
            if (saves.isEmpty()) {
                out.append("\n  未发现存档。扫描根：");
                for (ScanRoots.ScanRoot root : snapshot.roots()) {
                    out.append("\n    ").append(root.label()).append(" → ").append(root.path());
                }
            }
            for (int i = 0; i < saves.size(); i++) {
                ScannedSave s = saves.get(i);
                out.append("\n  [").append(i + 1).append("] ").append(s.name()).append(" — ").append(s.kind().label())
                        .append(" · ").append(s.rootLabel()).append('\n')
                        .append("      路径：").append(s.path()).append('\n');
                if (s.entry().originUrl != null) {
                    out.append("      origin：").append(s.entry().originUrl).append('\n');
                }
                if (s.entry().reason != null && !s.entry().reason.isBlank()) {
                    out.append("      说明：").append(s.entry().reason);
                }
            }
            for (String w : snapshot.warnings()) {
                out.append("\n  ⚠ ").append(w);
            }
            later(src, true, out.toString());
        });
        return 1;
    }

    /**
     * {@code /savesync pull [save] [flags]}。
     *
     * @param ctx  命令上下文
     * @param args 参数
     * @return 1
     */
    private int pull(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        ParsedArgs parsed = ParsedArgs.parse(args, true);
        if (parsed.error != null) {
            reply(src, parsed.error);
            return 1;
        }
        if (parsed.saveSelector.isEmpty()) {
            Path active = runtime.activeSave();
            if (active == null) {
                later(src, false, "请指定要拉取的存档：/savesync pull <存档名|序号|路径> [--merge|--overwrite|--keep-local]");
                return 1;
            }
            parsed = new ParsedArgs(active.toString(), parsed.merge, parsed.overwrite, parsed.keepLocal, parsed.force, null, true);
        }
        final ParsedArgs opts = parsed;
        runtime.submit("拉取存档", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            ScannedSave save = resolveSelectable(src, snapshot, opts.saveSelector, opts.selectorIsPath);
            if (save == null) {
                return;
            }
            if (!save.managed()) {
                later(src, false, "存档「" + save.name() + "」不是受管存档，仅展示，已拒绝拉取。\n  分类："
                        + save.kind().label() + "\n  原因：" + save.entry().reason);
                return;
            }
            if (runtime.isActiveWorldSave(save.path())) {
                later(src, false, "存档「" + save.name() + "」当前正在世界中打开；禁止拉取/覆盖/重置。请先退出世界，再执行 /savesync pull。");
                return;
            }
            if (rejectIfBackgroundHelperBusy(src, save, "pull")) {
                return;
            }
            SyncOptions options;
            if (opts.merge) {
                options = SyncOptions.of(dev.savesync.core.DirtyDecision.FORCE_MERGE);
            } else if (opts.overwrite) {
                options = SyncOptions.of(dev.savesync.core.DirtyDecision.OVERWRITE_LOCAL);
            } else if (opts.keepLocal) {
                options = SyncOptions.of(dev.savesync.core.DirtyDecision.KEEP_LOCAL);
            } else if (opts.force) {
                options = SyncOptions.force();
            } else {
                options = SyncOptions.defaults();
            }
            SyncResult r;
            try {
                r = runtime.pullBlocking(save, options);
            } catch (RuntimeException e) {
                later(src, false, "拉取异常：" + safe(e.getMessage()) + "\n  未确认成功；请检查 /savesync status 与日志。");
                return;
            }
            String joined = String.join("\n", SyncMessages.syncResult(save, r));
            runtime.noteOperation("[" + save.name() + "] 手动拉取：" + SyncMessages.outcomeLabel(r.outcome));
            boolean good = r.ok() || r.outcome == SyncOutcome.NEEDS_CONFIRM || r.outcome == SyncOutcome.KEPT_LOCAL
                    || r.outcome == SyncOutcome.AHEAD_PENDING;
            later(src, good, joined);
        });
        return 1;
    }

    /**
     * {@code /savesync push [save]}：提交并推送（autoPush）。
     *
     * @param ctx  命令上下文
     * @param args 参数
     * @return 1
     */
    private int push(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        ParsedArgs parsed = ParsedArgs.parse(args, false);
        if (parsed.error != null) {
            reply(src, parsed.error);
            return 1;
        }
        if (parsed.saveSelector.isEmpty()) {
            Path active = runtime.activeSave();
            if (active == null) {
                later(src, false, "请指定要推送的存档：/savesync push <存档名|序号|路径>（当前没有打开中的受管世界）");
                return 1;
            }
            parsed = new ParsedArgs(active.toString(), false, false, false, false, null, true);
        }
        final ParsedArgs opts = parsed;
        runtime.submit("推送存档", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            ScannedSave save = resolveSelectable(src, snapshot, opts.saveSelector, opts.selectorIsPath);
            if (save == null) {
                return;
            }
            if (!save.managed()) {
                later(src, false, "存档「" + save.name() + "」不是受管存档，已拒绝推送。分类：" + save.kind().label()
                        + "\n  原因：" + save.entry().reason);
                return;
            }
            if (runtime.isActiveWorldSave(save.path())) {
                later(src, false, "存档「" + save.name() + "」当前正在世界中打开；禁止提交/推送。请先退出世界，等待自动推送或稍后手动 push。");
                return;
            }
            if (rejectIfBackgroundHelperBusy(src, save, "push")) {
                return;
            }
            PushResult r;
            try {
                r = runtime.pushBlocking(save);
            } catch (RuntimeException e) {
                later(src, false, "推送异常：" + safe(e.getMessage()) + "\n  本地提交不会丢失，请检查 /savesync status 与日志后 retry。");
                return;
            }
            runtime.noteOperation("[" + save.name() + "] 手动推送：" + (r.success ? (r.noChanges ? "无变化" : "成功") : "失败 " + r.errorCode));
            later(src, r.success, String.join("\n", SyncMessages.pushResult(save, r)));
        });
        return 1;
    }

    /**
     * {@code /savesync retry [save]}：补推遗留提交。
     *
     * @param ctx  命令上下文
     * @param args 参数
     * @return 1
     */
    private int retry(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        ParsedArgs parsed = ParsedArgs.parse(args, false);
        if (parsed.error != null) {
            reply(src, parsed.error);
            return 1;
        }
        if (parsed.saveSelector.isEmpty()) {
            Path active = runtime.activeSave();
            if (active != null) {
                parsed = new ParsedArgs(active.toString(), false, false, false, false, null, true);
            } else {
                // 未指定且当前无打开世界：对所有受管存档尝试补推。
                retryAll(ctx);
                return 1;
            }
        }
        final ParsedArgs opts = parsed;
        runtime.submit("补推遗留提交", null, () -> retryOne(src, opts.saveSelector, opts.selectorIsPath));
        return 1;
    }

    /**
     * 对所有受管存档尝试补推。
     *
     * @param ctx 命令上下文
     */
    private void retryAll(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        runtime.submit("补推全部受管存档", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            List<ScannedSave> managed = snapshot.managedSaves();
            if (managed.isEmpty()) {
                later(src, false, "没有受管存档可重试（请先 /savesync list 检查白名单与 origin）。");
                return;
            }
            StringBuilder out = new StringBuilder("重试补推（共 " + managed.size() + " 个受管存档）：");
            boolean anyFailed = false;
            for (ScannedSave save : managed) {
                if (runtime.isActiveWorldSave(save.path())) {
                    out.append("\n  [").append(save.name()).append("] 跳过：世界打开中");
                    continue;
                }
                if (runtime.blockingHelperState(save) != null) {
                    out.append("\n  [").append(save.name()).append("] 跳过：后台 helper 正在处理该存档（请稍候或先取消后台推送）");
                    continue;
                }
                out.append('\n').append(retryOneText(save));
                anyFailed |= runtime.lastOperationSummary().contains("失败");
            }
            runtime.noteOperation("手动 retry 全部受管存档");
            later(src, !anyFailed, out.toString());
        });
    }

    /**
     * 对单个存档补推并反馈。
     *
     * @param src        命令源
     * @param selector   选择器
     * @param pathMode   选择器是否为路径
     */
    private void retryOne(CommandSourceStack src, String selector, boolean pathMode) {
        ScanSnapshot snapshot = runtime.scanNow();
        ScannedSave save = resolveSelectable(src, snapshot, selector, pathMode);
        if (save == null) {
            return;
        }
        if (!save.managed()) {
            later(src, false, "存档「" + save.name() + "」不是受管存档，已拒绝重试。分类：" + save.kind().label()
                    + "\n  原因：" + save.entry().reason);
            return;
        }
        if (runtime.isActiveWorldSave(save.path())) {
            later(src, false, "存档「" + save.name() + "」当前正在世界中打开；禁止补推。请先退出世界。");
            return;
        }
        if (rejectIfBackgroundHelperBusy(src, save, "retry")) {
            return;
        }
        String text = retryOneText(save);
        boolean ok = !text.startsWith("[" + save.name() + "] 补推失败") && !text.contains("异常");
        later(src, ok, text);
    }

    /**
     * 对单个受管存档执行 pushPending 并返回中文结果（同时更新 operation 摘要）。
     *
     * @param save 受管存档
     * @return 中文结果文本
     */
    private String retryOneText(ScannedSave save) {
        try {
            int n = runtime.pushPendingBlocking(save);
            if (n > 0) {
                runtime.noteOperation("[" + save.name() + "] retry 补推成功：" + n + " 个提交");
                return "[" + save.name() + "] 补推成功：已推送 " + n + " 个遗留本地提交。";
            }
            runtime.noteOperation("[" + save.name() + "] retry：无遗留提交");
            return "[" + save.name() + "] 没有遗留未推提交；若本地有未提交改动，请用 /savesync push " + save.name();
        } catch (SyncException e) {
            runtime.noteOperation("[" + save.name() + "] retry 失败：" + e.code);
            return "[" + save.name() + "] 补推失败（" + e.code + "）：" + safe(e.getMessage())
                    + "\n  本地提交仍保留。可检查网络/认证后重试；如尚未初始化请先 /savesync init " + save.name();
        } catch (RuntimeException e) {
            runtime.noteOperation("[" + save.name() + "] retry 异常");
            return "[" + save.name() + "] 补推异常：" + safe(e.getMessage());
        }
    }

    /**
     * {@code /savesync init <save>}：显式初始化/排除清理（仅受管仓库）。
     *
     * @param ctx  命令上下文
     * @param args 参数
     * @return 1
     */
    private int init(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        ParsedArgs parsed = ParsedArgs.parse(args, false);
        if (parsed.error != null) {
            reply(src, parsed.error);
            return 1;
        }
        if (parsed.saveSelector.isEmpty()) {
            Path active = runtime.activeSave();
            if (active == null) {
                later(src, false, "请指定要初始化的存档：/savesync init <存档名|序号|路径>（仅受管仓库；不会自动 git init 无 .git 的存档）");
                return 1;
            }
            parsed = new ParsedArgs(active.toString(), false, false, false, false, null, true);
        }
        final ParsedArgs opts = parsed;
        runtime.submit("初始化存档", null, () -> {
            ScanSnapshot snapshot = runtime.scanNow();
            ScannedSave save = resolveSelectable(src, snapshot, opts.saveSelector, opts.selectorIsPath);
            if (save == null) {
                return;
            }
            if (!save.managed()) {
                later(src, false, "存档「" + save.name() + "」不是受管存档，已拒绝 init（不会自动 git init 或修改 remote）。\n  分类："
                        + save.kind().label() + "\n  原因：" + save.entry().reason
                        + "\n  需要先手动 git init/clone 并配置受管 origin；known-public 仓库与未受管远程永远拒绝。");
                return;
            }
            if (runtime.isActiveWorldSave(save.path())) {
                later(src, false, "存档「" + save.name() + "」当前正在世界中打开；禁止初始化/排除清理。请先退出世界。");
                return;
            }
            if (rejectIfBackgroundHelperBusy(src, save, "init")) {
                return;
            }
            InitResult r;
            try {
                r = runtime.initBlocking(save);
            } catch (RuntimeException e) {
                later(src, false, "初始化异常：" + safe(e.getMessage()));
                return;
            }
            runtime.noteOperation("[" + save.name() + "] init：" + (r.success ? "成功" : "失败 " + r.errorCode));
            later(src, r.success, String.join("\n", SyncMessages.initResult(save, r)));
        });
        return 1;
    }

    /**
     * {@code /savesync config}：打印配置摘要、token 来源（不含 token）与路径。
     *
     * @param ctx 命令上下文
     * @return 1
     */
    /**
     * T16 {@code /savesync archive <存档名>}（别名 {@code archive-reopen}）：归档重开入口。
     *
     * <p>只在打开某个存档世界后可用，且目标不能是当前世界。校验顺序（{@link ArchiveCommandPolicy}）：
     * {@code [archive].enabled=false} → 非世界内 → 未给目标 → 目标不存在 → 未受管 → 目标是当前世界 → 已有活跃归档 op
     * （已在归档）→ 活跃 helper → 未完成 journal。任一失败在聊天栏红字报错、不开窗、不做任何修改。
     * 全部通过后仅在客户端主线程打开 {@link dev.savesync.client.ArchiveConfirmScreen}（此时**不入队、不启动 worker、不写文件**；
     * 用户在确认窗阅读 5 秒后点「继续」才真正入队/启动）。</p>
     *
     * @param ctx  命令上下文
     * @param args 目标存档选择器（存档名/序号/路径；必填）
     * @return 1
     */
    private int archive(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack src = ctx.getSource();
        String selector = args == null ? "" : args.trim();
        runtime.submit("归档目标校验", null, () -> {
            SyncSettings s = runtime.settings();
            Path active = runtime.activeSave();
            boolean inWorld = active != null && runtime.worldSessionOpen();
            String currentWorld = active == null ? null : active.getFileName().toString();
            ArchiveCommandPolicy.Error pre = ArchiveCommandPolicy.check(s.archiveEnabled(), inWorld, !selector.isEmpty(),
                    true, true, false, false, false, false);
            if (pre != null) {
                later(src, false, ArchiveCommandPolicy.message(pre, selector, currentWorld));
                runtime.logInfo("命令 /savesync archive 拒绝（" + pre + "）：目标参数=" + selector + "，当前世界=" + currentWorld
                        + "，inWorld=" + inWorld + "，archive.enabled=" + s.archiveEnabled());
                return;
            }
            ScanSnapshot snapshot = runtime.scanNow(s);
            SaveSelector.Result sel = SaveSelector.select(snapshot, selector, runtime.gameDir());
            if (!sel.ok()) {
                later(src, false, ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.TARGET_NOT_FOUND, selector, currentWorld)
                        + "\n（" + sel.error() + "）");
                runtime.logInfo("命令 /savesync archive 拒绝（TARGET_NOT_FOUND）：目标参数=" + selector);
                return;
            }
            ScannedSave target = sel.save();
            boolean targetIsCurrent = active != null && target.path().toAbsolutePath().normalize()
                    .equals(active.toAbsolutePath().normalize());
            boolean activeOp = runtime.archiveActive(target);
            boolean activeHelper = false;
            try {
                activeHelper = runtime.blockingHelperState(target) != null;
            } catch (RuntimeException e) {
                activeHelper = false;
            }
            boolean unfinishedJournal = false;
            try {
                PushJournal.Plan jp = runtime.readPushJournal(target);
                unfinishedJournal = jp != null && jp.isUnfinished();
            } catch (RuntimeException e) {
                unfinishedJournal = false;
            }
            ArchiveCommandPolicy.Error err = ArchiveCommandPolicy.check(true, true, true, true, target.managed(),
                    targetIsCurrent, activeOp, activeHelper, unfinishedJournal);
            if (err != null) {
                later(src, false, ArchiveCommandPolicy.message(err, target.name(), currentWorld));
                runtime.logInfo("命令 /savesync archive 拒绝（" + err + "）：目标=[" + target.name() + "]，当前世界=[" + currentWorld
                        + "]，managed=" + target.managed() + "，targetIsCurrent=" + targetIsCurrent + "，activeArchiveOp=" + activeOp
                        + "，activeHelper=" + activeHelper + "，unfinishedJournal=" + unfinishedJournal);
                return;
            }
            runtime.logInfo("命令 /savesync archive：目标校验通过（受管、非当前世界、无活跃 archive op/helper/未完成 journal）→ 打开确认窗"
                    + "（未修改任何文件、未入队、未启动 worker）：[" + target.name() + "] 当前世界=[" + currentWorld + "] 本地 seq="
                    + runtime.archiveLocalSeq(target) + " 预览 seq=" + runtime.archiveNextSeq(target) + " tag 预览="
                    + runtime.archiveTagPreview(target));
            if (!openArchiveConfirmOnClient(target)) {
                later(src, false, "无法打开归档重开确认窗：当前环境不是客户端（专用服务器/无客户端界面）；未做任何修改。");
            }
        });
        return 1;
    }

    /**
     * 通过反射调用客户端桥打开归档确认窗（避免专用服务器加载客户端屏幕类）。
     *
     * @param target 已通过校验的目标受管存档
     * @return 成功调度打开返回 true
     */
    private static boolean openArchiveConfirmOnClient(ScannedSave target) {
        try {
            Class<?> bridge = Class.forName("dev.savesync.client.ArchiveClientBridge");
            java.lang.reflect.Method m = bridge.getMethod("openConfirm", ScannedSave.class);
            m.invoke(null, target);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private int config(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        runtime.submit("查看配置", null, () -> {
            SyncSettings s = runtime.settings();
            RemotePolicy policy = new RemotePolicy(s.managedRemotes(), s.pushBlockedRemotes(), s.allowPublicRemoteSync());
            StringBuilder out = new StringBuilder("SaveSync 配置（TOML 位于 ")
                    .append(runtime.gameDir().resolve("config").resolve(SaveSyncConfig.FILE_NAME)).append("）\n");
            out.append("  enabled=").append(s.enabled()).append("，autoPull=").append(s.autoPull())
                    .append("，autoPush=").append(s.autoPush()).append("，notifyInChat=").append(s.notifyInChat()).append('\n');
            out.append("  branch=").append(s.branch()).append('\n');
            out.append("  managedRemotes（归一化）：").append(policy.allowedRemotes()).append('\n');
            out.append("  pushBlockedRemotes（归一化）：").append(policy.pushBlockedRemotes()).append('\n');
            out.append("  allowPublicRemoteSync=").append(s.allowPublicRemoteSync())
                    .append("（默认 false：known-public 模组源码仓禁写；allowlist 中的公开存档仓仍受管）\n");
            out.append("  scan：includeGameSaves=").append(s.includeGameSaves()).append("，includePclVersionSaves=")
                    .append(s.includePclVersionSaves()).append("，extraSaveRoots=").append(s.extraSaveRoots()).append('\n');
            out.append("  dirty：sameCommit=").append(s.sameCommitPolicy()).append("，behind=").append(s.behindPolicy());
            if (s.hasDestructiveAutoPolicy()) {
                out.append("  ⚠ 检测到会覆盖/合并本地改动的危险自动策略（显式配置）");
            }
            out.append('\n');
            out.append("  storage：largeFileThresholdMiB=").append(s.largeFileThresholdMiB()).append("，chunkSizeMiB=")
                    .append(s.chunkSizeMiB()).append("，pushBatchMiB=").append(s.pushBatchMiB())
                    .append("，pushBatchMaxFiles=").append(s.pushBatchMaxFiles()).append('\n');
        out.append("  exclude.extraPatterns=").append(s.extraPatterns()).append('\n');
        out.append("  archive：enabled=").append(s.archiveEnabled()).append("，chunkTimeoutSeconds=")
                .append(s.archiveChunkTimeoutSeconds()).append("（命令 /savesync archive <存档名>：仅世界内且目标≠当前世界；确认后不可取消）\n");
        out.append("  token 文件：").append(s.tokenFile()).append("（相对游戏目录；必须位于存档目录之外）\n");
            try {
                out.append("  token 状态：").append(runtime.tokenProvider(s).describeSource()).append('\n');
            } catch (RuntimeException e) {
                out.append("  token 状态：无法检查（").append(safe(e.getMessage())).append("）\n");
            }
            out.append("  日志文件：").append(runtime.logFile()).append('\n');
            out.append("  配置文件：").append(runtime.gameDir().resolve("config").resolve(SaveSyncConfig.FILE_NAME))
                    .append("（也可在 Mods 菜单 → SaveSync → Config 中修改）");
            later(src, true, out.toString());
        });
        return 1;
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * task-13：若该存档存在“外部旧游戏遗留的活跃 helper”（helperPid 存活、非终态、非本进程），拒绝手动改档操作，
     * 避免新游戏进程与后台 helper 同时对该仓库提交/推送造成读写冲突。本进程自己的 helper 不算（不会与本局并发写）。
     *
     * @param src 命令源
     * @param save 受管存档
     * @param op 操作名（pull/push/retry/init）
     * @return 已拒绝并回复 true；可继续 false
     */
private boolean rejectIfBackgroundHelperBusy(CommandSourceStack src, ScannedSave save, String op) {
    try {
        // T16：归档/覆盖（ARCHIVE/ADOPT）进行中的存档不可进入、不可打断；手动改档操作同样拒绝。
        ArchiveOp aop = runtime.archiveOp(save);
        if (ArchiveGatePolicy.isActiveOp(aop)) {
            later(src, false, "存档「" + save.name() + "」正在归档重开（" + ArchiveGatePolicy.modeLabel(aop.mode()) + "，阶段："
                    + ArchiveGatePolicy.phaseLabel(aop.phase()) + "）；归档/覆盖期间不可进入、不可打断，暂不能执行 " + op
                    + "。请等待其完成（COMPLETED）或失败（FAILED）后再试。");
            return true;
        }
        HelperIpc.State bg = runtime.blockingHelperState(save);
            if (bg != null) {
                later(src, false, "存档「" + save.name() + "」有后台 helper 正在处理（"
                        + HelperConflict.phaseLabel(bg.phase()) + "，helperPid=" + bg.helperPid()
                        + "）；为避免读写冲突，暂不能执行 " + op
                        + "。请稍候；或在存档列表进入该存档时选择“等待/取消后台推送”。");
                return true;
            }
            // T14：分片推送未完成 / 取消待确认（journal）时同样拒绝手动改档操作，交由进入该存档时的提示界面处理。
            String journalLabel = runtime.pushJournalLabel(save.path());
            if (journalLabel != null) {
                later(src, false, "存档「" + save.name() + "」有未完成的分片推送记录（" + journalLabel
                        + "）；为避免读写冲突，暂不能执行 " + op
                        + "。请在存档列表进入该存档时选择“继续推送并返回/取消推送/继续取消并返回”。");
                return true;
            }
        } catch (RuntimeException ignored) {
            // 检查失败不额外拦截（无 state / 旧版 helper 时本就无冲突）。
        }
        return false;
    }

    /**
     * 从刚扫描的列表解析选择器；失败时直接回复错误并返回 null。
     *
     * @param src      命令源
     * @param snapshot 扫描快照
     * @param selector 选择器
     * @param pathMode 选择器是否已是运行时路径（省略参数时的活动存档路径）
     * @return 存档或 null
     */
    private ScannedSave resolveSelectable(CommandSourceStack src, ScanSnapshot snapshot, String selector, boolean pathMode) {
        SaveSelector.Result sel = SaveSelector.select(snapshot, selector, runtime.gameDir());
        if (!sel.ok()) {
            later(src, false, sel.error());
            return null;
        }
        return sel.save();
    }

    /**
     * 立即成功回复（已在服务器线程）。
     *
     * @param src  命令源
     * @param text 文本
     */
    private static void reply(CommandSourceStack src, String text) {
        try {
            src.sendSuccess(() -> Component.literal("[SaveSync] " + text), false);
        } catch (RuntimeException e) {
            try {
                src.sendFailure(Component.literal("[SaveSync] " + text));
            } catch (RuntimeException ignored) {
                // 命令源已失效。
            }
        }
    }

    /**
     * 从任意线程异步回复（切回服务器线程）。
     *
     * @param src  命令源
     * @param ok   成功/失败样式
     * @param text 文本（可多行）
     */
    private static void later(CommandSourceStack src, boolean ok, String text) {
        String safeText = safe(text);
        Runnable task = () -> {
            Component component = Component.literal("[SaveSync] " + safeText);
            try {
                if (ok) {
                    src.sendSuccess(() -> component, false);
                } else {
                    src.sendFailure(component);
                }
            } catch (RuntimeException ignored) {
                // 玩家/服务器可能已退出。
            }
        };
        try {
            src.getServer().execute(task);
        } catch (RuntimeException e) {
            task.run();
        }
    }

    /**
     * 脱敏文本（防御性；core 消息已脱敏）。
     *
     * @param text 原文本
     * @return 脱敏文本
     */
    private static String safe(String text) {
        if (text == null) {
            return "";
        }
        try {
            return dev.savesync.core.Log.sanitize(text);
        } catch (RuntimeException e) {
            return text;
        }
    }

    /**
     * 解析 pull/retry/push/init 的空白分隔参数：可选存档名 + 标记；存档名可含空格（非标记 token 合并）。
     */
    private static final class ParsedArgs {
        /** 存档选择器（可能为空）。 */
        final String saveSelector;
        /** --merge。 */
        final boolean merge;
        /** --overwrite。 */
        final boolean overwrite;
        /** --keep-local。 */
        final boolean keepLocal;
        /** --force。 */
        final boolean force;
        /** 解析错误。 */
        final String error;
        /** 选择器是否已是完整路径。 */
        final boolean selectorIsPath;

        /**
         * 构造。
         *
         * @param saveSelector   存档选择器
         * @param merge          --merge
         * @param overwrite      --overwrite
         * @param keepLocal      --keep-local
         * @param force          --force
         * @param error          错误
         * @param selectorIsPath 是否路径模式
         */
        ParsedArgs(String saveSelector, boolean merge, boolean overwrite, boolean keepLocal, boolean force,
                   String error, boolean selectorIsPath) {
            this.saveSelector = saveSelector == null ? "" : saveSelector;
            this.merge = merge;
            this.overwrite = overwrite;
            this.keepLocal = keepLocal;
            this.force = force;
            this.error = error;
            this.selectorIsPath = selectorIsPath;
        }

        /**
         * 解析参数文本。
         *
         * @param raw          原始参数（可为空串）
         * @param allowFlags   是否允许 --merge/--overwrite/--keep-local/--force
         * @return 解析结果
         */
        static ParsedArgs parse(String raw, boolean allowFlags) {
            if (raw == null || raw.isBlank()) {
                return new ParsedArgs("", false, false, false, false, null, false);
            }
            boolean merge = false;
            boolean overwrite = false;
            boolean keepLocal = false;
            boolean force = false;
            List<String> nameParts = new ArrayList<>();
            for (String token : raw.trim().split("\\s+")) {
                String lower = token.toLowerCase(java.util.Locale.ROOT);
                switch (lower) {
                    case "--merge" -> {
                        if (!allowFlags) {
                            return new ParsedArgs("", false, false, false, false, "该子命令不支持 --merge 参数", false);
                        }
                        merge = true;
                    }
                    case "--overwrite" -> {
                        if (!allowFlags) {
                            return new ParsedArgs("", false, false, false, false, "该子命令不支持 --overwrite 参数", false);
                        }
                        overwrite = true;
                    }
                    case "--keep-local" -> {
                        if (!allowFlags) {
                            return new ParsedArgs("", false, false, false, false, "该子命令不支持 --keep-local 参数", false);
                        }
                        keepLocal = true;
                    }
                    case "--force" -> {
                        if (!allowFlags) {
                            return new ParsedArgs("", false, false, false, false, "该子命令不支持 --force 参数", false);
                        }
                        force = true;
                    }
                    default -> {
                        if (token.startsWith("--")) {
                            return new ParsedArgs("", false, false, false, false, "未知参数：" + token
                                    + "（可用：--merge --overwrite --keep-local --force）", false);
                        }
                        nameParts.add(token);
                    }
                }
            }
            int flags = (merge ? 1 : 0) + (overwrite ? 1 : 0) + (keepLocal ? 1 : 0) + (force ? 1 : 0);
            if (flags > 1) {
                return new ParsedArgs("", false, false, false, false,
                        "参数冲突：--merge / --overwrite / --keep-local / --force 只能选一个", false);
            }
            return new ParsedArgs(String.join(" ", nameParts), merge, overwrite, keepLocal, force, null, false);
        }
    }
}
