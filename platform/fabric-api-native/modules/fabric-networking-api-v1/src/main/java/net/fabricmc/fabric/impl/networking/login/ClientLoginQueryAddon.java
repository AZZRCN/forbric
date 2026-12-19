package net.fabricmc.fabric.impl.networking.login;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import io.netty.channel.ChannelFutureListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking;
import net.fabricmc.fabric.api.networking.v1.FriendlyByteBufs;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

/**
 * The client half of the login-query protocol: one instance per
 * {@code ClientHandshakePacketListenerImpl}.
 *
 * <h2>What the host provides, and what it does not</h2>
 * {@code ClientHandshakePacketListenerImpl.handleCustomQuery(ClientboundCustomQueryPacket)} is
 * public, and its whole body is: update the connecting-screen status to "negotiating", then send
 * a {@code ServerboundCustomQueryAnswerPacket} with a <b>null</b> payload. Measured 2026-10-26
 * with {@code javap -p -c}: the {@code aconst_null} at the answer's construction is the host
 * saying "not understood" for every query, unconditionally. It is not a hook, and the query's
 * bytes never reach a handler either, because the codec discards them (see
 * {@link LoginQueryPayloadHelper}). So both halves are this module's:
 * {@code ClientboundCustomQueryPacketMixin} keeps the bytes, and
 * {@code ClientLoginQueryMixin} answers a query whose channel has a receiver <i>before</i> the
 * host sends its null answer, cancelling the host's remainder when it does.
 *
 * <h2>A query whose channel has no receiver</h2>
 * The host's own answer — a null payload, i.e. "not understood" — is left to run, which is
 * exactly upstream's behaviour and exactly what makes
 * {@code ServerLoginNetworking.LoginQueryResponseHandler.receive(..., understood=false,
 * FriendlyByteBufs.empty(), ...)} reachable. The module does not fabricate an answer for a
 * channel nobody registered.
 */
public final class ClientLoginQueryAddon {

	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-networking-api-v1/login");

	/** The global receivers, shared by every client login connection. */
	private static final LoginQueryRegistry<ClientLoginNetworking.LoginQueryRequestHandler> GLOBAL =
			new LoginQueryRegistry<>("client-side");

	/** @see ClientLoginNetworking#registerGlobalReceiver(Identifier, ClientLoginNetworking.LoginQueryRequestHandler) */
	public static boolean registerGlobalReceiver(Identifier channelName,
			ClientLoginNetworking.LoginQueryRequestHandler handler) {
		return GLOBAL.register(channelName, handler);
	}

	/** @see ClientLoginNetworking#unregisterGlobalReceiver(Identifier) */
	public static ClientLoginNetworking.LoginQueryRequestHandler unregisterGlobalReceiver(Identifier channelName) {
		return GLOBAL.unregister(channelName);
	}

	/** @see ClientLoginNetworking#getGlobalReceivers() */
	public static java.util.Set<Identifier> globalChannels() {
		return GLOBAL.channels();
	}

	private static final Map<ClientHandshakePacketListenerImpl, ClientLoginQueryAddon> ADDONS =
			Collections.synchronizedMap(new IdentityHashMap<>());

	/**
	 * The client login connection in progress, or null.
	 *
	 * <p>{@code ClientLoginNetworking.registerReceiver(Identifier, ...)} takes no listener — that
	 * is upstream's signature — so it has to resolve the connection the client is using. A client
	 * has exactly one login connection at a time, which is the same argument
	 * {@code ClientConfigurationNetworking} already uses for its listener tracker.
	 */
	private static volatile ClientLoginQueryAddon current;

	private final ClientHandshakePacketListenerImpl listener;
	private final Minecraft client;
	private final Connection connection;

	/** Per-listener receivers: the ones registered with no listener, resolved to this connection. */
	private final Map<Identifier, ClientLoginNetworking.LoginQueryRequestHandler> localHandlers =
			Collections.synchronizedMap(new LinkedHashMap<>());

	private boolean firstResponse = true;

	private ClientLoginQueryAddon(ClientHandshakePacketListenerImpl listener, Minecraft client, Connection connection) {
		this.listener = listener;
		this.client = client;
		this.connection = connection;
	}

	// ------------------------------------------------------------------
	// Lifecycle
	// ------------------------------------------------------------------

	/** Create and record the addon; called by {@code ClientLoginListenerInit} at the constructor RETURN. */
	public static ClientLoginQueryAddon create(ClientHandshakePacketListenerImpl listener, Minecraft client,
			Connection connection) {
		ClientLoginQueryAddon addon = new ClientLoginQueryAddon(listener, client, connection);
		ADDONS.put(listener, addon);
		current = addon;
		return addon;
	}

