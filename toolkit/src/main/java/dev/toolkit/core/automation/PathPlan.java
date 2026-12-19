package dev.toolkit.core.automation;

import java.util.List;

/**
 * The result of one bounded A* search. Immutable, and it carries the diagnosis:
 * the status, the node count actually expanded, the elapsed search time, the
 * path cost/length and a human-readable detail string.
 *
 * <p>{@code nodes} is the sequence of feet positions from the start block to the
 * goal block; consecutive entries are one movement primitive apart (walk, step
 * up, drop or swim). It is empty when the search failed.
 */
public record PathPlan(PathStatus status, List<BlockCoord> nodes, int nodesExpanded,
                       long elapsedNanos, double cost, double length, String detail) {

    public PathPlan {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        detail = detail == null ? "" : detail;
    }

    public static PathPlan failed(PathStatus status, int nodesExpanded, long elapsedNanos, String detail) {
        return new PathPlan(status, List.of(), nodesExpanded, elapsedNanos, Double.NaN, 0.0, detail);
    }

    public boolean found() {
        return this.status.found();
    }

    public double elapsedMillis() {
        return this.elapsedNanos / 1_000_000.0;
    }

    /** The goal node, or null when the search failed. */
    public BlockCoord goal() {
        return this.nodes.isEmpty() ? null : this.nodes.get(this.nodes.size() - 1);
    }
}
