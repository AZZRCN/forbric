package dev.toolkit.core.automation;

/**
 * Executes a {@link PathPlan} with the same input-generation layer the old lite
 * walk used: it only produces a {@link MoveIntent} (yaw + forward + jump) and
 * lets the client press the keys. It never teleports and never writes a block.
 *
 * <h2>Replanning</h2>
 * A new search is run when
 * <ul>
 *   <li>the next path node became blocked (a block appeared, or the terrain moved);</li>
 *   <li>the player drifted more than {@link PathConfig#deviationThreshold()} blocks
 *       off the next node for more than two ticks;</li>
 *   <li>the plan is older than {@link PathConfig#replanIntervalMs()} (a timeout);
 *       and</li>
 *   <li>a jump/step did not land on the planned node within the stall window.</li>
 * </ul>
 * Corrective replans are capped by {@link PathConfig#maxReplans()}; each search is
 * itself bounded by {@link AStarPathfinder}. When the cap, the stall window or a
 * search budget is reached the walk stops with a named {@link PathStatus}, never
 * a silent hang.
 *
 * <h2>Danger rails</h2>
 * Before every movement tick: a damaging block at the player's feet/head, at the
 * next node, or anywhere the step would enter stops the walk; and a next step
 * whose landing is deeper than {@link PathConfig#maxDrop()} (or has no ground at
 * all) stops the walk with {@link PathStatus#FALL_TOO_DEEP} instead of walking
 * off the edge.
 */
public final class PathWalker {

    /** Ticks without reaching a new node before the walk is declared stalled. */
    private static final int STALL_TICKS = 80;
    /** Ticks of sustained deviation before replanning. */
    private static final int DEVIATION_TICKS = 2;
    /** How close the body must be to a node before the walk advances to the next. */
    private static final double NODE_HORIZONTAL = 0.7;
    private static final double NODE_VERTICAL = 0.75;

    /** One tick of execution: the intent to apply plus the terminal flags. */
    public record Step(MoveIntent intent, boolean arrived, boolean failed, String reason) {
        static Step arrivedStep() {
            return new Step(MoveIntent.IDLE, true, false, "");
        }

        static Step failedStep(PathStatus status, String detail) {
            return new Step(MoveIntent.IDLE, false, true, status.label() + ": " + detail);
        }

        static Step moveStep(MoveIntent intent) {
            return new Step(intent, false, false, "");
        }
    }

    private final PathConfig config;
    private PathPlan plan;
    private int index;
    private int replans;
    private int correctiveReplans;
    private int lastPlanNodes;
    private int totalNodes;
    private double totalPlanMillis;
    private double plannedLength;
    private double initialPlannedLength;
    private int initialPlanNodes;
    private long lastPlanNanos;
    private int deviationTicks;
    private int ticksSinceAdvance;
    private PathStatus lastStatus = PathStatus.TARGET_UNREACHABLE;
    private String failureDetail = "";

    public PathWalker(PathConfig config) {
        this.config = config == null ? PathConfig.defaults() : config.normalized();
    }

    public PathConfig config() {
        return this.config;
    }

    /** Clears plan state; call when a task starts (or restarts). */
    public void reset() {
        this.plan = null;
        this.index = 0;
        this.replans = 0;
        this.correctiveReplans = 0;
        this.lastPlanNodes = 0;
        this.totalNodes = 0;
        this.totalPlanMillis = 0.0;
        this.plannedLength = 0.0;
        this.initialPlannedLength = 0.0;
        this.initialPlanNodes = 0;
        this.lastPlanNanos = 0L;
        this.deviationTicks = 0;
        this.ticksSinceAdvance = 0;
        this.lastStatus = PathStatus.TARGET_UNREACHABLE;
        this.failureDetail = "";
    }

    public boolean hasPlan() {
        return this.plan != null && this.plan.found();
    }

    public int index() {
        return this.index;
    }

    public int nodeCount() {
        return this.plan == null ? 0 : this.plan.nodes().size();
    }

