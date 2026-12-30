package dev.savesync.archive;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link ArchiveWorkerMain} 的命令行选项（{@code docs/ARCHIVE-REOPEN.md §3.3} + 测试/诊断开关）。
 *
 * <p>正式启动（模组 {@code ArchiveLauncher}）：</p>
 * <pre>
 * java ... dev.savesync.archive.ArchiveWorkerMain
 *   --game-dir &lt;abs&gt; --parent-pid &lt;pid&gt; --timeout-seconds &lt;N&gt;
 *   --token-file &lt;abs&gt; --token-env &lt;NAME&gt; --tray true --workflow savesync-archive.yml
 *   --branch &lt;targetBranch&gt; --dispatch-ref main
 *   --allowed-remote &lt;url-or-local-path&gt; [--allowed-remote ...]
 *   [--push-blocked-remote &lt;url&gt; ...] [--allow-public-remote-sync true|false]
 * </pre>
 * <p>测试/诊断：{@code --api-base}、{@code --owner}、{@code --repo}、{@code --part-mib}、{@code --chunk-bytes}、
 * {@code --poll-ms}、{@code --tray false}、{@code --no-parent-wait}、{@code --log-file}、{@code --dwell-seconds}、
 * {@code --help}。未知参数 → 用法错误（exit 2）。</p>
 */
public final class ArchiveWorkerOptions {
    /** 游戏实例目录（绝对）。 */
    public Path gameDir;
    /** 父进程 pid（&gt;0 且存活且未 --no-parent-wait → 不设超时；≤0/死 → 每步超时）。 */
    public long parentPid = 0L;
    /** 每步/每片超时秒数（默认 1800）。 */
    public int timeoutSeconds = 1800;
    /** token 文件（可 null；token 只从文件/env 读，绝不入 argv/日志/state）。 */
    public String tokenFile = null;
    /** token 环境变量名（默认 SAVESYNC_GITHUB_TOKEN；空串禁用 env）。 */
    public String tokenEnv = "SAVESYNC_GITHUB_TOKEN";
    /** 是否启用托盘通知（默认 true；无桌面自动回退日志）。 */
    public boolean tray = true;
    /** workflow 文件名（默认 savesync-archive.yml）。 */
    public String workflow = ArchiveNaming.DEFAULT_WORKFLOW;
    /** GitHub API base（默认 https://api.github.com；测试用 mock）。 */
    public String apiBase = ArchiveRemote.DEFAULT_API_BASE;
    /** GitHub owner（null → 从 origin URL 解析；本地 bare 测试必须传）。 */
    public String owner = null;
    /** GitHub repo（null → 从 origin URL 解析；本地 bare 测试必须传）。 */
    public String repo = null;
    /** Release 分片大小 MiB（默认 1800；仅测试可调小）。 */
    public int partMib = ArchiveStore.DEFAULT_PART_MIB;
    /** staging 上传分片字节上限（默认 256 MiB；测试可调小）。 */
    public long chunkBytes = ArchiveStore.DEFAULT_CHUNK_BYTES;
    /** 目标分支（null → 用 op.branch（enqueue 时检测）或存档当前分支；可 archive-e2e）。 */
    public String branch = null;
    /** workflow_dispatch 的 ref（默认 main：workflow 文件所在默认分支）。 */
    public String dispatchRef = "main";
    /** 允许的远端列表（可重复；空 → 默认 Structure-1 allowlist）。 */
    public final List<String> allowedRemotes = new ArrayList<>();
    /** 推送阻止列表（可重复）。 */
    public final List<String> pushBlockedRemotes = new ArrayList<>();
    /** 是否允许公开远端同步（默认 false）。 */
    public boolean allowPublicRemoteSync = false;
    /** 轮询间隔毫秒（默认 1000；测试可 50–200）。 */
    public int pollMs = 1000;
    /** 日志文件（null → <gameDir>/logs/savesync-archive.log）。 */
    public String logFile = null;
    /** 忽略父进程存活，立即启用每步超时（测试用）。 */
    public boolean noParentWait = false;
    /** 结束/通知后停留秒数（默认 0；真实可小值便于托盘气泡）。 */
    public int dwellSeconds = 0;
    /** 是否仅打印帮助。 */
    public boolean help = false;

