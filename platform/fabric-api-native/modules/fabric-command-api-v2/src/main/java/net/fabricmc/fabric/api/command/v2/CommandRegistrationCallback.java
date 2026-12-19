package net.fabricmc.fabric.api.command.v2;

import com.mojang.brigadier.CommandDispatcher;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * The command registration hook, and the single most-used entry point of this module.
 *
 * <p>Upstream fires this from a mixin on {@code Commands.<init>}. On this host the deployed
 * {@code Commands} class already carries the same hook at the same place: its constructor ends with
 * {@code EventHooks.onCommandRegister(dispatcher, selection, buildContext)} immediately followed by
 * {@code dispatcher.setConsumer(...)} — the exact instruction upstream's {@code CommandsMixin}
 * injects before. {@code EventHooks.onCommandRegister} builds a
 * {@code net.neoforged.neoforge.event.RegisterCommandsEvent} and posts it on
 * {@code NeoForge.EVENT_BUS}, so this module reaches it by binding an ordinary game-bus listener
 * rather than by injecting into Minecraft. See {@code NativeCommandBindings} for the measurement.
 */
public interface CommandRegistrationCallback {
	Event<CommandRegistrationCallback> EVENT = EventFactory.createArrayBacked(CommandRegistrationCallback.class,
			(listeners) -> (dispatcher, registryAccess, environment) -> {
				for (CommandRegistrationCallback listener : listeners) {
					listener.register(dispatcher, registryAccess, environment);
				}
			});

	/**
	 * Called when the command dispatcher is created.
	 *
	 * @param dispatcher     the dispatcher the command is being registered into
	 * @param registryAccess the build context, {@code registryAccess} in upstream's own source
	 * @param environment    which commands the dispatcher is being built for
	 */
	void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext registryAccess,
			Commands.CommandSelection environment);
}
