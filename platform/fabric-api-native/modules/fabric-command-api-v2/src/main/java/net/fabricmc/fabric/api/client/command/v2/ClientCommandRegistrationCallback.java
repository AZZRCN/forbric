package net.fabricmc.fabric.api.client.command.v2;

import com.mojang.brigadier.CommandDispatcher;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.commands.CommandBuildContext;

/**
 * The client-side command registration hook.
 *
 * <p>Upstream fires this from a mixin on {@code ClientPacketListener.handleLogin}. On this host the
 * deployed {@code ClientCommandHandler.mergeServerCommands} posts
 * {@code net.neoforged.neoforge.client.event.RegisterClientCommandsEvent} on
 * {@code NeoForge.EVENT_BUS} — an event that extends {@code net.neoforged.bus.api.Event} and
 * implements nothing else, so it is <b>not</b> an {@code IModBusEvent} — and that call is reached
 * from both of the places the command tree is built: {@code handleCommands} and the login path.
 * This module binds that event; see
 * {@code net.fabricmc.fabric.impl.command.client.ClientCommandBridge} for the measurement and for
 * the one occasion that differs.
 */
public interface ClientCommandRegistrationCallback {
	Event<ClientCommandRegistrationCallback> EVENT = EventFactory.createArrayBacked(
			ClientCommandRegistrationCallback.class,
			(listeners) -> (dispatcher, registryAccess) -> {
				for (ClientCommandRegistrationCallback listener : listeners) {
					listener.register(dispatcher, registryAccess);
				}
			});

	/**
	 * Called when the client's command dispatcher is built.
	 *
	 * @param dispatcher     the dispatcher to register the command into
	 * @param registryAccess the build context, {@code registryAccess} in upstream's own source
	 */
	void register(CommandDispatcher<FabricClientCommandSource> dispatcher, CommandBuildContext registryAccess);
}
