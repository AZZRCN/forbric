package net.fabricmc.loader.api;

import java.io.File;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;

/**
 * The public-facing Fabric Loader instance.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.FabricLoader}, except
 * that {@link #getInstance()} returns Forbric's implementation:
 *
 * <pre>
 * static FabricLoader getInstance() {
 *     FabricLoaderImpl ret = FabricLoaderImpl.INSTANCE;
 *     if (ret == null) throw new RuntimeException("Accessed FabricLoader too early!");
 *     return ret;
 * }
 * </pre>
 *
 * <h2>Where this interface's implementations throw</h2>
 *
 * <p>Forbric's shim applies a strict honesty rule: a method that is not genuinely implemented
 * throws {@link UnsupportedOperationException} naming the method, rather than returning a
 * plausible-looking {@code null} or empty collection. A Fabric mod that silently observes "no
 * mods" or a null metadata field misbehaves in ways that are very hard to trace back to this
 * layer; a loud throw names the missing capability immediately.
 *
 * <p>The exceptions to that rule are cases where the empty or false answer is <i>factually
 * correct</i> — {@code isModLoaded("nonexistent")} is genuinely {@code false}, and
 * {@code getAllMods()} is genuinely the list the runtime discovered.
 *
 * <p>Methods whose real behaviour depends on runtime capabilities that the frozen
 * {@code FabricRuntimeBridge} seam does not model therefore throw; each throwing site names
 * itself and the missing capability. See {@link FabricLoaderImpl} for the concrete list.
 */
public interface FabricLoader {
	/**
	 * The public-facing Fabric Loader instance.
	 *
	 * <p>This is the SAME singleton real Fabric Loader exposes
	 * ({@code FabricLoaderImpl.INSTANCE}); it is not a new object per call. A fresh instance per
	 * call is not a harmless difference: the loader's container list is cached per instance, so
	 * every {@code isModLoaded} query from a mod rebuilt the whole list and re-read every mod's
	 * {@code fabric.mod.json} from disk. Measured 2026-12-06 on {@code my-biome-is-so-beautiful}:
	 * {@code rustling_leaves} calls {@code isModLoaded} from its {@code GameRenderer.render} hook,
	 * and the Render thread was captured in
	 * {@code FabricLoaderImpl.snapshot -> linkNestedJars -> ModMetadataReader.read} in two thread
	 * dumps 90 s apart, on the render loop, instead of loading the world.
	 *
	 * @throws IllegalStateException if the Forbric compatibility runtime is not running
	 */
	static FabricLoader getInstance() {
		return FabricLoaderImpl.INSTANCE;
	}

	/**
	 * All entrypoints declared under {@code key} that are instances of {@code type}.
	 *
	 * @param key  the entrypoint key in {@code fabric.mod.json}
	 * @param type the expected entrypoint type
	 * @throws EntrypointException if a problem arises during entrypoint creation
	 */
	<T> List<T> getEntrypoints(String key, Class<T> type);

	/**
	 * All entrypoints declared under {@code key}, wrapped with the mod that provided them.
	 *
	 * @param key  the entrypoint key in {@code fabric.mod.json}
	 * @param type the expected entrypoint type
	 * @throws EntrypointException if a problem arises during entrypoint creation
	 */
	<T> List<EntrypointContainer<T>> getEntrypointContainers(String key, Class<T> type);

	/**
	 * Invokes {@code invoker} on every entrypoint that {@link #getEntrypointContainers} would
	 * return. Exceptions are collected and thrown after all entrypoints have been invoked.
	 */
	<T> void invokeEntrypoints(String key, Class<T> type, Consumer<? super T> invoker);

	/**
	 * The object share for inter-mod communication.
	 */
	ObjectShare getObjectShare();

	/**
	 * The current mapping resolver.
	 */
	MappingResolver getMappingResolver();

	/**
	 * The container of a given mod, if present.
	 */
	Optional<ModContainer> getModContainer(String id);

	/**
	 * All loaded mod containers, in load order.
	 */
	Collection<ModContainer> getAllMods();

	/**
	 * Whether a mod with the given id (or provided alias) is loaded.
	 */
	boolean isModLoaded(String id);

	/**
	 * Whether Loader is running in a development environment.
	 */
	boolean isDevelopmentEnvironment();

	/**
	 * The current environment type.
	 */
	EnvType getEnvironmentType();

	/**
	 * The original unprocessed game version.
	 */
	String getRawGameVersion();

	/**
	 * The current game instance.
	 *
	 * @deprecated experimental in Fabric, and not implemented by Forbric
	 */
	@Deprecated
	Object getGameInstance();

	/**
	 * The current game working directory.
	 */
	Path getGameDir();

	/**
	 * @deprecated use {@link #getGameDir()}
	 */
	@Deprecated
	default File getGameDirectory() {
		return getGameDir().toFile();
	}

	/**
	 * The current directory for game configuration files.
	 */
	Path getConfigDir();

	/**
	 * @deprecated use {@link #getConfigDir()}
	 */
	@Deprecated
	default File getConfigDirectory() {
		return getConfigDir().toFile();
	}

	/**
	 * The command line arguments used to launch the game.
	 *
	 * @param sanitize whether to try to strip sensitive information
	 */
	String[] getLaunchArguments(boolean sanitize);
}
