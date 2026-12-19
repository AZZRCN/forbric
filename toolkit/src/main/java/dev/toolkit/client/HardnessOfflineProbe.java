package dev.toolkit.client;

import dev.toolkit.core.GraphNode;
import dev.toolkit.core.GraphWalker;
import dev.toolkit.core.ReflectAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Offline (no game window) check against the REAL game classes: bootstrap the
 * registries, take the canonical sandstone state, edit its final
 * {@code destroySpeed} through the generic graph editor, and read the value the
 * break logic consumes through {@code getDestroySpeed}.
 *
 * <p>In a plain JVM the registry bootstrap may still demand a live FML loader;
 * in that case this probe reports SKIP instead of pretending to have run. The
 * authoritative break-time measurement is the in-game one.
 */
public final class HardnessOfflineProbe {

    private HardnessOfflineProbe() {}

    public static void main(String[] args) throws Exception {
        try {
            net.minecraft.server.Bootstrap.bootStrap();
        } catch (Throwable failure) {
            System.out.println("[HardnessProbe] SKIP: registry bootstrap needs a live FML loader in this JVM: " + failure);
            System.out.println("[HardnessProbe] SKIP (the in-game measurement is the authoritative proof)");
            return;
        }

        BlockState state = Blocks.SANDSTONE.defaultBlockState();
        float before = state.getDestroySpeed(null, null);
        System.out.println("[HardnessProbe] class=" + state.getClass().getName()
                + " state=" + state
                + " field=" + ReflectAccess.findField(state.getClass(), "destroySpeed")
                + " consumerBefore=" + before);

        GraphWalker walker = new GraphWalker(6, 300, 20000, 120, false);
        GraphNode root = walker.root(state);
        GraphNode node = null;
        for (GraphNode child : root.children()) {
            if (child.segment() != null && "destroySpeed".equals(child.segment().field)) {
                node = child;
                break;
            }
        }
        if (node == null) {
            System.out.println("[HardnessProbe] FAIL: generic walk did not find destroySpeed");
            System.exit(2);
        }
        GraphNode.WriteOutcome outcome = node.write("0.15");
        float after = state.getDestroySpeed(null, null);
        System.out.println("[HardnessProbe] path=" + node.path()
                + " mechanism=" + outcome.mechanism()
                + " ok=" + outcome.ok()
                + " consumerAfter=" + after);
        boolean pass = outcome.ok()
                && outcome.mechanism().equals("Unsafe")
                && Math.abs(before - 0.8F) < 1.0E-6F
                && Math.abs(after - 0.15F) < 1.0E-6F;
        System.out.println("[HardnessProbe] " + (pass ? "PASS" : "FAIL"));
        if (!pass) {
            System.exit(3);
        }
    }
}
