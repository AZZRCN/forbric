package dev.faststartup.warm;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds the class-pre-warming candidate list and defines its order.
 *
 * <p>Ordering heuristic (documented because it is a judgement, not a law):
 * <ol>
 *   <li>loader/FML/ModLauncher classes first - they are the smallest set and the
 *       game cannot do anything before them;
 *   <li>then the game jar, shell-first: {@code net.minecraft.client} (the
 *       bootstrap/render/UI classes the main thread touches first), then
 *       {@code com.mojang.blaze3d}, then the {@code net.minecraft} root types,
 *       then core/world/resource packages, then everything else under
 *       {@code net.minecraft};
 *   <li>other mods' own top-level classes last, so the game's larger, more
 *       certain hot set gets the whole warm window before mod classes.
 * </ol>
 *
 * <p>Only top-level types (no {@code $}) are listed: nested classes are loaded
 * with their owners or as part of the same call sites, and listing every
 * synthetic lambda would waste the class cap on entries that cannot be warmed
 * usefully. Mixin packages/classes are skipped deliberately: warming a mixin
 * class outside the mixin pipeline has no benefit and could confuse a mixin
 * plugin that inspects load state.
 */
public final class CandidateList {

    public static final int P_LOADER = 0;
    public static final int P_GAME_CLIENT = 10;
    public static final int P_GAME_BLAZE = 20;
    public static final int P_GAME_ROOT = 30;
    public static final int P_GAME_CORE = 40;
    public static final int P_GAME_OTHER = 50;
    public static final int P_NEOFORGE = 60;
    public static final int P_MOD = 100;
    public static final int P_CANARY = -1;

    private static final int MAX_DISCOVERED = 30_000;
    private static final int MAX_LOADER = 1_200;

    private CandidateList() {}

    public record Candidate(String className, int priority, String source) {}

    public record Discovery(List<Candidate> candidates, int loaderCount, int gameCount, int modCount,
                            Path gameJar, long ms) {}

    /** Finds the jar that contains the game classes without loading a game class. */
    public static Path findGameJar(String classPath) {
        if (classPath == null || classPath.isEmpty()) {
            return null;
        }
        String[] entries = classPath.split(java.util.regex.Pattern.quote(File.pathSeparator));
        List<Path> preferred = new ArrayList<>();
        List<Path> fallback = new ArrayList<>();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            Path path;
            try {
                path = Path.of(entry);
            } catch (Throwable ignored) {
                continue;
            }
            if (!Files.isRegularFile(path) || !entry.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            String lower = entry.toLowerCase(java.util.Locale.ROOT);
            // The client jar always lives under versions/<id>/<id>.jar in a launcher
            // layout; check that first so we do not open 150 library jars.
            if (lower.contains("versions") || lower.contains("minecraft-client-patched")) {
                preferred.add(path);
            } else {
                fallback.add(path);
            }
        }
        for (Path path : preferred) {
            if (containsEntry(path, "net/minecraft/client/Minecraft.class")) {
                return path;
            }
        }
        for (Path path : fallback) {
            if (containsEntry(path, "net/minecraft/client/Minecraft.class")) {
                return path;
            }
        }
        return null;
    }

    private static boolean containsEntry(Path jar, String entry) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry(entry) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Discovery discover(String classPath, Path modsDir, boolean includeMods) {
        return discover(findGameJar(classPath), classPath, modsDir, includeMods);
    }

