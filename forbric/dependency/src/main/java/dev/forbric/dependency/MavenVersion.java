package dev.forbric.dependency;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Maven {@code ComparableVersion} 的复刻，**只用于 {@link RangeSyntax#MAVEN} 的区间求值**。
 *
 * <h2>为什么必须单独有一套</h2>
 * 真实已发布模组把 {@code 1.30.0-1143}（CyclopsCore / IntegratedDynamics 系列）写成依赖
 * {@code versionRange="[1.30.0,)"}。两套排序给出**相反**结论：
 * <ul>
 *   <li>Maven：{@code -} 之后的纯数字是一个额外数值分量，所以 {@code 1.30.0-1143 > 1.30.0} → <b>满足</b>；</li>
 *   <li>Fabric 语义版本：{@code 1143} 是预发布标识，所以 {@code 1.30.0-1143 < 1.30.0} → <b>不满足</b>。</li>
 * </ul>
 * 若对 FML 侧也用 Fabric 语义版本求值，就会对真实存在的 NeoForge 模组产生**假 ERROR**。
 * 因此这里按平台分别求值，并把这个差异写进 {@code ComparisonOperator} / {@link VersionRange} 的文档。
 *
 * <h2>实现的模型（扁平化）</h2>
 * 把版本切成 item 序列：分离符为 {@code .} {@code _} {@code -}；连续数字 → 数值 item；
 * 连续非数字 → 限定符 item。比较时逐位比较，缺位按 Maven 规则补 null：
 * 数值 item 对 null 取 {@code signum}（因此 {@code 1.0.1 > 1.0}、{@code 1.0 == 1.0.0}）；
 * 限定符 item 对 null 比较"限定符排名 vs 发布版排名"（因此 {@code 1.0-alpha < 1.0 < 1.0-sp}）；
 * 数值 item 恒大于限定符 item（因此 {@code 1.0-1 > 1.0-alpha}）。
 * 限定符排名采用 Maven 的 {@code alpha < beta < milestone < rc < snapshot < 发布版 < sp}；
 * 未识别的限定符排在 {@code sp} 之后（这也是 {@code 1.0-rc1 > 1.0} 这个 Maven 怪癖的来源）。
 *
 * <h2>刻意不实现的部分</h2>
 * Maven 在 {@code -} 处会建立**嵌套子列表**，本实现是扁平的。对现实中的模组版本
 * （数字分量 + 单个限定符 + 可选尾随数字）两者结论一致；差异只会出现在
 * 形如 {@code 1.0-alpha-1} 与 {@code 1.0.1.2} 交替嵌套的构造上。
 * 另外 {@code +} 之后的构建元数据被截断丢弃（与语义版本一致，Maven 本身会把它当普通字符）。
 */
public final class MavenVersion implements Comparable<MavenVersion> {

    private static final List<String> QUALIFIERS =
            List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");
    /** 发布版（空限定符）在 {@link #QUALIFIERS} 中的下标，与 Maven 的 RELEASE_VERSION_INDEX 一致。 */
    private static final String RELEASE_INDEX = String.valueOf(QUALIFIERS.indexOf(""));
    private static final String UNKNOWN_QUALIFIER_PREFIX = QUALIFIERS.size() + "-";

    private final String raw;
    private final List<Item> items;

    private MavenVersion(String raw, List<Item> items) {
        this.raw = raw;
        this.items = List.copyOf(items);
    }

    /**
     * 该文本是否"长得像 Maven 版本"。
     *
     * <p>只允许 {@code [0-9A-Za-z._+]}、必须含至少一个数字、且必须以字母或数字开头。
     * 这样 {@code 1.30.0-1143}、{@code 21.10.0-beta}、{@code v1.0} 都合格，
     * 而 {@code @FORGE_SPEC_VERSION@}、{@code ${version}}、{@code >=} 都不合格——
     * 不合格的一律返回 {@link VersionRange.Verdict#UNDECIDABLE}，由上层大声报错，
     * 绝不当作"满足"（这一点刻意偏离 Maven 的 {@code ComparableVersion}：它能吃掉任意字符串）。
     */
    public static boolean isVersionShape(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return false;
        }
        char first = t.charAt(0);
        if (!Character.isLetterOrDigit(first)) {
            return false;
        }
        boolean hasDigit = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isDigit(c)) {
                hasDigit = true;
                continue;
            }
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '.' || c == '-' || c == '_' || c == '+';
            if (!allowed) {
                return false;
            }
        }
        return hasDigit;
    }

    /**
     * 解析一个 Maven 版本。
     *
     * @throws IllegalArgumentException 当文本不符合 {@link #isVersionShape}
     */
    public static MavenVersion parse(String text) {
        if (!isVersionShape(text)) {
            throw new IllegalArgumentException("不是 Maven 版本外形: " + text);
        }
        String value = text.trim();
        int plus = value.indexOf('+');
        if (plus >= 0) {
            value = value.substring(0, plus);
        }
        return new MavenVersion(text.trim(), tokenize(value));
    }

    private static List<Item> tokenize(String value) {
        String v = value.toLowerCase(Locale.ROOT);
        List<Item> items = new ArrayList<>();
        int index = 0;
        int length = v.length();
        while (index < length) {
            char c = v.charAt(index);
            if (c == '.' || c == '-' || c == '_') {
                index++;
                continue;
            }
            if (Character.isDigit(c)) {
                int end = index;
                while (end < length && Character.isDigit(v.charAt(end))) {
                    end++;
                }
                items.add(new IntItem(new BigInteger(v.substring(index, end))));
                index = end;
            } else {
                int end = index;
                while (end < length && !Character.isDigit(v.charAt(end))
                        && v.charAt(end) != '.' && v.charAt(end) != '-' && v.charAt(end) != '_') {
                    end++;
                }
                if (end == index) {
                    end = index + 1;
                }
                items.add(new StrItem(v.substring(index, end)));
                index = end;
            }
        }
        return items;
    }

    /** 原始文本。 */
    public String raw() {
        return raw;
    }

    /** 切出的 item 数（用于诊断）。 */
    public int itemCount() {
        return items.size();
    }

    @Override
    public int compareTo(MavenVersion other) {
        int max = Math.max(items.size(), other.items.size());
        for (int i = 0; i < max; i++) {
            Item left = i < items.size() ? items.get(i) : null;
            Item right = i < other.items.size() ? other.items.get(i) : null;
            int result;
            if (left == null) {
                result = right == null ? 0 : -compareToNull(right);
            } else {
                result = compareItems(left, right);
            }
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private static int compareItems(Item left, Item right) {
        if (right == null) {
            return compareToNull(left);
        }
        if (left instanceof IntItem leftInt && right instanceof IntItem rightInt) {
            return leftInt.value().compareTo(rightInt.value());
        }
        if (left instanceof StrItem leftStr && right instanceof StrItem rightStr) {
            int byQualifier = qualifierIndex(leftStr.value()).compareTo(qualifierIndex(rightStr.value()));
            if (byQualifier != 0) {
                return byQualifier;
            }
            return leftStr.value().compareTo(rightStr.value());
        }
        // 数值 item 恒大于限定符 item（Maven: 1.0-1 > 1.0-alpha）
        return left instanceof IntItem ? 1 : -1;
    }

    private static int compareToNull(Item item) {
        if (item instanceof IntItem integer) {
            return integer.value().signum();
        }
        if (item instanceof StrItem string) {
            return qualifierIndex(string.value()).compareTo(RELEASE_INDEX);
        }
        return 0;
    }

    private static String qualifierIndex(String qualifier) {
        String lower = qualifier.toLowerCase(Locale.ROOT);
        int index = QUALIFIERS.indexOf(lower);
        return index >= 0 ? String.valueOf(index) : UNKNOWN_QUALIFIER_PREFIX + lower;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof MavenVersion other)) {
            return false;
        }
        return compareTo(other) == 0;
    }

    @Override
    public int hashCode() {
        return raw.toLowerCase(Locale.ROOT).hashCode();
    }

    @Override
    public String toString() {
        return raw;
    }

    private sealed interface Item permits IntItem, StrItem {
    }

    private record IntItem(BigInteger value) implements Item {
    }

    private record StrItem(String value) implements Item {
    }
}
