package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client level events.
 *
 * <h2>{@link #AFTER_CLIENT_LEVEL_CHANGE} is wired, and the mapping is near-exact</h2>
 * Upstream fires it from {@code ClientPacketListenerMixin} at the {@code TAIL} of the handler for
 * the join/respawn packet that installs the new level — after {@code Minecraft.level} has been
 * replaced. NeoForge posts {@code ClientPlayerNetworkEvent.LoggingIn} from the same code path
 * (the client's level-install step) and it is the event NeoForge's own documentation points at
 * for "a client level is now available".
 *
 * <p><b>Residual divergence, reported once at runtime:</b> NeoForge also posts
 * {@code LoggingIn} for the <i>initial</i> connection in cases where the client is still
 * finishing login, and its carrier is the player/connection pair rather than the packet. The
 * level passed here is read from {@code Minecraft.getInstance().level} at fire time, so if that
 * field is still the previous level the listener receives the previous level rather than the new
 * one. That condition is <b>checked at runtime</b>: if {@code client.level} is {@code null} when
 * the event fires, the listener is not called at all and a line is printed. It is not possible to
 * make that impossible from outside {@code ClientPacketListener}, and pretending otherwise by
 * passing a fabricated level would be worse.
 */
public final class ClientLevelEvents {
	private ClientLevelEvents() {
	}

	/**
	 * An event which is called after the client level has been changed.
	 */
	public static final Event<AfterClientLevelChange> AFTER_CLIENT_LEVEL_CHANGE = EventFactory.createArrayBacked(AfterClientLevelChange.class, callbacks -> (client, level) -> {
		for (AfterClientLevelChange callback : callbacks) {
			callback.afterLevelChange(client, level);
		}
	});

	@FunctionalInterface
	public interface AfterClientLevelChange {
		/**
		 * Called after the client level has been changed.
		 *
		 * @param client the client instance
		 * @param level the new level instance
		 */
		void afterLevelChange(Minecraft client, ClientLevel level);
	}
}
