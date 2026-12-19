package dev.forbric.descriptor;

/**
 * TOML 子集解析器的失败信号：输入使用了 {@link TomlSubsetParser} 支持范围之外的构造，
 * 或存在真正的语法错误。
 *
 * <p><b>失败策略（本模块最重要的契约）：</b>只要遇到一个不支持/看不懂的构造，
 * 就必须立刻抛出本异常，并给出"文件 + 行号 + 构造名"。绝不允许多解析一部分、
 * 跳过看不懂的片段、或猜一个默认值继续。理由：一个被静默误解析的
 * {@code [[dependencies.x]]} 会直接变成错误的依赖图，比一次响亮失败危险得多。
 *
 * @see TomlSubsetParser 支持子集的完整说明
 */
public final class TomlParseException extends DescriptorParseException {

    private static final long serialVersionUID = 1L;

    private final String construct;

    /**
     * @param sourcePath 文件路径（工作区相对路径，尽可能）
     * @param line       1 起的行号
     * @param construct  稳定的小写构造标识，例如 {@code inline-table}、{@code float-literal}；
     *                   测试与工具按它断言，不依赖人类措辞
     * @param detail     具体说明
     */
    public TomlParseException(String sourcePath, int line, String construct, String detail) {
        super(sourcePath, line, "unsupported TOML construct [" + construct + "]: " + detail);
        this.construct = construct == null ? "unknown" : construct;
    }

    /** 稳定构造标识。 */
    public String construct() {
        return construct;
    }
}
