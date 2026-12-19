package dev.forbric.platform.neoforge.fabric;

import dev.forbric.core.Side;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.api.EnvType;

/**
 * Forbric 的 Fabric 兼容运行时：发现 Fabric 模组、建立类加载器、在<b>中立生命周期节点</b>上
 * 调用它们的 entrypoint，并通过 {@link FabricBridge} 把宿主事实交给 {@code net.fabricmc.*} shim。
 *
 * <h2>它是第二类模组的装载者，而不是第二个加载器</h2>
 * Forbric 自己是 NeoForge 模组，宿主（FML）照常加载 NeoForge/Forge 模组。Fabric 模组走另一条路：
 * 由本类发现、由 {@link FabricModClassLoader} 定义、由本类在宿主已经到达的节点上驱动。
 * 两条路共享同一个 Minecraft、同一个 shim、同一个 {@code NeoForgeAdapter} 钩子注册表，
 * 因此它们的调用会出现在<b>同一条</b> {@code FusionTrace} 里——这正是"融合"与"两个并行加载器"的区别。
 *
 * <h2>时间线：本类能做到的最早点</h2>
 * Fabric 中 {@code preLaunch} 早于游戏 main。Forbric 有两条安装路径：
 * <ol>
 *   <li><b>游戏层安装（当前唯一会真正生效的一条）</b>：{@link GameLayerBootstrap} 由
 *       {@link BridgeMixinPlugin} 调用，而后者是每个 Fabric 模组 overlay 里
 *       {@code <modid>.forbric-bridge.mixins.json} 的 plugin。Mixin 在
 *       {@code MixinProcessor.selectConfigs} 里做的第一件事就是调用配置的 plugin，因此本类在任何
 *       Fabric 模组自己的 mixin plugin 运行之前、在任何 Fabric 模组类被定义之前就已就绪。</li>
 *   <li><b>P06 兜底</b>：{@link FabricRuntimeHooks} 在宿主开始派发 mod 生命周期事件
 *       （{@code FMLConstructModEvent}）时调用 {@code ensureRuntime()}；这条路径对
 *       {@code net.fabricmc.*} shim 而言太晚，保留是为了在没有 Fabric 模组的运行里也能得到报告。</li>
 * </ol>
 * 因此本类的 {@code preLaunch} 相对真实 Fabric <b>偏晚</b>（真实 Fabric 的 preLaunch 在游戏层存在之前），
 * 但仍然早于 {@code main}/{@code client}/{@code server} 三个 entrypoint。这是必须写明的差异，不是可以糊过去的近似。
 *
 * <h2>失败隔离</h2>
 * 一个坏 Fabric 模组不得拖垮宿主。所有会执行模组代码的地方（类加载、实例化、entrypoint 调用）
 * 都逐模组 {@code catch (Throwable)}：异常被记入 {@link Failure} 列表、以
 * {@code FORBRIC_FABRIC_FAILURE} 前缀打印，然后<b>继续处理下一个模组</b>。
 * 本类不吞异常：任何一条失败都有独立编号、模组 id、entrypoint key、目标与错误详情。
 *
 * <p>与追踪的关系需要说清楚：{@code FusionTrace} 的一条条目对应<b>一次钩子调用</b>，
 * 而一个钩子覆盖该节点上的全部 Fabric 模组（这是为了保持钩子 id 与探针事件名一一对应）。
 * 所以"某个模组失败"不会产生一条新的 trace 行，而是产生一条
 * {@code FORBRIC_FABRIC_FAILURE} 行 + {@link #failures()} 里的一条记录；
 * trace 行本身永远会出现（钩子本体不会向外抛），这保证了"坏模组"不会让生命周期断流。
 *
 * <h2>尚未支持（诚实清单，不做假装）</h2>
 * <ul>
 *   <li><b>Mixin</b>：{@code fabric.mod.json} 的 {@code mixins} 只被解析与记录，不做注入。</li>
 *   <li><b>Access widener / class tweaker</b>：只解析与记录，不应用。</li>
 *   <li><b>依赖求解</b>（P04）：{@code depends} 原文保留在 {@link FabricModHandle#depends()}，
 *       但不校验、不排序、不因缺依赖而失败。{@code breaks}/{@code conflicts} 不处理。</li>
 *   <li><b>Fabric API 的语义</b>：若模组自带 JiJ 的 Fabric API 模块，那些模块的类可以加载，
 *       但它们依赖的 Minecraft 钩子（mixin / 事件注入）并没有被建立，所以模块大多不会真正生效。
 *       详见本包 {@link FabricModDiscovery} 关于 JiJ 的说明。</li>
 *   <li><b>非四个标准 key 的 entrypoint</b>（datagen、gametest 等）：保留在
 *       {@link FabricModHandle#entrypoints()}，但不驱动。</li>
 *   <li><b>映射/中间名重映射</b>：不需要，见任务环境说明（26.2 未混淆）。</li>
 * </ul>
 */
