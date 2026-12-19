package net.fabricmc.fabric.impl.networking.context;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import com.mojang.authlib.GameProfile;

import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

import net.fabricmc.fabric.api.networking.v1.context.PacketContext;

/**
 * The ambient-context machinery behind {@link PacketContext}.
 *
 * <h2>ScopedValue replaced by ThreadLocal, and why that is safe here</h2>
 * Upstream binds the ambient context with {@code java.lang.ScopedValue}. This module compiles with
 * {@code --release 21} because it is guest code and must not require a newer VM than the host's
 * floor; {@code ScopedValue} is not final there. The substitution preserves the observable
 * contract: the binding is per-thread, nested, restored on the way out and restored on exception;
 * {@link #runWith} with a {@code null} context means "disabled", so {@link PacketContext#get()}
 * answers {@code null} and {@link PacketContext#orElseThrow()} throws the same
 * {@code RuntimeException} with the same message.
 *
 * <p>The one difference is inheritance: a {@code ScopedValue} binding is inherited by structured
 * subtasks spawned inside it, a {@link ThreadLocal} is not. This module never dispatches payload
 * handlers on a spawned task — it runs them on the thread the host delivered the payload on — so no
 * code path here depends on that difference. Stated rather than hidden.
 */
public final class PacketContextImpl {

	private static final ThreadLocal<PacketContext> CURRENT = new ThreadLocal<>();

	public static final PacketContext.Key<MinecraftServer> SERVER_INSTANCE = key(named("server_instance"));
	public static final PacketContext.Key<RegistryAccess> REGISTRY_ACCESS = key(named("registry_access"));
	public static final PacketContext.Key<GameProfile> GAME_PROFILE = key(named("game_profile"));
	public static final PacketContext.Key<Connection> CONNECTION = key(named("connection"));

	private PacketContextImpl() {
	}

	private static Identifier named(String path) {
		return Identifier.fromNamespaceAndPath("fabric", path);
	}

	public static PacketContext get() {
		return CURRENT.get();
	}

	/** Identical to {@link #get()}; named for the call sites where "not bound" is the interesting case. */
	public static PacketContext getRaw() {
		return CURRENT.get();
	}

	public static void runWith(PacketContext context, Runnable runnable) {
		PacketContext previous = CURRENT.get();
		CURRENT.set(context);

		try {
			runnable.run();
		} finally {
			restore(previous);
		}
	}

	public static <T> T supplyWith(PacketContext context, Supplier<T> supplier) {
		PacketContext previous = CURRENT.get();
		CURRENT.set(context);

		try {
			return supplier.get();
		} finally {
			restore(previous);
		}
	}

	private static void restore(PacketContext previous) {
		if (previous == null) {
			CURRENT.remove();
		} else {
			CURRENT.set(previous);
		}
	}

	/**
	 * Create a key whose equality is its identifier.
	 *
	 * <p>Upstream also creates a fresh key object per call and still round-trips
	 * {@code set(key(id), v)} / {@code get(key(id))}, so the identifier must be the key's identity.
	 * That is reproduced here.
	 */
	public static <T> PacketContext.Key<T> key(Identifier id) {
		return new KeyImpl<>(id);
	}

	/** Build a context carrying the four built-in read keys. */
	public static PacketContext create(MinecraftServer server, RegistryAccess registryAccess, GameProfile profile,
			Connection connection) {
		Map<PacketContext.ReadKey<?>, Object> values = new HashMap<>();

		if (server != null) {
			values.put(SERVER_INSTANCE, server);
		}

		if (registryAccess != null) {
			values.put(REGISTRY_ACCESS, registryAccess);
		}

		if (profile != null) {
			values.put(GAME_PROFILE, profile);
		}

		if (connection != null) {
			values.put(CONNECTION, connection);
		}

		return new Impl(values);
	}

	private record KeyImpl<T>(Identifier id) implements PacketContext.Key<T> {
		@Override
		public boolean equals(Object other) {
			return other instanceof KeyImpl<?> key && key.id.equals(id);
		}

		@Override
		public int hashCode() {
			return id.hashCode();
		}

		@Override
		public String toString() {
			return "PacketContext.Key[" + id + "]";
		}
	}

	/** A context: an open map of read/write keys. */
	private static final class Impl implements PacketContext {

		private final Map<ReadKey<?>, Object> values = new HashMap<>();

		private Impl(Map<ReadKey<?>, Object> seed) {
			values.putAll(seed);
		}

		@Override
		@SuppressWarnings("unchecked")
		public <T> T get(ReadKey<T> key) {
			return (T) values.get(key);
		}

		@Override
		public <T> void set(Key<T> key, T value) {
			if (value == null) {
				values.remove(key);
			} else {
				values.put(key, value);
			}
		}

		@Override
		public String toString() {
			return "PacketContext" + values.keySet();
		}
	}
}
