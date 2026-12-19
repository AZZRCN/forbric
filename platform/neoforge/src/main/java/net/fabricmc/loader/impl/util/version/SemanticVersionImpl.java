package net.fabricmc.loader.impl.util.version;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.StringTokenizer;
import java.util.regex.Pattern;

import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

/**
 * A superset of <a href="https://semver.org">semantic version</a> parsing and comparison,
 * behaviourally ported from Fabric Loader's implementation of the same name.
 *
 * <p>The superset allows an arbitrary number of numeric components (at least one) and
 * {@code x}/{@code X}/{@code *} wildcards in a non-leading component when {@code storeX} is set,
 * which is what dependency range notation such as {@code 1.19.x} needs.
 *
 * <p>This class is internal to the shim; mods are expected to reach it through the
 * {@link SemanticVersion} interface.
 */
public class SemanticVersionImpl implements SemanticVersion {
	private static final Pattern DOT_SEPARATED_ID = Pattern.compile("|[-0-9A-Za-z]+(\\.[-0-9A-Za-z]+)*");
	private static final Pattern UNSIGNED_INTEGER = Pattern.compile("0|[1-9][0-9]*");

	private final int[] components;
	private final String prerelease;
	private final String build;
	private final String friendlyName;

	/**
	 * Parses {@code version} as a (superset) semantic version.
	 *
	 * @param storeX whether {@code x}/{@code X}/{@code *} components are stored as
	 *               {@link #COMPONENT_WILDCARD} instead of being rejected
	 */
	public SemanticVersionImpl(String version, boolean storeX) throws VersionParsingException {
		Objects.requireNonNull(version, "version");

		String working = version;
		String parsedBuild;
		String parsedPrerelease;

		int buildDelimPos = working.indexOf('+');
		if (buildDelimPos >= 0) {
			parsedBuild = working.substring(buildDelimPos + 1);
			working = working.substring(0, buildDelimPos);
		} else {
			parsedBuild = null;
		}

		int dashDelimPos = working.indexOf('-');
		if (dashDelimPos >= 0) {
			parsedPrerelease = working.substring(dashDelimPos + 1);
			working = working.substring(0, dashDelimPos);
		} else {
			parsedPrerelease = null;
		}

		if (parsedPrerelease != null && !DOT_SEPARATED_ID.matcher(parsedPrerelease).matches()) {
			throw new VersionParsingException("Invalid prerelease string '" + parsedPrerelease + "'!");
		}

		if (working.endsWith(".")) {
			throw new VersionParsingException("Negative version number component found!");
		} else if (working.startsWith(".")) {
			throw new VersionParsingException("Missing version component!");
		}

		String[] componentStrings = working.split("\\.");
		if (componentStrings.length < 1) {
			throw new VersionParsingException("Did not provide version numbers!");
		}

		int[] parsedComponents = new int[componentStrings.length];
		int firstWildcardIdx = -1;

		for (int i = 0; i < componentStrings.length; i++) {
			String compStr = componentStrings[i];

			if (storeX) {
				if (compStr.equals("x") || compStr.equals("X") || compStr.equals("*")) {
					if (parsedPrerelease != null) {
						throw new VersionParsingException("Pre-release versions are not allowed to use X-ranges!");
					}

					parsedComponents[i] = COMPONENT_WILDCARD;
					if (firstWildcardIdx < 0) firstWildcardIdx = i;
					continue;
				} else if (i > 0 && parsedComponents[i - 1] == COMPONENT_WILDCARD) {
					throw new VersionParsingException("Interjacent wildcard (1.x.2) are disallowed!");
				}
			}

			if (compStr.trim().isEmpty()) {
				throw new VersionParsingException("Missing version number component!");
			}

			try {
				parsedComponents[i] = Integer.parseInt(compStr);

				if (parsedComponents[i] < 0) {
					throw new VersionParsingException("Negative version number component '" + compStr + "'!");
				}
			} catch (NumberFormatException e) {
				throw new VersionParsingException("Could not parse version number component '" + compStr + "'!", e);
			}
		}

		if (storeX && parsedComponents.length == 1 && parsedComponents[0] == COMPONENT_WILDCARD) {
			throw new VersionParsingException("Versions of form 'x' or 'X' not allowed!");
		}

		// strip extra wildcards (1.x.x -> 1.x)
		if (firstWildcardIdx > 0 && parsedComponents.length > firstWildcardIdx + 1) {
			parsedComponents = Arrays.copyOf(parsedComponents, firstWildcardIdx + 1);
		}

		this.components = parsedComponents;
		this.prerelease = parsedPrerelease;
		this.build = parsedBuild;
		this.friendlyName = buildFriendlyName(parsedComponents, parsedPrerelease, parsedBuild);
	}

	/**
	 * Constructs a version directly from components, as Fabric's own interval arithmetic does
	 * when it derives range bounds such as {@code 1.20.0} from {@code ^1.19}.
	 */
	public SemanticVersionImpl(int[] components, String prerelease, String build) {
		if (components.length == 0 || components[0] == COMPONENT_WILDCARD) {
			throw new IllegalArgumentException("Invalid components: " + Arrays.toString(components));
		}

		this.components = components.clone();
		this.prerelease = prerelease;
		this.build = build;
		this.friendlyName = buildFriendlyName(this.components, prerelease, build);
	}

