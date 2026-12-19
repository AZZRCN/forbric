package dev.forbric.core;

/**
 * 融合适配器需要对齐的<b>能力</b>类别。
 *
 * <p>基线 §5.3 要求“把同一能力拆成入口、时机、线程、side、错误、取消/结果、排序和重复性，
 * 禁止按同名类直接映射”，因此能力是适配器的工作单元，而不是接口名的同义词。
 * {@link Capability} 为每个 (平台, 能力) 登记一个映射状态；状态不是
 * {@link MappingStatus#NATIVE} 的条目就是适配器工作项。
 */
public enum CapabilityKind {

    /** 事件总线的发布/订阅原语。 */
    EVENT_BUS("事件总线"),
    /** 注册表与对象注册。 */
    REGISTRY("注册表与对象注册"),
    /** 配置声明、读取与重载。 */
    CONFIG("配置"),
    /** 类变换（加载期字节码/类修改入口）。 */
    TRANSFORM("类变换"),
    /** 模组入口点与容器模型。 */
    ENTRYPOINT("入口点与容器"),
    /** 跨模组消息。 */
    INTERMOD("跨模组消息"),
    /** 资源/数据包/配置 reload 与保存。 */
    RELOAD("重载与保存"),
    /** 加载器定义的生命周期钩子与阶段边界。 */
    LIFECYCLE_HOOK("加载器生命周期钩子"),
    /** 资源包发现与装载。 */
    RESOURCE_PACK("资源包"),
    /** 网络通道/负载注册与收发。 */
    NETWORK("网络"),
    /** 模组元数据的格式与解析。 */
    MOD_METADATA("模组元数据"),
    /** 访问拓宽（AT / AW / class tweaker）。 */
    ACCESS_WIDENING("访问拓宽"),
    /**
     * 停机、世界卸载与进程退出。
     *
     * <p>这是对目录的扩展项：基线 §1.2 的 P18–P19 行是独立且容易与
     * {@link #LIFECYCLE_HOOK} 混淆的语义（stop、world unload、client stop、process exit 必须分开），
     * 若并入 {@code LIFECYCLE_HOOK} 会丢掉这一区分。
     */
    SHUTDOWN("停机与退出");

    private final String label;

    CapabilityKind(String label) {
        this.label = label;
    }

    /** 返回用于展示的中文标签。 */
    public String label() {
        return label;
    }
}
