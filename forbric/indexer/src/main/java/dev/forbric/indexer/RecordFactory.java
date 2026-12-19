package dev.forbric.indexer;

import java.util.Locale;

import dev.forbric.core.ApiRecord;
import dev.forbric.core.Certainty;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Side;
import dev.forbric.core.Verification;

/**
 * 把 {@link ScannedType} 转成 {@link ApiRecord}。
 *
 * <p><b>本类是“诚实性边界”的落点。</b>静态扫描能证明的东西极少，因此这里<b>只</b>填：
 * {@code symbol} / {@code symbolKind} / {@code artifact} / {@code version} / {@code framework} /
 * {@code metadataFormat} / {@code sourceEvidence}，以及由包名与类名提示推断的 {@code side}。
 *
 * <p>反之，下面这些字段一律保持“未分析”，并且把原因写进 {@code compatibilityNote}：
 * {@code lifecycleNode=UNMAPPED}、{@code status=UNKNOWN}、{@code threading/repeatability=UNKNOWN}、
 * {@code cancellable=UNKNOWN}、{@code resultSemantics=UNKNOWN}、
 * {@code ordering=unknown()}、{@code registrationWindow/priorityOrPhaseOrdering/transformationStage}
 * 为空串、{@code certainty=NOT_VERIFIED}、{@code verification=STATIC}。
 *
 * <p>这样做不是为了省事：基线文档第 3.1 节要求“每条先于/晚于结论至少要有一处源码锚点”，
 * 而<b>调用点</b>不在被索引的类型声明里。一个接口叫什么名字，不能证明它何时被调用、
 * 在哪个线程上被调用、是否可取消。把这些字段填成看似合理的值，会让下游适配器
 * 直接踩到错误前提——这正是基线禁止的“把近似 API 伪装成精确对应”。
 */
public final class RecordFactory {

    /** 写入每条记录 compatibilityNote 的固定说明。 */
    public static final String STATIC_LIMITS = "static scan only: lifecycleNode, status, threading,"
            + " repeatability, ordering, registrationWindow, cancellable, resultSemantics,"
            + " priorityOrPhaseOrdering and transformationStage are not derivable from a type"
            + " declaration; kept UNKNOWN/UNMAPPED until runtime or manual registration";

    private RecordFactory() {
    }

    /**
     * 构造一条记录。
     *
     * @param type      扫描得到的类型事实
     * @param framework 平台
     * @param artifact  artifact 名
     * @param version   精确版本
     * @param metadata  元数据格式
     */
    public static ApiRecord of(ScannedType type, dev.forbric.core.Framework framework,
            String artifact, String version, dev.forbric.core.MetadataFormat metadata) {
        return ApiRecord.builder()
                .framework(framework)
                .artifact(artifact)
                .version(version)
                .symbol(type.fqn())
                .symbolKind(type.symbolKind())
                .metadataFormat(metadata)
                .sourceEvidence(type.sourcePath(), type.lineRange(), claimFor(type))
                .side(inferSide(type))
                .lifecycleNode(LifecycleNode.UNMAPPED)
                .status(MappingStatus.UNKNOWN)
                .certainty(Certainty.NOT_VERIFIED)
                .verification(Verification.STATIC)
                .compatibilityNote(STATIC_LIMITS)
                .build();
    }

    /**
     * 证据 claim：只陈述这些源码行真正证明的事实。
     *
     * <p>刻意包含语法种类与声明行原文形态（例如 {@code public interface}），
     * 这样人工复核时无需打开文件就能判断证据是否对应。
     */
    public static String claimFor(ScannedType type) {
        StringBuilder claim = new StringBuilder("declares ");
        if (!type.modifiers().isEmpty()) {
            claim.append(type.modifiers()).append(' ');
        }
        claim.append(syntaxWords(type.kind()));
        claim.append(' ').append(type.fqn());
        if (!type.enclosingType().isEmpty()) {
            claim.append(" (nested in ").append(type.enclosingType()).append(')');
        }
        claim.append("; classification: ").append(type.classificationEvidence());
        return claim.toString();
    }

    /** 语法种类转成声明原文里的关键词。 */
    private static String syntaxWords(String kind) {
        switch (kind) {
            case TypeAnalyzer.KIND_INTERFACE:
                return "interface";
            case TypeAnalyzer.KIND_ANNOTATION:
                return "@interface";
            case TypeAnalyzer.KIND_ENUM:
                return "enum";
            case TypeAnalyzer.KIND_RECORD:
                return "record";
            default:
                return "class";
        }
    }

    /**
     * 从包名与类名提示推断生效端。
     *
     * <p>包名证据优先于类名证据：{@code net.fabricmc.loader.api.ClientModInitializer}
     * 中的 {@code Client} 只是词，而包路径里出现的 {@code client}/{@code server}
     * 是源码布局的事实。
     *
     * <p>两者都没有时返回 {@link Side#UNKNOWN} 而不是 {@link Side#COMMON}：
     * 一个没有 client/server 线索的接口既可能两端通用，也可能只是恰好没写到名字里，
     * 静态扫描没有能力区分。
     */
    public static Side inferSide(ScannedType type) {
        String packageName = type.packageName().toLowerCase(Locale.ROOT);
        if (packageName.contains("integratedserver")) {
            return Side.INTEGRATED_SERVER;
        }
        if (packageName.contains("dedicatedserver")) {
            return Side.DEDICATED_SERVER;
        }
        if (packageName.contains("client")) {
            return Side.CLIENT;
        }
        if (packageName.contains("server")) {
            return Side.DEDICATED_SERVER;
        }
        String simpleName = type.simpleName().toLowerCase(Locale.ROOT);
        if (simpleName.contains("integratedserver")) {
            return Side.INTEGRATED_SERVER;
        }
        if (simpleName.contains("dedicatedserver")) {
            return Side.DEDICATED_SERVER;
        }
        if (simpleName.contains("clientside") || simpleName.contains("client")) {
            return Side.CLIENT;
        }
        if (simpleName.contains("serverside") || simpleName.contains("server")) {
            return Side.DEDICATED_SERVER;
        }
        return Side.UNKNOWN;
    }
}