    public int replans() {
        return this.replans;
    }

    public int lastPlanNodes() {
        return this.lastPlanNodes;
    }

    public int totalNodesExpanded() {
        return this.totalNodes;
    }

    public double planMillis() {
        return this.totalPlanMillis;
    }

    public double plannedLength() {
        return this.plannedLength;
    }

    /** The length and node count of the FIRST plan (the route the search chose). */
    public double initialPlannedLength() {
        return this.initialPlannedLength;
    }

    public int initialPlanNodes() {
        return this.initialPlanNodes;
    }

    public PathStatus lastStatus() {
        return this.lastStatus;
    }

    public String failureDetail() {
        return this.failureDetail;
    }

    /** The plan found by the last search (may be null before the first tick). */
    public PathPlan plan() {
        return this.plan;
    }

    /**
     * Advances the walk by one client tick. The returned intent is what the task
     * should feed to the world.
     */
    public Step tick(TaskWorld world, Vec3 target) {
        Vec3 position = world.position();
        BlockCoord feet = BlockCoord.of(position.x(), position.y(), position.z());

        if (world.isDamaging(feet) || world.isDamaging(feet.above())) {
            return fail(PathStatus.START_BLOCKED,
                    "the player is standing in a damaging block at " + feet.brief());
        }
        // Airborne above a fall deeper than allowed: stop rather than fall.
        if (!world.onGround() && !world.isWater(feet) && !world.isWater(feet.above())) {
            int depth = groundDepth(world, feet, this.config.maxDrop() + 1);
            if (depth > this.config.maxDrop()) {
                return fail(PathStatus.FALL_TOO_DEEP,
                        "the player is airborne with no ground within " + this.config.maxDrop()
                                + " blocks below " + position.brief());
            }
        }

        if (this.plan == null) {
            if (!plan(world, target, false, false)) {
                return fail(this.lastStatus, this.failureDetail);
            }
        }

        advance(position);
        if (this.index >= this.plan.nodes().size()) {
            return Step.arrivedStep();
        }
        BlockCoord next = this.plan.nodes().get(this.index);

        // ---- replan on a blocked next node
        if (blocked(world, next)) {
            if (!plan(world, target, true, true)) {
                return fail(this.lastStatus, this.failureDetail);
            }
            advance(position);
            if (this.index >= this.plan.nodes().size()) {
                return Step.arrivedStep();
            }
            next = this.plan.nodes().get(this.index);
        }

        // ---- replan on sustained deviation from the path
        double deviation = position.horizontalDistance(next.center());
        if (deviation > this.config.deviationThreshold()) {
            if (++this.deviationTicks > DEVIATION_TICKS) {
                if (!plan(world, target, true, true)) {
                    return fail(this.lastStatus, this.failureDetail);
                }
                this.deviationTicks = 0;
                advance(position);
                if (this.index >= this.plan.nodes().size()) {
                    return Step.arrivedStep();
                }
                next = this.plan.nodes().get(this.index);
            }
        } else {
            this.deviationTicks = 0;
        }

        // ---- routine replan on the plan timeout (does not consume the corrective cap)
        long now = System.nanoTime();
        if (this.lastPlanNanos != 0L
                && now - this.lastPlanNanos > this.config.replanIntervalMs() * 1_000_000L) {
            if (!plan(world, target, true, false)) {
                return fail(this.lastStatus, this.failureDetail);
            }
            advance(position);
            if (this.index >= this.plan.nodes().size()) {
                return Step.arrivedStep();
            }
            next = this.plan.nodes().get(this.index);
        }

        // ---- never step into a damaging block
        if (world.isDamaging(next) || world.isDamaging(next.above())) {
            return fail(PathStatus.BLOCKED_BY_DAMAGING,
                    "the next path node " + next.brief() + " is a damaging block");
        }

        // ---- fall guard: the landing must be inside the configured drop limit
        int drop = feet.y() - next.y();
        if (drop > this.config.maxDrop()) {
            return fail(PathStatus.FALL_TOO_DEEP,
                    "the next step " + next.brief() + " is a " + drop + "-block fall (limit "
                            + this.config.maxDrop() + "); refusing to step off");
        }
        if (!supported(world, next)) {
            return fail(PathStatus.FALL_TOO_DEEP,
                    "the next path node " + next.brief() + " has no ground or water within "
                            + this.config.maxDrop() + " blocks; refusing to step off");
        }

        // ---- stall diagnosis (the plan is fine but the body is not moving)
        if (++this.ticksSinceAdvance > STALL_TICKS) {
            return fail(PathStatus.WALK_STALLED,
                    "no progress along the path for " + STALL_TICKS + " ticks at node "
                            + this.index + "/" + this.plan.nodes().size() + " next=" + next.brief()
                            + " near " + position.brief() + "; last status " + this.lastStatus.label());
        }

        boolean jump = next.y() > feet.y();
        float yaw = LiteWalk.yawTo(position, next.center());
        return Step.moveStep(new MoveIntent(yaw, true, jump, false,
                "path node " + this.index + "/" + this.plan.nodes().size() + " " + next.brief()));
    }

