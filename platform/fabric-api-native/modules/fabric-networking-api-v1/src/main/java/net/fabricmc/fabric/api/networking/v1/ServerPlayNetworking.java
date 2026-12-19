package net.fabricmc.fabric.api.networking.v1;

import java.util.Objects;
import java.util.Set;

import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientCommonPacketListener;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.impl.networking.NetworkingImpl;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.PacketSenderImpl;
import net.fabricmc.fabric.impl.networking.ReconfigurationState;
import net.fabricmc.fabric.impl.networking.UntrackedPacketListener;

/**
 * Server-side play-phase payload networking: the API a mod uses to receive and send custom payloads
 * on the server.
 *
 * <h2>Faithful in what it means, divergent in when types may be registered</h2>
 * The receiver bookkeeping is this module's own, because Fabric separates payload <i>type</i>
 * registration from <i>receiver</i> registration and NeoForge does not; the dispatcher installed at
 * type-registration time resolves the Fabric receiver at delivery time, so a receiver registered
 * after the type still takes effect — as it does upstream. The one thing that could not be
 * reproduced at the same moment is payload <i>type</i> registration, and
 * {@link PayloadTypeRegistry} states that conflict and proves the workaround.
 */
public final class ServerPlayNetworking {

	private static final ConnectionProtocol PROTOCOL = ConnectionProtocol.PLAY;

	private ServerPlayNetworking() {
	}

	/**
	 * Register a receiver for {@code type} on every play connection.
	 *
	 * @return {@code true} if no receiver was previously registered for the channel
	 */
	public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(CustomPacketPayload.Type<T> type,
			PlayPayloadHandler<T> handler) {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerGlobal(PROTOCOL, PacketFlow.SERVERBOUND, type.id(), handler);
	}

	public static PlayPayloadHandler<?> unregisterGlobalReceiver(Identifier channelName) {
		Objects.requireNonNull(channelName, "channelName");
		return (PlayPayloadHandler<?>) NetworkingImpl.unregisterGlobal(PROTOCOL, PacketFlow.SERVERBOUND, channelName);
	}

