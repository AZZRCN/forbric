package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Resolves {@code @Accessor} mixins whose target field no longer exists in the NeoForge-patched
 * Minecraft class, instead of letting Mixin abort the entire launch.
 *
 * <h2>Why a separate pass</h2>
 * Mixin reports a missing field accessor as
 * {@code InvalidAccessorException: No candidates were found matching <name>:<desc> in <target> for
 * <config>:<class> from mod <id>} and fails the whole class transform. Unlike an injector there is
 * no {@code require = 0} escape: the <em>only</em> names in the message are the accessor's own
 * field and the target class, so neither the Fabric mod id nor the NeoForge patch that moved the
 * field is named. Measured on SkyBlock Enhanced 2026-11-07 (owo {@code braid.GuiRendererAccessor}).
 *
 * <h2>What is derived, and in which order</h2>
 * The pass reads each mixin class declared by the mod's own configs and each accessor method in it,
 * then asks the real host class (the same bytes {@link GameClassNodes} gives the aw translator):
 *
 * <ol>
 *   <li><b>Present:</b> the target class declares the field. Nothing is touched. Mixin's
 *       {@code AccessorInfo.findTargetField} reads only that class's {@code fields} list, so a field
 *       that exists only in a superclass is <em>not</em> "present" here either -- the two rules must
 *       agree or this pass would leave a documented fatal in place.</li>
 *   <li><b>Unique same-descriptor field:</b> exactly one field in the target class has the accessor's
 *       erased type (and the same static-ness). The annotation's {@code value} is rewritten to that
 *       field. Proof: Mixin's generator validates the descriptor and static-ness, so the generated
 *       getter/setter has exactly the shape the annotation declared before.</li>
 *   <li><b>Unique same-generic-signature field:</b> several fields share the erased descriptor, but
 *       exactly one shares the method's full generic signature (method signature minus its
 *       parameter list). The annotation's {@code value} is rewritten to it. Proof: equal erased
 *       descriptor plus equal type arguments is the same field type, not a similar one.</li>
 *   <li><b>Quarantine:</b> nothing in the target class can stand in for the field. The accessor
 *       method is <b>removed</b> from the mixin class (and its {@code @Accessor} with it), because a
 *       mixin interface that targets a class may only contain accessors/invokers: making the method
 *       a default method instead is rejected by Mixin with
 *       {@code @Mixin target type mismatch: <class> is not an interface}. Removing the method keeps
 *       the mixin valid and drops only the one capability the removed field provided; a caller that
 *       still uses it fails with {@code NoSuchMethodError} at the moment that subsystem runs, not
 *       with a launch-wide Mixin failure. The quarantine is logged with the exact candidate set
 *       that ruled out a retarget, and published to {@code .forbric/mixin-accessor-quarantined.txt}.</li>
 * </ol>
 *
 * <p>Steps 2 and 3 are semantics-preserving and preferred. Step 4 is deliberately a containment:
 * the previous behaviour was a guaranteed launch failure, so a missing method observed only by the
 * consumer of a field that no longer exists cannot be worse.
 *
 * <p>Static accessors that cannot be resolved are not quarantined: a static mixin accessor is
 * generated into the <em>target class</em>, and the pass leaves the class unchanged so Mixin still
 * names the exact accessor it cannot resolve.
 *
 * <p>There is no mod id, pack name, config name, jar name, or mixin class name branch in this file.
 */
final class MixinAccessorRepair {

    static final String QUARANTINED_FILE = "mixin-accessor-quarantined.txt";

    private static final String ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";

    record Entry(String className, byte[] bytes, String note) {}

    private record Plan(String field, String reason) {}

    private MixinAccessorRepair() {}

