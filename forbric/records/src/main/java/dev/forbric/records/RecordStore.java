package dev.forbric.records;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import dev.forbric.core.ApiRecord;
import dev.forbric.core.ApiRecordCodec;
import dev.forbric.json.Json;

/**
 * 记录仓库：把 {@code ApiRecord} 的 JSON 载入内存、显式合并、并按稳定顺序原子写回。
 *
 * <p>关键约定：
 * <ul>
 *   <li><b>加载</b>接受文件或目录（目录递归收集 {@code *.json}），且同时接受
 *       文档包装对象与裸数组，交由 {@link ApiRecordCodec#recordsFromJson} 判定。
 *       单个文件的解析失败只贡献一条带路径的 {@link Problem}，不会中断整批加载。</li>
 *   <li><b>身份</b>是 {@link RecordKey}，即 {@code (framework, artifact, symbol)}。</li>
 *   <li><b>合并</b>必须显式：精确重复收敛并计数，冲突则<b>全部保留</b>并报 ERROR。</li>
 *   <li><b>保存</b>先在同目录写临时文件再 move 覆盖目标，显式 UTF-8、缩进输出、
 *       记录按 {@linkplain #canonicalComparator() 规范顺序}排列，保证 diff 稳定。</li>
 * </ul>
 */
public final class RecordStore {

    private static final String JSON_SUFFIX = ".json";

    private RecordStore() {
    }

    // ---------------------------------------------------------------- 加载

    /** 便捷入口：按字符串路径加载。 */
    public static LoadResult load(String... paths) {
        Objects.requireNonNull(paths, "paths");
        List<Path> resolved = new ArrayList<>(paths.length);
        for (String path : paths) {
            resolved.add(Path.of(Objects.requireNonNull(path, "path")));
        }
        return loadAll(resolved);
    }

    /** 便捷入口：按单个路径加载。 */
    public static LoadResult load(Path path) {
        return loadAll(List.of(Objects.requireNonNull(path, "path")));
    }

    /**
     * 加载一组文件/目录。
     *
     * <p>不会抛异常表达数据问题：不存在的路径、非 JSON 文件、无法解析的 JSON、
     * 以及缺少 {@code records} 数组的文档对象都会变成 {@link Problem}。
     * 返回的记录按 {@link #canonicalOrder} 排序，因此 {@code load(save(x))} 的内容与
     * {@code canonicalOrder(x)} 完全一致（当 {@code x} 本身已是规范顺序时即为无损往返）。
     *
     * @param paths 文件或目录路径
     * @return 记录 + 问题
     */
    public static LoadResult loadAll(List<Path> paths) {
        Objects.requireNonNull(paths, "paths");
        List<Problem> problems = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        for (Path path : paths) {
            collect(path, files, problems);
        }

        // 文件顺序先做去重与排序，保证同一目录树的加载结果可复现。
        List<Path> ordered = files.stream()
                .map(p -> p.toAbsolutePath().normalize())
                .distinct()
                .sorted(Comparator.comparing(Path::toString))
                .toList();

        List<ApiRecord> records = new ArrayList<>();
        for (Path file : ordered) {
            records.addAll(readFile(file, problems));
        }
        return new LoadResult(canonicalOrder(records), problems);
    }

