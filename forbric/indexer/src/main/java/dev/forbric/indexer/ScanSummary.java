package dev.forbric.indexer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次扫描的可观测统计。
 *
 * <p>“扫描了多少文件”与“成功解析了多少文件”必须分开计数：上游源码树里出现一个
 * 解析失败的文件是常态而非事故，只有把它计入 {@link #failed()} 才能判断覆盖缺口。
 *
 * <p><b>文件级与类型级排除分开统计。</b>这是刻意的：二者的分母不同。
 * 文件级排除（{@code package-info}、测试源集、{@code impl} 包等）满足
 * {@code scanned == parsed + failed + skippedFilesTotal}；类型级排除
 * （{@code *Accessor}、{@code *Mixin}、默认包类型等）发生在解析之后，
 * 不减少解析文件数。把两者塞进一个计数器会让总数对不上，
 * 也让“为什么少了一个符号”变得无法核对。
 */
public final class ScanSummary {

    private int scanned;
    private int parsed;
    private final Map<String, Integer> skippedFilesByReason = new LinkedHashMap<>();
    private final Map<String, Integer> skippedTypesByReason = new LinkedHashMap<>();
    private final List<ScanProblem> problems = new ArrayList<>();

    /** 记录一个被遍历到的 {@code *.java} 文件。 */
    public void addScanned() {
        scanned++;
    }

    /** 记录一个解析成功的文件。 */
    public void addParsed() {
        parsed++;
    }

    /** 记录一个在解析前就被排除的文件。 */
    public void addSkippedFile(String reason) {
        skippedFilesByReason.merge(reason == null ? "unspecified" : reason, 1, Integer::sum);
    }

    /** 记录一个已解析但被排除的类型声明。 */
    public void addSkippedType(String reason) {
        skippedTypesByReason.merge(reason == null ? "unspecified" : reason, 1, Integer::sum);
    }

    /**
     * 记录一个解析失败的文件。
     *
     * <p>失败不重复计入“排除”：失败文件由 {@link #failed()} 单独统计，
     * 重复计数会让 {@code scanned} 的构成无法验算。
     */
    public void addProblem(String path, String detail) {
        problems.add(new ScanProblem(path, detail));
    }

    /** 遍历到的 {@code *.java} 文件总数（含被排除与解析失败者）。 */
    public int scanned() {
        return scanned;
    }

    /** 解析成功的文件数。 */
    public int parsed() {
        return parsed;
    }

    /** 解析失败的文件数。 */
    public int failed() {
        return problems.size();
    }

    /** 解析前被排除的文件，按原因分组。 */
    public Map<String, Integer> skippedFilesByReason() {
        return Collections.unmodifiableMap(skippedFilesByReason);
    }

    /** 已解析但被排除的类型声明，按原因分组。 */
    public Map<String, Integer> skippedTypesByReason() {
        return Collections.unmodifiableMap(skippedTypesByReason);
    }

    /** 失败明细。 */
    public List<ScanProblem> problems() {
        return Collections.unmodifiableList(problems);
    }

    /** 解析前被排除的文件总数。 */
    public int skippedFilesTotal() {
        return sum(skippedFilesByReason);
    }

    /** 已解析但被排除的类型声明总数。 */
    public int skippedTypesTotal() {
        return sum(skippedTypesByReason);
    }

    /**
     * 校验文件级计数自洽：{@code scanned == parsed + failed + skippedFilesTotal}。
     *
     * <p>由扫描器在结束前调用。这条不变量一旦被破坏，说明有文件既没解析也没被记账，
     * 属于索引器自身的缺陷，宁可显式失败也不要静默漏掉符号。
     */
    public void assertFileAccounting() {
        int accounted = parsed + failed() + skippedFilesTotal();
        if (accounted != scanned) {
            throw new IllegalStateException("file accounting mismatch: scanned=" + scanned
                    + " but parsed+failed+skippedFiles=" + accounted);
        }
    }

    private static int sum(Map<String, Integer> counts) {
        int total = 0;
        for (int value : counts.values()) {
            total += value;
        }
        return total;
    }
}