public final class FabricCompatRuntime implements FabricRuntimeBridge {

    /** 运行前状态：尚未初始化。 */
    public enum State {
        /** 尚未 bootstrap。 */
        NEW,
        /** 发现 + 类加载器就绪，可以驱动 entrypoint。 */
        READY,
        /** bootstrap 失败；{@link FabricBridge} 已被清空。 */
        FAILED
    }

    /** shim 声称兼容的 Fabric Loader 版本；可用 {@code -Dforbric.fabric.loaderVersion=} 覆盖。 */
    public static final String DEFAULT_LOADER_VERSION = "0.19.5";

    /** 游戏版本未知时的占位；不伪造一个看起来可信的版本号。 */
    public static final String UNKNOWN_GAME_VERSION = "unknown";

    private static final AtomicLong FAILURE_SEQUENCE = new AtomicLong();
    private static volatile FabricCompatRuntime instance;
    private static volatile Failure bootstrapFailure;

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    /**
     * 运行时配置。
     *
     * <p>全部输入都显式传入，<b>不在本类内部读 FML 静态状态</b>：这样同一份代码既能跑在
     * NeoForge 里，也能被离线自检（{@link FabricRuntimeSelfCheck}）在不启动游戏的情况下驱动。
     * 读 FML 的那几行集中在 {@link FabricRuntimeHooks}。
     *
     * @param gameDir                游戏运行目录
     * @param configDir              配置目录（Fabric 模组把配置写在这里）
     * @param modDirectories         扫描的模组目录
     * @param explicitJars           额外显式候选
     * @param nestedJarCacheDirectory 嵌套 jar 解包缓存；{@code null} 表示不解包（JiJ 将不可加载）
     * @param gameVersion            Minecraft 版本原文，供 {@code FabricLoader.getRawGameVersion()}
     * @param loaderVersion          shim 声称的 Fabric Loader 版本
     * @param environmentType        物理端
     * @param parentClassLoader      Fabric 类加载器的父（必须能看见 Minecraft 与 shim）
     * @param maxNestingDepth        嵌套 jar 递归深度
     */
    public record Settings(
            Path gameDir,
            Path configDir,
            List<Path> modDirectories,
            List<Path> explicitJars,
            Path nestedJarCacheDirectory,
            String gameVersion,
            String loaderVersion,
            EnvType environmentType,
            ClassLoader parentClassLoader,
            int maxNestingDepth) {

        public Settings {
            Objects.requireNonNull(gameDir, "gameDir");
            modDirectories = modDirectories == null ? List.of() : List.copyOf(modDirectories);
            explicitJars = explicitJars == null ? List.of() : List.copyOf(explicitJars);
            gameVersion = (gameVersion == null || gameVersion.isBlank())
                    ? UNKNOWN_GAME_VERSION : gameVersion;
            if (loaderVersion == null || loaderVersion.isBlank()) {
                loaderVersion = System.getProperty("forbric.fabric.loaderVersion",
                        DEFAULT_LOADER_VERSION);
            }
            Objects.requireNonNull(environmentType, "environmentType");
            Objects.requireNonNull(parentClassLoader, "parentClassLoader");
        }

        /** 配置目录：未指定时退化为 {@code <gameDir>/config}。 */
        public Path resolvedConfigDir() {
            return configDir == null ? gameDir.resolve("config") : configDir;
        }

        /** 嵌套 jar 缓存：未指定时退化为 {@code <gameDir>/forbric-fabric-jij}。 */
        public Path resolvedNestedJarCache() {
            return nestedJarCacheDirectory == null
                    ? gameDir.resolve("forbric-fabric-jij") : nestedJarCacheDirectory;
        }
    }

    // ------------------------------------------------------------------
    // 结果类型
    // ------------------------------------------------------------------

    /**
     * 一条被隔离的模组级失败。
     *
     * @param sequence      进程内单调编号，与打印出的 {@code FORBRIC_FABRIC_FAILURE seq=} 对应
     * @param phase         {@code discovery}/{@code classloader}/{@code bootstrap}/{@code entrypoint}
     * @param modId         模组 id；bootstrap 级失败时为 {@code "<bootstrap>"}
     * @param entrypointKey entrypoint key；非 entrypoint 阶段为空串
     * @param target        入口点目标字符串；非 entrypoint 阶段为空串
     * @param errorType     异常类名
     * @param message       异常消息
     * @param location      出错位置（栈顶 Forbric/模组帧），便于定位
     */
    public record Failure(
            long sequence,
            String phase,
            String modId,
            String entrypointKey,
            String target,
            String errorType,
            String message,
            String location) {

        /** 单行呈现；与打印格式一致，便于日志比对。 */
        public String describe() {
            return "FORBRIC_FABRIC_FAILURE seq=" + sequence
                    + " phase=" + phase
                    + " mod=" + modId
                    + (entrypointKey.isEmpty() ? "" : " key=" + entrypointKey)
                    + (target.isEmpty() ? "" : " target=" + target)
                    + " error=" + errorType
                    + " message=" + message
                    + (location.isEmpty() ? "" : " at=" + location);
        }
    }

