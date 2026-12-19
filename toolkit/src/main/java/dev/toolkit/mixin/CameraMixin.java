package dev.toolkit.mixin;

import dev.toolkit.client.rules.RuleBehaviors;
import dev.toolkit.core.rules.RuleFlags;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Freecam, as a normal NeoForge mixin.
 *
 * <p>The mixin is always applied and gated by {@link RuleFlags#freecam()} at
 * runtime; mixins cannot be un-applied, so toggling the rule flips the flag
 * instead of re-transforming anything. Only the camera position is offset — the
 * player entity, its collision and its packets are never touched.
 */
@Mixin(Camera.class)
public abstract class CameraMixin {

    @Shadow
    private Vec3 position;

    @Inject(method = "update", at = @At("TAIL"))
    private void toolkit$freecam(DeltaTracker deltaTracker, CallbackInfo callback) {
        if (!RuleFlags.freecam()) {
            return;
        }
        Vec3 offset = RuleBehaviors.FreecamState.offset();
        if (offset.lengthSqr() > 0.0) {
            this.position = this.position.add(offset);
        }
    }
}
