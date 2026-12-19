package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the refmap resource that carries the repaired selectors.
 *
 * <h2>Why a refmap is the right carrier</h2>
 * Mixin applies the config's reference mapper to the raw {@code method = ...} string <b>before</b>
 * parsing it ({@code MemberInfo.parse}: {@code name = context.remap(name)} then
 * {@code int parenPos = name.indexOf('(')}), and the mapper is the one the config's {@code refmap} key
 * names. A mapping whose value is a descriptor-bearing selector therefore pins the overload without
 * touching the mod's class files -- and a value that is an ordinary name behaves exactly like an
 * ordinary refmap, so nothing else about the mixin changes.
 *
 * <h2>Merging an existing refmap</h2>
 * If the mod already declares a refmap, its mappings are preserved: ours are added to
 * {@code mappings} <b>and</b> to every map under {@code data}. Both are needed because
 * {@code ReferenceMapper.remapWithContext} uses {@code data.get(context)} and only falls back to
 * {@code mappings} when the active context has no entry -- adding to one alone would be silently
 * ignored whenever the other is the map in play.
 *
 * <p>Every key is added under the <b>mixin class's own internal name</b>, which is the key Mixin looks
 * up ({@code context.getClassRef()}), so an entry can only ever affect the class it was computed for.
 */
final class RefmapJson {

    private RefmapJson() {}

    /**
     * @param existing the mod's own refmap JSON, or {@code null} when it declares none
     * @param additions mixin class internal name -&gt; (raw selector string -&gt; pinned selector)
     * @return the refmap resource bytes, or {@code null} when {@code existing} could not be merged
     *         (in which case the caller must refuse rather than replace it)
     */
    static byte[] render(byte[] existing, Map<String, Map<String, String>> additions) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (existing != null) {
            Object parsed;
            try {
                parsed = Json.parse(new String(existing, StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                return null;
            }
            if (!(parsed instanceof Map<?, ?> rawMap)) {
                return null;
            }
            for (Map.Entry<?, ?> e : rawMap.entrySet()) {
                if (e.getKey() instanceof String s) {
                    root.put(s, e.getValue());
                }
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> mappings = root.get("mappings") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new LinkedHashMap<>();
        mergeInto(mappings, additions);
        root.put("mappings", mappings);

        if (root.get("data") instanceof Map<?, ?> rawData) {
            for (Object contextMap : rawData.values()) {
                if (contextMap instanceof Map<?, ?> cm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) cm;
                    mergeInto(typed, additions);
                }
            }
        }

        StringBuilder out = new StringBuilder();
        writeJson(root, out, 0);
        out.append('\n');
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void mergeInto(Map<String, Object> mappings, Map<String, Map<String, String>> additions) {
        for (Map.Entry<String, Map<String, String>> classEntry : additions.entrySet()) {
            Map<String, Object> classMappings;
            if (mappings.get(classEntry.getKey()) instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) m;
                classMappings = typed;
            } else {
                classMappings = new LinkedHashMap<>();
            }
            classMappings.putAll(classEntry.getValue());
            mappings.put(classEntry.getKey(), classMappings);
        }
    }

    /** Minimal JSON writer; the only value types a refmap contains are strings, maps and lists. */
    private static void writeJson(Object value, StringBuilder out, int indent) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            out.append(JsonEdit.quote(s));
        } else if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.append("{}");
                return;
            }
            out.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                pad(out, indent + 1);
                out.append(JsonEdit.quote(String.valueOf(e.getKey()))).append(": ");
                writeJson(e.getValue(), out, indent + 1);
                if (++i < map.size()) {
                    out.append(',');
                }
                out.append('\n');
            }
            pad(out, indent);
            out.append('}');
        } else if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.append("[]");
                return;
            }
            out.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                pad(out, indent + 1);
                writeJson(list.get(i), out, indent + 1);
                if (i + 1 < list.size()) {
                    out.append(',');
                }
                out.append('\n');
            }
            pad(out, indent);
            out.append(']');
        } else if (value instanceof Boolean || value instanceof Number) {
            out.append(value);
        } else {
            out.append(JsonEdit.quote(String.valueOf(value)));
        }
    }

    private static void pad(StringBuilder out, int indent) {
        out.append("  ".repeat(Math.max(0, indent)));
    }
}
