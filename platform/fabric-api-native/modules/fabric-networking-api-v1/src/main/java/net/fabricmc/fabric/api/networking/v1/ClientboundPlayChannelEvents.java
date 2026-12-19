package net.fabricmc.fabric.api.networking.v1;

import java.util.List;

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for when a client tells the server which channels it can receive.
 *
 * <h2>Wired: both constants, from the host's own payload handling</h2>
 * On Fabric these fire when the client's channel list is added to or removed from, having arrived
 * either in the vanilla {@code minecraft:register}/{@code minecraft:unregister} payloads or in
 * Fabric's own registration handshake.
 *
 * <p>NeoForge processes both vanilla payloads in {@code NetworkRegistry.onMinecraftRegister} and
 * {@code onMinecraftUnregister}, so those two methods are the occasion. This module observes them at
 * {@code @At("TAIL")} with {@code NetworkRegistryChannelEventsMixin} and fires the event there, which
 * is the same moment upstream reports and carries the same channel list.
 *
 * <p>The refusal this class used to carry was CORRECT WHEN IT WAS WRITTEN: at that point the module
 * had no mixin, NeoForge posts no event of its own at either point, and the only remaining option was
 * polling the negotiated set from a tick handler - a different occasion, reported repeatedly, with a
 * different list. The mixin removed that constraint, so the refusal was retired rather than softened.
 * The class-level reason string below is kept in the same spirit: it explains why the naive
 * alternatives are still wrong, not why the feature is missing.
 */
public final class ClientboundPlayChannelEvents {

	static final String CHANNEL_EVENT_REASON =
			"NeoForge posts no event when a connection's channel list changes: it handles the vanilla"
					+ " minecraft:register and minecraft:unregister payloads in"
					+ " NetworkRegistry.onMinecraftRegister / onMinecraftUnregister and updates"
					+ " ChannelAttributes' per-connection ad-hoc channel set. This module fires these two"
					+ " events from those two methods (NetworkRegistryChannelEventsMixin, @At TAIL), because"
					+ " that is the exact moment upstream reports and it carries the host's own channel list."
					+ " A tick-time poll of the negotiated set would instead report a different occasion,"
					+ " repeatedly, with a different list - which is why the mixin is the only acceptable"
					+ " mechanism, not because the feature was ever refused.";

	public static final Event<Register> REGISTER = EventFactory.createArrayBacked(Register.class,
			listeners -> (handler, sender, server, channels) -> {
				for (Register listener : listeners) {
					listener.onChannelRegister(handler, sender, server, channels);
				}
			});

	public static final Event<Unregister> UNREGISTER = EventFactory.createArrayBacked(Unregister.class,
			listeners -> (handler, sender, server, channels) -> {
				for (Unregister listener : listeners) {
					listener.onChannelUnregister(handler, sender, server, channels);
				}
			});

	private ClientboundPlayChannelEvents() {
	}

	@FunctionalInterface
	public interface Register {
		void onChannelRegister(ServerGamePacketListenerImpl handler, PacketSender sender, MinecraftServer server,
				List<Identifier> channels);
	}

	@FunctionalInterface
	public interface Unregister {
		void onChannelUnregister(ServerGamePacketListenerImpl handler, PacketSender sender, MinecraftServer server,
				List<Identifier> channels);
	}
}
