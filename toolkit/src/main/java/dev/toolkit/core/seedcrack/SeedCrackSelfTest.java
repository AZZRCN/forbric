package dev.toolkit.core.seedcrack;

import java.util.ArrayList;
import java.util.List;

/**
 * Falsifiable offline proof of the seed-recovery core. No game process is
 * launched and no world is needed.
 *
 * <p>The game classes touched here are the real ones -
 * {@code WorldgenRandom}, {@code LegacyRandomSource} and
 * {@code RandomSpreadType} - through {@link GamePlacement}. The tool deliberately
 * does not load {@code StructurePlacement} offline (its static CODEC field needs
 * the item/block registries and, in this harness, a live FML loader); the exact
 * {@code getPotentialStructureChunk} anchor, the live placement-model
 * classification and the loaded-registry counts are produced by the in-game
 * proof {@code client/SeedCrackProof}. The offline test still proves:
 * <ol>
 *   <li>the toolkit's 48-bit LCG and mix equal the game's {@code WorldgenRandom}
 *       path on vanilla and custom parameters;</li>
 *   <li>for known seeds, observations computed with the game's random source are
 *       fed to the cracker and the true residue must come back;</li>
 *   <li>the two-observation-of-one-type case is reported with its exact
 *       candidate count (it is expected to be huge - that is the measurement);</li>
 *   <li>a synthetic custom salt/spacing/separation case (a mod's structure set)
 *       also recovers, proving the inversion is parameter-driven;</li>
 *   <li>a wrong observation produces no candidate and asserts no seed.</li>
 * </ol>
 *
 * <p>The heavy two-shipwreck case (2.2e11 draws) is gated behind
 * {@code -Dtoolkit.seedcrack.heavy=true}; the measured numbers are recorded in
 * {@code docs/SEED-CRACK.md}.
 */
public final class SeedCrackSelfTest {

    private static int checks;
    private static int failures;

    private SeedCrackSelfTest() {}

