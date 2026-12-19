package dev.forbric.descriptor;

import java.util.List;
import java.util.Optional;

/**
 * 构建期模板（未展开占位符）的识别规则，供描述符层与依赖求解层共用。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@code mods.toml} / {@code fabric.mod.json} 常常<b>不是</b>发布产物，而是模板：
 * 真实的 {@code version} 在构建期由 Gradle 的 {@code processResources} 插值。
 * 直接扫描源码树时看到的是占位符本身。已实测到的三种模板形状：
 *
 * <ul>
 *   <li>{@code ${version}}——{@code fabric-loader/src/main/resources/fabric.mod.json} 自身
 *       （证据：该文件 {@code "version": "${version}"}）</li>
 *   <li>{@code ${global.forgeVersion}}——{@code forge/src/main/resources/META-INF/mods.toml}
 *       （证据：该文件 {@code [[mods]] version="${global.forgeVersion}"}）</li>
 *   <li>{@code @FORGE_SPEC_VERSION@}——{@code forge/mdk/src/main/resources/META-INF/mods.toml}
 *       的依赖范围 {@code versionRange="[@FORGE_SPEC_VERSION@,)"}</li>
 * </ul>
 *
 * <p>它们在模型层面与真实版本无法区分，于是"占位符对真实版本"会被报成
 * "版本不匹配"。这是把<b>无法求值</b>误报成<b>求值结论</b>，正是本项目要避免的失败模式。
 * 识别出占位符之后，下游可以如实报告"因构建占位符而未展开，按构造不可验证"，
 * 而不是"版本不符"。
 *
 * <h2>识别规则（刻意保守）</h2>
 *
 * <p>只认两种模板形态：{@code ${...}} 与 {@code @...@}。两者都是<b>模板标记语法</b>而不是
 * 版本语法的合法元素，因此不会误伤真实版本。这里不做"看起来像占位符"的启发式猜测：
 * 认不出就返回空，宁可漏报也不误报。
 */
public final class ModMetadataTemplates {

    private ModMetadataTemplates() {
    }

    /** 在文本中找出第一个未展开模板占位符；没有则返回空。 */
    public static Optional<String> placeholderIn(String text) {
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        int dollar = text.indexOf("${");
        int at = atTokenStart(text);
        // 取先出现的那个，保证结论与文本顺序一致、可复现。
        if (dollar < 0) {
            return at < 0 ? Optional.empty() : Optional.of(text.substring(at, atTokenEnd(text, at)));
        }
        if (at < 0 || dollar <= at) {
            int end = text.indexOf('}', dollar);
            return Optional.of(end < 0 ? text.substring(dollar) : text.substring(dollar, end + 1));
        }
        return Optional.of(text.substring(at, atTokenEnd(text, at)));
    }

    /**
     * 该版本字符串是否包含构建期占位符。
     *
     * <p>{@code ${version}}、{@code ${global.forgeVersion}}、{@code @FORGE_SPEC_VERSION@}
     * 都返回 {@code true}；真实版本（含 {@code 1.0.0+build.5} 这类）返回 {@code false}。
     */
    public static boolean isUnexpanded(String version) {
        return placeholderIn(version).isPresent();
    }

    /** 该版本范围是否包含构建期占位符（例如 {@code [@FORGE_SPEC_VERSION@,)}）。 */
    public static boolean rangeIsUnexpanded(String versionRange) {
        return placeholderIn(versionRange).isPresent();
    }

    /** 找出第一个 {@code @...@} 标记的起始下标；没有则返回 -1。 */
    private static int atTokenStart(String text) {
        int cursor = text.indexOf('@');
        while (cursor >= 0) {
            if (atTokenEnd(text, cursor) > 0) {
                return cursor;
            }
            cursor = text.indexOf('@', cursor + 1);
        }
        return -1;
    }

    /** {@code @...@} 的结束下标（含结束的 {@code @}）；不成立时返回 -1。 */
    private static int atTokenEnd(String text, int start) {
        if (start < 0 || start >= text.length() || text.charAt(start) != '@') {
            return -1;
        }
        int close = text.indexOf('@', start + 1);
        if (close <= start + 1) {
            // "@@" 与单独的 "@" 都不是模板标记。
            return -1;
        }
        return close + 1;
    }
}