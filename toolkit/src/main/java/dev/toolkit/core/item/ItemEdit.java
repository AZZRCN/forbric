package dev.toolkit.core.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The neutral, offline-testable model of "what an item stack should be".
 *
 * <p>It is a plain data object plus validation and a JSON round trip. The client
 * adapter ({@code dev.toolkit.client.item.ItemStacks}) reads a real
 * {@code ItemStack} into this model and applies a validated model to a copy of
 * the stack; this class itself references no Minecraft type, so the whole edit
 * surface is exercised by {@code itemWorkshopSelfTest} without a game.
 *
 * <p>Bounds are the game's own or the narrower of the two:
 *
 * <ul>
 *   <li>count 1..99 - {@code DataComponents.MAX_STACK_SIZE} is a 1..99 codec in
 *       26.2; the item's own max stack size is checked again at apply time;</li>
 *   <li>enchantment level 1..255 - {@code ItemEnchantments.LEVEL_CODEC} throws
 *       above 255, so "any level vanilla would not give" stops at 255 and the
 *       panel says why;</li>
 *   <li>lore at most 256 lines, {@code ItemLore.MAX_LINES};</li>
 *   <li>damage non-negative; the item's maximum damage is checked at apply;</li>
 *   <li>custom NBT must parse as one SNBT compound (validated here).</li>
 * </ul>
 *
 * <p>A {@link Problem} carries a stable code, not prose. The UI translates the
 * code; the offline test asserts codes, so an English string cannot leak into
 * the model or drift from the language files.
 */
public final class ItemEdit {

    public static final int MAX_COUNT = 99;
    public static final int MAX_ENCHANT_LEVEL = 255;
    public static final int MAX_LORE_LINES = 256;
    public static final int MAX_LORE_LINE = 512;
    public static final int MAX_NAME = 256;
    public static final int MAX_ENCHANTMENTS = 128;
    public static final int MAX_ATTRIBUTES = 64;

    /** One attribute modifier line, stored as text so a bad value is a problem, not an exception. */
    public record AttributeLine(String attribute, String amountText, String operation, String slot) {
        public AttributeLine {
            attribute = attribute == null ? "" : attribute.trim();
            amountText = amountText == null ? "" : amountText.trim();
            operation = operation == null ? "" : operation.trim();
            slot = slot == null ? "" : slot.trim();
        }

        public double amount() {
            return Double.parseDouble(this.amountText);
        }

        public String display() {
            return this.attribute + " " + this.amountText + " " + this.operation + " " + this.slot;
        }
    }

    /** A validation or apply refusal. {@code code} is stable; {@code detail} is diagnostic. */
    public record Problem(String code, String detail) {
        public String key() {
            return "toolkit.item.problem." + this.code;
        }

        @Override
        public String toString() {
            return this.code + (this.detail == null || this.detail.isBlank() ? "" : ": " + this.detail);
        }
    }

    /** A stack-like destination. Implementations apply atomically or refuse. */
    public interface Target {
        /**
         * Replaces the target with the given edit. An implementation that cannot
         * apply every field must refuse without changing the previous stack.
         */
        List<Problem> apply(ItemEdit edit);
    }

    public static final List<String> OPERATIONS = List.of(
            "add_value", "add_multiplied_base", "add_multiplied_total");
    public static final List<String> SLOTS = List.of(
            "any", "mainhand", "offhand", "hand", "feet", "legs", "chest", "head",
            "armor", "body", "saddle");

    private String itemId;
    private int count = 1;
    private String customName = "";
    private final List<String> lore = new ArrayList<>();
    private final Map<String, Integer> enchantments = new TreeMap<>();
    private final List<AttributeLine> attributes = new ArrayList<>();
    private boolean unbreakable;
    private int damage;
    private String customNbt = "{}";

    public ItemEdit() {}

    public ItemEdit(String itemId, int count) {
        this.itemId = itemId;
        this.count = count;
    }

    public String itemId() {
        return this.itemId;
    }

    public ItemEdit setItemId(String value) {
        this.itemId = value == null ? null : value.trim();
        return this;
    }

    public int count() {
        return this.count;
    }

    public ItemEdit setCount(int value) {
        this.count = value;
        return this;
    }

