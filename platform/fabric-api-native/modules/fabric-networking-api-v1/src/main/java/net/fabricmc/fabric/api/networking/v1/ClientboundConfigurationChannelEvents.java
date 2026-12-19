package net.fabricmc.fabric.api.networking.v1;

import java.util.List;

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for when a client tells the server which configuration-phase channels it can receive.
 *
 * <p>Refused, both constants, for exactly the reason given in
 * {@link ClientboundPlayChannelEvents}: NeoForge has no event at the moment a connection's channel
 * list changes.
 */
public final class ClientboundConfigurationChannelEvents {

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

	private ClientboundConfigurationChannelEvents() {
	}

	@FunctionalInterface
	public interface Register {
		void onChannelRegister(ServerConfigurationPacketListenerImpl handler, PacketSender sender, MinecraftServer server,
				List<Identifier> channels);
	}

	@FunctionalInterface
	public interface Unregister {
		void onChannelUnregister(ServerConfigurationPacketListenerImpl handler, PacketSender sender, MinecraftServer server,
				List<Identifier> channels);
	}
}
