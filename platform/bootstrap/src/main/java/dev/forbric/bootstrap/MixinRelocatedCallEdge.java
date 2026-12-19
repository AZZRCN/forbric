package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Generic, package/call-edge based retarget of Fabric mixin annotations whose named call edge moved
 * between two shapes of the same NeoForge Minecraft class.
 *
 * <p>This is deliberately narrower than a general "find another method with a similar name"
 * heuristic. It only rewrites two shapes:
 *
 * <ol>
 *   <li><b>Owner subtype/supertype:</b> the declared {@code @At} call is
 *       {@code LOldOwner;name(desc)} and the deployed method contains one call with the same
 *       name/descriptor whose owner is a proper supertype of {@code OldOwner}. The receiver
 *       hierarchy makes the same virtual dispatch legal.</li>
 *   <li><b>Same-class unique relocation:</b> the declared call is absent from its selected
 *       method, but occurs in exactly one other method of the host class. The annotation's
 *       {@code method} is rewritten to that method when every non-infrastructure handler
 *       parameter is assignable from an argument of the new method. This is the generic
 *       GuiGraphicsExtractor.item/fakeItem-style relocation.</li>
 * </ol>
 *
 * <p>Everything else is left alone so {@link MixinHookDisable} can emit its named disable.
 * There is no mod id, pack id, mixin class name, or jar name branch anywhere in this file.
 */
final class MixinRelocatedCallEdge {

    static final String MIXIN_RETARGETED_FILE = "mixin-retargeted.txt";

    private static final Set<String> HANDLED = ConcurrentHashMap.newKeySet();
    private static final Set<String> PRESENT = ConcurrentHashMap.newKeySet();

    record Entry(String className, byte[] bytes, String note) {}

    private record Target(String owner, String name, String desc) {}

    private record CallSite(MethodNode method, MethodInsnNode call) {}

    private record Plan(String newAtTarget, String newMethodSelector, String oldDescription, String newDescription,
            String reason, Map<Integer, Integer> argumentMap) {}

    private MixinRelocatedCallEdge() {}

    static boolean isHandled(String modId, String mixinClass, String injector) {
        // This is the same-loader fast path used while building the current mod's overlay. The
        // file-backed path lives in MixinHookDisable, because that class can be loaded by a
        // different early-services class loader and because a stale file must not prevent this
        // launch from re-running the retarget pass.
        return HANDLED.contains(key(modId, mixinClass, injector));
    }

    private static String key(String modId, String mixinClass, String injector) {
        return modId + "|" + mixinClass + "|" + injector;
    }

