package dev.forbric.records;

import java.util.Objects;

/**
 * 一条结构化的数据问题。
 *
 * <p>刻意不用异常承载数据问题：基线要求“空白不代表支持”，
 * 因此一条坏记录必须能被**定位**（第几条、哪个身份、哪个字段、为什么）
 * 而不是让整批索引中断或只留下一段栈。
 *
 * @param severity    严重级别
 * @param recordIndex 记录在传入列表中的下标；文件级问题为 {@code -1}
 * @param identity    {@code (framework, artifact, symbol)}；文件级问题为 {@code null}
 * @param field       出问题的字段名（使用 {@link dev.forbric.core.ApiRecord} 的组件名，
 *                    例如 {@code "sourceEvidence.path"}）；文件级问题为 {@code "file"}
 * @param message     人类可读的说明
 */
public record Problem(
        Severity severity,
        int recordIndex,
        RecordKey identity,
        String field,
        String message) {

    /** 紧凑构造器：只归一化字符串与级别；{@code identity} 允许为 null（文件级问题）。 */
    public Problem {
        severity = Objects.requireNonNullElse(severity, Severity.INFO);
        field = Objects.requireNonNullElse(field, "");
        message = Objects.requireNonNullElse(message, "");
    }

    /** 一般构造入口。 */
    public static Problem of(Severity severity, int recordIndex, RecordKey identity,
            String field, String message) {
        return new Problem(severity, recordIndex, identity, field, message);
    }

    /** 记录级问题。 */
    public static Problem onRecord(Severity severity, int index, RecordKey identity,
            String field, String message) {
        return new Problem(severity, index, identity, field, message);
    }

    /**
     * 文件级问题。
     *
     * <p>消息里始终带上出错文件路径，满足“解析失败必须报告出错文件，而不是抛出不可读的栈”。
     */
    public static Problem atFile(Severity severity, Object file, String reason) {
        return new Problem(severity, -1, null, "file", file + ": " + reason);
    }

    /** 是否阻塞 gate。 */
    public boolean blocksGate() {
        return severity.blocksGate();
    }

    /** 是否带记录身份（文件级问题不带）。 */
    public boolean hasIdentity() {
        return identity != null;
    }

    /** 单行渲染，供 CLI 输出与自检断言使用。 */
    public String format() {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(severity.name()).append("] ");
        if (recordIndex >= 0) {
            sb.append('#').append(recordIndex).append(' ');
        }
        if (identity != null) {
            sb.append(identity.display()).append(' ');
        }
        if (!field.isEmpty()) {
            sb.append("field=").append(field).append(' ');
        }
        sb.append("- ").append(message);
        return sb.toString();
    }

    @Override
    public String toString() {
        return format();
    }
}
