package dev.forbric.platform.neoforge.fabric;

import dev.forbric.core.LifecycleNode;
import dev.forbric.core.Side;

import java.util.List;

/**
 * Fabric 的四个初始化入口点，以及它们在规范生命周期里的落点。
 *
 * <p>每个常量同时携带三件事，且三件事必须保持一致：
 * <ol>
 *   <li>Fabric 侧的 entrypoint key（{@code preLaunch}/{@code main}/{@code client}/{@code server}），
 *       即 {@code fabric.mod.json} 里 {@code "entrypoints"} 的键；</li>
 *   <li>中立的 {@link LifecycleNode} 与 <b>钩子 id</b>。钩子 id 直接取自
 *       {@code dev.forbric.runtime.RuntimeComparison} 的事件→节点表
 *       （{@code PreLaunchEntrypoint.onPreLaunch→P06}、{@code ModInitializer.onInitialize→P09}、
 *       {@code ClientModInitializer.onInitializeClient→P10}、
 *       {@code DedicatedServerModInitializer.onInitializeServer→P10}）。<b>逐字相同</b>是刻意的：
 *       这样 Forbric 的 {@code FusionTrace} 与运行期探针日志可以直接逐行 diff，
 *       不需要中间翻译表。</li>
 *   <li>入口点接口的<b>候选二进制名</b>。真实 Fabric 的 {@code PreLaunchEntrypoint} 位于
 *       {@code net.fabricmc.loader.api.entrypoint}（而不是 {@code net.fabricmc.api}），
 *       真实模组按真名编译，因此这里<b>先试真名</b>，再退回 {@code net.fabricmc.api} 下的等价声明。
 *       顺序不能反：若先命中的是另一个包里的同名接口，真实模组的入口点类就不实现它，
 *       {@code isAssignableFrom} 会失败——症状是"preLaunch 永远不执行"，很难查。</li>
 * </ol>
 *
 * <p>只列 Loader 自己的四个 key。Fabric API 与第三方模组还会声明
 * {@code fabric-datagen}、{@code server}、{@code main} 之外的 key（例如
 * {@code fabric-gametest}、{@code fabric-client-gametest}），Forbric 目前只驱动这四个；
 * 其余 key 在发现结果里保留但不会被调用，这一点在
 * {@link FabricCompatRuntime} 的报告里明确列出。
 */
public enum FabricEntrypointKind {

    /** {@code preLaunch}：Fabric 中早于游戏 main，映射到 P06。 */
    PRE_LAUNCH(
            "preLaunch",
            LifecycleNode.P06,
            "PreLaunchEntrypoint.onPreLaunch",
            "onPreLaunch",
            Side.COMMON,
            List.of("net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint",
                    "net.fabricmc.api.PreLaunchEntrypoint")),

    /** {@code main}：通用初始化，映射到 P09（基线 §1.2 标 {@code approx}）。 */
    MAIN(
            "main",
            LifecycleNode.P09,
            "ModInitializer.onInitialize",
            "onInitialize",
            Side.COMMON,
            List.of("net.fabricmc.api.ModInitializer")),

    /** {@code client}：仅客户端的初始化，映射到 P10。 */
    CLIENT(
            "client",
            LifecycleNode.P10,
            "ClientModInitializer.onInitializeClient",
            "onInitializeClient",
            Side.CLIENT,
            List.of("net.fabricmc.api.ClientModInitializer")),

    /** {@code server}：仅专用服务端的初始化，映射到 P10。 */
    SERVER(
            "server",
            LifecycleNode.P10,
            "DedicatedServerModInitializer.onInitializeServer",
            "onInitializeServer",
            Side.DEDICATED_SERVER,
            List.of("net.fabricmc.api.DedicatedServerModInitializer"));

    private final String entrypointKey;
    private final LifecycleNode node;
    private final String hookId;
    private final String methodName;
    private final Side side;
    private final List<String> interfaceCandidates;

    FabricEntrypointKind(String entrypointKey, LifecycleNode node, String hookId, String methodName,
                         Side side, List<String> interfaceCandidates) {
        this.entrypointKey = entrypointKey;
        this.node = node;
        this.hookId = hookId;
        this.methodName = methodName;
        this.side = side;
        this.interfaceCandidates = List.copyOf(interfaceCandidates);
    }

    /** {@code fabric.mod.json} 里的 entrypoint 键。 */
    public String entrypointKey() {
        return entrypointKey;
    }

    /** 中立生命周期节点。 */
    public LifecycleNode node() {
        return node;
    }

    /** 中立钩子 id，逐字等于探针事件名。 */
    public String hookId() {
        return hookId;
    }

    /** 入口点接口上的唯一抽象方法名。 */
    public String methodName() {
        return methodName;
    }

    /** 本入口点的生效端。 */
    public Side side() {
        return side;
    }

    /** 入口点接口的候选二进制名，按优先级排列。 */
    public List<String> interfaceCandidates() {
        return interfaceCandidates;
    }

    /** 按 entrypoint key 查找；未知 key 返回 {@code null}（调用方必须显式处理）。 */
    public static FabricEntrypointKind byEntrypointKey(String key) {
        if (key == null) {
            return null;
        }
        for (FabricEntrypointKind kind : values()) {
            if (kind.entrypointKey.equals(key)) {
                return kind;
            }
        }
        return null;
    }
}
