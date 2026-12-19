package dev.forbric.indexer;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;

import dev.forbric.core.SymbolKind;

/**
 * 把一个类型声明分类为 {@link SymbolKind}。
 *
 * <p>必须强调本类的能力边界：索引器只调用 {@code JavacTask.parse()}，没有
 * classpath 也没有做 attribution，因此<b>无法解析父类型、也无法知道实参类型</b>。
 * 于是“一个接口是否是事件回调”只能靠三类可用证据判断：
 *
 * <ol>
 *   <li><b>语法</b>：{@code interface} / {@code @interface} 关键字、函数式接口形状
 *       （恰好一个抽象方法）、方法签名（参数名是否含 {@code Event}、是否返回 boolean）；</li>
 *   <li><b>命名</b>：{@code *Event}、{@code *Callback}、{@code *Listener}、
 *       {@code *Entrypoint}、{@code *Initializer}、{@code I*}、{@code *Provider} 等；</li>
 *   <li><b>包名</b>：{@code *.spi}、{@code *.mixin}、{@code *.metadata} 等。</li>
 * </ol>
 *
 * <p>每条结论都附带一段 {@code evidence} 字符串，说明是哪条规则命中，
 * 这样人工复核时可以只审“被判为 CALLBACK 的类”而不是全量。
 */
public final class SymbolClassifier {

    /** 分类结果。 */
    public record Classification(SymbolKind kind, String evidence) {

        public Classification {
            evidence = evidence == null ? "" : evidence;
        }
    }

    /** 名字以这些后缀结尾的类/record 视为事件对象。 */
    private static final List<String> EVENT_SUFFIXES = List.of("Event");

    /** 名字以这些后缀结尾的接口视为入口点契约。 */
    private static final List<String> ENTRYPOINT_SUFFIXES = List.of(
            "Entrypoint", "EntryPoint", "Initializer", "PreLaunch");

    /** 名字以这些后缀结尾的接口视为回调函数式接口。 */
    private static final List<String> CALLBACK_SUFFIXES = List.of(
            "Callback", "Callbacks", "Listener", "Listeners", "Handler", "Handlers",
            "Factory", "Function", "Predicate", "Consumer", "Supplier", "Action", "Invoker");

    /** 名字中出现这些词（不区分大小写）的接口视为服务提供者接口。 */
    private static final List<String> SPI_NAME_MARKERS = List.of(
            "locator", "transformationservice", "naming", "languageadapter", "classpath",
            "serviceloader", "modulereader", "metadata-reader", "gamediscovery");

    /** 包名中出现这些片段视为 SPI 包。 */
    private static final List<String> SPI_PACKAGE_MARKERS = List.of(
            ".spi", ".services", ".launch", ".loading", ".transformer", ".launchplugin");

    /**
     * 名字精确匹配这些值的类型视为元数据模型。
     *
     * <p>刻意只收录基线文档 §2 点名的元数据模型（{@code ModMetadata}、{@code ModDependency}、
     * {@code ModOrigin}、{@code ModFileInfo}、{@code ModInfo}）加上 Fabric 的元数据值类型。
     * 不收 {@code ModContainer}/{@code ModList}：它们是作者可依赖的普通 API 接口，
     * 把它们并进 METADATA 会把“元数据载体”这个类别冲淡成“任何跟 mod 有关的类型”。
     */
    private static final Set<String> METADATA_EXACT = Set.of(
            "modmetadata", "moddependency", "modorigin", "modfileinfo", "modinfo",
            "moddependencykind", "person", "contactinformation", "customvalue",
            "versionpredicate", "versioninterval", "versioncomparisonoperator",
            "modenvironment", "modresolutionexception");

    /** 名字以这些后缀结尾的接口视为 SPI（加载器扩展面）。 */
    private static final List<String> SPI_SUFFIXES = List.of("Provider", "Locator", "Service", "Adapter");

