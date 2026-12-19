package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.Minecraft;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client lifecycle events.
 *
 * <h2>Wiring</h2>
 * <ul>
 *   <li>{@link #CLIENT_STARTED} to {@code net.neoforged.neoforge.client.event.ClientTickEvent.Pre}
 *       on its first fire.</li>
 *   <li>{@link #CLIENT_STOPPING} to {@code net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut}
 *       <b>only when the client is stopping</b>; see below.</li>
 * </ul>
 *
 * <h2>{@link #CLIENT_STOPPING} cannot be reproduced exactly, and the reason is structural</h2>
 * Upstream fires it from a {@code @Inject(method = "close", at = @At("TAIL"))} on
 * {@code net.minecraft.client.Minecraft} — the single point where the client shuts down.
 * NeoForge 26.2.0.88 has <b>no</b> client-shutdown event (measured: the deployed universal jar's
 * {@code net/neoforged/neoforge/client/event/} contains no such class). The only client-lifetime
 * event that exists is {@code ClientPlayerNetworkEvent.LoggingOut}, which fires on <b>every</b>
 * disconnect from a world, not only on shutdown.
 *
 * <p>So this event is fired from the first {@code LoggingOut} the client sees. Consequence,
 * stated plainly: a listener that counts "the client stopped" will also be told that when the
 * player merely leaves a world back to the title screen. That is a false positive introduced by
 * the mapping, and it is reported once at runtime when the event is first wired.
 *
 * <p>The alternative — leaving a widely used event unwired because one of its two calls is
 * spurious — was judged worse: mods use {@code CLIENT_STOPPING} to flush state, and a spurious
 * flush is recoverable while a never-fired flush is a data-loss bug. This is a deliberate
 * trade recorded here rather than a mapping made quietly.
 */
public final class ClientLifecycleEvents {
	private ClientLifecycleEvents() {
	}

	/**
	 * Called when Minecraft has started and its client is about to tick for the first time.
	 *
	 * <p>This occurs while the splash screen is displayed.
	 */
	public static final Event<ClientStarted> CLIENT_STARTED = EventFactory.createArrayBacked(ClientStarted.class, callbacks -> client -> {
		for (ClientStarted callback : callbacks) {
			callback.onClientStarted(client);
		}
	});

	/**
	 * Called when Minecraft's client begins to stop. This is caused by quitting while in game, or
	 * closing the game window.
	 *
	 * <p>This will be called before the integrated server is stopped if it is running.
	 *
	 * <p>See the class Javadoc: on Forbric this also fires when the player leaves a world without
	 * quitting.
	 */
	public static final Event<ClientStopping> CLIENT_STOPPING = EventFactory.createArrayBacked(ClientStopping.class, callbacks -> client -> {
		for (ClientStopping callback : callbacks) {
			callback.onClientStopping(client);
		}
	});

	@FunctionalInterface
	public interface ClientStarted {
		void onClientStarted(Minecraft client);
	}

	@FunctionalInterface
	public interface ClientStopping {
		void onClientStopping(Minecraft client);
	}
}
