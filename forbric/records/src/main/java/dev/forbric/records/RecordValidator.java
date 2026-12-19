package dev.forbric.records;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import dev.forbric.core.ApiRecord;
import dev.forbric.core.Certainty;
import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Repeatability;
import dev.forbric.core.ResultSemantics;
import dev.forbric.core.Side;
import dev.forbric.core.Threading;
import dev.forbric.core.TriState;
import dev.forbric.core.Verification;

/**
 * 记录校验器：把基线文档 §3「强制登记格式」、§3.1「状态和证据规则」与
 * §1.3「生命周期映射规则」编码成可执行的规则集。
 *
 * <p>设计原则：
 * <ul>
 *   <li>校验<b>不</b>抛异常；每条违规产出一个 {@link Problem}，可定位到记录下标与字段。</li>
 *   <li>“空白不代表支持”（§1.3-2）：未表态的记录是合法的 {@code UNKNOWN}，
 *       但既然要表态，就必须自洽、有证据。</li>
 *   <li>只有 {@link Severity#ERROR} 阻塞 gate；{@link Severity#WARN} 表示
 *       “信息不全/无法核实，需要人工确认”。</li>
 * </ul>
 *
 * <p>规则编号（R#）在每条检查的 Javadoc 中标注，便于测试与报告对照。
 */
public final class RecordValidator {

    private RecordValidator() {
    }

    /** 校验一组记录，不做磁盘存在性检查。 */
    public static List<Problem> validate(List<ApiRecord> records) {
        return validate(records, null);
    }

    /**
     * 校验一组记录。
     *
     * @param records       待校验记录
     * @param workspaceRoot 工作区根目录；非 null 时启用“证据路径是否存在”检查（R13）
     * @return 问题列表，按记录顺序排列，末尾附统计 INFO
     */
    public static List<Problem> validate(List<ApiRecord> records, Path workspaceRoot) {
        Objects.requireNonNull(records, "records");
        List<Problem> problems = new ArrayList<>();
        for (int index = 0; index < records.size(); index++) {
            checkRecord(records.get(index), index, workspaceRoot, problems);
        }
        problems.addAll(summarise(records));
        return List.copyOf(problems);
    }

    /** gate 判定：无任何 ERROR 即通过。 */
    public static boolean passesGate(List<Problem> problems) {
        Objects.requireNonNull(problems, "problems");
        for (Problem problem : problems) {
            if (problem.blocksGate()) {
                return false;
            }
        }
        return true;
    }

    /** 按级别筛选。 */
    public static List<Problem> of(List<Problem> problems, Severity severity) {
        return problems.stream().filter(p -> p.severity() == severity).toList();
    }

    /** 按级别计数。 */
    public static int count(List<Problem> problems, Severity severity) {
        return (int) problems.stream().filter(p -> p.severity() == severity).count();
    }

