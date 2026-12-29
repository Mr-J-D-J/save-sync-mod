package dev.savesync.core;

/**
 * 一次 Git 子进程执行的原始结果。
 *
 * <p>保存退出码、标准输出与标准错误，供需要检查退出码而不抛异常的逻辑使用
 * （例如 {@code merge-base --is-ancestor}、{@code stash pop}、
 * {@code diff --cached --quiet}）。{@link #stdout} / {@link #stderr} 保留原始文本
 * 供解析（例如 NUL 分隔的 {@code status -z} / {@code ls-files -z} 输出）；
 * 展示到日志或异常信息前必须使用 {@link #redactedCombined()} 或 {@link Log#redact(String)}。</p>
 */
public final class GitResult {
    /** 进程退出码，0 表示成功。 */
    public final int exitCode;

    /** 标准输出文本（UTF-8 解码，原始内容，可能包含需要脱敏的文本）。 */
    public final String stdout;

    /** 标准错误文本（UTF-8 解码，原始内容，可能包含需要脱敏的文本）。 */
    public final String stderr;

    /**
     * 构造一次 Git 命令执行结果。
     *
     * @param exitCode 退出码
     * @param stdout   标准输出（UTF-8）
     * @param stderr   标准错误（UTF-8）
     */
    public GitResult(int exitCode, String stdout, String stderr) {
        this.exitCode = exitCode;
        this.stdout = stdout == null ? "" : stdout;
        this.stderr = stderr == null ? "" : stderr;
    }

    /**
     * 返回退出码字段（供偏好访问器风格的调用方使用）。
     *
     * @return 进程退出码
     */
    public int exitCode() {
        return exitCode;
    }

    /**
     * 返回标准输出字段（原始文本）。
     *
     * @return 标准输出
     */
    public String stdout() {
        return stdout;
    }

    /**
     * 返回标准错误字段（原始文本）。
     *
     * @return 标准错误
     */
    public String stderr() {
        return stderr;
    }

    /**
     * 返回 stdout 与 stderr 合并后的原始文本，便于内部解析或错误分类。
     *
     * <p>注意：该文本未脱敏，禁止直接写入日志或返回给玩家；展示请用
     * {@link #redactedCombined()}。</p>
     *
     * @return 合并文本（去除首尾空白）
     */
    public String combined() {
        return (stdout + "\n" + stderr).trim();
    }

    /**
     * 返回经过密钥脱敏后的合并输出，可安全写入日志或错误信息。
     *
     * @return 脱敏后的合并文本
     */
    public String redactedCombined() {
        return Log.redact(combined());
    }

    /**
     * 判断命令是否成功（退出码为 0）。
     *
     * @return 成功返回 true
     */
    public boolean ok() {
        return exitCode == 0;
    }
}
