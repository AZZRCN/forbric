package dev.forbric.descriptor;

import dev.forbric.core.MetadataFormat;
import dev.forbric.core.Side;
import dev.forbric.json.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 框架中立的统一模组描述符（P03/P05 的交付物）。
 *
 * <p>它把 {@code fabric.mod.json} 与 {@code mods.toml} 的<b>共同语义</b>放在同一形状里，
 * 同时用 {@link #declaredAs()} 之类的字段保留原始声明，避免统一层把不可约简的差异抹平：
 *
 * <ul>
 *   <li>Fabric 的 entrypoint 允许语言适配器（{@code {adapter, value}}），FML 侧没有 entrypoint 概念，
 *       因此 {@link Entrypoint#adapter()} 在 FML 侧永远为空、entrypoint 列表为空。</li>
 *   <li>Fabric 的 {@code environment} 是整模组级端约束；FML 的端约束落在每个 dependency 的 {@code side=} 上
 *       以及顶层的 {@code clientSideOnly}。两者分别进入 {@link #environment()} 与 {@link Dependency#side()}。</li>
 *   <li>一个 {@code mods.toml} 可以声明<b>多个</b>模组（{@code [[mods]]} 可重复），
 *       因此解析结果永远是描述符列表；本类是其中一个模组的描述符。</li>
 * </ul>
 *
 * <p>不可变：所有集合在构造时做防御性拷贝并包装为不可修改视图。
 */
public final class UnifiedModDescriptor {

    private final String modId;
    private final String version;
    private final String displayName;
    private final MetadataFormat format;
    private final String sourcePath;
    private final List<Dependency> dependencies;
    private final Map<String, List<Entrypoint>> entrypoints;
    private final List<String> mixinConfigs;
    private final List<String> accessWideners;
    private final Side environment;
    private final Integer schemaVersion;
    private final String versionPlaceholder;

    private UnifiedModDescriptor(Builder builder) {
        this.modId = builder.modId;
        this.version = builder.version;
        this.displayName = builder.displayName;
        this.format = builder.format;
        this.sourcePath = builder.sourcePath;
        this.dependencies = List.copyOf(builder.dependencies);
        Map<String, List<Entrypoint>> eps = new LinkedHashMap<>();
        for (Map.Entry<String, List<Entrypoint>> entry : builder.entrypoints.entrySet()) {
            eps.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        this.entrypoints = Collections.unmodifiableMap(eps);
        this.mixinConfigs = List.copyOf(builder.mixinConfigs);
        this.accessWideners = List.copyOf(builder.accessWideners);
        this.environment = builder.environment == null ? Side.UNKNOWN : builder.environment;
        this.schemaVersion = builder.schemaVersion;
        this.versionPlaceholder = ModMetadataTemplates.placeholderIn(builder.version).orElse("");
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 模组 id；元数据未声明 id 时为空串（不会伪造一个 id）。 */
    public String modId() {
        return modId;
    }

    /** 版本字符串原文（例如 {@code ${version}} 占位符保持原样，不做插值）。 */
    public String version() {
        return version;
    }

    /** 展示名；未声明时为空串。 */
    public String displayName() {
        return displayName;
    }

    /** 来源格式。 */
    public MetadataFormat format() {
        return format;
    }

    /** 来源文件路径；可以相对工作区时用 {@code /} 分隔的相对路径，否则为绝对路径。 */
    public String sourcePath() {
        return sourcePath;
    }

    /** 全部已声明依赖，保持声明顺序。 */
    public List<Dependency> dependencies() {
        return dependencies;
    }

    /** 按统一种类筛选依赖。 */
    public List<Dependency> dependenciesOf(DependencyKind kind) {
        List<Dependency> out = new ArrayList<>();
        for (Dependency dependency : dependencies) {
            if (dependency.kind() == kind) {
                out.add(dependency);
            }
        }
        return List.copyOf(out);
    }

    /** 查找某个被依赖模组的全部依赖条目（同一 modid 可被多个容器声明）。 */
    public List<Dependency> dependenciesOn(String otherModId) {
        List<Dependency> out = new ArrayList<>();
        for (Dependency dependency : dependencies) {
            if (dependency.modId().equals(otherModId)) {
                out.add(dependency);
            }
        }
        return List.copyOf(out);
    }

    /** 入口点：key → 条目列表（保持声明顺序）。FML 侧恒为空。 */
    public Map<String, List<Entrypoint>> entrypoints() {
        return entrypoints;
    }

    /** 入口点目标字符串列表；key 不存在时返回空列表。 */
    public List<String> entrypointTargets(String key) {
        List<String> out = new ArrayList<>();
        for (Entrypoint entrypoint : entrypoints.getOrDefault(key, List.of())) {
            out.add(entrypoint.target());
        }
        return List.copyOf(out);
    }

    /** 规范要求的"key → 目标字符串列表"投影视图（丢弃 adapter，仅用于快速比对）。 */
    public Map<String, List<String>> entrypointTargetMap() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<Entrypoint>> entry : entrypoints.entrySet()) {
            List<String> targets = new ArrayList<>();
            for (Entrypoint entrypoint : entry.getValue()) {
                targets.add(entrypoint.target());
            }
            out.put(entry.getKey(), List.copyOf(targets));
        }
        return Collections.unmodifiableMap(out);
    }

    /** 声明的 mixin 配置路径。 */
    public List<String> mixinConfigs() {
        return mixinConfigs;
    }

    /** 声明的 access widener / class tweaker 路径（FML 侧来自 {@code [[accessTransformers]]}）。 */
    public List<String> accessWideners() {
        return accessWideners;
    }

    /** 声明的端约束。 */
    public Side environment() {
        return environment;
    }

    /** 是否声明了端约束（{@link Side#UNKNOWN} 表示元数据未表态）。 */
    public boolean hasEnvironmentConstraint() {
        return environment != Side.UNKNOWN && environment != Side.ANY;
    }

    /**
     * 元数据 schema 版本；未声明（或声明值不是整数）时为 {@code null}。
     *
     * <p>Fabric 的 {@code fabric.mod.json} 顶层 {@code schemaVersion}。它的语义不是装饰性的：
     * Fabric Loader 在 {@code ModResolver.findCompatibleSet}（Loader 源码第 63–84 行）里按它分流——
     * 对 {@code schemaVersion < 2}，一个 REQUIRED 依赖指向"被环境禁用（{@code environment} 不匹配）"
     * 的模组时会被<b>降级为 SUGGESTS</b>（加载继续）；对 {@code >= 2} 则直接失败。
     * 没有这个字段，求解器只能取严格解读，于是真实存在的 0.x-schema 模组会被误判为错误。
     *
     * <p>缺失时为 {@code null} 而不是 0：{@code null} 表示"元数据未声明"，与"显式声明 0"不是同一件事。
     */
    public Integer schemaVersion() {
        return schemaVersion;
    }

    /** 是否声明了 schema 版本。 */
    public boolean hasSchemaVersion() {
        return schemaVersion != null;
    }

    /**
     * 该描述符的 {@code version} 是否是一个<b>未展开的构建占位符</b>；是则返回占位符原文
     * （例如 {@code ${version}}、{@code ${global.forgeVersion}}、{@code @FORGE_SPEC_VERSION@}），
     * 否则返回空串。
     *
     * <p>判据见 {@link ModMetadataTemplates}：模板标记语法（{@code ${...}} / {@code @...@}）
     * 不是版本语法的合法元素，因此识别结果不会误伤真实版本。
     *
     * <p>用途：让下游把"版本对不上"与"这个版本按构造就无法验证"分开报告。真实数据里
     * 单是 {@code ${version}} 一种占位符就占了中性工作区 103 条 Fabric 错误中的 27 条。
     */
    public String versionPlaceholder() {
        return versionPlaceholder;
    }

    /** {@link #versionPlaceholder()} 是否非空，即版本是一个未展开的构建占位符。 */
    public boolean isVersionUnexpanded() {
        return !versionPlaceholder.isEmpty();
    }

    /** 序列化为 JSON（字段名与 {@link MetadataFormat} 枚举名一致），供证据与下游消费。 */
    public Json.Value.Obj toJson() {
        Json.Value.Arr deps = Json.array();
        for (Dependency dependency : dependencies) {
            Json.Value.Obj dep = Json.object()
                    .with("modId", dependency.modId())
                    .with("kind", dependency.kind().name())
                    .with("declaredAs", dependency.declaredAs())
                    .with("versionRange", dependency.versionRange())
                    .with("ordering", dependency.ordering().name())
                    .with("side", dependency.side().name());
            // 只在有内容时追加新字段：单元素析取集合与 versionRange 完全等价，
            // 因此没有数组信息的描述符其 JSON 与改动前逐字节一致；而真实存在
            // 数组（多元素）或 reason 时绝不静默丢弃。
            if (dependency.declaredRanges().size() > 1) {
                Json.Value.Arr alternatives = Json.array();
                for (String alternative : dependency.declaredRanges()) {
                    alternatives = alternatives.with(alternative);
                }
                dep = dep.with("versionRangeAlternatives", alternatives);
            }
            if (!dependency.reason().isEmpty()) {
                dep = dep.with("reason", dependency.reason());
            }
            deps = deps.with(dep);
        }
        Json.Value.Obj eps = Json.object();
        for (Map.Entry<String, List<Entrypoint>> entry : entrypoints.entrySet()) {
            Json.Value.Arr list = Json.array();
            for (Entrypoint entrypoint : entry.getValue()) {
                list = list.with(Json.object()
                        .with("adapter", entrypoint.adapter())
                        .with("target", entrypoint.target()));
            }
            eps = eps.with(entry.getKey(), list);
        }
        Json.Value.Arr mixins = Json.array();
        for (String config : mixinConfigs) {
            mixins = mixins.with(config);
        }
        Json.Value.Arr wideners = Json.array();
        for (String widener : accessWideners) {
            wideners = wideners.with(widener);
        }
        Json.Value.Obj descriptor = Json.object()
                .with("modId", modId)
                .with("version", version)
                .with("displayName", displayName)
                .with("format", format == null ? MetadataFormat.NONE : format)
                .with("sourcePath", sourcePath)
                .with("environment", environment.name());
        if (schemaVersion != null) {
            // 显式解包：Integer 不会自动被选入 with(String, long) 重载。
            descriptor = descriptor.with("schemaVersion", (long) (int) schemaVersion);
        }
        if (!versionPlaceholder.isEmpty()) {
            descriptor = descriptor.with("versionPlaceholder", versionPlaceholder);
        }
        return descriptor
                .with("dependencies", deps)
                .with("entrypoints", eps)
                .with("mixinConfigs", mixins)
                .with("accessWideners", wideners);
    }

    @Override
    public String toString() {
        return "UnifiedModDescriptor{" + modId + " " + version + " " + format
                + " deps=" + dependencies.size() + " entrypoints=" + entrypoints.size()
                + " mixins=" + mixinConfigs.size() + " wideners=" + accessWideners.size()
                + " env=" + environment + " from=" + sourcePath + "}";
    }

    /** 单条入口点声明。 */
    public record Entrypoint(String adapter, String target) {
        public Entrypoint {
            adapter = adapter == null ? "" : adapter;
            target = target == null ? "" : target;
        }
    }

    /** 描述符构造器；构造时冻结全部集合。 */
    public static final class Builder {

        private String modId = "";
        private String version = "";
        private String displayName = "";
        private MetadataFormat format = MetadataFormat.NONE;
        private String sourcePath = "";
        private final List<Dependency> dependencies = new ArrayList<>();
        private final Map<String, List<Entrypoint>> entrypoints = new LinkedHashMap<>();
        private final List<String> mixinConfigs = new ArrayList<>();
        private final List<String> accessWideners = new ArrayList<>();
        private Side environment = Side.UNKNOWN;
        private Integer schemaVersion = null;

        private Builder() {
        }

        public Builder modId(String value) {
            this.modId = value == null ? "" : value;
            return this;
        }

        public Builder version(String value) {
            this.version = value == null ? "" : value;
            return this;
        }

        public Builder displayName(String value) {
            this.displayName = value == null ? "" : value;
            return this;
        }

        public Builder format(MetadataFormat value) {
            this.format = value == null ? MetadataFormat.NONE : value;
            return this;
        }

        public Builder sourcePath(String value) {
            this.sourcePath = value == null ? "" : value;
            return this;
        }

        public Builder environment(Side value) {
            this.environment = value;
            return this;
        }

        /**
         * 声明 schema 版本；{@code null} 表示元数据未声明（与"声明 0"不同）。
         * FML 侧没有对应概念，保持未声明。
         */
        public Builder schemaVersion(Integer value) {
            this.schemaVersion = value;
            return this;
        }

        public Builder addDependency(Dependency dependency) {
            if (dependency != null) {
                this.dependencies.add(dependency);
            }
            return this;
        }

        public Builder addDependencies(List<Dependency> values) {
            if (values != null) {
                this.dependencies.addAll(values);
            }
            return this;
        }

        /** 追加一条入口点；相同 key 按声明顺序累积。 */
        public Builder addEntrypoint(String key, String adapter, String target) {
            if (key == null) {
                return this;
            }
            this.entrypoints.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(new Entrypoint(adapter, target));
            return this;
        }

        public Builder addMixinConfig(String config) {
            if (config != null && !config.isEmpty()) {
                this.mixinConfigs.add(config);
            }
            return this;
        }

        public Builder addAccessWidener(String path) {
            if (path != null && !path.isEmpty()) {
                this.accessWideners.add(path);
            }
            return this;
        }

        public UnifiedModDescriptor build() {
            return new UnifiedModDescriptor(this);
        }
    }
}
