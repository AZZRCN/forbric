package dev.forbric.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 各平台<b>实际观测到的</b>生命周期顺序，作为数据登记。
 *
 * <p>基线 §1.1 强调三家顺序不同、<b>不得拉平</b>：
 * Forge 是 {@code GATHER → LOAD → COMPLETE} 状态机；
 * NeoForge/FML 是 {@code begin → load}（客户端 {@code begin → finish}）两段编排；
 * Fabric Loader 是 Knot 早期链 + 游戏 main + entrypoint。
 * 因此本类型提供的是“按平台的顺序表”，而不是把三家压成一条线。
 *
 * <p>顺序表允许<b>同一规范节点出现多次</b>：NeoForge 的 P08 就出现两次——
 * {@code begin} 里的注册表初始化/冻结，以及 {@code load} 里晚于 common/sided setup 的
 * {@code RegistrationEvents.init}（§1.1）。用 {@link #positionsOf} / {@link #lastPositionOf}
 * 可以看到这种重复；{@link #positionOf} 只给首次出现位置。
 *
 * <p>“该框架是否观测到某节点”用 {@link #observes} 回答，<b>不</b>把缺失节点塞进顺序表：
 * 例如 Fabric 在 P12–P13（IMC）上是 §1.2 的 {@code —}，它只是不出现在 Fabric 的顺序里。
 * 缺失节点的能力状态由 {@link Capability} 登记。
 *
 * <p>每条 {@link Step} 都带 {@link SourceEvidence}：顺序类结论优先指向基线 §3.2 的源码锚点，
 * 其余结论指向基线文档本身的行号。基线 §3.1 要求“每条先于/晚于结论至少要有一处源码锚点”，
 * 无法满足时用 {@link Certainty#SOURCE_INFERRED} 或 {@link Certainty#RUNTIME_REQUIRED} 明示。
 */
public final class LifecycleCatalog {

    /** 基线文档路径（工作区相对），用于登记只有文档依据的结论。 */
    private static final String MAP = "JE26.2-lifecycle-interface-map.md";
    private static final String MOD_STATE = "forge/src/main/java/net/minecraftforge/fml/core/ModStateProvider.java";
    private static final String CLIENT_MOD_LOADER = "forge/src/main/java/net/minecraftforge/client/loading/ClientModLoader.java";
    private static final String SERVER_MOD_LOADER = "forge/src/main/java/net/minecraftforge/server/loading/ServerModLoader.java";
    private static final String NEO_COMMON = "neoforge/src/main/java/net/neoforged/neoforge/internal/CommonModLoader.java";
    private static final String FML_COMMON_SETUP = "fml-11.0.16-src/net/neoforged/fml/event/lifecycle/FMLCommonSetupEvent.java";
    private static final String KNOT = "fabric-loader/src/main/java/net/fabricmc/loader/impl/launch/knot/Knot.java";
    private static final String FABRIC_HOOKS = "fabric-loader/minecraft/src/main/java/net/fabricmc/loader/impl/game/minecraft/Hooks.java";
    private static final String FABRIC_LIFECYCLE = "fabric-api/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents.java";

    /**
     * 顺序表中的一个步骤。
     *
     * @param framework 平台
     * @param node      规范生命周期节点
     * @param stage     编排分组名（Forge 的 GATHER/LOAD/COMPLETE、NeoForge 的 begin/load、
     *                  Fabric 的 Knot/launch/runtime 等），用于区分同名节点的不同发生点
     * @param id        稳定短标识，供查找与断言使用
     * @param symbol    该步骤对应的原生符号/事件/入口点
     * @param status    该符号在此节点的映射状态
     * @param certainty 证据强度
     * @param evidence  证据锚点
     * @param note      兼容性说明：误读风险、待运行验证的点或缺失原因
     */
    public record Step(
            Framework framework,
            LifecycleNode node,
            String stage,
            String id,
            String symbol,
            MappingStatus status,
            Certainty certainty,
            SourceEvidence evidence,
            String note) {

        public Step {
            framework = Objects.requireNonNullElse(framework, Framework.SHARED);
            node = Objects.requireNonNullElse(node, LifecycleNode.UNMAPPED);
            stage = Objects.requireNonNullElse(stage, "");
            id = Objects.requireNonNullElse(id, "");
            symbol = Objects.requireNonNullElse(symbol, "");
            status = Objects.requireNonNullElse(status, MappingStatus.UNKNOWN);
            certainty = Objects.requireNonNullElse(certainty, Certainty.NOT_VERIFIED);
            evidence = Objects.requireNonNullElseGet(evidence, SourceEvidence::none);
            note = Objects.requireNonNullElse(note, "");
        }
    }

    private static final Map<Framework, List<Step>> TABLES = buildTables();
    private static final Map<Framework, Map<String, Step>> BY_ID = indexById();
    private static final Map<Framework, Map<String, Integer>> ID_POSITIONS = indexIdPositions();

    private LifecycleCatalog() {
    }

    /** 全部已登记步骤，按平台与登记顺序。 */
    public static List<Step> all() {
        List<Step> result = new ArrayList<>();
        for (Framework framework : Framework.values()) {
            result.addAll(steps(framework));
        }
        return List.copyOf(result);
    }

    /** 某平台的顺序表；{@link Framework#SHARED} 无观测顺序，返回空表。 */
    public static List<Step> steps(Framework framework) {
        Objects.requireNonNull(framework, "framework");
        return TABLES.getOrDefault(framework, List.of());
    }

    /** 有观测顺序的平台（不含 {@link Framework#SHARED}）。 */
    public static List<Framework> frameworks() {
        List<Framework> result = new ArrayList<>();
        for (Framework framework : Framework.values()) {
            if (!TABLES.getOrDefault(framework, List.of()).isEmpty()) {
                result.add(framework);
            }
        }
        return List.copyOf(result);
    }

    /** 节点的有序序列，重复出现保留（NeoForge 的 P08 会出现两次）。 */
    public static List<LifecycleNode> order(Framework framework) {
        List<LifecycleNode> result = new ArrayList<>();
        for (Step step : steps(framework)) {
            result.add(step.node());
        }
        return List.copyOf(result);
    }

    /** 去重后的节点序列，保留首次出现位置。 */
    public static List<LifecycleNode> distinctOrder(Framework framework) {
        Set<LifecycleNode> seen = EnumSet.noneOf(LifecycleNode.class);
        List<LifecycleNode> result = new ArrayList<>();
        for (Step step : steps(framework)) {
            if (seen.add(step.node())) {
                result.add(step.node());
            }
        }
        return List.copyOf(result);
    }

    /** 该节点首次出现的位置；未观测到则为空。 */
    public static OptionalInt positionOf(Framework framework, LifecycleNode node) {
        List<Integer> positions = positionsOf(framework, node);
        return positions.isEmpty() ? OptionalInt.empty() : OptionalInt.of(positions.get(0));
    }

    /** 该节点最后一次出现的位置；未观测到则为空。 */
    public static OptionalInt lastPositionOf(Framework framework, LifecycleNode node) {
        List<Integer> positions = positionsOf(framework, node);
        return positions.isEmpty() ? OptionalInt.empty() : OptionalInt.of(positions.get(positions.size() - 1));
    }

    /** 该节点全部出现位置（升序）。 */
    public static List<Integer> positionsOf(Framework framework, LifecycleNode node) {
        Objects.requireNonNull(node, "node");
        List<Integer> result = new ArrayList<>();
        List<Step> table = steps(framework);
        for (int i = 0; i < table.size(); i++) {
            if (table.get(i).node() == node) {
                result.add(i);
            }
        }
        return List.copyOf(result);
    }

    /** 该平台是否观测到该节点（有登记步骤即视为观测到，即使状态是 UNKNOWN）。 */
    public static boolean observes(Framework framework, LifecycleNode node) {
        return !positionsOf(framework, node).isEmpty();
    }

    /** 该平台观测到的节点集合。 */
    public static Set<LifecycleNode> observed(Framework framework) {
        Set<LifecycleNode> result = EnumSet.noneOf(LifecycleNode.class);
        for (Step step : steps(framework)) {
            result.add(step.node());
        }
        return Collections.unmodifiableSet(result);
    }

    /** 按稳定短标识查找步骤。 */
    public static Optional<Step> step(Framework framework, String id) {
        Objects.requireNonNull(id, "id");
        return Optional.ofNullable(BY_ID.getOrDefault(framework, Map.of()).get(id));
    }

    /** 按稳定短标识查位置。 */
    public static OptionalInt stepPositionOf(Framework framework, String id) {
        Objects.requireNonNull(id, "id");
        Integer position = ID_POSITIONS.getOrDefault(framework, Map.of()).get(id);
        return position == null ? OptionalInt.empty() : OptionalInt.of(position);
    }

    private static Map<Framework, List<Step>> buildTables() {
        Map<Framework, List<Step>> tables = new EnumMap<>(Framework.class);
        tables.put(Framework.FORGE, forge());
        tables.put(Framework.NEOFORGE, neoforge());
        tables.put(Framework.FABRIC_LOADER, fabricLoader());
        tables.put(Framework.FABRIC_API, fabricApi());
        for (Map.Entry<Framework, List<Step>> entry : tables.entrySet()) {
            Set<String> ids = new LinkedHashSet<>();
            for (Step step : entry.getValue()) {
                if (!ids.add(step.id())) {
                    throw new IllegalStateException("重复的步骤 id: " + entry.getKey() + "/" + step.id());
                }
            }
        }
        Map<Framework, List<Step>> frozen = new EnumMap<>(Framework.class);
        for (Map.Entry<Framework, List<Step>> entry : tables.entrySet()) {
            frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Collections.unmodifiableMap(frozen);
    }

    private static Map<Framework, Map<String, Step>> indexById() {
        Map<Framework, Map<String, Step>> result = new EnumMap<>(Framework.class);
        for (Map.Entry<Framework, List<Step>> entry : TABLES.entrySet()) {
            Map<String, Step> byId = new LinkedHashMap<>();
            for (Step step : entry.getValue()) {
                byId.put(step.id(), step);
            }
            result.put(entry.getKey(), Collections.unmodifiableMap(byId));
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<Framework, Map<String, Integer>> indexIdPositions() {
        Map<Framework, Map<String, Integer>> result = new EnumMap<>(Framework.class);
        for (Map.Entry<Framework, List<Step>> entry : TABLES.entrySet()) {
            Map<String, Integer> positions = new LinkedHashMap<>();
            List<Step> table = entry.getValue();
            for (int i = 0; i < table.size(); i++) {
                positions.put(table.get(i).id(), i);
            }
            result.put(entry.getKey(), Collections.unmodifiableMap(positions));
        }
        return Collections.unmodifiableMap(result);
    }

    // ------------------------------------------------------------------
    // 数据登记
    // ------------------------------------------------------------------

    private static Step nativeStep(Framework framework, LifecycleNode node, String stage, String id,
            String symbol, String path, String lines, String claim, String note) {
        return new Step(framework, node, stage, id, symbol, MappingStatus.NATIVE,
                Certainty.SOURCE_CONFIRMED, SourceEvidence.of(path, lines, claim), note);
    }

    private static Step step(Framework framework, LifecycleNode node, String stage, String id,
            String symbol, MappingStatus status, Certainty certainty,
            String path, String lines, String claim, String note) {
        return new Step(framework, node, stage, id, symbol, status, certainty,
                SourceEvidence.of(path, lines, claim), note);
    }

    /**
     * Forge 26.2：ModLauncher 引导 + FML 状态机 {@code GATHER/LOAD/COMPLETE}
     * （§1.1 第一行、§3.2 前两行）。
     */
    private static List<Step> forge() {
        Framework f = Framework.FORGE;
        return List.of(
            nativeStep(f, LifecycleNode.P00, "bootstrap", "ModLauncher target",
                "ModLauncher launch target / service",
                MAP, "L38, L48",
                "§1.1：ModLauncher 解析启动服务与目标并建插件/游戏层。",
                "启动引导与转换应另立 pipeline；普通模组通常不直接实现这些 SPI。"),
            nativeStep(f, LifecycleNode.P01, "bootstrap", "FMLServiceProvider",
                "FMLServiceProvider / IModuleLayerManager",
                MAP, "L48, L84",
                "§1.2 P00–P02：FMLServiceProvider 与模块层构建。",
                "环境/模块层属于加载器扩展面，不是模组作者 API。"),
            nativeStep(f, LifecycleNode.P02, "bootstrap", "transform service",
                "ITransformationService / ILaunchPluginService / INameMappingService",
                MAP, "L48, L84",
                "§1.2 P00–P02：AT/RDC/launch plugins 与转换服务注册。",
                "转换是横切阶段，必须单独记录阶段顺序、namespace 与失败策略。"),
            nativeStep(f, LifecycleNode.P03, "GATHER", "discover",
                "ModDiscoverer / IModLocator / IDependencyLocator / mods.toml",
                MAP, "L49, L85",
                "§1.2 P03：候选发现、元数据解析与 nested jar。",
                "元数据不可降成 id/name/version；依赖 kind、环境、嵌套坐标须保留。"),
            nativeStep(f, LifecycleNode.P04, "GATHER", "resolve",
                "ModSorter / ModFile",
                MAP, "L50",
                "§1.2 P04：版本/唯一性验证与拓扑排序。",
                "解析算法、候选选择与 optional/breaks/conflicts 顺序需各自适配。"),
            nativeStep(f, LifecycleNode.P05, "GATHER", "container",
                "ModContainer / ModList / IModLanguageProvider / @Mod",
                MAP, "L51",
                "§1.2 P05：容器式模组与语言适配器建档。",
                "与 Fabric 的 metadata entrypoint 模型不同，需保留双模型。"),
            nativeStep(f, LifecycleNode.P06, "GATHER", "construct",
                "VALIDATE -> CONSTRUCT（FMLConstructModEvent）",
                MOD_STATE, "47-143",
                "状态机第一步序列 VALIDATE→CONSTRUCT 证实构造在 LOAD 之前。",
                "构造顺序、实例化是否 lazy、是否允许注册与线程需逐回调标注。"),
            nativeStep(f, LifecycleNode.P07, "GATHER", "listener registration",
                "mod BusGroup / @Mod.EventBusSubscriber / @SubscribeEvent",
                MAP, "L52, L85",
                "§1.2 P06–P07：mod BusGroup 与自动订阅。",
                "与 P06 的相对次序按平台分别标注；Forge 的自动订阅发生在构造期前后。"),
            step(f, LifecycleNode.P08, "GATHER", "RegisterEvent",
                "RegisterEvent / DeferredRegister / RegistryObject",
                MappingStatus.NATIVE, Certainty.SOURCE_INFERRED,
                MOD_STATE, "47-143",
                "状态表中没有独立的 RegisterEvent 步骤，因此它在 FML 状态机里的注入点无法由状态表证明。",
                "§1.1 明确警告：RegisterEvent 的实际注入时点要以目标版本事件实现/运行跟踪定位，"
                    + "不可只从 FML 状态表推定；此处按 FML 文档“RegisterEvent 先于 CommonSetup”登记，"
                    + "位置仍是 source-inferred，需 LAUNCH/RUNTIME 验证后才可进入实现。"),
            nativeStep(f, LifecycleNode.P11, "LOAD", "CONFIG_LOAD",
                "FML ModConfig / IConfigSpec / IConfigEvent",
                MOD_STATE, "47-143",
                "状态机序列：CONSTRUCT→CONFIG_LOAD→COMMON_SETUP，配置读取在 LOAD 段且先于 common setup。",
                "config declaration、first load、reload 必须分开记录。"),
            nativeStep(f, LifecycleNode.P09, "LOAD", "COMMON_SETUP",
                "FMLCommonSetupEvent",
                FML_COMMON_SETUP, "12-26",
                "FML 文档：CommonSetup 先于 sided setup，RegisterEvent 已触发；事件为 parallel dispatch。",
                "§3.2：setup 是 parallel transition；不得把 Fabric 的 ModInitializer 当作同语义事件。"),
            nativeStep(f, LifecycleNode.P10, "LOAD", "SIDED_SETUP",
                "FMLClientSetupEvent / FMLDedicatedServerSetupEvent",
                MOD_STATE, "47-143",
                "状态机序列 SIDED_SETUP 在 COMMON_SETUP 之后、ENQUEUE_IMC 之前。",
                "名称近似，触发时机仍需运行时行为矩阵验证。"),
            nativeStep(f, LifecycleNode.P12, "COMPLETE", "ENQUEUE_IMC",
                "InterModEnqueueEvent / InterModComms",
                MOD_STATE, "47-143",
                "状态机序列 SIDED_SETUP→ENQUEUE_IMC→PROCESS_IMC。",
                "IMC 只对原生支持者成立；Fabric 无等价物（§1.2 P12–P13）。"),
            nativeStep(f, LifecycleNode.P13, "COMPLETE", "PROCESS_IMC",
                "InterModProcessEvent",
                MOD_STATE, "47-143",
                "状态机序列 ENQUEUE_IMC→PROCESS_IMC→COMPLETE→DONE。",
                "没有统一 IMC adapter 前不得把近似 API 自动映射进来。"),
            nativeStep(f, LifecycleNode.P14, "COMPLETE", "FMLLoadCompleteEvent",
                "COMPLETE -> DONE / FMLLoadCompleteEvent",
                MOD_STATE, "47-143",
                "状态机最后两个状态 COMPLETE→DONE 是 loader 定义的加载完成边界。",
                "Fabric 没有同语义事件；融合层若要提供必须标 synthetic 并声明触发定义。"),
            step(f, LifecycleNode.P11, "COMPLETE", "默认 BusGroup 启动",
                "默认 BusGroup 启动 / MinecraftForge.EVENT_BUS",
                MappingStatus.NATIVE, Certainty.SOURCE_CONFIRMED,
                SERVER_MOD_LOADER, "27-45",
                "专服入口连续调用 gather/load/finish，随后才启动默认 BusGroup。",
                "Forge 的框架内部收尾（P11）落在 COMPLETE 之后；"
                    + "§3.2 同时记录客户端把 load/finish 挂到资源 reload 回调，"
                    + "因此不能把客户端完整流程说成与专服同步连续。"),
            step(f, LifecycleNode.P15, "runtime", "game entry",
                "目标游戏 MC hook（未在基线中定位）",
                MappingStatus.UNKNOWN, Certainty.RUNTIME_REQUIRED,
                MAP, "L27, L59",
                "§1.2 P15：源码需追踪具体 target 的 MC hook；游戏启动类不是同一个概念。",
                "P15 的确认必须来自实际启动路径观测，不能借用 Fabric API 的 started 事件推断。"),
            nativeStep(f, LifecycleNode.P16, "runtime", "game events",
                "MinecraftForge.EVENT_BUS / BusGroup / @SubscribeEvent",
                MAP, "L60, L88",
                "§1.2 P16：Forge EventBus 与游戏 hooks。",
                "必须逐事件比对行为（priority、取消、事件继承），不按名字推断兼容。"),
            nativeStep(f, LifecycleNode.P17, "runtime", "reload",
                "AddReloadListenerEvent / reload listener callback / AddPackFindersEvent",
                MAP, "L61, L89",
                "§1.2 P17：Forge 资源 reload hooks 与游戏事件；reload listener 基于 Minecraft listener 接口。",
                "reload 是可重复子图，完成可失败，必须定义回滚/资源替换语义。"),
            step(f, LifecycleNode.P18, "shutdown", "stop",
                "服务器/客户端停止与卸载事件（未确认统一作者级回调）",
                MappingStatus.UNKNOWN, Certainty.NOT_VERIFIED,
                MAP, "L62",
                "§1.2 P18–P19：逐事件/子系统确认；未确认存在统一作者级 shutdown callback。",
                "stop、world unload、client stop、process exit 必须分开；"
                    + "在补齐证据前不得把任何近似回调当作 shutdown callback。"),
            step(f, LifecycleNode.P19, "shutdown", "process exit",
                "进程最终退出（无 mod API）",
                MappingStatus.UNSUPPORTED, Certainty.SOURCE_CONFIRMED,
                MAP, "L31",
                "§1：P19 进程最终退出“不等价于 Mod API shutdown callback”。",
                "融合层不得把进程退出伪造成作者可见的生命周期回调。"));
    }

    /**
     * NeoForge 26.2 + FML 11.0.16：{@code begin → load} 两段编排
     * （§1.1 第二行、§3.2 第三行、{@code CommonModLoader.java:46-86}）。
     *
     * <p>关键差异：{@code RegistrationEvents.init} 在 {@code load} 段、<b>晚于</b>
     * common/sided setup，并且它不是 {@code RegisterEvent} 本身。因此表中 P08 出现两次。
     */
    private static List<Step> neoforge() {
        Framework f = Framework.NEOFORGE;
        return List.of(
            nativeStep(f, LifecycleNode.P00, "begin", "FMLLoader bootstrap",
                "FMLLoader / ModLauncher target",
                MAP, "L39, L48",
                "§1.2 P00–P02：FMLLoader、ModLauncher 与 FML classloading transformer。",
                "运行时 FML service/bootstrap 由精确 FML 11.0.16 artifact 提供，不是分支猜测。"),
            nativeStep(f, LifecycleNode.P01, "begin", "service discovery",
                "FMLLoader 服务/模块层构建",
                MAP, "L39, L48",
                "§1.1：运行时 FML service/bootstrap 与模组扫描由精确 FML artifact 提供。",
                "loader 扩展面，不属于模组作者 API。"),
            nativeStep(f, LifecycleNode.P02, "begin", "transform",
                "FML classloading transformer",
                MAP, "L48",
                "§1.2 P00–P02：FML classloading transformer。",
                "与 Forge 共用 ModLauncher 家族机制，但 artifact 与阶段顺序需按精确版本记录。"),
            nativeStep(f, LifecycleNode.P03, "begin", "discover",
                "FML locator SPI / mods.toml / nested jar",
                MAP, "L49, L97",
                "§1.2 P03：FML 11.0.16 locator SPI、mods.toml、nested jar。",
                "元数据差异同样不可约简。"),
            nativeStep(f, LifecycleNode.P04, "begin", "resolve",
                "FML ModSorter / LoadingModList",
                MAP, "L50",
                "§1.2 P04：FML ModSorter 与 LoadingModList。",
                "解析顺序需按 FML 实现记录，不能套用 Forge 结论。"),
            nativeStep(f, LifecycleNode.P05, "begin", "container",
                "ModContainer / ModList / @Mod / 语言 loader",
                MAP, "L51, L97",
                "§1.2 P05：FML ModContainer、语言 loader、@Mod。",
                "保留容器式模组 + mod bus 模型。"),
            nativeStep(f, LifecycleNode.P06, "begin", "construct",
                "ModLoader.constructMods -> FMLConstructModEvent",
                MAP, "L39, L52",
                "§1.1/§1.2：begin 段先 gather/construct，再进入注册表初始化。",
                "构造与事件分发实现见 FML ModLoader.java；注入 IEventBus 的时机需逐事件记录。"),
            nativeStep(f, LifecycleNode.P07, "begin", "listener registration",
                "注入 IEventBus / @EventBusSubscriber",
                MAP, "L52, L98",
                "§1.2 P06–P07：注入 IEventBus，事件监听注册在构造之后。",
                "NeoForge 的 mod bus 与 game bus 分离，监听注册的目标总线必须显式记录。"),
            nativeStep(f, LifecycleNode.P08, "begin", "registry init",
                "postNewRegistryEvent + GameData.postRegisterEvents + freeze",
                NEO_COMMON, "46-86",
                "begin 段顺序：gather/construct → registry initialization → config load → game bus start。",
                "这是注册表初始化与冻结（P08 在 begin 的第一次出现），"
                    + "与 load 段末尾的 RegistrationEvents.init 不是同一个步骤。"),
            nativeStep(f, LifecycleNode.P11, "begin", "config load",
                "ModConfig / ModConfigSpec / ModContainer.registerConfig",
                NEO_COMMON, "46-86",
                "begin 段在注册表冻结之后读取配置。",
                "配置声明、首次读取与 reload 分开记录；reload 属 P17 子图。"),
            nativeStep(f, LifecycleNode.P11, "begin", "game bus start",
                "game bus start（NeoForge.EVENT_BUS）",
                NEO_COMMON, "46-86",
                "begin 段最后一步是 game bus start。",
                "对比 Forge：BusGroup 在 gather/load/finish 之后才启动（见 FORGE 表 COMPLETE 段），"
                    + "这是“框架内部收尾位置不同”的直接证据。"),
            nativeStep(f, LifecycleNode.P09, "load", "common setup",
                "FMLCommonSetupEvent（parallel dispatch）",
                FML_COMMON_SETUP, "12-26",
                "FML 文档：RegisterEvent 已发生；CommonSetup 先于 sided setup；parallel dispatch。",
                "事件为并行分发，不可直接操作游戏状态；与 Fabric 的 ModInitializer 不同语义。"),
            nativeStep(f, LifecycleNode.P10, "load", "sided setup",
                "FMLClientSetupEvent / FMLDedicatedServerSetupEvent",
                NEO_COMMON, "46-86",
                "load 段顺序：common setup → sided setup → RegistrationEvents.init。",
                "客户端编排为 begin→finish，服务器为 begin→load，不能混说。"),
            step(f, LifecycleNode.P08, "load", "RegistrationEvents.init",
                "NeoForge RegistrationEvents.init",
                MappingStatus.NATIVE, Certainty.SOURCE_CONFIRMED,
                NEO_COMMON, "46-86",
                "load 段在 sided setup 之后调用 RegistrationEvents.init。",
                "§1.1 必须避免的误读：RegistrationEvents.init 晚于 common/sided setup，"
                    + "它不是 RegisterEvent 本身；Forge 没有这个步骤，两家注册/收尾阶段不可认为相同。"),
            nativeStep(f, LifecycleNode.P12, "load", "ENQUEUE_IMC",
                "InterModEnqueueEvent / InterModComms",
                NEO_COMMON, "46-86",
                "load 段：RegistrationEvents.init 之后 IMC enqueue/process。",
                "与 Forge 同名两事件，但前后相邻步骤不同。"),
            nativeStep(f, LifecycleNode.P13, "load", "PROCESS_IMC",
                "InterModProcessEvent",
                NEO_COMMON, "46-86",
                "load 段：IMC enqueue → process。",
                "同 Forge 语义的两事件，仍不得当作 Fabric 的等价能力。"),
            nativeStep(f, LifecycleNode.P14, "load", "load complete",
                "load complete / FMLLoadCompleteEvent",
                NEO_COMMON, "46-86",
                "load 段在 IMC 之后到达 load complete。",
                "loader 加载完成边界；Fabric 没有同语义原生事件。"),
            nativeStep(f, LifecycleNode.P11, "load", "network registry lock",
                "network registry lock（框架内部收尾）",
                NEO_COMMON, "46-86",
                "load 段最后一步是 network registry lock。",
                "这是 load 末尾的框架内部收尾（P11 在 load 的第二次出现），"
                    + "不能据此声称存在模组作者可用的网络注册 API 证据。"),
            step(f, LifecycleNode.P15, "runtime", "game entry",
                "目标游戏 MC hook（未在基线中定位）",
                MappingStatus.UNKNOWN, Certainty.RUNTIME_REQUIRED,
                MAP, "L59",
                "§1.2 P15：同 Forge，需追踪具体 target 的 MC hook。",
                "不得借用 Fabric API 的 CLIENT_STARTED/SERVER_STARTED 推断 FML 侧时点。"),
            nativeStep(f, LifecycleNode.P16, "runtime", "game events",
                "NeoForge.EVENT_BUS + mod bus events / gameplay hooks",
                MAP, "L60, L100",
                "§1.2 P16 / §2.2：NeoForge.EVENT_BUS 与 mod bus 分离。",
                "逐事件比对行为；IEventBus 来自独立 bus 依赖，不是 FML sources jar 本体。"),
            nativeStep(f, LifecycleNode.P17, "runtime", "reload",
                "NeoForge/FML reload 与 config reload hooks（ModConfigEvent.Reloading）",
                MAP, "L61, L99",
                "§1.2 P17：NeoForge/FML reload/config hooks。",
                "reload 是可重复子图；完成可失败，需定义回滚语义。"),
            step(f, LifecycleNode.P18, "shutdown", "stop",
                "server lifecycle / 停止回调（未确认）",
                MappingStatus.UNKNOWN, Certainty.NOT_VERIFIED,
                MAP, "L62",
                "§1.2 P18–P19：需查 FML/NeoForge 与 server lifecycle APIs，不能仅以 AutoCloseable 推导。",
                "在补齐证据前不得声明存在 mod 作者级 shutdown callback。"),
            step(f, LifecycleNode.P19, "shutdown", "process exit",
                "进程最终退出（无 mod API）",
                MappingStatus.UNSUPPORTED, Certainty.SOURCE_CONFIRMED,
                MAP, "L31",
                "§1：P19 不等价于 Mod API shutdown callback。",
                "进程退出不得伪造成作者可见回调。"));
    }

    /**
     * Fabric Loader 0.19.5：Knot 早期链 + 游戏 main + entrypoint
     * （§1.1 第三行、§3.2 后两行）。
     *
     * <p>P12–P13（IMC）、P14（mod-load complete）、P07（通用 Construct 事件）、P08（全局注册阶段）、
     * P11（FML CONFIG_LOAD 等价配置总线）、P16–P18 都没有 Loader 侧的原生等价物，
     * 因此本表里<b>不出现</b>这些节点；缺失状态由 {@link Capability} 逐项登记。
     */
    private static List<Step> fabricLoader() {
        Framework f = Framework.FABRIC_LOADER;
        return List.of(
            nativeStep(f, LifecycleNode.P00, "Knot", "locate provider",
                "Knot locate provider / provider.initialize / GameProvider",
                KNOT, "139-160",
                "Knot 早期顺序：locate provider → classloader → provider.initialize。",
                "Loader 本身的启动引导；ModLauncher 家族没有对应概念。"),
            nativeStep(f, LifecycleNode.P01, "Knot", "classloader",
                "Knot classloader",
                KNOT, "139-160",
                "Knot 建立 classloader 后才进行发现/解析。",
                "环境/模块层模型与 FML 的 IModuleLayerManager 不同。"),
            nativeStep(f, LifecycleNode.P03, "Knot", "discover",
                "ModCandidateFinder / ModDiscoverer / fabric.mod.json",
                MAP, "L49, L108",
                "§1.1/§1.2 P03：Loader discover，元数据 fabric.mod.json。",
                "fabric.mod.json 的依赖语义与 mods.toml 不通用，需分别解析。"),
            nativeStep(f, LifecycleNode.P04, "Knot", "resolve",
                "ModResolver / ModSolver",
                MAP, "L50",
                "§1.2 P04：candidate priority 与依赖求解。",
                "解析算法与 Forge 的 ModSorter 不同，候选选择顺序需单独记录。"),
            nativeStep(f, LifecycleNode.P05, "Knot", "load/freeze",
                "Loader discover/resolve/load/freeze -> ModContainer",
                KNOT, "139-160",
                "Knot 早期顺序：Loader discover/resolve/load/freeze。",
                "加载并冻结容器，之后才做类变换。"),
            nativeStep(f, LifecycleNode.P02, "Knot", "class tweaker",
                "ClassTweaker / access widener",
                KNOT, "139-160",
                "load/freeze→class tweaker。",
                "AW/ClassTweaker 与 Forge AT 的规则、命名空间与修改能力不同。"),
            nativeStep(f, LifecycleNode.P02, "Knot", "mixin bootstrap",
                "Mixin bootstrap/config",
                KNOT, "139-160",
                "class tweaker→Mixin bootstrap/config。",
                "Mixin 属独立技术链，必须单独登记阶段顺序与失败策略。"),
            nativeStep(f, LifecycleNode.P02, "Knot", "transformer init",
                "FabricTransformer / transformer init",
                KNOT, "139-160",
                "Mixin bootstrap→transformers。",
                "与 Mixin 引导相邻但不同阶段，不能合并成一次性的“预启动事件”。"),
            nativeStep(f, LifecycleNode.P02, "Knot", "unlock classpath",
                "unlock classpath",
                KNOT, "139-160",
                "transformers→unlock classpath→preLaunch。",
                "解锁后类加载能力回退，属一次性引导阶段。"),
            nativeStep(f, LifecycleNode.P06, "Knot", "preLaunch",
                "PreLaunchEntrypoint",
                KNOT, "139-160",
                "unlock classpath→preLaunch。",
                "preLaunch 早于游戏 main 与 main/client/server entrypoints（§1.1）；"
                    + "Loader 没有通用 Construct 事件。"),
            nativeStep(f, LifecycleNode.P15, "launch", "minecraft main",
                "provider launch Minecraft main",
                FABRIC_HOOKS, "45-65",
                "provider 启动 Minecraft main，游戏 hook 随后调用 entrypoints。",
                "游戏 main 与 Loader 引导是两段；loader 完成边界不在游戏启动里。"),
            step(f, LifecycleNode.P09, "launch", "main entrypoint",
                "ModInitializer.onInitialize()",
                MappingStatus.APPROX, Certainty.SOURCE_CONFIRMED,
                FABRIC_HOOKS, "45-65",
                "游戏 hook 在 main 之后调用 main + client 或 main + server entrypoints。",
                "§1.2 P09：只标 approx，绝非同语义事件——线程（按 entrypoint storage 顺序、"
                    + "调用方线程）、是否可访问游戏状态、延迟工作队列都与 FMLCommonSetupEvent 不同；"
                    + "也不能把它等同 FML 的 CONSTRUCT 或 COMMON_SETUP。"),
            step(f, LifecycleNode.P10, "launch", "client/server entrypoint",
                "ClientModInitializer / DedicatedServerModInitializer",
                MappingStatus.APPROX, Certainty.SOURCE_CONFIRMED,
                FABRIC_HOOKS, "45-65",
                "客户端 main→client；专服 main→server。",
                "§1.2 P10：名称近似，触发时机仍需运行时行为矩阵验证；"
                    + "与 FMLClientSetupEvent/FMLDedicatedServerSetupEvent 不是同一时刻。"));
    }

    /**
     * Fabric API 26.2：模块家族按 §2.3“Fabric API 家族映射到链表”归类。
     *
     * <p>这里登记的都是<b>模块/家族**级**</b>结论；基线 §2.3 明确这些只是模块清单，
     * 不是逐符号枚举，因此每条都保留了“需逐 API 记录”的说明。
     */
    private static List<Step> fabricApi() {
        Framework f = Framework.FABRIC_API;
        return List.of(
            nativeStep(f, LifecycleNode.P05, "module", "base types",
                "fabric-api-base 基础事件/通用类型",
                MAP, "L170, L118",
                "§2.3 P03–P05：fabric-api-base 提供基础事件与通用类型。",
                "模组自身 metadata/entrypoint 由 Loader API 提供，不在 Fabric API 侧。"),
            nativeStep(f, LifecycleNode.P06, "module", "module initializer",
                "各模块 manifest 的 initializer/mixin 声明",
                MAP, "L171",
                "§2.3 P06–P07：fabric-transitive-access-wideners-v1 与各模块 manifest 声明。",
                "Mixin/class-tweaker 接入属 Loader 与 Mixin 技术链。"),
            step(f, LifecycleNode.P08, "module", "content registries",
                "fabric-object-builder-api-v1 / content-registries-v0 / item-api / tag-api / recipe-api",
                MappingStatus.APPROX, Certainty.SOURCE_CONFIRMED,
                MAP, "L172, L53",
                "§2.3 P08–P11 列出内容注册类模块；§1.2 P08 说明 Fabric 无等价全局 FML 阶段。",
                "按具体注册 API 标记状态，不声称存在一个等价的全局注册总阶段；"
                    + "注册窗口、注册表类型、重复/冻结行为与动态注册支持必须逐 API 记录。"),
            nativeStep(f, LifecycleNode.P10, "module", "client modules",
                "fabric-key-mapping-api-v1 / screen-api / sound-api / model-loading-api / renderer-api",
                MAP, "L175",
                "§2.3 P10/P16/P17 行：客户端专属模块清单。",
                "客户端专属模块与端侧 setup 近似但不同时刻，需运行时验证。"),
            nativeStep(f, LifecycleNode.P15, "module", "game started",
                "fabric-lifecycle-events-v1 SERVER_STARTED / CLIENT_STARTED",
                FABRIC_LIFECYCLE, "31-78",
                "§3.2：started/stopping/stopped 属游戏实例生命周期。",
                "这是游戏端已启动、接近首 tick，不是 Loader 的 mod-load complete；"
                    + "client/server/integrated server 必须区分。"),
            nativeStep(f, LifecycleNode.P16, "module", "gameplay events",
                "fabric-lifecycle-events-v1 / entity-events / networking / command / interaction",
                MAP, "L173",
                "§2.3 P16 行：运行期事件模块家族清单。",
                "Event<T> 的 array-backed invoker 与可排序 phase 和 Forge priority/取消/继承语义不同，"
                    + "不能假装同构；逐事件比对行为。"),
            nativeStep(f, LifecycleNode.P17, "module", "reload",
                "fabric-resource-loader-v1 / fabric-resource-conditions-api-v1",
                MAP, "L174",
                "§2.3 P17 行：资源 reload 与资源条件模块（deprecated v0）。",
                "reload 是可重复子图，失败必须定义回滚/资源替换语义。"),
            nativeStep(f, LifecycleNode.P18, "module", "game stopping",
                "SERVER_STOPPING / SERVER_STOPPED / CLIENT_STOPPING",
                FABRIC_LIFECYCLE, "31-78",
                "§3.2：stop 属游戏实例生命周期，没有被等同进程退出。",
                "stop、world unload、client stop、process exit 必须分开；P19 进程退出没有 mod API。"));
    }
}
