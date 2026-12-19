package dev.forbric.dependency;

import java.util.Arrays;
import java.util.StringTokenizer;
import java.util.regex.Pattern;

/**
 * 依赖求解所用的版本类型：语义版本的超集 + 不可比较的"不透明版本"。
 *
 * <p>语义规则直接对齐 Fabric Loader 的 {@code SemanticVersionImpl}（这是三家平台里唯一
 * 有公开、可复刻语义的版本类型；FML 用的是 Maven {@code ComparableVersion}，见
 * {@link RangeSyntax#MAVEN} 的说明与 {@link VersionRange} 的 {@code UNDECIDABLE} 处理）：
 *
 * <ul>
 *   <li>版本核心是任意个以 {@code .} 分隔的**非负整数**分量，至少 1 个（{@code 26}、{@code 26.2}、{@code 26.2.0.88} 都合法）；</li>
 *   <li>{@code -} 之后是预发布串（只检查字符集 {@code [-0-9A-Za-z]}+ 用 {@code .} 连接，允许为空，例如真实的 {@code 26.2-}）；</li>
 *   <li>{@code +} 之后是构建元数据，参与等价判断但不参与排序；</li>
 *   <li>分量可以是通配 {@code x}/{@code X}/{@code *}（仅谓词解析会用到，{@code 1.x.2} 这种中间通配被拒绝）。</li>
 * </ul>
 *
 * <p><b>不透明版本</b>：任何不符合上述规则的文本（例如未展开的 Gradle 模板 {@code ${version}}、
 * {@code @FORGE_SPEC_VERSION@}）不是错误，而是一个"只能按字符串相等比较"的版本。
 * 这与 Fabric {@code VersionParser} 在语义解析失败时退回 {@code StringVersion} 的行为一致。
 * 一旦某次比较需要**排序**而两侧不都是语义版本，{@link VersionRange} 会返回
 * {@link VersionRange.Verdict#UNDECIDABLE} 而不是猜一个布尔值。
 *
 * <p>不可变；{@link #compareTo} 与 {@link #equals} 都基于友好字符串。
 */
public final class SemanticVersion implements Comparable<SemanticVersion> {

    /** 通配分量的内部标记。 */
    public static final int WILDCARD = -1;

    private static final Pattern DOT_SEPARATED_ID = Pattern.compile("[-0-9A-Za-z]+(\\.[-0-9A-Za-z]+)*");
    private static final Pattern UNSIGNED_INTEGER = Pattern.compile("0|[1-9][0-9]*");
    private static final int[] NO_COMPONENTS = new int[0];

    private final String raw;
    private final int[] components;
    private final String prerelease;
    private final String build;
    private final boolean semantic;
    private final boolean wildcard;
    private final String friendly;

    private SemanticVersion(String raw, int[] components, String prerelease, String build,
                            boolean semantic, boolean wildcard) {
        this.raw = raw;
        this.components = components;
        this.prerelease = prerelease;
        this.build = build;
        this.semantic = semantic;
        this.wildcard = wildcard;
        this.friendly = renderFriendly(components, prerelease, build, semantic, raw);
    }

    /**
     * 解析一个版本；无法按语义版本解析时**退回不透明版本**，不抛异常。
     *
     * @throws VersionParseException 仅当文本为 null 或空白（那不是"不透明版本"，而是"没有版本"）
     */
    public static SemanticVersion parse(String text) throws VersionParseException {
        if (text == null) {
            throw new VersionParseException("版本字符串为 null");
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            throw new VersionParseException("版本字符串为空");
        }
        try {
            return parseSemantic(trimmed);
        } catch (VersionParseException e) {
            return new SemanticVersion(trimmed, NO_COMPONENTS, null, null, false, false);
        }
    }

    /**
     * 严格解析：不符合语义版本规则即抛异常（用于需要区分"不透明"与"合法语义版本"的场合）。
     */
    public static SemanticVersion parseStrict(String text) throws VersionParseException {
        if (text == null) {
            throw new VersionParseException("版本字符串为 null");
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            throw new VersionParseException("版本字符串为空");
        }
        return parseSemantic(trimmed);
    }