    public String customName() {
        return this.customName;
    }

    public ItemEdit setCustomName(String value) {
        this.customName = value == null ? "" : value;
        return this;
    }

    public List<String> lore() {
        return List.copyOf(this.lore);
    }

    public ItemEdit setLore(List<String> lines) {
        this.lore.clear();
        if (lines != null) {
            for (String line : lines) {
                if (line != null) {
                    this.lore.add(line);
                }
            }
        }
        return this;
    }

    /** The lore box stores lines separated by {@code |}; an empty box means no lore. */
    public ItemEdit setLoreText(String text) {
        this.lore.clear();
        if (text != null && !text.isEmpty()) {
            for (String line : text.split("\\|", -1)) {
                this.lore.add(line);
            }
        }
        return this;
    }

    public String loreText() {
        return String.join("|", this.lore);
    }

    public Map<String, Integer> enchantments() {
        return new TreeMap<>(this.enchantments);
    }

    public ItemEdit setEnchantments(Map<String, Integer> values) {
        this.enchantments.clear();
        if (values != null) {
            this.enchantments.putAll(values);
        }
        return this;
    }

    public ItemEdit setEnchantment(String id, int level) {
        if (id == null || id.isBlank()) {
            return this;
        }
        if (level <= 0) {
            this.enchantments.remove(id.trim());
        } else {
            this.enchantments.put(id.trim(), level);
        }
        return this;
    }

    public List<AttributeLine> attributes() {
        return List.copyOf(this.attributes);
    }

    public ItemEdit setAttributes(List<AttributeLine> lines) {
        this.attributes.clear();
        if (lines != null) {
            this.attributes.addAll(lines);
        }
        return this;
    }

    public ItemEdit addAttribute(AttributeLine line) {
        this.attributes.add(line);
        return this;
    }

    public boolean unbreakable() {
        return this.unbreakable;
    }

    public ItemEdit setUnbreakable(boolean value) {
        this.unbreakable = value;
        return this;
    }

    public int damage() {
        return this.damage;
    }

    public ItemEdit setDamage(int value) {
        this.damage = value;
        return this;
    }

    public String customNbt() {
        return this.customNbt;
    }

    public ItemEdit setCustomNbt(String value) {
        this.customNbt = value == null || value.isBlank() ? "{}" : value.trim();
        return this;
    }

    public ItemEdit copy() {
        ItemEdit copy = new ItemEdit(this.itemId, this.count)
                .setCustomName(this.customName)
                .setLore(this.lore)
                .setEnchantments(this.enchantments)
                .setAttributes(this.attributes)
                .setUnbreakable(this.unbreakable)
                .setDamage(this.damage)
                .setCustomNbt(this.customNbt);
        return copy;
    }

    // ---------------------------------------------------------------- validate

