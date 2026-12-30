package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T14 分片推送 journal 的纯逻辑测试：phase 分类（CANCEL_PENDING / 未完成 / 终态）、摘要/字节/时长/估算、
 * 以及无 helper 时 `PushJournal.markCancelled` 的原子确认。用真实 journal JSON 经 `PushJournal.read` 读取。
 */
class PendingPushTest {
    @TempDir
    Path temp;

    /** 写一个与 core PushJournal 字段一致的 journal：planned 批 × 200B；前 pushed 批 PUSHED；其后至多 1 批 COMMITTED。 */
    private Path writeJournal(String name, String phase, int planned, int pushed) throws IOException {
        long per = 200L;
        long plannedBytes = planned * per;
        long pushedBytes = pushed * per;
        long remaining = plannedBytes - pushedBytes;
        StringBuilder b = new StringBuilder("[");
        for (int i = 1; i <= planned; i++) {
            String st = i <= pushed ? PushJournal.BATCH_PUSHED
                    : (i == pushed + 1 ? PushJournal.BATCH_COMMITTED : PushJournal.BATCH_PENDING);
            boolean hasSha = i <= pushed || PushJournal.BATCH_COMMITTED.equals(st);
            if (i > 1) {
                b.append(',');
            }
            b.append("{\"index\":").append(i)
                    .append(",\"sha\":").append(hasSha ? "\"0123456789abcdef0123456789abcdef01234567\"" : "null")
                    .append(",\"files\":1,\"bytes\":").append(per)
                    .append(",\"state\":\"").append(st).append('"')
                    .append(",\"pushedAtMs\":").append(i <= pushed ? 1234 : 0)
                    .append('}');
        }
        b.append(']');
        String json = "{\"version\":1,\"repo\":\"E:/saves/T\",\"branch\":\"main\",\"runId\":\"run-1\",\"planId\":\"run-1\","
                + "\"createdAt\":1000,\"updatedAt\":2000,\"phase\":\"" + phase + "\","
                + "\"plannedBatches\":" + planned + ",\"plannedBytes\":" + plannedBytes + ",\"totalBytes\":" + plannedBytes + ","
                + "\"pushedBatches\":" + pushed + ",\"pushedBytes\":" + pushedBytes + ","
                + "\"pendingBatches\":" + (planned - pushed) + ",\"remainingBytes\":" + remaining + ","
                + "\"batches\":" + b + ",\"lastError\":null}";
        Path f = temp.resolve(name);
        Files.writeString(f, json, StandardCharsets.UTF_8);
        return f;
    }

    private PushJournal.Plan read(String name, String phase, int planned, int pushed) throws IOException {
        Path f = writeJournal(name, phase, planned, pushed);
        PushJournal.Plan p = PushJournal.read(f);
        assertNotNull(p, "PushJournal.read 应能解析测试 journal: " + name);
        return p;
    }

    @Test
    void screenClassificationForEveryPhase() throws IOException {
        for (String phase : new String[]{PushJournal.PHASE_ACTIVE, PushJournal.PHASE_TIMED_OUT,
                PushJournal.PHASE_INTERRUPTED, PushJournal.PHASE_FAILED}) {
            PushJournal.Plan p = read("unfinished-" + phase + ".json", phase, 5, 2);
            assertTrue(p.isUnfinished(), "未完成 phase: " + phase);
            assertFalse(p.isCancelPending(), "非 CANCEL_PENDING: " + phase);
            assertFalse(p.isFinal(), "未完成不是终态: " + phase);
            assertTrue(PendingPush.needsUnfinishedScreen(p), "应显示“分片推送未完成”: " + phase);
            assertFalse(PendingPush.needsCancelPendingScreen(p), "不应显示“上次取消尚未完成”: " + phase);
        }
        PushJournal.Plan cancelPending = read("cancel-pending.json", PushJournal.PHASE_CANCEL_PENDING, 5, 2);
        assertTrue(cancelPending.isCancelPending());
        assertTrue(cancelPending.isUnfinished());
        assertTrue(PendingPush.needsCancelPendingScreen(cancelPending), "CANCEL_PENDING 优先显示“上次取消尚未完成”");
        assertFalse(PendingPush.needsUnfinishedScreen(cancelPending), "CANCEL_PENDING 由取消界面处理，不重复弹未完成界面");

        for (String phase : new String[]{PushJournal.PHASE_COMPLETED, PushJournal.PHASE_CANCELLED}) {
            PushJournal.Plan p = read("final-" + phase + ".json", phase, 5, 5);
            assertTrue(p.isFinal(), "终态: " + phase);
            assertFalse(p.isUnfinished(), "终态不算未完成: " + phase);
            assertFalse(PendingPush.needsUnfinishedScreen(p), "终态不弹未完成界面: " + phase);
            assertFalse(PendingPush.needsCancelPendingScreen(p), "终态不弹取消界面: " + phase);
        }
        assertFalse(PendingPush.needsUnfinishedScreen(null));
        assertFalse(PendingPush.needsCancelPendingScreen(null));
    }

