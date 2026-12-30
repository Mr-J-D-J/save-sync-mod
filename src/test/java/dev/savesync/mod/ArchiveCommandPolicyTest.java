package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T16 {@code /savesync archive <存档名>} 目标校验纯逻辑测试（{@link ArchiveCommandPolicy}）。
 */
class ArchiveCommandPolicyTest {
    private static ArchiveCommandPolicy.Error check(boolean enabled, boolean inWorld, boolean target, boolean found,
                                                    boolean managed, boolean current, boolean activeOp, boolean helper,
                                                    boolean journal) {
        return ArchiveCommandPolicy.check(enabled, inWorld, target, found, managed, current, activeOp, helper, journal);
    }

    @Test
    void passingTargetReturnsNull() {
        assertNull(check(true, true, true, true, true, false, false, false, false),
                "受管、非当前世界、无活跃 op/helper/journal → 通过（打开确认窗）");
    }

    @Test
    void disabledAndWorldRequirementsComeFirst() {
        assertEquals(ArchiveCommandPolicy.Error.DISABLED,
                check(false, true, true, true, true, false, false, false, false), "archive.enabled=false → 禁用（即使其它条件也错）");
        assertEquals(ArchiveCommandPolicy.Error.NOT_IN_WORLD,
                check(true, false, true, true, true, false, false, false, false), "不在世界内 → 拒绝");
        assertEquals(ArchiveCommandPolicy.Error.NO_TARGET,
                check(true, true, false, true, true, false, false, false, false), "无目标参数 → 拒绝");
    }

    @Test
    void targetMustExistBeManagedAndNotCurrentWorld() {
        assertEquals(ArchiveCommandPolicy.Error.TARGET_NOT_FOUND,
                check(true, true, true, false, true, false, false, false, false));
        assertEquals(ArchiveCommandPolicy.Error.TARGET_NOT_MANAGED,
                check(true, true, true, true, false, false, false, false, false), "未受管 → 拒绝");
        assertEquals(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD,
                check(true, true, true, true, true, true, false, false, false), "目标=当前打开世界 → 拒绝");
    }

    @Test
    void busyArchiveHelperOrJournalReject() {
        assertEquals(ArchiveCommandPolicy.Error.ALREADY_ARCHIVING,
                check(true, true, true, true, true, false, true, false, false), "已在归档（活跃 op）→ 拒绝");
        assertEquals(ArchiveCommandPolicy.Error.ACTIVE_HELPER,
                check(true, true, true, true, true, false, false, true, false), "活跃 helper → 拒绝");
        assertEquals(ArchiveCommandPolicy.Error.UNFINISHED_JOURNAL,
                check(true, true, true, true, true, false, false, false, true), "未完成 journal → 拒绝");
    }

    @Test
    void precedenceIsDeterministic() {
        // 当前世界优先于“已在归档/helper/journal”；已在归档优先于 helper/journal。
        assertEquals(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD,
                check(true, true, true, true, true, true, true, true, true));
        assertEquals(ArchiveCommandPolicy.Error.ALREADY_ARCHIVING,
                check(true, true, true, true, true, false, true, true, true));
        assertEquals(ArchiveCommandPolicy.Error.ACTIVE_HELPER,
                check(true, true, true, true, true, false, false, true, true));
        assertEquals(ArchiveCommandPolicy.Error.UNFINISHED_JOURNAL,
                check(true, true, true, true, true, false, false, false, true));
    }

    @Test
    void messagesAreChineseActionableAndMentionTarget() {
        String target = "SyncE2E";
        for (ArchiveCommandPolicy.Error e : ArchiveCommandPolicy.Error.values()) {
            String m = ArchiveCommandPolicy.message(e, target, "CurrentWorld");
            assertNotNull(m);
            assertFalse(m.isBlank(), e + " 消息不应为空");
        }
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.DISABLED, target, "W").contains("[archive].enabled=false"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD, target, "W")
                .contains("不能在要归档重开的存档内执行"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD, target, "W").contains(target));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.TARGET_NOT_MANAGED, target, "W").contains("未受管"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.ALREADY_ARCHIVING, target, "W").contains("归档重开中"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.ACTIVE_HELPER, target, "W").contains("helper"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.UNFINISHED_JOURNAL, target, "W").contains("分片推送"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.NO_TARGET, target, "W").contains("/savesync archive <存档名>"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.NOT_IN_WORLD, target, "W").contains("世界内"));
        assertTrue(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.NO_TARGET, "  ", "W").contains("缺少目标存档名"));
        assertTrue(ArchiveCommandPolicy.usage().contains("/savesync archive <存档名>"));
        assertTrue(ArchiveCommandPolicy.usage().contains("archive-reopen"));
    }
}
