package dev.toolkit.core.item;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline gate for the item workshop's logic. No Minecraft class is loaded.
 *
 * <p>What is proven here, and what is not:
 *
 * <ul>
 *   <li>proven: SNBT parse/render/flatten/path round trips, malformed SNBT is
 *       refused with a message, and the same tree renders canonically;</li>
 *   <li>proven: edit validation refuses out-of-range counts, levels above the
 *       game's 255 hard limit, bad attribute lines and non-compound NBT, with
 *       stable problem codes;</li>
 *   <li>proven: applying an edit to a <b>synthetic stack-like object</b>
 *       round-trips every field, and a refused apply leaves it unchanged;</li>
 *   <li>proven: preset save/load/list/delete through real files in a temp
 *       directory, version refusal, wrong-kind refusal, malformed JSON and
 *       missing files all return problems instead of throwing;</li>
 *   <li>proven: slot bounds;</li>
 *   <li>NOT proven here: reading/writing a real {@code ItemStack}, opening a
 *       container menu, the persistence route and the in-game panel. Those are
 *       labelled UNPROVEN in {@code docs/ITEM-WORKSHOP.md} with the in-game
 *       command that would prove them.</li>
 * </ul>
 */
public final class ItemWorkshopSelfTest {

    private static int checks;
    private static int failures;

    private ItemWorkshopSelfTest() {}

    public static void main(String[] args) throws Exception {
        run();
        System.out.println("[ItemWorkshopSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            throw new AssertionError(failures + " item-workshop check(s) failed");
        }
    }

    /** Invoked by {@code SelfTest} so the one offline gate covers this area too. */
    public static void run() throws Exception {
        testSnbtRoundTrip();
        testSnbtRejectsMalformed();
        testSnbtPaths();
        testEditValidation();
        testSyntheticStackRoundTrip();
        testPresets();
        testPresetRefusals();
        testSlots();
        testTrades();
        testJson();
    }

    public static int checkCount() {
        return checks;
    }

    public static int failureCount() {
        return failures;
    }

    // ------------------------------------------------------------------- SNBT

    private static void testSnbtRoundTrip() {
        String source = "{\"name\":\"Sword of \\\"Dawn\\\"\",count:42,"
                + "ratio:0.5f,big:9223372036854775807L,small:1b,short:2s,"
                + "tags:[\"a\",\"b\"],nested:{x:1,y:[2,3]},bytes:[B;1b,2b],"
                + "ints:[I;1,2,3],longs:[L;4L,5L],flag:true,unicode:\"\\u4e2d\\u6587\"}";
        Snbt.Compound root = Snbt.parseCompound(source);
        equal("snbt string value", "Sword of \"Dawn\"",
                ((Snbt.StringValue) root.get("name")).value());
        equal("snbt int", 42, ((Snbt.IntValue) root.get("count")).value());
        equal("snbt float kind", "0.5f", Snbt.render(root.get("ratio")));
        equal("snbt long kind", "9223372036854775807L", Snbt.render(root.get("big")));
        equal("snbt byte kind", "1b", Snbt.render(root.get("small")));
        equal("snbt short kind", "2s", Snbt.render(root.get("short")));
        equal("snbt bool is a byte", "1b", Snbt.render(root.get("flag")));
        equal("snbt unicode escape", "\u4e2d\u6587",
                ((Snbt.StringValue) root.get("unicode")).value());
        equal("snbt byte array", 2, ((Snbt.ByteArray) root.get("bytes")).values().length);
        equal("snbt int array", 3, ((Snbt.IntArray) root.get("ints")).values().length);
        equal("snbt long array", 2, ((Snbt.LongArray) root.get("longs")).values().length);

        String canonical = Snbt.render(root);
        Snbt.Compound again = Snbt.parseCompound(canonical);
        equal("snbt canonical is idempotent", canonical, Snbt.render(again));

        String singleQuoted = "{a:'it\\'s', b:\"plain\"}";
        Snbt.Compound quoted = Snbt.parseCompound(singleQuoted);
        equal("snbt single-quoted escape", "it's",
                ((Snbt.StringValue) quoted.get("a")).value());

        String[] equivalent = {"{b:1,a:2}", "{ a : 2 , b : 1 }"};
        equal("snbt key order does not change canonical form",
                Snbt.render(Snbt.parseCompound(equivalent[0])),
                Snbt.render(Snbt.parseCompound(equivalent[1])));
        check("empty compound round trip", Snbt.render(Snbt.parseCompound("{}")).equals("{}"));
    }

