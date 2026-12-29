package dev.savesync;

import com.mojang.logging.LogUtils;
import dev.savesync.mod.SaveSyncCommands;
import dev.savesync.mod.SaveSyncConfig;
import dev.savesync.mod.SaveSyncRuntime;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import org.slf4j.Logger;

/**
 * SaveSync 模组公共入口（NeoForge 1.21.1 / 21.1.268，modId={@code savesync}）。
 *
 * <p>职责：注册公共配置（{@code config/savesync-common.toml}）、创建运行时、注册 {@code /savesync} 命令；
 * 客户端专属逻辑（Mods 菜单配置界面、标题/暂停按钮、打开世界前门禁、退出后自动推送）在
 * {@code dev.savesync.client.SaveSyncClient}（仅 {@link Dist#CLIENT} 加载）中。
 *
 * <p>专用服务器：本类可正常加载，不崩溃；命令可注册但不会自动同步（没有客户端世界门禁），
 * 存档扫描根按服务端目录计算，通常为空。自动拉取/推送面向单人客户端（详见 docs/MOD-NOTES.md）。
 */
@Mod(SaveSyncMod.MOD_ID)
public final class SaveSyncMod {
    /** Mod id；必须与 {@code META-INF/neoforge.mods.toml} 的 modId 一致。 */
    public static final String MOD_ID = "savesync";

    /** 共享 logger。 */
    public static final Logger LOGGER = LogUtils.getLogger();

    /** 全局运行时（构造时创建；客户端/命令共用）。 */
    private static volatile SaveSyncRuntime runtime;
    /** 是否已启动后台初始化任务。 */
    private static volatile boolean started;

    /**
     * 模组构造器：注册配置、创建运行时、挂接命令与公共初始化事件。
     *
     * @param modEventBus 模组事件总线（FML 注入）
     * @param modContainer 模组容器（FML 注入）
     */
    public SaveSyncMod(IEventBus modEventBus, ModContainer modContainer) {
        LOGGER.info("SaveSync loading (modId={}, dist={})", MOD_ID, FMLEnvironment.dist);
        modContainer.registerConfig(ModConfig.Type.COMMON, SaveSyncConfig.SPEC);
        runtime();
        modEventBus.addListener(this::onCommonSetup);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
    }

    /**
     * 获取（必要时创建）全局运行时；可安全在客户端/服务端构造期调用。
     *
     * @return 全局运行时
     */
    public static SaveSyncRuntime runtime() {
        SaveSyncRuntime current = runtime;
        if (current == null) {
            synchronized (SaveSyncMod.class) {
                current = runtime;
                if (current == null) {
                    current = SaveSyncRuntime.install(new SaveSyncRuntime(FMLPaths.GAMEDIR.get(), SaveSyncConfig::snapshot));
                    runtime = current;
                }
            }
        }
        return current;
    }

    /**
     * 公共初始化：客户端才启动后台扫描/启动补推（服务端不自动同步）。
     *
     * @param event FMLCommonSetupEvent
     */
    private void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT && !started) {
                started = true;
                runtime().start();
            }
        });
    }

    /**
     * 注册 {@code /savesync} 命令树。
     *
     * @param event RegisterCommandsEvent
     */
    private void onRegisterCommands(RegisterCommandsEvent event) {
        new SaveSyncCommands(runtime()).register(event.getDispatcher());
    }
}
