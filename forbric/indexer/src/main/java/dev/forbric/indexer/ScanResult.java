package dev.forbric.indexer;

import java.util.List;

import dev.forbric.core.Framework;
import dev.forbric.core.MetadataFormat;
import dev.forbric.core.SymbolKind;

/**
 * 一次扫描的完整结果。
 *
 * @param root           被扫描的源码根
 * @param workspace      {@code sourcePath} 的基准目录
 * @param framework      平台
 * @param artifact       artifact 名
 * @param version        精确版本
 * @param metadataFormat 由该树中实际存在的元数据文件推断出的承载格式
 * @param metadataFacts  推断依据（工作区相对路径列表），便于审计
 * @param types          抽取并分类后的类型符号
 * @param summary        统计
 */
public record ScanResult(String root, String workspace, Framework framework, String artifact,
        String version, MetadataFormat metadataFormat, List<String> metadataFacts,
        List<ScannedType> types, ScanSummary summary) {

    public ScanResult {
        metadataFacts = List.copyOf(metadataFacts);
        types = List.copyOf(types);
    }

    /** 按分类统计类型数量。 */
    public static int count(ScanResult result, SymbolKind kind) {
        int total = 0;
        for (ScannedType type : result.types()) {
            if (type.symbolKind() == kind) {
                total++;
            }
        }
        return total;
    }
}
