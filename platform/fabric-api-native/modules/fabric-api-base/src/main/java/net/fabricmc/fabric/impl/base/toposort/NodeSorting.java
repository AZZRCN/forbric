package net.fabricmc.fabric.impl.base.toposort;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.fabricmc.fabric.impl.base.event.BaseEventLogger;

/**
 * Deterministic topological sort with cycle tolerance, used to order
 * {@link net.fabricmc.fabric.api.event.Event} phases.
 *
 * <h2>Why this is not {@code Collections.sort} plus a comparator</h2>
 * A set of phase-ordering constraints is a directed graph, not a total order. A comparator
 * alone cannot express "A before B", and a sort that ignores the edges makes the result depend
 * on registration order — a bug that shows up as one mod occasionally beating another. The
 * algorithm here is Kosaraju SCC plus a comparator-tie-broken order over the condensation,
 * which gives a result that is <b>independent of input order</b> and still defined when the
 * constraints contain a cycle.
 *
 * <h2>Cycle policy: warn, do not throw</h2>
 * Cycles are legitimate: two mods can each declare they want to run before the other, and
 * neither is "wrong". Upstream resolves that by grouping the cycle into one SCC, ordering
 * inside it by identifier, and logging a warning. Throwing here would turn a mod that works on
 * Fabric into a crash on Forbric — a regression dressed up as strictness. The warning goes
 * through the {@code fabric-api-base} logger, as upstream does.
 *
 * <p>This is a reimplementation of the deployed {@code fabric-api-base:2.0.4+ece063239c}
 * sorter, written from the contract; the observable guarantees (determinism, tie-break order,
 * cycle tolerance) are asserted by the contract harness rather than asserted here in prose.
 */
public final class NodeSorting {

	private NodeSorting() {
	}

	/**
	 * Sort a list of nodes in place.
	 *
	 * @param sortedNodes the list to sort; modified in place
	 * @param elementDescription a human description of the elements, used only in the cycle
	 *                           warning
	 * @param comparator tie-break, and the order used <i>within</i> a cycle
	 * @param <N> node type
	 * @return {@code true} if every constraint was satisfied, {@code false} if there was at
	 *         least one cycle
	 */
	public static <N extends SortableNode<N>> boolean sort(List<N> sortedNodes, String elementDescription, Comparator<N> comparator) {
		// FIRST KOSARAJU PASS: finish order.
		List<N> toposort = new ArrayList<>(sortedNodes.size());

		for (N node : sortedNodes) {
			forwardVisit(node, toposort);
		}

		clearStatus(toposort);
		Collections.reverse(toposort);

		// SECOND KOSARAJU PASS: strongly connected components.
		Map<N, Scc<N>> nodeToScc = new IdentityHashMap<>();
		List<Scc<N>> sccs = new ArrayList<>();

		for (N node : toposort) {
			if (!node.visited) {
				List<N> sccNodes = new ArrayList<>();
				backwardVisit(node, sccNodes);
				sccNodes.sort(comparator);

				Scc<N> scc = new Scc<>(sccNodes);
				sccs.add(scc);

				for (N nodeInScc : sccNodes) {
					nodeToScc.put(nodeInScc, scc);
				}
			}
		}

		clearStatus(toposort);

		// CONDENSATION: edges between distinct SCCs.
		for (Scc<N> scc : sccs) {
			for (N node : scc.nodes) {
				for (N subsequentNode : node.subsequentNodes) {
					Scc<N> subsequentScc = nodeToScc.get(subsequentNode);

					if (subsequentScc != scc) {
						scc.subsequentSccs.add(subsequentScc);
						subsequentScc.inDegree++;
					}
				}
			}
		}

		// ORDER: Kahn over the condensation; ties broken by the SCC's lowest node.
		PriorityQueue<Scc<N>> pq = new PriorityQueue<>(Comparator.comparing(scc -> scc.nodes.get(0), comparator));
		sortedNodes.clear();

		for (Scc<N> scc : sccs) {
			if (scc.inDegree == 0) {
				pq.add(scc);
				// Prevent adding the same SCC twice.
				scc.inDegree = -1;
			}
		}

		boolean noCycle = true;

		while (!pq.isEmpty()) {
			Scc<N> scc = pq.poll();
			sortedNodes.addAll(scc.nodes);

			if (scc.nodes.size() > 1) {
				noCycle = false;
				warnCycle(elementDescription, scc.nodes);
			}

			for (Scc<N> subsequentScc : scc.subsequentSccs) {
				subsequentScc.inDegree--;

				if (subsequentScc.inDegree == 0) {
					pq.add(subsequentScc);
				}
			}
		}

		return noCycle;
	}

	private static void warnCycle(String elementDescription, List<? extends SortableNode<?>> nodes) {
		StringBuilder builder = new StringBuilder();
		builder.append("Found cycle while sorting ").append(elementDescription).append(":\n");

		for (SortableNode<?> node : nodes) {
			builder.append('\t').append(node.getDescription()).append('\n');
		}

		BaseEventLogger.LOGGER.warn(builder.toString());
	}

	private static <N extends SortableNode<N>> void forwardVisit(N node, List<N> toposort) {
		if (!node.visited) {
			node.visited = true;

			for (N data : node.subsequentNodes) {
				forwardVisit(data, toposort);
			}

			toposort.add(node);
		}
	}

	private static <N extends SortableNode<N>> void clearStatus(List<N> nodes) {
		for (N node : nodes) {
			node.visited = false;
		}
	}

	private static <N extends SortableNode<N>> void backwardVisit(N node, List<N> sccNodes) {
		if (!node.visited) {
			node.visited = true;
			sccNodes.add(node);

			for (N data : node.previousNodes) {
				backwardVisit(data, sccNodes);
			}
		}
	}

	private static final class Scc<N extends SortableNode<N>> {
		final List<N> nodes;
		final List<Scc<N>> subsequentSccs = new ArrayList<>();
		int inDegree;

		private Scc(List<N> nodes) {
			this.nodes = nodes;
		}
	}
}
