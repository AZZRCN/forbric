package net.fabricmc.fabric.api.client.networking.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.networking.v1.PacketSender;

/**
 * Events for the lifecycle of a client-side play connection.
 *
 * <h2>Status</h2>
 * This module's client half is <b>compiled, wired and ledgered but has not been run on a live
 * client</b>: this project's acceptance harness starts a dedicated server. The firing points below
 * are established from the deployed NeoForge sources, not from a client run, and that is stated in
 * the module's evidence report rather than implied.
 *
 * <ul>
 *   <li>{@link #JOIN} — {@code ClientPlayerNetworkEvent.LoggingIn}, with a reported divergence.</li>
 *   <li>{@link #DISCONNECT} — {@code ClientPlayerNetworkEvent.LoggingOut}, with a reported
 *       divergence (NeoForge also posts it on a dimension change, where Fabric does not).</li>
 *   <li>{@link #INIT} — real as of 2026-10-25, from this module's {@code ClientPlayListenerInit} mixin
 *       at the RETURN of {@code ClientPacketListener(Minecraft, Connection, CommonListenerCookie)},
 *       which is upstream's occasion (its {@code ClientPlayNetworkAddon.invokeInitEvent}). Fires once
 *       per play connection, before the login packet has created the level.</li>
 * </ul>
 */
public final class ClientPlayConnectionEvents {

	/**
	 * Fires once per play connection, at the RETURN of the {@code ClientPacketListener} constructor.
	 *
	 * <p>This is a method hook because NeoForge posts nothing when a {@code ClientPacketListener} is
	 * constructed: its client network events ({@code ClientPlayerNetworkEvent.LoggingIn/LoggingOut})
	 * fire around the player's presence in a level, which is later and carries a {@code LocalPlayer}
	 * rather than the packet listener upstream passes. The constructor is therefore the only seam that
	 * can supply upstream's arguments, and it is a plain client class in the deployed jar.
	 */
	public static final Event<Init> INIT = EventFactory.createArrayBacked(
			Init.class,
			callbacks -> (handler, client) -> {
				for (Init callback : callbacks) {
					callback.onPlayInit(handler, client);
				}
			});

	/**
	 * Wired to {@code ClientPlayerNetworkEvent.LoggingIn}, with a reported divergence.
	 */
	public static final Event<Join> JOIN = EventFactory.createArrayBacked(
			Join.class,
			callbacks -> (handler, sender, client) -> {
				for (Join callback : callbacks) {
					callback.onPlayReady(handler, sender, client);
				}
			});

	/**
	 * Wired to {@code ClientPlayerNetworkEvent.LoggingOut}, with a reported divergence.
	 */
	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(
			Disconnect.class,
			callbacks -> (handler, client) -> {
				for (Disconnect callback : callbacks) {
					callback.onPlayDisconnect(handler, client);
				}
			});

	private ClientPlayConnectionEvents() {
	}

	@FunctionalInterface
	public interface Init {
		void onPlayInit(ClientPacketListener handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Join {
		void onPlayReady(ClientPacketListener handler, PacketSender sender, Minecraft client);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onPlayDisconnect(ClientPacketListener handler, Minecraft client);
	}
}
