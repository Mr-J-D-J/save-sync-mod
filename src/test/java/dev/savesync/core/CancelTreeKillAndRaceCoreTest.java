package dev.savesync.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static dev.savesync.core.CoreTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * E2E 实测 bug 回归：{@code cancelRunning()} 必须终止 git 进程<b>树</b>（{@code git push} → {@code git-receive-pack}
 * → {@code sh} hook → {@code sleep} 等后代），并在返回 CANCELLED 前对账远端真实状态；若推送已在实际完成，必须
 * 按成功报告（不能报 CANCELLED/0 已推而远端已更新）。
 *
 * <ul>
 *   <li>G-03 同型：pre-receive {@code sleep 5} 后 <b>exit 0（会接受推送）</b>；取消后等待超过 hook 时长 →
 *       远端 main 仍为 base、hook/sleep 进程均不存活、无残留进程、本地提交保留、未推数如实；随后重试补推成功。</li>
 *   <li>G-04 同型：post-receive {@code sleep 4}（远端 ref 已更新、push 尚未返回）时取消 → 对账发现远端已包含
 *       HEAD → 返回 success/NONE/pendingRemaining=0、remoteHead=localHead，并校正本地 origin 跟踪引用；
 *       延迟结束后远端不变；重试 autoPush 为 noChanges、pendingPushed=0、不新增 push 记录。</li>
 * </ul>
 */
class CancelTreeKillAndRaceCoreTest {
    private Path caseDir;
    private ExecutorService worker;

    @AfterEach
    void cleanup() {
        if (worker != null) {
            worker.shutdownNow();
            worker = null;
        }
        deleteTree(caseDir);
        caseDir = null;
    }

