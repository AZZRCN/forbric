package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.Side;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 一次分发的完整追踪：按发生顺序排列的 {@link TraceEntry}，外加本次分发的元信息。
 *
 * <h2>字段选择</h2>
 *
 * <p>逐条记录携带：平台、规范节点、钩子标识、线程名、端别、单调序号与耗时（见 {@link TraceEntry}）。
 * 这正是后续与 {@code dev.forbric.runtime} 的真实探针观测做直接比对所需要的最小集合：
 * 静态侧回答“按规范应当发生什么”，运行期侧回答“实际发生了什么”，
 * 两侧用 {@link #renderComparisonForm()} 输出同一格式后逐行 diff 即可。
 *
 * <h2>稳定文本形式</h2>
 *
 * <p>{@link #render()} 不含任何随运行变化的值（无耗时、无时间戳、无线程 id、
 * 无哈希、无 {@code System.identityHashCode}），因此同一分发重复渲染逐字节一致。
 * 若在毫秒内重复运行，文件级 diff 也是空。耗时只在 {@link #renderWithTiming()} 中出现。
 *
 * @param entries 追踪记录，按发生顺序
 * @param framework 本次分发的平台；空追踪时为 {@code null}
 * @param side      本次分发的端别；空追踪时为 {@code null}
 * @param mode      追踪来源（静态分发 / 运行期观测）
 */
public record FusionTrace(
        List<TraceEntry> entries,
        Framework framework,
        Side side,
        TraceMode mode) {

    /** 紧凑构造器：null 归一化为空追踪。 */
    public FusionTrace {
        entries = entries == null ? List.of() : List.copyOf(entries);
        mode = Objects.requireNonNullElse(mode, TraceMode.STATIC);
    }

    /** 空追踪。 */
    public static FusionTrace empty() {
        return new FusionTrace(List.of(), null, null, TraceMode.STATIC);
    }

    /** 从记录列表构造，并从记录推导平台与端别；空列表得到空追踪。 */
    public static FusionTrace of(List<TraceEntry> entries, TraceMode mode) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) {
            return new FusionTrace(List.of(), null, null, mode);
        }
        TraceEntry first = entries.get(0);
        return new FusionTrace(entries, first.framework(), first.side(), mode);
    }

    /** 条目数。 */
    public int size() {
        return entries.size();
    }

    /** 是否没有任何钩子运行。 */
    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** 按钩子标识查找第一条记录。 */
    public Optional<TraceEntry> firstOf(String hookId) {
        Objects.requireNonNull(hookId, "hookId");
        for (TraceEntry entry : entries) {
            if (entry.hookId().equals(hookId)) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    /** 记录中出现的钩子标识，按发生顺序，重复出现保留。 */
    public List<String> hookIds() {
        List<String> result = new ArrayList<>(entries.size());
        for (TraceEntry entry : entries) {
            result.add(entry.hookId());
        }
        return List.copyOf(result);
    }

    /** 记录中出现的规范节点，按发生顺序，重复出现保留。 */
    public List<LifecycleNode> nodes() {
        List<LifecycleNode> result = new ArrayList<>(entries.size());
        for (TraceEntry entry : entries) {
            result.add(entry.node());
        }
        return List.copyOf(result);
    }

    /** 记录中出现的线程名集合，按首次出现顺序。 */
    public Set<String> threads() {
        Set<String> result = new LinkedHashSet<>();
        for (TraceEntry entry : entries) {
            result.add(entry.thread());
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * 不变量校验；返回问题清单，为空表示追踪自洽。
     *
     * <p>检查项：序号严格递增且从 1 开始、平台与端别在整条追踪内保持一致、
     * 线程名非空、耗时非负。这些是“静态追踪与运行期追踪可逐行比对”的前提。
     */
    public List<String> validate() {
        List<String> problems = new ArrayList<>();
        int expected = 1;
        for (TraceEntry entry : entries) {
            if (entry.seq() != expected) {
                problems.add("序号不单调：期望 " + expected + "，实际 " + entry.seq()
                        + "（钩子 " + entry.hookId() + "）");
            }
            expected = entry.seq() + 1;
            if (framework != null && entry.framework() != framework) {
                problems.add("条目平台与追踪平台不一致：" + entry.framework() + " vs " + framework);
            }
            if (side != null && entry.side() != side) {
                problems.add("条目端别与追踪端别不一致：" + entry.side() + " vs " + side);
            }
            if (entry.thread().isBlank()) {
                problems.add("条目缺少线程名：" + entry.hookId());
            }
            if (entry.nanos() < 0) {
                problems.add("条目耗时为负：" + entry.hookId());
            }
        }
        return List.copyOf(problems);
    }

    /** 校验不变量，违反即抛异常（供分发器在返回前自证）。 */
    public void requireConsistent() {
        List<String> problems = validate();
        if (!problems.isEmpty()) {
            throw new IllegalStateException("追踪不自洽：" + String.join("；", problems));
        }
    }

    /**
     * 稳定、可 diff 的文本形式。
     *
     * <p>输出不含耗时，因此重复运行逐字节一致；末尾换行由渲染器统一给出。
     */
    public String render() {
        return FusionTraceRenderer.render(this);
    }

    /** 只含比对键的稳定文本形式，用于与运行期探针追踪逐行 diff。 */
    public String renderComparisonForm() {
        return FusionTraceRenderer.renderComparisonForm(this);
    }

    /** 带耗时的调试文本形式；每次运行都可能不同，不得用于 diff。 */
    public String renderWithTiming() {
        return FusionTraceRenderer.renderWithTiming(this);
    }

    @Override
    public String toString() {
        return "FusionTrace{" + entries.size() + " entries, " + framework + ", " + side + ", " + mode + "}";
    }
}
