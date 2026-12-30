package dev.savesync.archive;

/**
 * 归档重开 worker 的“软超时”：父进程已退出且某一步骤/分片超过 {@code --timeout-seconds}。
 *
 * <p>语义（{@code docs/ARCHIVE-REOPEN.md §3.3}）：<b>保存 state 后退出，不写 FAILED/CANCELLED、不宣称失败结论</b>；
 * 下次 worker 启动按 state 续跑（已完成的分片/派发/release 不重做）。</p>
 */
public class ArchiveTimeoutException extends ArchiveException {
    private static final long serialVersionUID = 1L;

    /**
     * 构造。
     *
     * @param message 中文说明（含步骤名）
     */
    public ArchiveTimeoutException(String message) {
        super(message);
    }

    /**
     * 构造（带原因）。
     *
     * @param message 中文说明
     * @param cause   原因
     */
    public ArchiveTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
