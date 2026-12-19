package dev.toolkit.client.automation;

import com.google.gson.GsonBuilder;
import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.core.automation.BlockCoord;
import dev.toolkit.core.automation.BlockFilter;
import dev.toolkit.core.automation.LiteWalk;
import dev.toolkit.core.automation.MineTask;
import dev.toolkit.core.automation.MoveIntent;
import dev.toolkit.core.automation.TaskQueue;
import dev.toolkit.core.automation.TaskStatus;
import dev.toolkit.core.automation.Vec3;
import dev.toolkit.core.automation.WalkToTask;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.entity.ai.attributes.Attributes;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * In-game measured proof for the automation lane. Enabled only by
 * {@code -Dtoolkit.automation.proof=true}.
 *
 * <p>One launch, one arena, five measurements:
 * <ol>
 *   <li><b>mine</b>: place 6 diamond ore blocks, call {@code mine(id, r, n)}, and
 *       require 6 ore blocks air on the integrated server AND 6 collected drops in
 *       the server player's inventory (26.2's diamond_block loot table drops the
 *       block item itself, not 9 diamonds);</li>
 *   <li><b>walkTo</b>: teleport to a 10-block corridor, call
 *       {@code walkTo(target)}, and require arrival inside 0.8 blocks with the
 *       path length and ticks recorded;</li>
 *   <li><b>kill switch</b>: start a mine, wait for the first break, flip the
 *       shared rules kill switch, and require the queue to stop within a bounded
 *       number of ticks with no further breaks;</li>
 *   <li><b>walk on water</b>: fall into a walled pool with the rule off (baseline
 *       sinks) and on (body held at the surface);</li>
 *   <li><b>physics</b>: measure jump apex with vanilla gravity and with the
 *       panel's -50% gravity on client and integrated server.</li>
 * </ol>
 * Writes {@code <gameDir>/toolkit/automation-proof.json} and a screenshot of the
 * automation tab.
 */
final class AutomationProof {

    private static final String ENABLED = "toolkit.automation.proof";

    private enum Phase {
        WAIT, ARENA_WAIT,
        PATH_SETUP, PATH_LITE_START, PATH_LITE, PATH_LITE_SETTLE,
        PATH_ASTAR_START, PATH_ASTAR, PATH_ASTAR_SAMPLE, PATH_ASTAR_SAMPLE_WAIT,
        PATH_BOX_SETUP, PATH_BOX_START, PATH_BOX, PATH_BOX_SAMPLE, ARENA_RESET,
        MINE_PLACE, MINE, MINE_SETTLE, MINE_SAMPLE,
        WALK_SETUP, WALK, WALK_SETTLE, WALK_SAMPLE,
        JESUS_SETUP, JESUS_BASE_START, JESUS_BASE, JESUS_ON,
        PHYSICS_SETUP, PHYSICS_BASE_JUMP, PHYSICS_APPLIED, PHYSICS_TUNED_JUMP,
        KILL_SETUP, KILL_WAIT, KILL_RUN, KILL_CANCEL, KILL_HOLD, KILL_SAMPLE,
        SCREENSHOT, DONE, FAILED
    }

    private static Phase phase = Phase.WAIT;
    private static int waitTicks;
    private static int attempts;
    private static String failure = "";

    private static int baseX;
    private static int baseY;
    private static int baseZ;
    private static boolean arenaReady;

    private static final List<BlockCoord> mineTargets = new ArrayList<>();
    private static final List<BlockCoord> walkTargetCoord = new ArrayList<>();
    private static final List<BlockCoord> killTargets = new ArrayList<>();

    private static MineTask mineTask;
    private static WalkToTask walkTask;
    private static MineTask killTask;
    private static WalkToTask mazeTask;
    private static WalkToTask boxTask;

    // pathfinding numbers: the lite baseline
    private static final int LITE_TICKS = 100;
    private static double pathStartX;
    private static double pathStartY;
    private static double pathStartZ;
    private static double pathTargetX;
    private static double pathTargetY;
    private static double pathTargetZ;
    private static int liteTicks;
    private static int liteBlockedTicks;
    private static int liteProgressTicks;
    private static double liteStartDistance;
    private static double liteMinDistance;
    private static double liteFinalDistance;
    private static String liteNote = "";

    // pathfinding numbers: the A* run through the same maze
    private static double mazeArrival;
    private static double mazePathLength;
    private static double mazePlannedLength;
    private static int mazeNodes;
    private static int mazePathNodes;
    private static int mazeTicks;
    private static int mazeReplans;
    private static double mazePlanMillis;
    private static double mazeFinalX;
    private static double mazeFinalY;
    private static double mazeFinalZ;
    private static double mazeServerX;
    private static double mazeServerY;
    private static double mazeServerZ;
    private static String mazeMessage = "";

    // pathfinding numbers: the sealed-box failure
    private static double boxTargetX;
    private static double boxTargetY;
    private static double boxTargetZ;
    private static int boxTicks;
    private static int boxNodes;
    private static double boxPlanMillis;
    private static String boxStatus = "";
    private static String boxMessage = "";

    // mine numbers
    private static int mineBroken;
    private static int mineAir;
    private static int mineDropsBefore = -1;
    private static int mineDropsAfter = -1;
    private static int mineTicks;
    private static double mineFinalX;
    private static double mineFinalY;
    private static double mineFinalZ;
    private static double mineServerX;
    private static double mineServerY;
    private static double mineServerZ;
    private static String mineMessage = "";

    // walk numbers
    private static double walkTargetX;
    private static double walkTargetY;
    private static double walkTargetZ;
    private static double walkArrival;
    private static double walkPath;
    private static int walkTicks;
    private static double walkFinalX;
    private static double walkFinalY;
    private static double walkFinalZ;
    private static double walkServerX;
    private static double walkServerY;
    private static double walkServerZ;
    private static String walkMessage = "";

    // kill numbers
    private static int killBrokenAtKill;
    private static int killBrokenAfter;
    private static int killCancelTicks = -1;
    private static int killOreRemaining;
    private static int killDropsAtKill;
    private static long killTick = -1;
    private static String killMessage = "";

    // jesus numbers
    private static double jesusSurfaceY;
    private static double jesusBaselineY;
    private static double jesusOnY;
    private static int jesusApplied;
    private static double jesusPoolX;
    private static double jesusPoolZ;

    // physics numbers
    private static double physicsVanillaGravity = Double.NaN;
    private static double physicsClientGravity = Double.NaN;
    private static double physicsServerGravity = Double.NaN;
    private static double physicsBaselineApex;
    private static double physicsTunedApex;
    private static double jumpStartY;
    private static double jumpMaxY;

