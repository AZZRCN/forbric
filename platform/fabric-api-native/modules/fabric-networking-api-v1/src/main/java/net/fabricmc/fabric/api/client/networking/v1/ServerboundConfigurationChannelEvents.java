package net.fabricmc.fabric.api.client.networking.v1;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.networking.v1.PacketSender;

/**
 * Events for when the server tells the client which configuration-phase channels it can receive.
 *
 * <p>Refused, both constants, for the reason given in {@link ServerboundPlayChannelEvents}.
 */
public final class ServerboundConfigurationChannelEvents {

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

	private ServerboundConfigurationChannelEvents() {
	}

	@FunctionalInterface
	public interface Register {
		void onChannelRegister(ClientConfigurationPacketListenerImpl handler, PacketSender sender, Minecraft client,
				List<Identifier> channels);
	}

	@FunctionalInterface
	public interface Unregister {
		void onChannelUnregister(ClientConfigurationPacketListenerImpl handler, PacketSender sender, Minecraft client,
				List<Identifier> channels);
	}
}
