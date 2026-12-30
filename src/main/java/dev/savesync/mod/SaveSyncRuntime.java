package dev.savesync.mod;

import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import dev.savesync.core.InitResult;
import dev.savesync.core.Log;
import dev.savesync.core.PushResult;
import dev.savesync.core.RemotePolicy;
import dev.savesync.core.SaveEntry;
import dev.savesync.core.SaveScanner;
import dev.savesync.core.SyncConfig;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncException;
import dev.savesync.core.SyncOptions;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncService;
import dev.savesync.core.SyncState;
import dev.savesync.core.SyncStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SaveSync 的运行时编排层（mod 侧核心，纯逻辑 + 文件日志；不直接依赖 Minecraft 类）。
 *
 * <p>职责：
 * <ul>
 *   <li><b>单 worker 串行执行</b>所有可能耗时的同步/扫描任务（daemon 线程 {@code savesync-worker}），
 *       绝不在渲染线程或服务器线程执行 Git/哈希；</li>
 *   <li>按存档路径缓存 {@link SyncService}（配置变化时重建并保留 worldActive 状态）；</li>
 *   <li>扫描 {@link ScanRoots} → core {@link SaveScanner} → {@link ScanSnapshot} 缓存；</li>
 *   <li>维护「当前打开世界对应的受管存档」与 worldActive 标志、离线跳过会话（跳过自动 push）；</li>
 *   <li>提供命令/界面使用的最小操作封装（pull / push / retry / init / status / scan）；</li>
 *   <li>退出时有限等待（shutdown hook 最多 20s），超时关闭 core 服务（保留本地提交，下次补推）。</li>
 * </ul>
 *
 * <p>线程约定：{@link #scanNow()}、pull/push/retry/init/status 的 {@code *Blocking} 方法只允许在 worker 线程调用
 * （通过 {@link #submit} 提交）；{@link #submit} 可在任意线程调用；feedback sink 可在任意线程被调用，客户端实现
 * 负责切回主线程。
 */
public final class SaveSyncRuntime {
    /** slf4j logger（游戏日志）。 */
    private static final Logger LOGGER = LoggerFactory.getLogger("SaveSync");
    /** 日志文件时间格式。 */
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 退出时等待自动 push 完成的上限（毫秒）。 */
    public static final long EXIT_WAIT_MILLIS = 20_000L;
    /** 关闭时等待 worker 终止的上限（毫秒）。 */
    private static final long SHUTDOWN_WAIT_MILLIS = 3_000L;

    /** 全局单例（由 mod 主类在构造时安装；仅测试可重置）。 */
    private static volatile SaveSyncRuntime instance;

    /**
     * 反馈级别。
     */
    public enum FeedbackKind {
        /** 普通信息。 */
        INFO,
        /** 成功。 */
        SUCCESS,
        /** 警告。 */
        WARN,
        /** 错误。 */
        ERROR
    }

    /**
     * 反馈接收器（聊天栏 / 日志 / UI）。实例可在任意线程被调用；客户端实现负责切回主线程。
     */
    public interface FeedbackSink {
        /** 空实现。 */
        FeedbackSink NONE = (kind, message) -> {
        };

        /**
         * 发送一条反馈。
         *
         * @param kind    级别
         * @param message 已脱敏的中文消息
         */
        void send(FeedbackKind kind, String message);
    }

    /** 每个受管存档缓存的服务与创建时的配置快照。 */
    private record ManagedService(SyncService service, SyncSettings settings) {
    }

    /** 游戏目录（开发环境为 run/，正式环境为 .minecraft）。 */
    private final Path gameDir;
    /** 配置快照提供者（默认读取 TOML；启动极早/单测可注入）。 */
    private final Supplier<SyncSettings> settingsSupplier;
    /** 单 worker 线程池（守护线程）。 */
    private final ExecutorService worker;
    /** 每个受管存档的 SyncService 缓存。 */
    private final Map<Path, ManagedService> services = new ConcurrentHashMap<>();
    /** 一次排队/执行中的任务标识（标签 + 唯一 token；避免旧任务收尾时误删新任务的标记）。 */
    private record Flight(String label, long token) {
    }

    /** 正在排队/执行的操作（存档路径 → Flight），用于 UI 显示与重复请求提示。 */
    private final Map<Path, Flight> inFlight = new ConcurrentHashMap<>();
    /** 任务标识序号。 */
    private final AtomicLong flightSeq = new AtomicLong();
    /** 本 JVM 会话中已成功启动 helper 的受管存档（按绝对规范路径去重；同会话重复进入不重复启动）。 */
    private final Set<Path> helperStarted = ConcurrentHashMap.newKeySet();
    /** 已启动 helper 的子进程句柄（存档绝对路径 → Process；仅用于实际存活检查，不 waitFor）。 */
    private final Map<Path, Process> helperProcesses = new ConcurrentHashMap<>();
    /** 最近一次扫描快照。 */
    private volatile ScanSnapshot scanSnapshot = ScanSnapshot.empty();
    /** 是否已关闭。 */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 当前打开的受管存档（绝对规范路径）；无则为 null。 */
    private volatile Path activeSave;
    /** 当前是否处于打开世界的会话中（enterWorld 之后、ServerStoppedEvent 处理之前）。 */
    private volatile boolean worldSessionOpen;
    /** 本次世界会话是否为「离线跳过/不同步」进入（退出时跳过自动 push）。 */
    private volatile boolean offlineSession;
    /** 最近一次操作摘要（命令 status 展示）。 */
    private volatile String lastOperationSummary = "（尚无操作记录）";
    /** 反馈接收器。 */
    private volatile FeedbackSink feedback = FeedbackSink.NONE;
    /** 日志文件（<gameDir>/logs/savesync.log）。 */
    private final Path logFile;
    /** 日志写入锁。 */
    private final Object logLock = new Object();
    /** 是否正在退出（shutdown hook 已触发）。 */
    private final AtomicBoolean exiting = new AtomicBoolean(false);

    /**
     * 构造运行时。
     *
     * @param gameDir          游戏目录（不可为 null）
     * @param settingsSupplier 配置快照提供者（不可为 null；返回 null 时回退默认值）
     */
    public SaveSyncRuntime(Path gameDir, Supplier<SyncSettings> settingsSupplier) {
        if (gameDir == null || settingsSupplier == null) {
            throw new IllegalArgumentException("gameDir/settingsSupplier 不能为 null");
        }
        this.gameDir = gameDir.toAbsolutePath().normalize();
        this.settingsSupplier = settingsSupplier;
        this.logFile = this.gameDir.resolve("logs").resolve("savesync.log");
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "savesync-worker");
            t.setDaemon(true);
            return t;
        });
        Log.setSink(line -> writeLogFile("CORE", line));
        Runtime.getRuntime().addShutdownHook(new Thread(this::onJvmShutdown, "savesync-shutdown"));
    }

    /**
     * 安装全局运行时。
     *
     * @param runtime 运行时
     * @return 同一实例
     */
    public static synchronized SaveSyncRuntime install(SaveSyncRuntime runtime) {
        instance = runtime;
        return runtime;
    }

    /**
     * @return 全局运行时；尚未安装返回 null
     */
    public static SaveSyncRuntime get() {
        return instance;
    }

    /**
     * @return 游戏目录（绝对规范路径）
     */
    public Path gameDir() {
        return gameDir;
    }

    /**
     * @return 日志文件路径（<gameDir>/logs/savesync.log）
     */
    public Path logFile() {
        return logFile;
    }

    /**
     * @return 是否已关闭
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * 设置反馈接收器（客户端在初始化时设置；可传 {@link FeedbackSink#NONE}）。
     *
     * @param sink 反馈接收器
     */
    public void setFeedbackSink(FeedbackSink sink) {
        this.feedback = sink == null ? FeedbackSink.NONE : sink;
    }

    /**
     * @return 当前配置快照（读取失败回退默认值）
     */
    public SyncSettings settings() {
        try {
            SyncSettings s = settingsSupplier.get();
            return s == null ? SyncSettings.defaults() : s;
        } catch (RuntimeException e) {
            return SyncSettings.defaults();
        }
    }

    // ------------------------------------------------------------------
    // 日志与反馈
    // ------------------------------------------------------------------

    /**
     * 写一行到日志文件（已脱敏；失败静默）。不要传入 token。
     *
     * @param tag  标签
     * @param text 文本
     */
    private void writeLogFile(String tag, String text) {
        String clean;
        try {
            clean = Log.sanitize(text == null ? "" : text);
        } catch (RuntimeException e) {
            clean = text == null ? "" : text;
        }
        String line = LocalDateTime.now().format(LOG_TIME) + " [" + tag + "] " + clean;
        try {
            synchronized (logLock) {
                Files.createDirectories(logFile.getParent());
                Files.writeString(logFile, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException | RuntimeException ignored) {
            // 日志文件写失败不影响主流程（游戏日志仍有记录）。
        }
    }

    /**
     * 写 INFO 日志（游戏日志 + 日志文件）。
     *
     * @param message 消息
     */
    public void logInfo(String message) {
        String clean = safe(Log.sanitize(message));
        LOGGER.info("[SaveSync] {}", clean);
        writeLogFile("INFO", clean);
    }

    /**
     * 写 WARN 日志。
     *
     * @param message 消息
     */
    public void logWarn(String message) {
        String clean = safe(Log.sanitize(message));
        LOGGER.warn("[SaveSync] {}", clean);
        writeLogFile("WARN", clean);
    }

    /**
     * 写 ERROR 日志。
     *
     * @param message 消息
     */
    public void logError(String message) {
        String clean = safe(Log.sanitize(message));
        LOGGER.error("[SaveSync] {}", clean);
        writeLogFile("ERROR", clean);
    }

    /**
     * 向聊天栏/日志发送反馈（受 notifyInChat 控制；ERROR 始终发送；同时写日志）。
     *
     * @param kind    级别
     * @param message 消息（会经 Log.sanitize 脱敏）
     */
    public void chat(FeedbackKind kind, String message) {
        String clean = safe(Log.sanitize(message));
        switch (kind) {
            case ERROR -> logError(clean);
            case WARN -> logWarn(clean);
            default -> logInfo(clean);
        }
        boolean notify = settings().notifyInChat();
        if (kind == FeedbackKind.ERROR || notify) {
            try {
                feedback.send(kind, clean);
            } catch (RuntimeException e) {
                LOGGER.warn("[SaveSync] feedback sink failed: {}", e.toString());
            }
        }
    }

    /**
     * @return 最近一次操作摘要
     */
    public String lastOperationSummary() {
        return lastOperationSummary;
    }

    /**
     * 记录一条操作摘要（供命令/界面在完成后调用，status 展示）。
     *
     * @param summary 摘要文本
     */
    public void noteOperation(String summary) {
        remember(summary);
    }

    /**
     * 记录操作摘要。
     *
     * @param summary 摘要
     */
    private void remember(String summary) {
        this.lastOperationSummary = summary == null ? "" : summary;
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    /**
     * @return 最近一次扫描快照（可能为空快照）
     */
    public ScanSnapshot currentScan() {
        return scanSnapshot;
    }

    /**
     * 同步执行一次只读扫描（只允许在 worker 线程调用；命令/UI 通过 {@link #scanAsync} 调用）。
     *
     * @return 最新扫描快照
     */
    public ScanSnapshot scanNow() {
        return scanNow(settings());
    }

    /**
     * 按指定配置快照执行一次只读扫描。
     *
     * @param s 配置快照
     * @return 最新快照
     */
    public ScanSnapshot scanNow(SyncSettings s) {
        ScanRoots.Resolution resolution = ScanRoots.resolve(gameDir, s.includeGameSaves(),
                s.includePclVersionSaves(), s.extraSaveRoots());
        RemotePolicy policy = new RemotePolicy(s.managedRemotes(), s.pushBlockedRemotes(), s.allowPublicRemoteSync());
        SaveScanner scanner = new SaveScanner(policy);
        List<Path> rootPaths = resolution.roots().stream().map(ScanRoots.ScanRoot::path).toList();
        List<SaveEntry> entries = scanner.scanRoots(rootPaths);
        List<ScannedSave> saves = new ArrayList<>();
        for (SaveEntry entry : entries) {
            ScanRoots.ScanRoot bestRoot = null;
            for (ScanRoots.ScanRoot root : resolution.roots()) {
                if (entry.saveDir.startsWith(root.path())) {
                    if (bestRoot == null || root.path().getNameCount() > bestRoot.path().getNameCount()) {
                        bestRoot = root;
                    }
                }
            }
            Path rootPath = bestRoot != null ? bestRoot.path() : entry.saveDir.getParent();
            String label = bestRoot != null ? bestRoot.label() : "";
            saves.add(new ScannedSave(entry, rootPath, label, bestRoot != null && bestRoot.currentInstance()));
        }
        List<String> warnings = new ArrayList<>(resolution.warnings());
        for (String bad : policy.invalidAllowedEntries()) {
            warnings.add("managedRemotes 条目无法解析，已忽略：" + RemotePolicy.sanitizeForDisplay(bad));
        }
        for (String bad : policy.invalidPushBlockedEntries()) {
            warnings.add("pushBlockedRemotes 条目无法解析，已忽略：" + RemotePolicy.sanitizeForDisplay(bad));
        }
        if (s.managedRemotes().isEmpty()) {
            warnings.add("managedRemotes 为空：没有任何存档会被视为受管（仅展示）");
        }
        ScanSnapshot snapshot = new ScanSnapshot(saves, resolution.roots(), warnings, System.currentTimeMillis());
        this.scanSnapshot = snapshot;
        return snapshot;
    }

    /**
     * 异步重新扫描（worker 串行）；回调在 worker 线程被调用，调用方自行切回主线程。
     *
     * @param callback 扫描完成回调（可为 null）
     */
    public void scanAsync(Consumer<ScanSnapshot> callback) {
        submit("扫描存档", null, () -> {
            ScanSnapshot snapshot;
            try {
                snapshot = scanNow();
            } catch (RuntimeException e) {
                logError("扫描失败：" + safe(e.getMessage()));
                snapshot = scanSnapshot;
            }
            if (callback != null) {
                callback.accept(snapshot);
            }
        });
    }

    /**
     * 查找路径对应的受管存档（使用最近扫描缓存；不触发 I/O）。
     *
     * @param saveDir 存档目录
     * @return 受管条目；未找到或未受管返回 null
     */
    public ScannedSave managedByDir(Path saveDir) {
        if (saveDir == null) {
            return null;
        }
        Optional<ScannedSave> found = scanSnapshot.findByPath(saveDir);
        if (found.isPresent() && found.get().managed()) {
            return found.get();
        }
        // Windows 大小写差异兜底。
        Path normalized = saveDir.toAbsolutePath().normalize();
        for (ScannedSave save : scanSnapshot.saves()) {
            if (save.path().toString().equalsIgnoreCase(normalized.toString())) {
                return save.managed() ? save : null;
            }
        }
        return null;
    }

    /**
     * @return 自动拉取门禁是否启用（enabled && autoPull 且未关闭）
     */
    public boolean autoPullEnabled() {
        SyncSettings s = settings();
        return !closed.get() && s.enabled() && s.autoPull();
    }

    // ------------------------------------------------------------------
    // 服务缓存与 core 调用（worker 线程）
    // ------------------------------------------------------------------

    /**
     * 构造保护目录列表：所有扫描根 + 已扫描存档目录（token 文件不得位于其中）。
     *
     * @param s 配置
     * @return 保护目录
     */
    private List<Path> protectedRoots(SyncSettings s) {
        List<Path> roots = new ArrayList<>();
        ScanRoots.Resolution resolution = ScanRoots.resolve(gameDir, true, true, s.extraSaveRoots());
        for (ScanRoots.ScanRoot root : resolution.roots()) {
            roots.add(root.path());
        }
        for (ScannedSave save : scanSnapshot.saves()) {
            roots.add(save.path());
        }
        return roots;
    }

    /**
     * 为当前配置构造 token 读取器（不打印 token）。
     *
     * @param s 配置
     * @return TokenProvider
     */
    public TokenProvider tokenProvider(SyncSettings s) {
        return new TokenProvider(s.tokenEnv(), s.tokenFile(), gameDir, protectedRoots(s));
    }

    /**
     * 根据配置构造某个存档的 core {@link SyncConfig}。
     *
     * @param saveDir 存档目录
     * @param s       配置
     * @return SyncConfig
     */
    private SyncConfig buildSyncConfig(Path saveDir, SyncSettings s) {
        TokenProvider tokens = tokenProvider(s);
        return SyncConfig.builder(saveDir)
                .branch(s.branch())
                .remote(null)
                .allowedRemotes(s.managedRemotes())
                .pushBlockedRemotes(s.pushBlockedRemotes())
                .allowPublicRemoteSync(s.allowPublicRemoteSync())
                .authUsername(s.authUsername())
                .tokenSupplier(tokens::get)
                .chunkThresholdBytes(s.largeFileThresholdBytes())
                .chunkSizeBytes(s.chunkSizeBytes())
                .pushBatchBytes(s.pushBatchBytes())
                .pushBatchMaxFiles(s.pushBatchMaxFiles())
                .extraExcludeRules(s.extraPatterns())
                .fetchTimeoutSeconds(s.fetchTimeoutSeconds())
                .pushTimeoutSeconds(s.pushTimeoutSeconds())
                .build();
    }

    /**
     * 获取（或按最新配置重建）某存档的 {@link SyncService}。
     *
     * @param saveDir 存档目录
     * @return 服务实例
     */
    public synchronized SyncService serviceForPath(Path saveDir) {
        Path key = saveDir.toAbsolutePath().normalize();
        SyncSettings s = settings();
        ManagedService existing = services.get(key);
        if (existing != null && existing.settings().equals(s)) {
            return existing.service();
        }
        SyncService service = new SyncService(buildSyncConfig(key, s));
        boolean active = worldSessionOpen && key.equals(activeSave);
        service.setWorldActive(active);
        if (existing != null) {
            try {
                existing.service().close();
            } catch (RuntimeException e) {
                logWarn("关闭旧 SyncService 失败：" + safe(e.getMessage()));
            }
        }
        services.put(key, new ManagedService(service, s));
        return service;
    }

    /**
     * 获取某受管存档的 {@link SyncService}。
     *
     * @param save 受管存档条目
     * @return 服务实例
     */
    public SyncService serviceFor(ScannedSave save) {
        return serviceForPath(save.path());
    }

    /**
     * 执行拉取（阻塞；只允许在 worker 线程调用）。
     *
     * @param save    受管存档
     * @param options 选项
     * @return core 结果
     */
    public SyncResult pullBlocking(ScannedSave save, SyncOptions options) {
        return serviceFor(save).startSync(options == null ? SyncOptions.defaults() : options);
    }

    /**
     * 执行推送（阻塞；worker 线程）。
     *
     * @param save 受管存档
     * @return core 结果
     */
    public PushResult pushBlocking(ScannedSave save) {
        return serviceFor(save).autoPush();
    }

    /**
     * 只补推遗留提交（阻塞；worker 线程；失败抛 {@link SyncException}）。
     *
     * @param save 受管存档
     * @return 成功推送的提交数
     */
    public int pushPendingBlocking(ScannedSave save) {
        return serviceFor(save).pushPending();
    }

    /**
     * 执行显式 init（阻塞；worker 线程）。
     *
     * @param save 受管存档
     * @return core 结果
     */
    public InitResult initBlocking(ScannedSave save) {
        return serviceFor(save).initManagedSave();
    }

    /**
     * 读取本地只读状态（阻塞；worker 线程）。
     *
     * @param save 受管存档
     * @return 状态
     */
    public SyncStatus statusBlocking(ScannedSave save) {
        return serviceFor(save).status();
    }

    // ------------------------------------------------------------------
    // 取消当前同步 / 独立 helper 启动（2026-12-30 新需求）
    // ------------------------------------------------------------------

    /**
     * 取消某受管存档当前正在执行的同步/推送（跨线程可调用；供门禁“取消确认”与 20s 超时使用）。
     *
     * <p>只调用缓存中已有 {@link SyncService} 的 core {@code cancelRunning()}：取消当前 Git 子进程/等待，
     * <b>不永久关闭</b> service，之后同一存档仍可重试（重试会复用该 service）。无运行中操作/无缓存返回 false。
     * 注意：取消后原调用可能仍在收尾，立即重试可能得到 core 的 BUSY（门禁错误界面提示稍候重试，不卡死）。
     *
     * @param saveDir 存档目录（绝对或相对均可；按绝对规范路径查缓存）
     * @return core 报告“确实取消了运行中的操作”返回 true
     */
    public boolean cancelRunning(Path saveDir) {
        if (saveDir == null) {
            return false;
        }
        ManagedService managed = services.get(saveDir.toAbsolutePath().normalize());
        if (managed == null) {
            return false;
        }
        try {
            return managed.service().cancelRunning();
        } catch (RuntimeException e) {
            logWarn("cancelRunning 失败（" + saveDir.getFileName() + "）：" + safe(e.getMessage()));
            return false;
        }
    }

    /**
     * 进入受管世界成功后启动独立 helper 进程（在线放行时由 {@code OpenGateCoordinator} 在 {@code openWorld} 返回后调用）。
     *
     * <p>启动条件：{@code enabled && autoPush && helper.enabled} 且运行中未关闭；按存档绝对路径在<b>本 JVM 会话</b>内去重
     * （同一存档只启动一次；不同受管存档各自一个 helper）。使用 {@link HelperLauncher} 以 detach 方式启动
     * {@code dev.savesync.helper.PushHelperMain}（不 waitFor、不阻塞游戏线程；stdout/stderr 丢弃）。
     *
     * <p>任何失败只记 WARN（不抛出、不影响进入世界），保留进程内 {@code ServerStoppedEvent} autoPush / shutdown hook 兜底。
     *
     * @param save 受管存档
     * @return 本次调用确实启动了 helper 返回 true；条件不满足/重复/失败返回 false
     */
    public boolean startHelperForWorld(ScannedSave save) {
        if (save == null || closed.get()) {
            return false;
        }
        Path key = save.path().toAbsolutePath().normalize();
        SyncSettings s = settings();
        if (!s.enabled() || !s.autoPush() || !s.helperEnabled()) {
            logInfo("helper 未启动（enabled=" + s.enabled() + "，autoPush=" + s.autoPush()
                    + "，helper.enabled=" + s.helperEnabled() + "）：[" + save.name() + "] " + key);
            return false;
        }
        // 去重：仅当本存档的 helper 仍**实际存活**时跳过；若之前的 helper 已死/已被取消（如等待阶段被取消），允许重新启动。
        if (isHelperStarted(key)) {
            logInfo("helper 已在本会话启动过且仍存活，跳过重复启动：[" + save.name() + "] " + key);
            return false;
        }
        helperStarted.add(key);
        try {
            long parentPid = ProcessHandle.current().pid();
            HelperLauncher.LaunchResult r = HelperLauncher.launch(gameDir, s, key, parentPid);
            if (r.ok()) {
                if (r.process() != null) {
                    helperProcesses.put(key, r.process());
                }
                logInfo("helper 已启动：pid=" + r.pid() + "，parentPid=" + parentPid + "，pollSeconds="
                        + s.helperPollSeconds() + "，repo=[" + save.name() + "] " + key
                        + "，日志=" + r.logFile() + "，stateDir=" + helperStateDir()
                        + "，tray=true（helper 无托盘时自行回退日志）");
                // 不打印完整 argv（避免 managedRemotes 等配置里意外含凭据被写日志）；token 值从不进入 argv。
                return true;
            }
            helperStarted.remove(key);
            helperProcesses.remove(key);
            logWarn("helper 启动失败（保留进程内 autoPush/ServerStoppedEvent 兜底，不影响进入世界）：" + r.message());
            return false;
        } catch (Throwable t) {
            helperStarted.remove(key);
            helperProcesses.remove(key);
            logWarn("helper 启动异常（保留进程内 autoPush/ServerStoppedEvent 兜底，不影响进入世界）："
                    + t.getClass().getSimpleName() + ": " + safe(t.getMessage()));
            return false;
        }
    }

    /**
     * 该存档的独立 helper 当前是否<b>实际存活</b>（本 JVM 会话启动的自身 helper；不是外部旧游戏遗留的 helper）。
     *
     * <p>判定：优先保存的 {@link Process} 句柄 {@code isAlive()}；无句柄/句柄不可用时回退本机 IPC state：
     * {@code gamePid == 当前 JVM pid}、非终态、{@code helperPid} 进程存活且启动时刻匹配（防 PID 复用）。
     * helper 已退出/被取消（终态）时返回 false —— 不要把已死 helper 当作仍在跑，此时退出世界应走进程内 autoPush 兜底。
     *
     * @param saveDir 存档目录
     * @return 本 JVM 启动的 helper 仍存活返回 true
     */
    public boolean isHelperStarted(Path saveDir) {
        if (saveDir == null) {
            return false;
        }
        Path key = saveDir.toAbsolutePath().normalize();
        Process p = helperProcesses.get(key);
        boolean processAlive = false;
        if (p != null) {
            try {
                processAlive = p.isAlive();
            } catch (RuntimeException ignored) {
                // 句柄不可用：回退 state 检查。
            }
        }
        HelperIpc.State st;
        try {
            st = readHelperState(key);
        } catch (RuntimeException e) {
            return false;
        }
        // T14：helper 已进入终态（state.final=true；可能仍在通知/dwell 的 6 秒收尾中）→ 它不会再为本局提交推送，
        // 不算“待游戏退出后推送”的 helper；本局退出世界应走进程内 autoPush 兜底。
        if (st != null && st.isFinal()) {
            return false;
        }
        if (processAlive) {
            return true;
        }
        if (st == null || st.isFinal() || st.gamePid() <= 0L) {
            return false;
        }
        try {
            return st.gamePid() == ProcessHandle.current().pid() && HelperConflict.isHelperAlive(st);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 后台 helper 冲突检查与取消 IPC（task-13；与 helper 共用 dev.savesync.helper.HelperIpc）
    // ------------------------------------------------------------------

    /**
     * @return helper 本机 IPC 状态目录（{@code <gameDir>/config/savesync/helpers}；不创建）
     */
    public Path helperStateDir() {
        return HelperIpc.helpersDir(gameDir);
    }

    /**
     * 读取某受管存档对应后台 helper 的最近 state（缺失/损坏返回 null；<b>不</b>校验 helper 是否存活/是否本进程）。
     *
     * @param save 受管存档
     * @return state 或 null
     */
    public HelperIpc.State readHelperState(ScannedSave save) {
        return save == null ? null : readHelperState(save.path());
    }

    /**
     * 读取任意存档路径对应的 helper state（供 SaveSyncScreen 列表/状态展示用；不校验存活）。
     *
     * @param saveDir 存档绝对路径
     * @return state 或 null
     */
    public HelperIpc.State readHelperState(Path saveDir) {
        if (saveDir == null) {
            return null;
        }
        try {
            Path repo = saveDir.toAbsolutePath().normalize();
            return HelperIpc.readState(helperStateDir(), HelperIpc.repoKey(repo));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 冲突门禁查询：若该受管存档存在“活跃写者 helper”则返回其 state；否则返回 null（按原门禁流程）。
     *
     * <p>T14 判定（见 {@link HelperConflict#isActiveBlocker(HelperIpc.State, long)}）：非终态 + helperPid 存活 +
     * 不是“本进程自己的 {@code WAITING_FOR_GAME_EXIT} helper”。即 {@code PUSHING}/{@code SYNC_BEGIN}/{@code GAME_EXITED}
     * 无论 gamePid 是否当前都算活跃写者（含「继续推送并返回」启动的 resume helper，gamePid==当前 pid）；
     * {@code WAITING_FOR_GAME_EXIT} 仅 gamePid != 当前 pid（旧游戏遗留）才算；终态/已死不挡。
     *
     * @param save 受管存档
     * @return 阻塞进入的外部 helper state；无冲突返回 null
     */
    public HelperIpc.State blockingHelperState(ScannedSave save) {
        HelperIpc.State st = readHelperState(save);
        if (st == null) {
            return null;
        }
        try {
            return HelperConflict.isActiveBlocker(st, ProcessHandle.current().pid()) ? st : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 供界面/命令展示：该存档当前是否有存活且非终态的 helper（包含本进程自己的 helper）。
     *
     * @param saveDir 存档绝对路径
     * @return 短标签（如 {@code 后台同步中（正在提交并推送）}）；无活跃 helper 返回 null
     */
    public String helperActivityLabel(Path saveDir) {
        HelperIpc.State st = readHelperState(saveDir);
        if (st == null) {
            return null;
        }
        try {
            if (st.isFinal() || !HelperConflict.isHelperAlive(st)) {
                return null;
            }
        } catch (RuntimeException e) {
            return null;
        }
        return "后台同步中（" + HelperConflict.phaseLabel(st.phase()) + "）";
    }

    /**
     * 取消后台 helper 请求的发起结果。
     *
     * @param ok        是否已成功写入 {@code <key>.control.json}
     * @param requestId 本次 requestId（成功时非空；ack 按它匹配）
     * @param error     失败原因（成功时为空串）
     */
    public record HelperCancelRequest(boolean ok, String requestId, String error) {
    }

    /**
     * 写 {@code <key>.control.json} 请求后台 helper 取消（task-13：原子写、非阻塞；helper watcher 约 300ms 轮询）。
     *
     * <p>不等待 ack（调用方在 UI tick 中非阻塞轮询 {@link #readHelperAck(ScannedSave, String)}，≤4 s）。
     *
     * @param save 受管存档
     * @return 发起结果（含 requestId 或错误原因）
     */
    public HelperCancelRequest requestHelperCancel(ScannedSave save) {
        if (save == null) {
            return new HelperCancelRequest(false, null, "save 为空");
        }
        try {
            Path repo = save.path().toAbsolutePath().normalize();
            String key = HelperIpc.repoKey(repo);
            String rid = HelperIpc.newRequestId();
            HelperIpc.writeControl(helperStateDir(), key, rid);
            logInfo("已请求取消后台推送：requestId=" + rid + "，repo=[" + save.name() + "] " + repo
                    + "，stateKey=" + key);
            return new HelperCancelRequest(true, rid, "");
        } catch (IOException | RuntimeException e) {
            String msg = e.getClass().getSimpleName() + ": " + safe(e.getMessage());
            logWarn("写入后台取消请求失败（control.json）：" + msg);
            return new HelperCancelRequest(false, null, msg);
        }
    }

    /**
     * 读取与本次 requestId 匹配的 ack（不匹配/缺失/损坏返回 null；不抛）。
     *
     * @param save      受管存档
     * @param requestId 本次请求 id
     * @return 匹配的 ack 或 null
     */
    public HelperIpc.Ack readHelperAck(ScannedSave save, String requestId) {
        if (save == null || requestId == null || requestId.isBlank()) {
            return null;
        }
        try {
            Path repo = save.path().toAbsolutePath().normalize();
            HelperIpc.Ack ack = HelperIpc.readAck(helperStateDir(), HelperIpc.repoKey(repo));
            return HelperConflict.isAckMatch(ack, requestId) ? ack : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 分片推送 journal（T14：push-journal / resume / 取消待确认）
    // ------------------------------------------------------------------

    /**
     * @param saveDir 存档目录
     * @return 该存档的分片推送 journal 路径：{@code <repo>/.git/savesync/push-journal.json}
     */
    public Path pushJournalFile(Path saveDir) {
        return PushJournal.defaultFile(saveDir.toAbsolutePath().normalize()).toAbsolutePath().normalize();
    }

    /**
     * @param save 受管存档
     * @return 该存档的分片推送 journal 路径
     */
    public Path pushJournalFile(ScannedSave save) {
        return pushJournalFile(save.path());
    }

    /**
     * 读取某受管存档的分片推送 journal（缺失/损坏返回 null；不抛）。
     *
     * @param save 受管存档
     * @return Plan 或 null
     */
    public PushJournal.Plan readPushJournal(ScannedSave save) {
        return save == null ? null : readPushJournal(save.path());
    }

    /**
     * 读取任意存档路径的 journal（缺失/损坏返回 null；不抛）。
     *
     * @param saveDir 存档目录
     * @return Plan 或 null
     */
    public PushJournal.Plan readPushJournal(Path saveDir) {
        if (saveDir == null) {
            return null;
        }
        try {
            return PushJournal.read(pushJournalFile(saveDir));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 无活跃 helper 时由 mod 确认取消：将 journal 标为 CANCELLED（未 PUSHED 批→CANCELLED、pending/remaining→0）。
     * 已成功推送的批次不可 force 撤回；本地提交保留。
     *
     * @param save   受管存档
     * @param reason 原因（写入 lastError，供诊断；不含敏感信息）
     * @return 写入成功返回 true
     */
    public boolean markPushJournalCancelled(ScannedSave save, String reason) {
        if (save == null) {
            return false;
        }
        Path file = pushJournalFile(save);
        String why = reason == null || reason.isBlank() ? "未完成的分片推送已由用户取消（无活跃 helper）" : reason;
        try {
            boolean ok = PushJournal.markCancelled(file, why);
            if (ok) {
                logInfo("已取消未完成的分片推送计划（journal→CANCELLED）：[" + save.name() + "] " + file + "，原因=" + why);
            } else {
                logWarn("标记 journal 为 CANCELLED 失败（文件缺失/损坏或写入失败）：[" + save.name() + "] " + file);
            }
            return ok;
        } catch (RuntimeException e) {
            logWarn("标记 journal 为 CANCELLED 异常（" + e.getClass().getSimpleName() + "）：[" + save.name() + "] "
                    + safe(e.getMessage()));
            return false;
        }
    }

    /**
     * 读取“仍存活且非终态”的 helper state（用于“继续取消”：无论是否本进程/gamePid 都算在跑）。
     *
     * @param save 受管存档
     * @return 存活非终态 state；否则 null
     */
    public HelperIpc.State liveHelperState(ScannedSave save) {
        HelperIpc.State st = readHelperState(save);
        if (st == null) {
            return null;
        }
        try {
            return (!st.isFinal() && HelperConflict.isHelperAlive(st)) ? st : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 「继续推送并返回」启动的 resume helper 结果。
     *
     * @param ok             是否已成功启动（detach；不表示续推完成）
     * @param pid            helper 进程 pid（失败 -1）
     * @param timeoutSeconds 传给 helper 的 `--timeout-seconds`（按剩余字节估算）
     * @param message        说明/错误原因
     */
    public record ResumeLaunchResult(boolean ok, long pid, int timeoutSeconds, String message) {
    }

    /**
     * 「继续推送并返回」（T14）：为未完成 journal 启动 resume helper（{@code --resume --timeout-seconds
     * <HelperTimeouts.resumePushSeconds(remainingBytes)> --journal-file <abs>}，detach 不等待；启动后立即返回）。
     *
     * <p>启动成功后：记录为自有 helper 句柄（下次点击该存档时其 state 为 PUSHING、gamePid==当前 pid → 活跃写者冲突界面），
     * 并尝试把 journal 标为 ACTIVE（`PushJournal.markResuming`，helper 启动后自己也会写 ACTIVE；失败仅忽略）。
     * 启动失败只记录 WARN 并返回 `ok=false`（不改变 journal；用户可重试或取消推送）。
     *
     * @param save 受管存档
     * @return 启动结果
     */
    public ResumeLaunchResult startResumeHelper(ScannedSave save) {
        if (save == null || closed.get()) {
            return new ResumeLaunchResult(false, -1L, 0, "save 为空或运行时已关闭");
        }
        Path key = save.path().toAbsolutePath().normalize();
        PushJournal.Plan plan = readPushJournal(save);
        long remaining = PendingPush.remainingBytes(plan);
        int timeout = HelperTimeouts.resumePushSeconds(remaining);
        SyncSettings s = settings();
        try {
            long parentPid = ProcessHandle.current().pid();
            HelperLauncher.LaunchResult r = HelperLauncher.launchResume(gameDir, s, key, parentPid, timeout);
            if (!r.ok()) {
                logWarn("启动后台续推 helper 失败（journal 保留，可重试“继续推送并返回”或选择“取消推送”）：[" + save.name()
                        + "] " + r.message());
                return new ResumeLaunchResult(false, -1L, timeout, r.message());
            }
            if (r.process() != null) {
                helperProcesses.put(key, r.process());
            }
            helperStarted.add(key);
            // 占位：尽快把 journal 从 TIMED_OUT/INTERRUPTED/FAILED 置为 ACTIVE（helper 启动后自己也会写 state→ACTIVE）。
            boolean marked = false;
            try {
                marked = PushJournal.markResuming(pushJournalFile(save));
            } catch (RuntimeException e) {
                marked = false;
            }
            logInfo("已启动后台续推 helper（--resume）：pid=" + r.pid() + "，timeoutSeconds=" + timeout
                    + "，remainingBytes=" + remaining + "，journalPhase→ACTIVE=" + marked
                    + "，repo=[" + save.name() + "] " + key + "，日志=" + r.logFile());
            return new ResumeLaunchResult(true, r.pid(), timeout, "resume helper 已启动");
        } catch (Throwable t) {
            logWarn("启动后台续推 helper 异常（journal 保留）：[" + save.name() + "] "
                    + t.getClass().getSimpleName() + ": " + safe(t.getMessage()));
            return new ResumeLaunchResult(false, -1L, timeout,
                    t.getClass().getSimpleName() + ": " + safe(t.getMessage()));
        }
    }

    /**
     * 供界面/命令展示：该存档的 journal 是否处于未完成/取消待确认（短标签）。
     *
     * @param saveDir 存档目录
     * @return 如 {@code 分片推送未完成（已推 2/5 批）} / {@code 上次取消尚未完成}；否则 null
     */
    public String pushJournalLabel(Path saveDir) {
        PushJournal.Plan plan = readPushJournal(saveDir);
        if (plan == null) {
            return null;
        }
        if (plan.isCancelPending()) {
            return "上次取消尚未完成";
        }
        if (plan.isUnfinished()) {
            return "分片推送未完成（已推 " + Math.max(0, plan.pushedBatches()) + "/" + Math.max(0, plan.plannedBatches()) + " 批）";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 任务提交
    // ------------------------------------------------------------------

    /**
     * 提交后台任务到单 worker（可在任意线程调用）。
     *
     * @param label   中文操作标签（用于 UI 的“进行中”提示与日志）
     * @param saveDir 相关存档路径（用于 inFlight 标记；可为 null）
     * @param task    任务（在 worker 线程执行）
     */
    public void submit(String label, Path saveDir, Runnable task) {
        if (closed.get()) {
            chat(FeedbackKind.WARN, "SaveSync 正在关闭，未执行：" + label);
            return;
        }
        if (task == null) {
            return;
        }
        Path key = saveDir == null ? null : saveDir.toAbsolutePath().normalize();
        Flight flight = key == null ? null : new Flight(label == null ? "同步中" : label, flightSeq.incrementAndGet());
        if (flight != null) {
            inFlight.put(key, flight);
        }
        try {
            worker.execute(() -> {
                // 双保险：上一次任务被 cancelRunning() 中断后可能残留中断标志；清除后再执行新任务。
                Thread.interrupted();
                try {
                    task.run();
                } catch (Throwable t) {
                    String msg = "后台任务「" + (label == null ? "同步" : label) + "」异常：" + safe(t.getMessage());
                    chat(FeedbackKind.ERROR, msg);
                } finally {
                    if (flight != null) {
                        inFlight.remove(key, flight);
                    }
                }
            });
        } catch (RuntimeException e) {
            if (flight != null) {
                inFlight.remove(key, flight);
            }
            chat(FeedbackKind.ERROR, "无法提交后台任务：" + safe(e.getMessage()));
        }
    }

    /**
     * @param saveDir 存档目录
     * @return 该存档是否有排队/执行中的操作
     */
    public boolean isBusy(Path saveDir) {
        if (saveDir == null) {
            return false;
        }
        return inFlight.containsKey(saveDir.toAbsolutePath().normalize());
    }

    /**
     * @param saveDir 存档目录
     * @return 正在进行的操作标签；空闲时 null
     */
    public String busyLabel(Path saveDir) {
        if (saveDir == null) {
            return null;
        }
        Flight flight = inFlight.get(saveDir.toAbsolutePath().normalize());
        return flight == null ? null : flight.label();
    }

    /**
     * @return 当前是否有任何排队/执行中的操作
     */
    public boolean hasInFlightWork() {
        return !inFlight.isEmpty();
    }

    // ------------------------------------------------------------------
    // 世界会话（进入前放行 / 退出后 autoPush）
    // ------------------------------------------------------------------

    /**
     * @return 当前打开的受管存档路径；无则 null
     */
    public Path activeSave() {
        return activeSave;
    }

    /**
     * @return 是否处于打开世界会话中
     */
    public boolean worldSessionOpen() {
        return worldSessionOpen;
    }

    /**
     * @return 当前会话是否离线跳过（不同步进入；退出时不会自动 push）
     */
    public boolean offlineSession() {
        return offlineSession;
    }

    /**
     * 判断某存档是否为当前打开世界对应的存档（命令用于拒绝会改档的操作）。
     *
     * @param saveDir 存档目录
     * @return 当前打开中返回 true
     */
    public boolean isActiveWorldSave(Path saveDir) {
        if (!worldSessionOpen || activeSave == null || saveDir == null) {
            return false;
        }
        Path key = saveDir.toAbsolutePath().normalize();
        return activeSave.equals(key) || activeSave.toString().equalsIgnoreCase(key.toString());
    }

    /**
     * 放行进入世界：设置 worldActive=true 并记录当前受管存档。
     *
     * <p>必须在真正调用原版 {@code openWorld} 之前（同一主线程调用）执行。
     *
     * @param saveDir 受管存档目录
     * @param offline 是否“不同步直接进入”（退出时跳过自动 push）
     */
    public synchronized void enterWorld(Path saveDir, boolean offline) {
        Path key = saveDir.toAbsolutePath().normalize();
        this.activeSave = key;
        this.worldSessionOpen = true;
        this.offlineSession = offline;
        try {
            SyncService service = serviceForPath(key);
            service.setWorldActive(true);
        } catch (RuntimeException e) {
            logError("设置 worldActive 失败：" + safe(e.getMessage()));
        }
        logInfo("进入受管世界：" + key + (offline ? "（离线跳过：本次退出后不自动 push）" : ""));
    }

    /**
     * 清理「已进入但原版打开失败」的会话状态（不触发 autoPush）。
     *
     * @param saveDir 存档目录
     */
    public synchronized void abortEnterWorld(Path saveDir) {
        if (saveDir == null) {
            return;
        }
        Path key = saveDir.toAbsolutePath().normalize();
        if (key.equals(activeSave)) {
            try {
                serviceForPath(key).setWorldActive(false);
            } catch (RuntimeException e) {
                logWarn("复位 worldActive 失败：" + safe(e.getMessage()));
            }
            activeSave = null;
            worldSessionOpen = false;
            offlineSession = false;
            logInfo("已撤销进入世界标记：" + key);
        }
    }

    /**
     * 世界完全停止后的处理（**在 ServerStoppedEvent 的服务器线程直接调用**；不要在客户端主线程排队，
     * 直接退出游戏时 {@code mc.execute} 队列不会被 drain，会丢失自动推送）。
     *
     * <p>顺序：核对当前存档 → {@code setWorldActive(false)} → 清除会话 → 若启用 autoPush 且非离线跳过，
     * 则提交后台 {@code autoPush()}（core 内部会等待 session.lock 释放）。
     *
     * <p>即使本次世界不是经门禁放行进入的（例如 {@code autoPull=false} 或 Mixin 未生效），只要该存档经扫描
     * 判定为受管存档、且 {@code enabled && autoPush}，仍会在安全时机（本事件之后）自动提交推送。
     *
     * @param stoppedSaveDir 已停止世界的存档目录（来自 {@code server.getWorldPath(LevelResource.ROOT)}）
     */
    public void onWorldStopped(Path stoppedSaveDir) {
        if (stoppedSaveDir == null) {
            return;
        }
        Path stopped = stoppedSaveDir.toAbsolutePath().normalize();
        Path active;
        boolean offline = false;
        boolean tracked = false;
        synchronized (this) {
            active = this.activeSave;
            if (active != null) {
                tracked = active.equals(stopped) || active.toString().equalsIgnoreCase(stopped.toString());
                offline = this.offlineSession;
                if (!tracked) {
                    logWarn("服务器停止的存档与记录不一致：记录=" + active + "，实际=" + stopped + "；复位记录存档并继续处理实际存档");
                }
                try {
                    serviceForPath(active).setWorldActive(false);
                } catch (RuntimeException e) {
                    logWarn("复位 worldActive 失败：" + safe(e.getMessage()));
                }
                this.activeSave = null;
                this.worldSessionOpen = false;
                this.offlineSession = false;
            }
        }
        ScannedSave save = managedByDir(stopped);
        if (!tracked && save == null) {
            // 非受管存档（未受管/无 .git/公开禁写/探测失败）或不是通过受管门禁打开的世界：不自动推送。
            logInfo("服务器已停止：该存档不是受管存档或未经受管门禁（忽略自动推送）：" + stopped);
            return;
        }
        if (!tracked) {
            logInfo("服务器已停止：受管存档未经门禁跟踪（autoPull=false 或门禁未生效）；按 autoPush 配置处理：" + stopped);
        }
        String name = save != null ? save.name() : stopped.getFileName().toString();
        SyncSettings s = settings();
        if (offline && tracked) {
            chat(FeedbackKind.WARN, "[" + name + "] 本次为离线跳过进入，已跳过自动推送（避免扩大分叉）；"
                    + "如确认安全，可手动 /savesync push " + name);
            remember("[" + name + "] 退出世界（离线跳过，未自动推送）");
            return;
        }
        if (!s.enabled() || !s.autoPush()) {
            chat(FeedbackKind.INFO, "[" + name + "] 已退出世界；自动推送未启用（enabled=" + s.enabled()
                    + "，autoPush=" + s.autoPush() + "），可手动 /savesync push " + name);
            remember("[" + name + "] 退出世界（未启用自动推送）");
            return;
        }
        // task-13（lead 裁决）：本存档的独立 helper 已启动且仍存活 → 退出世界（回标题）时**不**做进程内 autoPush，
        // 由 helper 在游戏进程真正退出后提交推送；这样“旧游戏退出后 helper 仍在推送”的冲突场景才真实存在。
        // helper 未启动 / 已死 / 已被取消（终态）→ 继续走下面的进程内 autoPush 兜底。
        boolean helperAlive;
        try {
            helperAlive = isHelperStarted(stopped);
        } catch (RuntimeException e) {
            helperAlive = false;
        }
        if (helperAlive) {
            chat(FeedbackKind.INFO, "[" + name + "] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送"
                    + "（若 helper 异常退出，下次启动/退出仍会补推）。");
            remember("[" + name + "] 退出世界（交给独立 helper 在游戏进程退出后提交推送）");
            logInfo("退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；"
                    + "跳过进程内 autoPush：" + stopped);
            return;
        }
        chat(FeedbackKind.INFO, "[" + name + "] 世界已关闭，开始后台自动提交与推送…");
        submit("自动推送", stopped, () -> {
            PushResult result;
            try {
                SyncService service = serviceForPath(stopped);
                result = service.autoPush();
            } catch (Throwable t) {
                chat(FeedbackKind.ERROR, "[" + name + "] 自动推送异常：" + safe(t.getMessage())
                        + "。本地提交已保留，可稍后 /savesync retry " + name);
                remember("[" + name + "] 自动推送异常");
                return;
            }
            List<String> lines = SyncMessages.pushResult(save, result);
            if (result.success) {
                chat(FeedbackKind.SUCCESS, String.join("\n", lines));
                remember("[" + name + "] 退出后自动推送：" + (result.noChanges ? "无变化" : "成功"));
            } else {
                chat(FeedbackKind.ERROR, String.join("\n", lines));
                remember("[" + name + "] 退出后自动推送失败：" + result.errorCode + "（可 /savesync retry）");
            }
        });
    }

    // ------------------------------------------------------------------
    // 启动 / 退出
    // ------------------------------------------------------------------

    /**
     * 启动后台初始化：扫描所有存档；对受管存档尝试补推上次未完成的提交（重启自动 retry）。
     * 仅应在客户端环境调用（专用服务器无意义，会被主类跳过）。
     */
    public void start() {
        if (closed.get()) {
            return;
        }
        submit("启动扫描", null, () -> {
            SyncSettings s = settings();
            ScanSnapshot snapshot;
            try {
                snapshot = scanNow(s);
            } catch (RuntimeException e) {
                logError("启动扫描失败：" + safe(e.getMessage()));
                return;
            }
            logInfo("启动扫描完成：" + snapshot.summary());
            for (String warning : snapshot.warnings()) {
                logWarn("扫描告警：" + warning);
            }
            if (!s.enabled() || !s.autoPush()) {
                return;
            }
            for (ScannedSave save : snapshot.managedSaves()) {
                if (closed.get()) {
                    return;
                }
                try {
                    // task-13：外部旧游戏遗留的活跃 helper 可能正在提交/推送该存档 → 跳过启动补推，避免并发写。
                    HelperIpc.State bg = blockingHelperState(save);
                    if (bg != null) {
                        logInfo("启动补推跳过：后台 helper 正在处理该存档（"
                                + HelperConflict.summary(bg, System.currentTimeMillis()) + "）：[" + save.name() + "]");
                        continue;
                    }
                    // T14：存在未完成/取消待确认的分片推送 journal → 不自行补推；由用户进入该存档时的提示界面处理
                    // （继续推送 / 取消推送 / 继续取消）。
                    PushJournal.Plan jp = readPushJournal(save);
                    if (jp != null && jp.isUnfinished()) {
                        logInfo("启动补推跳过：存在未完成的分片推送记录（journal phase=" + jp.phase() + "；"
                                + PendingPush.summary(jp) + "）：[" + save.name()
                                + "]；请进入该存档时选择“继续推送并返回/取消推送/继续取消并返回”");
                        continue;
                    }
                    SyncStatus status = statusBlocking(save);
                    if (status != null && status.state == SyncState.AHEAD) {
                        int pushed = pushPendingBlocking(save);
                        if (pushed > 0) {
                            chat(FeedbackKind.SUCCESS, "[" + save.name() + "] 启动时已补推上次遗留的 "
                                    + pushed + " 个本地提交。");
                        }
                    }
                } catch (SyncException e) {
                    logWarn("启动补推 [" + save.name() + "] 未完成：" + e.code + " " + safe(e.getMessage()));
                    chat(FeedbackKind.WARN, "[" + save.name() + "] 启动补推未完成（" + e.code
                            + "），可稍后 /savesync retry " + save.name());
                } catch (RuntimeException e) {
                    logWarn("启动补推 [" + save.name() + "] 异常：" + safe(e.getMessage()));
                }
            }
        });
    }

    /**
     * JVM 退出钩子：最多等待后台任务 {@link #EXIT_WAIT_MILLIS} 毫秒，超时强制中断并关闭服务。
     * 未完成的 push 会保留本地提交，下次启动或手动 retry 补推。
     */
    private void onJvmShutdown() {
        if (!exiting.compareAndSet(false, true)) {
            return;
        }
        if (closed.get()) {
            return;
        }
        writeLogFile("INFO", "客户端退出：等待后台同步任务最多 " + EXIT_WAIT_MILLIS + " ms …");
        worker.shutdown();
        boolean finished = false;
        try {
            finished = worker.awaitTermination(EXIT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!finished) {
            writeLogFile("WARN", "退出等待超时：中断进行中的同步任务（本地提交保留，下次补推）");
            worker.shutdownNow();
            try {
                worker.awaitTermination(1500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeServices();
        writeLogFile("INFO", "SaveSync 已退出。");
    }

    /**
     * 主动关闭（测试/命令/客户端退出时使用）：中断 worker、关闭所有 core 服务，最多等待 3 秒。
     */
    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        worker.shutdownNow();
        try {
            worker.awaitTermination(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeServices();
        logInfo("SaveSync 运行时已关闭（未完成的本地提交保留，下次启动补推）。");
    }

    /**
     * 关闭所有缓存的 core 服务（幂等）。
     */
    private void closeServices() {
        for (ManagedService managed : services.values()) {
            try {
                managed.service().close();
            } catch (RuntimeException ignored) {
                // 关闭失败不阻塞退出。
            }
        }
        services.clear();
    }

    /**
     * 安全获取异常消息（脱敏；不含堆栈）。
     *
     * @param message 原始消息
     * @return 脱敏文本
     */
    private static String safe(String message) {
        if (message == null) {
            return "";
        }
        try {
            return Log.sanitize(message);
        } catch (RuntimeException e) {
            return message;
        }
    }
}
