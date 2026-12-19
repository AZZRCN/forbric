package net.fabricmc.loader.api.metadata;

import java.nio.file.Path;
import java.util.List;

/**
 * Where a mod was originally loaded from.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.metadata.ModOrigin}.
 */
public interface ModOrigin {
	/**
	 * The kind of this origin, which determines the available methods.
	 */
	Kind getKind();

	/**
	 * The jar or folder paths, for a {@link Kind#PATH} origin.
	 *
	 * @throws UnsupportedOperationException for incompatible kinds
	 */
	List<Path> getPaths();

	/**
	 * The parent mod id, for a {@link Kind#NESTED} origin.
	 *
	 * @throws UnsupportedOperationException for incompatible kinds
	 */
	String getParentModId();

	/**
	 * The sub-location inside the parent mod, for a {@link Kind#NESTED} origin.
	 *
	 * @throws UnsupportedOperationException for incompatible kinds
	 */
	String getParentSubLocation();

	/**
	 * Non-exhaustive list of origin kinds; use a default switch case.
	 */
	enum Kind {
		PATH, NESTED, UNKNOWN
	}
}