    /**
     * 一次 entrypoint 驱动的结果。
     *
     * @param kind           被驱动的入口点种类
     * @param considered     该端上考虑过的模组数（已按端过滤）
     * @param withEntrypoint 真正声明了该 key 的模组数
     * @param invoked        成功调用完成的入口点个数
     * @param failed         失败并被隔离的入口点个数
     * @param alreadyRun     本次是否因为是重复驱动而直接被跳过
     * @param invokedTargets 成功调用的 {@code modId:target} 列表（证据，不截断）
     */
    public record RunSummary(
            FabricEntrypointKind kind,
            int considered,
            int withEntrypoint,
            int invoked,
            int failed,
            boolean alreadyRun,
            List<String> invokedTargets) {

        public RunSummary {
            invokedTargets = List.copyOf(invokedTargets);
        }

        /** 无操作摘要。 */
        static RunSummary skipped(FabricEntrypointKind kind, int considered, int withEntrypoint) {
            return new RunSummary(kind, considered, withEntrypoint, 0, 0, true, List.of());
        }
    }

    // ------------------------------------------------------------------
    // 状态
    // ------------------------------------------------------------------

    private final Settings settings;
    private final List<Failure> failures = Collections.synchronizedList(new ArrayList<>());
    private final java.util.Map<FabricEntrypointKind, java.util.Set<String>> runKinds =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean preReadyQueryWarned =
            new java.util.concurrent.atomic.AtomicBoolean();

    private volatile State state = State.NEW;
    private volatile FabricModDiscovery.Result discovery;
    private volatile FabricModClassLoader classLoader;
    private volatile FabricEntrypointResolver resolver;
    private volatile List<FabricModHandle> loadableMods = List.of();
    private volatile List<FabricModHandle> excludedMods = List.of();
    private volatile Map<String, FabricModHandle> byId = Map.of();

    private FabricCompatRuntime(Settings settings) {
        this.settings = settings;
    }

    // ------------------------------------------------------------------
    // 进程级入口
    // ------------------------------------------------------------------

    /**
     * 建立并安装运行时。
     *
     * <p>顺序刻意如此：
     * <ol>
     *   <li><b>先安装 {@link FabricBridge}</b>——在任何 Fabric 模组类被定义之前。
     *       发现阶段只读 {@code fabric.mod.json} 与 zip 条目，{@link FabricModClassLoader}
     *       的构造也不定义任何模组类，因此"桥已安装但还没有模组类"这个窗口是安全且必然存在的；</li>
     *   <li>再做发现；</li>
     *   <li>最后建类加载器。</li>
     * </ol>
     * 先安装的好处是收尾只有一条路径：<b>任何一步抛异常都会清除 {@link FabricBridge}</b>
     * 并让运行时停在 {@link State#FAILED}，避免 Fabric 模组看到一个半初始化的加载器
     * （那种症状极难诊断）。
     *
     * <p>代价是发现完成之前 {@link #mods()} 会是空列表。这条路径不可能被模组观测到
     * （模组代码只能在 entrypoint 驱动时运行，而那已经在本方法返回之后），
     * 但万一发生，{@link #mods()} / {@link #mod(String)} 会打印一次明确的告警，
     * 而不是安静地给出"没有模组"。
     *
     * @throws IllegalStateException 已经 bootstrap 过（含失败）
     */
    public static FabricCompatRuntime bootstrap(Settings settings) {
        synchronized (FabricCompatRuntime.class) {
            if (instance != null) {
                return instance;
            }
            if (bootstrapFailure != null) {
                throw new IllegalStateException("Fabric 兼容运行时此前 bootstrap 失败，不再重试："
                        + bootstrapFailure.describe());
            }
            FabricCompatRuntime runtime = new FabricCompatRuntime(settings);
            try {
                runtime.initialize();
            } catch (Throwable t) {
                FabricBridge.clear();
                runtime.state = State.FAILED;
                Failure failure = runtime.newFailure("bootstrap", "<bootstrap>", "", "",
                        t, 0);
                bootstrapFailure = failure;
                System.out.println(failure.describe());
                throw new IllegalStateException(
                        "Forbric Fabric 兼容运行时初始化失败，已清除 FabricBridge：" + failure.message(), t);
            }
            instance = runtime;
            return runtime;
        }
    }

    /** 已建立的运行时；未建立时为 {@code null}。 */
    public static FabricCompatRuntime instance() {
        return instance;
    }