    // sampling
    private static volatile boolean sampleDone = true;
    private static volatile int sampleAir;
    private static volatile int sampleDrops;
    private static volatile double sampleX;
    private static volatile double sampleY;
    private static volatile double sampleZ;
    private static volatile double sampleGravity;
    private static volatile int sampleOreRemaining;

    private static int screenshotIndex;
    private static int serverTickSamples;

    private AutomationProof() {}

    static void tick(Minecraft mc, TaskQueue queue, McTaskWorld world) {
        if (!Boolean.getBoolean(ENABLED) || phase == Phase.DONE || phase == Phase.FAILED) {
            return;
        }
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            return;
        }
        if (mc.getSingleplayerServer() == null) {
            if (phase == Phase.WAIT && ++waitTicks > 40) {
                fail("no integrated server; this proof must run in singleplayer");
            }
            return;
        }
        try {
            switch (phase) {
                case WAIT -> {
                    if (++waitTicks >= 60) {
                        setupArena(mc);
                        phase = Phase.ARENA_WAIT;
                        waitTicks = 0;
                    }
                }
                case ARENA_WAIT -> {
                    if (++waitTicks >= 40) {
                        if (!arenaReady) {
                            fail("arena setup did not complete");
                            return;
                        }
                        setupPathMaze(mc);
                        phase = Phase.PATH_SETUP;
                        waitTicks = 0;
                    }
                }
                case PATH_SETUP -> {
                    if (++waitTicks >= 40) {
                        teleport(mc, pathStartX, pathStartY, pathStartZ);
                        phase = Phase.PATH_LITE_START;
                        waitTicks = 0;
                    }
                }
                case PATH_LITE_START -> {
                    if (++waitTicks >= 15) {
                        Vec3 here = world.position();
                        liteStartDistance = here.horizontalDistance(new Vec3(
                                pathTargetX, pathTargetY, pathTargetZ));
                        liteMinDistance = liteStartDistance;
                        liteProgressTicks = 0;
                        liteBlockedTicks = 0;
                        liteTicks = 0;
                        log("PATH-LITE start distance=" + fmt(liteStartDistance)
                                + " target=" + fmt(pathTargetX) + "," + fmt(pathTargetY) + ","
                                + fmt(pathTargetZ));
                        phase = Phase.PATH_LITE;
                        waitTicks = 0;
                    }
                }
                case PATH_LITE -> {
                    Vec3 here = world.position();
                    Vec3 target = new Vec3(pathTargetX, pathTargetY, pathTargetZ);
                    double distance = here.horizontalDistance(target);
                    if (distance < liteMinDistance - 0.05) {
                        liteMinDistance = distance;
                        liteProgressTicks++;
                    }
                    // The exact pre-A* algorithm, driven through the same input layer.
                    MoveIntent intent = LiteWalk.intent(world, target);
                    if (intent.note().contains("wall") || intent.note().contains("blocked")) {
                        liteBlockedTicks++;
                    }
                    liteNote = intent.note();
                    world.applyMove(intent);
                    if (++liteTicks >= LITE_TICKS) {
                        liteFinalDistance = distance;
                        world.stopMove();
                        log("PATH-LITE numbers start=" + fmt(liteStartDistance)
                                + " min=" + fmt(liteMinDistance) + " final=" + fmt(liteFinalDistance)
                                + " ticks=" + liteTicks + " blockedTicks=" + liteBlockedTicks
                                + " progressTicks=" + liteProgressTicks + " lastNote=" + liteNote);
                        teleport(mc, pathStartX, pathStartY, pathStartZ);
                        phase = Phase.PATH_LITE_SETTLE;
                        waitTicks = 0;
                    }
                }
                case PATH_LITE_SETTLE -> {
                    if (++waitTicks >= 20) {
                        mazeTask = new WalkToTask(pathTargetX, pathTargetY, pathTargetZ, 900);
                        queue.submit(mazeTask);
                        log("PATH-ASTAR started " + mazeTask.describe() + " budgets="
                                + mazeTask.pathConfig().nodeBudget() + " nodes/"
                                + mazeTask.pathConfig().timeBudgetMs() + " ms drop="
                                + mazeTask.pathConfig().maxDrop() + " timeout="
                                + mazeTask.timeoutTicks());
                        phase = Phase.PATH_ASTAR;
                        waitTicks = 0;
                    }
                }
                case PATH_ASTAR -> {
                    if (mazeTask.status().terminal()) {
                        phase = Phase.PATH_ASTAR_SAMPLE;
                        waitTicks = 0;
                    } else if (mazeTask.elapsedTicks() > 700) {
                        fail("pathfinding walkTo exceeded 700 ticks: " + mazeTask.progress());
                    }
                }
                case PATH_ASTAR_SAMPLE -> {
                    if (++waitTicks >= 10) {
                        requestWalkSample(mc);
                        phase = Phase.PATH_ASTAR_SAMPLE_WAIT;
                        waitTicks = 0;
                    }
                }
                case PATH_ASTAR_SAMPLE_WAIT -> {
                    if (sampleDone) {
                        collectMazeSample();
                        setupPathBox(mc);
                        phase = Phase.PATH_BOX_SETUP;
                        waitTicks = 0;
                    }
                }
                case PATH_BOX_SETUP -> {
                    if (++waitTicks >= 35) {
                        teleport(mc, boxTargetX, pathStartY, boxTargetZ + 4.0);
                        phase = Phase.PATH_BOX_START;
                        waitTicks = 0;
                    }
                }
                case PATH_BOX_START -> {
                    if (++waitTicks >= 15) {
                        boxTask = new WalkToTask(boxTargetX, boxTargetY, boxTargetZ, 600);
                        queue.submit(boxTask);
                        log("PATH-BOX started " + boxTask.describe() + " (target sealed in stone)");
                        phase = Phase.PATH_BOX;
                        waitTicks = 0;
                    }
                }
                case PATH_BOX -> {
                    if (boxTask.status().terminal()) {
                        collectBoxSample();
                        phase = Phase.PATH_BOX_SAMPLE;
                        waitTicks = 0;
                    } else if (boxTask.elapsedTicks() > 120) {
                        fail("sealed-box walkTo did not fail inside its budget: "
                                + boxTask.progress());
                    }
                }
                case PATH_BOX_SAMPLE -> {
                    if (++waitTicks >= 20) {
                        resetArena(mc);
                        phase = Phase.ARENA_RESET;
                        waitTicks = 0;
                    }
                }
                case ARENA_RESET -> {
                    if (++waitTicks >= 35) {
                        startMine(mc, queue);
                    }
                }
                case MINE_PLACE -> {
                    if (++waitTicks >= 35) {
                        submitMine(mc, queue);
                    }
                }
                case MINE -> {
                    if (mineTask.status().terminal()) {
                        phase = Phase.MINE_SETTLE;
                        waitTicks = 0;
                    } else if (mineTask.elapsedTicks() > 2600) {
                        fail("mine exceeded 2600 ticks without finishing: " + mineTask.progress());
                    }
                }
                case MINE_SETTLE -> {
                    if (++waitTicks >= 15) {
                        requestSample(mc, true);
                        phase = Phase.MINE_SAMPLE;
                        waitTicks = 0;
                    }
                }
                case MINE_SAMPLE -> {
                    if (sampleDone) {
                        collectMineSample();
                        setupWalk(mc);
                        phase = Phase.WALK_SETUP;
                        waitTicks = 0;
                    }
                }
                case WALK_SETUP -> {
                    if (++waitTicks >= 35) {
                        startWalk(mc, queue);
                    }
                }
                case WALK -> {
                    if (walkTask.status().terminal()) {
                        phase = Phase.WALK_SETTLE;
                        waitTicks = 0;
                    } else if (walkTask.elapsedTicks() > 1400) {
                        fail("walkTo exceeded 1400 ticks: " + walkTask.progress());
                    }
                }
                case WALK_SETTLE -> {
                    if (++waitTicks >= 15) {
                        requestWalkSample(mc);
                        phase = Phase.WALK_SAMPLE;
                        waitTicks = 0;
                    }
                }
                case WALK_SAMPLE -> {
                    if (sampleDone) {
                        collectWalkSample();
                        setupJesus(mc);
                        phase = Phase.JESUS_SETUP;
                        waitTicks = 0;
                    }
                }
                case JESUS_SETUP -> {
                    if (++waitTicks >= 40) {
                        teleport(mc, jesusPoolX, baseY + 1.2, jesusPoolZ);
                        phase = Phase.JESUS_BASE_START;
                        waitTicks = 0;
                    }
                }
                case JESUS_BASE_START -> {
                    if (++waitTicks >= 8) {
                        jesusSurfaceY = baseY + 1.0;
                        jumpStartY = mc.player.getY();
                        phase = Phase.JESUS_BASE;
                        waitTicks = 0;
                    }
                }
                case JESUS_BASE -> {
                    if (++waitTicks >= 45) {
                        jesusBaselineY = mc.player.getY();
                        log("JESUS baseline y=" + fmt(jesusBaselineY) + " surface=" + fmt(jesusSurfaceY)
                                + " (rule off; body sinks)");
                        RulesClient.engine(mc).setEnabled("jesus", true);
                        phase = Phase.JESUS_ON;
                        waitTicks = 0;
                    }
                }
                case JESUS_ON -> {
                    if (++waitTicks >= 55) {
                        jesusOnY = mc.player.getY();
                        int appliedNow = JesusWater.appliedTicks() - jesusApplied;
                        jesusApplied = appliedNow;
                        log("JESUS on y=" + fmt(jesusOnY) + " surface=" + fmt(jesusSurfaceY)
                                + " appliedTicks=" + appliedNow + " (rule on)");
                        RulesClient.engine(mc).setEnabled("jesus", false);
                        setupPhysics(mc);
                        phase = Phase.PHYSICS_SETUP;
                        waitTicks = 0;
                    }
                }
                case PHYSICS_SETUP -> {
                    if (++waitTicks >= 40) {
                        if (!mc.player.onGround()) {
                            if (++attempts > 60) {
                                fail("player never landed for the physics jump");
                            }
                            return;
                        }
                        attempts = 0;
                        physicsVanillaGravity = PhysicsTuning.effective(mc, Attributes.GRAVITY);
                        jumpStartY = mc.player.getY();
                        jumpMaxY = jumpStartY;
                        RulesClient.setProofJump(true);
                        phase = Phase.PHYSICS_BASE_JUMP;
                        waitTicks = 0;
                    }
                }
                case PHYSICS_BASE_JUMP -> {
                    trackJump(mc);
                    if (++waitTicks >= 55) {
                        physicsBaselineApex = jumpMaxY - jumpStartY;
                        log("PHYSICS baseline gravity=" + fmt(physicsVanillaGravity)
                                + " apex=" + fmt(physicsBaselineApex));
                        AutomationConfig config = AutomationConfig.get(mc);
                        config.gravityPercent = -50.0;
                        config.save(mc);
                        PhysicsTuning.applyNow(mc);
                        phase = Phase.PHYSICS_APPLIED;
                        waitTicks = 0;
                    }
                }
                case PHYSICS_APPLIED -> {
                    if (++waitTicks >= 20) {
                        physicsClientGravity = PhysicsTuning.effective(mc, Attributes.GRAVITY);
                        requestGravitySample(mc);
                        phase = Phase.PHYSICS_TUNED_JUMP;
                        waitTicks = 0;
                    }
                }
                case PHYSICS_TUNED_JUMP -> {
                    if (sampleDone) {
                        physicsServerGravity = sampleGravity;
                    }
                    if (waitTicks == 0) {
                        if (!mc.player.onGround()) {
                            if (++attempts > 80) {
                                fail("player never landed for the tuned jump");
                                return;
                            }
                            return;
                        }
                        attempts = 0;
                        jumpStartY = mc.player.getY();
                        jumpMaxY = jumpStartY;
                        RulesClient.setProofJump(true);
                    }
                    trackJump(mc);
                    if (++waitTicks >= 80) {
                        physicsTunedApex = jumpMaxY - jumpStartY;
                        log("PHYSICS tuned gravityClient=" + fmt(physicsClientGravity)
                                + " gravityServer=" + fmt(physicsServerGravity)
                                + " apex=" + fmt(physicsTunedApex)
                                + " ratio=" + fmt(physicsBaselineApex <= 0 ? 0
                                        : physicsTunedApex / physicsBaselineApex));
                        PhysicsTuning.reset(mc);
                        setupKill(mc);
                        phase = Phase.KILL_SETUP;
                        waitTicks = 0;
                    }
                }
                case KILL_SETUP -> {
                    if (++waitTicks >= 40) {
                        startKill(mc, queue);
                    }
                }
                case KILL_WAIT -> {
                    if (++waitTicks >= 35) {
                        killTask = new MineTask(BlockFilter.exact("minecraft:diamond_block"), 12, 6, 1200);
                        AutomationClient.submitNow(mc, killTask);
                        phase = Phase.KILL_RUN;
                        waitTicks = 0;
                    }
                }
                case KILL_RUN -> {
                    if (killTask.brokenCount() >= 1) {
                        killBrokenAtKill = killTask.brokenCount();
                        killTick = world.tick();
                        requestKillSample(mc);
                        log("KILL trigger broken=" + killBrokenAtKill + " tick=" + killTick
                                + " targetsRemaining=" + (killTargets.size() - killBrokenAtKill));
                        RulesClient.engine(mc).setKillSwitch(true);
                        phase = Phase.KILL_CANCEL;
                        waitTicks = 0;
                    } else if (killTask.status().terminal()) {
                        fail("kill-switch mine finished before the switch: " + killTask.message());
                    } else if (killTask.elapsedTicks() > 1200) {
                        fail("kill-switch mine never broke a block");
                    }
                }
                case KILL_CANCEL -> {
                    if (queue.active() == null) {
                        killCancelTicks = (int) (world.tick() - killTick);
                        killMessage = killTask.status().label() + ": " + killTask.message();
                        log("KILL cancelled in " + killCancelTicks + " tick(s) status="
                                + killTask.status() + " reason=" + killTask.message());
                        killBrokenAfter = killTask.brokenCount();
                        phase = Phase.KILL_HOLD;
                        waitTicks = 0;
                    } else if (++waitTicks > 10) {
                        fail("kill switch did not stop the task within 10 ticks");
                    }
                }
                case KILL_HOLD -> {
                    if (++waitTicks >= 45) {
                        requestKillSample(mc);
                        phase = Phase.KILL_SAMPLE;
                        waitTicks = 0;
                    }
                }
                case KILL_SAMPLE -> {
                    if (sampleDone) {
                        killOreRemaining = sampleOreRemaining;
                        killBrokenAfter = killTask.brokenCount();
                        log("KILL after 45 ticks broken=" + killBrokenAfter
                                + " (at kill " + killBrokenAtKill + ") oreRemaining="
                                + killOreRemaining + " of " + killTargets.size());
                        RulesClient.engine(mc).setKillSwitch(false);
                        openAutomationScreen(mc);
                        phase = Phase.SCREENSHOT;
                        waitTicks = 0;
                    }
                }
                case SCREENSHOT -> {
                    if (++waitTicks >= 12) {
                        screenshot(mc, "automation-tab");
                        writeReport(mc);
                        mc.gui.setScreen(null);
                        log("DONE proven=" + proven());
                        phase = Phase.DONE;
                    }
                }
                default -> {
                }
            }
        } catch (Throwable crash) {
            fail("proof crashed: " + crash);
            crash.printStackTrace();
        }
    }

    // ---------------------------------------------------------------- arena

    private static void setupArena(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        ServerPlayer player = serverPlayer(mc);
        if (level == null || player == null) {
            fail("no integrated server level/player");
            return;
        }
        baseX = (int) Math.floor(mc.player.getX()) + 64;
        baseY = (int) Math.floor(mc.player.getY()) + 2;
        baseZ = (int) Math.floor(mc.player.getZ()) + 64;
        server(mc, () -> {
            // The demo save teleports the player to (0,94,0), inside vanilla spawn
            // protection. A non-operator survival player would have every break
            // rejected server-side, which is exactly what the first runs measured.
            level.getServer().getPlayerList().op(player.nameAndId());
            player.setGameMode(GameType.SURVIVAL);
            player.getAbilities().flying = false;
            player.getAbilities().instabuild = false;
            player.getAbilities().mayBuild = true;
            player.setHealth(player.getMaxHealth());
            // Peaceful: hostile mobs must not break the measurement by damaging the
            // player (damage is a mandatory task-preemption rail).
            level.getServer().setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true);
            player.getInventory().clearContent();
            player.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE, 1));
            player.getInventory().setSelectedSlot(0);
            log("ARENA operator=" + level.getServer().getPlayerList().isOp(player.nameAndId())
                    + " serverMode=" + player.gameMode());
            // Flat arena: clear the volume, then lay a stone floor.
            resetArenaBlocks(level);
            player.teleportTo(baseX + 0.5, baseY, baseZ + 0.5);
            log("ARENA base=" + baseX + "," + baseY + "," + baseZ
                    + " player=" + fmt(player.getX()) + "," + fmt(player.getY()) + "," + fmt(player.getZ()));
            arenaReady = true;
        });
        mc.player.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE, 1));
        mc.player.getInventory().setSelectedSlot(0);
        mc.player.getAbilities().instabuild = false;
        mc.player.getAbilities().mayBuild = true;
    }

    /** Clears the arena volume and lays the stone floor (shared by the proof stages). */
    private static void resetArenaBlocks(ServerLevel level) {
        for (BlockPos cursor : BlockPos.betweenClosed(baseX - 3, baseY - 1, baseZ - 8,
                baseX + 32, baseY + 5, baseZ + 12)) {
            level.setBlock(cursor, Blocks.AIR.defaultBlockState(), 2);
        }
        for (BlockPos cursor : BlockPos.betweenClosed(baseX - 3, baseY - 1, baseZ - 8,
                baseX + 32, baseY - 1, baseZ + 12)) {
            level.setBlock(cursor, Blocks.STONE.defaultBlockState(), 3);
        }
    }

    /**
     * A wall across the straight line to the target, with a one-block-wide
     * doorway. The old lite algorithm walks straight into the wall (it has no
     * search); A* has to route through the doorway.
     */
    private static void setupPathMaze(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            fail("no integrated server level for the pathfinding maze");
            return;
        }
        pathStartX = baseX + 0.5;
        pathStartY = baseY;
        pathStartZ = baseZ + 0.5;
        pathTargetX = baseX + 12.5;
        pathTargetY = baseY;
        pathTargetZ = baseZ + 0.5;
        int wallX = baseX + 6;
        int gapZ = baseZ + 4;
        server(mc, () -> {
            resetArenaBlocks(level);
            for (int z = -5; z <= 5; z++) {
                for (int y = 0; y <= 3; y++) {
                    boolean doorway = z == 4 && y <= 1;
                    if (!doorway) {
                        level.setBlock(new BlockPos(wallX, baseY + y, baseZ + z),
                                Blocks.STONE.defaultBlockState(), 3);
                    }
                }
            }
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.teleportTo(pathStartX, pathStartY, pathStartZ);
            }
            log("PATH maze wall x=" + wallX + " z=" + (baseZ - 5) + ".." + (baseZ + 5)
                    + " doorway at z=" + gapZ + " (1 wide, 2 high); start="
                    + fmt(pathStartX) + "," + fmt(pathStartY) + "," + fmt(pathStartZ)
                    + " target=" + fmt(pathTargetX) + "," + fmt(pathTargetY) + ","
                    + fmt(pathTargetZ));
        });
    }

    /** A target sealed inside a hollow 1x1x2 stone box with a stone ceiling. */
    private static void setupPathBox(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            fail("no integrated server level for the sealed-box pathfinding test");
            return;
        }
        boxTargetX = baseX + 20.5;
        boxTargetY = baseY;
        boxTargetZ = baseZ + 8.5;
        int centreX = baseX + 20;
        int centreZ = baseZ + 8;
        server(mc, () -> {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dy = 0; dy <= 2; dy++) {
                        boolean shell = Math.abs(dx) == 1 || Math.abs(dz) == 1 || dy == 2;
                        if (shell) {
                            level.setBlock(new BlockPos(centreX + dx, baseY + dy, centreZ + dz),
                                    Blocks.STONE.defaultBlockState(), 3);
                        }
                    }
                }
            }
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.teleportTo(boxTargetX, baseY, boxTargetZ + 4.0);
            }
            log("PATH box target=" + fmt(boxTargetX) + "," + fmt(boxTargetY) + ","
                    + fmt(boxTargetZ) + " sealed in a 1x1x2 stone pocket");
        });
    }

    /** Rebuilds the clean arena for the auto-mine measurement. */
    private static void resetArena(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        server(mc, () -> {
            resetArenaBlocks(level);
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.teleportTo(baseX + 0.5, baseY, baseZ + 0.5);
            }
            log("ARENA reset for the auto-mine measurement");
        });
    }

    private static void setupWalk(Minecraft mc) {
        teleport(mc, baseX + 10.5, baseY, baseZ + 0.5);
        walkTargetX = baseX + 20.5;
        walkTargetY = baseY;
        walkTargetZ = baseZ + 0.5;
        walkTargetCoord.clear();
        walkTargetCoord.add(BlockCoord.of(walkTargetX, walkTargetY, walkTargetZ));
        log("WALK setup from=" + fmt(baseX + 10.5) + "," + fmt(baseY) + ","
                + fmt(baseZ + 0.5) + " target=" + fmt(walkTargetX) + "," + fmt(walkTargetY)
                + "," + fmt(walkTargetZ));
    }

    private static void setupJesus(Minecraft mc) {
        jesusPoolX = baseX + 4.5;
        jesusPoolZ = baseZ + 7.5;
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        server(mc, () -> {
            int x0 = baseX + 1;
            int x1 = baseX + 7;
            int z0 = baseZ + 4;
            int z1 = baseZ + 10;
            for (BlockPos cursor : BlockPos.betweenClosed(x0, baseY - 5, z0, x1, baseY + 4, z1)) {
                level.setBlock(cursor, Blocks.AIR.defaultBlockState(), 2);
            }
            for (BlockPos cursor : BlockPos.betweenClosed(x0, baseY - 5, z0, x1, baseY - 5, z1)) {
                level.setBlock(cursor, Blocks.STONE.defaultBlockState(), 3);
            }
            // Walls at the pool perimeter, then source water 4 deep.
            for (int y = baseY - 4; y <= baseY; y++) {
                for (int x = x0; x <= x1; x++) {
                    level.setBlock(new BlockPos(x, y, z0), Blocks.STONE.defaultBlockState(), 3);
                    level.setBlock(new BlockPos(x, y, z1), Blocks.STONE.defaultBlockState(), 3);
                }
                for (int z = z0; z <= z1; z++) {
                    level.setBlock(new BlockPos(x0, y, z), Blocks.STONE.defaultBlockState(), 3);
                    level.setBlock(new BlockPos(x1, y, z), Blocks.STONE.defaultBlockState(), 3);
                }
            }
            for (BlockPos cursor : BlockPos.betweenClosed(baseX + 2, baseY - 4, baseZ + 5,
                    baseX + 6, baseY, baseZ + 9)) {
                level.setBlock(cursor, Blocks.WATER.defaultBlockState(), 3);
            }
            log("JESUS pool built waterY=" + (baseY - 4) + ".." + baseY
                    + " surface=" + (baseY + 1) + " centre=" + fmt(jesusPoolX) + ","
                    + fmt(jesusPoolZ));
        });
    }

    private static void setupPhysics(Minecraft mc) {
        teleport(mc, baseX + 26.5, baseY, baseZ + 0.5);
    }

    private static void setupKill(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        killTargets.clear();
        server(mc, () -> {
            for (int i = 0; i < 6; i++) {
                BlockCoord target = new BlockCoord(baseX + 3 + i, baseY, baseZ);
                killTargets.add(target);
                level.setBlock(new BlockPos(target.x(), target.y(), target.z()),
                        Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
            }
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.teleportTo(baseX + 0.5, baseY, baseZ + 0.5);
            }
            log("KILL setup 6 ore at " + baseX + ".." + (baseX + 8));
        });
    }

    private static void startMine(Minecraft mc, TaskQueue queue) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        mineTargets.clear();
        server(mc, () -> {
            for (int i = 0; i < 6; i++) {
                BlockCoord target = new BlockCoord(baseX + 3 + i, baseY, baseZ);
                mineTargets.add(target);
                level.setBlock(new BlockPos(target.x(), target.y(), target.z()),
                        Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
            }
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.getInventory().clearContent();
                player.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE, 1));
                player.getInventory().setSelectedSlot(0);
                player.teleportTo(baseX + 0.5, baseY, baseZ + 0.5);
            }
            log("MINE setup 6 diamond blocks placed; player at " + fmt(baseX + 0.5) + ","
                    + fmt(baseY) + "," + fmt(baseZ + 0.5));
        });
        mc.player.getInventory().clearContent();
        mc.player.getInventory().setItem(0, new ItemStack(Items.IRON_PICKAXE, 1));
        mc.player.getInventory().setSelectedSlot(0);
        if (mc.gameMode != null) {
            // The integrated server owns the mode, but the client predicts breaks
            // from its own mode; pin the local mode to survival before measuring.
            mc.gameMode.setLocalMode(GameType.SURVIVAL);
            log("MINE client mode=" + mc.gameMode.getPlayerMode());
        }
        mineTask = new MineTask(BlockFilter.exact("minecraft:diamond_block"), 12, 6, 2400);
        mineDropsBefore = 0;
        log("MINE ore placed; waiting for the blocks to reach the client before starting");        phase = Phase.MINE_PLACE;
        waitTicks = 0;
    }

    private static void submitMine(Minecraft mc, TaskQueue queue) {
        queue.submit(mineTask);
        log("MINE started " + mineTask.describe() + " timeout=" + mineTask.timeoutTicks());
        phase = Phase.MINE;
        waitTicks = 0;
    }

    private static void startWalk(Minecraft mc, TaskQueue queue) {
        walkTask = new WalkToTask(walkTargetX, walkTargetY, walkTargetZ, 900);
        queue.submit(walkTask);
        log("WALK started " + walkTask.describe());
        phase = Phase.WALK;
        waitTicks = 0;
    }

    private static void startKill(Minecraft mc, TaskQueue queue) {
        killTask = null;
        phase = Phase.KILL_WAIT;
        waitTicks = 0;
    }

    private static void teleport(Minecraft mc, double x, double y, double z) {
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.teleportTo(x, y, z);
            }
        });
    }

    // --------------------------------------------------------------- samples

    private static void requestSample(Minecraft mc, boolean mine) {
        sampleDone = false;
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player == null) {
                sampleDone = true;
                return;
            }
            sampleX = player.getX();
            sampleY = player.getY();
            sampleZ = player.getZ();
            sampleDrops = countItem(player, "minecraft:diamond_block");
            if (mine) {
                ServerLevel level = player.level();
                int air = 0;
                for (BlockCoord target : mineTargets) {
                    if (level.getBlockState(new BlockPos(target.x(), target.y(), target.z())).isAir()) {
                        air++;
                    }
                }
                sampleAir = air;
            }
            sampleDone = true;
        });
    }

    private static void requestWalkSample(Minecraft mc) {
        sampleDone = false;
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                sampleX = player.getX();
                sampleY = player.getY();
                sampleZ = player.getZ();
            }
            sampleDone = true;
        });
    }

    private static void requestGravitySample(Minecraft mc) {
        sampleDone = false;
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player != null && player.getAttribute(Attributes.GRAVITY) != null) {
                sampleGravity = player.getAttribute(Attributes.GRAVITY).getValue();
            }
            sampleDone = true;
        });
    }

    private static void requestKillSample(Minecraft mc) {
        sampleDone = false;
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player == null) {
                sampleDone = true;
                return;
            }
            killDropsAtKill = countItem(player, "minecraft:diamond_block");
            ServerLevel level = player.level();
            int remaining = 0;
            for (BlockCoord target : killTargets) {
                if (!level.getBlockState(new BlockPos(target.x(), target.y(), target.z())).isAir()) {
                    remaining++;
                }
            }
            sampleOreRemaining = remaining;
            sampleDone = true;
        });
    }

    private static void collectMineSample() {
        mineBroken = mineTask.brokenCount();
        mineAir = sampleAir;
        mineDropsAfter = sampleDrops;
        mineTicks = mineTask.elapsedTicks();
        dev.toolkit.core.automation.Vec3 mineFinal =
                AutomationClient.world(Minecraft.getInstance()).position();
        mineFinalX = mineFinal.x();
        mineFinalY = mineFinal.y();
        mineFinalZ = mineFinal.z();
        mineServerX = sampleX;
        mineServerY = sampleY;
        mineServerZ = sampleZ;
        mineMessage = mineTask.message();
        log("MINE numbers broken=" + mineBroken + " airOnServer=" + mineAir
                + " dropsAfter=" + mineDropsAfter + " ticks=" + mineTicks
                + " finalClient=" + fmt(mineFinalX) + "," + fmt(mineFinalY) + "," + fmt(mineFinalZ)
                + " finalServer=" + fmt(mineServerX) + "," + fmt(mineServerY) + ","
                + fmt(mineServerZ) + " status=" + mineTask.status() + " msg=" + mineMessage);
    }

    private static void collectMazeSample() {
        Vec3 position = AutomationClient.world(Minecraft.getInstance()).position();
        mazeArrival = position.horizontalDistance(
                new Vec3(pathTargetX, pathTargetY, pathTargetZ));
        mazePathLength = mazeTask.pathLength();
        mazePlannedLength = mazeTask.plannedLength();
        mazeNodes = mazeTask.nodesExpanded();
        mazePathNodes = mazeTask.nodeCount();
        mazeTicks = mazeTask.elapsedTicks();
        mazeReplans = mazeTask.replans();
        mazePlanMillis = mazeTask.planMillis();
        mazeFinalX = position.x();
        mazeFinalY = position.y();
        mazeFinalZ = position.z();
        mazeServerX = sampleX;
        mazeServerY = sampleY;
        mazeServerZ = sampleZ;
        mazeMessage = mazeTask.message();
        log("PATH-ASTAR numbers arrival=" + fmt(mazeArrival) + " pathLength=" + fmt(mazePathLength)
                + " planned=" + fmt(mazePlannedLength) + " planNodes=" + mazePathNodes
                + " nodesExpanded=" + mazeNodes + " replans=" + mazeReplans
                + " ticks=" + mazeTicks + " searchMs=" + fmt(mazePlanMillis)
                + " finalClient=" + fmt(mazeFinalX) + "," + fmt(mazeFinalY) + ","
                + fmt(mazeFinalZ) + " finalServer=" + fmt(mazeServerX) + "," + fmt(mazeServerY)
                + "," + fmt(mazeServerZ) + " status=" + mazeTask.status()
                + " msg=" + mazeMessage);
    }

    private static void collectBoxSample() {
        boxTicks = boxTask.elapsedTicks();
        boxNodes = boxTask.nodesExpanded();
        boxPlanMillis = boxTask.planMillis();
        boxStatus = boxTask.status().label();
        boxMessage = boxTask.message();
        log("PATH-BOX numbers status=" + boxStatus + " ticks=" + boxTicks
                + " nodesExpanded=" + boxNodes + " searchMs=" + fmt(boxPlanMillis)
                + " msg=" + boxMessage);
    }

    private static void collectWalkSample() {
        walkArrival = AutomationClient.world(Minecraft.getInstance()).position()
                .horizontalDistance(walkTask.target());
        walkPath = walkTask.pathLength();
        walkTicks = walkTask.elapsedTicks();
        dev.toolkit.core.automation.Vec3 walkFinal =
                AutomationClient.world(Minecraft.getInstance()).position();
        walkFinalX = walkFinal.x();
        walkFinalY = walkFinal.y();
        walkFinalZ = walkFinal.z();
        walkServerX = sampleX;
        walkServerY = sampleY;
        walkServerZ = sampleZ;
        walkMessage = walkTask.message();
        log("WALK numbers arrivalDistance=" + fmt(walkArrival) + " pathLength=" + fmt(walkPath)
                + " ticks=" + walkTicks + " finalClient=" + fmt(walkFinalX) + ","
                + fmt(walkFinalY) + "," + fmt(walkFinalZ) + " finalServer=" + fmt(walkServerX)
                + "," + fmt(walkServerY) + "," + fmt(walkServerZ) + " status="
                + walkTask.status() + " msg=" + walkMessage);
    }

    // -------------------------------------------------------------- helpers

    private static void trackJump(Minecraft mc) {
        if (waitTicks >= 1) {
            RulesClient.setProofJump(false);
        }
        jumpMaxY = Math.max(jumpMaxY, mc.player.getY());
    }

    private static void openAutomationScreen(Minecraft mc) {
        try {
            dev.toolkit.client.ToolkitScreen screen = new dev.toolkit.client.ToolkitScreen();
            mc.gui.setScreen(screen);
            screen.showForEvidence("automation", false);
            log("SCREENSHOT opened the toolkit editor on its Automation tab");
        } catch (Throwable failure) {
            mc.gui.setScreen(new AutomationScreen());
            log("SCREENSHOT fell back to the standalone automation screen: " + failure);
        }
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("automation-proof");
            Files.createDirectories(directory);
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(directory.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + label + " -> " + message.getString()));
            log("SCREENSHOT requested " + directory.resolve(name).toAbsolutePath());
        } catch (Throwable failure) {
            log("SCREENSHOT-FAILED " + label + ": " + failure);
        }
    }

    private static void writeReport(Minecraft mc) {
        ProofReport report = new ProofReport();
        report.proven = proven();
        report.mineProven = mineProven();
        report.walkProven = walkProven();
        report.killProven = killProven();
        report.jesusProven = jesusProven();
        report.physicsProven = physicsProven();
        report.liteFailedProven = liteFailedProven();
        report.mazeProven = mazeProven();
        report.sealedBoxProven = sealedBoxProven();
        report.pathProven = pathProven();
        report.pathStartX = pathStartX;
        report.pathStartY = pathStartY;
        report.pathStartZ = pathStartZ;
        report.pathTargetX = pathTargetX;
        report.pathTargetY = pathTargetY;
        report.pathTargetZ = pathTargetZ;
        report.liteTicks = liteTicks;
        report.liteStartDistance = liteStartDistance;
        report.liteMinDistance = liteMinDistance;
        report.liteFinalDistance = liteFinalDistance;
        report.liteBlockedTicks = liteBlockedTicks;
        report.liteProgressTicks = liteProgressTicks;
        report.liteLastNote = liteNote;
        report.mazeArrivalDistance = mazeArrival;
        report.mazePathLength = mazePathLength;
        report.mazePlannedLength = mazePlannedLength;
        report.mazePlanNodes = mazePathNodes;
        report.mazeNodesExpanded = mazeNodes;
        report.mazeReplans = mazeReplans;
        report.mazeElapsedTicks = mazeTicks;
        report.mazeSearchMillis = mazePlanMillis;
        report.mazeFinalClientX = mazeFinalX;
        report.mazeFinalClientY = mazeFinalY;
        report.mazeFinalClientZ = mazeFinalZ;
        report.mazeFinalServerX = mazeServerX;
        report.mazeFinalServerY = mazeServerY;
        report.mazeFinalServerZ = mazeServerZ;
        report.mazeStatus = mazeTask == null ? "" : mazeTask.status().label();
        report.mazeMessage = mazeMessage;
        report.boxTargetX = boxTargetX;
        report.boxTargetY = boxTargetY;
        report.boxTargetZ = boxTargetZ;
        report.boxElapsedTicks = boxTicks;
        report.boxNodesExpanded = boxNodes;
        report.boxSearchMillis = boxPlanMillis;
        report.boxStatus = boxStatus;
        report.boxMessage = boxMessage;
        report.note = "Measured in singleplayer (integrated server). The kill switch is the shared rules"
                + " kill switch. Remote-server behaviour is NOT simulated: the LOCK badge states the"
                + " limit. Walk-on-water is client-side, local-player-only; no block or fluid was changed."
                + " The pathfinding lane runs the exact pre-A* LiteWalk as a baseline, then the same"
                + " walkTo API (now A*) through the same maze, then a sealed-box failure. A* never digs.";
        report.mineTargetCount = mineTargets.size();
        report.mineBrokenCount = mineBroken;
        report.mineAirOnServer = mineAir;
        report.mineDropsAfter = mineDropsAfter;
        report.mineElapsedTicks = mineTicks;
        report.mineFinalClientX = mineFinalX;
        report.mineFinalClientY = mineFinalY;
        report.mineFinalClientZ = mineFinalZ;
        report.mineFinalServerX = mineServerX;
        report.mineFinalServerY = mineServerY;
        report.mineFinalServerZ = mineServerZ;
        report.mineMessage = mineMessage;
        report.walkTargetX = walkTargetX;
        report.walkTargetY = walkTargetY;
        report.walkTargetZ = walkTargetZ;
        report.walkArrivalDistance = walkArrival;
        report.walkPathLength = walkPath;
        report.walkElapsedTicks = walkTicks;
        report.walkFinalClientX = walkFinalX;
        report.walkFinalClientY = walkFinalY;
        report.walkFinalClientZ = walkFinalZ;
        report.walkFinalServerX = walkServerX;
        report.walkFinalServerY = walkServerY;
        report.walkFinalServerZ = walkServerZ;
        report.walkMessage = walkMessage;
        report.killBrokenAtKill = killBrokenAtKill;
        report.killBrokenAfter = killBrokenAfter;
        report.killCancelTicks = killCancelTicks;
        report.killOreRemaining = killOreRemaining;
        report.killTargetCount = killTargets.size();
        report.killStatus = killMessage;
        report.jesusSurfaceY = jesusSurfaceY;
        report.jesusBaselineY = jesusBaselineY;
        report.jesusOnY = jesusOnY;
        report.jesusAppliedTicks = jesusApplied;
        report.physicsVanillaGravity = physicsVanillaGravity;
        report.physicsClientGravity = physicsClientGravity;
        report.physicsServerGravity = physicsServerGravity;
        report.physicsBaselineApex = physicsBaselineApex;
        report.physicsTunedApex = physicsTunedApex;
        report.note = "Measured in singleplayer (integrated server). The kill switch is the shared rules"
                + " kill switch. Remote-server behaviour is NOT simulated: the LOCK badge states the"
                + " limit. Walk-on-water is client-side, local-player-only; no block or fluid was changed.";
        Path output = mc.gameDirectory.toPath().resolve("toolkit").resolve("automation-proof.json");
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("WROTE " + output.toAbsolutePath());
        } catch (Exception writeFailure) {
            log("REPORT-FAILED " + writeFailure);
        }
    }

    /**
     * The lite baseline really was defeated by the maze: it never got closer than
     * three blocks and its own steering reported the wall for at least half the
     * measured ticks.
     */
    private static boolean liteFailedProven() {
        return liteMinDistance > 3.0 && liteBlockedTicks >= LITE_TICKS / 2;
    }

    /**
     * A* solved the same maze through the same walkTo API: it arrived inside the
     * 0.8-block tolerance and its walked path is longer than the 12-block straight
     * line (which is blocked), i.e. it really went around. The initial plan had
     * more than a straight-line handful of nodes.
     */
    private static boolean mazeProven() {
        return mazeTask != null && mazeTask.status() == TaskStatus.SUCCEEDED
                && mazeArrival <= 0.8 && mazePathLength > 12.0 && mazePathNodes > 12;
    }

    /** The sealed-box target failed with the named reason inside the budget. */
    private static boolean sealedBoxProven() {
        return boxTask != null && boxTask.status() == TaskStatus.FAILED
                && boxMessage.contains("target unreachable") && boxTicks <= 5 && boxNodes > 0;
    }

    private static boolean pathProven() {
        return liteFailedProven() && mazeProven() && sealedBoxProven();
    }

    private static boolean mineProven() {
        return mineBroken >= 6 && mineAir >= 6 && mineDropsAfter >= 6
                && mineTask != null && mineTask.status() == TaskStatus.SUCCEEDED;
    }

    private static boolean walkProven() {
        return walkArrival <= 0.8 && walkTicks > 0 && walkTask != null
                && walkTask.status() == TaskStatus.SUCCEEDED
                && Math.abs(walkServerY - walkTargetY) <= 1.5;
    }

    private static boolean killProven() {
        return killCancelTicks >= 0 && killCancelTicks <= 2
                && killBrokenAfter == killBrokenAtKill
                && killOreRemaining == killTargets.size() - killBrokenAtKill
                && killTask != null && killTask.status() == TaskStatus.CANCELLED;
    }

    private static boolean jesusProven() {
        return jesusBaselineY < jesusSurfaceY - 0.5
                && Math.abs(jesusOnY - jesusSurfaceY) < 0.3
                && jesusApplied > 0;
    }

    private static boolean physicsProven() {
        return Math.abs(physicsClientGravity - 0.04) < 0.002
                && Math.abs(physicsServerGravity - 0.04) < 0.002
                && physicsBaselineApex > 0.5
                && physicsTunedApex > physicsBaselineApex * 1.4;
    }

    private static boolean proven() {
        return mineProven() && walkProven() && killProven() && jesusProven() && physicsProven()
                && pathProven();
    }

    private static void fail(String reason) {
        failure = reason;
        log("FAIL reason=" + reason);
        log("DONE proven=false");
        phase = Phase.FAILED;
    }

    private static ServerLevel serverLevel(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        return server == null ? null : server.getPlayerList().getPlayers().isEmpty()
                ? null : server.getPlayerList().getPlayers().get(0).level();
    }

    private static ServerPlayer serverPlayer(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        return server == null || server.getPlayerList().getPlayers().isEmpty()
                ? null : server.getPlayerList().getPlayers().get(0);
    }

    private static void server(Minecraft mc, Runnable action) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            action.run();
        } else {
            server.execute(action);
        }
    }

    private static int countItem(ServerPlayer player, String itemId) {
        int count = 0;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            String id = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(stack.getItem()));
            if (id.equals(itemId)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    private static void log(String message) {
        System.out.println("[ToolkitAutomationProof] " + message);
    }

    /** Public fields so Gson writes a readable artifact. */
    public static final class ProofReport {
        public boolean proven;
        public boolean mineProven;
        public boolean walkProven;
        public boolean killProven;
        public boolean jesusProven;
        public boolean physicsProven;
        public boolean liteFailedProven;
        public boolean mazeProven;
        public boolean sealedBoxProven;
        public boolean pathProven;
        public double pathStartX;
        public double pathStartY;
        public double pathStartZ;
        public double pathTargetX;
        public double pathTargetY;
        public double pathTargetZ;
        public int liteTicks;
        public double liteStartDistance;
        public double liteMinDistance;
        public double liteFinalDistance;
        public int liteBlockedTicks;
        public int liteProgressTicks;
        public String liteLastNote = "";
        public double mazeArrivalDistance;
        public double mazePathLength;
        public double mazePlannedLength;
        public int mazePlanNodes;
        public int mazeNodesExpanded;
        public int mazeReplans;
        public int mazeElapsedTicks;
        public double mazeSearchMillis;
        public double mazeFinalClientX;
        public double mazeFinalClientY;
        public double mazeFinalClientZ;
        public double mazeFinalServerX;
        public double mazeFinalServerY;
        public double mazeFinalServerZ;
        public String mazeStatus = "";
        public String mazeMessage = "";
        public double boxTargetX;
        public double boxTargetY;
        public double boxTargetZ;
        public int boxElapsedTicks;
        public int boxNodesExpanded;
        public double boxSearchMillis;
        public String boxStatus = "";
        public String boxMessage = "";
        public int mineTargetCount;
        public int mineBrokenCount;
        public int mineAirOnServer;
        public int mineDropsAfter;
        public int mineElapsedTicks;
        public double mineFinalClientX;
        public double mineFinalClientY;
        public double mineFinalClientZ;
        public double mineFinalServerX;
        public double mineFinalServerY;
        public double mineFinalServerZ;
        public String mineMessage = "";
        public double walkTargetX;
        public double walkTargetY;
        public double walkTargetZ;
        public double walkArrivalDistance;
        public double walkPathLength;
        public int walkElapsedTicks;
        public double walkFinalClientX;
        public double walkFinalClientY;
        public double walkFinalClientZ;
        public double walkFinalServerX;
        public double walkFinalServerY;
        public double walkFinalServerZ;
        public String walkMessage = "";
        public int killBrokenAtKill;
        public int killBrokenAfter;
        public int killCancelTicks;
        public int killOreRemaining;
        public int killTargetCount;
        public String killStatus = "";
        public double jesusSurfaceY;
        public double jesusBaselineY;
        public double jesusOnY;
        public int jesusAppliedTicks;
        public double physicsVanillaGravity;
        public double physicsClientGravity;
        public double physicsServerGravity;
        public double physicsBaselineApex;
        public double physicsTunedApex;
        public String note = "";
    }
}