	private static String buildFriendlyName(int[] components, String prerelease, String build) {
		StringBuilder sb = new StringBuilder();
		boolean first = true;

		for (int component : components) {
			if (first) {
				first = false;
			} else {
				sb.append('.');
			}

			if (component == COMPONENT_WILDCARD) {
				sb.append('x');
			} else {
				sb.append(component);
			}
		}

		if (prerelease != null) {
			sb.append('-').append(prerelease);
		}

		if (build != null) {
			sb.append('+').append(build);
		}

		return sb.toString();
	}

	@Override
	public int getVersionComponentCount() {
		return components.length;
	}

	@Override
	public int getVersionComponent(int pos) {
		if (pos < 0) {
			throw new IllegalArgumentException("Tried to access negative version number component!");
		} else if (pos >= components.length) {
			// Repeat "x" if x-range, otherwise repeat "0".
			return components[components.length - 1] == COMPONENT_WILDCARD ? COMPONENT_WILDCARD : 0;
		} else {
			return components[pos];
		}
	}

	/** A defensive copy of the numeric components. */
	public int[] getVersionComponents() {
		return components.clone();
	}

	@Override
	public Optional<String> getPrereleaseKey() {
		return Optional.ofNullable(prerelease);
	}

	@Override
	public Optional<String> getBuildKey() {
		return Optional.ofNullable(build);
	}

	@Override
	public String getFriendlyString() {
		return friendlyName;
	}

	@Override
	public boolean hasWildcard() {
		for (int component : components) {
			if (component == COMPONENT_WILDCARD) {
				return true;
			}
		}

		return false;
	}

	/** Whether every component position of both versions is equal, including trailing zeros. */
	public boolean equalsComponentsExactly(SemanticVersionImpl other) {
		for (int i = 0; i < Math.max(getVersionComponentCount(), other.getVersionComponentCount()); i++) {
			if (getVersionComponent(i) != other.getVersionComponent(i)) {
				return false;
			}
		}

		return true;
	}

	@Override
	public int compareTo(Version other) {
		if (!(other instanceof SemanticVersion)) {
			return getFriendlyString().compareTo(other.getFriendlyString());
		}

		SemanticVersion o = (SemanticVersion) other;

		for (int i = 0; i < Math.max(getVersionComponentCount(), o.getVersionComponentCount()); i++) {
			int first = getVersionComponent(i);
			int second = o.getVersionComponent(i);

			if (first == COMPONENT_WILDCARD || second == COMPONENT_WILDCARD) {
				continue;
			}

			int compare = Integer.compare(first, second);
			if (compare != 0) return compare;
		}

		Optional<String> prereleaseA = getPrereleaseKey();
		Optional<String> prereleaseB = o.getPrereleaseKey();

		if (!prereleaseA.isPresent() && !prereleaseB.isPresent()) {
			return 0;
		}

		if (prereleaseA.isPresent() && prereleaseB.isPresent()) {
			StringTokenizer prereleaseATokenizer = new StringTokenizer(prereleaseA.get(), ".");
			StringTokenizer prereleaseBTokenizer = new StringTokenizer(prereleaseB.get(), ".");

			while (prereleaseATokenizer.hasMoreElements()) {
				if (!prereleaseBTokenizer.hasMoreElements()) {
					return 1;
				}

				String partA = prereleaseATokenizer.nextToken();
				String partB = prereleaseBTokenizer.nextToken();

				if (UNSIGNED_INTEGER.matcher(partA).matches()) {
					if (UNSIGNED_INTEGER.matcher(partB).matches()) {
						// compare lengths first, then lexicographically, to keep the comparison
						// stable for values beyond int range
						int compare = Integer.compare(partA.length(), partB.length());
						if (compare != 0) return compare;
					} else {
						return -1;
					}
				} else if (UNSIGNED_INTEGER.matcher(partB).matches()) {
					return 1;
				}

				int compare = partA.compareTo(partB);
				if (compare != 0) return compare;
			}

			return prereleaseBTokenizer.hasMoreElements() ? -1 : 0;
		} else if (prereleaseA.isPresent()) {
			return o.hasWildcard() ? 0 : -1;
		} else { // prereleaseB.isPresent()
			return hasWildcard() ? 0 : 1;
		}
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof SemanticVersionImpl)) return false;

		SemanticVersionImpl other = (SemanticVersionImpl) o;

		if (!equalsComponentsExactly(other)) return false;

		return Objects.equals(prerelease, other.prerelease) && Objects.equals(build, other.build);
	}

	@Override
	public int hashCode() {
		return Arrays.hashCode(components) * 73
				+ (prerelease != null ? prerelease.hashCode() * 11 : 0)
				+ (build != null ? build.hashCode() : 0);
	}

	@Override
	public String toString() {
		return getFriendlyString();
	}
}
