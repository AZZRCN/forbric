package dev.toolkit.core.automation;

/**
 * "Lite" straight-line movement. It is deliberately not an A* pathfinder:
 *
 * <ul>
 *   <li>steer directly at the target (the client turns that into yaw + forward);</li>
 *   <li>jump when a one-block step is in front and there is head room (vanilla
 *       physics then performs the step-up);</li>
 *   <li>stop when the obstacle is two blocks high (it does not dig through walls);</li>
 *   <li>stop when the ground ahead drops by more than two blocks.</li>
 * </ul>
 *
 * <p>The honest consequence, repeated in the UI and docs: this may get stuck
 * against terrain it cannot walk around, and it never breaks blocks to make a
 * path.
 */
public final class LiteWalk {

    private static final double STEP_PROBE = 0.8;
    private static final double FALL_PROBE = 0.9;
    private static final double STOP_EPSILON = 0.30;

    private LiteWalk() {}

    public static MoveIntent intent(TaskWorld world, Vec3 target) {
        Vec3 position = world.position();
        double dx = target.x() - position.x();
        double dz = target.z() - position.z();
        double distance = Math.sqrt(dx * dx + dz * dz);
        float yaw = yawTo(position, target);
        if (distance <= STOP_EPSILON) {
            return new MoveIntent(yaw, false, false, false, "arrived");
        }
        double nx = dx / distance;
        double nz = dz / distance;
        int feetX = (int) Math.floor(position.x());
        int feetY = (int) Math.floor(position.y());
        int feetZ = (int) Math.floor(position.z());

        boolean oneBlockStep = false;
        boolean wall = false;
        for (double probe : new double[] {STEP_PROBE, STEP_PROBE + 0.45}) {
            int ax = (int) Math.floor(position.x() + nx * probe);
            int az = (int) Math.floor(position.z() + nz * probe);
            if (!world.isSolid(new BlockCoord(ax, feetY, az))) {
                continue;
            }
            // Feet-level block in front: a one-block step only if body space is clear.
            if (!world.isSolid(new BlockCoord(ax, feetY + 1, az))
                    && !world.isSolid(new BlockCoord(ax, feetY + 2, az))) {
                oneBlockStep = true;
            } else {
                wall = true;
            }
        }
        if (wall) {
            return new MoveIntent(yaw, false, false, false, "blocked by a wall (no digging)");
        }
        if (!oneBlockStep) {
            int ax = (int) Math.floor(position.x() + nx * FALL_PROBE);
            int az = (int) Math.floor(position.z() + nz * FALL_PROBE);
            int groundDepth = -1;
            for (int below = 1; below <= 3; below++) {
                if (world.isSolid(new BlockCoord(ax, feetY - below, az))) {
                    groundDepth = below;
                    break;
                }
            }
            // depth 1..3 means a 0..2 block drop; no floor within 3 means >2 blocks.
            if (groundDepth < 0) {
                return new MoveIntent(yaw, false, false, false, "drop > 2 blocks ahead");
            }
            boolean edge = !world.onGround() && groundDepth > 1;
            if (edge) {
                return new MoveIntent(yaw, false, false, false, "in the air above a drop");
            }
            return new MoveIntent(yaw, true, false, false,
                    groundDepth > 1 ? "walking over a small drop" : "walking");
        }
        if (!world.onGround()) {
            return new MoveIntent(yaw, true, false, false, "stepping up (airborne)");
        }
        return new MoveIntent(yaw, true, true, false, "jump over one-block step");
    }

    /** Minecraft yaw: 0 = south (+Z), 90 = west (-X), 180 = north (-Z), 270 = east (+X). */
    public static float yawTo(Vec3 from, Vec3 to) {
        double dx = to.x() - from.x();
        double dz = to.z() - from.z();
        return (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
    }

    public static float pitchTo(Vec3 from, Vec3 to) {
        double dx = to.x() - from.x();
        double dy = to.y() - from.y();
        double dz = to.z() - from.z();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        return (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
    }
}
