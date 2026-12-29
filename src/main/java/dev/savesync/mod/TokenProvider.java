package dev.savesync.mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * GitHub 访问令牌的安全读取器（mod 侧，纯 Java，无 Minecraft 依赖）。
 *
 * <p><b>解析顺序</b>（找到第一个非空值即停止）：
 * <ol>
 *   <li>环境变量 {@code git.tokenEnv}（默认 {@code SAVESYNC_GITHUB_TOKEN}）；</li>
 *   <li>JVM 系统属性 {@code savesync.githubToken}（可选，便于本地调试；不在 TOML 中提供写入入口）；</li>
 *   <li>token 文件 {@code git.tokenFile}（默认 {@code config/savesync-token.txt}，相对游戏目录）；
 *       文件须 ≤ 8 KiB、UTF-8，取第一行非空且非注释行并 trim；</li>
 * </ol>
 *
 * <p><b>安全约束</b>：
 * <ul>
 *   <li>token 值绝不写入日志/聊天/配置界面/异常消息；{@link Resolved#toString()} 也不包含值；</li>
 *   <li>token 文件若位于任何存档扫描根（或存档目录）之内则**拒绝读取**，避免 token 随存档被提交/同步；</li>
 *   <li>不硬编码任何 token；不读取仓库外 secrets 目录，除非用户显式把 tokenFile 指到那里；</li>
 *   <li>{@link #describeSource()} 只返回来源说明，可用于配置界面的只读提示。</li>
 * </ul>
 */
public final class TokenProvider {
    /** 可选 JVM 系统属性名（在环境变量之后、token 文件之前检查）。 */
    public static final String SYSTEM_PROPERTY = "savesync.githubToken";
    /** token 文件大小上限（字节）。 */
    public static final int MAX_TOKEN_FILE_BYTES = 8 * 1024;
    /** 来源枚举。 */
    public enum Source {
        /** 环境变量。 */
        ENVIRONMENT("环境变量"),
        /** JVM 系统属性（可选调试用）。 */
        SYSTEM_PROPERTY("系统属性"),
        /** 独立 token 文件。 */
        FILE("token 文件"),
        /** 未配置。 */
        NONE("未配置");

        /** 中文标签。 */
        private final String label;

        /**
         * 构造枚举。
         *
         * @param label 中文标签
         */
        Source(String label) {
            this.label = label;
        }

        /**
         * @return 中文标签
         */
        public String label() {
            return label;
        }
    }

    /**
     * 一次解析结果（含 token 值的最小载体；不可变，toString 已脱敏）。
     *
     * @param token    非空 token 值（禁止打印）
     * @param source   来源
     * @param location 来源位置描述（环境变量名 / 系统属性名 / token 文件路径；不含 token 值）
     */
    public record Resolved(String token, Source source, String location) {
        /**
         * 紧凑构造器：校验非空。
         */
        public Resolved {
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException("token 不能为空");
            }
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(location, "location");
        }

        /**
         * @return 脱敏后的描述（绝不含 token）
         */
        @Override
        public String toString() {
            return "Resolved[source=" + source + ", location=" + location + ", token=***]";
        }
    }

    /** 环境变量读取函数（测试可注入）。 */
    private final java.util.function.Function<String, String> envLookup;
    /** 系统属性读取函数（测试可注入）。 */
    private final java.util.function.Function<String, String> propertyLookup;
    /** 环境变量名（配置 git.tokenEnv）。 */
    private final String envName;
    /** 系统属性名（固定为 {@link #SYSTEM_PROPERTY}，仅测试可换）。 */
    private final String propertyName;
    /** 游戏目录。 */
    private final Path gameDir;
    /** 配置的 token 文件（原样，可能相对 gameDir）。 */
    private final String tokenFileSetting;
    /** 禁止放置 token 文件的目录（存档扫描根 / 存档目录）。 */
    private final List<Path> protectedRoots;
    /** 最近一次解析产生的告警（不含 token）；用于 UI/日志提示。 */
    private volatile String lastWarning;
    /** 最近一次解析的 token 文件实际路径（用于 describe，无 token）。 */
    private volatile Path lastTokenFile;

    /**
     * 生产构造器：从真实进程环境变量 / 系统属性取值。
     *
     * @param envName         环境变量名（空白则回退 {@code SAVESYNC_GITHUB_TOKEN}）
     * @param tokenFileSetting token 文件配置（相对 gameDir 或绝对路径）
     * @param gameDir         游戏目录（决定相对 token 文件路径与“存档内”保护范围）
     * @param protectedRoots  禁止存放 token 的目录（扫描根与存档目录）
     */
    public TokenProvider(String envName, String tokenFileSetting, Path gameDir, List<Path> protectedRoots) {
        this(envName, SYSTEM_PROPERTY, gameDir, tokenFileSetting, protectedRoots, System::getenv, System::getProperty);
    }

    /**
     * 测试/注入构造器。
     *
     * @param envName         环境变量名
     * @param propertyName    系统属性名
     * @param gameDir         游戏目录
     * @param tokenFileSetting token 文件配置
     * @param protectedRoots  禁止存放 token 的目录
     * @param envLookup       环境变量查询函数
     * @param propertyLookup  系统属性查询函数
     */
    public TokenProvider(String envName, String propertyName, Path gameDir, String tokenFileSetting,
                         List<Path> protectedRoots,
                         java.util.function.Function<String, String> envLookup,
                         java.util.function.Function<String, String> propertyLookup) {
        this.envName = envName == null || envName.isBlank() ? "SAVESYNC_GITHUB_TOKEN" : envName.trim();
        this.propertyName = propertyName == null || propertyName.isBlank() ? SYSTEM_PROPERTY : propertyName.trim();
        this.gameDir = Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath().normalize();
        this.tokenFileSetting = tokenFileSetting == null ? "" : tokenFileSetting.trim();
        this.protectedRoots = protectedRoots == null ? List.of()
                : protectedRoots.stream().filter(Objects::nonNull).map(p -> p.toAbsolutePath().normalize()).toList();
        this.envLookup = envLookup == null ? k -> null : envLookup;
        this.propertyLookup = propertyLookup == null ? k -> null : propertyLookup;
        this.lastWarning = "";
        this.lastTokenFile = null;
    }

    /**
     * 便捷工厂：从环境映射 + 系统属性映射构造（单测用）。
     *
     * @param envName         环境变量名
     * @param gameDir         游戏目录
     * @param tokenFileSetting token 文件设置
     * @param protectedRoots  受保护目录
     * @param env             环境变量映射
     * @param systemProperties 系统属性映射
     * @return provider
     */
    public static TokenProvider forTesting(String envName, Path gameDir, String tokenFileSetting,
                                           List<Path> protectedRoots, Map<String, String> env,
                                           Map<String, String> systemProperties) {
        Map<String, String> e = env == null ? Map.of() : env;
        Map<String, String> p = systemProperties == null ? Map.of() : systemProperties;
        return new TokenProvider(envName, SYSTEM_PROPERTY, gameDir, tokenFileSetting, protectedRoots,
                e::get, p::get);
    }

    /**
     * 按优先级解析 token。返回值可能包含秘密，调用方只应传给 core 的 tokenSupplier，禁止打印。
     *
     * @return 解析结果；未配置时返回 {@link Optional#empty()}
     */
    public Optional<Resolved> resolve() {
        lastWarning = "";
        lastTokenFile = null;
        // 1) 环境变量
        String envValue = safeLookup(envLookup, envName);
        if (envValue != null && !envValue.isBlank()) {
            return Optional.of(new Resolved(envValue.trim(), Source.ENVIRONMENT, envName));
        }
        // 2) JVM 系统属性（可选调试入口）
        String propValue = safeLookup(propertyLookup, propertyName);
        if (propValue != null && !propValue.isBlank()) {
            return Optional.of(new Resolved(propValue.trim(), Source.SYSTEM_PROPERTY, propertyName));
        }
        // 3) token 文件
        Path file = resolveTokenFile();
        if (file == null) {
            return Optional.empty();
        }
        lastTokenFile = file;
        if (isInsideProtectedRoot(file)) {
            lastWarning = "token 文件位于存档目录/扫描根内，已拒绝读取（请把 token 放在存档目录之外）";
            return Optional.empty();
        }
        if (!Files.isRegularFile(file)) {
            lastWarning = "token 文件不存在：" + file;
            return Optional.empty();
        }
        try {
            long size = Files.size(file);
            if (size > MAX_TOKEN_FILE_BYTES) {
                lastWarning = "token 文件超过 " + MAX_TOKEN_FILE_BYTES + " 字节上限，已忽略";
                return Optional.empty();
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            String token = firstTokenLine(content);
            if (token == null) {
                lastWarning = "token 文件为空或只有注释";
                return Optional.empty();
            }
            if (!isPlausibleToken(token)) {
                lastWarning = "token 文件第一行不是合法 token（含空白或控制字符），已忽略";
                return Optional.empty();
            }
            return Optional.of(new Resolved(token, Source.FILE, file.toString()));
        } catch (IOException | RuntimeException e) {
            // 不把异常 message 拼进返回值（可能包含路径但不会是 token；仍保守处理）。
            lastWarning = "无法读取 token 文件（IO 错误或编码非法）";
            return Optional.empty();
        }
    }

    /**
     * 供 core 的 tokenSupplier 使用：无 token 时返回 {@code null}（core 会返回 AUTH_MISSING）。
     *
     * @return token 值或 {@code null}
     */
    public String get() {
        return resolve().map(Resolved::token).orElse(null);
    }

    /**
     * 解析 token 文件路径（不访问文件内容）。
     *
     * @return 绝对规范路径；未配置返回 {@code null}
     */
    public Path resolveTokenFile() {
        if (tokenFileSetting.isEmpty()) {
            return null;
        }
        try {
            Path p = Path.of(tokenFileSetting);
            if (!p.isAbsolute()) {
                p = gameDir.resolve(p);
            }
            return p.toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 生成不含 token 的来源说明（供配置界面/命令状态展示；会尝试读取以判断是否已配置）。
     *
     * @return 形如「已配置（来源：环境变量 SAVESYNC_GITHUB_TOKEN）」或「未配置（已检查 …）」
     */
    public String describeSource() {
        Optional<Resolved> resolved = resolve();
        if (resolved.isPresent()) {
            Resolved r = resolved.get();
            String location = r.source() == Source.FILE ? r.location() : r.source().label() + " " + r.location();
            return "已配置（来源：" + location + "）";
        }
        Path file = lastTokenFile != null ? lastTokenFile : resolveTokenFile();
        StringBuilder sb = new StringBuilder("未配置（已检查环境变量 ").append(envName)
                .append("、系统属性 ").append(propertyName);
        if (file != null) {
            sb.append("、token 文件 ").append(file);
        }
        sb.append("）");
        if (lastWarning != null && !lastWarning.isEmpty()) {
            sb.append("；").append(lastWarning);
        }
        return sb.toString();
    }

    /**
     * @return 最近一次解析的告警（不含 token）；没有则为空串
     */
    public String lastWarning() {
        String w = lastWarning;
        return w == null ? "" : w;
    }

    /**
     * 获取配置的环境变量名（展示用）。
     *
     * @return 环境变量名
     */
    public String envName() {
        return envName;
    }

    /**
     * 判断给定文件是否位于任一受保护目录内。
     *
     * @param file 绝对规范路径
     * @return 位于存档目录/扫描根内返回 {@code true}
     */
    private boolean isInsideProtectedRoot(Path file) {
        for (Path root : protectedRoots) {
            if (file.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从 token 文件内容中取第一行非空、非注释行并 trim。
     *
     * @param content 文件内容
     * @return token 文本；没有则 {@code null}
     */
    static String firstTokenLine(String content) {
        if (content == null) {
            return null;
        }
        String text = content;
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            return trimmed;
        }
        return null;
    }

    /**
     * 粗略校验 token 是否像单个 token（不含内部空白/控制字符、长度合理）。
     *
     * @param token 候选 token
     * @return 合法返回 {@code true}
     */
    static boolean isPlausibleToken(String token) {
        if (token == null || token.isEmpty() || token.length() > 4096) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isWhitespace(c) || c < 0x21 || c == 0x7F) {
                return false;
            }
        }
        return true;
    }

    /**
     * 安全查询函数：任何异常都视为未配置（绝不把异常/值写入日志）。
     *
     * @param lookup 查询函数
     * @param key    键
     * @return 值或 null
     */
    private static String safeLookup(java.util.function.Function<String, String> lookup, String key) {
        try {
            return lookup.apply(key);
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }
}
