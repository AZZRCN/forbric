package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.Side;
import java.util.Objects;

/**
 * 追踪中的一条记录：<b>实际跑过的一次钩子调用</b>。
 *
 * <h2>与运行期探针的可比性</h2>
 *
 * <p>{@code dev.forbric.runtime.ProbeObservation} 逐字段对应探针输出行：
 * {@code seq}（探针自增序号，代表观测先后而非时间戳）、{@code event}（事件名）、
 * {@code thread}（线程名，用于判断是否真的并行）、{@code micros}/{@code millis}（时间）、
 * {@code detail}。本记录刻意按同一概念建模，并补上静态侧才知道的两维：
 * <ul>
 *   <li>{@link #framework()} —— 哪家适配器；</li>
 *   <li>{@link #node()} —— 规范生命周期节点 P00–P19；</li>
 *   <li>{@link #side()} —— 本次分发声明的端别。</li>
 * </ul>
 *
 * <p>比对通道是 {@link #comparisonKey()}：静态侧的 {@code hookId} 就是运行期侧的
 * {@code event} 名。{@link #nanos()} 是“耗时”而不是“时刻”，因此<b>只</b>出现在
 * 带计时的渲染里，绝不进入 {@link FusionTrace#render()} / {@link FusionTrace#renderComparisonForm()}
 * 的稳定文本——否则文本每次运行都不同，无法做 diff。
 *
 * @param seq       单调递增序号，从 1 开始，代表分发顺序（对应探针的 {@code seq}）
 * @param framework 所属平台
 * @param node      规范生命周期节点
 * @param hookId    钩子稳定标识（对应探针的 {@code event}）
 * @param thread    执行线程名（对应探针的 {@code thread}）
 * @param side      本次分发声明的端别
 * @param nanos     本次调用的实际耗时（纳秒，{@code System.nanoTime()} 差值）
 */
public record TraceEntry(
        int seq,
        Framework framework,
        LifecycleNode node,
        String hookId,
        String thread,
        Side side,
        long nanos) {

    /** 紧凑构造器：拒绝无法参与比对的残缺记录。 */
    public TraceEntry {
        if (seq < 1) {
            throw new IllegalArgumentException("追踪序号必须从 1 开始，实际=" + seq
                    + "（与探针 seq 语义对齐）");
        }
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(side, "side");
        if (!node.isCanonical()) {
            throw new IllegalArgumentException("追踪记录不得指向非规范节点: " + node
                    + "（" + LifecycleNode.UNMAPPED + " 是待办标记，不是真实阶段）");
        }
        if (hookId == null || hookId.isBlank()) {
            throw new IllegalArgumentException("追踪记录必须有钩子标识（对应运行期探针的 event）");
        }
        if (thread == null || thread.isBlank()) {
            throw new IllegalArgumentException("追踪记录必须有线程名（对应运行期探针的 thread）: " + hookId);
        }
        if (nanos < 0) {
            throw new IllegalArgumentException("耗时不能为负: " + nanos);
        }
    }

    /**
     * 与运行期探针比对时使用的键：{@code 平台|节点|钩子标识|端别|线程}。
     *
     * <p>与 {@link #render()} 同构，但不含序号与耗时，因此静态追踪与运行期追踪可以逐行 diff。
     */
    public String comparisonKey() {
        return framework + "|" + node + "|" + hookId + "|" + side + "|" + thread;
    }

    /** 稳定文本行（不含耗时，见类文档）。 */
    public String render() {
        return seq + " " + comparisonKey();
    }

    /** 带耗时的调试文本行；<b>不</b>稳定，不得用于 diff。 */
    public String renderWithTiming() {
        return render() + " nanos=" + nanos;
    }

    @Override
    public String toString() {
        return render();
    }
}
