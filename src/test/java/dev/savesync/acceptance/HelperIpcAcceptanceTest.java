package dev.savesync.acceptance;

import dev.savesync.core.PushResult;
import dev.savesync.core.SyncErrorCode;
import dev.savesync.core.SyncService;
import dev.savesync.helper.HelperIpc;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.savesync.acceptance.AcceptanceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * H 组（task-13 追加需求）：后台推送冲突保护 —— 本机文件 IPC 的独立验收。
 *
 * <p>不依赖 core-h/mod-h 自证：直接启动最终 classes 的 {@code dev.savesync.helper.PushHelperMain}
 * （classpath 只含 build/classes/java/main），用 dummy 长睡眠父进程 + 本地 bare + 慢 receive-pack 包装脚本，验证：</p>
 * <ul>
 *   <li>I-01：HelperIpc 文件契约（repoKey 规范化/大小写、state/control/ack 命名、原子写、roundtrip、损坏容忍、终态集合）；</li>
 *   <li>I-02：WAITING 阶段收到 control cancel → ack CANCELLED、state=CANCELLED 终态、不执行 autoPush、无提交无推送、exit 0；</li>
 *   <li>I-03：PUSHING 阶段（首批已推、第二批慢 push 中）收到 cancel → ack CANCELLED、state=CANCELLED、本地提交保留、
 *           已推首批不回滚且保持为本地 HEAD 祖先；解除慢包装后重试补推剩余批次成功（连续 ff，不重做）；</li>
 *   <li>I-04：同步已完成且 helper 仍在 dwell 窗口 → cancel 回执 ALREADY_DONE 且不改终态；非 cancel action → NOT_RUNNING；
 *           退出码 0；helper 退出后写 control 无人处理（无新 ack）——mod 应凭 state.final/pid 存活放行。</li>
 * </ul>
 */
@Tag("acceptance")
@TestMethodOrder(MethodOrderer.MethodName.class)
@DisplayName("H. helper 后台推送 IPC：状态/control/ack 契约、WAITING/PUSHING 取消、ALREADY_DONE 回执")
class HelperIpcAcceptanceTest extends AcceptanceTestBase {

    private static final String MAIN_CLASS = "dev.savesync.helper.PushHelperMain";
    private static final String TOKEN_ENV = "SAVESYNC_GITHUB_TOKEN";
    private static final String CANARY = "savesync-CANARY-ipc-4c9e2a7b1d6f8035";
    private static final Pattern KEY_RE = Pattern.compile("^[0-9a-f]{16}$");

    // ------------------------------------------------------------------
    // I-01: HelperIpc 纯逻辑/文件契约
    // ------------------------------------------------------------------

