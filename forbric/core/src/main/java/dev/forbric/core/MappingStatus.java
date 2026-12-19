package dev.forbric.core;

/**
 * 单个符号相对某个规范生命周期节点的映射状态。
 *
 * <p><b>空白不代表兼容。</b> 每条记录必须显式取下面五个值之一；
 * {@link #UNKNOWN} 与 {@link #APPROX} 都不得被当作等价实现的前提。
 */
public enum MappingStatus {
    /** 平台公开 API 直接提供目标语义，并有源码证据。 */
    NATIVE,
    /** 存在近似时点或能力，但顺序、线程、对象状态或失败语义不同。 */
    APPROX,
    /** 融合层定义的事件或阶段；必须声明触发条件、依赖节点与重复/失败行为。 */
    SYNTHETIC,
    /** 平台明确没有该能力，或能力冲突到不能安全模拟。 */
    UNSUPPORTED,
    /** 资料不足；在补齐证据前禁止作为实现前提。 */
    UNKNOWN;

    /** 是否允许直接据此编写融合实现。 */
    public boolean usableForImplementation() {
        return this == NATIVE || this == SYNTHETIC;
    }

    /** 是否必须在适配器中显式暴露差异（而不是静默透传）。 */
    public boolean requiresExplicitDivergence() {
        return this == APPROX || this == UNKNOWN;
    }
}
