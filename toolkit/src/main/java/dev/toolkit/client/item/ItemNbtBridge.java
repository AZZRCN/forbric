package dev.toolkit.client.item;

import dev.toolkit.core.item.Snbt;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The thin bridge between the offline-validated {@link Snbt} tree and the game's
 * real {@link Tag} tree.
 *
 * <p>The validation, canonical rendering and path editing all happen on the
 * {@code Snbt} side (proven by {@code itemWorkshopSelfTest}); this class only
 * maps equal shapes, so there is exactly one parser in the write path.
 */
public final class ItemNbtBridge {

    private ItemNbtBridge() {}

    public static CompoundTag toTag(Snbt.Compound compound) {
        CompoundTag out = new CompoundTag();
        for (Map.Entry<String, Snbt.Value> entry : compound.entries().entrySet()) {
            out.put(entry.getKey(), toTag(entry.getValue()));
        }
        return out;
    }

    public static Tag toTag(Snbt.Value value) {
        if (value instanceof Snbt.Compound compound) {
            return toTag(compound);
        }
        if (value instanceof Snbt.ListValue list) {
            ListTag out = new ListTag();
            for (Snbt.Value element : list.values()) {
                out.add(toTag(element));
            }
            return out;
        }
        if (value instanceof Snbt.ByteValue b) {
            return new ByteTag(b.value());
        }
        if (value instanceof Snbt.ShortValue s) {
            return new ShortTag(s.value());
        }
        if (value instanceof Snbt.IntValue i) {
            return new IntTag(i.value());
        }
        if (value instanceof Snbt.LongValue l) {
            return new LongTag(l.value());
        }
        if (value instanceof Snbt.FloatValue f) {
            return new FloatTag(f.value());
        }
        if (value instanceof Snbt.DoubleValue d) {
            return new DoubleTag(d.value());
        }
        if (value instanceof Snbt.StringValue s) {
            return new StringTag(s.value());
        }
        if (value instanceof Snbt.ByteArray bytes) {
            return new ByteArrayTag(bytes.values());
        }
        if (value instanceof Snbt.IntArray ints) {
            return new IntArrayTag(ints.values());
        }
        if (value instanceof Snbt.LongArray longs) {
            return new LongArrayTag(longs.values());
        }
        throw new IllegalArgumentException("unsupported SNBT value " + value);
    }

    public static Snbt.Compound fromTag(CompoundTag tag) {
        Map<String, Snbt.Value> entries = new LinkedHashMap<>();
        for (String key : tag.keySet()) {
            Tag value = tag.get(key);
            if (value != null) {
                entries.put(key, fromTag(value));
            }
        }
        return new Snbt.Compound(entries);
    }

    public static Snbt.Value fromTag(Tag tag) {
        return switch (tag.getId()) {
            case Tag.TAG_BYTE -> new Snbt.ByteValue(tag.asByte().orElse((byte) 0));
            case Tag.TAG_SHORT -> new Snbt.ShortValue(tag.asShort().orElse((short) 0));
            case Tag.TAG_INT -> new Snbt.IntValue(tag.asInt().orElse(0));
            case Tag.TAG_LONG -> new Snbt.LongValue(tag.asLong().orElse(0L));
            case Tag.TAG_FLOAT -> new Snbt.FloatValue(tag.asFloat().orElse(0.0f));
            case Tag.TAG_DOUBLE -> new Snbt.DoubleValue(tag.asDouble().orElse(0.0));
            case Tag.TAG_STRING -> new Snbt.StringValue(tag.asString().orElse(""));
            case Tag.TAG_BYTE_ARRAY -> new Snbt.ByteArray(tag.asByteArray().orElse(new byte[0]));
            case Tag.TAG_INT_ARRAY -> new Snbt.IntArray(tag.asIntArray().orElse(new int[0]));
            case Tag.TAG_LONG_ARRAY -> new Snbt.LongArray(tag.asLongArray().orElse(new long[0]));
            case Tag.TAG_LIST -> list((ListTag) tag);
            case Tag.TAG_COMPOUND -> fromTag((CompoundTag) tag);
            default -> throw new IllegalArgumentException("unsupported tag id " + tag.getId());
        };
    }

    private static Snbt.ListValue list(ListTag tag) {
        List<Snbt.Value> values = new ArrayList<>();
        for (int i = 0; i < tag.size(); i++) {
            values.add(fromTag(tag.get(i)));
        }
        return new Snbt.ListValue(values);
    }
}
