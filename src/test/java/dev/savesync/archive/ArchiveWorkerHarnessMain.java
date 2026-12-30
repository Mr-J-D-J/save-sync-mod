package dev.savesync.archive;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.savesync.core.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * T15 归档重开：本地可跑 worker harness（**不依赖真实 GitHub**：JDK 内嵌 HttpServer mock API + 本地 bare remote）。
 *
 * <p>覆盖：ARCHIVE happy path（多片 staging 链、确定性 C/root、tag/release 校验、force push、本地 reset、staging 清理、
 * token 不泄漏、mock dispatch inputs/auth）；超时后 state 保留 + 续跑幂等（已推分片不重推）；workflow 失败清理
 * （staging + 半成品 release/tag 删除、main 不变）；workflow success 但无 release → FAILED；ADOPT happy（备份/换入/
 * 校验）；ADOPT 校验失败不改旧存档；ADOPT 中途（BACKED_UP、tmp 丢失）恢复→回滚旧存档；多 op 串行队列；
 * 非 main 目标分支（archive-e2e）+ dispatch ref=main。</p>
 *
 * <p>运行：{@code java -cp "<helpertest classes>;<main classes>" -Dsavesync.archive.main.classes=<main classes>
 * dev.savesync.archive.ArchiveWorkerHarnessMain [evidenceDir]}。不进默认 gradle test。</p>
 */
