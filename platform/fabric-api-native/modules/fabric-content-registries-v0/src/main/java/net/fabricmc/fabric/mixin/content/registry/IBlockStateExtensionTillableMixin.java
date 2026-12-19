package net.fabricmc.fabric.mixin.content.registry;

import com.mojang.datafixers.util.Pair;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.impl.content.registry.TillableBlockRegistryImpl;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.common.ItemAbility;
import net.neoforged.neoforge.common.extensions.IBlockStateExtension;

/**
 * Makes {@code TillableBlockRegistry} actually till, by hooking the method the hoe really calls.
 *
 * <h2>The measurement that put this here</h2>
 * On 26.2 {@code HoeItem.useOn} starts with
 * {@code BlockState.getToolModifiedState(context, ItemAbilities.HOE_TILL, false)} and never reads
 * {@code HoeItem.TILLABLES} - so the upstream-style write was a silent no-op (vanilla dirt tilled,
 * a registered block did not; both through the same call path, measured in a live server on 2026-10-24).
 * {@code getToolModifiedState} is NeoForge's default method on {@code IBlockStateExtension}, and every
 * block's tool-action query passes through it, so it is the seam that exists.
 *
 * <h2>What the hook does, and what it deliberately does not</h2>
 * It only acts when the registry has an entry for the block and the action is {@code HOE_TILL} and this is
 * not a simulation ({@code simulate=true} is a "would this work?" query and must not change the world).
 * It then runs the registered action - which is where the block change, the drop and the sound live, exactly
 * as upstream's consumers do - and returns the <b>unchanged</b> state. Returning the same state is what
 * tells the caller "handled, and there is no further state change to apply": the caller's own
 * {@code changeIntoState} then sets that same state again, which is a no-op rather than a double till.
 */
@Mixin(IBlockStateExtension.class)
public interface IBlockStateExtensionTillableMixin {

	@Inject(method = "getToolModifiedState", at = @At("HEAD"), cancellable = true)
	private void forbric$tillable(UseOnContext context, ItemAbility action, boolean simulate,
			CallbackInfoReturnable<BlockState> cir) {
		if (action != ItemAbilities.HOE_TILL || simulate) {
			return;
		}

		if (!(this instanceof BlockState state)) {
			return;
		}

		Block block = state.getBlock();
		Pair<Predicate<UseOnContext>, Consumer<UseOnContext>> entry = TillableBlockRegistryImpl.get(block);

		if (entry == null) {
			return;
		}

		Predicate<UseOnContext> predicate = entry.getFirst();

		if (predicate != null && !predicate.test(context)) {
			return;
		}

		Consumer<UseOnContext> consumer = entry.getSecond();

		if (consumer != null) {
			consumer.accept(context);
		}

		// MEASURED 2026-10-24, first attempt: returning the ORIGINAL state here looked right ("handled, no
		// further change") and was wrong - the caller then applies changeIntoState(originalState) and
		// overwrites what the consumer just did. The run showed exactly that: InteractionResult.Success (so
		// the hook fired correctly) with the block back to minecraft:sponge.
		//
		// Returning the state the world now holds keeps both halves true: the consumer's change survives,
		// and the caller's own setBlock writes that same state again, which is a no-op.
		BlockState after = context.getLevel().getBlockState(context.getClickedPos());
		cir.setReturnValue(after == null ? state : after);
	}
}
