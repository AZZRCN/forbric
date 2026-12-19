package net.fabricmc.loader.impl;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;

/**
 * A {@link ModContainer} for a loader-synthesised mod that has no jar of its own — currently
 * {@code minecraft} and {@code fabricloader}, which real Fabric Loader also reports.
 *
 * <p>Root paths are empty and {@link #findPath(String)} therefore finds nothing; that is the
 * factually correct answer for a builtin mod, and Fabric's own contract describes root paths as
 * "may be empty for builtin or other synthetic mods".
 */
final class BuiltinModContainer implements ModContainer {

	private final ModMetadata metadata;

	BuiltinModContainer(ModMetadata metadata) {
		this.metadata = metadata;
	}

	@Override
	public ModMetadata getMetadata() {
		return metadata;
	}

	@Override
	public List<Path> getRootPaths() {
		return Collections.emptyList();
	}

	@Override
	public Optional<Path> findPath(String file) {
		return Optional.empty();
	}

	@Override
	public ModOrigin getOrigin() {
		return new ModOriginImpl(null);
	}

	@Override
	public Optional<ModContainer> getContainingMod() {
		return Optional.empty();
	}

	@Override
	public Collection<ModContainer> getContainedMods() {
		return Collections.emptyList();
	}

	@Override
	public boolean isNested() {
		return false;
	}

	@Override
	@Deprecated
	public Path getRootPath() {
		throw new IllegalStateException("Builtin mod '" + metadata.getId()
				+ "' has no root path; net.fabricmc.loader.api.ModContainer.getRootPath() is not meaningful for it");
	}

	@Override
	@Deprecated
	public Path getPath(String file) {
		throw new IllegalStateException("Builtin mod '" + metadata.getId()
				+ "' has no files; net.fabricmc.loader.api.ModContainer.getPath(String) is not meaningful for it");
	}

	@Override
	public String toString() {
		return "BuiltinModContainer{" + metadata.getId() + "}";
	}
}