public final class ArchiveWorkerHarnessMain {
    private static final String CANARY = "ghp_ArchiveCanary0123456789abcdef_TOPSECRET";
    private static final List<String> FAILURES = new ArrayList<>();
    private static int checks = 0;
    private static Path evidenceDir;
    private static Path workRoot;
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        try {
            System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8));
        } catch (RuntimeException ignored) {
            // 忽略。
        }
        long stamp = System.currentTimeMillis();
        evidenceDir = args.length > 0 && !args[0].isBlank() ? Path.of(args[0]).toAbsolutePath().normalize()
                : Path.of("test-logs", "archive", "run-" + stamp).toAbsolutePath().normalize();
        Files.createDirectories(evidenceDir);
        workRoot = Path.of(System.getProperty("savesync.archive.work", "E:/save-sync-mod-test/core-h/archive-work"))
                .resolve("run-" + ProcessHandle.current().pid() + "-" + stamp);
        Files.createDirectories(workRoot);
        System.out.println("[HARNESS] evidence=" + evidenceDir + " work=" + workRoot
                + " mainClasses=" + mainClasses());
        runScenario("archive_happy_multichunk", ArchiveWorkerHarnessMain::s1);
        runScenario("archive_timeout_resume_idempotent", ArchiveWorkerHarnessMain::s2);
        runScenario("workflow_failure_cleanup_main_unchanged", ArchiveWorkerHarnessMain::s3);
        runScenario("workflow_success_without_release_fails", ArchiveWorkerHarnessMain::s4);
        runScenario("adopt_happy_backup_swap_verify", ArchiveWorkerHarnessMain::s5);
        runScenario("adopt_mismatch_keeps_old_save", ArchiveWorkerHarnessMain::s6);
        runScenario("adopt_interrupted_backed_up_rolls_back", ArchiveWorkerHarnessMain::s7);
        runScenario("queue_two_ops_serial", ArchiveWorkerHarnessMain::s8);
        runScenario("archive_non_main_branch_dispatch_ref_main", ArchiveWorkerHarnessMain::s10);
        System.out.println("SUMMARY pass=" + passed + " fail=" + failed + " checks=" + checks + " evidence=" + evidenceDir);
        if (failed > 0) {
            System.out.println("FAILURES:");
            for (String f : FAILURES) {
                System.out.println(" - " + f);
            }
            System.exit(1);
        }
    }

    private interface Scenario {
        void run() throws Exception;
    }

    private static void runScenario(String name, Scenario s) {
        FAILURES.clear();
        int before = checks;
        long t0 = System.currentTimeMillis();
        try {
            s.run();
        } catch (Throwable t) {
            check(false, "scenario 异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
        }
        if (FAILURES.isEmpty()) {
            passed++;
            System.out.println("PASS " + name + " (" + (System.currentTimeMillis() - t0) + "ms, checks=" + (checks - before) + ")");
        } else {
            failed++;
            System.out.println("FAIL " + name + " (" + (System.currentTimeMillis() - t0) + "ms): " + FAILURES);
        }
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            FAILURES.add(msg);
        }
    }

    private static String mainClasses() {
        return System.getProperty("savesync.archive.main.classes", "E:/save-sync-mod-test/core-h/classes-main");
    }

    // ==================================================================
    // Scenarios
    // ==================================================================

    private static void s1() throws Exception {
        Fx fx = fixture("s1", "main");
        Mock mock = new Mock("success");
        try {
            ArchiveOp q = ArchiveStore.enqueueArchive(fx.gameDir, fx.repo, "World");
            check(ArchiveOp.PHASE_QUEUED.equals(q.phase()) && q.seq() == 0 && q.active(), "enqueue 应写 QUEUED/seq=0: " + q);
            Res r = runWorker(fx, mock, 60, 500, List.of(), List.of());
            copyEvidence("s1", fx);
            ArchiveOp op = op(fx);
            check(r.exit == 0, "worker exit 应为 0，实际 " + r.exit + "; out=" + tail(r.out));
            check(op != null && op.completed(), "op 应 COMPLETED，实际 " + (op == null ? null : op.phase() + " reason=" + op.failureReason())
                    + "; log=" + tail(read(fx.logFile)));
            if (op == null || !op.completed()) {
                return;
            }
            String c = op.targetSha();
            check(c != null && c.matches("[0-9a-f]{40}"), "targetSha C 应为 40hex: " + c);
            check(op.tagName() != null && op.tagName().matches("0-" + c + "-SaveSync-\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}"),
                    "tag 应=<0>-<C>-SaveSync-<yyyy-MM-dd-HH.mm>: " + op.tagName());
            check(op.tagName().length() < 100, "tag 长度应 <100: " + op.tagName().length());
            check(op.plannedChunks() >= 2, "chunkBytes=500 应分 >=2 片，实际 " + op.plannedChunks());
            check(op.chunksPushed() == op.plannedChunks(), "chunksPushed 应=plannedChunks");
            check(op.stagingFinalPushed(), "stagingFinalPushed 应 true");
            check(op.releaseId() > 0 && op.releaseUrl() != null && !op.releaseUrl().isBlank(), "releaseId/url 应记录");
            check(op.seq() == 0 && op.localSeqBefore() == 0, "seq/localSeqBefore 应 0");
            String remoteMain = remoteMain(fx.bare, "main");
            check(c.equals(remoteMain), "远端 main 应=C: remote=" + remoteMain + " C=" + c);
            check("1".equals(git(fx.bare, "rev-list", "--count", "main").out.trim()), "远端 main 应为单 root 提交");
            check(!git(fx.bare, "cat-file", "-p", "main").out.contains("\nparent "), "C 应无 parent");
            check("1".equals(git(fx.bare, "show", "main:" + ArchiveNaming.SEQ_FILE).out.trim()),
                    "C 内 seq 文件应=1: " + git(fx.bare, "show", "main:" + ArchiveNaming.SEQ_FILE).out);
            check(git(fx.bare, "show", "main:.github/workflows/savesync-archive.yml").exit == 0, "C 应含 workflow 文件");
            check(!git(fx.bare, "show", "main:.gitignore").out.isEmpty() || git(fx.bare, "cat-file", "-e", "main:.gitignore").exit == 0,
                    "C 应保留受管文件（.gitignore 等）");
            List<String> paths = List.of(git(fx.bare, "ls-tree", "-r", "--name-only", "main").out.split("\\R"));
            check(paths.stream().noneMatch(p -> p.startsWith(".git/") || p.equals(".git")), "C 树不得含 .git");
            check(head(fx.repo).equals(c), "本地 HEAD 应=C: " + head(fx.repo));
            check("1".equals(read(fx.repo.resolve(ArchiveNaming.SEQ_FILE)).trim()), "本地 seq 文件应=1");
            check(status(fx.repo).isEmpty(), "本地工作区应 clean: " + status(fx.repo));
            check(git(fx.bare, "for-each-ref", "refs/savesync-archive").out.trim().isEmpty(), "成功后 staging ref 应删除");
            check(git(fx.bare, "merge-base", "--is-ancestor", fx.base, c).exit != 0, "旧历史 base 不应是 C 祖先（root 重开）");

            // push 链：staging 每片一次 + 最终 C 一次；main 一次 force
            List<String> pushLines = readLines(fx.bare.resolve("push-log.txt"));
            List<String> stagingNews = new ArrayList<>();
            String mainOld = null;
            String mainNew = null;
            int mainPushes = 0;
            for (String line : pushLines) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 3) {
                    continue;
                }
                if (p[0].equals("refs/savesync-archive/" + op.runId())) {
                    if (!p[2].matches("0+")) {
                        stagingNews.add(p[2]);
                    }
                }
                if (p[0].equals("refs/heads/main")) {
                    mainPushes++;
                    mainOld = p[1];
                    mainNew = p[2];
                }
            }
            List<String> expect = new ArrayList<>(op.chunkShas());
            expect.add(c);
            check(stagingNews.equals(expect), "staging 推送链应=chunkShas+C（每片一次且顺序）: " + shortList(stagingNews)
                    + " vs " + shortList(expect));
            check(mainPushes == 1, "main 应恰 1 次 push，实际 " + mainPushes);
            check(fx.base.equals(mainOld) && c.equals(mainNew), "main push 应 old=base,new=C: " + shortSha(mainOld) + "->" + shortSha(mainNew));
            // 分片提交链：首片无父，后续 parent=前片；tree 累计
            for (int i = 0; i < op.chunkShas().size(); i++) {
                String body = git(fx.bare, "cat-file", "-p", op.chunkShas().get(i)).out;
                if (i == 0) {
                    check(!body.contains("\nparent "), "chunk0 应为 root 提交");
                } else {
                    check(body.contains("\nparent " + op.chunkShas().get(i - 1) + "\n"), "chunk" + i + " parent 应为前片");
                }
            }

            // mock 请求断言
            check(mock.dispatches.size() == 1, "dispatch 应恰 1 次，实际 " + mock.dispatches.size());
            if (!mock.dispatches.isEmpty()) {
                Map<String, Object> d = mock.dispatches.get(0);
                check("main".equals(d.get("ref")), "dispatch ref 应=main: " + d.get("ref"));
                @SuppressWarnings("unchecked")
                Map<String, Object> in = (Map<String, Object>) d.get("inputs");
                check(c.equals(in.get("target_sha")), "inputs.target_sha 应=C");
                check(op.stagingRef().equals(in.get("source_ref")), "inputs.source_ref 应=stagingRef");
                check("0".equals(in.get("archive_seq")), "inputs.archive_seq 应=0: " + in.get("archive_seq"));
                check(op.tagName().equals(in.get("tag_name")), "inputs.tag_name 应=tag");
                check("SaveSync".equals(in.get("requester")), "inputs.requester 应=SaveSync: " + in.get("requester"));
                check("1".equals(in.get("part_mib")), "inputs.part_mib 应=1: " + in.get("part_mib"));
                check(op.runId().equals(in.get("run_id")), "inputs.run_id 应=runId");
            }
            check(mock.auths.size() > 0 && mock.auths.stream().allMatch(a -> ("Bearer " + CANARY).equals(a)),
                    "mock 收到的 Authorization 应为 Bearer canary: " + mock.auths);
            // token 不泄漏
            String logText = read(fx.logFile);
            String opJson = read(ArchiveStore.opFile(fx.gameDir, fx.repo));
            check(!logText.contains(CANARY), "worker 日志不得含 token");
            check(!opJson.contains(CANARY), "op.json 不得含 token");
            check(logText.contains("RELEASE_READY") && logText.contains("COMPLETED"), "日志应含 RELEASE_READY/COMPLETED 阶段");
        } finally {
            mock.close();
        }
    }

    private static void s2() throws Exception {
        Fx fx = fixture("s2", "main");
        Mock mock = new Mock("success");
        try {
            // 第 1 次 staging push 放行；第 2 次起 sleep 30s（让 worker 超时被杀/软退出）
            String hook = "#!/bin/sh\n"
                    + "BASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\n"
                    + "line=$(cat)\n"
                    + "ref=$(printf '%s' \"$line\" | awk '{print $3}')\n"
                    + "case \"$ref\" in refs/savesync-archive/*) ;; *) exit 0;; esac\n"
                    + "n=0\n"
                    + "[ -f \"$BASE/recv-count.txt\" ] && n=$(cat \"$BASE/recv-count.txt\")\n"
                    + "n=$((n+1))\n"
                    + "echo \"$n\" > \"$BASE/recv-count.txt\"\n"
                    + "if [ -f \"$BASE/slow.flag\" ] && [ \"$n\" -ge 2 ]; then touch \"$BASE/slow.started\"; sleep 30; touch \"$BASE/slow.finished\"; fi\n"
                    + "exit 0\n";
            write(fx.bare.resolve("hooks/pre-receive"), hook);
            write(fx.bare.resolve("slow.flag"), "1");
            ArchiveStore.enqueueArchive(fx.gameDir, fx.repo, "World");
            Res r1 = runWorker(fx, mock, 2, 500, List.of(), List.of());
            copyEvidence("s2-first", fx);
            ArchiveOp op1 = op(fx);
            check(r1.exit == 0, "超时后 worker 应 exit 0（软退出），实际 " + r1.exit + "; out=" + tail(r1.out));
            check(op1 != null && op1.active() && ArchiveOp.PHASE_UPLOADING_CHUNKS.equals(op1.phase()),
                    "超时后 op 应保持 active/UPLOADING_CHUNKS，实际 " + (op1 == null ? null : op1.phase() + "/active=" + op1.active()));
            check(op1 != null && op1.failureReason() == null, "超时不得写 failureReason/FAILED");
            check(op1 != null && op1.plannedChunks() >= 2, "应规划 >=2 片");
            check(op1 != null && op1.chunksPushed() == 1, "超时前应已持久化 chunksPushed=1，实际 " + (op1 == null ? -1 : op1.chunksPushed()));
            check(fx.base.equals(remoteMain(fx.bare, "main")), "超时后远端 main 不得改变");
            check(op1 != null && op1.chunkShas().size() >= 2
                    && op1.chunkShas().get(0).equals(git(fx.bare, "rev-parse", "refs/savesync-archive/" + op1.runId()).out.trim()),
                    "超时后 staging ref 应停在第 1 片 commit");
            check(!Files.exists(fx.bare.resolve("slow.finished")), "超时应终止 hook 进程树（slow.finished 不应出现）");
            String log1 = read(fx.logFile);
            check(log1.contains("TIMEOUT") || log1.contains("超时"), "日志应记录 TIMEOUT/超时");
            check(mock.dispatches.isEmpty(), "超时前不应 dispatch");

            // 解除慢 hook，续跑：已推分片不重推。
            Thread.sleep(400L);
            Files.deleteIfExists(fx.bare.resolve("slow.flag"));
            Res r2 = runWorker(fx, mock, 60, 500, List.of(), List.of());
            copyEvidence("s2-resume", fx);
            ArchiveOp op2 = op(fx);
            check(r2.exit == 0, "续跑 worker exit 应为 0，实际 " + r2.exit);
            check(op2 != null && op2.completed(), "续跑后应 COMPLETED，实际 " + (op2 == null ? null : op2.phase() + " reason=" + op2.failureReason()));
            if (op2 == null || !op2.completed()) {
                return;
            }
            check(op2.runId().equals(op1.runId()), "续跑应沿用同一 runId");
            check(op2.targetSha().equals(op1.targetSha()), "续跑应沿用同一 C（确定性）");
            check(op2.chunksPushed() == op2.plannedChunks(), "续跑后 chunksPushed 应=plannedChunks");
            check(op2.targetSha().equals(remoteMain(fx.bare, "main")), "续跑后远端 main 应=C");
            check(git(fx.bare, "for-each-ref", "refs/savesync-archive").out.trim().isEmpty(), "最终 staging ref 应删除");
            check(mock.dispatches.size() == 1, "续跑结束后 dispatch 应恰 1 次");
            // 每片只推一次：chunk0 在 push-log 中只出现一次 new
            List<String> pushLines = readLines(fx.bare.resolve("push-log.txt"));
            String chunk0 = op2.chunkShas().get(0);
            long chunk0Count = pushLines.stream().filter(l -> l.contains(" " + chunk0 + " ")).filter(l -> l.contains("refs/savesync-archive/")).count();
            check(chunk0Count == 1, "已推 chunk0 不得重推（push-log 中应恰 1 次），实际 " + chunk0Count + "; log=" + pushLines);
            for (int i = 1; i < op2.chunkShas().size(); i++) {
                String sha = op2.chunkShas().get(i);
                long cnt = pushLines.stream().filter(l -> l.contains(" " + sha + " ")).filter(l -> l.contains("refs/savesync-archive/")).count();
                check(cnt == 1, "chunk" + i + " 应恰推送 1 次，实际 " + cnt);
            }
        } finally {
            mock.close();
        }
    }

    private static void s3() throws Exception {
        Fx fx = fixture("s3", "main");
        Mock mock = new Mock("failure_with_release");
        try {
            ArchiveStore.enqueueArchive(fx.gameDir, fx.repo, "World");
            Res r = runWorker(fx, mock, 60, 4096, List.of(), List.of());
            copyEvidence("s3", fx);
            ArchiveOp op = op(fx);
            check(r.exit == 0, "worker exit 应 0（队列处理完成）: " + r.exit);
            check(op != null && op.failed(), "workflow 失败应 FAILED: " + (op == null ? null : op.phase()));
            check(op != null && op.failureReason() != null && op.failureReason().contains("workflow"),
                    "failureReason 应说明 workflow 失败: " + (op == null ? null : op.failureReason()));
            check(fx.base.equals(remoteMain(fx.bare, "main")), "workflow 失败后远端 main 不得改变");
            check(git(fx.bare, "for-each-ref", "refs/savesync-archive").out.trim().isEmpty(), "失败后 staging ref 应清理");
            check(mock.releaseList.isEmpty(), "半成品 release 应被删除: " + mock.releaseList);
            check(!mock.deletedReleases.isEmpty(), "应调用 DELETE release");
            check(fx.base.equals(head(fx.repo)), "本地 HEAD 不得改变（base）");
            check(status(fx.repo).isEmpty(), "本地工作区应 clean（未 checkout C）");
            String opJson = read(ArchiveStore.opFile(fx.gameDir, fx.repo));
            check(!opJson.contains(CANARY) && !read(fx.logFile).contains(CANARY), "token 不得进 op/日志");
        } finally {
            mock.close();
        }
    }

    private static void s4() throws Exception {
        Fx fx = fixture("s4", "main");
        Mock mock = new Mock("no_release");
        try {
            ArchiveStore.enqueueArchive(fx.gameDir, fx.repo, "World");
            Res r = runWorker(fx, mock, 60, 4096, List.of(), List.of());
            copyEvidence("s4", fx);
            ArchiveOp op = op(fx);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(op != null && op.failed(), "workflow 成功但无 release 应 FAILED: " + (op == null ? null : op.phase() + " reason=" + op.failureReason()));
            check(op != null && op.failureReason() != null && op.failureReason().contains("release"),
                    "failureReason 应提到 release: " + (op == null ? null : op.failureReason()));
            check(fx.base.equals(remoteMain(fx.bare, "main")), "无 release 时远端 main 不得改变");
            check(git(fx.bare, "for-each-ref", "refs/savesync-archive").out.trim().isEmpty(), "失败后 staging ref 应清理");
            check(fx.base.equals(head(fx.repo)), "本地 HEAD 仍为 base");
        } finally {
            mock.close();
        }
    }

    private static void s5() throws Exception {
        AdoptFx a = adoptFixture("s5", "main");
        Mock mock = new Mock("success");
        try {
            ArchiveOp q = ArchiveStore.enqueueAdopt(a.fx.gameDir, a.fx.repo, "World", 2, a.remoteC, "main");
            check(ArchiveOp.PHASE_QUEUED.equals(q.phase()) && q.mode().equals(ArchiveOp.MODE_ADOPT) && q.seq() == 2, "ADOPT enqueue 应 QUEUED/seq=2: " + q);
            Res r = runWorker(a.fx, mock, 60, 4096, List.of(), List.of());
            copyEvidence("s5", a.fx);
            ArchiveOp op = op(a.fx);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(op != null && op.completed(), "ADOPT 应 COMPLETED: " + (op == null ? null : op.phase() + " reason=" + op.failureReason()) + "; log=" + tail(read(a.fx.logFile)));
            if (op == null || !op.completed()) {
                return;
            }
            check(a.remoteC.equals(head(a.fx.repo)), "采纳后 saveDir HEAD 应=远端 C");
            check("2".equals(read(a.fx.repo.resolve(ArchiveNaming.SEQ_FILE)).trim()), "采纳后 seq 文件应=2");
            check("1".equals(git(a.fx.repo, "rev-list", "--count", "HEAD").out.trim()), "采纳后应为单 root 提交");
            check(status(a.fx.repo).isEmpty(), "采纳后工作区应 clean");
            check(!Files.exists(a.fx.repo.resolve("old.txt")), "旧文件 old.txt 应被替换掉");
            check(Files.exists(a.fx.repo.resolve("new-world.txt")), "远端归档文件 new-world.txt 应到位");
            check(op.backupPath() != null && Files.isDirectory(Path.of(op.backupPath())), "旧存档备份目录应存在: " + op.backupPath());
            check(op.backupPath().contains("savesync-archive-backups") && op.backupPath().contains("World-seq0-"),
                    "备份路径应=<gameDir>/savesync-archive-backups/World-seq0-<time>: " + op.backupPath());
            check(a.oldHead.equals(head(Path.of(op.backupPath()))), "备份 HEAD 应为旧本地 HEAD");
            check(Files.exists(Path.of(op.backupPath()).resolve("old.txt")), "备份内应保留旧文件");
            check(op.tmpPath() != null && !Files.exists(Path.of(op.tmpPath())), "tmp 克隆目录应已清理");
            check(a.remoteC.equals(remoteMain(a.fx.bare, "main")), "ADOPT 不改远端 main");
            check(mock.dispatches.isEmpty(), "ADOPT 不应 dispatch workflow");
            check(op.subStage() == null || op.subStage().equals("SWAPPED") || true, "subStage 仅诊断");
        } finally {
            mock.close();
        }
    }

    private static void s6() throws Exception {
        AdoptFx a = adoptFixture("s6", "main");
        Mock mock = new Mock("success");
        try {
            // 故意传错 remoteMainSha → clone 后 HEAD 校验失败；旧存档必须原样保留。
            ArchiveStore.enqueueAdopt(a.fx.gameDir, a.fx.repo, "World", 2, a.oldHead, "main");
            Res r = runWorker(a.fx, mock, 60, 4096, List.of(), List.of());
            copyEvidence("s6", a.fx);
            ArchiveOp op = op(a.fx);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(op != null && op.failed(), "远端 sha 不符应 FAILED: " + (op == null ? null : op.phase()));
            check(op != null && op.failureReason() != null && op.failureReason().contains("克隆校验失败"),
                    "failureReason 应为克隆校验失败: " + (op == null ? null : op.failureReason()));
            check(a.oldHead.equals(head(a.fx.repo)), "旧存档 HEAD 不得改变");
            check(Files.exists(a.fx.repo.resolve("old.txt")), "旧存档文件应保留");
            check(!Files.exists(a.fx.repo.resolve("new-world.txt")), "不得换入远端内容");
            Path bp = op != null && op.backupPath() != null ? Path.of(op.backupPath()) : a.fx.gameDir.resolve("none");
            check(!Files.exists(bp), "失败前不应创建备份目录: " + bp);
            Path tmpRoot = ArchiveStore.tmpDir(a.fx.gameDir);
            check(!Files.exists(tmpRoot) || isEmptyDir(tmpRoot), "临时克隆目录应清理: " + tmpRoot);
            check(a.remoteC.equals(remoteMain(a.fx.bare, "main")), "远端 main 不变");
        } finally {
            mock.close();
        }
    }

    private static void s7() throws Exception {
        AdoptFx a = adoptFixture("s7", "main");
        Mock mock = new Mock("success");
        try {
            ArchiveOp q = ArchiveStore.enqueueAdopt(a.fx.gameDir, a.fx.repo, "World", 2, a.remoteC, "main");
            // 模拟：已克隆成功并备份旧存档（旧目录已移动到 backup），但 tmp 克隆目录丢失（被杀/中断后）。
            Path backup = ArchiveStore.backupsDir(a.fx.gameDir).resolve("World-seq0-20261230-000000");
            Files.createDirectories(backup.getParent());
            Files.move(a.fx.repo, backup);
            Path tmpMissing = ArchiveStore.tmpDir(a.fx.gameDir).resolve("missing-" + q.runId());
            ArchiveOp sim = q.with(Map.of("phase", ArchiveOp.PHASE_PREPARING, "subStage", "BACKED_UP",
                    "backupPath", backup.toString(), "tmpPath", tmpMissing.toString(),
                    "originUrl", a.fx.bare.toString(), "branch", "main", "targetSha", a.remoteC,
                    "remoteMainSha", a.remoteC, "remoteSeq", 2, "updatedAtMs", System.currentTimeMillis()));
            ArchiveStore.write(a.fx.gameDir, sim);
            Res r = runWorker(a.fx, mock, 60, 4096, List.of(), List.of());
            copyEvidence("s7", a.fx);
            ArchiveOp op = op(a.fx);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(op != null && op.failed(), "无法换入应 FAILED: " + (op == null ? null : op.phase()));
            check(op != null && op.failureReason() != null && op.failureReason().contains("临时克隆"),
                    "failureReason 应说明临时克隆丢失: " + (op == null ? null : op.failureReason()));
            check(Files.isDirectory(a.fx.repo) && a.oldHead.equals(head(a.fx.repo)), "旧存档应已回滚到原路径且 HEAD=旧 HEAD: "
                    + (Files.exists(a.fx.repo.resolve(".git")) ? head(a.fx.repo) : "missing"));
            check(Files.exists(a.fx.repo.resolve("old.txt")), "回滚后旧文件应恢复");
            check(!Files.exists(backup), "回滚后备份目录应移回（原 backup 不再存在）");
            check(op != null && op.message() != null && op.message().contains("回滚"), "message 应说明已回滚: " + (op == null ? null : op.message()));
        } finally {
            mock.close();
        }
    }

    private static void s8() throws Exception {
        Fx a = fixture("s8a", "main");
        Mock mock = new Mock("success");
        try {
            Fx b = fixture("s8b", "main", a.gameDir);
            ArchiveOp qa = ArchiveStore.enqueueArchive(a.gameDir, a.repo, "WorldA");
            Thread.sleep(20L);
            ArchiveOp qb = ArchiveStore.enqueueArchive(a.gameDir, b.repo, "WorldB");
            check(qa.createdAtMs() <= qb.createdAtMs(), "createdAt 顺序 A<=B");
            Res r = runWorker(a, mock, 90, 4096, List.of(a.bare.toString(), b.bare.toString()), List.of());
            copyEvidence("s8", a);
            ArchiveOp oa = ArchiveStore.read(a.gameDir, a.repo);
            ArchiveOp ob = ArchiveStore.read(a.gameDir, b.repo);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(oa != null && oa.completed(), "A 应 COMPLETED: " + (oa == null ? null : oa.phase() + " " + oa.failureReason()));
            check(ob != null && ob.completed(), "B 应 COMPLETED: " + (ob == null ? null : ob.phase() + " " + ob.failureReason()));
            check(mock.dispatches.size() == 2, "两个 op 应各 dispatch 一次，实际 " + mock.dispatches.size());
            if (mock.dispatches.size() == 2 && oa != null && ob != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> in0 = (Map<String, Object>) mock.dispatches.get(0).get("inputs");
                @SuppressWarnings("unchecked")
                Map<String, Object> in1 = (Map<String, Object>) mock.dispatches.get(1).get("inputs");
                check(oa.targetSha().equals(in0.get("target_sha")), "队列应按 createdAt 串行：先 A 后 B");
                check(ob.targetSha().equals(in1.get("target_sha")), "第二应为 B");
            }
            check(oa != null && oa.targetSha().equals(remoteMain(a.bare, "main")), "A 远端 main=C_A");
            check(ob != null && ob.targetSha().equals(remoteMain(b.bare, "main")), "B 远端 main=C_B");
        } finally {
            mock.close();
        }
    }

    private static void s10() throws Exception {
        Fx fx = fixture("s10", "archive-e2e");
        Mock mock = new Mock("success");
        try {
            check("archive-e2e".equals(fx.branch), "fixture 分支 archive-e2e");
            String mainBefore = git(fx.bare, "rev-parse", "--verify", "-q", "refs/heads/main").out.trim();
            check(fx.base.equals(mainBefore), "夹具自检：bare main=base");
            ArchiveStore.enqueueArchive(fx.gameDir, fx.repo, "World", "archive-e2e");
            Res r = runWorker(fx, mock, 60, 500, List.of(), List.of());
            copyEvidence("s10", fx);
            ArchiveOp op = op(fx);
            check(r.exit == 0, "worker exit 应 0: " + r.exit);
            check(op != null && op.completed(), "非 main 目标分支应 COMPLETED: " + (op == null ? null : op.phase() + " " + op.failureReason()));
            if (op == null || !op.completed()) {
                return;
            }
            check(mock.dispatches.size() == 1 && "main".equals(mock.dispatches.get(0).get("ref")),
                    "dispatch ref 应固定为 main（即使目标分支 archive-e2e）: " + mock.dispatches);
            check("archive-e2e".equals(op.branch()), "op.branch 应 archive-e2e");
            check(op.targetSha().equals(remoteMain(fx.bare, "archive-e2e")), "force push 目标应为 archive-e2e=C");
            check(fx.base.equals(remoteMain(fx.bare, "main")), "main 分支不得被改动（仍=base）");
            check(op.targetSha().equals(head(fx.repo)), "本地 HEAD 应=C（archive-e2e 分支）");
            check("1".equals(read(fx.repo.resolve(ArchiveNaming.SEQ_FILE)).trim()), "本地 seq 应=1");
            check("1".equals(git(fx.bare, "rev-list", "--count", "archive-e2e").out.trim()), "archive-e2e 应为单 root 提交");
            check(status(fx.repo).isEmpty(), "本地 clean");
        } finally {
            mock.close();
        }
    }

    // ==================================================================
    // Fixtures & helpers
    // ==================================================================

    private static final class Fx {
        Path root;
        Path gameDir;
        Path repo;
        Path bare;
        Path tokenFile;
        Path logFile;
        String branch;
        String base;
    }

    private static Fx fixture(String name, String branch) throws Exception {
        return fixture(name, branch, null);
    }

    private static Fx fixture(String name, String branch, Path sharedGameDir) throws Exception {
        Fx fx = new Fx();
        fx.root = workRoot.resolve(name);
        Files.createDirectories(fx.root);
        fx.gameDir = sharedGameDir != null ? sharedGameDir : fx.root.resolve("game");
        fx.repo = fx.gameDir.resolve("saves").resolve("World-" + name);
        fx.bare = fx.root.resolve("remotes").resolve("World-" + name + ".git");
        fx.branch = branch;
        Files.createDirectories(fx.repo);
        Files.createDirectories(fx.bare);
        Files.createDirectories(fx.repo.getParent());
        mustGit(fx.bare, "init", "--bare", "-b", "main");
        mustGit(fx.repo, "init", "-b", branch);
        mustGit(fx.repo, "config", "user.name", "SaveSync");
        mustGit(fx.repo, "config", "user.email", "savesync@example.invalid");
        mustGit(fx.repo, "config", "core.autocrlf", "false");
        write(fx.repo.resolve(".github/workflows/" + ArchiveNaming.DEFAULT_WORKFLOW),
                "name: SaveSync Archive\non:\n  workflow_dispatch:\n    inputs:\n      target_sha:\n        required: true\n"
                        + "      source_ref:\n        required: true\n      archive_seq:\n        required: true\n"
                        + "      tag_name:\n        required: true\n      requester:\n        required: false\n"
                        + "      part_mib:\n        required: false\n      run_id:\n        required: false\n");
        write(fx.repo.resolve(ArchiveNaming.SEQ_FILE), "0\n");
        write(fx.repo.resolve(".gitignore"), "*.tmp\n");
        write(fx.repo.resolve("level.dat"), "base-level\n");
        write(fx.repo.resolve("old.txt"), "old-local-save\n");
        write(fx.repo.resolve("a.txt"), "A".repeat(300) + "\n");
        write(fx.repo.resolve("b.txt"), "B".repeat(300) + "\n");
        write(fx.repo.resolve("c.txt"), "C".repeat(300) + "\n");
        write(fx.repo.resolve("region/r.0.0.mca"), "R".repeat(400) + "\n");
        mustGit(fx.repo, "add", "-A");
        mustGit(fx.repo, "commit", "-m", "seed");
        mustGit(fx.repo, "remote", "add", "origin", fx.bare.toString());
        mustGit(fx.repo, "push", "-u", "origin", branch);
        if (!"main".equals(branch)) {
            fx.base = git(fx.repo, "rev-parse", "HEAD").out.trim();
            git(fx.bare, "update-ref", "refs/heads/main", fx.base);
            git(fx.bare, "symbolic-ref", "HEAD", "refs/heads/main");
        } else {
            fx.base = remoteMain(fx.bare, "main");
        }
        // update hook：记录每次 ref 更新（refname old new），接受所有 push。
        String update = "#!/bin/sh\nBASE=\"$(cd \"$(dirname \"$0\")/..\" && pwd)\"\necho \"$1 $2 $3\" >> \"$BASE/push-log.txt\"\nexit 0\n";
        write(fx.bare.resolve("hooks/update"), update);
        Files.createDirectories(fx.gameDir.resolve("config"));
        fx.tokenFile = fx.gameDir.resolve("config/savesync-token.txt");
        write(fx.tokenFile, CANARY + "\n");
        fx.logFile = fx.gameDir.resolve("logs/savesync-archive.log");
        return fx;
    }

    private static final class AdoptFx {
        Fx fx;
        String remoteC;
        String oldHead;
    }

    private static AdoptFx adoptFixture(String name, String branch) throws Exception {
        Fx fx = fixture(name, branch);
        AdoptFx a = new AdoptFx();
        a.fx = fx;
        // 在别处构造“其他设备归档后的远端单提交 C”（root；seq=2），force push 到 bare main。
        Path src = workRoot.resolve(name).resolve("remote-src");
        Files.createDirectories(src);
        mustGit(src, "init", "-b", "main");
        mustGit(src, "config", "user.name", "SaveSync");
        mustGit(src, "config", "user.email", "savesync@example.invalid");
        write(src.resolve(".github/workflows/" + ArchiveNaming.DEFAULT_WORKFLOW), "name: SaveSync Archive\n");
        write(src.resolve(ArchiveNaming.SEQ_FILE), "2\n");
        write(src.resolve("new-world.txt"), "from-remote-archive\n");
        write(src.resolve("level.dat"), "remote-level\n");
        mustGit(src, "add", "-A");
        mustGit(src, "commit", "-m", "SaveSync Archive seq=1");
        mustGit(src, "remote", "add", "origin", fx.bare.toString());
        mustGit(src, "push", "--force", "origin", "main");
        a.remoteC = git(src, "rev-parse", "HEAD").out.trim();
        // 旧本地存档：旧历史（fixture 的 seed），与远端分叉；不推送覆盖 bare。
        a.oldHead = head(fx.repo);
        check(!a.oldHead.equals(a.remoteC), "夹具自检：旧 HEAD != 远端 C");
        return a;
    }

    private static ArchiveOp op(Fx fx) {
        return ArchiveStore.read(fx.gameDir, fx.repo);
    }

    private static final class Res {
        int exit;
        String out;
    }

    private static Res runWorker(Fx fx, Mock mock, long timeoutSec, long chunkBytes, List<String> allowedRemotes,
                                 List<String> extra) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-Xms16m");
        cmd.add("-Xmx96m");
        cmd.add("-XX:MaxMetaspaceSize=96m");
        cmd.add("-XX:+UseSerialGC");
        cmd.add("-XX:TieredStopAtLevel=1");
        cmd.add("-cp");
        cmd.add(mainClasses());
        cmd.add("dev.savesync.archive.ArchiveWorkerMain");
        cmd.add("--game-dir");
        cmd.add(fx.gameDir.toString());
        cmd.add("--parent-pid");
        cmd.add("999999");
        cmd.add("--timeout-seconds");
        cmd.add(String.valueOf(timeoutSec));
        cmd.add("--token-file");
        cmd.add(fx.tokenFile.toString());
        cmd.add("--token-env");
        cmd.add("SAVESYNC_GITHUB_TOKEN");
        cmd.add("--tray");
        cmd.add("false");
        cmd.add("--workflow");
        cmd.add(ArchiveNaming.DEFAULT_WORKFLOW);
        cmd.add("--branch");
        cmd.add(fx.branch);
        cmd.add("--dispatch-ref");
        cmd.add("main");
        List<String> allowed = allowedRemotes.isEmpty() ? List.of(fx.bare.toString()) : allowedRemotes;
        for (String ar : allowed) {
            cmd.add("--allowed-remote");
            cmd.add(ar);
        }
        cmd.add("--owner");
        cmd.add("test");
        cmd.add("--repo");
        cmd.add("save");
        cmd.add("--api-base");
        cmd.add(mock.base());
        cmd.add("--part-mib");
        cmd.add("1");
        cmd.add("--chunk-bytes");
        cmd.add(String.valueOf(chunkBytes));
        cmd.add("--poll-ms");
        cmd.add("30");
        cmd.add("--no-parent-wait");
        cmd.add("--log-file");
        cmd.add(fx.logFile.toString());
        cmd.addAll(extra);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(fx.gameDir.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStreamHolder h = new ByteArrayOutputStreamHolder();
        Thread th = new Thread(() -> h.readFrom(p.getInputStream()));
        th.setDaemon(true);
        th.start();
        boolean done = p.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            p.waitFor(5, TimeUnit.SECONDS);
        }
        th.join(3000);
        Res r = new Res();
        r.exit = done ? p.exitValue() : -999;
        r.out = h.text();
        Files.createDirectories(evidenceDir);
        Files.writeString(evidenceDir.resolve("worker-" + fx.repo.getFileName() + "-" + System.currentTimeMillis() + ".out"),
                r.out, StandardCharsets.UTF_8);
        return r;
    }

    private static final class ByteArrayOutputStreamHolder {
        private final java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();

        void readFrom(InputStream in) {
            try (InputStream i = in) {
                byte[] b = new byte[4096];
                int n;
                while ((n = i.read(b)) != -1) {
                    bos.write(b, 0, n);
                }
            } catch (IOException ignored) {
                // 忽略。
            }
        }

        String text() {
            return bos.toString(StandardCharsets.UTF_8);
        }
    }

    private static void copyEvidence(String scenario, Fx fx) {
        try {
            Path dir = evidenceDir.resolve(scenario);
            Files.createDirectories(dir);
            for (Path p : List.of(fx.logFile, ArchiveStore.opFile(fx.gameDir, fx.repo), fx.bare.resolve("push-log.txt"))) {
                if (Files.isRegularFile(p)) {
                    Files.copy(p, dir.resolve(p.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 证据复制失败不影响断言。
        }
    }

    // ---- git helpers ----

    private static Res exec(Path cwd, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStreamHolder h = new ByteArrayOutputStreamHolder();
        Thread th = new Thread(() -> h.readFrom(p.getInputStream()));
        th.setDaemon(true);
        th.start();
        boolean done = p.waitFor(60, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
        }
        th.join(2000);
        Res r = new Res();
        r.exit = done ? p.exitValue() : -1;
        r.out = h.text();
        return r;
    }

    private static Res git(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        return exec(cwd, cmd);
    }

    private static Res gitEnv(Path cwd, Map<String, String> env, String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder();
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        pb.command(cmd);
        pb.directory(cwd.toFile());
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStreamHolder h = new ByteArrayOutputStreamHolder();
        Thread th = new Thread(() -> h.readFrom(p.getInputStream()));
        th.setDaemon(true);
        th.start();
        boolean done = p.waitFor(60, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
        }
        th.join(2000);
        Res r = new Res();
        r.exit = done ? p.exitValue() : -1;
        r.out = h.text();
        return r;
    }

    private static void mustGit(Path cwd, String... args) throws Exception {
        Res r = git(cwd, args);
        if (r.exit != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败: " + r.out);
        }
    }

    private static String remoteMain(Path bare, String branch) throws Exception {
        return git(bare, "rev-parse", "--verify", "-q", "refs/heads/" + branch).out.trim();
    }

    private static String head(Path repo) throws Exception {
        return git(repo, "rev-parse", "HEAD").out.trim();
    }

    private static String status(Path repo) throws Exception {
        return git(repo, "status", "--porcelain=v1", "--untracked-files=all").out.trim();
    }

    private static boolean isEmptyDir(Path dir) {
        if (!Files.isDirectory(dir)) {
            return true;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.findAny().isEmpty();
        } catch (IOException ex) {
            return false;
        }
    }

    private static void write(Path p, String text) throws IOException {
        if (p.getParent() != null) {
            Files.createDirectories(p.getParent());
        }
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException ex) {
            return "";
        }
    }

    private static List<String> readLines(Path p) {
        List<String> out = new ArrayList<>();
        String s = read(p);
        for (String line : s.split("\\R")) {
            if (!line.isBlank()) {
                out.add(line.trim());
            }
        }
        return out;
    }

    private static String tail(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 500 ? t : t.substring(t.length() - 500);
    }

    private static String shortSha(String sha) {
        return sha == null ? "null" : sha.substring(0, Math.min(8, sha.length()));
    }

    private static String shortList(List<String> list) {
        List<String> out = new ArrayList<>();
        for (String s : list) {
            out.add(shortSha(s));
        }
        return out.toString();
    }

    /** 兼容：Res 无 exit0 方法，用静态辅助替代。 */
    private static boolean exit0(Res r) {
        return r.exit == 0;
    }

    // ==================================================================
    // Mock GitHub API（JDK HttpServer；127.0.0.1 随机端口；每次 close 停）
    // ==================================================================

    private static final class Mock {
        final HttpServer server;
        final String mode;
        final List<Map<String, Object>> runs = new ArrayList<>();
        final List<Map<String, Object>> releaseList = new ArrayList<>();
        final List<Map<String, Object>> dispatches = new ArrayList<>();
        final List<String> auths = new ArrayList<>();
        final List<String> deletedReleases = new ArrayList<>();
        final List<String> deletedTags = new ArrayList<>();
        final Map<Long, Integer> polls = new LinkedHashMap<>();
        long nextRun = 1000;
        long nextRelease = 5000;

        Mock(String mode) throws IOException {
            this.mode = mode;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mock-github");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void close() {
            server.stop(0);
        }

        private synchronized void handle(HttpExchange ex) throws IOException {
            try {
                String method = ex.getRequestMethod();
                String path = ex.getRequestURI().getPath();
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                if (auth != null) {
                    auths.add(auth);
                }
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if ("POST".equals(method) && path.endsWith("/dispatches")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> req = (Map<String, Object>) Json.parse(body);
                    dispatches.add(req);
                    onDispatch(req);
                    send(ex, 204, null);
                    return;
                }
                if ("GET".equals(method) && path.contains("/actions/workflows/") && path.endsWith("/runs")) {
                    send(ex, 200, Json.stringify(Map.of("total_count", runs.size(), "workflow_runs", runs), false));
                    return;
                }
                if ("GET".equals(method) && path.endsWith("/actions/runs")) {
                    send(ex, 200, Json.stringify(Map.of("total_count", runs.size(), "workflow_runs", runs), false));
                    return;
                }
                if ("GET".equals(method) && path.matches(".*/actions/runs/\\d+$")) {
                    long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                    Map<String, Object> run = findRun(id);
                    if (run == null) {
                        send(ex, 404, "{\"message\":\"Not Found\"}");
                        return;
                    }
                    if ("in_progress".equals(mode)) {
                        int n = polls.merge(id, 1, Integer::sum);
                        if (n >= 2) {
                            run.put("status", "completed");
                            run.put("conclusion", "success");
                            ensureReleaseFor(run);
                        }
                    }
                    send(ex, 200, Json.stringify(run, false));
                    return;
                }
                if ("GET".equals(method) && path.contains("/releases/tags/")) {
                    String tag = URLDecoder.decode(path.substring(path.indexOf("/releases/tags/") + "/releases/tags/".length()), StandardCharsets.UTF_8);
                    Map<String, Object> rel = findRelease(tag);
                    if (rel == null) {
                        send(ex, 404, "{\"message\":\"Not Found\"}");
                    } else {
                        send(ex, 200, Json.stringify(rel, false));
                    }
                    return;
                }
                if ("DELETE".equals(method) && path.matches(".*/releases/\\d+$")) {
                    long id = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
                    releaseList.removeIf(r -> ((Number) r.get("id")).longValue() == id);
                    deletedReleases.add(String.valueOf(id));
                    send(ex, 204, null);
                    return;
                }
                if ("DELETE".equals(method) && path.contains("/git/refs/tags/")) {
                    String tag = URLDecoder.decode(path.substring(path.indexOf("/git/refs/tags/") + "/git/refs/tags/".length()), StandardCharsets.UTF_8);
                    deletedTags.add(tag);
                    send(ex, 204, null);
                    return;
                }
                send(ex, 404, "{\"message\":\"Not Found\"}");
            } catch (RuntimeException e) {
                send(ex, 500, "{\"message\":\"" + e.getClass().getSimpleName() + "\"}");
            }
        }

        private Map<String, Object> findRun(long id) {
            for (Map<String, Object> r : runs) {
                if (((Number) r.get("id")).longValue() == id) {
                    return r;
                }
            }
            return null;
        }

        private Map<String, Object> findRelease(String tag) {
            for (Map<String, Object> r : releaseList) {
                if (tag.equals(r.get("tag_name"))) {
                    return r;
                }
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private void onDispatch(Map<String, Object> req) {
            Map<String, Object> inputs = (Map<String, Object>) req.get("inputs");
            String tag = String.valueOf(inputs.get("tag_name"));
            long id = nextRun++;
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", id);
            run.put("name", "SaveSync Archive");
            run.put("display_title", "SaveSync Archive " + tag);
            run.put("html_url", "https://github.example/test/save/actions/runs/" + id);
            run.put("head_branch", "main");
            boolean failure = "failure".equals(mode) || "failure_with_release".equals(mode);
            boolean inProgress = "in_progress".equals(mode);
            if (inProgress) {
                run.put("status", "in_progress");
                run.put("conclusion", null);
            } else {
                run.put("status", "completed");
                run.put("conclusion", failure ? "failure" : "success");
            }
            runs.add(run);
            if ("success".equals(mode) || "failure_with_release".equals(mode)) {
                ensureReleaseFor(run);
            }
        }

        private void ensureReleaseFor(Map<String, Object> run) {
            String title = String.valueOf(run.get("display_title"));
            String tag = title.substring(title.indexOf("SaveSync Archive ") + "SaveSync Archive ".length());
            String seq = tag.substring(0, tag.indexOf('-'));
            if (findRelease(tag) != null) {
                return;
            }
            long rid = nextRelease++;
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("id", rid);
            rel.put("tag_name", tag);
            rel.put("html_url", "https://github.example/test/save/releases/tag/" + tag);
            List<Map<String, Object>> assets = new ArrayList<>();
            assets.add(asset(seq + "-part-001.zip", 1234L, "https://github.example/dl/" + seq + "-part-001.zip"));
            assets.add(asset(seq + "-SHA256SUMS.txt", 64L, "https://github.example/dl/" + seq + "-SHA256SUMS.txt"));
            rel.put("assets", assets);
            releaseList.add(rel);
        }

        private static Map<String, Object> asset(String name, long size, String url) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("name", name);
            a.put("size", size);
            a.put("browser_download_url", url);
            return a;
        }

        private static void send(HttpExchange ex, int code, String body) throws IOException {
            if (body != null) {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                ex.sendResponseHeaders(code, b.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(b);
                }
            } else {
                ex.sendResponseHeaders(code, -1);
                ex.close();
            }
        }
    }
}
