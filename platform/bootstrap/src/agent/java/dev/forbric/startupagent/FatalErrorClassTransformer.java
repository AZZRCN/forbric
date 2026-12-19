package dev.forbric.startupagent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Prepends a call to {@link StartupFailureRecorder} to every entry point of FML's fatal-error
 * reporting, so the record exists <em>before</em> the fatal window is displayed and before the
 * process can be left waiting for a human (which is exactly what happened on 2026-11-22).
 *
 * <p>The instrumented methods are chosen structurally, not by host version:
 * every {@code reportFatalError*} overload and the console printer are recorded; the display
 * backstop catches a direct call to {@code ImmediateWindowHandler.displayFatalErrorAndExit}.
 * A prepended {@code INVOKESTATIC} does not change any branch or frame layout, so the original
 * stack map frames stay valid and ASM only has to recompute {@code max_stack}.
 */
final class FatalErrorClassTransformer implements ClassFileTransformer, Opcodes {
    private static final String FATAL_REPORTING = "net/neoforged/fml/startup/FatalErrorReporting";
    private static final String WINDOW_HANDLER = "net/neoforged/fml/loading/ImmediateWindowHandler";
    private static final String RECORDER = "dev/forbric/startupagent/StartupFailureRecorder";

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null) {
            return null;
        }
        boolean reporting = FATAL_REPORTING.equals(className);
        boolean window = WINDOW_HANDLER.equals(className);
        if (!reporting && !window) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (delegate == null) {
                        return null;
                    }
                    final String hook = hookFor(reporting, name, descriptor);
                    if (hook == null) {
                        return delegate;
                    }
                    return new MethodVisitor(ASM9, delegate) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            if (hook.equals("throwable")) {
                                visitVarInsn(ALOAD, 0);
                                visitMethodInsn(INVOKESTATIC, RECORDER, "recordThrowable",
                                        "(Ljava/lang/Throwable;)V", false);
                            } else if (hook.equals("throwableWithPaths")) {
                                visitVarInsn(ALOAD, 0);
                                visitVarInsn(ALOAD, 1);
                                visitVarInsn(ALOAD, 2);
                                visitVarInsn(ALOAD, 3);
                                visitMethodInsn(INVOKESTATIC, RECORDER, "recordThrowableWithPaths",
                                        "(Ljava/lang/Throwable;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V",
                                        false);
                            } else if (hook.equals("message")) {
                                visitVarInsn(ALOAD, 0);
                                visitMethodInsn(INVOKESTATIC, RECORDER, "recordMessage",
                                        "(Ljava/lang/String;)V", false);
                            } else if (hook.equals("issues")) {
                                visitVarInsn(ALOAD, 0);
                                visitMethodInsn(INVOKESTATIC, RECORDER, "recordIssues",
                                        "(Ljava/util/List;)V", false);
                            }
                        }
                    };
                }
            }, 0);
            return writer.toByteArray();
        } catch (Throwable t) {
            // Returning null means "leave the class alone". The launch must not fail because the
            // recorder could not instrument one class.
            System.err.println("[forbric-startup-agent] could not instrument " + className + ": " + t);
            return null;
        }
    }

    /** Returns the recorder method to prepend, or {@code null} for a method that is not a hook. */
    private static String hookFor(boolean reporting, String name, String descriptor) {
        if (reporting) {
            if ("reportFatalErrorOnConsole".equals(name)
                    && "(Ljava/lang/Throwable;)V".equals(descriptor)) {
                return "throwable";
            }
            if ("reportFatalError".equals(name)) {
                if ("(Ljava/lang/Throwable;)V".equals(descriptor)) {
                    return "throwable";
                }
                if ("(Ljava/lang/Throwable;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"
                        .equals(descriptor)) {
                    return "throwableWithPaths";
                }
                if ("(Ljava/lang/String;)V".equals(descriptor)) {
                    return "message";
                }
            }
            return null;
        }
        if ("displayFatalErrorAndExit".equals(name)
                && "(Ljava/util/List;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"
                .equals(descriptor)) {
            return "issues";
        }
        return null;
    }
}
