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
        // 2026-12-30：PCL 跨版本扫描默认关闭（只扫当前实例 + extraSaveRoots）。
        assertFalse(d.includePclVersionSaves());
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
        assertEquals(20, d.startupTimeoutSeconds());
        assertTrue(d.helperEnabled());
        assertEquals(15, d.helperPollSeconds());
        assertEquals(3600, d.helperTimeoutSeconds());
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
                null, true, true, false,
                0, true, 0, 0,
                true, 0);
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
        assertEquals(20, s.startupTimeoutSeconds(), "越界/非法 startupTimeoutSeconds 回退默认 20");
        assertTrue(s.helperEnabled());
        assertEquals(15, s.helperPollSeconds(), "越界/非法 helperPollSeconds 回退默认 15");
        assertEquals(3600, s.helperTimeoutSeconds(), "越界/非法 helperTimeoutSeconds 回退默认 3600");
        assertTrue(s.archiveEnabled(), "archiveEnabled 默认 true");
        assertEquals(1800, s.archiveChunkTimeoutSeconds(), "越界/非法 archiveChunkTimeoutSeconds 回退默认 1800");

        SyncSettings upper = new SyncSettings(
                true, true, true, true, "main",
                List.of("x"), List.of(), true, true, List.of(),
                " KEEP_LOCAL ", " FORCE_MERGE ",
                "u", "e", "f", "g", 1, 1, 1, 1, 1, 1, List.of(), true, true, false,
                20, true, 15, 3600,
                false, 7200);
        assertEquals("keep_local", upper.sameCommitPolicy());
        assertEquals("force_merge", upper.behindPolicy());
        assertTrue(upper.hasDestructiveAutoPolicy());
        assertFalse(upper.archiveEnabled(), "archiveEnabled 可显式关闭");
        assertEquals(7200, upper.archiveChunkTimeoutSeconds(), "archiveChunkTimeoutSeconds 边界 7200 接受");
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

    @Test
    void newTimeoutAndHelperFieldsRespectRangesWithSafeFallback() {
        assertEquals(5, settingsWith(5, true, 5).startupTimeoutSeconds());
        assertEquals(300, settingsWith(300, true, 120).startupTimeoutSeconds());
        assertEquals(120, settingsWith(300, true, 120).helperPollSeconds());
        // 越界（低于下限 / 高于上限）→ 回退默认值（20 / 15），不是简单钳到边界。
        assertEquals(20, settingsWith(4, true, 15).startupTimeoutSeconds());
        assertEquals(20, settingsWith(301, true, 15).startupTimeoutSeconds());
        assertEquals(20, settingsWith(-1, true, 15).startupTimeoutSeconds());
        assertEquals(15, settingsWith(20, true, 4).helperPollSeconds());
        assertEquals(15, settingsWith(20, true, 121).helperPollSeconds());
        assertEquals(15, settingsWith(20, true, -5).helperPollSeconds());
        // helperEnabled 独立开关；autoPush 默认 true。
        assertFalse(settingsWith(20, false, 15).helperEnabled());
        assertTrue(settingsWith(20, false, 15).autoPush());
        // helper 总时限：[60, 86400] 内透传，越界回退 3600。
        assertEquals(60, settingsTimeout(60).helperTimeoutSeconds());
        assertEquals(86400, settingsTimeout(86_400).helperTimeoutSeconds());
        assertEquals(3600, settingsTimeout(59).helperTimeoutSeconds());
        assertEquals(3600, settingsTimeout(86_401).helperTimeoutSeconds());
        assertEquals(3600, settingsTimeout(0).helperTimeoutSeconds());
        assertEquals(3600, settingsTimeout(-1).helperTimeoutSeconds());
    }

    private static SyncSettings settingsTimeout(int helperTimeoutSeconds) {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false,
                20, true, 15, helperTimeoutSeconds,
                true, SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
    }

    private static SyncSettings settingsWith(int startupTimeoutSeconds, boolean helperEnabled, int helperPollSeconds) {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false,
                startupTimeoutSeconds, helperEnabled, helperPollSeconds, SyncSettings.DEFAULT_HELPER_TIMEOUT_SECONDS,
                true, SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
    }

    private static SyncSettings settings(String sameCommit, String behind) {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, true, List.of(),
                sameCommit, behind,
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false,
                SyncSettings.DEFAULT_STARTUP_TIMEOUT_SECONDS, true, SyncSettings.DEFAULT_HELPER_POLL_SECONDS,
                SyncSettings.DEFAULT_HELPER_TIMEOUT_SECONDS,
                true, SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
    }

    @Test
    void archiveDefaultsAndTimeoutRange() {
        SyncSettings d = SyncSettings.defaults();
        assertTrue(d.archiveEnabled(), "默认启用归档重开（[archive].enabled=true）");
        assertEquals(1800, d.archiveChunkTimeoutSeconds(), "默认 chunkTimeoutSeconds=1800");
        assertEquals(1800, SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
        assertEquals(60, SyncSettings.MIN_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
        assertEquals(7200, SyncSettings.MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
        assertEquals(60, settingsArchive(60).archiveChunkTimeoutSeconds(), "下界 60 接受");
        assertEquals(7200, settingsArchive(7200).archiveChunkTimeoutSeconds(), "上界 7200 接受");
        assertEquals(1800, settingsArchive(59).archiveChunkTimeoutSeconds(), "低于 60 回退默认 1800");
        assertEquals(1800, settingsArchive(7201).archiveChunkTimeoutSeconds(), "高于 7200 回退默认 1800");
        assertEquals(1800, settingsArchive(0).archiveChunkTimeoutSeconds(), "0 回退默认 1800");
        assertEquals(1800, settingsArchive(-5).archiveChunkTimeoutSeconds(), "负数回退默认 1800");
        assertFalse(settingsArchiveOff().archiveEnabled(), "archive.enabled=false 可配置");
    }

    private static SyncSettings settingsArchive(int chunkTimeoutSeconds) {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false,
                20, true, 15, 3600,
                true, chunkTimeoutSeconds);
    }

    private static SyncSettings settingsArchiveOff() {
        return new SyncSettings(
                true, true, true, true, "main",
                List.of(RemotePolicy.DEFAULT_SAVE_REPO), List.of(), true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(), true, true, false,
                20, true, 15, 3600,
                false, 1800);
    }
}
