package dev.savesync.acceptance;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncConfig;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOptions;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncService;
import dev.savesync.core.SyncState;
import dev.savesync.core.SyncStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * C 组：大文件分片独立验收（真实 64.62 MiB sst；prompt §4.5 / CONTRACT §5.1；lead 2026-12-29 修订口径）。
 *
 * <p><b>口径修订</b>：voxy/ 默认整体排除（不分片、不进 .sync-chunks）；因此：</p>
 * <ul>
 *   <li>C-01：把真实 sst 放在 {@code voxy/...} → 必须完全不上传（无 manifest/无 chunk/不被跟踪）；</li>
 *   <li>C-02+：把同一份 sst 放到非排除路径 {@code bigdata/000323.sst} → 验证 4 片、≤20 MiB blob、exclude、还原、更新、损坏注入。</li>
 * </ul>
 *
 * <p>文件字节与 SHA-256 由测试独立计算（MessageDigest / 独立解析 manifest / git CLI），不采信 core 自报。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("C. 大文件分片：voxy 排除 / 4 片 / ≤20MiB / 还原 / 更新 / 损坏")
class ChunkingAcceptanceTest extends AcceptanceTestBase {

    private static final long MI20 = 20L * 1024 * 1024;
    private static final long LAST_CHUNK = SST_SIZE - 3 * MI20; // 4,847,569