    /** 单个记录的规则检查。 */
    private static void checkRecord(ApiRecord record, int index, Path workspaceRoot,
            List<Problem> out) {
        RecordKey key = RecordKey.of(record);

        // R1/R2/R3 —— 基线 §3「强制登记格式」把 symbol/artifact/version 列为必填字段。
        if (record.symbol().isBlank()) {
            error(out, index, key, "symbol", "symbol is blank; §3 requires a fully-qualified-name");
        }
        if (record.artifact().isBlank()) {
            error(out, index, key, "artifact", "artifact is blank; §3 requires <repo/module/artifact>");
        }
        if (record.version().isBlank()) {
            error(out, index, key, "version",
                    "version is blank; §3.1 requires the exact checkout/tag/commit alongside evidence");
        }

        // R4 —— §3 lifecycleNode: P00-P19；§1.3-2 空白/未归位不得被当作已表态。
        // 一条已经表态（非 UNKNOWN）的记录必须落在某个规范节点上，否则适配器无法定位触发点。
        if (record.status() != MappingStatus.UNKNOWN && !record.lifecycleNode().isCanonical()) {
            error(out, index, key, "lifecycleNode",
                    "status=" + record.status() + " but lifecycleNode=UNMAPPED; a characterised record"
                            + " must bind to a canonical P00-P19 node (§1.3-2, §5 gate)");
        }

        // §3.1：「native：该平台公开 API 直接提供目标语义；必须有源码或官方 artifact 证据」；
        // 「synthetic：融合层定义的事件或阶段；必须写出触发条件……」——两者都必须有证据。
        boolean needsEvidence = record.status() == MappingStatus.NATIVE
                || record.status() == MappingStatus.SYNTHETIC;

        // R5 —— native/synthetic 声明无证据路径时不得成立。
        if (needsEvidence && record.sourceEvidence().path().isBlank()) {
            error(out, index, key, "sourceEvidence.path",
                    "status=" + record.status() + " requires source or official-artifact evidence"
                            + " (§3.1) but sourceEvidence.path is blank");
        }

        // R6 —— §3.1：「若来自推断必须标 source-inferred，不能写成源码事实」。
        // 因此 native/synthetic 的 certainty 必须是 SOURCE_CONFIRMED。
        if (needsEvidence && record.certainty() != Certainty.SOURCE_CONFIRMED) {
            error(out, index, key, "certainty",
                    "status=" + record.status() + " claims a source fact but certainty="
                            + record.certainty() + "; §3.1 forbids presenting source-inferred as fact");
        }

        // R7 —— §1.3-2 五态之一；§5-5「approx 必须显式暴露差异」「unsupported/unknown 不得偷偷降级」。
        // 因此 approx/unknown 必须写明兼容性说明（差异、适配规则或补齐证据的计划）。
        if (record.status().requiresExplicitDivergence() && record.compatibilityNote().isBlank()) {
            error(out, index, key, "compatibilityNote",
                    "status=" + record.status() + " requires an explicit compatibility note"
                            + " (§1.3-2, §5-5) but compatibilityNote is blank");
        }

        // R8 —— §1.3-3「每一节点需记录 before/after 约束，不制造不存在的全局序号」。
        // 自引用（before/after 含自身节点）在任何偏序下都是矛盾，属数据错误。
        if (record.ordering().before().contains(record.lifecycleNode())) {
            error(out, index, key, "ordering.before",
                    "ordering.before references the record's own lifecycleNode ("
                            + record.lifecycleNode() + "); self-reference is unsatisfiable (§1.3-3)");
        }
        if (record.ordering().after().contains(record.lifecycleNode())) {
            error(out, index, key, "ordering.after",
                    "ordering.after references the record's own lifecycleNode ("
                            + record.lifecycleNode() + "); self-reference is unsatisfiable (§1.3-3)");
        }

        // R9 —— §3：「cancellable: true | false | unknown」与「resultSemantics」必须自洽。
        // 可取消意味着存在可观测的结果通道（boolean / result-object / mutation / exception）。
        if (record.cancellable() == TriState.TRUE
                && (record.resultSemantics() == ResultSemantics.NONE
                        || record.resultSemantics() == ResultSemantics.UNKNOWN)) {
            error(out, index, key, "resultSemantics",
                    "cancellable=true implies an observable result channel but resultSemantics="
                            + record.resultSemantics() + " (§3, §1.3-4)");
        }

        // R10 —— §3 verification 层级；§5-6「不允许把静态分析写成运行验证」的反向约束：
        // 声称已到 RUNTIME 层级，则其结论必须已由源码确认（否则运行观测缺少可对照的静态锚点）。
        if (record.verification() == Verification.RUNTIME
                && record.certainty() != Certainty.SOURCE_CONFIRMED) {
            error(out, index, key, "verification",
                    "verification=RUNTIME requires certainty=SOURCE_CONFIRMED (was "
                            + record.certainty() + "); §3.1/§5-6 keep evidence levels separate");
        }

        // R11 —— §1.3-4「所有 API 具体到 side、thread、repeatability、注册窗口……
        // 无法核实写 unknown」；一条 native 记录若连这三维都未知，就没有完成 §5 的完成门槛。
        if (record.status() == MappingStatus.NATIVE) {
            if (record.side() == Side.UNKNOWN) {
                warn(out, index, key, "side",
                        "status=NATIVE should characterise side; §1.3-4 and the §5 gate require it");
            }
            if (record.threading() == Threading.UNKNOWN) {
                warn(out, index, key, "threading",
                        "status=NATIVE should characterise threading; §1.3-4 and the §5 gate require it");
            }
            if (record.repeatability() == Repeatability.UNKNOWN) {
                warn(out, index, key, "repeatability",
                        "status=NATIVE should characterise repeatability; §1.3-4 requires it");
            }
        }

        // R12 —— §3 的 symbol 字段是 <fully-qualified-name>，无点号通常意味着被截断的简单名。
        //
        // 例外：融合层自己的规范节点记录（framework=SHARED，symbol 就是 P00..P19）描述的是
        // 规范生命周期节点本身，而不是任何 Java 符号。给它们编造一个假的 FQN（例如
        // dev.forbric.lifecycle.P00）会假装存在一个并不存在的类型，反而误导读者；
        // 这类记录的 identity 由 lifecycleNode 字段承载。
        boolean canonicalNodeRecord = record.framework() == Framework.SHARED
                && LifecycleNode.parse(record.symbol()).isPresent();
        if (!canonicalNodeRecord && !record.symbol().isBlank() && record.symbol().indexOf('.') < 0) {
            warn(out, index, key, "symbol",
                    "symbol '" + record.symbol() + "' has no '.'; §3 expects a fully-qualified-name");
        }

        // R13 —— §3.1「源码行号会随上游变化；因此必须同时记录版本/commit 和相对路径」。
        // 仅在调用方提供 workspaceRoot 时检查（否则相对路径无基准，检查会误报）。
        if (workspaceRoot != null && !record.sourceEvidence().path().isBlank()
                && !evidenceExists(workspaceRoot, record.sourceEvidence().path())) {
            warn(out, index, key, "sourceEvidence.path",
                    "evidence path not found under workspace root: " + record.sourceEvidence().path());
        }
    }