    public List<Problem> validate() {
        List<Problem> problems = new ArrayList<>();
        if (this.itemId == null || this.itemId.isBlank()) {
            problems.add(new Problem("item.missing", ""));
        } else if (this.itemId.chars().anyMatch(Character::isWhitespace)) {
            problems.add(new Problem("item.whitespace", this.itemId));
        }
        if (this.count < 1 || this.count > MAX_COUNT) {
            problems.add(new Problem("count.range", this.count + " (1.." + MAX_COUNT + ")"));
        }
        if (this.customName.length() > MAX_NAME) {
            problems.add(new Problem("name.length", this.customName.length() + " (max " + MAX_NAME + ")"));
        }
        if (this.customName.indexOf('\n') >= 0) {
            problems.add(new Problem("name.newline", ""));
        }
        if (this.lore.size() > MAX_LORE_LINES) {
            problems.add(new Problem("lore.count", this.lore.size() + " (max " + MAX_LORE_LINES + ")"));
        }
        for (String line : this.lore) {
            if (line.length() > MAX_LORE_LINE) {
                problems.add(new Problem("lore.length", line.length() + " (max " + MAX_LORE_LINE + ")"));
                break;
            }
            if (line.indexOf('\n') >= 0) {
                problems.add(new Problem("lore.newline", ""));
                break;
            }
        }
        if (this.enchantments.size() > MAX_ENCHANTMENTS) {
            problems.add(new Problem("enchant.count", this.enchantments.size() + " (max "
                    + MAX_ENCHANTMENTS + ")"));
        }
        for (Map.Entry<String, Integer> entry : this.enchantments.entrySet()) {
            if (entry.getKey().isBlank()) {
                problems.add(new Problem("enchant.id", ""));
            }
            int level = entry.getValue() == null ? 0 : entry.getValue();
            if (level < 1 || level > MAX_ENCHANT_LEVEL) {
                problems.add(new Problem("enchant.level",
                        entry.getKey() + "=" + level + " (1.." + MAX_ENCHANT_LEVEL + ")"));
            }
        }
        if (this.attributes.size() > MAX_ATTRIBUTES) {
            problems.add(new Problem("attribute.count", this.attributes.size() + " (max "
                    + MAX_ATTRIBUTES + ")"));
        }
        for (AttributeLine line : this.attributes) {
            if (line.attribute().isBlank()) {
                problems.add(new Problem("attribute.id", ""));
            }
            try {
                double amount = line.amount();
                if (!Double.isFinite(amount)) {
                    problems.add(new Problem("attribute.amount", line.amountText()));
                }
            } catch (NumberFormatException bad) {
                problems.add(new Problem("attribute.amount", line.amountText()));
            }
            if (!OPERATIONS.contains(line.operation())) {
                problems.add(new Problem("attribute.operation", line.operation()));
            }
            if (!SLOTS.contains(line.slot())) {
                problems.add(new Problem("attribute.slot", line.slot()));
            }
        }
        if (this.damage < 0) {
            problems.add(new Problem("damage.range", Integer.toString(this.damage)));
        }
        String nbtError = Snbt.check(this.customNbt);
        if (!nbtError.isEmpty()) {
            problems.add(new Problem("nbt.parse", nbtError));
        }
        return problems;
    }

    /** Validates, then asks the target to apply atomically. */
    public List<Problem> applyTo(Target target) {
        List<Problem> problems = validate();
        if (!problems.isEmpty()) {
            return problems;
        }
        if (target == null) {
            return List.of(new Problem("target.missing", ""));
        }
        try {
            List<Problem> refused = target.apply(this.copy());
            return refused == null ? List.of() : refused;
        } catch (RuntimeException failure) {
            return List.of(new Problem("target.failed", String.valueOf(failure.getMessage())));
        }
    }

    // -------------------------------------------------------------- preset JSON

