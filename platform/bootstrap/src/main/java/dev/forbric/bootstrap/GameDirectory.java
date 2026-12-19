package dev.forbric.bootstrap;

import java.lang.reflect.Method;
import java.nio.file.Path;

/**
 * Finds the game directory without hard-linking to {@code FMLPaths}.
 *
 * <p>{@code FMLPaths.GAMEDIR} is the natural source of truth and is what this prefers. The
 * reflective call exists so that a failure to reach it degrades to "no trace file" rather
 * than to "the reader throws during discovery" - the reader must never take the host down
 * for a logging reason.
 */
final class GameDirectory {
    private GameDirectory() {}

    static Path resolve() {
        try {
            var fmlPaths = Class.forName("net.neoforged.fml.loading.FMLPaths");
            Method getter = fmlPaths.getMethod("get");
            Object gameDir = fmlPaths.getField("GAMEDIR").get(null);
            return (Path) getter.invoke(gameDir);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
