package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.zip.ZipFile;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.neoforgespi.locating.IDependencyLocator;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;

/**
 * Adds the nested-jar mod files that {@link FabricModFileReader} prepared, so that they become
 * first-class game-layer FML mods.
 *
 * <h2>Why a dependency locator is the right SPI</h2>
 * FML runs {@link IDependencyLocator}s during {@code ModDiscoverer.discoverMods}, after readers have
 * resolved the mods directory but before {@code UniqueModListBuilder}'s second pass, before
 * {@code ModSorter} resolves dependencies, before {@code discoveryResult.allContent()} builds module
 * descriptors, before {@code MixinFacade.addMixins} registers every {@code [[mixins]]} entry, and
 * before the game layer exists. A nested mod file added here therefore gets the same treatment as a
 * top-level mod: its own JPMS module in the game layer, its own access transformer, its own mixin
 * configurations registered before anything is transformed, and its own dependency edges. This is
 * exactly how FML itself handles NeoForge-style Jar-in-Jar
 * ({@code JarInJarDependencyLocator}), which is why the mechanism is not a Forbric invention.
 *
 * <h2>Failure isolation</h2>
 * Nothing in this class can fail the launch: it adds only already-built {@link net.neoforged.fml.loading.moddiscovery.ModFile}
 * instances (which {@link IDiscoveryPipeline#addModFile} accepts unconditionally), and every step is
 * wrapped. A nested jar whose conversion failed was already excluded by the reader, was logged there
 * as {@code jij-skip} with its reason, and - crucially - was never turned into a {@code required}
 * dependency of its parent, so the parent can still load with that module missing.
 *
 * <h2>Split-brain detection</h2>
 * The reader and this locator share {@link NestedModRegistry} through their common early-services
 * class loader. If that ever stops being true, the registry would be empty here and the nested mods
 * would silently not exist - the worst possible outcome. So this locator also checks the mod files
 * themselves: any loaded mod that carries {@code fabric.mod.json} <em>and</em> {@code META-INF/jars/}
 * entries but produced no hand-off entry is reported as a loud {@code FORBRIC_BOOTSTRAP jij-split}
 * error line. It cannot repair that condition, but it makes it impossible to miss.
 */
public final class FabricNestedJarLocator implements IDependencyLocator {

    /** Generic repair for shaded-library split packages; can be disabled for controlled tests. */
    private static final String PROP_PACKAGE_DEDUP = "forbric.bootstrap.nestedPackageDedup";
    private static final Map<Path, Set<String>> PACKAGE_CACHE = new HashMap<>();
    private static final Set<String> HOST_MODULE_PACKAGES = hostProvidedPackages();

