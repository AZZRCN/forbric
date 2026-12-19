package net.fabricmc.fabric.impl.networking.login;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.channel.ChannelFutureListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.FriendlyByteBufs;
import net.fabricmc.fabric.api.networking.v1.LoginPacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

/**
 * The server half of the login-query protocol: one instance per {@code ServerLoginPacketListenerImpl}.
 *
 * <h2>What it is, in the deployed host's terms</h2>
 * A login query is a {@code ClientboundCustomQueryPacket} 鈥?a transaction id plus a channel id
 * plus raw bytes 鈥?sent <b>before</b> the login finishes, and answered by a
 * {@code ServerboundCustomQueryAnswerPacket} carrying the same transaction id. The host has both
 * packets in the login protocol and a client-side handler that answers every query with "not
 * understood"; what it does not have is any way for a mod to send one or to read the answer. On
 * the server, the host's answer handler is a <b>refusal</b>:
 * {@code ServerLoginPacketListenerImpl.handleCustomQueryPacket} disassembles to
 * {@code aload_0 / getstatic DISCONNECT_UNEXPECTED_QUERY / invokevirtual disconnect / return}
 * (measured 2026-10-26 with {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}).
 * {@code ServerLoginQueryAnswerMixin} consults this class first and cancels only when
 * {@link #handleAnswer} claims the packet; anything it does not claim reaches that disconnect
 * unchanged.
 *
 * <h2>The synchroniser, reproduced rather than invented</h2>
 * Upstream's {@code ServerLoginNetworkAddon} holds the login open by making the host's
 * {@code tick} call {@code queryTick()} before {@code verifyLoginAndFinishConnectionSetup}, and
 * {@code queryTick()} answers "the login may proceed" only when every transaction id it sent has
 * been answered <b>and</b> every {@link Future} a receiver passed to
 * {@link ServerLoginNetworking.LoginSynchronizer#waitFor(Future)} is done. That is the whole of
 * the synchroniser semantics, and it is what {@link #queryTick()} and
 * {@code ServerLoginQueryTickMixin} reproduce.
 *
 * <h2>What this class does NOT do, and why</h2>
 * Upstream sends the compression packet before the first query so queries arrive compressed.
 * This implementation lets the host send it where the host sends it 鈥?inside
 * {@code verifyLoginAndFinishConnectionSetup}, i.e. <b>after</b> the queries finish 鈥?so queries
 * travel uncompressed. The protocol allows both orders (compression is switched on by a login
 * packet, and any login packet may precede it); the only difference is that a large query is not
 * compressed. Reported as a divergence.
 */
public final class ServerLoginQueryAddon implements LoginPacketSender {

	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-networking-api-v1/login");

	/** The global receivers, shared by every login connection on the server side. */
	private static final LoginQueryRegistry<ServerLoginNetworking.LoginQueryResponseHandler> GLOBAL =
			new LoginQueryRegistry<>("server-side");

	/** @see ServerLoginNetworking#registerGlobalReceiver(Identifier, ServerLoginNetworking.LoginQueryResponseHandler) */
	public static boolean registerGlobalReceiver(Identifier channelName,
			ServerLoginNetworking.LoginQueryResponseHandler handler) {
		return GLOBAL.register(channelName, handler);
	}

	/** @see ServerLoginNetworking#unregisterGlobalReceiver(Identifier) */
	public static ServerLoginNetworking.LoginQueryResponseHandler unregisterGlobalReceiver(Identifier channelName) {
		return GLOBAL.unregister(channelName);
	}

	/** @see ServerLoginNetworking#getGlobalReceivers() */
	public static Set<Identifier> globalChannels() {
		return GLOBAL.channels();
	}

	/** Per-listener state, keyed by identity: two login listeners must never share an addon. */
	private static final Map<ServerLoginPacketListenerImpl, ServerLoginQueryAddon> ADDONS =
			Collections.synchronizedMap(new IdentityHashMap<>());

	private final ServerLoginPacketListenerImpl listener;
	private final Connection connection;
	private final MinecraftServer minecraftServer;

	/** Transaction id to channel, for every query this addon created. */
	private final Map<Integer, Identifier> channels = new ConcurrentHashMap<>();

	/** Futures a receiver asked the login to wait for. */
	private final Queue<Future<?>> waits = new ConcurrentLinkedQueue<>();

	/** Per-listener receivers: the ones registered with a listener rather than globally. */
	private final Map<Identifier, ServerLoginNetworking.LoginQueryResponseHandler> localHandlers =
			Collections.synchronizedMap(new LinkedHashMap<>());

