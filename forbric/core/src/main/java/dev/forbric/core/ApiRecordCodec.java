package dev.forbric.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import dev.forbric.json.Json;

/**
 * {@link ApiRecord} 与 JSON 之间的双向编解码。
 *
 * <p>这是索引器输出、记录仓库存储与报告生成共同使用的唯一序列化契约。
 * 放在 {@code core} 而非各调用方，是为了避免索引器与记录仓库各自实现一份
 * 编解码而产生格式漂移。
 *
 * <p>约定：
 * <ul>
 *   <li>枚举一律以 {@code name()} 字符串写出。</li>
 *   <li>所有字段都会写出，包括空串与 {@code UNKNOWN}，保证记录自描述、可 diff。</li>
 *   <li>读取时无法识别的枚举值回退到该类型的“未知”取值，不抛异常，
 *       以免版本演进的旧记录直接导致整个索引失败。</li>
 * </ul>
 */
public final class ApiRecordCodec {

    /** 记录格式版本；字段语义发生不兼容变化时必须递增。 */
    public static final int SCHEMA_VERSION = 1;

    private ApiRecordCodec() {
    }

    /** 把一条记录编码为 JSON 对象。 */
    public static Json.Value.Obj toJson(ApiRecord record) {
        Json.Value.Obj ordering = Json.object()
                .with("before", nodeList(record.ordering().before()))
                .with("after", nodeList(record.ordering().after()))
                .with("samePhaseParallel", record.ordering().samePhaseParallel());

        Json.Value.Obj evidence = Json.object()
                .with("path", record.sourceEvidence().path())
                .with("lines", record.sourceEvidence().lines())
                .with("claim", record.sourceEvidence().claim());

        return Json.object()
                .with("framework", record.framework())
                .with("artifact", record.artifact())
                .with("version", record.version())
                .with("lifecycleNode", record.lifecycleNode())
                .with("symbol", record.symbol())
                .with("symbolKind", record.symbolKind())
                .with("status", record.status())
                .with("side", record.side())
                .with("threading", record.threading())
                .with("repeatability", record.repeatability())
                .with("ordering", ordering)
                .with("registrationWindow", record.registrationWindow())
                .with("cancellable", record.cancellable())
                .with("resultSemantics", record.resultSemantics())
                .with("priorityOrPhaseOrdering", record.priorityOrPhaseOrdering())
                .with("transformationStage", record.transformationStage())
                .with("metadataFormat", record.metadataFormat())
                .with("sourceEvidence", evidence)
                .with("certainty", record.certainty())
                .with("compatibilityNote", record.compatibilityNote())
                .with("verification", record.verification());
    }

