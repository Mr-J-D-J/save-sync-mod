package dev.savesync.helper;

import dev.savesync.core.Log;

import java.awt.Color;
import java.awt.EventQueue;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;

/**
 * 桌面右下角系统托盘通知（{@link SystemTray} + 自绘图标 + {@link TrayIcon#displayMessage}），零外部依赖。
 *
 * <p><b>降级原则</b>：{@code --tray false}、headless、系统不支持托盘、初始化/显示异常等任何情况都只记录
 * {@code traySupported=false}（或相应 warning）并回退为“日志通知”；<b>绝不影响同步结果与退出码</b>，
 * 不抛出异常给主流程。</p>
 *
 * <p>通知文案在写出前经 {@link Log#sanitize(String)} 脱敏并截断（标题 ≤ 60、正文 ≤ 240 字符）。</p>
 */
public final class TrayNotifier {
    /** 通知级别。 */
    public enum Level {
        /** 普通信息。 */
        INFO,
        /** 警告。 */
        WARN,
        /** 失败。 */
        ERROR
    }

    /** 日志/显示中的标题截断长度。 */
    static final int MAX_TITLE = 60;
    /** 日志/显示中的正文截断长度。 */
    static final int MAX_BODY = 240;

    private final HelperLog log;
    private final TrayIcon icon;
    private final SystemTray tray;
    private final boolean supported;
    private volatile boolean closed = false;

    /**
     * 初始化托盘（尽力而为；失败不抛异常）。
     *
     * @param enabled 是否启用（{@code --tray}）
     * @param log     日志（非 null）
     */
    public TrayNotifier(boolean enabled, HelperLog log) {
        this.log = log;
        TrayIcon createdIcon = null;
        SystemTray createdTray = null;
        boolean ok = false;
        String reason = null;
        if (!enabled) {
            reason = "disabled by --tray false";
        } else {
            try {
                if (GraphicsEnvironment.isHeadless()) {
                    reason = "headless environment";
                } else if (!SystemTray.isSupported()) {
                    reason = "SystemTray.isSupported()=false";
                } else {
                    SystemTray st = SystemTray.getSystemTray();
                    TrayIcon ti = new TrayIcon(createIcon(), "SaveSync", null);
                    ti.setImageAutoSize(true);
                    ti.setToolTip("SaveSync 存档同步助手");
                    st.add(ti);
                    createdTray = st;
                    createdIcon = ti;
                    ok = true;
                }
            } catch (Throwable t) {
                reason = "init failed: " + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : " - " + Log.truncate(Log.sanitize(t.getMessage()), 120));
                createdIcon = null;
                createdTray = null;
                ok = false;
            }
        }
        this.icon = createdIcon;
        this.tray = createdTray;
        this.supported = ok;
        try {
            log.info(null, "traySupported=" + ok + (reason == null ? "" : " (" + reason + ")"));
        } catch (RuntimeException ignored) {
            // 日志失败不影响初始化结果。
        }
    }

    /**
     * 托盘是否实际可用（true 才可能显示气泡并触发 dwell）。
     *
     * @return 可用返回 true
     */
    public boolean supported() {
        return supported;
    }

    /**
     * 自绘 32×32 图标（蓝色圆角方块 + 白色 “S”）。
     *
     * @return 图标
     */
    private static BufferedImage createIcon() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(0x2563EB));
            g.fillRoundRect(2, 2, 28, 28, 9, 9);
            g.setColor(new Color(0xFFFFFF));
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 20));
            g.drawString("S", 9, 24);
        } finally {
            g.dispose();
        }
        return img;
    }

    /** 发信息通知。 */
    public void info(String title, String body) {
        send(Level.INFO, title, body);
    }

    /** 发警告通知。 */
    public void warn(String title, String body) {
        send(Level.WARN, title, body);
    }

    /** 发失败通知。 */
    public void error(String title, String body) {
        send(Level.ERROR, title, body);
    }

    private void send(Level level, String title, String body) {
        String safeTitle = Log.truncate(sanitizeOneLine(title), MAX_TITLE);
        String safeBody = Log.truncate(sanitizeOneLine(body), MAX_BODY);
        try {
            log.log(level == Level.ERROR ? "WARN" : "INFO", null, "[NOTIFY] title=" + safeTitle + " | body=" + safeBody
                    + " | trayShown=" + (supported && !closed));
        } catch (RuntimeException ignored) {
            // 日志失败不得影响通知/同步。
        }
        if (!supported || closed || icon == null) {
            return; // 回退：仅日志（上面已记录）。
        }
        final TrayIcon target = icon;
        final TrayIcon.MessageType type = switch (level) {
            case INFO -> TrayIcon.MessageType.INFO;
            case WARN -> TrayIcon.MessageType.WARNING;
            case ERROR -> TrayIcon.MessageType.ERROR;
        };
        try {
            // 在 EDT 上调用 displayMessage（任何异常只记日志，不影响同步结果/退出码）。
            EventQueue.invokeLater(() -> {
                try {
                    target.displayMessage(safeTitle, safeBody, type);
                } catch (Throwable t) {
                    try {
                        log.warn(null, "托盘通知显示失败（已忽略）: " + t.getClass().getSimpleName());
                    } catch (RuntimeException ignored) {
                        // 忽略。
                    }
                }
            });
        } catch (Throwable t) {
            try {
                log.warn(null, "无法调度托盘通知（已忽略）: " + t.getClass().getSimpleName());
            } catch (RuntimeException ignored) {
                // 忽略。
            }
        }
    }

    private static String sanitizeOneLine(String text) {
        String safe = Log.sanitize(text == null ? "" : text);
        return safe.replaceAll("\\s*\\R\\s*", " ").trim();
    }

    /** 移除托盘图标（幂等；异常忽略）。 */
    public void close() {
        closed = true;
        if (supported && tray != null && icon != null) {
            try {
                tray.remove(icon);
            } catch (Throwable ignored) {
                // 忽略。
            }
        }
    }
}
