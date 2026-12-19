package dev.forbric.descriptor;

/**
 * 元数据解析失败的统一异常。
 *
 * <p>只在<b>直接调用解析器</b>时抛出。批量扫描路径（{@link DescriptorLoader}、
 * {@link ModMetadataScanner}）必须捕获它并转成 {@link Problem}，
 * 使得一个坏文件不会中止对整棵目录树的结论。
 *
 * <p>消息格式固定为 {@code <sourcePath>:<line>: <detail>}，其中 {@code line} 未知时为 0
 * 并省略行号。{@link #detail()} 保留未加前缀的正文，便于再由 {@link Problem} 包装一次
 * 而不会出现 {@code file:12: file:12: ...} 的重复前缀。
 */
public class DescriptorParseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String sourcePath;
    private final int line;
    private final String detail;

    public DescriptorParseException(String sourcePath, int line, String detail) {
        super(prefix(sourcePath, line) + detail);
        this.sourcePath = sourcePath == null ? "" : sourcePath;
        this.line = Math.max(0, line);
        this.detail = detail == null ? "" : detail;
    }

    private static String prefix(String sourcePath, int line) {
        String path = sourcePath == null || sourcePath.isEmpty() ? "<unknown>" : sourcePath;
        return line > 0 ? path + ":" + line + ": " : path + ": ";
    }

    /** 出问题的文件（工作区相对路径，尽可能）。 */
    public String sourcePath() {
        return sourcePath;
    }

    /** 1 起的行号；0 表示未知。 */
    public int line() {
        return line;
    }

    /** 未加路径前缀的说明正文。 */
    public String detail() {
        return detail;
    }
}
