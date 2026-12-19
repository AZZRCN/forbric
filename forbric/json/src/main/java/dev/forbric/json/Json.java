package dev.forbric.json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 极简、零依赖的 JSON 模型、解析器与写出器。
 *
 * <p>存在的理由：本工程的索引器与记录仓库必须能在<b>没有网络、没有外部依赖</b>
 * 的环境下编译运行（当前机器上 Gradle 缓存为空）。因此不引入 Jackson/Gson，
 * 只用 JDK 标准库实现所需子集。
 *
 * <p>数值以原始字面量保存（{@link Value.Num#literal()}），保证写出时不丢精度、
 * 不把整数写成 {@code 42.0}。
 */
public final class Json {

    /** JSON {@code null} 的单例。 */
    public static final Value NULL = new Value.Null();

    private Json() {
    }

    /** JSON 值的封闭层次。所有实现都在本文件内，因此省略 {@code permits} 子句。 */
    public sealed interface Value {

        /** JSON 对象，保持插入顺序以保证输出可读且可 diff。 */
        record Obj(Map<String, Value> members) implements Value {
            public Obj {
                members = Collections.unmodifiableMap(new LinkedHashMap<>(members));
            }

            /** 空对象。 */
            public static Obj empty() {
                return new Obj(Map.of());
            }

            /** 是否存在该键。 */
            public boolean has(String key) {
                return members.containsKey(key);
            }

            /** 取成员，缺失时返回 {@link Json#NULL}。 */
            public Value get(String key) {
                return members.getOrDefault(key, NULL);
            }

            /** 取成员，缺失时返回空。 */
            public Optional<Value> find(String key) {
                return Optional.ofNullable(members.get(key));
            }

            /** 取字符串成员，缺失或类型不符时返回默认值。 */
            public String string(String key, String fallback) {
                return members.get(key) instanceof Str s ? s.value() : fallback;
            }

            /** 取布尔成员，缺失或类型不符时返回默认值。 */
            public boolean bool(String key, boolean fallback) {
                return members.get(key) instanceof Bool b ? b.value() : fallback;
            }

            /** 取对象成员。 */
            public Optional<Obj> object(String key) {
                return members.get(key) instanceof Obj o ? Optional.of(o) : Optional.empty();
            }

            /** 取数组成员。 */
            public Optional<Arr> array(String key) {
                return members.get(key) instanceof Arr a ? Optional.of(a) : Optional.empty();
            }

            /** 返回加入一个成员后的新对象，不修改本实例。 */
            public Obj with(String key, Value value) {
                LinkedHashMap<String, Value> copy = new LinkedHashMap<>(members);
                copy.put(key, value == null ? NULL : value);
                return new Obj(copy);
            }

            /** 便捷重载：写入字符串（null 写成 JSON null）。 */
            public Obj with(String key, String value) {
                return with(key, value == null ? NULL : new Str(value));
            }

            /** 便捷重载：写入布尔。 */
            public Obj with(String key, boolean value) {
                return with(key, new Bool(value));
            }

            /** 便捷重载：写入整数。 */
            public Obj with(String key, long value) {
                return with(key, new Num(Long.toString(value)));
            }

            /** 便捷重载：写入枚举，以其 {@code name()} 序列化。 */
            public Obj with(String key, Enum<?> value) {
                return with(key, Json.of(value));
            }

            /** 成员数量。 */
            public int size() {
                return members.size();
            }

            /** 键列表，顺序与插入顺序一致。 */
            public List<String> keys() {
                return List.copyOf(members.keySet());
            }
        }

        /** JSON 数组。 */
        record Arr(List<Value> elements) implements Value {
            public Arr {
                elements = List.copyOf(elements);
            }

            /** 空数组。 */
            public static Arr empty() {
                return new Arr(List.of());
            }

            /** 元素数量。 */
            public int size() {
                return elements.size();
            }

            /** 按下标取元素。 */
            public Value get(int index) {
                return elements.get(index);
            }

            /** 是否是空数组。 */
            public boolean isEmpty() {
                return elements.isEmpty();
            }

            /** 返回追加一个元素后的新数组。 */
            public Arr with(Value value) {
                List<Value> copy = new ArrayList<>(elements);
                copy.add(value == null ? NULL : value);
                return new Arr(copy);
            }

            /** 便捷重载：追加字符串。 */
            public Arr with(String value) {
                return with(value == null ? NULL : new Str(value));
            }

            /** 便捷重载：追加枚举，以其 {@code name()} 序列化。 */
            public Arr with(Enum<?> value) {
                return with(Json.of(value));
            }
        }

        /** JSON 字符串。 */
        record Str(String value) implements Value {
        }

        /** JSON 数值；保留原始字面量以避免格式失真。 */
        record Num(String literal) implements Value {
            /** 解析为 double。 */
            public double asDouble() {
                return Double.parseDouble(literal);
            }

            /** 解析为 long，非整数时抛出。 */
            public long asLong() {
                return Long.parseLong(literal);
            }
        }

        /** JSON 布尔。 */
        record Bool(boolean value) implements Value {
        }

        /** JSON null。 */
        record Null() implements Value {
        }

        /** 序列化为紧凑 JSON。 */
        default String toJson() {
            return Json.write(this, false);
        }

        /** 序列化为缩进两格的 JSON。 */
        default String toPrettyJson() {
            return Json.write(this, true);
        }

        /** 便捷判定。 */
        default boolean isNull() {
            return this instanceof Null;
        }
    }

    /** 创建空对象。 */
    public static Value.Obj object() {
        return Value.Obj.empty();
    }

    /** 创建空数组。 */
    public static Value.Arr array() {
        return Value.Arr.empty();
    }

    /** 包装字符串。 */
    public static Value of(String value) {
        return value == null ? NULL : new Value.Str(value);
    }

    /** 包装布尔。 */
    public static Value of(boolean value) {
        return new Value.Bool(value);
    }

    /** 包装整数。 */
    public static Value of(long value) {
        return new Value.Num(Long.toString(value));
    }

    /** 包装浮点；整数值不带小数点输出。 */
    public static Value of(double value) {
        if (value == Math.rint(value) && !Double.isInfinite(value)) {
            return new Value.Num(Long.toString((long) value));
        }
        return new Value.Num(Double.toString(value));
    }

    /** 包装枚举，以其 {@code name()} 写出。 */
    public static Value of(Enum<?> value) {
        return value == null ? NULL : new Value.Str(value.name());
    }

    /** 从可空值构造：null 变 JSON null。 */
    public static Value ofNullable(String value) {
        return value == null ? NULL : new Value.Str(value);
    }

    /** 解析 JSON 文本。 */
    public static Value parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON 输入为 null");
        }
        Parser parser = new Parser(text);
        return parser.parseDocument();
    }

    /** 序列化。 */
    public static String write(Value value, boolean pretty) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value == null ? NULL : value, pretty, 0);
        return sb.toString();
    }

    private static void writeValue(StringBuilder sb, Value value, boolean pretty, int depth) {
        switch (value) {
            case Value.Null ignored -> sb.append("null");
            case Value.Bool b -> sb.append(b.value());
            case Value.Num n -> sb.append(n.literal());
            case Value.Str s -> writeString(sb, s.value());
            case Value.Obj o -> writeObject(sb, o, pretty, depth);
            case Value.Arr a -> writeArray(sb, a, pretty, depth);
        }
    }

    private static void writeObject(StringBuilder sb, Value.Obj obj, boolean pretty, int depth) {
        if (obj.members().isEmpty()) {
            sb.append("{}");
            return;
        }
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Value> entry : obj.members().entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            newlineIndent(sb, pretty, depth + 1);
            writeString(sb, entry.getKey());
            sb.append(':');
            if (pretty) {
                sb.append(' ');
            }
            writeValue(sb, entry.getValue(), pretty, depth + 1);
        }
        newlineIndent(sb, pretty, depth);
        sb.append('}');
    }

    private static void writeArray(StringBuilder sb, Value.Arr arr, boolean pretty, int depth) {
        if (arr.elements().isEmpty()) {
            sb.append("[]");
            return;
        }
        sb.append('[');
        boolean first = true;
        for (Value element : arr.elements()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            newlineIndent(sb, pretty, depth + 1);
            writeValue(sb, element, pretty, depth + 1);
        }
        newlineIndent(sb, pretty, depth);
        sb.append(']');
    }

    private static void newlineIndent(StringBuilder sb, boolean pretty, int depth) {
        if (!pretty) {
            return;
        }
        sb.append('\n');
        sb.append("  ".repeat(Math.max(0, depth)));
    }

    private static void writeString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /** 递归下降解析器。 */
    private static final class Parser {
        private static final java.util.regex.Pattern NUMBER =
                java.util.regex.Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");

        private final String src;
        private int pos;

        Parser(String src) {
            this.src = src;
        }

        Value parseDocument() {
            skipWhitespace();
            Value value = parseValue();
            skipWhitespace();
            if (pos < src.length()) {
                throw error("文档结束后仍有内容");
            }
            return value;
        }

        private Value parseValue() {
            if (pos >= src.length()) {
                throw error("输入意外结束");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> new Value.Str(parseString());
                case 't' -> {
                    expectLiteral("true");
                    yield new Value.Bool(true);
                }
                case 'f' -> {
                    expectLiteral("false");
                    yield new Value.Bool(false);
                }
                case 'n' -> {
                    expectLiteral("null");
                    yield NULL;
                }
                default -> parseNumber();
            };
        }

        private Value parseObject() {
            expectChar('{');
            LinkedHashMap<String, Value> members = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                pos++;
                return new Value.Obj(members);
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expectChar(':');
                skipWhitespace();
                members.put(key, parseValue());
                skipWhitespace();
                char c = nextChar();
                if (c == '}') {
                    return new Value.Obj(members);
                }
                if (c != ',') {
                    throw error("对象中期望 ',' 或 '}'，实际为 '" + c + "'");
                }
            }
        }

        private Value parseArray() {
            expectChar('[');
            List<Value> elements = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                pos++;
                return new Value.Arr(elements);
            }
            while (true) {
                skipWhitespace();
                elements.add(parseValue());
                skipWhitespace();
                char c = nextChar();
                if (c == ']') {
                    return new Value.Arr(elements);
                }
                if (c != ',') {
                    throw error("数组中期望 ',' 或 ']'，实际为 '" + c + "'");
                }
            }
        }

        private Value parseNumber() {
            int start = pos;
            while (pos < src.length() && isNumberChar(src.charAt(pos))) {
                pos++;
            }
            if (pos == start) {
                throw error("期望一个值，实际为 '" + peek() + "'");
            }
            String literal = src.substring(start, pos);
            if (!NUMBER.matcher(literal).matches()) {
                throw error("非法的数字字面量 '" + literal + "'");
            }
            return new Value.Num(literal);
        }

        private String parseString() {
            expectChar('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= src.length()) {
                    throw error("字符串未闭合");
                }
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (pos >= src.length()) {
                    throw error("转义序列未结束");
                }
                char esc = src.charAt(pos++);
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > src.length()) {
                            throw error("\\u 转义不完整");
                        }
                        String hex = src.substring(pos, pos + 4);
                        pos += 4;
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException e) {
                            throw error("非法的 \\u 转义 '" + hex + "'");
                        }
                    }
                    default -> throw error("未知转义 '\\" + esc + "'");
                }
            }
        }

        private static boolean isNumberChar(char c) {
            return (c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E';
        }

        private void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private char peek() {
            return pos < src.length() ? src.charAt(pos) : '\0';
        }

        private char nextChar() {
            if (pos >= src.length()) {
                throw error("输入意外结束");
            }
            return src.charAt(pos++);
        }

        private void expectChar(char expected) {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw error("期望 '" + expected + "'");
            }
            pos++;
        }

        private void expectLiteral(String literal) {
            if (!src.startsWith(literal, pos)) {
                throw error("期望 '" + literal + "'");
            }
            pos += literal.length();
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException("JSON 解析失败（偏移 " + pos + "）：" + message);
        }
    }
}
