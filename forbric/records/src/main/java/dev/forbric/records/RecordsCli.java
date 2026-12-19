package dev.forbric.records;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.forbric.core.ApiRecord;

/**
 * 记录仓库命令行入口。
 *
 * <p>退出码约定（可用于脚本与 CI）：
 * <ul>
 *   <li>{@code 0} 成功 / gate 通过；</li>
 *   <li>{@code 1} 数据问题：存在 ERROR（校验失败、加载失败、合并冲突）；</li>
 *   <li>{@code 2} 用法问题：未知子命令、缺少参数、未知选项。</li>
 * </ul>
 *
 * <p>所有逻辑都在 {@link #run(String[])} 中，{@link #main} 只负责把返回值转成退出码。
 * 这样自检可以在同一个 JVM 内直接断言退出码，而不必真的结束进程。
 *
 * <p>子命令：
 * <pre>
 * validate &lt;path...&gt; [--root &lt;dir&gt;]
 * report   &lt;path...&gt; [--out &lt;file.md&gt;] [--root &lt;dir&gt;]
 * gate     &lt;path...&gt;
 * merge    &lt;out&gt; &lt;path...&gt;
 * </pre>
 */
public final class RecordsCli {

    /** 成功。 */
    public static final int EXIT_OK = 0;
    /** 数据问题（存在 ERROR）。 */
    public static final int EXIT_DATA_PROBLEM = 1;
    /** 用法问题。 */
    public static final int EXIT_USAGE = 2;

    private RecordsCli() {
    }

