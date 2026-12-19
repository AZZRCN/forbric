package dev.toolkit.core.snapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Offline proof of the snapshot format and its rails. No Minecraft class and no
 * game process: {@code gradlew selfTest} (called from the main self-test) or
 * {@code gradlew snapshotSelfTest}.
 *
 * <p>Covers exactly the parts that do not need a level: format round-trip,
 * version/format refusal, the region cap, palette/entity validation and the diff
 * arithmetic (changed / unchanged / added / removed).
 */
public final class SnapshotSelfTest {

    private static int checks;
    private static int failures;

    private SnapshotSelfTest() {}

    public static void main(String[] args) {
        int[] result = run();
        if (result[1] != 0) {
            throw new AssertionError(result[1] + " snapshot self-test check(s) failed");
        }
    }

    /** Runs the checks and returns {@code {checks, failures}}. */
    public static int[] run() {
        checks = 0;
        failures = 0;
        Path temp = null;
        try {
            temp = Files.createTempDirectory("toolkit-snapshot-selftest");
            testRegionRails();
            testRoundTrip(temp);
            testVersionRefusal(temp);
            testFormatRefusal(temp);
            testPaletteRefusal(temp);
            testEntityValidation(temp);
            testDiff(temp);
            testDeterminism(temp);
        } catch (Throwable boom) {
            failures++;
            System.out.println("[SnapshotSelfTest] FAIL unexpected " + boom);
            boom.printStackTrace();
        } finally {
            if (temp != null) {
                deleteTree(temp);
            }
        }
        System.out.println("[SnapshotSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        return new int[] {checks, failures};
    }

    // ------------------------------------------------------------------ rails

    private static void testRegionRails() {
        SnapshotRegion ok = SnapshotRegion.around(0, 64, 0, 1, 32, -64, 319);
        check("around(radius1) is 3x3 chunks", ok.chunkSpanX() == 3 && ok.chunkSpanZ() == 3);
        check("around x is chunk aligned", ok.minX() % 16 == 0 && ok.maxX() % 16 == 15);
        // Negative coordinates are the common real case (chunk -1); a remainder
        // check with Java's % refused -17..-32-shaped regions. floorMod is required.
        SnapshotRegion negative = new SnapshotRegion(-32, 0, -32, -17, 1, -17);
        negative.validate();
        check("negative chunk-aligned region is accepted",
                negative.chunkSpanX() == 1 && negative.chunkSpanZ() == 1);
        check("around is 64 blocks tall", ok.sizeY() == 64);
        check("around volume <= cap", ok.volume() <= SnapshotRegion.MAX_VOLUME);

        expectRefusal("region-cap", () -> SnapshotRegion.around(0, 64, 0, 2, 32, -64, 319));
        expectRefusal("region-cap", () -> new SnapshotRegion(0, 0, 0, 79, 10, 79).validate());
        expectRefusal("region-cap",
                () -> new SnapshotRegion(0, 0, 0, 47, 400, 47).validate());
        expectRefusal("region-align", () -> new SnapshotRegion(1, 0, 0, 16, 10, 15).validate());
        expectRefusal("region-bounds", () -> new SnapshotRegion(0, 10, 0, 15, 9, 15).validate());
        // A 3x3 chunk region taller than 64 must be refused by volume, not accepted.
        expectRefusal("region-cap", () -> new SnapshotRegion(0, 0, 0, 47, 200, 47).validate());

        SnapshotRegion low = SnapshotRegion.around(0, -63, 0, 1, 32, -64, 319);
        check("around clamps to world bottom", low.minY() == -64 && low.sizeY() == 64);
        SnapshotRegion high = SnapshotRegion.around(0, 318, 0, 1, 32, -64, 319);
        check("around clamps to world top", high.maxY() == 319 && high.sizeY() == 64);
    }

    // -------------------------------------------------------------- round trip

    private static void testRoundTrip(Path dir) throws IOException {
        Snapshot snapshot = sampleSnapshot();
        Path file = dir.resolve("roundtrip.json");
        snapshot.write(file);
        long bytes = Files.size(file);
        Snapshot loaded = Snapshot.read(file);

        check("round trip id", snapshot.id.equals(loaded.id));
        check("round trip kind", snapshot.kind.equals(loaded.kind));
        check("round trip dimension", snapshot.dimension.equals(loaded.dimension));
        check("round trip region", snapshot.region().equals(loaded.region()));
        check("round trip chunk fields",
                snapshot.minChunkX == loaded.minChunkX && snapshot.maxChunkZ == loaded.maxChunkZ);
        check("round trip block count", loaded.blockCount == 3);
        check("round trip palette count", loaded.palette.size() == 2);
        check("round trip block entities", loaded.blockEntities.size() == 1);
        check("round trip entity count", loaded.entityCount == 1);
        check("round trip state map", loaded.stateMap().equals(snapshot.stateMap()));
        check("round trip canonical nbt preserved",
                loaded.blockEntities.get("0,0,1").equals(snapshot.blockEntities.get("0,0,1")));
        check("round trip entity nbt preserved",
                loaded.entities.get(0).nbt.equals(snapshot.entities.get(0).nbt));
        check("round trip format tag", Snapshot.FORMAT.equals(loaded.format));
        check("round trip version", loaded.version == Snapshot.VERSION);
        check("round trip blocks sorted by y,z,x",
                loaded.blocks.get(0).equals("0,0,0,0"));
        System.out.println("[SnapshotSelfTest] round-trip bytes=" + bytes
                + " blocks=" + loaded.blockCount + " palette=" + loaded.palette.size()
                + " entities=" + loaded.entityCount);
        check("round trip file is self-describing (format text present)",
                Files.readString(file, StandardCharsets.UTF_8).contains("\"format\":\"toolkit-snapshot\""));
    }

    private static void testVersionRefusal(Path dir) throws IOException {
        Snapshot snapshot = sampleSnapshot();
        snapshot.version = 2;
        Path file = dir.resolve("version-2.json");
        snapshot.write(file);
        SnapshotRefusal refusal = expectRefusal("version", () -> Snapshot.read(file));
        if (refusal != null) {
            check("version refusal names expected and got",
                    refusal.getMessage().contains("2") && refusal.getMessage().contains("1"));
        }
        snapshot.version = 0;
        Path zero = dir.resolve("version-0.json");
        snapshot.write(zero);
        expectRefusal("version", () -> Snapshot.read(zero));
    }

    private static void testFormatRefusal(Path dir) throws IOException {
        Snapshot snapshot = sampleSnapshot();
        snapshot.format = "someone-elses-format";
        Path file = dir.resolve("foreign.json");
        snapshot.write(file);
        expectRefusal("format", () -> Snapshot.read(file));
    }

    private static void testPaletteRefusal(Path dir) throws IOException {
        // A hand-edited file is simulated by injecting an entry into the JSON text:
        // the in-memory builder refuses to sort a malformed entry at write time.
        Snapshot snapshot = sampleSnapshot();
        Path file = dir.resolve("bad-palette.json");
        snapshot.write(file);
        injectBlockEntry(file, "5,0,0,99");
        expectRefusal("palette", () -> Snapshot.read(file));

        Snapshot malformed = sampleSnapshot();
        Path bad = dir.resolve("bad-entry.json");
        malformed.write(bad);
        injectBlockEntry(bad, "not-a-block");
        expectRefusal("block-entry", () -> Snapshot.read(bad));
    }

    private static void injectBlockEntry(Path file, String entry) throws IOException {
        String json = Files.readString(file, StandardCharsets.UTF_8);
        String marker = "\"blocks\":[";
        int index = json.indexOf(marker);
        if (index < 0) {
            throw new IOException("no blocks array in " + file);
        }
        json = json.substring(0, index + marker.length()) + "\"" + entry + "\","
                + json.substring(index + marker.length());
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    private static void testEntityValidation(Path dir) throws IOException {
        Snapshot snapshot = sampleSnapshot();
        snapshot.entities.get(0).uuid = "not-a-uuid";
        Path file = dir.resolve("bad-uuid.json");
        snapshot.write(file);
        expectRefusal("entity", () -> Snapshot.read(file));

        Snapshot noType = sampleSnapshot();
        noType.entities.get(0).type = "";
        Path noTypeFile = dir.resolve("no-type.json");
        noType.write(noTypeFile);
        expectRefusal("entity", () -> Snapshot.read(noTypeFile));
    }

    // ------------------------------------------------------------------- diff

    private static void testDiff(Path dir) {
        Snapshot base = sampleSnapshot();
        Snapshot current = sampleSnapshot();

        // Damage: remove one block, change another, change the block entity NBT,
        // remove the entity and add a different one.
        current.blocks.removeIf(entry -> entry.equals("0,0,0,0"));
        current.blocks.removeIf(entry -> entry.equals("1,0,0,0"));
        current.blocks.add("1,0,0,1");
        current.blockEntities.put("0,0,1", "{Items:[],id:\"minecraft:chest\"}");
        current.entities.clear();
        current.entities.add(new Snapshot.EntityRecord("minecraft:pig",
                "00000000-0000-0000-0000-000000000002", "{id:\"minecraft:pig\"}", 1.0, 0.0, 1.0));

        SnapshotDiff.Result result = SnapshotDiff.compare(base, current);
        System.out.println("[SnapshotSelfTest] diff " + result.summary());
        check("diff blocks compared = region volume",
                result.blocksCompared() == base.region().volume());
        check("diff blocks changed = 2", result.blocksChanged() == 2);
        check("diff blocks unchanged = volume - 2",
                result.blocksUnchanged() == base.region().volume() - 2);
        check("diff block entities changed = 1", result.blockEntitiesChanged() == 1);
        check("diff entities removed = 1", result.entitiesRemoved() == 1);
        check("diff entities added = 1", result.entitiesAdded() == 1);
        check("diff not equal", !result.equal());

        // Same UUID, different NBT is "changed", not added+removed.
        Snapshot changedEntity = sampleSnapshot();
        changedEntity.entities.get(0).nbt = "{id:\"minecraft:armor_stand\",Marker:1b}";
        SnapshotDiff.Result entityChanged = SnapshotDiff.compare(base, changedEntity);
        check("diff same uuid + different nbt = changed",
                entityChanged.entitiesChanged() == 1 && entityChanged.entitiesAdded() == 0
                        && entityChanged.entitiesRemoved() == 0);

        // Identical snapshot against itself is equal, with zero changed.
        SnapshotDiff.Result identical = SnapshotDiff.compare(base, sampleSnapshot());
        check("diff identical is equal", identical.equal());
        check("diff identical changed = 0", identical.blocksChanged() == 0
                && identical.blockEntitiesChanged() == 0 && identical.entitiesChanged() == 0);

        // Region mismatch is refused, not silently compared.
        Snapshot otherRegion = sampleSnapshot();
        otherRegion.setRegion(new SnapshotRegion(16, 0, 0, 31, 1, 15));
        otherRegion.blocks.clear();
        otherRegion.blockEntities.clear();
        otherRegion.entities.clear();
        expectRefusal("region-mismatch", () -> SnapshotDiff.compare(base, otherRegion));
    }

    private static void testDeterminism(Path dir) throws IOException {
        Path first = dir.resolve("det-1.json");
        Path second = dir.resolve("det-2.json");
        sampleSnapshot().write(first);
        Snapshot reread = Snapshot.read(first);
        reread.write(second);
        check("write is deterministic across a read/write cycle",
                Files.readString(first, StandardCharsets.UTF_8)
                        .equals(Files.readString(second, StandardCharsets.UTF_8)));
        check("read is deterministic across a read/write cycle",
                Files.size(first) == Files.size(second));
    }

    // --------------------------------------------------------------- fixtures

    /** A 1-chunk region (y 0..1) with a small but uneven sample. */
    private static Snapshot sampleSnapshot() {
        Snapshot snapshot = Snapshot.forRegion(new SnapshotRegion(0, 0, 0, 15, 1, 15),
                "minecraft:overworld", "sample", "manual", "self-test fixture");
        snapshot.intern("minecraft:stone");
        snapshot.intern(
                "minecraft:chest[facing=north,type=single,waterlogged=false]");
        snapshot.addBlock(0, 0, 0, 0);
        snapshot.addBlock(0, 0, 1, 1);
        snapshot.addBlock(1, 0, 0, 0);
        snapshot.putBlockEntity("0,0,1",
                "{Items:[{Slot:0b,count:42,id:\"minecraft:diamond\"}],id:\"minecraft:chest\",x:0,y:0,z:1}");
        snapshot.entities.add(new Snapshot.EntityRecord("minecraft:armor_stand",
                "00000000-0000-0000-0000-000000000001",
                "{id:\"minecraft:armor_stand\",Tags:[\"toolkit-proof\"],Pos:[0.5d,0.0d,1.5d]}",
                0.5, 0.0, 1.5));
        return snapshot;
    }

    // ---------------------------------------------------------------- helpers

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static SnapshotRefusal expectRefusal(String code, ThrowingRunnable action) {
        try {
            action.run();
            check("expected refusal '" + code + "' but nothing was refused", false);
            return null;
        } catch (SnapshotRefusal refusal) {
            check("refused '" + code + "' (" + refusal.getMessage() + ")", refusal.code().equals(code));
            return refusal;
        } catch (Exception other) {
            check("expected refusal '" + code + "', got " + other, false);
            return null;
        }
    }

    private static void check(String label, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[SnapshotSelfTest] FAIL " + label);
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // temp dir; leak is harmless
                }
            });
        } catch (IOException ignored) {
            // temp dir; leak is harmless
        }
    }

    public static List<String> runForReport() {
        int[] result = run();
        return List.of("checks=" + result[0], "failures=" + result[1]);
    }
}