	private final AtomicInteger nextTransactionId = new AtomicInteger();
	private boolean firstQueryTick = true;

	private ServerLoginQueryAddon(ServerLoginPacketListenerImpl listener, Connection connection, MinecraftServer server) {
		this.listener = listener;
		this.connection = connection;
		this.minecraftServer = server;
	}

	// ------------------------------------------------------------------
	// Lifecycle
	// ------------------------------------------------------------------

	/**
	 * Create and record the addon for {@code listener}. Called by {@code ServerLoginListenerInit}
	 * at the RETURN of the host's constructor, which is upstream's own anchor for the same thing.
	 */
	public static ServerLoginQueryAddon create(ServerLoginPacketListenerImpl listener, Connection connection,
			MinecraftServer server) {
		ServerLoginQueryAddon addon = new ServerLoginQueryAddon(listener, connection, server);
		ADDONS.put(listener, addon);
		return addon;
	}

	/** Remove the addon when the connection ends; a later lookup must not answer for it. */
	public static void release(ServerLoginPacketListenerImpl listener) {
		ADDONS.remove(listener);
	}

	/** @return the addon for this listener, or null when there is none */
	public static ServerLoginQueryAddon get(ServerLoginPacketListenerImpl listener) {
		return listener == null ? null : ADDONS.get(listener);
	}

	/**
	 * The addon for {@code listener}, or a throw naming the surface that asked.
	 *
	 * <p>Deliberately not a null return: a caller that gets null would turn
	 * {@code ServerLoginNetworking.getSender(listener)} into a {@code NullPointerException}
	 * somewhere else, which is not an account of what went wrong.
	 */
	public static ServerLoginQueryAddon require(ServerLoginPacketListenerImpl listener, String what) {
		Objects.requireNonNull(listener, "Packet listener cannot be null");
		ServerLoginQueryAddon addon = ADDONS.get(listener);

		if (addon == null) {
			throw new IllegalStateException("[Forbric] " + what + " has no login-query state for this listener:"
					+ " the listener was not constructed through the host's login path, so a query sent from here"
					+ " would never be answered and its answer would never be routed. Refusing rather than"
					+ " handing out a sender nothing drives.");
		}

		return addon;
	}

	public MinecraftServer server() {
		return minecraftServer;
	}

	// ------------------------------------------------------------------
	// Receivers
	// ------------------------------------------------------------------

	/** @return the receiver for a channel: the per-listener one first, then the global one */
	ServerLoginNetworking.LoginQueryResponseHandler handlerFor(Identifier channelName) {
		ServerLoginNetworking.LoginQueryResponseHandler local = localHandlers.get(channelName);

		if (local != null) {
			return local;
		}

		return GLOBAL.get(channelName);
	}

	/** @return false when the channel already had a per-listener receiver */
	public boolean registerChannel(Identifier channelName, ServerLoginNetworking.LoginQueryResponseHandler handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");

		synchronized (localHandlers) {
			return localHandlers.putIfAbsent(channelName, handler) == null;
		}
	}

