package dev.forbric.core;

/**
 * 一条记录的证据强度。
 *
 * <p>{@link #SOURCE_INFERRED} 严禁写成源码事实；{@link #RUNTIME_REQUIRED}
 * 表示静态源码不足以定论，必须靠实际启动或字节码观测补齐。
 */
public enum Certainty {
    /** 源码或官方 artifact 直接证明。 */
    SOURCE_CONFIRMED,
    /** 由源码推断，尚未直接证明。 */
    SOURCE_INFERRED,
    /** 静态源码无法定论，必须运行时验证。 */
    RUNTIME_REQUIRED,
    /** 尚未验证；上游版本变更后相关记录应回到此状态。 */
    NOT_VERIFIED
}
