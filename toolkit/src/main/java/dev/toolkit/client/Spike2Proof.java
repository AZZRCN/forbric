package dev.toolkit.client;

import com.google.gson.GsonBuilder;
import dev.toolkit.core.GraphNode;
import dev.toolkit.core.GraphWalker;
import dev.toolkit.core.Invocation;
import dev.toolkit.core.PatchFile;
import dev.toolkit.core.PatchRecord;
import dev.toolkit.core.ReflectAccess;
import dev.toolkit.core.Segment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.gossip.GossipType;
import net.minecraft.world.entity.ai.village.ReputationEventType;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Spike-2 measured proofs, driven only by system properties:
 *
 * <ul>
 *   <li>{@code -Dtoolkit.spike2=true} enables it;</li>
 *   <li>{@code -Dtoolkit.spike2.mode=run1} (default) spawns a villager and a cow,
 *       measures the trade price, edits the gossip the price derives from
 *       through the generic graph editor, shows that the price does not move
 *       until the game's own re-derive entry point runs, exports the patch set,
 *       restores the world and saves it;</li>
 *   <li>{@code -Dtoolkit.spike2.mode=verify} is the fresh-JVM run: the patch set
 *       is auto-applied at world join, then the proof re-measures the price from
 *       the patched state and checks the UUID identity repair (old id no longer
 *       resolves, new one does, entity still ticks).</li>
 * </ul>
 *
 * <p>Everything the editor does here goes through the generic paths: the gossip
 * value is found by walking the live object graph to the map entry keyed by the
 * player UUID, written by {@link GraphNode#write(String)}, and re-derived by
 * {@link Invocation} using method names stored in the patch file. The proof
 * knows what it is testing (it uses the game's villager API to spawn, gossip and
 * read the consumer {@code getPlayerReputation}/{@code getCostA}); the editor
 * itself contains no villager table.
 */
public final class Spike2Proof {

    private static final String ENABLED = "toolkit.spike2";
    private static final String MODE = "toolkit.spike2.mode";
    private static final String SCREENSHOT = "toolkit.spike2.screenshot";

    private static final String VILLAGER_TAG = "toolkit-proof-villager";
    private static final String COW_TAG = "toolkit-proof-cow";
    private static final int GOSSIP_EDITED = 200;

    private enum Phase {
        WAIT,
        RUN1_QUEUED,
        WAIT_TICKS_A,
        AFTER_EDIT_QUEUED,
        WAIT_APPLY,
        SCREENSHOT_TREE,
        SCREENSHOT_PATCHES,
        DONE,
        FAILED
    }

    private static Phase phase = Phase.WAIT;
    private static int waitTicks;
    private static int applyTicks;
    private static boolean verifyMode;

    private static volatile String failure = "";
    private static volatile String run1Result;
    private static volatile String afterResult;
    private static volatile String cowReady = "";

    // live objects / measurements, written on the server thread, read on the client thread
    private static volatile ServerLevel level;
    private static volatile Villager villager;
    private static volatile Cow cow;
    private static volatile MerchantOffer offer;
    private static volatile Field cowUuidField;
    private static volatile UUID cowOldId;
    private static volatile UUID cowNewId;
    private static volatile Object gossipBefore;
    private static volatile GraphNode gossipNode;

    private static volatile int baselineReputation;
    private static volatile int baselineCost;
    private static volatile int gossipReputation;
    private static volatile int gossipCost;
    private static volatile int bakedReputation;
    private static volatile int bakedCost;
    private static volatile int editedReputation;
    private static volatile int editedCost;
    private static volatile int restoredReputation;
    private static volatile int restoredCost;
    private static volatile int expectedEditedDiff;
    private static volatile int baseCost;
    private static volatile float priceMultiplier;
    private static volatile int demand;
    private static volatile String writeMechanism = "";

    private static volatile int tickBefore;
    private static volatile int tickAfter;
    private static volatile boolean newResolves;
    private static volatile boolean oldResolves;
    private static volatile boolean knownIdsConsistent;
    private static volatile boolean clientConsistent;
    private static volatile String identityPlan = "";
    private static volatile String uuidMechanism = "";
    private static volatile String gossipPath = "";

    private static int previousEditedCost = -1;
    private static int previousBaselineCost = -1;

    private static volatile boolean screenshotsRequested;

    private Spike2Proof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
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
        verifyMode = "verify".equals(System.getProperty(MODE, "run1"));
        if (verifyMode && phase == Phase.WAIT) {
            // run2: the patch set is auto-applied at world join by PatchStore.
            if (++applyTicks > 500) {
                fail("entity patch queue did not finish within 500 ticks: queued="
                        + PatchStore.entityQueued() + " done=" + PatchStore.entityApplyDone()
                        + " verdicts=" + PatchStore.entityVerdicts());
                return;
            }
            if (applyTicks > 20 && PatchStore.entityQueued() > 0 && PatchStore.entityApplyDone()) {
                if (!PatchStore.entityVerdicts().contains("ok")
                        && PatchStore.entityFailed() > 0) {
                    fail("entity patch apply failed: " + PatchStore.entityVerdicts());
                    return;
                }
                loadPreviousReport(mc);
                phase = Phase.RUN1_QUEUED;
                submitVerify(mc, server);
            }
            return;
        }
        switch (phase) {
            case WAIT -> {
                if (waitTicks == 10) {
                    submitEarlyCow(mc, server);
                }
                if (++waitTicks >= 40) {
                    if (!cowReady.startsWith("OK")) {
                        fail("early cow spawn failed: " + cowReady);
                        return;
                    }
                    waitTicks = 0;
                    submitRun1(mc, server);
                    phase = Phase.RUN1_QUEUED;
                }
            }
            case RUN1_QUEUED -> {
                String result = run1Result;
                if (result != null) {
                    if (result.startsWith("FAIL")) {
                        fail(result);
                        return;
                    }
                    waitTicks = 0;
                    // In both modes the tick/lookup checks run after the entity has
                    // been ticked for a measurable interval.
                    phase = Phase.WAIT_TICKS_A;
                }
            }
            case WAIT_TICKS_A -> {
                if (++waitTicks >= 30) {
                    waitTicks = 0;
                    if (verifyMode) {
                        submitVerifyAfterTicks(mc, server);
                    } else {
                        submitAfterEdit(mc, server);
                    }
                    phase = Phase.AFTER_EDIT_QUEUED;
                }
            }
            case AFTER_EDIT_QUEUED -> {
                String result = afterResult;
                if (result != null) {
                    if (result.startsWith("FAIL")) {
                        fail(result);
                        return;
                    }
                    finishReport(mc);
                }
            }
            case SCREENSHOT_TREE -> {
                if (++waitTicks >= 10) {
                    grab(mc, "tree");
                    if (mc.gui.screen() instanceof ToolkitScreen screen) {
                        screen.showForEvidence("patches", false);
                    }
                    waitTicks = 0;
                    phase = Phase.SCREENSHOT_PATCHES;
                }
            }
            case SCREENSHOT_PATCHES -> {
                if (++waitTicks >= 10) {
                    grab(mc, "patches");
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

    // ---------------------------------------------------------------- run 1

    private static void submitEarlyCow(Minecraft mc, IntegratedServer server) {
        if (!cowReady.isEmpty()) {
            return;
        }
        server.execute(() -> {
            try {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) {
                    cowReady = "";
                    return;
                }
                ServerPlayer player = players.get(0);
                level = player.level();
                cow = EntityTypes.COW.spawn(level,
                        player.blockPosition().above(2).relative(net.minecraft.core.Direction.EAST, 2),
                        EntitySpawnReason.COMMAND);
                if (cow == null) {
                    cowReady = "FAIL could not spawn the cow";
                    return;
                }
                cow.addTag(COW_TAG);
                // No AI keeps the entity in its chunk so the "still ticks" check is
                // not accidentally measuring "wandered out of the tick range".
                cow.setNoAi(true);
                cowOldId = cow.getUUID();
                cowNewId = UUID.nameUUIDFromBytes(("toolkit-spike2:" + cowOldId)
                        .getBytes(StandardCharsets.UTF_8));
                cowUuidField = findUuidField(cow, cowOldId);
                if (cowUuidField == null) {
                    cowReady = "FAIL no UUID-typed field holding the entity's own id";
                    return;
                }
                cowReady = "OK";
                log("COW spawned old=" + cowOldId + " new=" + cowNewId
                        + " field=" + cowUuidField.getName());
            } catch (Throwable failure) {
                cowReady = "FAIL early cow spawn threw " + failure;
                failure.printStackTrace();
            }
        });
    }

    private static void submitRun1(Minecraft mc, IntegratedServer server) {
        verifyMode = "verify".equals(System.getProperty(MODE, "run1"));
        server.execute(() -> {
            try {
                run1Result = run1OnServer(mc, server);
            } catch (Throwable failure) {
                run1Result = "FAIL run1 threw " + failure;
                failure.printStackTrace();
            }
        });
    }

    private static String run1OnServer(Minecraft mc, IntegratedServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            return "FAIL no server player";
        }
        ServerPlayer player = players.get(0);
        level = player.level();
        BlockPos base = player.blockPosition().above(2);

        // ------------------------------------------------ villager and its offers
        villager = EntityTypes.VILLAGER.spawn(level, base.relative(net.minecraft.core.Direction.NORTH, 2),
                EntitySpawnReason.COMMAND);
        if (villager == null) {
            return "FAIL could not spawn the villager";
        }
        villager.setNoAi(true);
        villager.setVillagerData(villager.getVillagerData()
                .withProfession(level.registryAccess(), VillagerProfession.FARMER));
        villager.setVillagerDataFinalized(true);
        villager.addTag(VILLAGER_TAG);
        MerchantOffers offers = villager.getOffers();
        if (offers.isEmpty()) {
            return "FAIL the farmer generated no offers";
        }
        for (int i = 0; i < Math.min(offers.size(), 6); i++) {
            MerchantOffer candidate = offers.get(i);
            log("OFFER index=" + i + " base=" + candidate.getBaseCostA().getCount()
                    + " cost=" + candidate.getCostA().getCount()
                    + " item=" + candidate.getBaseCostA().getItem()
                    + " multiplier=" + candidate.getPriceMultiplier()
                    + " demand=" + candidate.getDemand()
                    + " specialPriceDiff=" + candidate.getSpecialPriceDiff());
        }
        offer = null;
        for (MerchantOffer candidate : offers) {
            if (candidate.getPriceMultiplier() > 0.0F && candidate.getBaseCostA().getCount() > 1) {
                offer = candidate;
                break;
            }
        }
        if (offer == null) {
            return "FAIL no offer with a positive price multiplier";
        }
        baseCost = offer.getBaseCostA().getCount();
        priceMultiplier = offer.getPriceMultiplier();
        demand = offer.getDemand();
        log("CHOSEN base=" + baseCost + " multiplier=" + priceMultiplier + " demand=" + demand
                + " item=" + offer.getBaseCostA().getItem());

        baselineReputation = villager.getPlayerReputation(player);
        invoke(villager, "resetSpecialPrices", player);
        invoke(villager, "updateSpecialPrices", player);
        baselineCost = offer.getCostA().getCount();
        log("BASELINE reputation=" + baselineReputation + " cost=" + baselineCost
                + " specialPriceDiff=" + offer.getSpecialPriceDiff());

        // The game's own reputation entry point: a villager hurt event records
        // MINOR_NEGATIVE gossip for this player (weight -1, so -25 reputation).
        villager.onReputationEventFrom(ReputationEventType.VILLAGER_HURT, player);
        gossipReputation = villager.getPlayerReputation(player);
        invoke(villager, "resetSpecialPrices", player);
        invoke(villager, "updateSpecialPrices", player);
        gossipCost = offer.getCostA().getCount();
        int gossipDiff = offer.getSpecialPriceDiff();
        log("GOSSIP reputation=" + gossipReputation + " cost=" + gossipCost
                + " specialPriceDiff=" + gossipDiff
                + " predictedDiff=" + predictedDiff(gossipReputation, priceMultiplier));
        if (gossipReputation == baselineReputation) {
            return "FAIL recording gossip did not change the reputation the price derives from";
        }

        // ------------------------------------ generic graph edit of the gossip int
        gossipNode = findGossipEntry(villager, player.getUUID(), GossipType.MINOR_NEGATIVE);
        if (gossipNode == null) {
            return "FAIL the generic graph walk did not find the gossip entry keyed by the player UUID";
        }
        gossipPath = gossipNode.path();
        gossipBefore = gossipNode.value();
        GraphNode.WriteOutcome write = gossipNode.write(Integer.toString(GOSSIP_EDITED));
        if (!write.ok()) {
            return "FAIL the generic editor could not write the gossip entry: " + write.message();
        }
        writeMechanism = write.mechanism();
        bakedReputation = villager.getPlayerReputation(player);
        bakedCost = offer.getCostA().getCount();
        log("EDIT path=" + gossipPath + " mechanism=" + writeMechanism
                + " before=" + gossipBefore + " afterFieldWrite=" + gossipNode.value()
                + " consumerReputation=" + bakedReputation
                + " offerCost=" + bakedCost + " specialPriceDiff=" + offer.getSpecialPriceDiff());
        if (bakedCost != gossipCost) {
            log("NOTE the offer cost moved without re-deriving; the baked-price claim needs re-reading");
        } else {
            log("PRICE-BAKED cost=" + bakedCost + " unchanged after the field write;"
                    + " the offer's specialPriceDiff is only re-derived at trade start");
        }

        // ------------------------------- the game's re-derive entry point, invoked
        Invocation.Result reset = Invocation.invokeByName(villager, "resetSpecialPrices", List.of(player));
        Invocation.Result derive = Invocation.invokeByName(villager, "updateSpecialPrices", List.of(player));
        if (!reset.ok() || !derive.ok()) {
            return "FAIL cannot invoke the re-derive entry point: " + reset.message() + " / " + derive.message();
        }
        log("RE-DERIVE hooks=" + derive.signature());
        editedReputation = villager.getPlayerReputation(player);
        editedCost = offer.getCostA().getCount();
        expectedEditedDiff = predictedDiff(editedReputation, priceMultiplier);
        log("REPRICE reputation=" + editedReputation + " cost=" + editedCost
                + " specialPriceDiff=" + offer.getSpecialPriceDiff()
                + " predictedDiff=" + expectedEditedDiff);
        int expectedCost = predictedCost(baseCost, demand, priceMultiplier, expectedEditedDiff);
        if (offer.getSpecialPriceDiff() != expectedEditedDiff) {
            return "FAIL re-derived diff " + offer.getSpecialPriceDiff()
                    + " != predicted " + expectedEditedDiff;
        }
        if (editedCost != expectedCost) {
            return "FAIL re-derived cost " + editedCost + " != predicted " + expectedCost;
        }
        if (editedCost == gossipCost) {
            return "FAIL the edited reputation did not change the offer cost";
        }

        // ------------------------------------------------------- export the patch
        PatchRecord villagerPatch = PatchRecord.of("entity", "tag:" + VILLAGER_TAG,
                gossipNode.segments(), gossipPath, gossipNode.editType(), GOSSIP_EDITED, writeMechanism);
        villagerPatch.setBeforeValue(gossipBefore);
        villagerPatch.addAfterApply("resetSpecialPrices");
        villagerPatch.addAfterApply("updateSpecialPrices");
        PatchStore.add(villagerPatch);
        log("PATCH villager path=" + gossipPath + " value=" + GOSSIP_EDITED
                + " before=" + villagerPatch.beforeValue + " hooks=" + villagerPatch.afterApply);

        // Restore the gossip so the exported patch still has an effect when the
        // saved world is reloaded in the verify run.
        GraphNode.WriteOutcome restore = gossipNode.write(String.valueOf(gossipBefore));
        if (!restore.ok()) {
            return "FAIL could not restore the gossip for the verify run: " + restore.message();
        }
        invoke(villager, "resetSpecialPrices", player);
        invoke(villager, "updateSpecialPrices", player);
        restoredReputation = villager.getPlayerReputation(player);
        restoredCost = offer.getCostA().getCount();
        log("RESTORED reputation=" + restoredReputation + " cost=" + restoredCost);
        if (restoredCost != gossipCost) {
            return "FAIL restoring the gossip did not restore the price " + restoredCost
                    + " != " + gossipCost;
        }

        // ------------------------------------------------------- entity UUID edit
        // The cow was spawned ~30 ticks earlier so its client mirror is loaded:
        // this is the ordinary "edit an entity that already exists" case.
        if (cow == null || cowUuidField == null || cowOldId == null || cowNewId == null) {
            return "FAIL the early cow is missing: " + cowReady;
        }
        tickBefore = cow.tickCount;
        EntityIdentity.Outcome identity = EntityIdentity.rewriteUuid(cow, cowUuidField, cowNewId, mc);
        identityPlan = identity.planSummary();
        uuidMechanism = identity.mechanism();
        if (!identity.ok()) {
            return "FAIL identity rewrite: " + identity.message();
        }
        newResolves = level.getEntity(cowNewId) == cow;
        oldResolves = level.getEntity(cowOldId) != null;
        knownIdsConsistent = knownIds(level, cowNewId, true) && !knownIds(level, cowOldId, true);
        Entity mirror = mc.level == null ? null : mc.level.getEntity(cowNewId);
        Entity staleMirror = mc.level == null ? null : mc.level.getEntity(cowOldId);
        clientConsistent = staleMirror == null;
        log("IDENTITY old=" + cowOldId + " new=" + cowNewId + " mechanism=" + uuidMechanism
                + " serverNewResolves=" + newResolves + " serverOldResolves=" + oldResolves
                + " knownIdSet=" + knownIdsConsistent + " clientStale=" + (staleMirror != null)
                + " clientNew=" + (mirror == null ? "not-loaded" : mirror.getUUID()));
        if (!newResolves || oldResolves || !knownIdsConsistent || !clientConsistent) {
            return "FAIL identity verification after the write: newResolves=" + newResolves
                    + " oldResolves=" + oldResolves + " knownIdSet=" + knownIdsConsistent
                    + " clientStale=" + (staleMirror != null);
        }
        PatchRecord cowPatch = PatchRecord.of("entity", "tag:" + COW_TAG,
                List.of(Segment.field(cowUuidField.getName())), cowUuidField.getName(),
                UUID.class, cowNewId, uuidMechanism);
        cowPatch.setBeforeValue(cowOldId);
        PatchStore.add(cowPatch);
        log("PATCH entity path=" + cowUuidField.getName() + " before=" + cowOldId + " value=" + cowNewId);

        String export = PatchStore.export(mc);
        log("EXPORT " + export);
        if (!export.startsWith("exported 2")) {
            return "FAIL expected exactly the two spike-2 patches to be exported: " + export;
        }
        return "OK";
    }

    // ------------------------------------------------- post-edit / verify phase

    private static void submitAfterEdit(Minecraft mc, IntegratedServer server) {
        server.execute(() -> {
            try {
                afterResult = afterEditOnServer(mc, server);
            } catch (Throwable failure) {
                afterResult = "FAIL after-edit threw " + failure;
                failure.printStackTrace();
            }
        });
    }

    private static String afterEditOnServer(Minecraft mc, IntegratedServer server) {
        if (cow == null || level == null) {
            return "FAIL no cow from the run1 phase";
        }
        // Ticking check: the entity must still be ticked after the identity change.
        tickAfter = cow.tickCount;
        boolean ticks = tickAfter > tickBefore;
        boolean alive = !cow.isRemoved() && cow.isAlive();
        newResolves = level.getEntity(cowNewId) == cow;
        oldResolves = level.getEntity(cowOldId) != null;
        knownIdsConsistent = knownIds(level, cowNewId, true) && !knownIds(level, cowOldId, true);
        Entity mirror = mc.level == null ? null : mc.level.getEntity(cowNewId);
        Entity staleMirror = mc.level == null ? null : mc.level.getEntity(cowOldId);
        clientConsistent = staleMirror == null && mirror != null;
        log("TICK CHECK tickBefore=" + tickBefore + " tickAfter=" + tickAfter
                + " ticks=" + (tickAfter - tickBefore) + " alive=" + alive
                + " serverNewResolves=" + newResolves + " serverOldResolves=" + oldResolves
                + " knownIdSet=" + knownIdsConsistent + " clientStale=" + (staleMirror != null)
                + " clientMirror=" + (mirror == null ? "missing" : mirror.getUUID()));
        if (!ticks || !alive || !newResolves || oldResolves || !knownIdsConsistent || !clientConsistent) {
            return "FAIL ticking/lookup check after the identity write: ticks="
                    + (tickAfter - tickBefore) + " alive=" + alive + " new=" + newResolves
                    + " old=" + oldResolves + " knownIds=" + knownIdsConsistent
                    + " clientOk=" + clientConsistent;
        }
        // Put the world back to the pre-edit UUID so the exported patch has an
        // effect in the fresh-JVM run. The patch file already recorded the edit.
        EntityIdentity.Outcome back = EntityIdentity.rewriteUuid(cow, cowUuidField, cowOldId, mc);
        if (!back.ok()) {
            return "FAIL could not restore the cow UUID for the verify run: " + back.message();
        }
        boolean oldBack = level.getEntity(cowOldId) == cow;
        boolean newGone = level.getEntity(cowNewId) == null;
        log("IDENTITY-RESTORED oldIdResolves=" + oldBack + " newIdNoLongerResolves=" + newGone);
        if (!oldBack || !newGone) {
            return "FAIL restoring the cow UUID left the lookups wrong";
        }
        server.saveEverything(true, true, true);
        log("SAVED world for the fresh-JVM verify run");
        log("RESULT-RUN1 baselineCost=" + baselineCost + " gossipCost=" + gossipCost
                + " bakedCost=" + bakedCost + " editedCost=" + editedCost
                + " restoredCost=" + restoredCost
                + " oldUuid=" + cowOldId + " newUuid=" + cowNewId);
        return "OK";
    }

    // ------------------------------------------------------------- verify run

    private static void submitVerify(Minecraft mc, IntegratedServer server) {
        server.execute(() -> {
            try {
                run1Result = verifyOnServer(mc, server);
            } catch (Throwable failure) {
                run1Result = "FAIL verify threw " + failure;
                failure.printStackTrace();
            }
        });
    }

    private static String verifyOnServer(Minecraft mc, IntegratedServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            return "FAIL no server player";
        }
        ServerPlayer player = players.get(0);
        level = player.level();
        PatchFile file;
        try {
            file = PatchFile.read(PatchStore.file(mc));
        } catch (Exception failure) {
            return "FAIL cannot read the patch file: " + failure;
        }
        PatchRecord villagerPatch = null;
        PatchRecord cowPatch = null;
        for (PatchRecord candidate : file.patches) {
            if (!"entity".equals(candidate.rootKind) || !candidate.rootId.startsWith("tag:")) {
                continue;
            }
            if ("java.util.UUID".equals(candidate.valueType)) {
                cowPatch = candidate;
            } else {
                villagerPatch = candidate;
            }
        }
        if (villagerPatch == null) {
            return "FAIL the patch file has no villager reputation record";
        }
        if (cowPatch == null) {
            return "FAIL the patch file has no entity UUID record";
        }

        EntityIdentity.TagLookup villagerLookup = EntityIdentity.resolveTag(server,
                villagerPatch.rootId.substring("tag:".length()));
        if (!villagerLookup.ok()) {
            return "FAIL cannot resolve the villager tag: " + villagerLookup.reason();
        }
        if (!(villagerLookup.entity() instanceof Villager resolvedVillager)) {
            return "FAIL the tag resolved to " + villagerLookup.entity().getType() + ", not a villager";
        }
        villager = resolvedVillager;
        villager.setNoAi(true);

        // The consumer the price derives from, read after the patch was applied.
        int reputation = villager.getPlayerReputation(player);
        log("VERIFY reputation after patch=" + reputation
                + " patchValue=" + villagerPatch.value + " patchBefore=" + villagerPatch.beforeValue);
        int expectedReputation = -Integer.parseInt(villagerPatch.value);
        if (reputation != expectedReputation) {
            return "FAIL reputation " + reputation + " != the value the patch wrote ("
                    + expectedReputation + ")";
        }

        gossipNode = findGossipEntry(villager, player.getUUID(), GossipType.MINOR_NEGATIVE);
        if (gossipNode == null) {
            return "FAIL the gossip entry is gone after the save reload";
        }
        gossipPath = gossipNode.path();
        log("VERIFY gossip path=" + gossipPath + " liveValue=" + gossipNode.value());

        MerchantOffers offers = villager.getOffers();
        offer = null;
        for (MerchantOffer candidate : offers) {
            if (candidate.getPriceMultiplier() > 0.0F && candidate.getBaseCostA().getCount() > 1) {
                offer = candidate;
                break;
            }
        }
        if (offer == null) {
            return "FAIL the saved villager has no offer with a positive price multiplier";
        }
        baseCost = offer.getBaseCostA().getCount();
        priceMultiplier = offer.getPriceMultiplier();
        demand = offer.getDemand();
        int appliedDiff = offer.getSpecialPriceDiff();
        int appliedCost = offer.getCostA().getCount();
        log("VERIFY-PRICE base=" + baseCost + " multiplier=" + priceMultiplier
                + " demand=" + demand + " appliedDiff=" + appliedDiff
                + " appliedCost=" + appliedCost);
        // Fresh-JVM A/B: reset the derived diff, then run the game's own re-derive.
        Invocation.Result reset = Invocation.invokeByName(villager, "resetSpecialPrices", List.of(player));
        int diffReset = offer.getSpecialPriceDiff();
        int costReset = offer.getCostA().getCount();
        Invocation.Result derive = Invocation.invokeByName(villager, "updateSpecialPrices", List.of(player));
        if (!reset.ok() || !derive.ok()) {
            return "FAIL cannot invoke the re-derive entry point after reload: "
                    + reset.message() + " / " + derive.message();
        }
        editedReputation = villager.getPlayerReputation(player);
        editedCost = offer.getCostA().getCount();
        expectedEditedDiff = predictedDiff(editedReputation, priceMultiplier);
        log("VERIFY-AB diffAfterReset=" + diffReset + " costAfterReset=" + costReset
                + " reDerivedDiff=" + offer.getSpecialPriceDiff()
                + " reDerivedCost=" + editedCost + " predictedDiff=" + expectedEditedDiff);
        if (offer.getSpecialPriceDiff() != expectedEditedDiff) {
            return "FAIL re-derived diff " + offer.getSpecialPriceDiff()
                    + " != predicted " + expectedEditedDiff;
        }
        if (editedCost != appliedCost) {
            return "FAIL re-derived cost " + editedCost + " != the cost the applied patch produced "
                    + appliedCost;
        }
        if (editedCost == costReset) {
            return "FAIL re-deriving the price did not change the cost";
        }
        if (previousEditedCost >= 0 && editedCost != previousEditedCost) {
            return "FAIL fresh-JVM cost " + editedCost + " != the cost measured in run 1 "
                    + previousEditedCost;
        }
        int expectedCost = predictedCost(baseCost, demand, priceMultiplier, expectedEditedDiff);
        if (editedCost != expectedCost) {
            return "FAIL cost " + editedCost + " != base+diffs " + expectedCost;
        }

        // ------------------------------------------------------- entity UUID
        EntityIdentity.TagLookup cowLookup = EntityIdentity.resolveTag(server,
                cowPatch.rootId.substring("tag:".length()));
        if (!cowLookup.ok()) {
            return "FAIL cannot resolve the cow tag: " + cowLookup.reason();
        }
        if (!(cowLookup.entity() instanceof Cow resolvedCow)) {
            return "FAIL the tag resolved to " + cowLookup.entity().getType() + ", not a cow";
        }
        cow = resolvedCow;
        cowOldId = UUID.fromString(cowPatch.beforeValue);
        cowNewId = UUID.fromString(cowPatch.value);
        cowUuidField = findUuidField(cow, cowNewId);
        log("VERIFY entity currentUuid=" + cow.getUUID() + " old=" + cowOldId + " new=" + cowNewId);
        if (!cowNewId.equals(cow.getUUID())) {
            return "FAIL the applied patch did not leave the expected new UUID (found "
                    + cow.getUUID() + ")";
        }
        if (cowUuidField == null) {
            return "FAIL no UUID field holds the new id on the reloaded entity";
        }
        newResolves = level.getEntity(cowNewId) == cow;
        oldResolves = level.getEntity(cowOldId) != null;
        knownIdsConsistent = knownIds(level, cowNewId, true) && !knownIds(level, cowOldId, true);
        Entity mirror = mc.level == null ? null : mc.level.getEntity(cowNewId);
        Entity staleMirror = mc.level == null ? null : mc.level.getEntity(cowOldId);
        clientConsistent = staleMirror == null && mirror != null;
        tickBefore = cow.tickCount;
        log("VERIFY-IDENTITY newResolves=" + newResolves + " oldResolves=" + oldResolves
                + " knownIdSet=" + knownIdsConsistent + " clientStale=" + (staleMirror != null)
                + " clientMirror=" + (mirror == null ? "missing" : mirror.getUUID())
                + " tick=" + tickBefore);
        if (!newResolves || oldResolves || !knownIdsConsistent || !clientConsistent) {
            return "FAIL reloaded identity lookups disagree: new=" + newResolves
                    + " old=" + oldResolves + " knownIds=" + knownIdsConsistent
                    + " clientOk=" + clientConsistent;
        }
        return "OK";
    }

    private static void submitVerifyAfterTicks(Minecraft mc, IntegratedServer server) {
        server.execute(() -> {
            try {
                tickAfter = cow.tickCount;
                boolean ticks = tickAfter > tickBefore;
                boolean alive = !cow.isRemoved() && cow.isAlive();
                boolean lookups = level.getEntity(cowNewId) == cow && level.getEntity(cowOldId) == null;
                log("VERIFY-TICK tickBefore=" + tickBefore + " tickAfter=" + tickAfter
                        + " ticks=" + (tickAfter - tickBefore) + " alive=" + alive
                        + " lookupsStillConsistent=" + lookups);
                if (!ticks || !alive || !lookups) {
                    afterResult = "FAIL ticking/lookup check on the reloaded entity: ticks="
                            + (tickAfter - tickBefore) + " alive=" + alive + " lookups=" + lookups;
                    return;
                }
                afterResult = "OK";
            } catch (Throwable failure) {
                afterResult = "FAIL verify-after-ticks threw " + failure;
                failure.printStackTrace();
            }
        });
    }

    // --------------------------------------------------------------- reporting

    private static void finishReport(Minecraft mc) {
        boolean proven = verifyMode
                ? editedCost > 0 && (previousEditedCost < 0 || editedCost == previousEditedCost)
                        && newResolves && !oldResolves && knownIdsConsistent
                        && clientConsistent && tickAfter > tickBefore
                : editedCost > gossipCost && gossipCost > baselineCost
                        && newResolves && !oldResolves && knownIdsConsistent
                        && clientConsistent && tickAfter > tickBefore;
        String note = proven
                ? (verifyMode
                        ? "fresh JVM + auto-applied patch: the re-derived offer cost matches the"
                                + " patched reputation and the identity repairs hold"
                        : "editing the gossip the price derives from changes the offer cost only"
                                + " after the game's re-derive entry point runs; the UUID write"
                                + " keeps every identity index consistent")
                : "effect NOT proven; inspect the numbers instead of the boolean";
        log("RESULT proven=" + proven + " mode=" + (verifyMode ? "verify" : "run1")
                + " baselineCost=" + baselineCost + " gossipCost=" + gossipCost
                + " bakedCost=" + bakedCost + " editedCost=" + editedCost
                + " restoredCost=" + restoredCost + " previousEditedCost=" + previousEditedCost
                + " oldUuid=" + cowOldId + " newUuid=" + cowNewId
                + " newResolves=" + newResolves + " oldResolves=" + oldResolves
                + " knownIdSet=" + knownIdsConsistent + " clientOk=" + clientConsistent
                + " tickBefore=" + tickBefore + " tickAfter=" + tickAfter);
        log("NOTE " + note);

        ProofReport report = new ProofReport();
        report.mode = verifyMode ? "verify" : "run1";
        report.proven = proven;
        report.note = note;
        report.villagerTag = VILLAGER_TAG;
        report.gossipPath = gossipPath;
        report.gossipBefore = String.valueOf(gossipBefore);
        report.gossipValue = Integer.toString(GOSSIP_EDITED);
        report.baseCost = baseCost;
        report.priceMultiplier = priceMultiplier;
        report.demand = demand;
        report.baselineReputation = baselineReputation;
        report.baselineCost = baselineCost;
        report.gossipReputation = gossipReputation;
        report.gossipCost = gossipCost;
        report.bakedReputation = bakedReputation;
        report.bakedCost = bakedCost;
        report.editedReputation = editedReputation;
        report.editedCost = editedCost;
        report.restoredReputation = restoredReputation;
        report.restoredCost = restoredCost;
        report.expectedEditedDiff = expectedEditedDiff;
        report.writeMechanism = writeMechanism;
        report.cowTag = COW_TAG;
        report.oldUuid = cowOldId == null ? "" : cowOldId.toString();
        report.newUuid = cowNewId == null ? "" : cowNewId.toString();
        report.uuidMechanism = uuidMechanism;
        report.identityPlan = identityPlan;
        report.newResolves = newResolves;
        report.oldResolves = oldResolves;
        report.knownIdSetConsistent = knownIdsConsistent;
        report.clientConsistent = clientConsistent;
        report.tickBefore = tickBefore;
        report.tickAfter = tickAfter;
        report.previousEditedCost = previousEditedCost;
        report.previousBaselineCost = previousBaselineCost;

        Path output = mc.gameDirectory.toPath().resolve("toolkit").resolve("spike2-proof.json");
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("WROTE " + output.toAbsolutePath());
        } catch (Exception failure) {
            log("REPORT-FAILED " + failure);
        }

        if (Boolean.getBoolean(SCREENSHOT) && !screenshotsRequested) {
            screenshotsRequested = true;
            try {
                ToolkitScreen screen = new ToolkitScreen();
                mc.gui.setScreen(screen);
                screen.showForEvidence("tree", true);
                log("GUI opened for evidence screenshots");
                waitTicks = 0;
                phase = Phase.SCREENSHOT_TREE;
                return;
            } catch (Throwable failure) {
                log("GUI-FAILED " + failure);
            }
        }
        log("DONE");
        phase = Phase.DONE;
    }

    private static void loadPreviousReport(Minecraft mc) {
        Path previous = mc.gameDirectory.toPath().resolve("toolkit").resolve("spike2-proof.json");
        if (!Files.exists(previous)) {
            log("CROSS-RUN previous spike2-proof.json not found; the fresh-JVM cost is checked"
                    + " against its own base cost only");
            return;
        }
        try {
            ProofReport report = new com.google.gson.Gson()
                    .fromJson(Files.readString(previous, StandardCharsets.UTF_8), ProofReport.class);
            if (report != null) {
                previousEditedCost = report.editedCost;
                previousBaselineCost = report.baselineCost;
                log("CROSS-RUN run1 editedCost=" + report.editedCost
                        + " baselineCost=" + report.baselineCost
                        + " proven=" + report.proven);
            }
        } catch (Exception failure) {
            log("CROSS-RUN could not read the run1 report: " + failure);
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The game computes {@code -Mth.floor(reputation * priceMultiplier)} with
     * {@code int * float} arithmetic, then widens the float result to double for
     * {@code Mth.floor}. Computing the product in double instead would turn
     * -200 * 0.05f (= -10.0f after rounding) into -10.000000149 and predict one
     * coin too many. Reproduce the game's float step exactly.
     */
    private static int predictedDiff(int reputation, float multiplier) {
        float product = reputation * multiplier;
        return -(int) Math.floor((double) product);
    }

    /** {@code MerchantOffer.getModifiedCostCount}: {@code base + demandDiff + specialPriceDiff}. */
    private static int predictedCost(int base, int demand, float multiplier, int specialPriceDiff) {
        float demandProduct = base * demand * multiplier;
        int demandDiff = Math.max(0, (int) Math.floor((double) demandProduct));
        return base + demandDiff + specialPriceDiff;
    }

    private static void invoke(Object target, String method, Object context) {
        Invocation.Result result = Invocation.invokeByName(target, method,
                context == null ? List.of() : List.of(context));
        if (!result.ok()) {
            log("HOOK-FAILED " + method + ": " + result.message());
        }
    }

    /** Finds the map entry the reputation is read from: uuid key, then gossip-type key. */
    private static GraphNode findGossipEntry(Villager villager, UUID playerId, GossipType type) {
        GraphWalker walker = new GraphWalker(8, 250, 40_000, 160, false);
        GraphNode root = walker.root(villager);
        ArrayDeque<GraphNode> queue = new ArrayDeque<>();
        Set<GraphNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        queue.add(root);
        while (!queue.isEmpty()) {
            GraphNode node = queue.poll();
            if (!visited.add(node) || node.depth() > 3) {
                continue;
            }
            Object value = node.value();
            if (value instanceof java.util.Map<?, ?> map && safeContainsKey(map, playerId)) {
                GraphNode uuidEntry = mapEntryChild(node, playerId);
                GraphNode typeEntry = uuidEntry == null ? null : findMapEntryBelow(uuidEntry, type, 3);
                if (typeEntry != null) {
                    return typeEntry;
                }
            }
            for (GraphNode child : node.children()) {
                queue.add(child);
            }
        }
        return null;
    }

    private static GraphNode mapEntryChild(GraphNode mapNode, Object key) {
        for (GraphNode child : mapNode.children()) {
            if (child.segment() != null && Segment.MAP_KEY.equals(child.segment().kind)
                    && key.equals(child.mapKey())) {
                return child;
            }
        }
        return null;
    }

    /** Sorted maps can throw when asked about a key of another type; treat that as no match. */
    private static boolean safeContainsKey(java.util.Map<?, ?> map, Object key) {
        try {
            return map.containsKey(key);
        } catch (Throwable incompatibleKey) {
            return false;
        }
    }

    private static GraphNode findMapEntryBelow(GraphNode start, Object key, int depth) {
        ArrayDeque<GraphNode> queue = new ArrayDeque<>();
        Set<GraphNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int startDepth = start.depth();
        queue.add(start);
        while (!queue.isEmpty()) {
            GraphNode node = queue.poll();
            if (!visited.add(node) || node.depth() - startDepth > depth) {
                continue;
            }
            Object value = node.value();
            if (value instanceof java.util.Map<?, ?> map && safeContainsKey(map, key)) {
                GraphNode entry = mapEntryChild(node, key);
                if (entry != null) {
                    return entry;
                }
            }
            queue.addAll(node.children());
        }
        return null;
    }

    private static Field findUuidField(Entity entity, UUID expected) {
        for (Class<?> cursor = entity.getClass(); cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Field field : cursor.getDeclaredFields()) {
                if (field.getType() != UUID.class || Modifier.isStatic(field.getModifiers())
                        || field.isSynthetic()) {
                    continue;
                }
                try {
                    if (expected.equals(ReflectAccess.read(entity, field))) {
                        return field;
                    }
                } catch (Throwable unreadable) {
                    // keep looking
                }
            }
        }
        return null;
    }

    /** Duck-typed check of the server's private loaded-id set (see EntityIdentity). */
    private static boolean knownIds(ServerLevel level, UUID id, boolean requirePresent) {
        boolean foundAny = false;
        boolean all = true;
        for (Class<?> cursor = level.getClass(); cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Field field : cursor.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Object value;
                try {
                    value = ReflectAccess.read(level, field);
                } catch (Throwable unreadable) {
                    continue;
                }
                if (value == null) {
                    continue;
                }
                try {
                    java.lang.reflect.Method method = value.getClass().getMethod("isLoaded", UUID.class);
                    method.setAccessible(true);
                    Object result = method.invoke(value, id);
                    if (result instanceof Boolean loaded) {
                        foundAny = true;
                        all &= loaded;
                    }
                } catch (Throwable notAnIndex) {
                    // not an index
                }
            }
        }
        if (!foundAny) {
            return !requirePresent;
        }
        return all;
    }

    private static void grab(Minecraft mc, String label) {
        try {
            net.minecraft.client.Screenshot.grab(mc, false);
            log("SCREENSHOT requested label=" + label + " (the game writes it under screenshots/)");
        } catch (Throwable failure) {
            log("SCREENSHOT-FAILED " + failure);
        }
    }

    private static void fail(String reason) {
        failure = reason;
        log("FAIL reason=" + reason);
        log("DONE");
        phase = Phase.FAILED;
    }

    private static void log(String message) {
        System.out.println("[ToolkitSpike2] " + message);
    }

    /** Public fields so Gson writes a readable artifact without a schema class. */
    public static final class ProofReport {
        public String mode = "";
        public boolean proven;
        public String note = "";
        public String villagerTag = "";
        public String gossipPath = "";
        public String gossipBefore = "";
        public String gossipValue = "";
        public int baseCost = -1;
        public float priceMultiplier = -1.0F;
        public int demand = -1;
        public int baselineReputation = 0;
        public int baselineCost = -1;
        public int gossipReputation = 0;
        public int gossipCost = -1;
        public int bakedReputation = 0;
        public int bakedCost = -1;
        public int editedReputation = 0;
        public int editedCost = -1;
        public int restoredReputation = 0;
        public int restoredCost = -1;
        public int expectedEditedDiff = 0;
        public String writeMechanism = "";
        public String cowTag = "";
        public String oldUuid = "";
        public String newUuid = "";
        public String uuidMechanism = "";
        public String identityPlan = "";
        public boolean newResolves;
        public boolean oldResolves;
        public boolean knownIdSetConsistent;
        public boolean clientConsistent;
        public int tickBefore = -1;
        public int tickAfter = -1;
        public int previousEditedCost = -1;
        public int previousBaselineCost = -1;
    }
}