    // ------------------------------------------------------------------
    // C-01: voxy 大文件完全不上传
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-01 voxy 内真实 64.62MiB sst：不进 HEAD、不进 .sync-chunks、不重建分片、不被跟踪")
    void c01_voxyLargeSstNeverUploaded() throws Exception {
        requireRealData();
        RepoCase fc = createRepoCase("chunk", "c01-voxy", baseSaveFiles());
        try {
            Path raw = fc.b().resolve(VoxySstRel);
            copyFile(SAVE_COPY.resolve(VoxySstRel), raw);
            writeText(fc.b().resolve("voxy/other-cache.bin"), "small voxy cache\n");
            assertEquals(SST_SIZE, Files.size(raw));
            assertEquals(SST_SHA256, sha256(raw));

            SyncService svc = new SyncService(localConfigBuilder(fc.b(), fc.bare()).build());
            PushResult p = svc.autoPush();
            log("autoPush(voxy ignored): success=" + p.success + " commits=" + p.commitsCreated + " batches=" + p.batchesPushed
                    + " pending=" + p.pendingRemaining + " error=" + p.errorCode + " msg=" + p.message);
            assertTrue(p.success, "autoPush 应成功（仅提交 .gitignore）: " + p.message);
            assertEquals(SyncErrorCode.NONE, p.errorCode);
            assertEquals(0, p.pendingRemaining);
            assertTrue(p.commitsCreated >= 1, ".gitignore 受管块应被提交");

            String remote = remoteHead(fc.bare(), "main");
            assertEquals(head(fc.b()), remote, "远端应等于本地 HEAD");
            List<String> tree = treePaths(fc.bare(), "refs/heads/main");
            List<String> tracked = trackedInIndex(fc.b());
            log("remote tree: " + tree);
            assertFalse(tree.stream().anyMatch(s -> s.startsWith("voxy/")), "远端树不得含任何 voxy 路径");
            assertFalse(tree.stream().anyMatch(s -> s.startsWith(".sync-chunks/")), "voxy 大文件不得触发任何 .sync-chunks 分片/manifest");
            assertFalse(tree.stream().anyMatch(s -> s.endsWith("000323.sst")), "远端树不得含原始 sst（任何路径）");
            assertFalse(tracked.stream().anyMatch(s -> s.startsWith("voxy/")), "index 不得跟踪 voxy");
            assertFalse(tracked.stream().anyMatch(s -> s.startsWith(".sync-chunks/")), "index 不得含 .sync-chunks（未分片）");
            assertTrue(Files.exists(raw), "本地 voxy 缓存文件必须保留在工作区（游戏可用）");
            assertEquals(SST_SHA256, sha256(raw), "本地 voxy 文件内容不得被修改");
            assertEquals("small voxy cache\n", readText(fc.b().resolve("voxy/other-cache.bin")));

            String ignore = readText(fc.b().resolve(".gitignore"));
            assertTrue(ignore.contains("voxy/"), ".gitignore 受管块应含 voxy/");
            String exclude = readText(fc.b().resolve(".git/info/exclude"));
            assertTrue(exclude.contains("voxy/"), ".git/info/exclude 受管块应含 voxy/");
            assertEquals(0, git(fc.b(), "check-ignore", "-q", VoxySstRel).exitCode(), "voxy sst 应被 git 忽略");
            assertEquals(0, git(fc.b(), "check-ignore", "-q", "voxy/other-cache.bin").exitCode(),
                    "voxy 小文件也应被 git 忽略");

            BlobStats stats = blobStats(fc.bare(), "refs/heads/main");
            log("remote blob stats: blobs=" + stats.blobs + " maxBlob=" + stats.maxSize + " maxPath=" + stats.maxPath);
            assertTrue(stats.maxSize < 1024 * 1024, "voxy 大文件不上传后，远端最大 blob 应远小于 1 MiB，实际 " + stats.maxSize);
            assertClean(fc.b());

            PushResult second = svc.autoPush();
            log("second autoPush: success=" + second.success + " noChanges=" + second.noChanges + " commits=" + second.commitsCreated);
            assertTrue(second.success);
            assertTrue(second.noChanges, "voxy 文件变更/存在不应让工作区变脏，二次 autoPush 应 noChanges");
            assertEquals(0, second.commitsCreated);
            assertEquals(remote, remoteHead(fc.bare(), "main"));
            assertEquals(1, readPushLog(fc.pushLog()).size(), "无变化时不得再 push");

            svc.close();
            log("C-01 PASS：voxy 内 64.62MiB sst + 小文件完全未上传、未分片；工作区保留原文件。");
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ------------------------------------------------------------------
    // C-02/C-03/C-04/C-07: 非排除路径的分片、≤20MiB、exclude、还原、损坏注入
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-02~04/07 非排除路径 64.62MiB sst → 4 片(20+20+20+4.62MiB)、最大 blob≤20MiB、exclude、删除后还原 SHA 一致、损坏检测")
    void c02_c04_c07_chunkRestoreAndCorruption() throws Exception {
        requireRealData();
        RepoCase fc = createRepoCase("chunk", "c02-bigdata", baseSaveFiles());
        try {
            Path raw = fc.b().resolve(ChunkSstRel);
            copyFile(SAVE_COPY.resolve(VoxySstRel), raw);
            assertEquals(SST_SIZE, Files.size(raw), "真实 sst 应为 67,762,129 B（64.62 MiB）");
            assertEquals(SST_SHA256, sha256(raw));

            String rel = ChunkSstRel;
            String manifestId = sha256(rel.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
            String manifestRel = ".sync-chunks/manifests/" + manifestId + ".json";

            SyncService svc = new SyncService(localConfigBuilder(fc.b(), fc.bare()).build());
            PushResult p = svc.autoPush();
            log("autoPush: success=" + p.success + " commits=" + p.commitsCreated + " batches=" + p.batchesPushed
                    + " pending=" + p.pendingRemaining + " error=" + p.errorCode + " msg=" + p.message);
            assertTrue(p.success, "autoPush 应成功: " + p.message);
            assertEquals(SyncErrorCode.NONE, p.errorCode);
            assertEquals(0, p.pendingRemaining);
            String remote1 = remoteHead(fc.bare(), "main");
            assertEquals(remote1, head(fc.b()), "远端应等于本地 HEAD");
            String commit1 = remote1;

            // ---- C-01 manifest 校验 ----
            Path manifestFile = fc.b().resolve(manifestRel);
            assertTrue(Files.isRegularFile(manifestFile), "应生成 manifest: " + manifestRel);
            String manifestJson = readText(manifestFile);
            log("manifest " + manifestRel + " = " + manifestJson.replace("\n", " "));
            Manifest m = parseManifest(manifestJson);
            assertEquals(1, m.version, "manifest.version 应为 1");
            assertEquals(manifestId, m.id, "manifest.id 应为 sha256(relPath UTF-8) 前 16 位");
            assertEquals(rel, m.originalPath, "original_path 应为非排除路径 " + rel);
            assertEquals(SST_SIZE, m.size, "manifest.size 应等于 67,762,129");
            assertEquals(SST_SHA256, m.sha256, "manifest.sha256 应等于整文件 SHA-256");
            assertEquals(MI20, m.chunkSize, "chunk_size 应为 20 MiB");
            assertEquals(4, m.chunks.size(), "应切成 4 片");
            long[] expectedSizes = {MI20, MI20, MI20, LAST_CHUNK};
            long total = 0;
            MessageDigest concat = newSha256();
            for (int i = 0; i < 4; i++) {
                String hash = m.chunks.get(i);
                Path obj = fc.b().resolve(".sync-chunks/objects/" + hash);
                assertTrue(Files.isRegularFile(obj), "分片对象必须存在: " + hash);
                long size = Files.size(obj);
                assertEquals(expectedSizes[i], size, "第 " + (i + 1) + " 片大小应为 " + expectedSizes[i]);
                assertEquals(hash, sha256(obj), "分片对象文件名应等于其 SHA-256（内容寻址）");
                assertTrue(size <= MI20, "单片不得超过 20 MiB");
                total += size;
                concat.update(Files.readAllBytes(obj));
            }
            assertEquals(SST_SIZE, total, "分片大小之和应等于整文件大小");
            assertEquals(SST_SHA256, hex(concat.digest()), "按顺序拼接 4 片后的 SHA-256 应等于整文件 SHA-256");
            log("chunk sizes = " + expectedSizes[0] + " + " + expectedSizes[1] + " + " + expectedSizes[2] + " + " + expectedSizes[3]
                    + " = " + total + "; concat sha256=" + SST_SHA256);

            // ---- C-02 排除 / 跟踪 / 远端树 ----
            String exclude = readText(fc.b().resolve(".git/info/exclude"));
            assertTrue(exclude.contains("/" + rel), ".git/info/exclude 应含 '/" + rel + "'，实际:\n" + exclude);
            assertEquals(0, git(fc.b(), "check-ignore", "-q", rel).exitCode(), "原始 sst 应被 git 忽略");
            List<String> tracked = trackedInIndex(fc.b());
            assertFalse(tracked.contains(rel), "原始大文件不得在 index 中");
            assertTrue(tracked.contains(manifestRel), "manifest 应被跟踪");
            for (String hash : m.chunks) {
                assertTrue(tracked.contains(".sync-chunks/objects/" + hash), "chunk 对象应被跟踪: " + hash);
            }
            assertTrue(Files.exists(raw), "原始大文件应保留在工作区供游戏读取");
            assertTrue(readText(fc.b().resolve(".gitignore")).contains("voxy/"), ".gitignore 受管块应存在（voxy/ 等）");
            assertClean(fc.b());

            List<String> tree = treePaths(fc.bare(), "refs/heads/main");
            assertFalse(tree.contains(rel), "远端 HEAD 树不得含原始 64.62MB 文件 " + rel);
            assertTrue(tree.contains(manifestRel), "远端树应含 manifest");
            Map<String, Long> treeSizes = treeFiles(fc.bare(), "refs/heads/main");
            long maxTreeBlob = 0;
            for (Map.Entry<String, Long> e : treeSizes.entrySet()) {
                maxTreeBlob = Math.max(maxTreeBlob, e.getValue());
                assertTrue(e.getValue() <= MI20, "远端树中 blob 不得超过 20 MiB: " + e.getKey() + "=" + e.getValue());
            }
            assertEquals(MI20, maxTreeBlob, "远端树最大 blob 应恰为 20 MiB（=20,971,520 B）");
            for (String hash : m.chunks) {
                assertTrue(tree.contains(".sync-chunks/objects/" + hash), "远端树应含 chunk: " + hash);
            }
            BlobStats stats = blobStats(fc.bare(), "refs/heads/main");
            log("remote blob stats: blobs=" + stats.blobs + " maxBlob=" + stats.maxSize + " maxPath=" + stats.maxPath);
            assertTrue(stats.maxSize <= MI20, "全历史可达 blob 最大不得超过 20 MiB，实际 " + stats.maxSize);
            assertEquals(MI20, stats.maxSize, "全历史最大 blob 应恰为 20 MiB");

            // 原始 sst 不能以任何 blob 形式出现在历史上（其整文件 SHA 也不同；这里用大小上界证明）
            assertTrue(stats.maxSize < SST_SIZE, "原始 64.62MiB 文件不得以整文件 blob 形式存在");

            // ---- C-04 删除后还原 ----
            Files.delete(raw);
            assertFalse(Files.exists(raw));
            SyncResult restore = svc.startSync(SyncOptions.DEFAULT);
            log("restore startSync: state=" + restore.state + " outcome=" + restore.outcome + " error=" + restore.errorCode
                    + " enter=" + restore.enterWorldAllowed + " largeDirty=" + restore.largeDirty + " msg=" + restore.message);
            assertEquals(SyncState.UP_TO_DATE_CLEAN, restore.state, "删除本地大文件后启动应自动还原并判定 clean");
            assertEquals(SyncOutcome.NO_OP, restore.outcome);
            assertEquals(SyncErrorCode.NONE, restore.errorCode);
            assertTrue(restore.enterWorldAllowed);
            assertTrue(Files.isRegularFile(raw), "删除本地 sst 后应自动还原");
            assertEquals(SST_SIZE, Files.size(raw), "还原文件大小应一致");
            assertEquals(SST_SHA256, sha256(raw), "还原文件 SHA-256 应与源文件一致");
            assertFalse(Files.exists(fc.b().resolve(rel + ".sync-restore.tmp")), "不得残留 .sync-restore.tmp");
            assertNoRestoreTempFiles(fc.b());
            assertClean(fc.b());
            assertTrue(stashList(fc.b()).isEmpty());

            // ---- C-07 损坏分片：明确失败、不产出坏文件、可修复 ----
            String firstChunk = m.chunks.get(0);
            Path firstChunkFile = fc.b().resolve(".sync-chunks/objects/" + firstChunk);
            byte[] originalChunk = Files.readAllBytes(firstChunkFile);
            byte[] corrupted = originalChunk.clone();
            corrupted[0] ^= (byte) 0xFF;
            writeBytes(firstChunkFile, corrupted);
            Files.delete(raw);
            SyncResult bad = svc.startSync(SyncOptions.DEFAULT);
            log("corrupt chunk startSync: state=" + bad.state + " outcome=" + bad.outcome + " error=" + bad.errorCode
                    + " enter=" + bad.enterWorldAllowed + " msg=" + bad.message);
            assertEquals(SyncState.ERROR, bad.state, "分片校验失败应报告 ERROR");
            assertEquals(SyncOutcome.ERROR, bad.outcome);
            assertEquals(SyncErrorCode.RESTORE_FAILED, bad.errorCode, "损坏分片应返回 RESTORE_FAILED");
            assertFalse(bad.enterWorldAllowed, "还原失败不得放行进入");
            assertFalse(Files.exists(raw), "分片校验失败时不得产出损坏的目标文件");
            assertNoRestoreTempFiles(fc.b());
            String msg = bad.message == null ? "" : bad.message;
            assertTrue(msg.contains("分片") || msg.contains("校验") || msg.toLowerCase().contains("chunk") || msg.contains("sha"),
                    "错误消息应指出分片/校验失败: " + msg);

            // 修复分片 → 再次启动应还原成功且 SHA 一致
            writeBytes(firstChunkFile, originalChunk);
            SyncResult fixed = svc.startSync(SyncOptions.DEFAULT);
            log("repaired startSync: state=" + fixed.state + " outcome=" + fixed.outcome + " error=" + fixed.errorCode);
            assertEquals(SyncState.UP_TO_DATE_CLEAN, fixed.state, "修复分片后应恢复 clean");
            assertEquals(SyncOutcome.NO_OP, fixed.outcome);
            assertTrue(Files.isRegularFile(raw));
            assertEquals(SST_SHA256, sha256(raw), "修复后还原 SHA 应一致");
            assertClean(fc.b());

            svc.close();
            log("C-02/03/04/07 PASS: commit1=" + commit1);
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ------------------------------------------------------------------
    // C-05/C-06: 大文件更新 → 重新分片/清理旧分片；旧设备快进后覆盖还原；本地大文件脏 → 默认不覆盖/显式覆盖
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-05/06 大文件更新重新分片+旧分片清理；落后干净 ff 后覆盖还原；本地大文件脏默认不覆盖、显式覆盖")
    void c05_c06_largeUpdateAndOverwriteSemantics() throws Exception {
        requireRealData();
        RepoCase fc = createRepoCase("chunk", "c05-bigdata", baseSaveFiles());
        try {
            Path raw = fc.b().resolve(ChunkSstRel);
            String rel = ChunkSstRel;
            String manifestId = sha256(rel.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
            String manifestRel = ".sync-chunks/manifests/" + manifestId + ".json";
            copyFile(SAVE_COPY.resolve(VoxySstRel), raw);
            SyncService svc = new SyncService(localConfigBuilder(fc.b(), fc.bare()).build());

            // 1) 初次分片推送
            PushResult p1 = svc.autoPush();
            assertTrue(p1.success, "初始 autoPush 应成功: " + p1.message);
            String commit1 = head(fc.b());
            assertEquals(commit1, remoteHead(fc.bare(), "main"));
            Manifest m1 = parseManifest(readText(fc.b().resolve(manifestRel)));
            String oldChunk4 = m1.chunks.get(3);
            String sharedChunk1 = m1.chunks.get(0);
            log("commit1=" + commit1 + " chunks=" + m1.chunks);

            // 2) 保留旧 raw 备份（用于之后模拟“旧设备”），随后给 raw 追加 1 字节并 autoPush → 重新分片
            Path backupOld = fc.caseDir().resolve("old-sst.bak");
            copyFile(raw, backupOld);
            appendByte(raw, (byte) 0x5A);
            long newSize = SST_SIZE + 1;
            String newSha = sha256(raw);
            assertEquals(newSize, Files.size(raw));
            PushResult p2 = svc.autoPush();
            log("re-chunk autoPush: success=" + p2.success + " commits=" + p2.commitsCreated + " pending=" + p2.pendingRemaining
                    + " error=" + p2.errorCode + " msg=" + p2.message);
            assertTrue(p2.success, "大文件更新后 autoPush 应成功: " + p2.message);
            assertEquals(0, p2.pendingRemaining);
            String commit2 = head(fc.b());
            assertEquals(commit2, remoteHead(fc.bare(), "main"), "远端应到 commit2");
            assertTrue(commit2.equals(remoteHead(fc.bare(), "main")) && !commit2.equals(commit1));
            assertAncestor(fc.b(), commit1, commit2, "大文件更新应 fast-forward");

            Manifest m2 = parseManifest(readText(fc.b().resolve(manifestRel)));
            log("manifest2: size=" + m2.size + " sha=" + m2.sha256 + " chunks=" + m2.chunks);
            assertEquals(newSize, m2.size, "manifest2.size 应更新为 +1 字节");
            assertEquals(newSha, m2.sha256, "manifest2.sha256 应更新");
            assertEquals(4, m2.chunks.size(), "追加 1 字节后仍为 4 片");
            String newChunk4 = m2.chunks.get(3);
            assertNotEquals(oldChunk4, newChunk4, "第 4 片内容应变化");
            assertEquals(sharedChunk1, m2.chunks.get(0), "前 3 片内容未变，应内容寻址复用");
            assertEquals(LAST_CHUNK + 1, Files.size(fc.b().resolve(".sync-chunks/objects/" + newChunk4)));
            assertTrue(Files.isRegularFile(fc.b().resolve(".sync-chunks/objects/" + newChunk4)), "新第 4 片对象应存在");
            assertFalse(Files.exists(fc.b().resolve(".sync-chunks/objects/" + oldChunk4)),
                    "旧分片对象应在重新分片后被清理（不再被任何 manifest 引用）");
            List<String> tree2 = treePaths(fc.bare(), "refs/heads/main");
            assertTrue(tree2.contains(".sync-chunks/objects/" + newChunk4));
            assertFalse(tree2.contains(".sync-chunks/objects/" + oldChunk4), "远端最新树不得含旧第 4 片");
            BlobStats stats2 = blobStats(fc.bare(), "refs/heads/main");
            log("commit2 remote blob stats: max=" + stats2.maxSize);
            assertTrue(stats2.maxSize <= MI20, "更新后远端最大 blob 仍应 ≤20 MiB");
            assertClean(fc.b());

            // 3) 模拟“落后且干净”的旧设备：worktree/HEAD 回到 commit1，并把 raw 恢复为旧内容（与 manifest1 匹配）
            gitOk(fc.b(), "reset", "--hard", "-q", commit1);
            copyFile(backupOld, raw);
            assertEquals(SST_SHA256, sha256(raw));
            assertEquals(commit1, head(fc.b()));
            assertClean(fc.b());
            // origin/main 在 push 后已更新为 commit2 → 落后；工作区干净
            String fetchedRemote = gitOk(fc.b(), "rev-parse", "origin/main");
            assertEquals(commit2, fetchedRemote, "reset 本地后 origin/main 仍为 commit2");
            SyncResult ff = svc.startSync(SyncOptions.DEFAULT);
            log("behind-clean large update startSync: state=" + ff.state + " outcome=" + ff.outcome + " error=" + ff.errorCode
                    + " enter=" + ff.enterWorldAllowed + " local=" + ff.localHead + " msg=" + ff.message);
            assertEquals(SyncState.BEHIND_CLEAN, ff.state, "旧设备应判定 BEHIND_CLEAN");
            assertEquals(SyncOutcome.FAST_FORWARDED, ff.outcome, "应快进到 commit2");
            assertEquals(SyncErrorCode.NONE, ff.errorCode);
            assertTrue(ff.enterWorldAllowed);
            assertEquals(commit2, head(fc.b()), "HEAD 应到 commit2");
            assertEquals(newSize, Files.size(raw), "快进后大文件大小应为新版本");
            assertEquals(newSha, sha256(raw), "干净快进后应按远端新 manifest 覆盖还原大文件（overwrite=true）");
            assertTrue(Files.isRegularFile(fc.b().resolve(".sync-chunks/objects/" + newChunk4)), "新分片应到位");
            assertFalse(Files.exists(fc.b().resolve(".sync-chunks/objects/" + oldChunk4)), "新状态不应含旧分片对象");
            assertClean(fc.b());

            // 4) 本地大文件脏（未提交修改）：默认不得覆盖；KEEP_LOCAL 保留；显式 OVERWRITE_LOCAL 才还原
            appendByte(raw, (byte) 0x7F);
            String dirtySha = sha256(raw);
            long dirtySize = newSize + 1;
            assertNotEquals(newSha, dirtySha);
            SyncStatus st = svc.status();
            log("large-dirty status: state=" + st.state + " dirty=" + st.dirty + " largeDirty=" + st.largeDirty);
            assertEquals(SyncState.UP_TO_DATE_DIRTY, st.state, "本地大文件改动应使状态为 UP_TO_DATE_DIRTY");
            assertTrue(st.dirty);
            assertTrue(st.largeDirty.contains(rel), "largeDirty 应包含 " + rel + "，实际 " + st.largeDirty);

            SyncResult need = svc.startSync(SyncOptions.DEFAULT);
            log("large-dirty default: state=" + need.state + " outcome=" + need.outcome + " error=" + need.errorCode
                    + " enter=" + need.enterWorldAllowed + " msg=" + need.message);
            assertEquals(SyncState.UP_TO_DATE_DIRTY, need.state);
            assertEquals(SyncOutcome.NEEDS_CONFIRM, need.outcome, "本地大文件脏时默认必须请求确认，不得静默覆盖");
            assertFalse(need.enterWorldAllowed);
            assertEquals(dirtySha, sha256(raw), "默认策略不得覆盖本地大文件");
            assertEquals(dirtySize, Files.size(raw));
            assertTrue(stashList(fc.b()).isEmpty(), "大文件无冲突合并能力，默认不应创建 stash");

            SyncResult keep = svc.startSync(SyncOptions.of(DirtyDecision.KEEP_LOCAL));
            log("large-dirty keep: state=" + keep.state + " outcome=" + keep.outcome + " enter=" + keep.enterWorldAllowed);
            assertEquals(SyncState.UP_TO_DATE_DIRTY, keep.state);
            assertEquals(SyncOutcome.KEPT_LOCAL, keep.outcome);
            assertTrue(keep.enterWorldAllowed);
            assertEquals(dirtySha, sha256(raw), "KEEP_LOCAL 应保留本地修改的大文件");

            SyncResult ow = svc.startSync(SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL));
            log("large-dirty overwrite: state=" + ow.state + " outcome=" + ow.outcome + " error=" + ow.errorCode + " enter=" + ow.enterWorldAllowed);
            assertEquals(SyncState.UP_TO_DATE_DIRTY, ow.state);
            assertEquals(SyncOutcome.OVERWRITTEN_LOCAL, ow.outcome, "显式 OVERWRITE_LOCAL 才可覆盖本地大文件");
            assertEquals(SyncErrorCode.NONE, ow.errorCode);
            assertTrue(ow.enterWorldAllowed);
            assertEquals(newSize, Files.size(raw), "显式覆盖后大文件应恢复为远端 manifest 版本");
            assertEquals(newSha, sha256(raw), "显式覆盖后大文件 SHA 应恢复");
            assertFalse(Files.exists(fc.b().resolve(".sync-chunks/objects/" + oldChunk4)));
            assertClean(fc.b());

            svc.close();
            log("C-05/06 PASS: commit1=" + commit1 + " commit2=" + commit2 + " newSha=" + newSha);
        } finally {
            deleteTree(fc.caseDir());
        }
    }

    // ==================================================================
    // 独立工具
    // ==================================================================

    private record Manifest(int version, String id, String originalPath, long size, String sha256, long chunkSize, List<String> chunks) {
    }

    private record BlobStats(int blobs, long maxSize, String maxSha, String maxPath) {
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Manifest parseManifest(String json) {
        // 键名允许数字：manifest 里是 "sha256"（旧正则 [a-z_]+ 匹配不到含数字的 key，导致 m.sha256=null）
        Pattern p = Pattern.compile("\"([a-z0-9_]+)\"\\s*:\\s*(\"([^\"]*)\"|(-?\\d+))");
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher matcher = p.matcher(json);
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = matcher.group(3) != null ? matcher.group(3) : matcher.group(4);
            if (!key.equals("chunks")) {
                fields.put(key, value);
            }
        }
        Matcher cm = Pattern.compile("\"chunks\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        if (!cm.find()) {
            throw new AssertionError("manifest 缺少 chunks 数组: " + json);
        }
        List<String> chunks = new ArrayList<>();
        Matcher hm = Pattern.compile("\"([0-9a-f]{64})\"").matcher(cm.group(1));
        while (hm.find()) {
            chunks.add(hm.group(1));
        }
        return new Manifest(
                Integer.parseInt(fields.get("version")),
                fields.get("id"),
                fields.get("original_path"),
                Long.parseLong(fields.get("size")),
                fields.get("sha256"),
                Long.parseLong(fields.get("chunk_size")),
                chunks);
    }

    /** 用 git CLI 枚举某 ref 可达的全部对象，返回 blob 数量、最大 blob 大小与对应路径。 */
    private static BlobStats blobStats(Path repo, String ref) {
        String out = gitOk(repo, "rev-list", "--objects", ref);
        Map<String, String> shaToPath = new LinkedHashMap<>();
        for (String line : out.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            int sp = t.indexOf(' ');
            String sha = sp < 0 ? t : t.substring(0, sp);
            String path = sp < 0 ? "" : t.substring(sp + 1);
            shaToPath.put(sha, path);
        }
        StringBuilder stdin = new StringBuilder();
        for (String sha : shaToPath.keySet()) {
            stdin.append(sha).append('\n');
        }
        Result r = exec(repo, List.of("git", "cat-file", "--batch-check=%(objectname) %(objecttype) %(objectsize)"),
                null, stdin.toString().getBytes(StandardCharsets.UTF_8), 300);
        if (r.exitCode() != 0) {
            throw new AssertionError("git cat-file --batch-check 失败: " + r.output());
        }
        int blobs = 0;
        long max = -1;
        String maxSha = null;
        for (String line : r.output().split("\\R")) {
            String[] f = line.trim().split("\\s+");
            if (f.length != 3 || !"blob".equals(f[1])) {
                continue;
            }
            blobs++;
            long size = Long.parseLong(f[2]);
            if (size > max) {
                max = size;
                maxSha = f[0];
            }
        }
        return new BlobStats(blobs, max, maxSha, shaToPath.get(maxSha));
    }

    private static void appendByte(Path file, byte b) {
        try {
            Files.write(file, new byte[]{b}, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("追加字节失败: " + file, e);
        }
    }

    private static void assertNoRestoreTempFiles(Path repo) {
        List<String> temps = new ArrayList<>();
        try (var stream = Files.walk(repo)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().contains("sync-restore.tmp"))
                    .forEach(p -> temps.add(repo.relativize(p).toString()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        assertTrue(temps.isEmpty(), "不得残留 .sync-restore.tmp 临时文件: " + temps);
    }
}
