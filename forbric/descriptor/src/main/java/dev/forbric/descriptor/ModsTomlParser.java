package dev.forbric.descriptor;

import dev.forbric.core.MetadataFormat;
import dev.forbric.core.Side;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code mods.toml} / {@code neoforge.mods.toml} 解析器，建立在 {@link TomlSubsetParser} 的有界子集之上。
 *
 * <p>与 {@code fabric.mod.json} 的关键结构差异（决定了本模块为什么必须返回<b>列表</b>）：
 * 一个 FML 元数据文件可以声明<b>多个模组</b>：{@code [[mods]]} 可以重复出现，
 * 每个块一个 {@code modId}。工作区里的 {@code forge/src/test_old/resources/META-INF/mods.toml}
 * 就声明了上百个模组。因此这里的返回值是 {@code List<UnifiedModDescriptor>}。
 *
 * <h2>读取的字段</h2>
 * <ul>
 *   <li>{@code [[mods]]} → {@code modId}、{@code version}、{@code displayName}</li>
 *   <li>{@code [[dependencies.<modid>]]} → {@code modId}、{@code type}（或遗留的 {@code mandatory}）、
 *       {@code versionRange}、{@code ordering}、{@code side}、{@code reason}</li>
 *   <li>{@code [[mixins]]} → {@code config}</li>
 *   <li>{@code [[accessTransformers]]} → {@code file}（FML 的 AT 文件；统一模型里与 Fabric 的
 *       access widener 同属"类变换声明"这一维，但格式不同，来源键名不丢）</li>
 *   <li>顶层 {@code clientSideOnly=} → 端约束</li>
 * </ul>
 *
 * <h2>诚实处理没有 {@code [[mods]]} 的文件</h2>
 * 有真实文件只有 {@code clientSideOnly=true}，或只有 {@code [[dependencies.x]]} 而没有 {@code [[mods]]}：
 * <ul>
 *   <li>只有依赖而无所属模组时，用依赖表名推出模组 id（这是文件里唯一能证实其身份的线索），
 *       并给出 WARNING 说明该 id 是推断的；</li>
 *   <li>完全没有模组 id 线索时，描述符列表为空并给出 WARNING —— 而不是编造一个空 id 的描述符。</li>
 * </ul>
 *
 * <p>TOML 层面的解析失败（含"子集不支持的构造"）返回 {@link DescriptorLoader.Result} 中的
 * ERROR {@link Problem}，消息带文件、行号与构造名，绝不返回部分解析结果。
 */
public final class ModsTomlParser {

    private ModsTomlParser() {
    }

    /**
     * 解析一个 {@code mods.toml} / {@code neoforge.mods.toml}。
     *
     * @param text       文件文本（UTF-8 已解码）
     * @param sourcePath 用于问题报告的路径
     */
    public static DescriptorLoader.Result parse(String text, String sourcePath) {
        MetadataFormat format = MetadataFormat.MODS_TOML;
        TomlValue.Table root;
        try {
            root = TomlSubsetParser.parse(text, sourcePath);
        } catch (TomlParseException e) {
            return DescriptorLoader.Result.failure(format, sourcePath,
                    Problem.error(sourcePath, e.line(), e.detail()));
        } catch (DescriptorParseException e) {
            return DescriptorLoader.Result.failure(format, sourcePath,
                    Problem.error(sourcePath, e.line(), e.detail()));
        }

        List<Problem> problems = new ArrayList<>();
        Side fileSide = root.bool("clientSideOnly").orElse(false) ? Side.CLIENT : Side.COMMON;

        List<String> mixinConfigs = new ArrayList<>();
        for (TomlValue.Table table : root.arrayTables("mixins")) {
            Optional<String> config = table.string("config");
            if (config.isEmpty()) {
                problems.add(Problem.warning(sourcePath, 0, "[[mixins]] 条目缺少字符串字段 \"config\"，已跳过"));
            } else {
                mixinConfigs.add(config.get());
            }
        }

        List<String> accessTransformers = new ArrayList<>();
        for (TomlValue.Table table : root.arrayTables("accessTransformers")) {
            Optional<String> file = table.string("file");
            if (file.isEmpty()) {
                problems.add(Problem.warning(sourcePath, 0,
                        "[[accessTransformers]] 条目缺少字符串字段 \"file\"，已跳过"));
            } else {
                accessTransformers.add(file.get());
            }
        }

        // modId -> 该模组声明的依赖表
        Map<String, List<TomlValue.Table>> declaredDependencies = new LinkedHashMap<>();
        if (root.has("dependencies")) {
            Optional<TomlValue.Table> dependencies = root.table("dependencies");
            if (dependencies.isEmpty()) {
                problems.add(Problem.error(sourcePath, 0,
                        "顶层 \"dependencies\" 必须是表（形如 [[dependencies.<modid>]]）"));
            } else {
                for (Map.Entry<String, TomlValue> entry : dependencies.get().entries().entrySet()) {
                    List<TomlValue.Table> tables = dependencies.get().arrayTables(entry.getKey());
                    if (tables.isEmpty()) {
                        problems.add(Problem.warning(sourcePath, 0,
                                "\"dependencies." + entry.getKey() + "\" 不是数组表，已忽略"));
                        continue;
                    }
                    declaredDependencies.put(entry.getKey(), tables);
                }
            }
        }

        List<UnifiedModDescriptor> descriptors = new ArrayList<>();
        Set<String> declaredIds = new LinkedHashSet<>();
        for (TomlValue.Table mod : root.arrayTables("mods")) {
            String modId = mod.string("modId").orElse("");
            if (modId.isBlank()) {
                problems.add(Problem.warning(sourcePath, 0,
                        "[[mods]] 条目缺少非空字符串字段 \"modId\"；该块无法归属到任何模组，已跳过"));
                continue;
            }
            declaredIds.add(modId);
            UnifiedModDescriptor.Builder builder = UnifiedModDescriptor.builder()
                    .format(format)
                    .sourcePath(sourcePath)
                    .modId(modId)
                    .version(mod.string("version").orElse(""))
                    .displayName(mod.string("displayName").orElse(""))
                    .environment(fileSide);
            for (String config : mixinConfigs) {
                builder.addMixinConfig(config);
            }
            for (String file : accessTransformers) {
                builder.addAccessWidener(file);
            }
            builder.addDependencies(dependenciesFor(modId, declaredDependencies, sourcePath, problems));
            descriptors.add(builder.build());
        }

        // 有依赖表但没有对应 [[mods]]：模组 id 只能从依赖表名推断。
        for (Map.Entry<String, List<TomlValue.Table>> entry : declaredDependencies.entrySet()) {
            if (declaredIds.contains(entry.getKey())) {
                continue;
            }
            problems.add(Problem.warning(sourcePath, 0,
                    "[[dependencies." + entry.getKey() + "]] 存在但没有对应的 [[mods]] 条目；"
                            + "模组 id 由依赖表名推断"));
            UnifiedModDescriptor.Builder builder = UnifiedModDescriptor.builder()
                    .format(format)
                    .sourcePath(sourcePath)
                    .modId(entry.getKey())
                    .environment(fileSide);
            for (String config : mixinConfigs) {
                builder.addMixinConfig(config);
            }
            for (String file : accessTransformers) {
                builder.addAccessWidener(file);
            }
            builder.addDependencies(dependenciesFor(entry.getKey(), declaredDependencies, sourcePath, problems));
            descriptors.add(builder.build());
        }

        if (descriptors.isEmpty()) {
            problems.add(Problem.warning(sourcePath, 0,
                    "文件中既没有 [[mods]] 也没有 [[dependencies.<modid>]]：无法确定声明的模组 id"
                            + "（可能只是构建期开关，例如 clientSideOnly）"));
        }

        return DescriptorLoader.Result.of(format, sourcePath, descriptors, problems);
    }

