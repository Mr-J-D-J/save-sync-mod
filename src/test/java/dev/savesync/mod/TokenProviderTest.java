package dev.savesync.mod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * token 安全读取测试：优先级（env → 系统属性 → 文件）、解析规则、存档内拒绝、大小上限、脱敏。
 */
class TokenProviderTest {

    private static final String ENV = "SAVESYNC_GITHUB_TOKEN";

    @TempDir
    Path temp;

    @Test
    void envHasPriorityOverPropertyAndFile() throws IOException {
        Files.writeString(temp.resolve("token.txt"), "tok-file\n", StandardCharsets.UTF_8);
        TokenProvider p = TokenProvider.forTesting(ENV, temp, "token.txt", List.of(),
                Map.of(ENV, "tok-env-secret"), Map.of(TokenProvider.SYSTEM_PROPERTY, "tok-prop-secret"));
        TokenProvider.Resolved r = p.resolve().orElseThrow();
        assertEquals("tok-env-secret", r.token());
        assertEquals(TokenProvider.Source.ENVIRONMENT, r.source());
        assertEquals(ENV, r.location());
        assertEquals("tok-env-secret", p.get());
        String desc = p.describeSource();
        assertTrue(desc.contains("已配置"));
        assertTrue(desc.contains(ENV));
    }

    @Test
    void propertyIsSecondThenFile() throws IOException {
        Files.writeString(temp.resolve("token.txt"), "tok-file-secret\n", StandardCharsets.UTF_8);
        TokenProvider withProp = TokenProvider.forTesting(ENV, temp, "token.txt", List.of(),
                Map.of(ENV, "   "), Map.of(TokenProvider.SYSTEM_PROPERTY, "tok-prop-secret"));
        assertEquals("tok-prop-secret", withProp.resolve().orElseThrow().token());
        assertEquals(TokenProvider.Source.SYSTEM_PROPERTY, withProp.resolve().orElseThrow().source());

        TokenProvider fileOnly = TokenProvider.forTesting(ENV, temp, "token.txt", List.of(),
                Map.of(), Map.of());
        TokenProvider.Resolved r = fileOnly.resolve().orElseThrow();
        assertEquals("tok-file-secret", r.token());
        assertEquals(TokenProvider.Source.FILE, r.source());
        assertEquals(temp.resolve("token.txt").toAbsolutePath().normalize().toString(), r.location());
    }

    @Test
    void fileAllowsBomCommentsBlankLinesAndCrlf() throws IOException {
        Files.writeString(temp.resolve("token.txt"), "\uFEFF# comment\r\n\r\n  tok-with-bom  \r\nsecond-line\r\n",
                StandardCharsets.UTF_8);
        TokenProvider p = TokenProvider.forTesting(ENV, temp, "token.txt", List.of(), Map.of(), Map.of());
        assertEquals("tok-with-bom", p.get());
        assertEquals(ENV, p.envName());
    }

    @Test
    void tokenFileInsideProtectedRootIsRefused() throws IOException {
        Path saves = Files.createDirectories(temp.resolve("saves"));
        Files.writeString(saves.resolve("token.txt"), "tok-inside-save\n", StandardCharsets.UTF_8);
        TokenProvider p = TokenProvider.forTesting(ENV, temp, "saves/token.txt", List.of(saves), Map.of(), Map.of());
        assertTrue(p.resolve().isEmpty());
        assertNull(p.get());
        assertTrue(p.lastWarning().contains("拒绝读取"), p.lastWarning());
        String desc = p.describeSource();
        assertTrue(desc.contains("未配置"), desc);
        assertFalse(desc.contains("tok-inside-save"), desc);
    }

    @Test
    void oversizedMissingEmptyAndMalformedFilesAreRejected() throws IOException {
        Files.writeString(temp.resolve("big.txt"), "a".repeat(TokenProvider.MAX_TOKEN_FILE_BYTES + 1),
                StandardCharsets.UTF_8);
        TokenProvider big = TokenProvider.forTesting(ENV, temp, "big.txt", List.of(), Map.of(), Map.of());
        assertTrue(big.resolve().isEmpty());
        assertTrue(big.lastWarning().contains("超过"), big.lastWarning());

        TokenProvider missing = TokenProvider.forTesting(ENV, temp, "missing.txt", List.of(), Map.of(), Map.of());
        assertTrue(missing.resolve().isEmpty());
        assertTrue(missing.lastWarning().contains("不存在"), missing.lastWarning());

        Files.writeString(temp.resolve("empty.txt"), "# only comments\n\n", StandardCharsets.UTF_8);
        TokenProvider empty = TokenProvider.forTesting(ENV, temp, "empty.txt", List.of(), Map.of(), Map.of());
        assertTrue(empty.resolve().isEmpty());
        assertTrue(empty.lastWarning().contains("为空"), empty.lastWarning());

        Files.writeString(temp.resolve("bad.txt"), "abc def\n", StandardCharsets.UTF_8);
        TokenProvider bad = TokenProvider.forTesting(ENV, temp, "bad.txt", List.of(), Map.of(), Map.of());
        assertTrue(bad.resolve().isEmpty());
        assertTrue(bad.lastWarning().contains("合法 token"), bad.lastWarning());
    }

    @Test
    void nothingConfiguredYieldsEmptyWithoutLeaking() {
        TokenProvider p = TokenProvider.forTesting(ENV, temp, "no-such-file.txt", List.of(), Map.of(), Map.of());
        assertTrue(p.resolve().isEmpty());
        String desc = p.describeSource();
        assertTrue(desc.contains("未配置"), desc);
        assertTrue(desc.contains(ENV), desc);
        assertTrue(desc.contains(TokenProvider.SYSTEM_PROPERTY), desc);
    }

    @Test
    void resolvedToStringAndDescribeSourceNeverContainToken() throws IOException {
        String secret = "ghp_THIS_IS_A_FAKE_SECRET_VALUE_1234567890";
        Files.writeString(temp.resolve("token.txt"), secret + "\n", StandardCharsets.UTF_8);
        TokenProvider p = TokenProvider.forTesting(ENV, temp, "token.txt", List.of(), Map.of(), Map.of());
        TokenProvider.Resolved r = p.resolve().orElseThrow();
        assertNotNull(r);
        assertEquals(secret, r.token());
        assertFalse(r.toString().contains(secret), r.toString());
        assertTrue(r.toString().contains("***"), r.toString());
        assertFalse(p.describeSource().contains(secret), p.describeSource());
        assertFalse(p.lastWarning().contains(secret), p.lastWarning());
    }
}
