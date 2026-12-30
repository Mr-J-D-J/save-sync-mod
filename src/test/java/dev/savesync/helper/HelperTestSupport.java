package dev.savesync.helper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * helper 可执行 harness / 测试的独立夹具（只用 JDK + 系统 git CLI，不依赖 core 内部测试类）。
 *
 * <p>运行入口：{@link HelperHarnessMain}。临时夹具放 {@code E:/save-sync-mod-test/core-h/helper-work/run-<pid>-<millis>}，
 * 日志/state 证据放 {@code <project>/test-logs/helper/run-<timestamp>/}；每个场景结束删除自己的临时仓库。</p>
 */
final class HelperTestSupport {
    /** 内存采样（tag, workingSetMB, privateMB）；harness 结束写 memory-samples.txt。 */
    static final List<String> MEMORY_SAMPLES = Collections.synchronizedList(new ArrayList<>());

    static final Path PROJECT = Path.of(System.getProperty("savesync.helper.project.dir",
            System.getProperty("user.dir", "."))).toAbsolutePath().normalize();
    static final Path MAIN_CLASSES = Path.of(System.getProperty("savesync.helper.main.classes",
            PROJECT.resolve("build/classes/java/main").toString())).toAbsolutePath().normalize();
    static final Path ROOT = Path.of(System.getProperty("savesync.helper.test.root",
            "E:/save-sync-mod-test/core-h/helper-work/run-" + ProcessHandle.current().pid() + "-"
                    + System.currentTimeMillis())).toAbsolutePath().normalize();
    static final Path EVIDENCE_ROOT = Path.of(System.getProperty("savesync.helper.evidence.root",
            PROJECT.resolve("test-logs/helper").toString())).toAbsolutePath().normalize();

    private HelperTestSupport() {
    }

    /** 命令结果。 */
    record Result(int exitCode, String output) {
    }

    /** 小夹具：bare + seed + device-b（已克隆）。 */
    record Fixture(Path caseDir, Path bare, Path seed, Path b) {
    }

