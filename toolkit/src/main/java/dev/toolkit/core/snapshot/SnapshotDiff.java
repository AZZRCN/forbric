package dev.toolkit.core.snapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Per-block / per-entity difference between a snapshot and the live region.
 *
 * <p>Both sides are {@link Snapshot}s: a "current state" capture is just a
 * snapshot with {@code kind=verify}. That keeps one comparison path for the Diff
 * button, for the pre-restore preview and for the post-restore proof, so the
 * number shown in the UI and the number in the evidence cannot drift apart.
 *
 * <p>Blocks are compared over the whole region volume (air included); block
 * entity and entity NBT are compared as canonical SNBT strings, so a container
 * whose block state is unchanged but whose contents changed shows up as a
 * block-entity change, not as "equal".
 */
public final class SnapshotDiff {

    public record Result(int blocksCompared, int blocksChanged, int blocksUnchanged,
            int blockEntitiesCompared, int blockEntitiesChanged, int blockEntitiesUnchanged,
            int entitiesCompared, int entitiesChanged, int entitiesUnchanged, int entitiesAdded,
            int entitiesRemoved, List<String> samples) {

        public boolean equal() {
            return this.blocksChanged == 0 && this.blockEntitiesChanged == 0
                    && this.entitiesChanged == 0 && this.entitiesAdded == 0
                    && this.entitiesRemoved == 0;
        }

        public String summary() {
            return "blocks " + this.blocksChanged + " changed / " + this.blocksUnchanged
                    + " unchanged of " + this.blocksCompared
                    + "; blockEntities " + this.blockEntitiesChanged + " changed / "
                    + this.blockEntitiesUnchanged + " unchanged of " + this.blockEntitiesCompared
                    + "; entities " + this.entitiesChanged + " changed, " + this.entitiesAdded
                    + " added, " + this.entitiesRemoved + " removed / "
                    + this.entitiesUnchanged + " unchanged of " + this.entitiesCompared;
        }
    }

    private SnapshotDiff() {}

    public static Result compare(Snapshot expected, Snapshot actual) {
        SnapshotRegion expectedRegion = expected.regionSpec();
        SnapshotRegion actualRegion = actual.regionSpec();
        if (!expectedRegion.equals(actualRegion)) {
            throw new SnapshotRefusal("region-mismatch",
                    "cannot diff " + expectedRegion.describe() + " against "
                            + actualRegion.describe());
        }
        Map<String, String> expectedStates = expected.stateMap();
        Map<String, String> actualStates = actual.stateMap();
        List<String> samples = new ArrayList<>();
        int blocksChanged = 0;

        TreeSet<String> keys = new TreeSet<>();
        keys.addAll(expectedStates.keySet());
        keys.addAll(actualStates.keySet());
        for (String key : keys) {
            String before = expectedStates.get(key);
            String after = actualStates.get(key);
            boolean same = before == null ? after == null : before.equals(after);
            if (!same) {
                blocksChanged++;
                if (samples.size() < 20) {
                    samples.add("block " + key + " " + render(before) + " -> " + render(after));
                }
            }
        }
        long volume = expectedRegion.volume();
        int blocksUnchanged = (int) Math.max(0, volume - blocksChanged);

        Map<String, String> expectedBlockEntities = expected.blockEntities;
        Map<String, String> actualBlockEntities = actual.blockEntities;
        TreeSet<String> blockEntityKeys = new TreeSet<>();
        blockEntityKeys.addAll(expectedBlockEntities.keySet());
        blockEntityKeys.addAll(actualBlockEntities.keySet());
        int blockEntitiesChanged = 0;
        for (String key : blockEntityKeys) {
            String before = expectedBlockEntities.get(key);
            String after = actualBlockEntities.get(key);
            boolean same = before == null ? after == null : before.equals(after);
            if (!same) {
                blockEntitiesChanged++;
                if (samples.size() < 20) {
                    samples.add("blockEntity " + key + " "
                            + (before == null ? "(absent)" : "(nbt differs)")
                            + " -> " + (after == null ? "(absent)" : "(nbt differs)"));
                }
            }
        }
        int blockEntitiesUnchanged = blockEntityKeys.size() - blockEntitiesChanged;

        Map<String, Snapshot.EntityRecord> expectedEntities = entityMap(expected);
        Map<String, Snapshot.EntityRecord> actualEntities = entityMap(actual);
        int entitiesChanged = 0;
        int entitiesUnchanged = 0;
        int entitiesRemoved = 0;
        int entitiesAdded = 0;
        for (Map.Entry<String, Snapshot.EntityRecord> entry : expectedEntities.entrySet()) {
            Snapshot.EntityRecord now = actualEntities.get(entry.getKey());
            if (now == null) {
                entitiesRemoved++;
                if (samples.size() < 20) {
                    samples.add("entity " + entry.getValue().describe() + " removed");
                }
            } else if (!entry.getValue().nbt.equals(now.nbt)
                    || !entry.getValue().type.equals(now.type)) {
                entitiesChanged++;
                if (samples.size() < 20) {
                    samples.add("entity " + entry.getValue().describe() + " nbt changed");
                }
            } else {
                entitiesUnchanged++;
            }
        }
        for (String uuid : actualEntities.keySet()) {
            if (!expectedEntities.containsKey(uuid)) {
                entitiesAdded++;
                if (samples.size() < 20) {
                    samples.add("entity " + actualEntities.get(uuid).describe() + " added");
                }
            }
        }
        return new Result((int) volume, blocksChanged, blocksUnchanged,
                blockEntityKeys.size(), blockEntitiesChanged, blockEntitiesUnchanged,
                expectedEntities.size(), entitiesChanged, entitiesUnchanged, entitiesAdded,
                entitiesRemoved, List.copyOf(samples));
    }

    private static Map<String, Snapshot.EntityRecord> entityMap(Snapshot snapshot) {
        Map<String, Snapshot.EntityRecord> out = new LinkedHashMap<>();
        for (Snapshot.EntityRecord record : snapshot.entities) {
            out.put(record.uuid, record);
        }
        return out;
    }

    private static String render(String state) {
        return state == null ? "minecraft:air" : state;
    }
}
