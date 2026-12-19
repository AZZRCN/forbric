package dev.forbric.core;

/**
 * 生命周期节点的逻辑分组。
 *
 * <p>分组只用于归类、显示与粗粒度过滤，<b>不构成额外的执行约束</b>。
 * 真正的顺序约束由 {@link LifecycleGraph} 中的 before/after 边表达。
 */
public enum Phase {
    STARTUP("启动与环境"),
    TRANSFORM("类变换"),
    DISCOVERY("发现与解析"),
    INIT("初始化与构造"),
    REGISTRY("注册表"),
    SETUP("模组 Setup"),
    CONFIG("配置与收尾"),
    INTERMOD("跨模组消息"),
    COMPLETE("加载完成"),
    RUNTIME("游戏运行"),
    RELOAD("重载与保存"),
    SHUTDOWN("停机与退出"),
    UNKNOWN("未分类");

    private final String label;

    Phase(String label) {
        this.label = label;
    }

    /** 返回用于展示的中文标签。 */
    public String label() {
        return label;
    }
}
