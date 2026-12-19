package dev.forbric.bootstrap;

import java.lang.module.ModuleDescriptor;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarmoduleinfo.JarModuleInfo;

/**
 * Makes the game-layer module layer expressible when one Fabric mod's own nested jars claim the same
 * Java package.
 *
 * <h2>The measured failure this exists for</h2>
 * {@code fabric-api-0.161.0+26.2.jar} nests {@code fabric-api-base-2.0.4} and
 * {@code fabric-content-registries-v0-11.3.2}, and <b>both</b> modules contain classes in
 * {@code net.fabricmc.fabric.api.util} (5 and 2 classes respectively, with no class name in common).
 * Fabric Loader tolerates that because it has one flat class loader and no modules at all. FML cannot:
 *
 * <pre>
 * FatalStartupException: java.lang.module.ResolutionException:
 *   Modules fabric_api_base and fabric_content_registries_v0 export package
 *   net.fabricmc.fabric.api.util to module fabric_resource_loader_v0
 * </pre>
 *
 * <h2>Why this is a hard constraint and not a Forbric artefact</h2>
 * Two independent FML facts, both read from the {@code loader-11.0.16} source this project clones and
 * confirmed with {@code javap} against the shipped jar:
 * <ol>
 *   <li><b>Every mod jar becomes exactly one automatic module.</b>
 *       {@code FMLLoader.buildTransformingLoader} builds the layer as
 *       {@code for (var modFile : discoveryResult.allGameContent())
 *            gameContent.add(new JarContentsModule(modFile.getContents(), modFile.getModuleDescriptor()))}
 *       - one module per mod file, always. {@code JarModuleInfo.from} turns a jar that <em>has</em> a
 *       real {@code module-info.class} into an automatic module too: {@code ModuleJarModuleInfo} reads
 *       the descriptor only to inherit name, version and packages, then calls
 *       {@code ModuleDescriptor.newAutomaticModule}. An automatic module exports every package and
 *       reads every other module, so two of them that export one package make
 *       {@code Configuration.resolveAndBind} fail for any third module.
 *       <b>The choice of promotion mechanism therefore cannot avoid this by itself: any two modules of
 *       one layer that export one package are fatal. Only "fewer modules" or "no duplicate package"
 *       can work, and Forbric's promotion deliberately mirrors FML's own
 *       {@code JarInJarDependencyLocator}, so making fewer modules would mean changing which nested
 *       jars are mods at all.</b></li>
 *   <li><b>The class loader FML builds is itself one-module-per-package.</b>
 *       {@code ModuleClassLoader}'s constructor does
 *       {@code for (var pk : moduleInfo.moduleReference.descriptor().packages())
 *            packageLookup.put(pk, moduleInfo);}   - last writer wins - and
 *       {@code loadClass} does {@code readerToClass(packageLookup.get(packageName), name)}, i.e. it
 *       reads the class from <em>that one module's</em> jar and nowhere else. So a package owned by
 *       two modules is not merely illegal JPMS: whichever module lost that {@code put} has its classes
 *       in that package <b>unreachable</b> while the layer appears to load. The JPMS resolution error
 *       is the guard that stops that silently-dead-class outcome from being reached, and it is why
 *       masking the losing copy into the winner is the class loader's own model rather than a trick
 *       played on it.</li>
 * </ol>
 *
 * <h2>What this class does about it</h2>
 * It makes the module layer agree with the class loader's real invariant - <em>exactly one module owns
 * each package</em> - for the one scope where an overlap is a Fabric bundle's own business: a
 * top-level Fabric mod and everything it nests.
 *
 * <p>Before a top-level mod is converted, {@link #forTree} walks its whole promoted nested-jar tree,
 * derives each node's package set with FML's own {@code JarModuleInfo} (never a re-implementation, so
 * it cannot drift from what FML will compute), and finds every package claimed by more than one node.
 * For each such package the <b>top-level mod's own module</b> becomes the owner: every other
 * claimant's copies of that package's classes are masked out of its contents, and the owning module
 * serves the union, copied byte for byte from whichever claimant had each class.
 *
 * <h2>Why the owner is the top-level module and not the "best" claimant</h2>
 * Loss-freedom. A repair that masks a class from one module on the promise that another will serve it
 * is only honest if that other module is certain to exist. A nested jar is not:
 * {@code FabricModFileReader.prepareNestedJars} catches a per-child conversion failure and continues,
 * and a nested jar that fails becomes no module at all while its siblings still load - so masking on
 * behalf of a nested owner could silently drop a class, which is exactly the failure this project
 * exists to eliminate. The top-level mod is different: its conversion is the frame in which every
 * descendant is converted, and if it throws, its {@code NestedModRegistry} entries are never collected
 * by {@link FabricNestedJarLocator#scanMods} and <em>nothing</em> from that tree becomes a module. The
 * top-level owner therefore cannot be absent while one of its own descendants is present.
 *
 * <h2>Nothing is dropped, renamed or rewritten</h2>
 * Every class keeps its fully-qualified name and its exact bytes; only which module's contents serve it
 * changes. That is observable, and every moved class is named in the log. The owner serves the
 * claimant's <b>final</b> copy (its conversion overlay first, its jar second), so a rewrite another
 * Forbric pass made - a disabled hook, a normalised annotation shape, a pinned local capture - is not
 * silently reverted by the move. Two cases are deliberately <b>refused</b> rather than resolved, and
 * named loudly:
 * <ul>
 *   <li>two modules supplying <b>different bytes for the same class name</b> - one copy would have to
 *       shadow the other, and Forbric will not choose silently;</li>
 *   <li>a class whose bytes cannot be read back - it cannot be moved, so it must not be masked.</li>
 * </ul>
 * When a package is refused, nothing is masked for it, so no class is lost; the launch then fails at
 * the JPMS layer with the reason already printed by name.
 *
 * <h2>The negative control</h2>
 * {@code -Dforbric.bootstrap.splitPackage=off} disables the repair entirely. The measured result is
 * {@code SPLIT-PACKAGE CHECK: FAIL collisions=1} from {@link SplitPackageCheck}, naming
 * {@code net.fabricmc.fabric.api.util}, both modules and all seven class names, followed by FML's own
 * {@code ResolutionException}.
 */
