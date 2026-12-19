package net.fabricmc.fabric.impl.networking;

import net.minecraft.server.MinecraftServer;

/**
 * Host facts this module needs and cannot derive at the point of use.
 *
 * <p>Held from a host event rather than read out of a protected field: the running
 * {@link MinecraftServer} is captured from NeoForge's own {@code ServerStartedEvent}. On the play
 * side the server is taken from the payload's player instead, so this is only the fallback for the
 * configuration phase, where no player exists yet.
 */
public final class HostState {

	private static volatile MinecraftServer server;

	private HostState() {
	}

	public static void server(MinecraftServer value) {
		server = value;
	}

	public static MinecraftServer server() {
		return server;
	}
}