    /** 进程入口；这是全工程唯一允许调用 {@link System#exit} 的地方。 */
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
        Path root = null;
        Path out = null;

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--root" -> {
                    if (i + 1 >= args.length) {
                        return usageError("--root requires a directory value");
                    }
                    root = Path.of(args[++i]);
                }
                case "--out" -> {
                    if (i + 1 >= args.length) {
                        return usageError("--out requires a file value");
                    }
                    out = Path.of(args[++i]);
                }
                default -> {
                    if (arg.startsWith("--")) {
                        return usageError("unknown option '" + arg + "'");
                    }
                    positional.add(arg);
                }
            }
        }

        // 选项只在支持它的子命令下有效：写错位置属于用法错误，必须显式失败。
        boolean rootAllowed = "validate".equals(command) || "report".equals(command)
                || "gate".equals(command);
        boolean outAllowed = "report".equals(command);
        if (root != null && !rootAllowed) {
            return usageError("--root is not valid for '" + command + "'");
        }
        if (out != null && !outAllowed) {
            return usageError("--out is not valid for '" + command + "'");
        }

        try {
            return switch (command) {
                case "validate" -> validate(positional, root);
                case "report" -> report(positional, root, out);
                case "gate" -> gate(positional, root);
                case "merge" -> merge(positional);
                default -> {
                    System.out.println("error: unknown command '" + command + "'");
                    printUsage();
                    yield EXIT_USAGE;
                }
            };
        } catch (IOException | RuntimeException ex) {
            System.out.println("error: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return EXIT_DATA_PROBLEM;
        }
    }

    // ------------------------------------------------------------ 子命令

    /** {@code validate}：打印按级别分组的问题，任何 ERROR 导致退出码 1。 */
    private static int validate(List<String> paths, Path root) {
        if (paths.isEmpty()) {
            return usageError("validate requires at least one <path>");
        }
        LoadResult loaded = RecordStore.loadAll(toPaths(paths));
        List<Problem> problems = new ArrayList<>(loaded.problems());
        problems.addAll(RecordValidator.validate(loaded.records(), root));

        printGrouped(problems);
        System.out.println(summaryLine("validate", loaded.records(), problems));
        return RecordValidator.passesGate(problems) ? EXIT_OK : EXIT_DATA_PROBLEM;
    }

    /** {@code report}：生成 Markdown 覆盖报告。 */
    private static int report(List<String> paths, Path root, Path out) throws IOException {
        if (paths.isEmpty()) {
            return usageError("report requires at least one <path>");
        }
        LoadResult loaded = RecordStore.loadAll(toPaths(paths));
        List<Problem> problems = new ArrayList<>(loaded.problems());
        problems.addAll(RecordValidator.validate(loaded.records(), root));

        String markdown = CoverageReport.render(loaded.records(), problems);
        if (out == null) {
            System.out.print(markdown);
        } else {
            CoverageReport.write(out, markdown);
            System.out.println("report written: " + out.toAbsolutePath().normalize());
        }
        System.out.println(summaryLine("report", loaded.records(), problems));
        return EXIT_OK;
    }

    /** {@code gate}：一行判定，任何 ERROR 导致退出码 1。 */
    private static int gate(List<String> paths, Path root) {
        if (paths.isEmpty()) {
            return usageError("gate requires at least one <path>");
        }
        LoadResult loaded = RecordStore.loadAll(toPaths(paths));
        List<Problem> problems = new ArrayList<>(loaded.problems());
        problems.addAll(RecordValidator.validate(loaded.records(), root));

        boolean pass = RecordValidator.passesGate(problems);
        System.out.println((pass ? "GATE PASS" : "GATE FAIL") + ": records=" + loaded.records().size()
                + " errors=" + RecordValidator.count(problems, Severity.ERROR)
                + " warnings=" + RecordValidator.count(problems, Severity.WARN)
                + (pass ? "" : " (resolve every ERROR before implementing)"));
        return pass ? EXIT_OK : EXIT_DATA_PROBLEM;
    }

    /** {@code merge}：加载 → 显式合并 → 原子保存；冲突导致退出码 1。 */
    private static int merge(List<String> positional) throws IOException {
        if (positional.size() < 2) {
            return usageError("merge requires <out> followed by at least one <path>");
        }
        Path out = Path.of(positional.get(0));
        List<String> inputs = positional.subList(1, positional.size());

        LoadResult loaded = RecordStore.loadAll(toPaths(inputs));
        MergeResult merged = RecordStore.merge(loaded.records());
        RecordStore.save(out, merged.records());

        List<Problem> problems = new ArrayList<>(loaded.problems());
        problems.addAll(merged.problems());
        printGrouped(problems);
        System.out.println("merge: inputs=" + inputs.size()
                + " loaded=" + loaded.records().size()
                + " written=" + merged.records().size()
                + " duplicates=" + merged.duplicateCount()
                + " conflicts=" + merged.conflictCount()
                + " out=" + out.toAbsolutePath().normalize());

        boolean failed = merged.hasConflicts() || !RecordValidator.passesGate(problems);
        return failed ? EXIT_DATA_PROBLEM : EXIT_OK;
    }

    // -------------------------------------------------------------- 输出

    private static void printGrouped(List<Problem> problems) {
        for (Severity severity : new Severity[] { Severity.ERROR, Severity.WARN, Severity.INFO }) {
            List<Problem> group = RecordValidator.of(problems, severity);
            if (group.isEmpty()) {
                continue;
            }
            System.out.println(severity.name() + " (" + group.size() + ")");
            for (Problem problem : group) {
                System.out.println("  " + problem.format());
            }
        }
    }

    private static String summaryLine(String command, List<ApiRecord> records,
            List<Problem> problems) {
        return command + ": records=" + records.size()
                + " errors=" + RecordValidator.count(problems, Severity.ERROR)
                + " warnings=" + RecordValidator.count(problems, Severity.WARN)
                + " infos=" + RecordValidator.count(problems, Severity.INFO)
                + " gate=" + (RecordValidator.passesGate(problems) ? "PASS" : "FAIL");
    }

    private static int usageError(String message) {
        System.out.println("error: " + message);
        printUsage();
        return EXIT_USAGE;
    }

    /** 用法文本。 */
    public static void printUsage() {
        System.out.println("usage: RecordsCli <command> [options]");
        System.out.println("  validate <path...> [--root <dir>]   validate records; exit 1 on any ERROR");
        System.out.println("  report   <path...> [--out <file.m>] [--root <dir>]");
        System.out.println("                                     write a Markdown coverage report");
        System.out.println("  gate     <path...> [--root <dir>]   one-line gate verdict; exit 1 on any ERROR");
        System.out.println("  merge    <out> <path...>            merge and atomically save; exit 1 on conflicts");
        System.out.println("<path> may be a *.json file or a directory scanned recursively.");
        System.out.println("Both the {\"records\": [...]} document form and a bare array are accepted.");
    }

    private static List<Path> toPaths(List<String> raw) {
        List<Path> paths = new ArrayList<>(raw.size());
        for (String value : raw) {
            paths.add(Path.of(value));
        }
        return paths;
    }
}
