package dev.forbric.core;

import java.util.Objects;

/**
 * 一条接口登记记录，对应基线文档第 3 节的强制登记格式。
 *
 * <p>本类型是索引器输出、记录仓库存储与适配器实现共同消费的唯一契约。
 * 字段刻意保持“可判定”风格：能确定就填确定值，不能确定就填
 * {@code UNKNOWN} 枚举常量或空串，<b>不允许留 null 表示未分析</b>。
 *
 * @param framework              提供该符号的平台
 * @param artifact               仓库/模块/artifact 名
 * @param version                精确 checkout、tag、commit 或依赖版本
 * @param lifecycleNode          绑定的规范生命周期节点
 * @param symbol                 完全限定符号名
 * @param symbolKind             符号的语言级类型
 * @param status                 映射状态五态之一
 * @param side                   生效端
 * @param threading              线程语义
 * @param repeatability          可触发次数模型
 * @param ordering               局部先后约束
 * @param registrationWindow     何时允许注册监听器或条目
 * @param cancellable            是否可取消
 * @param resultSemantics        返回值/取消语义
 * @param priorityOrPhaseOrdering 优先级或阶段排序规则原文
 * @param transformationStage    字节码转换阶段；不涉及则为空串
 * @param metadataFormat         元数据承载格式
 * @param sourceEvidence         源码证据
 * @param certainty              证据强度
 * @param compatibilityNote      损失、适配规则或不映射的原因
 * @param verification           已达成的验证层级
 */
