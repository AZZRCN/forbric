package dev.forbric.indexer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.forbric.core.ApiRecord;
import dev.forbric.core.ApiRecordCodec;
import dev.forbric.core.SymbolKind;
import dev.forbric.json.Json;

/**
 * 把扫描结果写成机器可读文档。
 *
 * <p>独立于 {@link IndexerCli} 存在，是为了让自检程序能走<b>完全相同的</b>写出路径：
 * 如果 JSON 组装只存在于 {@code main} 里，测试就只能自己重写一遍，
 * 而“被测试的代码”与“真正跑的代码”从此分叉——这正是不该有的测试形态。
 *
 * <p>写出永远是显式 UTF-8：记录里必然出现非 ASCII 的 Javadoc 与包名，
 * 依赖平台默认编码会在 GBK 机器上产出乱码或不可解析的 JSON。
 */
public final class RecordJsonWriter {

    private RecordJsonWriter() {
    }

    /** 把扫描结果编码为文档对象（不含文件系统副作用）。 */
    public static Json.Value.Obj toDocument(ScanResult result) {
        List<ApiRecord> records = new ArrayList<>();
        for (ScannedType type : result.types()) {
            records.add(RecordFactory.of(type, result.framework(), result.artifact(),
                    result.version(), result.metadataFormat()));
        }
        return ApiRecordCodec.toDocument(result.artifact(), result.version(), records)
                .with("scan", scanDiagnostics(result))
                .with("symbolKindCounts", kindCounts(result));
    }

    /**
     * 写出美化 JSON。
     *
     * <p>刻意把“扫描/解析/失败/按原因排除”与记录放在同一个文档：只有统计与记录同时存在，
     * 下游才能发现“记录数偏少是因为被排除了”而不是“上游没有这个 API”。
     */
    public static void write(Path out, ScanResult result) throws IOException {
        Path absolute = out.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(absolute, toDocument(result).toPrettyJson(), StandardCharsets.UTF_8);
    }

    private static Json.Value.Obj scanDiagnostics(ScanResult result) {
        ScanSummary summary = result.summary();
        Json.Value.Obj skippedFiles = Json.object();
        Json.Value.Obj skippedTypes = Json.object();
        for (String reason : ExclusionRules.allReasons()) {
            skippedFiles = skippedFiles.with(reason,
                    (long) summary.skippedFilesByReason().getOrDefault(reason, 0));
            skippedTypes = skippedTypes.with(reason,
                    (long) summary.skippedTypesByReason().getOrDefault(reason, 0));
        }
        Json.Value.Arr facts = Json.array();
        for (String fact : result.metadataFacts()) {
            facts = facts.with(fact);
        }
        Json.Value.Arr problems = Json.array();
        for (ScanProblem problem : summary.problems()) {
            problems = problems.with(Json.object()
                    .with("path", problem.path())
                    .with("detail", problem.detail()));
        }
        return Json.object()
                .with("root", result.root())
                .with("workspace", result.workspace())
                .with("scanned", (long) summary.scanned())
                .with("parsed", (long) summary.parsed())
                .with("failed", (long) summary.failed())
                .with("skippedFilesTotal", (long) summary.skippedFilesTotal())
                .with("skippedFilesByReason", skippedFiles)
                .with("skippedTypesTotal", (long) summary.skippedTypesTotal())
                .with("skippedTypesByReason", skippedTypes)
                // 兼容读数：文件级与类型级排除之和。消费方若要核对覆盖范围，
                // 应当用 skippedFilesTotal 配 scanned/parsed/failed，而不是这个合计值。
                .with("skippedTotal", (long) (summary.skippedFilesTotal() + summary.skippedTypesTotal()))
                .with("emitted", (long) result.types().size())
                .with("metadataFormat", result.metadataFormat())
                .with("metadataFacts", facts)
                .with("problems", problems);
    }

    private static Json.Value.Obj kindCounts(ScanResult result) {
        Json.Value.Obj counts = Json.object();
        for (SymbolKind kind : SymbolKind.values()) {
            counts = counts.with(kind.name(), (long) ScanResult.count(result, kind));
        }
        return counts;
    }
}
