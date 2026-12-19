package dev.toolkit.client;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.toolkit.ToolkitMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game measured proof of the prediction layer. Enabled only by
 * {@code -Dtoolkit.predict.proof=true}.
 *
 * <p>One launch, two predictions, each compared against the real action:
 * <ol>
 *   <li><b>enchanting</b>: place an enchanting table with 15 bookshelves, put a
 *       diamond sword and lapis in a real {@link EnchantmentMenu}, predict all
 *       three offers with the menu's synced seed, then take the offer through
 *       the normal client packet path ({@code handleInventoryButtonClick}) and
 *       compare the applied enchantments item for item;</li>
 *   <li><b>container loot</b>: place a chest with a vanilla loot table and a
 *       fixed {@code lootTableSeed}, predict the contents BEFORE opening it
 *       with the game's own {@code LootTable.fill}, then right-click the chest
 *       with the normal client packet path and diff the opened menu contents
 *       against the prediction, item for item and count for count.</li>
 * </ol>
 *
 * <p>Also logs the two things the availability matrix claims: the client's
 * synced menu seed equals the server player's seed (so enchanting is
 * predictable on a remote server too), and the client-side chest block entity
 * carries no loot table/seed (so the loot prediction exists only because the
 * integrated server is in this same process).
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class PredictProof {

    private static final String ENABLED = "toolkit.predict.proof";
    private static final long LOOT_SEED = 0x5EED_1234L;
    private static final String LOOT_TABLE = "chests/simple_dungeon";

    private enum Phase {
        WAIT_WORLD,
        SETUP,
        OPEN_TABLE,
        FILL_TABLE,
        ENCHANT_PREDICT,
        ENCHANT_SCREEN,
        ENCHANT_CLICK,
        ENCHANT_COMPARE,
        SERVER_VIEW,
        SERVER_SCREEN,
        LOOT_PREDICT,
        LOOT_SCREEN,
        LOOT_OPEN,
        LOOT_COMPARE,
        LOOT_SERVER,
        DONE,
        FAILED
    }

    private static Phase phase = Phase.WAIT_WORLD;
    private static int waitTicks;
    private static int attempts;
    private static String failure = "";

    private static BlockPos tablePos;
    private static BlockPos chestPos;
    private static BlockPos spawnerPos;

    // server-side results, written on the server thread and read on the client
    private static volatile boolean setupDone;
    private static volatile String setupError;
    private static volatile int serverPlayerSeed;
    private static volatile int serverMenuSeed;
    private static volatile boolean menuOpened;
    private static volatile boolean tableFilled;
    private static volatile String fillError;
    private static volatile List<dev.toolkit.core.predict.LootItem> serverChestItems = List.of();
    private static volatile boolean clientChestHadNoSeed;

    // enchanting
    private static dev.toolkit.core.predict.Prediction enchantPrediction;
    private static int chosenSlot = -1;
    private static Map<String, Integer> actualEnchantments = Map.of();
    private static boolean enchantMatched;
    private static boolean seedMatched;
    private static String beforeItem = "";
    private static String afterItem = "";

    // loot
    private static dev.toolkit.core.predict.Prediction lootPrediction;
    private static List<dev.toolkit.core.predict.LootItem> actualLoot = List.of();
    private static boolean lootMatched;

    // "what the server sent" (Layer 1 visibility)
    private static ServerDataView.View spawnerView;
    private static ServerDataView.View chestView;
    private static boolean spawnerHasSpawnData;
    private static boolean spawnerHasPotentials;
    private static boolean chestTagEmpty;

    private static int screenshotIndex;

    private PredictProof() {}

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
                        // The prediction screen carries long, checkable lines
                        // (method, seed, source); at the auto GUI scale the
                        // 1280x720 window picks scale 3 and they get clipped.
                        // This is a disposable evidence game dir, so pin the
                        // scale to 2 for a legible screenshot.
                        mc.options.guiScale().set(2);
                        mc.resizeGui();
                        phase = Phase.SETUP;
                        log("START singleplayer integrated server present;"
                                + " guiScale=2 width=" + mc.getWindow().getGuiScaledWidth()
                                + " height=" + mc.getWindow().getGuiScaledHeight());
                    }
                }
                case SETUP -> {
                    if (!setupDone) {
                        setup(server, mc);
                        return;
                    }
                    if (setupError != null) {
                        fail("fixture setup: " + setupError);
                        return;
                    }
                    if (++waitTicks >= 10) {
                        waitTicks = 0;
                        phase = Phase.OPEN_TABLE;
                    }
                }
                case OPEN_TABLE -> {
                    if (!menuOpened) {
                        openTable(server, mc);
                        return;
                    }
                    if (++waitTicks >= 10) {
                        waitTicks = 0;
                        phase = Phase.FILL_TABLE;
                    }
                }
                case FILL_TABLE -> {
                    if (!tableFilled) {
                        fillTable(server, mc);
                        return;
                    }
                    if (fillError != null) {
                        fail("filling the enchanting slots: " + fillError);
                        return;
                    }
                    if (++waitTicks >= 10) {
                        waitTicks = 0;
                        phase = Phase.ENCHANT_PREDICT;
                        log("TABLE ready at " + tablePos.toShortString()
                                + " chest at " + chestPos.toShortString()
                                + " serverSeed=" + serverPlayerSeed + " serverMenuSeed=" + serverMenuSeed);
                    }
                }
                case ENCHANT_PREDICT -> {
                    if (++waitTicks < 10) {
                        return;
                    }
                    waitTicks = 0;
                    if (!(mc.player.containerMenu instanceof EnchantmentMenu menu)) {
                        fail("the client is not in an EnchantmentMenu (got "
                                + mc.player.containerMenu.getClass().getSimpleName() + ")");
                        return;
                    }
                    beforeItem = describeItem(mc.player.containerMenu.getSlot(0).getItem());
                    enchantPrediction = PredictionService.enchant(mc);
                    seedMatched = menu.getEnchantmentSeed() == serverPlayerSeed;
                    log("ENCHANT seed clientMenu=" + menu.getEnchantmentSeed()
                            + " serverPlayer=" + serverPlayerSeed
                            + " serverMenu=" + serverMenuSeed
                            + " same=" + seedMatched
                            + " costs=" + menu.costs[0] + "," + menu.costs[1] + "," + menu.costs[2]);
                    log("ENCHANT beforeItem=" + beforeItem);
                    if (!enchantPrediction.exact()) {
                        fail("enchantment prediction unavailable: " + enchantPrediction.confidenceLine());
                        return;
                    }
                    for (String line : enchantPrediction.lines()) {
                        log("ENCHANT prediction " + line);
                    }
                    for (String line : enchantPrediction.verification()) {
                        log("ENCHANT verify " + line);
                    }
                    // Take the most expensive enabled offer.
                    int best = -1;
                    for (int slot = 0; slot < 3; slot++) {
                        if (menu.costs[slot] > 0 && (best < 0 || menu.costs[slot] > menu.costs[best])) {
                            best = slot;
                        }
                    }
                    if (best < 0) {
                        fail("no enabled enchanting offer to take");
                        return;
                    }
                    chosenSlot = best;
                    mc.gui.setScreen(new PredictionScreen(PredictionScreen.Tab.ENCHANTING));
                    phase = Phase.ENCHANT_SCREEN;
                }
                case ENCHANT_SCREEN -> {
                    // 5 s: let the "new recipe" toast clear so it does not cover
                    // the screen being photographed.
                    if (++waitTicks >= 100) {
                        waitTicks = 0;
                        screenshot(mc, "01-prediction-enchant");
                        phase = Phase.ENCHANT_CLICK;
                    }
                }
                case ENCHANT_CLICK -> {
                    // The real path: send the button-click packet; the server's
                    // EnchantmentMenu.clickMenuButton does the enchanting.
                    EnchantmentMenu menu = (EnchantmentMenu) mc.player.containerMenu;
                    log("ENCHANT click containerId=" + menu.containerId + " slot=" + (chosenSlot + 1)
                            + " cost=" + menu.costs[chosenSlot]);
                    mc.gameMode.handleInventoryButtonClick(menu.containerId, chosenSlot);
                    phase = Phase.ENCHANT_COMPARE;
                    waitTicks = 0;
                }
                case ENCHANT_COMPARE -> {
                    if (++waitTicks < 15) {
                        return;
                    }
                    waitTicks = 0;
                    EnchantmentMenu menu = (EnchantmentMenu) mc.player.containerMenu;
                    ItemStack after = menu.getSlot(0).getItem();
                    afterItem = describeItem(after);
                    actualEnchantments = enchantmentMap(after);
                    Map<String, Integer> predicted = new LinkedHashMap<>();
                    for (dev.toolkit.core.predict.EnchantEntry entry
                            : enchantPrediction.offers().get(chosenSlot).entries()) {
                        predicted.put(entry.id(), entry.level());
                    }
                    enchantMatched = predicted.equals(actualEnchantments);
                    log("ENCHANT afterItem=" + afterItem);
                    log("ENCHANT predicted=" + predicted + " actual=" + actualEnchantments
                            + " matched=" + enchantMatched);
                    log("ENCHANT_RESULT seedMatch=" + seedMatched
                            + " clueVerified=" + allCluesVerified(enchantPrediction)
                            + " matched=" + enchantMatched);
                    mc.gui.setScreen(null);
                    phase = Phase.SERVER_VIEW;
                }
                case SERVER_VIEW -> {
                    if (++waitTicks < 5) {
                        return;
                    }
                    waitTicks = 0;
                    // Layer 1: read what the server already synchronised.
                    spawnerView = ServerDataView.read(mc, spawnerPos);
                    chestView = ServerDataView.read(mc, chestPos);
                    spawnerHasSpawnData = spawnerView.lines().stream()
                            .anyMatch(line -> line.contains("SpawnData in the update tag:")
                                    && line.contains("zombie"));
                    spawnerHasPotentials = spawnerView.lines().stream()
                            .anyMatch(line -> line.contains("SpawnPotentials present in the update tag: true"));
                    chestTagEmpty = !chestView.hasTag();
                    log("SERVERDATA spawner hasTag=" + spawnerView.hasTag()
                            + " spawnDataZombie=" + spawnerHasSpawnData
                            + " spawnPotentialsPresent=" + spawnerHasPotentials);
                    for (String line : spawnerView.lines()) {
                        log("SERVERDATA spawner " + line);
                    }
                    log("SERVERDATA chest hasTag=" + chestView.hasTag()
                            + " emptyUpdateTag=" + chestTagEmpty);
                    for (String line : chestView.lines()) {
                        log("SERVERDATA chest " + line);
                    }
                    mc.gui.setScreen(new PredictionScreen(PredictionScreen.Tab.SERVER_DATA, spawnerPos));
                    phase = Phase.SERVER_SCREEN;
                }
                case SERVER_SCREEN -> {
                    if (++waitTicks >= 100) {
                        waitTicks = 0;
                        screenshot(mc, "03-prediction-server-data");
                        mc.gui.setScreen(null);
                        phase = Phase.LOOT_PREDICT;
                    }
                }
                case LOOT_PREDICT -> {
                    if (++waitTicks < 5) {
                        return;
                    }
                    waitTicks = 0;
                    clientChestHadNoSeed = clientBlockEntityHasNoSeed(mc, chestPos);
                    log("LOOT clientBlockEntityHasLootSeed=" + !clientChestHadNoSeed
                            + " (false is the expected vanilla behaviour: the update tag omits it)");
                    lootPrediction = PredictionService.lootAt(mc, chestPos);
                    log("LOOT prediction status=" + lootPrediction.status().label()
                            + " confidence=\"" + lootPrediction.confidenceLine() + "\"");
                    for (String line : lootPrediction.lines()) {
                        log("LOOT prediction " + line);
                    }
                    if (!lootPrediction.exact()) {
                        fail("loot prediction unavailable: " + lootPrediction.confidenceLine());
                        return;
                    }
                    mc.gui.setScreen(new PredictionScreen(PredictionScreen.Tab.CONTAINER));
                    phase = Phase.LOOT_SCREEN;
                }
                case LOOT_SCREEN -> {
                    if (++waitTicks >= 100) {
                        waitTicks = 0;
                        screenshot(mc, "02-prediction-loot");
                        phase = Phase.LOOT_OPEN;
                    }
                }
                case LOOT_OPEN -> {
                    // The real path: the ordinary right-click on the chest.
                    log("LOOT right-clicking chest at " + chestPos.toShortString());
                    mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                            new BlockHitResult(Vec3.atCenterOf(chestPos), Direction.UP, chestPos, false));
                    phase = Phase.LOOT_COMPARE;
                    waitTicks = 0;
                }
                case LOOT_COMPARE -> {
                    if (++waitTicks < 20) {
                        return;
                    }
                    waitTicks = 0;
                    if (!(mc.player.containerMenu instanceof ChestMenu chestMenu)) {
                        fail("the client did not open a ChestMenu (got "
                                + mc.player.containerMenu.getClass().getSimpleName() + ")");
                        return;
                    }
                    actualLoot = itemList(chestMenu.getContainer());
                    lootMatched = sameLoot(lootPrediction.items(), actualLoot);
                    log("LOOT opened menu, actual items=" + actualLoot.size());
                    log("LOOT predicted=" + lootPrediction.items());
                    log("LOOT actual    =" + actualLoot);
                    log("LOOT_RESULT matched=" + lootMatched);
                    // Also read the authoritative server block entity contents.
                    final ServerLevel level = serverLevel(server, mc);
                    server.execute(() -> {
                        BlockEntity blockEntity = level.getBlockEntity(chestPos);
                        serverChestItems = blockEntity instanceof Container container
                                ? itemList(container) : List.of();
                    });
                    phase = Phase.LOOT_SERVER;
                    waitTicks = 0;
                }
                case LOOT_SERVER -> {
                    if (++waitTicks < 5) {
                        return;
                    }
                    waitTicks = 0;
                    log("LOOT server block entity items=" + serverChestItems);
                    mc.gui.setScreen(null);
                    writeReport(mc);
                    phase = Phase.DONE;
                }
                default -> {
                }
            }
        } catch (Throwable failure) {
            fail(failure.toString());
        }
    }

    // --------------------------------------------------------------- fixtures

    private static void setup(IntegratedServer server, Minecraft mc) {
        server.execute(() -> {
            try {
                ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                ServerLevel level = (ServerLevel) player.level();
                BlockPos base = player.blockPosition();
                tablePos = base.relative(Direction.EAST, 3);
                chestPos = base.relative(Direction.WEST, 3);
                spawnerPos = base.relative(Direction.SOUTH, 3);

                // A small cleared arena so the bookshelf ring is really 15 power.
                for (BlockPos pos : BlockPos.betweenClosed(
                        tablePos.offset(-2, -1, -2), tablePos.offset(2, 2, 2))) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                }
                level.setBlockAndUpdate(tablePos, Blocks.ENCHANTING_TABLE.defaultBlockState());
                int shelves = 0;
                for (BlockPos offset : EnchantingTableBlock.BOOKSHELF_OFFSETS) {
                    if (shelves++ >= 15) {
                        break;
                    }
                    level.setBlockAndUpdate(tablePos.offset(offset), Blocks.BOOKSHELF.defaultBlockState());
                }

                for (BlockPos pos : BlockPos.betweenClosed(
                        chestPos.offset(-1, -1, -1), chestPos.offset(1, 2, 1))) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                }
                level.setBlockAndUpdate(chestPos, Blocks.CHEST.defaultBlockState());
                BlockEntity blockEntity = level.getBlockEntity(chestPos);
                if (!(blockEntity instanceof RandomizableContainer container)) {
                    throw new IllegalStateException("chest block entity is "
                            + (blockEntity == null ? "null" : blockEntity.getClass().getName()));
                }
                container.setLootTable(ResourceKey.create(Registries.LOOT_TABLE,
                        Identifier.withDefaultNamespace(LOOT_TABLE)), LOOT_SEED);

                // A spawner with an explicit SpawnData: the client-visible half
                // of the Layer-1 finding (SpawnData is sent, SpawnPotentials is
                // stripped by SpawnerBlockEntity.getUpdateTag).
                for (BlockPos pos : BlockPos.betweenClosed(
                        spawnerPos.offset(-1, -1, -1), spawnerPos.offset(1, 2, 1))) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                }
                level.setBlockAndUpdate(spawnerPos, Blocks.SPAWNER.defaultBlockState());
                if (level.getBlockEntity(spawnerPos) instanceof net.minecraft.world.level.block.entity.SpawnerBlockEntity spawner) {
                    spawner.setEntityId(net.minecraft.world.entity.EntityTypes.ZOMBIE, level.getRandom());
                }

                player.getInventory().add(new ItemStack(Items.DIAMOND_SWORD));
                player.getInventory().add(new ItemStack(Items.LAPIS_LAZULI, 64));
                player.giveExperienceLevels(100);
                log("SETUP table=" + tablePos.toShortString() + " shelves=" + Math.min(15, shelves)
                        + " chest=" + chestPos.toShortString()
                        + " spawner=" + spawnerPos.toShortString()
                        + " lootTable=" + LOOT_TABLE + " seed=" + LOOT_SEED
                        + " level=" + player.experienceLevel);
                setupDone = true;
            } catch (Throwable throwable) {
                setupError = throwable.toString();
                setupDone = true;
            }
        });
    }

    private static void openTable(IntegratedServer server, Minecraft mc) {
        server.execute(() -> {
            try {
                ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                ServerLevel level = (ServerLevel) player.level();
                player.openMenu(new SimpleMenuProvider(
                        (containerId, inventory, opener) -> new EnchantmentMenu(containerId, inventory,
                                ContainerLevelAccess.create(level, tablePos)),
                        Component.literal("Prediction table")));
                serverPlayerSeed = player.getEnchantmentSeed();
                menuOpened = true;
                log("OPEN table menu opened; serverPlayerSeed=" + serverPlayerSeed);
            } catch (Throwable throwable) {
                setupError = "openMenu: " + throwable;
                menuOpened = true;
            }
        });
    }

    private static void fillTable(IntegratedServer server, Minecraft mc) {
        server.execute(() -> {
            try {
                ServerPlayer player = server.getPlayerList().getPlayers().get(0);
                if (!(player.containerMenu instanceof EnchantmentMenu menu)) {
                    throw new IllegalStateException("server menu is " + player.containerMenu.getClass().getName());
                }
                menu.getSlot(0).set(new ItemStack(Items.DIAMOND_SWORD));
                menu.getSlot(1).set(new ItemStack(Items.LAPIS_LAZULI, 64));
                serverMenuSeed = menu.getEnchantmentSeed();
                tableFilled = true;
                log("FILL server menu costs=" + menu.costs[0] + "," + menu.costs[1] + "," + menu.costs[2]
                        + " clues=" + menu.enchantClue[0] + "," + menu.enchantClue[1] + "," + menu.enchantClue[2]
                        + " seed=" + serverMenuSeed);
            } catch (Throwable throwable) {
                fillError = throwable.toString();
                tableFilled = true;
            }
        });
    }

    // --------------------------------------------------------------- comparing

    private static boolean allCluesVerified(dev.toolkit.core.predict.Prediction prediction) {
        for (dev.toolkit.core.predict.EnchantOffer offer : prediction.offers()) {
            if (offer.cost() > 0 && !offer.clueMatched()) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Integer> enchantmentMap(ItemStack stack) {
        Map<String, Integer> map = new LinkedHashMap<>();
        ItemEnchantments enchantments = stack.getEnchantments();
        for (var holder : enchantments.keySet()) {
            String id = holder.unwrapKey().map(key -> key.identifier().toString()).orElse("<unregistered>");
            map.put(id, enchantments.getLevel(holder));
        }
        return map;
    }

    private static boolean sameLoot(List<dev.toolkit.core.predict.LootItem> predicted,
            List<dev.toolkit.core.predict.LootItem> actual) {
        return new ArrayList<>(predicted).equals(new ArrayList<>(actual));
    }

    private static List<dev.toolkit.core.predict.LootItem> itemList(Container container) {
        List<dev.toolkit.core.predict.LootItem> items = new ArrayList<>();
        if (container == null) {
            return items;
        }
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (!stack.isEmpty()) {
                items.add(new dev.toolkit.core.predict.LootItem(slot,
                        String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem())), stack.getCount()));
            }
        }
        return items;
    }

    private static boolean clientBlockEntityHasNoSeed(Minecraft mc, BlockPos pos) {
        if (mc.level == null) {
            return true;
        }
        BlockEntity blockEntity = mc.level.getBlockEntity(pos);
        if (!(blockEntity instanceof RandomizableContainer container)) {
            return true;
        }
        return container.getLootTable() == null && container.getLootTableSeed() == 0L;
    }

    private static ServerLevel serverLevel(IntegratedServer server, Minecraft mc) {
        return server.getLevel(mc.level.dimension());
    }

    private static String describeItem(ItemStack stack) {
        if (stack.isEmpty()) {
            return "empty";
        }
        return stack.getCount() + "x " + BuiltInRegistries.ITEM.getKey(stack.getItem())
                + " " + enchantmentMap(stack);
    }

    // ------------------------------------------------------------------ output

    private static void writeReport(Minecraft mc) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit");
            Files.createDirectories(directory);

            JsonObject report = new JsonObject();
            report.addProperty("proven", enchantMatched && lootMatched && seedMatched
                    && spawnerHasSpawnData && !spawnerHasPotentials && chestTagEmpty
                    && allCluesVerified(enchantPrediction));
            report.addProperty("disclosure", dev.toolkit.core.predict.Prediction.disclosure());
            report.addProperty("lootSeed", LOOT_SEED);
            report.addProperty("lootTable", "minecraft:" + LOOT_TABLE);

            JsonObject serverData = new JsonObject();
            serverData.addProperty("spawnerAt", spawnerPos == null ? null : spawnerPos.toShortString());
            serverData.addProperty("spawnerUpdateTagHadData", spawnerView != null && spawnerView.hasTag());
            serverData.addProperty("spawnDataZombieOnClient", spawnerHasSpawnData);
            serverData.addProperty("spawnPotentialsPresentOnClient", spawnerHasPotentials);
            serverData.addProperty("chestUpdateTagEmpty", chestTagEmpty);
            serverData.addProperty("bytecodeEvidence",
                    "evidence/predict-2026-12-05/bytecode/ (javap of RandomizableContainerBlockEntity,"
                            + " BlockEntity.getUpdateTag, SpawnerBlockEntity.getUpdateTag,"
                            + " ClientboundLevelChunkPacketData$BlockEntityInfo)");
            if (spawnerView != null) {
                JsonArray spawnerLines = new JsonArray();
                spawnerView.lines().forEach(spawnerLines::add);
                serverData.add("spawnerClientView", spawnerLines);
            }
            if (chestView != null) {
                JsonArray chestLines = new JsonArray();
                chestView.lines().forEach(chestLines::add);
                serverData.add("chestClientView", chestLines);
            }
            report.add("serverData", serverData);

            JsonObject enchant = new JsonObject();
            enchant.addProperty("clientMenuSeed", serverMenuSeed);
            enchant.addProperty("serverPlayerSeed", serverPlayerSeed);
            enchant.addProperty("seedMatch", seedMatched);
            enchant.addProperty("beforeItem", beforeItem);
            enchant.addProperty("afterItem", afterItem);
            enchant.addProperty("chosenSlot", chosenSlot + 1);
            enchant.addProperty("matched", enchantMatched);
            if (enchantPrediction != null) {
                enchant.addProperty("status", enchantPrediction.status().label());
                enchant.addProperty("confidence", enchantPrediction.confidenceLine());
                enchant.addProperty("method", enchantPrediction.method());
                if (enchantPrediction.seed() != null) {
                    enchant.addProperty("seed", enchantPrediction.seed().value());
                    enchant.addProperty("seedSource", enchantPrediction.seed().describe());
                    enchant.addProperty("seedScope", enchantPrediction.seed().scope().label());
                }
                JsonArray offers = new JsonArray();
                for (dev.toolkit.core.predict.EnchantOffer offer : enchantPrediction.offers()) {
                    JsonObject row = new JsonObject();
                    row.addProperty("slot", offer.slot() + 1);
                    row.addProperty("cost", offer.cost());
                    row.addProperty("clue", offer.clue());
                    row.addProperty("clueState", offer.clueState());
                    JsonArray entries = new JsonArray();
                    for (dev.toolkit.core.predict.EnchantEntry entry : offer.entries()) {
                        JsonObject enchantment = new JsonObject();
                        enchantment.addProperty("id", entry.id());
                        enchantment.addProperty("name", entry.name());
                        enchantment.addProperty("level", entry.level());
                        entries.add(enchantment);
                    }
                    row.add("entries", entries);
                    offers.add(row);
                }
                enchant.add("offers", offers);
                JsonArray actual = new JsonArray();
                actualEnchantments.forEach((id, level) -> {
                    JsonObject row = new JsonObject();
                    row.addProperty("id", id);
                    row.addProperty("level", level);
                    actual.add(row);
                });
                enchant.add("actual", actual);
            }
            report.add("enchanting", enchant);

            JsonObject loot = new JsonObject();
            loot.addProperty("matched", lootMatched);
            loot.addProperty("clientBlockEntityHadNoSeed", clientChestHadNoSeed);
            if (lootPrediction != null) {
                loot.addProperty("status", lootPrediction.status().label());
                loot.addProperty("confidence", lootPrediction.confidenceLine());
                loot.addProperty("method", lootPrediction.method());
                loot.addProperty("lootTable", lootPrediction.lootTableId());
                if (lootPrediction.seed() != null) {
                    loot.addProperty("seed", lootPrediction.seed().value());
                    loot.addProperty("seedSource", lootPrediction.seed().describe());
                    loot.addProperty("seedScope", lootPrediction.seed().scope().label());
                }
                loot.add("predicted", lootArray(lootPrediction.items()));
            }
            loot.add("actualClient", lootArray(actualLoot));
            loot.add("actualServer", lootArray(serverChestItems));
            loot.addProperty("actualServerMatches", sameLoot(lootPrediction == null ? List.of()
                    : lootPrediction.items(), serverChestItems));
            report.add("containerLoot", loot);

            Files.writeString(directory.resolve("predict-proof.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(report));
            log("REPORT written " + directory.resolve("predict-proof.json").toAbsolutePath());
            log("DONE proven=" + report.get("proven").getAsBoolean()
                    + " enchantMatched=" + enchantMatched + " lootMatched=" + lootMatched
                    + " seedMatch=" + seedMatched
                    + " spawnerSpawnData=" + spawnerHasSpawnData
                    + " spawnPotentialsOnClient=" + spawnerHasPotentials
                    + " chestTagEmpty=" + chestTagEmpty);
        } catch (Throwable throwable) {
            fail("writing the report: " + throwable);
        }
    }

    private static JsonArray lootArray(List<dev.toolkit.core.predict.LootItem> items) {
        JsonArray array = new JsonArray();
        for (dev.toolkit.core.predict.LootItem item : items) {
            JsonObject row = new JsonObject();
            row.addProperty("slot", item.slot());
            row.addProperty("item", item.itemId());
            row.addProperty("count", item.count());
            array.add(row);
        }
        return array;
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("predict-proof");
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
        System.out.println("[ToolkitPredictProof] " + message);
    }
}
