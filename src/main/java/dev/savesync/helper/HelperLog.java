package dev.savesync.helper;

import dev.savesync.core.Log;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * helper 的线程安全日志：追加写入 {@code --log-file}（UTF-8）并镜像到控制台。
 *
 * <p>行格式：{@code [2026-12-30T05:12:34Z] [INFO] [STAGE=WAIT] message}（无 stage 时省略
 * {@code [STAGE=...]}）；核心 {@link Log} 输出经 {@link #coreLine(String)} 以 {@code [CORE]} 前缀汇入。
 * 所有文本在写出前经 {@link Log#sanitize(String)} 脱敏（token / Authorization / Base64 凭据等不会落盘）。</p>
 */
public final class HelperLog {
    private final BufferedWriter file;
    private final PrintStream console;
    private final Object lock = new Object();
    private volatile boolean closed = false;

    /**
     * 打开日志。
     *
     * @param logFile 日志文件（可 null = 仅控制台）
     * @param console 控制台镜像（非 null 时同时输出）
     * @throws IOException 日志文件无法创建/打开时（主类按配置错误处理）
     */
    public HelperLog(Path logFile, PrintStream console) throws IOException {
        this.console = console;
        if (logFile != null) {
            if (logFile.getParent() != null) {
                Files.createDirectories(logFile.getParent());
            }
            this.file = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } else {
            this.file = null;
        }
    }

    /**
     * 当前 UTC 时间 ISO-8601（秒精度）。
     *
     * @return 时间戳
     */
    static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /**
     * 写一行。
     *
     * @param level   INFO/WARN/ERROR
     * @param stage   阶段标记（可 null）
     * @param message 内容（可含敏感文本，会脱敏）
     */
    public void log(String level, String stage, String message) {
        String safe = Log.sanitize(message == null ? "" : message);
        String head = "[" + now() + "] [" + level + "]" + (stage == null || stage.isEmpty() ? "" : " [STAGE=" + stage + "]") + " ";
        String[] lines = safe.split("\\R", -1);
        synchronized (lock) {
            if (closed) {
                return;
            }
            for (String line : lines) {
                writeLine(head + line);
            }
        }
    }

    /** INFO + 可选 stage。 */
    public void info(String stage, String message) {
        log("INFO", stage, message);
    }

    /** WARN + 可选 stage。 */
    public void warn(String stage, String message) {
        log("WARN", stage, message);
    }

    /** ERROR + 可选 stage。 */
    public void error(String stage, String message) {
        log("ERROR", stage, message);
    }

    /**
     * 转储一行核心 {@link Log} 输出（已由 Log 脱敏一次；这里再经 sanitize 防御）。
     *
     * @param line 核心日志行（如 {@code [STARTUP] fetch ...}）
     */
    public void coreLine(String line) {
        String safe = Log.sanitize(line == null ? "" : line);
        synchronized (lock) {
            if (closed) {
                return;
            }
            for (String l : safe.split("\\R", -1)) {
                writeLine("[" + now() + "] [CORE] " + l);
            }
        }
    }

    private void writeLine(String line) {
        if (file != null) {
            try {
                file.write(line);
                file.newLine();
                file.flush();
            } catch (IOException ignored) {
                // 日志写失败不得影响同步；继续尝试控制台。
            }
        }
        if (console != null) {
            try {
                console.println(line);
                console.flush();
            } catch (RuntimeException ignored) {
                // 控制台关闭/不可写时忽略。
            }
        }
    }

    /** 刷盘并关闭日志文件（幂等）。 */
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            if (file != null) {
                try {
                    file.flush();
                    file.close();
                } catch (IOException ignored) {
                    // 忽略关闭异常。
                }
            }
        }
    }

    /**
     * 供测试/调用方读取的固定阶段名列表（仅文档用途）。
     *
     * @return 阶段名
     */
    public static List<String> stages() {
        return List.of("WAIT", "GAME_EXITED", "SYNC_BEGIN", "SYNC_DONE", "SYNC_OK", "SYNC_FAILED", "DWELL", "DONE");
    }
}
