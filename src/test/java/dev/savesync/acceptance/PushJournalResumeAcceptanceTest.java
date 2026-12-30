package dev.savesync.acceptance;

import dev.savesync.core.SyncService;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.PendingPush;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * J/K/L 组（task-14 追加需求）：分片推送 journal + helper 总超时自动关闭 + 续推/续取消。
 *
 * <ul>
 *   <li>J-01：PushJournal 契约（字段/原子写/损坏容忍/phase 语义/markCancelled/markResuming）+
 *       PendingPush 门禁纯逻辑 + HelperTimeouts 公式 + 配置默认/边界；</li>
 *   <li>K-01：helper {@code --timeout-seconds 7} + 慢 receive-pack 多批 → 到点自动取消：journal TIMED_OUT、
 *       state FAILED 终态、exit 1、helper 自行退出、首批已推不丢；随后 {@code --resume} 只续推未推批次/剩余改动，
 *       不重复推已 PUSHED 批次，journal COMPLETED、本地=远端、exit 0；</li>
 *   <li>L-01：PUSHING 中 control 取消 → journal CANCELLED（已推首批保留、未推批标 CANCELLED）→ {@code --resume}
 *       续推完成 COMPLETED；以及 CANCEL_PENDING 的“续取消”语义（helper 死 → markCancelled 确认 CANCELLED；
 *       helper 活 → 仍显示继续取消界面，旧 requestId 的 ack/CANCEL_FAILED 不解除）。</li>
 * </ul>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("J/K/L. 分片推送 journal：超时自动关闭、续推不重复、取消与续取消")
class PushJournalResumeAcceptanceTest extends AcceptanceTestBase {

    private static final String MAIN_CLASS = "dev.savesync.helper.PushHelperMain";
    private static final String TOKEN_ENV = "SAVESYNC_GITHUB_TOKEN";
    /** 明显非真实的 canary（带 ghp_ 形态以便 SecretRedactor 的模式脱敏可命中；仅用于泄漏检测）。 */
    private static final String CANARY = "ghp_CANARYjournal5a7c1e9d2f4b8063abcd1234";
    private static final Pattern KEY_RE = Pattern.compile("^[0-9a-f]{16}$");

    // ------------------------------------------------------------------
    // J-01: journal 契约 + PendingPush 纯逻辑 + HelperTimeouts 公式
    // ------------------------------------------------------------------

