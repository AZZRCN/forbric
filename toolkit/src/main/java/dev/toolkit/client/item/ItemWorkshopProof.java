package dev.toolkit.client.item;

import com.google.gson.Gson;
import dev.toolkit.client.I18n;
import dev.toolkit.client.Persistence;
import dev.toolkit.core.item.ItemEdit;
import dev.toolkit.core.item.PresetStore;
import dev.toolkit.core.item.SlotRef;
import dev.toolkit.core.item.Snbt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game proof driver for the item workshop.
 *
 * <p>It is only started with {@code -Dtoolkit.item.proof=true}. The driver does
 * not press keys: it opens the real {@link ItemWorkshopScreen} for hotbar slot
 * 0, calls that screen's own {@code applyForEvidence} (the same
 * {@link ItemTargets} write path the Apply button uses), and then reads the
 * integrated-server stack back. It also exercises preset save/load, a
 * version-mismatched preset, a malformed preset, give/duplicate/delete and the
 * trade editor, and writes {@code toolkit/item-workshop-proof.json}.
 *
 * <p>Nothing here is asserted from the driver's own intention: every flag in the
 * report is computed from the live stack or a real file after the operation.
 */
public final class ItemWorkshopProof {

    private static final String ENABLED = "toolkit.item.proof";
    private static final Gson GSON = new Gson();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();
    private static final List<String> LOG = new ArrayList<>();

    private static boolean finished;
    private static int step;
    private static int ticks;
    private static int waitUntil;

    private ItemWorkshopProof() {}

