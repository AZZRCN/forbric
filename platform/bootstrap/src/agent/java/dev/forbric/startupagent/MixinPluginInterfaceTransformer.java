package dev.forbric.startupagent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Gives the host's Mixin {@code IMixinConfigPlugin} interface the default methods Fabric's Mixin
 * has, <em>before</em> the interface is defined.
 *
 * <p>Why this exists: NeoForge 26.2.0.88 ships {@code sponge-mixin 0.17.3}, whose
 * {@code IMixinConfigPlugin} declares all seven methods {@code abstract}. Fabric's profiles ship
 * {@code 0.17.5}, where every one of them is a {@code default}. A Fabric mixin config plugin that
 * only overrides the methods it cares about is therefore valid on Fabric and fails on this host
 * with
 *
 * <pre>
 * AbstractMethodError: Receiver class &lt;plugin&gt; does not define or inherit an implementation of
 * the resolved method 'abstract void onLoad(java.lang.String)' of interface
 * org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin
 * </pre>
 *
 * <p>That is a host-shape difference, not a mod defect, and it is general: any plugin written
 * against the newer interface hits it. The repair is generic too - one host interface, identified
 * by name, is rewritten from abstract methods to the exact bodies 0.17.5 uses:
 *
 * <pre>
 * onLoad(String)                  -&gt; return
 * getRefMapperConfig()            -&gt; null
 * shouldApplyMixin(String,String) -&gt; true
 * acceptTargets(Set,Set)          -&gt; return
 * getMixins()                     -&gt; null
 * preApply(...) / postApply(...)  -&gt; return
 * </pre>
 *
 * <p>Nothing mod-specific appears here, and a host that already has the 0.17.5 interface is left
 * byte-for-byte untouched (its methods are not abstract, so the visitor changes nothing and
 * {@link #transform} returns null). This runs in {@code premain}, which is the only point early
 * enough to change an interface definition: a schema change cannot be retransformed afterwards.
 *
 * <p>Never throws: a compatibility repair that can abort startup would be worse than the defect
 * it repairs. Every failure is swallowed and the original bytes are used.
 */
final class MixinPluginInterfaceTransformer implements ClassFileTransformer, Opcodes {
    private static final String TARGET = "org/spongepowered/asm/mixin/extensibility/IMixinConfigPlugin";

    /** The exact seven members 0.17.5 turned into defaults. Keyed by name + descriptor. */
    private static final java.util.Set<String> DEFAULTED = java.util.Set.of(
            "onLoad(Ljava/lang/String;)V",
            "getRefMapperConfig()Ljava/lang/String;",
            "shouldApplyMixin(Ljava/lang/String;Ljava/lang/String;)Z",
            "acceptTargets(Ljava/util/Set;Ljava/util/Set;)V",
            "getMixins()Ljava/util/List;",
            "preApply(Ljava/lang/String;Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/String;Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V",
            "postApply(Ljava/lang/String;Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/String;Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;)V");

    private static volatile boolean reported;

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (!TARGET.equals(className) || classfileBuffer == null) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            final boolean[] changed = {false};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    boolean target = (access & ACC_ABSTRACT) != 0 && DEFAULTED.contains(name + descriptor);
                    int newAccess = target ? ((access & ~ACC_ABSTRACT) | ACC_PUBLIC) : access;
                    MethodVisitor delegate = super.visitMethod(newAccess, name, descriptor, signature, exceptions);
                    if (!target || delegate == null) {
                        return delegate;
                    }
                    changed[0] = true;
                    return new MethodVisitor(ASM9, delegate) {
                        @Override
                        public void visitEnd() {
                            emitDefaultBody(delegate, name, descriptor);
                            super.visitEnd();
                        }
                    };
                }
            }, 0);
            if (!changed[0]) {
                return null;
            }
            if (!reported) {
                reported = true;
                try {
                    System.out.println("[Forbric] FORBRIC_MIXIN_PLUGIN_DEFAULTS_APPLIED "
                            + "interface=" + TARGET + " methods=" + DEFAULTED.size()
                            + " host=0.17.x source=0.17.5-defaults");
                    System.out.flush();
                } catch (Throwable ignored) {
                }
            }
            return writer.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void emitDefaultBody(MethodVisitor mv, String name, String descriptor) {
        mv.visitCode();
        switch (name) {
            case "onLoad":
            case "acceptTargets":
            case "preApply":
            case "postApply":
                mv.visitInsn(RETURN);
                break;
            case "getRefMapperConfig":
            case "getMixins":
                mv.visitInsn(ACONST_NULL);
                mv.visitInsn(ARETURN);
                break;
            case "shouldApplyMixin":
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IRETURN);
                break;
            default:
                // The caller only reaches here for DEFAULTED members; a defensive RETURN keeps an
                // unexpected descriptor from producing invalid bytecode.
                mv.visitInsn(RETURN);
                break;
        }
        mv.visitMaxs(0, 0);
    }
}
