package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The JSON reader shared by this bootstrap, with the grammar <b>measured</b> equal to the Gson reader
 * that Mixin and Fabric Loader actually use.
 *
 * <h2>Why this is here instead of a JSON library</h2>
 * This class runs inside FML's <em>Early Services</em> {@link java.net.URLClassLoader}
 * ({@code FMLLoader.appendLoader}, which is built before mod discovery runs). Anything
 * this reader links against must already be visible to that loader, otherwise the reader
 * fails with {@link NoClassDefFoundError} before it can even look at a jar. The brief for
 * this workstream also requires the reader to be dependency-free beyond the FML SPI and
 * the JDK, so the project does not reuse {@code dev.forbric.json} from
 * {@code forbric-neutral.jar} despite that jar being available. Gson is therefore not on this
 * class path and could not be called even if the contract allowed it.
 *
 * <h2>Why it is lenient, and exactly how lenient</h2>
 * This reader used to implement RFC 8259 and nothing else. That was wrong twice over:
 *
 * <ul>
 *   <li>Mixin reads a mixin config with {@code new Gson().fromJson(reader, MixinConfig.class)}
 *       ({@code MixinConfig.create}, bytecode 50-77: constant-pool entry
 *       {@code org/spongepowered/include/com/google/gson/Gson}), and
 *       {@code Gson.fromJson(Reader, ...)} builds a <b>lenient</b> {@code JsonReader}.</li>
 *   <li>Fabric Loader reads {@code fabric.mod.json} through the same lenient reader.</li>
 * </ul>
 *
 * <p>So a file this reader rejected was <em>not</em> a file the game rejected: Mixin applied it and
 * every Forbric pass silently indexed nothing for it. The canonical case is
 * {@code polytone.mixins.json}, whose {@code "client"} array ends with a trailing comma.
 *
 * <p>The grammar implemented here is not "whatever seems reasonable"; it is the set of behaviours
 * that were <b>executed against both Gson parsers in the loader</b> and observed to be accepted by
 * both:
 *
 * <pre>
 *   accepted   trailing comma in an ARRAY          rejected  trailing comma in an OBJECT
 *   accepted   // , &#47;* *&#47; and # comments    rejected  a comment after the top-level value
 *   accepted   a UTF-8 BOM at the start            rejected  a BOM anywhere else
 *   accepted   single-quoted strings               rejected  an unterminated anything
 *   accepted   unquoted object names and values    rejected  trailing content / two documents
 *   accepted   ';' between members, '=' or '=&gt;'  rejected  a missing separator, a leading comma
 *              between name and value                       in an object, a top-level non-object
 *   accepted   duplicate keys, last one wins       rejected  an unknown escape such as backslash-x
 *   accepted   any raw character inside a string   rejected  a malformed unicode escape
 * </pre>
 *
 * <p>The full method and the fixture corpus are in
 * {@code platform/bootstrap/scripts/json-parity/} and
 * {@code probe/evidence/MIXIN-CONFIG-PARITY-2026-11-22.md}. Every row above is a fixture; the two
 * Gson parsers (the game's {@code com.google.gson} and Mixin's shaded copy) agree on all of them
 * except {@code \x}, where Mixin's older Gson accepts and the game's rejects. This reader follows the
 * game's (rejecting), deliberately: the same reader parses {@code fabric.mod.json}, and accepting a
 * string escape that the host's own Gson rejects would make Forbric load a mod Fabric refuses. The
 * cost is bounded and loud - a mixin config using {@code \x} is reported by
 * {@link MixinLayoutIndex} as a Forbric limitation rather than silently dropped.
 *
 * <p>Structurally faithful where it matters to a consumer: a trailing comma in an array produces the
 * same phantom {@code null} element Gson produces (measured: {@code [1,2,]} &rarr; {@code [1,2,null]}).
 * Mixin's {@code prepareMixins} skips null entries, so a mixin list is identical either way, and this
 * class does not hide the null from a caller that would care.
 *
 * <p>Malformed input still throws rather than degrading: a document that is neither JSON nor one of
 * the measured lenient forms is refused with a line and column, and {@link MixinLayoutIndex} turns
 * that refusal into a named ledger entry. Silent absence is the defect this grammar exists to end.
 *
 * <p>Mapping produced: object &rarr; {@link LinkedHashMap}, array &rarr; {@link ArrayList},
 * string &rarr; {@link String}, number &rarr; {@link Double}, boolean &rarr; {@link Boolean},
 * {@code null} &rarr; {@code null}.
 */
final class Json {
    /**
     * A construct Mixin's own Gson accepts and this reader deliberately does not.
     *
     * <p>Thrown so the config reporter can say "Mixin would apply this config, so the loss is ours"
     * instead of blaming the mod for a malformed file. Only the measured cases use it; everything
     * else is a plain {@link IllegalArgumentException} that both parsers reject.
     */
    static final class LenientGap extends IllegalArgumentException {
        LenientGap(String message) {
            super(message);
        }
    }

