package dev.savesync.helper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.savesync.helper.HelperTestSupport.*;

/**
 * 可执行 helper 验收 harness（task-9 + task-13）：真实 dummy 父进程 + 真实本地 bare 远端 + 真实 helper 独立进程
 * （classpath 仅含 main classes，验证零 MC/外部依赖）。
 *
 * <p>覆盖：父进程存活期间不 push → 退出后 autoPush 提交推送；父进程已死立即处理；WAITING 阶段取消（不执行
 * autoPush、ack CANCELLED、state CANCELLED、exit 0）；PUSHING 慢推取消（首批已推保留、当前批中止、本地提交保留、
 * ack CANCELLED、exit 0）→ 再次运行续推成功；ALREADY_DONE 回执（终态后请求）；失败分支 FAILED/exit 1 + 本地保留 →
 * 再次运行续推；token canary 不落日志/state/ack（env 与带 BOM 的 token-file）；--help / 非法参数退出码。</p>
 *
 * <p>运行（在项目根目录，先编译 main + tests）：</p>
 * <pre>
 * java -cp "build/classes/java/test;build/classes/java/main" \
 *      -Dsavesync.helper.main.classes="&lt;abs main classes&gt;" \
 *      dev.savesync.helper.HelperHarnessMain [evidenceRunDir]
 * </pre>
 * 结果写入 {@code test-logs/helper/run-<timestamp>/}：{@code summary.txt}、{@code logs/*.log}、{@code state/<scenario>/}。
 */
public final class HelperHarnessMain {
    private static final String TRAY_PATTERN = "traySupported=(true|false)";

    private HelperHarnessMain() {
    }

