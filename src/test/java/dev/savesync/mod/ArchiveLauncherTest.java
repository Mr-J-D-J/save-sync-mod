package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.archive.ArchiveStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T16 归档 worker 启动命令纯逻辑测试（{@link ArchiveLauncher}）：argv 契约（game-dir/parent-pid/timeout/token-file/
 * token-env/tray/workflow/branch/dispatch-ref/allowed-remote/push-blocked-remote/allow-public）、轻量 JVM 参数、token 不泄露、
 * 测试环境钩子（api-base/owner/repo/part-mib/poll-seconds）。
 */
class ArchiveLauncherTest {
    @TempDir
    Path temp;

    private static SyncSettings settings(String tokenEnv, String tokenFile, String branch, List<String> managed,
                                         List<String> blocked, boolean allowPublic, int chunkTimeoutSeconds) {
        return new SyncSettings(
                true, true, true, true,
                branch,
                managed, blocked,
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", tokenEnv, tokenFile, "git",
                300, 1800, 40, 20, 512, 1500, List.of(),
                true, true, allowPublic,
                20, true, 15, 3600,
                true, chunkTimeoutSeconds);
    }

    private static List<String> allValues(List<String> cmd, String flag) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < cmd.size() - 1; i++) {
            if (cmd.get(i).equals(flag)) {
                out.add(cmd.get(i + 1));
            }
        }
        return out;
    }

    private static void assertPair(List<String> cmd, String flag, String expected) {
        List<String> vals = allValues(cmd, flag);
        assertFalse(vals.isEmpty(), "缺少参数 " + flag);
        assertEquals(expected, vals.get(0), "参数 " + flag + " 值不符");
    }

    private static int countFlag(List<String> cmd, String flag) {
        return (int) cmd.stream().filter(flag::equals).count();
    }

    @Test
    void contractArgvContainsAllRequiredFlagsAndNoTokenValue() {
        Path gameDir = temp.resolve("game").toAbsolutePath().normalize();
        Path tokenFile = gameDir.resolve("config").resolve("savesync-token.txt").toAbsolutePath().normalize();
        SyncSettings s = settings("SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "archive-e2e",
                List.of("https://github.com/Mr-J-D-J/Structure-1", "E:/bare/savesync-e2e.git"),
                List.of("https://github.com/Mr-J-D-J/save-sync-mod"), true, 1800);
        String javaExe = "C:/jdk/bin/javaw.exe";
        String cp = "C:/mods/savesync-0.1.0.jar";
        List<String> cmd = ArchiveLauncher.buildCommand(gameDir, s, 4321L, tokenFile, javaExe, cp, Map.of());

        assertEquals(javaExe, cmd.get(0));
        int cpIdx = cmd.indexOf("-cp");
        assertEquals(1 + ArchiveLauncher.jvmArgs().size(), cpIdx, "轻量 JVM 参数应全部位于 -cp 之前");
        for (String jvm : List.of("-Xms16m", "-Xmx96m", "-XX:MaxMetaspaceSize=96m", "-XX:CompressedClassSpaceSize=32m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Dfile.encoding=UTF-8")) {
            int idx = cmd.indexOf(jvm);
            assertTrue(idx > 0 && idx < cpIdx, "JVM 参数缺失/位置错误: " + jvm);
            assertTrue(ArchiveLauncher.ARCHIVE_JVM_ARGS.contains(jvm), "ARCHIVE_JVM_ARGS 缺: " + jvm);
        }
        // TLS 生产兼容：仅 Windows 加 -Djavax.net.ssl.trustStoreType=WINDOWS-ROOT（且位于 -cp 前）；Linux/macOS 不加。
        assertEquals(ArchiveLauncher.isWindows(), cmd.contains(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG),
                "Windows 才带 WINDOWS-ROOT trustStoreType");
        if (ArchiveLauncher.isWindows()) {
            int tlsIdx = cmd.indexOf(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG);
            assertTrue(tlsIdx > 0 && tlsIdx < cpIdx, "TLS 参数应位于 -cp 之前");
        }
        assertEquals(cp, cmd.get(cpIdx + 1));
        assertEquals("dev.savesync.archive.ArchiveWorkerMain", cmd.get(cpIdx + 2));
        assertEquals(ArchiveLauncher.MAIN_CLASS, cmd.get(cpIdx + 2));

        assertPair(cmd, "--game-dir", gameDir.toString());
        assertPair(cmd, "--parent-pid", "4321");
        assertPair(cmd, "--timeout-seconds", "1800");
        assertPair(cmd, "--token-env", "SAVESYNC_GITHUB_TOKEN");
        assertPair(cmd, "--token-file", tokenFile.toString());
        assertPair(cmd, "--tray", "true");
        assertPair(cmd, "--workflow", "savesync-archive.yml");
        assertPair(cmd, "--branch", "archive-e2e");
        assertPair(cmd, "--dispatch-ref", "main");
        assertEquals(List.of("https://github.com/Mr-J-D-J/Structure-1", "E:/bare/savesync-e2e.git"),
                allValues(cmd, "--allowed-remote"), "managedRemotes 全量逐个传 --allowed-remote");
        assertEquals(List.of("https://github.com/Mr-J-D-J/save-sync-mod"), allValues(cmd, "--push-blocked-remote"));
        assertPair(cmd, "--allow-public-remote-sync", "true");
        // 正常游戏不设置测试钩子：默认不出现可选测试参数；不出现 helper 的 --resume/--author-* 参数。
        assertEquals(0, countFlag(cmd, "--api-base"));
        assertEquals(0, countFlag(cmd, "--owner"));
        assertEquals(0, countFlag(cmd, "--repo"));
        assertEquals(0, countFlag(cmd, "--part-mib"));
        assertEquals(0, countFlag(cmd, "--poll-seconds"));
        assertEquals(0, countFlag(cmd, "--resume"));
        assertEquals(0, countFlag(cmd, "--author-name"));
        // token 值永不进 argv。
        for (String a : cmd) {
            String low = a.toLowerCase(Locale.ROOT);
            assertFalse(a.contains("ghp_") || a.contains("github_pat_") || low.contains("authorization"), a);
        }
    }

    @Test
    void nullTokenFileOmitsTokenFileButKeepsEnv() {
        Path gameDir = temp.resolve("game-null-token");
        SyncSettings s = settings("CUSTOM_TOKEN_ENV", "", "main", List.of("E:/bare/r.git"), List.of(), false, 1800);
        List<String> cmd = ArchiveLauncher.buildCommand(gameDir, s, 1L, null, "java", "cp.jar", Map.of());
        assertEquals(0, countFlag(cmd, "--token-file"), "tokenFile=null 不传 --token-file");
        assertPair(cmd, "--token-env", "CUSTOM_TOKEN_ENV");
        assertPair(cmd, "--branch", "main");
        assertPair(cmd, "--allow-public-remote-sync", "false");
        assertEquals(List.of("E:/bare/r.git"), allValues(cmd, "--allowed-remote"));
        assertEquals(0, countFlag(cmd, "--push-blocked-remote"));
    }

    @Test
    void testEnvHooksAppendOptionalFlagsAndOverrideDispatchRef() {
        Path gameDir = temp.resolve("game-hooks");
        SyncSettings s = settings("SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "archive-e2e",
                List.of("E:/bare/r.git"), List.of(), false, 1800);
        Map<String, String> env = new HashMap<>();
        env.put(ArchiveLauncher.TEST_ENV_API_BASE, "http://127.0.0.1:18999");
        env.put(ArchiveLauncher.TEST_ENV_OWNER, "MockOwner");
        env.put(ArchiveLauncher.TEST_ENV_REPO, "mock-repo");
        env.put(ArchiveLauncher.TEST_ENV_PART_MIB, "1");
        env.put(ArchiveLauncher.TEST_ENV_POLL_SECONDS, "1");
        List<String> cmd = ArchiveLauncher.buildCommand(gameDir, s, 7L, null, "java", "cp.jar", env);
        assertPair(cmd, "--api-base", "http://127.0.0.1:18999");
        assertPair(cmd, "--owner", "MockOwner");
        assertPair(cmd, "--repo", "mock-repo");
        assertPair(cmd, "--part-mib", "1");
        assertPair(cmd, "--poll-seconds", "1");
        assertPair(cmd, "--dispatch-ref", "main");
        // 空/空白环境变量不追加（防误传空值）。
        Map<String, String> blank = new HashMap<>();
        blank.put(ArchiveLauncher.TEST_ENV_API_BASE, "  ");
        blank.put(ArchiveLauncher.TEST_ENV_OWNER, "");
        List<String> cmd2 = ArchiveLauncher.buildCommand(gameDir, s, 7L, null, "java", "cp.jar", blank);
        assertEquals(0, countFlag(cmd2, "--api-base"));
        assertEquals(0, countFlag(cmd2, "--owner"));
        Map<String, String> override = Map.of(ArchiveLauncher.TEST_ENV_DISPATCH_REF, "release-test");
        assertPair(ArchiveLauncher.buildCommand(gameDir, s, 7L, null, "java", "cp.jar", override),
                "--dispatch-ref", "release-test");
    }

    @Test
    void timeoutUsesArchiveChunkTimeoutAndClamps() {
        Path gameDir = temp.resolve("game-timeout");
        List<String> managed = List.of("E:/bare/r.git");
        assertPair(ArchiveLauncher.buildCommand(gameDir, settings("E", "f", "main", managed, List.of(), false, 1800),
                1L, null, "java", "cp", Map.of()), "--timeout-seconds", "1800");
        assertPair(ArchiveLauncher.buildCommand(gameDir, settings("E", "f", "main", managed, List.of(), false, 60),
                1L, null, "java", "cp", Map.of()), "--timeout-seconds", "60");
        assertPair(ArchiveLauncher.buildCommand(gameDir, settings("E", "f", "main", managed, List.of(), false, 7200),
                1L, null, "java", "cp", Map.of()), "--timeout-seconds", "7200");
        // SyncSettings 紧凑构造器把越界值回退默认 1800；buildCommand 再用 60..7200 夹一次（防御）。
        assertPair(ArchiveLauncher.buildCommand(gameDir, settings("E", "f", "main", managed, List.of(), false, 59),
                1L, null, "java", "cp", Map.of()), "--timeout-seconds", "1800");
        assertPair(ArchiveLauncher.buildCommand(gameDir, settings("E", "f", "main", managed, List.of(), false, 7201),
                1L, null, "java", "cp", Map.of()), "--timeout-seconds", "1800");
    }

    @Test
    void logFileAndConstants() {
        Path gameDir = temp.resolve("game-log");
        assertEquals("dev.savesync.archive.ArchiveWorkerMain", ArchiveLauncher.MAIN_CLASS);
        assertEquals("savesync-archive.yml", ArchiveLauncher.WORKFLOW_FILE);
        assertEquals("main", ArchiveLauncher.DEFAULT_DISPATCH_REF);
        assertTrue(ArchiveLauncher.logFile(gameDir).endsWith(Path.of("logs", "savesync-archive.log")),
                ArchiveLauncher.logFile(gameDir).toString());
        assertEquals(ArchiveStore.workerLogFile(gameDir.toAbsolutePath().normalize()), ArchiveLauncher.logFile(gameDir));
        assertTrue(ArchiveLauncher.ARCHIVE_JVM_ARGS.contains("-Xms16m"));
        assertTrue(ArchiveLauncher.ARCHIVE_JVM_ARGS.contains("-Xmx96m"), "worker 用 -Xmx96m（契约目标 <150MB）");
    }

    @Test
    void windowsTrustStoreTypeArgIsPlatformGatedAndOrderedBeforeCp() {
        Path gameDir = temp.resolve("game-tls");
        SyncSettings s = settings("E", "f", "main", List.of("E:/bare/r.git"), List.of(), false, 1800);
        List<String> cmd = ArchiveLauncher.buildCommand(gameDir, s, 1L, null, "java", "cp.jar", Map.of());
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        assertEquals(win, ArchiveLauncher.isWindows(), "isWindows() 应与 os.name 一致");
        List<String> jvm = ArchiveLauncher.jvmArgs();
        int cpIdx = cmd.indexOf("-cp");
        if (win) {
            assertTrue(jvm.contains(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG), "Windows 必须带 WINDOWS-ROOT trustStoreType");
            assertTrue(cmd.indexOf(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG) > 0
                    && cmd.indexOf(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG) < cpIdx, "TLS 参数在 -cp 前");
            assertEquals(jvm.size(), cpIdx - 1, "jvmArgs() 与实际命令参数个数一致");
        } else {
            assertFalse(jvm.contains(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG), "非 Windows 不加 WINDOWS-ROOT 参数");
            assertFalse(cmd.contains(ArchiveLauncher.WINDOWS_TLS_TRUSTSTORE_ARG));
        }
    }
}
