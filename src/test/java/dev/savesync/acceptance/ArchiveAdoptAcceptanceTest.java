package dev.savesync.acceptance;

import dev.savesync.archive.ArchiveException;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveRemote;
import dev.savesync.archive.ArchiveStore;
import dev.savesync.helper.HelperIpc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static dev.savesync.acceptance.ArchiveReopenSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * T17 归档重开独立验收：ADOPT（其他设备采纳远端归档）。
 *
 * <p>场景：远端 main = 单提交 root C + seq=5（新设备归档后）；本地旧设备 = 旧历史 2 提交 + seq=1。
 * 验证：备份旧目录→clone 新 main→替换→HEAD/seq/clean；校验失败/中断时旧存档不被破坏或可从备份恢复；
 * 从持久化 stage（CLONED / BACKED_UP）续跑；全程 target 被 active op 判断为进行中（ArchiveStore.read(...).active()）。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("E. 归档重开 ADOPT：备份/替换/校验失败保护/中断续跑/从持久化子阶段恢复")
class ArchiveAdoptAcceptanceTest extends AcceptanceTestBase {

    private static final String OLD_LEVEL = "old-local-level-1\n";
    private static final String OLD_REGION = "old-region-data\n";
    private static final String OLD_EXTRA = "old-extra-commit-file\n";
    private static final String REMOTE_LEVEL = "remote-new-level-5\n";
    private static final int REMOTE_SEQ = 5;
    private static final int LOCAL_SEQ = 1;

    /** ADOPT 夹具：bare 的 main=C（root, seq=5）；本地存档旧历史 2 提交 + seq=1（与远端不同源）。 */
    record AdoptFixture(Path caseDir, Path gameDir, Path bare, Path saveDir, String saveName, Path tokenFile,
                        String oldHead, String remoteC, String remoteLevel) {
    }

    private static AdoptFixture createAdoptFixture(String name, int bigKb) throws Exception {
        Path caseDir = freshCaseDir("archive/" + name);
        Path gameDir = caseDir.resolve("game");
        Path bare = caseDir.resolve("remote.git");
        Path saveDir = gameDir.resolve("saves").resolve(SAVE_NAME);
        Path tokenFile = caseDir.resolve("..").resolve("archive-token-" + name + ".txt").normalize();
        Files.createDirectories(gameDir);
        Files.createDirectories(tokenFile.getParent());
        writeText(tokenFile, TOKEN_CANARY + "\n");
        initBare(bare);
        // ---- 远端归档：单提交 root C（seq=5）----
        Path seed = caseDir.resolve("remote-seed");
        initRepo(seed, "main");
        gitOk(seed, "config", "user.name", "SaveSync");
        gitOk(seed, "config", "user.email", "savesync@localhost");
        gitOk(seed, "config", "core.autocrlf", "false");
        writeText(seed.resolve("level.dat"), REMOTE_LEVEL);
        writeText(seed.resolve("region/r.0.0.mca"), "remote-region-data\n");
        writeText(seed.resolve("data/中文文件.txt"), "远端归档中文内容\n");
        writeText(seed.resolve(".github/workflows/savesync-archive.yml"), workflowContent());
        writeText(seed.resolve("savesync-archive-seq.txt"), REMOTE_SEQ + "\n");
        if (bigKb > 0) {
            // 放一个“大”文件让 clone 有可观测耗时（用于真实强杀中断测试）；内容可压缩但 git 不压缩工作区读取 → clone 仍写盘。
            writeText(seed.resolve("bigdata/blob.bin"), repeated(bigKb * 1024));
        }
        String c = commitAll(seed, "archive: remote root C seq=5");
        gitOk(seed, "remote", "add", "origin", bare.toString());
        pushBranch(seed, bare, "main");
        // ---- 旧设备本地存档：旧历史 2 提交，seq=1 ----
        initRepo(saveDir, "main");
        gitOk(saveDir, "config", "user.name", "OldDevice");
        gitOk(saveDir, "config", "user.email", "old@localhost");
        gitOk(saveDir, "config", "core.autocrlf", "false");
        writeText(saveDir.resolve("level.dat"), OLD_LEVEL);
        writeText(saveDir.resolve("region/r.0.0.mca"), OLD_REGION);
        writeText(saveDir.resolve(".github/workflows/savesync-archive.yml"), workflowContent());
        writeText(saveDir.resolve("savesync-archive-seq.txt"), LOCAL_SEQ + "\n");
        commitAll(saveDir, "old: local history commit 1");
        writeText(saveDir.resolve("old-extra.txt"), OLD_EXTRA);
        String oldHead = commitAll(saveDir, "old: local history commit 2");
        gitOk(saveDir, "remote", "add", "origin", bare.toString());
        return new AdoptFixture(caseDir, gameDir, bare, saveDir, SAVE_NAME, tokenFile, oldHead, c, REMOTE_LEVEL);
    }

