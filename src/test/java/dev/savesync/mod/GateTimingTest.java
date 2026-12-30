package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 门禁 20s 倒计时 / 伪进度 / 阶段文案纯逻辑测试（不依赖 Minecraft）。
 */
class GateTimingTest {
    private static final long SEC = 1_000_000_000L;

    @Test
    void defaultsAndClampRanges() {
        assertEquals(20, GateTiming.DEFAULT_STARTUP_TIMEOUT_SECONDS);
        assertEquals(5, GateTiming.MIN_STARTUP_TIMEOUT_SECONDS);
        assertEquals(300, GateTiming.MAX_STARTUP_TIMEOUT_SECONDS);
        assertEquals(15, GateTiming.DEFAULT_HELPER_POLL_SECONDS);
        assertEquals(5, GateTiming.MIN_HELPER_POLL_SECONDS);
        assertEquals(120, GateTiming.MAX_HELPER_POLL_SECONDS);

        assertEquals(20, GateTiming.clampTimeoutSeconds(20));
        assertEquals(5, GateTiming.clampTimeoutSeconds(5));
        assertEquals(300, GateTiming.clampTimeoutSeconds(300));
        assertEquals(20, GateTiming.clampTimeoutSeconds(4), "低于下限回退默认 20");
        assertEquals(20, GateTiming.clampTimeoutSeconds(301), "高于上限回退默认 20");
        assertEquals(20, GateTiming.clampTimeoutSeconds(0));
        assertEquals(20, GateTiming.clampTimeoutSeconds(-7));

        assertEquals(15, GateTiming.clampPollSeconds(15));
        assertEquals(5, GateTiming.clampPollSeconds(5));
        assertEquals(120, GateTiming.clampPollSeconds(120));
        assertEquals(15, GateTiming.clampPollSeconds(4));
        assertEquals(15, GateTiming.clampPollSeconds(121));
        assertEquals(15, GateTiming.clampPollSeconds(-1));
    }

    @Test
    void deadlineAndCountdownCeil() {
        long t0 = 1_000 * SEC;
        long deadline = GateTiming.newDeadlineNanos(t0, 20);
        assertEquals(t0 + 20 * SEC, deadline);
        assertEquals(20_000L, GateTiming.remainingMillis(deadline, t0));
        assertEquals(20, GateTiming.remainingSeconds(deadline, t0));

        // 已过 10.5 秒：剩余 9.5 秒 → 毫秒向上取整 9500、秒向上取整 10（“剩余 10 秒”）。
        long t1 = t0 + 10 * SEC + 500_000_000L;
        assertEquals(9_500L, GateTiming.remainingMillis(deadline, t1));
        assertEquals(10, GateTiming.remainingSeconds(deadline, t1));

        // 已过 19.5 秒：剩余 500ms → “剩余 1 秒”。
        long t2 = t0 + 19 * SEC + 500_000_000L;
        assertEquals(500L, GateTiming.remainingMillis(deadline, t2));
        assertEquals(1, GateTiming.remainingSeconds(deadline, t2));

        // 到期/过期：0。
        assertEquals(0L, GateTiming.remainingMillis(deadline, deadline));
        assertEquals(0, GateTiming.remainingSeconds(deadline, deadline));
        assertEquals(0L, GateTiming.remainingMillis(deadline, deadline + 5 * SEC));
        assertEquals(0, GateTiming.remainingSeconds(deadline, deadline + 5 * SEC));

        // 非法 timeout 按默认 20 计算。
        assertEquals(t0 + 20 * SEC, GateTiming.newDeadlineNanos(t0, 0));
        assertEquals(t0 + 20 * SEC, GateTiming.newDeadlineNanos(t0, 9999));
        assertEquals(t0 + 5 * SEC, GateTiming.newDeadlineNanos(t0, 5));
        assertEquals(t0 + 300 * SEC, GateTiming.newDeadlineNanos(t0, 300));
    }

