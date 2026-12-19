package dev.toolkit.client.rules;

import com.google.gson.GsonBuilder;
import dev.toolkit.core.rules.Rule;
import dev.toolkit.core.rules.RuleEngine;
import dev.toolkit.core.rules.RuleFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * In-game measured proof for the rules layer. Enabled only by
 * {@code -Dtoolkit.rules.proof=true}.
 *
 * <p>One launch, several rules, each with an observable measurement:
 * <ul>
 *   <li><b>flight</b>: enable the rule, drive the real jump input, and require the
 *       body's Y to increase over N ticks while {@code abilities.flying} is true
 *       on the client and the integrated-server player;</li>
 *   <li><b>high-jump</b>: A/B apex height from the same one-tick jump input;</li>
 *   <li><b>long-reach</b>: a block placement 7 blocks away fails with the rule
 *       off and succeeds with it on (the server's own reach check);</li>
 *   <li><b>instant-break</b>: ticks until a nearby block is air, A/B;</li>
 *   <li><b>freecam</b>: camera position diverges from the body eye position and
 *       returns when disabled, plus screenshots;</li>
 *   <li><b>x-ray</b>: screenshots with the rule off and on.</li>
 * </ul>
 * A final persistence reload and the kill switch are exercised in the same
 * launch. The report is written to {@code <gameDir>/toolkit/rules-proof.json}.
 */
public final class RulesProof {

    private static final String ENABLED = "toolkit.rules.proof";
    private static final String RESTART = "toolkit.rules.restartProof";

    private enum Phase {
        WAIT,
        FLIGHT_RISE,
        FLIGHT_CHECK,
        JUMP_GROUND,
        JUMP_BASELINE,
        JUMP_BASELINE_DONE,
        JUMP_RULE_ON,
        JUMP_RULE,
        JUMP_RULE_DONE,
        REACH_SETUP,
        REACH_BASELINE,
        REACH_BASELINE_CHECK,
        REACH_RULE_ON,
        REACH_RULE,
        REACH_RULE_CHECK,
        BREAK_SETUP,
        BREAK_BASELINE_START,
        BREAK_BASELINE,
        BREAK_RULE_ON,
        BREAK_RULE_START,
        BREAK_RULE,
        FREECAM_ON,
        FREECAM_OFF,
        XRAY_ON,
        XRAY_OFF,
        PERSIST,
        KILL,
        RESTART_PREP,
        DONE,
        FAILED
    }

    private static Phase phase = Phase.WAIT;
    private static int waitTicks;
    private static int attempts;
    private static RuleEngine engine;

    private static String failure = "";

    // flight
    private static double flightStartY;
    private static double flightEndY;
    private static boolean flightClientFlying;
    private static boolean flightClientOnGround;
    private static volatile Double serverFlightStartY;
    private static volatile Double serverFlightEndY;
    private static volatile Boolean serverFlightFlying;

    // jump
    private static double jumpStartY;
    private static double jumpMaxY;
    private static double jumpBaselineApex;
    private static double jumpRuleApex;

    // reach
    private static BlockPos reachSupport;
    private static BlockPos reachTarget;
    private static boolean reachBaselinePlaced;
    private static boolean reachRulePlaced;
    private static double reachRangeBaseline;
    private static double reachRangeRule;

    // break
    private static BlockPos breakTarget;
    private static int breakBaselineTicks = -1;
    private static int breakRuleTicks = -1;
    private static int breakStartTick;
    private static boolean breaking;

    // freecam / xray
    private static double freecamDistanceOn;
    private static double freecamDistanceOff;
    private static boolean xrayFlagOn;
    private static boolean xrayFlagOff;

    // persistence / kill switch
    private static boolean reloadRestored;
    private static boolean killCleared;
    private static boolean killRestored;
    private static double killMovementBefore;
    private static double killMovementDuring;

    private static int screenshotIndex;

    // cross-JVM restart verification
    private static int restartTicks;
    private static int restartStep;
    private static boolean restartPass;

    private RulesProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
    }

    public static boolean restartEnabled() {
        return Boolean.getBoolean(RESTART);
    }

    public static void tick(Minecraft mc, RuleEngine rules) {
        boolean full = enabled();
        boolean restart = restartEnabled();
        if ((!full && !restart) || (full && (phase == Phase.DONE || phase == Phase.FAILED))) {
            return;
        }
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            return;
        }
        if (mc.getSingleplayerServer() == null) {
            if (full) {
                fail("no integrated server; the rules proof must run in singleplayer");
            }
            return;
        }
        engine = rules;
        if (restart && !full) {
            tickRestart(mc, rules);
            return;
        }

        switch (phase) {
            case WAIT -> {
                if (++waitTicks >= 40) {
                    startFlight(mc);
                }
            }
            case FLIGHT_RISE -> {
                if (++waitTicks >= 40) {
                    finishFlightClient(mc);
                    sampleServerFlight(mc);
                    phase = Phase.FLIGHT_CHECK;
                    waitTicks = 0;
                }
            }
            case FLIGHT_CHECK -> {
                if (++waitTicks >= 4) {
                    finishFlight(mc);
                }
            }
            case JUMP_GROUND -> {
                if (mc.player.onGround() || ++attempts > 80) {
                    attempts = 0;
                    startJumpBaseline(mc);
                }
            }
            case JUMP_BASELINE -> {
                trackJump(mc);
                if (++waitTicks >= 28) {
                    jumpBaselineApex = jumpMaxY - jumpStartY;
                    RulesClient.setProofJump(false);
                    phase = Phase.JUMP_BASELINE_DONE;
                    waitTicks = 0;
                }
            }
            case JUMP_BASELINE_DONE -> {
                if (++waitTicks >= 5) {
                    if (!mc.player.onGround() && attempts++ < 80) {
                        waitTicks = 4;
                        return;
                    }
                    attempts = 0;
                    engine.setEnabled("high-jump", true);
                    phase = Phase.JUMP_RULE_ON;
                    waitTicks = 0;
                }
            }
            case JUMP_RULE_ON -> {
                if (++waitTicks >= 8) {
                    startJumpRule(mc);
                }
            }
            case JUMP_RULE -> {
                trackJump(mc);
                if (++waitTicks >= 28) {
                    jumpRuleApex = jumpMaxY - jumpStartY;
                    RulesClient.setProofJump(false);
                    engine.setEnabled("high-jump", false);
                    log("JUMP baselineApex=" + fmt(jumpBaselineApex) + " ruleApex=" + fmt(jumpRuleApex)
                            + " ratio=" + fmt(jumpBaselineApex <= 0 ? 0 : jumpRuleApex / jumpBaselineApex));
                    phase = Phase.REACH_SETUP;
                    waitTicks = 0;
                }
            }
            case REACH_SETUP -> {
                if (waitTicks == 0) {
                    prepareReach(mc);
                }
                if (++waitTicks >= 6) {
                    reachBaselineAttempt(mc);
                }
            }
            case REACH_BASELINE -> {
                if (++waitTicks >= 6) {
                    reachBaselinePlaced = isTargetPlaced(mc, Blocks.DIRT);
                    log("REACH baseline placed=" + reachBaselinePlaced
                            + " blockRange=" + fmt(mc.player.blockInteractionRange())
                            + " targetState=" + stateName(mc, reachTarget));
                    enableReach(mc, true);
                    phase = Phase.REACH_RULE_ON;
                    waitTicks = 0;
                }
            }
            case REACH_RULE_ON -> {
                if (++waitTicks >= 8) {
                    prepareReachTargetOnly(mc);
                    phase = Phase.REACH_RULE;
                    waitTicks = 0;
                }
            }
            case REACH_RULE -> {
                if (waitTicks == 0) {
                    reachRangeRule = mc.player.blockInteractionRange();
                    reachRuleAttempt(mc);
                }
                if (++waitTicks >= 6) {
                    reachRulePlaced = isTargetPlaced(mc, Blocks.DIRT);
                    log("REACH rule placed=" + reachRulePlaced
                            + " blockRange=" + fmt(mc.player.blockInteractionRange())
                            + " targetState=" + stateName(mc, reachTarget));
                    engine.setEnabled("long-reach", false);
                    cleanReach(mc);
                    phase = Phase.BREAK_SETUP;
                    waitTicks = 0;
                }
            }
            case BREAK_SETUP -> {
                if (waitTicks == 0) {
                    prepareBreak(mc);
                }
                if (++waitTicks >= 6) {
                    breakStartTick = mc.player.tickCount;
                    breaking = mc.gameMode.startDestroyBlock(breakTarget, Direction.UP);
                    phase = Phase.BREAK_BASELINE_START;
                    waitTicks = 0;
                }
            }
            case BREAK_BASELINE_START -> {
                if (++waitTicks >= 1) {
                    phase = Phase.BREAK_BASELINE;
                    waitTicks = 0;
                }
            }
            case BREAK_BASELINE -> {
                if (tickBreak(mc)) {
                    breakBaselineTicks = mc.player.tickCount - breakStartTick;
                    log("BREAK baseline ticks=" + breakBaselineTicks
                            + " state=" + stateName(mc, breakTarget));
                    mc.gameMode.stopDestroyBlock();
                    engine.setEnabled("instant-break", true);
                    phase = Phase.BREAK_RULE_ON;
                    waitTicks = 0;
                } else if (++waitTicks > 140) {
                    fail("baseline break never completed (block=" + stateName(mc, breakTarget) + ")");
                }
            }
            case BREAK_RULE_ON -> {
                if (++waitTicks >= 10) {
                    prepareBreak(mc);
                    phase = Phase.BREAK_RULE_START;
                    waitTicks = 0;
                }
            }
            case BREAK_RULE_START -> {
                if (waitTicks == 0) {
                    breakStartTick = mc.player.tickCount;
                    breaking = mc.gameMode.startDestroyBlock(breakTarget, Direction.UP);
                }
                if (++waitTicks >= 1) {
                    phase = Phase.BREAK_RULE;
                    waitTicks = 0;
                }
            }
            case BREAK_RULE -> {
                if (tickBreak(mc)) {
                    breakRuleTicks = mc.player.tickCount - breakStartTick;
                    log("BREAK rule ticks=" + breakRuleTicks
                            + " state=" + stateName(mc, breakTarget));
                    mc.gameMode.stopDestroyBlock();
                    engine.setEnabled("instant-break", false);
                    cleanBreak(mc);
                    phase = Phase.FREECAM_ON;
                    waitTicks = 0;
                } else if (++waitTicks > 140) {
                    fail("instant-break rule break never completed (block="
                            + stateName(mc, breakTarget) + ")");
                }
            }
            case FREECAM_ON -> {
                if (waitTicks == 0) {
                    engine.setEnabled("freecam", true);
                }
                if (++waitTicks >= 6) {
                    freecamDistanceOn = freecamDistance(mc);
                    screenshot(mc, "freecam-on");
                    log("FREECAM on cameraDistance=" + fmt(freecamDistanceOn)
                            + " flag=" + RuleFlags.freecam());
                    engine.setEnabled("freecam", false);
                    phase = Phase.FREECAM_OFF;
                    waitTicks = 0;
                }
            }
            case FREECAM_OFF -> {
                if (++waitTicks >= 6) {
                    freecamDistanceOff = freecamDistance(mc);
                    log("FREECAM off cameraDistance=" + fmt(freecamDistanceOff)
                            + " flag=" + RuleFlags.freecam());
                    screenshot(mc, "freecam-off");
                    engine.setEnabled("x-ray", true);
                    phase = Phase.XRAY_ON;
                    waitTicks = 0;
                }
            }
            case XRAY_ON -> {
                if (++waitTicks >= 60) {
                    xrayFlagOn = RuleFlags.xray();
                    screenshot(mc, "xray-on");
                    log("XRAY on flag=" + xrayFlagOn);
                    engine.setEnabled("x-ray", false);
                    phase = Phase.XRAY_OFF;
                    waitTicks = 0;
                }
            }
            case XRAY_OFF -> {
                if (++waitTicks >= 60) {
                    xrayFlagOff = RuleFlags.xray();
                    screenshot(mc, "xray-off");
                    log("XRAY off flag=" + xrayFlagOff);
                    phase = Phase.PERSIST;
                    waitTicks = 0;
                }
            }
            case PERSIST -> {
                if (++waitTicks >= 5) {
                    runPersistence(mc);
                    phase = Phase.KILL;
                    waitTicks = 0;
                }
            }
            case KILL -> {
                if (++waitTicks >= 5) {
                    runKillSwitch(mc);
                    phase = Phase.RESTART_PREP;
                    waitTicks = 0;
                }
            }
            case RESTART_PREP -> {
                if (++waitTicks >= 3) {
                    prepareRestart(mc);
                    finish(mc);
                }
            }
            default -> {
            }
        }
    }

    // ------------------------------------------------------------------ flight

    private static void startFlight(Minecraft mc) {
        log("FLIGHT start y=" + fmt(mc.player.getY()) + " onGround=" + mc.player.onGround());
        flightStartY = mc.player.getY();
        sampleServerFlight(mc);
        engine.setEnabled("flight", true);
        RulesClient.setProofJump(true);
        phase = Phase.FLIGHT_RISE;
        waitTicks = 0;
    }

    private static void finishFlightClient(Minecraft mc) {
        RulesClient.setProofJump(false);
        flightEndY = mc.player.getY();
        flightClientFlying = mc.player.getAbilities().flying;
        flightClientOnGround = mc.player.onGround();
        log("FLIGHT client startY=" + fmt(flightStartY) + " endY=" + fmt(flightEndY)
                + " rise=" + fmt(flightEndY - flightStartY)
                + " flying=" + flightClientFlying + " onGround=" + flightClientOnGround);
    }

    private static void sampleServerFlight(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            List<ServerPlayer> players = server.getPlayerList().getPlayers();
            if (players.isEmpty()) {
                return;
            }
            ServerPlayer player = players.get(0);
            if (serverFlightStartY == null) {
                serverFlightStartY = player.getY();
            } else {
                serverFlightEndY = player.getY();
            }
            serverFlightFlying = player.getAbilities().flying;
            log("FLIGHT server sample y=" + fmt(player.getY())
                    + " flying=" + player.getAbilities().flying
                    + " mayfly=" + player.getAbilities().mayfly);
        });
    }

    private static void finishFlight(Minecraft mc) {
        engine.setEnabled("flight", false);
        boolean rose = flightEndY - flightStartY > 1.5 && flightClientFlying;
        boolean serverRose = serverFlightStartY != null && serverFlightEndY != null
                && serverFlightEndY - serverFlightStartY > 1.5;
        log("FLIGHT_RESULT clientRose=" + rose + " serverRose=" + serverRose
                + " clientStart=" + fmt(flightStartY) + " clientEnd=" + fmt(flightEndY)
                + " serverStart=" + fmt(serverFlightStartY) + " serverEnd=" + fmt(serverFlightEndY)
                + " serverFlying=" + serverFlightFlying);
        if (!rose) {
            fail("flight did not raise the client body: rise="
                    + fmt(flightEndY - flightStartY) + " flying=" + flightClientFlying);
            return;
        }
        phase = Phase.JUMP_GROUND;
        waitTicks = 0;
        attempts = 0;
    }

    // -------------------------------------------------------------------- jump

    private static void startJumpBaseline(Minecraft mc) {
        jumpStartY = mc.player.getY();
        jumpMaxY = jumpStartY;
        RulesClient.setProofJump(true);
        phase = Phase.JUMP_BASELINE;
        waitTicks = 0;
    }

    private static void startJumpRule(Minecraft mc) {
        jumpStartY = mc.player.getY();
        jumpMaxY = jumpStartY;
        RulesClient.setProofJump(true);
        phase = Phase.JUMP_RULE;
        waitTicks = 0;
    }

    private static void trackJump(Minecraft mc) {
        if (waitTicks >= 1) {
            // The jump key is a one-tick impulse; holding it would re-jump on landing.
            RulesClient.setProofJump(false);
        }
        jumpMaxY = Math.max(jumpMaxY, mc.player.getY());
    }

    // ------------------------------------------------------------------- reach

    private static void prepareReach(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            fail("no server level for the reach setup");
            return;
        }
        ServerPlayer serverPlayer = serverPlayer(mc);
        reachSupport = serverPlayer.blockPosition().relative(Direction.EAST, 7);
        reachTarget = reachSupport.above();
        level.setBlock(reachSupport, Blocks.STONE.defaultBlockState(), 3);
        level.setBlock(reachTarget, Blocks.AIR.defaultBlockState(), 3);
        serverPlayer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIRT, 16));
        mc.player.getInventory().setItem(0, new ItemStack(Items.DIRT, 16));
        mc.player.getInventory().setSelectedSlot(0);
        reachRangeBaseline = mc.player.blockInteractionRange();
        log("REACH setup support=" + reachSupport.toShortString()
                + " target=" + reachTarget.toShortString()
                + " clientRange=" + fmt(reachRangeBaseline)
                + " supportDistance=" + fmt(mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(reachSupport))));
    }

    private static void reachBaselineAttempt(Minecraft mc) {
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(reachSupport), Direction.UP,
                reachSupport, false);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        phase = Phase.REACH_BASELINE;
        waitTicks = 0;
    }

    private static void prepareReachTargetOnly(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        level.setBlock(reachTarget, Blocks.AIR.defaultBlockState(), 3);
        ServerPlayer serverPlayer = serverPlayer(mc);
        serverPlayer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIRT, 16));
        mc.player.getInventory().setItem(0, new ItemStack(Items.DIRT, 16));
        mc.player.getInventory().setSelectedSlot(0);
        log("REACH enabled serverBlockRange=" + fmt(serverPlayer.blockInteractionRange())
                + " clientBlockRange=" + fmt(mc.player.blockInteractionRange()));
    }

    private static void reachRuleAttempt(Minecraft mc) {
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(reachSupport), Direction.UP,
                reachSupport, false);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
    }

    private static void enableReach(Minecraft mc, boolean enabled) {
        engine.setEnabled("long-reach", enabled);
    }

    private static void cleanReach(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level != null && reachTarget != null) {
            level.setBlock(reachTarget, Blocks.AIR.defaultBlockState(), 3);
        }
    }

    private static boolean isTargetPlaced(Minecraft mc, net.minecraft.world.level.block.Block block) {
        return reachTarget != null && mc.level != null
                && mc.level.getBlockState(reachTarget).is(block);
    }

    // ------------------------------------------------------------------- break

    private static void prepareBreak(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        ServerPlayer serverPlayer = serverPlayer(mc);
        if (level == null || serverPlayer == null) {
            fail("no server level/player for the break setup");
            return;
        }
        breakTarget = serverPlayer.blockPosition().relative(Direction.EAST, 3);
        level.setBlock(breakTarget, Blocks.DIRT.defaultBlockState(), 3);
        log("BREAK setup target=" + breakTarget.toShortString()
                + " state=" + stateName(mc, breakTarget));
    }

    private static boolean tickBreak(Minecraft mc) {
        if (mc.level.getBlockState(breakTarget).isAir()) {
            return true;
        }
        breaking = mc.gameMode.continueDestroyBlock(breakTarget, Direction.UP);
        return mc.level.getBlockState(breakTarget).isAir();
    }

    private static void cleanBreak(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level != null && breakTarget != null) {
            level.setBlock(breakTarget, Blocks.AIR.defaultBlockState(), 3);
        }
    }

    // -------------------------------------------------------- freecam / x-ray

    private static double freecamDistance(Minecraft mc) {
        Vec3 camera = mc.gameRenderer.mainCamera().position();
        Vec3 eye = mc.player.getEyePosition(1.0F);
        return camera.distanceTo(eye);
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("rules-proof");
            Files.createDirectories(directory);
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(directory.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + label + " -> " + message.getString()));
            log("SCREENSHOT requested " + directory.resolve(name).toAbsolutePath());
        } catch (Throwable failure) {
            log("SCREENSHOT-FAILED " + label + ": " + failure);
        }
    }

    // ----------------------------------------------------- persistence / switch

    private static void runPersistence(Minecraft mc) {
        RuleEngine rules = engine;
        // Leave a set enabled, then re-read the file through load(); this is the
        // same path a restart uses, without a second JVM.
        rules.setEnabled("long-reach", true);
        rules.setEnabled("x-ray", true);
        boolean beforeReach = rules.enabled("long-reach");
        boolean beforeXray = rules.enabled("x-ray");
        boolean flagBefore = RuleFlags.xray();
        rules.load();
        reloadRestored = rules.enabled("long-reach") == beforeReach
                && rules.enabled("x-ray") == beforeXray
                && RuleFlags.xray() == flagBefore;
        log("PERSIST before reach=" + beforeReach + " xray=" + beforeXray + " flag=" + flagBefore
                + " after reload reach=" + rules.enabled("long-reach")
                + " xray=" + rules.enabled("x-ray") + " flag=" + RuleFlags.xray()
                + " restored=" + reloadRestored);
        rules.setEnabled("long-reach", false);
        rules.setEnabled("x-ray", false);
    }

    private static void runKillSwitch(Minecraft mc) {
        RuleEngine rules = engine;
        rules.setEnabled("fast-movement", true);
        rules.setEnabled("long-reach", true);
        killMovementBefore = mc.player.getAttributeValue(Attributes.MOVEMENT_SPEED);
        rules.setKillSwitch(true);
        killMovementDuring = mc.player.getAttributeValue(Attributes.MOVEMENT_SPEED);
        killCleared = Math.abs(killMovementDuring - mc.player.getAttributeBaseValue(Attributes.MOVEMENT_SPEED)) < 1.0E-6
                && rules.activeCount() == 0;
        log("KILL on movementBefore=" + fmt(killMovementBefore)
                + " movementDuring=" + fmt(killMovementDuring)
                + " base=" + fmt(mc.player.getAttributeBaseValue(Attributes.MOVEMENT_SPEED))
                + " active=" + rules.activeCount() + " cleared=" + killCleared);
        rules.setKillSwitch(false);
        double restored = mc.player.getAttributeValue(Attributes.MOVEMENT_SPEED);
        killRestored = Math.abs(restored - killMovementBefore) < 1.0E-6 && rules.activeCount() == 2;
        log("KILL off movementRestored=" + fmt(restored) + " active=" + rules.activeCount()
                + " restored=" + killRestored);
        // Leave the kill switch on so no cheat survives this proof run.
        rules.setKillSwitch(true);
    }

    // ---------------------------------------------------------------- restart

    /**
     * Leaves a deterministic, non-empty rule set in {@code rules.json} so the
     * NEXT JVM can prove the toggles really survived the process (not just an
     * in-JVM {@code load()}). The kill switch is left off on purpose: this run's
     * game directory is disposable evidence, and a killed config would make the
     * restart check vacuous.
     */
    private static void prepareRestart(Minecraft mc) {
        RuleEngine rules = engine;
        rules.setKillSwitch(false);
        rules.setEnabled("fast-movement", false);
        rules.setEnabled("long-reach", true);
        rules.setEnabled("x-ray", true);
        rules.save();
        log("RESTART_PREP enabled=" + rules.enabledIds() + " killSwitch=" + rules.killSwitch()
                + " xrayFlag=" + RuleFlags.xray());
    }

    /**
     * Fresh-JVM half of the toggle-persistence guard rail. Reads only what the
     * engine itself loaded at startup and re-applied at world join, then writes
     * the numbers plus a screenshot of the rules screen (badge legend + WARN row
     * selected) for the evidence directory.
     */
    private static void tickRestart(Minecraft mc, RuleEngine rules) {
        if (++restartTicks < 60) {
            return;
        }
        switch (restartStep) {
            case 0 -> {
                List<String> enabled = rules.enabledIds();
                boolean kill = rules.killSwitch();
                boolean xray = RuleFlags.xray();
                boolean freecam = RuleFlags.freecam();
                double clientReach = mc.player.blockInteractionRange();
                ServerPlayer server = serverPlayer(mc);
                double serverReach = server == null ? -1.0 : server.blockInteractionRange();
                int active = rules.activeCount();
                restartPass = enabled.contains("long-reach") && enabled.contains("x-ray")
                        && !kill && xray && !freecam && active == 2
                        && clientReach > 7.9 && serverReach > 7.9;
                log("RESTART loaded enabled=" + enabled + " killSwitch=" + kill
                        + " xrayFlag=" + xray + " freecamFlag=" + freecam
                        + " clientReach=" + fmt(clientReach) + " serverReach=" + fmt(serverReach)
                        + " active=" + active + " pass=" + restartPass);
                for (Rule rule : rules.rules()) {
                    log("BADGE " + rule.id() + " badge=" + rule.badge().label()
                            + " compact=" + rule.badge().compact()
                            + " reach=" + rule.reach().label());
                }
                RulesScreen screen = new RulesScreen(rules);
                mc.gui.setScreen(screen);
                screen.selectForEvidence("long-reach");
                restartStep = 1;
                restartTicks = 0;
            }
            case 1 -> {
                if (restartTicks >= 10) {
                    screenshot(mc, "rules-screen");
                    writeRestartReport(mc, rules);
                    restartStep = 2;
                    log("RESTART DONE pass=" + restartPass);
                }
            }
            default -> {
            }
        }
    }

    private static void writeRestartReport(Minecraft mc, RuleEngine rules) {
        RestartReport report = new RestartReport();
        report.restartPass = restartPass;
        report.enabled = rules.enabledIds();
        report.killSwitch = rules.killSwitch();
        report.xrayFlag = RuleFlags.xray();
        report.freecamFlag = RuleFlags.freecam();
        report.activeCount = rules.activeCount();
        report.clientBlockRange = mc.player == null ? -1 : mc.player.blockInteractionRange();
        ServerPlayer server = serverPlayer(mc);
        report.serverBlockRange = server == null ? -1 : server.blockInteractionRange();
        report.note = "Fresh JVM on the same game directory. The engine loaded the toggles written by"
                + " the previous process and re-applied their effects at world join.";
        Path output = mc.gameDirectory.toPath().resolve("toolkit").resolve("rules-restart.json");
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("WROTE " + output.toAbsolutePath());
        } catch (Exception writeFailure) {
            log("REPORT-FAILED " + writeFailure);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static ServerLevel serverLevel(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return null;
        }
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? null : players.get(0).level();
    }

    private static ServerPlayer serverPlayer(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return null;
        }
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? null : players.get(0);
    }

    private static String stateName(Minecraft mc, BlockPos pos) {
        if (pos == null || mc.level == null) {
            return "?";
        }
        BlockState state = mc.level.getBlockState(pos);
        return String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    private static void finish(Minecraft mc) {
        boolean flightProven = flightEndY - flightStartY > 1.5 && flightClientFlying
                && serverFlightEndY != null && serverFlightStartY != null
                && serverFlightEndY - serverFlightStartY > 1.5;
        boolean jumpProven = jumpRuleApex > jumpBaselineApex * 1.4;
        boolean reachProven = !reachBaselinePlaced && reachRulePlaced
                && reachRangeRule > reachRangeBaseline;
        boolean breakProven = breakBaselineTicks > 0 && breakRuleTicks > 0
                && breakRuleTicks < breakBaselineTicks / 2;
        boolean freecamProven = freecamDistanceOn > 3.0 && freecamDistanceOff < 0.5;
        boolean xrayProven = xrayFlagOn && !xrayFlagOff;
        boolean persistenceProven = reloadRestored;
        boolean killProven = killCleared && killRestored;
        boolean proven = flightProven && jumpProven && reachProven && breakProven
                && freecamProven && xrayProven && persistenceProven && killProven;

        log("RESULT proven=" + proven
                + " flight=" + flightProven
                + " jump=" + jumpProven
                + " reach=" + reachProven
                + " break=" + breakProven
                + " freecam=" + freecamProven
                + " xray=" + xrayProven
                + " persistence=" + persistenceProven
                + " killSwitch=" + killProven);
        log("NUMBERS flightRise=" + fmt(flightEndY - flightStartY)
                + " jumpBase=" + fmt(jumpBaselineApex) + " jumpRule=" + fmt(jumpRuleApex)
                + " reachBaselinePlaced=" + reachBaselinePlaced + " reachRulePlaced=" + reachRulePlaced
                + " breakBase=" + breakBaselineTicks + " breakRule=" + breakRuleTicks
                + " freecamOn=" + fmt(freecamDistanceOn) + " freecamOff=" + fmt(freecamDistanceOff));
        // Badge guard rail: what each rule actually promises, printed from the
        // same metadata the GUI renders (the restart proof screenshots the list).
        for (Rule rule : engine.rules()) {
            log("BADGE " + rule.id() + " badge=" + rule.badge().label()
                    + " compact=" + rule.badge().compact() + " reach=" + rule.reach().label());
        }

        ProofReport report = new ProofReport();
        report.proven = proven;
        report.flightProven = flightProven;
        report.jumpProven = jumpProven;
        report.reachProven = reachProven;
        report.breakProven = breakProven;
        report.freecamProven = freecamProven;
        report.xrayProven = xrayProven;
        report.persistenceProven = persistenceProven;
        report.killSwitchProven = killProven;
        report.flightStartY = flightStartY;
        report.flightEndY = flightEndY;
        report.serverFlightStartY = serverFlightStartY == null ? Double.NaN : serverFlightStartY;
        report.serverFlightEndY = serverFlightEndY == null ? Double.NaN : serverFlightEndY;
        report.flightClientFlying = flightClientFlying;
        report.flightClientOnGround = flightClientOnGround;
        report.jumpBaselineApex = jumpBaselineApex;
        report.jumpRuleApex = jumpRuleApex;
        report.reachBaselinePlaced = reachBaselinePlaced;
        report.reachRulePlaced = reachRulePlaced;
        report.reachRangeBaseline = reachRangeBaseline;
        report.reachRangeRule = reachRangeRule;
        report.breakBaselineTicks = breakBaselineTicks;
        report.breakRuleTicks = breakRuleTicks;
        report.freecamDistanceOn = freecamDistanceOn;
        report.freecamDistanceOff = freecamDistanceOff;
        report.xrayFlagOn = xrayFlagOn;
        report.xrayFlagOff = xrayFlagOff;
        report.persistenceReloadRestored = reloadRestored;
        report.killSwitchCleared = killCleared;
        report.killSwitchRestored = killRestored;
        report.killMovementBefore = killMovementBefore;
        report.killMovementDuring = killMovementDuring;
        report.note = "Measured in singleplayer (integrated server). A remote server is NOT simulated:"
                + " the remote notes on each rule state the limit instead.";
        Path output = mc.gameDirectory.toPath().resolve("toolkit").resolve("rules-proof.json");
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("WROTE " + output.toAbsolutePath());
        } catch (Exception writeFailure) {
            log("REPORT-FAILED " + writeFailure);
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

    private static String fmt(double value) {
        return String.format(java.util.Locale.ROOT, "%.3f", value);
    }

    private static void log(String message) {
        System.out.println("[ToolkitRulesProof] " + message);
    }

    /** Public fields so Gson writes a readable artifact without a schema class. */
    public static final class ProofReport {
        public boolean proven;
        public boolean flightProven;
        public boolean jumpProven;
        public boolean reachProven;
        public boolean breakProven;
        public boolean freecamProven;
        public boolean xrayProven;
        public boolean persistenceProven;
        public boolean killSwitchProven;
        public double flightStartY;
        public double flightEndY;
        public double serverFlightStartY;
        public double serverFlightEndY;
        public boolean flightClientFlying;
        public boolean flightClientOnGround;
        public double jumpBaselineApex;
        public double jumpRuleApex;
        public boolean reachBaselinePlaced;
        public boolean reachRulePlaced;
        public double reachRangeBaseline;
        public double reachRangeRule;
        public int breakBaselineTicks;
        public int breakRuleTicks;
        public double freecamDistanceOn;
        public double freecamDistanceOff;
        public boolean xrayFlagOn;
        public boolean xrayFlagOff;
        public boolean persistenceReloadRestored;
        public boolean killSwitchCleared;
        public boolean killSwitchRestored;
        public double killMovementBefore;
        public double killMovementDuring;
        public String note = "";
    }

    /** Written by the fresh-JVM restart check. */
    public static final class RestartReport {
        public boolean restartPass;
        public List<String> enabled;
        public boolean killSwitch;
        public boolean xrayFlag;
        public boolean freecamFlag;
        public int activeCount;
        public double clientBlockRange;
        public double serverBlockRange;
        public String note = "";
    }
}
