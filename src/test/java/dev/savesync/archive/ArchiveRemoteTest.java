package dev.savesync.archive;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T15 归档重开：{@link ArchiveRemote} 的本地 bare 读取（git ls-remote + git show，不 fetch 全仓）、
 * GitHub REST API 读取（JDK HttpServer mock；不触网）、URL 解析、seq 解析（Linux/Windows 可移植）。
 */
class ArchiveRemoteTest {
    private static void git(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败: " + out);
        }
    }

    @Test
    void readLocalSeq_missingInvalidAndValid() throws Exception {
        Path d = Files.createTempDirectory("archive-seq-");
        try {
            assertEquals(0, ArchiveRemote.readLocalSeq(d), "缺失→0");
            Files.writeString(d.resolve(ArchiveNaming.SEQ_FILE), "7\n", StandardCharsets.UTF_8);
            assertEquals(7, ArchiveRemote.readLocalSeq(d));
            Files.writeString(d.resolve(ArchiveNaming.SEQ_FILE), " 42 ", StandardCharsets.UTF_8);
            assertEquals(42, ArchiveRemote.readLocalSeq(d));
            Files.writeString(d.resolve(ArchiveNaming.SEQ_FILE), "abc\n", StandardCharsets.UTF_8);
            assertEquals(0, ArchiveRemote.readLocalSeq(d), "非法→0");
            Files.writeString(d.resolve(ArchiveNaming.SEQ_FILE), "-3\n", StandardCharsets.UTF_8);
            assertEquals(0, ArchiveRemote.readLocalSeq(d), "负数→0");
            Files.writeString(d.resolve(ArchiveNaming.SEQ_FILE), "\uFEFF1\r\n", StandardCharsets.UTF_8);
            assertEquals(1, ArchiveRemote.readLocalSeq(d), "BOM/CRLF 容忍");
            assertEquals(0, ArchiveRemote.readLocalSeq(null));
        } finally {
            deleteTree(d);
        }
    }

    @Test
    void parseGitHub_variants() {
        assertArrayEquals(new String[]{"Mr-J-D-J", "Structure-1"}, ArchiveRemote.parseGitHub("https://github.com/Mr-J-D-J/Structure-1.git"));
        assertArrayEquals(new String[]{"Mr-J-D-J", "Structure-1"}, ArchiveRemote.parseGitHub("https://github.com/Mr-J-D-J/Structure-1"));
        assertArrayEquals(new String[]{"o", "r"}, ArchiveRemote.parseGitHub("git@github.com:o/r.git"));
        assertArrayEquals(new String[]{"o", "r"}, ArchiveRemote.parseGitHub("ssh://git@github.com/o/r.git"));
        assertArrayEquals(new String[]{"o", "r"}, ArchiveRemote.parseGitHub("https://user:pass@github.com/o/r.git"));
        assertArrayEquals(new String[]{"o", "r"}, ArchiveRemote.parseGitHub("https://www.github.com/o/r/"));
        assertNull(ArchiveRemote.parseGitHub("https://gitee.com/o/r.git"));
        assertNull(ArchiveRemote.parseGitHub("git@gitlab.com:o/r.git"));
        assertNull(ArchiveRemote.parseGitHub("C:\\saves\\World"));
        assertNull(ArchiveRemote.parseGitHub(null));
    }

    @Test
    void localBare_readMainShaAndSeq_withoutFetch(@TempDir Path root) throws Exception {
        Path bare = root.resolve("remote.git");
        Path work = root.resolve("work");
        Files.createDirectories(bare);
        Files.createDirectories(work);
        git(bare, "init", "--bare", "-b", "main");
        git(work, "init", "-b", "main");
        git(work, "config", "user.name", "SaveSync");
        git(work, "config", "user.email", "savesync@example.invalid");
        git(work, "config", "core.autocrlf", "false");
        Files.writeString(work.resolve(ArchiveNaming.SEQ_FILE), "4\n", StandardCharsets.UTF_8);
        Files.writeString(work.resolve("a.txt"), "a\n", StandardCharsets.UTF_8);
        git(work, "add", "-A");
        git(work, "commit", "-m", "seed");
        git(work, "remote", "add", "origin", bare.toString());
        git(work, "push", "-u", "origin", "main");
        String head1 = gitOut(work, "rev-parse", "HEAD").trim();

        // 本地仓库 origin=bare：read 应通过 ls-remote + bare show 得到 mainSha/seq（不 fetch：本地无 origin/main 也可）。
        ArchiveRemote.RemoteInfo info = ArchiveRemote.read(work, "main", null, "http://127.0.0.1:1");
        assertEquals(head1, info.mainSha);
        assertEquals(4, info.seq);
        assertTrue(info.seqPresent);

        // 远端更新 seq=8 → info 跟随远端（ls-remote 取新 SHA）
        Files.writeString(work.resolve(ArchiveNaming.SEQ_FILE), "8\n", StandardCharsets.UTF_8);
        git(work, "add", "-A");
        git(work, "commit", "-m", "bump seq");
        git(work, "push", "origin", "main");
        String head2 = gitOut(work, "rev-parse", "HEAD").trim();
        ArchiveRemote.RemoteInfo info2 = ArchiveRemote.read(work, "main", null);
        assertEquals(head2, info2.mainSha);
        assertEquals(8, info2.seq);
        assertTrue(info2.seqPresent);

        // 删除 seq 文件 → seq=0, seqPresent=false
        Files.delete(work.resolve(ArchiveNaming.SEQ_FILE));
        git(work, "add", "-A");
        git(work, "commit", "-m", "drop seq");
        git(work, "push", "origin", "main");
        ArchiveRemote.RemoteInfo info3 = ArchiveRemote.read(work, "main", null);
        assertEquals(0, info3.seq);
        assertFalse(info3.seqPresent, "无 seq 文件 → seqPresent=false");

        // seq 非法 → seq=0, seqPresent=true
        Files.writeString(work.resolve(ArchiveNaming.SEQ_FILE), "not-a-number\n", StandardCharsets.UTF_8);
        git(work, "add", "-A");
        git(work, "commit", "-m", "bad seq");
        git(work, "push", "origin", "main");
        ArchiveRemote.RemoteInfo info4 = ArchiveRemote.read(work, "main", null);
        assertEquals(0, info4.seq);
        assertTrue(info4.seqPresent, "文件存在但非法 → seqPresent=true");

        // 分支不存在 / 无 origin → ArchiveException（中文）
        ArchiveException e1 = assertThrows(ArchiveException.class, () -> ArchiveRemote.read(work, "no-such-branch", null));
        assertTrue(e1.getMessage().contains("分支"), e1.getMessage());
        Path plain = root.resolve("plain");
        Files.createDirectories(plain);
        ArchiveException e2 = assertThrows(ArchiveException.class, () -> ArchiveRemote.read(plain, "main", null));
        assertTrue(e2.getMessage().contains("origin"), e2.getMessage());
        deleteTree(root);
    }

    private static String gitOut(Path cwd, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        return out;
    }

    @Test
    void githubApi_readsRefAndSeq_andTokenHeader_usingMock() throws Exception {
        String sha = "abcdef0123456789abcdef0123456789abcdef01";
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> seqMode = new AtomicReference<>("ok");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String body;
            int code;
            if (path.equals("/repos/o/r/git/ref/heads/main")) {
                code = 200;
                body = "{\"ref\":\"refs/heads/main\",\"object\":{\"sha\":\"" + sha + "\",\"type\":\"commit\"}}";
            } else if (path.equals("/repos/o/r/contents/" + ArchiveNaming.SEQ_FILE)) {
                if ("404".equals(seqMode.get())) {
                    code = 404;
                    body = "{\"message\":\"Not Found\"}";
                } else if ("401".equals(seqMode.get())) {
                    code = 401;
                    body = "{\"message\":\"Bad credentials\"}";
                } else {
                    code = 200;
                    body = "6\n";
                }
            } else if (path.equals("/repos/o/r/git/ref/heads/missing")) {
                code = 404;
                body = "{\"message\":\"Not Found\"}";
            } else {
                code = 404;
                body = "{}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mock-read");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        Path root = Files.createTempDirectory("archive-remote-mock-");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Path repo = root.resolve("repo");
            Files.createDirectories(repo.resolve(".git"));
            git(repo, "init", "-b", "main");
            git(repo, "config", "user.name", "SaveSync");
            git(repo, "config", "user.email", "savesync@example.invalid");
            Files.writeString(repo.resolve("x.txt"), "x\n", StandardCharsets.UTF_8);
            git(repo, "add", "-A");
            git(repo, "commit", "-m", "x");
            git(repo, "remote", "add", "origin", "https://github.com/o/r.git");
            Path tokenFile = root.resolve("token.txt");
            Files.writeString(tokenFile, "\uFEFF# comment\nghp_TestTokenForMock0123456789\n", StandardCharsets.UTF_8);

            ArchiveRemote.RemoteInfo info = ArchiveRemote.read(repo, "main", tokenFile.toString(), base);
            assertEquals(sha, info.mainSha);
            assertEquals(6, info.seq);
            assertTrue(info.seqPresent);
            assertEquals("Bearer ghp_TestTokenForMock0123456789", auth.get(), "token 只经 Authorization 头发送（BOM/注释/空行容忍）");

            // 404 seq → seq=0, seqPresent=false（不抛）
            seqMode.set("404");
            ArchiveRemote.RemoteInfo none = ArchiveRemote.read(repo, "main", null, base);
            assertEquals(sha, none.mainSha);
            assertEquals(0, none.seq);
            assertFalse(none.seqPresent);
            assertNull(auth.get(), "无 token 时不发 Authorization");

            // 401 → ArchiveException（中文）
            seqMode.set("401");
            ArchiveException e = assertThrows(ArchiveException.class, () -> ArchiveRemote.read(repo, "main", tokenFile.toString(), base));
            assertTrue(e.getMessage().contains("认证"), e.getMessage());
            // 分支 404 → ArchiveException
            seqMode.set("ok");
            ArchiveException e2 = assertThrows(ArchiveException.class, () -> ArchiveRemote.read(repo, "missing", null, base));
            assertTrue(e2.getMessage().contains("分支不存在"), e2.getMessage());
        } finally {
            server.stop(0);
            deleteTree(root);
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            List<Path> all = new ArrayList<>();
            s.forEach(all::add);
            for (int i = all.size() - 1; i >= 0; i--) {
                try {
                    all.get(i).toFile().setWritable(true);
                    Files.deleteIfExists(all.get(i));
                } catch (IOException ignored) {
                    // 忽略。
                }
            }
        } catch (IOException ignored) {
            // 忽略。
        }
    }
}
