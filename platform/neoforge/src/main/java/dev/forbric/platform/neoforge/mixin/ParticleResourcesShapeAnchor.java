package dev.forbric.platform.neoforge.mixin;

import net.minecraft.client.particle.ParticleResources;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Anchor with no code of its own: it exists so that {@link CompatShapePlugin#preApply} is invoked for
 * {@code ParticleResources}.
 *
 * <p>A Mixin config plugin only receives a target class when one of ITS OWN mixins targets that class; a plugin that
 * merely watches would never see anything. This class is that trigger, and the repair itself lives in the plugin
 * because adding a field that already exists under the same name cannot be expressed as a mixin.
 */
@Mixin(ParticleResources.class)
public abstract class ParticleResourcesShapeAnchor {
}