    static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();
    }

    static String testClassesDir() {
        try {
            return Path.of(HelperTestSupport.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath().normalize().toString();
        } catch (Exception ex) {
            throw new IllegalStateException("无法定位测试 classes 目录", ex);
        }
    }

    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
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

    static void append(Path file, String text) {
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("追加文件失败: " + file, e);
        }
    }

    static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读文件失败: " + file, e);
        }
    }

    static String readIfExists(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** 执行系统 git（合并 stderr；UTF-8；非交互；清掉测试 JVM 的 GIT_* 覆盖）。 */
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

    static String gitOk(Path cwd, String... args) {
        Result r = git(cwd, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + List.of(args) + "\n" + r.output());
        }
        return r.output().strip();
    }

    static String gitRaw(Path cwd, String... args) {
        Result r = git(cwd, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + List.of(args) + "\n" + r.output());
        }
        return r.output();
    }

    static void makeExecutable(Path file) {
        try {
            file.toFile().setExecutable(true, false);
            file.toFile().setReadable(true, false);
        } catch (RuntimeException ignored) {
            // Windows 上无影响。
        }
    }

    static String head(Path repo) {
        return gitOk(repo, "rev-parse", "HEAD");
    }

    static String remoteHead(Path bare, String branch) {
        Result r = git(bare, "rev-parse", "--verify", "-q", "refs/heads/" + branch);
        return r.exitCode() == 0 ? r.output().strip() : null;
    }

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

    /** 创建 bare（main）+ seed（4 个基础文件）+ device-b 克隆；返回后 b 工作区干净、HEAD==origin/main。 */
    static Fixture fixture(String name) {
        Path caseDir = ROOT.resolve(name);
        deleteTree(caseDir);
        Path bare = caseDir.resolve("remote.git");
        Path seed = caseDir.resolve("seed");
        Path b = caseDir.resolve("device-b");
        try {
            Files.createDirectories(bare);
            Files.createDirectories(seed);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(bare, "init", "-q", "--bare", "--initial-branch=main");
        gitOk(bare, "config", "core.quotepath", "false");
        gitOk(seed, "init", "-q", "-b", "main");
        configureLocal(seed);
        write(seed.resolve("level.dat"), "base-level\n");
        write(seed.resolve("region/r.0.0.mca"), "base-region\n");
        write(seed.resolve("playerdata/p.dat"), "base-player\n");
        write(seed.resolve("notes.txt"), "line1\nline2\nline3\n");
        gitOk(seed, "add", "-A");
        gitOk(seed, "commit", "-q", "-m", "seed: base save");
        gitOk(seed, "remote", "add", "origin", bare.toString());
        gitOk(seed, "push", "-q", bare.toString(), "HEAD:refs/heads/main");
        gitOk(ROOT, "-c", "core.autocrlf=false", "-c", "core.eol=lf", "clone", "-q", bare.toString(), b.toString());
        configureLocal(b);
        return new Fixture(caseDir, bare, seed, b);
    }

    private static void configureLocal(Path repo) {
        gitOk(repo, "config", "user.name", "Helper Harness Oracle");
        gitOk(repo, "config", "user.email", "oracle@localhost");
        gitOk(repo, "config", "core.autocrlf", "false");
        gitOk(repo, "config", "core.quotepath", "false");
        gitOk(repo, "config", "core.safecrlf", "false");
        gitOk(repo, "config", "commit.gpgsign", "false");
        gitOk(repo, "config", "tag.gpgsign", "false");
    }

    /**
     * 安装 slow pre-receive：存在 slow.flag 时，第 1 次 push 放行（slow.count=1），之后每次 push 写 slow.started →
     * sleep {@code sleepSeconds} → 写 slow.finished → exit 1 拒绝（不改远端）。用于“首批已推、第二批慢推被取消”。
     */
    static void installSlowPreReceive(Fixture f, int sleepSeconds) {
        Path hook = f.bare().resolve("hooks").resolve("pre-receive");
        String script = "#!/bin/sh\n"
                + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "if [ -f \"$BASE/slow.flag\" ]; then\n"
                + "  N=0\n"
                + "  if [ -f \"$BASE/slow.count\" ]; then N=$(cat \"$BASE/slow.count\"); fi\n"
                + "  if [ \"$N\" -ge 1 ]; then\n"
                + "    touch \"$BASE/slow.started\"\n"
                + "    sleep " + sleepSeconds + "\n"
                + "    touch \"$BASE/slow.finished\"\n"
                + "    echo \"helper-harness-hook: slow reject\" >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "  echo 1 > \"$BASE/slow.count\"\n"
                + "fi\n"
                + "exit 0\n";
        write(hook, script);
        makeExecutable(hook);
    }

    /** 安装 reject-all pre-receive：存在 reject.flag 时拒绝一切 push（exit 1）。 */
    static void installRejectAll(Fixture f) {
        Path hook = f.bare().resolve("hooks").resolve("pre-receive");
        write(hook, "#!/bin/sh\nBASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "if [ -f \"$BASE/reject.flag\" ]; then\n"
                + "  echo \"helper-harness-hook: reject-all\" >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "exit 0\n");
        makeExecutable(hook);
    }

    /** 启动 dummy 长睡眠父进程（Java sleep ms 后自然退出）；返回 Process。 */
    static Process startDummyParent(long sleepMillis) {
        try {
            List<String> cmd = List.of(javaBin(), "-cp", MAIN_CLASSES + java.io.File.pathSeparator + testClassesDir(),
                    "dev.savesync.helper.DummyParent", Long.toString(sleepMillis));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(PROJECT.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            return pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 dummy 父进程", e);
        }
    }

    /** 启动一个已退出的进程并返回其 PID（用于“父进程已死”场景）。 */
    static long deadPid() {
        Process p = startDummyParent(50L);
        try {
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return p.pid();
    }

    /** helper 子进程句柄。 */
    static final class HelperProc {
        final Process process;
        final Path logFile;
        final Path stdoutFile;

        HelperProc(Process process, Path logFile, Path stdoutFile) {
            this.process = process;
            this.logFile = logFile;
            this.stdoutFile = stdoutFile;
        }

        long pid() {
            return process.pid();
        }

        boolean alive() {
            return process.isAlive();
        }

        /** 等退出（超时则强杀并返回 -1）。 */
        int awaitExit(long timeoutMs) {
            try {
                if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    return process.exitValue();
                }
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                return -1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                return -1;
            }
        }

        void kill() {
            process.destroyForcibly();
        }

        String log() {
            return readIfExists(logFile);
        }
    }

    /**
     * 启动 helper 独立进程（仅 main classes 的 classpath；验证零 MC/外部依赖）。
     *
     * @param logFile  helper --log-file（同时 stdout 重定向到同名 .stdout.txt）
     * @param args     不含 --log-file 的 helper 参数
     * @param extraEnv 额外环境变量（可 null）
     * @return 进程句柄
     */
    static HelperProc startHelper(Path logFile, List<String> args, Map<String, String> extraEnv) {
        try {
            if (logFile.getParent() != null) {
                Files.createDirectories(logFile.getParent());
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin());
            // 默认用紧凑 JVM 参数（与模组 launcher 一致：16m 初始堆 / 64m 最大堆 / 64m metaspace / SerialGC /
            // C1-only）；可用 -Dsavesync.helper.jvm.args 覆盖（空格分隔）。用于验证 64m 堆下 helper+journal+托盘不 OOM。
            String jvmArgs = System.getProperty("savesync.helper.jvm.args",
                    "-Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1");
            for (String a : jvmArgs.trim().split("\\s+")) {
                if (!a.isEmpty()) {
                    cmd.add(a);
                }
            }
            cmd.add("-Dfile.encoding=UTF-8");
            cmd.add("-cp");
            cmd.add(MAIN_CLASSES.toString());
            cmd.add("dev.savesync.helper.PushHelperMain");
            cmd.addAll(args);
            cmd.add("--log-file");
            cmd.add(logFile.toString());
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(PROJECT.toFile());
            pb.redirectErrorStream(true);
            Path stdout = logFile.resolveSibling(logFile.getFileName().toString() + ".stdout.txt");
            pb.redirectOutput(stdout.toFile());
            Map<String, String> env = pb.environment();
            env.remove("SAVESYNC_GITHUB_TOKEN");
            if (extraEnv != null) {
                env.putAll(extraEnv);
            }
            Process p = pb.start();
            return new HelperProc(p, logFile, stdout);
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 helper: " + args, e);
        }
    }

    /** 轮询条件（50ms 间隔）；超时返回 false。 */
    static boolean waitFor(BooleanSupplier cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (cond.getAsBoolean()) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // 过渡态读取失败视为未满足。
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        try {
            return cond.getAsBoolean();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 读取进程工作集/私有内存（MB）：Windows 用 PowerShell Get-Process；Linux 读 /proc/&lt;pid&gt;/status；
     * 失败返回 -1（不抛）。
     */
    static long[] processMemoryMb(long pid) {
        long ws = -1;
        long priv = -1;
        try {
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                        "$p=Get-Process -Id " + pid + " -ErrorAction SilentlyContinue; if($p){ "
                                + "[math]::Round($p.WorkingSet64/1MB) ; [math]::Round($p.PrivateMemorySize64/1MB) }");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor(8, TimeUnit.SECONDS);
                String[] parts = out.trim().split("\\R");
                if (parts.length >= 2) {
                    ws = Long.parseLong(parts[0].trim());
                    priv = Long.parseLong(parts[1].trim());
                }
            } else {
                Path status = Path.of("/proc/" + pid + "/status");
                if (Files.isRegularFile(status)) {
                    for (String line : Files.readAllLines(status)) {
                        if (line.startsWith("VmRSS:")) {
                            ws = Long.parseLong(line.replaceAll("[^0-9]", "")) / 1024L;
                        } else if (line.startsWith("VmData:") || line.startsWith("RssAnon:")) {
                            // 仅作参考；私有内存近似取 VmData 或 RssAnon。
                            long v = Long.parseLong(line.replaceAll("[^0-9]", "")) / 1024L;
                            if (priv < 0 || "VmData:".equals(line.substring(0, Math.min(line.length(), 7)))) {
                                priv = v;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 采样失败返回 -1。
        }
        return new long[]{ws, priv};
    }

    /** 采样 helper 进程内存并记入 MEMORY_SAMPLES（也打印）。 */
    static void sampleMemory(String tag, long pid) {
        long[] m = processMemoryMb(pid);
        String line = tag + " pid=" + pid + " workingSetMB=" + m[0] + " privateMB=" + m[1];
        MEMORY_SAMPLES.add(line);
        System.out.println("[MEM] " + line);
    }

    static Map<String, String> env(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
