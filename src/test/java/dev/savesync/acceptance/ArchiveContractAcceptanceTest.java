package dev.savesync.acceptance;

import dev.savesync.archive.ArchiveException;
import dev.savesync.archive.ArchiveNaming;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveRemote;
import dev.savesync.archive.ArchiveStore;
import dev.savesync.mod.ArchiveCommandPolicy;
import dev.savesync.mod.ArchiveConfirmTiming;
import dev.savesync.mod.ArchiveGatePolicy;
import dev.savesync.mod.ArchiveLauncher;
import dev.savesync.mod.SyncSettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static dev.savesync.acceptance.ArchiveReopenSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * T17 归档重开独立验收：纯逻辑/契约（G 组）。
 *
 * <p>不启动 worker：直接验证 ArchiveNaming（tag/分片名/tagUser sanitize）、ArchiveRemote（本地 bare 的 remote seq/mainSha、
 * 本地 seq 读取、失败语义）、ArchiveStore（seq 预留空号/peek/tag 预览/state 路径/损坏容忍/listActive 排序/Op phase 语义）、
 * 以及 mod 侧纯逻辑（ArchiveGatePolicy 门禁判定、ArchiveCommandPolicy 命令校验顺序、ArchiveConfirmTiming 5s 倒计时、
 * ArchiveLauncher 启动参数）。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("G. 归档重开纯逻辑/契约：命名、remote seq、seq 预留空号、Op 语义、门禁/命令/5s 确认/启动器参数")
class ArchiveContractAcceptanceTest extends AcceptanceTestBase {

