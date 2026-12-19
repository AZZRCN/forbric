package dev.toolkit.client;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.util.ProblemReporter;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * "What does the game actually write for this object right now?"
 *
 * <p>This is the generic answer to the requirement that an edit must be in the
 * <b>saved form</b>, not only in a live field. It asks the game's own serialiser
 * to produce the bytes it would write for the object, flattens them to
 * {@code path = value} leaves, and can diff two captures.
 *
 * <p>No per-type table is involved: the object's own save method is called, or,
 * for a {@code SavedData} that only exposes a codec, the public static
 * {@code CODEC} field on its class is encoded. A type that offers neither is
 * reported as "no saved-form probe" instead of guessed.
 *
 * <p>What it proves, and what it does not:
 *
 * <ul>
 *   <li>If a write leaves the capture unchanged, the value is <b>not</b> in the
 *       saved form. The UI labels that write "runtime only"; it is not sold as
 *       persistent.</li>
 *   <li>If the capture changes, the value is in the saved form of that object.
 *       The remaining question — does the world save actually flush that
 *       object? — is answered by the shutdown save and the removal test, not by
 *       this class.</li>
 *   <li>Calling a player's/entity's save method may update the object's own
 *       {@code LastUpdate}/{@code LastPlayed}-style tags? It reads only; the
 *       seen tag names in the captures are compared before/after the same
 *       operation, so a timestamp difference is reported rather than hidden.</li>
 * </ul>
 */
public final class SavedForm {

    /** One flattened serialised form. {@code leaves} is empty when unsupported. */
    public record Snapshot(String kind, Map<String, String> leaves, String note) {

        public boolean supported() {
            return !this.leaves.isEmpty() || (this.note != null && this.note.startsWith("ok"));
        }

        public int size() {
            return this.leaves.size();
        }
    }

    private SavedForm() {}

    /** Captures the game's own serialised form of {@code root}, or an unsupported note. */
    public static Snapshot capture(Object root) {
        if (root == null) {
            return new Snapshot("null", Map.of(), "no object");
        }
        try {
            if (root instanceof Entity entity) {
                return fromTag("entity:" + entity.getClass().getSimpleName(), entityTag(entity), "ok");
            }
            if (root instanceof BlockEntity blockEntity) {
                return fromTag("blockentity:" + blockEntity.getClass().getSimpleName(),
                        blockEntity.saveWithFullMetadata(registry(blockEntity.getLevel())), "ok");
            }
            if (root instanceof ServerLevel level && level.getLevelData() instanceof PrimaryLevelData data) {
                // The level's saved form is level.dat PLUS the SavedData files
                // (weather.dat, game_rules.dat, world_clocks.dat, ...). Both are
                // produced here by the same codec/method the save path uses.
                Map<String, String> leaves = new LinkedHashMap<>();
                flatten("level.dat", data.createTag(data.getSinglePlayerUUID()), leaves, 0);
                int containers = collectSavedData(level, leaves);
                return new Snapshot("level:" + level.dimension().identifier() + "+" + containers
                        + " SavedData", leaves, "ok");
            }
            if (root instanceof PrimaryLevelData data) {
                return fromTag("leveldata", data.createTag(data.getSinglePlayerUUID()), "ok");
            }
            Tag encoded = encodeWithPublicCodec(root);
            if (encoded != null) {
                return fromTag("saveddata:" + root.getClass().getSimpleName(), encoded, "ok");
            }
            return new Snapshot(root.getClass().getName(), Map.of(),
                    "no saved-form probe for this type (not an entity/block entity/level/SavedData with a public CODEC)");
        } catch (Throwable failure) {
            return new Snapshot(root.getClass().getName(), Map.of(), "capture failed: " + failure);
        }
    }

