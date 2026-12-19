package dev.forbric.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleCatalog;
import dev.forbric.core.LifecycleNode;

/**
 * 把运行时观测与静态 {@link LifecycleCatalog} 对照。
 *
 * <p>这是本项目从“静态推断”跨到“运行验证”的关键一步：静态目录只能声称某平台
 * 顺序如何，这里用真实日志检查它是否成立，并把差异变成可复核的结论。
 *
 * <p>刻意只做**可证伪的**比较：观测到的节点子序列必须与静态目录中这些节点的
 * 相对顺序一致。缺失的节点不算失败（探针覆盖不到），但顺序矛盾一定是问题。
 */
public final class RuntimeComparison {

    /** 发现的问题级别。 */
    public enum Severity {
        /** 顺序与静态目录矛盾；说明静态结论或探针映射至少有一处错误。 */
        ERROR,
        /** 与预期不完全一致但可能是探针覆盖不足造成的。 */
        WARN,
        /** 供人查看的观察结论。 */
        INFO
    }

    /** 一条对照发现。 */
    public record Finding(Severity severity, String topic, String message) {
    }

    /** 对照报告。 */
    public record Report(
            Framework framework,
            List<ProbeObservation> observations,
            List<LifecycleNode> observedNodes,
            List<LifecycleNode> expectedNodes,
            Map<String, Set<String>> threadsByEvent,
            List<Finding> findings) {

        public Report {
            observations = List.copyOf(observations);
            observedNodes = List.copyOf(observedNodes);
            expectedNodes = List.copyOf(expectedNodes);
            findings = List.copyOf(findings);
        }

        /** 是否没有任何 ERROR。 */
        public boolean isClean() {
            return findings.stream().noneMatch(f -> f.severity() == Severity.ERROR);
        }
    }

    /**
     * 探针事件名 → 规范节点的映射。
     *
     * <p>映射依据是基线文档 §1.2 的节点定义与静态目录；这里显式写出而不是从目录
     * 反推，是为了让“探针到底观测了什么”本身可被审查。
     */
    private static final Map<String, LifecycleNode> EVENT_NODES = new LinkedHashMap<>();

    static {
        EVENT_NODES.put("ModClass.constructor", LifecycleNode.P06);
        EVENT_NODES.put("FMLConstructModEvent.dispatch", LifecycleNode.P06);
        EVENT_NODES.put("FMLConstructModEvent.enqueueWork", LifecycleNode.P07);
        EVENT_NODES.put("FMLCommonSetupEvent.dispatch", LifecycleNode.P09);
        EVENT_NODES.put("FMLCommonSetupEvent.enqueueWork", LifecycleNode.P09);
        EVENT_NODES.put("FMLDedicatedServerSetupEvent.dispatch", LifecycleNode.P10);
        EVENT_NODES.put("FMLClientSetupEvent.dispatch", LifecycleNode.P10);
        EVENT_NODES.put("FMLDedicatedServerSetupEvent.enqueueWork", LifecycleNode.P10);
        EVENT_NODES.put("FMLClientSetupEvent.enqueueWork", LifecycleNode.P10);
        EVENT_NODES.put("InterModEnqueueEvent.dispatch", LifecycleNode.P12);
        EVENT_NODES.put("InterModProcessEvent.dispatch", LifecycleNode.P13);
        EVENT_NODES.put("FMLLoadCompleteEvent.dispatch", LifecycleNode.P14);

        // P08（游戏 API 注册阶段）。依据是 §1.2 P08 行：NeoForge 侧的原生符号是
        // `RegisterEvent` 与 `DeferredRegister`/`DeferredHolder`，而 `LifecycleCatalog`
        // 的 NEOFORGE 表把 "registry init"（postNewRegistryEvent + GameData.postRegisterEvents
        // + freeze）登记为首个 P08 步骤，位置在 P07（listener registration）之后、
        // P11（config load）与 P09/P10（common/sided setup）之前——即 `begin` 段。
        //
        // 因此运行时观测到的 `RegisterEvent` 投递必须映射到 P08，且应当落在 P07 之后。
        // 注意 `RegisterEvent.dispatch` 在一次运行中会出现多次（NeoForge 每个注册表投递一次，
        // 见 GameData.postRegisterEvents），但 Event→节点是多对一，去重后仍只有一个 P08。
        EVENT_NODES.put("RegisterEvent.dispatch", LifecycleNode.P08);
        EVENT_NODES.put("RegisterEvent.entry_accepted", LifecycleNode.P08);
        // 声明内容发生在模组构造函数里（探针从构造函数调用 install()），所以它是 P06，
        // 不是 P07。P07 在本探针里由 `FMLConstructModEvent.enqueueWork` 代表
        // （NeoForge 的 DeferredRegister 监听器也是在这个阶段挂上 bus 的）。
        EVENT_NODES.put("ProbeContent.declared", LifecycleNode.P06);
        // 后置查询发生在 `FMLLoadCompleteEvent` 处理器内，所以它的**观测时点**是 P14，
        // 而不是内容被注册的 P08。把"注册动作"和"注册结果的事后复查"分开记，
        // 否则复查会被误判成 P08 出现在 P14 之后，制造不存在的顺序矛盾。
        EVENT_NODES.put("Registry.content_query", LifecycleNode.P14);
        EVENT_NODES.put("Registry.content_verdict", LifecycleNode.P14);

        // Fabric Loader 入口点。节点归属与 LifecycleCatalog 中 Fabric 的登记保持一致：
        // preLaunch=P06、main entrypoint=P09、client/server entrypoint=P10。
        // 注意 Fabric 的入口点是**在游戏启动之后**由 Hook 调用的，因此 P09/P10 会排在
        // P15（minecraft main）之后——这与 FML 家族相反，是真实差异而非映射错误。
        EVENT_NODES.put("PreLaunchEntrypoint.onPreLaunch", LifecycleNode.P06);
        EVENT_NODES.put("ModInitializer.onInitialize", LifecycleNode.P09);
        EVENT_NODES.put("ClientModInitializer.onInitializeClient", LifecycleNode.P10);
        EVENT_NODES.put("DedicatedServerModInitializer.onInitializeServer", LifecycleNode.P10);
    }