    private static void publish(String key) {
        if (!HANDLED.add(key)) {
            return;
        }
        try {
            Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            Path file = dir.resolve(".forbric").resolve(MIXIN_RETARGETED_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, key + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-relocated-edge: could not publish handled key " + key + " (" + t + ")");
        }
    }

    /**
     * Builds shadowing mixed classes for one Fabric mod. Never throws: a retarget that cannot be
     * proved leaves the mod unchanged and lets the existing named-disable pass handle it.
     */
    static List<Entry> build(JarContents jar, String modId, List<String> configNames, String source,
            boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return out;
        }
        // writeOverlay runs before FabricModFileReader calls MixinLayoutIndex.index, so this pass
        // must ensure the index exists for the jar it is about to inspect. index() is idempotent.
        try {
            MixinLayoutIndex.index(jar, source == null ? "relocated-call-edge" : source, modId, configNames,
                    clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-relocated-edge: could not index " + modId + " (" + t + ")");
            return out;
        }
        GameClassSources.Source game;
        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            Trace.warn("mixin-relocated-edge: game class source unavailable: " + t);
            return out;
        }
        if (game == null) {
            Trace.warn("mixin-relocated-edge: game class source unavailable; no retargets");
            return out;
        }

        Map<String, ClassNode> mixinNodes = new HashMap<>();
        Map<String, byte[]> original = new HashMap<>();
        Map<String, Set<String>> notes = new LinkedHashMap<>();
        Set<String> changed = new LinkedHashSet<>();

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
                if (isHandled(modId, candidate.mixinClass(), candidate.injectorName())) {
                    continue;
                }
                MixinLayoutAnalysis.Detail detail;
                try {
                    detail = MixinLayoutAnalysis.analyse(host, candidate);
                } catch (Throwable t) {
                    continue;
                }
                if (detail.result() != MixinLayoutAnalysis.Result.NO_TARGET) {
                    continue;
                }
                Plan plan;
                try {
                    plan = plan(host, candidate, game);
                } catch (Throwable t) {
                    plan = null;
                }
                if (plan == null) {
                    Trace.info("mixin-relocated-edge: REFUSE " + candidate.mixinClass() + "#"
                            + candidate.injectorName() + " of " + modId + " -- no unique type-safe"
                            + " relocation for " + candidate.ats());
                    continue;
                }

                String internal = mixinInternal(jar, candidate.configEntry(), candidate.mixinClass());
                if (internal == null) {
                    continue;
                }
                ClassNode mixin = mixinNodes.get(internal);
                if (mixin == null) {
                    byte[] bytes;
                    try {
                        bytes = jar.readFile(internal + ".class");
                    } catch (IOException e) {
                        Trace.warn("mixin-relocated-edge: could not read " + internal + ".class from "
                                + modId + " (" + e + ")");
                        continue;
                    }
                    if (bytes == null) {
                        Trace.warn("mixin-relocated-edge: " + internal + ".class is not in " + modId);
                        continue;
                    }
                    original.put(internal, bytes);
                    mixin = new ClassNode();
                    new ClassReader(bytes).accept(mixin, 0);
                    mixinNodes.put(internal, mixin);
                }
                MethodNode handler = handler(mixin, candidate.injectorName(), candidate.injectorDesc());
                if (handler == null) {
                    continue;
                }
                AnnotationNode annotation = injectorAnnotation(handler, candidate);
                if (annotation == null) {
                    continue;
                }

                boolean edited;
                if (plan.newMethodSelector() != null) {
                    edited = rewriteMethod(annotation, candidate.selectors().get(0), plan.newMethodSelector());
                } else {
                    edited = rewriteAtTarget(annotation, candidate.ats().get(0).target(), plan.newAtTarget());
                }
                if (!edited) {
                    continue;
                }
                if (plan.argumentMap() != null && "ModifyArg".equals(candidate.injectorKind())) {
                    if (!rewriteModifyArgIndex(annotation, plan.argumentMap())) {
                        // The call edge was widened but the ModifiedArg index cannot be mapped
                        // unambiguously; leave the class untouched so the named-disable path wins.
                        continue;
                    }
                }
                changed.add(internal);
                notes.computeIfAbsent(internal, k -> new LinkedHashSet<>()).add(candidate.injectorName());
                String classHash = classHash(game, targetName);
                publish(key(modId, candidate.mixinClass(), candidate.injectorName()));
                Trace.info("FORBRIC_MIXIN_RETARGET " + candidate.mixinClass() + "#" + candidate.injectorName()
                        + " old=" + plan.oldDescription() + " -> new=" + plan.newDescription()
                        + " classHash=" + classHash + " reason=" + plan.reason());
            }
        }

        for (String internal : changed) {
            ClassNode node = mixinNodes.get(internal);
            ClassWriter writer = new ClassWriter(0);
            node.accept(writer);
            byte[] bytes = writer.toByteArray();
            Trace.info("mixin-relocated-edge: rewrote " + internal + " for the overlay (" + original.get(internal).length
                    + " -> " + bytes.length + " bytes), retargeted " + notes.get(internal));
            out.add(new Entry(internal + ".class", bytes,
                    "retargeted " + String.join(", ", notes.get(internal))));
        }
        return out;
    }

    private static Plan plan(ClassNode host, MixinLayoutIndex.Candidate candidate, GameClassSources.Source game) {
        if (candidate.selectors().size() != 1 || candidate.ats().size() != 1) {
            return null;
        }
        MixinLayoutIndex.AtSpec at = candidate.ats().get(0);
        if (!"INVOKE".equals(at.kind())) {
            return null;
        }
        Target target = parse(at.target());
        if (target == null) {
            return null;
        }
        List<MethodNode> selected = MixinLayoutAnalysis.selectors(host, candidate.selectors().get(0));
        if (selected.isEmpty()) {
            return null;
        }

        // (1) Owner subtype/supertype: a single same-name/same-descriptor call in the selected
        // method whose owner is a proper supertype of the annotation's owner. Requiring exactly one
        // call prevents an injection from silently moving to a second overload/branch.
        List<CallSite> ownerCalls = new ArrayList<>();
        for (MethodNode method : selected) {
            for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                    instruction = instruction.getNext()) {
                if (!(instruction instanceof MethodInsnNode call)) {
                    continue;
                }
                if (!call.name.equals(target.name()) || !call.desc.equals(target.desc())) {
                    continue;
                }
                if (isSubtype(game, target.owner(), call.owner) && !target.owner().equals(call.owner)) {
                    ownerCalls.add(new CallSite(method, call));
                }
            }
        }
        if (ownerCalls.size() == 1) {
            CallSite site = ownerCalls.get(0);
            if (!handlerAssignable(game, candidate.injectorDesc(), site.method())) {
                return null;
            }
            String newAt = "L" + site.call().owner + ";" + site.call().name + site.call().desc;
            return new Plan(newAt, null, at.target(), newAt,
                    "owner-subtype unique relocation; receiver hierarchy and handler parameters verified", null);
        }
        if (ownerCalls.size() > 1) {
            return null;
        }

        // (1b) Same owner/name but a widened descriptor at the same call site. NeoForge patches
        // sometimes insert an extra argument into an existing call, e.g.
        // GuiGraphicsExtractor.setTooltipForNextFrame(Font,List,Optional,int,int,Identifier)
        // -> (Font,List,Optional,ItemStack,int,int,Identifier). The old argument sequence must be an
        // ordered subsequence of the new one and the return type must stay identical.
        List<CallSite> widened = new ArrayList<>();
        for (MethodNode method : selected) {
            for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                    instruction = instruction.getNext()) {
                if (!(instruction instanceof MethodInsnNode call)) {
                    continue;
                }
                if (!call.owner.equals(target.owner()) || !call.name.equals(target.name())) {
                    continue;
                }
                if (descriptorWidened(target.desc(), call.desc)) {
                    widened.add(new CallSite(method, call));
                }
            }
        }
        if (widened.size() == 1) {
            CallSite site = widened.get(0);
            Map<Integer, Integer> mapping = descriptorArgumentMap(target.desc(), site.call().desc);
            if (mapping == null || !handlerAssignable(game, candidate.injectorDesc(), site.method(), site.call())) {
                return null;
            }
            // WrapOperation/Redirect handlers contain the invocation's argument list. If the host
            // inserted an argument (for example ItemStack) the handler signature must already cover
            // it; otherwise rewriting the @At target would only move an invalid signature to the new
            // call site. There is no safe slot rewrite for that shape here, so let the named-disable
            // path handle it.
            if (requiresInvocationArgs(candidate.injectorKind())
                    && !invocationArgsCovered(game, candidate.injectorDesc(), site.call())) {
                return null;
            }
            String newAt = "L" + site.call().owner + ";" + site.call().name + site.call().desc;
            String indexNote = candidate.injectorKind().equals("ModifyArg") ? " index mapping verified" : "";
            return new Plan(newAt, null, at.target(), newAt,
                    "same call site with widened descriptor; old argument sequence preserved in order"
                            + indexNote, mapping);
        }
        if (widened.size() > 1) {
            return null;
        }

        // (2) Same-class unique relocation: the exact call edge occurs in exactly one other method
        // of the host class. MixinLayoutAnalysis owns the uniqueness rule; we add the handler
        // parameter assignability gate before touching the annotation.
        String relocated = MixinHookDisable.singleHostMethodContaining(host, candidate);
        if (relocated == null) {
            return null;
        }
        int paren = relocated.indexOf('(');
        if (paren <= 0) {
            return null;
        }
        MethodNode newMethod = MixinLayoutAnalysis.method(host, relocated.substring(0, paren), relocated.substring(paren));
        if (newMethod == null || !handlerAssignable(game, candidate.injectorDesc(), newMethod)) {
            return null;
        }
        return new Plan(null, relocated, "method=" + candidate.selectors().get(0) + " at=" + at.target(),
                "method=" + relocated,
                "same-class unique relocated call edge; handler parameters assignable", null);
    }

    /** Maps each old argument index to its position in a descriptor that only inserted arguments. */
    private static Map<Integer, Integer> descriptorArgumentMap(String oldDesc, String newDesc) {
        Type[] oldArgs = Type.getArgumentTypes(oldDesc);
        Type[] newArgs = Type.getArgumentTypes(newDesc);
        if (!Type.getReturnType(oldDesc).equals(Type.getReturnType(newDesc))) {
            return null;
        }
        if (newArgs.length <= oldArgs.length) {
            return null;
        }
        List<int[]> matches = new ArrayList<>();
        findArgumentMappings(oldArgs, newArgs, 0, 0, new int[oldArgs.length], matches);
        if (matches.size() != 1) {
            // More than one placement of the same typed argument sequence is not safe to map,
            // especially for a ModifyArg index. Leave the hook for the named-disable path.
            return null;
        }
        Map<Integer, Integer> mapping = new LinkedHashMap<>();
        int[] match = matches.get(0);
        for (int i = 0; i < match.length; i++) {
            mapping.put(i, match[i]);
        }
        return mapping;
    }

    private static void findArgumentMappings(Type[] oldArgs, Type[] newArgs, int oldIndex, int newStart,
            int[] current, List<int[]> matches) {
        if (matches.size() > 1) return;
        if (oldIndex == oldArgs.length) {
            matches.add(current.clone());
            return;
        }
        for (int newIndex = newStart; newIndex < newArgs.length; newIndex++) {
            if (!oldArgs[oldIndex].equals(newArgs[newIndex])) continue;
            current[oldIndex] = newIndex;
            findArgumentMappings(oldArgs, newArgs, oldIndex + 1, newIndex + 1, current, matches);
            if (matches.size() > 1) return;
        }
    }

    private static boolean descriptorWidened(String oldDesc, String newDesc) {
        return descriptorArgumentMap(oldDesc, newDesc) != null;
    }

    private static boolean requiresInvocationArgs(String kind) {
        return "WrapOperation".equals(kind) || "WrapWithCondition".equals(kind) || "Redirect".equals(kind);
    }

    private static boolean invocationArgsCovered(GameClassSources.Source game, String handlerDesc,
            MethodInsnNode invocation) {
        Type[] handler = Type.getArgumentTypes(handlerDesc);
        Type[] call = Type.getArgumentTypes(invocation.desc);
        int h = 0;
        for (Type wanted : call) {
            boolean found = false;
            while (h < handler.length) {
                Type candidate = handler[h++];
                if (!infrastructure(candidate) && assignable(game, wanted, candidate)) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    private static boolean handlerAssignable(GameClassSources.Source game, String handlerDesc, MethodNode containing,
            MethodInsnNode invocation) {
        List<Type> candidates = new ArrayList<>();
        for (Type type : Type.getArgumentTypes(containing.desc)) candidates.add(type);
        for (Type type : Type.getArgumentTypes(invocation.desc)) candidates.add(type);
        for (Type parameter : Type.getArgumentTypes(handlerDesc)) {
            if (infrastructure(parameter)) continue;
            boolean found = false;
            for (Type candidate : candidates) {
                if (assignable(game, candidate, parameter)) { found = true; break; }
            }
            if (!found) return false;
        }
        return true;
    }

    private static boolean handlerAssignable(GameClassSources.Source game, String handlerDesc, MethodNode target) {
        for (Type parameter : Type.getArgumentTypes(handlerDesc)) {
            if (infrastructure(parameter)) {
                continue;
            }
            boolean found = false;
            for (Type argument : Type.getArgumentTypes(target.desc)) {
                if (assignable(game, argument, parameter)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private static boolean infrastructure(Type type) {
        if (type.getSort() != Type.OBJECT) {
            return false;
        }
        String name = type.getInternalName();
        return name.startsWith("org/spongepowered/asm/mixin/injection/callback/")
                || name.equals("com/llamalad7/mixinextras/injector/wrapoperation/Operation")
                || name.startsWith("com/llamalad7/mixinextras/sugar/ref/")
                || name.equals("com/llamalad7/mixinextras/sugar/Local");
    }

    private static boolean assignable(GameClassSources.Source game, Type actual, Type wanted) {
        if (actual.equals(wanted)) {
            return true;
        }
        if (actual.getSort() != Type.OBJECT || wanted.getSort() != Type.OBJECT) {
            return false;
        }
        String from = actual.getInternalName();
        String to = wanted.getInternalName();
        if ("java/lang/Object".equals(to)) {
            return true;
        }
        return isSubtype(game, from, to);
    }

    private static boolean isSubtype(GameClassSources.Source game, String from, String to) {
        if (from == null || to == null) {
            return false;
        }
        if (from.equals(to)) {
            return true;
        }
        Set<String> seen = new HashSet<>();
        return isSubtype(game, from, to, seen);
    }

    private static boolean isSubtype(GameClassSources.Source game, String from, String to, Set<String> seen) {
        if (!seen.add(from)) {
            return false;
        }
        ClassNode node;
        try {
            node = GameClassNodes.read(game, from.replace('/', '.'));
        } catch (Throwable t) {
            node = null;
        }
        if (node == null) {
            try {
                Class<?> a = Class.forName(from.replace('/', '.'), false, Thread.currentThread().getContextClassLoader());
                Class<?> b = Class.forName(to.replace('/', '.'), false, Thread.currentThread().getContextClassLoader());
                return b.isAssignableFrom(a);
            } catch (Throwable t) {
                return false;
            }
        }
        if (to.equals(node.superName) || (node.interfaces != null && node.interfaces.contains(to))) {
            return true;
        }
        if (node.superName != null && isSubtype(game, node.superName, to, seen)) {
            return true;
        }
        if (node.interfaces != null) {
            for (String iface : node.interfaces) {
                if (isSubtype(game, iface, to, seen)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Target parse(String target) {
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return null;
        }
        int semi = target.indexOf(';');
        int open = target.indexOf('(', semi + 1);
        if (open < 0) {
            return null;
        }
        return new Target(target.substring(1, semi), target.substring(semi + 1, open), target.substring(open));
    }

    private static MethodNode handler(ClassNode mixin, String name, String desc) {
        for (MethodNode method : mixin.methods) {
            if (method.name.equals(name) && (desc == null || method.desc.equals(desc))) {
                return method;
            }
        }
        return null;
    }

    private static String mixinInternal(JarContents jar, String configName, String mixinClass) {
        String prefix = "";
        byte[] configBytes;
        try {
            configBytes = jar.readFile(configName);
        } catch (IOException e) {
            return null;
        }
        if (configBytes != null) {
            Object parsed = Json.parse(new String(configBytes, StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> obj = (Map<String, Object>) map;
                String pkg = Json.optString(obj, "package");
                if (pkg != null && !pkg.isBlank()) {
                    prefix = pkg.replace('.', '/') + "/";
                }
            }
        }
        return prefix + mixinClass.replace('.', '/');
    }

    private static AnnotationNode injectorAnnotation(MethodNode handler, MixinLayoutIndex.Candidate candidate) {
        List<AnnotationNode> all = new ArrayList<>();
        if (handler.visibleAnnotations != null) {
            all.addAll(handler.visibleAnnotations);
        }
        if (handler.invisibleAnnotations != null) {
            all.addAll(handler.invisibleAnnotations);
        }
        for (AnnotationNode annotation : all) {
            if (!isInjector(annotation) || annotation.values == null) {
                continue;
            }
            for (int i = 0; i < annotation.values.size() - 1; i += 2) {
                if (!"method".equals(annotation.values.get(i))) {
                    continue;
                }
                for (String selector : candidate.selectors()) {
                    if (flatten(annotation.values.get(i + 1)).contains(selector)) {
                        return annotation;
                    }
                }
            }
        }
        return null;
    }

    private static boolean rewriteMethod(AnnotationNode annotation, String oldSelector, String newSelector) {
        boolean changed = false;
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (!"method".equals(annotation.values.get(i))) {
                continue;
            }
            Object value = annotation.values.get(i + 1);
            if (value instanceof String text) {
                if (text.equals(oldSelector)) {
                    annotation.values.set(i + 1, newSelector);
                    changed = true;
                }
            } else if (value instanceof List<?> list) {
                List<Object> replacement = new ArrayList<>();
                for (Object element : list) {
                    if (element instanceof String text && text.equals(oldSelector)) {
                        replacement.add(newSelector);
                        changed = true;
                    } else {
                        replacement.add(element);
                    }
                }
                if (changed) {
                    annotation.values.set(i + 1, replacement);
                }
            }
        }
        return changed;
    }

    private static boolean rewriteModifyArgIndex(AnnotationNode annotation, Map<Integer, Integer> mapping) {
        if (annotation.values == null) return false;
        Integer oldIndex = null;
        int valuePos = -1;
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if ("index".equals(annotation.values.get(i))) {
                Object value = annotation.values.get(i + 1);
                if (!(value instanceof Integer number)) return false;
                oldIndex = number;
                valuePos = i + 1;
                break;
            }
        }
        if (oldIndex == null) oldIndex = 0; // @ModifyArg's Mixin default
        Integer newIndex = mapping.get(oldIndex);
        if (newIndex == null) return false;
        if (valuePos >= 0) {
            annotation.values.set(valuePos, newIndex);
        } else if (!newIndex.equals(0)) {
            annotation.values.add("index");
            annotation.values.add(newIndex);
        }
        return true;
    }

    private static boolean rewriteAtTarget(AnnotationNode annotation, String oldTarget, String newTarget) {
        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (!"at".equals(annotation.values.get(i))) {
                continue;
            }
            if (rewriteAtNode(annotation.values.get(i + 1), oldTarget, newTarget)) {
                return true;
            }
        }
        return false;
    }

    private static boolean rewriteAtNode(Object value, String oldTarget, String newTarget) {
        if (value instanceof AnnotationNode annotation) {
            if (!"Lorg/spongepowered/asm/mixin/injection/At;".equals(annotation.desc) || annotation.values == null) {
                return false;
            }
            for (int i = 0; i < annotation.values.size() - 1; i += 2) {
                if ("target".equals(annotation.values.get(i)) && oldTarget.equals(annotation.values.get(i + 1))) {
                    annotation.values.set(i + 1, newTarget);
                    return true;
                }
            }
            return false;
        }
        if (value instanceof List<?> list) {
            for (Object element : list) {
                if (rewriteAtNode(element, oldTarget, newTarget)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isInjector(AnnotationNode annotation) {
        return annotation.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                || annotation.desc.startsWith("Lcom/llamalad7/mixinextras/injector/");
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

    private static String classHash(GameClassSources.Source game, String targetInternal) {
        try {
            byte[] bytes = readResource(game, targetInternal.replace('.', '/') + ".class");
            if (bytes == null) {
                return "unavailable";
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes)).toUpperCase();
        } catch (Throwable t) {
            return "unavailable";
        }
    }

    private static byte[] readResource(GameClassSources.Source source, String resource) {
        if (source == null || source.path() == null) {
            return null;
        }
        try {
            Path path = source.path();
            if (Files.isDirectory(path)) {
                Path file = path.resolve(resource);
                return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                ZipEntry entry = zip.getEntry(resource);
                if (entry == null) {
                    return null;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    return in.readAllBytes();
                }
            }
        } catch (IOException t) {
            return null;
        }
    }
}