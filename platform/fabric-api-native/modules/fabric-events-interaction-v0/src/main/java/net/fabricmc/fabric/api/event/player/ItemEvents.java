package net.fabricmc.fabric.api.event.player;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events triggered when players interact with an item.
 *
 * <h2>Where this module fires them</h2>
 * {@link #USE_ON} is fired at NeoForge's {@code UseItemOnBlockEvent} in its
 * {@code ITEM_AFTER_BLOCK} phase. That phase is posted at the first statement of
 * {@code ItemStack.useOn(UseOnContext)}, which is the <b>same method</b> upstream's
 * {@code ItemStackMixin} wraps: upstream {@code @WrapOperation}s the {@code Item.useOn} call
 * inside it, and the only statement between NeoForge's post and that call is
 * {@code onPlaceItemIntoWorld}, which reaches {@code Item.useOn} itself. A non-null listener
 * result therefore replaces the item's own {@code useOn} on both platforms, and the listener sees
 * the identical {@link UseOnContext} object.
 *
 * <p>{@link #USE} is fired at NeoForge's {@code PlayerInteractEvent.RightClickItem}, posted from
 * {@code ServerPlayerGameMode.useItem} / {@code MultiPlayerGameMode.useItem}. Upstream's mixin
 * wraps {@code ItemStack#use} instead, one call deeper. Both are on the same path and both are
 * short-circuited by a non-{@code PASS} listener result, but there is a real difference:
 * <b>a mod that calls {@code ItemStack#use} directly, outside the right-click path, reaches
 * upstream's event and not this one.</b> The module reports that at runtime.
 */
public interface ItemEvents {
	/**
	 * Callback that runs when {@code Item#useOn(UseOnContext)} is called within
	 * {@code ItemStack#useOn(UseOnContext)}.
	 */
	Event<UseOnCallback> USE_ON = EventFactory.createArrayBacked(UseOnCallback.class,
			(listeners) -> (useOnContext) -> {
				for (UseOnCallback event : listeners) {
					InteractionResult result = event.useOn(useOnContext);

					if (result != null) {
						return result;
					}
				}

				return null;
			}
	);

	/**
	 * Callback that runs when {@code Item#use(Level, Player, InteractionHand)} is called within
	 * {@code ItemStack#use(Level, Player, InteractionHand)}.
	 */
	Event<UseCallback> USE = EventFactory.createArrayBacked(UseCallback.class,
			(listeners) -> (level, player, interactionHand) -> {
				for (UseCallback event : listeners) {
					InteractionResult result = event.use(level, player, interactionHand);

					if (result != null) {
						return result;
					}
				}

				return null;
			}
	);

	@FunctionalInterface
	interface UseOnCallback {
		/**
		 * Handles item-side interaction, caused by interacting with a block.
		 *
		 * @param useOnContext the context of the interaction
		 * @return any {@link InteractionResult} to indicate that the interaction was handled, or
		 *         {@code null} to pass it forward to other listeners and vanilla
		 */
		InteractionResult useOn(UseOnContext useOnContext);
	}

	@FunctionalInterface
	interface UseCallback {
		/**
		 * Handles item interaction.
		 *
		 * @param level the level in which the item is used
		 * @param player the player causing the interaction
		 * @param interactionHand the player's hand used in the interaction
		 * @return any {@link InteractionResult} to indicate that the interaction was handled, or
		 *         {@code null} to pass it forward to other listeners and vanilla
		 */
		InteractionResult use(Level level, Player player, InteractionHand interactionHand);
	}
}
