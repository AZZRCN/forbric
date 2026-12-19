package dev.forbric.indexer;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;

/**
 * 遍历源码根、用 JDK 编译器 API 解析 {@code *.java}、抽取类型符号。
 *
 * <p>设计约束：
 *
 * <ul>
 *   <li><b>零外部依赖</b>：只用 {@code javax.tools} 与受支持的 {@code com.sun.source}；
 *       不引用 {@code com.sun.tools.javac.*}（它不在 {@code ct.sym} 中，
 *       {@code --release 21} 下无法编译）。取得 {@link JavacTask} 的唯一途径是对
 *       {@code JavaCompiler#getTask} 的结果强转。</li>
 *   <li><b>只解析不归属</b>：不提供 classpath，未解析的类型不影响语法树形状；
 *       代价是拿不到父类型，这一点在 {@link SymbolClassifier} 里已显式记录。</li>
 *   <li><b>单文件失败不致命</b>：批量解析后按诊断把失败文件逐出并记为 problem；
 *       若整批调用本身抛异常，则退化为逐文件重试，让失败范围收敛到一个文件。</li>
 * </ul>
 */
public final class SourceScanner {

    private final IndexerOptions options;
    private final ExclusionRules exclusions;

    public SourceScanner(IndexerOptions options) {
        this(options, new ExclusionRules(options.includeInternal()));
    }

    /** 允许注入排除规则，便于测试固定行为。 */
    public SourceScanner(IndexerOptions options, ExclusionRules exclusions) {
        this.options = options;
        this.exclusions = exclusions;
    }

