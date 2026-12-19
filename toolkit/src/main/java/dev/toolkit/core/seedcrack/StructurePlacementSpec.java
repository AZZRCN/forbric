package dev.toolkit.core.seedcrack;

import java.util.List;

/**
 * One structure-set placement as numeric data: spacing, separation, salt and
 * spread type.
 *
 * <p>Nothing here is assumed to be vanilla. A live game must read these numbers
 * from the placement object of the loaded generator
 * ({@link PlacementModelExtractor}); the table at the bottom is a fallback copy
 * of the host jar's {@code structure_set} JSON for the offline self-test, not a
 * model of the world.
 *
 * <p>The game's own {@code RandomSpreadStructurePlacement} does not implement any
 * algorithm of its own: {@code spacing}, {@code separation}, {@code salt} and
 * {@code spread_type} are the data below, and the self-test proves that
 * {@link LcgMath#mirrorPlacement} agrees with the game's
 * {@code getPotentialStructureChunk} for every entry.
 */
public record StructurePlacementSpec(String setId, int spacing, int separation, int salt,
                                     int spreadType, String provenance) {

    public static final int LINEAR = 0;
    public static final int TRIANGULAR = 1;

    public StructurePlacementSpec {
        if (setId == null || provenance == null) {
            throw new IllegalArgumentException("a placement spec needs an id and provenance");
        }
        if (spacing <= separation || separation < 0) {
            throw new IllegalArgumentException("spacing must be larger than separation");
        }
    }

    /** The size of the offset window the placement RNG draws from. */
    public int window() {
        return this.spacing - this.separation;
    }

    /** Number of low bits of the output that are determined by low seed bits. */
    public int evenBits() {
        return LcgMath.v2(window());
    }

    /** The odd cofactor of the offset window; the part that needs a high-bit search. */
    public int oddWindow() {
        return window() >> evenBits();
    }

    public boolean crackableByLinearScan() {
        int w = window();
        // A power-of-two window takes BitRandomSource's other branch
        // ((bound * next(31)) >> 31), whose output is the HIGH bits of the draw,
        // not the modulo this inverter solves. Such a set is verification-only.
        return this.spreadType == LINEAR && w > 1 && (w & (w - 1)) != 0;
    }

    public boolean triangular() {
        return this.spreadType == TRIANGULAR;
    }

    public static StructurePlacementSpec linear(String setId, int spacing, int separation,
                                                int salt, String provenance) {
        return new StructurePlacementSpec(setId, spacing, separation, salt, LINEAR, provenance);
    }

    /**
     * The host jar's vanilla LINEAR placements, copied from its structure_set
     * data. A live game reads the same numbers from its loaded registry; this
     * table is the offline self-test's fallback and a sanity reference.
     */
    public static List<StructurePlacementSpec> builtinLinearFallback() {
        String p = "minecraft-patched-26.2.0.88.jar data/minecraft/worldgen/structure_set/*.json";
        return List.of(
                linear("minecraft:villages", 34, 8, 10387312, p),
                linear("minecraft:trail_ruins", 34, 8, 83469867, p),
                linear("minecraft:ruined_portals", 40, 15, 34222645, p),
                linear("minecraft:pillager_outposts", 32, 8, 165745296, p),
                linear("minecraft:swamp_huts", 32, 8, 14357620, p),
                linear("minecraft:desert_pyramids", 32, 8, 14357617, p),
                linear("minecraft:igloos", 32, 8, 14357618, p),
                linear("minecraft:jungle_temples", 32, 8, 14357619, p),
                linear("minecraft:nether_complexes", 27, 4, 30084232, p),
                linear("minecraft:trial_chambers", 34, 12, 94251327, p),
                linear("minecraft:shipwrecks", 24, 4, 165745295, p),
                linear("minecraft:ancient_cities", 24, 8, 20083232, p),
                linear("minecraft:ocean_ruins", 20, 8, 14357621, p),
                linear("minecraft:nether_fossils", 2, 1, 14357921, p),
                linear("minecraft:mineshafts", 1, 0, 0, p),
                linear("minecraft:buried_treasures", 1, 0, 0, p));
    }

    /** The host jar's vanilla TRIANGULAR placements; verified by the game code but not cracked offline. */
    public static List<StructurePlacementSpec> builtinTriangularFallback() {
        String p = "minecraft-patched-26.2.0.88.jar data/minecraft/worldgen/structure_set/*.json";
        return List.of(
                new StructurePlacementSpec("minecraft:woodland_mansions", 80, 20, 10387319, TRIANGULAR, p),
                new StructurePlacementSpec("minecraft:ocean_monuments", 32, 5, 10387313, TRIANGULAR, p),
                new StructurePlacementSpec("minecraft:end_cities", 20, 11, 10387313, TRIANGULAR, p));
    }
}
