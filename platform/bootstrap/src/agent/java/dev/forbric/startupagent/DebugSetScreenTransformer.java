package dev.forbric.startupagent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Prepends the debug auto-dismiss hooks to {@code net.minecraft.client.gui.Gui.setScreen}.
 *
 * <p>{@code Gui.setScreen} is the single place every screen becomes active - vanilla, mod, title,
 * loading and confirmation alike. It is used instead of a mixin config because the startup agent
 * is already attached to every harness launch and can instrument the game class loader directly:
 * no per-mod registration is needed, and a screen that no mod told us about is seen too.
 *
 * <p>The hook is installed only when {@code -Dforbric.debug.autodismiss=true} was passed (see
 * {@link DebugAutoDismiss#initialise}); without it this transformer is never registered and an
 * ordinary launch is byte-for-byte unaffected. The two calls are:
 * <ul>
 *   <li>{@code beforeSetScreen(this)} at method entry, which remembers the screen being replaced
 *       so a suppressed screen can restore it;</li>
 *   <li>{@code afterSetScreen(this)} immediately before every {@code return}, when the new screen
 *       has been initialised ({@code Screen.added()} and {@code Screen.init} have run) and its
 *       buttons can be read.</li>
 * </ul>
 *
 * <p>Both calls pass the {@code Gui} as {@code java.lang.Object} and the agent class has no
 * compile-time Minecraft dependency; it reads the live screen reflectively. A failure here must
 * never break the game, so exceptions from the hooks are caught inside them.
 */
final class DebugSetScreenTransformer implements ClassFileTransformer {
    private static final String TARGET = "net/minecraft/client/gui/Gui";
    private static final String HOOK = "dev/forbric/startupagent/DebugAutoDismiss";
    private static final String SET_SCREEN = "setScreen";
    private static final String SET_SCREEN_DESC = "(Lnet/minecraft/client/gui/screens/Screen;)V";

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (!TARGET.equals(className)) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            final boolean[] found = {false};
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!SET_SCREEN.equals(name) || !SET_SCREEN_DESC.equals(descriptor)) {
                        return delegate;
                    }
                    found[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, delegate) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            visitHook("beforeSetScreen");
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                visitHook("afterSetScreen");
                            }
                            super.visitInsn(opcode);
                        }

                        private void visitHook(String hookName) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOK, hookName,
                                    "(Ljava/lang/Object;)V", false);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            if (!found[0]) {
                // The host moved the method. Say so once; do not claim a capability that is not
                // installed. StartupFailureAgent turns this into a stderr line.
                System.err.println("[forbric-debug-autodismiss] " + TARGET + "." + SET_SCREEN
                        + SET_SCREEN_DESC + " not found; root suppression is NOT installed");
                return null;
            }
            return writer.toByteArray();
        } catch (Throwable t) {
            System.err.println("[forbric-debug-autodismiss] could not instrument " + TARGET + ": " + t);
            return null;
        }
    }
}
