package dev.forbric.core;

import java.util.List;
import java.util.Optional;

/**
 * 规范生命周期节点 P00–P19。
 *
 * <p>这些编号是<b>共享索引</b>，不承诺三家存在相同的总顺序，也不表示运行时
 * 一定存在单一调度器。真实执行语义是 DAG 加可重复运行期子图，见
 * {@link LifecycleGraph}。
 *
 * <p>{@link #UNMAPPED} 用于尚未归位的符号，属于显式的“待办”标记，
 * 不得被当作某个真实阶段参与顺序推断。
 */
public enum LifecycleNode {
    P00("进程/启动器入口与启动目标选择", Phase.STARTUP),
    P01("Loader/服务发现、环境与模块层构建", Phase.STARTUP),
    P02("变换服务注册、早期类加载与目标游戏识别", Phase.TRANSFORM),
    P03("模组/依赖候选发现、元数据解析", Phase.DISCOVERY),
    P04("验证、版本与侧向筛选、依赖求解与排序", Phase.DISCOVERY),
    P05("ModContainer/入口点元数据与语言适配器建立", Phase.DISCOVERY),
    P06("模组实例构造或入口点调用", Phase.INIT),
    P07("构造与注册回调、配置声明、事件监听注册", Phase.INIT),
    P08("游戏 API 注册阶段（注册表事件与对象注册）", Phase.REGISTRY),
    P09("通用模组初始化与 Setup", Phase.SETUP),
    P10("客户端与专用服务端初始化分支", Phase.SETUP),
    P11("配置实际读取与应用、注册表冻结及框架内部收尾", Phase.CONFIG),
    P12("跨模组消息发送阶段", Phase.INTERMOD),
    P13("跨模组消息处理阶段", Phase.INTERMOD),
    P14("Loader 定义的模组加载完成边界", Phase.COMPLETE),
    P15("游戏进入可运行与首 tick 边界", Phase.RUNTIME),
    P16("游戏运行事件子图（tick、世界、玩法、命令、网络、渲染）", Phase.RUNTIME),
    P17("可重复的资源/数据包/配置 reload 与保存子图", Phase.RELOAD),
    P18("服务器停止、客户端停止、世界与资源卸载", Phase.SHUTDOWN),
    P19("进程最终退出", Phase.SHUTDOWN),
    /** 尚未归位的符号占位符。 */
    UNMAPPED("未映射或待定", Phase.UNKNOWN);

    private final String label;
    private final Phase phase;

    LifecycleNode(String label, Phase phase) {
        this.label = label;
        this.phase = phase;
    }

    /** 返回用于展示的中文标签。 */
    public String label() {
        return label;
    }

    /** 返回所属的逻辑分组。 */
    public Phase phase() {
        return phase;
    }

    /** 是否是真实规范节点（即不是 {@link #UNMAPPED}）。 */
    public boolean isCanonical() {
        return this != UNMAPPED;
    }

    /** 返回 P00–P19 的规范节点列表，不含 {@link #UNMAPPED}。 */
    public static List<LifecycleNode> canonicalNodes() {
        return List.of(values()).stream().filter(LifecycleNode::isCanonical).toList();
    }

    /** 按名称解析节点，允许 {@code "P07"} 形式；无法识别时返回空。 */
    public static Optional<LifecycleNode> parse(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String normalized = text.trim().toUpperCase(java.util.Locale.ROOT);
        for (LifecycleNode node : values()) {
            if (node.name().equals(normalized)) {
                return Optional.of(node);
            }
        }
        return Optional.empty();
    }
}
