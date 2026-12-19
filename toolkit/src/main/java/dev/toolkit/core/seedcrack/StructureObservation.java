package dev.toolkit.core.seedcrack;

import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

/**
 * One structure position the client actually holds, plus where it came from.
 *
 * <p>An observation is the placement chunk, not a guessed block: the live
 * placement's {@code getPotentialStructureChunk} is a function of the seed and
 * the placement configuration only, so a chunk a structure really occupies is a
 * hard constraint. A wrong observation (for example a player-built imitation)
 * cannot make a wrong seed verify: it only makes the candidate set empty, and
 * the disclosure says so.
 *
 * <p>{@code livePlacement} is the placement object from the client's loaded
 * generator, when the observation came from a live world. Verification uses it
 * when present, so a modded placement that still uses vanilla mathematics is
 * verified by its own code; the offline self-test leaves it {@code null} and the
 * verifier builds the game's own placement from the numeric spec.
 */
public record StructureObservation(StructurePlacementSpec spec, int chunkX, int chunkZ,
                                   Evidence evidence, String provenance,
                                   StructurePlacement livePlacement) {

    /** Where the chunk coordinate came from. The provenance string says exactly how. */
    public enum Evidence {
        /** The game's own {@code StructureStart} for this chunk (integrated server / own world). */
        STRUCTURE_START,
        /** The server's own {@code /locate} answer, read from chat; the client received it. */
        LOCATE_RESPONSE,
        /** A generation-determined block pattern in a loaded chunk (heuristic chunk recovery). */
        BLOCK_EVIDENCE,
        /** Imported from a file or typed by the user; provenance names the source. */
        IMPORTED
    }

    public StructureObservation {
        if (spec == null || evidence == null || provenance == null) {
            throw new IllegalArgumentException("a structure observation needs spec, evidence and provenance");
        }
    }

    public static StructureObservation of(StructurePlacementSpec spec, int chunkX, int chunkZ,
                                          Evidence evidence, String provenance) {
        return new StructureObservation(spec, chunkX, chunkZ, evidence, provenance, null);
    }

    public int gridX() {
        return Math.floorDiv(this.chunkX, this.spec.spacing());
    }

    public int gridZ() {
        return Math.floorDiv(this.chunkZ, this.spec.spacing());
    }

    /** The first {@code nextInt(spacing - separation)} the placement RNG must have produced. */
    public int offsetX() {
        return this.chunkX - gridX() * this.spec.spacing();
    }

    public int offsetZ() {
        return this.chunkZ - gridZ() * this.spec.spacing();
    }

    public boolean consistent() {
        int w = this.spec.window();
        return offsetX() >= 0 && offsetX() < w && offsetZ() >= 0 && offsetZ() < w;
    }

    /** The {@code seed + constant} addend this observation contributes. */
    public long combinedConstant() {
        return ((long) gridX() * LcgMath.X_COEFF
                + (long) gridZ() * LcgMath.Z_COEFF
                + this.spec.salt()) & LcgMath.MASK;
    }

    /** True when this observed chunk is the placement chunk the mirror computes for {@code seed}. */
    public boolean matches(long seedResidue) {
        long packed = LcgMath.mirrorPlacement(seedResidue, this.spec, this.chunkX, this.chunkZ);
        return LcgMath.unpackX(packed) == this.chunkX && LcgMath.unpackZ(packed) == this.chunkZ;
    }

    public String describe() {
        return this.spec.setId() + " chunk(" + this.chunkX + "," + this.chunkZ + ")"
                + " [" + this.evidence.name().toLowerCase() + ": " + this.provenance + "]";
    }
}
