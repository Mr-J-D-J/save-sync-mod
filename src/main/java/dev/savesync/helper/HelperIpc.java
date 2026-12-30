package dev.savesync.helper;

import dev.savesync.core.Json;
import dev.savesync.core.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * helper 与模组之间的<b>本机文件 IPC 协议</b>（task-13）：不开放网络端口，只在
 * {@code <gameDir>/config/savesync/helpers/}（或 {@code --state-dir}）下读写三个原子更新 JSON 文件。
 *
 * <p><b>文件命名</b>：{@code key = repoKey(repo)}（见下）；{@code <key>.state.json}（helper 写：心跳/阶段/结果）、
 * {@code <key>.control.json}（模组写：取消请求）、{@code <key>.ack.json}（helper 写：取消回执）。</p>
 *
 * <p><b>repoKey 规范化（模组与 helper 必须调用本类的同一函数）</b>：{@code repo.toAbsolutePath().normalize()}
 * → 若路径可访问则 {@code toRealPath()}（解析符号链接/junction/短名；失败回退 normalize）→ 反斜杠转正斜杠
 * → Windows 上整体转小写（盘符/大小写不敏感）→ UTF-8 字节 SHA-256 → 前 16 位小写 hex。Linux/macOS 保留大小写。</p>
 *
 * <p><b>state.json 字段</b>（全部为稳定契约）：{@code helperPid}(number), {@code gamePid}(number),
 * {@code repoPath}(string，规范化后的路径), {@code repoName}(string), {@code phase}(string，见 PHASE_*),
 * {@code message}(string，已脱敏), {@code updatedAtMs}(number，epoch ms，心跳刷新), {@code startedAtMs}(number),
 * {@code final}(boolean，终态 true), {@code cancelRequested}(boolean), {@code helperStartInstantMs}(number，
 * 防 PID 复用，0=未知), {@code commitsCreated}/{@code batchesPlanned}/{@code batchesPushed}/{@code pendingPushed}/
 * {@code pendingRemaining}(number), {@code errorCode}(string，"NONE" 或枚举名), {@code localHead}/{@code remoteHead}
 * (string 或 null；40 位完整 SHA)。<b>不含 token/凭据/Authorization</b>。</p>
 *
 * <p><b>control.json</b>：{@code {requestId, action:"cancel", requestedAtMs}}（模组写；建议用
 * {@link #writeControl(Path, String, String)}）。<b>ack.json</b>：{@code {requestId, status, message, updatedAtMs}}，
 * status ∈ {@code CANCELLED|ALREADY_DONE|NOT_RUNNING|CANCEL_FAILED}。</p>
 *
 * <p><b>原子写</b>：写同目录临时文件（{@code <target>.tmp-<pid>-<nano>}）→ {@code Files.move}(REPLACE_EXISTING,
 * ATOMIC_MOVE)，失败重试/回退普通 REPLACE 移动。读容忍缺失/损坏（返回 null，不抛）。</p>
 *
 * <p><b>终态</b>：{@code DONE|NO_CHANGES|CANCELLED|FAILED}（{@code final=true}）；非终态：{@code WAITING_FOR_GAME_EXIT|
 * GAME_EXITED|SYNC_BEGIN|PUSHING}。心跳周期 {@link #HEARTBEAT_INTERVAL_MS}=2000ms；watcher 轮询
 * {@link #CONTROL_POLL_INTERVAL_MS}=300ms；心跳过期建议阈值 {@link #HEARTBEAT_STALE_MS}=10000ms（模组侧可保守：
 * helperPid 存活且非终态即视为后台同步中，即使心跳稍旧；pid 不存活/终态/无 state 则放行）。</p>
 */
public final class HelperIpc {
    /** state 文件名后缀。 */
    public static final String STATE_SUFFIX = ".state.json";
    /** control 文件名后缀。 */
    public static final String CONTROL_SUFFIX = ".control.json";
    /** ack 文件名后缀。 */
    public static final String ACK_SUFFIX = ".ack.json";

    /** 阶段：启动并等待游戏进程退出（心跳续写）。 */
    public static final String PHASE_WAITING_FOR_GAME_EXIT = "WAITING_FOR_GAME_EXIT";
    /** 阶段：已检测到游戏退出，准备同步。 */
    public static final String PHASE_GAME_EXITED = "GAME_EXITED";
    /** 阶段：同步开始（构建配置/准备）。 */
    public static final String PHASE_SYNC_BEGIN = "SYNC_BEGIN";
    /** 阶段：提交/推送进行中（autoPush 执行期间；取消请求会调用 cancelRunning）。 */
    public static final String PHASE_PUSHING = "PUSHING";
    /** 终态：已推送新提交/遗留提交（success=true 且有推送）。 */
    public static final String PHASE_DONE = "DONE";
    /** 终态：无需推送（success=true 且 noChanges/无新提交）。 */
    public static final String PHASE_NO_CHANGES = "NO_CHANGES";
    /** 终态：被取消（用户取消请求；已推批次/本地提交保留）。 */
    public static final String PHASE_CANCELLED = "CANCELLED";
    /** 终态：同步失败（非用户取消；本地提交/工作区保留）。 */
    public static final String PHASE_FAILED = "FAILED";

    /** 所有合法 phase。 */
    public static final List<String> PHASES = List.of(PHASE_WAITING_FOR_GAME_EXIT, PHASE_GAME_EXITED, PHASE_SYNC_BEGIN,
            PHASE_PUSHING, PHASE_DONE, PHASE_NO_CHANGES, PHASE_CANCELLED, PHASE_FAILED);
    /** 终态集合。 */
    public static final Set<String> FINAL_PHASES = Set.of(PHASE_DONE, PHASE_NO_CHANGES, PHASE_CANCELLED, PHASE_FAILED);

    /** control 动作：取消后台同步。 */
    public static final String ACTION_CANCEL = "cancel";
    /** ack：已取消（等待阶段取消，或运行中被中止；本地提交保留）。 */
    public static final String ACK_CANCELLED = "CANCELLED";
    /** ack：请求到达时同步已结束（成功/失败/已取消）；或运行中取消请求到达但 autoPush 已成功完成。 */
    public static final String ACK_ALREADY_DONE = "ALREADY_DONE";
    /** ack：没有可取消的运行中同步（如 action 非 cancel / 无会话）。 */
    public static final String ACK_NOT_RUNNING = "NOT_RUNNING";
    /** ack：取消了但 autoPush 以非取消错误失败（取消未能生效）；本地提交保留，可重试。 */
    public static final String ACK_CANCEL_FAILED = "CANCEL_FAILED";

    /** 心跳周期（毫秒）。 */
    public static final long HEARTBEAT_INTERVAL_MS = 2000L;
    /** control 文件轮询周期（毫秒）。 */
    public static final long CONTROL_POLL_INTERVAL_MS = 300L;
    /** 心跳过期建议阈值（毫秒；仅参考，最终存活以 helperPid/终态为准）。 */
    public static final long HEARTBEAT_STALE_MS = 10_000L;
    /**
     * control 请求的旧会话容差（毫秒；固定 0）：只有 {@code requestedAtMs >= 本次 helper 的 startedAtMs}
     * 的取消请求才被视为发给本次 helper 的有效请求；更早写入的 control（上一次会话残留，如取消后
     * 立即 --resume、或取消后马上新开 helper）一律忽略。模组总是在 helper 写出 state 之后才写 control，
     * 因此合法请求的 requestedAtMs 必然不小于 startedAtMs（同一台机器时钟）。
     */
    public static final long CONTROL_STALE_TOLERANCE_MS = 0L;

    private HelperIpc() {
    }

    // ------------------------------------------------------------------
    // 路径与 key
    // ------------------------------------------------------------------

    /**
     * 默认 helpers 目录：{@code <gameDir>/config/savesync/helpers}（绝对规范化路径；不创建目录）。
     *
     * @param gameDir 游戏实例目录
     * @return helpers 目录
     */
    public static Path helpersDir(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("config").resolve("savesync").resolve("helpers");
    }

    /**
     * 仓库路径规范化（用于 key 与 state.repoPath 展示）：绝对化 → normalize → 可访问则 realpath（失败回退）→ 正斜杠。
     *
     * @param repo 仓库路径
     * @return 规范化路径字符串
     */
    public static String normalizeRepoPath(Path repo) {
        if (repo == null) {
            throw new IllegalArgumentException("repo 不能为 null");
        }
        Path p = repo.toAbsolutePath().normalize();
        try {
            p = p.toRealPath();
        } catch (IOException | RuntimeException ignored) {
            // 路径不存在/不可访问时回退 normalize 结果。
        }
        return p.toString().replace('\\', '/');
    }

    /**
     * 计算仓库 key：规范化路径（Windows 小写）的 UTF-8 SHA-256 前 16 位小写 hex。
     *
     * <p><b>模组与 helper 必须都调用本方法</b>（同一 jar 的共享实现），不要各自手写拼接。</p>
     *
     * @param repo 存档仓库绝对路径（可未 realpath）
     * @return 16 位小写十六进制 key
     */
    public static String repoKey(Path repo) {
        String norm = normalizeRepoPath(repo);
        if (isWindows()) {
            norm = norm.toLowerCase(Locale.ROOT);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(norm.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception ex) {
            throw new IllegalStateException("JVM 不支持 SHA-256", ex);
        }
    }

    /**
     * 当前是否 Windows（key 小写规则）。
     *
     * @return Windows 返回 true
     */
    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** state 文件路径。 */
    public static Path stateFile(Path stateDir, String key) {
        return stateDir.toAbsolutePath().normalize().resolve(key + STATE_SUFFIX);
    }

    /** control 文件路径。 */
    public static Path controlFile(Path stateDir, String key) {
        return stateDir.toAbsolutePath().normalize().resolve(key + CONTROL_SUFFIX);
    }

    /** ack 文件路径。 */
    public static Path ackFile(Path stateDir, String key) {
        return stateDir.toAbsolutePath().normalize().resolve(key + ACK_SUFFIX);
    }

    /** 按仓库计算 state 文件路径。 */
    public static Path stateFileFor(Path stateDir, Path repo) {
        return stateFile(stateDir, repoKey(repo));
    }

    /** 按仓库计算 control 文件路径。 */
    public static Path controlFileFor(Path stateDir, Path repo) {
        return controlFile(stateDir, repoKey(repo));
    }

    /** 按仓库计算 ack 文件路径。 */
    public static Path ackFileFor(Path stateDir, Path repo) {
        return ackFile(stateDir, repoKey(repo));
    }

    /**
     * 生成新的取消请求 ID（UUID）。
     *
     * @return requestId
     */
    public static String newRequestId() {
        return UUID.randomUUID().toString();
    }

    // ------------------------------------------------------------------
    // 数据记录
    // ------------------------------------------------------------------

    /**
     * state.json 快照。
     *
     * @param helperPid            helper 进程 PID
     * @param gamePid              被监控的游戏进程 PID
     * @param repoPath             规范化后的仓库绝对路径（正斜杠）
     * @param repoName             仓库目录名
     * @param phase                阶段（PHASE_*）
     * @param message              中文摘要（已脱敏）
     * @param updatedAtMs          最近心跳/更新时刻（epoch ms）
     * @param startedAtMs          helper 启动时刻（epoch ms）
     * @param finalPhase           是否终态（JSON 键 {@code final}）
     * @param cancelRequested      是否收到过取消请求
     * @param helperStartInstantMs helper 进程启动时刻（epoch ms；0=未知；供模组防 PID 复用）
     * @param commitsCreated       本次新建提交数
     * @param batchesPlanned       计划批次数
     * @param batchesPushed        已推送新批次数
     * @param pendingPushed        已补推遗留提交数
     * @param pendingRemaining     结束时未推提交数
     * @param errorCode            错误码（"NONE" 或 SyncErrorCode 名）
     * @param localHead            结束后本地 HEAD（可 null）
     * @param remoteHead           结束后 origin/branch（可 null）
     */
    public record State(long helperPid, long gamePid, String repoPath, String repoName, String phase, String message,
                        long updatedAtMs, long startedAtMs, boolean finalPhase, boolean cancelRequested,
                        long helperStartInstantMs, int commitsCreated, int batchesPlanned, int batchesPushed,
                        int pendingPushed, int pendingRemaining, String errorCode, String localHead, String remoteHead) {
        /**
         * 是否为终态（{@code final} 为 true 或 phase 属于终态集合）。
         *
         * @return 终态返回 true
         */
        public boolean isFinal() {
            return finalPhase || FINAL_PHASES.contains(phase);
        }
    }

    /**
     * control.json 快照。
     *
     * @param requestId    请求 ID（模组生成，ack 按此匹配）
     * @param action       动作（当前仅 {@code cancel}）
     * @param requestedAtMs 请求写入时刻（epoch ms）
     */
    public record Control(String requestId, String action, long requestedAtMs) {
    }

    /**
     * ack.json 快照。
     *
     * @param requestId    对应 control 的 requestId
     * @param status       状态：CANCELLED/ALREADY_DONE/NOT_RUNNING/CANCEL_FAILED
     * @param message      中文说明（已脱敏）
     * @param updatedAtMs  回执写入时刻（epoch ms）
     */
    public record Ack(String requestId, String status, String message, long updatedAtMs) {
    }

    // ------------------------------------------------------------------
    // 读取（容忍缺失/损坏 → null）
    // ------------------------------------------------------------------

    /**
     * 读取 state.json（缺失/损坏返回 null，不抛）。
     *
     * @param stateDir state 目录
     * @param key      repoKey
     * @return State 或 null
     */
    public static State readState(Path stateDir, String key) {
        try {
            Map<String, Object> m = readJsonMap(stateFile(stateDir, key));
            return m == null ? null : stateFromMap(m);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 读取 control.json（缺失/损坏返回 null）。
     *
     * @param stateDir state 目录
     * @param key      repoKey
     * @return Control 或 null
     */
    public static Control readControl(Path stateDir, String key) {
        try {
            Map<String, Object> m = readJsonMap(controlFile(stateDir, key));
            if (m == null) {
                return null;
            }
            Object rid = m.get("requestId");
            Object action = m.get("action");
            if (!(rid instanceof String) || ((String) rid).isBlank() || !(action instanceof String)) {
                return null;
            }
            return new Control(((String) rid).trim(), ((String) action).trim(), asLong(m.get("requestedAtMs"), 0L));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 读取 ack.json（缺失/损坏返回 null）。
     *
     * @param stateDir state 目录
     * @param key      repoKey
     * @return Ack 或 null
     */
    public static Ack readAck(Path stateDir, String key) {
        try {
            Map<String, Object> m = readJsonMap(ackFile(stateDir, key));
            if (m == null) {
                return null;
            }
            Object rid = m.get("requestId");
            Object status = m.get("status");
            if (!(rid instanceof String) || ((String) rid).isBlank() || !(status instanceof String)) {
                return null;
            }
            return new Ack(((String) rid).trim(), ((String) status).trim(), asString(m.get("message")),
                    asLong(m.get("updatedAtMs"), 0L));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 写入（原子）
    // ------------------------------------------------------------------

    /**
     * 原子写 state.json（message 会脱敏/截断；不写 token）。
     *
     * @param stateDir state 目录（自动创建）
     * @param key      repoKey
     * @param state    状态
     * @throws IOException 写入失败
     */
    public static void writeState(Path stateDir, String key, State state) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("helperPid", state.helperPid());
        m.put("gamePid", state.gamePid());
        m.put("repoPath", state.repoPath());
        m.put("repoName", state.repoName());
        m.put("phase", state.phase());
        m.put("message", Log.truncate(Log.sanitize(state.message() == null ? "" : state.message()), 500));
        m.put("updatedAtMs", state.updatedAtMs());
        m.put("startedAtMs", state.startedAtMs());
        m.put("final", state.finalPhase());
        m.put("cancelRequested", state.cancelRequested());
        m.put("helperStartInstantMs", state.helperStartInstantMs());
        m.put("commitsCreated", state.commitsCreated());
        m.put("batchesPlanned", state.batchesPlanned());
        m.put("batchesPushed", state.batchesPushed());
        m.put("pendingPushed", state.pendingPushed());
        m.put("pendingRemaining", state.pendingRemaining());
        m.put("errorCode", state.errorCode() == null ? "NONE" : state.errorCode());
        m.put("localHead", state.localHead());
        m.put("remoteHead", state.remoteHead());
        writeJsonAtomic(stateFile(stateDir, key), m);
    }

    /**
     * 原子写 ack.json。
     *
     * @param stateDir state 目录（自动创建）
     * @param key      repoKey
     * @param ack      回执
     * @throws IOException 写入失败
     */
    public static void writeAck(Path stateDir, String key, Ack ack) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", ack.requestId());
        m.put("status", ack.status());
        m.put("message", Log.truncate(Log.sanitize(ack.message() == null ? "" : ack.message()), 500));
        m.put("updatedAtMs", ack.updatedAtMs());
        writeJsonAtomic(ackFile(stateDir, key), m);
    }

    /**
     * 原子写 control.json（模组侧调用；自动创建 stateDir）。
     *
     * @param stateDir  state 目录
     * @param key       repoKey
     * @param requestId 请求 ID（建议 {@link #newRequestId()}）
     * @return 写入的 Control
     * @throws IOException 写入失败
     */
    public static Control writeControl(Path stateDir, String key, String requestId) throws IOException {
        String rid = requestId == null || requestId.isBlank() ? newRequestId() : requestId.trim();
        long now = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", rid);
        m.put("action", ACTION_CANCEL);
        m.put("requestedAtMs", now);
        writeJsonAtomic(controlFile(stateDir, key), m);
        return new Control(rid, ACTION_CANCEL, now);
    }

    /**
     * 原子写普通 JSON 对象（同目录临时文件 + 原子移动，失败重试/回退 REPLACE）。
     *
     * @param target 目标文件
     * @param map    对象（String/Number/Boolean/null/Map/List）
     * @throws IOException 失败
     */
    public static void writeJsonAtomic(Path target, Map<String, Object> map) throws IOException {
        Path abs = target.toAbsolutePath().normalize();
        Path dir = abs.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        String json = Json.stringify(map, true) + "\n";
        Path tmp = dir.resolve(abs.getFileName().toString() + ".tmp-" + ProcessHandle.current().pid() + "-"
                + System.nanoTime());
        Files.writeString(tmp, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            IOException last = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                try {
                    Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    return;
                } catch (AtomicMoveNotSupportedException ex) {
                    last = ex;
                    break;
                } catch (IOException ex) {
                    last = ex;
                    try {
                        Thread.sleep(20L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException ex) {
                if (last != null) {
                    ex.addSuppressed(last);
                }
                throw ex;
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响主结果。
            }
        }
    }

    /**
     * 读取 JSON 对象（缺失/损坏返回 null）。
     *
     * @param file 文件
     * @return Map 或 null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> readJsonMap(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return null;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Object parsed = Json.parse(text);
            if (parsed instanceof Map) {
                return (Map<String, Object>) parsed;
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    private static State stateFromMap(Map<String, Object> m) {
        String phase = asString(m.get("phase"));
        if (phase == null || phase.isBlank()) {
            return null;
        }
        return new State(
                asLong(m.get("helperPid"), 0L),
                asLong(m.get("gamePid"), 0L),
                asString(m.get("repoPath")),
                asString(m.get("repoName")),
                phase,
                asString(m.get("message")),
                asLong(m.get("updatedAtMs"), 0L),
                asLong(m.get("startedAtMs"), 0L),
                asBool(m.get("final")),
                asBool(m.get("cancelRequested")),
                asLong(m.get("helperStartInstantMs"), 0L),
                (int) asLong(m.get("commitsCreated"), 0L),
                (int) asLong(m.get("batchesPlanned"), 0L),
                (int) asLong(m.get("batchesPushed"), 0L),
                (int) asLong(m.get("pendingPushed"), 0L),
                (int) asLong(m.get("pendingRemaining"), 0L),
                asString(m.get("errorCode")),
                asNullableString(m.get("localHead")),
                asNullableString(m.get("remoteHead")));
    }

    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String asNullableString(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static long asLong(Object o, long dflt) {
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        if (o instanceof String) {
            try {
                return Long.parseLong(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return dflt;
            }
        }
        return dflt;
    }

    private static boolean asBool(Object o) {
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        return o instanceof String && "true".equalsIgnoreCase(((String) o).trim());
    }
}
