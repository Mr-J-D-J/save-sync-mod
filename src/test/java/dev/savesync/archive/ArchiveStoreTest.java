package dev.savesync.archive;

import dev.savesync.helper.HelperIpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T15 归档重开：{@link ArchiveStore} / {@link ArchiveOp} 状态存储与入队规则（纯本地、无网络、Linux/Windows 可移植）。
 */
class ArchiveStoreTest {
    private static final String SHA1 = "1111111111111111111111111111111111111111";
    private static final String SHA2 = "2222222222222222222222222222222222222222";

    private static Path repo(Path gameDir, String name) throws Exception {
        Path repo = gameDir.resolve("saves").resolve(name);
        Files.createDirectories(repo.resolve(".git"));
        return repo;
    }

    @Test
    void opActivePhaseSemantics() {
        for (String p : List.of(ArchiveOp.PHASE_QUEUED, ArchiveOp.PHASE_PREPARING, ArchiveOp.PHASE_UPLOADING_CHUNKS,
                ArchiveOp.PHASE_DISPATCHED, ArchiveOp.PHASE_WAITING_RELEASE, ArchiveOp.PHASE_RELEASE_READY,
                ArchiveOp.PHASE_FORCE_PUSHING, ArchiveOp.PHASE_FINALIZING)) {
            ArchiveOp op = new ArchiveOp(Map.of("mode", ArchiveOp.MODE_ARCHIVE, "phase", p, "repoPath", "/x"));
            assertTrue(op.active(), p + " 应为 active");
            assertFalse(op.terminal());
            assertFalse(op.completed());
            assertFalse(op.failed());
            assertFalse(op.cancelled());
        }
        ArchiveOp ok = new ArchiveOp(Map.of("mode", ArchiveOp.MODE_ARCHIVE, "phase", ArchiveOp.PHASE_COMPLETED, "repoPath", "/x"));
        assertTrue(ok.completed() && ok.terminal() && !ok.active() && !ok.failed());
        ArchiveOp bad = new ArchiveOp(Map.of("mode", ArchiveOp.MODE_ARCHIVE, "phase", ArchiveOp.PHASE_FAILED, "repoPath", "/x"));
        assertTrue(bad.failed() && bad.terminal() && !bad.active() && !bad.completed());
        ArchiveOp c = new ArchiveOp(Map.of("mode", ArchiveOp.MODE_ADOPT, "phase", ArchiveOp.PHASE_CANCELLED, "repoPath", "/x"));
        assertTrue(c.cancelled() && c.terminal() && !c.active());
        // with 不改原实例
        ArchiveOp q = new ArchiveOp(Map.of("mode", ArchiveOp.MODE_ARCHIVE, "phase", ArchiveOp.PHASE_QUEUED, "repoPath", "/x"));
        ArchiveOp next = q.with("phase", ArchiveOp.PHASE_PREPARING).with("seq", 3);
        assertEquals(ArchiveOp.PHASE_QUEUED, q.phase());
        assertEquals(ArchiveOp.PHASE_PREPARING, next.phase());
        assertEquals(3, next.seq());
    }

    @Test
    void enqueueArchive_queuesReservesSeq_andBlocksWhenActive(@TempDir Path gameDir) throws Exception {
        Path repo = repo(gameDir, "World");
        ArchiveOp q = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        assertEquals(ArchiveOp.PHASE_QUEUED, q.phase());
        assertEquals(ArchiveOp.MODE_ARCHIVE, q.mode());
        assertEquals(0, q.seq());
        assertEquals("main", q.branch(), "无 git 时分支回退 main");
        assertTrue(q.active());
        assertTrue(q.createdAtMs() > 0 && q.updatedAtMs() > 0);
        assertNotNull(q.runId());
        assertTrue(q.tagName() == null, "tag 由 worker 构造 C 后确定");
        assertTrue(Files.isRegularFile(ArchiveStore.opFile(gameDir, repo)), "op 文件应落盘");
        assertEquals(ArchiveStore.stateDir(gameDir).resolve(HelperIpc.repoKey(repo) + ".op.json"),
                ArchiveStore.opFile(gameDir, repo));

        ArchiveOp read = ArchiveStore.read(gameDir, repo);
        assertNotNull(read);
        assertEquals(q.runId(), read.runId());
        assertEquals(q.seq(), read.seq());
        assertTrue(ArchiveStore.listActive(gameDir).stream().anyMatch(o -> o.runId().equals(q.runId())));

        // 已有 active op → 再入队抛 ArchiveException（中文消息）
        ArchiveException ex = assertThrows(ArchiveException.class, () -> ArchiveStore.enqueueArchive(gameDir, repo, "World"));
        assertTrue(ex.getMessage().contains("进行中的归档操作"), "中文错误消息: " + ex.getMessage());

        // 置终态后可再入队（新 runId）
        ArchiveStore.write(gameDir, q.with("phase", ArchiveOp.PHASE_FAILED).with("failureReason", "test"));
        ArchiveOp q2 = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        assertNotEquals(q.runId(), q2.runId());
        assertEquals(ArchiveOp.PHASE_QUEUED, q2.phase());
    }

