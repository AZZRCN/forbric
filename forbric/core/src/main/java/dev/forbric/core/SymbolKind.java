package dev.forbric.core;

/**
 * 被登记符号的语言级类型。
 *
 * <p>这四类边界必须在索引阶段就分开，否则“所有接口”会被误读成只统计
 * {@code interface} 关键字。注解、事件类与回调函数式接口各自都是独立扩展面。
 */
public enum SymbolKind {
    /** Java {@code interface}，包括函数式回调接口之外的抽象契约。 */
    INTERFACE,
    /** Java 注解类型（{@code @interface}）。 */
    ANNOTATION,
    /** 普通类、抽象类或 record，作为公开 API 载体。 */
    CLASS,
    /** 事件类型（可被 post/dispatch 的对象）。 */
    EVENT,
    /** 事件或原语的回调函数式接口（Fabric {@code Event<T>} 的 T 参数一类）。 */
    CALLBACK,
    /** 模组入口点契约（例如 ModInitializer、PreLaunchEntrypoint）。 */
    ENTRYPOINT,
    /** 服务提供者接口，属于加载器/工具扩展面而非普通模组作者 API。 */
    SPI,
    /** 元数据载体（mods.toml / fabric.mod.json 的模型类型）。 */
    METADATA
}
