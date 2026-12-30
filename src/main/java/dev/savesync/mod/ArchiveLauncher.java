package dev.savesync.mod;

import dev.savesync.archive.ArchiveStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 归档重开 worker 进程启动器（T16；仿 {@link HelperLauncher}）：detach 启动 {@code dev.savesync.archive.ArchiveWorkerMain}，
 * 不 waitFor、stdout/stderr DISCARD、stdin 关闭；worker 自己写 {@code <gameDir>/logs/savesync-archive.log}。
 *
 * <p><b>argv（契约 §3 + core-h 最终确认）</b>：{@code java <轻量 JVM 参数> -cp <当前 jar/classes> dev.savesync.archive.ArchiveWorkerMain
 * --game-dir <abs> --parent-pid <pid> --timeout-seconds <chunkTimeoutSeconds> --token-env <name> [--token-file <abs>]
 * --tray true --workflow savesync-archive.yml --branch <targetBranch> --dispatch-ref main
 * --allowed-remote <managedRemotes...> --push-blocked-remote <pushBlockedRemotes...> --allow-public-remote-sync true|false}。
 * 本地 bare / mock GitHub API 的测试钩子（环境变量，可选，见 {@link #TEST_ENV_*})：{@code --api-base/--owner/--repo/--part-mib/
 * --poll-seconds}——正常游戏不设置这些变量，argv 与契约一致。</p>
 *
 * <p><b>安全</b>：argv 不含任何 token 值——只传 {@code --token-env <环境变量名>} 与 {@code --token-file <绝对路径>}；
 * worker 继承父 JVM 环境（token 可经 env 传递）并自读 token 文件。</p>
 *
 * <p><b>轻量 JVM 参数</b>（worker 用 JDK HttpClient + git 子进程，内存略大于 helper；契约目标 &lt;150 MB）：
 * {@code -Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m -XX:CompressedClassSpaceSize=32m -XX:+UseSerialGC -XX:TieredStopAtLevel=1
 * -Dfile.encoding=UTF-8}；**仅 Windows** 额外加 {@code -Djavax.net.ssl.trustStoreType=WINDOWS-ROOT}（见 {@link #jvmArgs()}）——
 * 生产环境由 PCL 启动、无 {@code JAVA_TOOL_OPTIONS}，JDK 自带 cacerts 不含系统代理/企业根证书；Windows JDK 可直接用系统
 * 证书库（WINDOWS-ROOT）完成 GitHub HTTPS 校验（e2e 实测未加时 {@code PKIX path building failed}，加后正常）。Linux/macOS
 * 不加（用系统/JDK 默认信任库）。若企业代理需要自定义 CA 且仍失败：可用 {@code JAVA_TOOL_OPTIONS}（如
 * {@code -Djavax.net.ssl.trustStore=...}）或导入系统信任库。helper 进程**不**加此参数（不走 GitHub API HTTPS）。</p>
 *
 * <p><b>去重</b>：{@code ArchiveStore.workerAlive(gameDir)}（tryLock 探测 {@code worker.lock}）；有活 worker 则
 * {@code ensureWorker} 不重复启动（worker 自身 FileLock 串行，抢不到锁的 worker 短重试后 exit 0）。</p>
 */
public final class ArchiveLauncher {
    /** 归档 worker 主类（全限定名）。 */
    public static final String MAIN_CLASS = "dev.savesync.archive.ArchiveWorkerMain";
    /** 主类资源（用于 classpath 定位；与 helper 同 jar）。 */
    public static final String MAIN_CLASS_RESOURCE = "dev/savesync/archive/ArchiveWorkerMain.class";
    /** 归档 workflow 文件名（随存档树保留；默认分支 main 上存在）。 */
    public static final String WORKFLOW_FILE = "savesync-archive.yml";
    /** 默认 dispatch-ref（workflow_dispatch 的 ref 必须是默认分支 main；分支本身用 --branch 指定）。 */
    public static final String DEFAULT_DISPATCH_REF = "main";
    /** worker 日志相对 gameDir 的路径。 */
    public static final String LOG_RELATIVE = "logs/savesync-archive.log";
    /** worker 轻量 JVM 参数（位于 -cp 之前）。 */
    public static final List<String> ARCHIVE_JVM_ARGS = List.of(
            "-Xms16m",
            "-Xmx96m",
            "-XX:MaxMetaspaceSize=96m",
            "-XX:CompressedClassSpaceSize=32m",
            "-XX:+UseSerialGC",
            "-XX:TieredStopAtLevel=1",
            "-Dfile.encoding=UTF-8");
    /**
     * 仅 Windows 的 TLS 生产兼容参数：让 JDK HttpClient 用 Windows 系统证书库校验 GitHub HTTPS（系统代理/企业根证书只装在
     * Windows 证书库、JDK cacerts 不含时，否则会 {@code PKIX path building failed}）。Linux/macOS 不加。
     */
    public static final String WINDOWS_TLS_TRUSTSTORE_ARG = "-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT";
    /** 测试钩子：指向 mock GitHub API base（如 http://127.0.0.1:PORT）；正常游戏不设置。 */
    public static final String TEST_ENV_API_BASE = "SAVESYNC_ARCHIVE_API_BASE";
    /** 测试钩子：显式 owner（本地 bare/mock 测试用）。 */
    public static final String TEST_ENV_OWNER = "SAVESYNC_ARCHIVE_OWNER";
    /** 测试钩子：显式 repo（本地 bare/mock 测试用）。 */
    public static final String TEST_ENV_REPO = "SAVESYNC_ARCHIVE_REPO";
    /** 测试钩子：分片大小 MiB（仅测试调小；默认不传=worker 1800）。 */
    public static final String TEST_ENV_PART_MIB = "SAVESYNC_ARCHIVE_PART_MIB";
    /** 测试钩子：run/release 轮询秒（默认不传=worker 默认）。 */
    public static final String TEST_ENV_POLL_SECONDS = "SAVESYNC_ARCHIVE_POLL_SECONDS";
    /** 测试钩子：覆盖 dispatch-ref（默认 main；正常不要改）。 */
    public static final String TEST_ENV_DISPATCH_REF = "SAVESYNC_ARCHIVE_DISPATCH_REF";

    /** 工具类，禁止实例化。 */
    private ArchiveLauncher() {
    }

    /**
     * worker 日志文件：{@code <gameDir>/logs/savesync-archive.log}。
     *
     * @param gameDir 游戏目录
     * @return 日志路径
     */
    public static Path logFile(Path gameDir) {
        return ArchiveStore.workerLogFile(gameDir);
    }

    /**
     * 是否 Windows（决定是否加 {@link #WINDOWS_TLS_TRUSTSTORE_ARG}）。
     *
     * @return Windows 返回 true
     */
    public static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 本次启动实际使用的 JVM 参数：{@link #ARCHIVE_JVM_ARGS} +（仅 Windows）{@link #WINDOWS_TLS_TRUSTSTORE_ARG}。
     * 全部位于 {@code -cp} 之前。
     *
     * @return 不可变 JVM 参数列表
     */
    public static List<String> jvmArgs() {
        if (isWindows()) {
            List<String> out = new ArrayList<>(ARCHIVE_JVM_ARGS);
            out.add(WINDOWS_TLS_TRUSTSTORE_ARG);
            return List.copyOf(out);
        }
        return ARCHIVE_JVM_ARGS;
    }

    /**
     * 拼装 worker 命令（使用当前进程环境变量作为测试钩子来源）。
     *
     * @param gameDir   游戏目录
     * @param s         配置快照
     * @param parentPid 当前游戏 JVM pid
     * @param tokenFile 已解析的 token 文件绝对路径（可 null；null 时不传 --token-file，仅 --token-env）
     * @param javaExe   java 可执行文件
     * @param classpath 当前模组 jar/classes
     * @return 完整 argv（不含 token 值）
     */
    public static List<String> buildCommand(Path gameDir, SyncSettings s, long parentPid, Path tokenFile,
                                            String javaExe, String classpath) {
        return buildCommand(gameDir, s, parentPid, tokenFile, javaExe, classpath, System.getenv());
    }

    /**
     * 拼装 worker 命令（可注入测试环境变量；无 MC 依赖，可单测）。
     *
     * @param gameDir   游戏目录
     * @param s         配置快照
     * @param parentPid 当前游戏 JVM pid
     * @param tokenFile 已解析 token 文件绝对路径（可 null）
     * @param javaExe   java 可执行文件
     * @param classpath 当前模组 jar/classes
     * @param env       环境变量表（测试钩子读取；可 null/空）
     * @return 完整 argv
     */
    public static List<String> buildCommand(Path gameDir, SyncSettings s, long parentPid, Path tokenFile,
                                            String javaExe, String classpath, Map<String, String> env) {
        Path gd = gameDir.toAbsolutePath().normalize();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.addAll(jvmArgs());
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(MAIN_CLASS);

        cmd.add("--game-dir");
        cmd.add(gd.toString());
        cmd.add("--parent-pid");
        cmd.add(Long.toString(parentPid));
        cmd.add("--timeout-seconds");
        cmd.add(Integer.toString(Math.max(SyncSettings.MIN_ARCHIVE_CHUNK_TIMEOUT_SECONDS,
                Math.min(SyncSettings.MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS, s.archiveChunkTimeoutSeconds()))));
        cmd.add("--token-env");
        cmd.add(s.tokenEnv() == null ? "" : s.tokenEnv());
        if (tokenFile != null && !tokenFile.toString().isBlank()) {
            cmd.add("--token-file");
            cmd.add(tokenFile.toAbsolutePath().normalize().toString());
        }
        cmd.add("--tray");
        cmd.add("true");
        cmd.add("--workflow");
        cmd.add(WORKFLOW_FILE);
        // 目标分支（[remotes].branch；可非 main，如测试分支 archive-e2e）；workflow_dispatch 的 ref 固定默认分支 main。
        cmd.add("--branch");
        cmd.add(s.branch() == null || s.branch().isBlank() ? "main" : s.branch());
        cmd.add("--dispatch-ref");
        cmd.add(envString(env, TEST_ENV_DISPATCH_REF, DEFAULT_DISPATCH_REF));
        for (String remote : s.managedRemotes()) {
            if (remote != null && !remote.isBlank()) {
                cmd.add("--allowed-remote");
                cmd.add(remote.trim());
            }
        }
        for (String blocked : s.pushBlockedRemotes()) {
            if (blocked != null && !blocked.isBlank()) {
                cmd.add("--push-blocked-remote");
                cmd.add(blocked.trim());
            }
        }
        cmd.add("--allow-public-remote-sync");
        cmd.add(Boolean.toString(s.allowPublicRemoteSync()));
        // 测试钩子（仅当环境变量存在时追加；正常游戏不设置 → argv 与契约一致）。
        String apiBase = envString(env, TEST_ENV_API_BASE, "");
        if (!apiBase.isEmpty()) {
            cmd.add("--api-base");
            cmd.add(apiBase);
        }
        String owner = envString(env, TEST_ENV_OWNER, "");
        if (!owner.isEmpty()) {
            cmd.add("--owner");
            cmd.add(owner);
        }
        String repo = envString(env, TEST_ENV_REPO, "");
        if (!repo.isEmpty()) {
            cmd.add("--repo");
            cmd.add(repo);
        }
        String partMib = envString(env, TEST_ENV_PART_MIB, "");
        if (!partMib.isEmpty()) {
            cmd.add("--part-mib");
            cmd.add(partMib);
        }
        String poll = envString(env, TEST_ENV_POLL_SECONDS, "");
        if (!poll.isEmpty()) {
            cmd.add("--poll-seconds");
            cmd.add(poll);
        }
        return cmd;
    }

    /**
     * 从环境变量表取值（null/空表/空值 → 默认）。
     *
     * @param env    环境变量（可 null）
     * @param key    键
     * @param defVal 默认值
     * @return 去空白后的值或默认值
     */
    static String envString(Map<String, String> env, String key, String defVal) {
        if (env == null || key == null) {
            return defVal;
        }
        String v = env.get(key);
        if (v == null || v.isBlank()) {
            return defVal;
        }
        return v.trim();
    }

    /**
     * 启动结果。
     *
     * @param ok      是否成功启动（detach；不代表任务完成）
     * @param pid     worker 进程 pid（失败 -1）
     * @param message 说明/错误
     * @param logFile worker 日志路径
     * @param command 实际 argv（不含 token 值；仅用于诊断/测试）
     * @param process 进程句柄（失败 null；不 waitFor）
     */
    public record LaunchResult(boolean ok, long pid, String message, Path logFile, List<String> command, Process process) {
    }

    /**
     * 启动 worker（detach，不等待；cwd=gameDir；stdout/stderr DISCARD；关闭 stdin）。调用方应先自行
     * {@code ArchiveStore.workerAlive(gameDir)} 去重（{@link SaveSyncRuntime} 的 archive ensureWorker 已做）。
     *
     * @param gameDir   游戏目录
     * @param s         配置快照
     * @param parentPid 当前游戏 JVM pid
     * @param tokenFile 已解析 token 文件绝对路径（可 null）
     * @return 启动结果
     */
    public static LaunchResult launch(Path gameDir, SyncSettings s, long parentPid, Path tokenFile) {
        Path gd = gameDir.toAbsolutePath().normalize();
        Path log = logFile(gd);
        String javaExe = HelperLauncher.resolveJavaExecutable();
        String classpath = HelperLauncher.resolveClasspath(gd);
        if (classpath == null) {
            return new LaunchResult(false, -1L,
                    "无法定位当前模组 jar/classes（未找到 " + MAIN_CLASS_RESOURCE + " 或 " + HelperLauncher.MAIN_CLASS_RESOURCE
                            + "）；归档 worker 未启动", log, List.of(), null);
        }
        List<String> cmd = buildCommand(gd, s, parentPid, tokenFile, javaExe, classpath);
        try {
            Files.createDirectories(log.getParent());
        } catch (IOException | RuntimeException ignored) {
            // worker 自身也会创建日志目录；失败不阻塞启动。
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
                // 关闭 stdin 失败不影响 worker。
            }
            long pid = -1L;
            try {
                pid = process.pid();
            } catch (RuntimeException ignored) {
                // pid 未知。
            }
            return new LaunchResult(true, pid, "archive worker 已启动（detach）", log, cmd, process);
        } catch (IOException | RuntimeException e) {
            return new LaunchResult(false, -1L, "ProcessBuilder 启动失败："
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), log, cmd, null);
        }
    }
}
