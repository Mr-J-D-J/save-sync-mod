package dev.savesync.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只读解析存档目录下的 Git 元数据（{@code .git/config}）。**只读**：不执行 git 命令、不写任何文件、
 * 不创建目录；供 {@link SaveScanner} 在扫描时判定 remote，不用于同步前的安全校验
 * （同步前由 {@link SyncService} 用真实 git 重新读取 origin）。
 *
 * <p>支持：普通仓库（{@code .git} 目录）、worktree/submodule（{@code .git} 文件 + {@code gitdir:}）、
 * {@code commondir}、多 {@code url}/{@code pushurl}、旧式 {@code [remote.origin]} 段。
 */
final class GitConfigReader {
    /** 区块头：[remote "origin"] / [remote.origin]。 */
    private static final Pattern SECTION_HEADER =
            Pattern.compile("^\\[\\s*([A-Za-z0-9.-]+)(?:\\s+\"((?:[^\"\\\\]|\\\\.)*)\")?\\s*]$");

    /** 读取状态。 */
    enum Status {
        /** 读取/解析成功（remotes 可能为空，即没有 remote）。 */
        OK,
        /** 没有 .git。 */
        NOT_GIT,
        /** 有 .git 但结构损坏（gitdir 指向不存在 / .git 文件非法）。 */
        BROKEN_GIT,
        /** 读取 config 或 .git 文件时发生 IO/权限错误。 */
        UNREADABLE
    }

    /**
     * 单个 remote 的 URL 配置。
     *
     * @param name     remote 名
     * @param urls     fetch url 列表（按出现顺序）
     * @param pushUrls 显式 pushurl 列表（按出现顺序；空表示沿用 urls）
     */
    record RemoteConfig(String name, List<String> urls, List<String> pushUrls) {
        /**
         * @return 实际 push URL 列表（未配置 pushurl 时等于 fetch urls）
         */
        List<String> effectivePushUrls() {
            return pushUrls.isEmpty() ? urls : pushUrls;
        }
    }

    /**
     * 读取结果。
     *
     * @param status  状态
     * @param remotes remote 配置（仅 OK 时有意义）
     */
    record Result(Status status, List<RemoteConfig> remotes) {
    }

    /** 工具类，禁止实例化。 */
    private GitConfigReader() {
    }

