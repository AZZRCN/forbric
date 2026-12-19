package net.fabricmc.fabric.impl.base.toposort;

import java.util.ArrayList;
import java.util.List;

/**
 * A node in a directed graph that {@link NodeSorting} will order.
 *
 * <p>Reproduces {@code fabric-api-base:2.0.4+ece063239c}'s
 * {@code net.fabricmc.fabric.impl.base.toposort.SortableNode} exactly: same package, same
 * class name, same {@code protected} fields, same {@code link} semantics. The reason it must
 * be the same package and name is that {@code fabric-api-base}'s own {@code EventPhaseData}
 * extends it and the impl packages are on the public class path — a mod (or a module of ours)
 * that reaches into {@code net.fabricmc.fabric.impl.base.toposort} must find it here.
 *
 * @param <N> the concrete node type; the self-bound makes {@link #link} type-safe
 */
public abstract class SortableNode<N extends SortableNode<N>> {
	protected final List<N> subsequentNodes = new ArrayList<>();
	protected final List<N> previousNodes = new ArrayList<>();
	boolean visited = false;

	/**
	 * @return Description of this node, used only to print the cycle warning.
	 */
	protected abstract String getDescription();

	protected void addSubsequentNode(N node) {
		this.subsequentNodes.add(node);
	}

	protected void addPreviousNode(N node) {
		this.previousNodes.add(node);
	}

	/**
	 * Declare that {@code first} must be ordered before {@code second}.
	 *
	 * @throws IllegalArgumentException if both arguments are the same node; a self-edge is a
	 *                                  caller bug and would otherwise be silently dropped
	 */
	public static <N extends SortableNode<N>> void link(N first, N second) {
		if (first == second) {
			throw new IllegalArgumentException("Cannot link a node to itself!");
		}

		first.addSubsequentNode(second);
		second.addPreviousNode(first);
	}
}
