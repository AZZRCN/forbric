package net.fabricmc.fabric.api.command.v2;

import java.util.function.Predicate;

import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Registers a custom entity-selector option, e.g. {@code @e[my_option=true]}.
 *
 * <h2>Why there is no invoker mixin here</h2>
 * Upstream reaches {@code EntitySelectorOptions}'s private static {@code register} through
 * {@code EntitySelectorOptionsAccessor} ({@code @Invoker("register")}). The deployed host declares
 * that method <b>public</b> with the identical descriptor
 * {@code (String, EntitySelectorOptions$Modifier, Predicate, Component)V}, which is the descriptor
 * upstream's invoker carries, so the accessor is <b>OBSOLETED</b> and the call is the same call.
 *
 * <p>{@code registerNonRepeatable} is upstream's own composition, reproduced here: the modifier
 * runs and then the parser's custom flag for this option is set, and the option is offered only
 * while that flag is unset. That is what {@code FabricEntitySelectorParser} is for, and it is the
 * one place this module does <i>not</i> get the behaviour from the host — see that interface for
 * how the flag is stored and why upstream's own mechanism for it could not be used unchanged.
 */
public final class EntitySelectorOptionRegistry {
	private EntitySelectorOptionRegistry() {
	}

	/**
	 * Registers a custom option for the entity selector.
	 *
	 * @param id          the identifier of the option; its path is the option name in the selector
	 * @param description the description shown by {@code /help} and in suggestions
	 * @param modifier    the option's behaviour
	 * @param predicate   whether the option is available on a given parser
	 */
	public static void register(Identifier id, Component description, EntitySelectorOptions.Modifier modifier,
			Predicate<EntitySelectorParser> predicate) {
		EntitySelectorOptions.register(id.toDebugFileName(), modifier, predicate, description);
	}

	/**
	 * Registers a custom option that may not be applied twice to one selector.
	 *
	 * @param id          the identifier of the option
	 * @param description the description shown by {@code /help} and in suggestions
	 * @param modifier    the option's behaviour
	 */
	public static void registerNonRepeatable(Identifier id, Component description,
			EntitySelectorOptions.Modifier modifier) {
		register(id, description, parser -> {
			modifier.handle(parser);
			parser.setCustomFlag(id, true);
		}, parser -> !parser.getCustomFlag(id));
	}
}