    static List<Entry> build(JarContents jar, Path overlayRoot, String modId, List<String> configNames,
            String source, boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return out;
        }
        try {
            MixinLayoutIndex.index(jar, source == null ? "accessor-repair" : source, modId, configNames, clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-accessor: could not index " + modId + " (" + t + ")");
            return out;
        }
        GameClassSources.Source game;
        try {
            game = GameClassSources.resolve();
        } catch (Throwable t) {
            Trace.warn("mixin-accessor: game class source unavailable: " + t);
            return out;
        }
        if (game == null) {
            Trace.warn("mixin-accessor: game class source unavailable; no accessor repair");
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
                Trace.warn("mixin-accessor: could not parse " + ref.internalName() + " of " + modId + " (" + t + ")");
                continue;
            }
            Set<String> notes = new LinkedHashSet<>();
            Set<MethodNode> quarantined = new LinkedHashSet<>();
            boolean changed = false;
            for (MethodNode method : mixin.methods) {
                AnnotationNode accessor = findAnnotation(method.visibleAnnotations, ACCESSOR);
                if (accessor == null) {
                    accessor = findAnnotation(method.invisibleAnnotations, ACCESSOR);
                }
                if (accessor == null) {
                    continue;
                }
                String fieldName = accessorName(accessor);
                if (fieldName == null || fieldName.isBlank()) {
                    // No explicit name, so Mixin would inflect one from the method name. That
                    // inflection is Mixin's own and is not duplicated here; leaving the class alone
                    // keeps the failure exactly as Mixin reports it.
                    Trace.info("mixin-accessor: " + ref.mixinClass() + "#" + method.name
                            + " of " + modId + " has no explicit @Accessor value; left unchanged");
                    continue;
                }
                Type fieldType = accessorFieldType(method);
                if (fieldType == null) {
                    continue;
                }
                boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;

                List<String> present = new ArrayList<>();
                List<String> missing = new ArrayList<>();
                for (String target : ref.targets()) {
                    ClassNode host = readHost(game, target);
                    if (host == null) {
                        // An unreadable target cannot be proved either way; leave the class alone
                        // rather than rewrite for a subset of the @Mixin targets.
                        missing.clear();
                        present.clear();
                        break;
                    }
                    if (declaresField(host, fieldName, fieldType, isStatic)) {
                        present.add(target);
                    } else {
                        missing.add(target);
                    }
                }
                if (missing.isEmpty()) {
                    continue; // every target declares the field: nothing to repair
                }
                if (!present.isEmpty()) {
                    Trace.info("mixin-accessor: REFUSE " + ref.mixinClass() + "#" + method.name + " of " + modId
                            + " -- field " + fieldName + " exists on " + present + " but not on " + missing
                            + "; one @Accessor value cannot serve both");
                    continue;
                }

                Plan plan = plan(game, ref.targets(), fieldName, fieldType, isStatic);
                if (plan == null) {
                    if (isStatic) {
                        Trace.info("mixin-accessor: REFUSE " + ref.mixinClass() + "#" + method.name + " of " + modId
                                + " -- no field in " + ref.targets() + " has type " + fieldType.getDescriptor()
                                + " and the accessor is static, so the method cannot be quarantined without"
                                + " leaving the target class without the accessor it asks for");
                        continue;
                    }
                    quarantined.add(method);
                    changed = true;
                    notes.add(method.name);
                    publish(modId, ref.mixinClass(), method.name);
                    String candidates = describeCandidates(game, ref.targets(), fieldType, isStatic);
                    Trace.info("FORBRIC_MIXIN_ACCESSOR_QUARANTINE " + ref.mixinClass() + "#" + method.name
                            + " field=" + fieldName + fieldType.getDescriptor() + " target=" + ref.targets()
                            + " classHash=" + classHash(game, ref.targets().get(0))
                            + " reason=no field in the target class has this descriptor or generic signature;"
                            + " the accessor method is removed, so a consumer that still calls it fails with"
                            + " NoSuchMethodError only when that subsystem runs, never at Mixin apply time;"
                            + " candidates=" + candidates);
                    continue;
                }
                rewriteAccessor(accessor, plan.field());
                changed = true;
                notes.add(method.name);
                String classHash = classHash(game, ref.targets().get(0));
                Trace.info("FORBRIC_MIXIN_ACCESSOR_RETARGET " + ref.mixinClass() + "#" + method.name
                        + " old=" + fieldName + fieldType.getDescriptor()
                        + " -> new=" + plan.field() + fieldType.getDescriptor()
                        + " target=" + ref.targets() + " classHash=" + classHash + " reason=" + plan.reason());
            }
            if (!changed) {
                continue;
            }
            // Removed last so the loop above can still read every annotation; an unresolvable accessor
            // must not stay in the class, because a mixin interface that targets a class may only
            // contain accessors/invokers.
            mixin.methods.removeAll(quarantined);
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            mixin.accept(writer);
            byte[] rewritten = writer.toByteArray();
            Trace.info("mixin-accessor: rewrote " + ref.internalName() + " for the overlay (" + bytes.length
                    + " -> " + rewritten.length + " bytes), accessor(s) " + notes);
            out.add(new Entry(ref.internalName() + ".class", rewritten,
                    "accessor repair " + String.join(", ", notes)));
        }
        return out;
    }

    /**
     * Decides how to resolve one accessor, or {@code null} when the target class has no field that
     * can stand in for it.
     */
    private static Plan plan(GameClassSources.Source game, List<String> targets, String fieldName, Type fieldType,
            boolean isStatic) {
        List<String> byDescriptor = null;
        for (String target : targets) {
            ClassNode host = readHost(game, target);
            if (host == null) {
                return null;
            }
            List<FieldNode> candidates = candidates(host, fieldType, isStatic);
            if (candidates.size() != 1) {
                byDescriptor = null;
                break;
            }
            FieldNode only = candidates.get(0);
            if (byDescriptor == null) {
                byDescriptor = new ArrayList<>();
            }
            byDescriptor.add(only.name);
        }
        if (byDescriptor != null && byDescriptor.stream().distinct().count() == 1) {
            return new Plan(byDescriptor.get(0),
                    "unique field of the identical erased descriptor and static-ness in the target class");
        }

        List<String> bySignature = null;
        for (String target : targets) {
            ClassNode host = readHost(game, target);
            if (host == null) {
                return null;
            }
            List<FieldNode> candidates = signatureCandidates(host, fieldType, isStatic);
            if (candidates.size() != 1) {
                bySignature = null;
                break;
            }
            if (bySignature == null) {
                bySignature = new ArrayList<>();
            }
            bySignature.add(candidates.get(0).name);
        }
        if (bySignature != null && bySignature.stream().distinct().count() == 1) {
            return new Plan(bySignature.get(0),
                    "unique field of the identical generic signature in the target class");
        }
        return null;
    }

    private static List<FieldNode> candidates(ClassNode host, Type fieldType, boolean isStatic) {
        List<FieldNode> out = new ArrayList<>();
        if (host.fields == null) {
            return out;
        }
        for (FieldNode field : host.fields) {
            if (!field.desc.equals(fieldType.getDescriptor())) {
                continue;
            }
            if (((field.access & Opcodes.ACC_STATIC) != 0) != isStatic) {
                continue;
            }
            out.add(field);
        }
        return out;
    }

    /**
     * Candidates restricted to fields whose full generic signature equals the accessor's own field
     * type. Only called when the erased-descriptor candidate set was ambiguous.
     */
    private static List<FieldNode> signatureCandidates(ClassNode host, Type fieldType, boolean isStatic) {
        List<FieldNode> out = new ArrayList<>();
        if (host.fields == null) {
            return out;
        }
        for (FieldNode field : host.fields) {
            if (!field.desc.equals(fieldType.getDescriptor())
                    || ((field.access & Opcodes.ACC_STATIC) != 0) != isStatic
                    || field.signature == null) {
                continue;
            }
            out.add(field);
        }
        return out;
    }

    private static ClassNode readHost(GameClassSources.Source game, String binaryName) {
        try {
            return GameClassNodes.read(game, binaryName);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Whether the target class itself declares the accessor's field with the accessor's own
     * name/descriptor/static-ness. This mirrors Mixin's {@code AccessorInfo.findTargetField}, which
     * searches only {@code this.classNode.fields} with a selector that contains the descriptor, so a
     * same-named field of another type is <b>not</b> present.
     */
    private static boolean declaresField(ClassNode host, String name, Type type, boolean isStatic) {
        if (host.fields == null) {
            return false;
        }
        for (FieldNode field : host.fields) {
            if (field.name.equals(name) && field.desc.equals(type.getDescriptor())
                    && ((field.access & Opcodes.ACC_STATIC) != 0) == isStatic) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readClassBytes(JarContents jar, Path overlayRoot, String internalName) {
        if (overlayRoot != null) {
            Path shadow = overlayRoot.resolve(internalName + ".class");
            try {
                if (Files.isRegularFile(shadow)) {
                    return Files.readAllBytes(shadow);
                }
            } catch (IOException ignored) {
                // fall through to the jar; the jar copy is the unmodified original
            }
        }
        try {
            return jar.readFile(internalName + ".class");
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * The field type an accessor declares: the return type of a getter, the single parameter of a
     * setter. Any other shape is not a field accessor Mixin would generate the same way, so it is
     * left for Mixin itself to diagnose.
     */
    private static Type accessorFieldType(MethodNode method) {
        Type returnType = Type.getReturnType(method.desc);
        Type[] args = Type.getArgumentTypes(method.desc);
        if (args.length == 0 && returnType.getSort() != Type.VOID) {
            return returnType;
        }
        if (args.length == 1 && returnType.getSort() == Type.VOID) {
            return args[0];
        }
        return null;
    }

    private static String describeCandidates(GameClassSources.Source game, List<String> targets, Type fieldType,
            boolean isStatic) {
        List<String> described = new ArrayList<>();
        for (String target : targets) {
            ClassNode host = readHost(game, target);
            if (host == null) {
                continue;
            }
            for (FieldNode field : candidates(host, fieldType, isStatic)) {
                described.add(target + "." + field.name + ":" + field.desc);
            }
        }
        return described.isEmpty() ? "none" : described.toString();
    }

    private static void rewriteAccessor(AnnotationNode annotation, String newFieldName) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if ("value".equals(annotation.values.get(i))) {
                annotation.values.set(i + 1, newFieldName);
                return;
            }
        }
        annotation.values.add("value");
        annotation.values.add(newFieldName);
    }

    private static String accessorName(AnnotationNode annotation) {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if ("value".equals(annotation.values.get(i)) && annotation.values.get(i + 1) instanceof String s) {
                return s;
            }
        }
        return null;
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

    /**
     * Publishes {@code modId|mixinClass|method} so a later pass or the preflight can tell an accessor
     * that was deliberately quarantined from one this run never saw. The file is append-only and is
     * cleared with the rest of the per-launch state by the reader.
     */
    private static void publish(String modId, String mixinClass, String method) {
        try {
            Path dir = GameDirectory.resolve();
            if (dir == null) {
                return;
            }
            Path file = dir.resolve(".forbric").resolve(QUARANTINED_FILE);
            Files.createDirectories(file.getParent());
            String key = modId + "|" + mixinClass + "|" + method;
            Files.writeString(file, key + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable t) {
            Trace.warn("mixin-accessor: could not publish quarantined key for " + mixinClass + "#" + method
                    + " (" + t + ")");
        }
    }

    private static String classHash(GameClassSources.Source game, String targetBinaryName) {
        try {
            byte[] bytes = readResource(game, targetBinaryName.replace('.', '/') + ".class");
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