    private static List<Dependency> dependenciesFor(String modId,
                                                    Map<String, List<TomlValue.Table>> declared,
                                                    String sourcePath,
                                                    List<Problem> problems) {
        List<Dependency> out = new ArrayList<>();
        for (TomlValue.Table table : declared.getOrDefault(modId, List.of())) {
            Optional<String> dependencyId = table.string("modId");
            if (dependencyId.isEmpty() || dependencyId.get().isBlank()) {
                problems.add(Problem.warning(sourcePath, 0,
                        "[[dependencies." + modId + "]] 条目缺少非空字符串字段 \"modId\"，已跳过"));
                continue;
            }
            DependencyKind kind;
            String declaredAs;
            Optional<String> type = table.string("type");
            if (type.isPresent()) {
                kind = DependencyKind.fromTomlType(type.get());
                declaredAs = type.get();
                if (kind == DependencyKind.UNKNOWN) {
                    problems.add(Problem.warning(sourcePath, 0,
                            "[[dependencies." + modId + "]] 的 type=\"" + type.get()
                                    + "\" 无法识别（合法值：required/optional/incompatible/discouraged）"));
                }
            } else if (table.bool("mandatory").isPresent()) {
                boolean mandatory = table.bool("mandatory").orElse(true);
                kind = DependencyKind.fromLegacyMandatory(mandatory);
                declaredAs = "mandatory";
            } else {
                // FML 历史默认：没有 type 也没有 mandatory 时按 required 处理是危险的猜测，
                // 因此标为 UNKNOWN 并明确报告。
                kind = DependencyKind.UNKNOWN;
                declaredAs = "";
                problems.add(Problem.warning(sourcePath, 0,
                        "[[dependencies." + modId + "]] 的 " + dependencyId.get()
                                + " 既没有 type 也没有 mandatory，依赖种类未知"));
            }
            String orderingRaw = table.string("ordering").orElse("");
            OrderingHint ordering = table.string("ordering").isPresent()
                    ? OrderingHint.parse(orderingRaw)
                    : OrderingHint.NONE;
            if (ordering == OrderingHint.UNKNOWN) {
                problems.add(Problem.warning(sourcePath, 0,
                        "[[dependencies." + modId + "]] 的 ordering=\"" + orderingRaw
                                + "\" 无法识别（合法值：NONE/BEFORE/AFTER）"));
            }
            Side side = table.string("side").isPresent()
                    ? OrderingHint.sideFromToml(table.string("side").orElse(""))
                    : Side.UNKNOWN;
            // reason 是 FML 元数据里真实存在的诊断信息（ModVersion.getReason()），
            // 丢掉它会让 discouraged/required 的说明变成不可读的裸 modid。
            String reason = table.string("reason").orElse("");
            String versionRange = table.string("versionRange").orElse("");
            List<String> ranges = versionRange.isEmpty() ? List.of() : List.of(versionRange);
            out.add(new Dependency(dependencyId.get(), kind, declaredAs, versionRange,
                    ordering, side, ranges, reason));
        }
        return out;
    }
}
