package dev.forbric.platform.neoforge.mixin;

import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Anchor with no code of its own, so that {@link CompatShapePlugin#preApply} receives {@code FogRenderer} and can
 * remove the extra {@code FogEnvironment} local NeoForge's patch adds (which makes {@code @Local FogEnvironment}
 * ambiguous and fails a mod's sugar validation).
 */
@Mixin(FogRenderer.class)
public abstract class FogRendererShapeAnchor {
}