    /**
     * 入口。
     *
     * @param args [0] 可选：证据输出目录（默认 test-logs/helper/run-<UTC时间戳>）
     * @throws Exception 初始化失败
     */
    public static void main(String[] args) throws Exception {
        Path runDir = args.length > 0 ? Path.of(args[0]).toAbsolutePath().normalize()
                : EVIDENCE_ROOT.resolve("run-" + Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
                .replace(':', '-'));
        Files.createDirectories(runDir.resolve("logs"));
        Files.createDirectories(runDir.resolve("state"));
        deleteTree(ROOT);
        Files.createDirectories(ROOT);

        List<String> lines = new ArrayList<>();
        lines.add("# SaveSync PushHelper harness");
        lines.add("# utc=" + Instant.now());
        lines.add("# project=" + PROJECT);
        lines.add("# mainClasses=" + MAIN_CLASSES);
        lines.add("# fixtureRoot=" + ROOT);
        lines.add("# java=" + System.getProperty("java.version") + " (" + javaBin() + ")");
        lines.add("# evidence=" + runDir);
        lines.add("");
        int pass = 0;
        int fail = 0;
        String[][] scenarios = {
                {"parent_alive_then_exit", "scenarioParentAliveThenExit"},
                {"waiting_cancel", "scenarioWaitingCancel"},
                {"pushing_cancel", "scenarioPushingCancel"},
                {"already_done", "scenarioAlreadyDone"},
                {"failure_and_retry", "scenarioFailureAndRetry"},
                {"timeout_and_resume", "scenarioTimeoutAndResume"},
                {"tray_and_token_canary", "scenarioTrayAndTokenCanary"},
                {"usage_and_help", "scenarioUsageAndHelp"},
        };
        for (String[] sc : scenarios) {
            long t0 = System.currentTimeMillis();
            try {
                String detail = switch (sc[1]) {
                    case "scenarioParentAliveThenExit" -> scenarioParentAliveThenExit(runDir);
                    case "scenarioWaitingCancel" -> scenarioWaitingCancel(runDir);
                    case "scenarioPushingCancel" -> scenarioPushingCancel(runDir);
                    case "scenarioAlreadyDone" -> scenarioAlreadyDone(runDir);
                    case "scenarioFailureAndRetry" -> scenarioFailureAndRetry(runDir);
                    case "scenarioTimeoutAndResume" -> scenarioTimeoutAndResume(runDir);
                    case "scenarioTrayAndTokenCanary" -> scenarioTrayAndTokenCanary(runDir);
                    case "scenarioUsageAndHelp" -> scenarioUsageAndHelp(runDir);
                    default -> throw new IllegalStateException("unknown scenario " + sc[1]);
                };
                pass++;
                String line = "PASS " + sc[0] + " (" + (System.currentTimeMillis() - t0) + "ms) " + detail;
                lines.add(line);
                System.out.println(line);
            } catch (Throwable t) {
                fail++;
                String line = "FAIL " + sc[0] + " (" + (System.currentTimeMillis() - t0) + "ms): " + t;
                lines.add(line);
                System.out.println(line);
                for (StackTraceElement el : t.getStackTrace()) {
                    if (el.getClassName().startsWith("dev.savesync.helper.")) {
                        lines.add("    at " + el);
                    }
                }
                lines.add("");
            }
        }
        lines.add("");
        lines.add("## 内存采样（helper 子进程 JVM 默认 -Xms16m -Xmx64m -XX:MaxMetaspaceSize=64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1）");
        synchronized (MEMORY_SAMPLES) {
            lines.addAll(MEMORY_SAMPLES);
        }
        Files.writeString(runDir.resolve("memory-samples.txt"), String.join("\n", MEMORY_SAMPLES) + "\n",
                StandardCharsets.UTF_8);
        lines.add("");
        lines.add("SUMMARY pass=" + pass + " fail=" + fail + " total=" + (pass + fail) + " evidence=" + runDir);
        Files.writeString(runDir.resolve("summary.txt"), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        System.out.println("SUMMARY pass=" + pass + " fail=" + fail + " total=" + (pass + fail) + " evidence=" + runDir);
        // 清理临时夹具（保留 evidence 下的 state/logs）。
        deleteTree(ROOT);
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------
    // Scenarios
    // ------------------------------------------------------------------

    /** 父进程存活期间不 push；父进程自然退出后 helper 立即（下次轮询）autoPush 并推送成功。 */
    private static String scenarioParentAliveThenExit(Path runDir) throws Exception {
        Fixture f = fixture("parent-alive-then-exit");
        Path sd = runDir.resolve("state/parent-alive-then-exit");
        Path log = runDir.resolve("logs/parent-alive-then-exit.log");
        Process parent = startDummyParent(6000L);
        HelperProc helper = null;
        try {
            write(f.b().resolve("new.txt"), "parent-exit-content\n");
            String base = remoteHead(f.bare(), "main");
            String key = HelperIpc.repoKey(f.b());
            helper = startHelper(log, args(f, parent.pid(), 5, sd, "false", null), null);
            check(waitFor(() -> {
                HelperIpc.State s = HelperIpc.readState(sd, key);
                return s != null && HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(s.phase());
            }, 8000), "helper 应写 WAITING state; log=" + tail(helper.log()));
            sampleMemory("parent_alive_then_exit/waiting", helper.pid());
            // 父进程仍存活期间：不得 push、不得 commit。
            sleep(1500);
            check(parent.isAlive(), "夹具自检：dummy 父进程应仍存活");
            check(base.equals(remoteHead(f.bare(), "main")), "父进程存活期间不得 push（remote 应仍为 base）");
            check(base.equals(head(f.b())), "父进程存活期间不得 commit（HEAD 应仍为 base）");
            HelperIpc.State waiting = HelperIpc.readState(sd, key);
            check(waiting != null && !waiting.isFinal() && waiting.helperPid() == helper.pid(), "WAITING state 应非终态且 helperPid 匹配");
            check(parent.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "dummy 父进程应自然退出");
            int exit = helper.awaitExit(30000L);
            check(exit == 0, "父进程退出后 helper 应 exit 0，实际 " + exit + "; log=" + tail(helper.log()));
            String head = head(f.b());
            check(!base.equals(head), "应产生新提交");
            check(head.equals(remoteHead(f.bare(), "main")), "远端应到达本地新 HEAD");
            HelperIpc.State fin = HelperIpc.readState(sd, key);
            check(fin != null && fin.isFinal(), "终态 state 应保留");
            check(HelperIpc.PHASE_DONE.equals(fin.phase()), "phase 应为 DONE，实际 " + (fin == null ? null : fin.phase()));
            check(fin.cancelRequested() == false, "未发取消，cancelRequested 应 false");
            check(fin.commitsCreated() >= 1, "commitsCreated 应 >=1");
            check(fin.pendingRemaining() == 0, "pendingRemaining 应为 0");
            check(head.equals(fin.localHead()) && head.equals(fin.remoteHead()), "state 中 local/remote head 应与 git 一致");
            check(treePaths(f.bare(), "refs/heads/main").contains("new.txt"), "远端树应含 new.txt");
            String lg = helper.log();
            check(lg.contains("[STAGE=WAIT]") && lg.contains("[STAGE=GAME_EXITED]") && lg.contains("[STAGE=SYNC_BEGIN]")
                    && lg.contains("[STAGE=PUSHING]"), "日志应含 WAIT/GAME_EXITED/SYNC_BEGIN/PUSHING 阶段");
            check(lg.contains("[STAGE=SYNC_DONE] success=true") && lg.contains("[STAGE=SYNC_OK]"), "日志应含成功阶段");
            check(lg.contains("[STAGE=DONE] exitCode=0"), "日志应含 DONE exitCode=0");
            check(hasTrayLine(lg), "应记录 traySupported");
            PushJournal.Plan jp = PushJournal.read(PushJournal.defaultFile(f.b()));
            check(jp != null && jp.isCompleted(), "journal 应 COMPLETED，实际 " + (jp == null ? null : jp.phase()));
            check(jp.pushedBatches() >= 1 && jp.pushedBatches() == jp.plannedBatches(),
                    "journal 应记录已推批=计划批: pushed=" + jp.pushedBatches() + " planned=" + jp.plannedBatches());
            check(jp.pendingBatches() == 0 && jp.remainingBytes() == 0, "COMPLETED 后 pending/remaining 应 0");
            check(jp.batches().stream().allMatch(PushJournal.Batch::isPushed), "所有批应 PUSHED");
            check(head.equals(jp.batches().get(jp.batches().size() - 1).sha()), "最后一推批 SHA 应等于 HEAD");
            return "waiting->exited->sync; commit=" + shortSha(head) + " exit=0";
        } finally {
            parent.destroyForcibly();
            if (helper != null) {
                helper.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /** WAITING_FOR_GAME_EXIT 阶段收到取消：不执行 autoPush、不 commit、state=CANCELLED、ack=CANCELLED、exit 0。 */
    private static String scenarioWaitingCancel(Path runDir) throws Exception {
        Fixture f = fixture("waiting-cancel");
        Path sd = runDir.resolve("state/waiting-cancel");
        Path log = runDir.resolve("logs/waiting-cancel.log");
        Process parent = startDummyParent(30000L);
        HelperProc helper = null;
        try {
            write(f.b().resolve("waiting.txt"), "must-not-be-pushed-in-waiting-cancel\n");
            String base = remoteHead(f.bare(), "main");
            String key = HelperIpc.repoKey(f.b());
            helper = startHelper(log, args(f, parent.pid(), 5, sd, "false", null), null);
            check(waitFor(() -> {
                HelperIpc.State s = HelperIpc.readState(sd, key);
                return s != null && HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(s.phase());
            }, 8000), "helper 应进入 WAITING; log=" + tail(helper.log()));
            sampleMemory("waiting_cancel/waiting", helper.pid());
            check(parent.isAlive(), "夹具自检：父进程应仍存活");
            String rid = HelperIpc.newRequestId();
            HelperIpc.writeControl(sd, key, rid);
            check(waitFor(() -> {
                HelperIpc.Ack a = HelperIpc.readAck(sd, key);
                return a != null && rid.equals(a.requestId());
            }, 6000), "应写回执; log=" + tail(helper.log()));
            HelperIpc.Ack ack = HelperIpc.readAck(sd, key);
            check(HelperIpc.ACK_CANCELLED.equals(ack.status()), "ack.status 应为 CANCELLED，实际 " + ack.status() + " msg=" + ack.message());
            check(waitFor(() -> {
                HelperIpc.State s = HelperIpc.readState(sd, key);
                return s != null && s.isFinal() && HelperIpc.PHASE_CANCELLED.equals(s.phase());
            }, 4000), "state 应终态 CANCELLED; log=" + tail(helper.log()));
            int exit = helper.awaitExit(12000L);
            check(exit == 0, "WAITING 取消应 exit 0，实际 " + exit + "; log=" + tail(helper.log()));
            HelperIpc.State fin = HelperIpc.readState(sd, key);
            check(fin.cancelRequested(), "state.cancelRequested 应 true");
            check(fin.finalPhase(), "state.final 应 true");
            check(base.equals(remoteHead(f.bare(), "main")), "WAITING 取消不得 push（remote 仍为 base）");
            check(base.equals(head(f.b())), "WAITING 取消不得 commit（HEAD 仍为 base）");
            check(Files.exists(f.b().resolve("waiting.txt")), "工作区文件必须保留");
            check(PushJournal.read(PushJournal.defaultFile(f.b())) == null,
                    "WAITING 取消不得创建/修改 journal（无旧 journal 时文件应不存在）");
            String lg = helper.log();
            check(lg.contains("[STAGE=CANCELLED]"), "日志应含 CANCEL 阶段");
            check(!lg.contains("[STAGE=SYNC_BEGIN]"), "WAITING 取消不得开始 autoPush（不应出现 SYNC_BEGIN）");
            check(lg.contains("[NOTIFY]") && lg.contains("后台同步已取消"), "应记录取消通知（托盘不可用时回退日志）");
            check(lg.contains("[STAGE=DONE] exitCode=0"), "日志应含 DONE exitCode=0");
            return "ack=CANCELLED phase=CANCELLED exit=0 noPush noCommit; requestId=" + rid.substring(0, 8);
        } finally {
            parent.destroyForcibly();
            if (helper != null) {
                helper.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /**
     * PUSHING 慢推取消：--push-batch-max-files 1 → 批1(.gitignore) 已推、批2 在 slow pre-receive 阻塞时取消：
     * 已推首批保留、当前/后续批中止、本地提交保留、ack=CANCELLED、state=CANCELLED、exit 0；随后再次运行续推成功。
     */
    private static String scenarioPushingCancel(Path runDir) throws Exception {
        Fixture f = fixture("pushing-cancel");
        Path sd = runDir.resolve("state/pushing-cancel");
        Path log = runDir.resolve("logs/pushing-cancel.log");
        Path log2 = runDir.resolve("logs/pushing-cancel-retry.log");
        Process parent = startDummyParent(2000L);
        HelperProc helper = null;
        HelperProc retry = null;
        try {
            write(f.b().resolve("new1.txt"), "batch-two\n");
            write(f.b().resolve("new2.txt"), "batch-three\n");
            installSlowPreReceive(f, 6);
            write(f.bare().resolve("slow.flag"), "1");
            String base = remoteHead(f.bare(), "main");
            String key = HelperIpc.repoKey(f.b());
            List<String> a = new ArrayList<>(args(f, parent.pid(), 5, sd, "false", null));
            a.add("--push-batch-max-files");
            a.add("1");
            helper = startHelper(log, a, null);
            check(waitFor(() -> Files.exists(f.bare().resolve("slow.started"))
                    && HelperIpc.PHASE_PUSHING.equals(phase(sd, key)), 30000),
                    "应进入 PUSHING 且第 2 批 push 阻塞在 slow hook; log=" + tail(helper.log()));
            sampleMemory("pushing_cancel/pushing", helper.pid());
            HelperIpc.State mid = HelperIpc.readState(sd, key);
            check(mid != null && !mid.isFinal(), "取消前 state 应非终态（PUSHING）");
            String remoteMid = remoteHead(f.bare(), "main");
            String localMid = head(f.b());
            check(!base.equals(remoteMid), "首批（.gitignore 批）应已成功推送");
            check(!remoteMid.equals(localMid), "本地应已创建下一批提交（领先远端）");
            check(localMid.equals(mid.localHead()) || mid.localHead() == null, "PUSHING 心跳 state 可无结果字段");

            String rid = HelperIpc.newRequestId();
            HelperIpc.writeControl(sd, key, rid);
            check(waitFor(() -> {
                HelperIpc.Ack x = HelperIpc.readAck(sd, key);
                return x != null && rid.equals(x.requestId());
            }, 12000), "取消后应写 ack; log=" + tail(helper.log()));
            HelperIpc.Ack ack = HelperIpc.readAck(sd, key);
            check(HelperIpc.ACK_CANCELLED.equals(ack.status()), "PUSHING 取消 ack 应为 CANCELLED，实际 " + ack.status() + " msg=" + ack.message());
            check(waitFor(() -> {
                HelperIpc.State s = HelperIpc.readState(sd, key);
                return s != null && s.isFinal() && HelperIpc.PHASE_CANCELLED.equals(s.phase());
            }, 8000), "state 应终态 CANCELLED; log=" + tail(helper.log()));
            int exit = helper.awaitExit(15000L);
            check(exit == 0, "PUSHING 取消应 exit 0，实际 " + exit + "; log=" + tail(helper.log()));
            HelperIpc.State fin = HelperIpc.readState(sd, key);
            check(fin.cancelRequested(), "cancelRequested 应 true");
            check(fin.finalPhase(), "final 应 true");
            check("CANCELLED".equals(fin.errorCode()), "errorCode 应为 CANCELLED，实际 " + fin.errorCode());
            check(fin.commitsCreated() >= 2, "应已创建 >=2 个本地提交（.gitignore + new1），实际 " + fin.commitsCreated());
            check(fin.batchesPushed() == 1, "已推批次应保留为 1，实际 " + fin.batchesPushed());
            check(fin.pendingRemaining() >= 1, "应仍有未推提交，实际 " + fin.pendingRemaining());
            check(remoteMid.equals(remoteHead(f.bare(), "main")), "已推首批必须保留（远端应停在 remoteMid）");
            check(localMid.equals(head(f.b())), "本地提交必须保留（HEAD 仍为 localMid）");
            check(!treePaths(f.bare(), "refs/heads/main").contains("new1.txt"), "被取消的批不应出现在远端树");
            check(Files.exists(f.b().resolve("new2.txt")), "工作区文件不得丢失");
            String lg = helper.log();
            check(lg.contains("[STAGE=CANCELLED]") && lg.contains("[STAGE=DONE] exitCode=0"), "日志应含 CANCELLED/DONE exitCode=0");
            check(lg.contains("已取消后台推送"), "通知/日志应说明已取消且本地保留");
            Path journal = PushJournal.defaultFile(f.b());
            PushJournal.Plan jc = PushJournal.read(journal);
            check(jc != null && PushJournal.PHASE_CANCELLED.equals(jc.phase()),
                    "取消确认后 journal 应为 CANCELLED，实际 " + (jc == null ? null : jc.phase()));
            check(jc.pushedBatches() == 1, "journal 应记录 1 个已推批，实际 " + jc.pushedBatches());
            check(jc.pendingBatches() >= 1 && jc.remainingBytes() >= 0,
                    "journal 应保留未推批计数: pending=" + jc.pendingBatches() + " remaining=" + jc.remainingBytes());
            check(jc.batches().stream().anyMatch(PushJournal.Batch::isPushed), "应有 PUSHED 批");
            check(jc.batches().stream().anyMatch(b -> PushJournal.BATCH_COMMITTED.equals(b.state())),
                    "应有未推的 COMMITTED 批（sha 已记录）: " + jc.batches());
            check(jc.lastError() != null && jc.lastError().contains("取消"), "lastError 应说明取消: " + jc.lastError());

            // 取消会强杀整棵 git 进程树（含慢 hook 的 sh/sleep）→ slow.finished 不应出现；短暂确认后移除 slow.flag，
            // 保留旧 control.json（L-01 回归：取消确认后立即 --resume，旧取消请求
            // 仍在 state-dir，且 requestedAtMs 可能距 resume 启动 <2s）。helper 必须忽略“早于本次 startedAtMs”
            // 的旧 control，而不是把它当成本次取消再次中止 resume。
            sleep(350L);
            check(!Files.exists(f.bare().resolve("slow.finished")), "取消应终止 hook 进程树（slow.finished 不应出现）");
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            Files.deleteIfExists(f.bare().resolve("slow.started"));
            check(Files.isRegularFile(HelperIpc.controlFile(sd, key)), "夹具自检：旧 control.json 应仍在（保留旧取消请求）");
            List<String> aRetry = new ArrayList<>(args(f, parent.pid(), 5, sd, "false", null));
            aRetry.add("--resume");
            aRetry.add("--timeout-seconds");
            aRetry.add("20");
            retry = startHelper(log2, aRetry, null);
            int exit2 = retry.awaitExit(30000L);
            check(exit2 == 0, "--resume 续推 helper 应 exit 0，实际 " + exit2 + "; log=" + tail(retry.log()));
            HelperIpc.State fin2 = HelperIpc.readState(sd, key);
            check(fin2 != null && fin2.isFinal() && HelperIpc.PHASE_DONE.equals(fin2.phase()),
                    "resume 后 state 应为终态 DONE（未被旧 control 再次取消），实际 "
                            + (fin2 == null ? null : fin2.phase()) + "; log=" + tail(retry.log()));
            String finalHead = head(f.b());
            check(!finalHead.equals(localMid), "resume 应补完剩余批次（产生新提交）");
            check(finalHead.equals(remoteHead(f.bare(), "main")), "resume 后远端应到达最终 HEAD");
            check(fin2.pendingRemaining() == 0, "resume 后 pendingRemaining 应为 0");
            check(fin2.pendingPushed() >= 1, "resume 应先补推被取消时保留的提交，实际 pendingPushed=" + fin2.pendingPushed());
            PushJournal.Plan jr = PushJournal.read(journal);
            check(jr != null && jr.isCompleted(), "取消(CANCELLED)后 --resume 成功 → journal 应 COMPLETED，实际 "
                    + (jr == null ? null : jr.phase()));
            check(jr.pendingBatches() == 0 && jr.remainingBytes() == 0, "resume 完成后 pending/remaining 应 0");
            check(jr.batches().stream().allMatch(PushJournal.Batch::isPushed), "resume 后所有批应 PUSHED: " + jr.batches());
            check(jr.pushedBatches() == jr.batches().size(), "pushedBatches 应等于批数");
            check(jr.runId().equals(jc.runId()) && jr.createdAt() == jc.createdAt(),
                    "--resume 应沿用旧 journal 的 runId/createdAt");
            check(HelperIpc.readAck(sd, key) == null, "旧 control 应被忽略且不写新 ack（旧 ack 在启动时清理）");
            check(retry.log().contains("ignored stale control"), "resume 日志应记录忽略旧 control: " + tail(retry.log()));
            check(retry.log().contains("[STAGE=RESUME]") && !retry.log().contains("[STAGE=CANCELLED]"),
                    "resume 应走 RESUME 且不得被旧 control 再次取消");
            List<String> tree = treePaths(f.bare(), "refs/heads/main");
            check(tree.contains("new1.txt") && tree.contains("new2.txt") && tree.contains(".gitignore"),
                    "最终远端树应含全部文件: " + tree);
            check(retry.log().contains("[STAGE=SYNC_OK]"), "续推日志应含 SYNC_OK");
            return "firstBatchKept=" + shortSha(remoteMid) + " cancelledAt=" + shortSha(localMid)
                    + " exit=0 ack=CANCELLED; --resume with stale control exit=0 journal=COMPLETED head="
                    + shortSha(finalHead);
        } finally {
            parent.destroyForcibly();
            if (helper != null) {
                helper.kill();
            }
            if (retry != null) {
                retry.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /** autoPush 已结束（NO_CHANGES 终态、helper 仍在 dwell 停留）后收到取消 → ack=ALREADY_DONE、state 不变、exit 0。 */
    private static String scenarioAlreadyDone(Path runDir) throws Exception {
        Fixture f = fixture("already-done");
        Path sd = runDir.resolve("state/already-done");
        Path log0 = runDir.resolve("logs/already-done-settle.log");
        Path log = runDir.resolve("logs/already-done.log");
        long dead = deadPid();
        HelperProc settle = null;
        HelperProc helper = null;
        try {
            String key = HelperIpc.repoKey(f.b());
            // 先跑一次：提交受管 .gitignore（首次 autoPush 会创建 .gitignore → DONE）。
            settle = startHelper(log0, args(f, dead, 5, sd, "false", null), null);
            int settleExit = settle.awaitExit(25000L);
            check(settleExit == 0, "settle helper 应 exit 0，实际 " + settleExit + "; log=" + tail(settle.log()));
            HelperIpc.State settled = HelperIpc.readState(sd, key);
            check(settled != null && settled.isFinal() && HelperIpc.PHASE_DONE.equals(settled.phase()),
                    "settle 后应为 DONE，实际 " + (settled == null ? null : settled.phase()));
            String settledHead = head(f.b());

            // 第二次：仓库已干净 → autoPush 立即 noChanges；--tray true --dwell-seconds 5 使 helper 在终态后停留，
            // 期间写 control 取消 → watcher 看到终态，写 ALREADY_DONE，不改 state。
            List<String> a = new ArrayList<>(args(f, dead, 5, sd, "true", null));
            a.add("--dwell-seconds");
            a.add("5");
            helper = startHelper(log, a, null);
            check(waitFor(() -> {
                HelperIpc.State s = HelperIpc.readState(sd, key);
                return s != null && s.isFinal() && HelperIpc.PHASE_NO_CHANGES.equals(s.phase());
            }, 12000), "第二次运行应到终态 NO_CHANGES; log=" + tail(helper.log()));
            sampleMemory("already_done/dwell-tray", helper.pid());
            long finalUpdatedAt = HelperIpc.readState(sd, key).updatedAtMs();
            check(helper.alive(), "dwell 期间 helper 应仍存活（可处理取消请求）");
            String rid = HelperIpc.newRequestId();
            HelperIpc.writeControl(sd, key, rid);
            check(waitFor(() -> {
                HelperIpc.Ack x = HelperIpc.readAck(sd, key);
                return x != null && rid.equals(x.requestId());
            }, 5000), "终态后的取消应得 ack; log=" + tail(helper.log()));
            HelperIpc.Ack ack = HelperIpc.readAck(sd, key);
            check(HelperIpc.ACK_ALREADY_DONE.equals(ack.status()), "ack.status 应为 ALREADY_DONE，实际 " + ack.status() + " msg=" + ack.message());
            HelperIpc.State after = HelperIpc.readState(sd, key);
            check(HelperIpc.PHASE_NO_CHANGES.equals(after.phase()) && after.isFinal(), "state 应保持 NO_CHANGES 终态");
            check(after.updatedAtMs() == finalUpdatedAt, "ALREADY_DONE 不应改写 state（updatedAtMs 不变）");
            int exit = helper.awaitExit(15000L);
            check(exit == 0, "ALREADY_DONE 场景 helper 应 exit 0，实际 " + exit + "; log=" + tail(helper.log()));
            check(settledHead.equals(head(f.b())), "NO_CHANGES 不得产生新提交");
            String lg = helper.log();
            check(lg.contains("ALREADY_DONE"), "日志应含 ALREADY_DONE");
            check(lg.contains("[STAGE=DWELL]"), "日志应含 DWELL（--tray true 时终态后停留）");
            check(hasTrayLine(lg), "应记录 traySupported");
            PushJournal.Plan jdone = PushJournal.read(PushJournal.defaultFile(f.b()));
            check(jdone != null && jdone.isCompleted() && jdone.pendingBatches() == 0 && jdone.remainingBytes() == 0,
                    "NO_CHANGES 后 journal 应 COMPLETED/pending=0/remaining=0");
            return "ack=ALREADY_DONE state=NO_CHANGES unchanged exit=0; " + trayNote(lg);
        } finally {
            if (settle != null) {
                settle.kill();
            }
            if (helper != null) {
                helper.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /** 非取消失败：push 被拒 → FAILED/exit 1/本地提交保留；解除拒绝后再运行 → 续推成功 DONE。 */
    private static String scenarioFailureAndRetry(Path runDir) throws Exception {
        Fixture f = fixture("failure-and-retry");
        Path sd = runDir.resolve("state/failure-and-retry");
        Path log1 = runDir.resolve("logs/failure-and-retry-1.log");
        Path log2 = runDir.resolve("logs/failure-and-retry-2.log");
        long dead = deadPid();
        HelperProc h1 = null;
        HelperProc h2 = null;
        try {
            write(f.b().resolve("new.txt"), "must-survive-rejected-push\n");
            installRejectAll(f);
            write(f.bare().resolve("reject.flag"), "1");
            String base = remoteHead(f.bare(), "main");
            String key = HelperIpc.repoKey(f.b());
            h1 = startHelper(log1, args(f, dead, 5, sd, "false", null), null);
            int exit1 = h1.awaitExit(30000L);
            check(exit1 == 1, "非取消失败应 exit 1，实际 " + exit1 + "; log=" + tail(h1.log()));
            HelperIpc.State failed = HelperIpc.readState(sd, key);
            check(failed != null && failed.isFinal() && HelperIpc.PHASE_FAILED.equals(failed.phase()),
                    "失败后 state 应为终态 FAILED，实际 " + (failed == null ? null : failed.phase()));
            check(failed.commitsCreated() >= 1, "失败前已建本地提交必须保留并计数，实际 " + failed.commitsCreated());
            check(failed.pendingRemaining() >= 1, "失败后应有未推提交");
            check(!"NONE".equals(failed.errorCode()), "errorCode 应记录失败分类，实际 " + failed.errorCode());
            check(failed.cancelRequested() == false, "未发取消 → cancelRequested=false");
            check(base.equals(remoteHead(f.bare(), "main")), "失败时远端不得变化");
            String localKept = head(f.b());
            check(!base.equals(localKept), "本地提交必须保留");
            check(Files.exists(f.b().resolve("new.txt")), "工作区文件必须保留");
            check(HelperIpc.readAck(sd, key) == null, "非取消场景不应写 ack");
            String lg1 = h1.log();
            check(lg1.contains("[STAGE=SYNC_FAILED]") && lg1.contains("[STAGE=DONE] exitCode=1"), "失败日志阶段/退出码");
            check(lg1.contains("本地") && (lg1.contains("保留") || lg1.contains("重试")), "失败日志应提示本地保留/可重试");
            Path journal = PushJournal.defaultFile(f.b());
            PushJournal.Plan jf = PushJournal.read(journal);
            check(jf != null && PushJournal.PHASE_FAILED.equals(jf.phase()),
                    "非取消失败后 journal 应为 FAILED，实际 " + (jf == null ? null : jf.phase()));
            check(jf.pendingBatches() >= 1 && jf.pushedBatches() == 0, "失败后 journal 应记录未推批");
            check(jf.batches().stream().anyMatch(b -> PushJournal.BATCH_COMMITTED.equals(b.state())),
                    "失败后应有 COMMITTED 未推批: " + jf.batches());

            Files.deleteIfExists(f.bare().resolve("reject.flag"));
            h2 = startHelper(log2, args(f, dead, 5, sd, "false", null), null);
            int exit2 = h2.awaitExit(30000L);
            check(exit2 == 0, "解除拒绝后重试应 exit 0，实际 " + exit2 + "; log=" + tail(h2.log()));
            HelperIpc.State ok = HelperIpc.readState(sd, key);
            check(ok != null && ok.isFinal() && HelperIpc.PHASE_DONE.equals(ok.phase()),
                    "重试成功后 state 应为 DONE，实际 " + (ok == null ? null : ok.phase()));
            check(localKept.equals(head(f.b())), "重试不得重做提交（HEAD 应仍为 localKept）");
            check(localKept.equals(remoteHead(f.bare(), "main")), "重试后远端应到达本地保留提交");
            check(ok.pendingPushed() >= 1 && ok.pendingRemaining() == 0, "重试应补推遗留提交并清零 pending");
            check(treePaths(f.bare(), "refs/heads/main").contains("new.txt"), "重试后远端树应含 new.txt");
            check(h2.log().contains("[STAGE=SYNC_OK]"), "重试日志应含 SYNC_OK");
            PushJournal.Plan jf2 = PushJournal.read(journal);
            check(jf2 != null && jf2.isCompleted() && jf2.pendingBatches() == 0 && jf2.remainingBytes() == 0,
                    "重试成功后 journal 应 COMPLETED 且 pending/remaining=0");
            check(jf2.batches().stream().allMatch(PushJournal.Batch::isPushed), "重试后所有批应 PUSHED");
            return "failed exit=1 errorCode=" + failed.errorCode() + " commitsKept=" + failed.commitsCreated()
                    + " head=" + shortSha(localKept) + "; retry exit=0 DONE pendingPushed=" + ok.pendingPushed();
        } finally {
            if (h1 != null) {
                h1.kill();
            }
            if (h2 != null) {
                h2.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /**
     * 总超时 → journal TIMED_OUT/state FAILED/exit 1/helper 自行退出；随后 `--resume` 续推 journal 未完成批 +
     * 剩余工作区改动 → journal COMPLETED/state DONE/exit 0；已推首批保留、未重复推、runId 沿用。
     */
    private static String scenarioTimeoutAndResume(Path runDir) throws Exception {
        Fixture f = fixture("timeout-and-resume");
        Path sd = runDir.resolve("state/timeout-and-resume");
        Path log1 = runDir.resolve("logs/timeout-and-resume-timeout.log");
        Path log2 = runDir.resolve("logs/timeout-and-resume-resume.log");
        Path journal = PushJournal.defaultFile(f.b());
        Process parent = startDummyParent(1500L);
        HelperProc h1 = null;
        HelperProc h2 = null;
        try {
            write(f.b().resolve("new1.txt"), "batch-two\n");
            write(f.b().resolve("new2.txt"), "batch-three\n");
            installSlowPreReceive(f, 9);
            write(f.bare().resolve("slow.flag"), "1");
            String base = remoteHead(f.bare(), "main");
            String key = HelperIpc.repoKey(f.b());
            List<String> a1 = new ArrayList<>(args(f, parent.pid(), 5, sd, "false", null));
            a1.add("--push-batch-max-files");
            a1.add("1");
            a1.add("--timeout-seconds");
            a1.add("5");
            h1 = startHelper(log1, a1, null);
            check(waitFor(() -> Files.exists(f.bare().resolve("slow.started"))
                    && HelperIpc.PHASE_PUSHING.equals(phase(sd, key)), 30000),
                    "应进入 PUSHING 且第 2 批慢推阻塞; log=" + tail(h1.log()));
            int exit1 = h1.awaitExit(30000L);
            check(exit1 == 1, "总超时后 helper 应自行退出 exit 1，实际 " + exit1 + "; log=" + tail(h1.log()));
            String remoteAfter = remoteHead(f.bare(), "main");
            String localAfter = head(f.b());
            check(!base.equals(remoteAfter), "超时前首批应已推送（远端前进）");
            check(!remoteAfter.equals(localAfter), "超时后仍有未推提交（远端落后于本地）");
            PushJournal.Plan j1 = PushJournal.read(journal);
            check(j1 != null && PushJournal.PHASE_TIMED_OUT.equals(j1.phase()),
                    "超时后 journal 应为 TIMED_OUT，实际 " + (j1 == null ? null : j1.phase()));
            check(j1.pushedBatches() >= 1, "journal 应记录已推首批，实际 " + j1.pushedBatches());
            check(j1.pendingBatches() >= 1 && j1.remainingBytes() >= 0,
                    "journal 应保留未完成批: pending=" + j1.pendingBatches() + " remaining=" + j1.remainingBytes());
            check(j1.batches().stream().anyMatch(PushJournal.Batch::isPushed), "journal 应有 PUSHED 批");
            check(j1.batches().stream().anyMatch(b -> PushJournal.BATCH_COMMITTED.equals(b.state())),
                    "journal 应有 COMMITTED 未推批: " + j1.batches());
            check(j1.plannedBatches() >= 2, "plannedBatches 应 >=2，实际 " + j1.plannedBatches());
            check(j1.lastError() != null && j1.lastError().contains("超时"), "journal.lastError 应说明超时: " + j1.lastError());
            HelperIpc.State s1 = HelperIpc.readState(sd, key);
            check(s1 != null && s1.isFinal(), "超时后 state 应为终态");
            check(HelperIpc.PHASE_FAILED.equals(s1.phase()), "超时后 state.phase 应为 FAILED，实际 " + s1.phase());
            check(s1.message().contains("超时") && s1.message().contains("保留"), "state.message 应说明超时/保留: " + s1.message());
            check(s1.cancelRequested() == false, "总超时不是 control 取消（cancelRequested=false）");
            String lg1 = h1.log();
            check(lg1.contains("[STAGE=TIMEOUT]") && lg1.contains("[STAGE=SYNC_FAILED]")
                    && lg1.contains("[STAGE=DONE] exitCode=1"), "超时日志应含 TIMEOUT/SYNC_FAILED/DONE exitCode=1");
            check(lg1.contains("后台推送超时") && lg1.contains("未完成批次已保留"), "应通知/记录“后台推送超时，未完成批次已保留”");
            check(!lg1.contains("取消超时"), "总超时不应误报取消超时");

            // 等慢 hook 子进程收尾；删 slow.flag 后 --resume 立即续推（不等待父进程；父进程已死）。
            sleep(350L);
            check(!Files.exists(f.bare().resolve("slow.finished")), "超时取消应终止 hook 进程树（slow.finished 不应出现）");
            Files.deleteIfExists(f.bare().resolve("slow.flag"));
            Files.deleteIfExists(f.bare().resolve("slow.started"));
            List<String> a2 = new ArrayList<>(args(f, parent.pid(), 5, sd, "false", null));
            a2.add("--push-batch-max-files");
            a2.add("1");
            a2.add("--resume");
            a2.add("--timeout-seconds");
            a2.add(Integer.toString(HelperTimeouts.resumePushSeconds(j1.remainingBytes())));
            h2 = startHelper(log2, a2, null);
            int exit2 = h2.awaitExit(40000L);
            check(exit2 == 0, "--resume 续推应 exit 0，实际 " + exit2 + "; log=" + tail(h2.log()));
            String finalHead = head(f.b());
            String finalRemote = remoteHead(f.bare(), "main");
            check(!finalHead.equals(localAfter), "resume 应提交流程剩余工作区改动（新提交）");
            check(finalHead.equals(finalRemote), "resume 后远端应到达最终 HEAD");
            List<String> tree = treePaths(f.bare(), "refs/heads/main");
            check(tree.contains("new1.txt") && tree.contains("new2.txt") && tree.contains(".gitignore"),
                    "resume 后远端树应含全部文件: " + tree);
            PushJournal.Plan j2 = PushJournal.read(journal);
            check(j2 != null && j2.isCompleted(), "resume 后 journal 应 COMPLETED，实际 " + (j2 == null ? null : j2.phase()));
            check(j2.pendingBatches() == 0 && j2.remainingBytes() == 0, "COMPLETED 后 pending/remaining 应为 0");
            check(j2.pushedBatches() == j2.batches().size(), "COMPLETED 后所有批应 PUSHED: " + j2.batches());
            check(j2.batches().stream().allMatch(PushJournal.Batch::isPushed), "批状态应全部 PUSHED");
            check(j2.runId().equals(j1.runId()) && j2.createdAt() == j1.createdAt(), "resume 应沿用 runId/createdAt");
            check(j2.batches().stream().anyMatch(b -> b.sha().equals(remoteAfter)), "原已推首批 SHA 应仍在 journal 且为 PUSHED");
            HelperIpc.State s2 = HelperIpc.readState(sd, key);
            check(s2 != null && s2.isFinal() && s2.gamePid() == parent.pid(), "resume state 应终态且 gamePid=当前父 pid");
            check(HelperIpc.PHASE_DONE.equals(s2.phase()), "resume 后 state 应为 DONE，实际 " + s2.phase());
            check(s2.localHead() != null && s2.localHead().equals(finalHead), "resume state.localHead 应等于最终 HEAD");
            String lg2 = h2.log();
            check(lg2.contains("[STAGE=RESUME]") && lg2.contains("[STAGE=SYNC_OK]")
                    && lg2.contains("[STAGE=DONE] exitCode=0"), "resume 日志应含 RESUME/SYNC_OK/DONE exitCode=0");
            check(lg2.contains("[JOURNAL] resume runId=" + j1.runId()), "resume 日志应记录沿用 runId");
            return "timeout: exit=1 journal=TIMED_OUT pushed=" + j1.pushedBatches() + "/" + j1.plannedBatches()
                    + " remote=" + shortSha(remoteAfter) + "; resume: exit=0 DONE head=" + shortSha(finalHead)
                    + " journal=COMPLETED batches=" + j2.batches().size() + " runIdKept=true";
        } finally {
            parent.destroyForcibly();
            if (h1 != null) {
                h1.kill();
            }
            if (h2 != null) {
                h2.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /** token canary（env 优先 / 带 BOM 的 token-file）+ --tray true 实际 traySupported 记录 + 不泄漏检查。 */
    private static String scenarioTrayAndTokenCanary(Path runDir) throws Exception {
        Fixture f = fixture("tray-and-token");
        Path sd = runDir.resolve("state/tray-and-token");
        Path log1 = runDir.resolve("logs/tray-and-token-env.log");
        Path log2 = runDir.resolve("logs/tray-and-token-file.log");
        Path tokenFile = runDir.resolve("token/token.txt");
        long dead = deadPid();
        String canaryEnv = "ghp_HARNESS_ENV_CANARY_9f3a7c1e5b2d";
        String canaryFile = "ghp_HARNESS_FILE_CANARY_4a6e8b0c2d1f";
        HelperProc h1 = null;
        HelperProc h2 = null;
        try {
            write(f.b().resolve("new.txt"), "tray-token-content\n");
            write(tokenFile, "\uFEFF# SaveSync token file (harness)\n\n" + canaryFile + "\n");
            String key = HelperIpc.repoKey(f.b());
            String base = remoteHead(f.bare(), "main");

            List<String> a1 = new ArrayList<>(args(f, dead, 5, sd, "true", null));
            a1.add("--token-env");
            a1.add("SAVESYNC_GITHUB_TOKEN");
            a1.add("--token-file");
            a1.add(tokenFile.toString());
            a1.add("--dwell-seconds");
            a1.add("1");
            h1 = startHelper(log1, a1, env("SAVESYNC_GITHUB_TOKEN", canaryEnv));
            int exit1 = h1.awaitExit(30000L);
            check(exit1 == 0, "tray/env-token 场景应 exit 0，实际 " + exit1 + "; log=" + tail(h1.log()));
            String lg1 = h1.log();
            check(lg1.contains("tokenSource=env:SAVESYNC_GITHUB_TOKEN tokenPresent=true"), "env token 应生效（仅记录来源）");
            check(hasTrayLine(lg1), "应记录 traySupported=true|false");
            check(!lg1.contains(canaryEnv) && !lg1.contains(canaryFile), "token canary 不得出现在日志");
            check(!readIfExists(HelperIpc.stateFile(sd, key)).contains(canaryEnv), "token canary 不得出现在 state");
            check(!readIfExists(HelperIpc.ackFile(sd, key)).contains(canaryEnv), "token canary 不得出现在 ack");
            String h1Head = head(f.b());
            check(!base.equals(h1Head) && h1Head.equals(remoteHead(f.bare(), "main")), "env token 运行应推送成功");
            HelperIpc.State s1 = HelperIpc.readState(sd, key);
            check(s1 != null && s1.isFinal() && HelperIpc.PHASE_DONE.equals(s1.phase()), "env 运行应 DONE");
            check(lg1.contains("[STAGE=DWELL]"), "--tray true 且 dwell>0 应停留 DWELL");
            String tray1 = trayNote(lg1);

            // 第二次：仅 token-file（带 BOM、# 注释、首条有效行）；不设置 env；--tray false。
            write(f.b().resolve("second.txt"), "token-file-run\n");
            List<String> a2 = new ArrayList<>(args(f, dead, 5, sd, "false", null));
            a2.add("--token-env");
            a2.add("SAVESYNC_HELPER_TOKEN_ABSENT");
            a2.add("--token-file");
            a2.add(tokenFile.toString());
            h2 = startHelper(log2, a2, null);
            int exit2 = h2.awaitExit(30000L);
            check(exit2 == 0, "token-file 场景应 exit 0，实际 " + exit2 + "; log=" + tail(h2.log()));
            String lg2 = h2.log();
            check(lg2.contains("tokenSource=file:" + tokenFile), "token-file 应生效（仅记录路径/来源）");
            check(lg2.contains("tokenPresent=true"), "token-file 应读到 token");
            check(!lg2.contains(canaryFile) && !lg2.contains(canaryEnv), "token-file canary 不得出现在日志");
            check(lg2.contains("traySupported=false"), "--tray false 时日志应含 traySupported=false");
            check(!lg2.contains("[STAGE=DWELL]"), "--tray false 不应停留 DWELL");
            check(!readIfExists(HelperIpc.stateFile(sd, key)).contains(canaryFile), "token-file canary 不得出现在 state");
            String head = head(f.b());
            check(head.equals(remoteHead(f.bare(), "main")), "token-file 运行应推送成功");
            check(treePaths(f.bare(), "refs/heads/main").contains("second.txt"), "远端树应含 second.txt");
            return "envToken+fileToken(BOM) ok; no canary in log/state/ack; tray(env-run)=" + tray1
                    + "; --tray false -> traySupported=false, no dwell";
        } finally {
            if (h1 != null) {
                h1.kill();
            }
            if (h2 != null) {
                h2.kill();
            }
            deleteTree(f.caseDir());
        }
    }

    /** --help → exit 0 + 用法；缺少必填/未知参数/相对 repo → exit 2。 */
    private static String scenarioUsageAndHelp(Path runDir) throws Exception {
        Result help = runRaw(List.of("--help"), runDir.resolve("logs/help.txt"));
        check(help.exitCode() == 0, "--help 应 exit 0，实际 " + help.exitCode());
        check(help.output().contains("PushHelperMain") && help.output().contains("--parent-pid")
                && help.output().contains("--state-dir") && help.output().contains("退出码"), "--help 应含用法/参数/退出码");
        Result missing = runRaw(List.of(), runDir.resolve("logs/usage-missing.txt"));
        check(missing.exitCode() == 2, "缺必填参数应 exit 2，实际 " + missing.exitCode());
        check(missing.output().contains("缺少必填参数"), "错误信息应说明缺少必填参数");
        Result relative = runRaw(List.of("--repo", "relative/path", "--parent-pid", "1"),
                runDir.resolve("logs/usage-relative.txt"));
        check(relative.exitCode() == 2, "相对 --repo 应 exit 2，实际 " + relative.exitCode());
        Result unknown = runRaw(List.of("--repo", fakeAbs(), "--parent-pid", "1", "--bogus", "x"),
                runDir.resolve("logs/usage-unknown.txt"));
        check(unknown.exitCode() == 2, "未知参数应 exit 2，实际 " + unknown.exitCode());
        check(unknown.output().contains("未知参数"), "应提示未知参数");
        Result badInterval = runRaw(List.of("--repo", fakeAbs(), "--parent-pid", "1", "--interval-seconds", "4"),
                runDir.resolve("logs/usage-interval.txt"));
        check(badInterval.exitCode() == 2, "interval=4 应 exit 2，实际 " + badInterval.exitCode());
        return "help exit=0; missing/relative/unknown/interval=4 all exit=2";
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static String fakeAbs() {
        return ROOT.resolve("does-not-matter").toAbsolutePath().toString();
    }

    /** 标准 helper 参数（不含 --log-file，由 startHelper 追加）。 */
    private static List<String> args(Fixture f, long parentPid, int interval, Path stateDir, String tray, String unused) {
        List<String> a = new ArrayList<>();
        a.add("--repo");
        a.add(f.b().toAbsolutePath().toString());
        a.add("--parent-pid");
        a.add(Long.toString(parentPid));
        a.add("--interval-seconds");
        a.add(Integer.toString(interval));
        a.add("--branch");
        a.add("main");
        a.add("--allowed-remote");
        a.add(f.bare().toAbsolutePath().toString());
        a.add("--author-name");
        a.add("SaveSync");
        a.add("--author-email");
        a.add("savesync@localhost");
        a.add("--state-dir");
        a.add(stateDir.toAbsolutePath().toString());
        a.add("--tray");
        a.add(tray);
        return a;
    }

    private static HelperIpc.State stateOf(Path sd, Fixture f) {
        return HelperIpc.readState(sd, HelperIpc.repoKey(f.b()));
    }

    private static String phase(Path sd, String key) {
        HelperIpc.State s = HelperIpc.readState(sd, key);
        return s == null ? null : s.phase();
    }

    private static void check(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }

    private static String shortSha(String sha) {
        return sha == null ? "(none)" : sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    private static String tail(String text) {
        if (text == null) {
            return "(no log)";
        }
        String[] lines = text.split("\\R");
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, lines.length - 12);
        for (int i = from; i < lines.length; i++) {
            sb.append("\n      | ").append(lines[i]);
        }
        return sb.toString();
    }

    private static String trayNote(String log) {
        Matcher m = Pattern.compile(TRAY_PATTERN).matcher(log);
        return m.find() ? "traySupported=" + m.group(1) : "traySupported=?";
    }

    private static boolean hasTrayLine(String log) {
        return log != null && Pattern.compile(TRAY_PATTERN).matcher(log).find();
    }

    private static Result runRaw(List<String> args, Path outFile) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(MAIN_CLASSES.toString());
        cmd.add("dev.savesync.helper.PushHelperMain");
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(PROJECT.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(outFile.toFile());
        Process p = pb.start();
        try {
            boolean done = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new Result(-1, "TIMEOUT");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
        return new Result(p.exitValue(), readIfExists(outFile));
    }
}
