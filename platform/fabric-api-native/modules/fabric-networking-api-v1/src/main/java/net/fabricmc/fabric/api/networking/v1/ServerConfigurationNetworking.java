package net.fabricmc.fabric.api.networking.v1;

import java.util.Objects;
import java.util.Set;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientCommonPacketListener;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.impl.networking.HostState;
import net.fabricmc.fabric.impl.networking.NetworkingImpl;
import net.fabricmc.fabric.impl.networking.PacketSenderImpl;
import net.fabricmc.fabric.impl.networking.ReconfigurationState;

/**
 * Server-side configuration-phase payload networking.
 *
 * <p>The same shape as {@link ServerPlayNetworking}, for the configuration protocol. Receiver
 * bookkeeping is per connection, because configuration receivers are registered against one
 * {@code ServerConfigurationPacketListenerImpl}; the global map covers the mods that register one
 * for every connection.
 */
public final class ServerConfigurationNetworking {

	private static final ConnectionProtocol PROTOCOL = ConnectionProtocol.CONFIGURATION;

	private ServerConfigurationNetworking() {
	}

	public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(CustomPacketPayload.Type<T> type,
			ConfigurationPacketHandler<T> handler) {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerGlobal(PROTOCOL, PacketFlow.SERVERBOUND, type.id(), handler);
	}

	public static ConfigurationPacketHandler<?> unregisterGlobalReceiver(Identifier channelName) {
		Objects.requireNonNull(channelName, "channelName");
		return (ConfigurationPacketHandler<?>) NetworkingImpl.unregisterGlobal(PROTOCOL, PacketFlow.SERVERBOUND, channelName);
	}

	public static Set<Identifier> getGlobalReceivers() {
		return NetworkingImpl.globalChannels(PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static <T extends CustomPacketPayload> boolean registerReceiver(ServerConfigurationPacketListenerImpl listener,
			CustomPacketPayload.Type<T> type, ConfigurationPacketHandler<T> handler) {
		Objects.requireNonNull(listener, "listener");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerFor(listener, PROTOCOL, PacketFlow.SERVERBOUND, type.id(), handler);
	}

	public static ConfigurationPacketHandler<?> unregisterReceiver(ServerConfigurationPacketListenerImpl listener,
			Identifier channelName) {
		Objects.requireNonNull(listener, "listener");
		Objects.requireNonNull(channelName, "channelName");
		return (ConfigurationPacketHandler<?>) NetworkingImpl.unregisterFor(listener, PROTOCOL, PacketFlow.SERVERBOUND,
				channelName);
	}

	public static Set<Identifier> getReceived(ServerConfigurationPacketListenerImpl handler) {
		return NetworkingImpl.received(handler, PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static Set<Identifier> getSendable(ServerConfigurationPacketListenerImpl handler) {
		return NetworkingImpl.sendable(handler, PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static boolean canSend(ServerConfigurationPacketListenerImpl handler, Identifier channelName) {
		return getSendable(handler).contains(channelName);
	}

	public static boolean canSend(ServerConfigurationPacketListenerImpl handler, CustomPacketPayload.Type<?> type) {
		return canSend(handler, type.id());
	}

	public static <T extends CustomPacketPayload> Packet<ClientCommonPacketListener> createClientboundPacket(T payload) {
		return new ClientboundCustomPayloadPacket(payload);
	}

	public static PacketSender getSender(ServerConfigurationPacketListenerImpl handler) {
		return new PacketSenderImpl(handler.getConnection(), true);
	}

	public static void send(ServerConfigurationPacketListenerImpl handler, CustomPacketPayload payload) {
		Objects.requireNonNull(handler, "handler");
		Objects.requireNonNull(payload, "payload");

		// No peer-declaration gate; upstream 6.3.4 send() writes the payload. canSend() is the query.
		NetworkingImpl.sendOrDrop(() -> handler.send(createClientboundPacket(payload)),
				payload.type().id(), "client");
	}

	public static MinecraftServer getServer(ServerConfigurationPacketListenerImpl handler) {
		return HostState.server();
	}

	/**
	 * Whether the client has previously completed configuration and has re-entered the
	 * configuration phase on this connection.
	 *
	 * <p>The answer comes from this module's per-connection state, keyed on the
	 * {@link net.minecraft.network.Connection} rather than on either listener, because the play
	 * listener that requested the reconfiguration is replaced by the configuration listener before
	 * the client's acknowledgement is handled. It is {@code true} from the moment
	 * {@link ServerPlayNetworking#reconfigure(ServerPlayer)} records the request until the
	 * configuration phase completes (or the connection disconnects), which is the same window in
	 * which upstream's configuration addon reports it.
	 *
	 * @param handler the server configuration packet listener
	 * @return {@code true} if the client is reconfiguring
	 */
	public static boolean isReconfiguring(ServerConfigurationPacketListenerImpl handler) {
		Objects.requireNonNull(handler, "Server configuration packet listener cannot be null");

		return ReconfigurationState.requested(handler.getConnection());
	}

	/**
	 * The context a server-side configuration payload handler is given.
	 */
	public interface Context {
		MinecraftServer server();

		ServerConfigurationPacketListenerImpl packetListener();

		PacketSender responseSender();

		default PacketContext packetContext() {
			return PacketContext.orElseThrow();
		}
	}

	@FunctionalInterface
	public interface ConfigurationPacketHandler<T extends CustomPacketPayload> {
		void receive(T payload, Context context);
	}
}