    private static String repeated(int bytes) {
        StringBuilder sb = new StringBuilder(bytes + 16);
        String unit = "SaveSync-archive-bigdata-payload-0123456789abcdef\n";
        while (sb.length() < bytes) {
            sb.append(unit);
        }
        return sb.substring(0, bytes);
    }

    /** 读文本并归一换行：ADOPT 换入的 clone 是全新仓库，在 Windows 全局 core.autocrlf=true 下工作区可能为 CRLF（blob/备份仍 LF）。 */
    private static String normRead(Path file) {
        return readText(file).replace("\r\n", "\n").replace("\r", "\n");
    }

    private static String backupDirText(Path backupDir) {
        return (backupDir == null ? "" : backupDir.toString()).replace('\\', '/');
    }

    // ------------------------------------------------------------------
    // E-01: ADOPT 全流程成功
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-01 ADOPT 全流程：remote seq=5 > local seq=1；enqueueAdopt→worker：clone 校验(root/HEAD/seq)→备份旧目录(2 提交+旧文件)→换入新 main→COMPLETED；HEAD=C/seq=5/clean；备份保留旧历史与旧内容；tmp 清理；target active 挡住进入；不 push/不调 API")
    void e01_adoptHappyPath_backupAndSwap() throws Exception {
        requireTestRoot();
        AdoptFixture f = createAdoptFixture("e01-adopt-happy", 0);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            // 预检：remote seq > local seq
            ArchiveRemote.RemoteInfo info = ArchiveRemote.read(f.saveDir(), "main", null);
            log("ArchiveRemote.read: " + info);
            assertEquals(REMOTE_SEQ, info.seq, "远端 seq 应为 5");
            assertEquals(f.remoteC(), info.mainSha, "远端 main SHA 应=C");
            assertTrue(info.seqPresent);
            assertEquals(LOCAL_SEQ, ArchiveRemote.readLocalSeq(f.saveDir()), "本地旧 seq 应为 1");
            assertTrue(info.seq > ArchiveRemote.readLocalSeq(f.saveDir()), "remoteSeq > localSeq 应触发 ADOPT 提示（mod 侧）");

            ArchiveOp queued = ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, f.remoteC(), "main");
            log("queued adopt: " + queued + " seq=" + queued.seq() + " localSeqBefore=" + queued.localSeqBefore());
            assertEquals("ADOPT", queued.mode());
            assertEquals("QUEUED", queued.phase());
            assertEquals(REMOTE_SEQ, queued.seq());
            assertEquals(REMOTE_SEQ, queued.remoteSeq());
            assertEquals(f.remoteC(), queued.remoteMainSha());
            assertEquals(f.remoteC(), queued.targetSha());
            assertEquals(LOCAL_SEQ, queued.localSeqBefore(), "应记录旧本地 seq");
            assertTrue(queued.active(), "ADOPT 进行中 op.active()=true → 门禁应显示 ArchiveBlockScreen（mod 侧）");
            assertEquals(1, ArchiveStore.listActive(f.gameDir()).size(), "listActive 应含 ADOPT op（target 被挡依据）");

