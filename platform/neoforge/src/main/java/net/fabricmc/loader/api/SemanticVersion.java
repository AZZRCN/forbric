package net.fabricmc.loader.api;

import java.util.Optional;

import net.fabricmc.loader.impl.util.version.VersionParser;

/**
 * A <a href="https://semver.org/">semantic version</a>.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.SemanticVersion}.
 */
public interface SemanticVersion extends Version {
	/**
	 * The value of {@linkplain #getVersionComponent(int) version component} that indicates
	 * a {@linkplain #hasWildcard() wildcard}.
	 */
	int COMPONENT_WILDCARD = Integer.MIN_VALUE;

	/**
	 * The number of components in this version.
	 */
	int getVersionComponentCount();

	/**
	 * The version component at {@code pos}, or {@link #COMPONENT_WILDCARD} for a wildcard.
	 */
	int getVersionComponent(int pos);

	/**
	 * The prerelease key (the part after {@code -}), if any.
	 */
	Optional<String> getPrereleaseKey();

	/**
	 * The build key (the part after {@code +}), if any.
	 */
	Optional<String> getBuildKey();

	/**
	 * Whether a wildcard component ({@code x}, {@code X} or {@code *}) is present.
	 */
	boolean hasWildcard();

	/**
	 * @deprecated Use {@link #compareTo(Version)} instead
	 */
	@Deprecated
	default int compareTo(SemanticVersion o) {
		return compareTo((Version) o);
	}

	/**
	 * Parses a semantic version from a string notation.
	 *
	 * @throws VersionParsingException if the notation is not semantic-version compatible
	 */
	static SemanticVersion parse(String s) throws VersionParsingException {
		return VersionParser.parseSemantic(s);
	}
}
