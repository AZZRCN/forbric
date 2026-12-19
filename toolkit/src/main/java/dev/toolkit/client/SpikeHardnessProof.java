package dev.toolkit.client;

import com.google.gson.GsonBuilder;
import dev.toolkit.core.GraphNode;
import dev.toolkit.core.GraphWalker;
import dev.toolkit.core.PatchRecord;
import dev.toolkit.core.ReflectAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The measured invalidation proof.
 *
 * <p>It does not assert that a field changed. It drives the game's own survival
 * breaking path ({@link MultiPlayerGameMode#startDestroyBlock}, then
 * {@code continueDestroyBlock} once per client tick), measures how many ticks the
 * block survives, and compares that with the number of ticks the value the break
 * logic actually consumes predicts.
 *
 * <p>Sequence: place sandstone, break it unmodified (baseline), edit
 * {@code BlockStateBase.destroySpeed} through the generic object-graph editor,
 * re-place the same block, break it again, and require both measurements to match
 * their own predicted tick count. A write that "succeeds" but is defeated by a
 * cache produces editedMeasuredTicks == baselineMeasuredTicks, which fails the
 * proof instead of being reported as a win.
 */
public final class SpikeHardnessProof {

    private static final String PROP = "toolkit.spike.hardness";
    private static final String REAPPLY = "toolkit.spike.reapply";

    private enum Phase {
        WAIT, SETUP, BASELINE_START, BASELINE_BREAK, BASELINE_DONE,
        EDIT_WAIT, EDITED_START, EDITED_BREAK, FINISH,
        REAPPLY_BREAK, BASELINE_WAIT, SERVER_SETTLE,
        SCREENSHOT_WAIT, SCREENSHOT_DONE, DONE, FAILED
    }

    private static Phase phase = Phase.WAIT;
    private static int waitTicks;
    private static int measureTicks;
    private static int progressTicks;
    private static int setupAttempts;

    private static volatile BlockPos target;
    private static volatile String setupNote = "";

    private static int baselineTicks = -1;
    private static int editedTicks = -1;
    private static int reapplyTicks = -1;
    private static float baselineSpeed = -1.0F;
    private static float editedSpeed = -1.0F;
    private static float reapplySpeed = -1.0F;
    private static float baselineProgress = -1.0F;
    private static float editedProgress = -1.0F;
    private static float reapplyProgress = -1.0F;
    private static int baselinePredicted = -1;
    private static int editedPredicted = -1;
    private static int reapplyPredicted = -1;
    private static String writeMechanism = "";
    private static String failure = "";
    private static String blockId = "?";
    private static boolean patchExported;

    private SpikeHardnessProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(PROP);
    }

    public static void tick(Minecraft mc) {
        if (!enabled() || phase == Phase.DONE || phase == Phase.FAILED) {
            return;
        }
        if (mc.player == null || mc.level == null) {
            return;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }

        switch (phase) {
            case WAIT -> {
                if (++waitTicks >= 40) {
                    submitSetup(mc, server);
                    phase = Phase.SETUP;
                    waitTicks = 0;
                }
            }
            case SETUP -> {
                forceSurvivalClient(mc);
                if (++waitTicks >= 25 && target != null) {
                    BlockState state = mc.level.getBlockState(target);
                    if (state.getBlock() == Blocks.SANDSTONE) {
                        begin(mc, state);
                    } else if (waitTicks > 120) {
                        if (setupAttempts++ < 5) {
                            submitSetup(mc, server);
                            waitTicks = 0;
                        } else {
                            fail("target block never appeared client-side at " + target
                                    + " state=" + state + " setupNote=" + setupNote);
                        }
                    }
                }
            }
            case BASELINE_START -> {
                BlockState state = mc.level.getBlockState(target);
                baselineSpeed = state.getDestroySpeed(mc.level, target);
                baselineProgress = state.getDestroyProgress(mc.player, mc.level, target);
                baselinePredicted = predictedTicks(baselineProgress);
                log("BASELINE-START destroySpeed=" + baselineSpeed
                        + " progressPerTick=" + baselineProgress
                        + " predictedTicks=" + baselinePredicted);
                if (baselineProgress <= 0.0F) {
                    fail("baseline progressPerTick=" + baselineProgress + " (block is unbreakable in survival)");
                    return;
                }
                resetDestroyDelay(mc);
                mc.gameMode.startDestroyBlock(target, Direction.UP);
                measureTicks = 0;
                progressTicks = 0;
                phase = Phase.BASELINE_BREAK;
            }
            case BASELINE_BREAK -> {
                if (continueBreaking(mc)) {
                    baselineTicks = measureTicks;
                    log("BASELINE-DONE measuredTicks=" + baselineTicks
                            + " progressTicks=" + progressTicks
                            + " predictedTicks=" + baselinePredicted);
                    waitTicks = 0;
                    phase = Phase.BASELINE_DONE;
                }
            }
            case BASELINE_DONE -> {
                if (++waitTicks >= 12) {
                    // The world now holds air at the target. The BlockState instance is
                    // interned, so the canonical sandstone state is the same object that
                    // was in the world; edit it, then place it again for the second break.
                    edit(mc, server, Blocks.SANDSTONE.defaultBlockState());
                }
            }
            case EDIT_WAIT -> {
                if (++waitTicks >= 15) {
                    BlockState state = mc.level.getBlockState(target);
                    if (state.getBlock() != Blocks.SANDSTONE) {
                        if (waitTicks > 80) {
                            fail("edited target did not appear: " + state);
                        }
                        return;
                    }
                    editedSpeed = state.getDestroySpeed(mc.level, target);
                    editedProgress = state.getDestroyProgress(mc.player, mc.level, target);
                    editedPredicted = predictedTicks(editedProgress);
                    log("EDITED-START destroySpeed=" + editedSpeed
                            + " progressPerTick=" + editedProgress
                            + " predictedTicks=" + editedPredicted
                            + " mechanism=" + writeMechanism);
                    resetDestroyDelay(mc);
                    mc.gameMode.startDestroyBlock(target, Direction.UP);
                    measureTicks = 0;
                    progressTicks = 0;
                    phase = Phase.EDITED_BREAK;
                }
            }
            case EDITED_BREAK -> {
                if (continueBreaking(mc)) {
                    editedTicks = measureTicks;
                    log("EDITED-DONE measuredTicks=" + editedTicks
                            + " progressTicks=" + progressTicks
                            + " predictedTicks=" + editedPredicted);
                    phase = Phase.FINISH;
                }
            }
            case REAPPLY_BREAK -> {
                if (continueBreaking(mc)) {
                    reapplyTicks = measureTicks;
                    log("REAPPLY-DONE measuredTicks=" + reapplyTicks
                            + " progressTicks=" + progressTicks
                            + " predictedTicks=" + reapplyPredicted
                            + " destroySpeed=" + reapplySpeed);
                    // The server processes the STOP packet asynchronously. If we restored
                    // the baseline immediately, its delayed-destroy state (armed with the
                    // reapply start tick) could destroy the freshly placed baseline block
                    // early. Clear the server break state, then wait before re-placing.
                    clearServerBreakState(server);
                    waitTicks = 0;
                    phase = Phase.SERVER_SETTLE;
                }
            }
            case SERVER_SETTLE -> {
                if (++waitTicks >= 10) {
                    restoreBaseline(mc);
                    place(server, target);
                    waitTicks = 0;
                    phase = Phase.BASELINE_WAIT;
                }
            }
            case BASELINE_WAIT -> {
                if (++waitTicks >= 15) {
                    BlockState state = mc.level.getBlockState(target);
                    if (state.getBlock() != Blocks.SANDSTONE) {
                        if (waitTicks > 80) {
                            fail("baseline target did not appear: " + state);
                        }
                        return;
                    }
                    baselineSpeed = state.getDestroySpeed(mc.level, target);
                    baselineProgress = state.getDestroyProgress(mc.player, mc.level, target);
                    baselinePredicted = predictedTicks(baselineProgress);
                    log("BASELINE-START restored destroySpeed=" + baselineSpeed
                            + " progressPerTick=" + baselineProgress
                            + " predictedTicks=" + baselinePredicted);
                    resetDestroyDelay(mc);
                    mc.gameMode.startDestroyBlock(target, Direction.UP);
                    measureTicks = 0;
                    progressTicks = 0;
                    phase = Phase.BASELINE_BREAK;
                }
            }
            case FINISH -> finish(mc);
            case SCREENSHOT_WAIT -> {
                if (++waitTicks >= 10) {
                    try {
                        net.minecraft.client.Screenshot.grab(mc, false);
                        log("SCREENSHOT requested (the game writes it under screenshots/)");
                    } catch (Throwable failure) {
                        log("SCREENSHOT-FAILED " + failure);
                    }
                    waitTicks = 0;
                    phase = Phase.SCREENSHOT_DONE;
                }
            }
            case SCREENSHOT_DONE -> {
                if (++waitTicks >= 5) {
                    if (mc.gui.screen() instanceof ToolkitScreen) {
                        mc.gui.setScreen(null);
                    }
                    log("DONE");
                    phase = Phase.DONE;
                }
            }
            default -> {
            }
        }
    }

    private static void submitSetup(Minecraft mc, IntegratedServer server) {
        server.execute(() -> {
            try {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) {
                    setupNote = "no server player yet";
                    return;
                }
                ServerPlayer player = players.get(0);
                // The demo save's data pack teleports the player to (0,94,0), which can
                // be inside vanilla spawn protection. An ordinary survival player would
                // then have the break rejected server-side and the measurement would
                // measure nothing. Make the host player an operator (as single-player
                // cheats would) so spawn protection cannot veto the break.
                server.getPlayerList().op(player.nameAndId());
                player.setGameMode(GameType.SURVIVAL);
                player.getInventory().clearContent();
                player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                ServerLevel level = player.level();
                BlockPos pos = player.blockPosition().above(2);
                level.setBlockAndUpdate(pos, Blocks.SANDSTONE.defaultBlockState());
                level.setBlockAndUpdate(pos.above(1), Blocks.AIR.defaultBlockState());
                target = pos;
                BlockState state = Blocks.SANDSTONE.defaultBlockState();
                Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                blockId = id == null ? "?" : id.toString();
                setupNote = "server target=" + pos.toShortString() + " block=" + blockId
                        + " gameType=" + player.gameMode.getGameModeForPlayer();
                log("SETUP " + setupNote);
            } catch (Throwable failure) {
                setupNote = "setup threw " + failure;
                log("SETUP-FAILED " + failure);
            }
        });
    }

    private static void forceSurvivalClient(Minecraft mc) {
        if (mc.player == null) {
            return;
        }
        mc.gameMode.setLocalMode(GameType.SURVIVAL);
        mc.player.getAbilities().instabuild = false;
        mc.player.getAbilities().mayBuild = true;
        mc.player.getAbilities().flying = false;
    }

    private static void begin(Minecraft mc, BlockState state) {
        if (Boolean.getBoolean(REAPPLY)) {
            // The patch was applied at world join by PatchStore. Measure that
            // fresh-JVM/patch-applied state first; in full mode we then restore the
            // vanilla destroyTime read from the block itself and run the A/B pair in
            // the same JVM, so the before/after numbers are from one process.
            reapplySpeed = state.getDestroySpeed(mc.level, target);
            reapplyProgress = state.getDestroyProgress(mc.player, mc.level, target);
            reapplyPredicted = predictedTicks(reapplyProgress);
            editedSpeed = reapplySpeed;
            editedProgress = reapplyProgress;
            editedPredicted = reapplyPredicted;
            log("REAPPLY-MODE destroySpeed=" + reapplySpeed
                    + " progressPerTick=" + reapplyProgress
                    + " predictedTicks=" + reapplyPredicted
                    + " full=" + Boolean.getBoolean("toolkit.spike.full"));
            resetDestroyDelay(mc);
            mc.gameMode.startDestroyBlock(target, Direction.UP);
            measureTicks = 0;
            progressTicks = 0;
            phase = Boolean.getBoolean("toolkit.spike.full") ? Phase.REAPPLY_BREAK : Phase.EDITED_BREAK;
            return;
        }
        phase = Phase.BASELINE_START;
    }

    /**
     * Reads the original hardness from the block's own {@code defaultDestroyTime()}
     * and writes it back through the generic graph editor. This is what makes the
     * fresh-JVM run able to show a baseline after the patch was applied at join.
     */
    private static void restoreBaseline(Minecraft mc) {
        try {
            java.lang.reflect.Method original = Blocks.SANDSTONE.getClass()
                    .getMethod("defaultDestroyTime");
            original.setAccessible(true);
            float vanilla = (Float) original.invoke(Blocks.SANDSTONE);
            BlockState state = Blocks.SANDSTONE.defaultBlockState();
            GraphWalker walker = new GraphWalker();
            GraphNode root = walker.root(state);
            GraphNode speedNode = null;
            for (GraphNode child : root.children()) {
                if (child.segment() != null && "destroySpeed".equals(child.segment().field)) {
                    speedNode = child;
                    break;
                }
            }
            if (speedNode == null) {
                fail("restore: generic walk did not find destroySpeed");
                return;
            }
            GraphNode.WriteOutcome outcome = speedNode.write(Float.toString(vanilla));
            log("BASELINE-RESTORED source=Block.defaultDestroyTime() value=" + vanilla
                    + " mechanism=" + outcome.mechanism()
                    + " consumer=" + state.getDestroySpeed(mc.level, target));
        } catch (Throwable failure) {
            fail("restore baseline failed: " + failure);
        }
    }

    private static void resetDestroyDelay(Minecraft mc) {
        try {
            Field field = ReflectAccess.findField(MultiPlayerGameMode.class, "destroyDelay");
            if (field != null && mc.gameMode != null) {
                ReflectAccess.write(mc.gameMode, field, 0);
            }
        } catch (Throwable failure) {
            log("DELAY-RESET-FAILED " + failure);
        }
    }

    /**
     * Clears the integrated server's own break state through the same generic
     * field writer the editor uses. Without this, a STOP packet from the reapply
     * measurement can arm {@code hasDelayedDestroy} with the old start tick and
     * the server destroys the next placed block too early.
     */
    private static void clearServerBreakState(IntegratedServer server) {
        server.execute(() -> {
            try {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) {
                    return;
                }
                Object gameMode = players.get(0).gameMode;
                for (String name : List.of("isDestroyingBlock", "hasDelayedDestroy")) {
                    Field field = ReflectAccess.findField(gameMode.getClass(), name);
                    if (field != null) {
                        ReflectAccess.write(gameMode, field, false);
                    }
                }
                log("SERVER-BREAK-STATE cleared isDestroyingBlock/hasDelayedDestroy");
            } catch (Throwable failure) {
                log("SERVER-BREAK-STATE-FAILED " + failure);
            }
        });
    }

    private static void edit(Minecraft mc, IntegratedServer server, BlockState state) {
        float newValue = Float.parseFloat(System.getProperty("toolkit.spike.newHardness", "0.15"));
        GraphWalker walker = new GraphWalker();
        GraphNode root = walker.root(state);
        GraphNode speedNode = null;
        for (GraphNode child : root.children()) {
            if (child.segment() != null && "destroySpeed".equals(child.segment().field)) {
                speedNode = child;
                break;
            }
        }
        if (speedNode == null) {
            fail("generic graph walk did not find a field named destroySpeed on " + state.getClass().getName());
            return;
        }
        float before = (Float) speedNode.value();
        GraphNode.WriteOutcome outcome = speedNode.write(Float.toString(newValue));
        if (!outcome.ok()) {
            fail("generic editor could not write destroySpeed: " + outcome.message());
            return;
        }
        writeMechanism = outcome.mechanism();
        float consumerValue = state.getDestroySpeed(mc.level, target);
        log("EDIT path=" + speedNode.path()
                + " fieldFound=true mechanism=" + writeMechanism
                + " before=" + before
                + " afterFieldWrite=" + speedNode.value()
                + " consumerGetDestroySpeed=" + consumerValue
                + " final=" + speedNode.field().getModifiers());

        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        PatchRecord record = PatchRecord.of("blockstate", id == null ? blockId : id.toString(),
                speedNode.segments(), speedNode.path(), speedNode.editType(),
                consumerValue, writeMechanism);
        PatchStore.add(record);
        String export = PatchStore.export(mc);
        patchExported = export.startsWith("exported");
        log("PATCH " + export + " record=" + record.display());

        place(server, target);
        phase = Phase.EDIT_WAIT;
        waitTicks = 0;
    }

    private static void place(IntegratedServer server, BlockPos pos) {
        server.execute(() -> {
            try {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) {
                    return;
                }
                ServerLevel level = players.get(0).level();
                level.setBlockAndUpdate(pos, Blocks.SANDSTONE.defaultBlockState());
            } catch (Throwable failure) {
                log("PLACE-FAILED " + failure);
            }
        });
    }

    private static boolean continueBreaking(Minecraft mc) {
        measureTicks++;
        float before = clientProgress(mc);
        mc.gameMode.continueDestroyBlock(target, Direction.UP);
        float after = clientProgress(mc);
        boolean air = mc.level.getBlockState(target).isAir();
        if (after > before + 1.0E-7F || (air && before > 0.0F)) {
            progressTicks++;
        }
        if (measureTicks % 10 == 0) {
            log("progress tick=" + measureTicks + " progressTicks=" + progressTicks
                    + " destroyProgress=" + after);
        }
        if (air) {
            return true;
        }
        if (measureTicks > 400) {
            fail("break did not complete in 400 ticks at " + target + " state="
                    + mc.level.getBlockState(target) + " destroyProgress=" + after);
            return false;
        }
        return false;
    }

    private static float clientProgress(Minecraft mc) {
        try {
            Field field = ReflectAccess.findField(MultiPlayerGameMode.class, "destroyProgress");
            if (field == null || mc.gameMode == null) {
                return Float.NaN;
            }
            return (Float) ReflectAccess.read(mc.gameMode, field);
        } catch (Throwable failure) {
            return Float.NaN;
        }
    }

    private static int predictedTicks(float progressPerTick) {
        if (!(progressPerTick > 0.0F)) {
            return -1;
        }
        return (int) Math.ceil(1.0D / progressPerTick);
    }

    private static void finish(Minecraft mc) {
        float expected = Float.parseFloat(System.getProperty("toolkit.spike.newHardness", "0.15"));
        boolean full = Boolean.getBoolean(REAPPLY) && Boolean.getBoolean("toolkit.spike.full");
        boolean reapplyMatched = reapplyPredicted > 0
                && Math.abs(reapplyTicks - reapplyPredicted) <= 2
                && Math.abs(reapplySpeed - expected) < 1.0E-4F;
        boolean speedChanged = Math.abs(editedSpeed - expected) < 1.0E-4F
                && editedSpeed < baselineSpeed * 0.9F;
        boolean baselineMatched = baselinePredicted > 0
                && Math.abs(baselineTicks - baselinePredicted) <= 2;
        boolean editedMatched = editedPredicted > 0
                && Math.abs(editedTicks - editedPredicted) <= 2;
        boolean ticksChanged = baselineTicks > 0 && editedTicks > 0 && editedTicks < baselineTicks;
        boolean proven = full
                ? reapplyMatched && speedChanged && baselineMatched && editedMatched && ticksChanged
                : reapplyMatched;
        String note = proven
                ? "editing the consumed destroySpeed changed the measured break time"
                : "effect NOT proven; inspect the numbers (a cache/baked copy defeats the write, or the prediction is off)";
        log("RESULT proven=" + proven + " full=" + full
                + " reapplySpeed=" + reapplySpeed + " reapplyTicks=" + reapplyTicks
                + " reapplyPredictedTicks=" + reapplyPredicted
                + " baselineSpeed=" + baselineSpeed + " editedSpeed=" + editedSpeed
                + " baselinePredictedTicks=" + baselinePredicted + " baselineMeasuredTicks=" + baselineTicks
                + " editedPredictedTicks=" + editedPredicted + " editedMeasuredTicks=" + editedTicks
                + " mechanism=" + writeMechanism);
        log("NOTE " + note);

        ProofReport report = new ProofReport();
        report.mode = full ? "reapply+baseline+edit" : (Boolean.getBoolean(REAPPLY) ? "reapply" : "baseline+edit");
        report.proven = proven;
        report.block = blockId;
        report.target = target == null ? "?" : target.toShortString();
        report.mechanism = writeMechanism;
        report.reapplyDestroySpeed = reapplySpeed;
        report.reapplyProgressPerTick = reapplyProgress;
        report.reapplyPredictedTicks = reapplyPredicted;
        report.reapplyMeasuredTicks = reapplyTicks;
        report.baselineDestroySpeed = baselineSpeed;
        report.editedDestroySpeed = editedSpeed;
        report.baselineProgressPerTick = baselineProgress;
        report.editedProgressPerTick = editedProgress;
        report.baselinePredictedTicks = baselinePredicted;
        report.editedPredictedTicks = editedPredicted;
        report.baselineMeasuredTicks = baselineTicks;
        report.editedMeasuredTicks = editedTicks;
        report.patchExported = patchExported;
        report.note = note;

        Path output = mc.gameDirectory.toPath().resolve("toolkit").resolve("proof.json");
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("WROTE " + output.toAbsolutePath());
        } catch (Exception failure) {
            log("REPORT-FAILED " + failure);
        }
        if (Boolean.getBoolean("toolkit.spike.screenshot")) {
            try {
                mc.gui.setScreen(new ToolkitScreen());
                log("GUI opened for screenshot validation");
                waitTicks = 0;
                phase = Phase.SCREENSHOT_WAIT;
                return;
            } catch (Throwable failure) {
                log("GUI-FAILED " + failure);
            }
        }
        log("DONE");
        phase = Phase.DONE;
    }

    private static void fail(String reason) {
        failure = reason;
        log("FAIL reason=" + reason);
        log("DONE");
        phase = Phase.FAILED;
    }

    private static void log(String message) {
        System.out.println("[ToolkitProof] " + message);
    }

    /** Public fields so Gson writes a readable artifact without a schema class. */
    public static final class ProofReport {
        public String mode = "";
        public boolean proven;
        public String block = "";
        public String target = "";
        public String mechanism = "";
        public float reapplyDestroySpeed = -1.0F;
        public float reapplyProgressPerTick = -1.0F;
        public int reapplyPredictedTicks = -1;
        public int reapplyMeasuredTicks = -1;
        public float baselineDestroySpeed = -1.0F;
        public float editedDestroySpeed = -1.0F;
        public float baselineProgressPerTick = -1.0F;
        public float editedProgressPerTick = -1.0F;
        public int baselinePredictedTicks = -1;
        public int editedPredictedTicks = -1;
        public int baselineMeasuredTicks = -1;
        public int editedMeasuredTicks = -1;
        public boolean patchExported;
        public String note = "";
    }
}
