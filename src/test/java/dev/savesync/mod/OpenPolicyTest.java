package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncState;
import org.junit.jupiter.api.Test;

/**
 * 门禁纯逻辑测试（P0：离线继续白名单只允许 DIVERGED_REFUSED + fetch 阶段未改工作区的 ERROR）。
 */
class OpenPolicyTest {

    @Test
    void decideMapsOutcomeAndEnterFlag() {
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.NO_OP, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.FAST_FORWARDED, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.FORCE_MERGED, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.OVERWRITTEN_LOCAL, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.KEPT_LOCAL, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.AHEAD_PUSHED, true));
        assertEquals(OpenPolicy.Action.PROCEED, OpenPolicy.decide(SyncOutcome.AHEAD_PENDING, true));
        assertEquals(OpenPolicy.Action.NEEDS_CONFIRM, OpenPolicy.decide(SyncOutcome.NEEDS_CONFIRM, false));
        // enterWorldAllowed=false 时即使 outcome 可进入也必须 BLOCKED。
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.NO_OP, false));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.ERROR, true));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.DIVERGED_REFUSED, false));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(null, true));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.BUSY, false));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.BLOCKED_WORLD_OPEN, false));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.REFUSED_PUSH_BLOCKED, false));
        assertEquals(OpenPolicy.Action.BLOCKED, OpenPolicy.decide(SyncOutcome.REFUSED_NOT_MANAGED, false));
    }

    @Test
    void offlineProceedAllowedOnlyForDivergedRefusedOrFetchPhaseErrors() {
        assertTrue(OpenPolicy.allowsOfflineProceed(SyncOutcome.DIVERGED_REFUSED, SyncErrorCode.DIVERGED));
        assertTrue(OpenPolicy.allowsOfflineProceed(SyncOutcome.DIVERGED_REFUSED, null));

        SyncErrorCode[] fetchPhase = {
                SyncErrorCode.FETCH_FAILED,
                SyncErrorCode.AUTH_MISSING,
                SyncErrorCode.AUTH_FAILED,
                SyncErrorCode.GIT_NOT_FOUND,
                SyncErrorCode.GIT_TIMEOUT,
        };
        for (SyncErrorCode code : fetchPhase) {
            assertTrue(OpenPolicy.allowsOfflineProceed(SyncOutcome.ERROR, code), "应允许: " + code);
        }
    }

    @Test
    void offlineProceedRefusedForEveryNonFetchErrorCodeAndNonErrorOutcome() {
        SyncErrorCode[] never = {
                SyncErrorCode.NONE,
                SyncErrorCode.NOT_A_REPOSITORY,
                SyncErrorCode.UNBORN_HEAD,
                SyncErrorCode.NOT_MANAGED,
                SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO,
                SyncErrorCode.INVALID_CONFIG,
                SyncErrorCode.GIT_FAILED,
                SyncErrorCode.PUSH_FAILED,
                SyncErrorCode.NON_FAST_FORWARD,
                SyncErrorCode.DIVERGED,
                SyncErrorCode.STASH_FAILED,
                SyncErrorCode.STASH_CONFLICT,
                SyncErrorCode.RESTORE_FAILED,
                SyncErrorCode.CHUNK_FAILED,
                SyncErrorCode.EXCLUDES_FAILED,
                SyncErrorCode.WORLD_OPEN,
                SyncErrorCode.SESSION_LOCK_HELD,
                SyncErrorCode.BUSY,
                SyncErrorCode.CANCELLED,
                SyncErrorCode.SHUTDOWN,
                SyncErrorCode.NOT_IMPLEMENTED,
                SyncErrorCode.IO_ERROR,
                SyncErrorCode.UNKNOWN,
        };
        for (SyncErrorCode code : never) {
            assertFalse(OpenPolicy.allowsOfflineProceed(SyncOutcome.ERROR, code), "不应允许: " + code);
        }
        assertFalse(OpenPolicy.allowsOfflineProceed(SyncOutcome.ERROR, null));
        assertFalse(OpenPolicy.allowsOfflineProceed(null, SyncErrorCode.FETCH_FAILED));
        for (SyncOutcome outcome : SyncOutcome.values()) {
            if (outcome == SyncOutcome.ERROR || outcome == SyncOutcome.DIVERGED_REFUSED) {
                continue;
            }
            assertFalse(OpenPolicy.allowsOfflineProceed(outcome, SyncErrorCode.FETCH_FAILED),
                    "只有 ERROR/DIVERGED_REFUSED 可离线继续，不应允许: " + outcome);
            assertFalse(OpenPolicy.allowsOfflineProceed(outcome, SyncErrorCode.DIVERGED),
                    "只有 ERROR/DIVERGED_REFUSED 可离线继续，不应允许: " + outcome);
        }
    }

    @Test
    void confirmButtonsDependOnState() {
        for (SyncState state : SyncState.values()) {
            boolean behind = state == SyncState.BEHIND_DIRTY || state == SyncState.HISTORY_MATCH;
            boolean overwrite = behind || state == SyncState.UP_TO_DATE_DIRTY;
            assertEquals(behind, OpenPolicy.allowsForceMerge(state), "forceMerge: " + state);
            assertEquals(overwrite, OpenPolicy.allowsOverwrite(state), "overwrite: " + state);
            assertEquals(overwrite, OpenPolicy.allowsKeepLocal(state), "keepLocal: " + state);
        }
    }

    @Test
    void warningsOnlyForNonSilentProceedOutcomes() {
        assertTrue(OpenPolicy.warnsAfterProceed(SyncOutcome.KEPT_LOCAL));
        assertTrue(OpenPolicy.warnsAfterProceed(SyncOutcome.AHEAD_PENDING));
        assertTrue(OpenPolicy.warnsAfterProceed(SyncOutcome.FORCE_MERGED));
        assertTrue(OpenPolicy.warnsAfterProceed(SyncOutcome.OVERWRITTEN_LOCAL));
        assertFalse(OpenPolicy.warnsAfterProceed(SyncOutcome.NO_OP));
        assertFalse(OpenPolicy.warnsAfterProceed(SyncOutcome.FAST_FORWARDED));
        assertFalse(OpenPolicy.warnsAfterProceed(SyncOutcome.AHEAD_PUSHED));
    }

    @Test
    void connectionFailureOnlyForFetchFailedOrGitTimeout() {
        assertTrue(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.FETCH_FAILED));
        assertTrue(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, SyncErrorCode.GIT_TIMEOUT));
        // 认证/缺 git/本地错误/BUSY/取消/分叉等不属于“无法连接 GitHub”。
        SyncErrorCode[] notConnection = {
                SyncErrorCode.NONE,
                SyncErrorCode.AUTH_MISSING,
                SyncErrorCode.AUTH_FAILED,
                SyncErrorCode.GIT_NOT_FOUND,
                SyncErrorCode.GIT_FAILED,
                SyncErrorCode.NOT_MANAGED,
                SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO,
                SyncErrorCode.PUSH_FAILED,
                SyncErrorCode.NON_FAST_FORWARD,
                SyncErrorCode.DIVERGED,
                SyncErrorCode.STASH_CONFLICT,
                SyncErrorCode.RESTORE_FAILED,
                SyncErrorCode.CHUNK_FAILED,
                SyncErrorCode.EXCLUDES_FAILED,
                SyncErrorCode.WORLD_OPEN,
                SyncErrorCode.SESSION_LOCK_HELD,
                SyncErrorCode.BUSY,
                SyncErrorCode.CANCELLED,
                SyncErrorCode.SHUTDOWN,
                SyncErrorCode.IO_ERROR,
                SyncErrorCode.UNKNOWN,
        };
        for (SyncErrorCode code : notConnection) {
            assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, code), "不应视为连接失败: " + code);
        }
        assertFalse(OpenPolicy.isConnectionFailure(SyncOutcome.ERROR, null));
        assertFalse(OpenPolicy.isConnectionFailure(null, SyncErrorCode.FETCH_FAILED));
        for (SyncOutcome outcome : SyncOutcome.values()) {
            if (outcome == SyncOutcome.ERROR) {
                continue;
            }
            assertFalse(OpenPolicy.isConnectionFailure(outcome, SyncErrorCode.FETCH_FAILED),
                    "非 ERROR 不得视为连接失败: " + outcome);
            assertFalse(OpenPolicy.isConnectionFailure(outcome, SyncErrorCode.GIT_TIMEOUT),
                    "非 ERROR 不得视为连接失败: " + outcome);
        }
    }
}
