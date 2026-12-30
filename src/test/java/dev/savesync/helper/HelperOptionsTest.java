package dev.savesync.helper;

import dev.savesync.core.SyncConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HelperOptions} CLI 解析/校验单测：默认值、`--key value`/`--key=value`、可重复参数、非法值 → UsageException、
 * 以及 toSyncConfig 覆盖映射（未传的阈值/allowlist 沿用 SyncConfig 默认）。
 */
class HelperOptionsTest {
    private static final String ABS_REPO = Path.of("E:/save-sync-test/World").toAbsolutePath().toString();
    private static final String ABS_STATE = Path.of("E:/game/config/savesync/helpers").toAbsolutePath().toString();
    private static final String ABS_TOKEN = Path.of("E:/game/config/token.txt").toAbsolutePath().toString();
    private static final String ABS_LOG = Path.of("E:/game/logs/savesync-helper.log").toAbsolutePath().toString();

    @Test
    void minimalArgs_useDocumentedDefaults() {
        HelperOptions o = HelperOptions.parse(new String[]{"--repo", ABS_REPO, "--parent-pid", "4242"});
        assertEquals(Path.of(ABS_REPO), o.repo);
        assertEquals(4242L, o.parentPid);
        assertEquals(15, o.intervalSeconds, "interval 默认 15");
        assertEquals("main", o.branch);
        assertNull(o.allowedRemotes, "未传 --allowed-remote → null（沿用 SyncConfig 默认 allowlist）");
        assertTrue(o.pushBlockedRemotes.isEmpty());
        assertFalse(o.allowPublicRemoteSync);
        assertEquals("SAVESYNC_GITHUB_TOKEN", o.tokenEnv);
        assertNull(o.tokenFile);
        assertEquals("SaveSync", o.authorName);
        assertEquals("savesync@localhost", o.authorEmail);
        assertNull(o.chunkThresholdBytes);
        assertNull(o.chunkSizeBytes);
        assertNull(o.pushBatchBytes);
        assertNull(o.pushBatchMaxFiles);
        assertTrue(o.extraExcludeRules.isEmpty());
        assertNull(o.logFile);
        assertNull(o.stateDir, "未传 --state-dir → IPC 关闭");
        assertTrue(o.tray, "--tray 默认 true");
        assertEquals(6, o.dwellSeconds, "dwell 默认 6");

        SyncConfig cfg = o.toSyncConfig(null);
        assertEquals(SyncConfig.defaults(Path.of(ABS_REPO)).allowedRemotes, cfg.allowedRemotes,
                "未传 allowlist 时应沿用 SyncConfig 默认 allowlist");
        assertEquals(40L * 1024 * 1024, cfg.chunkThresholdBytes);
        assertEquals(20L * 1024 * 1024, cfg.chunkSizeBytes);
        assertEquals(512L * 1024 * 1024, cfg.pushBatchBytes);
        assertEquals(1500, cfg.pushBatchMaxFiles);
        assertNull(cfg.tokenSupplier, "tokenSupplier 为 null → 无 token；本地 bare 仍可用");
        assertEquals("main", cfg.branch);
    }

    @Test
    void fullArgs_kebabAndEqualsForms_repeatedAndOverrides() {
        HelperOptions o = HelperOptions.parse(new String[]{
                "--repo=" + ABS_REPO, "--parent-pid=77", "--interval-seconds", "30", "--branch=dev",
                "--allowed-remote", "https://github.com/a/b.git", "--allowed-remote=https://github.com/c/d.git",
                "--push-blocked-remote", "https://github.com/bad/x.git", "--push-blocked-remote", "https://github.com/bad/y.git",
                "--allow-public-remote-sync=true", "--token-env", "MY_TOKEN", "--token-file=" + ABS_TOKEN,
                "--author-name", "Alice", "--author-email", "alice@example.com",
                "--chunk-threshold-bytes=1000", "--chunk-size-bytes", "400",
                "--push-batch-bytes", "2000", "--push-batch-max-files=7",
                "--exclude", "custom/cache/", "--exclude=*.bak2",
                "--log-file=" + ABS_LOG, "--state-dir", ABS_STATE, "--tray", "FALSE", "--dwell-seconds=0"});
        assertEquals(Path.of(ABS_REPO), o.repo);
        assertEquals(77L, o.parentPid);
        assertEquals(30, o.intervalSeconds);
        assertEquals("dev", o.branch);
        assertEquals(List.of("https://github.com/a/b.git", "https://github.com/c/d.git"), o.allowedRemotes);
        assertEquals(List.of("https://github.com/bad/x.git", "https://github.com/bad/y.git"), o.pushBlockedRemotes);
        assertTrue(o.allowPublicRemoteSync);
        assertEquals("MY_TOKEN", o.tokenEnv);
        assertEquals(Path.of(ABS_TOKEN), o.tokenFile);
        assertEquals("Alice", o.authorName);
        assertEquals("alice@example.com", o.authorEmail);
        assertEquals(1000L, o.chunkThresholdBytes);
        assertEquals(400L, o.chunkSizeBytes);
        assertEquals(2000L, o.pushBatchBytes);
        assertEquals(7, o.pushBatchMaxFiles);
        assertEquals(List.of("custom/cache/", "*.bak2"), o.extraExcludeRules);
        assertEquals(Path.of(ABS_LOG), o.logFile);
        assertEquals(Path.of(ABS_STATE), o.stateDir);
        assertFalse(o.tray);
        assertEquals(0, o.dwellSeconds);

        SyncConfig cfg = o.toSyncConfig(() -> "tok");
        assertEquals("dev", cfg.branch);
        assertEquals(List.of("https://github.com/a/b.git", "https://github.com/c/d.git"), cfg.allowedRemotes);
        assertEquals(List.of("https://github.com/bad/x.git", "https://github.com/bad/y.git"), cfg.pushBlockedRemotes);
        assertTrue(cfg.allowPublicRemoteSync);
        assertEquals("Alice", cfg.authorName);
        assertEquals("alice@example.com", cfg.authorEmail);
        assertEquals(1000L, cfg.chunkThresholdBytes);
        assertEquals(400L, cfg.chunkSizeBytes);
        assertEquals(2000L, cfg.pushBatchBytes);
        assertEquals(7, cfg.pushBatchMaxFiles);
        assertEquals(List.of("custom/cache/", "*.bak2"), cfg.extraExcludeRules);
        assertNotNull(cfg.tokenSupplier);
        assertEquals("tok", cfg.tokenSupplier.get());
    }

