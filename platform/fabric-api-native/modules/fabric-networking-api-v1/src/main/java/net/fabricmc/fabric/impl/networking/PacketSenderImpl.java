package net.fabricmc.fabric.impl.networking;

import io.netty.channel.ChannelFutureListener;

import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import net.fabricmc.fabric.api.networking.v1.PacketSender;

/**
 * A {@link PacketSender} over a real host {@link Connection}.
 *
 * <p>Exactly the interface a Fabric mod receives upstream, backed by the same connection object
 * upstream reaches. Nothing is buffered and nothing is deferred: a send is the host's own
 * {@code Connection.send}, on the calling thread, so a payload handler's reply goes out on the same
 * path as a vanilla packet.
 *
 * <h2>Why this is no longer a {@code LoginPacketSender} (2026-10-26)</h2>
 * It used to implement that interface and refuse its buffer-shaped
 * {@code createPacket(Identifier, FriendlyByteBuf)} by name. The login-query protocol is now
 * implemented, and the sender it needs is the <b>per-connection login addon</b>
 * ({@code ServerLoginQueryAddon}), because a login query's transaction id is per connection and
 * has to be recorded for the answer to be routable. This class is used for the play and
 * configuration phases, where it has no connection-scoped query state and could not allocate
 * such an id, so it implements the interface it can actually honour and the login sender is a
 * different object. A mod obtains it from {@code ServerLoginConnectionEvents.QUERY_START} or
 * {@code ServerLoginNetworking.getSender(listener)}; there is no cast from this class to it, and
 * trying one fails with a {@code ClassCastException} naming both types rather than handing out a
 * sender whose queries nothing would ever route.
 */
public final class PacketSenderImpl implements PacketSender {

	private final Connection connection;
	private final boolean toClient;

	public PacketSenderImpl(Connection connection, boolean toClient) {
		this.connection = connection;
		this.toClient = toClient;
	}

	@Override
	public Packet<?> createPacket(CustomPacketPayload payload) {
		return toClient ? new ClientboundCustomPayloadPacket(payload) : new ServerboundCustomPayloadPacket(payload);
	}

	@Override
	public void sendPacket(Packet<?> packet, ChannelFutureListener callbacks) {
		if (callbacks == null) {
			connection.send(packet);
		} else {
			connection.send(packet, callbacks);
		}
	}

	@Override
	public void disconnect(Component reason) {
		connection.disconnect(reason);
	}

	@Override
	public String toString() {
		return "PacketSenderImpl[" + (toClient ? "clientbound" : "serverbound") + "]";
	}
}
