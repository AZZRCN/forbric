package net.fabricmc.fabric.mixin.entity.event;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.entity.player.Player;

import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;

/**
 * Fires {@link EntitySleepEvents#ALLOW_RESETTING_TIME} where upstream does.
 *
 * <p>Upstream's {@code PlayerMixin} carries two injectors. Only the
 * {@code isSleepingLongEnough} one is ported here, and the omission is deliberate rather than an
 * oversight: upstream's {@code startSleepInBed} HEAD injector is how IT dispatches
 * {@link EntitySleepEvents#ALLOW_SLEEPING}, and this module already dispatches that event from the
 * host's own {@code CanPlayerSleepEvent} ({@code NativeEntityBindings}). Adding the HEAD injector here
 * would deliver every sleep attempt twice - the same double-dispatch this module refused to introduce
 * for {@code STOP_SLEEPING}.
 *
 * <p>The event exists to veto whether a player who legitimately "slept long enough" counts towards
 * skipping the night. So the injector is guarded by the vanilla result: when
 * {@code Player.isSleepingLongEnough()} is false there is nothing to veto, and firing the event anyway
 * would let a listener fabricate readiness out of a player who has not slept. Measured present with
 * {@code javap -p -c -l} on 2026-10-25 against {@code minecraft-patched-26.2.0.88.jar}:
 *
 * <pre>{@code
 * public boolean isSleepingLongEnough();
 *     0: aload_0 / 1: isSleeping()Z / 4: ifeq 20 / 8: getfield sleepCounter:I
 *    11: bipush 100 / 13: if_icmplt 20 / 16: iconst_1 / 17: goto 21 / 20: iconst_0 / 21: ireturn
 * }</pre>
 *
 * <p>25 bytes with a single {@code ireturn}, so {@code RETURN} is the whole method's exit and the
 * guard sees the host's own answer. Its only caller is
 * {@code SleepStatus.areEnoughDeepSleeping(int, List)}, i.e. exactly the consumer a drive should read
 * the effect through.
 */
@Mixin(Player.class)
public class PlayerMixin {
    @Inject(method = "isSleepingLongEnough", at = @At("RETURN"), cancellable = true)
    private void forbric$allowResettingTime(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            cir.setReturnValue(EntitySleepEvents.ALLOW_RESETTING_TIME.invoker()
                    .allowResettingTime((Player) (Object) this));
        }
    }
}
