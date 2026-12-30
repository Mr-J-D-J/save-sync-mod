package dev.savesync.helper;

import dev.savesync.core.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分片推送进度日志（task-14）：每存档一个小 JSON，位于 {@code <save>/.git/savesync/push-journal.json}
 * （不污染工作区；只记 commit SHA/批次状态/字节，不存大内容、<b>不存 token/凭据</b>）。
 *
 * <p><b>用途</b>：helper 分片推送多批时，若中途超时/取消/失败/被中断，持久化“哪些批次已 PUSHED、哪些已
 * COMMITTED 未推、哪些未提交”；下次进入同一存档前模组据此提示“分片推送未完成”。已 PUSHED 的提交不会再被
 * 推送（resume 走正常 autoPush：{@code origin/main..HEAD} 只含未推提交；同 sha 重推是 no-op 也安全）。</p>
 *
 * <p><b>phase</b>：{@code ACTIVE|TIMED_OUT|INTERRUPTED|CANCEL_PENDING|CANCELLED|COMPLETED|FAILED}。
 * <b>batch.state</b>：{@code PENDING|COMMITTED|PUSHED|CANCELLED}。终态/未完成判定：
 * {@link Plan#isUnfinished()} = phase ∈ {ACTIVE, TIMED_OUT, INTERRUPTED, FAILED, CANCEL_PENDING}；
 * COMPLETED/CANCELLED 不再提示；CANCEL_PENDING 由模组优先按“继续取消”处理。</p>
 *
 * <p><b>写时机</b>：helper 实际开始同步（父进程退出 / --resume 启动）时新建或续用本文件并置 ACTIVE；
 * 每批 commit 后写 COMMITTED+sha；push 成功后写 PUSHED+pushedAtMs 并更新累计；超时/取消/失败/完成时写终态。
 * 文件由 helper 原子写（临时文件+ATOMIC_MOVE）；模组只读，或在无活跃 helper 时调用
 * {@link #markCancelled(Path, String)} / {@link #markResuming(Path)}（同样原子写）。成功后 journal 保留
 * COMPLETED（不删除），取消确认后保留 CANCELLED；下一次 fresh 同步会覆盖新计划。</p>
 *
 * <p><b>字节估算</b>：{@code plannedBytes = totalBytes} 为计划批次涉及的工作区文件字节总和（不精确等于 git
 * 对象大小）；{@code remainingBytes = max(0, plannedBytes - pushedBytes)}，供
 * {@link HelperTimeouts#resumePushSeconds(long)} / {@link HelperTimeouts#cancelSeconds(long)} 使用。
 * 未提交的剩余批次只按“计划字节”近似，不保证精确重建（见 HELPER-NOTES 限制）。</p>
 */
public final class PushJournal {
    /** 当前格式版本。 */
    public static final int VERSION = 1;
    /** journal 相对仓库路径。 */
    public static final String RELATIVE_PATH = ".git/savesync/push-journal.json";

    /** 阶段：正在执行（helper 活跃）。 */
    public static final String PHASE_ACTIVE = "ACTIVE";
    /** 阶段：总超时到达、未完成（可续推）。 */
    public static final String PHASE_TIMED_OUT = "TIMED_OUT";
    /** 阶段：被外部中断、未完成（可续推）。 */
    public static final String PHASE_INTERRUPTED = "INTERRUPTED";
    /** 阶段：已收到取消请求但尚未确认完成；下次需“继续取消”。 */
    public static final String PHASE_CANCEL_PENDING = "CANCEL_PENDING";
    /** 阶段：取消已完成（终态，不再提示未完成）。 */
    public static final String PHASE_CANCELLED = "CANCELLED";
    /** 阶段：全部推送完成（终态）。 */
    public static final String PHASE_COMPLETED = "COMPLETED";
    /** 阶段：以错误失败、未完成（可续推）。 */
    public static final String PHASE_FAILED = "FAILED";

    /** 所有 phase。 */
    public static final List<String> PHASES = List.of(PHASE_ACTIVE, PHASE_TIMED_OUT, PHASE_INTERRUPTED,
            PHASE_CANCEL_PENDING, PHASE_CANCELLED, PHASE_COMPLETED, PHASE_FAILED);
    /** “未完成/需要注意”的 phase 集合（含 CANCEL_PENDING；不含 COMPLETED/CANCELLED）。 */
    public static final Set<String> UNFINISHED_PHASES = Set.of(PHASE_ACTIVE, PHASE_TIMED_OUT, PHASE_INTERRUPTED,
            PHASE_FAILED, PHASE_CANCEL_PENDING);
    /** 终态 phase（不再提示未完成）。 */
    public static final Set<String> TERMINAL_PHASES = Set.of(PHASE_COMPLETED, PHASE_CANCELLED);

    /** 批次状态：已规划未提交（仅占位/被丢弃）。 */
    public static final String BATCH_PENDING = "PENDING";
    /** 批次状态：已创建本地 commit，尚未 push 成功。 */
    public static final String BATCH_COMMITTED = "COMMITTED";
    /** 批次状态：已成功 push 到远端。 */
    public static final String BATCH_PUSHED = "PUSHED";
    /** 批次状态：未推送、被取消标记。 */
    public static final String BATCH_CANCELLED = "CANCELLED";

    private PushJournal() {
    }

    /**
     * 默认 journal 文件：{@code <repo>/.git/savesync/push-journal.json}（绝对规范化）。
     *
     * @param repo 存档仓库根
     * @return journal 文件路径
     */
    public static Path defaultFile(Path repo) {
        return repo.toAbsolutePath().normalize().resolve(".git").resolve("savesync").resolve("push-journal.json");
    }

    /**
     * {@link #defaultFile(Path)} 的别名。
     *
     * @param repo 存档仓库根
     * @return journal 文件路径
     */
    public static Path fileFor(Path repo) {
        return defaultFile(repo);
    }

    /**
     * 单个批次的 journal 记录。
     *
     * @param index      批次序号（1-based）
     * @param sha        commit SHA（未提交/PENDING 时可为 null）
     * @param files      批内文件数
     * @param bytes      批内文件字节数
     * @param state      PENDING/COMMITTED/PUSHED/CANCELLED
     * @param pushedAtMs push 成功时刻（epoch ms；未推为 0）
     */
    public record Batch(int index, String sha, int files, long bytes, String state, long pushedAtMs) {
        /**
         * 是否已推送成功。
         *
         * @return PUSHED 返回 true
         */
        public boolean isPushed() {
            return BATCH_PUSHED.equals(state);
        }
    }

    /**
     * journal 快照（不可变）。
     *
     * @param version         格式版本（1）
     * @param repo            仓库规范化路径（正斜杠）
     * @param branch          同步分支
     * @param runId           本次运行 ID（UUID；resume 沿用旧 runId）
     * @param planId          计划 ID（= runId）
     * @param createdAt       首次创建时刻（epoch ms；resume 沿用）
     * @param updatedAt       最近更新时刻（epoch ms）
     * @param phase           阶段（PHASE_*）
     * @param plannedBatches  计划批次总数（含已推 + 未推）
     * @param plannedBytes    计划字节总数（= totalBytes；工作区文件字节和）
     * @param totalBytes      同 plannedBytes（兼容命名）
     * @param pushedBatches   已推送批次数
     * @param pushedBytes     已推送字节数
     * @param pendingBatches  未推批次数（= max(0, plannedBatches - pushedBatches)）
     * @param remainingBytes  未推字节数（= max(0, plannedBytes - pushedBytes)）
     * @param batches         批次列表（按 index 升序）
     * @param lastError       最近错误/原因摘要（可 null；已脱敏）
     */
    public record Plan(int version, String repo, String branch, String runId, String planId, long createdAt,
                       long updatedAt, String phase, int plannedBatches, long plannedBytes, long totalBytes,
                       int pushedBatches, long pushedBytes, int pendingBatches, long remainingBytes,
                       List<Batch> batches, String lastError) {
        /**
         * 构造时复制批次列表（不可变）。
         */
        public Plan {
            batches = batches == null ? List.of() : List.copyOf(batches);
        }

        /**
         * 是否“未完成/需要注意”（phase ∈ ACTIVE/TIMED_OUT/INTERRUPTED/FAILED/CANCEL_PENDING）。
         *
         * @return true 需要提示/续推/续取消
         */
        public boolean isUnfinished() {
            return UNFINISHED_PHASES.contains(phase);
        }

        /**
         * 是否在等待取消确认（phase=CANCEL_PENDING）。
         *
         * @return true 需“继续取消”
         */
        public boolean isCancelPending() {
            return PHASE_CANCEL_PENDING.equals(phase);
        }

        /**
         * 是否终态（COMPLETED/CANCELLED）。
         *
         * @return true 不再提示
         */
        public boolean isFinal() {
            return TERMINAL_PHASES.contains(phase);
        }

        /**
         * 是否成功完成。
         *
         * @return phase=COMPLETED
         */
        public boolean isCompleted() {
            return PHASE_COMPLETED.equals(phase);
        }
    }

    /**
     * 静态便捷：plan 是否为“未完成/需要注意”（null → false）。
     *
     * @param plan journal 快照（可 null）
     * @return phase ∈ {ACTIVE,TIMED_OUT,INTERRUPTED,FAILED,CANCEL_PENDING}
     */
    public static boolean isUnfinished(Plan plan) {
        return plan != null && plan.isUnfinished();
    }

    /**
     * 静态便捷：plan 是否在等待取消确认（null → false）。
     *
     * @param plan journal 快照（可 null）
     * @return phase=CANCEL_PENDING
     */
    public static boolean isCancelPending(Plan plan) {
        return plan != null && plan.isCancelPending();
    }

    /**
     * 读取 journal（缺失/损坏/非法 → null，不抛）。
     *
     * @param journalFile journal 文件路径（不是 repo）
     * @return Plan 或 null
     */
    public static Plan read(Path journalFile) {
        try {
            Map<String, Object> m = HelperIpc.readJsonMap(journalFile);
            if (m == null) {
                return null;
            }
            String phase = str(m.get("phase"));
            if (phase == null || !PHASES.contains(phase)) {
                return null;
            }
            List<Batch> batches = new ArrayList<>();
            Object rawBatches = m.get("batches");
            if (rawBatches instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> bm)) {
                        continue;
                    }
                    Map<String, Object> b = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : bm.entrySet()) {
                        b.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    String st = str(b.get("state"));
                    batches.add(new Batch((int) lng(b.get("index"), batches.size() + 1),
                            nullableStr(b.get("sha")), (int) lng(b.get("files"), 0), lng(b.get("bytes"), 0),
                            st == null ? BATCH_PENDING : st, lng(b.get("pushedAtMs"), 0L)));
                }
            }
            int plannedBatches = (int) lng(m.get("plannedBatches"), batches.size());
            long plannedBytes = lng(m.get("plannedBytes"), lng(m.get("totalBytes"), 0L));
            int pushedBatches = (int) lng(m.get("pushedBatches"), 0L);
            long pushedBytes = lng(m.get("pushedBytes"), 0L);
            return new Plan((int) lng(m.get("version"), VERSION), str(m.get("repo")), str(m.get("branch")),
                    str(m.get("runId")), str(m.get("planId")), lng(m.get("createdAt"), 0L),
                    lng(m.get("updatedAt"), 0L), phase, plannedBatches, plannedBytes,
                    lng(m.get("totalBytes"), plannedBytes), pushedBatches, pushedBytes,
                    (int) lng(m.get("pendingBatches"), Math.max(0, plannedBatches - pushedBatches)),
                    lng(m.get("remainingBytes"), Math.max(0L, plannedBytes - pushedBytes)), batches,
                    nullableStr(m.get("lastError")));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 按仓库读取默认 journal 文件。
     *
     * @param repo 仓库根
     * @return Plan 或 null
     */
    public static Plan readForRepo(Path repo) {
        return read(defaultFile(repo));
    }

    /**
     * 原子写 journal（自动建父目录；{@code updatedAt} 用 plan 中的值或调用方已设置；message 脱敏）。
     *
     * @param journalFile journal 文件路径
     * @param plan        计划
     * @throws IOException 写入失败
     */
    public static void write(Path journalFile, Plan plan) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", plan.version());
        m.put("repo", plan.repo());
        m.put("branch", plan.branch());
        m.put("runId", plan.runId());
        m.put("planId", plan.planId());
        m.put("createdAt", plan.createdAt());
        m.put("updatedAt", plan.updatedAt());
        m.put("phase", plan.phase());
        m.put("plannedBatches", plan.plannedBatches());
        m.put("plannedBytes", plan.plannedBytes());
        m.put("totalBytes", plan.totalBytes());
        m.put("pushedBatches", plan.pushedBatches());
        m.put("pushedBytes", plan.pushedBytes());
        m.put("pendingBatches", plan.pendingBatches());
        m.put("remainingBytes", plan.remainingBytes());
        List<Map<String, Object>> bs = new ArrayList<>();
        for (Batch b : plan.batches()) {
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("index", b.index());
            bm.put("sha", b.sha());
            bm.put("files", b.files());
            bm.put("bytes", b.bytes());
            bm.put("state", b.state());
            bm.put("pushedAtMs", b.pushedAtMs());
            bs.add(bm);
        }
        m.put("batches", bs);
        m.put("lastError", plan.lastError() == null ? null : Log.truncate(Log.sanitize(plan.lastError()), 500));
        HelperIpc.writeJsonAtomic(journalFile, m);
    }

    /**
     * 新建一个空计划（phase=ACTIVE，0 批）。
     *
     * @param repo   仓库根
     * @param branch 分支
     * @param runId  运行 ID（null → 自动 UUID）
     * @param nowMs  当前时刻（epoch ms）
     * @return Plan
     */
    public static Plan newPlan(Path repo, String branch, String runId, long nowMs) {
        String rid = runId == null || runId.isBlank() ? HelperIpc.newRequestId() : runId;
        return new Plan(VERSION, HelperIpc.normalizeRepoPath(repo), branch == null ? "main" : branch, rid, rid,
                nowMs, nowMs, PHASE_ACTIVE, 0, 0L, 0L, 0, 0L, 0, 0L, List.of(), null);
    }

    /**
     * 无活跃 helper 时由模组确认取消：phase→CANCELLED、未 PUSHED 批→CANCELLED、pending/remaining 归零；
     * 原子写。文件缺失/损坏/写失败返回 false（不抛）。
     *
     * @param journalFile journal 文件路径
     * @return 成功写回 true
     */
    public static boolean markCancelled(Path journalFile) {
        return markCancelled(journalFile, "用户取消推送（无活跃 helper，已确认取消）");
    }

    /**
     * 同 {@link #markCancelled(Path)}，带原因。
     *
     * @param journalFile journal 文件路径
     * @param reason      写入 lastError 的原因（脱敏截断；可 null）
     * @return 成功写回 true
     */
    public static boolean markCancelled(Path journalFile, String reason) {
        Plan p = read(journalFile);
        if (p == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        List<Batch> bs = new ArrayList<>();
        for (Batch b : p.batches()) {
            if (b.isPushed()) {
                bs.add(b);
            } else {
                bs.add(new Batch(b.index(), b.sha(), b.files(), b.bytes(), BATCH_CANCELLED, 0L));
            }
        }
        Plan out = new Plan(p.version(), p.repo(), p.branch(), p.runId(), p.planId(), p.createdAt(), now,
                PHASE_CANCELLED, p.plannedBatches(), p.plannedBytes(), p.totalBytes(), p.pushedBatches(),
                p.pushedBytes(), 0, 0L, bs, reason == null ? "已取消" : reason);
        try {
            write(journalFile, out);
            return true;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 把未完成 journal 标为 ACTIVE（resume 占位；原子写，保留 runId/批状态）。文件缺失/损坏返回 false。
     *
     * @param journalFile journal 文件路径
     * @return 成功写回 true
     */
    public static boolean markResuming(Path journalFile) {
        Plan p = read(journalFile);
        if (p == null) {
            return false;
        }
        Plan out = new Plan(p.version(), p.repo(), p.branch(), p.runId(), p.planId(), p.createdAt(),
                System.currentTimeMillis(), PHASE_ACTIVE, p.plannedBatches(), p.plannedBytes(), p.totalBytes(),
                p.pushedBatches(), p.pushedBytes(), p.pendingBatches(), p.remainingBytes(), p.batches(),
                p.lastError());
        try {
            write(journalFile, out);
            return true;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 辅助：从 Map 读字符串（null → null；非字符串用 String.valueOf）。
     */
    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String nullableStr(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static long lng(Object o, long dflt) {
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

    /**
     * 解析 JSON 文本（测试/工具用；不常用）。
     *
     * @param json JSON
     * @return Plan 或 null
     */
    static Plan parseForTest(String json) {
        try {
            Path tmp = Files.createTempFile("savesync-journal-", ".json");
            try {
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                return read(tmp);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ex) {
            return null;
        }
    }
}
