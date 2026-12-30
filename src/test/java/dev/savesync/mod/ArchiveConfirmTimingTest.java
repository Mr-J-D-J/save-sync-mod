package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T16 归档确认窗 5 秒强制等待的纯逻辑测试（{@link ArchiveConfirmTiming}）。
 */
class ArchiveConfirmTimingTest {
    private static final long START = 1_000_000_000L;

    @Test
    void holdIsFiveSecondsAndDeadlineAddsHold() {
        assertEquals(5_000L, ArchiveConfirmTiming.HOLD_MS, "「继续」必须 5000ms 后才可点");
        assertEquals(START + 5_000_000_000L, ArchiveConfirmTiming.deadlineNanos(START));
    }

    @Test
    void disabledDuringHoldAndEnabledExactlyAtDeadline() {
        long deadline = ArchiveConfirmTiming.deadlineNanos(START);
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, START), "0ms 不可点");
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, START + 4_999_000_000L), "4999ms 仍不可点");
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, deadline - 1L), "deadline 前 1ns 不可点");
        assertTrue(ArchiveConfirmTiming.canContinue(deadline, deadline), "恰在 deadline 可点");
        assertTrue(ArchiveConfirmTiming.canContinue(deadline, deadline + 60_000_000_000L), "超时后仍可点（不重置）");
    }

    @Test
    void remainingMillisCeilAndNeverNegative() {
        long deadline = ArchiveConfirmTiming.deadlineNanos(START);
        assertEquals(5_000L, ArchiveConfirmTiming.remainingMs(deadline, START));
        assertEquals(4_999L, ArchiveConfirmTiming.remainingMs(deadline, START + 1_000_000L));
        assertEquals(1L, ArchiveConfirmTiming.remainingMs(deadline, deadline - 1L), "不足 1ms 向上取整为 1ms");
        assertEquals(0L, ArchiveConfirmTiming.remainingMs(deadline, deadline));
        assertEquals(0L, ArchiveConfirmTiming.remainingMs(deadline, deadline + 5_000_000_000L));
    }

    @Test
    void remainingSecondsCeilForCountdown() {
        long deadline = ArchiveConfirmTiming.deadlineNanos(START);
        // “继续（N 秒）”：启动时 5 秒；4.2 秒剩余显示 5；1ms 剩余显示 1 秒；到期 0。
        assertEquals(5, ArchiveConfirmTiming.remainingSeconds(deadline, START));
        assertEquals(5, ArchiveConfirmTiming.remainingSeconds(deadline, START + 800_000_000L), "剩 4.2s → 向上取整 5 秒");
        assertEquals(4, ArchiveConfirmTiming.remainingSeconds(deadline, START + 1_000_000_000L));
        assertEquals(1, ArchiveConfirmTiming.remainingSeconds(deadline, START + 4_999_000_000L));
        assertEquals(0, ArchiveConfirmTiming.remainingSeconds(deadline, deadline));
        assertEquals(0, ArchiveConfirmTiming.remainingSeconds(deadline, deadline + 1_000L));
    }

    @Test
    void buttonAndCountdownLabels() {
        long deadline = ArchiveConfirmTiming.deadlineNanos(START);
        assertEquals("继续（5 秒）", ArchiveConfirmTiming.buttonLabel(deadline, START));
        assertEquals("继续（1 秒）", ArchiveConfirmTiming.buttonLabel(deadline, deadline - 1_000_000L));
        assertEquals("继续", ArchiveConfirmTiming.buttonLabel(deadline, deadline), "到期按钮文案为“继续”");
        assertTrue(ArchiveConfirmTiming.countdownLabel(deadline, START).contains("还需等待 5 秒"), "倒计时提示含剩余秒数");
        assertTrue(ArchiveConfirmTiming.countdownLabel(deadline, deadline).contains("已可点击"), "到期提示可点击");
        assertTrue(ArchiveConfirmTiming.countdownLabel(deadline, deadline).contains("没有取消入口"), "提示确认后无取消入口");
    }

    @Test
    void waitStartsAtWindowCreationNotAtMouseOrRebuild() {
        long deadline = ArchiveConfirmTiming.deadlineNanos(START);
        // 同一 deadline 反复查询（模拟每帧渲染/按钮文案更新）不改变剩余时间，也不重置计时。
        long now = START + 1_000_000_000L;
        int s1 = ArchiveConfirmTiming.remainingSeconds(deadline, now);
        int s2 = ArchiveConfirmTiming.remainingSeconds(deadline, now + 100_000_000L);
        assertEquals(4, s1);
        assertEquals(4, s2);
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, now + 3_500_000_000L));
        assertTrue(ArchiveConfirmTiming.canContinue(deadline, START + 5_000_000_000L));
    }
}
