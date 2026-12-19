package net.fabricmc.fabric.mixin.event.interaction;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import net.fabricmc.fabric.api.event.player.BlockEvents;

/**
 * Fires {@link BlockEvents#USE_WITHOUT_ITEM} when a player right-clicks a block with an EMPTY hand.
 *
 * <h2>Why this needs a mixin, and why only one injector</h2>
 * The module already dispatches {@code USE_ITEM_ON} from NeoForge's {@code UseItemOnBlockEvent}, and that
 * event has three phases - none of which is "no item at all", because the host only posts it on the
 * item-in-hand path. So the empty-hand entry point has to be the method itself:
 * {@code BlockBehaviour.BlockStateBase.useWithoutItem(Level, Player, BlockHitResult)} exists in the deployed
 * jar with exactly upstream's shape, and this injects at its HEAD with the same cancellable contract
 * (a non-null result from any listener replaces the vanilla one).
 *
 * <p>Upstream's version of this class also injects {@code useItemOn}. This port deliberately does NOT: that
 * half is already wired from the host event, and firing it here as well would deliver every right-click
 * twice - the same double-dispatch trap that STOP_SLEEPING had.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockBehaviourBlockStateBaseMixin {
    @Shadow
    protected abstract BlockState asState();

    @Inject(method = "useWithoutItem", at = @At("HEAD"), cancellable = true)
    private void forbric$callUseWithoutItemEvent(Level level, Player player, BlockHitResult blockHitResult,
            CallbackInfoReturnable<InteractionResult> cir) {
        InteractionResult result = BlockEvents.USE_WITHOUT_ITEM.invoker()
                .useWithoutItem(this.asState(), level, blockHitResult.getBlockPos(), player, blockHitResult);

        if (result != null) {
            cir.setReturnValue(result);
        }
    }
}