    /**
     * Gson's number grammar in the mode {@code fromJson(Reader, ...)} uses, verified token by token:
     * {@code -0} and {@code 1e5} are numbers; {@code 01}, {@code 1.}, {@code .5}, {@code +1},
     * {@code NaN} and {@code Infinity} are <b>strings</b>. A token that is not a number is a string,
     * not an error, which is why {@code {"a":tru}} parses.
     */
    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?");

    private final String src;
    private int pos;

    private Json(String src) {
        this.src = src;
    }

    static Object parse(String src) {
        var p = new Json(src);
        // Gson accepts a UTF-8 BOM at the very start of the document and nowhere else (measured:
        // leading BOM accepted, trailing/mid-document BOM is "trailing content" / "expected a value").
        if (!src.isEmpty() && src.charAt(0) == '\uFEFF') {
            p.pos = 1;
        }
        p.skipWhitespaceAndComments();
        var value = p.readValue();
        // Gson.fromJson(Reader, ...) reads exactly one value and then requires EOF, and that peek does
        // NOT skip comments: `{"a":1} // x` is rejected by both parsers while `{"a":1}` + newline is
        // accepted. So only whitespace may follow the top-level value.
        p.skipWhitespace();
        if (p.pos != p.src.length()) {
            throw p.error("trailing content after the top-level value");
        }
        return value;
    }