    // ------------------------------------------------------------------
    // G-01: ArchiveNaming
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-01 ArchiveNaming：tagUser sanitize（非法字符/空白/../@{/截断/空→SaveSync）、tag 格式 <seq>-<C>-<user>-<yyyy-MM-dd-HH.mm> 且 <100、part/sums/runName/tagFromRunName")
    void g01_archiveNaming() {
        requireTestRoot();
        // sanitizeUser：合法名保持
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser("SaveSync"));
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser("  SaveSync  "), "去首尾空白");
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser(""), "空 → SaveSync");
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser(null), "null → SaveSync");
        assertEquals("SaveSync", ArchiveNaming.sanitizeUser("   "), "全空白 → SaveSync");
        // 非法字符：空白、~ ^ : ? * [ \ / .. @{ 控制字符
        String nasty = "bad name~^:?*[\\]/x..y@{z";
        String san = ArchiveNaming.sanitizeUser(nasty);
        log("sanitizeUser(" + nasty + ") = " + san);
        assertNotNull(san);
        assertFalse(san.isBlank());
        for (String bad : List.of(" ", "~", "^", ":", "?", "*", "[", "\\", "/", "..", "@{", "\t")) {
            assertFalse(san.contains(bad), "sanitize 后不得含非法片段 '" + bad + "': " + san);
        }
        // Git ref 非法字符集：空白/控制字符 ~ ^ : ? * [ \ / 以及 .. 与 @{；其余字符（如 ] { } 中文）在 git ref 中合法，可保留。
        assertFalse(san.matches(".*\\s.*"), "sanitize 后不得含空白: " + san);
        assertTrue(san.matches("[^\\s~^:?*\\[\\\\/]+"), "sanitize 后不得含 Git ref 非法字符（~^:?*[\\/ 与空白）: " + san);
        assertFalse(san.contains(".."), "不得含 ..: " + san);
        assertFalse(san.contains("@{"), "不得含 @{: " + san);
        assertFalse(san.startsWith("-") || san.startsWith("."), "不得以 -/. 开头: " + san);
        assertFalse(san.endsWith("-") || san.endsWith("."), "不得以 -/. 结尾: " + san);
        // 超长截断（≤32）
        String longName = "A".repeat(80);
        String cut = ArchiveNaming.sanitizeUser(longName);
        assertTrue(cut.length() <= 32, "tagUser 应截断到 ≤32 字符: " + cut.length());
        assertTrue(cut.length() >= 1);
        // 中文名：不应变成空/全横线（保留可读字符）
        String cn = ArchiveNaming.sanitizeUser("联机 存档");
        log("sanitizeUser(联机 存档) = " + cn);
        assertNotNull(cn);
        assertFalse(cn.isBlank());
        assertFalse(cn.contains(" "), "空白应被替换: " + cn);

        // tag 格式：<seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>（本地时区）
        String c = "0123456789abcdef0123456789abcdef01234567";
        long epoch = 1_798_550_400_000L; // 固定时刻（时区由系统本地时区决定；只断言格式）
        String tag = ArchiveNaming.tagName(7, c, "SaveSync", epoch);
        log("tagName(7,C,SaveSync) = " + tag);
        assertTrue(tag.startsWith("7-" + c + "-SaveSync-"), "tag 应含 <seq>-<C_sha>-<tagUser>-: " + tag);
        String timePart = ArchiveNaming.formatTagTime(epoch);
        assertEquals("7-" + c + "-SaveSync-" + timePart, tag);
        assertTrue(timePart.matches("\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}"), "时间格式应为 yyyy-MM-dd-HH.mm: " + timePart);
        assertTrue(tag.length() < 100, "tag 长度应 <100: " + tag.length());
        // C_sha 大写应规整为小写
        assertEquals(tag, ArchiveNaming.tagName(7, c.toUpperCase(java.util.Locale.ROOT), "SaveSync", epoch), "C_sha 应转小写");
        // 非法 tagUser 进 tag 前应被 sanitize
        String tagBad = ArchiveNaming.tagName(1, c, "a b~c", epoch);
        assertFalse(tagBad.contains(" "), "tag 不得含空格: " + tagBad);
        assertTrue(tagBad.startsWith("1-" + c + "-a-b-c-"), "tagUser 应 sanitize: " + tagBad);
        // 大 seq / 长用户 → 仍 <100（tagUser ≤32）
        String tagLong = ArchiveNaming.tagName(123456, c, longName, epoch);
        assertTrue(tagLong.length() < 100, "超长用户名 tag 仍应 <100: " + tagLong.length());

        // 附件名
        assertEquals("0-part-001.zip", ArchiveNaming.partName(0, 1));
        assertEquals("7-part-012.zip", ArchiveNaming.partName(7, 12), "3 位补零");
        assertEquals("1234-part-001.zip", ArchiveNaming.partName(1234, 1));
        assertEquals("0-SHA256SUMS.txt", ArchiveNaming.sumsName(0));
        assertEquals("7-SHA256SUMS.txt", ArchiveNaming.sumsName(7));
        assertEquals("0-part-", ArchiveNaming.partPrefix(0));
        assertEquals("7-part-", ArchiveNaming.partPrefix(7));

        // run-name
        assertEquals("SaveSync Archive " + tag, ArchiveNaming.runName(tag));
        assertEquals("SaveSync Archive", ArchiveNaming.RUN_NAME_PREFIX);
        assertEquals("SaveSync Archive", ArchiveNaming.RUN_NAME_PREFIX_SPACE.strip());
        assertEquals(tag, ArchiveNaming.tagFromRunName(ArchiveNaming.runName(tag)), "runName → tag 可逆");
        assertNull(ArchiveNaming.tagFromRunName("Other workflow " + tag), "非本工具前缀应返回 null");
        assertNull(ArchiveNaming.tagFromRunName(null));
        assertNull(ArchiveNaming.tagFromRunName("SaveSync Archive"));
        assertEquals("savesync-archive-seq.txt", ArchiveNaming.SEQ_FILE);
        assertEquals("savesync-archive.yml", ArchiveNaming.DEFAULT_WORKFLOW);
        log("G-01 PASS: ArchiveNaming sanitize/tag/part/sums/runName verified");
    }

    // ------------------------------------------------------------------
    // G-02: ArchiveRemote 本地 bare / seq 读取 / 失败语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-02 ArchiveRemote：readLocalSeq（缺失/0/正常/非法/负数）不抛→0；本地 bare 远端 RemoteInfo{seq,mainSha,seqPresent}；远端无 seq 文件→(0,sha,false)；分支不存在/无 origin → ArchiveException")
    void g02_archiveRemoteLocalAndSeq() throws Exception {
        requireTestRoot();
        Path caseDir = freshCaseDir("archive/g02-remote");
        try {
            // ---- readLocalSeq 各种输入 ----
            Path repo = caseDir.resolve("repo");
            Files.createDirectories(repo);
            Path sf = repo.resolve(ArchiveNaming.SEQ_FILE);
            assertEquals(0, ArchiveRemote.readLocalSeq(repo), "缺失 seq 文件 → 0");
            assertNull(repo.resolve("nope").toFile().exists() ? null : null);
            assertEquals(0, ArchiveRemote.readLocalSeq(null), "null repo → 0（不抛）");
            assertEquals(0, ArchiveRemote.readLocalSeq(caseDir.resolve("不存在的目录")), "不存在目录 → 0（不抛）");
            for (Object[] c : new Object[][]{{"0", 0}, {"7", 7}, {"7\n", 7}, {" 12 ", 12}, {"12\r\n", 12}, {"0003", 3},
                    {"-3", 0}, {"abc", 0}, {"3x", 0}, {"", 0}, {"   \n", 0}, {"999999999999999999999999", 0}}) {
                writeText(sf, String.valueOf(c[0]));
                assertEquals((int) c[1], ArchiveRemote.readLocalSeq(repo), "readLocalSeq(" + ((String) c[0]).replace("\n", "\\n") + ")");
            }

            // ---- 本地 bare：有 seq 文件（seq=3）----
            Fixture f = createFixture("g02-local-bare", 3, Map.of());
            try {
                ArchiveRemote.RemoteInfo info = ArchiveRemote.read(f.saveDir(), "main", null);
                log("read(local bare, seq=3): " + info);
                assertEquals(3, info.seq, "远端 seq=3");
                assertEquals(f.initialSha(), info.mainSha, "远端 main SHA=初始 HEAD");
                assertTrue(info.seqPresent, "远端存在 seq 文件 → seqPresent=true");
                assertEquals(f.initialSha(), ArchiveRemote.read(f.saveDir(), "main", null, "http://127.0.0.1:1/never-used").mainSha,
                        "本地 origin 时 apiBase 不使用（不会触网）");
                // 分支不存在 → ArchiveException（中文消息，不返回假 0）
                ArchiveException brEx = assertThrows(ArchiveException.class,
                        () -> ArchiveRemote.read(f.saveDir(), "no-such-branch", null),
                        "远端分支不存在应抛 ArchiveException");
                log("missing branch -> " + brEx.getMessage());
                assertNotNull(brEx.getMessage());
                assertFalse(brEx.getMessage().isBlank());
            } finally {
                cleanup(f);
            }

            // ---- 本地 bare：远端 main 没有 seq 文件 → (0, sha, false) ----
            Path bare2 = caseDir.resolve("remote-noseq.git");
            Path seed2 = caseDir.resolve("seed-noseq");
            initBare(bare2);
            initRepo(seed2, "main");
            writeText(seed2.resolve("level.dat"), "legacy level\n");
            String sha2 = commitAll(seed2, "legacy: no seq file");
            gitOk(seed2, "remote", "add", "origin", bare2.toString());
            pushBranch(seed2, bare2, "main");
            ArchiveRemote.RemoteInfo legacy = ArchiveRemote.read(seed2, "main", null);
            log("read(local bare, no seq): " + legacy);
            assertEquals(0, legacy.seq, "远端无 seq 文件 → seq=0");
            assertFalse(legacy.seqPresent, "远端无 seq 文件 → seqPresent=false");
            assertEquals(sha2, legacy.mainSha);
            // 非法 seq 内容 → seq=0 但 seqPresent=true（文件存在）
            Path bare3 = caseDir.resolve("remote-badseq.git");
            Path seed3 = caseDir.resolve("seed-badseq");
            initBare(bare3);
            initRepo(seed3, "main");
            writeText(seed3.resolve(ArchiveNaming.SEQ_FILE), "not-a-number\n");
            writeText(seed3.resolve("level.dat"), "x\n");
            String sha3 = commitAll(seed3, "bad seq");
            gitOk(seed3, "remote", "add", "origin", bare3.toString());
            pushBranch(seed3, bare3, "main");
            ArchiveRemote.RemoteInfo bad = ArchiveRemote.read(seed3, "main", null);
            log("read(local bare, invalid seq): " + bad);
            assertEquals(0, bad.seq, "非法 seq 内容 → 0");
            assertTrue(bad.seqPresent, "seq 文件存在（内容非法）→ seqPresent=true");
            assertEquals(sha3, bad.mainSha);

            // ---- 无 origin 的仓库 → ArchiveException ----
            Path noOrigin = caseDir.resolve("no-origin");
            initRepo(noOrigin, "main");
            writeText(noOrigin.resolve("a.txt"), "x\n");
            commitAll(noOrigin, "no origin");
            ArchiveException noOriginEx = assertThrows(ArchiveException.class, () -> ArchiveRemote.read(noOrigin, "main", null),
                    "无 origin 应抛 ArchiveException");
            log("no origin -> " + noOriginEx.getMessage());
            assertFalse(noOriginEx.getMessage().isBlank());
            log("G-02 PASS: readLocalSeq variants; local bare RemoteInfo(seq/mainSha/seqPresent) incl. missing/invalid seq; missing branch/no-origin throw ArchiveException");
        } finally {
            deleteTree(caseDir);
        }
    }

    // ------------------------------------------------------------------
    // G-03: seq 预留/空号/peek/tag 预览/state 路径/损坏容忍/listActive 排序
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-03 ArchiveStore：state/op/lock/log/backups/tmp 路径=契约；opFile=<repoKey>.op.json；peekNextSeq=max(根 seq, 旧 op reserved/seq)（失败留空号）；peekTagTemplate；损坏/缺失 op→null；listActive 仅非终态且按 createdAtMs 升序")
    void g03_seqReservePeek_statePaths_andListActive() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("g03-store-seq", 0, Map.of());
        try {
            Path gameDir = f.gameDir();
            Path saveDir = f.saveDir();
            // ---- 路径契约 ----
            assertEquals(gameDir.resolve("config/savesync/archive").toAbsolutePath().normalize(), ArchiveStore.stateDir(gameDir), "stateDir");
            assertEquals(ArchiveStore.stateDir(gameDir).resolve("worker.lock"), ArchiveStore.workerLockFile(gameDir), "workerLockFile");
            assertEquals(gameDir.resolve("logs/savesync-archive.log").toAbsolutePath().normalize(), ArchiveStore.workerLogFile(gameDir), "workerLogFile");
            assertEquals(gameDir.resolve("savesync-archive-backups").toAbsolutePath().normalize(), ArchiveStore.backupsDir(gameDir), "backupsDir");
            assertEquals(gameDir.resolve("savesync-archive-tmp").toAbsolutePath().normalize(), ArchiveStore.tmpDir(gameDir), "tmpDir");
            String key = dev.savesync.helper.HelperIpc.repoKey(saveDir);
            assertEquals(ArchiveStore.stateDir(gameDir).resolve(key + ".op.json"), ArchiveStore.opFile(gameDir, saveDir), "opFile 应=<stateDir>/<repoKey>.op.json");
            assertNull(ArchiveStore.read(gameDir, saveDir), "无 op 时 read → null");
            assertNull(ArchiveStore.readFile(ArchiveStore.opFile(gameDir, saveDir)), "缺失 op 文件 readFile → null");
            writeText(ArchiveStore.opFile(gameDir, saveDir), "{ not valid json");
            assertNull(ArchiveStore.read(gameDir, saveDir), "损坏 op.json → null（不抛）");
            Files.deleteIfExists(ArchiveStore.opFile(gameDir, saveDir));

            // ---- seq 预留空号 / peek ----
            // 1) 根 seq=0、无 op → peek=0；enqueue → seq=0（reservedSeq=0）
            assertEquals(0, ArchiveStore.peekNextSeq(gameDir, saveDir), "初始 peek=0");
            ArchiveOp op1 = ArchiveStore.enqueueArchive(gameDir, saveDir, SAVE_NAME, "main");
            assertEquals(0, op1.seq(), "首次归档 seq=0");
            assertEquals(0, op1.reservedSeq());
            // 2) 模拟“失败尝试已预留 seq=5 并留下空号”（根 seq 文件仍 0）→ peek/max=5；新 enqueue 以 5 为 seq
            ArchiveOp failedReserved = op1.with("phase", ArchiveOp.PHASE_FAILED).with("failureReason", "failed attempt consumed seq 5")
                    .with("seq", 5).with("reservedSeq", 5);
            ArchiveStore.write(gameDir, failedReserved);
            assertEquals(5, ArchiveStore.peekNextSeq(gameDir, saveDir), "失败预留 seq=5（空号保留）→ peek=5");
            String preview = ArchiveStore.peekTagTemplate(gameDir, saveDir);
            log("peekTagTemplate(seq=5) = " + preview);
            assertTrue(preview.startsWith("5-<C_sha>-SaveSync-"), "tag 预览应为 5-<C_sha>-SaveSync-<时间>: " + preview);
            assertTrue(preview.matches(".*\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}$"), "tag 预览时间后缀: " + preview);
            ArchiveOp op2 = ArchiveStore.enqueueArchive(gameDir, saveDir, SAVE_NAME, "main");
            assertEquals(5, op2.seq(), "新 enqueue 应沿用旧 op 预留的 seq=5（失败空号不重用）");
            assertEquals(5, op2.reservedSeq());
            assertNotEquals(op1.runId(), op2.runId());
            // 3) 根 seq 文件 > 旧 op 预留 → 取根值
            writeText(saveDir.resolve(ArchiveNaming.SEQ_FILE), "7\n");
            ArchiveOp op3 = op2.with("phase", ArchiveOp.PHASE_FAILED).with("seq", 5).with("reservedSeq", 5);
            ArchiveStore.write(gameDir, op3);
            assertEquals(7, ArchiveStore.peekNextSeq(gameDir, saveDir), "根 seq=7 > 旧预留 5 → peek=7");
            ArchiveOp op4 = ArchiveStore.enqueueArchive(gameDir, saveDir, SAVE_NAME, "main");
            assertEquals(7, op4.seq(), "新 enqueue 应以根 seq=7 为准");
            // 4) 旧 op reservedSeq > 根值 → 取旧预留（空号保留）
            writeText(saveDir.resolve(ArchiveNaming.SEQ_FILE), "2\n");
            ArchiveOp op5 = op4.with("phase", ArchiveOp.PHASE_CANCELLED).with("seq", 9).with("reservedSeq", 9);
            ArchiveStore.write(gameDir, op5);
            assertEquals(9, ArchiveStore.peekNextSeq(gameDir, saveDir), "旧预留 9 > 根 seq=2 → peek=9");
            ArchiveOp op6 = ArchiveStore.enqueueArchive(gameDir, saveDir, SAVE_NAME, "main");
            assertEquals(9, op6.seq(), "新 enqueue 应以旧预留 9 为准");
            // 5) op 文件消失后 peek 回到根值
            Files.deleteIfExists(ArchiveStore.opFile(gameDir, saveDir));
            assertEquals(2, ArchiveStore.peekNextSeq(gameDir, saveDir), "无 op 时 peek=根 seq=2");

            // ---- listActive / list 排序 ----
            // 第二份存档（独立仓库）
            Path save2 = gameDir.resolve("saves").resolve("第二存档");
            initRepo(save2, "main");
            writeText(save2.resolve("level.dat"), "second save\n");
            writeText(save2.resolve("savesync-archive-seq.txt"), "0\n");
            commitAll(save2, "seed second");
            // 清掉第一份 op，再按顺序入队（createdAtMs 升序）
            Files.deleteIfExists(ArchiveStore.opFile(gameDir, saveDir));
            Thread.sleep(15L);
            ArchiveOp a1 = ArchiveStore.enqueueArchive(gameDir, saveDir, SAVE_NAME, "main");
            Thread.sleep(25L);
            ArchiveOp a2 = ArchiveStore.enqueueArchive(gameDir, save2, "第二存档", "main");
            assertTrue(a1.createdAtMs() < a2.createdAtMs(), "夹具：op1.createdAt < op2.createdAt");
            List<ArchiveOp> active = ArchiveStore.listActive(gameDir);
            assertEquals(2, active.size(), "listActive 应含 2 个 QUEUED op");
            assertEquals(List.of(SAVE_NAME, "第二存档"), active.stream().map(ArchiveOp::saveName).toList(), "listActive 应按 createdAtMs 升序（先入队先处理）");
            List<ArchiveOp> all = ArchiveStore.list(gameDir);
            assertEquals(2, all.size());
            // 一个转 FAILED → listActive 只剩另一个；list 仍含两个
            ArchiveStore.write(gameDir, a1.with("phase", ArchiveOp.PHASE_FAILED).with("failureReason", "x"));
            assertEquals(1, ArchiveStore.listActive(gameDir).size(), "FAILED 不算 active");
            assertEquals("第二存档", ArchiveStore.listActive(gameDir).get(0).saveName());
            assertEquals(2, ArchiveStore.list(gameDir).size(), "list 含终态");
            // 第二个也 COMPLETED → listActive 空
            ArchiveStore.write(gameDir, a2.with("phase", ArchiveOp.PHASE_COMPLETED));
            assertTrue(ArchiveStore.listActive(gameDir).isEmpty(), "全部终态 → listActive 空");
            log("G-03 PASS: paths verified; seq reserve (empty-number kept: 5/7/9), peekTagTemplate, corrupt/missing tolerance, listActive order & terminal filtering");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // G-04: ArchiveOp phase 语义
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-04 ArchiveOp phase 语义：8 个非终态 active=true/terminal=false；COMPLETED/FAILED/CANCELLED 终态且 completed/failed/cancelled 各自互斥；TERMINAL_PHASES 恰 3 个")
    void g04_archiveOpPhaseSemantics() {
        requireTestRoot();
        List<String> activePhases = List.of("QUEUED", "PREPARING", "UPLOADING_CHUNKS", "DISPATCHED", "WAITING_RELEASE",
                "RELEASE_READY", "FORCE_PUSHING", "FINALIZING");
        for (String ph : activePhases) {
            ArchiveOp op = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", ph, "repoPath", "E:/x", "saveName", "x"));
            assertTrue(op.active(), ph + " 应为 active");
            assertFalse(op.terminal(), ph + " 非 terminal");
            assertFalse(op.completed(), ph + " 非 completed");
            assertFalse(op.failed(), ph + " 非 failed");
            assertFalse(op.cancelled(), ph + " 非 cancelled");
        }
        ArchiveOp done = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", "COMPLETED"));
        assertTrue(done.completed());
        assertTrue(done.terminal());
        assertFalse(done.active());
        assertFalse(done.failed());
        assertFalse(done.cancelled());
        ArchiveOp failed = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", "FAILED", "failureReason", "x"));
        assertTrue(failed.failed());
        assertTrue(failed.terminal());
        assertFalse(failed.active());
        assertFalse(failed.completed());
        assertFalse(failed.cancelled());
        ArchiveOp cancelled = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", "CANCELLED"));
        assertTrue(cancelled.cancelled());
        assertTrue(cancelled.terminal());
        assertFalse(cancelled.active());
        assertFalse(cancelled.completed());
        assertFalse(cancelled.failed());
        assertEquals(List.of("COMPLETED", "FAILED", "CANCELLED"), ArchiveOp.TERMINAL_PHASES, "终态集合应恰为 COMPLETED/FAILED/CANCELLED");
        assertEquals("ARCHIVE", ArchiveOp.MODE_ARCHIVE);
        assertEquals("ADOPT", ArchiveOp.MODE_ADOPT);
        // 缺失 phase → 非 active（active=false）且不抛
        ArchiveOp empty = new ArchiveOp(Map.of("mode", "ARCHIVE"));
        assertFalse(empty.active(), "缺 phase 不应视为 active");
        assertTrue(empty.terminal(), "缺 phase 视为终态/不活跃（避免永久挡门禁）");
        // with() 不修改原对象
        ArchiveOp base = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", "QUEUED", "seq", 1));
        ArchiveOp next = base.with("phase", "PREPARING");
        assertEquals("QUEUED", base.phase(), "with 不应修改原 op");
        assertEquals("PREPARING", next.phase());
        assertEquals(1, next.seq());
        log("G-04 PASS: ArchiveOp phase semantics (8 active phases; 3 terminal phases; completed/failed/cancelled exclusive; with immutable)");
    }

    // ------------------------------------------------------------------
    // G-05: mod 纯逻辑：门禁/命令/5s 确认/启动器
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-05 mod 纯逻辑：ArchiveGatePolicy（活跃 op 任何开关都挡、precheck=DISABLED/MISMATCH/LEGACY_OR_EQUAL、isMismatch=remote>local、isLegacy 均 0）；ArchiveCommandPolicy 9 项错误顺序与中文文案；ArchiveConfirmTiming HOLD=5000/倒计时/按钮；ArchiveLauncher 启动参数含全部 flag、无 token 值、测试 env 钩子")
    void g05_modArchivePoliciesAndLauncher() throws Exception {
        requireTestRoot();
        // ---- ArchiveGatePolicy ----
        for (String ph : List.of("QUEUED", "PREPARING", "UPLOADING_CHUNKS", "DISPATCHED", "WAITING_RELEASE", "RELEASE_READY", "FORCE_PUSHING", "FINALIZING")) {
            assertTrue(ArchiveGatePolicy.isActivePhase(ph), "isActivePhase(" + ph + ") 应 true");
            ArchiveOp op = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", ph));
            assertTrue(ArchiveGatePolicy.isActiveOp(op), "isActiveOp(" + ph + ") 应 true");
            assertTrue(ArchiveGatePolicy.shouldBlock(op), "活跃 archive op 必须挡门禁（与 archive.enabled/autoPull 无关）: " + ph);
        }
        for (String ph : List.of("COMPLETED", "FAILED", "CANCELLED")) {
            assertFalse(ArchiveGatePolicy.isActivePhase(ph), "isActivePhase(" + ph + ") 应 false");
            ArchiveOp op = new ArchiveOp(Map.of("mode", "ARCHIVE", "phase", ph));
            assertFalse(ArchiveGatePolicy.isActiveOp(op));
            assertFalse(ArchiveGatePolicy.shouldBlock(op), "终态 op 不挡门禁: " + ph);
        }
        assertFalse(ArchiveGatePolicy.isActivePhase(null));
        assertFalse(ArchiveGatePolicy.isActivePhase(""));
        assertFalse(ArchiveGatePolicy.isActivePhase("UNKNOWN_PHASE"), "未知 phase 不视为活跃（避免永久挡门禁）");
        assertFalse(ArchiveGatePolicy.isActiveOp(null));
        assertFalse(ArchiveGatePolicy.shouldBlock(null), "无 op 不挡");
        assertFalse(ArchiveGatePolicy.isActiveOp(new ArchiveOp(Map.of("mode", "ARCHIVE"))), "缺 phase 不活跃");
        // shouldPrecheck 仅 enabled && autoPull
        assertTrue(ArchiveGatePolicy.shouldPrecheck(true, true));
        assertFalse(ArchiveGatePolicy.shouldPrecheck(true, false), "autoPull=false 不做 archive 预检");
        assertFalse(ArchiveGatePolicy.shouldPrecheck(false, true), "archive.enabled=false 不做预检");
        assertFalse(ArchiveGatePolicy.shouldPrecheck(false, false));
        // isMismatch / isLegacy / precheck
        assertTrue(ArchiveGatePolicy.isMismatch(5, 1), "remote 5 > local 1 → mismatch");
        assertTrue(ArchiveGatePolicy.isMismatch(1, 0));
        assertFalse(ArchiveGatePolicy.isMismatch(5, 5), "相等不 mismatch");
        assertFalse(ArchiveGatePolicy.isMismatch(1, 5), "local 更高不 mismatch（不提示覆盖）");
        assertFalse(ArchiveGatePolicy.isMismatch(0, 0));
        assertTrue(ArchiveGatePolicy.isLegacy(0, 0, false), "均无 seq → legacy");
        assertTrue(ArchiveGatePolicy.isLegacy(0, 0, true));
        assertFalse(ArchiveGatePolicy.isLegacy(5, 0, true), "远端有 seq=5 → 非 legacy");
        assertFalse(ArchiveGatePolicy.isLegacy(0, 1, false), "本地 seq=1 → 非 legacy");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.DISABLED, ArchiveGatePolicy.precheck(false, 5, 1, true), "enabled=false → DISABLED 优先（即使 mismatch）");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.DISABLED, ArchiveGatePolicy.precheck(false, 0, 0, false));
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.MISMATCH, ArchiveGatePolicy.precheck(true, 5, 1, true), "remote>local → MISMATCH");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL, ArchiveGatePolicy.precheck(true, 5, 5, true), "相等 → LEGACY_OR_EQUAL");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL, ArchiveGatePolicy.precheck(true, 0, 0, false), "legacy → LEGACY_OR_EQUAL");
        assertEquals(ArchiveGatePolicy.PrecheckOutcome.LEGACY_OR_EQUAL, ArchiveGatePolicy.precheck(true, 1, 5, true), "local 更高 → LEGACY_OR_EQUAL");
        assertFalse(ArchiveGatePolicy.phaseLabel("PREPARING").isBlank());
        assertNotEquals("PREPARING", ArchiveGatePolicy.phaseLabel("PREPARING"), "已知 phase 应有中文标签");
        assertFalse(ArchiveGatePolicy.phaseLabel(null).isBlank());
        assertFalse(ArchiveGatePolicy.modeLabel("ARCHIVE").isBlank());
        assertFalse(ArchiveGatePolicy.modeLabel("ADOPT").isBlank());
        assertNotEquals(ArchiveGatePolicy.modeLabel("ARCHIVE"), ArchiveGatePolicy.modeLabel("ADOPT"));
        String tagPrev = ArchiveGatePolicy.tagPreviewText(3, "3-<C_sha>-SaveSync-2026-12-30-21.30");
        assertNotNull(tagPrev);
        assertFalse(tagPrev.isBlank());

        // ---- ArchiveCommandPolicy：按顺序返回第一个错误 ----
        assertEquals(ArchiveCommandPolicy.Error.DISABLED, ArchiveCommandPolicy.check(false, true, true, true, true, false, false, false, false), "enabled=false 优先");
        assertEquals(ArchiveCommandPolicy.Error.NOT_IN_WORLD, ArchiveCommandPolicy.check(true, false, true, true, true, false, false, false, false), "仅世界内可执行");
        assertEquals(ArchiveCommandPolicy.Error.NO_TARGET, ArchiveCommandPolicy.check(true, true, false, true, true, false, false, false, false), "缺目标名");
        assertEquals(ArchiveCommandPolicy.Error.TARGET_NOT_FOUND, ArchiveCommandPolicy.check(true, true, true, false, true, false, false, false, false));
        assertEquals(ArchiveCommandPolicy.Error.TARGET_NOT_MANAGED, ArchiveCommandPolicy.check(true, true, true, true, false, false, false, false, false));
        assertEquals(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD, ArchiveCommandPolicy.check(true, true, true, true, true, true, false, false, false), "目标=当前世界拒绝");
        assertEquals(ArchiveCommandPolicy.Error.ALREADY_ARCHIVING, ArchiveCommandPolicy.check(true, true, true, true, true, false, true, false, false));
        assertEquals(ArchiveCommandPolicy.Error.ACTIVE_HELPER, ArchiveCommandPolicy.check(true, true, true, true, true, false, false, true, false));
        assertEquals(ArchiveCommandPolicy.Error.UNFINISHED_JOURNAL, ArchiveCommandPolicy.check(true, true, true, true, true, false, false, false, true));
        assertNull(ArchiveCommandPolicy.check(true, true, true, true, true, false, false, false, false), "全部通过 → null");
        for (ArchiveCommandPolicy.Error e : ArchiveCommandPolicy.Error.values()) {
            String msg = ArchiveCommandPolicy.message(e, "联机", "当前世界");
            assertNotNull(msg);
            assertFalse(msg.isBlank(), "Error " + e + " 应有中文文案");
        }
        assertFalse(ArchiveCommandPolicy.message(ArchiveCommandPolicy.Error.TARGET_IS_CURRENT_WORLD, "联机", "联机").contains("null"));
        String usage = ArchiveCommandPolicy.usage();
        assertNotNull(usage);
        assertTrue(usage.contains("/savesync archive"), "usage 应含命令用法: " + usage);

        // ---- ArchiveConfirmTiming：5s 从确认窗创建起算 ----
        assertEquals(5000L, ArchiveConfirmTiming.HOLD_MS, "确认按钮 5000ms 后才可点");
        long start = ArchiveConfirmTiming.startNanos();
        long deadline = ArchiveConfirmTiming.deadlineNanos(start);
        assertEquals(start + 5_000_000_000L, deadline, "deadline = start + 5s");
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, start), "0ms 不可点");
        assertFalse(ArchiveConfirmTiming.canContinue(deadline, start + 4_999_000_000L), "4999ms 仍不可点");
        assertTrue(ArchiveConfirmTiming.canContinue(deadline, start + 5_000_000_000L), "恰 5000ms 可点");
        assertTrue(ArchiveConfirmTiming.canContinue(deadline, start + 7_000_000_000L), "超过 5s 可点");
        assertEquals(5000L, ArchiveConfirmTiming.remainingMs(deadline, start), "起点剩余 5000ms");
        assertEquals(1L, ArchiveConfirmTiming.remainingMs(deadline, deadline - 1L), "剩 1ns → 向上取整 1ms");
        assertEquals(0L, ArchiveConfirmTiming.remainingMs(deadline, deadline), "到期 0ms");
        assertEquals(0L, ArchiveConfirmTiming.remainingMs(deadline, deadline + 1_000_000_000L), "超时不为负");
        assertEquals(5, ArchiveConfirmTiming.remainingSeconds(deadline, start), "起点剩余 5 秒");
        assertEquals(1, ArchiveConfirmTiming.remainingSeconds(deadline, deadline - 1_000_000L), "剩 1ms → 1 秒");
        assertEquals(0, ArchiveConfirmTiming.remainingSeconds(deadline, deadline), "到期 0 秒");
        String btn0 = ArchiveConfirmTiming.buttonLabel(deadline, start);
        String btnMid = ArchiveConfirmTiming.buttonLabel(deadline, start + 2_100_000_000L);
        String btnReady = ArchiveConfirmTiming.buttonLabel(deadline, deadline);
        log("ArchiveConfirmTiming labels: start=[" + btn0 + "] mid=[" + btnMid + "] ready=[" + btnReady + "] countdown0=[" + ArchiveConfirmTiming.countdownLabel(deadline, start) + "]");
        assertNotNull(btn0);
        assertTrue(btn0.contains("继续"), "倒计时按钮应含“继续”: " + btn0);
        assertTrue(btn0.contains("5") || btn0.contains("秒"), "倒计时按钮应显示剩余秒: " + btn0);
        assertNotEquals(btn0, btnReady, "倒计时中按钮文案应与就绪不同");
        assertTrue(btnReady.contains("继续") && !btnReady.matches(".*\\d.*"), "就绪按钮应为“继续”且无数字: " + btnReady);
        assertNotNull(ArchiveConfirmTiming.countdownLabel(deadline, start));
        assertFalse(ArchiveConfirmTiming.countdownLabel(deadline, start).isBlank());

        // ---- ArchiveLauncher 启动参数 ----
        Path gameDir = freshCaseDir("archive/g05-launcher");
        SyncSettings d = SyncSettings.defaults();
        Path token = gameDir.resolve("config/savesync-token.txt").toAbsolutePath().normalize();
        String javaExe = "C:/jdk-21/bin/java.exe";
        String cp = "C:/proj/build/classes/java/main";
        List<String> cmd = ArchiveLauncher.buildCommand(gameDir, d, 4242L, token, javaExe, cp, Map.of());
        String joined = String.join(" ", cmd);
        log("ArchiveLauncher.buildCommand -> " + joined);
        assertFalse(joined.contains(TOKEN_CANARY), "argv 不得含 token 值");
        assertEquals(javaExe, cmd.get(0), "argv[0]=java");
        assertTrue(cmd.containsAll(ArchiveLauncher.ARCHIVE_JVM_ARGS), "应含 ARCHIVE_JVM_ARGS（在 -cp 前）: " + ArchiveLauncher.ARCHIVE_JVM_ARGS);
        int cpIdx = cmd.indexOf("-cp");
        assertTrue(cpIdx > 0);
        assertEquals(cp, cmd.get(cpIdx + 1));
        assertEquals("dev.savesync.archive.ArchiveWorkerMain", cmd.get(cpIdx + 2), "主类应为 ArchiveWorkerMain");
        assertEquals(ArchiveLauncher.MAIN_CLASS, "dev.savesync.archive.ArchiveWorkerMain");
        assertTrue(cmd.indexOf(ArchiveLauncher.ARCHIVE_JVM_ARGS.get(0)) < cpIdx, "JVM 参数应在 -cp 之前");
        assertArg(cmd, "--game-dir", gameDir.toAbsolutePath().normalize().toString());
        assertArg(cmd, "--parent-pid", "4242");
        assertArg(cmd, "--timeout-seconds", "1800", "默认 [archive].chunkTimeoutSeconds=1800");
        assertArg(cmd, "--token-env", d.tokenEnv());
        assertArg(cmd, "--token-file", token.toString());
        assertArg(cmd, "--tray", "true");
        assertArg(cmd, "--workflow", "savesync-archive.yml");
        assertArg(cmd, "--branch", "main");
        assertArg(cmd, "--dispatch-ref", "main");
        assertArg(cmd, "--allowed-remote", dev.savesync.core.RemotePolicy.DEFAULT_SAVE_REPO);
        assertArg(cmd, "--allow-public-remote-sync", "false");
        for (String absent : List.of("--api-base", "--owner", "--repo", "--part-mib", "--poll-seconds")) {
            assertFalse(cmd.contains(absent), "正常环境不应传测试钩子 " + absent + ": " + joined);
        }
        assertEquals(gameDir.resolve("logs/savesync-archive.log").toAbsolutePath().normalize(), ArchiveLauncher.logFile(gameDir));
        // 自定义 chunkTimeoutSeconds → --timeout-seconds 透传
        SyncSettings custom = new SyncSettings(d.enabled(), d.autoPull(), d.autoPush(), d.notifyInChat(), d.branch(),
                d.managedRemotes(), d.pushBlockedRemotes(), d.includeGameSaves(), d.includePclVersionSaves(), d.extraSaveRoots(),
                d.sameCommitPolicy(), d.behindPolicy(), d.authUsername(), d.tokenEnv(), d.tokenFile(), d.gitExecutable(),
                d.fetchTimeoutSeconds(), d.pushTimeoutSeconds(), d.largeFileThresholdMiB(), d.chunkSizeMiB(), d.pushBatchMiB(),
                d.pushBatchMaxFiles(), d.extraPatterns(), d.showTitleScreenButton(), d.showPauseMenuButton(), d.allowPublicRemoteSync(),
                d.startupTimeoutSeconds(), d.helperEnabled(), d.helperPollSeconds(), d.helperTimeoutSeconds(),
                d.archiveEnabled(), 600);
        List<String> cmd2 = ArchiveLauncher.buildCommand(gameDir, custom, 1L, null, javaExe, cp, Map.of());
        assertArg(cmd2, "--timeout-seconds", "600", "自定义 chunkTimeoutSeconds 应透传");
        assertFalse(cmd2.contains("--token-file"), "tokenFile=null 时不传 --token-file（仅 —token-env）");
        // 测试环境变量钩子（SAVESYNC_ARCHIVE_API_BASE/OWNER/REPO/PART_MIB/POLL_SECONDS/DISPATCH_REF）
        Map<String, String> env = new LinkedHashMap<>();
        env.put(ArchiveLauncher.TEST_ENV_API_BASE, "http://127.0.0.1:54321");
        env.put(ArchiveLauncher.TEST_ENV_OWNER, "Owner");
        env.put(ArchiveLauncher.TEST_ENV_REPO, "Repo");
        env.put(ArchiveLauncher.TEST_ENV_PART_MIB, "2");
        env.put(ArchiveLauncher.TEST_ENV_POLL_SECONDS, "1");
        env.put(ArchiveLauncher.TEST_ENV_DISPATCH_REF, "develop");
        List<String> cmd3 = ArchiveLauncher.buildCommand(gameDir, d, 1L, null, javaExe, cp, env);
        log("env-hook cmd -> " + String.join(" ", cmd3));
        assertArg(cmd3, "--api-base", "http://127.0.0.1:54321", "测试 env 钩子 api-base");
        assertArg(cmd3, "--owner", "Owner");
        assertArg(cmd3, "--repo", "Repo");
        assertArg(cmd3, "--part-mib", "2");
        assertArg(cmd3, "--poll-seconds", "1");
        assertArg(cmd3, "--dispatch-ref", "develop");
        assertEquals(ArchiveLauncher.TEST_ENV_API_BASE, "SAVESYNC_ARCHIVE_API_BASE");
        assertEquals(ArchiveLauncher.TEST_ENV_OWNER, "SAVESYNC_ARCHIVE_OWNER");
        assertEquals(ArchiveLauncher.TEST_ENV_REPO, "SAVESYNC_ARCHIVE_REPO");
        assertEquals(ArchiveLauncher.TEST_ENV_PART_MIB, "SAVESYNC_ARCHIVE_PART_MIB");
        assertEquals(ArchiveLauncher.TEST_ENV_POLL_SECONDS, "SAVESYNC_ARCHIVE_POLL_SECONDS");
        assertEquals(ArchiveLauncher.TEST_ENV_DISPATCH_REF, "SAVESYNC_ARCHIVE_DISPATCH_REF");
        log("G-05 PASS: ArchiveGatePolicy / ArchiveCommandPolicy / ArchiveConfirmTiming(5s) / ArchiveLauncher params verified");
    }

    private static void assertArg(List<String> cmd, String flag, String expected) {
        assertArg(cmd, flag, expected, null);
    }

    private static void assertArg(List<String> cmd, String flag, String expected, String why) {
        int i = cmd.indexOf(flag);
        assertTrue(i >= 0, (why == null ? "" : "[" + why + "] ") + "argv 应含 " + flag + "： " + cmd);
        assertTrue(i + 1 < cmd.size(), "argv " + flag + " 缺少取值");
        assertEquals(expected, cmd.get(i + 1), (why == null ? "" : "[" + why + "] ") + "argv " + flag + " 取值不符");
    }
}
