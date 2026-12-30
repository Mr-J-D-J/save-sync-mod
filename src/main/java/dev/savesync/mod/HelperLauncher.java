package dev.savesync.mod;

import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 独立 post-exit helper 进程的启动器（纯 Java，无 Minecraft 依赖；可单测命令拼装）。
 *
 * <p>在进入受管世界成功（门禁在线放行）后由 {@link SaveSyncRuntime#startHelperForWorld(ScannedSave)} 调用：
 * 用当前 JVM 的 {@code java} 可执行文件 + 当前模组 jar/classes 作为 {@code -cp}，以
 * {@code ProcessBuilder} 启动 {@code dev.savesync.helper.PushHelperMain}（detach，不等待、不阻塞游戏线程）。
 *
 * <p><b>安全</b>：命令行**不包含任何 token 值**——只传 {@code --token-env <环境变量名>} 与
 * {@code --token-file <绝对路径>}；helper 进程继承父 JVM 的环境变量（token 可经 env 传递），token 文件由 helper 自读。
 *
 * <p>helper CLI 约定（与 core-h T9 一致，{@code --key value} 形式）：
 * <pre>
 * --repo &lt;abs&gt; --parent-pid &lt;pid&gt; --interval-seconds N --branch main
 * --allowed-remote URL... --push-blocked-remote URL... --allow-public-remote-sync true|false
 * --token-env NAME [--token-file ABS] --author-name SaveSync --author-email savesync@localhost
 * --chunk-threshold-bytes N --chunk-size-bytes N --push-batch-bytes N --push-batch-max-files N
 * --exclude RULE... --log-file &lt;gameDir&gt;/logs/savesync-helper.log --tray true
 * </pre>
 * {@code --dwell-seconds} 不传（helper 默认 6 秒，仅托盘成功显示后等待）；{@code --tray true} 固定（helper 在无托盘/headless
 * 时自行回退只写日志）。
 */
public final class HelperLauncher {
    /** helper 主类（纯 Java，在同一个 mod jar 内）。 */
    public static final String MAIN_CLASS = "dev.savesync.helper.PushHelperMain";
    /** helper 主类资源路径（用于定位当前 mod jar/classes）。 */
    public static final String MAIN_CLASS_RESOURCE = "dev/savesync/helper/PushHelperMain.class";
    /** helper 日志相对 gameDir 的路径。 */
    public static final String HELPER_LOG_RELATIVE = "logs/savesync-helper.log";
    /** 传给 helper 的作者名（默认值与 helper CLI 默认一致；mod 侧无独立配置键）。 */
    public static final String AUTHOR_NAME = "SaveSync";
    /** 传给 helper 的作者邮箱（默认值与 helper CLI 默认一致）。 */
    public static final String AUTHOR_EMAIL = "savesync@localhost";
    /**
     * helper 的轻量 JVM 参数（2026-12-30 用户反馈“后台程序吃近 1GB”后加入；放在 {@code -cp} 之前）。
     *
     * <p>helper 只做 JSON 读写、poll 父进程、单次 autoPush、系统托盘通知，不需要大堆/多层 JIT：
     * 初始堆 16 MiB、最大堆 64 MiB、元空间上限 64 MiB、压缩类空间 32 MiB、SerialGC、仅 C1 编译、UTF-8。
     * 实测工作集/私有内存见 docs/MOD-NOTES.md §9（几十 MB 级）。若未来 helper 功能变重导致 OOM，可放宽到
     * {@code -Xmx96m -XX:MaxMetaspaceSize=80m}。
     */
    public static final List<String> HELPER_JVM_ARGS = List.of(
            "-Xms16m",
            "-Xmx64m",
            "-XX:MaxMetaspaceSize=64m",
            "-XX:CompressedClassSpaceSize=32m",
            "-XX:+UseSerialGC",
            "-XX:TieredStopAtLevel=1",
            "-Dfile.encoding=UTF-8");

    /** 工具类，禁止实例化。 */
    private HelperLauncher() {
    }

    /**
     * helper 启动结果。
     *
     * @param ok      是否已成功创建子进程（ProcessBuilder.start 成功；不表示 helper 后续 autoPush 成功）
     * @param pid     子进程 pid；未知/失败为 -1
     * @param message 说明（成功为简短描述；失败为原因，已脱敏，不含 token）
     * @param logFile helper 日志文件绝对路径
     * @param command 实际命令行（不含 token 值，可写日志；失败时可能为空）
     * @param process 成功启动的子进程句柄（失败为 null）；调用方只用于存活检查/终止，不 waitFor（detach）
     */
    public record LaunchResult(boolean ok, long pid, String message, Path logFile, List<String> command, Process process) {
        /**
         * 紧凑构造器：复制命令行。
         */
        public LaunchResult {
            command = command == null ? List.of() : List.copyOf(command);
        }
    }

    /**
     * helper 日志文件绝对路径。
     *
     * @param gameDir 游戏目录
     * @return {@code <gameDir>/logs/savesync-helper.log}
     */
    public static Path logFile(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("logs").resolve("savesync-helper.log");
    }

    /**
     * 解析 token 文件配置为绝对路径（相对路径相对 gameDir）；配置为空返回 {@code null}（不传 {@code --token-file}）。
     *
     * <p>只解析路径，不读取文件内容；token 值绝不进入命令行。
     *
     * @param gameDir 游戏目录
     * @param s       配置快照
     * @return 绝对规范路径或 {@code null}
     */
    public static Path resolveTokenFile(Path gameDir, SyncSettings s) {
        String setting = s.tokenFile();
        if (setting == null || setting.isBlank()) {
            return null;
        }
        try {
            Path p = Path.of(setting.trim());
            if (!p.isAbsolute()) {
                p = gameDir.toAbsolutePath().normalize().resolve(p);
            }
            return p.toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 拼装 helper 完整命令行（纯函数，便于单测；不访问文件系统/进程）。
     *
     * @param gameDir   游戏目录（解析 token 文件相对路径、日志文件）
     * @param s         配置快照
     * @param repo      受管存档绝对路径
     * @param parentPid 当前游戏 JVM pid
     * @param javaExe   java 可执行文件路径（见 {@link #resolveJavaExecutable()}）
     * @param classpath 当前模组 jar/classes 路径（见 {@link #resolveClasspath(Path)}）
     * @return 完整 argv（不含 token 值）
     */
    public static List<String> buildCommand(Path gameDir, SyncSettings s, Path repo, long parentPid,
                                            String javaExe, String classpath) {
        return build(gameDir, s, repo, parentPid, javaExe, classpath, s.helperTimeoutSeconds(), false);
    }

    /**
     * 拼装「继续推送并返回」的 resume helper 命令行（T14）：在普通命令基础上加 {@code --resume}，并用按剩余字节估算的
     * {@code --timeout-seconds <HelperTimeouts.resumePushSeconds(remainingBytes)>}（不等待父进程退出，启动即续推）。
     *
     * @param gameDir        游戏目录
     * @param s              配置快照
     * @param repo           受管存档绝对路径
     * @param parentPid      当前游戏 JVM pid（helper 写入 state.gamePid）
     * @param timeoutSeconds resume 总时限（秒；通常为 {@link HelperTimeouts#resumePushSeconds(long)}）
     * @param javaExe        java 可执行文件
     * @param classpath      当前模组 jar/classes
     * @return 完整 argv（不含 token 值）
     */
    public static List<String> buildResumeCommand(Path gameDir, SyncSettings s, Path repo, long parentPid,
                                                  int timeoutSeconds, String javaExe, String classpath) {
        return build(gameDir, s, repo, parentPid, javaExe, classpath, timeoutSeconds, true);
    }

    /**
     * 拼装 helper 命令行（内部实现）。
     *
     * @param gameDir        游戏目录
     * @param s              配置快照
     * @param repo           受管存档绝对路径
     * @param parentPid      当前游戏 JVM pid
     * @param javaExe        java 可执行文件
     * @param classpath      当前模组 jar/classes
     * @param timeoutSeconds 总时限（秒；正常=配置 helper.timeoutSeconds；resume=HelperTimeouts.resumePushSeconds）
     * @param resume         是否 {@code --resume}（跳过等待父进程、立即续推）
     * @return 完整 argv（不含 token 值）
     */
    private static List<String> build(Path gameDir, SyncSettings s, Path repo, long parentPid,
                                      String javaExe, String classpath, int timeoutSeconds, boolean resume) {
        Path gd = gameDir.toAbsolutePath().normalize();
        Path repoAbs = repo.toAbsolutePath().normalize();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        // 轻量 JVM 参数（必须在 -cp 之前、主类之前）：限制 helper 进程的堆/元空间/GC/JIT 层级。
        cmd.addAll(HELPER_JVM_ARGS);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(MAIN_CLASS);

        cmd.add("--repo");
        cmd.add(repoAbs.toString());
        cmd.add("--parent-pid");
        cmd.add(Long.toString(parentPid));
        cmd.add("--interval-seconds");
        cmd.add(Integer.toString(GateTiming.clampPollSeconds(s.helperPollSeconds())));
        cmd.add("--branch");
        cmd.add(s.branch());

        for (String remote : s.managedRemotes()) {
            cmd.add("--allowed-remote");
            cmd.add(remote);
        }
        for (String remote : s.pushBlockedRemotes()) {
            cmd.add("--push-blocked-remote");
            cmd.add(remote);
        }
        cmd.add("--allow-public-remote-sync");
        cmd.add(Boolean.toString(s.allowPublicRemoteSync()));

        cmd.add("--token-env");
        cmd.add(s.tokenEnv());
        Path tokenFile = resolveTokenFile(gd, s);
        if (tokenFile != null) {
            cmd.add("--token-file");
            cmd.add(tokenFile.toString());
        }

        cmd.add("--author-name");
        cmd.add(AUTHOR_NAME);
        cmd.add("--author-email");
        cmd.add(AUTHOR_EMAIL);

        cmd.add("--chunk-threshold-bytes");
        cmd.add(Long.toString(s.largeFileThresholdBytes()));
        cmd.add("--chunk-size-bytes");
        cmd.add(Long.toString(s.chunkSizeBytes()));
        cmd.add("--push-batch-bytes");
        cmd.add(Long.toString(s.pushBatchBytes()));
        cmd.add("--push-batch-max-files");
        cmd.add(Integer.toString(s.pushBatchMaxFiles()));

        for (String pattern : s.extraPatterns()) {
            cmd.add("--exclude");
            cmd.add(pattern);
        }

        cmd.add("--log-file");
        cmd.add(logFile(gd).toString());
        // task-14：分片推送 journal（每批 COMMITTED/PUSHED 持久化）与 helper 总时限；resume 时跳过等待立即续推。
        cmd.add("--journal-file");
        cmd.add(PushJournal.defaultFile(repoAbs).toAbsolutePath().normalize().toString());
        cmd.add("--timeout-seconds");
        cmd.add(Integer.toString(Math.max(HelperTimeouts.CLI_MIN_TIMEOUT_SECONDS, timeoutSeconds)));
        if (resume) {
            cmd.add("--resume");
        }
        // task-13：本机文件 IPC（state/control/ack + 心跳 + 取消 watcher）；不传则 helper 为旧行为（无 state）。
        cmd.add("--state-dir");
        cmd.add(HelperIpc.helpersDir(gd).toString());
        cmd.add("--tray");
        cmd.add("true");
        return cmd;
    }

    /**
     * 解析当前 JVM 的 java 可执行文件：优先 {@code <java.home>/bin/javaw.exe}（Windows，避免弹出控制台窗口），
     * 其次 {@code java.exe}/{@code java}；都不存在时回退 PATH 中的 {@code java}。
     *
     * @return java 可执行文件路径
     */
    public static String resolveJavaExecutable() {
        String home = System.getProperty("java.home");
        if (home != null && !home.isBlank()) {
            try {
                Path bin = Path.of(home, "bin");
                if (isWindows()) {
                    Path javaw = bin.resolve("javaw.exe");
                    if (Files.isRegularFile(javaw)) {
                        return javaw.toString();
                    }
                    Path java = bin.resolve("java.exe");
                    if (Files.isRegularFile(java)) {
                        return java.toString();
                    }
                } else {
                    Path java = bin.resolve("java");
                    if (Files.isRegularFile(java)) {
                        return java.toString();
                    }
                }
            } catch (RuntimeException ignored) {
                // 回退 PATH。
            }
        }
        return "java";
    }

    /**
     * 定位当前模组 jar 或 classes 目录（作为 helper 的 {@code -cp}；helper 与 core 在同一个 jar/classes 根内）。
     *
     * <p>顺序：① classloader 资源 {@code dev/savesync/helper/PushHelperMain.class}（jar:file → jar；file → 上溯 classes 根）；
     * ② 本类 CodeSource 位置；③ {@code java.class.path} 中任一含 helper 类的条目；④ {@code <gameDir>/mods/savesync*.jar}。
     *
     * @param gameDir 游戏目录（可 null；仅用于最后的 mods 目录回退）
     * @return jar/classes 绝对路径；都找不到返回 {@code null}
     */
    public static String resolveClasspath(Path gameDir) {
        // ① classloader 资源
        try {
            ClassLoader cl = HelperLauncher.class.getClassLoader();
            URL res = cl == null ? ClassLoader.getSystemResource(MAIN_CLASS_RESOURCE) : cl.getResource(MAIN_CLASS_RESOURCE);
            if (res == null) {
                res = Thread.currentThread().getContextClassLoader() == null ? null
                        : Thread.currentThread().getContextClassLoader().getResource(MAIN_CLASS_RESOURCE);
            }
            String fromRes = classpathFromResourceUrl(res);
            if (fromRes != null) {
                return fromRes;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 继续回退。
        }
        // ② 本类 CodeSource（可能是 jar 或 classes 目录；ModLauncher 下也可能是 union: 等，由解析函数兜底）
        try {
            URL loc = HelperLauncher.class.getProtectionDomain().getCodeSource() == null ? null
                    : HelperLauncher.class.getProtectionDomain().getCodeSource().getLocation();
            String fromSource = classpathFromLocationUrl(loc);
            if (fromSource != null) {
                return fromSource;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 继续回退。
        }
        // ③ java.class.path 中包含 helper 类的条目
        try {
            String cp = System.getProperty("java.class.path");
            if (cp != null && !cp.isBlank()) {
                for (String entry : cp.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                    if (entry.isBlank()) {
                        continue;
                    }
                    Path p = Path.of(entry.trim()).toAbsolutePath().normalize();
                    if (containsHelperClass(p)) {
                        return p.toString();
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 继续回退。
        }
        // ④ <gameDir>/mods/savesync*.jar
        if (gameDir != null) {
            try {
                Path mods = gameDir.toAbsolutePath().normalize().resolve("mods");
                if (Files.isDirectory(mods)) {
                    List<Path> candidates = new ArrayList<>();
                    try (var stream = Files.list(mods)) {
                        stream.filter(Files::isRegularFile)
                                .filter(p -> {
                                    String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                    return n.startsWith("savesync") && n.endsWith(".jar");
                                })
                                .forEach(candidates::add);
                    }
                    candidates.sort(Comparator.comparing(p -> p.getFileName().toString()));
                    for (Path jar : candidates) {
                        if (containsHelperClass(jar)) {
                            return jar.toAbsolutePath().normalize().toString();
                        }
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // 放弃。
            }
        }
        return null;
    }

    /**
     * 启动独立 helper（detach：不 waitFor、不阻塞调用线程；stdout/stderr 丢弃；stdin 关闭）。
     *
     * <p>只负责“发起进程”；helper 自身的 autoPush 成败由它在独立进程中处理并写
     * {@code <gameDir>/logs/savesync-helper.log}。任何失败都返回 {@code ok=false}（不抛出），由调用方记 warning 并保留进程内兜底。
     *
     * @param gameDir   游戏目录（绝对化）
     * @param s         配置快照
     * @param repo      受管存档绝对路径
     * @param parentPid 当前游戏 JVM pid
     * @return 启动结果
     */
    public static LaunchResult launch(Path gameDir, SyncSettings s, Path repo, long parentPid) {
        return launchInternal(gameDir, s, repo, parentPid, s.helperTimeoutSeconds(), false);
    }

    /**
     * 启动「继续推送并返回」的 resume helper（detach，不等待；{@code --resume} + 按剩余字节估算的 timeout）。
     *
     * @param gameDir        游戏目录
     * @param s              配置快照
     * @param repo           受管存档绝对路径
     * @param parentPid      当前游戏 JVM pid
     * @param timeoutSeconds resume 总时限（秒）
     * @return 启动结果
     */
    public static LaunchResult launchResume(Path gameDir, SyncSettings s, Path repo, long parentPid, int timeoutSeconds) {
        return launchInternal(gameDir, s, repo, parentPid, timeoutSeconds, true);
    }

    /**
     * 启动 helper（内部实现）。
     *
     * @param gameDir        游戏目录
     * @param s              配置快照
     * @param repo           受管存档绝对路径
     * @param parentPid      当前游戏 JVM pid
     * @param timeoutSeconds 总时限（秒）
     * @param resume         是否 resume
     * @return 启动结果
     */
    private static LaunchResult launchInternal(Path gameDir, SyncSettings s, Path repo, long parentPid,
                                               int timeoutSeconds, boolean resume) {
        Path gd = gameDir.toAbsolutePath().normalize();
        Path log = logFile(gd);
        Path repoAbs = repo.toAbsolutePath().normalize();
        String javaExe = resolveJavaExecutable();
        String classpath = resolveClasspath(gd);
        if (classpath == null) {
            return new LaunchResult(false, -1L,
                    "无法定位当前模组 jar/classes（未找到 " + MAIN_CLASS_RESOURCE + "）；helper 未启动", log,
                    List.of(), null);
        }
        List<String> cmd = build(gd, s, repoAbs, parentPid, javaExe, classpath, timeoutSeconds, resume);
        try {
            Files.createDirectories(log.getParent());
        } catch (IOException | RuntimeException ignored) {
            // helper 自身也会尝试创建；失败不阻塞启动。
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(gd.toFile());
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = pb.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 关闭 stdin 失败不影响 helper。
            }
            long pid = -1L;
            try {
                pid = process.pid();
            } catch (RuntimeException ignored) {
                // pid 未知。
            }
            return new LaunchResult(true, pid, resume ? "resume helper 已启动（detach）" : "helper 已启动（detach）",
                    log, cmd, process);
        } catch (IOException | RuntimeException e) {
            return new LaunchResult(false, -1L, "ProcessBuilder 启动失败："
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), log, cmd, null);
        }
    }

    // ------------------------------------------------------------------
    // classpath 解析辅助
    // ------------------------------------------------------------------

    /**
     * 从 {@code jar:file:/...!/...} 或 {@code file:/.../dev/savesync/helper/PushHelperMain.class} 资源 URL 解析 jar/classes 根。
     *
     * @param url 资源 URL（可 null）
     * @return jar/classes 绝对路径或 null
     */
    static String classpathFromResourceUrl(URL url) {
        if (url == null) {
            return null;
        }
        try {
            String s = url.toString();
            if (s.startsWith("jar:")) {
                s = s.substring(4);
            }
            int bang = s.indexOf("!/");
            if (bang >= 0) {
                Path jar = toLocalPath(s.substring(0, bang));
                return jar != null && Files.isRegularFile(jar) && containsHelperClass(jar) ? jar.toString() : null;
            }
            Path classFile = toLocalPath(s);
            if (classFile == null) {
                return null;
            }
            Path root = classFile;
            for (int i = 0; i < 4 && root != null; i++) {
                root = root.getParent();
            }
            return root != null && Files.isDirectory(root) && Files.isRegularFile(root.resolve(MAIN_CLASS_RESOURCE))
                    ? root.toString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 从 CodeSource location（jar 文件或 classes 目录）解析 classpath。
     *
     * @param location CodeSource location（可 null）
     * @return jar/classes 绝对路径或 null
     */
    static String classpathFromLocationUrl(URL location) {
        if (location == null) {
            return null;
        }
        try {
            String s = location.toString();
            if (s.startsWith("jar:")) {
                s = s.substring(4);
            }
            int bang = s.indexOf("!/");
            if (bang >= 0) {
                s = s.substring(0, bang);
            }
            Path p = toLocalPath(s);
            if (p == null) {
                return null;
            }
            if (Files.isDirectory(p)) {
                return Files.isRegularFile(p.resolve(MAIN_CLASS_RESOURCE)) ? p.toString() : null;
            }
            return Files.isRegularFile(p) && containsHelperClass(p) ? p.toString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 把 URL/字符串路径（file:/E:/...、union:/...、/E:/...、E:/...）转成本地绝对规范 Path；失败返回 null。
     *
     * @param raw 原始字符串
     * @return Path 或 null
     */
    static Path toLocalPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            String t = raw.trim();
            if (t.startsWith("union:")) {
                t = t.substring(6);
            }
            int hash = t.indexOf("%23");
            if (hash > 0) {
                t = t.substring(0, hash);
            }
            if (t.startsWith("jar:")) {
                t = t.substring(4);
            }
            if (t.startsWith("file:")) {
                return Path.of(URI.create(t)).toAbsolutePath().normalize();
            }
            if (t.matches("^/[A-Za-z]:[/\\\\].*")) {
                t = t.substring(1);
            }
            if (t.startsWith("//")) {
                return null; // 不支持的 UNC/主机的 URI 形式。
            }
            return Path.of(t).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 判断 jar/classes 目录内是否含 helper 主类。
     *
     * @param entry jar 文件或 classes 目录
     * @return 含 helper 主类返回 true
     */
    static boolean containsHelperClass(Path entry) {
        try {
            if (entry == null) {
                return false;
            }
            if (Files.isDirectory(entry)) {
                return Files.isRegularFile(entry.resolve(MAIN_CLASS_RESOURCE));
            }
            if (Files.isRegularFile(entry)) {
                try (JarFile jar = new JarFile(entry.toFile())) {
                    return jar.getEntry(MAIN_CLASS_RESOURCE) != null;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 非法/损坏条目。
        }
        return false;
    }

    /**
     * @return 是否 Windows
     */
    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
