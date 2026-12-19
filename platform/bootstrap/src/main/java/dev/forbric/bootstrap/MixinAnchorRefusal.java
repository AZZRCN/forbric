package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.neoforged.fml.jarcontents.JarContents;

/**
 * Named refusal of individual mixin classes from a Fabric mod's own mixin configs.
 *
 * <h2>Why this exists, and what it is not</h2>
 * A real Fabric mod can contain a mixin whose anchor no longer exists on the host. The measurement that
 * started this (2026-10-24, {@code D1-LITHIUM-BASELINE-2026-10-24.md}) is lithium's
 * {@code block.hopper.LevelMixin}: it injects at
 * {@code INVOKE Level.updatePOIOnBlockStateChange} <b>inside</b> {@code Level.setBlock(BlockPos,BlockState,int,int)},
 * and on 26.2 that call moved into {@code Level.markAndNotifyBlock}. Both members still exist; the
 * <b>call edge</b> is gone. Mixin then reports {@code Scanned 0 target(s)}, and because the mod sets
 * {@code defaultRequire = 1}, one dead anchor aborts the whole launch with an {@code InjectionError}.
 *
 * <p>There are three honest responses to an anchor like that:
 * <ol>
 *   <li><b>repair it</b> - retarget the injection at the new call site. That needs the callback's
 *       {@code @Local} captures remapped as well (lithium's callback captures {@code setBlock}'s locals),
 *       so it is per-anchor work, not a string swap. {@link MixinSelectorRepair} already does the
 *       simpler half of this (dead overload picks) and stays the mechanism for those;</li>
 *   <li><b>refuse it by name, loudly</b> - drop that one mixin class from the config so the rest of the
 *       mod runs, and say exactly which optimisation is now absent and why. This class;</li>
 *   <li>let the launch die. That is the current behaviour, and it means the user gets none of the mod.</li>
 * </ol>
 *
 * <p>This class implements (2) and nothing else. It is <b>not</b> a general blacklist, and it does not
 * guess: every row in the table must name the mod, the config, the mixin class and a reason, and a row
 * that matches nothing is reported as inert rather than silently ignored.
 *
 * <h2>How the refusal reaches Mixin</h2>
 * The mod's mixin configs are read from the mod file's contents, and the mod file's contents are a
 * {@code CompositeJarContents} whose <b>later</b> delegate wins ({@code CompositeJarContents}: "The
 * delegation is last to first, which means the content in later delegates takes priority").
 * {@link FabricModFileReader} passes {@code List.of(jar, overlay)}, so a config written into the overlay
 * is the one {@code MixinFacade.addMixins} and Mixin's config reader see. This class therefore produces a
 * rewritten copy of the config with the refused class names removed, and nothing else in the file changes.
 *
 * <h2>Table format</h2>
 * One row per line, tab-separated, {@code #} starts a comment:
 * <pre>
 *   modId&#9;configName&#9;mixinClass&#9;reason
 *   lithium&#9;lithium-fabric.mixins.json&#9;block.hopper.LevelMixin&#9;anchor moved: ...
 * </pre>
 * {@code configName} may be {@code *} (every config of that mod). {@code mixinClass} is the name
 * <b>as written in the config</b> (relative to its {@code package}), which is what Mixin resolves.
 *
 * <h2>Default</h2>
 * Off. {@code -Dforbric.bootstrap.mixinRefusal=<path to the table>} enables it. With it unset or blank,
 * no byte of this class executes and the launch is byte-for-byte what it was before.
 */
final class MixinAnchorRefusal {

    static final String PROP = "forbric.bootstrap.mixinRefusal";
    /** The table that ships inside the loader. */
    private static final String BUNDLED = "/forbric/mixin-refusals.tsv";
    /** Value of the property that turns the whole mechanism off. */
    private static final String OFF = "off";

    /** One config that must be shadowed, with the classes removed from it. */
    record Entry(String configName, byte[] configBytes, List<String> removed) {}

    /** A row of the table. */
    private record Row(String modId, String config, String mixinClass, String reason) {}

    private static List<Row> table;
    private static String tablePath;

    /** Rows whose modId is "*" that matched at least once in this process. */
    private static final java.util.Set<Row> WILDCARD_MATCHED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile boolean shutdownHookInstalled;

    private MixinAnchorRefusal() {}

