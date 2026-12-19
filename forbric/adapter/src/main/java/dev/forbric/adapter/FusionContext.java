package dev.forbric.adapter;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.Side;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 单次钩子调用的上下文：当前节点、端别，以及一个发追踪条目的出口。
 *
 * <p>不可变。{@link #sink()} 是唯一的可变出口，因为“发追踪”本身是有副作用的操作；
 * 除此之外本记录不持有任何可被钩子改写、也不需要被钩子读取的状态——
 * 平台相关的上下文（事件对象、注册表、模组容器）属于各平台适配器自己的子类型，
 * 不在框架中立层出现（本模块不得导入任何 Minecraft 或加载器类型）。
 *
 * @param framework 本次分发所属平台
 * @param node      当前规范生命周期节点
 * @param side      本次分发声明的端别
 * @param adapter   产出本次分发的适配器
 * @param sink      追踪条目出口
 */
public record FusionContext(
        Framework framework,
        LifecycleNode node,
        Side side,
        PlatformAdapter adapter,
        FusionContext.FusionEventSink sink) {

    /** 紧凑构造器：全部字段必填，且节点必须是真实规范节点。 */
    public FusionContext {
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(adapter, "adapter");
        Objects.requireNonNull(sink, "sink");
        if (node == null || !node.isCanonical()) {
            throw new IllegalArgumentException("上下文节点必须是真实规范节点，实际=" + node
                    + "（" + LifecycleNode.UNMAPPED + " 是待办标记，不得当作阶段，见基线 §1.3 第 1 条）");
        }
    }

    /** 派生出换了端别的上下文（同平台、同节点、同适配器、同出口）。 */
    public FusionContext withSide(Side otherSide) {
        return new FusionContext(framework, node, otherSide, adapter, sink);
    }

    /**
     * 追踪条目出口。
     *
     * <p>钩子<b>不该</b>自己拼装 {@link TraceEntry}：序号与耗时只能在调用边界上产生，
     * 否则静态追踪与运行期追踪的序号语义会分叉。因此出口只接收“这一次调用发生了什么”。
     */
    public interface FusionEventSink {

        /**
         * 发射一条追踪记录。
         *
         * @param hookId    钩子稳定标识（对应运行期探针的 event）
         * @param node      本次调用所属规范节点
         * @param side      本次分发声明的端别
         * @param thread    执行线程名（对应运行期探针的 thread）
         * @param nanos     本次调用耗时；负数表示不可用，由实现方归一化为 0
         */
        void emit(String hookId, LifecycleNode node, Side side, String thread, long nanos);
    }

    /**
     * 顺序收集追踪条目的出口；每发射一条就分配单调序号（从 1 开始，对应探针的 {@code seq}）。
     *
     * <p>非线程安全：一条追踪对应一次分发、一个调用线程，这与探针的“自增序号”语义一致。
     */
    public static final class TraceCollector implements FusionEventSink {

        private final Framework framework;
        private final List<TraceEntry> entries = new ArrayList<>();

        /** 以平台建立收集器。 */
        public TraceCollector(Framework framework) {
            this.framework = Objects.requireNonNull(framework, "framework");
        }

        @Override
        public void emit(String hookId, LifecycleNode node, Side side, String thread, long nanos) {
            Objects.requireNonNull(side, "side");
            entries.add(new TraceEntry(entries.size() + 1, framework, node,
                    hookId, thread, side, Math.max(0L, nanos)));
        }

        /** 已收集的条目数。 */
        public int size() {
            return entries.size();
        }

        /** 生成静态追踪快照。 */
        public FusionTrace toTrace() {
            return FusionTrace.of(entries, TraceMode.STATIC);
        }
    }
}
