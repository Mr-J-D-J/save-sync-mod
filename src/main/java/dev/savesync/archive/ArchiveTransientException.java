package dev.savesync.archive;

/**
 * 归档重开 worker 的“可重试软失败”（网络/远端暂时不可用/被杀等）：保持 op 非终态（active）、保存 state 后退出，
 * 不写 FAILED、不宣称完成/失败；下次 worker 按 state 续跑。
 */
public class ArchiveTransientException extends ArchiveException {
    private static final long serialVersionUID = 1L;

    /**
     * 构造。
     *
     * @param message 中文说明
     */
    public ArchiveTransientException(String message) {
        super(message);
    }

    /**
     * 构造（带原因）。
     *
     * @param message 中文说明
     * @param cause   原因
     */
    public ArchiveTransientException(String message, Throwable cause) {
        super(message, cause);
    }
}
