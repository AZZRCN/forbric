package net.fabricmc.fabric.api.networking.v1.context;

import java.util.function.Supplier;

import com.mojang.authlib.GameProfile;

import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

import net.fabricmc.fabric.impl.networking.context.PacketContextImpl;

/**
 * Ambient, per-dispatch context for the code that handles a payload.
 *
 * <h2>What changed in this implementation, and why it is still faithful</h2>
 * Upstream binds this with {@code java.lang.ScopedValue}. This module compiles with
 * {@code --release 21} because it is guest code and must not require a newer VM than the host's
 * floor, and {@code ScopedValue} only became final in a later release. The substitution is a
 * {@link ThreadLocal} holding the same value, with an explicit "disabled" sentinel so that
 * {@link #runWithoutContext} has the same meaning it does upstream: inside it, {@link #get()}
 * answers {@code null} and {@link #orElseThrow()} throws the same exception type and message.
 *
 * <p>The observable difference is threading scope only: a {@code ScopedValue} binding is inherited
 * by structured subtasks, a {@link ThreadLocal} is not. Payload dispatch is not structured-concurrent
 * here — the module invokes handlers on the thread the host delivered the payload on — so nothing in
 * this module's dispatch path depends on the difference. It is stated rather than hidden.
 */
public interface PacketContext {

	ReadKey<MinecraftServer> SERVER_INSTANCE = PacketContextImpl.SERVER_INSTANCE;
	ReadKey<RegistryAccess> REGISTRY_ACCESS = PacketContextImpl.REGISTRY_ACCESS;
	ReadKey<GameProfile> GAME_PROFILE = PacketContextImpl.GAME_PROFILE;
	ReadKey<Connection> CONNECTION = PacketContextImpl.CONNECTION;

	/**
	 * A typed read handle. Reading a key that this context does not carry answers {@code null}.
	 */
	interface ReadKey<T> {
	}

	/**
	 * A typed read/write handle, created by {@link #key(Identifier)} or by the constants above.
	 */
	interface Key<T> extends ReadKey<T> {
	}

	<T> T get(ReadKey<T> key);

	default <T> T orElseThrow(ReadKey<T> key) {
		return java.util.Objects.requireNonNull(get(key), () -> "No value for packet context key " + key);
	}

	default <T> T orElse(ReadKey<T> key, T fallback) {
		return java.util.Objects.requireNonNullElse(get(key), fallback);
	}

	<T> void set(Key<T> key, T value);

	/**
	 * The context of the dispatch currently running on this thread, or {@code null}.
	 */
	static PacketContext get() {
		return PacketContextImpl.get();
	}

	/**
	 * The context of the dispatch currently running on this thread.
	 *
	 * @throws RuntimeException if there is none, or if the context is explicitly disabled
	 */
	static PacketContext orElseThrow() {
		PacketContext value = PacketContextImpl.getRaw();

		if (value == null) {
			throw new RuntimeException("PacketContext is required, but it was disabled!");
		}

		return value;
	}

	static void runWithContext(PacketContextProvider provider, Runnable runnable) {
		PacketContextImpl.runWith(provider.getPacketContext(), runnable);
	}

	static <T> T supplyWithContext(PacketContextProvider provider, Supplier<T> supplier) {
		return PacketContextImpl.supplyWith(provider.getPacketContext(), supplier);
	}

	static void runWithoutContext(Runnable runnable) {
		PacketContextImpl.runWith(null, runnable);
	}

	static <T> T supplyWithoutContext(Supplier<T> supplier) {
		return PacketContextImpl.supplyWith(null, supplier);
	}

	/**
	 * Create a key for {@code id}.
	 *
	 * <p>As upstream: a fresh key object each call, whose identity <i>is</i> the identifier, so that
	 * {@code set(key(id), v)} and {@code get(key(id))} meet on the same value.
	 */
	static <T> Key<T> key(Identifier id) {
		return PacketContextImpl.key(id);
	}
}
