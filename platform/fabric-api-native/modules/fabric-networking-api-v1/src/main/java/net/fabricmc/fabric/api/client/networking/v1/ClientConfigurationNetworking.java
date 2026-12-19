package net.fabricmc.fabric.api.client.networking.v1;

import java.util.Objects;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.impl.networking.NetworkingImpl;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.PacketSenderImpl;

/**
 * Client-side configuration-phase payload networking.
 *
 * <p><b>Compiled and wired, not run</b>, like the rest of this module's client half.
 *
 * <p>{@code getReceived}, {@code getSendable}, {@code canSend}, {@code getSender} and {@code send}
 * throw while no configuration connection exists, which is upstream's documented contract for them:
 * they are only meaningful inside the configuration phase. The check is on the host's current
 * packet listener being a {@link ClientConfigurationPacketListenerImpl}, so the exception is raised
 * for exactly the same condition upstream raises it for.
 */
public final class ClientConfigurationNetworking {

	private static final ConnectionProtocol PROTOCOL = ConnectionProtocol.CONFIGURATION;

	private ClientConfigurationNetworking() {
	}

	public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(CustomPacketPayload.Type<T> type,
			ConfigurationPayloadHandler<T> handler) {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerGlobal(PROTOCOL, PacketFlow.CLIENTBOUND, type.id(), handler);
	}

	public static ConfigurationPayloadHandler<?> unregisterGlobalReceiver(CustomPacketPayload.Type<?> type) {
		Objects.requireNonNull(type, "type");
		return (ConfigurationPayloadHandler<?>) NetworkingImpl.unregisterGlobal(PROTOCOL, PacketFlow.CLIENTBOUND,
				type.id());
	}

	public static Set<Identifier> getGlobalReceivers() {
		return NetworkingImpl.globalChannels(PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static <T extends CustomPacketPayload> boolean registerReceiver(CustomPacketPayload.Type<T> type,
			ConfigurationPayloadHandler<T> handler) {
		NetworkingProbe.reportOnce("client-receiver-maps:ClientConfigurationNetworking.registerReceiver",
				"ClientConfigurationNetworking.registerReceiver: Fabric keeps a global receiver map and a"
						+ " per-connection one separately. This module keeps one map, because a client has exactly"
						+ " one configuration connection at a time so the two coincide for every payload delivered"
						+ " while connected. The difference is observable only for a receiver registered or removed"
						+ " while no connection exists.");
		return registerGlobalReceiver(type, handler);
	}

	public static ConfigurationPayloadHandler<?> unregisterReceiver(Identifier channelName) {
		Objects.requireNonNull(channelName, "channelName");
		return (ConfigurationPayloadHandler<?>) NetworkingImpl.unregisterGlobal(PROTOCOL, PacketFlow.CLIENTBOUND,
				channelName);
	}

	public static Set<Identifier> getReceived() throws IllegalStateException {
		return NetworkingImpl.received(listener(), PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static Set<Identifier> getSendable() throws IllegalStateException {
		return NetworkingImpl.sendable(listener(), PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static boolean canSend(Identifier channelName) throws IllegalArgumentException {
		return getSendable().contains(channelName);
	}

	public static boolean canSend(CustomPacketPayload.Type<?> type) {
		return canSend(type.id());
	}

	public static PacketSender getSender() throws IllegalStateException {
		return new PacketSenderImpl(listener().getConnection(), false);
	}

	public static void send(CustomPacketPayload payload) {
		Objects.requireNonNull(payload, "payload");
		ClientConfigurationPacketListenerImpl handler = listener();

		// No peer-declaration gate; upstream 6.3.4 send() writes the payload while a listener exists.
		// canSend() is the query a caller can use before deciding to send.
		NetworkingImpl.sendOrDrop(
				() -> handler.send(new net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket(payload)),
				payload.type().id(), "server");
	}

	/**
	 * The configuration-phase listener the client is currently using, or {@code null}.
	 *
	 * <p>Tracked because there is no API that returns it: {@code Minecraft.getConnection()} is typed on
	 * the PLAY listener and answers {@code null} during configuration (measured on a real client run -
	 * see the tracker mixin for the stack trace this fixed).
	 */
	private static volatile ClientConfigurationPacketListenerImpl active;

	/** Records the listener the client entered configuration with. Called from the tracker mixin. */
	public static void trackConfigurationListener(ClientConfigurationPacketListenerImpl listener) {
		active = listener;
	}

	/** Forgets the listener once that listener disconnects. Called from the tracker mixin. */
	public static void forgetConfigurationListener(ClientConfigurationPacketListenerImpl listener) {
		if (active == listener) {
			active = null;
		}
	}

	private static ClientConfigurationPacketListenerImpl listener() {
		Minecraft client = Minecraft.getInstance();
		// The tracked listener first: it is the object the game is actually using, and it is the only
		// one that exists during the configuration phase.
		ClientConfigurationPacketListenerImpl tracked = active;

		if (tracked != null) {
			return tracked;
		}

		Object handler = client.getConnection();

		if (!(handler instanceof ClientConfigurationPacketListenerImpl configListener)) {
			throw new IllegalStateException("Cannot access the client configuration channel: the client is not in"
					+ " the configuration phase");
		}

		return configListener;
	}

	/** The context a client-side configuration payload handler is given. */
	public interface Context {
		Minecraft client();

		ClientConfigurationPacketListenerImpl packetListener();

		PacketSender responseSender();

		default PacketContext packetContext() {
			return PacketContext.orElseThrow();
		}
	}

	@FunctionalInterface
	public interface ConfigurationPayloadHandler<T extends CustomPacketPayload> {
		void receive(T payload, Context context);
	}
}
