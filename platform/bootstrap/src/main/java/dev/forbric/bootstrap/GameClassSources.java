package dev.forbric.bootstrap;

import java.io.File;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Locates the class files of the game (Minecraft) that FML is about to transform.
 *
 * <h2>Why the bootstrap needs them at all</h2>
 * A Fabric access widener directive such as {@code mutable field C f D} does <b>not</b>
 * determine its own access-transformer text: AW's {@code mutable} removes {@code ACC_FINAL}
 * while preserving the existing visibility, and AT has no "keep visibility" line, so the
 * emitter must know whether the field is currently {@code public}, {@code protected} or
 * {@code private} before it can write {@code public-f} / {@code protected-f} / {@code private-f}.
 * Likewise {@code accessible method} needs the current flags to decide between {@code public}
 * and {@code public+f}. Guessing either one is exactly the silent-wrong-answer failure mode
 * this project refuses, so the flags are read from the real class files.
 *
 * <h2>Which class files</h2>
 * The same ones the access transformer will be applied to: the <b>NeoForge-patched</b>
 * Minecraft jar. On 26.2 that jar is on the launch classpath and reachable through the system
 * class loader, whose bytecode provider is also what FML's transforming loader reads from
 * ({@code bytecodeProviderLoader=AppClassLoader}, measured). The resolution is therefore done
 * by asking for a real class as a resource rather than by hard-coding a path.
 *
 * <h2>Failure policy</h2>
 * Every strategy that was tried is reported. If none succeeds the caller fails loudly rather
 * than translating with a resolver that silently reports "unknown" for every member.
 */
final class GameClassSources {

    /** A class that exists in every Minecraft version this project targets and in no library. */
    private static final String PROBE = "net/minecraft/world/level/lighting/LevelLightEngine.class";

    /** Escape hatch, and the only supported way to point the translator at another jar. */
    private static final String PROP_OVERRIDE = "forbric.bootstrap.gameClasses";

    /** Escape hatch for the vanilla baseline used by the host-shape comparison. */
    private static final String PROP_VANILLA_OVERRIDE = "forbric.bootstrap.vanillaClasses";

    /** Resolution is a property of the JVM, not of a mod, so it is done once. */
    private static Source cached;
    private static List<String> cachedAttempts;
    private static boolean resolved;

    private static Source vanillaCached;
    private static List<String> vanillaAttempts;
    private static boolean vanillaResolved;

    private GameClassSources() {
    }

    /**
     * A place the game's class files can be read from.
     *
     * @param path        a jar file or a class-file root directory
     * @param discoveredBy human-readable description of the winning strategy
     */
    record Source(Path path, String discoveredBy) {}

    /** Resolves once, or returns {@code null} and leaves the attempts available for reporting. */
    static synchronized Source resolve() {
        if (resolved) {
            return cached;
        }
        resolved = true;
        List<String> attempts = new ArrayList<>();

        String override = System.getProperty(PROP_OVERRIDE);
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath().normalize();
            attempts.add("override -D" + PROP_OVERRIDE + "=" + path);
            if (holdsGameClasses(path)) {
                cached = new Source(path, "-D" + PROP_OVERRIDE);
                cachedAttempts = List.copyOf(attempts);
                return cached;
            }
            attempts.add("  ...override does not contain " + PROBE);
        } else {
            attempts.add("override -D" + PROP_OVERRIDE + " not set");
        }

