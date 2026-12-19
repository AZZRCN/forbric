package dev.toolkit.client.rules;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which blocks x-ray keeps visible. Everything else is compiled as
 * {@code RenderShape.INVISIBLE}; the world data, collision and block entities are
 * untouched, so this is a render-side change only.
 *
 * <p>Results are cached per {@link Block} because this runs inside the chunk
 * compiler for every block of every rebuilt section.
 */
public final class XrayFilter {

    private static final Map<Block, Boolean> CACHE = new ConcurrentHashMap<>();

    private XrayFilter() {}

    public static boolean keep(Block block) {
        return CACHE.computeIfAbsent(block, XrayFilter::compute);
    }

    private static boolean compute(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        if (id == null) {
            return false;
        }
        String path = id.getPath();
        return path.contains("_ore")
                || path.equals("ancient_debris")
                || path.contains("spawner")
                || path.contains("chest")
                || path.contains("barrel")
                || path.contains("shulker")
                || path.contains("amethyst_cluster")
                || path.contains("budding_amethyst")
                || path.contains("portal_frame");
    }
}
