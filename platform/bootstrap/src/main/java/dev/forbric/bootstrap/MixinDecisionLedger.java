package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Total decision ledger for mixin injectors.
 *
 * <h2>The hole this closes</h2>
 * Before this pass the two published ledgers named only the hooks a pass <em>acted on</em>:
 * {@code mixin-retargeted.txt} for repaired hooks and {@code mixin-disabled.txt} for neutralised
 * ones. Every other handler was absent from both files, and absence was indistinguishable from
 * "nobody looked". The runtime ledger measured that this was not a theoretical gap: 16 live
 * injectors on SkyBlock Enhanced were parsed by Mixin, matched no injection point and wrote zero
 * callbacks, and no decision in either file named them.
 *
 * <p>This pass enumerates <b>every injector the mixin configs declare</b> (through
 * {@link MixinLayoutIndex}, which already binds each annotated handler to its target class) and
 * writes exactly one decision line per {@code (mod, mixin class, handler, target class)}:
 *
 * <pre>modId|mixinClass|handler|handlerDesc|OUTCOME|targetClass|the one fact that decides it</pre>
 *
 * <p>The handler descriptor is part of the key on purpose: one class can carry two overloads with the
 * same handler name and opposite decisions (a disabled overload and a live one). Keying on the name
 * alone is what produced the handler-name-collision false positives in the first runtime join.
 *
 * <p>The outcome vocabulary is closed:
 * <ul>
 *   <li>{@code REPAIRED} - a repair pass rewrote the annotation and the overlay is what Mixin reads;</li>
 *   <li>{@code DISABLED} - the disable pass neutralised it; the census class and fact are copied;</li>
 *   <li>{@code LIVE} - the selected member exists and contains every {@code @At}, proved from the
 *       host bytecode; Mixin must inject it, and the runtime ledger verifies that claim;</li>
 *   <li>{@code DEAD} - no member of the target class contains the injector's {@code @At}; the
 *       instruction was removed by the host patch (proof in the fact);</li>
 *   <li>{@code REFUSED} - the anchor exists somewhere else (a moved call edge), or another mixin
 *       overwrites the selected member, so no unique/type-safe rewrite exists; the fact names it;</li>
 *   <li>{@code UNDECIDED} - the pass cannot resolve the injector's form (constant selector, regex,
 *       positional-only {@code @At} with no member); the reason is recorded, never omitted.</li>
 * </ul>
 *
 * <p>No mod id, config name, mixin class or member name decides anything here: the inputs are the
 * annotation, the handler's own class file and the host class's bytecode. {@code REPAIRED} and
 * {@code DISABLED} are read from the files the two earlier passes published, by the same key they
 * already use.
 */
final class MixinDecisionLedger {

    static final String FILE = "mixin-decisions.txt";

    private static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";

    /** Written once per launch: the first call truncates, later calls append. */
    private static boolean started;

    private MixinDecisionLedger() {}

    /** A class that {@code @Overwrite}s a member of one target class. */
    private record Overwrite(String target, String member, String mixinClass, int priority,
            MethodNode body) {}

