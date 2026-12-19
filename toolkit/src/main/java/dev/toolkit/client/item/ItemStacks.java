package dev.toolkit.client.item;

import dev.toolkit.core.item.ItemEdit;
import dev.toolkit.core.item.Snbt;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.Unit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads a real {@code ItemStack} into the offline-tested {@link ItemEdit} model
 * and builds a replacement stack from a validated edit.
 *
 * <p>This is the only place 26.2's component model is touched. Two rules make it
 * safe to hand a malformed edit or a stale item here:
 *
 * <ul>
 *   <li>every id is resolved <b>before</b> anything is written; an unknown item,
 *       enchantment or attribute is a named problem and no stack is returned;</li>
 *   <li>the replacement is built on a copy (or on a fresh stack when the item
 *       changes), so the previous stack is untouched when any check fails.</li>
 * </ul>
 *
 * <p>The bounds the model already enforces are re-checked against the live item:
 * the item's own max stack size and max damage are narrower than the model's
 * outer limits.
 */
public final class ItemStacks {

    /** A built stack, or the problems that prevented it. Never both. */
    public record Build(ItemStack stack, List<ItemEdit.Problem> problems) {
        public boolean ok() {
            return this.stack != null && this.problems.isEmpty();
        }
    }

    private ItemStacks() {}

