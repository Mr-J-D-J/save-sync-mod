package dev.savesync.helper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HelperIpc} 纯单测：repoKey 规范化/稳定性、state/control/ack 原子读写往返、字段契约（final 键）、
 * 损坏/缺失容忍、token 等敏感文本在 state/ack message 中被脱敏。
 */
class HelperIpcTest {
    private Path stateDir;

    private Path dir() throws IOException {
        if (stateDir == null) {
            stateDir = Files.createTempDirectory("savesync-helper-ipc-");
        }
        return stateDir;
    }

    @AfterEach
    void cleanup() {
        if (stateDir != null) {
            try (Stream<Path> s = Files.walk(stateDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // 忽略。
                    }
                });
            } catch (IOException ignored) {
                // 忽略。
            }
            stateDir = null;
        }
    }

    private static HelperIpc.State sample(String key, String phase, boolean finalPhase, long updatedAt, String message) {
        return new HelperIpc.State(12345L, 67890L, "E:/saves/World", "World", phase, message, updatedAt, 1700000000000L,
                finalPhase, false, 1700000000123L, 3, 2, 2, 1, 0, "NONE",
                "1111111111111111111111111111111111111111", "2222222222222222222222222222222222222222");
    }

    @Test
    void repoKey_isStable16Hex_andNormalizesDotsSlashesAndCase() throws IOException {
        Path base = dir();
        String key = HelperIpc.repoKey(base);
        assertTrue(key.matches("[0-9a-f]{16}"), "repoKey 应为 16 位小写 hex: " + key);
        // 同一个目录的不同路径写法（. / .. / 尾斜杠）→ 同一 key（路径存在时 realpath 归一）。
        assertEquals(key, HelperIpc.repoKey(base.resolve(".")));
        assertEquals(key, HelperIpc.repoKey(base.resolve("sub/..")));
        assertEquals(key, HelperIpc.repoKey(Path.of(base.toString() + "/")));
        // 正反斜杠：仅在 Windows 上反斜杠是路径分隔符，替换后仍指向同一目录；Linux/macOS 上 '\' 是普通文件名字符，
        // 换成反斜杠会得到一个不同的（通常不存在的）路径 → 该断言只适用于 Windows（与下方 upper/lower 守卫一致）。
        if (HelperIpc.isWindows()) {
            assertEquals(key, HelperIpc.repoKey(Path.of(base.toString().replace('/', '\\'))),
                    "Windows 下正/反斜杠写法应归一为同一仓库 key");
        }
        // 不存在的路径也可计算（回退 normalize），且不同仓库 key 不同。
        Path fake1 = base.resolve("not-exist-a");
        Path fake2 = base.resolve("not-exist-b");
        assertEquals(HelperIpc.repoKey(fake1), HelperIpc.repoKey(fake1));
        assertNotEquals(HelperIpc.repoKey(fake1), HelperIpc.repoKey(fake2));
        // Windows 大小写不敏感：大小写变体同 key；非 Windows 保持大小写敏感。
        String upper = base.toString().replace('\\', '/').toUpperCase(java.util.Locale.ROOT);
        String lower = base.toString().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        if (HelperIpc.isWindows()) {
            assertEquals(HelperIpc.repoKey(Path.of(upper)), HelperIpc.repoKey(Path.of(lower)),
                    "Windows 下大小写变体应映射同一 key");
        }
        // normalizeRepoPath：正斜杠、绝对、无尾斜杠。
        String norm = HelperIpc.normalizeRepoPath(base);
        assertFalse(norm.contains("\\"), "normalizeRepoPath 应统一为正斜杠: " + norm);
        assertFalse(norm.endsWith("/"), "normalizeRepoPath 不应有尾斜杠");
        // helpersDir 约定。
        assertEquals(Path.of(base.toString(), "config", "savesync", "helpers").normalize(), HelperIpc.helpersDir(base));
    }

    @Test
    void stateRoundTrip_fieldsAndFinalKey_andAtomicNoTempLeftovers() throws IOException {
        Path d = dir();
        String key = "0123456789abcdef";
        HelperIpc.State s = sample(key, HelperIpc.PHASE_PUSHING, false, 1700000000999L, "正在推送");
        HelperIpc.writeState(d, key, s);
        HelperIpc.State r = HelperIpc.readState(d, key);
        assertNotNull(r);
        assertEquals(12345L, r.helperPid());
        assertEquals(67890L, r.gamePid());
        assertEquals("E:/saves/World", r.repoPath());
        assertEquals("World", r.repoName());
        assertEquals(HelperIpc.PHASE_PUSHING, r.phase());
        assertEquals("正在推送", r.message());
        assertEquals(1700000000999L, r.updatedAtMs());
        assertEquals(1700000000000L, r.startedAtMs());
        assertFalse(r.finalPhase());
        assertFalse(r.cancelRequested());
        assertFalse(r.isFinal());
        assertEquals(1700000000123L, r.helperStartInstantMs());
        assertEquals(3, r.commitsCreated());
        assertEquals(2, r.batchesPlanned());
        assertEquals(2, r.batchesPushed());
        assertEquals(1, r.pendingPushed());
        assertEquals(0, r.pendingRemaining());
        assertEquals("NONE", r.errorCode());
        assertEquals("1111111111111111111111111111111111111111", r.localHead());
        assertEquals("2222222222222222222222222222222222222222", r.remoteHead());

        // JSON 稳定键名（mod 侧解析契约）：final / helperStartInstantMs / phase ...
        String raw = Files.readString(HelperIpc.stateFile(d, key), StandardCharsets.UTF_8);
        assertTrue(raw.contains("\"final\" : false") || raw.contains("\"final\": false") || raw.contains("\"final\":false")
                || raw.contains("\"final\" :false"), "state JSON 应含 final 布尔键: " + raw);
        for (String k : List.of("helperPid", "gamePid", "repoPath", "repoName", "phase", "message", "updatedAtMs",
                "startedAtMs", "final", "cancelRequested", "helperStartInstantMs", "commitsCreated", "batchesPlanned",
                "batchesPushed", "pendingPushed", "pendingRemaining", "errorCode", "localHead", "remoteHead")) {
            assertTrue(raw.contains("\"" + k + "\""), "state JSON 缺少字段 " + k);
        }

        // 终态覆盖写 + 原子写后无 .tmp 残留。
        HelperIpc.State done = new HelperIpc.State(12345L, 67890L, "E:/saves/World", "World", HelperIpc.PHASE_DONE,
                "已推送", 1700000001000L, 1700000000000L, true, true, 1700000000123L, 4, 3, 3, 1, 0,
                "NONE", null, null);
        HelperIpc.writeState(d, key, done);
        HelperIpc.State r2 = HelperIpc.readState(d, key);
        assertNotNull(r2);
        assertTrue(r2.isFinal());
        assertTrue(r2.finalPhase());
        assertTrue(r2.cancelRequested());
        assertEquals(HelperIpc.PHASE_DONE, r2.phase());
        assertNull(r2.localHead());
        assertNull(r2.remoteHead());
        assertEquals(4, r2.commitsCreated());
        try (Stream<Path> files = Files.list(d)) {
            List<String> names = files.map(p -> p.getFileName().toString()).toList();
            assertTrue(names.stream().noneMatch(n -> n.contains(".tmp-")), "原子写不应残留临时文件: " + names);
            assertEquals(1, names.size(), "只应存在 state 文件: " + names);
        }
        // isFinal 也识别终态 phase 集合（即使 final 标志未置）。
        assertEquals(java.util.Set.of(HelperIpc.PHASE_DONE, HelperIpc.PHASE_NO_CHANGES, HelperIpc.PHASE_CANCELLED,
                HelperIpc.PHASE_FAILED), HelperIpc.FINAL_PHASES);
    }

    @Test
    void controlAndAckRoundTrip_andCorruptOrMissingReturnsNull() throws IOException {
        Path d = dir();
        String key = "fedcba9876543210";
        assertNull(HelperIpc.readState(d, key));
        assertNull(HelperIpc.readControl(d, key));
        assertNull(HelperIpc.readAck(d, key));

        // 模组写 control（requestId 为 null → 自动生成 UUID；显式 requestId 原样）。
        HelperIpc.Control auto = HelperIpc.writeControl(d, key, null);
        assertNotNull(auto.requestId());
        assertDoesNotThrow(() -> UUID.fromString(auto.requestId()));
        assertEquals(HelperIpc.ACTION_CANCEL, auto.action());
        assertTrue(auto.requestedAtMs() > 0);
        HelperIpc.Control got = HelperIpc.readControl(d, key);
        assertNotNull(got);
        assertEquals(auto.requestId(), got.requestId());
        assertEquals("cancel", got.action());
        assertEquals(auto.requestedAtMs(), got.requestedAtMs());

        String rid = "req-" + UUID.randomUUID();
        HelperIpc.writeControl(d, key, rid);
        assertEquals(rid, HelperIpc.readControl(d, key).requestId());

        // helper 写 ack（message 脱敏）。
        HelperIpc.writeAck(d, key, new HelperIpc.Ack(rid, HelperIpc.ACK_CANCELLED,
                "已取消；Authorization: Basic dXNlcjpwYXNz 不应出现", 1700000002000L));
        HelperIpc.Ack ack = HelperIpc.readAck(d, key);
        assertNotNull(ack);
        assertEquals(rid, ack.requestId());
        assertEquals("CANCELLED", ack.status());
        assertEquals(1700000002000L, ack.updatedAtMs());
        assertFalse(ack.message().contains("dXNlcjpwYXNz"), "ack.message 中 Base64 凭据应被脱敏: " + ack.message());
        String ackRaw = Files.readString(HelperIpc.ackFile(d, key), StandardCharsets.UTF_8);
        for (String k : List.of("requestId", "status", "message", "updatedAtMs")) {
            assertTrue(ackRaw.contains("\"" + k + "\""), "ack JSON 缺少字段 " + k);
        }
        // 所有 ack 状态都是合法契约值。
        for (String status : List.of(HelperIpc.ACK_CANCELLED, HelperIpc.ACK_ALREADY_DONE, HelperIpc.ACK_NOT_RUNNING,
                HelperIpc.ACK_CANCEL_FAILED)) {
            HelperIpc.writeAck(d, key, new HelperIpc.Ack(rid, status, "m", 1L));
            assertEquals(status, HelperIpc.readAck(d, key).status());
        }

        // 损坏/半截文件 → null（不抛），不得影响调用方。
        Files.writeString(HelperIpc.stateFile(d, key), "{not-json", StandardCharsets.UTF_8);
        Files.writeString(HelperIpc.controlFile(d, key), "{\"requestId\": 5}", StandardCharsets.UTF_8);
        Files.writeString(HelperIpc.ackFile(d, key), "[]", StandardCharsets.UTF_8);
        assertNull(HelperIpc.readState(d, key));
        assertNull(HelperIpc.readControl(d, key));
        assertNull(HelperIpc.readAck(d, key));
    }

    @Test
    void stateAndAckMessages_sanitizeTokensAndSecrets() throws IOException {
        Path d = dir();
        String key = "aaaabbbbccccdddd";
        String fakeToken = "ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        String fakeBasic = "dXNlcjpzZWNyZXQ=";
        // 普通文本放在最前：GIT_CONFIG_VALUE_* 模式按契约会吞掉该行其余内容（保守脱敏），故普通文本前置仍应保留。
        String msg = "普通中文消息 token=" + fakeToken + " Authorization: basic " + fakeBasic
                + " GIT_CONFIG_VALUE_0=" + fakeBasic;
        HelperIpc.writeState(d, key, sample(key, HelperIpc.PHASE_FAILED, true, 1L, msg));
        HelperIpc.State r = HelperIpc.readState(d, key);
        assertNotNull(r);
        assertFalse(r.message().contains(fakeToken), "state.message 不得含 token 原文: " + r.message());
        assertFalse(r.message().contains(fakeBasic), "state.message 不得含 Base64 凭据: " + r.message());
        assertTrue(r.message().contains("普通中文消息"), "前置的非敏感文本应保留: " + r.message());
        String raw = Files.readString(HelperIpc.stateFile(d, key), StandardCharsets.UTF_8);
        assertFalse(raw.contains(fakeToken) || raw.contains(fakeBasic), "state 文件原文不得含凭据");

        HelperIpc.writeAck(d, key, new HelperIpc.Ack("r1", HelperIpc.ACK_CANCELLED,
                "token=" + fakeToken + " 已取消", 1L));
        String ackRaw = Files.readString(HelperIpc.ackFile(d, key), StandardCharsets.UTF_8);
        assertFalse(ackRaw.contains(fakeToken), "ack 文件不得含 token");
        assertTrue(HelperIpc.readAck(d, key).message().contains("已取消"));
    }

    @Test
    void requestIdHelper_generatesUniqueNonBlankIds() {
        String a = HelperIpc.newRequestId();
        String b = HelperIpc.newRequestId();
        assertNotNull(a);
        assertFalse(a.isBlank());
        assertNotEquals(a, b);
    }
}