        for (String how : List.of("system class loader resource", "context class loader resource")) {
            ClassLoader loader = how.startsWith("system")
                    ? ClassLoader.getSystemClassLoader()
                    : Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                attempts.add(how + ": loader is null");
                continue;
            }
            Path path = fromResource(loader, attempts, how);
            if (path != null) {
                cached = new Source(path, how);
                cachedAttempts = List.copyOf(attempts);
                return cached;
            }
        }

        Path fromClasspath = scanClasspath(attempts);
        if (fromClasspath != null) {
            cached = new Source(fromClasspath, "java.class.path scan");
            cachedAttempts = List.copyOf(attempts);
            return cached;
        }

        cachedAttempts = List.copyOf(attempts);
        return null;
    }

    /** The strategy log for the most recent {@link #resolve()}; never {@code null} after resolution. */
    static synchronized List<String> attempts() {
        return cachedAttempts == null ? List.of() : cachedAttempts;
    }

    /**
     * The <b>vanilla</b> Minecraft classes for the same launch, when they are reachable.
     *
     * <h2>Why a second source exists</h2>
     *
     * <p>{@link #resolve()} deliberately returns the <b>NeoForge-patched</b> jar: it is what the
     * access transformer edits and what will define every class. But a host-shape bridge has to know
     * which constructor descriptors a mod could have been compiled against, and that is the
     * <i>vanilla</i> shape. Comparing the two is what distinguishes "NeoForge appended a parameter"
     * (bridgeable with the neutral value) from "the mod was built for another Minecraft version"
     * (not a NeoForge divergence, and not bridgeable).
     *
     * <h2>How it is found</h2>
     *
     * <p>The launcher puts the vanilla client jar on the system classpath
     * ({@code launch-real-client.ps1}: {@code $cp.Add($clientJar)}) and identifies the patched jar
     * with {@code -Dforbric.bootstrap.gameClasses}. So the vanilla jar is the <b>other</b> classpath
     * entry that contains the probe class. A generic override
     * ({@code -Dforbric.bootstrap.vanillaClasses}) is honoured first, and a null result is reported
     * with the attempts - never guessed.
     */
    static synchronized Source resolveVanilla() {
        if (vanillaResolved) {
            return vanillaCached;
        }
        vanillaResolved = true;
        List<String> attempts = new ArrayList<>();
        Source host = resolve();
        Path hostPath = host == null ? null : host.path().toAbsolutePath().normalize();

        String override = System.getProperty(PROP_VANILLA_OVERRIDE);
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath().normalize();
            attempts.add("override -D" + PROP_VANILLA_OVERRIDE + "=" + path);
            if (holdsGameClasses(path) && !same(path, hostPath)) {
                vanillaCached = new Source(path, "-D" + PROP_VANILLA_OVERRIDE);
                vanillaAttempts = List.copyOf(attempts);
                return vanillaCached;
            }
            attempts.add("  ...override does not contain " + PROBE + " or is the patched host");
        } else {
            attempts.add("override -D" + PROP_VANILLA_OVERRIDE + " not set");
        }

        String classpath = System.getProperty("java.class.path", "");
        String[] entries = classpath.split(java.util.regex.Pattern.quote(File.pathSeparator));
        attempts.add("java.class.path scan for a second game jar: " + entries.length + " entries");
        Set<String> seen = new LinkedHashSet<>();
        for (String entry : entries) {
            if (entry.isBlank() || !seen.add(entry)) {
                continue;
            }
            Path path;
            try {
                path = Paths.get(entry).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                continue;
            }
            if (!holdsGameClasses(path) || same(path, hostPath)) {
                continue;
            }
            attempts.add("java.class.path scan: vanilla candidate " + path);
            vanillaCached = new Source(path, "java.class.path (not the patched host)");
            vanillaAttempts = List.copyOf(attempts);
            return vanillaCached;
        }
        attempts.add("java.class.path scan: no entry other than the patched host contains "
                + PROBE);
        vanillaAttempts = List.copyOf(attempts);
        return null;
    }

    /** The strategy log for {@link #resolveVanilla()}; never {@code null} after resolution. */
    static synchronized List<String> vanillaAttempts() {
        return vanillaAttempts == null ? List.of() : vanillaAttempts;
    }

    private static boolean same(Path a, Path b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return Files.isSameFile(a, b) || a.toAbsolutePath().normalize()
                    .equals(b.toAbsolutePath().normalize());
        } catch (Exception e) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }
    }

    private static Path fromResource(ClassLoader loader, List<String> attempts, String how) {
        URL url = loader.getResource(PROBE);
        if (url == null) {
            attempts.add(how + ": no resource for " + PROBE);
            return null;
        }
        try {
            if ("jar".equals(url.getProtocol())) {
                JarURLConnection connection = (JarURLConnection) url.openConnection();
                connection.setUseCaches(false);
                Path jar = Paths.get(connection.getJarFileURL().toURI());
                attempts.add(how + ": " + PROBE + " -> " + url + " (jar)");
                return holdsGameClasses(jar) ? jar : null;
            }
            if ("file".equals(url.getProtocol())) {
                Path file = Paths.get(url.toURI());
                Path root = file;
                for (int i = 0; i < PROBE.split("/").length; i++) {
                    root = root == null ? null : root.getParent();
                }
                attempts.add(how + ": " + PROBE + " -> " + url + " (directory root " + root + ")");
                return root != null && holdsGameClasses(root) ? root : null;
            }
            attempts.add(how + ": unsupported protocol '" + url.getProtocol() + "' for " + url);
            return null;
        } catch (Exception e) {
            attempts.add(how + ": " + url + " could not be opened: " + e);
            return null;
        }
    }

    private static Path scanClasspath(List<String> attempts) {
        String classpath = System.getProperty("java.class.path", "");
        String[] entries = classpath.split(java.util.regex.Pattern.quote(File.pathSeparator));
        attempts.add("java.class.path scan: " + entries.length + " entries");
        Set<String> seen = new LinkedHashSet<>();
        for (String entry : entries) {
            if (entry.isBlank() || !seen.add(entry)) {
                continue;
            }
            Path path;
            try {
                path = Paths.get(entry).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                continue;
            }
            if (holdsGameClasses(path)) {
                attempts.add("java.class.path scan: hit " + path);
                return path;
            }
        }
        attempts.add("java.class.path scan: no entry contains " + PROBE);
        return null;
    }

    private static boolean holdsGameClasses(Path path) {
        try {
            if (Files.isDirectory(path)) {
                return Files.isRegularFile(path.resolve(PROBE));
            }
            if (!Files.isRegularFile(path)) {
                return false;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                ZipEntry entry = zip.getEntry(PROBE);
                return entry != null;
            }
        } catch (Exception e) {
            return false;
        }
    }
}
