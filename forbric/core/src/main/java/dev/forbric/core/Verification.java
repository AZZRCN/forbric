package dev.forbric.core;

/**
 * 一条记录已经达到的验证层级。
 *
 * <p>层级从弱到强为 {@link #STATIC} → {@link #UNIT} → {@link #BYTECODE}
 * → {@link #LAUNCH} → {@link #RUNTIME}。节点完成门槛要求至少登记当前层级，
 * 不允许把静态分析写成运行验证。
 */
public enum Verification {
    /** 仅静态阅读源码，未执行任何代码。 */
    STATIC,
    /** 通过单元测试验证记录模型/索引器行为，未涉及 Minecraft。 */
    UNIT,
    /** 观测字节码或类转换结果。 */
    BYTECODE,
    /** 实际启动到 mod 加载阶段并记录顺序与线程。 */
    LAUNCH,
    /** 完整运行期行为验证（含 reload、世界、停机）。 */
    RUNTIME,
    /** 尚未做任何验证。 */
    UNVERIFIED
}
