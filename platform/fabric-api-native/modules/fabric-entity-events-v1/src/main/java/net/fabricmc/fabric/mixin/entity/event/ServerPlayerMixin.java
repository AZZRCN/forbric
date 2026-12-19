package net.fabricmc.fabric.mixin.entity.event;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.mojang.datafixers.util.Either;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;

/**
 * The second half of {@link EntitySleepEvents#MODIFY_SLEEPING_DIRECTION}: the direction a player's
 * sleep attempt is checked against, on the way IN.
 *
 * <p>Upstream wraps {@code BlockState.getValue(Property)} inside {@code ServerPlayer.startSleepInBed}.
 * In the deployed jar that body has MOVED into the synthetic
 * {@code lambda$startSleepInBed$0(BlockPos)} - {@code startSleepInBed} itself calls it through a
 * {@code Supplier} and then posts the host's {@code CanPlayerSleepEvent} - so this is where the call
 * site is. Measured with {@code javap -p -c -l} on 2026-10-25:
 *
 * <pre>{@code
 * private com.mojang.datafixers.util.Either lambda$startSleepInBed$0(net.minecraft.core.BlockPos);
 *         11: invokevirtual #3395    // Method ...BlockState.hasProperty:(...Property;)Z
 *         35: invokevirtual #1734    // Method net/minecraft/world/level/block/state/BlockState.getValue:(...Property;)Ljava/lang/Comparable;
 * }</pre>
 *
 * <p>Exactly one occurrence. Note the order: the anchor is the FIRST thing after the
 * {@code hasProperty(FACING)} guard, i.e. before the sleeping/alive check, before the bed rule, before
 * {@code bedInRange}, {@code bedBlocked} and the monster scan. So a listener that returns {@code null}
 * cancels the whole attempt with {@code OTHER_PROBLEM} before any of those run - which is what
 * upstream does and what this handler reproduces (including the {@code @Cancellable} callback).
 *
 * <p>A non-null direction is returned INTO the vanilla checks, so {@code bedInRange} and
 * {@code bedBlocked} then use it - that is how a drive can prove the value is really consumed rather
 * than merely returned.
 */
@Mixin(net.minecraft.server.level.ServerPlayer.class)
public class ServerPlayerMixin {
    @Dynamic("lambda$startSleepInBed$0: the startSleepInBed body moved into this lambda")
    @WrapOperation(method = "lambda$startSleepInBed$0(Lnet/minecraft/core/BlockPos;)Lcom/mojang/datafixers/util/Either;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;getValue(Lnet/minecraft/world/level/block/state/properties/Property;)Ljava/lang/Comparable;"))
    private Comparable<?> forbric$modifySleepingDirection(BlockState bedState, Property<Direction> property,
            Operation<Comparable<Direction>> original, BlockPos pos,
            @Cancellable CallbackInfoReturnable<Either<Player.BedSleepingProblem, Unit>> cir) {
        Direction initial = bedState.hasProperty(property) ? (Direction) original.call(bedState, property) : null;
        Direction direction = EntitySleepEvents.MODIFY_SLEEPING_DIRECTION.invoker()
                .modifySleepDirection((LivingEntity) (Object) this, pos, initial);

        if (direction == null) {
            cir.setReturnValue(Either.left(Player.BedSleepingProblem.OTHER_PROBLEM));
        }

        return direction;
    }
}
