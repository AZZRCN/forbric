package net.fabricmc.loader.api;

import net.fabricmc.loader.impl.util.version.VersionParser;

/**
 * A mod version.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.Version}.
 * The static {@link #parse(String)} is a behaviourally exact port of the loader's
 * semantic-version-superset parser with a plain-string fallback.
 */
public interface Version extends Comparable<Version> {
	/**
	 * The user-friendly representation of this version.
	 */
	String getFriendlyString();

	/**
	 * Parses a version from a string notation.
	 *
	 * @param string the string notation of the version
	 * @return the parsed version
	 * @throws VersionParsingException if a problem arises during version parsing
	 */
	static Version parse(String string) throws VersionParsingException {
		return VersionParser.parse(string, false);
	}
}
