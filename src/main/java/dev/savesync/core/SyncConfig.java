package dev.savesync.core;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 同步核心配置（CONTRACT §3.1）。纯值对象，不可变；不读 TOML、不读文件系统、不联网。
 *
 * <p>关键安全默认值：</p>
 * <ul>
 *   <li>{@link #allowedRemotes} 默认只含存档仓库 {@link #DEFAULT_MANAGED_REPO}
 *       （{@code https://github.com/Mr-J-D-J/Structure-1.git}，所有者明确选择公开；在 allowlist 中即受管，
 *       不属于 known-public）；用户可显式改 allowlist；</li>
 *   <li>{@link #pushBlockedRemotes} 默认空；{@link #allowPublicRemoteSync} 默认 false，
 *       此时 known-public 仓库（公开模组仓 {@link RemotePolicy#DEFAULT_PUBLIC_MOD_REPO}）仍由
 *       {@link RemotePolicy} 硬闸禁写；</li>
 *   <li>{@link #remote} 为 null 表示“不额外校验实际 fetch URL”；非 null 时必须是实际 fetch URL
 *       规范化后相等的仓库地址；</li>
 *   <li>token 只通过 {@link #tokenSupplier} 提供，仅在构造联网 git 子进程环境时调用，不缓存、不落盘。</li>
 * </ul>
 *
 * <p>构建：{@code SyncConfig.builder(repo).branch("main").allowedRemotes(List.of("https://github.com/me/save.git")).build()}。</p>
 */
public final class SyncConfig {
    /** 1 MiB 的字节数。 */
    public static final long MIB = 1024L * 1024L;

    /** 默认大文件分片阈值：40 MiB。 */
    public static final long DEFAULT_CHUNK_THRESHOLD_BYTES = 40L * MIB;

    /** 默认单块大小：20 MiB。 */
    public static final long DEFAULT_CHUNK_SIZE_BYTES = 20L * MIB;

    /** 默认单批 commit/push 字节上限：512 MiB。 */
    public static final long DEFAULT_PUSH_BATCH_BYTES = 512L * MIB;

    /** 默认单批文件数上限。 */
    public static final int DEFAULT_PUSH_BATCH_MAX_FILES = 1500;

    /**
     * 默认受管存档仓库（所有者明确选择公开；因在 allowlist 中而受管）：
     * {@code https://github.com/Mr-J-D-J/Structure-1.git}。
     * 模组源码仓 {@code save-sync-mod} 仅用于代码，不是默认存档仓库，仍是 known-public 禁写对象。
     */
    public static final String DEFAULT_MANAGED_REPO = "https://github.com/Mr-J-D-J/Structure-1.git";

    /** 默认同步分支。 */
    public static final String DEFAULT_BRANCH = "main";

    /** 默认 authUsername（GitHub fine-grained token 的 Basic 用户名可任意非空）。 */
    public static final String DEFAULT_AUTH_USERNAME = "x-access-token";

    /** 默认作者名。 */
    public static final String DEFAULT_AUTHOR_NAME = "SaveSync";

    /** 默认作者邮箱。 */
    public static final String DEFAULT_AUTHOR_EMAIL = "savesync@localhost";

    /** 默认本地 git 命令超时（秒）。 */
    public static final int DEFAULT_GIT_TIMEOUT_SECONDS = 180;

    /** 默认 fetch 超时（秒）。 */
    public static final int DEFAULT_FETCH_TIMEOUT_SECONDS = 300;

    /** 默认单批 push 超时（秒）。 */
    public static final int DEFAULT_PUSH_TIMEOUT_SECONDS = 1800;

    /** 默认等待 session.lock 释放上限（毫秒）。 */
    public static final long DEFAULT_LOCK_WAIT_MILLIS = 10_000L;

    /** 存档根目录（绝对规范路径）。 */
    public final Path repo;

    /** 同步分支名；默认 {@code "main"}。 */
    public final String branch;

    /** 期望的 fetch URL（可 null：null=使用实际 origin 且不额外校验）；非 null 时必须与实际 fetch URL 规范化后相等。 */
    public final String remote;

    /** 受管 allowlist 原始条目（默认仅 Structure-1 存档仓库）；不可变。 */
    public final List<String> allowedRemotes;

    /** 额外禁写名单原始条目（known-public 由 allowPublicRemoteSync 控制，默认禁写）；不可变。 */
    public final List<String> pushBlockedRemotes;

    /** 是否显式允许向 known-public 仓库同步；默认 false。 */
    public final boolean allowPublicRemoteSync;

    /** HTTP Basic 认证用户名；默认 {@code "x-access-token"}。 */
    public final String authUsername;

    /** token 提供者（可 null：仅本地/file 远程）；只在构造联网 git 子进程环境时调用一次。 */
    public final Supplier<String> tokenSupplier;

    /** Git 提交作者名；默认 {@code "SaveSync"}。 */
    public final String authorName;

    /** Git 提交作者邮箱；默认 {@code "savesync@localhost"}。 */
    public final String authorEmail;

    /** 大文件分片阈值（字节）；默认 40 MiB。 */
    public final long chunkThresholdBytes;

    /** 单块大小（字节）；默认 20 MiB。 */
    public final long chunkSizeBytes;

    /** 单批 commit/push 字节上限；默认 512 MiB。 */
    public final long pushBatchBytes;

    /** 单批 commit/push 文件数上限；默认 1500。 */
    public final int pushBatchMaxFiles;

    /** 追加排除规则（已过滤危险/否定条目）；不可变；默认空。 */
    public final List<String> extraExcludeRules;

    /** 本地 git 命令超时（秒）。 */
    public final int gitTimeoutSeconds;

    /** fetch 超时（秒）。 */
    public final int fetchTimeoutSeconds;

    /** 每次单批 push 超时（秒）。 */
    public final int pushTimeoutSeconds;

    /** autoPush/pushPending/init 等待 session.lock 释放上限（毫秒）。 */
    public final long lockWaitMillis;

    /**
     * 配置清洗/校验时产生的警告（例如被忽略的 extraExcludeRules）；会被合并进结果的 warnings。
     * 不可变，永不为 null。
     */
    public final List<String> configWarnings;

    /**
     * 私有构造（仅 Builder 调用）。
     *
     * @param b Builder
     */
    private SyncConfig(Builder b) {
        this.repo = b.repo.toAbsolutePath().normalize();
        this.branch = b.branch;
        this.remote = b.remote;
        this.allowedRemotes = List.copyOf(b.allowedRemotes);
        this.pushBlockedRemotes = List.copyOf(b.pushBlockedRemotes);
        this.allowPublicRemoteSync = b.allowPublicRemoteSync;
        this.authUsername = b.authUsername;
        this.tokenSupplier = b.tokenSupplier;
        this.authorName = b.authorName;
        this.authorEmail = b.authorEmail;
        this.chunkThresholdBytes = b.chunkThresholdBytes;
        this.chunkSizeBytes = b.chunkSizeBytes;
        this.pushBatchBytes = b.pushBatchBytes;
        this.pushBatchMaxFiles = b.pushBatchMaxFiles;
        this.extraExcludeRules = List.copyOf(b.extraExcludeRules);
        this.gitTimeoutSeconds = b.gitTimeoutSeconds;
        this.fetchTimeoutSeconds = b.fetchTimeoutSeconds;
        this.pushTimeoutSeconds = b.pushTimeoutSeconds;
        this.lockWaitMillis = b.lockWaitMillis;
        this.configWarnings = List.copyOf(b.configWarnings);
    }

    /**
     * 创建 Builder。
     *
     * @param repo 存档根目录（必填，非 null）
     * @return Builder
     */
    public static Builder builder(Path repo) {
        return new Builder(repo);
    }

    /**
     * 使用全部默认值创建配置（allowlist 只含 Structure-1 存档仓库；公开模组代码仓 save-sync-mod 不在
     * allowlist 且被 known-public 硬闸禁写）。
     *
     * @param repo 存档根目录
     * @return 默认配置
     */
    public static SyncConfig defaults(Path repo) {
        return builder(repo).build();
    }

    /**
     * 构造该配置对应的 {@link RemotePolicy}（含 allowPublicRemoteSync 开关）。
     *
     * @return 新的 RemotePolicy
     */
    public RemotePolicy remotePolicy() {
        return new RemotePolicy(allowedRemotes, pushBlockedRemotes, allowPublicRemoteSync);
    }

    /**
     * 校验分支名是否适合作为 git ref 名（拒绝空白、控制字符、{@code ..}、{@code ~^:?*[\} 等）。
     *
     * @param branch 分支名
     * @return 合法返回 null；否则返回中文原因
     */
    static String invalidBranchReason(String branch) {
        if (branch == null || branch.isBlank()) {
            return "branch 不能为空";
        }
        if (branch.startsWith("-") || branch.startsWith("/") || branch.endsWith("/")
                || branch.endsWith(".") || branch.endsWith(".lock") || branch.contains("..")
                || branch.contains("//") || branch.contains("@{")) {
            return "branch 不是合法的 git 分支名: " + branch;
        }
        for (int i = 0; i < branch.length(); i++) {
            char c = branch.charAt(i);
            if (c < 0x20 || c == 0x7f || " ~^:?*[\\".indexOf(c) >= 0) {
                return "branch 含有非法字符: " + branch;
            }
        }
        return null;
    }

    /**
     * 校验仓库 URL 列表条目能否规范化。
     *
     * @param entries 原始条目
     * @param field   字段名（错误提示用）
     * @return 非法条目的索引；全部合法返回 -1
     */
    private static int firstInvalidRemoteIndex(List<String> entries) {
        if (entries == null) {
            return -1;
        }
        for (int i = 0; i < entries.size(); i++) {
            String raw = entries.get(i);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            if (RemotePolicy.canonicalize(raw) == null) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 配置 Builder。所有 setter 返回 this；{@link #build()} 做最终校验。
     *
     * <p>默认值：branch=main, remote=null, allowedRemotes=[Structure-1 存档仓库], pushBlockedRemotes=[]（known-public 仅
     * save-sync-mod 代码仓，由 allowPublicRemoteSync=false 硬闸控制）, allowPublicRemoteSync=false, authUsername=x-access-token, authorName=SaveSync,
     * authorEmail=savesync@localhost, 阈值 40/20 MiB, 批次 512 MiB/1500, 超时 180/300/1800s, lockWait=10000ms。</p>
     */
    public static final class Builder {
        /** 存档根目录。 */
        private final Path repo;
        /** 分支。 */
        private String branch = DEFAULT_BRANCH;
        /** 期望 fetch URL。 */
        private String remote = null;
    /** allowlist（默认仅存档仓库 Structure-1，公开但显式列入 allowlist）。 */
        private List<String> allowedRemotes = new ArrayList<>(List.of(DEFAULT_MANAGED_REPO));
        /** 禁写名单（v0.9.1 默认空；known-public 由 allowPublicRemoteSync 开关控制）。 */
        private List<String> pushBlockedRemotes = new ArrayList<>();
    /** known-public 开关（仅模组源码仓 save-sync-mod；不影响 allowlist 中的公开存档仓）。 */
        private boolean allowPublicRemoteSync = false;
        /** 认证用户名。 */
        private String authUsername = DEFAULT_AUTH_USERNAME;
        /** token 提供者。 */
        private Supplier<String> tokenSupplier = null;
        /** 作者名。 */
        private String authorName = DEFAULT_AUTHOR_NAME;
        /** 作者邮箱。 */
        private String authorEmail = DEFAULT_AUTHOR_EMAIL;
        /** 分片阈值。 */
        private long chunkThresholdBytes = DEFAULT_CHUNK_THRESHOLD_BYTES;
        /** 单块大小。 */
        private long chunkSizeBytes = DEFAULT_CHUNK_SIZE_BYTES;
        /** 单批字节上限。 */
        private long pushBatchBytes = DEFAULT_PUSH_BATCH_BYTES;
        /** 单批文件数上限。 */
        private int pushBatchMaxFiles = DEFAULT_PUSH_BATCH_MAX_FILES;
        /** 追加排除规则（清洗后）。 */
        private List<String> extraExcludeRules = new ArrayList<>();
        /** 本地 git 超时。 */
        private int gitTimeoutSeconds = DEFAULT_GIT_TIMEOUT_SECONDS;
        /** fetch 超时。 */
        private int fetchTimeoutSeconds = DEFAULT_FETCH_TIMEOUT_SECONDS;
        /** push 超时。 */
        private int pushTimeoutSeconds = DEFAULT_PUSH_TIMEOUT_SECONDS;
        /** 锁等待。 */
        private long lockWaitMillis = DEFAULT_LOCK_WAIT_MILLIS;
        /** 配置警告。 */
        private final List<String> configWarnings = new ArrayList<>();

        /**
         * 构造 Builder。
         *
         * @param repo 存档根目录（必填）
         */
        private Builder(Path repo) {
            this.repo = repo;
        }

        /**
         * 设置同步分支。
         *
         * @param branch 分支名（非空）
         * @return this
         */
        public Builder branch(String branch) {
            this.branch = branch;
            return this;
        }

        /**
         * 设置期望的 fetch URL（null=不校验实际 origin；非 null 时必须与实际 fetch URL 规范化后相等）。
         *
         * @param remote 期望 URL 或 null
         * @return this
         */
        public Builder remote(String remote) {
            this.remote = remote == null ? null : remote.trim();
            return this;
        }

        /**
         * 设置受管 allowlist（原始写法；构造时规范化）。传 null 或空列表表示“任何远程都不受管”。
         *
         * @param remotes allowlist 原始条目
         * @return this
         */
        public Builder allowedRemotes(List<String> remotes) {
            this.allowedRemotes = remotes == null ? new ArrayList<>() : new ArrayList<>(remotes);
            return this;
        }

        /**
         * 设置额外禁写名单（known-public 另由 allowPublicRemoteSync 控制）。
         *
         * @param remotes 禁写名单原始条目
         * @return this
         */
        public Builder pushBlockedRemotes(List<String> remotes) {
            this.pushBlockedRemotes = remotes == null ? new ArrayList<>() : new ArrayList<>(remotes);
            return this;
        }

        /**
         * 是否显式允许向 known-public 仓库同步（默认 false）。
         *
         * <p>为 true 时，known-public 不再自动禁写；仍受 allowlist 与额外 pushBlockedRemotes 约束。
         * 仅用于用户明确需要向 known-public 仓库（模组源码仓）同步的场景。</p>
         *
         * @param allow 是否允许
         * @return this
         */
        public Builder allowPublicRemoteSync(boolean allow) {
            this.allowPublicRemoteSync = allow;
            return this;
        }

        /**
         * 设置 HTTP Basic 认证用户名。
         *
         * @param username 用户名（空/null 回退默认 x-access-token）
         * @return this
         */
        public Builder authUsername(String username) {
            this.authUsername = username;
            return this;
        }

        /**
         * 设置 token 提供者（仅保存在内存；每次联网命令调用一次 get()）。
         *
         * @param tokenSupplier token Supplier，可为 null
         * @return this
         */
        public Builder tokenSupplier(Supplier<String> tokenSupplier) {
            this.tokenSupplier = tokenSupplier;
            return this;
        }

        /**
         * 设置 git 提交作者名。
         *
         * @param name 作者名
         * @return this
         */
        public Builder authorName(String name) {
            this.authorName = name;
            return this;
        }

        /**
         * 设置 git 提交作者邮箱。
         *
         * @param email 作者邮箱
         * @return this
         */
        public Builder authorEmail(String email) {
            this.authorEmail = email;
            return this;
        }

        /**
         * 设置大文件分片阈值（字节）。
         *
         * @param bytes 阈值（&gt;0）
         * @return this
         */
        public Builder chunkThresholdBytes(long bytes) {
            this.chunkThresholdBytes = bytes;
            return this;
        }

        /**
         * 设置单块大小（字节）。
         *
         * @param bytes 单块大小（&gt;0）
         * @return this
         */
        public Builder chunkSizeBytes(long bytes) {
            this.chunkSizeBytes = bytes;
            return this;
        }

        /**
         * 设置单批 commit/push 字节上限。
         *
         * @param bytes 字节上限（&gt;0）
         * @return this
         */
        public Builder pushBatchBytes(long bytes) {
            this.pushBatchBytes = bytes;
            return this;
        }

        /**
         * 设置单批 commit/push 文件数上限。
         *
         * @param maxFiles 文件数上限（&gt;0）
         * @return this
         */
        public Builder pushBatchMaxFiles(int maxFiles) {
            this.pushBatchMaxFiles = maxFiles;
            return this;
        }

        /**
         * 设置追加排除规则（gitignore 风格）。空/注释/否定规则/可能命中 .git 或 .sync-chunks 的规则
         * 会被忽略并记入 {@link SyncConfig#configWarnings}。
         *
         * @param rules 追加规则；null 视为空
         * @return this
         */
        public Builder extraExcludeRules(List<String> rules) {
            this.extraExcludeRules = rules == null ? new ArrayList<>() : new ArrayList<>(rules);
            return this;
        }

        /**
         * 设置本地 git 命令超时（秒）。
         *
         * @param seconds 超时秒数（&gt;0）
         * @return this
         */
        public Builder gitTimeoutSeconds(int seconds) {
            this.gitTimeoutSeconds = seconds;
            return this;
        }

        /**
         * 设置 fetch 超时（秒）。
         *
         * @param seconds 超时秒数（&gt;0）
         * @return this
         */
        public Builder fetchTimeoutSeconds(int seconds) {
            this.fetchTimeoutSeconds = seconds;
            return this;
        }

        /**
         * 设置单批 push 超时（秒）。
         *
         * @param seconds 超时秒数（&gt;0）
         * @return this
         */
        public Builder pushTimeoutSeconds(int seconds) {
            this.pushTimeoutSeconds = seconds;
            return this;
        }

        /**
         * 设置 autoPush/pushPending/init 等待 session.lock 的上限（毫秒）。
         *
         * @param millis 毫秒（&gt;=0）
         * @return this
         */
        public Builder lockWaitMillis(long millis) {
            this.lockWaitMillis = millis;
            return this;
        }

        /**
         * 校验并构建不可变配置。
         *
         * @return SyncConfig
         * @throws IllegalArgumentException 关键字段非法时（repo 为空、分支名非法、阈值非正、URL 非法等）
         */
        public SyncConfig build() {
            if (repo == null) {
                throw new IllegalArgumentException("repo 不能为 null");
            }
            String branchProblem = invalidBranchReason(branch);
            if (branchProblem != null) {
                throw new IllegalArgumentException(branchProblem);
            }
            branch = branch.trim();
            if (remote != null) {
                if (remote.isEmpty()) {
                    remote = null;
                } else if (RemotePolicy.canonicalize(remote) == null) {
                    throw new IllegalArgumentException("remote 不是可规范化的仓库地址（或含内嵌凭据/非法格式）");
                }
            }
            if (chunkThresholdBytes <= 0) {
                throw new IllegalArgumentException("chunkThresholdBytes 必须 > 0");
            }
            if (chunkSizeBytes <= 0) {
                throw new IllegalArgumentException("chunkSizeBytes 必须 > 0");
            }
            if (chunkSizeBytes > chunkThresholdBytes) {
                throw new IllegalArgumentException("chunkSizeBytes 不能大于 chunkThresholdBytes");
            }
            if (pushBatchBytes <= 0) {
                throw new IllegalArgumentException("pushBatchBytes 必须 > 0");
            }
            if (pushBatchMaxFiles <= 0) {
                throw new IllegalArgumentException("pushBatchMaxFiles 必须 > 0");
            }
            if (gitTimeoutSeconds <= 0 || fetchTimeoutSeconds <= 0 || pushTimeoutSeconds <= 0) {
                throw new IllegalArgumentException("git/fetch/push 超时必须 > 0");
            }
            if (lockWaitMillis < 0) {
                throw new IllegalArgumentException("lockWaitMillis 不能为负数");
            }
            int badAllowed = firstInvalidRemoteIndex(allowedRemotes);
            if (badAllowed >= 0) {
                throw new IllegalArgumentException("allowedRemotes 第 " + (badAllowed + 1)
                        + " 项不是可规范化/可安全使用的仓库地址（空、含凭据或格式非法）");
            }
            int badBlocked = firstInvalidRemoteIndex(pushBlockedRemotes);
            if (badBlocked >= 0) {
                throw new IllegalArgumentException("pushBlockedRemotes 第 " + (badBlocked + 1)
                        + " 项不是可规范化/可安全使用的仓库地址（空、含凭据或格式非法）");
            }
            authUsername = (authUsername == null || authUsername.isBlank()) ? DEFAULT_AUTH_USERNAME : authUsername.trim();
            if (authUsername.indexOf(':') >= 0 || authUsername.indexOf('@') >= 0
                    || authUsername.indexOf('\n') >= 0 || authUsername.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("authUsername 不得包含 ':'、'@' 或换行");
            }
            authorName = (authorName == null || authorName.isBlank()) ? DEFAULT_AUTHOR_NAME : authorName.trim();
            authorEmail = (authorEmail == null || authorEmail.isBlank()) ? DEFAULT_AUTHOR_EMAIL : authorEmail.trim();
            if (authorName.indexOf('\n') >= 0 || authorName.indexOf('\r') >= 0
                    || authorEmail.indexOf('\n') >= 0 || authorEmail.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("authorName/authorEmail 不得包含换行");
            }

            // 清洗 extraExcludeRules：去空/注释/否定/含换行/可能伤害 .git 或 .sync-chunks 的规则。
            List<String> cleanRules = new ArrayList<>();
            configWarnings.clear();
            for (String raw : extraExcludeRules) {
                if (raw == null) {
                    continue;
                }
                String rule = raw.trim();
                if (rule.isEmpty() || rule.startsWith("#")) {
                    continue;
                }
                if (rule.indexOf('\n') >= 0 || rule.indexOf('\r') >= 0) {
                    configWarnings.add("忽略非法 extraExcludeRules 条目（含换行）");
                    continue;
                }
                if (rule.startsWith("!")) {
                    configWarnings.add("忽略否定型 extraExcludeRules 条目（不支持用 ! 重新纳入受管排除/同步机制）: " + rule);
                    continue;
                }
                if (ManagedExcludes.isUnsafeExtraRule(rule)) {
                    configWarnings.add("忽略可能命中 .git 或 .sync-chunks 的 extraExcludeRules 条目: " + rule);
                    continue;
                }
                cleanRules.add(rule);
            }
            extraExcludeRules = cleanRules;
            return new SyncConfig(this);
        }
    }
}