    /** 直接构造一个不透明版本（调用方明确知道它不是语义版本）。 */
    public static SemanticVersion opaque(String display) {
        return new SemanticVersion(display == null ? "" : display.trim(),
                NO_COMPONENTS, null, null, false, false);
    }

    /** 元数据根本没有声明版本时的哨兵；与"声明了一个奇怪版本"区分开。 */
    public static SemanticVersion missing() {
        return new SemanticVersion("", NO_COMPONENTS, null, null, false, false);
    }

    /** 由已知分量构造语义版本（通配处理由谓词解析器负责）。 */
    public static SemanticVersion of(int[] components, String prerelease, String build) {
        if (components == null || components.length == 0 || components[0] == WILDCARD) {
            throw new IllegalArgumentException("分量非法: " + Arrays.toString(components));
        }
        int[] copy = components.clone();
        boolean hasWildcard = false;
        for (int c : copy) {
            if (c == WILDCARD) {
                hasWildcard = true;
            }
        }
        StringBuilder rawBuilder = new StringBuilder();
        for (int i = 0; i < copy.length; i++) {
            if (i > 0) {
                rawBuilder.append('.');
            }
            rawBuilder.append(copy[i] == WILDCARD ? "x" : Integer.toString(copy[i]));
        }
        if (prerelease != null) {
            rawBuilder.append('-').append(prerelease);
        }
        if (build != null) {
            rawBuilder.append('+').append(build);
        }
        return new SemanticVersion(rawBuilder.toString(), copy, prerelease, build, true, hasWildcard);
    }

