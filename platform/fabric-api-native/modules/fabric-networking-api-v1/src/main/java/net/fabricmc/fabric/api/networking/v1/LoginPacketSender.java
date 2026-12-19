package net.fabricmc.fabric.api.networking.v1;

import io.netty.channel.ChannelFutureListener;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.resources.Identifier;

/**
 * The packet sender handed to login-phase callbacks.
 *
 * <p>Login-phase traffic is not a {@code CustomPacketPayload}: the login protocol carries raw
 * {@code Identifier} + buffer query/response pairs, so this interface adds the two buffer-shaped
 * senders, exactly as upstream declares them. {@link #createPacket(net.minecraft.network.protocol.common.custom.CustomPacketPayload)}
 * therefore refuses, with upstream's own message, because there is no such packet in the login
 * protocol.
 *
 * <h2>Where an instance comes from (implemented 2026-10-26)</h2>
 * The only implementation is {@code ServerLoginQueryAddon}, one per login connection, handed to
 * {@link ServerLoginConnectionEvents#QUERY_START} and returned by
 * {@link ServerLoginNetworking#getSender}. Each call to
 * {@link #createPacket(Identifier, FriendlyByteBuf)} allocates a fresh transaction id and records
 * it against the channel, so the answer that comes back is routable. There is deliberately no
 * other implementation: a play- or configuration-phase sender
 * ({@code PacketSenderImpl}) does not implement this interface, because it could not allocate a
 * login transaction id and a mod holding one would be holding something that cannot work.
 */
public interface LoginPacketSender extends PacketSender {

	/**
	 * Creates the login query packet carrying {@code data} for {@code channel}.
	 *
	 * <p>Each call allocates a new transaction id; the answer is routed back to the receiver
	 * registered for {@code channel} on this connection.
	 */
	Packet<?> createPacket(Identifier channel, FriendlyByteBuf data);

	/**
	 * Creates and sends the packet for {@code channel}.
	 */
	default void sendPacket(Identifier channel, FriendlyByteBuf data) {
		sendPacket(createPacket(channel, data));
	}

	/**
	 * Creates and sends the packet for {@code channel}, then invokes {@code callbacks}.
	 */
	default void sendPacket(Identifier channel, FriendlyByteBuf data, ChannelFutureListener callbacks) {
		sendPacket(createPacket(channel, data), callbacks);
	}
}
