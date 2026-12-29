package dev.savesync.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 密钥脱敏工具（无状态、线程安全）。
 *
 * <p>两层防护：</p>
 * <ol>
 *   <li><b>精确替换</b>：调用方注册的 token、{@code Base64(username:token)} 等已知密钥，
 *       按长度从长到短替换为 {@code ***}（避免 base64 片段先被部分替换）；</li>
 *   <li><b>模式匹配</b>：即使没有注册，也识别 {@code Authorization: basic/bearer ...}、
 *       {@code GIT_CONFIG_VALUE_*}、{@code extraHeader=...}、URL 内嵌密码、
 *       GitHub token 前缀（{@code ghp_}/{@code github_pat_} 等）并替换为 {@code ***}。</li>
 * </ol>
 *
 * <p>{@link Log#log(String, String)} 与 {@link GitError} 会调用本工具；
 * 原始 Git 输出仅在需要解析时保留在 {@link GitResult} 中。</p>
 */
public final class SecretRedactor {
    /** 替换占位符。 */
    public static final String MASK = "***";

    /** 长度小于该值的“密钥”不参与精确替换，避免误伤普通单词。 */
    private static final int MIN_SECRET_LENGTH = 6;

    /** 识别 HTTP Basic/Bearer/Token 认证头。 */
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)(authorization\\s*:\\s*(?:basic|bearer|token)\\s+)[A-Za-z0-9+/=._~-]+");

    /** 识别 git 配置中的 extraHeader 赋值。 */
    private static final Pattern EXTRA_HEADER = Pattern.compile(
            "(?i)((?:extraheader)\\s*[=:]\\s*)[^\\r\\n]+");

    /** 识别 GIT_CONFIG_VALUE_* 环境变量内容。 */
    private static final Pattern CONFIG_VALUE = Pattern.compile(
            "(?i)(GIT_CONFIG_VALUE_\\d+\\s*[=:]\\s*)[^\\r\\n]+");

    /** 识别 URL 中的密码部分（保留用户名）。 */
    private static final Pattern URL_PASSWORD = Pattern.compile(
            "(?i)(https?://[^/\\s:@]+):([^@\\s/]+)@");

    /** 识别 x-access-token 形式的凭据。 */
    private static final Pattern X_ACCESS_TOKEN = Pattern.compile(
            "(?i)(x-access-token\\s*[=:]\\s*)[^\\s,;]+");

    /** 识别经典 GitHub token 前缀。 */
    private static final Pattern GITHUB_TOKEN = Pattern.compile(
            "\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b");

    /** 识别 fine-grained GitHub token。 */
    private static final Pattern GITHUB_PAT = Pattern.compile(
            "\\bgithub_pat_[A-Za-z0-9_]{20,}\\b");

    /** 工具类禁止实例化。 */
    private SecretRedactor() {
    }

    /**
     * 对文本做模式脱敏（不包含调用方注册的精确密钥）。
     *
     * @param text 原始文本，可为 null
     * @return 脱敏后的文本；null 输入返回 null
     */
    public static String redactPatterns(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = AUTH_HEADER.matcher(text).replaceAll("$1" + MASK);
        result = EXTRA_HEADER.matcher(result).replaceAll("$1" + MASK);
        result = CONFIG_VALUE.matcher(result).replaceAll("$1" + MASK);
        result = URL_PASSWORD.matcher(result).replaceAll("$1:" + MASK + "@");
        result = X_ACCESS_TOKEN.matcher(result).replaceAll("$1" + MASK);
        result = GITHUB_PAT.matcher(result).replaceAll(MASK);
        result = GITHUB_TOKEN.matcher(result).replaceAll(MASK);
        return result;
    }

    /**
     * 对文本做完整脱敏：先精确替换已知密钥，再做模式匹配。
     *
     * @param text    原始文本，可为 null
     * @param secrets 已知密钥集合，可为 null/空
     * @return 脱敏后的文本；null 输入返回 null
     */
    public static String redact(String text, Collection<String> secrets) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        if (secrets != null && !secrets.isEmpty()) {
            List<String> sorted = new ArrayList<>();
            for (String secret : secrets) {
                if (secret != null && secret.length() >= MIN_SECRET_LENGTH) {
                    sorted.add(secret);
                }
            }
            sorted.sort(Comparator.comparingInt(String::length).reversed());
            for (String secret : sorted) {
                result = result.replace(secret, MASK);
            }
        }
        return redactPatterns(result);
    }

    /**
     * 判断文本中是否仍包含任一已知密钥或明显的认证头模式（用于测试与自检）。
     *
     * @param text    待检查文本
     * @param secrets 已知密钥集合
     * @return 若发现泄漏返回 true
     */
    public static boolean containsSecret(String text, Collection<String> secrets) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && secret.length() >= MIN_SECRET_LENGTH && text.contains(secret)) {
                    return true;
                }
            }
        }
        return AUTH_HEADER.matcher(text).find()
                || GITHUB_TOKEN.matcher(text).find()
                || GITHUB_PAT.matcher(text).find()
                || URL_PASSWORD.matcher(text).find();
    }
}
