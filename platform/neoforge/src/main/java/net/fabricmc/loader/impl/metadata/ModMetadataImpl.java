package net.fabricmc.loader.impl.metadata;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModEnvironment;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.Person;
import net.fabricmc.loader.impl.util.version.VersionParser;

/**
 * {@link ModMetadata} view over one {@link net.fabricmc.loader.impl.FabricModHandle}-backed mod.
 *
 * <h2>Honesty policy for this class</h2>
 *
 * Every getter here returns a value that comes either from the runtime's discovery of the mod
 * ({@link net.fabricmc.loader.impl.FabricModHandle}) or from the mod's own
 * {@code fabric.mod.json}, parsed by {@link ModMetadataReader}. Nothing is synthesised or
 * defaulted to a plausible-looking value:
 *
 * <ul>
 *   <li>Absent optional metadata returns the empty value ({@code ""}, empty collection,
 *       {@code Optional.empty()}, {@code Universal}}) — that is the factually correct answer.</li>
 *   <li>{@link #getIconPath(int)} returns {@link Optional#empty()} when the mod declares no
 *       {@code icon}, and otherwise performs the real Fabric selection over whatever sizes were
 *       declared, rather than inventing a path.</li>
 *   <li>A {@code fabric.mod.json} that cannot be parsed at all throws
 *       {@link IllegalStateException} from the reader, which is a loud failure naming the mod.</li>
 * </ul>
 */
public class ModMetadataImpl implements ModMetadata {

	private final ModMetadataReader.Read data;
	private final Version version;

	public ModMetadataImpl(ModMetadataReader.Read data) {
		this.data = data;

		String raw = data.version == null ? "" : data.version.trim();

		if (raw.isEmpty()) {
			throw new IllegalStateException("Forbric Fabric shim saw mod '" + data.id
					+ "' without a version; Fabric requires a version in fabric.mod.json");
		}

		try {
			this.version = VersionParser.parse(raw, false);
		} catch (VersionParsingException e) {
			// VersionParser only rejects null/empty, so this is unreachable in practice; failing
			// loudly beats substituting a fabricated version.
			throw new IllegalStateException("Forbric Fabric shim could not parse the version \"" + raw
					+ "\" of mod '" + data.id + "'", e);
		}
	}

	@Override
	public String getType() {
		return data.type;
	}

	@Override
	public String getId() {
		return data.id;
	}

	@Override
	public Collection<String> getProvides() {
		return data.provides;
	}

	@Override
	public Version getVersion() {
		return version;
	}

	@Override
	public ModEnvironment getEnvironment() {
		return data.environment;
	}

	@Override
	public Collection<ModDependency> getDependencies() {
		return data.dependencies;
	}

	@Override
	public String getName() {
		return data.name;
	}

	@Override
	public String getDescription() {
		return data.description;
	}

	@Override
	public Collection<Person> getAuthors() {
		return List.copyOf(data.authors);
	}

	@Override
	public Collection<Person> getContributors() {
		return List.copyOf(data.contributors);
	}

	@Override
	public ContactInformation getContact() {
		return data.contact;
	}

	@Override
	public Collection<String> getLicense() {
		return data.license;
	}

	/**
	 * Resolves the mod icon.
	 *
	 * <p>Fabric's real selection order is: the literal {@code "icon"} key if declared, then the
	 * smallest declared size that is at least the requested size, then the largest declared size,
	 * and finally {@code null}. This reproduces that order. The bare-string form that nearly every
	 * real mod uses (Sodium's {@code "icon": "sodium-icon.png"}) is handled first, exactly as
	 * Fabric's {@code "icon"} key lookup would.
	 */
	@Override
	public Optional<String> getIconPath(int size) {
		if (!data.iconPath.isEmpty()) {
			return Optional.of(data.iconPath);
		}

		if (data.iconPaths.isEmpty()) {
			return Optional.empty();
		}

		String bestKey = null;
		int bestSize = -1;

		for (Map.Entry<String, String> entry : data.iconPaths.entrySet()) {
			int declared;
			try {
				declared = Integer.parseInt(entry.getKey());
			} catch (NumberFormatException e) {
				// Fabric requires numeric icon sizes; a non-numeric key is not selectable.
				continue;
			}

			if (bestKey == null) {
				bestKey = entry.getKey();
				bestSize = declared;
				continue;
			}

			boolean bestCovers = bestSize >= size;
			boolean thisCovers = declared >= size;

			if (bestCovers == thisCovers) {
				if (bestCovers ? declared < bestSize : declared > bestSize) {
					bestKey = entry.getKey();
					bestSize = declared;
				}
			} else if (thisCovers) {
				bestKey = entry.getKey();
				bestSize = declared;
			}
		}

		return bestKey == null ? Optional.empty() : Optional.of(data.iconPaths.get(bestKey));
	}

	@Override
	public boolean containsCustomValue(String key) {
		return data.customValues.containsKey(key);
	}

	@Override
	public CustomValue getCustomValue(String key) {
		return data.customValues.get(key);
	}

	@Override
	public Map<String, CustomValue> getCustomValues() {
		return data.customValues;
	}

	/**
	 * The {@code jars} entries this mod's {@code fabric.mod.json} declares.
	 *
	 * <p>This is not part of {@link ModMetadata} — Fabric models nesting on
	 * {@code ModContainer} instead. It is exposed here so the container layer can answer
	 * {@code getContainedMods()} / {@code getContainingMod()} from the same single parse of
	 * {@code fabric.mod.json}, rather than reading that file a second time.
	 */
	public java.util.List<ModMetadataReader.NestedJar> nestedJars() {
		return data.nestedJars;
	}

	@Override
	@Deprecated
	public boolean containsCustomElement(String key) {
		// Honest answer to a different question: this deprecated method asks whether a GSON
		// element exists. This shim never materialises GSON types, so it cannot answer.
		// Returning false here would be an unverifiable guess presented as a fact.
		throw new UnsupportedOperationException(
				"net.fabricmc.loader.api.metadata.ModMetadata.containsCustomElement(String) is not implemented by "
						+ "Forbric's Fabric compatibility layer; use containsCustomValue(String) instead");
	}

	@Override
	public String toString() {
		return "ModMetadata{" + data.id + " " + data.version + "}";
	}
}
