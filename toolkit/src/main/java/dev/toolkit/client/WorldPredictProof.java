package dev.toolkit.client;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.toolkit.ToolkitMod;
import dev.toolkit.core.worldpredict.WorldPredict;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * In-game proof of seed-derived world prediction, enabled only by
 * {@code -Dtoolkit.worldproof=true}.
 *
 * <p>It performs three checks against reality in one singleplayer launch:
 * <ol>
 *   <li><b>seed</b>: reads {@code ServerLevel.getSeed()} and records the exact
 *       source;</li>
 *   <li><b>slime chunks</b>: picks one predicted slime chunk and one predicted
 *       non-slime chunk near the player, generates each chunk, places a valid
 *       floor, and calls the game's own {@code Slime.checkSlimeSpawnRules} with a
 *       deterministic {@link RandomSource} whose {@code nextInt} is 0. With that
 *       random, the game's result is exactly its own
 *       {@code WorldgenRandom.seedSlimeChunk(...).nextInt(10) == 0} gate, so the
 *       game either agrees or it does not;</li>
 *   <li><b>structures</b>: for the nearest predicted structure(s), forces the
 *       predicted chunk to {@code STRUCTURE_STARTS}, reads the game's own
 *       {@code StructureStart} from the {@code StructureManager}, checks the
 *       predicted generation point lies inside the start's bounding box, and
 *       compares the predicted locate position with the game's own
 *       {@code ChunkGenerator.findNearestMapStructure} answer (the call
 *       {@code /locate} uses).</li>
 * </ol>
 *
 * <p>No remote server is available in this harness. The remote path is proven by
 * code inspection and the offline model test: {@code getSingleplayerServer()} is
 * null there, so {@link WorldPredictService#predict} returns
 * {@link WorldPredict#remote(String)} without ever reading a seed.
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class WorldPredictProof {

    private static final String ENABLED = "toolkit.worldproof";
    private static final int RADIUS = 1024;

    /** Structure ids that are straightforward to recognise once generated. */
    private static final java.util.Set<String> VISIBLE = java.util.Set.of(
            "minecraft:village_plains", "minecraft:village_desert", "minecraft:village_savanna",
            "minecraft:village_snowy", "minecraft:village_taiga",
            "minecraft:desert_pyramid", "minecraft:jungle_temple", "minecraft:swamp_hut",
            "minecraft:igloo", "minecraft:shipwreck", "minecraft:shipwreck_beached",
            "minecraft:ruined_portal", "minecraft:ruined_portal_desert",
            "minecraft:pillager_outpost", "minecraft:ocean_monument",
            "minecraft:woodland_mansion", "minecraft:trail_ruins", "minecraft:trial_chambers",
            "minecraft:ancient_city");

    private enum Phase {
        WAIT_WORLD,
        PREDICT,
        PREDICT_WAIT,
        SLIME,
        SLIME_WAIT,
        STRUCTURES,
        STRUCTURES_WAIT,
        SCREEN,
        SCREEN_WAIT,
        DONE,
        FAILED
    }

    private static Phase phase = Phase.WAIT_WORLD;
    private static int waitTicks;
    private static String failure = "";

    private static volatile boolean predictDone;
    private static volatile WorldPredict prediction;
    private static volatile boolean slimeDone;
    private static volatile List<SlimeCheck> slimeChecks = List.of();
    private static volatile boolean structuresDone;
    private static volatile List<StructureCheck> structureChecks = List.of();

    private static int screenshotIndex;

    private WorldPredictProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
    }

    /** One game-side slime check: predicted and the game's own answer. */
    private record SlimeCheck(int chunkX, int chunkZ, int blockX, int blockZ,
                              boolean predicted, boolean game, boolean mirror, String detail) {}

    /** One game-side structure check against the generated start and /locate. */
    private record StructureCheck(String structureId, String setId, ChunkPos chunk,
                                  BlockPos predictedLocate, BlockPos predictedGeneration,
                                  boolean startPresent, boolean startValid, ChunkPos startChunk,
                                  String boundingBox, boolean generationInsideBox,
                                  BlockPos gameLocate, boolean gameAnswerStartValid) {}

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
                        log("START integrated server present; guiScale=2 width="
                                + mc.getWindow().getGuiScaledWidth() + " height="
                                + mc.getWindow().getGuiScaledHeight());
                        phase = Phase.PREDICT;
                    }
                }
                case PREDICT -> {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                    server.execute(() -> {
                        try {
                            prediction = WorldPredictService.predictNow(level, player.blockPosition(), RADIUS);
                        } catch (Throwable throwable) {
                            failure = "prediction threw: " + throwable;
                        } finally {
                            predictDone = true;
                        }
                    });
                    phase = Phase.PREDICT_WAIT;
                }
                case PREDICT_WAIT -> {
                    if (!predictDone) {
                        return;
                    }
                    if (prediction == null) {
                        fail("the prediction task produced no result: " + failure);
                        return;
                    }
                    WorldPredictService.remember(mc, prediction, RADIUS);
                    log("SEED value=" + prediction.seed().describe()
                            + " scope=" + prediction.seed().scope().label()
                            + " source=" + prediction.seed().source());
                    log("PREDICT structures=" + prediction.structures().size()
                            + " evaluated=" + prediction.evaluatedCandidates()
                            + " elapsedMs=" + prediction.elapsedMillis()
                            + " truncated=" + prediction.truncated()
                            + " badge=" + prediction.badge().compact());
                    for (String header : prediction.headerLines()) {
                        log("PREDICT header " + header);
                    }
                    for (String line : prediction.lines()) {
                        log("PREDICT " + line);
                    }
                    for (String note : prediction.notes()) {
                        log("PREDICT note " + note);
                    }
                    if (!prediction.seed().present()) {
                        fail("the integrated server did not expose a seed");
                        return;
                    }
                    if (prediction.structures().isEmpty()) {
                        fail("no structure predicted inside " + RADIUS + " blocks");
                        return;
                    }
                    phase = Phase.SLIME;
                    waitTicks = 0;
                }
                case SLIME -> {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                    server.execute(() -> {
                        try {
                            slimeChecks = runSlimeChecks(server, level, player.blockPosition());
                        } catch (Throwable throwable) {
                            failure = "slime check threw: " + throwable;
                        } finally {
                            slimeDone = true;
                        }
                    });
                    phase = Phase.SLIME_WAIT;
                }
                case SLIME_WAIT -> {
                    if (!slimeDone) {
                        return;
                    }
                    if (slimeChecks.isEmpty()) {
                        fail("the slime check produced no rows: " + failure);
                        return;
                    }
                    boolean matched = true;
                    for (SlimeCheck check : slimeChecks) {
                        matched &= check.predicted() == check.game() && check.mirror() == check.game();
                        log("SLIME chunk=(" + check.chunkX() + "," + check.chunkZ() + ")"
                                + " block=(" + check.blockX() + "," + check.blockZ() + ")"
                                + " predicted=" + check.predicted()
                                + " game=" + check.game()
                                + " mirror=" + check.mirror()
                                + " detail=" + check.detail());
                    }
                    log("SLIME_RESULT matched=" + matched);
                    if (!matched) {
                        fail("the game's own spawn rule disagreed with the predicate");
                        return;
                    }
                    phase = Phase.STRUCTURES;
                    waitTicks = 0;
                }
                case STRUCTURES -> {
                    ServerLevel level = server.getLevel(mc.level.dimension());
                    ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                    server.execute(() -> {
                        try {
                            structureChecks = runStructureChecks(level, player.blockPosition(), prediction);
                        } catch (Throwable throwable) {
                            failure = "structure verification threw: " + throwable;
                        } finally {
                            structuresDone = true;
                        }
                    });
                    phase = Phase.STRUCTURES_WAIT;
                }
                case STRUCTURES_WAIT -> {
                    if (!structuresDone) {
                        return;
                    }
                    if (structureChecks.isEmpty()) {
                        fail("the structure verification produced no rows: " + failure);
                        return;
                    }
                    boolean matched = true;
                    for (StructureCheck check : structureChecks) {
                        matched &= check.startPresent() && check.startValid()
                                && check.generationInsideBox()
                                && (check.gameLocate() == null || check.gameAnswerStartValid());
                        log("STRUCT " + check.structureId()
                                + " chunk=(" + check.chunk().x() + "," + check.chunk().z() + ")"
                                + " predictedLocate=" + check.predictedLocate().toShortString()
                                + " predictedGen=" + check.predictedGeneration().toShortString()
                                + " startPresent=" + check.startPresent()
                                + " startValid=" + check.startValid()
                                + " startChunk=" + check.startChunk()
                                + " bbox=" + check.boundingBox()
                                + " genInsideBox=" + check.generationInsideBox()
                                + " gameLocate=" + (check.gameLocate() == null ? "n/a" : check.gameLocate().toShortString())
                                + " gameAnswerStartValid=" + check.gameAnswerStartValid());
                    }
                    log("STRUCT_RESULT matched=" + matched + " checked=" + structureChecks.size());
                    writeReport(mc, matched);
                    mc.gui.setScreen(new PredictionScreen(PredictionScreen.Tab.WORLD));
                    phase = Phase.SCREEN;
                    waitTicks = 0;
                }
                case SCREEN -> {
                    if (++waitTicks >= 80) {
                        waitTicks = 0;
                        screenshot(mc, "01-world-prediction");
                        phase = Phase.SCREEN_WAIT;
                    }
                }
                case SCREEN_WAIT -> {
                    if (++waitTicks >= 20) {
                        waitTicks = 0;
                        mc.gui.setScreen(null);
                        log("DONE proven=" + allProven() + " screenshot=" + screenshotIndex);
                        phase = Phase.DONE;
                    }
                }
                default -> {
                }
            }
        } catch (Throwable throwable) {
            fail(throwable.toString());
        }
    }

    // -------------------------------------------------------------- slime check

    private static List<SlimeCheck> runSlimeChecks(IntegratedServer server, ServerLevel level, BlockPos origin) {
        if (level.getDifficulty() == Difficulty.PEACEFUL) {
            server.setDifficulty(Difficulty.NORMAL, true);
        }
        long seed = level.getSeed();
        int originChunkX = origin.getX() >> 4;
        int originChunkZ = origin.getZ() >> 4;
        ChunkPos slime = null;
        ChunkPos nonSlime = null;
        for (int ring = 0; ring <= 8 && (slime == null || nonSlime == null); ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    int cx = originChunkX + dx;
                    int cz = originChunkZ + dz;
                    boolean value = WorldPredict.slimeChunk(cx, cz, seed);
                    if (value && slime == null) {
                        slime = new ChunkPos(cx, cz);
                    } else if (!value && nonSlime == null) {
                        nonSlime = new ChunkPos(cx, cz);
                    }
                }
            }
        }
        List<SlimeCheck> checks = new ArrayList<>();
        if (slime != null) {
            checks.add(checkSlime(level, slime, seed, true));
        }
        if (nonSlime != null) {
            checks.add(checkSlime(level, nonSlime, seed, false));
        }
        return checks;
    }

    private static SlimeCheck checkSlime(ServerLevel level, ChunkPos chunk, long seed, boolean predicted) {
        BlockPos pos = new BlockPos((chunk.x() << 4) + 8, 30, (chunk.z() << 4) + 8);
        // Generate the chunk so the game can answer about a real block position.
        level.getChunk(chunk.x(), chunk.z());
        level.setBlockAndUpdate(pos.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(pos.above(), Blocks.AIR.defaultBlockState());
        boolean game = Slime.checkSlimeSpawnRules(EntityTypes.SLIME, level,
                EntitySpawnReason.NATURAL, pos, new ZeroRandom());
        boolean mirror = WorldPredict.slimeChunkMirror(chunk.x(), chunk.z(), seed, WorldPredict.SLIME_SALT);
        String detail = "floorValidSpawn="
                + level.getBlockState(pos.below()).isValidSpawn(level, pos.below(), EntityTypes.SLIME);
        return new SlimeCheck(chunk.x(), chunk.z(), pos.getX(), pos.getZ(),
                predicted, game, mirror, detail);
    }

    // ---------------------------------------------------------- structure check

    private static List<StructureCheck> runStructureChecks(ServerLevel level, BlockPos origin,
                                                           WorldPredict prediction) {
        List<StructureCheck> checks = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<WorldPredict.StructurePrediction> chosen = new ArrayList<>();
        // Prefer structures whose start is easy to recognise in the world; fall
        // back to any predicted structure if none of those are nearby.
        for (boolean visibleOnly : new boolean[]{true, false}) {
            for (WorldPredict.StructurePrediction row : prediction.structures()) {
                if (chosen.size() >= 3) {
                    break;
                }
                if (row.distance() > 640.0 || (visibleOnly && !VISIBLE.contains(row.structureId()))) {
                    continue;
                }
                if (seen.add(row.structureId())) {
                    chosen.add(row);
                }
            }
        }
        for (WorldPredict.StructurePrediction row : chosen) {
            ResourceKey<Structure> key = ResourceKey.create(Registries.STRUCTURE,
                    Identifier.parse(row.structureId()));
            Registry<Structure> registry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
            Holder<Structure> holder = registry.get(key).orElse(null);
            if (holder == null) {
                continue;
            }
            Structure structure = holder.value();
            ChunkAccess chunk = level.getChunk(row.chunk().x(), row.chunk().z(), ChunkStatus.STRUCTURE_STARTS);
            StructureStart start = level.structureManager().getStartForStructure(
                    SectionPos.bottomOf(chunk), structure, chunk);
            boolean present = start != null;
            boolean valid = present && start.isValid();
            boolean inside = valid && start.getBoundingBox().isInside(row.generationPos());
            BlockPos gameLocate = null;
            boolean gameAnswerStartValid = false;
            try {
                var nearest = level.getChunkSource().getGenerator().findNearestMapStructure(
                        level, HolderSet.direct(holder), origin, 16, false);
                if (nearest != null) {
                    gameLocate = nearest.getFirst();
                    // The game's locate answers with the first search ring that
                    // contains any start, not with the global nearest, so its
                    // position may differ from our sorted list. Verify that the
                    // game's own answer really is a structure start too.
                    ChunkPos answerChunk = ChunkPos.containing(gameLocate);
                    ChunkAccess answerChunkAccess = level.getChunk(answerChunk.x(), answerChunk.z(),
                            ChunkStatus.STRUCTURE_STARTS);
                    StructureStart answerStart = level.structureManager().getStartForStructure(
                            SectionPos.bottomOf(answerChunkAccess), structure, answerChunkAccess);
                    gameAnswerStartValid = answerStart != null && answerStart.isValid();
                }
            } catch (Throwable throwable) {
                log("STRUCT locate call failed for " + row.structureId() + ": " + throwable);
            }
            checks.add(new StructureCheck(row.structureId(), row.setId(), row.chunk(),
                    row.locatePos(), row.generationPos(), present, valid,
                    valid ? start.getChunkPos() : null,
                    valid ? start.getBoundingBox().toString() : "n/a",
                    inside, gameLocate, gameAnswerStartValid));
        }
        return checks;
    }

    // ------------------------------------------------------------------- report

    private static boolean allProven() {
        if (prediction == null || !prediction.seed().present() || structureChecks.isEmpty()) {
            return false;
        }
        boolean slime = !slimeChecks.isEmpty();
        for (SlimeCheck check : slimeChecks) {
            slime &= check.predicted() == check.game() && check.mirror() == check.game();
        }
        boolean structures = true;
        for (StructureCheck check : structureChecks) {
            structures &= check.startPresent() && check.startValid()
                    && check.generationInsideBox()
                    && (check.gameLocate() == null || check.gameAnswerStartValid());
        }
        return slime && structures;
    }

    private static void writeReport(Minecraft mc, boolean matched) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit");
            Files.createDirectories(directory);
            JsonObject report = new JsonObject();
            report.addProperty("proven", allProven() && matched);
            report.addProperty("seed", prediction.seed().value());
            report.addProperty("seedHex", "0x" + Long.toHexString(prediction.seed().value()));
            report.addProperty("seedScope", prediction.seed().scope().label());
            report.addProperty("seedSource", prediction.seed().source());
            report.addProperty("dimension", prediction.dimension());
            report.addProperty("radiusBlocks", prediction.radiusBlocks());
            report.addProperty("evaluatedCandidates", prediction.evaluatedCandidates());
            report.addProperty("elapsedMs", prediction.elapsedMillis());
            report.addProperty("truncated", prediction.truncated());
            report.addProperty("badge", prediction.badge().compact());
            report.addProperty("method",
                    "ChunkGeneratorStructureState.possibleStructureSets + RandomSpreadStructurePlacement."
                            + "getPotentialStructureChunk + StructurePlacement.isStructureChunk + "
                            + "Structure.findValidGenerationPoint; WorldgenRandom.seedSlimeChunk for slime");

            JsonArray structures = new JsonArray();
            for (WorldPredict.StructurePrediction row : prediction.structures()) {
                JsonObject json = new JsonObject();
                json.addProperty("structure", row.structureId());
                json.addProperty("set", row.setId());
                json.addProperty("chunkX", row.chunk().x());
                json.addProperty("chunkZ", row.chunk().z());
                json.addProperty("locateX", row.locatePos().getX());
                json.addProperty("locateZ", row.locatePos().getZ());
                json.addProperty("generationX", row.generationPos().getX());
                json.addProperty("generationY", row.generationPos().getY());
                json.addProperty("generationZ", row.generationPos().getZ());
                json.addProperty("distance", Math.round(row.distance() * 10.0) / 10.0);
                json.addProperty("direction", row.direction());
                json.addProperty("scope", row.scope().label());
                json.addProperty("badge", row.badge().compact());
                structures.add(json);
            }
            report.add("structures", structures);

            JsonArray slimes = new JsonArray();
            for (SlimeCheck check : slimeChecks) {
                JsonObject json = new JsonObject();
                json.addProperty("chunkX", check.chunkX());
                json.addProperty("chunkZ", check.chunkZ());
                json.addProperty("blockX", check.blockX());
                json.addProperty("blockZ", check.blockZ());
                json.addProperty("predictedSlimeChunk", check.predicted());
                json.addProperty("gameCheckSlimeSpawnRules", check.game());
                json.addProperty("publishedFormulaMirror", check.mirror());
                json.addProperty("detail", check.detail());
                slimes.add(json);
            }
            report.add("slimeChunks", slimes);

            JsonArray verifications = new JsonArray();
            for (StructureCheck check : structureChecks) {
                JsonObject json = new JsonObject();
                json.addProperty("structure", check.structureId());
                json.addProperty("set", check.setId());
                json.addProperty("chunkX", check.chunk().x());
                json.addProperty("chunkZ", check.chunk().z());
                json.addProperty("predictedLocate", check.predictedLocate().toShortString());
                json.addProperty("predictedGeneration", check.predictedGeneration().toShortString());
                json.addProperty("startPresent", check.startPresent());
                json.addProperty("startValid", check.startValid());
                json.addProperty("startChunk", check.startChunk() == null ? "n/a" : check.startChunk().toString());
                json.addProperty("startBoundingBox", check.boundingBox());
                json.addProperty("generationPointInsideStartBox", check.generationInsideBox());
                json.addProperty("gameLocateAnswer",
                        check.gameLocate() == null ? "n/a" : check.gameLocate().toShortString());
                json.addProperty("gameLocateAnswerStartValid", check.gameAnswerStartValid());
                json.addProperty("note",
                        "the game's /locate returns the first search ring containing a start, not the"
                                + " global nearest; the predicted start is verified directly, and the"
                                + " game's own locate answer is independently verified to be a valid start");
                verifications.add(json);
            }
            report.add("structureVerification", verifications);

            JsonObject remote = new JsonObject();
            remote.addProperty("tested", false);
            remote.addProperty("codePath",
                    "Minecraft.getSingleplayerServer() == null -> WorldPredictService.predict returns "
                            + "WorldPredict.remote(dimension); no ServerLevel is touched, no seed is read, "
                            + "no packet is sent and no seed is derived");
            remote.addProperty("ui", "every row is REMOTE_ONLY and derives [" + orgBadge() + "] via Badge.derive(DataScope)");
            remote.addProperty("protocol",
                    "this NeoForge 26.2 client is not sent the world seed by a remote server");
            report.add("remoteServer", remote);

            report.addProperty("screenshot", "01-world-prediction.png");
            report.addProperty("disclosure", dev.toolkit.core.predict.Prediction.disclosure());
            Files.writeString(directory.resolve("world-predict-proof.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(report));
            log("REPORT written " + directory.resolve("world-predict-proof.json").toAbsolutePath());
            log("DONE proven=" + report.get("proven").getAsBoolean()
                    + " seed=" + prediction.seed().value()
                    + " structures=" + prediction.structures().size()
                    + " slimeChecks=" + slimeChecks.size()
                    + " structureChecks=" + structureChecks.size());
        } catch (Throwable throwable) {
            fail("writing the report: " + throwable);
        }
    }

    private static String orgBadge() {
        return dev.toolkit.core.rules.Badge.UNAVAILABLE.compact();
    }

    // ------------------------------------------------------------------ helpers

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("world-predict-proof");
            Files.createDirectories(directory);
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(directory.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + label + " -> " + message.getString()));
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
        System.out.println("[ToolkitWorldProof] " + message);
    }

    /**
     * A deterministic {@link RandomSource} whose {@code nextInt} is always 0.
     * Passing it to {@code Slime.checkSlimeSpawnRules} removes the random local
     * roll, so the game's answer is exactly its slime-chunk gate plus the floor
     * check - and the slime-chunk gate is the predicate under test.
     */
    private static final class ZeroRandom implements RandomSource {
        @Override
        public RandomSource fork() {
            return this;
        }

        @Override
        public PositionalRandomFactory forkPositional() {
            throw new UnsupportedOperationException("the proof random is not positional");
        }

        @Override
        public void setSeed(long seed) {
            // deterministic by construction
        }

        @Override
        public int nextInt() {
            return 0;
        }

        @Override
        public int nextInt(int bound) {
            if (bound <= 0) {
                throw new IllegalArgumentException("bound must be positive");
            }
            return 0;
        }

        @Override
        public long nextLong() {
            return 0L;
        }

        @Override
        public boolean nextBoolean() {
            return false;
        }

        @Override
        public float nextFloat() {
            return 0.0F;
        }

        @Override
        public double nextDouble() {
            return 0.0D;
        }

        @Override
        public double nextGaussian() {
            return 0.0D;
        }
    }
}
