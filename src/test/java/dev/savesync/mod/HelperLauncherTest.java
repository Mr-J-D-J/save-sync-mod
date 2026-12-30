package dev.savesync.mod;

import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 独立 helper 启动器纯逻辑测试：CLI 参数拼装与 TOML 配置映射、token 值绝不进 argv、token 文件绝对化、
 * 日志路径、java/classpath 解析。
 */
class HelperLauncherTest {

    @TempDir
    Path temp;

    private SyncSettings settings(String tokenFile, String tokenEnv, boolean allowPublic,
                                  List<String> managed, List<String> blocked, List<String> extraPatterns,
                                  int helperPollSeconds) {
        return new SyncSettings(
                true, true, true, true,
                "main",
                managed, blocked,
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", tokenEnv, tokenFile, "git",
                300, 1800, 40, 20, 512, 1500, extraPatterns,
                true, true, allowPublic,
                20, true, helperPollSeconds, 3600,
                true, SyncSettings.DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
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

    private static int countFlag(List<String> cmd, String flag) {
        int n = 0;
        for (String s : cmd) {
            if (s.equals(flag)) {
                n++;
            }
        }
        return n;
    }

    private static void assertPair(List<String> cmd, String flag, String value) {
        assertTrue(allValues(cmd, flag).contains(value),
                "缺少 " + flag + " " + value + "；实际命令行=" + cmd);
    }

    private static boolean classpathContainsHelper(String cp) {
        try {
            Path p = Path.of(cp);
            if (Files.isDirectory(p)) {
                return Files.isRegularFile(p.resolve(HelperLauncher.MAIN_CLASS_RESOURCE));
            }
            if (Files.isRegularFile(p)) {
                try (JarFile jar = new JarFile(p.toFile())) {
                    return jar.getEntry(HelperLauncher.MAIN_CLASS_RESOURCE) != null;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // fallthrough
        }
        return false;
    }

    @Test
    void buildCommandMapsAllConfigAndNeverCarriesTokenValue() throws IOException {
        Path gameDir = temp.resolve("game");
        Path configDir = Files.createDirectories(gameDir.resolve("config"));
        String secret = "ghp_FAKE_TOKEN_FOR_TEST_ONLY_0123456789";
        Files.writeString(configDir.resolve("savesync-token.txt"), secret + "\n", StandardCharsets.UTF_8);
        Path repo = gameDir.resolve("saves").resolve("SyncE2E");
        List<String> managed = List.of("E:/bare/savesync-e2e.git", "https://github.com/Mr-J-D-J/Structure-1.git");
        List<String> blocked = List.of("https://github.com/someone/blocked.git");
        List<String> excludes = List.of("*.tmpbak", "cache/");
        SyncSettings s = settings("config/savesync-token.txt", "MY_SAVE_TOKEN", false, managed, blocked, excludes, 15);

        String javaExe = "C:/jdk/bin/javaw.exe";
        String cp = "C:/mods/savesync-0.1.0.jar";
        List<String> cmd = HelperLauncher.buildCommand(gameDir, s, repo, 4321L, javaExe, cp);

        // 启动头：java <轻量 JVM 参数...> -cp <mod jar/classes> dev.savesync.helper.PushHelperMain
        assertEquals(javaExe, cmd.get(0));
        int cpIdx = cmd.indexOf("-cp");
        assertEquals(1 + HelperLauncher.HELPER_JVM_ARGS.size(), cpIdx, "JVM 参数应全部位于 -cp 之前");
        for (String jvmArg : HelperLauncher.HELPER_JVM_ARGS) {
            int idx = cmd.indexOf(jvmArg);
            assertTrue(idx > 0 && idx < cpIdx, "缺少/位置错误的 JVM 参数: " + jvmArg);
        }
        for (String expectedJvm : List.of("-Xms16m", "-Xmx64m", "-XX:MaxMetaspaceSize=64m",
                "-XX:CompressedClassSpaceSize=32m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                "-Dfile.encoding=UTF-8")) {
            assertTrue(HelperLauncher.HELPER_JVM_ARGS.contains(expectedJvm), "轻量 JVM 参数缺失: " + expectedJvm);
        }
        assertEquals(cp, cmd.get(cpIdx + 1));
        assertEquals("dev.savesync.helper.PushHelperMain", cmd.get(cpIdx + 2));
        assertEquals(HelperLauncher.MAIN_CLASS, cmd.get(cpIdx + 2));

        assertPair(cmd, "--repo", repo.toAbsolutePath().normalize().toString());
        assertPair(cmd, "--parent-pid", "4321");
        assertPair(cmd, "--interval-seconds", "15");
        assertPair(cmd, "--branch", "main");
        assertPair(cmd, "--allow-public-remote-sync", "false");
        assertPair(cmd, "--token-env", "MY_SAVE_TOKEN");
        assertPair(cmd, "--token-file", gameDir.resolve("config").resolve("savesync-token.txt")
                .toAbsolutePath().normalize().toString());
        assertPair(cmd, "--author-name", "SaveSync");
        assertPair(cmd, "--author-email", "savesync@localhost");
        assertPair(cmd, "--chunk-threshold-bytes", Long.toString(40L * 1024L * 1024L));
        assertPair(cmd, "--chunk-size-bytes", Long.toString(20L * 1024L * 1024L));
        assertPair(cmd, "--push-batch-bytes", Long.toString(512L * 1024L * 1024L));
        assertPair(cmd, "--push-batch-max-files", "1500");
        assertPair(cmd, "--log-file", HelperLauncher.logFile(gameDir).toString());
        // task-13：helper 以 --state-dir 启用本机文件 IPC（与 mod 冲突门禁共用 HelperIpc 目录）。
        assertPair(cmd, "--state-dir", HelperIpc.helpersDir(gameDir).toString());
        assertEquals(gameDir.toAbsolutePath().normalize().resolve("config").resolve("savesync").resolve("helpers"),
                HelperIpc.helpersDir(gameDir));
        // task-14：journal 路径 + helper 总时限（配置 helper.timeoutSeconds）；普通启动不带 --resume。
        assertPair(cmd, "--journal-file", PushJournal.defaultFile(repo.toAbsolutePath().normalize())
                .toAbsolutePath().normalize().toString());
        assertTrue(allValues(cmd, "--journal-file").get(0).endsWith("push-journal.json"));
        assertPair(cmd, "--timeout-seconds", "3600");
        assertEquals(0, countFlag(cmd, "--resume"), "普通启动不应带 --resume");
        assertPair(cmd, "--tray", "true");

        // 可重复参数数量与顺序。
        assertEquals(managed, allValues(cmd, "--allowed-remote"));
        assertEquals(blocked, allValues(cmd, "--push-blocked-remote"));
        assertEquals(excludes, allValues(cmd, "--exclude"));
        assertEquals(2, countFlag(cmd, "--allowed-remote"));
        assertEquals(1, countFlag(cmd, "--push-blocked-remote"));
        assertEquals(2, countFlag(cmd, "--exclude"));

        // dwell 不传（用 helper 默认 6）；不存在 --token 值参数。
        assertEquals(0, countFlag(cmd, "--dwell-seconds"));
        assertEquals(0, countFlag(cmd, "--token"));

        // 安全：token 值/前缀/AUTHORIZATION 绝不出现在 argv 任何位置。
        for (String a : cmd) {
            assertFalse(a.contains(secret), "argv 泄漏 token 值: " + a);
            assertFalse(a.contains("ghp_"), "argv 出现疑似 token 前缀: " + a);
            assertFalse(a.toLowerCase(Locale.ROOT).contains("authorization"), "argv 出现 AUTHORIZATION: " + a);
            assertFalse(a.contains("base64"), "argv 出现 base64 说明: " + a);
        }
        assertTrue(cmd.contains(HelperLauncher.logFile(gameDir).toString()));
    }

    @Test
    void resumeCommandAddsResumeFlagAndEstimatedTimeout() {
        Path gameDir = temp.resolve("game-resume");
        Path repo = gameDir.resolve("saves").resolve("SyncE2E");
        SyncSettings s = settings("config/savesync-token.txt", "SAVESYNC_GITHUB_TOKEN", false,
                List.of("E:/bare/savesync-e2e.git"), List.of(), List.of(), 15);
        String javaExe = "C:/jdk/bin/javaw.exe";
        String cp = "C:/mods/savesync-0.1.0.jar";
        List<String> cmd = HelperLauncher.buildResumeCommand(gameDir, s, repo, 4321L, 120, javaExe, cp);

        assertEquals(javaExe, cmd.get(0));
        int cpIdx = cmd.indexOf("-cp");
        assertEquals(1 + HelperLauncher.HELPER_JVM_ARGS.size(), cpIdx, "resume 也使用相同轻量 JVM 参数且位于 -cp 前");
        assertEquals(cp, cmd.get(cpIdx + 1));
        assertEquals(HelperLauncher.MAIN_CLASS, cmd.get(cpIdx + 2));
        assertEquals(1, countFlag(cmd, "--resume"), "resume 命令应含且仅含一个 --resume");
        assertPair(cmd, "--timeout-seconds", "120");
        assertPair(cmd, "--journal-file", PushJournal.defaultFile(repo.toAbsolutePath().normalize())
                .toAbsolutePath().normalize().toString());
        assertPair(cmd, "--parent-pid", "4321");
        assertPair(cmd, "--state-dir", HelperIpc.helpersDir(gameDir).toString());
        assertPair(cmd, "--repo", repo.toAbsolutePath().normalize().toString());
        assertPair(cmd, "--interval-seconds", "15");
        assertPair(cmd, "--tray", "true");
        // resume 仍不携带 token 值。
        for (String a : cmd) {
            assertFalse(a.contains("ghp_") || a.toLowerCase(Locale.ROOT).contains("authorization"), a);
        }
        // resume 的 timeout 低于配置默认值（3600）也原样透传（30..3600 估算值；helper CLI 允许 5..86400）。
        List<String> low = HelperLauncher.buildResumeCommand(gameDir, s, repo, 1L, 30, javaExe, cp);
        assertPair(low, "--timeout-seconds", "30");
        // 极低值被夹到 helper CLI 下限 5。
        List<String> clamped = HelperLauncher.buildResumeCommand(gameDir, s, repo, 1L, 1, javaExe, cp);
        assertPair(clamped, "--timeout-seconds", "5");
    }

    @Test
    void blankTokenFileIsOmittedAndFlagsFollowConfig() {
        Path gameDir = temp.resolve("game2");
        Path repo = gameDir.resolve("saves").resolve("W");
        SyncSettings s = settings("   ", "CUSTOM_TOKEN_ENV", true,
                List.of(), List.of(), List.of(), 0); // pollSeconds=0 非法 → 回退默认 15
        List<String> cmd = HelperLauncher.buildCommand(gameDir, s, repo, 7L, "javaw", "savesync.jar");
        assertEquals(0, countFlag(cmd, "--allowed-remote"), "managedRemotes 为空不传 --allowed-remote");
        assertEquals(0, countFlag(cmd, "--push-blocked-remote"));
        assertEquals(0, countFlag(cmd, "--exclude"));
        assertEquals(0, countFlag(cmd, "--token-file"), "tokenFile 为空则不传 --token-file");
        assertPair(cmd, "--token-env", "CUSTOM_TOKEN_ENV");
        assertPair(cmd, "--allow-public-remote-sync", "true");
        assertPair(cmd, "--interval-seconds", "15");
        assertPair(cmd, "--tray", "true");
        assertEquals(0, countFlag(cmd, "--dwell-seconds"));

        // helperPollSeconds 合法值透传。
        SyncSettings s5 = settings("", "E", false, List.of(), List.of(), List.of(), 5);
        assertPair(HelperLauncher.buildCommand(gameDir, s5, repo, 7L, "javaw", "j.jar"), "--interval-seconds", "5");
        SyncSettings s120 = settings("", "E", false, List.of(), List.of(), List.of(), 120);
        assertPair(HelperLauncher.buildCommand(gameDir, s120, repo, 7L, "javaw", "j.jar"), "--interval-seconds", "120");
    }

    @Test
    void resolveTokenFileMakesRelativeAbsoluteAndBlankNull() {
        Path gameDir = temp.resolve("game3");
        SyncSettings rel = settings("config/savesync-token.txt", "E", false, List.of(), List.of(), List.of(), 15);
        assertEquals(gameDir.resolve("config").resolve("savesync-token.txt").toAbsolutePath().normalize(),
                HelperLauncher.resolveTokenFile(gameDir, rel));

        Path abs = temp.resolve("outside").resolve("my-token.txt");
        SyncSettings absolute = settings(abs.toString(), "E", false, List.of(), List.of(), List.of(), 15);
        assertEquals(abs.toAbsolutePath().normalize(), HelperLauncher.resolveTokenFile(gameDir, absolute));

        SyncSettings blank = settings("  ", "E", false, List.of(), List.of(), List.of(), 15);
        assertNull(HelperLauncher.resolveTokenFile(gameDir, blank));
    }

    @Test
    void logFileLivesUnderGameDirLogs() {
        Path gameDir = temp.resolve("g4");
        Path log = HelperLauncher.logFile(gameDir);
        assertEquals(gameDir.toAbsolutePath().normalize().resolve("logs").resolve("savesync-helper.log"), log);
        assertTrue(log.getFileName().toString().endsWith("savesync-helper.log"));
    }

    @Test
    void javaExecutableAndClasspathResolve() {
        String java = HelperLauncher.resolveJavaExecutable();
        assertNotNull(java);
        assertFalse(java.isBlank());
        String lower = java.toLowerCase(Locale.ROOT).replace('\\', '/');
        assertTrue(lower.endsWith("/javaw.exe") || lower.endsWith("/java.exe") || lower.endsWith("/java")
                || lower.equals("java"), "java 可执行文件意外: " + java);

        String cp = HelperLauncher.resolveClasspath(temp);
        assertNotNull(cp, "测试运行时 classpath 应能定位到含 PushHelperMain.class 的 classes 根或 jar");
        assertTrue(classpathContainsHelper(cp), "classpath 未包含 helper 主类: " + cp);
    }

    @Test
    void nullAndBlankUrlInputsAreSafe() {
        assertNull(HelperLauncher.classpathFromResourceUrl(null));
        assertNull(HelperLauncher.classpathFromLocationUrl(null));
        assertNull(HelperLauncher.toLocalPath(null));
        assertNull(HelperLauncher.toLocalPath("   "));
    }

    @Test
    void windowsPathFormsNormalizeToLocalPath() {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "Windows 路径形式仅在 Windows 上断言");
        Path expected = Path.of("E:/mods/savesync-0.1.0.jar").toAbsolutePath().normalize();
        assertEquals(expected, HelperLauncher.toLocalPath("E:/mods/savesync-0.1.0.jar"));
        assertEquals(expected, HelperLauncher.toLocalPath("/E:/mods/savesync-0.1.0.jar"));
        assertEquals(expected, HelperLauncher.toLocalPath("file:/E:/mods/savesync-0.1.0.jar"));
        assertEquals(expected, HelperLauncher.toLocalPath("union:/E:/mods/savesync-0.1.0.jar%2312!/"));
    }
}
