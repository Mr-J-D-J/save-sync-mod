package dev.savesync.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static dev.savesync.core.CoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * core 状态机/安全策略集成测试（本地 bare 远端 + 两台设备克隆，独立 git CLI 作 oracle）。
 *
 * <p>覆盖 CONTRACT §4.3 决策表：UP_TO_DATE_CLEAN/DIRTY、BEHIND_CLEAN/DIRTY、HISTORY_MATCH、AHEAD、
 * DIVERGED、worldActive/session.lock 卫兵、非受管/公开仓/remote mismatch 拒绝；并验证
 * {@code status()} 不改写 {@code .git/index}（{@code GIT_OPTIONAL_LOCKS=0}）。</p>
 */
class StateMachineCoreTest {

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

    private static void assertClean(Path repo) {
        String porcelain = git(repo, "-c", "status.renames=false", "status", "--porcelain=v1",
                "--untracked-files=all").output().strip();
        assertEquals("", porcelain, "工作区应干净（git status --porcelain 为空）");
    }

    private static void assertPushLogChain(Fixture f, String base, String finalHead) {
        List<String[]> pushes = readPushLog(f.bare());
        assertFalse(pushes.isEmpty(), "应有 push 记录");
        String expectedOld = base;
        for (String[] p : pushes) {
            assertEquals(3, p.length, "push 记录应为 old new ref");
            assertEquals("refs/heads/main", p[2]);
            assertEquals(expectedOld, p[0], "每次 push 必须从上次 new 快进");
            expectedOld = p[1];
        }
        assertEquals(finalHead, expectedOld, "最后一次 push 的 new 应等于最终 HEAD");
    }

