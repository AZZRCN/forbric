package dev.forbric.records;

/**
 * 校验问题的严重级别。
 *
 * <p>规则来源：基线文档 §3.1「状态和证据规则」与 §1.3「生命周期映射规则」。
 * 只有 {@link #ERROR} 阻塞实现门槛（见 {@link RecordValidator#passesGate}）：
 * 基线 §5 的完成门槛要求“源码锚点已登记、三方状态已标注、side/thread/repeatability 已填写”，
 * 任何一条不成立时该记录都不得进入融合实现。
 */
public enum Severity {

    /** 数据不可采信，必须修复；阻塞 gate。 */
    ERROR,

    /** 数据可采信但刻画不全或证据路径无法核实；不阻塞 gate，需人工确认。 */
    WARN,

    /** 统计性信息，不构成缺陷。 */
    INFO;

    /** 该级别是否阻塞实现门槛。 */
    public boolean blocksGate() {
        return this == ERROR;
    }
}
