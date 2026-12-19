package dev.toolkit.core.automation;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Offline proof of the A* search itself, on synthetic grids. No Minecraft class
 * is loaded and no game process is started: {@code gradlew pathfindingSelfTest}.
 *
 * <p>This is where most of the pathfinding correctness lives: a path is found,
 * the cheaper of two routes wins, an unreachable target and a budget exhaustion
 * are distinguished, damaging blocks are impassable and are reported when they
 * seal the target, drops obey the configured limit, step-up needs two blocks of
 * clearance, water can be swum up, a one-wide corridor is walkable, and the
 * search is deterministic.
 */
public final class AStarSelfTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        System.out.println("[AStarSelfTest] A* pathfinding offline proof");
        testStraightPath();
        testBudgetExhaustion();
        testSealedBoxUnreachable();
        testDamagingBlockRoutedAround();
        testDamagingBlockSealsTarget();
        testCostOrderingPrefersShorterRoute();
        testDropLimit();
        testStepUpNeedsTwoBlockGap();
        testWaterSwimUp();
        testOneWideCorridor();
        testUnloadedTarget();
        testStartBlocked();
        testConfigClamps();
        testDeterminism();
        System.out.println("[AStarSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            throw new AssertionError(failures + " pathfinding self-test check(s) failed");
        }
    }

    // --------------------------------------------------------------- fake grid

    /** A grid of positions; anything not added is air. */
    static final class GridWorld implements PathWorld {
        final Set<BlockCoord> solid = new HashSet<>();
        final Set<BlockCoord> damaging = new HashSet<>();
        final Set<BlockCoord> water = new HashSet<>();
        final Set<BlockCoord> unloaded = new HashSet<>();

        void floor(int y, int x0, int x1, int z0, int z1) {
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    this.solid.add(new BlockCoord(x, y, z));
                }
            }
        }

        void fill(int x0, int x1, int y0, int y1, int z0, int z1, String kind) {
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        BlockCoord pos = new BlockCoord(x, y, z);
                        switch (kind) {
                            case "solid" -> this.solid.add(pos);
                            case "damaging" -> this.damaging.add(pos);
                            case "water" -> this.water.add(pos);
                            case "unloaded" -> this.unloaded.add(pos);
                            default -> throw new IllegalArgumentException(kind);
                        }
                    }
                }
            }
        }

        @Override
        public boolean isSolid(BlockCoord pos) {
            return this.solid.contains(pos);
        }

        @Override
        public boolean isDamaging(BlockCoord pos) {
            return this.damaging.contains(pos);
        }

        @Override
        public boolean isWater(BlockCoord pos) {
            return this.water.contains(pos);
        }

        @Override
        public boolean isLoaded(BlockCoord pos) {
            return !this.unloaded.contains(pos);
        }
    }

    private static final Vec3 START = new Vec3(0.5, 64.0, 0.5);

    private static Vec3 at(double x, int feetY, double z) {
        return new Vec3(x + 0.5, feetY, z + 0.5);
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[AStarSelfTest] FAIL " + description);
        } else {
            System.out.println("[AStarSelfTest] ok   " + description);
        }
    }

    private static boolean contains(List<BlockCoord> nodes, int x, int y, int z) {
        return nodes.contains(new BlockCoord(x, y, z));
    }

    private static boolean pathY(List<BlockCoord> nodes, int y) {
        for (BlockCoord node : nodes) {
            if (node.y() == y) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ tests

    private static void testStraightPath() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 12, -2, 2);
        PathPlan plan = AStarPathfinder.find(world, START, at(10, 64, 0));
        check("straight path is found", plan.found() && plan.status() == PathStatus.FOUND);
        check("straight path ends on the target block", plan.goal() != null
                && plan.goal().equals(new BlockCoord(10, 64, 0)));
        check("straight path has one node per block", plan.nodes().size() == 11);
        check("straight path length is 10 blocks", Math.abs(plan.length() - 10.0) < 1.0E-9);
        check("straight path cost is 10", Math.abs(plan.cost() - 10.0) < 1.0E-9);
        check("straight path expanded few nodes", plan.nodesExpanded() < 40);
    }

    private static void testBudgetExhaustion() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 40, -2, 2);
        PathPlan plan = AStarPathfinder.find(world, START, at(30, 64, 0),
                PathConfig.search(5, 500, 3));
        check("node budget exhaustion is reported, not hidden",
                plan.status() == PathStatus.NO_PATH_WITHIN_BUDGET);
        check("node budget is not exceeded", plan.nodesExpanded() <= 5);
        check("budget failure detail names the budget", plan.detail().contains("node budget"));

        // A large open plane with a sealed target: exhausting the whole reachable
        // plane takes far longer than 1 ms, so the time budget is the bound.
        GridWorld plane = new GridWorld();
        plane.floor(63, -150, 250, -150, 150);
        plane.fill(100, 102, 64, 65, -1, 1, "solid");
        plane.solid.remove(new BlockCoord(101, 64, 0));
        plane.solid.remove(new BlockCoord(101, 65, 0));
        plane.fill(100, 102, 66, 66, -1, 1, "solid");
        PathPlan timed = AStarPathfinder.find(plane, START, at(101, 64, 0),
                PathConfig.search(200_000, 1, 3));
        check("time budget exhaustion is reported, not hidden",
                timed.status() == PathStatus.NO_PATH_WITHIN_BUDGET);
        check("time budget failure detail names the time budget",
                timed.detail().contains("time budget"));
    }

    private static void testSealedBoxUnreachable() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 20, -2, 8);
        // 3x3x3 stone shell with a 1x2 air pocket at (6,64..65,0).
        world.fill(5, 7, 64, 65, -1, 1, "solid");
        world.solid.remove(new BlockCoord(6, 64, 0));
        world.solid.remove(new BlockCoord(6, 65, 0));
        world.fill(5, 7, 66, 66, -1, 1, "solid");
        PathPlan plan = AStarPathfinder.find(world, START, at(6, 64, 0));
        check("a target sealed inside a box is unreachable", plan.status() == PathStatus.TARGET_UNREACHABLE);
        check("unreachable search still expanded a bounded number of nodes",
                plan.nodesExpanded() > 0 && plan.nodesExpanded() < PathConfig.DEFAULT_NODE_BUDGET);
        check("unreachable detail says no digging/parkour is attempted",
                plan.detail().contains("no digging"));
    }

    private static void testDamagingBlockRoutedAround() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 12, -4, 4);
        // Lava wall at x=4 spanning z=-1..1, two blocks high.
        world.fill(4, 4, 64, 65, -1, 1, "damaging");
        PathPlan plan = AStarPathfinder.find(world, START, at(10, 64, 0));
        check("a path around a damaging wall is found", plan.found());
        boolean noDamage = true;
        for (BlockCoord node : plan.nodes()) {
            if (world.isDamaging(node) || world.isDamaging(node.above())) {
                noDamage = false;
            }
        }
        check("the found path never enters a damaging block", noDamage);
        check("the detour goes around the lava (some node outside z=-1..1)",
                plan.nodes().stream().anyMatch(node -> node.z() < -1 || node.z() > 1));
    }

    private static void testDamagingBlockSealsTarget() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 20, -2, 8);
        // Same box, but the shell is lava instead of stone.
        world.fill(5, 7, 64, 65, -1, 1, "damaging");
        world.damaging.remove(new BlockCoord(6, 64, 0));
        world.damaging.remove(new BlockCoord(6, 65, 0));
        world.fill(5, 7, 66, 66, -1, 1, "damaging");
        PathPlan plan = AStarPathfinder.find(world, START, at(6, 64, 0));
        check("lava that seals the target is reported as BLOCKED_BY_DAMAGING",
                plan.status() == PathStatus.BLOCKED_BY_DAMAGING);
        check("damaging-block failure detail names the block",
                plan.detail().contains("damaging block"));
    }

    private static void testCostOrderingPrefersShorterRoute() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 12, -10, 10);
        // Wall at x=5 from z=-1 to z=8: the short way is north (z=-2), the long
        // way is south (z=9). Both are legal; A* must take the short one.
        world.fill(5, 5, 64, 65, -1, 8, "solid");
        PathPlan plan = AStarPathfinder.find(world, START, at(10, 64, 0));
        check("a path exists when both detours are legal", plan.found());
        boolean wentNorth = plan.nodes().stream().anyMatch(node -> node.z() <= -2 && node.x() >= 0);
        boolean wentSouth = plan.nodes().stream().anyMatch(node -> node.z() >= 9);
        check("A* takes the shorter (northern) detour", wentNorth && !wentSouth);
        // Northern detour: 2 blocks north, 6 east, 2 south plus one extra = 11-ish.
        check("the chosen path cost is the shorter detour", plan.length() < 18.0);
    }

    private static void testDropLimit() {
        GridWorld world = new GridWorld();
        // High plateau at feet y=64 (floor y=63) up to x=4, then a 4-block cliff
        // down to low ground at feet y=60 (floor y=59) from x=5 onward. The cliff
        // runs the whole depth of the built world, so there is no way around.
        world.floor(63, -2, 4, -12, 12);
        world.floor(59, 5, 14, -12, 12);

        PathPlan limit3 = AStarPathfinder.find(world, START, at(10, 60, 0),
                PathConfig.search(20_000, 500, 3));
        check("with maxDrop=3 a 4-block cliff is not descended (target unreachable)",
                limit3.status() == PathStatus.TARGET_UNREACHABLE);

        PathPlan limit4 = AStarPathfinder.find(world, START, at(10, 60, 0),
                PathConfig.search(20_000, 500, 4));
        check("with maxDrop=4 the same cliff is traversable", limit4.found());
        check("the through-cliff path includes the low landing at y=60",
                limit4.found() && pathY(limit4.nodes(), 60));
    }

    private static void testStepUpNeedsTwoBlockGap() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 14, -2, 2);
        // Raise the floor one block from x=4 onward: a one-block step up.
        world.fill(4, 14, 64, 64, -2, 2, "solid");
        PathPlan up = AStarPathfinder.find(world, START, at(8, 65, 0));
        check("a one-block step up is part of the path (two blocks of clearance)",
                up.found() && pathY(up.nodes(), 65));

        // Now cap the raised corridor with a solid ceiling at y=66: only one
        // block of body clearance, so a player cannot step up. The target becomes
        // unreachable from the low side.
        GridWorld capped = new GridWorld();
        capped.floor(63, -2, 14, -2, 2);
        capped.fill(4, 14, 64, 64, -2, 2, "solid");
        capped.fill(4, 14, 66, 66, -2, 2, "solid");
        PathPlan blocked = AStarPathfinder.find(capped, START, at(8, 65, 0));
        check("a one-block-high tunnel cannot be stepped up into",
                blocked.status() == PathStatus.TARGET_UNREACHABLE);
    }

    private static void testWaterSwimUp() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 10, -2, 2);
        // A water column at x=2..3 up to y=66, with air above: the walk has to
        // swim up two blocks from the bank at y=64.
        world.fill(2, 3, 64, 66, -1, 1, "water");
        PathPlan plan = AStarPathfinder.find(world, START, at(2, 67, 0));
        check("a water surface is reachable by swimming up", plan.found());
        check("the path swims up the water column (a node at y=66)",
                plan.found() && pathY(plan.nodes(), 66));
    }

    private static void testOneWideCorridor() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 12, -2, 2);
        // Walls leave a single block of walking space at z=0 for x=2..7.
        world.fill(2, 7, 64, 65, -1, -1, "solid");
        world.fill(2, 7, 64, 65, 1, 1, "solid");
        PathPlan plan = AStarPathfinder.find(world, START, at(10, 64, 0));
        check("a one-block-wide corridor is walkable", plan.found());
        boolean stayedInside = true;
        for (BlockCoord node : plan.nodes()) {
            if (node.x() >= 2 && node.x() <= 7 && node.z() != 0) {
                stayedInside = false;
            }
        }
        check("the path stays inside the one-wide corridor", stayedInside);
    }

    private static void testUnloadedTarget() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 20, -2, 2);
        world.fill(10, 10, 64, 66, 0, 0, "unloaded");
        PathPlan plan = AStarPathfinder.find(world, START, at(10, 64, 0));
        check("a target in an unloaded chunk is reported as TARGET_NOT_LOADED",
                plan.status() == PathStatus.TARGET_NOT_LOADED);
    }

    private static void testStartBlocked() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 10, -2, 2);
        world.fill(0, 0, 64, 65, 0, 0, "damaging");
        PathPlan plan = AStarPathfinder.find(world, START, at(8, 64, 0));
        check("starting inside a damaging block is reported as START_BLOCKED",
                plan.status() == PathStatus.START_BLOCKED);
    }

    private static void testConfigClamps() {
        PathConfig config = new PathConfig(-5, 999_999, 999, 1, 999, 99);
        check("node budget clamps to at least 1", config.nodeBudget() == 1);
        check("time budget clamps to the hard maximum",
                config.timeBudgetMs() == PathConfig.MAX_TIME_BUDGET_MS);
        check("drop limit clamps to the hard maximum", config.maxDrop() == PathConfig.MAX_DROP_LIMIT);
        check("replan interval clamps to a usable minimum", config.replanIntervalMs() == 50);
        check("max replans clamps to the hard maximum", config.maxReplans() == 64);
        check("default is 20,000 nodes / 500 ms / drop 3",
                PathConfig.defaults().nodeBudget() == 20_000
                        && PathConfig.defaults().timeBudgetMs() == 500
                        && PathConfig.defaults().maxDrop() == 3);
    }

    private static void testDeterminism() {
        GridWorld world = new GridWorld();
        world.floor(63, -2, 16, -6, 6);
        world.fill(6, 6, 64, 65, -2, 2, "solid");
        PathPlan first = AStarPathfinder.find(world, START, at(12, 64, 0));
        PathPlan second = AStarPathfinder.find(world, START, at(12, 64, 0));
        check("the same grid produces the same path", first.found() && second.found()
                && first.nodes().equals(second.nodes()));
        check("the same grid produces the same cost",
                Math.abs(first.cost() - second.cost()) < 1.0E-9);
    }
}
