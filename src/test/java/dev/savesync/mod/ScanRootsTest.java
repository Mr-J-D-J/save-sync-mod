package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 扫描根解析测试：当前实例 + PCL 同级/嵌套 versions + 额外目录 + 去重/告警；解析本身只读、不创建目录。
 */
class ScanRootsTest {

    @TempDir
    Path temp;

    @Test
    void currentInstanceOnly() {
        Path gd = temp.resolve("instance");
        ScanRoots.Resolution r = ScanRoots.resolve(gd, true, false, List.of());
        assertEquals(1, r.roots().size());
        ScanRoots.ScanRoot root = r.roots().get(0);
        assertEquals(gd.resolve("saves").toAbsolutePath().normalize(), root.path());
        assertTrue(root.currentInstance());
        assertEquals("当前实例", root.label());
        assertTrue(r.warnings().isEmpty());
        // 只读：resolve 不得创建任何目录。
        assertFalse(Files.exists(gd), "resolve 不应创建 gameDir/saves");
    }

    @Test
    void pclSiblingVersionsScannedAndGameDirIsCurrentFirst() throws IOException {
        Path versions = temp.resolve("versions");
        Path v1 = versions.resolve("V1");
        Path v2saves = Files.createDirectories(versions.resolve("V2").resolve("saves"));
        Files.createDirectories(v1.resolve("saves"));
        Files.createDirectories(versions.resolve("V3")); // 无 saves：忽略

        ScanRoots.Resolution r = ScanRoots.resolve(v1, true, true, List.of());
        assertEquals(2, r.roots().size());
        assertEquals(v1.resolve("saves").toAbsolutePath().normalize(), r.roots().get(0).path());
        assertTrue(r.roots().get(0).currentInstance());
        assertEquals("当前实例", r.roots().get(0).label());
        assertEquals(v2saves.toAbsolutePath().normalize(), r.roots().get(1).path());
        assertFalse(r.roots().get(1).currentInstance());
        assertEquals("其他版本 V2", r.roots().get(1).label());
    }

    @Test
    void vanillaLayoutVersionsBelowGameDir() throws IOException {
        Path gd = temp.resolve("mc");
        Files.createDirectories(gd.resolve("saves"));
        Path a = Files.createDirectories(gd.resolve("versions").resolve("1.21.1").resolve("saves"));
        Path b = Files.createDirectories(gd.resolve("versions").resolve("1.21.2").resolve("saves"));

        ScanRoots.Resolution r = ScanRoots.resolve(gd, true, true, List.of());
        assertEquals(3, r.roots().size());
        assertEquals(gd.resolve("saves").toAbsolutePath().normalize(), r.roots().get(0).path());
        assertTrue(r.roots().get(0).currentInstance());
        assertEquals(a.toAbsolutePath().normalize(), r.roots().get(1).path());
        assertEquals(b.toAbsolutePath().normalize(), r.roots().get(2).path());
        assertEquals("其他版本 1.21.1", r.roots().get(1).label());
        assertFalse(r.roots().get(1).currentInstance());
    }

    @Test
    void extraRootsRelativeAbsoluteMissingAndDedup() throws IOException {
        Path gd = temp.resolve("inst");
        Files.createDirectories(gd.resolve("saves"));
        Path extra = Files.createDirectories(gd.resolve("extra").resolve("saves"));
        Path abs = Files.createDirectories(temp.resolve("absSaves"));

        ScanRoots.Resolution r = ScanRoots.resolve(gd, true, false,
                List.of("extra/saves", abs.toString(), "missing/saves", "   "));
        assertEquals(3, r.roots().size());
        assertEquals(gd.resolve("saves").toAbsolutePath().normalize(), r.roots().get(0).path());
        assertEquals(extra.toAbsolutePath().normalize(), r.roots().get(1).path());
        assertEquals("额外目录 1", r.roots().get(1).label());
        assertFalse(r.roots().get(1).currentInstance());
        assertEquals(abs.toAbsolutePath().normalize(), r.roots().get(2).path());
        assertEquals("额外目录 2", r.roots().get(2).label());
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("missing"), r.warnings().get(0));
        assertFalse(Files.exists(gd.resolve("missing")));

        // 额外目录与当前实例重复：保留“当前实例”标签，不重复列出。
        ScanRoots.Resolution dedup = ScanRoots.resolve(gd, true, false, List.of("saves"));
        assertEquals(1, dedup.roots().size());
        assertEquals("当前实例", dedup.roots().get(0).label());
        assertTrue(dedup.roots().get(0).currentInstance());
    }

    @Test
    void disablingEverythingYieldsNoRoots() {
        ScanRoots.Resolution r = ScanRoots.resolve(temp.resolve("nope"), false, false, List.of());
        assertTrue(r.roots().isEmpty());
        assertTrue(r.warnings().isEmpty());
    }
}
