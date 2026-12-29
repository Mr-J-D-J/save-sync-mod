package dev.savesync.acceptance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 独立验收测试的公共工具（不依赖生产 core 的 Git/哈希实现）。
 *
 * <p>本类只使用 JDK 标准库与系统 git CLI：创建本地仓库/裸仓、安装测试用 update hook、
 * 独立计算 SHA-256、目录快照、读取 git 状态作为 oracle。生产代码只通过契约公开 API 调用。</p>
 */
public final class AcceptanceSupport {
    /** 测试临时数据根（E 盘；绝不指向 D 盘原始存档）。 */
    public static final Path TEST_ROOT = Path.of(System.getProperty("savesync.acceptance.root", "E:/save-sync-mod-test"))
            .toAbsolutePath().normalize();
    /** 每次运行的工作目录（用例内可清理/重建）。 */
    public static final Path WORK_ROOT = TEST_ROOT.resolve("work");
    /** 真实存档只读副本（绝不写入）。 */
    public static final Path SAVE_COPY = Path.of("E:/save-sync-save-copy/联机");
    /** 真实子集参考仓（只读；测试写操作一律复制到 WORK_ROOT）。 */
    public static final Path LARGE_TEST = Path.of("E:/save-sync-large-test");
    /** 真实子集数据目录（只读）。 */
    public static final Path LARGE_TEST_DATA = LARGE_TEST.resolve("data/联机");

    /** 需求指定大文件相对存档根的路径（默认被 voxy 排除，不用于分片）。 */
    public static final String VoxySstRel = "voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000323.sst";
    /** 同一大文件放到非排除路径后的相对路径（用于分片验收）。 */
    public static final String ChunkSstRel = "bigdata/000323.sst";
    /** 真实大文件字节数（实测；prompt 文本中的 64,762,129 为笔误）。 */
    public static final long SST_SIZE = 67_762_129L;
    /** 真实大文件 SHA-256（独立 Get-FileHash 与测试内 MessageDigest 双重核对）。 */
    public static final String SST_SHA256 = "5d1a7f251e49b90b118b23b54235b7a868fb4f91a8c6af98150e37930e1ba47d";
    /** 默认单块上限 20 MiB。 */
    public static final long CHUNK_SIZE = 20L * 1024 * 1024;
    /** 默认分片阈值 40 MiB。 */
    public static final long CHUNK_THRESHOLD = 40L * 1024 * 1024;

    private AcceptanceSupport() {
    }

    // ------------------------------------------------------------------
    // 进程执行（git CLI）
    // ------------------------------------------------------------------

    /** 命令执行结果（stdout+stderr 合并，UTF-8 解码）。 */
    public record Result(int exitCode, String output) {
    }