    /**
     * 解析 argv。
     *
     * @param args 命令行参数
     * @return 选项
     * @throws ArchiveException 参数非法/缺失（调用方 exit 2）
     */
    public static ArchiveWorkerOptions parse(String[] args) throws ArchiveException {
        ArchiveWorkerOptions o = new ArchiveWorkerOptions();
        if (args == null) {
            args = new String[0];
        }
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--help":
                case "-h":
                    o.help = true;
                    break;
                case "--no-parent-wait":
                    o.noParentWait = true;
                    break;
                case "--game-dir":
                    o.gameDir = Path.of(next(args, ++i, a)).toAbsolutePath().normalize();
                    break;
                case "--parent-pid":
                    o.parentPid = parseLong(next(args, ++i, a), a);
                    break;
                case "--timeout-seconds":
                    o.timeoutSeconds = (int) parseLong(next(args, ++i, a), a);
                    break;
                case "--token-file":
                    o.tokenFile = next(args, ++i, a);
                    break;
                case "--token-env":
                    o.tokenEnv = next(args, ++i, a);
                    break;
                case "--tray":
                    o.tray = parseBool(next(args, ++i, a), a);
                    break;
                case "--workflow":
                    o.workflow = next(args, ++i, a);
                    break;
                case "--api-base":
                    o.apiBase = next(args, ++i, a);
                    break;
                case "--owner":
                    o.owner = next(args, ++i, a);
                    break;
                case "--repo":
                    o.repo = next(args, ++i, a);
                    break;
                case "--part-mib":
                    o.partMib = (int) parseLong(next(args, ++i, a), a);
                    break;
                case "--chunk-bytes":
                    o.chunkBytes = parseLong(next(args, ++i, a), a);
                    break;
                case "--branch":
                case "--target-branch":
                    o.branch = next(args, ++i, a);
                    break;
                case "--dispatch-ref":
                    o.dispatchRef = next(args, ++i, a);
                    break;
                case "--allowed-remote":
                    o.allowedRemotes.add(next(args, ++i, a));
                    break;
                case "--push-blocked-remote":
                    o.pushBlockedRemotes.add(next(args, ++i, a));
                    break;
                case "--allow-public-remote-sync":
                    o.allowPublicRemoteSync = parseBool(next(args, ++i, a), a);
                    break;
                case "--poll-ms":
                    o.pollMs = (int) parseLong(next(args, ++i, a), a);
                    break;
                case "--poll-seconds":
                    o.pollMs = (int) Math.max(1L, parseLong(next(args, ++i, a), a) * 1000L);
                    break;
                case "--log-file":
                    o.logFile = next(args, ++i, a);
                    break;
                case "--dwell-seconds":
                    o.dwellSeconds = (int) parseLong(next(args, ++i, a), a);
                    break;
                default:
                    throw new ArchiveException("未知参数: " + a + "（--help 查看用法）");
            }
        }
        if (o.help) {
            return o;
        }
        if (o.gameDir == null) {
            throw new ArchiveException("缺少必填参数 --game-dir <abs>");
        }
        if (o.timeoutSeconds < 1 || o.timeoutSeconds > 86400) {
            throw new ArchiveException("--timeout-seconds 必须在 1..86400");
        }
        if (o.partMib < 1 || o.partMib > 2048) {
            throw new ArchiveException("--part-mib 必须在 1..2048（&lt;2GiB）");
        }
        if (o.chunkBytes < 1) {
            throw new ArchiveException("--chunk-bytes 必须 &gt;= 1");
        }
        if (o.pollMs < 10) {
            o.pollMs = 10;
        }
        if (o.dwellSeconds < 0) {
            o.dwellSeconds = 0;
        }
        if (o.workflow == null || o.workflow.isBlank()) {
            o.workflow = ArchiveNaming.DEFAULT_WORKFLOW;
        }
        if (o.dispatchRef == null || o.dispatchRef.isBlank()) {
            o.dispatchRef = "main";
        }
        if (o.apiBase == null || o.apiBase.isBlank()) {
            o.apiBase = ArchiveRemote.DEFAULT_API_BASE;
        }
        return o;
    }

    private static String next(String[] args, int i, String flag) throws ArchiveException {
        if (i >= args.length) {
            throw new ArchiveException("参数 " + flag + " 缺少值");
        }
        return args[i];
    }

    private static long parseLong(String s, String flag) throws ArchiveException {
        try {
            return Long.parseLong(s.trim());
        } catch (RuntimeException ex) {
            throw new ArchiveException("参数 " + flag + " 需要整数，实际: " + s);
        }
    }

    private static boolean parseBool(String s, String flag) throws ArchiveException {
        if ("true".equalsIgnoreCase(s)) {
            return true;
        }
        if ("false".equalsIgnoreCase(s)) {
            return false;
        }
        throw new ArchiveException("参数 " + flag + " 需要 true|false，实际: " + s);
    }

    /**
     * 父进程当前是否存活（{@code --no-parent-wait} 或 pid≤0 → false）。
     *
     * @return 父进程存活且未禁用父等待 → true
     */
    public boolean parentAlive() {
        if (noParentWait || parentPid <= 0) {
            return false;
        }
        try {
            return ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 当前步骤超时秒数：父进程存活 → 86400（视为无限/24h+）；否则 {@link #timeoutSeconds}。
     *
     * @return 秒
     */
    public int stepTimeoutSeconds() {
        return parentAlive() ? 86400 : timeoutSeconds;
    }

    /** 日志文件最终路径。 */
    public Path logFileResolved() {
        return logFile == null || logFile.isBlank()
                ? ArchiveStore.workerLogFile(gameDir)
                : Path.of(logFile).toAbsolutePath().normalize();
    }

    /**
     * --help 文本。
     *
     * @return 用法说明
     */
    public static String helpText() {
        return String.join("\n",
                "SaveSync Archive Worker (dev.savesync.archive.ArchiveWorkerMain)",
                "用法:",
                "  --game-dir <abs>              游戏实例目录（必填；state=config/savesync/archive，日志=logs/savesync-archive.log）",
                "  --parent-pid <pid>            游戏/父进程 pid（存活时本步骤不设超时；退出后每步/每片 --timeout-seconds）",
                "  --timeout-seconds <N>         每步/每片超时秒数（默认 1800；1..86400）",
                "  --token-file <abs>            token 文件（可选；只读入内存，绝不入 argv 输出/日志/state）",
                "  --token-env <NAME>            token 环境变量名（默认 SAVESYNC_GITHUB_TOKEN；空串禁用 env）",
                "  --tray <true|false>           托盘通知（默认 true；不可用回退日志）",
                "  --workflow <name>             workflow 文件名（默认 savesync-archive.yml）",
                "  --branch <name>               目标分支（默认取 op.branch / 存档当前分支；如 archive-e2e）",
                "  --dispatch-ref <name>         workflow_dispatch 的 ref（默认 main；workflow 文件所在默认分支）",
                "  --allowed-remote <url|path>   受管远端 allowlist（可重复；不传=默认 Structure-1）",
                "  --push-blocked-remote <url>   禁止推送的远端（可重复）",
                "  --allow-public-remote-sync <true|false>  是否允许公开远端（默认 false）",
                "  --api-base <url>              GitHub API base（默认 https://api.github.com；测试 mock）",
                "  --owner <owner> --repo <name> GitHub 仓库坐标（默认从 origin URL 解析；本地 bare 测试需传）",
                "  --part-mib <N>                Release 附件目标 MiB（默认 1800；测试可小；须 < 2048）",
                "  --chunk-bytes <N>             staging 分片字节上限（默认 268435456=256MiB；测试可小；须 >= 1）",
                "  --poll-ms <N>                 轮询间隔毫秒（默认 1000）",
                "  --log-file <abs>              日志文件（默认 <game-dir>/logs/savesync-archive.log）",
                "  --no-parent-wait              忽略父进程，立即启用每步超时（测试）",
                "  --dwell-seconds <N>           结束/通知后停留秒数（默认 0）",
                "  --help                        打印本帮助",
                "退出码: 0=队列已处理/无待办/软超时（state 保留 active 可续）；2=参数错误；1=未预期异常");
    }
}
