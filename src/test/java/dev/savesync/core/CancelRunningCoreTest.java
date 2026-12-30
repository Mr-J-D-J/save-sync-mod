package dev.savesync.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static dev.savesync.core.CoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SyncService#cancelRunning()} 的集成测试：用 bare 仓库的 slow {@code pre-receive} hook
 * 让 push 可复现地阻塞，取消后应尽快中断 Git 子进程/等待，返回 CANCELLED，保留本地提交；
 * 取消<b>不</b>永久关闭服务——同一 {@link SyncService}、同一 worker 线程随后可重试成功。
 *
 * <p>需要 POSIX shell（Git for Windows 自带 Git Bash / Linux sh）；hook 用 {@code sleep 4} 制造窗口，
 * 并在启动/结束写标记文件，避免时序竞态。</p>
 */
class CancelRunningCoreTest {
    /** slow hook 每次阻塞秒数（足够测试线程观察 started 并调用 cancelRunning）。 */
    private static final int SLOW_SECONDS = 4;

    private Path caseDir;
    private ExecutorService worker;
    private Fixture f;

    @AfterEach
    void cleanup() {
        if (worker != null) {
            worker.shutdownNow();
            worker = null;
        }
        deleteTree(caseDir);
        caseDir = null;
        f = null;
    }

