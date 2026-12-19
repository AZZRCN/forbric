package dev.forbric.core;

/**
 * 模组元数据的承载格式。
 *
 * <p>格式差异是发现阶段不可约简的部分：{@code mods.toml} 与
 * {@code fabric.mod.json} 的依赖语义、嵌套坐标与可选性表达并不等价。
 */
public enum MetadataFormat {
    /** Forge / NeoForge 的 {@code META-INF/mods.toml}。 */
    MODS_TOML,
    /** Fabric 的 {@code fabric.mod.json}。 */
    FABRIC_MOD_JSON,
    /** Java {@code META-INF/services} 服务声明。 */
    SERVICE_FILE,
    /** 纯代码声明，无独立元数据文件。 */
    CODE_ONLY,
    /** 该符号不涉及元数据。 */
    NONE
}
