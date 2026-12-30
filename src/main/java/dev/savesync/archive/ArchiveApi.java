package dev.savesync.archive;

import dev.savesync.core.Json;
import dev.savesync.core.Log;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 归档重开的 GitHub REST API 客户端（仅 JDK HttpClient；无新依赖）。
 *
 * <p>调用的端点（测试 mock 按此实现；字段按 GitHub REST 真实结构，缺失字段容错）：</p>
 * <ol>
 *   <li><b>查找/复用 run</b>：{@code GET {base}/repos/{owner}/{repo}/actions/workflows/{workflow}/runs?per_page=50}
 *       （失败 404/非 200 时回退 {@code GET /repos/{owner}/{repo}/actions/runs?event=workflow_dispatch&per_page=50}）；
 *       解析 {@code workflow_runs[]} 的 {@code id/status/conclusion/display_title/name/html_url/head_branch}；
 *       匹配 run-name {@code "SaveSync Archive <tag>"}（display_title 优先，其次 name）。</li>
 *   <li><b>派发</b>：{@code POST /repos/{owner}/{repo}/actions/workflows/{workflow}/dispatches}
 *       body {@code {"ref":"<dispatchRef>","inputs":{"target_sha","source_ref","archive_seq","tag_name","requester","part_mib","run_id"}}}
 *       （2xx 成功；401/403 硬失败；404 workflow 不存在；422 参数/权限问题；5xx/网络=可重试软失败）。</li>
 *   <li><b>轮询 run</b>：{@code GET /repos/{owner}/{repo}/actions/runs/{runId}} → status/conclusion/display_title/html_url。</li>
 *   <li><b>查 release</b>：{@code GET /repos/{owner}/{repo}/releases/tags/{tag}} → id/tag_name/html_url/assets[{name,size,browser_download_url}]；
 *       404 → null（未就绪 → 继续等，直到超时/失败）。</li>
 *   <li><b>失败清理（best-effort）</b>：{@code DELETE /repos/{owner}/{repo}/releases/{id}}；
 *       {@code DELETE /repos/{owner}/{repo}/git/refs/tags/{tag}}。</li>
 * </ol>
 *
 * <p>认证：{@code Authorization: Bearer <token>}（token 可 null=匿名；仅公开仓）；token 绝不写日志。</p>
 */
final class ArchiveApi {
    private final String base;
    private final String owner;
    private final String repo;
    private final String token;
    private final String workflow;
    private final HttpClient client;

    ArchiveApi(String base, String owner, String repo, String token, String workflow) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.owner = owner;
        this.repo = repo;
        this.token = token;
        this.workflow = workflow == null || workflow.isBlank() ? ArchiveNaming.DEFAULT_WORKFLOW : workflow;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    /** Actions run 摘要。 */
    static final class RunInfo {
        long id;
        String status;
        String conclusion;
        String displayTitle;
        String name;
        String htmlUrl;
        String headBranch;

        boolean completed() {
            return "completed".equalsIgnoreCase(status) || (status == null && conclusion != null && !conclusion.isBlank());
        }

        boolean success() {
            return completed() && "success".equalsIgnoreCase(conclusion);
        }
    }

    /** Release 摘要。 */
    static final class ReleaseInfo {
        long id;
        String tagName;
        String htmlUrl;
        final List<Asset> assets = new ArrayList<>();
    }

    /** Release 附件。 */
    static final class Asset {
        String name;
        long size;
        String url;
    }

    private static final class Resp {
        final int status;
        final String body;

        Resp(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encPath(String s) {
        String[] parts = s.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(enc(p));
        }
        return sb.toString();
    }

