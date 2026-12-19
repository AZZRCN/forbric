package dev.forbric.platform.neoforge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/**
 * Answers "did Sodium build and upload chunk meshes, and is the middle of the screen showing
 * geometry?" <b>with numbers, so it does not need a human at the window.</b>
 *
 * <h2>Why this exists</h2>
 *
 * <p>The acceptance question for this project is "Sodium renders terrain". A person looking at the
 * window can answer it; a log cannot, because Sodium logs only worker-thread start/stop and per-task
 * failures. When nobody is watching - and during a long unattended run there is nobody - "no crash"
 * silently becomes "it rendered", which is the failure mode this project exists to catch.
 *
 * <h2>What it measures, and why those two things</h2>
 *
 * <p>It reads two public accessors on Sodium's own {@code RenderSectionManager}, by reflection, so
 * there is <b>no compile dependency on Sodium and no Mixin class</b> (and therefore no Minecraft
 * class is made to reference a mixin class):
 *
 * <ul>
 *   <li>{@code getTotalSections()} - {@code renderSections.size()}, how many sections the world has
 *       handed Sodium. Non-zero means a world exists;</li>
 *   <li>{@code getVisibleChunkCount()} - the sum of {@code ChunkRenderList.getSectionsWithGeometryCount()}
 *       over the render lists, i.e. sections that <b>have built geometry and are in the draw
 *       list.</b> Its bytecode is {@code iconst_0; istore; getfield renderLists; iterate;
 *       getSectionsWithGeometryCount; iadd} - measured with {@code javap}, not inferred.</li>
 * </ul>
 *
 * <p>So the three states are distinguishable, which is the whole point:
 *
 * <pre>
 *   total=0              -> no world at all; nothing can be said about rendering
 *   total&gt;0, visible=0 -> the world is there, but no mesh reached the draw list
 *   visible&gt;0          -> meshes were compiled AND uploaded AND entered the draw list
 * </pre>
 *
 * <p><b>A third accessor was written and then deleted.</b> An attempt to count
 * {@code RenderSection.isBuilt()} by walking {@code getRenderSection(x,y,z)} over a guessed grid
 * reported {@code 0} in the same tick that {@code getVisibleChunkCount()} reported {@code 192}. One of
 * the two was wrong, the coordinate convention of that walk was never verified, and a number that
 * contradicts the primary measurement is worse than no number. It is gone rather than published.
 *
 * <h2>What it does NOT prove, stated exactly</h2>
 *
 * <p>{@code visible > 0} proves geometry is in the draw list. It does <b>not</b> prove a pixel
 * reached the framebuffer: the draw call can still be culled, the camera can be inside a block, the
 * window can be minimised, and the pass after this one can fail. That gap is closed by the
 * framebuffer sample in the same report, and by nothing else.
 *
 * <p>The framebuffer sample reads four points on the main framebuffer <b>after</b> the frame has been
 * drawn and reports each RGB. Sky, void and geometry are then three different answers rather than
 * three opinions:
 *
 * <ul>
 *   <li>the sample is taken at the end of a client tick, which is after {@code RenderSystem.flipFrame}
 *       for the frame that just completed - the back buffer has been swapped and the front buffer
 *       holds the finished frame;</li>
 *   <li>if the readback returns all zeros the report says {@code UNREADABLE} rather than pretending
 *       zero means black terrain, because "the buffer could not be read" and "the buffer is black"
 *       are different claims;</li>
 *   <li>a point on the horizon band is sampled as well as the centre: a camera looking at the sky
 *       above a rendered world has geometry below the centre line, so the centre alone can report
 *       sky while terrain is drawn.</li>
 * </ul>
 *
 * <h2>Off by default</h2>
 *
 * <p>Everything here is gated on {@code -Dforbric.sodiumTerrainProbe=true}. With it unset the
 * subscriber registers, does one boolean test per tick and returns. It never loads a Sodium class
 * and never calls into GL.
 */
@EventBusSubscriber(modid = ForbricNeoForge.MOD_ID, value = Dist.CLIENT)
public final class SodiumTerrainProbe {

    /** Turn the probe on: {@code -Dforbric.sodiumTerrainProbe=true}. */
    public static final String PROP_ENABLED = "forbric.sodiumTerrainProbe";

    /** How often to report, in client ticks. */
    private static final int EVERY_TICKS = 40;

    private static final String TOKEN = "FORBRIC-SODIUM-TERRAIN";

    private SodiumTerrainProbe() {}

    /** Counted so a reader can tell "ran and found nothing" from "never ran". */
    private static int ticks;

