package dev.forbric.adapter;

import dev.forbric.core.Capability;
import dev.forbric.core.MappingStatus;
import java.util.Objects;
import java.util.Set;

/**
 * 适配器<b>实际上如何提供</b>某项能力：直接使用平台原生 API、由融合层合成，或明确缺席。
 *
 * <h2>为什么没有 {@code APPROX} / {@code UNKNOWN}</h2>
 *
 * <p>规范把映射状态分成五态（基线 §3.1），但适配器可实现的绑定只有两类：
 * <ul>
 *   <li>{@link dev.forbric.core.MappingStatus#NATIVE} —— 平台 API 直接存在并被直接使用；</li>
 *   <li>{@link dev.forbric.core.MappingStatus#SYNTHETIC} —— 融合层合成，且必须声明触发定义。</li>
 * </ul>
 *
 * <p>{@link MappingStatus#APPROX} 是“有近似物但顺序/线程/对象状态/失败语义不同”，
 * {@link MappingStatus#UNKNOWN} 是“资料不足，禁止作为实现前提”（基线 §3.1 与 §5 第 5 条）。
 * 二者都不是绑定形态，因此本类型<b>不</b>为它们设常量：把 approx 塞进绑定表等于
 * “静默降级”，正是规范禁止的行为。若某能力只有 approx 实现，
 * 适配器应如实登记为 {@link #ABSENT}，并在 {@link CapabilityBinding#symbol()} /
 * {@link CapabilityBinding#note()} 里说明缺口。
 *
 * <p>语义与 {@link MappingStatus#usableForImplementation()} 保持一致，
 * 但状态本身由 {@link MappingStatus} 判定，本类型只做一次显式映射。
 */
public enum BindingSource {

    /** 平台原生 API 存在且被直接使用。 */
    NATIVE(MappingStatus.NATIVE),
    /** 融合层合成该能力；必须声明触发条件、依赖节点与重复/失败行为（基线 §3.1）。 */
    SYNTHETIC(MappingStatus.SYNTHETIC),
    /** 该平台明确不提供该能力，且不合成。 */
    ABSENT(null);

    private final MappingStatus status;

    BindingSource(MappingStatus status) {
        this.status = status;
    }

    /**
     * 对应的映射状态；{@link #ABSENT} 没有对应状态（列为 {@code null}）。
     *
     * <p>之所以不为此新增枚举常量：五态是规范冻结的模型，适配器层不得扩展或改写它。
     */
    public MappingStatus status() {
        return status;
    }

    /** {@code status} 是否是适配器可以实际绑定的状态。 */
    public static boolean isBindable(MappingStatus status) {
        return status != null && status.usableForImplementation();
    }

    /**
     * 某个 {@link Capability} 登记项允许适配器声明哪些绑定形态。
     *
     * <p>这是 {@link Capability} / {@link CapabilityKind} 语法的<b>转发</b>，
     * 不是本层重新发明的规则表：判据只有
     * “{@code Capability.kind} 与 {@code framework} 是否匹配”加上
     * {@link MappingStatus#usableForImplementation()}。
     *
     * <p>返回空集表示该 (平台, 能力) 组合在能力登记表里没有任何可实现的实现形态
     * （例如登记状态是 {@code UNSUPPORTED} / {@code UNKNOWN}，或 Forge 之外根本没有登记）。
     */
    public static Set<BindingSource> bindableFor(Capability declared) {
        Objects.requireNonNull(declared, "declared");
        if (!declared.implementationReady()) {
            return Set.of();
        }
        return declared.status() == MappingStatus.NATIVE
                ? Set.of(NATIVE)
                : Set.of(SYNTHETIC);
    }
}
