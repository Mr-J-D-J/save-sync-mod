package dev.savesync.archive;

/**
 * 归档重开（Archive &amp; Reopen，task-15）的受检异常：入参/状态非法、远端读取失败、git/HTTP 步骤失败等。
 *
 * <p>消息由调用方/worker 经 {@code Log.sanitize} 脱敏；<b>不含 token</b>。</p>
 */
public class ArchiveException extends Exception {
    private static final long serialVersionUID = 1L;

    /**
     * 构造。
     *
     * @param message 中文错误说明（可含敏感文本时请先脱敏）
     */
    public ArchiveException(String message) {
        super(message);
    }

    /**
     * 构造（带原因）。
     *
     * @param message 中文错误说明
     * @param cause   原因
     */
    public ArchiveException(String message, Throwable cause) {
        super(message, cause);
    }
}
