package dev.savesync.core;

/**
 * 面对“本地有未提交改动”时用户/配置选择的策略（CONTRACT §3.2 / §4.3）。
 *
 * <p>默认是 {@link #ASK}：在 {@code UP_TO_DATE_DIRTY} 与 {@code BEHIND_DIRTY} 上返回
 * {@link SyncOutcome#NEEDS_CONFIRM} 且<b>零改动</b>。只有显式的
 * {@link #FORCE_MERGE} / {@link #OVERWRITE_LOCAL} 才可能修改或丢弃本地未提交改动。</p>
 */
public enum DirtyDecision {
    /**
     * 默认：需要用户确认。脏状态返回 {@code NEEDS_CONFIRM}，不改任何文件/index。
     */
    ASK("询问用户"),

    /**
     * 保留本地：不拉取、不覆盖；本地改动原样留在工作区（允许进入世界，但提示之后 push 可能被拒）。
     */
    KEEP_LOCAL("保留本地"),

    /**
     * 仅 {@code BEHIND_DIRTY}（或用户显式要求的 {@code HISTORY_MATCH}）：
     * {@code git stash push --include-untracked} → {@code git reset --hard origin/<branch>}
     * → {@code git stash pop}；冲突时保留 stash 并报 {@code STASH_CONFLICT}。
     * 在 {@code UP_TO_DATE_DIRTY} 上降级为 {@code KEPT_LOCAL}（无远端差异可合并）。
     */
    FORCE_MERGE("强制合并（stash→reset→stash pop）"),

    /**
     * 明确丢弃本地未提交改动：{@code git reset --hard origin/<branch>} → {@code git clean -fd}
     * → {@code restoreLargeFiles(true)}。这是唯一允许丢弃本地改动的路径，必须由用户明确选择。
     */
    OVERWRITE_LOCAL("用远端覆盖本地");

    /** 中文说明。 */
    private final String label;

    /**
     * 构造枚举。
     *
     * @param label 中文说明
     */
    DirtyDecision(String label) {
        this.label = label;
    }

    /**
     * 返回中文说明。
     *
     * @return 中文标签
     */
    public String label() {
        return label;
    }
}
