package net.fabricmc.fabric.api.event.player;

import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events triggered when players interact with blocks.
 *
 * <h2>Where this module fires these two</h2>
 * NeoForge's {@code UseItemOnBlockEvent}, in its {@code BLOCK} phase. That phase is posted from
 * the first statement of {@code BlockBehaviour.BlockStateBase.useItemOn} — the exact method
 * upstream's {@code BlockBehaviourBlockStateBaseMixin} injects into at {@code HEAD}. The module
 * therefore runs at upstream's own firing point, in upstream's own method, with the same
 * {@link BlockState} instance:
 *
 * <pre>{@code
 * // BlockBehaviour.java, deployed patched source, line 786
 * public InteractionResult useItemOn(ItemStack itemStack, Level level, Player player, InteractionHand hand, BlockHitResult hitResult) {
 *     ...post(UseItemOnBlockEvent(..., UsePhase.BLOCK));
 *     if (e.isCanceled()) return e.getCancellationResult();
 *     return this.getBlock().useItemOn(itemStack, this.asState(), level, hitResult.getBlockPos(), player, hand, hitResult);
 * }
 * }</pre>
 *
 * <p>Upstream's mixin injects into that method with {@code @At("HEAD")}, so it fires one statement
 * earlier than NeoForge's post — but the state, position, hand, stack and hit result handed to a
 * listener are all identical, and a non-null return value short-circuits the interaction in both
 * cases. There is no divergence to report for {@link #USE_ITEM_ON}.
 *
 * <p>{@link #USE_WITHOUT_ITEM} has no such point and is <b>refused</b>; see its own Javadoc.
 *
 * <h2>A behaviour of the callbacks that a listener must know</h2>
 * The return value is {@code null} to mean "I did not handle this, continue", and any
 * {@link InteractionResult} to mean "this is the result of the interaction". Returning
 * {@link InteractionResult#PASS} is <b>not</b> the same as returning {@code null}: this interface
 * treats {@code null} as pass-through and {@code PASS} as an answer, matching upstream.
 */
public interface BlockEvents {
	/**
	 * Callback that runs when {@code BlockState#useItemOn(ItemStack, Level, Player, InteractionHand, BlockHitResult)}
	 * is called.
	 */
	Event<UseItemOnCallback> USE_ITEM_ON = EventFactory.createArrayBacked(UseItemOnCallback.class,
			(listeners) -> (itemStack, blockState, level, blockPos, player, interactionHand, blockHitResult) -> {
				for (UseItemOnCallback event : listeners) {
					InteractionResult result = event.useItemOn(itemStack, blockState, level, blockPos, player, interactionHand, blockHitResult);

					if (result != null) {
						return result;
					}
				}

				return null;
			}
	);

	/**
	 * Callback that runs when {@code BlockState#useWithoutItem(Level, Player, BlockHitResult)} is
	 * called.
	 *
	 * <p><b>Refused on this platform.</b> Registering a listener throws. Upstream injects into
	 * {@code BlockBehaviour.BlockStateBase#useWithoutItem}, and NeoForge's {@code UseItemOnBlockEvent}
	 * has no phase there — the patched method is a bare one-line delegate to
	 * {@code Block.useWithoutItem} with no event in it. The only place the call is reachable from
	 * outside is inside {@code ServerPlayerGameMode.useItemOn}, behind the private local
	 * {@code adjustedState}-style state the host computes; observing it from an event would mean
	 * re-deriving that state, which is the approximation this module refuses.
	 */
	Event<UseWithoutItemCallback> USE_WITHOUT_ITEM = EventFactory.createArrayBacked(UseWithoutItemCallback.class,
			(listeners) -> (blockState, level, blockPos, player, blockHitResult) -> {
				for (UseWithoutItemCallback event : listeners) {
					InteractionResult result = event.useWithoutItem(blockState, level, blockPos, player,
							blockHitResult);

					if (result != null) {
						return result;
					}
				}

				return null;
			});

	@FunctionalInterface
	interface UseItemOnCallback {
		/**
		 * Handles block-side interaction, which uses an item stack as context.
		 *
		 * @param itemStack the stack used for interaction
		 * @param blockState the interacted block state
		 * @param level the level in which the block resides
		 * @param blockPos the position of the block
		 * @param player the player causing the interaction
		 * @param interactionHand the player's hand used in the interaction
		 * @param blockHitResult the hit result pointing at the interacted block
		 * @return any {@link InteractionResult} to indicate that the interaction was handled, or
		 *         {@code null} to pass it forward to other listeners and vanilla
		 */
		InteractionResult useItemOn(ItemStack itemStack, BlockState blockState, Level level, BlockPos blockPos, Player player, InteractionHand interactionHand, BlockHitResult blockHitResult);
	}

	@FunctionalInterface
	interface UseWithoutItemCallback {
		/**
		 * Handles block-side interaction, which does not require any held item stack.
		 *
		 * @param blockState the interacted block state
		 * @param level the level in which the block resides
		 * @param blockPos the position of the block
		 * @param player the player causing the interaction
		 * @param blockHitResult the hit result pointing at the interacted block
		 * @return any {@link InteractionResult} to indicate that the interaction was handled, or
		 *         {@code null} to pass it forward to other listeners and vanilla
		 */
		InteractionResult useWithoutItem(BlockState blockState, Level level, BlockPos blockPos, Player player, BlockHitResult blockHitResult);
	}
}