    /**
     * 从 JSON 对象解码一条记录。
     *
     * <p>缺失字段按“未分析”处理而不是报错，这样即使旧记录缺少新字段也能读取。
     */
    public static ApiRecord fromJson(Json.Value value) {
        if (!(value instanceof Json.Value.Obj obj)) {
            throw new IllegalArgumentException("记录必须是 JSON 对象，实际为 "
                    + value.getClass().getSimpleName());
        }

        Json.Value.Obj orderingObj = obj.object("ordering").orElseGet(Json::object);
        Json.Value.Obj evidenceObj = obj.object("sourceEvidence").orElseGet(Json::object);

        Ordering ordering = new Ordering(
                readNodeList(orderingObj.array("before").orElse(null)),
                readNodeList(orderingObj.array("after").orElse(null)),
                parseEnum(TriState.class, orderingObj.string("samePhaseParallel", null), TriState.UNKNOWN));

        SourceEvidence evidence = new SourceEvidence(
                evidenceObj.string("path", ""),
                evidenceObj.string("lines", ""),
                evidenceObj.string("claim", ""));

        return ApiRecord.builder()
                .framework(parseEnum(Framework.class, obj.string("framework", null), Framework.SHARED))
                .artifact(obj.string("artifact", ""))
                .version(obj.string("version", ""))
                .lifecycleNode(parseEnum(LifecycleNode.class, obj.string("lifecycleNode", null),
                        LifecycleNode.UNMAPPED))
                .symbol(obj.string("symbol", ""))
                .symbolKind(parseEnum(SymbolKind.class, obj.string("symbolKind", null), SymbolKind.CLASS))
                .status(parseEnum(MappingStatus.class, obj.string("status", null), MappingStatus.UNKNOWN))
                .side(parseEnum(Side.class, obj.string("side", null), Side.UNKNOWN))
                .threading(parseEnum(Threading.class, obj.string("threading", null), Threading.UNKNOWN))
                .repeatability(parseEnum(Repeatability.class, obj.string("repeatability", null),
                        Repeatability.UNKNOWN))
                .ordering(ordering)
                .registrationWindow(obj.string("registrationWindow", ""))
                .cancellable(parseEnum(TriState.class, obj.string("cancellable", null), TriState.UNKNOWN))
                .resultSemantics(parseEnum(ResultSemantics.class, obj.string("resultSemantics", null),
                        ResultSemantics.UNKNOWN))
                .priorityOrPhaseOrdering(obj.string("priorityOrPhaseOrdering", ""))
                .transformationStage(obj.string("transformationStage", ""))
                .metadataFormat(parseEnum(MetadataFormat.class, obj.string("metadataFormat", null),
                        MetadataFormat.NONE))
                .sourceEvidence(evidence)
                .certainty(parseEnum(Certainty.class, obj.string("certainty", null), Certainty.NOT_VERIFIED))
                .compatibilityNote(obj.string("compatibilityNote", ""))
                .verification(parseEnum(Verification.class, obj.string("verification", null),
                        Verification.UNVERIFIED))
                .build();
    }

    /**
     * 把记录集合编码为一个带元数据的文档对象。
     *
     * @param artifact  该批记录的来源 artifact
     * @param version   精确版本
     * @param records   记录列表
     */
    public static Json.Value.Obj toDocument(String artifact, String version, List<ApiRecord> records) {
        Json.Value.Arr items = Json.array();
        for (ApiRecord record : records) {
            items = items.with(toJson(record));
        }
        return Json.object()
                .with("schemaVersion", SCHEMA_VERSION)
                .with("artifact", artifact)
                .with("version", version)
                .with("recordCount", records.size())
                .with("records", items);
    }

    /** 从文档对象读取记录列表；同时接受裸数组。 */
    public static List<ApiRecord> recordsFromJson(Json.Value value) {
        List<ApiRecord> result = new ArrayList<>();
        if (value instanceof Json.Value.Arr arr) {
            for (Json.Value element : arr.elements()) {
                result.add(fromJson(element));
            }
            return result;
        }
        Json.Value.Obj obj = (Json.Value.Obj) value;
        Optional<Json.Value.Arr> records = obj.array("records");
        if (records.isPresent()) {
            for (Json.Value element : records.get().elements()) {
                result.add(fromJson(element));
            }
        }
        return result;
    }

    private static Json.Value.Arr nodeList(List<LifecycleNode> nodes) {
        Json.Value.Arr arr = Json.array();
        for (LifecycleNode node : nodes) {
            arr = arr.with(node);
        }
        return arr;
    }

    private static List<LifecycleNode> readNodeList(Json.Value.Arr arr) {
        if (arr == null) {
            return List.of();
        }
        List<LifecycleNode> nodes = new ArrayList<>();
        for (Json.Value element : arr.elements()) {
            if (element instanceof Json.Value.Str s) {
                LifecycleNode node = parseEnum(LifecycleNode.class, s.value(), null);
                if (node != null) {
                    nodes.add(node);
                }
            }
        }
        return nodes;
    }

    /**
     * 按名称解析枚举，无法识别时返回回退值。
     *
     * <p>刻意不抛异常：旧记录遇到新枚举常量时应退化为“未分析”，
     * 而不是让整批索引失败。
     */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String text, E fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, text.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}
