package dev.savesync.archive;

import dev.savesync.core.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 归档 worker 的 git 子进程执行器：超时/中断时强杀整棵进程树；token 只经环境变量注入
 * （{@code GIT_CONFIG_COUNT/GIT_CONFIG_KEY_0/GIT_CONFIG_VALUE_0=http.https://github.com/.extraHeader}），
 * 绝不进 argv/日志/state。用于 archive 的全部 git 操作（fetch/ls-remote/plumbing/push/clone/reset）。
 */
final class ArchiveGit {
    /** token（可 null；仅内存；注册到 Log secret 脱敏）。 */
    private final String token;

    /**
     * 构造。
     *
     * @param token GitHub token（可 null）
     */
    ArchiveGit(String token) {
        this.token = token;
        if (token != null && !token.isBlank()) {
            Log.registerSecret(token);
        }
    }

    /** 执行结果。 */
    static final class Result {
        final int exit;
        final String stdout;
        final String stderr;

        Result(int exit, String stdout, String stderr) {
            this.exit = exit;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        String out() {
            return stdout.trim();
        }

        String errTrim() {
            return stderr.trim();
        }

        String brief() {
            String s = errTrim().isEmpty() ? out() : errTrim();
            String one = s.replaceAll("\\s+", " ").trim();
            return Log.truncate(Log.sanitize(one), 220);
        }
    }

    /**
     * 运行 git。非零退出不抛（返回 Result）；超时抛 {@link ArchiveTimeoutException}；启动/IO 失败抛 {@link ArchiveTransientException}。
     *
     * @param cwd        工作目录（repo）
     * @param timeoutSec 超时秒（≤0 → 86400）
     * @param extraEnv   额外环境变量（可 null；如 GIT_INDEX_FILE/GIT_AUTHOR_DATE）
     * @param stdin      写入 stdin 的文本（可 null）
     * @param network    是否网络操作（true 时注入 token 认证 env）
     * @param args       git 参数（不含 git 本身）
     * @return 结果
     * @throws ArchiveException 超时/启动失败
     */
    Result run(Path cwd, int timeoutSec, Map<String, String> extraEnv, String stdin, boolean network, String... args)
            throws ArchiveException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        for (String a : args) {
            cmd.add(a);
        }
        Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd.toFile());
            Map<String, String> env = pb.environment();
            for (String k : new String[]{"GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR", "GIT_OBJECT_DIRECTORY",
                    "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_QUARANTINE_PATH", "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0",
                    "GIT_CONFIG_VALUE_0", "GIT_CONFIG_KEY_1", "GIT_CONFIG_VALUE_1", "GIT_ASKPASS", "SSH_ASKPASS",
                    "GIT_AUTHOR_NAME", "GIT_AUTHOR_EMAIL", "GIT_COMMITTER_NAME", "GIT_COMMITTER_EMAIL",
                    "GIT_AUTHOR_DATE", "GIT_COMMITTER_DATE"}) {
                env.remove(k);
            }
            env.put("GIT_TERMINAL_PROMPT", "0");
            env.put("GCM_INTERACTIVE", "never");
            env.put("GIT_ASKPASS", "");
            env.put("LC_ALL", "C");
            env.put("GIT_OPTIONAL_LOCKS", "0");
            if (network && token != null && !token.isBlank()) {
                String basic = Base64.getEncoder().encodeToString(("x-access-token:" + token).getBytes(StandardCharsets.UTF_8));
                env.put("GIT_CONFIG_COUNT", "1");
                env.put("GIT_CONFIG_KEY_0", "http.https://github.com/.extraHeader");
                env.put("GIT_CONFIG_VALUE_0", "AUTHORIZATION: basic " + basic);
            }
            if (extraEnv != null) {
                for (Map.Entry<String, String> e : extraEnv.entrySet()) {
                    if (e.getValue() == null) {
                        env.remove(e.getKey());
                    } else {
                        env.put(e.getKey(), e.getValue());
                    }
                }
            }
            p = pb.start();
        } catch (IOException ex) {
            throw new ArchiveTransientException("无法启动 git 子进程: " + Log.truncate(Log.sanitize(String.valueOf(ex.getMessage())), 160), ex);
        }
        try {
            if (stdin != null) {
                try {
                    p.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
                    p.getOutputStream().flush();
                } catch (IOException ignored) {
                    // 子进程可能提前关闭 stdin；由退出码/错误输出判定。
                }
            }
            try {
                p.getOutputStream().close();
            } catch (IOException ignored) {
                // 忽略。
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread to = new Thread(() -> drain(p.getInputStream(), out), "archive-git-out");
            Thread te = new Thread(() -> drain(p.getErrorStream(), err), "archive-git-err");
            to.setDaemon(true);
            te.setDaemon(true);
            to.start();
            te.start();
            int limit = timeoutSec <= 0 ? 86400 : timeoutSec;
            boolean done;
            try {
                done = p.waitFor(limit, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                destroyTree(p);
                throw new ArchiveTimeoutException("git " + String.join(" ", args) + " 被中断");
            }
            if (!done) {
                destroyTree(p);
                try {
                    to.join(1500);
                    te.join(1500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                throw new ArchiveTimeoutException("git " + String.join(" ", args) + " 超时（" + limit + "s）");
            }
            try {
                to.join(5000);
                te.join(5000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            try {
                p.getErrorStream().close();
                p.getInputStream().close();
            } catch (IOException ignored) {
                // 忽略。
            }
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream out) {
        try (InputStream i = in) {
            byte[] b = new byte[8192];
            int n;
            while ((n = i.read(b)) != -1) {
                out.write(b, 0, n);
            }
        } catch (IOException ignored) {
            // 忽略。
        }
    }

    /** 强杀 git 及其后代进程树（先快照后代→杀后代→杀父→有界等待 ≤5s）。 */
    static void destroyTree(Process p) {
        List<ProcessHandle> seen = new ArrayList<>();
        try {
            for (int round = 0; round < 3; round++) {
                List<ProcessHandle> snap = new ArrayList<>();
                try {
                    p.descendants().forEach(snap::add);
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
                boolean added = false;
                for (ProcessHandle h : snap) {
                    if (!seen.contains(h)) {
                        seen.add(h);
                        added = true;
                    }
                }
                for (int i = snap.size() - 1; i >= 0; i--) {
                    try {
                        snap.get(i).destroyForcibly();
                    } catch (RuntimeException ignored) {
                        // 忽略。
                    }
                }
                try {
                    p.destroyForcibly();
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
                if (!added && !p.isAlive()) {
                    break;
                }
                try {
                    p.waitFor(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                boolean any = p.isAlive();
                for (ProcessHandle h : seen) {
                    if (h.isAlive()) {
                        any = true;
                        try {
                            h.destroyForcibly();
                        } catch (RuntimeException ignored) {
                            // 忽略。
                        }
                    }
                }
                if (!any) {
                    return;
                }
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }

    /** 便捷：非零抛硬 ArchiveException。 */
    Result must(Path cwd, int timeoutSec, Map<String, String> extraEnv, String stdin, boolean network, String... args)
            throws ArchiveException {
        Result r = run(cwd, timeoutSec, extraEnv, stdin, network, args);
        if (r.exit != 0) {
            throw new ArchiveException("git " + String.join(" ", args) + " 失败（exit=" + r.exit + "）: " + r.brief());
        }
        return r;
    }

    /** 便捷：网络操作非零 → {@link ArchiveTransientException}（保持 active 可续跑）。 */
    Result net(Path cwd, int timeoutSec, Map<String, String> extraEnv, String stdin, String... args)
            throws ArchiveException {
        Result r = run(cwd, timeoutSec, extraEnv, stdin, true, args);
        if (r.exit != 0) {
            throw new ArchiveTransientException("远端 git 操作失败（exit=" + r.exit + "）: git " + String.join(" ", args)
                    + " → " + r.brief());
        }
        return r;
    }

    /** 便捷：网络只读查询（失败返回 null 而不抛）。 */
    Result netQuiet(Path cwd, int timeoutSec, String... args) {
        try {
            return run(cwd, timeoutSec, null, null, true, args);
        } catch (ArchiveException ex) {
            return new Result(-1, "", ex.getMessage());
        }
    }

    /** 创建空环境 map。 */
    static Map<String, String> env(Object... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1] == null ? null : String.valueOf(kv[i + 1]));
        }
        return m;
    }
}
