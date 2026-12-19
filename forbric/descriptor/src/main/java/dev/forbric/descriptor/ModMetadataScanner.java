package dev.forbric.descriptor;

import dev.forbric.core.MetadataFormat;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 批量扫描：遍历一棵目录树，找出全部元数据文件并产出描述符与问题。
 *
 * <p>刻意跳过构建/产物目录（{@link #EXCLUDED_DIRECTORIES}）。原因不是性能，而是<b>正确性</b>：
 * 本工作区里 {@code E:\forbric\forbric\build\...} 保存着上一轮编译的 class 与中间产物，
 * 若不排除，陈旧副本会冒充源码元数据，让"发现阶段"的计数与结论失真。
 *
 * <p>扫描<b>永不因单个文件失败而中止</b>：每个文件的解析失败都会变成该文件的
 * {@link Problem.Severity#ERROR}，其余文件照常解析。目录访问失败同样只记录问题。
 */
public final class ModMetadataScanner {

    /** 遍历时整棵跳过的目录名（大小写不敏感）。 */
    public static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            ".git", ".gradle", ".idea", ".settings", ".svn", ".hg", ".vscode",
            "build", "out", "bin", "target", "classes", "node_modules", "run");

    private ModMetadataScanner() {
    }

    /** 扫描根目录。 */
    public static Scan scan(Path root) {
        return scan(root, false);
    }

    /**
     * 扫描根目录。
     *
     * @param root     目录树根
     * @param verbose  为 true 时把每个文件的结果打印到 stdout（批量诊断用）
     */
    public static Scan scan(Path root, boolean verbose) {
        List<DescriptorLoader.Result> results = new ArrayList<>();
        List<Problem> walkProblems = new ArrayList<>();
        if (root == null || !Files.isDirectory(root)) {
            walkProblems.add(Problem.error(String.valueOf(root), 0, "扫描根目录不存在或不是目录"));
            return new Scan(List.of(), walkProblems, verbose);
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && isExcludedDirectory(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName() == null ? "" : file.getFileName().toString();
                    if (DescriptorLoader.isMetadataFile(name)) {
                        DescriptorLoader.Result result = DescriptorLoader.load(file, root);
                        results.add(result);
                        if (verbose) {
                            System.out.println("  " + result);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    walkProblems.add(Problem.warning(
                            DescriptorLoader.relativize(file, root), 0,
                            "无法访问文件: " + exc.getClass().getSimpleName() + ": " + exc.getMessage()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (exc != null) {
                        walkProblems.add(Problem.warning(
                                DescriptorLoader.relativize(dir, root), 0,
                                "遍历目录失败: " + exc.getMessage()));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            walkProblems.add(Problem.error(DescriptorLoader.relativize(root, root), 0,
                    "遍历失败: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        results.sort(Comparator.comparing(DescriptorLoader.Result::sourcePath));
        return new Scan(results, walkProblems, verbose);
    }

    /** 该目录名是否属于排除集合。 */
    public static boolean isExcludedDirectory(Path dir) {
        Path name = dir.getFileName();
        if (name == null) {
            return false;
        }
        return EXCLUDED_DIRECTORIES.contains(name.toString().toLowerCase(Locale.ROOT));
    }

    /** 扫描结果。 */
    public static final class Scan {

        private final List<DescriptorLoader.Result> results;
        private final List<Problem> walkProblems;
        private final boolean verbose;

        private Scan(List<DescriptorLoader.Result> results, List<Problem> walkProblems, boolean verbose) {
            this.results = List.copyOf(results);
            this.walkProblems = List.copyOf(walkProblems);
            this.verbose = verbose;
        }

        /** 每个被识别的元数据文件一条结果，按 sourcePath 排序。 */
        public List<DescriptorLoader.Result> results() {
            return results;
        }

        /** 遍历本身产生的问题（与文件解析无关）。 */
        public List<Problem> walkProblems() {
            return walkProblems;
        }

        /** 全部描述符（一个文件可能贡献多个）。 */
        public List<UnifiedModDescriptor> descriptors() {
            List<UnifiedModDescriptor> out = new ArrayList<>();
            for (DescriptorLoader.Result result : results) {
                out.addAll(result.descriptors());
            }
            return List.copyOf(out);
        }

        /** 全部问题：遍历问题 + 每个文件的解析问题。 */
        public List<Problem> problems() {
            List<Problem> out = new ArrayList<>(walkProblems);
            for (DescriptorLoader.Result result : results) {
                out.addAll(result.problems());
            }
            return List.copyOf(out);
        }

        public List<Problem> errors() {
            List<Problem> out = new ArrayList<>();
            for (Problem problem : problems()) {
                if (problem.isError()) {
                    out.add(problem);
                }
            }
            return List.copyOf(out);
        }

        public List<Problem> warnings() {
            List<Problem> out = new ArrayList<>();
            for (Problem problem : problems()) {
                if (!problem.isError()) {
                    out.add(problem);
                }
            }
            return List.copyOf(out);
        }

        /** 各格式被识别到的文件数。 */
        public Map<MetadataFormat, Integer> fileCountsByFormat() {
            Map<MetadataFormat, Integer> counts = new LinkedHashMap<>();
            for (DescriptorLoader.Result result : results) {
                counts.merge(result.format(), 1, Integer::sum);
            }
            return Map.copyOf(counts);
        }

        public int fileCount(MetadataFormat format) {
            return fileCountsByFormat().getOrDefault(format, 0);
        }

        /** 至少产出一个描述符的文件数。 */
        public int filesWithDescriptors() {
            int n = 0;
            for (DescriptorLoader.Result result : results) {
                if (!result.descriptors().isEmpty()) {
                    n++;
                }
            }
            return n;
        }

        /** 存在 ERROR 的文件数。 */
        public int failedFileCount() {
            int n = 0;
            for (DescriptorLoader.Result result : results) {
                if (!result.ok()) {
                    n++;
                }
            }
            return n;
        }

        /** 所有格式的全部模组 id（去重，保持出现顺序）。 */
        public Set<String> modIds() {
            Set<String> ids = new LinkedHashSet<>();
            for (UnifiedModDescriptor descriptor : descriptors()) {
                if (!descriptor.modId().isEmpty()) {
                    ids.add(descriptor.modId());
                }
            }
            return Set.copyOf(ids);
        }

        public boolean isVerbose() {
            return verbose;
        }

        /** 人类可读的汇总，供自检与 CLI 直接打印。 */
        public String summary() {
            return "files=" + results.size()
                    + " fabric.mod.json=" + fileCount(MetadataFormat.FABRIC_MOD_JSON)
                    + " mods.toml=" + fileCount(MetadataFormat.MODS_TOML)
                    + " descriptors=" + descriptors().size()
                    + " filesWithDescriptors=" + filesWithDescriptors()
                    + " errors=" + errors().size()
                    + " warnings=" + warnings().size()
                    + " distinctModIds=" + modIds().size();
        }

        @Override
        public String toString() {
            return "Scan{" + summary() + "}";
        }
    }
}
