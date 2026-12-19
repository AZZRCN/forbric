package net.fabricmc.fabric.api.event.client.player;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client-side event fired after the local player breaks a block.
 *
 * <h2>Where this module fires it — the same client break sequence, one call up</h2>
 * Upstream's {@code MultiPlayerGameModeMixin} injects into
 * {@code MultiPlayerGameMode.destroyBlock} at the {@code Block.destroy(LevelAccessor, BlockPos,
 * BlockState)} call, which is the last statement of the client's local block removal. On NeoForge
 * that method is patched: it fires {@code BreakBlockEvent} first (line 120 of the deployed patched
 * source), then {@code playerWillDestroy}, then {@code onDestroyedByPlayer}, then
 * {@code Block.destroy} — so the call <b>still exists at exactly the place upstream's injector
 * targets</b>. The module cannot inject into it, but it can observe the identical occasion from
 * the host's own event, which fires a few statements earlier in the same method and carries the
 * same {@link BlockPos} and the same pre-break {@link BlockState}.
 *
 * <p>The difference a listener can see is therefore confined to what changed in between: the
 * client has already run {@code onDestroyedByPlayer} and {@code Block.destroy} by the time upstream
 * fires, and has not yet when this module does. A listener that reads the block at {@code pos}
 * sees the old block on both platforms — upstream captures {@code oldState} and passes that, and
 * this module passes the event's own state — so the <i>arguments</i> are equal; only a listener
 * that inspects the level itself rather than the argument can tell the difference.
 *
 * <p>That is reported at runtime the first time the event fires.
 */
public final class ClientPlayerBlockBreakEvents {
	private ClientPlayerBlockBreakEvents() {
	}

	/** Called after the local player breaks a block. */
	public static final Event<After> AFTER = EventFactory.createArrayBacked(After.class,
			(listeners) -> (level, player, pos, state) -> {
				for (After event : listeners) {
					event.afterBlockBreak(level, player, pos, state);
				}
			}
	);

	@FunctionalInterface
	public interface After {
		void afterBlockBreak(ClientLevel level, LocalPlayer player, BlockPos pos, BlockState state);
	}
}
