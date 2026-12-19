package dev.forbric.dependency;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个版本范围：**若干可选区间的并集**，每个区间内部是合取。
 *
 * <p>求值是三值的，这是本类的核心设计：
 * <ul>
 *   <li>{@link Verdict#MATCH}：确定满足；</li>
 *   <li>{@link Verdict#NO_MATCH}：确定不满足；</li>
 *   <li>{@link Verdict#UNDECIDABLE}：**无法求值**——例如边界是 {@code @FORGE_SPEC_VERSION@}
 *       这类未展开的 Gradle 模板，或候选版本是 {@code ${version}} 这类不透明版本，
 *       而又需要真正的排序比较。</li>
 * </ul>
 * 之所以不把 {@code UNDECIDABLE} 折叠成 {@code false}：一个"求不了值"的必需依赖
 * 必须被报告为 ERROR，而不是伪装成"版本不符"甚至"满足"。
 */
public final class VersionRange {

    /** 三值求值结果。 */
    public enum Verdict {
        /** 确定满足。 */
        MATCH,
        /** 确定不满足。 */
        NO_MATCH,
        /** 无法求值（边界或候选版本不是语义版本，且该运算符需要排序比较）。 */
        UNDECIDABLE
    }

    /** 内部匹配器。 */
    private interface Matcher {
        Verdict test(SemanticVersion candidate);
    }

    /** 恒真（{@code *}、空范围、Maven 软要求）。 */
    private static final Matcher ALWAYS = candidate -> Verdict.MATCH;

    private final String text;
    private final RangeSyntax syntax;
    private final List<Matcher> alternatives;
    private final String recommended;
    private final boolean soft;

    private VersionRange(String text, RangeSyntax syntax, List<Matcher> alternatives,
                         String recommended, boolean soft) {
        this.text = text;
        this.syntax = syntax;
        this.alternatives = List.copyOf(alternatives);
        this.recommended = recommended;
        this.soft = soft;
    }

    /** 任意版本。 */
    public static VersionRange any() {
        return new VersionRange("*", RangeSyntax.FABRIC, List.of(ALWAYS), null, false);
    }

    /** 按指定语法解析。 */
    public static VersionRange parse(String text, RangeSyntax syntax) throws VersionParseException {
        RangeSyntax effective = syntax == null ? RangeSyntax.AUTO : syntax;
        if (effective == RangeSyntax.AUTO) {
            effective = sniff(text);
        }
        return switch (effective) {
            case FABRIC -> parseFabric(text);
            case MAVEN -> parseMaven(text);
            case AUTO -> throw new IllegalStateException("AUTO 应在嗅探后消解");
        };
    }

    /** AUTO 嗅探规则，见 {@link RangeSyntax#AUTO}。 */
    public static RangeSyntax sniff(String text) {
        String t = text == null ? "" : text.trim();
        if (t.startsWith("[") || t.startsWith("(")) {
            return RangeSyntax.MAVEN;
        }
        return RangeSyntax.FABRIC;
    }

    // --------------------------------------------------------------- Fabric

    /**
     * Fabric {@code VersionPredicateParser} 的复刻。
     *
     * <p>额外支持 {@code ||}：描述符层把 {@code fabric.mod.json} 的"版本范围数组"
     * 编码成 {@code "a || b"}（{@code FabricModJsonParser.rangeText} 用 {@code String.join(" || ", parts)}），
     * 而 Fabric 原生语义正是"数组内任一谓词满足即可"。这里把该编码还原为并集，
     * 否则真实数据（例如 iris 的 {@code "sodium": ["0.9.x"]}）只能靠猜。
     */
    public static VersionRange parseFabric(String text) throws VersionParseException {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() || t.equals("*")) {
            return any();
        }
        List<Matcher> alternatives = new ArrayList<>();
        for (String group : t.split("\\s*\\|\\|\\s*")) {
            List<Term> terms = new ArrayList<>();
            for (String rawToken : group.trim().split("\\s+")) {
                String s = rawToken.trim();
                if (s.isEmpty() || s.equals("*")) {
                    continue;
                }
                ComparisonOperator operator = ComparisonOperator.EQUAL;
                for (ComparisonOperator candidate : ComparisonOperator.values()) {
                    if (s.startsWith(candidate.serialized())) {
                        operator = candidate;
                        s = s.substring(candidate.serialized().length());
                        break;
                    }
                }
                if (s.isEmpty()) {
                    throw new VersionParseException(
                            "运算符 '" + operator.serialized() + "' 后缺少版本: " + text);
                }
                SemanticVersion version = SemanticVersion.parse(s);
                if (version.isSemantic() && version.hasWildcard()) {
                    if (operator != ComparisonOperator.EQUAL) {
                        throw new VersionParseException(
                                "通配版本（.x）只能与 '=' 或无运算符配合: " + text);
                    }
                    int count = version.componentCount();
                    if (count <= 1) {
                        throw new VersionParseException("通配位置非法: " + version + " 于 " + text);
                    }
                    int[] base = new int[count - 1];
                    for (int i = 0; i < base.length; i++) {
                        base[i] = version.component(i);
                    }
                    if (count > 3) {
                        // a.b.c.x -> >=a.b.c- <a.b.(c+1)-
                        terms.add(new Term(ComparisonOperator.GREATER_EQUAL,
                                SemanticVersion.of(base, "", version.build())));
                        int[] next = base.clone();
                        next[next.length - 1]++;
                        version = SemanticVersion.of(next, "", null);
                        operator = ComparisonOperator.LESS;
                    } else {
                        // a.x -> ^a-, a.b.x -> ~a.b-
                        version = SemanticVersion.of(base, "", version.build());
                        operator = count == 2
                                ? ComparisonOperator.SAME_TO_NEXT_MAJOR
                                : ComparisonOperator.SAME_TO_NEXT_MINOR;
                    }
                } else if (!version.isSemantic()) {
                    if (!operator.acceptsOpaqueBound()) {
                        throw new VersionParseException("非语义版本 '" + s
                                + "' 不能与排他运算符 '" + operator.serialized() + "' 组合: " + text);
                    }
                    operator = ComparisonOperator.EQUAL;
                }
                terms.add(new Term(operator, version));
            }
            if (!terms.isEmpty()) {
                alternatives.add(new FabricTerms(terms));
            }
        }
        if (alternatives.isEmpty()) {
            return any();
        }
        return new VersionRange(text, RangeSyntax.FABRIC, alternatives, null, false);
    }

    // ---------------------------------------------------------------- Maven

    /**
     * Maven {@code VersionRange} 语法的复刻。
     *
     * <p>区间求值使用 {@link MavenVersion}（Maven {@code ComparableVersion} 的语义），
     * **不是** Fabric 语义版本——两者对 {@code 1.30.0-1143} 这类真实版本给出相反结论，
     * 见 {@link MavenVersion} 的说明。
     *
     * <p>与 Maven 的差异（刻意，且是 fail-loudly 的核心）：
     * Maven 的 {@code ComparableVersion} 能接受任意字符串并把 {@code @X@} 也排出一个顺序，
     * 本实现要求边界"长得像版本"（{@link MavenVersion#isVersionShape}）；
     * 否则该区间在求值时返回 {@link Verdict#UNDECIDABLE}，由上层报 ERROR。
     * 这正是真实数据里 {@code [@FORGE_SPEC_VERSION@,)}（未展开的模板）必须被拒绝
     * 而不是被当成"范围满足"的原因。
     */
    public static VersionRange parseMaven(String text) throws VersionParseException {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            throw new VersionParseException("Maven 版本范围为空");
        }
        if (t.equals("*")) {
            return new VersionRange(text, RangeSyntax.MAVEN, List.of(ALWAYS), null, false);
        }
        if (!t.startsWith("[") && !t.startsWith("(")) {
            // 裸版本 = Maven 软要求：任意版本都满足，仅记录推荐版本。
            //
            // 但"软要求"只对**可识别的版本**成立。Maven 的 ComparableVersion 能吃掉任意字符串
            // （例如把 ">=" 也排出一个顺序），本实现刻意拒绝：一个连版本都读不出来的裸文本
            // 若被当成"任意版本都满足"，就是最危险的静默通过。
            if (!MavenVersion.isVersionShape(t)) {
                throw new VersionParseException("Maven 软要求（裸版本）\"" + t
                        + "\" 不是可识别的版本外形；拒绝把无法识别的范围当作\"任意版本都满足\"");
            }
            return new VersionRange(text, RangeSyntax.MAVEN, List.of(ALWAYS), t, true);
        }
        List<Matcher> alternatives = new ArrayList<>();
        int index = 0;
        while (index < t.length()) {
            char c = t.charAt(index);
            if (c == '[' || c == '(') {
                int end = -1;
                for (int i = index + 1; i < t.length(); i++) {
                    char e = t.charAt(i);
                    if (e == ']' || e == ')') {
                        end = i;
                        break;
                    }
                    if (e == '[' || e == '(') {
                        throw new VersionParseException("Maven 范围不支持嵌套括号: " + text);
                    }
                }
                if (end < 0) {
                    throw new VersionParseException("Maven 范围缺少闭合括号: " + text);
                }
                boolean lowerInclusive = c == '[';
                boolean upperInclusive = t.charAt(end) == ']';
                alternatives.add(parseMavenBody(t.substring(index + 1, end),
                        lowerInclusive, upperInclusive, text));
                index = end + 1;
            } else if (c == ',' || Character.isWhitespace(c)) {
                index++;
            } else {
                throw new VersionParseException("Maven 范围中出现无法识别的内容 '" + c
                        + "'（位置 " + index + "）: " + text);
            }
        }
        if (alternatives.isEmpty()) {
            throw new VersionParseException("Maven 范围没有可用区间: " + text);
        }
        return new VersionRange(text, RangeSyntax.MAVEN, alternatives, null, false);
    }

    private static Matcher parseMavenBody(String body, boolean lowerInclusive,
                                          boolean upperInclusive, String text)
            throws VersionParseException {
        int comma = body.indexOf(',');
        if (comma < 0) {
            if (!lowerInclusive || !upperInclusive) {
                throw new VersionParseException("单版本区间必须写成 [v] 双闭形式: ["
                        + body + "] 于 " + text);
            }
            if (body.trim().isEmpty()) {
                throw new VersionParseException("单版本区间缺少版本: [" + body + "] 于 " + text);
            }
            MavenBound single = new MavenBound(MavenVersion.parse(body.trim()), true);
            return new MavenBounds(single, single);
        }
        MavenBound lower = parseBound(body.substring(0, comma), lowerInclusive);
        MavenBound upper = parseBound(body.substring(comma + 1), upperInclusive);
        return new MavenBounds(lower, upper);
    }

    /** 解析一个边界；空串表示开区间（返回 null）。内嵌的 {@code [ { ( } ]} 记号按 Maven 规则覆盖区间开闭。 */
    private static MavenBound parseBound(String rawText, boolean defaultInclusive)
            throws VersionParseException {
        String s = rawText.trim();
        boolean inclusive = defaultInclusive;
        if (s.startsWith("[") || s.startsWith("{")) {
            inclusive = s.startsWith("[");
            s = s.substring(1).trim();
        } else if (s.startsWith("(")) {
            inclusive = false;
            s = s.substring(1).trim();
        }
        if (s.endsWith("]") || s.endsWith("}")) {
            inclusive = s.endsWith("]");
            s = s.substring(0, s.length() - 1).trim();
        } else if (s.endsWith(")")) {
            inclusive = false;
            s = s.substring(0, s.length() - 1).trim();
        }
        if (s.isEmpty()) {
            return null;
        }
        // 边界本身合法性在这里就检查：不是版本外形 → 留成"无法求值"的哨兵，由 test() 报 UNDECIDABLE。
        // （不能直接抛异常：[@FORGE_SPEC_VERSION@,) 是**语法合法但无法求值**的范围，
        //   上层给出的原因必须区分"解析失败"与"求值失败"。）
        return new MavenBound(MavenVersion.isVersionShape(s) ? MavenVersion.parse(s) : null, inclusive);
    }

    // ------------------------------------------------------------- 求值与报告

    /** 对候选版本求值。 */
    public Verdict evaluate(SemanticVersion candidate) {
        if (candidate == null) {
            return Verdict.UNDECIDABLE;
        }
        Verdict result = Verdict.NO_MATCH;
        for (Matcher matcher : alternatives) {
            Verdict verdict = matcher.test(candidate);
            if (verdict == Verdict.MATCH) {
                return Verdict.MATCH;
            }
            if (verdict == Verdict.UNDECIDABLE) {
                result = Verdict.UNDECIDABLE;
            }
        }
        return result;
    }

    /** 对候选版本文本求值。 */
    public Verdict evaluateText(String candidate) {
        try {
            return evaluate(SemanticVersion.parse(candidate));
        } catch (VersionParseException e) {
            return Verdict.UNDECIDABLE;
        }
    }

    /** 是否"无约束"（{@code *} 或 Maven 软要求）。 */
    public boolean isAny() {
        return alternatives.size() == 1 && alternatives.get(0) == ALWAYS;
    }

    /** Maven 软要求（裸版本）：任意版本都满足，只记录推荐版本。 */
    public boolean isSoftRequirement() {
        return soft;
    }

    /** 软要求记录的推荐版本原文；非软要求为 null。 */
    public String recommended() {
        return recommended;
    }

    public String text() {
        return text;
    }

    public RangeSyntax syntax() {
        return syntax;
    }

    @Override
    public String toString() {
        return text + " (" + syntax + (soft ? ", 软要求" : "") + ")";
    }

    // ------------------------------------------------------------- 内部类型

    /** 一条运算符 + 参考版本。 */
    private record Term(ComparisonOperator operator, SemanticVersion version) {
        Verdict test(SemanticVersion candidate) {
            return operator.test(candidate, version);
        }
    }

    /** Fabric 语义：一组 term 的合取。 */
    private record FabricTerms(List<Term> terms) implements Matcher {
        @Override
        public Verdict test(SemanticVersion candidate) {
            Verdict result = Verdict.MATCH;
            for (Term term : terms) {
                Verdict verdict = term.test(candidate);
                if (verdict == Verdict.NO_MATCH) {
                    return Verdict.NO_MATCH;
                }
                if (verdict == Verdict.UNDECIDABLE) {
                    result = Verdict.UNDECIDABLE;
                }
            }
            return result;
        }
    }

    /** Maven 语义：一个上下界区间；任一侧为 null 表示无界。 */
    private record MavenBounds(MavenBound lower, MavenBound upper) implements Matcher {
        @Override
        public Verdict test(SemanticVersion candidate) {
            String raw = candidate.raw();
            if (!MavenVersion.isVersionShape(raw)) {
                return Verdict.UNDECIDABLE;
            }
            if (lower != null && lower.version() == null) {
                return Verdict.UNDECIDABLE;
            }
            if (upper != null && upper.version() == null) {
                return Verdict.UNDECIDABLE;
            }
            MavenVersion version = MavenVersion.parse(raw);
            if (lower != null) {
                int compare = version.compareTo(lower.version());
                if (compare < 0 || (compare == 0 && !lower.inclusive())) {
                    return Verdict.NO_MATCH;
                }
            }
            if (upper != null) {
                int compare = version.compareTo(upper.version());
                if (compare > 0 || (compare == 0 && !upper.inclusive())) {
                    return Verdict.NO_MATCH;
                }
            }
            return Verdict.MATCH;
        }
    }

    /** 一个 Maven 区间边界；{@code version} 为 null 表示"边界不是可识别的版本"（求值为 UNDECIDABLE）。 */
    private record MavenBound(MavenVersion version, boolean inclusive) {
    }
}
