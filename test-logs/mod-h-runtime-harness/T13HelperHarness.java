import dev.savesync.helper.HelperIpc;
import dev.savesync.mod.HelperConflict;
import dev.savesync.mod.HelperLauncher;
import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.ScanSnapshot;
import dev.savesync.mod.SyncSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * T10/T13 运行时集成夹具（不依赖 Minecraft / Gradle）：用真实 git 仓库 + 本地 bare 远端 + 真实 helper 子进程（由
 * SaveSyncRuntime.startHelperForWorld → HelperLauncher 启动），验证：
 * H. helper 启动（--state-dir / state.json WAITING / gamePid / helperPid 存活 / 日志 STAGE=WAIT / 自有 helper 不冲突）；
 * S. helper 存活时 onWorldStopped **不**做进程内 autoPush（只复位 + 日志“跳过进程内 autoPush”/聊天“已交给独立 helper”）；
 * C. requestHelperCancel 写 control.json → helper watcher 回 ack CANCELLED（真实子进程）→ state 终态 CANCELLED、进程退出；
 * F. helper 已死/终态后 onWorldStopped 走进程内 autoPush 兜底并成功推送；
 * X. 外部活跃 helper（state helperPid 存活、gamePid≠当前、非终态）→ blockingHelperState 非空；终态/已死/own → 放行；
 *    readHelperAck 按 requestId 匹配（CANCELLED/ALREADY_DONE），旧 requestId 的 ack 被忽略。
 */
