package dev.savesync.acceptance;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 归档重开独立验收用的 <b>GitHub API mock 服务器</b>（JDK 内置 {@link HttpServer}，仅 127.0.0.1）。
 *
 * <p>不依赖 core-h 的 harness：这是一个独立实现的、按 GitHub REST 公开契约响应的小服务器，记录全部请求供断言。
 * 支持 worker 需要的端点：</p>
 * <ul>
 *   <li>{@code POST /repos/{owner}/{repo}/actions/workflows/{workflow}/dispatches}（204；记录 inputs）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}/actions/workflows/{workflow}/runs} 与 {@code /actions/runs}（列出 run，支持按 display_title/event 过滤）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}/actions/runs/{id}}（run 状态；可按配置先 in_progress 若干次后给 conclusion）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}/releases/tags/{tag}}（release + assets；404 若未创建）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}/releases}（列表，附带支持）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}}（仓库信息：default_branch 等）</li>
 *   <li>{@code GET  /repos/{owner}/{repo}/git/ref/...}、{@code /tags}、{@code /branches}（只读辅助，尽量宽容）</li>
 * </ul>
 *
 * <p><b>行为由 {@link Behavior} 配置</b>：run 成功/失败/超时、成功但无 release、缺附件、已有同名 run（去重复用）、
 * 响应延迟（模拟慢 API）、dispatch 失败等。全部状态线程安全。</p>
 */
public final class ArchiveMockGitHub implements AutoCloseable {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

    /** 行为配置（可在 start 前或运行中修改；字段 volatile/并发安全）。 */
    public static final class Behavior {
        /** run 从 queued/in_progress 到 conclusion 需要被查询的次数（≥1；0 视为立即终态）。 */
        public volatile int pollsBeforeTerminal = 2;
        /** 终态 conclusion：success / failure / timed_out / cancelled / ""（永不结束）。 */
        public volatile String conclusion = "success";
        /** success 时是否创建 release。 */
        public volatile boolean createReleaseOnSuccess = true;
        /** release 附件数量（不含 SHA256SUMS）；≤0 时用 1 个 part。 */
        public volatile int partCount = 2;
        /** 每个 part 附件的大小（字节，mock 值）。 */
        public volatile long partSize = 1024L;
        /** success 时是否附加 SHA256SUMS 校验文件。 */
        public volatile boolean sumsFile = true;
        /** 缺附件测试：把某个 part 从 release.assets 中移除（1-based；0=不缺）。 */
        public volatile int omitPartIndex = 0;
        /** 延迟（毫秒）：所有响应前 sleep（模拟慢 API）。 */
        public volatile long responseDelayMs = 0L;
        /** dispatch 请求返回 HTTP 错误码（0=正常 204）。 */
        public volatile int dispatchHttpError = 0;
        /** release 查询返回 HTTP 错误码（0=正常；404 仅在未创建时自然返回）。 */
        public volatile int releaseHttpError = 0;
        /** 预置同名 run（去重测试）：非空时在 dispatch 前已有该 display_title 的 run（id 从 9000 起）。 */
        public volatile String preexistingRunTitle = null;
        public volatile String preexistingRunConclusion = "success";
        public volatile boolean preexistingRunHasRelease = true;
        /** 预置 run 的 target_sha（release 用）；可由测试设置。 */
        public volatile String preexistingRunTargetSha = null;
    }

    /** 一次收到的请求（脱敏：不保存 Authorization 值，只记 hasAuth）。 */
    public record RequestRecord(String method, String path, String query, String body, boolean hasAuth) {
    }

    /** mock 中的一个 run。 */
    public static final class Run {
        public final long id;
        public final String title;
        public final String workflow;
        public final Map<String, String> inputs;
        public final Instant createdAt = Instant.now();
        public volatile Instant startedAt = Instant.now();
        public volatile Instant updatedAt = Instant.now();
        public volatile String status = "queued";
        public volatile String conclusion = null;
        public volatile String headSha;
        public volatile String headBranch = "main";
        public volatile int polls = 0;
        public volatile boolean timedOutNeverCompletes = false;
        public volatile boolean preexisting = false;
        public volatile boolean releaseCreated = false;

        Run(long id, String title, String workflow, Map<String, String> inputs, String headSha) {
            this.id = id;
            this.title = title;
            this.workflow = workflow;
            this.inputs = inputs;
            this.headSha = headSha;
        }
    }