    @Test
    @DisplayName("J-01 PushJournal 字段/原子写/roundtrip/损坏容忍/phase 语义/markCancelled/markResuming + PendingPush 门禁判定/摘要/格式化 + HelperTimeouts 公式与边界")
    void j01_pushJournalContract_pendingPush_and_timeoutFormulas() throws Exception {
        requireTestRoot();
        Path caseDir = freshCase("t14", "j01-journal-contract");
        try {
            Path repo = caseDir.resolve("saves/联机");
            Files.createDirectories(repo);
            Path journalFile = PushJournal.defaultFile(repo);
            assertEquals(repo.toAbsolutePath().normalize().resolve(".git/savesync/push-journal.json"), journalFile,
                    "journal 默认路径应为 <repo>/.git/savesync/push-journal.json");
            assertEquals(".git/savesync/push-journal.json", PushJournal.RELATIVE_PATH);
            assertEquals(1, PushJournal.VERSION);

            // ---- 常量/集合 ----
            assertEquals(PushJournal.PHASE_ACTIVE, "ACTIVE");
            assertEquals(PushJournal.PHASE_TIMED_OUT, "TIMED_OUT");
            assertEquals(PushJournal.PHASE_INTERRUPTED, "INTERRUPTED");
            assertEquals(PushJournal.PHASE_CANCEL_PENDING, "CANCEL_PENDING");
            assertEquals(PushJournal.PHASE_CANCELLED, "CANCELLED");
            assertEquals(PushJournal.PHASE_COMPLETED, "COMPLETED");
            assertEquals(PushJournal.PHASE_FAILED, "FAILED");
            assertEquals(List.of("PENDING", "COMMITTED", "PUSHED", "CANCELLED"),
                    List.of(PushJournal.BATCH_PENDING, PushJournal.BATCH_COMMITTED, PushJournal.BATCH_PUSHED, PushJournal.BATCH_CANCELLED));

            // ---- newPlan ----
            long now = System.currentTimeMillis();
            PushJournal.Plan fresh = PushJournal.newPlan(repo, "main", null, now);
            log("newPlan: " + fresh);
            assertEquals(1, fresh.version());
            assertEquals(HelperIpc.normalizeRepoPath(repo), fresh.repo(), "repo 应为规范化正斜杠路径");
            assertTrue(fresh.repo().endsWith("/saves/联机"));
            assertEquals("main", fresh.branch());
            assertNotNull(fresh.runId());
            assertFalse(fresh.runId().isBlank());
            assertEquals(fresh.runId(), fresh.planId(), "新 plan 的 planId 应等于 runId");
            assertEquals(now, fresh.createdAt());
            assertEquals(now, fresh.updatedAt());
            assertEquals("ACTIVE", fresh.phase());
            assertEquals(0, fresh.plannedBatches());
            assertEquals(0L, fresh.plannedBytes());
            assertEquals(0, fresh.pushedBatches());
            assertEquals(0L, fresh.pushedBytes());
            assertEquals(0, fresh.pendingBatches());
            assertEquals(0L, fresh.remainingBytes());
            assertTrue(fresh.batches().isEmpty());
            assertNull(fresh.lastError());
            assertTrue(fresh.isUnfinished(), "ACTIVE 属于未完成/需注意");
            assertFalse(fresh.isCancelPending());
            assertFalse(fresh.isFinal());
            assertFalse(fresh.isCompleted());
            String fixedRun = "run-fixed-123";
            PushJournal.Plan fixed = PushJournal.newPlan(repo, "main", fixedRun, now);
            assertEquals(fixedRun, fixed.runId());
            assertEquals(fixedRun, fixed.planId());

            // ---- 构造多批 Plan 并 roundtrip：b1 PUSHED、b2 COMMITTED、b3 PENDING ----
            String sha1 = "1".repeat(40);
            String sha2 = "2".repeat(40);
            List<PushJournal.Batch> batches = List.of(
                    new PushJournal.Batch(1, sha1, 1, 100L, PushJournal.BATCH_PUSHED, now - 500L),
                    new PushJournal.Batch(2, sha2, 2, 250L, PushJournal.BATCH_COMMITTED, 0L),
                    new PushJournal.Batch(3, null, 1, 50L, PushJournal.BATCH_PENDING, 0L));
            PushJournal.Plan mixed = new PushJournal.Plan(1, fresh.repo(), "main", "run-x", "run-x", now - 1000L, now,
                    PushJournal.PHASE_TIMED_OUT, 3, 400L, 400L, 1, 100L, 2, 300L, batches, "总超时（7s）；PUSH_CANCELLED；已推 1/3 批");
            PushJournal.write(journalFile, mixed);
            PushJournal.Plan got = PushJournal.read(journalFile);
            assertNotNull(got, "写入的 journal 应可读回");
            assertEquals(1, got.version());
            assertEquals(mixed.repo(), got.repo());
            assertEquals("main", got.branch());
            assertEquals("run-x", got.runId());
            assertEquals("run-x", got.planId());
            assertEquals(now - 1000L, got.createdAt());
            assertEquals(now, got.updatedAt());
            assertEquals("TIMED_OUT", got.phase());
            assertEquals(3, got.plannedBatches());
            assertEquals(400L, got.plannedBytes());
            assertEquals(400L, got.totalBytes());
            assertEquals(1, got.pushedBatches());
            assertEquals(100L, got.pushedBytes());
            assertEquals(2, got.pendingBatches());
            assertEquals(300L, got.remainingBytes());
            assertEquals(3, got.batches().size());
            PushJournal.Batch b1 = got.batches().get(0);
            assertEquals(1, b1.index());
            assertEquals(sha1, b1.sha());
            assertEquals(1, b1.files());
            assertEquals(100L, b1.bytes());
            assertEquals("PUSHED", b1.state());
            assertTrue(b1.isPushed());
            assertEquals(now - 500L, b1.pushedAtMs());
            PushJournal.Batch b2 = got.batches().get(1);
            assertEquals(2, b2.index());
            assertEquals(sha2, b2.sha());
            assertEquals("COMMITTED", b2.state());
            assertFalse(b2.isPushed());
            assertEquals(0L, b2.pushedAtMs());
            PushJournal.Batch b3 = got.batches().get(2);
            assertEquals("PENDING", b3.state());
            assertNull(b3.sha());
            assertTrue(got.lastError().contains("总超时"));
            assertTrue(got.isUnfinished());
            assertFalse(got.isCancelPending());
            assertFalse(got.isFinal());
            assertFalse(got.isCompleted());

            // JSON 字段名/结构 + 原子写无 tmp 残留 + 无 token 泄漏（lastError 中放 canary，应被脱敏）
            String raw = readText(journalFile);
            for (String key : List.of("\"version\"", "\"repo\"", "\"branch\"", "\"runId\"", "\"planId\"", "\"createdAt\"",
                    "\"updatedAt\"", "\"phase\"", "\"plannedBatches\"", "\"plannedBytes\"", "\"pushedBatches\"", "\"pushedBytes\"",
                    "\"pendingBatches\"", "\"remainingBytes\"", "\"batches\"", "\"lastError\"")) {
                assertTrue(raw.contains(key), "journal JSON 应含字段 " + key + ":\n" + raw);
            }
            for (String bkey : List.of("\"index\"", "\"sha\"", "\"files\"", "\"bytes\"", "\"state\"", "\"pushedAtMs\"")) {
                assertTrue(raw.contains(bkey), "batches[] JSON 应含字段 " + bkey + ":\n" + raw);
            }
            try (var s = Files.list(journalFile.getParent())) {
                List<String> leftovers = s.map(p -> p.getFileName().toString()).filter(n -> n.contains(".tmp-")).toList();
                assertEquals(List.of(), leftovers, "原子写后不应残留 .tmp-* 文件: " + leftovers);
            }
            PushJournal.Plan secretPlan = new PushJournal.Plan(1, fresh.repo(), "main", "run-s", "run-s", now, now,
                    "FAILED", 1, 10L, 10L, 0, 0L, 1, 10L, List.of(new PushJournal.Batch(1, null, 1, 10L, "PENDING", 0L)),
                    "失败 token=" + CANARY + " Authorization: basic " + CANARY);
            PushJournal.write(journalFile, secretPlan);
            String rawSecret = readText(journalFile);
            assertFalse(rawSecret.contains(CANARY), "journal 文件不得含 token/凭据原文");
            assertFalse(PushJournal.read(journalFile).lastError().contains(CANARY), "lastError 应已脱敏");

            // ---- 损坏/缺失容忍 ----
            assertNull(PushJournal.read(caseDir.resolve("no-such-journal.json")), "缺失 journal 应返回 null");
            Path bad = caseDir.resolve("bad-journal.json");
            Files.writeString(bad, "{not json", StandardCharsets.UTF_8);
            assertNull(PushJournal.read(bad), "损坏 journal 应返回 null 不抛");
            Files.writeString(bad, "{\"phase\":\"NOT_A_PHASE\"}", StandardCharsets.UTF_8);
            assertNull(PushJournal.read(bad), "非法 phase 应返回 null");

            // ---- 写回 mixed 供后续 phase 判定 ----
            PushJournal.write(journalFile, mixed);
            // phase 语义：未完成 = ACTIVE/TIMED_OUT/INTERRUPTED/FAILED/CANCEL_PENDING；终态 = COMPLETED/CANCELLED
            for (String ph : List.of("ACTIVE", "TIMED_OUT", "INTERRUPTED", "FAILED", "CANCEL_PENDING")) {
                PushJournal.Plan p = withPhase(mixed, ph);
                assertTrue(p.isUnfinished(), ph + " 应为未完成/需注意");
                assertFalse(p.isFinal(), ph + " 非终态");
                if ("CANCEL_PENDING".equals(ph)) {
                    assertTrue(p.isCancelPending());
                    assertTrue(PendingPush.needsCancelPendingScreen(p), "CANCEL_PENDING 应优先显示“继续取消”界面");
                    assertFalse(PendingPush.needsUnfinishedScreen(p), "CANCEL_PENDING 不应显示普通“未完成”界面");
                } else {
                    assertFalse(p.isCancelPending());
                    assertFalse(PendingPush.needsCancelPendingScreen(p));
                    assertTrue(PendingPush.needsUnfinishedScreen(p), ph + " 且无活跃 helper 时应显示“分片推送未完成”界面");
                }
            }
            for (String ph : List.of("COMPLETED", "CANCELLED")) {
                PushJournal.Plan p = withPhase(mixed, ph);
                assertFalse(p.isUnfinished(), ph + " 应不再提示");
                assertTrue(p.isFinal(), ph + " 应终态");
                assertFalse(PendingPush.needsCancelPendingScreen(p));
                assertFalse(PendingPush.needsUnfinishedScreen(p));
                if ("COMPLETED".equals(ph)) {
                    assertTrue(p.isCompleted());
                } else {
                    assertFalse(p.isCompleted());
                }
            }
            assertFalse(PendingPush.needsCancelPendingScreen(null));
            assertFalse(PendingPush.needsUnfinishedScreen(null));

            // ---- PendingPush 摘要/估算/格式化 ----
            assertEquals(300L, PendingPush.remainingBytes(mixed));
            assertEquals(0L, PendingPush.remainingBytes(null));
            assertEquals(HelperTimeouts.resumePushSeconds(300L), PendingPush.resumeTimeoutSeconds(mixed), "resume 超时 = HelperTimeouts.resumePushSeconds(remainingBytes)");
            // 有未推字节（300B > 0）→ 30 + ceil(300/512KiB)=31s；0 字节才是 30s
            assertEquals(31, PendingPush.resumeTimeoutSeconds(mixed), "300B 剩余 → 30+1=31s");
            assertEquals(HelperTimeouts.cancelSeconds(300L) * 1000L, PendingPush.cancelTimeoutMs(mixed), "cancel 等待 = cancelSeconds(remainingBytes)*1000");
            assertEquals(21_000L, PendingPush.cancelTimeoutMs(mixed), "300B 剩余 → 20+1=21s");
            assertEquals(30, PendingPush.resumeTimeoutSeconds(null), "无剩余字节（0B）→ 30s");
            assertEquals(20_000L, PendingPush.cancelTimeoutMs(null));
            String sum = PendingPush.summary(mixed);
            log("PendingPush.summary = " + sum);
            assertTrue(sum.contains("已推 1/3 批") && sum.contains("剩余 2 批约 300 B") && sum.contains("预计继续推送约 31 秒"),
                    "未完成摘要格式不符: " + sum);
            String csum = PendingPush.cancelSummary(mixed);
            log("PendingPush.cancelSummary = " + csum);
            assertTrue(csum.contains("已推 1/3 批") && csum.contains("剩余 2 批约 300 B") && csum.contains("继续取消最长等待 21 秒"),
                    "取消待确认摘要格式不符: " + csum);
            assertEquals("（无分片推送记录）", PendingPush.summary(null));
            assertEquals("（无分片推送记录）", PendingPush.cancelSummary(null));
            assertEquals("0 B", PendingPush.formatBytes(0));
            assertEquals("0 B", PendingPush.formatBytes(-5));
            assertEquals("1023 B", PendingPush.formatBytes(1023));
            assertEquals("1.0 KiB", PendingPush.formatBytes(1024));
            assertEquals("1.5 KiB", PendingPush.formatBytes(1536));
            assertEquals("1.0 MiB", PendingPush.formatBytes(1024L * 1024L));
            assertEquals("3.00 GiB", PendingPush.formatBytes(3L * 1024 * 1024 * 1024));
            assertEquals("0 秒", PendingPush.formatDuration(0));
            assertEquals("45 秒", PendingPush.formatDuration(45));
            assertEquals("1 分钟", PendingPush.formatDuration(60));
            assertEquals("1 分 30 秒", PendingPush.formatDuration(90));
            assertEquals("1 小时", PendingPush.formatDuration(3600));
            assertEquals("1 小时 1 分", PendingPush.formatDuration(3660));
            assertEquals("0 秒", PendingPush.formatDuration(-3));
            for (String ph : List.of("ACTIVE", "TIMED_OUT", "INTERRUPTED", "CANCEL_PENDING", "CANCELLED", "COMPLETED", "FAILED")) {
                String lbl = PendingPush.phaseLabel(ph);
                assertNotNull(lbl);
                assertFalse(lbl.isBlank());
                assertNotEquals(ph, lbl, "已知 phase 应有中文标签: " + ph);
            }
            assertEquals("未知状态", PendingPush.phaseLabel(null));
            assertEquals("未知状态", PendingPush.phaseLabel("  "));
            assertEquals("WEIRD", PendingPush.phaseLabel("WEIRD"));
            assertEquals("取消尚未确认", PendingPush.phaseLabel("CANCEL_PENDING"));

            // ---- markCancelled（helper 死时模组确认取消）：PUSHED 保留，其余→CANCELLED，pending/remaining 归零 ----
            PushJournal.write(journalFile, mixed);
            assertTrue(PushJournal.markCancelled(journalFile, "用户继续取消：helper 已退出，确认取消"), "markCancelled 应成功写回");
            PushJournal.Plan cancelled = PushJournal.read(journalFile);
            assertNotNull(cancelled);
            assertEquals("CANCELLED", cancelled.phase());
            assertTrue(cancelled.isFinal());
            assertFalse(cancelled.isCompleted());
            assertFalse(cancelled.isUnfinished());
            assertEquals(1, cancelled.pushedBatches(), "已 PUSHED 批次数应保留");
            assertEquals(100L, cancelled.pushedBytes(), "已推字节应保留（不可撤回）");
            assertEquals(0, cancelled.pendingBatches(), "取消后 pendingBatches 归零");
            assertEquals(0L, cancelled.remainingBytes(), "取消后 remainingBytes 归零");
            assertEquals(1, cancelled.batches().size() - 2);
            assertEquals("PUSHED", cancelled.batches().get(0).state(), "已推首批保持 PUSHED");
            assertEquals(sha1, cancelled.batches().get(0).sha());
            assertEquals("CANCELLED", cancelled.batches().get(1).state(), "COMMITTED 未推批应改 CANCELLED");
            assertEquals(sha2, cancelled.batches().get(1).sha(), "未推批的 commit SHA 记录应保留（本地提交仍在）");
            assertEquals("CANCELLED", cancelled.batches().get(2).state());
            assertTrue(cancelled.lastError().contains("继续取消"), "markCancelled 原因应写入 lastError");
            assertEquals(mixed.runId(), cancelled.runId(), "取消不应改 runId");
            assertFalse(PushJournal.markCancelled(caseDir.resolve("missing-journal.json")), "缺失 journal 的 markCancelled 应返回 false");
            assertFalse(PushJournal.markResuming(caseDir.resolve("missing-journal.json")), "缺失 journal 的 markResuming 应返回 false");

            // ---- markResuming：TIMED_OUT → ACTIVE，保留 runId/createdAt/batches，未 PUSHED 批保持 ----
            PushJournal.write(journalFile, mixed);
            assertTrue(PushJournal.markResuming(journalFile), "markResuming 应成功写回");
            PushJournal.Plan resuming = PushJournal.read(journalFile);
            assertNotNull(resuming);
            assertEquals("ACTIVE", resuming.phase());
            assertEquals("run-x", resuming.runId(), "resume 应沿用 runId");
            assertEquals("run-x", resuming.planId());
            assertEquals(mixed.createdAt(), resuming.createdAt(), "resume 应沿用 createdAt");
            assertEquals(1, resuming.pushedBatches(), "已 PUSHED 计数保留");
            assertEquals(100L, resuming.pushedBytes());
            assertEquals(3, resuming.batches().size());
            assertEquals("PUSHED", resuming.batches().get(0).state());
            assertEquals("COMMITTED", resuming.batches().get(1).state());
            assertEquals("PENDING", resuming.batches().get(2).state());
            assertTrue(resuming.isUnfinished());
            assertFalse(resuming.isFinal());

            // ---- HelperTimeouts 公式 ----
            assertEquals(3600, HelperTimeouts.DEFAULT_TIMEOUT_SECONDS);
            assertEquals(60, HelperTimeouts.MIN_TIMEOUT_SECONDS);
            assertEquals(86_400, HelperTimeouts.MAX_TIMEOUT_SECONDS);
            assertEquals(5, HelperTimeouts.CLI_MIN_TIMEOUT_SECONDS);
            // resumePushSeconds = clamp(30 + ceil(bytes / 524288), 30, 3600)
            assertEquals(30, HelperTimeouts.resumePushSeconds(-1L), "负字节按 0 → 30");
            assertEquals(30, HelperTimeouts.resumePushSeconds(0L));
            assertEquals(31, HelperTimeouts.resumePushSeconds(1L), "1 B → 30+1");
            assertEquals(31, HelperTimeouts.resumePushSeconds(524_288L), "恰 512KiB → 30+1");
            assertEquals(32, HelperTimeouts.resumePushSeconds(524_289L), "512KiB+1 → 30+2");
            assertEquals(30 + 20, HelperTimeouts.resumePushSeconds(20L * 524_288L), "20×512KiB → 50");
            assertEquals(3600, HelperTimeouts.resumePushSeconds(3570L * 524_288L), "恰达上限 3600");
            assertEquals(3600, HelperTimeouts.resumePushSeconds(5000L * 524_288L), "超上限封顶 3600");
            assertEquals(3600, HelperTimeouts.resumePushSeconds(1L << 40), "超大字节封顶 3600");
            assertEquals(3599, HelperTimeouts.resumePushSeconds(3569L * 524_288L), "上限前一刻为 3599");
            // cancelSeconds = clamp(20 + ceil(bytes / 16MiB), 20, 180)
            long mib = 1024L * 1024L;
            assertEquals(20, HelperTimeouts.cancelSeconds(-1L));
            assertEquals(20, HelperTimeouts.cancelSeconds(0L));
            assertEquals(21, HelperTimeouts.cancelSeconds(1L));
            assertEquals(21, HelperTimeouts.cancelSeconds(16L * mib), "恰 16MiB → 20+1");
            assertEquals(22, HelperTimeouts.cancelSeconds(16L * mib + 1L), "16MiB+1 → 20+2");
            assertEquals(20 + 10, HelperTimeouts.cancelSeconds(160L * mib), "160MiB → 30");
            assertEquals(180, HelperTimeouts.cancelSeconds(160L * 16L * mib), "恰达上限 180");
            assertEquals(180, HelperTimeouts.cancelSeconds(500L * 16L * mib), "超上限封顶 180");
            assertEquals(179, HelperTimeouts.cancelSeconds(159L * 16L * mib), "上限前一刻 179");
            // clampTimeoutSeconds（配置范围 60..86400）
            assertEquals(60, HelperTimeouts.clampTimeoutSeconds(0), "0 → 60");
            assertEquals(60, HelperTimeouts.clampTimeoutSeconds(59), "59 → 60");
            assertEquals(60, HelperTimeouts.clampTimeoutSeconds(60));
            assertEquals(3600, HelperTimeouts.clampTimeoutSeconds(3600));
            assertEquals(86_400, HelperTimeouts.clampTimeoutSeconds(86_400));
            assertEquals(86_400, HelperTimeouts.clampTimeoutSeconds(90_000));
            log("J-01 PASS: PushJournal/PendingPush/HelperTimeouts contract verified");
        } finally {
            deleteTree(caseDir);
        }
    }