final class SplitPackagePlan {

    /** {@code auto} (default) performs the repair; any other value leaves the collision alone. */
    static final String PROP = "forbric.bootstrap.splitPackage";

    /**
     * How the repair behaves.
     *
     * <p>{@link #OFF} and {@link #MASK_ONLY} exist as <b>negative controls</b>, in the same spirit as
     * {@code -Dforbric.bootstrap.overlay=custom}: they deliberately produce the wrong module layer so
     * that the failure can be observed and asserted on. They are not configuration for users.
     */
    enum Mode {
        /** Repair package ownership. The default. */
        AUTO,
        /** Do nothing. The collision reaches the JPMS layer untouched. */
        OFF,
        /**
         * Negative control: mask the losing copies but do NOT serve them from the owner, so the moved
         * classes really are gone. Proves that dropping a class fails loudly and is never silent.
         */
        MASK_ONLY
    }

    /** Mirrors {@code FabricModFileReader}'s own nested-jar switch. */
    private static final String PROP_JIJ = "forbric.bootstrap.nestedJars";

    private static final String FABRIC_METADATA = "fabric.mod.json";
    private static final String MODS_TOML = "META-INF/neoforge.mods.toml";

    /** Longest list of class names printed on one line before it is elided. */
    private static final int MAX_NAMED_CLASSES = 40;

    /** {@code complete}: walked and decided. {@code disabled}: the switch was off. */
    private enum State { COMPLETE, DISABLED, UNAVAILABLE }

    private static final SplitPackagePlan DISABLED = new SplitPackagePlan(Map.of(), Map.of(), Map.of(),
            List.of(), List.of(), 0, 0, State.DISABLED);

    private static final SplitPackagePlan UNAVAILABLE = new SplitPackagePlan(Map.of(), Map.of(), Map.of(),
            List.of(), List.of(), 0, 0, State.UNAVAILABLE);

    /** Contents paths masked out of a module, keyed by that module's canonical primary path. */
    private final Map<Path, Set<String>> masked;

