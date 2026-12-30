package dev.savesync.acceptance;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * E 组（T11 新需求）：独立 helper 进程的端到端验收。
 *
 * <p>不依赖 core-h 自证：直接以独立 JVM 启动最终编译产物
 * {@code dev.savesync.helper.PushHelperMain}（classpath 只含 build/classes/java/main，顺带证明 helper
 * 不依赖 Minecraft/NeoForge），用 dummy 长睡眠进程作父进程、本地 bare 作远端，验证：
 * 父进程存活期间不 commit/push；父进程退出后自动提交并 ff 推送；本地=远端；token 不出现在 argv/日志/仓库；
 * {@code --tray false} 时日志记录托盘降级；{@code --help}；失败分支非 0 退出且保留工作区改动。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("E. 独立 helper 进程：父进程退出后提交推送 + 托盘通知回退")
class HelperCliAcceptanceTest extends AcceptanceTestBase {

    private static final String MAIN_CLASS = "dev.savesync.helper.PushHelperMain";
    /** 明显非真实 token 的 canary：只用于泄漏检测（不得出现在 argv / helper 日志 / 仓库）。 */
    private static final String CANARY = "savesync-CANARY-helper-7f3a9c1e5b2d4f60";
    private static final String TOKEN_ENV = "SAVESYNC_GITHUB_TOKEN";

    // ------------------------------------------------------------------
    // E-01: 父进程存活不 push；退出后提交推送；token 不泄漏；tray=false 降级
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-01 父进程存活期间不提交不推送；父进程退出后自动提交+ff 推送；本地=远端；token 不进 argv/日志/仓库；--tray false 日志降级")
    void e01_helperWaitsParentExit_thenPushes_andFallsBackTray() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("helper", "e01-wait", baseSaveFiles());
        Path tokenFile = freshCase("helper", "e01-token").resolve("canary-token.txt");
        // token 文件带 BOM + 注释 + 尾换行，验证 helper 能解析且不把值写进日志
        writeText(tokenFile, "\uFEFF# canary token file (not a real token)\n" + CANARY + "\n");
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nHELPER-LOCAL-EDIT\n");
            writeText(b.resolve("helper-new.txt"), "created before game exit\n");
            writeText(b.resolve("custom-cache/excluded.bin"), "must not be committed (extra exclude)\n");
            writeText(b.resolve("logs/ignored.log"), "must not be committed (builtin exclude)\n");

            Process parent = startDummyParent();
            long parentPid = parent.pid();
            // token-env 指向一个不存在的环境变量（未设置）→ 强制走 token 文件（BOM+注释+尾换行），验证解析成功
            HelperProc hp = startHelper(fc.caseDir(),
                    e01Args(b, parentPid, fc.bare(), "SAVESYNC_HELPER_CANARY_UNUSED", tokenFile, logFile, false),
                    Map.of(), CANARY);
            try {
                // 父进程存活：至少经过一个 5s 轮询周期，helper 仍不得 commit/push
                Thread.sleep(7_500L);
                assertTrue(ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false), "dummy 父进程应仍存活");
                assertTrue(hp.process.isAlive(), "父进程存活期间 helper 应继续等待（不得提前退出）");
                assertEquals(fc.base(), head(b), "父进程存活期间 helper 不得创建提交");
                assertEquals(fc.base(), remoteHead(fc.bare(), "main"), "父进程存活期间不得 push");
                assertTrue(readPushLog(fc.pushLog()).isEmpty(), "父进程存活期间 push 日志应为空");
                log("while parent alive: parentAlive=true helperAlive=" + hp.process.isAlive()
                        + " localHead=" + head(b) + " remoteHead=" + remoteHead(fc.bare(), "main"));

                // 父进程退出 → helper 下一轮询检测到并 autoPush
                killAndAwaitExit(parent);
                int exit = awaitExit(hp.process, 90);
                String logText = readText(logFile);
                String console = readText(hp.console);
                log("after parent exit: helper exit=" + exit + " localHead=" + head(b)
                        + " remoteHead=" + remoteHead(fc.bare(), "main"));
                log("helper.log:\n" + logText);
                log("helper-console.log:\n" + console);