    @Test
    void stateDirIsOptional_butWhenGivenMustBeAbsolute() {
        HelperOptions none = HelperOptions.parse(new String[]{"--repo", ABS_REPO, "--parent-pid", "1"});
        assertNull(none.stateDir);
        HelperOptions with = HelperOptions.parse(new String[]{"--repo", ABS_REPO, "--parent-pid", "1",
                "--state-dir=" + ABS_STATE});
        assertEquals(Path.of(ABS_STATE), with.stateDir);
        assertThrows(HelperOptions.UsageException.class, () -> HelperOptions.parse(new String[]{
                "--repo", ABS_REPO, "--parent-pid", "1", "--state-dir", "relative/helpers"}));
    }

    @Test
    void invalidArgs_throwUsageExceptionWithMessage() {
        String[][] bad = {
                {},
                {"--repo", ABS_REPO},
                {"--parent-pid", "1"},
                {"--repo", "relative/path", "--parent-pid", "1"},
                {"--repo", ABS_REPO, "--parent-pid", "0"},
                {"--repo", ABS_REPO, "--parent-pid", "-3"},
                {"--repo", ABS_REPO, "--parent-pid", "abc"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--interval-seconds", "4"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--interval-seconds", "121"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--interval-seconds", "x"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--dwell-seconds", "-1"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--dwell-seconds", "121"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--tray", "yes"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--allow-public-remote-sync", "1"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--bogus", "x"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "positional"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--token-file", "relative/token.txt"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--log-file", "relative/log.txt"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--chunk-threshold-bytes", "100", "--chunk-size-bytes", "100"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--chunk-threshold-bytes", "100", "--chunk-size-bytes", "200"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--chunk-threshold-bytes", "0"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--push-batch-bytes", "0"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--push-batch-max-files", "0"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--author-name", "A\nB"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--branch", "ma in"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--exclude"},
                {"--repo", ABS_REPO, "--parent-pid", "1", "--repo"},
        };
        for (String[] args : bad) {
            HelperOptions.UsageException ex = assertThrows(HelperOptions.UsageException.class,
                    () -> HelperOptions.parse(args), "应拒绝: " + List.of(args));
            assertNotNull(ex.getMessage());
            assertFalse(ex.getMessage().isBlank(), "错误信息不应为空: " + List.of(args));
        }
        // 缺值 / 空值消息更具体。
        assertTrue(assertThrows(HelperOptions.UsageException.class,
                () -> HelperOptions.parse(new String[]{"--repo", ABS_REPO, "--parent-pid", "1", "--branch", " "})).getMessage().contains("不能为空"));
        assertTrue(assertThrows(HelperOptions.UsageException.class,
                () -> HelperOptions.parse(new String[]{"--parent-pid", "1"})).getMessage().contains("--repo"));
    }

    @Test
    void usageListsAllDocumentedOptions_exitCodes_andIpc() {
        String u = HelperOptions.usage();
        for (String flag : List.of("--repo", "--parent-pid", "--interval-seconds", "--branch", "--allowed-remote",
                "--push-blocked-remote", "--allow-public-remote-sync", "--token-env", "--token-file", "--author-name",
                "--author-email", "--chunk-threshold-bytes", "--chunk-size-bytes", "--push-batch-bytes",
                "--push-batch-max-files", "--exclude", "--log-file", "--state-dir", "--tray", "--dwell-seconds", "--help")) {
            assertTrue(u.contains(flag), "usage 应列出 " + flag);
        }
        assertTrue(u.contains("0  autoPush 成功") || u.contains("0=成功") || u.contains("0  "), "usage 应说明退出码 0");
        assertTrue(u.contains("1  autoPush 失败") || u.contains("1="), "usage 应说明退出码 1");
        assertTrue(u.contains("2  参数/配置非法"), "usage 应说明退出码 2");
        assertTrue(u.contains("3  未预期内部错误"), "usage 应说明退出码 3");
        assertTrue(u.contains("ALREADY_DONE") && u.contains("CANCELLED") && u.contains("state.json")
                && u.contains("control.json") && u.contains("ack.json"), "usage 应说明 IPC 文件与 ack 状态");
        assertTrue(u.contains("cancel") && u.contains("requestId"), "usage 应说明 control 字段");
    }
}