    private SyncService newService(String name) {
        Fixture f = CoreTestSupport.fixture(name);
        caseDir = f.caseDir();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "savesync-cancel-tree-worker");
            t.setDaemon(true);
            return t;
        });
        return new SyncService(config(f.b(), f.bare()).build());
    }

    private static Fixture fixtureFor(String name) {
        Fixture f = CoreTestSupport.fixture(name);
        return f;
    }

    private static void installPreReceiveSleepAccept(Fixture f, int sleepSeconds) {
        Path hook = f.bare().resolve("hooks").resolve("pre-receive");
        // sleep 用后台子进程并记录 pid：验证整棵进程树（sh + sleep）被杀。sleep 完 exit 0 → 若未被杀，远端会被更新。
        String script = "#!/bin/sh\n"
                + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "if [ -f \"$BASE/slow.flag\" ]; then\n"
                + "  echo $$ > \"$BASE/hook.pid\"\n"
                + "  touch \"$BASE/slow.started\"\n"
                + "  sleep " + sleepSeconds + " &\n"
                + "  SP=$!\n"
                + "  echo $SP > \"$BASE/sleep.pid\"\n"
                + "  wait $SP\n"
                + "  touch \"$BASE/slow.finished\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "exit 0\n";
        write(hook, script);
        makeExecutable(hook);
        try {
            Files.deleteIfExists(f.bare().resolve("slow.started"));
            Files.deleteIfExists(f.bare().resolve("slow.finished"));
            Files.deleteIfExists(f.bare().resolve("hook.pid"));
            Files.deleteIfExists(f.bare().resolve("sleep.pid"));
            Files.writeString(f.bare().resolve("slow.flag"), "1");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void installPostReceiveSleep(Fixture f, int sleepSeconds) {
        Path hook = f.bare().resolve("hooks").resolve("post-receive");
        String script = "#!/bin/sh\n"
                + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                + "if [ -f \"$BASE/slow.flag\" ]; then\n"
                + "  echo $$ > \"$BASE/post.pid\"\n"
                + "  touch \"$BASE/post.started\"\n"
                + "  sleep " + sleepSeconds + " &\n"
                + "  SP=$!\n"
                + "  echo $SP > \"$BASE/sleep.pid\"\n"
                + "  wait $SP\n"
                + "  touch \"$BASE/post.finished\"\n"
                + "fi\n"
                + "exit 0\n";
        write(hook, script);
        makeExecutable(hook);
        try {
            Files.deleteIfExists(f.bare().resolve("post.started"));
            Files.deleteIfExists(f.bare().resolve("post.finished"));
            Files.deleteIfExists(f.bare().resolve("post.pid"));
            Files.deleteIfExists(f.bare().resolve("sleep.pid"));
            Files.writeString(f.bare().resolve("slow.flag"), "1");
        } catch (IOException e) {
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
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return Files.exists(marker);
    }

    private static long readPid(Path file) {
        try {
            return Long.parseLong(read(file).trim());
        } catch (RuntimeException ex) {
            return -1L;
        }
    }

    private static boolean alive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static long lingeringProcessCount(String marker) {
        return ProcessHandle.allProcesses()
                .filter(h -> h.info().commandLine().map(c -> c.contains(marker)).orElse(false))
                .count();
    }

    @Test
    void cancelDuringSlowAcceptPreReceive_killsWholeProcessTree_remoteStaysBase_thenRetryPushes() throws Exception {
        Fixture f = fixtureFor("tree-kill-pre-receive");
        caseDir = f.caseDir();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "savesync-cancel-tree-worker");
            t.setDaemon(true);
            return t;
        });
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        long hookPid = -1;
        long sleepPid = -1;
        try {
            String base = remoteHead(f.bare(), "main");
            write(f.b().resolve("new.txt"), "must-be-committed-locally\n");
            installPreReceiveSleepAccept(f, 5);

            Future<PushResult> fut = worker.submit(() -> svc.autoPush());
            assertTrue(waitFor(f.bare().resolve("slow.started"), 25_000L), "push 应进入 slow pre-receive hook");
            hookPid = readPid(f.bare().resolve("hook.pid"));
            sleepPid = readPid(f.bare().resolve("sleep.pid"));
            // 注：Git for Windows 的 hook 由 MSYS sh 运行，脚本里的 $$/$! 是 MSYS pid，Windows ProcessHandle
            // 无法直接映射；这里用 slow.started 已出现 + 之后 slow.finished 不出现来判定 hook 存活/被杀。
            assertTrue(svc.cancelRunning(), "慢 push 运行中 cancelRunning 应返回 true");
            PushResult r = fut.get(20, TimeUnit.SECONDS);

            assertFalse(r.success, "取消且远端未更新时必须报失败");
            assertEquals(SyncErrorCode.CANCELLED, r.errorCode, "应为 CANCELLED: " + r.message);
            assertTrue(r.commitsCreated >= 1, "取消前已创建本地提交必须保留并计数");
            assertTrue(r.pendingRemaining >= 1, "未推提交应如实计数: " + r.pendingRemaining);
            String local = head(f.b());
            assertNotEquals(base, local, "本地提交应已创建");
            assertEquals(local, r.localHead, "结果 localHead 应等于本地 HEAD");
            assertEquals(base, r.remoteHead, "对账后 remoteHead 应为 base（远端未变）");
            assertEquals(base, remoteHead(f.bare(), "main"), "取消后远端 main 必须仍为 base");
            assertEquals(base, gitOk(f.b(), "rev-parse", "refs/remotes/origin/main"), "本地跟踪引用不得被未完成的推送更新");
            assertTrue(readPushLog(f.bare()).isEmpty(), "取消的 push 不应被远端接受（update hook 无记录）");
            assertTrue(Files.exists(f.b().resolve("new.txt")), "工作区/本地文件必须保留");

            // 等待超过 hook 的 sleep 时长：若进程树未被杀，hook 会 exit 0 并接受推送、更新远端。
            Thread.sleep(6500L);
            assertFalse(Files.exists(f.bare().resolve("slow.finished")), "hook 不应跑完（sh/sleep 进程树应被强杀）");
            assertEquals(base, remoteHead(f.bare(), "main"), "等待超过 hook 时长后远端 main 仍须为 base（不能事后被更新）");
            assertEquals(base, gitOk(f.b(), "rev-parse", "refs/remotes/origin/main"), "等待后本地跟踪引用仍须为 base");
            assertTrue(readPushLog(f.bare()).isEmpty(), "等待后仍不应有被接受的 push 记录");
            String token = f.caseDir().getFileName().toString();
            assertTrue(waitForNoLingering(token), "不应有命令行含夹具路径的残留 git/hook 进程: " + token);
            assertFalse(svc.isClosed(), "cancelRunning 不得永久关闭 service");

            // 解除慢 hook 后同一 service 重试：补推保留的本地提交，不重做提交。
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            PushResult retry = svc.autoPush();
            assertTrue(retry.success, "重试 autoPush 应成功: " + retry.message);
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertTrue(retry.pendingPushed >= 1, "重试应补推取消时保留的提交，实际 pendingPushed=" + retry.pendingPushed);
            assertEquals(0, retry.pendingRemaining);
            assertEquals(local, head(f.b()), "重试不得改写已创建的本地提交");
            assertEquals(local, remoteHead(f.bare(), "main"), "重试后远端应到达本地提交");
            assertEquals(1, readPushLog(f.bare()).size(), "重试后应恰好 1 次被接受的 push");
            assertEquals("must-be-committed-locally\n", gitRaw(f.bare(), "show", "refs/heads/main:new.txt"));
        } finally {
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            if (alive(hookPid)) {
                ProcessHandle.of(hookPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            if (alive(sleepPid)) {
                ProcessHandle.of(sleepPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            svc.close();
        }
    }

    private static boolean waitForNoLingering(String marker) {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (lingeringProcessCount(marker) == 0) {
                return true;
            }
            try {
                Thread.sleep(80L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return lingeringProcessCount(marker) == 0;
    }

    @Test
    void cancelDuringPostReceive_afterRemoteUpdated_reconcilesAsSuccess_thenRetryNoChangesNoExtraPush() throws Exception {
        Fixture f = fixtureFor("race-post-receive");
        caseDir = f.caseDir();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "savesync-cancel-race-worker");
            t.setDaemon(true);
            return t;
        });
        SyncService svc = new SyncService(config(f.b(), f.bare()).build());
        long postPid = -1;
        long sleepPid = -1;
        try {
            String base = remoteHead(f.bare(), "main");
            write(f.b().resolve("new.txt"), "pushed-before-cancel\n");
            installPostReceiveSleep(f, 4);

            Future<PushResult> fut = worker.submit(() -> svc.autoPush());
            assertTrue(waitFor(f.bare().resolve("post.started"), 25_000L), "push 应进入 slow post-receive（远端 ref 已更新）");
            postPid = readPid(f.bare().resolve("post.pid"));
            sleepPid = readPid(f.bare().resolve("sleep.pid"));
            // 等 update hook 记录（接受 push）& 远端 main 已更新，但 push 客户端仍被 post-receive 阻塞。
            assertTrue(waitFor(f.bare().resolve("push-log.txt"), 5000L), "update hook 应已记录被接受的 push");
            String local = head(f.b());
            assertNotEquals(base, local);
            assertEquals(local, remoteHead(f.bare(), "main"), "post-receive 阶段远端 main 应已更新为本地提交");
            assertTrue(svc.cancelRunning(), "post-receive 窗口内 cancelRunning 应返回 true");

            PushResult r = fut.get(25, TimeUnit.SECONDS);
            assertTrue(r.success, "取消到达时推送已实际完成（远端已包含 HEAD）→ 必须对账为成功，实际 error=" + r.errorCode
                    + " msg=" + r.message);
            assertEquals(SyncErrorCode.NONE, r.errorCode);
            assertEquals(0, r.pendingRemaining, "已对账为已推送 → 不得残留假 pending");
            assertEquals(local, r.localHead);
            assertEquals(local, r.remoteHead, "对账结果 remoteHead 应为远端实际 SHA");
            assertTrue(r.commitsCreated >= 1);
            assertTrue(r.batchesPushed >= 1, "已推批次数应按实际修正，实际 " + r.batchesPushed);
            assertEquals(local, head(f.b()));
            assertEquals(local, remoteHead(f.bare(), "main"));
            assertEquals(local, gitOk(f.b(), "rev-parse", "refs/remotes/origin/main"),
                    "对账后应把本地 origin 跟踪引用校正到远端实际 SHA（否则重试会误判 pending）");
            assertEquals(1, readPushLog(f.bare()).size(), "首批应仅 1 次 push 记录");

            // 等待超过 post-receive sleep：远端不应再变化；post/sleep 应已被杀。
            Thread.sleep(5000L);
            assertEquals(local, remoteHead(f.bare(), "main"), "等待后远端 main 应保持为本地提交");
            assertFalse(Files.exists(f.bare().resolve("post.finished")), "post-receive 不应跑完（进程树应被强杀）");

            // 重试 autoPush：origin 跟踪已校正且工作区干净 → noChanges，不重复推、不新增 push 记录。
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            PushResult retry = svc.autoPush();
            assertTrue(retry.success, "重试 autoPush 应成功: " + retry.message);
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertTrue(retry.noChanges, "对账+校正后重试应为 noChanges，实际 commits=" + retry.commitsCreated
                    + " pendingPushed=" + retry.pendingPushed + " msg=" + retry.message);
            assertEquals(0, retry.commitsCreated, "重试不得重做提交");
            assertEquals(0, retry.pendingPushed, "重试不得重复补推已对账提交");
            assertEquals(0, retry.pendingRemaining);
            assertEquals(local, head(f.b()));
            assertEquals(local, remoteHead(f.bare(), "main"));
            assertEquals(1, readPushLog(f.bare()).size(), "重试不得新增 push 记录（远端已包含该提交）");
        } finally {
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            if (alive(postPid)) {
                ProcessHandle.of(postPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            if (alive(sleepPid)) {
                ProcessHandle.of(sleepPid).ifPresent(ProcessHandle::destroyForcibly);
            }
            svc.close();
        }
    }
}
