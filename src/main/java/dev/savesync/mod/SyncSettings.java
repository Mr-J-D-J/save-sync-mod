package dev.savesync.mod;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SyncState;
import java.util.List;
import java.util.Locale;

/**
 * 配置快照（TOML 值的不可变纯 Java 视图；CONTRACT §8.1）。
 *
 * <p>由 {@link SaveSyncConfig#snapshot()} 从 {@code ModConfigSpec} 读取；不依赖 Minecraft 类型，
 * 便于单测与后台线程安全使用。每次操作重新读取快照，因此修改 TOML 后无需重启（新操作生效）。
 *
 * @param enabled                总开关
 * @param autoPull               打开受管世界前自动拉取
 * @param autoPush               退出世界后自动推送
 * @param notifyInChat           聊天栏提示
 * @param branch                 同步分支
 * @param managedRemotes         allowlist 原始条目
 * @param pushBlockedRemotes     额外禁写名单原始条目
 * @param includeGameSaves       扫描当前实例 {@code <gameDir>/saves}
 * @param includePclVersionSaves 扫描 PCL2/官方启动器其他版本 saves（默认 {@code false}；仅显式开启时扫描）
 * @param extraSaveRoots         额外 saves 根目录
 * @param sameCommitPolicy       prompt CASE 2 策略：confirm | keep_local | overwrite_local
 * @param behindPolicy           prompt CASE 4 策略：confirm | keep_local | force_merge | overwrite_local
 * @param authUsername           HTTP Basic 用户名（fine-grained token 可任意非空）
 * @param tokenEnv               token 环境变量名
 * @param tokenFile              token 文件（相对 gameDir 或绝对）
 * @param gitExecutable          保留键（当前 core 固定使用 git）
 * @param fetchTimeoutSeconds    fetch 超时
 * @param pushTimeoutSeconds     单批 push 超时
 * @param largeFileThresholdMiB  大文件分片阈值（MiB）
 * @param chunkSizeMiB           单块大小（MiB）
 * @param pushBatchMiB           单批 push 字节上限（MiB）
 * @param pushBatchMaxFiles      单批 push 文件数上限
 * @param extraPatterns          追加排除模式（gitignore 风格）
 * @param showTitleScreenButton  标题界面显示 SaveSync 按钮
 * @param showPauseMenuButton    暂停菜单显示 SaveSync 按钮
 * @param allowPublicRemoteSync  是否显式允许向 known-public 的模组源码仓同步；默认 false
 *                               （不影响 allowlist 中的公开存档仓库 Structure-1）
 * @param startupTimeoutSeconds  打开受管世界门禁“更新检查/拉取”单次尝试的总超时（秒，默认 20；有效范围 5–300，越界回退默认值）
 * @param helperEnabled          进入受管世界成功后是否启动独立 helper 进程（默认 true；还要求 enabled && autoPush）
 * @param helperPollSeconds      helper 轮询游戏进程退出的间隔（秒，默认 15；有效范围 5–120，越界回退默认值）
 * @param helperTimeoutSeconds   helper 总时限（秒，默认 3600；有效范围 60–86400，越界回退默认值）：到点自动取消当前推送并保留未完成批次
 * @param archiveEnabled         是否启用归档重开（T16；默认 true）。false 时 `/savesync archive` 报禁用；门禁仍识别并阻挡活跃 archive op
 * @param archiveChunkTimeoutSeconds 归档 worker 在父进程退出后每个分片/步骤的超时（秒，默认 1800；有效范围 60–7200，越界回退默认值）
 */