    /** 方法名以这些前缀开头视为回调方法。 */
    private static final List<String> CALLBACK_METHOD_PREFIXES = List.of(
            "on", "before", "after", "allow", "should", "register", "invoke", "accept", "apply");

    /** 无状态分类器。 */
    public SymbolClassifier() {
    }

    /**
     * 对单个类型声明进行分类。
     *
     * @param type          语法层面的类型信息
     * @param packageName   包名
     * @param simpleName    简单名
     * @param enclosingType 直接外层类型的完全限定名；顶层类型为空串
     * @param isInterface   是否是 {@code interface} 声明
     * @param isAnnotation  是否是 {@code @interface} 声明
     * @param isClassLike   是否是 class / enum / record
     */
    public Classification classify(ClassTree type, String packageName, String simpleName,
            String enclosingType, boolean isInterface, boolean isAnnotation, boolean isClassLike) {
        String name = simpleName == null ? "" : simpleName;
        String lowerName = name.toLowerCase(Locale.ROOT);
        String pkg = packageName == null ? "" : packageName;
        String lowerPkg = pkg.toLowerCase(Locale.ROOT);
        boolean metadataName = isMetadataName(name, enclosingType);

        if (isAnnotation) {
            return new Classification(SymbolKind.ANNOTATION, "syntax: @interface declaration");
        }
        if (isClassLike && endsWithAny(name, EVENT_SUFFIXES)) {
            return new Classification(SymbolKind.EVENT,
                    "naming: class-like type name ends with Event");
        }
        if (isInterface && metadataName) {
            return new Classification(SymbolKind.METADATA,
                    "naming: metadata model name " + name + metadataScopeNote(enclosingType));
        }
        if (isInterface && endsWithAny(name, ENTRYPOINT_SUFFIXES)) {
            return new Classification(SymbolKind.ENTRYPOINT,
                    "naming: interface name ends with a known entrypoint suffix (" + name + ")");
        }
        if (isInterface && lowerPkg.contains("metadata")
                && endsWithAny(name, List.of("Metadata", "Dependency"))) {
            return new Classification(SymbolKind.METADATA,
                    "package+naming: metadata package with model-shaped name " + name);
        }
        if (isInterface) {
            String spiEvidence = spiEvidence(pkg, name, lowerName, lowerPkg);
            if (!spiEvidence.isEmpty()) {
                return new Classification(SymbolKind.SPI, spiEvidence);
            }
        }
        if (isInterface && endsWithAny(name, CALLBACK_SUFFIXES)) {
            return new Classification(SymbolKind.CALLBACK,
                    "naming: interface name ends with a callback-ish suffix (" + name + ")");
        }
        if (isInterface && looksLikeEventCallback(type, name)) {
            return new Classification(SymbolKind.CALLBACK,
                    "syntax: single-abstract-method interface whose signature mentions events");
        }
        if (isInterface && isSingleAbstractMethod(type)) {
            return new Classification(SymbolKind.INTERFACE,
                    "syntax: interface with exactly one abstract method, no event naming");
        }
        if (isClassLike && metadataName) {
            return new Classification(SymbolKind.METADATA,
                    "naming: metadata model class name " + name + metadataScopeNote(enclosingType));
        }
        if (isClassLike) {
            return new Classification(SymbolKind.CLASS, "syntax: class-like declaration without API-shape markers");
        }
        return new Classification(SymbolKind.INTERFACE, "syntax: interface declaration without special markers");
    }

