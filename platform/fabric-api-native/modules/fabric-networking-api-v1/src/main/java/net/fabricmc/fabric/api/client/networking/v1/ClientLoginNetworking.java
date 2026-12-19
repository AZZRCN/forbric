package net.fabricmc.fabric.api.client.networking.v1;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import io.netty.channel.ChannelFutureListener;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.impl.networking.login.ClientLoginQueryAddon;

/**
 * Client-side login-phase query networking.
 *
 * <h2>Implemented 2026-10-26, against the host's own answer path</h2>
 * The deployed host's client half is public but <b>inert</b>: measured 2026-10-26 with
 * {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar},
 * {@code ClientHandshakePacketListenerImpl.handleCustomQuery(ClientboundCustomQueryPacket)}
 * updates the connecting screen to "negotiating" and then sends a
 * {@code ServerboundCustomQueryAnswerPacket} with an {@code aconst_null} payload — "not
 * understood", unconditionally. The query's bytes never reach a handler either, because
 * {@code ClientboundCustomQueryPacket.readPayload} discards them. Both gaps are closed by this
 * module's own mixins ({@code ClientboundCustomQueryPacketMixin} keeps the bytes;
 * {@code ClientLoginQueryMixin} answers before the host's null answer and cancels only that
 * remainder); this class is the registration surface over them.
 *
 * <p>The client cannot initiate a login query, exactly as upstream documents: the protocol only
 * lets the client answer the server's queries.
 *
 * <p>Not reproduced: upstream rejects its "reserved common channel" names here too. Those names
 * belong to the play/configuration registration payload, which login queries do not have; this
 * module does not invent a list.
 */
public final class ClientLoginNetworking {

	private ClientLoginNetworking() {
	}

	/**
	 * Registers a handler for a query-request channel, on every connection present and future.
	 *
	 * @return false when a handler was already registered for the channel, and nothing changed
	 */
	public static boolean registerGlobalReceiver(Identifier channelName, LoginQueryRequestHandler handler) {
		return ClientLoginQueryAddon.registerGlobalReceiver(channelName, handler);
	}

	/**
	 * Removes the global handler for a channel.
	 *
	 * @return the previous handler, or null when the channel had none
	 */
	public static LoginQueryRequestHandler unregisterGlobalReceiver(Identifier channelName) {
		return ClientLoginQueryAddon.unregisterGlobalReceiver(channelName);
	}

	/** The channels that currently have a global handler, as a copy. */
	public static Set<Identifier> getGlobalReceivers() {
		return ClientLoginQueryAddon.globalChannels();
	}

	/**
	 * Registers a handler for the login connection in progress only. Intended to be called from
	 * {@link ClientLoginConnectionEvents#QUERY_START}.
	 *
	 * @return false when the connection already had a handler for the channel, and nothing changed
	 * @throws IllegalStateException when the client is not logging in, with upstream's message
	 */
	public static boolean registerReceiver(Identifier channelName, LoginQueryRequestHandler handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");
		return ClientLoginQueryAddon.requireCurrent("register receiver").registerChannel(channelName, handler);
	}

	/**
	 * Removes the current connection's handler for a channel.
	 *
	 * @return the previous handler, or null when the connection had none
	 * @throws IllegalStateException when the client is not logging in, with upstream's message
	 */
	public static LoginQueryRequestHandler unregisterReceiver(Identifier channelName) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		return ClientLoginQueryAddon.requireCurrent("unregister receiver").unregisterChannel(channelName);
	}

	@FunctionalInterface
	public interface LoginQueryRequestHandler {
		/**
		 * Handles an incoming query request.
		 *
		 * <p>Executed on netty's event loop, so work that needs the game must be scheduled on the
		 * client thread. The returned future delays the answer: the answer packet is sent when it
		 * completes, and a value of {@code null} tells the server the client did not understand
		 * the query.
		 *
		 * @param client            the client
		 * @param handler           the listener that received the query
		 * @param buf               the query's payload
		 * @param callbacksConsumer listeners invoked when the answer packet has been written
		 * @return a future carrying the answer payload; must not be null itself
		 */
		CompletableFuture<FriendlyByteBuf> receive(Minecraft client, ClientHandshakePacketListenerImpl handler,
				FriendlyByteBuf buf, Consumer<ChannelFutureListener> callbacksConsumer);
	}
}
