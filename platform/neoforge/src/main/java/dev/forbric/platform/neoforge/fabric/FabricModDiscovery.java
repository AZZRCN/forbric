package dev.forbric.platform.neoforge.fabric;

import dev.forbric.core.MetadataFormat;
import dev.forbric.core.Side;
import dev.forbric.descriptor.DescriptorLoader;
import dev.forbric.descriptor.Dependency;
import dev.forbric.descriptor.DependencyKind;
import dev.forbric.descriptor.Problem;
import dev.forbric.descriptor.UnifiedModDescriptor;
import dev.forbric.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Forbric 自己的 Fabric 模组发现层（P03/P05 的运行时落地）。
 *
 * <h2>为什么不用 FML 的发现层</h2>
 * Fabric 模组不是 FML 模组：{@code fabric.mod.json} 不在 FML 的识别范围内。宿主不能把这些 jar
 * 交给 FML，否则要么被当成坏 mod 报错，要么被静默忽略。因此 Forbric 自己扫描、自己解析、
 * 自己加载——这正是"第二种模组"免于被 FML 改写的关键。
 *
 * <h2>元数据解析：复用中立层，不重写解析器</h2>
 * 解析一律走 {@link DescriptorLoader}（{@code forbric/build/forbric-neutral.jar}，
 * 即 {@code dev/forbric/descriptor}）。本类只做"从哪里读"和"发现顺序"，不做 JSON 语义——
 * 两套解析器并存必然分叉，这正是要避免的。
 *
 * <h2>嵌套 jar（JiJ）是必须的，不是可选项</h2>
 * 真实 Fabric 模组把依赖装在 {@code META-INF/jars/} 里。以 {@code sodium-fabric-0.9.2+mc26.2.jar}
 * 为例：1081 个条目中有 9 个嵌套 jar（fabric-api-base、fabric-lifecycle-events-v1、
 * fabric-renderer-api-v1……）。这些嵌套 jar 每一个都是<b>独立的模组</b>：它们自带
 * {@code fabric.mod.json}，会声明自己的 entrypoint 与 mixin。Fabric 的语义就是"每个 JiJ jar
 * 是一个真实 mod"，所以一个 Fabric 模组调用 {@code FabricLoader.isModLoaded("fabric-api-base")}
 * 时必须得到 {@code true}。因此本类<b>递归</b>发现嵌套 jar，并允许嵌套再嵌套。
 *
 * <p>同时处理 Forge/NeoForge 的 {@code META-INF/jarjar/}：作为 Fabric 宿主我们会遇到
 * "Fabric 目标 + Forge 布局"的混合 jar，多识别一个前缀几乎没有成本。
 *
 * <h2>为什么把嵌套 jar 解包到磁盘</h2>
 * {@link java.net.URLClassLoader} 只能从"文件"或 URL 加载，无法寻址 {@code a.jar} 内部
 * 条目 {@code META-INF/jars/b.jar}。可选方案有三种：
 * <ol>
 *   <li>为每一层嵌套造一个 URLClassLoader（父子链）——父子链会放大"类被两个加载器定义"
 *       的风险，且层级深度不受控；</li>
 *   <li>注册自定义 {@code URLStreamHandler}——需要自定义协议，且 {@code ZipFile} 句柄
 *       生命周期难以管理；</li>
 *   <li><b>解包到缓存目录，全部平铺成同一个 classloader 的根路径（本实现的选择）。</b>
 *       内层 jar 与顶层 jar 在同一个加载器里，不存在"同名类被不同层定义"的问题。</li>
 * </ol>
 * 缓存目录按<b>内容 SHA-256</b> 寻址（{@code <cache>/<sha256>/<原名>.jar}），因此
 * 重复的嵌套 jar 只解包一次、不会互相覆盖，重复运行时也不会重写。
 *
 * <h2>什么算"不是 Fabric 模组"</h2>
 * 一个没有 {@code fabric.mod.json} 的 jar 是<b>正常情况</b>（FML 模组、纯库 jar），
 * 记为 {@link Skipped}（reason = {@link #REASON_NOT_A_FABRIC_MOD}）而<b>不是错误</b>；
 * 但它仍然是 classpath 根——嵌套 jar 里的纯库（例如某个 bundled 的 ASM/Gson）必须可加载，
 * 只是它不产生一个模组句柄。
 *
 * <h2>刻意没做的</h2>
 * <ul>
 *   <li>依赖求解、版本区间匹配、{@code breaks}/{@code conflicts} 处置（P04）：本类只记录
 *       {@code depends} 原文，不排序、不校验、不剔除。缺依赖不会在这里失败。</li>
 *   <li>{@code recommends}/{@code suggests}/{@code conflicts}/{@code breaks} 不进入
 *       {@link FabricModHandle#depends()}（该字段按冻结接口的文档只放硬依赖）。</li>
 *   <li>模组目录只扫<b>顶层</b>（与 Fabric 的 {@code ModCandidateFinder} 一致），不递归子目录。</li>
 *   <li>不改动 {@code fabric.mod.json}，不做 {@code ${version}} 占位符插值。</li>
 * </ul>
 */
public final class FabricModDiscovery {

    /** Fabric 要求元数据位于<strong>归档根</strong>，不在 {@code META-INF} 下。 */
    public static final String FABRIC_METADATA_ENTRY = "fabric.mod.json";

    /** 被识别的嵌套 jar 位置（Fabric 约定 + Forge 约定）。 */
    public static final List<String> NESTED_JAR_PREFIXES =
            List.of("META-INF/jars/", "META-INF/jarjar/");

    /** 嵌套递归的最大深度；超过则停止并记 note（不静默截断）。 */
    public static final int DEFAULT_MAX_NESTING_DEPTH = 4;

    public static final String REASON_NOT_A_FABRIC_MOD = "not-a-fabric-mod";
    public static final String REASON_INVALID_METADATA = "invalid-fabric-mod-json";
    public static final String REASON_DUPLICATE_MOD_ID = "duplicate-mod-id";
    public static final String REASON_MISSING = "candidate-missing";
    public static final String REASON_UNREADABLE = "candidate-unreadable";
    public static final String REASON_NESTED_EXTRACTION_FAILED = "nested-jar-extraction-failed";
    public static final String REASON_NESTED_EXTRACTION_DISABLED = "nested-jar-extraction-disabled";
    public static final String REASON_DEPTH_LIMIT = "nested-jar-depth-limit";

    private FabricModDiscovery() {
    }

    // ------------------------------------------------------------------
    // 配置 / 结果
    // ------------------------------------------------------------------

    /**
     * 发现配置。
     *
     * @param modDirectories         扫描的模组目录（只扫顶层）；不存在会被记为 skipped
     * @param explicitJars           额外的显式候选（文件或已解包的目录），按给定顺序
     * @param nestedJarCacheDirectory 嵌套 jar 解包缓存目录；{@code null} 表示不做嵌套发现
     * @param maxNestingDepth        嵌套递归深度上限
     */
    public record Config(
            List<Path> modDirectories,
            List<Path> explicitJars,
            Path nestedJarCacheDirectory,
            int maxNestingDepth) {

        public Config {
            modDirectories = modDirectories == null ? List.of() : List.copyOf(modDirectories);
            explicitJars = explicitJars == null ? List.of() : List.copyOf(explicitJars);
            if (maxNestingDepth < 0) {
                throw new IllegalArgumentException("maxNestingDepth 不能为负：" + maxNestingDepth);
            }
        }

        /** 只扫一个模组目录、不处理嵌套 jar 的最小配置。 */
        public static Config of(Path modsDirectory) {
            return new Config(List.of(modsDirectory), List.of(), null, 0);
        }

        /** 完整配置。 */
        public static Config of(Path modsDirectory, List<Path> explicitJars, Path nestedJarCacheDirectory) {
            return new Config(List.of(modsDirectory), explicitJars, nestedJarCacheDirectory,
                    DEFAULT_MAX_NESTING_DEPTH);
        }
    }

    /**
     * 一个被跳过的候选。
     *
     * @param path   候选路径
     * @param reason 机器可读原因（见本类的 {@code REASON_*} 常量）
     * @param detail 人类可读补充
     */
    public record Skipped(Path path, String reason, String detail) {
        public Skipped {
            reason = reason == null ? "" : reason;
            detail = detail == null ? "" : detail;
        }

        @Override
        public String toString() {
            return "skipped " + path + " [" + reason + "] " + detail;
        }
    }

    /**
     * 发现结果。
     *
     * @param mods          成功解析出 {@code fabric.mod.json} 的模组句柄，按发现顺序
     * @param classpathRoots 应当放进 Fabric classloader 的全部根路径（含"不是模组"的嵌套库 jar）
     * @param environments  模组 id → 元数据声明的端约束，供运行时做端侧剔除
     * @param skipped       被跳过的候选，永不静默丢弃
     * @param notes         发现过程中的非致命说明（库 jar、截断、去重……）
     */
    public record Result(
            List<FabricModHandle> mods,
            List<Path> classpathRoots,
            Map<String, Side> environments,
            List<Skipped> skipped,
            List<String> notes) {

        public Result {
            mods = List.copyOf(mods);
            classpathRoots = List.copyOf(classpathRoots);
            environments = Map.copyOf(environments);
            skipped = List.copyOf(skipped);
            notes = List.copyOf(notes);
        }

        /** 成功发现的模组数。 */
        public int modCount() {
            return mods.size();
        }
    }

    /** 队列里的一个候选项。 */
    private record Candidate(Path path, int depth) {
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    /** 按配置扫描。永不抛异常：单个候选的任何失败都变成 {@link Skipped}。 */
    public static Result scan(Config config) {
        Objects.requireNonNull(config, "config");

        Map<String, FabricModHandle> byId = new LinkedHashMap<>();
        Map<String, Side> environments = new LinkedHashMap<>();
        Set<Path> roots = new LinkedHashSet<>();
        List<Skipped> skipped = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Deque<Candidate> queue = new ArrayDeque<>();

        for (Path dir : config.modDirectories()) {
            collectModDirectory(dir, queue, roots, byId, environments, skipped, notes);
        }
        for (Path explicit : config.explicitJars()) {
            enqueueExplicit(explicit, queue, skipped);
        }

        while (!queue.isEmpty()) {
            Candidate candidate = queue.poll();
            Path path = normalize(candidate.path());
            if (!roots.add(path)) {
                continue;
            }
            if (Files.isDirectory(path)) {
                // 显式传入的已解包目录：与模组目录里的目录走同一套逻辑。
                processExploded(path, byId, environments, skipped, notes);
            } else {
                processJar(path, candidate.depth(), config, queue, byId, environments, skipped, notes);
            }
        }

        return new Result(new ArrayList<>(byId.values()), new ArrayList<>(roots),
                environments, skipped, notes);
    }

    private static void collectModDirectory(Path dir, Deque<Candidate> queue, Set<Path> roots,
                                            Map<String, FabricModHandle> byId, Map<String, Side> environments,
                                            List<Skipped> skipped, List<String> notes) {
        Path normalized = normalize(dir);
        if (!Files.isDirectory(normalized)) {
            skipped.add(new Skipped(normalized, REASON_MISSING,
                    "模组目录不存在或不是目录；跳过（这不是错误，可能只是还没建）"));
            return;
        }
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(normalized)) {
            for (Path entry : stream) {
                entries.add(entry);
            }
        } catch (IOException e) {
            skipped.add(new Skipped(normalized, REASON_UNREADABLE,
                    "无法列出目录: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
            return;
        }
        // 排序保证发现顺序确定（同一目录两次扫描得到同一结果）。
        entries.sort((a, b) -> nameOf(a).compareToIgnoreCase(nameOf(b)));

        for (Path entry : entries) {
            if (Files.isDirectory(entry)) {
                Path dirPath = normalize(entry);
                if (!roots.add(dirPath)) {
                    continue;
                }
                processExploded(dirPath, byId, environments, skipped, notes);
            } else if (isJar(entry)) {
                queue.add(new Candidate(normalize(entry), 0));
            }
            // 其他文件（.disabled、.jar.txt、目录外资源）不是候选，连 skipped 都不记——
            // 记录它们只会把"不是 Fabric 模组"的表达力稀释成噪音。
        }
    }

    private static void enqueueExplicit(Path explicit, Deque<Candidate> queue, List<Skipped> skipped) {
        Path normalized = normalize(explicit);
        if (!Files.exists(normalized)) {
            skipped.add(new Skipped(normalized, REASON_MISSING, "显式指定的候选不存在"));
            return;
        }
        if (!Files.isDirectory(normalized) && !isJar(normalized)) {
            skipped.add(new Skipped(normalized, REASON_NOT_A_FABRIC_MOD,
                    "显式候选既不是目录也不是 .jar"));
            return;
        }
        queue.add(new Candidate(normalized, 0));
    }

    private static void processExploded(Path dir, Map<String, FabricModHandle> byId,
                                        Map<String, Side> environments, List<Skipped> skipped,
                                        List<String> notes) {
        Path metadata = dir.resolve(FABRIC_METADATA_ENTRY);
        if (!Files.isRegularFile(metadata)) {
            skipped.add(new Skipped(dir, REASON_NOT_A_FABRIC_MOD,
                    "已解包目录根部没有 " + FABRIC_METADATA_ENTRY));
            return;
        }
        String text;
        try {
            text = new String(Files.readAllBytes(metadata), StandardCharsets.UTF_8);
        } catch (IOException e) {
            skipped.add(new Skipped(dir, REASON_UNREADABLE,
                    "读取 " + FABRIC_METADATA_ENTRY + " 失败: " + e.getMessage()));
            return;
        }
        register(text, dir.toString(), dir, byId, environments, skipped, notes);
    }

    private static void processJar(Path jar, int depth, Config config, Deque<Candidate> queue,
                                   Map<String, FabricModHandle> byId, Map<String, Side> environments,
                                   List<Skipped> skipped, List<String> notes) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(FABRIC_METADATA_ENTRY);
            if (entry == null) {
                skipped.add(new Skipped(jar, REASON_NOT_A_FABRIC_MOD,
                        "jar 根部没有 " + FABRIC_METADATA_ENTRY
                                + "（FML 模组或纯库；仍会作为 classpath 根）"));
            } else {
                String text;
                try (InputStream in = zip.getInputStream(entry)) {
                    text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                register(text, jar + "!" + FABRIC_METADATA_ENTRY, jar, byId, environments, skipped, notes);
                noteMissingDeclaredNestedJars(text, jar, zip, notes);
            }
            discoverNestedJars(jar, depth, config, zip, queue, skipped, notes);
        } catch (IOException e) {
            skipped.add(new Skipped(jar, REASON_UNREADABLE,
                    "无法读取 jar: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    private static void register(String metadataText, String sourcePath, Path root,
                                 Map<String, FabricModHandle> byId, Map<String, Side> environments,
                                 List<Skipped> skipped, List<String> notes) {
        DescriptorLoader.Result parsed = DescriptorLoader.parseText(
                MetadataFormat.FABRIC_MOD_JSON, metadataText, sourcePath);
        if (!parsed.ok()) {
            List<Problem> errors = parsed.errors();
            String detail = errors.isEmpty() ? "解析失败但没有 ERROR 详情" : errors.get(0).describe();
            skipped.add(new Skipped(root, REASON_INVALID_METADATA, detail));
            return;
        }
        List<UnifiedModDescriptor> descriptors = parsed.descriptors();
        if (descriptors.isEmpty()) {
            skipped.add(new Skipped(root, REASON_INVALID_METADATA, "解析成功但没有产出描述符"));
            return;
        }
        // fabric.mod.json 一个文件只声明一个模组；mods.toml 才允许多个。
        UnifiedModDescriptor descriptor = descriptors.get(0);
        String id = descriptor.modId();
        if (byId.containsKey(id)) {
            FabricModHandle existing = byId.get(id);
            skipped.add(new Skipped(root, REASON_DUPLICATE_MOD_ID,
                    "模组 id \"" + id + "\" 已由 " + existing.root() + " 提供；Fabric 同样只允许一个容器"));
            return;
        }

        Map<String, String> depends = new LinkedHashMap<>();
        for (Dependency dependency : descriptor.dependencies()) {
            if (dependency.kind() == DependencyKind.REQUIRED) {
                depends.putIfAbsent(dependency.modId(), dependency.versionRange());
            }
        }

        Set<String> provides = new LinkedHashSet<>();
        try {
            var json = Json.parse(metadataText);
            if (json instanceof Json.Value.Obj obj) {
                var declared = obj.get("provides");
                if (declared instanceof Json.Value.Obj p) {
                    provides.addAll(p.members().keySet());
                } else if (declared instanceof Json.Value.Arr a) {
                    for (var element : a.elements()) {
                        if (element instanceof Json.Value.Str str && !str.value().isBlank()) {
                            provides.add(str.value());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // DescriptorLoader already validated the file; this is only the Fabric provides alias.
        }
        FabricModHandle handle = new FabricModHandle(
                id,
                descriptor.displayName(),
                descriptor.version(),
                root,
                descriptor.entrypointTargetMap(),
                descriptor.mixinConfigs(),
                descriptor.accessWideners(),
                depends,
                provides);
        byId.put(id, handle);
        environments.put(id, descriptor.environment());

        if (!handle.mixinConfigs().isEmpty()) {
            notes.add("模组 " + id + " 声明了 " + handle.mixinConfigs().size()
                    + " 个 mixin 配置，但 Forbric 尚未实现 mixin 应用（见 FabricModDiscovery 的类注释）");
        }
        if (!handle.accessWideners().isEmpty()) {
            notes.add("模组 " + id + " 声明了 " + handle.accessWideners().size()
                    + " 个 access widener；此处的职责只是如实登记声明。翻译与生效由发现期的 "
                    + "dev.forbric.bootstrap.AccessWidenerTranslation 完成（Fabric AW -> NeoForge AT，"
                    + "由 FML 的 neoforge:access_transformer 在 mixin 之前施加）。");
        }
    }

    /**
     * Fabric's {@code jars} array is a declaration, not a promise that the archive is intact.
     * Production Fabric Loader only warns about missing nested jars in a development environment;
     * Forbric should always give the user a named diagnostic without turning it into a fabricated
     * hard refusal (the reference runtime itself continues). This is generic and ids-free.
     */
    private static void noteMissingDeclaredNestedJars(String metadataText, Path owner, ZipFile zip,
                                                       List<String> notes) {
        try {
            if (!(Json.parse(metadataText) instanceof Json.Value.Obj root)) {
                return;
            }
            var jars = root.array("jars");
            if (jars.isEmpty()) {
                return;
            }
            for (Json.Value element : jars.get().elements()) {
                if (!(element instanceof Json.Value.Obj entry)) {
                    continue;
                }
                String file = entry.string("file", "");
                if (!file.isBlank() && zip.getEntry(file) == null) {
                    notes.add("模组 " + owner.getFileName() + " 声明了嵌套 jar " + file
                            + "，但归档中不存在；该嵌套 mod 不会被加载");
                }
            }
        } catch (RuntimeException ignored) {
            // Metadata was already parsed by DescriptorLoader; a failure here must not change
            // discovery semantics. The normal parser diagnostics remain authoritative.
        }
    }

    private static void discoverNestedJars(Path owner, int depth, Config config, ZipFile zip,
                                           Deque<Candidate> queue, List<Skipped> skipped,
                                           List<String> notes) {
        List<ZipEntry> nested = new ArrayList<>();
        java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) {
                continue;
            }
            String name = entry.getName();
            if (!isNestedJarEntry(name)) {
                continue;
            }
            nested.add(entry);
        }
        if (nested.isEmpty()) {
            return;
        }
        nested.sort((a, b) -> a.getName().compareTo(b.getName()));

        Path cacheDir = config.nestedJarCacheDirectory();
        if (cacheDir == null) {
            for (ZipEntry entry : nested) {
                skipped.add(new Skipped(normalize(owner), REASON_NESTED_EXTRACTION_DISABLED,
                        "嵌套 jar " + entry.getName() + " 未解包（未配置缓存目录）；其类将无法加载"));
            }
            return;
        }
        if (depth >= config.maxNestingDepth()) {
            for (ZipEntry entry : nested) {
                skipped.add(new Skipped(normalize(owner), REASON_DEPTH_LIMIT,
                        "嵌套 jar " + entry.getName() + " 超过深度上限 " + config.maxNestingDepth()
                                + "，已停止递归（不会静默当成已加载）"));
            }
            return;
        }

        for (ZipEntry entry : nested) {
            byte[] bytes;
            try (InputStream in = zip.getInputStream(entry)) {
                bytes = in.readAllBytes();
            } catch (IOException e) {
                skipped.add(new Skipped(normalize(owner), REASON_NESTED_EXTRACTION_FAILED,
                        "读取嵌套 jar " + entry.getName() + " 失败: " + e.getMessage()));
                continue;
            }
            try {
                Path extracted = extractNestedJar(cacheDir, bytes, entry.getName());
                notes.add("从 " + owner.getFileName() + " 解包嵌套 jar " + entry.getName()
                        + " -> " + extracted);
                queue.add(new Candidate(extracted, depth + 1));
            } catch (IOException e) {
                skipped.add(new Skipped(normalize(owner), REASON_NESTED_EXTRACTION_FAILED,
                        "解包嵌套 jar " + entry.getName() + " 失败: "
                                + e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }
    }

    private static boolean isNestedJarEntry(String entryName) {
        String upper = entryName.toUpperCase(Locale.ROOT);
        if (!upper.endsWith(".JAR")) {
            return false;
        }
        for (String prefix : NESTED_JAR_PREFIXES) {
            if (entryName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解包一个嵌套 jar 到内容寻址的缓存目录。
     *
     * <p>路径是 {@code <cache>/<sha256>/<原文件名>.jar}。用内容哈希而不是递增编号，是为了让
     * 同一份嵌套 jar 在多次运行、多个父 jar 之间复用同一份解包结果：既省 IO，也避免
     * "同一个库被解包成两个路径 → 两个 classloader 根 → 同名类被定义两次"。
     */
    static Path extractNestedJar(Path cacheDirectory, byte[] bytes, String entryName) throws IOException {
        String hash = sha256Hex(bytes);
        String rawName = entryName.substring(entryName.lastIndexOf('/') + 1);
        String safeName = sanitizeFileName(rawName);
        Path dir = cacheDirectory.resolve(hash);
        Path target = dir.resolve(safeName);

        if (Files.isRegularFile(target) && Files.size(target) == bytes.length) {
            return target;
        }
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, safeName + ".", ".part");
        try {
            Files.write(temp, bytes, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return target;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必备算法；走到这里说明运行环境本身坏了。
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    /** 只保留安全字符，防止嵌套 jar 里的条目名带路径穿越或保留名。 */
    static String sanitizeFileName(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' || c == '+';
            out.append(safe ? c : '_');
        }
        String result = out.toString();
        return result.isEmpty() ? "nested.jar" : result;
    }

    static boolean isJar(Path path) {
        return nameOf(path).toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    private static String nameOf(Path path) {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
