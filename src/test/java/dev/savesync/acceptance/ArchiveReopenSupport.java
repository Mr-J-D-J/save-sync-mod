package dev.savesync.acceptance;

import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static dev.savesync.acceptance.AcceptanceSupport.*;

/**
 * 归档重开（T17）独立验收夹具：本地 bare + 小存档仓库 + 独立 JVM 启动真实 {@code ArchiveWorkerMain}
 * （classpath 仅 {@code build/classes/java/main}）+ {@link ArchiveMockGitHub}。
 *
 * <p>不复制 core-h 的 harness 实现：仅使用公开 API（ArchiveStore/ArchiveOp/ArchiveRemote/ArchiveNaming）与
 * worker 的最终 CLI（--game-dir/--no-parent-wait/--api-base/--owner/--repo/--allowed-remote/--poll-ms/
 * --part-mib/--chunk-bytes/--tray false 等）。全部夹具位于 {@code E:\\save-sync-mod-test\\work\\<run>\\archive\\...}。</p>
 */
final class ArchiveReopenSupport {

    static final String WORKER_MAIN = "dev.savesync.archive.ArchiveWorkerMain";
    static final String SAVE_NAME = "联机";
    /** 假 token（仅泄漏检测；不触网、不真实凭据）。 */
    static final String TOKEN_CANARY = "ghp_ARCHIVEcanary7f3a9c1e5b2d4f60a1b2c3d4e5";
    /** 小仓库默认额外文件数（使分片计划 ≥4 片，配合 --chunk-bytes 120）。 */
    static final int DEFAULT_EXTRA_FILES = 10;

    private ArchiveReopenSupport() {
    }

    /** 一次独立验收夹具。 */
    record Fixture(Path caseDir, Path gameDir, Path bare, Path saveDir, String saveName,
                   Path pushLog, Path limitFile, Path rejectLog, Path tokenFile, String initialSha) {
    }

    record WorkerProc(Process process, Path console, String commandLine, long startedNanos) {
    }

