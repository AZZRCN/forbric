package dev.forbric.platform.neoforge.mixin;

import net.minecraft.client.renderer.ScreenEffectRenderer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Anchor with no code of its own, so {@link CompatShapePlugin#preApply} receives {@code ScreenEffectRenderer} and can
 * re-insert the {@code BlockState} local NeoForge's patch replaced with a {@code Pair}.
 */
@Mixin(ScreenEffectRenderer.class)
public abstract class ScreenEffectShapeAnchor {
}