    private final HttpServer server;
    private final int port;
    private final Behavior behavior = new Behavior();
    private final List<RequestRecord> requests = Collections.synchronizedList(new ArrayList<>());
    private final Map<Long, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, Run> runsByTitle = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> releases = new ConcurrentHashMap<>();
    private final AtomicInteger runIdSeq = new AtomicInteger(1001);
    private final AtomicInteger releaseIdSeq = new AtomicInteger(5001);
    private final Object lock = new Object();
    private volatile String pathPrefix = "";

    private ArchiveMockGitHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "archive-mock-github");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    /** 启动 mock（随机端口）。 */
    public static ArchiveMockGitHub start() throws IOException {
        return new ArchiveMockGitHub();
    }

    /** api-base 根 URL，如 {@code http://127.0.0.1:53421}。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + port + pathPrefix;
    }

    /** 设 API 路径前缀（如 GitHub Enterprise 风格 {@code /api/v3}）；默认空。 */
    public void setPathPrefix(String prefix) {
        this.pathPrefix = prefix == null ? "" : (prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix);
    }

    public Behavior behavior() {
        return behavior;
    }

    /** 预置一个“已有同名 run”（去重/复用测试）：不经过 dispatch，直接存在于 mock 中。 */
    public Run seedPreexistingRun(String displayTitle, String workflow, Map<String, String> inputs, String targetSha, String conclusion, boolean createRelease) {
        Map<String, String> in = new LinkedHashMap<>(inputs == null ? Map.of() : inputs);
        long id = 9000L + runIdSeq.incrementAndGet() % 1000;
        Run r = new Run(id, displayTitle, workflow, in, targetSha);
        r.preexisting = true;
        r.status = "completed";
        r.conclusion = conclusion == null ? "success" : conclusion;
        r.polls = 999;
        runs.put(id, r);
        runsByTitle.put(displayTitle, r);
        if (createRelease && "success".equals(r.conclusion)) {
            createReleaseFor(r);
        }
        return r;
    }

    // ------------------------------------------------------------------
    // 查询辅助（断言用）
    // ------------------------------------------------------------------

    public List<RequestRecord> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    public List<RequestRecord> requests(String method, String pathContains) {
        List<RequestRecord> out = new ArrayList<>();
        synchronized (requests) {
            for (RequestRecord r : requests) {
                if (r.method().equalsIgnoreCase(method) && r.path().contains(pathContains)) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    /** 已收到的 dispatch 请求（POST .../dispatches）。 */
    public List<RequestRecord> dispatches() {
        List<RequestRecord> out = new ArrayList<>();
        synchronized (requests) {
            for (RequestRecord r : requests) {
                if ("POST".equals(r.method()) && r.path().endsWith("/dispatches")) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    /** 最近一次 dispatch 的 inputs（解析自 JSON body；无则空 map）。 */
    public Map<String, String> lastDispatchInputs() {
        List<RequestRecord> d = dispatches();
        if (d.isEmpty()) {
            return Map.of();
        }
        return parseInputs(d.get(d.size() - 1).body());
    }

    public List<Run> runs() {
        return runs.values().stream().filter(r -> !r.preexisting).sorted((a, b) -> Long.compare(a.id, b.id)).toList();
    }

    public Run run(long id) {
        return runs.get(id);
    }

    /** 当前已创建的 release 快照（tag → map）。 */
    public Map<String, Map<String, Object>> releases() {
        return Map.copyOf(releases);
    }

    public Map<String, Object> release(String tag) {
        return releases.get(tag);
    }

    /** 手动把某个 run 推进到终态（测试里模拟 Actions 完成）。 */
    public void completeRun(long runId, String conclusion) {
        Run r = runs.get(runId);
        if (r == null) {
            return;
        }
        r.conclusion = conclusion;
        r.status = "completed";
        r.updatedAt = Instant.now();
        if ("success".equals(conclusion)) {
            createReleaseFor(r);
        }
    }

    // ------------------------------------------------------------------
    // HTTP 处理
    // ------------------------------------------------------------------

    private void handle(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            String rawPath = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String path = rawPath;
            if (!pathPrefix.isEmpty() && path.startsWith(pathPrefix)) {
                path = path.substring(pathPrefix.length());
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Headers h = ex.getRequestHeaders();
            boolean hasAuth = h.containsKey("Authorization") || h.containsKey("authorization");
            synchronized (requests) {
                requests.add(new RequestRecord(method, path, query == null ? "" : query, body, hasAuth));
            }
            long delay = behavior.responseDelayMs;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            route(ex, method, path, query == null ? "" : query, body);
        } catch (Throwable t) {
            try {
                respond(ex, 500, Map.of("message", "mock error: " + t));
            } catch (Throwable ignored) {
                // 响应已发。
            }
        } finally {
            ex.close();
        }
    }

    private void route(HttpExchange ex, String method, String path, String query, String body) throws IOException {
        Map<String, String> q = parseQuery(query);
        // GET /repos/{owner}/{repo}
        Matcher repoM = Pattern.compile("^/repos/([^/]+)/([^/]+)/?$").matcher(path);
        if (repoM.matches()) {
            if ("GET".equals(method)) {
                respond(ex, 200, repoJson(repoM.group(1), repoM.group(2)));
            } else {
                respond(ex, 405, Map.of("message", "method not allowed"));
            }
            return;
        }
        // POST .../actions/workflows/{wf}/dispatches
        Matcher dispM = Pattern.compile("^/repos/([^/]+)/([^/]+)/actions/workflows/([^/]+)/dispatches/?$").matcher(path);
        if (dispM.matches()) {
            if (!"POST".equals(method)) {
                respond(ex, 405, Map.of("message", "method not allowed"));
                return;
            }
            if (behavior.dispatchHttpError != 0) {
                respond(ex, behavior.dispatchHttpError, Map.of("message", "mock dispatch error"));
                return;
            }
            Map<String, String> inputs = parseInputs(body);
            String tag = inputs.getOrDefault("tag_name", "");
            String title = "SaveSync Archive " + tag;
            String targetSha = inputs.getOrDefault("target_sha", "");
            String wf = URLDecoder.decode(dispM.group(3), StandardCharsets.UTF_8);
            Run existing = runsByTitle.get(title);
            Run r;
            if (existing != null) {
                r = existing; // 幂等：同 title 不新建 run
            } else {
                r = new Run(runIdSeq.getAndIncrement(), title, wf, inputs, targetSha);
                runs.put(r.id, r);
                runsByTitle.put(title, r);
            }
            respond(ex, 204, null);
            return;
        }
        // GET .../actions/workflows/{wf}/runs  OR  .../actions/runs
        Matcher wfRunsM = Pattern.compile("^/repos/([^/]+)/([^/]+)/actions/workflows/([^/]+)/runs/?$").matcher(path);
        Matcher allRunsM = Pattern.compile("^/repos/([^/]+)/([^/]+)/actions/runs/?$").matcher(path);
        if ("GET".equals(method) && (wfRunsM.matches() || allRunsM.matches())) {
            String wfFilter = wfRunsM.matches() ? URLDecoder.decode(wfRunsM.group(3), StandardCharsets.UTF_8) : null;
            List<Map<String, Object>> out = new ArrayList<>();
            List<Run> snapshot = new ArrayList<>(runs.values());
            snapshot.sort((a, b) -> Long.compare(b.id, a.id));
            for (Run r : snapshot) {
                if (wfFilter != null && !wfFilter.equals(r.workflow)) {
                    continue;
                }
                out.add(runJson(r));
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("total_count", out.size());
            resp.put("workflow_runs", out);
            respond(ex, 200, resp);
            return;
        }
        // GET .../actions/runs/{id}
        Matcher runM = Pattern.compile("^/repos/([^/]+)/([^/]+)/actions/runs/(\\d+)/?$").matcher(path);
        if ("GET".equals(method) && runM.matches()) {
            long id = Long.parseLong(runM.group(3));
            Run r = runs.get(id);
            if (r == null) {
                respond(ex, 404, Map.of("message", "Not Found"));
                return;
            }
            advanceRun(r);
            respond(ex, 200, runJson(r));
            return;
        }
        // GET .../releases/tags/{tag}
        Matcher relTagM = Pattern.compile("^/repos/([^/]+)/([^/]+)/releases/tags/(.+?)/?$").matcher(path);
        if ("GET".equals(method) && relTagM.matches()) {
            if (behavior.releaseHttpError != 0) {
                respond(ex, behavior.releaseHttpError, Map.of("message", "mock release error"));
                return;
            }
            String tag = URLDecoder.decode(relTagM.group(3), StandardCharsets.UTF_8);
            Map<String, Object> rel = releases.get(tag);
            if (rel == null) {
                respond(ex, 404, Map.of("message", "Not Found"));
            } else {
                respond(ex, 200, rel);
            }
            return;
        }
        // GET .../releases（列表）
        Matcher relListM = Pattern.compile("^/repos/([^/]+)/([^/]+)/releases/?$").matcher(path);
        if ("GET".equals(method) && relListM.matches()) {
            List<Map<String, Object>> out = new ArrayList<>(releases.values());
            respond(ex, 200, out);
            return;
        }
        // DELETE .../releases/{id}（失败清理 best-effort）
        Matcher delRelM = Pattern.compile("^/repos/([^/]+)/([^/]+)/releases/(\\d+)/?$").matcher(path);
        if ("DELETE".equals(method) && delRelM.matches()) {
            long id = Long.parseLong(delRelM.group(3));
            releases.entrySet().removeIf(e -> {
                Object rid = e.getValue().get("id");
                return rid instanceof Number && ((Number) rid).longValue() == id;
            });
            respond(ex, 204, null);
            return;
        }
        // DELETE .../git/refs/tags/{tag}（失败清理 best-effort）
        Matcher delTagM = Pattern.compile("^/repos/([^/]+)/([^/]+)/git/refs/tags/(.+?)/?$").matcher(path);
        if ("DELETE".equals(method) && delTagM.matches()) {
            String tag = URLDecoder.decode(delTagM.group(3), StandardCharsets.UTF_8);
            releases.remove(tag);
            respond(ex, 204, null);
            return;
        }
        // 宽容只读：git refs/tags/branches/contents
        if ("GET".equals(method) && (path.contains("/git/ref") || path.contains("/tags") || path.contains("/branches")
                || path.contains("/contents/") || path.endsWith("/contents"))) {
            respond(ex, 404, Map.of("message", "Not Found"));
            return;
        }
        respond(ex, 404, Map.of("message", "mock: unhandled " + method + " " + path));
    }

    private void advanceRun(Run r) {
        if ("completed".equals(r.status)) {
            return;
        }
        int n = ++r.polls;
        int needed = Math.max(1, behavior.pollsBeforeTerminal);
        if (n < needed) {
            r.status = "in_progress";
            r.startedAt = r.startedAt == null ? Instant.now() : r.startedAt;
            r.updatedAt = Instant.now();
            return;
        }
        String c = behavior.conclusion;
        if (c == null || c.isEmpty()) {
            r.status = "in_progress";
            r.updatedAt = Instant.now();
            return;
        }
        r.conclusion = c;
        r.status = "completed";
        r.updatedAt = Instant.now();
        if ("success".equals(c)) {
            createReleaseFor(r);
        } else {
            // 失败：不创建 release；若之前创建过半成品则删除（模拟 workflow 失败清理）
            String tag = r.inputs.get("tag_name");
            if (tag != null) {
                releases.remove(tag);
            }
        }
    }

    private void createReleaseFor(Run r) {
        if (!behavior.createReleaseOnSuccess || r.releaseCreated) {
            return;
        }
        String tag = r.inputs.get("tag_name");
        if (tag == null || tag.isBlank()) {
            return;
        }
        String seq = r.inputs.getOrDefault("archive_seq", "0");
        int parts = Math.max(1, behavior.partCount);
        List<Map<String, Object>> assets = new ArrayList<>();
        for (int i = 1; i <= parts; i++) {
            if (behavior.omitPartIndex == i) {
                continue;
            }
            assets.add(assetJson(releaseIdSeq.getAndIncrement(), String.format(Locale.ROOT, "%s-part-%03d.zip", seq, i), behavior.partSize));
        }
        if (behavior.sumsFile) {
            assets.add(assetJson(releaseIdSeq.getAndIncrement(), seq + "-SHA256SUMS.txt", 128L));
        }
        Map<String, Object> rel = new LinkedHashMap<>();
        long id = releaseIdSeq.getAndIncrement();
        rel.put("id", id);
        rel.put("tag_name", tag);
        rel.put("name", tag);
        rel.put("draft", false);
        rel.put("prerelease", false);
        rel.put("target_commitish", r.headSha == null ? "" : r.headSha);
        rel.put("html_url", baseUrl() + "/Owner/Repo/releases/tag/" + tag);
        rel.put("upload_url", baseUrl() + "/uploads/releases/" + id + "/assets{?name,label}");
        rel.put("assets", assets);
        rel.put("body", "SaveSync Archive release\n- tag: " + tag + "\n- seq: " + seq + "\n- target_sha: " + r.headSha
                + "\n- requester: " + r.inputs.getOrDefault("requester", "") + "\n- run_id: " + r.inputs.getOrDefault("run_id", ""));
        rel.put("created_at", ISO.format(Instant.now()));
        rel.put("published_at", ISO.format(Instant.now()));
        releases.put(tag, rel);
        r.releaseCreated = true;
    }

    private static Map<String, Object> assetJson(long id, String name, long size) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("name", name);
        a.put("size", size);
        a.put("state", "uploaded");
        a.put("content_type", name.endsWith(".txt") ? "text/plain" : "application/zip");
        a.put("download_count", 0);
        a.put("created_at", ISO.format(Instant.now()));
        a.put("updated_at", ISO.format(Instant.now()));
        return a;
    }

    private Map<String, Object> runJson(Run r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id);
        m.put("name", "SaveSync Archive");
        m.put("display_title", r.title);
        m.put("run_name", r.title);
        m.put("event", "workflow_dispatch");
        m.put("status", r.status);
        m.put("conclusion", r.conclusion);
        m.put("head_branch", r.headBranch);
        m.put("head_sha", r.headSha == null ? "" : r.headSha);
        m.put("workflow_id", 42);
        m.put("path", ".github/workflows/" + r.workflow);
        m.put("run_attempt", 1);
        m.put("run_number", r.id % 1000);
        m.put("html_url", baseUrl() + "/Owner/Repo/actions/runs/" + r.id);
        m.put("created_at", ISO.format(r.createdAt));
        m.put("run_started_at", ISO.format(r.startedAt));
        m.put("updated_at", ISO.format(r.updatedAt));
        return m;
    }

    private Map<String, Object> repoJson(String owner, String repo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", 1);
        m.put("name", repo);
        m.put("full_name", owner + "/" + repo);
        m.put("default_branch", "main");
        m.put("private", false);
        m.put("permissions", Map.of("admin", true, "push", true, "pull", true));
        return m;
    }

    // ------------------------------------------------------------------
    // JSON 极简解析（仅用于 dispatch inputs 与测试断言；无第三方依赖）
    // ------------------------------------------------------------------

    /** 解析 dispatch body 的 {@code inputs:{key:value,...}}（仅字符串/数字/布尔值；嵌套忽略）。 */
    public static Map<String, String> parseInputs(String body) {
        Map<String, String> out = new LinkedHashMap<>();
        if (body == null || body.isBlank()) {
            return out;
        }
        int idx = body.indexOf("\"inputs\"");
        if (idx < 0) {
            return out;
        }
        int open = body.indexOf('{', idx);
        if (open < 0) {
            return out;
        }
        int depth = 0;
        int close = -1;
        boolean inStr = false;
        boolean esc = false;
        for (int i = open; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    close = i;
                    break;
                }
            }
        }
        if (close < 0) {
            return out;
        }
        String inner = body.substring(open + 1, close);
        Matcher m = Pattern.compile("\"([^\"]+)\"\\s*:\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|(-?\\d+(?:\\.\\d+)?)|(true|false))").matcher(inner);
        while (m.find()) {
            String key = m.group(1);
            String val;
            if (m.group(2) != null) {
                val = unescape(m.group(2));
            } else if (m.group(3) != null) {
                val = m.group(3);
            } else {
                val = m.group(4);
            }
            out.put(key, val);
        }
        return out;
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    default -> sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null || query.isBlank()) {
            return out;
        }
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq < 0) {
                out.put(URLDecoder.decode(kv, StandardCharsets.UTF_8), "");
            } else {
                out.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static void respond(HttpExchange ex, int status, Object json) throws IOException {
        if (json == null) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = toJson(json).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** 极简 JSON 序列化（支持 Map/List/String/Number/Boolean/null）。 */
    public static String toJson(Object o) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, o);
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object o) {
        if (o == null) {
            sb.append("null");
        } else if (o instanceof String s) {
            sb.append('"').append(escape(s)).append('"');
        } else if (o instanceof Number || o instanceof Boolean) {
            sb.append(o);
        } else if (o instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(escape(String.valueOf(e.getKey()))).append("\":");
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object x : it) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(sb, x);
            }
            sb.append(']');
        } else {
            sb.append('"').append(escape(String.valueOf(o))).append('"');
        }
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    @Override
    public void close() {
        try {
            server.stop(0);
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }
}