public record SyncSettings(
        boolean enabled,
        boolean autoPull,
        boolean autoPush,
        boolean notifyInChat,
        String branch,
        List<String> managedRemotes,
        List<String> pushBlockedRemotes,
        boolean includeGameSaves,
        boolean includePclVersionSaves,
        List<String> extraSaveRoots,
        String sameCommitPolicy,
        String behindPolicy,
        String authUsername,
        String tokenEnv,
        String tokenFile,
        String gitExecutable,
        int fetchTimeoutSeconds,
        int pushTimeoutSeconds,
        int largeFileThresholdMiB,
        int chunkSizeMiB,
        int pushBatchMiB,
        int pushBatchMaxFiles,
        List<String> extraPatterns,
        boolean showTitleScreenButton,
        boolean showPauseMenuButton,
        boolean allowPublicRemoteSync,
        int startupTimeoutSeconds,
        boolean helperEnabled,
        int helperPollSeconds,
        int helperTimeoutSeconds,
        boolean archiveEnabled,
        int archiveChunkTimeoutSeconds) {

    /** sameCommit 合法值。 */
    public static final List<String> SAME_COMMIT_VALUES = List.of("confirm", "keep_local", "overwrite_local");
    /** behind 合法值。 */
    public static final List<String> BEHIND_VALUES = List.of("confirm", "keep_local", "force_merge", "overwrite_local");
    /** 默认 token 环境变量名。 */
    public static final String DEFAULT_TOKEN_ENV = "SAVESYNC_GITHUB_TOKEN";
    /** 默认 token 文件（相对 gameDir）。 */
    public static final String DEFAULT_TOKEN_FILE = "config/savesync-token.txt";
    /** 默认分支。 */
    public static final String DEFAULT_BRANCH = "main";
    /** 门禁更新检查默认总超时（秒）。 */
    public static final int DEFAULT_STARTUP_TIMEOUT_SECONDS = 20;
    /** 门禁更新检查超时下限（秒）。 */
    public static final int MIN_STARTUP_TIMEOUT_SECONDS = 5;
    /** 门禁更新检查超时上限（秒）。 */
    public static final int MAX_STARTUP_TIMEOUT_SECONDS = 300;
    /** helper 轮询默认间隔（秒）。 */
    public static final int DEFAULT_HELPER_POLL_SECONDS = 15;
    /** helper 轮询间隔下限（秒）。 */
    public static final int MIN_HELPER_POLL_SECONDS = 5;
    /** helper 轮询间隔上限（秒）。 */
    public static final int MAX_HELPER_POLL_SECONDS = 120;
    /** helper 总时限默认值（秒，1 小时）。 */
    public static final int DEFAULT_HELPER_TIMEOUT_SECONDS = 3600;
    /** helper 总时限下限（秒）。 */
    public static final int MIN_HELPER_TIMEOUT_SECONDS = 60;
    /** helper 总时限上限（秒，24 小时）。 */
    public static final int MAX_HELPER_TIMEOUT_SECONDS = 86_400;
    /** 归档 worker 分片/步骤默认超时（秒，30 分钟）。 */
    public static final int DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS = 1800;
    /** 归档 worker 分片/步骤超时下限（秒）。 */
    public static final int MIN_ARCHIVE_CHUNK_TIMEOUT_SECONDS = 60;
    /** 归档 worker 分片/步骤超时上限（秒，2 小时）。 */
    public static final int MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS = 7200;

    /**
     * 紧凑构造器：null 列表归一为空列表，null/空字符串给默认值，避免配置读取失败时 NPE。
     */
    public SyncSettings {
        branch = blankTo(branch, DEFAULT_BRANCH);
        managedRemotes = managedRemotes == null ? List.of() : List.copyOf(managedRemotes);
        pushBlockedRemotes = pushBlockedRemotes == null ? List.of() : List.copyOf(pushBlockedRemotes);
        extraSaveRoots = extraSaveRoots == null ? List.of() : List.copyOf(extraSaveRoots);
        sameCommitPolicy = normalizePolicy(sameCommitPolicy, SAME_COMMIT_VALUES, "confirm");
        behindPolicy = normalizePolicy(behindPolicy, BEHIND_VALUES, "confirm");
        authUsername = blankTo(authUsername, "x-access-token");
        tokenEnv = blankTo(tokenEnv, DEFAULT_TOKEN_ENV);
        tokenFile = tokenFile == null ? DEFAULT_TOKEN_FILE : tokenFile.trim();
        gitExecutable = blankTo(gitExecutable, "git");
        extraPatterns = extraPatterns == null ? List.of() : List.copyOf(extraPatterns);
        startupTimeoutSeconds = clampInt(startupTimeoutSeconds, MIN_STARTUP_TIMEOUT_SECONDS,
                MAX_STARTUP_TIMEOUT_SECONDS, DEFAULT_STARTUP_TIMEOUT_SECONDS);
        helperPollSeconds = clampInt(helperPollSeconds, MIN_HELPER_POLL_SECONDS,
                MAX_HELPER_POLL_SECONDS, DEFAULT_HELPER_POLL_SECONDS);
        helperTimeoutSeconds = clampInt(helperTimeoutSeconds, MIN_HELPER_TIMEOUT_SECONDS,
                MAX_HELPER_TIMEOUT_SECONDS, DEFAULT_HELPER_TIMEOUT_SECONDS);
        archiveChunkTimeoutSeconds = clampInt(archiveChunkTimeoutSeconds, MIN_ARCHIVE_CHUNK_TIMEOUT_SECONDS,
                MAX_ARCHIVE_CHUNK_TIMEOUT_SECONDS, DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
    }

    /**
     * 默认配置（与 CONTRACT v0.9.1 的 TOML 默认值一致）。
     *
     * @return 默认快照
     */
    public static SyncSettings defaults() {
        return new SyncSettings(
                true, true, true, true,
                DEFAULT_BRANCH,
                List.of(RemotePolicy.DEFAULT_SAVE_REPO),
                List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", DEFAULT_TOKEN_ENV, DEFAULT_TOKEN_FILE, "git",
                300, 1800,
                40, 20, 512, 1500,
                List.of(),
                true, true,
                false,
                DEFAULT_STARTUP_TIMEOUT_SECONDS, true, DEFAULT_HELPER_POLL_SECONDS,
                DEFAULT_HELPER_TIMEOUT_SECONDS,
                true, DEFAULT_ARCHIVE_CHUNK_TIMEOUT_SECONDS);
    }

    /**
     * 映射 prompt CASE 2（UP_TO_DATE_DIRTY）的配置策略为 core 的 {@link DirtyDecision}。
     *
     * @param value 配置值：confirm / keep_local / overwrite_local
     * @return 决策（未知值回退 ASK）
     */
    public static DirtyDecision sameCommitDecision(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "keep_local" -> DirtyDecision.KEEP_LOCAL;
            case "overwrite_local" -> DirtyDecision.OVERWRITE_LOCAL;
            default -> DirtyDecision.ASK;
        };
    }

    /**
     * 映射 prompt CASE 4（BEHIND_DIRTY）的配置策略为 core 的 {@link DirtyDecision}。
     *
     * @param value 配置值：confirm / keep_local / force_merge / overwrite_local
     * @return 决策（未知值回退 ASK）
     */
    public static DirtyDecision behindDecision(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "keep_local" -> DirtyDecision.KEEP_LOCAL;
            case "force_merge" -> DirtyDecision.FORCE_MERGE;
            case "overwrite_local" -> DirtyDecision.OVERWRITE_LOCAL;
            default -> DirtyDecision.ASK;
        };
    }

    /**
     * 判断某个状态在自动流程中应采用的决策（其他状态一律 ASK）。
     *
     * @param state 当前状态
     * @return 配置映射后的决策
     */
    public DirtyDecision decisionFor(SyncState state) {
        if (state == SyncState.UP_TO_DATE_DIRTY) {
            return sameCommitDecision(sameCommitPolicy);
        }
        if (state == SyncState.BEHIND_DIRTY) {
            return behindDecision(behindPolicy);
        }
        return DirtyDecision.ASK;
    }

    /**
     * @return 配置是否显式选择了会覆盖/合并本地未提交改动的危险自动策略
     */
    public boolean hasDestructiveAutoPolicy() {
        return "overwrite_local".equals(sameCommitPolicy) || "overwrite_local".equals(behindPolicy)
                || "force_merge".equals(behindPolicy);
    }

    /**
     * 将 MiB 阈值换算为字节（防 int 溢出）。
     *
     * @param mib MiB 数
     * @return 字节数
     */
    public static long mibToBytes(int mib) {
        return (long) mib * 1024L * 1024L;
    }

    /**
     * @return 大文件分片阈值（字节）
     */
    public long largeFileThresholdBytes() {
        return mibToBytes(largeFileThresholdMiB);
    }

    /**
     * @return 单块大小（字节）
     */
    public long chunkSizeBytes() {
        return mibToBytes(chunkSizeMiB);
    }

    /**
     * @return 单批 push 字节上限
     */
    public long pushBatchBytes() {
        return mibToBytes(pushBatchMiB);
    }

    /**
     * 校验并规范化策略值；未知值回退 fallback。
     *
     * @param value    配置值
     * @param allowed  合法值
     * @param fallback 回退值
     * @return 规范化后的值
     */
    private static String normalizePolicy(String value, List<String> allowed, String fallback) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(v) ? v : fallback;
    }

    /**
     * 空/空白字符串取默认值。
     *
     * @param value   原值
     * @param fallback 默认值
     * @return 非空值
     */
    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /**
     * 把整数钳制/回退到合法范围：越界（或明显非法）值回退默认值。
     *
     * @param value    原值
     * @param min      下限（含）
     * @param max      上限（含）
     * @param fallback 非法时回退值
     * @return 合法值
     */
    private static int clampInt(int value, int min, int max, int fallback) {
        return value < min || value > max ? fallback : value;
    }
}
