package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Repairs an injector whose {@code @At} names a call edge whose <b>descriptor changed</b> while the
 * owner and member name stayed the same.
 *
 * <h2>The case this exists for</h2>
 * An {@code @At} target is an exact instruction descriptor. When NeoForge changes one parameter type
 * of a called method, the call in the selected member is the same logical call, with the same owner
 * and name, but Mixin's match is by full descriptor and finds nothing. The injector is silently
 * skipped (the runtime ledger measured exactly this for owo's {@code CubeMapMixin}: the host now
 * calls {@code CommandEncoder.createRenderPass(..., Optional, ...)} where the mod names
 * {@code OptionalInt}).
 *
 * <h2>The derivation rule</h2>
 * A candidate is repaired only when all of these are proved from bytecode:
 * <ol>
 *   <li>the injector has exactly one selector, and the member Mixin picks for it exists;</li>
 *   <li>the selected member contains no instruction with the original {@code @At} descriptor, and no
 *       member of the target class does (so the old descriptor did not move, it changed);</li>
 *   <li>the selected member contains exactly <b>one</b> instruction with the same owner and member
 *       name and a different descriptor (a second one would be a guess);</li>
 *   <li>the handler's parameter list does not depend on the wrapped call's descriptor: the injector
 *       is {@code @Inject} (the handler is the target method's argument list) or {@code @ModifyArgs}
 *       with the single {@code Args} parameter;</li>
 *   <li>the injector's key was not already repaired by another pass in this launch.</li>
 * </ol>
 *
 * <p>Nothing is keyed by mod id, config name, mixin class or member name: the decision comes from
 * the annotation and the two class files.
 */
final class MixinInstructionAnchorRepair {

    private static final String MODIFY_ARGS = "ModifyArgs";
    private static final String ARGS_DESC =
            "(Lorg/spongepowered/asm/mixin/injection/invoke/arg/Args;)V";
    private static final Set<String> SAFE_KINDS = Set.of("Inject", MODIFY_ARGS);

    private MixinInstructionAnchorRepair() {}

    static List<Entry> build(JarContents jar, String modId, List<String> configNames,
            java.nio.file.Path overlayRoot, String source, boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return out;
        }
        try {
            MixinLayoutIndex.index(jar, source == null ? "instruction-anchor" : source, modId, configNames,
                    clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-anchor: could not index " + modId + " (" + t + ")");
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
        int refused = 0;
        for (String targetName : MixinLayoutIndex.targetClassNames()) {
            ClassNode host;
            try {
                host = GameClassNodes.read(game, targetName);
            } catch (Throwable t) {
                host = null;
            }
            if (host == null) {
                continue;
            }
            for (MixinLayoutIndex.Candidate candidate : MixinLayoutIndex.candidates(targetName)) {
                if (!modId.equals(candidate.modId()) || !configNames.contains(candidate.configEntry())
                        || candidate.constantSelector()) {
                    continue;
                }
                if (!internalByDisplay.containsKey(candidate.mixinClass())) {
                    continue;
                }
                if (!SAFE_KINDS.contains(candidate.injectorKind())) {
                    continue;
                }
                String key = modId + "|" + candidate.mixinClass() + "|" + candidate.injectorName();
                if (MixinRelocatedCallEdge.isHandled(modId, candidate.mixinClass(), candidate.injectorName())
                        || isRetargetedByFile(key)) {
                    continue;
                }
                try {
                    Plan plan = planFor(host, targetName, candidate,
                            internalByDisplay.get(candidate.mixinClass()));
                    if (plan != null) {
                        byClass.computeIfAbsent(plan.internal(), k -> new ArrayList<>()).add(plan);
                    }
                } catch (Throwable t) {
                    refused++;
                }
            }
        }
        if (byClass.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, List<Plan>> entry : byClass.entrySet()) {
            String internal = entry.getKey();
            try {
                byte[] original = null;
                if (overlayRoot != null) {
                    Path shadow = overlayRoot.resolve(internal + ".class");
                    if (Files.isRegularFile(shadow)) {
                        original = Files.readAllBytes(shadow);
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
                for (Plan plan : entry.getValue()) {
                    if (apply(node, plan)) {
                        notes.add(plan.injectorName() + " " + plan.oldTarget() + " -> " + plan.newTarget());
                        publishHandled(plan.modId(), plan.mixinClass(), plan.injectorName());
                        Trace.info("mixin-anchor: REPAIRED " + plan.mixinClass() + "#"
                                + plan.injectorName() + " of " + plan.modId() + " [@At descriptor] "
                                + plan.oldTarget() + " -> " + plan.newTarget() + " -- "
                                + plan.reason());
                    }
                }
                if (notes.isEmpty()) {
                    continue;
                }
                ClassWriter writer = new ClassWriter(0);
                node.accept(writer);
                out.add(new Entry(internal + ".class", writer.toByteArray(),
                        String.join(", ", notes)));
            } catch (Throwable t) {
                Trace.warn("mixin-anchor: could not rewrite " + internal + " (" + t + ")");
            }
        }
        if (!out.isEmpty()) {
            Trace.info("mixin-anchor: repaired " + out.size() + " class(es) in " + modId
                    + ", refused/ignored " + refused + " candidate(s)");
        }
        return out;
    }

    // ------------------------------------------------------------------ one candidate

    private static Plan planFor(ClassNode host, String targetName,
            MixinLayoutIndex.Candidate candidate, String internal) {
        if (candidate.selectors().size() != 1 || candidate.ats().isEmpty()) {
            return null;
        }
        String selector = candidate.selectors().get(0).trim();
        if (selector.isEmpty()) {
            return null;
        }
        MethodNode selected;
        try {
            MixinLayoutAnalysis.OverloadChoice choice = MixinLayoutAnalysis.overloadChoice(host, selector);
            if (choice != null) {
                selected = choice.mixinPicks();
            } else {
                List<MethodNode> members = MixinLayoutAnalysis.selectors(host, selector);
                if (members.size() != 1) {
                    return null;
                }
                selected = members.get(0);
            }
        } catch (Throwable t) {
            return null;
        }
        if (selected == null) {
            return null;
        }
        if (MixinLayoutAnalysis.deadMemberSatisfiesAllAts(selected, candidate)) {
            return null; // already live; a working hook is never moved
        }
        List<String[]> rewrites = new ArrayList<>();
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null) {
                return null;
            }
            if (!"INVOKE".equals(at.kind()) && !"FIELD".equals(at.kind())) {
                return null;
            }
            boolean method = "INVOKE".equals(at.kind());
            String oldTarget = at.target();
            Anchor old = Anchor.parse(oldTarget, method);
            if (old == null) {
                return null;
            }
            if (occurrences(host, old, false) > 0) {
                // The named descriptor still exists somewhere: this is not a descriptor change.
                return null;
            }
            List<Anchor> alternatives = new ArrayList<>();
            for (MethodNode m : host.methods) {
                collectAlternatives(m, old, method, alternatives);
            }
            if (alternatives.size() != 1) {
                return null;
            }
            Anchor replacement = alternatives.get(0);
            if (occurrences(selected, old, false) != 0) {
                return null;
            }
            if (occurrences(selected, replacement, false) == 0) {
                return null;
            }
            String newTarget = replacement.render(method);
            if (!newTarget.equals(oldTarget)) {
                rewrites.add(new String[] {oldTarget, newTarget});
            }
        }
        if (rewrites.isEmpty()) {
            return null;
        }
        return new Plan(internal, candidate.modId(), candidate.mixinClass(), candidate.injectorName(), rewrites,
                "the @At's owner and member name are unchanged and appear exactly once with a different"
                        + " descriptor in the selected member " + selected.name + selected.desc
                        + "; the named descriptor no longer occurs in " + targetName);
    }

    /** Counts occurrences of an anchor in one method (or anywhere in the class). */
    private static int occurrences(Object scope, Anchor anchor, boolean className) {
        int count = 0;
        if (scope instanceof ClassNode host) {
            for (MethodNode m : host.methods) {
                count += occurrences(m, anchor, false);
            }
            return count;
        }
        MethodNode method = (MethodNode) scope;
        for (var insn : method.instructions) {
            if (anchor.matches(insn)) {
                count++;
            }
        }
        return count;
    }

    private static void collectAlternatives(MethodNode method, Anchor anchor, boolean methodKind,
            List<Anchor> out) {
        for (var insn : method.instructions) {
            Anchor alternative = Anchor.of(insn, methodKind, anchor);
            if (alternative != null && !out.contains(alternative)) {
                out.add(alternative);
            }
        }
    }

    // ------------------------------------------------------------------ apply

    private static boolean apply(ClassNode mixin, Plan plan) {
        MethodNode handler = null;
        for (MethodNode m : mixin.methods) {
            if (m.name.equals(plan.injectorName())) {
                handler = m;
                break;
            }
        }
        if (handler == null) {
            return false;
        }
        for (AnnotationNode annotation : injectorAnnotations(handler)) {
            if (!isSafe(annotation, handler)) {
                continue;
            }
            boolean changed = false;
            for (AnnotationNode at : ats(annotation)) {
                Object targetValue = MixinLayoutIndex.annotationValue(at, "target");
                if (!(targetValue instanceof String target)) {
                    continue;
                }
                for (String[] rewrite : plan.rewrites()) {
                    if (target.replaceAll("\\s", "").equals(rewrite[0].replaceAll("\\s", ""))) {
                        setValue(at, "target", rewrite[1]);
                        changed = true;
                    }
                }
            }
            if (changed) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSafe(AnnotationNode annotation, MethodNode handler) {
        String kind = MixinLayoutIndex.injectorKind(annotation.desc);
        if (kind == null || !SAFE_KINDS.contains(kind)) {
            return false;
        }
        if (!MODIFY_ARGS.equals(kind)) {
            return true;
        }
        // @ModifyArgs is safe only when the handler does not read the wrapped call's argument types.
        return ARGS_DESC.equals(handler.desc);
    }

    private static List<AnnotationNode> injectorAnnotations(MethodNode method) {
        List<AnnotationNode> out = new ArrayList<>();
        List<AnnotationNode> all = new ArrayList<>();
        if (method.visibleAnnotations != null) {
            all.addAll(method.visibleAnnotations);
        }
        if (method.invisibleAnnotations != null) {
            all.addAll(method.invisibleAnnotations);
        }
        for (AnnotationNode a : all) {
            if (MixinLayoutIndex.injectorKind(a.desc) != null) {
                out.add(a);
            }
        }
        return out;
    }

    private static List<AnnotationNode> ats(AnnotationNode injector) {
        return MixinLayoutIndex.annotationList(MixinLayoutIndex.annotationValue(injector, "at"));
    }

    private static void setValue(AnnotationNode annotation, String key, Object value) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (key.equals(annotation.values.get(i))) {
                annotation.values.set(i + 1, value);
                return;
            }
        }
        annotation.values.add(key);
        annotation.values.add(value);
    }

    private static boolean isRetargetedByFile(String key) {
        try {
            Path dir = GameDirectory.resolve();
            if (dir == null) {
                return false;
            }
            Path file = dir.resolve(".forbric").resolve(MixinRelocatedCallEdge.MIXIN_RETARGETED_FILE);
            if (!Files.isRegularFile(file)) {
                return false;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.trim().equals(key)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // a missing file means nothing was published
        }
        return false;
    }

    private static void publishHandled(String modId, String mixinClass, String injector) {
        try {
            Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            Path file = dir.resolve(".forbric").resolve(MixinRelocatedCallEdge.MIXIN_RETARGETED_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, modId + "|" + mixinClass + "|" + injector
                    + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-anchor: could not publish handled key (" + t + ")");
        }
    }

    // ------------------------------------------------------------------ records

    record Entry(String className, byte[] bytes, String note) {}

    private record Plan(String internal, String modId, String mixinClass, String injectorName,
            List<String[]> rewrites, String reason) {
        String oldTarget() {
            return rewrites.get(0)[0];
        }

        String newTarget() {
            return rewrites.get(0)[1];
        }
    }

    /** One instruction anchor: owner, name and descriptor. */
    private record Anchor(String owner, String name, String desc) {
        static Anchor parse(String target, boolean method) {
            if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
                return null;
            }
            String owner = target.substring(1, target.indexOf(';'));
            String rest = target.substring(target.indexOf(';') + 1);
            if (method) {
                int open = rest.indexOf('(');
                if (open < 0) {
                    return null;
                }
                return new Anchor(owner, rest.substring(0, open), rest.substring(open));
            }
            int colon = rest.indexOf(':');
            if (colon < 0) {
                return null;
            }
            return new Anchor(owner, rest.substring(0, colon), rest.substring(colon + 1));
        }

        static Anchor of(Object insn, boolean method, Anchor like) {
            if (method && insn instanceof MethodInsnNode call) {
                if (!call.owner.equals(like.owner()) || !call.name.equals(like.name())) {
                    return null;
                }
                return new Anchor(call.owner, call.name, call.desc);
            }
            if (!method && insn instanceof FieldInsnNode field) {
                if (!field.owner.equals(like.owner()) || !field.name.equals(like.name())) {
                    return null;
                }
                return new Anchor(field.owner, field.name, field.desc);
            }
            return null;
        }

        boolean matches(Object insn) {
            if (insn instanceof MethodInsnNode call) {
                return call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc);
            }
            if (insn instanceof FieldInsnNode field) {
                return field.owner.equals(owner) && field.name.equals(name) && field.desc.equals(desc);
            }
            return false;
        }

        String render(boolean method) {
            return "L" + owner + ";" + name + (method ? desc : ":" + desc);
        }
    }
}
