package dev.savesync.acceptance;

import dev.savesync.archive.ArchiveException;
import dev.savesync.archive.ArchiveNaming;
import dev.savesync.archive.ArchiveOp;
import dev.savesync.archive.ArchiveRemote;
import dev.savesync.archive.ArchiveStore;
import dev.savesync.helper.HelperIpc;
import dev.savesync.helper.PushJournal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static dev.savesync.acceptance.ArchiveReopenSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * T17 归档重开独立验收（ARCHIVE 主流程 / Release 失败 / 分片中断续跑 / 安全前置 / 队列与超时续跑）。
 *
 * <p>独立于 core-h 的 harness：本地 bare remote + 独立实现的 {@link ArchiveMockGitHub}（JDK HttpServer，127.0.0.1 随机端口）
 * + 独立 JVM 启动真实 {@code ArchiveWorkerMain}（classpath 仅 build/classes/java/main）。真实 GitHub Actions / 真实附件
 * zip 内容由 workflow-h 线上实测（另见 docs/ARCHIVE-TEST-REPORT.md 的分节）；本类只验证本地可复现的契约与状态机。</p>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("A0. 归档重开：ARCHIVE 全流程/失败/分片续跑/安全前置/队列/超时续跑（独立 mock API）")
class ArchiveReopenAcceptanceTest extends AcceptanceTestBase {

