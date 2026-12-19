package dev.forbric.indexer;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.forbric.core.MetadataFormat;

/**
 * 从源码树中实际存在的文件推断元数据承载格式。
 *
 * <p>这是静态扫描少数几个可以“证明”的字段之一：{@code mods.toml} 存在就说明该
 * artifact 用 TOML 声明模组，{@code fabric.mod.json} 存在就说明用 JSON。
 * 唯一要避免的是“按框架猜”——所以这里只认文件，不认 {@link dev.forbric.core.Framework}。
 *
 * <p><b>探测必须遍历整棵树，而不是只看 {@code *.java}。</b>元数据文件是
 * {@code src/main/resources} 下的 {@code META-INF/mods.toml} 或 {@code fabric.mod.json}，
 * 它们永远不会出现在 Java 源文件列表里；早期版本把源文件列表喂给探测器，
 * 结果 {@code metadataFormat} 恒为 {@code NONE}，是一条静默失真的错误结论。
 */
public final class MetadataProbe {

    /** 探测结果。 */
    public record Result(MetadataFormat format, List<String> facts) {

        public Result {
            facts = List.copyOf(facts);
        }
    }

    /**
     * 需要识别的元数据文件（相对路径片段，小写比较）。
     *
     * <p>用 {@link LinkedHashMap} 固定优先级：{@code META-INF/mods.toml} 先于
     * {@code fabric.mod.json}。当同一棵树里同时存在两者时，按这个顺序取第一个，
     * 而不是取决于文件系统遍历顺序——否则同一输入可能产出不同结论。
     */
    private static final Map<String, MetadataFormat> MARKERS = new LinkedHashMap<>();

    static {
        MARKERS.put("meta-inf/mods.toml", MetadataFormat.MODS_TOML);
        MARKERS.put("meta-inf/neoforge.mods.toml", MetadataFormat.MODS_TOML);
        MARKERS.put("fabric.mod.json", MetadataFormat.FABRIC_MOD_JSON);
        MARKERS.put("meta-inf/services/", MetadataFormat.SERVICE_FILE);
    }

    /** 遍历时跳过的目录：不能让构建产物里的陈旧元数据冒充源码元数据。 */
    private static final List<String> SKIPPED_DIRECTORIES = List.of(
            ".git", ".gradle", ".idea", "build", "out", "bin", "node_modules", ".dsh");

    /** 单次元数据遍历最多访问的目录层级，防御性上限。 */
    private static final int MAX_DEPTH = 24;

    private MetadataProbe() {
    }

    /**
     * 遍历 {@code root} 下的真实文件并判定元数据格式。
     *
     * @param root      源码根
     * @param workspace 证据路径基准目录
     */
    public static Result probeTree(Path root, Path workspace) {
        List<String> relativePaths = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    if (!dir.equals(root) && SKIPPED_DIRECTORIES.contains(
                            dir.getFileName().toString().toLowerCase(Locale.ROOT))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (root.relativize(dir).getNameCount() > MAX_DEPTH) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    Path absolute = file.toAbsolutePath().normalize();
                    Path relative;
                    try {
                        relative = workspace.relativize(absolute);
                    } catch (IllegalArgumentException outsideWorkspace) {
                        relative = root.relativize(absolute);
                    }
                    relativePaths.add(relative.toString().replace('\\', '/'));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException failure) {
            // 元数据探测失败不应让整次扫描失败：记录“未发现”并继续。
            return new Result(MetadataFormat.NONE, List.of());
        }
        return probe(relativePaths);
    }

    /**
     * 判定元数据格式。
     *
     * <p>当同一棵树里同时存在多种承载方式时，按 {@link #MARKERS} 的声明顺序取优先级
     * 最高的一种，并在 {@code facts} 里保留全部命中路径，避免“只报告一种”掩盖真实情况。
     */
    public static Result probe(List<String> relativePaths) {
        List<String> facts = new ArrayList<>();
        MetadataFormat chosen = MetadataFormat.NONE;
        int chosenPrecedence = Integer.MAX_VALUE;
        for (String relative : relativePaths) {
            String lower = relative.toLowerCase(Locale.ROOT);
            int precedence = 0;
            for (Map.Entry<String, MetadataFormat> marker : MARKERS.entrySet()) {
                if (lower.endsWith(marker.getKey())) {
                    facts.add(relative);
                    if (precedence < chosenPrecedence) {
                        chosen = marker.getValue();
                        chosenPrecedence = precedence;
                    }
                }
                precedence++;
            }
        }
        return new Result(chosen, facts);
    }

    /**
     * 当源码树本身没有任何元数据文件时的兜底说明。
     *
     * <p>{@code fml-11.0.16-src} 是 sources jar 解包结果，不含 {@code META-INF}，
     * 因此只能记为 {@code NONE} 而不是猜成 {@code MODS_TOML}。
     */
    public static String absenceNote() {
        return "no metadata file found in scanned tree; format recorded as NONE";
    }
}
