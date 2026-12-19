package dev.forbric.platform.neoforge.fabric;

import dev.forbric.core.Side;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import net.fabricmc.api.EnvType;

/**
 * 离线自检：不启动游戏，证明"发现 → 类加载 → entrypoint 调用"整条链真的能跑。
 *
 * <h2>为什么必须离线可跑</h2>
 * 端到端游戏运行只能证明"没崩"，很难证明"该发生的真的发生了"：entrypoint 被静默跳过、
 * 类加载器其实没接上、JiJ 其实没解包——这些在游戏日志里都可能看不出来。
 * 本类反过来做：<b>现场合成一个 Fabric 模组</b>，让它把"我被调用了"写进一个文件，
 * 然后断言那个文件的内容。这是可证伪的证据，不是"看起来没问题"。
 *
 * <h2>怎么运行</h2>
 * 只需要 JDK 与两个 classpath 条目，不需要 Minecraft、不需要 NeoForge、不需要游戏运行：
 * <pre>
 *   java -cp "&lt;project&gt;\build\classes\java\main;&lt;forbric&gt;\build\forbric-neutral.jar" ^
 *        dev.forbric.platform.neoforge.fabric.FabricRuntimeSelfCheck
 * </pre>
 * 之所以成立，是因为本包中只有 {@link FabricRuntimeHooks} 引用 Minecraft/FML，
 * 而它在本自检里从不被加载。自检用到的 {@code net.fabricmc.api.*}（shim）就在
 * {@code build/classes/java/main} 里，因此合成模组可以真的 implement {@code ModInitializer}。
 *
 * <p>额外参数：每个参数被当作一个"真实 mod 目录"，只做发现（不做调用），
 * 用来在没有游戏的情况下核对真实 jar 的 {@code fabric.mod.json} 与 JiJ 嵌套结构：
 * <pre>
 *   java -cp ... FabricRuntimeSelfCheck E:\MC
 * </pre>
 *
 * <h2>本类不是 test sourceset</h2>
 * 它刻意放在 {@code main} 里：Gradle 的 test 任务会把 Minecraft/NeoForge 拖进 classpath，
 * 而本自检的价值恰恰是"完全不需要它们"。它只被显式 {@code java -cp} 调用，
 * 游戏运行期没有任何代码路径会碰它（它没有静态初始化副作用）。
 */
public final class FabricRuntimeSelfCheck {

    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    private FabricRuntimeSelfCheck() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("forbric-fabric-selfcheck-");
        System.out.println("SELFCHECK work=" + work);
        System.out.println("SELFCHECK classpath=" + System.getProperty("java.class.path"));

        try {
            syntheticSelfCheck(work);
            for (String arg : args) {
                realWorldDiscovery(Path.of(arg), work.resolve("real-" + Math.abs(arg.hashCode())));
            }
        } catch (Throwable t) {
            failures.add("未捕获异常: " + t);
            t.printStackTrace(System.out);
        } finally {
            System.out.println("--------------------------------------------------");
            System.out.println("SELFCHECK checks=" + checks + " failed=" + failures.size());
            for (String failure : failures) {
                System.out.println("SELFCHECK FAILED: " + failure);
            }
            System.out.println(failures.isEmpty()
                    ? "SELFCHECK RESULT: PASS" : "SELFCHECK RESULT: FAIL");
        }
        if (!failures.isEmpty()) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 合成模组 → 发现 → 加载 → 调用
    // ------------------------------------------------------------------

    private static void syntheticSelfCheck(Path work) throws Exception {
        Path sourceDir = work.resolve("src");
        Path classesDir = work.resolve("classes");
        Path modsDir = work.resolve("mods");
        Path jijCache = work.resolve("jij");
        Path marker = work.resolve("marker.txt");
        Path configDir = work.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(configDir);

        // 让被加载的模组把证据写到一个进程外的文件里 —— 这样断言的是"模组代码真的执行了"，
        // 而不是"运行时说自己执行了"。
        System.setProperty("forbric.selfcheck.marker", marker.toAbsolutePath().toString());

        System.out.println("SELFCHECK --- 1. 现场合成 Fabric 模组源码 ---");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("forbric/selfcheck/SelfCheckMod.java", selfCheckModSource());
        sources.put("forbric/selfcheck/nested/NestedMod.java", nestedModSource());
        sources.put("forbric/selfcheck/broken/BrokenMod.java", brokenModSource());
        sources.put("forbric/selfcheck/plain/PlainLibrary.java", plainLibrarySource());
        sources.put("forbric/selfcheck/clientonly/ClientOnlyMod.java", clientOnlyModSource());

        List<Path> sourceFiles = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = sourceDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            sourceFiles.add(file);
        }
        System.out.println("SELFCHECK 写了 " + sourceFiles.size() + " 个源文件到 " + sourceDir);

