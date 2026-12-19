package dev.forbric.indexer;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 排除规则：决定哪些文件在解析阶段就被跳过，并给出机器可读的原因。
 *
 * <p>基线文档第 5 节要求“剔除 tests、mixin accessor、implementation/internal，
 * 并保留剔除理由”。理由必须能回答“为什么这棵树少了一个符号”，因此这里返回的是
 * 稳定的短标识而不是给人看的句子：
 *
 * <pre>
 * package-info              package-info.java 只是包级注解载体，不是扩展面
 * test-source-set           路径片段或包片段命中 test/testmod/gametest 等
 * internal-package          包路径命中 impl/internal
 * mixin-package             包路径命中 mixin/accessor/mixinextras
 * implementation-class      类名以 Impl/Implementation 结尾
 * mixin-class               类名以 Mixin 结尾
 * accessor-class            类名以 Accessor/Invoker 结尾
 * anonymous-class           匿名类没有稳定可引用的二进制名
 * local-class               方法体内的局部类不是公开 API
 * </pre>
 *
 * <p>其中 internal/mixin/implementation/accessor 四类可以在
 * {@code --include-internal} 下关闭；{@code package-info}、测试源集、匿名类与
 * 局部类永远排除，因为把它们登记成 API 没有意义。
 */
public final class ExclusionRules {

    /** 无论是否 {@code --include-internal} 都必须排除的目录名。 */
    private static final List<String> TEST_DIR_NAMES = List.of(
            "test", "tests", "testmod", "testmodclient", "gametest", "gametests",
            "test-fixtures", "testfixtures", "junit", "integrationtest", "integrationtests");

    /**
     * 构建产物目录；扫描仓库根时必须跳过，否则会重复索引同一批类型的生成副本。
     *
     * <p>刻意保持保守：只列构建系统一定使用的名字，不列 {@code generated} 之类的
     * 通用词——它们也可能是一个正常 API 包名，误排除会让索引凭空缺符号。
     */
    private static final List<String> BUILD_DIR_NAMES = List.of(
            "build", "out", "bin", ".gradle");

    /** 只在默认模式下排除的目录名；{@code --include-internal} 会放行。 */
    private static final List<String> INTERNAL_DIR_NAMES = List.of(
            "impl", "internal", "mixin", "mixins", "accessor", "accessors", "mixinextras");

    private final boolean includeInternal;

    public ExclusionRules(boolean includeInternal) {
        this.includeInternal = includeInternal;
    }

    /** 默认模式：排除 internal/mixin。 */
    public static ExclusionRules defaults() {
        return new ExclusionRules(false);
    }

    /**
     * 判定一个源文件是否应被跳过。
     *
     * @param relativePath 相对于扫描根的路径
     * @return 跳过原因；{@code null} 表示应当解析该文件
     */
    public String reasonToSkipFile(Path relativePath) {
        String fileName = relativePath.getFileName().toString();
        if ("package-info.java".equals(fileName) || "module-info.java".equals(fileName)) {
            return "package-info";
        }
        for (Path segment : relativePath) {
            String name = segment.toString().toLowerCase(Locale.ROOT);
            if (TEST_DIR_NAMES.contains(name)) {
                return "test-source-set";
            }
            if (BUILD_DIR_NAMES.contains(name)) {
                return "build-output";
            }
            if (!includeInternal && INTERNAL_DIR_NAMES.contains(name)) {
                return "internal-package";
            }
        }
        return null;
    }

    /**
     * 判定一个已解析出的类型是否应被跳过。
     *
     * <p>{@code --include-internal} 关闭的是全部“实现细节”过滤：impl/internal 包、
     * {@code *Impl} 命名，以及 mixin/accessor 包与 {@code *Mixin}/{@code *Accessor}/
     * {@code *Invoker} 命名。始终保留的只有三类——匿名类、局部类，以及测试源集，
     * 因为它们被登记成 API 没有意义，而不是“暂时不想看”。
     *
     * @param fqn        类型的完全限定名
     * @param simpleName 简单名；匿名类为空串
     * @param local      是否是方法体内的局部类
     */
    public String reasonToSkipType(String fqn, String simpleName, boolean local) {
        if (simpleName == null || simpleName.isEmpty()) {
            return "anonymous-class";
        }
        if (local) {
            return "local-class";
        }
        // 默认包类型没有可引用的完全限定名：加载器的服务发现、entrypoint 与依赖解析
        // 都无法指向它。上游真实例子是 fabric-api 的构建脚本 gradle/Focus.java。
        // 让它进入记录会产出 symbol 不含点的“伪 FQN”，下游按工作区解析证据时会失败。
        if (fqn == null || !fqn.contains(".")) {
            return "default-package";
        }
        if (includeInternal) {
            return null;
        }
        String lowerName = simpleName.toLowerCase(Locale.ROOT);
        if (lowerName.endsWith("mixin") || lowerName.endsWith("mixins")) {
            return "mixin-class";
        }
        if (lowerName.endsWith("accessor") || lowerName.endsWith("invoker")) {
            return "accessor-class";
        }
        if (lowerName.endsWith("impl") || lowerName.endsWith("implementation")) {
            return "implementation-class";
        }
        for (String segment : fqn.split("\\.")) {
            if (INTERNAL_DIR_NAMES.contains(segment.toLowerCase(Locale.ROOT))) {
                return "internal-package";
            }
        }
        return null;
    }

    /**
     * 所有可能出现在 {@link ScanSummary#skippedFilesByReason()} 或
     * {@link ScanSummary#skippedTypesByReason()} 中的原因，用于在 JSON 里输出零值，
     * 让消费方无需区分“键不存在”与“计数为零”。
     */
    public static List<String> allReasons() {
        return Stream.of("package-info", "test-source-set", "build-output", "internal-package",
                "mixin-class", "accessor-class", "implementation-class", "anonymous-class",
                "local-class", "default-package", "duplicate-symbol")
                .sorted(Comparator.naturalOrder())
                .toList();
    }
}
