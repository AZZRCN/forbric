package dev.forbric.bootstrap;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Token-and-file trace used by every class in the bootstrap.
 *
 * <p>Two destinations on purpose:
 * <ol>
 *   <li>stdout, so the line lands in the server console log next to FML's own output; and</li>
 *   <li>an append-only file under the game directory, so the evidence survives regardless of
 *       how the host's log4j configuration treats {@code System.out}.</li>
 * </ol>
 * Everything this project emits starts with {@code FORBRIC_BOOTSTRAP} so it can be grepped
 * unambiguously out of a full server log.
 */
final class Trace {
    static final String TOKEN = "FORBRIC_BOOTSTRAP";

    /**
     * Token for the game-layer bridge bootstrap ({@link EarlyGameLayerBridge}).
     *
     * <p>Deliberately different from {@link #TOKEN}: the reader runs in FML's "FML Early
     * Services" class loader, the bridge installer runs while the game layer is being
     * built, and the two must never be confused when reading a log. A separate token makes
     * attribution mechanical instead of a judgement call.
     */
    static final String SHIM_TOKEN = "FORBRIC_SHIM";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Object LOCK = new Object();

    private static volatile Path traceFile;
    private static volatile boolean traceFileResolved;

    private Trace() {}

    static void info(String message) {
        emit("INFO ", message);
    }

    static void warn(String message) {
        emit("WARN ", message);
    }

    static void error(String message) {
        emit("ERROR", message);
    }

    static void error(String message, Throwable cause) {
        var sw = new StringWriter();
        sw.append(message).append('\n');
        cause.printStackTrace(new PrintWriter(sw));
        emit("ERROR", sw.toString());
    }

    /** Game-layer bridge trace; see {@link #SHIM_TOKEN}. */
    static void shim(String message) {
        emit(SHIM_TOKEN, "INFO ", message);
    }

    /** Game-layer bridge trace with a stack trace attached. */
    static void shim(String message, Throwable cause) {
        var sw = new StringWriter();
        sw.append(message).append('\n');
        cause.printStackTrace(new PrintWriter(sw));
        emit(SHIM_TOKEN, "ERROR", sw.toString());
    }

    private static void emit(String level, String message) {
        emit(TOKEN, level, message);
    }

    private static void emit(String token, String level, String message) {
        var time = LocalTime.now().format(TIME);
        var line = "[" + time + "] " + level + " " + token + " " + message;
        synchronized (LOCK) {
            System.out.println(line);
            System.out.flush();
            var file = traceFilePath();
            if (file != null) {
                try {
                    Files.writeString(file, line + System.lineSeparator(),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (Exception ignored) {
                    // Never let evidence collection break mod loading.
                }
            }
        }
    }

    private static Path traceFilePath() {
        if (!traceFileResolved) {
            synchronized (Trace.class) {
                if (!traceFileResolved) {
                    try {
                        var gameDir = GameDirectory.resolve();
                        if (gameDir != null) {
                            var dir = gameDir.resolve(".forbric");
                            Files.createDirectories(dir);
                            traceFile = dir.resolve("bootstrap-trace.log");
                        }
                    } catch (Exception ignored) {
                        traceFile = null;
                    }
                    traceFileResolved = true;
                }
            }
        }
        return traceFile;
    }
}
