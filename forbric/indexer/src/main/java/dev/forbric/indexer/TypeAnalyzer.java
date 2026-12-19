package dev.forbric.indexer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.lang.model.element.Modifier;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import dev.forbric.core.SymbolKind;

/**
 * 从一个编译单元中抽取所有具名类型声明，并就地分类。
 *
 * <p>为什么不用 {@code TreeScanner}：在 {@code --release 21} 下，
 * {@code CompilationUnitTree.accept(scanner, null)} 的泛型返回值被证实不可靠
 * （访问方法返回 1，调用方收到的却是 0）。这里改用 {@link TreePathScanner}，
 * 结果累加到实例字段，完全不依赖 accept 的返回值；同时 {@link TreePath} 链
 * 天然给出了外层类型，不必自己维护符号栈。
 *
 * <p>{@link TreePathScanner} 也会进入方法体，因此局部类和匿名类同样会被看到；
 * 它们随后由 {@link ExclusionRules} 按原因剔除，而不是被静默丢弃。
 */
public final class TypeAnalyzer {

    /** 语法层面的 kind 名。 */
    public static final String KIND_INTERFACE = "INTERFACE";
    /** 语法层面的 kind 名。 */
    public static final String KIND_ANNOTATION = "ANNOTATION";
    /** 语法层面的 kind 名。 */
    public static final String KIND_CLASS = "CLASS";
    /** 语法层面的 kind 名。 */
    public static final String KIND_ENUM = "ENUM";
    /** 语法层面的 kind 名。 */
    public static final String KIND_RECORD = "RECORD";

    private static final Set<String> CLASS_LIKE_KINDS = Set.of(KIND_CLASS, KIND_ENUM, KIND_RECORD);

    /** 修饰符写出顺序，保证同一源码在不同运行中产生逐字节一致的输出。 */
    private static final List<Modifier> MODIFIER_ORDER = List.of(
            Modifier.PUBLIC, Modifier.PROTECTED, Modifier.PRIVATE, Modifier.ABSTRACT,
            Modifier.STATIC, Modifier.FINAL, Modifier.SEALED, Modifier.NON_SEALED,
            Modifier.DEFAULT, Modifier.SYNCHRONIZED, Modifier.NATIVE, Modifier.TRANSIENT,
            Modifier.VOLATILE, Modifier.STRICTFP);

    private final JavacTask task;
    private final Trees trees;
    private final JavadocInfo docInfo;
    private final SymbolClassifier classifier;

    /**
     * @param task     当前解析任务，{@code Trees.instance} 需要它
     * @param docInfo  提供 Javadoc 判定
     */
    public TypeAnalyzer(JavacTask task, JavadocInfo docInfo) {
        this(task, docInfo, new SymbolClassifier());
    }

    /** 允许注入自定义分类器，便于测试。 */
    public TypeAnalyzer(JavacTask task, JavadocInfo docInfo, SymbolClassifier classifier) {
        this.task = task;
        this.trees = Trees.instance(task);
        this.docInfo = docInfo;
        this.classifier = classifier;
    }

    /**
     * 分析一个编译单元。
     *
     * @param unit       已解析的编译单元
     * @param sourcePath 归一化后的源码路径（{@code /} 分隔）
     */
    public List<ScannedType> analyze(CompilationUnitTree unit, String sourcePath) {
        String packageName = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
        Walker walker = new Walker(unit, sourcePath, packageName);
        walker.scan(unit, null);
        return walker.types();
    }

    /** 判断声明是否带 Javadoc 的旁路接口。 */
    public interface JavadocInfo {

        /** 该声明路径是否有 Javadoc 注释。 */
        boolean has(TreePath declaration);

        /** 保守实现：一律报告“没有 Javadoc”。 */
        JavadocInfo NONE = declaration -> false;
    }

    /** 单文件抽取器；每次分析新建一个，避免跨文件状态泄漏。 */
    private final class Walker extends TreePathScanner<Void, Void> {

        private final CompilationUnitTree unit;
        private final String sourcePath;
        private final String packageName;
        private final List<ScannedType> found = new ArrayList<>();
        private final Set<String> seenFqns = new LinkedHashSet<>();

        private Walker(CompilationUnitTree unit, String sourcePath, String packageName) {
            this.unit = unit;
            this.sourcePath = sourcePath;
            this.packageName = packageName;
        }

        private List<ScannedType> types() {
            return Collections.unmodifiableList(found);
        }

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            String simpleName = node.getSimpleName() == null ? "" : node.getSimpleName().toString();
            TreePath current = getCurrentPath();
            boolean local = isLocal(current);
            String enclosing = enclosingTypeName(current);
            if (simpleName.isEmpty() || local) {
                // 匿名类与局部类不产生记录，但其内部仍可能有具名嵌套类型。
                return super.visitClass(node, unused);
            }
            // enclosingTypeName() already carries the package prefix, so a nested type is
            // simply "enclosing.simple". A top-level type has no enclosing name and must
            // therefore take the package prefix itself.
            String fqn = enclosing.isEmpty()
                    ? (packageName.isEmpty() ? simpleName : packageName + "." + simpleName)
                    : enclosing + "." + simpleName;
            if (seenFqns.add(fqn)) {
                found.add(build(node, current, simpleName, enclosing, fqn));
            }
            return super.visitClass(node, unused);
        }

