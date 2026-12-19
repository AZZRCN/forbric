package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Named disable of individual injector methods inside a mixin class, for hooks whose call edge moved and
 * whose repair is not a rewrite.
 *
 * <h2>The case this exists for</h2>
 * lithium's {@code HopperBlockEntityMixin} contains two {@code @Redirect}s with {@code require = 0} whose
 * targets no longer exist on this host:
 *
 * <pre>
 *   suckInItems   redirects INVOKE HopperBlockEntity.getSourceContainer(Level, BlockPos, Hopper)
 *   ejectItems    redirects INVOKE HopperBlockEntity.getAttachedContainer(Level, BlockPos, Direction)
 * </pre>
 *
 * 26.2 replaced both calls with {@code getSourceContainerOrHandler(...)} /
 * {@code getContainerOrHandlerAt(...)}, which return a {@code ContainerOrHandler} rather than a
 * {@code Container}. A {@code require = 0} redirect that cannot find its target is <b>silently skipped</b>:
 * the mod boots, and those two shortcuts do nothing.
 *
 * <h2>Why this is a disable and not a retarget</h2>
 * {@link MixinAnchorRetarget} can move a hook when the old and new sites take the same values, because then
 * the rewrite is a descriptor and a slot rename. Here the call's <b>return type changed</b>
 * ({@code Container} became {@code ContainerOrHandler}) and the handler reads the old type. Retargeting
 * would mean rewriting the handler's body and what it means - a behaviour change dressed as a repair.
 * Refusing the whole mixin class would also throw away the redirects in it that DO land
 * ({@code isFullContainer}, the {@code Direction.DOWN} constant, {@code tryMoveItems}).
 *
 * <p>So the honest action is the narrowest one: make <b>that one method</b> unable to match, keep the rest of
 * the class, and say in the log which hook is now absent and why. A silent inert hook and a named absent hook
 * produce the same runtime behaviour; only the second one is legible.
 *
 * <p><b>The annotation stays in the class.</b> The method is made unmatchable by rewriting its injector
 * selector to {@code forbric$disabled$injector} and setting {@code require = 0} (plus {@code expect = 0}
 * when present); every other element, including the nested {@code @At}, is left byte-for-byte as the mod
 * wrote it, and the original selector and reason are recorded in a {@code forbricDisabled} element. An
 * earlier revision deleted the annotation instead, which silently erased the mod's own declaration from
 * the overlay and made a dead hook look like a mod that never declared one.
 *
 * <h2>Table format</h2>
 * <pre>
 *   modId<TAB>config<TAB>mixinClass<TAB>handler<TAB>targetContains<TAB>reason
 * </pre>
 * {@code handler} is the Java method name carrying the injector; {@code targetContains} is a substring of
 * the injector's {@code target = ...} value (use {@code *} for "any target on this method"). A row that
 * matches nothing is reported INERT.
 *
 * <h2>Default</h2>
 * On, reading {@code /forbric/mixin-handicaps.tsv}; an empty table does nothing.
 * {@code -Dforbric.bootstrap.mixinHandicap=off} disables it, {@code =<path>} uses another table.
 */
final class MixinHookDisable {

    static final String PROP = "forbric.bootstrap.mixinHandicap";
    private static final String BUNDLED = "/forbric/mixin-handicaps.tsv";

    /** {@code @Group} is {@code RetentionPolicy.CLASS}, so ASM reads it from the invisible list. */
    private static final String GROUP = "Lorg/spongepowered/asm/mixin/injection/Group;";

    /**
     * Derive the disable decisions instead of reading them from the table.
     *
     * <p>On by default. The generic index and generic analysis decide which injectors can never inject;
     * the bundled table is intentionally empty. Decisions are derived from host bytecode, not mod ids:
     * either the selected member is absent outright, or its {@code @At} instruction occurs in exactly
     * one other method of the same host class (a moved call edge).
     */
    private static final boolean DERIVE = !"false".equalsIgnoreCase(
            System.getProperty("forbric.mixin.derive", "true"));

    /**
     * Injectors this layer has removed, keyed {@code modId|mixinClass|injector}.
     *
     * <p>The preflight runs later and reads the index built from the ORIGINAL jar, so without this it reports a
     * removed injector as FATAL and aborts the launch - measured 2026-10-25, right after the derivation started
     * working: the overlay was written and the preflight still threw. Recording what was removed is the link
     * between "we already dealt with it" and "do not fail on it".
     */
    private static final java.util.Set<String> DISABLED_KEYS = java.util.concurrent.ConcurrentHashMap
            .newKeySet();

    /**
     * Shared channel to the preflight, because the two do NOT share a class loader.
     *
     * <p>Measured 2026-10-25: the preflight kept reporting removed injectors as FATAL after a static set was added
     * here, which means the processor sees a different copy of this class than the one that wrote it. A file under
     * the game directory is loader-agnostic and is read once, lazily, on the other side.
     */
    static final String MIXIN_DISABLED_FILE = "mixin-disabled.txt";

    /** Whether this layer has already removed that injector from the overlay. */
    public static boolean isDisabled(String modId, String mixinClass, String injector) {
        return DISABLED_KEYS.contains(key(modId, mixinClass, injector));
    }

    private static String key(String modId, String mixinClass, String injector) {
        return modId + "|" + mixinClass + "|" + injector;
    }

    /**
     * The census class and the one fact that decides it, keyed {@code modId|mixinClass|injector}.
     *
     * <p>Before this existed every ledger line was only {@code mod|class|handler}; a reader could not
     * tell feature loss from a host limitation without re-deriving the bytecode. The class is written
     * into the same line so the ledger is self-describing:
     *
     * <pre>mod|class|handler|PROVABLY-DEAD|the instruction this injector selects does not exist ...</pre>
     *
     * <p>The first three fields are unchanged, so every existing reader keeps working (they parse the
     * prefix; see {@code MixinLayoutPreflight.isHandledElsewhere}).
     */
    private static final Map<String, String[]> CENSUS = new java.util.concurrent.ConcurrentHashMap<>();

    private static void census(String modId, String mixinClass, String injector, String classification, String fact) {
        CENSUS.put(key(modId, mixinClass, injector),
                new String[] {classification, fact == null ? "" : fact.replaceAll("\\s+", " ").trim()});
    }

    /**
     * Map the repair pass's refusal sentence to the census vocabulary. The sentence is the deciding
     * fact; the class says whether the cause is a structural absence ({@code PROVABLY-DEAD}), a host
     * shape that could not be matched to this handler ({@code HOST-SHAPE-UNREPAIRED}), or a question
     * the static layer cannot answer ({@code UNDECIDABLE}).
     */
    private static String classifyRefusal(String reason) {
        String r = reason == null ? "" : reason;
        if (r.contains("does not fit")) {
            return "HOST-SHAPE-UNREPAIRED";
        }
        if (r.contains("would not satisfy every @At")) {
            return "HOST-SHAPE-UNREPAIRED";
        }
        if (r.contains("rename target would be a guess")) {
            return "HOST-SHAPE-UNREPAIRED";
        }
        if (r.contains("no member of that class contains this injector's @At")) {
            // The @At was not found in any non-synthetic member of the class. That is not proof of
            // death: it may live in a lambda body, or the member may have been renamed. UNDECIDABLE
            // is the honest label; the per-injector audit can still name the holder when one exists.
            return "UNDECIDABLE";
        }
        if (r.contains("its @At is positional")) {
            return "UNDECIDABLE";
        }
        if (r.contains("invoked by") || r.contains("hook is LIVE")) {
            // A live hook must not be disabled. If one is here, the ledger is reporting a bug.
            return "PROVABLY-REPAIRABLE";
        }
        if (r.contains("whole-jar index is unavailable") || r.contains("same string is also an @At target")
                || r.contains("could not be shadowed") || r.contains("only pins @WrapOperation")) {
            return "UNDECIDABLE";
        }
        if (r.contains("does not satisfy this injector's @At")) {
            return "HOST-SHAPE-UNREPAIRED";
        }
        return "UNDECIDABLE";
    }

