package dev.savesync.helper;

import dev.savesync.core.SyncConfig;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * {@code PushHelperMain} 的命令行参数解析与校验（纯 JDK，无 MC/NeoForge 依赖）。
 *
 * <p>约定：除 {@code --repo}（绝对路径）与 {@code --parent-pid} 外全部可选；支持
 * {@code --key value} 与 {@code --key=value} 两种写法；可重复参数为 {@code --allowed-remote}、
 * {@code --push-blocked-remote}、{@code --exclude}。未知参数/非法值抛 {@link UsageException}
 * （主类打印用法并以退出码 2 结束）。</p>
 *
 * <p>字段默认值尽量与 {@link SyncConfig} 默认值一致：只有显式传入的阈值/列表才覆盖，否则沿用
 * {@link SyncConfig} 的默认（{@code --allowed-remote} 未传 = 默认 allowlist；传入 = 只用传入的列表）。</p>
 */
public final class HelperOptions {
    /** 默认轮询间隔（秒）。 */
    public static final int DEFAULT_INTERVAL_SECONDS = 15;
    /** 最小轮询间隔（秒）。 */
    public static final int MIN_INTERVAL_SECONDS = 5;
    /** 最大轮询间隔（秒）。 */
    public static final int MAX_INTERVAL_SECONDS = 120;
    /** 默认通知后停留（秒）。 */
    public static final int DEFAULT_DWELL_SECONDS = 6;
    /** 最大通知后停留（秒）。 */
    public static final int MAX_DWELL_SECONDS = 120;
    /** CLI 允许的最小总超时（秒；仅测试/E2E 仿真；配置范围为 60..86400）。 */
    public static final int MIN_TIMEOUT_SECONDS = 5;
    /** CLI 允许的最大总超时（秒）。 */
    public static final int MAX_TIMEOUT_SECONDS = 86_400;
    /** 默认 token 环境变量名。 */
    public static final String DEFAULT_TOKEN_ENV = "SAVESYNC_GITHUB_TOKEN";

    /** 存档仓库绝对路径。 */
    public final Path repo;
    /** 被监控的游戏进程 PID。 */
    public final long parentPid;
    /** 轮询间隔（秒，5–120）。 */
    public final int intervalSeconds;
    /** 同步分支。 */
    public final String branch;
    /** allowlist；null 表示未传（沿用 SyncConfig 默认）。 */
    public final List<String> allowedRemotes;
    /** 禁写名单（默认空）。 */
    public final List<String> pushBlockedRemotes;
    /** 是否允许公开仓同步。 */
    public final boolean allowPublicRemoteSync;
    /** token 环境变量名。 */
    public final String tokenEnv;
    /** token 文件（可 null）。 */
    public final Path tokenFile;
    /** 提交作者名。 */
    public final String authorName;
    /** 提交作者邮箱。 */
    public final String authorEmail;
    /** 分片阈值覆盖（可 null）。 */
    public final Long chunkThresholdBytes;
    /** 分片大小覆盖（可 null）。 */
    public final Long chunkSizeBytes;
    /** 单批字节上限覆盖（可 null）。 */
    public final Long pushBatchBytes;
    /** 单批文件数上限覆盖（可 null）。 */
    public final Integer pushBatchMaxFiles;
    /** 追加排除规则（可空列表）。 */
    public final List<String> extraExcludeRules;
    /** helper 日志文件（可 null = 仅控制台）。 */
    public final Path logFile;
    /** IPC state 目录（可 null = 不启用状态/取消 IPC；模组传入 {@code <gameDir>/config/savesync/helpers}）。 */
    public final Path stateDir;
    /** 是否启用系统托盘通知（默认 true）。 */
    public final boolean tray;
    /** 最终通知后停留秒数（默认 6；仅托盘实际可用时生效）。 */
    public final int dwellSeconds;
    /** 同步总超时（秒；默认 3600；从实际开始同步起算，不含 WAITING；CLI 5..86400）。 */
    public final int timeoutSeconds;
    /** 推送 journal 文件（可 null = 使用 {@code <repo>/.git/savesync/push-journal.json}）。 */
    public final Path journalFile;
    /** 是否 --resume：跳过等待父进程，立即续推 journal 中未完成批次/剩余改动。 */
    public final boolean resume;

