package dev.forbric.bootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Records "the last startup stage being executed" for the fatal-startup recorder.
 *
 * <p>The recorder cannot know which jar or mod was being processed when FML decides to show its
 * fatal screen: by then the failing operation's frames are often gone (FML wraps the cause in a
 * {@code ModLoadingException} created elsewhere). So the bootstrap writes a tiny marker file as it
 * enters each stage; on a fatal startup the agent reads the last marker and puts it in the record
 * as {@code stageMarker} and, when the throwable itself carries no stronger signal, as the
 * {@code stage}.
 *
 * <p>The marker is a plain file rather than a static field because the bootstrap runs in FML's
 * "FML Early Services" class loader while the agent runs in the system loader; a file is the one
 * channel both always share. Writes are atomic and best-effort: a marker must never be the reason
 * mod discovery fails.
 */
final class StartupStage {
    private static final Object LOCK = new Object();
    private static volatile Path stateFile;
    private static volatile boolean resolved;

    private StartupStage() {}

    /** Records that {@code stage} is running for {@code subject} (a jar name, mod id or class). */
    static void enter(String stage, String subject) {
        var file = stateFile();
        if (file == null) {
            return;
        }
        var json = "{\"stage\":\"" + escape(stage) + "\",\"subject\":\"" + escape(subject)
                + "\",\"detail\":\"bootstrap\",\"at\":\"" + Instant.now() + "\"}\n";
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
                // Evidence collection must never break discovery.
            }
        }
    }

    private static Path stateFile() {
        if (!resolved) {
            synchronized (StartupStage.class) {
                if (!resolved) {
                    try {
                        var gameDir = GameDirectory.resolve();
                        if (gameDir != null) {
                            var dir = gameDir.resolve(".forbric");
                            Files.createDirectories(dir);
                            stateFile = dir.resolve("startup-stage.json");
                        }
                    } catch (Exception ignored) {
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
