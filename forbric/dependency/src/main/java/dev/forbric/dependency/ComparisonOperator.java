package dev.forbric.dependency;

/**
 * Fabric {@code VersionComparisonOperator} 的复刻（含求值语义）。
 *
 * <p>声明顺序即前缀匹配顺序（长前缀在前），与 Fabric 的
 * {@code VersionComparisonOperator.values()} 注释 "order is important to match the longest substring" 一致。
 *
 * <p>关键点：Fabric 在**解析期**就拒绝"非语义版本 + 排他运算符"的组合，
 * 在**求值期**对"任一侧非语义版本"退化为友好字符串相等比较（{@code minInclusive || maxInclusive} 时）
 * 或直接返回 false。本实现把后者的 false 改判为
 * {@link VersionRange.Verdict#UNDECIDABLE}，以便上层**大声报错**而不是把它当成"版本不符"。
 */
public enum ComparisonOperator {

    /** {@code >=v}：最小边界含。 */
    GREATER_EQUAL(">=", true, false),
    /** {@code <=v}：最大边界含。 */
    LESS_EQUAL("<=", false, true),
    /** {@code >v}：排他下界。 */
    GREATER(">", false, false),
    /** {@code <v}：排他上界。 */
    LESS("<", false, false),
    /** {@code =v} 或无运算符：精确匹配。 */
    EQUAL("=", true, true),
    /** {@code ~v}：同 major.minor（Fabric 的 SAME_TO_NEXT_MINOR）。 */
    SAME_TO_NEXT_MINOR("~", true, false),
    /** {@code ^v}：同 major（Fabric 的 SAME_TO_NEXT_MAJOR）。 */
    SAME_TO_NEXT_MAJOR("^", true, false);

    private final String serialized;
    private final boolean minInclusive;
    private final boolean maxInclusive;

    ComparisonOperator(String serialized, boolean minInclusive, boolean maxInclusive) {
        this.serialized = serialized;
        this.minInclusive = minInclusive;
        this.maxInclusive = maxInclusive;
    }

    public String serialized() {
        return serialized;
    }

    public boolean isMinInclusive() {
        return minInclusive;
    }

    public boolean isMaxInclusive() {
        return maxInclusive;
    }

    /** 至少一侧边界是"含"的运算符才能在非语义版本上求值（Fabric 的解析期规则）。 */
    public boolean acceptsOpaqueBound() {
        return minInclusive || maxInclusive;
    }

    /**
     * 对一个候选版本求值。
     *
     * @param candidate 被检查的版本（候选模组的版本）
     * @param bound     运算符右侧的参考版本
     */
    public VersionRange.Verdict test(SemanticVersion candidate, SemanticVersion bound) {
        boolean bothSemantic = candidate.isSemantic() && bound.isSemantic();
        boolean equalStrings = candidate.friendlyString().equals(bound.friendlyString());
        switch (this) {
            case GREATER_EQUAL:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) >= 0)
                        : verdict(equalStrings);
            case LESS_EQUAL:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) <= 0)
                        : verdict(equalStrings);
            case EQUAL:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) == 0)
                        : verdict(equalStrings);
            case GREATER:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) > 0)
                        : VersionRange.Verdict.UNDECIDABLE;
            case LESS:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) < 0)
                        : VersionRange.Verdict.UNDECIDABLE;
            case SAME_TO_NEXT_MINOR:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) >= 0
                                && candidate.component(0) == bound.component(0)
                                && candidate.component(1) == bound.component(1))
                        : verdict(equalStrings);
            case SAME_TO_NEXT_MAJOR:
                return bothSemantic
                        ? verdict(candidate.compareTo(bound) >= 0
                                && candidate.component(0) == bound.component(0))
                        : verdict(equalStrings);
            default:
                throw new IllegalStateException("未处理的运算符: " + this);
        }
    }

    private static VersionRange.Verdict verdict(boolean matched) {
        return matched ? VersionRange.Verdict.MATCH : VersionRange.Verdict.NO_MATCH;
    }
}
