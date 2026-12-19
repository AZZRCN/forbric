package dev.toolkit.core.seedcrack;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;

/**
 * The game's own placement mathematics, callable without a world and without
 * bootstrapping the item/block registries.
 *
 * <p>It calls the game's {@link WorldgenRandom#setLargeFeatureWithSalt} and the
 * game's {@link RandomSpreadType#evaluate}; only the sector arithmetic that
 * {@code RandomSpreadStructurePlacement.getPotentialStructureChunk} performs
 * around those calls is repeated here (floor division, the spaced-grid multiply
 * and the chunk). The offline self-test therefore anchors the toolkit's LCG and
 * mix against the game's real random source, and the in-game proof
 * ({@code SeedCrackProof}) additionally anchors the exact
 * {@code getPotentialStructureChunk} method itself.
 *
 * <p>This deliberately does not touch {@code StructurePlacement}: loading that
 * class initialises its CODEC field, which needs the built-in registries and in
 * this harness a live FML loader. Placement objects are used only when a live
 * world is present.
 */
public final class GamePlacement {

    private GamePlacement() {}

    public static long chunk(long seed, StructurePlacementSpec spec, int sourceX, int sourceZ) {
        int spacing = spec.spacing();
        int gridX = Math.floorDiv(sourceX, spacing);
        int gridZ = Math.floorDiv(sourceZ, spacing);
        WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
        random.setLargeFeatureWithSalt(seed, gridX, gridZ, spec.salt());
        int limit = spec.window();
        RandomSpreadType type = spec.triangular() ? RandomSpreadType.TRIANGULAR : RandomSpreadType.LINEAR;
        int spreadX = type.evaluate(random, limit);
        int spreadZ = type.evaluate(random, limit);
        return LcgMath.pack(gridX * spacing + spreadX, gridZ * spacing + spreadZ);
    }

    /** True when the game's mix+LCG (via {@code WorldgenRandom}) puts the observed chunk at that chunk. */
    public static boolean matches(long seed, StructurePlacementSpec spec, int chunkX, int chunkZ) {
        long packed = chunk(seed, spec, chunkX, chunkZ);
        return LcgMath.unpackX(packed) == chunkX && LcgMath.unpackZ(packed) == chunkZ;
    }

    /** The raw two draws, exposed for the self-test's LCG cross-check. */
    public static int[] draws(long seed, StructurePlacementSpec spec, int gridX, int gridZ) {
        WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
        random.setLargeFeatureWithSalt(seed, gridX, gridZ, spec.salt());
        int limit = spec.window();
        RandomSource source = random;
        RandomSpreadType type = spec.triangular() ? RandomSpreadType.TRIANGULAR : RandomSpreadType.LINEAR;
        int x = type.evaluate(source, limit);
        int z = type.evaluate(source, limit);
        return new int[]{x, z};
    }
}
