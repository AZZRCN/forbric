package net.fabricmc.loader.impl.metadata;

import dev.forbric.core.Side;
import dev.forbric.descriptor.DescriptorLoader;
import dev.forbric.descriptor.Dependency;
import dev.forbric.descriptor.UnifiedModDescriptor;
import dev.forbric.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModEnvironment;

/**
 * Parses a mod's {@code fabric.mod.json} into the pieces {@link ModMetadataImpl} needs.
 *
 * <p>Two parsers are used on purpose:
 * <ul>
 *   <li>{@link dev.forbric.descriptor.FabricModJsonParser} (reached through
 *       {@link DescriptorLoader#parseText}) is the project's existing, tolerant
 *       {@code fabric.mod.json} parser. It is consulted first so that a descriptor this
 *       project already accepts is never rejected by a second, divergent implementation.</li>
 *   <li>{@link dev.forbric.json.Json} is then used for the fields the unified descriptor
 *       deliberately does not carry — description, authors, contributors, contact, license,
 *       icons, custom values and {@code provides} — because the unified layer is a
 *       lifecycle-facing projection and dropping those fields there is intentional.</li>
 * </ul>
 *
 * <p>Failure policy: a mod whose metadata cannot be read at all throws
 * {@link IllegalStateException}. A field that is simply absent yields the empty value,
 * which is factually correct.
 */
public final class ModMetadataReader {

	private ModMetadataReader() {
	}

	/** Everything read from one {@code fabric.mod.json}. */
	public static final class Read {
		final String id;
		final String version;
		final String name;
		final String description;
		final String type;
		final List<String> provides;
		final ModEnvironment environment;
		final List<ModDependency> dependencies;
		final List<PersonImpl> authors;
		final List<PersonImpl> contributors;
		final ContactInformationImpl contact;
		final List<String> license;
		final String iconPath;
		final Map<String, String> iconPaths;
		final Map<String, CustomValue> customValues;

		/**
		 * {@code fabric.mod.json} {@code jars[].file} entries: the jar-in-jar bundle paths this
		 * mod declares. Fabric exposes these as nested child containers, so the mod shim needs
		 * them to answer {@code getContainedMods()} / {@code getContainingMod()}.
		 *
		 * <p>{@code entryId} is the optional {@code jars[].id} override Fabric allows.
		 */
		final List<NestedJar> nestedJars;

		Read(String id, String version, String name, String description, String type, List<String> provides,
				ModEnvironment environment, List<ModDependency> dependencies, List<PersonImpl> authors,
				List<PersonImpl> contributors, ContactInformationImpl contact, List<String> license,
				String iconPath, Map<String, String> iconPaths, Map<String, CustomValue> customValues,
				List<NestedJar> nestedJars) {
			this.id = id;
			this.version = version;
			this.name = name;
			this.description = description;
			this.type = type;
			this.provides = provides;
			this.environment = environment;
			this.dependencies = dependencies;
			this.authors = authors;
			this.contributors = contributors;
			this.contact = contact;
			this.license = license;
			this.iconPath = iconPath;
			this.iconPaths = iconPaths;
			this.customValues = customValues;
			this.nestedJars = nestedJars;
		}
	}

	/** One {@code jars[]} entry of {@code fabric.mod.json}. */
	public record NestedJar(String file, String entryId) {
	}

	/**
	 * Reads the metadata of a mod rooted at {@code root}, which may be a jar file or an
	 * exploded directory.
	 *
	 * @param root      mod jar or directory
	 * @param id        the id the runtime already discovered, used as a cross-check
	 * @param rawVersion the version the runtime already discovered
	 * @throws IllegalStateException if no readable {@code fabric.mod.json} is present
	 */
	public static Read read(Path root, String id, String rawVersion) {
		String text = readMetadataText(root);

		// Existing project parser first: it validates and reports problems; an ERROR there
		// means the file is not a usable fabric.mod.json.
		DescriptorLoader.Result parsed = DescriptorLoader.parseText(
				dev.forbric.core.MetadataFormat.FABRIC_MOD_JSON, text, root.toString());
		if (!parsed.ok()) {
			throw new IllegalStateException("Forbric Fabric shim could not read fabric.mod.json of mod '"
					+ id + "' at " + root + ": " + parsed.errors());
		}

		Optional<UnifiedModDescriptor> unified = parsed.descriptor();
		Json.Value.Obj json = asObject(text, id, root);

		String finalId = unified.map(UnifiedModDescriptor::modId).filter(s -> !s.isEmpty()).orElse(id);
		String finalVersion = unified.map(UnifiedModDescriptor::version).filter(s -> !s.isEmpty()).orElse(rawVersion);
		String finalName = unified.map(UnifiedModDescriptor::displayName).filter(s -> !s.isEmpty()).orElse(finalId);

		ModEnvironment environment = environmentOf(unified.map(UnifiedModDescriptor::environment).orElse(null));

		List<ModDependency> dependencies = new ArrayList<>();
		if (unified.isPresent()) {
			for (Dependency dependency : unified.get().dependencies()) {
				ModDependency.Kind kind = kindOf(dependency);
				if (kind != null) {
					dependencies.add(new ModDependencyImpl(kind, dependency.modId(), dependency.versionRange()));
				}
			}
		}

		ContactInformationImpl contact = new ContactInformationImpl(stringMap(json, "contact"));
		List<PersonImpl> authors = personList(json, "authors");
		List<PersonImpl> contributors = personList(json, "contributors");

		return new Read(
				finalId,
				finalVersion,
				finalName,
				json.string("description", ""),
				// Fabric Loader reports "fabric" for every mod read from fabric.mod.json;
				// "builtin" is reserved for loader-synthesised containers.
				"fabric",
				stringList(json, "provides"),
				environment,
				List.copyOf(dependencies),
				authors,
				contributors,
				contact,
				readLicense(json),
				readIconPath(json),
				stringMap(json, "icon"),
				readCustomValues(json),
				readNestedJars(json));
	}