    @Test
    @DisplayName("I-01 HelperIpc 契约：repoKey 规范化/Windows 大小写/相对段归一等价；state/control/ack 文件名；原子写无 tmp 残留；roundtrip；缺失/损坏容忍；FINAL_PHASES/isFinal")
    void i01_ipcContract_repoKey_files_atomic_roundtrip_tolerance() throws Exception {
        requireTestRoot();
        Path caseDir = freshCase("ipc", "i01-contract");
        try {
            Path gameDir = caseDir.resolve("game");
            Path stateDir = HelperIpc.helpersDir(gameDir);
            assertEquals(gameDir.toAbsolutePath().normalize().resolve("config/savesync/helpers"), stateDir,
                    "helpersDir 应为 <gameDir>/config/savesync/helpers");
            Path repo = caseDir.resolve("saves/联机 存档");
            Files.createDirectories(repo);
            Path other = caseDir.resolve("saves/另一个存档");
            Files.createDirectories(other);

            // ---- repoKey ----
            String key = HelperIpc.repoKey(repo);
            log("repoKey(" + repo + ")=" + key);
            assertTrue(KEY_RE.matcher(key).matches(), "repoKey 应为 16 位小写 hex: " + key);
            assertEquals(key, HelperIpc.repoKey(repo), "同一路径应稳定");
            assertEquals(key, HelperIpc.repoKey(repo.toAbsolutePath()), "绝对路径与相对/等价写法同 key");
            assertEquals(key, HelperIpc.repoKey(Path.of(repo.toString().replace('\\', '/'))), "反斜杠/正斜杠同 key");
            assertEquals(key, HelperIpc.repoKey(caseDir.resolve("saves/不存在目录/../联机 存档")), "normalize 后同 key（.. 段归一）");
            if (HelperIpc.isWindows()) {
                assertEquals(key, HelperIpc.repoKey(Path.of(repo.toString().toUpperCase(Locale.ROOT))), "Windows 下大小写不敏感路径同 key");
            }
            String otherKey = HelperIpc.repoKey(other);
            assertNotEquals(key, otherKey, "不同存档目录应有不同 key");
            assertTrue(KEY_RE.matcher(otherKey).matches());
            String norm = HelperIpc.normalizeRepoPath(repo);
            assertFalse(norm.contains("\\"), "规范化 repoPath 应使用正斜杠: " + norm);
            assertTrue(norm.endsWith("/saves/联机 存档"), "规范化 repoPath 应保留中文与相对结构: " + norm);
            assertEquals("device-b", Path.of(HelperIpc.normalizeRepoPath(caseDir.resolve("device-b"))).getFileName().toString());

            // ---- 文件名 ----
            assertEquals(stateDir.resolve(key + ".state.json"), HelperIpc.stateFileFor(stateDir, repo), "state 文件名为 <key>.state.json");
            assertEquals(stateDir.resolve(key + ".control.json"), HelperIpc.controlFileFor(stateDir, repo), "control 文件名为 <key>.control.json");
            assertEquals(stateDir.resolve(key + ".ack.json"), HelperIpc.ackFileFor(stateDir, repo), "ack 文件名为 <key>.ack.json");
            assertEquals(".state.json", HelperIpc.STATE_SUFFIX);
            assertEquals(".control.json", HelperIpc.CONTROL_SUFFIX);
            assertEquals(".ack.json", HelperIpc.ACK_SUFFIX);

            // ---- 常量/终态集合 ----
            assertEquals(Set.of("DONE", "NO_CHANGES", "CANCELLED", "FAILED"), HelperIpc.FINAL_PHASES, "终态集合应为 4 个");
            assertEquals(8, HelperIpc.PHASES.size(), "PHASES 应含 8 个阶段");
            assertEquals(2000L, HelperIpc.HEARTBEAT_INTERVAL_MS, "心跳周期 2s");
            assertEquals(300L, HelperIpc.CONTROL_POLL_INTERVAL_MS, "control 轮询 300ms");
            assertEquals(10_000L, HelperIpc.HEARTBEAT_STALE_MS, "心跳过期阈值 10s");
            String rid1 = HelperIpc.newRequestId();
            String rid2 = HelperIpc.newRequestId();
            assertNotNull(rid1);
            assertFalse(rid1.isBlank());
            assertNotEquals(rid1, rid2, "newRequestId 应唯一");
            assertTrue(rid1.length() <= 128, "requestId 不应过长: " + rid1);

            // ---- State roundtrip（含所有字段）----
            long now = System.currentTimeMillis();
            String local = "a".repeat(40);
            String remote = "b".repeat(40);
            HelperIpc.State running = new HelperIpc.State(4242L, 5353L, norm, "联机 存档", HelperIpc.PHASE_PUSHING,
                    "正在提交并推送存档（测试）", now, now - 5000L, false, true, 1_700_000_000_000L,
                    3, 4, 2, 1, 1, "NONE", local, remote);
            HelperIpc.writeState(stateDir, key, running);
            HelperIpc.State got = HelperIpc.readState(stateDir, key);
            assertNotNull(got, "刚写入的 state 应可读回");
            assertEquals(4242L, got.helperPid());
            assertEquals(5353L, got.gamePid());
            assertEquals(norm, got.repoPath());
            assertEquals("联机 存档", got.repoName());
            assertEquals(HelperIpc.PHASE_PUSHING, got.phase());
            assertEquals("正在提交并推送存档（测试）", got.message());
            assertEquals(now, got.updatedAtMs());
            assertEquals(now - 5000L, got.startedAtMs());
            assertFalse(got.finalPhase(), "非终态 final=false");
            assertFalse(got.isFinal(), "PUSHING 非终态");
            assertTrue(got.cancelRequested());
            assertEquals(1_700_000_000_000L, got.helperStartInstantMs());
            assertEquals(3, got.commitsCreated());
            assertEquals(4, got.batchesPlanned());
            assertEquals(2, got.batchesPushed());
            assertEquals(1, got.pendingPushed());
            assertEquals(1, got.pendingRemaining());
            assertEquals("NONE", got.errorCode());
            assertEquals(local, got.localHead());
            assertEquals(remote, got.remoteHead());
            String stateJson = readText(HelperIpc.stateFileFor(stateDir, repo));
            assertTrue(stateJson.contains("\"final\": false") || stateJson.contains("\"final\":false"), "JSON 字段名应为 final（不是 finalPhase）:\n" + stateJson);
            assertTrue(stateJson.contains("\"phase\": \"PUSHING\"") || stateJson.contains("\"phase\":\"PUSHING\""), "JSON 应含 phase=PUSHING");
            assertTrue(stateJson.contains("\"repoPath\":"), "JSON 应含 repoPath");
            assertTrue(stateJson.contains(norm.replace("/", "\\/")) || stateJson.contains(norm), "JSON repoPath 应保留规范化路径");
            // 原子写：目录里不应残留临时文件
            try (var s = Files.list(stateDir)) {
                List<String> leftovers = s.map(p -> p.getFileName().toString()).filter(n -> n.contains(".tmp-")).toList();
                assertEquals(List.of(), leftovers, "原子写后不应残留 .tmp-* 文件: " + leftovers);
            }

            // 终态：final=true；即使 finalPhase=false 但 phase 属于终态集合，isFinal 也应为 true
            HelperIpc.State done = new HelperIpc.State(1L, 2L, norm, "联机 存档", HelperIpc.PHASE_DONE, "已提交并推送 1 个提交",
                    now + 10, now, true, false, 1L, 1, 1, 1, 0, 0, "NONE", local, local);
            HelperIpc.writeState(stateDir, key, done);
            HelperIpc.State gotDone = HelperIpc.readState(stateDir, key);
            assertNotNull(gotDone);
            assertTrue(gotDone.finalPhase());
            assertTrue(gotDone.isFinal());
            assertEquals(HelperIpc.PHASE_DONE, gotDone.phase());
            for (String fp : HelperIpc.FINAL_PHASES) {
                HelperIpc.State onlyPhaseFinal = new HelperIpc.State(1L, 2L, norm, "n", fp, "", 0L, 0L, false, false, 0L, 0, 0, 0, 0, 0, "NONE", null, null);
                assertTrue(onlyPhaseFinal.isFinal(), "FINAL_PHASES 中的 " + fp + " 应视为终态");
            }
            for (String np : List.of(HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, HelperIpc.PHASE_GAME_EXITED, HelperIpc.PHASE_SYNC_BEGIN, HelperIpc.PHASE_PUSHING)) {
                HelperIpc.State nonFinal = new HelperIpc.State(1L, 2L, norm, "n", np, "", 0L, 0L, false, false, 0L, 0, 0, 0, 0, 0, "NONE", null, null);
                assertFalse(nonFinal.isFinal(), "非终态 " + np + " 不应被视为终态");
            }

            // ---- control / ack ----
            String rid = HelperIpc.newRequestId();
            HelperIpc.writeControl(stateDir, key, rid);
            HelperIpc.Control ctl = HelperIpc.readControl(stateDir, key);
            assertNotNull(ctl, "writeControl 后应可读回");
            assertEquals(rid, ctl.requestId());
            assertEquals("cancel", ctl.action(), "writeControl 的 action 应为 cancel");
            assertTrue(ctl.requestedAtMs() > 0, "requestedAtMs 应为 epoch ms");
            HelperIpc.Ack ack = new HelperIpc.Ack(rid, HelperIpc.ACK_CANCELLED, "已取消：测试", now);
            HelperIpc.writeAck(stateDir, key, ack);
            HelperIpc.Ack gotAck = HelperIpc.readAck(stateDir, key);
            assertNotNull(gotAck);
            assertEquals(rid, gotAck.requestId());
            assertEquals("CANCELLED", gotAck.status());
            assertEquals("已取消：测试", gotAck.message());
            assertEquals(now, gotAck.updatedAtMs());
            for (String st : List.of(HelperIpc.ACK_CANCELLED, HelperIpc.ACK_ALREADY_DONE, HelperIpc.ACK_NOT_RUNNING, HelperIpc.ACK_CANCEL_FAILED)) {
                HelperIpc.writeAck(stateDir, key, new HelperIpc.Ack(rid, st, "st=" + st, now + 1));
                assertEquals(st, HelperIpc.readAck(stateDir, key).status(), "ack status 应原样 roundtrip: " + st);
            }
            assertEquals("ALREADY_DONE", HelperIpc.ACK_ALREADY_DONE);
            assertEquals("NOT_RUNNING", HelperIpc.ACK_NOT_RUNNING);
            assertEquals("CANCEL_FAILED", HelperIpc.ACK_CANCEL_FAILED);

            // ---- 缺失/损坏容忍（不抛，返回 null）----
            assertNull(HelperIpc.readState(stateDir, "0000000000000000"), "缺失 state 应返回 null");
            assertNull(HelperIpc.readControl(stateDir, "0000000000000000"), "缺失 control 应返回 null");
            assertNull(HelperIpc.readAck(stateDir, "0000000000000000"), "缺失 ack 应返回 null");
            Files.writeString(HelperIpc.controlFile(stateDir, key), "{ this is not json", StandardCharsets.UTF_8);
            assertNull(HelperIpc.readControl(stateDir, key), "损坏 control 应返回 null 而不抛异常");
            Files.writeString(HelperIpc.stateFile(stateDir, key), "[1,2,3]", StandardCharsets.UTF_8);
            assertNull(HelperIpc.readState(stateDir, key), "损坏 state 应返回 null 而不抛异常");
            Files.writeString(HelperIpc.ackFile(stateDir, key), "{\"requestId\":\"\",\"status\":\"CANCELLED\"}", StandardCharsets.UTF_8);
            assertNull(HelperIpc.readAck(stateDir, key), "requestId 为空的 ack 应视为无效返回 null");
            log("I-01 PASS: HelperIpc contract verified (repoKey/files/constants/state roundtrip/atomic/final-set/control/ack/corruption tolerance)");
        } finally {
            deleteTree(caseDir);
        }
    }