    private static Tag entityTag(Entity entity) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                registry(entity.level()));
        entity.save(output);
        return output.buildResult();
    }

    private static net.minecraft.core.HolderLookup.Provider registry(net.minecraft.world.level.Level level) {
        if (level != null) {
            return level.registryAccess();
        }
        return net.minecraft.core.RegistryAccess.EMPTY;
    }

    private static Snapshot fromTag(String kind, Tag tag, String note) {
        Map<String, String> leaves = new LinkedHashMap<>();
        flatten("", tag, leaves, 0);
        return new Snapshot(kind, leaves, note);
    }

    /**
     * Adds every {@code SavedData} reachable from {@code root} (identity walk,
     * depth bound) to the capture, encoded with its public {@code CODEC}. This is
     * what makes a weather/gamerule/clock edit visible in the "saved form".
     */
    private static int collectSavedData(Object root, Map<String, String> leaves) {
        java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<Object> queue = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<Integer> depths = new java.util.ArrayDeque<>();
        java.util.Set<Object> encoded = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        queue.push(root);
        depths.push(0);
        int count = 0;
        int visited = 0;
        while (!queue.isEmpty() && visited < 600) {
            Object current = queue.pop();
            int depth = depths.pop();
            if (current == null || !seen.add(current)) {
                continue;
            }
            visited++;
            if (current instanceof net.minecraft.world.level.saveddata.SavedData && depth > 0
                    && encoded.add(current)) {
                Tag tag = encodeWithPublicCodec(current);
                if (tag != null) {
                    flatten("saveddata." + current.getClass().getSimpleName(), tag, leaves, 0);
                    count++;
                }
            }
            if (depth >= 4) {
                continue;
            }
            for (Field field : current.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type.isPrimitive() || type.isEnum() || type == String.class
                        || type.getName().startsWith("java.")) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(current);
                    if (value != null) {
                        queue.push(value);
                        depths.push(depth + 1);
                    }
                } catch (Throwable ignored) {
                    // Inaccessible branch: the caller sees how many were encoded.
                }
            }
        }
        return count;
    }

    /**
     * Generic codec path for a {@code SavedData}: every one in this build exposes
     * {@code public static final Codec<Self> CODEC}. Reflection by shape, not a
     * class list.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Tag encodeWithPublicCodec(Object value) {
        for (Field field : value.getClass().getFields()) {
            if (!field.getName().equals("CODEC")) {
                continue;
            }
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if (!Codec.class.isAssignableFrom(field.getType())) {
                continue;
            }
            try {
                Codec codec = (Codec) field.get(null);
                DynamicOps<Tag> ops = (DynamicOps<Tag>) (DynamicOps<?>) NbtOps.INSTANCE;
                DataResult<Tag> result = codec.encodeStart(ops, value);
                return result.result().orElse(null);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static void flatten(String path, Tag tag, Map<String, String> out, int depth) {
        if (tag == null || depth > 12 || out.size() > 20000) {
            return;
        }
        if (tag instanceof CompoundTag compound) {
            if (compound.size() == 0) {
                out.put(path.isEmpty() ? "{}" : path, "{}");
                return;
            }
            for (String key : new TreeSet<>(compound.keySet())) {
                flatten(path.isEmpty() ? key : path + "." + key, compound.get(key), out, depth + 1);
            }
            return;
        }
        if (tag instanceof ListTag list) {
            if (list.isEmpty()) {
                out.put(path, "[]");
                return;
            }
            Tag first = list.get(0);
            if (first instanceof CompoundTag || first instanceof ListTag) {
                for (int i = 0; i < list.size(); i++) {
                    flatten(path + "[" + i + "]", list.get(i), out, depth + 1);
                }
                return;
            }
            out.put(path, list.toString());
            return;
        }
        out.put(path, tag.toString());
    }

    /**
     * Paths whose rendered value differs between the two captures. Capped so a
     * large object cannot flood a log line.
     */
    public static List<String> diff(Snapshot before, Snapshot after, int max) {
        if (before == null || after == null || !before.supported() || !after.supported()) {
            return List.of();
        }
        List<String> changed = new ArrayList<>();
        TreeSet<String> keys = new TreeSet<>();
        keys.addAll(before.leaves().keySet());
        keys.addAll(after.leaves().keySet());
        for (String key : keys) {
            String old = before.leaves().get(key);
            String now = after.leaves().get(key);
            if (old == null ? now != null : !old.equals(now)) {
                changed.add(key);
                if (changed.size() >= max) {
                    break;
                }
            }
        }
        return changed;
    }

    public static String render(List<String> paths) {
        if (paths.isEmpty()) {
            return "[]";
        }
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) {
                out.append(", ");
            }
            out.append(paths.get(i));
        }
        return out.append(']').toString();
    }
}
