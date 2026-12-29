package dev.savesync.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * core 单元/集成测试的轻量夹具：只用 JDK + 系统 git CLI，不依赖验收测试与 MC 类。
 *
 * <p>临时数据默认写 {@code E:/save-sync-mod-test/core-h/work}（可用系统属性
 * {@code savesync.core.test.root} 覆盖）；每个用例独立目录并在断言后由调用方清理。
 * 克隆显式 {@code -c core.autocrlf=false -c core.eol=lf}，避免本机系统 gitconfig
 * {@code core.autocrlf=true} 造成 CRLF 工作区误判。</p>
 */
final class CoreTestSupport {
    /**
     * 测试临时根（E 盘小夹具目录）。默认按 JVM 进程唯一（{@code work/run-<pid>-<millis>}），
     * 避免并发的 gradle 全量 / 独立 launcher / 多次运行共用同一目录互相删建夹具；用例结束即删各自 caseDir。
     * 可用系统属性 {@code savesync.core.test.root} 显式覆盖（例如需要固定目录归档证据时）。
     */
    static final Path ROOT = Path.of(System.getProperty("savesync.core.test.root", defaultRoot()))
            .toAbsolutePath().normalize();

    /**
     * 默认临时根：作者机器（Windows）用 E 盘的小夹具目录；其他平台（如 CI 的 Linux runner）用
     * {@code java.io.tmpdir}，避免把 {@code E:/...} 当成相对路径写进工作区。
     */
    private static String defaultRoot() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        String base = windows ? "E:/save-sync-mod-test/core-h/work"
                : System.getProperty("java.io.tmpdir", "/tmp") + "/savesync-core-tests";
        return base + "/run-" + ProcessHandle.current().pid() + "-" + System.currentTimeMillis();
    }

    /** 真实存档只读副本（仅用于取 64.62MiB sst 与非排除/排除分片验证）。 */
    static final Path REAL_SAVE = Path.of("E:/save-sync-save-copy/联机");

    /** 真实大 sst 在只读副本中的相对路径（voxy 受管排除目录）。 */
    static final String VOXY_SST_REL = "voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000323.sst";

    /** 真实大 sst 字节数。 */
    static final long BIG_SST_SIZE = 67_762_129L;

    /** 真实大 sst SHA-256。 */
    static final String BIG_SST_SHA = "5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d";

    private CoreTestSupport() {
    }

    /** 命令结果。 */
    record Result(int exitCode, String output) {
    }

    /** 状态机夹具：bare 远端 + seed + 两台设备克隆。 */
    record Fixture(Path caseDir, Path bare, Path seed, Path a, Path b, Path hookLog) {
    }

    /** 递归删除（用例清理）。 */
    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    // git 在 Windows 上可能把 .git/objects/pack/* 标为只读；先清只读再删，否则残留会让下次 clone 失败。
                    p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 清理尽力而为。
                }
            });
        } catch (IOException ignored) {
            // 清理尽力而为。
        }
    }

    /** 新建空用例目录（如 name="state/clean"）。 */
    static Path fresh(String name) {
        Path dir = ROOT.resolve(name).normalize();
        if (!dir.startsWith(ROOT)) {
            throw new IllegalArgumentException("用例目录越界: " + name);
        }
        deleteTree(dir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("创建用例目录失败: " + dir, e);
        }
        return dir;
    }

    /** 写 UTF-8 文本（自动建父目录）。 */
    static void write(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("写文件失败: " + file, e);
        }
    }

    /** 追加 UTF-8 文本。 */
    static void append(Path file, String text) {
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("追加文件失败: " + file, e);
        }
    }

    /** 读 UTF-8 文本。 */
    static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读文件失败: " + file, e);
        }
    }

    /** 执行系统 git（合并 stderr；UTF-8 解码；去除测试 JVM 的 GIT_* 覆盖，带非交互 env）。 */
    static Result git(Path cwd, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd.toFile());
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            for (String key : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                    "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS"}) {
                env.remove(key);
            }
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("GCM_INTERACTIVE", "never");
            env.put("GIT_ASKPASS", "");
            env.put("LC_ALL", "C");
            env.put("GIT_OPTIONAL_LOCKS", "0");
            Process process = pb.start();
            try (OutputStream os = process.getOutputStream()) {
                // 无 stdin。
                os.flush();
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) != -1) {
                    buf.write(b, 0, n);
                }
            }
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("git 超时: " + cmd);
            }
            return new Result(process.exitValue(), buf.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("无法执行 git: " + cmd, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 git 被中断: " + cmd, e);
        }
    }

    /** 断言 git 成功并返回去除首尾空白的输出（仅用于非二进制输出）。 */
    static String gitOk(Path cwd, String... args) {
        Result r = git(cwd, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + List.of(args) + "\n" + r.output());
        }
        return r.output().strip();
    }

    /** 断言 git 成功并返回原始输出（保留尾换行/二进制文本，不 strip）。 */
    static String gitRaw(Path cwd, String... args) {
        Result r = git(cwd, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + List.of(args) + "\n" + r.output());
        }
        return r.output();
    }

    static void initBare(Path bare) {
        try {
            Files.createDirectories(bare);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(bare, "init", "-q", "--bare", "--initial-branch=main");
        gitOk(bare, "config", "core.quotepath", "false");
    }

    static void configureLocal(Path repo) {
        gitOk(repo, "config", "user.name", "Core Test Oracle");
        gitOk(repo, "config", "user.email", "oracle@localhost");
        gitOk(repo, "config", "core.autocrlf", "false");
        gitOk(repo, "config", "core.quotepath", "false");
        gitOk(repo, "config", "core.safecrlf", "false");
        gitOk(repo, "config", "commit.gpgsign", "false");
        gitOk(repo, "config", "tag.gpgsign", "false");
    }

    static void initRepo(Path repo, String branch) {
        try {
            Files.createDirectories(repo);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(repo, "init", "-q", "-b", branch);
        configureLocal(repo);
    }

    /** 克隆 bare（强制 LF，避免系统 autocrlf 污染夹具）并配置本地 identity。 */
    static void cloneRepo(Path bare, Path dest) {
        try {
            if (dest.getParent() != null) {
                Files.createDirectories(dest.getParent());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(ROOT, "-c", "core.autocrlf=false", "-c", "core.eol=lf", "clone", "-q", bare.toString(), dest.toString());
        configureLocal(dest);
    }

    static String commitAll(Path repo, String message) {
        gitOk(repo, "add", "-A");
        gitOk(repo, "commit", "-q", "-m", message);
        return head(repo);
    }

    static void pushBranch(Path repo, Path bare, String branch) {
        gitOk(repo, "push", "-q", bare.toString(), "HEAD:refs/heads/" + branch);
    }

    static String head(Path repo) {
        return gitOk(repo, "rev-parse", "HEAD");
    }

    static String remoteHead(Path bare, String branch) {
        Result r = git(bare, "rev-parse", "--verify", "-q", "refs/heads/" + branch);
        return r.exitCode() == 0 ? r.output().strip() : null;
    }

    static int commitCount(Path repo) {
        return Integer.parseInt(gitOk(repo, "rev-list", "--count", "HEAD"));
    }

    static List<String> trackedFiles(Path repo) {
        String out = gitRaw(repo, "ls-files", "-z");
        List<String> list = new ArrayList<>();
        for (String p : out.split("\u0000", -1)) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        return list;
    }

    /** 远端某 ref 的树路径列表（`git ls-tree -r --name-only -z`）。 */
    static List<String> treePaths(Path bare, String ref) {
        String out = gitRaw(bare, "ls-tree", "-r", "--name-only", "-z", ref);
        List<String> list = new ArrayList<>();
        for (String p : out.split("\u0000", -1)) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        return list;
    }

    static List<String> stashList(Path repo) {
        String out = git(repo, "stash", "list").output();
        List<String> list = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                list.add(line.strip());
            }
        }
        return list;
    }

    /** 工作区文件快照（相对路径→size|mtime秒|sha256），忽略 .git 与 session.lock（卫兵探测可创建 0 字节占位）。 */
    static Map<String, String> snapshotWorktree(Path repo) {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(repo)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String rel = repo.relativize(p).toString().replace('\\', '/');
                if (rel.equals(".git") || rel.startsWith(".git/") || rel.equals("session.lock")) {
                    continue;
                }
                out.put(rel, Files.size(p) + "|" + sha256(p));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException("sha256 失败: " + file, e);
        }
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 文件/目录 mtime 或内容指纹（不做断言，仅记录）。 */
    static String indexHash(Path repo) {
        return sha256(repo.resolve(".git").resolve("index"));
    }

    /** 把文件 mtime 调到过去再调回未来，制造 stat 缓存失配（触发 git 的 opportunistic index refresh）。 */
    static void ageThenTouch(Path file, long seconds) {
        try {
            FileTime old = FileTime.fromMillis(System.currentTimeMillis() - seconds * 1000L);
            Files.setLastModifiedTime(file, old);
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 安装 bare 的 update hook：存在 {@code <bare>/reject.flag} 时拒绝所有 push；或存在
     * {@code <bare>/reject-after.txt}（内容为整数 N 且当前 push-log 行数 &gt;= N）时拒绝；否则记录到
     * push-log.txt。用于验证“push 失败保留本地提交 + 补推/重试”场景。
     */
    static void installUpdateHook(Path bare) {
        String script = "#!/bin/sh\n"
                + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "LOG=\"$BASE/push-log.txt\"\n"
                + "if [ -f \"$BASE/reject.flag\" ]; then\n"
                + "  echo \"core-test-hook: rejected push\" >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "if [ -f \"$BASE/reject-after.txt\" ]; then\n"
                + "  LIM=$(tr -d '\\r\\n ' < \"$BASE/reject-after.txt\")\n"
                + "  N=0\n"
                + "  if [ -f \"$LOG\" ]; then N=$(wc -l < \"$LOG\" | tr -d ' '); fi\n"
                + "  if [ -n \"$LIM\" ] && [ \"$N\" -ge \"$LIM\" ]; then\n"
                + "    echo \"core-test-hook: rejected push (accepted=$N limit=$LIM)\" >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                + "printf '%s %s %s\\n' \"$2\" \"$3\" \"$1\" >> \"$LOG\"\n"
                + "exit 0\n";
        Path hook = bare.resolve("hooks").resolve("update");
        write(hook, script);
        makeExecutable(hook);
        try {
            Files.deleteIfExists(bare.resolve("push-log.txt"));
            Files.deleteIfExists(bare.resolve("reject.flag"));
            Files.deleteIfExists(bare.resolve("reject-after.txt"));
        } catch (IOException ignored) {
            // 忽略。
        }
    }

    /**
     * 给测试用 git hook 加可执行位：Windows 上 git 不依赖 exec 位（hook 总能跑），
     * 但 Linux/macOS 要求 {@code hooks/update} 可执行，否则 push 成功却完全不写 push-log，
     * 导致夹具断言误报。POSIX 上设为 rwxr-xr-x；其他平台回退到 {@code setExecutable}（no-op 安全）。
     */
    static void makeExecutable(Path file) {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(file,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        } catch (IOException | RuntimeException e) {
            // 回退：best-effort
            file.toFile().setExecutable(true, false);
        }
    }

    /** 读取 push 记录（old new ref）。 */
    static List<String[]> readPushLog(Path bare) {
        Path log = bare.resolve("push-log.txt");
        List<String[]> rows = new ArrayList<>();
        if (!Files.exists(log)) {
            return rows;
        }
        for (String line : read(log).split("\\R")) {
            String t = line.strip();
            if (!t.isEmpty()) {
                rows.add(t.split("\\s+"));
            }
        }
        return rows;
    }

    /** 默认测试配置：允许本地 bare；小等待；默认分片阈值（40MiB/20MiB）与默认批次上限。 */
    static SyncConfig.Builder config(Path repo, Path bare) {
        return SyncConfig.builder(repo)
                .branch("main")
                .allowedRemotes(List.of(bare.toString()))
                .pushBlockedRemotes(List.of())
                .allowPublicRemoteSync(false)
                .tokenSupplier(null)
                .authorName("Core Test SUT")
                .authorEmail("sut@localhost")
                .gitTimeoutSeconds(90)
                .fetchTimeoutSeconds(90)
                .pushTimeoutSeconds(180)
                .lockWaitMillis(400);
    }

    /** 建状态机夹具：bare + seed（4 个基础文件）+ a/b 克隆；返回后 push-log 清空。 */
    static Fixture fixture(String name) {
        Path caseDir = fresh("state/" + name);
        Path bare = caseDir.resolve("remote.git");
        initBare(bare);
        installUpdateHook(bare);
        Path seed = caseDir.resolve("seed");
        initRepo(seed, "main");
        write(seed.resolve("level.dat"), "base-level\n");
        write(seed.resolve("region/r.0.0.mca"), "base-region\n");
        write(seed.resolve("playerdata/p.dat"), "base-player\n");
        write(seed.resolve("notes.txt"), "line1\nline2\nline3\n");
        commitAll(seed, "seed: base save");
        gitOk(seed, "remote", "add", "origin", bare.toString());
        pushBranch(seed, bare, "main");
        Path a = caseDir.resolve("device-a");
        Path b = caseDir.resolve("device-b");
        cloneRepo(bare, a);
        cloneRepo(bare, b);
        try {
            Files.deleteIfExists(bare.resolve("push-log.txt"));
        } catch (IOException ignored) {
            // 忽略。
        }
        return new Fixture(caseDir, bare, seed, a, b, bare.resolve("push-log.txt"));
    }

    /** 在设备 a 上写文件并提交推送到 bare，返回新远端提交。 */
    static String remoteCommit(Fixture f, String path, String content, String message) {
        write(f.a.resolve(path), content);
        return remoteCommit(f, message);
    }

    static String remoteCommit(Fixture f, String message) {
        String sha = commitAll(f.a, message);
        pushBranch(f.a, f.bare, "main");
        return sha;
    }

    /** 清空 push 观测日志。 */
    static void clearPushLog(Fixture f) {
        try {
            Files.deleteIfExists(f.hookLog);
        } catch (IOException ignored) {
            // 忽略。
        }
    }

    static Map<String, String> mapOf(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
