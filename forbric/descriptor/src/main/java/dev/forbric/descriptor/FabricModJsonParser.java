package dev.forbric.descriptor;

import dev.forbric.core.MetadataFormat;
import dev.forbric.core.Side;
import dev.forbric.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * {@code fabric.mod.json}（schemaVersion 1）解析器，基于本工程零依赖的 {@link Json}。
 *
 * <p>语义依据是 Fabric Loader 自身的实现
 * （{@code fabric-loader/src/main/java/net/fabricmc/loader/impl/metadata/V1ModMetadataParser.java}）。
 * 本解析器对<b>真实世界形状</b>比官方实现更宽容，但仍然拒绝会产生错误语义的输入：
 *
 * <h2>entrypoints</h2>
 * 官方要求"key → 数组"，元素可以是普通字符串，也可以是语言适配器对象 {@code {adapter, value}}。
 * 本解析器额外接受：
 * <ul>
 *   <li>值为<b>单个字符串</b>（官方会报错，但现实中手写文件常见）→ 归一化为单元素列表</li>
 *   <li>值为<b>单个对象</b> {@code {adapter, value}} → 归一化为单元素列表</li>
 *   <li>值为<b>混合列表</b>（字符串与对象混排，例如 Kotlin 适配器 + 默认适配器）</li>
 * </ul>
 * 三者最终都归一化为 {@link UnifiedModDescriptor.Entrypoint}(adapter, target) 列表；
 * 未声明 adapter 时使用 Fabric 自己的默认值 {@code "default"}。
 *
 * <h2>依赖容器</h2>
 * <ul>
 *   <li>{@code depends}/{@code recommends}/{@code suggests}/{@code conflicts}/{@code breaks}
 *       都是"id → 版本范围"的对象</li>
 *   <li>版本范围可以是字符串、字符串数组（官方允许，语义为"任一匹配"），
 *       或对象 {@code {version, reason}}（{@code discouraged} 条目实测形状）。
 *       数组<b>原样保留</b>在 {@link Dependency#declaredRanges()} 里，不再拼成
 *       {@code "a || b"} 这种 Forbric 私有编码</li>
 * </ul>
 *
 * <h2>其他可选键</h2>
 * <ul>
 *   <li>{@code schemaVersion}：整数；决定"环境禁用的必需依赖"是降级还是硬失败，
 *       因此缺失保持未知而<b>不</b>猜默认值</li>
 *   <li>{@code environment}：{@code *}/{空}/{@code client}/{@code server} →
 *       {@link Side#COMMON}/{@link Side#CLIENT}/{@link Side#DEDICATED_SERVER}</li>
 *   <li>{@code mixins}：字符串、字符串数组、对象数组（元素含 {@code config}），或对象形式</li>
 *   <li>{@code accessWidener}：字符串（也接受字符串数组）</li>
 * </ul>
 * 缺失的可选键一律不报错、不告警（Fabric 里它们本来就是可选的）。
 *
 * <p>解析失败返回 {@link DescriptorLoader.Result}（含 ERROR {@link Problem}），不抛异常。
 */
public final class FabricModJsonParser {

    private FabricModJsonParser() {
    }

    private static final String[] DEPENDENCY_CONTAINERS =
            {"depends", "recommends", "suggests", "conflicts", "breaks"};

    /**
     * 解析一个 {@code fabric.mod.json}。
     *
     * @param text       文件文本（UTF-8 已解码）
     * @param sourcePath 用于问题报告的路径
     */
    public static DescriptorLoader.Result parse(String text, String sourcePath) {
        List<Problem> problems = new ArrayList<>();
        Json.Value root;
        try {
            root = Json.parse(stripBom(text));
        } catch (IllegalArgumentException e) {
            return DescriptorLoader.Result.failure(MetadataFormat.FABRIC_MOD_JSON, sourcePath,
                    Problem.error(sourcePath, 0, "JSON 解析失败: " + e.getMessage()));
        }
        if (!(root instanceof Json.Value.Obj obj)) {
            return DescriptorLoader.Result.failure(MetadataFormat.FABRIC_MOD_JSON, sourcePath,
                    Problem.error(sourcePath, 0,
                            "fabric.mod.json 的根节点必须是 JSON 对象，实际为 " + typeName(root)));
        }

        Optional<String> id = stringMember(obj, "id");
        if (id.isEmpty() || id.get().isBlank()) {
            return DescriptorLoader.Result.failure(MetadataFormat.FABRIC_MOD_JSON, sourcePath,
                    Problem.error(sourcePath, 0, "缺少必填字段 \"id\"（或它不是非空字符串）"));
        }

        UnifiedModDescriptor.Builder builder = UnifiedModDescriptor.builder()
                .format(MetadataFormat.FABRIC_MOD_JSON)
                .sourcePath(sourcePath)
                .modId(id.get());

        if (stringMember(obj, "version").isPresent()) {
            String version = stringMember(obj, "version").orElse("");
            builder.version(version);
            String placeholder = ModMetadataTemplates.placeholderIn(version).orElse("");
            if (!placeholder.isEmpty()) {
                // 这是"按构造不可验证"，不是"版本不匹配"。两者必须分开报告，否则
                // ${version} 这类未展开模板会被误判成真实的版本不符。
                problems.add(Problem.warning(sourcePath, 0,
                        "字段 \"version\" 是未展开的构建占位符 " + placeholder
                                + "：该描述符的版本按构造不可验证（发布形态由构建期插值决定）"));
            }
        } else if (obj.has("version")) {
            problems.add(Problem.error(sourcePath, 0, "字段 \"version\" 必须是字符串"));
        } else {
            problems.add(Problem.warning(sourcePath, 0,
                    "缺少字段 \"version\"（Fabric 视为必填）；描述符中版本为空"));
        }
        builder.schemaVersion(readSchemaVersion(obj, sourcePath, problems));
        builder.displayName(stringMember(obj, "name").orElse(""));

        builder.environment(readEnvironment(obj, sourcePath, problems));
        readDependencies(obj, sourcePath, problems, builder);
        readEntrypoints(obj, sourcePath, problems, builder);
        readMixins(obj, sourcePath, problems, builder);
        readAccessWideners(obj, sourcePath, problems, builder);

        return DescriptorLoader.Result.of(MetadataFormat.FABRIC_MOD_JSON, sourcePath,
                List.of(builder.build()), problems);
    }

    private static Side readEnvironment(Json.Value.Obj obj, String sourcePath, List<Problem> problems) {
        if (!obj.has("environment")) {
            return Side.COMMON;
        }
        Optional<String> raw = stringMember(obj, "environment");
        if (raw.isEmpty()) {
            problems.add(Problem.error(sourcePath, 0, "字段 \"environment\" 必须是字符串"));
            return Side.UNKNOWN;
        }
        String value = raw.get().trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "", "*" -> Side.COMMON;
            case "client" -> Side.CLIENT;
            case "server" -> Side.DEDICATED_SERVER;
            default -> {
                problems.add(Problem.error(sourcePath, 0,
                        "字段 \"environment\" 取值非法: \"" + raw.get() + "\"（合法值：*、client、server）"));
                yield Side.UNKNOWN;
            }
        };
    }

    private static void readDependencies(Json.Value.Obj obj, String sourcePath,
                                         List<Problem> problems, UnifiedModDescriptor.Builder builder) {
        for (String containerKey : DEPENDENCY_CONTAINERS) {
            Optional<Json.Value.Obj> container = obj.object(containerKey);
            if (container.isEmpty()) {
                if (obj.has(containerKey)) {
                    problems.add(Problem.error(sourcePath, 0,
                            "依赖容器 \"" + containerKey + "\" 必须是对象（id → 版本范围）"));
                }
                continue;
            }
            DependencyKind kind = DependencyKind.fromFabricContainerKey(containerKey);
            for (Map.Entry<String, Json.Value> entry : container.get().members().entrySet()) {
                String modId = entry.getKey();
                DependencyValue value = dependencyValue(entry.getValue(), containerKey, modId,
                        sourcePath, problems);
                builder.addDependency(Dependency.fabric(modId, kind, containerKey,
                        value.ranges(), value.reason()));
            }
        }
    }

    /** 一条依赖声明的取值：版本范围析取集合（保序、保留全部元素）与该条目的原因文本。 */
    private record DependencyValue(List<String> ranges, String reason) {
    }

    /**
     * 解析一条依赖的取值。
     *
     * <p>三种真实形状：
     * <ul>
     *   <li>字符串 → 单元素析取集合</li>
     *   <li>字符串数组 → 多元素析取集合，语义是"任一满足即可"（Fabric 原生语义）。
     *       这里保留数组本身而不是把它拼成 {@code "a || b"}：那种编码既不是 Fabric 也不是
     *       Maven 语法，会把 Forbric 的私有约定写进共享模型，还会让下游无法区分
     *       "元数据写的是数组"与"元数据写的是一个含 {@code ||} 的范围"。</li>
     *   <li>对象 {@code {version, reason}} → 版本取自 {@code version}，原因取自 {@code reason}。
     *       实测：c2me 的 {@code discouraged} 条目就是这种形状。</li>
     * </ul>
     */
    private static DependencyValue dependencyValue(Json.Value value, String containerKey, String modId,
                                                   String sourcePath, List<Problem> problems) {
        if (value instanceof Json.Value.Str s) {
            return new DependencyValue(List.of(s.value()), "");
        }
        if (value instanceof Json.Value.Obj o) {
            Optional<String> version = stringMember(o, "version");
            String reason = stringMember(o, "reason").orElse("");
            if (version.isEmpty()) {
                problems.add(Problem.error(sourcePath, 0,
                        "依赖 " + containerKey + "." + modId
                                + " 的对象形式缺少字符串字段 \"version\"（Fabric 只允许 {version, reason}）"));
                return new DependencyValue(List.of(), reason);
            }
            return new DependencyValue(List.of(version.get()), reason);
        }
        if (value instanceof Json.Value.Arr arr) {
            List<String> parts = new ArrayList<>();
            for (Json.Value element : arr.elements()) {
                if (element instanceof Json.Value.Str s) {
                    parts.add(s.value());
                } else {
                    problems.add(Problem.error(sourcePath, 0,
                            "依赖 " + containerKey + "." + modId + " 的版本范围数组只能包含字符串"));
                    return new DependencyValue(List.of(), "");
                }
            }
            return new DependencyValue(List.copyOf(parts), "");
        }
        problems.add(Problem.error(sourcePath, 0,
                "依赖 " + containerKey + "." + modId
                        + " 的版本范围必须是字符串、字符串数组或 {version, reason} 对象"));
        return new DependencyValue(List.of(), "");
    }

    /**
     * 读取顶层 {@code schemaVersion}。
     *
     * <p>Fabric 的 V1 解析器要求它是整数。这里对"声明了但不是整数"报 ERROR 并保留
     * {@code null}（未知），而不是猜一个默认值：schema 版本直接决定"环境禁用的必需依赖
     * 是降级还是硬失败"，猜错会让求解器给出错误结论。
     */
    private static Integer readSchemaVersion(Json.Value.Obj obj, String sourcePath,
                                             List<Problem> problems) {
        if (!obj.has("schemaVersion")) {
            return null;
        }
        Json.Value value = obj.get("schemaVersion");
        if (!(value instanceof Json.Value.Num num)) {
            problems.add(Problem.error(sourcePath, 0,
                    "字段 \"schemaVersion\" 必须是整数，实际为 " + typeName(value)));
            return null;
        }
        long parsed;
        try {
            parsed = num.asLong();
        } catch (NumberFormatException e) {
            problems.add(Problem.error(sourcePath, 0,
                    "字段 \"schemaVersion\" 必须是整数，实际为 " + num.literal()));
            return null;
        }
        if (parsed < 0 || parsed > Integer.MAX_VALUE) {
            problems.add(Problem.error(sourcePath, 0,
                    "字段 \"schemaVersion\" 超出有效范围：" + num.literal()));
            return null;
        }
        return (int) parsed;
    }

    private static void readEntrypoints(Json.Value.Obj obj, String sourcePath,
                                        List<Problem> problems, UnifiedModDescriptor.Builder builder) {
        if (!obj.has("entrypoints")) {
            return;
        }
        Optional<Json.Value.Obj> entrypoints = obj.object("entrypoints");
        if (entrypoints.isEmpty()) {
            problems.add(Problem.error(sourcePath, 0, "字段 \"entrypoints\" 必须是对象（key → 目标列表）"));
            return;
        }
        for (Map.Entry<String, Json.Value> entry : entrypoints.get().members().entrySet()) {
            String key = entry.getKey();
            collectEntrypointValue(key, entry.getValue(), sourcePath, problems, builder);
        }
    }

    /** 归一化 entrypoint 值的三种形状：单字符串、单对象、列表（列表内可混排）。 */
    private static void collectEntrypointValue(String key, Json.Value value, String sourcePath,
                                               List<Problem> problems,
                                               UnifiedModDescriptor.Builder builder) {
        switch (value) {
            case Json.Value.Str s -> builder.addEntrypoint(key, "default", s.value());
            case Json.Value.Obj o -> addEntrypointObject(key, o, sourcePath, problems, builder);
            case Json.Value.Arr arr -> {
                for (Json.Value element : arr.elements()) {
                    switch (element) {
                        case Json.Value.Str s -> builder.addEntrypoint(key, "default", s.value());
                        case Json.Value.Obj o -> addEntrypointObject(key, o, sourcePath, problems, builder);
                        default -> problems.add(Problem.error(sourcePath, 0,
                                "entrypoint \"" + key + "\" 的元素必须是字符串或 {adapter, value} 对象，实际为 "
                                        + typeName(element)));
                    }
                }
            }
            default -> problems.add(Problem.error(sourcePath, 0,
                    "entrypoint \"" + key + "\" 的值必须是字符串、对象或列表，实际为 " + typeName(value)));
        }
    }

    private static void addEntrypointObject(String key, Json.Value.Obj obj, String sourcePath,
                                            List<Problem> problems,
                                            UnifiedModDescriptor.Builder builder) {
        String adapter = stringMember(obj, "adapter").orElse("default");
        Optional<String> target = stringMember(obj, "value");
        if (target.isEmpty()) {
            problems.add(Problem.error(sourcePath, 0,
                    "entrypoint \"" + key + "\" 的对象形式缺少字符串字段 \"value\""));
            return;
        }
        builder.addEntrypoint(key, adapter, target.get());
    }

    private static void readMixins(Json.Value.Obj obj, String sourcePath,
                                   List<Problem> problems, UnifiedModDescriptor.Builder builder) {
        if (!obj.has("mixins")) {
            return;
        }
        collectMixinValue("mixins", obj.get("mixins"), sourcePath, problems, builder);
    }

    private static void collectMixinValue(String where, Json.Value value, String sourcePath,
                                          List<Problem> problems,
                                          UnifiedModDescriptor.Builder builder) {
        switch (value) {
            case Json.Value.Str s -> builder.addMixinConfig(s.value());
            case Json.Value.Arr arr -> {
                for (Json.Value element : arr.elements()) {
                    if (element instanceof Json.Value.Str s) {
                        builder.addMixinConfig(s.value());
                    } else if (element instanceof Json.Value.Obj o) {
                        // Fabric 的元素对象形式：{ config, environment }
                        Optional<String> config = stringMember(o, "config");
                        if (config.isPresent()) {
                            builder.addMixinConfig(config.get());
                        } else {
                            problems.add(Problem.error(sourcePath, 0,
                                    where + " 的数组元素对象缺少字符串字段 \"config\""));
                        }
                    } else {
                        problems.add(Problem.warning(sourcePath, 0,
                                where + " 的数组元素既不是字符串也不是对象，已跳过：" + typeName(element)));
                    }
                }
            }
            case Json.Value.Obj o -> collectMixinObject(where, o, sourcePath, problems, builder);
            default -> problems.add(Problem.error(sourcePath, 0,
                    where + " 的值必须是字符串、对象或列表，实际为 " + typeName(value)));
        }
    }

    /** mixins 的对象形式：优先 {@code config}，否则接受 {@code client}/{@code server}/{@code common}。 */
    private static void collectMixinObject(String where, Json.Value.Obj obj, String sourcePath,
                                           List<Problem> problems,
                                           UnifiedModDescriptor.Builder builder) {
        if (stringMember(obj, "config").isPresent()) {
            builder.addMixinConfig(stringMember(obj, "config").orElse(""));
            return;
        }
        boolean found = false;
        for (String sideKey : new String[]{"client", "server", "common"}) {
            if (obj.has(sideKey)) {
                found = true;
                collectMixinValue(where + "." + sideKey, obj.get(sideKey), sourcePath, problems, builder);
            }
        }
        if (!found) {
            problems.add(Problem.warning(sourcePath, 0,
                    where + " 的对象形式既没有 \"config\" 也没有 client/server/common 键，已忽略"));
        }
    }

    private static void readAccessWideners(Json.Value.Obj obj, String sourcePath,
                                           List<Problem> problems, UnifiedModDescriptor.Builder builder) {
        if (!obj.has("accessWidener")) {
            return;
        }
        Json.Value value = obj.get("accessWidener");
        if (value instanceof Json.Value.Str s) {
            builder.addAccessWidener(s.value());
            return;
        }
        if (value instanceof Json.Value.Arr arr) {
            for (Json.Value element : arr.elements()) {
                if (element instanceof Json.Value.Str s) {
                    builder.addAccessWidener(s.value());
                } else {
                    problems.add(Problem.error(sourcePath, 0,
                            "accessWidener 数组元素必须是字符串，实际为 " + typeName(element)));
                }
            }
            return;
        }
        problems.add(Problem.error(sourcePath, 0,
                "字段 \"accessWidener\" 必须是字符串，实际为 " + typeName(value)));
    }

    // ------------------------------------------------------------------ 工具

    private static Optional<String> stringMember(Json.Value.Obj obj, String key) {
        return obj.get(key) instanceof Json.Value.Str s ? Optional.of(s.value()) : Optional.empty();
    }

    static String stripBom(String text) {
        if (text == null) {
            return "";
        }
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    static String typeName(Json.Value value) {
        return value == null ? "null" : switch (value) {
            case Json.Value.Obj ignored -> "对象";
            case Json.Value.Arr ignored -> "数组";
            case Json.Value.Str ignored -> "字符串";
            case Json.Value.Num ignored -> "数值";
            case Json.Value.Bool ignored -> "布尔";
            case Json.Value.Null ignored -> "null";
        };
    }
}