    @Test
    void seqReservation_usesRootFileAndPreviousReserved(@TempDir Path gameDir) throws Exception {
        Path repo = repo(gameDir, "World");
        Files.writeString(repo.resolve(ArchiveNaming.SEQ_FILE), "5\n", StandardCharsets.UTF_8);
        assertEquals(5, ArchiveStore.peekNextSeq(gameDir, repo));
        ArchiveOp q = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        assertEquals(5, q.seq());
        assertEquals(5, q.reservedSeq());
        assertEquals(5, q.localSeqBefore());

        // 失败 op 的 reservedSeq 大于 root file → 下次沿用（预留值不倒退）
        ArchiveStore.write(gameDir, q.with("phase", ArchiveOp.PHASE_FAILED).with("seq", 9).with("reservedSeq", 9));
        assertEquals(9, ArchiveStore.peekNextSeq(gameDir, repo));
        ArchiveOp q2 = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        assertEquals(9, q2.seq());
        assertEquals(9, q2.reservedSeq());

        // root file 更新后取 max(root, reserved)
        Files.writeString(repo.resolve(ArchiveNaming.SEQ_FILE), "12\n", StandardCharsets.UTF_8);
        ArchiveStore.write(gameDir, q2.with("phase", ArchiveOp.PHASE_COMPLETED));
        ArchiveOp q3 = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        assertEquals(12, q3.seq());
        assertEquals(12, ArchiveStore.peekNextSeq(gameDir, repo));

        String preview = ArchiveStore.peekTagTemplate(gameDir, repo);
        assertTrue(preview.matches("12-<C_sha>-.+-\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}"), "tag 预览: " + preview);
    }

    @Test
    void enqueueRejectsMissingRepoAndInvalidSaveDir(@TempDir Path gameDir) throws Exception {
        ArchiveException ex = assertThrows(ArchiveException.class,
                () -> ArchiveStore.enqueueArchive(gameDir, gameDir.resolve("nope"), "x"));
        assertTrue(ex.getMessage().contains("不存在"), ex.getMessage());
        Path notGit = gameDir.resolve("saves").resolve("plain");
        Files.createDirectories(notGit);
        ArchiveException ex2 = assertThrows(ArchiveException.class,
                () -> ArchiveStore.enqueueArchive(gameDir, notGit, "plain"));
        assertTrue(ex2.getMessage().contains(".git"), ex2.getMessage());
    }

    @Test
    void enqueueAdopt_validatesAndStores(@TempDir Path gameDir) throws Exception {
        Path repo = repo(gameDir, "World");
        assertThrows(ArchiveException.class, () -> ArchiveStore.enqueueAdopt(gameDir, repo, "World", -1, SHA1));
        assertThrows(ArchiveException.class, () -> ArchiveStore.enqueueAdopt(gameDir, repo, "World", 1, "not-a-sha"));
        assertThrows(ArchiveException.class, () -> ArchiveStore.enqueueAdopt(gameDir, repo, "World", 1, null));
        ArchiveOp q = ArchiveStore.enqueueAdopt(gameDir, repo, "World", 3, SHA1);
        assertEquals(ArchiveOp.MODE_ADOPT, q.mode());
        assertEquals(ArchiveOp.PHASE_QUEUED, q.phase());
        assertEquals(3, q.seq());
        assertEquals(3, q.remoteSeq());
        assertEquals(SHA1, q.remoteMainSha());
        assertEquals(SHA1, q.targetSha());
        assertEquals(0, q.localSeqBefore());
        ArchiveOp read = ArchiveStore.read(gameDir, repo);
        assertNotNull(read);
        assertEquals(SHA1, read.remoteMainSha());
        assertThrows(ArchiveException.class, () -> ArchiveStore.enqueueAdopt(gameDir, repo, "World", 4, SHA2),
                "active op 存在时 ADOPT 入队应被拒");
    }

