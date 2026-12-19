package dev.forbric.core;

/**
 * 回调可被触发的次数模型。
 *
 * <p>资源重载、世界/区块/实体加载与 tick 都是运行期重复回调，
 * 不能与一次性启动阶段混为一类。
 */
public enum Repeatability {
    /** 生命周期内恰好一次。 */
    ONCE,
    /** 可重复触发，次数不定（通用兜底）。 */
    REPEATABLE,
    /** 每个世界/存档一次。 */
    PER_WORLD,
    /** 每次资源或数据包重载一次。 */
    PER_RELOAD,
    /** 每个游戏 tick 一次。 */
    PER_TICK,
    UNKNOWN
}
