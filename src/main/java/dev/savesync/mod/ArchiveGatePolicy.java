package dev.savesync.mod;

import dev.savesync.archive.ArchiveOp;

/**
 * T16 归档重开门禁的纯逻辑（无 Minecraft/IO 依赖，可单测）。
 *
 * <p>门禁顺序（{@code OpenGateCoordinator.tryIntercept}）：
 * <ol>
 *   <li><b>活跃 archive op（任何非终态 phase：QUEUED/PREPARING/UPLOADING_CHUNKS/DISPATCHED/WAITING_RELEASE/
 *       RELEASE_READY/FORCE_PUSHING/FINALIZING）</b> → {@code ArchiveBlockScreen}（最高优先级；**即使
 *       {@code archive.enabled=false}、{@code autoPull=false}、{@code enabled=false} 也挡**——归档/覆盖进行中不可进入）；</li>
 *   <li>CANCEL_PENDING journal → 上次取消尚未完成；</li>
 *   <li>活跃写者 helper → 冲突界面；</li>
 *   <li>未完成 journal → 分片推送未完成；</li>
 *   <li>若 {@code [archive].enabled=true} 且原门禁会运行（autoPull 开启）：后台只读预检
 *       {@code ArchiveRemote.read(repo, branch, tokenFile)} + {@code ArchiveRemote.readLocalSeq(repo)}：
 *       <ul>
 *         <li>{@code remoteSeq > localSeq} → {@code ArchiveMismatchScreen}（取消 / 强行覆盖本地并继续→ADOPT）；</li>
 *         <li>相等/均 0/缺失 seq → legacy/正常门禁；</li>
 *         <li>读取失败（异常/网络）→ 交回原门禁（其 20s 更新检查会显示连接错误/超时），不误开；</li>
 *       </ul>
 *   </li>
 *   <li>否则原同步门禁。</li>
 * </ol>
 *
 * <p>{@code archive.enabled=false}：命令禁用；**门禁仍识别活跃 archive op 并挡（Block）**；但不再发起远端 seq 预检/不提示
 * ADOPT（已有活跃 ADOPT/ARCHIVE op 仍 Block 直至终态）。</p>
 */
public final class ArchiveGatePolicy {
    /** 归档预检结果（远端 seq 与本地 seq 比较）。 */
    public enum PrecheckOutcome {
        /** 功能禁用：不预检、不提示覆盖；仅保留活跃 op Block。 */
        DISABLED,
        /** 相等 / 均 0 / legacy（无 seq）：走原同步门禁。 */
        LEGACY_OR_EQUAL,
        /** 远端归档序号更大：显示 ArchiveMismatchScreen（取消或强行覆盖本地）。 */
        MISMATCH
    }

    /** 工具类，禁止实例化。 */
    private ArchiveGatePolicy() {
    }

    /**
     * phase 是否非终态（活跃归档操作）。
     *
     * @param phase phase（可 null/未知）
     * @return 非终态返回 true
     */
    public static boolean isActivePhase(String phase) {
        if (phase == null || phase.isBlank()) {
            return false;
        }
        return switch (phase) {
            case ArchiveOp.PHASE_QUEUED, ArchiveOp.PHASE_PREPARING, ArchiveOp.PHASE_UPLOADING_CHUNKS,
                    ArchiveOp.PHASE_DISPATCHED, ArchiveOp.PHASE_WAITING_RELEASE, ArchiveOp.PHASE_RELEASE_READY,
                    ArchiveOp.PHASE_FORCE_PUSHING, ArchiveOp.PHASE_FINALIZING -> true;
            default -> false;
        };
    }

    /**
     * 归档 op 是否活跃（非终态）。null / 终态（COMPLETED/FAILED/CANCELLED）→ false（不挡）。
     *
     * <p>双重判定：优先 {@link ArchiveOp#active()}（core 权威：phase 不在终态列表）；同时对 phase 字符串兜底，
     * 防止损坏/未知 phase 被误当活跃（未知 phase 视为非活跃→不挡，避免永久卡死）。
     *
     * @param op archive op（可 null）
     * @return 活跃返回 true
     */
    public static boolean isActiveOp(ArchiveOp op) {
        if (op == null) {
            return false;
        }
        if (op.active()) {
            return true;
        }
        return isActivePhase(op.phase());
    }

    /**
     * 是否必须 Block（活跃 op）。与 {@code archive.enabled} 无关：任何模式/任何开关下都挡。
     *
     * @param op archive op
     * @return 挡入口返回 true
     */
    public static boolean shouldBlock(ArchiveOp op) {
        return isActiveOp(op);
    }