    @Test
    void summaryEstimatesFromRemainingBytes() throws IOException {
        PushJournal.Plan p = read("timedout.json", PushJournal.PHASE_TIMED_OUT, 5, 2);
        assertEquals(600L, PendingPush.remainingBytes(p));
        // resumePushSeconds(600) = 30 + ceil(600/524288) = 31
        assertEquals(31, HelperTimeouts.resumePushSeconds(600L));
        assertEquals(31, PendingPush.resumeTimeoutSeconds(p));
        // cancelSeconds(600) = 20 + ceil(600/16MiB) = 20 + 1 = 21（任何正字节数向上取整至少 1 秒）
        assertEquals(21, HelperTimeouts.cancelSeconds(600L));
        assertEquals(21_000L, PendingPush.cancelTimeoutMs(p));

        String sum = PendingPush.summary(p);
        assertTrue(sum.contains("已推 2/5 批"), sum);
        assertTrue(sum.contains("剩余 3 批"), sum);
        assertTrue(sum.contains("600 B"), sum);
        assertTrue(sum.contains("预计继续推送约 31 秒"), sum);
        assertTrue(PendingPush.phaseLabel(p.phase()).contains("后台推送超时"),
                "TIMED_OUT 的中文阶段标签: " + PendingPush.phaseLabel(p.phase()));
        assertFalse(sum.contains("已推 2/5 批") == false, "摘要应含进度");
        String csum = PendingPush.cancelSummary(p);
        assertTrue(csum.contains("已推 2/5 批") && csum.contains("剩余 3 批"), csum);
        assertTrue(csum.contains("600 B") && csum.contains("继续取消最长等待 21 秒"), csum);
        assertEquals("（无分片推送记录）", PendingPush.summary(null));
        assertEquals("（无分片推送记录）", PendingPush.cancelSummary(null));
        assertEquals(0L, PendingPush.remainingBytes(null));
    }

    @Test
    void timeoutFormulaBoundsAndScale() {
        assertEquals(30, HelperTimeouts.resumePushSeconds(0L));
        assertEquals(30, HelperTimeouts.resumePushSeconds(-5L));
        assertEquals(31, HelperTimeouts.resumePushSeconds(1L));
        assertEquals(31, HelperTimeouts.resumePushSeconds(524_288L));
        assertEquals(32, HelperTimeouts.resumePushSeconds(524_289L));
        // 1 GiB / 512 KiB = 2048 → 30+2048 = 2078
        assertEquals(2078, HelperTimeouts.resumePushSeconds(1024L * 1024L * 1024L));
        // 超过上限（30+ceil(bytes/512KiB) ≥ 3600 → bytes > 3570*512KiB）夹到 3600
        assertEquals(3600, HelperTimeouts.resumePushSeconds(10L * 1024 * 1024 * 1024));
        assertEquals(3600, HelperTimeouts.resumePushSeconds(Long.MAX_VALUE / 4));

        assertEquals(20, HelperTimeouts.cancelSeconds(0L));
        assertEquals(20, HelperTimeouts.cancelSeconds(-1L));
        assertEquals(21, HelperTimeouts.cancelSeconds(1L));
        assertEquals(21, HelperTimeouts.cancelSeconds(16L * 1024 * 1024));
        assertEquals(22, HelperTimeouts.cancelSeconds(16L * 1024 * 1024 + 1L));
        assertEquals(84, HelperTimeouts.cancelSeconds(1024L * 1024L * 1024L));
        assertEquals(180, HelperTimeouts.cancelSeconds(100L * 1024 * 1024 * 1024));
        assertEquals(180, HelperTimeouts.cancelSeconds(Long.MAX_VALUE / 4));
    }