    static void build(JarContents jar, String modId, List<String> configNames, String source,
            boolean clientSide, Path overlayRoot) {
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return;
        }
        GameClassSources.Source game;
        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            game = null;
        }
        if (game == null) {
            Trace.warn("mixin-decision: the game's class files could not be located, so no decision can"
                    + " be proved; the ledger is not total for " + modId);
            return;
        }
        try {
            // Same source string as the earlier passes, so this reuses their index instead of
            // appending a second copy of every candidate to it.
            MixinLayoutIndex.index(jar, source == null ? "decision-ledger" : source, modId, configNames,
                    clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-decision: could not index " + modId + " (" + t + ")");
            return;
        }

        Set<String> repaired = readKeys("mixin-retargeted.txt");
        Map<String, String[]> disabled = readCensus("mixin-disabled.txt");
        List<Overwrite> overwrites = overwrites(jar, modId, configNames);
        Map<String, Integer> priorities = priorities(jar, modId, configNames);
        Map<String, String> internalByDisplay = new LinkedHashMap<>();
        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
            internalByDisplay.putIfAbsent(ref.mixinClass(), ref.internalName());
        }

        List<String> lines = new ArrayList<>();
        Map<String, String[]> merged = new LinkedHashMap<>();
        for (String targetName : MixinLayoutIndex.targetClassNames()) {
            ClassNode host;
            try {
                host = GameClassNodes.read(game, targetName);
            } catch (Throwable t) {
                host = null;
            }
            List<ClassNode> hierarchy = hierarchy(game, host);
            for (MixinLayoutIndex.Candidate candidate : MixinLayoutIndex.candidates(targetName)) {
                if (!modId.equals(candidate.modId()) || !configNames.contains(candidate.configEntry())) {
                    continue;
                }
                if ("Overwrite".equals(candidate.injectorKind())) {
                    continue; // a member replacement, not a handler callback
                }
                String baseKey = modId + "|" + candidate.mixinClass() + "|" + candidate.injectorName();
                String identity = baseKey + "|" + candidate.injectorDesc();
                String outcome;
                String fact;
                if (repaired.contains(baseKey)) {
                    outcome = "REPAIRED";
                    fact = "a repair pass rewrote this injector's annotation and the shadowing overlay is"
                            + " what Mixin reads";
                } else if (selectorRepaired(candidate)) {
                    outcome = "REPAIRED";
                    fact = "the selector repair pinned this bare-name selector through the mod's refmap,"
                            + " and the shadowed config is what Mixin reads";
                } else if (disabled.containsKey(baseKey)
                        && disabledInOverlay(overlayRoot, internalByDisplay.get(candidate.mixinClass()),
                                candidate.injectorName(), candidate.injectorDesc())) {
                    String[] census = disabled.get(baseKey);
                    outcome = "DISABLED";
                    fact = (census[0] == null || census[0].isEmpty() ? "UNCLASSIFIED" : census[0]) + ": "
                            + (census[1] == null ? "" : census[1]);
                } else if (host == null) {
                    outcome = "UNDECIDED";
                    fact = "the target class " + targetName + " is not in the patched host (a mod-class"
                            + " or platform-class target); this pass can only verify host bytecode, so"
                            + " zero runtime matches is not a proof of death";
                } else {
                    String[] decision = classify(host, hierarchy, targetName, candidate, overwrites,
                            priorities);
                    outcome = decision[0];
                    fact = decision[1];
                }
                String dedupeKey = identity + "\u0001" + targetName;
                String[] existing = merged.get(dedupeKey);
                if (existing == null || rank(outcome) > rank(existing[0])) {
                    merged.put(dedupeKey, new String[] {outcome, fact});
                }
            }
        }
        for (Map.Entry<String, String[]> entry : merged.entrySet()) {
            int sep = entry.getKey().lastIndexOf('\u0001');
            String identity = entry.getKey().substring(0, sep);
            String target = entry.getKey().substring(sep + 1);
            lines.add(identity + "|" + entry.getValue()[0] + "|" + target + "|"
                    + oneLine(entry.getValue()[1]));
        }
        publish(lines, modId);
    }

    /** The target class and its superclasses, for anchors that Mixin resolves through inheritance. */
    private static List<ClassNode> hierarchy(GameClassSources.Source game, ClassNode host) {
        List<ClassNode> out = new ArrayList<>();
        ClassNode current = host;
        Set<String> seen = new LinkedHashSet<>();
        while (current != null && seen.add(current.name)) {
            out.add(current);
            current = current.superName == null ? null
                    : GameClassNodes.read(game, current.superName.replace('/', '.'));
        }
        return out;
    }

    /** One handler can carry several injector annotations; the runtime count is one row per handler. */
    private static int rank(String outcome) {
        return switch (outcome) {
            case "REPAIRED" -> 6;
            case "LIVE" -> 5;
            case "DISABLED" -> 4;
            case "DEAD" -> 3;
            case "REFUSED" -> 2;
            default -> 1;
        };
    }

    /** True when {@link MixinSelectorRepair} pinned a selector of this injector in this launch. */
    private static boolean selectorRepaired(MixinLayoutIndex.Candidate candidate) {
        for (String selector : candidate.selectors()) {
            try {
                if (MixinSelectorRepair.isRepaired(candidate.configEntry(), candidate.mixinClass(), selector)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // no repair state (different class loader): fall through to the bytecode decision
            }
        }
        return false;
    }

    /**
     * The decision-ledger row for a MixinExtras {@code @Local(name = ...)} capture, or {@code null}
     * when the candidate has none (or this pass can make no claim about it).
     *
     * <p>MixinExtras does not resolve one of these by type or slot: it looks the name up in the host
     * method's local table at the injection point. The capture pass either <b>derives</b> the local
     * (the name is absent and exactly one local of the declared type is in scope) or leaves the hook
     * exactly as the mod wrote it. This row states which, from the same rule the overlay uses.
     */
    static String[] classifyNameCapture(ClassNode host, MixinLayoutIndex.Candidate candidate) {
        if (candidate == null || candidate.localNameCaptures().isEmpty()) {
            return null;
        }

        MixinLocalCaptureProbe.NameDecision capture = MixinLayoutAnalysis.nameCapture(host, candidate);

        if (capture == null) {
            return null;
        }

        if ("derived".equals(capture.verdict())) {
            return new String[] {"REPAIRED", capture.fact()
                    + "; the overlay carries @Local(index) for this hook"};
        }

        if ("unresolved".equals(capture.verdict())) {
            return new String[] {"UNDECIDED", capture.fact()
                    + "; no derivation is provable, so the capture pass leaves this hook exactly as the"
                    + " mod declared it (the Mixin/MixinExtras path already serves it)"};
        }

        return null;
    }

    private static String[] classify(ClassNode host, List<ClassNode> hierarchy, String targetName,
            MixinLayoutIndex.Candidate candidate, List<Overwrite> overwrites,
            Map<String, Integer> priorities) {
        List<MixinLayoutIndex.AtSpec> ats = candidate.ats();

        String[] capture = classifyNameCapture(host, candidate);

        if (capture != null) {
            return capture;
        }

        if (candidate.constantSelector()) {
            return new String[] {"UNDECIDED",
                    "the injector declares no @At; MixinExtras selects it by constant = @Constant(...),"
                            + " a path this pass does not resolve, so zero runtime matches is not a proof"
                            + " of death"};
        }
        if (candidate.constant() != null) {
            // A core @ModifyConstant: the injection point is a constant value. Delegate to the one
            // analysis that models BeforeConstant's filter rather than repeat the arithmetic here.
            MixinLayoutAnalysis.Detail detail = MixinLayoutAnalysis.analyse(host, candidate);
            return switch (detail.result()) {
                case NO_TARGET -> new String[] {"DEAD", detail.explanation()};
                case MATCHES -> new String[] {"LIVE", "the selected member(s) contain the constant this"
                        + " injector modifies (" + detail.atDescription() + "); Mixin must inject it"};
                default -> new String[] {"UNDECIDED", detail.explanation()};
            };
        }
        if ("ModifyReturnValue".equals(candidate.injectorKind())
                || "WrapOperation".equals(candidate.injectorKind())) {
            // The handler's declared parameters are compared with the target's own descriptor by
            // Mixin's validateParams; an unequal type is a decided death independent of the @At.
            MixinLayoutAnalysis.Detail detail = MixinLayoutAnalysis.analyse(host, candidate);
            if (detail.result() == MixinLayoutAnalysis.Result.HANDLER_MISMATCH) {
                return new String[] {"DEAD", detail.explanation()};
            }
        }
        if (ats.isEmpty()) {
            return new String[] {"UNDECIDED",
                    "the injector declares no @At and is not a constant injector; this pass cannot say"
                            + " whether a zero runtime match is a loss"};
        }

        List<MethodNode> selected = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        for (String selector : candidate.selectors()) {
            if ("*".equals(selector.trim())) {
                // Mixin's wildcard: every concrete member of the target class, constructors included
                // (measured: bobby's OptionsMixin matches an @At that exists only in Options.<init>).
                for (MethodNode m : host.methods) {
                    if ((m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                            && !selected.contains(m)) {
                        selected.add(m);
                    }
                }
                continue;
            }
            MethodNode pick = pick(host, selector);
            if (pick == null) {
                unresolved.add(selector);
            } else if (!selected.contains(pick)) {
                selected.add(pick);
            }
        }

        // LIVE: one of the members Mixin selects contains every @At. Positional HEAD/RETURN/TAIL are
        // satisfied by any non-empty member, so this check must run before any "no targeted @At"
        // fallback; otherwise every @At("HEAD") hook would be reported undecided.
        int hookPriority = priorities.getOrDefault(candidate.mixinClass(), 1000);
        for (MethodNode member : selected) {
            if (!MixinLayoutAnalysis.deadMemberSatisfiesAllAts(member, candidate)) {
                continue;
            }
            Overwrite overwrite = overwriteOf(overwrites, targetName, member, candidate.mixinClass());
            if (overwrite != null) {
                if (overwrite.priority() <= hookPriority) {
                    // Mixin sorts ascending: the overwrite is applied first, then this injector is
                    // applied into the overwritten body. It survives only if that body still holds
                    // the anchor (measured both ways: asyncparticles tick injects, lithium's
                    // entity_filtering find does not).
                    if (!MixinLayoutAnalysis.deadMemberSatisfiesAllAts(overwrite.body(), candidate)) {
                        return new String[] {"REFUSED", "the selected member " + member.name + member.desc
                                + " is @Overwrite-s first by " + overwrite.mixinClass()
                                + " (priority " + overwrite.priority() + " < " + hookPriority + "), and the"
                                + " overwritten body no longer contains the @At; the injector has nothing"
                                + " to match at its apply time"};
                    }
                    return new String[] {"LIVE", "the selected member " + member.name + member.desc
                            + " is @Overwrite-s first by " + overwrite.mixinClass() + " (priority "
                            + overwrite.priority() + " < " + hookPriority + "), whose body still contains"
                            + " every @At; Mixin applies this injector into that body"};
                }
                return new String[] {"REFUSED", "the selected member " + member.name + member.desc
                        + " is @Overwrite-s by " + overwrite.mixinClass() + " (priority "
                        + overwrite.priority() + " >= " + hookPriority + "), so the body this injector"
                        + " modifies is replaced after it runs and the callbacks do not survive"};
            }
            String unresolvedFact = unresolved.isEmpty() ? ""
                    : "; selector(s) " + String.join(",", unresolved) + " bind no member of the host";
            return new String[] {"LIVE", "the selected member " + member.name + member.desc
                    + " contains every @At (" + describeAts(ats) + ")" + unresolvedFact
                    + "; Mixin must inject it"};
        }

        // Structural fallback: a selected member may contain every targeted @At even when
        // deadMemberSatisfiesAllAts declines the hook because a @Slice/@At form is outside its model
        // (e.g. @At(CONSTANT args=...)). The fact names that limit; the runtime ledger verifies the
        // claim, so a wrong LIVE here is falsified by the same launch.
        for (MethodNode member : selected) {
            if (!structurallyContainsAll(member, ats)) {
                continue;
            }
            String unresolvedFact = unresolved.isEmpty() ? ""
                    : "; selector(s) " + String.join(",", unresolved) + " bind no member of the host";
            return new String[] {"LIVE", "the selected member " + member.name + member.desc
                    + " structurally contains every targeted @At (" + describeAts(ats) + ")"
                    + unresolvedFact + "; the slice/ordinal form is not modelled here, so the runtime"
                    + " callback count is the verification"};
        }

        // Not live: the first targeted @At names the blocking fact.
        for (MixinLayoutIndex.AtSpec at : ats) {
            if (at == null || at.target() == null) {
                continue;
            }
            if (!"INVOKE".equals(at.kind()) && !"FIELD".equals(at.kind())) {
                continue;
            }
            List<String> holders = holders(hierarchy, at);
            String pickedText = selected.isEmpty() ? "no member"
                    : selected.get(0).name + selected.get(0).desc;
            if (!holders.isEmpty()) {
                return new String[] {"REFUSED", "the @At instruction " + at.kind() + " " + at.target()
                        + " occurs in " + holders + ", but the selected member (" + pickedText
                        + ") does not contain it; moving a hook is the retarget pass's decision and it"
                        + " produced no unique, type-safe plan for this one"};
            }
            String unresolvedFact = unresolved.isEmpty() ? ""
                    : "; selector(s) " + String.join(",", unresolved) + " bind no member of the host";
            return new String[] {"DEAD", "the @At instruction " + at.kind() + " " + at.target()
                    + " occurs in no member of " + targetName + " or its superclasses (the host removed or"
                    + " replaced that call edge); the selected member is " + pickedText + unresolvedFact};
        }
        return new String[] {"UNDECIDED", "the injector's @At is positional or not an instruction form this"
                + " pass resolves, and no selector binds a non-empty member that satisfies it; bytecode"
                + " cannot say whether the member was renamed or removed"};
    }

    /** Exact-instruction containment for one member, without ordinal/slice evaluation. */
    private static boolean structurallyContainsAll(MethodNode member, List<MixinLayoutIndex.AtSpec> ats) {
        for (MixinLayoutIndex.AtSpec at : ats) {
            if (at == null) {
                return false;
            }
            if ("HEAD".equals(at.kind()) || "RETURN".equals(at.kind()) || "TAIL".equals(at.kind())) {
                if (member.instructions.size() == 0) {
                    return false;
                }
                continue;
            }
            if (at.target() == null
                    || (!"INVOKE".equals(at.kind()) && !"FIELD".equals(at.kind()))) {
                return false;
            }
            if (!contains(member, at)) {
                return false;
            }
        }
        return !ats.isEmpty();
    }

    private static boolean contains(MethodNode member, MixinLayoutIndex.AtSpec at) {
        String target = at.target();
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return false;
        }
        String owner = target.substring(1, target.indexOf(';'));
        String rest = target.substring(target.indexOf(';') + 1);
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
            desc = colon < 0 ? null : rest.substring(colon + 1);
        }
        for (var insn : member.instructions) {
            if (method && insn instanceof MethodInsnNode call
                    && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) {
                return true;
            }
            if (!method && insn instanceof FieldInsnNode field
                    && field.owner.equals(owner) && field.name.equals(name)
                    && (desc == null || field.desc.equals(desc))) {
                return true;
            }
        }
        return false;
    }

    private static String describeAts(List<MixinLayoutIndex.AtSpec> ats) {
        List<String> parts = new ArrayList<>();
        for (MixinLayoutIndex.AtSpec at : ats) {
            parts.add(at.kind() + " " + at.target());
        }
        return String.join("; ", parts);
    }

    /** The member Mixin's default quantifier selects for one selector. */
    private static MethodNode pick(ClassNode host, String selector) {
        try {
            MixinLayoutAnalysis.OverloadChoice choice = MixinLayoutAnalysis.overloadChoice(host, selector);
            if (choice != null) {
                return choice.mixinPicks();
            }
            List<MethodNode> members = MixinLayoutAnalysis.selectors(host, selector);
            return members.isEmpty() ? null : members.get(0);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Every non-synthetic member of the target class or a superclass containing the {@code @At}. */
    private static List<String> holders(List<ClassNode> hierarchy, MixinLayoutIndex.AtSpec at) {
        List<String> out = new ArrayList<>();
        String owner;
        String name;
        String desc;
        boolean method = "INVOKE".equals(at.kind());
        String target = at.target();
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return out;
        }
        owner = target.substring(1, target.indexOf(';'));
        String rest = target.substring(target.indexOf(';') + 1);
        if (method) {
            int open = rest.indexOf('(');
            if (open < 0) {
                return out;
            }
            name = rest.substring(0, open);
            desc = rest.substring(open);
        } else {
            int colon = rest.indexOf(':');
            name = colon < 0 ? rest : rest.substring(0, colon);
            desc = colon < 0 ? null : rest.substring(colon + 1);
        }
        for (ClassNode ownerNode : hierarchy) {
            for (MethodNode m : ownerNode.methods) {
                if ((m.access & Opcodes.ACC_SYNTHETIC) != 0) {
                    continue;
                }
                for (var insn : m.instructions) {
                    if (method && insn instanceof MethodInsnNode call
                            && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) {
                        if (!out.contains(m.name + m.desc)) {
                            out.add(m.name + m.desc);
                        }
                        break;
                    }
                    if (!method && insn instanceof FieldInsnNode field
                            && field.owner.equals(owner) && field.name.equals(name)
                            && (desc == null || field.desc.equals(desc))) {
                        if (!out.contains(m.name + m.desc)) {
                            out.add(m.name + m.desc);
                        }
                        break;
                    }
                }
            }
        }
        return out;
    }

    /**
     * Whether the overlay class Mixin will read carries the disable marker for this exact handler
     * method, or has had its injector annotation removed. The static disabled file is keyed by handler
     * NAME only, so without this check a live overload of the same name would inherit the disabled
     * decision (the handler-name collision the first runtime join measured).
     */
    private static boolean disabledInOverlay(Path overlayRoot, String internal, String handler,
            String handlerDesc) {
        if (overlayRoot == null || internal == null) {
            return true; // no overlay fact available: trust the static ledger, the safe direction
        }
        try {
            Path file = overlayRoot.resolve(internal + ".class");
            if (!Files.isRegularFile(file)) {
                return true;
            }
            ClassNode node = new ClassNode();
            new ClassReader(Files.readAllBytes(file)).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            boolean sawMethod = false;
            for (MethodNode m : node.methods) {
                if (!handler.equals(m.name) || !handlerDesc.equals(m.desc)) {
                    continue;
                }
                sawMethod = true;
                List<AnnotationNode> all = new ArrayList<>();
                if (m.visibleAnnotations != null) {
                    all.addAll(m.visibleAnnotations);
                }
                if (m.invisibleAnnotations != null) {
                    all.addAll(m.invisibleAnnotations);
                }
                boolean sawInjector = false;
                for (AnnotationNode a : all) {
                    if (MixinLayoutIndex.injectorKind(a.desc) == null) {
                        continue;
                    }
                    sawInjector = true;
                    for (String selector : MixinLayoutIndex.stringList(
                            MixinLayoutIndex.annotationValue(a, "method"))) {
                        if (selector.contains("forbric$disabled$injector")) {
                            return true;
                        }
                    }
                }
                // MixinExtras disable removes the annotation; no injector annotation means inert.
                return !sawInjector;
            }
            return !sawMethod;
        } catch (Throwable t) {
            return true;
        }
    }

    // ------------------------------------------------------------------ overwrite census

    private static List<Overwrite> overwrites(JarContents jar, String modId, List<String> configNames) {
        List<Overwrite> out = new ArrayList<>();
        try {
            for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
                byte[] bytes = jar.readFile(ref.internalName() + ".class");
                if (bytes == null) {
                    continue;
                }
                ClassNode node = new ClassNode();
                new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                int priority = priority(node);
                for (MethodNode m : node.methods) {
                    if (!hasAnnotation(m, OVERWRITE)) {
                        continue;
                    }
                    for (String target : ref.targets()) {
                        out.add(new Overwrite(target, m.name + m.desc, ref.mixinClass(), priority, m));
                    }
                }
            }
        } catch (Throwable t) {
            Trace.warn("mixin-decision: overwrite census failed for " + modId + " (" + t + ")");
        }
        return out;
    }

    private static Map<String, Integer> priorities(JarContents jar, String modId,
            List<String> configNames) {
        Map<String, Integer> out = new LinkedHashMap<>();
        try {
            for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
                byte[] bytes = jar.readFile(ref.internalName() + ".class");
                if (bytes == null) {
                    continue;
                }
                ClassNode node = new ClassNode();
                new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG
                        | ClassReader.SKIP_FRAMES);
                out.put(ref.mixinClass(), priority(node));
            }
        } catch (Throwable t) {
            Trace.warn("mixin-decision: priority census failed for " + modId + " (" + t + ")");
        }
        return out;
    }

    private static int priority(ClassNode node) {
        List<AnnotationNode> all = new ArrayList<>();
        if (node.visibleAnnotations != null) {
            all.addAll(node.visibleAnnotations);
        }
        if (node.invisibleAnnotations != null) {
            all.addAll(node.invisibleAnnotations);
        }
        for (AnnotationNode a : all) {
            if (!MIXIN.equals(a.desc)) {
                continue;
            }
            Object value = MixinLayoutIndex.annotationValue(a, "priority");
            if (value instanceof Integer i) {
                return i;
            }
        }
        return 1000;
    }

    private static Overwrite overwriteOf(List<Overwrite> overwrites, String targetName, MethodNode member,
            String hookClass) {
        String memberKey = member.name + member.desc;
        for (Overwrite overwrite : overwrites) {
            if (overwrite.target().equals(targetName) && overwrite.member().equals(memberKey)
                    && !overwrite.mixinClass().equals(hookClass)) {
                return overwrite;
            }
        }
        return null;
    }

    private static boolean hasAnnotation(MethodNode method, String desc) {
        List<AnnotationNode> all = new ArrayList<>();
        if (method.visibleAnnotations != null) {
            all.addAll(method.visibleAnnotations);
        }
        if (method.invisibleAnnotations != null) {
            all.addAll(method.invisibleAnnotations);
        }
        for (AnnotationNode a : all) {
            if (desc.equals(a.desc)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ published decisions

    private static Set<String> readKeys(String file) {
        Set<String> out = new LinkedHashSet<>();
        Path path = state(file);
        if (path == null || !Files.isRegularFile(path)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                String[] f = t.split("\\|");
                if (f.length >= 3) {
                    out.add(f[0] + "|" + f[1] + "|" + f[2]);
                }
            }
        } catch (Throwable t) {
            Trace.warn("mixin-decision: could not read " + path + " (" + t + ")");
        }
        return out;
    }

    private static Map<String, String[]> readCensus(String file) {
        Map<String, String[]> out = new HashMap<>();
        Path path = state(file);
        if (path == null || !Files.isRegularFile(path)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                String[] f = t.split("\\|", 5);
                if (f.length >= 3) {
                    out.put(f[0] + "|" + f[1] + "|" + f[2], new String[] {
                            f.length >= 4 ? f[3] : "UNCLASSIFIED",
                            f.length >= 5 ? f[4] : "no census fact was recorded"});
                }
            }
        } catch (Throwable t) {
            Trace.warn("mixin-decision: could not read " + path + " (" + t + ")");
        }
        return out;
    }

    private static Path state(String file) {
        try {
            Path dir = GameDirectory.resolve();
            return dir == null ? null : dir.resolve(".forbric").resolve(file);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void publish(List<String> lines, String modId) {
        Path path = state(FILE);
        if (path == null) {
            return;
        }
        try {
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder(4096);
            boolean first = !started;
            started = true;
            if (first) {
                sb.append("# mod|mixinClass|handler|handlerDesc|OUTCOME|targetClass|fact").append('\n');
            }
            for (String line : lines) {
                sb.append(line).append('\n');
            }
            if (first) {
                Files.writeString(path, sb.toString(), StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                        java.nio.file.StandardOpenOption.WRITE);
            } else {
                Files.writeString(path, sb.toString(), StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            }
            Trace.info("mixin-decision: " + modId + " -> " + lines.size() + " decision(s) ("
                    + outcomes(lines) + ")");
        } catch (Throwable t) {
            Trace.warn("mixin-decision: could not publish decisions for " + modId + " (" + t + ")");
        }
    }

    private static String outcomes(List<String> lines) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String line : lines) {
            String[] f = line.split("\\|", 6);
            if (f.length >= 4) {
                counts.merge(f[3], 1, Integer::sum);
            }
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            parts.add(e.getKey() + "=" + e.getValue());
        }
        return String.join(",", parts);
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replace("|", "/").replaceAll("\\s+", " ").trim();
    }
}