    /**
     * 名字是否是元数据模型名。
     *
     * <p>嵌套类型必须额外要求它嵌在另一个元数据类型里。否则
     * {@code ServerStatusPing.ModInfo}（一个网络包的 record）会被当成元数据模型——
     * 这是纯粹的名字碰撞，而“嵌在元数据类型内部的 ModInfo”才真是元数据的一部分。
     */
    private static boolean isMetadataName(String simpleName, String enclosingType) {
        if (!METADATA_EXACT.contains(simpleName.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (enclosingType == null || enclosingType.isEmpty()) {
            return true;
        }
        String enclosingSimple = enclosingType.substring(enclosingType.lastIndexOf('.') + 1);
        return METADATA_EXACT.contains(enclosingSimple.toLowerCase(Locale.ROOT));
    }

    private static String metadataScopeNote(String enclosingType) {
        return enclosingType == null || enclosingType.isEmpty()
                ? ""
                : " (nested in metadata type " + enclosingType + ")";
    }

    /** 名字以给定后缀之一结尾。 */
    private static boolean endsWithAny(String name, List<String> suffixes) {
        for (String suffix : suffixes) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** SPI 判定：包名或命名证据。 */
    private static boolean isSpi(String pkg, String name, String lowerName, String lowerPkg) {
        return !spiEvidence(pkg, name, lowerName, lowerPkg).isEmpty();
    }

    /**
     * 返回 SPI 证据；无证据时返回空串。
     *
     * <p>注意：这里<i>不</i>把“接口名以 I 开头”当作 SPI 证据。Forge/FML 的
     * {@code IModBusEvent}、{@code IConfigSpec} 之类公共接口也满足该形状，
     * 用缩写前缀推断会把公共事件面整批误判成服务提供者接口。
     */
    private static String spiEvidence(String pkg, String name, String lowerName, String lowerPkg) {
        for (String marker : SPI_PACKAGE_MARKERS) {
            if (lowerPkg.contains(marker)) {
                return "package: interface declared under loader service package " + pkg;
            }
        }
        for (String marker : SPI_NAME_MARKERS) {
            if (lowerName.contains(marker)) {
                return "naming: interface name contains loader SPI marker '" + marker + "' (" + name + ")";
            }
        }
        for (String suffix : SPI_SUFFIXES) {
            if (name.endsWith(suffix)) {
                return "naming: interface name ends with service suffix '" + suffix + "' (" + name + ")";
            }
        }
        return "";
    }

    /** 接口是否恰好声明了一个抽象方法（含隐式 public abstract）。 */
    private static boolean isSingleAbstractMethod(ClassTree type) {
        int abstractMethods = 0;
        for (Tree member : type.getMembers()) {
            if (member instanceof MethodTree method && isAbstractApiMethod(method)) {
                abstractMethods++;
                if (abstractMethods > 1) {
                    return false;
                }
            }
        }
        return abstractMethods == 1;
    }

    /** 方法是否构成接口的抽象契约。 */
    private static boolean isAbstractApiMethod(MethodTree method) {
        if (!method.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.DEFAULT)
                && !method.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.STATIC)) {
            return method.getBody() == null;
        }
        return false;
    }

    /**
     * 函数式接口是否“看起来像事件回调”：方法参数名或返回类型含 Event/Listener，
     * 或者方法名属于 on/before/after 一族。
     */
    private static boolean looksLikeEventCallback(ClassTree type, String simpleName) {
        if (!isSingleAbstractMethod(type)) {
            return false;
        }
        for (Tree member : type.getMembers()) {
            if (!(member instanceof MethodTree method) || !isAbstractApiMethod(method)) {
                continue;
            }
            String methodName = method.getName().toString();
            String lowerMethod = methodName.toLowerCase(Locale.ROOT);
            for (String prefix : CALLBACK_METHOD_PREFIXES) {
                if (lowerMethod.startsWith(prefix) && lowerMethod.length() > prefix.length()) {
                    return true;
                }
            }
            if (method.getReturnType() != null
                    && method.getReturnType().toString().toLowerCase(Locale.ROOT).contains("event")) {
                return true;
            }
            for (VariableTree parameter : method.getParameters()) {
                String parameterType = parameter.getType() == null
                        ? "" : parameter.getType().toString().toLowerCase(Locale.ROOT);
                String parameterName = parameter.getName().toString().toLowerCase(Locale.ROOT);
                if (parameterType.contains("event") || parameterName.contains("event")
                        || parameterType.contains("listener")) {
                    return true;
                }
            }
        }
        return false;
    }
}
