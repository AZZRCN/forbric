package dev.forbric.core;

import java.util.Objects;

/**
 * 一条记录所依据的源码证据。
 *
 * <p>行号会随上游变化，因此必须与 {@code version} 一起记录；
 * 版本变更时相关记录应回到 {@link Certainty#NOT_VERIFIED}。
 *
 * @param path  工作区相对路径，便于定位
 * @param lines 行号或行号区间，例如 {@code "47-143"}；未知时用空串
 * @param claim 这些行具体证明了什么，避免只给路径不给结论
 */
public record SourceEvidence(String path, String lines, String claim) {

    public SourceEvidence {
        path = Objects.requireNonNullElse(path, "");
        lines = Objects.requireNonNullElse(lines, "");
        claim = Objects.requireNonNullElse(claim, "");
    }

    /** 空证据，表示尚未登记来源。 */
    public static SourceEvidence none() {
        return new SourceEvidence("", "", "");
    }

    /** 只登记路径，claim 缺省。 */
    public static SourceEvidence of(String path) {
        return new SourceEvidence(path, "", "");
    }

    /** 完整登记。 */
    public static SourceEvidence of(String path, String lines, String claim) {
        return new SourceEvidence(path, lines, claim);
    }

    /** 是否登记了至少一条可用来源。 */
    public boolean isPresent() {
        return !path.isBlank();
    }
}
