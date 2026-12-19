package dev.forbric.descriptor;

import java.util.Locale;

/**
 * 统一依赖种类。
 *
 * <p>这是 P03/P04 之间必须保留的语义维度：Fabric 的 {@code depends/recommends/suggests/conflicts/breaks}
 * 与 Forge/NeoForge 的 {@code type=required/optional/incompatible/discouraged}（以及遗留的
 * {@code mandatory=true/false}）不能只降成一个"依赖字符串列表"，否则求解器无法区分
 * "必须存在"、"建议存在" 和 "存在即失败"。
 *
 * <p>映射规则（源码依据见 {@code fabric-loader/.../V1ModMetadataParser.java} 与
 * {@code mods.toml} 的 dependency 文档）：
 * <ul>
 *   <li>{@code depends} / {@code type=required} / {@code mandatory=true} → {@link #REQUIRED}</li>
 *   <li>{@code recommends} / {@code suggests} / {@code type=optional} / {@code mandatory=false} → {@link #OPTIONAL}</li>
 *   <li>{@code conflicts} / {@code breaks} / {@code type=incompatible} → {@link #INCOMPATIBLE}</li>
 *   <li>{@code type=discouraged} → {@link #DISCOURAGED}</li>
 * </ul>
 * 原始声明关键字永远保留在 {@link Dependency#declaredAs()}，避免把 "recommends" 与 "suggests"
 * 这类不同语义在统一层里抹平后无法回溯。
 */
public enum DependencyKind {
    /** 必须存在，缺失即加载失败。 */
    REQUIRED,
    /** 建议/可选，缺失不阻塞加载。 */
    OPTIONAL,
    /** 存在即冲突（Fabric 的 conflicts/breaks，FML 的 incompatible）。 */
    INCOMPATIBLE,
    /** 存在会告警但不阻塞（FML 的 discouraged；Fabric 无原生等价）。 */
    DISCOURAGED,
    /** 无法识别的种类：不得当成 REQUIRED 或 OPTIONAL 处理。 */
    UNKNOWN;

    /** FML {@code type=} 字段取值映射；无法识别返回 {@link #UNKNOWN}。 */
    public static DependencyKind fromTomlType(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "required" -> REQUIRED;
            case "optional" -> OPTIONAL;
            case "incompatible" -> INCOMPATIBLE;
            case "discouraged" -> DISCOURAGED;
            default -> UNKNOWN;
        };
    }

    /** 遗留 FML 布尔字段 {@code mandatory=} 映射。 */
    public static DependencyKind fromLegacyMandatory(boolean mandatory) {
        return mandatory ? REQUIRED : OPTIONAL;
    }

    /** Fabric 依赖容器键名映射（depends/recommends/suggests/conflicts/breaks）。 */
    public static DependencyKind fromFabricContainerKey(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "depends" -> REQUIRED;
            case "recommends", "suggests" -> OPTIONAL;
            case "conflicts", "breaks" -> INCOMPATIBLE;
            default -> UNKNOWN;
        };
    }

    public boolean isHardConstraint() {
        return this == REQUIRED || this == INCOMPATIBLE;
    }
}