    static Path projectDir() {
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    static Path mainClassesDir() {
        // 可选：用候选 jar 作为 worker 子进程的 classpath（jar 级独立 CLI 测试；gradle 测试自身仍从 build/classes 加载）。
        String override = System.getenv("SAVESYNC_ARCHIVE_CLASSPATH");
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("SAVESYNC_ARCHIVE_CLASSPATH 指向的 jar/目录不存在: " + p);
            }
            return p;
        }
        try {
            Path p = Path.of(ArchiveStore.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(p.resolve("dev/savesync/archive/ArchiveWorkerMain.class"))) {
                throw new IllegalStateException("未找到 ArchiveWorkerMain 编译产物: " + p);
            }
            return p;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("无法定位 main classes 目录", e);
        }
    }

    static String javaExe() {
        return Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    }

    /** 真实 workflow 文件内容（项目仓 `.github/workflows/savesync-archive.yml`）；缺失时用最小占位（测试只测文件在树/被保留）。 */
    static String workflowContent() {
        Path wf = projectDir().resolve(".github/workflows/savesync-archive.yml");
        if (Files.isRegularFile(wf)) {
            try {
                return Files.readString(wf, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // 回退占位。
            }
        }
        return "name: SaveSync Archive\non:\n  workflow_dispatch:\n    inputs:\n      target_sha:\n        required: true\n";
    }

    /** 默认额外小文件（每个约 30–40B，用于让 staging 切成多片）。 */
    static Map<String, String> smallExtraFiles(int count) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 1; i <= count; i++) {
            m.put(String.format("data/part-%02d.txt", i), "archive-data-" + i + "\n");
        }
        return m;
    }

    /**
     * 建一个“本地受管存档 → 本地 bare remote”的小仓库夹具（含真实 workflow 文件与 seq 文件，local==remote、clean）。
     *
     * @param caseName 用例名（决定 work 子目录）
     * @param seq      初始 savesync-archive-seq.txt 值
     * @param extra    额外文件（null → 默认 10 个小文件；空 map → 无）
     */
    static Fixture createFixture(String caseName, int seq, Map<String, String> extra) {
        Path caseDir = freshCaseDir("archive/" + caseName);
        Path gameDir = caseDir.resolve("game");
        Path bare = caseDir.resolve("remote.git");
        Path saveDir = gameDir.resolve("saves").resolve(SAVE_NAME);
        Path tokenFile = caseDir.resolve("..").resolve("archive-token-" + caseName + ".txt").normalize();
        try {
            Files.createDirectories(gameDir);
            Files.createDirectories(tokenFile.getParent());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        // token 文件（BOM+注释+值）；放在 caseDir 之外，便于 canary 泄漏扫描不误报 token 文件自身。
        writeText(tokenFile, "\uFEFF# fake archive token (canary only)\n" + TOKEN_CANARY + "\n");
        initBare(bare);
        initRepo(saveDir, "main");
        gitOk(saveDir, "config", "user.name", "SaveSync");
        gitOk(saveDir, "config", "user.email", "savesync@localhost");
        gitOk(saveDir, "config", "core.autocrlf", "false");
        writeText(saveDir.resolve("level.dat"), "archive-level-v" + seq + "\n");
        writeText(saveDir.resolve("region/r.0.0.mca"), "archive-region-data\n");
        writeText(saveDir.resolve("data/中文文件.txt"), "中文内容 archive\n");
        writeText(saveDir.resolve(".github/workflows/savesync-archive.yml"), workflowContent());
        writeText(saveDir.resolve("savesync-archive-seq.txt"), seq + "\n");
        Map<String, String> ex = extra == null ? smallExtraFiles(DEFAULT_EXTRA_FILES) : extra;
        for (Map.Entry<String, String> e : ex.entrySet()) {
            writeText(saveDir.resolve(e.getKey()), e.getValue());
        }
        String base = commitAll(saveDir, "seed: archive fixture seq=" + seq);
        gitOk(saveDir, "remote", "add", "origin", bare.toString());
        pushBranch(saveDir, bare, "main");
        // push-log/limit 文件由安装 update hook 初始化；初始 push 之后安装并清空，便于只观测 worker 的 push。
        Path pushLog = caseDir.resolve("push-log.txt");
        Path limitFile = caseDir.resolve("push-limit.txt");
        Path rejectLog = caseDir.resolve("push-reject-log.txt");
        installUpdateHook(bare, pushLog, limitFile, rejectLog);
        clearFile(pushLog);
        clearFile(rejectLog);
        return new Fixture(caseDir, gameDir, bare, saveDir, SAVE_NAME, pushLog, limitFile, rejectLog, tokenFile, base);
    }

    /** worker 公共参数（mock API + 本地 bare allowlist + 独立超时语义）。 */
    static List<String> workerArgs(Fixture f, ArchiveMockGitHub mock, String... extra) {
        List<String> a = new ArrayList<>();
        a.add("--game-dir"); a.add(f.gameDir().toAbsolutePath().toString());
        a.add("--parent-pid"); a.add("0");
        a.add("--no-parent-wait");
        a.add("--timeout-seconds"); a.add("180");
        a.add("--token-file"); a.add(f.tokenFile().toAbsolutePath().toString());
        a.add("--token-env"); a.add("SAVESYNC_ARCHIVE_TEST_UNUSED_ENV");
        a.add("--tray"); a.add("false");
        a.add("--workflow"); a.add("savesync-archive.yml");
        a.add("--api-base"); a.add(mock == null ? "http://127.0.0.1:1" : mock.baseUrl());
        a.add("--owner"); a.add("Owner");
        a.add("--repo"); a.add("Repo");
        a.add("--part-mib"); a.add("2");
        a.add("--chunk-bytes"); a.add("120");
        a.add("--poll-ms"); a.add("40");
        a.add("--allowed-remote"); a.add(f.bare().toAbsolutePath().toString());
        a.add("--allow-public-remote-sync"); a.add("false");
        a.add("--branch"); a.add("main");
        a.add("--dispatch-ref"); a.add("main");
        a.add("--log-file"); a.add(f.caseDir().resolve("worker.log").toAbsolutePath().toString());
        a.add("--dwell-seconds"); a.add("0");
        if (extra != null) {
            a.addAll(List.of(extra));
        }
        return a;
    }

    /** 启动独立 worker JVM（stdout/stderr 合并重定向到 caseDir/worker-console-<nano>.log）。 */
    static WorkerProc startWorker(Fixture f, ArchiveMockGitHub mock, String... extra) {
        return startWorkerRaw(f, workerArgs(f, mock, extra));
    }

    /** 用自定义参数列表启动 worker（如 D-04 需要去掉默认 --allowed-remote）。 */
    static WorkerProc startWorkerRaw(Fixture f, List<String> args) {
        Path console = f.caseDir().resolve("worker-console-" + System.nanoTime() + ".log");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(mainClassesDir().toString());
        cmd.add(WORKER_MAIN);
        cmd.addAll(args);
        String cmdLine = String.join(" ", cmd);
        if (cmdLine.contains(TOKEN_CANARY)) {
            throw new AssertionError("worker argv 不得包含 token 值");
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(f.caseDir().toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(console.toFile());
        Map<String, String> env = pb.environment();
        for (String key : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS",
                "SAVESYNC_GITHUB_TOKEN", "SAVESYNC_ARCHIVE_TEST_UNUSED_ENV"}) {
            env.remove(key);
        }
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_ASKPASS", "");
        env.put("LC_ALL", "C");
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 ArchiveWorkerMain: " + cmdLine, e);
        }
        return new WorkerProc(p, console, cmdLine, System.nanoTime());
    }

    static int awaitExit(Process p, long timeoutSeconds) throws InterruptedException {
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
            throw new AssertionError("worker 未在 " + timeoutSeconds + "s 内退出（已强制终止）");
        }
        return p.exitValue();
    }

    /** 轮询 op 直到满足条件；超时返回最后一次读到的 op（可能 null）。 */
    static ArchiveOp waitOp(Fixture f, long timeoutMs, Predicate<ArchiveOp> pred) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        ArchiveOp last = null;
        while (System.nanoTime() < deadline) {
            last = ArchiveStore.read(f.gameDir(), f.saveDir());
            if (last != null && pred.test(last)) {
                return last;
            }
            Thread.sleep(40L);
        }
        return last;
    }

    static ArchiveOp waitTerminal(Fixture f, long timeoutMs) throws InterruptedException {
        return waitOp(f, timeoutMs, o -> o.terminal());
    }

    /** worker 日志文本（caseDir/worker.log）。 */
    static String readLog(Fixture f) {
        return readText(f.caseDir().resolve("worker.log"));
    }

    /** 读文本；文件不存在返回空串（轮询等待 marker/counter 文件时用）。 */
    static String readTextQuiet(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** op state JSON 原文（断言字段名/脱敏）。 */
    static String readStateRaw(Fixture f) {
        return readText(ArchiveStore.opFile(f.gameDir(), f.saveDir()));
    }

    /** `git ls-remote <bare> <ref>` 的 SHA；不存在返回 null。 */
    static String lsRemoteRef(Fixture f, String ref) {
        Result r = git(f.caseDir(), "ls-remote", f.bare().toString(), ref);
        if (r.exitCode() != 0) {
            return null;
        }
        for (String line : r.output().split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            String[] p = t.split("\\s+");
            if (p.length >= 2 && p[1].equals(ref)) {
                return p[0];
            }
        }
        return null;
    }

    /** 所有临时 staging ref（refs/savesync-archive/*）的 SHA map。 */
    static Map<String, String> stagingRefs(Fixture f) {
        return stagingRefs(f.bare());
    }

    /** 指定 bare 的 staging refs（多存档队列测试用）。 */
    static Map<String, String> stagingRefs(Path bare) {
        Map<String, String> out = new LinkedHashMap<>();
        Result r = git(bare.toAbsolutePath().getParent(), "ls-remote", bare.toString(), "refs/savesync-archive/*");
        if (r.exitCode() != 0) {
            return out;
        }
        for (String line : r.output().split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            String[] p = t.split("\\s+");
            if (p.length >= 2 && p[1].startsWith("refs/savesync-archive/")) {
                out.put(p[1], p[0]);
            }
        }
        return out;
    }

    /** 读取 bare 中某分支（默认 main）的 seq 文件内容（缺失返回 -1）。 */
    static int remoteSeq(Fixture f, String branch) {
        Result r = git(f.caseDir(), "-C", f.bare().toString(), "show", branch + ":savesync-archive-seq.txt");
        if (r.exitCode() != 0) {
            return -1;
        }
        try {
            return Integer.parseInt(r.output().trim());
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** 收集 caseDir 内（排除 .git/objects 大文件）与 token 值相等的命中，断言 token 未落盘。 */
    static void assertNoTokenLeak(Fixture f, ArchiveMockGitHub mock) {
        assertNoTokenLeak(f, mock, true);
    }

    static void assertNoTokenLeak(Fixture f, ArchiveMockGitHub mock, boolean requireAuthHeader) {
        assertNoTokenLeak(f.caseDir(), f.tokenFile(), mock, requireAuthHeader);
    }

    /** 通用 canary 泄漏检测（ADOPT 等不调 API 的流程 mock 可为 null、requireAuth=false）。 */
    static void assertNoTokenLeak(Path caseDir, Path tokenFile, ArchiveMockGitHub mock, boolean requireAuthHeader) {
        List<String> hits = findStrings(caseDir, List.of(TOKEN_CANARY), true);
        if (!hits.isEmpty()) {
            throw new AssertionError("token canary 泄漏到文件: " + hits);
        }
        if (mock != null && requireAuthHeader) {
            boolean authed = mock.requests().stream().anyMatch(ArchiveMockGitHub.RequestRecord::hasAuth);
            if (!authed) {
                throw new AssertionError("mock 未收到带 Authorization 头的请求（token 文件未生效？）");
            }
        }
        if (tokenFile != null) {
            // token 文件本身只应是 caseDir 之外的独立文件（不应被复制/写入工作区或 state）。
            try {
                String tk = Files.isRegularFile(tokenFile) ? Files.readString(tokenFile, java.nio.charset.StandardCharsets.UTF_8) : "";
                if (tk.contains(TOKEN_CANARY) && tokenFile.startsWith(caseDir)) {
                    throw new AssertionError("token 文件不应位于 caseDir 内（夹具约定）: " + tokenFile);
                }
            } catch (IOException ignored) {
                // 忽略。
            }
        }
    }

    /** 通用清理重载（ADOPT 夹具直接传 caseDir/tokenFile）。 */
    static void cleanup(Path caseDir, Path tokenFile) {
        try {
            if (caseDir != null) {
                deleteTree(caseDir);
            }
        } catch (RuntimeException ignored) {
            // 清理失败不伪造结论。
        }
        try {
            if (tokenFile != null && Files.exists(tokenFile)) {
                Files.deleteIfExists(tokenFile);
            }
        } catch (IOException ignored) {
            // 忽略。
        }
    }

    /** 旧入口保留（基于 Fixture 的 canary 检查）。 */
    private static void assertNoTokenLeakLegacy(Fixture f, ArchiveMockGitHub mock, boolean requireAuthHeader) {
        List<String> hits = findStrings(f.caseDir(), List.of(TOKEN_CANARY), true);
        if (!hits.isEmpty()) {
            throw new AssertionError("token canary 泄漏到文件: " + hits);
        }
        String log = readLog(f);
        if (log.contains(TOKEN_CANARY)) {
            throw new AssertionError("worker 日志泄漏 token canary");
        }
        String state = readStateRaw(f);
        if (state.contains(TOKEN_CANARY)) {
            throw new AssertionError("op state JSON 泄漏 token canary");
        }
        // mock 只记录 hasAuth，不存 Authorization 值；确认至少一次 API 请求带认证头。
        boolean authed = mock != null && mock.requests().stream().anyMatch(ArchiveMockGitHub.RequestRecord::hasAuth);
        if (requireAuthHeader && !authed) {
            throw new AssertionError("mock 未收到带 Authorization 头的请求（token 文件未生效？）");
        }
    }

    /** 强制删除夹具目录（清只读 + 重试）；用于 finally。 */
    static void cleanup(Fixture f) {
        if (f == null) {
            return;
        }
        try {
            deleteTree(f.caseDir());
        } catch (RuntimeException ignored) {
            // 清理失败不伪造结论；E 盘小夹具残留可接受。
        }
        try {
            if (f.tokenFile() != null && Files.exists(f.tokenFile())) {
                Files.deleteIfExists(f.tokenFile());
            }
        } catch (IOException ignored) {
            // 忽略。
        }
    }
}
