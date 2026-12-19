package net.fabricmc.loader.impl.util.version;

import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

/**
 * Version-string parsing entry point, behaviourally ported from Fabric Loader's internal
 * parser of the same name.
 *
 * <p>{@link #parse(String, boolean)} tries the semantic-version superset first and falls back to
 * a plain {@link StringVersion}, which mirrors the loader exactly: {@code Version.parse} never
 * rejects a non-semver string.
 */
public final class VersionParser {

	private VersionParser() {
	}

	/**
	 * Parses a version, preferring {@link SemanticVersionImpl}.
	 *
	 * @param s      the version string; must be non-empty
	 * @param storeX whether to accept {@code x}/{@code X}/{@code *} wildcard components
	 * @throws VersionParsingException if {@code s} is null or empty
	 */
	public static Version parse(String s, boolean storeX) throws VersionParsingException {
		if (s == null || s.isEmpty()) {
			throw new VersionParsingException("Version must be a non-empty string!");
		}

		Version version;

		try {
			version = new SemanticVersionImpl(s, storeX);
		} catch (VersionParsingException e) {
			version = new StringVersion(s);
		}

		return version;
	}

	/**
	 * Parses a version that must be semantic-version compatible.
	 *
	 * @throws VersionParsingException if {@code s} is null, empty, or not semver compatible
	 */
	public static SemanticVersion parseSemantic(String s) throws VersionParsingException {
		if (s == null || s.isEmpty()) {
			throw new VersionParsingException("Version must be a non-empty string!");
		}

		return new SemanticVersionImpl(s, false);
	}
}
