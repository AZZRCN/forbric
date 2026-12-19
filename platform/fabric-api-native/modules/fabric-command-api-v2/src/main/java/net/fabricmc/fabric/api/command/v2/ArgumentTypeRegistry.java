package net.fabricmc.fabric.api.command.v2;

import com.mojang.brigadier.arguments.ArgumentType;

import net.minecraft.commands.synchronization.ArgumentTypeInfo;
import net.minecraft.commands.synchronization.ArgumentTypeInfos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

/**
 * Registers a custom argument type.
 *
 * <h2>Why there is no accessor mixin here</h2>
 * Upstream reaches {@code ArgumentTypeInfos}' private static {@code BY_CLASS} map through
 * {@code ArgumentTypeInfosAccessor} ({@code @Accessor("BY_CLASS")}) and then calls
 * {@code Registry.register(BuiltInRegistries.COMMAND_ARGUMENT_TYPE, id, info)}. The deployed host
 * has widened that map's owner: {@code ArgumentTypeInfos.registerByClass(Class, ArgumentTypeInfo)}
 * is <b>public</b> and its whole body is
 *
 * <pre>
 *   0: getstatic  BY_CLASS
 *   3: aload_0
 *   4: aload_1
 *   5: invokeinterface Map.put
 *  10: pop
 *  11: aload_1
 *  12: areturn
 * </pre>
 *
 * which is byte for byte what upstream's accessor is used for. So the upstream injector is
 * <b>OBSOLETED</b> by the host's own API, not approximated: the map is written by the host's own
 * method and the registry registration is the same call upstream makes.
 *
 * <p>The one thing that is <i>not</i> the same is the return value: upstream discards
 * {@code Map.put}'s old value, and {@code registerByClass} returns the new one. Nothing observable
 * reads either.
 */
public final class ArgumentTypeRegistry {
	private ArgumentTypeRegistry() {
	}

	/**
	 * Registers an argument type to the builtin registry.
	 *
	 * @param id    the identifier of the argument type
	 * @param clazz the class of the argument type
	 * @param info  the argument type info for this argument type
	 * @param <A>   the argument type
	 * @param <T>   the argument type info's template
	 */
	@SuppressWarnings("unchecked")
	public static <A extends ArgumentType<?>, T extends ArgumentTypeInfo.Template<A>> void registerArgumentType(
			Identifier id, Class<? extends A> clazz, ArgumentTypeInfo<A, T> info) {
		ArgumentTypeInfos.registerByClass((Class<A>)clazz, info);
		Registry.register(BuiltInRegistries.COMMAND_ARGUMENT_TYPE, id, info);
	}
}
