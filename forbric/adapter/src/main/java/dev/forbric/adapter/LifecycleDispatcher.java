package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleCatalog;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.Ordering;
import dev.forbric.core.Side;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 生命周期分发器：按某个框架<b>实际观测到的</b>节点顺序执行已注册钩子。
 *
 * <h2>骨架来自登记表，不是常量</h2>
 *
 * <p>分发顺序取 {@link LifecycleCatalog#distinctOrder(Framework)}，再滤掉没有可运行钩子的节点。
 * 因此分发顺序恒等于该框架的观测顺序；两家顺序本就不同（§1.1、§1.2），
 * 分发器不会把它们拉平成同一条链。
 *
 * <h2>顺序约束</h2>
 *
 * <p>{@link Ordering} 的方向遵守其唯一权威读法：
 * {@code before} 是本钩子必须<b>早于</b>的节点（后继），{@code after} 是本钩子必须<b>晚于</b>的节点（前驱）。
 * 分发器把三类事实合成一张“谁必须先于谁”的约束图：
 * <ol>
 *   <li>节点骨架：若 A 在框架观测顺序中早于 B，则 A 上的钩子都先于 B 上的钩子；</li>
 *   <li>钩子声明的 {@code before}：本钩子先于目标节点上的全部钩子；</li>
 *   <li>钩子声明的 {@code after}：目标节点上的全部钩子先于本钩子。</li>
 * </ol>
 *
 * <p>约束图必须是 DAG。出现环时<b>不</b>做任何“尽力而为”的重排，
 * 而是抛 {@link OrderingConflictException} 并列出所有真正处于环上的钩子与冲突边——
 * 这正是“宁可失败也不静默重排”。
 *
 * <h2>端别过滤</h2>
 *
 * <p>只有 {@link Side#ANY}、{@link Side#COMMON} 与本次分发 {@code side} 相等的钩子会运行。
 * 被过滤掉的钩子完全不参与约束图：某端独有的顺序声明不该影响另一端的执行顺序；
 * 若一个 {@code before}/{@code after} 指向的节点在该端没有任何可运行钩子，该约束对该端为空约束。
 *
 * <h2>线程</h2>
 *
 * <p>一次 {@link #dispatch(Framework, Side)} 调用在<b>调用线程</b>上顺序执行全部钩子
 * （与平台登记中的 {@code threading} 语义无关：本层只负责顺序与追踪，
 * 平台内部的 parallel dispatch 属于适配器实现细节）。因此追踪里的线程名对整条分发一致。
 */
public final class LifecycleDispatcher {

    private final PlatformAdapter adapter;
    private final HookRegistry registry;

    private int lastSkipped;

    private LifecycleDispatcher(PlatformAdapter adapter) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        adapter.validate();
        this.registry = adapter.registry();
        adapter.registerHooks();
    }

    /** 建立分发器：校验适配器、执行 {@link PlatformAdapter#registerHooks()}、编译顺序约束。 */
    public static LifecycleDispatcher of(PlatformAdapter adapter) {
        return new LifecycleDispatcher(adapter);
    }

    /** 被分发的适配器。 */
    public PlatformAdapter adapter() {
        return adapter;
    }

    /** 钩子注册表。 */
    public HookRegistry registry() {
        return registry;
    }

    // ------------------------------------------------------------------
    // 分发
    // ------------------------------------------------------------------

    /**
     * 按平台观测顺序在指定端别上执行全部可运行钩子，并返回追踪。
     *
     * @throws OrderingConflictException 顺序约束无法满足时
     */
    public FusionTrace dispatch(Framework framework, Side side) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(side, "side");
        if (framework != adapter.framework()) {
            throw new IllegalArgumentException("分发平台 " + framework + " 不是本分发器适配器的平台 "
                    + adapter.framework() + "（适配器不得替别的平台分发，否则能力与追踪都会错位）");
        }
        if (side == Side.UNKNOWN) {
            throw new IllegalArgumentException("分发端别必须是可判定值（ANY/COMMON/CLIENT/"
                    + "DEDICATED_SERVER/INTEGRATED_SERVER），UNKNOWN 无法做端侧过滤");
        }
        if (LifecycleCatalog.distinctOrder(framework).isEmpty()) {
            throw new IllegalStateException("平台 " + framework + " 没有登记观测顺序，无法分发"
                    + "（SHARED 是融合层共享语义，不是平台；见基线 §1.1）");
        }

        List<LifecycleNode> skeleton = registry.dispatchOrder(framework);
        List<LifecycleHook> runnable = collectRunnable(skeleton, side);
        List<LifecycleHook> sequence = applyConstraints(framework, runnable);

        FusionContext.TraceCollector collector = new FusionContext.TraceCollector(framework);
        for (LifecycleHook hook : sequence) {
            FusionContext context = new FusionContext(framework, hook.node(), side, adapter, collector);
            hook.invoke(context);
        }
        lastSkipped = hooksOn(skeleton) - runnable.size();
        FusionTrace trace = collector.toTrace();
        trace.requireConsistent();
        return trace;
    }

    /** 某个节点骨架上已注册的钩子总数（含端别不匹配者）。 */
    private int hooksOn(List<LifecycleNode> skeleton) {
        int count = 0;
        for (LifecycleHook hook : registry.hooks()) {
            if (skeleton.contains(hook.node())) {
                count++;
            }
        }
        return count;
    }

    /**
     * 端别适用性：{@code ANY}/{@code COMMON} 通吃，其余必须与本次分发端别<b>相等</b>。
     *
     * <p>刻意不做 {@code CLIENT → INTEGRATED_SERVER} 之类的“聪明”推导：
     * {@link Side#INTEGRATED_SERVER} 与 {@link Side#DEDICATED_SERVER} 的停止与退出语义不同，
     * 语义上的包含关系属于平台适配器的职责，中立层不得替它决定。
     */
    public static boolean appliesTo(Side declared, Side dispatchSide) {
        Objects.requireNonNull(declared, "declared");
        Objects.requireNonNull(dispatchSide, "dispatchSide");
        if (declared == dispatchSide) {
            return true;
        }
        return declared == Side.ANY || declared == Side.COMMON;
    }

    /** 最近一次分发因端别过滤而跳过的钩子数。 */
    public int lastSkippedCount() {
        return lastSkipped;
    }

    // ------------------------------------------------------------------
    // 约束图
    // ------------------------------------------------------------------

    /**
     * 把本次真正运行的钩子编译成“谁先于谁”的约束图。
     *
     * <p>边方向的唯一读法（与 {@link Ordering} 一致）：图中 {@code X -> Y} 读作
     * “X 必须先于 Y”。
     *
     * <h2>为什么声明约束不得与节点骨架冲突</h2>
     *
     * <p>节点骨架（平台观测顺序）是<b>权威</b>顺序，由 {@link LifecycleCatalog} 登记：
     * 若 A 在该平台观测顺序里早于 B，则 A 上的钩子必然先于 B 上的钩子。
     * 因此一条声明只有两种可能：
     * <ul>
     *   <li><b>与骨架一致</b>（冗余）：例如 P14 上的钩子声明 {@code after(P08)}。
     *       这时<b>不加边</b>——骨架已经表达同一事实，重复加边只会让同一关系出现两次；</li>
     *   <li><b>与骨架相反</b>（矛盾）：例如 P08 上的钩子声明 {@code after(P14)}。
     *       这时照常加边，于是骨架边与声明边方向相反，形成真正的环，
     *       由 {@link #conflictReport} 报为 {@link OrderingConflictException}。</li>
     * </ul>
     *
     * <p>同节点上的钩子没有骨架顺序，声明是唯一定序依据；
     * 声明“先于/晚于自身节点”则写成自环，同样由环检测报为不可满足。
     */
    private static Map<String, Set<String>> buildConstraints(Framework framework,
            List<LifecycleHook> runnable, List<LifecycleHook> allRegistered) {
        // 先建齐全部顶点（只有本次运行的钩子），再收集边，最后一次性物化。
        Map<String, Set<String>> vertices = new LinkedHashMap<>();
        for (LifecycleHook hook : runnable) {
            vertices.put(hook.id(), new LinkedHashSet<>());
        }
        if (vertices.isEmpty()) {
            return Collections.unmodifiableMap(vertices);
        }
        List<String[]> pending = new ArrayList<>();
        // 1) 节点骨架：观测顺序里 A 早于 B，则 A 上的全部钩子先于 B 上的全部钩子。
        for (LifecycleHook before : allRegistered) {
            for (LifecycleHook after : allRegistered) {
                if (before != after && isNodeBefore(framework, before.node(), after.node())) {
                    pending.add(new String[] {before.id(), after.id()});
                }
            }
        }
        // 2) 钩子声明的 before / after（读法与 Ordering 一致）。
        for (LifecycleHook hook : allRegistered) {
            Ordering ordering = hook.ordering();
            // 声明指向自身节点：该节点“先于/晚于自己”永远无法满足，记为自环由环检测报出。
            if (ordering.before().contains(hook.node()) || ordering.after().contains(hook.node())) {
                pending.add(new String[] {hook.id(), hook.id()});
            }
            for (LifecycleHook other : allRegistered) {
                if (other == hook || other.node() == hook.node()) {
                    continue;
                }
                // 声明 before(N)：本钩子必须早于 N 上的钩子，即加边 本钩子 -> N 上的钩子。
                // 骨架已表达同一方向（本钩子所在节点早于 N）时冗余，不加边；否则加边，
                // 与骨架相反的方向会与骨架边一起成环，由环检测报为冲突。
                if (ordering.before().contains(other.node())
                        && !isNodeBefore(framework, hook.node(), other.node())) {
                    pending.add(new String[] {hook.id(), other.id()});
                }
                // 声明 after(N)：本钩子必须晚于 N 上的钩子，即加边 N 上的钩子 -> 本钩子。
                // 骨架已表达同一方向（N 早于本钩子所在节点）时冗余，不加边；否则加边。
                if (ordering.after().contains(other.node())
                        && !isNodeBefore(framework, other.node(), hook.node())) {
                    pending.add(new String[] {other.id(), hook.id()});
                }
            }
        }
        // 物化：两端都必须属于本次运行的顶点集合；自环总是保留（它是不可满足信号）。
        for (String[] edge : pending) {
            Set<String> targets = vertices.get(edge[0]);
            if (targets != null && (edge[0].equals(edge[1]) || vertices.containsKey(edge[1]))) {
                targets.add(edge[1]);
            }
        }
        Map<String, Set<String>> frozen = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : vertices.entrySet()) {
            frozen.put(entry.getKey(), Collections.unmodifiableSet(entry.getValue()));
        }
        return Collections.unmodifiableMap(frozen);
    }

    /** a 是否在框架观测顺序中早于 b（相等不算早于）。 */
    private static boolean isNodeBefore(Framework framework, LifecycleNode a, LifecycleNode b) {
        if (a == b) {
            return false;
        }
        List<LifecycleNode> order = LifecycleCatalog.distinctOrder(framework);
        int indexA = order.indexOf(a);
        int indexB = order.indexOf(b);
        return indexA >= 0 && indexB >= 0 && indexA < indexB;
    }

    /**
     * 取出本次端别下真正要运行的钩子，按节点骨架顺序排列。
     *
     * <p>端别不匹配的钩子完全不进入约束图：某端独有的顺序声明不该影响另一端的执行顺序；
     * 若一个 {@code before}/{@code after} 指向的节点在该端没有可运行钩子，该约束对该端为空约束。
     */
    private List<LifecycleHook> collectRunnable(List<LifecycleNode> skeleton, Side side) {
        List<LifecycleHook> all = registry.hooks();
        List<LifecycleHook> runnable = new ArrayList<>();
        for (LifecycleNode node : skeleton) {
            for (LifecycleHook hook : all) {
                if (hook.node() == node && appliesTo(hook.side(), side)) {
                    runnable.add(hook);
                }
            }
        }
        return runnable;
    }

    /**
     * 计算本次分发的最终钩子序列。
     *
     * <p>若约束图不是 DAG，说明钩子之间的先后声明互相矛盾（或与节点骨架冲突），此时抛
     * {@link OrderingConflictException} 并列出冲突钩子；绝不会“随便挑一个顺序”继续。
     */
    private List<LifecycleHook> applyConstraints(Framework framework, List<LifecycleHook> runnable) {
        Map<String, Set<String>> graph = buildConstraints(framework, runnable, registry.hooks());
        List<String> conflicts = conflictReport(graph, runnable);
        if (!conflicts.isEmpty()) {
            throw new OrderingConflictException(framework,
                    "顺序约束互相矛盾，无法满足：\n  " + String.join("\n  ", conflicts),
                    runnable, conflicts);
        }
        Map<String, LifecycleHook> byId = new LinkedHashMap<>();
        for (LifecycleHook hook : runnable) {
            byId.put(hook.id(), hook);
        }
        return topologicalOrder(graph, byId);
    }

    /**
     * 找出所有处于环上的钩子，并把冲突边渲染成人类可读的说明。
     *
     * @param graph 本次运行的约束图（顶点已限定为本次运行的钩子）
     * @param hooks 本次运行的钩子，用于渲染冲突说明时保持稳定顺序
     */
    private static List<String> conflictReport(Map<String, Set<String>> graph,
            List<LifecycleHook> hooks) {
        Set<String> cyclic = cyclicNodes(graph);
        if (cyclic.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (LifecycleHook hook : hooks) {
            if (!cyclic.contains(hook.id())) {
                continue;
            }
            for (String target : graph.getOrDefault(hook.id(), Set.of())) {
                if (cyclic.contains(target)) {
                    lines.add("冲突钩子：" + hook.id() + " 必须先于 " + target
                            + "，但二者互相可达（成环）");
                }
            }
            if (graph.getOrDefault(hook.id(), Set.of()).contains(hook.id())) {
                lines.add("冲突钩子：" + hook.id() + " 声明必须先于/晚于自身节点 " + hook.node()
                        + "，该约束永远无法满足");
            }
        }
        lines.add("环上钩子共 " + cyclic.size() + " 个：" + String.join(", ", cyclic));
        return List.copyOf(lines);
    }

    /** 处于某个环上的节点集合（自环也算）。 */
    private static Set<String> cyclicNodes(Map<String, Set<String>> graph) {
        Set<String> result = new LinkedHashSet<>();
        for (String start : graph.keySet()) {
            if (reachable(graph, start, start)) {
                result.add(start);
            }
        }
        return result;
    }

    /** 从 from 出发沿边能否到达 to（{@code from == to} 时要求至少一条出边回到自身）。 */
    private static boolean reachable(Map<String, Set<String>> graph, String from, String to) {
        Set<String> visited = new LinkedHashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (String next : graph.getOrDefault(from, Set.of())) {
            if (next.equals(to)) {
                return true;
            }
            if (visited.add(next)) {
                queue.add(next);
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String next : graph.getOrDefault(current, Set.of())) {
                if (next.equals(to)) {
                    return true;
                }
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return false;
    }

    /**
     * 稳定拓扑排序：Kahn 算法 + 以 (节点观测位置, 注册序号) 为优先级的稳定选择。
     *
     * <p>同样的钩子集合永远得到同样的顺序，因此追踪文本稳定可 diff。
     */
    private List<LifecycleHook> topologicalOrder(Map<String, Set<String>> graph,
            Map<String, LifecycleHook> byId) {
        Map<String, Integer> indegree = new LinkedHashMap<>();
        for (String id : graph.keySet()) {
            indegree.put(id, 0);
        }
        for (Map.Entry<String, Set<String>> entry : graph.entrySet()) {
            for (String target : entry.getValue()) {
                indegree.merge(target, 1, Integer::sum);
            }
        }
        Map<String, Integer> registrationIndex = registrationIndex(byId);
        Comparator<String> stable = Comparator
                .comparingInt((String id) -> nodePosition(byId.get(id)))
                .thenComparingInt(id -> registrationIndex.getOrDefault(id, Integer.MAX_VALUE))
                .thenComparing(Comparator.naturalOrder());
        PriorityQueue<String> ready = new PriorityQueue<>(stable);
        for (Map.Entry<String, Integer> entry : indegree.entrySet()) {
            if (entry.getValue() == 0) {
                ready.add(entry.getKey());
            }
        }
        List<LifecycleHook> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            order.add(byId.get(id));
            for (String target : graph.getOrDefault(id, Set.of())) {
                if (indegree.merge(target, -1, Integer::sum) == 0) {
                    ready.add(target);
                }
            }
        }
        if (order.size() != graph.size()) {
            throw new OrderingConflictException(adapter.framework(),
                    "拓扑排序无法覆盖全部钩子：已排 " + order.size() + " / 共 " + graph.size()
                        + "，说明约束图存在环", order, List.of());
        }
        return List.copyOf(order);
    }

    private Map<String, Integer> registrationIndex(Map<String, LifecycleHook> byId) {
        Map<String, Integer> result = new LinkedHashMap<>();
        List<LifecycleHook> all = registry.hooks();
        for (int i = 0; i < all.size(); i++) {
            result.put(all.get(i).id(), i);
        }
        return result;
    }

    /** 节点在平台观测顺序中的位置；不在顺序里则排到最后。 */
    private int nodePosition(LifecycleHook hook) {
        int position = LifecycleCatalog.distinctOrder(hook.framework()).indexOf(hook.node());
        return position < 0 ? Integer.MAX_VALUE : position;
    }

    /**
     * 独立复算一次顺序检查，返回问题清单（为空即通过）。
     *
     * <p>这是分发器之外的第二条通道：即使分发路径本身出错，也能用它证明
     * “返回的顺序确实满足全部顺序约束”。检查项：
     * <ol>
     *   <li>顺序中的钩子必须属于该平台且允许在本次端别运行；</li>
     *   <li>每条约束在顺序中都成立（前驱出现在后继之前）；</li>
     *   <li>顺序是按“节点分组”的：同一节点的钩子相邻，且节点分组顺序等于框架观测顺序。</li>
     * </ol>
     */
    public List<String> checkOrdering(Framework framework, Side side, List<LifecycleHook> sequence) {
        Objects.requireNonNull(sequence, "sequence");
        List<String> problems = new ArrayList<>();
        Map<String, Integer> actual = new LinkedHashMap<>();
        for (int i = 0; i < sequence.size(); i++) {
            LifecycleHook hook = sequence.get(i);
            Integer previous = actual.put(hook.id(), i);
            if (previous != null) {
                problems.add("顺序中钩子重复：" + hook.id());
            }
            if (hook.framework() != framework) {
                problems.add("顺序中的钩子平台错误：" + hook.id() + " 属于 " + hook.framework());
            }
            if (!appliesTo(hook.side(), side)) {
                problems.add("顺序中的钩子端别不允许在 " + side + " 运行：" + hook.id());
            }
        }
        Map<String, Set<String>> graph = buildConstraints(framework, sequence, registry.hooks());
        for (Map.Entry<String, Set<String>> entry : graph.entrySet()) {
            Integer from = actual.get(entry.getKey());
            for (String target : entry.getValue()) {
                Integer to = actual.get(target);
                if (from == null || to == null) {
                    continue;
                }
                if (from >= to) {
                    problems.add("顺序违反约束：" + entry.getKey() + " 必须先于 " + target);
                }
            }
        }
        List<LifecycleNode> expected = new ArrayList<>();
        for (LifecycleHook hook : sequence) {
            if (expected.isEmpty() || expected.get(expected.size() - 1) != hook.node()) {
                expected.add(hook.node());
            }
        }
        List<LifecycleNode> observation = new ArrayList<>();
        for (LifecycleNode node : registry.dispatchOrder(framework)) {
            if (expected.contains(node)) {
                observation.add(node);
            }
        }
        if (!expected.equals(observation)) {
            problems.add("节点分组顺序与框架观测顺序不一致：实际=" + expected + "，期望=" + observation);
        }
        return List.copyOf(problems);
    }

    /** 冲突详情携带的辅助入口：把钩子列表渲染成 id 列表。 */
    public static List<String> ids(List<LifecycleHook> hooks) {
        List<String> result = new ArrayList<>();
        for (LifecycleHook hook : hooks) {
            result.add(hook.id());
        }
        return List.copyOf(result);
    }

    /** 平台与钩子数的可读描述。 */
    @Override
    public String toString() {
        return "LifecycleDispatcher{" + adapter.framework() + ", hooks=" + registry.size() + "}";
    }

    /** 顺序约束无法满足时抛出的异常。 */
    public static final class OrderingConflictException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private final transient Framework framework;
        private final transient List<String> conflictingHookIds;
        private final transient List<String> details;

        OrderingConflictException(Framework framework, String message,
                List<LifecycleHook> hooks, List<String> details) {
            super(message);
            this.framework = framework;
            this.conflictingHookIds = List.copyOf(ids(hooks));
            this.details = List.copyOf(details);
        }

        /** 发生冲突的平台。 */
        public Framework framework() {
            return framework;
        }

        /** 本次分发的钩子 id（顺序即探测到的分发骨架顺序）。 */
        public List<String> conflictingHookIds() {
            return conflictingHookIds;
        }

        /** 冲突详情行。 */
        public List<String> details() {
            return details;
        }
    }
}
