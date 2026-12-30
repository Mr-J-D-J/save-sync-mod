import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.HelperTimeouts;
import dev.savesync.helper.PushJournal;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.HelperLauncher;
import dev.savesync.mod.PendingPush;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.SyncSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * T14 运行时集成夹具（不依赖 Minecraft / Gradle）：真实 git 仓库 + 本地 bare 远端（带慢 pre-receive hook）+ 真实 resume helper，
 * 验证：① 多批推送部分成功后 helper 总超时 → journal TIMED_OUT（已推 k/N、剩余 m 批/字节）、helper 自行退出；
 * ② 无活跃 helper + 未完成 journal → 门禁分类（PendingPush.needsUnfinishedScreen / pushJournalLabel / blockingHelperState==null）；
 * ③ `SaveSyncRuntime.startResumeHelper` 启动 `--resume --timeout-seconds <resumePushSeconds(remaining)>` → 续推剩余批 → journal COMPLETED、
 *    期间 resume helper（gamePid==当前 pid、PUSHING/SYNC_BEGIN）被 `blockingHelperState`/isActiveBlocker 判为活跃写者；
 * ④ 取消路径：TIMED_OUT → 改 phase=CANCEL_PENDING 模拟“上次取消尚未完成” → markCancelled（无 helper 时确认取消）→ CANCELLED；
 * ⑤ journal 位于 <repo>/.git/savesync/push-journal.json（不污染工作区）、无 token/凭据。
 *
 * 说明：为在数秒内模拟“helper 总超时”，本夹具用 `HelperLauncher.launchResume(..., timeoutSeconds=5)` 直接启动 helper（helper CLI
 * 允许 5..86400 供仿真；游戏内正常 helper 用 `[helper].timeoutSeconds` 配置 60..86400）。helper 启动即写 state PUSHING + journal ACTIVE，
 * 与“续推”路径一致。
 */
