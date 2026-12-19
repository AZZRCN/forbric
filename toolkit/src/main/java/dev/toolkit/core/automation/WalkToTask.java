package dev.toolkit.core.automation;

import java.util.Locale;

/**
 * {@code walkTo(x,y,z)}: real A* pathfinding (see {@link AStarPathfinder}),
 * executed through the same input-generation layer as before (see
 * {@link PathWalker}). The signature and the {@link Task} contract are
 * unchanged, so the kill switch, the caps, the timeout and the existing proof
 * keep working.
 *
 * <p>It routes around obstacles, steps up one block, drops up to the configured
 * limit, swims up water, and replans when blocked. It still does <b>not</b> dig
 * and does not attempt parkour. When it cannot reach the target it reports a
 * named reason ({@link PathStatus}) instead of hanging or silently timing out.
 */
public final class WalkToTask extends Task {

    private static final double HORIZONTAL_TOLERANCE = 0.8;
    private static final double VERTICAL_TOLERANCE = 1.0;
    /** Ticks allowed for the final nudge from the path goal to the exact coordinate. */
    private static final int SETTLE_TICKS = 40;

    private final Vec3 target;
    private final PathWalker walker;
    private Vec3 startPosition;
    private Vec3 lastPosition;
    private double pathLength;
    private double bestDistance = Double.MAX_VALUE;
    private int settleTicks;
    private String note = "";

    public WalkToTask(double x, double y, double z, int timeoutTicks) {
        this(x, y, z, timeoutTicks, PathConfig.defaults());
    }

    public WalkToTask(double x, double y, double z, int timeoutTicks, PathConfig config) {
        super(timeoutTicks);
        this.target = new Vec3(x, y, z);
        this.walker = new PathWalker(config);
    }

    public Vec3 target() {
        return this.target;
    }

    public Vec3 startPosition() {
        return this.startPosition;
    }

    /** The closest the body ever got to the target (the arrival number on success). */
    public double bestDistance() {
        return this.bestDistance;
    }

    /** The distance actually walked (the old number, kept for compatibility). */
    public double pathLength() {
        return this.pathLength;
    }

    /** The length of the route the first search chose (not the last replan). */
    public double plannedLength() {
        return this.walker.initialPlannedLength();
    }

    /** The node count of the route the first search chose (not the last replan). */
    public int nodeCount() {
        return this.walker.initialPlanNodes();
    }

    public int nodesExpanded() {
        return this.walker.totalNodesExpanded();
    }

    public int replans() {
        return this.walker.replans();
    }

    public double planMillis() {
        return this.walker.planMillis();
    }

    public PathStatus pathStatus() {
        return this.walker.lastStatus();
    }

    /** The named failure reason, or "" when the walk has not failed. */
    public String failureReason() {
        return this.walker.failureDetail();
    }

    public PathConfig pathConfig() {
        return this.walker.config();
    }

    @Override
    public String name() {
        return "walkTo";
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public String describe() {
        return String.format(Locale.ROOT, "walkTo %.1f %.1f %.1f", this.target.x(),
                this.target.y(), this.target.z());
    }

    @Override
    public String progress() {
        return "distance=" + fmt(this.bestDistance == Double.MAX_VALUE
                ? this.target.horizontalDistance(current()) : this.bestDistance)
                + " path=" + fmt(this.pathLength)
                + " nodes=" + this.walker.nodeCount()
                + " replans=" + this.walker.replans();
    }

    private Vec3 current() {
        return this.lastPosition == null ? this.target : this.lastPosition;
    }

    @Override
    protected void onStart(TaskWorld world) {
        this.startPosition = world.position();
        this.lastPosition = this.startPosition;
        this.pathLength = 0.0;
        this.bestDistance = Double.MAX_VALUE;
        this.settleTicks = 0;
        this.walker.reset();
        this.note = "from " + this.startPosition.brief();
    }

    @Override
    protected void onTick(TaskWorld world) {
        Vec3 position = world.position();
        this.pathLength += position.horizontalDistance(this.lastPosition);
        this.lastPosition = position;

        double horizontal = position.horizontalDistance(this.target);
        double vertical = Math.abs(position.y() - this.target.y());
        this.bestDistance = Math.min(this.bestDistance, horizontal);
        if (horizontal <= HORIZONTAL_TOLERANCE && vertical <= VERTICAL_TOLERANCE) {
            succeed(String.format(Locale.ROOT,
                    "arrived within %.2f blocks (horizontal) / %.2f (vertical) in %d ticks;"
                            + " path length %.2f; planned %.2f; nodes=%d; replans=%d; search %.2f ms;"
                            + " final %s",
                    horizontal, vertical, ticks(), this.pathLength, plannedLength(),
                    nodeCount(), this.walker.replans(), this.walker.planMillis(),
                    position.brief()));
            return;
        }

        PathWalker.Step step = this.walker.tick(world, this.target);
        if (step.failed()) {
            fail(String.format(Locale.ROOT,
                    "pathfinding failed: %s; at %s; target %s; ticks=%d; search expanded %d node(s)"
                            + " in %.2f ms over %d plan(s)",
                    step.reason(), position.brief(), this.target.brief(), ticks(),
                    this.walker.totalNodesExpanded(), this.walker.planMillis(),
                    this.walker.replans() + 1));
            return;
        }
        if (step.arrived()) {
            // The search goal is a standable node inside the success radius. Nudge
            // the last fraction of a block toward the exact coordinate with the
            // same lite steering the old walk used, so the 0.8-block guarantee is
            // still the one being measured.
            if (++this.settleTicks > SETTLE_TICKS) {
                fail(String.format(Locale.ROOT,
                        "pathfinding reached its goal node but could not settle within %.2f blocks"
                                + " of the target in %d extra ticks; at %s; target %s",
                        HORIZONTAL_TOLERANCE, SETTLE_TICKS, position.brief(),
                        this.target.brief()));
                return;
            }
            drive(world, this.target);
            return;
        }
        this.settleTicks = 0;
        driveIntent(world, step.intent(), horizontal);
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
