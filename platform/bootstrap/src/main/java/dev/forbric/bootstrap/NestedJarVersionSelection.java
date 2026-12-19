package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import net.neoforged.neoforgespi.locating.IModFile;

/**
 * Chooses ONE prepared nested jar for a mod id when a jar bundles several variants of the same id
 * (typically one per Minecraft version), using the rule real Fabric Loader's resolver uses.
 *
 * <h2>The rule, quoted from the loader</h2>
 * A parent's {@code fabric.mod.json} {@code jars} array lists every nested jar it bundles; Fabric
 * makes a candidate out of each of them ({@code ModDiscoverer.ModScanTask.computeNestedMods} walks
 * {@code metadata.getJars()}, deduplicating only <b>byte-identical</b> entries by hash in
 * {@code jijDedupMap}). The candidates then compete in {@code ModSolver}:
 *
 * <ul>
 *   <li>each candidate is one boolean variable, and {@code ModSolver} adds
 *       {@code atMost(1, variants)} for every mod id ({@code Explanation.ErrorKind.UNIQUE_ID}) -
 *       therefore at most one variant of an id may be selected;</li>
 *   <li>every hard {@code depends} entry is a constraint. The {@code minecraft} builtin is
 *       preselected, and a candidate whose dependency no available mod matches is forced false:
 *       {@code Explanation.ErrorKind.HARD_DEP_NO_CANDIDATE} /
 *       {@code dependencyHelper.setFalse(mod, ...)}. In other words a candidate whose
 *       {@code depends.minecraft} does not admit the running game version is <b>ineligible</b>;
 *       the same is true for {@code fabricloader}, {@code java}, and any other mod the launch
 *       provides ({@code ModSolver.generateMainConstraints});</li>
 *   <li>when more than one variant stays eligible, the solver's objective prefers the candidate
 *       Fabric's priority order puts first: {@code ModPrioSorter.compare} sorts
 *       root-first, id ascending, <b>version descending</b>, nesting depth ascending, then by
 *       parent priority. Equal versions therefore fall through to the next tie-breaker.</li>
 * </ul>
 *
 * <p>So "which candidate wins" is <b>not</b> a version table and not the file name: it is the only
 * variant whose declared host dependencies admit the running host, and the highest declared version
 * if several do. The running host's {@code minecraft} version is the same thing Fabric compares
 * against: {@code MinecraftGameProvider.getBuiltinMods} creates the {@code minecraft} builtin with
 * {@code getNormalizedGameVersion()}, i.e. the {@code id} Fabric's {@code McVersionLookup} reads
 * from the game jar's {@code version.json} - the file {@link #minecraftVersionFromGameJar()} reads.
 *
 * <h2>Honest degradation</h2>
 * If any candidate's host-relevant predicate cannot be evaluated (unknown running version, a
 * malformed predicate), or if no candidate admits the host, the group is <b>refused</b>: no variant
 * is added as a module, every candidate and the reason is logged, and the caller counts them as
 * rejected. Claiming all of them - the previous behaviour - is exactly what loaded a 26.1 handler on
 * a 26.2 host and produced {@code NoSuchMethodError: GameRenderer.getGameRenderState()}; silently
 * claiming the first candidate is the same defect with a smaller log.
 */
final class NestedJarVersionSelection {

    /** The game version Forbric's runtime reports; used only when the game jar cannot be read. */
    static final String PROP_GAME_VERSION = "forbric.fabric.gameVersion";
    /** Mirrors {@code FabricCompatRuntime.DEFAULT_LOADER_VERSION}; that class is not visible here. */
    static final String PROP_LOADER_VERSION = "forbric.fabric.loaderVersion";
    private static final String DEFAULT_LOADER_VERSION = "0.19.5";

    private NestedJarVersionSelection() {}