    /**
     * @param gameJar         the jar that holds {@code net/minecraft/client/Minecraft.class},
     *                        or null if it could not be found
     * @param loaderClassPath the JVM classpath, used only to find loader jars
     */
    public static Discovery discover(Path gameJar, String loaderClassPath, Path modsDir, boolean includeMods) {
        long started = System.nanoTime();
        List<Candidate> all = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int loaderCount = 0;
        int gameCount = 0;
        int modCount = 0;

        if (gameJar != null) {
            try (ZipFile zip = new ZipFile(gameJar.toFile())) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements() && all.size() < MAX_DISCOVERED) {
                    String name = en.nextElement().getName();
                    String internal = classInternalName(name);
                    if (internal == null || internal.indexOf('$') >= 0) {
                        continue;
                    }
                    int priority = gamePriority(internal);
                    if (priority < 0) {
                        continue;
                    }
                    if (seen.add(internal)) {
                        all.add(new Candidate(internal.replace('/', '.'), priority, "game"));
                        gameCount++;
                    }
                }
            } catch (Throwable ignored) {
                // A missing/unreadable game jar just means no game candidates.
            }
        }

        // Loader jars: only the prefixes FML itself needs, and only top-level types.
        if (loaderClassPath != null) {
            for (String entry : loaderClassPath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (loaderCount >= MAX_LOADER || entry == null || entry.isBlank()) {
                    continue;
                }
                String lower = entry.toLowerCase(java.util.Locale.ROOT);
                if (!(lower.contains("loader-") || lower.contains("modlauncher") || lower.contains("securejarhandler")
                        || lower.contains("bootstraplauncher") || lower.contains("eventbus")
                        || lower.contains("asm") || lower.contains("mixin"))) {
                    continue;
                }
                Path jar = Path.of(entry);
                if (!Files.isRegularFile(jar)) {
                    continue;
                }
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements() && loaderCount < MAX_LOADER) {
                        String internal = classInternalName(en.nextElement().getName());
                        if (internal == null || internal.indexOf('$') >= 0 || !loaderPrefix(internal)) {
                            continue;
                        }
                        if (seen.add(internal)) {
                            all.add(new Candidate(internal.replace('/', '.'), P_LOADER, "loader"));
                            loaderCount++;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (includeMods && modsDir != null && Files.isDirectory(modsDir)) {
            List<Path> jars = new ArrayList<>();
            try (var stream = Files.list(modsDir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))
                        .sorted()
                        .forEach(jars::add);
            } catch (Throwable ignored) {
            }
            for (Path jar : jars) {
                String jarName = jar.getFileName().toString();
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements() && all.size() < MAX_DISCOVERED) {
                        String internal = classInternalName(en.nextElement().getName());
                        if (internal == null || internal.indexOf('$') >= 0) {
                            continue;
                        }
                        if (!modClassAllowed(internal)) {
                            continue;
                        }
                        if (seen.add(internal)) {
                            all.add(new Candidate(internal.replace('/', '.'), P_MOD, "mod:" + jarName));
                            modCount++;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        all.sort(Comparator.comparingInt(Candidate::priority).thenComparing(Candidate::className));
        long ms = (System.nanoTime() - started) / 1_000_000L;
        return new Discovery(List.copyOf(all), loaderCount, gameCount, modCount, gameJar, ms);
    }

    public static String classInternalName(String entryName) {
        if (entryName == null || !entryName.endsWith(".class")) {
            return null;
        }
        String internal = entryName.substring(0, entryName.length() - ".class".length());
        if (internal.equals("module-info") || internal.endsWith("/module-info") || internal.endsWith("/package-info")) {
            return null;
        }
        return internal;
    }

    public static boolean loaderPrefix(String internal) {
        return internal.startsWith("net/neoforged/fml/")
                || internal.startsWith("net/neoforged/bus/")
                || internal.startsWith("net/neoforged/neoforgespi/")
                || internal.startsWith("cpw/mods/")
                || internal.startsWith("net/neoforged/securejarhandler/");
    }

    public static boolean modClassAllowed(String internal) {
        if (internal.startsWith("dev/faststartup/")) {
            return false; // the mod's own classes are not warmed, except the explicit canary
        }
        if (internal.startsWith("net/minecraft/") || internal.startsWith("net/neoforged/")
                || internal.startsWith("com/mojang/") || internal.startsWith("org/spongepowered/")) {
            return false;
        }
        String lower = internal.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("/mixin/") || lower.endsWith("mixin")) {
            return false;
        }
        return true;
    }

    /** The game-jar priority of an internal name, or -1 if it is not a hot candidate. */
    public static int gamePriority(String internal) {
        if (internal.startsWith("net/minecraft/client/")) {
            return P_GAME_CLIENT;
        }
        if (internal.startsWith("com/mojang/blaze3d/")) {
            return P_GAME_BLAZE;
        }
        if (internal.startsWith("net/minecraft/")) {
            String rest = internal.substring("net/minecraft/".length());
            if (rest.indexOf('/') < 0) {
                return P_GAME_ROOT;
            }
            if (rest.startsWith("core/") || rest.startsWith("resources/") || rest.startsWith("world/")
                    || rest.startsWith("server/") || rest.startsWith("network/") || rest.startsWith("datafixer/")) {
                return P_GAME_CORE;
            }
            return P_GAME_OTHER;
        }
        if (internal.startsWith("com/mojang/math/") || internal.startsWith("com/mojang/serialization/")) {
            return P_GAME_CORE;
        }
        if (internal.startsWith("net/neoforged/")) {
            return P_NEOFORGE;
        }
        return -1;
    }
}
