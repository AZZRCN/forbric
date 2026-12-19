package dev.toolkit.core.item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tiny JSON subset the preset files need, with no Gson dependency so the
 * preset round trip runs in a plain JVM exactly as it does in the client.
 *
 * <p>Objects keep insertion order, strings escape the standard characters, and
 * numbers keep their source text so an {@code int} field does not silently become
 * {@code 1.0}. Malformed input throws {@link FormatException}; the preset store
 * catches it and refuses the file rather than propagating it.
 */
public final class Json {

    public static final class FormatException extends RuntimeException {
        public FormatException(String message) {
            super(message);
        }
    }

    private Json() {}

    public sealed interface Value permits ObjectValue, ArrayValue, StringValue, NumberValue,
            BooleanValue, NullValue {}

    public record ObjectValue(Map<String, Value> entries) implements Value {
        public ObjectValue {
            entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
        }

        public static ObjectValue of() {
            return new ObjectValue(Map.of());
        }

        public Value get(String key) {
            return this.entries.get(key);
        }
    }

    public record ArrayValue(List<Value> values) implements Value {
        public ArrayValue {
            values = List.copyOf(values);
        }
    }

    public record StringValue(String value) implements Value {}

    public record NumberValue(String literal) implements Value {
        public double asDouble() {
            return Double.parseDouble(this.literal);
        }

        public int asInt() {
            return (int) Long.parseLong(this.literal);
        }

        public long asLong() {
            return Long.parseLong(this.literal);
        }
    }

    public record BooleanValue(boolean value) implements Value {}

    public record NullValue() implements Value {}

    public static final NullValue NULL = new NullValue();

    // ------------------------------------------------------------------ parsing

    public static Value parse(String text) {
        if (text == null) {
            throw new FormatException("no text");
        }
        Parser parser = new Parser(text);
        Value value = parser.value(0);
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("trailing characters");
        }
        return value;
    }

    private static final class Parser {
        private final String text;
        private int index;

        Parser(String text) {
            this.text = text;
        }

        boolean atEnd() {
            return this.index >= this.text.length();
        }

        void skipWhitespace() {
            while (!atEnd() && Character.isWhitespace(this.text.charAt(this.index))) {
                this.index++;
            }
        }

        FormatException error(String message) {
            return new FormatException(message + " at offset " + this.index);
        }

        private char peek() {
            return atEnd() ? '\0' : this.text.charAt(this.index);
        }

        private char take() {
            if (atEnd()) {
                throw error("unexpected end of input");
            }
            return this.text.charAt(this.index++);
        }

        Value value(int depth) {
            if (depth > 64) {
                throw error("nesting deeper than 64");
            }
            skipWhitespace();
            char c = peek();
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> new StringValue(string());
                case 't' -> literal("true", new BooleanValue(true));
                case 'f' -> literal("false", new BooleanValue(false));
                case 'n' -> literal("null", NULL);
                default -> number();
            };
        }

        private Value literal(String word, Value value) {
            if (!this.text.startsWith(word, this.index)) {
                throw error("expected '" + word + "'");
            }
            this.index += word.length();
            return value;
        }

        private ObjectValue object(int depth) {
            this.index++;
            Map<String, Value> entries = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                this.index++;
                return new ObjectValue(entries);
            }
            while (true) {
                skipWhitespace();
                if (peek() != '"') {
                    throw error("expected a quoted key");
                }
                String key = string();
                skipWhitespace();
                if (take() != ':') {
                    throw error("expected ':'");
                }
                if (entries.containsKey(key)) {
                    throw error("duplicate key '" + key + "'");
                }
                entries.put(key, value(depth + 1));
                skipWhitespace();
                char next = take();
                if (next == ',') {
                    continue;
                }
                if (next == '}') {
                    return new ObjectValue(entries);
                }
                throw error("expected ',' or '}'");
            }
        }

        private ArrayValue array(int depth) {
            this.index++;
            List<Value> values = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                this.index++;
                return new ArrayValue(values);
            }
            while (true) {
                values.add(value(depth + 1));
                skipWhitespace();
                char next = take();
                if (next == ',') {
                    continue;
                }
                if (next == ']') {
                    return new ArrayValue(values);
                }
                throw error("expected ',' or ']'");
            }
        }

        private String string() {
            if (take() != '"') {
                throw error("expected '\"'");
            }
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = take();
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escaped = take();
                switch (escaped) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (this.index + 4 > this.text.length()) {
                            throw error("truncated \\u escape");
                        }
                        String hex = this.text.substring(this.index, this.index + 4);
                        try {
                            out.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException bad) {
                            throw error("invalid \\u escape '" + hex + "'");
                        }
                        this.index += 4;
                    }
                    default -> throw error("invalid escape '\\" + escaped + "'");
                }
            }
        }

        private NumberValue number() {
            int start = this.index;
            if (peek() == '-' || peek() == '+') {
                this.index++;
            }
            while (!atEnd()) {
                char c = this.text.charAt(this.index);
                if (Character.isDigit(c) || c == '.' || c == 'e' || c == 'E' || c == '-'
                        || c == '+') {
                    this.index++;
                } else {
                    break;
                }
            }
            String raw = this.text.substring(start, this.index);
            if (raw.isEmpty() || raw.equals("-") || raw.equals("+")) {
                throw error("expected a value");
            }
            try {
                Double.parseDouble(raw);
            } catch (NumberFormatException bad) {
                throw error("invalid number '" + raw + "'");
            }
            return new NumberValue(raw);
        }
    }

    // ------------------------------------------------------------------ writing

    public static String write(Value value) {
        StringBuilder out = new StringBuilder();
        append(value, out, 0);
        return out.toString();
    }

    public static String writePretty(Value value) {
        StringBuilder out = new StringBuilder();
        appendPretty(value, out, 0);
        return out.append('\n').toString();
    }

    private static void append(Value value, StringBuilder out, int depth) {
        if (value == null || value instanceof NullValue) {
            out.append("null");
        } else if (value instanceof ObjectValue object) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Value> entry : object.entries().entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                quote(entry.getKey(), out);
                out.append(':');
                append(entry.getValue(), out, depth + 1);
            }
            out.append('}');
        } else if (value instanceof ArrayValue array) {
            out.append('[');
            for (int i = 0; i < array.values().size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                append(array.values().get(i), out, depth + 1);
            }
            out.append(']');
        } else if (value instanceof StringValue string) {
            quote(string.value(), out);
        } else if (value instanceof NumberValue number) {
            out.append(number.literal());
        } else if (value instanceof BooleanValue bool) {
            out.append(bool.value());
        } else {
            throw new FormatException("unknown JSON value " + value.getClass());
        }
    }

    private static void appendPretty(Value value, StringBuilder out, int depth) {
        String indent = "  ".repeat(depth);
        String inner = "  ".repeat(depth + 1);
        if (value instanceof ObjectValue object) {
            if (object.entries().isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            int i = 0;
            for (Map.Entry<String, Value> entry : object.entries().entrySet()) {
                out.append(inner);
                quote(entry.getKey(), out);
                out.append(": ");
                appendPretty(entry.getValue(), out, depth + 1);
                out.append(++i < object.entries().size() ? ",\n" : "\n");
            }
            out.append(indent).append('}');
        } else if (value instanceof ArrayValue array) {
            if (array.values().isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            for (int i = 0; i < array.values().size(); i++) {
                out.append(inner);
                appendPretty(array.values().get(i), out, depth + 1);
                out.append(i + 1 < array.values().size() ? ",\n" : "\n");
            }
            out.append(indent).append(']');
        } else {
            append(value, out, depth);
        }
    }

    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
