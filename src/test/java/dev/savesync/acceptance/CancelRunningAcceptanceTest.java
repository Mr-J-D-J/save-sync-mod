package dev.savesync.acceptance;

import dev.savesync.core.PushResult;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncOutcome;
import dev.savesync.core.SyncResult;
import dev.savesync.core.SyncService;
import dev.savesync.core.SyncState;
import dev.savesync.core.SyncOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * G 组（T11 新需求）：SyncService.cancelRunning() 的独立验收。
 *
 * <p>用 repo-local 的 `remote.origin.uploadpack` / `receivepack` 慢包装脚本（先 sleep 再 exec 真正的
 * git-upload-pack/git-receive-pack）把 fetch / push 人为拖慢到 15s，从而可复现地验证：运行中
 * cancelRunning() 返回 true 并在远小于 15s 内中断子进程、返回 CANCELLED、零工作区/远端副作用；
 * service 不永久关闭，取消后可立即重试成功；空闲时返回 false。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("G. 取消当前同步操作（cancelRunning）：中断慢 fetch/慢 push、保留本地提交、之后可重试")
class CancelRunningAcceptanceTest extends AcceptanceTestBase {

    private static final long SLOW_SECONDS = 15L;

    // ------------------------------------------------------------------
    // G-01: 慢 fetch 期间取消 startSync
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-01 startSync 慢 fetch 中 cancelRunning=true → 迅速中断返回 CANCELLED、零副作用；空闲 false；同一 service 随后重试 FAST_FORWARDED")
    void g01_cancelStartSync_duringSlowFetch_thenRetry() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("cancel", "g01-fetch", baseSaveFiles());
        try {
            Path b = fc.b();
            writeText(fc.a().resolve("remote-new.txt"), "from-a\n");
            writeText(fc.a().resolve("region/r.0.0.mca"), "base-region\nA-EDIT\n");
            String remoteCommit = commitAll(fc.a(), "A: remote update");
            pushBranch(fc.a(), fc.bare(), "main");
            clearFile(fc.pushLog());
            assertEquals(fc.base(), head(b), "夹具自检：device-b 取消前仍停留在 base");

            Path script = fc.caseDir().resolve("slow-upload-pack.sh");
            // 确定性 marker：慢包装被 git 调用（= fetch 已进入 upload-pack 阶段）即写 marker；测试等 marker 后再 cancelRunning，
            // 避免固定延时在高负载下早于 git 子进程启动（会导致取消没有可中断对象/时序抖动）。
            Path marker = fc.caseDir().resolve("slow-fetch.started");
            writeLf(script, "#!/bin/sh\ntouch '" + msysPath(marker) + "'\nsleep " + SLOW_SECONDS + "\nexec git-upload-pack \"$@\"\n");
            gitOk(b, "config", "remote.origin.uploadpack", "sh " + msysPath(script));

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            assertFalse(svc.cancelRunning(), "空闲（无运行中操作）时 cancelRunning() 应返回 false");
            assertFalse(svc.cancelRunning(), "再次空闲调用仍应返回 false");

            AtomicReference<SyncResult> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            AtomicLong elapsedMs = new AtomicLong(-1);
            Thread worker = new Thread(() -> {
                long t0 = System.nanoTime();
                try {
                    resultRef.set(svc.startSync(SyncOptions.DEFAULT));
                } catch (Throwable t) {
                    errorRef.set(t);
                } finally {
                    elapsedMs.set((System.nanoTime() - t0) / 1_000_000L);
                }
            }, "acceptance-cancel-fetch");
            worker.setDaemon(true);
            worker.start();

            boolean cancelled = cancelAfterMarker(svc, worker, marker, 25_000L);
            worker.join(TimeUnit.SECONDS.toMillis(25));
            log("cancel result: cancelRunning=" + cancelled + " workerAlive=" + worker.isAlive()
                    + " elapsedMs=" + elapsedMs.get() + " error=" + errorRef.get());
            assertTrue(cancelled, "慢 fetch 运行期间 cancelRunning() 应返回 true（可取消当前操作）");
            assertFalse(worker.isAlive(), "取消后 startSync 应迅速返回");
            assertNull(errorRef.get(), "取消不应以未捕获异常收场: " + errorRef.get());
            SyncResult r = resultRef.get();
            assertNotNull(r, "取消后仍应返回 SyncResult");
            log("cancelled startSync: state=" + r.state + " outcome=" + r.outcome + " error=" + r.errorCode
                    + " enter=" + r.enterWorldAllowed + " msg=" + r.message);
            assertEquals(SyncErrorCode.CANCELLED, r.errorCode, "取消后 errorCode 应为 CANCELLED");
            assertFalse(r.enterWorldAllowed, "取消后不得自动进入世界");
            assertTrue(r.state == SyncState.ERROR || r.outcome == SyncOutcome.ERROR,
                    "取消应体现为 ERROR 类结果（实际 state=" + r.state + " outcome=" + r.outcome + "）");

            long took = elapsedMs.get();
            assertTrue(took >= 0 && took < SLOW_SECONDS * 1000L - 3_000L,
                    "应在远小于慢 fetch " + SLOW_SECONDS + "s 内被中断（实际 " + took + "ms）");

            // 零副作用：HEAD / 工作区 / 远端 / push 记录都不变
            assertEquals(fc.base(), head(b), "取消后本地 HEAD 不得变化");
            assertEquals(remoteCommit, remoteHead(fc.bare(), "main"), "取消 fetch 不得改变远端");
            assertTrue(readPushLog(fc.pushLog()).isEmpty(), "取消 startSync 不得 push");
            assertTrue(stashList(b).isEmpty(), "取消 startSync 不得产生 stash");
            assertClean(b);
            assertEquals(fc.base(), gitOk(b, "rev-parse", "origin/main"), "取消的 fetch 不应推进 origin/main");

            // 取消结束后空闲语义恢复
            assertFalse(svc.cancelRunning(), "操作结束后 cancelRunning() 应恢复返回 false");

            // service 未永久关闭：解除慢包装后同一 service 重试应成功
            gitOk(b, "config", "--unset", "remote.origin.uploadpack");
            SyncResult retry = svc.startSync(SyncOptions.DEFAULT);
            log("retry after cancel: state=" + retry.state + " outcome=" + retry.outcome + " error=" + retry.errorCode
                    + " enter=" + retry.enterWorldAllowed + " local=" + retry.localHead + " remote=" + retry.remoteHead + " msg=" + retry.message);
            assertEquals(SyncState.BEHIND_CLEAN, retry.state, "重试应正常判定 BEHIND_CLEAN");
            assertEquals(SyncOutcome.FAST_FORWARDED, retry.outcome, "重试应成功快进");
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertTrue(retry.enterWorldAllowed, "重试成功应允许进入");
            assertEquals(remoteCommit, head(b), "重试后本地 HEAD 应为远端提交");
            assertEquals("from-a\n", readText(b.resolve("remote-new.txt")), "重试后远端新文件应到位");
            assertClean(b);
            svc.close();
            log("G-01 PASS: cancelRunning interrupted slow fetch in " + took + "ms (budget " + (SLOW_SECONDS * 1000) + "ms); zero side effects; retry FAST_FORWARDED OK");
        } finally {
            cleanupCase(fc.caseDir(), "slow-upload-pack.sh");
        }
    }

    // ------------------------------------------------------------------
    // G-02: 慢 push 期间取消 autoPush → 本地提交保留，之后可重试补推
    // ------------------------------------------------------------------

    @Test
    @DisplayName("G-02 autoPush 慢 push 中 cancelRunning=true → 返回 CANCELLED、本地提交保留、远端不变；解除慢包装后同一 service 重试补推成功")
    void g02_cancelAutoPush_duringSlowPush_keepsLocalCommit_thenRetry() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("cancel", "g02-push", baseSaveFiles());
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nCANCEL-PUSH-EDIT\n");
            writeText(b.resolve("new-push.txt"), "must be committed locally even when push is cancelled\n");
            Path script = fc.caseDir().resolve("slow-receive-pack.sh");
            // 确定性 marker：仅当 autoPush 已完成 commit 并真正进入慢 push（receive-pack 被调用）时才写 marker；
            // 测试等 marker 后再 cancelRunning → 此时本地提交必已创建，commitsCreated>=1 不再依赖机器速度。
            Path marker = fc.caseDir().resolve("slow-push.started");
            writeLf(script, "#!/bin/sh\ntouch '" + msysPath(marker) + "'\nsleep " + SLOW_SECONDS + "\nexec git-receive-pack \"$@\"\n");
            gitOk(b, "config", "remote.origin.receivepack", "sh " + msysPath(script));
            gitOk(b, "config", "core.autocrlf", "false");

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            assertFalse(svc.cancelRunning(), "空闲时 cancelRunning() 应为 false");

            AtomicReference<PushResult> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            AtomicLong elapsedMs = new AtomicLong(-1);
            Thread worker = new Thread(() -> {
                long t0 = System.nanoTime();
                try {
                    resultRef.set(svc.autoPush());
                } catch (Throwable t) {
                    errorRef.set(t);
                } finally {
                    elapsedMs.set((System.nanoTime() - t0) / 1_000_000L);
                }
            }, "acceptance-cancel-push");
            worker.setDaemon(true);
            worker.start();

            boolean cancelled = cancelAfterMarker(svc, worker, marker, 25_000L);
            worker.join(TimeUnit.SECONDS.toMillis(25));
            log("cancel autoPush: cancelRunning=" + cancelled + " workerAlive=" + worker.isAlive()
                    + " elapsedMs=" + elapsedMs.get() + " error=" + errorRef.get());
            assertTrue(cancelled, "慢 push 运行期间 cancelRunning() 应返回 true");
            assertFalse(worker.isAlive(), "取消后 autoPush 应迅速返回");
            assertNull(errorRef.get(), "取消不应以未捕获异常收场: " + errorRef.get());
            PushResult p = resultRef.get();
            assertNotNull(p, "取消后仍应返回 PushResult");
            log("cancelled autoPush: success=" + p.success + " error=" + p.errorCode + " commits=" + p.commitsCreated
                    + " batchesPushed=" + p.batchesPushed + " pendingRemaining=" + p.pendingRemaining + " msg=" + p.message);
            assertFalse(p.success, "被取消的 autoPush 不得报告成功");
            assertEquals(SyncErrorCode.CANCELLED, p.errorCode, "取消后 errorCode 应为 CANCELLED");
            assertTrue(p.commitsCreated >= 1, "取消 push 之前已创建的本地提交必须保留（commitsCreated>=1）");
            assertTrue(p.pendingRemaining >= 1, "未推送的本地提交应计入 pendingRemaining（实际 " + p.pendingRemaining + "）");
            long took = elapsedMs.get();
            assertTrue(took >= 0 && took < SLOW_SECONDS * 1000L - 3_000L,
                    "应在远小于慢 push " + SLOW_SECONDS + "s 内被中断（实际 " + took + "ms）");

            String localHead = head(b);
            assertNotEquals(fc.base(), localHead, "本地应保留新提交");
            assertEquals(fc.base(), remoteHead(fc.bare(), "main"), "取消的 push 不得改变远端 main");
            assertTrue(readPushLog(fc.pushLog()).isEmpty(), "取消的 push 不应被远端接受（update hook 无记录）");
            assertClean(b, "autoPush 被取消后本地工作区应干净（改动已提交到本地）");
            assertEquals("base-level\nCANCEL-PUSH-EDIT\n", readText(b.resolve("level.dat")), "本地修改应保留");
            assertTrue(treePaths(b, "HEAD").contains("new-push.txt"), "本地提交应包含 new-push.txt");
            assertFalse(svc.cancelRunning(), "操作结束后 cancelRunning() 应恢复返回 false");

            // 解除慢包装：同一 service 重试 autoPush → 补推遗留提交，远端==本地
            gitOk(b, "config", "--unset", "remote.origin.receivepack");
            PushResult retry = svc.autoPush();
            log("retry autoPush after cancel: success=" + retry.success + " error=" + retry.errorCode
                    + " commits=" + retry.commitsCreated + " pendingPushed=" + retry.pendingPushed
                    + " pendingRemaining=" + retry.pendingRemaining + " msg=" + retry.message);
            assertTrue(retry.success, "解除慢包装后重试 autoPush 应成功: " + retry.message);
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertEquals(0, retry.pendingRemaining, "重试后不应还有未推送提交");
            assertEquals(localHead, remoteHead(fc.bare(), "main"), "重试后远端应到本地提交（补推不重做提交）");
            assertEquals(localHead, head(b), "重试不得改写已创建的本地提交");
            assertTrue(readPushLog(fc.pushLog()).size() >= 1, "重试后应有 push 记录");
            assertEquals("must be committed locally even when push is cancelled\n",
                    gitOk(fc.bare(), "show", "refs/heads/main:new-push.txt").stripTrailing() + "\n");
            assertClean(b);
            svc.close();
            log("G-02 PASS: cancelRunning interrupted slow push in " + took + "ms; local commit " + localHead.substring(0, 8)
                    + " kept; remote unchanged; retry pushed pending without re-committing");
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack.sh");
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    // ==================================================================
    // G-03/G-04（发布阻断回归）：慢 pre-receive 取消后不得“迟到更新”远端；远端已更新后取消须对账为已推送
    // ==================================================================

    @Test
    @DisplayName("G-03 慢 pre-receive（sleep 6）期间取消 → 杀进程树+远端对账：等过 hook sleep 后 remote main 与 origin/main 均未被迟到更新、update hook 无记录、无残留 receive-pack/hook/sleep 进程；本地提交保留；移除 hook 后重试成功")
    void g03_cancelDuringSlowPreReceive_lateHookMustNotUpdateRemote() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("cancel", "g03-slow-pre-receive", baseSaveFiles());
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nPRE-RECEIVE-CANCEL-EDIT\n");
            writeText(b.resolve("pre-receive-new.txt"), "must stay local until retry\n");
            Path marker = fc.caseDir().resolve("pre-receive.started");
            Path hookPidFile = fc.caseDir().resolve("pre-receive.pid");
            Path sleepPidFile = fc.caseDir().resolve("pre-receive-sleep.pid");
            Path hook = fc.bare().resolve("hooks/pre-receive");
            // 模拟 E2E 实测真 bug 的场景：pre-receive 在 receive-pack 进程树内 sleep 6s 后才放行；
            // 记录 hook(sh) 与 sleep 子进程 pid，便于断言取消后整棵进程树被终止、无残留。
            writeText(hook, "#!/bin/sh\n"
                    + "echo $$ > '" + msysPath(hookPidFile) + "'\n"
                    + "touch '" + msysPath(marker) + "'\n"
                    + "sleep 6 &\n"
                    + "echo $! > '" + msysPath(sleepPidFile) + "'\n"
                    + "wait $!\n"
                    + "exit 0\n");
            makeExecutable(hook);

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            assertFalse(svc.cancelRunning(), "空闲时 cancelRunning 应为 false");
            AtomicReference<PushResult> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    resultRef.set(svc.autoPush());
                } catch (Throwable t) {
                    errorRef.set(t);
                }
            }, "acceptance-cancel-slow-prereceive");
            worker.setDaemon(true);
            worker.start();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline && worker.isAlive() && !Files.exists(marker)) {
                Thread.sleep(50L);
            }
            assertTrue(Files.exists(marker), "pre-receive hook 应已启动（marker 出现）；若未出现说明 autoPush 未进入 push");
            long pidDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < pidDeadline && !Files.exists(sleepPidFile)) {
                Thread.sleep(30L);
            }
            assertTrue(Files.exists(sleepPidFile), "hook 应已写出 sleep 子进程 pid");
            boolean cancelled = svc.cancelRunning();
            log("cancel during slow pre-receive: cancelRunning=" + cancelled + " remoteBefore=" + remoteHead(fc.bare(), "main"));
            assertTrue(cancelled, "push 卡在慢 pre-receive 时 cancelRunning 应返回 true");
            worker.join(20_000L);
            assertFalse(worker.isAlive(), "取消后 autoPush 应迅速返回");
            assertNull(errorRef.get(), "取消不应以未捕获异常收场: " + errorRef.get());
            PushResult p = resultRef.get();
            assertNotNull(p);
            log("cancelled pre-receive autoPush: success=" + p.success + " error=" + p.errorCode + " commits=" + p.commitsCreated
                    + " batchesPushed=" + p.batchesPushed + " pendingRemaining=" + p.pendingRemaining + " msg=" + p.message);
            assertFalse(p.success, "pre-receive 尚未放行时取消，autoPush 不得报告成功");
            assertEquals(SyncErrorCode.CANCELLED, p.errorCode, "取消后 errorCode 应为 CANCELLED");
            assertTrue(p.commitsCreated >= 1, "取消前本地提交应已创建并保留");
            assertEquals(0, p.batchesPushed, "hook 未放行 → 不得计入已推批次");
            assertTrue(p.pendingRemaining >= 1, "未推提交应计入 pendingRemaining");
            String localHead = head(b);
            assertNotEquals(fc.base(), localHead, "本地应保留新提交");
            assertClean(b, "取消后本地提交保留且工作区干净（改动已在本地提交）");
            assertEquals("must stay local until retry\n", readText(b.resolve("pre-receive-new.txt")));
            assertTrue(treePaths(b, "HEAD").contains("pre-receive-new.txt"), "本地提交应包含 pre-receive-new.txt");

            // ---- 关键回归：继续等待超过 hook sleep(6s)+余量；子进程树必须已被终止，远端不得在取消后“迟到更新” ----
            Thread.sleep(9_000L);
            assertEquals(fc.base(), remoteHead(fc.bare(), "main"), "取消后等过 6s hook sleep，远端 main 仍不得被迟到更新");
            assertEquals(fc.base(), gitOk(b, "rev-parse", "refs/remotes/origin/main"), "origin/main 不得被推进");
            assertTrue(readPushLog(fc.pushLog()).isEmpty(), "update hook 不得记录已接受 push（远端 ref 未变）");
            long hookPid = Long.parseLong(readText(hookPidFile).trim());
            long sleepPid = Long.parseLong(readText(sleepPidFile).trim());
            long aliveDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < aliveDeadline
                    && (ProcessHandle.of(hookPid).map(ProcessHandle::isAlive).orElse(false)
                    || ProcessHandle.of(sleepPid).map(ProcessHandle::isAlive).orElse(false))) {
                Thread.sleep(100L);
            }
            assertFalse(ProcessHandle.of(hookPid).map(ProcessHandle::isAlive).orElse(false),
                    "pre-receive hook(sh, pid=" + hookPid + ") 应已被终止，不得残留");
            assertFalse(ProcessHandle.of(sleepPid).map(ProcessHandle::isAlive).orElse(false),
                    "hook 的 sleep 子进程(pid=" + sleepPid + ") 应已被终止，不得残留");
            String bareMsys = msysPath(fc.bare());
            String bareNative = fc.bare().toAbsolutePath().normalize().toString();
            java.util.List<String> leftovers = ProcessHandle.allProcesses().filter(h -> {
                try {
                    String c = h.info().commandLine().orElse("");
                    return c.contains("hooks/pre-receive") || c.contains("hooks\\pre-receive")
                            || c.contains(bareMsys) || c.contains(bareNative);
                } catch (RuntimeException e) {
                    return false;
                }
            }).map(h -> {
                try {
                    return h.pid() + ":" + h.info().commandLine().orElse("?");
                } catch (RuntimeException e) {
                    return h.pid() + ":?";
                }
            }).toList();
            assertTrue(leftovers.isEmpty(), "不应残留 git-receive-pack / pre-receive hook / sleep 进程: " + leftovers);

            // ---- 删除慢 hook 后重试：同一 service 补推成功，远端=本地，push 链 1 次 ----
            Files.deleteIfExists(hook);
            PushResult retry = svc.autoPush();
            log("retry after pre-receive cancel: success=" + retry.success + " error=" + retry.errorCode + " commits=" + retry.commitsCreated
                    + " pendingPushed=" + retry.pendingPushed + " pendingRemaining=" + retry.pendingRemaining + " msg=" + retry.message);
            assertTrue(retry.success, "移除慢 hook 后重试 autoPush 应成功: " + retry.message);
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertEquals(0, retry.pendingRemaining);
            assertEquals(localHead, head(b), "重试不得改写本地提交");
            assertEquals(localHead, remoteHead(fc.bare(), "main"), "重试后远端 main 应到本地提交");
            java.util.List<String[]> pushes = readPushLog(fc.pushLog());
            assertEquals(1, pushes.size(), "应恰有 1 次已接受 push 记录");
            assertEquals(fc.base(), pushes.get(0)[0]);
            assertEquals(localHead, pushes.get(0)[1]);
            assertClean(b, "重试后本地干净");
            assertTrue(treePaths(fc.bare(), "refs/heads/main").contains("pre-receive-new.txt"), "重试后远端树应含 pre-receive-new.txt");
            svc.close();
            log("G-03 PASS: cancel during slow pre-receive(6s) -> after waiting 9s remote/origin main unchanged, update hook empty, hook/sleep tree terminated, no leftover processes; local commit kept; retry pushed exactly once");
        } finally {
            killSlowShims("pre-receive");
            cleanupCase(fc.caseDir(), "pre-receive");
        }
    }

    @Test
    @DisplayName("G-04 远端 main 已更新后取消（post-receive sleep 3 窗口）→ 远端对账为已推送：remote main==本地 HEAD、origin/main 已更新、不得返回 CANCELLED+仍有待推；重试 autoPush 为 noChanges 且不重复 push")
    void g04_cancelAfterRemoteUpdated_reconcilesAsPushed() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("cancel", "g04-post-receive", baseSaveFiles());
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nPOST-RECEIVE-UPDATED-EDIT\n");
            writeText(b.resolve("post-receive-new.txt"), "remote updated before cancel\n");
            // post-receive 在远端 ref 已更新之后运行：sleep 3s 把“已更新但 git push 尚未返回”的窗口拉宽，便于确定性取消
            Path post = fc.bare().resolve("hooks/post-receive");
            writeText(post, "#!/bin/sh\nsleep 3\nexit 0\n");
            makeExecutable(post);

            SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
            AtomicReference<PushResult> resultRef = new AtomicReference<>();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    resultRef.set(svc.autoPush());
                } catch (Throwable t) {
                    errorRef.set(t);
                }
            }, "acceptance-cancel-post-receive");
            worker.setDaemon(true);
            worker.start();

            // 等远端 main 实际更新（update hook 已记录 + ref 前进），此时 post-receive 仍在 sleep
            String remoteNow = fc.base();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                remoteNow = remoteHead(fc.bare(), "main");
                if (!remoteNow.equals(fc.base()) && readPushLog(fc.pushLog()).size() >= 1) {
                    break;
                }
                if (!worker.isAlive()) {
                    break;
                }
                Thread.sleep(25L);
            }
            assertNotEquals(fc.base(), remoteNow, "夹具自检：远端 main 应已在 post-receive sleep 窗口内更新");
            assertTrue(worker.isAlive(), "post-receive sleep 3s 期间 autoPush 应尚未返回（取消窗口有效）");
            log("before cancel: base=" + fc.base() + " bareMain=" + remoteNow + " localHead=" + head(b)
                    + " originMain=" + gitOk(b, "rev-parse", "refs/remotes/origin/main")
                    + " lsRemote=" + git(b, "ls-remote", "origin", "refs/heads/main").output().trim());
            boolean cancelReturned = svc.cancelRunning();
            log("cancelRunning after remote updated returned " + cancelReturned + " (true=push still in post-receive window)");
            worker.join(20_000L);
            assertFalse(worker.isAlive(), "取消后 autoPush 应迅速返回");
            assertNull(errorRef.get(), "取消不应以未捕获异常收场: " + errorRef.get());
            PushResult p = resultRef.get();
            assertNotNull(p);
            String localHead = head(b);
            String remoteAfter = remoteHead(fc.bare(), "main");
            log("after cancel worker returned: bareMain=" + remoteAfter + " localHead=" + localHead
                    + " originMain=" + gitOk(b, "rev-parse", "refs/remotes/origin/main")
                    + " lsRemote=" + git(b, "ls-remote", "origin", "refs/heads/main").output().trim());
            log("post-update cancel: cancelReturned=" + cancelReturned + " success=" + p.success + " error=" + p.errorCode
                    + " commits=" + p.commitsCreated + " batchesPushed=" + p.batchesPushed + " pendingRemaining=" + p.pendingRemaining
                    + " local=" + localHead + " remote=" + remoteAfter);
            assertEquals(localHead, remoteAfter, "取消时远端 main 已更新 → 远端必须等于本地 HEAD");
            assertNotEquals(fc.base(), localHead, "应已创建本地提交");
            java.util.List<String[]> pushes = readPushLog(fc.pushLog());
            assertEquals(1, pushes.size(), "应恰有 1 次已接受 push 记录");
            assertEquals(localHead, pushes.get(0)[1], "push 记录 new 应为本地 HEAD");
            // 核心断言：不得出现“CANCELLED + 仍报告有待推/0 已推”的误导结果
            assertFalse(!p.success && p.errorCode == SyncErrorCode.CANCELLED && p.pendingRemaining >= 1,
                    "远端已更新时不得报告 CANCELLED+仍有待推（应识别为已推送/已对账）: " + p.message);
            if (p.success) {
                assertEquals(SyncErrorCode.NONE, p.errorCode, "成功时 errorCode 应为 NONE");
                assertEquals(0, p.pendingRemaining, "成功时 pendingRemaining 应为 0");
                assertTrue(p.batchesPushed >= 1, "成功时应计入已推批次，实际 " + p.batchesPushed);
            } else {
                assertEquals(SyncErrorCode.CANCELLED, p.errorCode, "非成功时 errorCode 应为 CANCELLED（对账后 0 待推）");
                assertEquals(0, p.pendingRemaining, "对账后 pendingRemaining 应为 0（远端已有该提交）");
                assertTrue(p.batchesPushed >= 1, "对账后应计入已推批次（已推批次不可撤回），实际 " + p.batchesPushed);
            }
            // origin/main 必须已对账到本地 HEAD，否则下一次 autoPush 会把已推提交再推一遍
            assertEquals(localHead, gitOk(b, "rev-parse", "refs/remotes/origin/main"),
                    "对账后 origin/main 应等于本地 HEAD（否则重试会重复推）");
            assertClean(b, "远端已更新、本地提交保留且工作区干净");
            assertTrue(treePaths(fc.bare(), "refs/heads/main").contains("post-receive-new.txt"), "远端树应含 post-receive-new.txt");

            PushResult retry = svc.autoPush();
            log("retry after post-update cancel: success=" + retry.success + " noChanges=" + retry.noChanges + " error=" + retry.errorCode
                    + " commits=" + retry.commitsCreated + " pendingPushed=" + retry.pendingPushed + " pendingRemaining=" + retry.pendingRemaining + " msg=" + retry.message);
            assertTrue(retry.success, "对账后重试 autoPush 应成功: " + retry.message);
            assertEquals(SyncErrorCode.NONE, retry.errorCode);
            assertEquals(0, retry.commitsCreated, "重试不得重做提交");
            assertEquals(0, retry.pendingPushed, "重试不得重复推送已推提交");
            assertTrue(retry.noChanges, "已全部推送 → 重试应 noChanges: " + retry.message);
            assertEquals(0, retry.pendingRemaining);
            assertEquals(1, readPushLog(fc.pushLog()).size(), "重试不得新增 push 记录（不重复推已推提交）");
            assertEquals(localHead, head(b));
            assertEquals(localHead, remoteHead(fc.bare(), "main"));
            assertClean(b, "重试后本地干净");
            assertTrue(stashList(b).isEmpty());
            svc.close();
            log("G-04 PASS: cancel after remote main updated (post-receive window): reconciled as pushed (success=" + p.success
                    + ", error=" + p.errorCode + ", pendingRemaining=" + p.pendingRemaining + "); origin/main updated; retry noChanges with no duplicate push");
        } finally {
            killSlowShims("post-receive");
            cleanupCase(fc.caseDir(), "post-receive");
        }
    }

    /** 给测试 hook 加可执行位（Windows 不依赖；POSIX 需 rwxr-xr-x）。 */
    private static void makeExecutable(Path file) {
        try {
            file.toFile().setExecutable(true, false);
            if (Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(file,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        } catch (Exception ignored) {
            // 尽力而为（Windows 下 hook 不依赖 exec 位）。
        }
    }

    /** 写 LF 文本脚本（不走 writeText 的额外处理；UTF-8 无 BOM）。 */
    private static void writeLf(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("写脚本失败: " + file, e);
        }
    }

    /**
     * 清理夹具。慢包装脚本是 git 孙进程（sh → sleep）：core 取消时 destroyForcibly 只保证终止直接子进程 git，
     * 孙进程 sleep 可能残留数秒并占住 device-b 目录句柄（测试夹具现象，不是产品数据副作用）。这里按脚本名
     * 找到残留孙进程并终止，再重试删除目录。
     */
    private static void cleanupCase(Path caseDir, String scriptMarker) {
        try {
            killSlowShims(scriptMarker);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (true) {
                try {
                    deleteTree(caseDir);
                    return;
                } catch (IllegalStateException e) {
                    if (System.nanoTime() > deadline) {
                        throw e;
                    }
                    killSlowShims(scriptMarker);
                    try {
                        Thread.sleep(400L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 清理失败不应掩盖/伪造测试结论：保留目录并在证据里已记录（E 盘小型夹具）。
        }
    }

    private static void killSlowShims(String scriptMarker) {
        try {
            ProcessHandle.allProcesses().forEach(h -> {
                try {
                    if (h.info().commandLine().orElse("").contains(scriptMarker)) {
                        h.destroyForcibly();
                    }
                } catch (RuntimeException ignored) {
                    // 进程已退出/无权访问。
                }
            });
        } catch (RuntimeException ignored) {
            // 枚举失败忽略。
        }
    }

    /**
     * 在 worker 运行期间轮询调用 cancelRunning()：至少等 minDelayMs 让操作进入 git 子进程，再以 200ms 间隔
     * 尝试取消，直到返回 true 或超时/worker 结束。
     */
    private static boolean cancelWhileRunning(SyncService svc, Thread worker, long minDelayMs, long maxWaitMs) throws InterruptedException {
        long start = System.nanoTime();
        long minDelayNanos = TimeUnit.MILLISECONDS.toNanos(minDelayMs);
        long maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        while (System.nanoTime() - start < maxWaitNanos) {
            if (!worker.isAlive()) {
                return false;
            }
            if (System.nanoTime() - start >= minDelayNanos) {
                if (svc.cancelRunning()) {
                    return true;
                }
            }
            Thread.sleep(200L);
        }
        return false;
    }

    /**
     * 确定性取消：轮询等待慢包装脚本写出 marker（fetch 进入 upload-pack / push 进入 receive-pack 慢阶段）后，
     * 再反复调用 cancelRunning() 直到返回 true。G-02 中 marker 出现时 commit 必已完成 → commitsCreated>=1 与机器负载无关。
     */
    private static boolean cancelAfterMarker(SyncService svc, Thread worker, Path marker, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline && worker.isAlive() && !Files.exists(marker)) {
            Thread.sleep(50L);
        }
        if (!Files.exists(marker)) {
            return false;
        }
        long cancelDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(10_000L);
        while (System.nanoTime() < cancelDeadline) {
            if (!worker.isAlive()) {
                return false;
            }
            if (svc.cancelRunning()) {
                return true;
            }
            Thread.sleep(80L);
        }
        return false;
    }

    /** 干净断言（本类独立实现，语义同 AcceptanceTestBase.assertClean）：status 为空且 worktree tree==HEAD tree。 */
    private static void assertClean(Path repo, String msg) {
        assertEquals(java.util.List.of(), statusEntries(repo), msg + "：git status --porcelain 应为空");
        assertEquals(independentWorktreeTree(repo), gitOk(repo, "rev-parse", "HEAD^{tree}"), msg + "：worktree tree 应等于 HEAD tree");
    }
}
