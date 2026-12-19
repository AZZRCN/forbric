package dev.forbric.adapter;

import java.util.List;

/**
 * 把 {@link FusionTrace} 渲染成稳定、可 diff 的文本。
 *
 * <h2>为什么渲染是“稳定”的</h2>
 *
 * <p>稳定意味着：同一组钩子、同一平台、同一端别，重复分发的文本形式逐字节一致。
 * 为此渲染器<b>只</b>使用确定值：序号、平台、节点、钩子标识、端别、线程名。
 * 以下内容一律不进入稳定形式：
 * <ul>
 *   <li>耗时（{@link TraceEntry#nanos()}）—— 每次运行都不同，只在
 *       {@link #renderWithTiming(FusionTrace)} 里出现；</li>
 *   <li>时间戳、{@code System.identityHashCode}、对象哈希 —— 同上；</li>
 *   <li>平台相关的换行差异 —— 统一使用 {@code \n}。</li>
 * </ul>
 *
 * <p>行格式刻意用 {@code |} 分隔而不是对齐宽度，因为“固定分隔符”在字典序与 diff 下都稳定，
 * 而填充宽度会随最大宽度变化。渲染以一个尾部换行结束，便于把多次分发的文本直接拼接比较。
 */
public final class FusionTraceRenderer {

    /** 稳定形式的表头。 */
    private static final String HEADER = "seq|framework|node|hookId|side|thread";

    private FusionTraceRenderer() {
    }

    /** 稳定形式：表头 + 每条记录。 */
    public static String render(FusionTrace trace) {
        if (trace == null) {
            throw new IllegalArgumentException("trace 不能为 null");
        }
        StringBuilder text = new StringBuilder();
        text.append(HEADER).append('\n');
        for (TraceEntry entry : trace.entries()) {
            text.append(entry.render()).append('\n');
        }
        return text.toString();
    }

    /**
     * 比对形式：表头 + 每条记录的 {@link TraceEntry#comparisonKey()}。
     *
     * <p>去掉序号后的形式，用来把静态分发追踪与运行期探针追踪放在同一坐标系里逐行 diff：
     * 两侧的钩子标识都对应探针的 {@code event}，线程名对应 {@code thread}。
     */
    public static String renderComparisonForm(FusionTrace trace) {
        if (trace == null) {
            throw new IllegalArgumentException("trace 不能为 null");
        }
        StringBuilder text = new StringBuilder();
        text.append("framework|node|hookId|side|thread").append('\n');
        for (TraceEntry entry : trace.entries()) {
            text.append(entry.comparisonKey()).append('\n');
        }
        return text.toString();
    }

    /** 带耗时的调试形式；显式声明为不稳定。 */
    public static String renderWithTiming(FusionTrace trace) {
        if (trace == null) {
            throw new IllegalArgumentException("trace 不能为 null");
        }
        StringBuilder text = new StringBuilder();
        text.append(HEADER).append("|nanos").append('\n');
        for (TraceEntry entry : trace.entries()) {
            text.append(entry.renderWithTiming()).append('\n');
        }
        return text.toString();
    }

    /** 多段文本的稳定拼接，便于把多个平台的追踪并排比较。 */
    public static String concat(List<String> rendered) {
        if (rendered == null) {
            throw new IllegalArgumentException("rendered 不能为 null");
        }
        StringBuilder text = new StringBuilder();
        for (String part : rendered) {
            text.append(part);
        }
        return text.toString();
    }
}
