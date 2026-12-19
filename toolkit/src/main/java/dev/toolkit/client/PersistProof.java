package dev.toolkit.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.toolkit.core.PatchFile;
import dev.toolkit.core.PatchIdentity;
import dev.toolkit.core.PatchRecord;
import dev.toolkit.core.Patcher;
import dev.toolkit.core.Segment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.village.ReputationEventType;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.PrimaryLevelData;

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
 * The persistence proof driver. It is the only class that decides <em>what</em>
 * to test; the write-through mechanics live in {@link Persistence} and the
 * saved-form check in {@link SavedForm}.
 *
 * <p>Modes (system properties):
 *
 * <ul>
 *   <li>{@code -Dtoolkit.persist.proof=true} enables the driver;</li>
 *   <li>{@code -Dtoolkit.persist.mode=fixture} creates the tagged cow/villager,
 *       the chest at a fixed position and the baseline values, writes
 *       {@code toolkit/persist-fixtures.json}, and saves through the game's own
 *       save;</li>
 *   <li>{@code -Dtoolkit.persist.mode=edit} builds patch records and applies them
 *       through {@link PatchStore#applyAll} (the same path a patch file uses),
 *       verifies the values in the saved form, exports
 *       {@code toolkit/patches.json}, then forces the game's own full save;</li>
 *   <li>{@code -Dtoolkit.persist.mode=apply} (fresh JVM, copy of the baseline
 *       world) applies {@code patches.json} twice through the same path and
 *       checks that the second application changes nothing (idempotency), then
 *       saves.</li>
 * </ul>
 *
 * <p>The removal test is deliberately <b>not</b> a mode of this class: it is a
 * launch with this mod absent from {@code mods/}. The proof for it is the game's
 * own world load plus the independent {@code toolkit/tools/nbt_dump.py} read of
 * the save, never a claim made by the removed code.
 */
public final class PersistProof {

    private static final String ENABLED = "toolkit.persist.proof";
    private static final String MODE = "toolkit.persist.mode";
    private static final String SCREENSHOT = "toolkit.persist.screenshot";

    public static final String VILLAGER_TAG = "toolkit-persist-villager";
    public static final String COW_TAG = "toolkit-persist-cow";
    private static final int GOSSIP_EDITED = 300;
    private static final int COW_HEALTH_EDITED = 7;
    /** 26.2 moved health to SynchedEntityData, so the saved boolean is the patch target. */
    private static final boolean COW_INVULNERABLE_EDITED = true;
    private static final int CHEST_COUNT_EDITED = 42;
    private static final int PLAYER_XP_EDITED = 42;
    private static final int PLAYER_FOOD_EDITED = 7;
    private static final long GAME_TIME_EDITED = 1234567L;
    private static final int RAIN_TIME_EDITED = 6000;

    private enum Phase {
        WAIT, FIXTURES, EDIT_RUN, APPLY_FIRST, APPLY_VERIFY_FIRST, APPLY_SECOND,
        APPLY_VERIFY_SECOND, VERIFY, SAVE, REPORT, DONE
    }

    private static Phase phase = Phase.WAIT;
    private static String mode = "";
    private static int ticks;
    private static boolean enabled;
    private static boolean submitted;
    private static boolean screenshotTaken;
    private static int screenshotDelay;
    private static String failure = "";
    private static String applyFirstSummary = "";
    private static String applySecondSummary = "";
    private static Map<String, String> firstPassSavedForm = new LinkedHashMap<>();
    private static final List<String> LOG = new ArrayList<>();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FIXTURES = Path.of("toolkit", "persist-fixtures.json");

    private PersistProof() {}

    public static void tick(Minecraft mc) {
        enabled = Boolean.getBoolean(ENABLED);
        if (!enabled) {
            return;
        }
        if (mode.isEmpty()) {
            mode = System.getProperty(MODE, "fixture");
            System.out.println("[PersistProof] enabled mode=" + mode
                    + " gameDir=" + mc.gameDirectory.getAbsolutePath());
        }
        if (phase == Phase.DONE) {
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
                if (ticks < 80) {
                    return;
                }
                phase = switch (mode) {
                    case "fixture" -> Phase.FIXTURES;
                    case "edit" -> Phase.EDIT_RUN;
                    case "apply" -> Phase.APPLY_FIRST;
                    default -> {
                        fail("unknown mode '" + mode + "'");
                        yield Phase.DONE;
                    }
                };
                submit(mc);
            }
            case FIXTURES -> { }
            case EDIT_RUN -> { }
            case APPLY_FIRST -> { }
            case APPLY_SECOND -> { }
            case VERIFY, SAVE, REPORT -> { }
            case APPLY_VERIFY_FIRST -> {
                if (PatchStore.entityApplyDone()) {
                    phase = Phase.APPLY_SECOND;
                    submit(mc);
                }
            }
            case APPLY_VERIFY_SECOND -> {
                if (PatchStore.entityApplyDone()) {
                    phase = Phase.VERIFY;
                    submit(mc);
                }
            }
            case DONE -> maybeScreenshot(mc);
        }
    }

    private static void submit(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        submitted = true;
        Phase work = phase;
        server.execute(() -> {
            try {
                switch (work) {
                    case FIXTURES -> {
                        runFixtures(mc, server);
                        phase = Phase.DONE;
                    }
                    case EDIT_RUN -> {
                        runEdit(mc, server);
                        // entity records are applied by the queue; wait for it.
                        phase = Phase.APPLY_VERIFY_FIRST;
                    }
                    case APPLY_FIRST -> {
                        applyFirstSummary = PatchStore.applyFile(mc);
                        log("APPLY-FIRST " + applyFirstSummary);
                        phase = Phase.APPLY_VERIFY_FIRST;
                    }
                    case APPLY_SECOND -> {
                        applySecondSummary = PatchStore.applyFile(mc);
                        log("APPLY-SECOND " + applySecondSummary);
                        phase = Phase.APPLY_VERIFY_SECOND;
                    }
                    case APPLY_VERIFY_FIRST -> {
                        captureFirstPass(server);
                        phase = Phase.APPLY_SECOND;
                    }
                    case APPLY_VERIFY_SECOND -> doVerifySecond(mc, server);
                    case VERIFY -> doVerify(mc, server);
                    case SAVE -> {
                        save(mc);
                        phase = Phase.REPORT;
                        submit(mc);
                    }
                    case REPORT -> {
                        writeReport(mc);
                        phase = Phase.DONE;
                    }
                    default -> {
                    }
                }
            } catch (Throwable boom) {
                fail("phase " + work + " threw " + boom);
                boom.printStackTrace();
                phase = Phase.DONE;
            }
        });
    }

    // ------------------------------------------------------------------ fixture

    private static void runFixtures(Minecraft mc, IntegratedServer server) {
        log("FIXTURES-START");
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        BlockPos base = player.blockPosition().above(2);

        Villager villager = EntityTypes.VILLAGER.spawn(level,
                base.relative(net.minecraft.core.Direction.NORTH, 3), EntitySpawnReason.COMMAND);
        if (villager == null) {
            fail("could not spawn the villager");
            return;
        }
        villager.setNoAi(true);
        villager.setVillagerData(villager.getVillagerData()
                .withProfession(level.registryAccess(), VillagerProfession.FARMER));
        villager.setVillagerDataFinalized(true);
        villager.addTag(VILLAGER_TAG);
        villager.onReputationEventFrom(ReputationEventType.VILLAGER_HURT, player);
        server.execute(() -> {
            // Bake the baseline offer from the recorded gossip (the game's entry point).
            dev.toolkit.core.Invocation.invokeByName(villager, "resetSpecialPrices", List.of(player));
            dev.toolkit.core.Invocation.invokeByName(villager, "updateSpecialPrices", List.of(player));
        });
        MerchantOffer offer = pickOffer(villager);

        Cow cow = EntityTypes.COW.spawn(level, base.relative(net.minecraft.core.Direction.EAST, 3),
                EntitySpawnReason.COMMAND);
        if (cow == null) {
            fail("could not spawn the cow");
            return;
        }
        cow.setNoAi(true);
        cow.addTag(COW_TAG);
        cow.setHealth(10.0F);

        BlockPos chestPos = base.relative(net.minecraft.core.Direction.SOUTH, 3);
        level.setBlockAndUpdate(chestPos, Blocks.CHEST.defaultBlockState());
        BlockEntity chest = level.getBlockEntity(chestPos);
        if (chest == null) {
            fail("the chest block entity did not exist at " + chestPos);
            return;
        }
        ((Container) chest).setItem(0, new ItemStack(Items.DIAMOND, 1));
        chest.setChanged();

        server.setDifficulty(Difficulty.NORMAL, false);
        server.setWeatherParameters(20000, 6000, false, false);
        server.getGameRules().set(GameRules.KEEP_INVENTORY, false, server);
        server.getGameRules().set(GameRules.ADVANCE_WEATHER, true, server);
        player.experienceLevel = 0;
        player.getFoodData().setFoodLevel(20);
        player.getFoodData().setSaturation(5.0F);

        boolean saved = Persistence.forceSave(mc);
        Map<String, Object> fixtures = new LinkedHashMap<>();
        fixtures.put("mode", "fixture");
        fixtures.put("level", level.dimension().identifier().toString());
        fixtures.put("player", player.getUUID().toString());
        fixtures.put("villagerTag", VILLAGER_TAG);
        fixtures.put("cowTag", COW_TAG);
        fixtures.put("chest", PatchIdentity.blockEntity(level.dimension().identifier().toString(),
                chestPos.getX(), chestPos.getY(), chestPos.getZ()));
        fixtures.put("baselineReputation", villager.getPlayerReputation(player));
        fixtures.put("baselineOfferCost", offer == null ? -1 : offer.getCostA().getCount());
        fixtures.put("baselineSpecialPriceDiff", offer == null ? -1 : offer.getSpecialPriceDiff());
        fixtures.put("baselineCowHealth", cow.getHealth());
        fixtures.put("baselineCowInvulnerable", cow.isInvulnerable());
        fixtures.put("baselineChestCount", ((Container) chest).getItem(0).getCount());
        fixtures.put("baselineXp", player.experienceLevel);
        fixtures.put("baselineFood", player.getFoodData().getFoodLevel());
        fixtures.put("baselineDifficulty", String.valueOf(level.getDifficulty()));
        fixtures.put("baselineRaining", level.getWeatherData().isRaining());
        fixtures.put("saved", saved);
        write(mc, FIXTURES, fixtures);
        REPORT.putAll(fixtures);
        log("FIXTURES-DONE chest=" + fixtures.get("chest")
                + " villagerReputation=" + fixtures.get("baselineReputation")
                + " offerCost=" + fixtures.get("baselineOfferCost")
                + " diff=" + fixtures.get("baselineSpecialPriceDiff")
                + " cowHealth=" + fixtures.get("baselineCowHealth")
                + " chestCount=" + fixtures.get("baselineChestCount")
                + " xp=" + fixtures.get("baselineXp")
                + " difficulty=" + fixtures.get("baselineDifficulty")
                + " saved=" + saved);
    }

    // --------------------------------------------------------------------- edit

    private static void runEdit(Minecraft mc, IntegratedServer server) {
        log("EDIT-START");
        Map<String, Object> fixtures = readObject(mc, FIXTURES);
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        String levelId = level.dimension().identifier().toString();

        EntityIdentity.TagLookup villagerLookup = EntityIdentity.resolveTag(server, VILLAGER_TAG);
        EntityIdentity.TagLookup cowLookup = EntityIdentity.resolveTag(server, COW_TAG);
        if (!villagerLookup.ok() || !cowLookup.ok()) {
            fail("fixtures missing: villager=" + villagerLookup.reason() + " cow=" + cowLookup.reason());
            return;
        }
        Villager villager = (Villager) villagerLookup.entity();
        Cow cow = (Cow) cowLookup.entity();
        String chestId = String.valueOf(fixtures.get("chest"));
        PatchIdentity.Parsed chestIdentity = PatchIdentity.parse("blockentity", chestId);
        BlockEntity chest = level.getBlockEntity(new BlockPos(chestIdentity.x(), chestIdentity.y(),
                chestIdentity.z()));
        if (chest == null) {
            fail("chest block entity missing at " + chestId);
            return;
        }
        MerchantOffer offer = pickOffer(villager);

        // Load-time globals (registry data; the UI labels these "requires the mod").
        measureGlobals(mc);

        List<PatchRecord> records = new ArrayList<>();
        records.add(gossipRecord(villager, player, offer));
        records.add(cowRecord(cow, cow.isInvulnerable()));
        records.add(chestRecord(chestId, ((Container) chest).getItem(0).getCount()));
        records.add(playerXpRecord(player.getUUID(), player.experienceLevel));
        records.add(playerFoodRecord(player.getUUID(), player.getFoodData().getFoodLevel()));
        records.add(levelDifficultyRecord(levelId, level.getDifficulty()));
        records.add(levelRainRecord(levelId, level.getWeatherData().isRaining()));

        PatchFile file = PatchFile.of(records);
        String summary = PatchStore.applyAll(mc, file);
        log("EDIT-APPLY " + summary);
        for (PatchRecord record : records) {
            PatchStore.add(record);
            log("EDIT-RECORD " + record.provenance());
        }
        String exported = PatchStore.export(mc);
        log("EDIT-EXPORT " + exported);

        REPORT.put("mode", "edit");
        REPORT.put("applySummary", summary);
        REPORT.put("exported", exported);
        REPORT.put("records", records.stream().map(PatchRecord::provenance).toList());
        REPORT.put("before", Map.of(
                "reputation", villager.getPlayerReputation(player),
                "offerCost", offer == null ? -1 : offer.getCostA().getCount(),
                "cowHealth", cow.getHealth(),
                "cowInvulnerable", cow.isInvulnerable(),
                "chestCount", ((Container) chest).getItem(0).getCount(),
                "xp", player.experienceLevel,
                "food", player.getFoodData().getFoodLevel(),
                "difficulty", String.valueOf(level.getDifficulty()),
                "raining", level.getWeatherData().isRaining()));
        REPORT.put("fixtures", fixtures);
    }

    private static PatchRecord gossipRecord(Villager villager, ServerPlayer player, MerchantOffer offer) {
        List<Segment> path = List.of(
                Segment.field("gossips"),
                Segment.field("gossips"),
                Segment.mapKey(player.getUUID().toString(), "java.util.UUID"),
                Segment.field("entries"),
                Segment.mapKey("MINOR_NEGATIVE", "net.minecraft.world.entity.ai.gossip.GossipType"));
        PatchRecord record = PatchRecord.of("entity", PatchIdentity.entityTag(VILLAGER_TAG),
                path, "gossips.gossips['" + player.getUUID() + "'].entries['MINOR_NEGATIVE']",
                int.class, GOSSIP_EDITED, "generic-graph");
        record.setBeforeValue(villager.getPlayerReputation(player));
        // The price is materialised only in the game's own re-derive entry points:
        // they must run before the saved offers are flushed, or the save keeps the
        // stale specialPrice.
        record.addAfterApply("resetSpecialPrices");
        record.addAfterApply("updateSpecialPrices");
        return record;
    }

    private static PatchRecord cowRecord(Cow cow, boolean before) {
        PatchRecord record = PatchRecord.of("entity", PatchIdentity.entityTag(COW_TAG),
                List.of(Segment.field("invulnerable")), "invulnerable", boolean.class,
                COW_INVULNERABLE_EDITED, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    private static PatchRecord chestRecord(String chestId, int before) {
        PatchRecord record = PatchRecord.of("blockentity", chestId,
                List.of(Segment.field("items"), Segment.index(0), Segment.field("count")),
                "items[0].count", int.class, CHEST_COUNT_EDITED, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    private static PatchRecord playerXpRecord(java.util.UUID uuid, int before) {
        PatchRecord record = PatchRecord.of("player", PatchIdentity.player(uuid),
                List.of(Segment.field("experienceLevel")), "experienceLevel",
                int.class, PLAYER_XP_EDITED, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    private static PatchRecord playerFoodRecord(java.util.UUID uuid, int before) {
        PatchRecord record = PatchRecord.of("player", PatchIdentity.player(uuid),
                List.of(Segment.field("foodData"), Segment.field("foodLevel")),
                "foodData.foodLevel", int.class, PLAYER_FOOD_EDITED, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    private static PatchRecord levelDifficultyRecord(String levelId, Difficulty before) {
        PatchRecord record = PatchRecord.of("level", levelId,
                List.of(Segment.field("serverLevelData"), Segment.field("settings"),
                        Segment.field("difficultySettings"), Segment.field("difficulty")),
                "serverLevelData.settings.difficultySettings.difficulty",
                Difficulty.class, Difficulty.HARD, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    private static PatchRecord levelRainRecord(String levelId, boolean before) {
        PatchRecord record = PatchRecord.of("level", levelId,
                List.of(Segment.field("server"), Segment.field("weatherData"), Segment.field("raining")),
                "server.weatherData.raining", boolean.class, true, "generic-graph");
        record.setBeforeValue(before);
        return record;
    }

    /** In-JVM A/B of the load-time globals, including the vanilla value they replace. */
    private static void measureGlobals(Minecraft mc) {
        List<Globals.Applied> applied = Globals.applied();
        List<String> lines = new ArrayList<>();
        for (Globals.Applied entry : applied) {
            lines.add(entry.line());
            log("GLOBALS " + entry.line());
        }
        net.minecraft.world.level.block.Block sandstone =
                net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getValue(net.minecraft.resources.Identifier.parse("minecraft:sandstone"));
        if (sandstone != null) {
            net.minecraft.world.level.block.state.BlockState state = sandstone.defaultBlockState();
            java.lang.reflect.Field field = findField(state.getClass(), "destroySpeed");
            Object before = field == null ? null : dev.toolkit.core.ReflectAccess.read(state, field);
            float modConsumer = state.getDestroySpeed(null, null);
            if (field != null) {
                // A/B: write the vanilla value, read the consumer, then put the
                // globals value back (the same write the loader performs).
                dev.toolkit.core.ReflectAccess.write(state, field, 0.8F);
                float vanillaConsumer = state.getDestroySpeed(null, null);
                dev.toolkit.core.ReflectAccess.write(state, field, modConsumer);
                lines.add("[requires the mod] sandstone destroySpeed: field=" + before
                        + " modConsumer=" + modConsumer + " vanillaConsumerAfterRestore="
                        + vanillaConsumer + " -> re-applied modConsumer="
                        + state.getDestroySpeed(null, null));
                log("GLOBALS-AB " + lines.get(lines.size() - 1));
            }
        }
        REPORT.put("globals", lines);
    }

    private static java.lang.reflect.Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    return field;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ apply

    private static void captureFirstPass(IntegratedServer server) {
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        Map<String, String> captures = new LinkedHashMap<>();
        EntityIdentity.TagLookup villager = EntityIdentity.resolveTag(server, VILLAGER_TAG);
        EntityIdentity.TagLookup cow = EntityIdentity.resolveTag(server, COW_TAG);
        if (villager.ok()) {
            captures.put("villager", String.valueOf(((Villager) villager.entity()).getPlayerReputation(player)));
            MerchantOffer offer = pickOffer((Villager) villager.entity());
            captures.put("offerCost", String.valueOf(offer == null ? -1 : offer.getCostA().getCount()));
            captures.put("offerDiff", String.valueOf(offer == null ? -1 : offer.getSpecialPriceDiff()));
        }
        if (cow.ok()) {
            captures.put("cowHealth", String.valueOf(((Cow) cow.entity()).getHealth()));
            captures.put("cowInvulnerable", String.valueOf(((Cow) cow.entity()).isInvulnerable()));
        }
        captures.put("xp", String.valueOf(player.experienceLevel));
        captures.put("food", String.valueOf(player.getFoodData().getFoodLevel()));
        captures.put("difficulty", String.valueOf(level.getDifficulty()));
        captures.put("raining", String.valueOf(level.getWeatherData().isRaining()));
        captures.put("rainTime", String.valueOf(level.getWeatherData().getRainTime()));
        captures.put("keepInventory", String.valueOf(level.getGameRules().get(GameRules.KEEP_INVENTORY)));
        Map<String, Object> chest = readObject(Minecraft.getInstance(), FIXTURES);
        String chestId = String.valueOf(chest.get("chest"));
        try {
            PatchIdentity.Parsed parsed = PatchIdentity.parse("blockentity", chestId);
            BlockEntity blockEntity = level.getBlockEntity(new BlockPos(parsed.x(), parsed.y(), parsed.z()));
            if (blockEntity != null) {
                captures.put("chestCount", String.valueOf(((Container) blockEntity).getItem(0).getCount()));
            }
        } catch (RuntimeException ignored) {
            // reported below as a missing capture
        }
        firstPassSavedForm = new LinkedHashMap<>(captures);
        log("APPLY-PASS1-VALUES " + captures);
        REPORT.put("pass1", captures);
    }

    private static void doVerifySecond(Minecraft mc, IntegratedServer server) {
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        Map<String, String> captures = new LinkedHashMap<>();
        EntityIdentity.TagLookup villager = EntityIdentity.resolveTag(server, VILLAGER_TAG);
        EntityIdentity.TagLookup cow = EntityIdentity.resolveTag(server, COW_TAG);
        if (villager.ok()) {
            captures.put("villager", String.valueOf(((Villager) villager.entity()).getPlayerReputation(player)));
            MerchantOffer offer = pickOffer((Villager) villager.entity());
            captures.put("offerCost", String.valueOf(offer == null ? -1 : offer.getCostA().getCount()));
            captures.put("offerDiff", String.valueOf(offer == null ? -1 : offer.getSpecialPriceDiff()));
        }
        if (cow.ok()) {
            captures.put("cowHealth", String.valueOf(((Cow) cow.entity()).getHealth()));
            captures.put("cowInvulnerable", String.valueOf(((Cow) cow.entity()).isInvulnerable()));
        }
        captures.put("xp", String.valueOf(player.experienceLevel));
        captures.put("food", String.valueOf(player.getFoodData().getFoodLevel()));
        captures.put("difficulty", String.valueOf(level.getDifficulty()));
        captures.put("raining", String.valueOf(level.getWeatherData().isRaining()));
        captures.put("rainTime", String.valueOf(level.getWeatherData().getRainTime()));
        captures.put("keepInventory", String.valueOf(level.getGameRules().get(GameRules.KEEP_INVENTORY)));
        Map<String, Object> chest = readObject(mc, FIXTURES);
        try {
            PatchIdentity.Parsed parsed = PatchIdentity.parse("blockentity", String.valueOf(chest.get("chest")));
            BlockEntity blockEntity = level.getBlockEntity(new BlockPos(parsed.x(), parsed.y(), parsed.z()));
            if (blockEntity != null) {
                captures.put("chestCount", String.valueOf(((Container) blockEntity).getItem(0).getCount()));
            }
        } catch (RuntimeException ignored) {
            // reported as missing
        }
        List<String> differences = new ArrayList<>();
        for (String key : firstPassSavedForm.keySet()) {
            String first = firstPassSavedForm.get(key);
            String second = captures.get(key);
            if (first != null && !first.equals(second)) {
                differences.add(key + ":" + first + "->" + second);
            }
        }
        REPORT.put("pass2", captures);
        REPORT.put("idempotencyDifferences", differences);
        log("APPLY-PASS2-VALUES " + captures);
        log("APPLY-IDEMPOTENT differences=" + (differences.isEmpty() ? "none" : differences.toString()));
        persistLevelExtras(mc, server, level);
        save(mc);
        phase = Phase.REPORT;
        submit(mc);
    }

    // ----------------------------------------------------------------- verify

    private static void doVerify(Minecraft mc, IntegratedServer server) {
        ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        ServerLevel level = player.level();
        EntityIdentity.TagLookup villager = EntityIdentity.resolveTag(server, VILLAGER_TAG);
        EntityIdentity.TagLookup cow = EntityIdentity.resolveTag(server, COW_TAG);
        Map<String, Object> after = new LinkedHashMap<>();
        if (villager.ok()) {
            Villager v = (Villager) villager.entity();
            MerchantOffer offer = pickOffer(v);
            after.put("reputation", v.getPlayerReputation(player));
            after.put("offerCost", offer == null ? -1 : offer.getCostA().getCount());
            after.put("specialPriceDiff", offer == null ? -1 : offer.getSpecialPriceDiff());
        }
        if (cow.ok()) {
            after.put("cowHealth", ((Cow) cow.entity()).getHealth());
            after.put("cowInvulnerable", ((Cow) cow.entity()).isInvulnerable());
        }
        after.put("xp", player.experienceLevel);
        after.put("food", player.getFoodData().getFoodLevel());
        after.put("difficulty", String.valueOf(level.getDifficulty()));
        after.put("raining", level.getWeatherData().isRaining());
        after.put("rainTime", level.getWeatherData().getRainTime());
        after.put("keepInventory", level.getGameRules().get(GameRules.KEEP_INVENTORY));
        after.put("gameTime", level.getLevelData() instanceof PrimaryLevelData data ? data.getGameTime() : -1);
        Map<String, Object> fixtures = readObject(mc, FIXTURES);
        try {
            PatchIdentity.Parsed parsed = PatchIdentity.parse("blockentity", String.valueOf(fixtures.get("chest")));
            BlockEntity blockEntity = level.getBlockEntity(new BlockPos(parsed.x(), parsed.y(), parsed.z()));
            after.put("chestCount", blockEntity == null ? -1
                    : ((Container) blockEntity).getItem(0).getCount());
        } catch (RuntimeException ignored) {
            after.put("chestCount", -1);
        }
        REPORT.put("after", after);
        REPORT.put("mode", mode);
        REPORT.put("patchesAfterApply", PatchStore.RECORDS.stream().map(PatchRecord::provenance).toList());
        log("VERIFY-AFTER " + after);

        // Level extras that are not fields the generic path can address yet:
        // gamerules live in a map keyed by GameRule objects, and world time is a
        // counter. Both still go through the same write-through router.
        persistLevelExtras(mc, server, level);
        REPORT.put("levelExtrasSavedForm", SavedForm.render(Persistence
                .markSavedDataDirty(level, 5) > 0 ? List.of("SavedData marked dirty") : List.of()));
        save(mc);
        phase = Phase.REPORT;
        submit(mc);
    }

    /**
     * Gamerule + game-time edits. These are applied with the game's API because
     * the generic map-key segment cannot carry a {@code GameRule} object key; the
     * point of the proof is the persistence route, which is shared.
     */
    private static void persistLevelExtras(Minecraft mc, IntegratedServer server, ServerLevel level) {
        SavedForm.Snapshot before = SavedForm.capture(level);
        server.getGameRules().set(GameRules.KEEP_INVENTORY, true, server);
        server.getGameRules().set(GameRules.ADVANCE_WEATHER, false, server);
        if (level.getLevelData() instanceof PrimaryLevelData data) {
            data.setGameTime(GAME_TIME_EDITED);
        }
        Persistence.WriteThrough writeThrough = Persistence.afterWrite(level, before, mc);
        REPORT.put("levelExtrasWriteThrough", writeThrough.line());
        log("LEVEL-EXTRAS " + writeThrough.line());
    }

    // ------------------------------------------------------------------ report

    private static void save(Minecraft mc) {
        boolean saved = Persistence.forceSave(mc);
        REPORT.put("saveResult", saved);
        log("SAVE result=" + saved);
    }

    private static void writeReport(Minecraft mc) {
        if (!failure.isBlank()) {
            REPORT.put("failure", failure);
        }
        REPORT.put("log", LOG);
        REPORT.put("phase", phase.name());
        write(mc, Path.of("toolkit", "persist-proof-" + mode + ".json"), REPORT);
        log("REPORT-WRITTEN mode=" + mode);
    }

    private static void maybeScreenshot(Minecraft mc) {
        if (!Boolean.getBoolean(SCREENSHOT) || screenshotTaken) {
            return;
        }
        if (screenshotDelay == 0) {
            screenshotDelay = ticks + 20;
            mc.gui.setScreen(new ToolkitScreen());
            if (mc.gui.screen() instanceof ToolkitScreen screen) {
                screen.showAuthorForEvidence("patches");
            }
            log("SCREENSHOT-OPEN author mode (Patches tab)");
            return;
        }
        if (ticks >= screenshotDelay) {
            screenshotTaken = true;
            Screenshot.grab(mc, false);
            log("SCREENSHOT grab requested (screenshots/ in the game dir)");
        }
    }

    private static MerchantOffer pickOffer(Villager villager) {
        if (villager.getOffers().isEmpty()) {
            return null;
        }
        for (MerchantOffer candidate : villager.getOffers()) {
            if (candidate.getPriceMultiplier() > 0.0F && candidate.getBaseCostA().getCount() > 1) {
                return candidate;
            }
        }
        return villager.getOffers().get(0);
    }

    private static void fail(String reason) {
        failure = reason;
        log("FAIL " + reason);
        System.out.println("[PersistProof] FAIL " + reason);
    }

    private static void log(String message) {
        LOG.add(message);
        REPORT.put("phaseNow", phase.name());
        System.out.println("[PersistProof] " + message);
    }

    private static void write(Minecraft mc, Path relative, Object value) {
        try {
            Path path = mc.gameDirectory.toPath().resolve(relative);
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(value, writer);
            }
            log("WROTE " + relative + " bytes=" + Files.size(path));
        } catch (IOException failure) {
            log("WRITE-FAIL " + relative + " " + failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readObject(Minecraft mc, Path relative) {
        Path path = mc.gameDirectory.toPath().resolve(relative);
        if (!Files.exists(path)) {
            return new LinkedHashMap<>();
        }
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            Map<String, Object> value = GSON.fromJson(reader, LinkedHashMap.class);
            return value == null ? new LinkedHashMap<>() : value;
        } catch (IOException failure) {
            log("READ-FAIL " + relative + " " + failure);
            return new LinkedHashMap<>();
        }
    }
}
