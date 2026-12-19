package net.fabricmc.loader.impl.util.version;

import net.fabricmc.loader.api.Version;

/**
 * A plain string version, used as the fallback when a version is not semantic-version
 * compatible. Behaviourally ported from Fabric Loader's implementation of the same name.
 */
public class StringVersion implements Version {

	private final String version;

	public StringVersion(String version) {
		this.version = version;
	}

	@Override
	public String getFriendlyString() {
		return version;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj) return true;
		if (!(obj instanceof StringVersion)) return false;

		return version.equals(((StringVersion) obj).version);
	}

	@Override
	public int hashCode() {
		return version.hashCode();
	}

	@Override
	public int compareTo(Version o) {
		return getFriendlyString().compareTo(o.getFriendlyString());
	}

	@Override
	public String toString() {
		return version;
	}
}
