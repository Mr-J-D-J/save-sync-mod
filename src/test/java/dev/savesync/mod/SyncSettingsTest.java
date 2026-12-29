package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SyncState;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 配置快照/策略映射测试：默认 allowlist 只含 Structure-1（公开模组仓仅 known-public 保护，不默认），
 * dirty 默认 confirm，危险策略须显式配置。
 */
class SyncSettingsTest {

    @Test
    void defaultsMatchSafeContract() {
        SyncSettings d = SyncSettings.defaults();
        assertTrue(d.enabled());
        assertTrue(d.autoPull());
        assertTrue(d.autoPush());
        assertTrue(d.notifyInChat());
        assertEquals("main", d.branch());
        assertEquals(List.of(RemotePolicy.DEFAULT_SAVE_REPO), d.managedRemotes());
        assertEquals(List.of("https://github.com/Mr-J-D-J/Structure-1.git"), d.managedRemotes());
        assertFalse(d.managedRemotes().contains(RemotePolicy.DEFAULT_PUBLIC_MOD_REPO));
        assertTrue(d.pushBlockedRemotes().isEmpty());
        assertTrue(d.includeGameSaves());
        assertTrue(d.includePclVersionSaves());
        assertTrue(d.extraSaveRoots().isEmpty());
        assertEquals("confirm", d.sameCommitPolicy());
        assertEquals("confirm", d.behindPolicy());
        assertFalse(d.hasDestructiveAutoPolicy());
        assertEquals("x-access-token", d.authUsername());
        assertEquals("SAVESYNC_GITHUB_TOKEN", d.tokenEnv());
        assertEquals("config/savesync-token.txt", d.tokenFile());
        assertEquals("git", d.gitExecutable());
        assertEquals(300, d.fetchTimeoutSeconds());
        assertEquals(1800, d.pushTimeoutSeconds());
        assertEquals(40, d.largeFileThresholdMiB());
        assertEquals(20, d.chunkSizeMiB());
        assertEquals(512, d.pushBatchMiB());
        assertEquals(1500, d.pushBatchMaxFiles());
        assertTrue(d.extraPatterns().isEmpty());
        assertTrue(d.showTitleScreenButton());
        assertTrue(d.showPauseMenuButton());
        assertFalse(d.allowPublicRemoteSync());
    }

    @Test
    void constructorNormalizesNullBlankAndUnknownValues() {
        SyncSettings s = new SyncSettings(
                true, true, true, true,
                "  ", null, null,
                true, true, null,
                "BOGUS", "bogus",
                " ", " ", null, " ",
                0, 0, 0, 0, 0, 0,
                null, true, true, false);
        assertEquals("main", s.branch());
        assertTrue(s.managedRemotes().isEmpty());
        assertTrue(s.pushBlockedRemotes().isEmpty());
        assertTrue(s.extraSaveRoots().isEmpty());
        assertTrue(s.extraPatterns().isEmpty());
        assertEquals("confirm", s.sameCommitPolicy());
        assertEquals("confirm", s.behindPolicy());
        assertEquals("x-access-token", s.authUsername());
        assertEquals("SAVESYNC_GITHUB_TOKEN", s.tokenEnv());
        assertEquals("config/savesync-token.txt", s.tokenFile());
        assertEquals("git", s.gitExecutable());

        SyncSettings upper = new SyncSettings(
                true, true, true, true, "main",
                List.of("x"), List.of(), true, true, List.of(),
                " KEEP_LOCAL ", " FORCE_MERGE ",
                "u", "e", "f", "g", 1, 1, 1, 1, 1, 1, List.of(), true, true, false);
        assertEquals("keep_local", upper.sameCommitPolicy());
        assertEquals("force_merge", upper.behindPolicy());
        assertTrue(upper.hasDestructiveAutoPolicy());
    }

    @Test
    void dirtyDecisionMapping() {
        assertEquals(DirtyDecision.ASK, SyncSettings.sameCommitDecision("confirm"));
        assertEquals(DirtyDecision.KEEP_LOCAL, SyncSettings.sameCommitDecision("keep_local"));
        assertEquals(DirtyDecision.OVERWRITE_LOCAL, SyncSettings.sameCommitDecision("overwrite_local"));
        assertEquals(DirtyDecision.ASK, SyncSettings.sameCommitDecision("force_merge"));
        assertEquals(DirtyDecision.ASK, SyncSettings.sameCommitDecision(null));
        assertEquals(DirtyDecision.ASK, SyncSettings.sameCommitDecision("unknown"));

        assertEquals(DirtyDecision.ASK, SyncSettings.behindDecision("confirm"));
        assertEquals(DirtyDecision.KEEP_LOCAL, SyncSettings.behindDecision("keep_local"));
        assertEquals(DirtyDecision.FORCE_MERGE, SyncSettings.behindDecision("force_merge"));
        assertEquals(DirtyDecision.OVERWRITE_LOCAL, SyncSettings.behindDecision("overwrite_local"));
        assertEquals(DirtyDecision.ASK, SyncSettings.behindDecision("overwrite_local_x"));
    }

    @Test
    void decisionForOnlyMapsDirtyStates() {
        SyncSettings keepBehind = settings("keep_local", "keep_local");
        assertEquals(DirtyDecision.KEEP_LOCAL, keepBehind.decisionFor(SyncState.UP_TO_DATE_DIRTY));
        assertEquals(DirtyDecision.KEEP_LOCAL, keepBehind.decisionFor(SyncState.BEHIND_DIRTY));
        for (SyncState state : SyncState.values()) {
            if (state == SyncState.UP_TO_DATE_DIRTY || state == SyncState.BEHIND_DIRTY) {
                continue;
            }
            assertEquals(DirtyDecision.ASK, keepBehind.decisionFor(state), "非脏状态不应套用 dirty 策略: " + state);
        }
        SyncSettings defaults = SyncSettings.defaults();
        assertEquals(DirtyDecision.ASK, defaults.decisionFor(SyncState.UP_TO_DATE_DIRTY));
        assertEquals(DirtyDecision.ASK, defaults.decisionFor(SyncState.BEHIND_DIRTY));
    }

    @Test
    void destructivePolicyDetection() {
        assertFalse(settings("confirm", "confirm").hasDestructiveAutoPolicy());
        assertFalse(settings("keep_local", "keep_local").hasDestructiveAutoPolicy());
        assertFalse(settings("keep_local", "confirm").hasDestructiveAutoPolicy());
        assertTrue(settings("overwrite_local", "confirm").hasDestructiveAutoPolicy());
        assertTrue(settings("confirm", "force_merge").hasDestructiveAutoPolicy());
        assertTrue(settings("confirm", "overwrite_local").hasDestructiveAutoPolicy());
    }

    @Test
    void mibToBytesUsesLongAndThresholdsMatchFields() {
        assertEquals(40L * 1024L * 1024L, SyncSettings.mibToBytes(40));
        assertEquals(4294967296L, SyncSettings.mibToBytes(4096));
        SyncSettings d = SyncSettings.defaults();
        assertEquals(40L * 1024L * 1024L, d.largeFileThresholdBytes());
        assertEquals(20L * 1024L * 1024L, d.chunkSizeBytes());
        assertEquals(512L * 1024L * 1024L, d.pushBatchBytes());
    }

    private static SyncSettings settings(String sameCommit, String behind) {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, true, List.of(),
                sameCommit, behind,
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false);
    }
}
