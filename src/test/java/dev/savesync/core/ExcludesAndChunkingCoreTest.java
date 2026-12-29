package dev.savesync.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.savesync.core.CoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 受管排除 + 真实 64.62MiB 大文件分片/还原 + 历史误跟踪 untrack 清理的核心回归测试。
 *
 * <p>大文件只用一份：从只读存档副本复制真实 000323.sst（67,762,129 B，SHA-256 5d1a…）到
 * 本用例独立目录；用例结束 {@link #cleanup()} 删除整个目录回收 E 盘空间。分片测试峰值约
 * 原始 64.6MiB + 分片对象 64.6MiB + 还原 64.6MiB。</p>
 */
class ExcludesAndChunkingCoreTest {

    private Path caseDir;

    @AfterEach
    void cleanup() {
        deleteTree(caseDir);
        caseDir = null;
    }

    private Fixture fixture(String name) {
        Fixture f = CoreTestSupport.fixture(name);
        this.caseDir = f.caseDir();
        return f;
    }

    private static void requireBigFixture() {
        // 真实 64.62 MiB sst 只存在于作者机器的只读存档副本（E 盘）；CI/其他机器上优雅跳过，
        // 不把"缺少本地大文件夹具"误报为产品失败（合成大文件分片由验收 C 组覆盖）。
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(REAL_SAVE.resolve(VOXY_SST_REL)),
                "缺少只读真实大文件夹具（仅作者机器 E 盘提供），跳过: " + REAL_SAVE.resolve(VOXY_SST_REL));
    }

    /** 独立审计：ref 可达对象中最大的 blob 字节数，以及远端树是否含某路径。 */
    private static long maxBlobSize(Path bare, String ref) {
        String out = gitOk(bare, "rev-list", "--objects", ref);
        long max = -1;
        for (String line : out.split("\\R")) {
            String t = line.strip();
            if (t.isEmpty()) {
                continue;
            }
            int sp = t.indexOf(' ');
            String sha = sp < 0 ? t : t.substring(0, sp);
            if (!"blob".equals(gitOk(bare, "cat-file", "-t", sha))) {
                continue;
            }
            long size = Long.parseLong(gitOk(bare, "cat-file", "-s", sha));
            if (size > max) {
                max = size;
            }
        }
        return max;
    }

    @Test
    void realBigSst_nonExcludedPath_chunkedFourPieces_originalUntracked_restoredByteIdentical() throws IOException {
        requireBigFixture();
        Fixture f = fixture("bigdata");
        SyncConfig cfg = config(f.b(), f.bare()).build();
        SyncService svc = new SyncService(cfg);
        Path b = f.b();
        Path raw = b.resolve("bigdata/000323.sst");
        Files.createDirectories(raw.getParent());
        Files.copy(REAL_SAVE.resolve(VOXY_SST_REL), raw);
        assertEquals(BIG_SST_SIZE, Files.size(raw), "真实 sst 应为 67,762,129 B（64.62 MiB）");
        assertEquals(BIG_SST_SHA, sha256(raw), "夹具自检：SHA-256 应为 5d1a…");

        PushResult p = svc.autoPush();
        assertTrue(p.success, "含大文件分片的 autoPush 应成功: " + p.message);
        assertEquals(SyncErrorCode.NONE, p.errorCode);
        assertEquals(0, p.pendingRemaining);
        assertTrue(p.commitsCreated >= 1, "应创建提交（含 .sync-chunks 清单/对象）");
        String head = head(b);
        assertEquals(head, remoteHead(f.bare(), "main"));

        // manifest 结构：id = sha256(relPath UTF-8) 前 16 位；4 片；大小/SHA/分片大小精确。
        GitClient git = new GitClient(cfg);
        ManagedExcludes ex = new ManagedExcludes(b, git, cfg.extraExcludeRules);
        LargeFileChunker chunker = new LargeFileChunker(cfg, git, ex);
        String id = chunker.manifestId("bigdata/000323.sst");
        assertTrue(Files.isRegularFile(b.resolve(".sync-chunks/manifests/" + id + ".json")), "应写 manifest <id>.json");
        List<Path> manifestFiles;
        try (var s = Files.list(b.resolve(".sync-chunks/manifests"))) {
            manifestFiles = s.toList();
        }
        assertEquals(1, manifestFiles.size(), "应只有 1 个 manifest（非排除路径大文件）");
        Map<String, LargeFileChunker.Manifest> manifests = chunker.loadManifests();
        assertEquals(1, manifests.size());
        // loadManifests() 的 key 是 original_path（manifestPaths() 也用它做排除集合）；id 字段才是路径哈希短 id。
        LargeFileChunker.Manifest m = manifests.get("bigdata/000323.sst");
        assertNotNull(m, "manifest 应按 original_path 可加载: " + manifests.keySet());
        assertEquals(id, m.id, "manifest.id 应等于 sha256(original_path) 前 16 位");
        assertEquals(LargeFileChunker.MANIFEST_VERSION, m.version);
        assertEquals("bigdata/000323.sst", m.originalPath);
        assertEquals(BIG_SST_SIZE, m.size);
        assertEquals(BIG_SST_SHA, m.sha256);
        assertEquals(20L * 1024 * 1024, m.chunkSize);
        assertEquals(4, m.chunks.size(), "67,762,129 B 按 20MiB 应分 4 片（20+20+20+4.62 MiB）");
        long expectedLast = BIG_SST_SIZE - 3L * 20 * 1024 * 1024;
        for (int i = 0; i < m.chunks.size(); i++) {
            Path obj = b.resolve(".sync-chunks/objects/" + m.chunks.get(i));
            assertTrue(Files.isRegularFile(obj), "分片对象应存在: " + m.chunks.get(i));
            long expected = i < 3 ? 20L * 1024 * 1024 : expectedLast;
            assertEquals(expected, Files.size(obj), "分片 " + i + " 字节数");
            assertTrue(Files.size(obj) <= 20L * 1024 * 1024, "最大 blob 不得超过 20 MiB");
        }
        String manifestJson = read(b.resolve(".sync-chunks/manifests/" + id + ".json"));
        assertTrue(manifestJson.contains("\"version\"") && manifestJson.contains("\"original_path\"")
                && manifestJson.contains("bigdata/000323.sst") && manifestJson.contains(BIG_SST_SHA)
                && manifestJson.contains("\"chunks\"") && manifestJson.contains("\"chunk_size\""),
                "manifest JSON 字段应完整: " + manifestJson);

        // 原始大文件未被跟踪/未进远端树；原文件保留在工作区；.sync-chunks 被跟踪（否定规则保护）。
        List<String> tracked = trackedFiles(b);
        assertFalse(tracked.contains("bigdata/000323.sst"), "原始大文件不得被 git 跟踪");
        assertTrue(tracked.contains(".sync-chunks/manifests/" + id + ".json"), "manifest 应被跟踪");
        for (String chunk : m.chunks) {
            assertTrue(tracked.contains(".sync-chunks/objects/" + chunk), "分片对象应被跟踪: " + chunk);
        }
        assertTrue(tracked.contains(".gitignore"), "受管 .gitignore 应被跟踪");
        assertEquals(0, git(b, "check-ignore", "-q", "bigdata/000323.sst").exitCode(), "原文件应被 info/exclude 忽略");
        assertEquals(1, git(b, "check-ignore", "-q", ".sync-chunks/manifests/" + id + ".json").exitCode(),
                ".sync-chunks 不得被忽略（保护规则）");
        assertTrue(Files.exists(raw), "原大文件应保留在工作区供游戏读取");
        assertEquals(BIG_SST_SIZE, Files.size(raw));

        List<String> remoteTree = treePaths(f.bare(), "refs/heads/main");
        assertFalse(remoteTree.contains("bigdata/000323.sst"), "远端树不得含原始大文件路径");
        assertTrue(remoteTree.contains(".sync-chunks/manifests/" + id + ".json"));
        long maxBlob = maxBlobSize(f.bare(), "refs/heads/main");
        assertTrue(maxBlob <= 20L * 1024 * 1024, "远端最大 blob 必须 <= 20 MiB，实际 " + maxBlob);
        assertEquals(20L * 1024 * 1024, maxBlob, "应存在 20 MiB 的分片 blob（且无更大对象）");
        assertEquals("", git(b, "status", "--porcelain=v1", "--untracked-files=all").output().strip(),
                "autoPush 后工作区应干净");

        // 删除原文件 → startSync 必须从 manifest 分片还原，逐块 SHA/整文件大小/SHA 校验，字节一致。
        Files.delete(raw);
        assertFalse(Files.exists(raw));
        SyncResult restored = svc.startSync(SyncOptions.DEFAULT);
        assertTrue(restored.enterWorldAllowed, "还原后应允许进入: " + restored.message);
        assertEquals(SyncOutcome.NO_OP, restored.outcome, "还原后已是最新且干净 → NO_OP: " + restored.message);
        assertEquals(SyncErrorCode.NONE, restored.errorCode);
        assertTrue(Files.isRegularFile(raw), "startSync 应还原缺失的大文件");
        assertEquals(BIG_SST_SIZE, Files.size(raw), "还原文件大小应一致");
        assertEquals(BIG_SST_SHA, sha256(raw), "还原文件 SHA-256 应与源文件一致");
        String[] leftovers;
        try (var s = Files.list(raw.getParent())) {
            leftovers = s.map(x -> x.getFileName().toString()).filter(n -> n.contains("sync-restore")).toArray(String[]::new);
        }
        assertEquals(0, leftovers.length, "还原后不得残留临时文件: " + List.of(leftovers));
        assertEquals("", git(b, "status", "--porcelain=v1", "--untracked-files=all").output().strip(),
                "还原后工作区应干净");
        SyncStatus st = svc.status();
        assertEquals(SyncState.UP_TO_DATE_CLEAN, st.state);
        assertTrue(st.largeDirty.isEmpty());
        svc.close();
    }

    @Test
    void voxyLargeSst_neverChunkedManifestExcludedOrTracked_worktreeIntact() throws IOException {
        requireBigFixture();
        Fixture f = fixture("voxy-large");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        Path b = f.b();
        Path raw = b.resolve(VOXY_SST_REL);
        Files.createDirectories(raw.getParent());
        Files.copy(REAL_SAVE.resolve(VOXY_SST_REL), raw);
        // 另做一个核心文件变化，确认 autoPush 正常提交核心内容且不夹带 voxy。
        write(b.resolve("region/r.0.0.mca"), "base-region\nCORE-CHANGE\n");

        PushResult p = svc.autoPush();
        assertTrue(p.success, "voxy 大文件场景 autoPush 应成功: " + p.message);
        assertEquals(SyncErrorCode.NONE, p.errorCode);
        assertEquals(0, p.pendingRemaining);
        assertTrue(p.commitsCreated >= 1, "核心文件变化应产生提交");
        String head = head(b);
        assertEquals(head, remoteHead(f.bare(), "main"));

        // voxy 大文件：不切块、不写 objects、不写 manifest、不写 exclude、不进 index/远端树/远端 blob。
        List<String> tracked = trackedFiles(b);
        assertTrue(tracked.stream().noneMatch(t -> t.startsWith("voxy/")), "git index 不得含任何 voxy 路径: " + tracked);
        assertEquals(0, git(b, "check-ignore", "-q", VOXY_SST_REL).exitCode(), "voxy 应被受管规则忽略");
        assertTrue(Files.exists(raw), "voxy 原文件必须原样保留");
        assertEquals(BIG_SST_SIZE, Files.size(raw));
        assertEquals(BIG_SST_SHA, sha256(raw), "voxy 大文件内容不得被修改/覆盖");
        Path chunks = b.resolve(".sync-chunks");
        if (Files.exists(chunks)) {
            try (var s = Files.walk(chunks)) {
                List<Path> files = s.filter(Files::isRegularFile).toList();
                assertTrue(files.isEmpty(), "voxy 大文件不得产生任何 .sync-chunks 文件: " + files);
            }
        }
        GitClient git = new GitClient(config(b, f.bare()).build());
        ManagedExcludes ex = new ManagedExcludes(b, git, List.of());
        LargeFileChunker chunker = new LargeFileChunker(config(b, f.bare()).build(), git, ex);
        assertTrue(chunker.loadManifests().isEmpty(), "不得有任何 manifest（尤其 voxy）");
        assertTrue(chunker.findDirtyLargeFiles().isEmpty(), "无 manifest 时不应有 largeDirty");
        List<String> remoteTree = treePaths(f.bare(), "refs/heads/main");
        assertTrue(remoteTree.stream().noneMatch(t -> t.startsWith("voxy/")), "远端树不得含 voxy 路径: " + remoteTree);
        assertTrue(remoteTree.contains("region/r.0.0.mca"), "核心文件应上传");
        assertTrue(remoteTree.contains(".gitignore"), "受管 .gitignore 应上传");
        long maxBlob = maxBlobSize(f.bare(), "refs/heads/main");
        assertTrue(maxBlob < 1_000_000, "voxy 大文件未上传 → 远端最大 blob 应远小于 1 MiB，实际 " + maxBlob);
        assertEquals("base-region\nCORE-CHANGE\n", gitRaw(f.bare(), "show", "refs/heads/main:region/r.0.0.mca"));
        assertEquals("", git(b, "status", "--porcelain=v1", "--untracked-files=all").output().strip(),
                "autoPush 后工作区应干净（voxy 变化不产生 dirty）");
        SyncStatus st = svc.status();
        assertEquals(SyncState.UP_TO_DATE_CLEAN, st.state, "voxy 大文件存在时仍应 clean: " + st.message);
        assertFalse(st.dirty);
        assertTrue(st.largeDirty.isEmpty());

        // 再次 autoPush：voxy 变化不影响树 → noChanges。
        append(b.resolve(VOXY_SST_REL), "tail");
        PushResult again = svc.autoPush();
        assertTrue(again.success);
        assertTrue(again.noChanges, "仅 voxy 变化不应产生新提交: " + again.message);
        assertEquals(0, again.commitsCreated);
        assertEquals(head, head(b), "voxy 变化不应改变 HEAD");
        Path objectsDir = chunks.resolve("objects");
        if (Files.exists(objectsDir)) {
            try (var s = Files.list(objectsDir)) {
                assertTrue(s.findAny().isEmpty(), "voxy 大文件始终不得产生分片对象");
            }
        }
        svc.close();
    }

    @Test
    void pretrackedExcludedFiles_areUntrackedSafely_removedFromRemoteTree_worktreeKept_thenNoChanges() {
        Fixture f = fixture("tracked-excluded");
        Path b = f.b();
        SyncConfig cfg = config(b, f.bare()).build();
        GitClient git = new GitClient(cfg);
        ManagedExcludes ex = new ManagedExcludes(b, git, List.of());
        // 关键回归条件：HEAD 里已经提交了受管 .gitignore（与 ensureGitignoreRules 生成内容一致）。
        // 这样 cleanup 不靠 .gitignore 变化，只靠“剔除受管排除路径后的应提交树”与 HEAD 树的差异来发现删除。
        assertTrue(ex.ensureGitignoreRules(), "应写入 .gitignore 受管块");

        write(b.resolve("logs/legacy.log"), "LEGACY-LOG-CONTENT\n");
        write(b.resolve("voxy/legacy-cache.bin"), "LEGACY-VOXY-CACHE\n");
        write(b.resolve("session.lock"), "legacy-lock-bytes");
        write(b.resolve("level.dat_old"), "legacy-old-level\n");
        gitOk(b, "add", "-f", ".gitignore", "logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old");
        String legacy = commitAll(b, "legacy: force-tracked excluded files with managed gitignore");
        // 用 origin（而非裸路径）推送：同时更新 origin/main 跟踪引用，使后续 init 的 pending 统计为 0。
        gitOk(b, "push", "-q", "origin", "HEAD:refs/heads/main");
        try {
            Files.deleteIfExists(f.bare().resolve("push-log.txt"));
        } catch (IOException ignored) {
            // 忽略。
        }
        assertEquals(legacy, remoteHead(f.bare(), "main"));
        List<String> legacyTracked = trackedFiles(b);
        for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
            assertTrue(legacyTracked.contains(rel), "夹具自检：历史提交应已跟踪 " + rel);
        }

        SyncService svc = new SyncService(cfg);
        InitResult init = svc.initManagedSave();
        assertTrue(init.success, "已有 HEAD 的 init 应成功: " + init.message);
        assertEquals(SyncErrorCode.NONE, init.errorCode);
        assertTrue(init.alreadyInitialized);
        assertEquals(0, init.commitsCreated, "init 对已有 HEAD 不应自动 commit");
        assertEquals(0, init.commitsPushed, "init 对已有 HEAD 不应自动 push");
        assertEquals(legacy, head(b), "init 不应创建提交");
        assertEquals(legacy, remoteHead(f.bare(), "main"));
        assertTrue(readPushLog(f.bare()).isEmpty(), "init 不应 push");
        assertTrue(init.pendingRemaining == 0, "legacy 已推送，pending 应为 0，实际 " + init.pendingRemaining);

        // 安全 untrack：index 移除，工作区文件/字节保留。
        List<String> afterInit = trackedFiles(b);
        for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
            assertFalse(afterInit.contains(rel), "init 后 index 不得再跟踪 " + rel);
            assertTrue(Files.isRegularFile(b.resolve(rel)), "untrack 必须保留工作区文件: " + rel);
        }
        assertEquals("LEGACY-LOG-CONTENT\n", read(b.resolve("logs/legacy.log")));
        assertEquals("LEGACY-VOXY-CACHE\n", read(b.resolve("voxy/legacy-cache.bin")));
        assertEquals("legacy-lock-bytes", read(b.resolve("session.lock")));
        assertEquals("legacy-old-level\n", read(b.resolve("level.dat_old")));
        assertTrue(read(b.resolve(".gitignore")).contains(ManagedExcludes.MARKER_BEGIN));
        assertTrue(read(b.resolve(".git/info/exclude")).contains(ManagedExcludes.MARKER_BEGIN));
        assertTrue(git(b, "status", "--porcelain").output().matches("(?s).*D .*logs/legacy\\.log.*"),
                "index 删除应体现为待提交删除（工作区仍在）");

        // autoPush：提交 untrack 清理；历史误跟踪路径的删除已被 staged，不能被 git add 的 ignored 报错卡住。
        PushResult p = svc.autoPush();
        assertTrue(p.success, "autoPush 清理提交应成功（历史误跟踪路径" + " untrack 回归）: " + p.message);
        assertEquals(SyncErrorCode.NONE, p.errorCode);
        assertEquals(0, p.pendingRemaining);
        assertTrue(p.commitsCreated >= 1, "应创建清理提交");
        String remoteAfter = remoteHead(f.bare(), "main");
        assertEquals(remoteAfter, head(b), "远端应到清理提交");
        assertNotEquals(legacy, remoteAfter);
        assertEquals(legacy, gitOk(b, "rev-parse", "HEAD^"), "清理提交应为 legacy 的直接子提交（fast-forward）");

        List<String> tree = treePaths(f.bare(), "refs/heads/main");
        List<String> trackedAfter = trackedFiles(b);
        for (String rel : List.of("logs/legacy.log", "voxy/legacy-cache.bin", "session.lock", "level.dat_old")) {
            assertFalse(tree.contains(rel), "清理后远端树不得再含 " + rel + "；tree=" + tree);
            assertFalse(trackedAfter.contains(rel), "清理后 index 不得再含 " + rel);
            assertTrue(Files.isRegularFile(b.resolve(rel)), "清理后工作区文件仍应保留: " + rel);
            assertEquals(0, git(b, "check-ignore", "-q", rel).exitCode(), "清理后应被忽略: " + rel);
        }
        assertTrue(tree.contains(".gitignore"));
        assertTrue(tree.contains("level.dat") && tree.contains("region/r.0.0.mca"), "核心文件仍应保留");
        assertEquals("LEGACY-LOG-CONTENT\n", read(b.resolve("logs/legacy.log")));
        assertEquals("LEGACY-VOXY-CACHE\n", read(b.resolve("voxy/legacy-cache.bin")));
        assertEquals("", git(b, "status", "--porcelain=v1", "--untracked-files=all").output().strip(),
                "清理提交后工作区应干净");
        List<String[]> pushes = readPushLog(f.bare());
        assertEquals(1, pushes.size(), "清理提交应 push 一次");
        assertEquals(legacy, pushes.get(0)[0]);
        assertEquals(remoteAfter, pushes.get(0)[1]);
        assertEquals("refs/heads/main", pushes.get(0)[2]);

        // 后续不再 dirty：第二次 autoPush noChanges。
        PushResult again = svc.autoPush();
        assertTrue(again.success, "清理后再次 autoPush 应成功: " + again.message);
        assertTrue(again.noChanges, "清理后再次 autoPush 应 noChanges，实际 commits=" + again.commitsCreated
                + " msg=" + again.message);
        assertEquals(0, again.commitsCreated);
        assertEquals(remoteAfter, remoteHead(f.bare(), "main"));
        assertEquals(remoteAfter, head(b));
        svc.close();
    }
}
