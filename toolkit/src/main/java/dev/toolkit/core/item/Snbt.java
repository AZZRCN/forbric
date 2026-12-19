package dev.toolkit.core.item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A small, dependency-free SNBT (stringified NBT) model, parser and canonical
 * writer.
 *
 * <p>Why this exists instead of calling the game's {@code TagParser} directly:
 * the item workshop's NBT validation and its preset round trip must be provable
 * in a plain JVM (the offline gate never loads a Minecraft class). The client
 * layer converts this tree to a real {@code CompoundTag} with a thin bridge, so
 * the validated tree and the written tag are the same data, not two parsers with
 * two ideas of what is valid.
 *
 * <p>Bounds are deliberate: depth 32, 20,000 values, 1 MiB of text. A malformed
 * value or a bound violation throws {@link ParseException}; callers turn that
 * into a refused edit, never a crash.
 *
 * <p>Canonical output sorts compound keys, quotes values only when needed, and
 * uses the game's numeric suffixes, so two equal trees render to equal strings
 * (the same determinism property {@code SnapshotService.canonicalNbt} has for
 * real tags).
 */
public final class Snbt {

    public static final int MAX_DEPTH = 32;
    public static final int MAX_VALUES = 20_000;
    public static final int MAX_TEXT = 1 << 20;

    private Snbt() {}

    // ------------------------------------------------------------------ values

    public sealed interface Value permits Compound, ListValue, ByteValue, ShortValue,
            IntValue, LongValue, FloatValue, DoubleValue, StringValue, ByteArray,
            IntArray, LongArray {}

    public record Compound(Map<String, Value> entries) implements Value {
        public Compound {
            entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
        }

        public static Compound of() {
            return new Compound(Map.of());
        }

        public Value get(String key) {
            return this.entries.get(key);
        }

        public boolean isEmpty() {
            return this.entries.isEmpty();
        }
    }

    public record ListValue(List<Value> values) implements Value {
        public ListValue {
            values = List.copyOf(values);
        }
    }

    public record ByteValue(byte value) implements Value {}

    public record ShortValue(short value) implements Value {}

    public record IntValue(int value) implements Value {}

    public record LongValue(long value) implements Value {}

    public record FloatValue(float value) implements Value {}

    public record DoubleValue(double value) implements Value {}

    public record StringValue(String value) implements Value {
        public StringValue {
            if (value == null) {
                throw new IllegalArgumentException("string value cannot be null");
            }
        }
    }

    public record ByteArray(byte[] values) implements Value {
        public ByteArray {
            values = values.clone();
        }
    }

    public record IntArray(int[] values) implements Value {
        public IntArray {
            values = values.clone();
        }
    }

    public record LongArray(long[] values) implements Value {
        public LongArray {
            values = values.clone();
        }
    }

    // ------------------------------------------------------------------ parsing

    /** A malformed SNBT value. The message names the offset; it is safe to show. */
    public static final class ParseException extends RuntimeException {
        public ParseException(String message) {
            super(message);
        }
    }

