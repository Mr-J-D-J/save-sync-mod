package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.helper.HelperIpc;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 后台 helper 冲突判定纯逻辑测试（task-13）：外部活跃 helper 才挡；本进程自己的 helper 不挡；
 * 终态/已死/PID 复用/无 state 放行；心跳仅警告；ack 状态语义。
 */
class HelperConflictTest {
    private static final long CURRENT_PID = ProcessHandle.current().pid();
    private static final long ACTUAL_START_MS = ProcessHandle.current().info().startInstant()
            .map(Instant::toEpochMilli).orElse(0L);
    private static final long OTHER_GAME_PID = CURRENT_PID + 424242L;
    private static final long DEAD_PID = Long.MAX_VALUE;

    private static HelperIpc.State state(long helperPid, long gamePid, String phase, boolean finalFlag,
                                         long updatedAtMs, long helperStartInstantMs) {
        return new HelperIpc.State(helperPid, gamePid, "E:/saves/TestWorld", "TestWorld", phase, "phase message",
                updatedAtMs, updatedAtMs - 1000L, finalFlag, false, helperStartInstantMs,
                1, 2, 1, 0, 0, "NONE", "local", "remote");
    }

    private static HelperIpc.State active(boolean finalFlag, long startMs) {
        return state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, finalFlag,
                System.currentTimeMillis(), startMs);
    }

    @Test
    void foreignAliveNonFinalHelperBlocksForAllActivePhases() {
        long now = System.currentTimeMillis();
        for (String phase : List.of(HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, HelperIpc.PHASE_GAME_EXITED,
                HelperIpc.PHASE_SYNC_BEGIN, HelperIpc.PHASE_PUSHING)) {
            HelperIpc.State st = state(CURRENT_PID, OTHER_GAME_PID, phase, false, now, ACTUAL_START_MS);
            assertTrue(HelperConflict.isHelperAlive(st), "当前进程应视为存活: " + phase);
            assertFalse(st.isFinal(), "非终态: " + phase);
            assertTrue(HelperConflict.isForeignActive(st, CURRENT_PID), "外部活跃 helper 应挡住进入: " + phase);
        }
    }

    @Test
    void finalPhasesNeverBlockEvenIfProcessAlive() {
        long now = System.currentTimeMillis();
        for (String phase : List.of(HelperIpc.PHASE_DONE, HelperIpc.PHASE_NO_CHANGES,
                HelperIpc.PHASE_CANCELLED, HelperIpc.PHASE_FAILED)) {
            HelperIpc.State st = state(CURRENT_PID, OTHER_GAME_PID, phase, true, now, ACTUAL_START_MS);
            assertTrue(st.isFinal(), "终态: " + phase);
            assertFalse(HelperConflict.isForeignActive(st, CURRENT_PID), "终态不挡门禁: " + phase);
        }
        // final 标志为 true 即终态（即使 phase 仍是中间态）；phase 属于终态集合时 final 标志缺失也算终态。
        assertFalse(HelperConflict.isForeignActive(
                state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, true, now, ACTUAL_START_MS), CURRENT_PID));
        assertFalse(HelperConflict.isForeignActive(
                state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_DONE, false, now, ACTUAL_START_MS), CURRENT_PID));
    }

    @Test
    void ownHelperOfCurrentGameProcessDoesNotBlockReentry() {
        long now = System.currentTimeMillis();
        HelperIpc.State own = state(CURRENT_PID, CURRENT_PID, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false,
                now, ACTUAL_START_MS);
        assertTrue(HelperConflict.isOwnHelper(own, CURRENT_PID));
        assertTrue(HelperConflict.isHelperAlive(own), "自有 helper 进程确实存活");
        assertFalse(HelperConflict.isForeignActive(own, CURRENT_PID), "本进程自己的 helper 不算冲突");
        // 换了新游戏进程（新 pid）后，旧 helper 的 gamePid != 当前 pid → 外部活跃 → 冲突。
        assertTrue(HelperConflict.isForeignActive(own, CURRENT_PID + 1L), "旧进程遗留 helper 对新进程算冲突");
        // gamePid 未知（0）不视为自有，保守按外部处理。
        HelperIpc.State unknownOwner = state(CURRENT_PID, 0L, HelperIpc.PHASE_PUSHING, false, now, ACTUAL_START_MS);
        assertFalse(HelperConflict.isOwnHelper(unknownOwner, CURRENT_PID));
        assertTrue(HelperConflict.isForeignActive(unknownOwner, CURRENT_PID));
    }

    @Test
    void t14OwnResumeHelperInActiveWriterPhasesBlocksEntry() {
        long now = System.currentTimeMillis();
        // T14：resume helper 的 gamePid==当前 pid，但 phase=PUSHING/SYNC_BEGIN/GAME_EXITED → 活跃写者 → 必须挡。
        for (String phase : List.of(HelperIpc.PHASE_PUSHING, HelperIpc.PHASE_SYNC_BEGIN, HelperIpc.PHASE_GAME_EXITED)) {
            HelperIpc.State ownWriter = state(CURRENT_PID, CURRENT_PID, phase, false, now, ACTUAL_START_MS);
            assertTrue(HelperConflict.isHelperAlive(ownWriter));
            assertTrue(HelperConflict.isOwnHelper(ownWriter, CURRENT_PID));
            assertTrue(HelperConflict.isActiveBlocker(ownWriter, CURRENT_PID), "自有活跃写者应挡: " + phase);
            assertTrue(HelperConflict.isForeignActive(ownWriter, CURRENT_PID), "兼容别名同语义: " + phase);
        }
        // 只有“自有 + WAITING_FOR_GAME_EXIT”才放行。
        HelperIpc.State ownWaiting = state(CURRENT_PID, CURRENT_PID, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false,
                now, ACTUAL_START_MS);
        assertFalse(HelperConflict.isActiveBlocker(ownWaiting, CURRENT_PID));
        // 旧游戏遗留 WAITING（gamePid!=当前）仍挡。
        assertTrue(HelperConflict.isActiveBlocker(state(CURRENT_PID, OTHER_GAME_PID,
                HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, false, now, ACTUAL_START_MS), CURRENT_PID));
        // 终态（即使 phase 名字看似写者）不挡。
        assertFalse(HelperConflict.isActiveBlocker(state(CURRENT_PID, CURRENT_PID, HelperIpc.PHASE_PUSHING, true,
                now, ACTUAL_START_MS), CURRENT_PID));
        // 已死的自有 PUSHING 不挡。
        assertFalse(HelperConflict.isActiveBlocker(state(DEAD_PID, CURRENT_PID, HelperIpc.PHASE_PUSHING, false,
                now, 0L), CURRENT_PID));
    }

    @Test
    void deadHelperDoesNotBlock() {
        long now = System.currentTimeMillis();
        HelperIpc.State dead = state(DEAD_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false, now, 0L);
        assertFalse(HelperConflict.isHelperAlive(dead));
        assertFalse(HelperConflict.isForeignActive(dead, CURRENT_PID));
        // helperPid 非法（0/负数）→ 不存活 → 不挡。
        assertFalse(HelperConflict.isForeignActive(state(0L, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false, now, 0L), CURRENT_PID));
        assertFalse(HelperConflict.isForeignActive(state(-1L, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false, now, 0L), CURRENT_PID));
        assertTrue(HelperConflict.isForeignActive(active(false, 0L), CURRENT_PID), "startInstant 未知(0)时信任 ProcessHandle.isAlive");
    }

    @Test
    void pidReuseIsDetectedByStartInstant() {
        Assumptions.assumeTrue(ACTUAL_START_MS > 0L, "当前 JVM 需能读到进程启动时刻");
        // 同 PID 但声明启动时刻与真实相差 >10s → 视为 PID 被复用，原 helper 已死。
        HelperIpc.State reused = state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false,
                System.currentTimeMillis(), ACTUAL_START_MS + HelperConflict.PID_START_TOLERANCE_MS + 5000L);
        assertFalse(HelperConflict.isHelperAlive(reused), "PID 复用（启动时刻明显不符）应视为已死");
        assertFalse(HelperConflict.isForeignActive(reused, CURRENT_PID));
        // 容差内（helper 记录的是进程刚启动的时刻，与 OS 值有几秒差）仍视为存活。
        HelperIpc.State tolerant = state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false,
                System.currentTimeMillis(), ACTUAL_START_MS + HelperConflict.PID_START_TOLERANCE_MS - 1000L);
        assertTrue(HelperConflict.isHelperAlive(tolerant));
        assertTrue(HelperConflict.isForeignActive(tolerant, CURRENT_PID));
    }

    @Test
    void staleHeartbeatOnlyWarnsButAliveHelperStillBlocks() {
        long now = 1_000_000L;
        HelperIpc.State fresh = state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false,
                now - 2000L, ACTUAL_START_MS);
        assertFalse(HelperConflict.heartbeatStale(fresh, now));
        HelperIpc.State stale = state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false,
                now - HelperIpc.HEARTBEAT_STALE_MS - 1L, ACTUAL_START_MS);
        assertTrue(HelperConflict.heartbeatStale(stale, now));
        // 心跳过期但 helper 进程仍存活 → 保守仍视为冲突（不解除阻挡）。
        assertTrue(HelperConflict.isForeignActive(stale, CURRENT_PID), "心跳旧但存活仍保守阻挡");
        assertTrue(HelperConflict.heartbeatStale(state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false, 0L, 0L), now));
        assertTrue(HelperConflict.heartbeatStale(null, now));
    }

    @Test
    void nullStateAndPhaseLabels() {
        assertFalse(HelperConflict.isForeignActive(null, CURRENT_PID));
        assertFalse(HelperConflict.isHelperAlive(null));
        assertFalse(HelperConflict.isOwnHelper(null, CURRENT_PID));
        assertEquals("未知阶段", HelperConflict.phaseLabel(null));
        assertEquals("未知阶段", HelperConflict.phaseLabel("  "));
        assertEquals("CUSTOM_PHASE", HelperConflict.phaseLabel("CUSTOM_PHASE"));
        assertEquals("等待旧游戏进程退出", HelperConflict.phaseLabel(HelperIpc.PHASE_WAITING_FOR_GAME_EXIT));
        assertEquals("旧游戏已退出，准备同步", HelperConflict.phaseLabel(HelperIpc.PHASE_GAME_EXITED));
        assertEquals("正在准备提交/推送", HelperConflict.phaseLabel(HelperIpc.PHASE_SYNC_BEGIN));
        assertEquals("正在提交并推送", HelperConflict.phaseLabel(HelperIpc.PHASE_PUSHING));
        assertEquals("已完成推送", HelperConflict.phaseLabel(HelperIpc.PHASE_DONE));
        assertEquals("无需推送", HelperConflict.phaseLabel(HelperIpc.PHASE_NO_CHANGES));
        assertEquals("已取消", HelperConflict.phaseLabel(HelperIpc.PHASE_CANCELLED));
        assertEquals("失败", HelperConflict.phaseLabel(HelperIpc.PHASE_FAILED));
    }

    @Test
    void ackStatusSemantics() {
        assertTrue(HelperConflict.isAckSuccess(HelperIpc.ACK_CANCELLED));
        assertTrue(HelperConflict.isAckSuccess(HelperIpc.ACK_ALREADY_DONE));
        assertFalse(HelperConflict.isAckSuccess(HelperIpc.ACK_CANCEL_FAILED));
        assertFalse(HelperConflict.isAckSuccess(HelperIpc.ACK_NOT_RUNNING));
        assertFalse(HelperConflict.isAckSuccess("CANCELLED "), "不做 trim，调用方先 normalize");
        assertFalse(HelperConflict.isAckSuccess(null));

        assertTrue(HelperConflict.isAckFailure(HelperIpc.ACK_CANCEL_FAILED));
        assertTrue(HelperConflict.isAckFailure(HelperIpc.ACK_NOT_RUNNING));
        assertFalse(HelperConflict.isAckFailure(HelperIpc.ACK_CANCELLED));
        assertFalse(HelperConflict.isAckFailure(HelperIpc.ACK_ALREADY_DONE));
        assertFalse(HelperConflict.isAckFailure(null));

        assertEquals("CANCELLED", HelperConflict.normalizeStatus(" cancelled "));
        assertEquals("", HelperConflict.normalizeStatus(null));

        HelperIpc.Ack ack = new HelperIpc.Ack("req-1", HelperIpc.ACK_CANCELLED, "ok", 123L);
        assertTrue(HelperConflict.isAckMatch(ack, "req-1"));
        assertFalse(HelperConflict.isAckMatch(ack, "req-2"), "旧 requestId 的 ack 不匹配");
        assertFalse(HelperConflict.isAckMatch(ack, null));
        assertFalse(HelperConflict.isAckMatch(ack, "  "));
        assertFalse(HelperConflict.isAckMatch(null, "req-1"));
    }

    @Test
    void heartbeatAgeAndSummaryTexts() {
        assertEquals("未知", HelperConflict.describeHeartbeatAge(0L, 1000L));
        assertEquals("刚刚", HelperConflict.describeHeartbeatAge(1000L, 1500L));
        assertEquals("5 秒前", HelperConflict.describeHeartbeatAge(1000L, 6000L));
        assertEquals("2 分钟前", HelperConflict.describeHeartbeatAge(0L + 1L, 1L + 125_000L));
        assertTrue(HelperConflict.describeHeartbeatAge(1000L, 500L).equals("刚刚"), "未来时间不出现负数秒");

        assertEquals("（无 helper state）", HelperConflict.summary(null, 1000L));
        HelperIpc.State st = state(CURRENT_PID, OTHER_GAME_PID, HelperIpc.PHASE_PUSHING, false, 10_000L, 0L);
        String sum = HelperConflict.summary(st, 15_000L);
        assertTrue(sum.contains("正在提交并推送") && sum.contains("PUSHING"), sum);
        assertTrue(sum.contains("helperPid=" + CURRENT_PID), sum);
        assertTrue(sum.contains("gamePid=" + OTHER_GAME_PID), sum);
        assertTrue(sum.contains("5 秒前"), sum);
        assertTrue(sum.contains("phase message"), sum);
    }

    @Test
    void timeoutAndPollConstantsWithinSpec() {
        assertEquals(4_000L, HelperConflict.ACK_TIMEOUT_MS, "ack 等待应在 3–5s，取 4s");
        assertTrue(HelperConflict.ACK_TIMEOUT_MS >= 3_000L && HelperConflict.ACK_TIMEOUT_MS <= 5_000L);
        // 发布阻断修复（取消真 bug）：主等待 4s 后若 helper 仍在清理进程树/只读对账，再宽限 4s（总 ≤8s）；
        // 未确认前不得显示“已取消”，conflict 界面只在 ack+journal 一致或 journal 终态时下结论。
        assertEquals(4_000L, HelperConflict.ACK_GRACE_MS, "清理/对账宽限 4s");
        assertEquals(8_000L, HelperConflict.ACK_TIMEOUT_MS + HelperConflict.ACK_GRACE_MS, "取消等待总上限 8s");
        assertTrue(HelperConflict.ACK_POLL_INTERVAL_MS > 0L && HelperConflict.ACK_POLL_INTERVAL_MS <= 500L);
        assertEquals(10_000L, HelperConflict.PID_START_TOLERANCE_MS);
        assertTrue(List.of(HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, HelperIpc.PHASE_GAME_EXITED, HelperIpc.PHASE_SYNC_BEGIN,
                HelperIpc.PHASE_PUSHING).contains(HelperIpc.PHASE_PUSHING));
    }
}