    // ------------------------------------------------------------------
    // Accessors used by FabricModJson and the mixin passes.
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    static Map<String, Object> asObject(Object value, String what) {
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException(what + " must be a JSON object, was " + typeName(value));
        }
        return (Map<String, Object>) value;
    }

    static Object get(Map<String, Object> object, String key) {
        return object.get(key);
    }

    static String optString(Map<String, Object> object, String key) {
        var value = object.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw new IllegalArgumentException("field '" + key + "' must be a string, was " + typeName(value));
        }
        return s;
    }

    static String typeName(Object value) {
        if (value == null) return "null";
        if (value instanceof Map) return "object";
        if (value instanceof List) return "array";
        if (value instanceof String) return "string";
        if (value instanceof Double) return "number";
        if (value instanceof Boolean) return "boolean";
        return value.getClass().getSimpleName();
    }

    // ------------------------------------------------------------------
    // Parser
    // ------------------------------------------------------------------

    private Object readValue() {
        skipWhitespaceAndComments();
        if (pos >= src.length()) {
            throw error("unexpected end of input");
        }
        char c = src.charAt(pos);
        return switch (c) {
            case '{' -> readObject();
            case '[' -> readArray();
            case '"', '\'' -> readString(c);
            default -> readUnquotedValue();
        };
    }

    private Map<String, Object> readObject() {
        expect('{');
        var result = new LinkedHashMap<String, Object>();
        skipWhitespaceAndComments();
        if (pos < src.length() && src.charAt(pos) == '}') {
            pos++;
            return result;
        }
        while (true) {
            skipWhitespaceAndComments();
            if (pos >= src.length()) {
                throw error("unexpected end of input in object");
            }
            char c = src.charAt(pos);
            var key = (c == '"' || c == '\'') ? readString(c) : readUnquotedName();
            skipWhitespaceAndComments();
            if (pos >= src.length()) {
                throw error("unexpected end of input after object name '" + key + "'");
            }
            c = src.charAt(pos);
            if (c == ':' || c == '=') {
                pos++;
                // Gson also accepts `=>`; the `>` is simply consumed as part of the separator.
                if (c == '=' && pos < src.length() && src.charAt(pos) == '>') {
                    pos++;
                }
            } else {
                throw error("expected ':' after object name '" + key + "'");
            }
            Object value = readValue();
            // Gson's JsonObject keeps the first insertion position and the LAST value.
            result.put(key, value);
            skipWhitespaceAndComments();
            if (pos >= src.length()) {
                throw error("unexpected end of input in object");
            }
            c = src.charAt(pos);
            if (c == ',' || c == ';') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                return result;
            }
            throw error("expected ',' or '}' in object");
        }
    }

    private List<Object> readArray() {
        expect('[');
        var result = new ArrayList<Object>();
        boolean afterSeparator = false;
        skipWhitespaceAndComments();
        if (pos < src.length() && src.charAt(pos) == ']') {
            pos++;
            return result;
        }
        while (true) {
            skipWhitespaceAndComments();
            char c = peek("in array");
            if (afterSeparator && c == ']') {
                // Measured: Gson's legacy lenient reader yields a NULL element for the slot after a
                // trailing comma ([1,2,] -> [1,2,null]). Kept rather than hidden; see the class doc.
                pos++;
                result.add(null);
                return result;
            }
            if (c == ',' || c == ';') {
                // Measured: [,] -> [null,null], [,1] -> [null,1], [1,,2] -> [1,null,2].
                pos++;
                result.add(null);
                afterSeparator = true;
                continue;
            }
            result.add(readValue());
            afterSeparator = false;
            skipWhitespaceAndComments();
            c = peek("in array");
            if (c == ',' || c == ';') {
                pos++;
                afterSeparator = true;
                continue;
            }
            if (c == ']') {
                pos++;
                return result;
            }
            throw error("expected ',' or ']' in array");
        }
    }

    private String readString(char quote) {
        expect(quote);
        var sb = new StringBuilder();
        while (true) {
            if (pos >= src.length()) {
                throw error("unterminated string");
            }
            char c = src.charAt(pos++);
            if (c == quote) {
                return sb.toString();
            }
            if (c != '\\') {
                // Raw newlines, tabs and other control characters inside a string are accepted by the
                // lenient reader (measured); they are appended verbatim.
                sb.append(c);
                continue;
            }
            if (pos >= src.length()) {
                throw error("unterminated escape sequence");
            }
            char esc = src.charAt(pos++);
            switch (esc) {
                case '"' -> sb.append('"');
                case '\'' -> sb.append('\'');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (pos + 4 > src.length()) {
                        throw error("truncated \\u escape");
                    }
                    var hex = src.substring(pos, pos + 4);
                    try {
                        sb.append((char) Integer.parseInt(hex, 16));
                    } catch (NumberFormatException e) {
                        throw error("invalid \\u escape '" + hex + "'");
                    }
                    pos += 4;
                }
                default -> throw lenientGap("the escape sequence '\\" + esc + "' is accepted by"
                        + " Mixin's Gson but not by this reader, which follows the game's Gson");
            }
        }
    }

    /** An object name that is not quoted: Gson reads it up to the same terminators a value uses. */
    private String readUnquotedName() {
        int start = pos;
        while (pos < src.length() && !isLiteralTerminator(src.charAt(pos))) {
            pos++;
        }
        if (pos == start) {
            throw error("expected an object name");
        }
        return src.substring(start, pos);
    }

    /**
     * A value that is not quoted: {@code true}/{@code false}/{@code null} by exact text, a number by
     * Gson's number grammar, and otherwise a string.
     */
    private Object readUnquotedValue() {
        int start = pos;
        while (pos < src.length() && !isLiteralTerminator(src.charAt(pos))) {
            pos++;
        }
        if (pos == start) {
            throw error("expected a value");
        }
        var token = src.substring(start, pos);
        return switch (token) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            case "null" -> null;
            default -> NUMBER.matcher(token).matches() ? (Object) Double.valueOf(token) : token;
        };
    }

    /**
     * Gson's unquoted-token terminators, from {@code JsonReader.nextUnquotedValue}. Getting this set
     * wrong changes where a token ends, and therefore both where an error is reported and whether a
     * token is a number or a string.
     */
    private static boolean isLiteralTerminator(char c) {
        return switch (c) {
            case '\t', '\n', '\r', ' ', ',', ':', ';', '{', '}', '[', ']', '\\', '/', '=', '#', '"', '\'' -> true;
            default -> false;
        };
    }

    private void skipWhitespace() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                return;
            }
        }
    }

    /**
     * Whitespace plus the three comment forms the lenient reader accepts: {@code // ...} to end of
     * line, {@code /* ... *&#47;} including newlines, and {@code # ...} to end of line.
     */
    private void skipWhitespaceAndComments() {
        while (true) {
            skipWhitespace();
            if (pos >= src.length()) {
                return;
            }
            char c = src.charAt(pos);
            if (c == '#') {
                skipToEndOfLine();
                continue;
            }
            if (c != '/' || pos + 1 >= src.length()) {
                return;
            }
            char next = src.charAt(pos + 1);
            if (next == '/') {
                skipToEndOfLine();
                continue;
            }
            if (next == '*') {
                int end = src.indexOf("*/", pos + 2);
                if (end < 0) {
                    pos = src.length();
                    throw error("unterminated comment");
                }
                pos = end + 2;
                continue;
            }
            return;
        }
    }

    private void skipToEndOfLine() {
        while (pos < src.length() && src.charAt(pos) != '\n') {
            pos++;
        }
        if (pos < src.length()) {
            pos++;
        }
    }

    private char peek(String where) {
        if (pos >= src.length()) {
            throw error("unexpected end of input " + where);
        }
        return src.charAt(pos);
    }

    private void expect(char c) {
        if (peek("") != c) {
            throw error("expected '" + c + "' but found '" + src.charAt(pos) + "'");
        }
        pos++;
    }

    private IllegalArgumentException lenientGap(String message) {
        return new LenientGap(message + positionSuffix());
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message + positionSuffix());
    }

    private String positionSuffix() {
        int line = 1;
        int col = 1;
        for (int i = 0; i < Math.min(pos, src.length()); i++) {
            if (src.charAt(i) == '\n') {
                line++;
                col = 1;
            } else {
                col++;
            }
        }
        return " (line " + line + ", column " + col + ")";
    }
}
