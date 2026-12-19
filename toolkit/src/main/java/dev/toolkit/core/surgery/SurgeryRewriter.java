package dev.toolkit.core.surgery;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

/**
 * The pure bytecode half of method surgery: turn one method body into a
 * {@code return}/{@code constant}/{@code throw} body, and write/verify the
 * resulting class.
 *
 * <p>This class never decides <i>which</i> method to touch: the caller must hand
 * it a {@link MethodNode} whose name and descriptor exactly equal the entry's
 * target, and {@link #rewrite} re-checks that. There is no scanning or name
 * normalisation here, so a near-miss cannot be rewritten by accident.
 *
 * <p>The generated bodies are straight-line (no branches), which is why the FML
 * transform layer can be asked for {@code COMPUTE_MAXS} instead of recomputing
 * stack-map frames for the whole class hierarchy. Every generated class is
 * checked offline with ASM's {@link CheckClassAdapter}.
 */
public final class SurgeryRewriter {

    private SurgeryRewriter() {}

    /**
     * Replaces {@code method}'s body with the entry's body. Returns without
     * touching anything for {@link SurgeryMode#SKIP} or a disabled entry.
     *
     * @throws IllegalArgumentException when the method does not match the target
     *         exactly, or the entry itself is illegal
     */
    public static void rewrite(MethodNode method, SurgeryEntry entry) {
        SurgeryRefusal refusal = entry.check();
        if (refusal != null) {
            throw new IllegalArgumentException("illegal surgery entry: " + refusal
                    + " " + entry.key());
        }
        if (!method.name.equals(entry.target().name())
                || !method.desc.equals(entry.target().descriptor())) {
            throw new IllegalArgumentException("method " + method.name + method.desc
                    + " does not match target " + entry.target().key());
        }
        if (entry.effectiveMode() == SurgeryMode.SKIP) {
            return;
        }
        if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            throw new IllegalArgumentException("method has no body: " + entry.target().key());
        }

        // A replaced body owns no frames, handlers, locals or annotations: every
        // node that could point at an old LabelNode is dropped with the body.
        method.instructions.clear();
        method.tryCatchBlocks.clear();
        method.localVariables = null;
        method.visibleLocalVariableAnnotations = null;
        method.invisibleLocalVariableAnnotations = null;
        method.visibleTypeAnnotations = null;
        method.invisibleTypeAnnotations = null;
        method.access &= ~(Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE);
        method.maxStack = Math.max(method.maxStack, 4);
        InsnList body = method.instructions;
        Type returnType = entry.target().returnType();

