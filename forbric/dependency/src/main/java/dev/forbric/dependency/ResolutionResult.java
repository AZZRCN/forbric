package dev.forbric.dependency;

import dev.forbric.core.Framework;
import dev.forbric.core.Side;
import dev.forbric.descriptor.UnifiedModDescriptor;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次依赖求解的完整结果。
 *
 * <p>结果永远是**结构化**的：即使存在 ERROR，也会返回已经能排出的顺序与全部落位，
 * 而不是抛异常。这样 CLI 与自检可以一次性看到所有问题（与
 * {@code descriptor.ModMetadataScanner} "单文件失败不中断整次扫描" 的原则一致）。
 *
 * @param framework  本次求解使用的框架（决定范围语法与稳定排序的破平局键）
 * @param side       目标端
 * @param ordered    已纳入并按拓扑序排好的模组（不修改输入对象本身）
 * @param placements 每个输入模组一条落位记录，顺序与输入一致
 * @param problems   全部问题（已按 ERROR→WARN→INFO、主体、字段稳定排序）
 */
public record ResolutionResult(
        Framework framework,
        Side side,
        List<UnifiedModDescriptor> ordered,
        List<Placement> placements,
        List<Problem> problems) {

    public ResolutionResult {
        framework = framework == null ? Framework.SHARED : framework;
        side = side == null ? Side.UNKNOWN : side;
        ordered = List.copyOf(ordered);
        placements = List.copyOf(placements);
        problems = List.copyOf(problems);
    }

    /** 指定级别的问题。 */
    public List<Problem> problemsOf(Severity severity) {
        List<Problem> out = new ArrayList<>();
        for (Problem problem : problems) {
            if (problem.severity() == severity) {
                out.add(problem);
            }
        }
        return List.copyOf(out);
    }

    public int count(Severity severity) {
        return problemsOf(severity).size();
    }

    public boolean hasErrors() {
        return count(Severity.ERROR) > 0;
    }

    /** 是否可安全加载（无 ERROR）。 */
    public boolean ok() {
        return !hasErrors();
    }

    /** 纳入求解的模组数。 */
    public int includedCount() {
        int n = 0;
        for (Placement placement : placements) {
            if (placement.included()) {
                n++;
            }
        }
        return n;
    }

    /** 被端侧筛选或元数据缺陷排除的模组数。 */
    public int excludedCount() {
        return placements.size() - includedCount();
    }

    /** 按 id 取落位。 */
    public java.util.Optional<Placement> placementOf(String modId) {
        for (Placement placement : placements) {
            if (placement.modId().equals(modId)) {
                return java.util.Optional.of(placement);
            }
        }
        return java.util.Optional.empty();
    }

    /** 一行汇总，供 CLI 与自检直接打印。 */
    public String summary() {
        return "framework=" + framework + " side=" + side
                + " mods=" + placements.size()
                + " included=" + includedCount()
                + " ordered=" + ordered.size()
                + " excluded=" + excludedCount()
                + " errors=" + count(Severity.ERROR)
                + " warnings=" + count(Severity.WARN)
                + " infos=" + count(Severity.INFO)
                + " gate=" + (ok() ? "PASS" : "FAIL");
    }

    @Override
    public String toString() {
        return "ResolutionResult{" + summary() + "}";
    }
}
