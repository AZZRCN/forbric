package net.fabricmc.fabric.mixin.networking.play;

import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.ReconfigurationState;
import net.fabricmc.fabric.impl.networking.UntrackedPacketListener;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fires {@link ServerPlayConnectionEvents#INIT} once per server-side play connection.
 *
 * <h2>The anchor, and the four-argument constructor (measured 2026-10-25)</h2>
 * Upstream's {@code ServerGamePacketListenerImplMixin} carries
 * {@code @Inject(method = "<init>", at = @At("RETURN"))} and calls its play addon's {@code lateInit} there,
 * which is what invokes this constant (read with {@code javap -p -v} on the upstream jar). The deployed
 * constructor is <b>four</b> arguments, not vanilla's three -
 * {@code (MinecraftServer, Connection, ServerPlayer, CommonListenerCookie)} - because NeoForge adds the
 * {@code ServerPlayer}. It is the only constructor {@code javap -p} reports, so {@code "<init>"} is
 * unambiguous, and this handler declares all four parameters so javac checks the shape.
 *
 * <p>The {@code ServerPlayer} is read from the FIELD, not from the argument, in the listener's own view of
 * it: at RETURN the field is already assigned, which is the fact a listener depends on. The handler's
 * {@code player} parameter is unused for that reason - it exists to pin the descriptor.
 *
 * <h2>Why an untracked listener is skipped</h2>
 * Upstream's {@code initAddon} returns early for a listener that implements
 * {@link UntrackedPacketListener}, so no addon - and therefore no INIT - exists for a fake player's
 * listener. {@code fabric-events-interaction-v0}'s {@code FakePlayerPacketListener} is exactly such a
 * listener, and it is constructed during this project's own server run, so mirroring the guard is what
 * keeps the event honest: without it, every fake player created by the interaction module would publish a
 * play-connection INIT that Fabric never publishes.
 *
 * <h2>And why the HOST's fake player is skipped too (measured 2026-10-25)</h2>
 * The dedicated-server acceptance run reported {@code fired ServerPlayConnectionEvents.INIT count=1} with
 * no client connected. The cause is measured, not guessed: {@code javap -p -c} on
 * {@code neoforge-26.2.0.88-universal.jar} shows {@code net.neoforged.neoforge.common.util.FakePlayer}'s
 * constructor assigning itself {@code new FakePlayer$FakePlayerNetHandler(server, player)}, and that class
 * {@code extends ServerGamePacketListenerImpl} without any Fabric marker - it cannot declare
 * {@link UntrackedPacketListener}, because NeoForge is not compiled against Fabric.
 *
 * <p>Firing an INIT there would be the letter of upstream's rule (every handler except a marked one) and
 * against its purpose: a fake player has no play connection, it never logs out, so a listener that keeps
 * per-connection state would gain an entry that no DISCONNECT ever closes. Fabric's own {@code FakePlayer}
 * is the same conceptual object and is suppressed upstream through the marker, so the host's counterpart is
 * suppressed here as well - a check on a <b>host facility type</b>, not on any mod id - and the divergence
 * is announced once at runtime instead of being silent.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public class ServerPlayListenerInit {

	@Inject(method = "<init>", at = @At("RETURN"))
	private void forbric$firePlayInit(MinecraftServer server, Connection connection, ServerPlayer player,
			CommonListenerCookie cookie, CallbackInfo ci) {
		if (((Object) this) instanceof UntrackedPacketListener) {
			return;
		}

		if (player instanceof net.neoforged.neoforge.common.util.FakePlayer) {
			NetworkingProbe.reportOnce("ServerPlayConnectionEvents.INIT<host-fake-player>",
					"INIT is NOT fired for a listener backed by the HOST's fake player"
							+ " (net.neoforged.neoforge.common.util.FakePlayer, whose FakePlayerNetHandler"
							+ " extends ServerGamePacketListenerImpl without Fabric's UntrackedPacketListener"
							+ " marker). Fabric's own FakePlayer is suppressed upstream through that marker, and a"
							+ " fake player has no play connection and never disconnects, so publishing INIT for"
							+ " it would hand a listener a connection-scoped entry that no DISCONNECT closes.");

			return;
		}

		NetworkingProbe.fired("ServerPlayConnectionEvents.INIT");
		ServerPlayConnectionEvents.INIT.invoker()
				.onPlayInit((ServerGamePacketListenerImpl) (Object) this, server);
	}

	/**
	 * Start the configuration phase that {@code ServerPlayNetworking.reconfigure} requested.
	 *
	 * <h2>Why this hook is needed at all</h2>
	 * Measured with {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}:
	 * {@code ServerGamePacketListenerImpl.handleConfigurationAcknowledged} builds the
	 * {@code ServerConfigurationPacketListenerImpl} and calls {@code Connection.setupInboundProtocol}
	 * - and nothing else. The only two callers of {@code startConfiguration} in the deployed host are
	 * {@code ServerLoginPacketListenerImpl.handleLoginAcknowledged} (the first join) and upstream's
	 * own mixin at this exact place. Without it, a play→configuration transition installs a listener
	 * that sends no channel list, asks no ping, and never runs a configuration task: the client waits
	 * in configuration forever. That is not a guess; it is the bytecode of the method this handler
	 * hooks.
	 *
	 * <p>The anchor is {@code RETURN} rather than {@code HEAD} on purpose: the listener must already
	 * be the connection's current packet listener and its inbound protocol installed before any of
	 * its packets are written. Upstream wraps the {@code setupInboundProtocol} call itself; a RETURN
	 * injection reaches the same post-state without a MixinExtras dependency, and the flag check
	 * makes it a no-op for every transition this module did not request (including one another mod
	 * starts, which this module must not drive).
	 */
	@Inject(method = "handleConfigurationAcknowledged", at = @At("RETURN"))
	private void forbric$startRequestedReconfiguration(ServerboundConfigurationAcknowledgedPacket packet,
			CallbackInfo ci) {
		ServerGamePacketListenerImpl self = (ServerGamePacketListenerImpl) (Object) this;
		Connection connection = self.getConnection();

		if (connection.getPacketListener() instanceof ServerConfigurationPacketListenerImpl configuration
				&& ReconfigurationState.requested(connection)) {
			NetworkingProbe.fired("ServerPlayNetworking.reconfigure.acknowledged");
			configuration.startConfiguration();
		}
	}

	/**
	 * Clear the reconfiguration flag if the connection ends while still in play.
	 *
	 * <p>A request that is never acknowledged (the client does not answer
	 * {@code ClientboundStartConfigurationPacket}) leaves the play listener in place; without this
	 * hook that connection would report {@code isReconfiguring == true} for the rest of its life.
	 * The configuration-phase half of the same guard lives in
	 * {@code ServerConfigurationConnectionMixin}'s {@code onDisconnect}.
	 */
	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void forbric$clearReconfigurationOnDisconnect(DisconnectionDetails details, CallbackInfo ci) {
		ServerGamePacketListenerImpl self = (ServerGamePacketListenerImpl) (Object) this;
		ReconfigurationState.clear(self.getConnection());
	}
}