    /** Same mapping for the analysis' own explanation, used when no repair refusal was recorded. */
    private static String classifyDetail(String explanation) {
        String e = explanation == null ? "" : explanation;
        if (e.contains("does not exist, or is not inside the @Slice window")) {
            return "PROVABLY-DEAD";
        }
        if (e.contains("Repairable by pinning") || e.contains("mechanical repair")) {
            return "PROVABLY-REPAIRABLE";
        }
        return "UNDECIDABLE";
    }

    /** A census class plus the one fact that decides it, for one disable row. */
    private record Census(String classification, String fact) {}

    /**
     * The {@code zero matches, no unique relocation} branch used to be labelled only with that sentence.
     * The deciding fact is whether the {@code @At}'s own member still exists on the host: if it does,
     * the call site moved (a host shape); if it does not, the member is gone.
     */
    private static Census classifyNoRelocation(GameClassSources.Source game,
            MixinLayoutIndex.Candidate candidate) {
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            String kind = at == null ? null : at.kind();
            String target = at == null ? null : at.target();
            if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
                continue;
            }
            boolean method;
            if ("INVOKE".equals(kind)) {
                method = true;
            } else if ("FIELD".equals(kind)) {
                method = false;
            } else {
                continue;
            }
            int semi = target.indexOf(';');
            String owner = target.substring(1, semi);
            String rest = target.substring(semi + 1);
            String name;
            String desc;
            if (method) {
                int open = rest.indexOf('(');
                if (open < 0) {
                    continue;
                }
                name = rest.substring(0, open);
                desc = rest.substring(open);
            } else {
                int colon = rest.indexOf(':');
                name = colon < 0 ? rest : rest.substring(0, colon);
                desc = colon < 0 ? "" : rest.substring(colon + 1);
            }
            Boolean exists = memberExists(game, owner, name, desc, method);
            if (Boolean.TRUE.equals(exists)) {
                return new Census("HOST-SHAPE-UNREPAIRED", "the @At member " + target
                        + " still exists on the host, but the member this injector selects does not call it");
            }
            if (Boolean.FALSE.equals(exists)) {
                return new Census("PROVABLY-DEAD", "the @At member " + target
                        + " does not exist anywhere on the host, and the selected member never calls it");
            }
        }
        return new Census("UNDECIDABLE", "no targeted @At could be resolved to a host member");
    }

    /**
     * Whether any non-synthetic member of the target class contains every targeted {@code @At}. A hook
     * that has such a holder is a host-shape candidate (the edge moved but is reachable); one that has
     * none, with a selector that binds no host member either, is a mod-versus-host version mismatch.
     * This is stricter than {@link #singleHostMethodContaining}: it asks "does any holder exist", not
     * "is the holder unique".
     */
    private static boolean anyNonSyntheticHolder(ClassNode host, MixinLayoutIndex.Candidate candidate) {
        if (host == null || candidate.ats().isEmpty()) {
            return false;
        }
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null
                    || !("INVOKE".equals(at.kind()) || "FIELD".equals(at.kind()))) {
                return false;
            }
        }
        for (MethodNode m : host.methods) {
            if ((m.access & org.objectweb.asm.Opcodes.ACC_SYNTHETIC) != 0 || m.name.startsWith("<")
                    || (m.access & (org.objectweb.asm.Opcodes.ACC_ABSTRACT
                            | org.objectweb.asm.Opcodes.ACC_NATIVE)) != 0) {
                continue;
            }
            boolean all = true;
            for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
                if (!containsInstruction(m, at)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    /** Exact owner+name+descriptor instruction containment for one member. */
    private static boolean containsInstruction(MethodNode member, MixinLayoutIndex.AtSpec at) {
        String target = at.target();
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return false;
        }
        int semi = target.indexOf(';');
        String owner = target.substring(1, semi);
        String rest = target.substring(semi + 1);
        boolean method = "INVOKE".equals(at.kind());
        String name;
        String desc;
        if (method) {
            int open = rest.indexOf('(');
            if (open < 0) {
                return false;
            }
            name = rest.substring(0, open);
            desc = rest.substring(open);
        } else {
            int colon = rest.indexOf(':');
            name = colon < 0 ? rest : rest.substring(0, colon);
            desc = colon < 0 ? "" : rest.substring(colon + 1);
        }
        for (var insn : member.instructions) {
            if (method && insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) {
                return true;
            }
            if (!method && insn instanceof org.objectweb.asm.tree.FieldInsnNode field
                    && field.owner.equals(owner) && field.name.equals(name)
                    && (desc.isEmpty() || field.desc.equals(desc))) {
                return true;
            }
        }
        return false;
    }

    /** Appends one key per disabled injector so the preflight (other class loader) can see it. */
    private static void publish(String key) {
        String[] census = CENSUS.get(key);
        String classification = census == null ? "UNCLASSIFIED" : census[0];
        String fact = census == null ? "no census fact was recorded for this row" : census[1];
        String line = key + "|" + classification + "|" + fact;
        try {
            java.nio.file.Path dir = GameDirectory.resolve();

            if (dir == null) {
                return;
            }

            java.nio.file.Path file = dir.resolve(".forbric").resolve(MIXIN_DISABLED_FILE);
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, line + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-handicap: could not publish disabled key " + key + " (" + t + ")");
        }
    }
    private static final String OFF = "off";

    /**
     * Why a computed pin did not reach the overlay. The repair pass records the pin before the config
     * is verified and shadowed, so this pass may not treat the decision alone as "Mixin will read it".
     */
    private static final String UNSHADOWED =
            "the selector pin was computed but its config could not be shadowed with a refmap, so Mixin"
                    + " still reads the bare-name selector";

    record Entry(String className, byte[] bytes, String note) {}

    private record Row(String modId, String config, String mixinClass, String handler, String target,
            String reason) {}

    private static List<Row> table;
    private static String tablePath;

    private MixinHookDisable() {}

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
                try (InputStream in = MixinHookDisable.class.getResourceAsStream(BUNDLED)) {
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
            throw new IllegalStateException("mixin-handicap: cannot read the table (" + configured + ")", e);
        }

        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.trim().startsWith("#")) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length < 6) {
                throw new IllegalStateException("mixin-handicap: " + origin + ":" + (i + 1) + " has "
                        + p.length + " field(s), expected 6 (modId, config, mixinClass, handler,"
                        + " targetContains, reason)");
            }
            rows.add(new Row(p[0].trim(), p[1].trim(), p[2].trim(), p[3].trim(), p[4].trim(), p[5].trim()));
        }
        table = List.copyOf(rows);
        tablePath = configured;
        Trace.info("mixin-handicap: table " + origin + " has " + table.size() + " row(s)");
        return table;
    }

    static List<Entry> build(JarContents jar, String modId, List<String> configNames, String source,
            boolean clientSide, java.nio.file.Path overlayRoot) {
        List<Entry> out = new ArrayList<>();
        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return out;
        }

        List<Row> rows;
        try {
            rows = table();
        } catch (Throwable t) {
            Trace.error("mixin-handicap: " + t.getMessage() + "; nothing is disabled");
            return out;
        }

        List<Row> mine = new ArrayList<>();
        for (Row row : rows) {
            if (row.modId().equals("*") || row.modId().equals(modId)) {
                mine.add(row);
            }
        }
        if (DERIVE) {
            // NOTE 2026-11-22: making this observe-only was tried and REVERTED. Not applying the derived rows did stop
            // malilib's i18n hook from being silently dropped, but the client then shut down silently during mod
            // loading ("Closing FML Loader" with no crash report), which is strictly worse to diagnose than the loud
            // failure the derived rows prevent. The real defect to fix is the false POSITIVE in the derivation (it
            // reported "zero matches on net.minecraft.locale.Language" for an injector that demonstrably works on
            // Fabric), not the decision to apply its result.
            mine.addAll(derivedRows(jar, modId, configNames, source, clientSide, mine));
        }

        if (mine.isEmpty()) {
            return out;
        }

        // One entry per mixin class, because several rows can target the same class.
        Map<String, List<Row>> byClass = new java.util.LinkedHashMap<>();
        for (Row row : mine) {
            byClass.computeIfAbsent(row.mixinClass(), k -> new ArrayList<>()).add(row);
        }

        Set<Row> applied = new LinkedHashSet<>();
        for (var group : byClass.entrySet()) {
            try {
                Entry entry = buildOne(jar, modId, group.getKey(), group.getValue(), applied, overlayRoot);
                if (entry != null) {
                    out.add(entry);
                }
            } catch (Throwable t) {
                Trace.error("mixin-handicap: " + group.getKey() + " of " + modId + " left untouched (" + t + ")");
            }
        }

        for (Row row : mine) {
            if (!applied.contains(row)) {
                Trace.warn("mixin-handicap: INERT row - " + row.mixinClass() + "#" + row.handler() + " of "
                        + row.modId() + " matched nothing (no such method, no injector whose target contains '"
                        + row.target() + "')");
            }
        }
        return out;
    }

    /**
     * Rows derived from the generic analysis instead of the table.
     *
     * <p>Indexes the jar first: measured 2026-10-25, the index was still EMPTY when this ran for the first mod of
     * a launch (0 target classes, 0 bindings, while later jars showed 140 and 417), so the derivation saw nothing.
     * {@code MixinLayoutIndex.index} is idempotent, so asking again costs a set lookup when the work is done.
     *
     * <p>Two facts are derived, both from the generic analysis and both named after the artifact rather than
     * hard-coded:
     *
     * <ul>
     *   <li>an injector whose every {@code @At} resolves to zero matches ({@code NO_TARGET}) can never fire;</li>
     *   <li>that includes {@code require = 0} injectors, which Mixin does not fail on - the table used to carry
     *       exactly those (lithium's hopper hooks) and they are SILENT without this pass. Measured: with the
     *       table emptied and this pass off, lithium still launches, so those rows were never gating a launch;
     *       they were turning silence into a report.</li>
     * </ul>
     *
     * <p>UNSUPPORTED shapes (MixinExtras {@code constant = @Constant(...)} selectors, bare-name
     * ambiguity) are skipped rather than guessed at. A <b>core</b> {@code @ModifyConstant} is not one
     * of those: {@link MixinLayoutAnalysis} resolves its constant injection point against the host
     * method, so a constant the host removed becomes a decided {@code NO_TARGET} and is disabled here.
     */
    private static List<Row> derivedRows(JarContents jar, String modId, List<String> configNames, String source,
            boolean clientSide, List<Row> existing) {
        List<Row> out = new ArrayList<>();
        GameClassSources.Source game;

        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            Trace.warn("mixin-handicap: derivation skipped (" + t + ")");
            return out;
        }

        if (game == null) {
            Trace.warn("mixin-handicap: derivation skipped (the game's class files could not be located)");
            return out;
        }

        if (configNames == null || configNames.isEmpty()) {
            return out;
        }

        try {
            MixinLayoutIndex.index(jar, source == null ? "derivation" : source, modId, configNames, clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-handicap: derivation could not index " + modId + " (" + t + ")");
            return out;
        }

        int examined = 0;
        int dead = 0;

        for (String targetName : MixinLayoutIndex.targetClassNames()) {
            List<MixinLayoutIndex.Candidate> candidates = MixinLayoutIndex.candidates(targetName);

            if (candidates.isEmpty()) {
                continue;
            }

            ClassNode host = null;

            for (MixinLayoutIndex.Candidate candidate : candidates) {
                if (!candidate.modId().equals(modId) || candidate.constantSelector()) {
                    continue;
                }

                if (!configNames.contains(candidate.configEntry())) {
                    continue;
                }
                // A wildcard selector ("*") asks Mixin to apply the injector to every method. The
                // static index cannot prove that set is empty, and treating "*" as a literal method
                // name produced a false NO_TARGET that disabled real hooks (measured on Fabric Item
                // API's EnchantmentBuilderMixin#markModified, breaking EnchantmentEvents mutation).
                boolean wildcardSelector = candidate.selectors().stream()
                        .anyMatch(selector -> selector != null && selector.contains("*"));
                if (wildcardSelector) {
                    continue;
                }

                if (alreadyDisabled(existing, candidate.mixinClass(), candidate.injectorName())) {
                    continue;
                }
                if (isRetargetedByFile(modId, candidate.mixinClass(), candidate.injectorName())) {
                    continue;
                }

                if (host == null) {
                    try {
                        host = GameClassNodes.read(game, targetName.replace('/', '.'));
                    } catch (Throwable t) {
                        host = null;
                    }

                    if (host == null) {
                        break;
                    }
                }

                examined++;

                MixinLayoutAnalysis.Detail detail;

                try {
                    detail = MixinLayoutAnalysis.analyse(host, candidate);
                } catch (Throwable t) {
                    continue;
                }

                if (detail == null) {
                    continue;
                }
                MixinLayoutAnalysis.Result result = detail.result();
                boolean fatalResult = result == MixinLayoutAnalysis.Result.NO_TARGET
                        || result == MixinLayoutAnalysis.Result.NEGATIVE_SLICE
                        || result == MixinLayoutAnalysis.Result.OVERLOAD_NOT_DECIDABLE
                        || result == MixinLayoutAnalysis.Result.HANDLER_MISMATCH
                        || result == MixinLayoutAnalysis.Result.DEAD_OVERLOAD_SELECTED;
                boolean allSelectorsAbsent = !candidate.selectors().isEmpty();
                for (String selector : candidate.selectors()) {
                    if (!MixinLayoutAnalysis.selectors(host, selector).isEmpty()) {
                        allSelectorsAbsent = false;
                        break;
                    }
                }
                if (!fatalResult && !allSelectorsAbsent) {
                    continue;
                }
                // ONE DECISION PER HOOK. MixinSelectorRepair owns the selector decision, and its
                // refusals are decisions too: a handler whose descriptor cannot accept the called
                // member, an @At the pin would not satisfy, or a picked member that is in fact invoked
                // nowhere proven dead. Before this was consulted, this pass re-derived the same hook
                // from the un-repaired annotation and disabled it, while the repair pass either pinned
                // it or refused it -- two disagreeing stories about one hook in the same log.
                boolean repairedSelector = false;
                boolean hookLive = false;
                List<String> repairRefusals = new ArrayList<>();
                for (String selector : candidate.selectors()) {
                    MixinSelectorRepair.Decision decision =
                            MixinSelectorRepair.decision(candidate.configEntry(), candidate.mixinClass(), selector);
                    if (decision == null) {
                        continue;
                    }
                    if (decision.repaired()) {
                        // "repaired" only counts when the shadowed config + refmap were actually
                        // written: buildOne can refuse after computing a pin (an unreadable declared
                        // refmap, a failed verify). Then Mixin still reads the bare-name selector and
                        // this pass must keep its old, safe behaviour.
                        if (MixinSelectorRepair.isRepaired(candidate.configEntry(), candidate.mixinClass(),
                                selector)) {
                            repairedSelector = true;
                            break;
                        }
                        if (!repairRefusals.contains(UNSHADOWED)) {
                            repairRefusals.add(UNSHADOWED);
                        }
                        continue;
                    }
                    if (decision.hookLive()) {
                        hookLive = true;
                        break;
                    }
                    if (decision.reason() != null && !repairRefusals.contains(decision.reason())) {
                        repairRefusals.add(decision.reason());
                    }
                }
                if (repairedSelector) {
                    Trace.info("mixin-handicap: NOT DERIVED " + candidate.mixinClass() + "#"
                            + candidate.injectorName() + " of " + modId + " -- the selector was REPAIRED"
                            + " by pinning before Mixin read the config; the hook is not disabled");
                    continue;
                }
                if (hookLive) {
                    Trace.info("mixin-handicap: NOT DERIVED " + candidate.mixinClass() + "#"
                            + candidate.injectorName() + " of " + modId + " -- the member Mixin picks is"
                            + " invoked, so the hook is LIVE, not dead; it is left enabled and is neither"
                            + " pinned nor disabled");
                    continue;
                }
                String repairRefusal = repairRefusals.isEmpty() ? null : String.join("; ", repairRefusals);

                // Two structural facts are safe to derive from:
                //  1. every selected member is absent outright; or
                //  2. its @At instruction is absent from the selected method but occurs in exactly one
                //     other method of the same host class, i.e. the call edge moved rather than
                //     disappeared. This is the generic form of "anchor moved", and it is why the
                //     bundled lithium/c2me rows are no longer needed.
                boolean membersAbsent = allSelectorsAbsent || targetMembersAbsent(game, candidate);
                String movedTo = membersAbsent ? null : singleHostMethodContaining(host, candidate);
                // Even when the SELECTOR is gone outright, the injector's @At can still be sitting in
                // exactly one member of the class. That is the host-shape fact the census needs, and it
                // is independent of whether a pin was refused: SkyBlock Enhanced's skyblock-api
                // HudMixin uses one selector for four handlers whose call edges moved into four
                // different methods, so "the selector does not resolve" is not the deciding fact.
                String atHolder = movedTo != null ? movedTo : singleHostMethodContaining(host, candidate);
                boolean required = candidate.effectiveRequire() > 0;
                if (!membersAbsent && movedTo == null && !required) {
                    Trace.info("mixin-handicap: NOT derived " + candidate.mixinClass() + "#"
                            + candidate.injectorName() + " of " + modId
                            + " -- its members exist and the @At call edge is not uniquely relocated;"
                            + " require=0 so silence is not a launch failure");
                    continue;
                }
                dead++;

                String needle = candidate.ats().isEmpty() || candidate.ats().get(0).target() == null
                        ? "*"
                        : candidate.ats().get(0).target();
                String why;
                String classification;
                boolean selectorFormUnbindable = false;
                for (String selector : candidate.selectors()) {
                    String value = selector == null ? "" : selector.trim();
                    if (value.startsWith("@MixinSquared:") || value.startsWith("/")
                            || value.indexOf('*') >= 0) {
                        selectorFormUnbindable = true;
                    }
                }
                // MOD-VERSION-DRIFT: the selector names a member that exists in neither the vanilla nor
                // the patched jar, and no non-synthetic member contains the @At. Unlike a host-shape
                // problem (the edge moved somewhere reachable), host-side work cannot place this hook:
                // there is no member to pin to and no instruction to relocate to. A MixinSquared sentinel
                // or a regex selector is the same class of unhelpable selector form. The offline census
                // confirms the same names are absent from the vanilla jar (HOST-SHAPE-COMPLETION §7).
                boolean drift = selectorFormUnbindable
                        || (allSelectorsAbsent && atHolder == null
                                && !anyNonSyntheticHolder(host, candidate));
                if (detail.result() == MixinLayoutAnalysis.Result.HANDLER_MISMATCH) {
                    // The handler's declared parameters cannot be the ones Mixin builds for this
                    // target; Mixin's validateParams throws on the first unequal type. This is a
                    // decided fact about the annotation and the host descriptor, not a missing
                    // anchor, and no retarget or selector pin can change a type, so the only
                    // honest action is a loud disable. Checked BEFORE the anchor branches: an @At
                    // that also moved is a second fact, not the reason this hook cannot work.
                    why = "derived (require=" + candidate.effectiveRequire() + "): "
                            + detail.explanation();
                    if (repairRefusal != null) {
                        why += "; the selector repair was also refused: " + repairRefusal;
                    }
                    classification = "HANDLER-SHAPE-UNREPAIRED";
                } else if (drift) {
                    Census census = classifyNoRelocation(game, candidate);
                    why = "derived (require=" + candidate.effectiveRequire() + "): MOD-VERSION-DRIFT: the"
                            + " selector(s) " + String.join(", ", candidate.selectors()) + " bind no member"
                            + " of the patched host, and "
                            + (selectorFormUnbindable
                                    ? "the selector form (MixinSquared sentinel / regex / wildcard) is not"
                                            + " a member name any host-side repair can bind"
                                    : "no non-synthetic member contains the @At")
                            + "; " + census.fact() + "; this is a mod-versus-host version mismatch, not a"
                            + " NeoForge-versus-vanilla shape divergence, so no host-side placement can"
                            + " recover it";
                    classification = "MOD-VERSION-DRIFT";
                } else if (atHolder != null) {
                    why = "derived (require=" + candidate.effectiveRequire() + "): the member this injector"
                            + " selects " + (membersAbsent ? "does not exist on the host"
                                    : "does not contain the @At") + "; the @At call edge is in "
                            + atHolder + (repairRefusal == null ? ""
                                    : "; the pin was refused: " + repairRefusal)
                            + "; disabled by name rather than guessing a retarget";
                    classification = "HOST-SHAPE-UNREPAIRED";
                } else if (detail.result() == MixinLayoutAnalysis.Result.NO_TARGET
                        && candidate.constant() != null) {
                    // A core @ModifyConstant has no @At: its injection point is a constant value, and
                    // MixinLayoutAnalysis answered it with BeforeConstant's own filter. Zero matches is
                    // a decided NO_TARGET, not an unresolved anchor. The constant has no member
                    // identity to relocate to (the same value can legitimately occur in many members),
                    // so a retarget would be a guess and the one honest action is a loud disable.
                    why = "derived (require=" + candidate.effectiveRequire() + "): "
                            + detail.explanation() + "; disabled by name to keep the launch alive instead"
                            + " of an unactionable InjectionError";
                    classification = "HOST-SHAPE-UNREPAIRED";
                } else if (repairRefusal != null) {
                    // The selector repair was asked first and refused for a structural reason. That
                    // refusal is the single decision for this hook: it stays disabled, and the reason
                    // the log carries is the reason no pin was possible, not the analysis' optimistic
                    // "Repairable by pinning" sentence.
                    why = "derived (require=" + candidate.effectiveRequire() + "): no selector repair: "
                            + repairRefusal + "; the hook is disabled by name rather than left as an"
                            + " unactionable InjectionError";
                    classification = classifyRefusal(repairRefusal);
                } else if (membersAbsent && detail.explanation().isEmpty()) {
                    // UNSUPPORTED: the static layer could not even bind the selector or its
                    // annotation form (MixinSquared sentinel, regex selector, descriptor-only form).
                    // Zero matches is therefore not a proof of death, and the ledger must say so.
                    why = "derived (require=" + candidate.effectiveRequire() + "): zero matches on "
                            + targetName + ", but the selector/annotation form could not be bound by the"
                            + " static preflight (UNSUPPORTED), so zero matches is not a proof of death";
                    classification = "UNDECIDABLE";
                } else if (membersAbsent) {
                    why = "derived (require=" + candidate.effectiveRequire() + "): " + detail.explanation();
                    classification = classifyDetail(detail.explanation());
                } else if (detail.result() == MixinLayoutAnalysis.Result.NO_TARGET && detail.overloadPick()) {
                    // The @At is not missing from the class at all; it is missing from the ONE member
                    // Mixin's Quantifier.DEFAULT injects into. Calling that "the anchor moved" would
                    // name a different fact than the measured one, so the analysis' own explanation
                    // travels into the row.
                    why = "derived (require=" + candidate.effectiveRequire() + "): " + detail.explanation()
                            + "; disabled by name to keep the launch alive instead of an InjectionError";
                    classification = "HOST-SHAPE-UNREPAIRED";
                } else if (movedTo != null) {
                    why = "derived (require=" + candidate.effectiveRequire() + "): anchor call edge moved to "
                            + movedTo + "; disabled by name rather than guessing a retarget";
                    classification = "HOST-SHAPE-UNREPAIRED";
                } else {
                    Census census = classifyNoRelocation(game, candidate);
                    why = "derived (require=" + candidate.effectiveRequire() + "): required injector resolves"
                            + " zero matches and no unique structural relocation exists; " + census.fact()
                            + "; disabled by name to keep the launch alive instead of an unactionable"
                            + " InjectionError";
                    classification = census.classification();
                }

                out.add(new Row(modId, candidate.configEntry(), candidate.mixinClass(), candidate.injectorName(),
                        needle, why));
                census(modId, candidate.mixinClass(), candidate.injectorName(), classification, why);

                Trace.info("mixin-handicap: DERIVED " + candidate.mixinClass() + "#" + candidate.injectorName()
                        + " of " + modId + " require=" + candidate.effectiveRequire() + " -- zero matches on "
                        + targetName + " (" + why + ")");
            }
        }

        Trace.info("mixin-handicap: derivation examined " + examined + " candidate(s) of " + modId + ", " + dead
                + " dead");
        return out;
    }

    /**
     * If an injector's {@code @At} instruction occurs in exactly one host method and that method is
     * not one of the injector's own selectors, returns {@code name+desc} of that method. This is a
     * structural relocation fact, not a mod-specific lookup: owner/name/descriptor are read from
     * the annotation and from the host bytecode. Any ambiguity returns null.
     */
    static String singleHostMethodContaining(ClassNode host, MixinLayoutIndex.Candidate candidate) {
        if (candidate.ats().isEmpty() || host == null) {
            return null;
        }
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            String kind = at.kind();
            String target = at.target();
            if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
                return null;
            }
            int semi = target.indexOf(';');
            String owner = target.substring(1, semi);
            String rest = target.substring(semi + 1);
            String name;
            String desc;
            boolean method;
            if ("INVOKE".equals(kind)) {
                int open = rest.indexOf('(');
                if (open < 0) return null;
                name = rest.substring(0, open);
                desc = rest.substring(open);
                method = true;
            } else if ("FIELD".equals(kind)) {
                int colon = rest.indexOf(':');
                name = colon < 0 ? rest : rest.substring(0, colon);
                desc = colon < 0 ? "" : rest.substring(colon + 1);
                method = false;
            } else {
                return null;
            }

            String found = null;
            for (var m : host.methods) {
                boolean contains = false;
                for (var insn : m.instructions) {
                    if (method && insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && call.owner.equals(owner) && call.name.equals(name)
                            && call.desc.equals(desc)) {
                        contains = true;
                        break;
                    }
                    if (!method && insn instanceof org.objectweb.asm.tree.FieldInsnNode field
                            && field.owner.equals(owner) && field.name.equals(name)
                            && (desc.isEmpty() || field.desc.equals(desc))) {
                        contains = true;
                        break;
                    }
                }
                if (!contains) continue;
                String selector = m.name + m.desc;
                boolean selected = candidate.selectors().stream().anyMatch(selector::equals);
                if (selected) return null; // the edge is still in the selected method; positional only
                if (found != null && !found.equals(selector)) return null; // ambiguous relocation
                found = selector;
            }
            if (found == null) return null;
            return found;
        }
        return null;
    }

    /**
     * Whether every member an injector selects is missing from the host class outright.
     *
     * <p>Narrowed on purpose after the 2026-10-25 over-derivation: "the instruction is not at that position" is
     * true for many hooks that NeoForge's own patches keep alive, so using it as the rule disabled 28 injectors and
     * broke the launch. A member that does not exist at all - name and descriptor, searched through the superclass
     * chain - is a structural fact that patching does not create, so it is safe to act on.
     *
     * <p>Returns false whenever the question cannot be answered (no @At, a non-INVOKE/FIELD kind, an owner class
     * that cannot be read): the pass must never disable something on a guess.
     */
    private static boolean targetMembersAbsent(GameClassSources.Source game, MixinLayoutIndex.Candidate candidate) {
        if (candidate.ats().isEmpty()) {
            return false;
        }

        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            String kind = at.kind();
            String target = at.target();

            if (!"INVOKE".equals(kind) && !"FIELD".equals(kind)) {
                return false;
            }

            if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
                return false;
            }

            int semi = target.indexOf(';');
            String owner = target.substring(1, semi);
            String rest = target.substring(semi + 1);

            if ("FIELD".equals(kind)) {
                String name = rest;
                String desc = "";

                if (rest.contains(":")) {
                    name = rest.substring(0, rest.indexOf(':'));
                    desc = rest.substring(rest.indexOf(':') + 1);
                }

                Boolean found = memberExists(game, owner, name, desc, false);

                if (found == null) {
                    return false;
                }

                if (found) {
                    return false;
                }
            } else {
                int open = rest.indexOf('(');

                if (open < 0) {
                    return false;
                }

                String name = rest.substring(0, open);
                String desc = rest.substring(open);
                Boolean found = memberExists(game, owner, name, desc, true);

                if (found == null) {
                    return false;
                }

                if (found) {
                    return false;
                }
            }
        }

        return true;
    }

    /** Tri-state: TRUE found, FALSE absent, NULL undecidable. Walks the superclass chain before answering ABSENT. */
    private static Boolean memberExists(GameClassSources.Source game, String owner, String name, String desc,
            boolean method) {
        String current = owner;

        for (int depth = 0; depth < 12 && current != null && !current.isEmpty(); depth++) {
            ClassNode node;

            try {
                node = GameClassNodes.read(game, current.replace('/', '.'));
            } catch (Throwable t) {
                return null;
            }

            if (node == null) {
                // The game source tree cannot answer for a launcher-owned class. If the class is
                // also absent from the runtime classpath, the member is genuinely absent and a
                // group such as owo's clientFreezeHooks can never satisfy its min=1. If it is
                // loadable, stay undecided: mod classes are not in the game source tree.
                try {
                    Class.forName(current.replace('/', '.'), false,
                            Thread.currentThread().getContextClassLoader());
                } catch (Throwable t) {
                    return Boolean.FALSE;
                }
                return null;
            }

            if (method) {
                for (var m : node.methods) {
                    if (m.name.equals(name) && (desc.isEmpty() || m.desc.equals(desc))) {
                        return Boolean.TRUE;
                    }
                }
            } else {
                for (var fl : node.fields) {
                    if (fl.name.equals(name) && (desc.isEmpty() || fl.desc.equals(desc))) {
                        return Boolean.TRUE;
                    }
                }
            }

            current = node.superName;
        }

        return Boolean.FALSE;
    }
    /**
     * Whether the current launch's retarget pass published this exact injector. The key is read
     * from the loader-agnostic file because MixinHookDisable and the retarget pass may not share a
     * class loader; a stale entry from a prior launch must not suppress this launch's retarget,
     * so the retarget pass itself never consults this file.
     */
    private static boolean isRetargetedByFile(String modId, String mixinClass, String injector) {
        try {
            java.nio.file.Path dir = GameDirectory.resolve();
            if (dir == null) return false;
            java.nio.file.Path file = dir.resolve(".forbric").resolve(MixinRelocatedCallEdge.MIXIN_RETARGETED_FILE);
            if (!java.nio.file.Files.isRegularFile(file)) return false;
            String key = modId + "|" + mixinClass + "|" + injector;
            for (String line : java.nio.file.Files.readAllLines(file, java.nio.charset.StandardCharsets.UTF_8)) {
                if (line.trim().equals(key)) return true;
            }
        } catch (Throwable t) {
            Trace.warn("mixin-handicap: could not read retargeted keys (" + t + ")");
        }
        return false;
    }

    /** True when the table already disables this injector, so a derived row would duplicate it. */
    private static boolean alreadyDisabled(List<Row> rows, String mixinClass, String injector) {
        for (Row row : rows) {
            if (row.mixinClass().equals(mixinClass) && row.handler().equals(injector)) {
                return true;
            }
        }

        return false;
    }
    private static Entry buildOne(JarContents jar, String modId, String mixinClass, List<Row> rows,
            Set<Row> applied, java.nio.file.Path overlayRoot) throws IOException {
        String configName = rows.get(0).config();
        String prefix = "";
        // Mixin's InjectorGroupInfo.Map.parseGroup uses this when @Group.name is absent or empty:
        // the config's injector.defaultGroup, else the literal "default" (MixinConfig bytecode).
        String defaultGroup = "default";
        byte[] configBytes = configName.equals("*") ? null : jar.readFile(configName);
        if (configBytes != null) {
            Object parsed = Json.parse(new String(configBytes, StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> obj = (Map<String, Object>) map;
                String pkg = Json.optString(obj, "package");
                if (pkg != null && !pkg.isBlank()) {
                    prefix = pkg.replace('.', '/') + "/";
                }
                Object injector = obj.get("injector");
                if (injector instanceof Map<?, ?> injectorOptions) {
                    Object configured = injectorOptions.get("defaultGroup");
                    if (configured instanceof String text && !text.isBlank()) {
                        defaultGroup = text;
                    }
                }
            }
        }

        String internal = prefix + mixinClass.replace('.', '/');
        byte[] original = null;
        // The generic relocated-call-edge pass may already have written a shadowing copy into the
        // same overlay. Read that copy first so applying a named disable to another handler does
        // not discard the retarget edits made earlier in this overlay build.
        if (overlayRoot != null) {
            java.nio.file.Path shadow = overlayRoot.resolve(internal + ".class");
            if (Files.isRegularFile(shadow)) {
                original = Files.readAllBytes(shadow);
            }
        }
        if (original == null) {
            original = jar.readFile(internal + ".class");
        }
        if (original == null) {
            Trace.warn("mixin-handicap: " + internal + ".class is not in " + modId);
            return null;
        }

        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);

        List<String> notes = new ArrayList<>();
        for (Row row : rows) {
            MethodNode handler = null;
            for (MethodNode m : node.methods) {
                if (m.name.equals(row.handler()) && injectorHasTarget(m, row.target())) {
                    handler = m;
                    break;
                }
            }
            if (handler == null) {
                continue;
            }

            int disabled = neutraliseInjectors(handler, row.target(), row.reason());
            if (disabled > 0) {
                DISABLED_KEYS.add(key(modId, mixinClass, row.handler()));
                publish(key(modId, mixinClass, row.handler()));
                applied.add(row);
                notes.add(row.handler() + " (" + disabled + " injector(s); " + row.reason() + ")");
                Trace.info("mixin-handicap: " + modId + " / " + internal + "#" + row.handler() + " - "
                        + disabled + " injector(s) disabled: " + row.reason());
            }
        }

        if (notes.isEmpty()) {
            return null;
        }

        // The group half of the same decision. A required @Group whose every member this pass just made
        // inert can never satisfy min >= 1, and Mixin validates groups after applying the mixin
        // (MixinTargetContext.postApply -> InjectorGroupInfo.Map.validateAll), so leaving a doomed group
        // in the overlay turns "this hook cannot apply here" into a fatal startup error. See repairGroups.
        notes.addAll(repairGroups(node, defaultGroup));

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Trace.info("mixin-handicap: rewrote " + internal + " for the overlay (" + original.length + " -> "
                + bytes.length + " bytes), disabled " + notes);
        return new Entry(internal + ".class", bytes, String.join("; ", notes));
    }

    /**
     * Makes the {@code @Group} annotations of this mixin class consistent with the disable decisions made
     * above, using Mixin's own validation rule rather than a mod-specific rule.
     *
     * <h2>What Mixin validates</h2>
     * {@code @Group} is {@code RetentionPolicy.CLASS} and is read by
     * {@code InjectorGroupInfo.Map.parseGroup(MethodNode, defaultGroup)} from the method that carries the
     * injector annotation; every {@code InjectionInfo} joins its group. After a mixin has been applied,
     * {@code MixinTargetContext.postApply} calls {@code InjectorGroupInfo.Map.validateAll()}, which for each
     * non-empty group sums {@code getInjectedCallbackCount()} over its members and throws
     * {@code InjectionValidationException} when
     * <ul>
     *   <li>{@code sum < getMinRequired()}, where {@code getMinRequired()} is
     *       {@code Math.max(declared minimum, 1)} - a group with no explicit {@code min} still requires
     *       one callback; or</li>
     *   <li>{@code sum > getMaxAllowed()}.</li>
     * </ul>
     * A validated group is created for each {@code InjectionInfo}, so a group whose members are all inert
     * sums to zero and can never satisfy {@code min >= 1}. {@code setMinRequired} rejects any value below 1,
     * so a zero-member group cannot be relaxed - it can only be removed. Both {@code min} and {@code max}
     * aggregate across members ({@code max} for {@code min}, {@code min} for {@code max}), which is why a
     * relaxation is written on every member's annotation.
     *
     * <h2>The rule adopted</h2>
     * For every group with at least one member this pass made inert:
     * <ul>
     *   <li><b>all</b> members inert -> remove the {@code @Group} annotation from every method carrying it.
     *       The group no longer exists, so Mixin never validates it; the injector annotations stay on the
     *       handlers, neutralised in place, exactly as before.</li>
     *   <li>some survive but fewer than the declared minimum -> rewrite {@code min} to the surviving count
     *       on every member's annotation. The strongest bound that is still true is kept.</li>
     *   <li>the declared bounds are still satisfiable -> leave the group byte-for-byte untouched.</li>
     * </ul>
     * {@code max} needs no handling: disabling an injector can only lower the callback sum.
     *
     * <p>No mod name is consulted: membership, bounds and the surviving count are read from this class's
     * annotations and from Mixin's {@code forbricDisabled} marker on the annotations this pass neutralised.
     */
    private static List<String> repairGroups(ClassNode node, String defaultGroup) {
        Map<String, List<AnnotationNode>> annotationsByGroup = new java.util.LinkedHashMap<>();
        Map<String, Integer> membersByGroup = new java.util.LinkedHashMap<>();
        Map<String, Integer> disabledByGroup = new java.util.LinkedHashMap<>();

        for (MethodNode method : node.methods) {
            AnnotationNode group = findAnnotation(method, GROUP);
            if (group == null) {
                continue;
            }
            List<AnnotationNode> injectors = injectorAnnotations(method);
            if (injectors.isEmpty()) {
                // @Group alone is never a member: Mixin creates an InjectionInfo per injector annotation
                // and calls parseGroup from that constructor.
                continue;
            }
            String name = groupName(group, defaultGroup);
            annotationsByGroup.computeIfAbsent(name, ignored -> new ArrayList<>()).add(group);
            int disabled = 0;
            for (AnnotationNode injector : injectors) {
                if (hasValue(injector, "forbricDisabled")) {
                    disabled++;
                }
            }
            membersByGroup.merge(name, injectors.size(), Integer::sum);
            disabledByGroup.merge(name, disabled, Integer::sum);
        }

        List<String> out = new ArrayList<>();
        for (var entry : annotationsByGroup.entrySet()) {
            String name = entry.getKey();
            int members = membersByGroup.getOrDefault(name, 0);
            int disabled = disabledByGroup.getOrDefault(name, 0);
            if (disabled == 0) {
                continue;
            }
            int min = 1;
            int max = Integer.MAX_VALUE;
            for (AnnotationNode group : entry.getValue()) {
                Integer declaredMin = integerValue(group, "min");
                if (declaredMin != null && declaredMin != -1) {
                    min = Math.max(min, declaredMin);
                }
                Integer declaredMax = integerValue(group, "max");
                if (declaredMax != null && declaredMax != -1) {
                    max = Math.min(max, declaredMax);
                }
            }
            int survivors = members - disabled;

            if (survivors == 0) {
                int removed = removeGroupAnnotations(node, name, defaultGroup);
                String note = "GROUP REMOVED name=" + name + " min=" + min + " max=" + maxText(max)
                        + " members=" + members + " disabled=" + disabled + " annotations=" + removed
                        + ": every member is inert and a group with zero callbacks can never satisfy min";
                out.add(note);
                Trace.info("mixin-handicap: " + note);
            } else if (survivors < min) {
                int changed = setGroupMin(node, name, defaultGroup, survivors);
                String note = "GROUP RELAXED name=" + name + " min=" + min + " -> " + survivors + " max="
                        + maxText(max) + " members=" + members + " disabled=" + disabled
                        + " annotations=" + changed
                        + ": removing the disabled member(s) leaves fewer callbacks than the declared minimum";
                out.add(note);
                Trace.info("mixin-handicap: " + note);
            } else {
                Trace.info("mixin-handicap: GROUP KEPT name=" + name + " min=" + min + " max=" + maxText(max)
                        + " members=" + members + " disabled=" + disabled
                        + ": the surviving members still satisfy the declared minimum");
            }
        }
        return out;
    }

    private static AnnotationNode findAnnotation(MethodNode method, String desc) {
        AnnotationNode found = firstAnnotation(method.invisibleAnnotations, desc);
        return found != null ? found : firstAnnotation(method.visibleAnnotations, desc);
    }

    private static AnnotationNode firstAnnotation(List<AnnotationNode> annotations, String desc) {
        if (annotations == null) {
            return null;
        }
        for (AnnotationNode annotation : annotations) {
            if (desc.equals(annotation.desc)) {
                return annotation;
            }
        }
        return null;
    }

    /**
     * The annotations on this handler that Mixin creates an {@code InjectionInfo} for, i.e. the ones that can
     * join a group. The shared kind table is used instead of {@link #isInjector} because that predicate
     * matches every annotation under {@code org/spongepowered/asm/mixin/injection/}, which includes
     * {@code @Group} and {@code @At} themselves; {@code @Overwrite} is not an injection and joins no group.
     */
    private static List<AnnotationNode> injectorAnnotations(MethodNode method) {
        List<AnnotationNode> out = new ArrayList<>();
        collectInjectorAnnotations(method.visibleAnnotations, out);
        collectInjectorAnnotations(method.invisibleAnnotations, out);
        return out;
    }

    private static void collectInjectorAnnotations(List<AnnotationNode> annotations, List<AnnotationNode> out) {
        if (annotations == null) {
            return;
        }
        for (AnnotationNode annotation : annotations) {
            String kind = MixinLayoutIndex.injectorKind(annotation.desc);
            if (kind != null && !"Overwrite".equals(kind)) {
                out.add(annotation);
            }
        }
    }

    private static String groupName(AnnotationNode group, String defaultGroup) {
        String name = stringValue(group, "name");
        return name == null || name.isEmpty() ? defaultGroup : name;
    }

    private static String stringValue(AnnotationNode annotation, String key) {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (key.equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof String text) {
                return text;
            }
        }
        return null;
    }

    private static Integer integerValue(AnnotationNode annotation, String key) {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (key.equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof Integer value) {
                return value;
            }
        }
        return null;
    }

    private static String maxText(int max) {
        return max == Integer.MAX_VALUE ? "unbounded" : String.valueOf(max);
    }

    private static boolean isGroupNamed(AnnotationNode annotation, String name, String defaultGroup) {
        return GROUP.equals(annotation.desc) && name.equals(groupName(annotation, defaultGroup));
    }

    private static int removeGroupAnnotations(ClassNode node, String name, String defaultGroup) {
        int removed = 0;
        for (MethodNode method : node.methods) {
            removed += removeGroupAnnotation(method.invisibleAnnotations, name, defaultGroup);
            removed += removeGroupAnnotation(method.visibleAnnotations, name, defaultGroup);
        }
        return removed;
    }

    private static int removeGroupAnnotation(List<AnnotationNode> annotations, String name, String defaultGroup) {
        if (annotations == null) {
            return 0;
        }
        int before = annotations.size();
        annotations.removeIf(annotation -> isGroupNamed(annotation, name, defaultGroup));
        return before - annotations.size();
    }

    private static int setGroupMin(ClassNode node, String name, String defaultGroup, int min) {
        int changed = 0;
        for (MethodNode method : node.methods) {
            changed += setGroupMin(method.invisibleAnnotations, name, defaultGroup, min);
            changed += setGroupMin(method.visibleAnnotations, name, defaultGroup, min);
        }
        return changed;
    }

    private static int setGroupMin(List<AnnotationNode> annotations, String name, String defaultGroup, int min) {
        if (annotations == null) {
            return 0;
        }
        int changed = 0;
        for (AnnotationNode annotation : annotations) {
            if (!isGroupNamed(annotation, name, defaultGroup)) {
                continue;
            }
            putValue(annotation, "min", Integer.valueOf(min));
            changed++;
        }
        return changed;
    }

    /**
     * Neutralises, in place, the injector annotations whose {@code target} contains {@code needle}, and
     * returns how many.
     *
     * <p><b>Nothing is deleted any more.</b> An earlier revision removed the whole annotation, which made the
     * overlay class stop describing a hook the mod actually wrote: {@code javap} on the overlay showed the
     * handler method with no {@code @ModifyArgs}/{@code @At} at all. That is indistinguishable, to every later
     * consumer of the overlay (a crash-report reader, a diff against the original jar, a future retarget pass),
     * from "this mod never declared the hook". It is also what made a fix to the anchor look like a fix to the
     * annotation pipeline. The annotation is the mod's data; disabling a decision is not a licence to destroy
     * it.
     *
     * <p>The semantics are unchanged, and the mechanism is still provable rather than hopeful:
     * <ul>
     *   <li>the selector is rewritten to the constant {@code forbric$disabled$injector}, which names no method
     *       in any host class, so Mixin finds zero target methods (and therefore never resolves the
     *       {@code @At}, a {@code @Slice}, or a capture against a method it was not written for);</li>
     *   <li>{@code require} is set to {@code 0} and {@code expect} to {@code 0}, so a zero-target injector is
     *       accepted silently instead of raising the unactionable {@code InjectionError} this pass exists to
     *       prevent. {@code expect} is written even when the mod did not set it: the annotation field defaults
     *       to 1, and under {@code -Dmixin.debug.countInjections=true} Mixin sets {@code DEBUG_INJECTORS} and
     *       fails on {@code expect > 0} regardless of {@code require} (measured on the acceptance client).</li>
     * </ul>
     * Everything else - {@code at} and its nested {@code target}/{@code value}/{@code ordinal}, {@code slice},
     * {@code locals}, {@code cancellable}, {@code remap}, ... - is left exactly as the mod wrote it. The
     * original selector and the reason are kept in the {@code forbricDisabled} element so the annotation itself
     * says why it is inert; Mixin ignores unknown elements.
     *
     * <p><b>MixinExtras injectors are still removed.</b> Measured 2026-11-22: MixinExtras' wrapper factories
     * validate that the target selector resolves <b>regardless</b> of {@code require}/{@code expect}, so a
     * neutralised {@code @ModifyReturnValue} with a bogus selector aborts the whole client:
     * <pre>
     *   InvalidInjectionException: Injection validation failed: @ModifyReturnValue annotation on
     *   copyOriginalOwner could not find any targets matching 'forbric$disabled$injector'
     * </pre>
     * For annotations under {@code com/llamalad7/mixinextras/injector/} the only expression guaranteed inert
     * is therefore the original one - take the annotation off. The ledger and the log still name the hook,
     * and the evidence file records this as a remaining, deliberate removal.
     */
    private static int neutraliseInjectors(MethodNode handler, String needle, String reason) {
        String match = "*".equals(needle) ? null : needle;
        int n = 0;
        n += neutraliseAll(handler.visibleAnnotations, match, reason);
        n += neutraliseAll(handler.invisibleAnnotations, match, reason);
        return n;
    }

    private static int neutraliseAll(List<AnnotationNode> annotations, String match, String reason) {
        if (annotations == null) {
            return 0;
        }
        int n = 0;
        for (java.util.Iterator<AnnotationNode> it = annotations.iterator(); it.hasNext();) {
            AnnotationNode annotation = it.next();
            if (!isInjector(annotation) || !matches(annotation, match) || hasValue(annotation, "forbricDisabled")) {
                continue;
            }
            if (isMixinExtrasInjector(annotation)) {
                // MixinExtras validates target presence even at require=0, so retention would abort the
                // client (measured 2026-11-22 on fabric-permission-api-v1's @ModifyReturnValue). The
                // expression that is guaranteed inert is absence, and only the list owner can remove it.
                it.remove();
                n++;
                continue;
            }
            if (disableInjector(annotation, reason)) {
                n++;
            }
        }
        return n;
    }

    /**
     * Neutralises exactly this injector annotation, in place, using the same expression
     * {@link #neutraliseInjectors} uses: the selector becomes one that names no method, {@code require} and
     * {@code expect} become {@code 0}, and the original selector plus the caller's reason are recorded in
     * {@code forbricDisabled}. Returns {@code false} when the annotation is not an injector, is a MixinExtras
     * injector (which can only be made inert by removing it from its owner's list), or is already neutralised.
     *
     * <p>Shared so a pass can refuse ONE hook it has proved unusable (see
     * {@code MixinLocalCaptureProbe}) without inventing a second disable expression.
     */
    static boolean disableInjector(AnnotationNode annotation, String reason) {
        if (!isInjector(annotation) || isMixinExtrasInjector(annotation)
                || hasValue(annotation, "forbricDisabled")) {
            return false;
        }
        String original = selectorText(annotation);
        putValue(annotation, "method", new ArrayList<>(List.of("forbric$disabled$injector")));
        putValue(annotation, "require", Integer.valueOf(0));
        // Always written, not only when the mod had one: under -Dmixin.debug.countInjections=true
        // (the acceptance client profile) Mixin sets Option.DEBUG_INJECTORS, and
        // TargetSelectors.validate then throws when expectedCallbackCount > 0 even with require=0.
        // The field defaults to 1, so an absent expect would still abort the client.
        putValue(annotation, "expect", Integer.valueOf(0));
        putValue(annotation, "forbricDisabled", reason + "; original selector=" + original);
        return true;
    }

    private static boolean isMixinExtrasInjector(AnnotationNode annotation) {
        return annotation.desc.startsWith("Lcom/llamalad7/mixinextras/injector/");
    }

    /** True when the annotation already carries {@code key}; the value is not inspected. */
    private static boolean hasValue(AnnotationNode annotation, String key) {
        if (annotation.values == null) {
            return false;
        }
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (key.equals(annotation.values.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** Replaces {@code key}'s value in place, or appends the pair when it is absent. */
    private static void putValue(AnnotationNode annotation, String key, Object value) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (key.equals(annotation.values.get(i))) {
                annotation.values.set(i + 1, value);
                return;
            }
        }
        annotation.values.add(key);
        annotation.values.add(value);
    }

    /** The annotation's original {@code method} element, flattened for the {@code forbricDisabled} note. */
    private static String selectorText(AnnotationNode annotation) {
        if (annotation.values == null) {
            return "<none>";
        }
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (!"method".equals(annotation.values.get(i))) {
                continue;
            }
            Object value = annotation.values.get(i + 1);
            if (value instanceof List<?> list) {
                List<String> parts = new ArrayList<>();
                for (Object element : list) {
                    parts.add(String.valueOf(element));
                }
                return String.join(",", parts);
            }
            return String.valueOf(value);
        }
        return "<none>";
    }

    private static boolean isInjector(AnnotationNode a) {
        // MixinExtras injectors are not in Mixin's own injection package. They carry the same
        // method/at/constant annotation shape and are applied by Mixin's late-injection extension;
        // without recognizing them a required MixinExtras injector can never be disabled and the
        // launch aborts with an InjectionError.
        return a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                || a.desc.startsWith("Lcom/llamalad7/mixinextras/injector/");
    }

    private static boolean injectorHasTarget(MethodNode method, String needle) {
        if ("*".equals(needle)) {
            return true;
        }
        if (method.visibleAnnotations != null) {
            for (AnnotationNode annotation : method.visibleAnnotations) {
                if (isInjector(annotation) && matches(annotation, needle)) {
                    return true;
                }
            }
        }
        if (method.invisibleAnnotations != null) {
            for (AnnotationNode annotation : method.invisibleAnnotations) {
                if (isInjector(annotation) && matches(annotation, needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsTarget(Object value, String needle) {
        if (value instanceof AnnotationNode nested) {
            if (nested.values == null) {
                return false;
            }
            for (int i = 0; i < nested.values.size() - 1; i += 2) {
                Object key = nested.values.get(i);
                Object child = nested.values.get(i + 1);
                if ("target".equals(key) && flatten(child).contains(needle)) {
                    return true;
                }
                if (containsTarget(child, needle)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof java.util.List<?> list) {
            for (Object child : list) {
                if (containsTarget(child, needle)) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    private static boolean matches(AnnotationNode annotation, String needle) {
        if (needle == null) {
            return true;
        }
        if (annotation.values == null) {
            return false;
        }
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            Object key = annotation.values.get(i);
            Object value = annotation.values.get(i + 1);
            if (containsTarget(value, needle)) {
                return true;
            }
            if ("method".equals(key) || "target".equals(key)) {
                for (String text : flatten(value)) {
                    if (text.contains(needle)) {
                        return true;
                    }
                }
            }
            // A single nested annotation is an AnnotationNode, NOT a one-element list. Measured 2026-10-24:
            // handling only the list form made every @Redirect / @Inject row report INERT, because in ASM
            // `at = @At(...)` arrives as a bare AnnotationNode and the target string lives inside it.
            if (value instanceof AnnotationNode nested && matches(nested, needle)) {
                return true;
            }
            if (value instanceof List<?> list) {
                for (Object element : list) {
                    if (element instanceof AnnotationNode nested && matches(nested, needle)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> flatten(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof String text) {
            out.add(text);
        } else if (value instanceof List<?> list) {
            for (Object element : list) {
                if (element instanceof String text) {
                    out.add(text);
                }
            }
        }
        return out;
    }
}
