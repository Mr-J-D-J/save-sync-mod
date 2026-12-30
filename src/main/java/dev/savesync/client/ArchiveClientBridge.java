package dev.savesync.client;

import dev.savesync.mod.ScannedSave;
import net.minecraft.client.Minecraft;

/**
 * 客户端桥：从命令（服务器线程/worker 线程）安全地打开归档确认窗（客户端类只在客户端加载；{@code SaveSyncCommands} 通过反射调用
 * 本类，避免专用服务器加载客户端屏幕类）。
 */
public final class ArchiveClientBridge {
    /** 工具类，禁止实例化。 */
    private ArchiveClientBridge() {
    }

    /**
     * 在客户端主线程打开 {@link ArchiveConfirmScreen}（仅客户端；target 必须已通过命令校验）。
     *
     * @param save 目标受管存档
     */
    public static void openConfirm(ScannedSave save) {
        if (save == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            try {
                Minecraft m = Minecraft.getInstance();
                if (m != null) {
                    m.setScreen(new ArchiveConfirmScreen(save));
                }
            } catch (Throwable ignored) {
                // 客户端界面构造失败不致命（命令侧会记录）。
            }
        });
    }
}
