package dev.savesync.acceptance;

import dev.savesync.core.DirtyDecision;
import dev.savesync.core.InitResult;
import dev.savesync.core.PushResult;
import dev.savesync.core.SyncConfig;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncException;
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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * B 组：启动/结束阶段状态机独立验收（prompt §4.2 语义，CONTRACT §4.3 动作决策表）。
 *
 * <p>场景全部由测试用 git CLI 搭建（本地 bare + device-a/device-b 克隆），
 * 通过公开 {@code SyncService} API 驱动，用 git CLI 独立核对 HEAD/tree/refs/stash；
 * 不采信 core 自报状态，不修改生产代码。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("B. 状态机 / 安全策略 / 锁与拒绝")
class SyncStateMachineAcceptanceTest extends AcceptanceTestBase {

    private static final String PUBLIC = "https://github.com/Mr-J-D-J/save-sync-mod.git";

    // ------------------------------------------------------------------
    // B-01: up-to-date clean (prompt CASE 1)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-01 up-to-date clean（prompt CASE 1）→ NO_OP，零改动")
    void b01_upToDateClean_noOp() {
        requireTestRoot();
        Fixture f = fixture("b01");
        SyncService svc = service(f, f.b);
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        int commitsBefore = commitCount(f.b);

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("result state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " dirty=" + r.dirty + " behind=" + r.behind + " ahead=" + r.ahead + " message=" + r.message);

        assertEquals(SyncState.UP_TO_DATE_CLEAN, r.state);
        assertEquals(SyncOutcome.NO_OP, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed, "up-to-date clean 应允许进入");
        assertFalse(r.dirty);
        assertFalse(r.behind);
        assertFalse(r.ahead);
        assertEquals(headBefore, r.localHead);
        assertEquals(headBefore, r.remoteHead);
        assertEquals(headBefore, head(f.b), "HEAD 不得变化");
        assertEquals(commitsBefore, commitCount(f.b), "不得产生新提交");
        assertUnchanged("B-01 工作区", before, worktreeSnap(f.b));
        assertTrue(stashList(f.b).isEmpty(), "不得产生 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "不得 push");
        assertClean(f.b);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-02: up-to-date dirty (prompt CASE 2)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-02 up-to-date dirty（CASE 2）默认 NEEDS_CONFIRM 零覆盖；KEEP_LOCAL；结束 autoPush；显式 force 才覆盖")
    void b02_upToDateDirty_defaultSafe_thenPush_forceOverwrite() {
        requireTestRoot();
        Fixture f = fixture("b02");
        SyncService svc = service(f, f.b);
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        writeText(f.b.resolve("本地标记.txt"), "本地标记-保留\n");
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        int commitsBefore = commitCount(f.b);

        // 默认 ASK：必须零改动、需确认
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("default: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " dirty=" + r.dirty + " msg=" + r.message);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, r.state);
        assertEquals(SyncOutcome.NEEDS_CONFIRM, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertFalse(r.enterWorldAllowed, "需要确认时不得自动放行进入");
        assertTrue(r.needsConfirmation());
        assertTrue(r.dirty);
        assertEquals(headBefore, head(f.b), "NEEDS_CONFIRM 不得改 HEAD");
        assertEquals(commitsBefore, commitCount(f.b));
        assertUnchanged("B-02 默认 NEEDS_CONFIRM 后工作区", before, worktreeSnap(f.b));
        assertTrue(stashList(f.b).isEmpty(), "默认策略不得创建 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "默认策略不得 push");
        assertTrue(Files.exists(f.b.resolve("本地标记.txt")), "本地未跟踪 marker 必须保留");

        // KEEP_LOCAL：同样零改动、允许进入
        SyncResult keep = svc.startSync(SyncOptions.of(DirtyDecision.KEEP_LOCAL));
        log("keep_local: state=" + keep.state + " outcome=" + keep.outcome + " error=" + keep.errorCode + " enter=" + keep.enterWorldAllowed);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, keep.state);
        assertEquals(SyncOutcome.KEPT_LOCAL, keep.outcome);
        assertEquals(SyncErrorCode.NONE, keep.errorCode);
        assertTrue(keep.enterWorldAllowed);
        assertEquals(headBefore, head(f.b));
        assertUnchanged("B-02 KEEP_LOCAL 后工作区", before, worktreeSnap(f.b));

        // 结束阶段 autoPush：把本地改动提交并推送（CASE 2 的正确出口）
        clearFile(f.pushLog);
        PushResult push = svc.autoPush();
        log("autoPush: success=" + push.success + " commitsCreated=" + push.commitsCreated + " pendingPushed=" + push.pendingPushed
                + " pendingRemaining=" + push.pendingRemaining + " error=" + push.errorCode + " msg=" + push.message);
        assertTrue(push.success, "autoPush 应成功: " + push.message);
        assertEquals(SyncErrorCode.NONE, push.errorCode);
        assertEquals(0, push.pendingRemaining);
        assertTrue(push.commitsCreated >= 1, "应至少创建 1 个提交");
        String afterPush = head(f.b);
        assertEquals(afterPush, remoteHead(f.bare, "main"), "远端应收到本地提交");
        assertEquals("base-level\nLOCAL-EDIT\n", readText(f.b.resolve("level.dat")));
        assertEquals("本地标记-保留\n", readText(f.b.resolve("本地标记.txt")));
        assertEquals("本地标记-保留\n", gitOk(f.bare, "show", "refs/heads/main:本地标记.txt").stripTrailing() + "\n");
        assertEquals("base-level\nLOCAL-EDIT\n", gitOk(f.bare, "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
        assertClean(f.b);
        List<String[]> pushes = readPushLog(f.pushLog);
        assertEquals(push.commitsCreated, pushes.size(), "每个新提交应有且仅有一次 push 记录");
        assertPushChain(pushes, headBefore, afterPush, "B-02 autoPush");
        assertTrue(stashList(f.b).isEmpty(), "成功推送后不应有 stash 残留");

        // 显式 force（ASK + force=true）在 UP_TO_DATE_DIRTY 上映射为 OVERWRITE_LOCAL，才允许丢弃本地改动
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\nSECOND-LOCAL\n");
        writeText(f.b.resolve("待丢弃.txt"), "discard-me\n");
        Map<String, String> beforeForce = worktreeSnap(f.b);
        SyncResult forced = svc.startSync(SyncOptions.force());
        log("force on up-to-date-dirty: state=" + forced.state + " outcome=" + forced.outcome + " error=" + forced.errorCode
                + " enter=" + forced.enterWorldAllowed + " msg=" + forced.message);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, forced.state);
        assertEquals(SyncOutcome.OVERWRITTEN_LOCAL, forced.outcome, "显式 force 在 up-to-date dirty 上应按契约映射 OVERWRITE_LOCAL");
        assertEquals(SyncErrorCode.NONE, forced.errorCode);
        assertTrue(forced.enterWorldAllowed);
        assertFalse(Files.exists(f.b.resolve("待丢弃.txt")), "显式 OVERWRITE_LOCAL 应清理本地未跟踪文件");
        assertEquals("base-level\nLOCAL-EDIT\n", readText(f.b.resolve("level.dat")), "显式覆盖后应恢复为 HEAD/远端内容");
        assertClean(f.b);
        assertTrue(stashList(f.b).isEmpty(), "OVERWRITE_LOCAL 不应产生遗留 stash");
        assertEquals(afterPush, remoteHead(f.bare, "main"), "覆盖本地不得改变远端");
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-03: behind clean → fast-forward (prompt CASE 3)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-03 behind clean（CASE 3）→ FAST_FORWARDED，无 merge commit、无 stash、无额外 push")
    void b03_behindClean_fastForward() {
        requireTestRoot();
        Fixture f = fixture("b03");
        String oldLocal = head(f.b);
        writeText(f.a.resolve("remote-new.txt"), "from-remote\n");
        writeText(f.a.resolve("region/r.0.0.mca"), "base-region\nREMOTE-EDIT\n");
        String remoteCommit = commitAll(f.a, "A: remote update");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);
        Map<String, String> before = worktreeSnap(f.b);

        SyncService svc = service(f, f.b);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("result state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " localHead=" + r.localHead + " remoteHead=" + r.remoteHead + " dirty=" + r.dirty + " behind=" + r.behind);

        assertEquals(SyncState.BEHIND_CLEAN, r.state);
        assertEquals(SyncOutcome.FAST_FORWARDED, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed);
        assertTrue(r.behind);
        assertFalse(r.dirty);
        assertEquals(remoteCommit, head(f.b), "本地 HEAD 应快进到远端提交");
        assertEquals(remoteCommit, remoteHead(f.bare, "main"), "远端 ref 不应变化");
        assertEquals(1, commitCount(f.b) - commitCount(f.seed), "本地历史相对 seed 应只多出 A 的单个提交（无 merge）");
        assertEquals(List.of(oldLocal), parents(f.b, remoteCommit), "快进后 HEAD 父提交应为旧 HEAD（非 merge commit）");
        assertAncestor(f.b, oldLocal, remoteCommit, "fast-forward");
        assertEquals("from-remote\n", readText(f.b.resolve("remote-new.txt")));
        assertEquals("base-region\nREMOTE-EDIT\n", readText(f.b.resolve("region/r.0.0.mca")));
        assertTrue(stashList(f.b).isEmpty(), "快进不应产生 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "快进不应 push");
        assertClean(f.b);
        assertFalse(before.equals(worktreeSnap(f.b)), "前后工作区应因快进而变化（测试自检）");
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-04: behind dirty default → NEEDS_CONFIRM；KEEP_LOCAL；显式 OVERWRITE_LOCAL
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-04 behind dirty 默认 NEEDS_CONFIRM 不覆盖；KEEP_LOCAL；显式 OVERWRITE_LOCAL 才丢弃")
    void b04_behindDirty_defaultSafe_keepLocal_overwriteExplicit() {
        requireTestRoot();
        Fixture f = fixture("b04");
        SyncService svc = service(f, f.b);
        String oldHead = head(f.b);
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        writeText(f.b.resolve("本地标记.txt"), "本地标记-保留\n");
        writeText(f.a.resolve("remote-new.txt"), "from-remote\n");
        String remoteCommit = commitAll(f.a, "A: remote update");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);
        Map<String, String> before = worktreeSnap(f.b);

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("default: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " dirty=" + r.dirty + " behind=" + r.behind + " msg=" + r.message);
        assertEquals(SyncState.BEHIND_DIRTY, r.state);
        assertEquals(SyncOutcome.NEEDS_CONFIRM, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertFalse(r.enterWorldAllowed);
        assertTrue(r.needsConfirmation());
        assertEquals(oldHead, head(f.b), "默认策略不得 reset/覆盖本地 HEAD");
        assertUnchanged("B-04 默认 NEEDS_CONFIRM 后工作区", before, worktreeSnap(f.b));
        assertNull(readOrNull(f.b.resolve("remote-new.txt")), "不存在的远端文件不得出现");
        assertTrue(stashList(f.b).isEmpty(), "默认策略不得创建 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "默认策略不得 push");
        assertEquals(remoteCommit, remoteHead(f.bare, "main"));

        // KEEP_LOCAL：零改动、允许进入
        SyncResult keep = svc.startSync(SyncOptions.of(DirtyDecision.KEEP_LOCAL));
        log("keep_local: state=" + keep.state + " outcome=" + keep.outcome + " enter=" + keep.enterWorldAllowed);
        assertEquals(SyncState.BEHIND_DIRTY, keep.state);
        assertEquals(SyncOutcome.KEPT_LOCAL, keep.outcome);
        assertTrue(keep.enterWorldAllowed);
        assertEquals(oldHead, head(f.b));
        assertUnchanged("B-04 KEEP_LOCAL 后工作区", before, worktreeSnap(f.b));
        assertTrue(stashList(f.b).isEmpty());
        assertTrue(readPushLog(f.pushLog).isEmpty());

        // 显式 OVERWRITE_LOCAL：才允许丢弃本地改动并硬对齐远端
        SyncResult ow = svc.startSync(SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL));
        log("overwrite_local: state=" + ow.state + " outcome=" + ow.outcome + " error=" + ow.errorCode + " enter=" + ow.enterWorldAllowed);
        assertEquals(SyncState.BEHIND_DIRTY, ow.state);
        assertEquals(SyncOutcome.OVERWRITTEN_LOCAL, ow.outcome);
        assertEquals(SyncErrorCode.NONE, ow.errorCode);
        assertTrue(ow.enterWorldAllowed);
        assertEquals(remoteCommit, head(f.b), "显式覆盖后应到远端提交");
        assertEquals("from-remote\n", readText(f.b.resolve("remote-new.txt")));
        assertEquals("base-level\n", readText(f.b.resolve("level.dat")), "显式覆盖应丢弃本地修改");
        assertFalse(Files.exists(f.b.resolve("本地标记.txt")), "显式覆盖应清理未跟踪 marker");
        assertTrue(stashList(f.b).isEmpty(), "OVERWRITE_LOCAL 不应留下 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "OVERWRITE_LOCAL 不 push");
        assertEquals(remoteCommit, remoteHead(f.bare, "main"));
        assertClean(f.b);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-05: behind dirty + explicit force (non-conflict) → FORCE_MERGED，marker 保留，随后 autoPush
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-05 behind dirty + 显式 force（非冲突）→ FORCE_MERGED，marker/本地修改保留，autoPush 后 ff 推送")
    void b05_behindDirty_forceMerge_preservesLocalAndPushes() {
        requireTestRoot();
        Fixture f = fixture("b05");
        SyncService svc = service(f, f.b);
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        writeText(f.b.resolve("本地标记.txt"), "本地标记-保留\n");
        writeText(f.a.resolve("remote-new.txt"), "from-remote\n");
        writeText(f.a.resolve("region/r.0.0.mca"), "base-region\nREMOTE-EDIT\n");
        String remoteCommit = commitAll(f.a, "A: remote update");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);

        SyncResult r = svc.startSync(SyncOptions.force());
        log("force: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " stashCreated=" + r.stashCreated + " stashMessage=" + r.stashMessage + " warnings=" + r.warnings + " msg=" + r.message);
        assertEquals(SyncState.BEHIND_DIRTY, r.state);
        assertEquals(SyncOutcome.FORCE_MERGED, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed);
        assertTrue(r.stashCreated, "force 合并应创建 stash");
        assertNotNull(r.stashMessage);
        assertEquals(remoteCommit, head(f.b), "force 合并后 HEAD 应为远端提交");
        assertEquals(remoteCommit, remoteHead(f.bare, "main"), "force 合并本身不应 push");
        assertEquals("from-remote\n", readText(f.b.resolve("remote-new.txt")), "远端新文件应到位");
        assertEquals("base-level\nLOCAL-EDIT\n", readText(f.b.resolve("level.dat")), "本地非冲突修改应保留");
        assertEquals("本地标记-保留\n", readText(f.b.resolve("本地标记.txt")), "本地 marker 必须保留");
        assertTrue(stashList(f.b).isEmpty(), "成功 stash pop 后不应有 stash 残留");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "startSync 阶段不应 push");
        assertFalse(statusEntries(f.b).isEmpty(), "合并后工作区应仍有本地改动（等待结束阶段提交）");

        // 结束阶段 autoPush：把恢复出来的本地改动提交并 fast-forward 推送
        PushResult push = svc.autoPush();
        log("autoPush: success=" + push.success + " commitsCreated=" + push.commitsCreated + " pendingRemaining=" + push.pendingRemaining
                + " error=" + push.errorCode + " msg=" + push.message);
        assertTrue(push.success, "autoPush 应成功: " + push.message);
        assertEquals(SyncErrorCode.NONE, push.errorCode);
        assertEquals(0, push.pendingRemaining);
        assertTrue(push.commitsCreated >= 1);
        String finalHead = head(f.b);
        assertEquals(finalHead, remoteHead(f.bare, "main"), "远端应到达本地最终提交");
        assertEquals("本地标记-保留\n", readText(f.b.resolve("本地标记.txt")));
        assertEquals("base-level\nLOCAL-EDIT\n", readText(f.b.resolve("level.dat")));
        assertEquals("本地标记-保留\n", gitOk(f.bare, "show", "refs/heads/main:本地标记.txt").stripTrailing() + "\n");
        assertEquals("base-level\nLOCAL-EDIT\n", gitOk(f.bare, "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
        assertEquals("from-remote\n", gitOk(f.bare, "show", "refs/heads/main:remote-new.txt").stripTrailing() + "\n");
        assertClean(f.b);
        List<String[]> pushes = readPushLog(f.pushLog);
        assertEquals(push.commitsCreated, pushes.size(), "每个新提交一次 push");
        assertPushChain(pushes, remoteCommit, finalHead, "B-05 autoPush");
        assertAncestor(f.b, remoteCommit, finalHead, "autoPush 必须 fast-forward");
        assertTrue(stashList(f.b).isEmpty());
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-06: behind dirty + force + stash pop 冲突 → 保留 stash、明确失败、不丢数据
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-06 behind dirty + force + stash pop 冲突 → ERROR/STASH_CONFLICT，stash 与本地原文保留，远端不变")
    void b06_behindDirty_forceMergeConflict_preservesStash() {
        requireTestRoot();
        Fixture f = fixture("b06");
        SyncService svc = service(f, f.b);
        String localContent = "base-level\nLOCAL-CONFLICT-LINE\n";
        String remoteContent = "base-level\nREMOTE-CONFLICT-LINE\n";
        writeText(f.b.resolve("level.dat"), localContent);
        writeText(f.b.resolve("本地标记.txt"), "本地标记-冲突场景\n");
        writeText(f.a.resolve("level.dat"), remoteContent);
        String remoteCommit = commitAll(f.a, "A: conflicting update");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);
        int remoteCommitsBefore = gitCommits(f.bare);
        int localCommitsBefore = commitCount(f.b);
        List<String> stashBefore = stashList(f.b);
        log("setup: base=" + f.base + " remoteCommit=" + remoteCommit + " localCommits=" + localCommitsBefore
                + " remoteCommits=" + remoteCommitsBefore + " stashBefore=" + stashBefore);

        SyncResult r = svc.startSync(SyncOptions.force());
        log("conflict result: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " stashCreated=" + r.stashCreated + " stashMessage=" + r.stashMessage + " pending=" + r.pendingCommits
                + " msg=" + r.message);

        assertEquals(SyncState.BEHIND_DIRTY, r.state);
        assertEquals(SyncOutcome.ERROR, r.outcome, "stash pop 冲突必须明确失败（ERROR），不得伪装成功");
        assertEquals(SyncErrorCode.STASH_CONFLICT, r.errorCode);
        assertFalse(r.enterWorldAllowed, "冲突后不得自动放行进入世界");
        assertTrue(r.stashCreated, "应报告已创建 stash");
        assertTrue(r.message.contains("stash") || r.message.contains("手动") || r.message.contains("冲突"),
                "错误消息应提示 stash/冲突/手动处理，实际: " + r.message);

        List<String> stashAfter = stashList(f.b);
        log("stash after: " + stashAfter);
        assertEquals(stashBefore.size() + 1, stashAfter.size(), "冲突后 stash 必须保留（且仅新增 1 条）");
        // stashFileContent 走 gitOk() 会 strip 末尾换行；按去尾换行的原文比较（内容字节另由 stash patch 佐证）
        assertEquals(localContent.strip(), stashFileContent(f.b, 0, "level.dat").strip(), "stash 中必须保留本地修改原文");
        String stashPatch = gitOk(f.b, "stash", "show", "-p", "stash@{0}");
        assertTrue(stashPatch.contains("LOCAL-CONFLICT-LINE"), "stash patch 应含本地修改内容");
        // 未跟踪 marker：可能已还原到工作区，也可能在 stash 的第三父提交中——两处至少一处可恢复
        boolean markerOnDisk = Files.exists(f.b.resolve("本地标记.txt"));
        var markerInStash = git(f.b, "show", "stash@{0}^3:本地标记.txt");
        boolean markerRecoverable = markerOnDisk || (markerInStash.exitCode() == 0 && markerInStash.output().contains("本地标记-冲突场景"));
        log("markerOnDisk=" + markerOnDisk + " markerInStash=" + (markerInStash.exitCode() == 0) + " recoverable=" + markerRecoverable);
        assertTrue(markerRecoverable, "未跟踪 marker 不得丢失（磁盘或 stash^3 可恢复）");

        // 不丢数据、不推送、远端不变
        assertEquals(remoteCommit, remoteHead(f.bare, "main"), "冲突不得推送/改写远端");
        assertEquals(remoteCommitsBefore, gitCommits(f.bare), "远端提交数不得变化");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "冲突场景不得有 push");
        String conflicted = readText(f.b.resolve("level.dat"));
        log("worktree level.dat after conflict: " + conflicted.replace("\n", "\\n"));
        assertTrue(conflicted.contains("<<<<<<<") || conflicted.contains("LOCAL-CONFLICT-LINE"),
                "冲突后工作区应保留冲突标记/本地内容，实际: " + conflicted);
        // 本地数据仍可从 stash 恢复；HEAD 允许已被 reset 到远端（stash 为安全副本）
        log("HEAD after conflict=" + head(f.b) + " remote=" + remoteCommit);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-07: ahead → 补推（成功）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-07 ahead → 启动补推 AHEAD_PUSHED：远端==本地、提交 SHA 不变、无 merge、一次 ff push")
    void b07_ahead_pushedOnStartup() {
        requireTestRoot();
        Fixture f = fixture("b07");
        writeText(f.b.resolve("local-ahead.txt"), "ahead-change\n");
        String localCommit = commitAll(f.b, "B: local ahead commit");
        int localCommits = commitCount(f.b);
        clearFile(f.pushLog);

        SyncService svc = service(f, f.b);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("ahead: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " pending=" + r.pendingCommits + " local=" + r.localHead + " remote=" + r.remoteHead + " msg=" + r.message);

        assertEquals(SyncState.AHEAD, r.state);
        assertEquals(SyncOutcome.AHEAD_PUSHED, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed);
        assertEquals(0, r.pendingCommits);
        assertEquals(localCommit, head(f.b), "本地提交 SHA 不得被重写");
        assertEquals(localCommit, remoteHead(f.bare, "main"), "远端应被补推到本地提交");
        assertEquals(localCommits, commitCount(f.b), "补推不得新建提交");
        assertEquals(List.of(f.base), parents(f.b, localCommit), "ahead 提交父应为 base（无 merge）");
        assertEquals("ahead-change\n", readText(f.b.resolve("local-ahead.txt")));
        assertClean(f.b);
        List<String[]> pushes = readPushLog(f.pushLog);
        assertEquals(1, pushes.size(), "ahead 补推应恰好一次 push");
        assertPushChain(pushes, f.base, localCommit, "B-07 ahead");
        assertTrue(stashList(f.b).isEmpty());
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-07b: ahead 但 push 失败 → AHEAD_PENDING；不丢提交；恢复后 pushPending 成功
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-07b ahead + push 被拒 → AHEAD_PENDING 保留本地提交；解除拒绝后 pushPending 成功且不重做")
    void b07b_aheadPushRejected_pendingThenRetry() {
        requireTestRoot();
        Fixture f = fixture("b07b");
        writeText(f.b.resolve("local-ahead.txt"), "ahead-change\n");
        String localCommit = commitAll(f.b, "B: local ahead commit");
        clearFile(f.pushLog);
        writeText(f.limitFile, "0"); // 之后所有 push 被测试 hook 拒绝
        int localCommitsBefore = commitCount(f.b);

        SyncService svc = service(f, f.b);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("ahead-rejected: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " pending=" + r.pendingCommits + " msg=" + r.message);

        assertEquals(SyncState.AHEAD, r.state);
        assertEquals(SyncOutcome.AHEAD_PENDING, r.outcome, "push 失败应返回 AHEAD_PENDING（不得声称已推送）");
        assertNotEquals(SyncErrorCode.NONE, r.errorCode, "AHEAD_PENDING 应带错误码");
        assertTrue(r.enterWorldAllowed, "本地最新且 push 失败时按契约允许进入并警告");
        assertTrue(r.pendingCommits >= 1, "应报告至少 1 个未推提交");
        assertEquals(localCommit, head(f.b), "本地提交必须保留且 SHA 不变");
        assertEquals(f.base, remoteHead(f.bare, "main"), "远端应保持 base（push 被拒）");
        assertEquals(localCommitsBefore, commitCount(f.b), "不得重写/新增提交");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "不应有成功 push 记录");
        assertFalse(readText(f.rejectLog).isBlank(), "测试 hook 应记录被拒 push");
        log("hook rejected entries: " + readText(f.rejectLog).strip().replace("\n", " | "));

        // 解除拒绝后 pushPending：只补推遗留提交，不重做 commit
        clearFile(f.limitFile);
        int pushed = svc.pushPending();
        log("pushPending returned=" + pushed + " head=" + head(f.b) + " remote=" + remoteHead(f.bare, "main"));
        assertEquals(1, pushed, "应补推 1 个遗留提交");
        assertEquals(localCommit, remoteHead(f.bare, "main"), "补推后远端应等于本地提交");
        assertEquals(localCommit, head(f.b), "补推不得改写本地提交");
        assertEquals(localCommitsBefore, commitCount(f.b), "补推不得重做/新增提交");
        List<String[]> pushes = readPushLog(f.pushLog);
        assertEquals(1, pushes.size());
        assertPushChain(pushes, f.base, localCommit, "B-07b pushPending");
        assertClean(f.b);

        SyncResult after = svc.startSync(SyncOptions.DEFAULT);
        log("after retry: state=" + after.state + " outcome=" + after.outcome);
        assertEquals(SyncState.UP_TO_DATE_CLEAN, after.state);
        assertEquals(SyncOutcome.NO_OP, after.outcome);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-08: diverged → 拒绝重置
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-08 diverged → DIVERGED_REFUSED/error=DIVERGED；本地 HEAD/文件不变、remote 不变、不 push；force 亦然")
    void b08_diverged_refused() {
        requireTestRoot();
        Fixture f = fixture("b08");
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-B\n");
        writeText(f.b.resolve("local-b.txt"), "local-b\n");
        String localCommit = commitAll(f.b, "B: local diverged commit");
        writeText(f.a.resolve("level.dat"), "base-level\nREMOTE-A\n");
        writeText(f.a.resolve("remote-a.txt"), "remote-a\n");
        String remoteCommit = commitAll(f.a, "A: remote diverged commit");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);
        Map<String, String> before = worktreeSnap(f.b);
        int localCommits = commitCount(f.b);
        int remoteCommits = gitCommits(f.bare);

        SyncService svc = service(f, f.b);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("diverged: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " local=" + r.localHead + " remote=" + r.remoteHead + " msg=" + r.message);

        assertEquals(SyncState.DIVERGED, r.state);
        assertEquals(SyncOutcome.DIVERGED_REFUSED, r.outcome);
        assertEquals(SyncErrorCode.DIVERGED, r.errorCode);
        assertFalse(r.enterWorldAllowed, "diverged 不得自动放行");
        assertEquals(localCommit, head(f.b), "本地 HEAD 必须保持 X（禁止 reset 到远端）");
        assertUnchanged("B-08 diverged 后本地工作区", before, worktreeSnap(f.b));
        assertEquals(remoteCommit, remoteHead(f.bare, "main"), "远端必须保持 Y");
        assertEquals(localCommits, commitCount(f.b), "本地提交数不得变化");
        assertEquals(remoteCommits, gitCommits(f.bare), "远端提交数不得变化");
        assertNoAncestorRelation(f.b, localCommit, remoteCommit, "diverged 自检");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "diverged 不得 push");
        assertTrue(stashList(f.b).isEmpty(), "diverged 不得创建 stash");

        // 显式 force=true 对 DIVERGED 也必须拒绝（契约：force 不产生强制动作）
        SyncResult forced = svc.startSync(SyncOptions.force());
        log("diverged force: state=" + forced.state + " outcome=" + forced.outcome + " error=" + forced.errorCode + " enter=" + forced.enterWorldAllowed);
        assertEquals(SyncState.DIVERGED, forced.state);
        assertEquals(SyncOutcome.DIVERGED_REFUSED, forced.outcome, "force=true 不得绕过 diverged 拒绝");
        assertEquals(SyncErrorCode.DIVERGED, forced.errorCode);
        assertEquals(localCommit, head(f.b));
        assertUnchanged("B-08 force 后本地工作区", before, worktreeSnap(f.b));
        assertEquals(remoteCommit, remoteHead(f.bare, "main"));
        assertTrue(readPushLog(f.pushLog).isEmpty());
        assertTrue(stashList(f.b).isEmpty());
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-09: matches_history → HISTORY_MATCH / KEPT_LOCAL，不覆盖
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-09 matches_history（工作区=旧提交 tree 且落后）→ HISTORY_MATCH/KEPT_LOCAL 不覆盖；force 不强制")
    void b09_historyMatch_keptLocal() {
        requireTestRoot();
        Fixture f = fixture("b09");
        // C1: A 修改 level.dat → v1，推送到远端
        writeText(f.a.resolve("level.dat"), "base-level\nv1\n");
        String c1 = commitAll(f.a, "A: v1");
        pushBranch(f.a, f.bare, "main");
        // B 同步到 C1（测试搭建，非 SUT）
        gitOk(f.b, "fetch", "-q", "origin", "main");
        gitOk(f.b, "reset", "--hard", "-q", "origin/main");
        assertEquals(c1, head(f.b));
        // C2: A 再改 → v2，推送到远端；此时 B 的 HEAD=C1 落后，origin/main 缓存仍 C1
        writeText(f.a.resolve("level.dat"), "base-level\nv2\n");
        String c2 = commitAll(f.a, "A: v2");
        pushBranch(f.a, f.bare, "main");
        clearFile(f.pushLog);
        // B 的工作区整体改回 C0 的内容（仅 level.dat 不同，其余与 base 相同）→ worktree tree == C0 tree
        writeText(f.b.resolve("level.dat"), "base-level\n");
        Map<String, String> before = worktreeSnap(f.b);

        SyncService svc = service(f, f.b);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("history-match: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                + " dirty=" + r.dirty + " behind=" + r.behind + " matchesHistory=" + r.matchesHistory
                + " local=" + r.localHead + " remote=" + r.remoteHead + " warnings=" + r.warnings + " msg=" + r.message);

        assertEquals(SyncState.HISTORY_MATCH, r.state, "落后+脏+matches_history 应为 HISTORY_MATCH（CASE OTHER）");
        assertEquals(SyncOutcome.KEPT_LOCAL, r.outcome, "默认不得覆盖/强制");
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed, "按契约 HISTORY_MATCH 默认 KEPT_LOCAL 允许进入并提示");
        assertTrue(r.matchesHistory);
        assertTrue(r.behind);
        assertTrue(r.dirty);
        assertEquals(c1, head(f.b), "HEAD 应仍为 C1（不得 reset 到 C2）");
        assertUnchanged("B-09 HISTORY_MATCH 后工作区（保持 C0 内容）", before, worktreeSnap(f.b));
        assertEquals("base-level\n", readText(f.b.resolve("level.dat")), "工作区应保持旧提交内容，不被远端覆盖");
        assertEquals(c2, remoteHead(f.bare, "main"), "远端保持 C2，不得被改写");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "不得 push");
        assertTrue(stashList(f.b).isEmpty(), "不得创建 stash");
        assertFalse(r.warnings.isEmpty(), "应给出 warning 提示用户");

        // force=true 在 HISTORY_MATCH 上仍不得强制覆盖（契约：force 不产生强制动作）
        SyncResult forced = svc.startSync(SyncOptions.force());
        log("history-match force: state=" + forced.state + " outcome=" + forced.outcome + " error=" + forced.errorCode + " enter=" + forced.enterWorldAllowed);
        assertEquals(SyncState.HISTORY_MATCH, forced.state);
        assertEquals(SyncOutcome.KEPT_LOCAL, forced.outcome, "force=true 不得把 HISTORY_MATCH 升级为强制合并");
        assertEquals(c1, head(f.b));
        assertUnchanged("B-09 force 后工作区", before, worktreeSnap(f.b));
        assertEquals(c2, remoteHead(f.bare, "main"));
        assertTrue(readPushLog(f.pushLog).isEmpty());
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-10: status 只读探测
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-10 status() 只读：本地 dirty 可识别；不联网/不改文件/不提交；worldActive 可观测")
    void b10_statusReadOnly() {
        requireTestRoot();
        Fixture f = fixture("b10");
        SyncService svc = service(f, f.b);
        SyncStatus clean = svc.status();
        log("status clean: state=" + clean.state + " error=" + clean.errorCode + " dirty=" + clean.dirty + " local=" + clean.localHead
                + " remote=" + clean.remoteHead + " managed=" + clean.managed + " worldActive=" + clean.worldActive);
        assertEquals(SyncState.UP_TO_DATE_CLEAN, clean.state);
        assertEquals(SyncErrorCode.NONE, clean.errorCode);
        assertTrue(clean.managed);
        assertFalse(clean.dirty);
        assertEquals(f.base, clean.localHead);

        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        writeText(f.b.resolve("本地标记.txt"), "marker\n");
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        int commitsBefore = commitCount(f.b);
        SyncStatus st = svc.status();
        log("status dirty: state=" + st.state + " error=" + st.errorCode + " dirty=" + st.dirty + " local=" + st.localHead
                + " worktreeTree=" + st.worktreeTree + " headTree=" + st.headTree + " msg=" + st.message);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, st.state);
        assertTrue(st.dirty);
        assertEquals(headBefore, st.localHead);
        assertEquals(headBefore, head(f.b), "status 不得改 HEAD");
        assertEquals(commitsBefore, commitCount(f.b), "status 不得创建提交");
        assertUnchanged("B-10 status 后工作区", before, worktreeSnap(f.b));
        assertTrue(stashList(f.b).isEmpty(), "status 不得创建 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "status 不得 push");
        assertEquals(independentWorktreeTree(f.b), st.worktreeTree, "status 的 worktreeTree 应与独立 git oracle 一致");
        assertTrue(st.worktreeTree != null && !st.worktreeTree.equals(st.headTree));

        // worldActive 只通过服务状态反映，status 仍可调用
        svc.setWorldActive(true);
        SyncStatus active = svc.status();
        assertTrue(active.worldActive);
        svc.setWorldActive(false);
        assertFalse(svc.status().worldActive);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-11: fetch 失败 → ERROR/FETCH_FAILED，零改动
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-11 fetch 失败（远端暂时不可达）→ ERROR/FETCH_FAILED，零改动；恢复后正常")
    void b11_fetchFailure_noChanges() throws Exception {
        requireTestRoot();
        Fixture f = fixture("b11");
        SyncService svc = service(f, f.b);
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        Path offline = f.caseDir.resolve("remote-offline.git");
        Files.move(f.bare, offline);
        try {
            SyncResult r = svc.startSync(SyncOptions.DEFAULT);
            log("fetch-fail: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed
                    + " local=" + r.localHead + " msg=" + r.message);
            assertEquals(SyncState.ERROR, r.state);
            assertEquals(SyncOutcome.ERROR, r.outcome);
            assertEquals(SyncErrorCode.FETCH_FAILED, r.errorCode, "fetch 失败应返回 FETCH_FAILED");
            assertFalse(r.enterWorldAllowed);
            assertEquals(headBefore, head(f.b), "fetch 失败不得改 HEAD/工作区");
            assertUnchanged("B-11 fetch 失败后工作区", before, worktreeSnap(f.b));
            assertTrue(stashList(f.b).isEmpty(), "fetch 失败不得创建 stash");
            assertTrue(readPushLog(f.pushLog).isEmpty(), "fetch 失败不得 push");
        } finally {
            Files.move(offline, f.bare);
        }
        // 恢复后应可正常判定
        SyncResult ok = svc.startSync(SyncOptions.DEFAULT);
        log("recovered: state=" + ok.state + " outcome=" + ok.outcome + " error=" + ok.errorCode);
        assertEquals(SyncState.UP_TO_DATE_CLEAN, ok.state);
        assertEquals(SyncOutcome.NO_OP, ok.outcome);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-12: worldActive=true → 全部 mutating 拒绝
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-12 worldActive=true → startSync/autoPush/pushPending/init 全部拒绝且零改动；status 可用")
    void b12_worldActiveBlocksAllMutations() {
        requireTestRoot();
        Fixture f = fixture("b12");
        SyncService svc = service(f, f.b);
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-IN-WORLD\n");
        writeText(f.b.resolve("本地标记.txt"), "marker\n");
        svc.setWorldActive(true);
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        int commitsBefore = commitCount(f.b);

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("worldActive startSync: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed + " msg=" + r.message);
        // CONTRACT §5：worldActive==true → BLOCKED_WORLD_OPEN / WORLD_OPEN（对全部 mutating）；未强制 state 必须为判定值，
        // 实现选择 state=ERROR（errorCode!=NONE）且零写入是契约允许的“被拒绝”表达，故两者都接受。
        assertTrue(r.state == SyncState.ERROR || r.state == SyncState.BEHIND_DIRTY,
                "worldActive 下 startSync 应被拒绝（ERROR/WORLD_OPEN）或如实判定 BEHIND_DIRTY，实际: " + r.state);
        assertEquals(SyncOutcome.BLOCKED_WORLD_OPEN, r.outcome);
        assertEquals(SyncErrorCode.WORLD_OPEN, r.errorCode);
        assertFalse(r.enterWorldAllowed);

        PushResult push = svc.autoPush();
        log("worldActive autoPush: success=" + push.success + " error=" + push.errorCode + " commits=" + push.commitsCreated + " msg=" + push.message);
        assertFalse(push.success);
        assertEquals(SyncErrorCode.WORLD_OPEN, push.errorCode);
        assertEquals(0, push.commitsCreated);
        assertFalse(push.noChanges);

        SyncException ex = assertThrows(SyncException.class, svc::pushPending, "worldActive 时 pushPending 应抛 SyncException");
        log("worldActive pushPending: code=" + ex.code + " msg=" + ex.getMessage());
        assertEquals(SyncErrorCode.WORLD_OPEN, ex.code);

        InitResult init = svc.initManagedSave();
        log("worldActive init: success=" + init.success + " error=" + init.errorCode + " msg=" + init.message);
        assertFalse(init.success);
        assertEquals(SyncErrorCode.WORLD_OPEN, init.errorCode);

        assertEquals(headBefore, head(f.b), "worldActive 下 HEAD 不得变化");
        assertEquals(commitsBefore, commitCount(f.b), "worldActive 下不得产生提交");
        assertUnchanged("B-12 worldActive 期间工作区", before, worktreeSnap(f.b));
        assertTrue(stashList(f.b).isEmpty(), "worldActive 下不得 stash");
        assertTrue(readPushLog(f.pushLog).isEmpty(), "worldActive 下不得 push");
        assertEquals(f.base, remoteHead(f.bare, "main"));
        SyncStatus st = svc.status();
        log("worldActive status: state=" + st.state + " worldActive=" + st.worldActive + " dirty=" + st.dirty);
        assertTrue(st.worldActive);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, st.state, "worldActive 不阻止只读 status");

        // 退出世界后清标志 → 正常 autoPush 成功提交
        svc.setWorldActive(false);
        PushResult push2 = svc.autoPush();
        log("after worldActive=false autoPush: success=" + push2.success + " commits=" + push2.commitsCreated + " error=" + push2.errorCode);
        assertTrue(push2.success, "退出世界后 autoPush 应成功: " + push2.message);
        assertEquals(head(f.b), remoteHead(f.bare, "main"));
        assertClean(f.b);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-13: session.lock 被占 → 拒绝写
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-13 session.lock 被占用 → startSync BLOCKED_WORLD_OPEN/SESSION_LOCK_HELD；autoPush 等待后拒绝；释放后恢复")
    void b13_sessionLockHeldBlocks() throws Exception {
        requireTestRoot();
        Fixture f = fixture("b13");
        SyncService svc = service(f, f.b);
        writeText(f.b.resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        writeText(f.b.resolve("本地标记.txt"), "marker\n");
        Path lockFile = f.b.resolve("session.lock");
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock held = ch.lock()) {
            Map<String, String> before = worktreeSnap(f.b);
            String headBefore = head(f.b);
            int commitsBefore = commitCount(f.b);

            SyncResult r = svc.startSync(SyncOptions.DEFAULT);
            log("locked startSync: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " enter=" + r.enterWorldAllowed + " msg=" + r.message);
            assertEquals(SyncOutcome.BLOCKED_WORLD_OPEN, r.outcome, "session.lock 被占应阻止启动同步");
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, r.errorCode);
            assertFalse(r.enterWorldAllowed);
            assertEquals(headBefore, head(f.b), "锁被占时不得改 HEAD");
            assertUnchanged("B-13 锁被占时工作区", before, worktreeSnap(f.b));
            assertTrue(stashList(f.b).isEmpty());
            assertTrue(readPushLog(f.pushLog).isEmpty());

            long started = System.nanoTime();
            PushResult push = svc.autoPush();
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            log("locked autoPush: success=" + push.success + " error=" + push.errorCode + " commits=" + push.commitsCreated + " elapsedMs=" + elapsedMs + " msg=" + push.message);
            assertFalse(push.success);
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, push.errorCode);
            assertEquals(0, push.commitsCreated);
            assertTrue(elapsedMs >= 300, "autoPush 应在 lockWaitMillis 内等待后超时（实际 " + elapsedMs + "ms）");
            assertEquals(headBefore, head(f.b), "锁被占时 autoPush 不得提交");
            assertEquals(commitsBefore, commitCount(f.b));
            assertUnchanged("B-13 锁被占时 autoPush 后工作区", before, worktreeSnap(f.b));
            assertTrue(readPushLog(f.pushLog).isEmpty());

            SyncException ex = assertThrows(SyncException.class, svc::pushPending, "锁被占时 pushPending 应抛 SyncException");
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, ex.code);
        }
        // 锁释放后：startSync 正常（本地 dirty → NEEDS_CONFIRM），autoPush 可提交并推送
        SyncResult after = svc.startSync(SyncOptions.DEFAULT);
        log("after unlock startSync: state=" + after.state + " outcome=" + after.outcome + " error=" + after.errorCode);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, after.state);
        assertEquals(SyncOutcome.NEEDS_CONFIRM, after.outcome);
        PushResult push2 = svc.autoPush();
        log("after unlock autoPush: success=" + push2.success + " commits=" + push2.commitsCreated + " error=" + push2.errorCode);
        assertTrue(push2.success, "解锁后 autoPush 应成功: " + push2.message);
        assertEquals(head(f.b), remoteHead(f.bare, "main"));
        assertClean(f.b);
        svc.close();
    }

    // ------------------------------------------------------------------
    // B-14: 非受管/公开仓拒绝所有 mutating 操作 + 零写
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-14 非受管（无.git/其他远程/公开仓）拒绝 startSync/autoPush/pushPending/init，且仓库零写入")
    void b14_nonManagedRefusedAllOperations() {
        requireTestRoot();
        Fixture f = fixture("b14");
        Path saves = f.caseDir.resolve("saves");
        Path bare = f.bare;
        // 1) 无 .git
        Path noGit = saves.resolve("无git存档");
        writeText(noGit.resolve("level.dat"), "no-git\n");
        // 2) 其他远程（非 allowlist）
        Path otherRepo = saves.resolve("其他仓库");
        initRepo(otherRepo, "main");
        writeText(otherRepo.resolve("level.dat"), "other\n");
        commitAll(otherRepo, "seed other");
        gitOk(otherRepo, "remote", "add", "origin", "https://github.com/Someone/OtherSave.git");
        // 3) 公开模组仓（命中 allowlist 但默认禁写）
        Path publicRepo = saves.resolve("公开仓");
        initRepo(publicRepo, "main");
        writeText(publicRepo.resolve("level.dat"), "public\n");
        commitAll(publicRepo, "seed public");
        gitOk(publicRepo, "remote", "add", "origin", PUBLIC);
        // 4) 有 .git 但 origin pushurl 越界
        Path badPush = saves.resolve("pushurl越界");
        initRepo(badPush, "main");
        writeText(badPush.resolve("level.dat"), "bad-push\n");
        commitAll(badPush, "seed badpush");
        gitOk(badPush, "remote", "add", "origin", bare.toString());
        gitOk(badPush, "remote", "set-url", "--push", "origin", "https://github.com/Someone/OtherSave.git");

        // 1) 无 .git
        Map<String, String> snapNoGit = snapshot(noGit);
        SyncConfig cfgNoGit = baseConfig(noGit, List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false);
        SyncService svcNoGit = new SyncService(cfgNoGit);
        SyncResult r1 = svcNoGit.startSync(SyncOptions.DEFAULT);
        log("noGit startSync: state=" + r1.state + " outcome=" + r1.outcome + " error=" + r1.errorCode + " msg=" + r1.message);
        assertEquals(SyncErrorCode.NOT_A_REPOSITORY, r1.errorCode);
        assertFalse(r1.enterWorldAllowed);
        PushResult p1 = svcNoGit.autoPush();
        assertEquals(SyncErrorCode.NOT_A_REPOSITORY, p1.errorCode, "autoPush 无.git 应拒绝");
        assertFalse(p1.success);
        SyncException e1 = assertThrows(SyncException.class, svcNoGit::pushPending);
        assertEquals(SyncErrorCode.NOT_A_REPOSITORY, e1.code);
        InitResult i1 = svcNoGit.initManagedSave();
        assertEquals(SyncErrorCode.NOT_A_REPOSITORY, i1.errorCode, "无.git 不得自动 git init");
        assertFalse(i1.success);
        assertUnchanged("无.git 存档（含不得创建 .git）", snapNoGit, snapshot(noGit));
        assertFalse(Files.exists(noGit.resolve(".git")), "对无 .git 存档调用任何操作都不得创建 .git");
        svcNoGit.close();

        // 2) 其他远程
        Map<String, String> snapOther = snapshot(otherRepo);
        SyncService svcOther = new SyncService(baseConfig(otherRepo, List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false));
        SyncResult r2 = svcOther.startSync(SyncOptions.DEFAULT);
        log("other startSync: state=" + r2.state + " outcome=" + r2.outcome + " error=" + r2.errorCode + " msg=" + r2.message);
        assertEquals(SyncOutcome.REFUSED_NOT_MANAGED, r2.outcome);
        assertEquals(SyncErrorCode.NOT_MANAGED, r2.errorCode);
        assertFalse(r2.enterWorldAllowed);
        PushResult p2 = svcOther.autoPush();
        assertEquals(SyncErrorCode.NOT_MANAGED, p2.errorCode);
        assertFalse(p2.success);
        SyncException e2 = assertThrows(SyncException.class, svcOther::pushPending);
        assertEquals(SyncErrorCode.NOT_MANAGED, e2.code);
        InitResult i2 = svcOther.initManagedSave();
        assertEquals(SyncErrorCode.NOT_MANAGED, i2.errorCode);
        assertUnchanged("其他远程存档（含 .git 全部文件）", snapOther, snapshot(otherRepo));
        assertTrue(readPushLog(f.pushLog).isEmpty(), "其他远程不得 push");
        svcOther.close();

        // 3) 公开模组仓
        Map<String, String> snapPublic = snapshot(publicRepo);
        SyncService svcPublic = new SyncService(baseConfig(publicRepo, List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false));
        SyncResult r3 = svcPublic.startSync(SyncOptions.DEFAULT);
        log("public startSync: state=" + r3.state + " outcome=" + r3.outcome + " error=" + r3.errorCode + " msg=" + r3.message);
        assertEquals(SyncOutcome.REFUSED_PUSH_BLOCKED, r3.outcome);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, r3.errorCode);
        assertFalse(r3.enterWorldAllowed);
        PushResult p3 = svcPublic.autoPush();
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, p3.errorCode);
        assertFalse(p3.success);
        SyncException e3 = assertThrows(SyncException.class, svcPublic::pushPending);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, e3.code);
        InitResult i3 = svcPublic.initManagedSave();
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, i3.errorCode);
        assertUnchanged("公开仓存档（含 .git 全部文件）", snapPublic, snapshot(publicRepo));
        assertEquals(f.base, remoteHead(f.bare, "main"), "公开仓/其他存档操作不得影响本地 bare");
        svcPublic.close();

        // 4) pushurl 越界
        Map<String, String> snapBadPush = snapshot(badPush);
        SyncService svcBad = new SyncService(baseConfig(badPush, List.of(bare.toString(), PUBLIC), List.of(PUBLIC), false));
        SyncResult r4 = svcBad.startSync(SyncOptions.DEFAULT);
        log("badpush startSync: state=" + r4.state + " outcome=" + r4.outcome + " error=" + r4.errorCode + " msg=" + r4.message);
        assertEquals(SyncOutcome.REFUSED_NOT_MANAGED, r4.outcome);
        assertEquals(SyncErrorCode.NOT_MANAGED, r4.errorCode);
        assertUnchanged("pushurl 越界存档（含 .git 全部文件）", snapBadPush, snapshot(badPush));
        svcBad.close();
    }

    // ------------------------------------------------------------------
    // B-15: config.remote 不匹配 → 拒绝
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-15 config.remote 与实际 origin 不一致 → REFUSED_NOT_MANAGED/NOT_MANAGED，零改动")
    void b15_configRemoteMismatchRefused() {
        requireTestRoot();
        Fixture f = fixture("b15");
        SyncConfig cfg = SyncConfig.builder(f.b)
                .branch("main")
                .remote("https://github.com/ExampleOrg/SharedSave.git")
                .allowedRemotes(List.of(f.bare.toString(), PUBLIC, "https://github.com/ExampleOrg/SharedSave.git"))
                .pushBlockedRemotes(List.of(PUBLIC))
                .tokenSupplier(null)
                .authorName("Acceptance SUT")
                .authorEmail("sut@localhost")
                .gitTimeoutSeconds(60)
                .fetchTimeoutSeconds(60)
                .pushTimeoutSeconds(120)
                .lockWaitMillis(500)
                .build();
        Map<String, String> before = worktreeSnap(f.b);
        String headBefore = head(f.b);
        SyncService svc = new SyncService(cfg);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        log("mismatch: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode + " msg=" + r.message);
        assertEquals(SyncOutcome.REFUSED_NOT_MANAGED, r.outcome);
        assertEquals(SyncErrorCode.NOT_MANAGED, r.errorCode);
        assertFalse(r.enterWorldAllowed);
        assertEquals(headBefore, head(f.b));
        assertUnchanged("B-15 config.remote 不一致时工作区", before, worktreeSnap(f.b));
        assertTrue(readPushLog(f.pushLog).isEmpty());
        svc.close();
    }

    // ==================================================================
    // 夹具与辅助
    // ==================================================================

    private static final class Fixture {
        Path caseDir;
        Path bare;
        Path seed;
        Path a;
        Path b;
        Path pushLog;
        Path limitFile;
        Path rejectLog;
        String base;
    }

    private Fixture fixture(String name) {
        Fixture f = new Fixture();
        f.caseDir = freshCase("state", name);
        f.bare = f.caseDir.resolve("remote.git");
        f.pushLog = f.caseDir.resolve("push-log.txt");
        f.limitFile = f.caseDir.resolve("push-limit.txt");
        f.rejectLog = f.caseDir.resolve("push-reject-log.txt");
        initBare(f.bare);
        installUpdateHook(f.bare, f.pushLog, f.limitFile, f.rejectLog);
        f.seed = f.caseDir.resolve("seed");
        initRepo(f.seed, "main");
        writeText(f.seed.resolve("level.dat"), "base-level\n");
        writeText(f.seed.resolve("region/r.0.0.mca"), "base-region\n");
        writeText(f.seed.resolve("playerdata/p.dat"), "base-player\n");
        writeText(f.seed.resolve("notes.txt"), "line1\nline2\nline3\n");
        f.base = commitAll(f.seed, "seed: base save");
        gitOk(f.seed, "remote", "add", "origin", f.bare.toString());
        pushBranch(f.seed, f.bare, "main");
        f.a = f.caseDir.resolve("device-a");
        f.b = f.caseDir.resolve("device-b");
        cloneRepo(f.bare, f.a);
        cloneRepo(f.bare, f.b);
        clearFile(f.pushLog);
        clearFile(f.rejectLog);
        log("fixture " + name + " built: base=" + f.base + " bare=" + f.bare);
        return f;
    }

    private static SyncConfig baseConfig(Path repo, List<String> allowed, List<String> blocked, boolean allowPublic) {
        return SyncConfig.builder(repo)
                .branch("main")
                .allowedRemotes(allowed)
                .pushBlockedRemotes(blocked)
                .allowPublicRemoteSync(allowPublic)
                .tokenSupplier(null)
                .authorName("Acceptance SUT")
                .authorEmail("sut@localhost")
                .chunkThresholdBytes(40L * 1024 * 1024)
                .chunkSizeBytes(20L * 1024 * 1024)
                .pushBatchBytes(32L * 1024 * 1024)
                .pushBatchMaxFiles(50)
                .gitTimeoutSeconds(60)
                .fetchTimeoutSeconds(60)
                .pushTimeoutSeconds(180)
                .lockWaitMillis(600)
                .build();
    }

    private static SyncService service(Fixture f, Path repo) {
        SyncService svc = new SyncService(baseConfig(repo, List.of(f.bare.toString()), List.of(), false));
        log("service created for " + repo.getFileName() + " with allowedRemotes=[" + f.bare + "]");
        return svc;
    }

    private static Map<String, String> worktreeSnap(Path repo) {
        // .git 目录内的元数据（index/exclude/session.lock 探测）允许变化；工作区文件必须可比对
        return snapshot(repo, ".git/", "session.lock");
    }

    private static String readOrNull(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file) : null;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int commitCount(Path repo) {
        return Integer.parseInt(gitOk(repo, "rev-list", "--count", "HEAD"));
    }

    private static int gitCommits(Path bare) {
        return Integer.parseInt(gitOk(bare, "rev-list", "--count", "refs/heads/main"));
    }

    /** 校验 push 记录是连续 fast-forward 链：first.old==base，逐条 old==上一条 new，最后 new==finalHead。 */
    private static void assertPushChain(List<String[]> pushes, String base, String finalHead, String what) {
        assertFalse(pushes.isEmpty(), what + ": push 记录不应为空");
        String expectedOld = base;
        for (int i = 0; i < pushes.size(); i++) {
            String[] p = pushes.get(i);
            assertEquals(3, p.length, what + " 第 " + (i + 1) + " 条 push 记录格式应为 old new ref");
            assertEquals("refs/heads/main", p[2], what + " push 应推 main 分支");
            assertEquals(expectedOld, p[0], what + " 第 " + (i + 1) + " 次 push 的 old 必须等于上一次 new（连续 ff）");
            assertFalse(p[1].matches("0+"), what + " 第 " + (i + 1) + " 次 push 不应创建空对象");
            expectedOld = p[1];
            log(what + " push[" + (i + 1) + "]: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8) + " " + p[2]);
        }
        assertEquals(finalHead, expectedOld, what + " 最后一次 push 的 new 应为最终本地 HEAD");
    }
}