    /**
     * Packages already supplied by the host, i.e. reachable from a class loader that already exists
     * when this locator runs: the boot module layer (the JDK and the modules FML exported before
     * discovery), the launch class path, and the explicit {@code libraryDirectory} lane when FML
     * supplies one. This remains package-based: no mod id, jar name, or pack name is inspected.
     *
     * <h2>Why FML's JiJ CACHE is NOT a source here (measured 2026-11-22)</h2>
     * This used to also walk {@code FMLPaths.JIJ_CACHEDIR} ({@code <gameDir>/.cache/jij}) and count
     * every jar found there as host-provided. That directory is an EXTRACTION CACHE, not a class
     * path: FML's own Jar-in-Jar lane writes a jar there while discovery is running, and only some
     * of those jars become mod files (and therefore modules/class-path entries). Counting the whole
     * directory made this decision depend on which launch it was:
     *
     * <ul>
     *   <li>on a FIRST launch in a fresh game directory the cache is still being filled while
     *       discovery runs, so a jar extracted later in the same launch is not seen;</li>
     *   <li>on the SECOND launch the same jars are already on disk when
     *       {@link #HOST_MODULE_PACKAGES} is built, so their packages suddenly count as
     *       host-provided and nested Fabric mods that provide them are skipped as "redundant
     *       shaded libraries".</li>
     * </ul>
     *
     * Measured: the 120-modpack reached a world on launch 1 and stopped at mod loading on launches
     * 2/3 with {@code NoClassDefFoundError: dev/jfronny/serialize/databind/api/TypeAdapter}
     * ("Failed to create entrypoint object"), because the nested Fabric mods
     * {@code muscript-all}/{@code muscript-json} were skipped exactly this way once
     * {@code muscript-encapsulated-26.2.0+forge.jar} (extracted from the same parent mod on the
     * previous launch) sat in the cache. The cache jar was never mounted as a mod, so nothing else
     * served those packages. Recording the bisection: deleting {@code .cache} is what made the
     * second launch work again.
     *
     * {@code HostProvidedPackages} already answers the same question from CONTENT (the launch class
     * path and the host jar's own {@code META-INF/jarjar/} entries), which is launch-order
     * independent, so nothing is lost by not reading the cache here.
     */
    private static Set<String> hostProvidedPackages() {
        Set<String> out = new HashSet<>();
        try {
            for (var module : ModuleLayer.boot().modules()) {
                out.addAll(module.getPackages());
            }
        } catch (Throwable ignored) {
            // If the boot layer cannot be inspected, the ordinary top-level overlap check still runs.
        }
        addClasspathPackages(out);
        addLibraryDirectoryPackages(out);
        return Set.copyOf(out);
    }

