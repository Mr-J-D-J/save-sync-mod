package dev.savesync.core;

/**
 * 启动同步的判定状态（CONTRACT §3.2 / §4.2）。
 *
 * <p>状态只表达“判定结果”，不表达动作；动作见 {@link SyncOutcome}。
 * 语义名与 prompt 4.2 的 CASE 编号对应关系：</p>
 * <ul>
 *   <li>{@link #UP_TO_DATE_CLEAN} = prompt CASE 1（demo CASE 3）：{@code local==remote && !dirty}</li>
 *   <li>{@link #UP_TO_DATE_DIRTY} = prompt CASE 2（demo CASE 4）：{@code local==remote && dirty}</li>
 *   <li>{@link #BEHIND_CLEAN} = prompt CASE 3（demo CASE 1）：{@code behind && !dirty}</li>
 *   <li>{@link #BEHIND_DIRTY} = prompt CASE 4（demo CASE 2）：{@code behind && dirty && !matchesHistory}</li>
 *   <li>{@link #HISTORY_MATCH} = prompt CASE OTHER：{@code behind && dirty && matchesHistory}</li>
 *   <li>{@link #AHEAD}：本地领先远端（dirty 字段另行表示）</li>
 *   <li>{@link #DIVERGED}：本地与远端分叉</li>
 *   <li>{@link #ERROR}：探测/操作失败；由 {@link SyncErrorCode} 给出原因</li>
 * </ul>
 *
 * <p>分类优先级：{@code local==remote} 优先判 {@code UP_TO_DATE_*}；{@code ahead} 先于 dirty 细分；
 * {@code HISTORY_MATCH} 优先于 {@code BEHIND_DIRTY}。</p>
 */
public enum SyncState {
    /** prompt CASE 1：本地与远端同一提交，工作区干净。 */
    UP_TO_DATE_CLEAN("已是最新且工作区干净"),
    /** prompt CASE 2：本地与远端同一提交，但工作区有未提交改动。 */
    UP_TO_DATE_DIRTY("已是最新但工作区有未提交改动"),
    /** prompt CASE 3：本地落后远端，工作区干净（可安全快进）。 */
    BEHIND_CLEAN("本地落后远端且工作区干净"),
    /** prompt CASE 4：本地落后远端，工作区有未提交改动且不等于任何历史提交。 */
    BEHIND_DIRTY("本地落后远端且工作区有未提交改动"),
    /** 本地领先远端（上次 push 未完成；可能同时 dirty）。 */
    AHEAD("本地领先远端（有未推送提交）"),
    /** 本地与远端分叉（各自有新提交）。 */
    DIVERGED("本地与远端已分叉"),
    /** 落后且脏，但工作区恰好等于本地历史中某个旧提交的树。 */
    HISTORY_MATCH("工作区等于历史提交且本地落后远端"),
    /** 探测/操作失败；具体原因见 errorCode。 */
    ERROR("同步探测/操作失败");

    /** 中文短摘要（用于日志/UI 的基础文案）。 */
    private final String label;

    /**
     * 构造状态枚举。
     *
     * @param label 中文短摘要
     */
    SyncState(String label) {
        this.label = label;
    }

    /**
     * 返回中文短摘要。
     *
     * @return 中文标签
     */
    public String label() {
        return label;
    }

    /**
     * 是否为“工作区与 HEAD 不一致”的状态（含 HISTORY_MATCH，它必然 dirty）。
     *
     * @return 脏状态返回 true
     */
    public boolean isDirtyState() {
        return this == UP_TO_DATE_DIRTY || this == BEHIND_DIRTY || this == HISTORY_MATCH;
    }
}