        System.out.println("SELFCHECK --- 2. 编译（javax.tools，JDK 内置） ---");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        check("javax.tools 编译器可用（需要 JDK 而不是 JRE）", compiler != null);
        if (compiler == null) {
            return;
        }
        String classpath = System.getProperty("java.class.path");
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(sourceFiles);
            List<String> options = List.of("-d", classesDir.toString(), "-classpath", classpath);
            boolean compiled = compiler.getTask(null, fileManager, null, options, null, units).call();
            check("合成模组编译成功", compiled);
            if (!compiled) {
                return;
            }
        }

        System.out.println("SELFCHECK --- 3. 打成真实 jar（含 JiJ 嵌套 jar） ---");
        byte[] nestedJar = jarOf(Map.of(
                "fabric.mod.json", utf8(nestedMetadata()),
                "forbric/selfcheck/nested/NestedMod.class",
                Files.readAllBytes(classesDir.resolve("forbric/selfcheck/nested/NestedMod.class"))));

        Map<String, byte[]> selfCheckEntries = new LinkedHashMap<>();
        selfCheckEntries.put("fabric.mod.json", utf8(selfCheckMetadata()));
        selfCheckEntries.put("selfcheck.mixins.json", utf8("{}\n"));
        selfCheckEntries.put("selfcheck.accesswidener", utf8("accessWidener v2 named\n"));
        selfCheckEntries.put("forbric/selfcheck/SelfCheckMod.class",
                Files.readAllBytes(classesDir.resolve("forbric/selfcheck/SelfCheckMod.class")));
        selfCheckEntries.put("META-INF/jars/nested-selfcheck.jar", nestedJar);
        Path selfCheckJar = modsDir.resolve("a-selfcheck.jar");
        Files.write(selfCheckJar, jarOf(selfCheckEntries));

        Path brokenJar = modsDir.resolve("b-broken.jar");
        Files.write(brokenJar, jarOf(Map.of(
                "fabric.mod.json", utf8(brokenMetadata()),
                "forbric/selfcheck/broken/BrokenMod.class",
                Files.readAllBytes(classesDir.resolve("forbric/selfcheck/broken/BrokenMod.class")))));

        // 没有 fabric.mod.json 的普通库 jar：必须被记为"不是 Fabric 模组"，且仍然是 classpath 根。
        Path plainJar = modsDir.resolve("c-plain-library.jar");
        Files.write(plainJar, jarOf(Map.of(
                "forbric/selfcheck/plain/PlainLibrary.class",
                Files.readAllBytes(classesDir.resolve("forbric/selfcheck/plain/PlainLibrary.class")))));

        // 元数据坏掉的 jar：必须是可报告的 skipped，而不是异常。
        Path badJsonJar = modsDir.resolve("d-bad-metadata.jar");
        Files.write(badJsonJar, jarOf(Map.of("fabric.mod.json", utf8("{ this is not json"))));

        // environment=client 的模组：发现阶段看得到，运行阶段必须被端剔除。
        Path clientOnlyJar = modsDir.resolve("e-client-only.jar");
        Files.write(clientOnlyJar, jarOf(Map.of(
                "fabric.mod.json", utf8(clientOnlyMetadata()),
                "forbric/selfcheck/clientonly/ClientOnlyMod.class",
                Files.readAllBytes(classesDir.resolve("forbric/selfcheck/clientonly/ClientOnlyMod.class")))));

        System.out.println("SELFCHECK 生成 mods 目录:");
        try (var stream = Files.list(modsDir)) {
            stream.sorted().forEach(p -> System.out.println("SELFCHECK   " + p.getFileName()
                    + " (" + sizeOf(p) + " bytes)"));
        }

        System.out.println("SELFCHECK --- 4. 发现 ---");
        FabricModDiscovery.Result discovery = FabricModDiscovery.scan(
                new FabricModDiscovery.Config(List.of(modsDir), List.of(), jijCache,
                        FabricModDiscovery.DEFAULT_MAX_NESTING_DEPTH));
        Set<String> discoveredIds = new LinkedHashSet<>();
        for (FabricModHandle handle : discovery.mods()) {
            discoveredIds.add(handle.id());
            System.out.println("SELFCHECK   发现模组 " + handle.id() + " " + handle.version()
                    + " root=" + handle.root()
                    + " entrypoints=" + handle.entrypoints());
        }
        System.out.println("SELFCHECK   classpathRoots=" + discovery.classpathRoots().size());
        for (Path root : discovery.classpathRoots()) {
            System.out.println("SELFCHECK     * " + root);
        }
        for (FabricModDiscovery.Skipped skipped : discovery.skipped()) {
            System.out.println("SELFCHECK   skipped " + skipped.path().getFileName()
                    + " [" + skipped.reason() + "] " + skipped.detail());
        }

        check("发现 4 个 Fabric 模组（顶层 3 + 嵌套 1）", discoveredIds.size() == 4);
        check("发现顶层模组 forbric-selfcheck", discoveredIds.contains("forbric-selfcheck"));
        check("发现顶层模组 forbric-selfcheck-broken", discoveredIds.contains("forbric-selfcheck-broken"));
        check("发现顶层模组 forbric-selfcheck-clientonly", discoveredIds.contains("forbric-selfcheck-clientonly"));
        check("发现 JiJ 嵌套模组 forbric-selfcheck-nested（Fabric 语义：每个嵌套 jar 都是真模组）",
                discoveredIds.contains("forbric-selfcheck-nested"));

        FabricModHandle selfCheckHandle = discovery.mods().stream()
                .filter(h -> h.id().equals("forbric-selfcheck")).findFirst().orElse(null);
        check("selfcheck 句柄存在", selfCheckHandle != null);
        if (selfCheckHandle != null) {
            check("entrypoints.main 解析为 1 个目标",
                    selfCheckHandle.entrypoints("main").equals(List.of("forbric.selfcheck.SelfCheckMod")));
            check("entrypoints.server 解析为 1 个目标",
                    selfCheckHandle.entrypoints("server")
                            .equals(List.of("forbric.selfcheck.SelfCheckMod")));
            check("mixin 配置被解析出来（本轮不应用，只记录）",
                    selfCheckHandle.mixinConfigs().equals(List.of("selfcheck.mixins.json")));
            check("access widener 被解析出来（应用由发现期 bootstrap 翻译成 AT 完成，本自检只验证解析）",
                    selfCheckHandle.accessWideners().equals(List.of("selfcheck.accesswidener")));
            check("depends 被解析出来（本轮不校验，只保留原文）",
                    "26.2".equals(selfCheckHandle.depends().get("minecraft"))
                            && selfCheckHandle.depends().containsKey("fabric-api"));
        }
        check("端约束被如实保留：broken=server, clientonly=client",
                discovery.environments().get("forbric-selfcheck-broken") == Side.DEDICATED_SERVER
                        && discovery.environments().get("forbric-selfcheck-clientonly") == Side.CLIENT);

        check("没有 fabric.mod.json 的 jar 被记为 not-a-fabric-mod（不是错误）",
                discovery.skipped().stream().anyMatch(s ->
                        s.path().getFileName().toString().equals("c-plain-library.jar")
                                && FabricModDiscovery.REASON_NOT_A_FABRIC_MOD.equals(s.reason())));
        check("坏元数据 jar 被记为 invalid-fabric-mod-json",
                discovery.skipped().stream().anyMatch(s ->
                        s.path().getFileName().toString().equals("d-bad-metadata.jar")
                                && FabricModDiscovery.REASON_INVALID_METADATA.equals(s.reason())));
        check("无元数据的库 jar 仍然是 classpath 根（它的类必须可加载）",
                discovery.classpathRoots().stream().anyMatch(p ->
                        p.getFileName().toString().equals("c-plain-library.jar")));
        Path nestedExtracted = discovery.mods().stream()
                .filter(h -> h.id().equals("forbric-selfcheck-nested"))
                .map(FabricModHandle::root).findFirst().orElse(null);
        check("嵌套 jar 被解包到缓存目录并真实存在",
                nestedExtracted != null && Files.isRegularFile(nestedExtracted)
                        && nestedExtracted.startsWith(jijCache));

        System.out.println("SELFCHECK --- 5. bootstrap 运行时（安装 FabricBridge） ---");
        FabricCompatRuntime.resetForSelfCheck();
        FabricCompatRuntime.Settings settings = new FabricCompatRuntime.Settings(
                work, configDir, List.of(modsDir), List.of(), jijCache,
                "26.2-selfcheck", "0.19.5", EnvType.SERVER,
                FabricRuntimeSelfCheck.class.getClassLoader(),
                FabricModDiscovery.DEFAULT_MAX_NESTING_DEPTH);
        FabricCompatRuntime runtime = FabricCompatRuntime.bootstrap(settings);

        check("状态为 READY", runtime.state() == FabricCompatRuntime.State.READY);
        check("FabricBridge 已安装", FabricBridge.isInstalled());
        check("FabricBridge.get() 返回同一个运行时", FabricBridge.get() == runtime);
        check("bridge.mods() 有 3 个模组（4 个被发现，client-only 被端剔除）",
                FabricBridge.get().mods().size() == 3);
        check("client-only 模组被端剔除且可查询到剔除原因",
                runtime.excludedMods().size() == 1
                        && "forbric-selfcheck-clientonly".equals(runtime.excludedMods().get(0).id()));
        check("isModLoaded(\"forbric-selfcheck-clientonly\") 为 false（专服上它没被加载）",
                !FabricBridge.get().isModLoaded("forbric-selfcheck-clientonly"));
        check("isModLoaded(\"forbric-selfcheck-nested\") 为 true（Fabric 语义要求嵌套 jar 可被查到）",
                FabricBridge.get().isModLoaded("forbric-selfcheck-nested"));
        check("bridge.gameDir() 透传", settings.gameDir().equals(FabricBridge.get().gameDir()));
        check("bridge.configDir() 透传", configDir.equals(FabricBridge.get().configDir()));
        check("bridge.gameVersion() 透传", "26.2-selfcheck".equals(FabricBridge.get().gameVersion()));
        check("bridge.loaderVersion() 透传", "0.19.5".equals(FabricBridge.get().loaderVersion()));
        check("bridge.environmentType() 为 SERVER", FabricBridge.get().environmentType() == EnvType.SERVER);

        System.out.println("SELFCHECK --- 6. 类加载器父子关系 ---");
        FabricModClassLoader loader = (FabricModClassLoader) runtime.modClassLoader().orElseThrow();
        System.out.println("SELFCHECK   " + loader);
        Class<?> shimFromParent = loader.loadClass("net.fabricmc.api.ModInitializer");
        Class<?> shimDirect = Class.forName("net.fabricmc.api.ModInitializer");
        check("shim 接口由父加载器提供（parent-first）：两次解析得到同一个 Class 对象",
                shimFromParent == shimDirect);
        check("shim 接口的加载器就是父加载器",
                shimFromParent.getClassLoader() == loader.getParent());
        Class<?> modClass = loader.loadClass("forbric.selfcheck.SelfCheckMod");
        check("模组类由 FabricModClassLoader 定义", modClass.getClassLoader() == loader);
        check("接口来自父、实现来自子，二者可以互相赋值",
                shimFromParent.isAssignableFrom(modClass));
        check("无元数据的库 jar 的类可以从同一个加载器加载",
                loader.loadClass("forbric.selfcheck.plain.PlainLibrary") != null);

        boolean refused = false;
        String refusalMessage = "";
        try {
            loader.loadClass("net.minecraft.world.level.Level");
        } catch (ClassNotFoundException e) {
            refused = true;
            refusalMessage = String.valueOf(e.getMessage());
        }
        check("父加载器找不到 net.minecraft.* 时拒绝回落到模组根（不静默分叉类型）", refused);
        check("拒绝消息说明了原因", refusalMessage.contains("拒绝从 Fabric 模组根加载平台类"));
        check("isNeverShadowed 判定覆盖平台前缀",
                FabricModClassLoader.isNeverShadowed("net.minecraft.world.level.Level")
                        && FabricModClassLoader.isNeverShadowed("net.fabricmc.api.ModInitializer")
                        && FabricModClassLoader.isNeverShadowed("net.neoforged.fml.loading.FMLLoader")
                        && !FabricModClassLoader.isNeverShadowed("forbric.selfcheck.SelfCheckMod"));

        System.out.println("SELFCHECK --- 7. entrypoint 调用（关键一步） ---");
        FabricCompatRuntime.RunSummary preLaunch =
                runtime.runEntrypoints(FabricEntrypointKind.PRE_LAUNCH);
        System.out.println("SELFCHECK   preLaunch summary=" + preLaunch);
        check("preLaunch：1 个成功调用", preLaunch.invoked() == 1);
        check("合成模组按真实 Fabric 名 net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint 编译，"
                        + "并被 resolver 按真名优先解析成功（接口来自父加载器）",
                preLaunch.invoked() == 1 && preLaunch.failed() == 0);
        check("marker 证明 onPreLaunch() 真的执行了",
                Files.readString(marker).contains("preLaunch:forbric.selfcheck.SelfCheckMod"));

        FabricCompatRuntime.RunSummary main = runtime.runEntrypoints(FabricEntrypointKind.MAIN);
        System.out.println("SELFCHECK   main summary=" + main);
        check("main：3 个可加载模组声明了该 entrypoint", main.withEntrypoint() == 3);
        check("main：2 个成功调用", main.invoked() == 2);
        check("main：1 个失败且被隔离（坏模组）", main.failed() == 1);

        String markerText = Files.exists(marker) ? Files.readString(marker) : "";
        System.out.println("SELFCHECK   marker 文件内容:");
        for (String line : markerText.split("\n")) {
            if (!line.isBlank()) {
                System.out.println("SELFCHECK     " + line);
            }
        }
        check("marker 证明 SelfCheckMod.onInitialize() 真的执行了",
                markerText.contains("main:forbric.selfcheck.SelfCheckMod"));
        check("marker 证明 JiJ 嵌套模组的 onInitialize() 也真的执行了",
                markerText.contains("main:forbric.selfcheck.nested.NestedMod"));
        check("marker 证明 client-only 模组在专服上<b>没有</b>被执行",
                !markerText.contains("forbric.selfcheck.clientonly.ClientOnlyMod"));

        FabricCompatRuntime.RunSummary server = runtime.runEntrypoints(FabricEntrypointKind.SERVER);
        System.out.println("SELFCHECK   server summary=" + server);
        check("server：1 个成功调用", server.invoked() == 1);
        check("marker 证明 onInitializeServer() 真的执行了",
                Files.readString(marker).contains("server:forbric.selfcheck.SelfCheckMod"));

        FabricCompatRuntime.RunSummary client = runtime.runEntrypoints(FabricEntrypointKind.CLIENT);
        System.out.println("SELFCHECK   client summary=" + client);
        check("client 入口点在 SERVER 端被拒绝驱动", client.invoked() == 0 && !client.alreadyRun());

        FabricCompatRuntime.RunSummary mainAgain = runtime.runEntrypoints(FabricEntrypointKind.MAIN);
        System.out.println("SELFCHECK   main(第二次) summary=" + mainAgain);
        check("重复驱动被幂等拦住（FML 事件是逐容器触发的）",
                mainAgain.alreadyRun() && mainAgain.invoked() == 0);

        System.out.println("SELFCHECK --- 8. 失败隔离 ---");
        List<FabricCompatRuntime.Failure> recorded = runtime.failures();
        for (FabricCompatRuntime.Failure failure : recorded) {
            System.out.println("SELFCHECK   " + failure.describe());
        }
        check("恰好记录 1 条模组级失败", recorded.size() == 1);
        if (recorded.size() == 1) {
            FabricCompatRuntime.Failure failure = recorded.get(0);
            check("失败归属到坏模组而不是 Good 模组",
                    "forbric-selfcheck-broken".equals(failure.modId()));
            check("失败带 entrypoint key 与目标",
                    "main".equals(failure.entrypointKey())
                            && "forbric.selfcheck.broken.BrokenMod".equals(failure.target()));
            check("失败保留了真实异常类型与消息",
                    failure.errorType().contains("IllegalStateException")
                            && failure.message().contains("intentional self-check failure"));
        }
        check("坏模组失败后，好模组仍然完成了调用（这就是隔离）",
                main.invoked() == 2 && recorded.size() == 1);

        runtime.report();

        System.out.println("SELFCHECK --- 9. bootstrap 失败时必须清空 FabricBridge ---");
        FabricCompatRuntime.resetForSelfCheck();
        check("resetForSelfCheck 后 FabricBridge 未安装", !FabricBridge.isInstalled());
        boolean loudFailure = false;
        try {
            FabricBridge.get();
        } catch (IllegalStateException e) {
            loudFailure = e.getMessage().contains("not initialised");
        }
        check("桥未安装时 FabricBridge.get() 响亮抛错（shim 不会看到半个加载器）", loudFailure);

        FabricCompatRuntime.Settings brokenSettings = new FabricCompatRuntime.Settings(
                work, configDir, List.of(modsDir), List.of(), jijCache,
                "26.2-selfcheck", "0.19.5", EnvType.SERVER,
                FabricRuntimeSelfCheck.class.getClassLoader(), -1);
        boolean threw = false;
        try {
            FabricCompatRuntime.bootstrap(brokenSettings);
        } catch (Throwable t) {
            threw = true;
            System.out.println("SELFCHECK   bootstrap 如预期失败: " + t.getClass().getName()
                    + ": " + t.getMessage());
        }
        check("非法配置导致 bootstrap 抛错", threw);
        check("bootstrap 失败后 FabricBridge 被清空（不会留下半初始化的桥）",
                !FabricBridge.isInstalled());
        check("bootstrap 失败被记录", FabricCompatRuntime.bootstrapFailure() != null);

        boolean refusesRetry = false;
        try {
            FabricCompatRuntime.bootstrap(settings);
        } catch (IllegalStateException e) {
            refusesRetry = e.getMessage().contains("bootstrap 失败");
        }
        check("失败后不再重试（避免半初始化的反复尝试）", refusesRetry);
        FabricCompatRuntime.resetForSelfCheck();
    }

    // ------------------------------------------------------------------
    // 真实 jar 的只读发现
    // ------------------------------------------------------------------

    private static void realWorldDiscovery(Path directory, Path cacheDir) {
        System.out.println("SELFCHECK ===== 真实 jar 发现（只读，不调用）: " + directory + " =====");
        if (!Files.isDirectory(directory)) {
            System.out.println("SELFCHECK 目录不存在，跳过: " + directory);
            return;
        }
        FabricModDiscovery.Result result = FabricModDiscovery.scan(
                new FabricModDiscovery.Config(List.of(directory), List.of(), cacheDir,
                        FabricModDiscovery.DEFAULT_MAX_NESTING_DEPTH));
        System.out.println("SELFCHECK 发现模组 " + result.mods().size()
                + " 个, classpathRoots=" + result.classpathRoots().size()
                + ", skipped=" + result.skipped().size()
                + ", notes=" + result.notes().size());
        int shown = 0;
        for (FabricModHandle handle : result.mods()) {
            if (shown++ >= 40) {
                System.out.println("SELFCHECK   ... 其余 " + (result.mods().size() - 40) + " 个省略");
                break;
            }
            System.out.println("SELFCHECK   " + handle.id() + " " + handle.version()
                    + " entrypoints=" + handle.entrypoints().keySet()
                    + " mixins=" + handle.mixinConfigs().size()
                    + " aw=" + handle.accessWideners().size()
                    + " depends=" + handle.depends());
        }
        int shownSkipped = 0;
        for (FabricModDiscovery.Skipped skipped : result.skipped()) {
            if (shownSkipped++ >= 20) {
                System.out.println("SELFCHECK   ... 其余 skipped 省略");
                break;
            }
            System.out.println("SELFCHECK   skipped " + skipped.path().getFileName()
                    + " [" + skipped.reason() + "] " + skipped.detail());
        }
        long jij = result.classpathRoots().stream()
                .filter(p -> p.startsWith(cacheDir)).count();
        System.out.println("SELFCHECK 其中从嵌套 jar 解包出来的根: " + jij);
    }

    // ------------------------------------------------------------------
    // 合成源码
    // ------------------------------------------------------------------

    /** 生成代码里的"写证据文件"辅助方法；用 StringBuilder 拼接以避开文本块里的路径转义问题。 */
    private static String markerHelper() {
        return """
                    private static void mark(String phase, String who) {
                        String target = System.getProperty("forbric.selfcheck.marker");
                        if (target == null) {
                            throw new IllegalStateException("forbric.selfcheck.marker is not set");
                        }
                        try {
                            java.nio.file.Files.write(java.nio.file.Paths.get(target),
                                    (phase + ":" + who + "\\n")
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                    java.nio.file.StandardOpenOption.CREATE,
                                    java.nio.file.StandardOpenOption.APPEND);
                        } catch (Exception e) {
                            throw new RuntimeException("mark failed", e);
                        }
                    }
                """;
    }

    private static String selfCheckModSource() {
        return """
                package forbric.selfcheck;

                import net.fabricmc.api.DedicatedServerModInitializer;
                import net.fabricmc.api.ModInitializer;
                import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

                public class SelfCheckMod implements ModInitializer, DedicatedServerModInitializer,
                        PreLaunchEntrypoint {
                """ + markerHelper() + """
                    @Override
                    public void onPreLaunch() {
                        mark("preLaunch", getClass().getName());
                    }

                    @Override
                    public void onInitialize() {
                        mark("main", getClass().getName());
                    }

                    @Override
                    public void onInitializeServer() {
                        mark("server", getClass().getName());
                    }
                }
                """;
    }

    private static String nestedModSource() {
        return """
                package forbric.selfcheck.nested;

                import net.fabricmc.api.ModInitializer;

                public class NestedMod implements ModInitializer {
                """ + markerHelper() + """
                    @Override
                    public void onInitialize() {
                        mark("main", getClass().getName());
                    }
                }
                """;
    }

    private static String brokenModSource() {
        return """
                package forbric.selfcheck.broken;

                import net.fabricmc.api.ModInitializer;

                public class BrokenMod implements ModInitializer {
                    @Override
                    public void onInitialize() {
                        throw new IllegalStateException("intentional self-check failure from BrokenMod");
                    }
                }
                """;
    }

    private static String plainLibrarySource() {
        return """
                package forbric.selfcheck.plain;

                /** 一个没有 fabric.mod.json 的普通库类：必须仍然可加载。 */
                public class PlainLibrary {
                    public static String hello() {
                        return "plain";
                    }
                }
                """;
    }

    private static String clientOnlyModSource() {
        return """
                package forbric.selfcheck.clientonly;

                import net.fabricmc.api.ModInitializer;

                public class ClientOnlyMod implements ModInitializer {
                """ + markerHelper() + """
                    @Override
                    public void onInitialize() {
                        mark("main", getClass().getName());
                    }
                }
                """;
    }

    private static String selfCheckMetadata() {
        return """
                {
                  "schemaVersion": 1,
                  "id": "forbric-selfcheck",
                  "version": "1.0.0",
                  "name": "Forbric Self Check Mod",
                  "environment": "*",
                  "entrypoints": {
                    "preLaunch": ["forbric.selfcheck.SelfCheckMod"],
                    "main": ["forbric.selfcheck.SelfCheckMod"],
                    "server": ["forbric.selfcheck.SelfCheckMod"]
                  },
                  "mixins": ["selfcheck.mixins.json"],
                  "accessWidener": "selfcheck.accesswidener",
                  "depends": {
                    "minecraft": "26.2",
                    "fabric-api": "*"
                  }
                }
                """;
    }

    private static String nestedMetadata() {
        return """
                {
                  "schemaVersion": 1,
                  "id": "forbric-selfcheck-nested",
                  "version": "0.1.0",
                  "name": "Forbric Self Check Nested (JiJ)",
                  "environment": "*",
                  "entrypoints": {
                    "main": ["forbric.selfcheck.nested.NestedMod"]
                  }
                }
                """;
    }

    private static String brokenMetadata() {
        return """
                {
                  "schemaVersion": 1,
                  "id": "forbric-selfcheck-broken",
                  "version": "1.0.0",
                  "name": "Forbric Self Check Broken Mod",
                  "environment": "server",
                  "entrypoints": {
                    "main": ["forbric.selfcheck.broken.BrokenMod"]
                  }
                }
                """;
    }

    private static String clientOnlyMetadata() {
        return """
                {
                  "schemaVersion": 1,
                  "id": "forbric-selfcheck-clientonly",
                  "version": "1.0.0",
                  "name": "Forbric Self Check Client Only Mod",
                  "environment": "client",
                  "entrypoints": {
                    "main": ["forbric.selfcheck.clientonly.ClientOnlyMod"]
                  }
                }
                """;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static byte[] jarOf(Map<String, byte[]> entries) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(buffer)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return -1;
        }
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("SELFCHECK   [ok]   " + description);
        } else {
            failures.add(description);
            System.out.println("SELFCHECK   [FAIL] " + description);
        }
    }
}
