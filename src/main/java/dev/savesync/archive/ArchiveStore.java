package dev.savesync.archive;

import dev.savesync.core.Log;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 归档重开操作状态存储（{@code docs/ARCHIVE-REOPEN.md §1/§7}）。
 *
 * <p>目录：{@code <gameDir>/config/savesync/archive/}；每存档一个 {@code <repoKey>.op.json}
 * （repoKey 复用 {@link HelperIpc#repoKey(Path)}；文件名/字段永不含 token/凭据）；worker 锁
 * {@code <stateDir>/worker.lock}（纯文本：第 1 行 worker pid，第 2 行获取锁的 epoch ms）。</p>
 *
 * <p>读写均原子（临时文件 + ATOMIC_MOVE/回退 REPLACE）；{@link #read} 缺失/损坏返回 null（不抛）；
 * {@link #list} 按 {@code createdAtMs} 升序（同值按文件名），含终态 op——模组自行用 {@link ArchiveOp#active()}
 * 过滤。写操作（{@link #write}/{@link #enqueueArchive}/{@link #enqueueAdopt}）抛 {@link ArchiveException}。</p>
 *
 * <p><b>enqueue 校验（本地、不联网）</b>：saveDir 存在且含 git 仓库；同一存档无 active op；无活跃 helper
 * （{@code state.json} 非终态且 helperPid 存活）；无未完成 push journal（{@code PushJournal.isUnfinished}）。
 * 归档的 seq 预留 = {@code max(本地 seq 文件, 旧 op 的 reservedSeq/seq)}；ADOPT 的 seq=远端 seq。
 * <b>受管/远端祖先/clean/session.lock/helper/journal 的最终复核由 worker PREPARING 再做</b>（enqueue 不联网）。</p>
 */
public final class ArchiveStore {
    /** worker.lock 文件名。 */
    public static final String WORKER_LOCK_NAME = "worker.lock";
    /** 日志文件名（相对 {@code <gameDir>/logs}）。 */
    public static final String LOG_NAME = "savesync-archive.log";
    /** op 文件后缀。 */
    public static final String OP_SUFFIX = ".op.json";
    /** 默认 chunk 上传分片字节上限（256 MiB）。 */
    public static final long DEFAULT_CHUNK_BYTES = 256L * 1024L * 1024L;
    /** 默认 release 附件目标大小（MiB；1800 MiB，&lt;2GiB）。 */
    public static final int DEFAULT_PART_MIB = 1800;
    /** 默认 workflow 文件名。 */
    public static final String DEFAULT_WORKFLOW = ArchiveNaming.DEFAULT_WORKFLOW;

    private ArchiveStore() {
    }

    // ------------------------------------------------------------------
    // 路径
    // ------------------------------------------------------------------

    /**
     * 归档操作状态目录：{@code <gameDir>/config/savesync/archive}（绝对规范化；不创建）。
     *
     * @param gameDir 游戏实例目录
     * @return stateDir
     */
    public static Path stateDir(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("config").resolve("savesync").resolve("archive");
    }

    /**
     * worker 锁文件：{@code <stateDir>/worker.lock}。
     *
     * @param gameDir 游戏实例目录
     * @return 锁文件路径
     */
    public static Path workerLockFile(Path gameDir) {
        return stateDir(gameDir).resolve(WORKER_LOCK_NAME);
    }

    /**
     * worker 默认日志：{@code <gameDir>/logs/savesync-archive.log}。
     *
     * @param gameDir 游戏实例目录
     * @return 日志文件路径
     */
    public static Path workerLogFile(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("logs").resolve(LOG_NAME);
    }

    /**
     * 备份根目录（ADOPT）：{@code <gameDir>/savesync-archive-backups}。
     *
     * @param gameDir 游戏实例目录
     * @return 目录
     */
    public static Path backupsDir(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("savesync-archive-backups");
    }

    /**
     * 克隆临时根目录（ADOPT）：{@code <gameDir>/savesync-archive-tmp}。
     *
     * @param gameDir 游戏实例目录
     * @return 目录
     */
    public static Path tmpDir(Path gameDir) {
        return gameDir.toAbsolutePath().normalize().resolve("savesync-archive-tmp");
    }

    /**
     * 该存档的 op 文件：{@code <stateDir>/<repoKey>.op.json}。
     *
     * @param gameDir      游戏实例目录
     * @param repoOrSaveDir 存档根（绝对路径）
     * @return op 文件
     */
    public static Path opFile(Path gameDir, Path repoOrSaveDir) {
        return stateDir(gameDir).resolve(HelperIpc.repoKey(repoOrSaveDir) + OP_SUFFIX);
    }

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    /**
     * 读取该存档的 op（缺失/损坏/非法 → null；不抛）。
     *
     * @param gameDir       游戏实例目录
     * @param repoOrSaveDir 存档根
     * @return op 或 null
     */
    public static ArchiveOp read(Path gameDir, Path repoOrSaveDir) {
        if (gameDir == null || repoOrSaveDir == null) {
            return null;
        }
        return readFile(opFile(gameDir, repoOrSaveDir));
    }

    /**
     * 按文件读取 op（缺失/损坏/非法 phase → null；不抛）。
     *
     * @param opFile op 文件
     * @return op 或 null
     */
    public static ArchiveOp readFile(Path opFile) {
        try {
            Map<String, Object> m = HelperIpc.readJsonMap(opFile);
            if (m == null) {
                return null;
            }
            Object phase = m.get("phase");
            Object mode = m.get("mode");
            Object repoPath = m.get("repoPath");
            if (!(phase instanceof String) || !ArchiveOp.PHASES.contains(phase)) {
                return null;
            }
            if (!(mode instanceof String) || !(ArchiveOp.MODE_ARCHIVE.equals(mode) || ArchiveOp.MODE_ADOPT.equals(mode))) {
                return null;
            }
            if (!(repoPath instanceof String) || ((String) repoPath).isBlank()) {
                return null;
            }
            return new ArchiveOp(m);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 列出 stateDir 下全部合法 op（含终态；按 {@code createdAtMs} 升序，再按文件名；损坏文件忽略）。
     *
     * @param gameDir 游戏实例目录
     * @return 有序列表（非 null）
     */
    public static List<ArchiveOp> list(Path gameDir) {
        List<ArchiveOp> out = new ArrayList<>();
        Path dir = stateDir(gameDir);
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> files = new ArrayList<>();
            s.filter(p -> p.getFileName().toString().endsWith(OP_SUFFIX)).forEach(files::add);
            files.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path f : files) {
                ArchiveOp op = readFile(f);
                if (op != null) {
                    out.add(op);
                }
            }
        } catch (IOException ignored) {
            // 读取目录失败按空处理（不抛）。
        }
        out.sort(Comparator.comparingLong(ArchiveOp::createdAtMs)
                .thenComparing(a -> a.runId() == null ? "" : a.runId()));
        return out;
    }

    /**
     * 列出非终态（active）op（按 createdAtMs 升序；worker 队列顺序）。
     *
     * @param gameDir 游戏实例目录
     * @return active 列表
     */
    public static List<ArchiveOp> listActive(Path gameDir) {
        List<ArchiveOp> out = new ArrayList<>();
        for (ArchiveOp op : list(gameDir)) {
            if (op.active()) {
                out.add(op);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    /**
     * 原子写 op（自动建目录；不含 token；updatedAtMs 由调用方设置；写入前脱敏 failureReason/message 的敏感模式）。
     *
     * @param gameDir 游戏实例目录
     * @param op      操作
     * @throws ArchiveException 写入失败
     */
    public static void write(Path gameDir, ArchiveOp op) throws ArchiveException {
        if (gameDir == null || op == null) {
            throw new ArchiveException("写入归档操作状态失败：参数为空");
        }
        Map<String, Object> m = new LinkedHashMap<>(op.toMap());
        Object fr = m.get("failureReason");
        if (fr instanceof String s) {
            m.put("failureReason", Log.truncate(Log.sanitize(s), 500));
        }
        Object msg = m.get("message");
        if (msg instanceof String s) {
            m.put("message", Log.truncate(Log.sanitize(s), 500));
        }
        try {
            HelperIpc.writeJsonAtomic(opFile(gameDir, Path.of(op.repoPath())), m);
        } catch (IOException | RuntimeException ex) {
            throw new ArchiveException("写入归档操作状态失败：" + ex.getClass().getSimpleName(), ex);
        }
    }

    // ------------------------------------------------------------------
    // 入队
    // ------------------------------------------------------------------

    /**
     * 入队一个归档（ARCHIVE）操作：{@code QUEUED}，预留 seq = {@code max(本地 seq, 旧 op reserved/seq)}。
     * 本地校验：saveDir 存在且为 git 仓库、无 active op、无活跃 helper、无未完成 push journal。
     * 不联网、不校验 remote allowlist/ancestry/clean（worker PREPARING 复核并可能置 FAILED）。
     *
     * @param gameDir 游戏实例目录
     * @param saveDir 存档根（绝对路径）
     * @param saveName 存档名（展示/备份命名）
     * @return 已写入的 QUEUED op
     * @throws ArchiveException 校验失败/写入失败（中文消息可直接显示）
     */
    public static ArchiveOp enqueueArchive(Path gameDir, Path saveDir, String saveName) throws ArchiveException {
        return enqueueArchive(gameDir, saveDir, saveName, null);
    }

    /**
     * 同 {@link #enqueueArchive(Path, Path, String)}，可显式指定目标分支（null → 从存档当前分支检测，默认 main）。
     *
     * @param gameDir  游戏实例目录
     * @param saveDir  存档根（绝对路径）
     * @param saveName 存档名
     * @param branch   目标分支（可 null）
     * @return 已写入的 QUEUED op
     * @throws ArchiveException 校验失败/写入失败
     */
    public static ArchiveOp enqueueArchive(Path gameDir, Path saveDir, String saveName, String branch) throws ArchiveException {
        Path save = requireSaveDir(gameDir, saveDir);
        String name = requireSaveName(saveDir, saveName);
        checkNoActiveOp(gameDir, save);
        checkNoActiveHelperOrJournal(gameDir, save);
        ArchiveOp old = read(gameDir, save);
        int rootSeq = ArchiveRemote.readLocalSeq(save);
        int reserved = rootSeq;
        if (old != null) {
            reserved = Math.max(reserved, Math.max(old.reservedSeq(), old.seq()));
        }
        long now = System.currentTimeMillis();
        String rid = UUID.randomUUID().toString();
        String br = branch == null || branch.isBlank() ? detectBranch(save) : branch.trim();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", 1);
        m.put("repoKey", HelperIpc.repoKey(save));
        m.put("repoPath", save.toString());
        m.put("saveName", name);
        m.put("mode", ArchiveOp.MODE_ARCHIVE);
        m.put("phase", ArchiveOp.PHASE_QUEUED);
        m.put("seq", reserved);
        m.put("reservedSeq", reserved);
        m.put("branch", br);
        m.put("runId", rid);
        m.put("localSeqBefore", rootSeq);
        m.put("partMib", DEFAULT_PART_MIB);
        m.put("chunkBytes", DEFAULT_CHUNK_BYTES);
        m.put("workflow", DEFAULT_WORKFLOW);
        m.put("createdAtMs", now);
        m.put("updatedAtMs", now);
        m.put("message", "已确认归档重开，等待后台 worker 处理");
        ArchiveOp op = new ArchiveOp(m);
        write(gameDir, op);
        return op;
    }

    /**
     * 入队一个采纳（ADOPT）操作：{@code QUEUED}，seq=远端 seq；旧本地 seq 记录在 {@code localSeqBefore}。
     * 本地校验同 enqueue：无 active op、无活跃 helper、无未完成 push journal。
     *
     * @param gameDir       游戏实例目录
     * @param saveDir       旧本地存档根（绝对路径）
     * @param saveName      存档名
     * @param remoteSeq     远端归档序号（≥0）
     * @param remoteMainSha 远端 main SHA（40 位 hex）
     * @return 已写入的 QUEUED op
     * @throws ArchiveException 校验失败/写入失败
     */
    public static ArchiveOp enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq, String remoteMainSha)
            throws ArchiveException {
        return enqueueAdopt(gameDir, saveDir, saveName, remoteSeq, remoteMainSha, null);
    }

    /**
     * 同 {@link #enqueueAdopt(Path, Path, String, int, String)}，可显式指定分支。
     *
     * @param gameDir       游戏实例目录
     * @param saveDir       旧本地存档根
     * @param saveName      存档名
     * @param remoteSeq     远端归档序号
     * @param remoteMainSha 远端 main SHA
     * @param branch        目标分支（可 null → 检测/默认 main）
     * @return 已写入的 QUEUED op
     * @throws ArchiveException 校验失败/写入失败
     */
    public static ArchiveOp enqueueAdopt(Path gameDir, Path saveDir, String saveName, int remoteSeq, String remoteMainSha,
                                         String branch) throws ArchiveException {
        Path save = requireSaveDir(gameDir, saveDir);
        String name = requireSaveName(saveDir, saveName);
        if (remoteSeq < 0) {
            throw new ArchiveException("入队 ADOPT 失败：远端归档序号非法（" + remoteSeq + "）");
        }
        if (remoteMainSha == null || !remoteMainSha.trim().matches("[0-9a-f]{40}")) {
            throw new ArchiveException("入队 ADOPT 失败：远端 main SHA 非法（应为 40 位小写 hex）");
        }
        checkNoActiveOp(gameDir, save);
        checkNoActiveHelperOrJournal(gameDir, save);
        long now = System.currentTimeMillis();
        String rid = UUID.randomUUID().toString();
        String br = branch == null || branch.isBlank() ? detectBranch(save) : branch.trim();
        int localSeq = ArchiveRemote.readLocalSeq(save);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", 1);
        m.put("repoKey", HelperIpc.repoKey(save));
        m.put("repoPath", save.toString());
        m.put("saveName", name);
        m.put("mode", ArchiveOp.MODE_ADOPT);
        m.put("phase", ArchiveOp.PHASE_QUEUED);
        m.put("seq", remoteSeq);
        m.put("reservedSeq", remoteSeq);
        m.put("remoteSeq", remoteSeq);
        m.put("remoteMainSha", remoteMainSha.trim());
        m.put("targetSha", remoteMainSha.trim());
        m.put("branch", br);
        m.put("runId", rid);
        m.put("localSeqBefore", localSeq);
        m.put("workflow", DEFAULT_WORKFLOW);
        m.put("createdAtMs", now);
        m.put("updatedAtMs", now);
        m.put("message", "已确认采纳远端归档，等待后台 worker 处理");
        ArchiveOp op = new ArchiveOp(m);
        write(gameDir, op);
        return op;
    }

    // ------------------------------------------------------------------
    // 预览/状态辅助（模组 UI/launcher 用）
    // ------------------------------------------------------------------

    /**
     * 预览下一次归档将预留的序号：{@code max(本地 seq 文件, 现有 op 的 reservedSeq/seq)}（不联网、不写文件）。
     *
     * @param gameDir 游戏实例目录
     * @param saveDir 存档根
     * @return 序号（≥0）
     */
    public static int peekNextSeq(Path gameDir, Path saveDir) {
        int root = ArchiveRemote.readLocalSeq(saveDir);
        ArchiveOp old = gameDir == null ? null : read(gameDir, saveDir);
        if (old != null) {
            root = Math.max(root, Math.max(old.reservedSeq(), old.seq()));
        }
        return root;
    }

    /**
     * tag 预览模板：{@code <seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>}（{@code C_sha} 与时间由 worker 在构造 C 时确定；
     * tagUser 取当前 {@code git config user.name} 规范化，缺省 {@code SaveSync}）。
     *
     * @param gameDir 游戏实例目录
     * @param saveDir 存档根
     * @return 预览串（如 {@code 0-<C_sha>-SaveSync-2026-12-30-21.30}）
     */
    public static String peekTagTemplate(Path gameDir, Path saveDir) {
        int seq = peekNextSeq(gameDir, saveDir);
        String user = ArchiveNaming.sanitizeUser(gitConfigUser(saveDir));
        return seq + "-<C_sha>-" + user + "-" + ArchiveNaming.formatTagTime(System.currentTimeMillis());
    }

    /**
     * 判断是否有活跃 worker：尝试对 {@code worker.lock} 加独占锁——能拿到说明当前无活 worker（立即释放返回 false）；
     * 拿不到（被占用/本 JVM 已持有）说明有活 worker 返回 true。不抛异常。
     *
     * @param gameDir 游戏实例目录
     * @return 有活 worker 返回 true
     */
    public static boolean workerAlive(Path gameDir) {
        if (gameDir == null) {
            return false;
        }
        Path lock = workerLockFile(gameDir);
        if (!Files.isRegularFile(lock)) {
            return false;
        }
        try {
            Files.createDirectories(lock.getParent());
            try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock l = ch.tryLock()) {
                return l == null;
            }
        } catch (OverlappingFileLockException ex) {
            return true;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * 读取 {@code worker.lock} 中的 worker pid（第 1 行；缺失/非法/无锁文件 → -1）。
     *
     * @param gameDir 游戏实例目录
     * @return pid 或 -1
     */
    public static long workerPid(Path gameDir) {
        if (gameDir == null) {
            return -1L;
        }
        try {
            Path lock = workerLockFile(gameDir);
            if (!Files.isRegularFile(lock)) {
                return -1L;
            }
            String text = Files.readString(lock, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return -1L;
            }
            String first = text.split("\\R")[0].trim();
            long pid = Long.parseLong(first);
            return pid > 0 ? pid : -1L;
        } catch (IOException | RuntimeException ex) {
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 内部校验/工具
    // ------------------------------------------------------------------

    private static Path requireSaveDir(Path gameDir, Path saveDir) throws ArchiveException {
        if (gameDir == null || saveDir == null) {
            throw new ArchiveException("入队失败：存档路径为空");
        }
        Path save = saveDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(save)) {
            throw new ArchiveException("入队失败：存档目录不存在（" + save + "）");
        }
        if (!Files.isDirectory(save.resolve(".git"))) {
            throw new ArchiveException("入队失败：目标不是 git 仓库/受管存档（无 .git）：" + save);
        }
        return save;
    }

    private static String requireSaveName(Path saveDir, String saveName) {
        if (saveName != null && !saveName.isBlank()) {
            return saveName.trim();
        }
        Path fn = saveDir.toAbsolutePath().normalize().getFileName();
        return fn == null ? "save" : fn.toString();
    }

    private static void checkNoActiveOp(Path gameDir, Path save) throws ArchiveException {
        ArchiveOp old = read(gameDir, save);
        if (old != null && old.active()) {
            throw new ArchiveException("入队失败：该存档已有进行中的归档操作（" + old.phase() + "，seq=" + old.seq() + "）");
        }
    }

    /**
     * 本地校验活跃 helper / 未完成 push journal（不联网）。
     *
     * @param gameDir 游戏实例目录
     * @param save    存档根
     * @throws ArchiveException 活跃 helper 或未完成 journal
     */
    public static void checkNoActiveHelperOrJournal(Path gameDir, Path save) throws ArchiveException {
        String key = HelperIpc.repoKey(save);
        HelperIpc.State st = HelperIpc.readState(HelperIpc.helpersDir(gameDir), key);
        if (st != null && !st.isFinal() && isPidAlive(st.helperPid())) {
            throw new ArchiveException("入队失败：该存档有正在运行的后台同步 helper（phase=" + st.phase() + "），请等待其结束");
        }
        PushJournal.Plan plan = PushJournal.readForRepo(save);
        if (PushJournal.isUnfinished(plan)) {
            throw new ArchiveException("入队失败：该存档有未完成的分片推送（journal=" + plan.phase()
                    + "，pending=" + plan.pendingBatches() + "），请先完成/取消后台推送");
        }
    }

    private static boolean isPidAlive(long pid) {
        if (pid <= 0) {
            return false;
        }
        try {
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 检测存档当前分支（{@code git symbolic-ref --short HEAD}；失败回退 main）。
     *
     * @param save 存档根
     * @return 分支名
     */
    static String detectBranch(Path save) {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "-C", save.toString(), "symbolic-ref", "--short", "HEAD");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (java.io.InputStream in = p.getInputStream()) {
                String out = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0 && !out.isEmpty()
                        && out.matches("[A-Za-z0-9._/-]+")) {
                    return out;
                }
            }
            p.destroyForcibly();
        } catch (IOException | RuntimeException ex) {
            // 回退 main。
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return "main";
    }

    /**
     * 读取存档仓 {@code git config user.name}（失败/空 → null）。
     *
     * @param save 存档根
     * @return user.name 或 null
     */
    static String gitConfigUser(Path save) {
        if (save == null) {
            return null;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "-C", save.toString(), "config", "--get", "user.name");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (java.io.InputStream in = p.getInputStream()) {
                String out = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0 && !out.isEmpty()) {
                    return out;
                }
            }
            p.destroyForcibly();
        } catch (IOException | RuntimeException ex) {
            // 忽略。
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return null;
    }
}
