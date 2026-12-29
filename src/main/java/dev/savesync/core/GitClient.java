package dev.savesync.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Git 子进程封装（CONTRACT §3.6 / §6.1）。纯 Java 标准库，无 MC 依赖。
 *
 * <p><b>非交互：</b>所有子进程强制 {@code GIT_TERMINAL_PROMPT=0}、{@code GCM_INTERACTIVE=never}、
 * {@code GIT_ASKPASS=""}、{@code LC_ALL=C}；stdout/stderr 按 UTF-8 解码。</p>
 *
 * <p><b>认证（不落盘、不进 argv）：</b>仅当实际 fetch/push URL 中存在 {@code https://} 时，
 * 通过 {@code GIT_CONFIG_COUNT}/{@code GIT_CONFIG_KEY_i}/{@code GIT_CONFIG_VALUE_i} 环境变量
 * 为每个 https 主机注入 {@code http.https://<host>/.extraHeader = AUTHORIZATION: basic <base64(user:token)>}。
 * token 只在构造该环境时向 {@link SyncConfig#tokenSupplier} 取一次；绝不写入 remote URL/argv/.git/config，
 * 并注册到 {@link Log} 脱敏集合，日志与异常消息一律经 {@link Log#sanitize(String)}。本地路径/file://
 * 远程不索取 token、不注入 header。</p>
 *
 * <p><b>工作区树：</b>{@link #computeWorktreeTree} 在 {@code .git/} 内创建临时
 * {@code GIT_INDEX_FILE}（{@code read-tree HEAD} → 可选从临时 index 移除“已跟踪但应按受管规则排除”的路径
 * → {@code add -A -- .} → {@code write-tree}），不动真实 index/HEAD；结束后删除临时 index 与 {@code .lock}。</p>
 *
 * <p><b>取消：</b>{@link CancelToken} 由 {@link SyncService#close()} 触发；等待子进程时每 250ms 检查取消/中断，
 * 取消时 {@code destroyForcibly()} 并抛 {@link SyncErrorCode#CANCELLED}。</p>
 *
 * <p><b>路径与 stdin：</b>{@code --pathspec-from-file=- --pathspec-file-nul} + UTF-8 NUL 分隔路径，
 * 配合 {@code --literal-pathspecs} 避免 Windows 命令行长限制与文件名通配歧义。</p>
 */
public final class GitClient {
    /** 固定使用的远程名（CONTRACT 规定始终为 origin）。 */
    public static final String ORIGIN = "origin";

    /** 默认认证用户名。 */
    public static final String DEFAULT_AUTH_USERNAME = SyncConfig.DEFAULT_AUTH_USERNAME;

    /** 仓库根目录（绝对规范路径）。 */
    private final Path repo;

    /** HTTP Basic 认证用户名。 */
    private final String authUsername;

    /** token 提供者（可 null）。 */
    private final java.util.function.Supplier<String> tokenSupplier;

    /** 本地命令超时（秒）。 */
    private final int localTimeoutSeconds;

    /** fetch 超时（秒）。 */
    private final int fetchTimeoutSeconds;

    /** 单批 push 超时（秒）。 */
    private final int pushTimeoutSeconds;

    /** 取消信号（可 null）。 */
    private volatile CancelToken cancelToken;

    /**
     * 仅本地操作的 Git 客户端（不联网、不索取 token；供扫描/本地查询使用）。
     *
     * @param repo 仓库根目录
     */
    public GitClient(Path repo) {
        this(repo, DEFAULT_AUTH_USERNAME, null,
                SyncConfig.DEFAULT_GIT_TIMEOUT_SECONDS, SyncConfig.DEFAULT_FETCH_TIMEOUT_SECONDS,
                SyncConfig.DEFAULT_PUSH_TIMEOUT_SECONDS);
    }

    /**
     * 按 {@link SyncConfig} 构造完整 Git 客户端。
     *
     * @param config 同步配置
     */
    public GitClient(SyncConfig config) {
        this(config.repo, config.authUsername, config.tokenSupplier,
                config.gitTimeoutSeconds, config.fetchTimeoutSeconds, config.pushTimeoutSeconds);
    }

    /**
     * 内部构造。
     *
     * @param repo                 仓库根目录
     * @param authUsername         认证用户名
     * @param tokenSupplier        token 提供者（可 null）
     * @param localTimeoutSeconds  本地命令超时
     * @param fetchTimeoutSeconds  fetch 超时
     * @param pushTimeoutSeconds   push 超时
     */
    private GitClient(Path repo, String authUsername, java.util.function.Supplier<String> tokenSupplier,
                      int localTimeoutSeconds, int fetchTimeoutSeconds, int pushTimeoutSeconds) {
        this.repo = repo.toAbsolutePath().normalize();
        this.authUsername = (authUsername == null || authUsername.isBlank())
                ? DEFAULT_AUTH_USERNAME : authUsername.trim();
        this.tokenSupplier = tokenSupplier;
        this.localTimeoutSeconds = localTimeoutSeconds;
        this.fetchTimeoutSeconds = fetchTimeoutSeconds;
        this.pushTimeoutSeconds = pushTimeoutSeconds;
    }

    /**
     * 返回仓库根目录。
     *
     * @return 仓库根目录
     */
    public Path repo() {
        return repo;
    }

    /**
     * 设置取消信号（由 {@link SyncService} 调用；包内使用）。
     *
     * @param cancelToken 取消信号，可为 null
     */
    void setCancelToken(CancelToken cancelToken) {
        this.cancelToken = cancelToken;
    }

    /**
     * 返回本地命令超时秒数。
     *
     * @return 秒数
     */
    public int localTimeoutSeconds() {
        return localTimeoutSeconds;
    }

    /**
     * 返回 fetch 超时秒数。
     *
     * @return 秒数
     */
    public int fetchTimeoutSeconds() {
        return fetchTimeoutSeconds;
    }

    /**
     * 返回单批 push 超时秒数。
     *
     * @return 秒数
     */
    public int pushTimeoutSeconds() {
        return pushTimeoutSeconds;
    }

    // ------------------------------------------------------------------
    // 进程执行与认证环境
    // ------------------------------------------------------------------

    /**
     * 取消信号：由 {@link SyncService#close()} 置位并中断当前执行线程；{@link GitClient} 等待子进程时检查。
     */
    public static final class CancelToken {
        /** 是否已取消。 */
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        /** 当前正在执行 mutating 操作的线程（可 null）。 */
        private volatile Thread runner;

        /**
         * 标记一次操作开始（记录当前线程）。
         */
        public void begin() {
            runner = Thread.currentThread();
        }

        /**
         * 标记一次操作结束（清除当前线程记录）。
         */
        public void end() {
            if (runner == Thread.currentThread()) {
                runner = null;
            }
        }

        /**
         * 取消：置位并中断当前执行线程；幂等；不等待。
         */
        public void cancel() {
            cancelled.set(true);
            Thread t = runner;
            if (t != null) {
                t.interrupt();
            }
        }

        /**
         * 是否已取消。
         *
         * @return 已取消返回 true
         */
        public boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * 若已取消则抛出 {@link SyncErrorCode#CANCELLED}。
         */
        public void check() {
            if (cancelled.get()) {
                throw new GitError(SyncErrorCode.CANCELLED, "同步操作已被取消/服务正在关闭");
            }
        }
    }

    /**
     * 构造 git 命令（含 {@code -C <repo>}）。不含任何 token（token 只在环境变量里）。
     *
     * @param args git 子命令参数
     * @return 完整命令行列表
     */
    public List<String> buildCommand(List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toString());
        cmd.addAll(args);
        return cmd;
    }

    /**
     * 构造子进程环境（含非交互设置与按需认证 header）。
     *
     * <p><b>警告：</b>返回的 map 在联网且远程为 https 时包含 token（{@code GIT_CONFIG_VALUE_0}），
     * 仅供子进程环境使用与白盒测试检查；<b>严禁</b>记录到日志、写入文件或返回给 UI。</p>
     *
     * @param network  是否联网命令（fetch/push/ls-remote 等）
     * @param extraEnv 额外环境变量（如 GIT_INDEX_FILE），可为 null
     * @return 环境变量 map（新副本）
     */
    public Map<String, String> buildEnvironment(boolean network, Map<String, String> extraEnv) {
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_ASKPASS", "");
        env.put("LC_ALL", "C");
        // 禁止 git 的“opportunistic index refresh”：status/diff/ls-files 等只读命令不得
        // 顺手重写 .git/index 的 stat cache。世界打开期间 status()/evaluate() 必须保持纯只读
        // （不改 .git/index mtime/内容）；写操作（add/commit/reset/stash 等）走必需锁，不受影响。
        env.put("GIT_OPTIONAL_LOCKS", "0");
        if (network) {
            LinkedHashSet<String> hosts = httpsHosts();
            if (!hosts.isEmpty()) {
                String token = resolveToken();
                if (token.isEmpty()) {
                    throw new GitError(SyncErrorCode.AUTH_MISSING,
                            "未配置 GitHub token：访问 https 远程需要 token，请在模组配置中提供后重试");
                }
                if (looksLikePlaceholder(token)) {
                    throw new GitError(SyncErrorCode.AUTH_MISSING,
                            "GitHub token 仍是占位符，请在模组配置中填写真实 token 后重试");
                }
                String basic = Base64.getEncoder().encodeToString(
                        (authUsername + ":" + token).getBytes(StandardCharsets.UTF_8));
                Log.registerSecret(token);
                Log.registerSecret(basic);
                int index = 0;
                for (String hostPort : hosts) {
                    env.put("GIT_CONFIG_KEY_" + index, "http.https://" + hostPort + "/.extraHeader");
                    env.put("GIT_CONFIG_VALUE_" + index, "AUTHORIZATION: basic " + basic);
                    index++;
                }
                env.put("GIT_CONFIG_COUNT", Integer.toString(index));
            }
        }
        if (extraEnv != null) {
            env.putAll(extraEnv);
        }
        return env;
    }

    /**
     * 取一次 token（trim；异常包装为 AUTH_MISSING，消息不含 token）。
     *
     * @return token 或空串（未配置）
     */
    private String resolveToken() {
        if (tokenSupplier == null) {
            return "";
        }
        try {
            String token = tokenSupplier.get();
            return token == null ? "" : token.trim();
        } catch (RuntimeException ex) {
            throw new GitError(SyncErrorCode.AUTH_MISSING,
                    "读取 GitHub token 失败（token 提供者抛出异常）: " + ex.getClass().getSimpleName(), ex);
        }
    }

    /**
     * 判断 token 是否像占位符（避免把 "PLACEHOLDER" 当真 token 发往网络）。
     *
     * @param token token
     * @return 像占位符返回 true
     */
    private static boolean looksLikePlaceholder(String token) {
        String upper = token.toUpperCase(Locale.ROOT);
        return upper.contains("PLACEHOLDER") || upper.contains("YOUR_TOKEN") || upper.contains("CHANGE_ME")
                || upper.contains("REPLACE_ME") || upper.equals("TOKEN") || upper.startsWith("<");
    }

    /**
     * 收集实际 fetch/push URL 中的 https 主机（{@code host[:port]}，默认 443 省略）。
     *
     * @return 去重后的主机列表（保持顺序）
     */
    private LinkedHashSet<String> httpsHosts() {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        List<String> urls = new ArrayList<>();
        urls.addAll(remoteUrls(false));
        urls.addAll(remoteUrls(true));
        for (String url : urls) {
            String hostPort = httpsHostPort(url);
            if (hostPort != null) {
                hosts.add(hostPort);
            }
        }
        return hosts;
    }

    /**
     * 从 URL 提取 https 的 {@code host[:port]}；非 https 返回 null。
     *
     * @param rawUrl 原始 URL
     * @return host[:port] 或 null
     */
    static String httpsHostPort(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String s = rawUrl.trim();
        if (!s.regionMatches(true, 0, "https://", 0, 8)) {
            return null;
        }
        String rest = s.substring(8);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        authority = authority.toLowerCase(Locale.ROOT);
        int colon = authority.lastIndexOf(':');
        if (colon > 0 && authority.indexOf(']') < colon) {
            String port = authority.substring(colon + 1);
            if ("443".equals(port)) {
                authority = authority.substring(0, colon);
            }
        }
        return authority.isEmpty() ? null : authority;
    }

    /**
     * 读取 origin 的 fetch URL 列表（{@code git remote get-url --all origin}；只读、本地）。
     *
     * @return 原始 URL 列表（可能为空）
     */
    public List<String> remoteUrls(boolean push) {
        GitResult result = remoteGetUrls(push);
        List<String> urls = new ArrayList<>();
        if (result.exitCode == 0) {
            for (String line : result.stdout.split("\\R")) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    urls.add(t);
                }
            }
        }
        return urls;
    }

    /**
     * 执行只读的 {@code git remote get-url [--push] --all origin}。
     *
     * @param push true 取 push URL，false 取 fetch URL
     * @return 原始结果
     */
    public GitResult remoteGetUrls(boolean push) {
        List<String> args = new ArrayList<>();
        args.add("remote");
        args.add("get-url");
        if (push) {
            args.add("--push");
        }
        args.add("--all");
        args.add(ORIGIN);
        return runAllowFailure(args);
    }

    /**
     * 执行一条 Git 命令（核心实现）。
     *
     * @param args       git 参数（不含可执行文件与 {@code -C}）；不得含 token
     * @param network    是否联网（true 时按 https 远程注入认证环境）
     * @param check      非零退出码时是否抛 {@link GitError}
     * @param extraEnv   额外环境变量，可为 null
     * @param timeoutSec 超时秒数（&gt;0）
     * @param stdinText  写入子进程 stdin 的 UTF-8 文本（可含 NUL），可为 null
     * @return 执行结果（原始 stdout/stderr，未脱敏）
     */
    public GitResult run(List<String> args, boolean network, boolean check,
                         Map<String, String> extraEnv, int timeoutSec, String stdinText) {
        CancelToken cancel = this.cancelToken;
        if (cancel != null) {
            cancel.check();
        }
        List<String> cmd = buildCommand(args);
        Map<String, String> env;
        try {
            env = buildEnvironment(network, extraEnv);
        } catch (GitError ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new GitError(SyncErrorCode.UNKNOWN, "构造 git 子进程环境失败: " + ex.getMessage(), ex);
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repo.toFile());
        pb.environment().clear();
        pb.environment().putAll(env);

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.GIT_NOT_FOUND,
                    "无法启动 git 进程（请确认已安装 git 并在 PATH 中）: " + Log.redact(String.join(" ", args)), ex);
        }

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread outThread = new Thread(() -> copyStream(process.getInputStream(), outBuf), "savesync-git-out");
        Thread errThread = new Thread(() -> copyStream(process.getErrorStream(), errBuf), "savesync-git-err");
        outThread.setDaemon(true);
        errThread.setDaemon(true);
        outThread.start();
        errThread.start();

        IOException writeFailure = null;
        try (OutputStream os = process.getOutputStream()) {
            if (stdinText != null) {
                os.write(stdinText.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ex) {
            writeFailure = ex;
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSec));
        boolean finished = false;
        while (true) {
            if (cancel != null && cancel.isCancelled()) {
                destroy(process);
                joinQuietly(outThread, 2000);
                joinQuietly(errThread, 2000);
                throw new GitError(SyncErrorCode.CANCELLED, "git 命令已取消: " + String.join(" ", args));
            }
            long remainNanos = deadlineNanos - System.nanoTime();
            if (remainNanos <= 0) {
                break;
            }
            try {
                finished = process.waitFor(Math.min(250L, TimeUnit.NANOSECONDS.toMillis(remainNanos) + 1L),
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                destroy(process);
                joinQuietly(outThread, 2000);
                joinQuietly(errThread, 2000);
                throw new GitError(SyncErrorCode.CANCELLED, "等待 git 进程被中断: " + String.join(" ", args), ex);
            }
            if (finished) {
                break;
            }
        }
        if (!finished) {
            destroy(process);
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            joinQuietly(outThread, 2000);
            joinQuietly(errThread, 2000);
            throw new GitError(SyncErrorCode.GIT_TIMEOUT,
                    "git 命令超时（" + timeoutSec + "s）: " + String.join(" ", args));
        }
        try {
            outThread.join(30000);
            errThread.join(30000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            destroy(process);
            throw new GitError(SyncErrorCode.CANCELLED, "等待 git 输出线程被中断", ex);
        }
        if (cancel != null && cancel.isCancelled()) {
            throw new GitError(SyncErrorCode.CANCELLED, "git 命令已取消: " + String.join(" ", args));
        }
        int exit = process.exitValue();
        String stdout = new String(outBuf.toByteArray(), StandardCharsets.UTF_8);
        String stderr = new String(errBuf.toByteArray(), StandardCharsets.UTF_8);
        GitResult result = new GitResult(exit, stdout, stderr);
        if (exit != 0) {
            if (check) {
                throw new GitError(SyncErrorCode.GIT_FAILED,
                        "git " + String.join(" ", args) + " 失败 (exit=" + exit + "):\n" + result.combined());
            }
            return result;
        }
        if (writeFailure != null) {
            throw new GitError(SyncErrorCode.IO_ERROR, "写入 git 标准输入失败: " + String.join(" ", args), writeFailure);
        }
        return result;
    }

    /**
     * 强制销毁子进程并关闭管道（取消/超时路径）。
     *
     * @param process 子进程
     */
    private static void destroy(Process process) {
        try {
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            // 已退出/无法销毁时不掩盖主错误。
        }
        try {
            process.getOutputStream().close();
        } catch (IOException | RuntimeException ignored) {
            // 忽略。
        }
    }

    /**
     * 限时等待线程结束（不抛出）。
     *
     * @param thread 线程
     * @param millis 毫秒
     */
    private static void joinQuietly(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 将输入流全部复制到输出缓冲（后台线程使用，避免管道阻塞）。
     *
     * @param in  输入流
     * @param out 输出缓冲
     */
    private static void copyStream(InputStream in, ByteArrayOutputStream out) {
        byte[] buffer = new byte[8192];
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
        } catch (IOException ignored) {
            // 子进程被销毁/流关闭时忽略读取异常，最终由退出码/超时/取消判断。
        }
    }

    /**
     * 执行本地 Git 命令（默认检查退出码、本地超时）。
     *
     * @param args git 参数
     * @return 执行结果
     */
    public GitResult run(List<String> args) {
        return run(args, false, true, null, localTimeoutSeconds, null);
    }

    /**
     * 执行联网 Git 命令（启用认证环境、默认检查退出码）。
     *
     * @param args       git 参数
     * @param timeoutSec 超时秒数
     * @return 执行结果
     */
    public GitResult runNetwork(List<String> args, int timeoutSec) {
        return run(args, true, true, null, timeoutSec, null);
    }

    /**
     * 执行一条允许失败的本地 Git 命令（不抛异常，由调用方检查退出码）。
     *
     * @param args git 参数
     * @return 执行结果
     */
    public GitResult runAllowFailure(List<String> args) {
        return run(args, false, false, null, localTimeoutSeconds, null);
    }

    /**
     * 执行一条允许失败的联网 Git 命令（不抛异常，由调用方检查退出码）。
     *
     * @param args       git 参数
     * @param timeoutSec 超时秒数
     * @return 执行结果
     */
    public GitResult runNetworkAllowFailure(List<String> args, int timeoutSec) {
        return run(args, true, false, null, timeoutSec, null);
    }

    /**
     * 执行本地命令并返回去除首尾空白的 stdout。
     *
     * @param args git 参数
     * @return stdout
     */
    public String stdout(List<String> args) {
        return stdout(args, null);
    }

    /**
     * 执行本地命令（可附加环境变量）并返回去除首尾空白的 stdout。
     *
     * @param args      git 参数
     * @param extraEnv  额外环境变量，可为 null
     * @return stdout
     */
    public String stdout(List<String> args, Map<String, String> extraEnv) {
        return run(args, false, true, extraEnv, localTimeoutSeconds, null).stdout.trim();
    }

    // ------------------------------------------------------------------
    // 查询与基础操作
    // ------------------------------------------------------------------

    /**
     * 解析 Git 引用并返回完整对象 SHA（失败抛异常）。
     *
     * @param rev 引用表达式（如 HEAD、origin/main、HEAD^{tree}）
     * @return 完整 SHA/对象 ID
     */
    public String revParse(String rev) {
        return stdout(List.of("rev-parse", rev));
    }

    /**
     * 解析 Git 引用；失败返回 null（不抛异常）。
     *
     * @param rev 引用表达式
     * @return SHA 或 null
     */
    public String tryRevParse(String rev) {
        GitResult result = runAllowFailure(List.of("rev-parse", "--verify", "-q", rev));
        if (result.exitCode != 0) {
            return null;
        }
        String out = result.stdout.trim();
        return out.isEmpty() ? null : out;
    }

    /**
     * 判断 ancestor 是否为 descendant 的祖先提交。
     *
     * @param ancestor   祖先提交 SHA
     * @param descendant 后代提交 SHA
     * @return 是祖先返回 true
     */
    public boolean isAncestor(String ancestor, String descendant) {
        return runAllowFailure(List.of("merge-base", "--is-ancestor", ancestor, descendant)).exitCode == 0;
    }

    /**
     * 收集本地 HEAD 历史中所有 commit 的 tree hash。
     *
     * @return tree hash 集合（HEAD 不存在时为空）
     */
    public Set<String> localHistoryTrees() {
        GitResult result = runAllowFailure(List.of("log", "--format=%T", "HEAD"));
        Set<String> trees = new LinkedHashSet<>();
        if (result.exitCode != 0) {
            return trees;
        }
        for (String line : result.stdout.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                trees.add(trimmed);
            }
        }
        return trees;
    }

    /**
     * 定位当前仓库的 git 目录（支持 worktree 返回相对路径）。
     *
     * @return git 目录绝对规范路径
     */
    public Path gitDir() {
        String raw = stdout(List.of("rev-parse", "--git-dir"));
        Path dir = Paths.get(raw);
        if (!dir.isAbsolute()) {
            dir = repo.resolve(dir);
        }
        return dir.normalize();
    }

    /**
     * 当前目录是否是 Git 工作树（只读本地探测）。
     *
     * @return 是返回 true
     */
    public boolean isRepository() {
        GitResult r = runAllowFailure(List.of("rev-parse", "--is-inside-work-tree"));
        return r.exitCode == 0 && "true".equalsIgnoreCase(r.stdout.trim());
    }

    /**
     * 是否已有 HEAD 提交（UNBORN 返回 false）。
     *
     * @return 有 HEAD 返回 true
     */
    public boolean hasHead() {
        return runAllowFailure(List.of("rev-parse", "--verify", "-q", "HEAD")).exitCode == 0;
    }

    /**
     * 读取本地 git 配置（允许失败；返回去除空白后的值，缺失为空串）。
     *
     * @param key 配置键（如 user.name）
     * @return 值或空串
     */
    public String configGet(String key) {
        GitResult r = runAllowFailure(List.of("config", "--get", key));
        return r.exitCode == 0 ? r.stdout.trim() : "";
    }

    /**
     * 确保提交身份可用：仅当有效 {@code user.name}/{@code user.email} 缺失时写仓库级配置
     * （{@code git config --local}，不修改全局配置）。
     *
     * @param name  作者名
     * @param email 作者邮箱
     */
    public void ensureIdentity(String name, String email) {
        if (configGet("user.name").isEmpty()) {
            run(List.of("config", "--local", "user.name", name));
        }
        if (configGet("user.email").isEmpty()) {
            run(List.of("config", "--local", "user.email", email));
        }
    }

    /**
     * 列出所有被跟踪路径（{@code git ls-files -z}，UTF-8 解码，正斜杠）。
     *
     * @return 跟踪路径列表
     */
    public List<String> trackedFiles() {
        GitResult result = run(List.of("ls-files", "-z"));
        return splitNul(result.stdout);
    }

    /**
     * 读取 {@code HEAD} 提交计数/待推提交列表。
     *
     * <p>若 {@code origin/<branch>} 不存在（远端分支尚未建立，例如 init 首次 push 失败后重试），
     * 返回 {@code rev-list --reverse HEAD}（全部本地提交，从旧到新），由调用方逐提交
     * {@code <sha>:refs/heads/<branch>} 推送（第一个提交创建远端分支）。</p>
     *
     * @param branch 分支名
     * @return 从旧到新的待推提交 SHA 列表
     */
    public List<String> listPendingCommits(String branch) {
        if (!hasHead()) {
            return List.of();
        }
        String remoteRef = "origin/" + branch;
        List<String> args = new ArrayList<>();
        args.add("rev-list");
        args.add("--reverse");
        if (tryRevParse(remoteRef) != null) {
            args.add(remoteRef + "..HEAD");
        } else {
            args.add("HEAD");
        }
        GitResult result = runAllowFailure(args);
        List<String> commits = new ArrayList<>();
        if (result.exitCode != 0) {
            return commits;
        }
        for (String line : result.stdout.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                commits.add(trimmed);
            }
        }
        return commits;
    }

    /**
     * 统计 {@code origin/<branch>..HEAD} 未推提交数（尽力而为；无法统计返回 -1）。
     *
     * <p>{@code origin/<branch>} 不存在但有 HEAD 时返回全部本地提交数；无 HEAD 返回 0。</p>
     *
     * @param branch 分支名
     * @return 数量；无法统计返回 -1
     */
    public int countPendingCommits(String branch) {
        if (!hasHead()) {
            return 0;
        }
        String remoteRef = "origin/" + branch;
        List<String> args = new ArrayList<>();
        args.add("rev-list");
        args.add("--count");
        if (tryRevParse(remoteRef) != null) {
            args.add(remoteRef + "..HEAD");
        } else {
            args.add("HEAD");
        }
        GitResult result = runAllowFailure(args);
        if (result.exitCode != 0) {
            return -1;
        }
        try {
            return Integer.parseInt(result.stdout.trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * 若指定路径当前被 Git 跟踪，则仅从 index 移除（保留工作区文件）。
     *
     * @param relPath 仓库相对路径
     */
    public void untrackPath(String relPath) {
        boolean tracked = runAllowFailure(List.of("ls-files", "--error-unmatch", "--", relPath)).exitCode == 0;
        if (tracked) {
            untrackPaths(List.of(relPath));
        }
    }

    /**
     * 批量从 index 移除路径（{@code git rm --cached --force --ignore-unmatch}，保留工作区文件）。
     *
     * <p>pathspec 以 UTF-8 + NUL 经 stdin 传入，配合 {@code --literal-pathspecs} 处理中文/空格/特殊字符。</p>
     *
     * @param relPaths 仓库相对路径（正斜杠）
     * @throws GitError 取消跟踪失败时（{@link SyncErrorCode#EXCLUDES_FAILED}）
     */
    public void untrackPaths(List<String> relPaths) {
        if (relPaths == null || relPaths.isEmpty()) {
            return;
        }
        String stdin = joinNul(relPaths);
        GitResult r = run(List.of("--literal-pathspecs", "rm", "--cached", "--quiet", "--ignore-unmatch", "--force",
                        "--pathspec-from-file=-", "--pathspec-file-nul"),
                false, false, null, Math.max(localTimeoutSeconds, 300), stdin);
        if (r.exitCode != 0) {
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED,
                    "取消跟踪受管排除路径失败（工作区文件未删除）: " + r.redactedCombined());
        }
    }

    /**
     * 判断路径是否被 git 忽略（{@code git check-ignore --no-index -q}；涵盖 .gitignore、info/exclude、
     * 全局 excludes；只读）。
     *
     * @param relPath 仓库相对路径
     * @return 被忽略返回 true（git 报错时保守返回 false）
     */
    public boolean isIgnored(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return false;
        }
        GitResult r = runAllowFailure(List.of("check-ignore", "--no-index", "-q", "--", relPath));
        return r.exitCode == 0;
    }

    /**
     * 批量判断路径当前是否被 git 忽略（{@code git check-ignore --stdin -z}；遵守 .gitignore、info/exclude 等）。
     *
     * <p>注意：<b>不</b>使用 {@code --no-index}——仍被 index 跟踪的文件不算 ignored；只有 untrack 之后
     * （{@code git rm --cached}）且命中忽略规则的路径才会出现在结果里。供 autoPush 在暂存阶段跳过
     * “已 staged 删除但仍留在工作区的历史误跟踪排除路径”（{@code git add} 显式 pathspec 遇到 ignored
     * 路径会报错），这些删除已由 untrack 写入 index，无需再次 add。</p>
     *
     * @param relPaths 仓库相对路径列表（正斜杠）
     * @return 被 git 忽略的路径集合（无则空集）
     * @throws GitError check-ignore 执行失败（exit 既非 0 也非 1）时
     */
    public Set<String> ignoredPaths(List<String> relPaths) {
        Set<String> ignored = new LinkedHashSet<>();
        if (relPaths == null || relPaths.isEmpty()) {
            return ignored;
        }
        GitResult r = run(List.of("check-ignore", "--stdin", "-z"), false, false, null,
                Math.max(localTimeoutSeconds, 120), joinNul(relPaths));
        if (r.exitCode == 1) {
            return ignored;
        }
        if (r.exitCode != 0) {
            throw new GitError(SyncErrorCode.GIT_FAILED,
                    "git check-ignore 失败 (exit=" + r.exitCode + "): " + r.redactedCombined());
        }
        ignored.addAll(splitNul(r.stdout));
        return ignored;
    }

    /**
     * 更新本地远程跟踪引用 {@code refs/remotes/origin/<branch>} 到指定提交。
     *
     * <p>在逐提交显式 refspec 推送后调用，保证随后 {@code origin/<branch>..HEAD} 的待推统计与
     * {@code origin/branch} 读取一致。</p>
     *
     * @param branch 分支名
     * @param sha    已成功推送到 origin/<branch> 的提交 SHA
     */
    public void updateRemoteTracking(String branch, String sha) {
        if (sha == null || sha.isEmpty()) {
            return;
        }
        runAllowFailure(List.of("update-ref", "refs/remotes/origin/" + branch, sha));
    }

    /**
     * 把路径列表拼成 UTF-8 NUL 分隔 stdin 文本（末尾带 NUL）。
     *
     * @param paths 路径列表
     * @return NUL 分隔文本
     */
    public static String joinNul(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            sb.append(p).append('\u0000');
        }
        return sb.toString();
    }

    /**
     * 拆分 NUL 分隔输出为路径列表（忽略空片段）。
     *
     * @param output 原始输出
     * @return 列表
     */
    public static List<String> splitNul(String output) {
        List<String> result = new ArrayList<>();
        if (output == null || output.isEmpty()) {
            return result;
        }
        for (String part : output.split("\u0000", -1)) {
            if (!part.isEmpty()) {
                result.add(part);
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 工作区 tree hash 与变化枚举
    // ------------------------------------------------------------------

    /**
     * 计算当前工作区（所有未忽略文件）的 Git tree hash，不修改真实 index/HEAD。
     *
     * <p>临时 {@code GIT_INDEX_FILE} 放在 {@code .git/} 内：{@code read-tree HEAD} 作为基线 →
     * {@code git add -A -- .}（遵守 .gitignore 与 .git/info/exclude）→ {@code write-tree}；
     * 结束后清理临时 index 与 {@code .lock}。</p>
     *
     * @return 工作区 tree hash
     */
    public String computeWorktreeTree() {
        return computeWorktreeTree(null);
    }

    /**
     * 计算工作区 tree hash，并可从<b>临时 index</b> 中移除“已跟踪但按受管规则应排除”的路径。
     *
     * <p>步骤：{@code read-tree HEAD} → {@code git ls-files -z} 列出基线路径，对
     * {@code removeFromIndex.test(path)} 为 true 的路径执行 {@code git rm --cached --force --ignore-unmatch}
     * （仅临时 index；不删除工作区文件）→ {@code add -A -- .}（被排除路径已由 .git/info/exclude 忽略，
     * 不会被重新加入）→ {@code write-tree}。这样工作区树反映“清理受管排除路径后应提交的树”。</p>
     *
     * @param removeFromIndex 需要从临时 index 移除的路径谓词；null 表示不额外移除
     * @return 工作区 tree hash
     */
    public String computeWorktreeTree(Predicate<String> removeFromIndex) {
        Path gitDir = gitDir();
        Path tmpIndex = gitDir.resolve("savesync-index-" + ProcessHandle.current().pid() + "-" + System.nanoTime());
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_INDEX_FILE", tmpIndex.toString());
        try {
            boolean hasHead = run(List.of("rev-parse", "--verify", "-q", "HEAD"),
                    false, false, env, 60, null).exitCode == 0;
            if (hasHead) {
                run(List.of("read-tree", "HEAD"), false, true, env, 180, null);
                if (removeFromIndex != null) {
                    GitResult ls = run(List.of("ls-files", "-z"), false, true, env, Math.max(localTimeoutSeconds, 300), null);
                    List<String> tracked = splitNul(ls.stdout);
                    List<String> toRemove = new ArrayList<>();
                    for (String path : tracked) {
                        if (removeFromIndex.test(path)) {
                            toRemove.add(path);
                        }
                    }
                    if (!toRemove.isEmpty()) {
                        GitResult rm = run(List.of("--literal-pathspecs", "rm", "--cached", "--quiet", "--ignore-unmatch",
                                        "--force", "--pathspec-from-file=-", "--pathspec-file-nul"),
                                false, false, env, Math.max(localTimeoutSeconds, 300), joinNul(toRemove));
                        if (rm.exitCode != 0) {
                            throw new GitError(SyncErrorCode.GIT_FAILED,
                                    "临时 index 移除受管排除路径失败: " + rm.redactedCombined());
                        }
                    }
                }
            }
            run(List.of("add", "-A", "--", "."), false, true, env, Math.max(localTimeoutSeconds, 600), null);
            return stdout(List.of("write-tree"), env);
        } finally {
            try {
                Files.deleteIfExists(tmpIndex);
                Files.deleteIfExists(Paths.get(tmpIndex.toString() + ".lock"));
            } catch (IOException ignored) {
                // 临时 index 清理失败不影响主流程。
            }
        }
    }

    /**
     * 枚举当前工作区所有未提交变化（已跟踪修改/删除 + 未被忽略的未跟踪文件）。
     *
     * <p>使用 {@code git -c status.renames=false status --porcelain=v1 -z --untracked-files=all} 并解析
     * NUL 分隔条目；返回按路径排序的 {@link Change} 列表；删除/已不在工作区的文件字节数计 0。</p>
     *
     * @return 未提交变化列表（按 path 排序）
     */
    public List<Change> listUncommittedChanges() {
        GitResult result = run(List.of("-c", "status.renames=false", "status",
                "--porcelain=v1", "-z", "--untracked-files=all"), false, true, null, Math.max(localTimeoutSeconds, 180), null);
        List<Change> changes = new ArrayList<>();
        String[] entries = result.stdout.split("\u0000", -1);
        for (String entry : entries) {
            if (entry.length() < 4) {
                continue;
            }
            String status = entry.substring(0, 2);
            if ("!!".equals(status)) {
                continue;
            }
            String relPath = entry.substring(3);
            if (relPath.isEmpty()) {
                continue;
            }
            Path target = repo.resolve(relPath);
            long bytes = Files.isRegularFile(target) ? sizeOf(target) : 0L;
            changes.add(new Change(relPath, bytes));
        }
        changes.sort(Comparator.comparing(c -> c.path));
        return changes;
    }

    /**
     * 读取文件大小，失败时返回 0（用于删除/异常路径的容错）。
     *
     * @param path 文件路径
     * @return 字节数
     */
    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException ex) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------
    // 错误分类
    // ------------------------------------------------------------------

    /** 认证失败特征（小写匹配）。 */
    private static final Pattern AUTH_HINTS = Pattern.compile(
            "authentication failed|invalid username or token|could not read username|could not read password|"
                    + "terminal prompts disabled|http basic: access denied|returned error: 401|returned error: 403|"
                    + "permission to .* denied|repository not found|remote: repository not found|access denied|"
                    + "bad credentials|authorization failed|invalid credentials|support for password authentication was removed");

    /** 非快进/远端领先特征（小写匹配）。 */
    private static final Pattern NON_FF_HINTS = Pattern.compile(
            "non-fast-forward|fetch first|updates were rejected|\\[rejected\\]|failed to push some refs|"
                    + "cannot lock ref|remote contains work that you do not have|stale info|is at .* but expected");

    /**
     * 按文本特征判断网络失败类别（AUTH_FAILED / NON_FAST_FORWARD / null）。
     *
     * @param text 错误文本（已脱敏与否均可）
     * @return 识别出的错误码或 null
     */
    public static SyncErrorCode classifyNetworkText(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (AUTH_HINTS.matcher(lower).find()) {
            return SyncErrorCode.AUTH_FAILED;
        }
        if (NON_FF_HINTS.matcher(lower).find()) {
            return SyncErrorCode.NON_FAST_FORWARD;
        }
        return null;
    }

    /**
     * 把 fetch 阶段的异常映射为错误码（AUTH_MISSING/AUTH_FAILED/FETCH_FAILED/GIT_NOT_FOUND/CANCELLED/...）。
     *
     * @param error 异常
     * @return 错误码
     */
    public static SyncErrorCode classifyFetchError(SyncException error) {
        SyncErrorCode code = error.code;
        if (code == SyncErrorCode.AUTH_MISSING || code == SyncErrorCode.GIT_NOT_FOUND
                || code == SyncErrorCode.CANCELLED || code == SyncErrorCode.SHUTDOWN) {
            return code;
        }
        SyncErrorCode byText = classifyNetworkText(error.getMessage());
        if (byText == SyncErrorCode.AUTH_FAILED) {
            return SyncErrorCode.AUTH_FAILED;
        }
        return SyncErrorCode.FETCH_FAILED;
    }

    /**
     * 把 push 阶段的异常映射为错误码（AUTH_MISSING/AUTH_FAILED/NON_FAST_FORWARD/PUSH_FAILED/...）。
     *
     * @param error 异常
     * @return 错误码
     */
    public static SyncErrorCode classifyPushError(SyncException error) {
        SyncErrorCode code = error.code;
        if (code == SyncErrorCode.AUTH_MISSING || code == SyncErrorCode.GIT_NOT_FOUND
                || code == SyncErrorCode.CANCELLED || code == SyncErrorCode.SHUTDOWN) {
            return code;
        }
        SyncErrorCode byText = classifyNetworkText(error.getMessage());
        if (byText != null) {
            return byText;
        }
        return SyncErrorCode.PUSH_FAILED;
    }
}