        private ScannedType build(ClassTree node, TreePath path, String simpleName, String enclosing,
                String fqn) {
            String kind = syntaxKind(node);
            boolean isInterface = KIND_INTERFACE.equals(kind);
            boolean isAnnotation = KIND_ANNOTATION.equals(kind);
            boolean isClassLike = CLASS_LIKE_KINDS.contains(kind);
            SymbolClassifier.Classification classification = classifier.classify(
                    node, packageName, simpleName, enclosing, isInterface, isAnnotation, isClassLike);

            int startLine = lineOf(startOf(node));
            int endLine = Math.max(startLine, lineOf(endOf(node)));
            return new ScannedType(fqn, packageName, simpleName, enclosing, kind,
                    modifierText(node), docInfo.has(path), sourcePath, startLine, endLine,
                    classification.kind(), classification.evidence());
        }

        /** 语法层面的种类；与分类结果无关，避免把“事件类”当成语言种类。 */
        private String syntaxKind(ClassTree node) {
            String treeKind = node.getKind() == null ? "" : node.getKind().name();
            switch (treeKind) {
                case "ANNOTATION_TYPE":
                    return KIND_ANNOTATION;
                case "INTERFACE":
                    return KIND_INTERFACE;
                case "ENUM":
                    return KIND_ENUM;
                case "RECORD":
                    return KIND_RECORD;
                default:
                    return KIND_CLASS;
            }
        }

        private String modifierText(ClassTree node) {
            Set<Modifier> flags = node.getModifiers() == null
                    ? Collections.emptySet() : node.getModifiers().getFlags();
            Set<Modifier> ordered = new TreeSet<>((left, right) -> {
                int leftIndex = MODIFIER_ORDER.indexOf(left);
                int rightIndex = MODIFIER_ORDER.indexOf(right);
                return leftIndex != rightIndex
                        ? Integer.compare(leftIndex, rightIndex)
                        : left.name().compareTo(right.name());
            });
            ordered.addAll(flags);
            StringBuilder text = new StringBuilder();
            for (Modifier modifier : ordered) {
                if (text.length() > 0) {
                    text.append(' ');
                }
                text.append(modifier.toString());
            }
            return text.toString();
        }

        private boolean isLocal(TreePath path) {
            TreePath parent = path == null ? null : path.getParentPath();
            return parent != null && parent.getLeaf() instanceof com.sun.source.tree.BlockTree;
        }

        /** 直接外层类型的 FQN；顶层类型返回空串。 */
        private String enclosingTypeName(TreePath path) {
            TreePath cursor = path == null ? null : path.getParentPath();
            while (cursor != null) {
                if (cursor.getLeaf() instanceof ClassTree enclosing) {
                    String name = enclosing.getSimpleName() == null
                            ? "" : enclosing.getSimpleName().toString();
                    if (!name.isEmpty()) {
                        return fqNameOf(name, cursor);
                    }
                }
                cursor = cursor.getParentPath();
            }
            return "";
        }

        /** 由某个具名 ClassTree 路径构造其完全限定名。 */
        private String fqNameOf(String simpleName, TreePath classPath) {
            List<String> chain = new ArrayList<>();
            chain.add(simpleName);
            TreePath cursor = classPath.getParentPath();
            while (cursor != null) {
                if (cursor.getLeaf() instanceof ClassTree outer) {
                    String outerName = outer.getSimpleName() == null
                            ? "" : outer.getSimpleName().toString();
                    if (!outerName.isEmpty()) {
                        chain.add(0, outerName);
                    }
                }
                cursor = cursor.getParentPath();
            }
            StringBuilder fqn = new StringBuilder();
            if (!packageName.isEmpty()) {
                fqn.append(packageName).append('.');
            }
            for (int index = 0; index < chain.size(); index++) {
                if (index > 0) {
                    fqn.append('.');
                }
                fqn.append(chain.get(index));
            }
            return fqn.toString();
        }

        private long startOf(Tree node) {
            SourcePositions positions = trees.getSourcePositions();
            return positions == null ? -1L : positions.getStartPosition(unit, node);
        }

        private long endOf(Tree node) {
            SourcePositions positions = trees.getSourcePositions();
            return positions == null ? -1L : positions.getEndPosition(unit, node);
        }

        private int lineOf(long position) {
            if (position < 0) {
                return 0;
            }
            return (int) unit.getLineMap().getLineNumber(position);
        }
    }
}
