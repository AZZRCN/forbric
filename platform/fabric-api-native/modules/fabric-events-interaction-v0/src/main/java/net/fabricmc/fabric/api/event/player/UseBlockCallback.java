package net.fabricmc.fabric.api.event.player;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Callback for right-clicking ("using") a block.
 *
 * <h2>Where this module fires it</h2>
 * NeoForge's {@code PlayerInteractEvent.RightClickBlock}, posted from
 * {@code ServerPlayerGameMode.useItemOn} (server) and {@code MultiPlayerGameMode.useItemOn}
 * (client). Upstream injects at that same method's {@code HEAD}, so the position is identical.
 *
 * <p>One difference remains and is reported at runtime: NeoForge posts the event <i>after</i> the
 * {@code state.getBlock().isEnabled(level.enabledFeatures())} guard, which upstream's
 * {@code HEAD} injection precedes. On Fabric this callback can therefore fire for a block that is
 * disabled by the level's enabled-feature set; here it cannot.
 *
 * <p>{@link BlockHitResult} is passed through unchanged on both platforms — NeoForge's event
 * carries the host's own {@code BlockHitResult} in {@code getHitVec()}.
 */
public interface UseBlockCallback {
	Event<UseBlockCallback> EVENT = EventFactory.createArrayBacked(UseBlockCallback.class,
			(listeners) -> (player, level, hand, hitResult) -> {
				for (UseBlockCallback event : listeners) {
					InteractionResult result = event.interact(player, level, hand, hitResult);

					if (result != InteractionResult.PASS) {
						return result;
					}
				}

				return InteractionResult.PASS;
			}
	);

	InteractionResult interact(Player player, Level level, InteractionHand hand, BlockHitResult hitResult);
}
