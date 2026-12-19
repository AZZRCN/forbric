package dev.forbric.platform.neoforge.fabric.transform;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The subset of a Fabric {@code *.mixins.json} that matters to a NeoForge host.
 *
 * <p>Fabric declares mixin configurations in {@code fabric.mod.json}:
 *
 * <pre>
 *   "mixins": ["lithium.mixins.json", "lithium-fabric.mixins.json"]
 * </pre>
 *
 * <p>NeoForge/FML declares them in {@code META-INF/neoforge.mods.toml}, read by
 * {@code ModFileParser.getMixinConfigs} as a list of {@code [[mixins]]} tables with a
 * {@code config} key. The resource itself is the same file, and Mixin reads it itself:
 * keys such as {@code package}, {@code plugin}, {@code mixins}, {@code client},
 * {@code server}, {@code refmap} and {@code injection} are Mixin's own and need no
 * translation at all.
 *
 * <p>What does need attention is what Fabric's metadata does <b>not</b> carry:
 *
 * <ul>
 * <li>{@code refmap} - see {@link #hasRefmap()}.</li>
 * <li>FML's optional {@code requiredMods} / {@code behaviorVersion} keys have no
 *     Fabric counterpart and are left unset, so FML applies its default behaviour
 *     version ({@code MixinFacade.DEFAULT_BEHAVIOUR_VERSION}).</li>
 * </ul>
 *
 * <p>This parser is intentionally tiny and dependency-free: it exists so the bridge
 * can inspect a config at discovery time without pulling a JSON library into the
 * transform package, and it only ever reads string/boolean/array-of-string members.
 */
public record FabricMixinConfig(
        String resourceName,
        String packageName,
        String plugin,
        String refmap,
        String compatibilityLevel,
        boolean required,
        List<String> commonMixins,
        List<String> clientMixins,
        List<String> serverMixins,
        List<String> allMixinClasses) {

    public FabricMixinConfig {
        commonMixins = List.copyOf(commonMixins);
        clientMixins = List.copyOf(clientMixins);
        serverMixins = List.copyOf(serverMixins);
        allMixinClasses = List.copyOf(allMixinClasses);
    }

    /**
     * Whether the config declares a {@code refmap}.
     *
     * <p>Measured on every Fabric jar available here (lithium, sodium, iris, c2me,
     * cyclops, architectury, ScalableLux x2 - eight jars, zero hits): on an
     * unobfuscated 26.2 the Loom toolchain emits <b>no</b> refmap, and the configs
     * carry no {@code refmap} key. A refmap that does show up must be remapped to the
     * runtime namespace before it can be trusted, because Mixin would otherwise
     * translate the config's names through a mapping built for a different namespace.
     */
    public boolean hasRefmap() {
        return refmap != null && !refmap.isBlank();
    }

    /** The FML metadata block that would register this config. */
    public String toNeoForgeMixinsToml() {
        return "[[mixins]]\nconfig = \"" + resourceName + "\"\n";
    }

    /**
     * Parses one mixin configuration.
     *
     * @throws AwTranslationException if the resource is not a JSON object
     */
    public static FabricMixinConfig parse(String resourceName, String json) {
        Object parsed = new MiniJson(json).parse();
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new AwTranslationException("Mixin config " + resourceName + " is not a JSON object");
        }

        List<String> common = strings(map.get("mixins"));
        List<String> client = strings(map.get("client"));
        List<String> server = strings(map.get("server"));

        List<String> all = new ArrayList<>(common.size() + client.size() + server.size());
        all.addAll(common);
        all.addAll(client);
        all.addAll(server);

        return new FabricMixinConfig(
                resourceName,
                string(map.get("package")),
                string(map.get("plugin")),
                string(map.get("refmap")),
                string(map.get("compatibilityLevel")),
                Boolean.TRUE.equals(map.get("required")),
                common,
                client,
                server,
                all);
    }

    private static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof String s)) {
                throw new AwTranslationException("Expected a string inside a mixin list, got: " + element);
            }
            out.add(s);
        }
        return out;
    }

    /**
     * A minimal JSON reader: objects, arrays, strings, numbers, booleans and null.
     *
     * <p>Written by hand so the transform package stays dependency-free; the mixin
     * configs it must read are machine-generated and use only this subset.
     */
    static final class MiniJson {

        private final String text;
        private int index;

        MiniJson(String text) {
            this.text = text;
        }

        Object parse() {
            skipWhitespace();
            Object value = readValue();
            skipWhitespace();
            if (index != text.length()) {
                throw fail("Trailing content");
            }
            return value;
        }

        private Object readValue() {
            if (index >= text.length()) {
                throw fail("Unexpected end of input");
            }
            char c = text.charAt(index);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            index++; // '{'
            skipWhitespace();
            if (peek() == '}') {
                index++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = readString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                map.put(key, readValue());
                skipWhitespace();
                char c = next();
                if (c == '}') {
                    return map;
                }
                if (c != ',') {
                    throw fail("Expected ',' or '}'");
                }
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            index++; // '['
            skipWhitespace();
            if (peek() == ']') {
                index++;
                return list;
            }
            while (true) {
                skipWhitespace();
                list.add(readValue());
                skipWhitespace();
                char c = next();
                if (c == ']') {
                    return list;
                }
                if (c != ',') {
                    throw fail("Expected ',' or ']'");
                }
            }
        }

        private String readString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escape = next();
                switch (escape) {
                    case '"', '\\', '/' -> out.append(escape);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        out.append((char) Integer.parseInt(text.substring(index, index + 4), 16));
                        index += 4;
                    }
                    default -> throw fail("Bad escape \\" + escape);
                }
            }
        }

        private Object readNumber() {
            int start = index;
            while (index < text.length() && "+-.eE0123456789".indexOf(text.charAt(index)) >= 0) {
                index++;
            }
            if (start == index) {
                throw fail("Expected a value");
            }
            return Double.valueOf(text.substring(start, index));
        }

        private Object readLiteral(String literal, Object value) {
            if (!text.startsWith(literal, index)) {
                throw fail("Expected " + literal);
            }
            index += literal.length();
            return value;
        }

        private char peek() {
            return index < text.length() ? text.charAt(index) : '\0';
        }

        private char next() {
            if (index >= text.length()) {
                throw fail("Unexpected end of input");
            }
            return text.charAt(index++);
        }

        private void expect(char expected) {
            if (next() != expected) {
                throw fail("Expected '" + expected + "'");
            }
        }

        private void skipWhitespace() {
            while (index < text.length() && Character.isWhitespace(text.charAt(index))) {
                index++;
            }
        }

        private AwTranslationException fail(String message) {
            return new AwTranslationException("JSON parse error at offset " + index + ": " + message);
        }
    }
}