    // ------------------------------------------------------------------- internals

    private void advance(Vec3 position) {
        while (this.index < this.plan.nodes().size()
                && reached(position, this.plan.nodes().get(this.index))) {
            this.index++;
            this.ticksSinceAdvance = 0;
        }
    }

    private boolean plan(TaskWorld world, Vec3 target, boolean replan, boolean corrective) {
        if (corrective && this.correctiveReplans >= this.config.maxReplans()) {
            this.lastStatus = PathStatus.DEVIATION_TOO_LARGE;
            this.failureDetail = "replan limit " + this.config.maxReplans()
                    + " reached; the walk kept being blocked or drifting off the path";
            return false;
        }
        PathPlan found = AStarPathfinder.find(world, world.position(), target, this.config);
        this.lastPlanNodes = found.nodesExpanded();
        this.totalNodes += found.nodesExpanded();
        this.totalPlanMillis += found.elapsedMillis();
        this.lastPlanNanos = System.nanoTime();
        if (replan) {
            this.replans++;
            if (corrective) {
                this.correctiveReplans++;
            }
        }
        if (!found.found()) {
            this.lastStatus = found.status();
            this.failureDetail = found.detail();
            return false;
        }
        this.plan = found;
        this.index = 0;
        this.plannedLength = found.length();
        if (!replan) {
            this.initialPlannedLength = found.length();
            this.initialPlanNodes = found.nodes().size();
        }
        this.deviationTicks = 0;
        this.ticksSinceAdvance = 0;
        this.lastStatus = PathStatus.FOUND;
        this.failureDetail = "";
        return true;
    }

    private Step fail(PathStatus status, String detail) {
        this.lastStatus = status;
        this.failureDetail = detail;
        return Step.failedStep(status, detail);
    }

    private static boolean blocked(TaskWorld world, BlockCoord node) {
        return world.isSolid(node) || world.isSolid(node.above())
                || world.isDamaging(node) || world.isDamaging(node.above());
    }

    private static boolean supported(TaskWorld world, BlockCoord node) {
        return world.isSolid(node.below()) || world.isWater(node) || world.isWater(node.below());
    }

    private static boolean reached(Vec3 position, BlockCoord node) {
        double horizontal = position.horizontalDistance(node.center());
        double vertical = Math.abs(position.y() - node.y());
        return horizontal <= NODE_HORIZONTAL && vertical <= NODE_VERTICAL;
    }

    /** Blocks of air below the feet before ground/water, up to {@code limit}. */
    private static int groundDepth(TaskWorld world, BlockCoord feet, int limit) {
        for (int drop = 0; drop <= limit; drop++) {
            BlockCoord below = feet.offset(0, -drop, 0);
            if (world.isSolid(below) || world.isWater(below)) {
                return drop;
            }
        }
        return limit + 1;
    }
}
