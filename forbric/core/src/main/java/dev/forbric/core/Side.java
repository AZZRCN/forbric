package dev.forbric.core;

/**
 * API 生效的运行端。
 *
 * <p>{@link #INTEGRATED_SERVER} 与 {@link #DEDICATED_SERVER} 必须分开：
 * 前者的服务器生命周期在客户端进程内运行，停止与退出语义不同。
 */
public enum Side {
    /** 客户端与服务端都可用。 */
    COMMON,
    CLIENT,
    DEDICATED_SERVER,
    /** 客户端进程内集成的服务器。 */
    INTEGRATED_SERVER,
    /** 与端别无关（例如纯元数据或构建期工具）。 */
    ANY,
    UNKNOWN
}
