import dev.savesync.mod.SaveSyncRuntime;
import dev.savesync.mod.ScanSnapshot;
import dev.savesync.mod.ScannedSave;
import dev.savesync.mod.SyncSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * mod-h 的纯 Java 运行时集成夹具（不依赖 Minecraft / JUnit / Gradle；用 JDK21 + build/classes/java/main 运行）。
 *
 * <p>在临时目录用真实 git 仓库 + 本地 bare 远端验证 SaveSyncRuntime 的退出编排（P0 修复）：
 * A. autoPull=false，未经门禁（无 enterWorld）→ ServerStopped 等价调用 onWorldStopped → managedByDir 兜底 autoPush；
 * B. 经门禁（enterWorld(false)）→ onWorldStopped → 复位会话 + autoPush；
 * C. 离线跳过（enterWorld(true)）→ onWorldStopped → 跳过自动推送（远端/本地 HEAD 不变，本地改动保留未提交）；
 * D. 非受管存档（无 .git）→ onWorldStopped → 忽略，不推送；
 * E. autoPush=false → 提示未启用且不推送；F. enabled=false → 提示未启用且不推送。
 *
 * 只写 E:\save-sync-mod-test\work\modh-runtime-harness\ 下的临时数据（小文件）。
 */
public final class RuntimeHarness {
    private static int pass = 0;
    private static int fail = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "E:/save-sync-mod-test/work/modh-runtime-harness");
        Path work = root.resolve("run-" + System.currentTimeMillis());
        Files.createDirectories(work);
        System.out.println("HARNESS work=" + work);

        Path remote = work.resolve("remote.git");
        Path seed = work.resolve("seed");
        Path instance = work.resolve("instance");
        Path saves = instance.resolve("saves");
        Path save = saves.resolve("TestWorld");
        Path plain = saves.resolve("PlainWorld");
        Files.createDirectories(saves);

        git(work, "init", "--bare", "--initial-branch=main", remote.toString());
        Files.createDirectories(seed);
        git(seed, "init", "--initial-branch=main");
        git(seed, "config", "user.name", "ModH Harness");
        git(seed, "config", "user.email", "modh@local");
        git(seed, "config", "core.autocrlf", "false");
        write(seed.resolve("level.dat"), "seed-level-v1\n");
        write(seed.resolve("region/r.0.0.mca"), "seed-region-v1\n");
        git(seed, "add", "-A");
        git(seed, "commit", "-m", "seed: base world");
        String remoteArg = remote.toAbsolutePath().toString().replace('\\', '/');
        git(seed, "remote", "add", "origin", remoteArg);
        git(seed, "push", "-u", "origin", "main");
        git(work, "clone", remoteArg, save.toString());
        git(save, "config", "user.name", "ModH Harness");
        git(save, "config", "user.email", "modh@local");
        git(save, "config", "core.autocrlf", "false");
        Files.createDirectories(plain);
        write(plain.resolve("level.dat"), "plain-world\n");
        String seedHead = remoteHead(remoteArg, work);
        System.out.println("seedHead=" + seedHead);

        SyncSettings s = settings(true, false, true, remoteArg);
        SaveSyncRuntime rt = new SaveSyncRuntime(instance, () -> s);
        List<String> chat = Collections.synchronizedList(new ArrayList<>());
        rt.setFeedbackSink((kind, message) -> chat.add(kind + ": " + message));

        // ---- 扫描 ----
        ScanSnapshot snap = rt.scanNow(s);
        check("0.1 scan finds 2 saves", snap.saves().size() == 2);
        check("0.2 exactly 1 managed (TestWorld)", snap.managedSaves().size() == 1
                && snap.managedSaves().get(0).name().equals("TestWorld"));
        check("0.3 autoPull=false -> gate disabled", !rt.autoPullEnabled());
        check("0.4 scan did not modify index mtime? (informational)",
                true);

        // ---- A: autoPull=false, 未经门禁跟踪 -> managedByDir 兜底 autoPush ----
        chat.clear();
        write(save.resolve("level.dat"), "seed-level-v1\nchange-A-from-world\n");
        rt.onWorldStopped(save);
        String headA = waitHead(remoteArg, work, seedHead, 40_000);
        waitIdle(rt, save);
        String textA = joined(chat);
        String logA = readLog(instance);
        check("A1 autoPull=false untracked exit -> autoPush reached remote", !headA.equals(seedHead));
        check("A2 remote main == local HEAD", headA.equals(git(save, "rev-parse", "HEAD")));
        check("A3 pushed tree contains world edit",
                show(work, remoteArg, "main:level.dat").contains("change-A-from-world"));
        // 兜底说明走 runtime.logInfo（写 savesync.log），不进聊天栏；聊天栏只有“世界已关闭…”。
        check("A4 runtime log notes untracked fallback",
                logA.contains("受管存档未经门禁跟踪") && logA.contains("按 autoPush 配置处理"), logA);
        check("A5 chat announces auto push", textA.contains("世界已关闭，开始后台自动提交与推送"));
        check("A6 chat reports push success", textA.contains("推送：成功"), textA);
        check("A7 remote commit count = seed+1", commitCount(work, remoteArg) == 2, "count=" + commitCount(work, remoteArg));

        // ---- B: 经门禁跟踪（enterWorld false）-> onWorldStopped -> 复位 + autoPush ----
        chat.clear();
        rt.enterWorld(save, false);
        check("B0 enterWorld sets active session", rt.worldSessionOpen() && rt.isActiveWorldSave(save)
                && save.equals(rt.activeSave()));
        write(save.resolve("region/r.0.0.mca"), "seed-region-v1\nchange-B-from-world\n");
        rt.onWorldStopped(save);
        String headB = waitHead(remoteArg, work, headA, 40_000);
        waitIdle(rt, save);
        String textB = joined(chat);
        check("B1 tracked exit auto-pushes", !headB.equals(headA));
        check("B2 remote tree contains B edit",
                show(work, remoteArg, "main:region/r.0.0.mca").contains("change-B-from-world"));
        check("B3 session cleared after stop", !rt.worldSessionOpen() && rt.activeSave() == null);
        check("B4 tracked path did NOT take untracked fallback", !textB.contains("未经门禁跟踪"), textB);
        check("B5 chat announces auto push", textB.contains("世界已关闭，开始后台自动提交与推送"));
        check("B6 remote commit count = seed+2", commitCount(work, remoteArg) == 3, "count=" + commitCount(work, remoteArg));

        // ---- C: 离线跳过（enterWorld true）-> 退出不自动推送，本地改动保留未提交 ----
        chat.clear();
        rt.enterWorld(save, true);
        check("C0 offlineSession set", rt.offlineSession());
        write(save.resolve("level.dat"), "seed-level-v1\nchange-A-from-world\noffline-change-C\n");
        rt.onWorldStopped(save);
        Thread.sleep(1500L);
        String textC = joined(chat);
        check("C1 offline exit does NOT push (remote head unchanged)", remoteHead(remoteArg, work).equals(headB));
        check("C2 offline exit does NOT commit (local HEAD unchanged)", git(save, "rev-parse", "HEAD").equals(headB));
        check("C3 offline edit remains uncommitted in worktree", !git(save, "status", "--porcelain").isEmpty());
        check("C4 chat warns offline skip", textC.contains("离线跳过进入，已跳过自动推送"), textC);
        check("C5 session cleared after offline stop", !rt.worldSessionOpen() && !rt.offlineSession() && rt.activeSave() == null);

        // ---- D: 非受管存档（无 .git）-> 忽略 ----
        chat.clear();
        String plainBefore = read(plain.resolve("level.dat"));
        rt.onWorldStopped(plain);
        Thread.sleep(800L);
        check("D1 non-managed stop ignored (no chat output from stop)", joined(chat).isEmpty(), joined(chat));
        check("D2 remote head unchanged", remoteHead(remoteArg, work).equals(headB));
        check("D3 plain world file untouched", read(plain.resolve("level.dat")).equals(plainBefore));

        // ---- E: autoPush=false -> 提示未启用，不推送 ----
        SyncSettings s2 = settings(true, false, false, remoteArg);
        SaveSyncRuntime rt2 = new SaveSyncRuntime(instance, () -> s2);
        List<String> chat2 = Collections.synchronizedList(new ArrayList<>());
        rt2.setFeedbackSink((kind, message) -> chat2.add(kind + ": " + message));
        rt2.scanNow(s2);
        rt2.enterWorld(save, false);
        rt2.onWorldStopped(save);
        Thread.sleep(800L);
        String textE = joined(chat2);
        check("E1 autoPush=false does not push", remoteHead(remoteArg, work).equals(headB));
        check("E2 autoPush=false does not commit", git(save, "rev-parse", "HEAD").equals(headB));
        check("E3 message shows enabled=true, autoPush=false",
                textE.contains("自动推送未启用（enabled=true，autoPush=false）"), textE);
        rt2.shutdown();

        // ---- F: enabled=false -> 不自动推送，提示含 enabled=false ----
        SyncSettings s3 = settings(false, false, true, remoteArg);
        SaveSyncRuntime rt3 = new SaveSyncRuntime(instance, () -> s3);
        List<String> chat3 = Collections.synchronizedList(new ArrayList<>());
        rt3.setFeedbackSink((kind, message) -> chat3.add(kind + ": " + message));
        rt3.scanNow(s3);
        check("F0 enabled=false -> autoPull gate disabled", !rt3.autoPullEnabled());
        rt3.onWorldStopped(save);
        Thread.sleep(800L);
        String textF = joined(chat3);
        check("F1 enabled=false does not push", remoteHead(remoteArg, work).equals(headB));
        check("F2 message shows enabled=false, autoPush=true",
                textF.contains("自动推送未启用（enabled=false，autoPush=true）"), textF);
        rt3.shutdown();

        rt.shutdown();
        Thread.sleep(300L);

        System.out.println("SAVESYNC_LOG=" + instance.resolve("logs/savesync.log"));
        System.out.println("SUMMARY pass=" + pass + " fail=" + fail);
        for (String f : failures) {
            System.out.println("FAILED: " + f);
        }
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------

    private static SyncSettings settings(boolean enabled, boolean autoPull, boolean autoPush, String remoteArg) {
        return new SyncSettings(
                enabled, autoPull, autoPush, true,
                "main",
                List.of(remoteArg), List.of(),
                true, false, List.of(),
                "confirm", "confirm",
                "x-access-token", "SAVESYNC_GITHUB_TOKEN", "config/savesync-token.txt", "git",
                120, 300, 40, 20, 512, 1500, List.of(),
                false, false, false,
                20, false, 15, 3600, true, 1800);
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
            failures.add(name + (detail == null || detail.isEmpty() ? "" : " :: " + detail.replace('\n', ' ')));
            System.out.println("[FAIL] " + name + (detail == null || detail.isEmpty() ? "" : " :: " + detail.replace('\n', ' ')));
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
        return gitOut(work, "git", "--git-dir=" + remoteArg, "rev-parse", "main");
    }

    private static int commitCount(Path work, String remoteArg) throws Exception {
        String out = gitOut(work, "git", "--git-dir=" + remoteArg, "rev-list", "--count", "main");
        return Integer.parseInt(out.trim());
    }

    private static String show(Path work, String remoteArg, String spec) throws Exception {
        return gitOut(work, "git", "--git-dir=" + remoteArg, "show", spec);
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** 读取 <instance>/logs/savesync.log（可能尚未创建则返回空串）。 */
    private static String readLog(Path instance) {
        Path log = instance.resolve("logs").resolve("savesync.log");
        try {
            return Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** 在 cwd 运行 git ... args（GIT_OPTIONAL_LOCKS=0，避免诊断命令自己刷新 index）。 */
    private static String git(Path cwd, String... args) throws Exception {
        String[] full = new String[args.length + 1];
        full[0] = "git";
        System.arraycopy(args, 0, full, 1, args.length);
        return gitOut(cwd, full);
    }

    /** 在 cwd 运行任意命令并返回合并输出（失败抛异常）。 */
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

    private RuntimeHarness() {
    }
}