    /**
     * 执行一次完整扫描。
     *
     * @throws IOException 源码树不可读，或当前 JVM 不是 JDK
     */
    public ScanResult scan() throws IOException {
        Path root = options.root().toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("source root is not a directory: " + root);
        }
        // 证据路径相对于 workspace，而不是相对于源码根：基线文档 §3.2 的锚点形如
        // forge/src/main/java/...，工作区级校验器也按工作区解析。默认值等于 root，
        // 保证单棵树扫描时行为不变。
        Path workspace = options.workspace().toAbsolutePath().normalize();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IOException("no system Java compiler available; run on a JDK, not a JRE");
        }

        ScanSummary summary = new ScanSummary();
        List<SourceFile> candidates = collectSourceFiles(root, workspace, summary);
        List<ScannedType> types = new ArrayList<>();
        Set<String> seenFqns = new HashSet<>();

        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
                null, null, StandardCharsets.UTF_8)) {
            for (SourceFile file : candidates) {
                parseSingle(compiler, fileManager, file, summary, types, seenFqns);
            }
        }

        // 元数据探测必须遍历整棵树：fabric.mod.json / META-INF/mods.toml 不是 .java 文件，
        // 永远不会出现在候选源文件列表里。limit 只裁剪输出记录，不影响本探测。
        MetadataProbe.Result metadata = MetadataProbe.probeTree(root, workspace);
        List<ScannedType> sorted = new ArrayList<>(types);
        sorted.sort(Comparator.comparing(ScannedType::fqn));
        if (options.limit() > 0 && sorted.size() > options.limit()) {
            sorted = new ArrayList<>(sorted.subList(0, options.limit()));
        }
        // 必须在裁剪前校验：limit 只影响输出条数，不影响文件清点。
        summary.assertFileAccounting();
        return new ScanResult(root.toString(), workspace.toString(), options.framework(),
                options.artifact(), options.version(), metadata.format(), metadata.facts(),
                sorted, summary);
    }

    /**
     * 解析单个文件。
     *
     * <p><b>每个文件一个独立的 {@link JavacTask}。</b>这不是性能取舍，而是正确性要求：
     * 批量解析时，javac 对某一个文件的语法错误会做恢复，恢复过程中产出的其它编译单元
     * 可能丢失或错置包信息——实测中一个坏文件会让同批文件的
     * {@code CompilationUnitTree.getPackageName()} 返回 {@code null}，
     * 于是生成完全不带包的符号名。逐文件解析后，文件之间没有任何共享的恢复状态，
     * 失败范围也天然收敛到单个文件。任何异常都降级为一条 problem，绝不向外抛。
     */
    private void parseSingle(JavaCompiler compiler, StandardJavaFileManager fileManager,
            SourceFile file, ScanSummary summary, List<ScannedType> types, Set<String> seenFqns) {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try {
            // The charset is fixed when the file manager is created, not per file object.
            JavaFileObject fileObject = fileManager.getJavaFileObjects(file.path().toFile())
                    .iterator().next();
            JavacTask task = (JavacTask) compiler.getTask(null, fileManager, diagnostics,
                    javacOptions(), null, List.of(fileObject));
            CompilationUnitTree unit = null;
            for (CompilationUnitTree candidate : task.parse()) {
                unit = candidate;
            }
            String errors = firstError(diagnostics);
            if (unit == null) {
                summary.addProblem(file.relativePath(),
                        errors == null ? "javac produced no compilation unit" : errors);
                return;
            }
            if (errors != null) {
                summary.addProblem(file.relativePath(), errors);
                return;
            }
            summary.addParsed();
            extract(new TypeAnalyzer(task, new JavadocReader(task)), unit, file, summary,
                    types, seenFqns);
        } catch (RuntimeException | Error | IOException failure) {
            summary.addProblem(file.relativePath(), describe(failure));
        }
    }

    private void extract(TypeAnalyzer analyzer, CompilationUnitTree unit, SourceFile file,
            ScanSummary summary, List<ScannedType> types, Set<String> seenFqns) {
        try {
            for (ScannedType type : analyzer.analyze(unit, file.relativePath())) {
                String reason = exclusions.reasonToSkipType(type.fqn(), type.simpleName(), false);
                if (reason != null) {
                    summary.addSkippedType(reason);
                    continue;
                }
                if (!seenFqns.add(type.fqn())) {
                    summary.addSkippedType("duplicate-symbol");
                    continue;
                }
                types.add(type);
            }
        } catch (RuntimeException | Error failure) {
            summary.addProblem(file.relativePath(), "extraction failed: " + describe(failure));
        }
    }

    private static String firstError(DiagnosticCollector<JavaFileObject> diagnostics) {
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                return "line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(null);
            }
        }
        return null;
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getName() + (message == null ? "" : ": " + message);
    }

    private static List<String> javacOptions() {
        // -proc:none 禁用注解处理（否则无 classpath 时会去加载处理器）；
        // -encoding UTF-8 因为上游源码含非 ASCII 注释，平台默认编码会毁掉它们。
        return List.of("-proc:none", "-encoding", "UTF-8");
    }

    private List<SourceFile> collectSourceFiles(Path root, Path workspace, ScanSummary summary)
            throws IOException {
        List<SourceFile> candidates = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (!file.getFileName().toString().endsWith(".java")) {
                    return FileVisitResult.CONTINUE;
                }
                summary.addScanned();
                // 排除规则只看文件名与路径片段，用根内相对路径即可。
                Path withinRoot = root.relativize(file);
                String reason = exclusions.reasonToSkipFile(withinRoot);
                if (reason != null) {
                    summary.addSkippedFile(reason);
                    return FileVisitResult.CONTINUE;
                }
                Path absolute = file.toAbsolutePath().normalize();
                candidates.add(new SourceFile(absolute, relativeTo(workspace, absolute)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) {
                summary.addProblem(file.toString(), "unreadable: " + failure.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });
        candidates.sort(Comparator.comparing(SourceFile::relativePath));
        return candidates;
    }

    /**
     * 计算工作区相对路径。
     *
     * <p>当工作区不是源码根的祖先时（例如配置错误），退化为源码根相对路径而不是
     * 抛出 {@code IllegalArgumentException}：宁可给出一个略短的路径，也不要让整次
     * 扫描失败。
     */
    private static String relativeTo(Path workspace, Path source) {
        try {
            return toRelativeText(workspace.relativize(source));
        } catch (IllegalArgumentException failure) {
            return source.getFileName().toString();
        }
    }

    private static String toRelativeText(Path relative) {
        return relative.toString().replace(File.separatorChar, '/').replace('\\', '/');
    }

    /**
     * 一个待解析的源文件。
     *
     * @param path         绝对路径
     * @param relativePath 相对工作区的路径（{@code /} 分隔）
     */
    private record SourceFile(Path path, String relativePath) {
    }
}
