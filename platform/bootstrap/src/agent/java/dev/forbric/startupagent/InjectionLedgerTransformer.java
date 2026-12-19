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
 * Prepends the injection ledger hook to
 * {@code org.spongepowered.asm.mixin.injection.struct.InjectionInfo.postInject()}.
 *
 * <p>Why that method and not a log line: Mixin increments
 * {@code InjectionInfo.injectedCallbackCount} once per callback it writes, and calls
 * {@code postInject()} for every injector it parsed - including one whose selector matched
 * nothing (that row is the zero we care about). Reading the field Mixin maintains is a fact
 * about the running application; a log line would be prose that has to be parsed and can change
 * shape between Mixin versions.
 *
 * <p>The hook is emitted as
 * <pre>try { InjectionLedger.onPostInject(this); } catch (Throwable ignored) {}</pre>
 * so one unresolved class in the agent jar can never abort a launch. The two frames that the
 * try/catch needs are emitted explicitly and the reader expands the class's existing frames, so
 * the transform does not need {@code COMPUTE_FRAMES} (which would have to resolve Mixin's own
 * hierarchy from the agent's class loader).
 */
final class InjectionLedgerTransformer implements ClassFileTransformer, Opcodes {
    private static final String INJECTION_INFO =
            "org/spongepowered/asm/mixin/injection/struct/InjectionInfo";
    private static final String LEDGER = "dev/forbric/startupagent/InjectionLedger";

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (!INJECTION_INFO.equals(className) || classfileBuffer == null) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            final boolean[] transformed = {false};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (delegate == null) {
                        return delegate;
                    }
                    final String hook;
                    int argLoad = -1;
                    if ("isValid".equals(name) && "()Z".equals(descriptor)) {
                        hook = "onIsValid";
                    } else if ("addCallbackInvocation".equals(name)
                            && "(Lorg/objectweb/asm/tree/MethodNode;)V".equals(descriptor)) {
                        hook = "onCallbackInvocation";
                        argLoad = 1;
                    } else if ("postInject".equals(name) && "()V".equals(descriptor)) {
                        hook = "onPostInject";
                    } else {
                        return delegate;
                    }
                    transformed[0] = true;
                    final int callbackArg = argLoad;
                    return new MethodVisitor(ASM9, delegate) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            emitHook(hook, callbackArg);
                        }

                        private void emitHook(String entryPoint, int extraArg) {
                            Label start = new Label();
                            Label end = new Label();
                            Label handler = new Label();
                            Label after = new Label();
                            Object[] locals = extraArg >= 0
                                    ? new Object[]{INJECTION_INFO, "org/objectweb/asm/tree/MethodNode"}
                                    : new Object[]{INJECTION_INFO};
                            visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
                            visitLabel(start);
                            visitVarInsn(ALOAD, 0);
                            if (extraArg >= 0) {
                                visitVarInsn(ALOAD, extraArg);
                            }
                            String signature = extraArg >= 0
                                    ? "(Ljava/lang/Object;Ljava/lang/Object;)V"
                                    : "(Ljava/lang/Object;)V";
                            visitMethodInsn(INVOKESTATIC, LEDGER, entryPoint, signature, false);
                            visitLabel(end);
                            visitJumpInsn(GOTO, after);
                            visitLabel(handler);
                            visitFrame(F_NEW, locals.length, locals,
                                    1, new Object[]{"java/lang/Throwable"});
                            visitInsn(POP);
                            visitLabel(after);
                            visitFrame(F_NEW, locals.length, locals, 0, null);
                        }
                    };
                }
            }, ClassReader.EXPAND_FRAMES);
            return transformed[0] ? writer.toByteArray() : null;
        } catch (Throwable t) {
            try {
                System.err.println("[forbric-injection-ledger] transform failed: " + t);
            } catch (Throwable ignored) {
                // fall through: an untransformed class is the correct degradation
            }
            return null;
        }
    }
}
