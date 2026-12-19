package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Overlay;

/**
 * Names the overlay that keeps {@code Minecraft.doWorldLoad} looping.
 *
 * <p>That loop runs while {@code !isReady() || gui.overlay() != null}. The server ticks and sets
 * {@code isReady}, so the loop is held by {@code overlay()}. Printing the concrete overlay class says
 * which component owns the uncleared overlay. Rate-limited because {@code overlay()} runs every frame.
 */
@Mixin(Gui.class)
public abstract class OverlayProbeMixin {

    private static final int LIMIT = 12;

    @Inject(method = "overlay", at = @At("RETURN"))
    private void forbric$probeOverlay(CallbackInfoReturnable<Overlay> cir) {
        Overlay overlay = cir.getReturnValue();
        if (overlay == null) {
            return;
        }
        int n = dev.forbric.platform.neoforge.probe.ProbeCounters.OVERLAYS_SEEN.incrementAndGet();
        if (n <= LIMIT) {
            System.out.println("[Forbric] OVERLAY #" + n + " " + overlay.getClass().getName());
        }
    }
}
