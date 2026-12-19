package dev.forbric.indexer;

import dev.forbric.core.SymbolKind;

/**
 * 从源码中抽取出的一个类型声明，已带上分类结论。
 *
 * <p>这是索引阶段对“符号”的最小事实集合：只包含能从 {@code com.sun.source} 语法树
 * 直接读出、或由命名/包名规则推断出的信息。生命周期节点、线程语义、取消语义等
 * 需要运行时或人工判断的字段<i>一律不在这里出现</i>，以免下游把猜测当事实。
 *
 * @param fqn             完全限定名
 * @param packageName     包名；默认包为空串
 * @param simpleName      简单名
 * @param enclosingType   直接外层类型的完全限定名；顶层类型为空串
 * @param kind            语法层面的种类：interface / annotation / class / enum / record
 * @param modifiers       显式修饰符，按固定顺序以空格连接，例如 {@code "public abstract"}
 * @param javadoc        是否带有 Javadoc 注释
 * @param sourcePath      相对于工作区的源码路径，使用 {@code /} 分隔
 * @param declarationLine 声明起始行（1 基）
 * @param endLine         声明结束行（1 基）
 * @param symbolKind      分类结果
 * @param classificationEvidence 分类依据，用于事后审计
 */
public record ScannedType(String fqn, String packageName, String simpleName, String enclosingType,
        String kind, String modifiers, boolean javadoc, String sourcePath, int declarationLine,
        int endLine, SymbolKind symbolKind, String classificationEvidence) {

    public ScannedType {
        fqn = fqn == null ? "" : fqn;
        packageName = packageName == null ? "" : packageName;
        simpleName = simpleName == null ? "" : simpleName;
        enclosingType = enclosingType == null ? "" : enclosingType;
        kind = kind == null ? "" : kind;
        modifiers = modifiers == null ? "" : modifiers;
        sourcePath = sourcePath == null ? "" : sourcePath;
        classificationEvidence = classificationEvidence == null ? "" : classificationEvidence;
    }

    /** 是否是顶层类型。 */
    public boolean isTopLevel() {
        return enclosingType.isEmpty();
    }

    /** 行号区间文本，例如 {@code "37-248"}；单行时为 {@code "37"}。 */
    public String lineRange() {
        return endLine > declarationLine ? declarationLine + "-" + endLine : Integer.toString(declarationLine);
    }
}
