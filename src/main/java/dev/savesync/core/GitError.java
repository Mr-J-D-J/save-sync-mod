package dev.savesync.core;

/**
 * 底层 Git/分片/排除操作失败时抛出的异常（{@link SyncException} 的子类）。
 *
 * <p>{@link SyncService} 会把本异常转换为结果对象中的 {@code errorCode}/{@code message}，
 * 不直接抛给模组；{@link PushBatcher}/{@link LargeFileChunker}/{@link GitClient} 等底层类
 * 直接抛出本异常。所有消息在构造时经 {@link Log#sanitize(String)} 脱敏并截断。</p>
 */
public class GitError extends SyncException {
    /** 序列化版本号。 */
    private static final long serialVersionUID = 1L;

    /**
     * 使用错误码与消息构造异常。
     *
     * @param code    错误码；null 视为 UNKNOWN
     * @param message 错误描述（构造时脱敏）
     */
    public GitError(SyncErrorCode code, String message) {
        super(code, message);
    }

    /**
     * 使用错误码、消息与底层原因构造异常。
     *
     * @param code    错误码；null 视为 UNKNOWN
     * @param message 错误描述（构造时脱敏）
     * @param cause   底层异常
     */
    public GitError(SyncErrorCode code, String message, Throwable cause) {
        super(code, message, cause);
    }

    /**
     * 使用默认 {@link SyncErrorCode#UNKNOWN} 构造异常（兼容旧式调用）。
     *
     * @param message 错误描述（构造时脱敏）
     */
    public GitError(String message) {
        super(SyncErrorCode.UNKNOWN, message);
    }

    /**
     * 使用默认 {@link SyncErrorCode#UNKNOWN} 与底层原因构造异常。
     *
     * @param message 错误描述（构造时脱敏）
     * @param cause   底层异常
     */
    public GitError(String message, Throwable cause) {
        super(SyncErrorCode.UNKNOWN, message, cause);
    }
}
