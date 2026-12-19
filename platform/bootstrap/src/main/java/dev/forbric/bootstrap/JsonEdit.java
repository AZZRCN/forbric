package dev.forbric.bootstrap;

/**
 * A surgical text edit that sets (or adds) the top-level {@code refmap} member of a mixin config.
 *
 * <h2>Why not parse and re-serialise</h2>
 * {@link Json} parses numbers as {@code Double}. Re-emitting a config would rewrite
 * {@code "defaultRequire": 1} as {@code 1.0}, and this file is fed to Mixin's Gson deserialiser, where
 * an injector option is an {@code int}. Preserving every other byte of the file is the only way to
 * guarantee the shadowed config means exactly what the mod's own config meant.
 *
 * <p>The edit is therefore positional: walk the top-level members, replace the value span of an
 * existing {@code refmap} key, or insert a new first member. The caller re-parses both the original
 * and the edited text and compares every other key, so a mistake here cannot reach Mixin.
 */
final class JsonEdit {

    private JsonEdit() {}

    /**
     * @return the config text with {@code "refmap"} set to {@code refmapName}
     * @throws IllegalArgumentException if the text is not a JSON object this can walk
     */
    static String withRefmap(String text, String refmapName) {
        int brace = text.indexOf('{');
        if (brace < 0) {
            throw new IllegalArgumentException("no top-level JSON object");
        }
        int pos = skipWhitespace(text, brace + 1);
        if (pos < text.length() && text.charAt(pos) == '}') {
            // Empty object: add the member with no trailing comma.
            return text.substring(0, brace + 1) + quote("refmap") + ":" + quote(refmapName)
                    + text.substring(pos);
        }
        while (true) {
            pos = skipWhitespace(text, pos);
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IllegalArgumentException("expected a key at offset " + pos);
            }
            int keyEnd = endOfString(text, pos);
            String key = text.substring(pos + 1, keyEnd - 1);
            pos = skipWhitespace(text, keyEnd);
            if (pos >= text.length() || text.charAt(pos) != ':') {
                throw new IllegalArgumentException("expected ':' at offset " + pos);
            }
            pos = skipWhitespace(text, pos + 1);
            int valueStart = pos;
            int valueEnd = endOfValue(text, pos);
            if ("refmap".equals(key)) {
                return text.substring(0, valueStart) + quote(refmapName) + text.substring(valueEnd);
            }
            pos = skipWhitespace(text, valueEnd);
            if (pos < text.length() && text.charAt(pos) == ',') {
                pos++;
                continue;
            }
            break;
        }
        // No refmap member: insert one first.
        return text.substring(0, brace + 1) + quote("refmap") + ":" + quote(refmapName) + ","
                + text.substring(brace + 1);
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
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
        return out.append('"').toString();
    }

    private static int skipWhitespace(String text, int pos) {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
        return pos;
    }

    /** {@code pos} is at an opening quote; returns the offset just past the closing quote. */
    private static int endOfString(String text, int pos) {
        int i = pos + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '"') {
                return i + 1;
            }
            i++;
        }
        throw new IllegalArgumentException("unterminated string at offset " + pos);
    }

    /** {@code pos} is at the first character of a value; returns the offset just past it. */
    private static int endOfValue(String text, int pos) {
        if (pos >= text.length()) {
            throw new IllegalArgumentException("expected a value at offset " + pos);
        }
        char c = text.charAt(pos);
        if (c == '"') {
            return endOfString(text, pos);
        }
        if (c == '{' || c == '[') {
            int depth = 0;
            int i = pos;
            while (i < text.length()) {
                char d = text.charAt(i);
                if (d == '"') {
                    i = endOfString(text, i);
                    continue;
                }
                if (d == '{' || d == '[') {
                    depth++;
                } else if (d == '}' || d == ']') {
                    depth--;
                    if (depth == 0) {
                        return i + 1;
                    }
                }
                i++;
            }
            throw new IllegalArgumentException("unterminated container at offset " + pos);
        }
        int i = pos;
        while (i < text.length()) {
            char d = text.charAt(i);
            if (d == ',' || d == '}' || d == ']' || Character.isWhitespace(d)) {
                return i;
            }
            i++;
        }
        return i;
    }
}
