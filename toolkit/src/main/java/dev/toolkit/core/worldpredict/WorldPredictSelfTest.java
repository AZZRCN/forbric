package dev.toolkit.core.worldpredict;

import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.DataScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline proof of the seed-derived world prediction model, with no game process.
 *
 * <p>It proves the parts that are pure math and data:
 * <ul>
 *   <li>the badge is derived from the row's {@link DataScope}, never hand-picked;</li>
 *   <li>the remote-server path is {@code NO DATA} on every row and carries no value;</li>
 *   <li>radius clamping, distance ordering and the eight-way direction;</li>
 *   <li>the game's own slime-chunk helper
 *       ({@code WorldgenRandom.seedSlimeChunk}) equals the published formula on a
 *       known seed and chunk set, and matches fixed expected coordinates.</li>
 * </ul>
 *
 * <p>The structure scan itself needs a live integrated server (it calls the
 * registry-backed {@code ChunkGeneratorStructureState}); that half is proven in
 * game, see {@code docs/WORLD-PREDICTION.md} and {@code evidence/seed-2026-12-05/}.
 */
public final class WorldPredictSelfTest {

    private static int checks;
    private static int failures;

    private WorldPredictSelfTest() {}

    public static void main(String[] args) {
        // ---- radius bounds
        check("radius 0 falls back to the default", 1024, WorldPredict.clampRadius(0));
        check("radius 1 clamps up to the minimum", 128, WorldPredict.clampRadius(1));
        check("radius 128 stays", 128, WorldPredict.clampRadius(128));
        check("radius 1024 stays", 1024, WorldPredict.clampRadius(1024));
        check("radius 4096 clamps down to the maximum", 2048, WorldPredict.clampRadius(4096));
        check("radius -5 falls back to the default", 1024, WorldPredict.clampRadius(-5));

        // ---- direction, all eight sectors
        check("direction north", "N", WorldPredict.direction(0, -1));
        check("direction north-east", "NE", WorldPredict.direction(1, -1));
        check("direction east", "E", WorldPredict.direction(1, 0));
        check("direction south-east", "SE", WorldPredict.direction(1, 1));
        check("direction south", "S", WorldPredict.direction(0, 1));
        check("direction south-west", "SW", WorldPredict.direction(-1, 1));
        check("direction west", "W", WorldPredict.direction(-1, 0));
        check("direction north-west", "NW", WorldPredict.direction(-1, -1));

        // ---- the game's own slime helper vs the published formula
        long seed = 20261006L;
        // Fixed expected values from the published formula (x, z, slime):
        // (0,0) no, (1,0) yes, (5,1) yes, (10,10) no. These are the known case
        // the in-game run then re-checks with the game's own spawn rule.
        check("slime (0,0) seed 20261006 is not a slime chunk", false, WorldPredict.slimeChunk(0, 0, seed));
        check("slime (1,0) seed 20261006 is a slime chunk", true, WorldPredict.slimeChunk(1, 0, seed));
        check("slime (5,1) seed 20261006 is a slime chunk", true, WorldPredict.slimeChunk(5, 1, seed));
        check("slime (10,10) seed 20261006 is not a slime chunk", false, WorldPredict.slimeChunk(10, 10, seed));
        int compared = 0;
        int mismatches = 0;
        int slimeCount = 0;
        for (int x = -16; x < 16; x++) {
            for (int z = -16; z < 16; z++) {
                boolean helper = WorldPredict.slimeChunk(x, z, seed);
                boolean mirror = WorldPredict.slimeChunkMirror(x, z, seed, WorldPredict.SLIME_SALT);
                compared++;
                if (helper != mirror) {
                    mismatches++;
                }
                if (helper) {
                    slimeCount++;
                }
            }
        }
        check("slime helper == published formula for " + compared + " chunks", 0, mismatches);
        check("slime helper is deterministic", WorldPredict.slimeChunk(1, 0, seed),
                WorldPredict.slimeChunk(1, 0, seed));
        check("slime density is plausible (not all/none)", true, slimeCount > 50 && slimeCount < 200);

        // ---- badge derivation is the only source of a prediction badge
        check("present seed (integrated server) derives OK", Badge.OK,
                Badge.derive(DataScope.INTEGRATED_SERVER));
        check("remote-only seed derives NO DATA", Badge.UNAVAILABLE, Badge.derive(DataScope.REMOTE_ONLY));
        check("absent seed derives NO DATA", Badge.UNAVAILABLE, Badge.derive(DataScope.ABSENT));
        WorldPredict.SeedView integrated = new WorldPredict.SeedView(seed, DataScope.INTEGRATED_SERVER, "test");
        check("present seed view is present", true, integrated.present());
        check("present seed view badge is OK", Badge.OK, integrated.badge());
        check("present seed describe contains the value", true, integrated.describe().contains("20261006"));

        // ---- the remote boundary: every row NO DATA, no value, no structure list
        WorldPredict remote = WorldPredict.remote("minecraft:overworld");
        check("remote seed not present", false, remote.seed().present());
        check("remote scope is REMOTE_ONLY", DataScope.REMOTE_ONLY, remote.seed().scope());
        check("remote headline badge is NO DATA", Badge.UNAVAILABLE, remote.badge());
        check("remote has no structures", 0, remote.structures().size());
        check("remote is not exact", false, remote.exact());
        boolean allUnavailable = true;
        for (WorldPredict.Row row : remote.rows()) {
            allUnavailable &= row.scope() == DataScope.REMOTE_ONLY
                    && row.badge() == Badge.UNAVAILABLE;
        }
        check("every remote row is REMOTE_ONLY and derives NO DATA", true, allUnavailable);
        check("remote lines carry [NO DATA]", true, remote.lines().get(0).startsWith("[NO DATA/"));
        check("remote says why the seed is missing", true,
                String.join(" ", remote.notes()).contains("did not send"));

        // ---- distance ordering and per-row badge derivation on a present model
        List<WorldPredict.StructurePrediction> structures = new ArrayList<>();
        structures.add(structure("minecraft:village_plains", 20, 0, 328, 8, seed));
        structures.add(structure("minecraft:shipwreck", 5, 0, 88, 8, seed));
        structures.add(structure("minecraft:ruined_portal", 12, -3, 200, -40, seed));
        WorldPredict.SlimeChunk slime = new WorldPredict.SlimeChunk(0, 0, 8, 8, true, seed,
                DataScope.INTEGRATED_SERVER, "WorldgenRandom.seedSlimeChunk");
        WorldPredict present = WorldPredict.of("minecraft:overworld", integrated, structures, slime,
                1024, 33, false, 42L, List.of("test note"));
        check("present model is exact", true, present.exact());
        check("present model badge is OK", Badge.OK, present.badge());
        check("structures are sorted nearest first", "minecraft:shipwreck", present.structures().get(0).structureId());
        check("second nearest", "minecraft:ruined_portal", present.structures().get(1).structureId());
        check("third nearest", "minecraft:village_plains", present.structures().get(2).structureId());
        check("first distance is 88.9", true, Math.abs(present.structures().get(0).distance() - 88.91) < 0.05);
        check("header carries the radius", true, present.headerLines().get(1).contains("radius: 1024"));
        boolean presentRowsOk = true;
        for (WorldPredict.Row row : present.rows()) {
            presentRowsOk &= row.badge() == Badge.derive(row.scope());
        }
        check("every present row's badge equals Badge.derive(row.scope)", true, presentRowsOk);
        check("body carries the slime readout", true,
                String.join(" ", present.lines()).contains("SLIME CHUNK"));
        check("confidence line names the game calls", true,
                present.confidenceLine().contains("seedSlimeChunk")
                        && present.confidenceLine().contains("findValidGenerationPoint"));

        // ---- absent model
        WorldPredict absent = WorldPredict.unavailable("minecraft:overworld", DataScope.ABSENT,
                List.of("a loaded world"));
        check("absent model is NO DATA", Badge.UNAVAILABLE, absent.badge());
        check("absent model has no structures", 0, absent.structures().size());

        System.out.println("[WorldPredictSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static WorldPredict.StructurePrediction structure(String id, int chunkX, int chunkZ,
                                                              int genX, int genZ, long seed) {
        ChunkPos chunk = new ChunkPos(chunkX, chunkZ);
        BlockPos locate = new BlockPos(chunkX * 16 + 8, 0, chunkZ * 16 + 8);
        double dx = locate.getX() + 0.5;
        double dz = locate.getZ() + 0.5;
        return new WorldPredict.StructurePrediction(id, "test:set", chunk, locate,
                new BlockPos(genX, 64, genZ), Math.sqrt(dx * dx + dz * dz),
                WorldPredict.direction(dx, dz), DataScope.INTEGRATED_SERVER, "test");
    }

    private static void check(String name, Object expected, Object actual) {
        checks++;
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("[WorldPredictSelfTest] FAIL " + name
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
