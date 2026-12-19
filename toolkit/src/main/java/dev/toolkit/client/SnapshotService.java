package dev.toolkit.client;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.toolkit.core.snapshot.Snapshot;
import dev.toolkit.core.snapshot.SnapshotDiff;
import dev.toolkit.core.snapshot.SnapshotRefusal;
import dev.toolkit.core.snapshot.SnapshotRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Region snapshot / restore on the integrated server.
 *
 * <h2>How the capture works</h2>
 *
 * <p>Block states are read from the live {@link ServerLevel} and encoded by
 * {@link #encodeState(BlockState)} as {@code id[property=value,...]} with the
 * properties sorted, so the snapshot is deterministic and a diff is a string
 * comparison. Air is not stored; the region box plus the sparse non-air set is
 * exact because a restore walks every position in the box.
 *
 * <p>Block entity NBT comes from the game's own serialiser
 * ({@link BlockEntity#saveWithFullMetadata}), and entity NBT from
 * {@link Entity#save}. Values are stored as <b>canonical SNBT</b>: compounds are
 * re-emitted with sorted keys, so two captures of identical game data are
 * byte-identical strings. Reading back goes through the same game parsers
 * ({@link TagParser}) and loaders ({@link BlockEntity#loadWithComponents},
 * {@link EntityType#create}).
 *
 * <h2>How the restore works</h2>
 *
 * <p>Every write goes through the level's own API:
 * {@link Level#setBlock(BlockPos, BlockState, int)} for blocks (which creates and
 * removes block entities), {@code BlockEntity#loadWithComponents} for block
 * entity NBT, {@link ServerLevel#addFreshEntity} and {@link Entity#discard()} for
 * entities. No save file is opened or written; the game's normal save path
 * flushes the live objects, exactly like the persistence layer. Chunks touched
 * by the restore are marked unsaved by {@code setBlock}, and block entities get
 * {@code setChanged()} plus {@code markUnsaved()}.
 *
 * <h2>Rails (all mandatory)</h2>
 *
 * <ul>
 *   <li>region cap ({@link SnapshotRegion#validate()}) - refused, not clamped;</li>
 *   <li>format version - checked in {@link Snapshot#read} before anything else;</li>
 *   <li>same dimension, world writable ({@code noSave}), chunks loaded (or loaded
 *       explicitly with the caller's consent);</li>
 *   <li>an automatic {@code pre-restore} snapshot written before any block is
 *       touched - if it cannot be written, the restore does not start;</li>
 *   <li>the UI requires an explicit confirmation before calling
 *       {@link #restore} with {@code confirmed=true}.</li>
 * </ul>
 */
public final class SnapshotService {

    public static final String KIND_MANUAL = "manual";
    public static final String KIND_PRE_RESTORE = "pre-restore";
    public static final String KIND_VERIFY = "verify";

    private static final DateTimeFormatter ID_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);
    private static final java.util.concurrent.atomic.AtomicInteger ID_SEQUENCE =
            new java.util.concurrent.atomic.AtomicInteger();

    private SnapshotService() {}

    // --------------------------------------------------------------- anchoring

    /** The integrated-server level for the dimension the client is in, or null. */
    public static ServerLevel serverLevel(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null || mc.level == null) {
            return null;
        }
        return server.getLevel(mc.level.dimension());
    }

    public static ServerLevel levelFor(Minecraft mc, String dimension) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return null;
        }
        for (ServerLevel level : server.getAllLevels()) {
            if (level.dimension().identifier().toString().equals(dimension)) {
                return level;
            }
        }
        return null;
    }

    /** {@code <world>/toolkit/snapshots}; travels with the save. */
    public static Path snapshotDir(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            throw new SnapshotRefusal("no-server",
                    "snapshots need the integrated server (singleplayer); a remote server's world"
                            + " directory is not reachable from this client");
        }
        return server.getWorldPath(LevelResource.ROOT).resolve("toolkit").resolve("snapshots");
    }

    public static String newId(String kind) {
        // Millisecond stamp plus a per-JVM sequence: two captures in the same
        // millisecond (pre-restore immediately before a restore) must not collide,
        // or the safety net would overwrite the snapshot it protects.
        return ID_FORMAT.format(Instant.now()) + "-" + ID_SEQUENCE.incrementAndGet() + "-" + kind;
    }

    // ---------------------------------------------------------------- encoding

    /** {@code minecraft:oak_stairs[facing=east,half=bottom,...]} with sorted properties. */
    public static String encodeState(BlockState state) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        StringBuilder out = new StringBuilder(id == null ? "minecraft:air" : id.toString());
        List<Property.Value<?>> values = new ArrayList<>(state.getValues().toList());
        if (!values.isEmpty()) {
            values.sort(Comparator.comparing(value -> value.property().getName()));
            out.append('[');
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                Property.Value<?> value = values.get(i);
                out.append(value.property().getName()).append('=').append(value.valueName());
            }
            out.append(']');
        }
        return out.toString();
    }

    public static BlockState decodeState(String encoded) {
        int bracket = encoded.indexOf('[');
        String idPart = bracket < 0 ? encoded : encoded.substring(0, bracket);
        Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(idPart));
        if (block == null) {
            throw new SnapshotRefusal("block-id", "unknown block id '" + idPart + "'");
        }
        BlockState state = block.defaultBlockState();
        if (bracket >= 0) {
            if (!encoded.endsWith("]")) {
                throw new SnapshotRefusal("block-state", "malformed block state '" + encoded + "'");
            }
            String properties = encoded.substring(bracket + 1, encoded.length() - 1);
            if (!properties.isEmpty()) {
                for (String pair : properties.split(",")) {
                    int equals = pair.indexOf('=');
                    if (equals <= 0) {
                        throw new SnapshotRefusal("block-state",
                                "malformed property '" + pair + "' in '" + encoded + "'");
                    }
                    String name = pair.substring(0, equals);
                    String valueName = pair.substring(equals + 1);
                    Property<?> property = findProperty(state, name);
                    if (property == null) {
                        throw new SnapshotRefusal("block-property",
                                "block " + idPart + " has no property '" + name + "'");
                    }
                    state = withValue(state, property, valueName);
                }
            }
        }
        return state;
    }

    private static Property<?> findProperty(BlockState state, String name) {
        for (Property<?> property : state.getProperties()) {
            if (property.getName().equals(name)) {
                return property;
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState withValue(BlockState state, Property property, String valueName) {
        Optional<?> value = property.getValue(valueName);
        if (value.isEmpty()) {
            throw new SnapshotRefusal("block-property",
                    "property '" + property.getName() + "' has no value '" + valueName + "'");
        }
        return state.setValue(property, (Comparable) value.get());
    }

    /**
     * Deterministic SNBT: compound keys sorted, arrays and leaves rendered by the
     * game's own tag writers. Two equal game values produce equal strings.
     */
    public static String canonicalNbt(Tag tag) {
        StringBuilder out = new StringBuilder();
        appendCanonical(tag, out);
        return out.toString();
    }

    private static void appendCanonical(Tag tag, StringBuilder out) {
        if (tag instanceof CompoundTag compound) {
            out.append('{');
            boolean first = true;
            for (String key : new TreeSet<>(compound.keySet())) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(StringTag.valueOf(key)).append(':');
                Tag value = compound.get(key);
                if (value == null) {
                    out.append("0b");
                } else {
                    appendCanonical(value, out);
                }
            }
            out.append('}');
        } else if (tag instanceof ListTag list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                appendCanonical(list.get(i), out);
            }
            out.append(']');
        } else if (tag instanceof ByteArrayTag || tag instanceof IntArrayTag
                || tag instanceof LongArrayTag) {
            out.append(tag);
        } else if (tag == null) {
            out.append("0b");
        } else {
            out.append(tag);
        }
    }

    public static CompoundTag parseNbt(String canonical) {
        try {
            return TagParser.parseCompoundFully(canonical);
        } catch (CommandSyntaxException bad) {
            throw new SnapshotRefusal("nbt", "stored NBT does not parse: " + bad.getMessage());
        }
    }

    /**
     * Flattens a tag to sorted {@code path -> rendered value} leaves. Used to name
     * every field that differs between a snapshot's NBT and the live/reloaded NBT,
     * so "NBT changed" can never be an unexplained verdict.
     */
    public static Map<String, String> flattenNbt(Tag tag) {
        Map<String, String> out = new java.util.TreeMap<>();
        flattenInto("", tag, out, 0);
        return out;
    }

    private static void flattenInto(String path, Tag tag, Map<String, String> out, int depth) {
        if (tag == null || depth > 16 || out.size() > 20000) {
            return;
        }
        if (tag instanceof CompoundTag compound) {
            if (compound.isEmpty()) {
                out.put(path.isEmpty() ? "{}" : path, "{}");
                return;
            }
            for (String key : new TreeSet<>(compound.keySet())) {
                flattenInto(path.isEmpty() ? key : path + "." + key, compound.get(key), out,
                        depth + 1);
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
                    flattenInto(path + "[" + i + "]", list.get(i), out, depth + 1);
                }
                return;
            }
            out.put(path, list.toString());
            return;
        }
        out.put(path, tag.toString());
    }

    // ----------------------------------------------------------------- capture

    /** Captures the region on the server thread. */
    public static Snapshot capture(Minecraft mc, SnapshotRegion region, String kind, String note) {
        ServerLevel level = serverLevel(mc);
        if (level == null) {
            throw new SnapshotRefusal("no-server", "no integrated-server level to capture");
        }
        region.validate();
        Snapshot snapshot = Snapshot.forRegion(region, level.dimension().identifier().toString(),
                newId(kind), kind, note);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        Map<String, Integer> palette = new LinkedHashMap<>();
        for (int y = region.minY(); y <= region.maxY(); y++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                for (int x = region.minX(); x <= region.maxX(); x++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) {
                        continue;
                    }
                    String encoded = encodeState(state);
                    Integer index = palette.get(encoded);
                    if (index == null) {
                        index = snapshot.intern(encoded);
                        palette.put(encoded, index);
                    }
                    snapshot.addBlock(x, y, z, index);
                    if (state.hasBlockEntity()) {
                        BlockEntity blockEntity = level.getBlockEntity(cursor);
                        if (blockEntity != null) {
                            CompoundTag tag = blockEntity.saveWithFullMetadata(level.registryAccess());
                            snapshot.putBlockEntity(Snapshot.blockKey(x, y, z), canonicalNbt(tag));
                        }
                    }
                }
            }
        }
        for (Entity entity : level.getAllEntities()) {
            if (entity instanceof Player) {
                continue;
            }
            BlockPos position = entity.blockPosition();
            if (!region.contains(position.getX(), position.getY(), position.getZ())) {
                continue;
            }
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                    level.registryAccess());
            entity.save(output);
            Identifier typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            snapshot.entities.add(new Snapshot.EntityRecord(
                    typeId == null ? "" : typeId.toString(), entity.getUUID().toString(),
                    canonicalNbt(output.buildResult()), entity.getX(), entity.getY(), entity.getZ()));
        }
        snapshot.normalise();
        return snapshot;
    }

    public static Path write(Minecraft mc, Snapshot snapshot) throws IOException {
        Path path = snapshotDir(mc).resolve(snapshot.id + ".json");
        snapshot.write(path);
        return path;
    }

    // -------------------------------------------------------------------- list

    public record Entry(Path path, Snapshot snapshot, String error, long bytes) {
        public String label() {
            if (this.snapshot == null) {
                return I18n.s("toolkit.snapshot.row.unreadable", this.path.getFileName());
            }
            Snapshot value = this.snapshot;
            return I18n.s("toolkit.snapshot.row", value.id, humanBytes(this.bytes),
                    value.blockCount, value.blockEntities.size(), value.entityCount);
        }

        public String detail() {
            if (this.snapshot == null) {
                return this.error;
            }
            return I18n.s("toolkit.snapshot.detail", this.snapshot.dimension,
                    this.snapshot.region().describe(), this.snapshot.region().chunkSummary(),
                    this.snapshot.created,
                    this.snapshot.note == null || this.snapshot.note.isBlank()
                            ? "" : I18n.s("toolkit.snapshot.detail.note", this.snapshot.note));
        }
    }

    public static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    /** Newest first; a malformed file is shown with its refusal, not hidden. */
    public static List<Entry> list(Minecraft mc) {
        Path dir;
        try {
            dir = snapshotDir(mc);
        } catch (SnapshotRefusal refusal) {
            return List.of();
        }
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(path -> {
                try {
                    long bytes = Files.size(path);
                    Snapshot snapshot = Snapshot.read(path);
                    entries.add(new Entry(path, snapshot, "", bytes));
                } catch (SnapshotRefusal refusal) {
                    entries.add(new Entry(path, null, refusal.line(), sizeOrZero(path)));
                } catch (IOException failure) {
                    entries.add(new Entry(path, null,
                            I18n.s("toolkit.snapshot.io", failure.getMessage()),
                            sizeOrZero(path)));
                }
            });
        } catch (IOException failure) {
            return List.of();
        }
        entries.sort(Comparator.comparing(
                (Entry entry) -> entry.snapshot() == null ? "" : entry.snapshot().created)
                .reversed());
        return entries;
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException ignored) {
            return 0L;
        }
    }

    public static Snapshot read(Minecraft mc, Path path) throws IOException {
        return Snapshot.read(path);
    }

    // -------------------------------------------------------------------- diff

    /** Captures the live region and compares it with the snapshot (loads chunks). */
    public static SnapshotDiff.Result diff(Minecraft mc, Snapshot snapshot) {
        Snapshot current = capture(mc, snapshot.regionSpec(), KIND_VERIFY,
                I18n.s("toolkit.snapshot.note.diff", snapshot.id));
        return SnapshotDiff.compare(snapshot, current);
    }

    // ----------------------------------------------------------------- restore

    public record RestoreResult(String refusal, String refusalCode, String preSnapshotId,
            int blocksCompared, int blocksChanged, int blocksUnchanged, int blocksFailed,
            int blockEntitiesCompared, int blockEntitiesChanged, int blockEntitiesUnchanged,
            int blockEntitiesFailed, int entitiesCompared, int entitiesChanged, int entitiesAdded,
            int entitiesRemoved, int entitiesUnchanged, int entitiesFailed, int chunksLoadedNow,
            List<String> samples) {

        public boolean ok() {
            return this.refusal == null;
        }

        public boolean exact() {
            return ok() && this.blocksFailed == 0 && this.blockEntitiesFailed == 0
                    && this.entitiesFailed == 0;
        }

        public String summary() {
            if (!ok()) {
                return I18n.s("toolkit.snapshot.refused", this.refusalCode, this.refusal);
            }
            return I18n.s("toolkit.snapshot.restore.summary",
                    this.blocksChanged, this.blocksUnchanged, this.blocksFailed,
                    this.blocksCompared, this.blockEntitiesChanged, this.blockEntitiesUnchanged,
                    this.blockEntitiesFailed, this.blockEntitiesCompared, this.entitiesChanged,
                    this.entitiesAdded, this.entitiesRemoved, this.entitiesFailed,
                    this.entitiesUnchanged, this.entitiesCompared, this.preSnapshotId,
                    this.chunksLoadedNow > 0
                            ? I18n.s("toolkit.snapshot.restore.chunks", this.chunksLoadedNow) : "");
        }

        private static RestoreResult refused(String code, String message) {
            // 15 zero count fields between preSnapshotId and samples, in record order.
            return new RestoreResult(message, code, "",
                    0, 0, 0, 0,
                    0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0,
                    0, List.of());
        }
    }

    /** Read-only check used by the UI before it offers the confirm step. */
    public static RestoreResult precheck(Minecraft mc, Snapshot snapshot, boolean loadChunks) {
        try {
            Check check = check(mc, snapshot, loadChunks);
            if (check.refusalCode != null) {
                return RestoreResult.refused(check.refusalCode, check.refusalMessage);
            }
            return new RestoreResult(null, null, "", (int) snapshot.regionSpec().volume(), 0, 0, 0,
                    snapshot.blockEntities.size(), 0, 0, 0, snapshot.entityCount, 0, 0, 0, 0, 0,
                    check.loadedNow, List.of());
        } catch (SnapshotRefusal refusal) {
            return RestoreResult.refused(refusal.code(), refusal.getMessage());
        }
    }

    private record Check(ServerLevel level, String refusalCode, String refusalMessage,
            int loadedNow) {}

    private static Check check(Minecraft mc, Snapshot snapshot, boolean loadChunks) {
        SnapshotRegion region = snapshot.regionSpec();
        ServerLevel level = levelFor(mc, snapshot.dimension);
        if (level == null) {
            return new Check(null, "dimension",
                    "the snapshot's dimension " + snapshot.dimension + " is not loaded in this world",
                    0);
        }
        if (level.noSave()) {
            return new Check(level, "read-only",
                    "the world is marked read-only/noSave; a restore would not be saved", 0);
        }
        int loadedNow = 0;
        List<int[]> missing = new ArrayList<>();
        for (int chunkX = region.minChunkX(); chunkX <= region.maxChunkX(); chunkX++) {
            for (int chunkZ = region.minChunkZ(); chunkZ <= region.maxChunkZ(); chunkZ++) {
                if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
                    missing.add(new int[] {chunkX, chunkZ});
                }
            }
        }
        if (!missing.isEmpty()) {
            if (!loadChunks) {
                return new Check(level, "not-loaded",
                        missing.size() + " chunk(s) of " + region.chunkSummary()
                                + " are not loaded; explicit load was not requested", 0);
            }
            for (int[] chunk : missing) {
                level.getChunk(chunk[0], chunk[1]);
                if (level.getChunkSource().hasChunk(chunk[0], chunk[1])) {
                    loadedNow++;
                }
            }
            if (loadedNow != missing.size()) {
                return new Check(level, "not-loaded",
                        "explicit load reached " + loadedNow + "/" + missing.size() + " chunk(s)",
                        loadedNow);
            }
        }
        return new Check(level, null, null, loadedNow);
    }

    /**
     * Restores the snapshot through the level's own APIs.
     *
     * <p>The automatic pre-restore snapshot is taken and written <b>before</b> the
     * first block is touched. If it cannot be written, nothing is changed.
     */
    public static RestoreResult restore(Minecraft mc, Snapshot snapshot, boolean loadChunks,
            boolean confirmed) {
        if (!confirmed) {
            return RestoreResult.refused("confirm",
                    "restore needs an explicit confirmation; no block has been touched");
        }
        // Defence in depth: the file-read path refuses a foreign format/version,
        // and the restore refuses an in-memory snapshot that was tampered with.
        if (!Snapshot.FORMAT.equals(snapshot.format)) {
            return RestoreResult.refused("format",
                    "not a toolkit snapshot: format='" + snapshot.format + "'");
        }
        if (snapshot.version != Snapshot.VERSION) {
            return RestoreResult.refused("version", "snapshot format version " + snapshot.version
                    + " is not supported (expected " + Snapshot.VERSION + ")");
        }
        Check check;
        try {
            check = check(mc, snapshot, loadChunks);
        } catch (SnapshotRefusal refusal) {
            return RestoreResult.refused(refusal.code(), refusal.getMessage());
        }
        if (check.refusalCode != null) {
            return RestoreResult.refused(check.refusalCode, check.refusalMessage);
        }
        ServerLevel level = check.level;

        // Mandatory safety net first: if this fails, the restore does not start.
        Snapshot pre;
        Path prePath;
        try {
            pre = capture(mc, snapshot.regionSpec(), KIND_PRE_RESTORE,
                    I18n.s("toolkit.snapshot.note.pre", snapshot.id));
            prePath = write(mc, pre);
        } catch (SnapshotRefusal refusal) {
            return RestoreResult.refused("pre-snapshot", refusal.line());
        } catch (IOException failure) {
            return RestoreResult.refused("pre-snapshot",
                    "could not write the automatic pre-restore snapshot: " + failure);
        } catch (RuntimeException failure) {
            return RestoreResult.refused("pre-snapshot",
                    "the automatic pre-restore snapshot failed: " + failure);
        }
        System.out.println("[ToolkitSnapshot] PRE-RESTORE id=" + pre.id
                + " bytes=" + sizeOrZero(prePath) + " path=" + prePath);

        try {
            return apply(level, snapshot, check.loadedNow, pre.id);
        } catch (SnapshotRefusal refusal) {
            return RestoreResult.refused(refusal.code(), refusal.getMessage());
        } catch (RuntimeException failure) {
            return RestoreResult.refused("restore",
                    "the restore aborted: " + failure + " (the pre-restore snapshot "
                            + pre.id + " is on disk)");
        }
    }

    private static RestoreResult apply(ServerLevel level, Snapshot snapshot, int chunksLoadedNow,
            String preSnapshotId) {
        Map<String, String> desired;
        try {
            desired = snapshot.stateMap();
        } catch (SnapshotRefusal refusal) {
            return RestoreResult.refused(refusal.code(), refusal.getMessage());
        }
        Map<String, BlockState> decoded = new LinkedHashMap<>();
        Map<String, BlockState> wanted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : desired.entrySet()) {
            BlockState state = decoded.get(entry.getValue());
            if (state == null) {
                state = decodeState(entry.getValue());
                decoded.put(entry.getValue(), state);
            }
            wanted.put(entry.getKey(), state);
        }
        BlockState air = Blocks.AIR.defaultBlockState();
        SnapshotRegion region = snapshot.regionSpec();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        int changed = 0;
        int unchanged = 0;
        int failed = 0;
        List<String> samples = new ArrayList<>();
        for (int y = region.minY(); y <= region.maxY(); y++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                for (int x = region.minX(); x <= region.maxX(); x++) {
                    cursor.set(x, y, z);
                    String key = Snapshot.blockKey(x, y, z);
                    BlockState target = wanted.getOrDefault(key, air);
                    BlockState current = level.getBlockState(cursor);
                    if (current == target) {
                        unchanged++;
                        continue;
                    }
                    // Same state but different block entity NBT, or a block entity
                    // that must disappear: clear the position first so the game
                    // creates a fresh block entity for the target state.
                    if (snapshot.blockEntities.containsKey(key) || current.hasBlockEntity()) {
                        level.setBlock(cursor, air, Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
                    }
                    boolean ok = level.setBlock(cursor, target, Block.UPDATE_ALL);
                    if (!ok && level.getBlockState(cursor) != target) {
                        failed++;
                        if (samples.size() < 20) {
                            samples.add("block " + key + " " + encodeState(current) + " -> "
                                    + encodeState(target) + " (setBlock returned false)");
                        }
                    } else {
                        changed++;
                    }
                }
            }
        }

        // Block entity NBT, through the game's own loader.
        int blockEntitiesChanged = 0;
        int blockEntitiesFailed = 0;
        BlockPos.MutableBlockPos entityCursor = new BlockPos.MutableBlockPos();
        for (Map.Entry<String, String> entry : snapshot.blockEntities.entrySet()) {
            String[] parts = entry.getKey().split(",");
            entityCursor.set(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]));
            BlockEntity blockEntity = level.getBlockEntity(entityCursor);
            if (blockEntity == null) {
                blockEntitiesFailed++;
                if (samples.size() < 20) {
                    samples.add("blockEntity " + entry.getKey() + " missing after the block write");
                }
                continue;
            }
            try {
                CompoundTag tag = parseNbt(entry.getValue());
                blockEntity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING,
                        level.registryAccess(), tag));
                blockEntity.setChanged();
                level.getChunkAt(entityCursor).markUnsaved();
                CompoundTag readBack = blockEntity.saveWithFullMetadata(level.registryAccess());
                if (canonicalNbt(readBack).equals(entry.getValue())) {
                    blockEntitiesChanged++;
                } else {
                    blockEntitiesFailed++;
                    if (samples.size() < 20) {
                        samples.add("blockEntity " + entry.getKey()
                                + " did not read back byte-identical after load");
                    }
                }
            } catch (Throwable failure) {
                blockEntitiesFailed++;
                if (samples.size() < 20) {
                    samples.add("blockEntity " + entry.getKey() + " load failed: " + failure);
                }
            }
        }
        int blockEntitiesUnchanged = snapshot.blockEntities.size()
                - blockEntitiesChanged - blockEntitiesFailed;

        // Entities: remove everything in the region that the snapshot does not
        // describe, then recreate each snapshot entity that is missing or different.
        Map<String, Snapshot.EntityRecord> expected = new LinkedHashMap<>();
        for (Snapshot.EntityRecord record : snapshot.entities) {
            expected.put(record.uuid, record);
        }
        int entitiesRemoved = 0;
        int entitiesChanged = 0;
        int entitiesAdded = 0;
        int entitiesUnchanged = 0;
        int entitiesFailed = 0;
        // Snapshot the entity list first: discard() mutates the entity manager and
        // iterating it while removing can throw.
        List<Entity> presentInRegion = new ArrayList<>();
        for (Entity present : level.getAllEntities()) {
            if (present instanceof Player) {
                continue;
            }
            BlockPos position = present.blockPosition();
            if (region.contains(position.getX(), position.getY(), position.getZ())) {
                presentInRegion.add(present);
            }
        }
        for (Entity present : presentInRegion) {
            if (!expected.containsKey(present.getUUID().toString())) {
                present.discard();
                entitiesRemoved++;
            }
        }
        for (Snapshot.EntityRecord record : expected.values()) {
            Entity existing = level.getEntity(java.util.UUID.fromString(record.uuid));
            boolean matches = false;
            if (existing != null) {
                TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                        level.registryAccess());
                existing.save(output);
                matches = canonicalNbt(output.buildResult()).equals(record.nbt)
                        && region.contains(existing.blockPosition().getX(),
                                existing.blockPosition().getY(), existing.blockPosition().getZ());
            }
            if (matches) {
                entitiesUnchanged++;
                continue;
            }
            if (existing != null) {
                existing.discard();
            }
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.parse(record.type));
            if (type == null) {
                entitiesFailed++;
                if (samples.size() < 20) {
                    samples.add("entity " + record.uuid + " unknown type " + record.type);
                }
                continue;
            }
            try {
                CompoundTag tag = parseNbt(record.nbt);
                @SuppressWarnings({"unchecked", "rawtypes"})
                EntityType<Entity> raw = (EntityType<Entity>) (EntityType) type;
                Optional<Entity> created = EntityType.create(raw,
                        TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag),
                        level, EntitySpawnReason.LOAD);
                if (created.isEmpty()) {
                    entitiesFailed++;
                    if (samples.size() < 20) {
                        samples.add("entity " + record.uuid + " could not be created from NBT");
                    }
                    continue;
                }
                Entity entity = created.get();
                if (!entity.getUUID().toString().equals(record.uuid)) {
                    entity.setUUID(java.util.UUID.fromString(record.uuid));
                }
                if (!level.addFreshEntity(entity)) {
                    entitiesFailed++;
                    if (samples.size() < 20) {
                        samples.add("entity " + record.uuid + " was refused by addFreshEntity");
                    }
                    continue;
                }
                if (existing == null) {
                    entitiesAdded++;
                } else {
                    entitiesChanged++;
                }
            } catch (Throwable failure) {
                entitiesFailed++;
                if (samples.size() < 20) {
                    samples.add("entity " + record.uuid + " restore failed: " + failure);
                }
            }
        }

        // Read the region back and count the positions/NBT that still differ.
        int verifiedFailed = verify(level, snapshot, wanted, air);
        failed += verifiedFailed;

        System.out.println("[ToolkitSnapshot] RESTORE " + snapshot.id + " blocksChanged=" + changed
                + " blocksUnchanged=" + unchanged + " blocksFailed=" + failed
                + " blockEntitiesChanged=" + blockEntitiesChanged
                + " blockEntitiesFailed=" + blockEntitiesFailed
                + " entitiesAdded=" + entitiesAdded + " entitiesChanged=" + entitiesChanged
                + " entitiesRemoved=" + entitiesRemoved + " entitiesFailed=" + entitiesFailed);
        return new RestoreResult(null, null, preSnapshotId, (int) region.volume(), changed,
                unchanged, failed, snapshot.blockEntities.size(), blockEntitiesChanged,
                blockEntitiesUnchanged, blockEntitiesFailed, expected.size(), entitiesChanged,
                entitiesAdded, entitiesRemoved, entitiesUnchanged, entitiesFailed, chunksLoadedNow,
                List.copyOf(samples));
    }

    /** Full read-back over the region: the failure count the restore reports. */
    private static int verify(ServerLevel level, Snapshot snapshot, Map<String, BlockState> wanted,
            BlockState air) {
        SnapshotRegion region = snapshot.regionSpec();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int mismatches = 0;
        for (int y = region.minY(); y <= region.maxY(); y++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                for (int x = region.minX(); x <= region.maxX(); x++) {
                    cursor.set(x, y, z);
                    BlockState target = wanted.getOrDefault(Snapshot.blockKey(x, y, z), air);
                    if (level.getBlockState(cursor) != target) {
                        mismatches++;
                    }
                }
            }
        }
        return mismatches;
    }

    /** Forces the game's own save; used by the proof and by the tab's Save hint. */
    public static boolean forceSave(Minecraft mc) {
        return Persistence.forceSave(mc);
    }
}