    /** bootstrap 失败记录；成功或未尝试时为 {@code null}。 */
    public static Failure bootstrapFailure() {
        return bootstrapFailure;
    }

    /** 仅供应自检使用：忘记之前建立的运行时（并清空 {@link FabricBridge}）。 */
    static synchronized void resetForSelfCheck() {
        FabricBridge.clear();
        instance = null;
        bootstrapFailure = null;
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private void initialize() {
        System.out.println("[Forbric] Fabric 兼容运行时开始初始化");

        // ---- 关键顺序点 ----
        // 桥必须在任何 Fabric 模组类被定义之前安装。发现阶段只读 fabric.mod.json 与 zip 条目，
        // 类加载器构造也不定义任何模组类，所以这里先安装是安全的；而"先安装"能让随后任何一步
        // 失败时都走同一条"清空桥"的收尾，不用分情况判断。
        FabricBridge.install(this);
        if (!FabricBridge.isInstalled()) {
            throw new IllegalStateException("FabricBridge 安装后仍报告未安装");
        }

        System.out.println("[Forbric]   gameDir=" + settings.gameDir()
                + " configDir=" + settings.resolvedConfigDir()
                + " env=" + settings.environmentType()
                + " gameVersion=" + settings.gameVersion()
                + " loaderVersion=" + settings.loaderVersion());
        for (Path dir : settings.modDirectories()) {
            System.out.println("[Forbric]   modsDir=" + dir
                    + (java.nio.file.Files.isDirectory(dir) ? "" : " (不存在)"));
        }

        // ---- 桥已安装，开始读取候选 ----
        FabricModDiscovery.Config discoveryConfig = new FabricModDiscovery.Config(
                settings.modDirectories(),
                settings.explicitJars(),
                settings.resolvedNestedJarCache(),
                settings.maxNestingDepth());
        FabricModDiscovery.Result result = FabricModDiscovery.scan(discoveryConfig);
        this.discovery = result;

        for (FabricModDiscovery.Skipped skipped : result.skipped()) {
            System.out.println("[Forbric] 跳过候选 " + skipped.path()
                    + " [" + skipped.reason() + "] " + skipped.detail());
        }
        for (String note : result.notes()) {
            System.out.println("[Forbric] 发现说明: " + note);
        }

        // 端侧剔除：Fabric 在解析阶段就丢掉与当前端不符的模组，因此它们的入口点也不会被调用。
        // 冻结的 FabricModHandle 没有 environment 字段，端约束因此由发现结果旁路携带。
        List<FabricModHandle> loadable = new ArrayList<>();
        List<FabricModHandle> excluded = new ArrayList<>();
        Map<String, FabricModHandle> index = new LinkedHashMap<>();
        for (FabricModHandle handle : result.mods()) {
            if (isExcludedOnThisSide(result.environments().get(handle.id()))) {
                excluded.add(handle);
            } else {
                loadable.add(handle);
                index.put(handle.id(), handle);
            }
        }
        this.loadableMods = List.copyOf(loadable);
        this.excludedMods = List.copyOf(excluded);
        this.byId = Map.copyOf(index);

        // Fabric treats `depends` as a hard requirement. Forbric's discovery layer intentionally
        // does not solve dependencies, so enforce the presence half here, before the classloader
        // is created and before any entrypoint can run. This is generic: no mod id appears in
        // this check. Host-provided ids and side-filtered-but-present mods are not false positives.
        Map<String, FabricModHandle> allById = new LinkedHashMap<>();
        for (FabricModHandle handle : result.mods()) {
            allById.putIfAbsent(handle.id(), handle);
        }
        validateRequiredDependencies(loadable, allById);

        for (FabricModHandle handle : excluded) {
            System.out.println("[Forbric] 端侧剔除模组 " + handle.id()
                    + "（声明 environment=" + result.environments().get(handle.id())
                    + "，当前端=" + settings.environmentType() + "）");
        }

        // ---- 安装完成，进入可用状态 ----
        // Diagnostic: which mixin configs the default Mixin environment actually holds at this point.
        // A registered name that is absent here means the environment never received it.
        try {
            var configs = org.spongepowered.asm.mixin.Mixins.getConfigs();
            System.out.println("[Forbric] MIXIN-CONFIGS count=" + configs.size()
                    + " hasResourceLoaderClient=" + configs.stream().anyMatch(c -> c.getName()
                            .contains("fabric-resource-loader-v1.client")));
        } catch (Throwable t) {
            System.out.println("[Forbric] MIXIN-CONFIGS probe failed: " + t);
        }
        FabricModClassLoader loader = new FabricModClassLoader(
                settings.parentClassLoader(),
                result.classpathRoots(),
                "forbric-fabric-" + settings.environmentType().name().toLowerCase(Locale.ROOT));
        this.classLoader = loader;
        this.resolver = new FabricEntrypointResolver(loader);
        this.state = State.READY;

        System.out.println("[Forbric] Fabric 兼容运行时就绪: mods=" + loadableMods.size()
                + " excluded=" + excludedMods.size()
                + " classpathRoots=" + loader.rootPaths().size());
        System.out.println("[Forbric]   " + loader);
    }

    /** Ids supplied by the host itself; a Fabric mod must not have to ship them as jars. */
    private static final Set<String> HOST_PROVIDED_DEPENDENCIES =
            Set.of("fabricloader", "fabric", "fabric-api", "java", "minecraft", "neoforge", "forge");
    private static final Pattern TOML_MOD_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*\"([^\"]+)\"");
    private static volatile Set<String> HOST_MOD_IDS = Set.of();