    private RuntimeComparison() {
    }

    /** 该事件名是否有已知的节点映射。 */
    public static LifecycleNode nodeFor(String event) {
        return EVENT_NODES.get(event);
    }

    /** 执行对照。 */
    public static Report compare(Framework framework, List<ProbeObservation> observations) {
        List<Finding> findings = new ArrayList<>();
        List<LifecycleNode> observedNodes = new ArrayList<>();
        Map<String, Set<String>> threadsByEvent = new TreeMap<>();

        Set<LifecycleNode> seen = new LinkedHashSet<>();
        for (ProbeObservation obs : observations) {
            LifecycleNode node = EVENT_NODES.get(obs.event());
            threadsByEvent.computeIfAbsent(obs.event(), k -> new LinkedHashSet<>()).add(obs.thread());
            if (node == null) {
                findings.add(new Finding(Severity.WARN, "unmapped-event",
                        "探针事件没有节点映射，未参与顺序对照：" + obs.event()));
                continue;
            }
            if (seen.add(node)) {
                observedNodes.add(node);
            }
        }

        // 期望序列 = 静态目录顺序中那些确实被观测到的节点。
        List<LifecycleNode> catalogOrder = LifecycleCatalog.distinctOrder(framework);
        List<LifecycleNode> expected = new ArrayList<>();
        for (LifecycleNode node : catalogOrder) {
            if (seen.contains(node)) {
                expected.add(node);
            }
        }

        if (observedNodes.isEmpty()) {
            findings.add(new Finding(Severity.ERROR, "no-observations",
                    "日志里没有任何可映射的探针观测；要么探针没跑起来，要么日志抓错了文件"));
        } else if (!observedNodes.equals(expected)) {
            findings.add(new Finding(Severity.ERROR, "order-mismatch",
                    "运行时观测顺序与静态目录矛盾：observed=" + observedNodes + " expected=" + expected));
        } else {
            findings.add(new Finding(Severity.INFO, "order-match",
                    "运行时观测顺序与静态目录一致：" + observedNodes));
        }

        // 未观测到的、静态目录认为该平台具备的节点：报告但不算错（探针覆盖有限）。
        List<LifecycleNode> notObserved = new ArrayList<>();
        for (LifecycleNode node : catalogOrder) {
            if (!seen.contains(node)) {
                notObserved.add(node);
            }
        }
        if (!notObserved.isEmpty()) {
            findings.add(new Finding(Severity.INFO, "not-observed",
                    "静态目录声明但本次未被探针覆盖的节点：" + notObserved));
        }

        // 并行性证据：同一事件在多个线程上被观测，或观测线程不是主线程。
        for (Map.Entry<String, Set<String>> entry : threadsByEvent.entrySet()) {
            Set<String> threads = entry.getValue();
            if (threads.size() > 1) {
                findings.add(new Finding(Severity.INFO, "multi-thread",
                        entry.getKey() + " 在多个线程上被观测到：" + threads));
            } else {
                String only = threads.iterator().next();
                if (!only.contains("main") && !only.contains("Server thread")) {
                    findings.add(new Finding(Severity.INFO, "off-main-thread",
                            entry.getKey() + " 在非主线程上被观测到：" + only));
                }
            }
        }

        return new Report(framework, observations, observedNodes, expected, threadsByEvent, findings);
    }
}
