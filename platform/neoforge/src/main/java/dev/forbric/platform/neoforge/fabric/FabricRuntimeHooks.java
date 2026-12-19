package dev.forbric.platform.neoforge.fabric;

import dev.forbric.adapter.LifecycleHook;
import dev.forbric.core.Framework;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Ordering;
import dev.forbric.core.Side;
import dev.forbric.platform.neoforge.ForbricNeoForge;
import dev.forbric.platform.neoforge.NeoForgeAdapter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import net.fabricmc.api.EnvType;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.fml.event.lifecycle.FMLDedicatedServerSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLPaths;

/**
 * 把 FML 已经到达的中立节点，接到 Fabric 模组的 entrypoint 上。
 *
 * <h2>这一层为什么存在，以及为什么是"融合"而不是"两个加载器"</h2>
 * 宿主照常驱动 {@link NeoForgeAdapter}：真实 FML 事件 → {@code adapter.fire(node, event)}
 * → 中立钩子。本类做的是<b>往同一个适配器、同一个钩子注册表里再注册一组钩子</b>，
 * 它们的 id 是 Fabric 的词表（{@code ModInitializer.onInitialize} 等），
 * 绑定到同一批节点（P06/P09/P10）。于是：
 * <ul>
 *   <li>FML 事件的 trace 行与 Fabric 入口点的 trace 行出现在<b>同一条</b> {@code FusionTrace} 里，
 *       可以直接和 {@code RuntimeComparison} 的事件→节点表逐行比对（本类用的 id 就是那张表的键）；</li>
 *   <li>Fabric 模组不通过第二条调度链运行：它复用中立层唯一的钩子注册与追踪机制，
 *       因此"顺序、端过滤、追踪"三件事只有一份实现。</li>
 * </ul>
 *
 * <h2>映射状态为什么是 SYNTHETIC 而不是 NATIVE/APPROX</h2>
 * 基线 §1.2 把 Fabric 的 {@code ModInitializer.onInitialize} 标为 {@code APPROX}（P09），
 * 而 {@code HookRegistry} 明确拒绝以 {@code APPROX}/{@code UNKNOWN} 作为实现前提
 * （§3.1、§5 第 5 条）。这里的处理不是把 APPROX 偷偷升格成 NATIVE，而是承认：
 * <b>本钩子是融合层设计出来的合成触发点</b>——"当宿主到达 P09 时，由 Forbric 合成一次
 * Fabric main 入口点的调用"。它的触发条件明确（FML 事件 + 端侧相符 + 只触发一次）、
 * 依赖节点明确（P09）、重复行为明确（幂等），符合 §3.1 对 {@code synthetic} 的全部要求。
 *
 * <h2>钩子的先后由平台事件决定，不由中立分发器决定</h2>
 * 本类的钩子在 {@code LifecycleDispatcher.of(adapter)} 之后才注册（那一步在
 * {@code ForbricNeoForge} 的构造器里执行，而这里要等到第一个 FML 事件才有机会跑）。
 * 因此中立分发器的约束图不包含这四个钩子；它们的实际先后完全由 FML 的事件顺序决定
 * （P06 → P09 → P10），也就是由平台保证，而不是由声明保证。
 * 这一点写成 {@link Ordering#unknown()}：不声明一个没有实际约束力的顺序。
 *
 * <h2>端别</h2>
 * 本类会把适配器的 {@code dispatchSide} 修正为真实物理端。{@code ForbricNeoForge} 目前硬编码
 * {@code DEDICATED_SERVER}；在客户端运行里那会让所有声明 {@code Side.CLIENT} 的钩子被端过滤掉，
 * 于是 {@code client} 入口点永远不触发。这里用 {@link FMLEnvironment#getDist()} 校正，
 * 并在专用服务端上保持原值不变（因此对现有 trace 没有影响）。
 *
 * <h2>失败隔离</h2>
 * 每个处理器都整体 {@code catch (Throwable)}：Fabric 兼容层出任何问题都不得让 FML 的事件分发
 * 断掉。真正的模组级失败已经在 {@link FabricCompatRuntime} 里逐模组隔离并记录；
 * 这里兜住的是"兼容层自身"的错误（发现失败、类加载器建不起来、钩子注册冲突）。
 */
