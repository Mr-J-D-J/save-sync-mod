package dev.savesync.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SaveSync 同步核心对模组的唯一公开入口（CONTRACT §3.4）。纯 Java、无 Minecraft 依赖。
 *
 * <p><b>一个受管存档一个实例</b>；所有操作阻塞同步，模组必须在后台线程调用（{@link #status()} 也建议后台）。
 * 构造不联网、不写文件、不校验文件系统。</p>
 *
 * <p><b>安全默认</b>：</p>
 * <ul>
 *   <li>每次 mutating 调用（{@link #startSync}、{@link #autoPush}、{@link #pushPending}、
 *       {@link #initManagedSave}）均按固定顺序做卫兵：closed → 每存档 tryLock（BUSY）→ 仓库存在 →
 *       重新读取实际 fetch/push URL 过 {@link RemotePolicy} → worldActive → session.lock 探测
 *       （startSync 立即探测；其余在 {@code lockWaitMillis} 内每 200ms 轮询）。卫兵失败不做任何写入
 *       （session.lock 探测可能创建 0 字节占位文件除外）；</li>
 *   <li>{@link #startSync(SyncOptions)} 在 {@code UP_TO_DATE_DIRTY}/{@code BEHIND_DIRTY} 默认（ASK）
 *       返回 {@link SyncOutcome#NEEDS_CONFIRM} 且<b>零改动</b>；只有显式 {@link DirtyDecision#FORCE_MERGE}
 *       或 {@link DirtyDecision#OVERWRITE_LOCAL} 才可能改动/丢弃本地改动；{@code AHEAD}/{@code DIVERGED}/
 *       {@code HISTORY_MATCH（默认）} 永不自动 reset；</li>
 *   <li>{@link #autoPush()} 先补推遗留提交，再做受管排除/分片/分批 commit+push；push 失败保留本地 commit
 *       并返回 {@code success=false, pendingRemaining>0}；不 fetch、不 force push；</li>
 *   <li>{@link #initManagedSave()} 只处理已有 {@code .git} 且受管可写的仓：UNBORN 建基线并推送；
 *       已有 HEAD 只做排除/误跟踪卫生，不自动 commit/push；无 {@code .git} 一律 {@code NOT_A_REPOSITORY}
 *       （绝不替用户 git init）；</li>
 *   <li>token 只经 {@link SyncConfig#tokenSupplier} 在构造联网 git 子进程环境时读取，不缓存、不落盘、
 *       不进 argv/.git/config/日志/返回值。</li>
 * </ul>
 *
 * <p><b>扩展：</b>{@link #status(boolean)} 在 {@code fetch=true} 时先 {@code fetch --prune}（仅更新 remote refs），
 * 再做只读评估；不写工作区/真实 index/HEAD、不 restore、不写 exclude/untrack/commit。供模组
 * {@code /savesync status} 查看相对远端的最新状态（CONTRACT §3.4 的 {@code status()} 仍是纯本地只读）。</p>
 */
public final class SyncService {
    /** 同步配置。 */
    private final SyncConfig config;

    /** Git 客户端（与 service 同生命周期；取消信号共享）。 */
    private final GitClient git;

    /** 远程策略（allowlist / 禁写 / allowPublicRemoteSync）。 */
    private final RemotePolicy policy;

    /** 受管排除管理器。 */
    private final ManagedExcludes excludes;

    /** 大文件分片器。 */
    private final LargeFileChunker chunker;

    /** 状态判定/动作引擎。 */
    private final SyncEngine engine;

    /** 分批提交推送器。 */
    private final PushBatcher batcher;

    /** 取消信号（close() 时置位并中断执行线程）。 */
    private final GitClient.CancelToken cancelToken = new GitClient.CancelToken();

    /** 当前存档所在世界是否已被模组标记为打开。 */
    private volatile boolean worldActive = false;

    /** 服务是否已关闭。 */
    private volatile boolean closed = false;

    /**
     * 构造同步服务：只保存配置，不联网、不写文件、不校验文件系统。
     *
     * @param config 同步配置（非 null）
     * @throws IllegalArgumentException config 为 null 时
     */
    public SyncService(SyncConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config 不能为 null");
        }
        this.config = config;
        this.policy = new RemotePolicy(config.allowedRemotes, config.pushBlockedRemotes, config.allowPublicRemoteSync);
        this.git = new GitClient(config);
        this.git.setCancelToken(cancelToken);
        this.excludes = new ManagedExcludes(config.repo, git, config.extraExcludeRules);
        this.chunker = new LargeFileChunker(config, git, excludes);
        this.engine = new SyncEngine(git, chunker, config.branch);
        this.batcher = new PushBatcher(config, git, chunker, excludes);
    }

    /**
     * 返回本服务的配置。
     *
     * @return SyncConfig
     */
    public SyncConfig config() {
        return config;
    }

    /**
     * 返回本服务对应的存档根目录（绝对规范路径）。
     *
     * @return 存档根目录
     */
    public Path repo() {
        return config.repo;
    }

    /**
     * 设置“该存档所在世界当前是否打开”。模组在进入世界前/退出后调用。
     *
     * <p>为 true 时所有 mutating 方法（startSync/autoPush/pushPending/initManagedSave）立即拒绝且不做任何写操作；
     * 默认 false。</p>
     *
     * @param active 是否打开
     */
    public void setWorldActive(boolean active) {
        this.worldActive = active;
    }

    /**
     * 当前是否被标记为世界打开。
     *
     * @return worldActive
     */
    public boolean isWorldActive() {
        return worldActive;
    }

    /**
     * 关闭/取消服务：置 closed、置取消信号并中断正在执行的线程；之后调用立即返回 ERROR/SHUTDOWN
     * （或抛 {@code SyncException(SHUTDOWN)}）。幂等；不等待长操作（≤2s 尽力而为）。
     */
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelToken.cancel();
    }

    /**
     * 服务是否已关闭。
     *
     * @return closed
     */
    public boolean isClosed() {
        return closed;
    }

    /**
     * 取消<b>当前正在执行</b>的同步调用（startSync/autoPush/pushPending/initManagedSave 之一），
     * 但<b>不</b>永久关闭服务：置位本次调用的取消标志并中断执行线程，{@link GitClient} 会尽快
     * {@code destroyForcibly()} 当前 git 子进程并抛出 {@link SyncErrorCode#CANCELLED}。
     *
     * <p>语义：</p>
     * <ul>
     *   <li>有正在执行的 mutating 操作 → 返回 {@code true}；空闲（或仅 {@code status()} 在跑）→ 返回
     *       {@code false}，且不改变任何状态；</li>
     *   <li>一次取消只影响当前这一个调用；该调用结束后（无论正常收尾还是被取消）服务仍可继续重试/新调用，
     *       同一线程（如单线程 worker）重试时不会残留中断标记；</li>
     *   <li>被取消调用的结果码为 {@link SyncErrorCode#CANCELLED}（startSync 可能为 ERROR/CANCELLED 或
     *       AHEAD_PENDING/CANCELLED；autoPush 为 success=false；pushPending 抛 SyncException；init 为
     *       success=false）；已完成的本地提交/工作区改动按原有“失败保留”语义保留，可随后重试补推；</li>
     *   <li>取消后原调用可能仍在收尾并持有每存档锁，立刻重试可能得到 BUSY，稍候再试即可。</li>
     * </ul>
     *
     * <p>适用于门禁/启动同步超时（例如 20s）时由 UI/后台线程调用；与 {@link #close()} 的区别是
     * {@code close()} 会使服务永久不可再用（后续调用 SHUTDOWN），而本方法只取消当前调用。</p>
     *
     * @return 确实取消了一个正在执行的调用返回 true；当前无运行中操作返回 false
     */
    public boolean cancelRunning() {
        return cancelToken.cancelRunning();
    }

    // ==================================================================
    // 只读状态
    // ==================================================================

    /**
     * 纯本地只读状态探测：不联网、不改文件、不拿写锁（可随时调用；大存档计算 tree 可能数秒，建议后台）。
     *
     * @return 状态快照
     */
    public SyncStatus status() {
        return status(false);
    }

    /**
     * 只读状态探测；{@code fetch=true} 时先 {@code fetch --prune origin <branch>} 再评估
     * （仅更新 remote refs；不写工作区/真实 index/HEAD、不 restore、不写 exclude/untrack/commit）。
     *
     * <p>fetch=true 时会短暂拿每存档 tryLock（并发 mutating 时返回 BUSY 状态）；允许在世界打开时调用，
     * 因为 fetch 不改存档文件（仅更新 {@code .git/refs/remotes}）。</p>
     *
     * @param fetch 是否先 fetch
     * @return 状态快照（预期失败用 {@code state=ERROR + errorCode} 表达）
     */
    public SyncStatus status(boolean fetch) {
        boolean wa = worldActive;
        if (closed) {
            return errorStatus(SyncErrorCode.SHUTDOWN, "同步服务已关闭（SHUTDOWN）", false, false, wa);
        }
        if (!repoPresent()) {
            return errorStatus(SyncErrorCode.NOT_A_REPOSITORY, "目录不是 Git 仓库（无 .git）；未受管，仅展示", false, false, wa);
        }
        RemoteCheck rc;
        try {
            rc = checkRemote();
        } catch (GitError ex) {
            return errorStatus(ex.code == SyncErrorCode.GIT_NOT_FOUND ? SyncErrorCode.GIT_NOT_FOUND : SyncErrorCode.GIT_FAILED,
                    "读取 origin 远程地址失败: " + ex.getMessage(), false, false, wa);
        }
        if (!rc.managed) {
            return errorStatus(rc.errorCode, rc.message, false, rc.pushBlocked, wa);
        }
        if (fetch) {
            ReentrantLock lock = SaveLock.forRepo(config.repo);
            if (!lock.tryLock()) {
                return errorStatus(SyncErrorCode.BUSY, "该存档已有同步操作正在执行（BUSY），请稍后重试", true, false, wa);
            }
            try {
                Log.log("STATUS", "fetch origin " + config.branch + " ...");
                try {
                    git.runNetwork(List.of("fetch", "--prune", "origin", config.branch), config.fetchTimeoutSeconds);
                } catch (GitError ex) {
                    SyncErrorCode code = GitClient.classifyFetchError(ex);
                    return errorStatus(code, "fetch 失败（未修改本地工作区/HEAD）: "
                            + Log.truncate(Log.sanitize(ex.getMessage()), 1000), true, false, wa);
                }
            } finally {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        }
        try {
            if (!git.hasHead()) {
                return errorStatus(SyncErrorCode.UNBORN_HEAD,
                        "仓库尚无任何提交（UNBORN）；请先运行 initManagedSave() 建基线", true, false, wa);
            }
            List<String> trackedExcluded = excludes.findTrackedExcluded(chunker.manifestPaths());
            SyncEngine.Snapshot snap = engine.evaluate(trackedExcluded);
            boolean locked = SaveLock.isLockedReadOnly(config.repo);
            return new SyncStatus(snap.state, snap.errorCode, snap.message, true, false, snap.dirty, snap.largeDirty,
                    snap.localHead, snap.remoteHead, snap.headTree, snap.worktreeTree, snap.behind, snap.ahead,
                    snap.matchesHistory, wa, locked);
        } catch (GitError ex) {
            return errorStatus(ex.code == SyncErrorCode.NONE ? SyncErrorCode.GIT_FAILED : ex.code,
                    "状态判定失败: " + ex.getMessage(), true, false, wa);
        } catch (RuntimeException ex) {
            return errorStatus(SyncErrorCode.IO_ERROR, "状态判定异常: " + ex.getClass().getSimpleName()
                    + ": " + Log.sanitize(ex.getMessage()), true, false, wa);
        }
    }

    // ==================================================================
    // startSync
    // ==================================================================

    /**
     * 启动同步（CONTRACT §3.4 / §4.3）：卫兵 → 确保 info/exclude → fetch → 还原缺失大文件 → 计算状态 →
     * 按 {@code options} 的决策执行对应动作。阻塞；必须后台线程调用。
     *
     * <p>预期失败用返回值表达（{@code outcome=ERROR/REFUSED_* / BLOCKED_* / BUSY / ...} + errorCode），不抛异常。
     * {@code state} 是动作前判定状态；动作后的最新状态请再调用 {@link #status()}。</p>
     *
     * @param options 选项；null 等价于 {@link SyncOptions#DEFAULT}
     * @return 结果（含 outcome/errorCode/message/warnings/enterWorldAllowed/stash 信息/pendingCommits）
     */
    public SyncResult startSync(SyncOptions options) {
        long started = System.nanoTime();
        SyncOptions opt = options == null ? SyncOptions.DEFAULT : options;
        List<String> warnings = new ArrayList<>(config.configWarnings);
        ReentrantLock lock = null;
        try {
            ReentrantLock[] holder = new ReentrantLock[1];
            GuardFailure gf = guard(false, holder);
            lock = holder[0];
            if (gf != null) {
                return startFailure(gf.outcome, gf.errorCode, gf.message, gf.managed, gf.pushBlocked, started, warnings);
            }
            cancelToken.begin();
            try {
                return doStartSync(opt, warnings, started);
            } catch (GitError ex) {
                SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.GIT_FAILED : ex.code;
                Log.log("ERROR", "startSync 异常 code=" + code + ": " + ex.getMessage());
                return startFailure(SyncOutcome.ERROR, code, "启动同步失败: " + ex.getMessage(), true, false, started, warnings);
            } catch (RuntimeException ex) {
                Log.log("ERROR", "startSync 未预期异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                return startFailure(SyncOutcome.ERROR, SyncErrorCode.UNKNOWN, "启动同步出现未预期异常: "
                        + ex.getClass().getSimpleName() + ": " + Log.sanitize(ex.getMessage()), true, false, started, warnings);
            } finally {
                cancelToken.end();
            }
        } finally {
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * startSync 业务实现（已持锁、已过卫兵）。
     *
     * @param opt      选项
     * @param warnings 警告收集
     * @param started  nanoTime 起点
     * @return 结果
     */
    private SyncResult doStartSync(SyncOptions opt, List<String> warnings, long started) {
        // 0) 确保 .git/info/exclude 受管块（本地 git 元数据；不写 .gitignore、不碰工作区/index）。
        try {
            excludes.ensureInfoExclude(chunker.manifestPaths());
        } catch (GitError ex) {
            return startFailure(SyncOutcome.ERROR, ex.code == SyncErrorCode.NONE ? SyncErrorCode.EXCLUDES_FAILED : ex.code,
                    "写入 .git/info/exclude 受管排除块失败: " + ex.getMessage(), true, false, started, warnings);
        }

        // 1) fetch --prune origin <branch>（网络、非交互）。
        Log.log("STARTUP", "fetch origin " + config.branch + " ...");
        try {
            git.runNetwork(List.of("fetch", "--prune", "origin", config.branch), config.fetchTimeoutSeconds);
        } catch (GitError ex) {
            SyncErrorCode code = GitClient.classifyFetchError(ex);
            warnings.addAll(chunker.drainWarnings());
            return startFailure(SyncOutcome.ERROR, code,
                    "fetch 失败（未修改本地 HEAD/工作区，可重试）: " + Log.truncate(Log.sanitize(ex.getMessage()), 1200),
                    true, false, started, warnings);
        }
        warnings.addAll(chunker.drainWarnings());

        // 2) restoreLargeFiles(false)：只补缺失大文件；已被排除的 manifest（如历史 voxy）绝不还原。
        try {
            chunker.restoreLargeFiles(false);
        } catch (GitError ex) {
            SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.RESTORE_FAILED : ex.code;
            warnings.addAll(chunker.drainWarnings());
            return startFailure(SyncOutcome.ERROR, code, "还原缺失大文件失败: " + ex.getMessage(), true, false, started, warnings);
        }
        warnings.addAll(chunker.drainWarnings());

        // 3) 只读列出“已跟踪但应排除”的路径（startSync 不改 index/HEAD；仅从临时 index 移除后算 worktreeTree）。
        List<String> trackedExcluded;
        try {
            trackedExcluded = excludes.findTrackedExcluded(chunker.manifestPaths());
        } catch (GitError ex) {
            return startFailure(SyncOutcome.ERROR, ex.code == SyncErrorCode.NONE ? SyncErrorCode.EXCLUDES_FAILED : ex.code,
                    "检查已跟踪排除路径失败: " + ex.getMessage(), true, false, started, warnings);
        }
        if (!trackedExcluded.isEmpty()) {
            warnings.add("检测到已跟踪但应排除的路径 " + trackedExcluded.size()
                    + " 个（startSync 不改 index；autoPush/init 会安全 untrack 并提交删除，工作区文件保留）: "
                    + ManagedExcludes.sample(trackedExcluded));
        }

        // 4) 计算状态（只读）。
        SyncEngine.Snapshot snap = engine.evaluate(trackedExcluded);
        Log.log("STARTUP", "branch=" + config.branch + " state=" + snap.state + " local=" + shortSha(snap.localHead)
                + " remote=" + shortSha(snap.remoteHead) + " dirty=" + snap.dirty + " behind=" + snap.behind
                + " ahead=" + snap.ahead + " matchesHistory=" + snap.matchesHistory + " largeDirty=" + snap.largeDirty.size());
        if (snap.state == SyncState.ERROR) {
            return startFailure(SyncOutcome.ERROR, snap.errorCode, snap.message, true, false, started, warnings);
        }

        DirtyDecision effective = opt.effectiveDecision(snap.state);
        switch (snap.state) {
            case UP_TO_DATE_CLEAN:
                return build(snap, SyncOutcome.NO_OP, SyncErrorCode.NONE,
                        "已是最新且工作区干净，无需更新", warnings, started, false, null, safePendingCount());

            case UP_TO_DATE_DIRTY:
                switch (effective) {
                    case KEEP_LOCAL:
                        warnings.add("按 KEEP_LOCAL 保留本地未提交改动；未做任何修改，允许进入世界，退出时 autoPush 会提交推送");
                        return build(snap, SyncOutcome.KEPT_LOCAL, SyncErrorCode.NONE,
                                "保留本地未提交改动（未覆盖、未提交）；可进入世界，退出后会提交推送", warnings,
                                started, false, null, safePendingCount());
                    case FORCE_MERGE:
                        warnings.add("本地与远端同一提交，没有可合并的远端差异；FORCE_MERGE 降级为保留本地（未做任何修改）");
                        return build(snap, SyncOutcome.KEPT_LOCAL, SyncErrorCode.NONE,
                                "本地与远端同一提交，无可合并差异；保留本地未提交改动，未做任何修改", warnings,
                                started, false, null, safePendingCount());
                    case OVERWRITE_LOCAL:
                        return doOverwrite(snap, warnings, started);
                    case ASK:
                    default:
                        return build(snap, SyncOutcome.NEEDS_CONFIRM, SyncErrorCode.NONE,
                                "本地与远端同一提交，但工作区有未提交改动；默认不覆盖。请选择：KEEP_LOCAL（保留本地进入）、"
                                        + "OVERWRITE_LOCAL（用远端覆盖，丢弃本地未提交改动，危险）或取消。", warnings,
                                started, false, null, 0);
                }

            case BEHIND_CLEAN:
                return doFastForward(snap, warnings, started);

            case BEHIND_DIRTY:
                switch (effective) {
                    case KEEP_LOCAL:
                        warnings.add("远端有更新，但按 KEEP_LOCAL 保留本地未提交改动且未拉取；直接进入后之后 push 可能被拒，"
                                + "建议退出后手动处理或使用 --merge/--overwrite");
                        return build(snap, SyncOutcome.KEPT_LOCAL, SyncErrorCode.NONE,
                                "保留本地改动，未拉取远端更新（远端有新提交；之后 push 可能被拒）", warnings, started,
                                false, null, safePendingCount());
                    case FORCE_MERGE:
                        return doForceMerge(snap, warnings, started);
                    case OVERWRITE_LOCAL:
                        return doOverwrite(snap, warnings, started);
                    case ASK:
                    default:
                        return build(snap, SyncOutcome.NEEDS_CONFIRM, SyncErrorCode.NONE,
                                "本地落后远端且有未提交改动；默认不覆盖。请选择：FORCE_MERGE（stash→reset→stash pop，"
                                        + "冲突时保留 stash）、OVERWRITE_LOCAL（丢弃本地未提交改动并对齐远端，危险）、"
                                        + "KEEP_LOCAL（保留本地不改动，之后 push 可能被拒）或取消。", warnings, started,
                                false, null, 0);
                }

            case HISTORY_MATCH:
                switch (effective) {
                    case FORCE_MERGE:
                        warnings.add("HISTORY_MATCH + 显式 FORCE_MERGE：按用户明确要求执行 stash→reset→stash pop（冲突将保留 stash）");
                        return doForceMerge(snap, warnings, started);
                    case OVERWRITE_LOCAL:
                        warnings.add("HISTORY_MATCH + 显式 OVERWRITE_LOCAL：将丢弃工作区（旧历史树）并重置到远端；旧树仍在本地历史中可找回");
                        return doOverwrite(snap, warnings, started);
                    case KEEP_LOCAL:
                        warnings.add("工作区恰好等于本地历史中某个旧提交的树，且本地落后远端；按 KEEP_LOCAL 未做任何修改");
                        return build(snap, SyncOutcome.KEPT_LOCAL, SyncErrorCode.NONE,
                                "工作区等于本地历史旧提交且本地落后远端；未自动修改。建议退出后使用 OVERWRITE_LOCAL 或手动处理",
                                warnings, started, false, null, safePendingCount());
                    case ASK:
                    default:
                        warnings.add("工作区恰好等于本地历史中某个旧提交的树，且本地落后远端；未自动修改（CASE OTHER）。"
                                + "直接进入后 push 可能被拒；建议退出后使用 /savesync pull --overwrite 或手动处理");
                        return build(snap, SyncOutcome.KEPT_LOCAL, SyncErrorCode.NONE,
                                "工作区等于本地历史旧提交且本地落后远端；已跳过并提示，未自动修改", warnings, started,
                                false, null, safePendingCount());
                }

            case AHEAD: {
                try {
                    int pushed = batcher.pushPendingCommits();
                    String msg = pushed > 0
                            ? "本地领先远端，已补推 " + pushed + " 个遗留提交（提交 SHA 不变，逐提交 fast-forward）"
                            : "本地领先远端，但当前未发现待补推提交（可能已被其他进程推送）";
                    if (snap.dirty) {
                        warnings.add("工作区仍有未提交改动；可在退出世界后 autoPush 提交推送");
                    }
                    warnings.addAll(chunker.drainWarnings());
                    return build(snap, SyncOutcome.AHEAD_PUSHED, SyncErrorCode.NONE, msg, warnings, started,
                            false, null, safePendingCount());
                } catch (SyncException ex) {
                    SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.PUSH_FAILED : ex.code;
                    int remaining = parsePending(ex.getMessage());
                    if (remaining <= 0) {
                        remaining = safePendingCount();
                    }
                    if (remaining <= 0) {
                        remaining = 1;
                    }
                    warnings.add("补推未完成；本地提交完整保留，可稍后重试 pushPending/autoPush");
                    String msg = "本地领先远端，但补推失败（" + code + "）：本地提交全部保留，可重试补推；退出世界后 autoPush 会再次尝试。\n原因："
                            + Log.truncate(Log.sanitize(ex.getMessage()), 1000);
                    return build(snap, SyncOutcome.AHEAD_PENDING, code, msg, warnings, started,
                            false, null, remaining);
                }
            }

            case DIVERGED:
                return build(snap, SyncOutcome.DIVERGED_REFUSED, SyncErrorCode.DIVERGED,
                        "本地与远端已分叉（各自有新提交）；禁止自动 reset/merge，未做任何修改。请在退出世界后手动 git 处理"
                                + "（或备份本地存档后重建），不要强推远端。", warnings, started, false, null, 0);

            case ERROR:
            default:
                return startFailure(SyncOutcome.ERROR, snap.errorCode, snap.message, true, false, started, warnings);
        }
    }

    /**
     * BEHIND_CLEAN → FAST_FORWARDED。
     *
     * @param snap     状态快照
     * @param warnings 警告
     * @param started  起点
     * @return 结果
     */
    private SyncResult doFastForward(SyncEngine.Snapshot snap, List<String> warnings, long started) {
        Log.log("ACTION", "BEHIND_CLEAN → FAST_FORWARDED（merge --ff-only + restoreLargeFiles(overwrite=true)）");
        try {
            engine.fastForward();
        } catch (GitError ex) {
            SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.GIT_FAILED : ex.code;
            warnings.addAll(chunker.drainWarnings());
            return build(snap, SyncOutcome.ERROR, code, "快进更新失败（已发生的改动如实保留）: " + ex.getMessage(),
                    warnings, started, false, null, safePendingCount());
        }
        warnings.addAll(chunker.drainWarnings());
        return build(snap, SyncOutcome.FAST_FORWARDED, SyncErrorCode.NONE,
                "已安全快进更新到 origin/" + config.branch + "（工作区干净；远端大文件已按新 manifest 覆盖还原）",
                warnings, started, false, null, safePendingCount());
    }

    /**
     * 显式 FORCE_MERGE → FORCE_MERGED / ERROR(STASH_CONFLICT 等)。
     *
     * @param snap     状态快照
     * @param warnings 警告
     * @param started  起点
     * @return 结果
     */
    private SyncResult doForceMerge(SyncEngine.Snapshot snap, List<String> warnings, long started) {
        String stashMessage = "save-sync-auto-stash-" + Log.utcStamp();
        SyncEngine.ForceMergeResult r = engine.forceMerge(stashMessage);
        if (!r.success) {
            if (r.errorCode == SyncErrorCode.STASH_CONFLICT) {
                warnings.add("stash pop 冲突：本地改动保留在 git stash（stash@{0}），未丢弃任何本地数据；请手动处理后再继续");
            }
            warnings.addAll(chunker.drainWarnings());
            return build(snap, SyncOutcome.ERROR, r.errorCode, r.message, warnings, started,
                    r.stashCreated, r.stashMessage, safePendingCount());
        }
        warnings.add("已按明确选择 FORCE_MERGE 执行 stash→reset→stash pop；本地修改已重新应用到最新远端基线");
        List<String> largeDirtyAfter = chunker.findDirtyLargeFiles();
        if (!largeDirtyAfter.isEmpty()) {
            warnings.add("本地大文件已保留（未与远端合并，共 " + largeDirtyAfter.size()
                    + " 个），将在退出时重新分片上传: " + ManagedExcludes.sample(largeDirtyAfter));
        }
        warnings.addAll(chunker.drainWarnings());
        return build(snap, SyncOutcome.FORCE_MERGED, SyncErrorCode.NONE,
                "强制合并完成：HEAD 已更新到 origin/" + config.branch + "，本地改动已通过 stash pop 重新应用；请检查工作区后继续",
                warnings, started, r.stashCreated, r.stashMessage, safePendingCount());
    }

    /**
     * 显式 OVERWRITE_LOCAL → OVERWRITTEN_LOCAL / ERROR。
     *
     * @param snap     状态快照
     * @param warnings 警告
     * @param started  起点
     * @return 结果
     */
    private SyncResult doOverwrite(SyncEngine.Snapshot snap, List<String> warnings, long started) {
        Log.log("ACTION", "OVERWRITE_LOCAL → 丢弃本地未提交改动并 reset 到 origin/" + config.branch);
        try {
            engine.overwriteLocal();
        } catch (GitError ex) {
            SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.GIT_FAILED : ex.code;
            warnings.addAll(chunker.drainWarnings());
            return build(snap, SyncOutcome.ERROR, code, "OVERWRITE_LOCAL 失败（已发生的改动如实保留）: " + ex.getMessage(),
                    warnings, started, false, null, safePendingCount());
        }
        warnings.add("已按明确选择 OVERWRITE_LOCAL 丢弃本地未提交改动并对齐 origin/" + config.branch
                + "（reset --hard + clean -fd + restoreLargeFiles(true)）");
        warnings.addAll(chunker.drainWarnings());
        return build(snap, SyncOutcome.OVERWRITTEN_LOCAL, SyncErrorCode.NONE,
                "已用远端覆盖本地：HEAD/工作区已对齐 origin/" + config.branch + "；本地未提交改动已丢弃",
                warnings, started, false, null, safePendingCount());
    }

    // ==================================================================
    // autoPush / pushPending
    // ==================================================================

    /**
     * 退出世界后的自动收尾（CONTRACT §3.4）：卫兵 → 补推遗留 → 受管排除/untrack → 分片 → 分批 commit+push。
     *
     * <p>阻塞；不 fetch；不 force push；预期失败以 {@link PushResult} 表达（不抛异常）。</p>
     *
     * @return 结果
     */
    public PushResult autoPush() {
        return autoPush(null);
    }

    /**
     * 带分批进度钩子的 {@link #autoPush()}（task-14 journal 用）：卫兵/锁/取消/结果语义完全相同；
     * 额外把“计划批次 / 每批 commit / 每批 push 成功”回调给 {@code progress}（钩子异常不影响同步）。
     *
     * @param progress 进度钩子（可 null）
     * @return 结果
     */
    public PushResult autoPush(PushProgress progress) {
        long started = System.nanoTime();
        List<String> warnings = new ArrayList<>(config.configWarnings);
        ReentrantLock lock = null;
        try {
            ReentrantLock[] holder = new ReentrantLock[1];
            GuardFailure gf = guard(true, holder);
            lock = holder[0];
            if (gf != null) {
                return new PushResult(false, false, 0, 0, 0, 0, 1, null, null, gf.errorCode, gf.message, warnings,
                        elapsedMs(started));
            }
            cancelToken.begin();
            try {
                return batcher.autoPush(progress);
            } catch (GitError ex) {
                SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.UNKNOWN : ex.code;
                Log.log("ERROR", "autoPush 异常 code=" + code + ": " + ex.getMessage());
                return new PushResult(false, false, 0, 0, 0, 0, 1, null, null, code,
                        "autoPush 失败: " + ex.getMessage(), warnings, elapsedMs(started));
            } catch (RuntimeException ex) {
                Log.log("ERROR", "autoPush 未预期异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                return new PushResult(false, false, 0, 0, 0, 0, 1, null, null, SyncErrorCode.UNKNOWN,
                        "autoPush 出现未预期异常: " + ex.getClass().getSimpleName() + ": " + Log.sanitize(ex.getMessage()),
                        warnings, elapsedMs(started));
            } finally {
                cancelToken.end();
            }
        } finally {
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 只补推遗留提交（逐提交 {@code <sha>:refs/heads/<branch>}；支持 {@code origin/<branch>} 尚不存在的
     * init 重试场景）。
     *
     * <p>阻塞；校验受管/禁写/worldActive=false/session.lock。失败抛 {@link SyncException}（错误码已分类，
     * 消息已脱敏）。</p>
     *
     * @return 本次成功推送的提交数
     * @throws SyncException 卫兵失败（code 对应）或 push 失败（PUSH_FAILED/NON_FAST_FORWARD/AUTH_FAILED/...）
     */
    public int pushPending() {
        ReentrantLock lock = null;
        try {
            ReentrantLock[] holder = new ReentrantLock[1];
            GuardFailure gf = guard(true, holder);
            lock = holder[0];
            if (gf != null) {
                throw new SyncException(gf.errorCode, gf.message);
            }
            cancelToken.begin();
            try {
                return batcher.pushPendingCommits();
            } catch (SyncException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new SyncException(SyncErrorCode.UNKNOWN, "pushPending 出现未预期异常: "
                        + ex.getClass().getSimpleName() + ": " + Log.sanitize(ex.getMessage()), ex);
            } finally {
                cancelToken.end();
            }
        } finally {
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    // ==================================================================
    // initManagedSave
    // ==================================================================

    /**
     * 显式初始化（CONTRACT §5.3）：仅处理已有 {@code .git} 且实际 fetch/push URL 受管可写的仓库。
     *
     * <ul>
     *   <li>无 {@code .git} → {@code success=false, errorCode=NOT_A_REPOSITORY}（绝不替用户 git init / 改 remote）；</li>
     *   <li>已有 HEAD → {@code alreadyInitialized=true}：写受管 {@code .gitignore}/{@code .git/info/exclude}
     *       块、untrack 已跟踪排除路径、{@code syncLargeFiles()}；<b>不自动 commit/push</b>；</li>
     *   <li>UNBORN（有 .git 无 HEAD）→ 受管排除/untrack → 分片 → 分批 commit + push 首批
     *       （{@code HEAD:refs/heads/<branch>}；首批失败保留本地 commit，之后 {@link #pushPending()} 可补推）。</li>
     * </ul>
     *
     * @return 结果（预期失败以 {@code success=false + errorCode} 表达，不抛异常）
     */
    public InitResult initManagedSave() {
        long started = System.nanoTime();
        List<String> warnings = new ArrayList<>(config.configWarnings);
        ReentrantLock lock = null;
        try {
            ReentrantLock[] holder = new ReentrantLock[1];
            GuardFailure gf = guard(true, holder);
            lock = holder[0];
            if (gf != null) {
                return initFailure(gf.errorCode, gf.message, warnings, started);
            }
            cancelToken.begin();
            try {
                boolean hasHead = git.hasHead();
                List<String> untracked = excludes.ensureManagedAndUntrack(chunker.manifestPaths());
                if (!untracked.isEmpty()) {
                    warnings.add("已从 index 移除 " + untracked.size()
                            + " 个受管排除路径（工作区文件保留）: " + ManagedExcludes.sample(untracked));
                }
                chunker.syncLargeFiles();
                warnings.addAll(chunker.drainWarnings());

                if (hasHead) {
                    int pending = Math.max(0, git.countPendingCommits(config.branch));
                    StringBuilder msg = new StringBuilder("已初始化（已有 HEAD）：已完成受管排除块与误跟踪清理；不自动 commit/push。");
                    if (!untracked.isEmpty()) {
                        msg.append(" 已 untrack ").append(untracked.size())
                                .append(" 个路径，请运行 /savesync push（autoPush）提交这些清理。");
                    }
                    if (pending > 0) {
                        msg.append(" 当前有 ").append(pending).append(" 个未推提交，可运行 pushPending/autoPush 补推。");
                    }
                    return new InitResult(true, true, 0, 0, pending, msg.toString(), warnings,
                            SyncErrorCode.NONE, elapsedMs(started));
                }

                PushResult pr = batcher.initialCommitAndPush();
                for (String w : pr.warnings) {
                    if (!warnings.contains(w)) {
                        warnings.add(w);
                    }
                }
                if (pr.success) {
                    return new InitResult(true, false, pr.commitsCreated, pr.batchesPushed, pr.pendingRemaining,
                            "初始化完成：新建 " + pr.commitsCreated + " 个提交并推送到 origin/" + config.branch + "。",
                            warnings, SyncErrorCode.NONE, elapsedMs(started));
                }
                return new InitResult(false, false, pr.commitsCreated, pr.batchesPushed, pr.pendingRemaining,
                        "初始化未完全成功：" + pr.message, warnings,
                        pr.errorCode == SyncErrorCode.NONE ? SyncErrorCode.PUSH_FAILED : pr.errorCode,
                        elapsedMs(started));
            } catch (GitError ex) {
                SyncErrorCode code = ex.code == SyncErrorCode.NONE ? SyncErrorCode.UNKNOWN : ex.code;
                Log.log("ERROR", "initManagedSave 异常 code=" + code + ": " + ex.getMessage());
                return initFailure(code, "initManagedSave 失败: " + ex.getMessage(), warnings, started);
            } catch (RuntimeException ex) {
                Log.log("ERROR", "initManagedSave 未预期异常: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                return initFailure(SyncErrorCode.UNKNOWN, "initManagedSave 出现未预期异常: "
                        + ex.getClass().getSimpleName() + ": " + Log.sanitize(ex.getMessage()), warnings, started);
            } finally {
                cancelToken.end();
            }
        } finally {
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    // ==================================================================
    // 卫兵 / 远程检查 / 结果构造
    // ==================================================================

    /**
     * 卫兵失败信息。
     */
    private static final class GuardFailure {
        /** 应返回的 outcome。 */
        final SyncOutcome outcome;
        /** 错误码。 */
        final SyncErrorCode errorCode;
        /** 中文消息（脱敏）。 */
        final String message;
        /** 是否受管。 */
        final boolean managed;
        /** 是否禁写。 */
        final boolean pushBlocked;

        /**
         * 构造。
         *
         * @param outcome     结果
         * @param errorCode   错误码
         * @param message     消息
         * @param managed     是否受管
         * @param pushBlocked 是否禁写
         */
        GuardFailure(SyncOutcome outcome, SyncErrorCode errorCode, String message, boolean managed, boolean pushBlocked) {
            this.outcome = outcome;
            this.errorCode = errorCode;
            this.message = message;
            this.managed = managed;
            this.pushBlocked = pushBlocked;
        }
    }

    /**
     * 远程检查结果。
     */
    private static final class RemoteCheck {
        /** 是否受管可写。 */
        final boolean managed;
        /** 是否命中公开/禁写。 */
        final boolean pushBlocked;
        /** 失败时的错误码。 */
        final SyncErrorCode errorCode;
        /** 失败时的消息。 */
        final String message;

        /**
         * 构造。
         *
         * @param managed     是否受管
         * @param pushBlocked 是否禁写
         * @param errorCode   错误码
         * @param message     消息
         */
        RemoteCheck(boolean managed, boolean pushBlocked, SyncErrorCode errorCode, String message) {
            this.managed = managed;
            this.pushBlocked = pushBlocked;
            this.errorCode = errorCode;
            this.message = message;
        }
    }

    /**
     * 创建卫兵失败对象。
     *
     * @param outcome     结果
     * @param code        错误码
     * @param message     消息
     * @param managed     是否受管
     * @param pushBlocked 是否禁写
     * @return GuardFailure
     */
    private static GuardFailure gf(SyncOutcome outcome, SyncErrorCode code, String message,
                                   boolean managed, boolean pushBlocked) {
        return new GuardFailure(outcome, code, message, managed, pushBlocked);
    }

    /**
     * 检查仓库目录与 .git 是否存在（不调用 git）。
     *
     * @return 存在返回 true
     */
    private boolean repoPresent() {
        try {
            return Files.isDirectory(config.repo) && Files.exists(config.repo.resolve(".git"));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 重新读取实际 fetch/push URL 并过 {@link RemotePolicy}（CONTRACT §3.4 第 4 步 / §2.3）。
     *
     * <p>判定：（1）fetch 或 push 缺失 → 不受管；（2）{@code classify(fetchFirst, pushFirst)}：
     * PUSH_BLOCKED → 禁写；REMOTE_NOT_ALLOWED → 不受管；（3）{@code config.remote != null} 时必须与实际
     * fetch URL 规范化相等；（4）其余 fetch/push URL 若命中禁写 → 禁写，若不在 allowlist → 不受管。</p>
     *
     * @return 检查结果
     * @throws GitError git 不可用/执行失败时
     */
    private RemoteCheck checkRemote() {
        List<String> fetchUrls = git.remoteUrls(false);
        List<String> pushUrls = git.remoteUrls(true);
        if (pushUrls.isEmpty()) {
            pushUrls = fetchUrls;
        }
        if (fetchUrls.isEmpty() || pushUrls.isEmpty()) {
            return new RemoteCheck(false, false, SyncErrorCode.NOT_MANAGED,
                    "origin 缺失或不可读；未受管，未执行任何同步");
        }
        String fetchFirst = fetchUrls.get(0);
        String pushFirst = pushUrls.get(0);
        SaveKind kind = policy.classify(fetchFirst, pushFirst);
        if (kind == SaveKind.PUSH_BLOCKED_PUBLIC_REPO) {
            return new RemoteCheck(false, true, SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO,
                    "目标属于公开/禁写仓库（known-public 或 pushBlocked）；拒绝一切同步/写入");
        }
        if (kind != SaveKind.MANAGED) {
            return new RemoteCheck(false, false, SyncErrorCode.NOT_MANAGED,
                    "实际 origin 不在 allowlist 或 push URL 不合法；未执行任何同步/写入");
        }
        if (config.remote != null && !RemotePolicy.sameRemote(config.remote, fetchFirst)) {
            return new RemoteCheck(false, false, SyncErrorCode.NOT_MANAGED,
                    "实际 fetch URL 与配置 remote 不一致；未执行任何同步/写入");
        }
        Set<String> all = new LinkedHashSet<>();
        all.addAll(fetchUrls);
        all.addAll(pushUrls);
        for (String url : all) {
            if (policy.isPushBlocked(url)) {
                return new RemoteCheck(false, true, SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO,
                        "origin 的某个 fetch/push URL 属于公开/禁写仓库（known-public 或 pushBlocked）；拒绝一切同步/写入");
            }
        }
        for (String url : all) {
            if (!policy.isAllowed(url)) {
                return new RemoteCheck(false, false, SyncErrorCode.NOT_MANAGED,
                        "origin 的某个 fetch/push URL 不在 allowlist；未执行任何同步/写入");
            }
        }
        return new RemoteCheck(true, false, SyncErrorCode.NONE, null);
    }

    /**
     * 执行 mutating 卫兵（固定顺序：closed → tryLock → 仓库/.git → 实际 remote/allowlist → worldActive →
     * session.lock 探测）。成功返回 null 并通过 {@code lockHolder[0]} 返回已持有的锁（调用方必须在 finally
     * 中 unlock）。
     *
     * @param waitSessionLock true=在 lockWaitMillis 内轮询等待；false=立即探测（startSync）
     * @param lockHolder      锁输出数组（长度 1）
     * @return 失败信息；通过返回 null
     */
    private GuardFailure guard(boolean waitSessionLock, ReentrantLock[] lockHolder) {
        if (closed) {
            return gf(SyncOutcome.ERROR, SyncErrorCode.SHUTDOWN, "同步服务已关闭（SHUTDOWN）", false, false);
        }
        ReentrantLock lock = SaveLock.forRepo(config.repo);
        if (!lock.tryLock()) {
            return gf(SyncOutcome.BUSY, SyncErrorCode.BUSY,
                    "该存档已有同步操作正在执行（BUSY）；未执行任何操作，请稍后重试", false, false);
        }
        lockHolder[0] = lock;
        if (!repoPresent()) {
            return gf(SyncOutcome.ERROR, SyncErrorCode.NOT_A_REPOSITORY,
                    "目录不是 Git 仓库（无 .git）；不会自动 git init。请先手动 clone/init 并配置 origin 后再试", false, false);
        }
        RemoteCheck rc;
        try {
            rc = checkRemote();
        } catch (GitError ex) {
            SyncErrorCode code = ex.code == SyncErrorCode.GIT_NOT_FOUND ? SyncErrorCode.GIT_NOT_FOUND : SyncErrorCode.GIT_FAILED;
            return gf(SyncOutcome.ERROR, code, "读取 origin 远程地址失败: " + ex.getMessage(), false, false);
        }
        if (!rc.managed) {
            if (rc.pushBlocked) {
                return gf(SyncOutcome.REFUSED_PUSH_BLOCKED, SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO,
                        rc.message, false, true);
            }
            return gf(SyncOutcome.REFUSED_NOT_MANAGED, SyncErrorCode.NOT_MANAGED, rc.message, false, false);
        }
        if (worldActive) {
            return gf(SyncOutcome.BLOCKED_WORLD_OPEN, SyncErrorCode.WORLD_OPEN,
                    "存档所在世界当前已打开（worldActive=true）；拒绝任何会修改存档的操作，请先退出世界", true, false);
        }
        boolean free = waitSessionLock
                ? SaveLock.waitExclusive(config.repo, config.lockWaitMillis)
                : SaveLock.probeExclusive(config.repo);
        if (!free) {
            return gf(SyncOutcome.BLOCKED_WORLD_OPEN, SyncErrorCode.SESSION_LOCK_HELD,
                    "session.lock 被占用或探测失败（世界可能仍处于打开状态）；请退出世界后重试", true, false);
        }
        return null;
    }

    /**
     * 构造 startSync 的错误结果（state=ERROR、enterWorldAllowed=false）。
     *
     * @param outcome     结果
     * @param code        错误码
     * @param message     消息
     * @param managed     是否受管
     * @param pushBlocked 是否禁写
     * @param started     起点
     * @param warnings    警告
     * @return SyncResult
     */
    private static SyncResult startFailure(SyncOutcome outcome, SyncErrorCode code, String message,
                                           boolean managed, boolean pushBlocked, long started, List<String> warnings) {
        return new SyncResult(SyncState.ERROR, outcome, code == null ? SyncErrorCode.UNKNOWN : code, message, warnings,
                managed, pushBlocked, false, List.of(), null, null, null, null, false, false, false,
                false, null, 0, false, elapsedMs(started));
    }

    /**
     * 按动作前快照构造 startSync 结果（enterWorldAllowed 由 outcome 推导）。
     *
     * @param snap         快照
     * @param outcome      结果
     * @param code         错误码
     * @param message      消息
     * @param warnings     警告
     * @param started      起点
     * @param stashCreated 是否创建 stash
     * @param stashMessage stash 消息
     * @param pending      未推提交数
     * @return SyncResult
     */
    private static SyncResult build(SyncEngine.Snapshot snap, SyncOutcome outcome, SyncErrorCode code, String message,
                                    List<String> warnings, long started, boolean stashCreated, String stashMessage,
                                    int pending) {
        return new SyncResult(snap.state, outcome, code == null ? SyncErrorCode.NONE : code, message, warnings,
                true, false, snap.dirty, snap.largeDirty, snap.localHead, snap.remoteHead, snap.headTree,
                snap.worktreeTree, snap.behind, snap.ahead, snap.matchesHistory, stashCreated, stashMessage,
                pending, outcome.allowsEnterWorld(), elapsedMs(started));
    }

    /**
     * 构造只读状态错误结果。
     *
     * @param code        错误码
     * @param message     消息
     * @param managed     是否受管
     * @param pushBlocked 是否禁写
     * @param worldActive 世界是否打开
     * @return SyncStatus
     */
    private static SyncStatus errorStatus(SyncErrorCode code, String message, boolean managed,
                                         boolean pushBlocked, boolean worldActive) {
        return new SyncStatus(SyncState.ERROR, code == null ? SyncErrorCode.UNKNOWN : code, message, managed,
                pushBlocked, false, List.of(), null, null, null, null, false, false, false, worldActive, false);
    }

    /**
     * 构造 init 失败结果。
     *
     * @param code     错误码
     * @param message  消息
     * @param warnings 警告
     * @param started  起点
     * @return InitResult
     */
    private static InitResult initFailure(SyncErrorCode code, String message, List<String> warnings, long started) {
        return new InitResult(false, false, 0, 0, 0, message, warnings,
                code == null ? SyncErrorCode.UNKNOWN : code, elapsedMs(started));
    }

    /**
     * 尽力统计当前未推提交数（只读；失败/未知返回 0）。
     *
     * @return 未推提交数（&gt;=0）
     */
    private int safePendingCount() {
        try {
            if (!git.hasHead()) {
                return 0;
            }
            int count = git.countPendingCommits(config.branch);
            return Math.max(0, count);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    /**
     * 从补推失败消息中解析“已成功 x/y”的剩余量（解析失败返回 -1）。
     *
     * @param message 消息
     * @return 剩余量或 -1
     */
    private static int parsePending(String message) {
        if (message == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("已成功\\s*(\\d+)\\s*/\\s*(\\d+)").matcher(message);
        if (m.find()) {
            try {
                return Math.max(1, Integer.parseInt(m.group(2)) - Integer.parseInt(m.group(1)));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * 取前 8 位短 SHA。
     *
     * @param sha SHA
     * @return 短 SHA 或 "(none)"
     */
    private static String shortSha(String sha) {
        if (sha == null) {
            return "(none)";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    /**
     * 计算耗时毫秒。
     *
     * @param startedNanos System.nanoTime() 起点
     * @return 毫秒
     */
    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }
}
