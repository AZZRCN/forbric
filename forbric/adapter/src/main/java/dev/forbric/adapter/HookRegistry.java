package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleCatalog;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Side;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 钩子注册表：把 {@link LifecycleHook} 按平台收进来，并在<b>注册当时</b>执行全部硬规则。
 *
 * <p>注册是适配器与融合核心之间唯一的契约边界，因此每一条规则都在这里集中执行，
 * 且每条拒绝消息都点名它违反的规范条目（见 {@link #register(LifecycleHook)}）。
 *
 * <h2>为什么“宁可拒绝也不放行”</h2>
 *
 * <p>基线 §1.3 第 1 条禁止把 {@code UNMAPPED} 当真实阶段；§3.1 规定 {@code UNKNOWN}
 * 在补齐证据前禁止作为实现前提、{@code UNSUPPORTED} 是“明确没有或不能安全模拟”；
 * §5 第 5 条把可实现的形态限定为 {@code native} 与经明确设计的 {@code synthetic}。
 * 任何一条被违反的注册都意味着后续顺序分析会在错误前提上运行，
 * 而这种错误不会自己暴露——所以必须在注册期抛异常。
 *
 * <p>实例不可变（注册后钩子列表不可删除、不可替换），线程安全仅限“注册完成后只读”。
 */
public final class HookRegistry {

    private final List<LifecycleHook> hooks = new ArrayList<>();
    private final Set<String> ids = new LinkedHashSet<>();
    private final Map<LifecycleNode, List<LifecycleHook>> byNode = new LinkedHashMap<>();
    private final Set<Framework> frameworks = new LinkedHashSet<>();

    private HookRegistry() {
    }

    /** 建立空注册表。 */
    public static HookRegistry create() {
        return new HookRegistry();
    }

    // ------------------------------------------------------------------
    // 规则（可独立调用，以便诊断“为什么被拒绝”）
    // ------------------------------------------------------------------

    /**
     * 规则 R1/R2：节点必须是真实规范节点，且状态必须可实现。
     *
     * <p>规范引用：§1.3 第 1 条（{@code UNMAPPED} 不是真实阶段）；
     * §5 第 5 条与 §3.1（只实现 {@code native} 与经明确设计的 {@code synthetic}；
     * {@code unknown} 禁止作为实现前提）。
     */
    public static void requireImplementableNode(LifecycleNode node, MappingStatus status, String hookId) {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(status, "status");
        if (!node.isCanonical()) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hookId + "：节点是 " + node
                    + "（UNMAPPED 是“尚未归位”的显式待办标记，不是真实阶段）"
                    + "，规范 §1.3 第 1 条禁止把 UNMAPPED 当作阶段参与顺序推断");
        }
        if (!status.usableForImplementation()) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hookId + "：映射状态是 " + status
                    + "（只有 NATIVE 与经明确设计的 SYNTHETIC 允许被实现）"
                    + "，规范 §5 第 5 条要求只实现 native 与经明确设计的 synthetic；"
                    + "§3.1 规定 unknown 在补齐证据前禁止作为实现前提");
        }
    }

    /** 规则 R3：框架必须真的观测到该节点。规范引用：§1.1 各家顺序表、§1.2 的 {@code —} 单元格。 */
    public static void requireObserved(Framework framework, LifecycleNode node, String hookId) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(node, "node");
        if (!LifecycleCatalog.observes(framework, node)) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hookId + "：框架 " + framework
                    + " 并不观测节点 " + node + "（观测顺序=" + LifecycleCatalog.distinctOrder(framework) + "）"
                    + "，规范 §1.1/§1.2 记录了该节点在此平台没有原生等价阶段");
        }
    }

    /** 规则 R3 的变体：只用平台与节点判断，不带钩子上下文。 */
    public static boolean observes(Framework framework, LifecycleNode node) {
        return LifecycleCatalog.observes(framework, node);
    }

    // ------------------------------------------------------------------
    // 注册
    // ------------------------------------------------------------------

    /**
     * 注册一个钩子。
     *
     * <p>拒绝（抛 {@link IllegalArgumentException}）的情形与依据：
     * <ol>
     *   <li>节点为 {@code UNMAPPED} 或非规范 —— §1.3 第 1 条；</li>
     *   <li>状态为 {@code UNSUPPORTED} 或 {@code UNKNOWN}（{@code APPROX} 亦然）—— §5 第 5 条、§3.1；</li>
     *   <li>框架未观测该节点 —— §1.1/§1.2；</li>
     *   <li>端别未声明（{@code UNKNOWN}）—— §3 登记格式要求 side 可判定；</li>
     *   <li>同一 (framework, node) 上 id 已被占用 —— 追踪标识必须唯一，否则无法与探针 event 对齐。</li>
     * </ol>
     *
     * <p>重复注册的判定是“同一框架 + 同一节点 + 同一 id”（即“同一钩子身份”），
     * 与 {@link LifecycleHook} 的对象相等性无关：重新构造一个内容相同的钩子也算重复。
     *
     * @return 传入的钩子本身，便于链式书写
     */
    public LifecycleHook register(LifecycleHook hook) {
        Objects.requireNonNull(hook, "hook");
        String id = hook.id();
        requireImplementableNode(hook.node(), hook.status(), id);
        requireObserved(hook.framework(), hook.node(), id);
        if (hook.side() == Side.UNKNOWN) {
            throw new IllegalArgumentException("拒绝注册钩子 " + id
                    + "：端别必须是可判定值（ANY/COMMON/CLIENT/DEDICATED_SERVER/INTEGRATED_SERVER）"
                    + "，UNKNOWN 无法做端侧过滤，规范 §3 登记格式要求 side 可判定");
        }
        String identity = identity(hook.framework(), hook.node(), id);
        if (ids.contains(identity)) {
            throw new IllegalStateException("拒绝重复注册：钩子身份 " + identity
                    + " 已存在（同一框架 + 同一节点 + 同一 id 只允许注册一次，"
                    + "否则追踪无法与运行期探针唯一的 event 名对齐）");
        }
        ids.add(identity);
        hooks.add(hook);
        byNode.computeIfAbsent(hook.node(), key -> new ArrayList<>()).add(hook);
        frameworks.add(hook.framework());
        return hook;
    }

    /** 注册多个钩子，逐个执行同一套规则。 */
    public void registerAll(List<LifecycleHook> toRegister) {
        Objects.requireNonNull(toRegister, "toRegister");
        for (LifecycleHook hook : toRegister) {
            register(hook);
        }
    }

    /** 钩子身份：{@code framework/node/id}。 */
    public static String identity(Framework framework, LifecycleNode node, String id) {
        return framework + "/" + node + "/" + id;
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /** 全部已注册钩子，按注册顺序。 */
    public List<LifecycleHook> hooks() {
        return Collections.unmodifiableList(hooks);
    }

    /** 已注册钩子数。 */
    public int size() {
        return hooks.size();
    }

    /** 是否为空。 */
    public boolean isEmpty() {
        return hooks.isEmpty();
    }

    /** 某平台的全部钩子，按注册顺序。 */
    public List<LifecycleHook> hooksOf(Framework framework) {
        Objects.requireNonNull(framework, "framework");
        List<LifecycleHook> result = new ArrayList<>();
        for (LifecycleHook hook : hooks) {
            if (hook.framework() == framework) {
                result.add(hook);
            }
        }
        return List.copyOf(result);
    }

    /** 某节点上的全部钩子，按注册顺序。 */
    public List<LifecycleHook> hooksOfNode(LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        return List.copyOf(byNode.getOrDefault(node, List.of()));
    }

    /** 已注册钩子覆盖的框架集合，按首次出现顺序。 */
    public Set<Framework> frameworks() {
        return Collections.unmodifiableSet(frameworks);
    }

    /** 是否存在给定身份的钩子。 */
    public boolean contains(Framework framework, LifecycleNode node, String id) {
        Objects.requireNonNull(id, "id");
        return ids.contains(identity(framework, node, id));
    }

    /**
     * 按平台观测顺序排列的“已注册节点”序列。
     *
     * <p>这正是 {@link LifecycleDispatcher} 的分发骨架：取
     * {@link LifecycleCatalog#distinctOrder(Framework)} 再滤掉没有任何已注册钩子的节点。
     * 骨架来自平台登记表而不是硬编码常量，因此顺序永远等于框架“实际观测到”的顺序。
     */
    public List<LifecycleNode> dispatchOrder(Framework framework) {
        Objects.requireNonNull(framework, "framework");
        List<LifecycleNode> result = new ArrayList<>();
        for (LifecycleNode node : LifecycleCatalog.distinctOrder(framework)) {
            if (!byNode.getOrDefault(node, List.of()).isEmpty()) {
                result.add(node);
            }
        }
        return List.copyOf(result);
    }

    @Override
    public String toString() {
        return "HookRegistry{hooks=" + hooks.size() + ", frameworks=" + frameworks + "}";
    }
}
