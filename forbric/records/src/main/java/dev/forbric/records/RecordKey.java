package dev.forbric.records;

import java.util.Objects;

import dev.forbric.core.ApiRecord;
import dev.forbric.core.Framework;

/**
 * 记录身份键：{@code (framework, artifact, symbol)}。
 *
 * <p>这是去重、冲突判定与合并的唯一依据。刻意<b>不</b>包含 {@code version}：
 * 基线 §3.1 要求“必须同时记录版本/commit 和相对路径”，
 * 因此同一符号在同一 artifact 下的不同版本结论属于**冲突**（需要人工裁决），
 * 而不是可以静默并存的两条独立记录。
 *
 * @param framework 提供该符号的平台
 * @param artifact  仓库/模块/artifact 名
 * @param symbol    完全限定符号名
 */
public record RecordKey(Framework framework, String artifact, String symbol) {

    /** 紧凑构造器：null 归一化为“未分析”，与 {@link ApiRecord} 的约定一致。 */
    public RecordKey {
        framework = Objects.requireNonNullElse(framework, Framework.SHARED);
        artifact = Objects.requireNonNullElse(artifact, "");
        symbol = Objects.requireNonNullElse(symbol, "");
    }

    /** 从一条记录派生身份键。 */
    public static RecordKey of(ApiRecord record) {
        Objects.requireNonNull(record, "record");
        return new RecordKey(record.framework(), record.artifact(), record.symbol());
    }

    /** 人类可读的单行身份表示，用于日志与报告。 */
    public String display() {
        return framework.name() + "/" + artifact + "#" + symbol;
    }

    @Override
    public String toString() {
        return display();
    }
}