    /**
     * 是否应发起归档序号远端预检（仅在归档启用且原门禁会运行即 autoPull 开启时）。
     *
     * @param archiveEnabled  {@code [archive].enabled}
     * @param autoPullEnabled 原门禁是否启用（{@code enabled && autoPull}）
     * @return 需要预检返回 true
     */
    public static boolean shouldPrecheck(boolean archiveEnabled, boolean autoPullEnabled) {
        return archiveEnabled && autoPullEnabled;
    }

    /**
     * 纯 seq 比较：是否远端更高（需要提示覆盖本地）。
     *
     * @param remoteSeq 远端 seq（缺失按 0）
     * @param localSeq  本地 seq（缺失按 0）
     * @return remoteSeq &gt; localSeq 返回 true
     */
    public static boolean isMismatch(int remoteSeq, int localSeq) {
        return remoteSeq > localSeq;
    }

    /**
     * 是否 legacy（远端与本地均无有效 seq：均 0/缺失）→ 走原门禁。
     *
     * @param remoteSeq    远端 seq
     * @param localSeq     本地 seq
     * @param remoteSeqPresent 远端是否实际存在 seq 文件/字段
     * @return 均 0/缺失返回 true
     */
    public static boolean isLegacy(int remoteSeq, int localSeq, boolean remoteSeqPresent) {
        return remoteSeq <= 0 && localSeq <= 0;
    }

    /**
     * 由远端/本地 seq 与开关计算预检结果。
     *
     * @param archiveEnabled    {@code [archive].enabled}
     * @param remoteSeq         远端 seq（缺失按 0）
     * @param localSeq          本地 seq（缺失按 0）
     * @param remoteSeqPresent  远端是否实际存在 seq
     * @return 预检结果（DISABLED / LEGACY_OR_EQUAL / MISMATCH）
     */
    public static PrecheckOutcome precheck(boolean archiveEnabled, int remoteSeq, int localSeq, boolean remoteSeqPresent) {
        if (!archiveEnabled) {
            return PrecheckOutcome.DISABLED;
        }
        if (isMismatch(remoteSeq, localSeq)) {
            return PrecheckOutcome.MISMATCH;
        }
        return PrecheckOutcome.LEGACY_OR_EQUAL;
    }

    /**
     * phase 的中文标签（BlockScreen/日志用）。
     *
     * @param phase phase（可 null/未知）
     * @return 中文标签
     */
    public static String phaseLabel(String phase) {
        if (phase == null || phase.isBlank()) {
            return "未知阶段";
        }
        return switch (phase) {
            case ArchiveOp.PHASE_QUEUED -> "排队等待（QUEUED）";
            case ArchiveOp.PHASE_PREPARING -> "准备归档快照（PREPARING）";
            case ArchiveOp.PHASE_UPLOADING_CHUNKS -> "上传归档分片（UPLOADING_CHUNKS）";
            case ArchiveOp.PHASE_DISPATCHED -> "已触发 Release 工作流（DISPATCHED）";
            case ArchiveOp.PHASE_WAITING_RELEASE -> "等待 Release 产出（WAITING_RELEASE）";
            case ArchiveOp.PHASE_RELEASE_READY -> "Release 已就绪（RELEASE_READY）";
            case ArchiveOp.PHASE_FORCE_PUSHING -> "强制推送单提交（FORCE_PUSHING）";
            case ArchiveOp.PHASE_FINALIZING -> "完成收尾（FINALIZING）";
            case ArchiveOp.PHASE_COMPLETED -> "已完成（COMPLETED）";
            case ArchiveOp.PHASE_FAILED -> "失败（FAILED）";
            case ArchiveOp.PHASE_CANCELLED -> "已取消（CANCELLED）";
            default -> phase;
        };
    }

    /**
     * 模式中文标签。
     *
     * @param mode {@code ARCHIVE}/{@code ADOPT}（可 null）
     * @return 中文标签
     */
    public static String modeLabel(String mode) {
        if (ArchiveOp.MODE_ADOPT.equals(mode)) {
            return "覆盖本地（ADOPT）";
        }
        if (ArchiveOp.MODE_ARCHIVE.equals(mode)) {
            return "归档重开（ARCHIVE）";
        }
        return "归档重开";
    }

    /**
     * 确认窗 tag 预览说明（纯文本；实际预览串由 {@code ArchiveStore.peekTagTemplate} 提供）。
     *
     * @param nextSeq 本次分配的归档序号（旧序号）
     * @param templateXml 形如 {@code 0-<C_sha>-SaveSync-2026-12-30-21.30} 的预览
     * @return 预览文本
     */
    public static String tagPreviewText(int nextSeq, String templateXml) {
        String tpl = templateXml == null || templateXml.isBlank()
                ? nextSeq + "-<C_sha>-<git user.name>-<yyyy-MM-dd-HH.mm>" : templateXml.trim();
        return "预计 tag：" + tpl + "\n（其中 <C_sha> 由 worker 构造单提交 C 后确定；时间为发起时本机本地时间；实际 tag 以 worker 为准）";
    }
}