    @Test
    void readTolerant_missingAndCorruptReturnNull_listSkipsCorrupt(@TempDir Path gameDir) throws Exception {
        assertNull(ArchiveStore.read(gameDir, gameDir.resolve("saves/none")));
        assertNull(ArchiveStore.readFile(ArchiveStore.stateDir(gameDir).resolve("x.op.json")));
        assertTrue(ArchiveStore.list(gameDir).isEmpty());
        assertTrue(ArchiveStore.listActive(gameDir).isEmpty());
        Path repo = repo(gameDir, "World");
        ArchiveOp q = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        // 损坏文件 / 非法 phase
        Files.createDirectories(ArchiveStore.stateDir(gameDir));
        Files.writeString(ArchiveStore.stateDir(gameDir).resolve("bad.op.json"), "{not json", StandardCharsets.UTF_8);
        Files.writeString(ArchiveStore.stateDir(gameDir).resolve("bad2.op.json"),
                "{\"mode\":\"ARCHIVE\",\"phase\":\"NOPE\",\"repoPath\":\"/x\"}", StandardCharsets.UTF_8);
        Files.writeString(ArchiveStore.stateDir(gameDir).resolve("bad3.op.json"),
                "{\"mode\":\"ARCHIVE\",\"phase\":\"QUEUED\"}", StandardCharsets.UTF_8);
        assertNull(ArchiveStore.readFile(ArchiveStore.stateDir(gameDir).resolve("bad.op.json")));
        List<ArchiveOp> all = ArchiveStore.list(gameDir);
        assertEquals(1, all.size(), "损坏/非法 op 应被忽略");
        assertEquals(q.runId(), all.get(0).runId());
    }

    @Test
    void listSortedByCreatedAt_andIncludesTerminal(@TempDir Path gameDir) throws Exception {
        Path a = repo(gameDir, "A");
        Path b = repo(gameDir, "B");
        ArchiveOp qb = ArchiveStore.enqueueArchive(gameDir, b, "B");
        ArchiveOp qa = ArchiveStore.enqueueArchive(gameDir, a, "A");
        ArchiveStore.write(gameDir, qb.with("createdAtMs", 200L).with("phase", ArchiveOp.PHASE_COMPLETED));
        ArchiveStore.write(gameDir, qa.with("createdAtMs", 100L).with("phase", ArchiveOp.PHASE_FAILED));
        List<ArchiveOp> all = ArchiveStore.list(gameDir);
        assertEquals(2, all.size());
        assertEquals("A", all.get(0).saveName());
        assertEquals("B", all.get(1).saveName());
        assertTrue(ArchiveStore.listActive(gameDir).isEmpty(), "终态不应算 active");
    }

    @Test
    void workerLock_helpers(@TempDir Path gameDir) throws Exception {
        assertFalse(ArchiveStore.workerAlive(gameDir));
        assertEquals(-1L, ArchiveStore.workerPid(gameDir));
        Path lock = ArchiveStore.workerLockFile(gameDir);
        Files.createDirectories(lock.getParent());
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ch.truncate(0);
            ch.write(java.nio.ByteBuffer.wrap("424242\n1700000000000\n".getBytes(StandardCharsets.UTF_8)));
            ch.force(true);
        }
        try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock l = ch.tryLock()) {
            assertTrue(ArchiveStore.workerAlive(gameDir), "本 JVM 持有锁 → workerAlive 应 true");
        }
        assertFalse(ArchiveStore.workerAlive(gameDir), "释放锁后 workerAlive 应 false");
        assertEquals(424242L, ArchiveStore.workerPid(gameDir), "锁释放后应可读取 pid");
        Files.writeString(lock, "garbage\n", StandardCharsets.UTF_8);
        assertEquals(-1L, ArchiveStore.workerPid(gameDir));
    }

    @Test
    void writeSanitizesFailureReasonAndNeverInjectsSecrets(@TempDir Path gameDir) throws Exception {
        Path repo = repo(gameDir, "World");
        ArchiveOp q = ArchiveStore.enqueueArchive(gameDir, repo, "World");
        ArchiveStore.write(gameDir, q.with("phase", ArchiveOp.PHASE_FAILED)
                .with("failureReason", "authorization: Bearer ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 and token=abc"));
        String json = Files.readString(ArchiveStore.opFile(gameDir, repo), StandardCharsets.UTF_8);
        assertFalse(json.contains("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"), "op 不应含完整 token: " + json);
        assertTrue(json.contains("FAILED"));
    }
}
