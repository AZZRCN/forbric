package net.fabricmc.fabric.api.client.networking.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for the lifecycle of a client-side <b>login</b> connection.
 *
 * <h2>Forbric: which of the three fire, and from where (measured 2026-10-25, QUERY_START added 2026-10-26)</h2>
 * <p>{@link #INIT} is a real event. It fires from this module's {@code ClientLoginListenerInit} mixin at the
 * RETURN of {@code ClientHandshakePacketListenerImpl}'s constructor, which is upstream's own occasion and
 * not an approximation of it: upstream's {@code ClientHandshakePacketListenerImplMixin} carries
 * {@code @Inject(method = "<init>", at = @At("RETURN"))}, calls its login addon's {@code lateInit} there,
 * and {@code ClientLoginNetworkAddon.invokeInitEvent} invokes this constant. Measured with
 * {@code javap -p -v} on {@code minecraft-patched-26.2.0.88.jar} and on
 * {@code fabric-networking-api-v1-6.3.4+2989c6a09e.jar}: the deployed class declares exactly one
 * constructor, {@code ClientHandshakePacketListenerImpl(Connection, Minecraft, ServerData, Screen, boolean,
 * Duration, Consumer, LevelLoadTracker, TransferState)}, and the upstream mixin's annotation names that
 * anchor. The constructor runs when the client's login connection is created, i.e. before any login packet
 * arrives, which is what a listener that needs to install itself before the handshake requires.
 *
 * <p>{@link #QUERY_START} is a real event as of 2026-10-26, fired from
 * {@code ClientLoginQueryAddon.handleQuery} on the first query this connection received - upstream's own
 * occasion ({@code ClientLoginNetworkAddon.handlePacket} sets its {@code firstResponse} flag the same
 * way). A listener registers a receiver for this connection with
 * {@link ClientLoginNetworking#registerReceiver}, which resolves the login connection in progress.
 *
 * <p>{@link #DISCONNECT} is a real event as of 2026-10-26. Upstream fires it from the same addon's
 * {@code invokeDisconnectEvent}, which the deployed source reaches through
 * {@code Connection#handleDisconnection} - the client's own tick calls it once the login connection is
 * no longer open, and only then does {@code ClientHandshakePacketListenerImpl#onDisconnect} run. The
 * host's <i>listener</i> is therefore the anchor, and this module's {@code ClientLoginListenerInit}
 * mixin is already at that method (it forgets the connection's login addon there), so the constant
 * moved from {@code NetworkingUnwiredEvent.create(...)} to a real array-backed event fired from there.
 *
 * <p>The drive that made the refusal false is measured, not assumed: the client probe opens a
 * <b>second real connection to the integrated server</b> it is already playing on, sends a
 * {@code ServerboundHelloPacket} the server rejects, and the client's own login listener's
 * {@code onDisconnect} then runs. That run asserts the event fired exactly once, that the
 * connection's {@code DisconnectionDetails} carries the reason the server sent for the rejected
 * hello, and the negative control in the same run: the ordinary login that joined the world must NOT
 * fire it. See {@code ConnectionDisconnectDrive} in {@code probe/clientcheck}.
 */
public final class ClientLoginConnectionEvents {

	public static final Event<Init> INIT = EventFactory.createArrayBacked(Init.class, callbacks -> (handler, client) -> {
		for (Init callback : callbacks) {
			callback.onLoginStart(handler, client);
		}
	});

	/**
	 * Fired once per login connection, when the first query request arrives, before the query is
	 * dispatched to a receiver.
	 */
	public static final Event<QueryStart> QUERY_START = EventFactory.createArrayBacked(QueryStart.class,
			callbacks -> (handler, client) -> {
				for (QueryStart callback : callbacks) {
					callback.onLoginQueryStart(handler, client);
				}
			});

	/**
	 * Fired once for a client-side login connection that ends <i>during</i> the handshake, from the
	 * login listener's own {@code onDisconnect}.
	 */
	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(Disconnect.class,
			callbacks -> (handler, client) -> {
				for (Disconnect callback : callbacks) {
					callback.onLoginDisconnect(handler, client);
				}
			});

	private ClientLoginConnectionEvents() {
	}

	@FunctionalInterface
	public interface Init {
		void onLoginStart(ClientHandshakePacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface QueryStart {
		void onLoginQueryStart(ClientHandshakePacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onLoginDisconnect(ClientHandshakePacketListenerImpl handler, Minecraft client);
	}
}
