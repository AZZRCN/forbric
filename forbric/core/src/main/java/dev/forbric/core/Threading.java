package dev.forbric.core;

/**
 * 回调或事件的执行线程语义。
 *
 * <p>FML 的 setup 事件是并行分发的，Fabric 的 entrypoint 按存储顺序在调用方线程执行；
 * 二者名字相近但线程语义不同，必须分别记录。
 */
public enum Threading {
    /** 游戏主线程。 */
    MAIN,
    /** 框架并行执行器；可能与主线程并发，禁止直接操作游戏状态。 */
    PARALLEL,
    /** 异步执行，不保证与主线程的先后。 */
    ASYNC,
    /** 调用方线程，框架不做线程调度保证。 */
    CALLER,
    UNKNOWN
}
