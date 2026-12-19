package net.fabricmc.loader.api;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;

/**
 * A loaded mod.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.ModContainer},
 * including the {@code findPath} default and the deprecated {@code getRoot()} /
 * {@code getRootPath()} / {@code getPath(String)} trio.
 *
 * <p>Forbric's implementation is {@code net.fabricmc.loader.impl.ModContainerImpl}, backed by
 * the runtime's {@code FabricModHandle}.
 */
public interface ModContainer {
	/**
	 * The metadata of this mod.
	 */
	ModMetadata getMetadata();

	/**
	 * The root directories of the mod (inside its jar or folder), exposing its contents.
	 *
	 * <p>May be empty for builtin or other synthetic mods.
	 */
	List<Path> getRootPaths();

	/**
	 * A NIO reference to a file inside the mod's JAR or folder.
	 *
	 * @param file the location relative to a root path, using {@code /} as a separator
	 * @return the path if it exists
	 */
	default Optional<Path> findPath(String file) {
		for (Path root : getRootPaths()) {
			Path path = root.resolve(file.replace("/", root.getFileSystem().getSeparator()));
			if (Files.exists(path)) return Optional.of(path);
		}

		return Optional.empty();
	}

	/**
	 * Where the mod was loaded from originally — its jar or folder.
	 */
	ModOrigin getOrigin();

	/**
	 * The mod containing this mod (nested jar parent), if any.
	 */
	Optional<ModContainer> getContainingMod();

	/**
	 * The active mods contained within this mod (nested jar children).
	 */
	Collection<ModContainer> getContainedMods();

	/**
	 * Whether this mod is itself contained in another mod's jar (a nested jar).
	 *
	 * <p><b>Forbric addition, not part of Fabric's interface.</b> It is a default method returning
	 * {@code false} purely so that callers can ask the question without an {@code instanceof} test
	 * against Forbric's implementation classes; Fabric Loader itself has no such method, and a mod
	 * compiled against the real loader can never call it.
	 */
	default boolean isNested() {
		return false;
	}

	/**
	 * @deprecated use {@link #getRootPaths()} instead
	 */
	@Deprecated
	default Path getRoot() {
		return getRootPath();
	}

	/**
	 * @deprecated use {@link #getRootPaths()} instead
	 */
	@Deprecated
	Path getRootPath();

	/**
	 * @deprecated use {@link #findPath} instead
	 */
	@Deprecated
	Path getPath(String file);
}
