package dev.forbric.dependency;

import dev.forbric.core.Framework;
import dev.forbric.core.Side;
import dev.forbric.descriptor.Dependency;
import dev.forbric.descriptor.DependencyKind;
import dev.forbric.descriptor.OrderingHint;
import dev.forbric.descriptor.UnifiedModDescriptor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * P04 求解器：把"已解析的模组描述符集合"变成"经过校验的、有序的模组集合"。
 *
 * <h2>做什么</h2>
 * <ol>
 *   <li><b>索引与重复检测</b>：按 modId 建索引；重复 id 报 ERROR 并列出全部来源，
 *       绝不静默挑一个。</li>
 *   <li><b>端侧筛选</b>：按 {@link UnifiedModDescriptor#environment()} 与目标端把不该加载的模组排除，
 *       并在它们**自身的依赖**上停止校验（被排除的模组对加载没有影响）。</li>
 *   <li><b>依赖校验</b>：逐条对 {@link DependencyKind} 求值，见 {@link #checkDependency}。
 *       范围语法按框架选择（FML 用 Maven、Fabric 用 Fabric 谓词），无法解析的范围一律 ERROR。</li>
 *   <li><b>排序</b>：只为 {@link OrderingHint#BEFORE}/{@link OrderingHint#AFTER} 建边
 *       （与 FML {@code ModSorter.addDependency} 一致：普通依赖不产生顺序约束），
 *       用 Kahn 拓扑排序 + 确定性破平局键，并抽取可读的依赖环报告。</li>
 * </ol>
 *
 * <h2>不做什么</h2>
 * <ul>
 *   <li>不做候选选择（Fabric 的 {@code ModSolver} / FML 的 {@code UniqueModListBuilder} 会在
 *       多个候选里挑版本）。统一模型只有"一个文件 → 一个描述符"，没有候选优先级信息，
 *       因此这里把重复当作错误而不是求解目标。</li>
 *   <li>不修改输入：{@link UnifiedModDescriptor} 本身不可变，本类也不持有可变别名。</li>
 * </ul>
 *
 * <p>所有结论都进 {@link Problem}，绝不靠抛异常中止——调用方要一次看到全部问题。
 */
public final class ModResolver {

    private ModResolver() {
    }

    /** 求解：无"外部提供"模组。 */
    public static ResolutionResult resolve(List<UnifiedModDescriptor> mods, Framework framework, Side side) {
        return resolve(mods, framework, side, Set.of());
    }

    /**
     * 求解。
     *
     * @param mods                同一框架下的模组描述符集合
     * @param framework           框架（决定范围语法与稳定排序破平局键）；null 视为 {@link Framework#SHARED}
     * @param side                目标端；null 视为 {@link Side#UNKNOWN}（等于不过滤）
     * @param externallyProvided  由加载器/游戏本体提供、不出现在文件扫描里的 mod id
     *                            （例如 {@code minecraft}/{@code neoforge}/{@code fabricloader}）。
     *                            这些 id 视为"在场但版本未知"：存在性满足，版本范围无法校验时记 WARN，
     *                            不兼容声明命中时仍记 ERROR。传空集表示不做任何特殊对待。
     */
    public static ResolutionResult resolve(List<UnifiedModDescriptor> mods, Framework framework, Side side,
                                           Set<String> externallyProvided) {
        Framework fw = framework == null ? Framework.SHARED : framework;
        Side target = side == null ? Side.UNKNOWN : side;
        RangeSyntax syntax = DependencyKindPolicy.rangeSyntax(fw);
        List<UnifiedModDescriptor> input = mods == null ? List.of() : List.copyOf(mods);
        Set<String> provided = externallyProvided == null ? Set.of() : Set.copyOf(externallyProvided);
        List<Problem> problems = new ArrayList<>();

        int total = input.size();
        if (total == 0) {
            problems.add(Problem.info("(空)", "modId", "没有输入模组描述符，求解结果为空"));
            return new ResolutionResult(fw, target, List.of(), List.of(), sortProblems(problems));
        }

        // ---- 1. id 索引与重复检测 ------------------------------------------------
        Map<String, List<Integer>> idToIndexes = new LinkedHashMap<>();
        boolean[] idless = new boolean[total];
        for (int i = 0; i < total; i++) {
            UnifiedModDescriptor descriptor = input.get(i);
            if (descriptor.modId() == null || descriptor.modId().isBlank()) {
                idless[i] = true;
                problems.add(Problem.error("(无 id)@" + descriptor.sourcePath(), "modId",
                        "描述符未声明非空 mod id；该文件无法参与依赖解析（来源 " + descriptor.sourcePath() + "）"));
                continue;
            }
            idToIndexes.computeIfAbsent(descriptor.modId(), key -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<Integer>> entry : idToIndexes.entrySet()) {
            List<Integer> indexes = entry.getValue();
            if (indexes.size() <= 1) {
                continue;
            }
            StringBuilder sources = new StringBuilder();
            for (int k = 0; k < indexes.size(); k++) {
                if (k > 0) {
                    sources.append(", ");
                }
                sources.append(input.get(indexes.get(k)).sourcePath());
            }
            problems.add(Problem.error(entry.getKey(), "duplicate",
                    "模组 id 重复：'" + entry.getKey() + "' 被 " + indexes.size() + " 个描述符声明（"
                            + sources + "）；求解器不会静默选择其中一个。"
                            + "重复 id 下的版本检查按\"任一候选满足即通过\"处理，但本条 ERROR 已使整体判定失败"));
        }

        // ---- 2. 端侧筛选 --------------------------------------------------------
        boolean[] included = new boolean[total];
        String[] excludeReasons = new String[total];
        for (int i = 0; i < total; i++) {
            UnifiedModDescriptor descriptor = input.get(i);
            if (idless[i]) {
                included[i] = false;
                excludeReasons[i] = "未声明 mod id";
                continue;
            }
            String reason = exclusionReason(descriptor.environment(), target);
            included[i] = reason == null;
            excludeReasons[i] = reason;
            if (reason != null) {
                problems.add(Problem.info(descriptor.modId(), "side",
                        "端侧筛选排除：environment=" + descriptor.environment() + "，目标端 " + target
                                + "（" + reason + "）；来源 " + descriptor.sourcePath()));
            }
        }

        // ---- 3. 依赖校验 --------------------------------------------------------
        for (int i = 0; i < total; i++) {
            if (!included[i]) {
                continue;
            }
            UnifiedModDescriptor owner = input.get(i);
            for (Dependency dependency : owner.dependencies()) {
                checkDependency(owner, dependency, fw, target, syntax, idToIndexes,
                        input, included, provided, problems);
            }
        }

        // ---- 4. 排序边 ----------------------------------------------------------
        List<Integer> nodes = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            if (included[i]) {
                nodes.add(i);
            }
        }
        int n = nodes.size();
        Map<Integer, Integer> positionOfNode = new HashMap<>();
        for (int a = 0; a < n; a++) {
            positionOfNode.put(nodes.get(a), a);
        }
        boolean[][] adj = new boolean[n][n];
        for (int a = 0; a < n; a++) {
            UnifiedModDescriptor owner = input.get(nodes.get(a));
            for (Dependency dependency : owner.dependencies()) {
                OrderingHint hint = dependency.ordering();
                if (hint == OrderingHint.NONE) {
                    continue;
                }
                if (hint == OrderingHint.UNKNOWN) {
                    problems.add(Problem.warn(owner.modId() + " -> " + dependency.modId(), "order",
                            "排序提示无法识别（ordering=\"" + dependency.declaredAs()
                                    + "\" 所在条目），未建立顺序约束；声明者 " + owner.sourcePath()));
                    continue;
                }
                if (dependency.modId().equals(owner.modId())) {
                    continue;
                }
                List<Integer> targets = idToIndexes.get(dependency.modId());
                if (targets == null) {
                    continue;
                }
                for (int targetIndex : targets) {
                    if (!included[targetIndex]) {
                        continue;
                    }
                    Integer b = positionOfNode.get(targetIndex);
                    if (b == null) {
                        continue;
                    }
                    int from = hint == OrderingHint.BEFORE ? a : b;
                    int to = hint == OrderingHint.BEFORE ? b : a;
                    if (from != to && !adj[from][to]) {
                        adj[from][to] = true;
                    }
                }
            }
        }

        Comparator<Integer> tie = tieBreaker(input, nodes, fw);

        // ---- 5. Kahn 拓扑排序 ---------------------------------------------------
        int[] indegree = new int[n];
        for (int u = 0; u < n; u++) {
            for (int v = 0; v < n; v++) {
                if (adj[u][v]) {
                    indegree[v]++;
                }
            }
        }
        PriorityQueue<Integer> ready = new PriorityQueue<>(tie);
        for (int a = 0; a < n; a++) {
            if (indegree[a] == 0) {
                ready.add(a);
            }
        }
        List<Integer> order = new ArrayList<>(n);
        boolean[] placed = new boolean[n];
        while (!ready.isEmpty()) {
            int u = ready.poll();
            if (placed[u]) {
                continue;
            }
            placed[u] = true;
            order.add(u);
            for (int v = 0; v < n; v++) {
                if (adj[u][v]) {
                    indegree[v]--;
                    if (indegree[v] == 0) {
                        ready.add(v);
                    }
                }
            }
        }

        Set<Integer> residual = new LinkedHashSet<>();
        for (int a = 0; a < n; a++) {
            if (!placed[a]) {
                residual.add(a);
            }
        }
        reportCycles(residual, adj, input, nodes, tie, problems);

        List<UnifiedModDescriptor> ordered = new ArrayList<>(order.size());
        int[] rank = new int[total];
        for (int i = 0; i < total; i++) {
            rank[i] = -1;
        }
        for (int k = 0; k < order.size(); k++) {
            int inputIndex = nodes.get(order.get(k));
            rank[inputIndex] = k;
            ordered.add(input.get(inputIndex));
        }

        // ---- 6. 落位 ------------------------------------------------------------
        List<Placement> placements = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            UnifiedModDescriptor descriptor = input.get(i);
            String note;
            if (!included[i]) {
                note = excludeReasons[i] == null ? "未纳入求解" : excludeReasons[i];
            } else if (rank[i] < 0) {
                note = "未排序：处于依赖环中";
            } else {
                note = "";
            }
            placements.add(new Placement(descriptor.modId(), descriptor.version(),
                    descriptor.sourcePath(), included[i], rank[i], note));
        }

        return new ResolutionResult(fw, target, ordered, placements, sortProblems(problems));
    }

    // ------------------------------------------------------------- 依赖校验

    private static void checkDependency(UnifiedModDescriptor owner, Dependency dependency, Framework fw,
                                        Side target, RangeSyntax syntax, Map<String, List<Integer>> idToIndexes,
                                        List<UnifiedModDescriptor> input, boolean[] included,
                                        Set<String> provided, List<Problem> problems) {
        String ownerId = owner.modId();
        String targetId = dependency.modId();
        String subject = ownerId + " -> " + targetId;

        if (targetId == null || targetId.isBlank()) {
            problems.add(Problem.error(subject, "modId",
                    "依赖条目的 modId 为空；声明者 " + owner.sourcePath()));
            return;
        }
        if (!sideApplies(dependency.side(), target)) {
            problems.add(Problem.info(subject, "side",
                    "依赖声明 side=" + dependency.side() + "，目标端 " + target
                            + " 不适用，跳过校验（对齐 FML ModSorter 第 299 行的 isCorrectSide 过滤）"));
            return;
        }

        List<Integer> indexes = idToIndexes.get(targetId);
        List<Integer> active = new ArrayList<>();
        if (indexes != null) {
            for (int index : indexes) {
                if (included[index]) {
                    active.add(index);
                }
            }
        }
        boolean presentInFiles = indexes != null && !indexes.isEmpty();
        boolean providedExternally = provided.contains(targetId);

        if (!presentInFiles && !providedExternally) {
            switch (dependency.kind()) {
                case REQUIRED -> problems.add(Problem.error(subject, "kind",
                        "缺少必需依赖 '" + targetId + "'（声明者 " + owner.sourcePath()
                                + "，声明关键字 \"" + dependency.declaredAs() + "\"）"));
                case OPTIONAL -> problems.add(Problem.info(subject, "kind",
                        "可选依赖 '" + targetId + "' 不存在；Fabric 语义下缺失的可选依赖不阻塞加载"));
                case INCOMPATIBLE -> problems.add(Problem.info(subject, "kind",
                        "不兼容目标 '" + targetId + "' 不存在，冲突不会发生"));
                case DISCOURAGED -> problems.add(Problem.info(subject, "kind",
                        "被 discouraged 的目标 '" + targetId + "' 不存在，无告警"));
                case UNKNOWN -> problems.add(Problem.warn(subject, "kind",
                        "依赖种类未知（declaredAs=\"" + dependency.declaredAs()
                                + "\"，type=\"" + dependency.declaredAs() + "\"），未做任何校验"));
            }
            return;
        }

        if (active.isEmpty()) {
            String sources = describeSources(input, indexes);
            if (providedExternally && !presentInFiles) {
                handleExternal(owner, dependency, subject, problems);
                return;
            }
            switch (dependency.kind()) {
                case REQUIRED -> problems.add(Problem.error(subject, "side",
                        "必需依赖 '" + targetId + "' 存在但已被端侧筛选排除（目标端 " + target + "）："
                                + sources + "；被排除的模组不会加载，该依赖无法满足"));
                case OPTIONAL -> problems.add(Problem.info(subject, "side",
                        "可选依赖 '" + targetId + "' 存在但被端侧筛选排除（目标端 " + target + "）：" + sources));
                case INCOMPATIBLE -> problems.add(Problem.info(subject, "side",
                        "不兼容目标 '" + targetId + "' 存在但被端侧筛选排除，当前目标端不会加载它，冲突不会发生："
                                + sources));
                case DISCOURAGED -> problems.add(Problem.info(subject, "side",
                        "被 discouraged 的目标 '" + targetId + "' 被端侧筛选排除： " + sources));
                case UNKNOWN -> problems.add(Problem.warn(subject, "kind",
                        "依赖种类未知（declaredAs=\"" + dependency.declaredAs() + "\"），且目标被端侧筛选排除："
                                + sources));
            }
            return;
        }

        String rangeText = dependency.versionRange() == null ? "" : dependency.versionRange().trim();
        List<String> rangeAlternatives = dependency.declaredRanges().isEmpty()
                ? (rangeText.isEmpty() ? List.of() : List.of(rangeText))
                : dependency.declaredRanges();

        // 解析失败必须响亮报错并中止本条依赖，绝不把无法求值的范围当作满足。
        List<VersionRange> ranges = new ArrayList<>();
        for (String alternative : rangeAlternatives) {
            String text = alternative == null ? "" : alternative.trim();
            if (text.isEmpty()) {
                continue;
            }
            try {
                ranges.add(VersionRange.parse(text, syntax));
            } catch (VersionParseException e) {
                problems.add(Problem.error(subject, "versionRange",
                        "无法解析版本范围 \"" + text + "\"（语法 " + syntax + "）：" + e.getMessage()
                                + "；拒绝把无法求值的范围当作满足（声明者 " + owner.sourcePath() + "）"));
                return;
            }
        }

        List<String> matched = new ArrayList<>();
        List<String> undecidable = new ArrayList<>();
        List<String> mismatched = new ArrayList<>();
        for (int index : active) {
            UnifiedModDescriptor candidate = input.get(index);
            SemanticVersion version = candidateVersion(candidate);
            String label = candidate.modId() + "@" + version.describe() + " (" + candidate.sourcePath() + ")";
            switch (evaluateUnion(ranges, version)) {
                case MATCH -> matched.add(label);
                case NO_MATCH -> mismatched.add(label);
                case UNDECIDABLE -> undecidable.add(label);
            }
        }

        String rangeLabel = rangeAlternatives.isEmpty()
                ? "(未声明)"
                : "\"" + String.join("\" 或 \"", rangeAlternatives) + "\"";
        boolean fmlFamily = fw == Framework.FORGE || fw == Framework.NEOFORGE;

        switch (dependency.kind()) {
            case REQUIRED -> {
                if (!matched.isEmpty()) {
                    return;
                }
                if (!undecidable.isEmpty()) {
                    problems.add(Problem.error(subject, "versionRange",
                            "必需依赖 '" + targetId + "' 的范围 " + rangeLabel
                                    + " 无法求值：候选 " + String.join("; ", undecidable)
                                    + "（声明者 " + owner.sourcePath() + "）"));
                } else {
                    problems.add(Problem.error(subject, "versionRange",
                            "必需依赖 '" + targetId + "' 版本不满足范围 " + rangeLabel
                                    + "：实际 " + String.join("; ", mismatched)
                                    + "（声明者 " + owner.sourcePath() + "）"));
                }
            }
            case OPTIONAL -> {
                if (!matched.isEmpty()) {
                    return;
                }
                Severity severity = fmlFamily ? Severity.ERROR : Severity.WARN;
                String detail = undecidable.isEmpty()
                        ? "已安装版本不满足范围 " + rangeLabel + "：实际 " + String.join("; ", mismatched)
                        : "范围 " + rangeLabel + " 无法求值：候选 " + String.join("; ", undecidable);
                problems.add(new Problem(severity, subject, "versionRange",
                        "可选依赖 '" + targetId + "' 存在但" + detail
                                + (fmlFamily
                                ? "；FML 11.0.16 ModSorter 把\"已安装的可选依赖版本不符\"升级为加载中止，故记 ERROR"
                                : "；Fabric 语义下可选依赖不阻塞加载，故记 WARN")
                                + "（声明者 " + owner.sourcePath() + "）"));
            }
            case INCOMPATIBLE -> {
                if (!matched.isEmpty()) {
                    problems.add(Problem.error(subject, "kind",
                            "存在不兼容的模组：'" + ownerId + "' 声明与 '" + targetId + "' 不兼容（范围 "
                                    + rangeLabel + "），而实际存在 " + String.join("; ", matched)));
                } else if (!undecidable.isEmpty()) {
                    problems.add(Problem.error(subject, "kind",
                            "无法判定不兼容关系：'" + ownerId + "' 声明与 '" + targetId + "' 不兼容（范围 "
                                    + rangeLabel + "），但候选 " + String.join("; ", undecidable)
                                    + " 无法求值；拒绝把\"判不了\"当成\"不冲突\""));
                }
            }
            case DISCOURAGED -> {
                // 声明方给的原因文本（Fabric 条目的 reason / FML 的 ModVersion.getReason()）
                // 是这条诊断最有价值的部分，模型现在保留它，这里就该显示它。
                String reasonNote = dependency.reason().isEmpty()
                        ? "" : "；声明方给出的原因：" + dependency.reason();
                if (!matched.isEmpty()) {
                    problems.add(Problem.warn(subject, "kind",
                            "存在被 discouraged 的模组：'" + ownerId + "' 建议不要与 '" + targetId
                                    + "' 同时使用（范围 " + rangeLabel + "），而实际存在 "
                                    + String.join("; ", matched) + reasonNote
                                    + "；不阻塞加载（对齐 FML DependencyType.DISCOURAGED）"));
                } else if (!undecidable.isEmpty()) {
                    problems.add(Problem.warn(subject, "kind",
                            "被 discouraged 的目标 '" + targetId + "' 范围 " + rangeLabel
                                    + " 无法求值：候选 " + String.join("; ", undecidable) + reasonNote));
                }
            }
            case UNKNOWN -> problems.add(Problem.warn(subject, "kind",
                    "依赖种类未知（declaredAs=\"" + dependency.declaredAs()
                            + "\"），未做校验；目标存在：" + String.join("; ", matched)
                            + (mismatched.isEmpty() ? "" : String.join("; ", mismatched))));
        }
    }

    /**
     * 对"范围析取集合"（Fabric 的版本范围数组语义：任一满足即满足）求值。
     *
     * <p>空集合表示"未声明范围"，一律视为 {@link VersionRange.Verdict#MATCH}（与旧行为一致）。
     * 只要有一个可选范围匹配就是 MATCH；全部不匹配才是 NO_MATCH；只有在"没有匹配、
     * 但有可选范围判不了"时才给出 UNDECIDABLE —— 也就是说"判得了的否定"优先于"判不了的犹豫"，
     * 不会因为数组里夹了一个模板范围就整条依赖都算作无法验证。
     */
    private static VersionRange.Verdict evaluateUnion(List<VersionRange> ranges, SemanticVersion version) {
        if (ranges.isEmpty()) {
            return VersionRange.Verdict.MATCH;
        }
        boolean undecidable = false;
        for (VersionRange range : ranges) {
            switch (range.evaluate(version)) {
                case MATCH -> {
                    return VersionRange.Verdict.MATCH;
                }
                case UNDECIDABLE -> undecidable = true;
                case NO_MATCH -> {
                    // 继续看下一个可选范围。
                }
            }
        }
        return undecidable ? VersionRange.Verdict.UNDECIDABLE : VersionRange.Verdict.NO_MATCH;
    }

    private static void handleExternal(UnifiedModDescriptor owner, Dependency dependency,
                                       String subject, List<Problem> problems) {
        String targetId = dependency.modId();
        List<String> rangeAlternatives = dependency.declaredRanges();
        String rangeText = rangeAlternatives.isEmpty() ? "" : String.join(" || ", rangeAlternatives);
        String rangeNote = rangeText.isEmpty() ? ""
                : "；声明的版本范围 \"" + rangeText + "\" 无法校验（版本未知）";
        switch (dependency.kind()) {
            case REQUIRED -> problems.add(new Problem(
                    rangeText.isEmpty() ? Severity.INFO : Severity.WARN, subject, "kind",
                    "必需依赖 '" + targetId + "' 由加载器/游戏本体提供（不在文件扫描结果中），存在性视为满足"
                            + rangeNote + "；声明者 " + owner.sourcePath()));
            case OPTIONAL -> problems.add(Problem.info(subject, "kind",
                    "可选依赖 '" + targetId + "' 由加载器/游戏本体提供" + rangeNote));
            case INCOMPATIBLE -> problems.add(Problem.error(subject, "kind",
                    "不兼容声明指向加载器/游戏本体提供的 '" + targetId + "'，而它确实在场，冲突成立"
                            + rangeNote + "；声明者 " + owner.sourcePath()));
            case DISCOURAGED -> problems.add(Problem.warn(subject, "kind",
                    "被 discouraged 的目标 '" + targetId + "' 由加载器/游戏本体提供，确实在场" + rangeNote));
            case UNKNOWN -> problems.add(Problem.warn(subject, "kind",
                    "依赖种类未知（declaredAs=\"" + dependency.declaredAs() + "\"），未做校验" + rangeNote));
        }
    }

    private static SemanticVersion candidateVersion(UnifiedModDescriptor descriptor) {
        String version = descriptor.version();
        if (version == null || version.isBlank()) {
            return SemanticVersion.missing();
        }
        try {
            return SemanticVersion.parse(version);
        } catch (VersionParseException e) {
            return SemanticVersion.opaque(version);
        }
    }

    private static String describeSources(List<UnifiedModDescriptor> input, List<Integer> indexes) {
        if (indexes == null || indexes.isEmpty()) {
            return "(无)";
        }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < indexes.size(); k++) {
            if (k > 0) {
                sb.append(", ");
            }
            UnifiedModDescriptor descriptor = input.get(indexes.get(k));
            sb.append(descriptor.modId()).append('@')
                    .append(descriptor.version().isEmpty() ? "?" : descriptor.version())
                    .append(" (").append(descriptor.sourcePath()).append(')');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------- 端侧语义

    /** 目标端是否让该依赖生效（对齐 FML {@code DependencySide.isCorrectSide()}）。 */
    static boolean sideApplies(Side dependencySide, Side target) {
        if (dependencySide == null || dependencySide == Side.UNKNOWN
                || dependencySide == Side.ANY || dependencySide == Side.COMMON) {
            // UNKNOWN 不得静默跳过：元数据没表态时按"生效"处理，宁严不松。
            return true;
        }
        if (target == Side.UNKNOWN || target == Side.COMMON || target == Side.ANY) {
            return true;
        }
        if (dependencySide == Side.CLIENT) {
            return target == Side.CLIENT || target == Side.INTEGRATED_SERVER;
        }
        if (dependencySide == Side.DEDICATED_SERVER) {
            return target == Side.DEDICATED_SERVER;
        }
        if (dependencySide == Side.INTEGRATED_SERVER) {
            return target == Side.INTEGRATED_SERVER;
        }
        return true;
    }

    /** 该模组是否因端侧约束不加载；返回 null 表示加载。 */
    static String exclusionReason(Side environment, Side target) {
        if (environment == null || target == null || target == Side.UNKNOWN
                || target == Side.COMMON || target == Side.ANY) {
            return null;
        }
        if (target == Side.DEDICATED_SERVER && environment == Side.CLIENT) {
            return "客户端专属模组不会在专用服务端加载";
        }
        if (target == Side.CLIENT && environment == Side.DEDICATED_SERVER) {
            return "服务端专属模组不会在客户端加载";
        }
        if (target == Side.INTEGRATED_SERVER && environment == Side.DEDICATED_SERVER) {
            return "服务端专属模组不会在客户端（含集成服务器）加载";
        }
        return null;
    }

    // ------------------------------------------------------------- 排序辅助

    /**
     * 稳定破平局键。
     *
     * <p>平台依据：Fabric {@code ModResolver.findCompatibleSet} 最后执行
     * {@code uniqueSelectedMods.sort(Comparator.comparing(ModCandidateImpl::getId))}，即按 id 字典序；
     * FML {@code ModSorter.sort} 用 {@code TopologicalSort.topologicalSort(graph, Comparator.comparing(infos::get))}，
     * 其中 {@code infos} 是**发现次序**计数器。因此破平局键按框架区分，
     * 保证同一输入永远得到同一顺序（可复现）。
     */
    private static Comparator<Integer> tieBreaker(List<UnifiedModDescriptor> input,
                                                  List<Integer> nodes, Framework framework) {
        return (a, b) -> {
            UnifiedModDescriptor left = input.get(nodes.get(a));
            UnifiedModDescriptor right = input.get(nodes.get(b));
            if (framework.isFabricFamily()) {
                int byId = left.modId().compareTo(right.modId());
                if (byId != 0) {
                    return byId;
                }
            }
            int byOrder = Integer.compare(nodes.get(a), nodes.get(b));
            if (byOrder != 0) {
                return byOrder;
            }
            return left.modId().compareTo(right.modId());
        };
    }

    /**
     * 抽取并报告依赖环。残留子图（Kahn 未能排出的部分）恰是环的并集；
     * 这里逐个走出一条具体路径，报出 {@code a -> b -> c -> a} 形式的消息。
     */
    private static void reportCycles(Set<Integer> residual, boolean[][] adj,
                                     List<UnifiedModDescriptor> input, List<Integer> nodes,
                                     Comparator<Integer> tie, List<Problem> problems) {
        while (!residual.isEmpty()) {
            int start = residual.stream().min(tie).orElseThrow();
            List<Integer> path = new ArrayList<>();
            Map<Integer, Integer> seen = new HashMap<>();
            int current = start;
            List<Integer> cycle = null;
            while (true) {
                Integer position = seen.get(current);
                if (position != null) {
                    cycle = new ArrayList<>(path.subList(position, path.size()));
                    break;
                }
                if (!residual.contains(current)) {
                    residual.remove(start);
                    break;
                }
                seen.put(current, path.size());
                path.add(current);
                Integer next = null;
                for (int v = 0; v < adj.length; v++) {
                    if (adj[current][v] && residual.contains(v)
                            && (next == null || tie.compare(v, next) < 0)) {
                        next = v;
                    }
                }
                if (next == null) {
                    residual.remove(current);
                    break;
                }
                current = next;
            }
            if (cycle == null || cycle.isEmpty()) {
                continue;
            }
            residual.removeAll(cycle);
            StringBuilder sb = new StringBuilder();
            for (int node : cycle) {
                sb.append(label(input, nodes, node)).append(" -> ");
            }
            sb.append(label(input, nodes, cycle.get(0)));
            problems.add(Problem.error("cycle", "cycle",
                    "检测到依赖排序环（" + cycle.size() + " 个模组）：" + sb
                            + "；环上的模组无法确定加载顺序，必须由模组作者修正 ordering 声明"));
        }
    }

    private static String label(List<UnifiedModDescriptor> input, List<Integer> nodes, int node) {
        UnifiedModDescriptor descriptor = input.get(nodes.get(node));
        return descriptor.modId() + "@"
                + (descriptor.version().isEmpty() ? "?" : descriptor.version());
    }

    private static List<Problem> sortProblems(List<Problem> problems) {
        List<Problem> sorted = new ArrayList<>(problems);
        sorted.sort(Comparator
                .comparingInt((Problem p) -> p.severity().ordinal())
                .thenComparing(Problem::subject)
                .thenComparing(Problem::field)
                .thenComparing(Problem::message));
        return List.copyOf(sorted);
    }
}
