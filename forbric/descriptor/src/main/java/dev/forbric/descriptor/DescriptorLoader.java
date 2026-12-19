package dev.forbric.descriptor;

import dev.forbric.core.MetadataFormat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 元数据入口：按文件路径识别格式并分派到对应解析器。
 *
 * <p>识别规则是<b>路径式</b>的，不看框架名或目录名：
 * <ul>
 *   <li>文件名为 {@code fabric.mod.json} → {@link MetadataFormat#FABRIC_MOD_JSON}</li>
 *   <li>文件名为 {@code mods.toml} 或 {@code neoforge.mods.toml} → {@link MetadataFormat#MODS_TOML}</li>
 *   <li>其他 → {@link MetadataFormat#NONE}（调用方应跳过）</li>
 * </ul>
 * 之所以不要求 {@code META-INF/} 前缀：NeoForge 仓库里存在
 * {@code neoforge/src/main/templates/neoforge.mods.toml} 这类模板文件，
 * 它不在 {@code META-INF} 下但确实是真实的元数据来源。
 *
 * <p><b>绝不抛异常</b>：解析失败一律变成 {@link Problem}（严重度 {@link Problem.Severity#ERROR}），
 * 从而让 {@link ModMetadataScanner} 能对整棵树给出结论。
 */
public final class DescriptorLoader {

    private DescriptorLoader() {
    }

    /**
     * 按路径识别元数据格式。
     *
     * @param path 文件路径（任意分隔符；大小写不敏感的文件名比较）
     * @return 识别到的格式，无法识别时为 {@link MetadataFormat#NONE}
     */
    public static MetadataFormat detectFormat(String path) {
        if (path == null) {
            return MetadataFormat.NONE;
        }
        String normalized = path.replace('\\', '/');
        String name = normalized.substring(normalized.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return switch (name) {
            case "fabric.mod.json" -> MetadataFormat.FABRIC_MOD_JSON;
            case "mods.toml", "neoforge.mods.toml" -> MetadataFormat.MODS_TOML;
            default -> MetadataFormat.NONE;
        };
    }

    /** 是否为受支持的元数据文件（用于目录遍历）。 */
    public static boolean isMetadataFile(String path) {
        return detectFormat(path) != MetadataFormat.NONE;
    }

    /** 读取并解析，不做路径相对化。 */
    public static Result load(Path file) {
        return load(file, null);
    }

    /**
     * 读取并解析一个元数据文件。
     *
     * @param file          元数据文件
     * @param workspaceRoot 用于生成工作区相对路径的根目录；为 null 或不是其祖先时使用绝对路径
     */
    public static Result load(Path file, Path workspaceRoot) {
        String display = relativize(file, workspaceRoot);
        MetadataFormat format = detectFormat(file.toString());
        if (format == MetadataFormat.NONE) {
            return Result.failure(format, display,
                    Problem.error(display, 0, "无法从文件名/路径识别元数据格式（非 fabric.mod.json / mods.toml / neoforge.mods.toml）"));
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Result.failure(format, display,
                    Problem.error(display, 0, "读取文件失败: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        } catch (UncheckedIOException e) {
            return Result.failure(format, display,
                    Problem.error(display, 0, "读取文件失败: " + e.getMessage()));
        }
        return parseText(format, text, display);
    }

    /**
     * 解析已知格式的文本（不读文件）。供内联样例、内存中的嵌套 jar 元数据等使用。
     *
     * @param format     目标格式
     * @param text       文件文本
     * @param sourcePath 用于问题报告的路径
     */
    public static Result parseText(MetadataFormat format, String text, String sourcePath) {
        if (format == null) {
            return Result.failure(MetadataFormat.NONE, sourcePath,
                    Problem.error(sourcePath, 0, "格式为 null"));
        }
        return switch (format) {
            case FABRIC_MOD_JSON -> FabricModJsonParser.parse(text, sourcePath);
            case MODS_TOML -> ModsTomlParser.parse(text, sourcePath);
            default -> Result.failure(format, sourcePath,
                    Problem.error(sourcePath, 0, "格式 " + format + " 没有对应的解析器"));
        };
    }

    /** 生成 {@code /} 分隔的相对路径；无法相对化时返回原路径文本。 */
    public static String relativize(Path file, Path workspaceRoot) {
        Path absolute = file.toAbsolutePath().normalize();
        if (workspaceRoot != null) {
            Path root = workspaceRoot.toAbsolutePath().normalize();
            try {
                if (absolute.startsWith(root)) {
                    return root.relativize(absolute).toString().replace('\\', '/');
                }
            } catch (IllegalArgumentException e) {
                // 不同根（不同盘符）：退回绝对路径
            }
        }
        return absolute.toString().replace('\\', '/');
    }

    /**
     * 一次加载的结果：描述符（可能多个，因为一个 {@code mods.toml} 可声明多个模组）
     * 加上全部问题。解析失败时 {@link #descriptors()} 为空、{@link #problems()} 含 ERROR。
     */
    public static final class Result {

        private final MetadataFormat format;
        private final String sourcePath;
        private final List<UnifiedModDescriptor> descriptors;
        private final List<Problem> problems;

        private Result(MetadataFormat format, String sourcePath,
                       List<UnifiedModDescriptor> descriptors, List<Problem> problems) {
            this.format = format == null ? MetadataFormat.NONE : format;
            this.sourcePath = sourcePath == null ? "" : sourcePath;
            this.descriptors = List.copyOf(descriptors);
            this.problems = List.copyOf(problems);
        }

        public static Result of(MetadataFormat format, String sourcePath,
                                List<UnifiedModDescriptor> descriptors, List<Problem> problems) {
            return new Result(format, sourcePath, descriptors, problems);
        }

        public static Result failure(MetadataFormat format, String sourcePath, Problem problem) {
            List<Problem> problems = new ArrayList<>();
            problems.add(problem);
            return new Result(format, sourcePath, List.of(), problems);
        }

        public MetadataFormat format() {
            return format;
        }

        public String sourcePath() {
            return sourcePath;
        }

        /** 本文件声明的全部模组描述符（可能为空）。 */
        public List<UnifiedModDescriptor> descriptors() {
            return descriptors;
        }

        /** 主描述符：文件中的第一个 {@code [[mods]]}；没有则为空。 */
        public Optional<UnifiedModDescriptor> descriptor() {
            return descriptors.isEmpty() ? Optional.empty() : Optional.of(descriptors.get(0));
        }

        public List<Problem> problems() {
            return problems;
        }

        public List<Problem> errors() {
            List<Problem> out = new ArrayList<>();
            for (Problem problem : problems) {
                if (problem.isError()) {
                    out.add(problem);
                }
            }
            return List.copyOf(out);
        }

        public List<Problem> warnings() {
            List<Problem> out = new ArrayList<>();
            for (Problem problem : problems) {
                if (!problem.isError()) {
                    out.add(problem);
                }
            }
            return List.copyOf(out);
        }

        /** 无 ERROR 问题（允许只有 WARNING）。 */
        public boolean ok() {
            for (Problem problem : problems) {
                if (problem.isError()) {
                    return false;
                }
            }
            return true;
        }

        public int errorCount() {
            return errors().size();
        }

        @Override
        public String toString() {
            return "Result{" + sourcePath + " format=" + format
                    + " descriptors=" + descriptors.size() + " errors=" + errorCount()
                    + " warnings=" + warnings().size() + "}";
        }
    }
}
