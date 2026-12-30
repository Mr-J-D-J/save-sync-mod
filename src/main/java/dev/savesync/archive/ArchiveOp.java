package dev.savesync.archive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单个存档的归档重开操作状态（{@code <gameDir>/config/savesync/archive/<repoKey>.op.json} 的内存视图，不可变）。
 *
 * <p>公开 getters 供模组门禁/界面使用（CONTRACT {@code docs/ARCHIVE-REOPEN.md §7}）：</p>
 * <ul>
 *   <li>{@link #repoPath()} / {@link #saveName()} / {@link #mode()}（{@code ARCHIVE}|{@code ADOPT}）/
 *       {@link #phase()} / {@link #seq()} / {@link #tagName()} / {@link #targetSha()} / {@link #runId()} /
 *       {@link #backupPath()} / {@link #failureReason()} / {@link #createdAtMs()} / {@link #updatedAtMs()}</li>
 *   <li>{@link #active()}：非终态（任何非 COMPLETED/FAILED/CANCELLED 的 phase，含 QUEUED）；
 *       {@link #completed()} / {@link #failed()} / {@link #cancelled()} / {@link #terminal()}</li>
 * </ul>
 *
 * <p>其余字段为 worker 内部续跑状态（可扩展；不影响模组只读）：{@code reservedSeq, branch, stagingRef,
 * remoteSeq, remoteMainSha, tmpPath, subStage, partMib, chunkBytes, chunkShas[], chunksPushed,
 * stagingFinalPushed, dispatchSent/dispatchAttempts/lastDispatchAtMs, githubRunId, releaseId, releaseUrl,
 * localSeqBefore, localHeadBefore, remoteMainBefore, tagUser, originUrl, owner, repo, workflow, message}。</p>
 *
 * <p>字段只含路径/名称/SHA/计数/状态/错误摘要——<b>永不含 token/凭据</b>。所有修改通过 {@link #with(String, Object)} /
 * {@link #with(Map)} 生成新实例，由 {@link ArchiveStore#write} 原子落盘。</p>
 */
public final class ArchiveOp {
    /** 模式：把本地快照归档到 Release 并用单提交 C 重开历史。 */
    public static final String MODE_ARCHIVE = "ARCHIVE";
    /** 模式：远端 seq 更新，用远端单提交覆盖本地（先备份旧存档）。 */
    public static final String MODE_ADOPT = "ADOPT";

    /** 阶段（非终态，按归档流程顺序）。 */
    public static final String PHASE_QUEUED = "QUEUED";
    /** 预检/构造 C。 */
    public static final String PHASE_PREPARING = "PREPARING";
    /** 分片上传 staging ref。 */
    public static final String PHASE_UPLOADING_CHUNKS = "UPLOADING_CHUNKS";
    /** 已派发 workflow，等待 run 出现。 */
    public static final String PHASE_DISPATCHED = "DISPATCHED";
    /** 已找到 run，等待 run 成功 + release 就绪。 */
    public static final String PHASE_WAITING_RELEASE = "WAITING_RELEASE";
    /** release 已确认（含分片附件）。 */
    public static final String PHASE_RELEASE_READY = "RELEASE_READY";
    /** 强制推送 C 到 main / 本地 reset。 */
    public static final String PHASE_FORCE_PUSHING = "FORCE_PUSHING";
    /** 校验本地 HEAD/seq/clean 后置 COMPLETED。 */
    public static final String PHASE_FINALIZING = "FINALIZING";
    /** 终态：成功。 */
    public static final String PHASE_COMPLETED = "COMPLETED";
    /** 终态：失败（明确失败原因；main 未改动或已如实记录）。 */
    public static final String PHASE_FAILED = "FAILED";
    /** 终态：已取消（仅预确认/未开始；确认后不可取消）。 */
    public static final String PHASE_CANCELLED = "CANCELLED";

    /** 所有阶段。 */
    public static final List<String> PHASES = List.of(PHASE_QUEUED, PHASE_PREPARING, PHASE_UPLOADING_CHUNKS,
            PHASE_DISPATCHED, PHASE_WAITING_RELEASE, PHASE_RELEASE_READY, PHASE_FORCE_PUSHING, PHASE_FINALIZING,
            PHASE_COMPLETED, PHASE_FAILED, PHASE_CANCELLED);
    /** 终态集合。 */
    public static final List<String> TERMINAL_PHASES = List.of(PHASE_COMPLETED, PHASE_FAILED, PHASE_CANCELLED);

    /** 底层字段（有序；不可变视图）。 */
    private final Map<String, Object> data;

    /**
     * 由 map 构造（包内/反序列化用）。
     *
     * @param map 字段表
     */
    public ArchiveOp(Map<String, Object> map) {
        this.data = Collections.unmodifiableMap(new LinkedHashMap<>(map == null ? Map.of() : map));
    }

    /**
     * 返回全部字段的不可变副本（调试/持久化/测试用）。
     *
     * @return 字段表
     */
    public Map<String, Object> toMap() {
        return data;
    }

    private String str(String key) {
        Object o = data.get(key);
        return o == null ? null : String.valueOf(o);
    }

    private long lng(String key) {
        Object o = data.get(key);
        if (o instanceof Number) {
            return ((Number) o).longValue();
        }
        if (o instanceof String) {
            try {
                return Long.parseLong(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private int integer(String key) {
        return (int) lng(key);
    }

    private boolean bool(String key) {
        Object o = data.get(key);
        if (o instanceof Boolean) {
            return (Boolean) o;
        }
        return o instanceof String && "true".equalsIgnoreCase(((String) o).trim());
    }

    /** 仓库路径（绝对规范化）。 */
    public String repoPath() {
        return str("repoPath");
    }

    /** 人读存档名（目录名）。 */
    public String saveName() {
        return str("saveName");
    }

    /** 模式：{@link #MODE_ARCHIVE} / {@link #MODE_ADOPT}。 */
    public String mode() {
        return str("mode");
    }

    /** 当前阶段（PHASE_*）。 */
    public String phase() {
        return str("phase");
    }

    /** 本次分配/远端的归档序号。 */
    public int seq() {
        return integer("seq");
    }

    /** 预留序号（max(root seq, 上次失败预留)；ARCHIVE）。 */
    public int reservedSeq() {
        return integer("reservedSeq");
    }

    /** GitHub Release tag（<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>）；发布前已确定。 */
    public String tagName() {
        return str("tagName");
    }

    /** 目标单提交 C 的 SHA（ARCHIVE）或远端 main sha（ADOPT）。 */
    public String targetSha() {
        return str("targetSha");
    }

    /** 本次运行 ID（UUID；staging ref 后缀、release/run 关联）。 */
    public String runId() {
        return str("runId");
    }

    /** 同步分支（默认 main）。 */
    public String branch() {
        return str("branch");
    }

    /** staging 临时 ref（{@code refs/savesync-archive/<runId>}）。 */
    public String stagingRef() {
        return str("stagingRef");
    }

    /** ADOPT：旧存档备份目录（绝对路径）。 */
    public String backupPath() {
        return str("backupPath");
    }

    /** ADOPT：克隆临时目录（绝对路径）。 */
    public String tmpPath() {
        return str("tmpPath");
    }

    /** ADOPT 子阶段（CLONING/CLONED/BACKED_UP/SWAPPED/VERIFYING）。 */
    public String subStage() {
        return str("subStage");
    }

    /** 失败原因（中文摘要；非 FAILED 可为 null）。 */
    public String failureReason() {
        return str("failureReason");
    }

    /** 进度/说明消息（可 null）。 */
    public String message() {
        return str("message");
    }

    /** 创建时刻（epoch ms）。 */
    public long createdAtMs() {
        return lng("createdAtMs");
    }

    /** 最近更新时刻（epoch ms）。 */
    public long updatedAtMs() {
        return lng("updatedAtMs");
    }

    /** ADOPT：预检得到的远端 seq。 */
    public int remoteSeq() {
        return integer("remoteSeq");
    }

    /** ADOPT：预检得到的远端 main SHA。 */
    public String remoteMainSha() {
        return str("remoteMainSha");
    }

    /** worker：规范化前的 tagUser（git user.name 清洗后；用于 commit 作者/run-name）。 */
    public String tagUser() {
        return str("tagUser");
    }

    /** worker：原始 git user.name（release notes 的 requester；可 null → 回退 tagUser）。 */
    public String requesterRaw() {
        return str("requesterRaw");
    }

    /** worker：origin URL（fetch）。 */
    public String originUrl() {
        return str("originUrl");
    }

    /** worker：解析/传入的 GitHub owner。 */
    public String owner() {
        return str("owner");
    }

    /** worker：解析/传入的 GitHub repo。 */
    public String repo() {
        return str("repo");
    }

    /** worker：GitHub Actions run 页面 URL（可 null/空）。 */
    public String runUrl() {
        return str("runUrl");
    }

    /** 归档参数：分片字节上限（workflow 的 part_mib 输入来源）。 */
    public int partMib() {
        return integer("partMib");
    }

    /** 归档参数：上传分片字节上限（staging 链每片未压缩字节上限）。 */
    public long chunkBytes() {
        return lng("chunkBytes");
    }

    /** 计划分片数（staging 提交链长度）。 */
    public int plannedChunks() {
        return integer("plannedChunks");
    }

    /** 已成功推送的分片数（0..plannedChunks）。 */
    public int chunksPushed() {
        return integer("chunksPushed");
    }

    /** 各分片提交 SHA（staging 链；确定性构建，供续跑比对/跳过）。 */
    public List<String> chunkShas() {
        Object o = data.get("chunkShas");
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> list) {
            for (Object x : list) {
                if (x != null) {
                    out.add(String.valueOf(x));
                }
            }
        }
        return out;
    }

    /** 是否已把 C 推到 staging ref。 */
    public boolean stagingFinalPushed() {
        return bool("stagingFinalPushed");
    }

    /** 是否已尝试过 workflow dispatch。 */
    public boolean dispatchSent() {
        return bool("dispatchSent");
    }

    /** dispatch 尝试次数。 */
    public int dispatchAttempts() {
        return integer("dispatchAttempts");
    }

    /** 上次 dispatch 尝试时刻（epoch ms）。 */
    public long lastDispatchAtMs() {
        return lng("lastDispatchAtMs");
    }

    /** GitHub Actions run id（数字；0=未知）。 */
    public long githubRunId() {
        return lng("githubRunId");
    }

    /** GitHub Release id（0=未知）。 */
    public long releaseId() {
        return lng("releaseId");
    }

    /** GitHub Release 页面 URL（可 null）。 */
    public String releaseUrl() {
        return str("releaseUrl");
    }

    /** 归档前本地 seq（ADOPT 备份命名/提示）。 */
    public int localSeqBefore() {
        return integer("localSeqBefore");
    }

    /** 是否处于非终态（QUEUED/PREPARING/UPLOADING_CHUNKS/DISPATCHED/WAITING_RELEASE/RELEASE_READY/FORCE_PUSHING/FINALIZING）。 */
    public boolean active() {
        String p = phase();
        return p != null && !TERMINAL_PHASES.contains(p);
    }

    /** 是否成功完成。 */
    public boolean completed() {
        return PHASE_COMPLETED.equals(phase());
    }

    /** 是否失败。 */
    public boolean failed() {
        return PHASE_FAILED.equals(phase());
    }

    /** 是否取消（仅预确认/未开始）。 */
    public boolean cancelled() {
        return PHASE_CANCELLED.equals(phase());
    }

    /** 是否终态（COMPLETED/FAILED/CANCELLED）。 */
    public boolean terminal() {
        return !active();
    }

    /**
     * 返回修改若干字段后的新操作（不修改本实例）。
     *
     * @param key   字段名
     * @param value 新值（null 表示删除）
     * @return 新 ArchiveOp
     */
    public ArchiveOp with(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>(data);
        if (value == null) {
            m.remove(key);
        } else {
            m.put(key, value);
        }
        return new ArchiveOp(m);
    }

    /**
     * 批量修改字段后的新操作。
     *
     * @param updates 字段更新（value=null 删除）
     * @return 新 ArchiveOp
     */
    public ArchiveOp with(Map<String, Object> updates) {
        Map<String, Object> m = new LinkedHashMap<>(data);
        if (updates != null) {
            for (Map.Entry<String, Object> e : updates.entrySet()) {
                if (e.getValue() == null) {
                    m.remove(e.getKey());
                } else {
                    m.put(e.getKey(), e.getValue());
                }
            }
        }
        return new ArchiveOp(m);
    }

    @Override
    public String toString() {
        return "ArchiveOp{mode=" + mode() + ", phase=" + phase() + ", save=" + saveName() + ", seq=" + seq()
                + ", target=" + (targetSha() == null ? "-" : targetSha().substring(0, Math.min(8, targetSha().length())))
                + ", runId=" + runId() + "}";
    }
}
