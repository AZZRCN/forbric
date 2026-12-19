package net.fabricmc.fabric.api.networking.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for the lifecycle of a server-side play connection.
 *
 * <h2>All three are wired; this is where each one fires</h2>
 * <ul>
 *   <li>{@link #JOIN} is wired to NeoForge's {@code PlayerEvent.PlayerLoggedInEvent} and carries a
 *       runtime-reported divergence: Fabric fires it when the client's channel registration
 *       completes, NeoForge fires it at the end of {@code PlayerList.placeNewPlayer}, so the
 *       {@link PacketSender} is reconstructed from the player's connection rather than being the
 *       one upstream captures.</li>
 *   <li>{@link #DISCONNECT} is wired to NeoForge's {@code PlayerEvent.PlayerLoggedOutEvent},
 *       likewise with a runtime-reported divergence: this fires when the player list removes the
 *       player, while upstream fires it from the network handler's removal.</li>
 *   <li>{@link #INIT} is wired from this module's {@code ServerPlayListenerInit} mixin at the RETURN of
 *       {@code ServerGamePacketListenerImpl}'s constructor, which is upstream's own anchor, and it is
 *       suppressed for an {@link net.fabricmc.fabric.impl.networking.UntrackedPacketListener} exactly as
 *       upstream suppresses it, and for a listener whose player is the HOST's fake player
 *       ({@code net.neoforged.neoforge.common.util.FakePlayer}), which cannot carry that marker because
 *       NeoForge is not compiled against Fabric - the same conceptual object as Fabric's own
 *       {@code FakePlayer}, suppressed for the same reason and reported once at runtime. It fires on the
 *       server's Netty I/O thread for a socket connection (and on the server thread for the integrated
 *       server), before any play packet is handled: a listener there must not assume the server thread.</li>
 * </ul>
 */
public final class ServerPlayConnectionEvents {

	/**
	 * Wired to the {@code ServerGamePacketListenerImpl} constructor RETURN, upstream's own anchor.
	 *
	 * <p>Measured 2026-10-25 with {@code javap -p}: the deployed constructor is FOUR arguments -
	 * {@code (MinecraftServer, Connection, ServerPlayer, CommonListenerCookie)}, because NeoForge adds the
	 * player - and the {@code player} field is assigned before RETURN, so a listener may read it.
	 * Upstream's {@code ServerGamePacketListenerImplMixin} carries
	 * {@code @Inject(method = "<init>", at = @At("RETURN"))} and calls its play addon's {@code lateInit},
	 * except when the listener is an {@code UntrackedPacketListener}; this hook does the same, so a fake
	 * player's listener does not produce an INIT a Fabric server would not have produced. The host's own
	 * fake player is skipped by the same argument - see the mixin for the measurement.
	 */
	public static final Event<Init> INIT = EventFactory.createArrayBacked(Init.class, callbacks -> (handler, server) -> {
		for (Init callback : callbacks) {
			callback.onPlayInit(handler, server);
		}
	});

	/**
	 * Wired to {@code PlayerEvent.PlayerLoggedInEvent}, with a reported divergence.
	 */
	public static final Event<Join> JOIN = EventFactory.createArrayBacked(
			Join.class,
			callbacks -> (handler, sender, server) -> {
				for (Join callback : callbacks) {
					callback.onPlayReady(handler, sender, server);
				}
			});

	/**
	 * Wired to {@code PlayerEvent.PlayerLoggedOutEvent}, with a reported divergence.
	 */
	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(
			Disconnect.class,
			callbacks -> (handler, server) -> {
				for (Disconnect callback : callbacks) {
					callback.onPlayDisconnect(handler, server);
				}
			});

	private ServerPlayConnectionEvents() {
	}

	@FunctionalInterface
	public interface Init {
		void onPlayInit(ServerGamePacketListenerImpl handler, MinecraftServer server);
	}

	@FunctionalInterface
	public interface Join {
		void onPlayReady(ServerGamePacketListenerImpl handler, PacketSender sender, MinecraftServer server);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onPlayDisconnect(ServerGamePacketListenerImpl handler, MinecraftServer server);
	}
}