    private static void testSnbtRejectsMalformed() {
        String[] bad = {
                "{a:1", "{a:}", "{a:1,}", "{a:1} trailing", "{a:1,a:2}", "[1,2",
                "{a:1b2}", "{a:nope}", "{a:'unterminated}", "not a compound"
        };
        for (String text : bad) {
            check("malformed SNBT refused: " + text, !Snbt.isValidCompound(text));
        }
        check("root must be a compound", !Snbt.check("[1,2]").isEmpty());
        check("depth bound", !Snbt.isValidCompound(nest(Snbt.MAX_DEPTH + 3)));
    }

    private static String nest(int depth) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            out.append("{a:");
        }
        out.append('1');
        for (int i = 0; i < depth; i++) {
            out.append('}');
        }
        return out.toString();
    }

    private static void testSnbtPaths() {
        Snbt.Compound root = Snbt.parseCompound(
                "{display:{Name:\"x\",Lore:[\"one\",\"two\"]},hide:1b}");
        check("path get nested", Snbt.get(root, "display.Name") instanceof Snbt.StringValue);
        check("path get list index", Snbt.get(root, "display.Lore[1]") instanceof Snbt.StringValue);
        check("path missing", Snbt.get(root, "display.Nope") == null);

        Snbt.Compound set = Snbt.set(root, "display.Lore[2]", new Snbt.StringValue("three"));
        equal("path set list value", "\"three\"", Snbt.render(Snbt.get(set, "display.Lore[2]")));
        Snbt.Compound created = Snbt.set(root, "new.deep[0].id", new Snbt.StringValue("v"));
        equal("path set creates intermediates", "\"v\"", Snbt.render(Snbt.get(created, "new.deep[0].id")));
        Snbt.Compound removed = Snbt.remove(set, "display.Name");
        check("path remove", Snbt.get(removed, "display.Name") == null);
        Snbt.Compound removedIndex = Snbt.remove(set, "display.Lore[1]");
        equal("path remove list index shrinks", 2,
                ((Snbt.ListValue) Snbt.get(removedIndex, "display.Lore")).values().size());
        check("path remove missing is a no-op", Snbt.remove(root, "not.here").equals(root));

        Map<String, String> flat = Snbt.flatten(root);
        check("flatten has leaves", flat.size() >= 4);
        check("flatten names list index", flat.containsKey("display.Lore[0]"));

        check("path rejects empty segment", !parsePathOk("a..b"));
        check("path rejects unclosed bracket", !parsePathOk("a["));
        check("path rejects bad index", !parsePathOk("a[x]"));
    }

    private static boolean parsePathOk(String path) {
        try {
            Snbt.get(Snbt.Compound.of(), path);
            return true;
        } catch (Snbt.ParseException bad) {
            return false;
        }
    }

    // ------------------------------------------------------------------- edit

    private static ItemEdit goodEdit() {
        return new ItemEdit("minecraft:diamond_sword", 1)
                .setCustomName("Dawn")
                .setLore(List.of("line one", "line two"))
                .setEnchantment("minecraft:sharpness", 200)
                .setEnchantment("minecraft:unbreaking", 3)
                .addAttribute(new ItemEdit.AttributeLine("minecraft:generic.attack_damage",
                        "3.5", "add_value", "mainhand"))
                .setUnbreakable(true)
                .setDamage(7)
                .setCustomNbt("{display:{color:16711680},tags:[\"a\"]}");
    }

    private static void testEditValidation() {
        check("good edit validates", goodEdit().validate().isEmpty());

        equal("count 0 refused", "count.range",
                new ItemEdit("minecraft:stone", 0).validate().get(0).code());
        equal("count 100 refused", "count.range",
                new ItemEdit("minecraft:stone", 100).validate().get(0).code());
        equal("count 99 allowed", 0,
                new ItemEdit("minecraft:stone", 99).validate().size());
        equal("blank item refused", "item.missing",
                new ItemEdit("", 1).validate().get(0).code());

        ItemEdit levelZero = goodEdit().setEnchantment("minecraft:sharpness", 0);
        check("zero level removes the entry", !levelZero.enchantments().containsKey("minecraft:sharpness"));
        ItemEdit tooHigh = goodEdit().setEnchantment("minecraft:sharpness",
                ItemEdit.MAX_ENCHANT_LEVEL + 1);
        equal("enchant level above 255 refused", "enchant.level",
                tooHigh.validate().get(0).code());
        equal("enchant level 255 accepted", 0,
                goodEdit().setEnchantment("minecraft:sharpness", 255).validate().size());

        ItemEdit badAttribute = goodEdit().addAttribute(
                new ItemEdit.AttributeLine("minecraft:generic.max_health", "abc", "add", "pocket"));
        List<String> attributeCodes = badAttribute.validate().stream()
                .map(ItemEdit.Problem::code).toList();
        check("bad attribute amount refused", attributeCodes.contains("attribute.amount"));
        check("bad attribute operation refused", attributeCodes.contains("attribute.operation"));
        check("bad attribute slot refused", attributeCodes.contains("attribute.slot"));

        equal("non-compound NBT refused", "nbt.parse",
                goodEdit().setCustomNbt("[1,2]").validate().get(0).code());
        equal("negative damage refused", "damage.range",
                goodEdit().setDamage(-1).validate().get(0).code());
        equal("too many lore lines refused", "lore.count",
                goodEdit().setLore(java.util.Collections.nCopies(
                        ItemEdit.MAX_LORE_LINES + 1, "x")).validate().get(0).code());
        equal("newline in name refused", "name.newline",
                goodEdit().setCustomName("a\nb").validate().get(0).code());
        check("lore | text splits", goodEdit().setLoreText("a|b|c").lore().size() == 3);
    }

    /** A stack-like object with no Minecraft dependency: the offline stand-in. */
    private static final class FakeStack implements ItemEdit.Target {
        String itemId = "minecraft:air";
        int count = 1;
        String name = "";
        List<String> lore = List.of();
        Map<String, Integer> enchantments = Map.of();
        List<ItemEdit.AttributeLine> attributes = List.of();
        boolean unbreakable;
        int damage;
        String nbt = "{}";
        boolean refuse;
        int applies;

        @Override
        public List<ItemEdit.Problem> apply(ItemEdit edit) {
            if (this.refuse) {
                return List.of(new ItemEdit.Problem("fake.refused", ""));
            }
            this.applies++;
            this.itemId = edit.itemId();
            this.count = edit.count();
            this.name = edit.customName();
            this.lore = edit.lore();
            this.enchantments = edit.enchantments();
            this.attributes = edit.attributes();
            this.unbreakable = edit.unbreakable();
            this.damage = edit.damage();
            this.nbt = Snbt.render(Snbt.parseCompound(edit.customNbt()));
            return List.of();
        }

        ItemEdit readBack() {
            return new ItemEdit(this.itemId, this.count).setCustomName(this.name)
                    .setLore(this.lore).setEnchantments(this.enchantments)
                    .setAttributes(this.attributes).setUnbreakable(this.unbreakable)
                    .setDamage(this.damage).setCustomNbt(this.nbt);
        }
    }

    private static void testSyntheticStackRoundTrip() {
        ItemEdit edit = goodEdit();
        FakeStack stack = new FakeStack();
        List<ItemEdit.Problem> problems = edit.applyTo(stack);
        check("synthetic apply accepted", problems.isEmpty());
        equal("synthetic apply count", 1, stack.applies);
        check("synthetic stack item", stack.itemId.equals("minecraft:diamond_sword"));
        check("synthetic stack enchantments", stack.enchantments.equals(edit.enchantments()));
        check("synthetic stack lore", stack.lore.equals(edit.lore()));
        check("synthetic stack unbreakable", stack.unbreakable);
        equal("synthetic stack damage", 7, stack.damage);
        check("synthetic stack edit round trip", edit.equals(stack.readBack()));

        FakeStack refusing = new FakeStack();
        refusing.itemId = "minecraft:stone";
        refusing.refuse = true;
        List<ItemEdit.Problem> refused = new ItemEdit("minecraft:diamond", 5).applyTo(refusing);
        equal("refusal surfaces as a problem", "fake.refused", refused.get(0).code());
        check("refused apply leaves the previous stack", refusing.itemId.equals("minecraft:stone"));
        equal("refused apply did not count", 0, refusing.applies);

        FakeStack invalid = new FakeStack();
        List<ItemEdit.Problem> invalidProblems = new ItemEdit("", 100).applyTo(invalid);
        equal("invalid edit is refused before the target", 2, invalidProblems.size());
        equal("invalid edit never reaches the target", 0, invalid.applies);
    }

    // ----------------------------------------------------------------- presets

    private static void testPresets() throws IOException {
        Path dir = Files.createTempDirectory("toolkit-presets-");
        try {
            PresetStore store = new PresetStore(dir.resolve("presets"));
            ItemEdit edit = goodEdit();
            List<ItemEdit.Problem> saved = store.save("Dawn blade", edit);
            check("save accepted: " + saved, saved.isEmpty());
            check("save wrote a file", Files.isRegularFile(
                    store.directory().resolve("Dawn blade.json")));
            String written = Files.readString(store.directory().resolve("Dawn blade.json"),
                    StandardCharsets.UTF_8);
            check("preset carries a version tag", written.contains("\"version\": 1"));
            check("preset carries the kind", written.contains("\"kind\": \"toolkit:item\""));

            List<PresetStore.Listing> listed = store.list();
            equal("list one preset", 1, listed.size());
            check("listed preset valid", listed.get(0).valid());
            equal("listed name", "Dawn blade", listed.get(0).name());

            PresetStore.Loaded loaded = store.load("Dawn blade.json");
            check("load accepted: " + loaded.problems(), loaded.ok());
            check("preset edit round trip", edit.equals(loaded.edit()));

            check("delete accepted", store.delete("Dawn blade.json").isEmpty());
            equal("list after delete", 0, store.list().size());

            List<ItemEdit.Problem> blank = store.save("   ", edit);
            equal("blank preset name refused", "preset.name", blank.get(0).code());
            check("save refused for invalid edit",
                    !store.save("x", new ItemEdit("", 0)).isEmpty());

            check("sanitize keeps letters and numbers",
                    PresetStore.sanitize("My Sword 2").equals("My Sword 2"));
            check("sanitize keeps Chinese letters",
                    PresetStore.sanitize("\u4e2d\u6587\u540d").equals("\u4e2d\u6587\u540d"));
            check("sanitize removes path separators",
                    !PresetStore.sanitize("../evil/x").contains("/"));
            check("sanitize removes leading dots",
                    !PresetStore.sanitize("...hidden").startsWith("."));
        } finally {
            deleteTree(dir);
        }
    }

    private static void testPresetRefusals() throws IOException {
        Path dir = Files.createTempDirectory("toolkit-presets-bad-");
        try {
            PresetStore store = new PresetStore(dir);
            Files.createDirectories(dir);

            Files.writeString(dir.resolve("version.json"), """
                    {"kind":"toolkit:item","version":99,"item":"minecraft:stone","count":1}
                    """, StandardCharsets.UTF_8);
            PresetStore.Loaded version = store.load("version.json");
            equal("version refusal code", "preset.version", version.problems().get(0).code());
            check("version refusal has no edit", version.edit() == null);

            Files.writeString(dir.resolve("malformed.json"), "{not json", StandardCharsets.UTF_8);
            PresetStore.Loaded malformed = store.load("malformed.json");
            equal("malformed refusal code", "preset.malformed",
                    malformed.problems().get(0).code());

            Files.writeString(dir.resolve("kind.json"), """
                    {"kind":"toolkit:block","version":1,"item":"minecraft:stone","count":1}
                    """, StandardCharsets.UTF_8);
            equal("wrong kind refusal", "preset.kind", store.load("kind.json").problems().get(0).code());

            Files.writeString(dir.resolve("badfield.json"), """
                    {"kind":"toolkit:item","version":1,"item":"minecraft:stone","count":"one"}
                    """, StandardCharsets.UTF_8);
            equal("wrong field type refusal", "preset.malformed",
                    store.load("badfield.json").problems().get(0).code());

            Files.writeString(dir.resolve("outofrange.json"), """
                    {"kind":"toolkit:item","version":1,"item":"minecraft:stone","count":5000,
                     "enchantments":{"minecraft:sharpness":900}}
                    """, StandardCharsets.UTF_8);
            PresetStore.Loaded ranged = store.load("outofrange.json");
            check("out-of-range preset refused", !ranged.ok());
            check("out-of-range preset still lists", store.list().stream()
                    .anyMatch(listing -> listing.file().equals("outofrange.json")
                            && !listing.valid()));

            equal("missing preset refusal", "preset.missing",
                    store.load("nope.json").problems().get(0).code());
            check("path traversal is refused",
                    !store.load("../escape.json").ok());
            check("list on a missing directory is empty",
                    new PresetStore(dir.resolve("absent")).list().isEmpty());
        } finally {
            deleteTree(dir);
        }
    }

    // ------------------------------------------------------------------- slots

    private static void testSlots() {
        check("hotbar 0 valid", SlotRef.hotbar(0).validate().isEmpty());
        check("hotbar 8 valid", SlotRef.hotbar(8).validate().isEmpty());
        equal("hotbar -1 refused", "slot.hotbar", SlotRef.hotbar(-1).validate().get(0).code());
        equal("hotbar 9 refused", "slot.hotbar", SlotRef.hotbar(9).validate().get(0).code());
        check("menu 0 valid", SlotRef.menu(0).validate().isEmpty());
        check("menu 255 valid", SlotRef.menu(255).validate().isEmpty());
        equal("menu -1 refused", "slot.menu", SlotRef.menu(-1).validate().get(0).code());
        equal("menu 256 refused", "slot.menu", SlotRef.menu(256).validate().get(0).code());
        check("slot key round trip", SlotRef.hotbar(3).key().equals("hotbar:3"));
        check("slot parse hotbar", SlotRef.parse("hotbar:3").equals(SlotRef.hotbar(3)));
        check("slot parse menu", SlotRef.parse("menu:36").equals(SlotRef.menu(36)));
        check("slot parse garbage is null", SlotRef.parse("nope") == null);
    }

    // ------------------------------------------------------------------ trades

    private static void testTrades() {
        TradeEdit good = new TradeEdit().setOfferIndex(0)
                .setCostAItem("minecraft:emerald").setCostACount(3)
                .setResultItem("minecraft:diamond_sword").setResultCount(1)
                .setUses(1).setMaxUses(8).setXp(2).setPriceMultiplier("0.05");
        check("good trade validates", good.validate().isEmpty());

        equal("trade missing cost refused", "cost.a.item",
                good.copy().setCostAItem("").validate().get(0).code());
        equal("trade uses above max refused", "uses",
                good.copy().setUses(9).validate().get(0).code());
        equal("trade maxUses 0 refused", "max.uses",
                good.copy().setMaxUses(0).validate().get(0).code());
        equal("trade negative xp refused", "xp",
                good.copy().setXp(-1).validate().get(0).code());
        equal("trade non-numeric multiplier refused", "price.multiplier",
                good.copy().setPriceMultiplier("lots").validate().get(0).code());
        check("trade optional cost B empty is allowed",
                good.copy().setCostBItem("").validate().isEmpty());
        equal("trade cost B count bounds checked", "cost.b.count",
                good.copy().setCostBItem("minecraft:book").setCostBCount(0)
                        .validate().get(0).code());

        check("bulk reset uses", good.copy().withBulk(TradeEdit.Bulk.RESET_USES).uses() == 0);
        check("bulk out of stock",
                good.copy().withBulk(TradeEdit.Bulk.OUT_OF_STOCK).uses() == good.maxUses());

        FakeTrader trader = new FakeTrader();
        List<TradeEdit.Problem> applied = good.applyTo(trader);
        check("trade apply accepted", applied.isEmpty());
        check("trade apply round trip", trader.last.equals(good));
        trader.refuse = true;
        List<TradeEdit.Problem> refused = good.copy().setUses(3).applyTo(trader);
        equal("trade refusal surfaces", "target.refused", refused.get(0).code());
        equal("trade refusal leaves the previous offer", 1, trader.last.uses());
    }

    private static final class FakeTrader implements TradeEdit.Target {
        TradeEdit last;
        boolean refuse;

        @Override
        public List<TradeEdit.Problem> apply(TradeEdit edit) {
            if (this.refuse) {
                return List.of(new TradeEdit.Problem("target.refused", ""));
            }
            this.last = edit;
            return List.of();
        }
    }

    // -------------------------------------------------------------------- json

    private static void testJson() {
        String source = "{\"a\":[1,2.5,true,false,null,\"x\\n\"],\"b\":{\"c\":\"\\u4e2d\"}}";
        Json.Value value = Json.parse(source);
        check("json object", value instanceof Json.ObjectValue);
        Json.ObjectValue root = (Json.ObjectValue) value;
        check("json array", root.get("a") instanceof Json.ArrayValue);
        equal("json unicode", "\u4e2d",
                ((Json.StringValue) ((Json.ObjectValue) root.get("b")).get("c")).value());
        String written = Json.write(value);
        equal("json round trip", written, Json.write(Json.parse(written)));
        check("json pretty keeps a trailing newline", Json.writePretty(value).endsWith("\n"));

        String[] bad = {"{", "{\"a\":}", "[1,]", "{\"a\":1,}", "\"unterminated", "{a:1}"};
        for (String text : bad) {
            boolean refused;
            try {
                Json.parse(text);
                refused = false;
            } catch (Json.FormatException expected) {
                refused = true;
            }
            check("malformed JSON refused: " + text, refused);
        }
    }

    // ---------------------------------------------------------------- harness

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(stream.toList());
            paths.sort((a, b) -> b.getNameCount() - a.getNameCount());
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static void equal(String name, Object expected, Object actual) {
        checks++;
        if (expected == null ? actual == null : expected.equals(actual)) {
            return;
        }
        failures++;
        System.out.println("[ItemWorkshopSelfTest] FAIL " + name + " expected=" + expected
                + " actual=" + actual);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) {
            return;
        }
        failures++;
        System.out.println("[ItemWorkshopSelfTest] FAIL " + name);
    }
}