    // ------------------------------------------------------------------
    // A0: --help / 用法错误
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A0 ArchiveWorkerMain --help 列出全部关键参数并 exit 0；未知参数/缺必填 → exit 2 + 用法摘要")
    void a00_workerHelpAndUsage() throws Exception {
        requireTestRoot();
        Path dir = freshCaseDir("archive/a00-help");
        try {
            List<String> helpCmd = List.of(javaExe(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", mainClassesDir().toString(), WORKER_MAIN, "--help");
            Result r = exec(dir, helpCmd, null, null, 40);
            log("--help exit=" + r.exitCode() + "\n" + r.output());
            assertEquals(0, r.exitCode(), "--help 应 exit 0");
            for (String flag : List.of("--game-dir", "--parent-pid", "--timeout-seconds", "--token-file", "--token-env",
                    "--tray", "--workflow", "--branch", "--dispatch-ref", "--allowed-remote", "--allow-public-remote-sync",
                    "--api-base", "--owner", "--repo", "--part-mib", "--chunk-bytes", "--poll-ms", "--log-file",
                    "--no-parent-wait", "--dwell-seconds", "--help")) {
                assertTrue(r.output().contains(flag), "--help 应列出参数 " + flag + ":\n" + r.output());
            }
            // 未知参数
            Result bad1 = exec(dir, List.of(javaExe(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", mainClassesDir().toString(), WORKER_MAIN, "--definitely-not-a-flag"), null, null, 40);
            log("unknown arg exit=" + bad1.exitCode());
            assertEquals(2, bad1.exitCode(), "未知参数应 exit 2");
            assertTrue(bad1.output().contains("--game-dir") || bad1.output().contains("用法"), "参数错误应附用法摘要（stderr）:\n" + bad1.output());
            // 缺必填 --game-dir
            Result bad2 = exec(dir, List.of(javaExe(), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", mainClassesDir().toString(), WORKER_MAIN, "--tray", "false"), null, null, 40);
            assertEquals(2, bad2.exitCode(), "缺必填 --game-dir 应 exit 2");
            log("A0 PASS: --help exit 0 lists all flags; unknown/missing args exit 2");
        } finally {
            deleteTree(dir);
        }
    }

    // ------------------------------------------------------------------
    // A-01: ARCHIVE 全流程成功
    // ------------------------------------------------------------------

    @Test
    @DisplayName("A-01 ARCHIVE 全流程成功：QUEUED→…→COMPLETED；C 为无父 root、tree 含 workflow+seq=1 且无 .git；staging 逐片推送（块 SHA 链）+ force main old→C + 删 temp ref；dispatch inputs/run 轮询/release 附件校验；本地 HEAD=C/seq=1/clean/旧历史不在 main；token 不泄漏")
    void a01_archiveHappyPath() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("a01-happy", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 2;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            mock.behavior().partCount = 2;
            mock.behavior().sumsFile = true;

            ArchiveOp queued = ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            log("queued: " + queued);
            assertEquals("ARCHIVE", queued.mode());
            assertEquals("QUEUED", queued.phase());
            assertEquals(0, queued.seq(), "首次归档 seq 应为 0");
            assertEquals(0, queued.reservedSeq());
            assertEquals("main", queued.branch());
            assertEquals("SaveSync", queued.tagUser() == null ? "SaveSync" : queued.tagUser());
            assertTrue(queued.active());
            assertFalse(queued.terminal());
            assertNotNull(queued.runId());
            assertTrue(queued.runId().matches("[0-9a-fA-F-]{16,}"), "enqueue 应生成 UUID runId: " + queued.runId());
            // 注：tagName/stagingRef 在 worker PREPARING 阶段才确定（QUEUED 时可为 null）；预览由 ArchiveStore.peekTagTemplate 提供（G-03 验证）。
            log("enqueue: runId=" + queued.runId() + " seq=" + queued.seq() + " tagUser=" + queued.tagUser());

            WorkerProc wp = startWorker(f, mock);
            int exit = awaitExit(wp.process(), 120);
            String logText = readLog(f);
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("worker exit=" + exit + " op=" + done);
            log("worker log:\n" + logText);
            assertEquals(0, exit, "成功流程 worker 应 exit 0；日志:\n" + logText);
            assertNotNull(done);

            // ---- 终态字段 ----
            assertEquals("COMPLETED", done.phase(), "终态应为 COMPLETED；failureReason=" + done.failureReason());
            assertTrue(done.completed());
            assertFalse(done.active());
            assertFalse(done.failed());
            assertTrue(done.terminal());
            assertNull(done.failureReason(), "成功不应有 failureReason");
            String c = done.targetSha();
            assertNotNull(c);
            assertTrue(c.matches("[0-9a-f]{40}"), "targetSha 应为 40 位小写 hex: " + c);
            assertEquals(queued.runId(), done.runId(), "runId 应沿用");
            assertEquals("refs/savesync-archive/" + done.runId(), done.stagingRef(), "stagingRef 格式");
            String tag = done.tagName();
            log("C=" + c + " tag=" + tag + " plannedChunks=" + done.plannedChunks() + " chunksPushed=" + done.chunksPushed()
                    + " chunkShas=" + done.chunkShas());
            // tag = <seq>-<C_sha>-<tagUser>-<yyyy-MM-dd-HH.mm>（本地时区）
            String expectedPrefix = "0-" + c + "-" + ArchiveNaming.sanitizeUser("SaveSync") + "-";
            assertTrue(tag.startsWith(expectedPrefix), "tag 应以 <seq>-<C_sha>-<tagUser>- 开头: " + tag);
            assertTrue(tag.substring(expectedPrefix.length()).matches("\\d{4}-\\d{2}-\\d{2}-\\d{2}\\.\\d{2}"),
                    "tag 时间后缀应为 yyyy-MM-dd-HH.mm（本地时区）: " + tag);
            assertTrue(tag.length() < 100, "tag 长度应 <100: " + tag.length());
            assertTrue(done.plannedChunks() >= 3, "chunkBytes=120 + 小文件夹具应切 ≥3 片，实际 " + done.plannedChunks());
            assertEquals(done.plannedChunks(), done.chunksPushed(), "应推送完全部分片");
            assertEquals(done.plannedChunks(), done.chunkShas().size(), "chunkShas 应记录每片 commit SHA");
            for (String sha : done.chunkShas()) {
                assertTrue(sha.matches("[0-9a-f]{40}"), "chunkShas 每项应为 40 位 hex: " + sha);
            }
            assertTrue(done.stagingFinalPushed(), "stagingFinalPushed 应为 true（C 已推 temp ref）");
            assertTrue(done.dispatchSent(), "dispatchSent 应为 true");
            assertTrue(done.dispatchAttempts() >= 1, "dispatchAttempts ≥1");
            assertTrue(done.githubRunId() > 0, "应记录 githubRunId");
            assertTrue(done.releaseId() > 0, "应记录 releaseId");
            assertTrue(done.releaseUrl() != null && !done.releaseUrl().isBlank(), "应记录 releaseUrl");
            assertTrue(done.updatedAtMs() >= done.createdAtMs());
            assertTrue(ArchiveOp.TERMINAL_PHASES.contains(done.phase()));

            // ---- C 是 root（无 parent）；tree = 当前快照 + workflow + seq+1；无 .git ----
            Result cat = git(f.caseDir(), "-C", f.bare().toString(), "cat-file", "-p", c);
            assertEquals(0, cat.exitCode(), "cat-file C 应成功");
            log("C commit object:\n" + cat.output());
            for (String line : cat.output().split("\\R")) {
                assertFalse(line.startsWith("parent "), "C 不得有 parent（必须是 root/orphan commit）: " + line);
            }
            assertTrue(cat.output().contains("tree "), "C 应有 tree 行");
            assertEquals("1", gitOk(f.caseDir(), "-C", f.bare().toString(), "rev-list", "--count", c).trim(), "C 历史应仅 1 个提交（root）");
            List<String> tree = treePaths(f.bare(), c);
            log("C tree=" + tree);
            for (String must : List.of(".github/workflows/savesync-archive.yml", "savesync-archive-seq.txt", "level.dat",
                    "region/r.0.0.mca", "data/中文文件.txt", "data/part-01.txt", "data/part-10.txt")) {
                assertTrue(tree.contains(must), "C tree 应含 " + must + ": " + tree);
            }
            for (String p : tree) {
                assertFalse(p.equals(".git") || p.startsWith(".git/"), "C tree 不得含 .git 内部文件: " + p);
                assertFalse(p.contains("savesync-archive-index-"), "C tree 不得含临时 index: " + p);
            }
            assertEquals("1", gitOk(f.bare(), "show", c + ":savesync-archive-seq.txt").trim(), "C 内 seq 文件应为 seq+1=1");
            assertEquals(workflowContent().stripTrailing(), gitOk(f.bare(), "show", c + ":.github/workflows/savesync-archive.yml").stripTrailing(),
                    "C 内 workflow 文件内容应与项目 `.github/workflows/savesync-archive.yml` 一致（随重开提交保留）");
            assertEquals("archive-level-v0\n", gitOk(f.bare(), "show", c + ":level.dat").stripTrailing() + "\n", "C 应包含归档时快照内容");

            // ---- staging 分片逐片上传 + force main + 删 temp ref：用 bare update hook 日志作为独立 oracle ----
            List<String[]> pushes = readPushLog(f.pushLog());
            log("push log entries=" + pushes.size());
            for (String[] p : pushes) {
                log("  push: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8) + " " + p[2]);
            }
            List<String[]> staging = new ArrayList<>();
            List<String[]> mainPushes = new ArrayList<>();
            List<String[]> stagingDeletes = new ArrayList<>();
            for (String[] p : pushes) {
                if (p[2].equals(done.stagingRef())) {
                    if (p[1].matches("0+")) {
                        stagingDeletes.add(p);
                    } else {
                        staging.add(p);
                    }
                } else if (p[2].equals("refs/heads/main")) {
                    mainPushes.add(p);
                }
            }
            // 分片：chunk[0..n-1] 依次推进 temp ref，最后把 C 推到 temp ref（共 n+1 次）
            assertEquals(done.plannedChunks() + 1, staging.size(), "staging ref 上应有 分片数+1 次 push（每片一次 + 最后 C）");
            assertEquals("0".repeat(40), staging.get(0)[0], "第一次分片 push 的 old 应为全 0（创建 temp ref）");
            for (int i = 0; i < done.plannedChunks(); i++) {
                assertEquals(done.chunkShas().get(i), staging.get(i)[1], "第 " + (i + 1) + " 次 staging push 的 new 应等于 chunkShas[" + i + "]");
                if (i > 0) {
                    assertEquals(staging.get(i - 1)[1], staging.get(i)[0], "分片 push 应连续（old=上一片 new）");
                }
            }
            assertEquals(c, staging.get(done.plannedChunks())[1], "最后一次 staging push 的 new 应为 C（对象齐全后推 C）");
            // main force push：恰 1 次，old=初始 main，new=C（C 不是初始 HEAD 后代 → 实际是强制覆盖）
            assertEquals(1, mainPushes.size(), "应恰有 1 次 refs/heads/main 更新（force push）");
            assertEquals(f.initialSha(), mainPushes.get(0)[0], "main force push old 应为归档前 main");
            assertEquals(c, mainPushes.get(0)[1], "main force push new 应为 C");
            assertNotEquals(0, git(f.caseDir(), "-C", f.bare().toString(), "merge-base", "--is-ancestor", f.initialSha(), c).exitCode(),
                    "C 不应以旧 main 为祖先（旧历史被单提交替换，确为 force 覆盖）");
            int firstMainIdx = pushes.indexOf(mainPushes.get(0));
            int lastStagingIdx = pushes.indexOf(staging.get(staging.size() - 1));
            assertTrue(firstMainIdx > lastStagingIdx, "main 的 force push 必须发生在 staging 全部分片/C 推送完成之后");
            assertEquals(1, stagingDeletes.size(), "完成后应删除 temp ref（staging ref 删除记录）");
            assertEquals(staging.get(staging.size() - 1)[1], stagingDeletes.get(0)[0], "删除 staging ref 的 old 应为最后一次推的 C/片");
            assertTrue(stagingRefs(f).isEmpty(), "完成后不应残留任何 refs/savesync-archive/* 临时 ref: " + stagingRefs(f));

            // ---- mock API：dispatch 输入/路径；run 轮询；release 附件校验 ----
            assertEquals(1, mock.dispatches().size(), "应恰好 dispatch 一次");
            ArchiveMockGitHub.RequestRecord disp = mock.dispatches().get(0);
            assertTrue(disp.path().endsWith("/repos/Owner/Repo/actions/workflows/savesync-archive.yml/dispatches"),
                    "dispatch 路径不符: " + disp.path());
            Map<String, String> in = mock.lastDispatchInputs();
            log("dispatch inputs=" + in + " body=" + disp.body());
            assertEquals(c, in.get("target_sha"), "inputs.target_sha 应为 C");
            assertEquals("refs/savesync-archive/" + done.runId(), in.get("source_ref"), "inputs.source_ref 应为临时 staging ref");
            assertEquals("0", in.get("archive_seq"), "inputs.archive_seq 应为 seq（旧序号 0）");
            assertEquals(tag, in.get("tag_name"), "inputs.tag_name 应为最终 tag");
            assertEquals("SaveSync", in.get("requester"), "inputs.requester 应为原始 git user.name（SaveSync）");
            assertEquals("2", in.get("part_mib"), "inputs.part_mib 应为 worker --part-mib（2）");
            assertEquals(done.runId(), in.get("run_id"), "inputs.run_id 应为 runId");
            assertTrue(disp.body().replace(" ", "").contains("\"ref\":\"main\""), "dispatch body ref 应为 main: " + disp.body());
            assertTrue(disp.hasAuth(), "dispatch 应带 Authorization 头（token 由 token-file 读取，仅进 env/header）");
            assertEquals(1, mock.runs().size(), "应创建 1 个 run");
            ArchiveMockGitHub.Run run = mock.runs().get(0);
            assertEquals("SaveSync Archive " + tag, run.title, "run display_title 应为 'SaveSync Archive <tag>'");
            assertEquals(c, run.headSha, "run head_sha 应为 C");
            assertTrue(run.polls >= 2, "worker 应轮询 run 状态直至完成（polls=" + run.polls + "）");
            Map<String, Object> rel = mock.release(tag);
            assertNotNull(rel, "mock 应已为该 tag 创建 release");
            assertEquals(Boolean.FALSE, rel.get("draft"), "release 应 published（draft=false）");
            assertEquals(c, rel.get("target_commitish"), "release target_commitish 应为 C");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> assets = (List<Map<String, Object>>) rel.get("assets");
            List<String> names = assets.stream().map(a -> String.valueOf(a.get("name"))).toList();
            log("release assets=" + names);
            assertTrue(names.contains("0-part-001.zip") && names.contains("0-part-002.zip"), "release 应含 <seq>-part-001/002.zip: " + names);
            assertTrue(names.contains("0-SHA256SUMS.txt"), "release 应含 <seq>-SHA256SUMS.txt: " + names);
            assertTrue(mock.requests("GET", "/releases/tags/" + tag).size() >= 1, "worker 应查询 release by tag");
            assertTrue(mock.requests("GET", "/actions/runs/").size() >= 2, "worker 应轮询 run 详情");

            // ---- 本地最终状态：HEAD=C、单提交 root、seq 文件=1、clean；旧历史不在 main ----
            assertEquals(c, head(f.saveDir()), "本地 HEAD 应 reset 为 C");
            assertEquals(c, remoteHead(f.bare(), "main"), "远端 main 应为 C");
            assertEquals("1", gitOk(f.saveDir(), "rev-list", "--count", "HEAD").trim(), "本地历史应只剩单提交 C（root）");
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 文件应更新为 seq+1=1");
            assertEquals(1, remoteSeq(f, "main"), "远端 main 内 seq 文件也应为 1");
            assertClean(f.saveDir());
            assertEquals("archive-level-v0\n", readText(f.saveDir().resolve("level.dat")), "归档后工作区内容应=C 的快照（与归档前工作区内容一致）");
            assertEquals("中文内容 archive\n", readText(f.saveDir().resolve("data/中文文件.txt")));
            assertEquals(1, git(f.caseDir(), "-C", f.saveDir().toString(), "merge-base", "--is-ancestor", f.initialSha(), c).exitCode(),
                    "旧 HEAD 不应再是 C 的祖先（旧历史不在新 main）");
            assertTrue(Files.exists(f.saveDir().resolve(".github/workflows/savesync-archive.yml")), "重开后 workflow 文件仍保留在树/工作区");

            // ---- 无残留/无 token 泄漏 ----
            assertTrue(stagingRefs(f).isEmpty(), "无 staging ref 残留");
            assertTrue(statusEntries(f.saveDir()).isEmpty(), "工作区应 clean: " + statusEntries(f.saveDir()));
            assertNoTokenLeak(f, mock, true);
            assertFalse(wp.commandLine().contains(TOKEN_CANARY), "worker argv 不得含 token");
            String stateRaw = readStateRaw(f);
            log("op state JSON (tail)=" + stateRaw.substring(Math.max(0, stateRaw.length() - 900)));
            assertTrue(stateRaw.contains("\"phase\": \"COMPLETED\"") || stateRaw.contains("\"phase\":\"COMPLETED\""), "op.json 应记录 COMPLETED");
            assertTrue(stateRaw.contains("\"targetSha\""), "op.json 应记录 targetSha");
            assertTrue(stateRaw.contains("\"chunkShas\""), "op.json 应记录 chunkShas");
            assertTrue(stateRaw.contains("\"runId\""), "op.json 应记录 runId");
            assertTrue(stateRaw.contains("\"releaseId\"") || stateRaw.contains("\"releaseUrl\""), "op.json 应记录 release 信息");
            assertFalse(Files.exists(f.gameDir().resolve("savesync-archive-tmp")) && listCount(f.gameDir().resolve("savesync-archive-tmp")) > 0,
                    "ARCHIVE 后不应残留 tmp 目录内容");
            // 日志阶段标记 + tray 回退
            for (String marker : List.of("ARCHIVE_PREPARE", "C 构造完成", "UPLOAD_CHUNK", "UPLOAD_FINAL", "RELEASE_READY", "FORCE_PUSH", "COMPLETED", "traySupported=false")) {
                assertTrue(logText.contains(marker), "worker 日志应含标记 " + marker + ":\n" + logText);
            }
            log("A-01 PASS: C root=" + c.substring(0, 8) + " tag=" + tag + " stagedChunks=" + done.plannedChunks()
                    + " stagingPushes=" + staging.size() + " mainForcePush=" + mainPushes.get(0)[0].substring(0, 8) + "->C; local HEAD=C seq=1 clean; release assets=" + names);
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // B-01: workflow run failure → FAILED、清理、main 不动；重试成功
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-01 Release 失败（run conclusion=failure）：FAILED、通知回退、staging 清理、main/本地 HEAD/seq 不变、不进 FORCE_PUSHING、不泄漏 token；重试新请求成功（seq 仍 0，main 恰 1 次 force）")
    void b01_runFailure_noMainChange_thenRetrySucceeds() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("b01-run-failure", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "failure";
            mock.behavior().createReleaseOnSuccess = false;

            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            WorkerProc wp = startWorker(f, mock);
            int exit = awaitExit(wp.process(), 120);
            String logText = readLog(f);
            ArchiveOp failed = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("worker exit=" + exit + " op=" + failed + " reason=" + (failed == null ? null : failed.failureReason()));
            log("worker log:\n" + logText);
            assertEquals(0, exit, "op 失败但 worker 正常处理完队列应 exit 0（失败体现在 op.phase=FAILED）");
            assertNotNull(failed);
            assertEquals("FAILED", failed.phase(), "run failure → op FAILED");
            assertTrue(failed.failed());
            assertFalse(failed.completed());
            assertFalse(failed.active());
            assertNotNull(failed.failureReason(), "FAILED 应记录 failureReason");
            assertTrue(failed.failureReason().contains("workflow") || failed.failureReason().contains("conclusion")
                            || failed.failureReason().contains("失败") || failed.failureReason().contains("failure"),
                    "failureReason 应说明 workflow run 失败: " + failed.failureReason());
            assertTrue(logText.contains("FAILED"), "日志应记录 FAILED");
            assertTrue(logText.contains("traySupported=false"), "tray=false 应记录回退（traySupported=false）");
            assertFalse(logText.contains(TOKEN_CANARY), "日志不得泄漏 token");

            // 无远端副作用：main 仍旧、无 release、无 staging ref、无 main push；本地 HEAD/seq/工作区不变
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "run 失败不得改 main");
            assertEquals(0, remoteSeq(f, "main"), "远端 seq 文件不变（0）");
            assertTrue(stagingRefs(f).isEmpty(), "失败后应清理 staging 临时 ref: " + stagingRefs(f));
            assertTrue(mock.releases().isEmpty(), "run 失败不应存在 release");
            List<String[]> pushes = readPushLog(f.pushLog());
            log("push log entries=" + pushes.size() + " -> " + pushes.stream().map(p -> p[0].substring(0, 6) + "->" + p[1].substring(0, 6) + "@" + p[2]).toList());
            assertTrue(pushes.stream().noneMatch(p -> p[2].equals("refs/heads/main")), "失败流程绝不得 push main");
            // staging 被清理（delete 记录 new=0）或至少最终 ls-remote 无 staging ref
            assertEquals(0, git(f.caseDir(), "-C", f.bare().toString(), "merge-base", "--is-ancestor", f.initialSha(), remoteHead(f.bare(), "main")).exitCode());
            assertEquals(f.initialSha(), head(f.saveDir()), "本地 HEAD 不得变");
            assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 文件不得变（仍 0）");
            assertEquals("archive-level-v0\n", readText(f.saveDir().resolve("level.dat")), "本地工作区内容不变");
            assertClean(f.saveDir());
            assertEquals(1, Integer.parseInt(gitOk(f.saveDir(), "rev-list", "--count", "HEAD").trim()), "本地旧历史保持 1 提交（seed 未变，不得新增提交）");
            assertEquals(1, mock.dispatches().size(), "应已 dispatch 一次（失败发生在 run 阶段）");
            assertEquals(1, mock.runs().size());
            assertEquals("failure", mock.runs().get(0).conclusion);
            assertNoTokenLeak(f, mock, true);

            // ---- 重试：新请求（同存档，旧 op 已 FAILED；seq 仍 0）→ 成功 ----
            mock.behavior().conclusion = "success";
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().createReleaseOnSuccess = true;
            ArchiveOp retryQueued = ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            log("retry queued: " + retryQueued + " seq=" + retryQueued.seq() + " runId=" + retryQueued.runId());
            assertEquals("QUEUED", retryQueued.phase());
            assertEquals(0, retryQueued.seq(), "失败不改变本地 seq；重试仍以 seq=0 归档");
            assertNotEquals(failed.runId(), retryQueued.runId(), "重试应为新 runId");
            WorkerProc wp2 = startWorker(f, mock);
            int exit2 = awaitExit(wp2.process(), 120);
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("retry worker exit=" + exit2 + " op=" + done);
            assertEquals(0, exit2);
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase(), "重试应成功 COMPLETED；reason=" + done.failureReason());
            String c2 = done.targetSha();
            assertEquals(c2, remoteHead(f.bare(), "main"), "重试成功后 main=C2");
            assertEquals(c2, head(f.saveDir()), "本地 HEAD=C2");
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "seq 文件=1");
            assertEquals(1, remoteSeq(f, "main"));
            assertTrue(done.tagName().startsWith("0-" + c2 + "-"), "重试 tag 使用 seq=0 与新 C: " + done.tagName());
            List<String[]> pushes2 = readPushLog(f.pushLog());
            long mainPushCount = pushes2.stream().filter(p -> p[2].equals("refs/heads/main")).count();
            assertEquals(1, mainPushCount, "整个失败+重试过程中 main 只应有 1 次更新（失败流程零 main push）");
            assertEquals(2, mock.dispatches().size(), "重试应重新 dispatch 一次（失败的 run/tag 不同）");
            assertTrue(stagingRefs(f).isEmpty(), "重试完成后无 staging ref 残留");
            assertClean(f.saveDir());
            assertTrue(mock.release(done.tagName()) != null, "重试成功后 release 存在");
            assertNoTokenLeak(f, mock, true);
            log("B-01 PASS: run failure -> FAILED, main/HEAD/seq unchanged, staging cleaned, tray fallback logged; retry -> COMPLETED C2="
                    + c2.substring(0, 8) + " main push count=1");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // B-02: run success 但无 release / 缺附件 → FAILED、不进 FORCE_PUSHING
    // ------------------------------------------------------------------

    @Test
    @DisplayName("B-02 run 成功但 release 不存在 → 宽限重试后 FAILED、清理 staging、main 不动；release 缺分片附件 → FAILED；release 缺 SHA256SUMS → FAILED；均不 force push")
    void b02_releaseMissingOrIncomplete_failsWithoutForcePush() throws Exception {
        requireTestRoot();
        // 子场景 1：run success 但无 release（宽限 3 次后 FAILED）
        runReleaseProblemCase("b02-no-release", b -> b.createReleaseOnSuccess = false,
                new String[]{"release", "不存在", "未就绪"});
        // 子场景 2：release 只有 SHA256SUMS，缺 part（omit 唯一分片）
        runReleaseProblemCase("b02-missing-part", b -> {
            b.partCount = 1;
            b.omitPartIndex = 1;
            b.sumsFile = true;
        }, new String[]{"release", "缺少", "分片", "part"});
        // 子场景 3：release 只有 parts，缺 SHA256SUMS
        runReleaseProblemCase("b02-missing-sums", b -> {
            b.partCount = 1;
            b.omitPartIndex = 0;
            b.sumsFile = false;
        }, new String[]{"release", "缺少", "校验和", "SHA256SUMS"});
        log("B-02 PASS: success-without-release / missing-part / missing-SUMS all -> FAILED, no FORCE_PUSHING, main unchanged");
    }

    private void runReleaseProblemCase(String name, java.util.function.Consumer<ArchiveMockGitHub.Behavior> config, String[] reasonHints) throws Exception {
        Fixture f = createFixture(name, 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            mock.behavior().partCount = 2;
            mock.behavior().sumsFile = true;
            config.accept(mock.behavior());
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            WorkerProc wp = startWorker(f, mock);
            int exit = awaitExit(wp.process(), 120);
            String logText = readLog(f);
            ArchiveOp op = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("[" + name + "] exit=" + exit + " op=" + op + " reason=" + (op == null ? null : op.failureReason()));
            assertEquals(0, exit, "[" + name + "] worker 应正常退出 0");
            assertNotNull(op);
            assertEquals("FAILED", op.phase(), "[" + name + "] release 不可用 → FAILED；reason=" + op.failureReason());
            assertNotNull(op.failureReason());
            boolean hint = false;
            for (String h : reasonHints) {
                if (op.failureReason().contains(h)) {
                    hint = true;
                    break;
                }
            }
            assertTrue(hint, "[" + name + "] failureReason 应包含 " + List.of(reasonHints) + " 之一: " + op.failureReason());
            assertTrue(logText.contains("FAILED"), "[" + name + "] 日志应记录 FAILED");
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "[" + name + "] 不得改 main");
            assertEquals(f.initialSha(), head(f.saveDir()), "[" + name + "] 不得 reset 本地 HEAD");
            assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "[" + name + "] 本地 seq 不变");
            assertTrue(stagingRefs(f).isEmpty(), "[" + name + "] staging ref 应清理: " + stagingRefs(f));
            assertTrue(readPushLog(f.pushLog()).stream().noneMatch(p -> p[2].equals("refs/heads/main")), "[" + name + "] 不得 push main");
            assertFalse(logText.contains("FORCE_PUSH"), "[" + name + "] 不得进入 FORCE_PUSHING");
            // 失败清理：不应残留该失败尝试的 release
            assertTrue(mock.releases().isEmpty(), "[" + name + "] 失败后不应残留 release（workflow 清理/mock 未建）: " + mock.releases().keySet());
            assertClean(f.saveDir());
            assertNoTokenLeak(f, mock, true);
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // C-01: 分片上传中断（worker 被杀）→ 重启续跑：跳过远端已有片、不重复推送、dispatch 仅一次
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-01 worker 在分片上传中（第 2 片慢 hook）被强杀 → state 保留 active 与已推片；重启后 ls-remote 跳过远端已有片、只补缺片、最终 COMPLETED；每片 commit 仅一次 push、dispatch/run/release 各 1 次、main 一次 force")
    void c01_killedDuringChunkUpload_resumeSkipsPushedChunks() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("c01-kill-chunks", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            mock.behavior().partCount = 2;
            mock.behavior().sumsFile = true;

            // bare pre-receive 计数器 hook：第 2 次 push（= 第 2 片）先 sleep 8s 再放行，制造“第 1 片已成功、第 2 片在途”的窗口。
            Path counter = f.caseDir().resolve("pre-count.txt");
            Path preHook = f.bare().resolve("hooks/pre-receive");
            String script = "#!/bin/sh\n"
                    + "D='" + msysPath(f.caseDir()) + "'\n"
                    + "n=0\n"
                    + "if [ -f \"$D/pre-count.txt\" ]; then n=$(cat \"$D/pre-count.txt\"); fi\n"
                    + "n=$((n+1))\n"
                    + "echo \"$n\" > \"$D/pre-count.txt\"\n"
                    + "if [ \"$n\" -eq 2 ]; then sleep 8; fi\n"
                    + "exit 0\n";
            writeText(preHook, script);
            makeExecutable(preHook);

            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            WorkerProc wp = startWorker(f, mock);
            // 等 worker 完成第 1 片并进入第 2 片慢 hook（pre-count>=2）后强杀 worker（模拟崩溃/被杀）
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            ArchiveOp mid = null;
            while (System.nanoTime() < deadline) {
                mid = ArchiveStore.read(f.gameDir(), f.saveDir());
                String cnt = readTextQuiet(counter).trim();
                boolean hookSecond = "2".equals(cnt) || (!cnt.isEmpty() && Integer.parseInt(cnt) >= 2);
                if (hookSecond && mid != null && mid.chunksPushed() >= 1) {
                    break;
                }
                if (!wp.process().isAlive()) {
                    break;
                }
                Thread.sleep(20L);
            }
            assertNotNull(mid);
            log("before kill: phase=" + mid.phase() + " chunksPushed=" + mid.chunksPushed() + " planned=" + mid.plannedChunks()
                    + " preCount=" + readTextQuiet(counter).trim() + " workerAlive=" + wp.process().isAlive());
            assertTrue(wp.process().isAlive(), "worker 应仍在运行（第 2 片慢 hook 窗口内）");
            assertEquals("UPLOADING_CHUNKS", mid.phase(), "被杀时应在 UPLOADING_CHUNKS 阶段");
            assertTrue(mid.chunksPushed() >= 1 && mid.chunksPushed() < mid.plannedChunks(), "被杀时应已有 ≥1 片成功且未全部完成（chunksPushed=" + mid.chunksPushed() + "）");
            assertTrue(mid.active(), "中断后 state 应保持 active（可续跑）");
            assertNull(mid.failureReason(), "被强杀不应写 failureReason（非失败结论）");
            assertEquals(0, mock.dispatches().size(), "被杀时尚未 dispatch");
            // 强杀 worker（模拟崩溃/任务被杀）
            wp.process().destroyForcibly();
            assertTrue(wp.process().waitFor(10, TimeUnit.SECONDS), "worker 应被终止");
            Thread.sleep(10_000L); // 等 orphan git push（若有）完成第 2 片（hook sleep 8s + 余量）
            clearFile(preHook);
            Files.deleteIfExists(preHook);

            ArchiveOp afterKill = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("after kill+wait: phase=" + afterKill.phase() + " chunksPushed=" + afterKill.chunksPushed() + " chunkShas=" + afterKill.chunkShas()
                    + " stagingRefs=" + stagingRefs(f));
            assertTrue(afterKill.active(), "强杀后 op 仍应 active");
            assertEquals("UPLOADING_CHUNKS", afterKill.phase());
            assertTrue(afterKill.chunksPushed() >= 1, "已推送分片持久化在 state");
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "中断期间 main 不得变化");
            assertTrue(Files.exists(preHook) == false);

            // 重启 worker（新进程）→ 应 ls-remote 识别远端已有片并跳过，只补缺片/最终 C；后续正常完成
            WorkerProc wp2 = startWorker(f, mock);
            int exit2 = awaitExit(wp2.process(), 150);
            String log2 = readLog(f); // HelperLog 追加写；含两次运行
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("resume worker exit=" + exit2 + " op=" + done);
            log("worker log (resume part):\n" + (log2.length() > 9000 ? log2.substring(log2.length() - 9000) : log2));
            assertEquals(0, exit2, "续跑 worker 应 exit 0");
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase(), "续跑最终应 COMPLETED；reason=" + done.failureReason());
            String c = done.targetSha();
            assertTrue(done.plannedChunks() >= 3);
            assertEquals(done.plannedChunks(), done.chunksPushed());
            assertEquals(done.plannedChunks(), done.chunkShas().size());
            assertEquals(c, head(f.saveDir()), "本地 HEAD=C");
            assertEquals(c, remoteHead(f.bare(), "main"), "远端 main=C");
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertEquals(1, remoteSeq(f, "main"));
            assertClean(f.saveDir());
            assertTrue(stagingRefs(f).isEmpty(), "完成后无 staging ref 残留");
            // 日志：续跑跳过远端已有分片（关键证据）
            assertTrue(log2.contains("远端 staging 已有分片") || log2.contains("跳过分片") || log2.contains("已有分片"),
                    "续跑日志应记录 ls-remote 发现远端已有分片并跳过:\n" + log2);
            // 每片 commit 只被推送一次：staging ref push 的 new 序列 = chunkShas[0..n-1] 后接 C（顺序一致、无重复）
            List<String[]> pushes = readPushLog(f.pushLog());
            List<String[]> staging = new ArrayList<>();
            List<String[]> mainPushes = new ArrayList<>();
            for (String[] p : pushes) {
                if (p[2].equals(done.stagingRef()) && !p[1].matches("0+")) {
                    staging.add(p);
                }
                if (p[2].equals("refs/heads/main")) {
                    mainPushes.add(p);
                }
            }
            log("staging pushes=" + staging.stream().map(p -> p[0].substring(0, 6) + "->" + p[1].substring(0, 6)).toList() + " mainPushes=" + mainPushes.size());
            assertEquals(done.plannedChunks() + 1, staging.size(), "staging ref 应恰有 分片数+1 次推进（每片一次 + C）");
            for (int i = 0; i < done.plannedChunks(); i++) {
                assertEquals(done.chunkShas().get(i), staging.get(i)[1], "第 " + (i + 1) + " 片 new 应为 chunkShas[" + i + "]（不重复/不乱序）");
            }
            assertEquals(c, staging.get(done.plannedChunks())[1], "最后一次 staging push 的 new 应为 C");
            assertEquals(1, mainPushes.size(), "main 只应 force push 一次: " + mainPushes.size());
            assertEquals(f.initialSha(), mainPushes.get(0)[0]);
            assertEquals(c, mainPushes.get(0)[1]);
            // 只 dispatch 一次、只一个 run/release
            assertEquals(1, mock.dispatches().size(), "分片续跑后 dispatch 应只有 1 次（被杀时未 dispatch，续跑 dispatch 1 次）");
            assertEquals(1, mock.runs().size());
            assertNotNull(mock.release(done.tagName()), "release 应存在");
            assertNoTokenLeak(f, mock, true);
            log("C-01 PASS: killed at chunk " + mid.chunksPushed() + "/" + mid.plannedChunks() + "; resumed, skipped remote chunks, "
                    + "plannedChunks=" + done.plannedChunks() + " stagingPushes=" + staging.size() + " dispatch=1 mainPush=1");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // C-02: 超时软失败（WAITING_RELEASE）→ state 保留 → 重启复用同名 run 不重复 dispatch → 完成
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-02 WAITING_RELEASE 步骤超时（mock run 永不完成 + --timeout-seconds 2）：worker 软失败 exit 0、state 保持 active（WAITING_RELEASE、dispatchSent、githubRunId）、无 FAILED/无清理；恢复后重启：复用同名 run 不重复 dispatch（dispatch 仍 1 次）→ COMPLETED")
    void c02_waitingReleaseTimeout_resumeReusesRun_noDuplicateDispatch() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("c02-timeout-resume", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 5;
            mock.behavior().conclusion = ""; // 永不完成
            mock.behavior().createReleaseOnSuccess = true;
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");

            WorkerProc wp1 = startWorker(f, mock, "--timeout-seconds", "2", "--poll-ms", "80");
            long t0 = System.nanoTime();
            int exit1 = awaitExit(wp1.process(), 40);
            long elapsed1 = (System.nanoTime() - t0) / 1_000_000L;
            String log1 = readLog(f);
            ArchiveOp mid = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("timeout run: exit=" + exit1 + " elapsedMs=" + elapsed1 + " op=" + mid + " phase=" + (mid == null ? null : mid.phase())
                    + " dispatchSent=" + (mid != null && mid.dispatchSent()) + " githubRunId=" + (mid != null ? mid.githubRunId() : -1)
                    + " runPolls=" + (mock.runs().isEmpty() ? 0 : mock.runs().get(0).polls));
            assertEquals(0, exit1, "步骤超时为软失败：worker 应 exit 0（保存 state 可续）");
            assertNotNull(mid);
            assertTrue(mid.active(), "超时后 op 必须保持 active（不得 FAILED/CANCELLED）");
            assertFalse(mid.failed(), "超时不得写 FAILED");
            assertNull(mid.failureReason(), "软超时不应写 failureReason: " + mid.failureReason());
            assertTrue(List.of("DISPATCHED", "WAITING_RELEASE").contains(mid.phase()), "超时时 phase 应为 DISPATCHED/WAITING_RELEASE，实际 " + mid.phase());
            assertTrue(mid.dispatchSent(), "state 应记录 dispatchSent");
            assertTrue(mid.githubRunId() > 0, "state 应记录 githubRunId");
            assertEquals(1, mock.dispatches().size(), "应已 dispatch 一次");
            assertEquals(1, mock.runs().size());
            assertTrue(mid.stagingFinalPushed(), "C 应已推 staging ref");
            assertEquals(mid.targetSha(), stagingRefs(f).get(mid.stagingRef()), "staging ref 应指向 C");
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "超时期间不得改 main");
            assertEquals(f.initialSha(), head(f.saveDir()), "超时期间本地 HEAD 不变");
            assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 不变");
            assertTrue(log1.contains("TIMEOUT") || log1.contains("超时"), "日志应记录步骤超时: " + log1.substring(Math.max(0, log1.length() - 1500)));
            assertTrue(log1.contains("traySupported=false"), "tray=false 回退");
            assertFalse(log1.contains(TOKEN_CANARY), "日志不得泄漏 token");

            // ---- 恢复：mock run 完成成功 → 重启 worker（正常超时）→ 复用已有 run，不重复 dispatch ----
            mock.behavior().conclusion = "success";
            mock.behavior().pollsBeforeTerminal = 1;
            WorkerProc wp2 = startWorker(f, mock);
            int exit2 = awaitExit(wp2.process(), 120);
            String log2 = readLog(f);
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("resume run: exit=" + exit2 + " op=" + done);
            log("resume log tail:\n" + log2.substring(Math.max(0, log2.length() - 6000)));
            assertEquals(0, exit2);
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase(), "恢复后应 COMPLETED；reason=" + done.failureReason());
            String c = done.targetSha();
            assertEquals(c, remoteHead(f.bare(), "main"), "远端 main=C");
            assertEquals(c, head(f.saveDir()), "本地 HEAD=C");
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertClean(f.saveDir());
            assertTrue(stagingRefs(f).isEmpty(), "完成后 staging ref 清理");
            // 关键：复用 run → dispatch 仍只有 1 次、run 仍只有 1 个
            assertEquals(1, mock.dispatches().size(), "resume 应复用同名 run，不得重复 dispatch（dispatch 仍 1 次）");
            assertEquals(1, mock.runs().size(), "仍只有 1 个 run");
            assertEquals(1, mock.runs().get(0).id, mock.runs().get(0).id);
            assertEquals(done.githubRunId(), mock.runs().get(0).id, "op.githubRunId 应沿用首次 run id");
            assertTrue(done.dispatchAttempts() <= 1, "复用 run 不应增加 dispatchAttempts（实际 " + done.dispatchAttempts() + "）");
            assertNotNull(mock.release(done.tagName()), "release 应存在");
            assertEquals(1, readPushLog(f.pushLog()).stream().filter(p -> p[2].equals("refs/heads/main")).count(), "main 恰一次 force push");
            assertNoTokenLeak(f, mock, true);
            log("C-02 PASS: soft timeout at phase " + mid.phase() + " (exit 0, state kept, run id=" + mid.githubRunId()
                    + "); resume reused run (dispatch count=1), completed C=" + c.substring(0, 8));
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // C-03: force push 前远端 main 已是 C → 跳过 force push（幂等）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("C-03 FORCE_PUSHING 阶段恢复且远端 main 已是 C：跳过 force push（无新增 main push/无重复 dispatch），仅 reset/校验/清理 → COMPLETED")
    void c03_resumeAtForcePushing_skipsPushWhenRemoteAlreadyC() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("c03-force-skip", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            WorkerProc wp = startWorker(f, mock);
            assertEquals(0, awaitExit(wp.process(), 120));
            ArchiveOp done = ArchiveStore.read(f.gameDir(), f.saveDir());
            assertNotNull(done);
            assertEquals("COMPLETED", done.phase());
            String c = done.targetSha();
            assertEquals(c, remoteHead(f.bare(), "main"));
            assertEquals(1, mock.dispatches().size());

            // 构造“已到 FORCE_PUSHING 但进程在 reset/清理前崩溃”的 state：远端 main 已是 C、本地仍为 C/CLEAN（reset 已完成一半）
            ArchiveOp inFlight = done.with("phase", ArchiveOp.PHASE_FORCE_PUSHING).with("failureReason", null)
                    .with("message", "模拟 force push 前崩溃恢复");
            ArchiveStore.write(f.gameDir(), inFlight);
            clearFile(f.pushLog()); // 只观测恢复 worker 的 push
            WorkerProc wp2 = startWorker(f, mock);
            int exit2 = awaitExit(wp2.process(), 90);
            String log2 = readLog(f);
            ArchiveOp after = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("resume@FORCE_PUSHING exit=" + exit2 + " op=" + after + "\nlog tail:\n" + log2.substring(Math.max(0, log2.length() - 4000)));
            assertEquals(0, exit2);
            assertNotNull(after);
            assertEquals("COMPLETED", after.phase(), "远端已=C 时应跳过 force push 并完成（幂等）");
            assertEquals(c, after.targetSha());
            assertEquals(c, remoteHead(f.bare(), "main"));
            assertEquals(c, head(f.saveDir()));
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertClean(f.saveDir());
            List<String[]> pushes = readPushLog(f.pushLog());
            log("pushes during force-skip resume=" + pushes.stream().map(p -> p[0].substring(0, 6) + "->" + p[1].substring(0, 6) + "@" + p[2]).toList());
            assertTrue(pushes.stream().noneMatch(p -> p[2].equals("refs/heads/main")), "远端 main 已==C → 恢复 worker 不得再 push main");
            // 注：staging ref 已不存在时，worker 的 best-effort `git push origin --delete <stagingRef>` 会产生“无操作”update hook 记录（old=0,new=0）；允许该空删除记录，但不得有实际 staging push（new!=0）。
            assertTrue(pushes.stream().noneMatch(p -> p[2].equals(after.stagingRef()) && !p[1].matches("0+")),
                    "staging 已清理 → 不应再有实际 staging push: " + pushes.stream().map(p -> p[0].substring(0, 6) + "->" + p[1].substring(0, 6) + "@" + p[2]).toList());
            assertTrue(log2.contains("跳过") || log2.contains("已 == C") || log2.contains("幂等"), "日志应记录跳过 force push:\n" + log2.substring(Math.max(0, log2.length() - 3000)));
            assertEquals(1, mock.dispatches().size(), "恢复不得重复 dispatch");
            assertEquals(1, mock.runs().size(), "恢复不得新建 run");
            assertTrue(stagingRefs(f).isEmpty());
            log("C-03 PASS: resume at FORCE_PUSHING with remote main==C -> skipped force push (0 main pushes), finalize COMPLETED");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // D-01: 本地落后 / 分叉 → FAILED、无远端副作用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("D-01 安全前置：本地落后（remote 前进）与本地分叉（local/remote 各有新提交）→ FAILED“落后/分叉，请先同步”，无 dispatch/staging/main 改动、本地 HEAD/seq 不变")
    void d01_localBehindOrDiverged_failsWithoutRemoteSideEffects() throws Exception {
        requireTestRoot();
        // ---- 子场景 1：本地落后（remote 有 A，local 仍旧）----
        {
            Fixture f = createFixture("d01-behind", 0, null);
            try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
                // 另一设备 clone → 提交 A → push main
                Path other = f.caseDir().resolve("other-device");
                cloneRepo(f.bare(), other);
                gitOk(other, "config", "user.name", "Other");
                gitOk(other, "config", "user.email", "other@localhost");
                writeText(other.resolve("other-new.txt"), "remote ahead\n");
                String remoteA = commitAll(other, "other: remote ahead");
                pushBranch(other, f.bare(), "main");
                assertEquals(remoteA, remoteHead(f.bare(), "main"));
                clearFile(f.pushLog()); // 只观测 worker 的 push（排除 other-device 的 fixture push）
                ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
                WorkerProc wp = startWorker(f, mock);
                int exit = awaitExit(wp.process(), 90);
                String logText = readLog(f);
                ArchiveOp op = ArchiveStore.read(f.gameDir(), f.saveDir());
                log("[behind] exit=" + exit + " op=" + op + " reason=" + (op == null ? null : op.failureReason()));
                assertEquals(0, exit);
                assertNotNull(op);
                assertEquals("FAILED", op.phase(), "本地落后 → FAILED");
                assertNotNull(op.failureReason());
                assertTrue(op.failureReason().contains("落后") || op.failureReason().contains("分叉"),
                        "failureReason 应提示本地落后/分叉: " + op.failureReason());
                assertEquals(remoteA, remoteHead(f.bare(), "main"), "失败不得改远端 main（仍为 A）");
                assertEquals(f.initialSha(), head(f.saveDir()), "本地 HEAD 不变");
                assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 不变");
                assertTrue(stagingRefs(f).isEmpty(), "不得留下 staging ref");
                assertEquals(0, mock.dispatches().size(), "预检失败不得 dispatch");
                assertTrue(mock.requests().isEmpty(), "预检失败不应调用任何 GitHub API");
                assertEquals(0, readPushLog(f.pushLog()).size(), "预检失败不得 push 任何 ref");
                assertClean(f.saveDir());
                assertFalse(logText.contains(TOKEN_CANARY));
            } finally {
                cleanup(f);
            }
        }
        // ---- 子场景 2：分叉（remote R、local L 均自 base 新增）----
        {
            Fixture f = createFixture("d01-diverged", 0, null);
            try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
                Path other = f.caseDir().resolve("other-device");
                cloneRepo(f.bare(), other);
                gitOk(other, "config", "user.name", "Other");
                gitOk(other, "config", "user.email", "other@localhost");
                writeText(other.resolve("remote-only.txt"), "remote side\n");
                String remoteR = commitAll(other, "other: remote commit");
                pushBranch(other, f.bare(), "main");
                writeText(f.saveDir().resolve("local-only.txt"), "local side\n");
                String localL = commitAll(f.saveDir(), "local: local commit");
                assertNotEquals(remoteR, localL);
                clearFile(f.pushLog()); // 只观测 worker 的 push（排除 other-device 的 fixture push）
                ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
                WorkerProc wp = startWorker(f, mock);
                int exit = awaitExit(wp.process(), 90);
                String logText = readLog(f);
                ArchiveOp op = ArchiveStore.read(f.gameDir(), f.saveDir());
                log("[diverged] exit=" + exit + " op=" + op + " reason=" + (op == null ? null : op.failureReason()));
                assertEquals(0, exit);
                assertNotNull(op);
                assertEquals("FAILED", op.phase(), "分叉 → FAILED");
                assertNotNull(op.failureReason());
                assertTrue(op.failureReason().contains("落后") || op.failureReason().contains("分叉"),
                        "failureReason 应提示落后/分叉: " + op.failureReason());
                assertEquals(remoteR, remoteHead(f.bare(), "main"), "不得改远端 main（仍为 R）");
                assertEquals(localL, head(f.saveDir()), "本地 HEAD 不变（仍为 L）");
                assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "本地 seq 不变");
                assertTrue(stagingRefs(f).isEmpty());
                assertEquals(0, mock.dispatches().size());
                assertEquals(0, readPushLog(f.pushLog()).size(), "分叉失败不得 push");
                assertClean(f.saveDir());
                assertFalse(logText.contains(TOKEN_CANARY));
            } finally {
                cleanup(f);
            }
        }
        log("D-01 PASS: local behind -> FAILED; local diverged -> FAILED; zero remote/API/push side effects, local HEAD/seq intact");
    }

    // ------------------------------------------------------------------
    // D-02: dirty → FAILED，不 stash/不提交，保留本地改动
    // ------------------------------------------------------------------

    @Test
    @DisplayName("D-02 安全前置：工作区 dirty（已跟踪修改+未跟踪文件）→ FAILED“工作区不干净”，不自动 stash/提交，本地改动原样保留；无 dispatch/staging/push/main 改动")
    void d02_dirtyWorktree_failsAndPreservesLocalChanges() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("d02-dirty", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            writeText(f.saveDir().resolve("level.dat"), "archive-level-v0\nDIRTY-LOCAL-EDIT\n");
            writeText(f.saveDir().resolve("dirty-untracked.txt"), "untracked local file\n");
            List<String> beforeStatus = statusEntries(f.saveDir());
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            WorkerProc wp = startWorker(f, mock);
            int exit = awaitExit(wp.process(), 90);
            String logText = readLog(f);
            ArchiveOp op = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("dirty exit=" + exit + " op=" + op + " reason=" + (op == null ? null : op.failureReason()));
            assertEquals(0, exit);
            assertNotNull(op);
            assertEquals("FAILED", op.phase(), "dirty → FAILED");
            assertNotNull(op.failureReason());
            assertTrue(op.failureReason().contains("不干净") || op.failureReason().contains("未提交") || op.failureReason().contains("clean")
                            || op.failureReason().contains("工作区"),
                    "failureReason 应说明工作区不干净: " + op.failureReason());
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "不得改远端 main");
            assertEquals(f.initialSha(), head(f.saveDir()), "不得提交本地改动（HEAD 不变）");
            assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertEquals("archive-level-v0\nDIRTY-LOCAL-EDIT\n", readText(f.saveDir().resolve("level.dat")), "本地修改必须原样保留（不得被 reset/覆盖）");
            assertEquals("untracked local file\n", readText(f.saveDir().resolve("dirty-untracked.txt")), "未跟踪文件必须保留");
            assertEquals(beforeStatus, statusEntries(f.saveDir()), "dirty 状态应完全保持（不得 stash/commit/clean）");
            assertTrue(stashList(f.saveDir()).isEmpty(), "不得自动 stash");
            assertTrue(stagingRefs(f).isEmpty(), "不得留下 staging ref");
            assertEquals(0, mock.dispatches().size(), "不得 dispatch");
            assertEquals(0, readPushLog(f.pushLog()).size(), "不得 push");
            assertFalse(logText.contains(TOKEN_CANARY));
            log("D-02 PASS: dirty -> FAILED, no stash/commit, local edits & untracked preserved, zero remote side effects");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // D-03: 入队拒绝：active helper / 未完成 journal / 重复 active archive op
    // ------------------------------------------------------------------

    @Test
    @DisplayName("D-03 入队本地拒绝：活跃 helper、未完成 push journal、已有未完成 archive op → enqueueArchive 抛 ArchiveException（中文原因），不产生新 op/不写 state")
    void d03_enqueueRejectedWhenActiveHelperJournalOrOp() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("d03-enqueue-guards", 0, null);
        try {
            String key = HelperIpc.repoKey(f.saveDir());
            long myPid = ProcessHandle.current().pid();
            long myStart = ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
            long now = System.currentTimeMillis();
            // (a) 活跃 helper state（非终态 + pid 存活）
            Path helpersDir = HelperIpc.helpersDir(f.gameDir());
            writeHelperState(helpersDir, key, f, myPid, myStart, now, false, HelperIpc.PHASE_WAITING_FOR_GAME_EXIT);
            ArchiveException helperEx = assertThrows(ArchiveException.class,
                    () -> ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main"),
                    "有活跃 helper 时 enqueueArchive 必须拒绝");
            log("active helper -> " + helperEx.getMessage());
            assertTrue(helperEx.getMessage().contains("helper") || helperEx.getMessage().contains("后台同步"),
                    "拒绝原因应提到活跃 helper: " + helperEx.getMessage());
            assertNull(ArchiveStore.read(f.gameDir(), f.saveDir()), "拒绝时不得写入 op state");
            assertFalse(Files.exists(ArchiveStore.opFile(f.gameDir(), f.saveDir())), "拒绝时不得产生 op 文件");
            // 终态 helper（final=true）不阻止
            writeHelperState(helpersDir, key, f, myPid, myStart, now, true, HelperIpc.PHASE_DONE);
            // (b) 未完成 push journal（TIMED_OUT）→ 拒绝
            Path journalFile = PushJournal.defaultFile(f.saveDir());
            PushJournal.Plan jp = new PushJournal.Plan(1, HelperIpc.normalizeRepoPath(f.saveDir()), "main", "run-j", "run-j",
                    now - 1000, now, "TIMED_OUT", 2, 200L, 200L, 1, 100L, 1, 100L,
                    List.of(new PushJournal.Batch(1, "a".repeat(40), 1, 100L, "PUSHED", now - 500),
                            new PushJournal.Batch(2, "b".repeat(40), 1, 100L, "COMMITTED", 0L)), "timeout");
            PushJournal.write(journalFile, jp);
            ArchiveException journalEx = assertThrows(ArchiveException.class,
                    () -> ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main"),
                    "有未完成 push journal 时 enqueueArchive 必须拒绝");
            log("unfinished journal -> " + journalEx.getMessage());
            assertTrue(journalEx.getMessage().contains("journal") || journalEx.getMessage().contains("分片推送")
                            || journalEx.getMessage().contains("后台推送"),
                    "拒绝原因应提到未完成分片推送: " + journalEx.getMessage());
            assertFalse(Files.exists(ArchiveStore.opFile(f.gameDir(), f.saveDir())));
            // 清掉 journal → 入队应成功
            Files.deleteIfExists(journalFile);
            ArchiveOp first = ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            assertEquals("QUEUED", first.phase());
            log("enqueue ok: runId=" + first.runId() + " seq=" + first.seq());
            // (c) 已有 active archive op → 第二次 enqueue 拒绝
            ArchiveException dupEx = assertThrows(ArchiveException.class,
                    () -> ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main"),
                    "已有未完成 archive op 时再次 enqueueArchive 必须拒绝");
            log("duplicate active op -> " + dupEx.getMessage());
            assertTrue(dupEx.getMessage().contains("已存在") || dupEx.getMessage().contains("未完成") || dupEx.getMessage().contains("归档"),
                    "拒绝原因应提到已有未完成归档: " + dupEx.getMessage());
            ArchiveOp still = ArchiveStore.read(f.gameDir(), f.saveDir());
            assertNotNull(still);
            assertEquals(first.runId(), still.runId(), "拒绝后不应覆盖已有 op");
            // active 判定 + listActive
            assertTrue(still.active());
            assertEquals(1, ArchiveStore.listActive(f.gameDir()).size(), "listActive 应含该 QUEUED op");
            // (d) 终态 op 不阻止新 enqueue（先模拟失败/完成）
            ArchiveStore.write(f.gameDir(), still.with("phase", ArchiveOp.PHASE_FAILED).with("failureReason", "test"));
            Files.deleteIfExists(journalFile);
            // 清 helper state 终态文件（不影响）→ 可再次入队（失败空号/seq 预留语义见 G 组）
            ArchiveOp second = ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            assertNotEquals(first.runId(), second.runId(), "终态 op 之后应允许新入队且新 runId");
            log("D-03 PASS: active helper / unfinished journal / duplicate active op rejected with ArchiveException; terminal op allows re-enqueue");
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------
    // D-04: 非受管 origin（allowlist 不匹配）→ worker FAILED、无远端/API 副作用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("D-04 安全前置：origin 不在 allowlist（worker --allowed-remote 指向其他仓库）→ FAILED“非受管/白名单”，零 dispatch/staging/push，本地不变")
    void d04_unmanagedOriginRejectedByWorker() throws Exception {
        requireTestRoot();
        Fixture f = createFixture("d04-unmanaged", 0, null);
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            // 去掉默认的 --allowed-remote <bare>，只允许一个无关仓库 → origin 本地 bare 不匹配
            List<String> args = workerArgs(f, mock);
            args.remove("--allowed-remote");
            args.remove(f.bare().toAbsolutePath().toString());
            args.add("--allowed-remote");
            args.add("https://github.com/ExampleOrg/SomeOtherRepo.git");
            WorkerProc wp = startWorkerRaw(f, args);
            int exit = awaitExit(wp.process(), 90);
            String logText = readLog(f);
            ArchiveOp op = ArchiveStore.read(f.gameDir(), f.saveDir());
            log("unmanaged exit=" + exit + " op=" + op + " reason=" + (op == null ? null : op.failureReason()));
            assertEquals(0, exit);
            assertNotNull(op);
            assertEquals("FAILED", op.phase(), "非受管 origin → FAILED");
            assertNotNull(op.failureReason());
            assertTrue(op.failureReason().contains("受管") || op.failureReason().contains("白名单") || op.failureReason().contains("allowlist")
                            || op.failureReason().contains("allow"),
                    "failureReason 应说明非受管/不在 allowlist: " + op.failureReason());
            assertEquals(f.initialSha(), remoteHead(f.bare(), "main"), "不得改 main");
            assertEquals(f.initialSha(), head(f.saveDir()), "本地 HEAD 不变");
            assertEquals("0", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim());
            assertTrue(stagingRefs(f).isEmpty(), "不得创建 staging ref");
            assertEquals(0, mock.requests().size(), "非受管预检不得调用 GitHub API");
            assertEquals(0, readPushLog(f.pushLog()).size(), "非受管预检不得 push 任何 ref");
            assertClean(f.saveDir());
            assertFalse(logText.contains(TOKEN_CANARY));
            log("D-04 PASS: unmanaged origin -> FAILED (" + op.failureReason() + "), zero API/push side effects");
        } finally {
            cleanup(f);
        }
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    // ------------------------------------------------------------------
    // F-01: 队列：两个不同存档 → 单 worker 串行；第二 worker 不并发处理（抢锁失败/无待办退出 0）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-01 队列串行：同 gameDir 两个不同存档入队（各自 bare）→ 单 worker 按 createdAt 升序串行完成（dispatch 顺序=op 顺序、各 1 次）；并行启动的第二 worker 抢不到锁不处理任何 op（exit 0、日志“已有活跃 worker”或“处理 0 个”）；两存档均 HEAD=C/seq=1/clean、各 main 恰 1 次 force")
    void f01_queueTwoSaves_serialSingleWorker_secondWorkerNoOp() throws Exception {
        requireTestRoot();
        QueueFixture q = createQueueFixture("f01-queue");
        Fixture f = q.f();
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            ArchiveOp q1 = ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            Thread.sleep(35L);
            ArchiveOp q2 = ArchiveStore.enqueueArchive(f.gameDir(), q.save2(), q.save2Name(), "main");
            assertTrue(q1.createdAtMs() < q2.createdAtMs(), "夹具：op1 先入队");
            List<ArchiveOp> active = ArchiveStore.listActive(f.gameDir());
            assertEquals(2, active.size(), "两个不同存档的 op 应同时在队列");
            assertEquals(List.of(SAVE_NAME, q.save2Name()), active.stream().map(ArchiveOp::saveName).toList(), "队列按 createdAt 升序");

            WorkerProc w1 = startWorker(f, mock, "--allowed-remote", q.bare2().toAbsolutePath().toString());
            Thread.sleep(140L);
            WorkerProc w2 = startWorker(f, mock, "--allowed-remote", q.bare2().toAbsolutePath().toString());
            int exit2 = awaitExit(w2.process(), 40);
            String log1 = readLog(f);
            String log2 = readText(w2.console());
            int exit1 = awaitExit(w1.process(), 120);
            log("worker1 exit=" + exit1 + " worker2 exit=" + exit2);
            log("worker2 console:\n" + log2);
            assertEquals(0, exit1, "worker1 应正常完成两个 op 并 exit 0");
            assertEquals(0, exit2, "第二 worker 抢锁失败/无待办应 exit 0（不报错）");
            assertTrue(log2.contains("已有活跃 worker") || log2.contains("处理 0 个") || log2.contains("处理 0 个 op")
                            || log2.contains("本次处理 0"),
                    "第二 worker 应识别已有活跃 worker 或处理 0 个 op；console:\n" + log2);
            assertFalse(log2.contains("处理 active op"), "第二 worker 不得并发处理任何 op；console:\n" + log2);

            ArchiveOp d1 = ArchiveStore.read(f.gameDir(), f.saveDir());
            ArchiveOp d2 = ArchiveStore.read(f.gameDir(), q.save2());
            log("op1=" + d1 + " op2=" + d2);
            assertEquals("COMPLETED", d1.phase(), "op1 应完成；reason=" + d1.failureReason());
            assertEquals("COMPLETED", d2.phase(), "op2 应完成；reason=" + d2.failureReason());
            assertEquals(q1.runId(), d1.runId());
            assertEquals(q2.runId(), d2.runId());
            assertNotEquals(d1.targetSha(), d2.targetSha(), "两存档 C 应不同");
            assertEquals(d1.targetSha(), remoteHead(f.bare(), "main"), "save1 远端 main=C1");
            assertEquals(d2.targetSha(), remoteHead(q.bare2(), "main"), "save2 远端 main=C2");
            assertEquals(d1.targetSha(), head(f.saveDir()), "save1 本地 HEAD=C1");
            assertEquals(d2.targetSha(), head(q.save2()), "save2 本地 HEAD=C2");
            assertEquals("1", readText(f.saveDir().resolve("savesync-archive-seq.txt")).trim(), "save1 seq=1");
            assertEquals("1", readText(q.save2().resolve("savesync-archive-seq.txt")).trim(), "save2 seq=1");
            assertClean(f.saveDir());
            assertClean(q.save2());
            // 串行顺序：dispatch 恰 2 次，第一次=op1 的 C/tag，第二次=op2 的 C/tag
            assertEquals(2, mock.dispatches().size(), "两个 op 各 dispatch 一次（第二 worker 不重复派发）");
            Map<String, String> in1 = ArchiveMockGitHub.parseInputs(mock.dispatches().get(0).body());
            Map<String, String> in2 = ArchiveMockGitHub.parseInputs(mock.dispatches().get(1).body());
            assertEquals(d1.targetSha(), in1.get("target_sha"), "第一次 dispatch 应属 op1（createdAt 升序，先入队先处理）");
            assertEquals(d2.targetSha(), in2.get("target_sha"), "第二次 dispatch 应属 op2");
            assertEquals(2, mock.runs().size(), "应恰 2 个 run");
            assertTrue(mock.release(d1.tagName()) != null && mock.release(d2.tagName()) != null, "两个 release 应存在");
            assertEquals(1, readPushLog(f.pushLog()).stream().filter(p -> p[2].equals("refs/heads/main")).count(), "save1 main 恰 1 次 force");
            assertEquals(1, readPushLog(q.pushLog2()).stream().filter(p -> p[2].equals("refs/heads/main")).count(), "save2 main 恰 1 次 force");
            log("F-01 PASS: 2 ops from 2 saves processed serially by 1 worker in createdAt order; second worker did no work (exit 0); dispatch=2, main push 1 each");
        } finally {
            cleanup(f);
            cleanupQueue(q);
        }
    }

    // ------------------------------------------------------------------
    // F-02: 两 op 队列中途强杀 worker → 重启续跑：op1 保持 COMPLETED 不重做、op2 续完、dispatch 各 1 次
    // ------------------------------------------------------------------

    @Test
    @DisplayName("F-02 队列崩溃重启：op1 完成、op2 进行中时强杀 worker → op1 保持 COMPLETED 且不重复 dispatch；重启后仅续跑 op2 → COMPLETED；两存档最终各自 main=C/seq=1/clean、dispatch 共 2 次、各 main 恰 1 次 force")
    void f02_queueCrashRestart_resumesRemainingOp_onlyOnce() throws Exception {
        requireTestRoot();
        QueueFixture q = createQueueFixture("f02-queue-crash");
        Fixture f = q.f();
        try (ArchiveMockGitHub mock = ArchiveMockGitHub.start()) {
            mock.behavior().pollsBeforeTerminal = 1;
            mock.behavior().conclusion = "success";
            mock.behavior().createReleaseOnSuccess = true;
            ArchiveStore.enqueueArchive(f.gameDir(), f.saveDir(), SAVE_NAME, "main");
            Thread.sleep(35L);
            ArchiveStore.enqueueArchive(f.gameDir(), q.save2(), q.save2Name(), "main");
            WorkerProc w1 = startWorker(f, mock, "--allowed-remote", q.bare2().toAbsolutePath().toString());
            // 等 op1 COMPLETED 且 op2 处于 active（正在处理）→ 强杀 worker1
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            ArchiveOp op1Mid = null;
            ArchiveOp op2Mid = null;
            while (System.nanoTime() < deadline && w1.process().isAlive()) {
                op1Mid = ArchiveStore.read(f.gameDir(), f.saveDir());
                op2Mid = ArchiveStore.read(f.gameDir(), q.save2());
                if (op1Mid != null && "COMPLETED".equals(op1Mid.phase()) && op2Mid != null && op2Mid.active()) {
                    break;
                }
                Thread.sleep(15L);
            }
            assertNotNull(op2Mid);
            log("before kill: op1.phase=" + (op1Mid == null ? null : op1Mid.phase()) + " op2.phase=" + op2Mid.phase()
                    + " op2.chunksPushed=" + op2Mid.chunksPushed() + " workerAlive=" + w1.process().isAlive());
            assertTrue(w1.process().isAlive(), "worker1 应在处理 op2 过程中仍存活（供强杀）");
            assertEquals("COMPLETED", op1Mid.phase(), "op1 应已完成");
            assertTrue(op2Mid.active(), "op2 应为 active（中断后可续）");
            assertFalse(mock.dispatches().size() > 2);
            w1.process().destroyForcibly();
            assertTrue(w1.process().waitFor(10, TimeUnit.SECONDS));
            Thread.sleep(300L);
            ArchiveOp op2AfterKill = ArchiveStore.read(f.gameDir(), q.save2());
            log("after kill: op2.phase=" + (op2AfterKill == null ? null : op2AfterKill.phase()) + " active=" + (op2AfterKill != null && op2AfterKill.active())
                    + " dispatches=" + mock.dispatches().size() + " stagingRefs2=" + stagingRefs(q.bare2()));
            int dispatchesBeforeResume = mock.dispatches().size();
            ArchiveOp op1AfterKill = ArchiveStore.read(f.gameDir(), f.saveDir());
            assertEquals("COMPLETED", op1AfterKill.phase(), "op1 在崩溃后仍应 COMPLETED");
            String c1 = op1AfterKill.targetSha();
            assertEquals(c1, remoteHead(f.bare(), "main"), "op1 main 已完成=C1");
            assertEquals(c1, head(f.saveDir()), "op1 本地已 reset=C1");

            // 重启 worker → 只应继续 op2；op1 终态不再处理（不重复 dispatch）
            WorkerProc w2 = startWorker(f, mock, "--allowed-remote", q.bare2().toAbsolutePath().toString());
            int exit2 = awaitExit(w2.process(), 120);
            String logText = readLog(f);
            ArchiveOp d1 = ArchiveStore.read(f.gameDir(), f.saveDir());
            ArchiveOp d2 = ArchiveStore.read(f.gameDir(), q.save2());
            log("resume exit=" + exit2 + " op1=" + d1 + " op2=" + d2);
            assertEquals(0, exit2, "续跑 worker 应 exit 0；日志:\n" + logText.substring(Math.max(0, logText.length() - 4000)));
            assertEquals("COMPLETED", d1.phase(), "op1 仍 COMPLETED");
            assertEquals(c1, d1.targetSha(), "op1 targetSha 不变（不重做）");
            assertEquals("COMPLETED", d2.phase(), "重启后 op2 应续跑至 COMPLETED；reason=" + d2.failureReason());
            String c2 = d2.targetSha();
            assertEquals(c2, remoteHead(q.bare2(), "main"), "save2 远端 main=C2");
            assertEquals(c2, head(q.save2()), "save2 本地 HEAD=C2");
            assertEquals("1", readText(q.save2().resolve("savesync-archive-seq.txt")).trim(), "save2 seq=1");
            assertClean(q.save2());
            assertClean(f.saveDir());
            assertTrue(stagingRefs(q.bare2()).isEmpty(), "op2 完成后 save2 无 staging 残留");
            assertEquals(2, mock.dispatches().size(), "dispatch 总数应为 2（op1 1 次 + op2 1 次；崩溃重启不得重复派发）");
            assertEquals(2, mock.runs().size(), "run 总数应为 2");
            assertTrue(mock.release(d1.tagName()) != null && mock.release(d2.tagName()) != null, "两个 release 应均存在");
            assertEquals(1, readPushLog(f.pushLog()).stream().filter(p -> p[2].equals("refs/heads/main")).count(), "save1 main 恰 1 次 force");
            assertEquals(1, readPushLog(q.pushLog2()).stream().filter(p -> p[2].equals("refs/heads/main")).count(), "save2 main 恰 1 次 force");
            // 若崩溃发生在 op2 dispatch 之后，则续跑复用同名 run（dispatch 不再增）；若之前则重启 dispatch 1 次 —— 两者 dispatch 总数都应为 2
            log("F-02 PASS: killed while op2 active (phase=" + op2Mid.phase() + ", dispatchesBeforeResume=" + dispatchesBeforeResume
                    + "); resume completed op2 only; op1 intact C1=" + c1.substring(0, 8) + "; op2 C2=" + c2.substring(0, 8)
                    + "; dispatch=2, main push 1 each");
        } finally {
            cleanup(f);
            cleanupQueue(q);
        }
    }

    // ------------------------------------------------------------------
    // 队列夹具：同 gameDir 第二个存档 + 独立 bare
    // ------------------------------------------------------------------

    private record QueueFixture(Fixture f, Path save2, String save2Name, Path bare2, Path pushLog2) {
    }

    private static void cleanupQueue(QueueFixture q) {
        if (q != null) {
            cleanup(q.f());
        }
    }

    private QueueFixture createQueueFixture(String caseName) throws Exception {
        Fixture f = createFixture(caseName, 0, null);
        String name2 = "第二存档";
        Path save2 = f.gameDir().resolve("saves").resolve(name2);
        Path bare2 = f.caseDir().resolve("remote2.git");
        initBare(bare2);
        initRepo(save2, "main");
        gitOk(save2, "config", "user.name", "SaveSync");
        gitOk(save2, "config", "user.email", "savesync@localhost");
        gitOk(save2, "config", "core.autocrlf", "false");
        writeText(save2.resolve("level.dat"), "second-world-level\n");
        writeText(save2.resolve("region/r.0.0.mca"), "second-region\n");
        writeText(save2.resolve(".github/workflows/savesync-archive.yml"), workflowContent());
        writeText(save2.resolve("savesync-archive-seq.txt"), "0\n");
        commitAll(save2, "seed: second save");
        gitOk(save2, "remote", "add", "origin", bare2.toString());
        pushBranch(save2, bare2, "main");
        Path pushLog2 = f.caseDir().resolve("push-log2.txt");
        Path limit2 = f.caseDir().resolve("push-limit2.txt");
        Path reject2 = f.caseDir().resolve("push-reject-log2.txt");
        installUpdateHook(bare2, pushLog2, limit2, reject2);
        clearFile(pushLog2);
        clearFile(reject2);
        return new QueueFixture(f, save2, name2, bare2, pushLog2);
    }

    private static void makeExecutable(Path file) {
        try {
            file.toFile().setExecutable(true, false);
            if (Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        } catch (Exception ignored) {
            // 尽力而为（Windows 下 hook 不依赖 exec 位）。
        }
    }

    private static int listCount(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var s = Files.list(dir)) {
            return (int) s.count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** 写一个 helper IPC state（供 enqueueArchive 的活跃 helper 检查）：当前 JVM pid 充当“存活的 helper 进程”。 */
    private static void writeHelperState(Path helpersDir, String key, Fixture f, long helperPid, long helperStartInstantMs,
                                         long now, boolean finalPhase, String phase) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("helperPid", helperPid);
        m.put("gamePid", helperPid + 12345L);
        m.put("repoPath", HelperIpc.normalizeRepoPath(f.saveDir()));
        m.put("repoName", SAVE_NAME);
        m.put("phase", phase);
        m.put("message", finalPhase ? "done" : "waiting");
        m.put("updatedAtMs", now);
        m.put("startedAtMs", now);
        m.put("final", finalPhase);
        m.put("cancelRequested", false);
        m.put("helperStartInstantMs", helperStartInstantMs);
        m.put("commitsCreated", finalPhase ? 1 : 0);
        m.put("batchesPlanned", finalPhase ? 1 : 0);
        m.put("batchesPushed", finalPhase ? 1 : 0);
        m.put("pendingPushed", 0);
        m.put("pendingRemaining", 0);
        m.put("errorCode", "NONE");
        m.put("localHead", null);
        m.put("remoteHead", null);
        try {
            HelperIpc.writeJsonAtomic(HelperIpc.stateFile(helpersDir, key), m);
        } catch (IOException e) {
            throw new IllegalStateException("写 helper state 失败: " + e, e);
        }
    }
}
