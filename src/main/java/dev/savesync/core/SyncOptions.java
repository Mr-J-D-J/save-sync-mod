package dev.savesync.core;

/**
 * {@link SyncService#startSync(SyncOptions)} 的选项（CONTRACT §3.3）。
 *
 * <p>不可变值对象。默认 {@link #DEFAULT}（decision=ASK、force=false）保证：
 * 任何会覆盖/丢弃本地未提交改动的动作都不会发生，脏状态返回 {@link SyncOutcome#NEEDS_CONFIRM} 且零改动。</p>
 *
 * <p>{@link #force} 只是“明确选择强制”的快捷方式，仅在 {@code dirtyDecision == ASK} 时生效：</p>
 * <ul>
 *   <li>{@code BEHIND_DIRTY} + force → {@link DirtyDecision#FORCE_MERGE}</li>
 *   <li>{@code UP_TO_DATE_DIRTY} + force → {@link DirtyDecision#OVERWRITE_LOCAL}</li>
 *   <li>其他状态（{@code HISTORY_MATCH}/{@code AHEAD}/{@code DIVERGED} 等）force 不产生任何强制动作</li>
 * </ul>
 */
public final class SyncOptions {
    /** 默认选项：决定=ASK，force=false。不可变，可共享。 */
    public static final SyncOptions DEFAULT = new SyncOptions(DirtyDecision.ASK, false);

    /** 用户/配置选择的脏工作区策略；非 null。 */
    public final DirtyDecision dirtyDecision;

    /** 强制快捷方式；仅当 {@link #dirtyDecision} 为 {@link DirtyDecision#ASK} 时生效。 */
    public final boolean force;

    /**
     * 私有构造；请使用工厂方法。
     *
     * @param dirtyDecision 脏工作区策略
     * @param force         是否强制快捷方式
     */
    private SyncOptions(DirtyDecision dirtyDecision, boolean force) {
        this.dirtyDecision = dirtyDecision == null ? DirtyDecision.ASK : dirtyDecision;
        this.force = force;
    }

    /**
     * 返回默认选项的新实例（等价于 {@link #DEFAULT}）。
     *
     * @return 默认选项
     */
    public static SyncOptions defaults() {
        return DEFAULT;
    }

    /**
     * 使用显式脏工作区策略构造选项（force=false）。
     *
     * @param decision 策略；null 视为 ASK
     * @return 选项
     */
    public static SyncOptions of(DirtyDecision decision) {
        return new SyncOptions(decision, false);
    }

    /**
     * 强制快捷方式：decision=ASK、force=true。
     *
     * <p>仅在 {@code BEHIND_DIRTY}（→ FORCE_MERGE）与 {@code UP_TO_DATE_DIRTY}（→ OVERWRITE_LOCAL）生效；
     * 对 {@code HISTORY_MATCH}/{@code AHEAD}/{@code DIVERGED} 不产生任何强制动作。</p>
     *
     * @return 强制选项
     */
    public static SyncOptions force() {
        return new SyncOptions(DirtyDecision.ASK, true);
    }

    /**
     * 返回带指定 decision 与 force 的新选项（便于测试/内部组合）。
     *
     * @param decision 策略；null 视为 ASK
     * @param force    是否强制快捷方式
     * @return 新选项
     */
    public static SyncOptions of(DirtyDecision decision, boolean force) {
        return new SyncOptions(decision, force);
    }

    /**
     * 按 CONTRACT §4.3 计算有效决策：decision != ASK 优先；否则 force 只映射
     * BEHIND_DIRTY→FORCE_MERGE、UP_TO_DATE_DIRTY→OVERWRITE_LOCAL，其余为 ASK。
     *
     * @param state 动作前状态（可为 null）
     * @return 有效决策，永不为 null
     */
    public DirtyDecision effectiveDecision(SyncState state) {
        if (dirtyDecision != DirtyDecision.ASK) {
            return dirtyDecision;
        }
        if (!force || state == null) {
            return DirtyDecision.ASK;
        }
        if (state == SyncState.BEHIND_DIRTY) {
            return DirtyDecision.FORCE_MERGE;
        }
        if (state == SyncState.UP_TO_DATE_DIRTY) {
            return DirtyDecision.OVERWRITE_LOCAL;
        }
        return DirtyDecision.ASK;
    }
}