                assertEquals(0, exit, "父进程退出后 helper 应成功退出（exit 0）");
                String newHead = head(b);
                assertNotEquals(fc.base(), newHead, "父进程退出后应产生新提交");
                assertEquals(newHead, remoteHead(fc.bare(), "main"), "推送后本地 HEAD 应等于远端 main");
                assertTrue(readPushLog(fc.pushLog()).size() >= 1, "应有至少一次 push 记录");
                assertPushChain(readPushLog(fc.pushLog()), fc.base(), newHead, "helper autoPush");
                assertClean(b);
                assertTrue(stashList(b).isEmpty(), "成功 autoPush 后不应残留 stash");

                // 内容与排除
                String remoteTree = String.join("\n", treePaths(fc.bare(), "refs/heads/main"));
                assertTrue(remoteTree.contains("helper-new.txt"), "远端树应含 helper-new.txt:\n" + remoteTree);
                assertTrue(remoteTree.contains("level.dat"), "远端树应含 level.dat");
                assertEquals("created before game exit\n", gitOk(fc.bare(), "show", "refs/heads/main:helper-new.txt").stripTrailing() + "\n");
                assertEquals("base-level\nHELPER-LOCAL-EDIT\n", gitOk(fc.bare(), "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
                assertFalse(remoteTree.contains("custom-cache/"), "--exclude 规则应生效（custom-cache/ 不上传）:\n" + remoteTree);
                assertFalse(remoteTree.contains("logs/ignored.log"), "内建排除 logs/ 不应上传:\n" + remoteTree);
                assertTrue(Files.exists(b.resolve("custom-cache/excluded.bin")), "被排除的本地文件应保留在工作区");
                assertTrue(Files.exists(b.resolve("logs/ignored.log")), "被排除的本地日志应保留在工作区");

                // token 泄漏检测：argv / helper 日志 / console / 仓库文件均不得含 canary
                String fullOut = logText + "\n" + console;
                assertFalse(fullOut.contains(CANARY), "helper 日志/输出不得含 token 值");
                assertFalse(hp.commandLine.contains(CANARY), "helper argv 不得含 token 值");
                assertTrue(hp.commandLine.contains(tokenFile.toAbsolutePath().toString()), "argv 只应含 token 文件路径");
                List<String> hits = findStrings(fc.caseDir(), List.of(CANARY), true);
                assertTrue(hits.isEmpty(), "caseDir（含 .git/config、helper 日志）不得出现 canary token: " + hits);
                assertFalse(gitOk(b, "config", "--local", "--list").contains(CANARY), ".git/config 不得含 token");
                assertFalse(gitOk(fc.bare(), "config", "--local", "--list").contains(CANARY), "bare config 不得含 token");

                // token 文件解析（BOM/注释/首条有效行）成功；env 不存在时从文件读到 token
                assertTrue(logText.contains("tokenPresent=true"), "BOM+注释 token 文件应解析出 token（tokenPresent=true）:\n" + logText);
                // 阶段日志（core-h 约定的稳定单行标记）+ tray=false 降级
                assertTrue(logText.contains("[STAGE=WAIT]"), "日志应记录启动并等待父进程退出 [STAGE=WAIT]:\n" + logText);
                assertTrue(logText.contains("[STAGE=GAME_EXITED]"), "日志应记录检测到父进程退出 [STAGE=GAME_EXITED]:\n" + logText);
                assertTrue(logText.contains("[STAGE=SYNC_BEGIN]"), "日志应记录 [STAGE=SYNC_BEGIN]:\n" + logText);
                assertTrue(logText.contains("[STAGE=SYNC_DONE] success=true"), "日志应记录 [STAGE=SYNC_DONE] success=true:\n" + logText);
                assertTrue(logText.contains("[STAGE=SYNC_OK]"), "日志应记录 [STAGE=SYNC_OK]:\n" + logText);
                assertTrue(logText.contains("[STAGE=DONE] exitCode=0"), "日志应记录 [STAGE=DONE] exitCode=0:\n" + logText);
                assertTrue(logText.contains("traySupported=false"), "--tray false 时日志应明确记录 traySupported=false:\n" + logText);
                log("E-01 PASS: helper exit=0, pushed " + newHead.substring(0, 8) + " from base " + fc.base().substring(0, 8)
                        + "; token canary absent from argv/logs/repo; tray=false fallback recorded");
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }
        } finally {
            deleteTree(fc.caseDir());
            deleteTree(tokenFile.getParent());
        }
    }

    // ------------------------------------------------------------------
    // E-02: 父进程已死 → 立即处理（不等待一个 120s 轮询周期）；无 token 也能对本地 bare 工作
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-02 父进程已死 → 立即提交推送（--interval-seconds 120 也不等待整周期）；无 token 文件/环境变量时本地 bare 仍可成功，退出码 0")
    void e02_parentAlreadyDead_processesImmediately_withoutToken() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("helper", "e02-predead", baseSaveFiles());
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nPRE-DEAD-EDIT\n");
            writeText(b.resolve("predead-new.txt"), "pushed immediately\n");
            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            // 不传 --token-file、不设 token 环境变量：本地 bare 不需要认证，helper 应仍可工作
            List<String> args = e01Args(b, deadPid, fc.bare(), TOKEN_ENV, null, logFile, false);
            replaceArg(args, "--interval-seconds", "120");
            HelperProc hp = startHelper(fc.caseDir(), args, Map.of(), null);
            long t0 = System.nanoTime();
            int exit = awaitExit(hp.process, 60);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            String fullOut = readText(logFile) + "\n" + readText(hp.console);
            log("pre-dead helper exit=" + exit + " elapsedMs=" + elapsedMs + "\n" + fullOut);
            assertEquals(0, exit, "父进程已死时 helper 应成功（exit 0）");
            assertTrue(elapsedMs < 25_000L, "父进程已死应立即处理，不得等待 120s 轮询周期（实测 " + elapsedMs + "ms）");
            String newHead = head(b);
            assertNotEquals(fc.base(), newHead);
            assertEquals(newHead, remoteHead(fc.bare(), "main"), "本地=远端");
            assertTrue(treePaths(fc.bare(), "refs/heads/main").contains("predead-new.txt"));
            assertClean(b);
            assertTrue(fullOut.contains("tokenPresent=false"), "无 token 环境/文件时应记录 tokenPresent=false（本地 bare 仍可推送）:\n" + fullOut);
            assertTrue(fullOut.contains("[STAGE=SYNC_OK]"), "应记录 [STAGE=SYNC_OK]:\n" + fullOut);
            assertTrue(fullOut.contains("[STAGE=DONE] exitCode=0"), "应记录 [STAGE=DONE] exitCode=0");
            assertTrue(fullOut.contains("already exited at startup") || fullOut.contains("[STAGE=WAIT]"), "父进程已死应立即处理（日志应体现）:\n" + fullOut);
            log("E-02 PASS: pre-dead parent processed in " + elapsedMs + "ms (interval=120s), pushed " + newHead.substring(0, 8));
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ------------------------------------------------------------------
    // E-03: --help
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-03 --help 打印用法与全部关键参数并 exit 0（不需要仓库/父进程）")
    void e03_help() {
        requireTestRoot();
        Path dir = freshCase("helper", "e03-help");
        try {
            Result r = exec(dir, List.of(javaExe(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", mainClassesDir().toString(), MAIN_CLASS, "--help"), null, null, 30);
            log("--help exit=" + r.exitCode() + "\n" + r.output());
            assertEquals(0, r.exitCode(), "--help 应 exit 0");
            String out = r.output();
            for (String flag : List.of("--repo", "--parent-pid", "--interval-seconds", "--branch", "--allowed-remote",
                    "--allow-public-remote-sync", "--token-env", "--token-file", "--author-name", "--author-email",
                    "--chunk-threshold-bytes", "--chunk-size-bytes", "--push-batch-bytes", "--push-batch-max-files",
                    "--exclude", "--log-file", "--tray", "--dwell-seconds")) {
                assertTrue(out.contains(flag), "--help 应列出参数 " + flag + ":\n" + out);
            }
            assertTrue(out.contains("用法") || out.toLowerCase(Locale.ROOT).contains("usage"), "--help 应含用法说明:\n" + out);
            log("E-03 PASS: --help lists all documented flags");
        } finally {
            deleteTree(dir);
        }
    }

    // ------------------------------------------------------------------
    // E-04: 失败退出码（allowlist 不匹配 / 远端不可达）与本地改动保留
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-04 失败分支：allowlist 不匹配 → 非 0 退出、不 push、保留改动；远端不可达 → 非 0 退出、保留改动；均记录失败阶段")
    void e04_failurePaths_nonZeroExit_andKeepLocalChanges() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("helper", "e04-failure", baseSaveFiles());
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nFAIL-BRANCH-EDIT\n");
            writeText(b.resolve("untracked-marker.txt"), "local marker must survive failure\n");
            writeText(b.resolve("logs/local.log"), "excluded log must survive\n");
            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            // (a) allowlist 不含实际 origin → 不得受管/不得 push；helper 非 0 退出；工作区改动保留
            Path logA = fc.caseDir().resolve("helper-a.log");
            List<String> argsA = e01Args(b, deadPid, fc.bare(), TOKEN_ENV, null, logA, false);
            replaceArg(argsA, "--allowed-remote", "https://github.com/ExampleOrg/NotThisSave.git");
            HelperProc a = startHelper(fc.caseDir(), argsA, Map.of(), null);
            int exitA = awaitExit(a.process, 60);
            String outA = readText(logA) + "\n" + readText(a.console);
            log("(a) allowlist mismatch: exit=" + exitA + "\n" + outA);
            assertEquals(1, exitA, "allowlist 不匹配（非受管，autoPush 失败）时 helper 应以 1 退出");
            assertEquals(fc.base(), remoteHead(fc.bare(), "main"), "allowlist 不匹配不得 push");
            assertEquals(fc.base(), head(b), "allowlist 不匹配不得创建提交");
            assertTrue(readPushLog(fc.pushLog()).isEmpty(), "allowlist 不匹配 push 日志应为空");
            assertTrue(Files.exists(b.resolve("untracked-marker.txt")), "失败时未跟踪 marker 必须保留");
            assertEquals("base-level\nFAIL-BRANCH-EDIT\n", readText(b.resolve("level.dat")), "失败时本地修改必须保留");
            assertTrue(outA.contains("[STAGE=SYNC_FAILED]"), "失败分支日志应记录 [STAGE=SYNC_FAILED]:\n" + outA);
            assertTrue(outA.contains("[STAGE=DONE] exitCode=1"), "失败分支日志应记录 [STAGE=DONE] exitCode=1:\n" + outA);
            assertTrue(outA.contains("errorCode=NOT_MANAGED") || outA.contains("NOT_MANAGED"), "allowlist 不匹配失败码应为 NOT_MANAGED:\n" + outA);

            // (b) 远端不可达：helper 非 0 退出、本地改动保留、离线 bare 的 main 不变
            Path offline = fc.caseDir().resolve("remote-offline.git");
            Files.move(fc.bare(), offline);
            try {
                Path logB = fc.caseDir().resolve("helper-b.log");
                List<String> argsB = e01Args(b, deadPid, fc.bare(), TOKEN_ENV, null, logB, false);
                HelperProc bp = startHelper(fc.caseDir(), argsB, Map.of(), null);
                int exitB = awaitExit(bp.process, 90);
                String outB = readText(logB) + "\n" + readText(bp.console);
                log("(b) remote offline: exit=" + exitB + "\n" + outB);
                assertEquals(1, exitB, "远端不可达（autoPush 失败）时 helper 应以 1 退出");
                assertEquals(fc.base(), remoteHead(offline, "main"), "远端不可达时离线 bare 的 main 不得变化");
                assertTrue(Files.exists(b.resolve("untracked-marker.txt")), "远端失败时未跟踪 marker 必须保留");
                assertEquals("base-level\nFAIL-BRANCH-EDIT\n", readText(b.resolve("level.dat")), "远端失败时本地修改必须保留");
                assertTrue(outB.contains("[STAGE=SYNC_FAILED]"), "远端失败分支日志应记录 [STAGE=SYNC_FAILED]:\n" + outB);
                assertTrue(outB.contains("[STAGE=DONE] exitCode=1"), "远端失败分支日志应记录 [STAGE=DONE] exitCode=1:\n" + outB);
                assertTrue(outB.contains("errorCode=PUSH_FAILED") || outB.contains("errorCode=FETCH_FAILED")
                                || outB.contains("errorCode=GIT_FAILED") || outB.contains("errorCode=GIT_TIMEOUT"),
                        "远端不可达失败码应为 PUSH_FAILED/FETCH_FAILED/GIT_FAILED/GIT_TIMEOUT 之一:\n" + outB);
            } finally {
                Files.move(offline, fc.bare());
            }
            log("E-04 PASS: both failure paths exit non-zero, zero push for unmanaged, local changes kept");
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ------------------------------------------------------------------
    // E-05: --tray true：记录 traySupported 实测值，同步/退出不受通知失败影响
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-05 --tray true：成功推送并 exit 0；日志记录 traySupported 实测值（无桌面会话时回退 false 不影响同步）")
    void e05_trayEnabled_recordsTraySupported_andStillSucceeds() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("helper", "e05-tray", baseSaveFiles());
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nTRAY-EDIT\n");
            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);
            List<String> args = e01Args(b, deadPid, fc.bare(), TOKEN_ENV, null, logFile, true);
            HelperProc hp = startHelper(fc.caseDir(), args, Map.of(), null);
            int exit = awaitExit(hp.process, 90);
            String fullOut = readText(logFile) + "\n" + readText(hp.console);
            log("tray=true helper exit=" + exit + "\n" + fullOut);
            assertEquals(0, exit, "--tray true 不应改变成功退出码（通知失败不得影响同步结果）");
            assertEquals(head(b), remoteHead(fc.bare(), "main"), "本地=远端");
            assertNotEquals(fc.base(), head(b), "应已提交推送");
            Matcher m = Pattern.compile("traySupported\\s*=\\s*(true|false)").matcher(fullOut);
            assertTrue(m.find(), "日志应记录 traySupported 实测值（true/false）:\n" + fullOut);
            assertTrue(fullOut.contains("[STAGE=SYNC_OK]"), "应记录 [STAGE=SYNC_OK]");
            assertTrue(fullOut.contains("[STAGE=DONE] exitCode=0"), "应记录 [STAGE=DONE] exitCode=0");
            log("TRAY_SUPPORTED_OBSERVED=" + m.group(1));
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private record HelperProc(Process process, Path console, String commandLine) {
    }

    /** 独立 JVM 的 classpath 只含 build/classes/java/main：helper 必须是纯 Java、不依赖 MC/NeoForge。 */
    private static Path mainClassesDir() {
        try {
            Path p = Path.of(dev.savesync.core.SyncService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(p.resolve("dev/savesync/helper/PushHelperMain.class"))) {
                throw new IllegalStateException("未找到 " + MAIN_CLASS + " 编译产物（helper 尚未落盘/编译）: " + p);
            }
            return p;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("无法定位 main classes 目录", e);
        }
    }

    private static String javaExe() {
        return Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    }

    private static List<String> e01Args(Path repo, long parentPid, Path bare, String tokenEnv, Path tokenFile, Path logFile, boolean tray) {
        List<String> a = new ArrayList<>();
        a.add("--repo"); a.add(repo.toAbsolutePath().toString());
        a.add("--parent-pid"); a.add(Long.toString(parentPid));
        a.add("--interval-seconds"); a.add("5");
        a.add("--branch"); a.add("main");
        a.add("--allowed-remote"); a.add(bare.toAbsolutePath().toString());
        a.add("--allow-public-remote-sync"); a.add("false");
        a.add("--token-env"); a.add(tokenEnv);
        if (tokenFile != null) {
            a.add("--token-file"); a.add(tokenFile.toAbsolutePath().toString());
        }
        a.add("--author-name"); a.add("Acceptance Helper");
        a.add("--author-email"); a.add("helper@localhost");
        a.add("--chunk-threshold-bytes"); a.add(Long.toString(40L * 1024 * 1024));
        a.add("--chunk-size-bytes"); a.add(Long.toString(20L * 1024 * 1024));
        a.add("--push-batch-bytes"); a.add(Long.toString(32L * 1024 * 1024));
        a.add("--push-batch-max-files"); a.add("50");
        a.add("--exclude"); a.add("custom-cache/");
        a.add("--log-file"); a.add(logFile.toAbsolutePath().toString());
        a.add("--tray"); a.add(Boolean.toString(tray));
        a.add("--dwell-seconds"); a.add("1");
        return a;
    }

    private static void replaceArg(List<String> args, String flag, String value) {
        int i = args.indexOf(flag);
        if (i < 0 || i + 1 >= args.size()) {
            throw new IllegalArgumentException("缺少参数 " + flag);
        }
        args.set(i + 1, value);
    }

    /** 启动 helper 子进程（stdout+stderr 合并重定向到 caseDir/helper-console.log，避免管道阻塞）。 */
    private static HelperProc startHelper(Path caseDir, List<String> helperArgs, Map<String, String> extraEnv, String canaryForCheck) throws IOException {
        Path console = caseDir.resolve("helper-console.log");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(mainClassesDir().toString());
        cmd.add(MAIN_CLASS);
        cmd.addAll(helperArgs);
        String cmdLine = String.join(" ", cmd);
        if (canaryForCheck != null) {
            assertFalse(cmdLine.contains(canaryForCheck), "helper argv 不得包含 token 值");
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(caseDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(console.toFile());
        Map<String, String> env = pb.environment();
        for (String key : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS", TOKEN_ENV}) {
            env.remove(key);
        }
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_ASKPASS", "");
        env.put("LC_ALL", "C");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        if (extraEnv != null) {
            env.putAll(extraEnv);
        }
        Process p = pb.start();
        return new HelperProc(p, console, cmdLine);
    }

    /** dummy 父进程：一个与验收无关的长睡眠 PowerShell 进程（300s），由测试显式杀死以模拟游戏退出。 */
    private static Process startDummyParent() throws IOException {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", "Start-Sleep -Seconds 300");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (p.isAlive() && ProcessHandle.of(p.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                return p;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        killQuietly(p);
        throw new IllegalStateException("dummy 父进程未能在 15s 内启动");
    }

    private static void killAndAwaitExit(Process p) throws InterruptedException {
        long pid = p.pid();
        p.destroyForcibly();
        p.waitFor(15, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && !p.isAlive()) {
                return;
            }
            Thread.sleep(100);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "dummy 父进程应已退出");
    }

    private static void killQuietly(Process p) {
        if (p == null) {
            return;
        }
        try {
            if (p.isAlive()) {
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int awaitExit(Process p, long timeoutSeconds) throws InterruptedException {
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            killQuietly(p);
            fail("helper 未在 " + timeoutSeconds + "s 内退出（已强制终止）");
        }
        return p.exitValue();
    }

    private static String readText(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "<读取失败: " + e + ">";
        }
    }

    /** tray=false 时日志应有降级/不可用记录（traySupported=false 或等价中文/英文标记）。 */
    private static boolean trayFallbackRecorded(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("traysupported=false")) {
            return true;
        }
        boolean mentionsTray = lower.contains("tray") || text.contains("托盘");
        boolean fallback = text.contains("降级") || text.contains("不可用") || text.contains("不支持") || text.contains("禁用")
                || text.contains("关闭") || lower.contains("disabled") || lower.contains("fallback") || lower.contains("unsupported");
        return mentionsTray && fallback;
    }

    private static boolean hasFailureMarker(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return text.contains("失败") || text.contains("拒绝") || text.contains("无法") || text.contains("错误")
                || lower.contains("fail") || lower.contains("error") || lower.contains("refused");
    }

    /** 校验 push 记录是连续 fast-forward 链：first.old==base，逐条 old==上一条 new，最后 new==finalHead。 */
    private static void assertPushChain(List<String[]> pushes, String base, String finalHead, String what) {
        assertFalse(pushes.isEmpty(), what + ": push 记录不应为空");
        String expectedOld = base;
        for (int i = 0; i < pushes.size(); i++) {
            String[] p = pushes.get(i);
            assertEquals(3, p.length, what + " 第 " + (i + 1) + " 条 push 记录格式应为 old new ref");
            assertEquals("refs/heads/main", p[2], what + " push 应推 main 分支");
            assertEquals(expectedOld, p[0], what + " 第 " + (i + 1) + " 次 push 的 old 必须等于上一次 new（连续 ff）");
            assertFalse(p[1].matches("0+"), what + " 第 " + (i + 1) + " 次 push 不应创建空对象");
            expectedOld = p[1];
            log(what + " push[" + (i + 1) + "]: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8) + " " + p[2]);
        }
        assertEquals(finalHead, expectedOld, what + " 最后一次 push 的 new 应为最终本地 HEAD");
    }
}
