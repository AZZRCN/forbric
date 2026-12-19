package dev.forbric.records;

import java.util.List;

import dev.forbric.core.ApiRecord;

/**
 * 一次显式合并的结果。
 *
 * <p>合并语义（必须显式，且不得静默丢弃冲突记录）：
 * <ul>
 *   <li><b>精确重复</b>：同一身份键且内容相等 —— 收敛为一条，计数并报告。</li>
 *   <li><b>冲突</b>：同一身份键但内容不等 —— <b>全部保留</b>，计数并报 ERROR。
 *       绝不替调用方挑一条赢家。</li>
 * </ul>
 *
 * @param records        合并后的记录（规范顺序）
 * @param problems       合并过程产生的问题
 * @param duplicateCount 被收敛掉的精确重复条数
 * @param conflictCount  冲突身份键的个数
 */
public record MergeResult(
        List<ApiRecord> records,
        List<Problem> problems,
        int duplicateCount,
        int conflictCount) {

    /** 紧凑构造器：防御性拷贝并校验计数。 */
    public MergeResult {
        records = List.copyOf(records);
        problems = List.copyOf(problems);
        if (duplicateCount < 0 || conflictCount < 0) {
            throw new IllegalArgumentException("合并计数不能为负");
        }
    }

    /** 是否存在冲突。 */
    public boolean hasConflicts() {
        return conflictCount > 0;
    }
}
