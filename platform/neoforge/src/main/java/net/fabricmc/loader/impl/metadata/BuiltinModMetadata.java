package net.fabricmc.loader.impl.metadata;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModEnvironment;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.Person;
import net.fabricmc.loader.impl.util.version.VersionParser;

/**
 * Metadata for the two synthetic mod ids Fabric Loader always reports: {@code minecraft} and
 * {@code fabricloader}.
 *
 * <p>These are not decoration. Sodium consults
 * {@code FabricLoader.isModLoaded("fabricloader")} while selecting its mixin set, and mods
 * routinely gate behaviour on {@code isModLoaded("minecraft")}. Real Fabric Loader does report
 * both ids, backed by builtin metadata; this class provides the equivalent without inventing
 * fields the bridge does not carry.
 *
 * <p>Only the fields the runtime can actually answer are populated. Everything else returns the
 * honest empty value, and there is no {@code fabric.mod.json} to read for these ids.
 */
public final class BuiltinModMetadata implements ModMetadata {

	private final String id;
	private final String name;
	private final Version version;

	public BuiltinModMetadata(String id, String name, String versionString) {
		this.id = id;
		this.name = name;

		if (versionString == null || versionString.trim().isEmpty()) {
			throw new IllegalStateException("Forbric Fabric shim cannot report builtin mod '" + id
					+ "' without a version; the runtime bridge did not supply one");
		}

		try {
			this.version = VersionParser.parse(versionString.trim(), false);
		} catch (net.fabricmc.loader.api.VersionParsingException e) {
			throw new IllegalStateException("Forbric Fabric shim could not parse the version \"" + versionString
					+ "\" of builtin mod '" + id + "'", e);
		}
	}

	@Override
	public String getType() {
		// Fabric's own type string for these synthetic containers.
		return "builtin";
	}

	@Override
	public String getId() {
		return id;
	}

	@Override
	public Collection<String> getProvides() {
		return List.of();
	}

	@Override
	public Version getVersion() {
		return version;
	}

	@Override
	public ModEnvironment getEnvironment() {
		return ModEnvironment.UNIVERSAL;
	}

	@Override
	public Collection<ModDependency> getDependencies() {
		return List.of();
	}

	@Override
	public String getName() {
		return name;
	}

	@Override
	public String getDescription() {
		return "";
	}

	@Override
	public Collection<Person> getAuthors() {
		return List.of();
	}

	@Override
	public Collection<Person> getContributors() {
		return List.of();
	}

	@Override
	public ContactInformation getContact() {
		return ContactInformation.EMPTY;
	}

	@Override
	public Collection<String> getLicense() {
		return List.of();
	}

	@Override
	public Optional<String> getIconPath(int size) {
		return Optional.empty();
	}

	@Override
	public boolean containsCustomValue(String key) {
		return false;
	}

	@Override
	public CustomValue getCustomValue(String key) {
		return null;
	}

	@Override
	public Map<String, CustomValue> getCustomValues() {
		return Map.of();
	}

	@Override
	@Deprecated
	public boolean containsCustomElement(String key) {
		throw new UnsupportedOperationException(
				"net.fabricmc.loader.api.metadata.ModMetadata.containsCustomElement(String) is not implemented by "
						+ "Forbric's Fabric compatibility layer; use containsCustomValue(String) instead");
	}

	@Override
	public String toString() {
		return "BuiltinModMetadata{" + id + " " + version.getFriendlyString() + "}";
	}
}