	// ---------------------------------------------------------------- metadata file

	private static String readMetadataText(Path root) {
		Path direct = root.resolve("fabric.mod.json");
		if (Files.isRegularFile(direct)) {
			try {
				return Files.readString(direct, StandardCharsets.UTF_8);
			} catch (IOException e) {
				throw new IllegalStateException("Forbric Fabric shim could not read " + direct, e);
			}
		}

		Path nested = root.resolve("META-INF").resolve("fabric.mod.json");
		if (Files.isRegularFile(nested)) {
			try {
				return Files.readString(nested, StandardCharsets.UTF_8);
			} catch (IOException e) {
				throw new IllegalStateException("Forbric Fabric shim could not read " + nested, e);
			}
		}

		if (Files.isRegularFile(root)) {
			// A jar: read the entry without mounting a FileSystem, so behaviour does not
			// depend on whether a ZipFileSystem provider is available.
			try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(root.toFile())) {
				java.util.zip.ZipEntry entry = zip.getEntry("fabric.mod.json");
				if (entry == null) {
					entry = zip.getEntry("META-INF/fabric.mod.json");
				}
				if (entry != null) {
					try (InputStream in = zip.getInputStream(entry)) {
						return new String(in.readAllBytes(), StandardCharsets.UTF_8);
					}
				}
			} catch (IOException e) {
				throw new IllegalStateException("Forbric Fabric shim could not open mod jar " + root, e);
			}
		}