    public static void main(String[] args) {
        boolean heavy = Boolean.getBoolean("toolkit.seedcrack.heavy");

        // ---- 0. the LCG inverse is real
        check("multiplier * inverse == 1 mod 2^48",
                1L, (LcgMath.MULTIPLIER * LcgMath.MULTIPLIER_INV) & LcgMath.MASK);

        // ---- 1. the toolkit LCG/mix equals the game's WorldgenRandom path
        int anchored = 0;
        for (StructurePlacementSpec spec : allBuiltin()) {
            for (long seed : new long[]{0L, 1L, 20261006L, 0x5EED1234L, -1L, 0x0123456789ABL}) {
                for (int[] sector : new int[][]{{0, 0}, {3, -2}, {-5, 7}, {11, 13}, {-1, -1}}) {
                    int chunkX = sector[0] * spec.spacing();
                    int chunkZ = sector[1] * spec.spacing();
                    long game = GamePlacement.chunk(seed, spec, chunkX, chunkZ);
                    long mirror = LcgMath.mirrorPlacement(seed, spec, chunkX, chunkZ);
                    anchored++;
                    if (game != mirror) {
                        check("mirror == game WorldgenRandom path for " + spec.setId()
                                + " seed=" + seed + " sector=" + sector[0] + "," + sector[1], true, false);
                    }
                }
            }
        }
        check("mirror == game WorldgenRandom path on " + anchored + " points", true, anchored > 500);

        // ---- 2. placement-model logic and bytecode inspection (no game class load)
        StructurePlacementSpec village = find("minecraft:villages");
        PlacementModel vanillaModel = new PlacementModel("minecraft:villages",
                "net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement",
                PlacementModel.Classification.INVERTIBLE_VANILLA_MATH, village, false, true, 0,
                "test model", List.of("WorldgenRandom.setLargeFeatureWithSalt"));
        check("vanilla-math model is invertible", true, vanillaModel.invertible());
        check("vanilla-math model is crackable", true, vanillaModel.crackableByThisInverter());
        PlacementModel triangularModel = new PlacementModel("minecraft:ocean_monuments",
                "net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement",
                PlacementModel.Classification.INVERTIBLE_VANILLA_MATH,
                StructurePlacementSpec.builtinTriangularFallback().get(1), false, true, 0,
                "test model", List.of());
        check("triangular model is invertible", true, triangularModel.invertible());
        check("triangular model is verification-only for this inverter", false,
                triangularModel.crackableByThisInverter());
        PlacementModel divergentModel = new PlacementModel("test:divergent", "test.Divergent",
                PlacementModel.Classification.NOT_INVERTIBLE, village, true, false, 64,
                "diverges", List.of());
        check("divergent model is not invertible", false, divergentModel.invertible());
        List<String> refs = PlacementModelExtractor.constantPoolMethodReferences(LcgMath.class);
        check("bytecode constant-pool reader found method references", true, refs.size() > 3);
        check("bytecode reader names one of LcgMath's own methods", true,
                refs.stream().anyMatch(ref -> ref.contains("LcgMath.")));

        // ---- 3. host jar vanilla registry counts (structure_set JSON)
        int linear = StructurePlacementSpec.builtinLinearFallback().size();
        int triangular = StructurePlacementSpec.builtinTriangularFallback().size();
        int crackable = (int) StructurePlacementSpec.builtinLinearFallback().stream()
                .filter(StructurePlacementSpec::crackableByLinearScan).count();
        check("host jar vanilla LINEAR sets = 16", 16, linear);
        check("host jar vanilla TRIANGULAR sets = 3", 3, triangular);
        check("host jar crackable-by-inverter sets = 12", 12, crackable);
        report("host jar vanilla structure_set data: total=20 random-spread=" + (linear + triangular)
                + " (linear=" + linear + ", triangular=" + triangular + ") concentric=1;"
                + " invertible-by-LCG-math=" + (linear + triangular)
                + ", crackableByThisInverter=" + crackable);

        // ---- 4. recovery: vanilla village, enough observations to pin the residue
        for (long seed : new long[]{20261006L, 0x5EED1234L, -987654321L}) {
            runCase("village x10", seed, village, 10, 10, true);
        }

        // ---- 5. recovery: a synthetic modded structure set (custom salt/spacing/separation)
        StructurePlacementSpec modded = StructurePlacementSpec.linear(
                "testmod:custom_set", 48, 12, 1234567, "synthetic mod structure set for this self-test");
        for (long seed : new long[]{20261006L, 0x5EED1234L, 42L}) {
            runCase("custom-salt-mod x10", seed, modded, 10, 10, true);
        }

        // ---- 6. the honest two-observation-of-one-type case
        StructurePlacementSpec outpost = find("minecraft:pillager_outposts");
        runCase("outposts x2 (same type)", 20261006L, outpost, 2, 8, false);

        // ---- 7. mixed types narrow faster: 1 outpost + 3 shipwrecks
        StructurePlacementSpec shipwreck = find("minecraft:shipwrecks");
        for (long seed : new long[]{20261006L, 0x5EED1234L}) {
            List<StructureObservation> obs = new ArrayList<>();
            obs.addAll(observations(seed, outpost, 1, 8));
            obs.addAll(observations(seed, shipwreck, 3, 8));
            SeedCrack.Result result = SeedCrack.crack(obs, List.of(), seed & LcgMath.MASK,
                    SeedCrack.Options.defaultOptions());
            check("mixed 4-observation recovered residue", true, result.targetFound());
            check("mixed 4-observation candidate set is small", true, result.candidateCount() < 200_000);
            report("mixed pillager-outpost+3 shipwreck: " + result.summary());
        }

        // ---- 8. how much each extra observation narrows (same seed, same type)
        {
            long seed = 20261006L;
            List<StructureObservation> pool = observations(seed, village, 10, 10);
            for (int k : new int[]{6, 8, 10}) {
                SeedCrack.Result result = SeedCrack.crack(pool.subList(0, k), List.of(),
                        seed & LcgMath.MASK, SeedCrack.Options.defaultOptions());
                check("village x" + k + " keeps the true residue", true, result.targetFound());
                check("village x" + k + " scan completed", true, result.complete());
                report("narrowing village x" + k + ": candidates=" + result.candidateCount()
                        + " iterations=" + result.iterations() + " ms=" + result.elapsedMillis());
            }
        }

        // ---- 9. slime fusion narrows a candidate set
        {
            long seed = 20261006L;
            List<StructureObservation> structures = new ArrayList<>();
            structures.addAll(observations(seed, outpost, 1, 8));
            structures.addAll(observations(seed, shipwreck, 3, 8));
            SeedCrack.Result before = SeedCrack.crack(structures, List.of(), -1,
                    SeedCrack.Options.defaultOptions());
            List<SlimeObservation> slime = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                int cx = i * 7 - 33;
                int cz = i * 5 - 21;
                slime.add(new SlimeObservation(cx, cz,
                        dev.toolkit.core.worldpredict.WorldPredict.slimeChunk(cx, cz, seed),
                        "entity observation in the loaded chunk"));
            }
            SeedCrack.Result after = SeedCrack.crack(structures, slime, seed & LcgMath.MASK,
                    SeedCrack.Options.defaultOptions());
            check("slime fusion keeps the true residue", true, after.targetFound());
            check("slime fusion narrows the set", true, after.candidateCount() <= before.candidateCount());
            check("slime fusion does not verify a false candidate", 0, after.failedVerification());
            report("slime fusion: before=" + before.candidateCount() + " after=" + after.candidateCount());
        }

