package dev.savesync.core;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 远程仓库策略：URL 归一化 + 受管白名单（allowlist）+ 禁写名单（pushBlocked）+ known-public 开关。
 *
 * <p><b>纯 Java、无 IO、无 Git 子进程。</b>本类是「哪些 remote 可以当受管存档仓库」的唯一判定依据，
 * 负责三个问题：
 * <ol>
 *   <li>{@link #canonicalize(String)}：把同一仓库的各种写法（HTTPS / SSH scp / ssh:// / git:// /
 *       带 userinfo / 带 .git 或末尾斜杠 / GitHub 大小写 / 本地绝对路径或 file:// URI）归一为同一仓库身份；</li>
 *   <li>allowlist：只有归一化后精确命中 {@code managedRemotes} 的 remote 才可能是受管仓库；</li>
 *   <li>禁写：默认把公开模组仓库 {@link #DEFAULT_PUBLIC_MOD_REPO} 视为 known-public 并禁止写入；
 *       只有显式开启 {@code allowPublicRemoteSync=true} 才解除对 known-public 的硬闸；
 *       额外的 {@code pushBlockedRemotes} 在任何情况下都生效。</li>
 * </ol>
 *
 * <p><b>归一化规则（与 docs/CONTRACT.md §2.3 一致）：</b>
 * <ul>
 *   <li>协议只影响默认端口判断；输出统一以 {@code https://} 前缀表示网络仓库（{@code git://}、{@code ssh://}、
 *       scp 风格与 HTTPS 指向同一仓库时归一化结果相同）；</li>
 *   <li>主机小写；GitHub（{@code github.com}）的 path 整体小写；非 GitHub 主机保留 path 大小写；
 *       去掉末尾 {@code .git} 与多余斜杠；默认端口省略，非默认端口保留；</li>
 *   <li>userinfo：不含冒号的（如 {@code git@}、{@code token@}）一律丢弃；**含冒号（内嵌密码/token）的 URL 直接判为不可用
 *       （返回 {@code null}）**，避免凭据进入仓库身份或日志；</li>
 *   <li>本地仓库：只接受绝对路径或 {@code file://} URI，规范为 {@code file:///e:/path/repo.git}
 *       （盘符小写、反斜杠转正斜杠、路径保留大小写、不剥离 {@code .git}）；相对路径返回 {@code null}；</li>
 *   <li>空/空白/控制字符/含 {@code ..} 路径段的网络地址：返回 {@code null}。</li>
 * </ul>
 *
 * <p>匹配时机：Windows 下 {@code file:///} 本地地址按大小写不敏感比较；其余按规范字符串精确比较。
 * 不做通配、前缀或模糊匹配。
 */
public final class RemotePolicy {
    /** 默认的公开模组代码仓库（仅用于源码；不是存档仓库）。 */
    public static final String DEFAULT_PUBLIC_MOD_REPO = "https://github.com/Mr-J-D-J/save-sync-mod.git";
    /** 默认的受管同步仓库（所有者明确选择公开的存档仓库 Structure-1；不是模组代码仓）。 */
    public static final String DEFAULT_MANAGED_REPO = "https://github.com/Mr-J-D-J/Structure-1.git";
    /** {@link #DEFAULT_MANAGED_REPO} 的兼容别名。 */
    public static final String DEFAULT_SAVE_REPO = DEFAULT_MANAGED_REPO;
    /** 硬编码的 known-public 仓库列表（归一化前的原始写法）。 */
    public static final List<String> KNOWN_PUBLIC_REPOS = List.of(DEFAULT_PUBLIC_MOD_REPO);
    /** 允许参与归一化的网络协议。 */
    private static final Set<String> NETWORK_SCHEMES = Set.of("http", "https", "ssh", "git", "git+ssh", "ssh+git");
    /** 各协议默认端口。 */
    private static final java.util.Map<String, Integer> DEFAULT_PORTS = java.util.Map.of(
            "http", 80, "https", 443, "ssh", 22, "git", 22, "git+ssh", 22, "ssh+git", 22);
    /** Windows 盘符绝对路径。 */
    private static final Pattern WINDOWS_DRIVE = Pattern.compile("^[A-Za-z]:[\\\\/].*");
    /** 任意 scheme:// 形式。 */
    private static final Pattern URI_SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*)://(.*)$");
    /** SCP 风格：[user@]host:path。 */
    private static final Pattern SCP_LIKE = Pattern.compile("^(?:([^@/\\\\:]+)@)?([A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?):(.+)$");
    /** 无协议简写：host/path。 */
    private static final Pattern HOST_PATH_SHORTHAND = Pattern.compile("^([A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?)/(.+)$");
    /** 合法主机名（已小写）。 */
    private static final Pattern HOST_NAME = Pattern.compile("^[a-z0-9](?:[a-z0-9._-]*[a-z0-9])?$");
    /** 允许出现在 canonical key 中的本地路径前缀。 */
    private static final String LOCAL_PREFIX = "file:///";

    /** 归一化后的 known-public 仓库 key（用于比较）。 */
    private static final Set<String> KNOWN_PUBLIC_KEYS = canonicalizeAll(KNOWN_PUBLIC_REPOS).keys();

    /** 归一化后的 allowlist 原始 canon 值（保持配置顺序）。 */
    private final List<String> allowedRemotes;
    /** 归一化后的 allowlist 匹配 key。 */
    private final Set<String> allowedKeys;
    /** 归一化后的 pushBlockedRemotes（保持配置顺序）。 */
    private final List<String> pushBlockedRemotes;
    /** 归一化后的 pushBlocked 匹配 key（含 known-public 或按开关排除）。 */
    private final Set<String> pushBlockedKeys;
    /** 显式 pushBlockedRemotes 的匹配 key（任何开关下都优先禁写）。 */
    private final Set<String> explicitPushBlockedKeys;
    /** 是否显式允许向 known-public 仓库（模组源码仓）同步（默认 false）；不影响 allowlist 中的公开存档仓。 */
    private final boolean allowPublicRemoteSync;
    /** 无法归一化而被忽略的 allowlist 原始条目（仅供诊断；显示前请脱敏）。 */
    private final List<String> invalidAllowedEntries;
    /** 无法归一化而被忽略的 pushBlocked 原始条目（仅供诊断）。 */
    private final List<String> invalidPushBlockedEntries;

    /**
     * 构造策略（默认不允许向 known-public 仓库同步，等价于 {@code allowPublicRemoteSync=false}）。
     *
     * @param allowedRemotes     受管白名单原始条目（可为 null/空：任何仓库都不受管）
     * @param pushBlockedRemotes 额外禁写名单原始条目（可为 null/空）
     */
    public RemotePolicy(List<String> allowedRemotes, List<String> pushBlockedRemotes) {
        this(allowedRemotes, pushBlockedRemotes, false);
    }

    /**
     * 构造策略。
     *
     * @param allowedRemotes        受管白名单原始条目（可为 null/空）
     * @param pushBlockedRemotes    额外禁写名单原始条目（可为 null/空）
     * @param allowPublicRemoteSync 是否允许向 known-public 仓库同步；默认 {@code false}。
     *                              为 {@code true} 时解除 known-public 硬闸（按普通 allowlist 仓库处理）；
     *                              {@code pushBlockedRemotes} 中显式列出的仓库在任何情况下都仍然禁写。
     */
    public RemotePolicy(List<String> allowedRemotes, List<String> pushBlockedRemotes, boolean allowPublicRemoteSync) {
        this.allowPublicRemoteSync = allowPublicRemoteSync;
        Canonicalized allowed = canonicalizeAll(allowedRemotes);
        Canonicalized blocked = canonicalizeAll(pushBlockedRemotes);
        this.allowedRemotes = allowed.canonicalValues;
        this.allowedKeys = allowed.keys;
        this.pushBlockedRemotes = blocked.canonicalValues;
        this.invalidAllowedEntries = allowed.invalid;
        this.invalidPushBlockedEntries = blocked.invalid;

        // 语义（CONTRACT v0.9.1）：pushBlockedRemotes 中显式列出的仓库永远禁写（即使 allowPublicRemoteSync=true，
        // 且优先于 allowlist 判定）；known-public 仅在 allowPublicRemoteSync=false 时额外加入禁写集合。
        Set<String> explicit = new LinkedHashSet<>(blocked.keys);
        this.explicitPushBlockedKeys = Collections.unmodifiableSet(explicit);
        Set<String> effective = new LinkedHashSet<>(explicit);
        if (!allowPublicRemoteSync) {
            effective.addAll(KNOWN_PUBLIC_KEYS);
        }
        this.pushBlockedKeys = Collections.unmodifiableSet(effective);
    }

    /**
     * 默认策略：allowlist 只含公开存档仓库 {@link #DEFAULT_SAVE_REPO}（在 allowlist 中，因此受管；
     * 它不属于 known-public）；pushBlocked 为空；known-public 硬闸生效
     * （{@link #DEFAULT_PUBLIC_MOD_REPO} 永远不默认进入 allowlist）。
     *
     * @return 默认策略
     */
    public static RemotePolicy defaults() {
        return new RemotePolicy(List.of(DEFAULT_MANAGED_REPO), List.of(), false);
    }

    /**
     * 归一化远程仓库地址。
     *
     * @param rawUrl 原始 URL（可为 null）
     * @return 规范身份字符串（网络地址形如 {@code https://host[:port]/path}，本地地址形如
     *         {@code file:///e:/path/repo.git}）；空、非法、含内嵌密码、相对本地路径等返回 {@code null}
     */
    public static String canonicalize(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String s = rawUrl.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty() || containsControlCharacter(s)) {
            return null;
        }

        // 1) file:// URI 与显式绝对本地路径。
        if (startsWithIgnoreCase(s, "file:")) {
            return canonicalizeFileUri(s);
        }
        if (WINDOWS_DRIVE.matcher(s).matches() || s.startsWith("/") || s.startsWith("\\\\")) {
            try {
                return canonicalLocal(Path.of(s));
            } catch (RuntimeException e) {
                return null;
            }
        }

        // 2) scheme://
        Matcher uri = URI_SCHEME.matcher(s);
        if (uri.matches()) {
            String scheme = uri.group(1).toLowerCase(Locale.ROOT);
            if (!NETWORK_SCHEMES.contains(scheme)) {
                return null;
            }
            return canonicalizeNetworkAuthority(scheme, uri.group(2));
        }

        // 3) SCP 风格（git@github.com:owner/repo.git）
        Matcher scp = SCP_LIKE.matcher(s);
        if (scp.matches()) {
            return canonicalizeNetwork(scp.group(2).toLowerCase(Locale.ROOT), null, scp.group(3));
        }

        // 4) 无协议简写（github.com/owner/repo）
        Matcher shorthand = HOST_PATH_SHORTHAND.matcher(s);
        if (shorthand.matches()) {
            return canonicalizeNetwork(shorthand.group(1).toLowerCase(Locale.ROOT), null, shorthand.group(2));
        }
        // 相对本地路径及其它无法识别的写法一律不可用。
        return null;
    }

    /**
     * 判断两个远程地址是否指向同一仓库（按归一化结果比较；Windows 本地路径大小写不敏感）。
     *
     * @param a 地址 A（可为 null）
     * @param b 地址 B（可为 null）
     * @return 同一仓库返回 {@code true}
     */
    public static boolean sameRemote(String a, String b) {
        String ca = canonicalize(a);
        String cb = canonicalize(b);
        if (ca == null || cb == null) {
            return false;
        }
        return matchKey(ca).equals(matchKey(cb));
    }

    /**
     * 对原始 URL 做展示脱敏：去掉 userinfo（含用户名与密码）与 query/fragment；绝不回显凭据。
     *
     * @param rawUrl 原始 URL（可为 null）
     * @return 脱敏文本；空输入返回空串
     */
    public static String sanitizeForDisplay(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String s = rawUrl.trim();
        if (s.isEmpty()) {
            return "";
        }
        Matcher uri = URI_SCHEME.matcher(s);
        if (uri.matches()) {
            String scheme = uri.group(1);
            String rest = uri.group(2);
            int slash = rest.indexOf('/');
            String authority = slash < 0 ? rest : rest.substring(0, slash);
            String tail = slash < 0 ? "" : rest.substring(slash);
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            int query = tail.indexOf('?');
            if (query >= 0) {
                tail = tail.substring(0, query);
            }
            int fragment = tail.indexOf('#');
            if (fragment >= 0) {
                tail = tail.substring(0, fragment);
            }
            return scheme + "://" + authority + tail;
        }
        if (!WINDOWS_DRIVE.matcher(s).matches()) {
            Matcher scp = SCP_LIKE.matcher(s);
            if (scp.matches()) {
                return scp.group(2) + ":" + scp.group(3);
            }
        }
        return s;
    }

    /**
     * 原始 URL 是否命中 allowlist。
     *
     * @param rawUrl 原始 URL
     * @return 命中返回 {@code true}
     */
    public boolean isAllowed(String rawUrl) {
        String c = canonicalize(rawUrl);
        return c != null && allowedKeys.contains(matchKey(c));
    }

    /**
     * 原始 URL 是否属于 known-public 仓库（不受配置影响）。
     *
     * @param rawUrl 原始 URL
     * @return 属于返回 {@code true}
     */
    public boolean isKnownPublic(String rawUrl) {
        String c = canonicalize(rawUrl);
        return c != null && KNOWN_PUBLIC_KEYS.contains(matchKey(c));
    }

    /**
     * 原始 URL 是否被禁止写入（known-public 硬闸在 {@code allowPublicRemoteSync=false} 时生效；
     * 额外 pushBlockedRemotes 始终生效）。
     *
     * @param rawUrl 原始 URL
     * @return 禁写返回 {@code true}
     */
    public boolean isPushBlocked(String rawUrl) {
        String c = canonicalize(rawUrl);
        return c != null && pushBlockedKeys.contains(matchKey(c));
    }

    /**
     * 判定一对 fetch/push URL 的存档类别（无 .git 判断不在这里，由 {@link SaveScanner} 先行处理）。
     *
     * <p>判定顺序（CONTRACT v0.9.1）：
     * <ol>
     *   <li>fetch 或 push URL 为空/无法归一化 → {@link SaveKind#REMOTE_NOT_ALLOWED}；</li>
     *   <li>fetch 或 push URL 命中显式 {@code pushBlockedRemotes} → {@link SaveKind#PUSH_BLOCKED_PUBLIC_REPO}
     *       （任何开关下都优先拒绝）；</li>
     *   <li>{@code allowPublicRemoteSync=false} 且 fetch 或 push URL 命中 known-public →
     *       {@link SaveKind#PUSH_BLOCKED_PUBLIC_REPO}；</li>
     *   <li>fetch 或 push URL 不在 allowlist → {@link SaveKind#REMOTE_NOT_ALLOWED}；</li>
     *   <li>否则 → {@link SaveKind#MANAGED}。</li>
     * </ol>
     *
     * @param fetchUrl fetch URL（origin 的 url）
     * @param pushUrl  push URL（origin 的 pushurl，未配置时等于 fetch URL）
     * @return 分类（只可能是 MANAGED / REMOTE_NOT_ALLOWED / PUSH_BLOCKED_PUBLIC_REPO）
     */
    public SaveKind classify(String fetchUrl, String pushUrl) {
        String fetch = canonicalize(fetchUrl);
        String push = canonicalize(pushUrl);
        if (fetch == null || push == null) {
            return SaveKind.REMOTE_NOT_ALLOWED;
        }
        String fetchKey = matchKey(fetch);
        String pushKey = matchKey(push);
        if (explicitPushBlockedKeys.contains(fetchKey) || explicitPushBlockedKeys.contains(pushKey)) {
            return SaveKind.PUSH_BLOCKED_PUBLIC_REPO;
        }
        if (!allowPublicRemoteSync
                && (KNOWN_PUBLIC_KEYS.contains(fetchKey) || KNOWN_PUBLIC_KEYS.contains(pushKey))) {
            return SaveKind.PUSH_BLOCKED_PUBLIC_REPO;
        }
        if (!allowedKeys.contains(fetchKey) || !allowedKeys.contains(pushKey)) {
            return SaveKind.REMOTE_NOT_ALLOWED;
        }
        return SaveKind.MANAGED;
    }

    /**
     * @return 归一化后的 allowlist（规范字符串，保持配置顺序、去重）；不可变
     */
    public List<String> allowedRemotes() {
        return allowedRemotes;
    }

    /**
     * @return 归一化后的 pushBlockedRemotes（配置中显式给出的部分，规范字符串）；不可变
     */
    public List<String> pushBlockedRemotes() {
        return pushBlockedRemotes;
    }

    /**
     * @return 是否显式允许向 known-public 仓库（模组源码仓）同步
     */
    public boolean allowPublicRemoteSync() {
        return allowPublicRemoteSync;
    }

    /**
     * @return 无法归一化而被忽略的 allowlist 原始条目（诊断用；展示前请脱敏）
     */
    public List<String> invalidAllowedEntries() {
        return invalidAllowedEntries;
    }

    /**
     * @return 无法归一化而被忽略的 pushBlocked 原始条目（诊断用；展示前请脱敏）
     */
    public List<String> invalidPushBlockedEntries() {
        return invalidPushBlockedEntries;
    }

    /**
     * 匹配 key：Windows 下本地 file:/// 地址大小写不敏感；其余保持规范字符串。
     *
     * @param canonical 规范字符串
     * @return 用于集合比较的 key
     */
    private static String matchKey(String canonical) {
        if (canonical.startsWith(LOCAL_PREFIX) && isWindows()) {
            return canonical.toLowerCase(Locale.ROOT);
        }
        return canonical;
    }

    /**
     * 批量归一化：返回规范值列表、匹配 key 集合与非法原始条目。
     *
     * @param entries 原始条目
     * @return 归一化结果
     */
    private static Canonicalized canonicalizeAll(List<String> entries) {
        List<String> canonicalValues = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        List<String> invalid = new ArrayList<>();
        if (entries != null) {
            for (String raw : entries) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String c = canonicalize(raw);
                if (c == null) {
                    invalid.add(raw);
                } else if (keys.add(matchKey(c))) {
                    canonicalValues.add(c);
                }
            }
        }
        return new Canonicalized(List.copyOf(canonicalValues), Collections.unmodifiableSet(keys), List.copyOf(invalid));
    }

    /**
     * 解析 {@code scheme://authority/path}。
     *
     * @param scheme 已小写协议
     * @param rest   scheme:// 之后的内容
     * @return 规范身份或 null
     */
    private static String canonicalizeNetworkAuthority(String scheme, String rest) {
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash + 1);
        String userinfo = null;
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            userinfo = authority.substring(0, at);
            authority = authority.substring(at + 1);
            if (userinfo.indexOf(':') >= 0) {
                // 内嵌密码/token：拒绝，绝不进入规范身份。
                return null;
            }
        }
        Integer port = null;
        String host;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = authority.substring(0, close + 1).toLowerCase(Locale.ROOT);
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') {
                    return null;
                }
                port = parsePort(authority.substring(close + 2));
                if (port == null || port < 1 || port > 65535) {
                    return null;
                }
            }
        } else {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                port = parsePort(authority.substring(colon + 1));
                if (port == null || port < 1 || port > 65535) {
                    return null;
                }
            } else {
                host = authority;
            }
            host = host.toLowerCase(Locale.ROOT);
            if (!HOST_NAME.matcher(host).matches()) {
                return null;
            }
        }
        Integer defaultPort = DEFAULT_PORTS.get(scheme);
        if (port != null && port.equals(defaultPort)) {
            port = null;
        }
        return canonicalizeNetwork(host, port, path);
    }

    /**
     * 组装网络仓库规范身份：{@code https://host[:port]/path}。
     *
     * @param host 已小写主机（IPv6 保留方括号）
     * @param port 非默认端口或 null
     * @param path 原始路径（可带前导斜杠、末尾 .git、query/fragment）
     * @return 规范身份或 null
     */
    private static String canonicalizeNetwork(String host, Integer port, String path) {
        if (host == null || host.isEmpty() || path == null) {
            return null;
        }
        if (!host.startsWith("[") && !HOST_NAME.matcher(host).matches()) {
            return null;
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int fragment = path.indexOf('#');
        if (fragment >= 0) {
            path = path.substring(0, fragment);
        }
        StringBuilder normalized = new StringBuilder();
        for (String segment : path.replace('\\', '/').split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                return null;
            }
            if (normalized.length() > 0) {
                normalized.append('/');
            }
            normalized.append(segment);
        }
        String p = normalized.toString();
        if (p.toLowerCase(Locale.ROOT).endsWith(".git")) {
            p = p.substring(0, p.length() - 4);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.isEmpty()) {
            return null;
        }
        boolean github = host.equals("github.com");
        String pathPart = github ? p.toLowerCase(Locale.ROOT) : p;
        StringBuilder out = new StringBuilder("https://").append(host);
        if (port != null) {
            out.append(':').append(port);
        }
        out.append('/').append(pathPart);
        return out.toString();
    }

    /**
     * 归一化 file:// URI。
     *
     * @param s 原始 URI
     * @return 规范身份或 null
     */
    private static String canonicalizeFileUri(String s) {
        try {
            URI uri = URI.create(s);
            if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("file")) {
                return null;
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return null;
            }
            if (uri.getAuthority() != null && !uri.getAuthority().isEmpty()) {
                // 不支持 file://host/share 形式（避免 UNC 歧义）。
                return null;
            }
            String rawPath = uri.getPath();
            if (rawPath == null || rawPath.isEmpty()) {
                return null;
            }
            return canonicalLocal(Path.of(uri));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 归一化本地绝对路径：{@code file:///e:/path/repo.git}。
     *
     * @param path 绝对路径
     * @return 规范身份；非绝对路径返回 null
     */
    private static String canonicalLocal(Path path) {
        if (!path.isAbsolute()) {
            return null;
        }
        Path normalized = path.normalize();
        String s = normalized.toString().replace('\\', '/');
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("/")) {
            // POSIX 绝对路径：保留大小写。
            return LOCAL_PREFIX + s.substring(1);
        }
        // Windows 盘符：盘符小写，其余保留大小写。
        if (s.length() >= 2 && s.charAt(1) == ':') {
            s = s.substring(0, 1).toLowerCase(Locale.ROOT) + s.substring(1);
            return LOCAL_PREFIX + s;
        }
        return null;
    }

    /**
     * 解析端口；非法返回 null。
     *
     * @param text 端口文本
     * @return 端口或 null
     */
    private static Integer parsePort(String text) {
        if (text == null || text.isEmpty() || text.length() > 5) {
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return null;
            }
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 是否包含控制字符（换行/制表符/NUL 等）。
     *
     * @param s 文本
     * @return 含控制字符返回 true
     */
    private static boolean containsControlCharacter(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /**
     * 大小写不敏感前缀判断。
     *
     * @param text   文本
     * @param prefix 前缀
     * @return 是否以前缀开头
     */
    private static boolean startsWithIgnoreCase(String text, String prefix) {
        return text.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /**
     * 当前系统是否 Windows（决定本地路径匹配大小写）。
     *
     * @return Windows 返回 true
     */
    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 批量归一化结果。
     *
     * @param canonicalValues 规范值列表
     * @param keys            匹配 key 集合
     * @param invalid         非法原始条目
     */
    private record Canonicalized(List<String> canonicalValues, Set<String> keys, List<String> invalid) {
    }
}
