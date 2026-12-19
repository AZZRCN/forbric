package dev.forbric.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.json.Json;

/**
 * 把运行时探针日志转成“运行时 vs 静态目录”的对照结论。
 *
 * <p>用法：
 * <pre>
 * RuntimeProbeCli --log &lt;server.log&gt; --framework NEOFORGE [--json &lt;out.json&gt;]
 * </pre>
 *
 * <p>退出码：{@code 0} 对照无 ERROR；{@code 1} 存在顺序矛盾或无观测；
 * {@code 2} 用法错误。
 */
public final class RuntimeProbeCli {

    /** 成功。 */
    public static final int EXIT_OK = 0;
    /** 对照发现 ERROR。 */
    public static final int EXIT_MISMATCH = 1;
    /** 用法错误。 */
    public static final int EXIT_USAGE = 2;

    private RuntimeProbeCli() {
    }

    /** 进程入口。 */
    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** 可测试入口：返回退出码而不结束 JVM。 */
    public static int run(String[] args) {
        Path logPath = null;
        Framework framework = null;
        Path jsonOut = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--log" -> {
                    if (++i >= args.length) {
                        return usage("--log 需要一个文件路径");
                    }
                    logPath = Path.of(args[i]);
                }
                case "--framework" -> {
                    if (++i >= args.length) {
                        return usage("--framework 需要一个名称");
                    }
                    try {
                        framework = Framework.valueOf(args[i].trim().toUpperCase(java.util.Locale.ROOT));
                    } catch (IllegalArgumentException ex) {
                        return usage("未知 framework：" + args[i]);
                    }
                }
                case "--json" -> {
                    if (++i >= args.length) {
                        return usage("--json 需要一个文件路径");
                    }
                    jsonOut = Path.of(args[i]);
                }
                case "-h", "--help", "help" -> {
                    printUsage();
                    return EXIT_OK;
                }
                default -> {
                    return usage("未知参数：" + args[i]);
                }
            }
        }

        if (logPath == null) {
            return usage("必须提供 --log");
        }
        if (framework == null) {
            return usage("必须提供 --framework");
        }

        List<String> lines;
        try {
            lines = readLinesLenient(logPath);
        } catch (IOException ex) {
            System.out.println("error: 无法读取日志 " + logPath + " :: " + ex.getMessage());
            return EXIT_MISMATCH;
        }

        ProbeLogParser.Result parsed = ProbeLogParser.parse(lines);
        for (String problem : parsed.problems()) {
            System.out.println("WARN  解析问题 " + problem);
        }

        RuntimeComparison.Report report = RuntimeComparison.compare(framework, parsed.observations());

        System.out.println("log            : " + logPath.toAbsolutePath().normalize());
        System.out.println("framework      : " + framework);
        System.out.println("lines          : " + lines.size());
        System.out.println("observations   : " + parsed.observations().size());
        System.out.println("observed nodes : " + report.observedNodes());
        System.out.println("expected nodes : " + report.expectedNodes());
        System.out.println();
        System.out.println("--- 观测序列 ---");
        for (ProbeObservation obs : parsed.observations()) {
            LifecycleNode node = RuntimeComparison.nodeFor(obs.event());
            System.out.printf("%3d  %-6s %-42s %s%n",
                    obs.seq(),
                    node == null ? "?" : node.name(),
                    obs.event(),
                    obs.thread());
        }
        System.out.println();
        System.out.println("--- 对照发现 ---");
        for (RuntimeComparison.Finding finding : report.findings()) {
            System.out.printf("%-5s [%s] %s%n", finding.severity(), finding.topic(), finding.message());
        }

        if (jsonOut != null) {
            try {
                writeJson(jsonOut, report);
                System.out.println();
                System.out.println("json written   : " + jsonOut.toAbsolutePath().normalize());
            } catch (IOException ex) {
                System.out.println("error: 无法写 JSON :: " + ex.getMessage());
                return EXIT_MISMATCH;
            }
        }

        System.out.println();
        System.out.println(report.isClean() ? "RUNTIME-COMPARE: MATCH" : "RUNTIME-COMPARE: MISMATCH");
        return report.isClean() ? EXIT_OK : EXIT_MISMATCH;
    }

    private static void writeJson(Path out, RuntimeComparison.Report report) throws IOException {
        Json.Value.Arr observed = Json.array();
        for (LifecycleNode node : report.observedNodes()) {
            observed = observed.with(node);
        }
        Json.Value.Arr expected = Json.array();
        for (LifecycleNode node : report.expectedNodes()) {
            expected = expected.with(node);
        }
        Json.Value.Arr observations = Json.array();
        for (ProbeObservation obs : report.observations()) {
            observations = observations.with(Json.object()
                    .with("seq", obs.seq())
                    .with("event", obs.event())
                    .with("thread", obs.thread())
                    .with("micros", obs.micros())
                    .with("millis", obs.millis())
                    .with("detail", obs.detail())
                    .with("node", RuntimeComparison.nodeFor(obs.event()) == null
                            ? "UNMAPPED" : RuntimeComparison.nodeFor(obs.event()).name()));
        }
        Json.Value.Arr findings = Json.array();
        for (RuntimeComparison.Finding finding : report.findings()) {
            findings = findings.with(Json.object()
                    .with("severity", finding.severity())
                    .with("topic", finding.topic())
                    .with("message", finding.message()));
        }

        Json.Value.Obj document = Json.object()
                .with("framework", report.framework())
                .with("observationCount", report.observations().size())
                .with("observedNodes", observed)
                .with("expectedNodes", expected)
                .with("clean", report.isClean())
                .with("observations", observations)
                .with("findings", findings);

        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(out, document.toPrettyJson(), StandardCharsets.UTF_8);
    }

    /**
     * 以容错方式按 UTF-8 读取日志。
     *
     * <p>Minecraft 服务端日志可能混入非法字节序列（控制台编码、ANSI 转义）；
     * 用 REPLACE 策略解码，确保不会因为一个坏字节丢掉整份日志。
     */
    static List<String> readLinesLenient(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        String text = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\r\n|\r|\n", -1)) {
            lines.add(line);
        }
        return lines;
    }

    private static int usage(String message) {
        System.out.println("error: " + message);
        printUsage();
        return EXIT_USAGE;
    }

    /** 用法文本。 */
    public static void printUsage() {
        System.out.println("usage: RuntimeProbeCli --log <server.log> --framework <name> [--json <out.json>]");
        System.out.println("  --log        Minecraft server log containing FORBRIC_PROBE lines");
        System.out.println("  --framework  FORGE | NEOFORGE | FABRIC_LOADER | FABRIC_API");
        System.out.println("  --json       optional path for a machine-readable comparison record");
        System.out.println("exit: 0 = match, 1 = mismatch/no observations, 2 = usage error");
    }
}
