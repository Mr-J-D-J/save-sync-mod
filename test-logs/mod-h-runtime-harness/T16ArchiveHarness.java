import dev.savesync.archive.ArchiveException;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveRemote;
import dev.savesync.archive.ArchiveStore;
import dev.savesync.helper.HelperIpc;
import dev.savesync.mod.ArchiveCommandPolicy;
import dev.savesync.mod.ArchiveGatePolicy;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.SyncSettings;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * T16 归档重开 mod 侧集成夹具（不启动真实 worker / 不触网 / 不碰 Structure-1；仅本地临时 git/本地 bare + 真实 ArchiveStore 文件）：
 * ① 预览：peekNextSeq/peekTagTemplate（SaveSync tagUser）与 runtime.archiveLocalSeq/NextSeq/TagPreview；
 * ② 真实 enqueueArchive(..., branch="archive-e2e") → op QUEUED/active → runtime.archiveOp/archiveActive/archiveActivityLabel；
 *    active op 即使 archive.enabled=false 仍应 Block；ArchiveCommandPolicy 拒绝（ALREADY_ARCHIVING/目标=当前世界/禁用等）；
 * ③ 活跃 op 时再次入队/startArchive 失败（ArchiveException 中文；runtime.startArchive ok=false,enqueued=false；不启动 worker）；
 * ④ worker.lock 持锁时 ensureArchiveWorker 不重复 spawn（alreadyAlive=true）；解锁后 workerAlive=false；
 * ⑤ 持有 fake worker 锁时 runtime.startArchive → enqueueArchive 成功 + ensureWorker 识别已有 worker → ok=true/workerStarted=false/workerAlreadyAlive=true；
 *    op 全阶段 QUEUED..FINALIZING 均 active/Block/phaseLabel；COMPLETED/FAILED/CANCELLED 终态解除 Block；再 startAdopt → mode=ADOPT →
 *    archiveActivityLabel 含“覆盖本地”；ADOPT 阶段推进→COMPLETED 解除。
 */
