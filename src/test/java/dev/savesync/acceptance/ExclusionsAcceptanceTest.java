package dev.savesync.acceptance;

import dev.savesync.core.InitResult;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * D 组：排除/保留规则与误跟踪清理独立验收（prompt §4.6 / CONTRACT §5.2）。
 *
 * <p>样本来自只读真实副本（复制，不动源）：核心世界文件（level.dat、.mca、advancements/stats/playerdata/data/
 * serverconfig/datapacks、中文文件名等）必须入库；voxy/、session.lock、logs/、crash-reports/、*.log、*.tmp、
 * *.bak、level.dat_old、.DS_Store、Thumbs.db 不得入库。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("D. 排除 / 保留 / 误跟踪清理")
class ExclusionsAcceptanceTest extends AcceptanceTestBase {

    @Test
    @DisplayName("D-01~04 真实样本保留与排除矩阵；排除文件变化不触发提交；核心文件变化正常提交")
    void d01_d04_exclusionAndRetentionMatrix() {
        requireRealData();
        RepoCase fc = createRepoCase("exclude", "d01-matrix", baseSaveFiles());
        try {
            Path b = fc.b();
            List<String> trackedSamples = new ArrayList<>();
            // 固定顶层核心文件（复制真实副本）。level.dat 保留 baseSaveFiles 的文本内容：
            // 真实 level.dat 是 gzip 二进制 NBT，若覆盖后还追加文本 "core-change\n" 会破坏其格式，
            // 且 D-04 的期望文本 "base-level\ncore-change\n" 基于文本夹具（纯测试夹具问题）。
            for (String rel : List.of("icon.png", "kubejs_persistent_data.nbt", "alternate-current.conf",
                    "antarchy_world.json", "xaeromap.txt", "mfix_stronghold_cache_v2.nbt")) {
                copyFile(SAVE_COPY.resolve(rel), b.resolve(rel));
                trackedSamples.add(rel);
            }
            trackedSamples.add("level.dat");
            // 按目录动态挑选小型真实样本（避免占用 E 盘空间）
            Map<String, String> picks = new LinkedHashMap<>();
            picks.put("region", pickUnder("region", ".mca", 1, 200_000));
            picks.put("DIM1", pickUnder("DIM1", ".mca", 1, 2_000_000));
            picks.put("dimensions", pickUnder("dimensions", null, 1, 2_000_000));
            picks.put("entities", pickUnder("entities", ".mca", 1, 200_000));
            picks.put("poi", pickUnder("poi", ".mca", 1, 200_000));
            picks.put("advancements", pickUnder("advancements", ".json", 1, 200_000));
            picks.put("stats", pickUnder("stats", ".json", 1, 200_000));
            picks.put("playerdata", pickUnder("playerdata", ".dat", 1, 200_000));
            picks.put("data", pickUnder("data", null, 1, 100_000));
            picks.put("serverconfig", pickUnder("serverconfig", ".toml", 1, 200_000));
            picks.put("datapacks", pickUnder("datapacks", null, 1, 100_000));
            for (Map.Entry<String, String> e : picks.entrySet()) {
                assertNotNull(e.getValue(), "未能从真实副本挑选样本: " + e.getKey());
                copyFile(SAVE_COPY.resolve(e.getValue()), b.resolve(e.getValue()));
                trackedSamples.add(e.getValue());
            }
            // 中文文件名真实样本（enxv 目录内的 B52改.excraft）
            String chineseReal = "enxv_aeronautics_server_structures/b1235eb6-b9f3-4f5f-a46e-812213a5c381/B52改.excraft";
            copyFile(SAVE_COPY.resolve(chineseReal), b.resolve(chineseReal));
            trackedSamples.add(chineseReal);
            // 真实 playerdata 的 .dat_old：内建规则只排除 level.dat_old，不应误排除 .dat_old → 必须保留
            String datOld = pickUnder("playerdata", ".dat_old", 1, 200_000);
            assertNotNull(datOld, "真实副本应有 playerdata/*.dat_old 样本");
            copyFile(SAVE_COPY.resolve(datOld), b.resolve(datOld));
            trackedSamples.add(datOld);

            // 合成中文路径/中文名（受管存档常见）
            writeText(b.resolve("region/中文区域.mca"), "synthetic chinese-named region data\n");
            writeText(b.resolve("日志测试.txt"), "中文文件名但非 .log → 应保留\n");
            trackedSamples.add("region/中文区域.mca");
            trackedSamples.add("日志测试.txt");

            // 排除项（复制真实 session.lock / level.dat_old + 合成）
            copyFile(SAVE_COPY.resolve("session.lock"), b.resolve("session.lock"));
            copyFile(SAVE_COPY.resolve("level.dat_old"), b.resolve("level.dat_old"));
            Map<String, String> excluded = new LinkedHashMap<>();
            excluded.put("logs/latest.log", "latest log\n");
            excluded.put("logs/debug.log", "debug log\n");
            excluded.put("logs/嵌套/深层.log", "nested log\n");
            excluded.put("crash-reports/crash-2026-12-29.txt", "crash report\n");
            excluded.put("temp.tmp", "temp\n");
            excluded.put("old.bak", "backup\n");
            excluded.put("voxy/other-cache.bin", "voxy small cache\n");
            excluded.put("voxy/abc/000999.sst", "voxy small sst placeholder\n");
            excluded.put(".DS_Store", "dsstore\n");
            excluded.put("Thumbs.db", "thumbs\n");
            excluded.put("serverconfig/backup.toml.bak", "bak backup\n");
            for (Map.Entry<String, String> e : excluded.entrySet()) {
                writeText(b.resolve(e.getKey()), e.getValue());
            }
            String voxyReal = "voxy/2aa037cca4bfa663215bfbe4cb97d4e4/storage/000323.sst";
            copyFile(SAVE_COPY.resolve(voxyReal), b.resolve(voxyReal));

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            PushResult p = svc.autoPush();
            log("autoPush: success=" + p.success + " commits=" + p.commitsCreated + " batches=" + p.batchesPushed
                    + " pending=" + p.pendingRemaining + " error=" + p.errorCode + " msg=" + p.message
                    + " warnings=" + p.warnings);
            assertTrue(p.success, "autoPush 应成功: " + p.message);
            assertEquals(SyncErrorCode.NONE, p.errorCode);
            assertEquals(0, p.pendingRemaining);
            String remote1 = remoteHead(fc.bare(), "main");
            assertEquals(remote1, head(b), "远端应等于本地 HEAD");

            List<String> tracked = trackedInIndex(b);
            List<String> tree = treePaths(fc.bare(), "refs/heads/main");
            Set<String> trackedSet = new LinkedHashSet<>(tracked);
            Set<String> treeSet = new LinkedHashSet<>(tree);

            List<String> missingTracked = new ArrayList<>();
            for (String rel : trackedSamples) {
                if (!trackedSet.contains(rel)) {
                    missingTracked.add(rel);
                }
                if (!treeSet.contains(rel)) {
                    missingTracked.add("remote:" + rel);
                }
            }
            log("trackedSamples=" + trackedSamples.size() + " excluded=" + excluded.size());
            log("tracked missing=" + missingTracked);
            assertTrue(missingTracked.isEmpty(), "核心/保留样本不得漏传: " + missingTracked);

            List<String> leaked = new ArrayList<>();
            List<String> notIgnored = new ArrayList<>();
            for (String rel : excluded.keySet()) {
                if (trackedSet.contains(rel) || treeSet.contains(rel)) {
                    leaked.add(rel);
                }
                if (git(b, "check-ignore", "-q", rel).exitCode() != 0) {
                    notIgnored.add(rel);
                }
            }
            for (String rel : List.of("session.lock", "level.dat_old", voxyReal, "voxy/other-cache.bin")) {
                if (trackedSet.contains(rel) || treeSet.contains(rel)) {
                    leaked.add(rel);
                }
                if (git(b, "check-ignore", "-q", rel).exitCode() != 0) {
                    notIgnored.add(rel);
                }
            }
            log("excluded leaked into git=" + leaked + " notIgnored=" + notIgnored);
            assertTrue(leaked.isEmpty(), "排除项不得进入 index/远端树: " + leaked);
            assertTrue(notIgnored.isEmpty(), "排除项应被 git 忽略: " + notIgnored);
            assertFalse(treeSet.stream().anyMatch(x -> x.startsWith(".git/")), "远端树不得含 .git 内部文件");
            assertTrue(treeSet.contains(".gitignore"), ".gitignore 受管块应被提交");
            String gitignore = readText(b.resolve(".gitignore"));
            log(".gitignore:\n" + gitignore);
            assertTrue(gitignore.contains("# >>> SaveSync managed >>>"), ".gitignore 应含受管标记块起始");
            assertTrue(gitignore.contains("# <<< SaveSync managed <<<"), ".gitignore 应含受管标记块结束");
            for (String rule : List.of("voxy/", "session.lock", "logs/", "crash-reports/", "*.tmp", "*.log", "*.bak", "level.dat_old")) {
                assertTrue(gitignore.contains(rule), ".gitignore 受管块应含规则: " + rule);
            }
            String exclude = readText(b.resolve(".git/info/exclude"));
            assertTrue(exclude.contains("# >>> SaveSync managed >>>"), ".git/info/exclude 应同步受管块");
            assertTrue(Files.exists(b.resolve(voxyReal)), "被排除的 voxy 原文件应保留在工作区");
            assertTrue(Files.exists(b.resolve("logs/latest.log")), "被排除的日志应保留在工作区");
            assertClean(b);

            BlobStats stats = blobStats(fc.bare(), "refs/heads/main");
            log("remote blob stats: blobs=" + stats.blobs + " max=" + stats.maxSize + " path=" + stats.maxPath);
            assertTrue(stats.maxSize < 2_000_000, "voxy 大文件未上传，远端最大 blob 应 <2MB，实际 " + stats.maxSize);

            // ---- D-03: 只改排除文件 → 工作区 tree 不变、不产生提交/push ----
            int pushCountBefore = readPushLog(fc.pushLog()).size();
            appendText(b.resolve("logs/latest.log"), "more log lines\n");
            writeText(b.resolve("logs/new.log"), "new log\n");
            writeText(b.resolve("new.tmp"), "new tmp\n");
            writeText(b.resolve("crash-reports/new-crash.txt"), "new crash\n");
            appendText(b.resolve("session.lock"), "lock-bytes");
            writeText(b.resolve("voxy/new-cache.bin"), "new voxy cache\n");
            PushResult ignored = svc.autoPush();
            log("autoPush after excluded changes: success=" + ignored.success + " noChanges=" + ignored.noChanges
                    + " commits=" + ignored.commitsCreated + " pending=" + ignored.pendingRemaining + " msg=" + ignored.message);
            assertTrue(ignored.success, "仅排除文件变化时 autoPush 应成功: " + ignored.message);
            assertTrue(ignored.noChanges, "仅排除文件变化应判定 noChanges（不应产生新提交）");
            assertEquals(0, ignored.commitsCreated);
            assertEquals(pushCountBefore, readPushLog(fc.pushLog()).size(), "仅排除文件变化不得 push");
            assertEquals(remote1, remoteHead(fc.bare(), "main"));
            assertEquals(remote1, head(b));
            assertClean(b);
            assertTrue(Files.exists(b.resolve("logs/new.log")), "排除文件本身应留在磁盘");

            // ---- D-04: 修改核心已跟踪文件 → 检测为 dirty 并提交推送 ----
            appendText(b.resolve("level.dat"), "core-change\n");
            appendText(b.resolve("region/中文区域.mca"), "chinese-mca-change\n");
            PushResult core = svc.autoPush();
            log("autoPush after core changes: success=" + core.success + " commits=" + core.commitsCreated + " pending="
                    + core.pendingRemaining + " error=" + core.errorCode);
            assertTrue(core.success, "核心文件变化应成功提交推送: " + core.message);
            assertFalse(core.noChanges, "核心文件变化不应 noChanges");
            assertTrue(core.commitsCreated >= 1);
            String remote2 = remoteHead(fc.bare(), "main");
            assertEquals(remote2, head(b));
            assertNotEquals(remote1, remote2);
            assertEquals("base-level\ncore-change\n", gitOk(fc.bare(), "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
            assertEquals("synthetic chinese-named region data\nchinese-mca-change\n",
                    gitOk(fc.bare(), "show", "refs/heads/main:region/中文区域.mca").stripTrailing() + "\n");
            List<String[]> pushes = readPushLog(fc.pushLog());
            assertEquals(pushCountBefore + core.commitsCreated, pushes.size());
            assertPushChain(pushes, remote1, remote2, "D-04 core update", pushCountBefore);
            assertClean(b);
            assertTrue(stashList(b).isEmpty());

            svc.close();
            log("D-01~04 PASS: remote1=" + remote1 + " remote2=" + remote2);
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    @Test
    @DisplayName("D-05 历史误跟踪（logs/voxy/session.lock/level.dat_old）：init 安全 untrack 保留工作区；autoPush 从远端树移除")
    void d05_pretrackedExcludedPathsAreUntrackedSafely() {
        requireTestRoot();
        RepoCase fc = createRepoCase("exclude", "d05-pretracked",
                Map.of("level.dat", "legacy-level\n", "region/r.0.0.mca", "legacy-region\n"));
        try {
            Path b = fc.b();
            // 模拟历史/其他工具强制跟踪受管排除文件
            writeText(b.resolve("logs/legacy.log"), "LEGACY-LOG-CONTENT\n");
            writeText(b.resolve("voxy/legacy-cache.bin"), "LEGACY-VOXY-CACHE\n");
            writeText(b.resolve("session.lock"), "legacy-lock-bytes");
            writeText(b.resolve("level.dat_old"), "legacy-old-level\n");
            gitOk(b, "add", "-f", "logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old");
            String legacyCommit = commitAll(b, "legacy: force-tracked excluded files");
            pushBranch(b, fc.bare(), "main");
            clearFile(fc.pushLog());
            assertEquals(legacyCommit, remoteHead(fc.bare(), "main"));
            List<String> legacyTracked = trackedInIndex(b);
            for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
                assertTrue(legacyTracked.contains(rel), "夹具自检：历史提交应已跟踪 " + rel);
            }
            log("legacy commit=" + legacyCommit + " tracked(excluded)=" + legacyTracked);

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            InitResult init = svc.initManagedSave();
            log("init on existing HEAD: success=" + init.success + " alreadyInitialized=" + init.alreadyInitialized
                    + " commitsCreated=" + init.commitsCreated + " commitsPushed=" + init.commitsPushed
                    + " pendingRemaining=" + init.pendingRemaining + " error=" + init.errorCode + " msg=" + init.message
                    + " warnings=" + init.warnings);
            assertTrue(init.success, "已有 HEAD 的 init 应成功: " + init.message);
            assertEquals(SyncErrorCode.NONE, init.errorCode);
            assertTrue(init.alreadyInitialized, "已有 HEAD 应报告 alreadyInitialized=true");
            assertEquals(0, init.commitsCreated, "init 对已有 HEAD 不应自动 commit");
            assertEquals(0, init.commitsPushed, "init 对已有 HEAD 不应自动 push");
            assertEquals(legacyCommit, head(b), "init 对已有 HEAD 不应创建提交");
            assertEquals(legacyCommit, remoteHead(fc.bare(), "main"), "init 不应推送");
            assertTrue(readPushLog(fc.pushLog()).isEmpty(), "init 不应 push");

            // 安全 untrack：从 index 移除，但工作区文件与字节保留
            List<String> afterInit = trackedInIndex(b);
            log("after init tracked=" + afterInit);
            for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
                assertFalse(afterInit.contains(rel), "init 后 index 不得再跟踪 " + rel);
                assertTrue(Files.isRegularFile(b.resolve(rel)), "untrack 必须保留工作区文件: " + rel);
            }
            assertEquals("LEGACY-LOG-CONTENT\n", readText(b.resolve("logs/legacy.log")), "日志内容必须保留");
            assertEquals("LEGACY-VOXY-CACHE\n", readText(b.resolve("voxy/legacy-cache.bin")), "voxy 缓存内容必须保留");
            assertEquals("legacy-lock-bytes", readText(b.resolve("session.lock")), "session.lock 内容必须保留");
            assertEquals("legacy-old-level\n", readText(b.resolve("level.dat_old")), "level.dat_old 内容必须保留");
            assertTrue(readText(b.resolve(".gitignore")).contains("# >>> SaveSync managed >>>"));
            assertTrue(readText(b.resolve(".git/info/exclude")).contains("# >>> SaveSync managed >>>"));
            assertTrue(git(b, "status", "--porcelain").output().matches("(?s).*D .*logs/legacy\\.log.*"),
                    "index 删除应体现为待提交删除（工作区仍在）");

            // autoPush：提交 untrack 清理 + .gitignore；远端最新树不再含排除路径；工作区文件仍在
            PushResult push = svc.autoPush();
            log("autoPush after init: success=" + push.success + " commits=" + push.commitsCreated + " batches=" + push.batchesPushed
                    + " pending=" + push.pendingRemaining + " error=" + push.errorCode + " warnings=" + push.warnings + " msg=" + push.message);
            assertTrue(push.success, "autoPush 清理提交应成功: " + push.message);
            assertEquals(0, push.pendingRemaining);
            String remoteAfter = remoteHead(fc.bare(), "main");
            assertEquals(remoteAfter, head(b), "远端应到清理提交");
            assertNotEquals(legacyCommit, remoteAfter);
            assertAncestor(b, legacyCommit, remoteAfter, "清理提交必须 fast-forward 历史");
            List<String> tree = treePaths(fc.bare(), "refs/heads/main");
            log("remote tree after cleanup: " + tree);
            for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
                assertFalse(tree.contains(rel), "清理后远端树不得再含 " + rel);
                assertFalse(trackedInIndex(b).contains(rel), "清理后 index 不得再含 " + rel);
                assertTrue(Files.isRegularFile(b.resolve(rel)), "清理后工作区文件仍应保留: " + rel);
            }
            assertTrue(tree.contains(".gitignore"), "远端树应新增 .gitignore");
            assertTrue(tree.contains("level.dat") && tree.contains("region/r.0.0.mca"), "核心文件仍应保留");
            assertClean(b);
            for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
                assertTrue(git(b, "check-ignore", "-q", rel).exitCode() == 0, "清理后应被忽略: " + rel);
            }
            List<String[]> pushes = readPushLog(fc.pushLog());
            assertPushChain(pushes, legacyCommit, remoteAfter, "D-05 cleanup push", 0);

            PushResult again = svc.autoPush();
            log("second autoPush: success=" + again.success + " noChanges=" + again.noChanges + " commits=" + again.commitsCreated);
            assertTrue(again.success);
            assertTrue(again.noChanges, "清理后再次 autoPush 应 noChanges");
            assertEquals(0, again.commitsCreated);
            assertEquals(remoteAfter, remoteHead(fc.bare(), "main"));

            svc.close();
            log("D-05 PASS: legacy=" + legacyCommit + " cleaned=" + remoteAfter);
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static String pickUnder(String subdir, String suffix, long min, long max) {
        Path dir = SAVE_COPY.resolve(subdir);
        if (!Files.isDirectory(dir)) {
            return null;
        }
        Path p = pickFile(dir, suffix, min, max);
        return p == null ? null : SAVE_COPY.relativize(p).toString().replace('\\', '/');
    }

    private record BlobStats(int blobs, long maxSize, String maxSha, String maxPath) {
    }

    /** 与 Chunking 测试相同语义的独立 blob 枚举（避免跨测试类共享实现细节）。 */
    private static BlobStats blobStats(Path repo, String ref) {
        String out = gitOk(repo, "rev-list", "--objects", ref);
        Map<String, String> shaToPath = new LinkedHashMap<>();
        StringBuilder stdin = new StringBuilder();
        for (String line : out.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            int sp = t.indexOf(' ');
            String sha = sp < 0 ? t : t.substring(0, sp);
            shaToPath.put(sha, sp < 0 ? "" : t.substring(sp + 1));
            stdin.append(sha).append('\n');
        }
        Result r = exec(repo, List.of("git", "cat-file", "--batch-check=%(objectname) %(objecttype) %(objectsize)"),
                null, stdin.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), 120);
        if (r.exitCode() != 0) {
            throw new AssertionError("cat-file 失败: " + r.output());
        }
        int blobs = 0;
        long max = -1;
        String maxSha = null;
        for (String line : r.output().split("\\R")) {
            String[] f = line.trim().split("\\s+");
            if (f.length == 3 && "blob".equals(f[1])) {
                blobs++;
                long size = Long.parseLong(f[2]);
                if (size > max) {
                    max = size;
                    maxSha = f[0];
                }
            }
        }
        return new BlobStats(blobs, max, maxSha, shaToPath.get(maxSha));
    }

    /** 校验 push 记录从 base 开始连续 ff；只检查从 offset 起的记录。 */
    private static void assertPushChain(List<String[]> pushes, String base, String finalHead, String what, int offset) {
        assertTrue(pushes.size() > offset, what + ": 应有新的 push 记录");
        String expectedOld = base;
        for (int i = offset; i < pushes.size(); i++) {
            String[] p = pushes.get(i);
            assertEquals(3, p.length);
            assertEquals("refs/heads/main", p[2]);
            assertEquals(expectedOld, p[0], what + " push[" + i + "] 的 old 应等于上次 new（连续 fast-forward）");
            expectedOld = p[1];
            log(what + " push[" + (i + 1) + "]: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8));
        }
        assertEquals(finalHead, expectedOld, what + " 最后 new 应为最终 HEAD");
    }
}
