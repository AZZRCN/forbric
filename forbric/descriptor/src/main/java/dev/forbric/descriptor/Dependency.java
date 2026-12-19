package dev.forbric.descriptor;

import dev.forbric.core.Side;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条已声明的模组依赖，框架中立。
 *
 * @param modId                  被依赖模组的 id
 * @param kind                   统一后的 {@link DependencyKind}
 * @param declaredAs             原始声明关键字（{@code depends}/{@code recommends}/{@code suggests}/
 *                               {@code conflicts}/{@code breaks}/{@code required}/{@code optional}/
 *                               {@code incompatible}/{@code discouraged}/{@code mandatory}），
 *                               用于在统一层丢失粒度时回溯
 * @param versionRange           版本范围原文；未声明时为空串（不得伪造 {@code "*"} 之类的等价物）。
 *                               当元数据声明的是<b>范围数组</b>时，这里放第一个可选范围，
 *                               完整集合见 {@link #versionRangeAlternatives()}
 * @param ordering               排序提示，默认 {@link OrderingHint#NONE}；无法识别为
 *                               {@link OrderingHint#UNKNOWN}
 * @param side                   该依赖生效的端；Fabric 侧无此字段，为 {@link Side#UNKNOWN}
 * @param versionRangeAlternatives 版本范围的<b>析取（OR）集合</b>，按声明顺序。Fabric 的
 *                               {@code fabric.mod.json} 允许把版本范围写成字符串数组，语义是
 *                               "任一元素满足即可"（iris 的 {@code "sodium": ["0.9.x"]} 就是这种形状）。
 *                               单值声明（字符串）时为单元素列表；数组声明时保留全部元素。
 *                               空列表表示"没有取值的范围信息"（此时 {@link #versionRange()} 亦为空）。
 *                               <p>不在模型里把数组压成的 {@code "a || b"} 之类私有语法——那种编码
 *                               既不是 Fabric 也不是 Maven 语法，会把 Forbric 的约定泄漏进共享模型。
 * @param reason                 声明方给出的原因文本（Fabric 的
 *                               {@code {"depends": {"x": ...}}} 之外的 discouraged 说明，
 *                               形如 {@code {"discouraged": {"x": {"version": "...", "reason": "..."}}}}；
 *                               FML 的 {@code ModVersion.getReason()}）。未声明时为空串。
 */
public record Dependency(
        String modId,
        DependencyKind kind,
        String declaredAs,
        String versionRange,
        OrderingHint ordering,
        Side side,
        List<String> versionRangeAlternatives,
        String reason) {

    public Dependency {
        modId = modId == null ? "" : modId;
        kind = kind == null ? DependencyKind.UNKNOWN : kind;
        declaredAs = declaredAs == null ? "" : declaredAs;
        versionRange = versionRange == null ? "" : versionRange;
        ordering = ordering == null ? OrderingHint.UNKNOWN : ordering;
        side = side == null ? Side.UNKNOWN : side;
        reason = reason == null ? "" : reason;
        if (versionRangeAlternatives == null) {
            versionRangeAlternatives = versionRange.isEmpty() ? List.of() : List.of(versionRange);
        } else {
            List<String> cleaned = new ArrayList<>(versionRangeAlternatives.size());
            for (String alternative : versionRangeAlternatives) {
                if (alternative != null && !alternative.isEmpty()) {
                    cleaned.add(alternative);
                }
            }
            versionRangeAlternatives = List.copyOf(cleaned);
        }
    }

    /**
     * 六参数构造：向后兼容旧调用点（没有范围析取集合与 reason 信息）。
     *
     * <p>此时析取集合由 {@link #versionRange()} 推导（空串 → 空列表，否则单元素列表）。
     */
    public Dependency(String modId, DependencyKind kind, String declaredAs, String versionRange,
                      OrderingHint ordering, Side side) {
        this(modId, kind, declaredAs, versionRange, ordering, side, null, "");
    }

    /** 便捷：构造一条 Fabric 侧依赖（无 ordering / side 信息）。 */
    public static Dependency fabric(String modId, DependencyKind kind, String containerKey, String versionRange) {
        return new Dependency(modId, kind, containerKey, versionRange, OrderingHint.NONE, Side.UNKNOWN);
    }

    /** 便捷：构造一条带范围析取集合的 Fabric 侧依赖。 */
    public static Dependency fabric(String modId, DependencyKind kind, String containerKey,
                                    List<String> versionRangeAlternatives) {
        return fabric(modId, kind, containerKey, versionRangeAlternatives, "");
    }

    /** 便捷：构造一条带范围析取集合与原因文本的 Fabric 侧依赖。 */
    public static Dependency fabric(String modId, DependencyKind kind, String containerKey,
                                    List<String> versionRangeAlternatives, String reason) {
        List<String> alternatives = versionRangeAlternatives == null ? List.of() : versionRangeAlternatives;
        String primary = alternatives.isEmpty() ? "" : alternatives.get(0);
        return new Dependency(modId, kind, containerKey, primary, OrderingHint.NONE, Side.UNKNOWN,
                alternatives, reason);
    }

    /**
     * 范围析取集合（OR 语义），永远不会是 null，且不含空串。
     *
     * <p>单值声明（字符串形式）时是单元素列表，与 {@link #versionRange()} 一致；
     * 元数据写的是数组时保留全部元素。空列表表示"没有取值的范围信息"。
     *
     * <p>这就是 record 组件 {@code versionRangeAlternatives} 的访问器——不在模型里
     * 保留 {@code "a || b"} 之类私有编码，是因为那种编码既不是 Fabric 也不是 Maven 语法，
     * 会把 Forbric 的约定泄漏进共享模型。
     */
    public List<String> declaredRanges() {
        return versionRangeAlternatives;
    }

    /** 是否属于求解器不能降级处理的硬约束。 */
    public boolean isHardConstraint() {
        return kind.isHardConstraint();
    }
}