    @Test
    void upToDateClean_noOp_andStatusDoesNotRewriteIndex() {
        Fixture f = fixture("clean");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String base = head(f.b());
        // 制造 index stat 缓存失配：普通 `git status` 会顺手重写 .git/index（更新 stat cache）。
        ageThenTouch(f.b().resolve("notes.txt"), 60);
        String indexBefore = indexHash(f.b());
        Map<String, String> snap = snapshotWorktree(f.b());

        SyncStatus st = svc.status();
        assertEquals(SyncState.UP_TO_DATE_CLEAN, st.state, "status 应判 clean: " + st.message);
        assertEquals(SyncErrorCode.NONE, st.errorCode);
        assertTrue(st.managed);
        assertFalse(st.dirty);
        assertFalse(st.pushBlocked);
        assertEquals(base, st.localHead);
        assertEquals(base, st.remoteHead);
        assertFalse(st.sessionLocked);
        assertEquals(indexBefore, indexHash(f.b()), "status() 不得改写 .git/index（GIT_OPTIONAL_LOCKS=0）");

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.UP_TO_DATE_CLEAN, r.state);
        assertEquals(SyncOutcome.NO_OP, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed);
        assertFalse(r.dirty);
        assertFalse(r.behind);
        assertFalse(r.ahead);
        assertEquals(base, head(f.b()));
        assertEquals(base, remoteHead(f.bare(), "main"));
        assertEquals(snap, snapshotWorktree(f.b()), "NO_OP 不得改工作区文件");
        assertEquals(indexBefore, indexHash(f.b()), "clean startSync 也不得改写 .git/index");
        assertTrue(stashList(f.b()).isEmpty());
        assertTrue(readPushLog(f.bare()).isEmpty(), "NO_OP 不应 push");
        assertClean(f.b());
        svc.close();
    }

    @Test
    void upToDateDirty_defaultAskZeroChange_keepLocal_thenAutoPush_andForceOverwrite() {
        Fixture f = fixture("up-to-date-dirty");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String base = head(f.b());
        write(f.b().resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        write(f.b().resolve("本地标记.txt"), "本地标记-保留\n");
        Map<String, String> snap = snapshotWorktree(f.b());

        // 默认 ASK：NEEDS_CONFIRM 零改动。
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, r.state);
        assertEquals(SyncOutcome.NEEDS_CONFIRM, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.needsConfirmation());
        assertTrue(r.dirty);
        assertFalse(r.enterWorldAllowed);
        assertEquals(snap, snapshotWorktree(f.b()), "NEEDS_CONFIRM 不得改任何工作区文件");
        assertEquals(base, head(f.b()));
        assertTrue(stashList(f.b()).isEmpty());
        assertTrue(readPushLog(f.bare()).isEmpty(), "NEEDS_CONFIRM 不得 push");

        // KEEP_LOCAL：零改动但允许进入。
        SyncResult keep = svc.startSync(SyncOptions.of(DirtyDecision.KEEP_LOCAL));
        assertEquals(SyncOutcome.KEPT_LOCAL, keep.outcome);
        assertEquals(SyncErrorCode.NONE, keep.errorCode);
        assertTrue(keep.enterWorldAllowed);
        assertEquals(snap, snapshotWorktree(f.b()));
        assertEquals(base, head(f.b()));

        // autoPush：中文路径 + 修改后的 level.dat 都进提交并推送；远端树一致。
        PushResult p = svc.autoPush();
        assertTrue(p.success, "autoPush 应成功: " + p.message);
        assertEquals(SyncErrorCode.NONE, p.errorCode);
        assertEquals(0, p.pendingRemaining);
        assertTrue(p.commitsCreated >= 1);
        String head1 = head(f.b());
        assertEquals(head1, remoteHead(f.bare(), "main"));
        assertNotEquals(base, head1);
        assertEquals("base-level\nLOCAL-EDIT\n", gitRaw(f.bare(), "show", head1 + ":level.dat"));
        assertEquals("本地标记-保留\n", gitRaw(f.bare(), "show", head1 + ":本地标记.txt"));
        assertClean(f.b());

        // 再次 autoPush：noChanges、无新提交。
        PushResult again = svc.autoPush();
        assertTrue(again.success);
        assertTrue(again.noChanges);
        assertEquals(0, again.commitsCreated);
        assertEquals(head1, head(f.b()));

        // 显式 force 覆盖：UP_TO_DATE_DIRTY + force → OVERWRITTEN_LOCAL（唯一允许丢弃本地未提交改动的路径）。
        write(f.b().resolve("level.dat"), "base-level\nDISCARD-ME\n");
        SyncResult force = svc.startSync(SyncOptions.force());
        assertEquals(SyncState.UP_TO_DATE_DIRTY, force.state);
        assertEquals(SyncOutcome.OVERWRITTEN_LOCAL, force.outcome);
        assertEquals(SyncErrorCode.NONE, force.errorCode);
        assertTrue(force.enterWorldAllowed);
        assertEquals(head1, head(f.b()));
        assertEquals("base-level\nLOCAL-EDIT\n", read(f.b().resolve("level.dat")), "force 后应回到远端内容");
        assertClean(f.b());
        assertTrue(stashList(f.b()).isEmpty(), "OVERWRITE_LOCAL 不得留下 stash");
        svc.close();
    }

    @Test
    void behindClean_fastForward_noMergeCommit_noStash() {
        Fixture f = fixture("behind-clean");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String oldLocal = head(f.b());
        write(f.a().resolve("remote-new.txt"), "from-remote\n");
        write(f.a().resolve("region/r.0.0.mca"), "base-region\nREMOTE-EDIT\n");
        String remote = remoteCommit(f, "A: remote update");
        clearPushLog(f);

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.BEHIND_CLEAN, r.state, "应判 BEHIND_CLEAN: " + r.message);
        assertEquals(SyncOutcome.FAST_FORWARDED, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed);
        assertTrue(r.behind);
        assertFalse(r.dirty);
        assertEquals(oldLocal, r.localHead);
        assertEquals(remote, r.remoteHead);
        assertEquals(remote, head(f.b()));
        assertEquals(List.of(oldLocal), List.of(gitOk(f.b(), "rev-parse", "HEAD^")), "快进后父提交应为旧 HEAD");
        assertEquals(2, commitCount(f.b()), "本地历史应为 base + A（无 merge commit）");
        assertEquals("from-remote\n", read(f.b().resolve("remote-new.txt")));
        assertEquals("base-region\nREMOTE-EDIT\n", read(f.b().resolve("region/r.0.0.mca")));
        assertTrue(stashList(f.b()).isEmpty(), "快进不应创建 stash");
        assertTrue(readPushLog(f.bare()).isEmpty(), "快进不应 push");
        assertClean(f.b());
        svc.close();
    }

    @Test
    void behindDirty_defaultSafe_keepLocal_forceMerge_preservesEdits_thenAutoPush() {
        Fixture f = fixture("behind-dirty");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String oldLocal = head(f.b());
        write(f.b().resolve("level.dat"), "base-level\nLOCAL-EDIT\n");
        write(f.b().resolve("本地标记.txt"), "本地标记-保留\n");
        write(f.a().resolve("remote-new.txt"), "from-remote\n");
        write(f.a().resolve("region/r.0.0.mca"), "base-region\nREMOTE-EDIT\n");
        String remote = remoteCommit(f, "A: remote update");
        clearPushLog(f);
        Map<String, String> snap = snapshotWorktree(f.b());

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.BEHIND_DIRTY, r.state, "应判 BEHIND_DIRTY: " + r.message);
        assertEquals(SyncOutcome.NEEDS_CONFIRM, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertFalse(r.enterWorldAllowed);
        assertEquals(snap, snapshotWorktree(f.b()), "默认 NEEDS_CONFIRM 不得改工作区");
        assertEquals(oldLocal, head(f.b()));
        assertTrue(stashList(f.b()).isEmpty());

        SyncResult keep = svc.startSync(SyncOptions.of(DirtyDecision.KEEP_LOCAL));
        assertEquals(SyncOutcome.KEPT_LOCAL, keep.outcome);
        assertTrue(keep.enterWorldAllowed);
        assertEquals(oldLocal, head(f.b()));
        assertEquals(snap, snapshotWorktree(f.b()));

        SyncResult m = svc.startSync(SyncOptions.force());
        assertEquals(SyncState.BEHIND_DIRTY, m.state);
        assertEquals(SyncOutcome.FORCE_MERGED, m.outcome, "显式 force 应 FORCE_MERGED: " + m.message);
        assertEquals(SyncErrorCode.NONE, m.errorCode);
        assertTrue(m.enterWorldAllowed);
        assertTrue(m.stashCreated, "force 合并应创建 stash");
        assertNotNull(m.stashMessage);
        assertEquals(remote, head(f.b()), "force 合并后 HEAD 应为远端提交");
        assertEquals(remote, remoteHead(f.bare(), "main"), "startSync 不应 push");
        assertEquals("base-level\nLOCAL-EDIT\n", read(f.b().resolve("level.dat")), "本地非冲突修改应保留");
        assertEquals("本地标记-保留\n", read(f.b().resolve("本地标记.txt")), "未跟踪 marker 应保留");
        assertEquals("from-remote\n", read(f.b().resolve("remote-new.txt")), "远端新文件应到位");
        assertTrue(stashList(f.b()).isEmpty(), "成功 stash pop 后不应残留 stash");
        assertTrue(readPushLog(f.bare()).isEmpty(), "startSync 阶段不应 push");
        assertFalse(git(f.b(), "status", "--porcelain").output().isBlank(), "合并后仍有本地改动待 autoPush 提交");

        PushResult p = svc.autoPush();
        assertTrue(p.success, "autoPush 应成功: " + p.message);
        assertEquals(SyncErrorCode.NONE, p.errorCode);
        assertEquals(0, p.pendingRemaining);
        assertTrue(p.commitsCreated >= 1);
        String finalHead = head(f.b());
        assertEquals(finalHead, remoteHead(f.bare(), "main"), "远端应到达本地最终提交");
        assertPushLogChain(f, remote, finalHead);
        assertEquals("base-level\nLOCAL-EDIT\n", gitRaw(f.bare(), "show", "refs/heads/main:level.dat"));
        assertEquals("本地标记-保留\n", gitRaw(f.bare(), "show", "refs/heads/main:本地标记.txt"));
        assertEquals("from-remote\n", gitRaw(f.bare(), "show", "refs/heads/main:remote-new.txt"));
        assertClean(f.b());
        assertTrue(stashList(f.b()).isEmpty());
        svc.close();
    }

    @Test
    void behindDirty_forceMergeConflict_keepsStashAndLocalContent_noPush() {
        Fixture f = fixture("behind-dirty-conflict");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String localContent = "base-level\nLOCAL-CONFLICT-LINE\n";
        write(f.b().resolve("level.dat"), localContent);
        write(f.b().resolve("本地标记.txt"), "本地标记-冲突场景\n");
        write(f.a().resolve("level.dat"), "base-level\nREMOTE-CONFLICT-LINE\n");
        String remote = remoteCommit(f, "A: conflicting update");
        clearPushLog(f);
        int remoteCommitsBefore = commitCount(f.bare());

        SyncResult r = svc.startSync(SyncOptions.force());
        assertEquals(SyncState.BEHIND_DIRTY, r.state);
        assertEquals(SyncOutcome.ERROR, r.outcome, "stash pop 冲突必须明确失败，不得伪装成功");
        assertEquals(SyncErrorCode.STASH_CONFLICT, r.errorCode);
        assertFalse(r.enterWorldAllowed, "冲突后不得自动放行进入世界");
        assertTrue(r.stashCreated, "应报告已创建 stash");
        assertNotNull(r.stashMessage);
        assertTrue(r.message.contains("stash") || r.message.contains("冲突") || r.message.contains("手动"));

        List<String> stash = stashList(f.b());
        assertEquals(1, stash.size(), "冲突后 stash 必须保留");
        assertEquals(localContent, gitRaw(f.b(), "show", "stash@{0}:level.dat"),
                "stash 中必须保留本地修改原文（含尾换行）");
        assertTrue(git(f.b(), "stash", "show", "-p", "stash@{0}").output().contains("LOCAL-CONFLICT-LINE"));
        String conflicted = read(f.b().resolve("level.dat"));
        assertTrue(conflicted.contains("<<<<<<<") || conflicted.contains("LOCAL-CONFLICT-LINE"),
                "冲突后工作区应保留冲突标记/本地内容");
        assertEquals(remote, remoteHead(f.bare(), "main"), "冲突不得改写远端");
        assertEquals(remoteCommitsBefore, commitCount(f.bare()), "远端提交数不得变化");
        assertTrue(readPushLog(f.bare()).isEmpty(), "冲突场景不得 push");
        // 未跟踪 marker：磁盘或 stash^3 至少一处可恢复。
        boolean onDisk = Files.exists(f.b().resolve("本地标记.txt"));
        boolean inStash = git(f.b(), "show", "stash@{0}^3:本地标记.txt").exitCode() == 0;
        assertTrue(onDisk || inStash, "未跟踪 marker 不得丢失（磁盘或 stash^3 可恢复）");
        svc.close();
    }

    @Test
    void ahead_pushedOnStartup_andRejectedPushPendingThenRetry() throws Exception {
        Fixture f = fixture("ahead");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        String base = remoteHead(f.bare(), "main");
        write(f.b().resolve("local-ahead.txt"), "ahead-1\n");
        gitOk(f.b(), "add", "-A");
        gitOk(f.b(), "commit", "-q", "-m", "local ahead 1");
        String local1 = head(f.b());

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.AHEAD, r.state);
        assertEquals(SyncOutcome.AHEAD_PUSHED, r.outcome, "AHEAD 应补推成功: " + r.message);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed, "本地最新，应允许进入");
        assertEquals(local1, head(f.b()), "补推不得改变本地提交 SHA");
        assertEquals(local1, remoteHead(f.bare(), "main"), "远端应到达本地 HEAD");
        assertEquals(1, readPushLog(f.bare()).size(), "每个遗留提交一次 push");

        // 第二个本地提交；hook 拒绝 push → AHEAD_PENDING，保留本地提交，随后 pushPending 补推。
        write(f.b().resolve("local-ahead.txt"), "ahead-2\n");
        gitOk(f.b(), "add", "-A");
        gitOk(f.b(), "commit", "-q", "-m", "local ahead 2");
        String local2 = head(f.b());
        write(f.bare().resolve("reject.flag"), "1");
        clearPushLog(f);
        SyncResult pending = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.AHEAD, pending.state);
        assertEquals(SyncOutcome.AHEAD_PENDING, pending.outcome, "push 被拒应 AHEAD_PENDING: " + pending.message);
        assertTrue(pending.errorCode == SyncErrorCode.PUSH_FAILED || pending.errorCode == SyncErrorCode.NON_FAST_FORWARD,
                "错误码应分类为 push 失败/非快进，实际 " + pending.errorCode);
        assertTrue(pending.enterWorldAllowed, "本地提交仍在且最新，应允许进入（warning 提示补推未完成）");
        assertTrue(pending.pendingCommits >= 1);
        assertEquals(local2, head(f.b()), "本地提交必须完整保留");
        assertEquals(local1, remoteHead(f.bare(), "main"), "被拒时远端不得变化");
        assertTrue(pending.warnings.stream().anyMatch(w -> w.contains("补推")), "应有补推未完成 warning");
        assertTrue(stashList(f.b()).isEmpty());

        // 解除拒绝 → pushPending 补推；不重做提交。
        Files.deleteIfExists(f.bare().resolve("reject.flag"));
        clearPushLog(f);
        assertEquals(1, svc.pushPending(), "应补推 1 个遗留提交");
        assertEquals(local2, remoteHead(f.bare(), "main"));
        assertEquals(local2, head(f.b()));
        assertEquals("ahead-2\n", gitRaw(f.bare(), "show", "refs/heads/main:local-ahead.txt"));
        assertEquals(1, readPushLog(f.bare()).size(), "补推只 push 遗留提交，不产生新提交");
        assertEquals(base, gitOk(f.bare(), "rev-parse", "refs/heads/main~2"), "历史保持 base 起点");
        SyncStatus st = svc.status();
        assertEquals(SyncState.UP_TO_DATE_CLEAN, st.state);
        // startSync/pushPending 不写 .gitignore；首次 autoPush 会把受管 .gitignore 作为新文件提交（正常且必要）。
        PushResult first = svc.autoPush();
        assertTrue(first.success, "补推后首次 autoPush 应成功: " + first.message);
        assertEquals(0, first.pendingPushed, "遗留提交已由 pushPending 补推，不应重复");
        assertEquals(first.commitsCreated, first.batchesPushed);
        assertTrue(first.commitsCreated >= 1, "应提交受管 .gitignore（首次 autoPush）");
        String afterFirst = head(f.b());
        assertEquals(afterFirst, remoteHead(f.bare(), "main"));
        assertEquals("", git(f.b(), "status", "--porcelain=v1", "--untracked-files=all").output().strip());
        PushResult noop = svc.autoPush();
        assertTrue(noop.success && noop.noChanges && noop.commitsCreated == 0, "补推后 autoPush 应 noChanges");
        svc.close();
    }

    @Test
    void diverged_refusedForAllDecisions_zeroChange() {
        Fixture f = fixture("diverged");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        write(f.b().resolve("local-diverge.txt"), "local\n");
        gitOk(f.b(), "add", "-A");
        gitOk(f.b(), "commit", "-q", "-m", "B: local diverge");
        String localHead = head(f.b());
        write(f.a().resolve("remote-diverge.txt"), "remote\n");
        String remote = remoteCommit(f, "A: remote diverge");
        clearPushLog(f);
        Map<String, String> snap = snapshotWorktree(f.b());

        for (SyncOptions opt : List.of(SyncOptions.DEFAULT, SyncOptions.force(),
                SyncOptions.of(DirtyDecision.FORCE_MERGE), SyncOptions.of(DirtyDecision.OVERWRITE_LOCAL))) {
            SyncResult r = svc.startSync(opt);
            assertEquals(SyncState.DIVERGED, r.state);
            assertEquals(SyncOutcome.DIVERGED_REFUSED, r.outcome, "DIVERGED 任何决策都应拒绝: " + opt);
            assertEquals(SyncErrorCode.DIVERGED, r.errorCode);
            assertFalse(r.enterWorldAllowed);
            assertEquals(localHead, head(f.b()), "DIVERGED 不得 reset/merge");
            assertEquals(remote, remoteHead(f.bare(), "main"));
            assertEquals(snap, snapshotWorktree(f.b()), "DIVERGED 不得改工作区");
            assertTrue(stashList(f.b()).isEmpty());
        }
        assertTrue(readPushLog(f.bare()).isEmpty(), "DIVERGED 不得 push");
        svc.close();
    }

    @Test
    void historyMatch_keptLocal_evenWithForce() {
        Fixture f = fixture("history-match");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        // b 上提交 C1（改 notes.txt）并推送；a 快进到 C1 后提交 C2（新增文件）并推送。
        write(f.b().resolve("notes.txt"), "C1-notes\n");
        String c1 = commitAll(f.b(), "C1: notes change");
        pushBranch(f.b(), f.bare(), "main");
        gitOk(f.a(), "fetch", "-q", "origin");
        gitOk(f.a(), "merge", "-q", "--ff-only", "origin/main");
        write(f.a().resolve("remote-new.txt"), "from-C2\n");
        String c2 = commitAll(f.a(), "C2: remote new file");
        pushBranch(f.a(), f.bare(), "main");
        clearPushLog(f);
        // b 的工作区恢复成 C0 的树（notes.txt 原文）；C0 tree 在本地历史中 → matchesHistory。
        write(f.b().resolve("notes.txt"), "line1\nline2\nline3\n");
        Map<String, String> snap = snapshotWorktree(f.b());

        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncState.HISTORY_MATCH, r.state, "应为 HISTORY_MATCH: " + r.message);
        assertEquals(SyncOutcome.KEPT_LOCAL, r.outcome);
        assertEquals(SyncErrorCode.NONE, r.errorCode);
        assertTrue(r.enterWorldAllowed, "HISTORY_MATCH 默认提示但允许进入");
        assertTrue(r.matchesHistory);
        assertTrue(r.behind);
        assertTrue(r.dirty);
        assertEquals(c1, head(f.b()), "HISTORY_MATCH 不得 reset/覆盖");
        assertEquals(snap, snapshotWorktree(f.b()));
        assertEquals(c2, remoteHead(f.bare(), "main"));
        assertTrue(readPushLog(f.bare()).isEmpty());

        // force 对 HISTORY_MATCH 不产生强制动作。
        SyncResult forced = svc.startSync(SyncOptions.force());
        assertEquals(SyncState.HISTORY_MATCH, forced.state);
        assertEquals(SyncOutcome.KEPT_LOCAL, forced.outcome, "ASK+force 在 HISTORY_MATCH 上不强制");
        assertEquals(c1, head(f.b()));
        assertEquals(snap, snapshotWorktree(f.b()));
        assertTrue(stashList(f.b()).isEmpty());
        svc.close();
    }

    @Test
    void worldActiveAndSessionLock_blockAllMutations_statusStillWorks() throws Exception {
        Fixture f = fixture("guards");
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        write(f.b().resolve("level.dat"), "base-level\nLOCAL-IN-WORLD\n");
        write(f.b().resolve("本地标记.txt"), "marker\n");
        String headBefore = head(f.b());
        String remoteBefore = remoteHead(f.bare(), "main");
        Map<String, String> snap = snapshotWorktree(f.b());

        svc.setWorldActive(true);
        SyncResult r = svc.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncOutcome.BLOCKED_WORLD_OPEN, r.outcome);
        assertEquals(SyncErrorCode.WORLD_OPEN, r.errorCode);
        assertEquals(SyncState.ERROR, r.state, "卫兵在 fetch/evaluate 之前，状态未判定为 ERROR");
        assertFalse(r.enterWorldAllowed);
        PushResult p = svc.autoPush();
        assertFalse(p.success);
        assertEquals(SyncErrorCode.WORLD_OPEN, p.errorCode);
        assertEquals(0, p.commitsCreated);
        assertFalse(p.noChanges);
        SyncException ex = assertThrows(SyncException.class, svc::pushPending);
        assertEquals(SyncErrorCode.WORLD_OPEN, ex.code);
        InitResult init = svc.initManagedSave();
        assertFalse(init.success);
        assertEquals(SyncErrorCode.WORLD_OPEN, init.errorCode);
        assertEquals(headBefore, head(f.b()), "worldActive 下 HEAD 不得变化");
        assertEquals(remoteBefore, remoteHead(f.bare(), "main"));
        assertEquals(snap, snapshotWorktree(f.b()), "worldActive 下工作区不得变化");
        assertTrue(stashList(f.b()).isEmpty());
        assertTrue(readPushLog(f.bare()).isEmpty());
        SyncStatus st = svc.status();
        assertTrue(st.worldActive);
        assertEquals(SyncState.UP_TO_DATE_DIRTY, st.state, "worldActive 不阻止只读 status");
        svc.setWorldActive(false);

        // 同 JVM 持有 session.lock 独占锁 → 探测失败。
        try (FileChannel ch = FileChannel.open(f.b().resolve("session.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            SyncResult locked = svc.startSync(SyncOptions.DEFAULT);
            assertEquals(SyncOutcome.BLOCKED_WORLD_OPEN, locked.outcome);
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, locked.errorCode);
            assertFalse(locked.enterWorldAllowed);
            PushResult lp = svc.autoPush();
            assertFalse(lp.success);
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, lp.errorCode, "autoPush 应等待 lockWaitMillis 后拒绝");
            SyncException lex = assertThrows(SyncException.class, svc::pushPending);
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, lex.code);
            InitResult li = svc.initManagedSave();
            assertFalse(li.success);
            assertEquals(SyncErrorCode.SESSION_LOCK_HELD, li.errorCode);
            assertEquals(headBefore, head(f.b()));
            assertEquals(remoteBefore, remoteHead(f.bare(), "main"));
            assertEquals(snap, snapshotWorktree(f.b()));
            assertTrue(readPushLog(f.bare()).isEmpty());
        }

        // 释放锁后 autoPush 正常提交推送。
        PushResult ok = svc.autoPush();
        assertTrue(ok.success, "释放 session.lock 后 autoPush 应成功: " + ok.message);
        assertEquals(SyncErrorCode.NONE, ok.errorCode);
        assertEquals(0, ok.pendingRemaining);
        assertEquals(head(f.b()), remoteHead(f.bare(), "main"));
        assertEquals("base-level\nLOCAL-IN-WORLD\n", gitRaw(f.bare(), "show", "refs/heads/main:level.dat"));
        assertEquals("marker\n", gitRaw(f.bare(), "show", "refs/heads/main:本地标记.txt"));
        assertClean(f.b());
        svc.close();
    }

    @Test
    void nonManaged_publicBlocked_configRemoteMismatch_refusedWithoutWrites() throws Exception {
        Fixture f = fixture("policy");
        String headBefore = head(f.b());
        String remoteBefore = remoteHead(f.bare(), "main");
        Map<String, String> snap = snapshotWorktree(f.b());

        // 1) allowlist 不匹配 → REFUSED_NOT_MANAGED；所有 mutating 均拒绝。
        SyncService s1 = new SyncService(config(f.b(), f.bare())
                .allowedRemotes(List.of("https://github.com/Someone/Else.git")).build());
        SyncResult r1 = s1.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncOutcome.REFUSED_NOT_MANAGED, r1.outcome);
        assertEquals(SyncErrorCode.NOT_MANAGED, r1.errorCode);
        assertFalse(r1.managed);
        assertFalse(r1.enterWorldAllowed);
        PushResult p1 = s1.autoPush();
        assertFalse(p1.success);
        assertEquals(SyncErrorCode.NOT_MANAGED, p1.errorCode);
        assertEquals(SyncErrorCode.NOT_MANAGED, assertThrows(SyncException.class, s1::pushPending).code);
        InitResult i1 = s1.initManagedSave();
        assertFalse(i1.success);
        assertEquals(SyncErrorCode.NOT_MANAGED, i1.errorCode);
        assertEquals(headBefore, head(f.b()));
        assertEquals(remoteBefore, remoteHead(f.bare(), "main"));
        assertEquals(snap, snapshotWorktree(f.b()));

        // 2) config.remote 非 null 且与实际 fetch URL 不一致 → REFUSED_NOT_MANAGED。
        SyncService s2 = new SyncService(config(f.b(), f.bare())
                .remote("https://github.com/Mr-J-D-J/Structure-1.git").build());
        SyncResult r2 = s2.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncOutcome.REFUSED_NOT_MANAGED, r2.outcome);
        assertEquals(SyncErrorCode.NOT_MANAGED, r2.errorCode);
        assertEquals(snap, snapshotWorktree(f.b()));

        // 3) known-public 仓库（save-sync-mod）默认禁写：startSync/autoPush/pushPending/init 全部拒绝。
        String publicUrl = "https://github.com/Mr-J-D-J/save-sync-mod.git";
        gitOk(f.b(), "remote", "set-url", "origin", publicUrl);
        SyncService s3 = new SyncService(config(f.b(), f.bare())
                .allowedRemotes(List.of(publicUrl)).allowPublicRemoteSync(false).build());
        SyncResult r3 = s3.startSync(SyncOptions.DEFAULT);
        assertEquals(SyncOutcome.REFUSED_PUSH_BLOCKED, r3.outcome);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, r3.errorCode);
        assertTrue(r3.pushBlocked);
        assertFalse(r3.enterWorldAllowed);
        PushResult p3 = s3.autoPush();
        assertFalse(p3.success);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, p3.errorCode);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, assertThrows(SyncException.class, s3::pushPending).code);
        InitResult i3 = s3.initManagedSave();
        assertFalse(i3.success);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, i3.errorCode);
        SyncStatus st3 = s3.status();
        assertEquals(SyncState.ERROR, st3.state);
        assertEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, st3.errorCode);
        assertTrue(st3.pushBlocked);
        assertEquals(headBefore, head(f.b()));
        assertEquals(snap, snapshotWorktree(f.b()), "公开仓拒绝不得改工作区");
        assertTrue(readPushLog(f.bare()).isEmpty(), "禁写仓不得 push 到 bare");
        assertEquals(remoteBefore, remoteHead(f.bare(), "main"));

        // 4) 显式 allowPublicRemoteSync=true 且 public 在 allowlist、不在 pushBlocked → 策略放行（只用本地只读 status 验证，不触网）。
        SyncService s4 = new SyncService(config(f.b(), f.bare())
                .allowedRemotes(List.of(publicUrl)).allowPublicRemoteSync(true).build());
        SyncStatus st4 = s4.status();
        assertNotEquals(SyncErrorCode.PUSH_BLOCKED_PUBLIC_REPO, st4.errorCode, "显式放开后不应再命中公开仓禁写");
        assertFalse(st4.pushBlocked);
        assertTrue(st4.managed);
        assertEquals(SyncState.UP_TO_DATE_CLEAN, st4.state, "本地缓存的 origin/main==HEAD 应判 clean: " + st4.message);
        s1.close();
        s2.close();
        s3.close();
        s4.close();
        svcClose(s1, s2, s3, s4);
    }

    private static void svcClose(SyncService... services) {
        for (SyncService s : services) {
            s.close();
        }
    }
}
