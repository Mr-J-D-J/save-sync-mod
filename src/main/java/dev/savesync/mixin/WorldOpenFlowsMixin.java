package dev.savesync.mixin;

import dev.savesync.client.OpenGateCoordinator;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 单人「打开存档世界」入口的自动同步门禁（客户端专属 Mixin）。
 *
 * <p>目标：{@code WorldOpenFlows.openWorld(String worldName, Runnable onFail)}。
 * 该方法第一行 {@code forceSetScreen(GenericMessageScreen(...))} 之后立刻
 * {@code createWorldAccess} → {@code new LevelStorageAccess} → 获取 {@code session.lock} 独占锁，
 * 之后才加载 level.dat / 数据包并启动集成服务器。因此**唯一干净且安全的拦截点**就是本方法 HEAD：
 * 在世界目录 / session.lock 被打开之前决定是否先做远端同步。
 *
 * <p>行为：
 * <ul>
 *   <li>HEAD 注入仅调用 {@link OpenGateCoordinator#tryIntercept}（主线程、无阻塞 I/O、无网络）；</li>
 *   <li>返回 true（仅受管存档且 {@code enabled && autoPull}）→ {@code ci.cancel()}，显示
 *       {@code SyncGateScreen} 并在后台同步；同步完成后再以重入标记重调同一个 {@code openWorld}，
 *       此时本 Mixin 直接放行原版逻辑；</li>
 *   <li>返回 false（未受管 / 自动拉取关闭 / 缓存未命中 / 重入 / 任何异常）→ 不取消，原版流程原样继续
 *       （安全降级：不 pull，不阻塞打开世界）。</li>
 * </ul>
 *
 * <p>{@code require = 0}：若目标方法签名在当前版本不存在（或映射变化），注入静默跳过、不使游戏崩溃；
 * 此时自动拉取不生效（仅手动命令/GUI），符合“失败放行”。
 */
@Mixin(WorldOpenFlows.class)
public abstract class WorldOpenFlowsMixin {
    /**
     * 在原版 {@code openWorld} 最前面尝试拦截。
     *
     * @param worldName 世界目录名（LevelSummary.getLevelId()）
     * @param onFail    原版失败回调（打开失败时刷新世界列表）
     * @param ci        Mixin 回调（cancel 表示已接管）
     */
    @Inject(method = "openWorld(Ljava/lang/String;Ljava/lang/Runnable;)V", at = @At("HEAD"),
            cancellable = true, require = 0)
    private void savesync$beforeOpenWorld(String worldName, Runnable onFail, CallbackInfo ci) {
        try {
            if (OpenGateCoordinator.tryIntercept((WorldOpenFlows) (Object) this, worldName, onFail)) {
                ci.cancel();
            }
        } catch (Throwable t) {
            // 任何异常都放行原版打开流程（不记录 token/敏感信息；仅异常类型）。
            try {
                dev.savesync.mod.SaveSyncRuntime runtime = dev.savesync.mod.SaveSyncRuntime.get();
                if (runtime != null) {
                    runtime.logError("WorldOpenFlowsMixin 门禁异常（已放行）：" + t.getClass().getSimpleName());
                }
            } catch (Throwable ignored) {
                // 失败放行。
            }
        }
    }
}
