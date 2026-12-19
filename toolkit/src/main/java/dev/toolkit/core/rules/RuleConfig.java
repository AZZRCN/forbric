package dev.toolkit.core.rules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The persisted toggle state: one boolean per rule id plus the global kill
 * switch. JSON, written atomically, tolerant of a missing or partial file (a
 * rule that is not in the file starts disabled).
 */
public final class RuleConfig {

    public int version = 1;
    /**
     * Global kill switch. When true the engine clears every rule's effects but
     * keeps the individual toggles, so turning it back off restores the set the
     * player had. Persisted, so a forgotten cheat cannot come back on restart.
     */
    public boolean killSwitch = false;
    public Map<String, Boolean> enabled = new LinkedHashMap<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static RuleConfig read(Path path) {
        RuleConfig config = new RuleConfig();
        if (path == null || !Files.exists(path)) {
            return config;
        }
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return config;
            }
            RuleConfig loaded = GSON.fromJson(text, RuleConfig.class);
            if (loaded == null) {
                return config;
            }
            config.version = loaded.version;
            config.killSwitch = loaded.killSwitch;
            if (loaded.enabled != null) {
                // Copy through a fresh map so a JSON null value cannot poison the engine.
                for (Map.Entry<String, Boolean> entry : loaded.enabled.entrySet()) {
                    if (entry.getKey() != null) {
                        config.enabled.put(entry.getKey(), Boolean.TRUE.equals(entry.getValue()));
                    }
                }
            }
            return config;
        } catch (Exception malformed) {
            // A corrupt file must not stop the client from starting; the rules
            // default to off and the caller logs the reason.
            System.out.println("[ToolkitRules] config unreadable at " + path + ": " + malformed);
            return new RuleConfig();
        }
    }

    public void write(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temp, GSON.toJson(this), StandardCharsets.UTF_8);
        try {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException noAtomicMove) {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
