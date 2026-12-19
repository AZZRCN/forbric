package dev.forbric.core;

/**
 * 提供或消费某个 API 的上游平台。
 *
 * <p>{@link #SHARED} 表示融合层自己定义的规范/合成能力，不属于任何单一上游。
 */
public enum Framework {
    FORGE("Forge"),
    NEOFORGE("NeoForge / FancyModLoader"),
    FABRIC_LOADER("Fabric Loader"),
    FABRIC_API("Fabric API"),
    SHARED("融合层共享");

    private final String label;

    Framework(String label) {
        this.label = label;
    }

    /** 返回用于展示的标签。 */
    public String label() {
        return label;
    }

    /** 该平台是否以 ModLauncher/FML 系风格承载模组（容器 + mod bus）。 */
    public boolean isFmlFamily() {
        return this == FORGE || this == NEOFORGE;
    }

    /** 该平台是否以 Fabric entrypoint 风格承载模组。 */
    public boolean isFabricFamily() {
        return this == FABRIC_LOADER || this == FABRIC_API;
    }
}
