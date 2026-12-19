package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import dev.forbric.platform.neoforge.fabric.transform.AwTranslationException;
import net.neoforged.fml.jarcontents.CompositeJarContents;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.readers.JarModsDotTomlModFileReader;
import net.neoforged.neoforgespi.language.IModInfo;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileReader;
import net.neoforged.neoforgespi.locating.IOrderedProvider;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/**
 * Turns a Fabric mod jar - and every nested jar inside it - into a first-class FML {@link ModFile}
 * at discovery time.
 *
 * <h2>Why discovery time is the only place this can happen</h2>
 * FML only does these three things for objects it recognised during discovery:
 * <ol>
 *   <li>it registers {@code [[mixins]]} from the mod's {@code neoforge.mods.toml} in
 *       {@code MixinFacade.addMixins}, which calls {@code Mixins.addConfiguration(...)}
 *       <em>before</em> the transforming classloader has transformed anything;</li>
 *   <li>it applies access transformers from {@code modFile.getAccessTransformers()} while
 *       building the class-processor set, i.e. before the transforming classloader exists;</li>
 *   <li>it puts the mod's {@code JarContents} into a JPMS module of the game layer.</li>
 * </ol>
 * A {@code @Mod} "sidecar" reachable only through a private {@code URLClassLoader} can do
 * none of these, which is why this reader synthesises a real FML mod file instead of
 * shipping a companion mod.
 *
 * <h2>What the overlay is, and the one thing that must be true about it</h2>
 * The overlay is <strong>not</strong> a hand-written {@link JarContents} implementation.
 * It is a {@link CompositeJarContents} built as {@code [originalJar, synthesisedDirectory]}.
 * This is not a style preference: {@code FMLLoader.getBasePaths} is an exhaustive type switch
 * over FML's own four {@code JarContents} classes with a
 * {@code default -> throw new IllegalStateException("Don't know how to handle " + contents)}
 * arm, and it runs for every game-content mod file from
 * {@code buildTransformingLoader -> maskContentAlreadyOnClasspath}. See
 * {@link OverlayJarContents} for the negative control that demonstrates the failure.
 *
 * <h2>Nested jars (JiJ) are mods, and they go through this same path</h2>
 * Fabric's {@code META-INF/jars/*.jar} entries (and NeoForge's {@code META-INF/jarjar/*.jar}) are
 * each a real mod with their own {@code fabric.mod.json}, entrypoints, mixins and dependencies. The
 * reader therefore <strong>recurses</strong>: for every nested jar it extracts the jar to the
 * content-addressed cache (the same layout the runtime uses, see {@link NestedJarExtractor}),
 * parses its metadata, and runs it through exactly the code below - the same overlay, the same
 * synthesised {@code neoforge.mods.toml}, the same bridge mixin config emitted first, the same JPMS
 * descriptor probe. The resulting mod files are handed to {@link FabricNestedJarLocator} through
 * {@link NestedModRegistry}, because a reader can only return one mod file and never sees the
 * discovery pipeline.
 *
 * <p>This is what closes the {@code net.fabricmc.fabric.impl.*} class-not-found failure recorded in
 * {@code JE26.2-lifecycle-interface-map.md} section 7.1.9(E): Fabric API's implementation classes
 * must be supplied by the <em>game layer</em>, and they only are once those nested jars are mods.
 * The {@code net.fabricmc.} never-shadow rule in {@code FabricModClassLoader} then stops mattering
 * instead of being worked around.
 *
 * <h2>Failure policy</h2>
 * <ul>
 *   <li>A jar without {@code fabric.mod.json} is not ours and returns {@code null} (that is the SPI
 *       contract, not a silent skip).</li>
 *   <li>A jar <em>with</em> {@code fabric.mod.json} is ours, and anything that then goes wrong while
 *       converting <b>that</b> jar propagates out of {@link #read}: {@code ModDiscoverer} turns a
 *       thrown exception into an ERROR discovery issue and the launch fails. That is deliberate for
 *       the jar FML asked about.</li>
 *   <li>A <em>nested</em> jar is different: its failure must not take the host down, so each one is
 *       converted inside a {@code catch (Throwable)} that logs {@code jij-skip} with the reason,
 *       excludes it from the parent's dependency mapping (so the parent never declares a
 *       {@code required} dependency that will not be satisfied) and continues with the next one.
 *       This mirrors {@code FabricModDiscovery}'s {@code Skipped} policy for the Fabric runtime's
 *       own view of the same jars.</li>
 * </ul>
 */
public final class FabricModFileReader implements IModFileReader {

    private static final Object AT_MERGE_LOCK = new Object();
    private static final Map<String, String> AT_TARGET_MODIFIER = new LinkedHashMap<>();
    private static final List<Path> AT_FILES = new ArrayList<>();
    /**
     * How many conversions of one extracted nested jar this launch has already built a primary copy
     * for. The copy's name is derived from the source jar, so two conversions of the same nested
     * jar (it is content-addressed and shared by every parent that bundles it) would otherwise
     * target the same {@code .forbric.jar}; the first one is opened by FML and the second one then
     * cannot replace it on Windows. The ordinal makes every conversion's copy a distinct file.
     */
    private static final Map<Path, java.util.concurrent.atomic.AtomicInteger> PRIMARY_COPY_ORDINAL =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final String FABRIC_METADATA = "fabric.mod.json";
    private static final String MODS_TOML = "META-INF/neoforge.mods.toml";

    /**
     * What {@code getResourceAsStream("/version.json")} answers: the {@code fabricloader} version this platform
     * stands in for. Fabric Loader publishes this file at its jar root and some mods gate behaviour on it.
     */
    private static final String FABRIC_LOADER_VERSION_JSON = """
            {
              "version": "0.18.4",
              "stable": true
            }""";
    /** The older Forge spelling; a jar carrying it is a NeoForge-side artifact too. */
    private static final String LEGACY_MODS_TOML = "META-INF/mods.toml";
    private static final String ACCESS_TRANSFORMER = "META-INF/accesstransformer.cfg";

    /** {@code composite} (supported) or {@code custom} (negative control). */
    private static final String PROP_OVERLAY = "forbric.bootstrap.overlay";
    /** Whether to also synthesise the (empty) access transformer file. */
    private static final String PROP_AT_SEAM = "forbric.bootstrap.accessTransformerSeam";
    /** Whether to generate the per-mod game-layer dispatcher class. */
    private static final String PROP_DISPATCHER = "forbric.bootstrap.dispatcher";
    /** Whether nested jars are promoted to mods; {@code false} restores the wave-1 flattening. */
    private static final String PROP_JIJ = "forbric.bootstrap.nestedJars";
    /** Whether this reader fills {@link MixinLayoutIndex} for {@link MixinLayoutPreflight}. */
    private static final String PROP_MIXIN_PREFLIGHT = "forbric.bootstrap.mixinLayoutIndex";
    /** Whether the overload rule's repair half is applied: {@code -Dforbric.bootstrap.mixinRepair=true}. */
    private static final String PROP_MIXIN_REPAIR = MixinSelectorRepair.PROP;

    @Override
    public int getPriority() {
        // A multi-loader jar carries both fabric.mod.json and neoforge.mods.toml. If FML's own
        // reader wins the race first, the jar's NeoForge entrypoint is constructed and the Fabric
        // entrypoint/mixins are never exposed. Claim the jar before it when Fabric metadata exists.
        return IOrderedProvider.HIGHEST_SYSTEM_PRIORITY;
    }

    private static volatile boolean shadowPrescanned;

