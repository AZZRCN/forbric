package dev.toolkit.client.rules;

import com.google.gson.GsonBuilder;
import dev.toolkit.client.automation.AutomationConfig;
import dev.toolkit.client.automation.PhysicsTuning;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * In-game measured proof for the capability-table gaps. Enabled only by
 * {@code -Dtoolkit.gaps.proof=true}.
 *
 * <p>Ten measurements in one launch, all in singleplayer (integrated server):
 *
 * <p><b>Rules</b>
 * <ol>
 *   <li><b>no-fall-damage</b>: an 18-block fall in survival; health before/after
 *       with the rule off (drops) and on (unchanged). The LivingFallEvent
 *       diagnostics record which entity class the cancelled event reached, so
 *       the report says whether the client half reached the integrated server's
 *       damage path;</li>
 *   <li><b>noclip</b>: a 3-high wall; forward velocity crosses the wall plane with
 *       the rule on and stops at it with it off, and the server body X is
 *       recorded so a server correction is visible;</li>
 *   <li><b>step-up</b>: a 1.0-block ledge climbed with no jump input and the rule
 *       on, not climbed with it off;</li>
 *   <li><b>fast-place</b>: use+jump held for 80 ticks while looking down; the
 *       blocks placed into the tower column are counted with the rule on/off;</li>
 *   <li><b>auto-tool</b>: a stone block is broken with dirt in slot 0 and a
 *       pickaxe in slot 4; the selected slot changes only with the rule on.</li>
 * </ol>
 *
 * <p><b>Physics panel</b>
 * <ol>
 *   <li><b>friction</b>: sliding distance after a 0.8 block/tick impulse;</li>
 *   <li><b>air drag</b>: horizontal distance of a fixed jump with a fixed
 *       initial horizontal velocity;</li>
 *   <li><b>step height</b>: highest ledge climbed without jumping (1.0 / 1.5 /
 *       2.0 lanes) with the panel value applied;</li>
 *   <li><b>jump strength</b>: jump apex;</li>
 *   <li><b>max fall speed</b>: per-tick downward displacement of a long fall.</li>
 * </ol>
 * Each control's effective value on the client and on the integrated-server
 * player is logged while applied, and the vanilla value is re-read after
 * {@link PhysicsTuning#reset}.
 *
 * <p>Writes {@code <gameDir>/toolkit/gaps/rules-gaps.json} and
 * {@code physics-gaps.json}, plus a screenshot of the rules screen.
 */
public final class GapsProof {

    private static final String ENABLED = "toolkit.gaps.proof";

    private static final double VANILLA_GRAVITY = 0.08;
    private static final double VANILLA_FRICTION = 1.0;
    private static final double VANILLA_AIR_DRAG = 1.0;
    private static final double VANILLA_STEP_HEIGHT = 0.6;
    private static final double VANILLA_JUMP_STRENGTH = 0.42;
    private static final double VANILLA_MAX_FALL = 3.92;

    private enum Phase {
        WAIT, ARENA_BUILD,
        NF_OFF_PREP, NF_OFF_FALL, NF_OFF_SETTLE, NF_OFF_DONE,
        NF_ON_PREP, NF_ON_FALL, NF_ON_SETTLE, NF_ON_DONE,
        NOCLIP_BUILD, NOCLIP_OFF_PREP, NOCLIP_OFF_RUN, NOCLIP_OFF_DONE,
        NOCLIP_ON_PREP, NOCLIP_ON_RUN, NOCLIP_ON_DONE,
        STEP_BUILD, STEP_OFF_PREP, STEP_OFF_RUN, STEP_OFF_DONE,
        STEP_ON1_PREP, STEP_ON1_RUN, STEP_ON1_DONE,
        STEP_ON15_PREP, STEP_ON15_RUN, STEP_ON15_DONE,
        STEP_ON2_PREP, STEP_ON2_RUN, STEP_ON2_DONE, STEP_DONE,
        STEP_RULE_PREP, STEP_RULE_RUN, STEP_RULE_DONE,
        FP_BUILD, FP_OFF_PREP, FP_OFF_RUN, FP_OFF_DONE,
        FP_ON_PREP, FP_ON_RUN, FP_ON_DONE,
        AT_BUILD, AT_OFF_AIM, AT_OFF_PREP, AT_OFF_RUN, AT_OFF_DONE,
        AT_ON_PREP, AT_ON_AIM, AT_ON_RUN, AT_ON_DONE,
        FR_OFF_PREP, FR_OFF_IMPULSE, FR_OFF_SLIDE, FR_OFF_DONE,
        FR_ON_APPLY, FR_ON_PREP, FR_ON_IMPULSE, FR_ON_SLIDE, FR_ON_DONE,
        AD_OFF_PREP, AD_OFF_JUMP, AD_OFF_DONE,
        AD_ON_APPLY, AD_ON_PREP, AD_ON_JUMP, AD_ON_DONE,
        JP_OFF_PREP, JP_OFF_JUMP, JP_OFF_DONE,
        JP_ON_APPLY, JP_ON_PREP, JP_ON_JUMP, JP_ON_DONE,
        MF_OFF_PREP, MF_OFF_FALL, MF_OFF_DONE,
        MF_ON_APPLY, MF_ON_PREP, MF_ON_FALL, MF_ON_DONE,
        SCREENSHOT, DONE, FAILED
    }

    private static Phase phase = Phase.WAIT;
    private static int waitTicks;
    private static int attempts;
    private static String failure = "";
    private static boolean arenaReady;
    private static int baseX;
    private static int baseY;
    private static int baseZ;

    private static int screenshotIndex;
    private static int diagnosticTicks;

    // ------------------------------------------------------------- no-fall
    private static double nfOffStartY;
    private static double nfOffHealthBefore;
    private static double nfOffHealthAfter;
    private static double nfOffServerHealthAfter;
    private static double nfOffDistance;
    private static int nfOffEvents;
    private static int nfOffCancelled;
    private static double nfOffEventDistance;
    private static String nfOffClasses = "";
    private static double nfOnStartY;
    private static double nfOnHealthBefore;
    private static double nfOnHealthAfter;
    private static double nfOnServerHealthAfter;
    private static double nfOnDistance;
    private static int nfOnEvents;
    private static int nfOnCancelled;
    private static double nfOnEventDistance;
    private static String nfOnClasses = "";

    // ------------------------------------------------------------- noclip
    private static int wallX;
    private static double noclipStartX;
    private static double noclipOffMaxX;
    private static double noclipOffFinalX;
    private static double noclipOffServerX;
    private static double noclipOffMaxY;
    private static double noclipOnMaxX;
    private static double noclipOnFinalX;
    private static double noclipOnServerX;
    private static double noclipOnMaxY;

    // ------------------------------------------------------------ step-up
    private static int stepLane1Z;
    private static int stepLane15Z;
    private static int stepLane2Z;
    private static double stepOffStartY;
    private static double stepOffMaxY;
    private static double stepOffFinalY;
    private static double stepOffServerY;
    private static double stepOn1StartY;
    private static double stepOn1MaxY;
    private static double stepOn15StartY;
    private static double stepOn15MaxY;
    private static double stepOn2StartY;
    private static double stepOn2MaxY;
    private static double ruleStepStartY;
    private static double ruleStepMaxY;
    private static double stepClientValue;
    private static double stepServerValue;
    private static boolean stepAppliedClientEqualsServer;

    // ---------------------------------------------------------- fast-place
    private static int fpX;
    private static int fpZ;
    private static int fpOffBlocks;
    private static int fpOnBlocks;
    private static int fpDetected;
    private static int fpTargetX;
    private static int fpTargetZ;
    private static int fpOffItemsBefore;
    private static int fpOffItemsAfter;
    private static int fpOnItemsBefore;
    private static int fpOnItemsAfter;
    private static double fpOffStartY;
    private static double fpOffFinalY;
    private static double fpOnStartY;
    private static double fpOnFinalY;

    // ----------------------------------------------------------- auto-tool
    private static int atX;
    private static int atY;
    private static int atZ;
    private static int atOffSlotStart;
    private static int atOffSlotEnd;
    private static int atOnSlotStart;
    private static int atOnSlotEnd;
    private static boolean atOffDestroying;
    private static boolean atOnDestroying;
    private static String atBlockState = "";

    // ------------------------------------------------------------ friction
    private static double frOffDistance;
    private static double frOffStartX;
    private static double frOffEndX;
    private static double frOnDistance;
    private static double frOnStartX;
    private static double frOnEndX;
    private static double frOffTicks;
    private static double frOnTicks;
    private static double frClientValue;
    private static double frServerValue;

    // ------------------------------------------------------------ air drag
    private static double adOffDistance;
    private static double adOnDistance;
    private static double adOffStartX;
    private static double adOnStartX;
    private static double adClientValue;
    private static double adServerValue;
    private static boolean adOffAirborne;
    private static boolean adOnAirborne;
    private static boolean adOffImpulse;
    private static boolean adOnImpulse;
    private static double adOffMaxY;
    private static double adOnMaxY;
    private static double adOffBaseY;
    private static double adOnBaseY;

    // -------------------------------------------------------- jump strength
    private static double jpOffApex;
    private static double jpOnApex;
    private static double jpStartY;
    private static double jpMaxY;
    private static double jpClientValue;
    private static double jpServerValue;

    // -------------------------------------------------------- max fall speed
    private static double mfOffStartY;
    private static double mfOffMaxDownDelta;
    private static double mfOffMaxDownMove;
    private static int mfOffTicks;
    private static double mfOffPrevY = Double.NaN;
    private static double mfOffServerStartY;
    private static double mfOffServerEndY;
    private static double mfOnStartY;
    private static double mfOnMaxDownDelta;
    private static double mfOnMaxDownMove;
    private static int mfOnTicks;
    private static double mfOnPrevY = Double.NaN;
    private static double mfOnServerStartY;
    private static double mfOnServerEndY;

    // -------------------------------------------------------- restore check
    private static String restoreControl = "";
    private static int restoreTicks;
    private static boolean restorePending;
    private static double resGravityClient;
    private static double resGravityServer;
    private static double resFrictionClient;
    private static double resFrictionServer;
    private static double resAirClient;
    private static double resAirServer;
    private static double resStepClient;
    private static double resStepServer;
    private static double resJumpClient;
    private static double resJumpServer;
    private static double resMaxFall;
    private static boolean resClientEqualsServer;
    private static boolean resVanilla;

    private static int stepRestoreClientEqualsServer;
    private static int stepRestoreVanilla;
    private static int frRestoreClientEqualsServer;
    private static int frRestoreVanilla;
    private static int adRestoreClientEqualsServer;
    private static int adRestoreVanilla;
    private static int jpRestoreClientEqualsServer;
    private static int jpRestoreVanilla;
    private static int mfRestoreVanilla;

    private GapsProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
    }

    /**
     * Runs before the rules engine ticks. The vanilla client calls
     * {@code continueAttack(false)} every tick while the mouse is not grabbed, and
     * that stops any destroy in progress before the engine sees it. The driver
     * restarts the break here so the auto-tool rule observes the same
     * {@code isDestroying()} state a real player's held attack key would produce.
     */
    static void preTick(Minecraft mc) {
        if (!enabled()) {
            return;
        }
        if (phase != Phase.AT_OFF_RUN && phase != Phase.AT_ON_RUN) {
            return;
        }
        if (mc.player == null || mc.gameMode == null) {
            return;
        }
        BlockPos pos = new BlockPos(atX, atY, atZ);
        Direction direction = Direction.UP;
        if (mc.hitResult instanceof BlockHitResult hit) {
            pos = hit.getBlockPos();
            direction = hit.getDirection();
        }
        if (mc.gameMode.isDestroying()) {
            mc.gameMode.continueDestroyBlock(pos, direction);
        } else {
            mc.gameMode.startDestroyBlock(pos, direction);
        }
    }

    static void tick(Minecraft mc, dev.toolkit.core.rules.RuleEngine engine) {
        if (!enabled() || phase == Phase.DONE || phase == Phase.FAILED) {
            return;
        }
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            return;
        }
        if (mc.getSingleplayerServer() == null) {
            if (phase == Phase.WAIT && ++waitTicks > 60) {
                fail("no integrated server; this proof must run in singleplayer");
            }
            return;
        }
        serviceRestore(mc);
        if (diagnosticTicks++ > 5000) {
            log("GLOBAL TIMEOUT after " + diagnosticTicks + " ticks; writing partial reports");
            writeReports(mc);
            phase = Phase.DONE;
            return;
        }
        if (diagnosticTicks % 40 == 0) {
            String screen = mc.gui.screen() == null ? "null" : mc.gui.screen().getClass().getSimpleName();
            String overlay = mc.gui.overlay() == null ? "null" : mc.gui.overlay().getClass().getSimpleName();
            log("DIAG tick=" + diagnosticTicks + " phase=" + phase
                    + " y=" + fmt(mc.player.getY())
                    + " onGround=" + mc.player.onGround()
                    + " paused=" + mc.isPaused()
                    + " flying=" + mc.player.getAbilities().flying
                    + " noPhysics=" + mc.player.noPhysics
                    + " dy=" + fmt(mc.player.getDeltaMovement().y)
                    + " screen=" + screen + " overlay=" + overlay);
        }
        try {
            switch (phase) {
                case WAIT -> {
                    // The demo-world fixture can hand us a player that already
                    // died before the first proof tick (a stale spawn/void fall);
                    // a dead LocalPlayer never moves, which would silently freeze
                    // every physical measurement. Respawn first, then measure.
                    if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0F) {
                        if (waitTicks % 20 == 0) {
                            log("REVIVE dead player health=" + fmt(mc.player.getHealth())
                                    + " screen=" + (mc.gui.screen() == null ? "null"
                                            : mc.gui.screen().getClass().getSimpleName()));
                            mc.player.respawn();
                        }
                        ++waitTicks;
                        return;
                    }
                    if (++waitTicks >= 50) {
                        setupArena(mc);
                        phase = Phase.ARENA_BUILD;
                        waitTicks = 0;
                    }
                }
                case ARENA_BUILD -> {
                    if (++waitTicks >= 40) {
                        if (!arenaReady) {
                            fail("arena setup did not complete");
                            return;
                        }
                        rulesOff(mc);
                        PhysicsTuning.reset(mc);
                        settle(mc);
                        phase = Phase.NF_OFF_PREP;
                        waitTicks = 0;
                    }
                }

                // ---------------------------------------------------- no-fall
                case NF_OFF_PREP -> {
                    if (++waitTicks >= 15) {
                        prepareFall(mc, false);
                        phase = Phase.NF_OFF_FALL;
                        waitTicks = 0;
                    }
                }
                case NF_OFF_FALL -> {
                    // The teleport is queued on the server; give it a few ticks to
                    // reach the client before trusting onGround() or health.
                    if (++waitTicks < 6) {
                        return;
                    }
                    if (waitTicks == 6) {
                        nfOffHealthBefore = mc.player.getHealth();
                        log("NOFALL baseline fall begins y=" + fmt(mc.player.getY())
                                + " teleportY=" + fmt(nfOffStartY)
                                + " health=" + fmt(nfOffHealthBefore));
                    }
                    if (mc.player.getY() > nfOffStartY - 2.0) {
                        if (waitTicks % 20 == 0) {
                            log("NOFALL baseline not falling: y=" + fmt(mc.player.getY())
                                    + " onGround=" + mc.player.onGround()
                                    + " paused=" + mc.isPaused()
                                    + " flying=" + mc.player.getAbilities().flying
                                    + " noPhysics=" + mc.player.noPhysics
                                    + " below=" + stateName(mc, (int) Math.floor(mc.player.getX()),
                                            (int) Math.floor(mc.player.getY()) - 1,
                                            (int) Math.floor(mc.player.getZ())));
                        }
                        if (waitTicks > 120) {
                            log("NOFALL baseline TIMEOUT: the body never left the teleport height");
                            phase = Phase.NF_OFF_SETTLE;
                            waitTicks = 0;
                        }
                        return;
                    }
                    if (mc.player.onGround() || waitTicks > 160) {
                        phase = Phase.NF_OFF_SETTLE;
                        waitTicks = 0;
                    }
                }
                case NF_OFF_SETTLE -> {
                    // Wait for the server's health packet: the client health can
                    // still read the pre-damage value on the landing tick.
                    if (++waitTicks >= 8) {
                        recordFallOff(mc);
                        phase = Phase.NF_OFF_DONE;
                        waitTicks = 0;
                    }
                }
                case NF_OFF_DONE -> {
                    if (++waitTicks >= 6) {
                        log("NOFALL baseline startY=" + fmt(nfOffStartY)
                                + " health " + fmt(nfOffHealthBefore) + " -> " + fmt(nfOffHealthAfter)
                                + " serverHealth=" + fmt(nfOffServerHealthAfter)
                                + " distance=" + fmt(nfOffDistance)
                                + " eventDistance=" + fmt(nfOffEventDistance)
                                + " events=" + nfOffEvents + " cancelled=" + nfOffCancelled
                                + " classes=" + nfOffClasses);
                        prepareFall(mc, true);
                        phase = Phase.NF_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case NF_ON_PREP -> {
                    if (++waitTicks >= 8) {
                        phase = Phase.NF_ON_FALL;
                        waitTicks = 0;
                    }
                }
                case NF_ON_FALL -> {
                    if (++waitTicks < 6) {
                        return;
                    }
                    if (waitTicks == 6) {
                        nfOnHealthBefore = mc.player.getHealth();
                        log("NOFALL rule fall begins y=" + fmt(mc.player.getY())
                                + " teleportY=" + fmt(nfOnStartY)
                                + " health=" + fmt(nfOnHealthBefore));
                    }
                    if (mc.player.getY() > nfOnStartY - 2.0) {
                        if (waitTicks % 20 == 0) {
                            log("NOFALL rule not falling: y=" + fmt(mc.player.getY())
                                    + " onGround=" + mc.player.onGround()
                                    + " paused=" + mc.isPaused()
                                    + " flying=" + mc.player.getAbilities().flying
                                    + " noPhysics=" + mc.player.noPhysics);
                        }
                        if (waitTicks > 120) {
                            log("NOFALL rule TIMEOUT: the body never left the teleport height");
                            phase = Phase.NF_ON_SETTLE;
                            waitTicks = 0;
                        }
                        return;
                    }
                    if (mc.player.onGround() || waitTicks > 160) {
                        phase = Phase.NF_ON_SETTLE;
                        waitTicks = 0;
                    }
                }
                case NF_ON_SETTLE -> {
                    if (++waitTicks >= 8) {
                        recordFallOn(mc);
                        phase = Phase.NF_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case NF_ON_DONE -> {
                    if (++waitTicks >= 6) {
                        log("NOFALL rule startY=" + fmt(nfOnStartY)
                                + " health " + fmt(nfOnHealthBefore) + " -> " + fmt(nfOnHealthAfter)
                                + " serverHealth=" + fmt(nfOnServerHealthAfter)
                                + " distance=" + fmt(nfOnDistance)
                                + " eventDistance=" + fmt(nfOnEventDistance)
                                + " events=" + nfOnEvents + " cancelled=" + nfOnCancelled
                                + " classes=" + nfOnClasses);
                        engine.setEnabled("no-fall-damage", false);
                        teleport(mc, baseX + 0.5, baseY, baseZ + 0.5);
                        buildNoclipWall(mc);
                        phase = Phase.NOCLIP_BUILD;
                        waitTicks = 0;
                    }
                }

                // ----------------------------------------------------- noclip
                case NOCLIP_BUILD -> {
                    if (++waitTicks >= 30) {
                        teleport(mc, noclipStartX, baseY, baseZ + 0.5);
                        phase = Phase.NOCLIP_OFF_PREP;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_OFF_PREP -> {
                    if (++waitTicks >= 12) {
                        noclipOffMaxX = mc.player.getX();
                        noclipOffMaxY = mc.player.getY();
                        phase = Phase.NOCLIP_OFF_RUN;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_OFF_RUN -> {
                    driveX(mc, 0.35, 0.0);
                    noclipOffMaxX = Math.max(noclipOffMaxX, mc.player.getX());
                    noclipOffMaxY = Math.max(noclipOffMaxY, mc.player.getY());
                    if (++waitTicks >= 40) {
                        noclipOffFinalX = mc.player.getX();
                        mc.player.setDeltaMovement(0.0, mc.player.getDeltaMovement().y, 0.0);
                        phase = Phase.NOCLIP_OFF_DONE;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_OFF_DONE -> {
                    if (++waitTicks >= 10) {
                        noclipOffServerX = sampleServerX(mc);
                        log("NOCLIP off maxX=" + fmt(noclipOffMaxX) + " finalX=" + fmt(noclipOffFinalX)
                                + " maxY=" + fmt(noclipOffMaxY)
                                + " serverX=" + fmt(noclipOffServerX)
                                + " wallPlane=" + fmt(wallX));
                        engine.setEnabled("noclip", true);
                        teleport(mc, noclipStartX, baseY, baseZ + 0.5);
                        phase = Phase.NOCLIP_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_ON_PREP -> {
                    if (++waitTicks >= 18) {
                        noclipOnMaxX = mc.player.getX();
                        noclipOnMaxY = mc.player.getY();
                        phase = Phase.NOCLIP_ON_RUN;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_ON_RUN -> {
                    driveX(mc, 0.35, 0.081);
                    noclipOnMaxX = Math.max(noclipOnMaxX, mc.player.getX());
                    noclipOnMaxY = Math.max(noclipOnMaxY, mc.player.getY());
                    if (++waitTicks >= 40) {
                        noclipOnFinalX = mc.player.getX();
                        mc.player.setDeltaMovement(0.0, mc.player.getDeltaMovement().y, 0.0);
                        phase = Phase.NOCLIP_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case NOCLIP_ON_DONE -> {
                    if (++waitTicks >= 10) {
                        noclipOnServerX = sampleServerX(mc);
                        log("NOCLIP on maxX=" + fmt(noclipOnMaxX) + " finalX=" + fmt(noclipOnFinalX)
                                + " maxY=" + fmt(noclipOnMaxY)
                                + " serverX=" + fmt(noclipOnServerX)
                                + " wallPlane=" + fmt(wallX));
                        engine.setEnabled("noclip", false);
                        buildStepLanes(mc);
                        phase = Phase.STEP_BUILD;
                        waitTicks = 0;
                    }
                }

                // ---------------------------------------------------- step-up
                // The step logic runs in the game's normal walking path, so the
                // proof presses the forward key and faces +X instead of writing a
                // velocity (writing delta directly left the body off the ground,
                // and the step path requires the ground collision).
                case STEP_BUILD -> {
                    if (++waitTicks >= 30) {
                        teleport(mc, baseX + 0.5, baseY, stepLane1Z + 0.5);
                        phase = Phase.STEP_OFF_PREP;
                        waitTicks = 0;
                    }
                }
                case STEP_OFF_PREP -> {
                    if (++waitTicks >= 12) {
                        faceForward(mc);
                        stepOffStartY = mc.player.getY();
                        stepOffMaxY = stepOffStartY;
                        phase = Phase.STEP_OFF_RUN;
                        waitTicks = 0;
                    }
                }
                case STEP_OFF_RUN -> {
                    stepOffMaxY = Math.max(stepOffMaxY, mc.player.getY());
                    if (++waitTicks >= 60) {
                        stopForward(mc);
                        stepOffFinalY = mc.player.getY();
                        stepOffServerY = sampleServerY(mc);
                        phase = Phase.STEP_OFF_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_OFF_DONE -> {
                    if (++waitTicks >= 10) {
                        log("STEP off climb=" + fmt(stepOffMaxY - stepOffStartY)
                                + " maxY=" + fmt(stepOffMaxY)
                                + " finalY=" + fmt(stepOffFinalY)
                                + " serverY=" + fmt(stepOffServerY)
                                + " maxStep=" + fmt(stepHeight(mc)));
                        engine.setEnabled("step-up", true);
                        teleport(mc, baseX + 0.5, baseY, stepLane1Z + 0.5);
                        phase = Phase.STEP_RULE_PREP;
                        waitTicks = 0;
                    }
                }
                case STEP_RULE_PREP -> {
                    if (++waitTicks >= 12) {
                        faceForward(mc);
                        ruleStepStartY = mc.player.getY();
                        ruleStepMaxY = ruleStepStartY;
                        log("STEP rule enabled maxStep=" + fmt(stepHeight(mc)));
                        phase = Phase.STEP_RULE_RUN;
                        waitTicks = 0;
                    }
                }
                case STEP_RULE_RUN -> {
                    ruleStepMaxY = Math.max(ruleStepMaxY, mc.player.getY());
                    if (++waitTicks >= 60) {
                        stopForward(mc);
                        phase = Phase.STEP_RULE_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_RULE_DONE -> {
                    if (++waitTicks >= 10) {
                        log("STEP rule climb=" + fmt(ruleStepMaxY - ruleStepStartY)
                                + " maxY=" + fmt(ruleStepMaxY)
                                + " maxStep=" + fmt(stepHeight(mc)));
                        engine.setEnabled("step-up", false);
                        applyStepHeight(mc, 0.9);
                        teleport(mc, baseX + 0.5, baseY, stepLane1Z + 0.5);
                        phase = Phase.STEP_ON1_PREP;
                        waitTicks = 0;
                    }
                }
                case STEP_ON1_PREP -> {
                    if (++waitTicks >= 12) {
                        stepClientValue = value(mc, Attributes.STEP_HEIGHT);
                        stepServerValue = serverValue(mc, Attributes.STEP_HEIGHT);
                        stepAppliedClientEqualsServer = near(stepClientValue, stepServerValue, 1.0E-6);
                        faceForward(mc);
                        stepOn1StartY = mc.player.getY();
                        stepOn1MaxY = stepOn1StartY;
                        log("PHYSICS step-height applied client=" + fmt(stepClientValue)
                                + " server=" + fmt(stepServerValue)
                                + " clientEqServer=" + stepAppliedClientEqualsServer);
                        phase = Phase.STEP_ON1_RUN;
                        waitTicks = 0;
                    }
                }
                case STEP_ON1_RUN -> {
                    stepOn1MaxY = Math.max(stepOn1MaxY, mc.player.getY());
                    if (++waitTicks >= 60) {
                        stopForward(mc);
                        phase = Phase.STEP_ON1_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_ON1_DONE -> {
                    if (++waitTicks >= 8) {
                        log("STEP on lane1 climb=" + fmt(stepOn1MaxY - stepOn1StartY)
                                + " maxStep=" + fmt(stepHeight(mc)));
                        teleport(mc, baseX + 0.5, baseY, stepLane15Z + 0.5);
                        phase = Phase.STEP_ON15_PREP;
                        waitTicks = 0;
                    }
                }
                case STEP_ON15_PREP -> {
                    if (++waitTicks >= 12) {
                        faceForward(mc);
                        stepOn15StartY = mc.player.getY();
                        stepOn15MaxY = stepOn15StartY;
                        phase = Phase.STEP_ON15_RUN;
                        waitTicks = 0;
                    }
                }
                case STEP_ON15_RUN -> {
                    stepOn15MaxY = Math.max(stepOn15MaxY, mc.player.getY());
                    if (++waitTicks >= 60) {
                        stopForward(mc);
                        phase = Phase.STEP_ON15_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_ON15_DONE -> {
                    if (++waitTicks >= 8) {
                        log("STEP on lane1.5 climb=" + fmt(stepOn15MaxY - stepOn15StartY));
                        teleport(mc, baseX + 0.5, baseY, stepLane2Z + 0.5);
                        phase = Phase.STEP_ON2_PREP;
                        waitTicks = 0;
                    }
                }
                case STEP_ON2_PREP -> {
                    if (++waitTicks >= 12) {
                        faceForward(mc);
                        stepOn2StartY = mc.player.getY();
                        stepOn2MaxY = stepOn2StartY;
                        phase = Phase.STEP_ON2_RUN;
                        waitTicks = 0;
                    }
                }
                case STEP_ON2_RUN -> {
                    stepOn2MaxY = Math.max(stepOn2MaxY, mc.player.getY());
                    if (++waitTicks >= 60) {
                        stopForward(mc);
                        phase = Phase.STEP_ON2_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_ON2_DONE -> {
                    if (++waitTicks >= 8) {
                        log("STEP on lane2 climb=" + fmt(stepOn2MaxY - stepOn2StartY));
                        resetAndCheckRestore(mc, "step-height", true);
                        phase = Phase.STEP_DONE;
                        waitTicks = 0;
                    }
                }
                case STEP_DONE -> {
                    if (++waitTicks >= 8) {
                        buildFastPlace(mc);
                        phase = Phase.FP_BUILD;
                        waitTicks = 0;
                    }
                }

                // ------------------------------------------------- fast-place
                // A fixed support block with an air cell above it. The driver
                // clears that cell whenever a placement fills it, so every use
                // action has a fresh valid target; the count is therefore the
                // number of accepted placements, not a tower limited to one
                // block per jump.
                case FP_BUILD -> {
                    if (++waitTicks >= 30) {
                        teleport(mc, fpX + 0.5, baseY, fpZ + 2.5);
                        give(mc, 0, Items.DIRT, 64);
                        releaseKeys(mc);
                        phase = Phase.FP_OFF_PREP;
                        waitTicks = 0;
                    }
                }
                case FP_OFF_PREP -> {
                    if (++waitTicks >= 15) {
                        aimAt(mc, fpX + 0.5, baseY + 0.01, fpZ + 0.5);
                        fpOffStartY = mc.player.getY();
                        fpOffItemsBefore = countItemServer(mc, "minecraft:dirt");
                        fpDetected = 0;
                        log("FASTPLACE off hit=" + hitName(mc) + " target="
                                + fpTargetX + "," + baseY + "," + fpTargetZ);
                        mc.options.keyUse.setDown(true);
                        phase = Phase.FP_OFF_RUN;
                        waitTicks = 0;
                    }
                }
                case FP_OFF_RUN -> {
                    fpDetected += clearPlacedTarget(mc);
                    if (++waitTicks >= 80) {
                        fpOffFinalY = mc.player.getY();
                        releaseKeys(mc);
                        phase = Phase.FP_OFF_DONE;
                        waitTicks = 0;
                    }
                }
                case FP_OFF_DONE -> {
                    if (++waitTicks >= 5) {
                        fpOffBlocks = fpDetected;
                        fpOffItemsAfter = countItemServer(mc, "minecraft:dirt");
                        clearPlacedTarget(mc);
                        log("FASTPLACE off placements=" + fpOffBlocks
                                + " items " + fpOffItemsBefore + " -> " + fpOffItemsAfter);
                        resetFastPlace(mc);
                        phase = Phase.FP_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case FP_ON_PREP -> {
                    if (++waitTicks >= 15) {
                        engine.setEnabled("fast-place", true);
                        teleport(mc, fpX + 0.5, baseY, fpZ + 2.5);
                        give(mc, 0, Items.DIRT, 64);
                        aimAt(mc, fpX + 0.5, baseY + 0.01, fpZ + 0.5);
                        fpOnStartY = mc.player.getY();
                        fpOnItemsBefore = countItemServer(mc, "minecraft:dirt");
                        fpDetected = 0;
                        log("FASTPLACE rule hit=" + hitName(mc) + " target="
                                + fpTargetX + "," + baseY + "," + fpTargetZ);
                        mc.options.keyUse.setDown(true);
                        phase = Phase.FP_ON_RUN;
                        waitTicks = 0;
                    }
                }
                case FP_ON_RUN -> {
                    fpDetected += clearPlacedTarget(mc);
                    if (++waitTicks >= 80) {
                        fpOnFinalY = mc.player.getY();
                        releaseKeys(mc);
                        phase = Phase.FP_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case FP_ON_DONE -> {
                    if (++waitTicks >= 5) {
                        fpOnBlocks = fpDetected;
                        fpOnItemsAfter = countItemServer(mc, "minecraft:dirt");
                        clearPlacedTarget(mc);
                        log("FASTPLACE rule placements=" + fpOnBlocks
                                + " items " + fpOnItemsBefore + " -> " + fpOnItemsAfter);
                        engine.setEnabled("fast-place", false);
                        releaseKeys(mc);
                        buildAutoTool(mc);
                        phase = Phase.AT_BUILD;
                        waitTicks = 0;
                    }
                }

                // -------------------------------------------------- auto-tool
                case AT_BUILD -> {
                    if (++waitTicks >= 25) {
                        teleport(mc, baseX + 0.5, baseY, atZ + 0.5);
                        give(mc, 0, Items.DIRT, 1);
                        give(mc, 4, Items.DIAMOND_PICKAXE, 1);
                        mc.player.getInventory().setSelectedSlot(0);
                        phase = Phase.AT_OFF_AIM;
                        waitTicks = 0;
                    }
                }
                case AT_OFF_AIM -> {
                    if (++waitTicks >= 12) {
                        aimAt(mc, atX + 0.5, atY + 0.5, atZ + 0.5);
                        phase = Phase.AT_OFF_PREP;
                        waitTicks = 0;
                    }
                }
                case AT_OFF_PREP -> {
                    if (++waitTicks >= 6) {
                        atBlockState = stateName(mc, atX, atY, atZ);
                        atOffSlotStart = selectedSlot(mc);
                        log("AUTOTOOL off hit=" + hitName(mc) + " block=" + atBlockState);
                        phase = Phase.AT_OFF_RUN;
                        waitTicks = 0;
                    }
                }
                case AT_OFF_RUN -> {
                    if (++waitTicks >= 12) {
                        atOffSlotEnd = selectedSlot(mc);
                        atOffDestroying = mc.gameMode.isDestroying();
                        stopBreak(mc);
                        log("AUTOTOOL off block=" + atBlockState + " slot " + atOffSlotStart
                                + " -> " + atOffSlotEnd + " destroying=" + atOffDestroying);
                        phase = Phase.AT_OFF_DONE;
                        waitTicks = 0;
                    }
                }
                case AT_OFF_DONE -> {
                    if (++waitTicks >= 10) {
                        give(mc, 0, Items.DIRT, 1);
                        give(mc, 4, Items.DIAMOND_PICKAXE, 1);
                        mc.player.getInventory().setSelectedSlot(0);
                        teleport(mc, baseX + 0.5, baseY, atZ + 0.5);
                        engine.setEnabled("auto-tool", true);
                        phase = Phase.AT_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case AT_ON_PREP -> {
                    if (++waitTicks >= 12) {
                        aimAt(mc, atX + 0.5, atY + 0.5, atZ + 0.5);
                        phase = Phase.AT_ON_AIM;
                        waitTicks = 0;
                    }
                }
                case AT_ON_AIM -> {
                    if (++waitTicks >= 6) {
                        atOnSlotStart = selectedSlot(mc);
                        log("AUTOTOOL rule hit=" + hitName(mc) + " block=" + atBlockState);
                        phase = Phase.AT_ON_RUN;
                        waitTicks = 0;
                    }
                }
                case AT_ON_RUN -> {
                    if (++waitTicks >= 12) {
                        atOnSlotEnd = selectedSlot(mc);
                        atOnDestroying = mc.gameMode.isDestroying();
                        stopBreak(mc);
                        log("AUTOTOOL rule block=" + atBlockState + " slot " + atOnSlotStart
                                + " -> " + atOnSlotEnd + " destroying=" + atOnDestroying);
                        engine.setEnabled("auto-tool", false);
                        phase = Phase.AT_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case AT_ON_DONE -> {
                    if (++waitTicks >= 10) {
                        teleport(mc, baseX + 0.5, baseY, baseZ + 2.5);
                        PhysicsTuning.reset(mc);
                        phase = Phase.FR_OFF_PREP;
                        waitTicks = 0;
                    }
                }

                // --------------------------------------------------- friction
                case FR_OFF_PREP -> {
                    if (++waitTicks >= 25) {
                        frOffStartX = mc.player.getX();
                        frOffTicks = 0;
                        mc.player.setDeltaMovement(0.8, mc.player.getDeltaMovement().y,
                                mc.player.getDeltaMovement().z);
                        phase = Phase.FR_OFF_SLIDE;
                        waitTicks = 0;
                    }
                }
                case FR_OFF_SLIDE -> {
                    frOffTicks++;
                    if (Math.abs(mc.player.getDeltaMovement().x) < 0.02 || frOffTicks > 90) {
                        frOffEndX = mc.player.getX();
                        frOffDistance = frOffEndX - frOffStartX;
                        log("FRICTION off distance=" + fmt(frOffDistance)
                                + " ticks=" + (int) frOffTicks
                                + " frictionModifier=" + fmt(value(mc, Attributes.FRICTION_MODIFIER)));
                        applyFriction(mc, -50.0);
                        phase = Phase.FR_ON_APPLY;
                        waitTicks = 0;
                    }
                }
                case FR_ON_APPLY -> {
                    if (++waitTicks >= 12) {
                        frClientValue = value(mc, Attributes.FRICTION_MODIFIER);
                        frServerValue = serverValue(mc, Attributes.FRICTION_MODIFIER);
                        teleport(mc, baseX + 0.5, baseY, baseZ + 2.5);
                        phase = Phase.FR_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case FR_ON_PREP -> {
                    if (++waitTicks >= 20) {
                        frOnStartX = mc.player.getX();
                        frOnTicks = 0;
                        mc.player.setDeltaMovement(0.8, mc.player.getDeltaMovement().y,
                                mc.player.getDeltaMovement().z);
                        phase = Phase.FR_ON_SLIDE;
                        waitTicks = 0;
                    }
                }
                case FR_ON_SLIDE -> {
                    frOnTicks++;
                    if (Math.abs(mc.player.getDeltaMovement().x) < 0.02 || frOnTicks > 90) {
                        frOnEndX = mc.player.getX();
                        frOnDistance = frOnEndX - frOnStartX;
                        log("FRICTION rule distance=" + fmt(frOnDistance)
                                + " ticks=" + (int) frOnTicks
                                + " clientValue=" + fmt(frClientValue)
                                + " serverValue=" + fmt(frServerValue));
                        resetAndCheckRestore(mc, "friction", false);
                        phase = Phase.FR_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case FR_ON_DONE -> {
                    if (++waitTicks >= 8) {
                        teleport(mc, baseX + 0.5, baseY, baseZ + 18.5);
                        phase = Phase.AD_OFF_PREP;
                        waitTicks = 0;
                    }
                }

                // --------------------------------------------------- air drag
                case AD_OFF_PREP -> {
                    if (++waitTicks >= 25) {
                        adOffBaseY = mc.player.getY();
                        adOffStartX = mc.player.getX();
                        adOffMaxY = mc.player.getY();
                        adOffAirborne = false;
                        adOffImpulse = false;
                        RulesClient.setProofJump(true);
                        phase = Phase.AD_OFF_JUMP;
                        waitTicks = 0;
                    }
                }
                case AD_OFF_JUMP -> {
                    adOffMaxY = Math.max(adOffMaxY, mc.player.getY());
                    if (waitTicks >= 1) {
                        RulesClient.setProofJump(false);
                    }
                    if (!adOffAirborne && !mc.player.onGround()) {
                        adOffAirborne = true;
                    }
                    if (adOffAirborne && !adOffImpulse) {
                        adOffImpulse = true;
                        adOffStartX = mc.player.getX();
                        mc.player.setDeltaMovement(0.5, mc.player.getDeltaMovement().y, 0.0);
                    }
                    if (adOffImpulse && mc.player.onGround()) {
                        adOffDistance = mc.player.getX() - adOffStartX;
                        log("AIRDRAG off distance=" + fmt(adOffDistance)
                                + " apex=" + fmt(adOffMaxY - adOffBaseY)
                                + " airDragModifier=" + fmt(value(mc, Attributes.AIR_DRAG_MODIFIER)));
                        applyAirDrag(mc, -50.0);
                        phase = Phase.AD_ON_APPLY;
                        waitTicks = 0;
                    } else if (++waitTicks > 80) {
                        adOffDistance = mc.player.getX() - adOffStartX;
                        log("AIRDRAG off TIMEOUT distance=" + fmt(adOffDistance));
                        applyAirDrag(mc, -50.0);
                        phase = Phase.AD_ON_APPLY;
                        waitTicks = 0;
                    }
                }
                case AD_ON_APPLY -> {
                    if (++waitTicks >= 12) {
                        adClientValue = value(mc, Attributes.AIR_DRAG_MODIFIER);
                        adServerValue = serverValue(mc, Attributes.AIR_DRAG_MODIFIER);
                        teleport(mc, baseX + 0.5, baseY, baseZ + 18.5);
                        phase = Phase.AD_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case AD_ON_PREP -> {
                    if (++waitTicks >= 25) {
                        adOnBaseY = mc.player.getY();
                        adOnStartX = mc.player.getX();
                        adOnMaxY = mc.player.getY();
                        adOnAirborne = false;
                        adOnImpulse = false;
                        RulesClient.setProofJump(true);
                        phase = Phase.AD_ON_JUMP;
                        waitTicks = 0;
                    }
                }
                case AD_ON_JUMP -> {
                    adOnMaxY = Math.max(adOnMaxY, mc.player.getY());
                    if (waitTicks >= 1) {
                        RulesClient.setProofJump(false);
                    }
                    if (!adOnAirborne && !mc.player.onGround()) {
                        adOnAirborne = true;
                    }
                    if (adOnAirborne && !adOnImpulse) {
                        adOnImpulse = true;
                        adOnStartX = mc.player.getX();
                        mc.player.setDeltaMovement(0.5, mc.player.getDeltaMovement().y, 0.0);
                    }
                    if (adOnImpulse && mc.player.onGround()) {
                        adOnDistance = mc.player.getX() - adOnStartX;
                        log("AIRDRAG rule distance=" + fmt(adOnDistance)
                                + " apex=" + fmt(adOnMaxY - adOnBaseY)
                                + " clientValue=" + fmt(adClientValue)
                                + " serverValue=" + fmt(adServerValue));
                        resetAndCheckRestore(mc, "air-drag", false);
                        phase = Phase.AD_ON_DONE;
                        waitTicks = 0;
                    } else if (++waitTicks > 80) {
                        adOnDistance = mc.player.getX() - adOnStartX;
                        log("AIRDRAG rule TIMEOUT distance=" + fmt(adOnDistance));
                        resetAndCheckRestore(mc, "air-drag", false);
                        phase = Phase.AD_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case AD_ON_DONE -> {
                    if (++waitTicks >= 8) {
                        teleport(mc, baseX + 0.5, baseY, baseZ + 6.5);
                        phase = Phase.JP_OFF_PREP;
                        waitTicks = 0;
                    }
                }

                // ---------------------------------------------- jump strength
                case JP_OFF_PREP -> {
                    if (++waitTicks >= 25) {
                        if (!mc.player.onGround() && attempts++ < 60) {
                            return;
                        }
                        attempts = 0;
                        jpStartY = mc.player.getY();
                        jpMaxY = jpStartY;
                        RulesClient.setProofJump(true);
                        phase = Phase.JP_OFF_JUMP;
                        waitTicks = 0;
                    }
                }
                case JP_OFF_JUMP -> {
                    if (waitTicks >= 1) {
                        RulesClient.setProofJump(false);
                    }
                    jpMaxY = Math.max(jpMaxY, mc.player.getY());
                    if (++waitTicks >= 32) {
                        jpOffApex = jpMaxY - jpStartY;
                        log("JUMPSTRENGTH off apex=" + fmt(jpOffApex)
                                + " jumpStrength=" + fmt(value(mc, Attributes.JUMP_STRENGTH)));
                        applyJump(mc, 0.42);
                        phase = Phase.JP_ON_APPLY;
                        waitTicks = 0;
                    }
                }
                case JP_ON_APPLY -> {
                    if (++waitTicks >= 12) {
                        jpClientValue = value(mc, Attributes.JUMP_STRENGTH);
                        jpServerValue = serverValue(mc, Attributes.JUMP_STRENGTH);
                        teleport(mc, baseX + 0.5, baseY, baseZ + 6.5);
                        phase = Phase.JP_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case JP_ON_PREP -> {
                    if (++waitTicks >= 25) {
                        if (!mc.player.onGround() && attempts++ < 60) {
                            return;
                        }
                        attempts = 0;
                        jpStartY = mc.player.getY();
                        jpMaxY = jpStartY;
                        RulesClient.setProofJump(true);
                        phase = Phase.JP_ON_JUMP;
                        waitTicks = 0;
                    }
                }
                case JP_ON_JUMP -> {
                    if (waitTicks >= 1) {
                        RulesClient.setProofJump(false);
                    }
                    jpMaxY = Math.max(jpMaxY, mc.player.getY());
                    if (++waitTicks >= 32) {
                        jpOnApex = jpMaxY - jpStartY;
                        log("JUMPSTRENGTH rule apex=" + fmt(jpOnApex)
                                + " clientValue=" + fmt(jpClientValue)
                                + " serverValue=" + fmt(jpServerValue));
                        resetAndCheckRestore(mc, "jump-strength", false);
                        phase = Phase.JP_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case JP_ON_DONE -> {
                    if (++waitTicks >= 8) {
                        prepareMaxFall(mc, false);
                        phase = Phase.MF_OFF_PREP;
                        waitTicks = 0;
                    }
                }

                // --------------------------------------------- max fall speed
                case MF_OFF_PREP -> {
                    if (++waitTicks >= 10) {
                        mfOffStartY = mc.player.getY();
                        mfOffServerStartY = sampleServerY(mc);
                        mfOffPrevY = mfOffStartY;
                        mfOffMaxDownDelta = 0.0;
                        mfOffMaxDownMove = 0.0;
                        mfOffTicks = 0;
                        phase = Phase.MF_OFF_FALL;
                        waitTicks = 0;
                    }
                }
                case MF_OFF_FALL -> {
                    mfOffTicks++;
                    double y = mc.player.getY();
                    if (!Double.isNaN(mfOffPrevY)) {
                        mfOffMaxDownMove = Math.max(mfOffMaxDownMove, mfOffPrevY - y);
                    }
                    mfOffPrevY = y;
                    mfOffMaxDownDelta = Math.max(mfOffMaxDownDelta, -mc.player.getDeltaMovement().y);
                    if (mc.player.onGround() || mfOffTicks > 400) {
                        mfOffServerEndY = sampleServerY(mc);
                        log("MAXFALL off startY=" + fmt(mfOffStartY) + " ticks=" + (int) mfOffTicks
                                + " maxDownDelta=" + fmt(mfOffMaxDownDelta)
                                + " maxDownMove=" + fmt(mfOffMaxDownMove)
                                + " serverFall=" + fmt(mfOffServerStartY - mfOffServerEndY));
                        applyMaxFall(mc, 1.0);
                        phase = Phase.MF_ON_APPLY;
                        waitTicks = 0;
                    }
                }
                case MF_ON_APPLY -> {
                    if (++waitTicks >= 8) {
                        prepareMaxFall(mc, true);
                        phase = Phase.MF_ON_PREP;
                        waitTicks = 0;
                    }
                }
                case MF_ON_PREP -> {
                    if (++waitTicks >= 10) {
                        mfOnStartY = mc.player.getY();
                        mfOnServerStartY = sampleServerY(mc);
                        mfOnPrevY = mfOnStartY;
                        mfOnMaxDownDelta = 0.0;
                        mfOnMaxDownMove = 0.0;
                        mfOnTicks = 0;
                        phase = Phase.MF_ON_FALL;
                        waitTicks = 0;
                    }
                }
                case MF_ON_FALL -> {
                    mfOnTicks++;
                    double y = mc.player.getY();
                    if (!Double.isNaN(mfOnPrevY)) {
                        mfOnMaxDownMove = Math.max(mfOnMaxDownMove, mfOnPrevY - y);
                    }
                    mfOnPrevY = y;
                    mfOnMaxDownDelta = Math.max(mfOnMaxDownDelta, -mc.player.getDeltaMovement().y);
                    if (mc.player.onGround() || mfOnTicks > 400) {
                        mfOnServerEndY = sampleServerY(mc);
                        log("MAXFALL rule startY=" + fmt(mfOnStartY) + " ticks=" + (int) mfOnTicks
                                + " maxDownDelta=" + fmt(mfOnMaxDownDelta)
                                + " maxDownMove=" + fmt(mfOnMaxDownMove)
                                + " serverFall=" + fmt(mfOnServerStartY - mfOnServerEndY)
                                + " maxFallSpeed=" + fmt(AutomationConfig.get(mc).maxFallSpeed));
                        resetAndCheckRestore(mc, "max-fall-speed", false);
                        engine.setEnabled("no-fall-damage", false);
                        phase = Phase.MF_ON_DONE;
                        waitTicks = 0;
                    }
                }
                case MF_ON_DONE -> {
                    if (++waitTicks >= 8) {
                        openScreenAndScreenshot(mc);
                        phase = Phase.SCREENSHOT;
                        waitTicks = 0;
                    }
                }
                case SCREENSHOT -> {
                    if (++waitTicks >= 12) {
                        screenshot(mc, "rules-screen");
                        writeReports(mc);
                        mc.gui.setScreen(null);
                        log("DONE proven=" + (rulesProven() && physicsProven()));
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

    // ------------------------------------------------------------------ arena

    private static void setupArena(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        ServerPlayer player = serverPlayer(mc);
        if (level == null || player == null) {
            fail("no integrated server level/player");
            return;
        }
        baseX = (int) Math.floor(mc.player.getX()) + 70;
        baseY = (int) Math.floor(mc.player.getY()) + 2;
        baseZ = (int) Math.floor(mc.player.getZ()) + 70;
        server(mc, () -> {
            level.getServer().getPlayerList().op(player.nameAndId());
            player.setGameMode(GameType.SURVIVAL);
            player.getAbilities().flying = false;
            player.getAbilities().instabuild = false;
            player.getAbilities().invulnerable = false;
            player.getAbilities().mayBuild = true;
            player.setHealth(player.getMaxHealth());
            player.setInvulnerable(false);
            level.getServer().setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true);
            player.getInventory().clearContent();
            // Flat stone floor and air above it.
            for (BlockPos cursor : BlockPos.betweenClosed(baseX - 4, baseY - 1, baseZ - 4,
                    baseX + 40, baseY + 10, baseZ + 24)) {
                level.setBlock(cursor, Blocks.AIR.defaultBlockState(), 2);
            }
            for (BlockPos cursor : BlockPos.betweenClosed(baseX - 4, baseY - 1, baseZ - 4,
                    baseX + 40, baseY - 1, baseZ + 24)) {
                level.setBlock(cursor, Blocks.STONE.defaultBlockState(), 3);
            }
            // Tall clear columns for the fall tests.
            clearColumn(level, baseX + 20, baseZ + 20, baseY, baseY + 215);
            clearColumn(level, baseX + 30, baseZ + 16, baseY, baseY + 100);
            player.teleportTo(baseX + 0.5, baseY, baseZ + 0.5);
            player.fallDistance = 0.0;
            log("ARENA base=" + baseX + "," + baseY + "," + baseZ
                    + " operator=" + level.getServer().getPlayerList().isOp(player.nameAndId())
                    + " mode=" + player.gameMode());
            arenaReady = true;
        });
        LocalPlayer local = mc.player;
        local.getAbilities().flying = false;
        local.getAbilities().instabuild = false;
        local.getInventory().clearContent();
    }

    private static void clearColumn(ServerLevel level, int x, int z, int y0, int y1) {
        for (int y = y0; y <= y1; y++) {
            level.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 2);
        }
    }

    private static void rulesOff(Minecraft mc) {
        dev.toolkit.core.rules.RuleEngine engine = RulesClient.engine(mc);
        engine.setKillSwitch(false);
        for (String id : List.of("flight", "fast-movement", "high-jump", "no-fall-damage",
                "noclip", "step-up", "jesus", "long-reach", "fast-place", "auto-tool",
                "instant-break", "freecam", "x-ray")) {
            engine.setEnabled(id, false);
        }
    }

    private static void settle(Minecraft mc) {
        mc.options.keyUse.setDown(false);
        mc.options.keyJump.setDown(false);
        mc.options.keyAttack.setDown(false);
        RulesClient.setProofJump(false);
    }

    // ---------------------------------------------------------------- no-fall

    private static void prepareFall(Minecraft mc, boolean ruleOn) {
        ServerLevel level = serverLevel(mc);
        ServerPlayer player = serverPlayer(mc);
        if (level == null || player == null) {
            fail("no server player for the fall test");
            return;
        }
        RulesClient.resetFallDiagnostics();
        if (ruleOn) {
            RulesClient.engine(mc).setEnabled("no-fall-damage", true);
        }
        server(mc, () -> {
            player.setHealth(player.getMaxHealth());
            player.fallDistance = 0.0;
            clearColumn(level, baseX + 20, baseZ + 20, baseY, baseY + 30);
            player.teleportTo(baseX + 20.5, baseY + 12.0, baseZ + 20.5);
        });
        if (ruleOn) {
            nfOnStartY = baseY + 12.0;
            nfOnHealthBefore = player.getMaxHealth();
        } else {
            nfOffStartY = baseY + 12.0;
            nfOffHealthBefore = player.getMaxHealth();
        }
        log("NOFALL " + (ruleOn ? "rule" : "baseline") + " drop from y="
                + fmt(baseY + 12.0) + " healthBefore=" + fmt(player.getMaxHealth())
                + " ruleOn=" + ruleOn);
    }

    private static void recordFallOff(Minecraft mc) {
        LocalPlayer player = mc.player;
        ServerPlayer server = serverPlayer(mc);
        nfOffHealthAfter = player.getHealth();
        nfOffServerHealthAfter = server == null ? Double.NaN : server.getHealth();
        nfOffDistance = nfOffStartY - player.getY();
        nfOffEvents = RulesClient.fallEvents;
        nfOffCancelled = RulesClient.fallCancelled;
        nfOffEventDistance = RulesClient.lastFallDistance;
        nfOffClasses = String.join(",", RulesClient.fallEntityClasses);
        teleport(mc, baseX + 20.5, baseY, baseZ + 20.5);
    }

    private static void recordFallOn(Minecraft mc) {
        LocalPlayer player = mc.player;
        ServerPlayer server = serverPlayer(mc);
        nfOnHealthAfter = player.getHealth();
        nfOnServerHealthAfter = server == null ? Double.NaN : server.getHealth();
        nfOnDistance = nfOnStartY - player.getY();
        nfOnEvents = RulesClient.fallEvents;
        nfOnCancelled = RulesClient.fallCancelled;
        nfOnEventDistance = RulesClient.lastFallDistance;
        nfOnClasses = String.join(",", RulesClient.fallEntityClasses);
        teleport(mc, baseX + 20.5, baseY, baseZ + 20.5);
    }

    // ----------------------------------------------------------------- noclip

    private static void buildNoclipWall(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        wallX = baseX + 6;
        noclipStartX = baseX + 0.5;
        server(mc, () -> {
            for (int z = -3; z <= 3; z++) {
                for (int y = 0; y <= 2; y++) {
                    level.setBlock(new BlockPos(wallX, baseY + y, baseZ + z),
                            Blocks.STONE.defaultBlockState(), 3);
                }
            }
            for (int y = 0; y <= 3; y++) {
                for (int x = baseX - 1; x <= baseX + 10; x++) {
                    if (y > 0 || x < wallX) {
                        for (int z = -3; z <= 3; z++) {
                            if (x != wallX) {
                                level.setBlock(new BlockPos(x, baseY + y, baseZ + z),
                                        Blocks.AIR.defaultBlockState(), 2);
                            }
                        }
                    }
                }
            }
            log("NOCLIP wall x=" + wallX + " z=" + (baseZ - 3) + ".." + (baseZ + 3)
                    + " y=" + baseY + ".." + (baseY + 2));
        });
    }

    private static void driveX(Minecraft mc, double vx, double vy) {
        LocalPlayer player = mc.player;
        player.setDeltaMovement(vx, vy, player.getDeltaMovement().z);
    }

    // ---------------------------------------------------------------- step-up

    private static void buildStepLanes(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        stepLane1Z = baseZ + 4;
        stepLane15Z = baseZ + 6;
        stepLane2Z = baseZ + 8;
        server(mc, () -> {
            // clear the lane area first (also removes the noclip wall)
            for (int x = baseX + 4; x <= baseX + 9; x++) {
                for (int y = baseY; y <= baseY + 3; y++) {
                    for (int z = stepLane1Z - 2; z <= stepLane2Z + 2; z++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
            // 1.0-high ledge
            level.setBlock(new BlockPos(baseX + 4, baseY, stepLane1Z),
                    Blocks.STONE.defaultBlockState(), 3);
            // 1.5-high ledge: full block + bottom slab
            level.setBlock(new BlockPos(baseX + 4, baseY, stepLane15Z),
                    Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(new BlockPos(baseX + 4, baseY + 1, stepLane15Z),
                    Blocks.STONE_SLAB.defaultBlockState(), 3);
            // 2.0-high ledge
            level.setBlock(new BlockPos(baseX + 4, baseY, stepLane2Z),
                    Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(new BlockPos(baseX + 4, baseY + 1, stepLane2Z),
                    Blocks.STONE.defaultBlockState(), 3);
            log("STEP lanes 1.0 z=" + stepLane1Z + " 1.5 z=" + stepLane15Z
                    + " 2.0 z=" + stepLane2Z + " x=" + (baseX + 4));
        });
    }

    private static void applyStepHeight(Minecraft mc, double add) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.stepHeightAdd = add;
        config.save(mc);
        PhysicsTuning.applyNow(mc);
        log("PHYSICS applied step-height +" + fmt(add));
    }

    private static double stepHeight(Minecraft mc) {
        return value(mc, Attributes.STEP_HEIGHT);
    }

    // -------------------------------------------------------------- fast-place

    private static void buildFastPlace(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        fpX = baseX + 30;
        fpZ = baseZ + 16;
        fpTargetX = fpX;
        fpTargetZ = fpZ;
        server(mc, () -> {
            // The support is the arena floor block; the measured cell is the air
            // cell directly above it.
            level.setBlock(new BlockPos(fpX, baseY - 1, fpZ),
                    Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(new BlockPos(fpX, baseY, fpZ), Blocks.AIR.defaultBlockState(), 3);
            log("FASTPLACE support x=" + fpX + " z=" + fpZ + " targetY=" + baseY
                    + " floorY=" + (baseY - 1));
        });
    }

    private static void resetFastPlace(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level != null) {
            server(mc, () -> level.setBlock(new BlockPos(fpTargetX, baseY, fpTargetZ),
                    Blocks.AIR.defaultBlockState(), 3));
        }
        if (mc.level != null) {
            mc.level.setBlock(new BlockPos(fpTargetX, baseY, fpTargetZ),
                    Blocks.AIR.defaultBlockState(), 2);
        }
        mc.player.getInventory().clearContent();
    }

    /**
     * Counts one accepted placement and re-opens the target cell. Called once per
     * client tick; the server block is the authority, the client copy is cleared
     * too so the next ray/prediction sees a fresh air cell.
     */
    private static int clearPlacedTarget(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return 0;
        }
        BlockPos pos = new BlockPos(fpTargetX, baseY, fpTargetZ);
        boolean solid = !level.getBlockState(pos).isAir();
        if (solid) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }
        if (mc.level != null && !mc.level.getBlockState(pos).isAir()) {
            mc.level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
        }
        return solid ? 1 : 0;
    }

    private static void faceForward(Minecraft mc) {
        mc.player.setYRot(-90.0F);
        mc.player.setXRot(0.0F);
        mc.options.keyUp.setDown(true);
    }

    private static void stopForward(Minecraft mc) {
        mc.options.keyUp.setDown(false);
    }

    private static void releaseKeys(Minecraft mc) {
        mc.options.keyUse.setDown(false);
        mc.options.keyJump.setDown(false);
        mc.options.keyUp.setDown(false);
    }

    // -------------------------------------------------------------- auto-tool

    private static void buildAutoTool(Minecraft mc) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return;
        }
        atX = baseX + 2;
        atY = baseY + 1;
        atZ = baseZ + 12;
        server(mc, () -> {
            level.setBlock(new BlockPos(atX, atY, atZ), Blocks.STONE.defaultBlockState(), 3);
            log("AUTOTOOL block stone at " + atX + "," + atY + "," + atZ);
        });
    }

    private static void beginBreak(Minecraft mc) {
        if (mc.hitResult instanceof BlockHitResult hit) {
            mc.gameMode.startDestroyBlock(hit.getBlockPos(), hit.getDirection());
        }
    }

    private static void tickBreak(Minecraft mc) {
        if (mc.hitResult instanceof BlockHitResult hit) {
            mc.gameMode.continueDestroyBlock(hit.getBlockPos(), hit.getDirection());
        }
    }

    private static void stopBreak(Minecraft mc) {
        mc.gameMode.stopDestroyBlock();
    }

    private static int selectedSlot(Minecraft mc) {
        return mc.player.getInventory().getSelectedSlot();
    }

    private static void aimAt(Minecraft mc, double x, double y, double z) {
        Vec3 eye = mc.player.getEyePosition();
        double dx = x - eye.x;
        double dy = y - eye.y;
        double dz = z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
        mc.player.setYRot(yaw);
        mc.player.setXRot(pitch);
    }

    // ---------------------------------------------------------------- physics

    private static void applyFriction(Minecraft mc, double percent) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.frictionPercent = percent;
        config.save(mc);
        PhysicsTuning.applyNow(mc);
        log("PHYSICS applied friction " + fmt(percent) + "%");
    }

    private static void applyAirDrag(Minecraft mc, double percent) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.airDragPercent = percent;
        config.save(mc);
        PhysicsTuning.applyNow(mc);
        log("PHYSICS applied air-drag " + fmt(percent) + "%");
    }

    private static void applyJump(Minecraft mc, double add) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.jumpStrengthAdd = add;
        config.save(mc);
        PhysicsTuning.applyNow(mc);
        log("PHYSICS applied jump-strength +" + fmt(add));
    }

    private static void applyMaxFall(Minecraft mc, double speed) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.maxFallSpeed = speed;
        config.save(mc);
        PhysicsTuning.applyNow(mc);
        log("PHYSICS applied max-fall-speed " + fmt(speed));
    }

    private static void prepareMaxFall(Minecraft mc, boolean ruleOn) {
        ServerLevel level = serverLevel(mc);
        ServerPlayer player = serverPlayer(mc);
        if (level == null || player == null) {
            fail("no server player for the max-fall test");
            return;
        }
        // The drop is long enough to kill. no-fall-damage is already proven above
        // and cancels only the damage, not the velocity being measured, so it is
        // enabled for both the baseline and the capped run.
        RulesClient.engine(mc).setEnabled("no-fall-damage", true);
        server(mc, () -> {
            player.setHealth(player.getMaxHealth());
            player.fallDistance = 0.0;
            clearColumn(level, baseX + 20, baseZ + 20, baseY, baseY + 215);
            // A one-block water landing resets fall distance independently of the
            // no-fall rule, so a 200-block drop can never end the run with a death
            // screen (the velocity sample is complete long before the water).
            level.setBlock(new BlockPos(baseX + 20, baseY - 2, baseZ + 20),
                    Blocks.STONE.defaultBlockState(), 3);
            level.setBlock(new BlockPos(baseX + 20, baseY - 1, baseZ + 20),
                    Blocks.WATER.defaultBlockState(), 3);
            player.teleportTo(baseX + 20.5, baseY + 200.0, baseZ + 20.5);
        });
        log("MAXFALL " + (ruleOn ? "rule" : "baseline") + " drop from y="
                + fmt(baseY + 200.0) + " maxFallSpeed="
                + fmt(AutomationConfig.get(mc).maxFallSpeed));
    }

    /**
     * Resets every physics control and records what must be re-read. The server
     * half of the reset is queued onto the integrated-server thread, so the
     * confirmation is sampled a few ticks later by {@link #serviceRestore} rather
     * than in the same client tick (a same-tick read would race the queue).
     */
    private static void resetAndCheckRestore(Minecraft mc, String control, boolean fromStep) {
        PhysicsTuning.reset(mc);
        restoreControl = control + (fromStep ? "|step" : "");
        restoreTicks = 0;
        restorePending = true;
        log("RESTORE requested control=" + restoreControl);
    }

    private static void serviceRestore(Minecraft mc) {
        if (!restorePending) {
            return;
        }
        if (++restoreTicks < 6) {
            return;
        }
        restorePending = false;
        resGravityClient = value(mc, Attributes.GRAVITY);
        resFrictionClient = value(mc, Attributes.FRICTION_MODIFIER);
        resAirClient = value(mc, Attributes.AIR_DRAG_MODIFIER);
        resStepClient = value(mc, Attributes.STEP_HEIGHT);
        resJumpClient = value(mc, Attributes.JUMP_STRENGTH);
        resGravityServer = serverValue(mc, Attributes.GRAVITY);
        resFrictionServer = serverValue(mc, Attributes.FRICTION_MODIFIER);
        resAirServer = serverValue(mc, Attributes.AIR_DRAG_MODIFIER);
        resStepServer = serverValue(mc, Attributes.STEP_HEIGHT);
        resJumpServer = serverValue(mc, Attributes.JUMP_STRENGTH);
        resMaxFall = AutomationConfig.get(mc).maxFallSpeed;
        resClientEqualsServer = near(resGravityClient, resGravityServer, 1.0E-6)
                && near(resFrictionClient, resFrictionServer, 1.0E-6)
                && near(resAirClient, resAirServer, 1.0E-6)
                && near(resStepClient, resStepServer, 1.0E-6)
                && near(resJumpClient, resJumpServer, 1.0E-6);
        resVanilla = near(resGravityClient, VANILLA_GRAVITY, 1.0E-6)
                && near(resFrictionClient, VANILLA_FRICTION, 1.0E-6)
                && near(resAirClient, VANILLA_AIR_DRAG, 1.0E-6)
                && near(resStepClient, VANILLA_STEP_HEIGHT, 1.0E-6)
                && near(resJumpClient, VANILLA_JUMP_STRENGTH, 1.0E-6)
                && near(resMaxFall, VANILLA_MAX_FALL, 1.0E-6)
                && near(resGravityServer, VANILLA_GRAVITY, 1.0E-6)
                && near(resFrictionServer, VANILLA_FRICTION, 1.0E-6)
                && near(resAirServer, VANILLA_AIR_DRAG, 1.0E-6)
                && near(resStepServer, VANILLA_STEP_HEIGHT, 1.0E-6)
                && near(resJumpServer, VANILLA_JUMP_STRENGTH, 1.0E-6);
        log("RESTORE done control=" + restoreControl + " gravity=" + fmt(resGravityClient) + "/"
                + fmt(resGravityServer) + " friction=" + fmt(resFrictionClient) + "/"
                + fmt(resFrictionServer) + " airDrag=" + fmt(resAirClient) + "/"
                + fmt(resAirServer) + " step=" + fmt(resStepClient) + "/"
                + fmt(resStepServer) + " jump=" + fmt(resJumpClient) + "/"
                + fmt(resJumpServer) + " maxFall=" + fmt(resMaxFall)
                + " clientEqServer=" + resClientEqualsServer + " vanilla=" + resVanilla);
        if (restoreControl.startsWith("step-height")) {
            stepRestoreClientEqualsServer = resClientEqualsServer ? 1 : 0;
            stepRestoreVanilla = resVanilla ? 1 : 0;
        } else if (restoreControl.startsWith("friction")) {
            frRestoreClientEqualsServer = resClientEqualsServer ? 1 : 0;
            frRestoreVanilla = resVanilla ? 1 : 0;
        } else if (restoreControl.startsWith("air-drag")) {
            adRestoreClientEqualsServer = resClientEqualsServer ? 1 : 0;
            adRestoreVanilla = resVanilla ? 1 : 0;
        } else if (restoreControl.startsWith("jump-strength")) {
            jpRestoreClientEqualsServer = resClientEqualsServer ? 1 : 0;
            jpRestoreVanilla = resVanilla ? 1 : 0;
        } else if (restoreControl.startsWith("max-fall-speed")) {
            mfRestoreVanilla = resVanilla ? 1 : 0;
        }
    }

    private static double value(Minecraft mc, Holder<Attribute> attribute) {
        return PhysicsTuning.effective(mc, attribute);
    }

    private static double serverValue(Minecraft mc, Holder<Attribute> attribute) {
        return PhysicsTuning.effectiveServer(mc, attribute);
    }

    private static boolean near(double a, double b, double tolerance) {
        return Double.isFinite(a) && Double.isFinite(b) && Math.abs(a - b) <= tolerance;
    }

    // ---------------------------------------------------------------- helpers

    private static void give(Minecraft mc, int slot, net.minecraft.world.item.Item item, int count) {
        mc.player.getInventory().setItem(slot, new ItemStack(item, count));
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.getInventory().setItem(slot, new ItemStack(item, count));
            }
        });
    }

    private static int countColumn(Minecraft mc, int x, int z, int y0, int y1) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return -1;
        }
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            return -1;
        }
        int count = 0;
        for (int y = y0; y <= y1; y++) {
            if (!level.getBlockState(new BlockPos(x, y, z)).isAir()) {
                count++;
            }
        }
        return count;
    }

    private static int countItemServer(Minecraft mc, String itemId) {
        ServerPlayer player = serverPlayer(mc);
        if (player == null) {
            return -1;
        }
        int count = 0;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            if (String.valueOf(net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(stack.getItem())).equals(itemId)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static double sampleServerX(Minecraft mc) {
        ServerPlayer player = serverPlayer(mc);
        return player == null ? Double.NaN : player.getX();
    }

    private static double sampleServerY(Minecraft mc) {
        ServerPlayer player = serverPlayer(mc);
        return player == null ? Double.NaN : player.getY();
    }

    private static void teleport(Minecraft mc, double x, double y, double z) {
        server(mc, () -> {
            ServerPlayer player = serverPlayer(mc);
            if (player != null) {
                player.fallDistance = 0.0;
                player.setDeltaMovement(Vec3.ZERO);
                player.teleportTo(x, y, z);
            }
        });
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

    private static String stateName(Minecraft mc, int x, int y, int z) {
        if (mc.level == null) {
            return "?";
        }
        BlockState state = mc.level.getBlockState(new BlockPos(x, y, z));
        return String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    private static String hitName(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit) {
            return "block " + blockHit.getBlockPos().toShortString();
        }
        return hit == null ? "null" : hit.getType().name();
    }

    // ---------------------------------------------------------------- results

    private static boolean noFallProven() {
        boolean serverPath = nfOnClasses.contains("net.minecraft.server.level.ServerPlayer")
                && nfOnCancelled > 0;
        return nfOffHealthAfter < nfOffHealthBefore - 1.0
                && nfOffServerHealthAfter < nfOffHealthBefore - 1.0
                && nfOnHealthAfter > nfOffHealthAfter
                && Math.abs(nfOnHealthAfter - nfOnHealthBefore) < 1.0
                && serverPath;
    }

    private static boolean noclipProven() {
        // The local body's centre crosses the wall's near plane with the rule on
        // and stops before it with the rule off. The server correction is
        // reported separately (noclipServerCorrected) rather than hidden here.
        return noclipOffMaxX < wallX - 0.1
                && noclipOnMaxX > wallX
                && Math.abs(noclipOnServerX - noclipOnMaxX) < 1.5;
    }

    private static boolean noclipServerCorrected() {
        return noclipOnMaxY - noclipOffMaxY > 1.0;
    }

    private static boolean stepUpProven() {
        double off = stepOffMaxY - stepOffStartY;
        double rule = ruleStepMaxY - ruleStepStartY;
        return off < 0.2 && rule > 0.9 && rule < 1.2;
    }

    private static boolean fastPlaceProven() {
        return fpOffBlocks >= 5 && fpOnBlocks > fpOffBlocks + 5;
    }

    private static boolean autoToolProven() {
        return atOffSlotStart == 0 && atOffSlotEnd == 0
                && atOnSlotEnd == 4 && atOnSlotStart == 0;
    }

    private static boolean rulesProven() {
        return noFallProven() && noclipProven() && stepUpProven()
                && fastPlaceProven() && autoToolProven();
    }

    private static boolean physicsProven() {
        return frOnDistance > frOffDistance + 0.2
                && near(frClientValue, 0.5, 0.01) && near(frServerValue, 0.5, 0.01)
                && frRestoreClientEqualsServer == 1 && frRestoreVanilla == 1
                && adOnDistance > adOffDistance + 0.2
                && near(adClientValue, 0.5, 0.01) && near(adServerValue, 0.5, 0.01)
                && adRestoreClientEqualsServer == 1 && adRestoreVanilla == 1
                && stepOn1MaxY - stepOn1StartY > 0.9
                && stepOn1MaxY - stepOn1StartY < 1.2
                && stepOn15MaxY - stepOn15StartY > 1.3
                && stepOn2MaxY - stepOn2StartY < 0.2
                && near(stepClientValue, 1.5, 0.01)
                && near(stepServerValue, 1.5, 0.01)
                && stepAppliedClientEqualsServer
                && stepRestoreClientEqualsServer == 1 && stepRestoreVanilla == 1
                && jpOnApex > jpOffApex * 1.4
                && near(jpClientValue, 0.84, 0.01) && near(jpServerValue, 0.84, 0.01)
                && jpRestoreClientEqualsServer == 1 && jpRestoreVanilla == 1
                && mfOnMaxDownMove < mfOffMaxDownMove - 1.0
                && mfOnMaxDownMove < 1.5
                && mfRestoreVanilla == 1;
    }

    private static void writeReports(Minecraft mc) {
        Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("gaps");
        try {
            Files.createDirectories(directory);
        } catch (Exception failure) {
            log("REPORT-DIR-FAILED " + failure);
            return;
        }
        RulesReport rules = new RulesReport();
        rules.proven = rulesProven();
        rules.noFallProven = noFallProven();
        rules.noclipProven = noclipProven();
        rules.stepUpProven = stepUpProven();
        rules.fastPlaceProven = fastPlaceProven();
        rules.autoToolProven = autoToolProven();
        rules.noFallBaselineHealthBefore = nfOffHealthBefore;
        rules.noFallBaselineHealthAfter = nfOffHealthAfter;
        rules.noFallBaselineServerHealthAfter = nfOffServerHealthAfter;
        rules.noFallBaselineDistance = nfOffDistance;
        rules.noFallBaselineEventDistance = nfOffEventDistance;
        rules.noFallBaselineEvents = nfOffEvents;
        rules.noFallBaselineCancelled = nfOffCancelled;
        rules.noFallBaselineEventClasses = nfOffClasses;
        rules.noFallRuleHealthBefore = nfOnHealthBefore;
        rules.noFallRuleHealthAfter = nfOnHealthAfter;
        rules.noFallRuleServerHealthAfter = nfOnServerHealthAfter;
        rules.noFallRuleDistance = nfOnDistance;
        rules.noFallRuleEventDistance = nfOnEventDistance;
        rules.noFallRuleEvents = nfOnEvents;
        rules.noFallRuleCancelled = nfOnCancelled;
        rules.noFallRuleEventClasses = nfOnClasses;
        rules.noclipWallPlaneX = wallX;
        rules.noclipOffMaxX = noclipOffMaxX;
        rules.noclipOffFinalX = noclipOffFinalX;
        rules.noclipOffServerX = noclipOffServerX;
        rules.noclipOnMaxX = noclipOnMaxX;
        rules.noclipOnFinalX = noclipOnFinalX;
        rules.noclipOnServerX = noclipOnServerX;
        rules.noclipOffMaxY = noclipOffMaxY;
        rules.noclipOnMaxY = noclipOnMaxY;
        rules.noclipServerCorrected = noclipServerCorrected();
        rules.stepOffStartY = stepOffStartY;
        rules.stepOffMaxY = stepOffMaxY;
        rules.stepOn1StartY = stepOn1StartY;
        rules.stepOn1MaxY = stepOn1MaxY;
        rules.stepOn15StartY = stepOn15StartY;
        rules.stepOn15MaxY = stepOn15MaxY;
        rules.stepOn2StartY = stepOn2StartY;
        rules.stepOn2MaxY = stepOn2MaxY;
        rules.stepRuleClimb = ruleStepMaxY - ruleStepStartY;
        rules.stepRuleStartY = ruleStepStartY;
        rules.stepRuleMaxY = ruleStepMaxY;
        rules.fastPlaceOffBlocks = fpOffBlocks;
        rules.fastPlaceOnBlocks = fpOnBlocks;
        rules.fastPlaceOffItemsBefore = fpOffItemsBefore;
        rules.fastPlaceOffItemsAfter = fpOffItemsAfter;
        rules.fastPlaceOnItemsBefore = fpOnItemsBefore;
        rules.fastPlaceOnItemsAfter = fpOnItemsAfter;
        rules.fastPlaceOffStartY = fpOffStartY;
        rules.fastPlaceOffFinalY = fpOffFinalY;
        rules.fastPlaceOnStartY = fpOnStartY;
        rules.fastPlaceOnFinalY = fpOnFinalY;
        rules.autoToolBlock = atBlockState;
        rules.autoToolOffSlotStart = atOffSlotStart;
        rules.autoToolOffSlotEnd = atOffSlotEnd;
        rules.autoToolOnSlotStart = atOnSlotStart;
        rules.autoToolOnSlotEnd = atOnSlotEnd;
        rules.autoToolOffDestroying = atOffDestroying;
        rules.autoToolOnDestroying = atOnDestroying;
        rules.note = "Measured in singleplayer (integrated server) on a real NeoForge 26.2"
                + " client. no-fall-damage: the LivingFallEvent diagnostics record the entity"
                + " class the handler saw; the report says whether the integrated-server"
                + " ServerPlayer event was cancelled (client-side cancel reaching the server"
                + " damage path) or only a client event was seen. A remote server is not"
                + " simulated.";

        PhysicsReport physics = new PhysicsReport();
        physics.proven = physicsProven();
        physics.frictionOffDistance = frOffDistance;
        physics.frictionOnDistance = frOnDistance;
        physics.frictionOffTicks = (int) frOffTicks;
        physics.frictionOnTicks = (int) frOnTicks;
        physics.frictionClientModifier = frClientValue;
        physics.frictionServerModifier = frServerValue;
        physics.frictionRestoreClientEqualsServer = frRestoreClientEqualsServer == 1;
        physics.frictionRestoreVanilla = frRestoreVanilla == 1;
        physics.airDragOffDistance = adOffDistance;
        physics.airDragOnDistance = adOnDistance;
        physics.airDragClientModifier = adClientValue;
        physics.airDragServerModifier = adServerValue;
        physics.airDragRestoreClientEqualsServer = adRestoreClientEqualsServer == 1;
        physics.airDragRestoreVanilla = adRestoreVanilla == 1;
        physics.stepOffClimb = stepOffMaxY - stepOffStartY;
        physics.stepOn1Climb = stepOn1MaxY - stepOn1StartY;
        physics.stepOn15Climb = stepOn15MaxY - stepOn15StartY;
        physics.stepOn2Climb = stepOn2MaxY - stepOn2StartY;
        physics.stepClientValue = stepClientValue;
        physics.stepServerValue = stepServerValue;
        physics.stepAppliedClientEqualsServer = stepAppliedClientEqualsServer;
        physics.stepRestoreClientEqualsServer = stepRestoreClientEqualsServer == 1;
        physics.stepRestoreVanilla = stepRestoreVanilla == 1;
        physics.jumpOffApex = jpOffApex;
        physics.jumpOnApex = jpOnApex;
        physics.jumpClientValue = jpClientValue;
        physics.jumpServerValue = jpServerValue;
        physics.jumpRestoreClientEqualsServer = jpRestoreClientEqualsServer == 1;
        physics.jumpRestoreVanilla = jpRestoreVanilla == 1;
        physics.maxFallOffMaxDownDelta = mfOffMaxDownDelta;
        physics.maxFallOffMaxDownMove = mfOffMaxDownMove;
        physics.maxFallOffTicks = mfOffTicks;
        physics.maxFallOffServerFall = mfOffServerStartY - mfOffServerEndY;
        physics.maxFallOnMaxDownDelta = mfOnMaxDownDelta;
        physics.maxFallOnMaxDownMove = mfOnMaxDownMove;
        physics.maxFallOnTicks = mfOnTicks;
        physics.maxFallOnServerFall = mfOnServerStartY - mfOnServerEndY;
        physics.maxFallConfigOn = 1.0;
        physics.maxFallRestoreVanilla = mfRestoreVanilla == 1;
        physics.restoreGravityClient = resGravityClient;
        physics.restoreGravityServer = resGravityServer;
        physics.restoreFrictionClient = resFrictionClient;
        physics.restoreFrictionServer = resFrictionServer;
        physics.restoreAirDragClient = resAirClient;
        physics.restoreAirDragServer = resAirServer;
        physics.restoreStepClient = resStepClient;
        physics.restoreStepServer = resStepServer;
        physics.restoreJumpClient = resJumpClient;
        physics.restoreJumpServer = resJumpServer;
        physics.restoreMaxFall = resMaxFall;
        physics.note = "Measured in singleplayer (integrated server). Each control is applied as"
                + " a real attribute modifier on the client and integrated-server player, then"
                + " reset; the effective value is read before and after. max-fall-speed has no"
                + " vanilla attribute: it is a per-tick clamp of the local player's downward"
                + " velocity, so its server column is the observed server body, not a server"
                + " attribute. A remote server is not simulated.";

        writeJson(directory.resolve("rules-gaps.json"), rules);
        writeJson(directory.resolve("physics-gaps.json"), physics);
        log("WROTE " + directory.resolve("rules-gaps.json").toAbsolutePath());
        log("WROTE " + directory.resolve("physics-gaps.json").toAbsolutePath());
    }

    private static void writeJson(Path path, Object value) {
        try {
            Files.writeString(path, new GsonBuilder().setPrettyPrinting().create().toJson(value),
                    StandardCharsets.UTF_8);
        } catch (Exception failure) {
            log("REPORT-FAILED " + path + ": " + failure);
        }
    }

    private static void openScreenAndScreenshot(Minecraft mc) {
        try {
            RulesScreen screen = new RulesScreen(RulesClient.engine(mc));
            mc.gui.setScreen(screen);
            screen.selectForEvidence("no-fall-damage");
        } catch (Throwable failure) {
            log("SCREENSHOT screen failed: " + failure);
        }
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("gaps");
            Files.createDirectories(directory);
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(directory.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + label + " -> " + message.getString()));
            log("SCREENSHOT requested " + directory.resolve(name).toAbsolutePath());
        } catch (Throwable failure) {
            log("SCREENSHOT-FAILED " + label + ": " + failure);
        }
    }

    private static void fail(String reason) {
        failure = reason;
        log("FAIL reason=" + reason);
        log("DONE proven=false");
        phase = Phase.FAILED;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    private static void log(String message) {
        System.out.println("[ToolkitGapsProof] " + message);
        System.out.flush();
    }

    /** Public fields so Gson writes a readable artifact. */
    public static final class RulesReport {
        public boolean proven;
        public boolean noFallProven;
        public boolean noclipProven;
        public boolean stepUpProven;
        public boolean fastPlaceProven;
        public boolean autoToolProven;
        public double noFallBaselineHealthBefore;
        public double noFallBaselineHealthAfter;
        public double noFallBaselineServerHealthAfter;
        public double noFallBaselineDistance;
        public double noFallBaselineEventDistance;
        public int noFallBaselineEvents;
        public int noFallBaselineCancelled;
        public String noFallBaselineEventClasses = "";
        public double noFallRuleHealthBefore;
        public double noFallRuleHealthAfter;
        public double noFallRuleServerHealthAfter;
        public double noFallRuleDistance;
        public double noFallRuleEventDistance;
        public int noFallRuleEvents;
        public int noFallRuleCancelled;
        public String noFallRuleEventClasses = "";
        public int noclipWallPlaneX;
        public double noclipOffMaxX;
        public double noclipOffFinalX;
        public double noclipOffServerX;
        public double noclipOnMaxX;
        public double noclipOnFinalX;
        public double noclipOnServerX;
        public double noclipOffMaxY;
        public double noclipOnMaxY;
        public boolean noclipServerCorrected;
        public double stepOffStartY;
        public double stepOffMaxY;
        public double stepOn1StartY;
        public double stepOn1MaxY;
        public double stepOn15StartY;
        public double stepOn15MaxY;
        public double stepOn2StartY;
        public double stepOn2MaxY;
        public double stepRuleStartY;
        public double stepRuleMaxY;
        public double stepRuleClimb;
        public int fastPlaceOffBlocks;
        public int fastPlaceOnBlocks;
        public int fastPlaceOffItemsBefore;
        public int fastPlaceOffItemsAfter;
        public int fastPlaceOnItemsBefore;
        public int fastPlaceOnItemsAfter;
        public double fastPlaceOffStartY;
        public double fastPlaceOffFinalY;
        public double fastPlaceOnStartY;
        public double fastPlaceOnFinalY;
        public String autoToolBlock = "";
        public int autoToolOffSlotStart;
        public int autoToolOffSlotEnd;
        public int autoToolOnSlotStart;
        public int autoToolOnSlotEnd;
        public boolean autoToolOffDestroying;
        public boolean autoToolOnDestroying;
        public String note = "";
    }

    /** Public fields so Gson writes a readable artifact. */
    public static final class PhysicsReport {
        public boolean proven;
        public double frictionOffDistance;
        public double frictionOnDistance;
        public int frictionOffTicks;
        public int frictionOnTicks;
        public double frictionClientModifier;
        public double frictionServerModifier;
        public boolean frictionRestoreClientEqualsServer;
        public boolean frictionRestoreVanilla;
        public double airDragOffDistance;
        public double airDragOnDistance;
        public double airDragClientModifier;
        public double airDragServerModifier;
        public boolean airDragRestoreClientEqualsServer;
        public boolean airDragRestoreVanilla;
        public double stepOffClimb;
        public double stepOn1Climb;
        public double stepOn15Climb;
        public double stepOn2Climb;
        public double stepClientValue;
        public double stepServerValue;
        public boolean stepAppliedClientEqualsServer;
        public boolean stepRestoreClientEqualsServer;
        public boolean stepRestoreVanilla;
        public double jumpOffApex;
        public double jumpOnApex;
        public double jumpClientValue;
        public double jumpServerValue;
        public boolean jumpRestoreClientEqualsServer;
        public boolean jumpRestoreVanilla;
        public double maxFallOffMaxDownDelta;
        public double maxFallOffMaxDownMove;
        public int maxFallOffTicks;
        public double maxFallOffServerFall;
        public double maxFallOnMaxDownDelta;
        public double maxFallOnMaxDownMove;
        public int maxFallOnTicks;
        public double maxFallOnServerFall;
        public double maxFallConfigOn;
        public boolean maxFallRestoreVanilla;
        public double restoreGravityClient;
        public double restoreGravityServer;
        public double restoreFrictionClient;
        public double restoreFrictionServer;
        public double restoreAirDragClient;
        public double restoreAirDragServer;
        public double restoreStepClient;
        public double restoreStepServer;
        public double restoreJumpClient;
        public double restoreJumpServer;
        public double restoreMaxFall;
        public String note = "";
    }
}