public final class T16ArchiveHarness {
    private static int pass = 0;
    private static int fail = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "E:/save-sync-mod-test/work/modh-runtime-harness");
        Path work = root.resolve("t16-run-" + System.currentTimeMillis());
        Files.createDirectories(work);
        System.out.println("HARNESS work=" + work);

        Path remote = work.resolve("remote.git");
        Path instance = work.resolve("instance");
        Path save = instance.resolve("saves").resolve("ArchiveWorld");
        Files.createDirectories(save.getParent());
        git(work, "init", "--bare", "--initial-branch=main", remote.toString());
        // 建本地存档仓并推到 bare（让扫描识别受管：origin == managedRemotes 项）
        git(save.getParent(), "init", "--initial-branch=main", save.toString());
        git(save, "config", "user.name", "SaveSync");
        git(save, "config", "user.email", "savesync@localhost");
        git(save, "config", "core.autocrlf", "false");
        Files.writeString(save.resolve("level.dat"), "seed-archive\n", StandardCharsets.UTF_8);
        git(save, "add", "-A");
        git(save, "commit", "-m", "seed");
        String remoteArg = remote.toAbsolutePath().toString().replace('\\', '/');
        git(save, "remote", "add", "origin", remoteArg);
        git(save, "push", "-u", "origin", "main");

        SyncSettings s = settings(true, 1800, "archive-e2e", List.of(remoteArg));
        SyncSettings sOff = settings(false, 1800, "archive-e2e", List.of(remoteArg));
        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        rt.scanNow(s);
        ScannedSave sc = rt.currentScan().managedSaves().stream().filter(x -> x.name().equals("ArchiveWorld")).findFirst().orElse(null);
        check("0.1 受管存档被扫描到（origin 命中 managedRemotes）", sc != null && sc.managed(), sc == null ? "null" : sc.entry().reason);
        if (sc == null) {
            finish(rt);
            return;
        }
        check("0.2 archiveWorkerLogFile = <gameDir>/logs/savesync-archive.log",
                rt.archiveWorkerLogFile().equals(instance.toAbsolutePath().normalize().resolve("logs").resolve("savesync-archive.log")));

        // ---- 1. 预览 ----
        check("1.1 初始 localSeq=0", rt.archiveLocalSeq(sc) == 0, String.valueOf(rt.archiveLocalSeq(sc)));
        check("1.2 初始 nextSeq=0（peekNextSeq）", rt.archiveNextSeq(sc) == 0, String.valueOf(rt.archiveNextSeq(sc)));
        String tpl = rt.archiveTagPreview(sc);
        check("1.3 tag 预览格式 <seq>-<C_sha>-SaveSync-<yyyy-MM-dd-HH.mm>", tpl != null && tpl.startsWith("0-<C_sha>-SaveSync-"),
                String.valueOf(tpl));
        check("1.4 ArchiveRemote.readLocalSeq=0（缺失不抛）", ArchiveRemote.readLocalSeq(save) == 0);

        // ---- 2. 真实 enqueueArchive（branch=archive-e2e）→ op 文件/active/Block ----
        ArchiveOp op0 = ArchiveStore.enqueueArchive(instance, save, "ArchiveWorld", "archive-e2e");
        check("2.1 enqueueArchive → QUEUED/active", op0 != null && ArchiveOp.PHASE_QUEUED.equals(op0.phase()) && op0.active(),
                op0 == null ? "null" : op0.phase());
        check("2.2 op 记录 mode=ARCHIVE、branch=archive-e2e、seq=0", ArchiveOp.MODE_ARCHIVE.equals(op0.mode())
                && "archive-e2e".equals(op0.branch()) && op0.seq() == 0, op0.mode() + "/" + op0.branch() + "/" + op0.seq());
        ArchiveOp read = rt.archiveOp(sc);
        check("2.3 runtime.archiveOp 读到真实 op（QUEUED）", read != null && ArchiveOp.PHASE_QUEUED.equals(read.phase()));
        check("2.4 runtime.archiveActive=true", rt.archiveActive(sc));
        String label = rt.archiveActivityLabel(save);
        check("2.5 archiveActivityLabel 含“归档重开中（排队”", label != null && label.contains("归档重开中") && label.contains("排队"), String.valueOf(label));
        check("2.6 ArchiveGatePolicy.shouldBlock(active)=true", ArchiveGatePolicy.shouldBlock(read));
        check("2.7 活跃 op 在 archive.enabled=false 下仍 Block", ArchiveGatePolicy.shouldBlock(read)
                && !ArchiveGatePolicy.shouldPrecheck(false, true), "enabled=false 仍须 Block active op");
        check("2.8 命令校验：archive.enabled=false → DISABLED",
                ArchiveCommandPolicy.check(false, true, true, true, true, false, true, false, false) == ArchiveCommandPolicy.Error.DISABLED);
        check("2.9 命令校验：目标有活跃 op → ALREADY_ARCHIVING",
                ArchiveCommandPolicy.check(true, true, true, true, true, false, true, false, false) == ArchiveCommandPolicy.Error.ALREADY_ARCHIVING);
        check("2.10 命令校验：目标=当前世界 → TARGET_IS_CURRENT_WORLD",
                ArchiveCommandPolicy.check(true, true, true, true, true, true, false, false, false) == ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD);
        // runtime.settings 来自 supplier s（启用）；archive.enabled=false 下的命令拒绝见 2.8 纯逻辑；这里测活跃 op 重复入队：
        SaveSyncRuntime.ArchiveStartResult dup = rt.startArchive(sc);
        check("2.12 已有活跃 op 时 runtime.startArchive → ok=false,enqueued=false（中文消息，不 spawn worker）",
                !dup.ok() && !dup.enqueued() && dup.message() != null && !dup.message().isBlank()
                        && !rt.archiveWorkerAlive(), dup.message());

        // ---- 3. worker.lock 持锁 → ensureArchiveWorker 不重复启动 ----
        Path lockFile = ArchiveStore.workerLockFile(instance);
        Files.createDirectories(lockFile.getParent());
        Files.writeString(lockFile, "999999\n" + System.currentTimeMillis() + "\n", StandardCharsets.UTF_8);
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = ch.tryLock();
            check("3.1 测试持锁时 ArchiveStore.workerAlive=true", lock != null && ArchiveStore.workerAlive(instance));
            check("3.2 测试持锁时 runtime.archiveWorkerAlive=true", rt.archiveWorkerAlive());
            SaveSyncRuntime.EnsureWorkerResult w = rt.ensureArchiveWorker(s);
            check("3.3 ensureArchiveWorker 已有活 worker → ok=true,started=false,alreadyAlive=true（不重复 spawn）",
                    w.ok() && !w.started() && w.alreadyAlive(), w.message());
            check("3.4 未生成 worker 日志（未 spawn）", !Files.exists(rt.archiveWorkerLogFile()));
            if (lock != null) {
                lock.release();
            }
        }

        // ---- 4. 终态解除 + 各阶段 active 判定（直接 ArchiveStore.write 模拟 worker 推进） ----
        ArchiveOp cur = ArchiveStore.read(instance, save);
        for (String p : List.of(ArchiveOp.PHASE_PREPARING, ArchiveOp.PHASE_UPLOADING_CHUNKS, ArchiveOp.PHASE_UPLOADING_CHUNKS,
                ArchiveOp.PHASE_DISPATCHED, ArchiveOp.PHASE_WAITING_RELEASE, ArchiveOp.PHASE_RELEASE_READY,
                ArchiveOp.PHASE_FORCE_PUSHING, ArchiveOp.PHASE_FINALIZING)) {
            cur = cur.with("phase", p);
            ArchiveStore.write(instance, cur);
            boolean act = rt.archiveActive(sc);
            String l = rt.archiveActivityLabel(save);
            check("4.1 阶段 " + p + " → active/Block/label", act && ArchiveGatePolicy.shouldBlock(rt.archiveOp(sc))
                    && l != null && l.contains("归档重开中"), String.valueOf(l));
        }
        cur = cur.with("phase", ArchiveOp.PHASE_COMPLETED);
        ArchiveStore.write(instance, cur);
        check("4.2 COMPLETED → inactive（不再 Block），label=null", !rt.archiveActive(sc) && rt.archiveActivityLabel(save) == null
                && !ArchiveGatePolicy.shouldBlock(rt.archiveOp(sc)));
        // FAILED / CANCELLED 同样终态
        ArchiveStore.write(instance, cur.with("phase", ArchiveOp.PHASE_FAILED));
        check("4.3 FAILED → inactive", !rt.archiveActive(sc));
        ArchiveStore.write(instance, cur.with("phase", ArchiveOp.PHASE_CANCELLED));
        check("4.4 CANCELLED → inactive", !rt.archiveActive(sc));

        // ---- 5. 持锁时 startArchive 成功路径（真实 enqueue + ensureWorker 识别已活 worker，不 spawn） ----
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = ch.tryLock();
            check("5.1 再次持锁 workerAlive=true", lock != null && rt.archiveWorkerAlive());
            SaveSyncRuntime.ArchiveStartResult ok = rt.startArchive(sc);
            check("5.2 startArchive（持锁）→ ok=true,enqueued=true,workerAlreadyAlive=true,workerStarted=false",
                    ok.ok() && ok.enqueued() && ok.workerAlreadyAlive() && !ok.workerStarted(), ok.message());
            check("5.3 startArchive 后 op 活跃（QUEUED）", ok.op() != null && ok.op().active() && rt.archiveActive(sc));
            check("5.4 startArchive 未 spawn 真实 worker（无 archive 日志）", !Files.exists(rt.archiveWorkerLogFile()));
            // 该 op 清理为 COMPLETED
            ArchiveOp opNew = ArchiveStore.read(instance, save);
            ArchiveStore.write(instance, opNew.with("phase", ArchiveOp.PHASE_COMPLETED));
            if (lock != null) {
                lock.release();
            }
        }
        check("5.5 解锁后 workerAlive=false", !ArchiveStore.workerAlive(instance));

        // ---- 6. ADOPT：enqueueAdopt(..., branch) → mode=ADOPT → 覆盖本地 label → active → COMPLETED 解除 ----
        String remoteSha = "0123456789abcdef0123456789abcdef01234567";
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = ch.tryLock();
            SaveSyncRuntime.ArchiveStartResult adopt = rt.startAdopt(sc, 7, remoteSha);
            check("6.1 startAdopt（持锁）→ ok=true,enqueued=true,workerAlreadyAlive=true",
                    adopt.ok() && adopt.enqueued() && adopt.workerAlreadyAlive(), adopt.message());
            ArchiveOp aop = rt.archiveOp(sc);
            check("6.2 ADOPT op：mode=ADOPT、remoteSeq=7、remoteMainSha=…4567、branch=archive-e2e",
                    aop != null && ArchiveOp.MODE_ADOPT.equals(aop.mode()) && aop.remoteSeq() == 7
                            && remoteSha.equals(aop.remoteMainSha()) && "archive-e2e".equals(aop.branch()),
                    aop == null ? "null" : aop.mode() + "/" + aop.remoteSeq() + "/" + aop.remoteMainSha() + "/" + aop.branch());
            String al = rt.archiveActivityLabel(save);
            check("6.3 ADOPT 活跃 label 含“覆盖本地”与“排队”", al != null && al.contains("覆盖本地") && al.contains("排队"), String.valueOf(al));
            check("6.4 ADOPT 活跃 → Block（即使 archive.enabled=false）",
                    ArchiveGatePolicy.shouldBlock(aop) && ArchiveGatePolicy.shouldBlock(rt.archiveOp(sc)));
            check("6.5 命令校验：ADOPT 活跃 → ALREADY_ARCHIVING",
                    ArchiveCommandPolicy.check(true, true, true, true, true, false, true, false, false) == ArchiveCommandPolicy.Error.ALREADY_ARCHIVING);
            ArchiveStore.write(instance, aop.with("phase", ArchiveOp.PHASE_FINALIZING));
            check("6.6 ADOPT FINALIZING 仍 active", rt.archiveActive(sc));
            ArchiveStore.write(instance, aop.with("phase", ArchiveOp.PHASE_COMPLETED));
            check("6.7 ADOPT COMPLETED → inactive/label=null", !rt.archiveActive(sc) && rt.archiveActivityLabel(save) == null);
            if (lock != null) {
                lock.release();
            }
        }

        // ---- 7. 真实 ArchiveStore 文件位置/本地 seq/错误消息 ----
        check("7.1 op 文件在 <gameDir>/config/savesync/archive/<repoKey>.op.json",
                Files.isRegularFile(ArchiveStore.opFile(instance, save))
                        && ArchiveStore.opFile(instance, save).startsWith(instance.resolve("config").resolve("savesync").resolve("archive")));
        check("7.2 无 op 的存档 ArchiveStore.read=null", ArchiveStore.read(instance, instance.resolve("saves").resolve("NoSuch")) == null);
        boolean threw = false;
        try {
            ArchiveStore.enqueueAdopt(instance, save, "ArchiveWorld", -1, remoteSha, "archive-e2e");
        } catch (ArchiveException e) {
            threw = e.getMessage() != null && !e.getMessage().isBlank();
        }
        check("7.3 非法 ADOPT（remoteSeq=-1）抛 ArchiveException（中文消息）", threw);
        boolean threwDup = false;
        try {
            // 上一 op 已 COMPLETED → 本次 fresh 入队成功（新 op 覆盖为 QUEUED）；随后立即再次入队必须被拒（已有 active op）。
            ArchiveStore.enqueueArchive(instance, save, "ArchiveWorld", "archive-e2e");
            ArchiveStore.enqueueArchive(instance, save, "ArchiveWorld", "archive-e2e");
        } catch (ArchiveException e) {
            threwDup = e.getMessage() != null && !e.getMessage().isBlank();
        }
        check("7.4 活跃 op 存在时再次 enqueueArchive 抛 ArchiveException（中文；runtime 捕获转红字）", threwDup);
        ArchiveOp lastOp = ArchiveStore.read(instance, save);
        if (lastOp != null && lastOp.active()) {
            ArchiveStore.write(instance, lastOp.with("phase", ArchiveOp.PHASE_COMPLETED));
        }
        check("7.5 测试收尾：末个 op 置 COMPLETED → inactive", !rt.archiveActive(sc));

        finish(rt);
    }

    private static SyncSettings settings(boolean archiveEnabled, int chunkTimeout, String branch, List<String> managed) {
        return new SyncSettings(
                true, true, true, true,
                branch,
                managed, List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                300, 1800, 40, 20, 512, 1500, List.of(),
                true, true, false,
                20, true, 15, 3600,
                archiveEnabled, chunkTimeout);
    }

    private static void finish(SaveSyncRuntime rt) throws Exception {
        try {
            rt.shutdown();
        } catch (Throwable ignored) {
        }
        Thread.sleep(200L);
        System.out.println("SUMMARY pass=" + pass + " fail=" + fail);
        for (String f : failures) {
            System.out.println("FAILED: " + f);
        }
        System.exit(fail == 0 ? 0 : 1);
    }

    private static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            String d = detail == null ? "" : detail.replace('\n', ' ').replace('\r', ' ');
            if (d.length() > 360) {
                d = d.substring(0, 360) + "…";
            }
            failures.add(name + (d.isEmpty() ? "" : " :: " + d));
            System.out.println("[FAIL] " + name + (d.isEmpty() ? "" : " :: " + d));
        }
    }

    private static String git(Path cwd, String... args) throws Exception {
        String[] full = new String[args.length + 1];
        full[0] = "git";
        System.arraycopy(args, 0, full, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(full);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("git failed rc=" + rc + ": " + String.join(" ", args) + "\n" + out);
        }
        return out.trim();
    }

    private T16ArchiveHarness() {
    }
}
