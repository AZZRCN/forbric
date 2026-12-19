package dev.faststartup;

import dev.faststartup.util.FLog;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

/**
 * Entry point. This constructor is the earliest supported seam a plain
 * {@code mods/} jar has: FML has discovered the mod files and is constructing
 * mods, but the game's own classes (the expensive part of startup) have not
 * begun loading. A true before-discovery hook would require a launcher-level
 * agent outside the mod jar, which this project deliberately does not ship.
 *
 * <p>Both calls are individually guarded: a failure in this mod degrades to a
 * vanilla launch and never propagates into FML.
 */
@Mod(FastStartupMod.MOD_ID)
public final class FastStartupMod {

    public static final String MOD_ID = "faststartup";

    public FastStartupMod(IEventBus modBus) {
        try {
            StartupController.begin(modBus);
        } catch (Throwable t) {
            FLog.warn("controller construction failed, vanilla startup continues: "
                    + t.getClass().getName() + ": " + t.getMessage());
        }
        try {
            if (FastStartupConfig.enabled()
                    && String.valueOf(net.neoforged.fml.loading.FMLEnvironment.getDist()).contains("CLIENT")) {
                dev.faststartup.client.FastStartupClient.init(modBus);
            }
        } catch (Throwable t) {
            FLog.warn("client wiring failed, vanilla startup continues: "
                    + t.getClass().getName() + ": " + t.getMessage());
        }
    }
}