public record ApiRecord(
        Framework framework,
        String artifact,
        String version,
        LifecycleNode lifecycleNode,
        String symbol,
        SymbolKind symbolKind,
        MappingStatus status,
        Side side,
        Threading threading,
        Repeatability repeatability,
        Ordering ordering,
        String registrationWindow,
        TriState cancellable,
        ResultSemantics resultSemantics,
        String priorityOrPhaseOrdering,
        String transformationStage,
        MetadataFormat metadataFormat,
        SourceEvidence sourceEvidence,
        Certainty certainty,
        String compatibilityNote,
        Verification verification) {

    /** 紧凑构造器：把 null 归一化，保证记录始终处于可序列化状态。 */
    public ApiRecord {
        framework = Objects.requireNonNullElse(framework, Framework.SHARED);
        artifact = Objects.requireNonNullElse(artifact, "");
        version = Objects.requireNonNullElse(version, "");
        lifecycleNode = Objects.requireNonNullElse(lifecycleNode, LifecycleNode.UNMAPPED);
        symbol = Objects.requireNonNullElse(symbol, "");
        symbolKind = Objects.requireNonNullElse(symbolKind, SymbolKind.CLASS);
        status = Objects.requireNonNullElse(status, MappingStatus.UNKNOWN);
        side = Objects.requireNonNullElse(side, Side.UNKNOWN);
        threading = Objects.requireNonNullElse(threading, Threading.UNKNOWN);
        repeatability = Objects.requireNonNullElse(repeatability, Repeatability.UNKNOWN);
        ordering = Objects.requireNonNullElseGet(ordering, Ordering::unknown);
        registrationWindow = Objects.requireNonNullElse(registrationWindow, "");
        cancellable = Objects.requireNonNullElse(cancellable, TriState.UNKNOWN);
        resultSemantics = Objects.requireNonNullElse(resultSemantics, ResultSemantics.UNKNOWN);
        priorityOrPhaseOrdering = Objects.requireNonNullElse(priorityOrPhaseOrdering, "");
        transformationStage = Objects.requireNonNullElse(transformationStage, "");
        metadataFormat = Objects.requireNonNullElse(metadataFormat, MetadataFormat.NONE);
        sourceEvidence = Objects.requireNonNullElseGet(sourceEvidence, SourceEvidence::none);
        certainty = Objects.requireNonNullElse(certainty, Certainty.NOT_VERIFIED);
        compatibilityNote = Objects.requireNonNullElse(compatibilityNote, "");
        verification = Objects.requireNonNullElse(verification, Verification.UNVERIFIED);
    }

    /** 判断这条记录是否已具备进入融合实现的门槛。 */
    public boolean meetsImplementationGate() {
        return symbol != null && !symbol.isBlank()
                && lifecycleNode.isCanonical()
                && status.usableForImplementation()
                && side != Side.UNKNOWN
                && threading != Threading.UNKNOWN
                && repeatability != Repeatability.UNKNOWN
                && sourceEvidence.isPresent()
                && certainty == Certainty.SOURCE_CONFIRMED;
    }

    /** 新建一个构建器。 */
    public static Builder builder() {
        return new Builder();
    }

    /** 以本记录为模板派生新构建器，便于只改少数字段。 */
    public Builder toBuilder() {
        return new Builder()
                .framework(framework)
                .artifact(artifact)
                .version(version)
                .lifecycleNode(lifecycleNode)
                .symbol(symbol)
                .symbolKind(symbolKind)
                .status(status)
                .side(side)
                .threading(threading)
                .repeatability(repeatability)
                .ordering(ordering)
                .registrationWindow(registrationWindow)
                .cancellable(cancellable)
                .resultSemantics(resultSemantics)
                .priorityOrPhaseOrdering(priorityOrPhaseOrdering)
                .transformationStage(transformationStage)
                .metadataFormat(metadataFormat)
                .sourceEvidence(sourceEvidence)
                .certainty(certainty)
                .compatibilityNote(compatibilityNote)
                .verification(verification);
    }

    /** {@link ApiRecord} 的可变构建器，字段默认与“未分析”一致。 */
    public static final class Builder {
        private Framework framework = Framework.SHARED;
        private String artifact = "";
        private String version = "";
        private LifecycleNode lifecycleNode = LifecycleNode.UNMAPPED;
        private String symbol = "";
        private SymbolKind symbolKind = SymbolKind.CLASS;
        private MappingStatus status = MappingStatus.UNKNOWN;
        private Side side = Side.UNKNOWN;
        private Threading threading = Threading.UNKNOWN;
        private Repeatability repeatability = Repeatability.UNKNOWN;
        private Ordering ordering = Ordering.unknown();
        private String registrationWindow = "";
        private TriState cancellable = TriState.UNKNOWN;
        private ResultSemantics resultSemantics = ResultSemantics.UNKNOWN;
        private String priorityOrPhaseOrdering = "";
        private String transformationStage = "";
        private MetadataFormat metadataFormat = MetadataFormat.NONE;
        private SourceEvidence sourceEvidence = SourceEvidence.none();
        private Certainty certainty = Certainty.NOT_VERIFIED;
        private String compatibilityNote = "";
        private Verification verification = Verification.UNVERIFIED;

        private Builder() {
        }

        public Builder framework(Framework value) {
            this.framework = value;
            return this;
        }

        public Builder artifact(String value) {
            this.artifact = value;
            return this;
        }

        public Builder version(String value) {
            this.version = value;
            return this;
        }

        public Builder lifecycleNode(LifecycleNode value) {
            this.lifecycleNode = value;
            return this;
        }

        public Builder symbol(String value) {
            this.symbol = value;
            return this;
        }

        public Builder symbolKind(SymbolKind value) {
            this.symbolKind = value;
            return this;
        }

        public Builder status(MappingStatus value) {
            this.status = value;
            return this;
        }

        public Builder side(Side value) {
            this.side = value;
            return this;
        }

        public Builder threading(Threading value) {
            this.threading = value;
            return this;
        }

        public Builder repeatability(Repeatability value) {
            this.repeatability = value;
            return this;
        }

        public Builder ordering(Ordering value) {
            this.ordering = value;
            return this;
        }

        public Builder registrationWindow(String value) {
            this.registrationWindow = value;
            return this;
        }

        public Builder cancellable(TriState value) {
            this.cancellable = value;
            return this;
        }

        public Builder cancellable(boolean value) {
            this.cancellable = TriState.of(value);
            return this;
        }

        public Builder resultSemantics(ResultSemantics value) {
            this.resultSemantics = value;
            return this;
        }

        public Builder priorityOrPhaseOrdering(String value) {
            this.priorityOrPhaseOrdering = value;
            return this;
        }

        public Builder transformationStage(String value) {
            this.transformationStage = value;
            return this;
        }

        public Builder metadataFormat(MetadataFormat value) {
            this.metadataFormat = value;
            return this;
        }

        public Builder sourceEvidence(SourceEvidence value) {
            this.sourceEvidence = value;
            return this;
        }

        public Builder sourceEvidence(String path, String lines, String claim) {
            this.sourceEvidence = SourceEvidence.of(path, lines, claim);
            return this;
        }

        public Builder certainty(Certainty value) {
            this.certainty = value;
            return this;
        }

        public Builder compatibilityNote(String value) {
            this.compatibilityNote = value;
            return this;
        }

        public Builder verification(Verification value) {
            this.verification = value;
            return this;
        }

        /** 构造不可变记录。 */
        public ApiRecord build() {
            return new ApiRecord(framework, artifact, version, lifecycleNode, symbol, symbolKind,
                    status, side, threading, repeatability, ordering, registrationWindow,
                    cancellable, resultSemantics, priorityOrPhaseOrdering, transformationStage,
                    metadataFormat, sourceEvidence, certainty, compatibilityNote, verification);
        }
    }
}
