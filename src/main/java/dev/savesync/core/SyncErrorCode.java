package dev.savesync.core;

/**
 * 同步错误码（CONTRACT §3.2）。{@link #NONE} 表示无错误；其余用于 {@code SyncResult}/{@code SyncStatus}/
 * {@code PushResult}/{@code InitResult}/{@code SyncException} 与 {@code SaveEntry}（PROBE_ERROR 时）。
 *
 * <p>错误消息必须已脱敏（不得包含 token、Authorization header、remote 内嵌密码等）。
 */
public enum SyncErrorCode {
    /** 无错误。 */
    NONE,
    /** 目标目录不是 Git 仓库（无 .git）。 */
    NOT_A_REPOSITORY,
    /** 有 .git 但尚无任何 commit（UNBORN）。 */
    UNBORN_HEAD,
    /** 实际 origin 不在 allowlist / 与配置 remote 不符。 */
    NOT_MANAGED,
    /** 目标是 known-public 或 pushBlocked 仓库（禁写）。 */
    PUSH_BLOCKED_PUBLIC_REPO,
    /** 配置非法。 */
    INVALID_CONFIG,
    /** 无法启动 git 可执行文件。 */
    GIT_NOT_FOUND,
    /** 本地 git 命令非零退出。 */
    GIT_FAILED,
    /** git 命令超时。 */
    GIT_TIMEOUT,
    /** 缺少 token（AUTH_MISSING）。 */
    AUTH_MISSING,
    /** 认证失败（401/403 等，消息已脱敏）。 */
    AUTH_FAILED,
    /** fetch 失败（含网络）。 */
    FETCH_FAILED,
    /** push 失败（非 non-fast-forward 原因）。 */
    PUSH_FAILED,
    /** push 被拒：远端有新提交（本地提交保留）。 */
    NON_FAST_FORWARD,
    /** 本地与远端分叉。 */
    DIVERGED,
    /** stash 失败。 */
    STASH_FAILED,
    /** stash pop 冲突（stash 保留）。 */
    STASH_CONFLICT,
    /** 大文件还原失败。 */
    RESTORE_FAILED,
    /** 大文件分片/清理失败。 */
    CHUNK_FAILED,
    /** .gitignore / .git/info/exclude / untrack 失败。 */
    EXCLUDES_FAILED,
    /** 世界打开中（worldActive=true）。 */
    WORLD_OPEN,
    /** session.lock 被占用或探测失败。 */
    SESSION_LOCK_HELD,
    /** 同一存档已有同步操作在执行。 */
    BUSY,
    /** 操作被取消。 */
    CANCELLED,
    /** 服务已关闭。 */
    SHUTDOWN,
    /** 功能尚未实现。 */
    NOT_IMPLEMENTED,
    /** IO 错误。 */
    IO_ERROR,
    /** 未知错误。 */
    UNKNOWN
}