    public static Value parse(String text) {
        if (text == null) {
            throw new ParseException("no text");
        }
        if (text.length() > MAX_TEXT) {
            throw new ParseException("text is " + text.length() + " characters, limit is " + MAX_TEXT);
        }
        Parser parser = new Parser(text);
        Value value = parser.value(0);
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("trailing characters after the value");
        }
        return value;
    }

    /** Parses a value that must be a compound, which is what a custom-data tag is. */
    public static Compound parseCompound(String text) {
        Value value = parse(text);
        if (!(value instanceof Compound compound)) {
            throw new ParseException("root must be a compound {...}, found " + kindName(value));
        }
        return compound;
    }

    /** True when {@code text} parses as a compound; used by validation. */
    public static boolean isValidCompound(String text) {
        try {
            parseCompound(text);
            return true;
        } catch (ParseException failure) {
            return false;
        }
    }

    /** Parses and returns the failure message instead of throwing. */
    public static String check(String text) {
        try {
            parseCompound(text);
            return "";
        } catch (ParseException failure) {
            return failure.getMessage();
        }
    }

    private static final class Parser {
        private final String text;
        private int index;
        private int values;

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

        ParseException error(String message) {
            return new ParseException(message + " at offset " + this.index);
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

        private void expect(char expected) {
            skipWhitespace();
            if (peek() != expected) {
                throw error("expected '" + expected + "'");
            }
            this.index++;
        }

        Value value(int depth) {
            if (depth > MAX_DEPTH) {
                throw error("nesting deeper than " + MAX_DEPTH);
            }
            if (++this.values > MAX_VALUES) {
                throw error("more than " + MAX_VALUES + " values");
            }
            skipWhitespace();
            if (atEnd()) {
                throw error("expected a value");
            }
            char c = peek();
            if (c == '{') {
                return compound(depth);
            }
            if (c == '[') {
                return listOrArray(depth);
            }
            if (c == '"' || c == '\'') {
                return new StringValue(quoted());
            }
            return bare();
        }

        private Compound compound(int depth) {
            expect('{');
            Map<String, Value> entries = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                this.index++;
                return new Compound(entries);
            }
            while (true) {
                skipWhitespace();
                String key = (peek() == '"' || peek() == '\'') ? quoted() : bareKey();
                if (entries.containsKey(key)) {
                    throw error("duplicate key '" + key + "'");
                }
                expect(':');
                entries.put(key, value(depth + 1));
                skipWhitespace();
                char next = take();
                if (next == ',') {
                    continue;
                }
                if (next == '}') {
                    return new Compound(entries);
                }
                throw error("expected ',' or '}'");
            }
        }

        private Value listOrArray(int depth) {
            expect('[');
            skipWhitespace();
            char type = peek();
            if ((type == 'B' || type == 'b' || type == 'I' || type == 'i'
                    || type == 'L' || type == 'l') && this.index + 1 < this.text.length()
                    && this.text.charAt(this.index + 1) == ';') {
                this.index += 2;
                return typedArray(type, depth);
            }
            List<Value> values = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                this.index++;
                return new ListValue(values);
            }
            while (true) {
                values.add(value(depth + 1));
                skipWhitespace();
                char next = take();
                if (next == ',') {
                    continue;
                }
                if (next == ']') {
                    return new ListValue(values);
                }
                throw error("expected ',' or ']'");
            }
        }

        private Value typedArray(char type, int depth) {
            if (depth + 1 > MAX_DEPTH) {
                throw error("nesting deeper than " + MAX_DEPTH);
            }
            List<String> pieces = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                this.index++;
            } else {
                while (true) {
                    skipWhitespace();
                    int start = this.index;
                    while (!atEnd() && peek() != ',' && peek() != ']') {
                        this.index++;
                    }
                    String piece = this.text.substring(start, this.index).trim();
                    if (piece.isEmpty()) {
                        throw error("empty array element");
                    }
                    pieces.add(piece);
                    skipWhitespace();
                    char next = take();
                    if (next == ',') {
                        continue;
                    }
                    if (next == ']') {
                        break;
                    }
                    throw error("expected ',' or ']'");
                }
            }
            if (++this.values > MAX_VALUES) {
                throw error("more than " + MAX_VALUES + " values");
            }
            try {
                if (type == 'B' || type == 'b') {
                    byte[] out = new byte[pieces.size()];
                    for (int i = 0; i < out.length; i++) {
                        out[i] = (byte) Integer.parseInt(pieces.get(i).replaceFirst("[bB]$", ""));
                    }
                    return new ByteArray(out);
                }
                if (type == 'I' || type == 'i') {
                    int[] out = new int[pieces.size()];
                    for (int i = 0; i < out.length; i++) {
                        out[i] = Integer.parseInt(pieces.get(i).replaceFirst("[iI]$", ""));
                    }
                    return new IntArray(out);
                }
                long[] out = new long[pieces.size()];
                for (int i = 0; i < out.length; i++) {
                    out[i] = Long.parseLong(pieces.get(i).replaceFirst("[lL]$", ""));
                }
                return new LongArray(out);
            } catch (NumberFormatException bad) {
                throw error("invalid typed-array element: " + bad.getMessage());
            }
        }

        private String quoted() {
            char quote = take();
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = take();
                if (c == quote) {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escaped = take();
                switch (escaped) {
                    case '\\' -> out.append('\\');
                    case '"' -> out.append('"');
                    case '\'' -> out.append('\'');
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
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

        private String bareKey() {
            int start = this.index;
            while (!atEnd()) {
                char c = this.text.charAt(this.index);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.'
                        || c == '+') {
                    this.index++;
                } else {
                    break;
                }
            }
            if (start == this.index) {
                throw error("expected a key");
            }
            return this.text.substring(start, this.index);
        }

        private Value bare() {
            int start = this.index;
            while (!atEnd()) {
                char c = this.text.charAt(this.index);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.'
                        || c == '+' || c == 'e' || c == 'E') {
                    this.index++;
                } else {
                    break;
                }
            }
            if (start == this.index) {
                throw error("expected a value");
            }
            String raw = this.text.substring(start, this.index);
            if (raw.equals("true")) {
                return new ByteValue((byte) 1);
            }
            if (raw.equals("false")) {
                return new ByteValue((byte) 0);
            }
            try {
                return number(raw);
            } catch (NumberFormatException bad) {
                throw error("invalid value '" + raw + "'");
            }
        }

        private static Value number(String raw) {
            char last = raw.charAt(raw.length() - 1);
            String digits = raw.substring(0, raw.length() - 1);
            return switch (last) {
                case 'b', 'B' -> new ByteValue(Byte.parseByte(digits));
                case 's', 'S' -> new ShortValue(Short.parseShort(digits));
                case 'i', 'I' -> new IntValue(Integer.parseInt(digits));
                case 'l', 'L' -> new LongValue(Long.parseLong(digits));
                case 'f', 'F' -> new FloatValue(Float.parseFloat(digits));
                case 'd', 'D' -> new DoubleValue(Double.parseDouble(digits));
                default -> {
                    if (raw.contains(".") || raw.contains("e") || raw.contains("E")) {
                        yield new DoubleValue(Double.parseDouble(raw));
                    }
                    yield new IntValue(Integer.parseInt(raw));
                }
            };
        }
    }

    // ------------------------------------------------------------------ writing

    public static String render(Value value) {
        StringBuilder out = new StringBuilder();
        append(value, out, 0);
        return out.toString();
    }

    private static void append(Value value, StringBuilder out, int depth) {
        if (depth > MAX_DEPTH) {
            throw new ParseException("value tree deeper than " + MAX_DEPTH);
        }
        if (value == null) {
            out.append("0b");
        } else if (value instanceof Compound compound) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Value> entry : new TreeMap<>(compound.entries()).entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(quoteIfNeeded(entry.getKey())).append(':');
                append(entry.getValue(), out, depth + 1);
            }
            out.append('}');
        } else if (value instanceof ListValue list) {
            out.append('[');
            for (int i = 0; i < list.values().size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                append(list.values().get(i), out, depth + 1);
            }
            out.append(']');
        } else if (value instanceof ByteValue b) {
            out.append(b.value()).append('b');
        } else if (value instanceof ShortValue s) {
            out.append(s.value()).append('s');
        } else if (value instanceof IntValue i) {
            out.append(i.value());
        } else if (value instanceof LongValue l) {
            out.append(l.value()).append('L');
        } else if (value instanceof FloatValue f) {
            out.append(Float.toString(f.value())).append('f');
        } else if (value instanceof DoubleValue d) {
            out.append(Double.toString(d.value())).append('d');
        } else if (value instanceof StringValue s) {
            // String values are always quoted: an unquoted token is ambiguous with
            // a numeric literal (e.g. a string "a" would re-parse as an error, and
            // "1" would re-parse as an int). Keys may stay bare.
            quote(s.value(), out);
        } else if (value instanceof ByteArray bytes) {
            out.append("[B;");
            for (int i = 0; i < bytes.values().length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(bytes.values()[i]).append('b');
            }
            out.append(']');
        } else if (value instanceof IntArray ints) {
            out.append("[I;");
            for (int i = 0; i < ints.values().length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(ints.values()[i]);
            }
            out.append(']');
        } else if (value instanceof LongArray longs) {
            out.append("[L;");
            for (int i = 0; i < longs.values().length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(longs.values()[i]).append('L');
            }
            out.append(']');
        } else {
            throw new ParseException("unknown value type " + value.getClass());
        }
    }

    private static String quoteIfNeeded(String text) {
        if (isBare(text)) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        quote(text, out);
        return out.toString();
    }

    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\t' -> out.append("\\t");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        out.append('"');
    }

    private static boolean isBare(String text) {
        if (text.isEmpty() || startsWithNumber(text)) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.'
                    || c == '+')) {
                return false;
            }
        }
        return !text.equals("true") && !text.equals("false");
    }

    private static boolean startsWithNumber(String text) {
        char c = text.charAt(0);
        return c == '-' || c == '+' || Character.isDigit(c);
    }

    public static String kindName(Value value) {
        if (value instanceof Compound) {
            return "compound";
        }
        if (value instanceof ListValue) {
            return "list";
        }
        if (value instanceof StringValue) {
            return "string";
        }
        if (value instanceof ByteArray || value instanceof IntArray || value instanceof LongArray) {
            return "array";
        }
        return "number";
    }

    // ---------------------------------------------------------- flatten / paths

    /**
     * Flattens a compound to sorted {@code path = canonical value} leaves. A path
     * segment is a key, followed by {@code [n]} for each list index, e.g.
     * {@code display.Name} or {@code list[0].id}. Keys containing dots or brackets
     * cannot be addressed by a path; the raw SNBT editor is the escape hatch, and
     * this is stated in the UI.
     */
    public static Map<String, String> flatten(Compound root) {
        Map<String, String> out = new TreeMap<>();
        flattenInto("", root, out, 0);
        return out;
    }

    private static void flattenInto(String path, Value value, Map<String, String> out, int depth) {
        if (value == null || depth > MAX_DEPTH || out.size() > MAX_VALUES) {
            return;
        }
        if (value instanceof Compound compound) {
            if (compound.isEmpty()) {
                out.put(path, "{}");
                return;
            }
            for (Map.Entry<String, Value> entry : compound.entries().entrySet()) {
                flattenInto(path.isEmpty() ? entry.getKey() : path + "." + entry.getKey(),
                        entry.getValue(), out, depth + 1);
            }
            return;
        }
        if (value instanceof ListValue list) {
            if (list.values().isEmpty()) {
                out.put(path, "[]");
                return;
            }
            for (int i = 0; i < list.values().size(); i++) {
                flattenInto(path + "[" + i + "]", list.values().get(i), out, depth + 1);
            }
            return;
        }
        out.put(path, render(value));
    }

    /** Reads a leaf at {@code path}; returns null when it does not exist. */
    public static Value get(Compound root, String path) {
        List<Segment> segments = parsePath(path);
        Value current = root;
        for (Segment segment : segments) {
            current = step(current, segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    /** Replaces the leaf at {@code path}, creating intermediate compounds/lists. */
    public static Compound set(Compound root, String path, Value value) {
        List<Segment> segments = parsePath(path);
        if (segments.isEmpty()) {
            if (value instanceof Compound compound) {
                return compound;
            }
            throw new ParseException("the root must stay a compound");
        }
        return (Compound) setInto(root, segments, 0, value, "root");
    }

    private static Value setInto(Value current, List<Segment> segments, int index, Value value,
            String where) {
        Segment segment = segments.get(index);
        boolean last = index == segments.size() - 1;
        if (segment.index() >= 0) {
            if (!(current instanceof ListValue list)) {
                throw new ParseException("'" + where + "' is not a list");
            }
            List<Value> values = new ArrayList<>(list.values());
            while (values.size() <= segment.index()) {
                values.add(Compound.of());
            }
            if (last) {
                values.set(segment.index(), value);
            } else {
                values.set(segment.index(),
                        setInto(values.get(segment.index()), segments, index + 1, value,
                                segment.display()));
            }
            return new ListValue(values);
        }
        if (!(current instanceof Compound compound)) {
            throw new ParseException("'" + where + "' is not a compound");
        }
        Map<String, Value> entries = new LinkedHashMap<>(compound.entries());
        if (last) {
            entries.put(segment.key(), value);
        } else {
            Value child = entries.get(segment.key());
            if (child == null) {
                child = segments.get(index + 1).index() >= 0 ? new ListValue(List.of()) : Compound.of();
            }
            entries.put(segment.key(), setInto(child, segments, index + 1, value, segment.display()));
        }
        return new Compound(entries);
    }

    /** Removes the leaf at {@code path}; a missing path is a no-op. */
    public static Compound remove(Compound root, String path) {
        List<Segment> segments = parsePath(path);
        if (segments.isEmpty()) {
            return root;
        }
        return removeFrom(root, segments, 0, "root");
    }

    private static Compound removeFrom(Compound current, List<Segment> segments, int index,
            String where) {
        Segment segment = segments.get(index);
        if (segment.index() >= 0) {
            throw new ParseException("cannot remove a list index directly; edit the list value");
        }
        Map<String, Value> entries = new LinkedHashMap<>(current.entries());
        if (index == segments.size() - 1) {
            entries.remove(segment.key());
            return new Compound(entries);
        }
        Value child = entries.get(segment.key());
        if (child instanceof Compound compound) {
            entries.put(segment.key(), removeFrom(compound, segments, index + 1, segment.key()));
        } else if (child instanceof ListValue list) {
            entries.put(segment.key(), removeFromList(list, segments, index + 1, segment.key()));
        }
        return new Compound(entries);
    }

    private static ListValue removeFromList(ListValue list, List<Segment> segments, int index,
            String where) {
        Segment segment = segments.get(index);
        if (segment.index() < 0 || segment.index() >= list.values().size()) {
            return list;
        }
        List<Value> values = new ArrayList<>(list.values());
        if (index == segments.size() - 1) {
            values.remove(segment.index());
        } else {
            Value child = values.get(segment.index());
            if (child instanceof Compound compound) {
                values.set(segment.index(),
                        removeFrom(compound, segments, index + 1, segment.display()));
            } else if (child instanceof ListValue nested) {
                values.set(segment.index(), removeFromList(nested, segments, index + 1,
                        segment.display()));
            }
        }
        return new ListValue(values);
    }

    private record Segment(String key, int index) {
        String display() {
            return this.index >= 0 ? "[" + this.index + "]" : this.key;
        }
    }

    /** Parses {@code a.b[0].c} into segments. Bracketed indices must follow a key. */
    static List<Segment> parsePath(String path) {
        if (path == null || path.isBlank()) {
            return List.of();
        }
        List<Segment> out = new ArrayList<>();
        int i = 0;
        StringBuilder key = new StringBuilder();
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '.') {
                if (key.isEmpty()) {
                    // A dot directly after a list index is the separator between
                    // "the list element" and the next key, e.g. a[0].b.
                    if (!out.isEmpty() && out.get(out.size() - 1).index() >= 0) {
                        i++;
                        continue;
                    }
                    throw new ParseException("empty path segment at " + i);
                }
                out.add(new Segment(key.toString(), -1));
                key.setLength(0);
                i++;
                continue;
            }
            if (c == '[') {
                int close = path.indexOf(']', i);
                if (close < 0) {
                    throw new ParseException("unclosed '[' at " + i);
                }
                if (!key.isEmpty()) {
                    out.add(new Segment(key.toString(), -1));
                    key.setLength(0);
                }
                try {
                    out.add(new Segment("", Integer.parseInt(path.substring(i + 1, close))));
                } catch (NumberFormatException bad) {
                    throw new ParseException("invalid list index at " + i);
                }
                i = close + 1;
                continue;
            }
            key.append(c);
            i++;
        }
        if (!key.isEmpty()) {
            out.add(new Segment(key.toString(), -1));
        }
        return out;
    }

    private static Value step(Value current, Segment segment) {
        if (segment.index() >= 0) {
            if (current instanceof ListValue list
                    && segment.index() < list.values().size()) {
                return list.values().get(segment.index());
            }
            return null;
        }
        if (current instanceof Compound compound) {
            return compound.get(segment.key());
        }
        return null;
    }
}
