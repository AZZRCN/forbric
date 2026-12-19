package dev.forbric.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 一条能力映射：某个平台的某类能力，绑定到一个规范生命周期节点上的结论。
 *
 * <p>这是适配器层唯一需要的“工作清单”视图：
 * <ul>
 *   <li>状态为 {@link MappingStatus#NATIVE} 的能力可以直接据此实现；</li>
 *   <li>{@link MappingStatus#APPROX} / {@link MappingStatus#UNSUPPORTED} /
 *       {@link MappingStatus#UNKNOWN} 必须在 {@link #note()} 里写清差异或缺失原因
 *       （构造器强制要求非空说明，对应基线 §1.3 第 2 条“空白不代表不支持”）；</li>
 *   <li>{@link MappingStatus#SYNTHETIC} 必须写明触发条件、依赖节点与重复/失败行为
 *       （基线 §3.1）。</li>
 * </ul>
 *
 * <p>数据来源：基线 §1.2 跨框架节点映射表与 §2.1/§2.2/§2.3 的接口/模块清单。
 * 基线只给出“家族级”结论的地方，状态一律记 {@link MappingStatus#UNKNOWN}，
 * 绝不用 Forge 的结论去推断 NeoForge 或 Fabric——§1.2 的 {@code —} 记
 * {@link MappingStatus#UNSUPPORTED}，并显式说明为什么近似物不等价
 * （例如 {@code ObjectShare} 不是 IMC 等价物）。
 *
 * @param kind         能力类别
 * @param framework    提供该能力的平台
 * @param symbol       相关的公开符号/事件/入口点（家族级结论可写家族名）
 * @param lifecycleNode 绑定的主要触发节点
 * @param status       映射状态
 * @param side         生效端
 * @param evidence     证据锚点
 * @param note         兼容性说明：差异、缺失原因或 synthetic 的触发定义
 */
public record Capability(
        CapabilityKind kind,
        Framework framework,
        String symbol,
        LifecycleNode lifecycleNode,
        MappingStatus status,
        Side side,
        SourceEvidence evidence,
        String note) {

    /** 紧凑构造器：归一化 null，并强制非 NATIVE 状态必须给出说明。 */
    public Capability {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(framework, "framework");
        symbol = Objects.requireNonNullElse(symbol, "");
        lifecycleNode = Objects.requireNonNullElse(lifecycleNode, LifecycleNode.UNMAPPED);
        status = Objects.requireNonNullElse(status, MappingStatus.UNKNOWN);
        side = Objects.requireNonNullElse(side, Side.UNKNOWN);
        evidence = Objects.requireNonNullElseGet(evidence, SourceEvidence::none);
        note = Objects.requireNonNullElse(note, "");
        if (status != MappingStatus.NATIVE && note.isBlank()) {
            throw new IllegalArgumentException(
                    "非 NATIVE 能力必须给出非空说明（" + framework + "/" + kind + " 状态=" + status + "）");
        }
    }

    /** 该能力是否可以直接进入融合实现。 */
    public boolean implementationReady() {
        return status.usableForImplementation();
    }

    /** 该能力是否必须由适配器显式暴露差异。 */
    public boolean requiresAdapterDisclosure() {
        return status == MappingStatus.APPROX || status == MappingStatus.UNSUPPORTED
                || status == MappingStatus.UNKNOWN;
    }

    /** 是否是需要适配器处理的“非 NATIVE”工作项。 */
    public boolean isAdapterWorkItem() {
        return status != MappingStatus.NATIVE;
    }

    // ------------------------------------------------------------------
    // 登记表
    // ------------------------------------------------------------------

    /**
     * 能力登记表/查找入口。
     *
     * <p>本模块的交付文件清单被冻结为五个文件（{@code LifecycleGraph}、{@code LifecycleCatalog}、
     * {@code CapabilityKind}、{@code Capability} 与自检类），因此登记表以嵌套类型的形式与
     * {@link Capability} 同文件声明，而不是另开 {@code CapabilityModel.java}。
     * {@link Capability} 上同时提供同名转发方法，便于调用方按
     * {@code Capability.forFramework(...)} 使用。
     */
    public static final class CapabilityModel {

        private static final List<Capability> ALL = List.copyOf(entries());
        private static final Map<Framework, List<Capability>> BY_FRAMEWORK = indexByFramework();
        private static final Map<Framework, Map<CapabilityKind, Capability>> BY_KEY = indexByKey();

        private CapabilityModel() {
        }

        /** 全部登记项。 */
        public static List<Capability> all() {
            return ALL;
        }

        /** 全部<b>非 NATIVE</b> 登记项，即适配器工作项（先按平台、再按能力类别排序）。 */
        public static List<Capability> nonNative() {
            List<Capability> result = new ArrayList<>();
            for (Capability capability : ALL) {
                if (capability.isAdapterWorkItem()) {
                    result.add(capability);
                }
            }
            result.sort(Comparator
                    .comparingInt((Capability capability) -> capability.framework().ordinal())
                    .thenComparingInt(capability -> capability.kind().ordinal()));
            return List.copyOf(result);
        }

        /** 某平台的全部能力登记项，按能力类别声明顺序。 */
        public static List<Capability> forFramework(Framework framework) {
            Objects.requireNonNull(framework, "framework");
            return BY_FRAMEWORK.getOrDefault(framework, List.of());
        }

        /** 按 (平台, 能力类别) 查找唯一登记项。 */
        public static Optional<Capability> capabilityOf(Framework framework, CapabilityKind kind) {
            Objects.requireNonNull(framework, "framework");
            Objects.requireNonNull(kind, "kind");
            return Optional.ofNullable(BY_KEY.getOrDefault(framework, Map.of()).get(kind));
        }

        /** 是否已登记该 (平台, 能力类别) 组合。 */
        public static boolean knows(Framework framework, CapabilityKind kind) {
            return capabilityOf(framework, kind).isPresent();
        }

        private static Map<Framework, List<Capability>> indexByFramework() {
            Map<Framework, List<Capability>> result = new EnumMap<>(Framework.class);
            for (Framework framework : Framework.values()) {
                List<Capability> list = new ArrayList<>();
                for (Capability capability : ALL) {
                    if (capability.framework() == framework) {
                        list.add(capability);
                    }
                }
                result.put(framework, List.copyOf(list));
            }
            return Collections.unmodifiableMap(result);
        }

        private static Map<Framework, Map<CapabilityKind, Capability>> indexByKey() {
            Map<Framework, Map<CapabilityKind, Capability>> result = new EnumMap<>(Framework.class);
            for (Map.Entry<Framework, List<Capability>> entry : BY_FRAMEWORK.entrySet()) {
                Map<CapabilityKind, Capability> byKind = new LinkedHashMap<>();
                for (Capability capability : entry.getValue()) {
                    Capability previous = byKind.put(capability.kind(), capability);
                    if (previous != null) {
                        throw new IllegalStateException("重复的能力登记: "
                                + entry.getKey() + "/" + capability.kind());
                    }
                }
                result.put(entry.getKey(), Collections.unmodifiableMap(byKind));
            }
            return Collections.unmodifiableMap(result);
        }
    }

    /** 转发：全部登记项。 */
    public static List<Capability> all() {
        return CapabilityModel.all();
    }

    /** 转发：全部非 NATIVE 工作项。 */
    public static List<Capability> nonNative() {
        return CapabilityModel.nonNative();
    }

    /** 转发：某平台的全部登记项。 */
    public static List<Capability> forFramework(Framework framework) {
        return CapabilityModel.forFramework(framework);
    }

    /** 转发：按 (平台, 能力类别) 查找。 */
    public static Optional<Capability> capabilityOf(Framework framework, CapabilityKind kind) {
        return CapabilityModel.capabilityOf(framework, kind);
    }

    // ------------------------------------------------------------------
    // 数据登记
    // ------------------------------------------------------------------

    private static final String MAP = "JE26.2-lifecycle-interface-map.md";

    private static Capability nativeCap(Framework framework, CapabilityKind kind, LifecycleNode node,
            String symbol, Side side, String lines, String claim, String note) {
        return new Capability(kind, framework, symbol, node, MappingStatus.NATIVE, side,
                SourceEvidence.of(MAP, lines, claim), note);
    }

    private static Capability cap(Framework framework, CapabilityKind kind, LifecycleNode node,
            MappingStatus status, String symbol, Side side, String lines, String claim, String note) {
        return new Capability(kind, framework, symbol, node, status, side,
                SourceEvidence.of(MAP, lines, claim), note);
    }

    private static List<Capability> entries() {
        return List.of(
            // ---------------- Forge ----------------
            nativeCap(Framework.FORGE, CapabilityKind.EVENT_BUS, LifecycleNode.P16,
                "MinecraftForge.EVENT_BUS / BusGroup / EventBus / IEventBus / @SubscribeEvent",
                Side.COMMON, "L60, L88",
                "§1.2 P16 / §2.1：Forge EventBus 与游戏 hooks。",
                "priority、取消、事件继承与 BusGroup wrapper 都是语义的一部分；"
                    + "不能与 Fabric Event<T> 或 NeoForge 双总线模型合并成一个接口。"),
            nativeCap(Framework.FORGE, CapabilityKind.REGISTRY, LifecycleNode.P08,
                "RegisterEvent / DeferredRegister / RegistryObject / @ObjectHolder",
                Side.COMMON, "L53, L87",
                "§1.2 P08：注册表事件与对象注册；§2.1 列出 DeferredRegister/RegistryObject。",
                "注册窗口是 RegisterEvent 内；但 §1.1 明确 RegisterEvent 的实际注入时点必须靠"
                    + "运行跟踪定位，不能只从 FML 状态表推定，故时机字段在 Catalog 中标为 source-inferred。"),
            nativeCap(Framework.FORGE, CapabilityKind.CONFIG, LifecycleNode.P11,
                "FML CONFIG_LOAD / ModConfig / IConfigSpec / IConfigEvent",
                Side.COMMON, "L56, L87",
                "§1.2 P11：FML CONFIG_LOAD、ModConfig 与框架后置收尾。",
                "config declaration、first load 与 reload 必须分开记录；reload 属 P17 子图。"),
            nativeCap(Framework.FORGE, CapabilityKind.TRANSFORM, LifecycleNode.P02,
                "ITransformationService / ILaunchPluginService / INameMappingService",
                Side.ANY, "L48, L84",
                "§1.2 P00–P02：转换服务注册与 launch plugins。",
                "转换是横切阶段，必须另立 pipeline 并记录 namespace、冲突与失败策略。"),
            nativeCap(Framework.FORGE, CapabilityKind.ENTRYPOINT, LifecycleNode.P05,
                "@Mod / ModContainer / ModList / IModLanguageProvider",
                Side.COMMON, "L51, L85",
                "§1.2 P05：容器式模组与语言适配器建档。",
                "容器 + mod bus 模型与 Fabric 的 metadata entrypoint 模型不同，需同时保留。"),
            nativeCap(Framework.FORGE, CapabilityKind.INTERMOD, LifecycleNode.P12,
                "InterModEnqueueEvent -> InterModProcessEvent / InterModComms",
                Side.COMMON, "L57, L86",
                "§1.2 P12–P13：InterModEnqueueEvent → InterModProcessEvent。",
                "P12→P13 有源码证实的先后约束；Fabric 侧没有等价能力，不得自动映射。"),
            nativeCap(Framework.FORGE, CapabilityKind.RELOAD, LifecycleNode.P17,
                "AddReloadListenerEvent / Minecraft reload listener callback",
                Side.COMMON, "L61, L89",
                "§1.2 P17 / §2.1：reload listener callback 基于 Minecraft listener 接口。",
                "reload 是可重复子图（Repeatability=PER_RELOAD/REPEATABLE），完成可失败，"
                    + "必须定义回滚与资源替换语义。"),
            nativeCap(Framework.FORGE, CapabilityKind.LIFECYCLE_HOOK, LifecycleNode.P14,
                "FMLLoadCompleteEvent / IModStateProvider / IModStateTransition / IModBusEvent",
                Side.COMMON, "L58, L86",
                "§1.2 P14 与 §3.2：Forge 状态机 GATHER/LOAD/COMPLETE/ERROR/DONE，FMLLoadCompleteEvent 为完成边界。",
                "setup 阶段是 parallel transition（Threading=PARALLEL）并有 deferred work queue，"
                    + "线程语义必须随能力一起记录。"),
            nativeCap(Framework.FORGE, CapabilityKind.RESOURCE_PACK, LifecycleNode.P17,
                "AddPackFindersEvent",
                Side.COMMON, "L89",
                "§2.1 资源/其他服务：AddPackFindersEvent 属客户端 reload 注册事件族。",
                "注册窗口与 reload 完成语义需逐事件记录。"),
            cap(Framework.FORGE, CapabilityKind.NETWORK, LifecycleNode.P16,
                MappingStatus.UNKNOWN, "未登记具体符号",
                Side.UNKNOWN, "L89",
                "§2.1 只把“网络”列为 Forge API 家族之一，未给出符号、注册窗口或阶段。",
                "资料不足：基线没有 Forge 网络能力的符号、注册窗口、线程或阶段锚点，"
                    + "在补齐证据前不得作为实现前提，也不得据 NeoForge 的 network registry lock 推断。"),
            nativeCap(Framework.FORGE, CapabilityKind.MOD_METADATA, LifecycleNode.P03,
                "META-INF/mods.toml / ModFile / ModList",
                Side.ANY, "L49, L85",
                "§1.2 P03 / §2.1：mods.toml 与 ModFile/ModList。",
                "元数据不可简化成 id/name/version；依赖 kind、环境、嵌套坐标与能力条件必须保留。"),
            nativeCap(Framework.FORGE, CapabilityKind.ACCESS_WIDENING, LifecycleNode.P02,
                "META-INF/accesstransformer.cfg（forge-accesstransformers / ModLauncher）",
                Side.ANY, "L48, L84",
                "§2.1：AT 文本配置 accesstransformer.cfg，不是注解 API。",
                "AT 规则与命名空间和 Fabric AW/ClassTweaker 不同，需独立 transform pipeline。"),
            cap(Framework.FORGE, CapabilityKind.SHUTDOWN, LifecycleNode.P18,
                MappingStatus.UNKNOWN, "未确认统一作者级 shutdown callback",
                Side.UNKNOWN, "L62",
                "§1.2 P18–P19：逐事件/子系统确认；未确认存在统一作者级 shutdown callback。",
                "资料不足：stop、world unload、client stop 与 process exit 必须分开；"
                    + "不得以 AutoCloseable 或流程推断补齐作者级停机回调。"),

            // ---------------- NeoForge / FML ----------------
            nativeCap(Framework.NEOFORGE, CapabilityKind.EVENT_BUS, LifecycleNode.P16,
                "NeoForge.EVENT_BUS + mod bus / net.neoforged.bus.api.IEventBus",
                Side.COMMON, "L60, L100",
                "§1.2 P16 / §2.2：NeoForge.EVENT_BUS 与 mod bus 事件。",
                "mod bus 与 game bus 分离是语义的一部分；且 IEventBus 来自独立 bus API 依赖，"
                    + "不属于 FML sources jar 本体。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.REGISTRY, LifecycleNode.P08,
                "RegisterEvent / DeferredRegister / DeferredHolder / RegistrationEvents.init / GameData",
                Side.COMMON, "L39, L99",
                "§1.1/§2.2：NeoForge RegisterEvent、DeferredRegister/Holder、RegistrationEvents、GameData。",
                "关键差异：RegistrationEvents.init 晚于 common/sided setup，且它不是 RegisterEvent 本身；"
                    + "begin 段还有注册表初始化 + freeze。Forge 没有这个步骤，两家收尾阶段不可认为相同。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.CONFIG, LifecycleNode.P11,
                "ModContainer.registerConfig / ModConfig / ModConfigSpec / ModConfigEvent",
                Side.COMMON, "L39, L99",
                "§1.1：begin 段在注册表冻结后读取配置；§2.2 列出 registerConfig 与 ModConfig。",
                "config load 在 begin，而 Forge 的 CONFIG_LOAD 在 LOAD 状态机段内；"
                    + "registry/config/game bus/network registry 的收尾在 NeoForge 是分别发生的。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.TRANSFORM, LifecycleNode.P02,
                "FML classloading transformer（ModLauncher 家族）",
                Side.ANY, "L39, L48",
                "§1.2 P00–P02：FMLLoader、ModLauncher 与 FML classloading transformer。",
                "与 Forge 同家族机制但由精确 FML 11.0.16 artifact 提供；阶段顺序需按该版本记录。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.ENTRYPOINT, LifecycleNode.P05,
                "@Mod / ModContainer / FML 语言 loader",
                Side.COMMON, "L51, L97",
                "§1.2 P05 / §2.2：FML ModContainer、语言 loader、@Mod。",
                "容器 + mod bus 事件分发与 Fabric entrypoint/lazy 实例模型不同。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.INTERMOD, LifecycleNode.P12,
                "InterModEnqueueEvent -> InterModProcessEvent / InterModComms",
                Side.COMMON, "L57, L98",
                "§1.2 P12–P13：FML 同名两事件与 InterModComms。",
                "事件名与 Forge 相同，但相邻阶段（RegistrationEvents.init、network registry lock）不同，"
                    + "不能把两家收尾顺序当成同一件事。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.RELOAD, LifecycleNode.P17,
                "NeoForge/FML reload 与配置重载（ModConfigEvent.Reloading）",
                Side.COMMON, "L61, L99",
                "§1.2 P17：NeoForge/FML reload/config hooks。",
                "可重复子图；reload 完成可失败并需定义回滚/资源替换语义。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.LIFECYCLE_HOOK, LifecycleNode.P14,
                "FMLLoadCompleteEvent / FML begin-load 编排（客户端 begin->finish）",
                Side.COMMON, "L39, L98",
                "§1.1：服务器 begin→load，客户端 begin→finish；§3.2 CommonModLoader.java:46-86。",
                "端侧编排不同：客户端把收尾拆成 finish，不能与专服的连续流程混说。"),
            cap(Framework.NEOFORGE, CapabilityKind.RESOURCE_PACK, LifecycleNode.P17,
                MappingStatus.UNKNOWN, "未登记具体符号",
                Side.UNKNOWN, "L100",
                "§2.2 只把“资源”列为 NeoForge API 家族之一，未给出符号或阶段锚点。",
                "资料不足：不得借用 Forge 的 AddPackFindersEvent 推断 NeoForge 侧能力。"),
            cap(Framework.NEOFORGE, CapabilityKind.NETWORK, LifecycleNode.P14,
                MappingStatus.UNKNOWN, "network registry lock（框架内部收尾）",
                Side.UNKNOWN, "L39",
                "§1.1：load 段最后一步是 network registry lock。",
                "只证实了框架内部的网络收尾发生在 P14 之后，§2.2 未给出模组作者网络 API 的"
                    + "符号、注册窗口或线程证据，因此不能作为实现前提。"),
            nativeCap(Framework.NEOFORGE, CapabilityKind.MOD_METADATA, LifecycleNode.P03,
                "META-INF/mods.toml / nested jar / FML locator SPI",
                Side.ANY, "L49, L97",
                "§1.2 P03 / §2.2：FML locator SPI、mods.toml、nested jar。",
                "嵌套坐标与依赖 kind 必须保留；格式与 fabric.mod.json 不通用。"),
            cap(Framework.NEOFORGE, CapabilityKind.ACCESS_WIDENING, LifecycleNode.P02,
                MappingStatus.UNKNOWN, "未登记",
                Side.UNKNOWN, "L48",
                "§1.2 P00–P02 的 NeoForge 单元格只写 FMLLoader/ModLauncher/transformer，未列 AT/AW。",
                "资料不足：基线未登记 NeoForge 的访问拓宽能力，不得据 Forge 的 AT 结论直接推断。"),
            cap(Framework.NEOFORGE, CapabilityKind.SHUTDOWN, LifecycleNode.P18,
                MappingStatus.UNKNOWN, "未确认 mod 作者级停止回调",
                Side.UNKNOWN, "L62",
                "§1.2 P18–P19：需查 FML/NeoForge 与 server lifecycle APIs；不能仅以 AutoCloseable 推导。",
                "资料不足：在补齐证据前不得声明存在作者级 shutdown callback。"),

            // ---------------- Fabric Loader ----------------
            cap(Framework.FABRIC_LOADER, CapabilityKind.EVENT_BUS, LifecycleNode.P16,
                MappingStatus.UNSUPPORTED, "Loader 本体无事件总线",
                Side.UNKNOWN, "L108, L251",
                "§2.3 Loader 公共核心类型清单中没有事件原语；§4.3 把 Event<T> 归为 Fabric API。",
                "Loader 明确不提供事件总线；Event<T>（fabric-api-base，array-backed invoker + 可排序 phase）"
                    + "见 FABRIC_API 的登记项，不能据此认为 Fabric 平台整体没有事件能力。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.REGISTRY, LifecycleNode.P08,
                MappingStatus.UNSUPPORTED, "无等价全局注册阶段",
                Side.UNKNOWN, "L53",
                "§1.2 P08：Fabric 无等价全局 FML 阶段，内容注册按具体注册 API 标记。",
                "Loader 没有全局注册表事件；不得为 Fabric 合成一个“注册总阶段”后假装一致，"
                    + "内容注册能力见 FABRIC_API 的 REGISTRY 条目。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.CONFIG, LifecycleNode.P11,
                MappingStatus.UNSUPPORTED, "无 FML CONFIG_LOAD 等价配置总线",
                Side.UNKNOWN, "L56",
                "§1.2 P11：Loader 本身没有与 FML CONFIG_LOAD 全等的配置总线。",
                "无等价能力；配置声明/读取/重载三段在 Fabric 侧没有统一入口，"
                    + "任何统一配置抽象都必须标 synthetic。"),
            nativeCap(Framework.FABRIC_LOADER, CapabilityKind.TRANSFORM, LifecycleNode.P02,
                "Knot / FabricTransformer / class tweaker",
                Side.ANY, "L40, L230",
                "§1.1/§3.2：load/freeze→class tweaker→Mixin→transformers→unlock（Knot.java:139-160）。",
                "阶段顺序有源码锚点；Mixin 引导与 transformer 初始化是相邻但不同的阶段。"),
            nativeCap(Framework.FABRIC_LOADER, CapabilityKind.ENTRYPOINT, LifecycleNode.P06,
                "PreLaunchEntrypoint / ModInitializer / ClientModInitializer / LanguageAdapter / EntrypointContainer",
                Side.COMMON, "L40, L109",
                "§1.1/§2.3：preLaunch 早于游戏 main 与 main/client/server entrypoints。",
                "两段式：preLaunch 在游戏 main 之前，main/client/server entrypoint 在 main 之后；"
                    + "ModInitializer 只是 FML COMMON_SETUP 的 approx，entrypoint 按 storage 顺序在调用方线程执行。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.INTERMOD, LifecycleNode.P12,
                MappingStatus.UNSUPPORTED, "无原生 IMC 等价能力",
                Side.UNKNOWN, "L57",
                "§1.2 P12–P13：Fabric 为 — 原生等价；ObjectShare 仅是共享对象存储，不等价 IMC。",
                "明确不支持：ObjectShare 没有 IMC 的发送/处理阶段语义与时点，"
                    + "在没有统一 IMC adapter 之前不得自动映射；跨模组通信只能用 synthetic adapter。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.RELOAD, LifecycleNode.P17,
                MappingStatus.UNSUPPORTED, "Loader 无 reload API",
                Side.UNKNOWN, "L174",
                "§2.3 P17 行：资源 reload 属 fabric-resource-loader-v1（Fabric API）。",
                "Loader 本体不提供资源 reload；能力见 FABRIC_API 的 RELOAD 条目。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.LIFECYCLE_HOOK, LifecycleNode.P14,
                MappingStatus.UNSUPPORTED, "无 mod-load-complete 事件（—）",
                Side.UNKNOWN, "L58",
                "§1.2 P14：Fabric 为 —；SERVER_STARTED/CLIENT_STARTED 属游戏启动，不是加载器完成。",
                "明确没有同语义原生事件；融合层若提供必须标 synthetic 并声明触发定义"
                    + "（见 SHARED 的 LIFECYCLE_HOOK 条目）。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.RESOURCE_PACK, LifecycleNode.P17,
                MappingStatus.UNSUPPORTED, "Loader 无资源包注册能力",
                Side.UNKNOWN, "L174",
                "§2.3 模块清单中没有 Loader 侧资源包注册 API（P17 行只有 resource loader 模块）。",
                "Loader 无等价入口；不得据 Forge 的 AddPackFindersEvent 推断。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.NETWORK, LifecycleNode.P16,
                MappingStatus.UNSUPPORTED, "Loader 无网络 API",
                Side.UNKNOWN, "L173",
                "§2.3 P16 行：fabric-networking-api-v1 属 Fabric API 模块家族。",
                "Loader 本体不提供网络通道；能力见 FABRIC_API 的 NETWORK 条目。"),
            nativeCap(Framework.FABRIC_LOADER, CapabilityKind.MOD_METADATA, LifecycleNode.P03,
                "fabric.mod.json / ModMetadata / ModCandidateFinder / ModOrigin",
                Side.ANY, "L49, L108",
                "§1.2 P03 / §2.3：fabric.mod.json 声明依赖、入口点、mixin、AW/class tweaker。",
                "与 mods.toml 的依赖语义、可选性表达与嵌套坐标不同，必须分别解析。"),
            nativeCap(Framework.FABRIC_LOADER, CapabilityKind.ACCESS_WIDENING, LifecycleNode.P02,
                "access widener / class tweaker（fabric-transitive-access-wideners-v1）",
                Side.ANY, "L171, L230",
                "§2.3 P06–P07 行列出 fabric-transitive-access-wideners-v1；§3.2 Knot.java:139-160 给出 class tweaker 阶段。",
                "AW/ClassTweaker 与 Forge AT 的规则、命名空间与修改能力不同，"
                    + "不能共用一套转换规则；优先独立 transform pipeline。"),
            cap(Framework.FABRIC_LOADER, CapabilityKind.SHUTDOWN, LifecycleNode.P18,
                MappingStatus.UNSUPPORTED, "Loader 无作者级 shutdown 回调",
                Side.UNKNOWN, "L62, L232",
                "§3.2：SERVER_STOPPING/STOPPED、CLIENT_STOPPING 属 Fabric API 游戏实例生命周期。",
                "Loader 本体没有停机回调；且这些事件也未被等同进程退出，"
                    + "进程退出没有 mod API（见 FABRIC_API 的 SHUTDOWN 条目）。"),

            // ---------------- Fabric API ----------------
            nativeCap(Framework.FABRIC_API, CapabilityKind.EVENT_BUS, LifecycleNode.P16,
                "fabric-api-base Event<T> / EventFactory（array-backed invoker，可排序 phase）",
                Side.COMMON, "L60, L251",
                "§2.3：事件原语在 fabric-api-base；§4.3 说明 Event<T> 的 invoker 与 phase 排序。",
                "与 Forge 的 priority/取消/事件继承、NeoForge 的双总线模型不同构；"
                    + "多数回调为 void，只有少数带 ActionResult 一类返回值。"),
            cap(Framework.FABRIC_API, CapabilityKind.REGISTRY, LifecycleNode.P08,
                MappingStatus.APPROX, "fabric-object-builder-api-v1 / content-registries-v0 / item-api / tag-api / recipe-api",
                Side.COMMON, "L53, L172",
                "§1.2 P08：按具体注册 API 标记，不声称有一个等价总阶段；§2.3 P08–P11 行给出模块家族。",
                "APPROX 的实质差异：没有统一注册总阶段与统一注册窗口，注册表类型、"
                    + "重复/冻结行为与动态注册支持必须逐 API 记录，模块可跨多个节点。"),
            cap(Framework.FABRIC_API, CapabilityKind.CONFIG, LifecycleNode.P11,
                MappingStatus.UNSUPPORTED, "模块完整清单中没有配置模块",
                Side.UNKNOWN, "L115, L56",
                "§2.3 声明“以下为 fabric-api/settings.gradle 的模块级完整清单”，其中没有配置模块；§1.2 P11 也说明没有 FML CONFIG_LOAD 全等总线。",
                "明确无等价能力（依据模块清单被声明为完整）；统一配置抽象必须标 synthetic。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.TRANSFORM, LifecycleNode.P02,
                "各 Fabric API 模块 manifest 的 mixin 声明",
                Side.ANY, "L171",
                "§2.3 P06–P07 行：各模块 manifest 的 initializer/mixin 声明。",
                "Mixin/class-tweaker 接入属 Loader 与 Mixin 技术链，Fabric API 只声明配置。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.ENTRYPOINT, LifecycleNode.P06,
                "fabric-api-base 与各模块 manifest 的 initializer 声明",
                Side.COMMON, "L170",
                "§2.3 P03–P05 行：模组自身 metadata/entrypoint 由 Loader API 提供，API 模块用 manifest 声明自身 initializer。",
                "与 Loader 的 entrypoint 契约共用实现，但 Fabric API 不定义新的入口点语义。"),
            cap(Framework.FABRIC_API, CapabilityKind.INTERMOD, LifecycleNode.P12,
                MappingStatus.UNSUPPORTED, "无 IMC 等价能力（ObjectShare 不等价）",
                Side.UNKNOWN, "L57",
                "§1.2 P12–P13：Fabric 为 — 原生等价；ObjectShare 仅是共享对象存储。",
                "明确不支持：ObjectShare 没有发送/处理阶段与失败语义，不得冒充 IMC；"
                    + "跨模组消息只能通过 synthetic adapter 提供。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.RELOAD, LifecycleNode.P17,
                "fabric-resource-loader-v1 / fabric-resource-conditions-api-v1",
                Side.COMMON, "L174, L61",
                "§2.3 P17 行：资源 reload 与资源条件模块（含 deprecated resource-loader-v0）。",
                "可重复子图（PER_RELOAD）；reload 完成可失败，必须定义回滚/资源替换语义；"
                    + "deprecated v0 与 v1 需分别登记。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.LIFECYCLE_HOOK, LifecycleNode.P15,
                "fabric-lifecycle-events-v1 SERVER_STARTED / CLIENT_STARTED",
                Side.COMMON, "L232, L59",
                "§3.2/§1.2 P15：started 属游戏实例生命周期，接近首 tick。",
                "这是游戏实例生命周期，不是 Loader 的 mod-load complete；"
                    + "client/server/integrated server 必须区分，stopping/stopped 见 SHUTDOWN 条目。"),
            cap(Framework.FABRIC_API, CapabilityKind.RESOURCE_PACK, LifecycleNode.P17,
                MappingStatus.UNKNOWN, "未登记具体符号",
                Side.UNKNOWN, "L174",
                "§2.3 未列资源包注册 API；P17 行只有 resource loader 与 resource conditions。",
                "资料不足：resource loader 只覆盖 reload 与加载条件，"
                    + "不得据 Forge AddPackFindersEvent 推断存在等价资源包发现能力。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.NETWORK, LifecycleNode.P16,
                "fabric-networking-api-v1",
                Side.COMMON, "L173",
                "§2.3 P16 行：fabric-networking-api-v1 属运行期事件模块家族。",
                "家族级结论：注册窗口、线程与失败语义仍需逐 API 记录后才可进入实现。"),
            cap(Framework.FABRIC_API, CapabilityKind.MOD_METADATA, LifecycleNode.P03,
                MappingStatus.UNSUPPORTED, "元数据由 Loader API 提供",
                Side.ANY, "L170",
                "§2.3 P03–P05 行：模组自身 metadata/entrypoint 由 Loader API 提供。",
                "Fabric API 不提供模组元数据模型；只用自身 manifest 声明 initializer/mixin，"
                    + "元数据能力见 FABRIC_LOADER 的 MOD_METADATA 条目。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.ACCESS_WIDENING, LifecycleNode.P02,
                "fabric-transitive-access-wideners-v1",
                Side.ANY, "L171",
                "§2.3 P06–P07 行：fabric-transitive-access-wideners-v1 负责传递式 AW 依赖。",
                "与 Forge AT 的规则/命名空间不同，需独立 transform pipeline。"),
            nativeCap(Framework.FABRIC_API, CapabilityKind.SHUTDOWN, LifecycleNode.P18,
                "SERVER_STOPPING / SERVER_STOPPED / CLIENT_STOPPING",
                Side.COMMON, "L232, L62",
                "§3.2：stop/stopping/stopped 属游戏实例生命周期。",
                "P19 进程退出不等价于这些事件；stop、world unload、client stop 与 process exit 必须分开。"),

            // ---------------- 融合层合成能力 ----------------
            cap(Framework.SHARED, CapabilityKind.INTERMOD, LifecycleNode.P12,
                MappingStatus.SYNTHETIC, "forbric 统一 IMC adapter",
                Side.COMMON, "L57, L72",
                "§1.2 P12–P13：没有统一 IMC adapter 前不得自动映射；§1.3 第 7 条允许保留 capability adapter。",
                "synthetic 定义：触发=FML 家族原生化用 InterModEnqueueEvent/InterModProcessEvent，"
                    + "Fabric 侧在全部 main/client/server entrypoint 完成后、P14 之前由融合层统一投递；"
                    + "依赖=P05（容器/entrypoint 建档）与 P14（加载完成边界）；Repeatability=ONCE/每次加载；"
                    + "失败语义=抛出并中止加载。ObjectShare 不参与该适配（它不等价 IMC）。"),
            cap(Framework.SHARED, CapabilityKind.LIFECYCLE_HOOK, LifecycleNode.P14,
                MappingStatus.SYNTHETIC, "forbric 合成 mod-load-complete",
                Side.COMMON, "L58, L216",
                "§1.2 P14：Fabric 为 —，可由融合层 synthetic 提供，但必须声明触发定义；§3.1 synthetic 定义。",
                "synthetic 定义：触发=Fabric 全部 main/client/server entrypoint 返回后"
                    + "（FML 家族直接使用原生 FMLLoadCompleteEvent，不重复触发）；"
                    + "依赖=P09/P10 与 P11 收尾；Repeatability=ONCE；失败语义=抛出并中止加载。"));
    }
}