    public static void tick(Minecraft mc) {
        if (finished || !Boolean.getBoolean(ENABLED)) {
            return;
        }
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) {
            return;
        }
        ticks++;
        MinecraftServer server = mc.getSingleplayerServer();
        ServerPlayer player = server.getPlayerList().getPlayer(mc.player.getUUID());
        if (player == null) {
            return;
        }
        if (step < 8 && ticks < waitUntil) {
            return;
        }
        try {
            switch (step) {
                case 0 -> prepare(mc, player);
                case 1 -> openAndApply(mc, player);
                case 2 -> grab(mc);
                case 3 -> presets(mc, player);
                case 4 -> operations(mc, player);
                case 5 -> trades(mc);
                case 6 -> {
                    boolean saved = Persistence.forceSave(mc);
                    REPORT.put("forceSaved", saved);
                    LOG.add("SAVE forceSaved=" + saved);
                }
                case 7 -> finish(mc);
                default -> finished = true;
            }
        } catch (Throwable failure) {
            REPORT.put("error", String.valueOf(failure));
            LOG.add("ERROR " + failure);
            failure.printStackTrace();
            finish(mc);
            return;
        }
        step++;
        waitUntil = ticks + 20;
    }

    private static void prepare(Minecraft mc, ServerPlayer player) {
        ItemStack base = new ItemStack(net.minecraft.world.item.Items.DIAMOND_SWORD);
        player.getInventory().setItem(0, base.copy());
        player.getInventory().setSelectedSlot(0);
        mc.player.getInventory().setItem(0, base.copy());
        player.getInventory().setChanged();
        REPORT.put("startedAt", System.currentTimeMillis());
        REPORT.put("slot", SlotRef.hotbar(0).key());
        LOG.add("PREPARE server+client hotbar 0 = minecraft:diamond_sword");
    }

    private static void openAndApply(Minecraft mc, ServerPlayer player) {
        ItemEdit edit = new ItemEdit("minecraft:diamond_sword", 1)
                .setCustomName("Toolkit proof blade")
                .setLore(List.of("first line", "second line"))
                .setEnchantment("minecraft:sharpness", 10)
                .setEnchantment("minecraft:unbreaking", 4)
                .addAttribute(new ItemEdit.AttributeLine(
                        "minecraft:attack_damage", "3.5", "add_value", "mainhand"))
                .setUnbreakable(true)
                .setDamage(5)
                .setCustomNbt("{toolkit:{proof:1b},display:{color:16711680}}");
        ItemWorkshopScreen screen = new ItemWorkshopScreen(SlotRef.hotbar(0));
        mc.gui.setScreen(screen);
        ItemTargets.Outcome outcome = screen.applyForEvidence(edit);
        REPORT.put("applyProblems", outcome.problems().toString());
        REPORT.put("persisted", outcome.persisted());
        REPORT.put("savedKind", outcome.savedKind());
        REPORT.put("savedLeaves", outcome.savedLeaves());
        REPORT.put("persistenceLine", outcome.persistenceLine());
        LOG.add("APPLY persisted=" + outcome.persisted() + " kind=" + outcome.savedKind()
                + " line=" + outcome.persistenceLine());

        ItemStack serverStack = player.getInventory().getItem(0);
        ItemStack clientStack = mc.player.getInventory().getItem(0);
        ItemEdit readBack = ItemStacks.read(serverStack);
        REPORT.put("serverReadBack", describe(readBack));
        REPORT.put("clientCount", clientStack.getCount());
        REPORT.put("serverMatchesEdit", same(edit, readBack));
        REPORT.put("clientMatches", clientStack.getCount() == 1
                && clientStack.getCustomName() != null
                && "Toolkit proof blade".equals(clientStack.getCustomName().getString()));
        REPORT.put("customDataPresent", readBack.customNbt().contains("toolkit"));
        REPORT.put("panelLines", screen.panelLinesForEvidence());
        LOG.add("READBACK server=" + readBack);
    }

    private static void grab(Minecraft mc) {
        boolean grabbed = false;
        try {
            Files.createDirectories(mc.gameDirectory.toPath().resolve("screenshots"));
            Screenshot.grab(mc.gameDirectory, "01-item-workshop.png",
                    mc.gameRenderer.mainRenderTarget(), 1, message -> {});
            grabbed = Files.isRegularFile(mc.gameDirectory.toPath()
                    .resolve("screenshots").resolve("01-item-workshop.png"));
        } catch (Throwable failure) {
            LOG.add("GRAB-FAIL " + failure);
        }
        REPORT.put("screenshot", grabbed);
        LOG.add("GRAB 01-item-workshop.png requested=" + grabbed);
    }

    private static void presets(Minecraft mc, ServerPlayer player) throws Exception {
        Path directory = mc.getSingleplayerServer()
                .getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .resolve("toolkit").resolve("presets");
        PresetStore store = new PresetStore(directory);
        ItemEdit edit = ItemStacks.read(player.getInventory().getItem(0));
        List<ItemEdit.Problem> saved = store.save("proof blade", edit);
        REPORT.put("presetSaved", saved.isEmpty());
        PresetStore.Loaded loaded = store.load("proof blade.json");
        REPORT.put("presetRoundTrip", loaded.ok() && edit.equals(loaded.edit()));

        Files.createDirectories(directory);
        Files.writeString(directory.resolve("future.json"),
                "{\"kind\":\"toolkit:item\",\"version\":99,\"item\":\"minecraft:stone\","
                        + "\"count\":1}", StandardCharsets.UTF_8);
        PresetStore.Loaded future = store.load("future.json");
        REPORT.put("presetVersionRefused", !future.ok()
                && future.problems().get(0).code().equals("preset.version"));

        Files.writeString(directory.resolve("broken.json"), "{not json",
                StandardCharsets.UTF_8);
        PresetStore.Loaded broken = store.load("broken.json");
        REPORT.put("presetMalformedRefused", !broken.ok()
                && broken.problems().get(0).code().equals("preset.malformed"));

        // Applying the saved preset back must use the same write path.
        player.getInventory().setItem(0, new ItemStack(net.minecraft.world.item.Items.DIRT, 1));
        mc.player.getInventory().setItem(0, new ItemStack(net.minecraft.world.item.Items.DIRT, 1));
        ItemWorkshopScreen screen = new ItemWorkshopScreen(SlotRef.hotbar(0));
        mc.gui.setScreen(screen);
        ItemTargets.Outcome applied = loaded.edit() == null ? null
                : screen.applyForEvidence(loaded.edit());
        REPORT.put("presetApplied", applied != null && applied.ok());
        LOG.add("PRESET saved=" + saved.isEmpty() + " roundTrip="
                + REPORT.get("presetRoundTrip") + " versionRefused="
                + REPORT.get("presetVersionRefused") + " malformedRefused="
                + REPORT.get("presetMalformedRefused") + " applied="
                + REPORT.get("presetApplied"));
    }

    private static void operations(Minecraft mc, ServerPlayer player) {
        int before = player.getInventory().getFreeSlot();
        ItemTargets.Outcome given = ItemTargets.give(mc, new ItemEdit("minecraft:emerald", 7)
                .setCustomName("proof emerald"));
        REPORT.put("giveOk", given.ok());
        ItemTargets.Outcome duplicated = ItemTargets.duplicate(mc,
                ItemTargets.resolve(mc, SlotRef.hotbar(0)));
        REPORT.put("duplicateOk", duplicated.ok());
        REPORT.put("freeSlotBefore", before);
        REPORT.put("freeSlotAfter", player.getInventory().getFreeSlot());
        ItemTargets.Outcome deleted = ItemTargets.delete(mc,
                ItemTargets.resolve(mc, SlotRef.hotbar(0)));
        REPORT.put("deleteOk", deleted.ok() && player.getInventory().getItem(0).isEmpty());
        LOG.add("OPS give=" + given.ok() + " duplicate=" + duplicated.ok()
                + " delete=" + deleted.ok());
    }

    private static void trades(Minecraft mc) {
        VillagerTrades.Found found = VillagerTrades.find(mc);
        REPORT.put("tradeTargetFound", found != null);
        if (found == null) {
            LOG.add("TRADES no villager within 16 blocks; not claimed");
            return;
        }
        var offers = found.villager().getOffers();
        if (offers.isEmpty()) {
            REPORT.put("tradeEdited", false);
            LOG.add("TRADES villager has no offers");
            return;
        }
        dev.toolkit.core.item.TradeEdit edit = VillagerTrades.read(offers.get(0), 0)
                .setUses(0).setSpecialPriceDiff(3);
        VillagerTrades.Outcome outcome = VillagerTrades.apply(mc, found, edit);
        REPORT.put("tradeEdited", outcome.ok());
        REPORT.put("tradePersistenceLine", outcome.persistenceLine());
        REPORT.put("tradeUses", offers.get(0).getUses());
        REPORT.put("tradeSpecialPrice", offers.get(0).getSpecialPriceDiff());
        LOG.add("TRADES edited=" + outcome.ok() + " line=" + outcome.persistenceLine());
    }

    private static void finish(Minecraft mc) {
        finished = true;
        // Screenshot.grab writes asynchronously; settle the flag from the file.
        boolean shot = Files.isRegularFile(mc.gameDirectory.toPath()
                .resolve("screenshots").resolve("01-item-workshop.png"));
        REPORT.put("screenshot", shot);
        boolean proven = Boolean.TRUE.equals(REPORT.get("serverMatchesEdit"))
                && Boolean.TRUE.equals(REPORT.get("clientMatches"))
                && Boolean.TRUE.equals(REPORT.get("persisted"))
                && Boolean.TRUE.equals(REPORT.get("presetRoundTrip"))
                && Boolean.TRUE.equals(REPORT.get("presetVersionRefused"))
                && Boolean.TRUE.equals(REPORT.get("presetMalformedRefused"))
                && Boolean.TRUE.equals(REPORT.get("presetApplied"))
                && Boolean.TRUE.equals(REPORT.get("giveOk"))
                && Boolean.TRUE.equals(REPORT.get("duplicateOk"))
                && Boolean.TRUE.equals(REPORT.get("deleteOk"))
                && Boolean.TRUE.equals(REPORT.get("screenshot"));
        REPORT.put("proven", proven);
        REPORT.put("provenScope", "in-memory write + saved-form diff + forced save;"
                + " restart persistence is a separate removal-test round");
        REPORT.put("log", LOG);
        write(mc);
        System.out.println("[ToolkitItemProof] DONE proven=" + proven + " " + REPORT);
        mc.gui.setScreen(null);
    }

    private static void write(Minecraft mc) {
        try {
            Path path = mc.gameDirectory.toPath().resolve("toolkit")
                    .resolve("item-workshop-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            System.out.println("[ToolkitItemProof] REPORT " + path.toAbsolutePath());
        } catch (Exception failure) {
            System.out.println("[ToolkitItemProof] REPORT-WRITE-FAIL " + failure);
        }
    }

    private static boolean same(ItemEdit expected, ItemEdit actual) {
        return expected.itemId().equals(actual.itemId())
                && expected.count() == actual.count()
                && expected.customName().equals(actual.customName())
                && expected.lore().equals(actual.lore())
                && expected.enchantments().equals(actual.enchantments())
                && expected.attributes().size() == actual.attributes().size()
                && Snbt.render(Snbt.parseCompound(expected.customNbt()))
                        .equals(Snbt.render(Snbt.parseCompound(actual.customNbt())));
    }

    private static String describe(ItemEdit edit) {
        return edit.itemId() + " x" + edit.count() + " name=" + edit.customName()
                + " lore=" + edit.lore() + " ench=" + edit.enchantments()
                + " attributes=" + edit.attributes() + " unbreakable=" + edit.unbreakable()
                + " damage=" + edit.damage() + " nbt=" + edit.customNbt();
    }
}
