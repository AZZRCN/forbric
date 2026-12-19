package dev.forbric.records;

import java.util.List;

import dev.forbric.core.ApiRecord;

/**
 * 一次加载的结果：记录 + 问题。
 *
 * <p>“加载”永远不抛异常来表达数据问题：坏文件只贡献一条
 * {@link Problem}，其余文件继续读取。这样 CLI 可以一次把全部问题报全，
 * 而不是撞到第一个坏文件就停。
 *
 * @param records  按规范顺序排列的记录（见 {@link RecordStore#canonicalOrder}）
 * @param problems 文件级或解析级问题
 */
public record LoadResult(List<ApiRecord> records, List<Problem> problems) {

    /** 紧凑构造器：做防御性拷贝，避免调用方改动结果。 */
    public LoadResult {
        records = List.copyOf(records);
        problems = List.copyOf(problems);
    }

    /** 是否含阻塞 gate 的问题。 */
    public boolean hasErrors() {
        return problems.stream().anyMatch(Problem::blocksGate);
    }

    /** 空结果。 */
    public static LoadResult empty() {
        return new LoadResult(List.of(), List.of());
    }
}
