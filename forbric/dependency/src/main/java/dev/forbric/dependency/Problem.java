package dev.forbric.dependency;

import java.util.Objects;

/**
 * 依赖求解过程中的一条结构化问题。
 *
 * <p>形状与 {@code dev.forbric.records.Problem} / {@code dev.forbric.descriptor.Problem} 一致：
 * 一条问题必须能被**定位**（主体、字段、为什么），而不是让整次求解抛栈中止。
 *
 * @param severity 严重级别
 * @param subject  主体标识；依赖级问题形如 {@code ownerId -> targetId}，模组级问题为模组 id，
 *                 环问题为 {@code cycle}
 * @param field    出问题的字段/维度（{@code modId}/{@code duplicate}/{@code dependency}/
 *                 {@code versionRange}/{@code kind}/{@code side}/{@code order}/{@code cycle}）
 * @param message  人类可读说明
 */
public record Problem(Severity severity, String subject, String field, String message) {

    public Problem {
        severity = Objects.requireNonNullElse(severity, Severity.INFO);
        subject = Objects.requireNonNullElse(subject, "");
        field = Objects.requireNonNullElse(field, "");
        message = Objects.requireNonNullElse(message, "");
    }

    public static Problem error(String subject, String field, String message) {
        return new Problem(Severity.ERROR, subject, field, message);
    }

    public static Problem warn(String subject, String field, String message) {
        return new Problem(Severity.WARN, subject, field, message);
    }

    public static Problem info(String subject, String field, String message) {
        return new Problem(Severity.INFO, subject, field, message);
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    /** 是否阻塞加载。 */
    public boolean blocksGate() {
        return severity.blocksGate();
    }

    /** 单行渲染，供 CLI 输出与自检断言使用。 */
    public String format() {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(severity.name()).append("] ");
        if (!subject.isEmpty()) {
            sb.append(subject).append(' ');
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