    public Json.ObjectValue toJson() {
        Map<String, Json.Value> root = new LinkedHashMap<>();
        root.put("kind", new Json.StringValue("toolkit:item"));
        root.put("version", new Json.NumberValue(Integer.toString(PresetStore.VERSION)));
        root.put("item", new Json.StringValue(this.itemId == null ? "" : this.itemId));
        root.put("count", new Json.NumberValue(Integer.toString(this.count)));
        root.put("customName", new Json.StringValue(this.customName));
        List<Json.Value> loreValues = new ArrayList<>();
        for (String line : this.lore) {
            loreValues.add(new Json.StringValue(line));
        }
        root.put("lore", new Json.ArrayValue(loreValues));
        Map<String, Json.Value> enchantValues = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : this.enchantments.entrySet()) {
            enchantValues.put(entry.getKey(), new Json.NumberValue(Integer.toString(entry.getValue())));
        }
        root.put("enchantments", new Json.ObjectValue(enchantValues));
        List<Json.Value> attributeValues = new ArrayList<>();
        for (AttributeLine line : this.attributes) {
            Map<String, Json.Value> entry = new LinkedHashMap<>();
            entry.put("attribute", new Json.StringValue(line.attribute()));
            entry.put("amount", new Json.NumberValue(line.amountText().isBlank()
                    ? "0" : line.amountText()));
            entry.put("operation", new Json.StringValue(line.operation()));
            entry.put("slot", new Json.StringValue(line.slot()));
            attributeValues.add(new Json.ObjectValue(entry));
        }
        root.put("attributes", new Json.ArrayValue(attributeValues));
        root.put("unbreakable", new Json.BooleanValue(this.unbreakable));
        root.put("damage", new Json.NumberValue(Integer.toString(this.damage)));
        root.put("customNbt", new Json.StringValue(this.customNbt));
        return new Json.ObjectValue(root);
    }

    /**
     * Reads an edit from a preset object. The version and kind checks live in
     * {@link PresetStore}; this method only maps fields and reports shape errors.
     */
    public static ItemEdit fromJson(Json.ObjectValue root) {
        ItemEdit edit = new ItemEdit();
        edit.setItemId(string(root, "item", ""));
        edit.setCount(integer(root, "count", 1));
        edit.setCustomName(string(root, "customName", ""));
        edit.setLore(stringList(root, "lore"));
        Json.Value enchantValue = root.get("enchantments");
        if (enchantValue != null) {
            if (!(enchantValue instanceof Json.ObjectValue enchantments)) {
                throw new Json.FormatException("'enchantments' must be an object");
            }
            for (Map.Entry<String, Json.Value> entry : enchantments.entries().entrySet()) {
                if (!(entry.getValue() instanceof Json.NumberValue number)) {
                    throw new Json.FormatException("enchantment '" + entry.getKey()
                            + "' must be a number");
                }
                edit.setEnchantment(entry.getKey(), number.asInt());
            }
        }
        Json.Value attributeValue = root.get("attributes");
        if (attributeValue != null) {
            if (!(attributeValue instanceof Json.ArrayValue attributes)) {
                throw new Json.FormatException("'attributes' must be an array");
            }
            for (Json.Value value : attributes.values()) {
                if (!(value instanceof Json.ObjectValue entry)) {
                    throw new Json.FormatException("each attribute must be an object");
                }
                edit.addAttribute(new AttributeLine(string(entry, "attribute", ""),
                        numberText(entry, "amount", "0"),
                        string(entry, "operation", "add_value"),
                        string(entry, "slot", "any")));
            }
        }
        Json.Value unbreakable = root.get("unbreakable");
        if (unbreakable != null) {
            if (!(unbreakable instanceof Json.BooleanValue bool)) {
                throw new Json.FormatException("'unbreakable' must be a boolean");
            }
            edit.setUnbreakable(bool.value());
        }
        edit.setDamage(integer(root, "damage", 0));
        edit.setCustomNbt(string(root, "customNbt", "{}"));
        return edit;
    }

    private static String string(Json.ObjectValue root, String key, String fallback) {
        Json.Value value = root.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Json.StringValue string)) {
            throw new Json.FormatException("'" + key + "' must be a string");
        }
        return string.value();
    }

    private static int integer(Json.ObjectValue root, String key, int fallback) {
        Json.Value value = root.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Json.NumberValue number)) {
            throw new Json.FormatException("'" + key + "' must be a number");
        }
        try {
            return number.asInt();
        } catch (NumberFormatException bad) {
            throw new Json.FormatException("'" + key + "' must be an integer");
        }
    }

    private static String numberText(Json.ObjectValue root, String key, String fallback) {
        Json.Value value = root.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Json.NumberValue number) {
            return number.literal();
        }
        if (value instanceof Json.StringValue string) {
            return string.value();
        }
        throw new Json.FormatException("'" + key + "' must be a number");
    }

    private static List<String> stringList(Json.ObjectValue root, String key) {
        Json.Value value = root.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof Json.ArrayValue array)) {
            throw new Json.FormatException("'" + key + "' must be an array");
        }
        List<String> out = new ArrayList<>();
        for (Json.Value element : array.values()) {
            if (!(element instanceof Json.StringValue string)) {
                throw new Json.FormatException("'" + key + "' must contain strings");
            }
            out.add(string.value());
        }
        return out;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ItemEdit that)) {
            return false;
        }
        return Objects.equals(this.itemId, that.itemId) && this.count == that.count
                && Objects.equals(this.customName, that.customName)
                && this.lore.equals(that.lore)
                && this.enchantments.equals(that.enchantments)
                && this.attributes.equals(that.attributes)
                && this.unbreakable == that.unbreakable
                && this.damage == that.damage
                && Objects.equals(this.customNbt, that.customNbt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.itemId, this.count, this.customName, this.lore,
                this.enchantments, this.attributes, this.unbreakable, this.damage,
                this.customNbt);
    }
}
