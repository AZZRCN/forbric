package dev.toolkit.core.snapshot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * A bounded region snapshot: block palette + sparse non-air blocks + block
 * entity NBT + entity NBT, stored as one self-describing JSON document.
 *
 * <h2>Format (version 1)</h2>
 *
 * <pre>{@code
 * {
 *   "format": "toolkit-snapshot",   // identity; a different string is refused
 *   "version": 1,                    // exact match required, no migration yet
 *   "id": "20261205-194500-manual",
 *   "created": "2026-12-05T19:45:00Z",
 *   "kind": "manual" | "pre-restore",
 *   "dimension": "minecraft:overworld",
 *   "note": "free text",
 *   "minX": .., "minY": .., "minZ": .., "maxX": .., "maxY": .., "maxZ": ..,
 *   "minChunkX": .., "minChunkZ": .., "maxChunkX": .., "maxChunkZ": ..,
 *   "blockCount": 1234,             // stored (non-air) blocks, recomputed on read
 *   "entityCount": 2,               // recomputed on read
 *   "palette": ["minecraft:stone", "minecraft:chest[facing=north,type=single,waterlogged=false]"],
 *   "blocks": ["0,64,0,0", ...],    // x,y,z,palette-index; air is implicit
 *   "blockEntities": {"0,64,0": "{...canonical SNBT...}"},
 *   "entities": [{"type":"minecraft:armor_stand","uuid":"...","nbt":"{...}","x":..,"y":..,"z":..}]
 * }
 * }</pre>
 *
 * <p>Block states are encoded by the game side as {@code id[property=value,...]}
 * with properties sorted, so a snapshot file is stable and a diff is a string
 * comparison. The core module deliberately does not know Minecraft: the palette
 * entries are opaque strings here, and only {@code SnapshotService} gives them
 * meaning.
 *
 * <p>Air is implicit: only non-air blocks are stored, and a restore walks the
 * full region so a block that was added after the snapshot becomes air again.
 * That is what makes the snapshot exact without storing ~900k air entries.
 */
public final class Snapshot {

    public static final String FORMAT = "toolkit-snapshot";
    public static final int VERSION = 1;

    public String format = FORMAT;
    public int version = VERSION;
    public String id = "";
    public String created = Instant.now().toString();
    public String kind = "manual";
    public String dimension = "";
    public String note = "";

    public int minX;
    public int minY;
    public int minZ;
    public int maxX;
    public int maxY;
    public int maxZ;

    public int minChunkX;
    public int minChunkZ;
    public int maxChunkX;
    public int maxChunkZ;

    public int blockCount;
    public int entityCount;

    public List<String> palette = new ArrayList<>();
    public List<String> blocks = new ArrayList<>();
    public Map<String, String> blockEntities = new LinkedHashMap<>();
    public List<EntityRecord> entities = new ArrayList<>();

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** One entity's restorable identity + NBT. */
    public static final class EntityRecord {
        public String type = "";
        public String uuid = "";
        public String nbt = "";
        public double x;
        public double y;
        public double z;

        public EntityRecord() {}

        public EntityRecord(String type, String uuid, String nbt, double x, double y, double z) {
            this.type = type;
            this.uuid = uuid;
            this.nbt = nbt;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public String describe() {
            return this.type + " " + this.uuid + " @ "
                    + String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f", this.x, this.y, this.z);
        }
    }

    public Snapshot() {}

    public static Snapshot forRegion(SnapshotRegion region, String dimension, String id, String kind,
            String note) {
        Snapshot snapshot = new Snapshot();
        snapshot.setRegion(region);
        snapshot.dimension = dimension == null ? "" : dimension;
        snapshot.id = id == null ? "" : id;
        snapshot.kind = kind == null ? "manual" : kind;
        snapshot.note = note == null ? "" : note;
        return snapshot;
    }

    public SnapshotRegion region() {
        return new SnapshotRegion(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ);
    }

    public void setRegion(SnapshotRegion region) {
        this.minX = region.minX();
        this.minY = region.minY();
        this.minZ = region.minZ();
        this.maxX = region.maxX();
        this.maxY = region.maxY();
        this.maxZ = region.maxZ();
        this.minChunkX = region.minChunkX();
        this.minChunkZ = region.minChunkZ();
        this.maxChunkX = region.maxChunkX();
        this.maxChunkZ = region.maxChunkZ();
    }

    // ------------------------------------------------------------- block model

