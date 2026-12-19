package dev.toolkit.core.snapshot;

/**
 * A bounded, chunk-aligned block box.
 *
 * <p>This is the size rail. A region is <b>refused</b> rather than clamped when it
 * exceeds the cap, because a silently clamped snapshot would restore a different
 * area than the one the user asked for.
 *
 * <ul>
 *   <li>at most 3 chunks on each horizontal axis ({@link #MAX_CHUNK_SPAN}),</li>
 *   <li>at most {@link #MAX_VOLUME} block positions in total
 *       (3x3 chunks &times; 64 blocks tall),</li>
 *   <li>chunk-aligned x/z bounds so the "3x3 chunks" claim is exact.</li>
 * </ul>
 *
 * <p>The vertical span is a band around the player, not the whole 384-block
 * column: a full-height 3x3-chunk snapshot would be ~885k positions, which is not
 * a bounded region. The band is stated in the file and on the tab.
 */
public record SnapshotRegion(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {

    public static final int MAX_CHUNK_SPAN = 3;
    public static final int MAX_VOLUME = 3 * 3 * 16 * 16 * 64;
    public static final int DEFAULT_CHUNK_RADIUS = 1;
    public static final int DEFAULT_Y_HALF = 32;
    public static final int MAX_Y_HALF = 32;

    /** Region around a block position: chunk radius + a vertical band, clamped to the world. */
    public static SnapshotRegion around(int x, int y, int z, int chunkRadius, int yHalf,
            int worldMinY, int worldMaxY) {
        if (chunkRadius < 0) {
            throw new SnapshotRefusal("region-radius", "chunk radius must be >= 0, got " + chunkRadius);
        }
        if (chunkRadius > DEFAULT_CHUNK_RADIUS) {
            int span = chunkRadius * 2 + 1;
            throw new SnapshotRefusal("region-cap",
                    "chunk radius " + chunkRadius + " would be " + span + "x" + span
                            + " chunks; the cap is " + MAX_CHUNK_SPAN + "x" + MAX_CHUNK_SPAN
                            + " (radius " + DEFAULT_CHUNK_RADIUS + ")");
        }
        if (yHalf < 1 || yHalf > MAX_Y_HALF) {
            throw new SnapshotRefusal("region-cap",
                    "vertical half-span " + yHalf + " is outside 1.." + MAX_Y_HALF);
        }
        int chunkX = Math.floorDiv(x, 16);
        int chunkZ = Math.floorDiv(z, 16);
        int minChunkX = chunkX - chunkRadius;
        int maxChunkX = chunkX + chunkRadius;
        int minChunkZ = chunkZ - chunkRadius;
        int maxChunkZ = chunkZ + chunkRadius;
        int minX = minChunkX * 16;
        int minZ = minChunkZ * 16;
        int maxX = maxChunkX * 16 + 15;
        int maxZ = maxChunkZ * 16 + 15;

        // 2*yHalf blocks tall: yHalf below the origin and yHalf-1 above, so the
        // default band is exactly 64 and a 3x3-chunk region is exactly MAX_VOLUME.
        int height = yHalf * 2;
        int lowest = Math.max(worldMinY, y - yHalf);
        int highest = Math.min(worldMaxY, lowest + height - 1);
        // Re-anchor upwards if the clamp at the bottom lost part of the band.
        if (highest - lowest + 1 < height) {
            lowest = Math.max(worldMinY, highest - height + 1);
        }
        SnapshotRegion region = new SnapshotRegion(minX, lowest, minZ, maxX, highest, maxZ);
        region.validate();
        return region;
    }

    public int sizeX() {
        return this.maxX - this.minX + 1;
    }

    public int sizeY() {
        return this.maxY - this.minY + 1;
    }

    public int sizeZ() {
        return this.maxZ - this.minZ + 1;
    }

    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    public int minChunkX() {
        return Math.floorDiv(this.minX, 16);
    }

    public int minChunkZ() {
        return Math.floorDiv(this.minZ, 16);
    }

    public int maxChunkX() {
        return Math.floorDiv(this.maxX, 16);
    }

    public int maxChunkZ() {
        return Math.floorDiv(this.maxZ, 16);
    }

    public int chunkSpanX() {
        return maxChunkX() - minChunkX() + 1;
    }

    public int chunkSpanZ() {
        return maxChunkZ() - minChunkZ() + 1;
    }

    public boolean contains(int x, int y, int z) {
        return x >= this.minX && x <= this.maxX
                && y >= this.minY && y <= this.maxY
                && z >= this.minZ && z <= this.maxZ;
    }

    /** The hard size rail: refuses rather than truncating. */
    public void validate() {
        if (this.maxX < this.minX || this.maxY < this.minY || this.maxZ < this.minZ) {
            throw new SnapshotRefusal("region-bounds", "inverted region " + describe());
        }
        if (Math.floorMod(this.minX, 16) != 0 || Math.floorMod(this.minZ, 16) != 0
                || Math.floorMod(this.maxX, 16) != 15 || Math.floorMod(this.maxZ, 16) != 15) {
            throw new SnapshotRefusal("region-align",
                    "x/z bounds must be chunk-aligned, got " + describe());
        }
        if (chunkSpanX() > MAX_CHUNK_SPAN || chunkSpanZ() > MAX_CHUNK_SPAN) {
            throw new SnapshotRefusal("region-cap",
                    "region " + describe() + " spans " + chunkSpanX() + "x" + chunkSpanZ()
                            + " chunks; the cap is " + MAX_CHUNK_SPAN + "x" + MAX_CHUNK_SPAN);
        }
        if (volume() > MAX_VOLUME) {
            throw new SnapshotRefusal("region-cap",
                    "region " + describe() + " has " + volume() + " block positions; the cap is "
                            + MAX_VOLUME);
        }
    }

    public String describe() {
        return "[" + this.minX + ".." + this.maxX + ", " + this.minY + ".." + this.maxY + ", "
                + this.minZ + ".." + this.maxZ + "]";
    }

    public String chunkSummary() {
        return minChunkX() + ".." + maxChunkX() + " x " + minChunkZ() + ".." + maxChunkZ();
    }
}
