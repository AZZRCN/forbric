package net.fabricmc.fabric.api.event.player;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Callback for left-clicking ("attacking") a block.
 *
 * <h2>Where this module fires it</h2>
 * NeoForge's {@code PlayerInteractEvent.LeftClickBlock} with action {@code START}, which is
 * posted at the <b>head</b> of {@code ServerPlayerGameMode.handleBlockBreakAction} on the logical
 * server and at three places in {@code MultiPlayerGameMode} on the logical client. Upstream
 * injects into the same method, but <i>after</i> the interaction-range, spawn-protection,
 * {@code mayInteract}, {@code blockActionRestricted} and spectator checks rather than before them.
 *
 * <p>The consequence is stated in full in the module's divergence ledger: this event is a
 * <b>superset</b> of upstream's. It can fire for a left-click that upstream's injector would not
 * have reached. The listener's own return value is honoured identically — any value other than
 * {@link InteractionResult#PASS} cancels the host's further processing, exactly as upstream's
 * {@code cir.cancel()} does.
 *
 * <p>Upstream's documented warning still holds and is repeated here because it is the reason a
 * listener must check the game mode itself: the event fires for spectators too, on both platforms.
 *
 * <p>On the logical client, the return values mean:
 * <ul>
 *     <li>{@code SUCCESS} cancels further processing, causes a hand swing, and sends a packet to
 *         the server.</li>
 *     <li>{@code CONSUME} cancels further processing and sends a packet to the server. It does
 *         <b>not</b> cause a hand swing.</li>
 *     <li>{@code PASS} falls back to further processing.</li>
 *     <li>{@code FAIL} cancels further processing and does not send a packet to the server.</li>
 * </ul>
 *
 * <p>On the logical server, the return values mean:
 * <ul>
 *     <li>{@code PASS} falls back to further processing.</li>
 *     <li>Any other value cancels further processing.</li>
 * </ul>
 */
public interface AttackBlockCallback {
	Event<AttackBlockCallback> EVENT = EventFactory.createArrayBacked(AttackBlockCallback.class,
			(listeners) -> (player, level, hand, pos, direction) -> {
				for (AttackBlockCallback event : listeners) {
					InteractionResult result = event.interact(player, level, hand, pos, direction);

					if (result != InteractionResult.PASS) {
						return result;
					}
				}

				return InteractionResult.PASS;
			}
	);

	InteractionResult interact(Player player, Level level, InteractionHand hand, BlockPos pos, Direction direction);
}
