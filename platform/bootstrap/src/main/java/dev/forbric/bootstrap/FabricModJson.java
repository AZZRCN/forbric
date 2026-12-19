package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The subset of {@code fabric.mod.json} that the bootstrap needs in order to synthesise a
 * valid {@code META-INF/neoforge.mods.toml}.
 *
 * <p>This is <strong>not</strong> a general Fabric mod metadata model: Forbric already has
 * one ({@code dev.forbric.descriptor} in {@code forbric-neutral.jar}). It exists because the
 * reader runs in a loader that cannot see that jar. Fields that only matter for a later wave
 * (nested jars, custom values) are intentionally not modelled here.
 */
final class FabricModJson {
    private final String id;
    private final String version;
    private final String name;
    private final String description;
    private final String license;
    private final String environment;
    private final List<String> authors;
    private final List<String> mixins;
    private final String accessWidener;
    private final Map<String, String> depends;
    /**
     * The same {@code depends} entries, but keeping each entry's original list of predicates.
     *
     * <p>Fabric reads {@code depends.minecraft} as either one predicate string or a <b>list</b> of
     * alternatives (OR), and nested-jar version selection must evaluate it with exactly that
     * meaning. {@link #depends()} stays the flattened display map that the TOML renderer and the
     * runtime handle already consume.
     */
    private final Map<String, List<String>> dependsRanges;
    private final Map<String, List<String>> entrypoints;

    private FabricModJson(String id, String version, String name, String description, String license,
            String environment, List<String> authors, List<String> mixins, String accessWidener,
            Map<String, String> depends, Map<String, List<String>> dependsRanges,
            Map<String, List<String>> entrypoints) {
        this.id = id;
        this.version = version;
        this.name = name;
        this.description = description;
        this.license = license;
        this.environment = environment;
        this.authors = List.copyOf(authors);
        this.mixins = List.copyOf(mixins);
        this.accessWidener = accessWidener;
        this.depends = Map.copyOf(depends);
        this.dependsRanges = Map.copyOf(dependsRanges);
        this.entrypoints = Map.copyOf(entrypoints);
    }

    static FabricModJson parse(byte[] bytes, String sourceName) {
        var text = new String(bytes, StandardCharsets.UTF_8);
        Object root;
        try {
            root = Json.parse(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Failed to parse fabric.mod.json in " + sourceName + ": " + e.getMessage(), e);
        }
        var obj = Json.asObject(root, "fabric.mod.json root");

        var id = require(obj, "id", sourceName);
        var version = require(obj, "version", sourceName);

        var license = readLicense(obj);
        var authors = readAuthors(obj);
        var mixins = readMixins(obj, sourceName);
        var accessWidener = Json.optString(obj, "accessWidener");
        var depends = readStringMap(obj, "depends");
        var dependsRanges = readDependencyRanges(obj, "depends");
        var entrypoints = readEntrypoints(obj, sourceName);

        return new FabricModJson(
                id,
                version,
                orDefault(Json.optString(obj, "name"), id),
                orDefault(Json.optString(obj, "description"), ""),
                license,
                orDefault(Json.optString(obj, "environment"), "*"),
                authors,
                mixins,
                accessWidener,
                depends,
                dependsRanges,
                entrypoints);
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    String id() {
        return id;
    }

    String version() {
        return version;
    }

    String name() {
        return name;
    }

    String description() {
        return description;
    }

    String license() {
        return license;
    }

    String environment() {
        return environment;
    }

    List<String> authors() {
        return authors;
    }

    List<String> mixins() {
        return mixins;
    }

    String accessWidener() {
        return accessWidener;
    }

    Map<String, String> depends() {
        return depends;
    }

    /**
     * The original predicate list of every {@code depends} entry. Fabric treats a list as OR
     * alternatives; {@link #depends()} joins it only for display.
     */
    Map<String, List<String>> dependsRanges() {
        return dependsRanges;
    }

    Map<String, List<String>> entrypoints() {
        return entrypoints;
    }

    /** A stable, unique-enough Java package for the generated dispatcher class. */
    String dispatcherPackage() {
        var sb = new StringBuilder("dev.forbric.dispatch.");
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            sb.append(Character.isLetterOrDigit(c) ? Character.toLowerCase(c) : '_');
        }
        if (sb.charAt(sb.length() - 1) == '_' && sb.length() > "dev.forbric.dispatch.".length() + 1) {
            // keep as-is; javac/ASM do not care and it keeps the mapping trivially reversible
        }
        return sb.toString();
    }

    String dispatcherClassName() {
        return "ForbricDispatcher";
    }

    String dispatcherInternalName() {
        return dispatcherPackage().replace('.', '/') + "/" + dispatcherClassName();
    }

    private static String require(Map<String, Object> obj, String key, String sourceName) {
        var value = Json.optString(obj, key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "fabric.mod.json in " + sourceName + " is missing required field '" + key + "'");
        }
        return value;
    }

