package dev.savesync.mod;

import dev.savesync.core.InitResult;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncState;
import dev.savesync.core.SyncStatus;
import java.util.List;

/**
 * 中文反馈格式化工具（纯逻辑，无 Minecraft 依赖）：把 core 的 DTO 转成聊天栏/日志/界面可读的行。
 * 所有输入都来自 core 已脱敏的 message/warnings；本类不接触 token。
 */
public final class SyncMessages {
    /** 工具类，禁止实例化。 */
    private SyncMessages() {
    }

    /**
     * 把同步结果格式化为多行中文反馈。
     *
     * @param save 对应存档（可为 null）
     * @param r    core 结果
     * @return 行列表（非空）
     */
    public static List<String> syncResult(ScannedSave save, SyncResult r) {
        String prefix = save == null ? "" : "[" + save.name() + "] ";
        StringBuilder sb = new StringBuilder(prefix);
        sb.append("拉取结果：").append(outcomeLabel(r.outcome));
        sb.append("（判定 ").append(r.state == null ? "?" : r.state.label()).append("；耗时 ").append(r.elapsedMs).append(" ms）");
        if (r.message != null && !r.message.isBlank()) {
            sb.append("\n  ").append(r.message);
        }
        if (r.pendingCommits > 0) {
            sb.append("\n  仍有 ").append(r.pendingCommits).append(" 个本地提交未推送（可稍后 /savesync retry）");
        }
        if (r.errorCode != null && r.errorCode != SyncErrorCode.NONE) {
            sb.append("\n  错误码：").append(r.errorCode);
        }
        if (r.warnings != null) {
            for (String w : r.warnings) {
                if (w != null && !w.isBlank()) {
                    sb.append("\n  ⚠ ").append(w);
                }
            }
        }
        if (r.outcome == SyncOutcome.NEEDS_CONFIRM && save != null) {
            sb.append("\n  请确认后重试：/savesync pull ").append(save.name()).append(" --merge（强制合并，保留本地改动）")
                    .append(" 或 --overwrite（丢弃本地未提交改动）或 --keep-local（保留本地并进入）；也可在 GUI 中选择。");
        }
        return List.of(sb.toString().split("\\R"));
    }

    /**
     * 格式化推送结果。
     *
     * @param save 对应存档
     * @param r    core 结果
     * @return 行列表
     */
    public static List<String> pushResult(ScannedSave save, PushResult r) {
        String prefix = save == null ? "" : "[" + save.name() + "] ";
        StringBuilder sb = new StringBuilder(prefix);
        if (r.success) {
            if (r.noChanges) {
                sb.append("推送：本地无新变化，无需提交/推送（耗时 ").append(r.elapsedMs).append(" ms）");
            } else {
                sb.append("推送：成功（新提交 ").append(r.commitsCreated).append(" 个，推送批次 ")
                        .append(r.batchesPushed).append('/').append(r.batchesPlanned)
                        .append("，补推遗留 ").append(r.pendingPushed).append(" 个；耗时 ").append(r.elapsedMs).append(" ms）");
            }
        } else {
            sb.append("推送：失败（").append(r.errorCode).append("；已创建本地提交 ").append(r.commitsCreated)
                    .append(" 个，成功批次 ").append(r.batchesPushed).append('/').append(r.batchesPlanned)
                    .append("，未推剩余 ").append(r.pendingRemaining).append(" 个；耗时 ").append(r.elapsedMs).append(" ms）");
        }
        if (r.message != null && !r.message.isBlank()) {
            sb.append("\n  ").append(r.message);
        }
        if (!r.success) {
            sb.append("\n  本地提交已保留；同步失败不会丢弃你的存档。请检查网络/认证后执行 /savesync retry 重试。");
        }
        if (r.localHead != null && !r.localHead.isBlank()) {
            sb.append("\n  本地 HEAD ").append(shortSha(r.localHead));
        }
        if (r.remoteHead != null && !r.remoteHead.isBlank()) {
            sb.append("；远端 origin 分支 ").append(shortSha(r.remoteHead));
        }
        if (r.warnings != null) {
            for (String w : r.warnings) {
                if (w != null && !w.isBlank()) {
                    sb.append("\n  ⚠ ").append(w);
                }
            }
        }
        return List.of(sb.toString().split("\\R"));
    }

