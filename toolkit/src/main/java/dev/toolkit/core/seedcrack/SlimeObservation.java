package dev.toolkit.core.seedcrack;

/**
 * A slime-chunk observation. The game's predicate is
 * {@code WorldgenRandom.seedSlimeChunk(x, z, seed, 987234911L).nextInt(10) == 0},
 * which - like structure placement - only uses the seed modulo 2^48.
 *
 * <p>The client can legitimately hold this: a slime that spawns in a chunk the
 * player stands in is generation evidence the player observed. Each observation
 * is about one bit, so slime data narrows a candidate set but cannot drive the
 * search on its own at a useful cost.
 */
public record SlimeObservation(int chunkX, int chunkZ, boolean slime, String provenance)
        implements ExtraConstraint {

    public SlimeObservation {
        if (provenance == null) {
            throw new IllegalArgumentException("a slime observation needs provenance");
        }
    }

    @Override
    public boolean test(long seedResidue) {
        return dev.toolkit.core.worldpredict.WorldPredict.slimeChunk(this.chunkX, this.chunkZ, seedResidue)
                == this.slime;
    }

    @Override
    public String describe() {
        return "slime chunk(" + this.chunkX + "," + this.chunkZ + ")=" + this.slime;
    }
}
