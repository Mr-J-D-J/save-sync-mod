package dev.savesync.archive;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T15 归档重开：{@link ArchiveNaming} 固定命名规则（纯逻辑，Linux/Windows 可移植）。
 */
class ArchiveNamingTest {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    @Test
    void sanitizeUser_replacesIllegalTagCharsAndTruncates() {
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser("SaveSync"));
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser(null));
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser("   "));
        assertEquals("A-B", ArchiveNaming.sanitizeUser("  A  B "));
        String dirty = "a b~c^d:e?f*g[h]i\\j/k..l@{m";
        String clean = ArchiveNaming.sanitizeUser(dirty);
        assertFalse(clean.matches(".*[\\s~^:?*\\[\\\\/].*"), "不得含空白/非法 tag 字符: " + clean);
        assertFalse(clean.contains(".."), "不得含 ..: " + clean);
        assertFalse(clean.contains("@{"), "不得含 @{: " + clean);
        assertFalse(clean.startsWith("-") || clean.endsWith("-"), "不得首尾 -: " + clean);
        assertEquals(32, ArchiveNaming.sanitizeUser("x".repeat(100)).length(), "应截断到 32 字符");
    }

    @Test
    void tagName_formatAndLengthUnder100() {
        long epoch = 1_798_630_000_000L;
        String tag = ArchiveNaming.tagName(0, SHA, "SaveSync", epoch);
        assertTrue(Pattern.matches("0-" + SHA + "-SaveSync-\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}", tag), "tag 格式: " + tag);
        assertTrue(tag.length() < 100, "tag 长度应 <100: " + tag.length());
        // 非法/超长 user.name：清洗 + 截断后 tag 仍 <100 且无空白
        String longUser = "User Name With Spaces And ~^:?*[\\] And " + "x".repeat(80);
        String tag2 = ArchiveNaming.tagName(123456, SHA, longUser, epoch);
        assertTrue(tag2.length() < 100, "超长 user 的 tag 仍应 <100: " + tag2.length() + " " + tag2);
        assertFalse(tag2.contains(" "), "tag 不得含空白: " + tag2);
        assertTrue(tag2.startsWith("123456-" + SHA + "-"), "seq/C 前缀: " + tag2);
    }

    @Test
    void releaseAssetAndRunNameRules() {
        assertEquals("0-part-001.zip", ArchiveNaming.partName(0, 1));
        assertEquals("12-part-003.zip", ArchiveNaming.partName(12, 3));
        assertEquals("12-SHA256SUMS.txt", ArchiveNaming.sumsName(12));
        assertEquals("12-part-", ArchiveNaming.partPrefix(12));
        assertEquals("SaveSync Archive 0-" + SHA + "-SaveSync-2026-12-30-20.55",
                ArchiveNaming.runName("0-" + SHA + "-SaveSync-2026-12-30-20.55"));
        String tag = "7-" + SHA + "-SaveSync-2026-12-30-20.55";
        assertEquals(tag, ArchiveNaming.tagFromRunName(ArchiveNaming.runName(tag)));
        assertNull(ArchiveNaming.tagFromRunName("Other Workflow " + tag));
        assertNull(ArchiveNaming.tagFromRunName(null));
        assertTrue(ArchiveNaming.formatTagTime(1_798_630_000_000L).matches("\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}"));
    }
}
