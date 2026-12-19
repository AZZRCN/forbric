package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.List;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Removes {@code @Redirect} handlers that read a MixinExtras {@code LocalRef}.
 *
 * <p>Measured on 26.2 with modernfix's {@code cache_strongholds}: the handler is
 * {@code return ref.get();} (bytecode {@code aload_1 / LocalRef.get / checkcast / areturn}). The local it
 * captures is null at the redirect point on this host, so the handler hands back null and the caller
 * dereferences it immediately ({@code TracingExecutor.forName} NPE during world generation).
 *
 * <h2>Why removing the annotation is the right repair</h2>
 * A redirect that only forwards a captured local is a no-op by construction: when the capture is
 * correct it returns exactly what the original call would have produced, so removing it restores the
 * original path with no behaviour change. When the capture is stale (this case) removing it is the only
 * way to get the real value back.
 *
 * <h2>Selection is by shape, not by mod</h2>
 * <ul>
 *   <li>the method carries {@code @Redirect};</li>
 *   <li>one of its parameters is {@code com/llamalad7/mixinextras/sugar/ref/LocalRef};</li>
 *   <li>its body is {@code ALOAD n / INVOKEINTERFACE LocalRef.get / CHECKCAST / ARETURN}.</li>
 * </ul>
 */
final class MixinRedirectRepair {

    static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String LOCAL_REF = "com/llamalad7/mixinextras/sugar/ref/LocalRef";

    record Entry(String className, byte[] bytes, String note) {}

    private MixinRedirectRepair() {}

    static List<Entry> build(JarContents jar, List<String> configNames, String modId) {
        List<Entry> out = new ArrayList<>();
        if (jar == null) {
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
            List<String> removed = new ArrayList<>();
            for (MethodNode method : node.methods) {
                AnnotationNode redirect = findAnnotation(method.visibleAnnotations, REDIRECT);
                if (redirect == null) {
                    redirect = findAnnotation(method.invisibleAnnotations, REDIRECT);
                }
                if (redirect == null) {
                    continue;
                }
                if (!hasLocalRefParameter(method)) {
                    continue;
                }
                if (!forwardsLocalRef(method)) {
                    continue;
                }
                method.visibleAnnotations = removeAnnotation(method.visibleAnnotations, REDIRECT);
                method.invisibleAnnotations = removeAnnotation(method.invisibleAnnotations, REDIRECT);
                removed.add(method.name);
            }
            if (removed.isEmpty()) {
                continue;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            try {
                node.accept(writer);
            } catch (Throwable t) {
                Trace.warn("mixin-redirect: could not rewrite " + node.name + " (" + t + ")");
                continue;
            }
            Trace.info("MIXIN_REDIRECT_DISABLED " + node.name + " of " + modId
                    + " handlers=" + removed
                    + " reason=redirect only forwards a captured LocalRef; the capture is null on this"
                    + " host, so removing the redirect restores the original call path");
            out.add(new Entry(classFile, writer.toByteArray(), "redirect removed " + removed));
        }
        return out;
    }

    private static boolean hasLocalRefParameter(MethodNode method) {
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            if (arg.getSort() == Type.OBJECT && arg.getInternalName().equals(LOCAL_REF)) {
                return true;
            }
        }
        return false;
    }

    /** True when the body is exactly: ALOAD n / LocalRef.get / CHECKCAST / ARETURN. */
    private static boolean forwardsLocalRef(MethodNode method) {
        if (method.instructions == null) {
            return false;
        }
        var insn = method.instructions.getFirst();
        while (insn != null && insn.getOpcode() < 0) {
            insn = insn.getNext();
        }
        if (insn == null || insn.getOpcode() != Opcodes.ALOAD) {
            return false;
        }
        insn = insn.getNext();
        if (insn == null || insn.getOpcode() != Opcodes.INVOKEINTERFACE
                || !(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)
                || !call.owner.equals(LOCAL_REF) || !"get".equals(call.name)) {
            return false;
        }
        insn = insn.getNext();
        while (insn != null && insn.getOpcode() < 0) {
            insn = insn.getNext();
        }
        if (insn == null || insn.getOpcode() != Opcodes.CHECKCAST) {
            return false;
        }
        insn = insn.getNext();
        while (insn != null && insn.getOpcode() < 0) {
            insn = insn.getNext();
        }
        return insn != null && insn.getOpcode() == Opcodes.ARETURN;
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

    private static List<AnnotationNode> removeAnnotation(List<AnnotationNode> annotations, String desc) {
        if (annotations == null) {
            return null;
        }
        List<AnnotationNode> kept = new ArrayList<>(annotations.size());
        for (AnnotationNode annotation : annotations) {
            if (!desc.equals(annotation.desc)) {
                kept.add(annotation);
            }
        }
        return kept.isEmpty() ? null : kept;
    }
}
