package dev.toolkit.client.overlay;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.toolkit.ToolkitMod;
import dev.toolkit.core.worldgen.ChunkSnapshot;
import dev.toolkit.core.worldgen.OreRules;
import dev.toolkit.core.worldgen.ScratchGenerator;
import dev.toolkit.core.worldpredict.WorldPredict;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * In-game proof of the local worldgen replay and the overlay layers, enabled
 * only by {@code -Dtoolkit.worldgenproof=true}.
 *
 * <p>Two cases are measured, because a chunk's content depends on how its
 * neighbourhood was generated:
 *
 * <ol>
 *   <li><b>clean</b> - four chunks requested with a single
 *       {@code ServerChunkCache.getChunk(x, z)} on a fresh world, so their
 *       neighbours exist only at {@code CARVERS}. The replay's
 *       {@code featureRadius = 0} (centre FEATURES) is the exact model and must
 *       compare block for block.</li>
 *   <li><b>loaded neighbourhood</b> - one chunk whose centre and 8 neighbours
 *       are requested at {@code FULL} in the same ring order the replay uses, so
 *       the neighbours' {@code FEATURES} steps spill across the border. The
 *       replay's {@code featureRadius = 1} (3x3 FEATURES) must then compare
 *       block for block.</li>
 * </ol>
 *
 * <p>For every comparison the driver records the block count, the mismatch
 * count, the first mismatches, the mismatch kinds, the distance-to-border
 * histogram, the computed and actual ore lists, the replay/cache-hit
 * milliseconds and the scratch chunk count, then writes the JSON report, the
 * two ore lists per chunk and the overlay screenshots.
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class WorldgenProof {

    private static final String ENABLED = "toolkit.worldgenproof";
    private static final int CHUNK_COUNT = 4;
    private static final int CLEAN_RADIUS = 0;
    private static final int LOADED_RADIUS = 1;

    private enum Phase {
        WAIT_WORLD,
        SELECT,
        REPLAY,
        COMPARE,
        LOAD_NEIGHBOURHOOD,
        NEIGHBOUR_REPLAY,
        NEIGHBOUR_COMPARE,
        SCREENSHOT_SCREEN,
        SHOT,
        REPORT,
        DONE,
        FAILED
    }

    /** One replay mode compared against one captured reference chunk. */
    private record ModeResult(int featureRadius, boolean expectedExact,
                              long blocksCompared, long mismatches,
                              List<String> firstMismatches, List<String> mismatchKinds,
                              String distanceHistogram, int interiorMismatches,
                              int replayOres, int actualOres, boolean oreListEqual,
                              List<String> computedOreList, List<String> actualOreList,
                              int replayBlockEntities, int actualBlockEntities,
                              double coldMillis, double hitMillis, long scratchChunks,
                              String stageDescription) {}

    private record ChunkResult(int chunkX, int chunkZ, boolean structureFree,
                               int actualOres, List<String> actualOreList,
                               List<ModeResult> modes) {}

    /** The reference chunk read once into plain arrays so both modes compare against the same data. */
    private record ActualChunk(BlockState[] states, int minY, int height,
                               List<String> oreLines, int blockEntityPositions) {}

    private static Phase phase = Phase.WAIT_WORLD;
    private static int waitTicks;
    private static String failure = "";
    private static int nextChunk;
    private static ChunkPos currentChunk;
    private static boolean selectedStructureFree;
    private static int modeIndex;
    private static final int[] MODES = {CLEAN_RADIUS, LOADED_RADIUS};

    private static final List<ChunkResult> RESULTS = new ArrayList<>();
    private static final List<ChunkPos> TEST_CHUNKS = new ArrayList<>();

    private static volatile CompletableFuture<ChunkSnapshot> pendingReplay;
    private static volatile ChunkSnapshot replayed;
    private static volatile boolean compareDone;
    private static volatile boolean compareOk;
    private static volatile ActualChunk actual;
    private static final List<ModeResult> currentModes = new ArrayList<>();

    private static ChunkPos neighbourChunk;
    private static ModeResult neighbourResult;
    private static volatile ChunkSnapshot neighbourSnapshot;
    private static volatile boolean neighbourhoodStarted;
    private static volatile boolean neighbourhoodLoaded;
    private static volatile String loadOrder = "";

    private static int screenshotIndex;
    private static int shotStep;
    private static int shotWait;
    private static final List<String> SCREENSHOTS = new ArrayList<>();

    private WorldgenProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        tick(Minecraft.getInstance());
    }

    public static void tick(Minecraft mc) {
        if (!enabled() || phase == Phase.DONE || phase == Phase.FAILED) {
            return;
        }
        if (mc.player == null || mc.level == null || mc.getSingleplayerServer() == null) {
            return;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        try {
            switch (phase) {
                case WAIT_WORLD -> {
                    if (++waitTicks >= 40) {
                        waitTicks = 0;
                        mc.options.guiScale().set(2);
                        mc.resizeGui();
                        System.out.println("[ToolkitWorldgenProof] START seed=" + server.overworld().getSeed()
                                + " dimension=" + mc.level.dimension().identifier()
                                + " stage0=" + ScratchGenerator.stageDescription(CLEAN_RADIUS)
                                + " stage1=" + ScratchGenerator.stageDescription(LOADED_RADIUS));
                        selectTestChunks(server, mc);
                        phase = Phase.SELECT;
                    }
                }
                case SELECT -> {
                    if (TEST_CHUNKS.isEmpty()) {
                        fail("no structure-free test chunk found near spawn");
                        return;
                    }
                    nextChunk = 0;
                    modeIndex = 0;
                    phase = Phase.REPLAY;
                }
                case REPLAY -> {
                    if (nextChunk >= TEST_CHUNKS.size()) {
                        phase = Phase.LOAD_NEIGHBOURHOOD;
                        waitTicks = 0;
                        return;
                    }
                    if (modeIndex >= MODES.length) {
                        RESULTS.add(new ChunkResult(currentChunk.x(), currentChunk.z(), selectedStructureFree,
                                actual.oreLines().size(), actual.oreLines(), List.copyOf(currentModes)));
                        nextChunk++;
                        modeIndex = 0;
                        currentModes.clear();
                        actual = null;
                        phase = Phase.REPLAY;
                        return;
                    }
                    if (pendingReplay == null) {
                        ServerLevel level = server.getLevel(mc.level.dimension());
                        currentChunk = TEST_CHUNKS.get(nextChunk);
                        selectedStructureFree = structureFree(level, currentChunk);
                        int radius = MODES[modeIndex];
                        System.out.println("[ToolkitWorldgenProof] TEST chunk=(" + currentChunk.x() + ","
                                + currentChunk.z() + ") structureFree=" + selectedStructureFree
                                + " mode=featureRadius" + radius
                                + " source=LOCAL_REPLAY (no server chunk requested by the replay)");
                        pendingReplay = ReplayService.request(level, currentChunk, radius);
                    }
                    if (!pendingReplay.isDone()) {
                        return;
                    }
                    if (pendingReplay.isCompletedExceptionally()) {
                        fail("local replay failed for chunk " + currentChunk);
                        return;
                    }
                    replayed = pendingReplay.join();
                    pendingReplay = null;
                    System.out.println("[ToolkitWorldgenProof] REPLAY chunk=(" + currentChunk.x() + ","
                            + currentChunk.z() + ") featureRadius=" + replayed.featureRadius()
                            + " ms=" + String.format(Locale.ROOT, "%.1f", replayed.generateMillis())
                            + " scratchChunks=" + replayed.scratchChunks()
                            + " ores=" + replayed.oreTotal()
                            + " stages=" + replayed.stageDescription());
                    compareDone = false;
                    phase = Phase.COMPARE;
                }
                case COMPARE -> {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    if (!compareDone) {
                        int mode = MODES[modeIndex];
                        server.execute(() -> compareNow(level, replayed, mode == CLEAN_RADIUS));
                        return;
                    }
                    if (!compareOk) {
                        fail("comparison threw for chunk " + currentChunk);
                        return;
                    }
                    ModeResult result = buildModeResult(replayed, MODES[modeIndex],
                            MODES[modeIndex] == CLEAN_RADIUS,
                            measureCacheHit(level, currentChunk, MODES[modeIndex]));
                    currentModes.add(result);
                    logMode(result);
                    modeIndex++;
                    compareDone = false;
                    phase = Phase.REPLAY;
                }
                case LOAD_NEIGHBOURHOOD -> {
                    if (!neighbourhoodStarted) {
                        ServerLevel level = server.getLevel(mc.level.dimension());
                        ChunkPos spawn = mc.player.chunkPosition();
                        neighbourhoodStarted = true;
                        // 96+ chunks from spawn: far from the clean tests and from the
                        // player's view distance. The 9 chunks are loaded at FULL in
                        // exactly the order the replay runs FEATURES in.
                        server.execute(() -> loadNeighbourhood(level, spawn));
                        return;
                    }
                    if (!neighbourhoodLoaded) {
                        return;
                    }
                    if (neighbourChunk == null) {
                        fail("no structure-free loaded-neighbourhood chunk: " + loadOrder);
                        return;
                    }
                    System.out.println("[ToolkitWorldgenProof] NEIGHBOUR chunk=(" + neighbourChunk.x() + ","
                            + neighbourChunk.z() + ") loaded centre+3x3 at FULL, order=" + loadOrder);
                    pendingReplay = ReplayService.request(
                            server.getLevel(mc.level.dimension()), neighbourChunk, LOADED_RADIUS);
                    phase = Phase.NEIGHBOUR_REPLAY;
                }
                case NEIGHBOUR_REPLAY -> {
                    if (pendingReplay == null || !pendingReplay.isDone()) {
                        return;
                    }
                    if (pendingReplay.isCompletedExceptionally()) {
                        fail("local replay failed for the loaded-neighbourhood chunk");
                        return;
                    }
                    replayed = pendingReplay.join();
                    pendingReplay = null;
                    neighbourSnapshot = replayed;
                    System.out.println("[ToolkitWorldgenProof] NEIGHBOUR-REPLAY chunk=("
                            + neighbourChunk.x() + "," + neighbourChunk.z() + ") featureRadius="
                            + replayed.featureRadius() + " ms="
                            + String.format(Locale.ROOT, "%.1f", replayed.generateMillis())
                            + " scratchChunks=" + replayed.scratchChunks()
                            + " ores=" + replayed.oreTotal());
                    compareDone = false;
                    phase = Phase.NEIGHBOUR_COMPARE;
                }
                case NEIGHBOUR_COMPARE -> {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    if (!compareDone) {
                        server.execute(() -> compareNow(level, replayed, true));
                        return;
                    }
                    if (!compareOk) {
                        fail("comparison threw for the loaded-neighbourhood chunk");
                        return;
                    }
                    neighbourResult = buildModeResult(replayed, LOADED_RADIUS, true,
                            measureCacheHit(level, neighbourChunk, LOADED_RADIUS));
                    logMode(neighbourResult);
                    phase = Phase.SCREENSHOT_SCREEN;
                    waitTicks = 0;
                }
                case SCREENSHOT_SCREEN -> {
                    WorldgenOverlay.setAll(true);
                    mc.gui.setScreen(new WorldgenOverlayScreen());
                    if (++waitTicks >= 100) {
                        waitTicks = 0;
                        screenshot(mc, "00-overlay-screen");
                        mc.gui.setScreen(null);
                        shotStep = 0;
                        shotWait = 0;
                        phase = Phase.SHOT;
                    }
                }
                case SHOT -> {
                    if (shotWait > 0) {
                        if (--shotWait > 0) {
                            return;
                        }
                        switch (shotStep - 1) {
                            case 0 -> screenshot(mc, "01-overlays-on");
                            case 1 -> screenshot(mc, "02-ores-only");
                            case 2 -> screenshot(mc, "03-control-off");
                            case 3 -> screenshot(mc, "04-structures-only");
                            case 4 -> screenshot(mc, "05-slime-only");
                            case 5 -> screenshot(mc, "06-borders-only");
                            default -> {
                            }
                        }
                        if (shotStep >= 6) {
                            WorldgenOverlay.setAll(true);
                            phase = Phase.REPORT;
                            return;
                        }
                        return;
                    }
                    switch (shotStep) {
                        case 0 -> {
                            WorldgenOverlay.setAll(true);
                            ChunkSnapshot snapshot = WorldgenOverlay.replay();
                            double[] view = snapshot == null ? null : exposedOreView(snapshot);
                            if (view != null) {
                                teleportToPos(mc, server, view[0], view[1], view[2],
                                        (float) view[3], (float) view[4], "ore view (exposed ore in air)");
                            } else {
                                teleportTo(mc, server, TEST_CHUNKS.get(0), 46.0, 0.0F, 55.0F, "ore view");
                            }
                            // The ore layer needs a cold replay (~2.5 s) after the teleport.
                            shotWait = 140;
                        }
                        case 1 -> {
                            WorldgenOverlay.setOres(true);
                            WorldgenOverlay.setStructures(false);
                            WorldgenOverlay.setSlime(false);
                            WorldgenOverlay.setBorders(false);
                            shotWait = 12;
                        }
                        case 2 -> {
                            WorldgenOverlay.setAll(false);
                            shotWait = 12;
                        }
                        case 3 -> {
                            WorldPredict prediction = WorldgenOverlay.prediction();
                            BlockPos target = prediction != null && !prediction.structures().isEmpty()
                                    ? prediction.structures().get(0).locatePos()
                                    : new BlockPos((TEST_CHUNKS.get(0).x() << 4) + 8, 0,
                                    (TEST_CHUNKS.get(0).z() << 4) + 8);
                            WorldgenOverlay.setOres(false);
                            WorldgenOverlay.setStructures(true);
                            WorldgenOverlay.setSlime(false);
                            WorldgenOverlay.setBorders(false);
                            teleportTo(mc, server, new ChunkPos(target.getX() >> 4, target.getZ() >> 4),
                                    150.0, 0.0F, 70.0F, "structure view");
                            shotWait = 40;
                        }
                        case 4 -> {
                            WorldgenOverlay.setStructures(false);
                            WorldgenOverlay.setSlime(true);
                            teleportTo(mc, server, TEST_CHUNKS.get(0), 150.0, 0.0F, 80.0F, "slime view");
                            shotWait = 30;
                        }
                        case 5 -> {
                            WorldgenOverlay.setSlime(false);
                            WorldgenOverlay.setBorders(true);
                            shotWait = 12;
                        }
                        default -> phase = Phase.REPORT;
                    }
                    shotStep++;
                }
                case REPORT -> {
                    writeReport(mc);
                    logSourcesForEvidence(server, mc);
                    log("DONE provenClean=" + cleanExact() + " provenLoaded=" + loadedExact()
                            + " chunks=" + RESULTS.size() + " screenshots=" + SCREENSHOTS.size());
                    phase = Phase.DONE;
                }
                default -> {
                }
            }
        } catch (Throwable throwable) {
            fail(throwable.toString());
        }
    }

    // --------------------------------------------------------------- selection

    /**
     * Picks chunks whose own structure data is empty. Only the centre chunk's
     * starts/references matter for the centre's blocks: structure pieces are
     * placed into their own chunk's writable area, never across the border.
     * The offsets are at least 8 chunks apart so one candidate cannot be a
     * generated neighbour of another.
     */
    private static void selectTestChunks(IntegratedServer server, Minecraft mc) {
        ServerLevel level = server.getLevel(mc.level.dimension());
        if (level == null) {
            return;
        }
        ChunkPos spawn = mc.player.chunkPosition();
        CompletableFuture<Void> selection = CompletableFuture.runAsync(() -> {
            int[] offsets = {-40, -32, -24, 24, 32, 40};
            for (int dx : offsets) {
                for (int dz : offsets) {
                    if (TEST_CHUNKS.size() >= CHUNK_COUNT) {
                        return;
                    }
                    ChunkPos candidate = new ChunkPos(spawn.x() + dx, spawn.z() + dz);
                    if (tooCloseToChosen(candidate)) {
                        continue;
                    }
                    if (structureFree(level, candidate)) {
                        TEST_CHUNKS.add(candidate);
                        System.out.println("[ToolkitWorldgenProof] SELECT chunk=(" + candidate.x() + ","
                                + candidate.z() + ") structureFree=true");
                    } else {
                        System.out.println("[ToolkitWorldgenProof] SKIP chunk=(" + candidate.x() + ","
                                + candidate.z() + ") has structure data");
                    }
                }
            }
        }, server::execute);
        try {
            selection.join();
        } catch (Throwable throwable) {
            fail("selecting test chunks: " + throwable);
        }
    }

    /**
     * Loads the centre and then its 8 neighbours at FULL, in the same ring order
     * ScratchGenerator runs FEATURES in. This reproduces the history of a chunk
     * a player is standing in: the view-distance tickets bring the neighbours to
     * FULL, and their FEATURES steps write across the border.
     *
     * <p>Only the centre's structure data has to be empty - structure pieces are
     * placed into their own chunk's writable area, so a neighbour's structure
     * cannot change the centre's blocks. Candidates are 8 chunks apart.
     */
    private static void loadNeighbourhood(ServerLevel level, ChunkPos spawn) {
        try {
            int[] offsets = {96, 104, 112, 120};
            for (int offset : offsets) {
                ChunkPos center = new ChunkPos(spawn.x() + offset, spawn.z());
                level.getChunk(center.x(), center.z());
                if (!structureFree(level, center)) {
                    System.out.println("[ToolkitWorldgenProof] NEIGHBOUR-SKIP chunk=(" + center.x()
                            + "," + center.z() + ") has structure data");
                    continue;
                }
                StringBuilder order = new StringBuilder();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) {
                            continue;
                        }
                        level.getChunk(center.x() + dx, center.z() + dz);
                        if (order.length() > 0) {
                            order.append(',');
                        }
                        order.append(dx).append(':').append(dz);
                    }
                }
                neighbourChunk = center;
                loadOrder = "centre(" + center.x() + "," + center.z() + ") then " + order;
                System.out.println("[ToolkitWorldgenProof] NEIGHBOUR-LOADED chunk=(" + center.x()
                        + "," + center.z() + ") structureFree=true order=" + order);
                break;
            }
            neighbourhoodLoaded = true;
        } catch (Throwable throwable) {
            loadOrder = throwable.toString();
            neighbourhoodLoaded = true;
        }
    }

    private static boolean tooCloseToChosen(ChunkPos candidate) {
        for (ChunkPos chosen : TEST_CHUNKS) {
            if (Math.max(Math.abs(candidate.x() - chosen.x()),
                    Math.abs(candidate.z() - chosen.z())) < 8) {
                return true;
            }
        }
        return false;
    }

    private static boolean structureFree(ServerLevel level, ChunkPos center) {
        ChunkAccess chunk = level.getChunk(center.x(), center.z());
        return chunk.getAllStarts().isEmpty() && chunk.getAllReferences().isEmpty();
    }

    // ------------------------------------------------------------- comparison

    /** Captures the reference chunk once, then compares one replayed snapshot against it. */
    private static void compareNow(ServerLevel level, ChunkSnapshot snapshot, boolean expected) {
        try {
            if (actual == null) {
                actual = captureActual(level, snapshot.chunkX(), snapshot.chunkZ());
            }
            compareOk = true;
        } catch (Throwable throwable) {
            compareOk = false;
            failure = "comparison threw: " + throwable;
            System.out.println("[ToolkitWorldgenProof] FAIL " + failure);
        } finally {
            compareDone = true;
        }
    }

    private static ActualChunk captureActual(ServerLevel level, int chunkX, int chunkZ) {
        ChunkAccess chunk = level.getChunk(chunkX, chunkZ);
        int minY = level.getMinY();
        int height = level.getHeight();
        BlockState[] states = new BlockState[16 * 16 * height];
        List<ChunkSnapshot.OrePos> ores = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int index = 0;
        for (int y = minY; y < minY + height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int worldX = (chunkX << 4) + x;
                    int worldZ = (chunkZ << 4) + z;
                    pos.set(worldX, y, worldZ);
                    BlockState state = chunk.getBlockState(pos);
                    states[index++] = state;
                    if (!state.isAir()) {
                        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                        if (id != null && OreRules.isOreId(id.toString())) {
                            ores.add(new ChunkSnapshot.OrePos(id.toString(), worldX, y, worldZ));
                        }
                    }
                }
            }
        }
        ores.sort(Comparator.comparingInt(ChunkSnapshot.OrePos::y)
                .thenComparingInt(ChunkSnapshot.OrePos::x)
                .thenComparingInt(ChunkSnapshot.OrePos::z));
        List<String> lines = ores.stream().map(WorldgenProof::oreLine).toList();
        return new ActualChunk(states, minY, height, lines, chunk.getBlockEntitiesPos().size());
    }

    private static ModeResult buildModeResult(ChunkSnapshot snapshot, int featureRadius, boolean expected,
                                              double hitMillis) {
        ActualChunk reference = actual;
        long compared = 0;
        long mismatches = 0;
        List<String> first = new ArrayList<>();
        Map<String, Integer> kinds = new LinkedHashMap<>();
        int[] histogram = new int[9];
        int interior = 0;
        for (int y = reference.minY(); y < reference.minY() + reference.height(); y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int worldX = (snapshot.chunkX() << 4) + x;
                    int worldZ = (snapshot.chunkZ() << 4) + z;
                    BlockState realState = reference.states()[((y - reference.minY()) * 16 + z) * 16 + x];
                    BlockState replayState = snapshot.stateAt(worldX, y, worldZ);
                    compared++;
                    if (realState != replayState) {
                        mismatches++;
                        String realId = String.valueOf(BuiltInRegistries.BLOCK.getKey(realState.getBlock()));
                        String replayId = String.valueOf(BuiltInRegistries.BLOCK.getKey(replayState.getBlock()));
                        kinds.merge(realId + " -> " + replayId, 1, Integer::sum);
                        int distance = Math.min(Math.min(x, z), Math.min(15 - x, 15 - z));
                        histogram[Math.min(distance, 8)]++;
                        if (distance >= 2) {
                            interior++;
                        }
                        if (first.size() < 30) {
                            first.add(worldX + "," + y + "," + worldZ + " real=" + realId
                                    + " replay=" + replayId + " edgeDist=" + distance);
                        }
                    }
                }
            }
        }
        List<String> topKinds = new ArrayList<>();
        kinds.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(12)
                .forEach(entry -> topKinds.add(entry.getKey() + " x" + entry.getValue()));
        StringBuilder histogramText = new StringBuilder();
        for (int distance = 0; distance < histogram.length; distance++) {
            String label = distance == 8 ? "8+" : String.valueOf(distance);
            histogramText.append(label).append('=').append(histogram[distance]).append(' ');
        }
        List<String> computed = snapshot.ores().stream().map(WorldgenProof::oreLine).toList();
        boolean oreEqual = computed.equals(reference.oreLines());
        if (!oreEqual) {
            int n = Math.min(computed.size(), reference.oreLines().size());
            int i = 0;
            while (i < n && computed.get(i).equals(reference.oreLines().get(i))) {
                i++;
            }
            System.out.println("[ToolkitWorldgenProof] ORE-MISMATCH radius=" + featureRadius
                    + " at index " + i
                    + (i < computed.size() ? " computed=" + computed.get(i) : " computed=<end>")
                    + (i < reference.oreLines().size() ? " actual=" + reference.oreLines().get(i)
                    : " actual=<end>"));
        }
        return new ModeResult(featureRadius, expected, compared, mismatches, List.copyOf(first),
                List.copyOf(topKinds), histogramText.toString().trim(), interior,
                snapshot.oreTotal(), reference.oreLines().size(), oreEqual,
                computed, reference.oreLines(), snapshot.blockEntityPositions(),
                reference.blockEntityPositions(), snapshot.generateMillis(), hitMillis,
                snapshot.scratchChunks(), snapshot.stageDescription());
    }

    private static void logMode(ModeResult result) {
        System.out.println("[ToolkitWorldgenProof] COMPARE featureRadius=" + result.featureRadius()
                + " expectedExact=" + result.expectedExact()
                + " compared=" + result.blocksCompared()
                + " mismatches=" + result.mismatches()
                + " interiorMismatches=" + result.interiorMismatches()
                + " distance=" + result.distanceHistogram()
                + " oreListEqual=" + result.oreListEqual()
                + " replayOres=" + result.replayOres()
                + " actualOres=" + result.actualOres()
                + " blockEntities=" + result.replayBlockEntities() + "/" + result.actualBlockEntities()
                + " replayMs=" + String.format(Locale.ROOT, "%.1f", result.coldMillis())
                + " cacheHitMs=" + String.format(Locale.ROOT, "%.3f", result.hitMillis())
                + " scratchChunks=" + result.scratchChunks());
        if (!result.mismatchKinds().isEmpty()) {
            System.out.println("[ToolkitWorldgenProof] MISMATCH-KINDS radius=" + result.featureRadius()
                    + " " + result.mismatchKinds());
        }
    }

    private static void teleportTo(Minecraft mc, IntegratedServer server, ChunkPos chunk,
                                   double y, float yaw, float pitch, String label) {
        teleportToPos(mc, server, (chunk.x() << 4) + 8.5, y, (chunk.z() << 4) + 8.5, yaw, pitch, label);
    }

    private static void teleportToPos(Minecraft mc, IntegratedServer server, double x, double y, double z,
                                      float yaw, float pitch, String label) {
        ServerLevel level = server.getLevel(mc.level.dimension());
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayers().get(0);
            player.setGameMode(GameType.SPECTATOR);
            player.teleportTo(level, x, y, z, Set.of(), yaw, pitch, false);
            System.out.println("[ToolkitWorldgenProof] POSITION " + label + " pos="
                    + String.format(Locale.ROOT, "%.1f,%.1f,%.1f", x, y, z));
        });
        // Client-side night vision only: the shot must show the outlines, and an
        // underground camera is otherwise black. No effect, no packet, no world write.
        if (mc.player != null) {
            mc.player.addEffect(new net.minecraft.world.effect.MobEffectInstance(
                    net.minecraft.world.effect.MobEffects.NIGHT_VISION, 1200, 0, false, false, false));
        }
    }

    /**
     * Finds an ore block of the replayed chunk that has an air neighbour, and a
     * camera position in that air block looking at it, so the ore screenshot
     * shows real computed ore blocks instead of a dark stone wall.
     */
    private static double[] exposedOreView(ChunkSnapshot snapshot) {
        int[][] neighbours = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1},
                {1, 0, 1}, {-1, 0, -1}, {1, 1, 0}, {-1, 1, 0}};
        for (ChunkSnapshot.OrePos ore : snapshot.ores()) {
            for (int[] d : neighbours) {
                int ax = ore.x() + d[0];
                int ay = ore.y() + d[1];
                int az = ore.z() + d[2];
                var state = snapshot.stateAt(ax, ay, az);
                if (state == null || !state.isAir()) {
                    continue;
                }
                double cx = ax + 0.5;
                double cy = ay + 0.5;
                double cz = az + 0.5;
                double dx = (ore.x() + 0.5) - cx;
                double dy = (ore.y() + 0.5) - cy;
                double dz = (ore.z() + 0.5) - cz;
                double horizontal = Math.sqrt(dx * dx + dz * dz);
                float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
                return new double[]{cx, cy, cz, yaw, pitch};
            }
        }
        return null;
    }

    private static double measureCacheHit(ServerLevel level, ChunkPos pos, int featureRadius) {
        long start = System.nanoTime();
        try {
            ReplayService.request(level, pos, featureRadius).join();
        } catch (Throwable throwable) {
            return -1.0;
        }
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    private static String oreLine(ChunkSnapshot.OrePos ore) {
        return ore.blockId() + "@" + ore.x() + "," + ore.y() + "," + ore.z();
    }

    /** The "what is at (x,y,z)?" answer from a replayed snapshot, in the same words the UI uses. */
    private static String describe(ChunkSnapshot snapshot, int[] point) {
        BlockState state = snapshot.stateAt(point[0], point[1], point[2]);
        if (state == null) {
            return "outside the replayed chunk";
        }
        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return (id == null ? "unknown" : id.toString()) + " [LOCAL_REPLAY, not the received chunk]";
    }

    // ----------------------------------------------------------------- evidence

    private static boolean cleanExact() {
        if (RESULTS.size() < 3) {
            return false;
        }
        for (ChunkResult result : RESULTS) {
            ModeResult clean = result.modes().stream()
                    .filter(mode -> mode.featureRadius() == CLEAN_RADIUS).findFirst().orElse(null);
            if (clean == null || clean.mismatches() != 0 || !clean.oreListEqual()) {
                return false;
            }
        }
        return true;
    }

    private static boolean loadedExact() {
        return neighbourResult != null && neighbourResult.mismatches() == 0
                && neighbourResult.oreListEqual();
    }

    private static void logSourcesForEvidence(IntegratedServer server, Minecraft mc) {
        ServerLevel level = server.getLevel(mc.level.dimension());
        log("SOURCE layer=ores source=" + WorldgenOverlay.DATA_SOURCE_ORES
                + " stage=" + ScratchGenerator.stageDescription(LOADED_RADIUS));
        log("SOURCE layer=structures source=" + WorldgenOverlay.DATA_SOURCE_STRUCTURES);
        log("SOURCE layer=slime source=" + WorldgenOverlay.DATA_SOURCE_SLIME);
        log("SOURCE layer=borders source=" + WorldgenOverlay.DATA_SOURCE_BORDERS);
        log("SOURCE replayClassCallsServerChunks=false (no ServerLevel.getChunk in core.worldgen.ScratchGenerator)");
        if (level != null) {
            log("SEED=" + level.getSeed() + " dimension=" + level.dimension().identifier());
        }
        log("CACHE capacity=" + ReplayService.CACHE_CAPACITY + " cold=" + ReplayService.coldCount()
                + " hits=" + ReplayService.hitCount() + " evictions=" + ReplayService.evictions()
                + " lastColdMs=" + String.format(Locale.ROOT, "%.1f", ReplayService.lastColdMillis())
                + " slowestColdMs=" + String.format(Locale.ROOT, "%.1f", ReplayService.slowestColdMillis()));
    }

    private static void writeReport(Minecraft mc) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit");
            Files.createDirectories(directory);
            JsonObject report = new JsonObject();
            report.addProperty("provenClean", cleanExact());
            report.addProperty("provenLoadedNeighbourhood", loadedExact());
            report.addProperty("chunksTested", RESULTS.size());
            report.addProperty("cleanStage", ScratchGenerator.stageDescription(CLEAN_RADIUS));
            report.addProperty("loadedStage", ScratchGenerator.stageDescription(LOADED_RADIUS));
            report.addProperty("structureStageReplayed", false);
            report.addProperty("structurePiecesReplayed", false);
            report.addProperty("selection", "centre chunk has no structure starts and no references");
            report.addProperty("cleanCase",
                    "centre requested at FULL on a fresh world: neighbours exist only at CARVERS");
            report.addProperty("loadedCase",
                    "centre + 3x3 requested at FULL in the replay's ring order: neighbour FEATURES spill across the border");
            report.addProperty("blender", "empty (no pre-1.18/upgraded chunk blending; fresh world)");
            report.addProperty("dataSourceOres", WorldgenOverlay.DATA_SOURCE_ORES);
            report.addProperty("dataSourceStructures", WorldgenOverlay.DATA_SOURCE_STRUCTURES);
            report.addProperty("dataSourceSlime", WorldgenOverlay.DATA_SOURCE_SLIME);
            report.addProperty("dataSourceBorders", WorldgenOverlay.DATA_SOURCE_BORDERS);
            report.addProperty("renderOnly", true);
            report.addProperty("cacheCapacity", ReplayService.CACHE_CAPACITY);
            report.addProperty("cacheHits", ReplayService.hitCount());
            report.addProperty("cacheCold", ReplayService.coldCount());
            report.addProperty("cacheEvictions", ReplayService.evictions());
            report.addProperty("slowestColdMs",
                    Math.round(ReplayService.slowestColdMillis() * 10.0) / 10.0);

            JsonArray chunks = new JsonArray();
            JsonArray oreLists = new JsonArray();
            long totalCompared = 0;
            long totalMismatches = 0;
            for (ChunkResult result : RESULTS) {
                JsonObject json = new JsonObject();
                json.addProperty("chunkX", result.chunkX());
                json.addProperty("chunkZ", result.chunkZ());
                json.addProperty("structureFree", result.structureFree());
                JsonArray modes = new JsonArray();
                for (ModeResult mode : result.modes()) {
                    totalCompared += mode.blocksCompared();
                    totalMismatches += mode.mismatches();
                    modes.add(modeJson(mode));
                }
                json.add("modes", modes);
                chunks.add(json);

                for (ModeResult mode : result.modes()) {
                    if (mode.featureRadius() != CLEAN_RADIUS) {
                        continue;
                    }
                    JsonObject oreList = new JsonObject();
                    oreList.addProperty("chunkX", result.chunkX());
                    oreList.addProperty("chunkZ", result.chunkZ());
                    oreList.addProperty("featureRadius", mode.featureRadius());
                    oreList.addProperty("equal", mode.oreListEqual());
                    JsonArray computed = new JsonArray();
                    mode.computedOreList().forEach(computed::add);
                    oreList.add("computed", computed);
                    JsonArray actualList = new JsonArray();
                    mode.actualOreList().forEach(actualList::add);
                    oreList.add("actual", actualList);
                    oreLists.add(oreList);

                    Files.writeString(directory.resolve("worldgen-ore-list-" + result.chunkX() + "_"
                                    + result.chunkZ() + ".txt"),
                            "# computed (local replay) = " + mode.replayOres() + " ore blocks; actual chunk = "
                                    + mode.actualOres() + " ore blocks; equal=" + mode.oreListEqual() + "\n"
                                    + "# chunk " + result.chunkX() + "," + result.chunkZ()
                                    + " featureRadius=" + mode.featureRadius() + "\n"
                                    + String.join("\n", mode.computedOreList()) + "\n");
                }
            }
            report.add("chunks", chunks);
            report.add("oreLists", oreLists);
            if (neighbourSnapshot != null) {
                JsonArray whatIs = new JsonArray();
                List<int[]> points = new ArrayList<>();
                if (!neighbourSnapshot.ores().isEmpty()) {
                    ChunkSnapshot.OrePos first = neighbourSnapshot.ores().get(0);
                    points.add(new int[]{first.x(), first.y(), first.z()});
                    ChunkSnapshot.OrePos last = neighbourSnapshot.ores()
                            .get(neighbourSnapshot.ores().size() - 1);
                    points.add(new int[]{last.x(), last.y(), last.z()});
                }
                points.add(new int[]{(neighbourChunk.x() << 4) + 8, 200, (neighbourChunk.z() << 4) + 8});
                for (int[] point : points) {
                    JsonObject query = new JsonObject();
                    query.addProperty("x", point[0]);
                    query.addProperty("y", point[1]);
                    query.addProperty("z", point[2]);
                    query.addProperty("answer", describe(neighbourSnapshot, point));
                    whatIs.add(query);
                    log("WHATIS (" + point[0] + "," + point[1] + "," + point[2] + ") = "
                            + describe(neighbourSnapshot, point));
                }
                report.add("whatIs", whatIs);
            }
            report.addProperty("blocksComparedTotal", totalCompared);
            report.addProperty("mismatchesTotalAllModes", totalMismatches);
            if (neighbourResult != null) {
                JsonObject loaded = new JsonObject();
                loaded.addProperty("chunkX", neighbourChunk.x());
                loaded.addProperty("chunkZ", neighbourChunk.z());
                loaded.addProperty("loadOrder", loadOrder);
                loaded.add("modes", new JsonArray());
                ((JsonArray) loaded.get("modes")).add(modeJson(neighbourResult));
                report.add("loadedNeighbourhood", loaded);
            }
            JsonArray screenshots = new JsonArray();
            SCREENSHOTS.forEach(screenshots::add);
            report.add("screenshots", screenshots);
            Files.writeString(directory.resolve("worldgen-replay-proof.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(report));
            log("REPORT written " + directory.resolve("worldgen-replay-proof.json").toAbsolutePath());
        } catch (Throwable throwable) {
            fail("writing the report: " + throwable);
        }
    }

    private static JsonObject modeJson(ModeResult mode) {
        JsonObject json = new JsonObject();
        json.addProperty("featureRadius", mode.featureRadius());
        json.addProperty("expectedExact", mode.expectedExact());
        json.addProperty("stage", mode.stageDescription());
        json.addProperty("blocksCompared", mode.blocksCompared());
        json.addProperty("mismatches", mode.mismatches());
        json.addProperty("interiorMismatches", mode.interiorMismatches());
        json.addProperty("distanceToBorderHistogram", mode.distanceHistogram());
        JsonArray first = new JsonArray();
        mode.firstMismatches().forEach(first::add);
        json.add("firstMismatches", first);
        JsonArray kinds = new JsonArray();
        mode.mismatchKinds().forEach(kinds::add);
        json.add("mismatchKinds", kinds);
        json.addProperty("oreBlocksComputed", mode.replayOres());
        json.addProperty("oreBlocksActual", mode.actualOres());
        json.addProperty("oreListEqual", mode.oreListEqual());
        json.addProperty("replayBlockEntityPositions", mode.replayBlockEntities());
        json.addProperty("actualBlockEntityPositions", mode.actualBlockEntities());
        json.addProperty("replayMs", Math.round(mode.coldMillis() * 10.0) / 10.0);
        json.addProperty("cacheHitMs", Math.round(mode.hitMillis() * 1000.0) / 1000.0);
        json.addProperty("scratchChunks", mode.scratchChunks());
        return json;
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("worldgen-proof");
            Files.createDirectories(directory);
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(directory.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + name + " -> " + message.getString()));
            SCREENSHOTS.add(name);
            log("SCREENSHOT requested " + directory.resolve(name).toAbsolutePath());
        } catch (Throwable throwable) {
            log("SCREENSHOT-FAILED " + label + ": " + throwable);
        }
    }

    private static void fail(String reason) {
        failure = reason;
        phase = Phase.FAILED;
        log("FAIL " + reason);
    }

    private static void log(String message) {
        System.out.println("[ToolkitWorldgenProof] " + message);
    }
}