    /** A fact set about the running host, keyed by Fabric mod id. */
    record HostVersions(String minecraft, String fabricLoader, String javaVersion,
            Map<String, String> providedMods) {

        /** @return the version this host provides for {@code id}, or {@code null} if it does not */
        String versionOf(String id) {
            if (id == null) {
                return null;
            }
            return switch (id) {
                case "minecraft" -> minecraft;
                case "fabricloader" -> fabricLoader;
                case "java" -> javaVersion;
                default -> providedMods.get(id);
            };
        }

        /**
         * A stable one-line description for the candidate log.
         *
         * <p>Only the platform ids are printed: they are the dimensions that actually distinguish
         * Minecraft-version variants, and a pack carries hundreds of top-level mods - dumping every
         * one of them made each selection line tens of kilobytes.
         */
        String describe() {
            return "{minecraft=" + (minecraft == null ? "<unknown>" : minecraft)
                    + ", fabricloader=" + fabricLoader
                    + ", java=" + javaVersion
                    + ", otherProvidedMods=" + providedMods.size() + "}";
        }
    }

    /** One prepared nested candidate, as the locator sees it. */
    record Candidate(IModFile modFile, String fabricId, String fabricVersion,
            Map<String, List<String>> depends, int maskedPaths, String label) {}

    /**
     * @param chosenIndex index into the candidate list, or {@code -1} when the group is refused
     * @param refused     true when the rule could not select exactly one candidate
     * @param lines       the evidence lines; the caller emits them with {@code Trace}
     */
    record Decision(int chosenIndex, boolean refused, List<String> lines) {}

    // ------------------------------------------------------------------
    // Host facts
    // ------------------------------------------------------------------

    /**
     * Reads the host facts the same way the runtime does: the game version from the game jar's own
     * {@code version.json} ({@code id}), the loader version from the platform property/default, the
     * Java feature version from the running JVM, and every top-level mod's declared id/version as a
     * host-provided mod.
     */
    static HostVersions detect(List<IModFile> topLevel) {
        Map<String, String> provided = new LinkedHashMap<>();
        for (IModFile mod : topLevel) {
            if (mod == null) {
                continue;
            }
            String id = null;
            String version = null;
            try {
                byte[] raw = mod.getContents().readFile("fabric.mod.json");
                if (raw != null) {
                    FabricModJson json = FabricModJson.parse(raw, String.valueOf(mod.getFilePath()));
                    id = json.id();
                    version = json.version();
                }
            } catch (Throwable ignored) {
                // A file we cannot read as Fabric metadata may still answer through its FML info.
            }
            if (id == null) {
                id = fmlModId(mod);
            }
            if (version == null) {
                version = fmlModVersion(mod);
            }
            if (id != null && version != null) {
                provided.putIfAbsent(id, version);
            }
        }

        String minecraft = minecraftVersionFromGameJar();
        String gameVersion = System.getProperty(PROP_GAME_VERSION);
        if (minecraft == null && gameVersion != null && !gameVersion.isBlank()) {
            minecraft = gameVersion;
        }
        String loader = System.getProperty(PROP_LOADER_VERSION);
        if (loader == null || loader.isBlank()) {
            loader = DEFAULT_LOADER_VERSION;
        }
        return new HostVersions(minecraft, loader, Integer.toString(Runtime.version().feature()),
                Map.copyOf(provided));
    }

    /** The {@code id} of the game jar's root {@code version.json}, or {@code null}. */
    private static String minecraftVersionFromGameJar() {
        try {
            GameClassSources.Source source = GameClassSources.resolve();
            if (source == null || source.path() == null) {
                return null;
            }
            byte[] bytes;
            Path path = source.path();
            if (Files.isDirectory(path)) {
                Path file = path.resolve("version.json");
                if (!Files.isRegularFile(file)) {
                    return null;
                }
                bytes = Files.readAllBytes(file);
            } else {
                try (ZipFile zip = new ZipFile(path.toFile())) {
                    var entry = zip.getEntry("version.json");
                    if (entry == null) {
                        return null;
                    }
                    try (var in = zip.getInputStream(entry)) {
                        bytes = in.readAllBytes();
                    }
                }
            }
            Object root = Json.parse(new String(bytes, StandardCharsets.UTF_8));
            var object = Json.asObject(root, "version.json root");
            String id = Json.optString(object, "id");
            return id == null || id.isBlank() ? null : id;
        } catch (Throwable t) {
            Trace.warn("jij-version-select: could not read the game jar's version.json (" + t + ")");
            return null;
        }
    }