    private static void addJarPackages(Set<String> out, Path jar) {
        if (jar == null || !Files.isRegularFile(jar) || !jar.toString().endsWith(".jar")) return;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
                int slash = name.lastIndexOf('/');
                if (slash > 0) out.add(name.substring(0, slash).replace('/', '.'));
            }
        } catch (Throwable ignored) {
            // A library jar that is unreadable is not a reason to change loader behavior.
        }
    }

    private static void addClasspathPackages(Set<String> out) {
        String classpath = System.getProperty("java.class.path", "");
        String separator = System.getProperty("path.separator", ";");
        for (String entry : classpath.split(java.util.regex.Pattern.quote(separator))) {
            if (entry.isBlank()) continue;
            try {
                addJarPackages(out, Path.of(entry));
            } catch (Throwable ignored) {
                // Ignore malformed/non-path classpath entries.
            }
        }
    }

    private static void addLibraryDirectoryPackages(Set<String> out) {
        String libraryDirectory = System.getProperty("libraryDirectory", "");
        if (libraryDirectory.isBlank()) return;
        try {
            Path root = Path.of(libraryDirectory);
            if (!Files.isDirectory(root)) return;
            try (var paths = Files.walk(root)) {
                paths.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".jar"))
                        .forEach(p -> addJarPackages(out, p));
            }
        } catch (Throwable ignored) {
            // Optional host lane; never fail discovery on an incomplete library directory.
        }
    }

    /** The first mod id a file declares, or {@code null} when it declares none. */
    private static String modIdOf(IModFile mod) {
        try {
            var info = mod.getModFileInfo();
            if (info != null && info.getMods() != null && !info.getMods().isEmpty()) {
                return info.getMods().get(0).getModId();
            }
        } catch (Throwable ignored) {
            // An unreadable id is not a reason to skip; treat it as unique.
        }
        return null;
    }

    /** The first mod version as a string, or "" when absent. */
    private static String versionOf(IModFile mod) {
        try {
            var info = mod.getModFileInfo();
            if (info != null && info.getMods() != null && !info.getMods().isEmpty()) {
                // IModInfo.getVersion() returns Maven's ArtifactVersion, which is not on this
                // module's compile classpath; read it reflectively so the locator does not have to
                // depend on the Maven artifact API.
                Object first = info.getMods().get(0);
                Object version = first.getClass().getMethod("getVersion").invoke(first);
                return version == null ? "" : version.toString();
            }
        } catch (Throwable ignored) {
            // Same policy as modIdOf.
        }
        return "";
    }

    /**
     * The facts the version-selection rule needs about one prepared nested mod file.
     *
     * <p>The declared version and dependency ranges are read from the nested jar's own
     * {@code fabric.mod.json}: the synthesised FML version has been sanitised (that is deliberate
     * elsewhere), while Fabric's rule compares the <b>declared</b> version and the <b>declared</b>
     * predicate text. The fallbacks only exist so that a metadata read failure produces an
     * "undecidable candidate" instead of a silent wrong pick.
     */
    private static NestedJarVersionSelection.Candidate describeCandidate(IModFile modFile) {
        String id = modIdOf(modFile);
        String fabricVersion = null;
        Map<String, List<String>> depends = Map.of();
        try {
            byte[] raw = modFile.getContents().readFile("fabric.mod.json");
            if (raw != null) {
                FabricModJson json = FabricModJson.parse(raw, describe(modFile));
                if (json.id() != null && !json.id().isBlank()) {
                    id = json.id();
                }
                fabricVersion = json.version();
                depends = json.dependsRanges();
            }
        } catch (Throwable t) {
            Trace.warn("jij-version-select: could not read fabric.mod.json of " + describe(modFile)
                    + " (" + t + ")");
        }
        if (fabricVersion == null || fabricVersion.isBlank()) {
            fabricVersion = versionOf(modFile);
        }
        return new NestedJarVersionSelection.Candidate(modFile, id, fabricVersion, depends,
                NestedModRegistry.masksOf(modFile).size(), describe(modFile));
    }

    private static boolean packageDedupEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_PACKAGE_DEDUP, "true"));
    }

    private static Set<String> packagesOf(IModFile modFile) {
        Path path = modFile == null ? null : modFile.getFilePath();
        if (path == null) return Set.of();
        return packagesOfPath(path);
    }

    private static Set<String> packagesOfPath(Path path) {
        if (!Files.isRegularFile(path)) return Set.of();
        Path key = path.toAbsolutePath().normalize();
        synchronized (PACKAGE_CACHE) {
            Set<String> cached = PACKAGE_CACHE.get(key);
            if (cached != null) return cached;
            Set<String> packages = new LinkedHashSet<>();
            try (ZipFile zip = new ZipFile(path.toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue;
                    int slash = name.lastIndexOf('/');
                    if (slash > 0) packages.add(name.substring(0, slash).replace('/', '.'));
                }
            } catch (IOException ignored) {
                // Unreadable is not a reason to skip; the ordinary loader path will diagnose it.
            }
            Set<String> frozen = Set.copyOf(packages);
            PACKAGE_CACHE.put(key, frozen);
            return frozen;
        }
    }

    /**
     * A nested jar that is only a shaded library can collide with a top-level mod that shades the
     * same package. Fabric's classloader accepts this; FML's JPMS layer does not. If the nested
     * file has no entrypoints/mixins/AW of its own and its packages are already served by another
     * top-level mod, do not add it as a separate module. This is package-based and has no mod id
     * special cases.
     */
    private static void registerHostProvidedId(IModFile nested, FabricModJson json) {
        try {
            Path gameDir = Path.of(System.getProperty("user.dir", "."));
            Path out = gameDir.resolve(".forbric").resolve("host-mod-ids.txt");
            Files.createDirectories(out.getParent());
            String id = json.id();
            if (id == null || id.isBlank()) return;
            String existing = Files.exists(out) ? Files.readString(out) : "";
            if (java.util.Arrays.stream(existing.split("\\R")).noneMatch(id::equals)) {
                Files.writeString(out, existing + (existing.isEmpty() ? "" : "\n") + id + "\n");
            }
        } catch (Throwable t) {
            Trace.warn("could not record host-provided Fabric id " + describe(nested) + ": " + t);
        }
    }

    private static boolean isRedundantShadedLibrary(IModFile nested, List<IModFile> topLevel) {
        if (!packageDedupEnabled()) return false;
        try {
            byte[] meta = nested.getContents().readFile("fabric.mod.json");
            if (meta == null) return false;
            FabricModJson json = FabricModJson.parse(meta, nested.getFilePath().toString());
            // A shaded library may still carry Mixin configs (for example MixinExtras). Mixin
            // configs are not entrypoints; the package inventory test below decides whether the
            // host already serves every class this file would contribute. Keep entrypoints and
            // access wideners as the real-mod boundary: dropping those would change mod behavior.
            if (!json.entrypoints().isEmpty() || json.accessWidener() != null) {
                return false;
            }
            Set<String> own = packagesOf(nested);
            if (own.isEmpty()) return false;
            for (String pkg : own) {
                if (HOST_MODULE_PACKAGES.contains(pkg)) {
                    Trace.info("jij-package-dedup skip " + describe(nested) + " package " + pkg
                            + " already served by the boot layer, the launch class path, or the"
                            + " libraryDirectory lane (FML's JiJ extraction cache is not a class provider)");
                    registerHostProvidedId(nested, json);
                    return true;
                }
            }
            for (IModFile top : topLevel) {
                if (top == nested || top.getFilePath() == null) continue;
                if (nested.getFilePath() != null
                        && top.getFilePath().toAbsolutePath().normalize()
                                .equals(nested.getFilePath().toAbsolutePath().normalize())) continue;
                Set<String> other = packagesOf(top);
                if (other.isEmpty()) continue;
                for (String pkg : own) {
                    if (other.contains(pkg)) {
                        Trace.info("jij-package-dedup skip " + describe(nested) + " package " + pkg
                                + " already served by " + describe(top));
                        registerHostProvidedId(nested, json);
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Trace.warn("jij-package-dedup probe failed for " + describe(nested) + ": " + t);
        }
        return false;
    }

    @Override
    public void scanMods(List<IModFile> loadedMods, IDiscoveryPipeline pipeline) {
        if (loadedMods == null || loadedMods.isEmpty()) {
            return;
        }
        int added = 0;
        int rejected = 0;
        int failed = 0;
        Set<Path> visited = new HashSet<>();
        // Everything that will be in the game layer, so the split-package check below measures the
        // layer FML is actually about to build rather than only the files this locator was handed.
        List<IModFile> gameLayer = new ArrayList<>(loadedMods);
        List<IModFile> topLevel = List.copyOf(loadedMods);
        Set<String> existingModIds = new HashSet<>();
        for (IModFile loaded : loadedMods) {
            try {
                var info = loaded.getModFileInfo();
                if (info != null && info.getMods() != null) {
                    for (var mod : info.getMods()) {
                        if (mod.getModId() != null) existingModIds.add(mod.getModId());
                    }
                }
            } catch (Throwable ignored) {
                // Discovery still decides; an id we cannot read is not a reason to skip.
            }
        }
        // Parents the reader already reported an outcome for. Anything in here is explained
        // elsewhere in the log (converted, skipped, depth-limited, disabled) and must not be
        // reported again as an anomaly - noise would dilute the one message that matters.
        Set<Path> explained = new HashSet<>();
        Deque<IModFile> queue = new ArrayDeque<>(loadedMods);

        // Phase 1: collect every prepared nested mod file (the registry can be consumed once per
        // parent, so the whole tree is walked before anything is decided).
        List<IModFile> candidates = new ArrayList<>();
        while (!queue.isEmpty()) {
            IModFile parent = queue.poll();
            if (parent == null || parent.getFilePath() == null) {
                continue;
            }
            Path key = parent.getFilePath().toAbsolutePath().normalize();
            if (!visited.add(key)) {
                continue;
            }
            List<IModFile> nested = NestedModRegistry.take(key);
            NestedModRegistry.Outcome outcome = NestedModRegistry.outcomes().get(key);
            if (outcome != null) {
                explained.add(key);
                Trace.info("jij-parent " + describe(parent) + ": entries=" + outcome.entries()
                        + " converted=" + outcome.converted()
                        + " failed=" + outcome.failed()
                        + (outcome.detail().isEmpty() ? "" : " detail=" + outcome.detail()));
            }
            for (IModFile nestedMod : nested) {
                candidates.add(nestedMod);
                queue.add(nestedMod); // nested-inside-nested
            }
        }

        // Phase 2: Fabric's Jar-in-Jar semantics keep ONE version per mod id. Loading several
        // versions of the same library puts two copies of the same package in the game layer, which
        // then breaks identity checks such as `event.getClass().isAssignableFrom(parameterType)`
        // (measured: five parents ship skyblock-api 4.2.25/4.2.31/4.2.37/4.2.41 and SkyOcean's event
        // bus rejected its own listener as "not a valid consumer").
        //
        // Which one wins is Fabric's resolver rule, not a version table: a candidate whose declared
        // host dependencies (minecraft/fabricloader/java/any provided top-level mod) do not admit
        // this host is ineligible (ModSolver forces it false with HARD_DEP_NO_CANDIDATE), at most one
        // variant of an id may be selected (UNIQUE_ID), and among the survivors Fabric's priority
        // order prefers the highest declared version (ModPrioSorter). This is what stops a "group"
        // jar that bundles one handler per Minecraft version from applying a handler built for a
        // different version - measured 2026-12-06: ji-afk-cinematic bundles 26.1/26.1.1/26.1.2/26.2
        // handlers whose mixin calls differ, and claiming all four produced
        // NoSuchMethodError: GameRenderer.getGameRenderState() from the 26.1 handler.
        Map<String, List<IModFile>> variantsById = new LinkedHashMap<>();
        for (IModFile candidate : candidates) {
            String id = modIdOf(candidate);
            if (id == null) {
                continue;
            }
            variantsById.computeIfAbsent(id, key -> new ArrayList<>()).add(candidate);
        }
        NestedJarVersionSelection.HostVersions host =
                NestedJarVersionSelection.detect(topLevel);
        Map<String, IModFile> chosenById = new LinkedHashMap<>();
        Set<String> refusedIds = new HashSet<>();
        for (Map.Entry<String, List<IModFile>> group : variantsById.entrySet()) {
            String id = group.getKey();
            List<IModFile> variants = group.getValue();
            if (variants.size() == 1) {
                chosenById.put(id, variants.get(0));
                continue;
            }
            List<NestedJarVersionSelection.Candidate> described = new ArrayList<>();
            for (IModFile variant : variants) {
                described.add(describeCandidate(variant));
            }
            var decision = NestedJarVersionSelection.decide(id, described, host);
            for (String line : decision.lines()) {
                if (decision.refused()) {
                    Trace.error(line);
                } else {
                    Trace.info(line);
                }
            }
            if (decision.refused()) {
                refusedIds.add(id);
            } else {
                chosenById.put(id, variants.get(decision.chosenIndex()));
            }
        }

        // Phase 3: add in the original candidate order so the dependency graph sees the same
        // ordering the pack declares.
        for (IModFile nestedMod : candidates) {
            String id = modIdOf(nestedMod);
            if (id != null && chosenById.get(id) != nestedMod) {
                rejected++;
                continue;
            }
            try {
                String normalizedId = id == null ? "" : id.replace('_', '-');
                if (id != null && normalizedId.startsWith("fabric-") && existingModIds.contains(id)) {
                    rejected++;
                    Trace.info("jij-id-dedup skip " + describe(nestedMod)
                            + " because Fabric API module id '" + id
                            + "' is already provided by a top-level mod");
                    continue;
                }
                if (isRedundantShadedLibrary(nestedMod, topLevel)) {
                    rejected++;
                    continue;
                }
                if (pipeline.addModFile(nestedMod)) {
                    added++;
                    if (id != null) existingModIds.add(id);
                    gameLayer.add(nestedMod);
                    Trace.info("jij-add " + describe(nestedMod));
                } else {
                    rejected++;
                    Trace.error("jij-add REJECTED by the discovery pipeline: " + describe(nestedMod));
                }
            } catch (Throwable t) {
                failed++;
                Trace.error("jij-add threw for " + describe(nestedMod) + "; the launch continues"
                        + " without it", t);
            }
        }
        // Always run this, not only when nothing was added: a run where one parent's nested jars were
        // all converted and another parent's vanished without a word is exactly the silent failure
        // this check exists to catch. Parents with a recorded outcome are excluded because the
        // outcome line already says what happened.
        if (!refusedIds.isEmpty()) {
            Trace.error("jij-version-select: refused " + refusedIds.size() + " mod id(s) because no"
                    + " candidate could be selected by the Fabric rule: " + refusedIds
                    + "; none of their nested jars was added as a module");
        }
        verifyNoSplitBrain(loadedMods, explained);

        // The whole-layer contract check. SplitPackagePlan repairs overlaps inside one top-level mod;
        // this measures the layer that is about to be resolved, so a collision it could not reach -
        // or one it deliberately refused - is named by package, module and class BEFORE FML fails with
        // a message that names only the package and two modules.
        try {
            SplitPackageCheck.check(gameLayer, SplitPackagePlan.repairs());
        } catch (Throwable t) {
            Trace.error("split-package: the layer-wide check itself failed; the launch continues"
                    + " unchanged", t);
        }

        if (added > 0) {
            Trace.info("jij-summary added=" + added + " rejected=" + rejected + " failed=" + failed);
        }

        int stranded = NestedModRegistry.pendingCount();
        if (stranded > 0) {
            Trace.warn("jij-summary " + stranded + " prepared nested mod file(s) were never attached to a"
                    + " parent that reached this locator; they are NOT loaded as mods");
        }
    }

    /**
     * Independent check that does not trust the shared registry: walk the loaded mod files, look for
     * Fabric jars that really do contain nested jars, and report the ones for which the reader
     * produced no outcome at all.
     */
    private static void verifyNoSplitBrain(List<IModFile> loadedMods, Set<Path> explained) {
        for (IModFile modFile : loadedMods) {
            if (modFile == null || modFile.getContents() == null || modFile.getFilePath() == null) {
                continue;
            }
            if (explained.contains(modFile.getFilePath().toAbsolutePath().normalize())) {
                continue; // the reader's outcome line already covers this parent
            }
            boolean fabricMod;
            try {
                fabricMod = modFile.getContents().containsFile("fabric.mod.json");
            } catch (Throwable t) {
                continue;
            }
            if (!fabricMod) {
                continue;
            }
            List<String> nested;
            try {
                nested = NestedJarExtractor.listNestedJarEntries(modFile.getContents());
            } catch (Throwable t) {
                continue;
            }
            if (!nested.isEmpty()) {
                Trace.error("jij-split " + describe(modFile) + " contains " + nested.size()
                        + " nested jar(s) (" + nested + ") but the reader produced no nested-jar report for"
                        + " it. Either the reader and this locator are in different class loaders, or the"
                        + " reader never saw this file. The nested modules are NOT mods and their classes"
                        + " are not in the game layer.");
            }
        }
    }

    private static String describe(IModFile modFile) {
        try {
            String id = modFile.getId();
            Path path = modFile.getFilePath();
            return (id == null ? "<no id>" : id) + " ("
                    + (path == null ? "<no path>" : path.getFileName().toString()) + ")";
        } catch (Throwable t) {
            return String.valueOf(modFile);
        }
    }

    @Override
    public String toString() {
        return "forbric fabric nested-jar dependency locator";
    }
}