    /**
     * R13 的磁盘检查。
     *
     * <p>容忍两种写法：纯相对路径，以及带 {@code :47-143} 行号后缀的写法
     * （基线 §3 要求行号与路径同源，但登记时可能被合并成一个字符串）。
     */
    private static boolean evidenceExists(Path workspaceRoot, String raw) {
        for (String candidate : pathCandidates(raw)) {
            try {
                Path path = Path.of(candidate);
                Path resolved = path.isAbsolute() ? path : workspaceRoot.resolve(candidate);
                if (Files.exists(resolved)) {
                    return true;
                }
            } catch (InvalidPathException ex) {
                // 非法路径视为“无法核实”，继续尝试其它候选写法。
            }
        }
        return false;
    }

    private static List<String> pathCandidates(String raw) {
        String trimmed = raw.trim();
        List<String> candidates = new ArrayList<>(2);
        candidates.add(trimmed);
        String stripped = trimmed.replaceFirst(":(\\d+)(-\\d+)?$", "");
        // length > 1 避免把 Windows 盘符 "C:" 之类误当成路径。
        if (!stripped.equals(trimmed) && stripped.length() > 1) {
            candidates.add(stripped);
        }
        return candidates;
    }

    /**
     * R14 —— INFO 统计：按 status 与 framework 汇总条数。
     *
     * <p>这些条目不是缺陷，而是让报告与 CLI 在不额外解析记录的情况下也能给出覆盖概况。
     */
    private static List<Problem> summarise(List<ApiRecord> records) {
        List<Problem> out = new ArrayList<>();
        out.add(Problem.of(Severity.INFO, -1, null, "dataset", "records=" + records.size()));

        Map<Framework, Integer> byFramework = new EnumMap<>(Framework.class);
        Map<MappingStatus, Integer> byStatus = new EnumMap<>(MappingStatus.class);
        for (ApiRecord record : records) {
            byFramework.merge(record.framework(), 1, Integer::sum);
            byStatus.merge(record.status(), 1, Integer::sum);
        }
        for (Framework framework : Framework.values()) {
            int count = byFramework.getOrDefault(framework, 0);
            if (count > 0) {
                out.add(Problem.of(Severity.INFO, -1, null, "framework",
                        "framework " + framework.name() + "=" + count));
            }
        }
        for (MappingStatus status : MappingStatus.values()) {
            int count = byStatus.getOrDefault(status, 0);
            if (count > 0) {
                out.add(Problem.of(Severity.INFO, -1, null, "status",
                        "status " + status.name() + "=" + count));
            }
        }
        return out;
    }

    private static void error(List<Problem> out, int index, RecordKey key, String field,
            String message) {
        out.add(Problem.onRecord(Severity.ERROR, index, key, field, message));
    }

    private static void warn(List<Problem> out, int index, RecordKey key, String field,
            String message) {
        out.add(Problem.onRecord(Severity.WARN, index, key, field, message));
    }
}
