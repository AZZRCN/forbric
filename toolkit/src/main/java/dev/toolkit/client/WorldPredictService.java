package dev.toolkit.client;

import dev.toolkit.core.rules.DataScope;
import dev.toolkit.core.worldpredict.WorldPredict;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Game-facing half of seed-derived world prediction. It reads the seed from the
 * integrated {@code ServerLevel} and then calls the game's own placement logic;
 * it never reimplements structure placement or the slime-chunk formula.
 *
 * <p>What is called, exactly:
 * <ul>
 *   <li>{@code ChunkGeneratorStructureState.possibleStructureSets()} - the game's
 *       own per-dimension filter over the {@code StructureSet} registry;</li>
 *   <li>{@code RandomSpreadStructurePlacement.getPotentialStructureChunk(seed, gx,
 *       gz)} and {@code StructurePlacement.isStructureChunk(state, x, z)} - the
 *       game's own placement chunk selection (salt, spacing, separation, frequency
 *       and exclusion zones);</li>
 *   <li>{@code ChunkGeneratorStructureState.getRingPositionsFor(rings)} for
 *       concentric-ring placements (strongholds) - the game's own ring layout;</li>
 *   <li>{@code Structure.findValidGenerationPoint(GenerationContext)} - the game's
 *       own structure start position/biome test, the same call
 *       {@code StructureCheck.canCreateStructure} makes. This builds pieces in
 *       memory; it does not load or generate a chunk.</li>
 * </ul>
 *
 * <p>The only path that reads a seed is the integrated-server one. On a remote
 * server {@code Minecraft.getSingleplayerServer()} is {@code null} and the result
 * is {@link WorldPredict#remote(String)}: no seed, no sniffing, every row derives
 * {@code NO DATA}.
 */
public final class WorldPredictService {

    /** Placements denser than this are sampled nearest-first instead of fully enumerated. */
    private static final int DENSE_SPACING = 4;

    /** How many nearest chunks a dense placement may be sampled for. */
    private static final int DENSE_CANDIDATE_CAP = 160;

    /** How many rows one structure set may contribute. */
    private static final int MAX_PER_SET = 2;

    /** Evaluation budget; the screen must stay responsive. */
    private static final long BUDGET_MS = 900L;

    private static final long CACHE_TTL_MS = 4000L;

    private static volatile Cache cache;

    private WorldPredictService() {}

    private record Cache(String dimension, int chunkX, int chunkZ, int radius, long at, WorldPredict value) {
        boolean matches(String dim, int cx, int cz, int r) {
            return this.dimension.equals(dim) && this.chunkX == cx && this.chunkZ == cz && this.radius == r;
        }
    }

    private record Candidate(Holder<StructureSet> setHolder, StructureSet set,
                             StructurePlacement placement, ChunkPos chunk, double distanceSq) {}

    // ------------------------------------------------------------------ public

    /**
     * The prediction for the screen. Cached for a few seconds and keyed by the
     * player's chunk, so the once-a-second tick never recomputes the scan unless
     * the player moved a chunk or the refresh button was pressed.
     */
    public static WorldPredict predict(Minecraft mc, int requestedRadius, boolean force) {
        if (mc == null || mc.player == null || mc.level == null) {
            return WorldPredict.unavailable(I18n.s("toolkit.world.dimension.none"), DataScope.ABSENT,
                    List.of(I18n.s("toolkit.world.missing.loaded")));
        }
        String dimension = mc.level.dimension().identifier().toString();
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            // The honest remote answer: the seed exists only on the remote server
            // and this protocol version does not send it. Nothing is sniffed.
            return WorldPredict.remote(dimension);
        }
        int radius = WorldPredict.clampRadius(requestedRadius);
        int chunkX = mc.player.blockPosition().getX() >> 4;
        int chunkZ = mc.player.blockPosition().getZ() >> 4;
        long now = System.currentTimeMillis();
        Cache existing = cache;
        if (!force && existing != null && existing.matches(dimension, chunkX, chunkZ, radius)
                && now - existing.at() < CACHE_TTL_MS) {
            return existing.value();
        }
        WorldPredict value = compute(server, mc, dimension, radius);
        cache = new Cache(dimension, chunkX, chunkZ, radius, now, value);
        return value;
    }

    /**
     * Publishes a result computed elsewhere (the in-game proof runs the scan on
     * the server thread) so opening the screen shows the same rows without
     * paying for the scan again on the render thread.
     */
    public static void remember(Minecraft mc, WorldPredict value, int requestedRadius) {
        if (mc == null || mc.player == null || mc.level == null || value == null) {
            return;
        }
        cache = new Cache(mc.level.dimension().identifier().toString(),
                mc.player.blockPosition().getX() >> 4, mc.player.blockPosition().getZ() >> 4,
                WorldPredict.clampRadius(requestedRadius), System.currentTimeMillis(), value);
    }

    /**
     * Runs the scan on the integrated server thread. Callable from the proof driver
     * when it already owns that thread; from the screen it dispatches and waits.
     */
    public static WorldPredict compute(IntegratedServer server, Minecraft mc, String dimension, int radius) {
        if (server.isSameThread()) {
            try {
                return computeNow(server, mc, dimension, radius);
            } catch (Throwable failure) {
                return WorldPredict.unavailable(dimension, DataScope.INTEGRATED_SERVER,
                        List.of(I18n.s("toolkit.world.missing.scan", String.valueOf(failure))));
            }
        }
        CompletableFuture<WorldPredict> answer = new CompletableFuture<>();
        server.execute(() -> {
            try {
                answer.complete(computeNow(server, mc, dimension, radius));
            } catch (Throwable failure) {
                answer.completeExceptionally(failure);
            }
        });
        try {
            return answer.get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            return WorldPredict.unavailable(dimension, DataScope.INTEGRATED_SERVER,
                    List.of(I18n.s("toolkit.world.missing.timeout", String.valueOf(failure))));
        }
    }

    /**
     * Direct prediction against a server level and origin, with no cache. This is
     * what the in-game proof calls on the server thread.
     */
    public static WorldPredict predictNow(ServerLevel level, BlockPos origin, int requestedRadius) {
        String dimension = level.dimension().identifier().toString();
        int radius = WorldPredict.clampRadius(requestedRadius);
        long start = System.nanoTime();
        try {
            return scan(level, origin, radius, start);
        } catch (Throwable failure) {
            return WorldPredict.unavailable(dimension, DataScope.INTEGRATED_SERVER,
                    List.of(I18n.s("toolkit.world.missing.scan", String.valueOf(failure))));
        }
    }

    // ------------------------------------------------------------------- scan

    private static WorldPredict computeNow(IntegratedServer server, Minecraft mc, String dimension, int radius) {
        ServerLevel level = mc.level == null ? null : server.getLevel(mc.level.dimension());
        if (level == null) {
            return WorldPredict.unavailable(dimension, DataScope.INTEGRATED_SERVER,
                    List.of(I18n.s("toolkit.world.missing.serverlevel", dimension)));
        }
        ServerPlayer player = server.getPlayerList().getPlayers().stream()
                .filter(candidate -> mc.player != null && candidate.getUUID().equals(mc.player.getUUID()))
                .findFirst()
                .orElseGet(() -> server.getPlayerList().getPlayers().isEmpty()
                        ? null : server.getPlayerList().getPlayers().get(0));
        BlockPos origin = player == null ? BlockPos.ZERO : player.blockPosition();
        return predictNow(level, origin, radius);
    }

    private static WorldPredict scan(ServerLevel level, BlockPos origin, int radius, long startNanos) {
        long seed = level.getSeed();
        ChunkGeneratorStructureState state = level.getChunkSource().getGeneratorState();
        int originChunkX = origin.getX() >> 4;
        int originChunkZ = origin.getZ() >> 4;
        int radiusChunks = Math.max(1, radius >> 4);

        List<Candidate> candidates = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (Holder<StructureSet> setHolder : state.possibleStructureSets()) {
            StructureSet set = setHolder.value();
            StructurePlacement placement = set.placement();
            if (placement instanceof RandomSpreadStructurePlacement spread) {
                collectRandomSpread(state, setHolder, set, spread, seed,
                        originChunkX, originChunkZ, radiusChunks, candidates, notes);
            } else if (placement instanceof ConcentricRingsStructurePlacement rings) {
                List<ChunkPos> positions = state.getRingPositionsFor(rings);
                if (positions == null) {
                    continue;
                }
                for (ChunkPos pos : positions) {
                    if (!withinSquare(pos, originChunkX, originChunkZ, radiusChunks)) {
                        continue;
                    }
                    candidates.add(new Candidate(setHolder, set, placement, pos, distanceSq(pos, originChunkX, originChunkZ)));
                }
            } else {
                // A third-party placement type: do not reimplement it. Say so instead
                // of silently pretending it does not exist.
                String id = setHolder.unwrapKey().map(key -> key.identifier().toString()).orElse("?");
                notes.add(I18n.s("toolkit.world.note.skipped", id,
                        placement.getClass().getSimpleName()));
            }
        }

        candidates.sort(Comparator.comparingDouble(Candidate::distanceSq));
        List<WorldPredict.StructurePrediction> structures = new ArrayList<>();
        Map<String, Integer> foundPerSet = new HashMap<>();
        int evaluated = 0;
        boolean truncated = false;
        for (Candidate candidate : candidates) {
            if (evaluated > 0 && (System.nanoTime() - startNanos) / 1_000_000L > BUDGET_MS) {
                truncated = true;
                break;
            }
            String setId = candidate.setHolder.unwrapKey()
                    .map(key -> key.identifier().toString()).orElse("?");
            if (foundPerSet.getOrDefault(setId, 0) >= MAX_PER_SET) {
                continue;
            }
            evaluated++;
            List<WorldPredict.StructurePrediction> found = evaluate(level, candidate, origin, seed, setId);
            for (WorldPredict.StructurePrediction prediction : found) {
                if (foundPerSet.getOrDefault(setId, 0) >= MAX_PER_SET) {
                    break;
                }
                if (prediction.distance() > radius) {
                    continue;
                }
                structures.add(prediction);
                foundPerSet.merge(setId, 1, Integer::sum);
            }
        }

        WorldPredict.StructurePrediction nearest = structures.stream()
                .min(WorldPredict.byDistance()).orElse(null);
        if (nearest != null) {
            notes.add(I18n.s("toolkit.world.note.nearest", nearest.structureId(),
                    String.format(java.util.Locale.ROOT, "%.1f", nearest.distance()),
                    nearest.direction()));
        }
        if (truncated) {
            notes.add(I18n.s("toolkit.world.note.capped", evaluated, BUDGET_MS));
        }
        if (structures.size() > WorldPredict.MAX_STRUCTURE_ROWS) {
            structures = new ArrayList<>(structures.subList(0, WorldPredict.MAX_STRUCTURE_ROWS));
            notes.add(I18n.s("toolkit.world.note.rows", WorldPredict.MAX_STRUCTURE_ROWS));
        }

        int chunkX = origin.getX() >> 4;
        int chunkZ = origin.getZ() >> 4;
        boolean slime = WorldPredict.slimeChunk(chunkX, chunkZ, seed);
        WorldPredict.SlimeChunk slimeRow = new WorldPredict.SlimeChunk(
                chunkX, chunkZ, (chunkX << 4) + 8, (chunkZ << 4) + 8, slime, seed,
                DataScope.INTEGRATED_SERVER,
                "WorldgenRandom.seedSlimeChunk(" + chunkX + ", " + chunkZ + ", " + seed
                        + ", 987234911L).nextInt(10) == 0 - the same call Slime.checkSlimeSpawnRules makes");

        long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
        WorldPredict.SeedView seedView = new WorldPredict.SeedView(seed, DataScope.INTEGRATED_SERVER,
                I18n.s("toolkit.world.seed.source"));
        return WorldPredict.of(level.dimension().identifier().toString(), seedView, structures, slimeRow,
                radius, evaluated, truncated, elapsed, notes);
    }

    private static void collectRandomSpread(ChunkGeneratorStructureState state,
                                            Holder<StructureSet> setHolder, StructureSet set,
                                            RandomSpreadStructurePlacement spread, long seed,
                                            int originChunkX, int originChunkZ, int radiusChunks,
                                            List<Candidate> candidates, List<String> notes) {
        int spacing = Math.max(1, spread.spacing());
        if (spacing <= DENSE_SPACING) {
            for (ChunkPos scanned : spiral(originChunkX, originChunkZ, radiusChunks, DENSE_CANDIDATE_CAP)) {
                ChunkPos potential = spread.getPotentialStructureChunk(seed, scanned.x(), scanned.z());
                if (potential.x() != scanned.x() || potential.z() != scanned.z()) {
                    continue;
                }
                if (!spread.isStructureChunk(state, scanned.x(), scanned.z())) {
                    continue;
                }
                candidates.add(new Candidate(setHolder, set, spread, scanned,
                        distanceSq(scanned, originChunkX, originChunkZ)));
            }
            String id = setHolder.unwrapKey().map(key -> key.identifier().toString()).orElse("?");
            notes.add(I18n.s("toolkit.world.note.dense", id, spacing, DENSE_CANDIDATE_CAP));
            return;
        }
        int sectorRadius = radiusChunks / spacing + 1;
        int baseSectorX = Math.floorDiv(originChunkX, spacing);
        int baseSectorZ = Math.floorDiv(originChunkZ, spacing);
        for (int sx = baseSectorX - sectorRadius; sx <= baseSectorX + sectorRadius; sx++) {
            for (int sz = baseSectorZ - sectorRadius; sz <= baseSectorZ + sectorRadius; sz++) {
                ChunkPos potential = spread.getPotentialStructureChunk(seed, sx * spacing, sz * spacing);
                if (!withinSquare(potential, originChunkX, originChunkZ, radiusChunks)) {
                    continue;
                }
                if (!spread.isStructureChunk(state, potential.x(), potential.z())) {
                    continue;
                }
                candidates.add(new Candidate(setHolder, set, spread, potential,
                        distanceSq(potential, originChunkX, originChunkZ)));
            }
        }
    }

    /**
     * The game's own structure-start test for one placement chunk, structure entry
     * by structure entry. No chunk is loaded or generated here.
     */
    private static List<WorldPredict.StructurePrediction> evaluate(ServerLevel level, Candidate candidate,
                                                                   BlockPos origin, long seed, String setId) {
        List<WorldPredict.StructurePrediction> out = new ArrayList<>();
        for (StructureSet.StructureSelectionEntry entry : candidate.set().structures()) {
            Structure structure = entry.structure().value();
            Structure.GenerationContext context = new Structure.GenerationContext(
                    level.registryAccess(),
                    level.getChunkSource().getGenerator(),
                    level.getChunkSource().getGenerator().getBiomeSource(),
                    level.getChunkSource().randomState(),
                    level.getServer().getStructureManager(),
                    seed,
                    candidate.chunk(),
                    level,
                    structure.biomes()::contains);
            Optional<Structure.GenerationStub> stub;
            try {
                stub = structure.findValidGenerationPoint(context);
            } catch (Throwable failure) {
                continue;
            }
            if (stub.isEmpty()) {
                continue;
            }
            BlockPos locate = candidate.placement().getLocatePos(candidate.chunk());
            BlockPos generation = stub.get().position();
            double dx = locate.getX() + 0.5 - (origin.getX() + 0.5);
            double dz = locate.getZ() + 0.5 - (origin.getZ() + 0.5);
            double distance = Math.sqrt(dx * dx + dz * dz);
            String id = entry.structure().unwrapKey()
                    .map(key -> key.identifier().toString()).orElse("<unregistered>");
            out.add(new WorldPredict.StructurePrediction(id, setId, candidate.chunk(),
                    locate, generation, distance, WorldPredict.direction(dx, dz),
                    DataScope.INTEGRATED_SERVER,
                    "Structure.findValidGenerationPoint on the game's placement chunk"));
        }
        return out;
    }

    // ----------------------------------------------------------------- helpers

    private static List<ChunkPos> spiral(int originX, int originZ, int radiusChunks, int cap) {
        List<ChunkPos> out = new ArrayList<>(cap);
        out.add(new ChunkPos(originX, originZ));
        for (int ring = 1; ring <= radiusChunks && out.size() < cap; ring++) {
            for (int dx = -ring; dx <= ring && out.size() < cap; dx++) {
                out.add(new ChunkPos(originX + dx, originZ - ring));
                if (out.size() < cap) {
                    out.add(new ChunkPos(originX + dx, originZ + ring));
                }
            }
            for (int dz = -ring + 1; dz <= ring - 1 && out.size() < cap; dz++) {
                out.add(new ChunkPos(originX - ring, originZ + dz));
                if (out.size() < cap) {
                    out.add(new ChunkPos(originX + ring, originZ + dz));
                }
            }
        }
        return out;
    }

    private static boolean withinSquare(ChunkPos pos, int originX, int originZ, int radiusChunks) {
        return Math.abs(pos.x() - originX) <= radiusChunks && Math.abs(pos.z() - originZ) <= radiusChunks;
    }

    private static double distanceSq(ChunkPos pos, int originX, int originZ) {
        int dx = pos.x() - originX;
        int dz = pos.z() - originZ;
        return (double) dx * dx + (double) dz * dz;
    }
}
