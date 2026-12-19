package net.fabricmc.fabric.api.networking.v1;

import io.netty.channel.ChannelFutureListener;

import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * A sender attached to one side of a connection, handed to payload handlers and connection events.
 *
 * <p>Upstream implements this over its own network addon. This implementation backs it with the
 * host's {@code IPayloadContext} and {@code Connection}, which is the same connection object
 * upstream reaches — the interface itself is pure Java and every method below is reproduced
 * exactly, including which overloads are abstract and which have defaults.
 */
public interface PacketSender {

	/**
	 * Creates a packet for {@code payload} bound to this sender's flow.
	 */
	Packet<?> createPacket(CustomPacketPayload payload);

	/**
	 * Sends a packet, discarding the future's failures to the connection's own handler.
	 */
	default void sendPacket(Packet<?> packet) {
		sendPacket(packet, null);
	}

	/**
	 * Creates and sends the packet for {@code payload}.
	 */
	default void sendPacket(CustomPacketPayload payload) {
		sendPacket(createPacket(payload));
	}

	/**
	 * Sends a packet and invokes {@code callbacks} when the write completes.
	 */
	void sendPacket(Packet<?> packet, ChannelFutureListener callbacks);

	/**
	 * Creates and sends the packet for {@code payload}, then invokes {@code callbacks}.
	 */
	default void sendPacket(CustomPacketPayload payload, ChannelFutureListener callbacks) {
		sendPacket(createPacket(payload), callbacks);
	}

	/**
	 * Disconnects the other side with {@code reason}.
	 */
	void disconnect(Component reason);
}