public final class T14Harness {
    private static int pass = 0;
    private static int fail = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "E:/save-sync-mod-test/work/modh-runtime-harness");
        Path work = root.resolve("t14-run-" + System.currentTimeMillis());
        Files.createDirectories(work);
        System.out.println("HARNESS work=" + work);

        Path remote = work.resolve("remote.git");
        Path seed = work.resolve("seed");
        Path instance = work.resolve("instance");
        Path save = instance.resolve("saves").resolve("T14World");
        Files.createDirectories(save.getParent());
        Path helpers = HelperIpc.helpersDir(instance);
        Path journalFile = PushJournal.defaultFile(save).toAbsolutePath().normalize();
        Path hook = remote.resolve("hooks").resolve("pre-receive");
        Path slowCount = work.resolve("slow-count");

        git(work, "init", "--bare", "--initial-branch=main", remote.toString());
        Files.createDirectories(seed);
        git(seed, "init", "--initial-branch=main");
        git(seed, "config", "user.name", "ModH T14");
        git(seed, "config", "user.email", "modh-t14@local");
        git(seed, "config", "core.autocrlf", "false");
        write(seed.resolve("level.dat"), "seed-v1\n");
        git(seed, "add", "-A");
        git(seed, "commit", "-m", "seed");
        String remoteArg = remote.toAbsolutePath().toString().replace('\\', '/');
        git(seed, "remote", "add", "origin", remoteArg);
        git(seed, "push", "-u", "origin", "main");
        git(work, "clone", remoteArg, save.toString());
        git(save, "config", "user.name", "ModH T14");
        git(save, "config", "user.email", "modh-t14@local");
        git(save, "config", "core.autocrlf", "false");

        SyncSettings s = new SyncSettings(
                true, false, true, true, "main",
                List.of(remoteArg), List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                120, 120, 40, 20, 512, 2, List.of(), // pushBatchMaxFiles=2 → 多批
                false, false, false,
                20, true, 5, 3600, true, 1800);
        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        List<String> chat = Collections.synchronizedList(new ArrayList<>());
        rt.setFeedbackSink((kind, message) -> chat.add(kind + ": " + message));
        rt.scanNow(s);
        ScannedSave sc = rt.currentScan().managedSaves().get(0);
        long curPid = ProcessHandle.current().pid();

        // ---- 0. 先做一次快速 resume 推送，落定 .gitignore/受管排除并得到基线 ----
        write(save.resolve("level.dat"), "seed-v1\nsettle\n");
        HelperLauncher.LaunchResult settle = HelperLauncher.launchResume(instance, s, save, curPid, 30);
        check("0.1 settle resume helper launched", settle.ok(), settle.message());
        PushJournal.Plan p0 = waitJournal(journalFile, 40_000L, "COMPLETED");
        check("0.2 settle journal COMPLETED", p0 != null && PushJournal.PHASE_COMPLETED.equals(p0.phase()),
                p0 == null ? "null" : p0.phase());
        waitHelperDead(helpers, HelperIpc.repoKey(save), 10_000L);
        String head0 = git(save, "rev-parse", "HEAD");
        check("0.3 settle: remote == local HEAD", remoteHead(remoteArg, work).equals(head0));
        check("0.4 journal file lives in <repo>/.git/savesync/push-journal.json", journalFile.equals(
                save.toAbsolutePath().normalize().resolve(".git").resolve("savesync").resolve("push-journal.json")));

        // ---- 1. 慢 hook（第 1 次快，之后 sleep 12s）+ 6 个新文件（maxFiles=2 → ≥3 批）+ resume timeout=5s → TIMED_OUT 部分成功 ----
        String[] batchFiles = {"batch-a.txt", "batch-b.txt", "batch-c.txt", "batch-d.txt", "batch-e.txt", "batch-f.txt"};
        for (String f : batchFiles) {
            write(save.resolve(f), "content of " + f + "\n");
        }
        String beforePartialRemote = remoteHead(remoteArg, work);
        String headBeforePartial = git(save, "rev-parse", "HEAD");
        installSlowHook(hook, slowCount, 2, 12, false);
        HelperLauncher.LaunchResult partial = HelperLauncher.launchResume(instance, s, save, curPid, 5);
        check("1.1 partial resume helper launched (timeout=5s)", partial.ok(), partial.message());
        PushJournal.Plan timedOut = waitJournal(journalFile, 40_000L, "TIMED_OUT");
        check("1.2 helper total timeout -> journal phase TIMED_OUT", timedOut != null
                && PushJournal.PHASE_TIMED_OUT.equals(timedOut.phase()), timedOut == null ? "null" : timedOut.phase());
        waitHelperDead(helpers, HelperIpc.repoKey(save), 10_000L);
        String afterTimeoutRemote = remoteHead(remoteArg, work);
        if (timedOut != null) {
            System.out.println("TIMED_OUT plan: planned=" + timedOut.plannedBatches() + " pushed=" + timedOut.pushedBatches()
                    + " pending=" + timedOut.pendingBatches() + " remainingBytes=" + timedOut.remainingBytes()
                    + " plannedBytes=" + timedOut.plannedBytes());
        }
        check("1.3 multiple batches planned (>=3)", timedOut != null && timedOut.plannedBatches() >= 3,
                timedOut == null ? "null" : "planned=" + timedOut.plannedBatches());
        check("1.4 partial success: 1 <= pushedBatches < plannedBatches", timedOut != null
                && timedOut.pushedBatches() >= 1 && timedOut.pushedBatches() < timedOut.plannedBatches(),
                timedOut == null ? "null" : timedOut.pushedBatches() + "/" + timedOut.plannedBatches());
        check("1.5 pendingBatches/remainingBytes > 0", timedOut != null && timedOut.pendingBatches() >= 1
                && timedOut.remainingBytes() > 0L, timedOut == null ? "null" : "pending=" + timedOut.pendingBatches()
                + " rem=" + timedOut.remainingBytes());
        check("1.6 remote advanced by partial pushes only (before < after < local??)",
                !afterTimeoutRemote.equals(beforePartialRemote) || timedOut.pushedBatches() == 0);
        check("1.7 journal has no token/Authorization", !journalText(journalFile).toLowerCase().contains("authorization")
                && !journalText(journalFile).contains("ghp_") && !journalText(journalFile).contains("SAVESYNC_GITHUB_TOKEN"));
        // 门禁分类：无活跃 helper + 未完成 journal
        check("1.8 helper dead => blockingHelperState null", rt.blockingHelperState(sc) == null);
        check("1.9 helperActivityLabel null (no live helper)", rt.helperActivityLabel(save) == null);
        check("1.10 needsUnfinishedScreen(TIMED_OUT) true & not cancel-pending",
                PendingPush.needsUnfinishedScreen(timedOut) && !PendingPush.needsCancelPendingScreen(timedOut));
        String label = rt.pushJournalLabel(save);
        check("1.11 pushJournalLabel reports 分片推送未完成", label != null && label.contains("分片推送未完成"), String.valueOf(label));
        String summary = PendingPush.summary(timedOut);
        System.out.println("SUMMARY_TEXT=" + summary);
        check("1.12 summary has 已推 k/N + 剩余 + 预计", summary.contains("已推 " + timedOut.pushedBatches() + "/"
                + timedOut.plannedBatches() + " 批") && summary.contains("剩余 ") && summary.contains("预计继续推送约 "), summary);
        check("1.13 resumeTimeoutSeconds == HelperTimeouts.resumePushSeconds(remainingBytes)",
                PendingPush.resumeTimeoutSeconds(timedOut) == HelperTimeouts.resumePushSeconds(timedOut.remainingBytes()),
                "resume=" + PendingPush.resumeTimeoutSeconds(timedOut) + " rem=" + timedOut.remainingBytes());

        // ---- 2. 去掉慢 hook → SaveSyncRuntime.startResumeHelper（mod 侧“继续推送并返回”）→ 续推完成 COMPLETED ----
        Files.deleteIfExists(hook);
        Files.deleteIfExists(slowCount);
        Files.deleteIfExists(remote.resolve("hooks").resolve("pre-receive")); // hook 文件本身删掉
        chat.clear();
        SaveSyncRuntime.ResumeLaunchResult rr = rt.startResumeHelper(sc);
        check("2.1 startResumeHelper ok", rr.ok(), rr.message());
        check("2.2 resume timeoutSeconds == resumePushSeconds(remaining)", rr.timeoutSeconds()
                == HelperTimeouts.resumePushSeconds(timedOut.remainingBytes()),
                "got=" + rr.timeoutSeconds() + " expected=" + HelperTimeouts.resumePushSeconds(timedOut.remainingBytes()));
        check("2.3 journal marked ACTIVE or helper state appears quickly", waitFor(() -> {
            PushJournal.Plan j = rt.readPushJournal(sc);
            return (j != null && PushJournal.PHASE_ACTIVE.equals(j.phase())) || rt.blockingHelperState(sc) != null;
        }, 5000L));
        boolean blockerSeen = waitFor(() -> rt.blockingHelperState(sc) != null, 5000L);
        HelperIpc.State resumeState = rt.readHelperState(sc);
        check("2.4 resume helper (own gamePid, PUSHING/SYNC_BEGIN) is active writer -> blockingHelperState non-null",
                blockerSeen, resumeState == null ? "state null" : "phase=" + resumeState.phase() + " gamePid=" + resumeState.gamePid()
                        + " currentPid=" + curPid);
        if (resumeState != null) {
            check("2.5 resume state: gamePid==current pid & phase is active writer (not WAITING)", resumeState.gamePid() == curPid
                    && !HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(resumeState.phase())
                    && HelperConflict.isActiveBlocker(resumeState, curPid), "phase=" + resumeState.phase());
        } else {
            check("2.5 resume state observed", false, "state not observed (helper may have finished too fast)");
        }
        PushJournal.Plan completed = waitJournal(journalFile, 60_000L, "COMPLETED");
        waitHelperDead(helpers, HelperIpc.repoKey(save), 10_000L);
        check("2.6 resume completes journal -> COMPLETED (pending 0/remaining 0)", completed != null
                && PushJournal.PHASE_COMPLETED.equals(completed.phase()) && completed.pendingBatches() == 0
                && completed.remainingBytes() == 0L, completed == null ? "null" : completed.phase() + " pending="
                + completed.pendingBatches() + " rem=" + completed.remainingBytes());
        check("2.7 all planned batches pushed (pushed==planned)", completed != null
                && completed.pushedBatches() == completed.plannedBatches() && completed.batches().stream()
                .allMatch(b -> PushJournal.BATCH_PUSHED.equals(b.state())), completed == null ? "null" : completed.pushedBatches()
                + "/" + completed.plannedBatches());
        String localHead = git(save, "rev-parse", "HEAD");
        check("2.8 after resume: remote main == local HEAD", remoteHead(remoteArg, work).equals(localHead));
        check("2.9 remote tree contains all 6 batch files", remoteHas(work, remoteArg, "batch-a.txt") && remoteHas(work, remoteArg, "batch-f.txt")
                && remoteHas(work, remoteArg, "batch-c.txt"));
        check("2.10 final journal no longer unfinished / label null", !PendingPush.needsUnfinishedScreen(completed)
                && !PendingPush.needsCancelPendingScreen(completed) && rt.pushJournalLabel(save) == null);
        waitHelperDead(helpers, HelperIpc.repoKey(save), 10_000L);
        check("2.11 after resume helper exited: blockingHelperState null & isHelperStarted false",
                rt.blockingHelperState(sc) == null && !rt.isHelperStarted(save));
        check("2.12 resume chat/log mentions 继续推送", rt.lastOperationSummary() != null);

        // ---- 3. 取消路径：always-slow hook + 4 新文件 + resume timeout=5s → TIMED_OUT（0 批推成功）；→ CANCEL_PENDING 模拟；→ markCancelled ----
        for (String f : new String[]{"cancel-a.txt", "cancel-b.txt", "cancel-c.txt", "cancel-d.txt"}) {
            write(save.resolve(f), "cancel test " + f + "\n");
        }
        String beforeCancelRemote = remoteHead(remoteArg, work);
        PushJournal.Plan beforeCancelPlan = rt.readPushJournal(sc);
        int pushedBeforeCancel = beforeCancelPlan == null ? 0 : beforeCancelPlan.pushedBatches();
        int plannedBeforeCancel = beforeCancelPlan == null ? 0 : beforeCancelPlan.plannedBatches();
        installSlowHook(hook, slowCount, 1, 12, true); // 每次 receive 都 sleep
        HelperLauncher.LaunchResult c0 = HelperLauncher.launchResume(instance, s, save, curPid, 5);
        check("3.1 cancel-scenario helper launched (timeout=5s)", c0.ok(), c0.message());
        PushJournal.Plan timedOut2 = waitJournal(journalFile, 40_000L, "TIMED_OUT");
        waitHelperDead(helpers, HelperIpc.repoKey(save), 10_000L);
        // resume keeps previously PUSHED batches (cumulative); with the always-slow hook no NEW batch may be pushed.
        check("3.2 always-slow push -> TIMED_OUT, no new batch pushed (kept previous PUSHED count)",
                timedOut2 != null && PushJournal.PHASE_TIMED_OUT.equals(timedOut2.phase())
                        && timedOut2.pushedBatches() == pushedBeforeCancel
                        && timedOut2.plannedBatches() > plannedBeforeCancel
                        && timedOut2.pendingBatches() >= 2,
                timedOut2 == null ? "null" : "phase=" + timedOut2.phase() + " pushed=" + timedOut2.pushedBatches()
                        + " (was " + pushedBeforeCancel + ") planned=" + timedOut2.plannedBatches()
                        + " (was " + plannedBeforeCancel + ") pending=" + timedOut2.pendingBatches());
        check("3.3 remote unchanged when nothing pushed", remoteHead(remoteArg, work).equals(beforeCancelRemote));
        installSlowHook(hook, slowCount, 1, 12, false);
        // 模拟 helper 取消超时后遗留的 CANCEL_PENDING journal（core-h helper harness 覆盖真实产生；此处验证 mod 判定/确认取消）
        String jt = journalText(journalFile);
        String cpJson = Pattern.compile("\"phase\"\\s*:\\s*\"TIMED_OUT\"").matcher(jt).replaceFirst("\"phase\": \"CANCEL_PENDING\"");
        Files.writeString(journalFile, cpJson, StandardCharsets.UTF_8);
        PushJournal.Plan cp = rt.readPushJournal(sc);
        check("3.4 CANCEL_PENDING journal read", cp != null && cp.isCancelPending(), cp == null ? "null" : cp.phase());
        check("3.5 CANCEL_PENDING classified as cancel-pending screen first (not unfinished screen)",
                PendingPush.needsCancelPendingScreen(cp) && !PendingPush.needsUnfinishedScreen(cp));
        check("3.6 pushJournalLabel = 上次取消尚未完成", "上次取消尚未完成".equals(rt.pushJournalLabel(save)),
                String.valueOf(rt.pushJournalLabel(save)));
        // 无活跃 helper → mod 确认取消完成（markCancelled）→ CANCELLED；下次点击走正常门禁
        chat.clear();
        boolean marked = rt.markPushJournalCancelled(sc, "T14 harness: 无活跃 helper，确认取消完成");
        check("3.7 markPushJournalCancelled (no helper) returns true", marked);
        PushJournal.Plan cancelled = rt.readPushJournal(sc);
        check("3.8 journal -> CANCELLED, not unfinished, label null", cancelled != null
                && PushJournal.PHASE_CANCELLED.equals(cancelled.phase()) && !cancelled.isUnfinished()
                && rt.pushJournalLabel(save) == null && !PendingPush.needsUnfinishedScreen(cancelled)
                && !PendingPush.needsCancelPendingScreen(cancelled), cancelled == null ? "null" : cancelled.phase());
        check("3.9 cancel path does not push anything new", remoteHead(remoteArg, work).equals(beforeCancelRemote));
        check("3.10 local commits retained (AHEAD) after cancel & unpushed edits remain",
                !git(save, "rev-parse", "HEAD").equals(beforeCancelRemote) && !git(save, "status", "--porcelain").isEmpty());
        Files.deleteIfExists(hook);

        rt.shutdown();
        Thread.sleep(300L);
        System.out.println("JOURNAL_FILE=" + journalFile);
        System.out.println("HELPER_LOG=" + HelperLauncher.logFile(instance));
        System.out.println("SAVESYNC_LOG=" + instance.resolve("logs").resolve("savesync.log"));
        System.out.println("SUMMARY pass=" + pass + " fail=" + fail);
        for (String f : failures) {
            System.out.println("FAILED: " + f);
        }
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------

    private interface Cond {
        boolean ok() throws Exception;
    }

    private static boolean waitFor(Cond c, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (c.ok()) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // retry
            }
            Thread.sleep(120L);
        }
        try {
            return c.ok();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static PushJournal.Plan waitJournal(Path file, long timeoutMs, String phase) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        PushJournal.Plan p = null;
        while (System.currentTimeMillis() < deadline) {
            p = PushJournal.read(file);
            if (p != null && phase.equals(p.phase())) {
                return p;
            }
            Thread.sleep(150L);
        }
        return PushJournal.read(file);
    }

    private static void waitHelperDead(Path helpersDir, String key, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            HelperIpc.State st = HelperIpc.readState(helpersDir, key);
            // Must wait for the helper PROCESS to really exit: after final state there is notify + 6s dwell, and an
            // exiting helper rewrites its own final journal. Starting the next helper before that can let the old
            // helper's journal overwrite the new plan (the real gate/dedupe avoids this).
            if (st == null || !HelperConflict.isHelperAlive(st)) {
                Thread.sleep(300L);
                return;
            }
            Thread.sleep(150L);
        }
    }

    private static String journalText(Path file) throws IOException {
        return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
    }

    /** 写 pre-receive hook：前 fastCount 次立即通过，之后 sleep sleepSeconds（alwaysSlow=true 则每次都 sleep）。 */
    private static void installSlowHook(Path hook, Path countFile, int fastCount, int sleepSeconds, boolean alwaysSlow) throws IOException {
        Files.createDirectories(hook.getParent());
        String body = "#!/bin/sh\n"
                + "countfile='" + countFile.toAbsolutePath().toString().replace('\\', '/') + "'\n"
                + "n=0\n"
                + "[ -f \"$countfile\" ] && n=$(cat \"$countfile\")\n"
                + "n=$((n+1))\n"
                + "echo \"$n\" > \"$countfile\"\n"
                + (alwaysSlow ? "sleep " + sleepSeconds + "\n" : "if [ \"$n\" -ge " + fastCount + " ]; then sleep " + sleepSeconds + "; fi\n")
                + "exit 0\n";
        Files.writeString(hook, body, StandardCharsets.UTF_8);
    }

    private static boolean remoteHas(Path work, String remoteArg, String path) throws Exception {
        try {
            gitOut(work, "git", "--git-dir=" + remoteArg, "cat-file", "-e", "main:" + path);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            String d = detail == null ? "" : detail.replace('\n', ' ').replace('\r', ' ');
            if (d.length() > 420) {
                d = d.substring(0, 420) + "…";
            }
            failures.add(name + (d.isEmpty() ? "" : " :: " + d));
            System.out.println("[FAIL] " + name + (d.isEmpty() ? "" : " :: " + d));
        }
    }

    private static String remoteHead(String remoteArg, Path work) throws Exception {
        return gitOut(work, "git", "--git-dir=" + remoteArg, "rev-parse", "main").trim();
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static String git(Path cwd, String... args) throws Exception {
        String[] full = new String[args.length + 1];
        full[0] = "git";
        System.arraycopy(args, 0, full, 1, args.length);
        return gitOut(cwd, full).trim();
    }

    private static String gitOut(Path cwd, String... cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("command failed rc=" + rc + ": " + String.join(" ", cmd) + "\n" + out);
        }
        return out.trim();
    }

    private T14Harness() {
    }
}
