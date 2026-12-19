package dev.forbric.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Degrades a listener that an event bus refuses to a no-op instead of aborting the client.
 *
 * <h2>Measured shape</h2>
 * SkyBlock Enhanced's event bus ({@code skyblock-api}) has
 * {@code createEventConsumer(String, Object, Method)}: it obtains a private lookup into the listener's
 * declaring class, builds a {@code Consumer} with {@code LambdaMetafactory}, and on <em>any</em>
 * failure throws {@code IllegalArgumentException("... is not a valid consumer", cause)}. Aborting the
 * whole client because one listener cannot be built is not a compatibility behaviour; the mod still
 * works with that one listener absent.
 *
 * <h2>What this pass changes</h2>
 * <ul>
 *   <li>In every method whose catch handler wraps the failure in
 *       {@code IllegalArgumentException} <em>and</em> which performs a reflective
 *       {@code MethodHandles.privateLookupIn}, the handler returns {@code null} instead of throwing.</li>
 *   <li>Every call to such a method inside the same class is guarded: a {@code null} result skips the
 *       registration (the enclosing method returns without adding a listener).</li>
 * </ul>
 *
 * <h2>Selection</h2>
 * By bytecode shape only (a reflective lookup plus an {@code IllegalArgumentException} wrapper), never
 * by class, method or mod name. Disabled with {@code -Dforbric.bootstrap.degradeEventListeners=false}.
 */
final class WrappedCauseProbe {

    static final String PROP = "forbric.bootstrap.degradeEventListeners";

    record Entry(String className, byte[] bytes, String note) {}

    private WrappedCauseProbe() {}

