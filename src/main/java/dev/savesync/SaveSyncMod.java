package dev.savesync;

import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import org.slf4j.Logger;

/**
 * SaveSync entry point.
 *
 * <p>This is the T1 bootstrap placeholder: it only proves that the mod loads with the
 * expected id. Business logic is implemented under {@code dev.savesync} by the feature
 * owners; keep this class small and delegate to them.</p>
 */
@Mod(SaveSyncMod.MOD_ID)
public final class SaveSyncMod {
    /** Mod id; must match {@code modId} in {@code META-INF/neoforge.mods.toml}. */
    public static final String MOD_ID = "savesync";

    /** Shared logger for the mod. */
    public static final Logger LOGGER = LogUtils.getLogger();

    public SaveSyncMod(IEventBus modEventBus, ModContainer modContainer) {
        LOGGER.info("SaveSync bootstrap loaded (modId={})", MOD_ID);
    }
}
