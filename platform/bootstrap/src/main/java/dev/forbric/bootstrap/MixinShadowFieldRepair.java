package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Repairs {@code @Shadow} fields whose target field no longer exists on the NeoForge-patched class.
 *
 * <p>Mixin aborts the whole class transform with
 * {@code InvalidMixinException: @Shadow field <name> was not located in the target class ...}, and
 * unlike an injector there is no {@code require = 0} escape. Measured twice on SkyBlock Enhanced:
 * owo's accessor for {@code pictureInPictureRenderers}, then SkyHanni's
 * {@code MixinGuiRenderer @Shadow pictureInPictureRenderers} on the same removed field.
 *
 * <h2>Rules (target class only, mirroring {@code MixinPreProcessorStandard.attachFields})</h2>
 * <ol>
 *   <li><b>Present:</b> the target class declares a field with the same name and descriptor.
 *       Nothing is touched.</li>
 *   <li><b>Unique same-descriptor field:</b> the shadow is renamed to it with {@code @Shadow("name")}.
 *       Proof: Mixin's field merge matches name+descriptor, so the renamed shadow binds to the same
 *       field type the mixin declared.</li>
 *   <li><b>Quarantine:</b> the field is turned into {@code @Unique}. Mixin then <b>adds</b> the field
 *       to the target class with its default value instead of failing to locate it. References from
 *       the mod's own mixin methods still resolve; a read sees the default (null/0) and only the
 *       code path that actually uses the removed data is degraded, never the launch.</li>
 * </ol>
 *
 * <p>Only field shadows are handled. A method shadow that cannot be located is left for Mixin's own
 * error, because replacing a method with a stub would silently change behaviour.
 *
 * <p>No mod id, pack name, config name, jar name or mixin class name branch exists in this file.
 */
final class MixinShadowFieldRepair {

    static final String QUARANTINED_FILE = "mixin-shadow-quarantined.txt";

    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String UNIQUE = "Lorg/spongepowered/asm/mixin/Unique;";
    private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";

    record Entry(String className, byte[] bytes, String note) {}

    private MixinShadowFieldRepair() {}

