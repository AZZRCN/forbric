package dev.forbric.bootstrap;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Emits the per-mod "game-layer dispatcher" class that is written into the overlay and therefore
 * becomes part of the Fabric jar's JPMS module.
 *
 * <h2>Why the class has to be generated</h2>
 * FML only ever instantiates the classes it finds in <em>that mod file's own scan data</em>:
 * {@code FMLJavaModLanguageProvider.loadMod} filters
 * {@code modFileScanResults.getAnnotatedBy(Mod.class)} down to annotations whose
 * {@code value} equals the mod's id. The scan data comes from
 * {@code Scanner.scan()}, which visits {@code modFile.getContents()} only.
 *
 * <p>So a single pre-compiled dispatcher class cannot serve every Fabric mod: its
 * {@code @Mod("<id>")} constant would have to equal each jar's own id, and two Fabric jars
 * cannot share a mod id (and must not share a package, or JPMS rejects the split package
 * across two automatic modules in the same layer). Generating one tiny class per mod id,
 * in a per-mod package, is the only arrangement that works for more than one Fabric mod.
 *
 * <p>The emitted class depends on nothing but {@code java.base}:
 * <pre>
 * package dev.forbric.dispatch.&lt;sanitised mod id&gt;;
 * public class ForbricDispatcher {
 *     static { System.out.println("FORBRIC_BOOTSTRAP gameLayerClass ... loader=" + ForbricDispatcher.class.getClassLoader()); }
 *     &#64;net.neoforged.fml.common.Mod("&lt;mod id&gt;")
 *     public ForbricDispatcher() { System.out.println("FORBRIC_BOOTSTRAP dispatcher=&lt;mod id&gt; thread=" + Thread.currentThread().getName()); }
 * }
 * </pre>
 *
 * <p>Wave 2 replaces the constructor body with real Fabric entrypoint invocation. The class
 * is deliberately reachable from the game layer and <strong>not</strong> from the shim, so
 * this file is the seam.
 */
final class DispatcherFactory {
    private DispatcherFactory() {}

    /**
     * @param modId the FML mod id, which is exactly what {@code @Mod.value()} must equal
     * @return the bytes of the generated class file
     */
    static byte[] generate(String modId, String internalName) {
        var cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);

        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);

        cw.visitSource("ForbricDispatcher.java", null);

        // @net.neoforged.fml.common.Mod("<modId>")
        // Only "value" is emitted: Mod.dist() defaults to {CLIENT, DEDICATED_SERVER} and
        // FML's scanner only records explicitly-present values, and
        // AutomaticEventSubscriber.getSides(null) returns all sides -- so omitting it is correct.
        var annotation = cw.visitAnnotation("Lnet/neoforged/fml/common/Mod;", true);
        annotation.visit("value", modId);
        annotation.visitEnd();

        emitStaticInitialiser(cw, modId, internalName);
        emitConstructor(cw, modId);

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void emitStaticInitialiser(ClassWriter cw, String modId, String internalName) {
        var mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        mv.visitCode();
        printPrefix(mv, "FORBRIC_BOOTSTRAP gameLayerClass " + modId + " loader=");
        // ForbricDispatcher.class.getClassLoader()
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitLdcInsn(Type.getObjectType(internalName));
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "print", "(Ljava/lang/String;)V", false);
        println(mv);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitConstructor(ClassWriter cw, String modId) {
        var mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        printPrefix(mv, "FORBRIC_BOOTSTRAP dispatcher=" + modId + " thread=");
        // Thread.currentThread().getName()
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Thread", "getName", "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "print", "(Ljava/lang/String;)V", false);
        println(mv);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void printPrefix(org.objectweb.asm.MethodVisitor mv, String text) {
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitLdcInsn(text);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "print", "(Ljava/lang/String;)V", false);
    }

    private static void println(org.objectweb.asm.MethodVisitor mv) {
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println", "()V", false);
    }
}