    // ------------------------------------------------------------------
    // I-02: WAITING 阶段取消 → ack CANCELLED，不 push，exit 0
    // ------------------------------------------------------------------

    @Test
    @DisplayName("I-02 WAITING 阶段经 control.json 取消：心跳持续→ack CANCELLED/state CANCELLED final/cancelRequested；不执行 autoPush（零提交零推送）；exit 0；本地改动保留")
    void i02_waitingCancel_viaControl_noPush() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("ipc", "i02-wait-cancel", baseSaveFiles());
        Path gameDir = fc.caseDir().resolve("game");
        Path stateDir = HelperIpc.helpersDir(gameDir);
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nWAITING-CANCEL-EDIT\n");
            writeText(b.resolve("waiting-marker.txt"), "kept after waiting-cancel\n");
            String key = HelperIpc.repoKey(b);
            Process parent = startDummyParent();
            long parentPid = parent.pid();
            HelperProc hp = startHelper(fc.caseDir(), args(b, parentPid, fc.bare(), stateDir, logFile, false, "5", "1"),
                    Map.of(), CANARY);
            try {
                // 等 helper 写出 WAITING state 并确认各字段
                HelperIpc.State waiting = waitState(stateDir, key, 20_000L, s -> HelperIpc.PHASE_WAITING_FOR_GAME_EXIT.equals(s.phase()));
                assertNotNull(waiting, "helper 应写出 WAITING_FOR_GAME_EXIT state");
                log("WAITING state: helperPid=" + waiting.helperPid() + " gamePid=" + waiting.gamePid() + " repoPath=" + waiting.repoPath()
                        + " repoName=" + waiting.repoName() + " phase=" + waiting.phase() + " final=" + waiting.isFinal()
                        + " cancelRequested=" + waiting.cancelRequested() + " updatedAtMs=" + waiting.updatedAtMs()
                        + " helperStartInstantMs=" + waiting.helperStartInstantMs());
                assertEquals(hp.process.pid(), waiting.helperPid(), "state.helperPid 应为 helper 进程 PID");
                assertEquals(parentPid, waiting.gamePid(), "state.gamePid 应为 --parent-pid（游戏进程 PID）");
                assertTrue(waiting.repoPath().endsWith("/device-b"), "state.repoPath 应为规范化正斜杠 repo 路径: " + waiting.repoPath());
                assertEquals("device-b", waiting.repoName(), "state.repoName 应为仓库目录名");
                assertFalse(waiting.finalPhase());
                assertFalse(waiting.isFinal());
                assertFalse(waiting.cancelRequested());
                assertEquals("NONE", waiting.errorCode());
                assertTrue(waiting.helperStartInstantMs() > 0, "helperStartInstantMs 应记录（防 PID 复用）");
                assertTrue(Files.isRegularFile(HelperIpc.stateFileFor(stateDir, b)), "state 文件应存在于 state-dir: " + HelperIpc.stateFileFor(stateDir, b));
                assertFalse(Files.exists(HelperIpc.ackFileFor(stateDir, b)), "等待阶段旧 ack 应已清除/尚无 ack");

                // 心跳：~2s 周期刷新 updatedAtMs（同一 WAITING 阶段）
                long firstUpdated = waiting.updatedAtMs();
                Thread.sleep(2_600L);
                HelperIpc.State hb = HelperIpc.readState(stateDir, key);
                assertNotNull(hb);
                assertEquals(HelperIpc.PHASE_WAITING_FOR_GAME_EXIT, hb.phase(), "心跳期间应仍为 WAITING");
                assertTrue(hb.updatedAtMs() > firstUpdated, "心跳应刷新 updatedAtMs（before=" + firstUpdated + " after=" + hb.updatedAtMs() + "）");
                assertFalse(hb.isFinal());
                log("heartbeat ok: updatedAtMs " + firstUpdated + " -> " + hb.updatedAtMs());

                // 写 control cancel（模组侧动作）
                String reqId = HelperIpc.newRequestId();
                HelperIpc.writeControl(stateDir, key, reqId);
                log("wrote control cancel requestId=" + reqId);

                // 等待 ack = CANCELLED（同 requestId）
                HelperIpc.Ack ack = waitAck(stateDir, key, 10_000L, a -> reqId.equals(a.requestId()));
                assertNotNull(ack, "WAITING 取消后应写 ack");
                log("ack: requestId=" + ack.requestId() + " status=" + ack.status() + " message=" + ack.message());
                assertEquals(reqId, ack.requestId(), "ack.requestId 必须与 control.requestId 匹配");
                assertEquals("CANCELLED", ack.status(), "WAITING 阶段取消 ack 应为 CANCELLED");
                assertTrue(ack.updatedAtMs() > 0);

                int exit = awaitExit(hp.process, 20);
                assertEquals(0, exit, "WAITING 阶段经 control 取消应 exit 0");
                HelperIpc.State finalState = HelperIpc.readState(stateDir, key);
                assertNotNull(finalState);
                log("final state: phase=" + finalState.phase() + " final=" + finalState.isFinal() + " cancelRequested=" + finalState.cancelRequested()
                        + " helperPid=" + finalState.helperPid());
                assertEquals(HelperIpc.PHASE_CANCELLED, finalState.phase(), "取消后 state.phase 应为 CANCELLED");
                assertTrue(finalState.isFinal(), "CANCELLED 应为终态");
                assertTrue(finalState.cancelRequested(), "state.cancelRequested 应为 true");
                assertEquals(hp.process.pid(), finalState.helperPid());
                assertEquals(parentPid, finalState.gamePid());
                // 终态后心跳停止：updatedAtMs 不再变化
                long finalUpdated = finalState.updatedAtMs();
                Thread.sleep(2_400L);
                assertEquals(finalUpdated, HelperIpc.readState(stateDir, key).updatedAtMs(), "终态后心跳应停止（updatedAtMs 不再刷新）");

                // 未执行 autoPush：零提交、零推送、远端不变；本地改动保留
                assertEquals(fc.base(), head(b), "WAITING 取消不得创建提交");
                assertEquals(fc.base(), remoteHead(fc.bare(), "main"), "WAITING 取消不得推送/改变远端");
                assertTrue(readPushLog(fc.pushLog()).isEmpty(), "WAITING 取消不应有 push 记录");
                assertTrue(stashList(b).isEmpty(), "WAITING 取消不应产生 stash");
                assertTrue(Files.exists(b.resolve("waiting-marker.txt")), "本地未跟踪文件必须保留");
                assertEquals("base-level\nWAITING-CANCEL-EDIT\n", readText(b.resolve("level.dat")), "本地修改必须保留");
                assertTrue(statusEntries(b).stream().anyMatch(x -> x.endsWith("level.dat")),
                        "工作区应仍保留本地修改（未提交）: " + statusEntries(b));

                String logText = readText(logFile);
                assertTrue(logText.contains("[STAGE=WAIT]"), "日志应记录 [STAGE=WAIT]:\n" + logText);
                assertTrue(logText.contains("CANCEL") || logText.contains("cancel"), "日志应记录取消处理:\n" + logText);
                assertTrue(logText.contains("CANCELLED"), "日志应记录 CANCELLED 结果:\n" + logText);
                assertTrue(logText.contains("[STAGE=DONE] exitCode=0"), "日志应记录 [STAGE=DONE] exitCode=0:\n" + logText);
                log("I-02 PASS: WAITING cancel -> ack CANCELLED, state CANCELLED(final), no commit/push, exit 0; local edits intact; heartbeat stopped at final");
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack-ipc.sh");
        }
    }

    // ------------------------------------------------------------------
    // I-03: PUSHING 阶段取消（首批已推、第二批慢 push 中）→ 不丢已推批次/本地提交，重试补推
    // ------------------------------------------------------------------

    @Test
    @DisplayName("I-03 PUSHING 阶段取消（慢 receive-pack，多批）：首批已推后取消第二批→ack CANCELLED/state CANCELLED/errorCode CANCELLED；本地提交保留；已推首批不回滚且为最终 HEAD 祖先；重试补推剩余批次 ff 成功")
    void i03_pushingCancel_afterFirstBatchPushed_keepsPushedAndLocal_thenRetry() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("ipc", "i03-pushing-cancel", baseSaveFiles());
        Path gameDir = fc.caseDir().resolve("game");
        Path stateDir = HelperIpc.helpersDir(gameDir);
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nPUSHING-CANCEL-EDIT\n");
            writeText(b.resolve("batch-a.txt"), "batch-a content\n");
            writeText(b.resolve("batch-b.txt"), "batch-b content\n");
            writeText(b.resolve("batch-c.txt"), "batch-c content\n");
            // 每次 push 前 sleep 4s（给测试充足窗口在“首批已接受、第二批进行中”时写 control 取消）
            Path script = fc.caseDir().resolve("slow-receive-pack-ipc.sh");
            writeLf(script, "#!/bin/sh\nsleep 4\nexec git-receive-pack \"$@\"\n");
            gitOk(b, "config", "remote.origin.receivepack", "sh " + msysPath(script));
            gitOk(b, "config", "core.autocrlf", "false");
            String key = HelperIpc.repoKey(b);

            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            // 每批最多 1 个文件 → .gitignore + level.dat + batch-a/b/c 各成一批（≥4 批）
            List<String> helperArgs = args(b, deadPid, fc.bare(), stateDir, logFile, false, "5", "1");
            replaceArg(helperArgs, "--push-batch-max-files", "1");
            replaceArg(helperArgs, "--push-batch-bytes", "1048576");
            HelperProc hp = startHelper(fc.caseDir(), helperArgs, Map.of(), CANARY);
            try {
                // 等首批被远端接受（update hook 记录）；期间采集 state 阶段
                Set<String> observedPhases = new LinkedHashSet<>();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                while (System.nanoTime() < deadline) {
                    HelperIpc.State s = HelperIpc.readState(stateDir, key);
                    if (s != null) {
                        observedPhases.add(s.phase());
                    }
                    if (readPushLog(fc.pushLog()).size() >= 1) {
                        break;
                    }
                    if (!hp.process.isAlive()) {
                        break;
                    }
                    Thread.sleep(100L);
                }
                List<String[]> pushesAfterFirst = readPushLog(fc.pushLog());
                log("after first batch: pushes=" + pushesAfterFirst.size() + " observedPhases=" + observedPhases
                        + " helperAlive=" + hp.process.isAlive());
                assertTrue(pushesAfterFirst.size() >= 1, "首批应在 45s 内被远端接受（push-log≥1）；日志:\n" + readText(logFile));
                assertTrue(observedPhases.contains(HelperIpc.PHASE_PUSHING), "运行中应观察到 state.phase=PUSHING，实际: " + observedPhases);
                assertTrue(hp.process.isAlive(), "首批推送后 helper 应仍在运行（后续批次慢 push 中）");

                // 第二批慢 push 进行中（sleep 4s）：写 control cancel
                Thread.sleep(700L);
                HelperIpc.State during = HelperIpc.readState(stateDir, key);
                assertNotNull(during);
                log("during second batch: state.phase=" + during.phase() + " final=" + during.isFinal() + " commits=" + during.commitsCreated()
                        + " batchesPushed=" + during.batchesPushed() + " pendingRemaining=" + during.pendingRemaining());
                assertFalse(during.isFinal(), "取消请求发出前应仍为非终态");
                String reqId = HelperIpc.newRequestId();
                HelperIpc.writeControl(stateDir, key, reqId);
                log("wrote control cancel requestId=" + reqId + " at phase=" + during.phase());

                HelperIpc.Ack ack = waitAck(stateDir, key, 15_000L, a -> reqId.equals(a.requestId()));
                assertNotNull(ack, "PUSHING 取消后应在 15s 内写 ack");
                log("ack: requestId=" + ack.requestId() + " status=" + ack.status() + " message=" + ack.message());
                assertEquals(reqId, ack.requestId(), "ack.requestId 必须匹配");
                assertEquals("CANCELLED", ack.status(), "PUSHING 阶段成功取消 ack 应为 CANCELLED");

                int exit = awaitExit(hp.process, 40);
                assertEquals(0, exit, "经 control 取消（PUSHING）helper 应 exit 0");

                HelperIpc.State finalState = HelperIpc.readState(stateDir, key);
                assertNotNull(finalState);
                log("final state: phase=" + finalState.phase() + " final=" + finalState.isFinal() + " cancelRequested=" + finalState.cancelRequested()
                        + " errorCode=" + finalState.errorCode() + " commits=" + finalState.commitsCreated() + " batchesPlanned=" + finalState.batchesPlanned()
                        + " batchesPushed=" + finalState.batchesPushed() + " pendingPushed=" + finalState.pendingPushed()
                        + " pendingRemaining=" + finalState.pendingRemaining() + " localHead=" + finalState.localHead()
                        + " remoteHead=" + finalState.remoteHead());
                assertEquals(HelperIpc.PHASE_CANCELLED, finalState.phase(), "取消终态 phase 应为 CANCELLED");
                assertTrue(finalState.isFinal(), "CANCELLED 应为终态");
                assertTrue(finalState.cancelRequested(), "cancelRequested 应为 true");
                assertEquals("CANCELLED", finalState.errorCode(), "取消终态 errorCode 应为 CANCELLED");
                assertTrue(finalState.commitsCreated() >= 2, "取消前应已创建 ≥2 个本地提交（首批+进行中批次），实际 " + finalState.commitsCreated());
                assertTrue(finalState.batchesPushed() >= 1, "取消前应已成功推送 ≥1 批，实际 " + finalState.batchesPushed());
                assertTrue(finalState.pendingRemaining() >= 1, "取消后应有 ≥1 个未推本地提交，实际 " + finalState.pendingRemaining());

                String localHead = head(b);
                String remoteHead = remoteHead(fc.bare(), "main");
                List<String[]> pushes = readPushLog(fc.pushLog());
                log("localHead=" + localHead + " remoteHead=" + remoteHead + " pushes=" + pushes.size());
                // HelperIpc 契约：localHead/remoteHead 为 "string 或 null"；autoPush 取消结果里 core 的 PushResult 可能不带 SHA，
                // 此时 helper state 记 null 是契约允许的。非 null 时必须等于独立 git oracle。
                if (finalState.localHead() != null) {
                    assertEquals(localHead, finalState.localHead(), "state.localHead（非 null 时）应等于本地 HEAD");
                }
                if (finalState.remoteHead() != null) {
                    assertEquals(remoteHead, finalState.remoteHead(), "state.remoteHead（非 null 时）应等于远端 main");
                }
                log("state SHAs: localHead=" + finalState.localHead() + " remoteHead=" + finalState.remoteHead()
                        + " (null 允许；独立 oracle: local=" + localHead + " remote=" + remoteHead + ")");
                assertNotEquals(fc.base(), remoteHead, "首批应已推送成功（远端已前进）");
                assertNotEquals(remoteHead, localHead, "取消时远端应落后于本地（剩余批次未推）");
                assertTrue(pushes.size() >= 1 && pushes.size() < finalState.batchesPlanned(), "已推批次数应小于计划批次数: pushes=" + pushes.size() + " planned=" + finalState.batchesPlanned());
                assertPushChain(pushes, fc.base(), remoteHead, "IPC 首批已推（取消前）");
                assertAncestor(b, remoteHead, localHead, "已推首批提交必须保留为本地 HEAD 的祖先（不可撤回/未被重写）");
                assertTrue(gitOk(b, "rev-list", "--count", fc.base() + "..HEAD").matches("\\d+"));
                int localOnlyCommits = Integer.parseInt(gitOk(b, "rev-list", "--count", fc.base() + "..HEAD"));
                assertEquals(finalState.commitsCreated(), localOnlyCommits, "base..HEAD 提交数应等于 state.commitsCreated");

                // 本地文件全部保留（未提交/已提交均在磁盘）
                assertEquals("base-level\nPUSHING-CANCEL-EDIT\n", readText(b.resolve("level.dat")));
                assertEquals("batch-a content\n", readText(b.resolve("batch-a.txt")));
                assertEquals("batch-b content\n", readText(b.resolve("batch-b.txt")));
                assertEquals("batch-c content\n", readText(b.resolve("batch-c.txt")));

                String logText = readText(logFile);
                assertTrue(logText.contains("[STAGE=SYNC_BEGIN]"), "日志应记录 [STAGE=SYNC_BEGIN]:\n" + logText);
                assertTrue(logText.contains("CANCELLED"), "日志应记录 CANCELLED:\n" + logText);
                assertTrue(logText.contains("[STAGE=DONE] exitCode=0"), "日志应记录 [STAGE=DONE] exitCode=0:\n" + logText);
                assertTrue(logText.contains("localCommitsKept=true") || logText.contains("已取消后台推送；已推批次与本地提交保留"),
                        "日志应说明本地提交/已推批次保留:\n" + logText);

                // ---- 解除慢包装，同一仓库重试 autoPush：补推剩余批次 + 提交剩余工作区改动；不重做已推批次 ----
                gitOk(b, "config", "--unset", "remote.origin.receivepack");
                SyncService svc = new SyncService(localConfigBuilder(b, fc.bare()).build());
                PushResult retry = svc.autoPush();
                log("retry autoPush: success=" + retry.success + " error=" + retry.errorCode + " commits=" + retry.commitsCreated
                        + " pendingPushed=" + retry.pendingPushed + " pendingRemaining=" + retry.pendingRemaining + " msg=" + retry.message);
                assertTrue(retry.success, "解除慢包装后重试 autoPush 应成功: " + retry.message);
                assertEquals(SyncErrorCode.NONE, retry.errorCode);
                assertEquals(0, retry.pendingRemaining, "重试后不应还有未推提交");
                String finalHead = head(b);
                assertEquals(finalHead, remoteHead(fc.bare(), "main"), "重试后远端 main 应等于本地 HEAD");
                assertTrue(pushes.size() < readPushLog(fc.pushLog()).size(), "重试应有新的 push 记录");
                assertPushChain(readPushLog(fc.pushLog()), fc.base(), finalHead, "取消取消后重试补推（连续 ff，不重写已推历史）");
                assertAncestor(b, remoteHead, finalHead, "重试后原已推首批提交仍是最终 HEAD 祖先");
                assertTrue(gitOk(b, "rev-list", "--format=%H", finalHead).contains(remoteHead), "最终历史应包含首次已推提交（未被 force/重写）");
                List<String> finalTree = treePaths(fc.bare(), "refs/heads/main");
                for (String f : List.of("level.dat", "batch-a.txt", "batch-b.txt", "batch-c.txt")) {
                    assertTrue(finalTree.contains(f), "重试后远端树应含 " + f + ": " + finalTree);
                }
                assertEquals("batch-c content\n", gitOk(fc.bare(), "show", "refs/heads/main:batch-c.txt").stripTrailing() + "\n");
                assertEquals("base-level\nPUSHING-CANCEL-EDIT\n", gitOk(fc.bare(), "show", "refs/heads/main:level.dat").stripTrailing() + "\n");
                assertClean(b);
                svc.close();
                log("I-03 PASS: first pushed batch " + remoteHead.substring(0, 8) + " kept (ancestor of " + finalHead.substring(0, 8)
                        + "); cancel during second slow push -> ack CANCELLED/state CANCELLED/exit 0; retry completed remaining ff without rewriting");
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack-ipc.sh");
        }
    }

    // ------------------------------------------------------------------
    // I-04: 已完成回执 ALREADY_DONE + 非 cancel action → NOT_RUNNING + 退出后无人处理
    // ------------------------------------------------------------------

    @Test
    @DisplayName("I-04 同步已完成且 helper 在 dwell 窗口内：control cancel → ack ALREADY_DONE 且终态不变；非 cancel action → ack NOT_RUNNING；exit 0；helper 退出后 control 无人处理（无新 ack）")
    void i04_alreadyDoneAck_andNotRunningAction() throws Exception {
        requireTestRoot();
        RepoCase fc = createRepoCase("ipc", "i04-already-done", baseSaveFiles());
        Path gameDir = fc.caseDir().resolve("game");
        Path stateDir = HelperIpc.helpersDir(gameDir);
        Path logFile = fc.caseDir().resolve("helper.log");
        try {
            Path b = fc.b();
            writeText(b.resolve("level.dat"), "base-level\nALREADY-DONE-EDIT\n");
            writeText(b.resolve("done-new.txt"), "fast sync before cancel request\n");
            String key = HelperIpc.repoKey(b);
            Process parent = startDummyParent();
            long deadPid = parent.pid();
            killAndAwaitExit(parent);

            // tray=true + dwell 10s：同步完成后 helper 仍存活约 10s（与托盘是否真正可用无关，见 PushHelperMain.dwell）
            List<String> helperArgs = args(b, deadPid, fc.bare(), stateDir, logFile, true, "5", "10");
            HelperProc hp = startHelper(fc.caseDir(), helperArgs, Map.of(), CANARY);
            try {
                HelperIpc.State finalState = waitState(stateDir, key, 40_000L, s -> s.isFinal());
                assertNotNull(finalState, "helper 应在 40s 内完成同步并写终态 state");
                log("final state before control: phase=" + finalState.phase() + " final=" + finalState.isFinal() + " localHead=" + finalState.localHead()
                        + " commits=" + finalState.commitsCreated() + " helperAlive=" + hp.process.isAlive());
                assertTrue(finalState.isFinal(), "state 应为终态");
                assertTrue(finalState.phase().equals(HelperIpc.PHASE_DONE) || finalState.phase().equals(HelperIpc.PHASE_NO_CHANGES),
                        "本次有本地改动，终态应为 DONE（或 NO_CHANGES），实际 " + finalState.phase());
                assertEquals(HelperIpc.PHASE_DONE, finalState.phase(), "有本地改动并成功推送，终态应为 DONE");
                assertEquals(head(b), remoteHead(fc.bare(), "main"), "同步应已完成：本地=远端");
                assertTrue(hp.process.isAlive(), "helper 应仍在 dwell 窗口内（否则无法处理 ALREADY_DONE；请检查 --tray/--dwell-seconds）");

                // (a) 终态 + helper 存活：写 control cancel → ack ALREADY_DONE（不改 state）
                String reqId = HelperIpc.newRequestId();
                HelperIpc.writeControl(stateDir, key, reqId);
                HelperIpc.Ack ack = waitAck(stateDir, key, 6_000L, a -> reqId.equals(a.requestId()));
                assertNotNull(ack, "dwell 窗口内写 control cancel 应收到 ack");
                log("already-done ack: requestId=" + ack.requestId() + " status=" + ack.status() + " message=" + ack.message());
                assertEquals(reqId, ack.requestId(), "ack.requestId 必须匹配");
                assertEquals("ALREADY_DONE", ack.status(), "同步已完成后到达的取消请求 ack 应为 ALREADY_DONE");
                HelperIpc.State afterAck = HelperIpc.readState(stateDir, key);
                assertNotNull(afterAck);
                assertEquals(HelperIpc.PHASE_DONE, afterAck.phase(), "ALREADY_DONE 不得改终态 phase");
                assertTrue(afterAck.isFinal());
                assertEquals(finalState.localHead(), afterAck.localHead(), "ALREADY_DONE 不得改 localHead");
                assertEquals(finalState.errorCode(), afterAck.errorCode());
                assertFalse(afterAck.cancelRequested(), "已完成时到达的取消不应把 cancelRequested 置真（或至少不得改为 CANCELLED）");

                // (d) 非 cancel action → ack NOT_RUNNING
                Map<String, Object> raw = new LinkedHashMap<>();
                String pauseReq = HelperIpc.newRequestId();
                raw.put("requestId", pauseReq);
                raw.put("action", "pause");
                raw.put("requestedAtMs", System.currentTimeMillis());
                HelperIpc.writeJsonAtomic(HelperIpc.controlFileFor(stateDir, b), raw);
                HelperIpc.Ack nr = waitAck(stateDir, key, 6_000L, a -> pauseReq.equals(a.requestId()));
                assertNotNull(nr, "非 cancel action 应得到 ack");
                log("non-cancel action ack: requestId=" + nr.requestId() + " status=" + nr.status() + " message=" + nr.message());
                assertEquals(pauseReq, nr.requestId());
                assertEquals("NOT_RUNNING", nr.status(), "非 cancel action ack 应为 NOT_RUNNING");

                // 终态仍保持 DONE；远端==本地
                HelperIpc.State stillDone = HelperIpc.readState(stateDir, key);
                assertEquals(HelperIpc.PHASE_DONE, stillDone.phase(), "非 cancel action 不得改终态");
                assertEquals(head(b), remoteHead(fc.bare(), "main"));

                // 等 helper 退出（dwell 结束）
                int exit = awaitExit(hp.process, 30);
                log("helper exit after dwell=" + exit);
                assertEquals(0, exit, "ALREADY_DONE/NOT_RUNNING 不应影响成功退出码");
                String logText = readText(logFile);
                assertTrue(logText.contains("ALREADY_DONE"), "日志应记录 ALREADY_DONE:\n" + logText);
                assertTrue(logText.contains("NOT_RUNNING") || logText.contains("unsupported control action"), "日志应记录非 cancel action 处理:\n" + logText);
                assertTrue(logText.contains("[STAGE=DONE] exitCode=0"), "日志应记录 [STAGE=DONE] exitCode=0:\n" + logText);

                // (c) helper 退出后写 control：无人处理 → 不会出现新 requestId 的 ack（读到的仍是 pauseReq 的旧 ack）
                String lateReq = HelperIpc.newRequestId();
                HelperIpc.writeControl(stateDir, key, lateReq);
                Thread.sleep(1_500L);
                HelperIpc.Ack lateAck = HelperIpc.readAck(stateDir, key);
                if (lateAck != null) {
                    assertNotEquals(lateReq, lateAck.requestId(), "helper 退出后写 control 不应有新 ack（无人处理）");
                }
                HelperIpc.State afterExitState = HelperIpc.readState(stateDir, key);
                assertNotNull(afterExitState);
                assertTrue(afterExitState.isFinal(), "helper 退出后 state 仍应为终态 final=true");
                log("I-04 PASS: ALREADY_DONE ack during dwell, NOT_RUNNING for non-cancel action, state stays DONE, exit 0; post-exit control has no ack (state.final=true, helperPid dead → mod should rely on state)");
            } finally {
                killQuietly(parent);
                killQuietly(hp.process);
            }
        } finally {
            cleanupCase(fc.caseDir(), "slow-receive-pack-ipc.sh");
        }
    }

    // ==================================================================
    // 辅助（自包含，避免与其它验收类共享实现细节）
    // ==================================================================

    private record HelperProc(Process process, Path console, String commandLine) {
    }

    /** 独立 JVM 的 classpath 只含 build/classes/java/main：helper 必须是纯 Java、不依赖 MC/NeoForge。 */
    private static Path mainClassesDir() {
        try {
            Path p = Path.of(SyncService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(p.resolve("dev/savesync/helper/PushHelperMain.class"))) {
                throw new IllegalStateException("未找到 " + MAIN_CLASS + " 编译产物: " + p);
            }
            return p;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("无法定位 main classes 目录", e);
        }
    }

    private static String javaExe() {
        return Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    }

    /** helper 参数：含 --state-dir，可自定义 interval/dwell，后续可 replaceArg 覆盖批次阈值。 */
    private static List<String> args(Path repo, long parentPid, Path bare, Path stateDir, Path logFile, boolean tray,
                                     String intervalSeconds, String dwellSeconds) {
        List<String> a = new ArrayList<>();
        a.add("--repo"); a.add(repo.toAbsolutePath().toString());
        a.add("--parent-pid"); a.add(Long.toString(parentPid));
        a.add("--interval-seconds"); a.add(intervalSeconds);
        a.add("--branch"); a.add("main");
        a.add("--allowed-remote"); a.add(bare.toAbsolutePath().toString());
        a.add("--allow-public-remote-sync"); a.add("false");
        a.add("--token-env"); a.add(TOKEN_ENV);
        a.add("--author-name"); a.add("Acceptance IPC");
        a.add("--author-email"); a.add("ipc@localhost");
        a.add("--chunk-threshold-bytes"); a.add(Long.toString(40L * 1024 * 1024));
        a.add("--chunk-size-bytes"); a.add(Long.toString(20L * 1024 * 1024));
        a.add("--push-batch-bytes"); a.add(Long.toString(32L * 1024 * 1024));
        a.add("--push-batch-max-files"); a.add("50");
        a.add("--exclude"); a.add("custom-cache/");
        a.add("--log-file"); a.add(logFile.toAbsolutePath().toString());
        a.add("--tray"); a.add(Boolean.toString(tray));
        a.add("--dwell-seconds"); a.add(dwellSeconds);
        a.add("--state-dir"); a.add(stateDir.toAbsolutePath().toString());
        return a;
    }

    private static void replaceArg(List<String> args, String flag, String value) {
        int i = args.indexOf(flag);
        if (i < 0 || i + 1 >= args.size()) {
            throw new IllegalArgumentException("缺少参数 " + flag);
        }
        args.set(i + 1, value);
    }

    private static HelperProc startHelper(Path caseDir, List<String> helperArgs, Map<String, String> extraEnv, String canaryForCheck) throws IOException {
        Path console = caseDir.resolve("helper-console.log");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(mainClassesDir().toString());
        cmd.add(MAIN_CLASS);
        cmd.addAll(helperArgs);
        String cmdLine = String.join(" ", cmd);
        if (canaryForCheck != null) {
            assertFalse(cmdLine.contains(canaryForCheck), "helper argv 不得包含 token 值");
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(caseDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(console.toFile());
        Map<String, String> env = pb.environment();
        for (String key : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ASKPASS", "SSH_ASKPASS", TOKEN_ENV}) {
            env.remove(key);
        }
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_ASKPASS", "");
        env.put("LC_ALL", "C");
        env.put("GIT_OPTIONAL_LOCKS", "0");
        if (extraEnv != null) {
            env.putAll(extraEnv);
        }
        Process p = pb.start();
        return new HelperProc(p, console, cmdLine);
    }

    private static Process startDummyParent() throws IOException {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", "Start-Sleep -Seconds 300");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (p.isAlive() && ProcessHandle.of(p.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                return p;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        killQuietly(p);
        throw new IllegalStateException("dummy 父进程未能在 15s 内启动");
    }

    private static void killAndAwaitExit(Process p) throws InterruptedException {
        long pid = p.pid();
        p.destroyForcibly();
        p.waitFor(15, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && !p.isAlive()) {
                return;
            }
            Thread.sleep(100);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "dummy 父进程应已退出");
    }

    private static void killQuietly(Process p) {
        if (p == null) {
            return;
        }
        try {
            if (p.isAlive()) {
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int awaitExit(Process p, long timeoutSeconds) throws InterruptedException {
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            killQuietly(p);
            fail("helper 未在 " + timeoutSeconds + "s 内退出（已强制终止）");
        }
        return p.exitValue();
    }

    private static String readText(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "<读取失败: " + e + ">";
        }
    }

    private interface StatePred {
        boolean test(HelperIpc.State s);
    }

    private interface AckPred {
        boolean test(HelperIpc.Ack a);
    }

    /** 轮询 state 直到满足条件（或超时返回 null）。 */
    private static HelperIpc.State waitState(Path stateDir, String key, long timeoutMs, StatePred pred) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        HelperIpc.State last = null;
        while (System.nanoTime() < deadline) {
            last = HelperIpc.readState(stateDir, key);
            if (last != null && pred.test(last)) {
                return last;
            }
            Thread.sleep(80L);
        }
        return null;
    }

    /** 轮询 ack 直到满足条件（或超时返回 null）。 */
    private static HelperIpc.Ack waitAck(Path stateDir, String key, long timeoutMs, AckPred pred) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        HelperIpc.Ack last = null;
        while (System.nanoTime() < deadline) {
            last = HelperIpc.readAck(stateDir, key);
            if (last != null && pred.test(last)) {
                return last;
            }
            Thread.sleep(80L);
        }
        return null;
    }

    private static void writeLf(Path file, String text) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("写脚本失败: " + file, e);
        }
    }

    /** 清理慢包装孙进程 + 重试删除目录（慢 receive-pack 的 sleep 孙进程可能短暂占住仓库句柄）。 */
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
            // 清理失败不伪造测试结论。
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

    /** 校验 push 记录是连续 fast-forward 链：first.old==base，逐条 old==上一条 new，最后 new==finalHead。 */
    private static void assertPushChain(List<String[]> pushes, String base, String finalHead, String what) {
        assertFalse(pushes.isEmpty(), what + ": push 记录不应为空");
        String expectedOld = base;
        for (int i = 0; i < pushes.size(); i++) {
            String[] p = pushes.get(i);
            assertEquals(3, p.length, what + " 第 " + (i + 1) + " 条 push 记录格式应为 old new ref");
            assertEquals("refs/heads/main", p[2], what + " push 应推 main 分支");
            assertEquals(expectedOld, p[0], what + " 第 " + (i + 1) + " 次 push 的 old 必须等于上一次 new（连续 ff，禁止 force/重写）");
            assertFalse(p[1].matches("0+"), what + " 第 " + (i + 1) + " 次 push 不应创建空对象");
            expectedOld = p[1];
            log(what + " push[" + (i + 1) + "]: " + p[0].substring(0, 8) + " -> " + p[1].substring(0, 8) + " " + p[2]);
        }
        assertEquals(finalHead, expectedOld, what + " 最后一次 push 的 new 应为最终 HEAD");
    }
}
