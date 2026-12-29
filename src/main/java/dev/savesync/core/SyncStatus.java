package dev.savesync.core;

import java.util.List;

/**
 * 只读本地状态快照（CONTRACT §3.3）。由 {@link SyncService#status()} 返回，不可变。
 *
 * <p>所有可空字符串字段用 {@code null} 表示未知/不适用；{@link #largeDirty} 永不为 null 且不可变。
 * {@code message} 已脱敏，可安全展示到 UI/聊天栏。</p>
 */
public final class SyncStatus {
    /** 判定状态；ERROR 时 errorCode 非 NONE。 */
    public final SyncState state;
    /** 错误码；正常为 NONE。 */
    public final SyncErrorCode errorCode;
    /** 中文可读摘要（已脱敏）。 */
    public final String message;
    /** 实际 origin 是否受管（命中 allowlist 且未被禁写且符合 config.remote）。 */
    public final boolean managed;
    /** 实际 origin 是否被禁写（known-public 硬闸 / pushBlocked）。 */
    public final boolean pushBlocked;
    /** 工作区是否脏（tree 不同或 largeDirty 非空）。 */
    public final boolean dirty;
    /** 本地存在但与 manifest 不一致的大文件相对路径列表（不可变，非 null）。 */
    public final List<String> largeDirty;
    /** 本地 HEAD（可 null）。 */
    public final String localHead;
    /** 本地缓存的 origin/branch（不联网；可 null）。 */
    public final String remoteHead;
    /** HEAD^{tree}（可 null）。 */
    public final String headTree;
    /** 工作区 tree（临时 index 计算；可 null）。 */
    public final String worktreeTree;
    /** 本地是否落后远端。 */
    public final boolean behind;
    /** 本地是否领先远端。 */
    public final boolean ahead;
    /** 工作区是否恰好等于本地历史中某个提交的树（且 largeDirty 为空）。 */
    public final boolean matchesHistory;
    /** 读取时该 service 的 worldActive。 */
    public final boolean worldActive;
    /** 只读探测的 session.lock 是否被占用（保守：未探测/异常=false）。 */
    public final boolean sessionLocked;

    /**
     * 构造状态快照（包内使用；模组只读字段）。
     *
     * @param state          状态
     * @param errorCode      错误码
     * @param message        中文摘要
     * @param managed        是否受管
     * @param pushBlocked    是否禁写
     * @param dirty          是否脏
     * @param largeDirty     脏大文件
     * @param localHead      本地 HEAD
     * @param remoteHead     远端 HEAD
     * @param headTree       HEAD 树
     * @param worktreeTree   工作区树
     * @param behind         是否落后
     * @param ahead          是否领先
     * @param matchesHistory 是否等于历史树
     * @param worldActive    世界是否打开
     * @param sessionLocked  session.lock 是否被占用
     */
    SyncStatus(SyncState state, SyncErrorCode errorCode, String message, boolean managed, boolean pushBlocked,
               boolean dirty, List<String> largeDirty, String localHead, String remoteHead, String headTree,
               String worktreeTree, boolean behind, boolean ahead, boolean matchesHistory,
               boolean worldActive, boolean sessionLocked) {
        this.state = state == null ? SyncState.ERROR : state;
        this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
        this.message = message == null ? "" : message;
        this.managed = managed;
        this.pushBlocked = pushBlocked;
        this.dirty = dirty;
        this.largeDirty = largeDirty == null ? List.of() : List.copyOf(largeDirty);
        this.localHead = localHead;
        this.remoteHead = remoteHead;
        this.headTree = headTree;
        this.worktreeTree = worktreeTree;
        this.behind = behind;
        this.ahead = ahead;
        this.matchesHistory = matchesHistory;
        this.worldActive = worldActive;
        this.sessionLocked = sessionLocked;
    }

    /**
     * 是否需要用户确认（脏状态；与 CONTRACT §3.3 一致）。
     *
     * @return 状态为 UP_TO_DATE_DIRTY 或 BEHIND_DIRTY 时返回 true
     */
    public boolean needsConfirmation() {
        return state == SyncState.UP_TO_DATE_DIRTY || state == SyncState.BEHIND_DIRTY;
    }

    /**
     * 是否未处于错误状态（便捷判断）。
     *
     * @return state != ERROR 时返回 true
     */
    public boolean ok() {
        return state != SyncState.ERROR;
    }
}