    private SyncService fixture(String name) {
        f = CoreTestSupport.fixture(name);
        caseDir = f.caseDir();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "savesync-cancel-test-worker");
            t.setDaemon(true);
            return t;
        });
        return new SyncService(config(f.b(), f.bare()).build());
    }

    /** 安装 pre-receive hook：存在 slow.flag 时写 slow.started → sleep → 写 slow.finished → exit 1（拒绝，不改远端）。 */
    private void installSlowPreReceive() {
        Path hook = f.bare().resolve("hooks").resolve("pre-receive");
        String script = "#!/bin/sh\n"
                + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "if [ -f \"$BASE/slow.flag\" ]; then\n"
                + "  touch \"$BASE/slow.started\"\n"
                + "  sleep " + SLOW_SECONDS + "\n"
                + "  touch \"$BASE/slow.finished\"\n"
                + "  echo \"cancel-test-hook: slow reject\" >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "exit 0\n";
        write(hook, script);
        makeExecutable(hook);
    }

    private void startSlow() {
        try {
            Files.deleteIfExists(f.bare().resolve("slow.started"));
            Files.deleteIfExists(f.bare().resolve("slow.finished"));
            write(f.bare().resolve("slow.flag"), "1");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 取消后的收尾：现在 cancelRunning 会强杀整棵 git 进程树（git push → receive-pack → hook sh → sleep），
     * 因此 slow pre-receive hook <b>不会</b>跑完（不应出现 slow.finished）；短暂确认后移除 slow.flag 以便同一
     * service/线程立即重试（tree-kill 已等待整棵树退出，无需等 sleep 原时长）。
     */
    private void waitSlowFinished() {
        try {
            Thread.sleep(350L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertFalse(Files.exists(f.bare().resolve("slow.finished")),
                "取消应终止 hook 进程树：slow pre-receive 不得跑完（不应留下 slow.finished）");
        try {
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            Files.deleteIfExists(f.bare().resolve("slow.started"));
            Files.deleteIfExists(f.bare().resolve("slow.finished"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean waitFor(Path marker, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(marker)) {
                return true;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return Files.exists(marker);
    }

    /** 在调用线程（worker）里跑一个会阻塞的 startSync；主线程等 slow.started 后 cancelRunning。 */
    @Test
    void cancelDuringStartSyncAhead_returnsAheadPendingCancelled_thenSameServiceAndThreadRetrySucceeds() throws Exception {
        SyncService svc = fixture("cancel-start");
        String base = remoteHead(f.bare(), "main");
        write(f.b().resolve("ahead.txt"), "ahead-change\n");
        gitOk(f.b(), "add", "-A");
        gitOk(f.b(), "commit", "-q", "-m", "local ahead commit");
        String local = head(f.b());
        installSlowPreReceive();
        startSlow();

        Future<SyncResult> fut = worker.submit(() -> svc.startSync(SyncOptions.DEFAULT));
        assertTrue(waitFor(f.bare().resolve("slow.started"), 20_000L), "startSync 的补推应进入 slow pre-receive hook");
        assertTrue(svc.cancelRunning(), "有运行中操作时 cancelRunning 应返回 true");
        SyncResult r = fut.get(20, TimeUnit.SECONDS);

        assertEquals(SyncState.AHEAD, r.state, "动作前状态仍为 AHEAD");
        assertEquals(SyncOutcome.AHEAD_PENDING, r.outcome, "补推被取消应 AHEAD_PENDING: " + r.message);
        assertEquals(SyncErrorCode.CANCELLED, r.errorCode, "错误码应为 CANCELLED: " + r.message);
        assertTrue(r.pendingCommits >= 1, "应报告仍有未推提交");
        assertTrue(r.enterWorldAllowed, "本地提交最新且完整，应允许进入（提示补推未完成）");
        assertEquals(local, head(f.b()), "取消不得改变本地 HEAD/提交");
        assertEquals(base, remoteHead(f.bare(), "main"), "被取消的 push 不得更新远端");
        assertFalse(svc.isClosed(), "cancelRunning 不得永久关闭服务");

        waitSlowFinished();
        // 同一 service、同一 worker 线程重试：中断标记应已被清理，直接补推成功。
        Future<SyncResult> retry = worker.submit(() -> svc.startSync(SyncOptions.DEFAULT));
        SyncResult r2 = retry.get(30, TimeUnit.SECONDS);
        assertEquals(SyncState.AHEAD, r2.state);
        assertEquals(SyncOutcome.AHEAD_PUSHED, r2.outcome, "重试应补推成功（同线程不被旧 interrupt 干扰）: " + r2.message);
        assertEquals(SyncErrorCode.NONE, r2.errorCode);
        assertEquals(0, r2.pendingCommits);
        assertEquals(local, remoteHead(f.bare(), "main"));
        assertEquals(local, head(f.b()));
        assertEquals("ahead-change\n", gitRaw(f.bare(), "show", "refs/heads/main:ahead.txt"));
        assertFalse(svc.cancelRunning(), "无运行中操作时 cancelRunning 应返回 false");
        svc.close();
    }

    @Test
    void cancelDuringAutoPush_keepsLocalCommit_thenRetryPushesPendingAndSucceeds() throws Exception {
        SyncService svc = fixture("cancel-autopush");
        String base = remoteHead(f.bare(), "main");
        write(f.b().resolve("new.txt"), "new-content\n");
        write(f.b().resolve("中文目录/文件.txt"), "中文内容\n");
        installSlowPreReceive();
        startSlow();

        Future<PushResult> fut = worker.submit(() -> svc.autoPush());
        assertTrue(waitFor(f.bare().resolve("slow.started"), 20_000L), "autoPush 的 push 应进入 slow pre-receive hook");
        assertTrue(svc.cancelRunning(), "有运行中 autoPush 时 cancelRunning 应返回 true");
        PushResult r = fut.get(20, TimeUnit.SECONDS);

        assertFalse(r.success, "被取消的 autoPush 不得报告成功");
        assertEquals(SyncErrorCode.CANCELLED, r.errorCode);
        assertTrue(r.commitsCreated >= 1, "取消前已创建的本地提交必须保留并计数: " + r.commitsCreated);
        assertEquals(0, r.pendingPushed, "被取消的 push 不计入已推");
        assertTrue(r.pendingRemaining >= 1, "错误被取消后仍有待推本地提交");
        String localAfterCancel = head(f.b());
        assertNotEquals(base, localAfterCancel, "本地 commit 应已创建");
        assertEquals(base, remoteHead(f.bare(), "main"), "远端不得被取消的 push 更新");
        assertTrue(Files.exists(f.b().resolve("new.txt")), "工作区文件不得丢失");
        assertTrue(Files.exists(f.b().resolve("中文目录/文件.txt")));
        assertFalse(svc.isClosed(), "cancelRunning 不得永久关闭服务");

        waitSlowFinished();
        // 同一 service + 同一 worker 线程重试：先补推遗留 commit，再判定无新变化 → 成功。
        Future<PushResult> retry = worker.submit(() -> svc.autoPush());
        PushResult r2 = retry.get(30, TimeUnit.SECONDS);
        assertTrue(r2.success, "取消后重试 autoPush 应成功: " + r2.message);
        assertEquals(SyncErrorCode.NONE, r2.errorCode);
        assertTrue(r2.pendingPushed >= 1, "重试应先补推取消时保留的本地提交");
        assertEquals(0, r2.pendingRemaining);
        assertEquals(localAfterCancel, head(f.b()), "重试不得重做/重建提交");
        assertEquals(localAfterCancel, remoteHead(f.bare(), "main"), "远端应到达本地提交");
        assertEquals("new-content\n", gitRaw(f.bare(), "show", "refs/heads/main:new.txt"));
        assertEquals("中文内容\n", gitRaw(f.bare(), "show", "refs/heads/main:中文目录/文件.txt"));
        assertEquals("", git(f.b(), "status", "--porcelain=v1", "--untracked-files=all").output().strip(), "重试后工作区应干净");
        svc.close();
    }

    @Test
    void cancelDuringPushPending_throwsSyncExceptionCancelled_thenRetrySucceeds() throws Exception {
        SyncService svc = fixture("cancel-pushpending");
        String base = remoteHead(f.bare(), "main");
        write(f.b().resolve("pending.txt"), "pending\n");
        gitOk(f.b(), "add", "-A");
        gitOk(f.b(), "commit", "-q", "-m", "local pending commit");
        String local = head(f.b());
        installSlowPreReceive();
        startSlow();

        Future<Integer> fut = worker.submit(svc::pushPending);
        assertTrue(waitFor(f.bare().resolve("slow.started"), 20_000L), "pushPending 应进入 slow pre-receive hook");
        assertTrue(svc.cancelRunning(), "有运行中 pushPending 时 cancelRunning 应返回 true");
        ExecutionException ee = assertThrows(ExecutionException.class, () -> fut.get(20, TimeUnit.SECONDS));
        Throwable cause = ee.getCause();
        assertTrue(cause instanceof SyncException, "pushPending 取消应按契约抛 SyncException，实际 " + cause);
        assertEquals(SyncErrorCode.CANCELLED, ((SyncException) cause).code);
        assertEquals(local, head(f.b()));
        assertEquals(base, remoteHead(f.bare(), "main"));

        waitSlowFinished();
        Future<Integer> retry = worker.submit(svc::pushPending);
        assertEquals(1, retry.get(30, TimeUnit.SECONDS), "重试 pushPending 应补推 1 个提交");
        assertEquals(local, remoteHead(f.bare(), "main"));
        assertFalse(svc.cancelRunning());
        svc.close();
    }

    @Test
    void cancelRunning_whenIdle_returnsFalse_andCloseStillPermanentlyShutsDown() {
        SyncService svc = fixture("cancel-idle");
        try {
            assertFalse(svc.cancelRunning(), "空闲时 cancelRunning 应返回 false");
            assertFalse(svc.cancelRunning(), "重复调用仍为 false 且无副作用");
            assertFalse(svc.isClosed());
            // 空闲取消后正常调用仍可工作（未被置位）。
            SyncResult ok = svc.startSync(SyncOptions.DEFAULT);
            assertEquals(SyncOutcome.NO_OP, ok.outcome, "空闲 cancelRunning 不应影响后续 startSync: " + ok.message);
            assertTrue(readPushLog(f.bare()).isEmpty());

            // close() 仍是永久关闭：之后调用返回 SHUTDOWN，cancelRunning 不再影响状态。
            svc.close();
            assertTrue(svc.isClosed());
            assertFalse(svc.cancelRunning(), "close 后无运行中操作 → false");
            SyncResult after = svc.startSync(SyncOptions.DEFAULT);
            assertEquals(SyncOutcome.ERROR, after.outcome);
            assertEquals(SyncErrorCode.SHUTDOWN, after.errorCode);
            PushResult pr = svc.autoPush();
            assertFalse(pr.success);
            assertEquals(SyncErrorCode.SHUTDOWN, pr.errorCode);
            SyncException ex = assertThrows(SyncException.class, svc::pushPending);
            assertEquals(SyncErrorCode.SHUTDOWN, ex.code);
        } finally {
            svc.close();
        }
    }
}
