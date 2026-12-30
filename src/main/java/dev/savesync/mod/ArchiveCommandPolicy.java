package dev.savesync.mod;

/**
 * T16 {@code /savesync archive <存档名>}（别名 {@code archive-reopen}）目标校验的纯逻辑（无 Minecraft/IO 依赖，可单测）。
 *
 * <p>顺序：功能开关 → 必须在世界内 → 必须指定目标 → 目标存在 → 受管 → 目标不是当前打开的世界 → 无活跃归档 op →
 * 无活跃 helper → 无未完成 journal。全部通过返回 null（可打开确认窗；**不立即动任何文件**）。
 */
public final class ArchiveCommandPolicy {
    /** 校验失败原因。 */
    public enum Error {
        /** {@code [archive].enabled=false}。 */
        DISABLED,
        /** 不在打开的世界内（标题/无世界）。 */
        NOT_IN_WORLD,
        /** 未提供目标存档名。 */
        NO_TARGET,
        /** 找不到该存档（名称/序号/路径无效）。 */
        TARGET_NOT_FOUND,
        /** 目标未受管（origin 不匹配/禁写/无 .git）。 */
        TARGET_NOT_MANAGED,
        /** 目标正是当前打开的世界（不能在目标存档内归档它）。 */
        TARGET_IS_CURRENT_WORLD,
        /** 目标已有非终态 archive op（ARCHIVE/ADOPT 进行中）。 */
        ALREADY_ARCHIVING,
        /** 目标有活跃 helper（后台推送中）。 */
        ACTIVE_HELPER,
        /** 目标有未完成的分片推送 journal（含 CANCEL_PENDING）。 */
        UNFINISHED_JOURNAL
    }

    /** 工具类，禁止实例化。 */
    private ArchiveCommandPolicy() {
    }

    /**
     * 校验归档目标。
     *
     * @param archiveEnabled        {@code [archive].enabled}
     * @param inWorld               当前是否在打开的世界内
     * @param targetSpecified       是否提供了非空目标参数
     * @param targetFound           是否在扫描快照中找到目标（名称/序号/路径）
     * @param targetManaged         目标是否受管（MANAGED）
     * @param targetIsCurrentWorld  目标是否为当前打开的世界
     * @param activeArchiveOp       目标是否有活跃 archive op
     * @param activeHelper          目标是否有活跃写者 helper
     * @param unfinishedJournal     目标是否有未完成 push journal
     * @return 错误原因；全部通过返回 null
     */
    public static Error check(boolean archiveEnabled, boolean inWorld, boolean targetSpecified, boolean targetFound,
                              boolean targetManaged, boolean targetIsCurrentWorld, boolean activeArchiveOp,
                              boolean activeHelper, boolean unfinishedJournal) {
        if (!archiveEnabled) {
            return Error.DISABLED;
        }
        if (!inWorld) {
            return Error.NOT_IN_WORLD;
        }
        if (!targetSpecified) {
            return Error.NO_TARGET;
        }
        if (!targetFound) {
            return Error.TARGET_NOT_FOUND;
        }
        if (!targetManaged) {
            return Error.TARGET_NOT_MANAGED;
        }
        if (targetIsCurrentWorld) {
            return Error.TARGET_IS_CURRENT_WORLD;
        }
        if (activeArchiveOp) {
            return Error.ALREADY_ARCHIVING;
        }
        if (activeHelper) {
            return Error.ACTIVE_HELPER;
        }
        if (unfinishedJournal) {
            return Error.UNFINISHED_JOURNAL;
        }
        return null;
    }

    /**
     * 生成红字错误消息（中文；不含敏感信息）。
     *
     * @param error        错误原因（不可为 null）
     * @param target       目标参数原文（可 null/空）
     * @param currentWorld 当前世界目录名/存档名（可 null）
     * @return 中文消息
     */
    public static String message(Error error, String target, String currentWorld) {
        String t = target == null || target.isBlank() ? "（未指定）" : target.trim();
        String cw = currentWorld == null || currentWorld.isBlank() ? "当前世界" : currentWorld;
        return switch (error) {
            case DISABLED -> "归档重开已在配置中禁用（[archive].enabled=false）；如需使用请先在配置中开启。";
            case NOT_IN_WORLD -> "归档重开只能在打开某个存档的世界内执行：请先进入一个【不是归档目标】的存档世界，再输入 /savesync archive <存档名>。";
            case NO_TARGET -> "缺少目标存档名。用法：/savesync archive <存档名>（别名 /savesync archive-reopen <存档名>）；"
                    + "只能在【非目标存档】的世界内执行，例如先进入另一个世界，再执行 /savesync archive 目标存档名。";
            case TARGET_NOT_FOUND -> "找不到存档「" + t + "」：请检查存档名（或先用 /savesync list 查看受管存档）；"
                    + "也支持 1 起始序号或完整路径。";
            case TARGET_NOT_MANAGED -> "存档「" + t + "」未受管（origin 不在 managedRemotes、或被 pushBlockedRemotes 禁写、或无 .git），不能归档重开。";
            case TARGET_IS_CURRENT_WORLD -> "不能在要归档重开的存档内执行：目标「" + t + "」正是当前打开的世界（" + cw
                    + "）。请先退出该存档，进入另一个存档的世界后再执行 /savesync archive " + t + "。";
            case ALREADY_ARCHIVING -> "存档「" + t + "」已在归档重开中（存在未结束的归档/覆盖操作）；请等待其完成（或失败/取消终态）后再试。";
            case ACTIVE_HELPER -> "存档「" + t + "」有后台同步 helper 正在处理；为避免读写冲突，请等待其结束或先在存档列表取消后台推送，再归档重开。";
            case UNFINISHED_JOURNAL -> "存档「" + t + "」有未完成的分片推送记录；请先进入该存档处理“继续推送/取消推送”，再归档重开。";
        };
    }

    /**
     * @return 用法行（帮助/参数错误用）
     */
    public static String usage() {
        return "用法：/savesync archive <存档名>（别名 /savesync archive-reopen <存档名>）——仅世界内、目标不能是当前世界";
    }
}