	public static Set<Identifier> getGlobalReceivers() {
		return NetworkingImpl.globalChannels(PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static <T extends CustomPacketPayload> boolean registerReceiver(ServerGamePacketListenerImpl listener,
			CustomPacketPayload.Type<T> type, PlayPayloadHandler<T> handler) {
		Objects.requireNonNull(listener, "listener");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerFor(listener, PROTOCOL, PacketFlow.SERVERBOUND, type.id(), handler);
	}

	public static PlayPayloadHandler<?> unregisterReceiver(ServerGamePacketListenerImpl listener,
			Identifier channelName) {
		Objects.requireNonNull(listener, "listener");
		Objects.requireNonNull(channelName, "channelName");
		return (PlayPayloadHandler<?>) NetworkingImpl.unregisterFor(listener, PROTOCOL, PacketFlow.SERVERBOUND, channelName);
	}

	public static Set<Identifier> getReceived(ServerPlayer player) {
		return getReceived(player.connection);
	}

	public static Set<Identifier> getReceived(ServerGamePacketListenerImpl handler) {
		return NetworkingImpl.received(handler, PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static Set<Identifier> getSendable(ServerPlayer player) {
		return getSendable(player.connection);
	}

	public static Set<Identifier> getSendable(ServerGamePacketListenerImpl handler) {
		return NetworkingImpl.sendable(handler, PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static boolean canSend(ServerPlayer player, Identifier channelName) {
		return canSend(player.connection, channelName);
	}

	public static boolean canSend(ServerPlayer player, CustomPacketPayload.Type<?> type) {
		return canSend(player, type.id());
	}

	public static boolean canSend(ServerGamePacketListenerImpl handler, Identifier channelName) {
		return getSendable(handler).contains(channelName);
	}

	public static boolean canSend(ServerGamePacketListenerImpl handler, CustomPacketPayload.Type<?> type) {
		return canSend(handler, type.id());
	}

	public static <T extends CustomPacketPayload> Packet<ClientCommonPacketListener> createClientboundPacket(T payload) {
		return new ClientboundCustomPayloadPacket(payload);
	}

	public static PacketSender getSender(ServerPlayer player) {
		return getSender(player.connection);
	}

	public static PacketSender getSender(ServerGamePacketListenerImpl handler) {
		return new PacketSenderImpl(handler.getConnection(), true);
	}

	public static void send(ServerPlayer player, CustomPacketPayload payload) {
		Objects.requireNonNull(player, "player");
		Objects.requireNonNull(payload, "payload");

		// SEND UNCONDITIONALLY. Measured 2026-12-04 against the Fabric API this pack actually ships
		// (fabric-networking-api-v1 6.3.4): upstream's send() does NOT require the peer to have
		// declared the channel; it writes the payload and the receiving side discards an unknown
		// id. A peer that never negotiated any channel is a legitimate VANILLA client, and a mod
		// that broadcasts on join (an ordinary pattern) must not turn that into a fatal exception.
		// When this method enforced the declaration, a vanilla client's join aborted inside
		// PlayerList.placeNewPlayer and the server kicked with "Invalid player data". canSend() is
		// still the query for callers that want to branch; send() is not the police.
		NetworkingImpl.sendOrDrop(() -> player.connection.send(createClientboundPacket(payload)),
				payload.type().id(), "client");
	}

	/**
	 * Put the player back into the configuration phase and re-run all of the configuration tasks.
	 *
	 * <p>This is upstream's operation, not an approximation: it records
	 * {@link ReconfigurationState}'s per-connection flag and calls the host's public
	 * {@code switchToConfig()}, exactly as upstream's {@code ServerPlayNetworkAddon.reconfigure()}
	 * does. The host builds the configuration listener when the client acknowledges; this module's
	 * {@code ServerPlayListenerInit} then starts that phase, and the acknowledgement path is the
	 * only piece upstream keeps in a mixin of its own (see {@link ServerConfigurationNetworking}).
	 *
	 * <p>The flag is keyed on the {@link net.minecraft.network.Connection}, so it survives the
	 * play listener being replaced by the configuration listener and then by a new play listener.
	 *
	 * @param player the player
	 * @throws IllegalStateException if a reconfiguration was already requested for this connection
	 */
	public static void reconfigure(ServerPlayer player) {
		Objects.requireNonNull(player, "Server player cannot be null");

		reconfigure(player.connection);
	}

	/**
	 * Put the connection back into the configuration phase and re-run all of the configuration
	 * tasks.
	 *
	 * @param handler the packet listener
	 * @throws IllegalStateException if a reconfiguration was already requested for this connection
	 */
	public static void reconfigure(ServerGamePacketListenerImpl handler) {
		Objects.requireNonNull(handler, "Server game packet listener cannot be null");

		if (handler instanceof UntrackedPacketListener) {
			// "No addon", in this module's terms: a fake player's listener shares one static
			// FakeConnection with every other fake player, so keying state on it would be a lie about
			// which connection is being reconfigured. Upstream gives an untracked listener no
			// late-initialised addon either; this module says so by name rather than switching a
			// shared fake connection.
			throw new UnsupportedOperationException(
					"[Forbric] ServerPlayNetworking.reconfigure is not applicable to an untracked packet"
							+ " listener (" + handler.getClass().getName() + "): it has no per-connection"
							+ " network addon and its connection is shared with every other fake player, so a"
							+ " reconfiguration cannot be attributed to one player. Upstream skips lateInit for"
							+ " exactly this listener marker.");
		}

		Connection connection = handler.getConnection();
		Objects.requireNonNull(connection, "connection");

		if (!ReconfigurationState.request(connection)) {
			throw new IllegalStateException("Already requested reconfigure");
		}

		NetworkingProbe.fired("ServerPlayNetworking.reconfigure");
		handler.switchToConfig();
	}

	/**
	 * The context a server-side play payload handler is given.
	 */
	public interface Context {
		MinecraftServer server();

		ServerPlayer player();

		PacketSender responseSender();

		default PacketContext packetContext() {
			return PacketContext.orElseThrow();
		}
	}

	@FunctionalInterface
	public interface PlayPayloadHandler<T extends CustomPacketPayload> {
		void receive(T payload, Context context);
	}
}
