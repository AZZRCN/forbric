package net.fabricmc.fabric.api.networking.v1;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.impl.networking.login.ServerLoginQueryAddon;

/**
 * Server-side login-phase query networking.
 *
 * <h2>Implemented 2026-10-26: the protocol is this module's own</h2>
 * Fabric's login queries are its own query/response exchange inside the <b>vanilla login
 * protocol</b>: the server sends a {@code ClientboundCustomQueryPacket} (transaction id + channel
 * id + raw bytes), the client answers with a {@code ServerboundCustomQueryAnswerPacket} carrying
 * the same transaction id, and the login is held open until every outstanding answer and every
 * registered synchroniser future is done. There is no {@code CustomPacketPayload} involved on
 * either side, which is why this class deals in {@link FriendlyByteBuf}.
 *
 * <p>On NeoForge 26.2 the packets exist on both sides and the <b>server's answer handler is a
 * refusal</b>: measured 2026-10-26 with {@code javap -p -c} on
 * {@code minecraft-patched-26.2.0.88.jar},
 * {@code ServerLoginPacketListenerImpl.handleCustomQueryPacket(ServerboundCustomQueryAnswerPacket)}
 * is {@code 0: aload_0, 1: getstatic
 * ServerCommonPacketListenerImpl.DISCONNECT_UNEXPECTED_QUERY, 4: invokevirtual disconnect(Component),
 * 7: return}. Three mixins give this module a path that does not depend on replacing that:
 *
 * <ul>
 *   <li>{@code ServerLoginPacketListenerImplMixin} equivalents in
 *       {@code fabric-networking-api-v1.login.mixins.json}:
 *       {@code ServerLoginQueryAnswerMixin} routes an answer this module recognises to its
 *       receiver and leaves everything else to that disconnect, and
 *       {@code ServerLoginQueryTickMixin} holds the login open while query futures are pending;
 *   <li>{@code ClientboundCustomQueryPacketMixin} and
 *       {@code ServerboundCustomQueryAnswerPacketMixin} replace the host's two payload codecs,
 *       which otherwise discard the bytes before any handler can see them.
 * </ul>
 *
 * <h2>What is still not reproduced</h2>
 * <ul>
 *   <li>{@link #registerGlobalReceiver}/{@link #registerReceiver} reject a channel name longer
 *       than 128 characters (upstream's limit) but do <b>not</b> reject upstream's "reserved
 *       common channels" ({@code minecraft:register} and friends). Those names are reserved by
 *       the play/configuration channel-registration protocol; login queries do not have a
 *       registration payload, so this module has no list to consult and does not invent one.
 *   <li>The compression packet is sent by the host after the queries finish, so login-query
 *       traffic is uncompressed here; upstream sends compression first and queries compressed.
 *       See {@link ServerLoginQueryAddon}.
 * </ul>
 */
public final class ServerLoginNetworking {

	private ServerLoginNetworking() {
	}

	/**
	 * Registers a handler for a query-response channel, on every connection present and future.
	 *
	 * @param channelName the channel id
	 * @param handler     the handler
	 * @return false when a handler was already registered for the channel, and nothing changed
	 */
	public static boolean registerGlobalReceiver(Identifier channelName, LoginQueryResponseHandler handler) {
		return ServerLoginQueryAddon.registerGlobalReceiver(channelName, handler);
	}

	/**
	 * Removes the global handler for a channel.
	 *
	 * @return the previous handler, or null when the channel had none
	 */
	public static LoginQueryResponseHandler unregisterGlobalReceiver(Identifier channelName) {
		return ServerLoginQueryAddon.unregisterGlobalReceiver(channelName);
	}

	/** The channels that currently have a global handler, as a copy. */
	public static Set<Identifier> getGlobalReceivers() {
		return ServerLoginQueryAddon.globalChannels();
	}

	/**
	 * Registers a handler for one login connection only.
	 *
	 * <p>Intended to be called from {@link ServerLoginConnectionEvents#QUERY_START}, which hands
	 * the listener over. The receiver is consulted before the global one.
	 *
	 * @return false when this listener already had a handler for the channel, and nothing changed
	 * @throws IllegalStateException when the listener has no login-query state, which means it was
	 *                               not built by the host's login path and a receiver registered
	 *                               on it would never be called
	 */
	public static boolean registerReceiver(ServerLoginPacketListenerImpl listener, Identifier channelName,
			LoginQueryResponseHandler handler) {
		Objects.requireNonNull(listener, "Packet listener cannot be null");
		return ServerLoginQueryAddon.require(listener, "ServerLoginNetworking.registerReceiver").registerChannel(
				channelName, handler);
	}

	/**
	 * Removes this listener's handler for a channel.
	 *
	 * @return the previous handler, or null when this listener had none
	 * @throws IllegalStateException when the listener has no login-query state
	 */
	public static LoginQueryResponseHandler unregisterReceiver(ServerLoginPacketListenerImpl listener,
			Identifier channelName) {
		Objects.requireNonNull(listener, "Packet listener cannot be null");
		return ServerLoginQueryAddon.require(listener, "ServerLoginNetworking.unregisterReceiver")
				.unregisterChannel(channelName);
	}

	/**
	 * The server of a login listener.
	 *
	 * @throws IllegalStateException when the listener has no login-query state
	 */
	public static MinecraftServer getServer(ServerLoginPacketListenerImpl listener) {
		Objects.requireNonNull(listener, "Packet listener cannot be null");
		return ServerLoginQueryAddon.require(listener, "ServerLoginNetworking.getServer").server();
	}

	/**
	 * The sender that sends queries to the connected client.
	 *
	 * @throws IllegalStateException when the listener has no login-query state
	 */
	public static LoginPacketSender getSender(ServerLoginPacketListenerImpl listener) {
		Objects.requireNonNull(listener, "Packet listener cannot be null");
		return ServerLoginQueryAddon.require(listener, "ServerLoginNetworking.getSender");
	}

	@FunctionalInterface
	public interface LoginQueryResponseHandler {
		/**
		 * Handles an incoming query answer.
		 *
		 * <p>Executed on netty's event loop, so work that needs the game must be scheduled on the
		 * server thread; {@link LoginSynchronizer#waitFor(Future)} is the supported way to make
		 * the login wait for it.
		 *
		 * <p><b>Check {@code understood} before reading {@code buf}.</b> A client with no receiver
		 * for the channel answers "not understood": {@code understood} is false and {@code buf} is
		 * empty.
		 *
		 * @param server          the server
		 * @param handler         the listener that received the answer
		 * @param understood      whether the client understood the query
		 * @param buf             the answer's payload, or an empty buffer
		 * @param synchronizer    delays the login until the futures it is given are done
		 * @param responseSender  the sender for follow-up queries
		 */
		void receive(MinecraftServer server, ServerLoginPacketListenerImpl handler, boolean understood,
				FriendlyByteBuf buf, LoginSynchronizer synchronizer, PacketSender responseSender);
	}

	/**
	 * Allows blocking client log-in until all futures passed into
	 * {@link LoginSynchronizer#waitFor(Future)} are completed.
	 */
	@FunctionalInterface
	public interface LoginSynchronizer {
		/**
		 * Makes the login wait for {@code future}. A future that completes exceptionally is
		 * reported by this module and does not block the login forever; a cancelled future counts
		 * as done, which is upstream's behaviour.
		 */
		void waitFor(Future<?> future);
	}
}