    /**
     * Host libraries can provide a Fabric-visible dependency without being a FabricModHandle
     * (for example a NeoForge variant of MixinSquared). Discover their mod ids from the launch
     * classpath and FML's JIJ cache, so dependency validation is based on what is actually
     * installed rather than a hard-coded library list.
     */
    private static Set<String> hostProvidedModIds(Path gameDir) {
        Set<String> cached = HOST_MOD_IDS;
        if (!cached.isEmpty()) return cached;
        Set<String> ids = new java.util.LinkedHashSet<>();
        Path recorded = gameDir.resolve(".forbric").resolve("host-mod-ids.txt");
        if (java.nio.file.Files.isRegularFile(recorded)) {
            try {
                for (String line : java.nio.file.Files.readAllLines(recorded)) {
                    String id = line.trim();
                    if (!id.isEmpty() && !id.startsWith("#")) ids.add(id);
                }
            } catch (java.io.IOException ignored) {
                // Best effort; metadata scanning below still runs.
            }
        }
        java.util.List<Path> jars = new java.util.ArrayList<>();
        String cp = System.getProperty("java.class.path", "");
        for (String part : cp.split(java.io.File.pathSeparator)) {
            if (!part.isBlank()) {
                Path p = Path.of(part);
                if (java.nio.file.Files.isRegularFile(p)) jars.add(p);
            }
        }
        Path jij = gameDir.resolve(".cache").resolve("jij");
        if (java.nio.file.Files.isDirectory(jij)) {
            try (var stream = java.nio.file.Files.walk(jij, 4)) {
                stream.filter(java.nio.file.Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".jar"))
                        .forEach(jars::add);
            } catch (java.io.IOException ignored) {
                // Best effort; a missing cache does not change the normal validation path.
            }
        }
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                var entry = zip.getEntry("META-INF/neoforge.mods.toml");
                if (entry != null) {
                    String text = new String(zip.getInputStream(entry).readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    Matcher matcher = TOML_MOD_ID.matcher(text);
                    while (matcher.find()) ids.add(matcher.group(1));
                }
                entry = zip.getEntry("fabric.mod.json");
                if (entry != null) {
                    String text = new String(zip.getInputStream(entry).readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    var parsed = dev.forbric.json.Json.parse(text);
                    if (parsed instanceof dev.forbric.json.Json.Value.Obj obj) {
                        String id = obj.string("id", "");
                        if (!id.isBlank()) ids.add(id);
                    }
                }
            } catch (Throwable ignored) {
                // Not every classpath jar is a mod; only readable metadata contributes.
            }
        }
        HOST_MOD_IDS = Set.copyOf(ids);
        return HOST_MOD_IDS;
    }

    private void validateRequiredDependencies(List<FabricModHandle> loadable,
                                              Map<String, FabricModHandle> allById) {
        Set<String> hostModIds = hostProvidedModIds(settings.gameDir());
        Set<String> providedIds = new java.util.LinkedHashSet<>();
        for (FabricModHandle handle : allById.values()) {
            providedIds.addAll(handle.provides());
        }
        List<String> missing = new ArrayList<>();
        for (FabricModHandle handle : loadable) {
            for (Map.Entry<String, String> dependency : handle.depends().entrySet()) {
                String id = dependency.getKey();
                if (HOST_PROVIDED_DEPENDENCIES.contains(id) || allById.containsKey(id)
                        || providedIds.contains(id) || hostModIds.contains(id)) {
                    continue;
                }
                missing.add(handle.id() + " requires '" + id + "' " + dependency.getValue());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "FORBRIC_MISSING_REQUIRED_DEPENDENCY: " + String.join("; ", missing));
        }
    }

    private boolean isExcludedOnThisSide(Side declared) {
        if (declared == null) {
            return false;
        }
        EnvType env = settings.environmentType();
        if (env == EnvType.SERVER) {
            return declared == Side.CLIENT;
        }
        return declared == Side.DEDICATED_SERVER;
    }

    /** 该端别是否适用于本次运行的物理端。与 {@code LifecycleDispatcher.appliesTo} 同读法。 */
    private boolean sideApplies(Side declared) {
        if (declared == Side.ANY || declared == Side.COMMON) {
            return true;
        }
        boolean client = settings.environmentType() == EnvType.CLIENT;
        return declared == (client ? Side.CLIENT : Side.DEDICATED_SERVER);
    }

    // ------------------------------------------------------------------
    // FabricRuntimeBridge
    // ------------------------------------------------------------------

    @Override
    public List<FabricModHandle> mods() {
        warnIfQueriedBeforeReady("mods()");
        return loadableMods;
    }

    @Override
    public Optional<FabricModHandle> mod(String id) {
        warnIfQueriedBeforeReady("mod(" + id + ")");
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(byId.get(id));
    }

    private void warnIfQueriedBeforeReady(String what) {
        if (state != State.NEW || preReadyQueryWarned.getAndSet(true)) {
            return;
        }
        System.out.println("[Forbric] 警告: FabricBridge." + what
                + " 在发现完成之前被查询；此时模组列表为空。"
                + "这不该发生——模组代码只能在 entrypoint 驱动时运行。");
    }

    @Override
    public Path gameDir() {
        return settings.gameDir();
    }

    @Override
    public Path configDir() {
        return settings.resolvedConfigDir();
    }

    @Override
    public String gameVersion() {
        return settings.gameVersion();
    }

    @Override
    public String loaderVersion() {
        return settings.loaderVersion();
    }

    @Override
    public EnvType environmentType() {
        return settings.environmentType();
    }

    @Override
    public Optional<ClassLoader> modClassLoader() {
        return Optional.ofNullable(classLoader);
    }

    @Override
    public void addToClassPath(Path path) {
        if (path == null) {
            throw new NullPointerException("path");
        }

        FabricModClassLoader loader = this.classLoader;

        if (loader == null) {
            throw new IllegalStateException(
                    "FabricLauncher.addToClassPath(" + path + ") was called before the Forbric Fabric "
                            + "compatibility runtime created its mod class loader; refusing to pretend the "
                            + "root was added");
        }

        // The real equivalent: append the root to the loader that defines Fabric mod classes.
        // addRoots adds the whole root; it has no per-package prefix filter, so the caller's
        // allowedPrefixes cannot be honoured here (documented in FabricLauncher).
        //
        // A root added at runtime is NOT automatically visible to the FML module class loader that
        // defines game classes: that loader is this loader's parent (delegation runs parent-ward), so
        // it cannot see a child's roots. Install the host's fallback seam first, then prove the root
        // is reachable from the game layer before reporting success. If either step cannot be done we
        // refuse loudly HERE, at the call the mod made, instead of letting it fail later inside some
        // unrelated game class with NoClassDefFoundError.
        String seamProblem = GameLayerClassVisibility.install(settings.parentClassLoader(), loader);
        if (seamProblem != null) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_NO_SEAM: FabricLauncher.addToClassPath(" + path + ") cannot "
                            + "be honoured: " + seamProblem + ". A jar added here would be visible only to "
                            + "Fabric mod classes, never to the game class loader, so the mod would fail "
                            + "later with an unrecognisable NoClassDefFoundError. Refusing the add.");
        }

        int before = loader.rootPaths().size();
        loader.addRoots(List.of(path));
        int after = loader.rootPaths().size();

        GameLayerClassVisibility.requireVisible(path);

        // Observable evidence that the late add really reached the class loader (a no-op shim
        // would lie here). One line per call; only the loader-internal API reaches this path.
        System.out.println("[Forbric] FabricLauncher.addToClassPath " + path
                + " roots=" + before + "->" + after
                + " visibleToGameLayer=true"
                + (after == before ? " (already present)" : ""));
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /** 当前状态。 */
    public State state() {
        return state;
    }

    /** 本次运行使用的配置。 */
    public Settings settings() {
        return settings;
    }

    /** 完整的发现结果（含被跳过的候选与说明）。 */
    public FabricModDiscovery.Result discovery() {
        return discovery;
    }

    /** 因端约束被剔除的模组。 */
    public List<FabricModHandle> excludedMods() {
        return excludedMods;
    }

    /** 全部被隔离的失败，按发生顺序。 */
    public List<Failure> failures() {
        synchronized (failures) {
            return List.copyOf(failures);
        }
    }

    @Override
    public int failureCount() {
        synchronized (failures) {
            return failures.size();
        }
    }

    /** 某模组声明的、Forbric 目前不驱动的 entrypoint key（证据，不是警告）。 */
    public Map<String, List<String>> unsupportedEntrypointKeys() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (FabricModHandle handle : loadableMods) {
            for (String key : handle.entrypoints().keySet()) {
                if (FabricEntrypointKind.byEntrypointKey(key) == null) {
                    out.computeIfAbsent(handle.id(), id -> new ArrayList<>()).add(key);
                }
            }
        }
        return Collections.unmodifiableMap(out);
    }

    // ------------------------------------------------------------------
    // entrypoint 驱动
    // ------------------------------------------------------------------

    /**
     * 在给定中立节点上驱动一次某个 entrypoint key 的全部 Fabric 模组。
     *
     * <p>幂等：同一个 {@link FabricEntrypointKind} 只会真正执行一次。FML 的生命周期事件是
     * <b>逐 mod 容器</b>触发的（见 {@code LifecycleBridge} 里的调用计数器），
     * 若不去重，一个模组的 {@code onInitialize} 会被调用 N 次——那是真实缺陷。
     *
     * <p>调用顺序等于发现顺序（模组目录文件名排序 → 嵌套 jar 条目名排序 → 显式列表顺序），
     * 与 Fabric "按 entrypoint storage 顺序调用"的语义方向一致，但具体顺序不保证与 Fabric 相同。
     *
     * @return 本次（或此前那次）的驱动摘要，永不返回 {@code null}
     */
    public RunSummary runEntrypoints(FabricEntrypointKind kind) {
        Objects.requireNonNull(kind, "kind");
        if (state != State.READY) {
            throw new IllegalStateException("Fabric 兼容运行时状态为 " + state
                    + "，无法驱动 " + kind.entrypointKey() + " 入口点");
        }
        FabricEntrypointResolver activeResolver = resolver;
        int considered = loadableMods.size();

        // 纵深防御：入口点自身声明的端必须与本次运行端相符。钩子层已经过滤过一次，
        // 但那依赖调用方传对事件；这里再挡一次，避免"客户端入口点在专服上被驱动"。
        if (!sideApplies(kind.side())) {
            System.out.println("[Forbric] 拒绝在端 " + settings.environmentType()
                    + " 上驱动 " + kind.hookId() + "（该入口点属于 " + kind.side() + "）");
            return new RunSummary(kind, considered, 0, 0, 0, false, List.of());
        }

        List<FabricModHandle> declaring = new ArrayList<>();
        for (FabricModHandle handle : loadableMods) {
            if (!handle.entrypoints(kind.entrypointKey()).isEmpty()) {
                declaring.add(handle);
            }
        }
        // Per-MOD de-duplication, not per-kind. Fabric claims mods progressively, so a mod can appear after the first
        // drive of a kind; a kind-level flag then skipped its entrypoint for the rest of the launch - measured
        // 2026-11-22: 61 mods declare `main`, about 13 ran, malilib's i18n never initialised and litematica died on
        // the null it read. Mods are marked BEFORE running so a re-entrant anchor cannot start one twice.
        java.util.Set<String> alreadyRun = runKinds.computeIfAbsent(kind, k -> java.util.concurrent.ConcurrentHashMap
                .newKeySet());
        declaring.removeIf(handle -> alreadyRun.contains(handle.id()));

        if (declaring.isEmpty()) {
            System.out.println("[Forbric] Fabric 入口点 " + kind.hookId()
                    + " 无待执行模组（已执行 " + alreadyRun.size() + "）");
            return RunSummary.skipped(kind, considered, 0);
        }

        for (FabricModHandle pending : declaring) {
            alreadyRun.add(pending.id());
        }

        System.out.println("[Forbric] 驱动 Fabric 入口点 " + kind.hookId()
                + " (key=" + kind.entrypointKey() + ", node=" + kind.node()
                + ", side=" + kind.side() + ") 声明模组数=" + declaring.size());

        int invoked = 0;
        int failed = 0;
        List<String> invokedTargets = new ArrayList<>();

        for (FabricModHandle handle : declaring) {
            for (String target : handle.entrypoints(kind.entrypointKey())) {
                // Last-known-stage evidence for the fatal-startup record: if this entrypoint takes
                // the process down (mod constructor, static initialiser, missing class), FML's own
                // throwable no longer names the mod, but this marker does. See StartupStageMarker.
                StartupStageMarker.enter("entrypoint", handle.id() + " -> " + target);
                try {
                    FabricEntrypointResolver.Resolved resolved = activeResolver.resolve(handle, kind, target);
                    Method method = resolved.method();
                    method.setAccessible(true);
                    method.invoke(resolved.instance());
                    invoked++;
                    invokedTargets.add(handle.id() + ":" + target);
                    System.out.println("[Forbric]   OK " + handle.id() + " -> " + target
                            + " (" + resolved.interfaceType().getName() + "#" + method.getName() + ")");
                } catch (Throwable t) {
                    failed++;
                    Throwable root = unwrap(t);
                    Failure failure = newFailure("entrypoint", handle.id(), kind.entrypointKey(),
                            target, root, 3);
                    System.out.println("[Forbric]   FAILED " + handle.id() + " -> " + target);
                    System.out.println(failure.describe());
                }
            }
        }

        System.out.println("[Forbric] Fabric 入口点 " + kind.hookId() + " 完成: invoked=" + invoked
                + " failed=" + failed + " considered=" + considered);
        return new RunSummary(kind, considered, declaring.size(), invoked, failed, false, invokedTargets);
    }

    /** 把 throwable 拆到"模组代码真正抛出的那个"（反射包装要脱掉）。 */
    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while ((current instanceof InvocationTargetException
                || current instanceof java.lang.reflect.UndeclaredThrowableException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private Failure newFailure(String phase, String modId, String entrypointKey, String target,
                              Throwable error, int stackFramesToShow) {
        long sequence = FAILURE_SEQUENCE.incrementAndGet();
        String location = "";
        StackTraceElement[] stack = error.getStackTrace();
        if (stack.length > 0) {
            StringBuilder out = new StringBuilder();
            int shown = 0;
            for (StackTraceElement element : stack) {
                if (shown >= Math.max(1, stackFramesToShow)) {
                    break;
                }
                if (element.getClassName().startsWith("java.lang.reflect.")
                        || element.getClassName().startsWith("jdk.internal.reflect.")) {
                    continue;
                }
                if (shown > 0) {
                    out.append(" <- ");
                }
                out.append(element.getClassName()).append('.').append(element.getMethodName())
                        .append(':').append(element.getLineNumber());
                shown++;
            }
            location = out.toString();
        }
        // The cause chain in the failure line carries messages only; ExceptionInInitializerError also
        // discards the original throw site, so the stack of the deepest cause is printed here. Without
        // it, a nested NoSuchElementException is unlocatable.
        Throwable deepest = error;
        while (deepest.getCause() != null && deepest.getCause() != deepest) {
            deepest = deepest.getCause();
        }
        if (deepest != error) {
            deepest.printStackTrace(System.out);
        }
        Failure failure = new Failure(sequence, phase, modId == null ? "" : modId,
                entrypointKey == null ? "" : entrypointKey, target == null ? "" : target,
                error.getClass().getName(), causeChain(error), location);
        failures.add(failure);
        return failure;
    }

    /**
     * The message plus up to three cause messages. {@code ExceptionInInitializerError} keeps only a
     * null message, which hides the real failure; the chain restores it.
     */
    private static String causeChain(Throwable error) {
        StringBuilder out = new StringBuilder(String.valueOf(error.getMessage()));
        Throwable current = error;
        for (int depth = 0; depth < 3; depth++) {
            Throwable cause = current.getCause();
            if (cause == null || cause == current) {
                break;
            }
            out.append(" <- ").append(cause.getClass().getSimpleName())
                    .append(": ").append(cause.getMessage());
            current = cause;
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // 报告
    // ------------------------------------------------------------------

    /** 打印一份人可读汇总。宿主的 P14 收尾时调用；离线自检也调用。 */
    public void report() {
        FabricModDiscovery.Result result = discovery;
        System.out.println("=========== FORBRIC FABRIC COMPAT REPORT ===========");
        System.out.println("state          = " + state);
        System.out.println("environment    = " + settings.environmentType());
        System.out.println("gameVersion    = " + gameVersion());
        System.out.println("loaderVersion  = " + loaderVersion());
        System.out.println("gameDir        = " + gameDir());
        System.out.println("configDir      = " + configDir());
        System.out.println("mods (loadable)= " + loadableMods.size());
        for (FabricModHandle handle : loadableMods) {
            System.out.println("  - " + handle.id() + " " + handle.version()
                    + " entrypoints=" + handle.entrypoints()
                    + " mixins=" + handle.mixinConfigs().size()
                    + " aw=" + handle.accessWideners().size()
                    + " depends=" + handle.depends());
        }
        System.out.println("mods (excluded)= " + excludedMods.size() + " " + excludedMods);
        if (result != null) {
            System.out.println("classpathRoots = " + result.classpathRoots().size());
            for (Path root : result.classpathRoots()) {
                System.out.println("  * " + root);
            }
            System.out.println("skipped        = " + result.skipped().size());
            for (FabricModDiscovery.Skipped skipped : result.skipped()) {
                System.out.println("  ! " + skipped);
            }
            System.out.println("notes          = " + result.notes().size());
            for (String note : result.notes()) {
                System.out.println("  . " + note);
            }
        }
        Map<String, List<String>> unsupported = unsupportedEntrypointKeys();
        System.out.println("undrivenEntrypointKeys = " + unsupported);
        List<Failure> all = failures();
        System.out.println("failures       = " + all.size());
        for (Failure failure : all) {
            System.out.println("  ! " + failure.describe());
        }
        System.out.println("=========== END FORBRIC FABRIC COMPAT REPORT ===========");
    }

    @Override
    public String toString() {
        return "FabricCompatRuntime{state=" + state + ", mods=" + loadableMods.size()
                + ", failures=" + failures.size() + "}";
    }
}
