package dev.forbric.adapter;

import dev.forbric.core.Capability;
import dev.forbric.core.CapabilityKind;
import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleCatalog;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Side;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 每平台适配器必须提供的契约。
 *
 * <p>这是框架中立层与平台适配器之间唯一的接口面。适配器实现方只被要求回答四件事：
 * <ol>
 *   <li>{@link #framework()} —— 你是谁；</li>
 *   <li>{@link #bindings()} —— 每类 {@link CapabilityKind} 你<b>实际如何提供</b>
 *       （{@code NATIVE} / {@code SYNTHETIC} / {@code ABSENT}，见 {@link CapabilityBinding}）；</li>
 *   <li>{@link #register(LifecycleHook)} —— 把回调挂到你真正观测到的节点上；</li>
 *   <li>{@link #observedNodes()} —— 你实际观测到的节点（默认从能力登记表推导，可覆写）。</li>
 * </ol>
 *
 * <p>分发与顺序由 {@link LifecycleDispatcher} + {@link HookRegistry} +
 * {@link LifecycleCatalog} 负责，{@link #registerHooks()} 只是把“这个适配器想挂哪些钩子”
 * 集中在一处，便于按平台替换实现。
 *
 * <h2>为什么 {@link #bindings()} 是强制项</h2>
 *
 * <p>基线 §5 第 5 条要求“只实现 native 和经明确设计的 synthetic；approx 必须显式暴露差异；
 * unsupported/unknown 不得偷偷降级”。如果适配器可以隐式省略能力，缺省就会变成“未声明＝没意见”，
 * 正是规范禁止的静默降级。因此绑定表必须逐项显式给出，缺席也要写成 {@code ABSENT} 并附理由，
 * 由 {@link CapabilityBinding#validateAll(Framework, List)} 在构造期强制校验。
 */
public interface PlatformAdapter {

    /** 本适配器所属平台。 */
    Framework framework();

    /**
     * 本适配器的能力绑定表。
     *
     * <p>实现方应调用 {@link CapabilityBinding#validateAll(Framework, List)} 构造返回的映射，
     * 从而在适配器构造期就把“不被能力登记表允许的绑定形态”挡掉。
     *
     * <p>返回 {@code null} 或包含 {@code null} 值会被 {@link #validate()} 判为违规。
     */
    Map<CapabilityKind, CapabilityBinding> bindings();

    /** 钩子注册表；分发器从中取得该平台的钩子。 */
    HookRegistry registry();

    /**
     * 把本适配器的钩子挂到注册表上。
     *
     * <p>调用时机由融合核心决定（注册阶段一次性执行），适配器不得在此执行平台初始化逻辑：
     * 这里只做“声明”，实际执行发生在 {@link LifecycleDispatcher#dispatch(Framework, Side)}。
     */
    default void registerHooks() {
        // 默认不注册任何钩子。
    }

    /**
     * 挂载一个钩子。
     *
     * <p>在委派给 {@link HookRegistry#register(LifecycleHook)} 之前，本方法额外执行三项
     * “适配器级”校验，因为这些规则同时牵涉绑定表与该钩子，注册表本身看不到：
     * <ol>
     *   <li>钩子的 {@link LifecycleHook#framework()} 必须等于 {@link #framework()}；
     *       否则一个适配器就能往别的平台表里塞钩子，追踪会归属错误；</li>
     *   <li>钩子的映射状态必须与 {@link #bindings()} 中声明的形态一致（NATIVE/SYNTHETIC）；
     *       这是把“代码真正实现了什么”与“能力登记表声称了什么”绑在一起；</li>
     *   <li>{@link Framework#SHARED} 只允许 {@code SYNTHETIC}：共享层是合成能力的提供者，
     *       原生能力属于具体上游平台（见 {@link BindingSource}）。</li>
     * </ol>
     *
     * @return 传入的钩子本身
     */
    default LifecycleHook register(LifecycleHook hook) {
        Objects.requireNonNull(hook, "hook");
        if (hook.framework() != framework()) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hook.id() + "：钩子声明平台 "
                    + hook.framework() + "，但本适配器是 " + framework()
                    + "（同一钩子不得跨平台登记，否则追踪与能力绑定会指向错误的平台）");
        }
        if (hook.framework() == Framework.SHARED && hook.status() != MappingStatus.SYNTHETIC) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hook.id() + "：平台是 SHARED，"
                    + "但状态是 " + hook.status() + "（共享层只能合成能力，其状态必须是 SYNTHETIC）");
        }
        CapabilityBinding declared = bindings() == null
                ? null : bindings().get(bindingKindFor(hook));
        if (declared != null && declared.implemented() && declared.binding().status() != hook.status()) {
            throw new IllegalArgumentException("拒绝注册钩子 " + hook.id() + "：状态 " + hook.status()
                    + " 与能力绑定声明的 " + declared.binding() + "（"
                    + declared.kind() + "）不一致；"
                    + "代码实际实现的形态必须与能力登记表一致（基线 §5 第 5 条）");
        }
        return registry().register(hook);
    }

    /**
     * 钩子应计入哪一类能力。
     *
     * <p>{@link LifecycleHook} 本身不携带 {@link CapabilityKind}：钩子绑定的是节点，
     * 而能力是“入口/时机/线程/side”等维度的集合（基线 §5 第 3 条）。
     * 默认把全部钩子归入 {@link CapabilityKind#LIFECYCLE_HOOK}（加载器生命周期钩子），
     * 需要更细粒度绑定的适配器可以覆写本方法。
     */
    default CapabilityKind bindingKindFor(LifecycleHook hook) {
        Objects.requireNonNull(hook, "hook");
        return CapabilityKind.LIFECYCLE_HOOK;
    }

    /**
     * 本适配器可提供（{@code NATIVE} 或 {@code SYNTHETIC}）的能力类别。
     *
     * <p>“可 source 的 kind 集合”完全由 {@link #bindings()} 得出，不额外维护一份清单，
     * 避免两份真相不一致。
     */
    default Set<CapabilityKind> providedKinds() {
        Set<CapabilityKind> result = EnumSet.noneOf(CapabilityKind.class);
        for (Map.Entry<CapabilityKind, CapabilityBinding> entry : bindings().entrySet()) {
            if (entry.getValue().implemented()) {
                result.add(entry.getKey());
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /** 本适配器明确声明缺席的能力类别。 */
    default List<CapabilityKind> absentKinds() {
        return CapabilityBinding.absentKinds(bindings());
    }

    /**
     * 本适配器实际观测到的生命周期节点。
     *
     * <p>默认从 {@link LifecycleCatalog#observed(Framework)} 推导，并在有钩子注册时
     * 并入钩子节点（能力登记表可能尚未覆盖某个已实现节点）。顺序取平台登记顺序
     * （{@link LifecycleCatalog#distinctOrder(Framework)}），绝不使用枚举声明顺序——
     * 枚举顺序是共享索引，不是任何一家的真实执行顺序（§1.1）。
     */
    default List<LifecycleNode> observedNodes() {
        Set<LifecycleNode> observed = EnumSet.noneOf(LifecycleNode.class);
        observed.addAll(LifecycleCatalog.observed(framework()));
        for (LifecycleHook hook : registry().hooksOf(framework())) {
            observed.add(hook.node());
        }
        List<LifecycleNode> result = new ArrayList<>();
        for (LifecycleNode node : LifecycleCatalog.distinctOrder(framework())) {
            if (observed.contains(node)) {
                result.add(node);
            }
        }
        return List.copyOf(result);
    }

    /** 本适配器挂载的钩子数（全部端别）。 */
    default int hookCount() {
        return registry().hooksOf(framework()).size();
    }

    /** 该能力类别的绑定，若未声明则为空。 */
    default Optional<CapabilityBinding> bindingOf(CapabilityKind kind) {
        Objects.requireNonNull(kind, "kind");
        return Optional.ofNullable(bindings().get(kind));
    }

    /** 该能力类别是否声明为可直接提供。 */
    default boolean provides(CapabilityKind kind) {
        return bindingOf(kind).map(CapabilityBinding::implemented).orElse(false);
    }

    /**
     * 自检：平台身份、绑定表与框架是否自洽。
     *
     * <p>检查项：平台不为 {@code null} 或 {@link Framework#SHARED}（共享层不是平台适配器）；
     * 能力登记表中存在对应的能力来源；每个绑定都通过
     * {@link CapabilityBinding#requireBindable(Framework, CapabilityBinding)}。
     */
    default void validate() {
        Framework self = framework();
        if (self == null) {
            throw new IllegalStateException("适配器必须声明 framework()");
        }
        if (self == Framework.SHARED) {
            throw new IllegalStateException("SHARED 不是平台适配器：融合层的合成能力由共享层提供，"
                    + "不得伪装成某个平台的适配器");
        }
        Map<CapabilityKind, CapabilityBinding> declared = bindings();
        if (declared == null || declared.isEmpty()) {
            throw new IllegalStateException("适配器 " + self + " 必须显式给出能力绑定表"
                    + "（缺席能力也要写成 ABSENT 并说明理由，禁止静默降级；基线 §5 第 5 条）");
        }
        for (Map.Entry<CapabilityKind, CapabilityBinding> entry : declared.entrySet()) {
            if (entry.getValue() == null) {
                throw new IllegalStateException("适配器 " + self + " 的 " + entry.getKey()
                        + " 绑定为 null");
            }
            // 逐项确认能力登记表认识该 (平台, 能力)：登记表里没有的结论不能被适配器当成事实，
            // 否则“未登记”会被静默当成“已确认缺席/已确认原生”（§3.1：空白不代表不支持）。
            if (CapabilityBinding.declaredStatuses(self, entry.getKey()).isEmpty()) {
                throw new IllegalStateException("适配器 " + self + " 为 " + entry.getKey()
                        + " 声明了 " + entry.getValue().binding()
                        + "，但能力登记表里没有该 (平台, 能力) 的任何结论；"
                        + "不得用未登记状态充当实现依据（基线 §3.1：空白不代表不支持）");
            }
            CapabilityBinding.requireBindable(self, entry.getValue());
        }
        if (registry() == null) {
            throw new IllegalStateException("适配器 " + self + " 必须提供钩子注册表");
        }
    }

    /** 该节点的声明能力登记项，便于诊断。 */
    default Optional<Capability> declaredCapability(CapabilityKind kind) {
        Objects.requireNonNull(kind, "kind");
        return Capability.capabilityOf(framework(), kind);
    }

    /** 用给定绑定表建立一个最简适配器，便于测试与最小样例。 */
    static PlatformAdapter of(Framework framework, List<CapabilityBinding> bindings) {
        return of(framework, bindings, HookRegistry.create());
    }

    /**
     * 用给定绑定表与既有钩子注册表建立最简适配器。
     *
     * <p>供测试与最小样例使用；真实适配器应实现本接口以便携带平台上下文。
     */
    static PlatformAdapter of(Framework framework, List<CapabilityBinding> bindings,
            HookRegistry registry) {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(registry, "registry");
        Map<CapabilityKind, CapabilityBinding> validated =
                CapabilityBinding.validateAll(framework, bindings);
        return new PlatformAdapter() {
            @Override
            public Framework framework() {
                return framework;
            }

            @Override
            public Map<CapabilityKind, CapabilityBinding> bindings() {
                return validated;
            }

            @Override
            public HookRegistry registry() {
                return registry;
            }
        };
    }
}