	/** Forget this connection's addon; called from the listener's {@code onDisconnect}. */
	public static void release(ClientHandshakePacketListenerImpl listener) {
		ClientLoginQueryAddon removed = ADDONS.remove(listener);

		if (current == removed) {
			current = null;
		}
	}

	/** @return the addon for this listener, or null when there is none */
	public static ClientLoginQueryAddon get(ClientHandshakePacketListenerImpl listener) {
		return listener == null ? null : ADDONS.get(listener);
	}

	/**
	 * The addon for the login connection in progress.
	 *
	 * @throws IllegalStateException when the client is not logging in, with upstream's message
	 */
	public static ClientLoginQueryAddon requireCurrent(String what) {
		ClientLoginQueryAddon addon = current;

		if (addon == null) {
			throw new IllegalStateException("Cannot " + what + " while client is not logging in!");
		}

		return addon;
	}

	// ------------------------------------------------------------------
	// Receivers
	// ------------------------------------------------------------------

	/** @return the receiver for a channel: the per-listener one first, then the global one */
	ClientLoginNetworking.LoginQueryRequestHandler handlerFor(Identifier channelName) {
		ClientLoginNetworking.LoginQueryRequestHandler local = localHandlers.get(channelName);

		if (local != null) {
			return local;
		}

		return GLOBAL.get(channelName);
	}

	/** @return false when the channel already had a per-listener receiver */
	public boolean registerChannel(Identifier channelName, ClientLoginNetworking.LoginQueryRequestHandler handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");

		synchronized (localHandlers) {
			return localHandlers.putIfAbsent(channelName, handler) == null;
		}
	}

	/** @return the previous per-listener receiver, or null */
	public ClientLoginNetworking.LoginQueryRequestHandler unregisterChannel(Identifier channelName) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		return localHandlers.remove(channelName);
	}

	// ------------------------------------------------------------------
	// Answering
	// ------------------------------------------------------------------

	/**
	 * Route one query to a receiver and, when there is one, send the answer.
	 *
	 * <p>The order is upstream's {@code ClientLoginNetworkAddon#handlePacket}: fire
	 * {@link ClientLoginConnectionEvents#QUERY_START} on the first query this connection received,
	 * find a receiver, call it, and send its future's result as a
	 * {@code ServerboundCustomQueryAnswerPacket}. A future result of {@code null} means "not
	 * understood" and is sent as an absent payload, exactly as the host would.
	 *
	 * @return true when the query was answered here and the caller must cancel the host's own
	 *         null answer; false when the host's answer should run instead
	 */
	public boolean handleQuery(ClientboundCustomQueryPacket packet) {
		if (!(packet.payload() instanceof FriendlyByteBufLoginQueryRequestPayload payload)) {
			// Not ours. Every query is decoded by this module's codec mixin, so this means a
			// second codec replaced it; the host's "not understood" answer is the honest response.
			return false;
		}

		if (firstResponse) {
			firstResponse = false;
			NetworkingProbe.fired("ClientLoginConnectionEvents.QUERY_START");
			ClientLoginConnectionEvents.QUERY_START.invoker().onLoginQueryStart(listener, client);
		}

		Identifier channelName = payload.id();
		ClientLoginNetworking.LoginQueryRequestHandler handler = handlerFor(channelName);

		if (handler == null) {
			LOGGER.debug("No client receiver registered for login query channel {}; answering 'not understood'",
					channelName);
			return false;
		}

		FriendlyByteBuf buf = FriendlyByteBufs.slice(payload.data());
		List<ChannelFutureListener> callbacks = new ArrayList<>();
		CompletableFuture<FriendlyByteBuf> future;

		try {
			future = handler.receive(client, listener, buf, callbacks::add);
		} catch (Throwable t) {
			LOGGER.error("Encountered exception while handling a login query on channel \"{}\"", channelName, t);
			throw t;
		}

		if (future == null) {
			// A receiver that answers null is the "never invoke me" shape this module refuses
			// everywhere else. Reported and thrown rather than sending an answer that means
			// something different from what the receiver intended.
			throw new IllegalStateException("[Forbric] ClientLoginNetworking.LoginQueryRequestHandler.receive"
					+ " returned null for channel " + channelName + "; it must return a completed future whose value"
					+ " may be null, not a null future.");
		}

		int transactionId = packet.transactionId();
		future.thenAccept(result -> {
			ServerboundCustomQueryAnswerPacket answer = new ServerboundCustomQueryAnswerPacket(transactionId,
					result == null ? null : new FriendlyByteBufLoginQueryResponse(result));
			NetworkingProbe.fired("ClientLoginNetworking.query-answered");

			connection.send(answer, operation -> {
				for (ChannelFutureListener callback : callbacks) {
					callback.operationComplete(operation);
				}
			});
		});

		return true;
	}

	@Override
	public String toString() {
		return "ClientLoginQueryAddon[pending=" + localHandlers.size() + "]";
	}
}
