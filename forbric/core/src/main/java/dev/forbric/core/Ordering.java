package dev.forbric.core;

import java.util.List;
import java.util.Objects;

/**
 * 一个符号或阶段的顺序约束。
 *
 * <p>刻意<b>不</b>提供“全局序号”：三家并不共享同一调度器，制造统一序号会把
 * 推断伪装成事实。只记录源码能证明的局部先后关系。
 *
 * <h2>方向约定（唯一权威读法）</h2>
 *
 * <p>两个列表都以<b>本记录的主体</b>为参照系，读作“本符号 is before / is after X”：
 * <ul>
 *   <li>{@code before}：本符号<b>必须早于</b>这些节点 → 列出的是本符号的<b>后继</b>。</li>
 *   <li>{@code after}：本符号<b>必须晚于</b>这些节点 → 列出的是本符号的<b>前驱</b>。</li>
 * </ul>
 *
 * <p>示例：主体为 {@code P05}，{@code before=[P06]}、{@code after=[P04]}，
 * 读作“P05 在 P06 之前、在 P04 之后”。
 *
 * <p>真实例子：NeoForge 的 {@code RegistrationEvents}（绑定 P11）在 common/sided
 * setup <b>之后</b>执行，因此应写 {@code after=[P09, P10]}。
 *
 * <p><b>历史说明：</b>本文件早期版本的 {@code @param} 注释与
 * {@link #before(LifecycleNode...)} / {@link #after(LifecycleNode...)} 工厂注释
 * 方向相反，属于契约缺陷；现已统一为上述读法（与工厂注释、与 {@code data/seed}
 * 数据集一致）。新增记录必须遵守该读法，否则顺序分析会静默反向。
 *
 * @param before 本符号<b>必须早于</b>的节点（后继）；空列表表示无已知约束
 * @param after  本符号<b>必须晚于</b>的节点（前驱）；空列表表示无已知约束
 * @param samePhaseParallel 同一阶段内是否与其他模组并行执行
 */
public record Ordering(
        List<LifecycleNode> before,
        List<LifecycleNode> after,
        TriState samePhaseParallel) {

    /** 紧凑构造器：做防御性拷贝并把 null 归一化。 */
    public Ordering {
        before = before == null ? List.of() : List.copyOf(before);
        after = after == null ? List.of() : List.copyOf(after);
        samePhaseParallel = Objects.requireNonNullElse(samePhaseParallel, TriState.UNKNOWN);
    }

    /** 无任何已知顺序约束，并行状态未知。 */
    public static Ordering unknown() {
        return new Ordering(List.of(), List.of(), TriState.UNKNOWN);
    }

    /** 只声明“早于哪些节点”。 */
    public static Ordering before(LifecycleNode... nodes) {
        return new Ordering(List.of(nodes), List.of(), TriState.UNKNOWN);
    }

    /** 只声明“晚于哪些节点”。 */
    public static Ordering after(LifecycleNode... nodes) {
        return new Ordering(List.of(), List.of(nodes), TriState.UNKNOWN);
    }

    /**
     * 判断本记录是否含有任何可用信息。
     *
     * <p>用于在生成索引时识别“完全未经分析”的条目。
     */
    public boolean hasAnyConstraint() {
        return !before.isEmpty() || !after.isEmpty() || samePhaseParallel != TriState.UNKNOWN;
    }
}