    @Test
    void progressFractionIsElapsedOverBudgetAndClamped() {
        long t0 = 5_000 * SEC;
        long deadline = GateTiming.newDeadlineNanos(t0, 20);
        assertEquals(0.0, GateTiming.progressFraction(deadline, 20, t0), 1e-9);
        assertEquals(0.25, GateTiming.progressFraction(deadline, 20, t0 + 5 * SEC), 1e-9);
        assertEquals(0.5, GateTiming.progressFraction(deadline, 20, t0 + 10 * SEC), 1e-9);
        assertEquals(0.95, GateTiming.progressFraction(deadline, 20, t0 + 19 * SEC), 1e-9);
        assertEquals(1.0, GateTiming.progressFraction(deadline, 20, deadline), 1e-9);
        assertEquals(1.0, GateTiming.progressFraction(deadline, 20, deadline + 30 * SEC), 1e-9);
        // 时间早于起点（now < deadline - timeoutMs）→ 夹紧 0。
        assertEquals(0.0, GateTiming.progressFraction(deadline, 20, t0 - 2 * SEC), 1e-9);
        // 非法 timeout 按默认 20 计算比例。
        assertEquals(0.5, GateTiming.progressFraction(deadline, 0, t0 + 10 * SEC), 1e-9);
    }

    @Test
    void stageBoundariesAndLabels() {
        assertEquals(0, GateTiming.stageIndex(0.0));
        assertEquals(0, GateTiming.stageIndex(0.32));
        assertEquals(1, GateTiming.stageIndex(0.34));
        assertEquals(1, GateTiming.stageIndex(0.5));
        assertEquals(1, GateTiming.stageIndex(0.71));
        assertEquals(2, GateTiming.stageIndex(0.72));
        assertEquals(2, GateTiming.stageIndex(1.0));
        assertEquals(0, GateTiming.stageIndex(Double.NaN));
        assertEquals(0, GateTiming.stageIndex(-1.0));

        String s0 = GateTiming.stageLabel(0);
        String s1 = GateTiming.stageLabel(1);
        String s2 = GateTiming.stageLabel(2);
        assertTrue(s0.contains("阶段 1/3") && s0.contains("fetch"), s0);
        assertTrue(s1.contains("阶段 2/3"), s1);
        assertTrue(s2.contains("阶段 3/3"), s2);
        assertNotEquals(s0, s1);
        assertNotEquals(s1, s2);
        assertEquals(s0, GateTiming.stageLabelFor(0.0));
        assertEquals(s1, GateTiming.stageLabelFor(0.4));
        assertEquals(s2, GateTiming.stageLabelFor(0.95));
        assertEquals(s0, GateTiming.stageLabel(-3), "越界阶段按第一段处理");
        assertEquals(s2, GateTiming.stageLabel(99), "越界阶段按最后一段处理");
    }

    @Test
    void barWidthClampsAndRounds() {
        assertEquals(0, GateTiming.barWidth(400, 0.0));
        assertEquals(200, GateTiming.barWidth(400, 0.5));
        assertEquals(400, GateTiming.barWidth(400, 1.0));
        assertEquals(400, GateTiming.barWidth(400, 1.7), "比例 >1 夹紧到满条");
        assertEquals(0, GateTiming.barWidth(400, -0.5), "比例 <0 夹紧到 0");
        assertEquals(0, GateTiming.barWidth(400, Double.NaN), "NaN 视为 0");
        assertEquals(0, GateTiming.barWidth(0, 0.5), "总宽 ≤0 返回 0");
        assertEquals(0, GateTiming.barWidth(-10, 0.5));
        assertEquals(133, GateTiming.barWidth(400, 1.0 / 3.0));
    }

    @Test
    void countdownAndNoteTexts() {
        assertEquals("剩余 20 秒", GateTiming.countdownLabel(20));
        assertEquals("剩余 0 秒", GateTiming.countdownLabel(0));
        assertEquals("剩余 0 秒", GateTiming.countdownLabel(-3));
        String note = GateTiming.progressNote();
        assertTrue(note.contains("估算"), note);
        assertTrue(note.contains("非真实"), note);
        assertTrue(note.contains("字节") || note.contains("下载"), note);
    }
}
