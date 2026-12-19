package dev.toolkit.core.automation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Bounded A* over <b>walkable positions</b> (the block at the player's feet) in
 * the loaded world. It is the search behind {@code walkTo}; no block is ever
 * broken and the search cannot teleport.
 *
 * <h2>Modelled movement primitives</h2>
 * <ul>
 *   <li><b>walk</b> horizontally on solid ground (cost 1.0);</li>
 *   <li><b>step / jump up one</b> block onto a ledge with two blocks of body
 *       clearance (cost 1.6; the executor presses jump, vanilla physics does the
 *       rest);</li>
 *   <li><b>drop</b> down 1..{@code maxDrop} blocks, landing on solid ground or in
 *       water (cost 1.0 + 0.35 per block, +1.0 at the 3-block fall-damage
 *       threshold, so the search prefers short drops);</li>
 *   <li><b>swim up</b> a water column (cost 1.3).</li>
 * </ul>
 *
 * <p>One-block-wide corridors are fully walkable, and a one-block-wide trench is
 * crossed by dropping in and stepping out. The search deliberately does
 * <b>not</b> model parkour: there are no 3-block jumps, no sprint-jumps and no
 * jumping over a gap. Diagonal moves are not generated, so a path can never cut
 * a corner through a wall. Damaging blocks (lava, fire, cactus, ...) are
 * impassable, and a failure reports {@link PathStatus#BLOCKED_BY_DAMAGING} when
 * they seal the target in.
 *
 * <h2>Bounds</h2>
 * One search is bounded by {@link PathConfig#nodeBudget()} popped nodes, by
 * {@link PathConfig#timeBudgetMs()} wall-clock milliseconds, and by a search
 * envelope (three times the start-to-target horizontal distance, at least 32 and
 * at most 128 blocks; +/- 24 blocks vertically around the start/target band).
 * The envelope makes "unreachable" exhaustible instead of unbounded. A search
 * that hits a budget fails with {@link PathStatus#NO_PATH_WITHIN_BUDGET} and the
 * numbers that prove it; it never hangs.
 */
public final class AStarPathfinder {

    /** Matches {@code WalkToTask}'s success tolerance, so "found" means "will succeed". */
    public static final double GOAL_HORIZONTAL = 0.8;
    public static final double GOAL_VERTICAL = 1.0;

    public static final double WALK_COST = 1.0;
    public static final double STEP_UP_COST = 1.6;
    public static final double SWIM_COST = 1.3;
    public static final double DROP_BASE_COST = 1.0;
    public static final double DROP_PER_BLOCK_COST = 0.35;
    /** Extra cost at/above the 3-block vanilla fall-damage threshold. */
    public static final double DROP_DAMAGE_PENALTY = 1.0;
    /** Vertical cost weight of the heuristic; must stay below the cheapest vertical move. */
    private static final double HEURISTIC_VERTICAL_WEIGHT = 0.4;

    private static final int[] DX = {1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 1, -1};

    private static final int MIN_ENVELOPE = 32;
    private static final int MAX_ENVELOPE = 128;
    private static final int VERTICAL_MARGIN = 24;

    private AStarPathfinder() {}

    public static PathPlan find(PathWorld world, Vec3 start, Vec3 target) {
        return find(world, start, target, PathConfig.defaults());
    }

    public static PathPlan find(PathWorld world, Vec3 start, Vec3 target, PathConfig rawConfig) {
        long begin = System.nanoTime();
        PathConfig config = rawConfig == null ? PathConfig.defaults() : rawConfig.normalized();
        long deadline = begin + config.timeBudgetMs() * 1_000_000L;

        BlockCoord startNode = BlockCoord.of(start.x(), start.y(), start.z());
        BlockCoord targetBlock = BlockCoord.of(target.x(), target.y(), target.z());

        if (!world.isLoaded(startNode)) {
            return PathPlan.failed(PathStatus.TARGET_NOT_LOADED, 0, System.nanoTime() - begin,
                    "the start chunk is not loaded at " + startNode.brief());
        }
        if (isDamaging(world, startNode) || isDamaging(world, startNode.above())) {
            return PathPlan.failed(PathStatus.START_BLOCKED, 0, System.nanoTime() - begin,
                    "the player's feet or head are in a damaging block at " + startNode.brief());
        }
        if (!world.isLoaded(targetBlock)) {
            return PathPlan.failed(PathStatus.TARGET_NOT_LOADED, 0, System.nanoTime() - begin,
                    "the target chunk is not loaded at " + targetBlock.brief());
        }

        int envelope = (int) Math.min(MAX_ENVELOPE, Math.max(MIN_ENVELOPE,
                Math.ceil(horizontal(start, target)) * 3.0 + 8.0));
        int minY = (int) Math.floor(Math.min(start.y(), target.y())) - VERTICAL_MARGIN;
        int maxY = (int) Math.ceil(Math.max(start.y(), target.y())) + VERTICAL_MARGIN;

        Map<BlockCoord, Double> gScore = new HashMap<>();
        Map<BlockCoord, BlockCoord> parent = new HashMap<>();
        Set<BlockCoord> closed = new HashSet<>();
        PriorityQueue<Entry> open = new PriorityQueue<>();

        gScore.put(startNode, 0.0);
        parent.put(startNode, null);
        open.add(new Entry(startNode, heuristic(startNode, target), 0.0));

        int expanded = 0;
        boolean damagingNearTarget = false;
        BlockCoord damagingSample = null;
        String budgetReason = null;

        while (!open.isEmpty()) {
            if (expanded >= config.nodeBudget()) {
                budgetReason = "node budget " + config.nodeBudget() + " exhausted";
                break;
            }
            if ((expanded & 0x3F) == 0 && System.nanoTime() >= deadline) {
                budgetReason = "time budget " + config.timeBudgetMs() + " ms exhausted";
                break;
            }

            Entry current = open.poll();
            BlockCoord node = current.coord;
            if (closed.contains(node)) {
                continue;
            }
            closed.add(node);
            expanded++;

            if (reached(node, target)) {
                List<BlockCoord> nodes = reconstruct(parent, node);
                double length = pathLength(nodes);
                return new PathPlan(PathStatus.FOUND, nodes, expanded, System.nanoTime() - begin,
                        current.g, length, "path of " + nodes.size() + " nodes, cost "
                        + fmt(current.g) + ", expanded " + expanded + " nodes in "
                        + fmt((System.nanoTime() - begin) / 1_000_000.0) + " ms");
            }

            // Wall-clock check inside the neighbour loop too: one node can try a
            // lot of neighbours at a cliff edge.
            if (System.nanoTime() >= deadline) {
                budgetReason = "time budget " + config.timeBudgetMs() + " ms exhausted";
                break;
            }

            for (int dir = 0; dir < DX.length; dir++) {
                int dx = DX[dir];
                int dz = DZ[dir];

                // ---- walk / swim on the same level
                BlockCoord flat = node.offset(dx, 0, dz);
                if (inside(flat, startNode, envelope, minY, maxY) && world.isLoaded(flat)
                        && standable(world, flat)) {
                    double cost = WALK_COST;
                    relax(flat, node, current.g + cost, target, gScore, parent, open);
                } else if (nearTarget(flat, target) && damagingAt(world, flat)) {
                    damagingNearTarget = true;
                    damagingSample = flat;
                }

                // ---- step / jump up one block (needs two blocks of clearance)
                BlockCoord up = node.offset(dx, 1, dz);
                if (inside(up, startNode, envelope, minY, maxY) && world.isLoaded(up)
                        && passable(world, node.above()) && standable(world, up)) {
                    relax(up, node, current.g + STEP_UP_COST, target, gScore, parent, open);
                } else if (nearTarget(up, target) && damagingAt(world, up)) {
                    damagingNearTarget = true;
                    damagingSample = up;
                }

                // ---- drop 1..maxDrop blocks, landing on ground or water
                for (int drop = 1; drop <= config.maxDrop(); drop++) {
                    BlockCoord down = node.offset(dx, -drop, dz);
                    if (!inside(down, startNode, envelope, minY, maxY) || !world.isLoaded(down)) {
                        break;
                    }
                    if (!fallColumnClear(world, down, node)) {
                        if (nearTarget(down, target) && damagingAt(world, down)) {
                            damagingNearTarget = true;
                            damagingSample = down;
                        }
                        break;
                    }
                    if (standable(world, down)) {
                        double cost = DROP_BASE_COST + DROP_PER_BLOCK_COST * drop
                                + (drop >= 3 ? DROP_DAMAGE_PENALTY : 0.0);
                        relax(down, node, current.g + cost, target, gScore, parent, open);
                        break;
                    }
                }

                // ---- swim up through water
                BlockCoord swim = node.offset(0, 1, 0);
                if (inside(swim, startNode, envelope, minY, maxY)
                        && (world.isWater(node) || world.isWater(swim))
                        && world.isLoaded(swim) && standable(world, swim)) {
                    relax(swim, node, current.g + SWIM_COST, target, gScore, parent, open);
                }
            }
        }

        long elapsed = System.nanoTime() - begin;
        if (budgetReason != null) {
            return PathPlan.failed(PathStatus.NO_PATH_WITHIN_BUDGET, expanded, elapsed,
                    budgetReason + " after " + expanded + " expanded nodes in "
                            + fmt(elapsed / 1_000_000.0) + " ms; target " + targetBlock.brief()
                            + " not reached");
        }
        if (damagingNearTarget) {
            return PathPlan.failed(PathStatus.BLOCKED_BY_DAMAGING, expanded, elapsed,
                    "every approach to the target passes through a damaging block (nearest "
                            + (damagingSample == null ? "?" : damagingSample.brief()) + "); "
                            + "expanded " + expanded + " nodes in " + fmt(elapsed / 1_000_000.0) + " ms");
        }
        return PathPlan.failed(PathStatus.TARGET_UNREACHABLE, expanded, elapsed,
                "no walkable path to the target after expanding every reachable position ("
                        + expanded + " nodes in " + fmt(elapsed / 1_000_000.0) + " ms); target "
                        + targetBlock.brief() + "; no digging and no parkour are attempted");
    }

    // ------------------------------------------------------------- movement model

    /**
     * A position a player can stand at: feet and head passable and not damaging,
     * with solid ground or water directly below. Water counts as support because
     * the player can swim.
     */
    static boolean standable(PathWorld world, BlockCoord feet) {
        if (!passable(world, feet) || !passable(world, feet.above())) {
            return false;
        }
        if (damagingAt(world, feet) || damagingAt(world, feet.above()) || damagingAt(world, feet.below())) {
            return false;
        }
        return world.isSolid(feet.below()) || world.isWater(feet) || world.isWater(feet.below());
    }

    /** The falling column must be clear of blocks and damaging blocks all the way down. */
    private static boolean fallColumnClear(PathWorld world, BlockCoord landing, BlockCoord from) {
        for (int y = landing.y(); y <= from.y() + 1; y++) {
            BlockCoord cell = new BlockCoord(landing.x(), y, landing.z());
            if (!passable(world, cell) || damagingAt(world, cell)) {
                return false;
            }
        }
        return true;
    }

    private static boolean passable(PathWorld world, BlockCoord pos) {
        return !world.isSolid(pos);
    }

    private static boolean damagingAt(PathWorld world, BlockCoord pos) {
        return world.isDamaging(pos);
    }

    private static boolean isDamaging(PathWorld world, BlockCoord pos) {
        return world.isDamaging(pos);
    }

    private static boolean inside(BlockCoord pos, BlockCoord start, int envelope, int minY, int maxY) {
        int dx = pos.x() - start.x();
        int dz = pos.z() - start.z();
        if (dx * dx + dz * dz > envelope * envelope) {
            return false;
        }
        return pos.y() >= minY && pos.y() <= maxY;
    }

    private static boolean reached(BlockCoord node, Vec3 target) {
        double dx = node.x() + 0.5 - target.x();
        double dz = node.z() + 0.5 - target.z();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        return horizontal <= GOAL_HORIZONTAL && Math.abs(node.y() - target.y()) <= GOAL_VERTICAL;
    }

    /** A heuristic cell close to the target, used only to classify a damaging block. */
    private static boolean nearTarget(BlockCoord node, Vec3 target) {
        double dx = node.x() + 0.5 - target.x();
        double dz = node.z() + 0.5 - target.z();
        return Math.sqrt(dx * dx + dz * dz) <= 2.5 && Math.abs(node.y() - target.y()) <= 2.5;
    }

    private static double heuristic(BlockCoord node, Vec3 target) {
        double dx = node.x() + 0.5 - target.x();
        double dz = node.z() + 0.5 - target.z();
        return Math.sqrt(dx * dx + dz * dz)
                + HEURISTIC_VERTICAL_WEIGHT * Math.abs(node.y() - target.y());
    }

    private static void relax(BlockCoord next, BlockCoord from, double tentative,
                              Vec3 target, Map<BlockCoord, Double> gScore,
                              Map<BlockCoord, BlockCoord> parent, PriorityQueue<Entry> open) {
        Double known = gScore.get(next);
        if (known != null && known <= tentative) {
            return;
        }
        gScore.put(next, tentative);
        parent.put(next, from);
        open.add(new Entry(next, tentative + heuristic(next, target), tentative));
    }

    private static List<BlockCoord> reconstruct(Map<BlockCoord, BlockCoord> parent, BlockCoord goal) {
        List<BlockCoord> nodes = new ArrayList<>();
        BlockCoord cursor = goal;
        while (cursor != null) {
            nodes.add(cursor);
            cursor = parent.get(cursor);
        }
        Collections.reverse(nodes);
        return nodes;
    }

    private static double pathLength(List<BlockCoord> nodes) {
        double length = 0.0;
        for (int i = 1; i < nodes.size(); i++) {
            length += nodes.get(i - 1).center().distanceTo(nodes.get(i).center());
        }
        return length;
    }

    private static double horizontal(Vec3 a, Vec3 b) {
        return a.horizontalDistance(b);
    }

    private static String fmt(double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    /** Open-set entry ordered by f, then h (so ties prefer the node closer to the target). */
    private static final class Entry implements Comparable<Entry> {
        final BlockCoord coord;
        final double f;
        final double g;

        Entry(BlockCoord coord, double f, double g) {
            this.coord = coord;
            this.f = f;
            this.g = g;
        }

        @Override
        public int compareTo(Entry other) {
            int byF = Double.compare(this.f, other.f);
            if (byF != 0) {
                return byF;
            }
            return Double.compare(this.g, other.g);
        }
    }
}