    /**
     * 格式化初始化结果。
     *
     * @param save 对应存档
     * @param r    core 结果
     * @return 行列表
     */
    public static List<String> initResult(ScannedSave save, InitResult r) {
        String prefix = save == null ? "" : "[" + save.name() + "] ";
        StringBuilder sb = new StringBuilder(prefix).append("初始化/排除清理：");
        if (r.success) {
            sb.append(r.alreadyInitialized ? "已完成排除与清理（已有提交未自动改动）" : "成功");
            sb.append("（新提交 ").append(r.commitsCreated).append(" 个，已推送 ").append(r.commitsPushed)
                    .append(" 个，未推剩余 ").append(r.pendingRemaining).append(" 个；耗时 ")
                    .append(r.elapsedMs).append(" ms）");
        } else {
            sb.append("失败（").append(r.errorCode).append("；耗时 ").append(r.elapsedMs).append(" ms）");
        }
        if (r.message != null && !r.message.isBlank()) {
            sb.append("\n  ").append(r.message);
        }
        if (!r.success) {
            sb.append("\n  未改动或已保留本地数据；请按提示处理。");
        }
        if (r.warnings != null) {
            for (String w : r.warnings) {
                if (w != null && !w.isBlank()) {
                    sb.append("\n  ⚠ ").append(w);
                }
            }
        }
        return List.of(sb.toString().split("\\R"));
    }

    /**
     * 格式化本地只读状态。
     *
     * @param save  对应存档
     * @param state 状态
     * @return 中文状态行
     */
    public static String statusLine(ScannedSave save, SyncStatus state) {
        String prefix = save == null ? "" : "[" + save.name() + "] ";
        StringBuilder sb = new StringBuilder(prefix);
        if (state == null) {
            sb.append("（无状态）");
            return sb.toString();
        }
        sb.append(state.state == null ? "未知" : state.state.label());
        sb.append("（").append(state.errorCode).append("）");
        if (state.message != null && !state.message.isBlank()) {
            sb.append("：").append(state.message);
        }
        if (state.localHead != null) {
            sb.append("；HEAD ").append(shortSha(state.localHead));
        }
        if (state.remoteHead != null) {
            sb.append("；远端 ").append(shortSha(state.remoteHead));
        }
        if (state.dirty) {
            sb.append("；工作区有未提交改动");
        }
        if (state.worldActive) {
            sb.append("；世界打开中");
        }
        return sb.toString();
    }

    /**
     * 把 outcome 映射为中文短语。
     *
     * @param outcome core outcome
     * @return 中文短语
     */
    public static String outcomeLabel(SyncOutcome outcome) {
        if (outcome == null) {
            return "无结果";
        }
        return switch (outcome) {
            case NO_OP -> "无需操作，已是最新且干净";
            case FAST_FORWARDED -> "已安全快进到远端最新";
            case FORCE_MERGED -> "已强制合并（stash → reset → stash pop）";
            case OVERWRITTEN_LOCAL -> "已按明确选择覆盖本地未提交改动";
            case KEPT_LOCAL -> "已保留本地改动（未拉取远端版本）";
            case NEEDS_CONFIRM -> "需要确认（未改动任何文件）";
            case AHEAD_PUSHED -> "本地领先，已补推遗留提交";
            case AHEAD_PENDING -> "本地领先，但遗留提交补推未完成";
            case DIVERGED_REFUSED -> "本地与远端已分叉，已拒绝自动处理";
            case REFUSED_NOT_MANAGED -> "不是受管仓库，已拒绝";
            case REFUSED_PUSH_BLOCKED -> "公开/禁写仓库，已拒绝写入";
            case BLOCKED_WORLD_OPEN -> "世界打开中或 session.lock 被占用，已拒绝";
            case BUSY -> "同一存档已有同步操作在进行";
            case CANCELLED -> "操作已取消";
            case ERROR -> "失败/错误";
        };
    }

    /**
     * 状态枚举中文短语。
     *
     * @param state core 状态
     * @return 中文短语；null 返回空串
     */
    public static String stateLabel(SyncState state) {
        return state == null ? "" : state.label();
    }

    /**
     * 截短 SHA（8 位）。
     *
     * @param sha 完整/短 SHA
     * @return 截短结果
     */
    public static String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }
}
