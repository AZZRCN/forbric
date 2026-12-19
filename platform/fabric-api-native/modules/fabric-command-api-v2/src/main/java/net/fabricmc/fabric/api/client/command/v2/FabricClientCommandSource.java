package net.fabricmc.fabric.api.client.command.v2;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/**
 * The command source a client command is executed with. Upstream's own interface, unchanged.
 *
 * <p>On this host the object a client command actually receives is
 * {@code net.neoforged.neoforge.client.ClientCommandSourceStack} — NeoForge's client-command source
 * — made into a {@code FabricClientCommandSource} by
 * {@code net.fabricmc.fabric.mixin.command.client.ClientCommandSourceStackMixin}. Fabric's own
 * source for client commands is the game's {@code ClientSuggestionProvider}, which does not exist
 * as a command source on this host: the deployed {@code ClientPacketListener.handleCommands}
 * builds its dispatcher and merges the host's client commands into it with
 * {@code ClientCommandHandler.mergeServerCommands}, and that merge runs every command against a
 * {@code ClientCommandSourceStack}. So the <i>type</i> differs and the answers do not; see the
 * module's {@code fabric.mod.json}.
 */
public interface FabricClientCommandSource extends SharedSuggestionProvider {
	/**
	 * Sends a feedback message to the player.
	 *
	 * @param message the feedback message
	 */
	void sendFeedback(Component message);

	/**
	 * Sends an error message to the player.
	 *
	 * @param message the error message
	 */
	void sendError(Component message);

	/**
	 * Gets the client instance used to run the command.
	 *
	 * @return the client
	 */
	Minecraft getClient();

	/**
	 * Gets the player that used the command.
	 *
	 * @return the player
	 */
	LocalPlayer getPlayer();

	/**
	 * Gets the entity that used the command.
	 *
	 * @return the entity
	 */
	default Entity getEntity() {
		return this.getPlayer();
	}

	/**
	 * Gets the position from where the command has been executed.
	 *
	 * @return the position
	 */
	default Vec3 getPosition() {
		return this.getPlayer().position();
	}

	/**
	 * Gets the rotation of the entity that used the command.
	 *
	 * @return the rotation
	 */
	default Vec2 getRotation() {
		return this.getPlayer().getRotationVector();
	}

	/**
	 * Gets the world where the player used the command.
	 *
	 * @return the world
	 */
	ClientLevel getLevel();

	/**
	 * Gets the meta property under {@code key} that was provided for this command source.
	 *
	 * @param key the key of the property
	 * @return the property, or {@code null} if none
	 */
	default Object getMeta(String key) {
		return null;
	}

	/**
	 * Whether the command was typed by the player rather than sent by a mod.
	 *
	 * @return {@code true} if the player sent the command
	 */
	boolean attended();
}
