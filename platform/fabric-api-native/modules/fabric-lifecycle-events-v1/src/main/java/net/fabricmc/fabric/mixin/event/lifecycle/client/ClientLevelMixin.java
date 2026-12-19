package net.fabricmc.fabric.mixin.event.lifecycle.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.multiplayer.ClientLevel;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/**
 * {@code ClientTickEvents.START_LEVEL_TICK} / {@code END_LEVEL_TICK}.
 *
 * <h2>Why the split matches upstream</h2>
 * The START tick is fired at the head of {@code tickEntities}, not at the head of {@code tick}: the game calls
 * {@code level.tickEntities()} BEFORE {@code level.tick(...)}, so putting both on {@code tick} would silently
 * reorder every listener that relies on seeing the start before the entities move. This is upstream's own
 * placement, and the deployed jar has both methods.
 */
@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Inject(method = "tickEntities", at = @At("HEAD"))
    private void forbric$startLevelTick(CallbackInfo ci) {
        ClientTickEvents.START_LEVEL_TICK.invoker().onStartTick((ClientLevel) (Object) this);
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void forbric$endLevelTick(CallbackInfo ci) {
        ClientTickEvents.END_LEVEL_TICK.invoker().onEndTick((ClientLevel) (Object) this);
    }
}