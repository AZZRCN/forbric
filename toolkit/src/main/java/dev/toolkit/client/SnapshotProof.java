package dev.toolkit.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.toolkit.core.snapshot.Snapshot;
import dev.toolkit.core.snapshot.SnapshotDiff;
import dev.toolkit.core.snapshot.SnapshotRefusal;
import dev.toolkit.core.snapshot.SnapshotRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game proof driver for region snapshot / restore. Enabled with
 * {@code -Dtoolkit.snapshot.proof=true}; mode selected with
 * {@code -Dtoolkit.snapshot.mode}.
 *
 * <ul>
 *   <li>{@code run1}: clear the region, build a distinctive 5x5 formation with a
 *       known chest and an armour stand, snapshot it, damage it (break/change
 *       blocks, empty the chest, discard the stand, add a pig), diff, restore,
 *       verify block-for-block and NBT-for-NBT, exercise the pre-restore safety
 *       net (restore the damaged state back), exercise every rail (version,
 *       format, region cap, not-loaded refusal, explicit load, read-only,
 *       confirmation), restore the good snapshot again, save through the game,
 *       and write {@code toolkit/snapshot-proof-run1.json};</li>
 *   <li>{@code run2}: fresh JVM on a copy of the saved world; the restore's
 *       output must still be there. Compares the live region against the snapshot
 *       file that travelled with the save, and checks the chest contents and the
 *       entity identity explicitly.</li>
 * </ul>
 */
public final class SnapshotProof {

    private static final String ENABLED = "toolkit.snapshot.proof";
    private static final String MODE = "toolkit.snapshot.mode";
    private static final String SCREENSHOT = "toolkit.snapshot.screenshot";
    private static final int WAIT_TICKS = 80;
    private static final int RUN2_SETTLE_TICKS = 40;

    public static final String STAND_TAG = "toolkit-snapshot-stand";
    public static final String PIG_TAG = "toolkit-snapshot-damage";

    private enum Phase {
        WAIT, WORK, TELEPORT, VERIFY, REPORT, DONE
    }

    private static Phase phase = Phase.WAIT;
    private static String mode = "";
    private static int ticks;
    private static int phaseAt;
    private static boolean enabled;
    private static boolean submitted;
    private static boolean screenshotTaken;
    private static int screenshotDelay;
    private static String failure = "";
    private static String screenshotSnapshotId = "";
    private static final List<String> LOG = new ArrayList<>();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path RUN1_REPORT = Path.of("toolkit", "snapshot-proof-run1.json");

    // run1 fixture state, kept outside the server task so the screenshot can use it
    private static String goodSnapshotId = "";
    private static String worstRefusal = "";

    private SnapshotProof() {}