    private static boolean enabled() {
        String value = System.getProperty(PROP);
        // Default ON (2026-10-24): a user who drops lithium or c2me into mods/ should get a launch and a
        // named list of what is disabled, not an InjectionError nobody can act on. "off" or "false"
        // turns both the reading and the rewriting off completely.
        return value == null || !(OFF.equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    /**
     * Reads the table named by the property, once per process.
     *
     * <p>Every malformed row is an error rather than a skip: a refusal table that silently drops rows is
     * indistinguishable from a table that refuses nothing, and the user would be told a mod was degraded
     * when it was not (or the reverse).
     */
    private static List<Row> table() {
        String configured = System.getProperty(PROP);
        if (configured == null) {
            configured = "";
        }
        if (table != null && configured.equals(tablePath)) {
            return table;
        }
        List<String> lines;
        String origin;
        try {
            if (configured.isBlank()) {
                // The table that ships with the loader. Refusals are a product behaviour, not an
                // experiment: a user who drops lithium or c2me into mods/ must not have to know a
                // -D flag exists in order to get a launch instead of an InjectionError.
                try (var in = MixinAnchorRefusal.class.getResourceAsStream(BUNDLED)) {
                    if (in == null) {
                        Trace.warn("mixin-refusal: no bundled table at " + BUNDLED + "; nothing is refused");
                        table = List.of();
                        tablePath = configured;
                        return table;
                    }
                    lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
                }
                origin = "bundled " + BUNDLED;
            } else {
                Path path = Paths.get(configured);
                lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                origin = path.toString();
            }
        } catch (IOException e) {
            throw new IllegalStateException("mixin-refusal: cannot read the table (" + configured + ")", e);
        }

        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.trim().startsWith("#")) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length < 4) {
                throw new IllegalStateException("mixin-refusal: " + origin + ":" + (i + 1)
                        + " has " + parts.length + " tab-separated field(s), expected 4"
                        + " (modId, config, mixinClass, reason)");
            }
            rows.add(new Row(parts[0].trim(), parts[1].trim(), parts[2].trim(), parts[3].trim()));
        }
        table = List.copyOf(rows);
        tablePath = configured;
        Trace.info("mixin-refusal: table " + origin + " has " + table.size() + " row(s)");
        return table;
    }

    /**
     * Builds the shadowing configs for one mod jar. Never throws: a refusal that cannot be built must
     * leave the mod exactly as it is, because a broken config would turn "one optimisation is off" into
     * "the mod does not load at all".
     */
    static List<Entry> build(JarContents jar, String modId, List<String> configNames) {
        List<Entry> out = new ArrayList<>();
        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return out;
        }

        List<Row> rows;
        try {
            rows = table();
        } catch (Throwable t) {
            Trace.error("mixin-refusal: " + t.getMessage() + "; no mixin is refused");
            return out;
        }

        List<Row> mine = new ArrayList<>();
        for (Row row : rows) {
            if (row.modId().equals(modId) || row.modId().equals("*")) {
                mine.add(row);
            }
        }
        if (mine.isEmpty()) {
            return out;
        }

        List<Row> matched = new ArrayList<>();
        for (String configName : configNames) {
            try {
                Entry entry = buildOne(jar, modId, configName, mine, matched);
                if (entry != null) {
                    out.add(entry);
                }
            } catch (Throwable t) {
                Trace.error("mixin-refusal: " + configName + " of " + modId + " could not be rewritten ("
                        + t + "); it is served unchanged");
            }
        }

        // A row that matched nothing is reported. Otherwise a typo in the table would look exactly like
        // a successful refusal, and the next launch would crash with the anchor the row was meant to
        // remove while the log claimed the mixin had been refused.
        for (Row row : mine) {
            if (matched.contains(row)) {
                if (row.modId().equals("*")) {
                    WILDCARD_MATCHED.add(row);
                }
                continue;
            }

            // A "*" row is expected to miss on most mods: it names a config only one mod has. Reporting
            // that per mod would bury the signal (43 modules x N rows of "this mod does not have c2me
            // configs"). Those rows are checked once, at shutdown, by the hook below. An explicit modId
            // row that misses IS news, because it was written for this mod.
            if (!row.modId().equals("*")) {
                Trace.warn("mixin-refusal: INERT row - " + row.config() + " / " + row.mixinClass()
                        + " of " + row.modId() + " matched nothing (the class is not listed in that config,"
                        + " or the config is not one of " + configNames + ")");
            }
        }

        installShutdownCheck(rows);
        return out;
    }

    private static Entry buildOne(JarContents jar, String modId, String configName, List<Row> rows,
            List<Row> matched) throws IOException {
        byte[] raw = jar.readFile(configName);
        if (raw == null) {
            return null;
        }

        Object parsed = Json.parse(new String(raw, StandardCharsets.UTF_8));
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            Trace.warn("mixin-refusal: " + configName + " is not a JSON object; served unchanged");
            return null;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) rawMap;

        List<String> removed = new ArrayList<>();
        for (Row row : rows) {
            if (!row.config().equals(configName) && !row.config().equals("*")) {
                continue;
            }
            boolean hit = remove(config, "mixins", row.mixinClass())
                    | remove(config, "server", row.mixinClass())
                    | remove(config, "client", row.mixinClass());
            if (hit) {
                matched.add(row);
                removed.add(row.mixinClass() + " (" + row.reason() + ")");
                Trace.info("mixin-refusal: " + modId + " / " + configName + " no longer loads "
                        + row.mixinClass() + " - " + row.reason());
            }
        }

        if (removed.isEmpty()) {
            return null;
        }

        // If every list is now empty the config would have nothing to do; Mixin treats a config with no
        // mixins as an error when `required` is true, so the flag is lowered with the removal.
        if (empty(config.get("mixins")) && empty(config.get("server")) && empty(config.get("client"))) {
            config.put("required", Boolean.FALSE);
            removed.add("the config now lists no mixin, so its \"required\" flag was lowered to false");
            Trace.info("mixin-refusal: " + configName + " now lists no mixin; required=false");
        }

        byte[] bytes = write(config).getBytes(StandardCharsets.UTF_8);
        Trace.info("mixin-refusal: rewrote " + configName + " for the overlay (" + raw.length + " -> "
                + bytes.length + " bytes)");
        return new Entry(configName, bytes, List.copyOf(removed));
    }

    /**
     * Warns once, at shutdown, about a {@code *} row that never matched anything.
     *
     * <p>Without this, a typo in a wildcard row is exactly as invisible as a successful refusal: the row is
     * simply never applied, every mod looks fine, and the next launch dies on the anchor the row was meant
     * to remove.
     */
    private static void installShutdownCheck(List<Row> rows) {
        if (shutdownHookInstalled) {
            return;
        }

        shutdownHookInstalled = true;

        List<Row> wildcard = new ArrayList<>();
        for (Row row : rows) {
            if (row.modId().equals("*")) {
                wildcard.add(row);
            }
        }

        if (wildcard.isEmpty()) {
            return;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Row row : wildcard) {
                if (!WILDCARD_MATCHED.contains(row)) {
                    Trace.warn("mixin-refusal: INERT row - " + row.config() + " / " + row.mixinClass()
                            + " of * matched nothing during this launch (wrong config name, wrong class"
                            + " name, or the mod that owns it was not loaded)");
                }
            }
        }, "forbric-mixin-refusal-check"));
    }

    private static boolean empty(Object value) {
        return !(value instanceof List<?> list) || list.isEmpty();
    }

    /** Removes {@code name} from the named string array; returns whether anything was removed. */
    private static boolean remove(Map<String, Object> config, String key, String name) {
        if (!(config.get(key) instanceof List<?> list)) {
            return false;
        }

        @SuppressWarnings("unchecked")
        List<Object> mutable = (List<Object>) list;
        boolean removed = false;
        for (int i = mutable.size() - 1; i >= 0; i--) {
            Object element = mutable.get(i);
            if (element instanceof String text && text.trim().equals(name)) {
                mutable.remove(i);
                removed = true;
            }
        }
        return removed;
    }

    /**
     * A minimal JSON writer for the structures {@link Json#parse} produces: objects as
     * {@code LinkedHashMap}, arrays as {@code List}, plus strings, booleans and numbers.
     *
     * <p>It exists because the bootstrap has a JSON reader and no writer, and text surgery on an array
     * (finding the element, its comma, its nesting) is the kind of code that silently corrupts a config
     * on the one input nobody tried. Round-tripping through the parser is boring and correct.
     */
    private static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value, 0);
        return sb.toString();
    }

    private static void writeValue(StringBuilder sb, Object value, int depth) {
        if (value == null) {
            sb.append("null");
            return;
        }
        if (value instanceof String text) {
            writeString(sb, text);
            return;
        }
        if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                indent(sb, depth + 1);
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(": ");
                writeValue(sb, e.getValue(), depth + 1);
                if (++i < map.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, depth);
            sb.append('}');
            return;
        }
        if (value instanceof List<?> list) {
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                indent(sb, depth + 1);
                writeValue(sb, list.get(i), depth + 1);
                if (i + 1 < list.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, depth);
            sb.append(']');
            return;
        }
        throw new IllegalStateException("mixin-refusal: cannot serialise a " + Json.typeName(value));
    }

    private static void indent(StringBuilder sb, int depth) {
        sb.append("  ".repeat(Math.max(0, depth)));
    }

    private static void writeString(StringBuilder sb, String text) {
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
