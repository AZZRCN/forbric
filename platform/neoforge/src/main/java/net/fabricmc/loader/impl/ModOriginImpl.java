package net.fabricmc.loader.impl;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import net.fabricmc.loader.api.metadata.ModOrigin;

/**
 * A {@link ModOrigin#Kind#PATH} origin: the jar file or exploded directory the runtime
 * discovered the mod from.
 *
 * <p>Fabric distinguishes {@code PATH} (a user-visible file) from {@code NESTED} (a jar inside
 * another mod's jar). Forbric reports every discovered mod as its own top-level container, so
 * {@code PATH} is the honest kind and the {@code getParent*} accessors throw, exactly as the
 * Fabric contract requires for an origin of an incompatible kind.
 */
public final class ModOriginImpl implements ModOrigin {

	private final Path path;

	public ModOriginImpl(Path path) {
		this.path = path;
	}

	@Override
	public Kind getKind() {
		return Kind.PATH;
	}

	@Override
	public List<Path> getPaths() {
		if (path == null) {
			return Collections.emptyList();
		}

		return Collections.singletonList(path);
	}

	@Override
	public String getParentModId() {
		throw new UnsupportedOperationException(
				"net.fabricmc.loader.api.metadata.ModOrigin.getParentModId() is not implemented by Forbric's "
						+ "Fabric compatibility layer: Forbric reports every discovered mod as a PATH origin, "
						+ "never as a NESTED one");
	}

	@Override
	public String getParentSubLocation() {
		throw new UnsupportedOperationException(
				"net.fabricmc.loader.api.metadata.ModOrigin.getParentSubLocation() is not implemented by Forbric's "
						+ "Fabric compatibility layer: Forbric reports every discovered mod as a PATH origin, "
						+ "never as a NESTED one");
	}

	@Override
	public String toString() {
		return "ModOrigin[PATH " + path + "]";
	}
}
