package dev.forbric.indexer;

/**
 * 扫描过程中发生的一处问题。
 *
 * <p>索引器面对的是只读的上游源码树，任何单个文件的语法错误都不允许中断整个扫描；
 * 因此失败被降级为数据而不是异常。
 *
 * @param path   工作区相对路径（或绝对路径，取决于调用方给出的根）
 * @param detail 人类可读的原因
 */
public record ScanProblem(String path, String detail) {

    public ScanProblem {
        path = path == null ? "" : path;
        detail = detail == null ? "" : detail;
    }
}
