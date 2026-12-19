package net.fabricmc.loader.api.metadata;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import net.fabricmc.loader.api.Version;

/**
 * The metadata of one mod.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.metadata.ModMetadata}.
 */
public interface ModMetadata {
	/**
	 * The type of the mod; {@code fabric} or {@code builtin} by default.
	 */
	String getType();

	/**
	 * The mod's id. Only lowercase letters, digits, {@code -} and {@code _} are legal.
	 */
	String getId();

	/**
	 * The mod ids this mod also provides.
	 */
	Collection<String> getProvides();

	/**
	 * The mod's version.
	 */
	Version getVersion();

	/**
	 * The mod's environment.
	 */
	ModEnvironment getEnvironment();

	/**
	 * All of the mod's dependencies.
	 */
	Collection<ModDependency> getDependencies();

	/**
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#DEPENDS}.
	 */
	@Deprecated
	default Collection<ModDependency> getDepends() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.DEPENDS).collect(Collectors.toList());
	}

	/**
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#RECOMMENDS}.
	 */
	@Deprecated
	default Collection<ModDependency> getRecommends() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.RECOMMENDS).collect(Collectors.toList());
	}

	/**
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#SUGGESTS}.
	 */
	@Deprecated
	default Collection<ModDependency> getSuggests() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.SUGGESTS).collect(Collectors.toList());
	}

	/**
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#CONFLICTS}.
	 */
	@Deprecated
	default Collection<ModDependency> getConflicts() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.CONFLICTS).collect(Collectors.toList());
	}

	/**
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#BREAKS}.
	 */
	@Deprecated
	default Collection<ModDependency> getBreaks() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.BREAKS).collect(Collectors.toList());
	}

	/**
	 * The mod's display name.
	 */
	String getName();

	/**
	 * The mod's description.
	 */
	String getDescription();

	/**
	 * The mod's authors.
	 */
	Collection<Person> getAuthors();

	/**
	 * The mod's contributors.
	 */
	Collection<Person> getContributors();

	/**
	 * The mod's contact information.
	 */
	ContactInformation getContact();

	/**
	 * The mod's licenses.
	 */
	Collection<String> getLicense();

	/**
	 * The path to an icon of at least {@code size} pixels, if any.
	 *
	 * @param size the preferred size
	 */
	Optional<String> getIconPath(int size);

	/**
	 * Whether {@code fabric.mod.json} declares a custom value under {@code key}.
	 */
	boolean containsCustomValue(String key);

	/**
	 * The custom value under {@code key}, or {@code null} if absent.
	 */
	CustomValue getCustomValue(String key);

	/**
	 * All custom values defined by this mod; the map is unmodifiable.
	 */
	Map<String, CustomValue> getCustomValues();

	/**
	 * @deprecated Use {@link #containsCustomValue} instead.
	 */
	@Deprecated
	boolean containsCustomElement(String key);
}
