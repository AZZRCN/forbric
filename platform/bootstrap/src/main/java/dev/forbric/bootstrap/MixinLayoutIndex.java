package dev.forbric.bootstrap;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The list of {@code (Fabric mixin injector) -> (Minecraft class it will be applied to)} pairs,
 * built at discovery time from the real mod jars and consumed before Mixin runs.
 *
 * <h2>Why this exists</h2>
 * NeoForge's Minecraft is not vanilla Minecraft: its sources are rewritten by
 * {@code neoforge-*.jar!patches/} inside the NeoForm pipeline (source-level, offline, before any
 * class processor exists -- see {@code NeoFormTaskPipeline} evidence in
 * {@code probe/evidence/MIXIN-LAYOUT-BLOCKER-2026-10-06.md}). A Fabric mixin that selects an
 * instruction by {@code @At(target=...)} and/or a {@code @Slice} window is therefore pinned to an
 * instruction <em>layout</em> that may simply not exist in the class the game actually loads.
 *
 * <p>Mixin discovers that at apply time and reports it as
 * {@code InjectionError: Critical injection failure: ... failed injection check, (0/1) succeeded.
 * Scanned 0 target(s). No refMap loaded.} -- which names neither the Fabric mod, nor the NeoForge
 * patch, nor the reason. This index makes that failure namable <em>before</em> Mixin applies
 * anything, by handing {@link MixinLayoutPreflight} the annotation facts and the exact Minecraft
 * class Mixin is about to be given.
 *
 * <h2>Class loading</h2>
 * This class is loaded by FML's "FML Early Services" {@code URLClassLoader}, the same loader that
 * loads {@link FabricModFileReader} (both are services of {@code forbric-bootstrap.jar}, which
 * {@code EarlyServiceDiscovery} hands to {@code FMLLoader.appendLoader} before discovery runs).
 * The reader writes the index and the class processor reads it, so the two <b>must</b> share
 * statics; {@link #size()} is reported at startup precisely so that a split can never be silent.
 *
 * <p>Nothing here transforms anything. A missing or unreadable index degrades to "no preflight",
 * never to a different launch outcome; see {@link MixinLayoutPreflight}.
 */
public final class MixinLayoutIndex {

    /** One {@code @At} of an injector, in the form the resolver needs. */
    public record AtSpec(String kind, String target, int ordinal, String sliceId) {}

    /** One {@code @Slice} declared on an injector. */
    public record SliceSpec(String id, AtSpec from, AtSpec to) {}

    /**
     * The injection point of a core {@code @ModifyConstant}, read from its {@code constant =
     * @Constant(...)} element.
     *
     * <p>{@code @ModifyConstant} is the one core injector with <b>no</b> {@code at} element: Mixin's
     * {@code ModifyConstantInjectionInfo.readInjectionPoints} feeds the {@code constant} array (or a
     * synthetic discriminator-free annotation when it is empty) to {@code BeforeConstant}. The
     * injection point is therefore a <b>constant value</b>, not an instruction reference, and the
     * preflight has to model {@code BeforeConstant}'s filter to answer "zero matches". Before this
     * record existed the candidate carried an empty {@code ats} list, {@link MixinLayoutAnalysis}
     * returned {@code NO_AT_UNRESOLVED}, and a required {@code @ModifyConstant} whose host constant had
     * been removed went to Mixin undecided (measured 2026-12-05 on alexscaves' {@code thunderHit}
     * hook).
     *
     * <p>Every discriminator is null when the annotation did not write it. An all-null spec is not
     * "no selector": Mixin then matches <b>every</b> constant of the handler's return type
     * ({@code BeforeConstant.validateDiscriminator} leaves {@code matchByType} as the return type).
     * {@code nullValue} is a {@code Boolean} rather than a {@code boolean} because an explicitly
     * written {@code nullValue = false} is a discriminator to Mixin (it stops type-based matching),
     * while an absent one is not.
     *
     * @param classValue            internal name of the {@code classValue} literal, or null
     * @param slice                 the constant's own {@code slice} id (empty = default)
     * @param expandZeroConditions  true when {@code expandZeroConditions} is non-empty; that path is
     *                              not modelled and makes the analysis refuse rather than guess
     * @param multiple              true when the element carries more than one {@code @Constant}; each
     *                              is a separate injection point and this model refuses rather than
     *                              look at only the first (which could wrongly disable a live hook)
     */
    public record ConstantSpec(Boolean nullValue, Integer intValue, Float floatValue, Long longValue,
            Double doubleValue, String stringValue, String classValue, int ordinal, String slice,
            boolean expandZeroConditions, boolean multiple) {}

    /**
     * One injector (or {@code @Overwrite}) of one mixin class, bound to one Minecraft target class.
     *
     * @param modId          the Fabric mod id the mixin config belongs to
     * @param configEntry    the {@code *.mixins.json} entry name inside the jar
     * @param mixinClass     the mixin class entry name inside the jar
     * @param mixinDisplay   the mixin name as the config declares it (what Mixin prints in its error)
     * @param injectorKind   {@code Inject} / {@code Redirect} / ... / {@code Overwrite}
     * @param injectorName   the annotated method's name
     * @param injectorDesc   the annotated method's descriptor
     * @param selectors      the {@code method = ...} values; {@code null} entries never occur
     * @param ats            the {@code @At} list, in declaration order; EMPTY for a MixinExtras
     *                       {@code constant = @Constant(...)} selector, which has no {@code @At}
     * @param slices         the {@code @Slice} declarations of the injector
     * @param effectiveRequire Mixin's own {@code requiredCallbackCount} basis: {@code @Inject.require}
     *                       when {@code >= 0}, otherwise {@code injectors.defaultRequire} of the
     *                       config ({@code 0} when unset -- measured in MixinConfig.java:88)
     * @param configRequired the config's {@code "required": true}, <b>after config inheritance</b>:
     *                       Mixin's {@code assignParent} sets {@code this.required =
     *                       requiredValue == null ? parent.required : requiredValue}, so a child that
     *                       omits the key inherits it (MixinConfig.java:512-513)
     * @param constantSelector true when the injector is a <b>MixinExtras</b> kind that declares
     *                       {@code constant = @Constant(...)} instead of {@code at = @At(...)}; that
     *                       path is resolved by MixinExtras, not by this preflight, and is reported
     *                       rather than stay silent. A core {@code @ModifyConstant} also uses
     *                       {@code constant}, but Mixin itself parses it: that case sets
     *                       {@link #constant} and leaves this flag false, because it IS modelled
     * @param constant       the core {@code @ModifyConstant} injection point, or {@code null} for
     *                       every other kind (see {@link ConstantSpec})
     * @param handlerShapeSpecial true when the handler's own parameter list carries an annotation
     *                       that changes the descriptor Mixin validates: {@code @Coerce} (Mixin's
     *                       subtype widening) or a MixinExtras sugar parameter ({@code @Local},
     *                       {@code @Share}, ...). The descriptor in the class file is then not the
     *                       descriptor Mixin sees at apply time, so the signature check refuses
     *                       instead of comparing the wrong list.
     * @param localNameCaptures the handler's MixinExtras {@code @Local(name = ...)} sugar
     *                       parameters. Distinct from {@code handlerShapeSpecial}: that flag only
     *                       says the descriptor is not comparable, while this list is the capture
     *                       the host LVT has to resolve by name. Empty for every other handler.
     */
    public record Candidate(String modId, String configEntry, String mixinClass, String mixinDisplay,
            String injectorKind, String injectorName, String injectorDesc, List<String> selectors,
            List<AtSpec> ats, List<SliceSpec> slices, int effectiveRequire, boolean configRequired,
            boolean constantSelector, int modifyArgIndex, ConstantSpec constant,
            boolean handlerShapeSpecial, List<LocalNameCapture> localNameCaptures) {}

    /**
     * One MixinExtras sugar parameter of a handler that captures a local <b>by name</b>.
     *
     * @param parameterIndex the handler parameter index (0-based over the descriptor's arguments)
     * @param name           the {@code @Local.name} the mod declared
     * @param type           the local's expected descriptor, from the parameter's own type
     *                       (a {@code Local*Ref} is mapped to the primitive it views)
     * @param argsOnly       {@code @Local.argsOnly}: the local must be one of the target method's
     *                       parameters, not any local in scope
     */
    public record LocalNameCapture(int parameterIndex, String name, String type, boolean argsOnly) {}

    /**
     * One mixin class declared by a mixin config, independent of whether it carries any injector.
     *
     * <p>The candidate index above only knows methods with an injection annotation, which is the
     * right population for the layout preflight. {@link MixinAccessorRepair} needs the classes
     * themselves, because a {@code @Accessor}/{@code @Invoker} mixin has no injector at all yet can
     * still be the first fatal the game reports. This record is filled by the same parse and is the
     * only place the two passes can disagree about which classes a config declares.
     *
     * @param modId        the Fabric mod id the config belongs to
     * @param configEntry  the mixin config entry name inside the jar
     * @param mixinClass   the mixin name as the config declares it
     * @param internalName the class file entry path (no {@code .class} suffix)
     * @param targets      the {@code @Mixin} target binary names, in declaration order
     */
    public record MixinClassRef(String modId, String configEntry, String mixinClass, String internalName,
            List<String> targets) {}

    private static final List<MixinClassRef> ALL_MIXIN_CLASSES = java.util.Collections
            .synchronizedList(new ArrayList<>());

    private static final Map<String, List<Candidate>> BY_TARGET_CLASS = new ConcurrentHashMap<>();

    /** Mixin class internal name -> the jar it was read from. See {@link #jarOfMixinClass}. */
    private static final Map<String, JarContents> JAR_OF_CLASS = new ConcurrentHashMap<>();
    private static final Set<String> INDEXED = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger CONFIGS = new AtomicInteger();
    private static final AtomicInteger MIXIN_CLASSES = new AtomicInteger();
    private static final AtomicInteger CANDIDATES = new AtomicInteger();
    private static final AtomicInteger FAILURES = new AtomicInteger();
    private static final AtomicInteger UNRESOLVED_PARENTS = new AtomicInteger();

    /**
     * Every mixin config this index was handed, whether or not it could be read.
     *
     * <p>The point of the counter is an accounting identity, not a statistic: a config that is
     * <em>declared</em> is either {@link #CONFIGS indexed}, {@link #REJECTED rejected}, or
     * {@link #MISSING missing}, and the three are printed together once per launch. Before this
     * existed, a config {@code fabric.mod.json} named could fall out of the index and the only
     * symptom was a Mixin {@code InjectionError} much later, in an unrelated-looking class.
     */
    private static final AtomicInteger PRESENTED = new AtomicInteger();

    /** Deduplicates {@link #PRESENTED}: one config read by two passes is still one config. */
    private static final Set<String> PRESENTED_KEYS = ConcurrentHashMap.newKeySet();

    /** Deduplicates {@link #CONFIGS}: a config registered at a jar root and declared is one config. */
    private static final Set<String> INDEXED_CONFIGS = ConcurrentHashMap.newKeySet();

    /** Configs that are declared but are not in the jar at all (a broken mod, not a parser problem). */
    private static final AtomicInteger MISSING = new AtomicInteger();

    /**
     * One mixin config this index refused to read.
     *
     * @param modId           the Fabric mod that declared it
     * @param config          the {@code *.mixins.json} entry name
     * @param source          the jar (or nested jar) it was read from
     * @param position        {@code line L, column C} from the reader
     * @param message         the reader's own message
     * @param mixinWouldReject false only when the construct is one Mixin's own Gson accepts and this
     *                        reader deliberately does not (see {@link Json.LenientGap}); the ledger
     *                        then says the loss is Forbric's, not the mod's
     */
    record Rejected(String modId, String config, String source, String position, String message,
            boolean mixinWouldReject) {}

    /** Keyed by {@code source!config} so the same broken config read twice is reported once. */
    private static final Map<String, Rejected> REJECTED = new ConcurrentHashMap<>();

    /** The on-disk ledger the other class loader (and a human) can read; see {@link #publishRejected}. */
    static final String MIXIN_CONFIG_REJECTED_FILE = "mixin-config-rejected.txt";

    /**
     * Parsed mixin configs seen anywhere during discovery, by resource name and by
     * {@code <source>!<name>}.
     *
     * <p>Exists because a {@code parent} routinely lives in a <b>different jar of the same mod</b>:
     * c2me declares all 21 of its module configs as children of {@code c2me.mixins.json}, and that
     * one file sits in a nested jar while the children sit in others. Mixin resolves every config
     * through one classpath, so the same name resolves the same way here; a per-jar view cannot see
     * it and would silently fall back to the child's own (absent) {@code required} and
     * {@code injectors.defaultRequire}, which under-counts fatal injectors -- measured on the real
     * c2me launch, before this map existed, as 19 unresolved chains and a watchdog injector reported
     * as not required when Mixin will fail on it.
     *
     * <p>The entry name alone is not enough, so the source-qualified form is stored too. The
     * unqualified {@code putIfAbsent} is a fallback for a child in jar B naming a parent in jar A,
     * where only the bare name is shared.
     */
    private static final Map<String, Map<String, Object>> ALL_CONFIGS = new ConcurrentHashMap<>();

    /** The raw bytes of every config in {@link #ALL_CONFIGS}, so a parent chain walk needs no I/O. */
    private static final Map<String, byte[]> ALL_CONFIG_BYTES = new ConcurrentHashMap<>();

    private MixinLayoutIndex() {}

    public static int size() {
        return CANDIDATES.get();
    }

    public static int targetClassCount() {
        return BY_TARGET_CLASS.size();
    }

    public static int configCount() {
        return CONFIGS.get();
    }

    public static int mixinClassCount() {
        return MIXIN_CLASSES.get();
    }

    public static int failureCount() {
        return FAILURES.get();
    }

    /** Configs whose {@code parent} chain could not be resolved; their inherited options are a guess. */
    public static int unresolvedParentCount() {
        return UNRESOLVED_PARENTS.get();
    }

    /** Configs this index was handed, read or not. See {@link #PRESENTED}. */
    public static int presentedCount() {
        return PRESENTED.get();
    }

    /** Configs that could not be read as a JSON object, by name. */
    public static List<Rejected> rejectedConfigs() {
        List<Rejected> out = new ArrayList<>(REJECTED.values());
        out.sort(java.util.Comparator.comparing(Rejected::modId).thenComparing(Rejected::config));
        return out;
    }

    /** How many distinct configs could not be read as a JSON object. */
    public static int rejectedCount() {
        return REJECTED.size();
    }

    /** Declared configs that are not present in the jar that declared them. */
    public static int missingCount() {
        return MISSING.get();
    }

    /**
     * The once-per-launch accounting for mixin configs.
     *
     * <p>{@code presented == indexed + rejected + missing} is the invariant. If it ever fails to add
     * up, a config was neither read nor named, which is the silent-absence defect this line exists to
     * catch.
     */
    public static String configCensus() {
        return "declared=" + PRESENTED.get()
                + " indexed=" + CONFIGS.get()
                + " rejected=" + REJECTED.size()
                + " missing=" + MISSING.get()
                + " failures=" + FAILURES.get();
    }

    /** Whether {@link #configCensus} adds up; false means a config was neither read nor named. */
    public static boolean accountingBalances() {
        return PRESENTED.get() == CONFIGS.get() + REJECTED.size() + MISSING.get();
    }

    /**
     * Records that one mixin config will not be indexed, loudly, and writes the ledger entry.
     *
     * <p>The line names the mod, the config, the jar, the reader's message and its position, and says
     * in words that the config carries no decision. That last sentence is the whole point: every
     * later pass works from this index, so a config missing from it is not "handled" anywhere, and
     * before this line existed nothing said so. {@code probe/evidence/REPAIR-VS-DISABLE-2026-11-22.md}
     * is the decision table that made the hole visible.
     */
    private static void rejectConfig(String modId, String config, String source, Throwable failure) {
        String key = source + "!" + config;
        var rejected = describe(modId, config, source, failure);
        if (REJECTED.putIfAbsent(key, rejected) != null) {
            return;
        }
        FAILURES.incrementAndGet();
        String verdict = rejected.mixinWouldReject()
                ? "Mixin would reject this too, so nothing that Mixin loads is lost by this."
                : "Mixin's own Gson ACCEPTS this config, so Mixin WILL apply it and this is a Forbric"
                        + " parser limitation, not a malformed mod.";
        Trace.error("mixin-config: REJECTED " + quoted(rejected.config()) + " of mod "
                + quoted(rejected.modId()) + " (" + rejected.source() + "): " + rejected.message()
                + " at " + rejected.position() + ". This config is NOT INDEXED and is therefore NOT"
                + " covered by any repair, pin, retarget or disable decision. " + verdict);
        publishRejected(rejected);
    }

    private static Rejected describe(String modId, String config, String source, Throwable failure) {
        String raw = failure.getMessage() == null ? failure.toString() : failure.getMessage();
        String position = "an unreported position";
        int marker = raw.lastIndexOf(" (line ");
        if (marker >= 0 && raw.endsWith(")")) {
            position = raw.substring(marker + 2, raw.length() - 1);
            raw = raw.substring(0, marker);
        }
        return new Rejected(modId == null || modId.isBlank() ? "(unknown mod)" : modId,
                config == null ? "(unknown config)" : config,
                source == null ? "(unknown source)" : source,
                position,
                raw,
                // Json.LenientGap is the one measured construct Mixin's Gson accepts and we do not.
                // Everything else the reader refuses, both Gson parsers refuse as well.
                !(failure instanceof Json.LenientGap));
    }

    private static String quoted(String s) {
        return "'" + s + "'";
    }

    /**
     * Appends one tab-separated entry per rejected config to {@code .forbric/mixin-config-rejected.txt}.
     *
     * <p>Same reason as {@code mixin-disabled.txt}: the class processor that reports and the reader
     * that discovers do not necessarily share a class loader, so the file is the loader-agnostic
     * record. A failure to write it must never break discovery.
     */
    private static void publishRejected(Rejected rejected) {
        try {
            java.nio.file.Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            java.nio.file.Path file = dir.resolve(".forbric").resolve(MIXIN_CONFIG_REJECTED_FILE);
            java.nio.file.Files.createDirectories(file.getParent());
            String line = rejected.modId() + "\t" + rejected.config() + "\t" + rejected.source()
                    + "\t" + rejected.position() + "\t"
                    + (rejected.mixinWouldReject() ? "mixin-would-reject" : "forbric-limitation")
                    + "\t" + rejected.message() + System.lineSeparator();
            java.nio.file.Files.writeString(file, line, java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-config: could not publish the rejection ledger entry for "
                    + rejected.modId() + " / " + rejected.config() + " (" + t + ")");
        }
    }

    public static boolean targets(String binaryClassName) {
        return BY_TARGET_CLASS.containsKey(binaryClassName);
    }

    /**
     * The jar a mixin class was indexed from, or {@code null} when it is not a mixin class this index saw.
     *
     * <p>Added for {@link InjectedInterfaceIndex}: a mixin class's declared interfaces are the interfaces Mixin
     * will add to its target, and those bytes live in a mod jar, which the transformation bytecode provider does
     * not serve.
     */
    static JarContents jarOfMixinClass(String internalName) {
        return JAR_OF_CLASS.get(internalName);
    }

    /**
     * Every mixin class this index saw, with its internal name and its targets.
     *
     * <p>Added for {@link InjectedInterfaceIndex}, which needs the mixin's internal name and the target's kind.
     * It cannot use {@link #candidates(String)} for that: the candidate record carries a display-oriented name,
     * and the measured result of keying on it was {@code candidatesRead=0 candidatesMissing=25} - every single
     * lookup missing while the index plainly held 25 mixin classes.
     */
    static java.util.Collection<MixinClassRef> allMixinClasses() {
        return List.copyOf(ALL_MIXIN_CLASSES);
    }

    /**
     * Every host class the index has bindings for.
     *
     * <p>Added 2026-10-25 for the derivation pass, which starts from "everything we know" rather than from one
     * class name: it walks these and asks, per candidate, whether every {@code @At} resolves to zero matches
     * against the game's own class files.
     */
    public static java.util.Set<String> targetClassNames() {
        return java.util.Set.copyOf(BY_TARGET_CLASS.keySet());
    }
    public static List<Candidate> candidates(String binaryClassName) {
        return BY_TARGET_CLASS.getOrDefault(binaryClassName, List.of());
    }

    /**
     * Every mixin class one mod's configs declared are indexed for, in index order.
     *
     * <p>Used by {@link MixinAccessorRepair}: an {@code @Accessor} mixin contributes no
     * {@link Candidate}, so a pass that started from {@link #targetClassNames()} would never see it.
     * The list is filtered by the caller's own jar/config boundary, exactly like the candidate walk.
     */
    public static List<MixinClassRef> mixinClasses(String modId, List<String> configNames) {
        List<MixinClassRef> out = new ArrayList<>();
        synchronized (ALL_MIXIN_CLASSES) {
            for (MixinClassRef ref : ALL_MIXIN_CLASSES) {
                if (modId.equals(ref.modId()) && configNames.contains(ref.configEntry())) {
                    out.add(ref);
                }
            }
        }
        return out;
    }

    /**
     * Indexes every mixin of one Fabric jar (or one extracted nested jar).
     *
     * <p>Called from {@link FabricModFileReader#convert} for the same jar the reader is already
     * holding, so no extra I/O is introduced beyond the mixin configs and mixin classes themselves.
     * Failures are counted and logged; they never abort the conversion, because a jar whose mixins
     * cannot be read is exactly the jar FML must still be allowed to try.
     */
    public static void index(JarContents jar, String source, String modId, List<String> configNames, boolean clientSide) {
        // Register every root-level config of this jar FIRST, declared or not. c2me's parent
        // `c2me.mixins.json` is declared by nothing, so without this it is never opened and all 21
        // child chains come back unresolved.
        registerRootConfigs(jar, source, modId);
        for (String configName : configNames) {
            String key = source + "!" + configName;
            if (!INDEXED.add(key)) {
                continue;
            }
            try {
                indexConfig(jar, source, modId, configName, clientSide);
            } catch (Throwable t) {
                FAILURES.incrementAndGet();
                Trace.warn("mixin-layout: could not index " + configName + " of " + modId
                        + " (" + source + "): " + t);
            }
        }
    }

    /**
     * The effective options of one mixin config, <b>after inheritance</b>.
     *
     * <p>This exists because "c2me: 3 lost, 0 fatal" was measured to be <b>wrong</b>, and wrong in a
     * way that under-counts the exact thing the preflight is for
     * ({@code probe/evidence/FABRIC-MOD-EFFECT-2026-10-06.md} 4, {@code JE26.2-lifecycle-interface-map.md}
     * 7.1.16). {@code parent} is <b>core Mixin</b>, not MixinSquared: {@code MixinConfig} has
     * {@code parentName} / {@code getParentName()} / {@code assignParent(Config)}. Two MiXin rules
     * make the raw per-file values insufficient:
     *
     * <pre>
     *   // MixinConfig.assignParent, MixinConfig.java:512-513
     *   this.required = this.requiredValue == null ? this.parent.required
     *                  : this.requiredValue.booleanValue() &amp;&amp; !env.getOption(IGNORE_REQUIRED);
     *
     *   // MixinConfig.InjectorOptions.mergeFrom, MixinConfig.java:123-126
     *   if (this.defaultRequireValue == 0) this.defaultRequireValue = parent.defaultRequireValue;
     * </pre>
     *
     * <p>So a child that omits {@code required} inherits its parent's, and a child whose
     * {@code injectors.defaultRequire} is 0 inherits the parent's. An analyzer that reads one JSON
     * file in isolation therefore reports {@code required=false, defaultRequire=0} for every child of a
     * {@code required:true, defaultRequire:1} parent -- which is exactly c2me's shape, and exactly
     * why its fatal count came out 0.
     */
    record ConfigOptions(boolean required, int defaultRequire, String resolvedThrough) {}

    private static final int MAX_PARENT_DEPTH = 16;

    /**
     * Resolves a config's inherited options by walking {@code parent} upward, over every config seen
     * during discovery <b>and</b>, as a fallback, over the jar the walking config came from.
     *
     * <p>That fallback is what c2me needs. Its 21 module configs name {@code c2me.mixins.json} as
     * their parent; that file lives in a different nested jar, and discovery may reach the children
     * before the parent, so a registry-only lookup reports the chain unresolved and silently falls
     * back to the child's own (absent) options. Reading the parent out of the jar that declared the
     * child removes that ordering dependence entirely.
     *
     * <p>Deliberately conservative in the direction that matters: a {@code parent} that cannot be
     * read, or a chain longer than {@link #MAX_PARENT_DEPTH} (which is what an indirect
     * {@code child -> parent -> child} loop looks like from here), stops the walk and the caller is
     * told which names were unresolved rather than being handed a silent default.
     */
    private static ConfigOptions resolveOptions(String configName, JarContents jar, List<String> chain,
            List<String> unresolved) {
        if (chain.contains(configName) || chain.size() >= MAX_PARENT_DEPTH) {
            unresolved.add(configName + " (parent cycle or chain deeper than " + MAX_PARENT_DEPTH + ")");
            return new ConfigOptions(false, 0, String.join(" -> ", chain));
        }
        chain.add(configName);
        ConfigAndBytes cb = lookupConfig(configName, jar, unresolved);
        if (cb == null) {
            return new ConfigOptions(false, 0, String.join(" -> ", chain));
        }
        Map<String, Object> config = cb.config();
        ConfigOptions self = new ConfigOptions(
                Boolean.TRUE.equals(config.get("required")),
                injectorDefaultRequire(config),
                String.join(" -> ", chain));
        String parent = Json.optString(config, "parent");
        if (parent == null || parent.isBlank()) {
            return self;
        }
        ConfigOptions up = resolveOptions(parent, jar, chain, unresolved);
        // MixinConfig.assignParent: the key being ABSENT is what inherits, not the key being false.
        boolean required = config.get("required") == null ? up.required() : self.required();
        // InjectorOptions.mergeFrom: 0 means "unset" and therefore inherits.
        int defaultRequire = self.defaultRequire() == 0 ? up.defaultRequire() : self.defaultRequire();
        return new ConfigOptions(required, defaultRequire,
                self.resolvedThrough() + " -> " + up.resolvedThrough());
    }

    /** A config's parsed form together with the bytes it was parsed from, so a walk needs one lookup. */
    private record ConfigAndBytes(Map<String, Object> config, byte[] bytes) {}

    /**
     * Registers every mixin config this jar carries at its ROOT, whether or not
     * {@code fabric.mod.json} names it.
     *
     * <p>This is what makes c2me's parent resolvable. {@code c2me.mixins.json} sits inside the
     * {@code c2me-base} nested jar but <b>nothing declares it</b> -- it is a parent-only config, and
     * Mixin pulls it in solely because 21 children name it in their own {@code parent} key. Discovery
     * never asks the indexer to open it, so it was invisible and every one of the 21 chains came back
     * unresolved.
     *
     * <p>Mixin finds it because Mixin scans the whole classpath for {@code *.mixins.json} resources.
     * Registering every root-level config of every jar is the same population, and it costs one
     * {@code names()} walk of a jar that has already been opened.
     */
    private static void registerRootConfigs(JarContents jar, String source, String modId) {
        List<String> candidates = new ArrayList<>();
        try {
            jar.visitContent((relativePath, resource) -> {
                if (relativePath != null && !relativePath.contains("/") && relativePath.endsWith(".mixins.json")) {
                    candidates.add(relativePath);
                }
            });
        } catch (Throwable t) {
            Trace.warn("mixin-layout: could not enumerate the mixin configs of " + source
                    + " (" + t + "); a parent-only config in this jar may be unresolvable");
            return;
        }
        for (String n : candidates) {
            if (ALL_CONFIGS.containsKey(source + "!" + n) || ALL_CONFIGS.containsKey(n)) {
                continue;
            }
            byte[] raw = readConfigBytes(jar, n);
            Map<String, Object> parsed = parseConfigObject(raw, modId, n, source);
            if (parsed == null) {
                continue;
            }
            ALL_CONFIGS.putIfAbsent(n, parsed);
            ALL_CONFIGS.putIfAbsent(source + "!" + n, parsed);
            ALL_CONFIG_BYTES.putIfAbsent(n, raw);
            ALL_CONFIG_BYTES.putIfAbsent(source + "!" + n, raw);
            Trace.info("mixin-layout: registered parent candidate " + n + " of " + source
                    + " (not declared in fabric.mod.json; Mixin finds it on the classpath)");
        }
    }

    /**
     * Finds a config by {@code source!name}, by {@code name}, by bare file name across every config
     * seen so far, and finally by reading it out of {@code jar} -- the jar the <em>walking</em> config
     * came from.
     *
     * <p>The last two forms are the ones c2me needs: its children live in 21 different nested jars and
     * all name {@code c2me.mixins.json}, which lives in one of them. Two configs sharing a file name
     * are ambiguous and are reported rather than silently resolved to whichever was seen first.
     */
    private static ConfigAndBytes lookupConfig(String name, JarContents jar, List<String> unresolved) {
        Map<String, Object> config = ALL_CONFIGS.get(name);
        if (config != null) {
            return new ConfigAndBytes(config, ALL_CONFIG_BYTES.get(name));
        }
        int bang = name.indexOf('!');
        String bare = bang >= 0 ? name.substring(bang + 1) : name;
        config = ALL_CONFIGS.get(bare);
        if (config != null) {
            return new ConfigAndBytes(config, ALL_CONFIG_BYTES.get(bare));
        }
        Map<String, Object> hit = null;
        String hitKey = null;
        for (Map.Entry<String, Map<String, Object>> e : ALL_CONFIGS.entrySet()) {
            String key = e.getKey();
            if (key.endsWith("/" + bare) || key.equals(bare) || key.endsWith("!" + bare)) {
                if (hit != null && hit != e.getValue()) {
                    unresolved.add(bare + " (AMBIGUOUS: several configs share this file name)");
                    return null;
                }
                hit = e.getValue();
                hitKey = key;
            }
        }
        if (hit != null) {
            return new ConfigAndBytes(hit, ALL_CONFIG_BYTES.get(hitKey));
        }
        byte[] raw = readConfigBytes(jar, name);
        if (raw == null && !name.equals(bare)) {
            raw = readConfigBytes(jar, bare);
        }
        Map<String, Object> parsed;
        if (raw == null) {
            parsed = null;
        } else if (alreadyRejected(name)) {
            // This config was already named and counted by the pass that owns it; a second line from a
            // parent-chain lookup would be noise, not evidence.
            return null;
        } else {
            parsed = parseConfigObject(raw, "(a parent chain)", name, "a parent-chain lookup");
        }
        if (parsed == null) {
            unresolved.add(name + " (not present in this jar tree)");
            return null;
        }
        return new ConfigAndBytes(parsed, raw);
    }

    private static byte[] readConfigBytes(JarContents jar, String name) {
        try {
            return jar.readFile(name);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Reads one config, reporting a refusal instead of swallowing it.
     *
     * <p>This used to {@code catch (Throwable) { return null; }} with no message, which is how a
     * config could leave the index without anybody being told. A {@code null} return now always
     * means "reported, counted, and in the ledger".
     */
    private static Map<String, Object> parseConfigObject(byte[] raw, String modId, String configName,
            String source) {
        if (raw == null) {
            return null;
        }
        presented(source, configName);
        try {
            Object parsed = Json.parse(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> rawMap)) {
                rejectConfig(modId, configName, source,
                        new IllegalArgumentException("the top-level value is " + Json.typeName(parsed)
                                + ", not a JSON object"));
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) rawMap;
            if (INDEXED_CONFIGS.add(source + "!" + configName)) {
                CONFIGS.incrementAndGet();
            }
            return config;
        } catch (Throwable t) {
            rejectConfig(modId, configName, source, t);
            return null;
        }
    }

    private static void presented(String source, String configName) {
        if (PRESENTED_KEYS.add(source + "!" + configName)) {
            PRESENTED.incrementAndGet();
        }
    }

    private static boolean alreadyRejected(String configName) {
        for (Rejected r : REJECTED.values()) {
            if (r.config().equals(configName)) {
                return true;
            }
        }
        return false;
    }

    private static int injectorDefaultRequire(Map<String, Object> config) {
        if (config.get("injectors") instanceof Map<?, ?> injOpts
                && injOpts.get("defaultRequire") instanceof Number n) {
            return n.intValue();
        }
        return 0;
    }

    private static void indexConfig(JarContents jar, String source, String modId, String configName,
            boolean clientSide) throws IOException {
        byte[] raw = readConfigBytes(jar, configName);
        if (raw == null) {
            presented(source, configName);
            MISSING.incrementAndGet();
            FAILURES.incrementAndGet();
            Trace.error("mixin-config: MISSING " + quoted(configName) + " of mod " + quoted(modId)
                    + ": " + source + " does not contain it. This config is NOT INDEXED and is therefore"
                    + " NOT covered by any repair, pin, retarget or disable decision. Mixin would not find"
                    + " it either, so nothing that Mixin loads is lost by this.");
            return;
        }
        // A refusal is reported, counted and written to .forbric/mixin-config-rejected.txt inside;
        // a null here is never silence.
        Map<String, Object> config = parseConfigObject(raw, modId, configName, source);
        if (config == null) {
            return;
        }
        ALL_CONFIGS.putIfAbsent(configName, config);
        ALL_CONFIGS.putIfAbsent(source + "!" + configName, config);
        ALL_CONFIG_BYTES.putIfAbsent(configName, raw);
        ALL_CONFIG_BYTES.putIfAbsent(source + "!" + configName, raw);
        List<String> unresolved = new ArrayList<>();
        ConfigOptions options = resolveOptions(configName, jar, new ArrayList<>(), unresolved);
        if (!unresolved.isEmpty()) {
            UNRESOLVED_PARENTS.incrementAndGet();
            Trace.warn("mixin-layout: " + configName + " of " + modId + " could not resolve its parent"
                    + " chain (" + unresolved + "); its inherited required/defaultRequire are reported as"
                    + " the values this file carries, which may under-count fatal injectors");
        }
        String pkg = Json.optString(config, "package");
        if (pkg == null) {
            pkg = "";
        }
        // CONFIGS is incremented by parseConfigObject on a successful read, deduplicated by
        // source!config, so `declared = indexed + rejected + missing` adds up exactly once per config.

        // The `client` list only applies on a client; on a dedicated server Mixin never selects
        // those mixins, so indexing them there would manufacture findings that cannot happen.
        List<String> names = new ArrayList<>();
        addAll(names, config.get("mixins"));
        addAll(names, config.get("server"));
        if (clientSide) {
            addAll(names, config.get("client"));
        }

        if (names.isEmpty() && !pkg.isBlank()) {
            // Mixin plugins may supply the class list dynamically through getMixins() instead of
            // declaring `mixins`/`client`/`server` in the JSON. The static index cannot execute a
            // plugin, so scan the config package for classes carrying @Mixin. This is the generic
            // form of the dynamic-list case and keeps the index populated for the retarget pass.
            String root = pkg.replace('.', '/') + "/";
            List<String> discovered = new ArrayList<>();
            try {
                jar.visitContent((relativePath, resource) -> {
                    if (relativePath != null && relativePath.startsWith(root) && relativePath.endsWith(".class")
                            && !relativePath.contains("$")) {
                        discovered.add(relativePath);
                    }
                });
            } catch (Throwable t) {
                FAILURES.incrementAndGet();
                Trace.warn("mixin-layout: could not scan dynamic mixin package " + pkg + " of " + configName
                        + " in " + source + " (" + t + ")");
            }
            Collections.sort(discovered);
            int indexed = 0;
            for (String entry : discovered) {
                byte[] bytes = jar.readFile(entry);
                if (bytes == null || !hasMixinAnnotation(bytes)) {
                    continue;
                }
                String name = entry.substring(root.length(), entry.length() - ".class".length()).replace('/', '.');
                try {
                    indexMixinClass(jar, bytes, modId, configName, name, pkg, options.required(),
                            options.defaultRequire());
                    MIXIN_CLASSES.incrementAndGet();
                    indexed++;
                } catch (Throwable t) {
                    FAILURES.incrementAndGet();
                    Trace.warn("mixin-layout: could not parse dynamic mixin " + name + " of " + configName + ": " + t);
                }
            }
            Trace.info("mixin-layout: " + configName + " of " + modId + " has no static mixin list; scanned "
                    + discovered.size() + " class(es) in " + pkg + " and indexed " + indexed
                    + " dynamic @Mixin class(es)");
            return;
        }

        for (String name : names) {
            String entry = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + name.replace('.', '/') + ".class";
            byte[] bytes = jar.readFile(entry);
            if (bytes == null) {
                FAILURES.incrementAndGet();
                Trace.warn("mixin-layout: " + configName + " of " + modId + " lists mixin " + name
                        + " but " + source + " has no " + entry);
                continue;
            }
            try {
                indexMixinClass(jar, bytes, modId, configName, name, pkg, options.required(),
                        options.defaultRequire());
                MIXIN_CLASSES.incrementAndGet();
            } catch (Throwable t) {
                FAILURES.incrementAndGet();
                Trace.warn("mixin-layout: could not parse mixin " + name + " of " + configName + ": " + t);
            }
        }
    }

    private static void addAll(List<String> out, Object value) {
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof String s) {
                    out.add(s);
                }
            }
        } else if (value instanceof String s) {
            out.add(s);
        }
    }

    private static boolean hasMixinAnnotation(byte[] bytes) {
        try {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return findAnnotation(node.visibleAnnotations, MIXIN) != null
                    || findAnnotation(node.invisibleAnnotations, MIXIN) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void indexMixinClass(JarContents jar, byte[] bytes, String modId, String configEntry,
            String displayName, String pkg, boolean configRequired, int defaultRequire) {
        ClassNode cn = new ClassNode();
        new ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        AnnotationNode mixin = findAnnotation(cn.visibleAnnotations, MIXIN);
        if (mixin == null) {
            mixin = findAnnotation(cn.invisibleAnnotations, MIXIN); // @Mixin is RetentionPolicy.CLASS
        }
        if (mixin == null) {
            return;
        }
        List<String> targets = new ArrayList<>();
        Object value = value(mixin, "value");
        List<Object> types = new ArrayList<>();
        if (value instanceof Type) {
            types.add(value);
        } else if (value instanceof List<?> list) {
            types.addAll(list);
        }
        for (Object o : types) {
            if (o instanceof Type t) {
                targets.add(t.getClassName());
            }
        }
        for (String s : strings(value(mixin, "targets"))) {
            targets.add(s.replace('/', '.'));
        }
        if (targets.isEmpty()) {
            return;
        }

        String prefix = pkg == null || pkg.isBlank() ? "" : pkg.replace('.', '/') + "/";
        String mixinInternalName = prefix + displayName.replace('.', '/');
        ALL_MIXIN_CLASSES.add(new MixinClassRef(modId, configEntry, displayName,
                mixinInternalName, List.copyOf(targets)));

        // Remember which jar this mixin class came from. Added 2026-11-20 for InjectedInterfaceIndex, which has to
        // read a mixin class's own INTERFACES - that is the set Mixin will inject into the target - and cannot use
        // the transformation BytecodeProvider for it: measured on the FO pack that provider resolves host classes
        // only, and all 25 mixin classes standing on interface targets came back null (candidatesRead=0,
        // candidatesMissing=25). The jar handle is already in hand at this exact point, so it costs one map put.
        if (jar != null) {
            JAR_OF_CLASS.put(mixinInternalName, jar);
        }

        for (MethodNode m : cn.methods) {
            List<AnnotationNode> anns = new ArrayList<>();
            if (m.visibleAnnotations != null) {
                anns.addAll(m.visibleAnnotations);
            }
            if (m.invisibleAnnotations != null) {
                anns.addAll(m.invisibleAnnotations);
            }
            for (AnnotationNode a : anns) {
                String kind = simpleKind(a.desc);
                if (kind == null) {
                    continue;
                }
                List<AtSpec> ats = new ArrayList<>();
                for (AnnotationNode at : annotations(value(a, "at"))) {
                    ats.add(toAtSpec(at));
                }
                List<SliceSpec> slices = new ArrayList<>();
                for (AnnotationNode s : annotations(value(a, "slice"))) {
                    slices.add(new SliceSpec(
                            str(value(s, "id")),
                            toAtSpec(value(s, "from")),
                            toAtSpec(value(s, "to"))));
                }
                List<String> selectors = strings(value(a, "method"));
                if (selectors.isEmpty()) {
                    selectors = strings(value(a, "target"));
                }
                if (OVERWRITE.equals(kind)) {
                    selectors = List.of(m.name + m.desc);
                }
                if (selectors.isEmpty()) {
                    continue;
                }
                // A MixinExtras `constant = @Constant(...)` selector is a real injector with NO
                // @At. It must be indexed, and its ats list stays empty on purpose: the preflight
                // reads that emptiness as "unresolved, report it", never as "clean".
                boolean constantSelector = isConstantSelectorKind(kind) && value(a, "constant") != null;
                Integer requireAnn = integer(value(a, "require"));
                int effectiveRequire = requireAnn != null ? requireAnn : defaultRequire;
                // @ModifyArg's `index` names the wrapped call's argument that is replaced. Its validity
                // is checked against the descriptor of the instruction actually selected, not assumed
                // (Mixin's ModifyArgInjector.findArgIndex throws when it is out of range or its type is
                // not the handler's return type).
                Integer argIndex = integer(value(a, "index"));
                Candidate candidate = new Candidate(modId, configEntry, displayName, displayName,
                        kind, m.name, m.desc, List.copyOf(selectors), List.copyOf(ats), List.copyOf(slices),
                        effectiveRequire, configRequired, constantSelector,
                        argIndex == null ? -1 : argIndex,
                        constantSpec(kind, value(a, "constant")),
                        handlerShapeSpecial(m), localNameCaptures(m));
                for (String target : targets) {
                    BY_TARGET_CLASS.computeIfAbsent(target, k -> Collections.synchronizedList(new ArrayList<>()))
                            .add(candidate);
                    CANDIDATES.incrementAndGet();
                }
            }
        }
    }

    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String OVERWRITE = "Overwrite";

    private static final Map<String, String> KIND_BY_DESC = new LinkedHashMap<>();

    static {
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/Inject;", "Inject");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/Redirect;", "Redirect");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/ModifyArg;", "ModifyArg");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/ModifyArgs;", "ModifyArgs");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/ModifyConstant;", "ModifyConstant");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/injection/ModifyVariable;", "ModifyVariable");
        KIND_BY_DESC.put("Lorg/spongepowered/asm/mixin/Overwrite;", "Overwrite");
        // ---- MixinExtras injectors ---------------------------------------------------------
        // Omitting these is what made the preflight blind to c2me's second fatal, and the omission
        // was load-bearing rather than cosmetic: the preflight indexed 0 of the bundle's 174
        // MixinExtras injectors while the analyzer that produced the assessment's numbers resolved
        // them. The three facts that make the same resolution rule correct for them are measured,
        // not assumed (probe/evidence/FABRIC-API-SURFACE-ASSESSMENT-2026-10-06.md 11.2, from
        // mixinextras-neoforge-0.5.4.jar, the exact version FML ships):
        //
        //   1. @WrapOperation/@ModifyExpressionValue/@ModifyReceiver/@ModifyReturnValue/
        //      @WrapWithCondition each declare @At with Mixin's OWN
        //      org.spongepowered.asm.mixin.injection.At type -- javap -v gives
        //      `public abstract org.spongepowered.asm.mixin.injection.At[] at();` -- and the same
        //      method/slice/require/expect/allow/order members as @Redirect.
        //   2. When the selector key is "at", WrapOperationInjectionInfo.parseInjectionPoints
        //      delegates straight to the superclass (`atKey.equals("at")` -> invokespecial
        //      MixinExtrasLateInjectionInfo.parseInjectionPoints), i.e. to Mixin's own
        //      InjectionInfo.parseInjectionPoints. Only the "constant" key takes a different path.
        //   3. All of them extend Mixin's own injection.code.Injector, so MixinExtras changes what
        //      happens AFTER the instruction is found, not how it is found.
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;", "ModifyExpressionValue");
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/ModifyReceiver;", "ModifyReceiver");
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;", "ModifyReturnValue");
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/WrapOperation;", "WrapOperation");
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;", "WrapOperation");
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/v2/WrapWithCondition;", "WrapWithCondition");
        // @WrapMethod replaces a whole target method and requires the wrapper signature to match it.
        // When the host method is absent MixinExtras throws InvalidInjectionException during APPLY,
        // so it must be indexed like every other injector to be name-disableable.
        KIND_BY_DESC.put("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;", "WrapMethod");
    }

    /**
     * MixinExtras injector annotations whose selector may be {@code constant = @Constant(...)}
     * instead of {@code at = @At(...)}.
     *
     * <p>Those carry <b>no</b> {@code @At} at all, and MixinExtras routes them through its own
     * constant path, which this preflight does not resolve. Indexing them as ordinary injectors
     * would hand {@link MixinLayoutAnalysis} an empty {@code @At} list, and
     * {@link MixinLayoutAnalysis#analyse} returns {@code UNSUPPORTED} for that -- i.e. silence.
     * Silence is the one outcome this layer must never produce for an unparsed selector, so the
     * distinction is recorded on the candidate instead and reported as {@code NO_AT_UNRESOLVED}:
     * never clean, never a claim of a loss. The rule is stated over the annotation's own member
     * set, not over any particular mod.
     */
    private static boolean isConstantSelectorKind(String kind) {
        return "ModifyExpressionValue".equals(kind)
                || "ModifyReturnValue".equals(kind)
                || "WrapOperation".equals(kind)
                || "WrapWithCondition".equals(kind)
                || "ModifyReceiver".equals(kind);
    }

    /**
     * Whether a handler parameter carries {@code @Coerce} or a MixinExtras sugar annotation.
     *
     * <p>Both change the descriptor Mixin validates: {@code @Coerce} permits a subtype widening,
     * and MixinExtras replaces a sugar parameter with its own type before Mixin sees the handler.
     * A static comparison of the class file's descriptor against the target arguments would then be
     * a comparison of the wrong list, so the signature check refuses these hooks rather than guess.
     */
    private static boolean handlerShapeSpecial(MethodNode handler) {
        return parameterHas(handler.visibleParameterAnnotations, "Lorg/spongepowered/asm/mixin/injection/Coerce;")
                || parameterHas(handler.invisibleParameterAnnotations, "Lorg/spongepowered/asm/mixin/injection/Coerce;")
                || parameterHasPrefix(handler.visibleParameterAnnotations, "Lcom/llamalad7/mixinextras/sugar/")
                || parameterHasPrefix(handler.invisibleParameterAnnotations, "Lcom/llamalad7/mixinextras/sugar/");
    }

    private static boolean parameterHas(List<AnnotationNode>[] parameterAnnotations, String desc) {
        if (parameterAnnotations == null) {
            return false;
        }
        for (List<AnnotationNode> annotations : parameterAnnotations) {
            if (annotations == null) {
                continue;
            }
            for (AnnotationNode annotation : annotations) {
                if (annotation != null && desc.equals(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean parameterHasPrefix(List<AnnotationNode>[] parameterAnnotations, String prefix) {
        if (parameterAnnotations == null) {
            return false;
        }
        for (List<AnnotationNode> annotations : parameterAnnotations) {
            if (annotations == null) {
                continue;
            }
            for (AnnotationNode annotation : annotations) {
                if (annotation != null && annotation.desc.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final String SUGAR_LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";

    /**
     * The handler parameters that capture a local by name, in parameter order.
     *
     * <p>Only the name-based form is recorded. MixinExtras' {@code LocalVariableDiscriminator}
     * ignores {@code name} as soon as an explicit {@code ordinal} or {@code index} is present, so a
     * capture that also pins one of those is not a name-based capture and is left to that
     * discriminator.
     *
     * <p>The expected local type comes from the parameter's own descriptor. MixinExtras also accepts
     * a {@code Local*Ref} parameter as a mutable view of a primitive local; those are mapped to the
     * primitive, since that is the type the LVT stores. A raw {@code LocalRef} (whose target type is
     * in the generic signature only) is kept as-is and the resolution refuses it rather than guess.
     */
    static List<LocalNameCapture> localNameCaptures(MethodNode handler) {
        List<LocalNameCapture> out = new ArrayList<>();
        Type[] args = Type.getArgumentTypes(handler.desc);
        collectNameCaptures(handler.visibleParameterAnnotations, args, out);
        collectNameCaptures(handler.invisibleParameterAnnotations, args, out);
        out.sort(java.util.Comparator.comparingInt(LocalNameCapture::parameterIndex));
        return List.copyOf(out);
    }

    private static void collectNameCaptures(List<AnnotationNode>[] parameterAnnotations, Type[] args,
            List<LocalNameCapture> out) {
        if (parameterAnnotations == null) {
            return;
        }
        for (int p = 0; p < parameterAnnotations.length && p < args.length; p++) {
            List<AnnotationNode> annotations = parameterAnnotations[p];
            if (annotations == null) {
                continue;
            }
            for (AnnotationNode annotation : annotations) {
                if (annotation == null || !SUGAR_LOCAL.equals(annotation.desc)) {
                    continue;
                }
                List<String> names = stringList(annotationValue(annotation, "name"));
                if (names.isEmpty()) {
                    continue;
                }
                Integer ordinal = integer(annotationValue(annotation, "ordinal"));
                Integer index = integer(annotationValue(annotation, "index"));
                if ((ordinal != null && ordinal >= 0) || (index != null && index >= 0)) {
                    continue;
                }
                boolean argsOnly = Boolean.TRUE.equals(annotationValue(annotation, "argsOnly"));
                out.add(new LocalNameCapture(p, names.get(0), localType(args[p].getDescriptor()), argsOnly));
            }
        }
    }

    /** A MixinExtras {@code Local*Ref} parameter views a primitive local; map it to that primitive. */
    static String localType(String descriptor) {
        return switch (descriptor) {
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalBooleanRef;" -> "Z";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalByteRef;" -> "B";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalCharRef;" -> "C";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalShortRef;" -> "S";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalIntRef;" -> "I";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalFloatRef;" -> "F";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalLongRef;" -> "J";
            case "Lcom/llamalad7/mixinextras/sugar/ref/LocalDoubleRef;" -> "D";
            default -> descriptor;
        };
    }

    private static String simpleKind(String desc) {
        return KIND_BY_DESC.get(desc);
    }

    /**
     * The injector kind of an annotation descriptor, or {@code null} if it is not an injector.
     *
     * <p>Package-private so {@link MixinSelectorRepair} reads the <b>same</b> annotation set as the
     * diagnosis does. Two copies of this table would be two chances to disagree about which
     * annotations are injectors, and the repair would then be applied to something the preflight
     * never saw.
     */
    static String injectorKind(String annotationDesc) {
        return KIND_BY_DESC.get(annotationDesc);
    }

    /** See {@link #isConstantSelectorKind(String)}; shared for the same reason as {@link #injectorKind}. */
    static boolean isConstantSelector(String kind) {
        return isConstantSelectorKind(kind);
    }

    /** See {@link #toAtSpec(Object)}; widened so the repair reads {@code @At} the diagnosis' way. */
    static AtSpec atSpec(Object annotationNode) {
        return toAtSpec(annotationNode);
    }

    /** See {@link #annotations(Object)}. */
    static List<AnnotationNode> annotationList(Object value) {
        return annotations(value);
    }

    /** See {@link #strings(Object)}. */
    static List<String> stringList(Object value) {
        return strings(value);
    }

    /** See {@link #value(AnnotationNode, String)}. */
    static Object annotationValue(AnnotationNode annotation, String key) {
        return value(annotation, key);
    }

    private static AnnotationNode findAnnotation(List<AnnotationNode> list, String desc) {
        if (list == null) {
            return null;
        }
        for (AnnotationNode a : list) {
            if (desc.equals(a.desc)) {
                return a;
            }
        }
        return null;
    }

    private static AtSpec toAtSpec(Object o) {
        if (!(o instanceof AnnotationNode at)) {
            return null;
        }
        return new AtSpec(str(value(at, "value")), str(value(at, "target")),
                intOr(value(at, "ordinal"), -1), str(value(at, "slice")));
    }

    /**
     * The model of a core {@code @ModifyConstant}'s injection point, or {@code null} when the kind is
     * not the core constant injector.
     *
     * <p>Exposed to {@link MixinSelectorRepair} so the repair pass reads the same annotation fact as
     * the diagnosis instead of deciding whether a constant hook is a bare-name overload problem (it
     * is not: its injection point is a value, not an {@code @At} reference).
     */
    static ConstantSpec constantSpec(String kind, Object constantValue) {
        if (!"ModifyConstant".equals(kind)) {
            return null;
        }
        return toConstantSpec(constantValue);
    }

    /** See {@link ConstantSpec}; also used by {@link MixinSelectorRepair}. */
    static ConstantSpec constantSpec(AnnotationNode injector, String kind) {
        return injector == null ? null : constantSpec(kind, value(injector, "constant"));
    }

    private static ConstantSpec toConstantSpec(Object o) {
        List<AnnotationNode> constants = annotations(o);
        if (constants.isEmpty()) {
            // @ModifyConstant with no discriminator: Mixin synthesises a @Constant carrying only
            // `log = true`, and BeforeConstant then matches every constant of the handler's return
            // type. The all-null spec is exactly that, not "no selector".
            return new ConstantSpec(null, null, null, null, null, null, null, -1, null, false, false);
        }
        AnnotationNode c = constants.get(0);
        Object expand = value(c, "expandZeroConditions");
        boolean expands = expand instanceof List<?> list ? !list.isEmpty()
                : expand instanceof String[];
        Object classValue = value(c, "classValue");
        return new ConstantSpec(
                value(c, "nullValue") instanceof Boolean b ? b : null,
                integer(value(c, "intValue")),
                value(c, "floatValue") instanceof Float f ? f : null,
                value(c, "longValue") instanceof Long l ? l : null,
                value(c, "doubleValue") instanceof Double d ? d : null,
                str(value(c, "stringValue")),
                classValue instanceof Type t ? t.getInternalName() : null,
                intOr(value(c, "ordinal"), -1),
                str(value(c, "slice")),
                expands,
                constants.size() > 1);
    }

    /** See {@code MixinScope}: ASM stores a single-element annotation array as the bare element. */
    private static List<AnnotationNode> annotations(Object o) {
        List<AnnotationNode> out = new ArrayList<>();
        if (o instanceof AnnotationNode a) {
            out.add(a);
        } else if (o instanceof List<?> list) {
            for (Object x : list) {
                if (x instanceof AnnotationNode a) {
                    out.add(a);
                }
            }
        }
        return out;
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof String s) {
            out.add(s);
        } else if (o instanceof List<?> list) {
            for (Object x : list) {
                if (x instanceof String s) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static Object value(AnnotationNode a, String key) {
        if (a == null || a.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < a.values.size(); i += 2) {
            if (key.equals(a.values.get(i))) {
                return a.values.get(i + 1);
            }
        }
        return null;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    private static Integer integer(Object o) {
        return o instanceof Integer i ? i : null;
    }

    private static int intOr(Object o, int fallback) {
        Integer i = integer(o);
        return i == null ? fallback : i;
    }

    /** Keeps the ASM opcode constant pool honest; used by {@link MixinLayoutPreflight}. */
    static int opcodeConstant() {
        return Opcodes.INVOKEVIRTUAL;
    }

    @Override
    public String toString() {
        return "forbric mixin layout index"
                + " configs=" + CONFIGS.get()
                + " mixinClasses=" + MIXIN_CLASSES.get()
                + " candidates=" + CANDIDATES.get()
                + " targetClasses=" + BY_TARGET_CLASS.size()
                + " failures=" + FAILURES.get()
                + " (locale " + Locale.ROOT + ")";
    }
}
