package dev.forbric.adapter;

/**
 * 一条融合追踪的来源：静态分发，还是真实运行期观测。
 *
 * <p>之所以在追踪上保留这个字段：本项目后续要把适配器的静态分发结果与
 * {@code dev.forbric.runtime} 解析出的运行期观测（{@code ProbeObservation}）做比对，
 * 比对双方必须能自证来源。静态追踪与运行期追踪<b>直接可比</b>的前提是
 * 逐条记录使用同一套可比字段（框架、节点、钩子标识、线程、端别），
 * 见 {@link TraceEntry#comparisonKey()} 与 {@link FusionTrace#renderComparisonForm()}。
 */
public enum TraceMode {

    /** 由适配器静态分发产生：证明“按规范应当发生什么”。 */
    STATIC,
    /** 由真实运行期探针产生：证明“实际发生了什么”。 */
    RUNTIME
}
