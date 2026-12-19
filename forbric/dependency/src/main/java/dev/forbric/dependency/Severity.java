package dev.forbric.dependency;

/**
 * 依赖求解问题的严重级别（P04）。
 *
 * <p>刻意与 {@code dev.forbric.records.Severity} 保持同形（ERROR / WARN / INFO），
 * 因为两者描述的是同一件事：一条**可定位的数据问题**，而不是一个异常。
 * 只有 {@link #ERROR} 阻塞加载（{@link #blocksGate()}）。
 *
 * <p>原始平台依据：
 * <ul>
 *   <li>FML 11.0.16 {@code ModSorter.verifyDependencyVersions} 把
 *       "missing/unsupported 依赖"与 "incompatibility" 都升级为**加载中止**，
 *       把 discouraged 记为 warning——所以这里 ERROR 对应前者、WARN 对应后者。</li>
 *   <li>Fabric Loader 的 {@code ModDependency.Kind} 只有 DEPENDS 是硬约束，
 *       SUGGESTS/RECOMMENDS 不阻塞——见 {@link DependencyKindPolicy}。</li>
 * </ul>
 */
public enum Severity {

    /** 无法安全加载：必需依赖缺失或版本不符、存在不兼容模组、id 重复、依赖环、范围无法求值。 */
    ERROR,

    /** 可加载但需要人确认：被 discouraged 的模组存在、可选依赖版本不符（Fabric 语义）、排序提示未知。 */
    WARN,

    /** 统计性信息：端侧筛选排除、可选依赖缺失、依赖声明不适用于当前端。 */
    INFO;

    /** 该级别是否阻塞加载。 */
    public boolean blocksGate() {
        return this == ERROR;
    }
}