    private static String fmlModId(IModFile mod) {
        try {
            var info = mod.getModFileInfo();
            if (info != null && info.getMods() != null && !info.getMods().isEmpty()) {
                return info.getMods().get(0).getModId();
            }
        } catch (Throwable ignored) {
            // Same policy as the locator: an unreadable id simply does not become a host fact.
        }
        return null;
    }

    private static String fmlModVersion(IModFile mod) {
        try {
            var info = mod.getModFileInfo();
            if (info != null && info.getMods() != null && !info.getMods().isEmpty()) {
                Object first = info.getMods().get(0);
                Object version = first.getClass().getMethod("getVersion").invoke(first);
                return version == null ? null : version.toString();
            }
        } catch (Throwable ignored) {
            // As above.
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Decision
    // ------------------------------------------------------------------

    /**
     * Applies the rule to one mod id's prepared candidates.
     *
     * <p>Only dependency ids the host can answer participate. A candidate's dependencies on ids the
     * host does not provide (typically another nested mod, or an absent library) are left to the
     * runtime's own dependency pass, exactly as before; they cannot distinguish Minecraft-version
     * variants because such a dependency would not differ between the variants a mod author ships.
     */
    static Decision decide(String id, List<Candidate> candidates, HostVersions host) {
        if (candidates.size() <= 1) {
            return new Decision(candidates.isEmpty() ? -1 : 0, false, List.of());
        }

        List<String> lines = new ArrayList<>();
        String hostText = host.describe();

        // A version-selection rule that cannot read the game version must not fall back to "keep the
        // first": that is the defect this class exists to remove. Refuse the group loudly instead.
        boolean hostVersionMissing = host.minecraft() == null;
        boolean anyMinecraftConstraint = false;
        for (Candidate candidate : candidates) {
            if (candidate.depends().containsKey("minecraft")) {
                anyMinecraftConstraint = true;
                break;
            }
        }

        List<Integer> eligible = new ArrayList<>();
        List<Integer> undecided = new ArrayList<>();
        List<Integer> ineligible = new ArrayList<>();
        Map<Integer, String> verdicts = new LinkedHashMap<>();

        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            List<String> failed = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            List<String> satisfied = new ArrayList<>();

            for (Map.Entry<String, List<String>> dependency : candidate.depends().entrySet()) {
                String hostVersion = host.versionOf(dependency.getKey());
                if (hostVersion == null) {
                    continue; // not a host fact; the runtime's dependency pass owns it
                }
                boolean matched = false;
                for (String predicate : dependency.getValue()) {
                    try {
                        if (FabricVersionPredicate.satisfies(predicate, hostVersion)) {
                            matched = true;
                            satisfied.add(dependency.getKey() + " " + describePredicates(dependency.getValue())
                                    + " admits " + hostVersion);
                            break;
                        }
                    } catch (IllegalArgumentException notParsable) {
                        unknown.add(dependency.getKey() + " " + describePredicates(dependency.getValue())
                                + " could not be evaluated against " + hostVersion + ": "
                                + notParsable.getMessage());
                    }
                }
                if (!matched && unknown.isEmpty()) {
                    failed.add(dependency.getKey() + " " + describePredicates(dependency.getValue())
                            + " does not admit host " + hostVersion);
                }
            }

            String verdict;
            if (!unknown.isEmpty()) {
                verdict = "UNDECIDED";
                undecided.add(i);
            } else if (!failed.isEmpty()) {
                verdict = "INELIGIBLE";
                ineligible.add(i);
            } else {
                verdict = "ELIGIBLE";
                eligible.add(i);
            }
            verdicts.put(i, verdict);
            lines.add("jij-version-select id=" + id
                    + " candidate=" + candidate.label()
                    + " fabricVersion=" + candidate.fabricVersion()
                    + " masked=" + candidate.maskedPaths()
                    + " declared=" + describeDeclared(candidate.depends())
                    + " verdict=" + verdict
                    + (failed.isEmpty() ? "" : " because=" + String.join("; ", failed))
                    + (unknown.isEmpty() ? "" : " undecided=" + String.join("; ", unknown))
                    + (satisfied.isEmpty() ? "" : " admitted=" + String.join("; ", satisfied)));
        }

        int chosen = -1;
        String rule;
        if (hostVersionMissing && anyMinecraftConstraint) {
            rule = "refused: the running Minecraft version could not be read (version.json id and -D"
                    + PROP_GAME_VERSION + " are both absent), so no candidate's depends.minecraft can be"
                    + " checked; refusing the whole group instead of claiming one";
        } else if (!undecided.isEmpty()) {
            rule = "refused: at least one candidate's host dependency could not be evaluated, so the"
                    + " Fabric rule cannot decide";
        } else if (eligible.isEmpty()) {
            rule = "refused: no candidate's declared host dependencies admit this host";
        } else if (eligible.size() == 1) {
            chosen = eligible.get(0);
            rule = "unique candidate whose declared host dependencies admit the host (Fabric's"
                    + " UNIQUE_ID + hard-dependency constraints)";
        } else {
            chosen = pickHighestVersion(candidates, eligible);
            rule = "several candidates admit the host; Fabric's priority order picks the highest"
                    + " declared version (equal versions fall through to the larger mask, then the"
                    + " first prepared candidate)";
        }

        if (chosen >= 0) {
            Candidate winner = candidates.get(chosen);
            lines.add("jij-version-select id=" + id + " host=" + hostText
                    + " eligible=" + eligible.size() + " candidates=" + candidates.size()
                    + " chosen=" + winner.label() + " fabricVersion=" + winner.fabricVersion()
                    + " rule=" + rule);
            return new Decision(chosen, false, lines);
        }
        lines.add("jij-version-select REFUSED id=" + id + " host=" + hostText
                + " candidates=" + candidates.size() + " eligible=" + eligible.size()
                + " ineligible=" + ineligible.size() + " undecided=" + undecided.size()
                + " rule=" + rule
                + "; none of these nested jars is added as a module");
        return new Decision(-1, true, lines);
    }

    /** Highest declared version, then largest mask, then first prepared (Fabric's priority order). */
    private static int pickHighestVersion(List<Candidate> candidates, List<Integer> eligible) {
        int best = eligible.get(0);
        for (int i = 1; i < eligible.size(); i++) {
            int index = eligible.get(i);
            Candidate candidate = candidates.get(index);
            Candidate current = candidates.get(best);
            int byVersion;
            try {
                byVersion = FabricVersionPredicate.compare(candidate.fabricVersion(), current.fabricVersion());
            } catch (IllegalArgumentException notComparable) {
                byVersion = 0; // fall through to the mask rule; the version strings are unparsable
            }
            if (byVersion > 0) {
                best = index;
                continue;
            }
            if (byVersion == 0 && candidate.maskedPaths() > current.maskedPaths()) {
                best = index;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // Log formatting (evidence only; no decision depends on these strings)
    // ------------------------------------------------------------------

    private static String describePredicates(List<String> predicates) {
        if (predicates.size() == 1) {
            return "'" + predicates.get(0) + "'";
        }
        var out = new StringBuilder("[");
        for (int i = 0; i < predicates.size(); i++) {
            if (i > 0) {
                out.append(" OR ");
            }
            out.append('\'').append(predicates.get(i)).append('\'');
        }
        return out.append(']').toString();
    }

    private static String describeDeclared(Map<String, List<String>> depends) {
        var out = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, List<String>> entry : depends.entrySet()) {
            if (!first) {
                out.append(", ");
            }
            first = false;
            out.append(entry.getKey()).append('=').append(describePredicates(entry.getValue()));
        }
        return out.append('}').toString();
    }
}
