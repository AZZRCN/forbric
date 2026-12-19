package net.fabricmc.fabric.api.client.command.v2;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;

import net.fabricmc.fabric.impl.command.client.ClientCommandInternals;

/**
 * Helper methods for client command registration.
 */
public final class ClientCommands {
	private ClientCommands() {
	}

	/**
	 * Gets the active client command dispatcher.
	 *
	 * <p>Upstream returns the dispatcher built once at login from
	 * {@code ClientCommandRegistrationCallback}. This host rebuilds the client command dispatcher
	 * from scratch on every command-tree rebuild, so what is returned is the dispatcher handed to the
	 * <b>most recent</b> callback — see the module's {@code divergences-reported-at-runtime} detail.
	 *
	 * @return the active dispatcher, or {@code null} before the first callback
	 */
	public static CommandDispatcher<FabricClientCommandSource> getActiveDispatcher() {
		return ClientCommandInternals.getActiveDispatcher();
	}

	/**
	 * Refreshes the client's command completions.
	 *
	 * <p>Upstream re-invokes {@code ClientPacketListener.handleCommands} with the last
	 * {@code ClientboundCommandsPacket} it received. On this host that method is public, and this
	 * module retains the packet the same way upstream does, so the call is reproduced: it rebuilds
	 * the client's command tree from the last server command packet.
	 *
	 * <p>Because the host's rebuild re-posts {@code RegisterClientCommandsEvent}, every
	 * {@code ClientCommandRegistrationCallback} listener runs again as part of the refresh. That is a
	 * declared divergence from upstream, which re-merges without re-firing callbacks; see
	 * {@code fabric-command-api-v2}'s {@code custom.forbric:native}.
	 *
	 * @throws IllegalStateException if the client is not connected, or if no command packet has been
	 *         received yet
	 */
	public static void refreshCommandCompletions() {
		ClientCommandInternals.refreshCommandCompletions();
	}

	/**
	 * Creates a literal argument builder for a client command.
	 *
	 * @param name the literal name
	 * @return the created argument builder
	 */
	public static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
		return LiteralArgumentBuilder.literal(name);
	}

	/**
	 * Creates a required argument builder for a client command.
	 *
	 * @param name the argument name
	 * @param type the argument type
	 * @param <T>  the type of the parsed argument
	 * @return the created argument builder
	 */
	public static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> argument(String name,
			ArgumentType<T> type) {
		return RequiredArgumentBuilder.argument(name, type);
	}
}