    @Test
    void formatBytesAndDuration() {
        assertEquals("0 B", PendingPush.formatBytes(0));
        assertEquals("0 B", PendingPush.formatBytes(-3));
        assertEquals("1023 B", PendingPush.formatBytes(1023));
        assertEquals("1.0 KiB", PendingPush.formatBytes(1024));
        assertEquals("512.0 KiB", PendingPush.formatBytes(524_288));
        assertEquals("1.0 MiB", PendingPush.formatBytes(1024L * 1024));
        assertEquals("1.5 MiB", PendingPush.formatBytes(1024L * 1024 + 512L * 1024));
        assertEquals("1.00 GiB", PendingPush.formatBytes(1024L * 1024 * 1024));

        assertEquals("0 秒", PendingPush.formatDuration(0));
        assertEquals("0 秒", PendingPush.formatDuration(-4));
        assertEquals("30 秒", PendingPush.formatDuration(30));
        assertEquals("59 秒", PendingPush.formatDuration(59));
        assertEquals("1 分钟", PendingPush.formatDuration(60));
        assertEquals("1 分 30 秒", PendingPush.formatDuration(90));
        assertEquals("1 小时", PendingPush.formatDuration(3600));
        assertEquals("1 小时 1 分", PendingPush.formatDuration(3660));
    }

    @Test
    void phaseLabels() {
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_ACTIVE).contains("进行中"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_TIMED_OUT).contains("超时"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_INTERRUPTED).contains("中断"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_CANCEL_PENDING).contains("取消"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_CANCELLED).contains("已取消"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_COMPLETED).contains("完成"));
        assertTrue(PendingPush.phaseLabel(PushJournal.PHASE_FAILED).contains("失败"));
        assertEquals("未知状态", PendingPush.phaseLabel(null));
        assertEquals("CUSTOM", PendingPush.phaseLabel("CUSTOM"));
    }

    @Test
    void markCancelledConfirmsCancelWithoutHelper() throws IOException {
        Path f = writeJournal("real-timedout.json", PushJournal.PHASE_TIMED_OUT, 5, 2);
        PushJournal.Plan before = PushJournal.read(f);
        assertNotNull(before);
        assertTrue(PendingPush.needsUnfinishedScreen(before));

        boolean ok = PushJournal.markCancelled(f, "test: user cancelled cancelled/unfinished push");
        assertTrue(ok, "markCancelled 应成功写回 CANCELLED");
        PushJournal.Plan after = PushJournal.read(f);
        assertNotNull(after);
        assertEquals(PushJournal.PHASE_CANCELLED, after.phase());
        assertTrue(after.isFinal());
        assertFalse(after.isUnfinished());
        assertFalse(PendingPush.needsUnfinishedScreen(after));
        assertFalse(PendingPush.needsCancelPendingScreen(after));
        assertEquals(0, after.pendingBatches(), "取消后 pendingBatches 归零");
        assertEquals(0L, after.remainingBytes(), "取消后 remainingBytes 归零");
        assertTrue(after.pushedBatches() >= 0, "既有已推批次计数保留/不崩溃");

        // 缺失文件：false 且不抛。
        Path missing = temp.resolve("no-such-journal.json");
        assertFalse(PushJournal.markCancelled(missing, "missing"), "缺失 journal 的 markCancelled 应返回 false 不抛");
        // 损坏文件：false 且不抛。
        Path broken = temp.resolve("broken.json");
        Files.writeString(broken, "{not json", StandardCharsets.UTF_8);
        assertFalse(PushJournal.markCancelled(broken, "broken"), "损坏 journal 的 markCancelled 应返回 false 不抛");
        assertNull(PushJournal.read(missing));
    }

    @Test
    void cancelPendingStaysPendingUntilConfirmed() throws IOException {
        Path f = writeJournal("cancel-pending-real.json", PushJournal.PHASE_CANCEL_PENDING, 5, 2);
        PushJournal.Plan p = PushJournal.read(f);
        assertNotNull(p);
        assertTrue(PendingPush.needsCancelPendingScreen(p));
        assertEquals(PushJournal.PHASE_CANCEL_PENDING, p.phase());
        // 仅读取不会改变 journal（仍 CANCEL_PENDING）；确认取消必须显式 markCancelled。
        assertTrue(PushJournal.read(f).isCancelPending());
        assertTrue(PushJournal.markCancelled(f, "helper exited; confirm cancel"));
        PushJournal.Plan done = PushJournal.read(f);
        assertNotNull(done);
        assertFalse(done.isCancelPending());
        assertEquals(PushJournal.PHASE_CANCELLED, done.phase());
    }

    @Test
    void journalFileIsInsideDotGitAndNotWorktree() {
        Path repo = temp.resolve("saves").resolve("World");
        Path f = PushJournal.defaultFile(repo);
        assertEquals(PushJournal.fileFor(repo), f);
        assertTrue(f.endsWith(Path.of(".git", "savesync", "push-journal.json")), f.toString());
        assertFalse(f.startsWith(repo.resolve("region")), "journal 不写工作区 region");
        assertTrue(f.toAbsolutePath().normalize().toString().replace('\\', '/').contains("/.git/savesync/push-journal.json"));
    }
}
