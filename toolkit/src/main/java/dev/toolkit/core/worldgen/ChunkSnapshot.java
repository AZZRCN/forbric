package dev.toolkit.core.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The blocks of one locally replayed chunk, in a compact palette form, plus the
 * ore positions sorted the way the proof and the overlay consume them.
 *
 * <p>Everything here is read back from the scratch {@link ProtoChunk} the real
 * generator produced. This object is the data the overlay draws and the proof
 * compares; it carries no reference to the world chunk.
 */
public final class ChunkSnapshot {

    /** One ore block position, with the registry id of the block that was replayed there. */
    public record OrePos(String blockId, int x, int y, int z) {
        public String shortName() {
            return OreRules.shortName(this.blockId);
        }
    }

    private final int chunkX;
    private final int chunkZ;
    private final int minY;
    private final int height;
    private final BlockState[] palette;
    private final short[] indices;
    private final List<OrePos> ores;
    private final Map<String, Integer> oreCounts;
    private final int blockEntityPositions;
    private final long generateNanos;
    private final String stageDescription;
    private final int scratchChunks;
    private final int featureRadius;

    private ChunkSnapshot(int chunkX, int chunkZ, int minY, int height, BlockState[] palette,
                          short[] indices, List<OrePos> ores, Map<String, Integer> oreCounts,
                          int blockEntityPositions, long generateNanos, String stageDescription,
                          int scratchChunks, int featureRadius) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minY = minY;
        this.height = height;
        this.palette = palette;
        this.indices = indices;
        this.ores = ores;
        this.oreCounts = oreCounts;
        this.blockEntityPositions = blockEntityPositions;
        this.generateNanos = generateNanos;
        this.stageDescription = stageDescription;
        this.scratchChunks = scratchChunks;
        this.featureRadius = featureRadius;
    }

    /**
     * Reads every block state out of the scratch chunk. This is the only place a
     * block is read from the replayed chunk, so the proof and the overlay are
     * looking at exactly the same data.
     */
    public static ChunkSnapshot capture(ProtoChunk chunk, long generateNanos, String stageDescription,
                                        int scratchChunks, int featureRadius) {
        int minY = chunk.getMinY();
        int height = chunk.getHeight();
        BlockState[] palette = new BlockState[256];
        int paletteSize = 0;
        short[] indices = new short[16 * 16 * height];
        Map<BlockState, Short> lookup = new java.util.HashMap<>(256);
        List<OrePos> ores = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int index = 0;
        for (int y = minY; y < minY + height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    pos.set((chunk.getPos().x() << 4) + x, y, (chunk.getPos().z() << 4) + z);
                    BlockState state = chunk.getBlockState(pos);
                    Short existing = lookup.get(state);
                    short id;
                    if (existing == null) {
                        if (paletteSize == palette.length) {
                            palette = java.util.Arrays.copyOf(palette, palette.length * 2);
                        }
                        palette[paletteSize] = state;
                        id = (short) paletteSize;
                        lookup.put(state, id);
                        paletteSize++;
                    } else {
                        id = existing;
                    }
                    indices[index++] = id;
                    if (!state.isAir()) {
                        Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                        if (blockId != null && OreRules.isOreId(blockId.toString())) {
                            int worldX = (chunk.getPos().x() << 4) + x;
                            int worldZ = (chunk.getPos().z() << 4) + z;
                            ores.add(new OrePos(blockId.toString(), worldX, y, worldZ));
                            counts.merge(blockId.toString(), 1, Integer::sum);
                        }
                    }
                }
            }
        }
        ores.sort(Comparator.comparingInt(OrePos::y).thenComparingInt(OrePos::x).thenComparingInt(OrePos::z));
        BlockState[] exactPalette = java.util.Arrays.copyOf(palette, paletteSize);
        return new ChunkSnapshot(chunk.getPos().x(), chunk.getPos().z(), minY, height, exactPalette,
                indices, List.copyOf(ores), Map.copyOf(counts), chunk.getBlockEntitiesPos().size(),
                generateNanos, stageDescription, scratchChunks, featureRadius);
    }

    /** The block state at a world position, or {@code null} when the position is outside this chunk. */
    public BlockState stateAt(int worldX, int y, int worldZ) {
        int x = worldX - (this.chunkX << 4);
        int z = worldZ - (this.chunkZ << 4);
        if (x < 0 || x > 15 || z < 0 || z > 15 || y < this.minY || y >= this.minY + this.height) {
            return null;
        }
        int index = ((y - this.minY) * 16 + z) * 16 + x;
        return this.palette[this.indices[index]];
    }

    public int chunkX() {
        return this.chunkX;
    }

    public int chunkZ() {
        return this.chunkZ;
    }

    public int minY() {
        return this.minY;
    }

    public int height() {
        return this.height;
    }

    public int blockCount() {
        return this.indices.length;
    }

    public List<OrePos> ores() {
        return this.ores;
    }

    public Map<String, Integer> oreCounts() {
        return this.oreCounts;
    }

    public int oreTotal() {
        return this.ores.size();
    }

    public int blockEntityPositions() {
        return this.blockEntityPositions;
    }

    public long generateNanos() {
        return this.generateNanos;
    }

    public double generateMillis() {
        return this.generateNanos / 1_000_000.0;
    }

    /** What the replay actually ran, stated on every report and in the overlay legend. */
    public String stageDescription() {
        return this.stageDescription;
    }

    /** How many chunks around the target ran FEATURES (0 = centre only, 1 = the 3x3). */
    public int featureRadius() {
        return this.featureRadius;
    }

    /** How many scratch chunks the neighbour generation touched (the cost, made visible). */
    public int scratchChunks() {
        return this.scratchChunks;
    }

    /** One line per ore type, deterministic order. */
    public List<String> oreSummaryLines() {
        List<String> out = new ArrayList<>();
        this.oreCounts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> out.add(OreRules.shortName(entry.getKey()) + " x" + entry.getValue()));
        return out;
    }
}
