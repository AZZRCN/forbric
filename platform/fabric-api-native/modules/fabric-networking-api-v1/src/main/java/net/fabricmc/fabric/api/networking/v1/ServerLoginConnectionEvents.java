package net.fabricmc.fabric.api.networking.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for the lifecycle of a server-side <b>login</b> connection.
 *
 * <h2>Forbric: which of the three fire, and from where (measured 2026-10-25, QUERY_START added 2026-10-26)</h2>
 * <p>{@link #INIT} is a real event. It fires from this module's {@code ServerLoginListenerInit} mixin at the
 * RETURN of {@code ServerLoginPacketListenerImpl}'s constructor, which is upstream's own anchor: upstream's
 * {@code ServerLoginPacketListenerImplMixin} carries {@code @Inject(method = "<init>", at = @At("RETURN"))}
 * and calls its login addon's {@code lateInit} there (read with {@code javap -p -v} on
 * {@code fabric-networking-api-v1-6.3.4+2989c6a09e.jar}). Measured with {@code javap -p} on
 * {@code minecraft-patched-26.2.0.88.jar}: the deployed class declares exactly one constructor,
 * {@code ServerLoginPacketListenerImpl(MinecraftServer, Connection, boolean)}, so {@code "<init>"} needs no
 * descriptor. The constructor runs when the server accepts a login connection, i.e. before the first login
 * packet is handled, which is what a listener that needs to take part in the handshake requires.
 *
 * <p>{@link #QUERY_START} is a real event as of 2026-10-26, fired from
 * {@code ServerLoginQueryAddon.queryTick()} on the first tick in which the host is about to finish the
 * login - upstream's own occasion ({@code ServerLoginNetworkAddon.queryTick} fires it before
 * {@code verifyLoginAndFinishConnectionSetup} on the first query tick). The {@link LoginPacketSender}
 * handed to a listener is that connection's own login addon: its
 * {@link LoginPacketSender#createPacket(net.minecraft.resources.Identifier,
 * net.minecraft.network.FriendlyByteBuf)} produces a real {@code ClientboundCustomQueryPacket} with a
 * freshly allocated transaction id, and the transaction id is remembered so the answer can be routed back.
 * The {@link ServerLoginNetworking.LoginSynchronizer} is the addon's wait queue, which the mixin's
 * {@code queryTick()} drains before letting the login proceed.
 *
 * <p>{@link #DISCONNECT} is a real event as of 2026-10-26. Upstream fires it from its login addon's
 * {@code invokeDisconnectEvent}, i.e. a login that ends <i>during</i> the handshake. The host reaches
 * {@code ServerLoginPacketListenerImpl#onDisconnect} for that case through
 * {@code Connection#handleDisconnection}, which {@code ServerConnectionListener#tick} calls once a
 * login connection is no longer open. This module's {@code ServerLoginListenerInit} mixin is at that
 * method (it drops the login addon there), so the constant moved from
 * {@code NetworkingUnwiredEvent.create(...)} to a real array-backed event fired from there.
 *
 * <p>The drive that made the refusal false is measured, not assumed: the acceptance test mod opens a
 * <b>real TCP client connection back to the dedicated server</b>, sends a
 * {@code ServerboundHelloPacket} whose username the host rejects, and the server's own
 * {@code onDisconnect} runs for it. That run asserts the event fired exactly once, that the
 * {@code DisconnectionDetails} on that connection carries the reason the peer caused (the text the
 * peer received in {@code ClientboundLoginDisconnectPacket} - the host uses one component for both),
 * and the negative control in the same run: a second connection that completes its login and is then
 * dropped during configuration must NOT fire this constant. See {@code LoginDisconnectDrive} in
 * {@code platform/fabric-api-native/testmod}.
 */
public final class ServerLoginConnectionEvents {

	public static final Event<Init> INIT = EventFactory.createArrayBacked(Init.class, callbacks -> (handler, server) -> {
		for (Init callback : callbacks) {
			callback.onLoginInit(handler, server);
		}
	});

	/**
	 * Fired once per login connection, on the first tick in which the host is ready to finish the
	 * login and before any query is sent.
	 *
	 * <p>A listener registers its receivers and sends its first queries from here; the login does
	 * not proceed until every query has been answered and every future passed to the synchroniser
	 * is done.
	 */
	public static final Event<QueryStart> QUERY_START = EventFactory.createArrayBacked(QueryStart.class,
			callbacks -> (handler, server, sender, synchronizer) -> {
				for (QueryStart callback : callbacks) {
					callback.onLoginStart(handler, server, sender, synchronizer);
				}
			});

	/**
	 * Fired once for a server-side login connection that ends <i>during</i> the handshake, after the
	 * connection is closed and before it is forgotten, with the connection's own
	 * {@code onDisconnect} as the anchor.
	 */
	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(Disconnect.class,
			callbacks -> (handler, server) -> {
				for (Disconnect callback : callbacks) {
					callback.onLoginDisconnect(handler, server);
				}
			});

	private ServerLoginConnectionEvents() {
	}

	@FunctionalInterface
	public interface Init {
		void onLoginInit(ServerLoginPacketListenerImpl handler, MinecraftServer server);
	}

	@FunctionalInterface
	public interface QueryStart {
		/**
		 * @param handler      the login listener; pass it to
		 *                     {@link ServerLoginNetworking#registerReceiver} to register a
		 *                     receiver for this connection only
		 * @param server       the server
		 * @param sender       creates and sends login queries to the client
		 * @param synchronizer delays the login until the futures it is given are done
		 */
		void onLoginStart(ServerLoginPacketListenerImpl handler, MinecraftServer server, LoginPacketSender sender,
				ServerLoginNetworking.LoginSynchronizer synchronizer);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onLoginDisconnect(ServerLoginPacketListenerImpl handler, MinecraftServer server);
	}
}
