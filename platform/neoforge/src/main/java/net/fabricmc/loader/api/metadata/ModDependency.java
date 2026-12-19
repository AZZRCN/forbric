package net.fabricmc.loader.api.metadata;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

/**
 * A declared relationship to another mod.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.ModDependency}.
 */
public interface ModDependency {
	/**
	 * The kind of dependency.
	 */
	Kind getKind();

	/**
	 * The id of the mod being depended on.
	 */
	String getModId();

	/**
	 * Whether {@code version} fulfils this dependency's version requirement.
	 */
	boolean matches(Version version);

	/**
	 * The version requirements of this dependency.
	 */
	Collection<VersionPredicate> getVersionRequirements();

	/**
	 * The version intervals covered by this dependency's requirements.
	 *
	 * <p>There may be several because the allowed range need not be consecutive.
	 */
	List<VersionInterval> getVersionIntervals();

	/**
	 * The kinds of dependency, keyed to the {@code fabric.mod.json} containers.
	 */
	enum Kind {
		DEPENDS("depends", true, false),
		RECOMMENDS("recommends", true, true),
		SUGGESTS("suggests", true, true),
		CONFLICTS("conflicts", false, true),
		BREAKS("breaks", false, false);

		private static final Map<String, Kind> MAP = createMap();

		private final String key;
		private final boolean positive;
		private final boolean soft;

		Kind(String key, boolean positive, boolean soft) {
			this.key = key;
			this.positive = positive;
			this.soft = soft;
		}

		/**
		 * The key used by {@code fabric.mod.json} and dependency overrides.
		 */
		public String getKey() {
			return key;
		}

		/**
		 * Whether the dependency is positive (encouraging inclusion) rather than negative.
		 */
		public boolean isPositive() {
			return positive;
		}

		/**
		 * Whether the dependency is soft, allowing the mod to still load if it is unmet.
		 */
		public boolean isSoft() {
			return soft;
		}

		/**
		 * Parses a kind from its {@link #getKey() key}.
		 */
		public static Kind parse(String key) {
			return MAP.get(key);
		}

		private static Map<String, Kind> createMap() {
			Kind[] values = values();
			Map<String, Kind> ret = new HashMap<>(values.length);

			for (Kind kind : values) {
				ret.put(kind.key, kind);
			}

			return ret;
		}
	}
}