    private static boolean reportedOnce;

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!Boolean.getBoolean(PROP_ENABLED)) {
            return;
        }
        ticks++;
        if (ticks % EVERY_TICKS != 0) {
            return;
        }
        report();
    }

    private static void report() {
        try {
            Object manager = renderSectionManager();
            if (manager == null) {
                log("visibleSections=? totalSections=? state=NO-RENDER-SECTION-MANAGER"
                        + " ticks=" + ticks + " note=no world has been given to Sodium yet");
                return;
            }
            int total = intCall(manager, "getTotalSections");
            int visible = intCall(manager, "getVisibleChunkCount");
            String state;
            if (total == 0) {
                state = "NO-WORLD";
            } else if (visible == 0) {
                state = "WORLD-BUT-NOTHING-IN-THE-DRAW-LIST";
            } else {
                state = "MESHES-COMPILED-AND-IN-THE-DRAW-LIST";
            }
            reportedOnce = true;
            log("visibleSections=" + visible + " totalSections=" + total
                    + " state=" + state + " ticks=" + ticks);
            log(framebuffer());
        } catch (Throwable t) {
            // A probe must never be able to break the run it is measuring.
            log("state=PROBE-FAILED reason=" + t.getClass().getName() + ": " + t.getMessage());
        }
    }

    /**
     * Sodium's {@code RenderSectionManager}, reached through its own public
     * {@code SodiumWorldRenderer.instanceNullable()} and one private field.
     *
     * <p>No Mixin, no access widener, no compile-time Sodium dependency - which is why this can live
     * in the platform module without making any Minecraft class reference a mixin class.
     */
    private static Object renderSectionManager() throws Exception {
        Class<?> worldRendererClass = Class.forName(
                "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
        Object world = worldRendererClass.getMethod("instanceNullable").invoke(null);
        if (world == null) {
            return null;
        }
        Field field = worldRendererClass.getDeclaredField("renderSectionManager");
        field.setAccessible(true);
        return field.get(world);
    }

    private static int intCall(Object target, String name) throws Exception {
        Method method = target.getClass().getMethod(name);
        return ((Number) method.invoke(target)).intValue();
    }

    // ------------------------------------------------------------------
    // Framebuffer
    // ------------------------------------------------------------------

    /**
     * Reads the main framebuffer at four points and reports each RGB.
     *
     * <p>Uses {@code GL11.glReadPixels} on the currently bound read buffer, which during the end of a
     * client tick is the main framebuffer holding the frame that was just presented.
     */
    private static String framebuffer() {
        int width;
        int height;
        try {
            width = (Integer) Class.forName("com.mojang.blaze3d.platform.Window")
                    .getMethod("getWidth").invoke(window());
            height = (Integer) Class.forName("com.mojang.blaze3d.platform.Window")
                    .getMethod("getHeight").invoke(window());
        } catch (Throwable t) {
            return TOKEN + " framebuffer=UNAVAILABLE reason=no-window (" + t.getClass().getSimpleName() + ")";
        }
        if (width <= 0 || height <= 0) {
            return TOKEN + " framebuffer=UNAVAILABLE reason=window-is-" + width + "x" + height;
        }
        StringBuilder sb = new StringBuilder(TOKEN).append(" framebuffer=").append(width).append('x')
                .append(height);
        int[][] points = {
                {width / 2, height / 2, 'C'},                 // centre
                {width / 2, (int) (height * 0.62), 'H'},      // above centre: the horizon band
                {width / 2, (int) (height * 0.82), 'S'},      // near the top: sky
                {(int) (width * 0.25), (int) (height * 0.80), 'L'},
        };
        boolean anyNonZero = false;
        for (int[] point : points) {
            int[] rgb = readPixel(point[0], point[1]);
            if (rgb == null) {
                sb.append(" p").append((char) point[2]).append("=UNREADABLE");
                continue;
            }
            if (rgb[0] != 0 || rgb[1] != 0 || rgb[2] != 0) {
                anyNonZero = true;
            }
            sb.append(" p").append((char) point[2]).append('(').append(point[0]).append(',')
                    .append(point[1]).append(")=(").append(rgb[0]).append(',').append(rgb[1])
                    .append(',').append(rgb[2]).append(')');
        }
        if (!anyNonZero) {
            // Saying "black" here would be a claim this probe cannot support: a readback that returns
            // zeros everywhere is at least as likely to be a readback that did not happen.
            sb.append(" readback=ALL-ZERO note=this-is-not-evidence-of-a-black-screen");
        }
        return sb.toString();
    }

    private static Object window() throws Exception {
        Object minecraft = Class.forName("net.minecraft.client.Minecraft")
                .getMethod("getInstance").invoke(null);
        return minecraft.getClass().getMethod("getWindow").invoke(minecraft);
    }

    /** One pixel, as {r,g,b}. Returns null when the read could not be performed. */
    private static int[] readPixel(int x, int y) {
        try {
            Class<?> gl = Class.forName("org.lwjgl.opengl.GL11");
            Method readPixels = gl.getMethod("glReadPixels", int.class, int.class, int.class,
                    int.class, int.class, int.class, java.nio.ByteBuffer.class);
            ByteBuffer buffer = ByteBuffer.allocateDirect(3);
            readPixels.invoke(null, x, y, 1, 1, 0x1907 /* GL_RGB */, 0x1401 /* GL_UNSIGNED_BYTE */,
                    buffer);
            buffer.rewind();
            int r = buffer.get(0) & 0xFF;
            int g = buffer.get(1) & 0xFF;
            int b = buffer.get(2) & 0xFF;
            return new int[] {r, g, b};
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String message) {
        // Straight to stdout, in the same shape as the rest of the Forbric trace, so a grep for the
        // token finds it in the game log without any logger configuration.
        System.out.println("[Forbric] " + TOKEN + " " + message);
        System.out.flush();
    }
}