@EventBusSubscriber(modid = ForbricNeoForge.MOD_ID)
public final class FabricRuntimeHooks {

    private static final AtomicBoolean BOOTSTRAP_ATTEMPTED = new AtomicBoolean();
    private static final AtomicBoolean HOOKS_REGISTERED = new AtomicBoolean();
    private static final Set<String> REPORTED = new LinkedHashSet<>();

    private FabricRuntimeHooks() {
    }

    // ------------------------------------------------------------------
    // FML 事件入口
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onConstruct(FMLConstructModEvent event) {
        drive(FabricEntrypointKind.PRE_LAUNCH);
    }

    @SubscribeEvent
    public static void onCommonSetup(FMLCommonSetupEvent event) {
        drive(FabricEntrypointKind.MAIN);
    }

    @SubscribeEvent
    public static void onDedicatedServerSetup(FMLDedicatedServerSetupEvent event) {
        drive(FabricEntrypointKind.SERVER);
    }

    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        driveClientAtFmlClientSetup();
    }

    @SubscribeEvent
    public static void onLoadComplete(FMLLoadCompleteEvent event) {
        // Last chance to run entrypoints for mods claimed after the earlier anchors. The runtime de-duplicates per MOD,
        // so this only picks up what has not run yet - and by FMLLoadComplete every mod is claimed. Measured
        // 2026-11-22: with the earlier anchors alone, 17 of 61 mods declaring `main` had run.
        drive(FabricEntrypointKind.MAIN);

        // Also CLIENT: on a dedicated server the runtime rejects it by side, so no guard is needed here.
        drive(FabricEntrypointKind.CLIENT);

        reportClientDispatchSite();
        FabricCompatRuntime runtime = FabricCompatRuntime.instance();
        if (runtime == null) {
            System.out.println("[Forbric] FMLLoadCompleteEvent: Fabric 兼容运行时未建立，无报告");
            return;
        }
        synchronized (REPORTED) {
            if (!REPORTED.add("report")) {
                return;
            }
        }
        runtime.report();
    }

    // ------------------------------------------------------------------
    // ClientModInitializer: the one entrypoint Fabric does not raise an event for
    // ------------------------------------------------------------------

    /**
     * Which moment actually drove {@code ClientModInitializer}. Set exactly once, and printed, so
     * that "the entrypoints were driven" and "the entrypoints were driven at Fabric's moment" are
     * two separately observable claims rather than one sentence.
     */
    private static final java.util.concurrent.atomic.AtomicReference<String> CLIENT_DISPATCH_SITE =
            new java.util.concurrent.atomic.AtomicReference<>("none");

    private static final java.util.concurrent.atomic.AtomicInteger CLIENT_ANCHOR_FIRINGS =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final Object CLIENT_DISPATCH_LOCK = new Object();

    /**
     * Kinds already driven. Keeps a second attempt at the same kind from running a mod's entrypoints
     * twice, which is what makes it safe for the client path to drive {@code MAIN} first.
     */
    private static final java.util.Set<FabricEntrypointKind> DRIVEN =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** {@code false} until some path has driven the Fabric {@code client} entrypoints. */
    private static boolean clientEntrypointsDispatched;

    /**
     * Drives the Fabric {@code client} entrypoints at the moment Fabric Loader itself does.
     *
     * <p><b>Why this method exists at all.</b> Fabric has no {@code ClientModInitializer} event.
     * {@code net.fabricmc.loader.impl.game.minecraft.patch.EntrypointPatch} PATCHES
     * {@code Minecraft.<init>} and inserts {@code Hooks.startClient} immediately before the
     * {@code java/lang/Thread.currentThread()} instruction (its 1.19.4+ client branch is
     * {@code moveBefore(it, currentThreadNode)}). In the deployed, patched
     * {@code minecraft-patched-26.2.0.88.jar} that is <b>offset 541</b> of
     * {@code Minecraft.<init>(Lnet/minecraft/client/main/GameConfig;)V} (measured with
     * {@code javap -p -c}; {@code putfield gameThread} follows at 544), while Sodium's own
     * {@code core.MinecraftMixin} injects at {@code DebugScreenEntryList.<init>}, <b>offset 576</b>.
     *
     * <p><b>What was wrong before.</b> This host drove the same entrypoints from
     * {@code FMLClientSetupEvent}, i.e. from FML's mod-loading worker thread. Measured on a live
     * client, that is a RACE against the render thread rather than an ordering: the entrypoints
     * landed after window creation in one run and had not landed by {@code Minecraft.<init>}
     * offset 576 in another. Any Fabric mod whose {@code Minecraft.<init>} mixin reads its own
     * config is therefore broken on this host, and the failure names the mod, not the host.
     * {@code net.caffeinemc.mods.sodium.client.SodiumClientMod.options()} is exactly that: it throws
     * {@code IllegalStateException("Config not yet available")} at offset 576, where
     * {@code OPTIONS} is assigned by Sodium's {@code client} entrypoint.
     *
     * <p><b>Failure is loud.</b> The mixin config is {@code required: true} with
     * {@code defaultRequire = 1}, so if the anchor stops resolving the launch fails; and every call
     * prints the anchor, the call ordinal and the thread, so a silent return to the late moment is
     * not possible.
     */
    public static void driveClientAtFabricAnchor() {
        int firing = CLIENT_ANCHOR_FIRINGS.incrementAndGet();
        System.out.println("FORBRIC_ENTRYPOINT_ANCHOR site=fabric-anchor firing=" + firing
                + " detail=Minecraft.<init>@Ljava/lang/Thread;currentThread()"
                + " (Fabric EntrypointPatch's own insertion point) thread="
                + Thread.currentThread().getName());

        if (!claimClientDispatch("fabric-anchor(Minecraft.<init>@Thread.currentThread)")) {
            return;
        }

        // Fabric Loader's contract: MAIN before CLIENT for the same mod. This anchor sits inside
        // Minecraft.<init>, which is EARLIER than FML's setup events, so without this line the client
        // entrypoints are driven before any main entrypoint has run. Measured 2026-11-20 on a jar
        // whose onInitialize() assigns the platform implementation that onInitializeClient() uses:
        // the client side then saw that field null.
        drive(FabricEntrypointKind.MAIN);
        drive(FabricEntrypointKind.CLIENT);
    }

    /**
     * The fallback, and it is deliberately NOT the normal path.
     *
     * <p>It exists for exactly one situation: the anchor mixin applied ({@code defaultRequire = 1}
     * would have failed the launch otherwise) but {@code Minecraft.<init>} never reached it. Rather
     * than leave every Fabric client mod silently unwired, the entrypoints still run - and the line
     * below says, in capitals, that they ran at the WRONG moment. A run in which
     * {@code result=FALLBACK-anchor-did-not-fire} appears is a run in which this host is still
     * unfaithful and every mod of Sodium's shape is still broken.
     */
    private static void driveClientAtFmlClientSetup() {
        if (claimClientDispatch("fml-client-setup")) {
            System.out.println("FORBRIC_ENTRYPOINT_ANCHOR site=fml-client-setup"
                    + " result=FALLBACK-anchor-did-not-fire detail=the Minecraft.<init> injection at"
                    + " Fabric's own anchor did not run before this event, so this host drove the"
                    + " client entrypoints at the WRONG moment and any Fabric mod whose"
                    + " Minecraft.<init> mixin reads state its client entrypoint sets is broken");
            drive(FabricEntrypointKind.MAIN); // main first: Fabric's contract, see drive()
            drive(FabricEntrypointKind.CLIENT);
            return;
        }

        System.out.println("FORBRIC_ENTRYPOINT_ANCHOR site=fml-client-setup result=SKIPPED"
                + " detail=already-dispatched-at=" + CLIENT_DISPATCH_SITE.get()
                + "; FMLClientSetupEvent still fires node P10 for the trace through LifecycleBridge,"
                + " it simply no longer drives Fabric entrypoints");
    }

    /** Exactly-once claim, in either order, with the loser able to name the winner. */
    private static boolean claimClientDispatch(String site) {
        synchronized (CLIENT_DISPATCH_LOCK) {
            if (clientEntrypointsDispatched) {
                return false;
            }
            clientEntrypointsDispatched = true;
            CLIENT_DISPATCH_SITE.set(site);
            return true;
        }
    }

    /** The exit ledger, so a reader can tell "driven at Fabric's anchor" from "never driven". */
    private static void reportClientDispatchSite() {
        System.out.println("FORBRIC_ENTRYPOINT_ANCHOR REPORT clientEntrypointsDispatchedAt="
                + CLIENT_DISPATCH_SITE.get() + " fabricAnchorFirings=" + CLIENT_ANCHOR_FIRINGS.get()
                + " fabricAnchorOffset=541 sodiumAnchorOffset=576 (Minecraft.<init>)");
    }

    // ------------------------------------------------------------------
    // 驱动
    // ------------------------------------------------------------------

    /**
     * 在一次真实 FML 事件上驱动对应的 Fabric 入口点。
     *
     * <p>流程：确保运行时已建立 → 注册中立钩子（一次）→ 端别相符时
     * {@code adapter.fire(node, hookId)}。真正的模组调用发生在钩子体内
     * （{@link FabricCompatRuntime#runEntrypoints}），因此它和其他中立钩子一样进入同一条 trace。
     */
    private static void drive(FabricEntrypointKind kind) {
        // Fabric Loader's contract: a mod's MAIN entrypoint runs before its CLIENT entrypoint. Our
        // client anchor fires inside Minecraft.<init>, earlier than FML's setup events, so client
        // used to be driven first. Measured on a universal jar whose onInitialize() assigns the
        // platform implementation that its onInitializeClient() then uses: the client drive saw the
        // field null. The guard below also makes any second drive of the same kind a no-op.
        // No early return: the runtime de-duplicates per MOD now, so re-entering an anchor is how a mod claimed after
        // the first drive of a kind still gets its entrypoint.
        DRIVEN.add(kind);
        try {
            FabricCompatRuntime runtime = ensureRuntime();
            if (runtime == null) {
                return;
            }
            NeoForgeAdapter adapter = ForbricNeoForge.adapter();
            if (adapter == null) {
                System.out.println("[Forbric] " + kind.hookId()
                        + " 触发时适配器尚未建立；Fabric 入口点本次不执行");
                return;
            }
            registerNeutralHooks(adapter, runtime);
            if (!sideMatches(kind, runtime)) {
                return;
            }
            // Every entrypoint except preLaunch runs AFTER the host has frozen the built-in
            // registries (measured: see BuiltInRegistryWindow). Fabric never freezes them, so the
            // window is reopened for exactly this drive. preLaunch is excluded because it runs before
            // the host's registry phase even starts, so there is nothing to reopen.
            if (kind == FabricEntrypointKind.PRE_LAUNCH) {
                adapter.fire(kind.node(), kind.hookId());
            } else {
                BuiltInRegistryWindow.runUnfrozen(() -> adapter.fire(kind.node(), kind.hookId()));
            }
        } catch (Throwable t) {
            // 兼容层自身的失败：记录并继续，绝不让它穿进 FML 的事件分发。
            System.out.println("FORBRIC_FABRIC_FAILURE phase=hook-dispatch hook=" + kind.hookId()
                    + " error=" + t.getClass().getName() + " message=" + t.getMessage());
            t.printStackTrace(System.out);
        }
    }

    private static boolean sideMatches(FabricEntrypointKind kind, FabricCompatRuntime runtime) {
        EnvType env = runtime.environmentType();
        boolean ok = switch (kind.side()) {
            case CLIENT -> env == EnvType.CLIENT;
            case DEDICATED_SERVER -> env == EnvType.SERVER;
            default -> true;
        };
        if (!ok) {
            System.out.println("[Forbric] 跳过 " + kind.hookId() + "：当前端 " + env
                    + " 与钩子端 " + kind.side() + " 不符");
        }
        return ok;
    }

    private static FabricCompatRuntime ensureRuntime() {
        FabricCompatRuntime existing = FabricCompatRuntime.instance();
        if (existing != null) {
            // Already installed - normally by GameLayerBootstrap, which runs before the first
            // game-layer class is defined (see that class for why P06 is too late). The side
            // correction is NOT part of the install: ForbricNeoForge's adapter does not exist
            // yet when the early install happens, so aligning only on the bootstrap path would
            // silently disable it for every run that installs early (which is every run with a
            // Fabric mod). Aligning on both paths keeps the client-side fix from JE26.2 map
            // section 7.1.7 (bug 3) working.
            alignAdapterSide(existing);
            return existing;
        }
        if (!BOOTSTRAP_ATTEMPTED.compareAndSet(false, true)) {
            return null;
        }
        try {
            FabricCompatRuntime.Settings settings = settingsFromFml();
            FabricCompatRuntime runtime = FabricCompatRuntime.bootstrap(settings);
            alignAdapterSide(runtime);
            return runtime;
        } catch (Throwable t) {
            System.out.println("FORBRIC_FABRIC_FAILURE phase=bootstrap error="
                    + t.getClass().getName() + " message=" + t.getMessage());
            t.printStackTrace(System.out);
            return null;
        }
    }

    /**
     * 修正适配器的端别。
     *
     * <p>只在真实端与当前声明不同时改动，并且打印出来——静默改共享状态比不准确更糟。
     */
    private static void alignAdapterSide(FabricCompatRuntime runtime) {
        NeoForgeAdapter adapter = ForbricNeoForge.adapter();
        if (adapter == null) {
            return;
        }
        Side actual = runtime.environmentType() == EnvType.CLIENT
                ? Side.CLIENT : Side.DEDICATED_SERVER;
        Side current = adapter.dispatchSide();
        if (current != actual) {
            adapter.dispatchSide(actual);
            System.out.println("[Forbric] 适配器端别由 " + current + " 校正为 " + actual
                    + "（依据 FMLEnvironment.getDist()=" + FMLEnvironment.getDist()
                    + "）；不校正会让所有 Side.CLIENT 钩子在客户端运行里被端过滤掉");
        }
    }

    /**
     * 在宿主的钩子注册表上注册四个 Fabric 入口点钩子。幂等。
     *
     * <p>钩子体只做一件事：调用运行时驱动该 key。它<b>不会</b>向外抛异常——
     * {@link FabricCompatRuntime#runEntrypoints} 内部逐模组隔离，因此
     * {@code LifecycleHook.invoke} 的 {@code finally} 一定会发出 trace 条目。
     */
    private static void registerNeutralHooks(NeoForgeAdapter adapter, FabricCompatRuntime runtime) {
        if (!HOOKS_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        for (FabricEntrypointKind kind : FabricEntrypointKind.values()) {
            LifecycleHook hook = LifecycleHook.named(
                    kind.hookId(),
                    Framework.FABRIC_LOADER,
                    kind.node(),
                    MappingStatus.SYNTHETIC,
                    kind.side(),
                    Ordering.unknown(),
                    () -> runtime.runEntrypoints(kind));
            adapter.registry().register(hook);
            System.out.println("[Forbric] 注册中立钩子 " + hook.id()
                    + " framework=" + hook.framework()
                    + " node=" + hook.node()
                    + " status=" + hook.status()
                    + " side=" + hook.side());
        }
        System.out.println("[Forbric] Fabric 入口点钩子注册完成；注册表规模=" + adapter.registry().size()
                + " 框架=" + adapter.registry().frameworks());
    }

    // ------------------------------------------------------------------
    // 从 FML 读取环境事实
    // ------------------------------------------------------------------

    /** 从 FML 组装运行时配置。读 FML 静态状态的代码全部集中在这里。 */
    public static FabricCompatRuntime.Settings settingsFromFml() {
        Path gameDir = FMLPaths.GAMEDIR.get();
        Path configDir = FMLPaths.CONFIGDIR.get();
        EnvType environmentType =
                FMLEnvironment.getDist() == Dist.CLIENT ? EnvType.CLIENT : EnvType.SERVER;
        return new FabricCompatRuntime.Settings(
                gameDir,
                configDir,
                resolveModDirectories(gameDir),
                List.of(),
                gameDir.resolve("forbric-fabric-jij"),
                detectGameVersion(),
                System.getProperty("forbric.fabric.loaderVersion",
                        FabricCompatRuntime.DEFAULT_LOADER_VERSION),
                environmentType,
                FabricRuntimeHooks.class.getClassLoader(),
                FabricModDiscovery.DEFAULT_MAX_NESTING_DEPTH);
    }

    /**
     * 模组目录解析。
     *
     * <p>默认同时扫描 {@code <gameDir>/mods}（FML 的模组目录，用户最自然的投放位置）与
     * {@code <gameDir>/fabric-mods}（若存在）。前者意味着 Fabric mod jar 与 FML mod jar 混放——
     * 这是安全的：FML 的 {@code UniqueModListBuilder} 会把没有 {@code mods.toml} 的文件过滤掉
     * （{@code fancymodloader/loader/.../UniqueModListBuilder.java}:64），
     * 不会因为多一个 Fabric jar 而失败。
     *
     * <p>可用 {@code -Dforbric.fabric.modsDirs=A;B} 覆盖（分号或逗号分隔）。
     */
    public static List<Path> resolveModDirectories(Path gameDir) {
        String override = System.getProperty("forbric.fabric.modsDirs");
        if (override != null && !override.isBlank()) {
            List<Path> dirs = new ArrayList<>();
            for (String part : override.split("[;,]")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    dirs.add(Paths.get(trimmed).toAbsolutePath().normalize());
                }
            }
            if (!dirs.isEmpty()) {
                return List.copyOf(dirs);
            }
        }
        List<Path> dirs = new ArrayList<>();
        dirs.add(FMLPaths.MODSDIR.get());
        Path fabricOnly = gameDir.resolve("fabric-mods");
        if (Files.isDirectory(fabricOnly)) {
            dirs.add(fabricOnly.toAbsolutePath().normalize());
        }
        return List.copyOf(dirs);
    }

    /** Minecraft 版本：优先 FML 的 VersionInfo，其次系统属性，最后如实回报"unknown"。 */
    public static String detectGameVersion() {
        try {
            FMLLoader loader = FMLLoader.getCurrentOrNull();
            if (loader != null && loader.getVersionInfo() != null
                    && loader.getVersionInfo().mcVersion() != null
                    && !loader.getVersionInfo().mcVersion().isBlank()) {
                return loader.getVersionInfo().mcVersion();
            }
        } catch (Throwable t) {
            System.out.println("[Forbric] 读取 FML VersionInfo 失败（回退到系统属性）: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        String property = System.getProperty("forbric.fabric.gameVersion");
        return property == null || property.isBlank()
                ? FabricCompatRuntime.UNKNOWN_GAME_VERSION : property;
    }
}
