package net.fabricmc.fabric.impl.command.client;

import com.mojang.brigadier.CommandDispatcher;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.impl.command.NativeCommandDivergences;

/**
 * The client-side state behind {@code ClientCommands}.
 *
 * <h2>What upstream's version does, and what is done instead</h2>
 * Upstream's {@code ClientCommandInternals} is a small machine: it holds the client dispatcher,
 * captures the last {@code ClientboundCommandsPacket} through a mixin field, merges the client
 * commands into the server-provided tree inside {@code handleCommands}, intercepts {@code sendCommand}
 * and {@code sendUnattendedCommand} so a client command never reaches the server, and adds a
 * {@code /fabric} help command.
 *
 * <p>On this host the merge and the local execution are <b>OBSOLETED</b>, because NeoForge already
 * implements the same behaviour for its own client commands, at the same places:
 *
 * <ul>
 *   <li>{@code net.neoforged.neoforge.client.ClientCommandHandler.mergeServerCommands} is where the
 *       host's own client commands are collected and merged into the server's tree. It is called
 *       from the deployed {@code ClientPacketListener.handleCommands} — which the host patches to
 *       read {@code this.commands = ClientCommandHandler.mergeServerCommands(...)} — and from the
 *       login path. So "the client's command tree contains locally-registered commands and they are
 *       executed locally" is the host's behaviour already, for every command registered into that
 *       dispatcher.</li>
 *   <li>{@code ClientCommandHandler.runCommand} is the host's local executor and
 *       {@code ClientCommandHandler.getSource()} is the source it executes against.</li>
 * </ul>
 *
 * <p>So this class keeps only what the published API needs: the dispatcher the most recent
 * {@code RegisterClientCommandsEvent} handed over, and the replay behind
 * {@code refreshCommandCompletions()}.
 *
 * <h2>{@code refreshCommandCompletions()}: reproduced by replaying the retained packet</h2>
 * The method is <b>no longer refused</b>. The host's {@code handleCommands} merges client commands
 * inside itself but does not retain the packet, so this module keeps the packet the way upstream does
 * — in a {@code @Unique} field on a client mixin, read through
 * {@link LastReceivedCommandsPacketAccessor} — and re-invokes the PUBLIC
 * {@code handleCommands(ClientboundCommandsPacket)} with it. That rebuilds the client's command tree
 * from the same server tree it was built from, which is the whole of what upstream's method does:
 *
 * <pre>
 *   ClientPacketListener connection = Minecraft.getInstance().getConnection();
 *   if (connection == null) throw new IllegalStateException("Not connected to a server ...");
 *   ClientboundCommandsPacket packet =
 *       ((LastReceivedCommandsPacketAccessor) connection).fabric_api$getLastReceivedCommandsPacket();
 *   if (packet == null) throw new IllegalStateException("Not yet received a 'minecraft:commands' packet!");
 *   connection.handleCommands(packet);
 * </pre>
 *
 * <h2>The one divergence this replay carries, named</h2>
 * The host's {@code handleCommands} calls {@code ClientCommandHandler.mergeServerCommands}, which
 * <b>posts {@code RegisterClientCommandsEvent} every time</b>. So a replay re-fires every
 * {@code ClientCommandRegistrationCallback} listener, where upstream re-merges its already-built
 * dispatcher without firing any callback again. The consequence is recorded under
 * {@link NativeCommandDivergences#REFRESH_REPOSTS_REGISTRATION_EVENT}: a callback whose registration
 * depends on mutable state is re-evaluated (which is what makes a refresh able to reveal a command the
 * first tree build hid), and a callback with side effects runs again on every refresh. The command
 * tree itself does not gain duplicates, because the host builds a fresh dispatcher for every merge.
 */
public final class ClientCommandInternals {
	private static volatile CommandDispatcher<FabricClientCommandSource> activeDispatcher;

	private ClientCommandInternals() {
	}

	/** Records the dispatcher the host handed to the callback. */
	static void setActiveDispatcher(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		activeDispatcher = dispatcher;
	}

	/** The dispatcher handed to the most recent callback, or {@code null} before the first one. */
	public static CommandDispatcher<FabricClientCommandSource> getActiveDispatcher() {
		return activeDispatcher;
	}

	/**
	 * Replays the last received {@code ClientboundCommandsPacket} through the client's own handler.
	 *
	 * <p>The host's {@code handleCommands} is public and rebuilds the client command tree, so this is
	 * the same call upstream makes, against the same object.
	 *
	 * @throws IllegalStateException if there is no client connection yet, or if this connection has not
	 *         received a {@code minecraft:commands} packet yet — in both cases there is nothing to
	 *         replay, and the message names which of the two it is
	 */
	public static void refreshCommandCompletions() {
		ClientPacketListener connection = Minecraft.getInstance().getConnection();

		if (connection == null) {
			throw new IllegalStateException("ClientCommands.refreshCommandCompletions(): there is no"
					+ " client connection, so no 'minecraft:commands' packet has been received and there"
					+ " is nothing to replay. This method can only be called from a world.");
		}

		ClientboundCommandsPacket packet =
				((LastReceivedCommandsPacketAccessor) connection).fabric_api$getLastReceivedCommandsPacket();

		if (packet == null) {
			throw new IllegalStateException("ClientCommands.refreshCommandCompletions(): this"
					+ " ClientPacketListener has not received a 'minecraft:commands' packet yet, so the"
					+ " client's command tree has never been built from a server packet and there is"
					+ " nothing to replay. Upstream throws the same exception from the same state.");
		}

		// The public host method, not an invoker: javap shows
		// `public void handleCommands(net.minecraft.network.protocol.game.ClientboundCommandsPacket)`.
		connection.handleCommands(packet);
	}
}
