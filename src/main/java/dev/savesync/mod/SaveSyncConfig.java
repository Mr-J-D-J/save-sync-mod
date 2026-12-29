package dev.savesync.mod;

import java.util.List;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * SaveSync 的 TOML 配置（{@code config/savesync-common.toml}，{@link net.neoforged.fml.config.ModConfig.Type#COMMON}）。
 *
 * <p>键名与默认值遵循 CONTRACT §8.1（v0.9.1）：
 * <ul>
 *   <li><b>本配置不包含任何 token 值键</b>；token 只从环境变量 / token 文件读取（见 {@link TokenProvider}）；</li>
 *   <li>{@code [remotes].managedRemotes} 默认为公开存档仓库 {@code https://github.com/Mr-J-D-J/Structure-1.git}
 *       （所有者明确选择公开存档；在该仓库可访问范围内内容公开可见，适用 GitHub 仓库限制）。
 *       模组源码仓 {@code save-sync-mod} 属于 known-public，默认被拒绝写入（{@code PUSH_BLOCKED_PUBLIC_REPO}）；</li>
 *   <li>{@code [security].allowPublicRemoteSync} 默认 {@code false}；仅当用户显式设为 {@code true} 才允许向
 *       known-public 的模组源码仓同步（不影响 allowlist 中的公开存档仓库）；</li>
 *   <li>配置界面：NeoForge Mods 菜单 → SaveSync → Config（{@code IConfigScreenFactory} + {@code ConfigurationScreen}）。</li>
 * </ul>
 */
public final class SaveSyncConfig {
    /** 配置文件在 config 目录中的文件名（由 NeoForge 写出）。 */
    public static final String FILE_NAME = "savesync-common.toml";
    /** 配置界面翻译前缀（与 ConfigurationScreen 默认规则一致：{@code savesync.configuration.<path>}）。 */
    public static final String LANG_PREFIX = "savesync.configuration.";

    /** ModConfigSpec 构建器（类初始化后不再使用）。 */
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    /** [general].enabled 总开关。 */
    public static final ModConfigSpec.BooleanValue ENABLED;
    /** [general].autoPull 打开受管世界前自动拉取。 */
    public static final ModConfigSpec.BooleanValue AUTO_PULL;
    /** [general].autoPush 退出世界后自动推送。 */
    public static final ModConfigSpec.BooleanValue AUTO_PUSH;
    /** [general].notifyInChat 聊天栏提示。 */
    public static final ModConfigSpec.BooleanValue NOTIFY_IN_CHAT;
    /** [remotes].branch 同步分支。 */
    public static final ModConfigSpec.ConfigValue<String> BRANCH;
    /** [remotes].managedRemotes allowlist。 */
    public static final ModConfigSpec.ConfigValue<List<? extends String>> MANAGED_REMOTES;
    /** [remotes].pushBlockedRemotes 额外禁写名单。 */
    public static final ModConfigSpec.ConfigValue<List<? extends String>> PUSH_BLOCKED_REMOTES;
    /** [scan].includeGameSaves 是否扫描当前实例 saves。 */
    public static final ModConfigSpec.BooleanValue INCLUDE_GAME_SAVES;
    /** [scan].includePclVersionSaves 是否扫描其他版本 saves。 */
    public static final ModConfigSpec.BooleanValue INCLUDE_PCL_VERSION_SAVES;
    /** [scan].extraSaveRoots 额外 saves 根目录。 */
    public static final ModConfigSpec.ConfigValue<List<? extends String>> EXTRA_SAVE_ROOTS;
    /** [dirty].sameCommit prompt CASE 2 策略。 */
    public static final ModConfigSpec.ConfigValue<String> SAME_COMMIT_POLICY;
    /** [dirty].behind prompt CASE 4 策略。 */
    public static final ModConfigSpec.ConfigValue<String> BEHIND_POLICY;
    /** [git].authUsername HTTP Basic 用户名。 */
    public static final ModConfigSpec.ConfigValue<String> AUTH_USERNAME;
    /** [git].tokenEnv token 环境变量名。 */
    public static final ModConfigSpec.ConfigValue<String> TOKEN_ENV;
    /** [git].tokenFile token 文件路径（相对 gameDir 或绝对）。 */
    public static final ModConfigSpec.ConfigValue<String> TOKEN_FILE;
    /** [git].gitExecutable 保留键（当前固定使用 git）。 */
    public static final ModConfigSpec.ConfigValue<String> GIT_EXECUTABLE;
    /** [git].fetchTimeoutSeconds fetch 超时。 */
    public static final ModConfigSpec.IntValue FETCH_TIMEOUT_SECONDS;
    /** [git].pushTimeoutSeconds 单批 push 超时。 */
    public static final ModConfigSpec.IntValue PUSH_TIMEOUT_SECONDS;
    /** [storage].largeFileThresholdMiB 大文件分片阈值（MiB）。 */
    public static final ModConfigSpec.IntValue LARGE_FILE_THRESHOLD_MIB;
    /** [storage].chunkSizeMiB 单块大小（MiB）。 */
    public static final ModConfigSpec.IntValue CHUNK_SIZE_MIB;
    /** [storage].pushBatchMiB 单批 push 字节上限（MiB）。 */
    public static final ModConfigSpec.IntValue PUSH_BATCH_MIB;
    /** [storage].pushBatchMaxFiles 单批 push 文件数上限。 */
    public static final ModConfigSpec.IntValue PUSH_BATCH_MAX_FILES;
    /** [exclude].extraPatterns 追加排除模式。 */
    public static final ModConfigSpec.ConfigValue<List<? extends String>> EXTRA_PATTERNS;
    /** [ui].showTitleScreenButton 标题界面按钮。 */
    public static final ModConfigSpec.BooleanValue SHOW_TITLE_SCREEN_BUTTON;
    /** [ui].showPauseMenuButton 暂停菜单按钮。 */
    public static final ModConfigSpec.BooleanValue SHOW_PAUSE_MENU_BUTTON;
    /** [security].allowPublicRemoteSync 是否显式允许向 known-public 仓库（模组源码仓）同步。 */
    public static final ModConfigSpec.BooleanValue ALLOW_PUBLIC_REMOTE_SYNC;
    /** 最终构建的配置规格（注册到 {@code ModConfig.Type.COMMON}）。 */
    public static final ModConfigSpec SPEC;

    static {
        BUILDER.comment(
                "SaveSync 配置（中文说明见 docs/MOD-NOTES.md）。",
                "注意：本文件不包含任何 token；token 从环境变量 SAVESYNC_GITHUB_TOKEN 或独立 token 文件读取。",
                "默认受管仓库是公开存档仓 https://github.com/Mr-J-D-J/Structure-1.git（所有者明确选择公开，存档内容可公开查看）；",
                "模组源码仓 save-sync-mod 属于 known-public，不默认进入 allowlist 且默认禁写。")
                .push("general");
        ENABLED = BUILDER
                .comment("总开关；false 时关闭自动拉取/自动推送与世界打开拦截，并隐藏标题/暂停菜单入口；手动 /savesync 命令仍可显式执行。")
                .define("enabled", true);
        AUTO_PULL = BUILDER
                .comment("打开受管存档世界前自动 fetch + 安全拉取（世界尚未打开时执行）。")
                .define("autoPull", true);
        AUTO_PUSH = BUILDER
                .comment("退出受管存档世界、集成服务器完全停止且 session.lock 释放后自动 commit + push。")
                .define("autoPush", true);
        NOTIFY_IN_CHAT = BUILDER
                .comment("是否在聊天栏提示同步进度与结果（同时写入日志）。")
                .define("notifyInChat", true);
        BUILDER.pop();

        BUILDER.comment(
                "远程仓库白名单与分支。",
                "默认 managedRemotes 为公开存档仓库 https://github.com/Mr-J-D-J/Structure-1.git（其内容对可访问该仓的人公开可见）。",
                "可把其他存档仓库 URL 加入 managedRemotes（支持 HTTPS/SSH 写法）；公开存档仓在 allowlist 中仍受管。",
                "known-public 仅指模组源码仓 save-sync-mod：即使写进 allowlist，默认也只显示为“公开/禁写仓库”，不会 pull/push。")
                .push("remotes");
        BRANCH = BUILDER
                .comment("同步分支名（origin/<branch>）。")
                .define("branch", SyncSettings.DEFAULT_BRANCH);
        MANAGED_REMOTES = BUILDER
                .comment("受管仓库白名单（allowlist）。只有 origin（fetch 与 push URL）均命中它的存档才是受管。",
                        "默认含公开存档仓库 https://github.com/Mr-J-D-J/Structure-1.git（所有者明确选择公开，适用 GitHub 仓库限制）。",
                        "模组源码仓 https://github.com/Mr-J-D-J/save-sync-mod.git 属于 known-public，默认禁写、不默认纳入白名单。",
                        "可追加其他存档仓库 URL（公开或私有均可，只要在 allowlist 中）；本地 bare 测试可填绝对路径或 file:///E:/...。")
                .defineListAllowEmpty("managedRemotes",
                        List.of(dev.savesync.core.RemotePolicy.DEFAULT_SAVE_REPO),
                        () -> "",
                        SaveSyncConfig::nonBlankString);
        PUSH_BLOCKED_REMOTES = BUILDER
                .comment("额外禁写名单：其中的仓库即使 allowPublicRemoteSync=true 也永远拒绝写入（优先于 allowlist）。",
                        "默认为空；known-public 仓库（公开模组仓）在 allowPublicRemoteSync=false 时自动禁写。")
                .defineListAllowEmpty("pushBlockedRemotes", List.of(), () -> "", SaveSyncConfig::nonBlankString);
        BUILDER.pop();

        BUILDER.comment("扫描范围（只读探测，绝不修改未受管存档）。")
                .push("scan");
        INCLUDE_GAME_SAVES = BUILDER
                .comment("是否扫描当前实例的 <gameDir>/saves。")
                .define("includeGameSaves", true);
        INCLUDE_PCL_VERSION_SAVES = BUILDER
                .comment("是否扫描 PCL2 其他版本的存档（当 gameDir 位于 versions/<版本> 时扫描同级 versions/*/saves；",
                        "以及 <gameDir>/versions/*/saves）。")
                .define("includePclVersionSaves", true);
        EXTRA_SAVE_ROOTS = BUILDER
                .comment("额外存档根目录（每个条目是一个直接包含存档文件夹的 saves 目录；相对路径相对 gameDir）。")
                .defineListAllowEmpty("extraSaveRoots", List.of(), () -> "", SaveSyncConfig::nonBlankString);
        BUILDER.pop();

        BUILDER.comment(
                "本地有未提交改动时的自动策略（默认 confirm：弹确认，绝不静默覆盖）。",
                "sameCommit（本地==远端但脏）：confirm | keep_local | overwrite_local。",
                "behind（本地落后远端且有本地改动）：confirm | keep_local | force_merge | overwrite_local。",
                "overwrite_local / force_merge 会覆盖或合并本地存档改动，属于危险显式配置；请谨慎设置。")
                .push("dirty");
        SAME_COMMIT_POLICY = BUILDER
                .comment("prompt CASE 2（本地与远端同一提交但工作区脏）的自动策略；默认 confirm。")
                .defineInList("sameCommit", "confirm", SyncSettings.SAME_COMMIT_VALUES);
        BEHIND_POLICY = BUILDER
                .comment("prompt CASE 4（本地落后远端且工作区脏）的自动策略；默认 confirm。")
                .defineInList("behind", "confirm", SyncSettings.BEHIND_VALUES);
        BUILDER.pop();

        BUILDER.comment(
                "Git 认证与超时。不要在这里填写 token；token 只从环境变量或独立 token 文件读取。")
                .push("git");
        AUTH_USERNAME = BUILDER
                .comment("HTTP Basic 认证用户名（GitHub fine-grained token 的用户名可填任意非空值）。")
                .define("authUsername", "x-access-token");
        TOKEN_ENV = BUILDER
                .comment("读取 token 的环境变量名（优先于 token 文件）。")
                .define("tokenEnv", SyncSettings.DEFAULT_TOKEN_ENV);
        TOKEN_FILE = BUILDER
                .comment("独立 token 文件路径（相对 gameDir 或绝对路径）；默认 <gameDir>/config/savesync-token.txt。",
                        "文件内容：第一行非空且非 # 注释的文本即 token（UTF-8，可带 BOM，≤8 KiB）。",
                        "安全要求：token 文件必须位于所有存档目录/扫描根之外，否则会被拒绝读取；切勿提交到任何仓库。")
                .define("tokenFile", SyncSettings.DEFAULT_TOKEN_FILE);
        GIT_EXECUTABLE = BUILDER
                .comment("保留键：git 可执行文件名（当前 core 固定使用 PATH 中的 git，此值暂不生效）。")
                .define("gitExecutable", "git");
        FETCH_TIMEOUT_SECONDS = BUILDER
                .comment("fetch 超时（秒）。")
                .defineInRange("fetchTimeoutSeconds", 300, 30, 3600);
        PUSH_TIMEOUT_SECONDS = BUILDER
                .comment("单批 push 超时（秒）。")
                .defineInRange("pushTimeoutSeconds", 1800, 60, 7200);
        BUILDER.pop();

        BUILDER.comment("大文件分片与分批 push 阈值（MiB）。")
                .push("storage");
        LARGE_FILE_THRESHOLD_MIB = BUILDER
                .comment("大文件分片阈值（MiB）：>= 此值的文件分片上传（默认 40）。")
                .defineInRange("largeFileThresholdMiB", 40, 1, 4096);
        CHUNK_SIZE_MIB = BUILDER
                .comment("单块大小（MiB，默认 20）；应小于分片阈值。")
                .defineInRange("chunkSizeMiB", 20, 1, 1024);
        PUSH_BATCH_MIB = BUILDER
                .comment("单批 commit+push 的字节上限（MiB，默认 512，远低于 GitHub 2 GiB 单次 push 上限）。")
                .defineInRange("pushBatchMiB", 512, 1, 4096);
        PUSH_BATCH_MAX_FILES = BUILDER
                .comment("单批 commit+push 的文件数上限（默认 1500）。")
                .defineInRange("pushBatchMaxFiles", 1500, 1, 1_000_000);
        BUILDER.pop();

        BUILDER.comment(
                "追加排除规则（gitignore 风格）。内建排除（voxy/、session.lock、logs/、crash-reports/、*.tmp、*.log、",
                "*.bak、level.dat_old 等）不可删除；此处只做追加。请勿添加会排除 .sync-chunks/ 的规则。")
                .push("exclude");
        EXTRA_PATTERNS = BUILDER
                .comment("追加排除模式；默认为空。")
                .defineListAllowEmpty("extraPatterns", List.of(), () -> "", SaveSyncConfig::nonBlankString);
        BUILDER.pop();

        BUILDER.comment("界面按钮开关。")
                .push("ui");
        SHOW_TITLE_SCREEN_BUTTON = BUILDER
                .comment("在标题界面显示“SaveSync 存档同步”按钮（打开存档管理与同步界面）。")
                .define("showTitleScreenButton", true);
        SHOW_PAUSE_MENU_BUTTON = BUILDER
                .comment("在暂停菜单显示“SaveSync”按钮（查看状态；世界打开时禁止对当前存档执行会改档的同步）。")
                .define("showPauseMenuButton", true);
        BUILDER.pop();

        BUILDER.comment(
                "安全边界。默认 false：known-public 的模组源码仓（save-sync-mod）被拒绝写入，作为安全闸。",
                "注意：默认存档仓 Structure-1 是所有者明确公开的存档仓库，不属于 known-public，无需此开关即可受管；",
                "只有在你确实需要向 known-public 仓库同步时才可设为 true；pushBlockedRemotes 中显式列出的仓库无论此开关如何都禁止写入。")
                .push("security");
        ALLOW_PUBLIC_REMOTE_SYNC = BUILDER
                .comment("是否显式允许向 known-public 仓库（模组源码仓）同步（默认 false；不影响 allowlist 中的公开存档仓）。")
                .define("allowPublicRemoteSync", false);
        BUILDER.pop();

        SPEC = BUILDER.build();
    }

    /** 工具类，禁止实例化。 */
    private SaveSyncConfig() {
    }

    /**
     * 从已加载的 ModConfigSpec 读取当前配置快照；若配置尚未加载（启动极早期/单测）则返回默认值，绝不抛出。
     *
     * @return 当前配置快照
     */
    public static SyncSettings snapshot() {
        try {
            return new SyncSettings(
                    ENABLED.get(),
                    AUTO_PULL.get(),
                    AUTO_PUSH.get(),
                    NOTIFY_IN_CHAT.get(),
                    BRANCH.get(),
                    copyStrings(MANAGED_REMOTES.get()),
                    copyStrings(PUSH_BLOCKED_REMOTES.get()),
                    INCLUDE_GAME_SAVES.get(),
                    INCLUDE_PCL_VERSION_SAVES.get(),
                    copyStrings(EXTRA_SAVE_ROOTS.get()),
                    SAME_COMMIT_POLICY.get(),
                    BEHIND_POLICY.get(),
                    AUTH_USERNAME.get(),
                    TOKEN_ENV.get(),
                    TOKEN_FILE.get(),
                    GIT_EXECUTABLE.get(),
                    FETCH_TIMEOUT_SECONDS.get(),
                    PUSH_TIMEOUT_SECONDS.get(),
                    LARGE_FILE_THRESHOLD_MIB.get(),
                    CHUNK_SIZE_MIB.get(),
                    PUSH_BATCH_MIB.get(),
                    PUSH_BATCH_MAX_FILES.get(),
                    copyStrings(EXTRA_PATTERNS.get()),
                    SHOW_TITLE_SCREEN_BUTTON.get(),
                    SHOW_PAUSE_MENU_BUTTON.get(),
                    ALLOW_PUBLIC_REMOTE_SYNC.get());
        } catch (RuntimeException e) {
            return SyncSettings.defaults();
        }
    }

    /**
     * 校验列表条目为非空白字符串。
     *
     * @param value 待校验对象
     * @return 合法返回 true
     */
    private static boolean nonBlankString(Object value) {
        return value instanceof String s && !s.isBlank();
    }

    /**
     * 将 {@code List<? extends String>} 安全复制为 {@code List<String>}。
     *
     * @param values 原列表（可为 null）
     * @return 不可变字符串列表
     */
    private static List<String> copyStrings(List<? extends String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
    }
}