    /**
     * 只读读取存档目录的 remote 配置。
     *
     * @param saveDir 存档目录
     * @return 读取结果（永不抛异常）
     */
    static Result read(Path saveDir) {
        if (saveDir == null) {
            return new Result(Status.NOT_GIT, List.of());
        }
        try {
            Path dotGit = saveDir.resolve(".git");
            if (!Files.exists(dotGit)) {
                return new Result(Status.NOT_GIT, List.of());
            }
            Path gitDir;
            if (Files.isDirectory(dotGit)) {
                gitDir = dotGit;
            } else {
                String content;
                try {
                    content = Files.readString(dotGit, StandardCharsets.UTF_8).trim();
                } catch (IOException | RuntimeException e) {
                    return new Result(Status.UNREADABLE, List.of());
                }
                String prefix = "gitdir:";
                if (!content.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    return new Result(Status.BROKEN_GIT, List.of());
                }
                String target = content.substring(prefix.length()).trim();
                if (target.isEmpty()) {
                    return new Result(Status.BROKEN_GIT, List.of());
                }
                try {
                    gitDir = saveDir.resolve(target).normalize();
                } catch (RuntimeException e) {
                    return new Result(Status.BROKEN_GIT, List.of());
                }
                if (!Files.isDirectory(gitDir)) {
                    return new Result(Status.BROKEN_GIT, List.of());
                }
            }
            // worktree 的 config 位于 common dir；commondir 相对于 gitDir。
            Path commonDirFile = gitDir.resolve("commondir");
            if (Files.isRegularFile(commonDirFile)) {
                try {
                    String common = Files.readString(commonDirFile, StandardCharsets.UTF_8).trim();
                    if (!common.isEmpty()) {
                        Path resolved = gitDir.resolve(common).normalize();
                        if (Files.isDirectory(resolved)) {
                            gitDir = resolved;
                        } else {
                            return new Result(Status.BROKEN_GIT, List.of());
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    return new Result(Status.UNREADABLE, List.of());
                }
            }
            Path config = gitDir.resolve("config");
            if (!Files.exists(config)) {
                // 有 .git 但没有 config：视为没有 remote（REMOTE_NOT_ALLOWED），不是探测错误。
                return new Result(Status.OK, List.of());
            }
            if (!Files.isRegularFile(config)) {
                return new Result(Status.BROKEN_GIT, List.of());
            }
            String text;
            try {
                text = Files.readString(config, StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException e) {
                return new Result(Status.UNREADABLE, List.of());
            }
            return new Result(Status.OK, parseConfig(text));
        } catch (SecurityException e) {
            return new Result(Status.UNREADABLE, List.of());
        } catch (RuntimeException e) {
            return new Result(Status.BROKEN_GIT, List.of());
        }
    }

    /**
     * 解析 Git config 文本，提取 remote 的 url / pushurl。
     *
     * @param text config 文本
     * @return remote 配置列表（按 remote 首次出现顺序）
     */
    static List<RemoteConfig> parseConfig(String text) {
        Map<String, List<String>> urls = new LinkedHashMap<>();
        Map<String, List<String>> pushUrls = new LinkedHashMap<>();
        String section = null;
        String subsection = null;
        for (String rawLine : text.split("\\R", -1)) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                continue;
            }
            if (line.startsWith("[")) {
                Matcher matcher = SECTION_HEADER.matcher(line);
                if (matcher.matches()) {
                    String name = matcher.group(1);
                    String sub = matcher.group(2);
                    if (sub == null && name.indexOf('.') >= 0) {
                        int dot = name.indexOf('.');
                        sub = name.substring(dot + 1);
                        name = name.substring(0, dot);
                    }
                    section = name.toLowerCase(Locale.ROOT);
                    subsection = sub == null ? null : unescape(sub);
                } else {
                    section = null;
                    subsection = null;
                }
                continue;
            }
            if (!"remote".equals(section) || subsection == null) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String key = line.substring(0, equals).trim().toLowerCase(Locale.ROOT);
            if (!key.equals("url") && !key.equals("pushurl")) {
                continue;
            }
            String value = parseConfigValue(line.substring(equals + 1));
            if (value.isEmpty()) {
                continue;
            }
            Map<String, List<String>> target = key.equals("url") ? urls : pushUrls;
            target.computeIfAbsent(subsection, k -> new ArrayList<>()).add(value);
            urls.computeIfAbsent(subsection, k -> new ArrayList<>());
            pushUrls.computeIfAbsent(subsection, k -> new ArrayList<>());
        }
        List<RemoteConfig> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : urls.entrySet()) {
            String name = e.getKey();
            result.add(new RemoteConfig(name, List.copyOf(e.getValue()),
                    List.copyOf(pushUrls.getOrDefault(name, List.of()))));
        }
        return List.copyOf(result);
    }

    /**
     * 解析 Git 配置值：支持引号、转义、行内注释。
     *
     * @param raw 原始值文本
     * @return 解析后的值
     */
    private static String parseConfigValue(String raw) {
        StringBuilder out = new StringBuilder();
        StringBuilder pending = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inQuotes) {
                if (c == '\\' && i + 1 < raw.length()) {
                    char next = raw.charAt(++i);
                    pending.append(switch (next) {
                        case 'n' -> '\n';
                        case 't' -> '\t';
                        case 'b' -> '\b';
                        case '"' -> '"';
                        case '\\' -> '\\';
                        default -> next;
                    });
                } else if (c == '"') {
                    inQuotes = false;
                } else {
                    pending.append(c);
                }
            } else if (c == '"') {
                out.append(pending);
                pending.setLength(0);
                inQuotes = true;
            } else if (c == '#' || c == ';') {
                break;
            } else if (c == '\\' && i + 1 < raw.length()) {
                pending.append(raw.charAt(++i));
            } else if (c == ' ' || c == '\t') {
                pending.append(c);
            } else {
                out.append(pending);
                pending.setLength(0);
                pending.append(c);
            }
        }
        out.append(pending);
        return out.toString().trim();
    }

    /**
     * 反转义双引号内的字符。
     *
     * @param text 原始文本
     * @return 反转义结果
     */
    private static String unescape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                out.append(text.charAt(++i));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * 从 remote 列表中选择 origin。
     *
     * @param remotes remote 列表
     * @return origin 配置；不存在返回空
     */
    static Optional<RemoteConfig> findOrigin(List<RemoteConfig> remotes) {
        for (RemoteConfig remote : remotes) {
            if (remote.name().equals("origin")) {
                return Optional.of(remote);
            }
        }
        return Optional.empty();
    }
}
