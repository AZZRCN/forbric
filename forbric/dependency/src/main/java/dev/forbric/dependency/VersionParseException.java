package dev.forbric.dependency;

/**
 * 版本字符串或版本范围无法解析。
 *
 * <p>刻意做成受检异常：调用方必须显式决定"这个范围能不能求值"，
 * 而不是靠返回 {@code false}（那会让"无法求值的必需依赖"退化成"版本不符"，甚至被当成满足）。
 */
public class VersionParseException extends Exception {

    private static final long serialVersionUID = 1L;

    public VersionParseException(String message) {
        super(message);
    }

    public VersionParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
