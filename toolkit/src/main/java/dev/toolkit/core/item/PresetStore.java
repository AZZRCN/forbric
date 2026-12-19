package dev.toolkit.core.item;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Named item presets on disk, one JSON file per preset, with a format version.
 *
 * <p>Rails, all exercised by {@code itemWorkshopSelfTest}:
 *
 * <ul>
 *   <li>a file whose {@code version} is not {@link #VERSION} is refused with a
 *       named reason; it is never applied partially;</li>
 *   <li>malformed JSON, a wrong {@code kind}, or a field of the wrong type is
 *       reported as a problem and the previous live stack is untouched (the
 *       caller only applies a {@link Loaded} with an empty problem list);</li>
 *   <li>a name is sanitised to a safe file name and a blank name is refused;</li>
 *   <li>writes go to a temporary file and are then moved into place, so an
 *       interrupted save cannot leave a half-written preset that a later load
 *       would have to guess about.</li>
 * </ul>
 *
 * <p>Nothing here throws for file contents: {@code list}, {@code load} and
 * {@code save} return problems. The client shows them; it never crashes on a
 * preset someone edited by hand.
 */
public final class PresetStore {

    public static final int VERSION = 1;
    public static final String KIND = "toolkit:item";
    public static final int MAX_NAME = 48;
    public static final int MAX_FILES = 512;
    /** A preset is a small JSON object; a larger file is refused, not read. */
    public static final long MAX_BYTES = 1L << 20;

    /** One directory entry; {@code valid=false} still lists the file so it can be deleted. */
    public record Listing(String file, String name, int version, boolean valid, String detail) {}

    /** A load result. {@code edit} is non-null only when {@code problems} is empty. */
    public record Loaded(ItemEdit edit, List<ItemEdit.Problem> problems) {
        public boolean ok() {
            return this.edit != null && this.problems.isEmpty();
        }
    }

    private final Path directory;

    public PresetStore(Path directory) {
        this.directory = directory;
    }

    public Path directory() {
        return this.directory;
    }

    public List<Listing> list() {
        List<Listing> out = new ArrayList<>();
        if (!Files.isDirectory(this.directory)) {
            return out;
        }
        try (Stream<Path> files = Files.list(this.directory)) {
            List<Path> ordered = files
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .limit(MAX_FILES)
                    .toList();
            for (Path file : ordered) {
                out.add(inspect(file));
            }
        } catch (IOException failure) {
            out.add(new Listing("", "", 0, false, "list failed: " + failure.getMessage()));
        }
        return out;
    }

    private Listing inspect(Path file) {
        String fileName = file.getFileName().toString();
        try {
            if (Files.size(file) > MAX_BYTES) {
                return new Listing(fileName, fileName, 0, false, "file is larger than " + MAX_BYTES);
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Json.Value root = Json.parse(text);
            if (!(root instanceof Json.ObjectValue object)) {
                return new Listing(fileName, fileName, 0, false, "root is not an object");
            }
            String kind = object.get("kind") instanceof Json.StringValue value
                    ? value.value() : "";
            String name = object.get("name") instanceof Json.StringValue value
                    ? value.value() : fileName;
            int version = object.get("version") instanceof Json.NumberValue number
                    ? number.asInt() : 0;
            ItemEdit edit = ItemEdit.fromJson(object);
            boolean valid = KIND.equals(kind) && version == VERSION
                    && edit.validate().isEmpty();
            String detail = !KIND.equals(kind) ? "kind " + kind + ", expected " + KIND
                    : version != VERSION
                            ? "version " + version + ", expected " + VERSION
                            : (edit.validate().isEmpty() ? "ok"
                                    : "invalid fields: " + edit.validate());
            return new Listing(fileName, name, version, valid, detail);
        } catch (Throwable failure) {
            return new Listing(fileName, fileName, 0, false, String.valueOf(failure.getMessage()));
        }
    }

    /** Loads one file. Never throws for a malformed or version-mismatched file. */
    public Loaded load(String file) {
        List<ItemEdit.Problem> problems = new ArrayList<>();
        String safe = safeFileName(file);
        if (safe == null) {
            problems.add(new ItemEdit.Problem("preset.name", String.valueOf(file)));
            return new Loaded(null, problems);
        }
        Path path = this.directory.resolve(safe);
        if (!Files.isRegularFile(path)) {
            problems.add(new ItemEdit.Problem("preset.missing", safe));
            return new Loaded(null, problems);
        }
        try {
            if (Files.size(path) > MAX_BYTES) {
                problems.add(new ItemEdit.Problem("preset.malformed",
                        "file is larger than " + MAX_BYTES + " bytes"));
                return new Loaded(null, problems);
            }
            Json.Value root = Json.parse(Files.readString(path, StandardCharsets.UTF_8));
            if (!(root instanceof Json.ObjectValue object)) {
                problems.add(new ItemEdit.Problem("preset.malformed", "root is not an object"));
                return new Loaded(null, problems);
            }
            String kind = object.get("kind") instanceof Json.StringValue value
                    ? value.value() : "";
            if (!KIND.equals(kind)) {
                problems.add(new ItemEdit.Problem("preset.kind", kind));
                return new Loaded(null, problems);
            }
            int version = object.get("version") instanceof Json.NumberValue number
                    ? number.asInt() : 0;
            if (version != VERSION) {
                problems.add(new ItemEdit.Problem("preset.version",
                        "found " + version + ", this toolkit reads " + VERSION));
                return new Loaded(null, problems);
            }
            ItemEdit edit = ItemEdit.fromJson(object);
            List<ItemEdit.Problem> invalid = edit.validate();
            if (!invalid.isEmpty()) {
                return new Loaded(null, invalid);
            }
            return new Loaded(edit, List.of());
        } catch (Json.FormatException bad) {
            problems.add(new ItemEdit.Problem("preset.malformed", bad.getMessage()));
            return new Loaded(null, problems);
        } catch (IOException bad) {
            problems.add(new ItemEdit.Problem("preset.read", bad.getMessage()));
            return new Loaded(null, problems);
        } catch (RuntimeException bad) {
            problems.add(new ItemEdit.Problem("preset.malformed", String.valueOf(bad.getMessage())));
            return new Loaded(null, problems);
        }
    }

    /** Saves an edit under a display name. Returns problems; an empty list means written. */
    public List<ItemEdit.Problem> save(String name, ItemEdit edit) {
        List<ItemEdit.Problem> problems = new ArrayList<>(edit.validate());
        if (problems.isEmpty() && (name == null || name.isBlank())) {
            problems.add(new ItemEdit.Problem("preset.name", "blank"));
        }
        if (!problems.isEmpty()) {
            return problems;
        }
        String file = sanitize(name);
        Path target = this.directory.resolve(file + ".json");
        Json.ObjectValue root = edit.toJson();
        java.util.Map<String, Json.Value> entries = new java.util.LinkedHashMap<>(root.entries());
        entries.put("name", new Json.StringValue(name.trim()));
        entries.put("savedAt", new Json.StringValue(Instant.now().toString()));
        try {
            Files.createDirectories(this.directory);
            Path temporary = Files.createTempFile(this.directory, "preset-", ".tmp");
            Files.writeString(temporary, Json.writePretty(new Json.ObjectValue(entries)),
                    StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return List.of();
        } catch (IOException failure) {
            problems.add(new ItemEdit.Problem("preset.write", failure.getMessage()));
            return problems;
        }
    }

    public List<ItemEdit.Problem> delete(String file) {
        String safe = safeFileName(file);
        if (safe == null) {
            return List.of(new ItemEdit.Problem("preset.name", String.valueOf(file)));
        }
        Path path = this.directory.resolve(safe);
        try {
            Files.deleteIfExists(path);
            return List.of();
        } catch (IOException failure) {
            return List.of(new ItemEdit.Problem("preset.delete", failure.getMessage()));
        }
    }

    /**
     * The preset's file name. Unicode letters are kept (a Chinese preset name is
     * a name, not a hazard); separators, control characters and leading dots are
     * replaced so the result stays inside the preset directory.
     */
    public static String sanitize(String name) {
        String trimmed = name == null ? "" : name.trim();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length() && out.length() < MAX_NAME; i++) {
            char c = trimmed.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_'
                    || c == ' ') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        String safe = out.toString().trim();
        while (safe.startsWith(".")) {
            safe = safe.substring(1);
        }
        return safe;
    }

    private static String safeFileName(String file) {
        if (file == null || file.isBlank()) {
            return null;
        }
        if (file.contains("/") || file.contains("\\") || file.contains("..")
                || file.startsWith(".")) {
            return null;
        }
        String name = file.endsWith(".json") ? file : file + ".json";
        return name;
    }
}
