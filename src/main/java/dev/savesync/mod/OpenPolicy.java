package dev.savesync.mod;

import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncState;

/**
 * 「打开世界前自动拉取」门禁的纯逻辑决策（无 Minecraft 依赖，可单测）。
 *
 * <p>输入 core {@code startSync} 的结果；输出门禁动作与可选操作集合。真正执行同步、展示界面、
 * 设置 worldActive/重入标志由客户端协调器完成。
 */
public final class OpenPolicy {
    /** 门禁动作。 */
    public enum Action {
        /** 可以进入世界（含带 warning 的 KEPT_LOCAL / AHEAD_PENDING 等）。 */
        PROCEED,
        /** 需要用户明确选择（脏工作区）：弹出确认界面，绝不静默覆盖。 */
        NEEDS_CONFIRM,
        /** 不能自动进入：显示错误/风险说明；仅允许用户显式选择“仍要进入（不同步）”或重试/返回。 */
        BLOCKED
    }

    /** 工具类，禁止实例化。 */
    private OpenPolicy() {
    }

    /**
     * 根据 core 结果决定门禁动作。
     *
     * @param outcome           core 结果 outcome
     * @param enterWorldAllowed core 给出的 enterWorldAllowed
     * @return 门禁动作
     */
    public static Action decide(SyncOutcome outcome, boolean enterWorldAllowed) {
        if (outcome == SyncOutcome.NEEDS_CONFIRM) {
            return Action.NEEDS_CONFIRM;
        }
        if (outcome != null && outcome.allowsEnterWorld() && enterWorldAllowed) {
            return Action.PROCEED;
        }
        return Action.BLOCKED;
    }

    /**
     * 是否可以为该状态提供「强制合并（stash→reset→stash pop）」选项。
     *
     * @param state 判定状态
     * @return BEHIND_DIRTY / HISTORY_MATCH 返回 true
     */
    public static boolean allowsForceMerge(SyncState state) {
        return state == SyncState.BEHIND_DIRTY || state == SyncState.HISTORY_MATCH;
    }

    /**
     * 是否可以为该状态提供「覆盖本地（丢弃未提交改动）」选项（危险操作，需二次确认）。
     *
     * @param state 判定状态
     * @return UP_TO_DATE_DIRTY / BEHIND_DIRTY / HISTORY_MATCH 返回 true
     */
    public static boolean allowsOverwrite(SyncState state) {
        return state == SyncState.UP_TO_DATE_DIRTY || state == SyncState.BEHIND_DIRTY
                || state == SyncState.HISTORY_MATCH;
    }

    /**
     * 是否可以为该状态提供「保留本地并进入（不拉取）」选项。
     *
     * @param state 判定状态
     * @return 同 {@link #allowsOverwrite(SyncState)}
     */
    public static boolean allowsKeepLocal(SyncState state) {
        return allowsOverwrite(state);
    }

    /**
     * 是否允许在 BLOCKED 时提供「离线跳过（不同步直接进入）」选项。
     *
     * <p><b>安全限制：</b>只允许两类明确安全的情形：
     * <ul>
     *   <li>{@code DIVERGED_REFUSED}：分叉且零文件改动；用户明确知情后仍可离线进入（本次退出后不自动 push）；</li>
     *   <li>{@code ERROR} 且错误码属于 fetch/认证阶段且工作区未被改动：
     *       {@code FETCH_FAILED} / {@code AUTH_MISSING} / {@code AUTH_FAILED} / {@code GIT_NOT_FOUND} /
     *       {@code GIT_TIMEOUT}。</li>
     * </ul>
     * 以下情形绝不提供离线进入（避免在后台写盘或半完成状态时打开世界）：
     * {@code BUSY}、{@code BLOCKED_WORLD_OPEN}（WORLD_OPEN/SESSION_LOCK_HELD）、{@code STASH_*}、
     * {@code RESTORE_FAILED}、{@code CHUNK_FAILED}、{@code EXCLUDES_FAILED}、{@code CANCELLED}、{@code SHUTDOWN}、
     * {@code REFUSED_*} 以及任何其它错误码。
     *
     * @param outcome   core outcome（可为 null）
     * @param errorCode core 错误码（可为 null）
     * @return 允许显示并执行「仍要进入（不同步）」返回 true
     */
    public static boolean allowsOfflineProceed(SyncOutcome outcome, SyncErrorCode errorCode) {
        if (outcome == SyncOutcome.DIVERGED_REFUSED) {
            return true;
        }
        if (outcome != SyncOutcome.ERROR || errorCode == null) {
            return false;
        }
        return switch (errorCode) {
            case FETCH_FAILED, AUTH_MISSING, AUTH_FAILED, GIT_NOT_FOUND, GIT_TIMEOUT -> true;
            default -> false;
        };
    }

    /**
     * 是否为“无法连接 GitHub”类网络失败（用于门禁错误标题/提示）。
     *
     * <p>仅 {@code outcome == ERROR} 且错误码属于 fetch 阶段的网络/超时失败：
     * {@code FETCH_FAILED}（含 DNS/连接/远端错误）或 {@code GIT_TIMEOUT}（git 子进程超时）。
     * 认证缺失/失败（{@code AUTH_MISSING}/{@code AUTH_FAILED}）、git 不可用、分叉、BUSY 等不算连接失败，仍按各自文案提示。
     * 这类结果同时仍在 {@link #allowsOfflineProceed(SyncOutcome, SyncErrorCode)} 白名单内（可显式“仍要进入（不同步）”）。
     *
     * @param outcome core outcome（可为 null）
     * @param errorCode core 错误码（可为 null）
     * @return 属于网络连接失败/超时返回 true
     */
    public static boolean isConnectionFailure(SyncOutcome outcome, SyncErrorCode errorCode) {
        if (outcome != SyncOutcome.ERROR || errorCode == null) {
            return false;
        }
        return errorCode == SyncErrorCode.FETCH_FAILED || errorCode == SyncErrorCode.GIT_TIMEOUT;
    }

    /**
     * 是否允许在 BLOCKED 时提供「离线跳过」选项（等价于 {@code outcome==DIVERGED_REFUSED}）。
     * 保留重载仅为兼容旧调用；新代码应使用 {@link #allowsOfflineProceed(SyncOutcome, SyncErrorCode)}。
     *
     * @param action 门禁动作
     * @return 仅 NEEDS_CONFIRM/BLOCKED 返回 false（不再对所有 BLOCKED 放行）
     */
    @Deprecated
    public static boolean allowsOfflineProceed(Action action) {
        return false;
    }

    /**
     * 自动放行后是否需要在聊天栏给出警告。
     *
     * @param outcome core 结果 outcome
     * @return 需要警告返回 true
     */
    public static boolean warnsAfterProceed(SyncOutcome outcome) {
        return outcome == SyncOutcome.KEPT_LOCAL || outcome == SyncOutcome.AHEAD_PENDING
                || outcome == SyncOutcome.FORCE_MERGED || outcome == SyncOutcome.OVERWRITTEN_LOCAL;
    }

    /**
     * 标题/摘要（供界面使用）。
     *
     * @param action 门禁动作
     * @return 中文标题
     */
    public static String title(Action action) {
        return switch (action) {
            case PROCEED -> "存档同步完成，正在进入世界";
            case NEEDS_CONFIRM -> "检测到本地存档有未提交改动";
            case BLOCKED -> "无法安全同步此存档";
        };
    }
}
