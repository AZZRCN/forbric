package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Repairs a mixin anchor whose <b>call edge moved</b> to another method of the same target class.
 *
 * <h2>The case this exists for</h2>
 * lithium's {@code block.hopper.LevelMixin} injects at
 * {@code INVOKE Level.updatePOIOnBlockStateChange} <b>inside</b> {@code Level.setBlock(BlockPos,BlockState,int,int)}.
 * On 26.2 that call lives inside {@code Level.markAndNotifyBlock(BlockPos,LevelChunk,BlockState,BlockState,int,int)}.
 * Both members exist; the call edge does not. Mixin reports {@code Scanned 0 target(s)} and, because the mod
 * sets {@code defaultRequire = 1}, one dead anchor kills the launch.
 *
 * <h2>Why the transform is not a string swap</h2>
 * Mixin requires a handler's parameters to be the target method's <b>full argument list, in order</b>,
 * followed by {@code CallbackInfo} (or {@code CallbackInfoReturnable} when the target returns a value)
 * - so a handler written for the old method does not type-check against the new one. The handler's body
 * also reads its parameters by <b>slot index</b>, and those indices move. Both are rewritten here, driven
 * by an explicit table, and nothing is guessed:
 *
 * <pre>
 *   mod     config                       mixin class
 *   lithium lithium-fabric.mixins.json   block.hopper.LevelMixin
 *   old     setBlock(Lnet/.../BlockPos;Lnet/.../BlockState;II)Z
 *   new     markAndNotifyBlock(Lnet/.../BlockPos;Lnet/.../chunk/LevelChunk;Lnet/.../BlockState;Lnet/.../BlockState;II)V
 *   desc    (Lnet/.../BlockPos;Lnet/.../chunk/LevelChunk;Lnet/.../BlockState;Lnet/.../BlockState;II
 *            Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V
 *   slots   1=1,3=5,6=2,8=3,9=4
 * </pre>
 *
 * <h2>The silent failure this guards against</h2>
 * The {@code @Local} capture ordinals must NOT be kept. At the new site the three {@code BlockState} locals
 * are {@code oldState}(ordinal 0), {@code blockState}(ordinal 1), {@code newState}(ordinal 2), and the host
 * guards the last two as the <b>same reference</b> - so keeping {@code ordinal 1/2} would compare two
 * identical objects and make lithium's invalidation a permanent no-op that still compiles, injects, verifies
 * and boots. The table therefore maps the old captures to the new <b>parameters</b> that carry the values it
 * was reading, and every {@code @Local} annotation is stripped so Mixin treats them as arguments again.
 *
 * <h2>When it is allowed to fire</h2>
 * All of these must hold, or the class is left untouched and the failure is reported with a reason:
 * <ol>
 *   <li>the handler exists with the old descriptor and carries an {@code @Inject} naming the old selector;</li>
 *   <li>on the host, the old selector's method exists and contains <b>zero</b> occurrences of the
 *       {@code @At} member - the hook is provably dead, so nothing working is being moved;</li>
 *   <li>exactly <b>one</b> method of the target class contains that member - no ambiguity about where to go;</li>
 *   <li>the new descriptor's parameter list matches the new selector's, plus {@code CallbackInfo};</li>
 *   <li>every slot the handler actually touches is in the table, and every mapped slot keeps its type.</li>
 * </ol>
 *
 * <h2>Default</h2>
 * On, reading the table bundled at {@code /forbric/mixin-retargets.tsv}; an empty table is a no-op.
 * {@code -Dforbric.bootstrap.mixinRetarget=off} disables it, {@code =<path>} uses another table.
 * A row that matches nothing is reported, so a typo cannot look like a repair.
 */
final class MixinAnchorRetarget {

    static final String PROP = "forbric.bootstrap.mixinRetarget";
    private static final String BUNDLED = "/forbric/mixin-retargets.tsv";
    private static final String OFF = "off";

    /** One shadowing class file for the overlay. */
    record Entry(String className, byte[] bytes, String note) {}

    private record Row(String modId, String config, String mixinClass, String oldSelector, String newSelector,
            String newDescriptor, Map<Integer, Integer> slots, Map<Integer, String> expectedNames, String reason) {}

    private static List<Row> table;
    private static String tablePath;
    private static final Set<Row> WILDCARD_MATCHED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile boolean shutdownHookInstalled;

    /**
     * Warns once, at shutdown, about a {@code *} row that never matched.
     *
     * <p>Measured 2026-10-24: c2me ships five modules, so a single wildcard row produced five identical
     * INERT warnings per launch - noise that buries the one case where a row is genuinely wrong.
     */
    private static void installShutdownCheck(List<Row> rows) {
        if (shutdownHookInstalled) {
            return;
        }

        shutdownHookInstalled = true;

        List<Row> wildcard = new ArrayList<>();

        for (Row row : rows) {
            if (row.modId().equals("*")) {
                wildcard.add(row);
            }
        }

        if (wildcard.isEmpty()) {
            return;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Row row : wildcard) {
                if (!WILDCARD_MATCHED.contains(row)) {
                    Trace.warn("mixin-retarget: INERT row - " + row.config() + " / " + row.mixinClass()
                            + " of * matched nothing during this launch (wrong class, wrong config, or a"
                            + " guard refused it)");
                }
            }
        }, "forbric-mixin-retarget-check"));
    }

    private MixinAnchorRetarget() {}

    private static boolean enabled() {
        String value = System.getProperty(PROP);
        return value == null || !(OFF.equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    private static List<Row> table() {
        String configured = System.getProperty(PROP);
        if (configured == null) {
            configured = "";
        }
        if (table != null && configured.equals(tablePath)) {
            return table;
        }
        List<String> lines;
        String origin;
        try {
            if (configured.isBlank()) {
                try (InputStream in = MixinAnchorRetarget.class.getResourceAsStream(BUNDLED)) {
                    if (in == null) {
                        table = List.of();
                        tablePath = configured;
                        return table;
                    }
                    lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
                }
                origin = "bundled " + BUNDLED;
            } else {
                Path path = Paths.get(configured);
                lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                origin = path.toString();
            }
        } catch (IOException e) {
            throw new IllegalStateException("mixin-retarget: cannot read the table (" + configured + ")", e);
        }

        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.trim().startsWith("#")) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length < 9) {
                throw new IllegalStateException("mixin-retarget: " + origin + ":" + (i + 1) + " has " + p.length
                        + " field(s), expected 9 (modId, config, mixinClass, oldSelector, newSelector,"
                        + " newDescriptor, slotMap, expectedNames, reason)");
            }
            rows.add(new Row(p[0].trim(), p[1].trim(), p[2].trim(), p[3].trim(), p[4].trim(), p[5].trim(),
                    parseSlots(origin, i + 1, p[6].trim()), parseExpectedNames(origin, i + 1, p[7].trim()),
                    p[8].trim()));
        }
        table = List.copyOf(rows);
        tablePath = configured;
        Trace.info("mixin-retarget: table " + origin + " has " + table.size() + " row(s)");
        return table;
    }

    private static Map<Integer, Integer> parseSlots(String origin, int line, String text) {
        Map<Integer, Integer> map = new LinkedHashMap<>();
        if (text.isEmpty() || text.equals("-")) {
            return map;
        }
        for (String part : text.split(",")) {
            String[] pair = part.trim().split("=");
            if (pair.length != 2) {
                throw new IllegalStateException("mixin-retarget: " + origin + ":" + line
                        + " has a malformed slot mapping '" + part + "', expected old=new");
            }
            map.put(Integer.parseInt(pair[0].trim()), Integer.parseInt(pair[1].trim()));
        }
        return map;
    }

    /** The injector annotation on this method whose {@code method} names the selector, or null. */
    private static AnnotationNode injectorNaming(MethodNode method, String selector) {
        AnnotationNode found = scanForInjector(method.visibleAnnotations, selector);

        if (found == null) {
            found = scanForInjector(method.invisibleAnnotations, selector);
        }

        return found;
    }

    private static AnnotationNode scanForInjector(List<AnnotationNode> annotations, String selector) {
        if (annotations == null) {
            return null;
        }

        for (AnnotationNode a : annotations) {
            if ((a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                    || a.desc.startsWith("Lcom/llamalad7/mixinextras/injector/"))
                    && annotationNames(a, "method").contains(selector)) {
                return a;
            }
        }

        return null;
    }

    /**
     * The single class named by the mixin's {@code @Mixin} annotation, as an internal name.
     *
     * <p>Both annotation lists are searched on purpose. Mixin's annotations are CLASS-retention, so they
     * land in {@code RuntimeInvisibleAnnotations} - measured 2026-10-24: reading only the visible list made
     * this throw "names no single @Mixin target" for a class that plainly does, and the row was refused as
     * INERT.
     */
    private static String targetInternalName(ClassNode node) {
        String found = mixinTarget(node.visibleAnnotations);

        if (found == null) {
            found = mixinTarget(node.invisibleAnnotations);
        }

        if (found == null) {
            throw new IllegalStateException("mixin-retarget: the mixin class names no single @Mixin target");
        }

        return found;
    }

    private static String mixinTarget(List<AnnotationNode> annotations) {
        if (annotations == null) {
            return null;
        }

        for (AnnotationNode a : annotations) {
            if (!a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || a.values == null) {
                continue;
            }

            for (int i = 0; i < a.values.size() - 1; i += 2) {
                if (!"value".equals(a.values.get(i))) {
                    continue;
                }

                Object value = a.values.get(i + 1);

                if (value instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Type type) {
                    return type.getInternalName();
                }
            }
        }

        return null;
    }

    private static Map<Integer, String> parseExpectedNames(String origin, int line, String text) {
        Map<Integer, String> map = new LinkedHashMap<>();
        if (text.isEmpty() || text.equals("-")) {
            return map;
        }
        for (String part : text.split(",")) {
            String[] pair = part.trim().split("=");
            if (pair.length != 2) {
                throw new IllegalStateException("mixin-retarget: " + origin + ":" + line
                        + " has a malformed expected name '" + part + "', expected slot=name");
            }
            map.put(Integer.parseInt(pair[0].trim()), pair[1].trim());
        }
        return map;
    }

    /**
     * The host method's own parameter names, read from the LocalVariableTable of the deployed class file.
     *
     * <p>This is the check that separates a right mapping from a wrong one when the TYPES cannot: mapping
     * the old "old state" capture onto the host parameter named {@code blockState} instead of
     * {@code oldState} produces a class that compiles, injects, verifies and boots - measured on
     * 2026-10-24, where both variants passed the whole acceptance with identical numbers. Only the host's
     * own names say which of two same-typed parameters is which.
     */
    private static Map<Integer, String> hostParameterNames(String ownerInternal, String selector)
            throws IOException {
        String name = selector.substring(0, selector.indexOf('('));
        String desc = selector.substring(selector.indexOf('('));
        GameClassSources.Source source = GameClassSources.resolve();
        if (source == null || source.path() == null) {
            throw new IOException("the game's class files could not be located, so no parameter name can be"
                    + " checked");
        }
        byte[] bytes;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(source.path().toFile())) {
            java.util.zip.ZipEntry entry = zip.getEntry(ownerInternal + ".class");
            if (entry == null) {
                throw new IOException(ownerInternal + ".class is not in " + source.path());
            }
            try (InputStream in = zip.getInputStream(entry)) {
                bytes = in.readAllBytes();
            }
        }
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        for (MethodNode m : node.methods) {
            if (!m.name.equals(name) || !m.desc.equals(desc)) {
                continue;
            }
            Map<Integer, String> names = new LinkedHashMap<>();
            if (m.localVariables != null) {
                for (var lv : m.localVariables) {
                    if (lv.index >= 0) {
                        names.putIfAbsent(lv.index, lv.name);
                    }
                }
            }
            return names;
        }
        throw new IOException(ownerInternal + " declares no method " + selector + ", so the retarget target"
                + " does not exist");
    }

    /**
     * Builds the repaired class files for one mod. Never throws: a repair that cannot be proven must leave
     * the mod exactly as it is, because a wrong rewrite here is a class that loads and misbehaves.
     *
     * <p>The bundled table is empty; when no {@code -D} table supplies rows, every decision comes from
     * {@link #derive(jar, modId, configNames, overlayRoot, source, clientSide)}. An explicitly configured
     * non-empty table keeps the legacy, row-driven path only - it is not what carries any current repair.
     */
    static List<Entry> build(JarContents jar, String modId, List<String> configNames) {
        return build(jar, modId, configNames, null, null, true);
    }

    static List<Entry> build(JarContents jar, String modId, List<String> configNames,
            java.nio.file.Path overlayRoot, String source, boolean clientSide) {
        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return List.of();
        }
        List<Row> rows;
        try {
            rows = table();
        } catch (Throwable t) {
            Trace.error("mixin-retarget: " + t.getMessage() + "; nothing is retargeted");
            return List.of();
        }
        if (rows.isEmpty()) {
            return derive(jar, modId, configNames, overlayRoot, source, clientSide);
        }

        List<Entry> out = new ArrayList<>();
        List<Row> mine = new ArrayList<>();
        for (Row row : rows) {
            if (row.modId().equals("*") || row.modId().equals(modId)) {
                mine.add(row);
            }
        }
        if (mine.isEmpty()) {
            return out;
        }

        Set<Row> applied = new LinkedHashSet<>();
        for (Row row : mine) {
            if (!configNames.contains(row.config()) && !row.config().equals("*")) {
                continue;
            }
            try {
                Entry entry = buildOne(jar, modId, row, applied, overlayRoot);
                if (entry != null) {
                    out.add(entry);
                }
            } catch (Throwable t) {
                Trace.error("mixin-retarget: " + row.mixinClass() + " of " + modId + " left untouched ("
                        + t + ")");
            }
        }

        for (Row row : mine) {
            if (applied.contains(row)) {
                if (row.modId().equals("*")) {
                    WILDCARD_MATCHED.add(row);
                }
                continue;
            }

            // A "*" row misses on every mod that does not have that config - reporting that per mod buries
            // the signal. Those rows are checked once, at shutdown (measured 2026-10-24: c2me has five
            // modules, and the notickvd row produced five identical INERT warnings per launch).
            if (!row.modId().equals("*")) {
                Trace.warn("mixin-retarget: INERT row - " + row.config() + " / " + row.mixinClass()
                        + " of " + row.modId() + " matched nothing (wrong class, wrong config, or a guard"
                        + " refused it; see the lines above)");
            }
        }

        installShutdownCheck(rows);
        return out;
    }

    // ------------------------------------------------------------------
    // DERIVATION: replace the table with a rule read from bytecode
    // ------------------------------------------------------------------

    /**
     * One derived retarget decision. {@code newDescriptor == null} is tranche A (the handler's own
     * parameter list already fits the new member, so only the annotated {@code method} changes);
     * otherwise tranche B, which rewrites the handler descriptor and its slot indices.
     */
    private record Plan(String internal, String mixinClass, String injectorName, String injectorDesc,
            String oldSelector, String newSelector, String newDescriptor, Map<Integer, Integer> slots,
            Map<Integer, Integer> parameterIndex, String branch, String reason,
            Map<Integer, String> atTargets, List<Integer> operationCallSlots) {}

    private record Outcome(Plan plan, String refusal) {}

    private static final String CI = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CIR =
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
    private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
    private static final String OPERATION =
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";

    /**
     * The derivation, per (mod, jar): for each indexed injector whose selected member no longer carries
     * the injector's own {@code @At}, find the unique non-synthetic member of the same target class that
     * does. Then:
     *
     * <ul>
     *   <li><b>Tranche A</b> - the handler's existing parameter list already satisfies Mixin's callback
     *       contract for the new member ({@link MixinSelectorRepair#handlerFits}), so only the annotated
     *       {@code method} is rewritten. No handler bytecode changes.</li>
     *   <li><b>Tranche B</b> - the handler is an {@code @Inject} written for the old member's argument
     *       list. Its descriptor, slot indices and callback type are rewritten only when every
     *       parameter maps to the new member by <b>host name and type</b> (the LocalVariableTable of the
     *       selected member and of the holder), and every inferred capture is proved equivalent. This is
     *       the table's transform with the row replaced by that proof.</li>
     *   <li>Anything else is refused with the fact that blocked it.</li>
     * </ul>
     *
     * <p>Nothing here mentions a mod, a config, a mixin class or a member by name: the inputs are the
     * candidate's annotation, the handler's own class file, and the host class's bytecode.
     */
    private static List<Entry> derive(JarContents jar, String modId, List<String> configNames,
            java.nio.file.Path overlayRoot, String source, boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        try {
            MixinLayoutIndex.index(jar, source == null ? "anchor-retarget" : source, modId, configNames, clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-retarget: could not index " + modId + " (" + t + ")");
            return out;
        }
        GameClassSources.Source game;
        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            game = null;
        }
        if (game == null) {
            return out;
        }
        Map<String, String> internalByDisplay = new LinkedHashMap<>();
        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
            internalByDisplay.putIfAbsent(ref.mixinClass(), ref.internalName());
        }
        if (internalByDisplay.isEmpty()) {
            return out;
        }

        Map<String, List<Plan>> byClass = new LinkedHashMap<>();
        Map<String, Set<String>> refusedNames = new LinkedHashMap<>();
        Set<MixinLayoutIndex.Candidate> refusedCandidates = new LinkedHashSet<>();
        Set<MixinLayoutIndex.Candidate> jointRepaired = new LinkedHashSet<>();
        // Candidates the per-hook rule could not place, grouped by target class. The joint assignment
        // runs on these after the per-hook pass, so a plan that is unique per hook is never disturbed;
        // only the remainder is decided by the class-wide constraints.
        Map<String, List<MixinLayoutIndex.Candidate>> deferredByTarget = new LinkedHashMap<>();
        Map<String, ClassNode> hostByTarget = new LinkedHashMap<>();
        int repaired = 0;
        int refused = 0;
        for (String targetName : MixinLayoutIndex.targetClassNames()) {
            List<MixinLayoutIndex.Candidate> candidates = MixinLayoutIndex.candidates(targetName);
            if (candidates.isEmpty()) {
                continue;
            }
            ClassNode host;
            try {
                host = GameClassNodes.read(game, targetName.replace('/', '.'));
            } catch (Throwable t) {
                host = null;
            }
            if (host == null) {
                continue;
            }
            for (MixinLayoutIndex.Candidate candidate : candidates) {
                if (!modId.equals(candidate.modId()) || !configNames.contains(candidate.configEntry())
                        || candidate.constantSelector()) {
                    continue;
                }
                if (!internalByDisplay.containsKey(candidate.mixinClass())) {
                    continue;
                }
                if (MixinRelocatedCallEdge.isHandled(modId, candidate.mixinClass(), candidate.injectorName())) {
                    continue;
                }
                MixinSelectorRepair.Decision decision = null;
                boolean selectorHookLive = false;
                if (candidate.selectors().size() == 1) {
                    decision = MixinSelectorRepair.decision(candidate.configEntry(), candidate.mixinClass(),
                            candidate.selectors().get(0));
                    if (decision != null && decision.repaired()
                            && MixinSelectorRepair.isRepaired(candidate.configEntry(), candidate.mixinClass(),
                                    candidate.selectors().get(0))) {
                        continue; // already pinned; Mixin reads the repaired config
                    }
                    // A structurally live hook is not skipped outright: its handler may still be shaped
                    // for an older argument list (Mixin then rejects it as "Invalid descriptor"). planFor
                    // distinguishes that case from a live pick whose @At is elsewhere, which is skipped.
                    selectorHookLive = decision != null && decision.hookLive();
                }
                Outcome outcome;
                try {
                    outcome = planFor(jar, host, targetName, candidate,
                            internalByDisplay.get(candidate.mixinClass()), game, selectorHookLive);
                } catch (Throwable t) {
                    outcome = new Outcome(null, "the derivation threw " + t);
                }
                if (outcome.plan() != null) {
                    byClass.computeIfAbsent(outcome.plan().internal(), k -> new ArrayList<>()).add(outcome.plan());
                    repaired++;
                } else {
                    deferredByTarget.computeIfAbsent(targetName, k -> new ArrayList<>()).add(candidate);
                    hostByTarget.put(targetName, host);
                    if (outcome.refusal() != null) {
                        refused++;
                        refusedCandidates.add(candidate);
                        Trace.info("mixin-retarget: REFUSE " + candidate.mixinClass() + "#"
                                + candidate.injectorName() + " of " + modId + " -- " + outcome.refusal());
                    }
                }
            }
        }
        // JOINT ASSIGNMENT: per target class, place the anchors the per-hook pass left undecided. The
        // objective is the number of anchors placed; ties prefer assignments whose every chosen location
        // is unique under the relaxed identity for its hook, and two remaining optima are refused.
        try {
            int[] joint = jointAssign(jar, modId, configNames, game, internalByDisplay, deferredByTarget,
                    hostByTarget, byClass, refusedCandidates, jointRepaired);
            repaired += joint[0];
            refused += joint[1];
        } catch (Throwable t) {
            Trace.warn("mixin-retarget: joint assignment failed for " + modId + " ("
                    + t + "); the per-hook decisions stand");
        }
        // A name is blocked when any overload of it is still refused. The set is rebuilt AFTER the joint
        // pass so an overload the joint pass repaired is no longer treated as refused (before this, the
        // per-hook refusal of the same candidate survived and all-or-nothing removed the joint repair).
        for (MixinLayoutIndex.Candidate candidate : refusedCandidates) {
            if (jointRepaired.contains(candidate)) {
                continue;
            }
            String internal = internalByDisplay.get(candidate.mixinClass());
            if (internal != null) {
                refusedNames.computeIfAbsent(internal, k -> new LinkedHashSet<>())
                        .add(candidate.injectorName());
            }
        }
        // The decision ledger and the disable pass key on (mod, mixin class, handler NAME), not on the
        // handler's descriptor. A key with one repaired overload and one refused overload would
        // therefore be published as "handled" while its refused overload is left alone by the disable
        // pass - the refused hook stays in the class with its dead anchor, and a require=1 hook of it
        // is a hard startup failure. Measured 2026-11-22 on meowdding-lib's LanguageMixin#loadFromJson
        // (one @Inject refused, one @WrapOperation repaired): the launch died on that injector. So a
        // name is repaired only when every overload of it is: all-or-nothing per decision key.
        for (Map.Entry<String, List<Plan>> entry : byClass.entrySet()) {
            Set<String> refusedHere = refusedNames.get(entry.getKey());
            if (refusedHere == null || refusedHere.isEmpty()) {
                continue;
            }
            List<Plan> kept = new ArrayList<>();
            for (Plan plan : entry.getValue()) {
                if (refusedHere.contains(plan.injectorName())) {
                    repaired--;
                    refused++;
                    Trace.info("mixin-retarget: REFUSE " + plan.mixinClass() + "#" + plan.injectorName()
                            + " of " + modId + " [all-or-nothing key] -- another overload of this handler"
                            + " name on the same mixin class cannot be relocated, and the decision ledger"
                            + " keys on the handler name, so repairing only this overload would leave the"
                            + " refused one un-disabled");
                } else {
                    kept.add(plan);
                }
            }
            entry.setValue(kept);
        }
        if (byClass.isEmpty()) {
            if (repaired + refused > 0) {
                Trace.info("mixin-retarget: derived " + repaired + " retarget(s), refused " + refused
                        + " candidate(s) for " + modId);
            }
            return out;
        }

        for (Map.Entry<String, List<Plan>> entry : byClass.entrySet()) {
            String internal = entry.getKey();
            List<Plan> plans = entry.getValue();
            try {
                byte[] original = null;
                if (overlayRoot != null) {
                    java.nio.file.Path shadow = overlayRoot.resolve(internal + ".class");
                    if (java.nio.file.Files.isRegularFile(shadow)) {
                        original = java.nio.file.Files.readAllBytes(shadow);
                    }
                }
                if (original == null) {
                    original = jar.readFile(internal + ".class");
                }
                if (original == null) {
                    continue;
                }
                ClassNode node = new ClassNode();
                new ClassReader(original).accept(node, 0);
                List<String> notes = new ArrayList<>();
                for (Plan plan : plans) {
                    try {
                        if (applyPlan(node, plan)) {
                            notes.add(plan.injectorName() + " [" + plan.branch() + "] " + plan.oldSelector()
                                    + " -> " + plan.newSelector());
                            publishHandled(modId, plan.mixinClass(), plan.injectorName());
                            Trace.info("mixin-retarget: REPAIRED " + plan.mixinClass() + "#"
                                    + plan.injectorName() + " of " + modId + " [" + plan.branch() + "] "
                                    + plan.oldSelector() + " -> " + plan.newSelector() + " -- "
                                    + plan.reason());
                        }
                    } catch (Throwable t) {
                        Trace.warn("mixin-retarget: could not apply a plan to " + internal + " (" + t + ")");
                    }
                }
                if (notes.isEmpty()) {
                    continue;
                }
                ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                    @Override
                    protected String getCommonSuperClass(String a, String b) {
                        return commonSuperClass(a, b);
                    }
                };
                node.accept(writer);
                byte[] bytes = writer.toByteArray();
                Trace.info("mixin-retarget: rewrote " + internal + " for the overlay (" + original.length
                        + " -> " + bytes.length + " bytes), " + notes.size() + " hook(s)");
                out.add(new Entry(internal + ".class", bytes, String.join("; ", notes)));
            } catch (Throwable t) {
                Trace.warn("mixin-retarget: " + internal + " left untouched (" + t + ")");
            }
        }
        if (repaired + refused > 0) {
            Trace.info("mixin-retarget: derived " + repaired + " retarget(s), refused " + refused
                    + " candidate(s) for " + modId);
        }
        return out;
    }

    /** One candidate's decision, or the fact that blocked it. */
    private static Outcome planFor(JarContents jar, ClassNode host, String targetName,
            MixinLayoutIndex.Candidate candidate, String internal, GameClassSources.Source game,
            boolean selectorHookLive)
            throws IOException {
        if (candidate.selectors().size() != 1 || candidate.ats().isEmpty()) {
            return new Outcome(null, null);
        }
        String selector = candidate.selectors().get(0).trim();
        if (selector.startsWith("@") || selector.startsWith("/") || selector.indexOf('*') >= 0
                || selector.isEmpty()) {
            return new Outcome(null, "the selector form is not a method name or a name+descriptor");
        }
        boolean descriptorPinned = selector.indexOf('(') > 0;
        if (!descriptorPinned && selector.indexOf('(') >= 0) {
            return new Outcome(null, "the selector form is not a method name or a name+descriptor");
        }
        // Mixin also accepts an owner-qualified selector ("Lowner;name(desc)"). The static resolver
        // binds the bare form; if that form names exactly one member that already satisfies every
        // @At, rewriting the annotation to that member is an equivalent selector, not a move.
        String bareSelector = selector;
        if (selector.startsWith("L") && selector.indexOf(';') > 0 && selector.indexOf(';') < selector.indexOf('(')) {
            bareSelector = selector.substring(selector.indexOf(';') + 1);
            java.util.List<MethodNode> bound = MixinLayoutAnalysis.selectors(host, bareSelector);
            if (bound.size() == 1 && MixinLayoutAnalysis.deadMemberSatisfiesAllAts(bound.get(0), candidate)) {
                MethodNode boundMember = bound.get(0);
                byte[] classBytes;
                try {
                    classBytes = jar.readFile(internal + ".class");
                } catch (Throwable t) {
                    classBytes = null;
                }
                if (classBytes != null && hasInjectorNaming(classBytes, candidate.injectorName(),
                        candidate.injectorDesc(), selector)) {
                    return new Outcome(new Plan(internal, candidate.mixinClass(), candidate.injectorName(),
                            candidate.injectorDesc(), selector,
                            boundMember.name + boundMember.desc, null, Map.of(), Map.of(), "A",
                            "the owner-qualified selector did not bind in the static resolver; its bare form"
                                    + " names exactly one member that already satisfies every @At, so this is"
                                    + " an equivalent selector, not an anchor move", Map.of(), List.of()), null);
                }
            }
        }

        MixinLayoutAnalysis.OverloadChoice choice = MixinLayoutAnalysis.overloadChoice(host, bareSelector);
        MethodNode picked;
        if (choice != null) {
            picked = choice.mixinPicks();
        } else {
            java.util.List<MethodNode> members = MixinLayoutAnalysis.selectors(host, bareSelector);
            picked = members.isEmpty() ? null : members.get(0);
        }
        // A hook Mixin can already place is live. Moving it would change working behaviour, so the rule
        // never starts from that state; but a live anchor whose handler is still shaped for an older,
        // shorter argument list is not working either (Mixin rejects it as "Invalid descriptor"), so a
        // shape-only rebuild is attempted below.
        byte[] bytes;
        try {
            // Read from THIS jar, not from the index's last-seen copy: the same mod id can be present
            // in several nested versions, and a plan must only be formed against the class it will edit.
            bytes = jar.readFile(internal + ".class");
        } catch (Throwable t) {
            bytes = null;
        }
        if (bytes == null) {
            return new Outcome(null, null);
        }
        ClassNode mixin = new ClassNode();
        new ClassReader(bytes).accept(mixin, 0);
        MethodNode handler = null;
        for (MethodNode m : mixin.methods) {
            if (m.name.equals(candidate.injectorName()) && m.desc.equals(candidate.injectorDesc())) {
                handler = m;
                break;
            }
        }
        if (handler == null) {
            return new Outcome(null, "the mixin class has no handler " + candidate.injectorName()
                    + candidate.injectorDesc());
        }

        boolean live = picked != null && MixinLayoutAnalysis.deadMemberSatisfiesAllAts(picked, candidate);
        if (!live && selectorHookLive) {
            // The selector pass called this hook structurally live because the member it picks is invoked
            // elsewhere, but the picked member does not itself contain every @At. Moving such a hook is
            // what the old skip protected against; it is left untouched.
            return new Outcome(null, null);
        }
        if (live) {
            try {
                Outcome shape = liveShape(candidate, picked, handler, internal, selector);
                if (shape != null) {
                    return shape;
                }
            } catch (Throwable t) {
                return new Outcome(null, "the live-anchor shape test threw " + t);
            }
            return new Outcome(null, null);
        }

        // Only a relocation needs a targetable @At: a positional HEAD/RETURN identifies no member.
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null) {
                return new Outcome(null, null);
            }
            if (!"INVOKE".equals(at.kind()) && !"FIELD".equals(at.kind())) {
                return new Outcome(null, null);
            }
            if (at.target().replaceAll("\\s", "").equals(selector)) {
                return new Outcome(null, "the selector string is also an @At target; one annotation rewrite"
                        + " cannot serve both");
            }
        }

        List<MethodNode> holders = new ArrayList<>();
        for (MethodNode m : host.methods) {
            if ((m.access & Opcodes.ACC_SYNTHETIC) != 0 || m.name.startsWith("<")) {
                continue;
            }
            if (m == picked) {
                continue;
            }
            if (!MixinLayoutAnalysis.deadMemberSatisfiesAllAts(m, candidate)) {
                continue;
            }
            holders.add(m);
        }
        if (holders.isEmpty()) {
            return new Outcome(null, "no non-synthetic member of " + targetName.replace('/', '.')
                    + " contains this injector's @At");
        }

        if (holders.size() == 1) {
            MethodNode holder = holders.get(0);
            return attempt(candidate, picked, holder, handler, internal, selector,
                    holder.name + holder.desc);
        }

        // The @At is in more than one non-synthetic member. The uniqueness test is then applied to the
        // PLAN, not to the member: a relocation is accepted only when exactly one of those members
        // admits a type-safe plan, so a guess is still refused (two valid plans, or none).
        List<Outcome> accepted = new ArrayList<>();
        List<String> refusedHere = new ArrayList<>();
        for (MethodNode holder : holders) {
            Outcome outcome = attempt(candidate, picked, holder, handler, internal, selector,
                    holder.name + holder.desc);
            if (outcome.plan() != null) {
                accepted.add(outcome);
            } else {
                refusedHere.add(holder.name + holder.desc + ": "
                        + (outcome.refusal() == null ? "no plan" : outcome.refusal()));
            }
        }
        if (accepted.size() == 1) {
            return accepted.get(0);
        }
        StringBuilder names = new StringBuilder();
        for (MethodNode m : holders) {
            if (names.length() > 0) {
                names.append(" and ");
            }
            names.append(m.name).append(m.desc);
        }
        return new Outcome(null, "the @At occurs in " + holders.size() + " non-synthetic members (" + names
                + ") and " + accepted.size() + " of them admits a plan"
                + (refusedHere.isEmpty() ? "" : " (" + String.join("; ", refusedHere) + ")"));
    }

    // ------------------------------------------------------------------
    // JOINT ASSIGNMENT: per target class, decide the anchors the per-hook rule left open
    // ------------------------------------------------------------------

    /** One instruction selected for one {@code @At}; {@code newTarget} is non-null on descriptor drift. */
    private record AtPick(int atIndex, int insnIndex, boolean nameOnly, String newTarget) {}

    /** One (selector pin -> holder) proposal for one anchor. */
    private record JointPlan(String group, MixinLayoutIndex.Candidate candidate, String selector,
            String holder, Plan plan, List<AtPick> picks) {}

    /** Every proposal for one anchor, or the constraint that stopped it. */
    private record JointOutcome(List<JointPlan> plans, String constraint, boolean live, boolean relevant) {}

    /**
     * The joint assignment. It runs after the per-hook pass and only over the anchors that pass left
     * undecided, so a unique per-hook repair is never disturbed.
     *
     * <p>For each anchor it enumerates host locations: every non-synthetic, non-constructor member that
     * contains every targeted {@code @At} in annotation order, for every bare-name selector the
     * injector declares. Candidate identities are relaxed in two measured ways: an {@code @At} whose
     * owner and name are unchanged but whose descriptor changed (the instruction the host now contains
     * is selected and {@code @At.target} is rewritten), and a selector whose bare name no longer binds
     * any member (the annotation's {@code method} string is rewritten to the holder's descriptor).
     * The handler shape of every proposal is checked with the same
     * {@link MixinSelectorRepair#baseFits} the per-hook pass uses, against the <em>selected
     * instruction's</em> descriptor.
     *
     * <p>Proposals are then decided <b>per target class</b>: the objective is the number of anchors
     * placed, a tie is broken by the number of placed anchors whose location is unique under the
     * relaxed identity, and a second tie refuses the class. Two anchors that would consume the same
     * instruction (measured cross-injector apply-order failure) are a hard infeasibility, not a
     * preference.
     */
    private static int[] jointAssign(JarContents jar, String modId, List<String> configNames,
            GameClassSources.Source game, Map<String, String> internalByDisplay,
            Map<String, List<MixinLayoutIndex.Candidate>> deferredByTarget,
            Map<String, ClassNode> hostByTarget, Map<String, List<Plan>> byClass,
            Set<MixinLayoutIndex.Candidate> refusedCandidates,
            Set<MixinLayoutIndex.Candidate> jointRepaired) {
        int repaired = 0;
        int refused = 0;
        Map<String, ClassNode> mixinCache = new java.util.HashMap<>();
        Map<MixinLayoutIndex.Candidate, JointOutcome> outcomes = new LinkedHashMap<>();
        Map<String, List<MixinLayoutIndex.Candidate>> anchorsByTarget = new LinkedHashMap<>();

        for (Map.Entry<String, List<MixinLayoutIndex.Candidate>> entry : deferredByTarget.entrySet()) {
            ClassNode host = hostByTarget.get(entry.getKey());
            if (host == null) {
                continue;
            }
            List<MixinLayoutIndex.Candidate> anchors = new ArrayList<>();
            for (MixinLayoutIndex.Candidate candidate : entry.getValue()) {
                if (MixinRelocatedCallEdge.isHandled(modId, candidate.mixinClass(), candidate.injectorName())) {
                    continue;
                }
                String internal = internalByDisplay.get(candidate.mixinClass());
                if (internal == null) {
                    continue;
                }
                ClassNode mixin = mixinCache.get(internal);
                if (mixin == null) {
                    mixin = readMixin(jar, internal);
                    mixinCache.put(internal, mixin);
                }
                MethodNode handler = mixin == null ? null : method(mixin, candidate.injectorName(),
                        candidate.injectorDesc());
                JointOutcome outcome;
                try {
                    outcome = enumerateJoint(host, candidate, handler, internal);
                } catch (Throwable t) {
                    outcome = new JointOutcome(List.of(), "the joint enumeration threw " + t, false, false);
                }
                outcomes.put(candidate, outcome);
                if (!outcome.plans().isEmpty()) {
                    anchors.add(candidate);
                }
            }
            if (!anchors.isEmpty()) {
                anchorsByTarget.put(entry.getKey(), anchors);
            }
        }

        Map<MixinLayoutIndex.Candidate, JointPlan> chosen = new LinkedHashMap<>();
        Map<MixinLayoutIndex.Candidate, String> refusalByCandidate = new LinkedHashMap<>();
        // One assignment per target class. Options are one plan per anchor (or "leave it unplaced");
        // the product is bounded, and a class whose space is larger is refused rather than guessed.
        for (Map.Entry<String, List<MixinLayoutIndex.Candidate>> cls : anchorsByTarget.entrySet()) {
            List<MixinLayoutIndex.Candidate> anchors = cls.getValue();
            long combos = 1;
            for (MixinLayoutIndex.Candidate c : anchors) {
                combos *= outcomes.get(c).plans().size() + 1;
            }
            if (combos > 4096) {
                for (MixinLayoutIndex.Candidate c : anchors) {
                    refusalByCandidate.put(c, "the joint assignment space for " + cls.getKey() + " ("
                            + combos + " combinations) exceeds the bounded search, so no placement was"
                            + " guessed");
                }
                continue;
            }
            long bestScore = Long.MIN_VALUE;
            String bestKey = null;
            int distinctBest = 0;
            List<JointPlan> best = null;
            int bestPins = Integer.MAX_VALUE;
            for (long code = 0; code < combos; code++) {
                List<JointPlan> assignment = decodePlans(code, anchors, outcomes);
                String collision = instructionCollision(assignment);
                if (collision != null) {
                    continue;
                }
                int satisfied = 0;
                int unique = 0;
                for (MixinLayoutIndex.Candidate c : anchors) {
                    JointPlan p = pick(assignment, c);
                    if (p == null) {
                        continue;
                    }
                    satisfied++;
                    java.util.Set<String> holders = new java.util.LinkedHashSet<>();
                    for (JointPlan q : outcomes.get(c).plans()) {
                        holders.add(q.holder());
                    }
                    if (holders.size() == 1) {
                        unique++;
                    }
                }
                long s = satisfied * 100000L + unique;
                String key = canonical(assignment, anchors);
                int pins = 0;
                for (JointPlan p : assignment) {
                    if (p != null) {
                        pins++;
                    }
                }
                if (s > bestScore) {
                    bestScore = s;
                    bestKey = key;
                    distinctBest = 1;
                    best = assignment;
                    bestPins = pins;
                } else if (s == bestScore) {
                    if (!key.equals(bestKey)) {
                        distinctBest++;
                    } else if (pins < bestPins) {
                        best = assignment;
                        bestPins = pins;
                    }
                }
            }
            if (best == null || distinctBest > 1) {
                String why = best == null
                        ? "every assignment places two instruction-consuming anchors on the same"
                                + " instruction, so no collision-free placement exists"
                        : "two assignments place the same number of anchors and the same number of unique"
                                + " locations, so the optimum is not unique";
                for (MixinLayoutIndex.Candidate c : anchors) {
                    refusalByCandidate.put(c, why);
                }
                continue;
            }
            for (JointPlan p : best) {
                if (p != null) {
                    chosen.put(p.candidate(), p);
                }
            }
        }

        for (Map.Entry<MixinLayoutIndex.Candidate, JointOutcome> e : outcomes.entrySet()) {
            MixinLayoutIndex.Candidate candidate = e.getKey();
            JointOutcome outcome = e.getValue();
            if (outcome.live() || !outcome.relevant()) {
                continue;
            }
            JointPlan plan = chosen.get(candidate);
            if (plan != null) {
                byClass.computeIfAbsent(plan.plan().internal(), k -> new ArrayList<>()).add(plan.plan());
                jointRepaired.add(candidate);
                repaired++;
                Trace.info("mixin-joint: REPAIRED " + candidate.mixinClass() + "#"
                        + candidate.injectorName() + " of " + modId + " [JOINT] selector \""
                        + plan.selector() + "\" -> " + plan.holder() + " -- " + plan.plan().reason());
                continue;
            }
            refused++;
            refusedCandidates.add(candidate);
            String constraint = outcome.plans().isEmpty() ? outcome.constraint()
                    : refusalByCandidate.getOrDefault(candidate,
                            "the joint assignment placed " + chosen.size() + " anchor(s) and this anchor"
                                    + " lost to one of them; no optimum gives it a location");
            Trace.info("mixin-joint: REFUSE " + candidate.mixinClass() + "#" + candidate.injectorName()
                    + " of " + modId + " -- " + constraint);
        }
        return new int[] { repaired, refused };
    }

    private static ClassNode readMixin(JarContents jar, String internal) {
        try {
            byte[] bytes = jar.readFile(internal + ".class");
            if (bytes == null) {
                return null;
            }
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            return node;
        } catch (Throwable t) {
            return null;
        }
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        for (MethodNode m : node.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    private static void union(Map<String, String> parent, String a, String b) {
        String ra = find(parent, a);
        String rb = find(parent, b);
        if (!ra.equals(rb)) {
            parent.put(ra, rb);
        }
    }

    private static List<JointPlan> decodePlans(long code, List<MixinLayoutIndex.Candidate> anchors,
            Map<MixinLayoutIndex.Candidate, JointOutcome> outcomes) {
        List<JointPlan> out = new ArrayList<>();
        for (MixinLayoutIndex.Candidate c : anchors) {
            List<JointPlan> plans = outcomes.get(c).plans();
            int n = plans.size() + 1;
            int k = (int) (code % n);
            code /= n;
            out.add(k == 0 ? null : plans.get(k - 1));
        }
        return out;
    }

    private static JointPlan pick(List<JointPlan> assignment, MixinLayoutIndex.Candidate c) {
        for (JointPlan p : assignment) {
            if (p != null && p.candidate().equals(c)) {
                return p;
            }
        }
        return null;
    }

    /** Two assignments are behaviourally the same when every anchor lands in the same holder. */
    private static String canonical(List<JointPlan> assignment, List<MixinLayoutIndex.Candidate> anchors) {
        StringBuilder sb = new StringBuilder();
        for (MixinLayoutIndex.Candidate c : anchors) {
            JointPlan p = pick(assignment, c);
            sb.append(c.injectorName()).append('/').append(c.injectorDesc()).append('=')
                    .append(p == null ? "-" : p.holder()).append(';');
        }
        return sb.toString();
    }

    /**
     * A hard cross-anchor constraint: two injectors that both rewrite/consume one instruction cannot
     * share it. Measured 2026-11-22 (TRANCHE-B §1.6): a second mod's wrapper at the same instruction
     * consumed the call and left a require=1 injector with 0 targets, which killed the launch. An
     * {@code @Inject} only observes the instruction and may share it; every other injector kind here
     * rewrites it.
     */
    private static String instructionCollision(List<JointPlan> assignment) {
        Map<String, List<JointPlan>> at = new LinkedHashMap<>();
        for (JointPlan p : assignment) {
            if (p == null) {
                continue;
            }
            for (AtPick k : p.picks()) {
                at.computeIfAbsent(p.holder() + "#" + k.insnIndex(), x -> new ArrayList<>()).add(p);
            }
        }
        for (Map.Entry<String, List<JointPlan>> e : at.entrySet()) {
            List<JointPlan> plans = e.getValue();
            if (plans.size() < 2) {
                continue;
            }
            java.util.Set<MixinLayoutIndex.Candidate> distinct = new LinkedHashSet<>();
            boolean consuming = false;
            for (JointPlan p : plans) {
                distinct.add(p.candidate());
                consuming |= consumesInstruction(p.candidate().injectorKind());
            }
            if (distinct.size() >= 2 && consuming) {
                return "two injectors would consume the same instruction at " + e.getKey();
            }
        }
        return null;
    }

    private static boolean consumesInstruction(String kind) {
        return kind != null && !"Inject".equals(kind) && !"ModifyVariable".equals(kind);
    }

    private static String find(Map<String, String> parent, String a) {
        String root = a;
        while (!parent.getOrDefault(root, root).equals(root)) {
            root = parent.get(root);
        }
        while (!parent.getOrDefault(a, a).equals(root)) {
            String next = parent.get(a);
            parent.put(a, root);
            a = next;
        }
        return root;
    }

    private static List<String> decode(long code, List<List<String>> options) {
        List<String> out = new ArrayList<>();
        for (List<String> option : options) {
            out.add(option.get((int) (code % option.size())));
            code /= option.size();
        }
        return out;
    }

    /** Enumerate every placement of one anchor: selector x non-synthetic holder. */
    private static JointOutcome enumerateJoint(ClassNode host, MixinLayoutIndex.Candidate candidate,
            MethodNode handler, String internal) {
        if (handler == null) {
            return new JointOutcome(List.of(), "the mixin class has no such handler", false, false);
        }
        if (candidate.ats().isEmpty()) {
            return new JointOutcome(List.of(), "the injector declares no @At (a constant selector), so"
                    + " there is no instruction to place", false, false);
        }
        List<String> usable = new ArrayList<>();
        boolean descriptorPinned = false;
        for (String selector : candidate.selectors()) {
            String s = selector == null ? "" : selector.trim();
            if (s.isEmpty()) {
                continue;
            }
            if (s.indexOf('(') >= 0) {
                descriptorPinned = true;
                continue;
            }
            if (s.startsWith("@") || s.startsWith("/") || s.indexOf('*') >= 0 || s.startsWith("L")) {
                continue;
            }
            usable.add(s);
        }
        if (usable.isEmpty()) {
            return new JointOutcome(List.of(), descriptorPinned
                    ? "every selector is already descriptor-pinned and this rule only rewrites bare names"
                    : "no bare-name selector is available to pin", false, false);
        }
        for (String selector : usable) {
            MethodNode live = picked(host, selector);
            if (live != null && MixinLayoutAnalysis.deadMemberSatisfiesAllAts(live, candidate)) {
                return new JointOutcome(List.of(), null, true, false);
            }
        }
        if (!candidate.slices().isEmpty()) {
            // A @Slice window changes which instructions an @At selects; this assignment does not model
            // it, so such a hook is left to the per-hook pass and the disable census rather than guessed.
            return new JointOutcome(List.of(), "the injector declares a @Slice, whose window this"
                    + " assignment does not model, so the @At is not placed", false, false);
        }
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null
                    || !("INVOKE".equals(at.kind()) || "FIELD".equals(at.kind()))) {
                return new JointOutcome(List.of(), "a positional @At (" + (at == null ? "null" : at.kind())
                        + ") identifies no member, so it cannot drive a placement", false, false);
            }
        }
        List<JointPlan> plans = new ArrayList<>();
        String firstConstraint = null;
        for (String selector : usable) {
            String group = candidate.configEntry() + "|" + candidate.mixinClass() + "|" + selector;
            MethodNode selectorPicked = picked(host, selector);
            for (MethodNode holder : host.methods) {
                if ((holder.access & Opcodes.ACC_SYNTHETIC) != 0 || holder.name.startsWith("<")
                        || (holder.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                    continue;
                }
                List<AtPick> picks = matchAts(candidate, holder);
                if (picks == null) {
                    continue;
                }
                Map<Integer, String> rewrites = new LinkedHashMap<>();
                for (AtPick p : picks) {
                    if (p.newTarget() != null) {
                        rewrites.put(p.atIndex(), p.newTarget());
                    }
                }
                MixinLayoutIndex.Candidate actual = rewrites.isEmpty() ? candidate
                        : withAtTargets(candidate, rewrites);
                Outcome outcome = attempt(actual, selectorPicked, holder, handler, internal, selector,
                        holder.name + holder.desc);
                if (outcome.plan() == null) {
                    if (firstConstraint == null && outcome.refusal() != null) {
                        firstConstraint = outcome.refusal();
                    }
                    continue;
                }
                Plan base = outcome.plan();
                Plan plan = new Plan(base.internal(), base.mixinClass(), base.injectorName(),
                        base.injectorDesc(), base.oldSelector(), base.newSelector(), base.newDescriptor(),
                        base.slots(), base.parameterIndex(), base.branch(), base.reason(), rewrites,
                        base.operationCallSlots());
                plans.add(new JointPlan(group, candidate, selector, holder.name + holder.desc, plan,
                        List.copyOf(picks)));
            }
        }
        if (plans.isEmpty()) {
            return new JointOutcome(List.of(), firstConstraint == null
                    ? "no non-synthetic member contains every @At in annotation order with a handler shape"
                            + " that fits" : firstConstraint, false, true);
        }
        return new JointOutcome(plans, null, false, true);
    }

    private static MethodNode picked(ClassNode host, String selector) {
        String bare = selector;
        if (bare.startsWith("L") && bare.indexOf(';') > 0
                && bare.indexOf(';') < bare.indexOf('(')) {
            bare = bare.substring(bare.indexOf(';') + 1);
        }
        MixinLayoutAnalysis.OverloadChoice choice = MixinLayoutAnalysis.overloadChoice(host, bare);
        if (choice != null) {
            return choice.mixinPicks();
        }
        List<MethodNode> members = MixinLayoutAnalysis.selectors(host, bare);
        return members.isEmpty() ? null : members.get(0);
    }

    /**
     * Every instruction this holder offers for the injector's @At list, or {@code null} when the list
     * cannot be placed coherently: a targeted @At with no match, an ordinal beyond the matches, two
     * @Ats whose selected ranges overlap or run backwards, or a descriptor-drifted @At with an ordinal
     * (whose ordinal would change meaning after the rewrite).
     */
    private static List<AtPick> matchAts(MixinLayoutIndex.Candidate candidate, MethodNode holder) {
        List<AtPick> out = new ArrayList<>();
        int lastHi = -1;
        for (int i = 0; i < candidate.ats().size(); i++) {
            MixinLayoutIndex.AtSpec at = candidate.ats().get(i);
            List<int[]> matches = new ArrayList<>();
            List<String> descs = new ArrayList<>();
            if (holder.instructions == null) {
                return null;
            }
            int index = 0;
            for (AbstractInsnNode insn = holder.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                String desc = null;
                if (insn instanceof MethodInsnNode call && "INVOKE".equals(at.kind())) {
                    Target target = parseAtTarget(at.target());
                    if (target != null && call.owner.equals(target.owner()) && call.name.equals(target.name())) {
                        desc = call.desc;
                    }
                } else if (insn instanceof FieldInsnNode field && "FIELD".equals(at.kind())) {
                    Target target = parseAtTarget(at.target());
                    if (target != null && field.owner.equals(target.owner())
                            && field.name.equals(target.name())) {
                        desc = field.desc;
                    }
                }
                if (desc != null) {
                    matches.add(new int[] { index });
                    descs.add(desc);
                }
                index++;
            }
            if (matches.isEmpty()) {
                return null;
            }
            int ordinal = at.ordinal();
            int lo;
            int hi;
            if (ordinal >= 0) {
                if (ordinal >= matches.size()) {
                    return null;
                }
                lo = hi = matches.get(ordinal)[0];
            } else {
                lo = matches.get(0)[0];
                hi = matches.get(matches.size() - 1)[0];
            }
            if (lo <= lastHi) {
                return null; // the @Ats do not occur in annotation order in this holder
            }
            Target target = parseAtTarget(at.target());
            String expected = target == null ? null : target.desc();
            boolean nameOnly = expected != null && !expected.isEmpty()
                    && !expected.equals(descs.get(ordinal >= 0 ? ordinal : 0));
            if (nameOnly) {
                if (ordinal >= 0) {
                    return null;
                }
                String drifted = descs.get(0);
                for (String d : descs) {
                    if (!d.equals(drifted)) {
                        return null; // one @At target string cannot name two descriptors
                    }
                }
                out.add(new AtPick(i, lo, true, targetString(at, drifted)));
            } else {
                out.add(new AtPick(i, lo, false, null));
            }
            lastHi = hi;
        }
        return out;
    }

    private static String targetString(MixinLayoutIndex.AtSpec at, String desc) {
        Target target = parseAtTarget(at.target());
        if (target == null) {
            return null;
        }
        if ("FIELD".equals(at.kind())) {
            return "L" + target.owner() + ";" + target.name() + ":" + desc;
        }
        return "L" + target.owner() + ";" + target.name() + desc;
    }

    private static MixinLayoutIndex.Candidate withAtTargets(MixinLayoutIndex.Candidate candidate,
            Map<Integer, String> replacements) {
        List<MixinLayoutIndex.AtSpec> ats = new ArrayList<>();
        for (int i = 0; i < candidate.ats().size(); i++) {
            MixinLayoutIndex.AtSpec at = candidate.ats().get(i);
            String replacement = replacements.get(i);
            ats.add(replacement == null ? at
                    : new MixinLayoutIndex.AtSpec(at.kind(), replacement, at.ordinal(), at.sliceId()));
        }
        return new MixinLayoutIndex.Candidate(candidate.modId(), candidate.configEntry(),
                candidate.mixinClass(), candidate.mixinDisplay(), candidate.injectorKind(),
                candidate.injectorName(), candidate.injectorDesc(), candidate.selectors(), ats,
                candidate.slices(), candidate.effectiveRequire(), candidate.configRequired(),
                candidate.constantSelector(), candidate.modifyArgIndex(), candidate.constant(),
                candidate.handlerShapeSpecial(), candidate.localNameCaptures());
    }

    /**
     * What can be done with one (old member, candidate new member, handler) triple.
     *
     * <p>The first question is what Mixin actually validates. For a handler that carries MixinExtras
     * "sugar" parameters ({@code @Local}, {@code @Share}, {@code @This}) only on a <b>trailing</b> run
     * of parameters, the shape Mixin and MixinExtras check is the handler's <b>base</b> parameter list
     * (everything before the sugar), because MixinExtras appends its sugar parameters to the base
     * descriptor itself. When that base already fits the new member, only the annotated {@code method}
     * moves - the sugar parameters are re-resolved by MixinExtras at the new injection point. That is
     * tranche A.
     *
     * <p>Otherwise the base is the old member's argument list (an {@code @Inject} handler is shaped by
     * the target method), and tranche B rebuilds it as the new member's argument list.
     */
    private static Outcome attempt(MixinLayoutIndex.Candidate candidate, MethodNode picked, MethodNode holder,
            MethodNode handler, String internal, String selector, String newSelector) {
        String reason = "the selected member " + (picked == null ? "does not exist"
                : "does not contain the @At") + "; the @At is in " + holder.name + holder.desc;
        int firstSugar = sugarTailStart(handler);
        if (firstSugar < 0) {
            return new Outcome(null, "a parameter carries a MixinExtras sugar annotation before an"
                    + " unannotated parameter, so the base/capture split of this handler is not derivable");
        }
        List<String> params = paramTypes(handler.desc);
        List<String> tail = new ArrayList<>(params.subList(firstSugar, params.size()));
        String baseDescriptor = baseDescriptor(handler);
        boolean captureLocals = localsCaptureRequested(null, handler, selector);
        if (MixinSelectorRepair.baseFits(candidate.injectorKind(), candidate, baseDescriptor, holder,
                captureLocals)) {
            String sugarProblem = sugarResolves(handler, firstSugar, holder, candidate);
            if (sugarProblem != null) {
                return new Outcome(null, sugarProblem);
            }
            // A handler whose base parameters name none of the new member's values is relocated on the
            // strength of the @At alone. Measured 2026-11-22: meowdding-lib's LanguageMixin @Inject at
            // JsonObject.entrySet() was relocated this way, and a second mod's @WrapOperation at the
            // SAME instruction consumed it first, so the injector scanned 0 targets and a require=1
            // hook became a hard startup failure. Cross-jar apply order is not visible to this pass, so
            // the argument-free form is only accepted when the call site is a game type: third-party
            // library call sites are exactly where unrelated mods wrap the same instruction.
            List<String> baseParams = paramTypes(baseDescriptor);
            boolean argumentFree = baseParams.size() <= 1 && !baseParams.isEmpty()
                    && (CI.equals(baseParams.get(0)) || CIR.equals(baseParams.get(0)));
            if (argumentFree) {
                String owner = atOwner(candidate.ats().get(0));
                if (owner == null || !(owner.startsWith("net/minecraft/")
                        || owner.startsWith("net/neoforged/"))) {
                    return new Outcome(null, "the handler takes none of the new member's values (base"
                            + " parameters " + baseParams + "), so the relocation rests on the @At alone,"
                            + " and its call site is " + (owner == null ? "unresolved" : owner)
                            + " - a third-party call site can already be wrapped by another mod's"
                            + " injector at the same instruction, which leaves this injector with 0"
                            + " targets (measured on a gson call site)");
                }
            }
            String why = tail.isEmpty()
                    ? reason + "; the handler's own parameters fit, so only method= is rewritten"
                    : reason + "; the handler's base parameters (" + paramTypes(baseDescriptor)
                            + ") fit and its " + tail.size() + " trailing parameter(s) are MixinExtras"
                            + " sugar, which MixinExtras re-resolves at the new injection point, so only"
                            + " method= is rewritten";
            return new Outcome(new Plan(internal, candidate.mixinClass(), candidate.injectorName(),
                    candidate.injectorDesc(), selector, newSelector, null, Map.of(), Map.of(), "A", why,
                    Map.of(), List.of()), null);
        }
        return planB(candidate, picked, holder, handler, internal, selector, newSelector, reason,
                firstSugar);
    }

    /**
     * A live anchor whose handler is shaped for a <b>shorter older argument list</b>. The placement is
     * already right (the selected member contains every {@code @At}), so {@code method=} is not touched;
     * only the handler descriptor is rebuilt as the member's current argument list plus the callback and
     * the unchanged sugar tail. Accepted only when the handler's own arguments are an exact
     * <b>type prefix</b> of the member's argument list (the new trailing arguments are then values the
     * body never reads), which is what Mixin's {@code Invalid descriptor} rejection is telling us.
     */
    private static Outcome liveShape(MixinLayoutIndex.Candidate candidate, MethodNode picked,
            MethodNode handler, String internal, String selector) {
        if (!"Inject".equals(candidate.injectorKind())) {
            return null;
        }
        int firstSugar = sugarTailStart(handler);
        if (firstSugar < 0) {
            return null;
        }
        List<String> params = paramTypes(handler.desc);
        int ciIndex = -1;
        for (int i = 0; i < firstSugar; i++) {
            if (CI.equals(params.get(i)) || CIR.equals(params.get(i))) {
                ciIndex = i;
                break;
            }
        }
        if (ciIndex < 1) {
            return null; // a simple CallbackInfo-only handler has no old argument list to extend
        }
        if (ciIndex != firstSugar - 1) {
            return null; // parameters between the callback and the sugar tail are not this shape
        }
        List<String> oldArgs = new ArrayList<>(params.subList(0, ciIndex));
        List<String> newArgs = paramTypes(picked.desc);
        if (oldArgs.size() >= newArgs.size()) {
            return null;
        }
        for (int i = 0; i < oldArgs.size(); i++) {
            if (!oldArgs.get(i).equals(newArgs.get(i))) {
                return null; // a changed type in the prefix is not a shorter list; refuse
            }
        }
        boolean capture = localsCaptureRequested(null, handler, selector);
        if (MixinSelectorRepair.baseFits(candidate.injectorKind(), candidate, baseDescriptor(handler),
                picked, capture)) {
            return null; // already fits; nothing to do
        }
        String reason = "the selected member " + picked.name + picked.desc + " already contains the @At,"
                + " but the handler is shaped for the shorter older argument list " + oldArgs
                + "; the handler is rebuilt as the member's current argument list " + newArgs
                + " + " + (CI.equals(params.get(ciIndex)) ? "CallbackInfo" : "CallbackInfoReturnable")
                + (firstSugar < params.size() ? " + its unchanged sugar tail" : "");
        return planB(candidate, picked, picked, handler, internal, selector, selector, reason,
                firstSugar, oldArgs);
    }

    /** Tranche B: the handler's base parameter list is rebuilt as the new member's argument list. */
    private static Outcome planB(MixinLayoutIndex.Candidate candidate, MethodNode picked, MethodNode holder,
            MethodNode handler, String internal, String oldSelector, String newSelector, String reason,
            int firstSugar) {
        return planB(candidate, picked, holder, handler, internal, oldSelector, newSelector, reason,
                firstSugar, null);
    }

    /**
     * The same rewrite, with the old argument list supplied explicitly. {@code oldArgsOverride} is used
     * by the live-anchor shape repair: the anchor is already correct, but the handler is shaped for a
     * shorter argument list than the member now has, so the handler's own base parameters are the old
     * list and the member supplies the new one.
     */
    private static Outcome planB(MixinLayoutIndex.Candidate candidate, MethodNode picked, MethodNode holder,
            MethodNode handler, String internal, String oldSelector, String newSelector, String reason,
            int firstSugar, List<String> oldArgsOverride) {
        if (!"Inject".equals(candidate.injectorKind())) {
            String kind = candidate.injectorKind();
            if ("WrapOperation".equals(kind) || "WrapWithCondition".equals(kind)) {
                return planWrapper(candidate, holder, handler, internal, oldSelector, newSelector,
                        reason, firstSugar, kind);
            }
            return new Outcome(null, kindRefusal(candidate, holder, handler));
        }
        if (picked == null) {
            return new Outcome(null, "the selected member does not exist, so the argument list this"
                    + " handler was written for cannot be read from the host");
        }
        List<String> params = paramTypes(handler.desc);
        int ciIndex = -1;
        for (int i = 0; i < firstSugar; i++) {
            if (params.get(i).equals(CI) || params.get(i).equals(CIR)) {
                ciIndex = i;
                break;
            }
        }
        if (ciIndex < 0) {
            return new Outcome(null, "the handler's base parameters carry no"
                    + " CallbackInfo/CallbackInfoReturnable parameter");
        }
        if (ciIndex != firstSugar - 1) {
            if (firstSugar < params.size()) {
                return new Outcome(null, "the handler has parameter(s) between CallbackInfo and its"
                        + " MixinExtras sugar tail; MixinExtras only appends sugar, so this shape is not"
                        + " derivable");
            }
            return new Outcome(null, "the handler declares " + (params.size() - ciIndex - 1) + " parameter(s)"
                    + " after CallbackInfo without a MixinExtras sugar annotation; Mixin's positional local"
                    + " capture is not derived here");
        }
        List<String> oldCiType = List.of(params.get(ciIndex));
        List<String> oldArgs = oldArgsOverride != null ? oldArgsOverride : paramTypes(picked.desc);
        List<String> handlerArgs = params.subList(0, ciIndex);
        if (!handlerArgs.equals(oldArgs)) {
            return new Outcome(null, "the handler's parameters (" + handlerArgs + ") are not the old"
                    + " member's argument list (" + oldArgs + ")");
        }
        List<String> tail = new ArrayList<>(params.subList(firstSugar, params.size()));
        List<String> newArgs = paramTypes(holder.desc);
        String oldCi = oldCiType.get(0);
        String newCi = Type.getReturnType(holder.desc).equals(Type.VOID_TYPE) ? CI : CIR;
        if (oldCi.equals(CIR) && newCi.equals(CI)) {
            // CallbackInfoReturnable extends CallbackInfo, so the downgrade verifies for a body that
            // only uses CallbackInfo's own methods (cancel, isCancelled). A body that calls
            // setReturnValue (or any other CallbackInfoReturnable-specific method) would stop
            // verifying, so it is refused instead of rewritten.
            String used = returnableSpecificUse(handler);
            if (used != null) {
                return new Outcome(null, "the new member returns void, so CallbackInfoReturnable would"
                        + " become CallbackInfo, but the handler body calls " + used + "; that would no"
                        + " longer verify");
            }
        }

        // The new base's slot layout, and its parameter names (for the name+type proof).
        Map<Integer, String> newArgSlot = new LinkedHashMap<>();
        int slot = 1;
        for (String a : newArgs) {
            newArgSlot.put(slot, a);
            slot += descriptorLength(a);
        }
        int newCiSlot = slot;
        Map<Integer, String> newNames = lvt(holder);
        Map<String, Integer> byName = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> e : newArgSlot.entrySet()) {
            String name = newNames.get(e.getKey());
            if (name != null) {
                byName.putIfAbsent(name + "\u0000" + e.getValue(), e.getKey());
            }
        }
        Map<Integer, String> oldNames = oldArgsOverride != null ? lvt(handler) : lvt(picked);
        // The lists line up positionally only when the new list is the old one with trailing extra
        // arguments: then every old position is the same value in the same order.
        boolean positionalPrefix = newArgs.size() >= oldArgs.size()
                && newArgs.subList(0, oldArgs.size()).equals(oldArgs);

        Map<Integer, Integer> slots = new LinkedHashMap<>();
        // Old parameter index -> new parameter index, for the parameter ANNOTATIONS. An annotation
        // array is positional, so it has to be permuted with the parameters; lithium's @Local captures
        // would otherwise stay at their old indices and land on different parameters (measured: that
        // produced "Found non-trailing sugared parameters" and killed the launch).
        Map<Integer, Integer> paramIndex = new LinkedHashMap<>();
        Map<Integer, Integer> newSlotToIndex = new LinkedHashMap<>();
        int indexSlot = 1;
        for (int i = 0; i < newArgs.size(); i++) {
            newSlotToIndex.put(indexSlot, i);
            indexSlot += descriptorLength(newArgs.get(i));
        }
        newSlotToIndex.put(newCiSlot, newArgs.size());
        int tailIndexSlot = newCiSlot + descriptorLength(newCi);
        for (int i = 0; i < tail.size(); i++) {
            newSlotToIndex.put(tailIndexSlot, newArgs.size() + 1 + i);
            tailIndexSlot += descriptorLength(tail.get(i));
        }
        List<String> problems = new ArrayList<>();
        int oldSlot = 1;
        for (int i = 0; i < oldArgs.size(); i++) {
            String type = oldArgs.get(i);
            String name = oldNames.get(oldSlot);
            Integer mapped = name == null ? null : byName.get(name + "\u0000" + type);
            if (mapped == null && positionalPrefix) {
                mapped = oldSlot;
            }
            if (mapped == null) {
                boolean annotated = parameterAnnotation(handler, i, null) != null;
                if (annotated) {
                    problems.add("old argument '" + (name == null ? ("slot " + oldSlot) : name) + "' ("
                            + type + ") has no counterpart in " + holder.name + holder.desc
                            + " and carries a parameter annotation that cannot be relocated");
                } else if (readsAny(handler, oldSlot, descriptorLength(type))) {
                    problems.add("old argument '" + (name == null ? ("slot " + oldSlot) : name) + "' ("
                            + type + ") has no counterpart in " + holder.name + holder.desc
                            + " and the handler body reads it");
                }
                // otherwise the value is gone and unused: the parameter is dropped
            } else {
                slots.put(oldSlot, mapped);
                Integer newIndex = newSlotToIndex.get(mapped);
                if (newIndex != null) {
                    paramIndex.put(i, newIndex);
                }
            }
            oldSlot += descriptorLength(type);
        }
        int oldCiSlot = oldSlot;
        slots.put(oldCiSlot, newCiSlot);
        paramIndex.put(ciIndex, newArgs.size());
        int oldTailSlot = oldCiSlot + descriptorLength(oldCi);
        int newTailSlot = newCiSlot + descriptorLength(newCi);
        for (int i = 0; i < tail.size(); i++) {
            String t = tail.get(i);
            slots.put(oldTailSlot, newTailSlot);
            Integer newIndex = newSlotToIndex.get(newTailSlot);
            if (newIndex != null) {
                paramIndex.put(ciIndex + 1 + i, newIndex);
            }
            oldTailSlot += descriptorLength(t);
            newTailSlot += descriptorLength(t);
        }
        int oldFirstFree = oldTailSlot;
        int newFirstFree = newTailSlot;
        // The handler's own locals keep their relative layout but move by the growth of the parameter
        // area, so a wider new argument list cannot overwrite them (measured on entityculling's
        // tryExtractRenderState, whose own local sat exactly where the new Frustum parameter lands).
        int localShift = newFirstFree - oldFirstFree;
        if (localShift != 0) {
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof VarInsnNode var && var.var >= oldFirstFree) {
                    slots.put(var.var, var.var + localShift);
                } else if (insn instanceof org.objectweb.asm.tree.IincInsnNode inc
                        && inc.var >= oldFirstFree) {
                    slots.put(inc.var, inc.var + localShift);
                }
            }
        }

        String newDescriptor = descriptor(newArgs, newCi, tail);
        Map<Integer, String> oldTypes = paramTypesBySlot(handler.desc);
        Map<Integer, String> newTypes = paramTypesBySlot(newDescriptor);
        for (AbstractInsnNode insn : handler.instructions) {
            if (!(insn instanceof VarInsnNode var) || var.var == 0) {
                continue;
            }
            if (var.var >= oldFirstFree) {
                continue; // an own local, remapped above when the parameter area changed
            }
            Integer mapped = slots.get(var.var);
            if (mapped == null) {
                problems.add("the handler reads local slot " + var.var + ", which is not one of its"
                        + " mapped parameters; the rewrite cannot reason about it");
                continue;
            }
            if (!compatibleType(oldTypes.get(var.var), newTypes.get(mapped))) {
                problems.add("slot " + var.var + " (" + oldTypes.get(var.var) + ") would map to slot "
                        + mapped + " (" + newTypes.get(mapped) + ")");
            }
        }
        if (problems.isEmpty()) {
            String sugarProblem = sugarResolves(handler, firstSugar, holder, candidate);
            if (sugarProblem != null) {
                problems.add(sugarProblem);
            }
        }
        if (!problems.isEmpty()) {
            return new Outcome(null, String.join("; ", problems));
        }
        String why = reason + "; the handler's base parameters are re-derived as " + newArgs + " + "
                + (CI.equals(newCi) ? "CallbackInfo" : "CallbackInfoReturnable")
                + (tail.isEmpty() ? "" : " + " + tail.size() + " unchanged MixinExtras sugar parameter(s)")
                + " and " + slots.size() + " slot(s) are remapped";
        return new Outcome(new Plan(internal, candidate.mixinClass(), candidate.injectorName(),
                candidate.injectorDesc(), oldSelector, newSelector, newDescriptor, slots, paramIndex,
                "B", why, Map.of(), List.of()), null);
    }

    /**
     * Tranche W: rewrite a MixinExtras {@code @WrapOperation}/{@code @WrapWithCondition} handler whose
     * <b>wrapped call's descriptor drifted</b>. The handler's base parameters are the old call's values
     * (receiver when instance, then arguments, then {@code Operation} for WrapOperation); the host
     * instruction at the chosen @At supplies the new list. The rewrite is accepted only when
     *
     * <ul>
     *   <li>the call's return type is unchanged (a wrapper returning a different type is not type-safe);</li>
     *   <li>every old value that still exists in the new list maps by <b>exact type</b>, in order;</li>
     *   <li>every old value with no counterpart is never read by the body, except as a direct element of
     *       an {@code Operation.call(...)} array, which this rewrite regenerates from the new values;</li>
     *   <li>the handler's own locals keep their slots.</li>
     * </ul>
     *
     * <p>Everything else is refused with the exact incompatibility (a type that changed, a dropped value
     * the body computes with, an array whose elements are not the call's own values).
     */
    private static Outcome planWrapper(MixinLayoutIndex.Candidate candidate, MethodNode holder,
            MethodNode handler, String internal, String oldSelector, String newSelector, String reason,
            int firstSugar, String kind) {
        boolean condition = "WrapWithCondition".equals(kind);
        MethodInsnNode call = uniqueMatchingInvoke(candidate, holder);
        if (call == null) {
            return new Outcome(null, "the @At does not select exactly one method invocation in "
                    + holder.name + holder.desc);
        }
        String owner = call.owner;
        boolean isStatic = call.getOpcode() == Opcodes.INVOKESTATIC;
        if ("<init>".equals(call.name)) {
            return new Outcome(null, "the wrapped call is a constructor, whose receiver/return rewriting"
                    + " this rule does not model");
        }
        String returnType = Type.getReturnType(handler.desc).getDescriptor();
        String newReturn = Type.getReturnType(call.desc).getDescriptor();
        if (!returnType.equals(newReturn)) {
            return new Outcome(null, "the host call " + owner + "." + call.name + call.desc + " returns "
                    + newReturn + " but the handler returns " + returnType
                    + "; changing a wrapper's return type is not type-safe");
        }
        List<String> params = paramTypes(handler.desc);
        List<String> tail = new ArrayList<>(params.subList(firstSugar, params.size()));
        List<String> oldValues;
        if (condition) {
            oldValues = new ArrayList<>(params.subList(0, firstSugar));
        } else {
            if (firstSugar == 0 || !OPERATION.equals(params.get(firstSugar - 1))) {
                return new Outcome(null, "a @WrapOperation handler's last base parameter is not Operation,"
                        + " so its wrapped-call values cannot be separated from its sugar tail");
            }
            oldValues = new ArrayList<>(params.subList(0, firstSugar - 1));
        }
        List<String> newValues = new ArrayList<>();
        if (!isStatic) {
            newValues.add("L" + owner + ";");
        }
        newValues.addAll(paramTypes(call.desc));
        if (!isStatic && (oldValues.isEmpty() || !oldValues.get(0).equals("L" + owner + ";"))) {
            return new Outcome(null, "the host call is now an instance call on " + owner
                    + " but the handler's first value is "
                    + (oldValues.isEmpty() ? "absent" : oldValues.get(0)));
        }
        // Old value -> new value, by exact type and in order. A value with no counterpart is allowed
        // only when the body does not read it outside an Operation.call array.
        int[] map = new int[oldValues.size()];
        java.util.Arrays.fill(map, -1);
        List<String> mismatches = new ArrayList<>();
        int searchFrom = 0;
        for (int i = 0; i < oldValues.size(); i++) {
            String type = oldValues.get(i);
            int found = -1;
            for (int j = searchFrom; j < newValues.size(); j++) {
                if (newValues.get(j).equals(type)) {
                    found = j;
                    break;
                }
            }
            if (found < 0) {
                mismatches.add("#" + i + " " + type);
            } else {
                map[i] = found;
                searchFrom = found + 1;
            }
        }
        // Slot layout. The handler may itself be static (a static wrapped call), in which case its first
        // parameter is slot 0, not `this`.
        int oldThis = (handler.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        int[] oldParamSlot = new int[params.size()];
        int oldSlot = oldThis;
        for (int i = 0; i < params.size(); i++) {
            oldParamSlot[i] = oldSlot;
            oldSlot += descriptorLength(params.get(i));
        }
        int oldFirstFree = oldSlot;
        List<String> newBase = new ArrayList<>(newValues);
        if (!condition) {
            newBase.add(OPERATION);
        }
        List<String> newParams = new ArrayList<>(newBase);
        newParams.addAll(tail);
        int[] newParamSlot = new int[newParams.size()];
        int newSlot = oldThis;
        for (int i = 0; i < newParams.size(); i++) {
            newParamSlot[i] = newSlot;
            newSlot += descriptorLength(newParams.get(i));
        }
        int newFirstFree = newSlot;
        int operationIndex = condition ? -1 : newValues.size();
        Map<Integer, Integer> slots = new LinkedHashMap<>();
        Map<Integer, Integer> paramIndex = new LinkedHashMap<>();
        Set<Integer> droppedSlots = new LinkedHashSet<>();
        for (int i = 0; i < params.size(); i++) {
            Integer target;
            if (i < oldValues.size()) {
                target = map[i] < 0 ? null : map[i];
            } else if (!condition && i == oldValues.size()) {
                target = operationIndex;
            } else {
                target = newBase.size() + (i - firstSugar);
            }
            if (target == null) {
                droppedSlots.add(oldParamSlot[i]);
            } else {
                slots.put(oldParamSlot[i], newParamSlot[target]);
                paramIndex.put(i, target);
            }
        }
        // The handler's own locals (everything after its parameters) keep their relative layout but
        // move by the growth of the parameter area, so a wider new call cannot overwrite them.
        int localShift = newFirstFree - oldFirstFree;
        if (localShift != 0) {
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof VarInsnNode var && var.var >= oldFirstFree) {
                    slots.put(var.var, var.var + localShift);
                } else if (insn instanceof org.objectweb.asm.tree.IincInsnNode inc
                        && inc.var >= oldFirstFree) {
                    slots.put(inc.var, inc.var + localShift);
                }
            }
        }
        // Operation.call arrays: recognised, validated, and regenerated from the new values.
        List<OpArray> arrays = condition ? List.of() : operationArrays(handler);
        if (arrays == null) {
            return new Outcome(null, "the handler calls Operation::call in a form whose argument array"
                    + " this rule cannot identify");
        }
        Set<AbstractInsnNode> arrayNodes = new LinkedHashSet<>();
        for (OpArray array : arrays) {
            for (AbstractInsnNode node = array.anew(); node != null; node = node.getNext()) {
                arrayNodes.add(node);
                if (node == array.call()) {
                    break;
                }
            }
            arrayNodes.addAll(array.nodes());
            if (array.loadedSlots().size() != oldValues.size()) {
                return new Outcome(null, "the Operation::call array passes " + array.loadedSlots().size()
                        + " value(s) but the wrapped call has " + oldValues.size());
            }
            for (int i = 0; i < oldValues.size(); i++) {
                if (array.loadedSlots().get(i) != oldParamSlot[i]) {
                    return new Outcome(null, "the Operation::call array element #" + i + " is not the"
                            + " wrapped call's value #" + i + "; this rewrite only regenerates a direct"
                            + " receiver/argument array");
                }
            }
        }
        if (!condition && arrays.isEmpty()) {
            return new Outcome(null, "the handler calls Operation::call in no recognised direct"
                    + " argument array, so the drifted call cannot be supplied");
        }
        List<String> problems = new ArrayList<>();
        for (AbstractInsnNode insn : handler.instructions) {
            if (!(insn instanceof VarInsnNode var) || var.var == 0) {
                continue;
            }
            Integer mapped = slots.get(var.var);
            if (mapped != null) {
                continue;
            }
            if (droppedSlots.contains(var.var)) {
                if (!arrayNodes.contains(insn)) {
                    problems.add("the body reads the dropped value at slot " + var.var);
                }
                continue;
            }
            if (var.var >= oldFirstFree) {
                // An own local: remapped by localShift above when the parameter area changed.
                continue;
            }
            problems.add("the handler reads local slot " + var.var
                    + ", which is not one of its mapped parameters");
        }
        if (!problems.isEmpty()) {
            return new Outcome(null, String.join("; ", problems));
        }
        String newDescriptor = descriptorFor(newParams, returnType);
        List<Integer> arraySlots = new ArrayList<>();
        for (int i = 0; i < newValues.size(); i++) {
            arraySlots.add(newParamSlot[i]);
        }
        String why = reason + "; the wrapped call's descriptor drifted and the handler is rebuilt from "
                + oldValues + " to " + newValues
                + (mismatches.isEmpty() ? "" : " (dropping " + String.join(", ", mismatches) + ")")
                + ", with " + slots.size() + " slot(s) remapped"
                + (condition ? "" : " and its Operation::call array regenerated from the new values");
        return new Outcome(new Plan(internal, candidate.mixinClass(), candidate.injectorName(),
                candidate.injectorDesc(), oldSelector, newSelector, newDescriptor, slots, paramIndex,
                condition ? "W" : "W", why, Map.of(), arraySlots), null);
    }

    /** One recognised direct {@code Operation.call(new Object[]{...})} array. */
    private record OpArray(MethodInsnNode call, AbstractInsnNode count, AbstractInsnNode anew,
            List<AbstractInsnNode> nodes, List<Integer> loadedSlots) {}

    /**
     * Every {@code Operation::call} array in the handler, with the parameter slot each element loads.
     * Returns {@code null} when one {@code Operation::call} exists but is not a direct, straight-line
     * array of single variable loads.
     */
    private static List<OpArray> operationArrays(MethodNode handler) {
        List<OpArray> out = new ArrayList<>();
        int operationCalls = 0;
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn instanceof MethodInsnNode call
                    && "com/llamalad7/mixinextras/injector/wrapoperation/Operation".equals(call.owner)
                    && "call".equals(call.name)
                    && "([Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
                operationCalls++;
            }
        }
        for (AbstractInsnNode insn : handler.instructions) {
            if (!(insn instanceof TypeInsnNode t) || t.getOpcode() != Opcodes.ANEWARRAY
                    || !"java/lang/Object".equals(t.desc)) {
                continue;
            }
            AbstractInsnNode count = previousReal(t);
            if (!isIntConst(count)) {
                continue;
            }
            List<AbstractInsnNode> nodes = new ArrayList<>();
            List<Integer> slots = new ArrayList<>();
            AbstractInsnNode node = t.getNext();
            boolean ok = true;
            while (node != null) {
                if (isMetadata(node)) {
                    nodes.add(node);
                    node = node.getNext();
                    continue;
                }
                if (node instanceof MethodInsnNode call) {
                    if ("com/llamalad7/mixinextras/injector/wrapoperation/Operation".equals(call.owner)
                            && "call".equals(call.name)
                            && "([Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)) {
                        nodes.add(node);
                        if (intConst(count) != slots.size()) {
                            return null;
                        }
                        out.add(new OpArray(call, count, t, List.copyOf(nodes), List.copyOf(slots)));
                    }
                    break;
                }
                if (!(node instanceof InsnNode dup) || dup.getOpcode() != Opcodes.DUP) {
                    ok = false;
                    break;
                }
                nodes.add(node);
                node = node.getNext();
                while (node != null && isMetadata(node)) {
                    nodes.add(node);
                    node = node.getNext();
                }
                if (node == null || !isIntConst(node)) {
                    ok = false;
                    break;
                }
                nodes.add(node);
                node = node.getNext();
                List<AbstractInsnNode> value = new ArrayList<>();
                while (node != null && !(node instanceof InsnNode a && a.getOpcode() == Opcodes.AASTORE)) {
                    value.add(node);
                    nodes.add(node);
                    node = node.getNext();
                }
                if (node == null) {
                    ok = false;
                    break;
                }
                nodes.add(node);
                node = node.getNext();
                Integer slot = singleValueSlot(value);
                if (slot == null) {
                    ok = false;
                    break;
                }
                slots.add(slot);
            }
            if (!ok) {
                continue;
            }
        }
        if (out.size() < operationCalls) {
            // At least one Operation::call is not a recognised direct array.
            return null;
        }
        return out;
    }

    private static int intConst(AbstractInsnNode n) {
        if (n instanceof InsnNode i) {
            return i.getOpcode() - Opcodes.ICONST_0;
        }
        if (n instanceof IntInsnNode i) {
            return i.operand;
        }
        if (n instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof Integer value) {
            return value;
        }
        return Integer.MIN_VALUE;
    }

    /** The one parameter slot a value expression loads, or null when it is not a single load (plus boxing). */
    private static Integer singleValueSlot(List<AbstractInsnNode> value) {
        Integer slot = null;
        for (AbstractInsnNode n : value) {
            if (isMetadata(n)) {
                continue;
            }
            if (n instanceof VarInsnNode var) {
                if (slot != null) {
                    return null;
                }
                slot = var.var;
            } else if (n instanceof MethodInsnNode box) {
                if (!box.owner.startsWith("java/lang/") || !"valueOf".equals(box.name)) {
                    return null;
                }
            } else if (!(n instanceof TypeInsnNode)) {
                return null;
            }
        }
        return slot;
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
        AbstractInsnNode n = insn.getPrevious();
        while (n != null && isMetadata(n)) {
            n = n.getPrevious();
        }
        return n;
    }

    private static boolean isMetadata(AbstractInsnNode n) {
        return n instanceof org.objectweb.asm.tree.LabelNode
                || n instanceof org.objectweb.asm.tree.LineNumberNode
                || n instanceof org.objectweb.asm.tree.FrameNode;
    }

    private static boolean isIntConst(AbstractInsnNode n) {
        if (n instanceof InsnNode i) {
            return i.getOpcode() >= Opcodes.ICONST_0 && i.getOpcode() <= Opcodes.ICONST_5;
        }
        if (n instanceof IntInsnNode i) {
            return i.getOpcode() == Opcodes.BIPUSH || i.getOpcode() == Opcodes.SIPUSH;
        }
        return n instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof Integer;
    }

    private static String descriptorFor(List<String> params, String returnType) {
        StringBuilder sb = new StringBuilder("(");
        for (String p : params) {
            sb.append(p);
        }
        return sb.append(')').append(returnType).toString();
    }

    /** The unique invocation the candidate's @At selects in this holder, or null. */
    private static MethodInsnNode uniqueMatchingInvoke(MixinLayoutIndex.Candidate candidate, MethodNode holder) {
        MethodInsnNode found = null;
        String desc = null;
        boolean isStatic = false;
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || !"INVOKE".equals(at.kind()) || at.target() == null) {
                return null;
            }
            Target t = parseAtTarget(at.target());
            if (t == null) {
                return null;
            }
            for (AbstractInsnNode insn : holder.instructions) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(t.owner())
                        || !call.name.equals(t.name())) {
                    continue;
                }
                boolean s = call.getOpcode() == Opcodes.INVOKESTATIC;
                if (found == null) {
                    found = call;
                    desc = call.desc;
                    isStatic = s;
                } else if (!desc.equals(call.desc) || isStatic != s) {
                    return null;
                }
            }
        }
        return found;
    }

    /**
     * The specific incompatibility for an injector kind this rule does not rewrite (or whose shape did
     * not fit). Every message names the fact, never a mod.
     */
    private static String kindRefusal(MixinLayoutIndex.Candidate candidate, MethodNode holder, MethodNode handler) {
        String kind = candidate.injectorKind();
        if ("ModifyArg".equals(kind)) {
            MethodInsnNode call = uniqueMatchingInvoke(candidate, holder);
            if (call != null) {
                List<String> args = paramTypes(call.desc);
                int index = candidate.modifyArgIndex();
                String ret = Type.getReturnType(handler.desc).getDescriptor();
                if (index >= args.size()) {
                    return "@ModifyArg index " + index + " is outside " + call.name + call.desc
                            + ", which has " + args.size() + " argument(s)";
                }
                if (index >= 0 && !args.get(index).equals(ret)) {
                    return "@ModifyArg index " + index + " is " + args.get(index) + " in " + call.name
                            + call.desc + " but the handler returns " + ret
                            + "; the index is invalid for the chosen target";
                }
            }
        }
        if ("Redirect".equals(kind) || "WrapMethod".equals(kind)) {
            return "the handler shape for @" + kind + " does not fit the instruction at the @At, and"
                    + " this rule only rewrites an @WrapOperation wrapper's argument list (a @" + kind
                    + " body would also have to change the call it makes)";
        }
        return "the handler shape for @" + kind + " is not the target method's argument list and this"
                + " rule rewrites only @Inject and @WrapOperation";
    }

    /** Whether this class file really carries that handler with an injector naming the selector. */
    private static boolean hasInjectorNaming(byte[] classBytes, String handlerName, String handlerDesc,
            String selector) {
        try {
            ClassNode node = new ClassNode();
            new ClassReader(classBytes).accept(node, 0);
            for (MethodNode m : node.methods) {
                if (m.name.equals(handlerName) && m.desc.equals(handlerDesc)) {
                    return injectorNaming(m, selector) != null;
                }
            }
        } catch (Throwable t) {
            return false;
        }
        return false;
    }

    /** Applies one plan to the mixin class node. Returns false when the annotation is absent. */
    private static boolean applyPlan(ClassNode node, Plan plan) {
        MethodNode handler = null;
        for (MethodNode m : node.methods) {
            if (m.name.equals(plan.injectorName()) && m.desc.equals(plan.injectorDesc())) {
                handler = m;
                break;
            }
        }
        if (handler == null) {
            return false;
        }
        AnnotationNode injector = injectorNaming(handler, plan.oldSelector());
        if (injector == null) {
            // A previous plan for the same handler may already have rewritten the selector (several
            // @At on one injector are not derived, so this is only a guard).
            injector = injectorNaming(handler, plan.newSelector());
            if (injector == null) {
                return false;
            }
        }
        boolean changed = replaceAnnotationList(injector, "method", plan.oldSelector(), plan.newSelector());
        if (!plan.atTargets().isEmpty()) {
            changed |= replaceAtTargets(injector, plan.atTargets());
        }
        if (plan.newDescriptor() != null) {
            changed = true;
            handler.desc = plan.newDescriptor();
            if (handler.signature != null) {
                handler.signature = null;
            }
            if (handler.parameters != null) {
                for (var p : handler.parameters) {
                    p.name = null;
                }
            }
            // The LocalVariableTable describes the OLD parameter list; after the rewrite it would name
            // slots that now hold different parameters. It is debug information only, so it is dropped
            // rather than left stale.
            handler.localVariables = null;
            handler.visibleLocalVariableAnnotations = null;
            handler.invisibleLocalVariableAnnotations = null;
            // A parameter annotation array is positional, so the rewrite permutes it with the
            // parameters: a parameter that moved keeps its annotation, a new parameter gets none, and a
            // dropped parameter's annotation goes away with it (the plan refuses an annotated drop).
            int newCount = paramTypes(plan.newDescriptor()).size();
            if (handler.visibleParameterAnnotations != null) {
                handler.visibleParameterAnnotations = remap(handler.visibleParameterAnnotations,
                        plan.parameterIndex(), newCount);
                handler.visibleAnnotableParameterCount = newCount;
            }
            if (handler.invisibleParameterAnnotations != null) {
                handler.invisibleParameterAnnotations = remap(handler.invisibleParameterAnnotations,
                        plan.parameterIndex(), newCount);
                handler.invisibleAnnotableParameterCount = newCount;
            }
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof VarInsnNode var) {
                    Integer mapped = plan.slots().get(var.var);
                    if (mapped != null) {
                        var.var = mapped;
                    }
                } else if (insn instanceof org.objectweb.asm.tree.IincInsnNode inc) {
                    Integer mapped = plan.slots().get(inc.var);
                    if (mapped != null) {
                        inc.var = mapped;
                    }
                }
            }
            if (plan.operationCallSlots() != null && !plan.operationCallSlots().isEmpty()) {
                rewriteOperationArrays(handler, plan.operationCallSlots());
            }
        }
        return changed;
    }

    /**
     * Replaces every recognised {@code Operation.call(new Object[]{...})} argument array with one built
     * from the rewritten handler's own values, in the wrapped call's order. The generic slot remap has
     * already moved the old loads; this step changes the <em>number and order</em> of the values to the
     * drifted call's list.
     */
    private static void rewriteOperationArrays(MethodNode handler, List<Integer> slots) {
        Map<Integer, String> types = paramTypesBySlot(handler.desc, (handler.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1);
        List<OpArray> arrays = operationArrays(handler);
        if (arrays == null || arrays.isEmpty()) {
            return;
        }
        for (OpArray array : arrays) {
            handler.instructions.remove(array.count());
            handler.instructions.remove(array.anew());
            for (AbstractInsnNode node : array.nodes()) {
                if (node != array.call() && !isMetadata(node)) {
                    handler.instructions.remove(node);
                }
            }
            InsnList build = new InsnList();
            pushInt(build, slots.size());
            build.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
            for (int i = 0; i < slots.size(); i++) {
                build.add(new InsnNode(Opcodes.DUP));
                pushInt(build, i);
                String type = types.get(slots.get(i));
                build.add(new VarInsnNode(Type.getType(type).getOpcode(Opcodes.ILOAD), slots.get(i)));
                if (Type.getType(type).getSort() != Type.OBJECT && Type.getType(type).getSort() != Type.ARRAY) {
                    build.add(new MethodInsnNode(Opcodes.INVOKESTATIC, boxOwner(type), "valueOf",
                            "(" + type + ")L" + boxOwner(type) + ";", false));
                }
                build.add(new InsnNode(Opcodes.AASTORE));
            }
            handler.instructions.insertBefore(array.call(), build);
        }
    }

    private static String boxOwner(String descriptor) {
        Type type = Type.getType(descriptor);
        switch (type.getSort()) {
            case Type.BOOLEAN: return "java/lang/Boolean";
            case Type.BYTE: return "java/lang/Byte";
            case Type.CHAR: return "java/lang/Character";
            case Type.SHORT: return "java/lang/Short";
            case Type.INT: return "java/lang/Integer";
            case Type.FLOAT: return "java/lang/Float";
            case Type.LONG: return "java/lang/Long";
            case Type.DOUBLE: return "java/lang/Double";
            default: return "java/lang/Object";
        }
    }

    private static void pushInt(InsnList list, int value) {
        if (value >= -1 && value <= 5) {
            list.add(new InsnNode(Opcodes.ICONST_0 + value));
        } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            list.add(new IntInsnNode(Opcodes.BIPUSH, value));
        } else {
            list.add(new IntInsnNode(Opcodes.SIPUSH, value));
        }
    }

    /**
     * Permutes a positional parameter-annotation array into the rewritten parameter list: entry
     * {@code i} (old parameter) moves to {@code map.get(i)}; positions with no source are empty (which
     * is what a newly added argument needs), and an old parameter with no destination has been dropped.
     */
    private static List<AnnotationNode>[] remap(List<AnnotationNode>[] annotations,
            Map<Integer, Integer> map, int count) {
        if (annotations == null || map.isEmpty()) {
            return annotations;
        }
        List<AnnotationNode>[] out = new List[count];
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            int from = e.getKey();
            int to = e.getValue();
            if (from < annotations.length && to < count) {
                out[to] = annotations[from];
            }
        }
        return out;
    }

    private static void publishHandled(String modId, String mixinClass, String injector) {
        try {
            java.nio.file.Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            java.nio.file.Path file = dir.resolve(".forbric").resolve(MixinRelocatedCallEdge.MIXIN_RETARGETED_FILE);
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, modId + "|" + mixinClass + "|" + injector
                    + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-retarget: could not publish handled key (" + t + ")");
        }
    }

    // -------------------- small derivation helpers --------------------

    private record LocalSpec(String type, int index, int ordinal, boolean argsOnly) {
        String describe() {
            return (argsOnly ? "argsOnly " : "") + type + (index >= 0 ? " index=" + index : " ordinal="
                    + ordinal);
        }
    }

    private static LocalSpec localSpec(AnnotationNode annotation, String parameterType) {
        String type = parameterType;
        Object value = MixinLayoutIndex.annotationValue(annotation, "type");
        if (value instanceof Type t && !t.getDescriptor().equals("V")) {
            type = t.getDescriptor();
        }
        Integer index = MixinLayoutIndex.annotationValue(annotation, "index") instanceof Integer i ? i : -1;
        Integer ordinal = MixinLayoutIndex.annotationValue(annotation, "ordinal") instanceof Integer o ? o : -1;
        boolean argsOnly = Boolean.TRUE.equals(MixinLayoutIndex.annotationValue(annotation, "argsOnly"));
        return new LocalSpec(type, index, ordinal < 0 ? 0 : ordinal, argsOnly);
    }

    private static AnnotationNode localAnnotation(MethodNode handler, int paramIndex) {
        for (List<AnnotationNode>[] lists : new List[][] {handler.visibleParameterAnnotations,
                handler.invisibleParameterAnnotations}) {
            if (lists == null || paramIndex >= lists.length || lists[paramIndex] == null) {
                continue;
            }
            for (AnnotationNode a : lists[paramIndex]) {
                if (LOCAL.equals(a.desc)) {
                    return a;
                }
            }
        }
        return null;
    }

    /** The package every MixinExtras "sugar" parameter annotation lives in. */
    private static final String SUGAR_PREFIX = "Lcom/llamalad7/mixinextras/sugar/";

    /** The sugar annotations that consume a parameter slot at apply time. */
    private static final Set<String> SUGAR_ANNOTATIONS = Set.of("Local", "Share", "This", "Return");

    /**
     * The first parameter index of the handler's trailing MixinExtras sugar run, or the parameter count
     * when it has none. {@code -1} means a sugar annotation appears before an unannotated parameter, so
     * the handler is not "base parameters then sugar" and this rule does not model it.
     */
    private static int sugarTailStart(MethodNode handler) {
        int count = paramTypes(handler.desc).size();
        int first = count;
        for (int i = 0; i < count; i++) {
            if (isSugarParameter(handler, i)) {
                if (first == count) {
                    first = i;
                }
            } else if (first != count) {
                return -1;
            }
        }
        return first;
    }

    private static boolean isSugarParameter(MethodNode handler, int index) {
        for (List<AnnotationNode>[] lists : new List[][] {handler.visibleParameterAnnotations,
                handler.invisibleParameterAnnotations}) {
            if (lists == null || index >= lists.length || lists[index] == null) {
                continue;
            }
            for (AnnotationNode a : lists[index]) {
                if (a.desc != null && a.desc.startsWith(SUGAR_PREFIX)
                        && SUGAR_ANNOTATIONS.contains(a.desc.substring(SUGAR_PREFIX.length(),
                                a.desc.length() - 1))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The handler's descriptor with its trailing sugar parameters removed. */
    private static String baseDescriptor(MethodNode handler) {
        List<String> params = paramTypes(handler.desc);
        int first = sugarTailStart(handler);
        if (first < 0) {
            first = params.size();
        }
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < first; i++) {
            sb.append(params.get(i));
        }
        return sb.append(')').append(handler.desc.substring(handler.desc.indexOf(')') + 1)).toString();
    }

    private static AnnotationNode parameterAnnotation(MethodNode handler, int index, String desc) {
        for (List<AnnotationNode>[] lists : new List[][] {handler.visibleParameterAnnotations,
                handler.invisibleParameterAnnotations}) {
            if (lists == null || index >= lists.length || lists[index] == null) {
                continue;
            }
            for (AnnotationNode a : lists[index]) {
                if (desc == null || desc.equals(a.desc)) {
                    return a;
                }
            }
        }
        return null;
    }

    private static boolean isLocalRefType(String descriptor) {
        return descriptor != null && descriptor.startsWith("Lcom/llamalad7/mixinextras/sugar/ref/");
    }

    /**
     * Whether every {@code @Local} sugar parameter of the handler can be resolved in the <b>new</b>
     * member at the new anchor. MixinExtras throws when it cannot ("Unable to find matching local!"),
     * which would abort the mixin apply, so this is checked before such a plan is offered rather than
     * discovered at runtime. {@code @Share} and {@code @This} name no target variable and are not
     * checked.
     */
    private static String sugarResolves(MethodNode handler, int firstSugar, MethodNode holder,
            MixinLayoutIndex.Candidate candidate) {
        List<String> params = paramTypes(handler.desc);
        if (firstSugar >= params.size()) {
            return null;
        }
        boolean anyLocal = false;
        for (int i = firstSugar; i < params.size() && !anyLocal; i++) {
            anyLocal = parameterAnnotation(handler, i, LOCAL) != null;
        }
        if (!anyLocal) {
            // @Share / @This create their value at the injection point; they resolve no target variable.
            return null;
        }
        List<Integer> anchors = anchorIndices(holder, candidate.ats().get(0));
        if (anchors.isEmpty()) {
            return "the new member " + holder.name + holder.desc + " does not contain the @At, so a"
                    + " MixinExtras capture cannot be resolved there";
        }
        for (int i = firstSugar; i < params.size(); i++) {
            AnnotationNode annotation = parameterAnnotation(handler, i, LOCAL);
            if (annotation == null) {
                continue;
            }
            String type = params.get(i);
            if (isLocalRefType(type) && MixinLayoutIndex.annotationValue(annotation, "type") == null) {
                return "the @Local capture at parameter " + i + " names its target type only in a generic"
                        + " signature, which this rule does not read";
            }
            LocalSpec spec = localSpec(annotation, type);
            for (int anchor : anchors) {
                if (resolveLocal(holder, anchor, spec) == null) {
                    return "@Local(" + spec.describe() + ") at parameter " + i + " resolves to no variable"
                            + " in the new member " + holder.name + holder.desc;
                }
            }
        }
        return null;
    }

    /**
     * A method of {@code CallbackInfoReturnable} that the handler body calls, or {@code null} when the
     * body only uses what {@code CallbackInfo} already offers (the callback is its slot 0 receiver).
     */
    private static String returnableSpecificUse(MethodNode handler) {
        String internal = CIR.substring(1, CIR.length() - 1);
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn instanceof MethodInsnNode call && internal.equals(call.owner)) {
                return call.owner.replace('/', '.') + "." + call.name;
            }
            if (insn instanceof TypeInsnNode type && internal.equals(type.desc)) {
                return "a checkcast to " + internal.replace('/', '.');
            }
            if (insn instanceof FieldInsnNode field && internal.equals(field.owner)) {
                return field.owner.replace('/', '.') + "." + field.name;
            }
        }
        return null;
    }

    /** Whether the handler body reads any slot in {@code [from, from+length)}. */
    private static boolean readsAny(MethodNode handler, int from, int length) {
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn instanceof VarInsnNode var && var.var >= from && var.var < from + length) {
                return true;
            }
        }
        return false;
    }

    private static boolean localsCaptureRequested(ClassNode mixin, MethodNode handler, String selector) {
        AnnotationNode injector = injectorNaming(handler, selector);
        if (injector == null) {
            return false;
        }
        Object value = MixinLayoutIndex.annotationValue(injector, "locals");
        if (value instanceof String[] enumValue && enumValue.length >= 2) {
            return !("NO_CAPTURE".equals(enumValue[1]) || "PRINT".equals(enumValue[1]));
        }
        return false;
    }

    /** The index of the single instruction matching the @At in this member, or -1. */
    private static int anchorIndex(MethodNode method, MixinLayoutIndex.AtSpec at) {
        if (method == null || at == null || at.target() == null) {
            return -1;
        }
        int found = -1;
        for (int i = 0; i < method.instructions.size(); i++) {
            if (!matchesAt(method.instructions.get(i), at)) {
                continue;
            }
            if (found >= 0) {
                return -1; // several occurrences: capture equivalence cannot be positional
            }
            found = i;
        }
        return found;
    }

    /** Every instruction index matching the @At in this member. */
    private static List<Integer> anchorIndices(MethodNode method, MixinLayoutIndex.AtSpec at) {
        List<Integer> out = new ArrayList<>();
        if (method == null || at == null || at.target() == null) {
            return out;
        }
        for (int i = 0; i < method.instructions.size(); i++) {
            if (matchesAt(method.instructions.get(i), at)) {
                out.add(i);
            }
        }
        return out;
    }

    private static boolean matchesAt(AbstractInsnNode insn, MixinLayoutIndex.AtSpec at) {
        if ("INVOKE".equals(at.kind()) && insn instanceof MethodInsnNode call) {
            Target target = parseAtTarget(at.target());
            return target != null && call.owner.equals(target.owner()) && call.name.equals(target.name())
                    && call.desc.equals(target.desc());
        }
        if ("FIELD".equals(at.kind()) && insn instanceof FieldInsnNode field) {
            Target target = parseAtTarget(at.target());
            return target != null && field.owner.equals(target.owner()) && field.name.equals(target.name())
                    && (target.desc().isEmpty() || field.desc.equals(target.desc()));
        }
        return false;
    }

    private record Target(String owner, String name, String desc) {}

    /** The owner type of a targeted {@code @At}, or {@code null} when it is not a resolvable target. */
    private static String atOwner(MixinLayoutIndex.AtSpec at) {
        Target target = at == null ? null : parseAtTarget(at.target());
        return target == null ? null : target.owner();
    }

    private static Target parseAtTarget(String target) {
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return null;
        }
        int semi = target.indexOf(';');
        int open = target.indexOf('(', semi + 1);
        if (open >= 0) {
            return new Target(target.substring(1, semi), target.substring(semi + 1, open),
                    target.substring(open));
        }
        int colon = target.indexOf(':', semi + 1);
        if (colon < 0) {
            return new Target(target.substring(1, semi), target.substring(semi + 1), "");
        }
        return new Target(target.substring(1, semi), target.substring(semi + 1, colon),
                target.substring(colon + 1));
    }

    /** All LocalVariableTable entries valid at the given instruction, keyed by name. */
    private static Map<Integer, String> lvt(MethodNode method) {
        Map<Integer, String> names = new LinkedHashMap<>();
        if (method.localVariables == null) {
            return names;
        }
        for (LocalVariableNode lv : method.localVariables) {
            if (lv.index >= 0) {
                names.putIfAbsent(lv.index, lv.name);
            }
        }
        return names;
    }

    private static List<LocalVariableNode> variablesAt(MethodNode method, int index) {
        Map<Integer, LocalVariableNode> bySlot = new LinkedHashMap<>();
        if (method.localVariables == null) {
            return List.of();
        }
        for (LocalVariableNode lv : method.localVariables) {
            int start = method.instructions.indexOf(lv.start);
            int end = method.instructions.indexOf(lv.end);
            if (lv.index < 0 || start < 0 || end < 0 || index < start || index > end) {
                continue;
            }
            bySlot.putIfAbsent(lv.index, lv);
        }
        List<LocalVariableNode> out = new ArrayList<>(bySlot.values());
        out.sort(java.util.Comparator.comparingInt(v -> v.index));
        return out;
    }

    /** The method's own locals (not its parameters) captured by Mixin's positional locals capture. */
    private static List<LocalVariableNode> captures(MethodNode method, int index) {
        int first = 1;
        for (Type type : Type.getArgumentTypes(method.desc)) {
            first += type.getSize();
        }
        List<LocalVariableNode> out = new ArrayList<>();
        for (LocalVariableNode lv : variablesAt(method, index)) {
            if (lv.index >= first) {
                out.add(lv);
            }
        }
        return out;
    }

    private static LocalVariableNode resolveLocal(MethodNode method, int index, LocalSpec spec) {
        List<LocalVariableNode> variables = variablesAt(method, index);
        if (variables.isEmpty()) {
            return null;
        }
        int argSlots = 1;
        for (Type type : Type.getArgumentTypes(method.desc)) {
            argSlots += type.getSize();
        }
        List<LocalVariableNode> candidates = new ArrayList<>();
        for (LocalVariableNode v : variables) {
            // MixinExtras' @Local searches every local in scope at the injection point, which includes
            // the target method's arguments; argsOnly=true narrows that to the arguments only.
            if (spec.argsOnly() && v.index >= argSlots) {
                continue;
            }
            if (!v.desc.equals(spec.type())) {
                continue;
            }
            candidates.add(v);
        }
        if (spec.index() >= 0) {
            for (LocalVariableNode v : candidates) {
                if (v.index == spec.index()) {
                    return v;
                }
            }
            return null;
        }
        return spec.ordinal() < candidates.size() ? candidates.get(spec.ordinal()) : null;
    }

    private static int newCiSlot(MethodNode holder, String callbackType) {
        int slot = 1;
        for (Type type : Type.getArgumentTypes(holder.desc)) {
            slot += type.getSize();
        }
        return slot;
    }

    private static boolean compatibleType(String oldType, String newType) {
        if (newType == null) {
            return false;
        }
        if (oldType.equals(newType)) {
            return true;
        }
        // A void target's CallbackInfo becomes CallbackInfoReturnable for a value-returning target;
        // every method the handler can call on it is inherited, so only the declared type changes.
        return CI.equals(oldType) && CIR.equals(newType);
    }

    private static Map<Integer, String> paramTypesBySlot(String descriptor) {
        return paramTypesBySlot(descriptor, 1);
    }

    private static Map<Integer, String> paramTypesBySlot(String descriptor, int firstSlot) {
        Map<Integer, String> out = new LinkedHashMap<>();
        int slot = firstSlot;
        for (Type type : Type.getArgumentTypes(descriptor)) {
            out.put(slot, type.getDescriptor());
            slot += type.getSize();
        }
        return out;
    }

    private static String descriptor(List<String> args, String callback, List<String> tail) {
        StringBuilder sb = new StringBuilder("(");
        for (String arg : args) {
            sb.append(arg);
        }
        sb.append(callback);
        for (String t : tail) {
            sb.append(t);
        }
        return sb.append(")V").toString();
    }

    private static Entry buildOne(JarContents jar, String modId, Row row, Set<Row> applied,
            java.nio.file.Path overlayRoot) throws IOException {
        // The config carries a package prefix; rows name the class as Mixin resolves it.
        String configText = null;
        byte[] configBytes = jar.readFile(row.config().equals("*") ? "" : row.config());
        if (configBytes != null) {
            configText = new String(configBytes, StandardCharsets.UTF_8);
        }
        String prefix = "";
        if (configText != null) {
            Object parsed = Json.parse(configText);
            if (parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> obj = (Map<String, Object>) map;
                String pkg = Json.optString(obj, "package");
                if (pkg != null && !pkg.isBlank()) {
                    prefix = pkg.replace('.', '/') + "/";
                }
            }
        }

        String internal = prefix + row.mixinClass().replace('.', '/');
        byte[] original = null;
        if (overlayRoot != null) {
            java.nio.file.Path shadow = overlayRoot.resolve(internal + ".class");
            if (java.nio.file.Files.isRegularFile(shadow)) {
                original = java.nio.file.Files.readAllBytes(shadow);
            }
        }
        if (original == null) {
            original = jar.readFile(internal + ".class");
        }
        if (original == null) {
            Trace.warn("mixin-retarget: " + internal + ".class is not in " + modId + "; row not applied");
            return null;
        }

        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);

        // Find the handler: ANY injector annotation whose `method` names the old selector, in either
        // annotation list. Measured 2026-10-24: the first version looked only for @Inject in the visible
        // list, so c2me's @ModifyArg handler (no CallbackInfo parameter, CLASS-retention annotation) was
        // never found and the row reported INERT for a class that plainly carries it.
        MethodNode handler = null;
        AnnotationNode injector = null;

        for (MethodNode m : node.methods) {
            AnnotationNode found = injectorNaming(m, row.oldSelector());

            if (found != null) {
                handler = m;
                injector = found;
                break;
            }
        }

        if (handler == null) {
            Trace.warn("mixin-retarget: " + internal + " has no injector naming " + row.oldSelector()
                    + "; row not applied");
            return null;
        }

        String oldDescriptor = handler.desc;

        // SELECTOR-ONLY case, measured 2026-10-24: a @ModifyArg handler may take nothing but the modified
        // value (Mixin's short form), and then the anchor can move without touching the handler at all -
        // only `method=` changes. The table expresses it by repeating the old descriptor. Detected here so
        // the type and name guards below are skipped rather than asked to map a descriptor onto itself.
        boolean selectorOnly = row.newDescriptor().equals(oldDescriptor);

        if (selectorOnly && !row.slots().isEmpty()) {
            Trace.warn("mixin-retarget: " + internal + " asks for a selector-only retarget but also gives a"
                    + " slot map; row not applied (one or the other)");
            return null;
        }

        List<String> oldParams = paramTypes(oldDescriptor);
        int oldThis = (handler.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        int oldSlot = oldThis;
        Map<Integer, String> oldTypes = new LinkedHashMap<>();
        for (String type : oldParams) {
            oldTypes.put(oldSlot, type);
            oldSlot += descriptorLength(type);
        }

        List<String> newParams = paramTypes(row.newDescriptor());

        if (!selectorOnly && (newParams.isEmpty() || !newParams.get(newParams.size() - 1)
                .equals("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;"))) {
            Trace.warn("mixin-retarget: the new descriptor for " + internal
                    + " does not end in CallbackInfo; row not applied");
            return null;
        }

        // GUARD: every slot the handler touches must be mapped, and mapped slots must keep their type.
        int newThis = oldThis;
        int newSlot = newThis;
        Map<Integer, String> newTypes = new LinkedHashMap<>();
        for (String type : newParams) {
            newTypes.put(newSlot, type);
            newSlot += descriptorLength(type);
        }

        for (AbstractInsnNode insn : handler.instructions) {
            if (selectorOnly || !(insn instanceof VarInsnNode var)) {
                continue;
            }
            int index = var.var;
            if (index == 0) {
                continue;
            }
            String oldType = oldTypes.get(index);
            if (oldType == null) {
                Trace.warn("mixin-retarget: " + internal + " reads slot " + index
                        + ", which is not a parameter of the old handler; row not applied (a local the"
                        + " rewrite cannot reason about)");
                return null;
            }
            Integer mapped = row.slots().get(index);
            if (mapped == null) {
                Trace.warn("mixin-retarget: " + internal + " reads slot " + index + " (" + oldType
                        + ") with no entry in the slot map; row not applied");
                return null;
            }
            String newType = newTypes.get(mapped);
            if (newType == null || !newType.equals(oldType)) {
                Trace.warn("mixin-retarget: " + internal + " slot " + index + " (" + oldType
                        + ") would map to slot " + mapped + " (" + newType + "); row not applied");
                return null;
            }
        }

        // NAME GUARD: the host's own LocalVariableTable is the only thing that can say which of two
        // same-typed parameters is the "old" and which the "new" state. Checked after the type guard,
        // because a type mismatch is caught earlier and more cheaply.
        if (!selectorOnly && !row.expectedNames().isEmpty()) {
            // The table names the selector, not the owner; the owner is the mixin's own @Mixin target.
            String targetOwner = targetInternalName(node);
            java.util.Map<Integer, String> hostNames = hostParameterNames(targetOwner, row.newSelector());

            for (java.util.Map.Entry<Integer, Integer> e : row.slots().entrySet()) {
                String expected = row.expectedNames().get(e.getKey());

                if (expected == null) {
                    continue;
                }

                String actual = hostNames.get(e.getValue());

                if (!expected.equals(actual)) {
                    Trace.warn("mixin-retarget: " + internal + " old slot " + e.getKey() + " expects the new"
                            + " slot " + e.getValue() + " to be the host parameter '" + expected + "' but the"
                            + " host's LocalVariableTable calls it '" + actual + "'; row not applied");
                    return null;
                }
            }

            Trace.info("mixin-retarget: " + internal + " name guard passed - " + row.expectedNames()
                    + " match the host's own parameter names");
        }
        // Apply: annotation selector, descriptor, slot indices, strip @Local so Mixin treats them as args.
        // Rewrite whichever injector annotation named the old selector, wherever it lives.
        replaceAnnotationList(injector, "method", row.oldSelector(), row.newSelector());

        if (!selectorOnly) {
            handler.desc = row.newDescriptor;
        }
        if (handler.signature != null) {
            handler.signature = null; // the old generic signature describes the old parameter list
        }
        if (handler.parameters != null) {
            for (var p : handler.parameters) {
                p.name = null;
            }
        }

        if (!selectorOnly) {
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof VarInsnNode var) {
                    Integer mapped = row.slots().get(var.var);
                    if (mapped != null) {
                        var.var = mapped;
                    }
                }
            }
        }

        // The handlers are private; a repaired one must stay reachable only through Mixin, so nothing changes
        // about access. @Local annotations live on parameters and must go, or Mixin reads them as captures.
        stripLocalAnnotations(handler);

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String a, String b) {
                return commonSuperClass(a, b);
            }
        };
        node.accept(writer);
        byte[] bytes = writer.toByteArray();

        applied.add(row);
        String note = internal + " " + row.oldSelector() + " -> " + row.newSelector()
                + (selectorOnly ? " (selector only, handler untouched)" : " (slots "
                + row.slots() + ")") + "; " + row.reason();
        Trace.info("mixin-retarget: " + modId + " / " + internal + " rewritten: " + note
                + "; " + oldDescriptor.length() + " -> " + row.newDescriptor().length() + " desc chars, "
                + bytes.length + " bytes");
        return new Entry(internal + ".class", bytes, note);
    }

    private static boolean replaceAnnotationList(AnnotationNode annotation, String key, String from, String to) {
        if (annotation.values == null) {
            return false;
        }
        boolean changed = false;
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (!key.equals(annotation.values.get(i))) {
                continue;
            }
            Object value = annotation.values.get(i + 1);
            if (value instanceof String text && from.equals(text)) {
                annotation.values.set(i + 1, to);
                changed = true;
            } else if (value instanceof List<?> list) {
                @SuppressWarnings("unchecked")
                List<Object> mutable = (List<Object>) list;
                for (int j = 0; j < mutable.size(); j++) {
                    if (from.equals(mutable.get(j))) {
                        mutable.set(j, to);
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    /**
     * Rewrites the {@code target} of the injector's {@code @At} entries that the joint assignment
     * selected by a relaxed owner+name identity. The index is the position in the {@code at} list,
     * which is the order Mixin itself keeps.
     */
    private static boolean replaceAtTargets(AnnotationNode injector, Map<Integer, String> targets) {
        List<AnnotationNode> ats = MixinLayoutIndex.annotationList(
                MixinLayoutIndex.annotationValue(injector, "at"));
        boolean changed = false;
        for (Map.Entry<Integer, String> e : targets.entrySet()) {
            int i = e.getKey();
            if (i < 0 || i >= ats.size()) {
                continue;
            }
            AnnotationNode at = ats.get(i);
            if (at.values == null) {
                at.values = new ArrayList<>();
            }
            int found = -1;
            for (int k = 0; k + 1 < at.values.size(); k += 2) {
                if ("target".equals(at.values.get(k))) {
                    found = k;
                    break;
                }
            }
            if (found >= 0) {
                if (!e.getValue().equals(at.values.get(found + 1))) {
                    at.values.set(found + 1, e.getValue());
                    changed = true;
                }
            } else {
                at.values.add("target");
                at.values.add(e.getValue());
                changed = true;
            }
        }
        return changed;
    }

    private static List<String> annotationNames(AnnotationNode annotation, String key) {        List<String> out = new ArrayList<>();
        if (annotation.values == null) {
            return out;
        }
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (!key.equals(annotation.values.get(i))) {
                continue;
            }
            Object value = annotation.values.get(i + 1);
            if (value instanceof List<?> list) {
                for (Object element : list) {
                    out.add(String.valueOf(element));
                }
            } else if (value != null) {
                out.add(String.valueOf(value));
            }
        }
        return out;
    }

    private static void stripLocalAnnotations(MethodNode handler) {
        if (handler.visibleParameterAnnotations != null) {
            for (List<AnnotationNode> list : handler.visibleParameterAnnotations) {
                if (list != null) {
                    list.removeIf(a -> a.desc.equals("Lcom/llamalad7/mixinextras/sugar/Local;"));
                }
            }
        }
        if (handler.invisibleParameterAnnotations != null) {
            for (List<AnnotationNode> list : handler.invisibleParameterAnnotations) {
                if (list != null) {
                    list.removeIf(a -> a.desc.equals("Lcom/llamalad7/mixinextras/sugar/Local;"));
                }
            }
        }
    }

    private static List<String> paramTypes(String descriptor) {
        List<String> out = new ArrayList<>();
        Type[] args = Type.getArgumentTypes(descriptor);
        for (Type arg : args) {
            out.add(arg.getDescriptor());
        }
        return out;
    }

    private static int descriptorLength(String type) {
        return Type.getType(type).getSize();
    }

    /** Resolves a common supertype from the game's and the mod's own class files, not from the JVM. */
    static String commonSuperClass(String a, String b) {
        try {
            ClassLoader loader = GameClassLoader.get();
            Class<?> ca = Class.forName(a.replace('/', '.'), false, loader);
            Class<?> cb = Class.forName(b.replace('/', '.'), false, loader);
            if (ca.isAssignableFrom(cb)) {
                return Type.getInternalName(ca);
            }
            if (cb.isAssignableFrom(ca)) {
                return Type.getInternalName(cb);
            }
            if (ca.isInterface() || cb.isInterface()) {
                return "java/lang/Object";
            }
            do {
                ca = ca.getSuperclass();
            } while (ca != null && !ca.isAssignableFrom(cb));
            return ca == null ? "java/lang/Object" : Type.getInternalName(ca);
        } catch (Throwable t) {
            return "java/lang/Object";
        }
    }

    /** Lazily built loader over the game's classes, so frame computation can see supertypes. */
    private static final class GameClassLoader {
        private static ClassLoader loader;

        static synchronized ClassLoader get() {
            if (loader != null) {
                return loader;
            }
            List<URL> urls = new ArrayList<>();
            GameClassSources.Source source = GameClassSources.resolve();
            if (source != null && source.path() != null) {
                try {
                    urls.add(source.path().toUri().toURL());
                } catch (Throwable ignored) {
                    // The loader below still works for java.* types.
                }
            }
            loader = new URLClassLoader(urls.toArray(new URL[0]), MixinAnchorRetarget.class.getClassLoader());
            return loader;
        }
    }
}