    private HelperOptions(Builder b) {
        this.repo = b.repo;
        this.parentPid = b.parentPid;
        this.intervalSeconds = b.intervalSeconds;
        this.branch = b.branch;
        this.allowedRemotes = b.allowedRemotes == null ? null : List.copyOf(b.allowedRemotes);
        this.pushBlockedRemotes = List.copyOf(b.pushBlockedRemotes);
        this.allowPublicRemoteSync = b.allowPublicRemoteSync;
        this.tokenEnv = b.tokenEnv;
        this.tokenFile = b.tokenFile;
        this.authorName = b.authorName;
        this.authorEmail = b.authorEmail;
        this.chunkThresholdBytes = b.chunkThresholdBytes;
        this.chunkSizeBytes = b.chunkSizeBytes;
        this.pushBatchBytes = b.pushBatchBytes;
        this.pushBatchMaxFiles = b.pushBatchMaxFiles;
        this.extraExcludeRules = List.copyOf(b.extraExcludeRules);
        this.logFile = b.logFile;
        this.stateDir = b.stateDir;
        this.tray = b.tray;
        this.dwellSeconds = b.dwellSeconds;
        this.timeoutSeconds = b.timeoutSeconds;
        this.journalFile = b.journalFile;
        this.resume = b.resume;
    }

