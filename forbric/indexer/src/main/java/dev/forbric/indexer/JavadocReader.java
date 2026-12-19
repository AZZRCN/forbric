package dev.forbric.indexer;

import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;

/**
 * 用 {@link DocTrees} 判定声明是否有 Javadoc。
 *
 * <p>{@code DocTrees} 属于受支持的 {@code com.sun.source} API，不需要归属解析即可
 * 工作：它读的是 {@code /** ... *}{@code /} 注释子树，不依赖符号表。
 * 因此“有没有文档”是静态扫描能够自证的事实之一。
 *
 * <p>当运行时取不到 {@code DocTrees} 时，本类退回“报告没有文档”。这是刻意的：
 * 把“查不到”说成“有文档”会让证据字段失真，而把“查不到”说成“没有文档”只是漏报，
 * 且 {@link TypeAnalyzer.JavadocInfo} 的语义本来就是保守判断。
 */
public final class JavadocReader implements TypeAnalyzer.JavadocInfo {

    private final DocTrees docTrees;

    public JavadocReader(JavacTask task) {
        DocTrees resolved;
        try {
            resolved = DocTrees.instance(task);
        } catch (RuntimeException | Error failure) {
            resolved = null;
        }
        this.docTrees = resolved;
    }

    @Override
    public boolean has(TreePath declaration) {
        if (docTrees == null || declaration == null) {
            return false;
        }
        try {
            return docTrees.getDocCommentTree(declaration) != null;
        } catch (RuntimeException | Error failure) {
            return false;
        }
    }
}
