package dev.toolkit;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

/**
 * Entry point of the standalone Toolkit data editor.
 *
 * <p>This mod is intentionally independent of Forbric: there is no reference to
 * {@code dev.forbric.*} anywhere in this project, and it installs as an ordinary
 * NeoForge mod jar.
 *
 * <p>All client-only code lives in {@code dev.toolkit.client} and is loaded only by
 * the {@code Dist.CLIENT} event subscribers; the core graph/search/patch code in
 * {@code dev.toolkit.core} has no Minecraft dependency at all.
 */
@Mod(ToolkitMod.MOD_ID)
public final class ToolkitMod {

    public static final String MOD_ID = "toolkit";

    public ToolkitMod(IEventBus modBus) {
        System.out.println("[Toolkit] mod constructed");
        // Explicit client wiring instead of relying on annotation scanning: the
        // class reference is only resolved on the client branch, so a dedicated
        // server never loads a client-only class.
        String dist = String.valueOf(net.neoforged.fml.loading.FMLEnvironment.getDist());
        if (dist.contains("CLIENT")) {
            dev.toolkit.client.ToolkitClient.init(modBus);
        } else {
            System.out.println("[Toolkit] dedicated server: client UI not registered");
        }
    }
}
