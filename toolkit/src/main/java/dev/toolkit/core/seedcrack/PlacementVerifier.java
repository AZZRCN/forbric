package dev.toolkit.core.seedcrack;

import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

import java.util.List;
import java.util.Map;

/**
 * The exact verifier. A candidate is only reported when the GENERATION CODE the
 * client actually has reproduces every observation - not the toolkit's mirror.
 *
 * <p>Two paths, both exact:
 * <ul>
 *   <li>live observation: the loaded placement object's own
 *       {@code getPotentialStructureChunk} is called. This is what makes
 *       verification work for modded worlds whose placement is an override:
 *       the client has the same generator, so it can run it.</li>
 *   <li>offline observation: the game's own {@code WorldgenRandom} and
 *       {@code RandomSpreadType} are called through {@link GamePlacement}; the
 *       in-game proof additionally anchors the exact
 *       {@code getPotentialStructureChunk} method.</li>
 * </ul>
 *
 * <p>No world, chunk, registry lookup or server is touched; no packet is sent.
 */
public final class PlacementVerifier {

    private PlacementVerifier() {}

    /** The placement the verifier will call for a live observation. */
    public static StructurePlacement livePlacement(StructureObservation obs) {
        return obs.livePlacement();
    }

    /** True when the generation code puts the observed chunk exactly where the observation says. */
    public static boolean verifyOne(StructureObservation obs, long seed) {
        if (obs.livePlacement() != null) {
            return verifyOne(obs.livePlacement(), seed, obs);
        }
        return GamePlacement.matches(seed, obs.spec(), obs.chunkX(), obs.chunkZ());
    }

    /** True when the given placement object reproduces the observation. */
    public static boolean verifyOne(StructurePlacement placement, long seed, StructureObservation obs) {
        if (!(placement instanceof RandomSpreadStructurePlacement spread)) {
            return false;
        }
        var chunk = spread.getPotentialStructureChunk(seed, obs.chunkX(), obs.chunkZ());
        return chunk.x() == obs.chunkX() && chunk.z() == obs.chunkZ();
    }

    /** Why a candidate failed, or {@code null} when it reproduces everything. */
    public static String firstFailure(long seed, List<StructureObservation> observations,
                                      List<? extends ExtraConstraint> extras) {
        for (StructureObservation obs : observations) {
            if (!obs.consistent()) {
                return "observation " + obs.describe() + " is not a valid placement chunk"
                        + " (offset outside spacing-separation); the evidence is wrong";
            }
            if (obs.livePlacement() != null
                    && !(obs.livePlacement() instanceof RandomSpreadStructurePlacement)) {
                return "the loaded placement " + obs.livePlacement().getClass().getName()
                        + " is not a RandomSpreadStructurePlacement; this verifier does not implement"
                        + " its placement predicate";
            }
            if (!verifyOne(obs, seed)) {
                return "the loaded placement does not reproduce " + obs.describe();
            }
        }
        for (ExtraConstraint extra : extras) {
            if (!extra.test(seed)) {
                return "constraint failed: " + extra.describe() + " [" + extra.provenance() + "]";
            }
        }
        return null;
    }

    public static boolean verifyAll(long seed, List<StructureObservation> observations,
                                    List<? extends ExtraConstraint> extras) {
        return firstFailure(seed, observations, extras) == null;
    }

    /**
     * Verification against explicit live placements by set id. Used when the
     * caller holds the loaded generator but an observation did not capture a
     * live object (for example observations imported from a file).
     */
    public static boolean verifyAll(long seed, List<StructureObservation> observations,
                                    List<? extends ExtraConstraint> extras,
                                    Map<String, StructurePlacement> liveBySet) {
        for (StructureObservation obs : observations) {
            StructurePlacement live = obs.livePlacement() != null
                    ? obs.livePlacement() : liveBySet.get(obs.spec().setId());
            if (live != null) {
                if (!verifyOne(live, seed, obs)) {
                    return false;
                }
            } else if (!GamePlacement.matches(seed, obs.spec(), obs.chunkX(), obs.chunkZ())) {
                return false;
            }
        }
        for (ExtraConstraint extra : extras) {
            if (!extra.test(seed)) {
                return false;
            }
        }
        return true;
    }
}
