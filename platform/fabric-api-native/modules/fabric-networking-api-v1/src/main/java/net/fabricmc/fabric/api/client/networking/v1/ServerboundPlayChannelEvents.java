package net.fabricmc.fabric.api.client.networking.v1;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.networking.v1.PacketSender;

/**
 * Events for when the server tells the client which channels it can receive.
 *
 * <p>Refused, both constants: NeoForge has no event when a connection's channel list changes. See
 * {@code ClientboundPlayChannelEvents} for the full reasoning, which is identical here.
 */
public final class ServerboundPlayChannelEvents {

	static final String REASON =
			"NeoForge has no event when a connection's channel list changes. It handles the vanilla"
					+ " minecraft:register and minecraft:unregister payloads inside"
					+ " NetworkRegistry.onMinecraftRegister / onMinecraftUnregister and updates the per-connection"
					+ " ad-hoc channel set, but posts nothing and exposes no callback, and this module has no"
					+ " mixin with which to observe it. Upstream fires these from its own handshake mixins at the"
					+ " exact moment the list is replaced; a poll of the negotiated set would report a different"
					+ " occasion, repeatedly, with a different list. This module refuses to accept a listener"
					+ " rather than fire it at the wrong moment.";

	/**
	 * Fired when the connection's channel list gains entries.
	 *
	 * <p>WIRED 2026-10-24. The earlier version of this constant was a refusing event, on the theory that the
	 * host posts nothing when the set changes. That premise was half right: the host DOES handle the vanilla
	 * register/unregister payloads by itself, in the public static
	 * {@code NetworkRegistry.onMinecraftRegister}/{@code onMinecraftUnregister}, which update the
	 * per-connection set. A mixin at the TAIL of those two methods fires this event at the exact moment the
	 * set was replaced - not a poll, which would report a different occasion with a different list.
	 *
	 * <p>This is the seam c2me's client module needed: its entrypoint subscribes here, and with the refusing
	 * event it threw at init.
	 */
	public static final Event<Register> REGISTER = EventFactory.createArrayBacked(Register.class,
			listeners -> (handler, sender, client, channels) -> {
				for (Register listener : listeners) {
					listener.onChannelRegister(handler, sender, client, channels);
				}
			});

	/** See {@link #REGISTER}; this one fires from the TAIL of {@code NetworkRegistry.onMinecraftUnregister}. */
	public static final Event<Unregister> UNREGISTER = EventFactory.createArrayBacked(Unregister.class,
			listeners -> (handler, sender, client, channels) -> {
				for (Unregister listener : listeners) {
					listener.onChannelUnregister(handler, sender, client, channels);
				}
			});

	private ServerboundPlayChannelEvents() {
	}

	@FunctionalInterface
	public interface Register {
		void onChannelRegister(ClientPacketListener handler, PacketSender sender, Minecraft client, List<Identifier> channels);
	}

	@FunctionalInterface
	public interface Unregister {
		void onChannelUnregister(ClientPacketListener handler, PacketSender sender, Minecraft client, List<Identifier> channels);
	}
}
