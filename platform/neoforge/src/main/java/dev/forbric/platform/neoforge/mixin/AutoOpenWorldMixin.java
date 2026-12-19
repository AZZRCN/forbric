package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;

/**
 * Opens a single-player world on the first client tick.
 *
 * <p>The acceptance harness normally relies on vanilla quick-play
 * ({@code --quickPlaySingleplayer}), but measured on this NeoForge-patched 26.2 client quick-play never
 * engages: {@code quickplay.log} stays absent even when {@code --quickPlayPath} is supplied, so the
 * client reaches its main loop and then sits at the title screen. Opening the world directly from the
 * first tick is deterministic and independent of that argument path.
 *
 * <p>Opt-in: only acts when {@code -Dforbric.autoWorld=<name>} is set, so a normal launch is unchanged.
 *
 * <p><b>The save is checked before it is opened.</b> Asking the client to open a level id that is not in
 * this game directory does not fail quietly: vanilla answers with its own "world not found" error on
 * start, and a player who launched to test something else - multiplayer, a mod list, a config screen -
 * meets that error instead of the title screen. Measured 2026-11-20, reported as "right after entering the
 * game it says not found", from a world name the launcher had requested rather than one the player chose.
 * The request is therefore honoured only for a level {@link
 * net.minecraft.world.level.storage.LevelStorageSource#levelExists(String)} reports, which is the same
 * test the Open-World screen uses, and a missing name is one log line and nothing else.
 */
@Mixin(Minecraft.class)
public abstract class AutoOpenWorldMixin {

    private static boolean forbric$autoWorldOpened;

    @Inject(method = "tick", at = @At("TAIL"))
    private void forbric$openWorldOnce(CallbackInfo ci) {
        if (forbric$autoWorldOpened) {
            return;
        }
        String world = System.getProperty("forbric.autoWorld");
        if (world == null || world.isBlank()) {
            return;
        }
        forbric$autoWorldOpened = true;
        try {
            Minecraft minecraft = (Minecraft) (Object) this;

            if (!minecraft.getLevelSource().levelExists(world)) {
                System.out.println("[Forbric] AUTO-WORLD skipped '" + world
                        + "': no such level in this game directory, leaving the client at the title screen");
                return;
            }

            System.out.println("[Forbric] AUTO-WORLD opening '" + world + "' from the first client tick");
            minecraft.createWorldOpenFlows().openWorld(world, () -> {
                // Called once the world has finished loading.
                System.out.println("[Forbric] AUTO-WORLD loaded '" + world + "'");
            });
        } catch (Throwable t) {
            System.out.println("[Forbric] AUTO-WORLD failed: " + t);
        }
    }
}