    /** Contents a module must serve on behalf of others, keyed by that module's canonical path. */
    private final Map<Path, Map<String, byte[]>> provided;

    /**
     * For each class in {@link #provided}, the module it is copied <em>out of</em>, keyed by the
     * owning module's canonical path and then by the class entry path.
     *
     * <p>Needed because the bytes in {@link #provided} are read while the tree is walked, i.e.
     * <b>before</b> the sibling module that owns them is converted. Conversion is exactly when the
     * repair passes (mixin config normalisation, annotation-shape normalisation, hook disable,
     * local-capture pinning) rewrite that module's classes into its overlay. Copying the pre-overlay
     * bytes into the owner would silently drop those rewrites from the module that actually serves
     * the package. {@link #recordFinal} lets each converted module publish its final, overlay-first
     * bytes, and {@link #providedFor} prefers them.
     */
    private final Map<Path, Map<String, Path>> providedFrom;

    /** Final overlay-first class bytes published by a converted module, by module then entry path. */
    private final Map<Path, Map<String, byte[]>> finalBytes = new LinkedHashMap<>();

    private final List<Collision> collisions;
    private final List<Refusal> refusals;
    private final int nodeCount;
    private final int packageCount;
    private final State state;

    /** One package more than one module of one top-level mod claims, and the repair applied to it. */
    record Collision(String packageName, String owner, List<String> claimants, List<String> moved) {}

    /**
     * One repair as handed to {@link SplitPackageCheck}, which re-derives from the built layer whether
     * the owning module really does serve every class that was masked.
     *
     * <p>This hand-off exists because of a MEASURED property of the layer: masking a class without
     * serving it somewhere else produces <b>no error at all</b> at load time. With
     * {@code -Dforbric.bootstrap.splitPackage=mask-only} the launch reached exactly the same point as a
     * correct run, with {@code packages} one lower, and not one line anywhere named the seven missing
     * classes - they are simply absent from a package that no module owns any more. A repair that
     * cannot be checked is indistinguishable from that, which is why the repair is registered and
     * re-verified against the descriptors FML is about to resolve.
     */
    record Repair(String packageName, List<String> paths) {}

    private static final List<Repair> REPAIRS = new ArrayList<>();

    /** Every repair performed in this JVM, for {@link SplitPackageCheck} to verify. */
    static synchronized List<Repair> repairs() {
        return List.copyOf(REPAIRS);
    }

    private static synchronized void recordRepair(String packageName, List<String> paths) {
        REPAIRS.add(new Repair(packageName, List.copyOf(paths)));
    }

    /** One package Forbric refuses to resolve, with the reason and the names involved. */
    record Refusal(String packageName, String reason, List<String> details) {}

    private SplitPackagePlan(Map<Path, Set<String>> masked, Map<Path, Map<String, byte[]>> provided,
            Map<Path, Map<String, Path>> providedFrom, List<Collision> collisions,
            List<Refusal> refusals, int nodeCount, int packageCount, State state) {
        this.masked = masked;
        this.provided = provided;
        this.providedFrom = providedFrom;
        this.collisions = collisions;
        this.refusals = refusals;
        this.nodeCount = nodeCount;
        this.packageCount = packageCount;
        this.state = state;
    }

    /** The plan to use when the tree could not be walked at all; analyses nothing, claims nothing. */
    static SplitPackagePlan unavailable() {
        return UNAVAILABLE;
    }

    /** Canonical key for a jar's contents: the normalized absolute primary path. */
    static Path key(Path path) {
        return path.toAbsolutePath().normalize();
    }

    /** {@return the relative contents paths that must be hidden from this module, if any} */
    Set<String> maskedFor(Path jarPath) {
        if (jarPath == null) {
            return Set.of();
        }
        return masked.getOrDefault(key(jarPath), Set.of());
    }

