package dev.forbric.platform.neoforge.fabric;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Last-known-stage marker shared with the fatal-startup recorder (the java agent attached to every
 * Forbric launch).
 *
 * <p>The bootstrap writes the discovery/conversion stages in its own class loader; this class
 * writes the gameplay-side stages that the bootstrap cannot see (entrypoint driving). The agent
 * reads {@code <gameDir>/.forbric/startup-stage.json} when FML reports a fatal startup, and puts
 * the marker in the record together with the throwable's own stack-based classification. The
 * format is deliberately the same file, so there is exactly one mechanism rather than two
 * parallel ones.
 *
 * <p>Best-effort by construction: a failure to write the marker must never take the game down.
 */
public final class StartupStageMarker {
    private static final Object LOCK = new Object();
    private static volatile Path stateFile;
    private static volatile boolean resolved;

    private StartupStageMarker() {}

    /** Records that {@code stage} is running for {@code subject} (mod id, target class, file). */
    public static void enter(String stage, String subject) {
        var file = stateFile();
        if (file == null) {
            return;
        }
        var json = "{\"stage\":\"" + escape(stage) + "\",\"subject\":\"" + escape(subject)
                + "\",\"detail\":\"platform\",\"at\":\"" + Instant.now() + "\"}\n";
        synchronized (LOCK) {
            try {
                var temp = file.resolveSibling("startup-stage.json.tmp");
                Files.writeString(temp, json, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                try {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception atomicUnsupported) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ignored) {
                // Evidence collection must never break mod initialisation.
            }
        }
    }

    private static Path stateFile() {
        if (!resolved) {
            synchronized (StartupStageMarker.class) {
                if (!resolved) {
                    try {
                        Path gameDir = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get();
                        if (gameDir != null) {
                            Path dir = gameDir.resolve(".forbric");
                            Files.createDirectories(dir);
                            stateFile = dir.resolve("startup-stage.json");
                        }
                    } catch (Throwable ignored) {
                        stateFile = null;
                    }
                    resolved = true;
                }
            }
        }
        return stateFile;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        var b = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
