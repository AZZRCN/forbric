package net.fabricmc.fabric.mixin.command.client;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.ClientCommandSourceStack;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Makes the host's own client-command source a {@code FabricClientCommandSource}.
 *
 * <h2>Why this class and not upstream's target</h2>
 * Upstream mixes the interface into {@code net.minecraft.client.multiplayer.ClientSuggestionProvider},
 * which is the string-source the vanilla client executes client commands with. On this host that
 * object is never the source of a command execution: the deployed
 * {@code ClientPacketListener.handleCommands} (patched by NeoForge) builds its dispatcher and hands
 * it to {@code ClientCommandHandler.mergeServerCommands}, and both that merge and
 * {@code ClientCommandHandler.runCommand} execute against {@code ClientCommandHandler.getSource()},
 * which returns a {@code ClientCommandSourceStack}. A mod's {@code executes(...)} lambda compiles to
 * {@code checkcast FabricClientCommandSource} on {@code ctx.getSource()}, so without this mixin the
 * first client command that touches its source throws {@code ClassCastException} naming nothing
 * useful.
 *
 * <p>{@code ClientCommandSourceStack} is a plain public non-final class extending
 * {@code CommandSourceStack}, and {@code CommandSourceStack} already implements
 * {@code SharedSuggestionProvider}, so the only members this mixin has to supply are the interface's
 * own six. The bodies are upstream's {@code ClientSuggestionProviderMixin}'s, statement for
 * statement, with {@code Minecraft.getInstance()} in place of that mixin's {@code @Shadow}-ed
 * {@code minecraft} field.
 *
 * <h2>The one member whose declaration is a genuine difference</h2>
 * {@code ClientCommandSourceStack} inherits {@code getLevel()} from {@code CommandSourceStack}
 * returning {@code ServerLevel}, while {@code FabricClientCommandSource} declares
 * {@code getLevel()} returning {@code ClientLevel}. Those are two distinct descriptors, so this
 * class declares the second one and the first is untouched: java compiles this class because its
 * supertype is {@code Object}, and at run time the two are separate methods. That is why the
 * method is not marked {@code @Override} for the host's one — it does not override it.
 *
 * <p>{@code attended()} answers {@code true}. Upstream's field defaults to {@code false} and is set
 * to {@code true} by {@code ClientPacketListenerMixin} on the provider the player's own commands are
 * sent from; {@code ClientCommandSourceStack} is exactly that provider here, and the host has no
 * "sent by a mod" variant of it.
 */
@Mixin(ClientCommandSourceStack.class)
public abstract class ClientCommandSourceStackMixin implements FabricClientCommandSource {
	@Override
	public void sendFeedback(Component message) {
		Minecraft.getInstance().gui.hud.getChat().addClientSystemMessage(message);
		Minecraft.getInstance().getNarrator().saySystemChatQueued(message);
	}

	@Override
	public void sendError(Component message) {
		this.sendFeedback(Component.empty().append(message).withStyle(ChatFormatting.RED));
	}

	@Override
	public Minecraft getClient() {
		return Minecraft.getInstance();
	}

	@Override
	public LocalPlayer getPlayer() {
		return Minecraft.getInstance().player;
	}

	@Override
	public ClientLevel getLevel() {
		return Minecraft.getInstance().level;
	}

	@Override
	public boolean attended() {
		return true;
	}
}
