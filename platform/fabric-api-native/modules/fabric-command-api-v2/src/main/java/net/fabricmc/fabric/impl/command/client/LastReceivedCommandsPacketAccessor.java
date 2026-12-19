package net.fabricmc.fabric.impl.command.client;

import net.minecraft.network.protocol.game.ClientboundCommandsPacket;

/**
 * The accessor that makes {@code ClientPacketListener}'s retained command packet readable from
 * {@link ClientCommandInternals}.
 *
 * <h2>Why an interface and not an {@code @Invoker} or an access widener</h2>
 * The client's {@code handleCommands(ClientboundCommandsPacket)} is <b>public</b> on this host, so the
 * replay itself needs no accessor at all. The FIELD is the thing that does not exist on the host:
 * upstream declares {@code @Unique private ClientboundCommandsPacket lastReceivedCommandsPacket} in its
 * {@code ClientPacketListenerMixin} and reads it back through a nested accessor interface. This module
 * reproduces that shape - the mixin merges the field and implements this interface - without upstream's
 * field initialiser, which is this project's measured defect: a {@code @Unique} instance-field
 * initialiser is merged as a field but the initialiser is not written, so the field stays null and
 * every member comparison still passes.
 *
 * <p>The getter is named with the {@code fabric_api$} prefix so it cannot collide with a member the
 * game or another mod adds to the class later.
 */
public interface LastReceivedCommandsPacketAccessor {
	/**
	 * The packet most recently passed to {@code ClientPacketListener.handleCommands}, or
	 * {@code null} if this listener has not received one yet.
	 *
	 * @return the retained packet, or {@code null}
	 */
	ClientboundCommandsPacket fabric_api$getLastReceivedCommandsPacket();
}
