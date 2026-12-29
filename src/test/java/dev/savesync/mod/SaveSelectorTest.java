package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.savesync.core.SaveEntry;
import dev.savesync.core.SaveKind;
import dev.savesync.core.SyncErrorCode;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 选择器测试：1 起始序号 / 大小写不敏感名称 / 路径 / 重名与越界必须明确报错（不随便选第一个）。
 */
class SaveSelectorTest {

    @TempDir
    Path temp;

    private ScannedSave save(String rootName, String name) {
        Path root = temp.resolve(rootName).toAbsolutePath().normalize();
        Path dir = root.resolve(name).toAbsolutePath().normalize();
        SaveEntry entry = new SaveEntry(dir, name, SaveKind.MANAGED, true,
                "https://example.invalid/x", "https://example.invalid/x", "k", "k", "测试受管", SyncErrorCode.NONE, null);
        return new ScannedSave(entry, root, rootName, true);
    }

    private ScanSnapshot snapshot(ScannedSave... saves) {
        return new ScanSnapshot(List.of(saves), List.of(), List.of(), 1L);
    }

    @Test
    void oneBasedIndex() {
        ScanSnapshot s = snapshot(save("rootA", "World A"), save("rootA", "World B"), save("rootB", "World C"));
        assertEquals("World A", SaveSelector.select(s, "1").save().name());
        assertEquals("World C", SaveSelector.select(s, "3").save().name());
        SaveSelector.Result zero = SaveSelector.select(s, "0");
        assertFalse(zero.ok());
        assertTrue(zero.error().contains("超出范围"), zero.error());
        SaveSelector.Result over = SaveSelector.select(s, "4");
        assertFalse(over.ok());
        assertTrue(over.error().contains("超出范围"), over.error());
        SaveSelector.Result huge = SaveSelector.select(s, "99999999999999999999");
        assertFalse(huge.ok());
        assertTrue(huge.error().contains("过大"), huge.error());
    }

    @Test
    void nameIsCaseInsensitiveAndTrimmed() {
        ScannedSave a = save("rootA", "My World");
        ScanSnapshot s = snapshot(a, save("rootA", "Other"));
        SaveSelector.Result r = SaveSelector.select(s, "  my world  ");
        assertTrue(r.ok(), r.error());
        assertEquals(a.path(), r.save().path());
    }

    @Test
    void duplicateNamesAreRejectedWithCandidates() {
        ScannedSave a = save("rootA", "Dup");
        ScannedSave b = save("rootB", "Dup");
        ScanSnapshot s = snapshot(a, b, save("rootB", "Unique"));
        SaveSelector.Result r = SaveSelector.select(s, "dup");
        assertFalse(r.ok());
        assertNull(r.save());
        assertTrue(r.error().contains("匹配到 2 个"), r.error());
        assertTrue(r.error().contains("rootA") && r.error().contains("rootB"), r.error());
        // 用序号仍可明确选中。
        assertEquals("rootA", SaveSelector.select(s, "1").save().rootLabel());
        assertEquals("rootB", SaveSelector.select(s, "2").save().rootLabel());
    }

    @Test
    void absoluteAndRelativePaths() {
        ScannedSave a = save("rootA", "World A");
        ScannedSave b = save("rootB", "World B");
        ScanSnapshot s = snapshot(a, b);
        SaveSelector.Result abs = SaveSelector.select(s, b.path().toString(), temp.resolve("rootA"));
        assertTrue(abs.ok(), abs.error());
        assertEquals("World B", abs.save().name());

        // 相对路径相对 gameDir：rootB/World B
        SaveSelector.Result rel = SaveSelector.select(s, "rootB/World B", temp);
        assertTrue(rel.ok(), rel.error());
        assertEquals("World B", rel.save().name());

        SaveSelector.Result notFound = SaveSelector.select(s, "rootC/missing", temp);
        assertFalse(notFound.ok());
        assertTrue(notFound.error().contains("未找到路径"), notFound.error());
    }

    @Test
    void unknownBlankAndEmptySnapshotErrors() {
        ScanSnapshot s = snapshot(save("rootA", "World A"));
        SaveSelector.Result unknown = SaveSelector.select(s, "NoSuchWorld");
        assertFalse(unknown.ok());
        assertTrue(unknown.error().contains("未找到"), unknown.error());
        SaveSelector.Result blank = SaveSelector.select(s, "   ");
        assertFalse(blank.ok());
        assertNotNull(blank.error());
        SaveSelector.Result emptySnap = SaveSelector.select(ScanSnapshot.empty(), "1");
        assertFalse(emptySnap.ok());
        assertTrue(emptySnap.error().contains("没有扫描到任何存档"), emptySnap.error());
        SaveSelector.Result nullSnap = SaveSelector.select(null, "1");
        assertFalse(nullSnap.ok());
    }
}
