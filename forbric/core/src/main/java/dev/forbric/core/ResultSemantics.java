package dev.forbric.core;

/**
 * 回调的返回值/取消语义。
 *
 * <p>这是三家差异最容易被“统一监听器列表”抹掉的地方：
 * Forge 有可取消事件与结果值，NeoForge 有事件结果对象，
 * Fabric 多数回调为 {@code void}，只有少数带 {@code ActionResult} 一类返回值。
 */
public enum ResultSemantics {
    /** 无返回值，监听器不可影响流程。 */
    NONE,
    /** 返回布尔值，用于否决或短路。 */
    BOOLEAN,
    /** 返回结果对象（例如交互结果、tristate 结果）。 */
    RESULT_OBJECT,
    /** 通过修改事件对象字段影响流程。 */
    MUTATION,
    /** 通过抛出异常中止流程。 */
    EXCEPTION,
    UNKNOWN
}
