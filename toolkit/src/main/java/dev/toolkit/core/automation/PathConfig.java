package dev.toolkit.core.automation;

/**
 * The bounds and movement limits of one A* search / walk.
 *
 * <p>Two independent budgets stop a search from ever hanging: a node budget (the
 * number of positions popped from the open set) and a wall-clock time budget.
 * Whichever is reached first ends the search with
 * {@link PathStatus#NO_PATH_WITHIN_BUDGET}. Defaults are 20,000 nodes / 500 ms
 * per (re)plan, which is far more than a 32-block walk needs and small enough
 * that a failed search costs at most half a second on the client thread.
 *
 * @param nodeBudget   positions the search may expand (1..200,000)
 * @param timeBudgetMs wall-clock budget for one search (1..5,000 ms)
 * @param maxDrop      deepest drop the walk may take, in blocks (0..8; 3 = the
 *                     vanilla fall-damage threshold, so the default never falls
 *                     far enough to take fall damage)
 */
public record PathConfig(int nodeBudget, int timeBudgetMs, int maxDrop,
                         int replanIntervalMs, int maxReplans, double deviationThreshold) {

    public static final int DEFAULT_NODE_BUDGET = 20_000;
    public static final int DEFAULT_TIME_BUDGET_MS = 500;
    public static final int DEFAULT_MAX_DROP = 3;
    public static final int DEFAULT_REPLAN_INTERVAL_MS = 1_000;
    public static final int DEFAULT_MAX_REPLANS = 8;
    public static final double DEFAULT_DEVIATION = 1.5;

    public static final int MAX_NODE_BUDGET = 200_000;
    public static final int MAX_TIME_BUDGET_MS = 5_000;
    public static final int MAX_DROP_LIMIT = 8;

    /** Sane defaults: 20,000 nodes, 500 ms, drops <= 3, replan every second. */
    public static PathConfig defaults() {
        return new PathConfig(DEFAULT_NODE_BUDGET, DEFAULT_TIME_BUDGET_MS, DEFAULT_MAX_DROP,
                DEFAULT_REPLAN_INTERVAL_MS, DEFAULT_MAX_REPLANS, DEFAULT_DEVIATION);
    }

    /** A search-only config with the default execution limits. */
    public static PathConfig search(int nodeBudget, int timeBudgetMs, int maxDrop) {
        return new PathConfig(nodeBudget, timeBudgetMs, maxDrop,
                DEFAULT_REPLAN_INTERVAL_MS, DEFAULT_MAX_REPLANS, DEFAULT_DEVIATION);
    }

    public PathConfig {
        nodeBudget = clamp(nodeBudget, 1, MAX_NODE_BUDGET);
        timeBudgetMs = clamp(timeBudgetMs, 1, MAX_TIME_BUDGET_MS);
        maxDrop = clamp(maxDrop, 0, MAX_DROP_LIMIT);
        replanIntervalMs = clamp(replanIntervalMs, 50, 10_000);
        maxReplans = clamp(maxReplans, 0, 64);
        if (deviationThreshold < 0.5) {
            deviationThreshold = 0.5;
        }
        if (deviationThreshold > 8.0) {
            deviationThreshold = 8.0;
        }
    }

    public static PathConfig execution(int maxDrop) {
        return defaults().withMaxDrop(maxDrop);
    }

    public PathConfig withNodeBudget(int budget) {
        return new PathConfig(budget, this.timeBudgetMs, this.maxDrop,
                this.replanIntervalMs, this.maxReplans, this.deviationThreshold);
    }

    public PathConfig withTimeBudget(int millis) {
        return new PathConfig(this.nodeBudget, millis, this.maxDrop,
                this.replanIntervalMs, this.maxReplans, this.deviationThreshold);
    }

    public PathConfig withMaxDrop(int drop) {
        return new PathConfig(this.nodeBudget, this.timeBudgetMs, drop,
                this.replanIntervalMs, this.maxReplans, this.deviationThreshold);
    }

    public PathConfig normalized() {
        return new PathConfig(this.nodeBudget, this.timeBudgetMs, this.maxDrop,
                this.replanIntervalMs, this.maxReplans, this.deviationThreshold);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
