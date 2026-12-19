package dev.forbric.dependency;

import dev.forbric.core.Framework;

/**
 * 依赖种类在不同平台上的**严重度策略**。
 *
 * <p>统一层把 Fabric 的 {@code depends/recommends/suggests/conflicts/breaks} 与 FML 的
 * {@code required/optional/incompatible/discouraged} 收敛成 {@code DependencyKind}，
 * 但收敛后两家对同一情形的处置**并不相同**，不能再用一个默认值抹平。已核实的差异：
 *
 * <ul>
 *   <li><b>可选依赖存在但版本不符</b>：
 *     FML 11.0.16 {@code ModSorter.verifyDependencyVersions} 把它计入 {@code missingVersions}
 *     （第 304-306 行的过滤条件是 {@code REQUIRED || (containsKey && OPTIONAL)}），
 *     而 {@code sort()} 第 88 行只要 {@code versionResolution} 非空就中止加载并以
 *     "Unsupported installed optional dependencies" 记 ERROR。
 *     Fabric 侧只有 {@code DEPENDS} 是硬约束，可选不满足不阻塞加载。</li>
 *   <li><b>依赖是否适用当前端</b>：FML 有 {@code side=} 字段并按
 *     {@code ModVersion.getSide().isCorrectSide()} 过滤（第 299 行）；
 *     Fabric 的 {@code fabric.mod.json} 没有该字段，只有整模组级的 {@code environment}。</li>
 * </ul>
 */
public final class DependencyKindPolicy {

    private DependencyKindPolicy() {
    }

    /** 可选依赖"存在但版本不符"是否阻塞加载。 */
    public static boolean optionalVersionMismatchBlocks(Framework framework) {
        return framework == Framework.FORGE || framework == Framework.NEOFORGE;
    }

    /** 该框架使用哪种版本范围语法。 */
    public static RangeSyntax rangeSyntax(Framework framework) {
        if (framework == null) {
            return RangeSyntax.AUTO;
        }
        return switch (framework) {
            case FORGE, NEOFORGE -> RangeSyntax.MAVEN;
            case FABRIC_LOADER, FABRIC_API -> RangeSyntax.FABRIC;
            case SHARED -> RangeSyntax.AUTO;
        };
    }
}
