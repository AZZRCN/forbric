package dev.toolkit.core.automation;

/** An integer block coordinate, game-free so tasks can be simulated offline. */
public record BlockCoord(int x, int y, int z) {

    public static BlockCoord of(double x, double y, double z) {
        return new BlockCoord((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    public BlockCoord offset(int dx, int dy, int dz) {
        return new BlockCoord(this.x + dx, this.y + dy, this.z + dz);
    }

    /** The block above this one (the player's head when this is the feet block). */
    public BlockCoord above() {
        return new BlockCoord(this.x, this.y + 1, this.z);
    }

    /** The block below this one (the supporting ground when this is the feet block). */
    public BlockCoord below() {
        return new BlockCoord(this.x, this.y - 1, this.z);
    }

    /** Centre of the block, the point the tasks aim at. */
    public Vec3 center() {
        return new Vec3(this.x + 0.5, this.y + 0.5, this.z + 0.5);
    }

    public double distanceTo(Vec3 position) {
        return this.center().distanceTo(position);
    }

    public String brief() {
        return this.x + "," + this.y + "," + this.z;
    }
}
