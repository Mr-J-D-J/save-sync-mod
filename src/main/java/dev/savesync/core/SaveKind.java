package dev.savesync.core;

/**
 * 扫描分类（CONTRACT §2.2）：决定一个存档是否允许被同步，以及 UI 的中文呈现。
 *
 * <p>只有 {@link #MANAGED} 允许 pull/push/retry/init；其余类别只能展示，模组不会对其做任何写操作。
 * 即便误调用，{@link SyncService} 也会在每次写操作前按实际 remote 重新校验并拒绝。
 */
public enum SaveKind {
    /** 受管：有 .git；fetch 与 push URL 均命中 allowlist 且未被禁写。可同步。 */
    MANAGED("受管 · 可同步"),
    /** 未纳入：目录存在但没有 .git（仅展示；绝不自动 init）。 */
    NO_GIT("未纳入 · 无 .git（仅展示）"),
    /** 未纳入：有 .git，但 origin 缺失 / fetch 或 push URL 不在 allowlist（仅展示）。 */
    REMOTE_NOT_ALLOWED("未纳入 · 远程不在 allowlist（仅展示）"),
    /** allowlist 命中，但属于 known-public 或 pushBlocked 仓库：拒绝一切同步/写入（仅展示）。 */
    PUSH_BLOCKED_PUBLIC_REPO("公开/禁写仓库 · 拒绝写入"),
    /** 有/疑似 .git 但探测失败（git 不可用、.git 损坏、URL 非法等）：仅展示错误原因。 */
    PROBE_ERROR("探测失败（仅展示）");

    /** 中文短标签。 */
    private final String label;

    /**
     * 构造枚举。
     *
     * @param label 中文短标签
     */
    SaveKind(String label) {
        this.label = label;
    }

    /**
     * @return 中文短标签
     */
    public String label() {
        return label;
    }

    /**
     * @return 是否允许同步（仅 MANAGED）
     */
    public boolean syncAllowed() {
        return this == MANAGED;
    }
}