            WorkerProc wp = startWorker(asWorkerFixture(f), mock);
            int exit = awaitExit(wp.process(), 120);
            String logText = readLog(asWorkerFixture(f));
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("worker exit=" + exit + " op=" + done + " subStage=" + (done == null ? null : done.subStage()));
            log("worker log:\n" + logText);
            assertEquals(0, exit, "ADOPT 成功 worker 应 exit 0；日志:\n" + logText);
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase(), "ADOPT 终态应 COMPLETED；reason=" + done.failureReason());
            assertTrue(done.completed());
            assertFalse(done.active());
            assertNull(done.failureReason());
            assertEquals(f.remoteC(), done.targetSha());
            assertEquals(f.remoteC(), done.remoteMainSha());
            assertEquals(REMOTE_SEQ, done.remoteSeq());

            // ---- 新存档：HEAD=C、单提交 root、seq=5、clean、远端内容 ----
            assertEquals(f.remoteC(), head(f.saveDir()), "ADOPT 后本地 HEAD 应=C");
            assertEquals("1", gitOk(f.saveDir(), "rev-list", "--count", "HEAD").trim(), "新 main 应为单提交 root");
            assertEquals("5", normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 文件应=remoteSeq=5");
            assertEquals(REMOTE_LEVEL, normRead(f.saveDir().resolve("level.dat")), "工作区内容应为远端归档");
            assertEquals("远端归档中文内容\n", normRead(f.saveDir().resolve("data/中文文件.txt")));
            assertTrue(Files.isRegularFile(f.saveDir().resolve(".github/workflows/savesync-archive.yml")), "新存档应保留 workflow 文件");
            assertFalse(Files.exists(f.saveDir().resolve("old-extra.txt")), "旧存档文件不应残留在新工作区");
            assertClean(f.saveDir());

            // ---- 备份：旧目录整目录在 backups 下；旧 HEAD/旧历史/旧内容完好 ----
            String backupPath = done.backupPath();
            log("backupPath=" + backupPath);
            assertNotNull(backupPath, "op 应记录 backupPath");
            Path backup = Path.of(backupPath);
            assertTrue(backupDirText(backup).contains("savesync-archive-backups"), "备份应位于 <gameDir>/savesync-archive-backups: " + backupPath);
            assertTrue(Files.isDirectory(backup), "备份目录应存在");
            assertTrue(backup.getFileName().toString().startsWith(SAVE_NAME + "-seq" + LOCAL_SEQ + "-"),
                    "备份目录名应为 <saveName>-seq<localSeq>-<时间戳>: " + backup.getFileName());
            assertEquals(f.oldHead(), gitOk(backup, "rev-parse", "HEAD").trim(), "备份 HEAD 应为旧本地 HEAD");
            assertEquals("2", gitOk(backup, "rev-list", "--count", "HEAD").trim(), "备份应保留旧历史 2 提交");
            assertEquals(OLD_LEVEL, normRead(backup.resolve("level.dat")), "备份应含旧 level.dat 原文");
            assertEquals(OLD_REGION, normRead(backup.resolve("region/r.0.0.mca")), "备份应含旧 region 原文");
            assertEquals(OLD_EXTRA, normRead(backup.resolve("old-extra.txt")), "备份应含旧第二提交文件");
            assertEquals(String.valueOf(LOCAL_SEQ), normRead(backup.resolve("savesync-archive-seq.txt")).trim(), "备份 seq 文件仍为 1");
            assertTrue(Files.isDirectory(backup.resolve(".git")), "备份应保留 .git 旧历史");
            assertEquals(0, git(f.caseDir(), "-C", backup.toString(), "status", "--porcelain").output().trim().length() == 0 ? 0 : 1,
                    "备份工作区应 clean");

            // ---- temp 清理 / 无 push / 无 API ----
            String tmpPath = done.tmpPath();
            if (tmpPath != null && !tmpPath.isBlank()) {
                assertFalse(Files.exists(Path.of(tmpPath)), "tmpPath 应已清理/移动: " + tmpPath);
            }
            Path tmpRoot = ArchiveStore.tmpDir(f.gameDir());
            assertFalse(Files.isDirectory(tmpRoot) && listCount(tmpRoot) > 0, "savesync-archive-tmp 不应残留: " + tmpRoot);
            assertEquals(0, readPushLog(f.caseDir().resolve("push-log.txt")).size(), "ADOPT 不应 push 任何 ref（未安装 update hook → 无 push 记录）");
            assertEquals(0, mock.requests().size(), "ADOPT 不应调用 GitHub API");
            assertNoTokenLeak(f.caseDir(), f.tokenFile(), null, false);
            for (String marker : List.of("ADOPT", "ADOPT_CLONE", "ADOPT_BACKUP", "ADOPT_SWAP", "COMPLETED", "traySupported=false")) {
                assertTrue(logText.contains(marker), "worker 日志应含标记 " + marker + ":\n" + logText);
            }
            // 旧本地历史与远端新历史不再共享祖先（不同源）——备份是唯一旧历史副本
            assertNotEquals(f.oldHead(), head(f.saveDir()));
            log("E-01 PASS: ADOPT C=" + f.remoteC().substring(0, 8) + " seq=5 clean; backup=" + backup.getFileName()
                    + " (oldHead=" + f.oldHead().substring(0, 8) + ", 2 commits, old content intact); tmp cleaned; no push/API");
        } finally {
            cleanup(f.caseDir(), f.tokenFile());
        }
    }

    // ------------------------------------------------------------------
    // E-02: clone 校验失败（HEAD/seq 不符）→ FAILED，旧存档不被破坏；随后正确 ADOPT 成功
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-02 ADOPT 校验失败保护：remoteMainSha 不符 / remoteSeq 不符 → FAILED（中文校验原因）、旧存档 HEAD/seq/文件/旧历史完好、无备份遗留、tmp 清理；随后正确 enqueueAdopt 成功且旧内容进入备份")
    void e02_adoptValidationFailure_preservesOldSave_thenCorrectAdoptSucceeds() throws Exception {
        requireTestRoot();
        AdoptFixture f = createAdoptFixture("e02-adopt-invalid", 0);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            // (a) remoteMainSha 不符（不是实际 main SHA）
            String wrongSha = "f".repeat(40);
            assertNotEquals(f.remoteC(), wrongSha);
            ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, wrongSha, "main");
            WorkerProc wp = startWorker(asWorkerFixture(f), mock);
            int exit = awaitExit(wp.process(), 90);
            ArchiveOp failed = ArchiveStore.read(f.gameDir(), f.saveDir());
            String logText = readLog(asWorkerFixture(f));
            log("[sha-mismatch] exit=" + exit + " op=" + failed + " reason=" + (failed == null ? null : failed.failureReason()));
            assertEquals(0, exit);
            assertNotNull(failed);
            assertEquals("FAILED", failed.phase(), "clone HEAD != remoteMainSha → FAILED");
            assertNotNull(failed.failureReason());
            assertTrue(failed.failureReason().contains("校验") || failed.failureReason().contains("HEAD")
                            || failed.failureReason().contains("不一致") || failed.failureReason().contains("不符"),
                    "failureReason 应说明 clone 校验失败: " + failed.failureReason());
            // 旧存档必须完好（未被移动/改写）
            assertEquals(f.oldHead(), head(f.saveDir()), "校验失败后旧存档 HEAD 必须不变");
            assertEquals("2", gitOk(f.saveDir(), "rev-list", "--count", "HEAD").trim(), "旧历史 2 提交应完好");
            assertEquals(OLD_LEVEL, normRead(f.saveDir().resolve("level.dat")), "旧存档文件不得被破坏");
            assertEquals(String.valueOf(LOCAL_SEQ), normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "旧 seq 仍为 1");
            assertClean(f.saveDir());
            assertFalse(Files.isDirectory(f.gameDir().resolve("savesync-archive-backups")) && listCount(f.gameDir().resolve("savesync-archive-backups")) > 0,
                    "校验失败不应产生备份（旧存档从未被移动）");
            Path tmpRoot = ArchiveStore.tmpDir(f.gameDir());
            assertFalse(Files.isDirectory(tmpRoot) && listCount(tmpRoot) > 0, "校验失败应清理 tmp clone");
            assertEquals(0, mock.requests().size(), "ADOPT 不调用 API");

            // (b) seq 不符（remote 实际 5，却要求 9）
            ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, 9, f.remoteC(), "main");
            WorkerProc wp2 = startWorker(asWorkerFixture(f), mock);
            int exit2 = awaitExit(wp2.process(), 90);
            ArchiveOp failed2 = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("[seq-mismatch] exit=" + exit2 + " op=" + failed2 + " reason=" + (failed2 == null ? null : failed2.failureReason()));
            assertEquals(0, exit2);
            assertNotNull(failed2);
            assertEquals("FAILED", failed2.phase(), "clone seq != remoteSeq → FAILED");
            assertNotNull(failed2.failureReason());
            assertTrue(failed2.failureReason().contains("seq") || failed2.failureReason().contains("序号") || failed2.failureReason().contains("校验"),
                    "failureReason 应说明 seq 校验失败: " + failed2.failureReason());
            assertEquals(f.oldHead(), head(f.saveDir()), "seq 校验失败后旧存档 HEAD 仍不变");
            assertEquals(OLD_LEVEL, normRead(f.saveDir().resolve("level.dat")));
            assertEquals(String.valueOf(LOCAL_SEQ), normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertClean(f.saveDir());
            assertFalse(Files.isDirectory(tmpRoot) && listCount(tmpRoot) > 0, "tmp 应清理");

            // (c) 正确参数重新入队 → 成功；旧存档进入备份
            ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, f.remoteC(), "main");
            WorkerProc wp3 = startWorker(asWorkerFixture(f), mock);
            int exit3 = awaitExit(wp3.process(), 90);
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("[correct adopt] exit=" + exit3 + " op=" + done);
            assertEquals(0, exit3);
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase(), "正确参数重试应 COMPLETED；reason=" + done.failureReason());
            assertEquals(f.remoteC(), head(f.saveDir()));
            assertEquals("5", normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertClean(f.saveDir());
            Path backup = Path.of(done.backupPath());
            assertTrue(Files.isDirectory(backup), "备份应存在");
            assertEquals(f.oldHead(), gitOk(backup, "rev-parse", "HEAD").trim(), "备份应保留旧 HEAD");
            assertEquals(OLD_LEVEL, normRead(backup.resolve("level.dat")), "旧内容应在备份中完好");
            assertEquals(OLD_EXTRA, normRead(backup.resolve("old-extra.txt")));
            log("E-02 PASS: wrong-SHA / wrong-seq ADOPT -> FAILED with old save intact & no backup/tmp; correct retry -> COMPLETED with old save in backup");
        } finally {
            cleanup(f.caseDir(), f.tokenFile());
        }
    }

    // ------------------------------------------------------------------
    // E-03: 真实强杀 worker（clone 进行中）→ 重启续跑成功，旧存档不丢
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-03 真实中断续跑：worker 在 ADOPT clone 阶段被强杀 → 旧存档仍完好或已在备份（可恢复）；重启 worker 自动续跑→COMPLETED；HEAD=C/seq=5/clean；旧历史与旧内容在备份中完好；tmp 清理")
    void e03_killDuringAdoptClone_resumeCompletes() throws Exception {
        requireTestRoot();
        boolean interrupted = false;
        for (int attempt = 1; attempt <= 3 && !interrupted; attempt++) {
            AdoptFixture f = createAdoptFixture("e03-adopt-kill-" + attempt, 6144); // 6MB blob 拖慢 clone，便于真实强杀
            boolean cleaned = false;
            try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
                ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, f.remoteC(), "main");
                WorkerProc wp = startWorker(asWorkerFixture(f), mock);
                // 轮询 state：一看到 ADOPT 进入 clone（subStage=CLONING / phase=PREPARING）立即强杀 worker
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                ArchiveOp seen = null;
                while (System.nanoTime() < deadline && wp.process().isAlive()) {
                    seen = ArchiveStore.read(f.gameDir(), f.saveDir());
                    if (seen != null && "ADOPT".equals(seen.mode()) && seen.active()
                            && ("CLONING".equals(seen.subStage()) || "PREPARING".equals(seen.phase()))) {
                        break;
                    }
                    Thread.sleep(4L);
                }
                if (seen != null && seen.active() && wp.process().isAlive()) {
                    wp.process().destroyForcibly();
                    wp.process().waitFor(10, TimeUnit.SECONDS);
                    Thread.sleep(250L);
                    ArchiveOp afterKill = ArchiveStore.read(f.gameDir(), f.saveDir());
                    log("attempt " + attempt + ": killed worker during ADOPT; afterKill phase=" + (afterKill == null ? null : afterKill.phase())
                            + " subStage=" + (afterKill == null ? null : afterKill.subStage()) + " active=" + (afterKill != null && afterKill.active()));
                    if (afterKill != null && afterKill.active()) {
                        interrupted = true;
                        // 中断后旧存档不丢：要么仍在原路径且完好，要么已在备份（旧内容可恢复）
                        boolean oldAtPath = isOldSaveIntact(f);
                        Path bk = afterKill.backupPath() == null ? null : Path.of(afterKill.backupPath());
                        boolean oldInBackup = bk != null && isOldInBackup(bk, f);
                        boolean cloneDone = Files.isDirectory(f.saveDir()) && f.remoteC().equals(head(f.saveDir()));
                        log("after kill: oldAtPath=" + oldAtPath + " oldInBackup=" + oldInBackup + " remoteInstalled=" + cloneDone
                                + " backupPath=" + afterKill.backupPath());
                        assertTrue(oldAtPath || oldInBackup || cloneDone, "中断后旧存档必须完好或可从备份恢复（不得丢失）");
                        // 重启 worker → 自动续跑（CLONING 阶段会清理重 clone；后续阶段会继续）
                        WorkerProc wp2 = startWorker(asWorkerFixture(f), mock);
                        int exit2 = awaitExit(wp2.process(), 120);
                        String logText = readLog(asWorkerFixture(f));
                        ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
                        log("attempt " + attempt + " resume exit=" + exit2 + " op=" + done);
                        assertEquals(0, exit2, "续跑 worker 应 exit 0；日志:\n" + logText);
                        assertNotNull(done);
                        assertEquals("COMPLETED", done.phase(), "中断后续跑应 COMPLETED；reason=" + done.failureReason());
                        assertEquals(f.remoteC(), head(f.saveDir()), "续跑后 HEAD=C");
                        assertEquals("1", gitOk(f.saveDir(), "rev-list", "--count", "HEAD").trim());
                        assertEquals("5", normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
                        assertClean(f.saveDir());
                        assertTrue(done.backupPath() != null, "应记录 backupPath");
                        Path bk2 = Path.of(done.backupPath());
                        assertTrue(Files.isDirectory(bk2), "备份目录应存在（旧存档完整保留）");
                        assertEquals(f.oldHead(), gitOk(bk2, "rev-parse", "HEAD").trim(), "备份 HEAD=旧 HEAD（旧历史 2 提交）");
                        assertEquals("2", gitOk(bk2, "rev-list", "--count", "HEAD").trim());
                        assertEquals(OLD_LEVEL, normRead(bk2.resolve("level.dat")), "备份旧 level.dat 完好");
                        assertEquals(OLD_EXTRA, normRead(bk2.resolve("old-extra.txt")), "备份旧额外文件完好");
                        Path tmpRoot = ArchiveStore.tmpDir(f.gameDir());
                        assertFalse(Files.isDirectory(tmpRoot) && listCount(tmpRoot) > 0, "续跑完成应清理 tmp");
                        assertTrue(logText.contains("ADOPT") && logText.contains("COMPLETED"), "日志应含 ADOPT/COMPLETED");
                        log("E-03 PASS (attempt " + attempt + "): worker killed mid-ADOPT (subStage=" + afterKill.subStage()
                                + "), old save intact/recoverable; resume -> COMPLETED C=" + f.remoteC().substring(0, 8)
                                + " seq=5 clean, backup oldHead=" + f.oldHead().substring(0, 8));
                    }
                }
                if (!interrupted && wp.process().isAlive()) {
                    wp.process().destroyForcibly();
                    wp.process().waitFor(10, TimeUnit.SECONDS);
                }
            } finally {
                cleanup(f.caseDir(), f.tokenFile());
                cleaned = true;
            }
            assertTrue(cleaned);
        }
        assertTrue(interrupted, "3 次尝试中应至少一次成功在 ADOPT 进行中强杀 worker（用于验证续跑）");
    }

    // ------------------------------------------------------------------
    // E-04: 从持久化子阶段续跑（确定性）：CLONED / BACKED_UP
    // ------------------------------------------------------------------

    @Test
    @DisplayName("E-04 确定性续跑：state 持久化在 CLONED（tmp 已 clone 校验）→ worker 备份+换入+COMPLETED；持久化在 BACKED_UP（旧存档已移至备份、新未就位）→ worker 换入 tmp+COMPLETED，旧存档从备份完整保留")
    void e04_resumeFromPersistedSubStages() throws Exception {
        requireTestRoot();
        // ---- 子场景 A：state=CLONED（tmp clone 已就绪、旧存档仍在原位）----
        {
            AdoptFixture f = createAdoptFixture("e04-resume-cloned", 0);
            try {
                ArchiveOp q = ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, f.remoteC(), "main");
                Path tmp = ArchiveStore.tmpDir(f.gameDir()).resolve(HelperIpc.repoKey(f.saveDir()) + "-" + q.runId());
                Files.createDirectories(tmp.getParent());
                cloneRepo(f.bare(), tmp); // 等价 worker CLONED 的 tmp（单 root、seq=5、clean）
                ArchiveOp crafted = q.with(Map.of("phase", ArchiveOp.PHASE_PREPARING, "subStage", "CLONED",
                        "tmpPath", tmp.toString(), "originUrl", f.bare().toString(), "branch", "main",
                        "targetSha", f.remoteC(), "remoteMainSha", f.remoteC(),
                        "message", "模拟：clone 校验通过后进程被杀"));
                ArchiveStore.write(f.gameDir(), crafted);
                WorkerProc wp = startWorker(asWorkerFixture(f), null);
                int exit = awaitExit(wp.process(), 120);
                String logText = readLog(asWorkerFixture(f));
                ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
                log("[resume@CLONED] exit=" + exit + " op=" + done);
                assertEquals(0, exit, "从 CLONED 续跑应 exit 0；日志:\n" + logText);
                assertNotNull(done);
                assertEquals("COMPLETED", done.phase(), "从 CLONED 续跑应 COMPLETED；reason=" + done.failureReason());
                assertEquals(f.remoteC(), head(f.saveDir()));
                assertEquals("5", normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
                assertClean(f.saveDir());
                Path backup = Path.of(done.backupPath());
                assertTrue(Files.isDirectory(backup), "CLONED 续跑应完成备份");
                assertEquals(f.oldHead(), gitOk(backup, "rev-parse", "HEAD").trim());
                assertEquals(OLD_LEVEL, normRead(backup.resolve("level.dat")));
                assertEquals(OLD_EXTRA, normRead(backup.resolve("old-extra.txt")));
                assertFalse(Files.exists(tmp), "tmp 应已移动/清理");
                assertFalse(Files.isDirectory(ArchiveStore.tmpDir(f.gameDir())) && listCount(ArchiveStore.tmpDir(f.gameDir())) > 0, "tmpRoot 应空");
                assertTrue(logText.contains("subStage=CLONED") || logText.contains("ADOPT_BACKUP"), "日志应体现从 CLONED 续跑:\n" + logText);
                assertTrue(logText.contains("COMPLETED"));
            } finally {
                cleanup(f.caseDir(), f.tokenFile());
            }
        }
        // ---- 子场景 B：state=BACKED_UP（旧存档已移到备份、新尚未换入）----
        {
            AdoptFixture f = createAdoptFixture("e04-resume-backedup", 0);
            try {
                ArchiveOp q = ArchiveStore.enqueueAdopt(f.gameDir(), f.saveDir(), SAVE_NAME, REMOTE_SEQ, f.remoteC(), "main");
                Path tmp = ArchiveStore.tmpDir(f.gameDir()).resolve(HelperIpc.repoKey(f.saveDir()) + "-" + q.runId());
                Files.createDirectories(tmp.getParent());
                cloneRepo(f.bare(), tmp);
                Path backup = ArchiveStore.backupsDir(f.gameDir()).resolve(SAVE_NAME + "-seq" + LOCAL_SEQ + "-20261230-000000");
                Files.createDirectories(backup.getParent());
                Files.move(f.saveDir(), backup); // 模拟：旧存档已整目录移入备份，换入前进程被杀
                ArchiveOp crafted = q.with(Map.of("phase", ArchiveOp.PHASE_PREPARING, "subStage", "BACKED_UP",
                        "tmpPath", tmp.toString(), "backupPath", backup.toString(), "originUrl", f.bare().toString(),
                        "branch", "main", "targetSha", f.remoteC(), "remoteMainSha", f.remoteC(),
                        "message", "模拟：旧存档已备份、新存档尚未换入时被杀"));
                ArchiveStore.write(f.gameDir(), crafted);
                WorkerProc wp = startWorker(asWorkerFixture(f), null);
                int exit = awaitExit(wp.process(), 120);
                String logText = readLog(asWorkerFixture(f));
                ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
                log("[resume@BACKED_UP] exit=" + exit + " op=" + done);
                assertEquals(0, exit, "从 BACKED_UP 续跑应 exit 0；日志:\n" + logText);
                assertNotNull(done);
                assertEquals("COMPLETED", done.phase(), "从 BACKED_UP 续跑应 COMPLETED；reason=" + done.failureReason());
                assertEquals(f.remoteC(), head(f.saveDir()), "旧存档已备份后，续跑应把 tmp 换入原路径并 HEAD=C");
                assertEquals("5", normRead(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
                assertClean(f.saveDir());
                assertTrue(Files.isDirectory(backup), "备份目录应保留");
                assertEquals(f.oldHead(), gitOk(backup, "rev-parse", "HEAD").trim(), "备份旧 HEAD 完好");
                assertEquals(OLD_LEVEL, normRead(backup.resolve("level.dat")));
                assertEquals(OLD_EXTRA, normRead(backup.resolve("old-extra.txt")));
                assertEquals("2", gitOk(backup, "rev-list", "--count", "HEAD").trim());
                assertFalse(Files.exists(tmp), "tmp 应已换入并消失");
                assertEquals(backup.toString(), done.backupPath(), "op.backupPath 应为该备份目录");
                assertTrue(logText.contains("subStage=BACKED_UP") || logText.contains("ADOPT_SWAP"), "日志应体现从 BACKED_UP 续跑:\n" + logText);
                assertTrue(logText.contains("COMPLETED"));
            } finally {
                cleanup(f.caseDir(), f.tokenFile());
            }
        }
        log("E-04 PASS: resume from persisted CLONED and BACKED_UP stages both complete with old save intact in backup");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static boolean isOldSaveIntact(AdoptFixture f) {
        try {
            return Files.isRegularFile(f.saveDir().resolve("level.dat"))
                    && OLD_LEVEL.equals(normRead(f.saveDir().resolve("level.dat")))
                    && f.oldHead().equals(gitOk(f.saveDir(), "rev-parse", "HEAD").trim());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** ADOPT 夹具 → worker 启动辅助（ADOPT 不 push、不调 API；push-log 仅为占位路径，缺失时 readPushLog 返回空）。 */
    private static Fixture asWorkerFixture(AdoptFixture f) {
        return new Fixture(f.caseDir(), f.gameDir(), f.bare(), f.saveDir(), f.saveName(),
                f.caseDir().resolve("push-log.txt"), f.caseDir().resolve("push-limit.txt"),
                f.caseDir().resolve("push-reject-log.txt"), f.tokenFile(), f.remoteC());
    }

    private static boolean isOldInBackup(Path backup, AdoptFixture f) {
        try {
            return Files.isRegularFile(backup.resolve("level.dat"))
                    && OLD_LEVEL.equals(normRead(backup.resolve("level.dat")))
                    && f.oldHead().equals(gitOk(backup, "rev-parse", "HEAD").trim());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int listCount(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var s = Files.list(dir)) {
            return (int) s.count();
        } catch (IOException e) {
            return 0;
        }
    }
}
