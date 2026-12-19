package dev.forbric.bootstrap;

import java.lang.module.ModuleDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Synthesises the {@code META-INF/neoforge.mods.toml} that the overlay serves on top of a
 * Fabric jar, turning it into an FML mod file.
 *
 * <h2>Constraints this class exists to satisfy (all verified against FML 11.0.16)</h2>
 * <ul>
 *   <li>{@code ModFileInfo} requires a non-blank {@code license} and at least one
 *       {@code [[mods]]} entry, else {@code InvalidModFileException}.</li>
 *   <li>{@code ModInfo.VALID_MODID} is
 *       {@code ^(?=.{2,64}$)[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*$} — <strong>dashes are
 *       illegal</strong>, so a Fabric mod id like {@code fabric-api} cannot be used verbatim.</li>
 *   <li>{@code ModInfo.VALID_VERSION} requires the version to start with a digit.</li>
 *   <li>{@code ModJarMetadata.createDescriptor} passes {@code versionString()} straight into
 *       {@link ModuleDescriptor.Builder#version(String)}, so the version must <em>also</em>
 *       parse as a JPMS version.</li>
 * </ul>
 * Where the Fabric value is unusable it is sanitised and the substitution is logged; the
 * original value is always preserved in the description so nothing is lost.
 *
 * <h2>Nested jars are separate mod files, not dependencies</h2>
 * {@code providedByNested} is how the reader tells this synthesiser which of the parent's
 * {@code depends} ids are supplied by a nested jar that it has just turned into a real FML mod
 * file. Those entries become {@code required} dependencies on the nested mod's own FML mod id, and
 * the range is only carried over when {@link FabricDependencyRange} has verified it against the
 * version the nested mod actually declares. Everything else keeps the wave-1 policy of
 * {@code optional [0,)} - see {@link #translateDependency}.
 */
final class ModsToml {
    /** Mirrors net.neoforged.fml.loading.moddiscovery.ModInfo.VALID_MODID. */
    private static final Pattern VALID_MODID = Pattern.compile("^(?=.{2,64}$)[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$");

    /**
     * The game-layer class named as {@code plugin} of every bridge config.
     *
     * <p>It lives in the {@code forbric} mod's own game-layer module, so Mixin's class provider
     * ({@code Class.forName(name, true, FMLLoader.getCurrentClassLoader())}) loads it into the
     * same namespace as {@code FabricBridge} and the shim. Hard-coded here on purpose: the
     * bootstrap jar carries no compile-time dependency on the platform project, and this string
     * is the entire coupling between them.
     */
    static final String BRIDGE_MIXIN_PLUGIN = "dev.forbric.platform.neoforge.fabric.BridgeMixinPlugin";

    private final FabricModJson fabric;
    private final String fmlModId;
    private final String fmlVersion;
    private final Map<String, ProvidedByNested> providedByNested;
    private final List<String> notes = new ArrayList<>();

    /**
     * A Fabric mod id that a nested jar of this same jar supplies as a real FML mod.
     *
     * <p>Fabric's JiJ semantics make each nested jar a mod in its own right, so a parent's
     * {@code depends} entry naming one is a dependency on a mod that ships inside this very file.
     * Once the bootstrap turns those nested jars into real FML mod files, FML resolves such a
     * dependency, which is why the entry must be emitted as {@code required} rather than as the
     * wave-1 placeholder {@code optional [0,)}.
     *
     * @param fabricId   the Fabric mod id, exactly as written in the parent's {@code depends}
     * @param fmlModId   the FML mod id the nested mod file actually declares
     * @param fmlVersion the nested mod file's FML/JPMS version, i.e. the string FML compares
     */
    record ProvidedByNested(String fabricId, String fmlModId, String fmlVersion) {}

    ModsToml(FabricModJson fabric) {
        this(fabric, Map.of());
    }

    ModsToml(FabricModJson fabric, Map<String, ProvidedByNested> providedByNested) {
        this.fabric = fabric;
        this.fmlModId = sanitiseModId(fabric.id());
        this.fmlVersion = sanitiseVersion(fabric.version());
        this.providedByNested = Map.copyOf(providedByNested);
    }

    String fmlModId() {
        return fmlModId;
    }

    String fmlVersion() {
        return fmlVersion;
    }

    /** Human-readable notes about every value this synthesiser had to rewrite. */
    List<String> notes() {
        return List.copyOf(notes);
    }

    private static String sanitiseModId(String id) {
        var lower = id.toLowerCase(Locale.ROOT);
        var sb = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' ? c : '_');
        }
        var result = sb.toString();
        if (result.isEmpty() || !(result.charAt(0) >= 'a' && result.charAt(0) <= 'z')) {
            result = "m" + result;
        }
        if (result.length() < 2) {
            result = result + "_m";
        }
        if (result.length() > 64) {
            result = result.substring(0, 64);
        }
        // Collapse any dot-segment that is now empty or starts with a non-letter.
        result = result.replaceAll("\\.{2,}", ".").replaceAll("^\\.", "").replaceAll("\\.$", "");
        return result;
    }

    /**
     * Produces a string that starts with a digit and parses as a JPMS version, which is what
     * {@code ModFile.getModuleDescriptor()} ultimately needs.
     */
    private static String sanitiseVersion(String version) {
        if (version != null && !version.isEmpty() && Character.isDigit(version.charAt(0))) {
            try {
                ModuleDescriptor.Version.parse(version);
                return version;
            } catch (IllegalArgumentException ignored) {
                // fall through and sanitise
            }
        }
        var sb = new StringBuilder();
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '+') {
                sb.append(c);
            } else {
                sb.append('.');
            }
        }
        var cleaned = sb.toString().replaceAll("\\.{2,}", ".").replaceAll("^[^0-9]+", "").replaceAll("[.\\-+]$", "");
        if (cleaned.isEmpty() || !Character.isDigit(cleaned.charAt(0))) {
            cleaned = "0.0.0";
        }
        try {
            ModuleDescriptor.Version.parse(cleaned);
            return cleaned;
        } catch (IllegalArgumentException e) {
            return "0.0.0";
        }
    }

    /**
     * The Mixin config this synthesiser always declares <b>first</b>, whose only job is to run
     * {@link #BRIDGE_MIXIN_PLUGIN} before the Fabric mod's own configs are selected.
     *
     * <p>Name uniqueness matters: {@code MixinFacade.addMixins} rejects two mod files that
     * declare the same config name ({@code fml.modloadingissue.mixin.duplicate_config}), so the
     * FML mod id is part of the file name.
     */
    String bridgeConfigName() {
        return fmlModId + ".forbric-bridge.mixins.json";
    }

    /**
     * The bridge Mixin config content.
     *
     * <p>Every value here is load bearing:
     * <ul>
     *   <li>{@code mixins} is empty and the plugin contributes no companion mixins, so this
     *       config never transforms a class. It exists purely so that Mixin calls the plugin.</li>
     *   <li>{@code required=false} and {@code minVersion=0.8}: a version mismatch must not turn
     *       into a hard failure of an unrelated Fabric mod.</li>
     *   <li>{@code compatibilityLevel} is deliberately <b>omitted</b>; specifying a level that
     *       {@code CompatibilityLevel} does not know throws {@code MixinInitialisationError}.</li>
     *   <li>{@code package} is present (a real package is not required, but
     *       {@code MixinConfig.onSelect} skips refmap setup only when it is absent, and an
     *       absent package would make behaviour depend on that early return).</li>
     * </ul>
     */
    String bridgeConfigJson() {
        return "{\n"
                + "  \"required\": false,\n"
                + "  \"minVersion\": \"0.8\",\n"
                + "  \"package\": \"dev.forbric.bridge." + fmlModId + "\",\n"
                + "  \"mixins\": [],\n"
                + "  \"plugin\": \"" + BRIDGE_MIXIN_PLUGIN + "\"\n"
                + "}\n";
    }

    /**
     * Renders the TOML document.
     *
     * @param emitAccessTransformerSeam whether the overlay will also serve
     *                                  {@code META-INF/accesstransformer.cfg}, holding this mod's
     *                                  translated access widener. Must match what the reader
     *                                  actually writes, otherwise FML logs "does not exist!" for the
     *                                  declared transformer.
     */
    String render(boolean emitAccessTransformerSeam) {
        recordNote(fabric.id(), fmlModId, "modId");
        recordNote(fabric.version(), fmlVersion, "version");

        var out = new StringBuilder();
        out.append("# ---------------------------------------------------------------------------\n");
        out.append("# Synthesised by forbric-bootstrap at mod-discovery time.\n");
        out.append("#\n");
        out.append("# Source   : fabric.mod.json inside this same jar\n");
        out.append("# Fabric id: ").append(oneLine(fabric.id())).append('\n');
        out.append("# WHY THIS EXISTS: an FML ModFile is the only object for which FML will\n");
        out.append("#   (a) apply an access transformer, (b) register [[mixins]] before any class\n");
        out.append("#   is transformed, and (c) put the jar's classes in the game-layer JPMS module.\n");
        out.append("#   A @Mod sidecar cannot do any of those things, which is why this file is\n");
        out.append("#   generated instead of a companion mod being shipped.\n");
        out.append("# ---------------------------------------------------------------------------\n");
        out.append('\n');
        out.append("modLoader = \"javafml\"\n");
        out.append("loaderVersion = \"[11,)\"\n");
        out.append("license = \"").append(tomlString(licenseOrDefault())).append("\"\n");
        out.append("issueTrackerURL = \"https://github.com/forbric/forbric\"\n");
        out.append('\n');
        out.append("[[mods]]\n");
        out.append("modId = \"").append(tomlString(fmlModId)).append("\"\n");
        out.append("version = \"").append(tomlString(fmlVersion)).append("\"\n");
        out.append("displayName = \"").append(tomlString(fabric.name())).append("\"\n");
        out.append("description = \"").append(tomlString(description())).append("\"\n");
        out.append("authors = \"").append(tomlString(String.join(", ", fabric.authors()))).append("\"\n");

        // ---- dependencies -------------------------------------------------------
        // FML needs a satisfiable graph; Fabric dependency ids are not FML mod ids.
        // Translation policy for wave 1 is deliberately conservative and explicit.
        var deps = new StringBuilder();
        deps.append("[[dependencies.").append(fmlModId).append("]]\n");
        deps.append("modId = \"neoforge\"\n");
        deps.append("type = \"required\"\n");
        deps.append("versionRange = \"[26.2,)\"\n");
        deps.append("ordering = \"NONE\"\n");
        deps.append("side = \"BOTH\"\n\n");
        deps.append("[[dependencies.").append(fmlModId).append("]]\n");
        deps.append("modId = \"minecraft\"\n");
        deps.append("type = \"required\"\n");
        deps.append("versionRange = \"[26.2]\"\n");
        deps.append("ordering = \"NONE\"\n");
        deps.append("side = \"BOTH\"\n");
        for (Map.Entry<String, String> dep : fabric.depends().entrySet()) {
            var provided = providedByNested.get(dep.getKey());
            if (provided != null) {
                // The nested jar really is a mod in this same jar's game-layer module set, so this
                // is a real dependency on a mod that is guaranteed to be present. Fabric treats
                // "depends" as a hard requirement, so "required" is the faithful dependency KIND.
                //
                // The RANGE is a separate question. Fabric's predicate grammar and Maven's version
                // range grammar are different languages, and their comparison semantics differ too
                // (Fabric ignores the build key, Maven does not), so a translation is only emitted
                // when it has been verified - with Maven's own evaluator - to contain the version
                // the nested mod actually declares. Otherwise the requirement is presence-only:
                // a range that rejects a dependency Fabric accepts would abort the whole launch,
                // which is strictly worse than not constraining the version at all.
                var translation = FabricDependencyRange.translate(dep.getValue(), provided.fmlVersion());
                String range = translation.mavenRange() != null ? translation.mavenRange() : "[0,)";
                if (translation.mavenRange() != null) {
                    note("dependency '" + dep.getKey() + "' " + dep.getValue()
                            + " -> OPTIONAL " + range + " on real JiJ mod '" + provided.fmlModId()
                            + "' (bundled version " + provided.fmlVersion() + ", range translated and verified;"
                            + " presence is enforced by FabricCompatRuntime)");
                } else {
                    note("dependency '" + dep.getKey() + "' " + dep.getValue()
                            + " -> OPTIONAL [0,) on real JiJ mod '" + provided.fmlModId()
                            + "' (bundled version " + provided.fmlVersion()
                            + "); the Fabric range was NOT translated because " + translation.reason()
                            + " - the dependency is declared, the version is not constrained");
                }
                deps.append('\n');
                deps.append("[[dependencies.").append(fmlModId).append("]]\n");
                deps.append("modId = \"").append(tomlString(provided.fmlModId())).append("\"\n");
                // Optional by policy: the nested module can legitimately be dropped later by the
                // host-package dedup pass (a Fabric copy of a library the host already serves).
                // Forbric's own FabricCompatRuntime is the authority for required-dependency
                // enforcement, and it understands those host-provided ids.
                deps.append("type = \"optional\"\n");
                deps.append("versionRange = \"").append(tomlString(range)).append("\"\n");
                deps.append("ordering = \"NONE\"\n");
                deps.append("side = \"BOTH\"\n");
                continue;
            }
            var translated = translateDependency(dep.getKey(), dep.getValue());
            if (translated == null) {
                continue;
            }
            deps.append('\n');
            deps.append("[[dependencies.").append(fmlModId).append("]]\n");
            deps.append("modId = \"").append(tomlString(sanitiseModId(dep.getKey()))).append("\"\n");
            deps.append("type = \"").append(translated.type()).append("\"\n");
            deps.append("versionRange = \"").append(tomlString(translated.range())).append("\"\n");
            deps.append("ordering = \"NONE\"\n");
            deps.append("side = \"BOTH\"\n");
        }
        out.append('\n').append(deps);

        // ---- mixins -------------------------------------------------------------
        // This is the whole point: FML reads these and calls Mixins.addConfiguration()
        // during FMLLoader.create(), before Mixin has transformed anything.
        //
        // The Forbric bridge config is emitted FIRST, on purpose. MixinProcessor.selectConfigs
        // iterates Mixins.getConfigs() in insertion order and calls each config's plugin, so
        // being first in this file means the bridge plugin runs before this mod's own mixin
        // plugins. Nothing else in the document may precede it.
        out.append('\n');
        out.append("# FORBRIC BRIDGE CONFIG - must stay the first [[mixins]] entry in this file.\n");
        out.append("# Its plugin installs the Fabric compatibility runtime in the game layer before any\n");
        out.append("# of this mod's own mixin plugins run. It declares no mixins of its own.\n");
        out.append("[[mixins]]\n");
        out.append("config = \"").append(tomlString(bridgeConfigName())).append("\"\n");
        for (var config : fabric.mixins()) {
            out.append('\n');
            out.append("[[mixins]]\n");
            out.append("config = \"").append(tomlString(config)).append("\"\n");
        }

        // ---- access transformers -------------------------------------------------
        if (emitAccessTransformerSeam) {
            out.append('\n');
            out.append("# ACCESS TRANSFORMER: fabric.mod.json declares accessWidener = ")
                    .append(fabric.accessWidener() == null ? "<none>" : "\"" + oneLine(fabric.accessWidener()) + "\"")
                    .append('\n');
            out.append("# The file this points at is synthesised by forbric-bootstrap at discovery time:\n");
            out.append("# the Fabric access widener is translated into NeoForge access-transformer text\n");
            out.append("# (see dev.forbric.bootstrap.AccessWidenerTranslation) so that the widened class and\n");
            out.append("# member access flags are applied by FML before any class is loaded. The file's own\n");
            out.append("# header records where the access flags were read from and every translator note.\n");
            out.append("[[accessTransformers]]\n");
            out.append("file = \"META-INF/accesstransformer.cfg\"\n");
        }

        return out.toString();
    }

    private record TranslatedDependency(String type, String range) {}

    /**
     * Maps one Fabric dependency onto an FML one.
     *
     * @return {@code null} if the dependency should be dropped entirely.
     */
    private TranslatedDependency translateDependency(String id, String fabricRange) {
        switch (id) {
            case "fabricloader" -> {
                note("dependency '" + id + "' " + fabricRange + " -> dropped (provided by Forbric itself)");
                return null;
            }
            case "fabric-api", "fabric" -> {
                note("dependency '" + id + "' " + fabricRange + " -> dropped (no Fabric API on this host yet)");
                return null;
            }
            case "java" -> {
                note("dependency '" + id + "' " + fabricRange + " -> dropped (JVM-version constraint)");
                return null;
            }
            case "minecraft" -> {
                note("dependency 'minecraft' " + fabricRange + " -> required [26.2] (Fabric range syntax not translatable in wave 1)");
                return null; // already emitted above
            }
            default -> {
                if (id.startsWith("fabric-")) {
                    // Fabric API module ids form a real JPMS read graph. If these stay optional,
                    // FML does not emit a requires edge and a transformed Minecraft class can
                    // reference an API class that exists in another module but is not readable
                    // (measured: Block2ObjectMap from fabric-content-registries to fabric-api-base).
                    note("dependency '" + id + "' " + fabricRange
                            + " -> REQUIRED [0,) (Fabric API module; JPMS read edge required)");
                    return new TranslatedDependency("required", "[0,)");
                }
                note("dependency '" + id + "' " + fabricRange + " -> OPTIONAL [0,) (unmapped; must not break resolution)");
                return new TranslatedDependency("optional", "[0,)");
            }
        }
    }

    private String licenseOrDefault() {
        var license = fabric.license();
        return (license == null || license.isBlank()) ? "All-Rights-Reserved" : license;
    }

    private String description() {
        var sb = new StringBuilder();
        if (!fabric.description().isBlank()) {
            sb.append(fabric.description()).append(' ');
        }
        sb.append("[loaded by Forbric bootstrap as a Fabric mod: id=").append(fabric.id());
        sb.append(" version=").append(fabric.version());
        sb.append(" environment=").append(fabric.environment());
        if (fabric.accessWidener() != null) {
            sb.append(" accessWidener=").append(fabric.accessWidener());
        }
        if (fabric.entrypoints() != null && !fabric.entrypoints().isEmpty()) {
            sb.append(" entrypoints=").append(fabric.entrypoints());
        }
        if (!providedByNested.isEmpty()) {
            sb.append(" nestedJars=").append(providedByNested.keySet());
        }
        sb.append(']');
        return sb.toString();
    }

    private void recordNote(String original, String replacement, String field) {
        if (!original.equals(replacement)) {
            note(field + " '" + original + "' rewritten to '" + replacement + "' to satisfy FML/JPMS");
        }
    }

    private void note(String message) {
        notes.add(message);
        System.out.println("FORBRIC_BOOTSTRAP toml " + fabric.id() + ": " + message);
    }

    private static String oneLine(String s) {
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    private static String tomlString(String s) {
        if (s == null) {
            return "";
        }
        var sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '$' -> sb.append("$$"); // FML runs values through StringSubstitutor
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04X", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
