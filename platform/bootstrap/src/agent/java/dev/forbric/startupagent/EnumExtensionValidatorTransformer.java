package dev.forbric.startupagent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Lets a Fabric mixin extend an enum the way Fabric's own Mixin does, even when the NeoForge host
 * has marked that enum as one of its {@code IExtensibleEnum}s.
 *
 * <p>Why this exists: Fabric's Mixin implements enum extension by editing the target enum's
 * {@code <clinit>} (see {@code MixinApplicatorEnum}), and on Fabric the host's
 * {@code IFeatureValidator} is {@code ALLOW_ALL}. NeoForge reverses that policy in exactly one
 * method, {@code net.neoforged.fml.loading.mixin.FMLMixinFeatureValidator.validateEnumExtension},
 * which throws for any target that implements {@code IExtensibleEnum}. NeoForge's rule is
 * reasonable for a NeoForge mod (it has an enum-extension registration API), but a Fabric mod
 * cannot use that API, so a Fabric mod that adds enum constants with a mixin - valid on Fabric -
 * is refused here during mixin PREPARE.
 *
 * <p>This is a host-shape repair, not a mod switch: the target class and the method are host
 * infrastructure, named by type, and nothing about a mod, a mixin config or an enum appears here.
 * Only that one {@code void} method is rewritten to a single {@code RETURN}; Mixin's own enum
 * checks ({@code EnumInfo.forTarget}, {@code EnumExtensionUtils.checkForGotchas}, duplicate
 * constant detection, {@code valueOf} replacement, {@code $VALUES} concat) still run unchanged,
 * so the outcome is exactly "the extension Fabric would have permitted".
 *
 * <p>Never throws: a compatibility repair that can abort startup would be worse than the refusal
 * it removes. A host whose validator no longer exists (or has a different shape) is left alone,
 * and the original bytes are used.
 */
final class EnumExtensionValidatorTransformer implements ClassFileTransformer, Opcodes {
    private static final String TARGET = "net/neoforged/fml/loading/mixin/FMLMixinFeatureValidator";
    private static final String METHOD = "validateEnumExtension";
    private static final String DESCRIPTOR =
            "(Lorg/spongepowered/asm/mixin/extensibility/IMixinInfo;Lorg/spongepowered/asm/mixin/transformer/ClassInfo;)V";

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
                    boolean target = METHOD.equals(name) && DESCRIPTOR.equals(descriptor);
                    MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!target || delegate == null) {
                        return delegate;
                    }
                    changed[0] = true;
                    // Drop the whole original body and emit `return;`. Nothing else in the class is
                    // touched: the validator has no state and no other method that gates anything.
                    return new MethodVisitor(ASM9, delegate) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // super, not this: this.visitInsn is the no-op below.
                            super.visitInsn(RETURN);
                        }

                        @Override
                        public void visitFrame(int type, int numLocal, Object[] local, int numStack,
                                               Object[] stack) {
                        }

                        @Override
                        public void visitLocalVariable(String name, String descriptor, String signature,
                                                       Label start, Label end, int index) {
                        }

                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            super.visitMaxs(0, 0);
                        }

                        @Override
                        public void visitInsn(int opcode) {
                        }

                        @Override
                        public void visitVarInsn(int opcode, int varIndex) {
                        }

                        @Override
                        public void visitIntInsn(int opcode, int operand) {
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                                    boolean isInterface) {
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String descriptor,
                                                          org.objectweb.asm.Handle bootstrapMethodHandle,
                                                          Object... bootstrapMethodArguments) {
                        }

                        @Override
                        public void visitJumpInsn(int opcode, Label label) {
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                        }

                        @Override
                        public void visitIincInsn(int varIndex, int increment) {
                        }

                        @Override
                        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
                        }

                        @Override
                        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
                        }

                        @Override
                        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                        }

                        @Override
                        public void visitLabel(Label label) {
                        }

                        @Override
                        public void visitLineNumber(int line, Label start) {
                        }

                        @Override
                        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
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
                    System.out.println("[Forbric] FORBRIC_ENUM_EXTENSION_PERMITTED host=" + TARGET
                            + " method=" + METHOD
                            + " rule=fabric-mixin-enum-extension");
                    System.out.flush();
                } catch (Throwable ignored) {
                }
            }
            return writer.toByteArray();
        } catch (Throwable t) {
            try {
                System.err.println("[forbric-startup-agent] could not permit enum extension: " + t);
            } catch (Throwable ignored) {
            }
            return null;
        }
    }
}