public final class T13HelperHarness {
    private static int pass = 0;
    private static int fail = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "E:/save-sync-mod-test/work/modh-runtime-harness");
        Path work = root.resolve("t13-run-" + System.currentTimeMillis());
        Files.createDirectories(work);
        System.out.println("HARNESS work=" + work);

        Path remote = work.resolve("remote.git");
        Path seed = work.resolve("seed");
        Path instance = work.resolve("instance");
        Path saves = instance.resolve("saves");
        Path save = saves.resolve("T13World");
        Files.createDirectories(saves);

        git(work, "init", "--bare", "--initial-branch=main", remote.toString());
        Files.createDirectories(seed);
        git(seed, "init", "--initial-branch=main");
        git(seed, "config", "user.name", "ModH T13 Harness");
        git(seed, "config", "user.email", "modh-t13@local");
        git(seed, "config", "core.autocrlf", "false");
        write(seed.resolve("level.dat"), "seed-level-v1\n");
        write(seed.resolve("region/r.0.0.mca"), "seed-region-v1\n");
        git(seed, "add", "-A");
        git(seed, "commit", "-m", "seed: base world");
        String remoteArg = remote.toAbsolutePath().toString().replace('\\', '/');
        git(seed, "remote", "add", "origin", remoteArg);
        git(seed, "push", "-u", "origin", "main");
        git(work, "clone", remoteArg, save.toString());
        git(save, "config", "user.name", "ModH T13 Harness");
        git(save, "config", "user.email", "modh-t13@local");
        git(save, "config", "core.autocrlf", "false");
        String seedHead = gitOut(work, "git", "--git-dir=" + remoteArg, "rev-parse", "main").trim();
        System.out.println("seedHead=" + seedHead);

        SyncSettings s = new SyncSettings(
                true, false, true, true, "main",
                List.of(remoteArg), List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                120, 300, 40, 20, 512, 1500, List.of(),
                false, false, false,
                20, true, 5, 3600, true, 1800); // helper.enabled=true, pollSeconds=5（测试加速）
        Path helpersDir = HelperIpc.helpersDir(instance);
        String key = HelperIpc.repoKey(save);
        Path stateFile = HelperIpc.stateFile(helpersDir, key);
        System.out.println("stateFile=" + stateFile);

        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        List<String> chat = Collections.synchronizedList(new ArrayList<>());
        rt.setFeedbackSink((kind, message) -> chat.add(kind + ": " + message));

        ScanSnapshot snap = rt.scanNow(s);
        check("0.1 scan: 1 managed T13World", snap.managedSaves().size() == 1
                && snap.managedSaves().get(0).name().equals("T13World"));
        ScannedSave sc = snap.managedSaves().get(0);
        check("0.2 helper.state dir under gameDir/config/savesync/helpers",
                helpersDir.equals(instance.toAbsolutePath().normalize().resolve("config").resolve("savesync").resolve("helpers")));

        // ---------------- H: 启动真实 helper ----------------
        rt.enterWorld(save, false);
        chat.clear();
        boolean launched = rt.startHelperForWorld(sc);
        check("H1 startHelperForWorld returned true", launched);
        HelperIpc.State st = null;
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            st = rt.readHelperState(sc);
            if (st != null && HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(st.phase()) && st.helperPid() > 0) {
                break;
            }
            Thread.sleep(150L);
        }
        check("H2 state.json written with phase=WAITING_FOR_GAME_EXIT", st != null
                && HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(st.phase()), String.valueOf(st));
        check("H2b state file exists at HelpersDir/<key>.state.json", Files.isRegularFile(stateFile));
        check("H2c state.gamePid == current harness pid", st != null && st.gamePid() == ProcessHandle.current().pid(),
                st == null ? "null" : "gamePid=" + st.gamePid() + " current=" + ProcessHandle.current().pid());
        check("H2d state.helperPid alive & startInstant matches", st != null && HelperConflict.isHelperAlive(st),
                st == null ? "null" : "helperPid=" + st.helperPid() + " start=" + st.helperStartInstantMs());
        check("H2e state.repoName=T13World / repoPath normalized", st != null && "T13World".equals(st.repoName())
                && st.repoPath() != null && st.repoPath().replace('\\', '/').toLowerCase().endsWith("/saves/t13world"),
                st == null ? "null" : st.repoPath());
        check("H2f isHelperStarted(save) true while helper alive", rt.isHelperStarted(save));
        check("H2g own helper does NOT block entry", rt.blockingHelperState(sc) == null);
        String act = rt.helperActivityLabel(save);
        check("H2h helperActivityLabel shows 后台同步中/等待旧游戏进程退出", act != null && act.contains("后台同步中")
                && act.contains("等待旧游戏进程退出"), String.valueOf(act));
        Path helperLog = HelperLauncher.logFile(instance);
        boolean logSeen = false;
        deadline = System.currentTimeMillis() + 8000L;
        String logText = "";
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(helperLog)) {
                logText = Files.readString(helperLog, StandardCharsets.UTF_8);
                if (logText.contains("STAGE=WAIT")) {
                    logSeen = true;
                    break;
                }
            }
            Thread.sleep(150L);
        }
        check("H2i helper log exists & has STAGE=WAIT", logSeen, logText.length() > 500 ? logText.substring(0, 500) : logText);

        // ---------------- S: helper 存活 → onWorldStopped 跳过进程内 autoPush ----------------
        write(save.resolve("level.dat"), "seed-level-v1\nhelper-owns-this-edit\n");
        chat.clear();
        rt.onWorldStopped(save);
        Thread.sleep(1800L);
        String chatSkip = joined(chat);
        Path syncLog = instance.resolve("logs").resolve("savesync.log");
        String logSkip = Files.exists(syncLog) ? Files.readString(syncLog, StandardCharsets.UTF_8) : "";
        check("S1 no in-process autoPush announced", !chatSkip.contains("开始后台自动提交与推送"), chatSkip);
        check("S2 chat says handed to standalone helper", chatSkip.contains("已交给独立 helper"), chatSkip);
        check("S3 savesync.log says skip in-process autoPush", logSkip.contains("跳过进程内 autoPush"), logSkip);
        check("S4 remote NOT advanced yet (helper waits for game exit)", remoteHead(remoteArg, work).equals(seedHead));
        check("S5 local HEAD unchanged (not committed)", git(save, "rev-parse", "HEAD").equals(seedHead));
        check("S6 edit still uncommitted in worktree", !git(save, "status", "--porcelain").isEmpty());
        check("S7 session state cleared after stop", !rt.worldSessionOpen() && rt.activeSave() == null);
        check("S8 helper still waiting (alive) after stop", rt.isHelperStarted(save));

        // ---------------- C: 真实 helper WAITING 阶段取消（control → watcher → ack CANCELLED） ----------------
        chat.clear();
        SaveSyncRuntime.HelperCancelRequest rr = rt.requestHelperCancel(sc);
        check("C1 requestHelperCancel ok", rr.ok() && rr.requestId() != null && !rr.requestId().isBlank(), String.valueOf(rr));
        HelperIpc.Control ctl = HelperIpc.readControl(helpersDir, key);
        check("C1b control.json has requestId + action=cancel", ctl != null && rr.requestId().equals(ctl.requestId())
                && HelperIpc.ACTION_CANCEL.equals(ctl.action()), String.valueOf(ctl));
        HelperIpc.Ack ack = null;
        deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            ack = rt.readHelperAck(sc, rr.requestId());
            if (ack != null) {
                break;
            }
            Thread.sleep(100L);
        }
        check("C2 real helper ack matched requestId", ack != null && rr.requestId().equals(ack.requestId()), String.valueOf(ack));
        check("C3 real helper ack status=CANCELLED (WAITING cancel)", ack != null
                && HelperIpc.ACK_CANCELLED.equals(ack.status()), ack == null ? "null" : ack.status() + " / " + ack.message());
        HelperIpc.State stFinal = null;
        deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            stFinal = rt.readHelperState(sc);
            if (stFinal != null && stFinal.isFinal() && !HelperConflict.isHelperAlive(stFinal)) {
                break;
            }
            Thread.sleep(150L);
        }
        check("C4 helper state final + phase=CANCELLED", stFinal != null && stFinal.isFinal()
                && HelperIpc.PHASE_CANCELLED.equals(stFinal.phase()),
                stFinal == null ? "null" : stFinal.phase() + " final=" + stFinal.isFinal());
        check("C5 helper process dead after cancel", stFinal == null || !HelperConflict.isHelperAlive(stFinal));
        check("C6 isHelperStarted false after helper exited", !rt.isHelperStarted(save));
        check("C7 own final helper does not block entry", rt.blockingHelperState(sc) == null);
        HelperIpc.Ack stale = rt.readHelperAck(sc, "non-matching-request-id");
        check("C8 stale requestId ack ignored", stale == null);

        // ---------------- F: helper 已死/终态 → onWorldStopped 走进程内 autoPush 兜底 ----------------
        chat.clear();
        rt.enterWorld(save, false);
        rt.onWorldStopped(save);
        String headF = waitHead(remoteArg, work, seedHead, 40_000L);
        waitIdle(rt, save);
        String chatF = joined(chat);
        check("F1 helper dead -> in-process autoPush pushes", !headF.equals(seedHead), "head=" + headF);
        check("F2 remote tree contains the deferred edit", show(work, remoteArg, "main:level.dat").contains("helper-owns-this-edit"));
        check("F3 chat announces in-process autoPush", chatF.contains("世界已关闭，开始后台自动提交与推送"), chatF);
        check("F3b chat does NOT say handed to helper", !chatF.contains("已交给独立 helper"), chatF);
        check("F4 in-process push success in chat", chatF.contains("推送：成功"), chatF);
        check("F5 remote main == local HEAD", remoteHead(remoteArg, work).equals(git(save, "rev-parse", "HEAD")));

        // ---------------- X: 外部活跃 helper 的冲突判定 / ack 解析（fake state，不改真实 helper） ----------------
        long now = System.currentTimeMillis();
        long curPid = ProcessHandle.current().pid();
        long actualStart = ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        long fakeGamePid = curPid + 424242L;
        HelperIpc.writeState(helpersDir, key, new HelperIpc.State(curPid, fakeGamePid, save.toString(), "T13World",
                HelperIpc.PHASE_PUSHING, "fake slow push", now, now - 1000L, false, false, actualStart,
                0, 2, 1, 0, 1, "NONE", null, null));
        HelperIpc.State block = rt.blockingHelperState(sc);
        check("X1 foreign active helper blocks entry", block != null && HelperIpc.PHASE_PUSHING.equals(block.phase()), String.valueOf(block));
        String act2 = rt.helperActivityLabel(save);
        check("X2 activity label shows 正在提交并推送", act2 != null && act2.contains("正在提交并推送"), String.valueOf(act2));
        check("X3 foreign helper is NOT own helper (isHelperStarted false)", !rt.isHelperStarted(save));
        SaveSyncRuntime.HelperCancelRequest rr2 = rt.requestHelperCancel(sc);
        check("X4 second control written", rr2.ok() && rr2.requestId() != null);
        HelperIpc.writeAck(helpersDir, key, new HelperIpc.Ack(rr2.requestId(), HelperIpc.ACK_CANCELLED, "fake cancelled", now + 10L));
        HelperIpc.Ack a2 = rt.readHelperAck(sc, rr2.requestId());
        check("X5 matching CANCELLED ack read", a2 != null && HelperIpc.ACK_CANCELLED.equals(a2.status())
                && HelperConflict.isAckSuccess(a2.status()), String.valueOf(a2));
        SaveSyncRuntime.HelperCancelRequest rr3 = rt.requestHelperCancel(sc);
        HelperIpc.writeAck(helpersDir, key, new HelperIpc.Ack(rr3.requestId(), HelperIpc.ACK_ALREADY_DONE, "done", now + 20L));
        HelperIpc.Ack a3 = rt.readHelperAck(sc, rr3.requestId());
        check("X6 matching ALREADY_DONE ack read", a3 != null && HelperIpc.ACK_ALREADY_DONE.equals(a3.status())
                && HelperConflict.isAckSuccess(a3.status()), String.valueOf(a3));
        SaveSyncRuntime.HelperCancelRequest rr4 = rt.requestHelperCancel(sc);
        HelperIpc.writeAck(helpersDir, key, new HelperIpc.Ack(rr4.requestId(), HelperIpc.ACK_CANCEL_FAILED, "failed", now + 30L));
        HelperIpc.Ack a4 = rt.readHelperAck(sc, rr4.requestId());
        check("X7 matching CANCEL_FAILED ack read (failure)", a4 != null && HelperIpc.ACK_CANCEL_FAILED.equals(a4.status())
                && HelperConflict.isAckFailure(a4.status()), String.valueOf(a4));
        // 终态外部 state → 放行
        HelperIpc.writeState(helpersDir, key, new HelperIpc.State(curPid, fakeGamePid, save.toString(), "T13World",
                HelperIpc.PHASE_DONE, "done", now + 40L, now, true, false, actualStart, 1, 2, 1, 0, 0, "NONE", null, null));
        check("X8 final foreign state does not block", rt.blockingHelperState(sc) == null);
        // 已死 helperPID（非终态 phase）→ 放行
        HelperIpc.writeState(helpersDir, key, new HelperIpc.State(Long.MAX_VALUE, fakeGamePid, save.toString(), "T13World",
                HelperIpc.PHASE_PUSHING, "dead helper", now + 50L, now, false, false, 0L, 0, 2, 1, 0, 1, "NONE", null, null));
        check("X9 dead foreign helper does not block", rt.blockingHelperState(sc) == null);
        // 同进程自有 helper（gamePid=当前 pid，WAITING）→ 不挡
        HelperIpc.writeState(helpersDir, key, new HelperIpc.State(curPid, curPid, save.toString(), "T13World",
                HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, "own waiting", now + 60L, now, false, false, actualStart, 0, 0, 0, 0, 0, "NONE", null, null));
        check("X10 own waiting helper (gamePid=current) does not block", rt.blockingHelperState(sc) == null);
        check("X11 own waiting helper shows as activity (等待旧游戏进程退出)",
                rt.helperActivityLabel(save) != null && rt.helperActivityLabel(save).contains("等待旧游戏进程退出"));
        // PID 复用：helperPid=当前 pid 但 startInstant 明显不符 → 视为已死 → 不挡
        HelperIpc.writeState(helpersDir, key, new HelperIpc.State(curPid, fakeGamePid, save.toString(), "T13World",
                HelperIpc.PHASE_PUSHING, "pid reused", now + 70L, now, false, false,
                actualStart > 0 ? actualStart + 600_000L : 0L, 0, 2, 1, 0, 1, "NONE", null, null));
        check("X12 pid reuse (startInstant mismatch) does not block", actualStart <= 0L || rt.blockingHelperState(sc) == null);

        rt.shutdown();
        Thread.sleep(300L);
        System.out.println("HELPER_LOG=" + helperLog);
        System.out.println("SAVESYNC_LOG=" + syncLog);
        System.out.println("SUMMARY pass=" + pass + " fail=" + fail);
        for (String f : failures) {
            System.out.println("FAILED: " + f);
        }
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------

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
            if (d.length() > 400) {
                d = d.substring(0, 400) + "…";
            }
            failures.add(name + (d.isEmpty() ? "" : " :: " + d));
            System.out.println("[FAIL] " + name + (d.isEmpty() ? "" : " :: " + d));
        }
    }

    private static String joined(List<String> chat) {
        synchronized (chat) {
            return String.join("\n", chat);
        }
    }

    private static void waitIdle(SaveSyncRuntime rt, Path save) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline && rt.isBusy(save)) {
            Thread.sleep(50L);
        }
        Thread.sleep(150L);
    }

    private static String waitHead(String remoteArg, Path work, String oldHead, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String head = oldHead;
        while (System.currentTimeMillis() < deadline) {
            head = remoteHead(remoteArg, work);
            if (!head.equals(oldHead)) {
                return head;
            }
            Thread.sleep(100L);
        }
        return head;
    }

    private static String remoteHead(String remoteArg, Path work) throws Exception {
        return gitOut(work, "git", "--git-dir=" + remoteArg, "rev-parse", "main").trim();
    }

    private static String show(Path work, String remoteArg, String spec) throws Exception {
        return gitOut(work, "git", "--git-dir=" + remoteArg, "show", spec);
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

    private T13HelperHarness() {
    }
}