    // ------------------------------------------------------------------
    // K-01: 总超时自动关闭 → TIMED_OUT → --resume 续推 → COMPLETED
    // ------------------------------------------------------------------

    @Test
    @DisplayName("K-01 helper --timeout-seconds 10 + 慢 receive-pack 多批（首批快、第二批起 sleep 15）：到点自动取消→journal TIMED_OUT/state FAILED/exit 1/自动退出/首批已推保留；--resume 只续推未推批次与剩余改动（不重复推 PUSHED）→journal COMPLETED/本地=远端/exit 0")
    void k01_timeoutAutoClose_thenResumeCompletesWithoutRepushingPushedBatches() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("t14", "k01-timeout-resume", baseSaveFiles());
        Path gameDir = fc.caseDir().resolve("game");
        Path stateDir = HelperIpc.helpersDir(gameDir);
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nTIMEOUT-EDIT\n");
            writeText(b.resolve("batch-a.txt"), "batch-a content\n");
            writeText(b.resolve("batch-b.txt"), "batch-b content\n");
            writeText(b.resolve("batch-c.txt"), "batch-c content\n");
            Path journalFile = PushJournal.defaultFile(b).toAbsolutePath().normalize();
            // 确定性慢推：receive-pack 第 1 次调用快（首批成功），从第 2 次起 sleep 15s（第二批必被超时 10s 打断，无时序竞态）
            Path script = fc.caseDir().resolve("slow-receive-pack-t14.sh");
            writeLf(script, counterReceivePackScript(fc.caseDir()));
            gitOk(b, "config", "remote.origin.receivepack", "sh " + msysPath(script));
            gitOk(b, "config", "core.autocrlf", "false");
            String key = HelperIpc.repoKey(b);

            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            // 不传 --journal-file → 使用默认 <repo>/.git/savesync/push-journal.json；--timeout-seconds 10
            List<String> args = helperArgs(b, deadPid, fc.bare(), stateDir, logFile, false, "10", "0");
            replaceArg(args, "--push-batch-max-files", "1");
            replaceArg(args, "--push-batch-bytes", "1048576");
            HelperProc hp = startHelper(fc.caseDir(), args, Map.of(), CANARY);
            try {
                long t0 = System.nanoTime();
                int exit = awaitExit(hp.process, 60);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                String logText = readText(logFile);
                log("timeout helper exit=" + exit + " elapsedMs=" + elapsedMs);
                assertEquals(1, exit, "总超时导致 autoPush 未完成 → helper 应 exit 1（EXIT_SYNC_FAILED）");
                assertTrue(elapsedMs < 45_000L, "应在总超时 10s 附近自动结束并退出（实测 " + elapsedMs + "ms）");
                assertTrue(hp.process.isAlive() == false, "helper 应已自动退出（不残留后台进程）");

                // ---- journal = TIMED_OUT，首批 PUSHED、第二批 COMMITTED，未推字节/批次保留 ----
                assertTrue(Files.isRegularFile(journalFile), "默认 journal 文件应存在: " + journalFile);
                PushJournal.Plan j = PushJournal.read(journalFile);
                assertNotNull(j, "journal 应可读");
                log("TIMED_OUT journal: phase=" + j.phase() + " planned=" + j.plannedBatches() + " pushed=" + j.pushedBatches()
                        + " pending=" + j.pendingBatches() + " plannedBytes=" + j.plannedBytes() + " pushedBytes=" + j.pushedBytes()
                        + " remaining=" + j.remainingBytes() + " batches=" + j.batches().stream()
                        .map(x -> x.index() + ":" + x.state() + ":" + (x.sha() == null ? "-" : x.sha().substring(0, 8)) + ":" + x.bytes()).toList());
                assertEquals("TIMED_OUT", j.phase(), "总超时后 journal.phase 应为 TIMED_OUT");
                assertTrue(j.isUnfinished());
                assertFalse(j.isFinal(), "TIMED_OUT 非终态（下次可续推）");
                assertFalse(j.isCancelPending());
                assertTrue(PendingPush.needsUnfinishedScreen(j), "TIMED_OUT 且 helper 已退出 → 应显示“分片推送未完成”界面");
                assertFalse(PendingPush.needsCancelPendingScreen(j));
                assertEquals("main", j.branch());
                assertTrue(j.repo().endsWith("/device-b"), "journal.repo 应为规范化 repo 路径: " + j.repo());
                assertFalse(j.runId() == null || j.runId().isBlank());
                assertEquals(j.runId(), j.planId());
                assertTrue(j.plannedBatches() >= 4, "多批计划应 ≥4 批（.gitignore+level.dat+a/b/c），实际 " + j.plannedBatches());
                assertEquals(1, j.pushedBatches(), "超时时应恰好已成功推送首批");
                assertTrue(j.pushedBytes() > 0, "已推字节应 >0");
                assertTrue(j.pendingBatches() >= 1, "应有未推批次");
                assertEquals(j.plannedBatches() - j.pushedBatches(), j.pendingBatches(), "pendingBatches 应 = planned - pushed");
                assertEquals(j.plannedBytes() - j.pushedBytes(), j.remainingBytes(), "remainingBytes 应 = plannedBytes - pushedBytes");
                assertTrue(j.remainingBytes() > 0, "应有未推字节");
                assertTrue(j.batches().size() >= 2, "至少记录首批 PUSHED + 第二批 COMMITTED，实际 " + j.batches().size());
                PushJournal.Batch first = j.batches().get(0);
                assertEquals(1, first.index());
                assertEquals("PUSHED", first.state(), "首批应为 PUSHED");
                assertNotNull(first.sha());
                assertTrue(first.pushedAtMs() > 0, "PUSHED 批应有 pushedAtMs");
                assertTrue(first.bytes() > 0);
                boolean sawCommitted = false;
                for (PushJournal.Batch x : j.batches()) {
                    if (x.index() > 1 && "COMMITTED".equals(x.state())) {
                        sawCommitted = true;
                        assertNotNull(x.sha(), "COMMITTED 批应记录 commit SHA");
                        assertEquals(0L, x.pushedAtMs(), "未推批 pushedAtMs 应为 0");
                    }
                }
                assertTrue(sawCommitted, "超时中断的第二批应记录为 COMMITTED（含 SHA、未推）: " + j.batches());
                assertNotNull(j.lastError());
                assertTrue(j.lastError().contains("超时") || j.lastError().contains("TIMED_OUT"), "lastError 应说明超时: " + j.lastError());
                assertFalse(j.lastError().contains(CANARY), "journal 不得含 token");

                // journal 在 .git 内、不污染工作区/不被跟踪
                assertEquals(b.toAbsolutePath().normalize().resolve(".git/savesync/push-journal.json"), journalFile);
                assertFalse(trackedInIndex(b).stream().anyMatch(p -> p.contains("push-journal")), "journal 不得被跟踪");
                assertFalse(treePaths(fc.bare(), "refs/heads/main").stream().anyMatch(p -> p.contains("push-journal")), "journal 不得进入远端树");
                assertTrue(statusEntries(b).stream().noneMatch(s -> s.contains("push-journal")), "journal 不得出现在工作区状态: " + statusEntries(b));

                // ---- state = FAILED 终态；记 CANCELLED（超时以 cancelRunning 中止 autoPush）；首批计数保留 ----
                HelperIpc.State st = HelperIpc.readState(stateDir, key);
                assertNotNull(st, "state 应存在");
                log("TIMED_OUT state: phase=" + st.phase() + " final=" + st.isFinal() + " errorCode=" + st.errorCode()
                        + " commits=" + st.commitsCreated() + " batchesPushed=" + st.batchesPushed() + " pendingRemaining=" + st.pendingRemaining()
                        + " localHead=" + st.localHead() + " remoteHead=" + st.remoteHead());
                assertEquals("FAILED", st.phase(), "总超时后 state.phase 应为 FAILED（终态）");
                assertTrue(st.isFinal(), "state 应为终态 final=true");
                assertFalse(st.cancelRequested(), "总超时不等于用户取消请求（cancelRequested=false）");
                assertEquals("CANCELLED", st.errorCode(), "超时中止 autoPush 的 errorCode 应为 CANCELLED");
                assertEquals(hp.process.pid(), st.helperPid());
                assertTrue(st.commitsCreated() >= 2, "超时前已创建 ≥2 个本地提交，实际 " + st.commitsCreated());
                assertEquals(1, st.batchesPushed(), "state.batchesPushed 应为 1");
                assertTrue(st.pendingRemaining() >= 1, "state.pendingRemaining 应 ≥1");

                // ---- 远端只到首批；本地提交与工作区改动保留 ----
                String remoteAfterTimeout = remoteHead(fc.bare(), "main");
                String localAfterTimeout = head(b);
                List<String[]> pushesBefore = readPushLog(fc.pushLog());
                log("after timeout: local=" + localAfterTimeout + " remote=" + remoteAfterTimeout + " pushes=" + pushesBefore.size());
                assertEquals(first.sha(), remoteAfterTimeout, "远端 main 应恰好是首批 PUSHED 的 commit");
                assertNotEquals(remoteAfterTimeout, localAfterTimeout, "本地应领先远端（剩余批次未推）");
                assertTrue(pushesBefore.size() >= 1 && pushesBefore.size() < j.plannedBatches(), "已接受 push 次数应少于计划批数");
                assertPushChain(pushesBefore, fc.base(), remoteAfterTimeout, "超时前已推批次（连续 ff）");
                assertAncestor(b, remoteAfterTimeout, localAfterTimeout, "已推首批必须是本地 HEAD 祖先（保留不回滚）");
                assertEquals("base-level\nTIMEOUT-EDIT\n", readText(b.resolve("level.dat")));
                assertEquals("batch-a content\n", readText(b.resolve("batch-a.txt")));
                assertEquals("batch-b content\n", readText(b.resolve("batch-b.txt")));
                assertEquals("batch-c content\n", readText(b.resolve("batch-c.txt")));

                // 日志：超时/自动退出/tray 回退/无 token
                String lower = logText.toLowerCase(Locale.ROOT);
                assertTrue(logText.contains("[TIMEOUT]") || logText.contains("总超时"), "日志应记录总超时: " + tail(logText));
                assertTrue(logText.contains("TIMED_OUT"), "日志应记录 journal=TIMED_OUT: " + tail(logText));
                assertTrue(logText.contains("[STAGE=DONE] exitCode=1"), "日志应记录 [STAGE=DONE] exitCode=1: " + tail(logText));
                assertTrue(logText.contains("traySupported=false"), "tray=false 应记录 traySupported=false: " + tail(logText));
                assertFalse(logText.contains(CANARY), "helper 日志不得含 token");
                assertFalse(readText(journalFile).contains(CANARY), "journal 不得含 token");

                // ---- 续推：--resume（不等待父进程，立即续推）；解除慢包装后应只补推未推批次/剩余改动 ----
                gitOk(b, "config", "--unset", "remote.origin.receivepack");
                Path resumeLog = fc.caseDir().resolve("helper-resume.log");
                List<String> resumeArgs = helperArgs(b, deadPid, fc.bare(), stateDir, resumeLog, false, "60", "0");
                resumeArgs.add("--resume");
                HelperProc rp = startHelper(fc.caseDir(), resumeArgs, Map.of(), CANARY);
                try {
                    long rt0 = System.nanoTime();
                    int rexit = awaitExit(rp.process, 60);
                    long relapsed = (System.nanoTime() - rt0) / 1_000_000L;
                    String rlog = readText(resumeLog);
                    log("resume helper exit=" + rexit + " elapsedMs=" + relapsed);
                    assertEquals(0, rexit, "--resume 续推应成功 exit 0；日志:\n" + tail(rlog));
                    assertTrue(rlog.contains("resume=true") || rlog.contains("--resume") || rlog.contains("[STAGE=RESUME]") || rlog.contains("RESUME"),
                            "日志应体现 resume 模式: " + tail(rlog));
                    assertTrue(rlog.contains("[STAGE=DONE] exitCode=0"), "resume 日志应记录 [STAGE=DONE] exitCode=0: " + tail(rlog));

                    PushJournal.Plan done = PushJournal.read(journalFile);
                    assertNotNull(done);
                    log("COMPLETED journal: phase=" + done.phase() + " planned=" + done.plannedBatches() + " pushed=" + done.pushedBatches()
                            + " pending=" + done.pendingBatches() + " plannedBytes=" + done.plannedBytes() + " pushedBytes=" + done.pushedBytes()
                            + " remaining=" + done.remainingBytes() + " batches=" + done.batches().stream()
                            .map(x -> x.index() + ":" + x.state() + ":" + (x.sha() == null ? "-" : x.sha().substring(0, 8))).toList());
                    assertEquals("COMPLETED", done.phase(), "续推成功后 journal.phase 应为 COMPLETED");
                    assertTrue(done.isCompleted());
                    assertTrue(done.isFinal());
                    assertFalse(done.isUnfinished());
                    assertFalse(PendingPush.needsUnfinishedScreen(done));
                    assertEquals(0, done.pendingBatches(), "完成后 pendingBatches 应为 0");
                    assertEquals(0L, done.remainingBytes(), "完成后 remainingBytes 应为 0");
                    assertEquals(done.plannedBatches(), done.pushedBatches(), "完成后 pushedBatches 应等于 plannedBatches");
                    // resume 时未传 --push-batch-max-files 1（默认 50）：保留的 2 批（首批 PUSHED + 第二批 COMMITTED）+ 剩余工作区改动 1 批 = 3 批
                    assertTrue(done.plannedBatches() >= 3, "续推后总批数应 ≥3（保留 2 批 + 剩余改动至少 1 批），实际 " + done.plannedBatches());
                    assertEquals(done.plannedBatches(), done.pushedBatches(), "完成后全部计划批应 PUSHED");
                    assertEquals(j.runId(), done.runId(), "resume 应沿用原 runId（同一 plan）");
                    assertEquals(j.planId(), done.planId());
                    assertEquals(j.createdAt(), done.createdAt(), "resume 应沿用 createdAt");
                    assertTrue(done.updatedAt() >= j.updatedAt());
                    assertTrue(done.pushedBytes() >= j.plannedBytes(), "已推字节应覆盖全部计划字节");
                    assertEquals(done.pushedBatches(), done.batches().size(), "每批都应有记录");
                    for (PushJournal.Batch x : done.batches()) {
                        assertEquals("PUSHED", x.state(), "完成后每批应为 PUSHED: " + x);
                        assertNotNull(x.sha(), "PUSHED 批必须有 commit SHA: " + x);
                        assertTrue(x.pushedAtMs() > 0, "PUSHED 批应有 pushedAtMs: " + x);
                    }
                    assertEquals(first.sha(), done.batches().get(0).sha(), "已推首批记录应原样保留");
                    assertEquals(first.pushedAtMs(), done.batches().get(0).pushedAtMs(), "已推首批 pushedAtMs 不应被重写（未重复推）");

                    // 本地=远端；连续 ff；已推首批不重复推送（作为 new 仅出现一次且是链首）
                    String finalHead = head(b);
                    assertEquals(finalHead, remoteHead(fc.bare(), "main"), "续推完成后本地 HEAD 应等于远端 main");
                    List<String[]> allPushes = readPushLog(fc.pushLog());
                    log("all pushes after resume=" + allPushes.size() + " journal.pushedBatches=" + done.pushedBatches());
                    assertEquals(done.pushedBatches(), allPushes.size(), "每个 PUSHED 批应恰有一次成功 push 记录（已推首批不重复推）");
                    assertEquals(pushesBefore.size(), countMatchingBefore(allPushes, pushesBefore), "超时前的 push 记录应保留为前缀");
                    assertPushChain(allPushes, fc.base(), finalHead, "超时→续推全部 push（连续 ff，不重写已推历史）");
                    assertEquals(1, allPushes.stream().filter(p -> p[1].equals(first.sha())).count(),
                            "已推首批 SHA 只应作为 push.new 出现一次（未被重复推送）");
                    assertAncestor(b, first.sha(), finalHead, "已推首批仍为最终 HEAD 祖先");
                    assertClean(b);
                    List<String> finalTree = treePaths(fc.bare(), "refs/heads/main");
                    for (String f : List.of(".gitignore", "level.dat", "batch-a.txt", "batch-b.txt", "batch-c.txt")) {
                        assertTrue(finalTree.contains(f), "续推完成后远端树应含 " + f + ": " + finalTree);
                    }
                    assertEquals("base-level\nTIMEOUT-EDIT\n", gitOk(fc.bare(), "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
                    assertEquals("batch-c content\n", gitOk(fc.bare(), "show", "refs/heads/main:batch-c.txt").stripTrailing() + "\n");

                    // resume 的 state：DONE 终态、localHead/remoteHead 与 oracle 一致
                    HelperIpc.State rst = HelperIpc.readState(stateDir, key);
                    assertNotNull(rst);
                    log("resume state: phase=" + rst.phase() + " final=" + rst.isFinal() + " error=" + rst.errorCode()
                            + " commits=" + rst.commitsCreated() + " pendingPushed=" + rst.pendingPushed()
                            + " pendingRemaining=" + rst.pendingRemaining() + " localHead=" + rst.localHead() + " remoteHead=" + rst.remoteHead());
                    assertTrue(rst.isFinal());
                    assertTrue(List.of("DONE", "NO_CHANGES").contains(rst.phase()), "resume 终态应为 DONE（有改动/补推），实际 " + rst.phase());
                    assertEquals("NONE", rst.errorCode());
                    assertEquals(0, rst.pendingRemaining(), "resume 完成后 pendingRemaining 应为 0");
                    if (rst.localHead() != null) {
                        assertEquals(finalHead, rst.localHead(), "resume state.localHead 应等于最终 HEAD");
                    }
                    if (rst.remoteHead() != null) {
                        assertEquals(finalHead, rst.remoteHead(), "resume state.remoteHead 应等于远端 main");
                    }
                    assertFalse(readText(resumeLog).contains(CANARY), "resume 日志不得含 token");
                    log("K-01 PASS: timeout(7s) auto-closed helper with journal TIMED_OUT + state FAILED + exit 1; resume completed "
                            + done.pushedBatches() + " batches, runId preserved, first pushed batch not re-pushed, remote==local " + finalHead.substring(0, 8));
                } finally {
                    killQuietly(rp.process);
                }
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack-t14.sh");
        }
    }

    // ------------------------------------------------------------------
    // L-01: 运行中取消 → journal CANCELLED → --resume 续推 COMPLETED；CANCEL_PENDING 续取消语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("L-01 PUSHING 取消：journal=CANCELLED（首批 PUSHED 保留、未推批保持 COMMITTED 且保留 sha、pending/remaining 计数保留）→ --resume 续推完成 COMPLETED 不重复推首批；CANCEL_PENDING 续取消：helper 死→markCancelled 确认 CANCELLED（归零+未推批 CANCELLED），旧 ack/CANCEL_FAILED 不解除")
    void l01_cancelWritesJournal_thenResumeCompletes_and_cancelPendingContinuation() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("t14", "l01-cancel-journal-resume", baseSaveFiles());
        Path gameDir = fc.caseDir().resolve("game");
        Path stateDir = HelperIpc.helpersDir(gameDir);
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nCANCEL-JOURNAL-EDIT\n");
            writeText(b.resolve("batch-a.txt"), "batch-a content\n");
            writeText(b.resolve("batch-b.txt"), "batch-b content\n");
            writeText(b.resolve("batch-c.txt"), "batch-c content\n");
            Path journalFile = PushJournal.defaultFile(b).toAbsolutePath().normalize();
            // 确定性慢推：第 1 次 receive-pack 快（首批成功），第 2 次起 sleep 15s（在第二批 push 期间取消，无时序竞态）
            Path script = fc.caseDir().resolve("slow-receive-pack-t14.sh");
            writeLf(script, counterReceivePackScript(fc.caseDir()));
            gitOk(b, "config", "remote.origin.receivepack", "sh " + msysPath(script));
            gitOk(b, "config", "core.autocrlf", "false");
            String key = HelperIpc.repoKey(b);

            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            List<String> args = helperArgs(b, deadPid, fc.bare(), stateDir, logFile, false, "60", "0");
            replaceArg(args, "--push-batch-max-files", "1");
            replaceArg(args, "--push-batch-bytes", "1048576");
            HelperProc hp = startHelper(fc.caseDir(), args, Map.of(), CANARY);
            try {
                // 等首批被接受
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                while (System.nanoTime() < deadline && readPushLog(fc.pushLog()).size() < 1 && hp.process.isAlive()) {
                    Thread.sleep(100L);
                }
                assertTrue(readPushLog(fc.pushLog()).size() >= 1, "首批应在 45s 内被接受");
                Thread.sleep(700L);
                String reqId = HelperIpc.newRequestId();
                HelperIpc.writeControl(stateDir, key, reqId);
                log("wrote control cancel requestId=" + reqId);
                HelperIpc.Ack ack = waitAck(stateDir, key, 15_000L, a -> reqId.equals(a.requestId()));
                assertNotNull(ack, "取消后应写 ack");
                assertEquals(reqId, ack.requestId());
                assertEquals("CANCELLED", ack.status(), "运行中取消在估算时限内完成 → ack CANCELLED");
                int exit = awaitExit(hp.process, 40);
                assertEquals(0, exit, "运行中取消成功 → helper exit 0");
                String logText = readText(logFile);

                // ---- journal = CANCELLED（已推首批保留；未推批 CANCELLED 且保留 sha；pending/remaining 归零）----
                PushJournal.Plan j = PushJournal.read(journalFile);
                assertNotNull(j, "取消后 journal 应存在");
                log("CANCELLED journal: phase=" + j.phase() + " planned=" + j.plannedBatches() + " pushed=" + j.pushedBatches()
                        + " pending=" + j.pendingBatches() + " remaining=" + j.remainingBytes() + " batches=" + j.batches().stream()
                        .map(x -> x.index() + ":" + x.state() + ":" + (x.sha() == null ? "-" : x.sha().substring(0, 8))).toList());
                assertEquals("CANCELLED", j.phase(), "运行中取消确认完成 → journal.phase 应为 CANCELLED（非 CANCEL_PENDING）");
                assertTrue(j.isFinal());
                assertFalse(j.isUnfinished());
                assertFalse(j.isCompleted());
                assertFalse(j.isCancelPending());
                assertFalse(PendingPush.needsCancelPendingScreen(j));
                assertFalse(PendingPush.needsUnfinishedScreen(j));
                assertEquals(1, j.pushedBatches(), "已推首批应保留 PUSHED");
                assertTrue(j.pushedBytes() > 0);
                // core-h 契约：helper 确认取消 → phase=CANCELLED 且 isUnfinished=false；pending/remaining 计数保留（未推字节仍在本地），
                // 未推批保持 COMMITTED（含本地 commit SHA；只有模组 markCancelled 的“确认取消”路径才把它们标 CANCELLED 并归零）。
                assertEquals(j.plannedBatches() - 1, j.pendingBatches(), "取消确认后 pendingBatches 应保留 = planned - pushed");
                assertTrue(j.pendingBatches() >= 1, "取消时仍应有未推批次计数");
                assertEquals(j.plannedBytes() - j.pushedBytes(), j.remainingBytes(), "取消确认后 remainingBytes 应保留 = plannedBytes - pushedBytes");
                assertTrue(j.remainingBytes() > 0, "取消时仍应有未推字节");
                assertTrue(j.batches().size() >= 2, "应记录首批 PUSHED + 中断批 COMMITTED: " + j.batches());
                assertEquals("PUSHED", j.batches().get(0).state());
                assertNotNull(j.batches().get(0).sha());
                assertTrue(j.batches().get(0).pushedAtMs() > 0);
                boolean sawCommitted = false;
                for (PushJournal.Batch x : j.batches()) {
                    if (x.index() > 1) {
                        assertEquals("COMMITTED", x.state(), "运行中取消确认：未推批应保持 COMMITTED（本地提交保留，待续推）: " + x);
                        assertNotNull(x.sha(), "未推批的本地 commit SHA 应保留: " + x);
                        assertEquals(0L, x.pushedAtMs());
                        sawCommitted = true;
                    }
                }
                assertTrue(sawCommitted, "至少一个未推批应为 COMMITTED");
                assertNotNull(j.lastError());
                assertTrue(j.lastError().contains("取消"), "lastError 应说明取消: " + j.lastError());

                // state = CANCELLED 终态；远端只有首批，本地领先且提交保留
                HelperIpc.State st = HelperIpc.readState(stateDir, key);
                assertNotNull(st);
                log("CANCELLED state: phase=" + st.phase() + " final=" + st.isFinal() + " cancelRequested=" + st.cancelRequested()
                        + " errorCode=" + st.errorCode() + " commits=" + st.commitsCreated() + " batchesPushed=" + st.batchesPushed()
                        + " pendingRemaining=" + st.pendingRemaining() + " localHead=" + st.localHead() + " remoteHead=" + st.remoteHead());
                assertEquals("CANCELLED", st.phase());
                assertTrue(st.isFinal());
                assertTrue(st.cancelRequested());
                assertEquals("CANCELLED", st.errorCode());
                assertTrue(st.commitsCreated() >= 2);
                assertEquals(1, st.batchesPushed());
                assertEquals(1, st.pendingRemaining(), "取消时应有 1 个未推本地提交（进行中批次）");
                String remoteAfterCancel = remoteHead(fc.bare(), "main");
                String localAfterCancel = head(b);
                assertEquals(j.batches().get(0).sha(), remoteAfterCancel, "远端 main 应仍为首批 commit");
                assertNotEquals(remoteAfterCancel, localAfterCancel);
                assertAncestor(b, remoteAfterCancel, localAfterCancel, "取消后已推首批仍为本地 HEAD 祖先");
                assertEquals(localAfterCancel, st.localHead(), "state.localHead 应等于取消后的本地 HEAD");
                assertEquals(remoteAfterCancel, st.remoteHead(), "state.remoteHead 应等于取消后的远端 main");
                assertTrue(logText.contains("CANCELLED"), "日志应记录 CANCELLED: " + tail(logText));
                assertTrue(logText.contains("[STAGE=DONE] exitCode=0"));
                assertFalse(logText.contains(CANARY));

                // ---- --resume 续推：只推未推批次（含已 COMMITTED 的 batch2 与剩余工作区改动），不重复推首批 ----
                gitOk(b, "config", "--unset", "remote.origin.receivepack");
                // 故意保留上一轮取消的 control.json（与旧 ack）直接 --resume：core-h 已把陈旧判定改为
                // “requestedAtMs < 本次 helper startedAtMs 一律忽略”（CONTROL_STALE_TOLERANCE_MS=0），
                // 因此旧取消请求不得再次取消 resume；日志应出现 ignored stale control（回归该修复）。
                assertTrue(Files.isRegularFile(HelperIpc.controlFile(stateDir, key)), "夹具自检：旧 control.json 应仍在");
                Path resumeLog = fc.caseDir().resolve("helper-resume.log");
                List<String> resumeArgs = helperArgs(b, deadPid, fc.bare(), stateDir, resumeLog, false, "60", "0");
                resumeArgs.add("--resume");
                HelperProc rp = startHelper(fc.caseDir(), resumeArgs, Map.of(), CANARY);
                try {
                    int rexit = awaitExit(rp.process, 60);
                    String rlog = readText(resumeLog);
                    assertEquals(0, rexit, "--resume 续推应 exit 0；日志:\n" + tail(rlog));
                    assertTrue(rlog.contains("ignored stale control") || rlog.contains("stale control"),
                            "resume 应忽略上一轮遗留的旧 control 请求（日志应记录 ignored stale control）:\n" + tail(rlog));
                    PushJournal.Plan done = PushJournal.read(journalFile);
                    assertNotNull(done);
                    log("COMPLETED-after-cancel journal: phase=" + done.phase() + " planned=" + done.plannedBatches() + " pushed=" + done.pushedBatches()
                            + " pending=" + done.pendingBatches() + " batches=" + done.batches().stream()
                            .map(x -> x.index() + ":" + x.state() + ":" + (x.sha() == null ? "-" : x.sha().substring(0, 8))).toList());
                    assertEquals("COMPLETED", done.phase(), "取消后续推成功 → journal COMPLETED");
                    assertTrue(done.isCompleted());
                    assertEquals(0, done.pendingBatches());
                    assertEquals(0L, done.remainingBytes());
                    assertEquals(done.plannedBatches(), done.pushedBatches(), "全部批次 PUSHED");
                    for (PushJournal.Batch x : done.batches()) {
                        assertEquals("PUSHED", x.state(), "完成后每批 PUSHED: " + x);
                        assertNotNull(x.sha());
                        assertTrue(x.pushedAtMs() > 0);
                    }
                    assertEquals(j.runId(), done.runId(), "续推沿用原 runId");
                    String finalHead = head(b);
                    assertEquals(finalHead, remoteHead(fc.bare(), "main"), "续推完成后本地=远端");
                    List<String[]> pushes = readPushLog(fc.pushLog());
                    log("all pushes after resume=" + pushes.stream().map(p -> p[0].substring(0, 8) + "->" + p[1].substring(0, 8)).toList()
                            + " journal.pushedBatches=" + done.pushedBatches());
                    assertEquals(done.pushedBatches(), pushes.size(), "每批恰好一次成功 push（已推首批不重复、被取消的 batch2 只补推一次）");
                    assertEquals(1, pushes.stream().filter(p -> p[1].equals(remoteAfterCancel)).count(), "首批 SHA 作为 push.new 仅出现一次");
                    assertPushChain(pushes, fc.base(), finalHead, "取消→续推所有 push（连续 ff）");
                    assertAncestor(b, remoteAfterCancel, finalHead, "首批仍为最终 HEAD 祖先（不可撤回）");
                    assertClean(b);
                    List<String> finalTree = treePaths(fc.bare(), "refs/heads/main");
                    for (String f : List.of("level.dat", "batch-a.txt", "batch-b.txt", "batch-c.txt")) {
                        assertTrue(finalTree.contains(f), "远端树应含 " + f + ": " + finalTree);
                    }
                    assertFalse(rlog.contains(CANARY), "resume 日志不得含 token");
                    log("L-01 CLI PASS: cancel wrote journal CANCELLED (first batch PUSHED kept, interrupted batch COMMITTED with sha, pending count retained); resume completed "
                            + done.pushedBatches() + " batches with first batch pushed exactly once");
                } finally {
                    killQuietly(rp.process);
                }
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }

            // ---- CANCEL_PENDING“续取消”纯逻辑语义（helper 已死/仍活、旧 ack/CANCEL_FAILED）----
            String sha1 = "a".repeat(40);
            PushJournal.Plan cp = new PushJournal.Plan(1, HelperIpc.normalizeRepoPath(b), "main", "run-cp", "run-cp",
                    System.currentTimeMillis() - 5000L, System.currentTimeMillis(), "CANCEL_PENDING", 3, 400L, 400L,
                    1, 100L, 2, 300L, List.of(new PushJournal.Batch(1, sha1, 1, 100L, "PUSHED", 1L),
                    new PushJournal.Batch(2, "b".repeat(40), 1, 150L, "COMMITTED", 0L),
                    new PushJournal.Batch(3, null, 1, 150L, "PENDING", 0L)),
                    "取消超时：尚未确认完成，下次可继续取消");
            PushJournal.write(journalFile, cp);
            PushJournal.Plan cpRead = PushJournal.read(journalFile);
            assertNotNull(cpRead);
            assertTrue(PendingPush.needsCancelPendingScreen(cpRead), "CANCEL_PENDING 应优先显示“上次取消尚未完成/继续取消”界面");
            assertFalse(PendingPush.needsUnfinishedScreen(cpRead), "CANCEL_PENDING 不应显示普通续推界面");
            // 续取消：helper 活跃时仍不能进入；旧 requestId 的 ack / CANCEL_FAILED 都不算成功
            String newReq = HelperIpc.newRequestId();
            String oldReq = "old-request-id";
            assertFalse(dev.savesync.mod.HelperConflict.isAckMatch(new HelperIpc.Ack(oldReq, "CANCELLED", "", 1L), newReq),
                    "旧 requestId 的 ack 不得当作本次续取消的回执");
            assertFalse(dev.savesync.mod.HelperConflict.isAckSuccess("CANCEL_FAILED"), "CANCEL_FAILED 不算取消成功（仍须保持 CANCEL_PENDING 并禁止进入）");
            assertFalse(dev.savesync.mod.HelperConflict.isAckSuccess("NOT_RUNNING"), "NOT_RUNNING 不算取消成功");
            assertTrue(dev.savesync.mod.HelperConflict.isAckSuccess("CANCELLED"), "收到匹配的 CANCELLED 才算续取消确认");
            assertTrue(dev.savesync.mod.HelperConflict.isAckSuccess("ALREADY_DONE"), "收到匹配的 ALREADY_DONE 也算已结束");
            // helper 死 → 模组确认取消：markCancelled → CANCELLED（PUSHED 批保留、pending/remaining 归零、不再提示）
            assertTrue(PushJournal.markCancelled(journalFile, "继续取消：helper 已退出，确认取消"), "helper 已死时模组应能确认取消");
            PushJournal.Plan cancelled = PushJournal.read(journalFile);
            assertNotNull(cancelled);
            assertEquals("CANCELLED", cancelled.phase());
            assertTrue(cancelled.isFinal());
            assertEquals(1, cancelled.pushedBatches(), "已推首批保留");
            assertEquals(100L, cancelled.pushedBytes());
            assertEquals("PUSHED", cancelled.batches().get(0).state());
            assertEquals("CANCELLED", cancelled.batches().get(1).state());
            assertEquals("CANCELLED", cancelled.batches().get(2).state());
            assertEquals(0, cancelled.pendingBatches());
            assertEquals(0L, cancelled.remainingBytes());
            assertFalse(PendingPush.needsCancelPendingScreen(cancelled));
            assertFalse(PendingPush.needsUnfinishedScreen(cancelled));
            assertTrue(cancelled.lastError().contains("继续取消"));
            log("L-01 PASS: CANCEL_PENDING continuation semantics verified (helper dead -> markCancelled -> CANCELLED; old ack/CANCEL_FAILED never unlock)");
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack-t14.sh");
        }
    }

    // ==================================================================
    // 辅助（自包含）
    // ==================================================================

    private record HelperProc(Process process, Path console, String commandLine) {
    }

    private static PushJournal.Plan withPhase(PushJournal.Plan src, String phase) {
        return new PushJournal.Plan(src.version(), src.repo(), src.branch(), src.runId(), src.planId(), src.createdAt(),
                src.updatedAt(), phase, src.plannedBatches(), src.plannedBytes(), src.totalBytes(), src.pushedBatches(),
                src.pushedBytes(), src.pendingBatches(), src.remainingBytes(), src.batches(), src.lastError());
    }

    private static int countMatchingBefore(List<String[]> all, List<String[]> prefix) {
        assertEquals(true, all.size() >= prefix.size());
        for (int i = 0; i < prefix.size(); i++) {
            assertEquals(String.join("|", prefix.get(i)), String.join("|", all.get(i)), "原 push 记录应按原顺序保留为前缀");
        }
        return prefix.size();
    }

    private static String tail(String text) {
        return text.length() <= 1500 ? text : "…" + text.substring(text.length() - 1500);
    }

    private static Path mainClassesDir() {
        try {
            Path p = Path.of(SyncService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(p.resolve("dev/savesync/helper/PushHelperMain.class"))) {
                throw new IllegalStateException("未找到 " + MAIN_CLASS + " 编译产物: " + p);
            }
            return p;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("无法定位 main classes 目录", e);
        }
    }

    private static String javaExe() {
        return Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    }

    private static List<String> helperArgs(Path repo, long parentPid, Path bare, Path stateDir, Path logFile, boolean tray,
                                           String timeoutSeconds, String dwellSeconds) {
        List<String> a = new ArrayList<>();
        a.add("--repo"); a.add(repo.toAbsolutePath().toString());
        a.add("--parent-pid"); a.add(Long.toString(parentPid));
        a.add("--interval-seconds"); a.add("5");
        a.add("--branch"); a.add("main");
        a.add("--allowed-remote"); a.add(bare.toAbsolutePath().toString());
        a.add("--allow-public-remote-sync"); a.add("false");
        a.add("--token-env"); a.add(TOKEN_ENV);
        a.add("--author-name"); a.add("Acceptance T14");
        a.add("--author-email"); a.add("t14@localhost");
        a.add("--chunk-threshold-bytes"); a.add(Long.toString(40L * 1024 * 1024));
        a.add("--chunk-size-bytes"); a.add(Long.toString(20L * 1024 * 1024));
        a.add("--push-batch-bytes"); a.add(Long.toString(32L * 1024 * 1024));
        a.add("--push-batch-max-files"); a.add("50");
        a.add("--exclude"); a.add("custom-cache/");
        a.add("--log-file"); a.add(logFile.toAbsolutePath().toString());
        a.add("--tray"); a.add(Boolean.toString(tray));
        a.add("--dwell-seconds"); a.add(dwellSeconds);
        a.add("--state-dir"); a.add(stateDir.toAbsolutePath().toString());
        a.add("--timeout-seconds"); a.add(timeoutSeconds);
        return a;
    }

    private static void replaceArg(List<String> args, String flag, String value) {
        int i = args.indexOf(flag);
        if (i < 0 || i + 1 >= args.size()) {
            throw new IllegalArgumentException("缺少参数 " + flag);
        }
        args.set(i + 1, value);
    }

    private static HelperProc startHelper(Path caseDir, List<String> helperArgs, Map<String, String> extraEnv, String canaryForCheck) throws IOException {
        Path console = caseDir.resolve("helper-console-" + System.nanoTime() + ".log");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(mainClassesDir().toString());
        cmd.add(MAIN_CLASS);
        cmd.addAll(helperArgs);
        String cmdLine = String.join(" ", cmd);
        if (canaryForCheck != null) {
            assertFalse(cmdLine.contains(canaryForCheck), "helper argv 不得包含 token 值");
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(caseDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(console.toFile());
        Map<String, String> env = pb.environment();
        for (String key : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS", TOKEN_ENV}) {
            env.remove(key);
        }
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_ASKPASS", "");
        env.put("LC_ALL", "C");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        if (extraEnv != null) {
            env.putAll(extraEnv);
        }
        Process p = pb.start();
        return new HelperProc(p, console, cmdLine);
    }

    private static Process startDummyParent() throws IOException {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", "Start-Sleep -Seconds 300");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (p.isAlive() && ProcessHandle.of(p.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                return p;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        killQuietly(p);
        throw new IllegalStateException("dummy 父进程未能在 15s 内启动");
    }

    private static void killAndAwaitExit(Process p) throws InterruptedException {
        long pid = p.pid();
        p.destroyForcibly();
        p.waitFor(15, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && !p.isAlive()) {
                return;
            }
            Thread.sleep(100);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "dummy 父进程应已退出");
    }

    private static void killQuietly(Process p) {
        if (p == null) {
            return;
        }
        try {
            if (p.isAlive()) {
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int awaitExit(Process p, long timeoutSeconds) throws InterruptedException {
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            killQuietly(p);
            fail("helper 未在 " + timeoutSeconds + "s 内退出（已强制终止）");
        }
        return p.exitValue();
    }

    private static String readText(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "<读取失败: " + e + ">";
        }
    }

    private interface AckPred {
        boolean test(HelperIpc.Ack a);
    }

    private static HelperIpc.Ack waitAck(Path stateDir, String key, long timeoutMs, AckPred pred) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        HelperIpc.Ack last = null;
        while (System.nanoTime() < deadline) {
            last = HelperIpc.readAck(stateDir, key);
            if (last != null && pred.test(last)) {
                return last;
            }
            Thread.sleep(80L);
        }
        return null;
    }

    private static void writeLf(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("写脚本失败: " + file, e);
        }
    }

    /**
     * 计数器式慢 receive-pack 包装：第 1 次调用立即执行（首批尽快成功，避免超时早于首批的竞态）；
     * 第 2 次起先 sleep 15s 再执行（第二批必被总超时/取消打断，不依赖机器速度）。
     */
    private static String counterReceivePackScript(Path caseDir) {
        String d = msysPath(caseDir.toAbsolutePath().normalize());
        return "#!/bin/sh\n"
                + "D='" + d + "'\n"
                + "n=0\n"
                + "if [ -f \"$D/recv-count.txt\" ]; then n=$(cat \"$D/recv-count.txt\"); fi\n"
                + "n=$((n+1))\n"
                + "echo \"$n\" > \"$D/recv-count.txt\"\n"
                + "if [ \"$n\" -ge 2 ]; then sleep 15; fi\n"
                + "exec git-receive-pack \"$@\"\n";
    }

    /** 清理慢包装孙进程 + 重试删除目录。 */
    private static void cleanupCase(Path caseDir, String scriptMarker) {
        try {
            killSlowShims(scriptMarker);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (true) {
                try {
                    deleteTree(caseDir);
                    return;
                } catch (IllegalStateException e) {
                    if (System.nanoTime() > deadline) {
                        throw e;
                    }
                    killSlowShims(scriptMarker);
                    try {
                        Thread.sleep(400L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 清理失败不伪造结论。
        }
    }

    private static void killSlowShims(String scriptMarker) {
        try {
            ProcessHandle.allProcesses().forEach(h -> {
                try {
                    if (h.info().commandLine().orElse("").contains(scriptMarker)) {
                        h.destroyForcibly();
                    }
                } catch (RuntimeException ignored) {
                    // 进程已退出/无权访问。
                }
            });
        } catch (RuntimeException ignored) {
            // 枚举失败忽略。
        }
    }

    private static void assertPushChain(List<String[]> pushes, String base, String finalHead, String what) {
        assertFalse(pushes.isEmpty(), what + ": push 记录不应为空");
        String expectedOld = base;
        for (int i = 0; i < pushes.size(); i++) {
            String[] p = pushes.get(i);
            assertEquals(3, p.length, what + " 第 " + (i + 1) + " 条 push 记录格式应为 old new ref");
            assertEquals("refs/heads/main", p[2], what + " push 应推 main 分支");
            assertEquals(expectedOld, p[0], what + " 第 " + (i + 1) + " 次 push 的 old 必须等于上一次 new（连续 ff，禁止 force/重写）");
            assertFalse(p[1].matches("0+"), what + " 第 " + (i + 1) + " 次 push 不应创建空对象");
            expectedOld = p[1];
            log(what + " push[" + (i + 1) + "]: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8) + " " + p[2]);
        }
        assertEquals(finalHead, expectedOld, what + " 最后一次 push 的 new 应为最终 HEAD");
    }
}
