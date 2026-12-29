package dev.savesync.core;

import java.nio.file.Path;

/**
 * 单个存档的只读扫描条目（CONTRACT §2.4，不可变 DTO）。
 *
 * <p>{@link #originUrl}/{@link #pushUrl} 是**脱敏后**的地址（userinfo 已移除）；任何字段都不含 token/密码，
 * 可安全用于 UI、聊天栏与日志。{@link #saveDir} 为绝对规范路径（不要求 realpath 存在）。
 */
public final class SaveEntry {
    /** 存档目录（绝对规范路径）。 */
    public final Path saveDir;
    /** 展示名（目录名，可为中文）。 */
    public final String displayName;
    /** 三态/五态分类。 */
    public final SaveKind kind;
    /** 是否受管（等价于 {@code kind == MANAGED}）。 */
    public final boolean managed;
    /** 是否允许 push（当前与 managed 等价，语义化字段）。 */
    public final boolean pushAllowed;
    /** 是否存在 .git（目录或文件）。 */
    public final boolean hasGit;
    /** 脱敏后的 fetch URL（origin 的第一个 url）；缺失/不可读为 null。 */
    public final String originUrl;
    /** 脱敏后的 push URL（pushurl，未配置时同 originUrl）；缺失为 null。 */
    public final String pushUrl;
    /** fetch URL 归一化身份；无法归一化为 null。 */
    public final String canonicalRemote;
    /** push URL 归一化身份；无法归一化为 null。 */
    public final String canonicalPushRemote;
    /** 中文短说明（判定理由，不含凭据）。 */
    public final String reason;
    /** 错误码：正常为 NONE；PROBE_ERROR 时给出具体原因。 */
    public final SyncErrorCode errorCode;
    /** 扫描时不探测 HEAD，固定为 null（保留字段）。 */
    public final String headCommit;

    /**
     * 构造条目。
     *
     * @param saveDir            存档目录（绝对规范路径）
     * @param displayName        展示名
     * @param kind               分类
     * @param hasGit             是否有 .git
     * @param originUrl          脱敏 fetch URL
     * @param pushUrl            脱敏 push URL
     * @param canonicalRemote    fetch 归一化身份
     * @param canonicalPushRemote push 归一化身份
     * @param reason             中文说明
     * @param errorCode          错误码
     * @param headCommit         HEAD（扫描时为 null）
     */
    public SaveEntry(Path saveDir, String displayName, SaveKind kind, boolean hasGit,
                     String originUrl, String pushUrl, String canonicalRemote, String canonicalPushRemote,
                     String reason, SyncErrorCode errorCode, String headCommit) {
        this.saveDir = saveDir;
        this.displayName = displayName == null ? "" : displayName;
        this.kind = kind == null ? SaveKind.PROBE_ERROR : kind;
        this.managed = this.kind == SaveKind.MANAGED;
        this.pushAllowed = this.managed;
        this.hasGit = hasGit;
        this.originUrl = originUrl;
        this.pushUrl = pushUrl;
        this.canonicalRemote = canonicalRemote;
        this.canonicalPushRemote = canonicalPushRemote;
        this.reason = reason == null ? "" : reason;
        this.errorCode = errorCode == null ? SyncErrorCode.NONE : errorCode;
        this.headCommit = headCommit;
    }

    /**
     * @return 展示名（{@link #displayName} 的便捷方法）
     */
    public String name() {
        return displayName;
    }

    /**
     * @return 是否受管（{@link #managed} 的便捷方法）
     */
    public boolean isManaged() {
        return managed;
    }

    /**
     * 单行摘要（脱敏，可安全打印）。
     *
     * @return 形如「联机 [受管 · 可同步] origin: https://github.com/x/y」
     */
    public String summary() {
        StringBuilder sb = new StringBuilder(displayName).append(" [").append(kind.label()).append(']');
        if (originUrl != null && !originUrl.isEmpty()) {
            sb.append(" origin: ").append(originUrl);
        }
        return sb.toString();
    }

    /**
     * 脱敏的调试字符串（不含任何凭据）。
     *
     * @return 调试字符串
     */
    @Override
    public String toString() {
        return "SaveEntry[" + displayName + ", " + kind + ", hasGit=" + hasGit
                + ", origin=" + originUrl + ", errorCode=" + errorCode + "]";
    }
}