        switch (entry.effectiveMode()) {
            case NOOP -> emitDefault(body, returnType);
            case CONSTANT -> emitConstant(body, returnType, entry.constant());
            case THROW -> emitThrow(body, entry.exceptionType(), entry.message());
            case SKIP -> {
                // Unreachable: handled above.
            }
        }
    }

    private static void emitDefault(InsnList body, Type returnType) {
        switch (returnType.getSort()) {
            case Type.VOID -> body.add(new InsnNode(Opcodes.RETURN));
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                body.add(new LdcInsnNode(0));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.LONG -> {
                body.add(new LdcInsnNode(0L));
                body.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.FLOAT -> {
                body.add(new LdcInsnNode(0.0F));
                body.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.DOUBLE -> {
                body.add(new LdcInsnNode(0.0D));
                body.add(new InsnNode(Opcodes.DRETURN));
            }
            case Type.ARRAY, Type.OBJECT -> {
                body.add(new InsnNode(Opcodes.ACONST_NULL));
                body.add(new InsnNode(Opcodes.ARETURN));
            }
            default -> throw new IllegalArgumentException("unsupported return sort "
                    + returnType.getSort());
        }
    }

    private static void emitConstant(InsnList body, Type returnType, String text) {
        String value = text == null ? "" : text.trim();
        switch (returnType.getSort()) {
            case Type.BOOLEAN -> {
                body.add(new LdcInsnNode(value.equalsIgnoreCase("true") ? 1 : 0));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.BYTE -> {
                body.add(new LdcInsnNode((int) Byte.parseByte(value)));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.SHORT -> {
                body.add(new LdcInsnNode((int) Short.parseShort(value)));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.CHAR -> {
                int code = value.length() == 1 ? value.charAt(0) : Integer.parseInt(value);
                body.add(new LdcInsnNode(code));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.INT -> {
                body.add(new LdcInsnNode(Integer.parseInt(value)));
                body.add(new InsnNode(Opcodes.IRETURN));
            }
            case Type.LONG -> {
                body.add(new LdcInsnNode(Long.parseLong(value)));
                body.add(new InsnNode(Opcodes.LRETURN));
            }
            case Type.FLOAT -> {
                body.add(new LdcInsnNode(Float.parseFloat(value)));
                body.add(new InsnNode(Opcodes.FRETURN));
            }
            case Type.DOUBLE -> {
                body.add(new LdcInsnNode(Double.parseDouble(value)));
                body.add(new InsnNode(Opcodes.DRETURN));
            }
            case Type.OBJECT -> {
                if (!"Ljava/lang/String;".equals(returnType.getDescriptor())) {
                    throw new IllegalArgumentException("constant only supports String references: "
                            + returnType.getDescriptor());
                }
                body.add(new LdcInsnNode(text == null ? "" : text));
                body.add(new InsnNode(Opcodes.ARETURN));
            }
            default -> throw new IllegalArgumentException("constant not supported for "
                    + returnType.getDescriptor());
        }
    }

    private static void emitThrow(InsnList body, String exceptionType, String message) {
        String internal = SurgeryTarget.internalName(exceptionType);
        body.add(new TypeInsnNode(Opcodes.NEW, internal));
        body.add(new InsnNode(Opcodes.DUP));
        body.add(new LdcInsnNode(message == null ? "" : message));
        body.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, internal, "<init>",
                "(Ljava/lang/String;)V", false));
        body.add(new InsnNode(Opcodes.ATHROW));
    }

    /** Finds the exactly-one method with the target's name and descriptor. */
    public static MethodNode findExact(ClassNode node, SurgeryTarget target) {
        MethodNode found = null;
        int matches = 0;
        for (MethodNode method : node.methods) {
            if (method.name.equals(target.name()) && method.desc.equals(target.descriptor())) {
                found = method;
                matches++;
            }
        }
        return matches == 1 ? found : null;
    }

    /** Serialises a class tree with {@code COMPUTE_MAXS} (no frame recomputation). */
    public static byte[] writeClass(ClassNode node) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** Parses, rewrites the exact target and serialises; used by tests and the probe. */
    public static byte[] rewriteClass(byte[] original, SurgeryEntry entry) {
        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);
        if (!node.name.equals(entry.target().internalOwner())) {
            throw new IllegalArgumentException("class " + node.name + " is not the target owner "
                    + entry.target().internalOwner());
        }
        MethodNode method = findExact(node, entry.target());
        if (method == null) {
            throw new IllegalArgumentException("target not declared exactly once: "
                    + entry.target().key());
        }
        rewrite(method, entry);
        return writeClass(node);
    }

    /**
     * Runs ASM's structural and data-flow verifier. Returns {@code ""} when the
     * class is clean, otherwise the verifier's text. A non-empty result is a
     * test failure, never a warning.
     */
    public static String verify(byte[] bytes) {
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode node = new ClassNode();
            reader.accept(new CheckClassAdapter(node, true), 0);
            StringWriter dataFlow = new StringWriter();
            CheckClassAdapter.verify(reader, false, new PrintWriter(dataFlow));
            return dataFlow.toString().trim();
        } catch (Throwable failure) {
            return failure.toString();
        }
    }

    /** Number of instructions in a method body (a cheap "the body really changed" check). */
    public static int instructionCount(MethodNode method) {
        int count = 0;
        for (AbstractInsnNode ignored : method.instructions) {
            count++;
        }
        return count;
    }

    /** Convenience for tests: the exact target of the first method with this name. */
    public static List<MethodNode> methodsNamed(ClassNode node, String name) {
        return node.methods.stream().filter(method -> method.name.equals(name)).toList();
    }
}
