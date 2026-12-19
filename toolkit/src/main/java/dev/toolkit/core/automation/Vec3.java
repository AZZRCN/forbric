package dev.toolkit.core.automation;

import java.util.Locale;

/**
 * A tiny game-free position/vector. The core task engine never depends on a
 * Minecraft class, so movement logic can be proven offline in
 * {@link AutomationSelfTest}.
 */
public record Vec3(double x, double y, double z) {

    public static final Vec3 ZERO = new Vec3(0, 0, 0);

    public Vec3 add(double dx, double dy, double dz) {
        return new Vec3(this.x + dx, this.y + dy, this.z + dz);
    }

    public double distanceTo(Vec3 other) {
        double dx = this.x - other.x;
        double dy = this.y - other.y;
        double dz = this.z - other.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    public double horizontalDistance(Vec3 other) {
        double dx = this.x - other.x;
        double dz = this.z - other.z;
        return Math.sqrt(dx * dx + dz * dz);
    }

    public double horizontalDistance(double ox, double oz) {
        double dx = this.x - ox;
        double dz = this.z - oz;
        return Math.sqrt(dx * dx + dz * dz);
    }

    public String brief() {
        return String.format(Locale.ROOT, "(%.2f, %.2f, %.2f)", this.x, this.y, this.z);
    }
}