    /**
     * Builds the shadow map BEFORE any jar is converted.
     *
     * <p>Without this, the map only fills when the API-providing jar is converted, so a caller converted earlier
     * keeps the pre-relocation descriptor and fails with {@code NoSuchMethodError} naming the old signature -
     * measured 2026-11-21 on cropsloverain. The pre-scan reads only jar entry names and {@code fabric.mod.json}
     * ids, so it needs no class loading and costs one directory listing.
     */
    private static synchronized void prescanShadowMap() {
        if (shadowPrescanned) {
            return;
        }
        shadowPrescanned = true;

        try {
            var gameDir = GameDirectory.resolve();

            if (gameDir == null) {
                return;
            }
            java.nio.file.Path mods = gameDir.resolve("mods");

            if (!Files.isDirectory(mods)) {
                return;
            }

            java.util.Set<String> host = HostProvidedPackages.get();
            int jars = 0;
            int mapped = 0;

            try (var stream = Files.list(mods)) {
                for (java.nio.file.Path jarPath : (Iterable<java.nio.file.Path>) stream::iterator) {
                    if (!jarPath.getFileName().toString().endsWith(".jar")) {
                        continue;
                    }
                    jars++;

                    try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jarPath.toFile())) {
                        java.util.Set<String> classNames = new java.util.TreeSet<>();
                        java.util.Set<String> movePackages = new java.util.TreeSet<>();
                        boolean shipsLoaderPackage = false;

                        for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                            String entry = entries.nextElement().getName();

                            if (!entry.endsWith(".class") || entry.startsWith("META-INF/")) {
                                continue;
                            }
                            String internal = entry.substring(0, entry.length() - ".class".length());
                            int slash = internal.lastIndexOf('/');

                            if (slash <= 0) {
                                continue;
                            }
                            classNames.add(internal);

                            String dotted = internal.substring(0, slash).replace('/', '.');

                            if (HostProvidedPackages.isLoaderPackage(dotted)) {
                                shipsLoaderPackage = true;
                            }

                            // Pre-scan uses the same rule as the relocation pass: the whole host API tree moves.
                            if (shipsLoaderPackage || PackageRelocator.isHostApiNamespace(internal)) {
                                movePackages.add(internal.substring(0, slash));
                            }
                        }

                        if (!shipsLoaderPackage || classNames.isEmpty()) {
                            continue;
                        }

                        String modId = fabricIdOf(zip, jarPath);
                        var plan = PackageRelocator.plan(classNames, movePackages,
                                "forbric/shadow/" + modId.replace('-', '_'));

                        if (!plan.isEmpty()) {
                            ShadowRelocation.register(plan);
                            mapped += plan.size();
                        }
                    } catch (Throwable t) {
                        Trace.warn("  shadow-prescan: could not read " + jarPath.getFileName() + " (" + t + ")");
                    }
                }
            }

            if (mapped > 0) {
                Trace.info("  shadow-prescan: " + mapped + " class(es) across " + jars + " jar(s) will be relocated"
                        + " before conversion starts");
            }
        } catch (Throwable t) {
            Trace.warn("  shadow-prescan failed (" + t + "); callers converted before their provider keep the"
                    + " pre-relocation descriptors");
        }
    }

    /** The mod id a jar declares, or its file name when the metadata cannot be read. Used only for the shadow path. */
    private static String fabricIdOf(java.util.zip.ZipFile zip, java.nio.file.Path jarPath) {
        var entry = zip.getEntry("fabric.mod.json");

        if (entry != null) {
            try (var in = zip.getInputStream(entry)) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                var matcher = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(text);

                if (matcher.find()) {
                    return matcher.group(1);
                }
            } catch (Throwable ignored) {
                // fall through to the file name
            }
        }

        String name = jarPath.getFileName().toString();

        return name.endsWith(".jar") ? name.substring(0, name.length() - ".jar".length()) : name;
    }

    public IModFile read(JarContents jar, ModFileDiscoveryAttributes attributes) {
        // Last-known-stage evidence for the fatal-startup record. A failure inside this method is
        // exactly the case where FML reports "not a valid mod file" and the record would otherwise
        // have no idea WHICH jar was being converted.
        StartupStage.enter("mod-discovery", describe(jar));
        prescanShadowMap();

        byte[] raw;
        try {
            raw = jar.readFile(FABRIC_METADATA);
        } catch (IOException e) {
            // We cannot even tell whether this is a Fabric mod; do not claim it.
            Trace.warn("could not read " + FABRIC_METADATA + " from " + jar + ": " + e);
            return null;
        }

        if (raw == null) {
            return null; // Not a Fabric mod. Not our business.
        }

        // SNIFFED, 2026-11-20: a "universal" jar (controlify, zoomify, lambdynamiclights, ...) carries
        // both fabric.mod.json and a NeoForge mod file because its author promises it works on both
        // loaders. Which side can actually run on THIS host is decided from metadata alone:
        //
        //   * the NeoForge side needs a language provider. javafml always exists; anything else (zoomify
        //     declares klf) is a provider this host does not have, and FML makes that a launch-wide
        //     ModLoadingException rather than one broken mod. MEASURED on Fabulously Optimized.
        //   * if the NeoForge side can run, it owns the jar (policy A): the mod's own NeoForge
        //     initializer runs and its platform abstraction is set up by the branch its author wrote
        //     for this host. Claiming it here instead ran controlify's Fabric entrypoint against a null
        //     PlatformMainUtilImpl (measured).
        //   * if it cannot, the jar is ours and goes down the Fabric path, which is the only side left.
        //
        // No mod name is consulted: only the declared modLoader string.
        if (jar.containsFile(MODS_TOML) || jar.containsFile(LEGACY_MODS_TOML)) {
            String neoLoader = readModLoader(jar);
            String notClosed = neoSideNotClosed(jar);
            if ("javafml".equals(neoLoader) && notClosed == null) {
                Trace.info(describe(jar) + " is universal (both metadata files) and its NeoForge side is "
                        + "closed (modLoader=javafml, every declared mixin class present), so FML owns it");
                return null;
            }
            Trace.info(describe(jar) + " carries NeoForge metadata that cannot run here ("
                    + (notClosed != null ? notClosed : "modLoader=" + (neoLoader == null ? "<absent>" : neoLoader))
                    + "); taking the Fabric side");
        }

        // ---- From here on the jar is OURS, and every failure is fatal on purpose. ----
        // A multi-loader jar may carry both fabric.mod.json and META-INF/neoforge.mods.toml.
        // Forbric must still expose its Fabric entrypoints/mixins; the overlay below shadows the
        // NeoForge metadata so FML does not also load the jar's NeoForge entrypoint.
        // (The dual-manifest case is handled above: such a jar is left to FML entirely.)
        // Decide package ownership across this mod's WHOLE promoted nested-jar tree before anything in
        // it is converted. This cannot be deferred to the parent: a nested module's contents are frozen
        // the moment its ModFile is constructed, so the parent can no longer change what a child's
        // module descriptor will say. SplitPackagePlan documents why an overlapping package is a hard
        // FML/JPMS constraint rather than an artefact of this promotion path, and why the owner it
        // chooses is the top-level module.
        SplitPackagePlan plan = SplitPackagePlan.forTree(jar, nestedJarCacheDirectory());

        // A claim that fails inside this method becomes, one layer up, FML's
        // "File <path> is not a valid mod file" - a line that names the file but neither the reason nor the
        // frame. Measured 2026-11-20: automodpack 4.0.6 (a Fabric jar declaring `languageAdapters`) produced
        // exactly that line and NOT ONE line of ours, so there was nothing to attribute it to. Reporting the
        // throwable here and rethrowing keeps FML's own handling intact while making the failure attributable
        // to this jar and this frame.
        try {
            StartupStage.enter("conversion", describe(jar));
            return convert(jar, raw, attributes, 0, plan, null).modFile();
        } catch (Throwable t) {
            Trace.error("claim failed for " + describe(jar)
                    + " - FML will report this file as 'not a valid mod file'", t);
            throw t;
        }
    }

    /** {@code <gameDir>/forbric-fabric-jij}, the same content-addressed cache the extractor uses. */
    private static Path nestedJarCacheDirectory() {
        var gameDir = GameDirectory.resolve();
        return gameDir == null ? null : gameDir.resolve(NestedJarExtractor.CACHE_DIRECTORY_NAME);
    }

    // ------------------------------------------------------------------
    // Conversion
    // ------------------------------------------------------------------

    /**
     * A converted jar: the FML mod file plus everything the caller needs to describe it and to map
     * its dependencies.
     *
     * @param fabric   the parsed {@code fabric.mod.json}
     * @param toml     the synthesiser, which knows the sanitised FML mod id and version actually used
     * @param provided every Fabric mod id supplied by a nested jar anywhere below this one, so that
     *                 a {@code depends} entry can be recognised as a dependency on a real mod
     */
    private record Converted(IModFile modFile, FabricModJson fabric, ModsToml toml,
            Map<String, ModsToml.ProvidedByNested> provided,
            // Contents paths this module had to stop serving because another module owns the package.
            java.util.Set<String> maskedPaths) {}

    /** A nested jar that was successfully converted, together with its entry name in the parent. */
    private record Nested(String entry, Converted converted) {}

    private Converted convert(JarContents jar, byte[] rawMetadata, ModFileDiscoveryAttributes attributes,
            int depth, SplitPackagePlan plan, java.nio.file.Path extractedJar) {
        var source = describe(jar);
        StartupStage.enter("conversion", source);
        Trace.info("=== claimed " + source + " (" + rawMetadata.length + " bytes of " + FABRIC_METADATA
                + ", nesting depth " + depth + ")");

        var fabric = FabricModJson.parse(rawMetadata, source);

        // ---- nested jars FIRST -------------------------------------------------------------
        // Not a stylistic choice: a nested jar only counts as a provider of a dependency if it was
        // actually converted into a mod file, and the parent's TOML has to be written after that is
        // known. Rendering first and hoping the conversion succeeds afterwards is exactly how a
        // dangling "required" dependency - and therefore an aborted launch - gets created.
        var nested = prepareNestedJars(jar, source, attributes, depth, plan);
        Map<String, ModsToml.ProvidedByNested> provided = new LinkedHashMap<>();
        for (Nested child : nested) {
            var c = child.converted();
            provided.put(c.fabric().id(),
                    new ModsToml.ProvidedByNested(c.fabric().id(), c.toml().fmlModId(), c.toml().fmlVersion()));
        }
        for (Nested child : nested) {
            child.converted().provided().forEach(provided::putIfAbsent);
        }

        var toml = new ModsToml(fabric, provided);
        for (var note : toml.notes()) {
            Trace.info("  toml: " + note);
        }
        Trace.info("  fabric id=" + fabric.id()
                + " version=" + fabric.version()
                + " env=" + fabric.environment()
                + " license=" + fabric.license()
                + " entrypoints=" + fabric.entrypoints().keySet()
                + " mixins=" + fabric.mixins()
                + " accessWidener=" + fabric.accessWidener()
                + " nestedMods=" + provided.keySet());

        boolean accessTransformerSeam = flag(PROP_AT_SEAM, true);
        boolean generateDispatcher = flag(PROP_DISPATCHER, true);
        var overlayMode = System.getProperty(PROP_OVERLAY, "composite").toLowerCase(Locale.ROOT);

        var accessTransformerText = buildAccessTransformer(jar, fabric, source, accessTransformerSeam);

        var tomlText = toml.render(accessTransformerText != null);

        // What this module owes and what it must not serve, decided for the whole tree up front.
        // Both are keyed by the jar's own primary path, which is what the plan walked.
        var jarKey = SplitPackagePlan.key(jar.getPrimaryPath());
        var maskedPaths = new java.util.ArrayList<>(plan.maskedFor(jarKey));
        var providedClasses = plan.providedFor(jarKey);

        // A mod that bundles a library the HOST already provides collides in the module layer even though it has
        // no sibling to collide with: automatic modules export every package they contain, and the host's own
        // jarjar module exports the same one. Measured 2026-11-20 on Fresh & Smooth:
        //   ResolutionException: Modules mixinextras.neoforge and mixinextras export package
        //   com.llamalad7.mixinextras.transformer
        // The repair masks this mod's copies and serves nothing, because the host serves them.
        // The guard is deliberate and strict: masking is applied only when EVERY package this jar provides is
        // host-owned. A partially overlapping library would lose the classes only it provides, and that failure
        // would surface at a use site instead of here - the worst shape there is.
        // A jar that declares custom.forbric:native IS one of this platform's own module implementations. Its
        // packages are the ones other jars should be masked against, so it must REGISTER them - but it must never
        // have its own classes masked, or its own mixins become unfindable. Measured 2026-11-21 on Vanilla
        // Perfected: the host rule masked fabric-advancement-api-v1 (12 paths), fabric-serialization-api-v1 and
        // others, and the client died with
        //   Mixin prepare for mod fabric_serialization_api_v1 failed preparing TagValueInputMixin
        //   InvalidMixinException: The specified mixin '...TagValueInputMixin' was not found
        // even though the jar contains that class.
        boolean forbricNativeModule = new String(rawMetadata, StandardCharsets.UTF_8).contains("\"forbric:native\"");

        var hostMask = forbricNativeModule ? null : hostCoveredClasses(jar, source, fabric.id());

        if (hostMask != null && !hostMask.masked().isEmpty()) {
            maskedPaths.addAll(hostMask.masked());
            Trace.warn("  host-module: every package this jar provides is already provided by the host"
                    + " (see HOST-PACKAGES); masking " + hostMask.masked().size() + " class path(s) so the module"
                    + " layer keeps exactly one exporter per package. The host's copy is what the game will use.");
        } else if (forbricNativeModule) {
            Trace.info("  host-module: " + source + " is a native Forbric module; its classes are never masked");
        }

        var crossMod = depth == 0 ? crossModMaskedClasses(jar, source, forbricNativeModule) : null;

        if (crossMod != null) {
            maskedPaths.addAll(crossMod);
        }

        if (!maskedPaths.isEmpty() || !providedClasses.isEmpty()) {
            Trace.info("  split-package: masking " + maskedPaths.size() + " path(s) from this module and"
                    + " serving " + providedClasses.size() + " class(es) on behalf of a sibling module");
        }

        var overlayDir = writeOverlay(jar, fabric, toml, tomlText, accessTransformerText, generateDispatcher,
                providedClasses, source, extractedJar);

        // A converted nested module owns no package another module took, but its classes may have been
        // rewritten into this overlay (hook disable, annotation-shape normalisation, capture pinning).
        // If a sibling later serves those classes on its behalf, it must serve THESE bytes, not the
        // pre-conversion tree-walk copy; publish them for SplitPackagePlan.providedFor. See the
        // providedFrom/finalBytes note there.
        if (extractedJar != null && !maskedPaths.isEmpty()) {
            plan.recordFinal(jarKey, finalOverlayBytes(jar, overlayDir, maskedPaths));
        }

        // Relocated classes are written AFTER the overlay exists, and before it is opened below. They are new
        // paths for classes that moved plus rewritten bytes for the jar's own classes that referenced them.
        java.util.Map<String, byte[]> overlayExtras = new java.util.LinkedHashMap<>();

        if (hostMask != null) {
            overlayExtras.putAll(hostMask.relocated());
        } else if (!forbricNativeModule) {
            // A jar that is not itself an emulation jar may still CALL one (armorstatues calls
            // ConfigRegistry.register with the pre-relocation descriptor). Applying the launch-wide shadow map
            // to its references makes both sides describe the same types again.
            //
            // Native Forbric modules are EXCLUDED: they are our own Fabric API implementation and legitimately use
            // the host's NeoForge classes. Rewriting them pointed them at another mod's shadow copy, which no module
            // exports - measured 2026-11-21: fabric-rendering-v1 failed with MixinTransformerError.
            overlayExtras.putAll(sweepShadowReferences(jar, source));
        }

        if (!overlayExtras.isEmpty()) {
            int written = 0;

            for (var entry : overlayExtras.entrySet()) {
                java.nio.file.Path target = overlayDir.resolve(entry.getKey());

                try {
                    java.nio.file.Files.createDirectories(target.getParent());
                    java.nio.file.Files.write(target, entry.getValue());
                } catch (IOException e) {
                    // Half a relocation is worse than none: a jar whose classes moved but whose callers did not
                    // would fail at the first call with a NoClassDefFoundError naming a name nobody wrote.
                    throw new IllegalStateException("Could not write relocated class " + entry.getKey()
                            + " for " + source, e);
                }
                written++;
            }

            Trace.info("  relocate: wrote " + written + " class file(s) into the overlay of " + source);
        }

        // ---- cross-module resources ----------------------------------------------------------
        // A Fabric mod may read ANOTHER mod's resource with Class.getResourceAsStream; on Fabric all
        // mods share one classpath, on FML every mod is a named module whose Class.getResource* sees
        // only itself. The call sites are rewritten to a per-mod helper that keeps the original
        // lookup first and otherwise scans the launch's jar list. Native Forbric modules are left
        // alone: they are the host side of this bridge and are not Fabric mods whose call sites
        // need translating. See CrossModResourceCalls for the bytecode rule and its safety.
        String resourceHelper = CrossModResourceCalls.helperInternalName(fabric.id());

        if (CrossModResourceCalls.enabled() && !forbricNativeModule) {
            try {
                int helperBytes = CrossModResourceCalls.writeHelper(overlayDir, resourceHelper);
                var result = CrossModResourceCalls.rewrite(overlayDir, jar, resourceHelper, source,
                        new java.util.HashSet<>(maskedPaths));

                Trace.info("  cross-module-resources: wrote " + resourceHelper + " (" + helperBytes
                        + " bytes) and rewrote " + result.callSites() + " Class.getResource* call site(s) in "
                        + result.classes() + " class(es) of " + source);
            } catch (Throwable t) {
                // A mod whose call sites stay unrewritten behaves exactly as before this mechanism:
                // cross-module lookups fail, everything else works. Do not take the launch down.
                Trace.warn("  cross-module-resources: rewrite skipped for " + source + " (" + t + ")");
            }
        }

        JarContents overlayContents;
        try {
            overlayContents = JarContents.ofPath(overlayDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to open synthesised overlay directory " + overlayDir, e);
        }

        // FML derives a module's class source from the composite's primary path, so an overlay held
        // only as a later delegate never reaches the class bytes (measured on nested jars). Give a
        // nested jar a patched copy as the primary delegate: its bytes already contain the overlay.
        JarContents primaryJar = jar;
        if (extractedJar != null) {
            try {
                // One primary copy PER CONVERSION, named after this conversion's overlay directory
                // AND the conversion's ordinal. A single shared `<jar>.forbric.jar` is opened by
                // FML for the first parent that converts the nested jar, and Windows then refuses
                // the replace that a later parent's mask needs. Measured 2026-12-05 on polymania:
                // polyfactory's plan masked eu.pb4.mapcanvas.* in both nested copies, but
                // cc-tweaked-polymer-patch had already built the shared copy and FML held it open,
                // so every later mask was lost ("could not build patched copy ... another program
                // is using this file") and the layer failed with "Modules map_canvas_api and
                // polyfactory export package eu.pb4.mapcanvas.impl.font". FabricNestedJarLocator
                // then chooses, among the copies of one mod id, the highest version and (for equal
                // versions) the largest mask, then the first prepared candidate.
                //
                // Measured 2026-12-19: the overlay directory name is derived from the SOURCE jar
                // path, so the same nested jar converted from several parents produced the SAME
                // destination name; 19 of the 168 conversions then failed with the destination
                // locked by the earlier conversion's FML handle (11 libraries; for transition the
                // chosen module's primary was the unpatched original and its three annotation-
                // normalised mixin classes were shadowed). An ordinal per (source jar) gives every
                // conversion its own primary; the first keeps the historical name so leftovers
                // from an earlier launch are still replaced in place.
                Path sourceKey = extractedJar.toAbsolutePath().normalize();
                int ordinal = PRIMARY_COPY_ORDINAL
                        .computeIfAbsent(sourceKey, k -> new java.util.concurrent.atomic.AtomicInteger())
                        .incrementAndGet();
                String copyName = extractedJar.getFileName() + "." + overlayDir.getFileName()
                        + (ordinal == 1 ? "" : "." + ordinal) + ".forbric.jar";
                var patched = extractedJar.getParent().resolve(copyName);
                if (NestedJarExtractor.copyWithOverlay(extractedJar, overlayDir, patched,
                        new java.util.HashSet<>(maskedPaths))) {
                    primaryJar = JarContents.ofPath(patched);
                    Trace.info("  nested-overlay: module primary is " + patched
                            + " (withheld " + maskedPaths.size() + " masked path(s) from it)");
                }
            } catch (Throwable t) {
                Trace.warn("nested-overlay: could not build patched primary (" + t + ")");
            }
        }
        JarContents combined = switch (overlayMode) {
            case "composite" -> maskedPaths.isEmpty()
                    // No mask: the plain two-delegate composite this path has always produced.
                    ? new CompositeJarContents(List.of(primaryJar, overlayContents))
                    // The mask is FML's own per-delegate PathFilter, not a hand-written JarContents:
                    // FMLLoader.getBasePaths is an exhaustive switch over FML's four concrete JarContents
                    // types and throws "Don't know how to handle ..." for anything else, while a filtered
                    // CompositeJarContents is recursed into with ignoreFilter=true.
                    //
                    // The SAME filter is applied to BOTH delegates. A mask is a statement about the
                    // module, not about one of its content sources: "this module must stop serving
                    // these paths". Applying it only to the primary left every masked class that this
                    // module's own overlay also contains (a mixin class rewritten by a repair or a
                    // disable in writeOverlay) served again through the second delegate, so the
                    // module's descriptor still exported the package. MEASURED 2026-12-05 on
                    // my-biome-is-so-beautiful: SplitPackagePlan moved
                    // com.ji.afkcinematic.mixin to the top-level module and masked all 32 of its
                    // classes from the four nested copies, but the nested overlay held rewritten
                    // copies of 26 of them, and the layer failed with
                    //   ResolutionException: Modules ji_afk_cinematic_group and ji_afk_cinematic
                    //   export package com.ji.afkcinematic.mixin to module fabric_recipe_api_v1
                    // FML derives the exported package set from the composite's whole visitContent
                    // (ModuleDescriptorFactory.scanAutomaticModule), so both delegates must be filtered
                    // for the mask to be true of the module. Non-class overlay entries (the synthesised
                    // mods.toml, mixin configs, AT, dispatcher) are never in maskedPaths - that set is
                    // built from ".class" entries only - so they are unaffected.
                    : new CompositeJarContents(List.of(primaryJar, overlayContents),
                            Arrays.<JarContents.PathFilter>asList(
                                    p -> !maskedPaths.contains(p), p -> !maskedPaths.contains(p)));
            case "custom" -> new OverlayJarContents(primaryJar, overlayContents);
            default -> throw new IllegalArgumentException(
                    "Unknown -D" + PROP_OVERLAY + "='" + overlayMode + "' (expected 'composite' or 'custom')");
        };
        Trace.info("  overlay=" + overlayMode + " -> " + combined.getClass().getName()
                + " primaryPath=" + combined.getPrimaryPath()
                + " contentRoots=" + combined.getContentRoots());

        IModFile modFile;
        try {
            modFile = JarModsDotTomlModFileReader.createModFile(combined, attributes.withReader(this));
        } catch (RuntimeException | Error e) {
            Trace.error("createModFile FAILED for " + source, e);
            throw e;
        }
        if (modFile == null) {
            throw new IllegalStateException(
                    "JarModsDotTomlModFileReader.createModFile returned null even though the overlay serves "
                            + MODS_TOML + " for " + source);
        }

        Trace.info("  createModFile OK: id=" + modFile.getId()
                + " type=" + modFile.getType()
                + " filePath=" + modFile.getFilePath()
                + " mods=" + modFile.getModInfos().stream().map(IModInfo::getModId).toList());

        // Build the JPMS descriptor eagerly. FMLLoader would build it later in a parallel
        // stream with no per-file context; doing it here means a failure names this jar and
        // this stack frame instead of surfacing as an anonymous parallel-worker throwable.
        // For a nested jar it is also the last step that can reject it, and it rejects it while the
        // failure is still attributable and still as isolated as a nested jar deserves.
        probeModuleDescriptor(modFile, source);

        // ---- record what this jar's mixins will be applied to -------------------------------
        // Additive and side-effect free: it fills the static index MixinLayoutPreflight reads
        // before Mixin runs, so a Fabric injector that NeoForge's patches displaced is named
        // instead of surfacing as "failed injection check, (0/1) succeeded". A failure to index
        // is logged and counted, never fatal -- see MixinLayoutIndex.index.
        if (flag(PROP_MIXIN_PREFLIGHT, true)) {
            MixinLayoutIndex.index(jar, source, fabric.id(), fabric.mixins(), clientSide());
        }

        // ---- hand the nested mod files to the dependency locator ----------------------------
        // Their parent attribute can only be set now, because the parent mod file did not exist
        // while they were being converted.
        for (Nested child : nested) {
            IModFile childModFile = child.converted().modFile();
            if (childModFile instanceof ModFile childModFileImpl) {
                childModFileImpl.setDiscoveryAttributes(
                        childModFile.getDiscoveryAttributes().withParent(modFile));
            }
            Trace.info("  jij prepared " + child.entry() + " -> " + childModFile.getId()
                    + " (" + childModFile.getFilePath().getFileName() + ")");
            NestedModRegistry.register(modFile.getFilePath(), childModFile, child.converted().maskedPaths());
        }

        return new Converted(modFile, fabric, toml, provided, java.util.Set.copyOf(maskedPaths));
    }

    // ------------------------------------------------------------------
    // Nested jars
    // ------------------------------------------------------------------

    /**
     * Extracts and converts every nested jar of {@code jar}, recursively.
     *
     * <p>A nested jar that cannot be converted is logged and skipped. It is deliberately absent from
     * the returned list, which is what keeps it out of the parent's {@code required} dependencies.
     */
    private List<Nested> prepareNestedJars(JarContents jar, String parentSource,
            ModFileDiscoveryAttributes attributes, int depth, SplitPackagePlan plan) {
        List<String> entries;
        try {
            entries = NestedJarExtractor.listNestedJarEntries(jar);
        } catch (Throwable t) {
            Trace.warn("jij: could not enumerate nested jars of " + parentSource + ": " + t);
            return List.of();
        }
        if (entries.isEmpty()) {
            return List.of();
        }
        Path parentPath = jar.getPrimaryPath();

        if (!flag(PROP_JIJ, true)) {
            Trace.warn("jij: nested jar promotion is disabled by -D" + PROP_JIJ + "=false; "
                    + entries.size() + " nested jar(s) of " + parentSource + " stay plain classpath jars");
            NestedModRegistry.recordOutcome(parentPath, new NestedModRegistry.Outcome(
                    parentSource, entries.size(), 0, 0, "disabled by -D" + PROP_JIJ + "=false"));
            return List.of();
        }
        if (depth >= NestedJarExtractor.DEFAULT_MAX_DEPTH) {
            Trace.warn("jij-skip depth limit " + NestedJarExtractor.DEFAULT_MAX_DEPTH + " reached at "
                    + parentSource + "; " + entries.size() + " nested jar(s) not promoted (reported, not"
                    + " silently treated as loaded)");
            NestedModRegistry.recordOutcome(parentPath, new NestedModRegistry.Outcome(
                    parentSource, entries.size(), 0, 0, "depth limit " + NestedJarExtractor.DEFAULT_MAX_DEPTH));
            return List.of();
        }

        Path gameDir = GameDirectory.resolve();
        if (gameDir == null) {
            // Cannot extract, so the nested jars cannot become mods. Loud, not silent.
            Trace.error("jij-skip: the game directory could not be resolved, so the " + entries.size()
                    + " nested jar(s) of " + parentSource + " cannot be extracted and will NOT become mods");
            NestedModRegistry.recordOutcome(parentPath, new NestedModRegistry.Outcome(
                    parentSource, entries.size(), 0, entries.size(), "game directory unresolved"));
            return List.of();
        }
        Path cacheDir = gameDir.resolve(NestedJarExtractor.CACHE_DIRECTORY_NAME);

        List<Nested> converted = new ArrayList<>();
        Set<Path> alreadyConverted = new LinkedHashSet<>();
        int failed = 0;
        for (String entry : entries) {
            try {
                byte[] bytes = NestedJarExtractor.readEntry(jar, entry);
                if (bytes == null) {
                    failed++;
                    Trace.warn("jij-skip: " + entry + " of " + parentSource
                            + " could not be read back from the jar");
                    continue;
                }
                Path extracted = NestedJarExtractor.extract(cacheDir, bytes, entry);
                if (!alreadyConverted.add(extracted.toAbsolutePath().normalize())) {
                    Trace.info("jij: " + entry + " of " + parentSource
                            + " is byte-identical to an earlier nested jar; not converted twice");
                    continue;
                }

                JarContents nestedContents = JarContents.ofPath(extracted);
                Converted child = convertNested(extracted, nestedContents, entry, parentSource, attributes,
                        depth, plan);
                if (child == null) {
                    continue;
                }
                converted.add(new Nested(entry, child));
            } catch (Throwable t) {
                failed++;
                Trace.error("jij-skip: nested jar " + entry + " of " + parentSource
                        + " failed and is NOT a mod (isolated; the host continues): " + t, t);
            }
        }

        NestedModRegistry.recordOutcome(parentPath, new NestedModRegistry.Outcome(
                parentSource, entries.size(), converted.size(), failed,
                "converted=" + converted.stream().map(n -> n.converted().fabric().id()).toList()));
        return converted;
    }

    /**
     * Converts one extracted nested jar through the same code path as a top-level mod.
     *
     * @return {@code null} if the nested jar is not a Fabric mod of ours (in which case it is left
     *         alone: the Fabric compatibility runtime already puts every extracted nested jar on the
     *         Fabric class path, so its classes remain loadable by Fabric mods - it simply does not
     *         become a mod, which is the same treatment a plain nested library jar gets today)
     */
    private Converted convertNested(Path extracted, JarContents nestedContents, String entry,
            String parentSource, ModFileDiscoveryAttributes attributes, int depth, SplitPackagePlan plan)
            throws IOException {
        byte[] raw = nestedContents.readFile(FABRIC_METADATA);
        if (raw == null) {
            nestedContents.close();
            Trace.info("jij: " + entry + " of " + parentSource + " has no " + FABRIC_METADATA
                    + "; it is not a Fabric mod, so it stays on the Fabric class path only (no game-layer"
                    + " module is created for it)");
            return null;
        }
        if (nestedContents.containsFile(MODS_TOML)) {
            Trace.info("jij: " + entry + " of " + parentSource + " declares both " + FABRIC_METADATA
                    + " and " + MODS_TOML + "; using the Fabric path and shadowing the NeoForge metadata");
        }
        String hostProvided = hostProvidedClass(extracted);
        if (hostProvided != null) {
            nestedContents.close();
            // The platform (the game layer's parent class path) already supplies these classes to
            // the host itself, so the host's own API is compiled against that copy. Promoting this
            // jar makes a game-layer module take ownership of the same package, and the two copies
            // then meet in one signature.
            //
            // MEASURED, not hypothetical: c2me bundles night-config's core/toml jars, which
            // NeoForge's own configuration API uses. With them promoted, the launch died while
            // constructing NeoForge's own mod with
            //   LinkageError: loader constraint violation ... ModConfigSpec:
            //     'void IConfigSpec.correct(com.electronwill.nightconfig.core.CommentedConfig)'
            //     ... 'app' for super interface IConfigSpec, and ... 'TRANSFORMER' ... of ModConfigSpec
            //     have different Class objects for the type CommentedConfig
            // Suppressing promotion for those two jars removes that duplicate.
            //
            // This is NOT a silent drop: the jar stays on the Fabric class path (where the Fabric
            // runtime puts every extracted nested jar), and the classes stay reachable from the game
            // layer through the platform class loader - which is exactly how the host reaches them.
            // Every skip is named, with the class that triggered it.
            Trace.warn("jij-host-provided: " + entry + " of " + parentSource
                    + " is NOT promoted to a game-layer mod: the platform already supplies these classes to"
                    + " the host's own code (first hit: " + hostProvided + "), so a second game-layer copy"
                    + " would give that type two identities and break the host interface that mentions it."
                    + " The jar stays on the Fabric class path, so Fabric mods still load these classes.");
            return null;
        }
        try {
            return convert(nestedContents, raw, attributes, depth + 1, plan, extracted);
        } catch (Throwable t) {
            try {
                nestedContents.close();
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
    }

    /**
     * The decisive probe: does the overlay survive {@code ModFile.getModuleDescriptor()}?
     *
     * <p>This is exactly what {@code FMLLoader.create} line ~360 does
     * ({@code discoveryResult.allContent().stream().parallel().forEach(ModFile::getModuleDescriptor)})
     * just before it builds the game-layer module layer. Calling it here, on the discovery
     * thread, makes the outcome attributable to a specific jar.
     */
    private void probeModuleDescriptor(IModFile modFile, String source) {
        if (!(modFile instanceof ModFile impl)) {
            Trace.warn("  " + source + " produced a non-ModFile IModFile; skipping descriptor probe");
            return;
        }
        try {
            var descriptor = impl.getModuleDescriptor();
            Trace.info("  getModuleDescriptor OK: name=" + descriptor.name()
                    + " version=" + descriptor.version().map(Object::toString).orElse("<none>")
                    + " automatic=" + descriptor.isAutomatic()
                    + " packages=" + descriptor.packages().size()
                    + " services=" + descriptor.provides().size());
        } catch (Throwable t) {
            Trace.error("  getModuleDescriptor FAILED for " + source, t);
            throw t;
        }
    }

    // ------------------------------------------------------------------
    // Overlay construction
    // ------------------------------------------------------------------

    /**
     * FML's AT parser rejects two files that widen the same target with different final-state
     * modifiers. Fabric wideners are authored independently, so a real pack routinely contains
     * both {@code public} and {@code public-f} (or {@code protected-f}) for one member. Merge all
     * generated AT files into one deterministic, strongest-permissive line per target. This is a
     * generic conflict resolution pass keyed only by the AT target text; no mod id is involved.
     */
    private static void consolidateAccessTransformers(Path newest, String text) {
        synchronized (AT_MERGE_LOCK) {
            if (!AT_FILES.contains(newest)) {
                AT_FILES.add(newest);
            }
            for (String raw : text.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split("\\s+");
                if (parts.length < 2) {
                    continue;
                }
                String target = String.join(" ", Arrays.copyOfRange(parts, 1, parts.length));
                AT_TARGET_MODIFIER.merge(target, parts[0], FabricModFileReader::mergeAtModifier);
            }
            StringBuilder all = new StringBuilder(
                    "# consolidated by forbric-bootstrap from all Fabric access wideners/class tweakers\n");
            for (Map.Entry<String, String> entry : AT_TARGET_MODIFIER.entrySet()) {
                all.append(entry.getValue()).append(' ').append(entry.getKey()).append('\n');
            }
            String canonical = all.toString();
            for (int i = 0; i < AT_FILES.size(); i++) {
                String body = i == 0 ? canonical : "# consolidated; effective lines are in the first Forbric overlay\n";
                try {
                    Files.writeString(AT_FILES.get(i), body, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    Trace.warn("could not rewrite consolidated AT " + AT_FILES.get(i) + ": " + e);
                }
            }
        }
    }

    private static String mergeAtModifier(String a, String b) {
        String visibility = "private";
        boolean removeFinal = false;
        for (String modifier : new String[] {a, b}) {
            if (modifier.startsWith("public")) {
                visibility = "public";
            } else if (modifier.startsWith("protected") && !visibility.equals("public")) {
                visibility = "protected";
            }
            if (modifier.endsWith("-f")) {
                removeFinal = true;
            }
            // +f is deliberately dropped: keeping it would create a final/non-final conflict and
            // is not needed for access. A mod that truly requires finality is a named refusal.
        }
        return visibility + (removeFinal ? "-f" : "");
    }

    /**
     * Class annotations FML acts on <b>by itself</b>: it constructs {@code @Mod} classes and it
     * auto-subscribes the static handlers of {@code @EventBusSubscriber} classes.
     *
     * <p>Both are loader-specific: a Fabric mod never asks for either, and a multi-loader jar's
     * NeoForge side exists so the same jar also runs on NeoForge - not so it runs <em>in addition to</em>
     * its Fabric side. Measured 2026-12-06 on {@code Ecologics-NeoFab-26.2-2.6.5.jar}: masking only
     * {@code @Mod} left {@code samebutdifferent.ecologics.neoforge.client.EcologicsNeoForgeClient}
     * (annotated {@code @EventBusSubscriber}) discoverable, FML's {@code AutomaticEventSubscriber}
     * subscribed its {@code registerLayerDefinitions}, NeoForge's {@code layerDefinitions} map and
     * Fabric's {@code ModelLayerRegistry} then each held {@code ecologics:chest_boat/walnut#main}, and
     * {@code LayerDefinitions.createRoots} died on the duplicate key during the first resource reload.
     * The client's recovery reload fails the same way (the mod packs are still selected), so
     * {@code abortResourcePackRecovery} puts the title screen up and the quick-play request is never
     * reached.
     */
    private static final java.util.List<String> LOADER_CLASS_ANNOTATIONS = java.util.List.of(
            "Lnet/neoforged/fml/common/Mod;",
            "Lnet/minecraftforge/fml/common/Mod;",
            "Lnet/neoforged/fml/common/EventBusSubscriber;",
            "Lnet/minecraftforge/fml/common/EventBusSubscriber;",
            "Lnet/neoforged/fml/common/Mod$EventBusSubscriber;",
            "Lnet/minecraftforge/fml/common/Mod$EventBusSubscriber;");

    private static void maskLoaderSpecificModClasses(JarContents jar, Path overlayRoot) {
        try {
            jar.visitContent((path, resource) -> {
                if (!path.endsWith(".class") || path.startsWith("META-INF/") || path.startsWith("dev/forbric/dispatch/")) {
                    return;
                }
                try {
                    byte[] bytes = resource.readAllBytes();
                    org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
                    new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
                    String loaderClass = null;
                    for (var list : java.util.List.of(
                            node.visibleAnnotations == null ? java.util.List.of() : node.visibleAnnotations,
                            node.invisibleAnnotations == null ? java.util.List.of() : node.invisibleAnnotations)) {
                        for (var annotation : list) {
                            String desc = ((org.objectweb.asm.tree.AnnotationNode) annotation).desc;
                            if (LOADER_CLASS_ANNOTATIONS.contains(desc)) {
                                loaderClass = desc;
                                break;
                            }
                        }
                    }
                    if (loaderClass == null) {
                        return;
                    }
                    Path out = overlayRoot.resolve(path);
                    Files.createDirectories(out.getParent());
                    org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
                    writer.visit(org.objectweb.asm.Opcodes.V21, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                            node.name, null, "java/lang/Object", null);
                    writer.visitEnd();
                    Files.write(out, writer.toByteArray());
                    Trace.info("  masked loader-specific " + loaderClass + " class " + path
                            + " from the FML scan (this jar is loaded as a Fabric mod)");
                } catch (Throwable t) {
                    Trace.warn("  could not inspect loader-specific class " + path + ": " + t);
                }
            });
        } catch (Throwable t) {
            Trace.warn("  could not scan for loader-specific classes: " + t);
        }
    }

    /**
     * Drops service-provider lines whose target class is not in the jar, by writing a corrected copy into the
     * overlay.
     *
     * <p>A shaded jar can leave {@code META-INF/services/...} entries naming classes that were relocated or
     * removed. Fabric never reads these files, so such a jar runs on Fabric; JPMS does read them, and
     * {@code ModuleDescriptorFactory.parseServiceFile} rejects the whole file with
     * {@code InvalidModuleDescriptorException: Service provider file X contains service that is not in this Jar}.
     * That exception used to escape from the descriptor probe and turn a perfectly loadable mod into FML's
     * "File ... is not a valid mod file" (measured 2026-11-20 on automodpack 4.0.6, whose shaded
     * {@code java.security.Provider} names {@code amp_libs.org.bouncycastle...}).
     *
     * <p>The rule is a property of the jar's own contents, not of any mod: a service line whose class is absent
     * is dead metadata for every consumer, and dropping it is what the JVM would do anyway. Every dropped line
     * is reported, so this cannot become a silent scrub.
     */
    private void sanitiseServiceFiles(JarContents jar, java.nio.file.Path overlayRoot, String source) {
        try {
            jar.visitContent("META-INF/services/", (relativePath, resource) -> {
                try {
                    byte[] raw = jar.readFile(relativePath);

                    if (raw == null || raw.length == 0) {
                        return;
                    }
                    String text = new String(raw, StandardCharsets.UTF_8);
                    StringBuilder kept = new StringBuilder();
                    boolean dropped = false;

                    for (String line : text.split("\n", -1)) {
                        String entry = line.strip();
                        String className = entry.contains("#") ? entry.substring(0, entry.indexOf('#')).strip() : entry;

                        if (className.isEmpty() || jar.containsFile(className.replace('.', '/') + ".class")) {
                            kept.append(line).append('\n');
                            continue;
                        }
                        dropped = true;
                        Trace.info("  service-file: dropping dead provider line " + className + " from " + source
                                + ":" + relativePath + " (class absent from the jar)");
                    }

                    if (!dropped) {
                        return;
                    }

                    java.nio.file.Path out = overlayRoot.resolve(relativePath);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, kept.toString(), StandardCharsets.UTF_8);
                    Trace.info("  wrote " + out + " (dead provider lines removed)");
                } catch (Throwable t) {
                    Trace.warn("  service-file: could not sanitise " + relativePath + " of " + source + " (" + t + ")");
                }
            });
        } catch (Throwable t) {
            // Not fatal: a jar with no service files, or one whose contents cannot be enumerated, simply has
            // nothing to sanitise. The descriptor probe still decides with the real outcome.
            Trace.warn("  service-file: scan skipped for " + source + " (" + t + ")");
        }
    }

    /**
     * Class paths of this jar whose package the HOST already provides, or {@code null} when nothing overlaps.
     *
     * <p>Masking is per PACKAGE, not per jar: measured 2026-11-20, a Fabric port bundling
     * {@code net.neoforged.neoforge.client.gui} also provided many packages of its own, so a
     * "mask only when fully covered" rule never fired. The unit of the collision is the package
     * ("Modules A and B export package P"), and that is the unit masked here.
     *
     * <p>What is given up, stated rather than hidden: for an overlapping package the game resolves the classes
     * from the host module, so a mod that ships a DIFFERENT build of that package gets the host's version. That
     * is the only expressible outcome in one module layer, and it is the outcome a NeoForge install has.
     */
    private HostMaskResult hostCoveredClasses(JarContents jar, String source, String modId) {
        java.util.Set<String> host = HostProvidedPackages.get();

        List<String> allClassPaths = new ArrayList<>();
        java.util.Set<String> loaderOwned = new java.util.TreeSet<>();
        java.util.Set<String> loaderOwnedInternal = new java.util.TreeSet<>();
        java.util.Set<String> overlappingInternal = new java.util.TreeSet<>();
        List<String> paths = new ArrayList<>();
        java.util.Set<String> overlapping = new java.util.TreeSet<>();

        try {
            jar.visitContent("", (relativePath, resource) -> {
                if (!relativePath.endsWith(".class") || relativePath.startsWith("META-INF/")) {
                    return;
                }
                int slash = relativePath.lastIndexOf('/');

                if (slash <= 0) {
                    return; // module-info.class and stray root classes live in no package
                }
                String packageName = relativePath.substring(0, slash).replace('/', '.');
                allClassPaths.add(relativePath);

                if (HostProvidedPackages.isLoaderPackage(packageName)) {
                    // Also MASKED: leaving it in the module is what produced
                    // "IConfigSpec is in module forgeconfigapiport@... of loader 'TRANSFORMER'" and therefore the
                    // LinkageError. The emulation line is emitted from `loaderOwned` below, but the path must go
                    // into `paths` as well - logging without masking repaired nothing (measured 2026-11-21).
                    //
                    // INTERNAL form on purpose: PackageRelocator works on internal names (slash-separated), and
                    // feeding it dotted package names made every comparison miss, so the plan came out empty and
                    // nothing was ever relocated while the trace claimed otherwise.
                    loaderOwned.add(packageName);
                    loaderOwnedInternal.add(packageName.replace('.', '/'));
                    paths.add(relativePath);
                } else if (host.contains(packageName)) {
                    overlapping.add(packageName);
                    overlappingInternal.add(packageName.replace('.', '/'));
                    paths.add(relativePath);
                }
            });
        } catch (Throwable t) {
            Trace.warn("  host-module: could not enumerate " + source + " (" + t + "); not masking anything");
            return null;
        }

        // A jar that ships classes from a package the FML LOADER owns is EMULATING the host API - `forgeconfigapiport`
        // is the measured case: it exists to provide the NeoForge config API on Fabric, where there is no host copy.
        // On this platform the host's copy is in the `app` loader and the mod's is in its own module, so the same
        // type exists twice. Both outcomes were measured (2026-11-21) and neither is usable: masking its classes
        // yields NoSuchMethodError on the pre-26.2 registerConfig signature (8 failing entrypoints), keeping them
        // yields LinkageError the moment an IConfigSpec value crosses between loaders. The jar therefore cannot be
        // satisfied at all, and the honest action is to remove its classes and say so, rather than to pick whichever
        // failure is quieter. Its mod id stays (so dependency resolution does not report a bare missing mod); mods
        // that need it must use their NeoForge builds.
        if (!loaderOwned.isEmpty()) {
            // The jar ships its own copy of an API the loader owns. Masking that copy leaves the mod calling the
            // host's newer signatures (NoSuchMethodError); keeping it leaves two identities of the same type
            // (LinkageError). Moving the copy into a private namespace is the only form that satisfies both: the mod
            // keeps calling exactly the classes it was compiled against, and no other module can claim those
            // packages.
            java.util.Set<String> names = PackageRelocator.classNames(allClassPaths);
            String shadow = "forbric/shadow/" + modId.replace('-', '_');

            // BOTH kinds move: the packages the loader owns (its config API, which caused the LinkageError) and the
            // packages the NeoForge MODULE owns (which caused a split package the moment the first group moved -
            // measured 2026-11-21: "Modules forgeconfigapiport and neoforge export package
            // net.neoforged.neoforge.client.gui"). A jar that ships its own API tree keeps the whole tree.
            java.util.Set<String> packagesToMove = new java.util.TreeSet<>(loaderOwnedInternal);
            packagesToMove.addAll(overlappingInternal);

            // The WHOLE host API tree moves, not just the colliding packages: a tree moved in halves leaves
            // ModConfigSpec implementing the host's IConfigSpec while the relocated API asks for the shadow one,
            // which is a VerifyError at the first call rather than a missing class.
            for (String name : names) {
                if (PackageRelocator.isHostApiNamespace(name)) {
                    packagesToMove.add(name.substring(0, name.lastIndexOf('/')));
                }
            }

            var plan = PackageRelocator.plan(names, packagesToMove, shadow);

            if (plan.isEmpty()) {
                // A silent no-op here is the worst outcome: the trace says "relocated 0 class(es)" while the module
                // still exports the host's packages. Refuse loudly instead.
                throw new IllegalStateException("FORBRIC_HOST_API_EMULATION " + source
                        + ": loader-owned packages " + loaderOwned + " matched no class of this jar;"
                        + " refusing to continue without relocating anything");
            }

            java.util.Map<String, byte[]> relocated = new java.util.LinkedHashMap<>();

            for (String path : allClassPaths) {
                String name = path.substring(0, path.length() - ".class".length());

                try {
                    byte[] original = jar.readFile(path);
                    byte[] patched = PackageRelocator.relocate(original, plan);

                    if (patched != original) {
                        relocated.put(plan.getOrDefault(name, name) + ".class", patched);
                    }
                } catch (Throwable t) {
                    Trace.warn("  relocate: could not rewrite " + path + " in " + source + " (" + t + ")");
                }
            }

            // The originals must go: the whole point is that this module stops exporting the host's packages.
            paths.clear();

            for (String path : allClassPaths) {
                String name = path.substring(0, path.length() - ".class".length());

                if (plan.containsKey(name)) {
                    paths.add(path);
                }
            }

            Trace.warn("FORBRIC_HOST_API_EMULATION " + source + " packages=" + loaderOwned
                    + " action=relocated " + plan.size() + " class(es) to " + shadow
                    + "; the mod keeps its own implementation and the host keeps its own type");

            ShadowRelocation.register(plan);

            return new HostMaskResult(paths, relocated);
        }

        // Packages the NeoForge module owns are masked as before. Masking ALL of a jar's classes was tried and
        // rejected: FML then reports the jar as "not a valid mod file", because a module with no packages cannot be
        // described - a launch-wide failure in place of a mod-level one.
        if (paths.isEmpty()) {
            return null;
        }

        Trace.info("  host-module: " + source + " overlaps host-owned package(s) " + overlapping);
        return new HostMaskResult(paths, java.util.Map.of());
    }

    /**
     * What the host-package pass decided for one jar: which original paths must disappear, and which rewritten
     * class files have to be written into the overlay (relocated names plus their in-jar callers).
     */
    private record HostMaskResult(List<String> masked, java.util.Map<String, byte[]> relocated) {
    }

    /**
     * Class paths of this jar whose package an EARLIER-claimed mod already exports; registers the rest.
     *
     * <p>Same mechanism as {@link #hostCoveredClasses}, one owner source further out: measured 2026-11-20,
     * Vanilla Perfected had two Fabric mods (flashback, axiom) bundling {@code org.lwjgl.util.nfd}, and JPMS
     * refuses two exporters of one package. Fabric itself has no module layer, so nothing on the Fabric side
     * prevents this. Claim order decides, and every masked path is reported.
     */
    /**
     * Rewrites one jar's references against the launch-wide shadow map, leaving its own classes untouched.
     *
     * <p>Only references to classes another jar actually SHIPS are mapped; a call to a host class that no mod ships
     * is never touched, so genuine host API use keeps working.
     */
    private java.util.Map<String, byte[]> sweepShadowReferences(JarContents jar, String source) {
        var shadow = ShadowRelocation.snapshot();

        if (shadow.isEmpty()) {
            return java.util.Map.of();
        }

        java.util.Map<String, byte[]> rewritten = new java.util.LinkedHashMap<>();

        try {
            jar.visitContent("", (relativePath, resource) -> {
                if (!relativePath.endsWith(".class") || relativePath.startsWith("META-INF/")) {
                    return;
                }

                try {
                    byte[] original = jar.readFile(relativePath);
                    byte[] patched = PackageRelocator.relocate(original, shadow);

                    if (patched != original) {
                        rewritten.put(relativePath, patched);
                    }
                } catch (Throwable t) {
                    Trace.warn("  shadow: could not rewrite " + relativePath + " in " + source + " (" + t + ")");
                }
            });
        } catch (Throwable t) {
            Trace.warn("  shadow: could not enumerate " + source + " (" + t + ")");
            return java.util.Map.of();
        }

        if (!rewritten.isEmpty()) {
            Trace.info("  shadow: rewrote " + rewritten.size() + " class(es) in " + source
                    + " to use " + ShadowRelocation.describe());
        }

        return rewritten;
    }

    private List<String> crossModMaskedClasses(JarContents jar, String source, boolean registerOnly) {
        List<String> paths = new ArrayList<>();
        java.util.Set<String> overlapping = new java.util.TreeSet<>();
        java.util.Set<String> mine = new java.util.TreeSet<>();

        try {
            jar.visitContent("", (relativePath, resource) -> {
                if (!relativePath.endsWith(".class") || relativePath.startsWith("META-INF/")) {
                    return;
                }
                int slash = relativePath.lastIndexOf('/');

                if (slash <= 0) {
                    return;
                }
                String packageName = relativePath.substring(0, slash).replace('/', '.');

                if (!registerOnly && HostProvidedPackages.alreadyExported(packageName)) {
                    overlapping.add(packageName);
                    paths.add(relativePath);
                } else {
                    mine.add(packageName);
                }
            });
        } catch (Throwable t) {
            Trace.warn("  cross-mod: could not enumerate " + source + " (" + t + ")");
            return null;
        }

        for (String packageName : mine) {
            HostProvidedPackages.claimExportedPackage(packageName);
        }

        if (paths.isEmpty()) {
            return null;
        }

        Trace.info("  cross-mod: " + source + " overlaps package(s) already exported by an earlier mod "
                + overlapping + "; masking " + paths.size() + " class path(s)");
        return paths;
    }

    /** Cached {@code version.json} bytes from the game's own jar; {@code null} when unreadable. */
    private static volatile byte[] minecraftVersionJsonBytes;
    private static volatile boolean minecraftVersionJsonLooked;

    /**
     * The {@code version.json} the client jar ships at its root, or {@code null}.
     *
     * <p>This is the MINECRAFT version manifest (`world_version`, `protocol_version`, `pack_version`), which is
     * what mixin config plugins that gate on the game version actually read - not a loader version string.
     */
    private static byte[] minecraftVersionJson() {
        if (minecraftVersionJsonLooked) {
            return minecraftVersionJsonBytes;
        }
        synchronized (FabricModFileReader.class) {
            if (minecraftVersionJsonLooked) {
                return minecraftVersionJsonBytes;
            }
            try {
                var source = GameClassSources.resolve();

                if (source != null) {
                    var path = source.path();

                    if (java.nio.file.Files.isDirectory(path)) {
                        var file = path.resolve("version.json");

                        if (java.nio.file.Files.isRegularFile(file)) {
                            minecraftVersionJsonBytes = java.nio.file.Files.readAllBytes(file);
                        }
                    } else {
                        try (var zip = new java.util.zip.ZipFile(path.toFile())) {
                            var entry = zip.getEntry("version.json");

                            if (entry != null) {
                                try (var in = zip.getInputStream(entry)) {
                                    minecraftVersionJsonBytes = in.readAllBytes();
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Trace.warn("  version.json: could not read the game's own copy (" + t + ")");
            }
            minecraftVersionJsonLooked = true;
        }

        return minecraftVersionJsonBytes;
    }

    /**
     * Rewrites calls to the pre-26.2 {@code ConfigTracker.registerConfig} overloads so they reach
     * {@link dev.forbric.platform.neoforge.fabric.NeoForgeConfigShim} instead of failing to link.
     *
     * <p>Measured 2026-11-21: {@code forgeconfigapiport} calls
     * {@code registerConfig(Type, IConfigSpec, String, String)}, which the deployed host no longer declares,
     * and eight {@code main} entrypoints died with {@code NoSuchMethodError} before their mod could be
     * constructed. The rewritten class goes into the overlay, so the composite serves it first and the mod's
     * own source is untouched.
     */
    private Path writeOverlay(JarContents jar, FabricModJson fabric, ModsToml toml, String tomlText,
            String accessTransformerText, boolean generateDispatcher, Map<String, byte[]> providedClasses,
            String source, java.nio.file.Path extractedJar) {
        var gameDir = GameDirectory.resolve();
        if (gameDir == null) {
            throw new IllegalStateException(
                    "Could not resolve the game directory (FMLPaths.GAMEDIR) while building the overlay for "
                            + describe(jar));
        }

        var overlayRoot = gameDir.resolve(".forbric").resolve("overlay").resolve(overlayDirName(jar));
        Trace.info("overlay-root " + overlayRoot + " for " + describe(jar) + " primary=" + jar.getPrimaryPath());

        // The runtime half of the cross-module resource bridge scans this list. Publish before the
        // overlay work so a failure below can never leave a converted mod with a helper that has no
        // universe to scan. Nested (JiJ) jars are published through their extracted path, which is
        // exactly the jar FML mounted for them.
        CrossModResourceCalls.publish(jar.getPrimaryPath());

        if (extractedJar != null) {
            CrossModResourceCalls.publish(extractedJar);
        }

        try {
            deleteRecursively(overlayRoot);
            Files.createDirectories(overlayRoot.resolve("META-INF"));

            Files.writeString(overlayRoot.resolve(MODS_TOML), tomlText, StandardCharsets.UTF_8);
            Trace.info("  wrote " + overlayRoot.resolve(MODS_TOML));

            // Fabric/mixin plugins read the ROOT `version.json` and expect the MINECRAFT one, not a loader stub:
            // lattice 2.1.0 does `get("world_version").getAsInt()` and `get("protocol_version").getAsInt()` and
            // throws `Unable to parse Minecraft version information` / NPE when they are absent (measured
            // 2026-11-20 on Vanilla Perfected). The client jar ships exactly that file at its root, so it is
            // copied verbatim; the loader stub is only a fallback for when the game source cannot be read.
            byte[] versionJson = minecraftVersionJson();

            if (versionJson != null) {
                java.nio.file.Files.write(overlayRoot.resolve("version.json"), versionJson);
            } else {
                Files.writeString(overlayRoot.resolve("version.json"), FABRIC_LOADER_VERSION_JSON.trim() + "\n",
                        StandardCharsets.UTF_8);
            }

            sanitiseServiceFiles(jar, overlayRoot, source);

            // Switch for the A/B question recorded in probe/evidence/MORNING-2026-11-21.md: does the
            // call-edge rewrite itself perturb host class visibility? Run the same pack with
            // -Dforbric.bootstrap.legacyConfigCallEdge=false and compare, instead of guessing.
            if (Boolean.parseBoolean(System.getProperty("forbric.bootstrap.legacyConfigCallEdge", "false"))) {
    
            }

            // The bridge mixin config. ModsToml declares it FIRST among [[mixins]]; this file is
            // what Mixin reads when it selects it, and its plugin
            // (dev.forbric.platform.neoforge.fabric.BridgeMixinPlugin) installs the Fabric
            // compatibility runtime in the game layer before any of the mod's own mixin plugins
            // run. See MixinOrderingWitness for the measurements that rule out every earlier
            // install point.
            var bridgeConfig = overlayRoot.resolve(toml.bridgeConfigName());
            Files.writeString(bridgeConfig, toml.bridgeConfigJson(), StandardCharsets.UTF_8);
            Trace.info("  wrote " + bridgeConfig + " (plugin=" + ModsToml.BRIDGE_MIXIN_PLUGIN + ")");

            // Multi-loader jars often contain loader-specific classes next to fabric.mod.json.
            // FML constructs @Mod classes and auto-subscribes @EventBusSubscriber classes on its own,
            // so leaving either discoverable would run the jar's NeoForge side in addition to the
            // Fabric entrypoints Forbric drives. Shadow only classes that actually carry one of those
            // loader annotations, so shared and Fabric classes in the same jar are untouched.
            maskLoaderSpecificModClasses(jar, overlayRoot);

            // Fabric mixin config normalization: remove Forge-only overwrite annotation policy
            // that misclassifies generated accessors as unannotated overwrites.
            for (var entry : MixinRedirectRepair.build(jar, fabric.mixins(), fabric.id())) {
                var redirectFile = overlayRoot.resolve(entry.className());
                java.nio.file.Files.createDirectories(redirectFile.getParent());
                java.nio.file.Files.write(redirectFile, entry.bytes());
                Trace.info("  wrote " + redirectFile + " (" + entry.note() + ")");
            }
            for (var entry : MixinConfigCompat.build(jar, fabric.id(), fabric.mixins())) {
                var configFile = overlayRoot.resolve(entry.configName());
                Files.createDirectories(configFile.getParent());
                Files.write(configFile, entry.bytes());
                Trace.info("  wrote " + configFile + " existsAfterWrite=" + Files.exists(configFile)
                        + " bytes=" + entry.bytes().length + " (" + entry.note() + ")");
            }

            // The overload rule's repair half, AFTER the config normalisation above on purpose.
            // Measured 2026-11-08: when it ran first, MixinConfigCompat rewrote the same file and the
            // refmap key was lost, so Mixin applied the bare-name selector again and the world load
            // died on "Critical injection failure". Each entry adds a `refmap` key to the mod's own
            // config (read from the overlay copy first, so the normalisation is preserved) and writes
            // the synthesised refmap next to it.
            if (MixinSelectorRepair.enabled()) {
                for (var entry : MixinSelectorRepair.build(jar, describe(jar), fabric.id(), fabric.mixins(), overlayRoot)) {
                    var configFile = overlayRoot.resolve(entry.configName());
                    Files.createDirectories(configFile.getParent());
                    Files.write(configFile, entry.configBytes());
                    var refmapFile = overlayRoot.resolve(entry.refmapName());
                    Files.write(refmapFile, entry.refmapBytes());
                    Trace.info("  wrote " + configFile + " (shadowing the mod's own "
                            + entry.configName() + ") and " + refmapFile);
                }
            }

            // Named refusal of individual mixin classes, opt-in and off by default
            // (-Dforbric.bootstrap.mixinRefusal=<table>). The carrier is the same one the repair above
            // uses: a shadowing copy of the mod's own config, written into this overlay, which is the
            // later delegate of the CompositeJarContents handed to createModFile, so Mixin reads this
            // copy. See MixinAnchorRefusal for why a refusal is the honest third option for an anchor
            // whose call edge moved, and for the table format.
            for (var entry : MixinAnchorRefusal.build(jar, fabric.id(), fabric.mixins())) {
                var configFile = overlayRoot.resolve(entry.configName());
                Files.createDirectories(configFile.getParent());
                Files.write(configFile, entry.configBytes());
                Trace.info("  wrote " + configFile + " (shadowing " + entry.configName() + ", refusing "
                        + entry.removed().size() + " entr(ies)): " + entry.removed());
            }

            // Generic relocated-call-edge retarget: owner subtype/supertype and same-class unique
            // relocation only, with handler-parameter assignability. No mod id/name/pack branch.
            // The rewritten class is written into this same overlay, and handled keys are published
            // so both the derived disable pass and the preflight do not report the original edge again.
            for (var entry : MixinRelocatedCallEdge.build(jar, fabric.id(), fabric.mixins(), source, clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (relocated call edge: " + entry.note() + ")");
            }

            // Anchor RETARGET: rewrite the mixin class itself so an injection follows a call edge that moved
            // to another method of the same target class. Same carrier as the two blocks above - the overlay
            // is the later delegate, so Mixin reads this class instead of the mod's - and the same discipline:
            // DERIVED from the annotation and the host bytecode (no mod names, no per-hook rows), guarded, and
            // refused with a reason when the mapping is not unique and type-safe. See MixinAnchorRetarget.
            for (var entry : MixinAnchorRetarget.build(jar, fabric.id(), fabric.mixins(), overlayRoot, source,
                    clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (retargeted: " + entry.note() + ")");
            }

            // Instruction-anchor repair: an @At whose owner and member name are unchanged but whose
            // call DESCRIPTOR changed (a NeoForge parameter type change). Only when the selected
            // member contains exactly one same-owner/same-name call and the named descriptor occurs
            // nowhere in the target class, and only for handler shapes that do not depend on the
            // wrapped call's argument types. See MixinInstructionAnchorRepair.
            for (var entry : MixinInstructionAnchorRepair.build(jar, fabric.id(), fabric.mixins(), overlayRoot,
                    source, clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (instruction anchor repaired: " + entry.note() + ")");
            }

            // Named DISABLE of individual injector methods (dead call edge + changed value type). Same
            // carrier, same discipline: the class is shadowed in the overlay, only that one annotation is
            // removed, and the log says which hook is now absent. See MixinHookDisable.
            for (var entry : MixinHookDisable.build(jar, fabric.id(), fabric.mixins(), source, clientSide(), overlayRoot)) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (hook(s) disabled: " + entry.note() + ")");
            }
            // TOTAL decision ledger: every injector the configs declare, with a closed outcome
            // (REPAIRED / DISABLED / LIVE / DEAD / REFUSED / UNDECIDED) and the one fact that decides
            // it. Runs after both decision passes so their published keys are visible. A hook that no
            // pass acted on is no longer silent: it is LIVE with a bytecode proof, or DEAD/REFUSED
            // with the proof of absence, and the runtime ledger verifies the LIVE claim.
            MixinDecisionLedger.build(jar, fabric.id(), fabric.mixins(), source, clientSide(), overlayRoot);
            // LVT-SHIFT repair: Mixin's positional local capture breaks when the host class has a local the
            // mod's handler never declared (NeoForge's patches insert one). Re-resolve the handler's capture
            // against the host method's actual locals and pin it with MixinExtras @Local(index); refuse the
            // hook loudly when the intended local is not provable. Structural, no table, no host change.
            // See MixinLocalCaptureProbe.
            for (var entry : MixinLocalCaptureProbe.build(jar, overlayRoot, fabric.id(), fabric.mixins())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (local capture pinned: " + entry.note() + ")");
            }
            // PROBE: unwrap one-element annotation arrays ("at = [@At(...)]") into scalars, because the
            // host's MixinExtras casts the value straight to AnnotationNode and crashes on the array form.
            // Semantics-preserving: only the spelling changes. See MixinAnnotationShapeNormalizer.
            for (var entry : MixinAnnotationShapeNormalizer.build(jar, overlayRoot, fabric.id(), fabric.mixins())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (annotation shape normalised: " + entry.note() + ")");
            }
            // Missing-@Accessor repair: a Fabric @Accessor whose target field no longer exists in the
            // NeoForge-patched class aborts the whole Mixin application, and unlike an injector it has
            // no require=0 escape. Retarget only when the target class proves a unique field of the
            // identical descriptor or generic signature; otherwise quarantine the accessor by removing
            // the method (a default method makes an interface mixin targeting a class invalid). Reads
            // the overlay so earlier passes are preserved. See MixinAccessorRepair.
            for (var entry : MixinAccessorRepair.build(jar, overlayRoot, fabric.id(), fabric.mixins(), source,
                    clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (" + entry.note() + ")");
            }
            // @Shadow fields whose target field no longer exists abort the whole Mixin transform and
            // have no require=0 escape. Retarget to a unique same-descriptor field, or convert to
            // @Unique so Mixin adds a default-valued field instead of failing. See MixinShadowFieldRepair.
            for (var entry : MixinShadowFieldRepair.build(jar, overlayRoot, fabric.id(), fabric.mixins(), source,
                    clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (" + entry.note() + ")");
            }
            // Kotlin non-null arguments: a void mixin handler may legally receive a nullable host
            // value (Java has no non-null types) and pass it to a Kotlin method whose compiled
            // prologue calls Intrinsics.checkNotNullParameter. The generated NPE kills the client.
            // Guard only direct parameter loads at calls whose target class is in this jar, and
            // return from the handler when the value is null. See MixinNullArgumentGuard.
            for (var entry : MixinNullArgumentGuard.build(jar, overlayRoot, fabric.id(), fabric.mixins(), source,
                    clientSide())) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (" + entry.note() + ")");
            }
            // Debug-only: print the cause that a mod catches and re-wraps in an
            // IllegalArgumentException, because the wrapper's message is all a crash report keeps.
            // No-op unless -Dforbric.debug.wrappedCause=true. See WrappedCauseProbe.
            for (var entry : WrappedCauseProbe.build(jar, overlayRoot, fabric.id(), fabric.mixins(), source)) {
                var classFile = overlayRoot.resolve(entry.className());
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, entry.bytes());
                Trace.info("  wrote " + classFile + " (" + entry.note() + ")");
            }
            if (accessTransformerText != null) {
                // Naming this file is what makes FML run its AT pipeline for this jar: ModFile's
                // constructor auto-detects "META-INF/accesstransformer.cfg" (confirmed with javap
                // on loader-11.0.16.jar, ModFile.lambda$new$3), and FMLLoader.createAccessTransformerService
                // opens it and calls AccessTransformerEngine.loadAT on it.
                var atFile = overlayRoot.resolve(ACCESS_TRANSFORMER);
                Files.writeString(atFile, accessTransformerText, StandardCharsets.UTF_8);
                consolidateAccessTransformers(atFile, accessTransformerText);
                int atLines = (int) accessTransformerText.lines()
                        .filter(l -> !l.isBlank() && !l.startsWith("#")).count();
                Trace.info("  wrote " + atFile + " (" + accessTransformerText.length()
                        + " bytes, " + atLines + " effective AT line(s)); contents were printed above");
            } else {
                Trace.warn("  access transformer synthesis disabled by -D" + PROP_AT_SEAM
                        + "=false; no " + ACCESS_TRANSFORMER + " is served and no [[accessTransformers]] is declared");
            }

            if (generateDispatcher) {
                var internalName = fabric.dispatcherInternalName();
                var classFile = overlayRoot.resolve(internalName + ".class");
                Files.createDirectories(classFile.getParent());
                var bytes = DispatcherFactory.generate(toml.fmlModId(), internalName);
                Files.write(classFile, bytes);
                Trace.info("  wrote " + classFile + " (" + bytes.length + " bytes, @Mod(\"" + toml.fmlModId() + "\"))");
            } else {
                Trace.warn("  dispatcher generation disabled; the mod will load code-less");
            }

            // The classes this module took ownership of, copied out of the sibling module that had
            // them. This is the other half of the mask applied to the composite in convert(): a package
            // ends up served by exactly one module, and that module serves ALL of its classes. The
            // bytes are the sibling's FINAL copies (its overlay first, its jar second), so a hook this
            // build disabled or an annotation shape it normalised is not reverted by the move. The
            // overlay root was just deleted and recreated above, so nothing can go stale here.
            if (!providedClasses.isEmpty()) {
                List<String> written = new ArrayList<>();
                for (var entry : providedClasses.entrySet()) {
                    var target = overlayRoot.resolve(entry.getKey());
                    Files.createDirectories(target.getParent());
                    Files.write(target, entry.getValue());
                    written.add(entry.getKey());
                }
                Collections.sort(written);
                Trace.info("  wrote " + written.size() + " split-package class(es) into the overlay, so that"
                        + " this module owns the whole package: " + SplitPackagePlan.elide(written));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write overlay for " + describe(jar) + " at " + overlayRoot, e);
        }
        return overlayRoot;
    }

    // ------------------------------------------------------------------
    // Access widener -> access transformer
    // ------------------------------------------------------------------

    /**
     * Produces the contents of this mod's {@code META-INF/accesstransformer.cfg}.
     *
     * @return the file contents, or {@code null} when no transformer should be served (which also
     *         stops {@link ModsToml#render} from declaring one, so FML never logs a missing file)
     */
    private String buildAccessTransformer(JarContents jar, FabricModJson fabric, String source, boolean emit) {
        if (!emit) {
            return null;
        }
        var widener = fabric.accessWidener();
        if (widener == null) {
            return "# " + fabric.id() + " declares no accessWidener in fabric.mod.json.\n"
                    + "# Generated by forbric-bootstrap; nothing to translate.\n";
        }

        byte[] bytes;
        try {
            bytes = jar.readFile(widener);
        } catch (IOException e) {
            throw new IllegalStateException("Access widener " + widener + " declared by " + source
                    + " could not be read from the mod file", e);
        }
        if (bytes == null) {
            // fabric.mod.json declares a widener that is not in the jar. Fabric Loader rejects this
            // too ("Access widener file ... not found"), and silently serving an empty transformer
            // would turn it into a later IllegalAccessError.
            throw new IllegalStateException("Access widener '" + widener + "' declared by " + source
                    + " does not exist in the mod file");
        }

        if (AccessWidenerTranslation.POLICY_IGNORE.equals(AccessWidenerTranslation.policy())) {
            return ignoreAccessWidener(widener, bytes, source);
        }

        AccessWidenerTranslation.Result result;
        try {
            result = AccessWidenerTranslation.translate(widener, bytes);
        } catch (RuntimeException | Error e) {
            Trace.error("ACCESS WIDENER REFUSED for " + fabric.id() + " (" + source + "): " + widener
                    + " cannot be translated, and an untranslated widener would fail later as an"
                    + " unattributable IllegalAccessError", e);
            throw e;
        }

        Trace.info("  ACCESS WIDENER -> ACCESS TRANSFORMER for " + fabric.id() + " from " + widener
                + " (" + bytes.length + " bytes)");
        for (var line : AccessWidenerTranslation.describe(result)) {
            Trace.info("    " + line);
        }
        return AccessWidenerTranslation.renderFile(widener, result);
    }

    /**
     * The {@code -Dforbric.bootstrap.accessWidener=ignore} path.
     *
     * <p>It still parses the widener so that every directive which is therefore <b>not</b> applied
     * is named in the log. Silently serving an empty transformer would be the failure mode this
     * whole code path exists to prevent; an explicit, enumerated "not applied" is acceptable only
     * because it is asked for by name on the command line.
     */
    private String ignoreAccessWidener(String widener, byte[] bytes, String source) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        var parsed = dev.forbric.platform.neoforge.fabric.transform.AccessWidenerFile.parse(widener, text);
        Trace.warn("ACCESS WIDENER NOT APPLIED for " + source + ": -D"
                + "forbric.bootstrap.accessWidener=ignore was set. "
                + parsed.entries().size() + " directive(s) in " + widener + " (namespace '" + parsed.namespace()
                + "', format " + parsed.format() + ") are NOT translated into an access transformer and will"
                + " NOT take effect:");
        for (var entry : parsed.entries()) {
            Trace.warn("    NOT APPLIED " + widener + ":" + entry.line() + " " + entry.text());
        }
        int structural = 0;
        if (parsed.isClassTweaker()) {
            // A class tweaker's structural directives are not access operations at all, so an
            // enumeration that only listed parsed.entries() would understate what is being skipped.
            // Reading them here is the difference between "0 directives were not applied" and the
            // truth for a file whose every line is an inject-interface.
            var tweaker = dev.forbric.platform.neoforge.fabric.transform.ClassTweakerFile.parse(widener, text);
            for (var injection : tweaker.injectedInterfaces()) {
                structural++;
                Trace.warn("    NOT APPLIED " + widener + ":" + injection.line() + " " + injection.text()
                        + " (inject-interface; would have been applied by InterfaceInjectionProcessor)");
            }
            for (var extension : tweaker.enumExtensions()) {
                structural++;
                Trace.warn("    NOT APPLIED " + widener + ":" + extension.line() + " " + extension.text()
                        + " (extend-enum)");
            }
        }
        return "# -Dforbric.bootstrap.accessWidener=ignore was set when this jar was discovered.\n"
                + "# " + parsed.entries().size() + " access directive(s) and " + structural
                + " structural directive(s) from " + widener + " were NOT applied.\n"
                + "# This file is deliberately empty; the log enumerates every directive.\n";
    }

    /**
     * The first class in {@code jar} that the <b>platform</b> (the system class loader, which is the
     * game layer's parent) already provides.
     *
     * <p>This is the precise criterion for "promoting this nested jar would duplicate a type": the
     * game layer inherits the platform's copy, so defining another one inside a game-layer module
     * gives that type two identities and breaks every host interface whose signature mentions it.
     *
     * @return the class resource name, or {@code null} if the platform supplies none of them
     */
    static String hostProvidedClass(Path jar) {
        ClassLoader platform = ClassLoader.getSystemClassLoader();
        if (platform == null) {
            return null;
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                // module-info.class is a module descriptor, not a type that can be split: every
                // modular jar on the platform class path has one, so matching it would flag
                // jctools and caffeine - and suppressing promotion for those was MEASURED to break
                // the mod (org.jctools.queues.MpscUnboundedArrayQueue became unreachable from the
                // game layer, which cannot read the platform class loader).
                if (name.equals("module-info.class") || name.endsWith("/module-info.class")) {
                    continue;
                }
                if (platform.getResource(name) != null) {
                    return name;
                }
            }
        } catch (Exception e) {
            // Cannot tell -> do not invent a reason to skip; promotion is the established behaviour.
            Trace.warn("jij-host-provided: could not scan " + jar + " for platform-provided classes ("
                    + e + "); promotion continues");
        }
        return null;
    }

    /**
     * The final bytes of the classes this module had to stop serving: the overlay copy when one of
     * the conversion passes wrote it, otherwise the jar's own copy.
     *
     * <p>This is what the module that <em>does</em> own the package must serve. The overlay is the
     * authoritative source first because every pass in {@code writeOverlay} writes there; the jar is
     * only a fallback for a masked class no pass rewrote.
     */
    private static java.util.Map<String, byte[]> finalOverlayBytes(JarContents jar, Path overlayDir,
            java.util.Collection<String> masked) {
        java.util.Map<String, byte[]> out = new java.util.LinkedHashMap<>();
        for (String relativePath : masked) {
            byte[] bytes = null;
            try {
                Path overlayCopy = overlayDir.resolve(relativePath);
                if (Files.isRegularFile(overlayCopy)) {
                    bytes = Files.readAllBytes(overlayCopy);
                }
                if (bytes == null) {
                    bytes = jar.readFile(relativePath);
                }
            } catch (Throwable t) {
                Trace.warn("split-package: could not read the final copy of " + relativePath
                        + " from " + overlayDir + " (" + t + ")");
            }
            if (bytes != null) {
                out.put(relativePath, bytes);
            }
        }
        return out;
    }

    private static String overlayDirName(JarContents jar) {
        var fileName = jar.getPrimaryPath().getFileName().toString();
        if (fileName.endsWith(".jar")) {
            fileName = fileName.substring(0, fileName.length() - 4);
        }
        var sb = new StringBuilder();
        for (int i = 0; i < fileName.length() && sb.length() < 56; i++) {
            char c = fileName.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        // Disambiguate: two jars can sanitise to the same prefix.
        var pathHash = Integer.toHexString(jar.getPrimaryPath().toAbsolutePath().toString().hashCode());
        return sb + "-" + pathHash;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static boolean flag(String property, boolean fallback) {
        var value = System.getProperty(property);
        return value == null ? fallback : Boolean.parseBoolean(value);
    }

    /**
     * Whether the host is a client, which decides whether a mixin config's {@code client} list is
     * applied and therefore whether it belongs in the layout index. Unknown is treated as
     * dedicated-server, matching every run this project has evidence for; a wrong guess can only
     * cause a finding to be omitted, never invented.
     */
    private static boolean clientSide() {
        try {
            Object loader = net.neoforged.fml.loading.FMLLoader.getCurrentOrNull();
            if (loader == null) {
                return false;
            }
            // Reflective on purpose: FMLLoader.getDist() returns net.neoforged.api.distmarker.Dist,
            // which is not on the bootstrap's deliberately tiny compile classpath, and adding a
            // dependency just to read one boolean is not worth it.
            Object dist = loader.getClass().getMethod("getDist").invoke(loader);
            return Boolean.TRUE.equals(dist.getClass().getMethod("isClient").invoke(dist));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The {@code modLoader} a jar's NeoForge metadata declares, or {@code null} when it declares none.
     *
     * <p>Used by the universal-jar sniff: {@code javafml} is the only loader this host can always
     * satisfy, and FML turns a missing language provider into a launch-wide failure rather than a
     * per-mod one (measured: zoomify's {@code klf} aborted the whole client start).
     */
    private static String readModLoader(JarContents jar) {
        for (String name : new String[] {MODS_TOML, LEGACY_MODS_TOML}) {
            byte[] raw;
            try {
                raw = jar.readFile(name);
            } catch (IOException e) {
                continue;
            }
            if (raw == null) {
                continue;
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            Matcher m = MOD_LOADER.matcher(text);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private static final java.util.regex.Pattern MOD_LOADER =
            java.util.regex.Pattern.compile("(?m)^\\s*modLoader\\s*=\\s*[\"']?([A-Za-z0-9_.-]+)");

    /**
     * Whether a jar's NeoForge side is self-consistent, i.e. every class its declared mixin configs
     * name is actually in the jar.
     *
     * @return {@code null} when the side closes, or a human-readable reason why it does not
     *
     *     <p>MEASURED 2026-11-20 on {@code puzzle-fabric-2.3.1+26.2.jar}: that artifact is the FABRIC
     *     build, but it also carries {@code META-INF/neoforge.mods.toml} plus
     *     {@code puzzle-splashscreen_neoforge.mixins.json}, whose only entry
     *     {@code MixinNeoForgeLoadingOverlay} is NOT in the jar (its Fabric-side mixins
     *     {@code MixinSplashScreen} and {@code RenderPipelinesAccessor} are). FML trusts the manifest,
     *     applies the config, and dies with {@code ClassNotFoundException: The specified mixin ...
     *     was not found}. So "carries a NeoForge manifest" is not evidence that the jar supports
     *     NeoForge; only closure over its own contents is.
     */
    private static String neoSideNotClosed(JarContents jar) {
        for (String name : new String[] {MODS_TOML, LEGACY_MODS_TOML}) {
            byte[] raw;
            try {
                raw = jar.readFile(name);
            } catch (IOException e) {
                continue;
            }
            if (raw == null) {
                continue;
            }
            String toml = new String(raw, StandardCharsets.UTF_8);
            Matcher configs = MIXIN_CONFIG_REF.matcher(toml);
            while (configs.find()) {
                String configName = configs.group(1);
                byte[] configRaw;
                try {
                    configRaw = jar.readFile(configName);
                } catch (IOException e) {
                    return configName + " cannot be read";
                }
                if (configRaw == null) {
                    return "mixin config " + configName + " is declared but missing";
                }
                String config = new String(configRaw, StandardCharsets.UTF_8);
                Matcher pkgMatcher = MIXIN_PACKAGE.matcher(config);
                String pkg = pkgMatcher.find() ? pkgMatcher.group(1) : "";
                for (Matcher listMatcher = MIXIN_LIST.matcher(config); listMatcher.find(); ) {
                    for (Matcher classMatcher = QUOTED.matcher(listMatcher.group(1)); classMatcher.find(); ) {
                        String simple = classMatcher.group(1);
                        if (simple.indexOf('*') >= 0 || simple.indexOf('<') >= 0) {
                            continue; // a wildcard is not a class this jar must contain
                        }
                        String path = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + '/')
                                + simple.replace('.', '/') + ".class";
                        byte[] classBytes;
                        try {
                            classBytes = jar.readFile(path);
                        } catch (IOException e) {
                            return configName + " names " + simple + " which cannot be read";
                        }
                        if (classBytes == null) {
                            return configName + " names " + simple + " which the jar does not contain";
                        }
                    }
                }
            }
        }
        return null;
    }

    private static final java.util.regex.Pattern MIXIN_CONFIG_REF =
            java.util.regex.Pattern.compile("(?m)^\\s*config\\s*=\\s*\"([^\"]+)\"");
    private static final java.util.regex.Pattern MIXIN_PACKAGE =
            java.util.regex.Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"");
    private static final java.util.regex.Pattern MIXIN_LIST =
            java.util.regex.Pattern.compile("\"(?:mixins|client|server)\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final java.util.regex.Pattern QUOTED =
            java.util.regex.Pattern.compile("\"([^\"]+)\"");

    private static String describe(JarContents jar) {
        try {
            return jar.getPrimaryPath().toString();
        } catch (RuntimeException e) {
            return String.valueOf(jar);
        }
    }

    @Override
    public String toString() {
        return "forbric fabric->FML mod file reader";
    }
}
