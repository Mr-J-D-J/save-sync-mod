package dev.savesync.archive;

import dev.savesync.core.Json;
import dev.savesync.core.Log;
import dev.savesync.helper.TokenSource;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 读取远端/本地的归档序号与远端 main SHA（task-15 {@code docs/ARCHIVE-REOPEN.md §4/§7}）。
 *
 * <p><b>不 fetch 全仓</b>：</p>
 * <ul>
 *   <li>本地仓库（origin 为绝对/相对路径或 {@code file://}，测试/本地 bare）：{@code git ls-remote <origin> refs/heads/<branch>}
 *       取 main SHA；{@code git -C <origin> show <sha>:savesync-archive-seq.txt} 读 seq（缺失/非法→seq=0,
 *       {@code seqPresent=false}）。</li>
 *   <li>GitHub origin（https/ssh/scp 形式）：GitHub REST API
 *       {@code GET {apiBase}/repos/{owner}/{repo}/git/ref/heads/<branch>} 取 main SHA；{@code GET .../contents/savesync-archive-seq.txt?ref=<branch>}
 *       （raw）读 seq（404→seq=0, {@code seqPresent=false}）。token 仅作为 HTTP {@code Authorization: Bearer}，
 *       绝不进 argv/日志；token 来源：env {@code SAVESYNC_GITHUB_TOKEN} 非空优先，否则 {@code tokenFile}（UTF-8 BOM/首个非空非#行）。
 *       匿名也可（公开仓）；私有仓无 token → 401/403 → {@link ArchiveException}。</li>
 *   <li>其他远端（非本地、非 github）：{@code git ls-remote} 取 main SHA；seq 尝试本地对象 {@code git show}，不可用 → 抛
 *       {@link ArchiveException}（归档预检失败，不误开）。</li>
 * </ul>
 *
 * <p><b>阻塞</b>：本类 {@link #read} 会进行网络调用（本地 ls-remote ≤20s；GitHub API connect 5s/request 15s），
 * 模组必须放后台线程调用。<b>失败语义</b>：无 remote/无分支/认证失败/网络失败/API 错误 → 抛 {@link ArchiveException}
 * （中文消息，已脱敏）；<b>没有 seq 文件</b>不是失败 → {@code RemoteInfo.seq=0, seqPresent=false}。</p>
 */
public final class ArchiveRemote {
    /** 默认 GitHub REST API base。 */
    public static final String DEFAULT_API_BASE = "https://api.github.com";
    /** HTTP 连接超时。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** HTTP 单请求超时。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    /** 本地 ls-remote 超时（秒）。 */
    private static final int LS_REMOTE_TIMEOUT_SECONDS = 20;
    /** 本地 git show 超时（秒）。 */
    private static final int LOCAL_SHOW_TIMEOUT_SECONDS = 15;

    private ArchiveRemote() {
    }

    /**
     * 远端归档信息（不可变）。
     */
    public static final class RemoteInfo {
        /** 远端 main 上的归档序号（无 seq 文件/非法 → 0）。 */
        public final int seq;
        /** 远端分支当前 main SHA（40 位小写 hex）。 */
        public final String mainSha;
        /** 远端 main 是否存在 {@code savesync-archive-seq.txt}（缺失/读取失败= false；文件存在但内容非法= true 且 seq=0）。 */
        public final boolean seqPresent;

        /**
         * 构造。
         *
         * @param seq        归档序号
         * @param mainSha    远端分支 SHA
         * @param seqPresent 是否存在 seq 文件
         */
        public RemoteInfo(int seq, String mainSha, boolean seqPresent) {
            this.seq = Math.max(0, seq);
            this.mainSha = mainSha;
            this.seqPresent = seqPresent;
        }

        @Override
        public String toString() {
            return "RemoteInfo{seq=" + seq + ", mainSha=" + mainSha + ", seqPresent=" + seqPresent + "}";
        }
    }

    /**
     * 读取本地存档根目录的 {@code savesync-archive-seq.txt}（缺失/不可读/非数字/负数 → 0；<b>不抛</b>）。
     *
     * @param repo 存档仓库根（可 null）
     * @return 归档序号（≥0）
     */
    public static int readLocalSeq(Path repo) {
        if (repo == null) {
            return 0;
        }
        return parseSeqQuiet(Files.isRegularFile(repo.resolve(ArchiveNaming.SEQ_FILE))
                ? readQuiet(repo.resolve(ArchiveNaming.SEQ_FILE)) : null);
    }

    /**
     * 读取远端归档信息（默认 api base={@link #DEFAULT_API_BASE}）。
     *
     * @param repo      本地存档仓库根（含 .git；用于读 origin）
     * @param branch    目标分支（如 main）
     * @param tokenFile token 文件（可 null；env SAVESYNC_GITHUB_TOKEN 优先；仅用于 GitHub API）
     * @return RemoteInfo
     * @throws ArchiveException remote 缺失/分支不存在/认证/网络/API 失败时（中文消息）
     */
    public static RemoteInfo read(Path repo, String branch, String tokenFile) throws ArchiveException {
        return read(repo, branch, tokenFile, DEFAULT_API_BASE);
    }

    /**
     * 读取远端归档信息（可指定 API base，测试用 mock；本地 origin 时 apiBase 不使用）。
     *
     * @param repo      本地存档仓库根
     * @param branch    目标分支
     * @param tokenFile token 文件（可 null）
     * @param apiBase   GitHub API base（null/空白 → 默认）
     * @return RemoteInfo
     * @throws ArchiveException 失败
     */
    public static RemoteInfo read(Path repo, String branch, String tokenFile, String apiBase) throws ArchiveException {
        if (repo == null) {
            throw new ArchiveException("归档预检失败：存档路径为空");
        }
        String br = branch == null || branch.isBlank() ? "main" : branch.trim();
        String origin = readOriginUrl(repo);
        if (origin == null || origin.isBlank()) {
            throw new ArchiveException("归档预检失败：存档没有 origin 远端");
        }
        LocalOrUri local = toLocalPath(origin);
        if (local != null) {
            return readLocalRemote(local.path, br, origin);
        }
        String[] gh = parseGitHub(origin);
        if (gh != null) {
            return readGitHub(gh[0], gh[1], br, tokenFile, apiBase == null || apiBase.isBlank() ? DEFAULT_API_BASE : apiBase.trim());
        }
        // 其他远端（SSH 非 github 等）：ls-remote 取 SHA；seq 尝试本地对象（可能不存在）。
        String sha = lsRemote(origin, br, null);
        boolean present = false;
        int seq = 0;
        GitOut show = git(repo, LOCAL_SHOW_TIMEOUT_SECONDS, null, "show", sha + ":" + ArchiveNaming.SEQ_FILE);
        if (show.exit == 0) {
            seq = parseSeqQuiet(show.stdout);
            present = true;
        } else {
            throw new ArchiveException("归档预检失败：无法读取远端归档序号（仅支持本地仓库或 GitHub 远端）");
        }
        return new RemoteInfo(seq, sha, present);
    }

    // ------------------------------------------------------------------
    // 本地/原始 URL 处理
    // ------------------------------------------------------------------

    private static final class LocalOrUri {
        final Path path;

        LocalOrUri(Path path) {
            this.path = path;
        }
    }

    /** 规范化本地仓库根路径。 */
    private static Path localPath(Path repo) {
        Path p = repo.toAbsolutePath().normalize();
        try {
            return p.toRealPath();
        } catch (IOException | RuntimeException ignored) {
            return p;
        }
    }

    private static LocalOrUri toLocalPath(String origin) {
        String o = origin.trim();
        if (o.startsWith("file:")) {
            try {
                return new LocalOrUri(localPath(Path.of(URI.create(o))));
            } catch (RuntimeException ex) {
                return null;
            }
        }
        if (o.matches("^[A-Za-z]:[\\\\/].*") || o.startsWith("/") || o.startsWith("\\\\")) {
            try {
                return new LocalOrUri(localPath(Path.of(o)));
            } catch (RuntimeException ex) {
                return null;
            }
        }
        // 相对路径（含 ./ ../）：含 ':' 的一律先当 URL（避免把 git@github.com:x 当路径）
        if (!o.contains("://") && !o.contains("@") && !o.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*")) {
            try {
                return new LocalOrUri(localPath(Path.of(o)));
            } catch (RuntimeException ex) {
                return null;
            }
        }
        return null;
    }

    /**
     * 从 origin URL 解析 GitHub owner/repo（支持 https、ssh://、scp 式 git@github.com:owner/repo.git、带 userinfo）。
     *
     * @param url origin URL
     * @return {@code [owner, repo]} 或 null（非 github）
     */
    public static String[] parseGitHub(String url) {
        if (url == null) {
            return null;
        }
        String s = url.trim();
        // 去掉 scheme / userinfo
        String rest = s;
        if (rest.contains("://")) {
            rest = rest.substring(rest.indexOf("://") + 3);
        }
        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            rest = rest.substring(at + 1);
        }
        // host[:port]/path  或  host:path（scp）
        String host;
        String path;
        int slash = rest.indexOf('/');
        int colon = rest.indexOf(':');
        if (slash < 0) {
            return null;
        }
        if (colon >= 0 && colon < slash) {
            host = rest.substring(0, colon);
            path = rest.substring(colon + 1);
        } else {
            host = rest.substring(0, slash);
            path = rest.substring(slash + 1);
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        if (!host.equals("github.com")) {
            return null;
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.endsWith(".git")) {
            path = path.substring(0, path.length() - 4);
        }
        String[] parts = path.split("/");
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        return new String[]{parts[0], parts[1]};
    }

    private static RemoteInfo readLocalRemote(Path originPath, String branch, String originForMsg) throws ArchiveException {
        if (!Files.exists(originPath)) {
            throw new ArchiveException("归档预检失败：本地远端不存在（" + originForMsg + "）");
        }
        String sha = lsRemote(originPath.toString(), branch, null);
        boolean present = false;
        int seq = 0;
        GitOut show = git(originPath, LOCAL_SHOW_TIMEOUT_SECONDS, null, "show", sha + ":" + ArchiveNaming.SEQ_FILE);
        if (show.exit == 0) {
            seq = parseSeqQuiet(show.stdout);
            present = true;
        }
        return new RemoteInfo(seq, sha, present);
    }

    private static RemoteInfo readGitHub(String owner, String repo, String branch, String tokenFile, String apiBase)
            throws ArchiveException {
        String token = loadToken(tokenFile);
        String base = apiBase.endsWith("/") ? apiBase.substring(0, apiBase.length() - 1) : apiBase;
        HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NORMAL).build();
        // 1) main SHA
        String refUrl = base + "/repos/" + enc(owner) + "/" + enc(repo) + "/git/ref/heads/" + encPath(branch);
        HttpResp ref = httpGet(client, refUrl, token, acceptJson());
        if (ref.status == 404) {
            throw new ArchiveException("归档预检失败：远端分支不存在（" + owner + "/" + repo + ":" + branch + "）");
        }
        if (ref.status == 401 || ref.status == 403) {
            throw new ArchiveException("归档预检失败：GitHub 认证失败或无权限读取 " + owner + "/" + repo + "（HTTP " + ref.status + "）");
        }
        if (ref.status != 200) {
            throw new ArchiveException("归档预检失败：读取远端分支失败（HTTP " + ref.status + "）");
        }
        String mainSha = null;
        try {
            Object parsed = Json.parse(ref.body);
            if (parsed instanceof Map<?, ?> m && m.get("object") instanceof Map<?, ?> obj) {
                Object sha = obj.get("sha");
                if (sha != null) {
                    mainSha = String.valueOf(sha).trim();
                }
            }
        } catch (RuntimeException ignored) {
            // 下面统一报错。
        }
        if (mainSha == null || !mainSha.matches("[0-9a-f]{40}")) {
            throw new ArchiveException("归档预检失败：GitHub 返回的分支信息缺少 object.sha");
        }
        // 2) seq 文件（raw；404 → 缺失）
        String seqUrl = base + "/repos/" + enc(owner) + "/" + enc(repo) + "/contents/" + ArchiveNaming.SEQ_FILE
                + "?ref=" + enc(branch);
        HttpResp seqResp = httpGet(client, seqUrl, token, "application/vnd.github.raw+json");
        if (seqResp.status == 404) {
            return new RemoteInfo(0, mainSha, false);
        }
        if (seqResp.status == 401 || seqResp.status == 403) {
            throw new ArchiveException("归档预检失败：GitHub 认证失败或无权限读取 " + owner + "/" + repo + "（HTTP " + seqResp.status + "）");
        }
        if (seqResp.status != 200) {
            throw new ArchiveException("归档预检失败：读取远端归档序号失败（HTTP " + seqResp.status + "）");
        }
        return new RemoteInfo(parseSeqQuiet(seqResp.body), mainSha, true);
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private static String acceptJson() {
        return "application/vnd.github+json";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String encPath(String branch) {
        // 分支名可能含 '/'：逐段编码，保留 '/'
        StringBuilder sb = new StringBuilder();
        for (String part : branch.split("/", -1)) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    private static String loadToken(String tokenFile) {
        Path tf = tokenFile == null || tokenFile.isBlank() ? null : Path.of(tokenFile.trim());
        String token = TokenSource.load("SAVESYNC_GITHUB_TOKEN", tf);
        if (token != null && !token.isBlank()) {
            Log.registerSecret(token);
            return token;
        }
        return null;
    }

    private static final class HttpResp {
        final int status;
        final String body;

        HttpResp(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static HttpResp httpGet(HttpClient client, String url, String token, String accept) throws ArchiveException {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET()
                    .header("Accept", accept).header("User-Agent", "SaveSync-Archive");
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new HttpResp(r.statusCode(), r.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ArchiveException("归档预检失败：读取远端被中断", ex);
        } catch (IOException | RuntimeException ex) {
            throw new ArchiveException("归档预检失败：无法连接远端 " + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 160), ex);
        }
    }

    /** 读取 origin URL（只读本地 git；失败返回 null）。 */
    private static String readOriginUrl(Path repo) {
        GitOut r = git(repo, 15, null, "remote", "get-url", "origin");
        if (r.exit != 0) {
            return null;
        }
        String s = r.stdout.trim();
        return s.isEmpty() ? null : s;
    }

    private static String lsRemote(String url, String branch, String token) throws ArchiveException {
        GitOut r = git(Path.of(".").toAbsolutePath().normalize(), LS_REMOTE_TIMEOUT_SECONDS, token,
                "ls-remote", url, "refs/heads/" + branch);
        if (r.exit != 0) {
            throw new ArchiveException("归档预检失败：无法访问远端（" + firstLine(r.stderr.isEmpty() ? r.stdout : r.stderr) + "）");
        }
        String want = "refs/heads/" + branch;
        for (String line : r.stdout.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            String[] p = t.split("\\s+");
            if (p.length >= 2 && want.equals(p[1]) && p[0].matches("[0-9a-f]{40}")) {
                return p[0];
            }
        }
        throw new ArchiveException("归档预检失败：远端不存在分支 " + branch);
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        for (String l : s.split("\\R")) {
            if (!l.isBlank()) {
                return Log.truncate(Log.sanitize(l.trim()), 160);
            }
        }
        return "";
    }

    private static int parseSeqQuiet(String text) {
        if (text == null) {
            return 0;
        }
        String t = text.replace("\uFEFF", "").trim();
        if (t.isEmpty()) {
            return 0;
        }
        // 取第一行（允许末尾换行）
        int nl = t.indexOf('\n');
        if (nl >= 0) {
            t = t.substring(0, nl).trim();
        }
        if (!t.matches("\\d{1,9}")) {
            return 0;
        }
        try {
            int v = Integer.parseInt(t);
            return Math.max(0, v);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String readQuiet(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    /** 简易 git 执行结果。 */
    private static final class GitOut {
        final int exit;
        final String stdout;
        final String stderr;

        GitOut(int exit, String stdout, String stderr) {
            this.exit = exit;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    /**
     * 执行 git（不注入 token；仅用于 ls-remote/show 的只读预检；无 token 的本地/公开仓足够）。
     */
    private static GitOut git(Path cwd, int timeoutSeconds, String token, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd.toFile());
            Map<String, String> env = pb.environment();
            for (String k : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                    "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS"}) {
                env.remove(k);
            }
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("GCM_INTERACTIVE", "never");
            env.put("GIT_ASKPASS", "");
            env.put("LC_ALL", "C");
            env.put("GIT_OPTIONAL_LOCKS", "0");
            Process p = pb.start();
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
                // 忽略。
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
            Thread to = new Thread(() -> copy(p.getInputStream(), out));
            Thread te = new Thread(() -> copy(p.getErrorStream(), err));
            to.setDaemon(true);
            te.setDaemon(true);
            to.start();
            te.start();
            boolean done;
            try {
                done = p.waitFor(Math.max(1, timeoutSeconds), java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
                return new GitOut(-1, "", "interrupted");
            }
            if (!done) {
                killTree(p);
                return new GitOut(-1, "", "timeout");
            }
            try {
                to.join(3000);
                te.join(3000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return new GitOut(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return new GitOut(-1, "", String.valueOf(ex.getMessage()));
        }
    }

    private static void copy(java.io.InputStream in, java.io.ByteArrayOutputStream out) {
        try (java.io.InputStream i = in) {
            byte[] b = new byte[8192];
            int n;
            while ((n = i.read(b)) != -1) {
                out.write(b, 0, n);
            }
        } catch (IOException ignored) {
            // 忽略。
        }
    }

    private static void killTree(Process p) {
        try {
            List<ProcessHandle> kids = new ArrayList<>();
            p.descendants().forEach(kids::add);
            for (ProcessHandle h : kids) {
                try {
                    h.destroyForcibly();
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
            p.destroyForcibly();
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }

    /**
     * 读取 archive seq 文件内容（供 worker/测试复用）。
     *
     * @param repo 仓库根
     * @return 文件内容；缺失返回 null
     */
    static String readSeqFileRaw(Path repo) {
        Path f = repo.resolve(ArchiveNaming.SEQ_FILE);
        return Files.isRegularFile(f) ? readQuiet(f) : null;
    }

    /**
     * 解析 seq 文本（缺失/非法→0；负数→0）。
     *
     * @param text 文本
     * @return 非负整数
     */
    static int parseSeq(String text) {
        return parseSeqQuiet(text);
    }

    /** 测试/诊断用：Optional wrapper。 */
    static Optional<String> originUrl(Path repo) {
        return Optional.ofNullable(readOriginUrl(repo));
    }
}