		throw new IllegalStateException("Forbric Fabric shim found no fabric.mod.json for mod at " + root);
	}

	private static Json.Value.Obj asObject(String text, String id, Path root) {
		Json.Value value;
		try {
			value = Json.parse(text);
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException("Forbric Fabric shim could not parse fabric.mod.json of mod '"
					+ id + "' at " + root + ": " + e.getMessage(), e);
		}
		if (!(value instanceof Json.Value.Obj obj)) {
			throw new IllegalStateException("Forbric Fabric shim found a non-object root in fabric.mod.json of mod '"
					+ id + "' at " + root);
		}
		return obj;
	}

	// ---------------------------------------------------------------- field helpers

	private static ModEnvironment environmentOf(Side side) {
		if (side == null) return ModEnvironment.UNIVERSAL;

		return switch (side) {
			case CLIENT -> ModEnvironment.CLIENT;
			case DEDICATED_SERVER -> ModEnvironment.SERVER;
			// COMMON/ANY is an explicit "*", INTEGRATED_SERVER is the client's own server, and
			// UNKNOWN means the metadata did not state an environment at all — Fabric defaults
			// all of those to universal rather than claiming a side the mod never declared.
			case COMMON, ANY, INTEGRATED_SERVER, UNKNOWN -> ModEnvironment.UNIVERSAL;
		};
	}

	private static ModDependency.Kind kindOf(Dependency dependency) {
		// The unified descriptor deliberately keeps the original container key precisely so
		// that recommends/suggests/conflicts/breaks survive the reduction to DependencyKind.
		ModDependency.Kind kind = ModDependency.Kind.parse(dependency.declaredAs());
		if (kind != null) {
			return kind;
		}

		return switch (dependency.kind()) {
			case REQUIRED -> ModDependency.Kind.DEPENDS;
			case OPTIONAL -> null;
			case INCOMPATIBLE -> ModDependency.Kind.CONFLICTS;
			// FML-only concepts with no Fabric dependency container.
			case DISCOURAGED, UNKNOWN -> null;
		};
	}

	private static List<String> stringList(Json.Value.Obj json, String key) {
		Json.Value value = json.get(key);
		List<String> out = new ArrayList<>();

		if (value instanceof Json.Value.Arr arr) {
			for (Json.Value element : arr.elements()) {
				if (element instanceof Json.Value.Str s) out.add(s.value());
			}
		} else if (value instanceof Json.Value.Str s) {
			out.add(s.value());
		}

		return List.copyOf(out);
	}

	private static Map<String, String> stringMap(Json.Value.Obj json, String key) {
		Json.Value value = json.get(key);
		Map<String, String> out = new LinkedHashMap<>();

		if (value instanceof Json.Value.Obj obj) {
			for (Map.Entry<String, Json.Value> entry : obj.members().entrySet()) {
				if (entry.getValue() instanceof Json.Value.Str s) {
					out.put(entry.getKey(), s.value());
				}
			}
		}

		return Map.copyOf(out);
	}

	/**
	 * Reads a {@code Person} list. Fabric accepts a bare string, {@code "Name <email>"} and
	 * the object form {@code {name, contact}}; all three appear in real mods.
	 */
	private static List<PersonImpl> personList(Json.Value.Obj json, String key) {
		Json.Value value = json.get(key);
		List<PersonImpl> out = new ArrayList<>();

		if (value instanceof Json.Value.Arr arr) {
			for (Json.Value element : arr.elements()) {
				PersonImpl person = personOf(element);
				if (person != null) out.add(person);
			}
		} else {
			PersonImpl person = personOf(value);
			if (person != null) out.add(person);
		}

		return List.copyOf(out);
	}

	private static PersonImpl personOf(Json.Value value) {
		if (value instanceof Json.Value.Str s) {
			return PersonImpl.ofString(s.value());
		}

		if (value instanceof Json.Value.Obj obj) {
			String name = obj.string("name", "");
			if (name.isEmpty()) return null;
			return new PersonImpl(name, new ContactInformationImpl(stringMap(obj, "contact")));
		}

		return null;
	}

	private static List<String> readLicense(Json.Value.Obj json) {
		Json.Value value = json.get("license");
		List<String> out = new ArrayList<>();

		if (value instanceof Json.Value.Str s) {
			out.add(s.value());
		} else if (value instanceof Json.Value.Arr arr) {
			for (Json.Value element : arr.elements()) {
				if (element instanceof Json.Value.Str s) out.add(s.value());
			}
		}

		return List.copyOf(out);
	}

	/**
	 * Resolves the {@code icon} field to a path.
	 *
	 * <p>Real mods overwhelmingly use the bare string form — Sodium declares
	 * {@code "icon": "sodium-icon.png"} — while Fabric's schema also allows an object mapping
	 * pixel size to path. Rather than flattening the two into one map (which would lose the
	 * difference between "one image at any size" and "a declared pixel size"), the bare form is
	 * kept separately and resolved before any size lookup.
	 */
	private static String readIconPath(Json.Value.Obj json) {
		return json.get("icon") instanceof Json.Value.Str s ? s.value() : "";
	}


	// ---------------------------------------------------------------- custom values

	/**
	 * Reads the {@code jars} array.
	 *
	 * <p>Fabric's schema is {@code "jars": [{"file": "...", "id": "..."}]} where {@code id} is an
	 * optional override of the nested mod's own id. A bare string element also occurs in the wild
	 * and is accepted as the file path.
	 */
	private static List<NestedJar> readNestedJars(Json.Value.Obj json) {
		Json.Value value = json.get("jars");
		List<NestedJar> out = new ArrayList<>();

		if (!(value instanceof Json.Value.Arr arr)) {
			return List.of();
		}

		for (Json.Value element : arr.elements()) {
			if (element instanceof Json.Value.Str s) {
				if (!s.value().isEmpty()) out.add(new NestedJar(s.value(), null));
			} else if (element instanceof Json.Value.Obj obj) {
				String file = obj.string("file", "");
				if (file.isEmpty()) continue;
				String entryId = obj.string("id", "");
				out.add(new NestedJar(file, entryId.isEmpty() ? null : entryId));
			}
		}

		return List.copyOf(out);
	}

	private static Map<String, CustomValue> readCustomValues(Json.Value.Obj json) {
		Json.Value value = json.get("custom");
		Map<String, CustomValue> out = new LinkedHashMap<>();

		if (value instanceof Json.Value.Obj obj) {
			for (Map.Entry<String, Json.Value> entry : obj.members().entrySet()) {
				out.put(entry.getKey(), CustomValueImpl.of(entry.getValue()));
			}
		}

		return Map.copyOf(out);
	}
}