    /** 读取一个文件；任何失败都转成带路径的问题。 */
    private static List<ApiRecord> readFile(Path file, List<Problem> problems) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Json.Value value = Json.parse(text);
            if (value instanceof Json.Value.Obj obj && !obj.has("records")) {
                // 静默返回 0 条会掩盖模式错误，因此显式警告。
                problems.add(Problem.atFile(Severity.WARN, file,
                        "document has no 'records' array; 0 records read"));
                return List.of();
            }
            if (!(value instanceof Json.Value.Arr) && !(value instanceof Json.Value.Obj)) {
                problems.add(Problem.atFile(Severity.ERROR, file,
                        "top-level JSON must be an array or an object, found "
                                + value.getClass().getSimpleName()));
                return List.of();
            }
            return ApiRecordCodec.recordsFromJson(value);
        } catch (IOException | RuntimeException ex) {
            problems.add(Problem.atFile(Severity.ERROR, file, describe(ex)));
            return List.of();
        }
    }

    /** 递归收集 {@code *.json}；目录本身不可读时记录问题而不是中断。 */
    private static void collect(Path path, List<Path> files, List<Problem> problems) {
        if (path == null) {
            problems.add(Problem.atFile(Severity.ERROR, "<null>", "path is null"));
            return;
        }
        if (!Files.exists(path)) {
            problems.add(Problem.atFile(Severity.ERROR, path, "path does not exist"));
            return;
        }
        if (Files.isDirectory(path)) {
            try (Stream<Path> stream = Files.walk(path)) {
                stream.filter(Files::isRegularFile).filter(RecordStore::isJson).forEach(files::add);
            } catch (IOException ex) {
                problems.add(Problem.atFile(Severity.ERROR, path,
                        "directory scan failed: " + describe(ex)));
            }
            return;
        }
        if (!isJson(path)) {
            problems.add(Problem.atFile(Severity.WARN, path, "skipped: not a .json file"));
            return;
        }
        files.add(path);
    }

    private static boolean isJson(Path path) {
        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(JSON_SUFFIX);
    }

    /** 把异常压缩成一行可读原因，不产出栈噪声。 */
    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        String type = throwable.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }

    // ------------------------------------------------------- 顺序与合并

    /**
     * 规范顺序：framework → lifecycleNode ordinal → symbol → artifact → version → status，
     * 最后以记录的紧凑 JSON 兜底，保证全序（可用于逐字节稳定的 diff）。
     */
    public static Comparator<ApiRecord> canonicalComparator() {
        return Comparator
                .comparingInt((ApiRecord r) -> r.framework().ordinal())
                .thenComparingInt(r -> r.lifecycleNode().ordinal())
                .thenComparing(ApiRecord::symbol)
                .thenComparing(ApiRecord::artifact)
                .thenComparing(ApiRecord::version)
                .thenComparingInt(r -> r.status().ordinal())
                .thenComparing((ApiRecord r) -> Json.write(ApiRecordCodec.toJson(r), false));
    }

    /** 返回按规范顺序排列的新列表。 */
    public static List<ApiRecord> canonicalOrder(List<ApiRecord> records) {
        Objects.requireNonNull(records, "records");
        List<ApiRecord> copy = new ArrayList<>(records);
        copy.sort(canonicalComparator());
        return List.copyOf(copy);
    }

    /**
     * 显式合并同一批记录。
     *
     * <p>精确重复（同一身份键且内容相等）收敛为一条并计入 {@code duplicateCount}；
     * 冲突（同一身份键但内容不等）<b>全部保留</b>并计入 {@code conflictCount} 且产出 ERROR。
     * 任何情况下都不会出现“冲突记录被悄悄丢掉”。
     */
    public static MergeResult merge(List<ApiRecord> records) {
        Objects.requireNonNull(records, "records");
        Map<RecordKey, List<ApiRecord>> groups = new LinkedHashMap<>();
        for (ApiRecord record : records) {
            Objects.requireNonNull(record, "record");
            groups.computeIfAbsent(RecordKey.of(record), k -> new ArrayList<>()).add(record);
        }

        List<ApiRecord> merged = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        int duplicates = 0;
        int conflicts = 0;

        for (Map.Entry<RecordKey, List<ApiRecord>> entry : groups.entrySet()) {
            RecordKey key = entry.getKey();
            List<ApiRecord> group = entry.getValue();
            Set<ApiRecord> distinct = new LinkedHashSet<>(group);

            if (distinct.size() == 1) {
                merged.add(group.get(0));
                int dropped = group.size() - 1;
                if (dropped > 0) {
                    duplicates += dropped;
                    problems.add(Problem.onRecord(Severity.INFO, -1, key, "identity",
                            "exact duplicate x" + (dropped + 1) + " merged into 1"));
                }
                continue;
            }

            conflicts++;
            merged.addAll(distinct);
            problems.add(Problem.onRecord(Severity.ERROR, -1, key, "identity",
                    "conflict: " + distinct.size() + " distinct record(s) share identity "
                            + key.display() + "; all variants kept, manual resolution required"));
        }

        return new MergeResult(canonicalOrder(merged), problems, duplicates, conflicts);
    }

    // ---------------------------------------------------------------- 保存

    /** 保存为文档对象；artifact/version 由记录集合推导。 */
    public static void save(Path target, List<ApiRecord> records) throws IOException {
        save(target, derive(records, ApiRecord::artifact), derive(records, ApiRecord::version),
                records);
    }

    /**
     * 原子保存。
     *
     * <p>步骤：在目标<b>同目录</b>写临时文件 → {@code ATOMIC_MOVE} 覆盖目标。
     * 任何失败（含写一半就抛出的编程错误）都会清理临时文件并保留目标原内容，
     * 因此不会出现“目标被截断成半个文档”的状态。文本用显式 UTF-8 写出，并缩进美化。
     *
     * @param target 目标文件路径
     * @param records 待写记录；内部会按规范顺序排序
     */
    public static void save(Path target, String artifact, String version, List<ApiRecord> records)
            throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(records, "records");

        Path absolute = target.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("target has no parent directory: " + absolute);
        }
        Files.createDirectories(parent);

        Path temp = temporaryFor(absolute);
        boolean moved = false;
        try {
            Json.Value.Obj document = ApiRecordCodec.toDocument(artifact, version,
                    canonicalOrder(records));
            String text = Json.write(document, true);
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException ex) {
                // 目标文件系统不支持原子替换时退化为普通替换，仍然是“先写临时再换名”。
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 清理是尽力而为：真正的失败原因由上面的异常传播。
                }
            }
        }
    }

    /**
     * 临时文件路径：与目标同目录（原子 move 的前提），名字带随机后缀避免并发互踩。
     *
     * <p>包内可见，供自检断言“临时文件与目标同目录”。
     */
    static Path temporaryFor(Path absoluteTarget) {
        Path parent = absoluteTarget.getParent();
        String name = "." + absoluteTarget.getFileName() + ".tmp-" + UUID.randomUUID();
        return parent == null ? Path.of(name) : parent.resolve(name);
    }

    /** 从记录集合推导文档头字段；混装时给出显式标记而不是假装统一。 */
    private static String derive(List<ApiRecord> records, java.util.function.Function<ApiRecord, String> pick) {
        Set<String> values = new LinkedHashSet<>();
        for (ApiRecord record : records) {
            Objects.requireNonNull(record, "record");
            values.add(pick.apply(record));
        }
        if (values.isEmpty()) {
            return "";
        }
        if (values.size() == 1) {
            return values.iterator().next();
        }
        return "<mixed:" + values.size() + ">";
    }
}