    /**
     * {@return the class contents this module must serve on behalf of other modules}
     *
     * <p>Bytes come from the source module's <b>final</b> class set when it has published one (see
     * {@link #recordFinal}), and fall back to the tree-walk copy otherwise. The final set matters:
     * a sibling's overlay may contain the hook-disable, annotation-shape or capture-pin rewrite of
     * a class being moved, and the module that serves a package is the module whose bytes the class
     * loader reads.
     */
    Map<String, byte[]> providedFor(Path jarPath) {
        if (jarPath == null) {
            return Map.of();
        }
        Path owner = key(jarPath);
        Map<String, byte[]> planned = provided.getOrDefault(owner, Map.of());
        if (planned.isEmpty()) {
            return Map.of();
        }
        Map<String, Path> sources = providedFrom.getOrDefault(owner, Map.of());
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : planned.entrySet()) {
            byte[] bytes = entry.getValue();
            Path source = sources.get(entry.getKey());
            if (source != null) {
                Map<String, byte[]> published;
                synchronized (finalBytes) {
                    published = finalBytes.get(source);
                }
                if (published != null && published.containsKey(entry.getKey())) {
                    bytes = published.get(entry.getKey());
                }
            }
            out.put(entry.getKey(), bytes);
        }
        return out;
    }

    /**
     * Publishes a converted sibling module's final (overlay-first) class bytes, so the module that
     * owns a moved package serves exactly the bytes this milestone decided.
     */
    void recordFinal(Path sourceKey, Map<String, byte[]> classes) {
        if (sourceKey == null || classes == null || classes.isEmpty()) {
            return;
        }
        synchronized (finalBytes) {
            finalBytes.computeIfAbsent(key(sourceKey), ignored -> new LinkedHashMap<>()).putAll(classes);
        }
    }

    List<Collision> collisions() {
        return collisions;
    }

    List<Refusal> refusals() {
        return refusals;
    }

    /**
     * One-line evidence summary; greppable, and printed once per top-level Fabric mod. It states the
     * denominator (how many modules and packages were actually inspected) so that "no collisions" can
     * never be confused with "nothing was looked at".
     */
    String summary() {
        if (state == State.DISABLED) {
            return "split-package-summary state=disabled-by-D" + PROP
                    + " modules=0 packages=0 collisions=0 resolved=0 refused=0 movedClasses=0";
        }
        if (state == State.UNAVAILABLE) {
            return "split-package-summary state=unavailable modules=0 packages=0 collisions=0"
                    + " resolved=0 refused=0 movedClasses=0 (the nested-jar tree was not walked;"
                    + " " + SplitPackageCheck.LABEL + " is the authority on the module layer)";
        }
        int moved = 0;
        for (Collision collision : collisions) {
            moved += collision.moved().size();
        }
        return "split-package-summary state=complete modules=" + nodeCount + " packages=" + packageCount
                + " collisions=" + collisions.size() + " resolved=" + collisions.size()
                + " refused=" + refusals.size() + " movedClasses=" + moved;
    }

    // ------------------------------------------------------------------
    // Analysis
    // ------------------------------------------------------------------

    /**
     * Walks the promoted nested-jar tree below {@code root} and decides, for every package claimed by
     * more than one of its modules, that the top-level module owns it.
     *
     * <p>Called once per top-level Fabric mod, <em>before</em> anything in the tree is converted,
     * because a nested module's contents are frozen the moment its {@code ModFile} is constructed and
     * the decision therefore cannot be made retroactively by the parent.
     *
     * @param root     the top-level jar FML handed to the reader
     * @param cacheDir {@code <gameDir>/forbric-fabric-jij}; {@code null} means the nested jars cannot
     *                 be reached, so no plan can be built
     */
    static SplitPackagePlan forTree(JarContents root, Path cacheDir) {
        Mode mode = mode();
        if (mode == Mode.OFF) {
            Trace.warn("split-package: the repair is disabled by -D" + PROP + "=off."
                    + " A package that two modules of one Fabric mod both claim will NOT be unified,"
                    + " and the JPMS layer will refuse the launch; " + SplitPackageCheck.LABEL
                    + " will name the package, the modules and the classes first.");
            return announce(DISABLED);
        }
        if (mode == Mode.MASK_ONLY) {
            Trace.error("split-package: NEGATIVE CONTROL -D" + PROP + "=mask-only is active."
                    + " The overlapping copies will be masked out of the modules that lose the package"
                    + " but NOT served by the owning module, so those classes are genuinely missing."
                    + " This mode exists only to prove that a dropped class fails loudly.");
        }
        if (!Boolean.parseBoolean(System.getProperty(PROP_JIJ, "true"))) {
            // Nested jars are not promoted at all, so they are not modules and cannot collide. There
            // is nothing to unify, and unifying anyway would pull classes into the game layer that are
            // deliberately not there.
            return announce(UNAVAILABLE);
        }
        if (root == null || cacheDir == null) {
            return announce(UNAVAILABLE);
        }

        Map<Path, Node> nodes = walk(root, cacheDir);
        Path rootKey = key(root.getPrimaryPath());
        Map<Path, String> moduleNames = new LinkedHashMap<>();
        Map<String, List<Claim>> byPackage = new TreeMap<>();

        for (Node node : nodes.values()) {
            if (!node.eligible()) {
                continue;
            }
            Set<String> packages;
            try {
                ModuleDescriptor descriptor =
                        JarModuleInfo.from(node.contents()).createDescriptor(node.contents());
                moduleNames.put(node.key(), descriptor.name());
                packages = descriptor.packages();
            } catch (Throwable t) {
                // FML computes the very same descriptor later and fails there with this jar named;
                // not being able to index it here is not worth aborting discovery over.
                Trace.warn("split-package: could not derive the module package set of " + node.label()
                        + ": " + t);
                continue;
            }
            node.contents().visitContent("", (relativePath, resource) -> {
                if (!relativePath.endsWith(".class")) {
                    return;
                }
                int slash = relativePath.lastIndexOf('/');
                if (slash <= 0) {
                    return; // module-info.class and stray root classes are in no package
                }
                String packageName = relativePath.substring(0, slash).replace('/', '.');
                if (!packages.contains(packageName)) {
                    // Exact agreement with ModuleClassLoader.packageLookup, which is built from this
                    // same descriptor: a class whose directory is not one of the descriptor's packages
                    // is not addressable by package at all.
                    return;
                }
                byPackage.computeIfAbsent(packageName, k -> new ArrayList<>())
                        .add(new Claim(node.key(), relativePath));
            });
        }

        return decide(nodes, rootKey, moduleNames, byPackage, mode);
    }

    private static Mode mode() {
        String value = System.getProperty(PROP, "auto");
        if (value.equalsIgnoreCase("auto")) {
            return Mode.AUTO;
        }
        if (value.equalsIgnoreCase("off") || value.equalsIgnoreCase("false")) {
            return Mode.OFF;
        }
        if (value.equalsIgnoreCase("mask-only")) {
            return Mode.MASK_ONLY;
        }
        Trace.warn("split-package: unknown -D" + PROP + "='" + value + "' (expected auto, off or"
                + " mask-only); treating it as off");
        return Mode.OFF;
    }

    private static SplitPackagePlan decide(Map<Path, Node> nodes, Path rootKey,
            Map<Path, String> moduleNames, Map<String, List<Claim>> byPackage, Mode mode) {
        Map<Path, Set<String>> masked = new LinkedHashMap<>();
        Map<Path, Map<String, byte[]>> provided = new LinkedHashMap<>();
        Map<Path, Map<String, Path>> providedFrom = new LinkedHashMap<>();
        List<Collision> collisions = new ArrayList<>();
        List<Refusal> refusals = new ArrayList<>();
        Node rootNode = nodes.get(rootKey);

        for (Map.Entry<String, List<Claim>> entry : byPackage.entrySet()) {
            String packageName = entry.getKey();
            List<Claim> claims = entry.getValue();

            Map<Path, Set<String>> perNode = new LinkedHashMap<>();
            Map<String, List<Path>> holders = new LinkedHashMap<>();
            for (Claim claim : claims) {
                perNode.computeIfAbsent(claim.node(), k -> new TreeSet<>()).add(claim.relativePath());
                holders.computeIfAbsent(claim.relativePath(), k -> new ArrayList<>()).add(claim.node());
            }
            if (perNode.size() < 2) {
                continue; // exactly one module owns it; nothing to do
            }

            // --- refusal 1: same class name, different bytes --------------------------------
            List<String> conflicting = new ArrayList<>();
            for (Map.Entry<String, List<Path>> holder : holders.entrySet()) {
                if (holder.getValue().size() < 2) {
                    continue;
                }
                byte[] first = null;
                for (Path node : holder.getValue()) {
                    byte[] bytes = read(nodes.get(node), holder.getKey());
                    if (first == null) {
                        first = bytes;
                    } else if (!Arrays.equals(first, bytes)) {
                        conflicting.add(holder.getKey());
                        break;
                    }
                }
            }
            if (!conflicting.isEmpty()) {
                refusals.add(new Refusal(packageName,
                        "two modules supply DIFFERENT bytes for the same class name, so unifying them"
                                + " would shadow one of the two",
                        concat(cap(conflicting), claimantsOf(perNode, moduleNames, nodes))));
                continue;
            }

            // --- refusal 2: a class that cannot be read back cannot be moved ----------------
            Map<String, byte[]> toProvide = new LinkedHashMap<>();
            Set<String> maskable = new TreeSet<>();
            boolean allReadable = true;
            for (Path node : perNode.keySet()) {
                if (node.equals(rootKey)) {
                    continue;
                }
                Node source = nodes.get(node);
                for (String relativePath : perNode.get(node)) {
                    byte[] fromRoot = read(rootNode, relativePath);
                    if (fromRoot != null) {
                        byte[] candidate = read(source, relativePath);
                        if (candidate == null || Arrays.equals(fromRoot, candidate)) {
                            maskable.add(relativePath); // the owner already serves it
                            continue;
                        }
                    }
                    byte[] bytes = read(source, relativePath);
                    if (bytes == null) {
                        allReadable = false;
                        break;
                    }
                    toProvide.put(relativePath, bytes);
                    providedFrom.computeIfAbsent(rootKey, k -> new LinkedHashMap<>())
                            .put(relativePath, node);
                    maskable.add(relativePath);
                }
                if (!allReadable) {
                    break;
                }
            }
            if (!allReadable) {
                refusals.add(new Refusal(packageName,
                        "a class of this package could not be read back, so it cannot be moved to the"
                                + " owning module; masking it would drop it",
                        claimantsOf(perNode, moduleNames, nodes)));
                continue;
            }

            for (Path node : perNode.keySet()) {
                if (!node.equals(rootKey)) {
                    masked.computeIfAbsent(node, k -> new TreeSet<>()).addAll(maskable);
                }
            }
            if (!toProvide.isEmpty() && mode != Mode.MASK_ONLY) {
                provided.computeIfAbsent(rootKey, k -> new LinkedHashMap<>()).putAll(toProvide);
            }
            if (!toProvide.isEmpty() && mode == Mode.MASK_ONLY) {
                Trace.error("split-package NEGATIVE CONTROL: " + toProvide.size() + " class(es) of "
                        + packageName + " are masked from their own modules and deliberately NOT served"
                        + " by the owning module: " + SplitPackagePlan.elide(new ArrayList<>(toProvide.keySet())));
            }
            collisions.add(new Collision(packageName, moduleNames.getOrDefault(rootKey, "?"),
                    claimantsOf(perNode, moduleNames, nodes), new ArrayList<>(maskable)));
            recordRepair(packageName, new ArrayList<>(maskable));
        }

        return announce(new SplitPackagePlan(masked, provided, providedFrom, collisions, refusals,
                nodes.size(), byPackage.size(), State.COMPLETE));
    }

    private void report() {
        for (Collision collision : collisions) {
            Trace.info("split-package owner=" + collision.owner() + " package=" + collision.packageName()
                    + " claimants=" + collision.claimants()
                    + " moved=" + collision.moved().size() + " class(es) into the owning module;"
                    + " classes=" + elide(collision.moved())
                    + " (every class keeps its name and bytes; only the serving module changes)");
        }
        for (Refusal refusal : refusals) {
            Trace.error("split-package-refused package=" + refusal.packageName()
                    + " reason=" + refusal.reason() + " involved=" + refusal.details()
                    + " -- nothing was masked for this package, so no class was dropped, and the JPMS"
                    + " layer will refuse the launch");
        }
    }

    /** Prints everything this plan decided, exactly once, and returns it for chaining. */
    private static SplitPackagePlan announce(SplitPackagePlan plan) {
        plan.report();
        Trace.info(plan.summary());
        return plan;
    }

    // ------------------------------------------------------------------
    // Tree walk
    // ------------------------------------------------------------------

    private static Map<Path, Node> walk(JarContents root, Path cacheDir) {
        Map<Path, Node> nodes = new LinkedHashMap<>();
        Node rootNode = new Node(key(root.getPrimaryPath()),
                "<top-level " + fileName(root) + ">", root, true, 0);
        nodes.put(rootNode.key(), rootNode);

        Deque<Node> queue = new ArrayDeque<>();
        queue.add(rootNode);
        Set<Path> seen = new HashSet<>();
        seen.add(rootNode.key());

        while (!queue.isEmpty()) {
            Node parent = queue.poll();
            if (parent.depth() >= NestedJarExtractor.DEFAULT_MAX_DEPTH) {
                continue;
            }
            List<String> entries;
            try {
                entries = NestedJarExtractor.listNestedJarEntries(parent.contents());
            } catch (Throwable t) {
                Trace.warn("split-package: could not enumerate the nested jars of " + parent.label()
                        + ": " + t);
                continue;
            }
            for (String entryName : entries) {
                try {
                    byte[] bytes = NestedJarExtractor.readEntry(parent.contents(), entryName);
                    if (bytes == null) {
                        continue;
                    }
                    // Same content-addressed path NestedJarExtractor hands prepareNestedJars, so the
                    // decision recorded here is looked up later by the very jar that is converted.
                    Path extracted = NestedJarExtractor.extract(cacheDir, bytes, entryName);
                    Path key = key(extracted);
                    if (!seen.add(key)) {
                        continue; // already in the tree, or byte-identical to an earlier sibling
                    }
                    JarContents contents = JarContents.ofPath(extracted);
                    boolean eligible = contents.containsFile(FABRIC_METADATA)
                            && !contents.containsFile(MODS_TOML)
                            && FabricModFileReader.hostProvidedClass(extracted) == null;
                    Node node = new Node(key, fileName(parent.contents()) + " > " + entryName, contents,
                            eligible, parent.depth() + 1);
                    nodes.put(key, node);
                    queue.add(node);
                } catch (Throwable t) {
                    Trace.warn("split-package: could not inspect " + entryName + " of " + parent.label()
                            + ": " + t);
                }
            }
        }
        return nodes;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private record Node(Path key, String label, JarContents contents, boolean eligible, int depth) {}

    private record Claim(Path node, String relativePath) {}

    private static byte[] read(Node node, String relativePath) {
        if (node == null) {
            return null;
        }
        try {
            return node.contents().readFile(relativePath);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fileName(JarContents contents) {
        try {
            Path path = contents.getPrimaryPath();
            return path == null || path.getFileName() == null ? "<unknown>"
                    : path.getFileName().toString();
        } catch (Throwable t) {
            return "<unknown>";
        }
    }

    /** Names every claimant of a package, each with the number of classes it had in that package. */
    private static List<String> claimantsOf(Map<Path, Set<String>> perNode,
            Map<Path, String> moduleNames, Map<Path, Node> nodes) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<Path, Set<String>> entry : perNode.entrySet()) {
            out.add(moduleNames.getOrDefault(entry.getKey(), nodes.get(entry.getKey()).label())
                    + "(" + entry.getValue().size() + ")");
        }
        return out;
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    static String elide(List<String> names) {
        if (names.size() <= MAX_NAMED_CLASSES) {
            return names.toString();
        }
        return names.subList(0, MAX_NAMED_CLASSES) + " and "
                + (names.size() - MAX_NAMED_CLASSES) + " more";
    }

    /** The head of a list, so a 400-class package cannot print a 400-name line. */
    private static List<String> cap(List<String> names) {
        return names.size() <= MAX_NAMED_CLASSES ? names : names.subList(0, MAX_NAMED_CLASSES);
    }

    @Override
    public String toString() {
        return "SplitPackagePlan(" + summary() + ")";
    }
}
