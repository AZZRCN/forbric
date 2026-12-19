package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Inserts a null guard before a required mixin handler passes a host value into a Kotlin
 * non-null parameter.
 *
 * <h2>The defect</h2>
 * Kotlin compiles every non-null parameter to an {@code Intrinsics.checkNotNullParameter} call at
 * the start of the method. A Fabric mixin handler may legally receive a nullable host argument
 * (Java has no non-null types) and hand it straight to such a Kotlin method. The generated code
 * then throws
 *
 * <pre>
 *   java.lang.NullPointerException: Parameter specified as non-null is null:
 *     method ...ChromaFontManager.isNotActuallyEqualBecauseOfChroma, parameter testObject
 * </pre>
 *
 * <p>Measured 2026-11-07 on SkyBlock Enhanced: SkyHanni's {@code MixinTextColor#chromaEqualityFix}
 * is a {@code @Inject(at = TAIL, cancellable = true)} on {@code TextColor.equals(Object)}, and
 * {@code Objects.equals(null, ...)} legitimately passes null. The handler is required, so the whole
 * client fails at {@code ChatComponent.<clinit>}.
 *
 * <h2>What this pass does</h2>
 * For each void mixin handler, for each call site whose target is resolvable <b>in the same jar</b>
 * and whose prologue performs {@code Intrinsics.checkNotNullParameter(arg, "name")} for some
 * parameter, it checks whether the corresponding argument at the call site is a direct load of a
 * handler parameter (a reference type). If so it inserts, immediately before the call:
 *
 * <pre>
 *   if (param == null) return;
 * </pre>
 *
 * <p>Returning from the handler is exactly "let the host method do what it did before this hook":
 * the handler is void and (for {@code @Inject}) the callback is simply not modified. Nothing is
 * invented, no value is fabricated, and the host method's own return value is untouched.
 *
 * <p>Deliberately narrow, so it cannot mis-fire:
 * <ul>
 *   <li>only handlers that take the injection annotations the index already knows;</li>
 *   <li>only void handlers (a non-void handler's return value would be consumed);</li>
 *   <li>only calls whose target class is in the same mod jar, so the non-null contract is read
 *       from the actual class file, not guessed from a name;</li>
 *   <li>only arguments that are a direct {@code ALOAD} of a handler parameter (with an optional
 *       {@code CHECKCAST} between), never a computed value;</li>
 *   <li>the non-null check must be the target method's own prologue call to
 *       {@code kotlin.jvm.internal.Intrinsics.checkNotNullParameter} with a string literal. There
 *       is no annotation-name heuristic and no mod id / class name / config name branch.</li>
 * </ul>
 */
final class MixinNullArgumentGuard {

    private static final String INTRINSICS = "kotlin/jvm/internal/Intrinsics";
    private static final String CHECK_NOT_NULL = "checkNotNullParameter";
    private static final String CHECK_NOT_NULL_DESC = "(Ljava/lang/Object;Ljava/lang/String;)V";

    record Entry(String className, byte[] bytes, String note) {}

    private MixinNullArgumentGuard() {}

    static List<Entry> build(JarContents jar, Path overlayRoot, String modId, List<String> configNames,
            String source, boolean clientSide) {
        List<Entry> out = new ArrayList<>();
        if (jar == null || modId == null || configNames == null || configNames.isEmpty()) {
            return out;
        }
        try {
            MixinLayoutIndex.index(jar, source == null ? "null-guard" : source, modId, configNames, clientSide);
        } catch (Throwable t) {
            Trace.warn("mixin-null-guard: could not index " + modId + " (" + t + ")");
            return out;
        }

        Map<String, ClassNode> parsed = new HashMap<>();
        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.mixinClasses(modId, configNames)) {
            if (!modId.equals(ref.modId()) || !configNames.contains(ref.configEntry())) {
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
            for (MethodNode handler : mixin.methods) {
                if (Type.getReturnType(handler.desc).getSort() != Type.VOID || handler.instructions == null) {
                    continue;
                }
                if (!isHandler(handler)) {
                    continue;
                }
                Set<Integer> parameterSlots = parameterSlots(handler);
                if (parameterSlots.isEmpty()) {
                    continue;
                }
                int guards = guard(handler, parameterSlots, jar, overlayRoot, parsed, ref, notes);
                if (guards > 0) {
                    Trace.info("mixin-null-guard: " + ref.mixinClass() + "#" + handler.name + " of " + modId
                            + " -- " + guards + " Kotlin non-null argument(s) guarded");
                }
            }
            if (notes.isEmpty()) {
                continue;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    return MixinAnchorRetarget.commonSuperClass(a, b);
                }
            };
            mixin.accept(writer);
            byte[] rewritten = writer.toByteArray();
            Trace.info("mixin-null-guard: rewrote " + ref.internalName() + " for the overlay ("
                    + bytes.length + " -> " + rewritten.length + " bytes), guarded " + notes);
            out.add(new Entry(ref.internalName() + ".class", rewritten,
                    "null-guard " + String.join(", ", notes)));
        }
        return out;
    }

    /** Whether the method carries any injection annotation the layout index already recognises. */
    private static boolean isHandler(MethodNode method) {
        for (List<AnnotationNode> list : List.of(
                method.visibleAnnotations == null ? List.<AnnotationNode>of() : method.visibleAnnotations,
                method.invisibleAnnotations == null ? List.<AnnotationNode>of() : method.invisibleAnnotations)) {
            for (AnnotationNode annotation : list) {
                if (MixinLayoutIndex.injectorKind(annotation.desc) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Local-variable slots of the handler's reference-typed parameters. */
    private static Set<Integer> parameterSlots(MethodNode handler) {
        Set<Integer> slots = new HashSet<>();
        boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
        int slot = isStatic ? 0 : 1;
        for (Type argument : Type.getArgumentTypes(handler.desc)) {
            if (argument.getSort() == Type.ARRAY || argument.getSort() == Type.OBJECT) {
                slots.add(slot);
            }
            slot += argument.getSize();
        }
        return slots;
    }

    /**
     * @return the number of guards inserted into this handler
     */
    private static int guard(MethodNode handler, Set<Integer> parameterSlots, JarContents jar, Path overlayRoot,
            Map<String, ClassNode> parsed, MixinLayoutIndex.MixinClassRef ref, Set<String> notes) {
        int inserted = 0;
        List<MethodInsnNode> calls = new ArrayList<>();
        for (AbstractInsnNode insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) {
                calls.add(call);
            }
        }
        for (MethodInsnNode call : calls) {
            ClassNode target = resolve(jar, overlayRoot, call.owner, parsed);
            if (target == null) {
                continue;
            }
            MethodNode targetMethod = method(target, call.name, call.desc);
            if (targetMethod == null) {
                continue;
            }
            Set<Integer> nonNullParameters = nonNullParameters(targetMethod);
            if (nonNullParameters.isEmpty()) {
                continue;
            }
            Map<Integer, Integer> argumentSource = argumentSources(call);
            if (argumentSource.isEmpty()) {
                continue;
            }
            for (int parameter : nonNullParameters) {
                Integer slot = argumentSource.get(parameter);
                if (slot == null || !parameterSlots.contains(slot)) {
                    continue;
                }
                LabelNode present = new LabelNode();
                InsnList code = new InsnList();
                code.add(new VarInsnNode(Opcodes.ALOAD, slot));
                code.add(new JumpInsnNode(Opcodes.IFNONNULL, present));
                code.add(new InsnNode(Opcodes.RETURN));
                code.add(present);
                handler.instructions.insertBefore(call, code);
                inserted++;
                notes.add(handler.name);
                Trace.info("FORBRIC_MIXIN_NULL_GUARD " + ref.mixinClass() + "#" + handler.name
                        + " call=" + call.owner + "." + call.name + call.desc
                        + " parameter=" + parameter + " slot=" + slot
                        + " reason=Kotlin checkNotNullParameter argument is a directly loaded, nullable"
                        + " handler parameter; the handler returns without changing the host result");
            }
        }
        return inserted;
    }

    /**
     * Parameter indices of a method whose first instructions call
     * {@code Intrinsics.checkNotNullParameter(arg, "<literal>")} on the parameter itself.
     */
    private static Set<Integer> nonNullParameters(MethodNode method) {
        Set<Integer> out = new HashSet<>();
        if (method.instructions == null) {
            return out;
        }
        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
        int firstParameterSlot = isStatic ? 0 : 1;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call)
                    || !INTRINSICS.equals(call.owner)
                    || !CHECK_NOT_NULL.equals(call.name)
                    || !CHECK_NOT_NULL_DESC.equals(call.desc)) {
                continue;
            }
            // checkNotNullParameter is `aload <slot>; ldc "name"; invokestatic`.
            AbstractInsnNode ldc = previousReal(insn);
            AbstractInsnNode load = ldc == null ? null : previousReal(ldc);
            if (!(ldc instanceof LdcInsnNode) || !(load instanceof VarInsnNode variable)
                    || variable.getOpcode() != Opcodes.ALOAD) {
                continue;
            }
            int index = variable.var - firstParameterSlot;
            if (index >= 0 && index < Type.getArgumentTypes(method.desc).length) {
                out.add(index);
            }
        }
        return out;
    }

    /**
     * Maps each call argument index to the handler local slot it is loaded from, when the argument
     * is a direct {@code ALOAD} (optionally through a {@code CHECKCAST}). Returns an empty map when
     * any argument is not a direct load, so a computed value can never be guarded by mistake.
     */
    private static Map<Integer, Integer> argumentSources(MethodInsnNode call) {
        Map<Integer, Integer> out = new HashMap<>();
        int arguments = Type.getArgumentTypes(call.desc).length;
        AbstractInsnNode cursor = call.getPrevious();
        for (int index = arguments - 1; index >= 0; index--) {
            cursor = skipPseudo(cursor);
            if (cursor instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) {
                cursor = skipPseudo(cursor.getPrevious());
            }
            if (!(cursor instanceof VarInsnNode variable) || variable.getOpcode() != Opcodes.ALOAD) {
                return Map.of();
            }
            out.put(index, variable.var);
            cursor = variable.getPrevious();
        }
        return out;
    }

    /** First real instruction at or before {@code node}. */
    private static AbstractInsnNode skipPseudo(AbstractInsnNode node) {
        AbstractInsnNode current = node;
        while (current != null && current.getOpcode() < 0) {
            current = current.getPrevious();
        }
        return current;
    }

    /** First real instruction strictly before {@code node}. */
    private static AbstractInsnNode previousReal(AbstractInsnNode node) {
        return node == null ? null : skipPseudo(node.getPrevious());
    }

    private static ClassNode resolve(JarContents jar, Path overlayRoot, String owner,
            Map<String, ClassNode> parsed) {
        ClassNode cached = parsed.get(owner);
        if (cached != null) {
            return cached;
        }
        byte[] bytes = readClassBytes(jar, overlayRoot, owner);
        if (bytes == null) {
            parsed.put(owner, null);
            return null;
        }
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        parsed.put(owner, node);
        return node;
    }

    private static MethodNode method(ClassNode owner, String name, String desc) {
        for (MethodNode method : owner.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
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
                // fall through to the jar
            }
        }
        try {
            return jar.readFile(internalName + ".class");
        } catch (IOException e) {
            return null;
        }
    }
}