    /** 执行任意命令（合并 stderr 到 stdout，UTF-8 解码）。 */
    public static Result exec(Path cwd, List<String> command, Map<String, String> extraEnv, byte[] stdin, long timeoutSeconds) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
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
            if (extraEnv != null) {
                env.putAll(extraEnv);
            }
            Process process = pb.start();
            try (OutputStream os = process.getOutputStream()) {
                if (stdin != null) {
                    os.write(stdin);
                }
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = process.getInputStream()) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) != -1) {
                        buf.write(b, 0, n);
                    }
                } catch (IOException ignored) {
                    // 进程被销毁/流关闭时忽略。
                }
            }, "acceptance-git-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                reader.join(2000);
                throw new IllegalStateException("命令超时(" + timeoutSeconds + "s): " + String.join(" ", command));
            }
            reader.join(5000);
            return new Result(process.exitValue(), buf.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("无法执行命令: " + String.join(" ", command), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待命令被中断: " + String.join(" ", command), e);
        }
    }

    /** 执行 git 命令（不抛异常，允许失败）。工作目录 cwd 可为任意仓库/裸仓。 */
    public static Result git(Path cwd, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));
        return exec(cwd, cmd, null, null, 900);
    }

    /** 执行 git 命令（不抛异常），附加环境变量。 */
    public static Result gitEnv(Path cwd, Map<String, String> env, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));
        return exec(cwd, cmd, env, null, 900);
    }

    /** 执行 git 并断言退出码 0；返回去除首尾空白的 stdout（合并输出）。 */
    public static String gitOk(Path cwd, String... args) {
        Result r = git(cwd, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + Arrays.toString(args)
                    + " cwd=" + cwd + "\n----- output -----\n" + r.output());
        }
        return r.output().strip();
    }

    /** 执行 git 并断言退出码 0，附加环境变量。 */
    public static String gitOkEnv(Path cwd, Map<String, String> env, String... args) {
        Result r = gitEnv(cwd, env, args);
        if (r.exitCode() != 0) {
            throw new AssertionError("git 失败 exit=" + r.exitCode() + " args=" + Arrays.toString(args)
                    + " cwd=" + cwd + "\n----- output -----\n" + r.output());
        }
        return r.output().strip();
    }

    // ------------------------------------------------------------------
    // 哈希与文本
    // ------------------------------------------------------------------

    /** 独立计算文件 SHA-256（小写 hex）。 */
    public static String sha256(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[1024 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return hex(md.digest());
        } catch (IOException e) {
            throw new IllegalStateException("无法计算 SHA-256: " + file, e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 独立计算字节数组 SHA-256（小写 hex）。 */
    public static String sha256(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    public static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    public static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败: " + file, e);
        }
    }

    public static void writeText(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("写入失败: " + file, e);
        }
    }

    public static void writeBytes(Path file, byte[] data) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, data);
        } catch (IOException e) {
            throw new IllegalStateException("写入失败: " + file, e);
        }
    }

    public static void appendText(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, text, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("追加失败: " + file, e);
        }
    }

    // ------------------------------------------------------------------
    // 文件系统工具
    // ------------------------------------------------------------------

    /**
     * 清掉 Windows 只读属性（Git 的 loose object / pack 在 Windows 上通常是只读文件，直接删除会抛
     * AccessDeniedException）。失败时忽略——删除阶段会重试并给出真实错误。
     */
    private static void clearReadOnly(Path p) {
        try {
            Files.setAttribute(p, "dos:readonly", false);
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            try {
                p.toFile().setWritable(true);
            } catch (RuntimeException ignoredToo) {
                // 尽力而为
            }
        }
    }

    /** 递归删除（清只读属性 + 对 Windows 短暂锁做重试）；目标不存在时忽略。 */
    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        for (int attempt = 0; attempt < 8; attempt++) {
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        clearReadOnly(file);
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                        clearReadOnly(file);
                        throw exc; // 交给外层重试（可能是目录；不能跳过其子树）
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                        clearReadOnly(dir);
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
                return;
            } catch (IOException e) {
                if (attempt == 7) {
                    throw new IllegalStateException("删除目录失败: " + root, e);
                }
                try {
                    Thread.sleep(200L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("删除目录被中断: " + root, ie);
                }
            }
        }
    }

    /**
     * 清理并重建一个用例工作目录（只允许在 E:\save-sync-mod-test\work 下）。
     * 目录按运行 ID 隔离（work/&lt;runId&gt;/&lt;suite&gt;/&lt;case&gt;），避免并发验收运行互相删目录。
     */
    public static Path freshCaseDir(String name) {
        String run = System.getenv("SAVESYNC_ACCEPTANCE_RUN");
        if (run == null || run.isBlank()) {
            run = "pid-" + ProcessHandle.current().pid();
        }
        run = run.replaceAll("[^A-Za-z0-9._-]", "_");
        Path base = WORK_ROOT.resolve(run).normalize();
        Path dir = base.resolve(name).normalize();
        if (!dir.startsWith(WORK_ROOT) || !dir.startsWith(base)) {
            throw new IllegalArgumentException("用例目录越界: " + dir);
        }
        deleteTree(dir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("创建用例目录失败: " + dir, e);
        }
        return dir;
    }

    /** 复制整棵目录树（保留属性；不复制符号链接目标）。 */
    public static void copyTree(Path src, Path dst) {
        try (Stream<Path> stream = Files.walk(src)) {
            for (Path p : stream.collect(Collectors.toList())) {
                Path rel = src.relativize(p);
                Path target = dst.resolve(rel.toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    if (target.getParent() != null) {
                        Files.createDirectories(target.getParent());
                    }
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("复制目录失败: " + src + " -> " + dst, e);
        }
    }

    /** 复制单个文件（自动创建父目录；保留属性）。 */
    public static void copyFile(Path src, Path dst) {
        try {
            if (dst.getParent() != null) {
                Files.createDirectories(dst.getParent());
            }
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        } catch (IOException e) {
            throw new IllegalStateException("复制文件失败: " + src + " -> " + dst, e);
        }
    }

    /** 在只读存档副本中递归挑选第一个满足大小范围与后缀的文件（找不到返回 null）。 */
    public static Path pickFile(Path root, String suffix, long minSize, long maxSize) {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> suffix == null || p.getFileName().toString().endsWith(suffix))
                    .filter(p -> {
                        try {
                            long size = Files.size(p);
                            return size >= minSize && size <= maxSize;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .sorted(Comparator.comparing(Path::toString))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            throw new IllegalStateException("扫描样本文件失败: " + root, e);
        }
    }

    // ------------------------------------------------------------------
    // 目录快照（before/after 不变性）
    // ------------------------------------------------------------------

    /**
     * 生成目录快照：所有文件（含隐藏）与目录的相对路径 → 指纹字符串。
     * 指纹：文件 {@code F|size|mtimeTicks|sha256}；目录 {@code D|mtimeTicks}。
     *
     * @param root             根目录
     * @param excludedPrefixes 相对路径前缀（正斜杠，如 ".git/"，或精确文件名），命中则跳过
     */
    public static Map<String, String> snapshot(Path root, String... excludedPrefixes) {
        Map<String, String> result = new TreeMap<>();
        if (!Files.exists(root)) {
            return result;
        }
        List<String> excluded = Arrays.asList(excludedPrefixes);
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path p : stream.collect(Collectors.toList())) {
                if (p.equals(root)) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                boolean skip = false;
                for (String ex : excluded) {
                    // 排除以 "/" 结尾的目录前缀时，目录自身（如 ".git"）也必须跳过：
                    // 否则任何 git 命令刷新 index/FETCH_HEAD 都会改 .git 目录 mtime，被误判为工作区变化。
                    if (rel.equals(ex) || rel.startsWith(ex)
                            || (ex.endsWith("/") && rel.equals(ex.substring(0, ex.length() - 1)))) {
                        skip = true;
                        break;
                    }
                }
                if (skip) {
                    continue;
                }
                if (Files.isDirectory(p)) {
                    long mtime = Files.getLastModifiedTime(p).toInstant().getEpochSecond();
                    result.put(rel, "D|" + mtime);
                } else if (Files.isRegularFile(p)) {
                    long size = Files.size(p);
                    long mtime = Files.getLastModifiedTime(p).toInstant().getEpochSecond();
                    result.put(rel, "F|" + size + "|" + mtime + "|" + sha256(p));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("生成快照失败: " + root, e);
        }
        return result;
    }

    /** 返回两份快照的差异描述（空列表表示完全一致）。 */
    public static List<String> diff(Map<String, String> before, Map<String, String> after) {
        List<String> diffs = new ArrayList<>();
        for (Map.Entry<String, String> e : before.entrySet()) {
            String b = e.getValue();
            String a = after.get(e.getKey());
            if (a == null) {
                diffs.add("REMOVED " + e.getKey() + " (was " + b + ")");
            } else if (!a.equals(b)) {
                diffs.add("CHANGED " + e.getKey() + " before=" + b + " after=" + a);
            }
        }
        for (Map.Entry<String, String> e : after.entrySet()) {
            if (!before.containsKey(e.getKey())) {
                diffs.add("ADDED " + e.getKey() + " (" + e.getValue() + ")");
            }
        }
        diffs.sort(String::compareTo);
        return diffs;
    }

    /** 断言两份快照完全一致，否则抛出包含前 40 条差异的 AssertionError。 */
    public static void assertUnchanged(String what, Map<String, String> before, Map<String, String> after) {
        List<String> diffs = diff(before, after);
        if (!diffs.isEmpty()) {
            StringBuilder sb = new StringBuilder(what + " 发生变化（" + diffs.size() + " 项）：\n");
            for (int i = 0; i < Math.min(40, diffs.size()); i++) {
                sb.append("  ").append(diffs.get(i)).append('\n');
            }
            throw new AssertionError(sb.toString());
        }
    }

    // ------------------------------------------------------------------
    // 仓库夹具
    // ------------------------------------------------------------------

    /** 初始化普通仓库（带本地 identity、autocrlf=false、quotepath=false；不改全局配置）。 */
    public static void initRepo(Path dir, String branch) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(dir, "init", "-q", "-b", branch);
        configureLocal(dir);
    }

    /** 设置仓库本地配置（不触碰全局配置）。 */
    public static void configureLocal(Path repo) {
        gitOk(repo, "config", "user.name", "Acceptance Oracle");
        gitOk(repo, "config", "user.email", "acceptance@localhost");
        gitOk(repo, "config", "core.autocrlf", "false");
        gitOk(repo, "config", "core.quotepath", "false");
        gitOk(repo, "config", "core.safecrlf", "false");
        gitOk(repo, "config", "commit.gpgsign", "false");
        gitOk(repo, "config", "tag.gpgsign", "false");
    }

    /** 初始化裸仓（默认分支 main）。 */
    public static void initBare(Path bare) {
        try {
            Files.createDirectories(bare);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        gitOk(bare, "init", "-q", "--bare", "--initial-branch=main");
        gitOk(bare, "config", "core.quotepath", "false");
    }

    /** 克隆 bare 到 dest，并配置本地 identity。 */
    public static void cloneRepo(Path bare, Path dest) {
        try {
            Path parent = dest.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        // 本机全局 core.autocrlf=true：若 clone 时不做覆盖，checkout 会把种子仓的 LF 转成 CRLF，
        // 而 configureLocal 随后写入 autocrlf=false，导致刚克隆的“干净”设备被 git 判为 4 个文件已修改
        // （B-01/B-03 等状态机用例全部被夹具污染）。clone 阶段显式关闭转换，保持逐字节一致。
        gitOk(WORK_ROOT, "-c", "core.autocrlf=false", "-c", "core.eol=lf", "clone", "-q", bare.toString(), dest.toString());
        configureLocal(dest);
    }

    /** 把某个工作目录的全部变化 add + commit（测试自己的操作，不经过生产代码）。 */
    public static String commitAll(Path repo, String message) {
        gitOk(repo, "add", "-A");
        gitOk(repo, "commit", "-q", "-m", message);
        return gitOk(repo, "rev-parse", "HEAD");
    }

    /** 把指定分支推送到 bare（测试夹具搭建用；不经过生产代码）。 */
    public static void pushBranch(Path repo, Path bare, String branch) {
        gitOk(repo, "push", "-q", bare.toString(), "HEAD:refs/heads/" + branch);
    }

    // ------------------------------------------------------------------
    // 裸仓 update hook（push 观测 + 失败注入）
    // ------------------------------------------------------------------

    /** 把 Windows 绝对路径转成 Git Bash 可用的 /e/... POSIX 形式。 */
    public static String msysPath(Path absolute) {
        String s = absolute.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (s.length() >= 2 && s.charAt(1) == ':') {
            String drive = s.substring(0, 1).toLowerCase();
            return "/" + drive + s.substring(2);
        }
        return s;
    }

    /**
     * 在 bare 仓库安装 update hook：成功接受的 push 追加一行 {@code old new ref} 到 pushLog；
     * 若 {@code limitFile} 存在且其中数字 ≤ 已接受次数，则拒绝并记录到 rejectLog（失败注入）。
     * hook 仅存在于测试夹具，不触碰用户全局配置。
     */
    public static void installUpdateHook(Path bare, Path pushLog, Path limitFile, Path rejectLog) {
        String script = "#!/bin/sh\n"
                + "ref=\"$1\"\n"
                + "old=\"$2\"\n"
                + "new=\"$3\"\n"
                + "LIMIT=\"" + msysPath(limitFile) + "\"\n"
                + "LOG=\"" + msysPath(pushLog) + "\"\n"
                + "REJ=\"" + msysPath(rejectLog) + "\"\n"
                + "if [ -f \"$LIMIT\" ]; then\n"
                + "  lim=$(tr -d '\\r\\n ' < \"$LIMIT\")\n"
                + "  n=0\n"
                + "  if [ -f \"$LOG\" ]; then n=$(wc -l < \"$LOG\" | tr -d ' '); fi\n"
                + "  if [ -n \"$lim\" ] && [ \"$n\" -ge \"$lim\" ]; then\n"
                + "    printf '%s %s %s\\n' \"$old\" \"$new\" \"$ref\" >> \"$REJ\"\n"
                + "    echo \"acceptance-hook: rejected push (accepted=$n limit=$lim)\" >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                + "printf '%s %s %s\\n' \"$old\" \"$new\" \"$ref\" >> \"$LOG\"\n"
                + "exit 0\n";
        Path hook = bare.resolve("hooks").resolve("update");
        writeText(hook, script);
        makeExecutable(hook);
    }

    /**
     * 给测试用 git hook 加可执行位：Linux/macOS 的 git 只执行带 exec 位的 hook（Windows 不依赖它）。
     * POSIX 上设为 rwxr-xr-x；其他平台回退到 {@code setExecutable}（no-op 安全）。
     */
    private static void makeExecutable(Path file) {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(file,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        } catch (IOException | RuntimeException e) {
            file.toFile().setExecutable(true, false);
        }
    }

    /** 读取 push 记录（old new ref）。 */
    public static List<String[]> readPushLog(Path pushLog) {
        List<String[]> rows = new ArrayList<>();
        if (!Files.exists(pushLog)) {
            return rows;
        }
        for (String line : readText(pushLog).split("\\R")) {
            String t = line.trim();
            if (!t.isEmpty()) {
                rows.add(t.split("\\s+"));
            }
        }
        return rows;
    }

    /** 清空 push 观测日志（保留 hook）。 */
    public static void clearFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // git 只读 oracle
    // ------------------------------------------------------------------

    /** 读取 bare 仓库 refs/heads/<branch> 指向的提交（不存在返回 null）。 */
    public static String remoteHead(Path bare, String branch) {
        Result r = git(bare, "rev-parse", "--verify", "-q", "refs/heads/" + branch);
        return r.exitCode() == 0 ? r.output().strip() : null;
    }

    /** 本地 HEAD 完整 SHA。 */
    public static String head(Path repo) {
        return gitOk(repo, "rev-parse", "HEAD");
    }

    /** 占位：独立计算“工作区应提交树”的 tree hash（临时 index，不碰真实 index）。 */
    public static String independentWorktreeTree(Path repo) {
        Path gitDir = Path.of(gitOk(repo, "rev-parse", "--absolute-git-dir"));
        Path tmp = gitDir.resolve("acceptance-oracle-index-" + java.util.UUID.randomUUID());
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_INDEX_FILE", tmp.toString());
        try {
            gitOkEnv(repo, env, "read-tree", "HEAD");
            gitOkEnv(repo, env, "add", "-A", "--", ".");
            return gitOkEnv(repo, env, "write-tree");
        } finally {
            try {
                Files.deleteIfExists(tmp);
                Files.deleteIfExists(Path.of(tmp.toString() + ".lock"));
            } catch (IOException ignored) {
                // 临时 index 清理失败不影响断言。
            }
        }
    }

    /** 返回 `git status --porcelain=v1 -z --untracked-files=all` 的非空条目（原始字符串）。 */
    public static List<String> statusEntries(Path repo) {
        Result r = git(repo, "-c", "status.renames=false", "status", "--porcelain=v1", "-z", "--untracked-files=all");
        if (r.exitCode() != 0) {
            throw new AssertionError("git status 失败: " + r.output());
        }
        List<String> out = new ArrayList<>();
        for (String part : r.output().split("\u0000", -1)) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    /** `git ls-files -z`：当前 index 中的路径（未跟踪/已删除不影响）。 */
    public static List<String> trackedInIndex(Path repo) {
        String out = gitOk(repo, "ls-files", "-z");
        List<String> list = new ArrayList<>();
        for (String p : out.split("\u0000", -1)) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        list.sort(String::compareTo);
        return list;
    }

    /** 树中全部路径（`git ls-tree -r -z --name-only <ref>`）。 */
    public static List<String> treePaths(Path repo, String ref) {
        String out = gitOk(repo, "ls-tree", "-r", "-z", "--name-only", ref);
        List<String> list = new ArrayList<>();
        for (String p : out.split("\u0000", -1)) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        list.sort(String::compareTo);
        return list;
    }

    /** 树中全部文件路径 → blob 字节数（`git ls-tree -r -l -z <ref>`，独立解析）。 */
    public static Map<String, Long> treeFiles(Path repo, String ref) {
        String out = gitOk(repo, "ls-tree", "-r", "-l", "-z", ref);
        Map<String, Long> map = new TreeMap<>();
        for (String entry : out.split("\u0000")) {
            if (entry.isEmpty()) {
                continue;
            }
            int tab = entry.indexOf('\t');
            if (tab < 0) {
                continue;
            }
            String[] meta = entry.substring(0, tab).trim().split("\\s+");
            if (meta.length < 4 || !"blob".equals(meta[1])) {
                continue;
            }
            String path = entry.substring(tab + 1);
            map.put(path, Long.parseLong(meta[3]));
        }
        return map;
    }

    /** 变更条目：状态（A/M/D/T/U）、路径、旧 blob、新 blob。 */
    public record ChangeInfo(String status, String path, String oldSha, String newSha) {
    }

    /** 两个提交之间的变更（`git diff-tree -r --no-commit-id --raw -z parent commit`）。 */
    public static List<ChangeInfo> diffChanges(Path repo, String parent, String commit) {
        String out = gitOk(repo, "diff-tree", "-r", "--no-commit-id", "--raw", "-z", parent, commit);
        String[] parts = out.split("\u0000", -1);
        List<ChangeInfo> list = new ArrayList<>();
        for (int i = 0; i + 1 < parts.length; i += 2) {
            String meta = parts[i].trim();
            String path = parts[i + 1];
            if (!meta.startsWith(":")) {
                continue;
            }
            String[] f = meta.substring(1).trim().split("\\s+");
            if (f.length < 5) {
                throw new IllegalStateException("无法解析 diff-tree raw 输出: " + meta);
            }
            list.add(new ChangeInfo(f[4], path, f[2], f[3]));
        }
        return list;
    }

    /** 提交日志（从旧到新）：`git rev-list --reverse --first-parent <range>`。 */
    public static List<String> revList(Path repo, String range) {
        String out = gitOk(repo, "rev-list", "--reverse", range);
        List<String> list = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                list.add(line.trim());
            }
        }
        return list;
    }

    /** 提交的父提交 SHA 列表。 */
    public static List<String> parents(Path repo, String commit) {
        String out = gitOk(repo, "rev-list", "--parents", "-n", "1", commit);
        String[] parts = out.trim().split("\\s+");
        return new ArrayList<>(Arrays.asList(parts).subList(1, parts.length));
    }

    /** stash 条目（`git stash list --format=%gd|%s`）。 */
    public static List<String> stashList(Path repo) {
        Result r = git(repo, "stash", "list", "--format=%gd|%s");
        if (r.exitCode() != 0) {
            throw new AssertionError("git stash list 失败: " + r.output());
        }
        List<String> out = new ArrayList<>();
        for (String line : r.output().split("\\R")) {
            if (!line.isBlank()) {
                out.add(line.trim());
            }
        }
        return out;
    }

    /** 从 stash 中读取某文件的原始内容（`git show stash@{n}:path`）。 */
    public static String stashFileContent(Path repo, int stashIndex, String path) {
        return gitOk(repo, "show", "stash@{" + stashIndex + "}:" + path);
    }

    /** 断言 a 是 b 的祖先（fast-forward 关系）。 */
    public static void assertAncestor(Path repo, String ancestor, String descendant, String what) {
        Result r = git(repo, "merge-base", "--is-ancestor", ancestor, descendant);
        if (r.exitCode() != 0) {
            throw new AssertionError(what + ": " + ancestor + " 不是 " + descendant + " 的祖先");
        }
    }

    /** 断言 a 与 b 没有任何祖先关系（diverged/不同历史）。 */
    public static void assertNoAncestorRelation(Path repo, String a, String b, String what) {
        if (git(repo, "merge-base", "--is-ancestor", a, b).exitCode() == 0
                || git(repo, "merge-base", "--is-ancestor", b, a).exitCode() == 0) {
            throw new AssertionError(what + ": " + a + " 与 " + b + " 存在祖先关系");
        }
    }

    // ------------------------------------------------------------------
    // 密钥扫描（只用于合成 canary 与日志审计）
    // ------------------------------------------------------------------

    /**
     * 在目录下的小文件中查找 ASCII 敏感串（≤ 8 MiB 文件；跳过 .git/objects 二进制）。
     * 返回命中的 `相对路径`（不返回命中内容，避免二次泄漏）。
     */
    public static List<String> findStrings(Path root, Collection<String> needles, boolean includeDotGit) {
        List<String> hits = new ArrayList<>();
        if (!Files.exists(root)) {
            return hits;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path p : stream.filter(Files::isRegularFile).collect(Collectors.toList())) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!includeDotGit && (rel.equals(".git") || rel.startsWith(".git/"))) {
                    continue;
                }
                if (rel.startsWith(".git/objects/")) {
                    continue;
                }
                try {
                    if (Files.size(p) > 8L * 1024 * 1024) {
                        continue;
                    }
                    String text = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                    for (String needle : needles) {
                        if (needle != null && needle.length() >= 4 && text.contains(needle)) {
                            hits.add(rel);
                            break;
                        }
                    }
                } catch (IOException ignored) {
                    // 不可读文件跳过。
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("扫描敏感串失败: " + root, e);
        }
        return hits;
    }

    // ------------------------------------------------------------------
    // 通用本地 bare + 双设备夹具（分片/排除/分批/init 测试复用）
    // ------------------------------------------------------------------

    /** 本地 bare + seed/device-a/device-b 夹具。 */
    public record RepoCase(Path caseDir, Path bare, Path seed, Path a, Path b,
                           Path pushLog, Path limitFile, Path rejectLog, String base) {
    }

    /**
     * 建一份本地 bare remote（origin 即为 E 盘本地路径，不触网），并创建：
     * bare、seed（含给定的 baseFiles 并推 main）、device-a、device-b 克隆；安装 update hook 并清空日志。
     */
    public static RepoCase createRepoCase(String suite, String name, Map<String, String> baseFiles) {
        Path caseDir = freshCaseDir(suite + "/" + name);
        Path bare = caseDir.resolve("remote.git");
        Path pushLog = caseDir.resolve("push-log.txt");
        Path limitFile = caseDir.resolve("push-limit.txt");
        Path rejectLog = caseDir.resolve("push-reject-log.txt");
        initBare(bare);
        installUpdateHook(bare, pushLog, limitFile, rejectLog);
        Path seed = caseDir.resolve("seed");
        initRepo(seed, "main");
        for (Map.Entry<String, String> e : baseFiles.entrySet()) {
            writeText(seed.resolve(e.getKey()), e.getValue());
        }
        String base = commitAll(seed, "seed: base save");
        gitOk(seed, "remote", "add", "origin", bare.toString());
        pushBranch(seed, bare, "main");
        Path a = caseDir.resolve("device-a");
        Path b = caseDir.resolve("device-b");
        cloneRepo(bare, a);
        cloneRepo(bare, b);
        clearFile(pushLog);
        clearFile(rejectLog);
        return new RepoCase(caseDir, bare, seed, a, b, pushLog, limitFile, rejectLog, base);
    }

    /** 基础存档文件（测试用最小世界）。 */
    public static Map<String, String> baseSaveFiles() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("level.dat", "base-level\n");
        m.put("region/r.0.0.mca", "base-region\n");
        m.put("playerdata/p.dat", "base-player\n");
        m.put("notes.txt", "line1\nline2\nline3\n");
        return m;
    }

    /** 为 SUT 构造指向本地 bare 的 SyncConfig.Builder（不触网；默认小批量阈值可再覆盖）。 */
    public static dev.savesync.core.SyncConfig.Builder localConfigBuilder(Path repo, Path bare) {
        return dev.savesync.core.SyncConfig.builder(repo)
                .branch("main")
                .allowedRemotes(List.of(bare.toString()))
                .pushBlockedRemotes(List.of())
                .allowPublicRemoteSync(false)
                .tokenSupplier(null)
                .authorName("Acceptance SUT")
                .authorEmail("sut@localhost")
                .gitTimeoutSeconds(90)
                .fetchTimeoutSeconds(90)
                .pushTimeoutSeconds(180)
                .lockWaitMillis(600);
    }

    /** 在仓库内解析相对路径文件的独立 SHA-256（不存在返回 null）。 */
    public static String sha256Of(Path root, String rel) {
        Path p = root.resolve(rel);
        return Files.isRegularFile(p) ? sha256(p) : null;
    }
}
