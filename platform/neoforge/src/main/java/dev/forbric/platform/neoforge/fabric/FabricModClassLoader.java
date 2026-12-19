package dev.forbric.platform.neoforge.fabric;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Forbric 的 Fabric 模组类加载器。
 *
 * <h2>父子关系</h2>
 * 父加载器是 <b>Forbric 自己的类加载器</b>（宿主运行时里那个能看见 NeoForge/FML、
 * Minecraft 以及 {@code net.fabricmc.*} shim 的加载器）。子加载器的 URL 集合是所有
 * 被发现出来的 Fabric 模组根：顶层 mod jar、已解包的模组目录、以及从
 * {@code META-INF/jars/} / {@code META-INF/jarjar/} 解包出来的嵌套 jar。
 *
 * <p>这里<b>刻意不</b>建"每层嵌套一个加载器"的父子链：那样同名类可能被不同层级各定义一次，
 * 而 Minecraft 的类型系统不接受"两个 {@code net.minecraft.world.level.Level}"。
 * 见 {@link FabricModDiscovery} 关于解包到同一层的说明。
 *
 * <h2>parent-first，不是 child-first —— 以及为什么</h2>
 * 本加载器是<b>严格 parent-first</b>：{@link #loadClass(String, boolean)} 先无条件委托父加载器，
 * 只有父加载器抛 {@link ClassNotFoundException} 时才查自己的 URL。
 *
 * <p>真实的 Fabric Knot 对模组类偏向 child-first（模组可以覆盖自己的类，且游戏类由 Knot
 * 自己定义）。Forbric <b>不能</b>照抄这一点，原因是角色不同：
 * <ul>
 *   <li>Forbric 是<b>宿主之上的第二个加载器</b>。Minecraft、NeoForge/FML、以及
 *       {@code net.fabricmc.*} shim 都已经由宿主加载器定义过了。若这里 child-first，
 *       一个 Fabric 模组只要在 jar 里带上同名的 Minecraft 类（shadow jar、误打包、
 *       或恶意构造）就会让"模组看到的 {@code Level}"与"宿主看到的 {@code Level}"是两个
 *       不同的 {@code Class} 对象，代价是运行期 {@code ClassCastException} / {@code LinkageError}，
 *       而且报错点离原因非常远。</li>
 *   <li>反过来，parent-first 的代价（Fabric 模组无法用自带副本替换 MC/shim 的类）在本工程里
 *       正是<b>期望行为</b>：融合的前提就是双方共享同一份平台类型。</li>
 * </ul>
 *
 * <h2>"永不遮蔽"前缀：宁可失败也不静默分叉</h2>
 * 即使父加载器找不到，本加载器也不会从模组 jar 去加载
 * {@code java.*}、{@code net.minecraft.*}、{@code net.fabricmc.*}、{@code net.neoforged.*}、
 * {@code com.mojang.*}、Mixin/ASM 等平台的类，而是让 {@link ClassNotFoundException} 带着
 * 明确的说明抛出。理由：这些类"父加载器找不到"永远意味着环境配置错了，此时从模组 jar
 * 里摸一个副本出来只会把配置错误转换成一个更难查的类型错误——
 * 属于程序员错误，应当响亮失败（见任务约束"Fail loudly on programmer error"）。
 *
 * <h2>资源</h2>
 * 资源查询保留 {@link URLClassLoader} 的默认语义：先父后子，{@link #getResources(String)}
 * 返回父资源在前、模组资源在后的合并列表。因此模组<b>不能</b>覆盖 Minecraft 的
 * {@code assets/}、{@code data/}。这是保守选择：Forbric 没有实现 Fabric 的资源包
 * 优先级/覆盖规则（那是 {@code fabric-resource-loader} 的职责，属于 Fabric API 层）。
 *
 * <h2>刻意没做的</h2>
 * <ul>
 *   <li>不做类变换（无 Mixin 注入、无 access widener 应用、无 {@code KnotClassDelegate} 式
 *       双加载）。因此带 mixin 的模组会加载成功但 mixin 不生效——见
 *       {@link FabricCompatRuntime} 的"尚未支持"清单。</li>
 *   <li>不隔离模组之间：所有 Fabric 模组共享一个加载器（与 Fabric 的扁平类路径一致）。</li>
 *   <li>不支持在运行时追加"新模组"并让已加载类生效；{@link #addRoots(Collection)} 只应在
 *       加载任何模组类之前调用。</li>
 * </ul>
 */
public final class FabricModClassLoader extends URLClassLoader {

    static {
        // 允许并行加载：FML 的生命周期事件在 worker 线程上触发（见基线 §7.1.1），
        // 模组类可能被多个线程同时首次引用。
        ClassLoader.registerAsParallelCapable();
    }

    /**
     * 绝不允许被模组 jar 遮蔽的二进制名前缀。
     *
     * <p>父加载器找不到这些名字时，本加载器不回落，而是抛出带说明的
     * {@link ClassNotFoundException}。
     */
    private static final List<String> NEVER_SHADOWED_PREFIXES = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "net.minecraft.",
            "net.minecraftforge.",
            "net.neoforged.",
            "net.fabricmc.",
            "com.mojang.",
            "org.objectweb.asm.",
            "org.spongepowered.asm.",
            "org.slf4j.",
            "org.apache.logging.",
            "io.netty.",
            "it.unimi.dsi.",
            "com.google.",
            "org.jetbrains.");

    private final List<Path> roots = new ArrayList<>();
    private final String description;

    /**
     * @param parent     父加载器（必须是能看见 Minecraft 与 {@code net.fabricmc.*} shim 的加载器）
     * @param roots      模组根路径（jar 或已解包目录），按发现顺序
     * @param description 用于日志的自我描述
     */
    public FabricModClassLoader(ClassLoader parent, Collection<Path> roots, String description) {
        super(new URL[0], Objects.requireNonNull(parent, "parent"));
        this.description = description == null ? "forbric-fabric" : description;
        addRoots(roots);
    }

    /**
     * 追加模组根。
     *
     * <p>必须在加载任何模组类之前调用：{@link URLClassLoader} 的 URL 集合可以追加，
     * 但已经定义过的类不会重新解析。
     */
    public void addRoots(Collection<Path> paths) {
        if (paths == null) {
            return;
        }
        for (Path path : paths) {
            Path normalized = path.toAbsolutePath().normalize();
            if (roots.contains(normalized)) {
                continue;
            }
            if (!Files.exists(normalized)) {
                throw new IllegalArgumentException("模组根不存在: " + normalized
                        + "（发现阶段应当已经把这类情况记为 skipped，不该走到这里）");
            }
            try {
                addURL(normalized.toUri().toURL());
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("无法把模组根转成 URL: " + normalized, e);
            }
            roots.add(normalized);
        }
    }

    /** 当前加载器覆盖的全部根（不可变视图，按加入顺序）。 */
    public List<Path> rootPaths() {
        return List.copyOf(roots);
    }

    /** 用于日志的描述。 */
    public String description() {
        return description;
    }

    /**
     * 严格 parent-first 的类解析。
     *
     * @throws ClassNotFoundException 父加载器找不到、且该名字属于"必须由平台提供"的前缀时，
     *                                消息会明确说明拒绝从模组根回落的原因
     */
    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                try {
                    loaded = getParent().loadClass(name);
                } catch (ClassNotFoundException parentMiss) {
                    if (isNeverShadowed(name)) {
                        // 注意必须用 (String, Throwable) 构造器：ClassNotFoundException(String)
                        // 会把 cause 钉死成 null 并禁止 initCause（实测会抛
                        // IllegalStateException: Can't overwrite cause）。
                        throw new ClassNotFoundException(
                                "拒绝从 Fabric 模组根加载平台类 " + name
                                        + "：父加载器 " + getParent().getName() + " 没有它。"
                                        + "该前缀必须由宿主/平台提供（见 FabricModClassLoader 的 Javadoc）；"
                                        + "从模组 jar 回落只会造成同一类型被两个加载器定义",
                                parentMiss);
                    }
                    loaded = findClass(name);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    /**
     * Defines a class from this loader's own roots <b>without</b> delegating to the parent first.
     *
     * <p>This is the half of {@link #loadClass(String, boolean)} that a host loader may use as a
     * fallback: a parent (the FML module class loader) that cannot resolve a class asks this method,
     * and the answer comes from the Fabric roots only. It must not call
     * {@link ClassLoader#loadClass(String)} — the parent of this loader is that same module loader, so
     * delegating back would recurse instead of resolving.
     *
     * <p>Parallel-capable: the per-name lock is held across the loaded-check and the define, so a
     * concurrent {@link #loadClass(String, boolean)} for the same name cannot define it twice.
     *
     * @throws ClassNotFoundException when no root contains the class, or when the name belongs to a
     *                                prefix that must be provided by the platform
     */
    public Class<?> findClassInRoots(String binaryName) throws ClassNotFoundException {
        if (binaryName == null) {
            throw new ClassNotFoundException("null");
        }
        synchronized (getClassLoadingLock(binaryName)) {
            Class<?> loaded = findLoadedClass(binaryName);
            if (loaded != null) {
                return loaded;
            }
            if (isNeverShadowed(binaryName)) {
                throw new ClassNotFoundException(
                        "拒绝从 Fabric 模组根加载平台类 " + binaryName
                                + "：该前缀必须由宿主/平台提供，晚加根不能改变这一点");
            }
            return findClass(binaryName);
        }
    }

    /** Post-add visibility probe for a resource; searches this loader's own roots only. */
    public URL findResourceInRoots(String name) {
        return findResource(name);
    }

    /** Post-add visibility probe for resources; searches this loader's own roots only. */
    public java.util.Enumeration<URL> findResourcesInRoots(String name) throws IOException {
        return findResources(name);
    }

    /** 该二进制名是否属于"必须由平台提供、禁止模组遮蔽"的前缀。 */
    public static boolean isNeverShadowed(String binaryName) {
        if (binaryName == null) {
            return false;
        }
        for (String prefix : NEVER_SHADOWED_PREFIXES) {
            if (binaryName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 便于日志与自检的可读摘要：加载器身份 + 根数量 + 前若干个根。
     */
    @Override
    public String toString() {
        LinkedHashSet<String> sample = new LinkedHashSet<>();
        for (int i = 0; i < roots.size() && i < 6; i++) {
            sample.add(roots.get(i).getFileName() == null
                    ? roots.get(i).toString() : roots.get(i).getFileName().toString());
        }
        return "FabricModClassLoader{" + description + ", roots=" + roots.size()
                + " " + sample + (roots.size() > 6 ? ", ..." : "") + "}";
    }

    /** 关闭底层 jar 句柄。只在整个运行期结束时调用。 */
    @Override
    public void close() throws IOException {
        super.close();
    }
}
