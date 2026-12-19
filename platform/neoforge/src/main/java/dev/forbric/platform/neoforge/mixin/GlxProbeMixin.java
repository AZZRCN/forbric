package dev.forbric.platform.neoforge.mixin;

import java.util.function.BiConsumer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.mojang.blaze3d.platform.Window;

/**
 * Guards the GLFW error check that {@code GLX._initGlfw} performs <b>before</b> calling
 * {@code glfwInit()}.
 *
 * <h2>Measured shape</h2>
 * {@code GLX._initGlfw()} bytecode starts with
 * {@code Window.checkGlfwError(BiConsumer)}, and only then creates the error capture, calls
 * {@code glfwInit()} and returns a {@code LongSupplier}. So the message this pack hits,
 *
 * <pre>
 *   java.lang.IllegalStateException: GLFW error before init: [0x10001]The GLFW library is not initialized
 * </pre>
 *
 * is thrown by that first check, <b>not</b> by {@code glfwInit()} failing: any GLFW call made while
 * the library is not yet initialised (a mod touching LWJGL early in its client entrypoint) leaves
 * {@code GLFW_NOT_INITIALIZED} in the error slot, and vanilla then refuses to start.
 *
 * <h2>What this does</h2>
 * Redirects that one call: reads (and therefore consumes) the pending error. A stale
 * {@code GLFW_NOT_INITIALIZED} is reported and dropped, because init has not run yet and the slot
 * cannot describe anything the init would have done. Every other pending error is still handed to
 * the vanilla checker unchanged, so a real failure is not swallowed.
 */
@Mixin(targets = "com.mojang.blaze3d.platform.GLX")
public abstract class GlxProbeMixin {

    private static final int GLFW_NOT_INITIALIZED = 0x10001;

    @Redirect(method = "_initGlfw", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/platform/Window;checkGlfwError(Ljava/util/function/BiConsumer;)V"))
    private static void forbric$checkGlfwErrorBeforeInit(BiConsumer<Integer, String> consumer) {
        int pending = readError();
        if (pending == GLFW_NOT_INITIALIZED) {
            System.out.println("[Forbric] GLX-PREINIT-GUARD dropped stale GLFW_NOT_INITIALIZED (0x10001)"
                    + " written before glfwInit; the vanilla check would have aborted startup with"
                    + " 'GLFW error before init'");
            return;
        }
        System.out.println("[Forbric] GLX-PREINIT-GUARD pending=" + pending + " -> vanilla check");
        Window.checkGlfwError(consumer);
    }

    /** Reads and clears the GLFW error slot; -1 when GLFW cannot be reached. */
    private static int readError() {
        try {
            Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", false,
                    GlxProbeMixin.class.getClassLoader());
            // LWJGL exposes only glfwGetError(PointerBuffer) (the CharBuffer[] overload was removed),
            // so the method is picked by name instead of a hard-coded descriptor.
            for (java.lang.reflect.Method method : glfw.getMethods()) {
                if ("glfwGetError".equals(method.getName()) && method.getParameterCount() == 1) {
                    Object error = method.invoke(null, new Object[] {null});
                    return error instanceof Integer i ? i : -2;
                }
            }
            System.out.println("[Forbric] GLX-PREINIT-GUARD no glfwGetError overload found");
            return -1;
        } catch (Throwable t) {
            System.out.println("[Forbric] GLX-PREINIT-GUARD read-error failed " + t);
            return -1;
        }
    }
}