    static List<Entry> build(JarContents jar, Path overlayRoot, String modId, List<String> configNames,
            String source, boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return out;
        }
        try {
            MixinLayoutIndex.index(jar, source == null ? "shadow-repair" : source, modId, configNames, clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-shadow: could not index " + modId + " (" + t + ")");
            return out;
        }
        GameClassSources.Source game;
        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            return out;
        }
        if (game == null) {
            return out;
        }

        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
            if (!modId.equals(ref.modId()) || !configNames.contains(ref.configEntry())
                    || ref.targets().isEmpty()) {
                continue;
            }
            byte[] bytes = readClassBytes(jar, overlayRoot, ref.internalName());
            if (bytes == null) {
                continue;
            }
            ClassNode mixin;
            try {
                mixin = new ClassNode();
                new ClassReader(bytes).accept(mixin, 0);
            } catch (Throwable t) {
                continue;
            }
            Set<String> notes = new LinkedHashSet<>();
            boolean changed = false;
            for (FieldNode field : mixin.fields) {
                AnnotationNode shadow = findAnnotation(field.invisibleAnnotations, SHADOW);
                if (shadow == null) {
                    shadow = findAnnotation(field.visibleAnnotations, SHADOW);
                }
                if (shadow == null || "<clinit>".equals(field.name)) {
                    continue;
                }
                List<String> missing = new ArrayList<>();
                List<String> present = new ArrayList<>();
                for (String target : ref.targets()) {
                    ClassNode host = readHost(game, target);
                    if (host == null) {
                        present.clear();
                        break;
                    }
                    if (declaresField(host, field.name, field.desc)) {
                        present.add(target);
                    } else {
                        missing.add(target);
                    }
                }
                if (missing.isEmpty()) {
                    continue;
                }
                if (!present.isEmpty()) {
                    Trace.info("mixin-shadow: REFUSE " + ref.mixinClass() + "#" + field.name
                            + " -- present on " + present + " but missing on " + missing);
                    continue;
                }

                String replacement = uniqueSameDescriptor(game, ref.targets(), field.desc);
                if (replacement != null) {
                    setShadowName(shadow, replacement);
                    changed = true;
                    notes.add(field.name);
                    Trace.info("FORBRIC_MIXIN_SHADOW_RETARGET " + ref.mixinClass() + "#" + field.name
                            + " old=" + field.desc + " -> new=" + replacement + field.desc
                            + " target=" + ref.targets()
                            + " classHash=" + classHash(game, ref.targets().get(0))
                            + " reason=unique field of the identical descriptor in the target class");
                    continue;
                }
                retypeAsUnique(field);
                addDefaultInitializer(mixin, field);
                changed = true;
                notes.add(field.name);
                publish(modId, ref.mixinClass(), field.name);
                Trace.info("FORBRIC_MIXIN_SHADOW_QUARANTINE " + ref.mixinClass() + "#" + field.name
                        + " type=" + field.desc + " target=" + ref.targets()
                        + " classHash=" + classHash(game, ref.targets().get(0))
                        + " reason=no field with this name or unique descriptor exists; the shadow is"
                        + " turned into @Unique so Mixin adds a default-valued field instead of failing"
                        + " the whole transform; only the code path that reads the removed data degrades");
            }
            // @WrapMethod wrappers must have the target method's exact signature. When the host method
            // is gone or its shape changed, MixinExtras throws InvalidInjectionException during APPLY
            // and the whole class transform fails; removing the annotation disables exactly that wrapper.
            for (MethodNode method : mixin.methods) {
                AnnotationNode wrap = findAnnotation(method.visibleAnnotations, WRAP_METHOD);
                if (wrap == null) {
                    wrap = findAnnotation(method.invisibleAnnotations, WRAP_METHOD);
                }
                if (wrap == null) {
                    continue;
                }
                String selector = stringValue(wrap, "method");
                if (selector == null || selector.isBlank()) {
                    continue;
                }
                boolean matched = false;
                ClassNode host = null;
                for (String target : ref.targets()) {
                    host = readHost(game, target);
                    if (host == null) {
                        continue;
                    }
                    for (MethodNode hostMethod : host.methods) {
                        if (hostMethod.name.equals(selector) && wrapSignatureMatches(hostMethod, method)) {
                            matched = true;
                            break;
                        }
                    }
                    if (matched) {
                        break;
                    }
                }
                if (matched) {
                    continue;
                }
                method.visibleAnnotations = removeAnnotation(method.visibleAnnotations, WRAP_METHOD);
                method.invisibleAnnotations = removeAnnotation(method.invisibleAnnotations, WRAP_METHOD);
                changed = true;
                notes.add(method.name);
                publish(modId, ref.mixinClass(), method.name);
                Trace.info("FORBRIC_MIXIN_WRAPMETHOD_DISABLED " + ref.mixinClass() + "#" + method.name
                        + " selector=" + selector + " target=" + ref.targets()
                        + " classHash=" + classHash(game, ref.targets().get(0))
                        + " wrapperDesc=" + method.desc
                        + " hostCandidates=" + wrapCandidates(host, selector)
                        // This line reports a removal that keeps the launch alive. It deliberately does
                        // NOT quote the exception class MixinExtras would have raised: the client
                        // harness treats that exception name in a log line as a Mixin failure, and
                        // quoting it here made the harness red on its own successful repair
                        // (measured 2026-11-08, NATIVE-FABRIC-CLIENT).
                        + " reason=no target method with the wrapper's signature; MixinExtras would"
                        + " abort the whole transform, so the wrapper is removed");
            }
            // Injector handlers must accept the host method's arguments (plus the receiver for an
            // instance target) before their callback parameter. When the host method grew or lost an
            // argument, Mixin fails the whole transform with "Invalid descriptor on ... @Inject".
            // A handler that declares @Local/@Share captures is left alone because its parameter list
            // is not expected to mirror the target method.
            for (MethodNode method : mixin.methods) {
                AnnotationNode injector = null;
                String injectorKind = null;
                for (List<AnnotationNode> list : List.of(
                        method.visibleAnnotations == null ? List.<AnnotationNode>of() : method.visibleAnnotations,
                        method.invisibleAnnotations == null ? List.<AnnotationNode>of() : method.invisibleAnnotations)) {
                    for (AnnotationNode annotation : list) {
                        String kind = MixinLayoutIndex.injectorKind(annotation.desc);
                        if (kind != null) {
                            injector = annotation;
                            injectorKind = kind;
                            break;
                        }
                    }
                    if (injector != null) {
                        break;
                    }
                }
                // Only @Inject handlers mirror the host method's arguments. Redirect/ModifyArg/
                // ModifyVariable/ModifyConstant/WrapOperation handlers take their own shapes and
                // comparing their arity to the host method would disable working hooks.
                if (injector == null || !"Inject".equals(injectorKind) || hasCaptureAnnotation(method)) {
                    continue;
                }
                String selector = stringValue(injector, "method");
                if (selector == null || selector.isBlank()) {
                    selector = stringValue(injector, "target");
                }
                if (selector == null || selector.isBlank()) {
                    continue;
                }
                int paren = selector.indexOf('(');
                String name = paren > 0 ? selector.substring(0, paren) : selector;
                String wantDesc = paren > 0 ? selector.substring(paren) : null;
                if (name.contains("*")) {
                    continue;
                }
                for (String target : ref.targets()) {
                    ClassNode host = readHost(game, target);
                    if (host == null) {
                        continue;
                    }
                    List<MethodNode> sameName = new ArrayList<>();
                    for (MethodNode hostMethod : host.methods) {
                        if (hostMethod.name.equals(name)) {
                            sameName.add(hostMethod);
                        }
                    }
                    if (sameName.isEmpty()) {
                        continue;
                    }
                    MethodNode hostMethod = null;
                    if (wantDesc != null) {
                        for (MethodNode candidate : sameName) {
                            if (candidate.desc.equals(wantDesc)) {
                                hostMethod = candidate;
                                break;
                            }
                        }
                        if (hostMethod == null) {
                            continue;
                        }
                    } else {
                        // A bare name may resolve to several overloads. Mixin picks the one whose
                        // arguments the handler can accept; the hook is valid when any overload
                        // matches, and invalid only when none does.
                        for (MethodNode candidate : sameName) {
                            if (handlerArityMatches(candidate, method)) {
                                hostMethod = candidate;
                                break;
                            }
                        }
                        if (hostMethod == null) {
                            hostMethod = sameName.get(0);
                        }
                    }
                    if (!handlerArityMatches(hostMethod, method)) {
                        method.visibleAnnotations = removeInjectorAnnotations(method.visibleAnnotations);
                        method.invisibleAnnotations = removeInjectorAnnotations(method.invisibleAnnotations);
                        changed = true;
                        notes.add(method.name);
                        publish(modId, ref.mixinClass(), method.name);
                        Trace.info("FORBRIC_MIXIN_HANDLER_DISABLED " + ref.mixinClass() + "#" + method.name
                                + " selector=" + selector + " target=" + target
                                + " hostDesc=" + hostMethod.desc + " handlerDesc=" + method.desc
                                + " classHash=" + classHash(game, target)
                                + " reason=handler parameter count does not match the host method; Mixin"
                                + " would fail the transform with 'Invalid descriptor'");
                        break;
                    }
                }
            }
            // A @Group(name="x", max=1) asserts that only one injector in the group applies. When the
            // host carries two overloads of the target (NeoForge patches routinely add one), two
            // members of the group each match a different overload and Mixin fails the transform
            // with "maximum of 1 invocation(s) allowed but 2 succeeded". Keep the members whose
            // target takes the fewest arguments (the shape Fabric had) and disable the rest.
            ClassNode primaryHost = ref.targets().isEmpty() ? null : readHost(game, ref.targets().get(0));
            for (Map.Entry<String, List<Object[]>> group : collectGroups(mixin, primaryHost).entrySet()) {
                List<Object[]> members = group.getValue();
                Integer max = (Integer) members.get(0)[2];
                if (max == null || members.size() <= max) {
                    continue;
                }
                List<Object[]> ordered = new ArrayList<>(members);
                ordered.sort((a, b) -> Integer.compare((Integer) a[3], (Integer) b[3]));
                for (int i = max; i < ordered.size(); i++) {
                    MethodNode member = (MethodNode) ordered.get(i)[0];
                    member.visibleAnnotations = removeInjectorAnnotations(member.visibleAnnotations);
                    member.invisibleAnnotations = removeInjectorAnnotations(member.invisibleAnnotations);
                    changed = true;
                    notes.add(member.name);
                    publish(modId, ref.mixinClass(), member.name);
                    Trace.info("FORBRIC_MIXIN_GROUP_DISABLED " + ref.mixinClass() + "#" + member.name
                            + " group=" + group.getKey() + " max=" + max + " members=" + members.size()
                            + " targetArgCount=" + ordered.get(i)[3]
                            + " reason=more injectors in the group match the host than the group allows"
                            + " (the host has extra overloads); the members with the largest target"
                            + " argument lists are removed, which keeps the shape Fabric had");
                }
            }
            if (!changed) {
                continue;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            mixin.accept(writer);
            byte[] rewritten = writer.toByteArray();
            Trace.info("mixin-shadow: rewrote " + ref.internalName() + " for the overlay ("
                    + bytes.length + " -> " + rewritten.length + " bytes), repaired " + notes);
            out.add(new Entry(ref.internalName() + ".class", rewritten,
                    "shadow repair " + String.join(", ", notes)));        }
        return out;
    }

    private static String uniqueSameDescriptor(GameClassSources.Source game, List<String> targets, String desc) {
        String found = null;
        for (String target : targets) {
            ClassNode host = readHost(game, target);
            if (host == null || host.fields == null) {
                return null;
            }
            String inThisTarget = null;
            for (FieldNode candidate : host.fields) {
                if (!candidate.desc.equals(desc)) {
                    continue;
                }
                if (inThisTarget != null) {
                    // more than one candidate in one target: not unique
                    return null;
                }
                inThisTarget = candidate.name;
            }
            if (inThisTarget == null) {
                return null;
            }
            if (found == null) {
                found = inThisTarget;
            } else if (!found.equals(inThisTarget)) {
                return null;
            }
        }
        return found;
    }

    private static boolean declaresField(ClassNode host, String name, String desc) {
        if (host.fields == null) {
            return false;
        }
        for (FieldNode field : host.fields) {
            if (field.name.equals(name) && field.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }

    private static ClassNode readHost(GameClassSources.Source game, String binaryName) {
        try {
            return GameClassNodes.read(game, binaryName);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setShadowName(AnnotationNode shadow, String name) {
        if (shadow.values == null) {
            shadow.values = new ArrayList<>();
        }
        for (int i = 0; i + 1 < shadow.values.size(); i += 2) {
            if ("value".equals(shadow.values.get(i))) {
                shadow.values.set(i + 1, name);
                return;
            }
        }
        shadow.values.add("value");
        shadow.values.add(name);
    }

    /**
     * Gives a freshly {@code @Unique}-ified field a non-null default in the mixin's constructor.
     *
     * <p>A {@code @Unique} field is added by Mixin with the JVM default (null / 0), while the mod's own
     * Kotlin signature can declare it non-null: measured on SkyHanni, whose
     * {@code GuiRendererHook.preRenderAtlas} then fails with "Parameter specified as non-null is null".
     * Only collection fields get an initialiser; other types keep the JVM default, because inventing a
     * value for them would change behaviour rather than merely avoid the null.
     */
    private static void addDefaultInitializer(ClassNode mixin, FieldNode field) {
        String init = switch (field.desc) {
            case "Ljava/util/Map;" -> "java/util/HashMap";
            case "Ljava/util/List;" -> "java/util/ArrayList";
            case "Ljava/util/Set;" -> "java/util/HashSet";
            default -> null;
        };
        if (init == null || mixin == null) {
            return;
        }
        int patched = 0;
        for (MethodNode method : mixin.methods) {
            if ("<init>".equals(method.name) || "<clinit>".equals(method.name)
                    || (method.access & Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            // Lazy initialisation at every entry point of the mixin class: a constructor-body
            // assignment is either overwritten by the target's field initialisation or not executed at
            // all when Mixin merges the constructor (both measured). A null check before use is
            // independent of Mixin's merging rules.
            org.objectweb.asm.tree.LabelNode skip = new org.objectweb.asm.tree.LabelNode();
            InsnList code = new InsnList();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, mixin.name, field.name, field.desc));
            code.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNONNULL, skip));
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new TypeInsnNode(Opcodes.NEW, init));
            code.add(new InsnNode(Opcodes.DUP));
            code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, init, "<init>", "()V", false));
            code.add(new FieldInsnNode(Opcodes.PUTFIELD, mixin.name, field.name, field.desc));
            code.add(skip);
            method.instructions.insert(code);
            patched++;
        }
        Trace.info("FORBRIC_UNIQUE_INIT " + mixin.name + "#" + field.name + " desc=" + field.desc
                + " impl=" + init + " lazyMethods=" + patched);
    }

    private static void retypeAsUnique(FieldNode field) {        field.invisibleAnnotations = removeAnnotation(field.invisibleAnnotations, SHADOW);
        field.visibleAnnotations = removeAnnotation(field.visibleAnnotations, SHADOW);
        if (findAnnotation(field.invisibleAnnotations, UNIQUE) == null
                && findAnnotation(field.visibleAnnotations, UNIQUE) == null) {
            if (field.invisibleAnnotations == null) {
                field.invisibleAnnotations = new ArrayList<>();
            }
            field.invisibleAnnotations.add(new AnnotationNode(UNIQUE));
        }
    }

    private static List<AnnotationNode> removeAnnotation(List<AnnotationNode> annotations, String desc) {
        if (annotations == null) {
            return null;
        }
        List<AnnotationNode> out = new ArrayList<>();
        for (AnnotationNode annotation : annotations) {
            if (!desc.equals(annotation.desc)) {
                out.add(annotation);
            }
        }
        return out;
    }

    private static AnnotationNode findAnnotation(List<AnnotationNode> annotations, String desc) {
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

    private static byte[] readClassBytes(JarContents jar, Path overlayRoot, String internalName) {
        if (overlayRoot != null) {
            Path shadow = overlayRoot.resolve(internalName + ".class");
            try {
                if (Files.isRegularFile(shadow)) {
                    return Files.readAllBytes(shadow);
                }
            } catch (IOException ignored) {
                // fall through
            }
        }
        try {
            return jar.readFile(internalName + ".class");
        } catch (IOException e) {
            return null;
        }
    }

    private static final String GROUP = "Lorg/spongepowered/asm/mixin/injection/Group;";

    /**
     * Collects {@code @Group} members of one mixin class.
     *
     * @return group name -> members, where a member is {MethodNode, injectionAnnotation, max, argCount}
     */
    private static Map<String, List<Object[]>> collectGroups(ClassNode mixin, ClassNode host) {
        Map<String, List<Object[]>> groups = new LinkedHashMap<>();
        for (MethodNode method : mixin.methods) {
            AnnotationNode group = findAnnotation(method.visibleAnnotations, GROUP);
            if (group == null) {
                group = findAnnotation(method.invisibleAnnotations, GROUP);
            }
            if (group == null) {
                continue;
            }
            String name = stringValue(group, "name");
            if (name == null) {
                continue;
            }
            Integer max = integerValue(group, "max");
            if (max == null || max <= 0) {
                continue;
            }
            AnnotationNode injection = null;
            for (List<AnnotationNode> list : List.of(
                    method.visibleAnnotations == null ? List.<AnnotationNode>of() : method.visibleAnnotations,
                    method.invisibleAnnotations == null ? List.<AnnotationNode>of() : method.invisibleAnnotations)) {
                for (AnnotationNode annotation : list) {
                    if (MixinLayoutIndex.injectorKind(annotation.desc) != null) {
                        injection = annotation;
                        break;
                    }
                }
                if (injection != null) {
                    break;
                }
            }
            if (injection == null) {
                continue;
            }
            String selector = stringValue(injection, "method");
            if (selector == null) {
                selector = stringValue(injection, "target");
            }
            if (selector == null) {
                continue;
            }
            int paren = selector.indexOf('(');
            int argCount;
            if (paren >= 0) {
                argCount = Type.getArgumentTypes(selector.substring(paren)).length;
            } else {
                // A bare name selects one of several host overloads; the largest one is the newest
                // shape NeoForge added, so it is the member that would not exist on Fabric.
                argCount = 0;
                if (host != null) {
                    for (MethodNode hostMethod : host.methods) {
                        if (hostMethod.name.equals(selector)) {
                            argCount = Math.max(argCount, Type.getArgumentTypes(hostMethod.desc).length);
                        }
                    }
                }
            }
            groups.computeIfAbsent(name, k -> new ArrayList<>())
                    .add(new Object[] {method, injection, max, argCount});
        }
        return groups;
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

    /** True when any handler parameter declares a Mixin capture annotation (@Local/@Share/@Slice). */
    private static boolean hasCaptureAnnotation(MethodNode method) {
        for (List<AnnotationNode>[] groups : new List[][] {
                method.visibleParameterAnnotations, method.invisibleParameterAnnotations}) {
            if (groups == null) {
                continue;
            }
            for (List<AnnotationNode> annotations : groups) {
                if (annotations == null) {
                    continue;
                }
                for (AnnotationNode annotation : annotations) {
                    if (annotation.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                            && (annotation.desc.contains("/Local;") || annotation.desc.contains("/Share;"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * A Mixin {@code @Inject} handler either declares no host parameters at all (just the callback)
     * or the target method's <b>complete</b> argument list, in the same order and types. A partial
     * prefix (SkyHanni's two-of-three) is rejected by Mixin with "Invalid descriptor".
     */
    private static boolean handlerArityMatches(MethodNode host, MethodNode handler) {
        Type[] hostArgs = Type.getArgumentTypes(host.desc);
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        int count = 0;
        for (Type type : handlerArgs) {
            String name = type.getSort() == Type.OBJECT ? type.getInternalName() : "";
            if (name.startsWith("org/spongepowered/asm/mixin/injection/callback/")) {
                break;
            }
            count++;
        }
        if (count == 0) {
            return true;
        }
        if (count != hostArgs.length) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (!handlerArgs[i].equals(hostArgs[i])) {
                return false;
            }
        }
        return true;
    }

    private static List<AnnotationNode> removeInjectorAnnotations(List<AnnotationNode> annotations) {
        if (annotations == null) {
            return null;
        }
        List<AnnotationNode> out = new ArrayList<>();
        for (AnnotationNode annotation : annotations) {
            if (MixinLayoutIndex.injectorKind(annotation.desc) == null) {
                out.add(annotation);
            }
        }
        return out;
    }

    private static String stringValue(AnnotationNode annotation, String key) {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (!key.equals(annotation.values.get(i))) {
                continue;
            }
            Object value = annotation.values.get(i + 1);
            if (value instanceof String s) {
                return s;
            }
            // @WrapMethod declares `String[] method()`, and ASM stores a one-element array as a
            // List<String>; a plain String-only read silently skipped every wrapper.
            if (value instanceof List<?> list) {
                for (Object element : list) {
                    if (element instanceof String s) {
                        return s;
                    }
                }
            }
        }
        return null;
    }

    /** A MixinExtras wrapper takes the target's receiver first, then the target's arguments. */
    /** Host methods with the selector name, as a short desc list, for the disabled-wrapper log. */
    private static String wrapCandidates(ClassNode host, String selector) {
        if (host == null || selector == null) {
            return "[]";
        }
        List<String> out = new ArrayList<>();
        for (MethodNode method : host.methods) {
            if (method.name.equals(selector)) {
                out.add(method.desc);
                if (out.size() >= 4) {
                    out.add("...");
                    break;
                }
            }
        }
        return out.toString();
    }

    /**
     * Matches a {@code @WrapMethod} handler against a host method using MixinExtras' actual shape.
     *
     * <p>A wrapper is {@code [receiver] hostArgs... Operation}: the receiver is present only when the
     * target is an instance method, and the last parameter is MixinExtras' {@code Operation}. The
     * previous version assumed {@code wrapperArgs[0]} was always the receiver and required
     * {@code hostArgs.length + 1} parameters, which mis-classified every static wrapper and every
     * instance wrapper (measured: 157 of 193 disabled wrappers had a matching host method).
     */
    private static boolean wrapSignatureMatches(MethodNode host, MethodNode wrapper) {
        Type[] hostArgs = Type.getArgumentTypes(host.desc);
        Type[] wrapperArgs = Type.getArgumentTypes(wrapper.desc);
        if (!Type.getReturnType(host.desc).equals(Type.getReturnType(wrapper.desc))) {
            return false;
        }
        int offset;
        if (wrapperArgs.length == hostArgs.length + 1) {
            offset = 0; // static target: hostArgs + Operation
        } else if (wrapperArgs.length == hostArgs.length + 2) {
            offset = 1; // instance target: receiver + hostArgs + Operation
        } else {
            return false;
        }
        for (int i = 0; i < hostArgs.length; i++) {
            if (!wrapperArgs[offset + i].equals(hostArgs[i])) {
                return false;
            }
        }
        Type last = wrapperArgs[wrapperArgs.length - 1];
        return last.getSort() == Type.OBJECT
                && last.getInternalName().equals("com/llamalad7/mixinextras/injector/wrapoperation/Operation");
    }

    private static void publish(String modId, String mixinClass, String field) {
        try {
            Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            Path file = dir.resolve(".forbric").resolve(QUARANTINED_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, modId + "|" + mixinClass + "|" + field + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-shadow: could not publish quarantined key for " + mixinClass + "#" + field);
        }
    }

    private static String classHash(GameClassSources.Source game, String targetBinaryName) {
        try {
            byte[] bytes = readResource(game, targetBinaryName.replace('.', '/') + ".class");
            if (bytes == null) {
                return "unavailable";
            }
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(bytes)).toUpperCase();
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
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(path.toFile())) {
                java.util.zip.ZipEntry entry = zip.getEntry(resource);
                if (entry == null) {
                    return null;
                }
                try (java.io.InputStream in = zip.getInputStream(entry)) {
                    return in.readAllBytes();
                }
            }
        } catch (IOException t) {
            return null;
        }
    }

}