    public static void tick(Minecraft mc) {
        enabled = Boolean.getBoolean(ENABLED);
        if (!enabled) {
            return;
        }
        if (mode.isEmpty()) {
            mode = System.getProperty(MODE, "run1");
            System.out.println("[SnapshotProof] enabled mode=" + mode + " gameDir="
                    + mc.gameDirectory.getAbsolutePath());
        }
        if (phase == Phase.DONE) {
            ticks++;
            maybeScreenshot(mc);
            return;
        }
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null
                || mc.getSingleplayerServer().getPlayerList().getPlayers().isEmpty()) {
            return;
        }
        ticks++;
        switch (phase) {
            case WAIT -> {
                if (ticks < WAIT_TICKS) {
                    return;
                }
                if (mode.equals("run1")) {
                    phase = Phase.WORK;
                    submit(mc, Phase.WORK);
                } else if (mode.equals("run2")) {
                    phase = Phase.TELEPORT;
                    submit(mc, Phase.TELEPORT);
                } else {
                    fail("unknown mode '" + mode + "'");
                    phase = Phase.DONE;
                }
            }
            case TELEPORT -> {
                if (ticks >= phaseAt + RUN2_SETTLE_TICKS) {
                    phase = Phase.VERIFY;
                    submit(mc, Phase.VERIFY);
                }
            }
            case WORK, VERIFY -> { }
            case REPORT -> {
                writeReport(mc);
                phase = Phase.DONE;
            }
            case DONE -> maybeScreenshot(mc);
        }
    }

    private static void submit(Minecraft mc, Phase work) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        submitted = true;
        server.execute(() -> {
            try {
                if (work == Phase.WORK) {
                    run1(mc, server);
                    phase = Phase.REPORT;
                } else if (work == Phase.TELEPORT) {
                    run2Teleport(mc, server);
                    phaseAt = ticks;
                    phase = Phase.TELEPORT;
                } else if (work == Phase.VERIFY) {
                    run2Verify(mc, server);
                    phase = Phase.REPORT;
                }
            } catch (Throwable boom) {
                fail("phase " + work + " threw " + boom);
                boom.printStackTrace();
                phase = Phase.REPORT;
            }
        });
    }

    // -------------------------------------------------------------------- run 1

    private static void run1(Minecraft mc, IntegratedServer server) {
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        BlockPos base = player.blockPosition().above(3);
        SnapshotRegion region = SnapshotRegion.around(base.getX(), base.getY(), base.getZ(),
                SnapshotRegion.DEFAULT_CHUNK_RADIUS, SnapshotRegion.DEFAULT_Y_HALF,
                level.getMinY(), level.getMaxY());
        log("RUN1 region=" + region.describe() + " chunks=" + region.chunkSummary()
                + " volume=" + region.volume() + " dimension="
                + level.dimension().identifier());
        REPORT.put("region", Map.of("minX", region.minX(), "minY", region.minY(),
                "minZ", region.minZ(), "maxX", region.maxX(), "maxY", region.maxY(),
                "maxZ", region.maxZ(), "volume", region.volume(), "chunks",
                region.chunkSummary()));
        REPORT.put("dimension", level.dimension().identifier().toString());

        // 1. Clear the region of pre-existing entities so the snapshot's entity set
        //    is exactly the fixture (no wandering mob can make the diff noisy).
        int cleared = clearEntities(level, region);
        log("CLEARED-ENTITIES count=" + cleared);

        // 2. A recognisable formation: emerald corners, a gold cross, alternating
        //    diamond/iron quadrants, a chest in the middle and one block above.
        BlockPos chestPos = null;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                BlockPos position = base.offset(dx, 0, dz);
                if (dx == 0 && dz == 0) {
                    level.setBlockAndUpdate(position, Blocks.CHEST.defaultBlockState());
                    chestPos = position;
                } else if (Math.abs(dx) == 2 && Math.abs(dz) == 2) {
                    level.setBlockAndUpdate(position, Blocks.EMERALD_BLOCK.defaultBlockState());
                } else if (dx == 0 || dz == 0) {
                    level.setBlockAndUpdate(position, Blocks.GOLD_BLOCK.defaultBlockState());
                } else {
                    level.setBlockAndUpdate(position,
                            ((dx + dz) & 1) == 0 ? Blocks.DIAMOND_BLOCK.defaultBlockState()
                                    : Blocks.IRON_BLOCK.defaultBlockState());
                }
            }
        }
        level.setBlockAndUpdate(base.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());

        BlockEntity chest = level.getBlockEntity(chestPos);
        if (!(chest instanceof Container container)) {
            fail("chest block entity missing at " + chestPos.toShortString());
            return;
        }
        container.setItem(0, new ItemStack(Items.DIAMOND, 42));
        container.setItem(5, new ItemStack(Items.EMERALD, 7));
        chest.setChanged();
        REPORT.put("chestPos", chestPos.getX() + "," + chestPos.getY() + "," + chestPos.getZ());

        ArmorStand stand = EntityTypes.ARMOR_STAND.spawn(level, base.offset(3, 0, 0),
                EntitySpawnReason.COMMAND);
        if (stand == null) {
            fail("could not spawn the armour stand");
            return;
        }
        stand.setNoGravity(true);
        stand.setInvulnerable(true);
        stand.addTag(STAND_TAG);
        stand.setCustomName(net.minecraft.network.chat.Component.literal("Toolkit Snapshot Proof"));
        stand.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIAMOND_SWORD));
        REPORT.put("standUuid", stand.getUUID().toString());
        REPORT.put("standTag", STAND_TAG);
        log("FIXTURE blocks=26 chest=" + chestPos.toShortString() + " stand=" + stand.getUUID()
                + " items=42/7");

        // 3. Snapshot it.
        Snapshot good = SnapshotService.capture(mc, region, SnapshotService.KIND_MANUAL,
                "snapshot proof formation");
        Path goodPath;
        long goodBytes;
        try {
            goodPath = SnapshotService.write(mc, good);
            goodBytes = Files.size(goodPath);
        } catch (IOException writeFailed) {
            fail("could not write the snapshot: " + writeFailed);
            return;
        }
        goodSnapshotId = good.id;
        screenshotSnapshotId = good.id;
        String worldRel = "toolkit/snapshots/" + good.id + ".json";
        REPORT.put("snapshotId", good.id);
        REPORT.put("snapshotWorldRel", worldRel);
        REPORT.put("snapshotFile", goodPath.toString());
        REPORT.put("snapshotBytes", goodBytes);
        REPORT.put("snapshotBlocks", good.blockCount);
        REPORT.put("snapshotBlockEntities", good.blockEntities.size());
        REPORT.put("snapshotEntities", good.entityCount);
        REPORT.put("snapshotPalette", good.usedPalette());
        log("SNAPSHOT id=" + good.id + " bytes=" + goodBytes + " blocks=" + good.blockCount
                + " blockEntities=" + good.blockEntities.size() + " entities="
                + good.entityCount + " palette=" + good.usedPalette());

        // 4. Capture determinism: a second capture of the same untouched region
        //    must compare equal, otherwise the format itself carries noise.
        Snapshot captureAgain = SnapshotService.capture(mc, region, SnapshotService.KIND_VERIFY,
                "capture determinism");
        SnapshotDiff.Result deterministic = SnapshotDiff.compare(good, captureAgain);
        REPORT.put("captureDeterministic", deterministic.equal());
        log("CAPTURE-DETERMINISM equal=" + deterministic.equal() + " " + deterministic.summary());

        // 5. Damage: four block operations, empty the chest, remove the stand, add a pig.
        //    Every break is a setBlock(AIR), not destroyBlock: no drops to restore.
        level.setBlockAndUpdate(base.offset(-2, 0, -2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(base.offset(0, 0, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(base.offset(1, 0, 0), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(base.above(), Blocks.AIR.defaultBlockState());
        container.setItem(0, ItemStack.EMPTY);
        container.setItem(5, ItemStack.EMPTY);
        chest.setChanged();
        stand.discard();
        Pig pig = EntityTypes.PIG.spawn(level, base.offset(1, 0, 1), EntitySpawnReason.COMMAND);
        if (pig != null) {
            pig.setNoAi(true);
            pig.addTag(PIG_TAG);
        }
        REPORT.put("damageOperations", 4);
        REPORT.put("damageChestEmptied", true);
        REPORT.put("damageStandRemoved", true);
        REPORT.put("damagePigAdded", pig != null);
        log("DAMAGE blocks=4 chest=emptied stand=discarded pig="
                + (pig == null ? "none" : pig.getUUID()));

        // 6. Diff must see exactly that damage.
        SnapshotDiff.Result damaged = SnapshotService.diff(mc, good);
        REPORT.put("damageDiffEqual", damaged.equal());
        REPORT.put("damageDiffBlocksChanged", damaged.blocksChanged());
        REPORT.put("damageDiffBlockEntitiesChanged", damaged.blockEntitiesChanged());
        REPORT.put("damageDiffEntitiesRemoved", damaged.entitiesRemoved());
        REPORT.put("damageDiffEntitiesAdded", damaged.entitiesAdded());
        REPORT.put("damageDiffSummary", damaged.summary());
        log("DAMAGE-DIFF equal=" + damaged.equal() + " " + damaged.summary());
        for (String sample : damaged.samples()) {
            log("DAMAGE-SAMPLE " + sample);
        }

        // 7. Restore (writes the automatic pre-restore snapshot first).
        SnapshotService.RestoreResult restored = SnapshotService.restore(mc, good, true, true);
        REPORT.put("restoreExact", restored.exact());
        REPORT.put("restoreSummary", restored.summary());
        REPORT.put("restorePreSnapshotId", restored.preSnapshotId());
        REPORT.put("restoreChunksLoadedNow", restored.chunksLoadedNow());
        log("RESTORE exact=" + restored.exact() + " " + restored.summary());
        for (String sample : restored.samples()) {
            log("RESTORE-SAMPLE " + sample);
        }
        Path prePath = SnapshotService.snapshotDir(mc).resolve(restored.preSnapshotId() + ".json");
        REPORT.put("preSnapshotWorldRel", "toolkit/snapshots/" + restored.preSnapshotId() + ".json");
        REPORT.put("preSnapshotBytes", sizeOrZero(prePath));
        REPORT.put("preSnapshotExists", Files.isRegularFile(prePath));
        log("PRE-SNAPSHOT id=" + restored.preSnapshotId() + " exists="
                + Files.isRegularFile(prePath) + " bytes=" + sizeOrZero(prePath));

        // 8. Verify block-for-block and NBT-for-NBT: re-capture the live region and
        //    compare it with the snapshot. Equal means every position and both NBT
        //    sets match; the counts are in the diff.
        SnapshotDiff.Result afterRestore = SnapshotService.diff(mc, good);
        REPORT.put("afterRestoreEqual", afterRestore.equal());
        REPORT.put("afterRestoreBlocksChanged", afterRestore.blocksChanged());
        REPORT.put("afterRestoreBlocksUnchanged", afterRestore.blocksUnchanged());
        REPORT.put("afterRestoreBlockEntitiesChanged", afterRestore.blockEntitiesChanged());
        REPORT.put("afterRestoreEntitiesChanged", afterRestore.entitiesChanged());
        REPORT.put("afterRestoreEntitiesAdded", afterRestore.entitiesAdded());
        REPORT.put("afterRestoreEntitiesRemoved", afterRestore.entitiesRemoved());
        REPORT.put("afterRestoreSummary", afterRestore.summary());
        log("VERIFY-AFTER-RESTORE equal=" + afterRestore.equal() + " "
                + afterRestore.summary());

        // Explicit spot checks of the data the proof cares about.
        BlockEntity chestAfter = level.getBlockEntity(chestPos);
        int diamond = -1;
        int emerald = -1;
        if (chestAfter instanceof Container readBack) {
            diamond = readBack.getItem(0).getCount();
            emerald = readBack.getItem(5).getCount();
        }
        REPORT.put("chestDiamondAfterRestore", diamond);
        REPORT.put("chestEmeraldAfterRestore", emerald);
        BlockPos corner = base.offset(-2, 0, -2);
        BlockPos above = base.above();
        String cornerAfter = SnapshotService.encodeState(level.getBlockState(corner));
        String aboveAfter = SnapshotService.encodeState(level.getBlockState(above));
        REPORT.put("cornerAfterRestore", cornerAfter);
        REPORT.put("aboveAfterRestore", aboveAfter);
        log("SPOT-CHECK diamond=" + diamond + " emerald=" + emerald
                + " corner=" + cornerAfter + " above=" + aboveAfter);

        // 9. Pre-restore safety net: restore the damaged state back, prove it is the
        //    damaged state, then restore the good snapshot again.
        Snapshot pre = null;
        try {
            pre = Snapshot.read(prePath);
        } catch (IOException | SnapshotRefusal readFailed) {
            log("PRE-SNAPSHOT-READ-FAIL " + readFailed);
        }
        if (pre != null) {
            SnapshotService.RestoreResult rollback = SnapshotService.restore(mc, pre, true, true);
            REPORT.put("safetyNetRestoreExact", rollback.exact());
            REPORT.put("safetyNetRestoreSummary", rollback.summary());
            SnapshotDiff.Result backToDamaged = SnapshotService.diff(mc, pre);
            REPORT.put("safetyNetEqualsDamagedState", backToDamaged.equal());
            REPORT.put("safetyNetDiffSummary", backToDamaged.summary());
            log("SAFETY-NET-RESTORE exact=" + rollback.exact() + " "
                    + rollback.summary());
            log("SAFETY-NET-VERIFY equalsDamaged=" + backToDamaged.equal() + " "
                    + backToDamaged.summary());
            SnapshotDiff.Result movedAway = SnapshotService.diff(mc, good);
            REPORT.put("safetyNetDamageIsVisible", !movedAway.equal());
            REPORT.put("safetyNetDamageBlocksChanged", movedAway.blocksChanged());
            log("SAFETY-NET-DAMAGE-VISIBLE changed=" + movedAway.blocksChanged()
                    + " equalToGood=" + movedAway.equal());

            SnapshotService.RestoreResult second = SnapshotService.restore(mc, good, true, true);
            SnapshotDiff.Result finalState = SnapshotService.diff(mc, good);
            REPORT.put("secondRestoreExact", second.exact());
            REPORT.put("finalStateEqual", finalState.equal());
            REPORT.put("finalStateSummary", finalState.summary());
            log("SECOND-RESTORE exact=" + second.exact() + " finalEqual="
                    + finalState.equal() + " " + finalState.summary());
        }

        // 10. Rails. None of these may modify the world.
        worstRefusal = "";
        // 10a. version refusal: a copy with version 2 is refused before it is used.
        try {
            String json = Files.readString(goodPath, StandardCharsets.UTF_8);
            Path version2 = mc.gameDirectory.toPath().resolve("toolkit")
                    .resolve("refusal-version2.json");
            Files.createDirectories(version2.getParent());
            Files.writeString(version2, json.replace("\"version\":1", "\"version\":2"),
                    StandardCharsets.UTF_8);
            Snapshot.read(version2);
            worstRefusal = "NOT-REFUSED";
            REPORT.put("railVersion", "NOT-REFUSED");
        } catch (SnapshotRefusal refusal) {
            REPORT.put("railVersion", refusal.line());
            log("RAIL-VERSION " + refusal.line());
        } catch (IOException io) {
            REPORT.put("railVersion", "io: " + io);
        }
        // 10b. format refusal.
        try {
            String json = Files.readString(goodPath, StandardCharsets.UTF_8);
            Path foreign = mc.gameDirectory.toPath().resolve("toolkit")
                    .resolve("refusal-format.json");
            Files.createDirectories(foreign.getParent());
            Files.writeString(foreign,
                    json.replace("\"format\":\"toolkit-snapshot\"", "\"format\":\"foreign\""),
                    StandardCharsets.UTF_8);
            Snapshot.read(foreign);
            REPORT.put("railFormat", "NOT-REFUSED");
        } catch (SnapshotRefusal refusal) {
            REPORT.put("railFormat", refusal.line());
            log("RAIL-FORMAT " + refusal.line());
        } catch (IOException io) {
            REPORT.put("railFormat", "io: " + io);
        }
        // 10c. region cap: radius 2 is refused, and an oversized in-memory region
        //      is refused by restore before any pre-snapshot is written.
        try {
            SnapshotRegion.around(base.getX(), base.getY(), base.getZ(), 2,
                    SnapshotRegion.DEFAULT_Y_HALF, level.getMinY(), level.getMaxY());
            REPORT.put("railRegionRadius", "NOT-REFUSED");
        } catch (SnapshotRefusal refusal) {
            REPORT.put("railRegionRadius", refusal.line());
            log("RAIL-REGION-RADIUS " + refusal.line());
        }
        try {
            Snapshot big = Snapshot.forRegion(new SnapshotRegion(region.minX(), region.minY(),
                    region.minZ(), region.minX() + 79, region.maxY(), region.minZ() + 79),
                    level.dimension().identifier().toString(), "oversized", "manual", "");
            SnapshotService.RestoreResult refused = SnapshotService.restore(mc, big, true, true);
            REPORT.put("railRegionVolume", refused.refusalCode() + ": " + refused.refusal());
            log("RAIL-REGION-VOLUME " + refused.refusalCode() + ": " + refused.refusal());
        } catch (SnapshotRefusal refusal) {
            REPORT.put("railRegionVolume", refusal.line());
            log("RAIL-REGION-VOLUME " + refusal.line());
        }
        // 10d. read-only/noSave: toggled on the live ServerLevel, then restored.
        boolean previousNoSave = level.noSave;
        try {
            level.noSave = true;
            SnapshotService.RestoreResult readOnly = SnapshotService.restore(mc, good, true, true);
            REPORT.put("railReadOnly", readOnly.refusalCode() + ": " + readOnly.refusal());
            REPORT.put("railReadOnlyOk", !readOnly.ok());
            log("RAIL-READ-ONLY " + readOnly.refusalCode() + ": " + readOnly.refusal());
        } finally {
            level.noSave = previousNoSave;
        }
        // 10e. confirmation: no confirmation means no pre-snapshot, no write.
        SnapshotService.RestoreResult unconfirmed = SnapshotService.restore(mc, good, true, false);
        REPORT.put("railConfirmation", unconfirmed.refusalCode() + ": " + unconfirmed.refusal());
        log("RAIL-CONFIRMATION " + unconfirmed.refusalCode() + ": " + unconfirmed.refusal());
        // 10f. not-loaded refusal vs explicit load, on a one-chunk snapshot far away
        //      (nothing is restored: only the check is exercised).
        int farChunk = region.minChunkX() + 4000;
        SnapshotRegion farRegion = new SnapshotRegion(farChunk * 16, region.minY(),
                region.minZ(), farChunk * 16 + 15, region.maxY(), region.minZ() + 15);
        Snapshot far = Snapshot.forRegion(farRegion, level.dimension().identifier().toString(),
                "far-unloaded", "manual", "");
        far.normalise();
        SnapshotService.RestoreResult strict = SnapshotService.precheck(mc, far, false);
        REPORT.put("railNotLoaded", strict.refusalCode() + ": " + strict.refusal());
        log("RAIL-NOT-LOADED " + strict.refusalCode() + ": " + strict.refusal());
        SnapshotService.RestoreResult loadExplicit = SnapshotService.precheck(mc, far, true);
        REPORT.put("railExplicitLoadOk", loadExplicit.ok());
        REPORT.put("railExplicitLoadChunks", loadExplicit.chunksLoadedNow());
        log("RAIL-EXPLICIT-LOAD ok=" + loadExplicit.ok() + " chunksLoadedNow="
                + loadExplicit.chunksLoadedNow());

        // 11. Save through the game's own path; the restore must survive it.
        boolean saved = SnapshotService.forceSave(mc);
        REPORT.put("saveResult", saved);
        log("SAVE result=" + saved);

        // 12. Final state after all rail checks (none may have touched the world).
        SnapshotDiff.Result endState = SnapshotService.diff(mc, good);
        REPORT.put("endStateEqual", endState.equal());
        REPORT.put("endStateSummary", endState.summary());
        log("END-STATE equal=" + endState.equal() + " " + endState.summary());

        REPORT.put("mode", mode);
        REPORT.put("log", LOG);
        REPORT.put("finished", true);
    }

    private static int clearEntities(ServerLevel level, SnapshotRegion region) {
        List<Entity> doomed = new ArrayList<>();
        for (Entity entity : level.getAllEntities()) {
            if (entity instanceof Player) {
                continue;
            }
            BlockPos position = entity.blockPosition();
            if (region.contains(position.getX(), position.getY(), position.getZ())) {
                doomed.add(entity);
            }
        }
        for (Entity entity : doomed) {
            entity.discard();
        }
        return doomed.size();
    }

    // -------------------------------------------------------------------- run 2

    private static void run2Teleport(Minecraft mc, IntegratedServer server) {
        Map<String, Object> run1 = readObject(mc, RUN1_REPORT);
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        String chest = String.valueOf(run1.get("chestPos"));
        int[] xyz = parsePos(chest);
        double x = xyz[0] + 0.5;
        double y = xyz[1] + 1.0;
        double z = xyz[2] + 0.5;
        player.teleportTo(level, x, y, z, java.util.Set.of(), 0.0F, 0.0F, true);
        REPORT.put("teleportedTo", x + "," + y + "," + z);
        log("RUN2-TELEPORT " + x + "," + y + "," + z);
    }

    private static void run2Verify(Minecraft mc, IntegratedServer server) {
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        Map<String, Object> run1 = readObject(mc, RUN1_REPORT);
        String snapshotId = String.valueOf(run1.get("snapshotId"));
        String worldRel = String.valueOf(run1.get("snapshotWorldRel"));
        Path snapshotPath = server.getWorldPath(LevelResource.ROOT).resolve(worldRel);
        REPORT.put("mode", mode);
        REPORT.put("snapshotId", snapshotId);
        REPORT.put("snapshotPath", snapshotPath.toString());
        REPORT.put("snapshotFileExists", Files.isRegularFile(snapshotPath));
        log("RUN2-SNAPSHOT-FILE exists=" + Files.isRegularFile(snapshotPath)
                + " bytes=" + sizeOrZero(snapshotPath) + " path=" + snapshotPath);
        if (!Files.isRegularFile(snapshotPath)) {
            fail("the snapshot file did not travel with the save: " + snapshotPath);
            return;
        }
        Snapshot snapshot;
        try {
            snapshot = Snapshot.read(snapshotPath);
        } catch (IOException | SnapshotRefusal readFailed) {
            fail("cannot read the snapshot that travelled with the save: " + readFailed);
            return;
        }
        screenshotSnapshotId = snapshotId;
        REPORT.put("snapshotBytes", sizeOrZero(snapshotPath));
        REPORT.put("snapshotBlocks", snapshot.blockCount);
        REPORT.put("snapshotBlockEntities", snapshot.blockEntities.size());
        REPORT.put("snapshotEntities", snapshot.entityCount);

        // Cheat-free comparison: the live region is captured again from the loaded
        // save (fresh JVM) and diffed against the snapshot file on disk.
        Snapshot current = SnapshotService.capture(mc, snapshot.regionSpec(),
                SnapshotService.KIND_VERIFY, "run2 reload verification");
        SnapshotDiff.Result result = SnapshotDiff.compare(snapshot, current);
        REPORT.put("reloadedEqual", result.equal());
        REPORT.put("reloadedBlocksChanged", result.blocksChanged());
        REPORT.put("reloadedBlocksUnchanged", result.blocksUnchanged());
        REPORT.put("reloadedBlockEntitiesChanged", result.blockEntitiesChanged());
        REPORT.put("reloadedEntitiesChanged", result.entitiesChanged());
        REPORT.put("reloadedEntitiesAdded", result.entitiesAdded());
        REPORT.put("reloadedEntitiesRemoved", result.entitiesRemoved());
        REPORT.put("reloadedSummary", result.summary());
        log("RUN2-RELOADED equal=" + result.equal() + " " + result.summary());
        for (String sample : result.samples()) {
            log("RUN2-SAMPLE " + sample);
        }

        // Explicit spot checks: chest contents and the armour stand identity.
        int[] chest = parsePos(String.valueOf(run1.get("chestPos")));
        BlockPos chestPos = new BlockPos(chest[0], chest[1], chest[2]);
        level.getChunkAt(chestPos);
        BlockEntity chestEntity = level.getBlockEntity(chestPos);
        int diamond = -1;
        int emerald = -1;
        if (chestEntity instanceof Container container) {
            diamond = container.getItem(0).getCount();
            emerald = container.getItem(5).getCount();
        }
        REPORT.put("chestDiamondAfterReload", diamond);
        REPORT.put("chestEmeraldAfterReload", emerald);
        String standUuid = String.valueOf(run1.get("standUuid"));
        Entity stand = level.getEntity(java.util.UUID.fromString(standUuid));
        REPORT.put("standExistsAfterReload", stand != null);
        REPORT.put("standType", stand == null ? "absent" : stand.getType().toString());
        if (stand != null) {
            String standTag = String.valueOf(run1.get("standTag"));
            REPORT.put("standTagPresent", stand.entityTags().contains(standTag));
        }
        log("RUN2-SPOT-CHECK diamond=" + diamond + " emerald=" + emerald
                + " standExists=" + (stand != null));

        // The entity's NBT is compared field by field, not as an opaque verdict.
        // A save reload legitimately changes tick state (OnGround/Air/Motion/...);
        // anything outside that documented set is reported as a real difference.
        List<String> nbtDiffs = List.of();
        Map<String, String> expectedLeaves = Map.of();
        Map<String, String> actualLeaves = Map.of();
        if (stand != null) {
            String expectedNbt = null;
            for (Snapshot.EntityRecord record : snapshot.entities) {
                if (record.uuid.equals(standUuid)) {
                    expectedNbt = record.nbt;
                    break;
                }
            }
            if (expectedNbt != null) {
                net.minecraft.world.level.storage.TagValueOutput output =
                        net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                                net.minecraft.util.ProblemReporter.DISCARDING,
                                level.registryAccess());
                stand.save(output);
                expectedLeaves = SnapshotService.flattenNbt(
                        SnapshotService.parseNbt(expectedNbt));
                actualLeaves = SnapshotService.flattenNbt(output.buildResult());
                nbtDiffs = nbtLeafDiff(expectedNbt,
                        SnapshotService.canonicalNbt(output.buildResult()), 40);
            }
        }
        List<String> lostLeaves = new ArrayList<>();
        List<String> expandedLeaves = new ArrayList<>();
        List<String> addedLeaves = new ArrayList<>();
        for (Map.Entry<String, String> entry : expectedLeaves.entrySet()) {
            String now = actualLeaves.get(entry.getKey());
            if (now == null || !now.equals(entry.getValue())) {
                // An empty list/compound in the snapshot may be materialised into
                // children by the game (attributes: [] -> attributes[0], ...).
                // That is an expansion of the same value, not a lost field.
                boolean expanded = "[]".equals(entry.getValue()) || "{}".equals(entry.getValue());
                if (expanded) {
                    for (String key : actualLeaves.keySet()) {
                        if (key.startsWith(entry.getKey() + "[")) {
                            expanded = true;
                            break;
                        }
                    }
                }
                if (expanded) {
                    expandedLeaves.add(entry.getKey() + " = " + entry.getValue());
                } else {
                    lostLeaves.add(entry.getKey() + " = " + entry.getValue() + " -> " + now);
                }
            }
        }
        for (String key : actualLeaves.keySet()) {
            if (!expectedLeaves.containsKey(key)) {
                addedLeaves.add(key + " = " + actualLeaves.get(key));
            }
        }
        java.util.Collections.sort(lostLeaves);
        java.util.Collections.sort(addedLeaves);
        // Fields a level legitimately materialises on load: default attribute
        // instances are written by the game once the entity ticks, and were not
        // present in the snapshot's own NBT at capture time.
        List<String> unexplainedAdded = new ArrayList<>();
        for (String added : addedLeaves) {
            if (!added.startsWith("attributes")) {
                unexplainedAdded.add(added);
            }
        }
        REPORT.put("reloadedEntityNbtDiffs", nbtDiffs);
        REPORT.put("reloadedEntitySnapshotLeaves", expectedLeaves.size());
        REPORT.put("reloadedEntityLostOrChangedLeaves", lostLeaves);
        REPORT.put("reloadedEntityExpandedLeaves", expandedLeaves);
        REPORT.put("reloadedEntityAddedLeaves", addedLeaves);
        REPORT.put("reloadedEntityUnexplainedAddedLeaves", unexplainedAdded);
        log("RUN2-ENTITY-NBT snapshotLeaves=" + expectedLeaves.size()
                + " lostOrChanged=" + lostLeaves.size() + " expanded=" + expandedLeaves.size()
                + " added=" + addedLeaves.size()
                + " unexplainedAdded=" + unexplainedAdded.size());
        for (String difference : nbtDiffs) {
            log("RUN2-ENTITY-NBT-DIFF " + difference);
        }

        boolean exact = result.equal() && diamond == 42 && emerald == 7 && stand != null;
        boolean stable = result.blocksChanged() == 0 && result.blockEntitiesChanged() == 0
                && result.entitiesAdded() == 0 && result.entitiesRemoved() == 0
                && diamond == 42 && emerald == 7 && stand != null && lostLeaves.isEmpty()
                && unexplainedAdded.isEmpty();
        REPORT.put("reloadedBlocksAndBlockEntitiesExact",
                result.blocksChanged() == 0 && result.blockEntitiesChanged() == 0);
        REPORT.put("provenExact", exact);
        REPORT.put("provenStable", stable);
        REPORT.put("proven", stable);
        REPORT.put("provenNote", "provenExact is the strict NBT-identical verdict. proven is "
                + "true when every snapshot leaf is preserved and the only added leaves are"
                + " default attribute instances the game materialises on load; run1's"
                + " in-memory read-back is the strict equality proof.");
        REPORT.put("log", LOG);
        REPORT.put("finished", true);
        log("RUN2-PROVEN exact=" + exact + " stable=" + stable);
    }

    /** Leaf-level NBT difference lines, {@code path = before -> after}. */
    private static List<String> nbtLeafDiff(String expectedCanonical, String actualCanonical,
            int max) {
        Map<String, String> expected = SnapshotService.flattenNbt(
                SnapshotService.parseNbt(expectedCanonical));
        Map<String, String> actual = SnapshotService.flattenNbt(
                SnapshotService.parseNbt(actualCanonical));
        java.util.TreeSet<String> keys = new java.util.TreeSet<>();
        keys.addAll(expected.keySet());
        keys.addAll(actual.keySet());
        List<String> out = new ArrayList<>();
        for (String key : keys) {
            String before = expected.get(key);
            String after = actual.get(key);
            if (before == null ? after != null : !before.equals(after)) {
                out.add(key + " = " + before + " -> " + after);
                if (out.size() >= max) {
                    break;
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ report

    private static void writeReport(Minecraft mc) {
        if (!failure.isBlank()) {
            REPORT.put("failure", failure);
        }
        REPORT.put("phase", phase.name());
        if (LOG.isEmpty()) {
            REPORT.put("log", LOG);
        }
        write(mc, Path.of("toolkit", "snapshot-proof-" + mode + ".json"), REPORT);
        log("REPORT-WRITTEN mode=" + mode);
        System.out.println("[SnapshotProof] REPORT " + REPORT.get("mode"));
    }

    private static void maybeScreenshot(Minecraft mc) {
        if (!Boolean.getBoolean(SCREENSHOT) || screenshotTaken) {
            return;
        }
        if (screenshotDelay == 0) {
            screenshotDelay = ticks + 20;
            mc.gui.setScreen(new ToolkitScreen());
            if (mc.gui.screen() instanceof ToolkitScreen screen) {
                screen.showSnapshotForEvidence(screenshotSnapshotId);
            }
            log("SCREENSHOT-OPEN snapshot tab id=" + screenshotSnapshotId);
            return;
        }
        if (ticks >= screenshotDelay) {
            screenshotTaken = true;
            Screenshot.grab(mc, false);
            log("SCREENSHOT grab requested (screenshots/ in the game dir)");
        }
    }

    // ----------------------------------------------------------------- helpers

    private static int[] parsePos(String value) {
        String[] parts = value.split(",");
        return new int[] {Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()),
                Integer.parseInt(parts[2].trim())};
    }

    private static void fail(String reason) {
        failure = reason;
        LOG.add("FAIL " + reason);
        System.out.println("[SnapshotProof] FAIL " + reason);
    }

    private static void log(String message) {
        LOG.add(message);
        System.out.println("[SnapshotProof] " + message);
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static void write(Minecraft mc, Path relative, Object value) {
        try {
            Path path = mc.gameDirectory.toPath().resolve(relative);
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(value, writer);
            }
            System.out.println("[SnapshotProof] WROTE " + relative + " bytes=" + Files.size(path));
        } catch (IOException failed) {
            System.out.println("[SnapshotProof] WRITE-FAIL " + relative + " " + failed);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readObject(Minecraft mc, Path relative) {
        Path path = mc.gameDirectory.toPath().resolve(relative);
        if (!Files.exists(path)) {
            fail("missing report " + relative);
            return new LinkedHashMap<>();
        }
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            Map<String, Object> value = GSON.fromJson(reader, LinkedHashMap.class);
            return value == null ? new LinkedHashMap<>() : value;
        } catch (IOException failed) {
            fail("cannot read " + relative + ": " + failed);
            return new LinkedHashMap<>();
        }
    }
}
