package dev.savesync.core;

/**
 * 同步核心统一异常（CONTRACT §3.3/§3.5）。
 *
 * <p>携带 {@link SyncErrorCode} 分类；{@code getMessage()} 在构造时经过
 * {@link Log#sanitize(String)} 脱敏并截断，绝不含 token、Authorization Basic 值、
 * {@code GIT_CONFIG_VALUE_*}、remote 内嵌密码或完整环境变量。</p>
 *
 * <p>对外约定：{@code startSync}/{@code autoPush}/{@code initManagedSave}/{@code status}
 * 用返回值表达预期失败，不向模组抛本异常；{@code pushPending()} 失败时抛出本异常；
 * 底层类（{@link GitClient} 等）直接抛出 {@link GitError}（其子类）。</p>
 */
public class SyncException extends RuntimeException {
    /** 序列化版本号（异常对象不跨进程传输，仅满足编译检查）。 */
    private static final long serialVersionUID = 1L;

    /** 错误码；非 null，缺省 {@link SyncErrorCode#UNKNOWN}。 */
    public final SyncErrorCode code;

    /**
     * 使用错误码与已脱敏的消息构造异常。
     *
     * @param code    错误码；null 视为 UNKNOWN
     * @param message 错误描述（构造时会再脱敏并截断）
     */
    public SyncException(SyncErrorCode code, String message) {
        super(Log.truncate(Log.sanitize(message), Log.MAX_ERROR_MESSAGE_CHARS));
        this.code = code == null ? SyncErrorCode.UNKNOWN : code;
    }

    /**
     * 使用错误码、消息与底层原因构造异常。
     *
     * @param code    错误码；null 视为 UNKNOWN
     * @param message 错误描述（构造时会再脱敏并截断）
     * @param cause   底层异常，可为 null
     */
    public SyncException(SyncErrorCode code, String message, Throwable cause) {
        super(Log.truncate(Log.sanitize(message), Log.MAX_ERROR_MESSAGE_CHARS), cause);
        this.code = code == null ? SyncErrorCode.UNKNOWN : code;
    }

    /**
     * 返回错误码（访问器风格）。
     *
     * @return 错误码
     */
    public SyncErrorCode code() {
        return code;
    }
}
