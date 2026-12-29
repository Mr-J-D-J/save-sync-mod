package dev.savesync.client;

import dev.savesync.SaveSyncMod;
import dev.savesync.mod.SaveSyncRuntime;
import java.nio.file.Path;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

/**
 * SaveSync 客户端入口（仅在客户端加载）：注册 Mods 菜单配置界面、标题/暂停菜单按钮、聊天反馈，
 * 以及退出世界后的自动推送触发。
 *
 * <p>配置入口：{@code IConfigScreenFactory} + NeoForge {@link ConfigurationScreen}（Mods → SaveSync → Config）。
 * <p>退出时机：{@link ServerStoppedEvent} 是集成服务器完全停止、存档保存完毕、{@code session.lock} 已释放后的
 * 正确时机（此时事件在服务器线程触发）；这里只把工作切回客户端主线程，然后由
 * {@link SaveSyncRuntime#onWorldStopped(Path)} 复位 worldActive 并在 worker 线程执行 {@code autoPush()}。
 */
@Mod(value = SaveSyncMod.MOD_ID, dist = Dist.CLIENT)
public final class SaveSyncClient {
    /**
     * 客户端构造器：注册配置界面扩展点与游戏事件监听器。
     *
     * @param container 模组容器（FML 注入）
     */
    public SaveSyncClient(ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        SaveSyncRuntime runtime = SaveSyncMod.runtime();
        runtime.setFeedbackSink(SaveSyncClient::onFeedback);
        IEventBus bus = NeoForge.EVENT_BUS;
        bus.addListener(SaveSyncClient::onScreenInit);
        bus.addListener(SaveSyncClient::onServerStopped);
    }

    /**
     * 聊天栏反馈：切换到客户端主线程后显示；标题界面/玩家不存在时只写日志（日志已由 runtime 写）。
     *
     * @param kind    级别
     * @param message 已脱敏文本（可多行）
     */
    private static void onFeedback(SaveSyncRuntime.FeedbackKind kind, String message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            try {
                if (mc.player == null) {
                    return;
                }
                ChatFormatting color = switch (kind) {
                    case SUCCESS -> ChatFormatting.GREEN;
                    case WARN -> ChatFormatting.YELLOW;
                    case ERROR -> ChatFormatting.RED;
                    default -> ChatFormatting.GRAY;
                };
                for (String line : message.split("\\R")) {
                    mc.player.displayClientMessage(Component.literal("[SaveSync] " + line).withStyle(color), false);
                }
            } catch (RuntimeException ignored) {
                // 玩家已退出/聊天栏不可用：runtime 已写日志。
            }
        });
    }

    /**
     * 界面初始化后注入按钮并刷新扫描缓存（标题/选择世界界面）。
     *
     * @param event ScreenEvent.Init.Post
     */
    private static void onScreenInit(ScreenEvent.Init.Post event) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime == null) {
                return;
            }
            Screen screen = event.getScreen();
            var settings = runtime.settings();
            Minecraft mc = Minecraft.getInstance();
            if (screen instanceof TitleScreen) {
                // 进入标题界面（启动/退出世界后）后台刷新扫描缓存，供门禁与界面使用。
                runtime.scanAsync(null);
                if (settings.enabled() && settings.showTitleScreenButton() && mc != null) {
                    Button button = Button.builder(Component.translatable("savesync.button.title"),
                                    b -> Minecraft.getInstance().setScreen(new SaveSyncScreen(screen)))
                            .bounds(8, screen.height - 52, 132, 20)
                            .tooltip(Tooltip.create(Component.translatable("savesync.button.title.tooltip")))
                            .build();
                    event.addListener(button);
                }
            } else if (screen instanceof SelectWorldScreen) {
                // 打开世界列表时刷新缓存，确保点击“玩”之前门禁能命中最新分类。
                runtime.scanAsync(null);
            } else if (screen instanceof PauseScreen) {
                if (settings.enabled() && settings.showPauseMenuButton()) {
                    Button button = Button.builder(Component.translatable("savesync.button.pause"),
                                    b -> Minecraft.getInstance().setScreen(new SaveSyncScreen(screen)))
                            .bounds(8, screen.height - 28, 110, 20)
                            .tooltip(Tooltip.create(Component.translatable("savesync.button.pause.tooltip")))
                            .build();
                    event.addListener(button);
                }
            }
        } catch (Throwable t) {
            try {
                SaveSyncRuntime runtime = SaveSyncRuntime.get();
                if (runtime != null) {
                    runtime.logError("界面按钮注入失败（已忽略）：" + t.getClass().getSimpleName());
                }
            } catch (Throwable ignored) {
                // 不影响界面。
            }
        }
    }

    /**
     * 集成服务器完全停止（存档保存完成、session.lock 已释放、ServerStoppedEvent 已派发）后，
     * **在服务器线程直接**触发自动推送。
     *
     * <p>注意：不能经 {@code Minecraft.execute(...)} 延迟到客户端主线程——直接退出游戏时
     * {@code disconnect()} 只调用 {@code runTick(false)}，不会 drain 主线程任务队列，会导致 autoPush 永不提交。
     * {@link SaveSyncRuntime#onWorldStopped(Path)} 自身是线程安全的（synchronized 状态、worker 提交、无 MC API）；
     * 聊天反馈由 FeedbackSink 自行切回主线程。
     *
     * @param event ServerStoppedEvent
     */
    private static void onServerStopped(ServerStoppedEvent event) {
        try {
            SaveSyncRuntime runtime = SaveSyncRuntime.get();
            if (runtime == null) {
                return;
            }
            Path saveDir = event.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            // 关键：直接调用，不得经客户端主线程任务队列（直接退出游戏时不会被 drain）。
            runtime.onWorldStopped(saveDir);
        } catch (Throwable t) {
            try {
                SaveSyncRuntime runtime = SaveSyncRuntime.get();
                if (runtime != null) {
                    runtime.logError("处理 ServerStoppedEvent 失败（本地提交仍保留，可手动 retry）："
                            + t.getClass().getSimpleName());
                }
            } catch (Throwable ignored) {
                // 不影响游戏退出。
            }
        }
    }
}
