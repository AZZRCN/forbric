package net.fabricmc.fabric.api.event.player;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Callback for right-clicking ("using") an item, without a block in the way.
 *
 * <h2>Where this module fires it</h2>
 * NeoForge's {@code PlayerInteractEvent.RightClickItem}, posted from
 * {@code ServerPlayerGameMode.useItem} (server) and {@code MultiPlayerGameMode.useItem} (client).
 * Upstream injects at the {@code HEAD} of those same two methods, so a listener's <i>return
 * value</i> and the world state it observes are identical to Fabric's: a non-{@code PASS} result
 * prevents the item from being used at all.
 *
 * <p>One difference is reported at runtime. Upstream's injector is at {@code HEAD}, i.e. before
 * the spectator and item-cooldown guards; NeoForge posts {@code RightClickItem} from
 * {@code CommonHooks.onItemRightClick} <i>after</i> both, so a spectator's or a cooled-down item's
 * right-click does not reach this event.
 */
public interface UseItemCallback {
	Event<UseItemCallback> EVENT = EventFactory.createArrayBacked(UseItemCallback.class,
			listeners -> (player, level, hand) -> {
				for (UseItemCallback event : listeners) {
					InteractionResult result = event.interact(player, level, hand);

					if (result != InteractionResult.PASS) {
						return result;
					}
				}

				return InteractionResult.PASS;
			}
	);
	InteractionResult interact(Player player, Level level, InteractionHand hand);
}