	/** @return the previous per-listener receiver, or null */
	public ServerLoginNetworking.LoginQueryResponseHandler unregisterChannel(Identifier channelName) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		return localHandlers.remove(channelName);
	}

	// ------------------------------------------------------------------
	// The tick that holds the login open
	// ------------------------------------------------------------------

	/**
	 * Called once per server tick, from {@code ServerLoginQueryTickMixin}, in place of the host's
	 * call to {@code verifyLoginAndFinishConnectionSetup}.
	 *
	 * @return true when the login may proceed: nothing is waiting to be answered and every future
	 *         a receiver asked for has completed
	 */
	public boolean queryTick() {
		if (firstQueryTick) {
			firstQueryTick = false;
			NetworkingProbe.fired("ServerLoginConnectionEvents.QUERY_START");
			ServerLoginConnectionEvents.QUERY_START.invoker()
					.onLoginStart(listener, minecraftServer, this, this.waits::add);
		}

		Iterator<Future<?>> iterator = waits.iterator();

		while (iterator.hasNext()) {
			Future<?> future = iterator.next();

			if (!future.isDone()) {
				continue;
			}

			try {
				future.get();
			} catch (ExecutionException e) {
				// Upstream consumes the future and drops the error. This module reports it instead:
				// a receiver whose wait failed is a query that did not complete, and the rule here
				// is that such a thing is reported rather than silently ignored.
				Throwable cause = e.getCause() == null ? e : e.getCause();
				NetworkingProbe.reportOnce("login-query-wait-failed:" + cause.getClass().getName(),
						"a ServerLoginNetworking.LoginSynchronizer future completed exceptionally, so the login"
								+ " this receiver was delaying proceeded without it: "
								+ cause.getClass().getName() + ": " + cause.getMessage());
				LOGGER.error("A login-query synchronizer future completed exceptionally for {}", listener.getUserName(),
						cause);
			} catch (InterruptedException | CancellationException ignored) {
				// Upstream ignores both; a cancelled future is done, which is what the login waits for.
			}

			iterator.remove();
		}

		return channels.isEmpty() && waits.isEmpty();
	}

	// ------------------------------------------------------------------
	// Sending and answering
	// ------------------------------------------------------------------

	@Override
	public Packet<?> createPacket(CustomPacketPayload payload) {
		throw new UnsupportedOperationException(
				"Cannot send CustomPayload during login");
	}

	@Override
	public Packet<?> createPacket(Identifier channelName, FriendlyByteBuf buf) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(buf, "Buffer cannot be null");

		int transactionId = nextTransactionId.getAndIncrement();
		// Registered at CREATION rather than at send time. Upstream records it from a `sent` hook,
		// so a packet created and never sent is not answerable there. Here the id is this addon's
		// own, freshly allocated, and an answer for it can only come from the peer this addon is
		// talking to, so the difference is not observable to a mod.
		channels.put(transactionId, channelName);
		return new ClientboundCustomQueryPacket(transactionId,
				new FriendlyByteBufLoginQueryRequestPayload(channelName, buf));
	}

	@Override
	public void sendPacket(Packet<?> packet, ChannelFutureListener callbacks) {
		Objects.requireNonNull(packet, "Packet cannot be null");

		if (callbacks == null) {
			connection.send(packet);
		} else {
			connection.send(packet, callbacks);
		}
	}

	@Override
	public void disconnect(Component reason) {
		Objects.requireNonNull(reason, "Disconnect reason cannot be null");
		connection.disconnect(reason);
	}

	/**
	 * Route one answer, or decline it.
	 *
	 * <p>The order and the return values are upstream's {@code ServerLoginNetworkAddon#handle}:
	 * an unknown transaction id is declined, a known id is consumed even when no receiver is
	 * registered for its channel (so the second answer for one query is declined too), and a
	 * packet whose payload is neither "not understood" nor this module's own response type is
	 * declined. Declining means the caller lets the host's own disconnect run 鈥?it is never a
	 * silent drop.
	 *
	 * @return true when this packet was this addon's and has been handled
	 */
	public boolean handleAnswer(ServerboundCustomQueryAnswerPacket packet) {
		FriendlyByteBuf data = null;

		if (packet.payload() == null) {
			// The peer answered "I did not understand this query". That is a legitimate answer:
			// a client without a receiver for the channel sends exactly this.
		} else if (packet.payload() instanceof FriendlyByteBufLoginQueryResponse response) {
			data = response.data();
		} else {
			// A payload this module did not create. Every answer is decoded by this module's own
			// codec mixin, so this can only mean a second codec replaced ours; either way this
			// packet is not ours to consume.
			LOGGER.warn("Refusing a login query answer whose payload is {} rather than this module's response type;"
							+ " it will go to the host's own handler",
					packet.payload().getClass().getName());
			return false;
		}

		Identifier channelName = channels.remove(packet.transactionId());

		if (channelName == null) {
			LOGGER.warn("Query id {} was answered but no query with that id was sent;"
					+ " it will go to the host's own handler", packet.transactionId());
			return false;
		}

		boolean understood = data != null;
		ServerLoginNetworking.LoginQueryResponseHandler handler = handlerFor(channelName);

		if (handler == null) {
			LOGGER.warn("Query id {} was sent on channel {} but no receiver is registered for it;"
					+ " it will go to the host's own handler", packet.transactionId(), channelName);
			return false;
		}

		FriendlyByteBuf buf = understood ? FriendlyByteBufs.slice(data) : FriendlyByteBufs.empty();
		NetworkingProbe.fired("ServerLoginNetworking.query-answer");

		try {
			handler.receive(minecraftServer, listener, understood, buf, this.waits::add, this);
		} catch (Throwable t) {
			// Upstream logs and rethrows. Rethrowing is the honest option: the handler failed, and
			// swallowing it would leave the login waiting for a future that will never be added.
			LOGGER.error("Encountered exception while handling a login query answer on channel \"{}\"", channelName, t);
			throw t;
		}

		return true;
	}

	@Override
	public String toString() {
		return "ServerLoginQueryAddon[" + listener.getUserName() + ", pending=" + channels.size()
				+ ", waits=" + waits.size() + "]";
	}
}
