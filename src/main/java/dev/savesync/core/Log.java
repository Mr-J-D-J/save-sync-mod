package dev.savesync.core;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 同步核心的日志与时间工具（不依赖 Minecraft / 日志框架）。
 *
 * <p>所有日志统一形如 {@code [TAG] message}，在交给 sink 之前必然经过
 * {@link #redact(String)} 脱敏：已注册的 token、{@code Base64(username:token)}、
 * {@code Authorization: basic ...}、{@code GIT_CONFIG_VALUE_*} 等都会被替换为
 * {@code ***}。模组可以通过 {@link #setSink(Consumer)} 把日志接到自己的日志文件/
 * 聊天栏/调试界面；默认输出到标准输出并立即 flush。</p>
 *
 * <p>并发：可在任意后台线程调用。sink 由调用方保证线程安全（或自行加锁）。</p>
 */
public final class Log {
    /** UTC ISO-8601 时间格式化器（秒精度，带 Z 后缀）。 */
    private static final DateTimeFormatter UTC_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    /** 适合用于 stash 名称/备份目录的紧凑 UTC 时间格式（无冒号/横线）。 */
    private static final DateTimeFormatter STAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    /** 错误消息统一截断长度上限（字符数），避免把整段 Git 输出带出（CONTRACT §3.3）。 */
    public static final int MAX_ERROR_MESSAGE_CHARS = 2000;

    /** 已注册的精确密钥集合（仅保存在内存，用于日志/异常脱敏）。 */
    private static final Set<String> SECRETS = ConcurrentHashMap.newKeySet();

    /** 默认 sink：标准输出，逐行 flush。 */
    private static final Consumer<String> DEFAULT_SINK = line -> {
        System.out.println(line);
        System.out.flush();
    };

    /** 当前 sink；允许运行时替换（例如测试捕获日志）。 */
    private static volatile Consumer<String> sink = DEFAULT_SINK;

    /** 工具类禁止实例化。 */
    private Log() {
    }

    /**
     * 注册一个需要在日志/异常信息中脱敏的密钥（例如 token 或 Basic 认证值）。
     *
     * <p>仅保存在进程内存中，不写盘。长度小于 6 或为 null/空的值会被忽略。</p>
     *
     * @param secret 密钥原文，可为 null
     */
    public static void registerSecret(String secret) {
        if (secret != null && secret.length() >= 6) {
            SECRETS.add(secret);
        }
    }

    /**
     * 返回当前已注册的密钥快照（仅供脱敏与自检使用，禁止打印）。
     *
     * @return 不可变副本
     */
    public static Set<String> registeredSecrets() {
        return Set.copyOf(SECRETS);
    }

    /**
     * 清空已注册的密钥（供测试隔离使用；生产代码通常无需调用）。
     */
    public static void clearSecrets() {
        SECRETS.clear();
    }

    /**
     * 对任意文本做完整脱敏（已注册密钥 + 模式匹配）。可安全用于异常消息、日志与 UI。
     *
     * @param text 原始文本，可为 null
     * @return 脱敏后的文本
     */
    public static String redact(String text) {
        return SecretRedactor.redact(text, SECRETS);
    }

    /**
     * {@link #redact(String)} 的别名（CONTRACT §3.5/§6.3 统一称“sanitize”）。
     *
     * @param text 原始文本，可为 null
     * @return 脱敏后的文本
     */
    public static String sanitize(String text) {
        return redact(text);
    }

    /**
     * 截断过长文本，尾部追加省略标记（错误消息长度上限见 {@link #MAX_ERROR_MESSAGE_CHARS}）。
     *
     * @param text      文本，可为 null
     * @param maxChars  最大长度（&lt; 1 时原样返回）
     * @return 截断后的文本
     */
    public static String truncate(String text, int maxChars) {
        if (text == null || maxChars < 1 || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, Math.max(0, maxChars - 3)) + "...";
    }

    /**
     * 设置日志接收器。入参已经脱敏；实现必须线程安全，且不得把内容写回密钥。
     *
     * @param newSink 新的 sink，传 null 等价于恢复默认标准输出
     */
    public static void setSink(Consumer<String> newSink) {
        sink = newSink == null ? DEFAULT_SINK : newSink;
    }

    /**
     * 恢复默认日志接收器（标准输出）。
     */
    public static void resetSink() {
        sink = DEFAULT_SINK;
    }

    /**
     * 输出一行带标签的日志（自动脱敏、立即交给 sink）。
     *
     * @param tag     日志标签，例如 STARTUP / END / CHUNK / PUSH_BATCH / SYNC
     * @param message 日志内容（可包含敏感文本，会先脱敏）
     */
    public static void log(String tag, String message) {
        String line = "[" + tag + "] " + (message == null ? "" : message);
        String safe = redact(line);
        Consumer<String> current = sink;
        try {
            current.accept(safe);
        } catch (RuntimeException ignored) {
            // sink 自身异常不得中断同步流程；必要时调用方自行记录。
        }
    }

    /**
     * 返回当前 UTC 时间的 ISO-8601 字符串。
     *
     * @return 形如 2026-12-29T09:00:00Z 的时间字符串
     */
    public static String utcNow() {
        return UTC_FORMAT.format(Instant.now());
    }

    /**
     * 返回紧凑的 UTC 时间戳（用于 stash 消息、一次性备份目录名）。
     *
     * @return 形如 20261229T090000Z 的时间字符串
     */
    public static String utcStamp() {
        return STAMP_FORMAT.format(Instant.now());
    }
}