    public static String blockKey(int x, int y, int z) {
        return x + "," + y + "," + z;
    }

    /** Adds a non-air block; the palette is interned by the caller through {@link #intern}. */
    public void addBlock(int x, int y, int z, int paletteIndex) {
        this.blocks.add(x + "," + y + "," + z + "," + paletteIndex);
    }

    public int intern(String encodedState) {
        int existing = this.palette.indexOf(encodedState);
        if (existing >= 0) {
            return existing;
        }
        this.palette.add(encodedState);
        return this.palette.size() - 1;
    }

    public void putBlockEntity(String key, String canonicalNbt) {
        this.blockEntities.put(key, canonicalNbt);
    }

    /** Sparse state map: {@code "x,y,z" -> encoded state}. Air is absent. */
    public Map<String, String> stateMap() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String entry : this.blocks) {
            String[] parts = entry.split(",");
            if (parts.length != 4) {
                throw new SnapshotRefusal("block-entry", "malformed block entry '" + entry + "'");
            }
            int index;
            try {
                index = Integer.parseInt(parts[3]);
            } catch (NumberFormatException bad) {
                throw new SnapshotRefusal("block-entry", "non-numeric palette index in '" + entry + "'");
            }
            if (index < 0 || index >= this.palette.size()) {
                throw new SnapshotRefusal("palette",
                        "palette index " + index + " in '" + entry + "' is outside 0.."
                                + (this.palette.size() - 1));
            }
            out.put(parts[0] + "," + parts[1] + "," + parts[2], this.palette.get(index));
        }
        return out;
    }

    /** Full region map including implicit air ({@code "minecraft:air"} marker). */
    public Map<String, String> fullStateMap() {
        Map<String, String> sparse = stateMap();
        Map<String, String> out = new LinkedHashMap<>();
        SnapshotRegion region = region();
        for (int y = region.minY(); y <= region.maxY(); y++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                for (int x = region.minX(); x <= region.maxX(); x++) {
                    String key = blockKey(x, y, z);
                    out.put(key, sparse.getOrDefault(key, "minecraft:air"));
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------------- validation

    /**
     * Recomputes counts and sorts for determinism. Does not validate palette
     * indices or entity fields: {@link #validate()} does that on read, so a
     * deliberately malformed fixture can be written by the self-test.
     */
    public void normalise() {
        if (this.format == null) {
            this.format = "";
        }
        if (this.palette == null) {
            this.palette = new ArrayList<>();
        }
        if (this.blocks == null) {
            this.blocks = new ArrayList<>();
        }
        if (this.blockEntities == null) {
            this.blockEntities = new LinkedHashMap<>();
        }
        if (this.entities == null) {
            this.entities = new ArrayList<>();
        }
        if (this.dimension == null) {
            this.dimension = "";
        }
        if (this.id == null || this.id.isBlank()) {
            this.id = "snapshot-" + Instant.now().toEpochMilli();
        }
        regionSpec();
        // Sorted by y, then z, then x: stable output and cache-friendly restore order.
        List<int[]> decorated = new ArrayList<>(this.blocks.size());
        for (int i = 0; i < this.blocks.size(); i++) {
            decorated.add(new int[] {sortKey(this.blocks.get(i))[0], sortKey(this.blocks.get(i))[1],
                    sortKey(this.blocks.get(i))[2], i});
        }
        decorated.sort(Comparator.<int[]>comparingInt(key -> key[0])
                .thenComparingInt(key -> key[1]).thenComparingInt(key -> key[2]));
        List<String> sorted = new ArrayList<>(this.blocks.size());
        for (int[] key : decorated) {
            sorted.add(this.blocks.get(key[3]));
        }
        this.blocks = sorted;
        this.blockEntities = new TreeMap<>(this.blockEntities);
        this.blockCount = this.blocks.size();
        this.entityCount = this.entities.size();
        this.entities.sort(Comparator.comparing(record -> record.uuid == null ? "" : record.uuid));
    }

    /** Validates every block entry, palette index, block entity key and entity record. */
    public void validate() {
        stateMap();
        for (String key : this.blockEntities.keySet()) {
            parseKey(key);
        }
        for (EntityRecord entity : this.entities) {
            if (entity.uuid == null || entity.uuid.isBlank()) {
                throw new SnapshotRefusal("entity", "entity record without a UUID");
            }
            try {
                UUID.fromString(entity.uuid);
            } catch (RuntimeException bad) {
                throw new SnapshotRefusal("entity", "entity UUID '" + entity.uuid + "' is not a UUID");
            }
            if (entity.type == null || entity.type.isBlank()) {
                throw new SnapshotRefusal("entity", "entity " + entity.uuid + " has no type id");
            }
            if (entity.nbt == null || entity.nbt.isBlank()) {
                throw new SnapshotRefusal("entity", "entity " + entity.uuid + " has no NBT");
            }
        }
    }

    /** Region plus the chunk fields, both written by {@link #setRegion}. */
    public SnapshotRegion regionSpec() {
        SnapshotRegion region = region();
        region.validate();
        if (this.minChunkX != region.minChunkX() || this.minChunkZ != region.minChunkZ()
                || this.maxChunkX != region.maxChunkX() || this.maxChunkZ != region.maxChunkZ()) {
            this.minChunkX = region.minChunkX();
            this.minChunkZ = region.minChunkZ();
            this.maxChunkX = region.maxChunkX();
            this.maxChunkZ = region.maxChunkZ();
        }
        return region;
    }

    private static int[] sortKey(String entry) {
        String[] parts = entry.split(",");
        if (parts.length != 4) {
            throw new SnapshotRefusal("block-entry", "malformed block entry '" + entry + "'");
        }
        try {
            return new int[] {Integer.parseInt(parts[1]), Integer.parseInt(parts[2]),
                    Integer.parseInt(parts[0])};
        } catch (NumberFormatException bad) {
            throw new SnapshotRefusal("block-entry", "non-numeric coordinate in '" + entry + "'");
        }
    }

    private static void parseKey(String key) {
        String[] parts = key.split(",");
        if (parts.length != 3) {
            throw new SnapshotRefusal("block-entity", "malformed block entity key '" + key + "'");
        }
        for (String part : parts) {
            try {
                Integer.parseInt(part);
            } catch (NumberFormatException bad) {
                throw new SnapshotRefusal("block-entity", "non-numeric block entity key '" + key + "'");
            }
        }
    }

    // ------------------------------------------------------------------- file

    public String toJson() {
        normalise();
        return GSON.toJson(this);
    }

    public void write(Path path) throws IOException {
        normalise();
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temporary = parent == null ? path : parent.resolve(path.getFileName() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
            GSON.toJson(this, writer);
        }
        try {
            Files.move(temporary, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveFailed) {
            Files.deleteIfExists(temporary);
            throw moveFailed;
        }
    }

    /**
     * Reads and validates a snapshot. The format tag and the exact format
     * version are checked <b>before</b> any other field is trusted; a mismatch is
     * a refusal, not a best-effort load.
     */
    public static Snapshot read(Path path) throws IOException {
        Snapshot snapshot;
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            snapshot = GSON.fromJson(reader, Snapshot.class);
        } catch (JsonParseException invalid) {
            throw new SnapshotRefusal("json", "invalid snapshot JSON in " + path + ": "
                    + invalid.getMessage());
        }
        if (snapshot == null) {
            throw new SnapshotRefusal("json", "empty snapshot file: " + path);
        }
        if (!FORMAT.equals(snapshot.format)) {
            throw new SnapshotRefusal("format", "not a toolkit snapshot: format='" + snapshot.format
                    + "', expected '" + FORMAT + "'");
        }
        if (snapshot.version != VERSION) {
            throw new SnapshotRefusal("version", "snapshot format version " + snapshot.version
                    + " is not supported by this build (expected " + VERSION + ")");
        }
        snapshot.normalise();
        snapshot.validate();
        return snapshot;
    }

    // ---------------------------------------------------------------- helpers

    /** Palette entries that are referenced by at least one block. */
    public List<String> usedPalette() {
        TreeSet<Integer> used = new TreeSet<>();
        for (String entry : this.blocks) {
            String[] parts = entry.split(",");
            used.add(Integer.parseInt(parts[3]));
        }
        List<String> out = new ArrayList<>();
        for (int index : used) {
            out.add(index + "=" + this.palette.get(index));
        }
        return out;
    }

    /** One-line description for the tab row and the log. */
    public String describe() {
        return this.kind + " " + this.id + " " + this.dimension + " " + region().describe()
                + " blocks=" + this.blockCount + " blockEntities=" + this.blockEntities.size()
                + " entities=" + this.entityCount;
    }
}
