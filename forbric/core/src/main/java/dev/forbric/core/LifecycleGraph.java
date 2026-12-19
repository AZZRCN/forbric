package dev.forbric.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 规范生命周期图：P00–P19 的 <b>DAG</b> 加上“可重复运行期子图”标记。
 *
 * <p>基线文档（{@code JE26.2-lifecycle-interface-map.md} §1）明确要求：
 * 链表只是易读的阶段目录，执行语义必须按有向无环图加可重复运行期子图理解，
 * 且“不同框架的具体阶段图见下一表；下列编号只作为共享索引，不承诺各家总顺序相同”。
 * 因此本类型提供的是<b>共享索引的骨干约束</b>：边表示源码证实的先后关系，
 * 节点集合始终覆盖 P00–P19（外加仅在被引用时出现的 {@link LifecycleNode#UNMAPPED}，
 * 以便校验能把它报出来）。
 *
 * <p>典型例子（同一节点在不同平台落在不同位置）：
 * NeoForge 的 {@code RegistrationEvents.init} 晚于 common/sided setup（§1.1），
 * 这与骨干 P08→P09 并不矛盾——骨干只是共享索引，平台实际观测顺序由
 * {@link LifecycleCatalog} 逐条登记。本类刻意<b>不</b>提供“全局序号”。
 *
 * <h2>P17 的行为：可重复分支，而不是破坏无环性的回边</h2>
 *
 * <p>P17（reload/保存/同步）在运行期可反复进入（基线：“↔ P17 可重复资源/数据包/配置
 * reload、保存及同步子图（运行时可反复进入）”）。若把“reload 完成后回到运行期”写成硬边
 * {@code P17 → P16}，图就会因为 {@code P16 → P17} 而出现 P16⇄P17 互达，不再是 DAG，
 * 于是拓扑排序、{@code isBefore}、环检测全部失效。
 *
 * <p>本类的处理方式：
 * <ol>
 *   <li>硬边只保留 {@code P16 → P17}（运行期可以进入 reload 分支）与 {@code P17 → P18}
 *       （reload 之后同样可能停机）；</li>
 *   <li>重复性用独立标记 {@link RepeatMarker} 表达：它记录“该节点是可重复子图”
 *       以及“控制权回到哪个节点”，<b>不</b>参与 {@link #successors}、
 *       {@link #predecessors}、{@link #isReachable}、{@link #topologicalOrder} 与
 *       环检测；</li>
 *   <li>查询用 {@link #isReentrant} / {@link #repeatMarker}，而语义上的回边只存在于文档与
 *       {@link RepeatMarker#returnsTo()} 字段中。</li>
 * </ol>
 * 这样 P17 既是真实的分支，又是文档化的循环点，同时整张图保持严格无环。
 *
 * <p>实例不可变且线程安全：内部集合全部在构造期做防御性拷贝并包装为不可修改视图。
 */
public final class LifecycleGraph {

    /** 一条硬顺序边：参与可达性、拓扑排序与无环校验。 */
    public record Edge(LifecycleNode from, LifecycleNode to) {

        public Edge {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /**
     * 可重复子图标记。
     *
     * <p>基线 §1 用 {@code ↻} 表示“可多次发生”，用 {@code ↔} 表示运行期可反复进入的
     * 子图。这些语义无法用硬边表达（会产生环），因此单列成标记。
     *
     * @param node      可重复进入的节点
     * @param returnsTo 完成后控制权回到的节点；等于 {@code node} 表示自重复
     * @param reason    为什么可以重复、以及为什么不写成硬边
     */
    public record RepeatMarker(LifecycleNode node, LifecycleNode returnsTo, String reason) {

        public RepeatMarker {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(returnsTo, "returnsTo");
            reason = Objects.requireNonNullElse(reason, "");
        }

        /** 是否是自重复（例如每个 tick 都进入的运行事件子图）。 */
        public boolean selfRepeat() {
            return node == returnsTo;
        }
    }

    private final List<Edge> edges;
    private final Set<LifecycleNode> nodes;
    private final Map<LifecycleNode, Set<LifecycleNode>> successors;
    private final Map<LifecycleNode, Set<LifecycleNode>> predecessors;
    private final List<RepeatMarker> repeatMarkers;

    private LifecycleGraph(List<Edge> edges, List<RepeatMarker> repeatMarkers) {
        this.edges = List.copyOf(edges);
        this.repeatMarkers = List.copyOf(repeatMarkers);
        EnumSet<LifecycleNode> nodeSet = EnumSet.noneOf(LifecycleNode.class);
        for (LifecycleNode node : LifecycleNode.canonicalNodes()) {
            nodeSet.add(node);
        }
        for (Edge edge : this.edges) {
            nodeSet.add(edge.from());
            nodeSet.add(edge.to());
        }
        this.nodes = Collections.unmodifiableSet(nodeSet);
        this.successors = immutableAdjacency(this.edges, true);
        this.predecessors = immutableAdjacency(this.edges, false);
    }

    private static Map<LifecycleNode, Set<LifecycleNode>> immutableAdjacency(List<Edge> edges, boolean forward) {
        Map<LifecycleNode, Set<LifecycleNode>> working = new EnumMap<>(LifecycleNode.class);
        for (LifecycleNode node : LifecycleNode.values()) {
            working.put(node, new LinkedHashSet<>());
        }
        for (Edge edge : edges) {
            LifecycleNode key = forward ? edge.from() : edge.to();
            LifecycleNode value = forward ? edge.to() : edge.from();
            working.get(key).add(value);
        }
        Map<LifecycleNode, Set<LifecycleNode>> frozen = new EnumMap<>(LifecycleNode.class);
        for (Map.Entry<LifecycleNode, Set<LifecycleNode>> entry : working.entrySet()) {
            frozen.put(entry.getKey(), Collections.unmodifiableSet(entry.getValue()));
        }
        return Collections.unmodifiableMap(frozen);
    }

    /**
     * 规范图：§1 的骨干顺序加上 §1.1/§1.2 记录的可重复运行期子图标记。
     *
     * <p>骨干边：
     * {@code P00→P01→P02→P03→P04→P05→P06→P07→P08→P09→P10→P11→P12→P13→P14→P15→P16}，
     * 运行期分出 {@code P16→P17}（reload 分支），随后 {@code P16→P18}、{@code P17→P18}、
     * {@code P18→P19}。
     *
     * <p>为什么 P12→P13 也留在骨干里：§1.2 把 P12–P13 标为 Fabric 的 {@code —}，
     * 那是<b>按平台</b>的观测结论；骨干是共享索引，不能被任一平台的缺失削掉。
     */
    public static LifecycleGraph canonical() {
        return CanonicalHolder.INSTANCE;
    }

    /** 以硬边与可重复标记构造图；不做校验，循环等缺陷由 {@link #validate()} 报告。 */
    public static LifecycleGraph of(List<Edge> edges, List<RepeatMarker> repeatMarkers) {
        Objects.requireNonNull(edges, "edges");
        Objects.requireNonNull(repeatMarkers, "repeatMarkers");
        return new LifecycleGraph(edges, repeatMarkers);
    }

    /** 只给硬边，无可重复标记。 */
    public static LifecycleGraph of(List<Edge> edges) {
        return of(edges, List.of());
    }

    /** 便捷重载，便于测试里直接列出少量边。 */
    public static LifecycleGraph of(Edge... edges) {
        return of(List.of(edges));
    }

    /** 全部硬边，按登记顺序。 */
    public List<Edge> edges() {
        return edges;
    }

    /** 全部可重复子图标记。 */
    public List<RepeatMarker> repeatMarkers() {
        return repeatMarkers;
    }

    /** 图的节点集合：全部规范节点，外加被边引用的非规范节点（例如 UNMAPPED）。 */
    public Set<LifecycleNode> nodes() {
        return nodes;
    }

    /** 硬边条数。 */
    public int edgeCount() {
        return edges.size();
    }

    /** 直接后继（只含硬边）。 */
    public Set<LifecycleNode> successors(LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        return successors.get(node);
    }

    /** 直接前驱（只含硬边）。 */
    public Set<LifecycleNode> predecessors(LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        return predecessors.get(node);
    }

    /** 该节点是否带可重复标记（P16 运行事件子图、P17 reload 子图）。 */
    public boolean isReentrant(LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        return repeatMarker(node).isPresent();
    }

    /** 可重复标记，若该节点不可重复则为空。 */
    public Optional<RepeatMarker> repeatMarker(LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        for (RepeatMarker marker : repeatMarkers) {
            if (marker.node() == node) {
                return Optional.of(marker);
            }
        }
        return Optional.empty();
    }

    /**
     * 确定性拓扑序：Kahn 算法 + 按 {@link LifecycleNode#ordinal()} 的稳定优先级。
     *
     * <p>规范骨干是一条链（P18 需要同时等 P16 与 P17），因此规范图的拓扑序唯一，
     * 等于 P00…P19。若图中存在环，环上的节点无法出队，<b>会被省略</b>而不是抛异常：
     * 缺陷由 {@link #validate()} 报告，本方法保持可用于诊断。
     */
    public List<LifecycleNode> topologicalOrder() {
        Map<LifecycleNode, Integer> indegree = new EnumMap<>(LifecycleNode.class);
        for (LifecycleNode node : nodes) {
            indegree.put(node, 0);
        }
        for (LifecycleNode node : nodes) {
            for (LifecycleNode next : successors.get(node)) {
                if (nodes.contains(next)) {
                    indegree.merge(next, 1, Integer::sum);
                }
            }
        }
        PriorityQueue<LifecycleNode> ready = new PriorityQueue<>(Comparator.comparingInt((LifecycleNode node) -> node.ordinal()));
        for (LifecycleNode node : nodes) {
            if (indegree.get(node) == 0) {
                ready.add(node);
            }
        }
        List<LifecycleNode> order = new ArrayList<>(nodes.size());
        while (!ready.isEmpty()) {
            LifecycleNode node = ready.poll();
            order.add(node);
            for (LifecycleNode next : successors.get(node)) {
                if (nodes.contains(next) && indegree.merge(next, -1, Integer::sum) == 0) {
                    ready.add(next);
                }
            }
        }
        return List.copyOf(order);
    }

    /**
     * {@code a} 是否必须早于 {@code b}，即沿硬边从 {@code a} 可达 {@code b}。
     *
     * <p>可重复标记的返回边不计入：否则 P16 与 P17 会互相可达，
     * “先后”概念本身就会被运行期循环消解。{@code isBefore(a, a)} 恒为 {@code false}。
     */
    public boolean isBefore(LifecycleNode a, LifecycleNode b) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        return isReachable(a, b);
    }

    /** 沿硬边从 {@code from} 到 {@code to} 是否可达（{@code from == to} 视为不可达）。 */
    public boolean isReachable(LifecycleNode from, LifecycleNode to) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (!nodes.contains(from) || !nodes.contains(to)) {
            return false;
        }
        Set<LifecycleNode> visited = EnumSet.noneOf(LifecycleNode.class);
        Deque<LifecycleNode> queue = new ArrayDeque<>();
        visited.add(from);
        queue.add(from);
        while (!queue.isEmpty()) {
            LifecycleNode current = queue.poll();
            for (LifecycleNode next : successors.get(current)) {
                if (next == to) {
                    return true;
                }
                if (nodes.contains(next) && visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return false;
    }

    /**
     * 人类可读的问题清单；为空表示图通过校验。
     *
     * <p>至少检测：自环、长度≥2 的环、以及涉及 {@link LifecycleNode#UNMAPPED}
     * 一类非规范节点的边（UNMAPPED 是“尚未归位”的显式标记，不得当作真实阶段参与顺序推断）。
     * 另外校验可重复标记本身是否指向规范节点、返回点与节点之间是否有硬边关系。
     */
    public List<String> validate() {
        List<String> problems = new ArrayList<>();
        for (Edge edge : edges) {
            if (!edge.from().isCanonical() || !edge.to().isCanonical()) {
                problems.add("边涉及非规范节点（" + LifecycleNode.UNMAPPED
                        + " 不是真实阶段，禁止参与顺序推断）: " + edge.from() + " -> " + edge.to());
            }
        }
        for (Edge edge : edges) {
            if (edge.from() == edge.to()) {
                problems.add("自环（节点指向自身，图因此不是 DAG）: " + edge.from() + " -> " + edge.to());
            }
        }
        problems.addAll(detectCycles());
        problems.addAll(validateRepeatMarkers());
        return List.copyOf(problems);
    }

    private List<String> detectCycles() {
        List<String> problems = new ArrayList<>();
        Map<LifecycleNode, Integer> state = new EnumMap<>(LifecycleNode.class);
        for (LifecycleNode node : nodes) {
            state.put(node, 0);
        }
        Deque<LifecycleNode> stack = new ArrayDeque<>();
        Set<String> reported = new LinkedHashSet<>();
        for (LifecycleNode root : LifecycleNode.values()) {
            if (nodes.contains(root) && state.get(root) == 0) {
                collectCycles(root, state, stack, reported, problems);
            }
        }
        return problems;
    }

    private void collectCycles(LifecycleNode node, Map<LifecycleNode, Integer> state,
            Deque<LifecycleNode> stack, Set<String> reported, List<String> problems) {
        state.put(node, 1);
        stack.addLast(node);
        for (LifecycleNode next : successors.get(node)) {
            if (!nodes.contains(next) || next == node) {
                continue;
            }
            int nextState = state.get(next);
            if (nextState == 1) {
                StringBuilder path = new StringBuilder();
                boolean inCycle = false;
                for (LifecycleNode onStack : stack) {
                    if (onStack == next) {
                        inCycle = true;
                    }
                    if (inCycle) {
                        path.append(onStack).append(" -> ");
                    }
                }
                path.append(next);
                String cycle = path.toString();
                if (reported.add(cycle)) {
                    problems.add("循环依赖（图不是 DAG）: " + cycle);
                }
            } else if (nextState == 0) {
                collectCycles(next, state, stack, reported, problems);
            }
        }
        stack.removeLast();
        state.put(node, 2);
    }

    private List<String> validateRepeatMarkers() {
        List<String> problems = new ArrayList<>();
        for (RepeatMarker marker : repeatMarkers) {
            if (!marker.node().isCanonical() || !marker.returnsTo().isCanonical()) {
                problems.add("可重复标记涉及非规范节点: " + marker.node() + " -> " + marker.returnsTo());
                continue;
            }
            if (marker.selfRepeat()) {
                continue;
            }
            if (!isReachable(marker.returnsTo(), marker.node()) && !isReachable(marker.node(), marker.returnsTo())) {
                problems.add("可重复标记的返回点与节点之间没有任何硬边可达关系: "
                        + marker.node() + " <-> " + marker.returnsTo());
            }
        }
        return problems;
    }

    @Override
    public String toString() {
        return "LifecycleGraph{nodes=" + nodes.size() + ", edges=" + edges.size()
                + ", repeatMarkers=" + repeatMarkers.size() + "}";
    }

    /** 惰性持有者，避免静态初始化顺序问题。 */
    private static final class CanonicalHolder {
        private static final LifecycleGraph INSTANCE =
                new LifecycleGraph(backbone(), canonicalRepeatMarkers());

        private CanonicalHolder() {
        }

        /** §1 的骨干箭头序列。 */
        private static List<Edge> backbone() {
            List<Edge> result = new ArrayList<>();
            LifecycleNode[] chain = {
                LifecycleNode.P00, LifecycleNode.P01, LifecycleNode.P02, LifecycleNode.P03,
                LifecycleNode.P04, LifecycleNode.P05, LifecycleNode.P06, LifecycleNode.P07,
                LifecycleNode.P08, LifecycleNode.P09, LifecycleNode.P10, LifecycleNode.P11,
                LifecycleNode.P12, LifecycleNode.P13, LifecycleNode.P14, LifecycleNode.P15,
                LifecycleNode.P16
            };
            for (int i = 0; i + 1 < chain.length; i++) {
                result.add(new Edge(chain[i], chain[i + 1]));
            }
            // 运行期分支：P16 可进入 reload 子图 P17；两条路径都通向停机 P18。
            result.add(new Edge(LifecycleNode.P16, LifecycleNode.P17));
            result.add(new Edge(LifecycleNode.P16, LifecycleNode.P18));
            result.add(new Edge(LifecycleNode.P17, LifecycleNode.P18));
            result.add(new Edge(LifecycleNode.P18, LifecycleNode.P19));
            return List.copyOf(result);
        }

        /** §1 的 ↻ / ↔：运行事件子图自重复，reload 子图返回运行期。 */
        private static List<RepeatMarker> canonicalRepeatMarkers() {
            return List.of(
                new RepeatMarker(LifecycleNode.P16, LifecycleNode.P16,
                    "P16 是运行事件子图（tick、世界/实体、玩法、命令、网络、渲染），按需且循环触发；"
                        + "自重复用标记表达，不写成硬自环。"),
                new RepeatMarker(LifecycleNode.P17, LifecycleNode.P16,
                    "P17 是运行期可反复进入的 reload/保存/同步子图：它由 P16 分支进入，完成后回到运行期。"
                        + "返回边若写成硬边会让 P16⇄P17 互达并破坏无环性，因此只作为标记记录。"));
        }
    }
}
