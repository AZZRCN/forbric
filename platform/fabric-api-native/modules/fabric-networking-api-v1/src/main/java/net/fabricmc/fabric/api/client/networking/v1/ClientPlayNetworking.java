package net.fabricmc.fabric.api.client.networking.v1;

import java.util.Objects;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ServerCommonPacketListener;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.impl.networking.NetworkingImpl;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.PacketSenderImpl;

/**
 * Client-side play-phase payload networking.
 *
 * <p><b>Compiled and wired, not run.</b> This project's acceptance harness starts a dedicated
 * server, so no client payload path in this module has been observed on a live client. That is
 * stated in the module's evidence report rather than implied.
 *
 * <p>One divergence is reported at runtime: Fabric keeps two receiver maps, one global and one per
 * connection. A client has exactly one connection at a time, so the two coincide except for a
 * receiver registered while disconnected — which is why the difference is reported rather than
 * silently collapsed.
 */
public final class ClientPlayNetworking {

	private static final ConnectionProtocol PROTOCOL = ConnectionProtocol.PLAY;

	private ClientPlayNetworking() {
	}

	public static <T extends CustomPacketPayload> boolean registerGlobalReceiver(CustomPacketPayload.Type<T> type,
			PlayPayloadHandler<T> handler) {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(handler, "handler");
		return NetworkingImpl.registerGlobal(PROTOCOL, PacketFlow.CLIENTBOUND, type.id(), handler);
	}

	public static PlayPayloadHandler<?> unregisterGlobalReceiver(Identifier channelName) {
		Objects.requireNonNull(channelName, "channelName");
		return (PlayPayloadHandler<?>) NetworkingImpl.unregisterGlobal(PROTOCOL, PacketFlow.CLIENTBOUND, channelName);
	}

	public static Set<Identifier> getGlobalReceivers() {
		return NetworkingImpl.globalChannels(PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static <T extends CustomPacketPayload> boolean registerReceiver(CustomPacketPayload.Type<T> type,
			PlayPayloadHandler<T> handler) {
		receiverMapsCollapsed("registerReceiver");
		return registerGlobalReceiver(type, handler);
	}

	public static PlayPayloadHandler<?> unregisterReceiver(Identifier channelName) {
		receiverMapsCollapsed("unregisterReceiver");
		return unregisterGlobalReceiver(channelName);
	}

	public static Set<Identifier> getReceived() throws IllegalStateException {
		return NetworkingImpl.received(connection(), PROTOCOL, PacketFlow.CLIENTBOUND);
	}

	public static Set<Identifier> getSendable() throws IllegalStateException {
		return NetworkingImpl.sendable(connection(), PROTOCOL, PacketFlow.SERVERBOUND);
	}

	public static boolean canSend(Identifier channelName) throws IllegalArgumentException {
		return getSendable().contains(channelName);
	}

	public static boolean canSend(CustomPacketPayload.Type<?> type) {
		return canSend(type.id());
	}

	public static <T extends CustomPacketPayload> Packet<ServerCommonPacketListener> createServerboundPacket(T payload) {
		return new ServerboundCustomPayloadPacket(payload);
	}

	public static PacketSender getSender() throws IllegalStateException {
		return new PacketSenderImpl(connection().getConnection(), false);
	}

	public static void send(CustomPacketPayload payload) {
		Objects.requireNonNull(payload, "payload");
		ClientPacketListener handler = connection();

		// No peer-declaration gate: upstream 6.3.4 send() writes the payload whenever a connection
		// exists, and a vanilla server discards an unknown id. canSend() remains the branch query.
		NetworkingImpl.sendOrDrop(() -> handler.send(createServerboundPacket(payload)),
				payload.type().id(), "server");
	}

	private static void receiverMapsCollapsed(String member) {
		NetworkingProbe.reportOnce("client-receiver-maps:" + member,
				"ClientPlayNetworking." + member + ": Fabric keeps a global receiver map and a per-connection one"
						+ " separately. This module keeps one map, because a client has exactly one play connection at"
						+ " a time so the two coincide for every payload delivered while connected. The difference is"
						+ " observable only for a receiver registered or removed while no connection exists: here it"
						+ " survives the disconnection, on Fabric it does not.");
	}

	private static ClientPacketListener connection() {
		ClientPacketListener handler = Minecraft.getInstance().getConnection();

		if (handler == null) {
			throw new IllegalStateException("Cannot access the client play channel: there is no play connection");
		}

		return handler;
	}

	/** The context a client-side play payload handler is given. */
	public interface Context {
		Minecraft client();

		LocalPlayer player();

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
