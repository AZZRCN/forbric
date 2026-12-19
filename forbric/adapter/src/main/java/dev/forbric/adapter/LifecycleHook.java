package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Ordering;
import dev.forbric.core.Side;
import java.util.Objects;

/**
 * 绑定到<b>恰好一个</b>规范生命周期节点的回调。
 *
 * <h2>五个身份字段的实际作用</h2>
 *
 * <ul>
 *   <li>{@link #framework()} —— 显式声明本回调属于哪家适配器。同一份 Java 代码可能在多家
 *       平台上按不同语义执行，隐藏这一维会让追踪无法比对；</li>
 *   <li>{@link #node()} —— 绑定节点。基线 §1.3 第 1 条：每个原生符号只绑定一个主要触发节点，
 *       可跨时段使用的能力另列标签，不在多个节点重复当成同一回调；</li>
 *   <li>{@link #status()} —— 映射状态。只有 {@link MappingStatus#NATIVE} 与经明确设计的
 *       {@link MappingStatus#SYNTHETIC} 允许被实现（基线 §5 第 5 条）；</li>
 *   <li>{@link #side()} —— 生效端。{@link Side#INTEGRATED_SERVER} 与
 *       {@link Side#DEDICATED_SERVER} 必须分开，前者在客户端进程内运行；</li>
 *   <li>{@link #id()} —— 稳定标识，也是与运行期探针比对时的 {@code event} 名。</li>
 * </ul>
 *
 * <h2>为什么构造期不做完整校验</h2>
 *
 * <p>“该节点是否非 {@code UNMAPPED}”“状态是否可实现”“框架是否观测该节点”“是否重复注册”
 * 都是<b>注册</b>这一动作的规则，统一由 {@link HookRegistry#register(LifecycleHook)} 执行，
 * 以便每条拒绝都指向明确的规则与规范条目。本类的构造器只拒绝“连字段都不成立”的
 * 输入（空 id、{@code null} 端别、{@code null} 节点），避免校验逻辑散落两处。
 *
 * <h2>调用的追踪语义</h2>
 *
 * <p>{@link #invoke(FusionContext)} 的默认实现用 {@code try/finally} 发射追踪条目：
 * 即使 {@link #body(FusionContext)} 抛异常，失败的那次调用也已经进入追踪，随后的节点不再运行。
 * 这样一条静态追踪既能证明“按规范应当发生什么”，也能证明“在哪一步停住了”。
 */
public abstract class LifecycleHook {

    private final String id;
    private final Framework framework;
    private final LifecycleNode node;
    private final MappingStatus status;
    private final Side side;
    private final Ordering ordering;

    /**
     * 构造器。
     *
     * @param id        稳定标识（对应运行期探针的 event 名），非空
     * @param framework 所属平台
     * @param node      绑定的规范生命周期节点
     * @param status    映射状态；可实现性由注册期校验
     * @param side      生效端
     * @param ordering  声明的局部先后约束；{@code null} 视作 {@link Ordering#unknown()}
     */
    protected LifecycleHook(String id, Framework framework, LifecycleNode node,
            MappingStatus status, Side side, Ordering ordering) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("钩子必须有非空 id：它是与运行期探针比对时的 event 名");
        }
        this.id = id;
        this.framework = Objects.requireNonNull(framework, "framework");
        this.node = Objects.requireNonNull(node, "node");
        this.status = Objects.requireNonNull(status, "status");
        this.side = Objects.requireNonNull(side, "side");
        this.ordering = ordering == null ? Ordering.unknown() : ordering;
    }

    /** 稳定标识；与运行期探针的 event 名对应。 */
    public final String id() {
        return id;
    }

    /** 所属平台。 */
    public final Framework framework() {
        return framework;
    }

    /** 绑定的规范生命周期节点。 */
    public final LifecycleNode node() {
        return node;
    }

    /** 映射状态。 */
    public final MappingStatus status() {
        return status;
    }

    /** 生效端。 */
    public final Side side() {
        return side;
    }

    /**
     * 声明的局部先后约束，方向遵守 {@link Ordering} 的唯一权威读法：
     * {@code before} 是本钩子必须<b>早于</b>的节点（后继），
     * {@code after} 是本钩子必须<b>晚于</b>的节点（前驱）。
     */
    public final Ordering ordering() {
        return ordering;
    }

    /**
     * 钩子本体。
     *
     * <p>实现方只写“这次调用做什么”，不要自己拼装追踪条目——
     * 序号与耗时只能在调用边界产生（见 {@link FusionContext.FusionEventSink}）。
     */
    protected abstract void body(FusionContext context);

    /** 执行本体并发射追踪条目；异常照原样传播。 */
    public final void invoke(FusionContext context) {
        Objects.requireNonNull(context, "context");
        long start = System.nanoTime();
        try {
            body(context);
        } finally {
            long elapsed = System.nanoTime() - start;
            context.sink().emit(id, node, context.side(), Thread.currentThread().getName(), elapsed);
        }
    }

    /**
     * 便捷工厂：用给定 {@link Runnable} 构造一个具名钩子，省去为每个探针写子类。
     *
     * <p>返回的匿名子类没有独立类名，因此不会给自检运行器引入新的可执行类名。
     * 需要携带平台上下文的真实适配器应继承本类并实现 {@link #body(FusionContext)}。
     */
    public static LifecycleHook named(String id, Framework framework, LifecycleNode node,
            MappingStatus status, Side side, Ordering ordering, Runnable action) {
        Objects.requireNonNull(action, "action");
        return new LifecycleHook(id, framework, node, status, side, ordering) {
            @Override
            protected void body(FusionContext context) {
                action.run();
            }
        };
    }

    /** 便捷工厂：无顺序约束的具名钩子。 */
    public static LifecycleHook named(String id, Framework framework, LifecycleNode node,
            MappingStatus status, Side side, Runnable action) {
        return named(id, framework, node, status, side, Ordering.unknown(), action);
    }

    @Override
    public String toString() {
        return "LifecycleHook{" + framework + "/" + node + "/" + id + " " + status + " " + side + "}";
    }
}
