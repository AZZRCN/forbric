package dev.forbric.dependency;

import dev.forbric.core.Framework;
import dev.forbric.core.MetadataFormat;
import dev.forbric.core.Side;
import dev.forbric.descriptor.DescriptorLoader;
import dev.forbric.descriptor.ModMetadataScanner;
import dev.forbric.descriptor.UnifiedModDescriptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * P04 命令行入口：扫描元数据 → 依赖求解 → 打印有序模组列表与问题。
 *
 * <p>退出码约定（与 {@code records.RecordsCli} 一致）：
 * <ul>
 *   <li>{@code 0} 求解通过（无 ERROR）；</li>
 *   <li>{@code 1} 数据问题：存在 ERROR（缺必需依赖、版本不符、重复 id、依赖环、范围无法解析、
 *       元数据解析失败等）；</li>
 *   <li>{@code 2} 用法问题：未知子命令、缺少参数、未知选项。</li>
 * </ul>
 *
 * <p>全部逻辑在 {@link #run(String[])}，{@link #main} 只把返回值转成退出码，
 * 因此自检可以在同一个 JVM 内直接断言退出码。
 *
 * <p>用法：
 * <pre>
 * resolve &lt;path...&gt; [--framework &lt;F&gt;] [--side &lt;S&gt;] [--provided &lt;ids&gt;]
 * check   &lt;path...&gt; [--framework &lt;F&gt;] [--side &lt;S&gt;] [--provided &lt;ids&gt;]
 * </pre>
 *
 * <p>{@code --framework} 省略时按每个文件的元数据格式推断
 * （{@code fabric.mod.json} → FABRIC_LOADER，{@code mods.toml}/{@code neoforge.mods.toml} → NEOFORGE），
 * 并**分组求解**：不同框架的范围语法不等价，混在一起求解会产生错误结论。
 */
public final class DependencyCli {

    /** 成功。 */
    public static final int EXIT_OK = 0;
    /** 数据问题（存在 ERROR）。 */
    public static final int EXIT_DATA_PROBLEM = 1;
    /** 用法问题。 */
    public static final int EXIT_USAGE = 2;

    /** 默认目标端：专用服务端（与探针/平台的实跑目标一致），求解输出里始终显式打印。 */
    public static final Side DEFAULT_SIDE = Side.DEDICATED_SERVER;

    private static final List<Framework> GROUP_ORDER = List.of(
            Framework.FORGE, Framework.NEOFORGE, Framework.FABRIC_LOADER,
            Framework.FABRIC_API, Framework.SHARED);

    private DependencyCli() {
    }

    /** 进程入口；这是本模块唯一允许调用 {@link System#exit} 的地方。 */
    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** 可测试的入口：返回退出码而不结束 JVM。 */
    public static int run(String[] args) {
        if (args == null || args.length == 0) {
            System.out.println("error: missing command");
            printUsage();
            return EXIT_USAGE;
        }
        String command = args[0];
        if ("-h".equals(command) || "--help".equals(command) || "help".equals(command)) {
            printUsage();
            return EXIT_OK;
        }

        List<String> positional = new ArrayList<>();
        Framework framework = null;
        Side side = DEFAULT_SIDE;
        Set<String> provided = new LinkedHashSet<>();

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--framework" -> {
                    if (i + 1 >= args.length) {
                        return usageError("--framework requires a value");
                    }
                    String raw = args[++i];
                    Framework parsed = parseFramework(raw);
                    if (parsed == null && !"auto".equalsIgnoreCase(raw)) {
                        return usageError("unknown framework '" + raw
                                + "' (expected forge|neoforge|fabric-loader|fabric-api|shared|auto)");
                    }
                    framework = parsed;
                }
                case "--side" -> {
                    if (i + 1 >= args.length) {
                        return usageError("--side requires a value");
                    }
                    String raw = args[++i];
                    Side parsed = parseSide(raw);
                    if (parsed == null) {
                        return usageError("unknown side '" + raw
                                + "' (expected client|server|dedicated-server|integrated-server|common|any|unknown)");
                    }
                    side = parsed;
                }
                case "--provided" -> {
                    if (i + 1 >= args.length) {
                        return usageError("--provided requires a comma-separated id list");
                    }
                    for (String id : args[++i].split("[,;]")) {
                        String trimmed = id.trim();
                        if (!trimmed.isEmpty()) {
                            provided.add(trimmed);
                        }
                    }
                }
                default -> {
                    if (arg.startsWith("--")) {
                        return usageError("unknown option '" + arg + "'");
                    }
                    positional.add(arg);
                }
            }
        }
        if (!"resolve".equals(command) && !"check".equals(command)) {
            System.out.println("error: unknown command '" + command + "'");
            printUsage();
            return EXIT_USAGE;
        }
        if (positional.isEmpty()) {
            return usageError(command + " requires at least one <path>");
        }

        ScanReport scan = scanPaths(positional);
        Map<Framework, List<UnifiedModDescriptor>> groups = groupByFramework(scan.descriptors, framework);

        List<ResolutionResult> results = new ArrayList<>();
        for (Framework group : GROUP_ORDER) {
            List<UnifiedModDescriptor> mods = groups.get(group);
            if (mods == null || mods.isEmpty()) {
                continue;
            }
            results.add(ModResolver.resolve(mods, group, side, provided));
        }

        int errors = 0;
        for (Problem problem : scan.problems) {
            if (problem.isError()) {
                errors++;
            }
        }
        for (ResolutionResult result : results) {
            errors += result.count(Severity.ERROR);
        }

        if ("check".equals(command)) {
            int included = 0;
            int warnings = scan.problems.size();
            int infos = 0;
            for (ResolutionResult result : results) {
                included += result.includedCount();
                warnings += result.count(Severity.WARN);
                infos += result.count(Severity.INFO);
            }
            boolean pass = errors == 0;
            System.out.println((pass ? "CHECK PASS" : "CHECK FAIL")
                    + ": mods=" + scan.descriptors.size()
                    + " included=" + included
                    + " groups=" + results.size()
                    + " side=" + side
                    + " errors=" + errors
                    + " warnings=" + warnings
                    + " infos=" + infos);
            return pass ? EXIT_OK : EXIT_DATA_PROBLEM;
        }

        System.out.println("scan: files=" + scan.metadataFiles
                + " descriptors=" + scan.descriptors.size()
                + " groups=" + results.size()
                + " side=" + side
                + " problems=" + scan.problems.size());
        printProblems("SCAN", scan.problems);

        for (ResolutionResult result : results) {
            printResult(result);
        }

        System.out.println("RESOLVE " + (errors == 0 ? "PASS" : "FAIL")
                + ": errors=" + errors
                + " warnings=" + totalOf(results, Severity.WARN)
                + " infos=" + totalOf(results, Severity.INFO));
        return errors == 0 ? EXIT_OK : EXIT_DATA_PROBLEM;
    }

    private static int totalOf(List<ResolutionResult> results, Severity severity) {
        int n = 0;
        for (ResolutionResult result : results) {
            n += result.count(severity);
        }
        return n;
    }

    private static void printResult(ResolutionResult result) {
        System.out.println();
        System.out.println("-- " + result.framework() + " / side=" + result.side()
                + " / mods=" + result.placements().size()
                + " included=" + result.includedCount()
                + " excluded=" + result.excludedCount());
        List<UnifiedModDescriptor> ordered = result.ordered();
        System.out.println("ORDER (" + ordered.size() + ")");
        int index = 1;
        for (UnifiedModDescriptor descriptor : ordered) {
            System.out.println("  " + index + ". " + descriptor.modId()
                    + "@" + (descriptor.version().isEmpty() ? "?" : descriptor.version())
                    + "  [" + descriptor.sourcePath() + "]");
            index++;
        }
        for (Placement placement : result.placements()) {
            if (!placement.included()) {
                System.out.println("  (excluded) " + placement.display() + " - " + placement.note());
            } else if (placement.index() < 0) {
                System.out.println("  (unordered) " + placement.display() + " - " + placement.note());
            }
        }
        printProblems("PROBLEMS", result.problems());
        System.out.println(result.summary());
    }

    private static void printProblems(String title, List<Problem> problems) {
        if (problems.isEmpty()) {
            return;
        }
        System.out.println(title + " (" + problems.size() + ")");
        for (Severity severity : new Severity[] { Severity.ERROR, Severity.WARN, Severity.INFO }) {
            List<Problem> group = new ArrayList<>();
            for (Problem problem : problems) {
                if (problem.severity() == severity) {
                    group.add(problem);
                }
            }
            if (group.isEmpty()) {
                continue;
            }
            System.out.println("  " + severity.name() + " (" + group.size() + ")");
            for (Problem problem : group) {
                System.out.println("    " + problem.format());
            }
        }
    }

    // ------------------------------------------------------------------ 扫描

    /** 一次路径扫描的结果。 */
    static final class ScanReport {
        final List<UnifiedModDescriptor> descriptors = new ArrayList<>();
        final List<Problem> problems = new ArrayList<>();
        int metadataFiles;
    }

    /**
     * 扫描文件/目录。
     *
     * <p>目录走 {@link ModMetadataScanner}（复用它的产物目录排除规则）；单个文件走
     * {@link DescriptorLoader#load}。单个坏文件变成一条 ERROR {@link Problem}，不中断整次扫描。
     */
    static ScanReport scanPaths(List<String> rawPaths) {
        ScanReport report = new ScanReport();
        Path workspaceRoot = Path.of("").toAbsolutePath().normalize();
        for (String raw : rawPaths) {
            Path path;
            try {
                path = Path.of(raw);
            } catch (RuntimeException e) {
                report.problems.add(Problem.error(raw, "file", "路径无法解析: " + e.getMessage()));
                continue;
            }
            if (Files.isDirectory(path)) {
                ModMetadataScanner.Scan scan = ModMetadataScanner.scan(path);
                report.metadataFiles += scan.results().size();
                report.descriptors.addAll(scan.descriptors());
                for (dev.forbric.descriptor.Problem problem : scan.problems()) {
                    report.problems.add(convert(problem));
                }
            } else if (Files.isRegularFile(path)) {
                if (!DescriptorLoader.isMetadataFile(path.getFileName().toString())) {
                    report.problems.add(Problem.error(raw, "file",
                            "不是受支持的元数据文件（fabric.mod.json / mods.toml / neoforge.mods.toml）"));
                    continue;
                }
                report.metadataFiles++;
                DescriptorLoader.Result result = DescriptorLoader.load(path, workspaceRoot);
                report.descriptors.addAll(result.descriptors());
                for (dev.forbric.descriptor.Problem problem : result.problems()) {
                    report.problems.add(convert(problem));
                }
            } else {
                report.problems.add(Problem.error(raw, "file", "路径不存在，或既不是文件也不是目录"));
            }
        }
        return report;
    }

    private static Problem convert(dev.forbric.descriptor.Problem problem) {
        Severity severity = problem.isError() ? Severity.ERROR : Severity.WARN;
        String subject = problem.sourcePath();
        String message = problem.line() > 0
                ? "元数据第 " + problem.line() + " 行: " + problem.message()
                : "元数据: " + problem.message();
        return new Problem(severity, subject, "metadata", message);
    }

    /** 按框架分组；显式 framework 为 null 时按元数据格式推断。 */
    static Map<Framework, List<UnifiedModDescriptor>> groupByFramework(
            List<UnifiedModDescriptor> descriptors, Framework explicit) {
        Map<Framework, List<UnifiedModDescriptor>> groups = new LinkedHashMap<>();
        for (Framework framework : GROUP_ORDER) {
            groups.put(framework, new ArrayList<>());
        }
        for (UnifiedModDescriptor descriptor : descriptors) {
            Framework framework = explicit != null ? explicit : inferFramework(descriptor.format());
            groups.get(framework).add(descriptor);
        }
        return groups;
    }

    /**
     * 由元数据格式推断框架。
     *
     * <p>{@code mods.toml} 无法区分 Forge 与 NeoForge（两家共用同一格式与同一 Maven 范围语法），
     * 统一推断为 {@link Framework#NEOFORGE}（本工程的运行目标）；需要精确标签时用 {@code --framework}。
     */
    static Framework inferFramework(MetadataFormat format) {
        if (format == MetadataFormat.FABRIC_MOD_JSON) {
            return Framework.FABRIC_LOADER;
        }
        if (format == MetadataFormat.MODS_TOML) {
            return Framework.NEOFORGE;
        }
        return Framework.SHARED;
    }

    static Framework parseFramework(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "forge" -> Framework.FORGE;
            case "neoforge", "neo", "fml" -> Framework.NEOFORGE;
            case "fabric", "fabric-loader", "fabricloader" -> Framework.FABRIC_LOADER;
            case "fabric-api" -> Framework.FABRIC_API;
            case "shared" -> Framework.SHARED;
            default -> null;
        };
    }

    static Side parseSide(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "*", "common", "both", "any" -> Side.COMMON;
            case "client" -> Side.CLIENT;
            case "server", "dedicated-server", "dedicatedserver", "dedicated" -> Side.DEDICATED_SERVER;
            case "integrated-server", "integratedserver", "integrated" -> Side.INTEGRATED_SERVER;
            case "unknown" -> Side.UNKNOWN;
            default -> null;
        };
    }

    private static int usageError(String message) {
        System.out.println("error: " + message);
        printUsage();
        return EXIT_USAGE;
    }

    /** 用法文本。 */
    public static void printUsage() {
        System.out.println("usage: DependencyCli <command> <path...> [options]");
        System.out.println("  resolve <path...>   scan metadata, resolve dependencies, print the ordered list");
        System.out.println("                      exit 1 on any ERROR, 2 on usage error");
        System.out.println("  check   <path...>   one-line verdict (CHECK PASS / CHECK FAIL)");
        System.out.println("options:");
        System.out.println("  --framework <F>     forge|neoforge|fabric-loader|fabric-api|shared|auto");
        System.out.println("                      default: auto (inferred per file from the metadata format;");
        System.out.println("                      mods.toml is reported as NEOFORGE because Forge and NeoForge");
        System.out.println("                      share the format and the Maven range syntax)");
        System.out.println("  --side <S>          client|server|dedicated-server|integrated-server|common|any|unknown");
        System.out.println("                      default: server (dedicated server)");
        System.out.println("  --provided <ids>    comma-separated mod ids supplied by the loader/game rather than");
        System.out.println("                      by a scanned file (e.g. minecraft,neoforge,fabricloader).");
        System.out.println("                      They are treated as present with an unknown version.");
        System.out.println("<path> may be a metadata file or a directory scanned recursively.");
    }
}
