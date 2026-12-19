package dev.forbric.descriptor;

/**
 * 扫描/解析过程中报告的一条问题。
 *
 * <p>设计原则：批量扫描时，单个坏文件必须是<b>被报告的问题</b>而不是抛出异常中止整次扫描
 * （规范 §5 "最小样例/回归" 要求发现阶段能对全部候选给出结论）。
 *
 * @param severity   严重度
 * @param sourcePath 工作区相对路径（尽可能）；无法相对化时为绝对路径
 * @param line       1 起的行号；未知为 0
 * @param message    人类可读描述
 */
public record Problem(Severity severity, String sourcePath, int line, String message) {

    /** 问题严重度。 */
    public enum Severity {
        /** 无法产出描述符（语法错误、缺少必填字段、不支持的构造）。 */
        ERROR,
        /** 能产出描述符，但元数据有缺口或形状非标准。 */
        WARNING
    }

    public Problem {
        severity = severity == null ? Severity.ERROR : severity;
        sourcePath = sourcePath == null ? "" : sourcePath;
        message = message == null ? "" : message;
    }

    public static Problem error(String sourcePath, int line, String message) {
        return new Problem(Severity.ERROR, sourcePath, line, message);
    }

    public static Problem warning(String sourcePath, int line, String message) {
        return new Problem(Severity.WARNING, sourcePath, line, message);
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    /** 单行呈现，便于日志与断言。 */
    public String describe() {
        return sourcePath + (line > 0 ? ":" + line : "") + " [" + severity + "] " + message;
    }

    @Override
    public String toString() {
        return describe();
    }
}