        // ---- 10. a wrong observation must produce no candidate, never a false seed
        {
            long seed = 20261006L;
            List<StructureObservation> obs = new ArrayList<>(observations(seed, outpost, 4, 8));
            StructureObservation good = obs.get(0);
            obs.set(0, StructureObservation.of(good.spec(), good.chunkX() + 1, good.chunkZ(),
                    StructureObservation.Evidence.BLOCK_EVIDENCE, "synthetic wrong block evidence"));
            SeedCrack.Result result = SeedCrack.crack(obs, List.of(), seed & LcgMath.MASK,
                    SeedCrack.Options.defaultOptions());
            check("a wrong observation yields no candidate", 0L, result.candidateCount());
            check("a wrong observation asserts no seed", false, result.targetFound());
        }

        // ---- 11. heavy: two shipwrecks of one type (gated; measured once)
        if (heavy) {
            for (long seed : new long[]{20261006L}) {
                runCase("shipwrecks x2 (same type, heavy)", seed, shipwreck, 2, 8, false);
            }
        } else {
            report("heavy two-shipwreck case skipped (pass -Dtoolkit.seedcrack.heavy=true to measure)");
        }

        System.out.println("[SeedCrackSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            System.exit(1);
        }
    }

    // --------------------------------------------------------------- helpers

    private static void runCase(String name, long seed, StructurePlacementSpec spec, int count,
                                int sectors, boolean expectSmall) {
        List<StructureObservation> obs = observations(seed, spec, count, sectors);
        SeedCrack.Result result = SeedCrack.crack(obs, List.of(), seed & LcgMath.MASK,
                SeedCrack.Options.defaultOptions());
        check(name + " recovered the true residue", true, result.targetFound());
        check(name + " scan completed", true, result.complete());
        check(name + " every stored candidate verifies", 0, result.failedVerification());
        if (expectSmall) {
            check(name + " candidate set is small", true, result.candidateCount() <= 32);
        }
        report(name + " seed=" + seed + ": " + result.summary());
    }

    /** Observations produced by the GAME's own WorldgenRandom path, not by the mirror. */
    private static List<StructureObservation> observations(long seed, StructurePlacementSpec spec,
                                                           int count, int sectors) {
        // Scattered sectors, not a line: sectors sharing one grid coordinate are a
        // weaker observation family (the mix differences are then all multiples of
        // one coefficient), and the self-test must not measure that artefact.
        int[][] grid = {
                {0, 0}, {3, -2}, {-5, 7}, {11, 13}, {-1, -1}, {8, 4}, {2, 9}, {-7, -3},
                {13, 1}, {-4, 6}, {6, -9}, {-11, 2}, {15, 15}, {-14, -14}, {9, -6}
        };
        List<StructureObservation> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int[] sector = grid[i % grid.length];
            int gx = sector[0] + (i / grid.length) * 3;
            int gz = sector[1] - (i / grid.length) * 2;
            long chunk = GamePlacement.chunk(seed, spec, gx * spec.spacing(), gz * spec.spacing());
            out.add(StructureObservation.of(spec, LcgMath.unpackX(chunk), LcgMath.unpackZ(chunk),
                    StructureObservation.Evidence.IMPORTED,
                    "synthetic observation from the game's WorldgenRandom placement path"));
        }
        return out;
    }

    private static StructurePlacementSpec find(String setId) {
        for (StructurePlacementSpec spec : allBuiltin()) {
            if (spec.setId().equals(setId)) {
                return spec;
            }
        }
        throw new IllegalArgumentException("no builtin spec " + setId);
    }

    private static List<StructurePlacementSpec> allBuiltin() {
        List<StructurePlacementSpec> all = new ArrayList<>(StructurePlacementSpec.builtinLinearFallback());
        all.addAll(StructurePlacementSpec.builtinTriangularFallback());
        return all;
    }

    private static void report(String line) {
        System.out.println("[SeedCrackSelfTest] " + line);
    }

    private static void check(String name, Object expected, Object actual) {
        checks++;
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("[SeedCrackSelfTest] FAIL " + name
                    + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void check(String name, int expected, int actual) {
        check(name, Integer.valueOf(expected), Integer.valueOf(actual));
    }

    private static void check(String name, long expected, long actual) {
        check(name, Long.valueOf(expected), Long.valueOf(actual));
    }

    private static void check(String name, boolean expected, boolean actual) {
        check(name, Boolean.valueOf(expected), Boolean.valueOf(actual));
    }
}
