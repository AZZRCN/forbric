package net.fabricmc.loader.impl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import dev.forbric.platform.neoforge.fabric.FabricModHandle;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.impl.metadata.ModMetadataImpl;
import net.fabricmc.loader.impl.metadata.ModMetadataReader;

/**
 * {@link ModContainer} backed by one {@link FabricModHandle} discovered by the Forbric runtime.
 *
 * <h2>Implemented</h2>
 *
 * {@link #getMetadata()}, {@link #getRootPaths()}, {@link #findPath(String)} and
 * {@link #getOrigin()} all work from real data: the runtime's handle plus one parse of the mod's
 * own {@code fabric.mod.json} (an unreadable metadata file throws {@link IllegalStateException}
 * naming the mod).
 *
 * <h2>Nested jars — derived, not guessed</h2>
 *
 * The frozen {@link FabricModHandle} carries no parent field, so the parent/child relationship
 * cannot be read from it. It is instead <b>derived</b> in
 * {@link FabricLoaderImpl#linkNestedJars(List)}: a mod's {@code fabric.mod.json} {@code jars}
 * entries are matched, by final path segment, against the other discovered containers' roots.
 * Only a match between two different roots counts, so a top-level mod cannot accidentally be
 * reclassified as nested.
 *
 * <ul>
 *   <li>{@link #getContainedMods()} then returns the discovered mods whose jars that mod
 *       declares — the empty result for a mod that declares no {@code jars} is the true answer.</li>
 *   <li>{@link #getContainingMod()} returns the declaring container, or {@link Optional#empty()}
 *       for a mod that nothing declares.</li>
 * </ul>
 *
 * Because the linkage is heuristic on path spelling, a mod whose jar is nested but never declared
 * by any {@code jars} entry reports no parent. Reporting "no parent" is the honest state of the
 * information available; inventing one is not an option.
 */
public final class ModContainerImpl implements ModContainer {

	private final FabricModHandle handle;

	private volatile ModMetadata metadata;
	private volatile List<ModContainer> contained = List.of();
	private volatile ModContainer containing;

	/** A container; nesting is derived later by {@link FabricLoaderImpl#linkNestedJars}. */
	public ModContainerImpl(FabricModHandle handle) {
		if (handle == null) {
			throw new NullPointerException("handle");
		}

		this.handle = handle;
	}

	/**
	 * Whether this mod is the child of another container.
	 *
	 * <p>Exposed as {@code isNested()} so callers never need to test whether a container happens
	 * to be a {@link ModContainerImpl}: the loader's synthetic containers implement it too.
	 *
	 * <p>Derived from the declared nested-jar relationship, because the frozen
	 * {@link FabricModHandle} carries no parent field. See
	 * {@link FabricLoaderImpl#linkNestedJars} for the matching rule.</p>
	 */
	@Override
	public boolean isNested() {
		return containing != null;
	}

	/** The runtime's handle for this mod. */
	public FabricModHandle handle() {
		return handle;
	}

	/** Sets the derived nesting. Called once, during mod-list construction. */
	void linkNesting(ModContainer containing, List<ModContainer> contained) {
		this.containing = containing;
		this.contained = List.copyOf(contained);
	}

	@Override
	public ModMetadata getMetadata() {
		ModMetadata local = metadata;

		if (local == null) {
			synchronized (this) {
				local = metadata;
				if (local == null) {
					local = new ModMetadataImpl(ModMetadataReader.read(
							handle.root(), handle.id(), handle.version()));
					metadata = local;
				}
			}
		}

		return local;
	}

	/** The parsed nested-jar declarations, or an empty list when there are none. */
	List<ModMetadataReader.NestedJar> declaredNestedJars() {
		ModMetadata local = getMetadata();

		return local instanceof ModMetadataImpl ? ((ModMetadataImpl) local).nestedJars() : List.of();
	}

	@Override
	public List<Path> getRootPaths() {
		Path root = handle.root();

		if (root == null) {
			// The frozen handle contract allows a synthetic mod without a root; report that
			// honestly rather than inventing a directory.
			return Collections.emptyList();
		}

		// Fabric's contract is the roots *inside* the mod's jar (a zip filesystem path), not the jar
		// file itself: ModContainer.findPath resolves a file name against these roots and checks
		// Files.exists. Handing back the jar file made every findPath return Optional.empty, which is
		// what skyblock-api's getRepo(...).orElseThrow() hit (measured: NoSuchElementException in
		// SimpleItemAPI.<clinit>).
		if (rootPaths == null) {
			rootPaths = Collections.singletonList(modRoot(root));
		}
		return rootPaths;
	}

	private List<Path> rootPaths;

	private static Path modRoot(Path root) {
		if (!Files.isRegularFile(root) || !root.toString().endsWith(".jar")) {
			return root;
		}
		try {
			java.net.URI uri = java.net.URI.create("jar:" + root.toUri());
			java.nio.file.FileSystem existing;
			try {
				existing = java.nio.file.FileSystems.getFileSystem(uri);
			} catch (java.nio.file.FileSystemNotFoundException missing) {
				existing = java.nio.file.FileSystems.newFileSystem(uri, java.util.Map.of());
			}
			return existing.getPath("/");
		} catch (Throwable t) {
			// A jar that cannot be opened keeps the old behaviour instead of failing the container.
			return root;
		}
	}

	@Override
	public ModOrigin getOrigin() {
		return new ModOriginImpl(handle.root());
	}

	@Override
	public Optional<ModContainer> getContainingMod() {
		return Optional.ofNullable(containing);
	}

	@Override
	public java.util.Collection<ModContainer> getContainedMods() {
		return contained;
	}

	@Override
	@Deprecated
	public Path getRootPath() {
		List<Path> roots = getRootPaths();

		if (roots.size() != 1) {
			throw new IllegalStateException("Mod " + handle.id() + " has " + roots.size()
					+ " root paths; net.fabricmc.loader.api.ModContainer.getRootPath() is ambiguous, "
					+ "use getRootPaths()");
		}

		return roots.get(0);
	}

	@Override
	@Deprecated
	public Path getPath(String file) {
		Optional<Path> path = findPath(file);

		if (path.isPresent()) {
			return path.get();
		}

		// Fabric's contract for the deprecated method is "the path, or the resolved path even
		// though it is absent"; it never returns null. Preserve that.
		return getRootPath().resolve(file.replace("/", getRootPath().getFileSystem().getSeparator()));
	}

	@Override
	public String toString() {
		return "ModContainer{" + handle.id() + " " + handle.version()
				+ (isNested() ? " nested" : "") + "}";
	}
}
