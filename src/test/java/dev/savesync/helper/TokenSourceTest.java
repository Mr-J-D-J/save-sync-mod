package dev.savesync.helper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TokenSource} 单测：env 优先、token-file 首个非空非 # 行、UTF-8 BOM/CRLF、缺失/空/超大文件 → null（不抛），
 * 以及 describe 只返回来源不返回 token 值。
 */
class TokenSourceTest {
    private Path dir;

    private Path file(String content) throws IOException {
        if (dir == null) {
            dir = Files.createTempDirectory("savesync-token-test-");
        }
        Path f = dir.resolve("token-" + System.nanoTime() + ".txt");
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return f;
    }

    @AfterEach
    void cleanup() {
        if (dir != null) {
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
                // 忽略。
            }
            dir = null;
        }
    }

    @Test
    void envNonBlankWinsOverFile() throws IOException {
        Path f = file("file-token\n");
        assertEquals("env-token", TokenSource.load(Map.of("MY_ENV", "  env-token \n"), "MY_ENV", f),
                "env 非空（trim 后）优先于 token-file");
        assertEquals("env-token", TokenSource.load(Map.of("MY_ENV", "env-token"), "MY_ENV", null));
    }

    @Test
    void blankOrMissingEnv_fallsBackToFile() throws IOException {
        Path f = file("file-token\n");
        assertEquals("file-token", TokenSource.load(Map.of("MY_ENV", "   "), "MY_ENV", f));
        assertEquals("file-token", TokenSource.load(Map.of(), "MY_ENV", f));
        assertEquals("file-token", TokenSource.load((Map<String, String>) null, "MY_ENV", f));
        // 环境变量里有 BOM/空白也按空处理 → 回退文件。
        assertEquals("file-token", TokenSource.load(Map.of("MY_ENV", "\uFEFF  "), "MY_ENV", f));
    }

    @Test
    void fileFirstNonEmptyNonCommentLine_bomAndCrlfAndSpaces() throws IOException {
        Path f = file("\uFEFF# SaveSync token\r\n\r\n   # another comment\r\n  ghp_FILE_TOKEN_123  \r\nsecond-line-ignored\r\n");
        assertEquals("ghp_FILE_TOKEN_123", TokenSource.loadFromFile(f));
        assertEquals("ghp_FILE_TOKEN_123", TokenSource.load(Map.of(), "ABSENT", f));
        // BOM 只在该行行首；无 BOM 的普通首行。
        assertEquals("tok1", TokenSource.loadFromFile(file("tok1\n")));
        // 行首空白然后 # 仍视为注释行。
        assertEquals("tok2", TokenSource.loadFromFile(file("  # comment\n\t\n tok2 \n")));
    }

    @Test
    void missingEmptyOnlyCommentsOversized_fallBackToNullWithoutThrowing() throws IOException {
        assertNull(TokenSource.loadFromFile(null));
        assertNull(TokenSource.loadFromFile(Path.of("Z:/definitely/not/here/token.txt")));
        assertNull(TokenSource.loadFromFile(file("")));
        assertNull(TokenSource.loadFromFile(file("\uFEFF\n\n# only comments\n   \n")));
        // 超过 64KiB 的文件直接忽略（不读取全部内容）。
        Path big = file("ghp_" + "x".repeat(70 * 1024) + "\n");
        assertNull(TokenSource.loadFromFile(big), "超大 token 文件应被忽略（返回 null）");
        // 文件不可读（目录）→ null，不抛。
        assertNull(TokenSource.loadFromFile(dir));
        // env 缺失 + file 无效 → null（本地 bare 仍可同步；HTTPS 由 core 报 AUTH_MISSING）。
        assertNull(TokenSource.load(Map.of(), "ABSENT", Path.of("Z:/no/such/token.txt")));
    }

    @Test
    void describe_reportsSourceNeverTokenValue() throws IOException {
        String token = "ghp_DESCRIBE_CANARY_0123456789";
        Path f = file(token + "\n");
        assertEquals("none", TokenSource.describe("ABSENT", f, null));
        String fromFile = TokenSource.describe("SAVESYNC_HELPER_ABSENT_ENV_XYZ", f, token);
        assertTrue(fromFile.startsWith("file:"), "文件来源应描述为 file:<path>: " + fromFile);
        assertTrue(fromFile.contains(f.getFileName().toString()));
        assertFalse(fromFile.contains(token), "describe 不得含 token 值");
    }
}
