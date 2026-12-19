package net.fabricmc.fabric.impl.event.interaction;

import io.netty.channel.ChannelFutureListener;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * The packet listener a {@link net.fabricmc.fabric.api.entity.FakePlayer} is given, so that any
 * code path that tries to send the fake player something does not produce a
 * {@code NullPointerException} on {@code ServerPlayer.connection}.
 *
 * <h2>The loose end this class used to carry, now closed</h2>
 * Upstream declares {@code implements net.fabricmc.fabric.impl.networking.UntrackedPacketListener},
 * and that marker is the <b>only</b> reason upstream's {@code fabric.mod.json} for this module
 * depends on {@code fabric-networking-api-v1}. Until that module existed, this implementation could
 * not declare the marker without <b>shipping</b> a foreign {@code impl} type in a package it does
 * not own — which would have collided the day the real one arrived. The dependency was therefore
 * dropped and recorded in {@code fabric.mod.json} under
 * {@code custom.forbric:native.extra-dependency-dropped}, with the note that it becomes observable
 * the day {@code fabric-networking-api-v1} goes native.
 *
 * <p>That day is now. The marker is owned by {@code fabric-networking-api-v1}, its meaning is
 * honoured there at the one place this implementation attaches networking state, and this class
 * declares it exactly as upstream does. The dependency is declared again. See
 * {@code probe/evidence/NATIVE-FABRIC-API-MODULES-NETWORKING-2026-10-06.md}.
 */
public final class FakePlayerPacketListener extends ServerGamePacketListenerImpl
		implements net.fabricmc.fabric.impl.networking.UntrackedPacketListener {
	private static final Connection FAKE_CONNECTION = new FakeConnection();

	public FakePlayerPacketListener(ServerPlayer player) {
		super(player.level().getServer(), FAKE_CONNECTION, player, CommonListenerCookie.createInitial(player.getGameProfile(), false));
	}

	@Override
	public void send(Packet<?> packet, @org.jspecify.annotations.Nullable ChannelFutureListener callbacks) { }

	private static final class FakeConnection extends Connection {
		private FakeConnection() {
			super(PacketFlow.CLIENTBOUND);
		}
	}
}
