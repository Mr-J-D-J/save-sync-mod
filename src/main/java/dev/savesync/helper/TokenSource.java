package dev.savesync.helper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * helper 的 token 读取：环境变量优先，其次 token 文件；不记录/不输出 token 值。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>环境变量（{@code --token-env}，默认 {@code SAVESYNC_GITHUB_TOKEN}）非空（trim 后）→ 使用；</li>
 *   <li>否则读取 {@code --token-file}（可不存在）：UTF-8，去 BOM；取第一条 trim 后非空且不以 {@code #}
 *       开头的行；文件为空/不存在/不可读/超过 64 KiB → 返回 null（不报错，本地 bare 仍可同步；HTTPS 由 core
 *       报 {@code AUTH_MISSING}）；</li>
 *   <li>返回 null 表示“未配置”；helper 只把非空值注册到 {@code Log} 脱敏集合，绝不打日志/写 argv。</li>
 * </ul>
 */
public final class TokenSource {
    /** token 文件最大读取字节数（防止误指向超大文件）。 */
    static final int MAX_TOKEN_FILE_BYTES = 64 * 1024;

    private TokenSource() {
    }

    /**
     * 读取 token（环境变量优先，其次文件）。
     *
     * @param envName   环境变量名（非空）
     * @param tokenFile token 文件路径（可 null）
     * @return token 或 null
     */
    public static String load(String envName, Path tokenFile) {
        return load(System.getenv(), envName, tokenFile);
    }

    /**
     * 可测试重载：显式传入环境变量表。
     *
     * @param env       环境变量表
     * @param envName   环境变量名
     * @param tokenFile token 文件（可 null）
     * @return token 或 null
     */
    public static String load(Map<String, String> env, String envName, Path tokenFile) {
        if (env != null && envName != null && !envName.isBlank()) {
            String fromEnv = env.get(envName);
            if (fromEnv != null) {
                String v = fromEnv.replace("\uFEFF", "").trim();
                if (!v.isEmpty()) {
                    return v;
                }
            }
        }
        return loadFromFile(tokenFile);
    }

    /**
     * 仅从 token 文件读取（首条非空非 # 行，BOM 兼容）。
     *
     * @param tokenFile token 文件（可 null）
     * @return token 或 null
     */
    static String loadFromFile(Path tokenFile) {
        if (tokenFile == null) {
            return null;
        }
        try {
            if (!Files.isRegularFile(tokenFile)) {
                return null;
            }
            if (Files.size(tokenFile) > MAX_TOKEN_FILE_BYTES) {
                return null;
            }
            String text = new String(Files.readAllBytes(tokenFile), StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            for (String line : text.split("\\R", -1)) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                return t;
            }
            return null;
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }

    /**
     * 描述 token 来源（不含 token 值），供日志使用。
     *
     * @param envName    环境变量名
     * @param tokenFile  token 文件（可 null）
     * @param token      已读取的 token（null 表示未配置）
     * @return 来源描述，如 {@code env:SAVESYNC_GITHUB_TOKEN} / {@code file:<path>} / {@code none}
     */
    public static String describe(String envName, Path tokenFile, String token) {
        if (token == null) {
            return "none";
        }
        String fromEnv = envName == null ? null : System.getenv(envName);
        if (fromEnv != null && !fromEnv.replace("\uFEFF", "").trim().isEmpty()) {
            return "env:" + envName;
        }
        if (tokenFile != null && Files.isRegularFile(tokenFile)) {
            return "file:" + tokenFile;
        }
        return "unknown";
    }
}
