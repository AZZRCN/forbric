package dev.forbric.descriptor;

import java.util.Locale;

/**
 * 依赖声明的排序提示。
 *
 * <p>FML 的 {@code ordering=} 字段只有 {@code NONE / BEFORE / AFTER} 三个合法值；
 * Fabric 的 {@code fabric.mod.json} 没有原生等价字段，因此 Fabric 侧一律为 {@link #NONE}。
 *
 * <p>方向读法与规范 §3 一致：{@link #BEFORE} 表示"本模组先于该依赖加载"，
 * {@link #AFTER} 表示"本模组后于该依赖加载"。无法识别的取值必须是 {@link #UNKNOWN}，
 * 不能默默当作 {@code NONE}（那会静默丢掉真实的排序约束）。
 */
public enum OrderingHint {
    /** 本模组必须先于该依赖加载。 */
    BEFORE,
    /** 本模组必须晚于该依赖加载。 */
    AFTER,
    /** 无排序约束。 */
    NONE,
    /** 出现但无法识别：不得降级为 NONE。 */
    UNKNOWN;

    /** 解析 FML {@code ordering=} 文本；null/空视为 {@link #NONE}，其他无法识别为 {@link #UNKNOWN}。 */
    public static OrderingHint parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return NONE;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "BEFORE" -> BEFORE;
            case "AFTER" -> AFTER;
            case "NONE" -> NONE;
            default -> UNKNOWN;
        };
    }

    /** 解析 FML dependency 的 {@code side=} 文本（BOTH / CLIENT / SERVER）。 */
    public static dev.forbric.core.Side sideFromToml(String raw) {
        if (raw == null || raw.isBlank()) {
            return dev.forbric.core.Side.UNKNOWN;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "BOTH" -> dev.forbric.core.Side.COMMON;
            case "CLIENT" -> dev.forbric.core.Side.CLIENT;
            case "SERVER" -> dev.forbric.core.Side.DEDICATED_SERVER;
            default -> dev.forbric.core.Side.UNKNOWN;
        };
    }
}
