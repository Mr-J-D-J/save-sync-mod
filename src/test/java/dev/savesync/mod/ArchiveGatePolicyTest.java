package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.archive.ArchiveOp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T16 归档重开门禁纯逻辑测试（{@link ArchiveGatePolicy}）：活跃 phase/op、预检决策、legacy、文案。
 */
class ArchiveGatePolicyTest {
    private static ArchiveOp op(String phase) {
        Map<String, Object> m = new HashMap<>();
        m.put("phase", phase);
        m.put("mode", "ARCHIVE");
        m.put("repoKey", "k");
        m.put("saveName", "T");
        return new ArchiveOp(m);
    }

    @Test
    void activePhasesAreExactlyTheNonTerminalOnes() {
        for (String p : List.of(ArchiveOp.PHASE_QUEUED, ArchiveOp.PHASE_PREPARING, ArchiveOp.PHASE_UPLOADING_CHUNKS,
                ArchiveOp.PHASE_DISPATCHED, ArchiveOp.PHASE_WAITING_RELEASE, ArchiveOp.PHASE_RELEASE_READY,
                ArchiveOp.PHASE_FORCE_PUSHING, ArchiveOp.PHASE_FINALIZING)) {
            assertTrue(ArchiveGatePolicy.isActivePhase(p), "非终态应挡: " + p);
            assertTrue(ArchiveGatePolicy.isActiveOp(op(p)), "isActiveOp: " + p);
            assertTrue(ArchiveGatePolicy.shouldBlock(op(p)), "shouldBlock: " + p);
        }
        for (String p : List.of(ArchiveOp.PHASE_COMPLETED, ArchiveOp.PHASE_FAILED, ArchiveOp.PHASE_CANCELLED)) {
            assertFalse(ArchiveGatePolicy.isActivePhase(p), "终态不挡: " + p);
            assertFalse(ArchiveGatePolicy.isActiveOp(op(p)), "isActiveOp terminal: " + p);
            assertFalse(ArchiveGatePolicy.shouldBlock(op(p)), "shouldBlock terminal: " + p);
        }
        assertFalse(ArchiveGatePolicy.isActiveOp(null), "无 op 不挡");
        assertFalse(ArchiveGatePolicy.isActivePhase(null));
        assertFalse(ArchiveGatePolicy.isActivePhase(""));
        assertFalse(ArchiveGatePolicy.isActivePhase("SOME_UNKNOWN_PHASE"), "未知 phase 保守不挡（避免永久卡死）");
    }

    @Test
    void blockIsIndependentOfArchiveEnabledAndAutoPull() {
        // 活跃 op 的 Block 与 [archive].enabled 无关：任何模式/开关下都挡。
        ArchiveOp active = op(ArchiveOp.PHASE_FORCE_PUSHING);
        assertTrue(ArchiveGatePolicy.shouldBlock(active));
        // 预检只在 archive.enabled && 原门禁会运行（autoPull）时进行。
        assertTrue(ArchiveGatePolicy.shouldPrecheck(true, true));
        assertFalse(ArchiveGatePolicy.shouldPrecheck(false, true), "archive.enabled=false 不做远端预检/不提示 ADOPT");
        assertFalse(ArchiveGatePolicy.shouldPrecheck(true, false), "autoPull=false 原门禁不运行时不做预检");
        assertFalse(ArchiveGatePolicy.shouldPrecheck(false, false));
    }

    @Test
    void mismatchOnlyWhenRemoteSeqGreaterThanLocal() {
        assertTrue(ArchiveGatePolicy.isMismatch(3, 1));
        assertTrue(ArchiveGatePolicy.isMismatch(1, 0));
        assertFalse(ArchiveGatePolicy.isMismatch(1, 1), "相等 → 正常门禁");
        assertFalse(ArchiveGatePolicy.isMismatch(0, 0), "均 0/legacy → 正常门禁");
        assertFalse(ArchiveGatePolicy.isMismatch(0, 2), "本地更新（local > remote）不提示覆盖本地");
        assertTrue(ArchiveGatePolicy.isLegacy(0, 0, false), "无 seq 文件 + 本地 0 → legacy");
        assertTrue(ArchiveGatePolicy.isLegacy(0, 0, true), "均 0 → legacy");
        assertFalse(ArchiveGatePolicy.isLegacy(1, 0, true), "remoteSeq=1 → 非 legacy");
    }

    @Test
    void precheckOutcomeMatrix() {
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.DISABLED,
                ArchiveGatePolicy.precheck(false, 5, 1, true), "禁用 → 不预检");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.MISMATCH,
                ArchiveGatePolicy.precheck(true, 2, 0, true), "remoteSeq > localSeq → MISMATCH");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.MISMATCH,
                ArchiveGatePolicy.precheck(true, 1, 0, false), "远端无 seq 字段但 seq=1 > 本地 0 仍 MISMATCH");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL,
                ArchiveGatePolicy.precheck(true, 0, 0, false), "无 seq → legacy");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL,
                ArchiveGatePolicy.precheck(true, 3, 3, true), "相等 → 正常门禁");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL,
                ArchiveGatePolicy.precheck(true, 0, 1, true), "local > remote → 正常门禁");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL,
                ArchiveGatePolicy.precheck(true, 1, 2, true), "localSeq 更大不触发覆盖本地");
    }

    @Test
    void phaseAndModeLabels() {
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_QUEUED).contains("排队"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_UPLOADING_CHUNKS).contains("上传"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_WAITING_RELEASE).contains("Release"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_FORCE_PUSHING).contains("强制推送"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_FINALIZING).contains("收尾"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_COMPLETED).contains("完成"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_FAILED).contains("失败"));
        assertTrue(ArchiveGatePolicy.phaseLabel(ArchiveOp.PHASE_CANCELLED).contains("取消"));
        assertNotNull(ArchiveGatePolicy.phaseLabel(null));
        assertTrue(ArchiveGatePolicy.modeLabel(ArchiveOp.MODE_ARCHIVE).contains("归档"));
        assertTrue(ArchiveGatePolicy.modeLabel(ArchiveOp.MODE_ADOPT).contains("覆盖本地"));
        assertNotNull(ArchiveGatePolicy.modeLabel(null));
    }

    @Test
    void tagPreviewTextUsesTemplateOrFallback() {
        String t = ArchiveGatePolicy.tagPreviewText(0, "0-<C_sha>-SaveSync-2026-12-30-21.30");
        assertTrue(t.contains("预计 tag：0-<C_sha>-SaveSync-2026-12-30-21.30"), t);
        assertTrue(t.contains("<C_sha> 由 worker 构造单提交 C 后确定"), t);
        String fallback = ArchiveGatePolicy.tagPreviewText(4, null);
        assertTrue(fallback.contains("4-<C_sha>-<git user.name>-<yyyy-MM-dd-HH.mm>"), fallback);
    }
}
