package dev.savesync.helper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PushJournal} + {@link HelperTimeouts} 纯单测：公式边界、journal 往返/原子写/phase 与批状态、
 * markResuming / markCancelled（含“继续取消”无活跃 helper 场景）、缺失/损坏容忍、未完成判定。
 */
class HelperJournalTest {
    private Path dir;

    private Path dir() throws IOException {
        if (dir == null) {
            dir = Files.createTempDirectory("savesync-journal-test-");
        }
        return dir;
    }

    @AfterEach
    void cleanup() {
        if (dir != null) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 忽略。
                    }
                });
            } catch (IOException ignored) {
                // 忽略。
            }
            dir = null;
        }
    }

    @Test
    void timeouts_formulasAndBounds() {
        assertEquals(30L, HelperTimeouts.resumePushSeconds(0));
        assertEquals(30L, HelperTimeouts.resumePushSeconds(-5));
        assertEquals(31L, HelperTimeouts.resumePushSeconds(1), "1 字节也向上取整为 1 秒");
        assertEquals(31L, HelperTimeouts.resumePushSeconds(512 * 1024L));
        assertEquals(32L, HelperTimeouts.resumePushSeconds(512 * 1024L + 1));
        assertEquals(30L + 100L, HelperTimeouts.resumePushSeconds(100L * 512 * 1024L));
        assertEquals(3600L, HelperTimeouts.resumePushSeconds(1024L * 1024 * 1024 * 1024), "上限 3600");
        assertEquals(3600L, HelperTimeouts.resumePushSeconds(Long.MAX_VALUE / 2), "超大值应 clamp 上限，不溢出");

        assertEquals(20L, HelperTimeouts.cancelSeconds(0));
        assertEquals(20L, HelperTimeouts.cancelSeconds(-1));
        assertEquals(21L, HelperTimeouts.cancelSeconds(1), "1 字节也向上取整为 1 秒");
        assertEquals(21L, HelperTimeouts.cancelSeconds(16L * 1024 * 1024));
        assertEquals(22L, HelperTimeouts.cancelSeconds(16L * 1024 * 1024 + 1));
        assertEquals(20L + 10L, HelperTimeouts.cancelSeconds(10L * 16 * 1024 * 1024));
        assertEquals(180L, HelperTimeouts.cancelSeconds(1024L * 1024 * 1024 * 1024), "上限 180");
        assertEquals(180L, HelperTimeouts.cancelSeconds(Long.MAX_VALUE / 2), "超大值应 clamp 上限，不溢出");

        assertEquals(3600, HelperTimeouts.DEFAULT_TIMEOUT_SECONDS);
        assertEquals(60, HelperTimeouts.clampTimeoutSeconds(10));
        assertEquals(60, HelperTimeouts.clampTimeoutSeconds(60));
        assertEquals(3600, HelperTimeouts.clampTimeoutSeconds(3600));
        assertEquals(86400, HelperTimeouts.clampTimeoutSeconds(100000));
        assertEquals(5, HelperTimeouts.CLI_MIN_TIMEOUT_SECONDS);
    }

    @Test
    void defaultFileAndRoundTrip_preservesAllFieldsAndBatches() throws IOException {
        Path repo = dir().resolve("World");
        Path file = PushJournal.defaultFile(repo);
        assertEquals(repo.resolve(".git").resolve("savesync").resolve("push-journal.json").normalize(), file.normalize());
        assertEquals(file, PushJournal.fileFor(repo));
        assertNull(PushJournal.read(file), "缺失 → null");
        assertNull(PushJournal.read(dir().resolve("no-such.json")));
        assertNull(PushJournal.read(null));

        long now = 1_700_000_000_000L;
        PushJournal.Plan p = new PushJournal.Plan(1, "E:/saves/World", "main", "run-1", "run-1", now, now + 5,
                PushJournal.PHASE_TIMED_OUT, 3, 1000L, 1000L, 1, 400L, 2, 600L,
                List.of(new PushJournal.Batch(1, "a".repeat(40), 2, 400L, PushJournal.BATCH_PUSHED, now + 2),
                        new PushJournal.Batch(2, "b".repeat(40), 1, 300L, PushJournal.BATCH_COMMITTED, 0L),
                        new PushJournal.Batch(3, null, 1, 300L, PushJournal.BATCH_PENDING, 0L)),
                "timeout");
        PushJournal.write(file, p);
        PushJournal.Plan r = PushJournal.read(file);
        assertNotNull(r);
        assertEquals(1, r.version());
        assertEquals("E:/saves/World", r.repo());
        assertEquals("main", r.branch());
        assertEquals("run-1", r.runId());
        assertEquals("run-1", r.planId());
        assertEquals(now, r.createdAt());
        assertEquals(now + 5, r.updatedAt());
        assertEquals(PushJournal.PHASE_TIMED_OUT, r.phase());
        assertEquals(3, r.plannedBatches());
        assertEquals(1000L, r.plannedBytes());
        assertEquals(1000L, r.totalBytes());
        assertEquals(1, r.pushedBatches());
        assertEquals(400L, r.pushedBytes());
        assertEquals(2, r.pendingBatches());
        assertEquals(600L, r.remainingBytes());
        assertEquals("timeout", r.lastError());
        assertEquals(3, r.batches().size());
        assertEquals(PushJournal.BATCH_PUSHED, r.batches().get(0).state());
        assertEquals(now + 2, r.batches().get(0).pushedAtMs());
        assertEquals(PushJournal.BATCH_COMMITTED, r.batches().get(1).state());
        assertNull(r.batches().get(2).sha());
        assertTrue(r.isUnfinished());
        assertFalse(r.isFinal());
        assertFalse(r.isCancelPending());

        // 原子写后不应残留 .tmp-* 文件。
        try (Stream<Path> files = Files.list(file.getParent())) {
            assertTrue(files.noneMatch(x -> x.getFileName().toString().contains(".tmp-")), "不应残留临时文件");
        }
        // 不写 token 等敏感内容（journal 只存路径/计数/SHA/消息）。
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        for (String key : List.of("version", "repo", "branch", "runId", "planId", "createdAt", "updatedAt", "phase",
                "plannedBatches", "plannedBytes", "totalBytes", "pushedBatches", "pushedBytes", "pendingBatches",
                "remainingBytes", "batches", "lastError", "pushedAtMs", "sha", "files", "bytes", "state")) {
            assertTrue(raw.contains("\"" + key + "\""), "journal JSON 缺少字段 " + key);
        }
        assertTrue(raw.contains("\"state\": \"PUSHED\"") || raw.contains("\"state\":\"PUSHED\""), "batch.state 应为字符串");
    }

    @Test
    void phasePredicates_andUnfinishedSet() {
        for (String ph : List.of(PushJournal.PHASE_ACTIVE, PushJournal.PHASE_TIMED_OUT, PushJournal.PHASE_INTERRUPTED,
                PushJournal.PHASE_FAILED, PushJournal.PHASE_CANCEL_PENDING)) {
            PushJournal.Plan p = new PushJournal.Plan(1, "r", "main", "x", "x", 1, 2, ph, 1, 10, 10, 0, 0, 1, 10,
                    List.of(), null);
            assertTrue(p.isUnfinished(), "应未完成: " + ph);
            assertEquals(PushJournal.PHASE_CANCEL_PENDING.equals(ph), p.isCancelPending());
        }
        for (String ph : List.of(PushJournal.PHASE_COMPLETED, PushJournal.PHASE_CANCELLED)) {
            PushJournal.Plan p = new PushJournal.Plan(1, "r", "main", "x", "x", 1, 2, ph, 1, 10, 10, 1, 10, 0, 0,
                    List.of(), null);
            assertFalse(p.isUnfinished(), "终态不应未完成: " + ph);
            assertTrue(p.isFinal());
        }
        assertTrue(PushJournal.isUnfinished(new PushJournal.Plan(1, "r", "main", "x", "x", 1, 2,
                PushJournal.PHASE_CANCEL_PENDING, 0, 0, 0, 0, 0, 0, 0, List.of(), null)));
        assertFalse(PushJournal.isUnfinished(new PushJournal.Plan(1, "r", "main", "x", "x", 1, 2,
                PushJournal.PHASE_COMPLETED, 0, 0, 0, 0, 0, 0, 0, List.of(), null)));
        assertEquals(7, PushJournal.PHASES.size());
        assertTrue(PushJournal.PHASES.containsAll(PushJournal.UNFINISHED_PHASES));
        assertTrue(PushJournal.PHASES.containsAll(PushJournal.TERMINAL_PHASES));
    }

    @Test
    void markResuming_setsActiveKeepingRunIdAndBatches() throws IOException {
        Path file = dir().resolve("push-journal.json");
        long now = 1_700_000_000_000L;
        PushJournal.write(file, new PushJournal.Plan(1, "r", "main", "run-9", "run-9", now, now + 1,
                PushJournal.PHASE_TIMED_OUT, 2, 500L, 500L, 1, 200L, 1, 300L,
                List.of(new PushJournal.Batch(1, "c".repeat(40), 1, 200L, PushJournal.BATCH_PUSHED, now + 5),
                        new PushJournal.Batch(2, "d".repeat(40), 1, 300L, PushJournal.BATCH_COMMITTED, 0L)),
                "timeout"));
        assertTrue(PushJournal.markResuming(file));
        PushJournal.Plan r = PushJournal.read(file);
        assertEquals(PushJournal.PHASE_ACTIVE, r.phase());
        assertEquals("run-9", r.runId());
        assertEquals(now, r.createdAt());
        assertEquals(2, r.batches().size(), "批记录应保留");
        assertTrue(r.isUnfinished());
        // 缺失/损坏 → false。
        assertFalse(PushJournal.markResuming(dir().resolve("missing.json")));
        Files.writeString(file, "{bad", StandardCharsets.UTF_8);
        assertFalse(PushJournal.markResuming(file));
    }

    @Test
    void markCancelled_confirmCancelWithoutActiveHelper_preservesPushedAndZeroesPending() throws IOException {
        Path file = dir().resolve("push-journal.json");
        long now = 1_700_000_000_000L;
        String sha1 = "1".repeat(40);
        String sha2 = "2".repeat(40);
        PushJournal.write(file, new PushJournal.Plan(1, "E:/saves/W", "main", "run-c", "run-c", now, now + 1,
                PushJournal.PHASE_CANCEL_PENDING, 3, 900L, 900L, 1, 300L, 2, 600L,
                List.of(new PushJournal.Batch(1, sha1, 1, 300L, PushJournal.BATCH_PUSHED, now + 5),
                        new PushJournal.Batch(2, sha2, 1, 300L, PushJournal.BATCH_COMMITTED, 0L),
                        new PushJournal.Batch(3, null, 1, 300L, PushJournal.BATCH_PENDING, 0L)),
                "cancel pending"));
        assertTrue(PushJournal.isUnfinished(PushJournal.read(file)));
        assertTrue(PushJournal.markCancelled(file, "确认取消（无活跃 helper）"));
        PushJournal.Plan r = PushJournal.read(file);
        assertEquals(PushJournal.PHASE_CANCELLED, r.phase());
        assertTrue(r.isFinal());
        assertFalse(r.isUnfinished());
        assertEquals(0, r.pendingBatches(), "取消确认后 pending 归零");
        assertEquals(0L, r.remainingBytes(), "取消确认后 remaining 归零");
        assertEquals(1, r.pushedBatches(), "已 PUSHED 批计数保留");
        assertEquals(300L, r.pushedBytes(), "已 PUSHED 字节保留");
        assertEquals(PushJournal.BATCH_PUSHED, r.batches().get(0).state(), "已推批保持 PUSHED（不可撤回）");
        assertEquals(PushJournal.BATCH_CANCELLED, r.batches().get(1).state());
        assertEquals(PushJournal.BATCH_CANCELLED, r.batches().get(2).state());
        assertEquals(sha2, r.batches().get(1).sha(), "未推 COMMITTED 的 sha 保留供诊断");
        assertEquals("确认取消（无活跃 helper）", r.lastError());

        // 无文件/损坏 → false，不抛。
        assertFalse(PushJournal.markCancelled(dir().resolve("nope.json")));
        assertFalse(PushJournal.markCancelled(null));
        // 无参重载存在。
        PushJournal.write(file, new PushJournal.Plan(1, "r", "main", "x", "x", 1, 2, PushJournal.PHASE_TIMED_OUT,
                1, 10, 10, 0, 0, 1, 10, List.of(), null));
        assertTrue(PushJournal.markCancelled(file));
        assertEquals(PushJournal.PHASE_CANCELLED, PushJournal.read(file).phase());
    }
}