    private static SemanticVersion parseSemantic(String text) throws VersionParseException {
        String version = text;
        String build = null;
        int plus = version.indexOf('+');
        if (plus >= 0) {
            build = version.substring(plus + 1);
            version = version.substring(0, plus);
        }
        String prerelease = null;
        int dash = version.indexOf('-');
        if (dash >= 0) {
            prerelease = version.substring(dash + 1);
            version = version.substring(0, dash);
        }
        // 注意：Fabric 的 DOT_SEPARATED_ID 正则写作 "|[-0-9A-Za-z]+(\\.[-0-9A-Za-z]+)*"，
        // 开头那个空分支让它**接受空预发布串**。真实数据里存在 "~26.2-" 这种写法，
        // 语义是"带空预发布段的 26.2"，且 26.2- < 26.2。这里必须显式保留该行为。
        if (prerelease != null && !prerelease.isEmpty()
                && !DOT_SEPARATED_ID.matcher(prerelease).matches()) {
            throw new VersionParseException("非法预发布串 '" + prerelease + "'");
        }
        if (version.endsWith(".")) {
            throw new VersionParseException("末尾的分量缺失（末尾是 '.'）");
        }
        if (version.startsWith(".")) {
            throw new VersionParseException("开头的分量缺失（开头是 '.'）");
        }
        String[] parts = version.split("\\.");
        int[] components = new int[parts.length];
        int firstWildcard = -1;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.equals("x") || part.equals("X") || part.equals("*")) {
                if (prerelease != null) {
                    throw new VersionParseException("预发布版本不允许使用 x 通配（X-range）");
                }
                components[i] = WILDCARD;
                if (firstWildcard < 0) {
                    firstWildcard = i;
                }
                continue;
            }
            if (i > 0 && components[i - 1] == WILDCARD) {
                throw new VersionParseException("不允许中间通配（例如 1.x.2）");
            }
            if (part.trim().isEmpty()) {
                throw new VersionParseException("缺少版本号分量");
            }
            int value;
            try {
                value = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                throw new VersionParseException("版本号分量不是整数: '" + part + "'", e);
            }
            if (value < 0) {
                throw new VersionParseException("版本号分量为负: '" + part + "'");
            }
            components[i] = value;
        }
        if (components.length == 1 && components[0] == WILDCARD) {
            throw new VersionParseException("不允许只有通配的版本（'x' / 'X' / '*'）");
        }
        if (firstWildcard > 0 && components.length > firstWildcard + 1) {
            components = Arrays.copyOf(components, firstWildcard + 1);
        }
        boolean hasWildcard = false;
        for (int c : components) {
            if (c == WILDCARD) {
                hasWildcard = true;
            }
        }
        return new SemanticVersion(text, components, prerelease, build, true, hasWildcard);
    }

    private static String renderFriendly(int[] components, String prerelease, String build,
                                         boolean semantic, String raw) {
        if (!semantic) {
            return raw;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < components.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(components[i] == WILDCARD ? "x" : Integer.toString(components[i]));
        }
        if (prerelease != null) {
            sb.append('-').append(prerelease);
        }
        if (build != null) {
            sb.append('+').append(build);
        }
        return sb.toString();
    }

    /** 原始文本。 */
    public String raw() {
        return raw;
    }

    /** 友好字符串（通配渲染为 {@code x}，保留预发布与构建段）。 */
    public String friendlyString() {
        return friendly;
    }

    /** 是否可按语义版本排序。 */
    public boolean isSemantic() {
        return semantic;
    }

    /** 是否含通配分量。 */
    public boolean hasWildcard() {
        return wildcard;
    }

    public int componentCount() {
        return components.length;
    }

    /**
     * 取第 {@code pos} 个分量；越界时按 Fabric 规则补位：
     * 末位是通配则继续返回通配，否则返回 0。
     */
    public int component(int pos) {
        if (pos < 0) {
            throw new IllegalArgumentException("分量下标为负: " + pos);
        }
        if (!semantic) {
            throw new IllegalStateException("不透明版本没有分量: " + raw);
        }
        if (pos >= components.length) {
            return components.length > 0 && components[components.length - 1] == WILDCARD ? WILDCARD : 0;
        }
        return components[pos];
    }

    public String prerelease() {
        return prerelease;
    }

    public String build() {
        return build;
    }

    @Override
    public int compareTo(SemanticVersion other) {
        if (other == null) {
            throw new NullPointerException("other");
        }
        if (!semantic || !other.semantic) {
            // 与 Fabric 一致：只要有一侧不是语义版本，就退化为友好字符串比较。
            // 真正"无法比较"的情形由 VersionRange 用 UNDECIDABLE 表达，不在这里猜。
            return friendly.compareTo(other.friendly);
        }
        int max = Math.max(components.length, other.components.length);
        for (int i = 0; i < max; i++) {
            int first = component(i);
            int second = other.component(i);
            if (first == WILDCARD || second == WILDCARD) {
                continue;
            }
            int compare = Integer.compare(first, second);
            if (compare != 0) {
                return compare;
            }
        }
        return comparePrerelease(this, other);
    }

    private static int comparePrerelease(SemanticVersion a, SemanticVersion b) {
        String pa = a.prerelease;
        String pb = b.prerelease;
        if (pa == null && pb == null) {
            return 0;
        }
        if (pa != null && pb != null) {
            StringTokenizer ta = new StringTokenizer(pa, ".");
            StringTokenizer tb = new StringTokenizer(pb, ".");
            while (ta.hasMoreElements()) {
                if (tb.hasMoreElements()) {
                    String x = ta.nextToken();
                    String y = tb.nextToken();
                    if (UNSIGNED_INTEGER.matcher(x).matches()) {
                        if (UNSIGNED_INTEGER.matcher(y).matches()) {
                            int compare = Integer.compare(x.length(), y.length());
                            if (compare != 0) {
                                return compare;
                            }
                        } else {
                            return -1;
                        }
                    } else if (UNSIGNED_INTEGER.matcher(y).matches()) {
                        return 1;
                    }
                    int compare = x.compareTo(y);
                    if (compare != 0) {
                        return compare;
                    }
                } else {
                    return 1;
                }
            }
            return tb.hasMoreElements() ? -1 : 0;
        }
        if (pa != null) {
            return b.wildcard ? 0 : -1;
        }
        return a.wildcard ? 0 : 1;
    }

    /** 便于日志的短标签。 */
    public String describe() {
        if (friendly.isEmpty()) {
            return "(未声明版本)";
        }
        return semantic ? friendly : friendly + "(非语义版本)";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof SemanticVersion other)) {
            return false;
        }
        return friendly.equals(other.friendly);
    }

    @Override
    public int hashCode() {
        return friendly.hashCode();
    }

    @Override
    public String toString() {
        return friendly;
    }
}
