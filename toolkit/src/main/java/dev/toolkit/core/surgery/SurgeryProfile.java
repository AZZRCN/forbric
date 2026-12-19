package dev.toolkit.core.surgery;

import dev.toolkit.core.item.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The versioned surgery profile: {@code <gameDir>/toolkit/surgery.json}.
 *
 * <p>The file is deliberately small, flat and hand-editable. It is a local file,
 * not save data: it is never written into a world and deleting it is always
 * safe. The <b>hard caps</b> are enforced here and again in the transform layer:
 * at most {@link #MAX_ENTRIES} rows and at most {@link #MAX_ACTIVE} active
 * patches. A profile over either cap is refused <b>whole</b> and patches
 * nothing, so a runaway file cannot half-apply.
 *
 * <p>Reading never throws for an expected user mistake: it returns the parsed
 * profile plus {@link SurgeryProblem}s with named refusal codes. Only an
 * unexpected I/O error becomes {@link SurgeryRefusal#PROFILE_READ}.
 */
public final class SurgeryProfile {

    public static final int VERSION = 1;
    /** Hard cap on rows in the file (enabled, disabled and skip rows all count). */
    public static final int MAX_ENTRIES = 32;
    /** Hard cap on active patches actually applied by the processor. */
    public static final int MAX_ACTIVE = 16;

    private final List<SurgeryEntry> entries;

    private SurgeryProfile(List<SurgeryEntry> entries) {
        this.entries = entries;
    }

    /** The result of reading a file: the profile, every named problem, and whether all was refused. */
    public record Loaded(SurgeryProfile profile, List<SurgeryProblem> problems,
            boolean wholeRefused) {

        public Loaded {
            problems = List.copyOf(problems);
        }

        public boolean ok() {
            return !this.wholeRefused && this.problems.isEmpty();
        }
    }

    public static SurgeryProfile empty() {
        return new SurgeryProfile(new ArrayList<>());
    }

    public List<SurgeryEntry> entries() {
        return List.copyOf(this.entries);
    }

    public int size() {
        return this.entries.size();
    }

    public int activeCount() {
        int active = 0;
        for (SurgeryEntry entry : this.entries) {
            if (entry.effectiveMode().active()) {
                active++;
            }
        }
        return active;
    }

    public boolean hasActive(String key) {
        for (SurgeryEntry entry : this.entries) {
            if (entry.effectiveMode().active() && entry.key().equals(key)) {
                return true;
            }
        }
        return false;
    }

    public SurgeryEntry find(String key) {
        for (SurgeryEntry entry : this.entries) {
            if (entry.key().equals(key)) {
                return entry;
            }
        }
        return null;
    }

    /** Adds an entry, returning {@code null} or the named refusal. No partial add. */
    public SurgeryProblem add(SurgeryEntry entry) {
        SurgeryRefusal refusal = entry.check();
        if (refusal != null) {
            return new SurgeryProblem(refusal, entry.key());
        }
        if (find(entry.key()) != null) {
            return new SurgeryProblem(SurgeryRefusal.DUPLICATE, entry.key());
        }
        if (this.entries.size() >= MAX_ENTRIES) {
            return new SurgeryProblem(SurgeryRefusal.OVER_CAP,
                    "entries=" + this.entries.size() + " cap=" + MAX_ENTRIES);
        }
        if (entry.effectiveMode().active() && activeCount() >= MAX_ACTIVE) {
            return new SurgeryProblem(SurgeryRefusal.OVER_CAP,
                    "active=" + activeCount() + " cap=" + MAX_ACTIVE);
        }
        this.entries.add(entry);
        return null;
    }

    /** Removes by exact key. Returns whether a row was removed. */
    public boolean remove(String key) {
        return this.entries.removeIf(entry -> entry.key().equals(key));
    }

    public boolean replace(SurgeryEntry entry) {
        for (int i = 0; i < this.entries.size(); i++) {
            if (this.entries.get(i).key().equals(entry.key())) {
                this.entries.set(i, entry);
                return true;
            }
        }
        return false;
    }

    // ----------------------------------------------------------------- reading

    /** Reads {@code path}; a missing file is an empty profile, not an error. */
    public static Loaded read(Path path) {
        if (path == null || !Files.exists(path)) {
            return new Loaded(empty(), List.of(), false);
        }
        try {
            return parse(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException failure) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_READ, path + ": " + failure)), true);
        }
    }

    public static Loaded parse(String text) {
        Json.Value root;
        try {
            root = Json.parse(text);
        } catch (RuntimeException bad) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_MALFORMED, "json: " + bad.getMessage())), true);
        }
        if (!(root instanceof Json.ObjectValue object)) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_MALFORMED, "root is not an object")), true);
        }
        Json.Value versionValue = object.get("version");
        if (!(versionValue instanceof Json.NumberValue version)) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_VERSION, "missing version")), true);
        }
        if (version.asInt() != VERSION) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_VERSION,
                    "version=" + version.literal() + " supported=" + VERSION)), true);
        }
        Json.Value entriesValue = object.get("entries");
        if (entriesValue != null && !(entriesValue instanceof Json.ArrayValue)) {
            return new Loaded(empty(), List.of(new SurgeryProblem(
                    SurgeryRefusal.PROFILE_MALFORMED, "entries is not an array")), true);
        }
        List<SurgeryEntry> parsed = new ArrayList<>();
        List<SurgeryProblem> problems = new ArrayList<>();
        if (entriesValue instanceof Json.ArrayValue array) {
            for (int i = 0; i < array.values().size(); i++) {
                parseEntry(array.values().get(i), i, parsed, problems);
            }
        }
        SurgeryProfile profile = new SurgeryProfile(parsed);
        if (parsed.size() > MAX_ENTRIES) {
            problems.add(new SurgeryProblem(SurgeryRefusal.OVER_CAP,
                    "entries=" + parsed.size() + " cap=" + MAX_ENTRIES));
        }
        if (profile.activeCount() > MAX_ACTIVE) {
            problems.add(new SurgeryProblem(SurgeryRefusal.OVER_CAP,
                    "active=" + profile.activeCount() + " cap=" + MAX_ACTIVE));
        }
        boolean wholeRefused = parsed.size() > MAX_ENTRIES
                || profile.activeCount() > MAX_ACTIVE;
        if (wholeRefused) {
            // Nothing from an over-cap file is eligible: the processor sees an
            // empty profile, not the first N rows.
            profile = empty();
        }
        return new Loaded(profile, problems, wholeRefused);
    }

    private static void parseEntry(Json.Value value, int index, List<SurgeryEntry> out,
            List<SurgeryProblem> problems) {
        if (!(value instanceof Json.ObjectValue object)) {
            problems.add(new SurgeryProblem(SurgeryRefusal.PROFILE_MALFORMED,
                    "entry " + index + " is not an object"));
            return;
        }
        String owner = string(object.get("owner"));
        String name = string(object.get("name"));
        String descriptor = string(object.get("descriptor"));
        String modeText = string(object.get("mode"));
        if (owner == null || name == null || descriptor == null || modeText == null) {
            problems.add(new SurgeryProblem(SurgeryRefusal.PROFILE_MALFORMED,
                    "entry " + index + " needs owner/name/descriptor/mode"));
            return;
        }
        SurgeryMode mode = SurgeryMode.fromId(modeText);
        if (mode == null) {
            problems.add(new SurgeryProblem(SurgeryRefusal.PROFILE_MALFORMED,
                    "entry " + index + " has unknown mode '" + modeText + "'"));
            return;
        }
        String constant = stringOrDefault(object.get("constant"), "");
        String exception = stringOrDefault(object.get("exception"), SurgeryEntry.DEFAULT_EXCEPTION);
        String message = stringOrDefault(object.get("message"), "");
        boolean enabled = booleanOrDefault(object.get("enabled"), true);
        SurgeryEntry entry = new SurgeryEntry(new SurgeryTarget(owner, name, descriptor),
                mode, constant, exception, message, enabled);
        SurgeryRefusal refusal = entry.check();
        if (refusal != null) {
            problems.add(new SurgeryProblem(refusal, "entry " + index + " " + entry.key()));
            return;
        }
        for (SurgeryEntry existing : out) {
            if (existing.key().equals(entry.key())) {
                problems.add(new SurgeryProblem(SurgeryRefusal.DUPLICATE,
                        "entry " + index + " " + entry.key()));
                return;
            }
        }
        out.add(entry);
    }

    private static String string(Json.Value value) {
        return value instanceof Json.StringValue string ? string.value() : null;
    }

    private static String stringOrDefault(Json.Value value, String fallback) {
        String text = string(value);
        return text == null ? fallback : text;
    }

    private static boolean booleanOrDefault(Json.Value value, boolean fallback) {
        return value instanceof Json.BooleanValue bool ? bool.value() : fallback;
    }

    // ----------------------------------------------------------------- writing

    public String toJson() {
        Map<String, Json.Value> root = new LinkedHashMap<>();
        root.put("version", new Json.NumberValue(Integer.toString(VERSION)));
        List<Json.Value> rows = new ArrayList<>();
        for (SurgeryEntry entry : this.entries) {
            Map<String, Json.Value> row = new LinkedHashMap<>();
            row.put("owner", new Json.StringValue(entry.target().owner()));
            row.put("name", new Json.StringValue(entry.target().name()));
            row.put("descriptor", new Json.StringValue(entry.target().descriptor()));
            row.put("mode", new Json.StringValue(entry.mode().id()));
            row.put("constant", new Json.StringValue(entry.constant()));
            row.put("exception", new Json.StringValue(entry.exceptionType()));
            row.put("message", new Json.StringValue(entry.message()));
            row.put("enabled", new Json.BooleanValue(entry.enabled()));
            rows.add(new Json.ObjectValue(row));
        }
        root.put("entries", new Json.ArrayValue(rows));
        return Json.writePretty(new Json.ObjectValue(root));
    }

    /** Writes the profile through a temporary file, then moves it into place. */
    public void write(Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temp, toJson(), StandardCharsets.UTF_8);
        try {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
