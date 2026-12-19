package dev.toolkit.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.toolkit.ToolkitMod;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

/**
 * Client-only wiring: keybind, the screen, patch auto-apply, and the optional
 * hardness proof driver.
 *
 * <p>Registered explicitly from {@link ToolkitMod}'s client branch rather than
 * discovered by annotation scanning, so the registration path is visible in one
 * place and cannot silently fail to find the subscriber.
 */
public final class ToolkitClient {

    private static KeyMapping openKey;

    private ToolkitClient() {}

    public static void init(IEventBus modBus) {
        modBus.addListener(ToolkitClient::registerKeys);
        dev.toolkit.client.overlay.WorldgenOverlay.init(modBus);
        // The item workshop's inventory entry point: a visible button on every
        // container screen, plus hovered-slot tracking. Registered on the game bus.
        dev.toolkit.client.item.ItemWorkshopClient.register();
        NeoForge.EVENT_BUS.addListener(ToolkitClient::onClientTick);
        // globals.json is registry data applied at world start: the mod is the
        // load path, so the UI labels it "requires the mod" (it is never saved).
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.server.ServerStartedEvent event) ->
                Globals.applyIfPresent(Minecraft.getInstance(), "server-started"));
        // The search/provenance indexes are built once, off the render thread, at
        // startup by default. -Dtoolkit.index.build=false is an explicit opt-out
        // used by measurement lanes that must not spend CPU on it.
        if (!"false".equalsIgnoreCase(System.getProperty("toolkit.index.build", "true"))) {
            System.out.println("[Toolkit] startup index prefetch scheduled");
            IndexService.ensureBuilding();
        }
        System.out.println("[Toolkit] client listeners registered");
    }

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        openKey = new KeyMapping("key.toolkit.open", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F8, KeyMapping.Category.MISC);
        event.register(openKey);
        System.out.println("[Toolkit] keybind registered: F8 (category " + KeyMapping.Category.MISC.id() + ")");
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (openKey != null) {
            while (openKey.consumeClick()) {
                if (mc.gui.screen() == null) {
                    mc.gui.setScreen(new ToolkitScreen());
                    System.out.println("[Toolkit] opened editor screen");
                }
            }
        }
        // Order matters for the re-apply proof: apply the patch set at world join
        // before the measurement driver reads the value.
        PatchStore.tickAutoApply(mc);
        if (Boolean.getBoolean("toolkit.index.build")) {
            IndexService.ensureBuilding();
        }
        SpikeHardnessProof.tick(mc);
        Spike2Proof.tick(mc);
        PersistProof.tick(mc);
        AuthorProof.tick(mc);
        SnapshotProof.tick(mc);
        UiProof.tick(mc);
        I18nProof.tick(mc);
        UiColorsProof.tick(mc);
        dev.toolkit.client.item.ItemWorkshopProof.tick(mc);
        dev.toolkit.client.surgery.SurgeryProof.tick(mc);
    }
}