    private HttpRequest.Builder builder(String url) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "SaveSync-Archive");
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b;
    }

    private Resp send(HttpRequest req, String what) throws ArchiveException {
        try {
            HttpResponse<String> r = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Resp(r.statusCode(), r.body() == null ? "" : r.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ArchiveTransientException("GitHub API " + what + " 被中断", ex);
        } catch (IOException | RuntimeException ex) {
            throw new ArchiveTransientException("GitHub API " + what + " 连接失败: "
                    + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 160), ex);
        }
    }

    private void hardOrTransient(int status, String what, String body) throws ArchiveException {
        if (status == 401 || status == 403) {
            throw new ArchiveException("GitHub 认证失败或无权限（" + what + "，HTTP " + status + "）");
        }
        if (status == 404) {
            throw new ArchiveException("GitHub 资源不存在（" + what + "，HTTP 404）");
        }
        if (status == 422) {
            throw new ArchiveException("GitHub 拒绝请求（" + what + "，HTTP 422）: "
                    + Log.truncate(Log.sanitize(body == null ? "" : body), 160));
        }
        throw new ArchiveTransientException("GitHub API 暂时失败（" + what + "，HTTP " + status + "）");
    }

    private static Object parseQuiet(String body) {
        try {
            return Json.parse(body == null ? "" : body);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String str(Map<?, ?> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static long lng(Map<?, ?> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private RunInfo parseRun(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return null;
        }
        RunInfo r = new RunInfo();
        r.id = lng(m, "id");
        r.status = str(m, "status");
        r.conclusion = str(m, "conclusion");
        r.displayTitle = str(m, "display_title");
        r.name = str(m, "name");
        r.htmlUrl = str(m, "html_url");
        r.headBranch = str(m, "head_branch");
        return r.id > 0 ? r : null;
    }

    private List<RunInfo> parseRuns(Object parsed) {
        List<RunInfo> out = new ArrayList<>();
        Object arr = null;
        if (parsed instanceof Map<?, ?> m) {
            arr = m.get("workflow_runs");
            if (arr == null) {
                arr = m.get("runs");
            }
        } else if (parsed instanceof List<?>) {
            arr = parsed;
        }
        if (arr instanceof List<?> list) {
            for (Object o : list) {
                RunInfo r = parseRun(o);
                if (r != null) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    private static boolean matchRun(RunInfo r, String runName, String tag) {
        if (r == null) {
            return false;
        }
        if (runName.equals(r.displayTitle) || runName.equals(r.name)) {
            return true;
        }
        // 容错：run-name 仅存于 display_title/name 且可能被 GitHub 截断后缀；要求以 "SaveSync Archive " 开头并含完整 tag。
        String d = r.displayTitle != null ? r.displayTitle : r.name;
        return d != null && d.startsWith(ArchiveNaming.RUN_NAME_PREFIX_SPACE) && d.endsWith(tag);
    }

    /**
     * 查找该 tag 已有的 workflow run（按 run-name/title）；无则 null。
     *
     * @param tag tag
     * @return 最新匹配 run 或 null
     * @throws ArchiveException 硬/软失败
     */
    RunInfo findRun(String tag) throws ArchiveException {
        String runName = ArchiveNaming.runName(tag);
        String[] urls = {
                base + "/repos/" + enc(owner) + "/" + enc(repo) + "/actions/workflows/" + encPath(workflow)
                        + "/runs?per_page=50",
                base + "/repos/" + enc(owner) + "/" + enc(repo) + "/actions/runs?event=workflow_dispatch&per_page=50"
        };
        // 注意：workflow 文件名可能由 --workflow 指定；这里由调用方以默认名查找，若自定义名不同，回退 actions/runs 也能找到。
        for (int i = 0; i < urls.length; i++) {
            Resp r;
            try {
                r = send(builder(urls[i]).GET().build(), "查找 run");
            } catch (ArchiveTransientException ex) {
                if (i == 0) {
                    continue;
                }
                throw ex;
            }
            if (r.status == 200) {
                RunInfo best = null;
                for (RunInfo ri : parseRuns(parseQuiet(r.body))) {
                    if (matchRun(ri, runName, tag) && (best == null || ri.id > best.id)) {
                        best = ri;
                    }
                }
                return best;
            }
            if (i == 0) {
                continue; // 主端点失败（404 等）→ 回退 actions/runs
            }
            hardOrTransient(r.status, "查找 run", r.body);
        }
        return null;
    }

    /**
     * 派发 workflow_dispatch。
     *
     * @param ref     dispatch ref（默认分支，如 main）
     * @param inputs  inputs（全部字符串值）
     * @throws ArchiveException 失败（401/403/404/422 硬；5xx/网络软）
     */
    void dispatch(String ref, Map<String, String> inputs) throws ArchiveException {
        String url = base + "/repos/" + enc(owner) + "/" + enc(repo) + "/actions/workflows/"
                + encPath(workflow) + "/dispatches";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ref", ref);
        body.put("inputs", new LinkedHashMap<>(inputs));
        String json;
        try {
            json = Json.stringify(body, false);
        } catch (RuntimeException ex) {
            throw new ArchiveException("构造 workflow_dispatch 请求失败: " + ex.getMessage(), ex);
        }
        Resp r = send(builder(url).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build(), "派发 workflow");
        if (r.status < 200 || r.status >= 300) {
            hardOrTransient(r.status, "派发 workflow " + workflow, r.body);
        }
    }

    /**
     * 查询 run 状态。
     *
     * @param runId run id
     * @return RunInfo；404 返回 null（调用方按等待处理）
     * @throws ArchiveException 硬/软失败
     */
    RunInfo getRun(long runId) throws ArchiveException {
        String url = base + "/repos/" + enc(owner) + "/" + enc(repo) + "/actions/runs/" + runId;
        Resp r = send(builder(url).GET().build(), "查询 run " + runId);
        if (r.status == 404) {
            return null;
        }
        if (r.status != 200) {
            hardOrTransient(r.status, "查询 run " + runId, r.body);
            return null;
        }
        return parseRun(parseQuiet(r.body));
    }

    /**
     * 按 tag 查 release；未就绪（404）返回 null。
     *
     * @param tag tag
     * @return ReleaseInfo 或 null
     * @throws ArchiveException 硬/软失败
     */
    ReleaseInfo getReleaseByTag(String tag) throws ArchiveException {
        String url = base + "/repos/" + enc(owner) + "/" + enc(repo) + "/releases/tags/" + encPath(tag);
        Resp r = send(builder(url).GET().build(), "查询 release");
        if (r.status == 404) {
            return null;
        }
        if (r.status != 200) {
            hardOrTransient(r.status, "查询 release " + tag, r.body);
            return null;
        }
        Object parsed = parseQuiet(r.body);
        if (!(parsed instanceof Map<?, ?> m)) {
            return null;
        }
        ReleaseInfo rel = new ReleaseInfo();
        rel.id = lng(m, "id");
        rel.tagName = str(m, "tag_name");
        rel.htmlUrl = str(m, "html_url");
        Object arr = m.get("assets");
        if (arr instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> am) {
                    Asset a = new Asset();
                    a.name = str(am, "name");
                    a.size = lng(am, "size");
                    a.url = str(am, "browser_download_url");
                    rel.assets.add(a);
                }
            }
        }
        return rel;
    }

    /**
     * 删除 release（best-effort；失败只记日志不抛）。
     *
     * @param id release id
     * @return 是否 2xx/404
     */
    boolean deleteRelease(long id) {
        if (id <= 0) {
            return false;
        }
        try {
            Resp r = send(builder(base + "/repos/" + enc(owner) + "/" + enc(repo) + "/releases/" + id).DELETE().build(),
                    "删除 release " + id);
            return (r.status >= 200 && r.status < 300) || r.status == 404;
        } catch (ArchiveException ex) {
            return false;
        }
    }

    /**
     * 删除 tag ref（best-effort；失败只记日志不抛）。
     *
     * @param tag tag
     * @return 是否 2xx/404
     */
    boolean deleteTagRef(String tag) {
        try {
            Resp r = send(builder(base + "/repos/" + enc(owner) + "/" + enc(repo) + "/git/refs/tags/" + encPath(tag)).DELETE().build(),
                    "删除 tag " + tag);
            return (r.status >= 200 && r.status < 300) || r.status == 404;
        } catch (ArchiveException ex) {
            return false;
        }
    }
}