    private static String orDefault(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static String readLicense(Map<String, Object> obj) {
        var value = obj.get("license");
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof String s) {
            return s;
        }
        return null;
    }

    private static List<String> readAuthors(Map<String, Object> obj) {
        var result = new ArrayList<String>();
        var value = obj.get("authors");
        if (!(value instanceof List<?> list)) {
            return result;
        }
        for (var element : list) {
            if (element instanceof String s) {
                result.add(s);
            } else if (element instanceof Map<?, ?> map && map.get("name") instanceof String s) {
                result.add(s);
            }
        }
        return result;
    }

    /**
     * {@code "mixins"} in fabric.mod.json is either a list of config-file names, or a list of
     * objects carrying {@code config} plus an {@code environment}. Both shapes appear in the
     * wild, so both are accepted.
     */
    private static List<String> readMixins(Map<String, Object> obj, String sourceName) {
        var result = new ArrayList<String>();
        var value = obj.get("mixins");
        if (value == null) {
            return result;
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("fabric.mod.json in " + sourceName + ": 'mixins' must be an array");
        }
        for (var element : list) {
            if (element instanceof String s) {
                result.add(s);
            } else if (element instanceof Map<?, ?> map) {
                var config = map.get("config");
                if (config instanceof String s) {
                    result.add(s);
                } else {
                    throw new IllegalArgumentException(
                            "fabric.mod.json in " + sourceName + ": a 'mixins' entry is missing 'config'");
                }
            } else {
                throw new IllegalArgumentException(
                        "fabric.mod.json in " + sourceName + ": unsupported 'mixins' entry of type " + Json.typeName(element));
            }
        }
        return result;
    }

    private static Map<String, String> readStringMap(Map<String, Object> obj, String key) {
        var result = new LinkedHashMap<String, String>();
        var value = obj.get(key);
        if (value == null) {
            return result;
        }
        var map = Json.asObject(value, "'" + key + "'");
        map.forEach((k, v) -> {
            if (v instanceof String s) {
                result.put(k, s);
            } else if (v instanceof List<?> list) {
                // Fabric allows a list of ranges for a dependency; join for logging purposes.
                result.put(k, list.toString());
            } else {
                result.put(k, String.valueOf(v));
            }
        });
        return result;
    }

    /**
     * Parses the same {@code depends} object a second time, preserving list semantics: a string is
     * one predicate, an array is a list of OR alternatives. Non-string elements are recorded as
     * their JSON text so a caller that evaluates them can refuse loudly instead of guessing.
     */
    private static Map<String, List<String>> readDependencyRanges(Map<String, Object> obj, String key) {
        var result = new LinkedHashMap<String, List<String>>();
        var value = obj.get(key);
        if (value == null) {
            return result;
        }
        var map = Json.asObject(value, "'" + key + "'");
        map.forEach((k, v) -> {
            var predicates = new ArrayList<String>();
            if (v instanceof String s) {
                predicates.add(s);
            } else if (v instanceof List<?> list) {
                for (Object element : list) {
                    predicates.add(element instanceof String s ? s : String.valueOf(element));
                }
            } else {
                predicates.add(String.valueOf(v));
            }
            result.put(k, predicates);
        });
        return result;
    }

    private static Map<String, List<String>> readEntrypoints(Map<String, Object> obj, String sourceName) {
        var result = new LinkedHashMap<String, List<String>>();
        var value = obj.get("entrypoints");
        if (value == null) {
            return result;
        }
        var map = Json.asObject(value, "'entrypoints'");
        map.forEach((kind, v) -> {
            if (!(v instanceof List<?> list)) {
                throw new IllegalArgumentException(
                        "fabric.mod.json in " + sourceName + ": entrypoints." + kind + " must be an array");
            }
            var classes = new ArrayList<String>();
            for (var element : list) {
                if (element instanceof String s) {
                    classes.add(s);
                } else if (element instanceof Map<?, ?> em && em.get("value") instanceof String s) {
                    classes.add(s);
                } else {
                    classes.add("<" + Json.typeName(element) + ">");
                }
            }
            result.put(kind, classes);
        });
        return result;
    }
}
