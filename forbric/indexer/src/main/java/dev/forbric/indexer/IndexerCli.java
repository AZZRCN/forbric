package dev.forbric.indexer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.forbric.core.Framework;
import dev.forbric.core.SymbolKind;
/**
 * 索引器命令行入口。
 *
 * <pre>
 * --root &lt;dir&gt;            必填；上游源码根
 * --workspace &lt;dir&gt;       证据路径基准目录；省略时等于 --root
 * --framework &lt;name&gt;      FORGE | NEOFORGE | FABRIC_LOADER | FABRIC_API
 * --artifact &lt;name&gt;       默认取源码根目录名
 * --version &lt;ver&gt;         默认空串
 * --out &lt;file.json&gt;       必填；输出路径
 * --include-internal       关闭 internal / impl / mixin / accessor 过滤
 * --limit &lt;n&gt;              只输出前 n 条（冒烟用）
 * --verbose                打印每条解析失败的明细
 * </pre>
 *
 * <p>{@code --workspace} 决定 {@code sourceEvidence.path} 的基准：基线文档 §3.2 的
 * 锚点形如 {@code forge/src/main/java/net/minecraftforge/fml/core/ModStateProvider.java}，
 * 是工作区相对路径。因此
 * {@code --root E:\forbric\fabric-loader --workspace E:\forbric} 会产出
 * {@code fabric-loader/src/main/java/...}，而省略该参数时退化为源码根相对路径。
 *
 * <p>输出为 UTF-8 显式写入，绝不依赖平台默认编码：本机控制台是 GBK，
 * 而记录里必然出现非 ASCII 的 Javadoc 与包名。
 */
public final class IndexerCli {

    /** 参数错误退出码。 */
    private static final int EXIT_USAGE = 2;
    /** 运行失败（IO 等）退出码。 */
    private static final int EXIT_FAILURE = 1;

    private IndexerCli() {
    }

    /**
     * 主入口。
     *
     * @param args 见类文档
     */
    public static void main(String[] args) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> flags = new ArrayList<>();
        try {
            parseArgs(args, values, flags);
            IndexerOptions.Builder builder = IndexerOptions.builder()
                    .root(require(values, "root"))
                    .framework(framework(require(values, "framework")))
                    .artifact(values.getOrDefault("artifact", ""))
                    .version(values.getOrDefault("version", ""))
                    .out(require(values, "out"))
                    .includeInternal(flags.contains("include-internal"))
                    .limit(integer(values.getOrDefault("limit", "0")));
            if (values.containsKey("workspace")) {
                builder.workspace(values.get("workspace"));
            }
            IndexerOptions options = builder.build();

            SourceScanner scanner = new SourceScanner(options);
            ScanResult result = scanner.scan();
            String artifact = options.artifact().isEmpty()
                    ? options.root().getFileName().toString() : options.artifact();
            ScanResult named = new ScanResult(result.root(), result.workspace(), result.framework(),
                    artifact, result.version(), result.metadataFormat(), result.metadataFacts(),
                    result.types(), result.summary());

            RecordJsonWriter.write(options.out(), named);
            printSummary(named, options.out(), flags.contains("verbose"));
            System.out.println("INDEXER OK");
        } catch (UsageException usage) {
            System.err.println("usage error: " + usage.getMessage());
            System.err.println(usageText());
            System.exit(EXIT_USAGE);
        } catch (IOException | RuntimeException failure) {
            System.err.println("indexing failed: " + failure);
            failure.printStackTrace(System.err);
            System.exit(EXIT_FAILURE);
        }
    }

    private static void printSummary(ScanResult result, Path out, boolean verbose) {
        ScanSummary summary = result.summary();
        System.out.println("root            : " + result.root());
        System.out.println("workspace       : " + result.workspace());
        System.out.println("framework       : " + result.framework());
        System.out.println("artifact        : " + result.artifact()
                + " @ " + (result.version().isEmpty() ? "<no version>" : result.version()));
        System.out.println("scanned         : " + summary.scanned() + " .java file(s)");
        System.out.println("parsed          : " + summary.parsed());
        System.out.println("failed          : " + summary.failed());
        System.out.println("skippedFiles    : " + summary.skippedFilesTotal());
        for (Map.Entry<String, Integer> entry : summary.skippedFilesByReason().entrySet()) {
            System.out.println("  - " + entry.getKey() + " = " + entry.getValue());
        }
        System.out.println("skippedTypes    : " + summary.skippedTypesTotal());
        for (Map.Entry<String, Integer> entry : summary.skippedTypesByReason().entrySet()) {
            System.out.println("  - " + entry.getKey() + " = " + entry.getValue());
        }
        System.out.println("emitted         : " + result.types().size() + " type(s)");
        for (SymbolKind kind : SymbolKind.values()) {
            int count = ScanResult.count(result, kind);
            if (count > 0) {
                System.out.println("  ! " + kind.name() + " = " + count);
            }
        }
        System.out.println("metadataFormat  : " + result.metadataFormat()
                + (result.metadataFacts().isEmpty() ? "" : " " + result.metadataFacts()));
        System.out.println("output          : " + out.toAbsolutePath());
        if (verbose) {
            for (ScanProblem problem : summary.problems()) {
                System.out.println("  problem " + problem.path() + " -> " + problem.detail());
            }
        }
    }

    private static void parseArgs(String[] args, Map<String, String> values, List<String> flags) {
        for (int index = 0; index < args.length; index++) {
            String arg = args[index];
            if ("--include-internal".equals(arg) || "--verbose".equals(arg)) {
                flags.add(arg.substring(2));
                continue;
            }
            if (!arg.startsWith("--")) {
                throw new UsageException("unexpected positional argument: " + arg);
            }
            String name = arg.substring(2);
            if (index + 1 >= args.length) {
                throw new UsageException("missing value for " + arg);
            }
            values.put(name, args[++index]);
        }
    }

    private static String require(Map<String, String> values, String name) {
        String value = values.get(name);
        if (value == null || value.isBlank()) {
            throw new UsageException("--" + name + " is required");
        }
        return value;
    }

    private static int integer(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException failure) {
            throw new UsageException("--limit expects an integer, got '" + text + "'");
        }
    }

    /**
     * 解析平台名。
     *
     * <p>同时接受枚举名（{@code FABRIC_LOADER}）与基线文档里的小写连字符写法
     * （{@code fabric-loader}），因为文档与命令行常被混用。
     */
    private static Framework framework(String text) {
        String normalized = text.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (Framework candidate : Framework.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }
        throw new UsageException("--framework must be one of FORGE, NEOFORGE, FABRIC_LOADER,"
                + " FABRIC_API (got '" + text + "')");
    }

    private static String usageText() {
        return "usage: IndexerCli --root <dir> --framework <name> --artifact <name>"
                + " --version <ver> --out <file.json> [--workspace <dir>] [--include-internal]"
                + " [--limit <n>] [--verbose]";
    }

    /** 参数错误。 */
    private static final class UsageException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private UsageException(String message) {
            super(message);
        }
    }
}
