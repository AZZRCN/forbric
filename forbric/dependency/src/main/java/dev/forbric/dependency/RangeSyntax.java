package dev.forbric.dependency;

/**
 * 版本范围的文本语法家族。
 *
 * <p>两个平台的原文语法不等价，必须显式区分；{@link #AUTO} 只用于"元数据格式未知"的场合。
 */
public enum RangeSyntax {

    /**
     * Fabric {@code VersionPredicateParser} 语法：
     * 空格分隔的**合取**，每项可带 {@code >= <= > < = ~ ^} 前缀，{@code *} 表示任意，
     * {@code 1.2.x} 形式按 Fabric 规则改写成 {@code ~1.2}（三段）或 {@code ^1}（两段）。
     */
    FABRIC,

    /**
     * Maven 语法（FML/Forge/NeoForge 的 {@code versionRange}）：
     * {@code [a,b]}、{@code [a,b)}、{@code (a,b)}、{@code [a]}、{@code [a,)}、{@code (,b]}，
     * 以及用逗号分隔的多区间并集；裸版本是**软要求**（任意版本都满足，仅记录推荐版本）。
     */
    MAVEN,

    /**
     * 按文本外形嗅探（用于 {@code Framework.SHARED}）：
     * 以 {@code [} / {@code (} 开头 → {@link #MAVEN}；其余（含空格合取、{@code ||}、运算符前缀、裸版本）
     * → {@link #FABRIC}。裸版本在 Maven 下是"任意版本"，在 Fabric 下是"精确匹配"，
     * AUTO 取更严格的 Fabric 读法，避免把精确版本误读成任意版本。
     */
    AUTO;

    /** 按本语法解析一个范围文本。 */
    public VersionRange parse(String text) throws VersionParseException {
        return VersionRange.parse(text, this);
    }
}