    public static ItemEdit read(ItemStack stack) {
        ItemEdit edit = new ItemEdit();
        if (stack == null || stack.isEmpty()) {
            edit.setItemId("");
            edit.setCount(0);
            return edit;
        }
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        edit.setItemId(id == null ? "" : id.toString());
        edit.setCount(stack.getCount());
        Component name = stack.get(DataComponents.CUSTOM_NAME);
        edit.setCustomName(name == null ? "" : name.getString());
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore != null) {
            List<String> lines = new ArrayList<>();
            for (Component line : lore.lines()) {
                lines.add(line.getString());
            }
            edit.setLore(lines);
        }
        Map<String, Integer> enchantments = new LinkedHashMap<>();
        for (Map.Entry<Holder<Enchantment>, Integer> entry : stack.getEnchantments().entrySet()) {
            String key = entry.getKey().unwrapKey()
                    .map(resourceKey -> resourceKey.identifier().toString())
                    .orElse("[unregistered]");
            enchantments.put(key, entry.getValue());
        }
        edit.setEnchantments(enchantments);
        ItemAttributeModifiers modifiers = stack.get(DataComponents.ATTRIBUTE_MODIFIERS);
        if (modifiers != null) {
            for (ItemAttributeModifiers.Entry entry : modifiers.modifiers()) {
                String attribute = entry.attribute().unwrapKey()
                        .map(resourceKey -> resourceKey.identifier().toString())
                        .orElse("[unregistered]");
                edit.addAttribute(new ItemEdit.AttributeLine(attribute,
                        trimNumber(entry.modifier().amount()),
                        entry.modifier().operation().getSerializedName(),
                        entry.slot().getSerializedName()));
            }
        }
        edit.setUnbreakable(stack.has(DataComponents.UNBREAKABLE));
        edit.setDamage(stack.getDamageValue());
        try {
            CustomData custom = stack.get(DataComponents.CUSTOM_DATA);
            edit.setCustomNbt(custom == null || custom.isEmpty() ? "{}"
                    : Snbt.render(ItemNbtBridge.fromTag(custom.copyTag())));
        } catch (RuntimeException bad) {
            // A custom_data tag with a shape this bridge does not map must not
            // break the panel; the raw NBT view is still available for the rest.
            edit.setCustomNbt("{}");
        }
        return edit;
    }

    /**
     * Builds a replacement for {@code base}. {@code base} is copied when the item
     * is unchanged, so components this panel does not expose survive; when the
     * item id changes, a fresh stack from the item's defaults is used.
     */
    public static Build build(Minecraft mc, ItemStack base, ItemEdit edit) {
        List<ItemEdit.Problem> problems = new ArrayList<>(edit.validate());
        if (!problems.isEmpty()) {
            return new Build(null, problems);
        }
        Identifier itemId = Identifier.tryParse(edit.itemId());
        if (itemId == null) {
            return new Build(null, List.of(new ItemEdit.Problem("item.invalid", edit.itemId())));
        }
        Optional<Holder.Reference<Item>> item = BuiltInRegistries.ITEM.get(itemId);
        if (item.isEmpty()) {
            return new Build(null, List.of(new ItemEdit.Problem("item.unknown", edit.itemId())));
        }
        if (mc.level == null) {
            return new Build(null, List.of(new ItemEdit.Problem("no.level", "")));
        }
        ItemStack out;
        boolean sameItem = base != null && !base.isEmpty() && base.getItem() == item.get().value();
        out = sameItem ? base.copy() : new ItemStack(item.get(), 1);
        if (edit.count() > out.getMaxStackSize()) {
            problems.add(new ItemEdit.Problem("count.max",
                    edit.count() + " > " + out.getMaxStackSize()));
        }
        if (edit.damage() > 0) {
            if (!out.isDamageableItem()) {
                problems.add(new ItemEdit.Problem("damage.not.damageable",
                        BuiltInRegistries.ITEM.getKey(out.getItem()).toString()));
            } else if (edit.damage() > out.getMaxDamage()) {
                problems.add(new ItemEdit.Problem("damage.max",
                        edit.damage() + " > " + out.getMaxDamage()));
            }
        }
        Map<String, Holder<Enchantment>> enchantments = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : edit.enchantments().entrySet()) {
            Identifier enchantId = Identifier.tryParse(entry.getKey());
            if (enchantId == null) {
                problems.add(new ItemEdit.Problem("enchant.invalid", entry.getKey()));
                continue;
            }
            Optional<Holder.Reference<Enchantment>> holder = mc.level.registryAccess()
                    .lookupOrThrow(Registries.ENCHANTMENT)
                    .get(ResourceKey.create(Registries.ENCHANTMENT, enchantId));
            if (holder.isEmpty()) {
                problems.add(new ItemEdit.Problem("enchant.unknown", entry.getKey()));
            } else {
                enchantments.put(entry.getKey(), holder.get());
            }
        }
        Map<String, Holder<Attribute>> attributes = new LinkedHashMap<>();
        for (ItemEdit.AttributeLine line : edit.attributes()) {
            Identifier attributeId = Identifier.tryParse(line.attribute());
            if (attributeId == null) {
                problems.add(new ItemEdit.Problem("attribute.invalid", line.attribute()));
                continue;
            }
            Optional<Holder.Reference<Attribute>> holder = BuiltInRegistries.ATTRIBUTE.get(attributeId);
            if (holder.isEmpty()) {
                problems.add(new ItemEdit.Problem("attribute.unknown", line.attribute()));
                continue;
            }
            if (!attributes.containsKey(line.attribute())) {
                attributes.put(line.attribute(), holder.get());
            }
        }
        if (!problems.isEmpty()) {
            return new Build(null, problems);
        }

        out.setCount(edit.count());
        if (edit.customName().isBlank()) {
            out.remove(DataComponents.CUSTOM_NAME);
        } else {
            out.set(DataComponents.CUSTOM_NAME, Component.literal(edit.customName()));
        }
        if (edit.lore().isEmpty()) {
            out.remove(DataComponents.LORE);
        } else {
            out.set(DataComponents.LORE, new ItemLore(edit.lore().stream()
                    .map(line -> (Component) Component.literal(line)).toList()));
        }
        if (enchantments.isEmpty()) {
            out.remove(DataComponents.ENCHANTMENTS);
        } else {
            ItemEnchantments.Mutable mutable = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            for (Map.Entry<String, Integer> entry : edit.enchantments().entrySet()) {
                Holder<Enchantment> holder = enchantments.get(entry.getKey());
                if (holder != null) {
                    mutable.set(holder, entry.getValue());
                }
            }
            out.set(DataComponents.ENCHANTMENTS, mutable.toImmutable());
        }
        if (edit.attributes().isEmpty()) {
            out.remove(DataComponents.ATTRIBUTE_MODIFIERS);
        } else {
            ItemAttributeModifiers.Builder builder = ItemAttributeModifiers.builder();
            int index = 0;
            for (ItemEdit.AttributeLine line : edit.attributes()) {
                Holder<Attribute> holder = attributes.get(line.attribute());
                EquipmentSlotGroup slot = slotGroup(line.slot());
                AttributeModifier.Operation operation = operation(line.operation());
                if (holder == null || slot == null || operation == null) {
                    return new Build(null, List.of(new ItemEdit.Problem("attribute.invalid",
                            line.display())));
                }
                builder.add(holder, new AttributeModifier(
                        Identifier.fromNamespaceAndPath("toolkit", "workshop_" + index),
                        line.amount(), operation), slot);
                index++;
            }
            out.set(DataComponents.ATTRIBUTE_MODIFIERS, builder.build());
        }
        if (edit.unbreakable()) {
            out.set(DataComponents.UNBREAKABLE, Unit.INSTANCE);
        } else {
            out.remove(DataComponents.UNBREAKABLE);
        }
        if (edit.damage() > 0) {
            out.setDamageValue(edit.damage());
        } else {
            out.remove(DataComponents.DAMAGE);
        }
        try {
            CompoundTag tag = ItemNbtBridge.toTag(Snbt.parseCompound(edit.customNbt()));
            CustomData.set(DataComponents.CUSTOM_DATA, out, tag);
        } catch (Snbt.ParseException bad) {
            return new Build(null, List.of(new ItemEdit.Problem("nbt.parse", bad.getMessage())));
        }
        return new Build(out, List.of());
    }

    private static EquipmentSlotGroup slotGroup(String name) {
        for (EquipmentSlotGroup group : EquipmentSlotGroup.values()) {
            if (group.getSerializedName().equals(name)) {
                return group;
            }
        }
        return null;
    }

    private static AttributeModifier.Operation operation(String name) {
        for (AttributeModifier.Operation operation : AttributeModifier.Operation.values()) {
            if (operation.getSerializedName().equals(name)) {
                return operation;
            }
        }
        return null;
    }

    private static String trimNumber(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1.0e9) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }
}
