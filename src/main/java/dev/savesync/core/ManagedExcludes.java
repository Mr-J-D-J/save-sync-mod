package dev.savesync.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 受管排除规则：{@code .gitignore} 受管标记块 + {@code .git/info/exclude} 受管标记块 + 误跟踪清理
 * （CONTRACT §5.2）。
 *
 * <p><b>内建规则（不可被配置删除）</b>：{@code voxy/}、{@code session.lock}、{@code logs/}、
 * {@code crash-reports/}、{@code *.tmp}、{@code *.log}、{@code *.bak}、{@code level.dat_old}、
 * {@code .DS_Store}、{@code Thumbs.db}；另可追加 {@code extraExcludeRules}（已由 {@link SyncConfig}
 * 过滤危险/否定条目）。</p>
 *
 * <p><b>标记块</b>（两个文件相同）：</p>
 * <pre>
 * # &gt;&gt;&gt; SaveSync managed &gt;&gt;&gt;
 * &lt;rules&gt;
 * # &lt;&lt;&lt; SaveSync managed &lt;&lt;&lt;
 * </pre>
 * <p>块外内容原样保留（含用户已有规则/注释/空行），重复调用幂等；块里始终追加
 * {@code !.sync-chunks/} / {@code !.sync-chunks/**} 保护，避免同步机制自身被排除。</p>
 *
 * <p><b>两处文件的区别</b>：{@code .gitignore} 会随仓库提交（共享规则，不含本机大文件路径）；
 * {@code .git/info/exclude} 仅本地生效，额外包含每个大文件 manifest 对应的原文件路径
 * （{@code /相对路径}，特殊字符已转义）。</p>
 *
 * <p><b>误跟踪保护</b>：已跟踪但按规则应排除的路径由 {@link #findTrackedExcluded(Collection)} 列出，
 * {@link #untrackTrackedExcluded(Collection)} 用 {@code git rm --cached} 仅从 index 移除、
 * 保留工作区文件；删除会进入下一次 autoPush 提交，从而从远端树消失。</p>
 *
 * <p><b>匹配器</b>：内置一个 gitignore 子集匹配器（{@code *}、{@code ?}、{@code **}、{@code [...]}、
 * {@code /} 锚定、末尾 {@code /} 目录、无斜杠任意层级、{@code !} 否定），用于判断已跟踪文件/扫描候选
 * 是否被受管规则命中；最终 git 行为仍以系统 git 解析 .gitignore/info/exclude 为准。</p>
 */
public final class ManagedExcludes {
    /** 受管标记块起始行（.gitignore 与 .git/info/exclude 共用，CONTRACT §5.2）。 */
    public static final String MARKER_BEGIN = "# >>> SaveSync managed >>>";

    /** 受管标记块结束行。 */
    public static final String MARKER_END = "# <<< SaveSync managed <<<";

    /** 内建排除规则（不可被配置删除）。 */
    public static final List<String> BUILTIN_RULES = List.of(
            "voxy/", "session.lock", "logs/", "crash-reports/", "*.tmp", "*.log", "*.bak", "level.dat_old",
            ".DS_Store", "Thumbs.db");

    /** 同步机制自身的保护性否定规则（始终位于受管块末尾）。 */
    public static final List<String> PROTECTION_RULES = List.of("!.sync-chunks/", "!.sync-chunks/**");

    /** 永不可被排除的同步机制目录名。 */
    public static final String CHUNK_DIR_NAME = ".sync-chunks";

    /** 仓库根目录（绝对规范路径）。 */
    private final Path repo;

    /** Git 客户端（用于 gitDir、trackedFiles、untrackPaths）。 */
    private final GitClient git;

    /** 追加规则（已清洗，不含否定/危险规则）。 */
    private final List<String> extraRules;

    /**
     * 构造受管排除管理器。
     *
     * @param repo       仓库根目录
     * @param git        Git 客户端
     * @param extraRules 追加规则（可为 null/空）
     */
    public ManagedExcludes(Path repo, GitClient git, List<String> extraRules) {
        this.repo = repo.toAbsolutePath().normalize();
        this.git = git;
        this.extraRules = extraRules == null ? List.of() : List.copyOf(extraRules);
    }

    /**
     * 返回内建规则（不可变）。
     *
     * @return 内建规则
     */
    public static List<String> defaultRules() {
        return BUILTIN_RULES;
    }

    /**
     * 返回内建规则 + 追加规则（不含保护性否定行）。
     *
     * @return 生效规则
     */
    public List<String> rules() {
        List<String> all = new ArrayList<>(BUILTIN_RULES);
        all.addAll(extraRules);
        return Collections.unmodifiableList(all);
    }

    /**
     * 返回追加规则。
     *
     * @return 追加规则
     */
    public List<String> extraRules() {
        return extraRules;
    }

    /**
     * 返回 {@code .gitignore} 路径。
     *
     * @return {@code <repo>/.gitignore}
     */
    public Path gitignoreFile() {
        return repo.resolve(".gitignore");
    }

    /**
     * 返回 {@code .git/info/exclude} 路径（确保父目录存在）。
     *
     * @return {@code <gitDir>/info/exclude}
     */
    public Path excludeFile() {
        Path exclude = git.gitDir().resolve("info").resolve("exclude");
        try {
            Files.createDirectories(exclude.getParent());
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED, "创建 .git/info 目录失败: " + exclude, ex);
        }
        return exclude;
    }

    /**
     * 判断仓库相对路径是否被受管规则命中（仅规则，不含大文件 manifest 路径）。
     *
     * @param relPath 仓库相对路径（正斜杠或反斜杠）
     * @return 被排除返回 true
     */
    public boolean isExcluded(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return false;
        }
        return matchesAny(rules(), relPath);
    }

    /**
     * 判断路径是否被受管规则或大文件 manifest 路径命中。
     *
     * @param relPath    仓库相对路径
     * @param largePaths 大文件 manifest 的相对路径集合
     * @return 被排除返回 true
     */
    public boolean isExcluded(String relPath, Collection<String> largePaths) {
        String normalized = normalizeRel(relPath);
        if (largePaths != null && largePaths.contains(normalized)) {
            return true;
        }
        return isExcluded(normalized);
    }

    /**
     * 判断追加规则是否会命中 {@code .git} 或 {@code .sync-chunks}（命中则必须忽略并告警）。
     *
     * @param rule 追加规则
     * @return 危险返回 true
     */
    public static boolean isUnsafeExtraRule(String rule) {
        if (rule == null) {
            return true;
        }
        String r = rule.trim();
        if (r.isEmpty()) {
            return false;
        }
        // 直接位于仓库根下的 .git / .sync-chunks 子树一律视为危险（含字面量路径，如
        // ".sync-chunks/objects/abc" 或 ".git/config"）：这些是 Git 元数据与同步机制自身，永不可排除。
        // 通配/嵌套写法（如 "**/.sync-chunks/**"、"a/.git/x"）继续由下方 probes 判定。
        String rooted = r.startsWith("/") ? r.substring(1) : r;
        if (rooted.equals(".git") || rooted.startsWith(".git/")
                || rooted.equals(CHUNK_DIR_NAME) || rooted.startsWith(CHUNK_DIR_NAME + "/")) {
            return true;
        }
        String[] probes = {
                ".git", ".git/config", ".git/HEAD", ".git/refs/heads/main", ".git/objects/ab/cdef",
                CHUNK_DIR_NAME, CHUNK_DIR_NAME + "/", CHUNK_DIR_NAME + "/manifests/0123456789abcdef.json",
                CHUNK_DIR_NAME + "/objects/0123456789abcdef"
        };
        for (String probe : probes) {
            if (matchesPattern(r, probe)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单条（非否定）gitignore 规则是否命中给定路径。
     *
     * @param rule    规则（不带前导 {@code !}）
     * @param relPath 仓库相对路径
     * @return 命中返回 true
     */
    public static boolean matchesRule(String rule, String relPath) {
        if (rule == null || relPath == null) {
            return false;
        }
        String r = rule.trim();
        if (r.startsWith("!")) {
            r = r.substring(1).trim();
        }
        return matchesPattern(r, relPath);
    }

    /**
     * 按顺序评估一组 gitignore 规则（支持 {@code !} 否定；最后一个命中的规则生效）。
     *
     * @param rules   规则列表
     * @param relPath 仓库相对路径
     * @return 最终是否被忽略
     */
    public static boolean matchesAny(List<String> rules, String relPath) {
        boolean ignored = false;
        for (String raw : rules) {
            if (raw == null) {
                continue;
            }
            String r = raw.trim();
            if (r.isEmpty() || r.startsWith("#")) {
                continue;
            }
            boolean negated = false;
            if (r.startsWith("!")) {
                negated = true;
                r = r.substring(1).trim();
                if (r.isEmpty()) {
                    continue;
                }
            }
            if (matchesPattern(r, relPath)) {
                ignored = !negated;
            }
        }
        return ignored;
    }

    /**
     * 判断单条（已去否定的）规则是否命中路径。
     *
     * @param rule    规则
     * @param relPath 仓库相对路径
     * @return 命中返回 true
     */
    static boolean matchesPattern(String rule, String relPath) {
        if (rule == null || relPath == null) {
            return false;
        }
        String r = rule.trim();
        if (r.isEmpty() || r.startsWith("#")) {
            return false;
        }
        String path = normalizeRel(relPath);
        if (path.isEmpty()) {
            return false;
        }
        boolean dirOnly = r.endsWith("/");
        if (dirOnly) {
            r = r.substring(0, r.length() - 1);
        }
        boolean anchored = r.startsWith("/");
        if (anchored) {
            r = r.substring(1);
        }
        if (r.isEmpty()) {
            return false;
        }
        boolean hasSlash = r.indexOf('/') >= 0;
        String[] parts = path.split("/");
        if (!anchored && !hasSlash) {
            Pattern p = compilePattern(r);
            for (int i = 0; i < parts.length; i++) {
                boolean isLast = i == parts.length - 1;
                if (dirOnly && isLast) {
                    continue;
                }
                if (p.matcher(parts[i]).matches()) {
                    return true;
                }
            }
            return false;
        }
        Pattern p = compilePattern(r);
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                prefix.append('/');
            }
            prefix.append(parts[i]);
            boolean isLast = i == parts.length - 1;
            if (dirOnly && isLast) {
                continue;
            }
            if (p.matcher(prefix.toString()).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把 gitignore 风格模式（单条，不含 {@code !}、末尾 {@code /} 已处理）编译为正则。
     *
     * <p>支持 {@code *}（不跨目录）、{@code ?}、{@code **}（跨目录）、{@code [abc]} / {@code [!abc]}、
     * 反斜杠转义；其余字符字面匹配。语义为 gitignore 的常用子集。</p>
     *
     * @param pattern 模式
     * @return 正则
     */
    private static Pattern compilePattern(String pattern) {
        StringBuilder re = new StringBuilder();
        int n = pattern.length();
        int i = 0;
        while (i < n) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < n && pattern.charAt(i + 1) == '*') {
                    boolean slashBefore = i == 0 || pattern.charAt(i - 1) == '/';
                    boolean slashAfter = i + 2 < n && pattern.charAt(i + 2) == '/';
                    if (slashBefore && slashAfter) {
                        re.append("(?:.*/)?");
                        i += 3;
                        continue;
                    }
                    re.append(".*");
                    i += 2;
                    continue;
                }
                re.append("[^/]*");
                i++;
                continue;
            }
            if (c == '?') {
                re.append("[^/]");
                i++;
                continue;
            }
            if (c == '[') {
                int j = i + 1;
                if (j < n && (pattern.charAt(j) == '!' || pattern.charAt(j) == '^')) {
                    j++;
                }
                if (j < n && pattern.charAt(j) == ']') {
                    j++;
                }
                while (j < n && pattern.charAt(j) != ']') {
                    j++;
                }
                if (j >= n) {
                    re.append("\\[");
                    i++;
                    continue;
                }
                String cls = pattern.substring(i + 1, j);
                if (cls.startsWith("!")) {
                    cls = "^" + cls.substring(1);
                }
                re.append('[').append(cls.replace("\\", "\\\\")).append(']');
                i = j + 1;
                continue;
            }
            if (c == '\\' && i + 1 < n) {
                re.append(Pattern.quote(String.valueOf(pattern.charAt(i + 1))));
                i += 2;
                continue;
            }
            re.append(Pattern.quote(String.valueOf(c)));
            i++;
        }
        return Pattern.compile(re.toString());
    }

    /**
     * 归一化仓库相对路径（反斜杠转正斜杠、去 {@code ./} 前导与首尾斜杠）。
     *
     * @param relPath 原始相对路径
     * @return 归一化路径；null 输入返回空串
     */
    static String normalizeRel(String relPath) {
        if (relPath == null) {
            return "";
        }
        String p = relPath.replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /**
     * 把大文件相对路径转成 {@code .git/info/exclude} 中的字面量行：{@code /路径}（转义特殊字符）。
     *
     * @param relPath 相对路径
     * @return 以 {@code /} 开头的转义行
     */
    static String escapeLargePath(String relPath) {
        String p = normalizeRel(relPath);
        StringBuilder sb = new StringBuilder(p.length() + 8);
        sb.append('/');
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '\\' || c == ' ' || c == '#' || c == '!' || c == '*' || c == '?' || c == '[' || c == ']') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 确保 {@code .gitignore} 中存在最新的受管规则块（保留块外用户内容）。
     *
     * @return 文件内容发生变化返回 true
     */
    public boolean ensureGitignoreRules() {
        List<String> lines = new ArrayList<>(BUILTIN_RULES);
        lines.addAll(extraRules);
        lines.addAll(PROTECTION_RULES);
        return upsertManagedBlock(gitignoreFile(), lines);
    }

    /**
     * 确保 {@code .git/info/exclude} 中存在最新的受管规则块（规则 + 保护行 + 大文件原文件路径）。
     *
     * @param largePaths 大文件 manifest 相对路径集合（可为 null/空）
     * @return 文件内容发生变化返回 true
     */
    public boolean ensureInfoExclude(Collection<String> largePaths) {
        List<String> lines = new ArrayList<>(BUILTIN_RULES);
        lines.addAll(extraRules);
        lines.addAll(PROTECTION_RULES);
        if (largePaths != null) {
            Set<String> sorted = new java.util.TreeSet<>();
            for (String p : largePaths) {
                if (p != null && !p.isBlank()) {
                    sorted.add(escapeLargePath(p));
                }
            }
            lines.addAll(sorted);
        }
        return upsertManagedBlock(excludeFile(), lines);
    }

    /**
     * 写入/替换受管标记块：保留块外文本；若存在多个块则替换最后一个完整块；幂等；变更才落盘。
     *
     * @param file  目标文件
     * @param lines 块内规则行
     * @return 是否发生写入
     */
    private boolean upsertManagedBlock(Path file, List<String> lines) {
        String existing = "";
        boolean existed = false;
        try {
            if (Files.isRegularFile(file)) {
                existed = true;
                existing = Files.readString(file, StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED, "读取受管排除文件失败: " + file, ex);
        }
        StringBuilder block = new StringBuilder();
        block.append(MARKER_BEGIN).append('\n');
        for (String line : lines) {
            block.append(line).append('\n');
        }
        block.append(MARKER_END);
        boolean hasTrailingNewline = existing.endsWith("\n");
        String newline = existing.contains("\r\n") ? "\r\n" : "\n";
        String newBlock = block.toString().replace("\n", newline);

        String updated;
        int endIdx = existing.indexOf(MARKER_END);
        if (endIdx >= 0) {
            int beginIdx = existing.lastIndexOf(MARKER_BEGIN, endIdx);
            if (beginIdx >= 0) {
                updated = existing.substring(0, beginIdx) + newBlock + existing.substring(endIdx + MARKER_END.length());
            } else {
                String sep = existing.isEmpty() ? "" : (hasTrailingNewline ? newline : newline + newline);
                updated = existing + sep + newBlock + newline;
            }
        } else {
            String sep = existing.isEmpty() ? "" : (hasTrailingNewline ? newline : newline + newline);
            updated = existing + sep + newBlock + newline;
        }
        if (existed && existing.equals(updated)) {
            return false;
        }
        if (!existed && existing.equals(updated)) {
            return false;
        }
        Path temp = file.resolveSibling(file.getFileName().toString() + ".savesync.tmp");
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(temp, updated, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 清理失败不掩盖主错误。
            }
            throw new GitError(SyncErrorCode.EXCLUDES_FAILED, "写入受管排除文件失败: " + file, ex);
        }
        return true;
    }

    /**
     * 列出当前被 Git 跟踪、但按受管规则/大文件路径应排除的相对路径（只读）。
     *
     * @param largePaths 大文件 manifest 相对路径集合（可为 null）
     * @return 已跟踪的受管排除路径（按 git ls-files 顺序）
     */
    public List<String> findTrackedExcluded(Collection<String> largePaths) {
        List<String> tracked = git.trackedFiles();
        Set<String> large = new LinkedHashSet<>();
        if (largePaths != null) {
            for (String p : largePaths) {
                if (p != null) {
                    large.add(normalizeRel(p));
                }
            }
        }
        List<String> result = new ArrayList<>();
        for (String path : tracked) {
            if (large.contains(path) || isExcluded(path)) {
                result.add(path);
            }
        }
        return result;
    }

    /**
     * 安全 untrack 已跟踪但按受管规则应排除的路径：仅 {@code git rm --cached}，保留工作区文件。
     *
     * @param largePaths 大文件 manifest 相对路径集合（可为 null）
     * @return 被取消跟踪的路径列表
     */
    public List<String> untrackTrackedExcluded(Collection<String> largePaths) {
        List<String> paths = findTrackedExcluded(largePaths);
        if (paths.isEmpty()) {
            return paths;
        }
        git.untrackPaths(paths);
        Log.log("EXCLUDES", "untracked " + paths.size() + " tracked path(s) that match managed excludes (worktree files kept): "
                + sample(paths));
        return paths;
    }

    /**
     * autoPush/init 的“确保受管排除 + untrack”一体化入口（CONTRACT §3.4/§5.2/§5.3）。
     *
     * <p>顺序：写 {@code .gitignore} 受管块 → 写 {@code .git/info/exclude} 受管块（含 manifest 路径）
     * → 列出并 untrack 已跟踪的排除路径（保留工作区文件）。</p>
     *
     * @param largePaths 大文件 manifest 相对路径集合（可为 null）
     * @return 被取消跟踪的路径（可能为空）
     */
    public List<String> ensureManagedAndUntrack(Collection<String> largePaths) {
        boolean gi = ensureGitignoreRules();
        boolean ex = ensureInfoExclude(largePaths);
        if (gi || ex) {
            Log.log("EXCLUDES", "updated managed exclude blocks (gitignore=" + gi + ", info/exclude=" + ex + ")");
        }
        return untrackTrackedExcluded(largePaths);
    }

    /**
     * 生成路径样例摘要（最多 5 条），供 warning/日志使用（不含凭据）。
     *
     * @param paths 路径列表
     * @return 摘要文本
     */
    static String sample(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "[]";
        }
        int limit = Math.min(5, paths.size());
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(paths.get(i));
        }
        if (paths.size() > limit) {
            sb.append(", ... +").append(paths.size() - limit);
        }
        return sb.append(']').toString();
    }
}