    static boolean enabled() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP, "true"));
    }

    static List<Entry> build(JarContents jar, Path overlayRoot, String modId, List<String> configNames,
            String source) {
        List<Entry> out = new ArrayList<>();
        if (!enabled() || jar == null) {
            return out;
        }
        List<String> classFiles = new ArrayList<>();
        try {
            jar.visitContent("", (relativePath, resource) -> {
                if (relativePath.endsWith(".class") && !relativePath.startsWith("META-INF/")) {
                    classFiles.add(relativePath);
                }
            });
        } catch (Throwable t) {
            return out;
        }
        for (String classFile : classFiles) {
            byte[] bytes;
            try {
                bytes = jar.readFile(classFile);
            } catch (Throwable t) {
                continue;
            }
            if (bytes == null) {
                continue;
            }
            ClassNode node = new ClassNode();
            try {
                new ClassReader(bytes).accept(node, 0);
            } catch (Throwable t) {
                continue;
            }
            if (!usesPrivateLookupIn(node)) {
                continue;
            }
            Set<String> descriptions = new LinkedHashSet<>();
            Set<String> degraded = new LinkedHashSet<>();
            for (MethodNode method : node.methods) {
                if (method.tryCatchBlocks == null || method.instructions == null) {
                    continue;
                }
                boolean touched = false;
                for (TryCatchBlockNode block : method.tryCatchBlocks) {
                    AbstractInsnNode first = block.handler;
                    while (first != null && first.getOpcode() < 0) {
                        first = first.getNext();
                    }
                    if (!(first instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE) {
                        continue;
                    }
                    if (!wrapsInIllegalArgument(first)) {
                        continue;
                    }
                    // Return the type-appropriate default: the degraded method must still satisfy the
                    // verifier. Inserting ARETURN into a void method produced
                    // "VerifyError: Method expects a return value" (measured on skyhanni).
                    InsnList code = defaultReturn(org.objectweb.asm.Type.getReturnType(method.desc));
                    method.instructions.insert(first, code);
                    touched = true;
                }
                if (touched) {
                    descriptions.add(method.name + method.desc);
                    degraded.add(method.name);
                }
            }
            if (degraded.isEmpty()) {
                continue;
            }
            boolean guarded = guardCallSites(node, descriptions);
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String type1, String type2) {
                    // The classes belong to other game-layer modules; Object is always a valid answer
                    // for the frame merge this pass produces.
                    return "java/lang/Object";
                }
            };
            try {
                node.accept(writer);
            } catch (Throwable t) {
                Trace.warn("event-listener-degrade: could not rewrite " + node.name + " (" + t + ")");
                continue;
            }
            Trace.info("event-listener-degrade: " + node.name + " of " + modId
                    + " turns " + degraded + " failures into skipped listeners"
                    + (guarded ? "" : " (no guarded call site found)"));
            out.add(new Entry(classFile, writer.toByteArray(),
                    "event-listener degrade " + degraded));
        }
        return out;
    }

    /** Guards every call to a degraded method inside the same class. */
    private static boolean guardCallSites(ClassNode node, Set<String> descriptions) {
        boolean any = false;
        for (MethodNode method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            List<MethodInsnNode> calls = new ArrayList<>();
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call
                        && node.name.equals(call.owner)
                        && descriptions.contains(call.name + call.desc)) {
                    calls.add(call);
                }
            }
            for (MethodInsnNode call : calls) {
                LabelNode continueAt = new LabelNode();
                InsnList guard = new InsnList();
                guard.add(new InsnNode(Opcodes.DUP));
                guard.add(new JumpInsnNode(Opcodes.IFNONNULL, continueAt));
                guard.add(new InsnNode(Opcodes.POP));
                // The enclosing method may not be void; use its own default return so the verifier
                // accepts the inserted branch (measured: "Method expects a return value").
                guard.add(defaultReturn(org.objectweb.asm.Type.getReturnType(method.desc)));
                guard.add(continueAt);
                method.instructions.insert(call, guard);
                any = true;
            }
        }
        return any;
    }

    /** Instructions that return the zero/null value of {@code type}, matching the method's descriptor. */
    private static InsnList defaultReturn(org.objectweb.asm.Type type) {
        InsnList code = new InsnList();
        switch (type.getSort()) {
            case org.objectweb.asm.Type.VOID -> code.add(new InsnNode(Opcodes.RETURN));
            case org.objectweb.asm.Type.OBJECT, org.objectweb.asm.Type.ARRAY -> {
                code.add(new InsnNode(Opcodes.ACONST_NULL));
                code.add(new InsnNode(Opcodes.ARETURN));
            }
            case org.objectweb.asm.Type.LONG -> {
                code.add(new InsnNode(Opcodes.LCONST_0));
                code.add(new InsnNode(Opcodes.LRETURN));
            }
            case org.objectweb.asm.Type.FLOAT -> {
                code.add(new InsnNode(Opcodes.FCONST_0));
                code.add(new InsnNode(Opcodes.FRETURN));
            }
            case org.objectweb.asm.Type.DOUBLE -> {
                code.add(new InsnNode(Opcodes.DCONST_0));
                code.add(new InsnNode(Opcodes.DRETURN));
            }
            default -> {
                code.add(new InsnNode(Opcodes.ICONST_0));
                code.add(new InsnNode(Opcodes.IRETURN));
            }
        }
        return code;
    }

    /**
     * Narrows the rewrite to classes that perform a reflective lookup, instead of every class whose
     * catch block wraps an exception.
     */
    private static boolean usesPrivateLookupIn(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call
                        && "java/lang/invoke/MethodHandles".equals(call.owner)
                        && "privateLookupIn".equals(call.name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True when the handler constructs {@code IllegalArgumentException} within its first instructions. */
    private static boolean wrapsInIllegalArgument(AbstractInsnNode from) {
        AbstractInsnNode insn = from;
        for (int i = 0; i < 40 && insn != null; i++, insn = insn.getNext()) {
            if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW
                    && "java/lang/IllegalArgumentException".equals(type.desc)) {
                return true;
            }
        }
        return false;
    }
}