    /** 参数解析/校验错误（主类应以退出码 2 结束）。 */
    public static final class UsageException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        /**
         * 构造。
         *
         * @param message 中文错误说明
         */
        public UsageException(String message) {
            super(message);
        }
    }

    private static final class Builder {
        Path repo;
        long parentPid;
        int intervalSeconds = DEFAULT_INTERVAL_SECONDS;
        String branch = SyncConfig.DEFAULT_BRANCH;
        List<String> allowedRemotes;
        final List<String> pushBlockedRemotes = new ArrayList<>();
        boolean allowPublicRemoteSync = false;
        String tokenEnv = DEFAULT_TOKEN_ENV;
        Path tokenFile;
        String authorName = SyncConfig.DEFAULT_AUTHOR_NAME;
        String authorEmail = SyncConfig.DEFAULT_AUTHOR_EMAIL;
        Long chunkThresholdBytes;
        Long chunkSizeBytes;
        Long pushBatchBytes;
        Integer pushBatchMaxFiles;
        final List<String> extraExcludeRules = new ArrayList<>();
        Path logFile;
        Path stateDir;
        boolean tray = true;
        int dwellSeconds = DEFAULT_DWELL_SECONDS;
        int timeoutSeconds = HelperTimeouts.DEFAULT_TIMEOUT_SECONDS;
        Path journalFile;
        boolean resume;
    }

    /**
     * 解析命令行参数。
     *
     * @param args 原始参数（不含程序名）
     * @return 校验通过的选项
     * @throws UsageException 未知参数、缺少必填项或值非法时
     */
    public static HelperOptions parse(String[] args) {
        Builder b = new Builder();
        String[] a = args == null ? new String[0] : args;
        for (int i = 0; i < a.length; i++) {
            String raw = a[i];
            if (raw == null) {
                continue;
            }
            if (raw.equals("--help") || raw.equals("-h")) {
                // 主类在 parse 前已处理 --help；这里宽容跳过。
                continue;
            }
            if (raw.equals("--resume")) {
                b.resume = true;
                continue;
            }
            if (!raw.startsWith("--") || raw.equals("--")) {
                throw new UsageException("无法识别的参数: " + raw + "（参数必须以 -- 开头；用法见 --help）");
            }
            String name;
            String value;
            int eq = raw.indexOf('=');
            if (eq > 0) {
                name = raw.substring(0, eq);
                value = raw.substring(eq + 1);
            } else {
                name = raw;
                if (i + 1 >= a.length) {
                    throw new UsageException("参数 " + name + " 缺少值");
                }
                value = a[++i];
            }
            switch (name) {
                case "--repo":
                    b.repo = parseAbsolutePath(name, value);
                    break;
                case "--parent-pid":
                    b.parentPid = parseLong(name, value, 1L, Long.MAX_VALUE);
                    break;
                case "--interval-seconds": {
                    long v = parseLong(name, value, MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS);
                    b.intervalSeconds = (int) v;
                    break;
                }
                case "--branch":
                    b.branch = requireText(name, value);
                    checkNoWhitespace(name, b.branch);
                    break;
                case "--allowed-remote":
                    if (b.allowedRemotes == null) {
                        b.allowedRemotes = new ArrayList<>();
                    }
                    b.allowedRemotes.add(requireText(name, value));
                    break;
                case "--push-blocked-remote":
                    b.pushBlockedRemotes.add(requireText(name, value));
                    break;
                case "--allow-public-remote-sync":
                    b.allowPublicRemoteSync = parseBoolean(name, value);
                    break;
                case "--token-env":
                    b.tokenEnv = requireText(name, value);
                    break;
                case "--token-file":
                    b.tokenFile = parseAbsolutePath(name, value);
                    break;
                case "--author-name":
                    b.authorName = requireText(name, value);
                    checkNoNewline(name, b.authorName);
                    break;
                case "--author-email":
                    b.authorEmail = requireText(name, value);
                    checkNoNewline(name, b.authorEmail);
                    break;
                case "--chunk-threshold-bytes":
                    b.chunkThresholdBytes = parseLong(name, value, 1L, Long.MAX_VALUE);
                    break;
                case "--chunk-size-bytes":
                    b.chunkSizeBytes = parseLong(name, value, 1L, Long.MAX_VALUE);
                    break;
                case "--push-batch-bytes":
                    b.pushBatchBytes = parseLong(name, value, 1L, Long.MAX_VALUE);
                    break;
                case "--push-batch-max-files":
                    b.pushBatchMaxFiles = (int) parseLong(name, value, 1L, Integer.MAX_VALUE);
                    break;
                case "--exclude":
                    b.extraExcludeRules.add(value == null ? "" : value);
                    break;
                case "--log-file":
                    b.logFile = parseAbsolutePath(name, value);
                    break;
                case "--state-dir":
                    b.stateDir = parseAbsolutePath(name, value);
                    break;
                case "--tray":
                    b.tray = parseBoolean(name, value);
                    break;
                case "--dwell-seconds": {
                    long v = parseLong(name, value, 0L, MAX_DWELL_SECONDS);
                    b.dwellSeconds = (int) v;
                    break;
                }
                case "--timeout-seconds": {
                    long v = parseLong(name, value, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS);
                    b.timeoutSeconds = (int) v;
                    break;
                }
                case "--journal-file":
                    b.journalFile = parseAbsolutePath(name, value);
                    break;
                case "--resume":
                    b.resume = parseBoolean(name, value);
                    break;
                default:
                    throw new UsageException("未知参数: " + name + "（用法见 --help）");
            }
        }
        if (b.repo == null) {
            throw new UsageException("缺少必填参数 --repo <abs>");
        }
        if (b.parentPid <= 0) {
            throw new UsageException("缺少必填参数 --parent-pid <long>");
        }
        if (b.chunkThresholdBytes != null && b.chunkSizeBytes != null
                && b.chunkSizeBytes >= b.chunkThresholdBytes) {
            throw new UsageException("--chunk-size-bytes 必须小于 --chunk-threshold-bytes");
        }
        return new HelperOptions(b);
    }

    /**
     * 生效的 journal 文件：显式 {@code --journal-file} 优先，否则 {@code <repo>/.git/savesync/push-journal.json}。
     *
     * @return journal 文件绝对路径
     */
    public Path effectiveJournalFile() {
        return journalFile != null ? journalFile : PushJournal.defaultFile(repo);
    }

    private static Path parseAbsolutePath(String name, String value) {
        String v = requireText(name, value);
        Path p;
        try {
            p = Path.of(v);
        } catch (RuntimeException ex) {
            throw new UsageException(name + " 不是合法路径: " + v);
        }
        if (!p.isAbsolute()) {
            throw new UsageException(name + " 必须为绝对路径: " + v);
        }
        return p.normalize();
    }

    private static String requireText(String name, String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new UsageException("参数 " + name + " 的值不能为空");
        }
        return value.trim();
    }

    private static void checkNoNewline(String name, String value) {
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new UsageException("参数 " + name + " 不得包含换行");
        }
    }

    private static void checkNoWhitespace(String name, String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                throw new UsageException("参数 " + name + " 不得包含空白字符");
            }
        }
    }

    private static long parseLong(String name, String value, long min, long max) {
        String v = requireText(name, value);
        long parsed;
        try {
            parsed = Long.parseLong(v);
        } catch (NumberFormatException ex) {
            throw new UsageException("参数 " + name + " 必须为整数: " + v);
        }
        if (parsed < min || parsed > max) {
            throw new UsageException("参数 " + name + " 超出范围 [" + min + ", " + max + "]: " + parsed);
        }
        return parsed;
    }

    private static boolean parseBoolean(String name, String value) {
        String v = requireText(name, value).toLowerCase(Locale.ROOT);
        if ("true".equals(v)) {
            return true;
        }
        if ("false".equals(v)) {
            return false;
        }
        throw new UsageException("参数 " + name + " 必须为 true 或 false: " + value);
    }

    /**
     * 构造 {@link SyncConfig}（只使用显式传入的覆盖项，其余沿用 SyncConfig 默认值）。
     *
     * @param tokenSupplier token 提供者（可 null = 无 token；仅 HTTPS 远程需要）
     * @return SyncConfig（非法组合由 SyncConfig.build 抛 IllegalArgumentException）
     */
    public SyncConfig toSyncConfig(Supplier<String> tokenSupplier) {
        SyncConfig.Builder b = SyncConfig.builder(repo)
                .branch(branch)
                .authorName(authorName)
                .authorEmail(authorEmail)
                .allowPublicRemoteSync(allowPublicRemoteSync);
        if (allowedRemotes != null) {
            b.allowedRemotes(allowedRemotes);
        }
        if (!pushBlockedRemotes.isEmpty()) {
            b.pushBlockedRemotes(pushBlockedRemotes);
        }
        if (tokenSupplier != null) {
            b.tokenSupplier(tokenSupplier);
        }
        if (chunkThresholdBytes != null) {
            b.chunkThresholdBytes(chunkThresholdBytes);
        }
        if (chunkSizeBytes != null) {
            b.chunkSizeBytes(chunkSizeBytes);
        }
        if (pushBatchBytes != null) {
            b.pushBatchBytes(pushBatchBytes);
        }
        if (pushBatchMaxFiles != null) {
            b.pushBatchMaxFiles(pushBatchMaxFiles);
        }
        if (!extraExcludeRules.isEmpty()) {
            b.extraExcludeRules(extraExcludeRules);
        }
        return b.build();
    }

    /**
     * 用法文本（{@code --help} 输出；退出码 0）。
     *
     * @return 多行用法说明
     */
    public static String usage() {
        return String.join("\n",
                "SaveSync PushHelper —— 独立 post-exit 提交/推送助手（纯 Java，无 Minecraft 依赖）",
                "",
                "用法:",
                "  java -cp <savesync.jar> dev.savesync.helper.PushHelperMain --repo <abs> --parent-pid <pid> [选项]",
                "",
                "必填:",
                "  --repo <abs>                     受管存档仓库根目录（绝对路径，含 .git）",
                "  --parent-pid <long>              要监控的游戏进程 PID；该进程退出后执行 autoPush",
                "",
                "可选:",
                "  --interval-seconds N             轮询父进程间隔秒数，默认 15，范围 5..120",
                "  --branch <name>                  同步分支，默认 main",
                "  --allowed-remote <url>           allowlist，可重复；不传 = SyncConfig 默认 allowlist",
                "  --push-blocked-remote <url>      禁写远程，可重复，默认空",
                "  --allow-public-remote-sync B     是否允许公开仓同步 true|false，默认 false",
                "  --token-env <NAME>               token 环境变量名，默认 SAVESYNC_GITHUB_TOKEN",
                "  --token-file <abs>               token 文件（首个非空非 # 行；UTF-8 BOM 兼容；可不存在）",
                "  --author-name <name>             提交作者名，默认 SaveSync",
                "  --author-email <email>           提交作者邮箱，默认 savesync@localhost",
                "  --chunk-threshold-bytes N        大文件分片阈值（字节），默认 41943040",
                "  --chunk-size-bytes N             单块字节数，默认 20971520",
                "  --push-batch-bytes N             单批推送字节上限，默认 536870912",
                "  --push-batch-max-files N         单批文件数上限，默认 1500",
                "  --exclude <gitignore-rule>       追加排除规则，可重复（内建受管规则不可删除）",
                "  --log-file <abs>                 日志文件（追加 UTF-8）；不传 = 仅 stdout",
                "  --state-dir <abs>                IPC 状态/取消目录（<gameDir>/config/savesync/helpers）；不传 = 不启用",
                "  --tray true|false                是否显示系统托盘通知，默认 true",
                "  --dwell-seconds N                最终通知后停留秒数，默认 6，范围 0..120（仅 --tray true 时生效；--tray false 不等待）",
                "  --timeout-seconds N              同步总超时秒数，默认 3600，范围 5..86400（从实际开始同步起算，不含等待游戏退出；",
                "                                   超时后 cancelRunning，journal=TIMED_OUT，helper 自行退出）",
                "  --journal-file <abs>             分片推送 journal 路径，默认 <repo>/.git/savesync/push-journal.json",
                "  --resume                         跳过等待父进程，立即续推 journal 未完成批次与剩余工作区改动",
                "  --help, -h                       打印本用法并退出 0",
                "",
                "退出码:",
                "  0  autoPush 成功（含“已推送”与“无需推送”）",
                "  1  autoPush 失败（本地提交/工作区保留，可稍后重试）",
                "  2  参数/配置非法（含未知参数）",
                "  3  未预期内部错误",
                "",
                "说明:",
                "  * 父进程已退出时立即处理（不等待 interval）；父进程存活时每 interval 秒检查一次。",
                "  * 监听使用 ProcessHandle + 启动时间（防 PID 复用），不依赖父进程句柄。",
                "  * token 只从 --token-env / --token-file 读取并交由 core 经 GIT_CONFIG_VALUE_* 注入，",
                "    不写入 argv、日志、通知、remote URL 或 .git/config。",
                "  * 托盘不可用/headless/初始化失败时只写日志（traySupported=false），不影响同步结果与退出码。",
                "  * 两个 helper 同时处理同一仓库没有跨进程锁：可能一方推送成功、另一方 noChanges 或非快进失败；",
                "    不丢本地提交、不强推；单实例/去重由调用方（模组）负责。",
                "  * --resume 仍要求 --repo/--parent-pid（传当前游戏 pid）；启动即写 state（phase=PUSHING）并把 journal 置 ACTIVE，",
                "    不写 WAITING；随后正常 autoPush（先补推 COMMITTED 未推提交，再提交剩余工作区改动并分批推送）。",
                "  * 取消：同步进行中收到 control cancel 立即 journal=CANCEL_PENDING；估算时限",
                "    HelperTimeouts.cancelSeconds(remainingBytes) 内完成→COMPLETED/CANCELLED 终态+ack；超时未完成→journal 保持",
                "    CANCEL_PENDING、ack=CANCEL_FAILED、state=FAILED、helper 退出 1，下次可“继续取消”。",
                "  * 指定 --state-dir 时启用本机文件 IPC：<repoKey>.state.json（每 ~2s 心跳）、",
                "    <repoKey>.control.json（模组写 {requestId,action:\"cancel\",requestedAtMs}）、",
                "    <repoKey>.ack.json（helper 写 {requestId,status,message,updatedAtMs}）；不开放网络端口、不含 token。",
                "    取消回执 status：CANCELLED / ALREADY_DONE / NOT_RUNNING / CANCEL_FAILED。",
                "  * 退出码：0=成功（含无需推送）或经 control 请求的取消；1=autoPush 失败且非用户取消；2=参数/配置；3=未预期。",
                "  * 等待期间收到中断（如进程被结束）则不执行同步，直接退出 0。");
    }
}
