package dev.forbric.descriptor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * TOML 子集的取值模型（只建模 {@link TomlSubsetParser} 支持的构造）。
 *
 * <p>刻意<b>没有</b> float / date-time / inline-table 变体：这些构造在解析期就被拒绝，
 * 因此不可能出现在模型里。这样"类型系统层面"也不给静默降级留空间。
 *
 * <p>数组表（{@code [[table]]}）按 TOML 语义建模为 {@link Arr}，其元素是 {@link Table}。
 * 例如 {@code [[dependencies.x]]} 出现两次会形成
 * {@code root["dependencies"]["x"] = Arr[Table, Table]}。
 */
public sealed interface TomlValue {

    /** 字符串（basic / literal，单行或多行）。 */
    record Str(String value) implements TomlValue {
        public Str {
            value = value == null ? "" : value;
        }
    }

    /** 整数（十进制/十六进制/八进制/二进制，下划线分隔已接受）。 */
    record Int(long value) implements TomlValue {
    }

    /** 布尔。 */
    record Bool(boolean value) implements TomlValue {
    }

    /** 数组；元素可以是任意受支持的标量或嵌套数组。 */
    record Arr(List<TomlValue> elements) implements TomlValue {
        public Arr {
            elements = List.copyOf(elements);
        }
    }

    /**
     * 表。解析期可变（由 {@link TomlSubsetParser} 逐条填入），
     * 对外只暴露只读视图；{@link TomlSubsetParser#parse} 返回后不再修改。
     */
    final class Table implements TomlValue {

        private final LinkedHashMap<String, TomlValue> entries = new LinkedHashMap<>();
        private boolean explicit;

        private Table() {
        }

        /** 只读、保持插入顺序的成员视图。 */
        public Map<String, TomlValue> entries() {
            return Collections.unmodifiableMap(entries);
        }

        public boolean has(String key) {
            return entries.containsKey(key);
        }

        public Optional<TomlValue> find(String key) {
            return Optional.ofNullable(entries.get(key));
        }

        /** 取字符串成员；类型不符或缺失为空。 */
        public Optional<String> string(String key) {
            return entries.get(key) instanceof Str s ? Optional.of(s.value()) : Optional.empty();
        }

        /** 取布尔成员。 */
        public Optional<Boolean> bool(String key) {
            return entries.get(key) instanceof Bool b ? Optional.of(b.value()) : Optional.empty();
        }

        /** 取整数成员。 */
        public Optional<Long> integer(String key) {
            return entries.get(key) instanceof Int i ? Optional.of(i.value()) : Optional.empty();
        }

        /** 取子表（{@code [a]} / {@code [a.b]} 形成）。 */
        public Optional<Table> table(String key) {
            return entries.get(key) instanceof Table t ? Optional.of(t) : Optional.empty();
        }

        /**
         * 取数组表（{@code [[key]]} 形成）的全部元素；不是数组表时返回空列表。
         * 元素中混入非表值时（本子集不允许，正常不会发生）被跳过。
         */
        public List<Table> arrayTables(String key) {
            if (!(entries.get(key) instanceof Arr arr)) {
                return List.of();
            }
            List<Table> tables = new ArrayList<>();
            for (TomlValue element : arr.elements()) {
                if (element instanceof Table t) {
                    tables.add(t);
                }
            }
            return List.copyOf(tables);
        }

        /** 取字符串数组（例如未来的 {@code key = ["a","b"]}）。 */
        public List<String> stringArray(String key) {
            if (!(entries.get(key) instanceof Arr arr)) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (TomlValue element : arr.elements()) {
                if (element instanceof Str s) {
                    out.add(s.value());
                }
            }
            return List.copyOf(out);
        }

        /** 该表是否由显式 {@code [header]} 定义（而不是被 {@code [a.b]} 隐式带出）。 */
        public boolean isExplicit() {
            return explicit;
        }

        /** 解析期使用：写入成员。调用方负责重复键检查。 */
        void set(String key, TomlValue value) {
            entries.put(key, value);
        }

        /** 解析期使用：创建空表并登记（不覆盖已有成员）。 */
        void putTable(String key, Table value) {
            entries.put(key, value);
        }

        /** 解析期使用：标记为显式定义。 */
        void markExplicit() {
            explicit = true;
        }

        /** 解析期使用：新建空表。 */
        static Table newTable() {
            return new Table();
        }

        @Override
        public String toString() {
            return "Table" + entries.keySet();
        }
    }
}
