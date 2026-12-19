package dev.toolkit.core;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Field index over the game's own packages.
 *
 * <p>The class set is discovered, not typed in: package roots come from the
 * package of {@code Minecraft} (and any caller-supplied anchors), and class
 * names are enumerated from the code source that actually supplies that class
 * (the NeoForge-patched Minecraft jar / union filesystem) plus any jar named by
 * {@code -Dtoolkit.index.jars}. No list of block/entity/field names exists in
 * this class.
 *
 * <p>Search is intentionally dumb and fast: substring on field name, or exact
 * type match. That is what lets a user type {@code destroySpeed} or
 * {@code float} without knowing where it lives.
 */
public final class ClassIndex {

    /** One indexed field. */
    public record FieldHit(String className, String fieldName, String typeName,
            boolean isStatic, boolean isFinal, String modifiers) {

        public String display() {
            return this.className + "#" + this.fieldName + " : " + this.typeName
                    + (this.isStatic ? " [static]" : "")
                    + (this.isFinal ? " [final]" : "");
        }
    }

    /** Built index plus the numbers that make "it indexed nothing" visible. */
    public record BuildResult(ClassIndex index, int classCount, int fieldCount,
            int loadFailures, int sources, List<String> sourceNames) {}

    /**
     * The class names discovered from the game's own code sources, before any of
     * them is loaded. {@link dev.toolkit.core.provenance.FieldReferences} scans
     * exactly this set, so the field index and the reference index describe the
     * same classes rather than two different guesses.
     */
    public record Discovery(Set<String> classNames, int sources, List<String> sourceNames) {}

    private final List<FieldHit> fields;

    private ClassIndex(List<FieldHit> fields) {
        this.fields = List.copyOf(fields);
    }

    public int fieldCount() {
        return this.fields.size();
    }

    public List<FieldHit> byNameContains(String needle, int limit) {
        String lower = needle == null ? "" : needle.toLowerCase(Locale.ROOT);
        List<FieldHit> out = new ArrayList<>();
        for (FieldHit hit : this.fields) {
            if (hit.fieldName().toLowerCase(Locale.ROOT).contains(lower)) {
                out.add(hit);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    public List<FieldHit> byType(String type, int limit) {
        String wanted = normalizeType(type);
        List<FieldHit> out = new ArrayList<>();
        for (FieldHit hit : this.fields) {
            if (normalizeType(hit.typeName()).equals(wanted)) {
                out.add(hit);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    public List<FieldHit> byNameAndType(String needle, String type, int limit) {
        String lower = needle == null ? "" : needle.toLowerCase(Locale.ROOT);
        String wanted = normalizeType(type);
        List<FieldHit> out = new ArrayList<>();
        for (FieldHit hit : this.fields) {
            if (hit.fieldName().toLowerCase(Locale.ROOT).contains(lower)
                    && normalizeType(hit.typeName()).equals(wanted)) {
                out.add(hit);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    /** Fields declared by exactly this binary class name (author-mode "jump to reader class"). */
    public List<FieldHit> byClassNameExact(String className, int limit) {
        if (className == null || className.isBlank()) {
            return List.of();
        }
        List<FieldHit> out = new ArrayList<>();
        for (FieldHit hit : this.fields) {
            if (hit.className().equals(className)) {
                out.add(hit);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    /** Fields whose declaring class name contains {@code needle}, for author-mode lookup. */
    public List<FieldHit> byClassNameContains(String needle, int limit) {
        String lower = needle == null ? "" : needle.toLowerCase(Locale.ROOT);
        List<FieldHit> out = new ArrayList<>();
        for (FieldHit hit : this.fields) {
            if (hit.className().toLowerCase(Locale.ROOT).contains(lower)) {
                out.add(hit);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    private static String normalizeType(String type) {
        if (type == null) {
            return "";
        }
        String value = type.trim();
        if (value.equals("String")) {
            return "java.lang.String";
        }
        if (value.equals("float")) {
            return "float";
        }
        return value;
    }

    /**
     * The package root to scan for a game class. Two segments, not the class's
     * full package: {@code Minecraft} is in {@code net.minecraft.client}, but the
     * game's classes live under {@code net.minecraft}. This is derived from the
     * anchor, not typed in.
     */
    public static String packageRootOf(Class<?> anchor) {
        String packageName = anchor.getPackageName();
        String[] parts = packageName.split("\\.");
        if (parts.length >= 2) {
            return parts[0] + "." + parts[1];
        }
        return packageName;
    }

    public static BuildResult build(ClassLoader loader, List<String> packageRoots,
            List<Class<?>> anchors, List<Path> extraJars) {
        return build(discover(loader, packageRoots, anchors, extraJars), loader, anchors);
    }

    /**
     * Builds the field index from an already-discovered name set. Split from
     * {@link #discover} so a second static pass (the reference index) can reuse
     * the same discovery instead of enumerating the jar twice.
     */
    public static BuildResult build(Discovery discovery, ClassLoader loader, List<Class<?>> anchors) {
        Set<String> names = new LinkedHashSet<>(discovery.classNames());
        List<FieldHit> hits = new ArrayList<>();
        int loaded = 0;
        int failures = 0;
        for (Class<?> anchor : anchors) {
            // The anchor itself must always be indexed even if scanning found nothing.
            indexClass(anchor, hits);
            names.remove(anchor.getName());
            loaded++;
        }
        for (String name : names) {
            try {
                Class<?> type = Class.forName(name, false, loader);
                indexClass(type, hits);
                loaded++;
            } catch (Throwable failure) {
                failures++;
            }
        }

        return new BuildResult(new ClassIndex(hits), loaded, hits.size(), failures,
                discovery.sources(), discovery.sourceNames());
    }

    /**
     * Enumerates the class names that live under {@code packageRoots} in the code
     * sources that actually supply them (the NeoForge-patched jar / union
     * filesystem, the anchor's code source, and any extra jar). No class is
     * loaded here; this is pure resource enumeration.
     */
    public static Discovery discover(ClassLoader loader, List<String> packageRoots,
            List<Class<?>> anchors, List<Path> extraJars) {
        Set<String> names = new LinkedHashSet<>();
        Map<String, String> sources = new LinkedHashMap<>();
        int sourceCount = 0;

        for (String root : packageRoots) {
            String path = root.replace('.', '/');
            try {
                Enumeration<URL> urls = loader.getResources(path);
                while (urls.hasMoreElements()) {
                    URL url = urls.nextElement();
                    sourceCount++;
                    sources.put(url.toString(), url.toString());
                    collectNames(url, root, names);
                }
            } catch (IOException ignored) {
                // A loader that cannot enumerate resources is reported by the zero count.
            }
        }

        for (Class<?> anchor : anchors) {
            try {
                URL location = anchor.getProtectionDomain().getCodeSource() == null
                        ? null
                        : anchor.getProtectionDomain().getCodeSource().getLocation();
                if (location != null) {
                    sourceCount++;
                    sources.put(location.toString(), location.toString());
                    collectNames(location, packageRoots.get(0), names);
                }
            } catch (Throwable ignored) {
                // Best effort; anchors are only one of the discovery paths.
            }
        }

        List<Path> jars = new ArrayList<>(extraJars);
        String property = System.getProperty("toolkit.index.jars", "");
        for (String piece : property.split(";")) {
            if (!piece.isBlank()) {
                jars.add(Path.of(piece.trim()));
            }
        }
        for (Path jar : jars) {
            if (Files.isRegularFile(jar)) {
                sourceCount++;
                sources.put(jar.toString(), jar.toString());
                collectFromJar(jar, packageRoots, names);
            }
        }

        // A directory code source is the class root, not the package directory, so
        // collectNames() can prepend the package prefix to the whole tree. Keep only
        // names that really live under a requested package root; without this a
        // second pass would try to read classes such as
        // "dev.toolkit.core.dev.toolkit.client.Foo" that do not exist.
        Set<String> filtered = new LinkedHashSet<>();
        for (String name : names) {
            for (String root : packageRoots) {
                if (name.startsWith(root + ".")) {
                    filtered.add(name);
                    break;
                }
            }
        }
        for (Class<?> anchor : anchors) {
            // The anchor must be in the discovered set even when its code source
            // could not be enumerated; build() indexes it explicitly.
            filtered.add(anchor.getName());
        }
        return new Discovery(java.util.Collections.unmodifiableSet(new LinkedHashSet<>(filtered)),
                sourceCount, List.copyOf(sources.keySet()));
    }

    private static void indexClass(Class<?> type, List<FieldHit> hits) {
        try {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (field.isSynthetic()) {
                    continue;
                }
                int modifiers = field.getModifiers();
                hits.add(new FieldHit(type.getName(), field.getName(), Values.typeName(field.getType()),
                        java.lang.reflect.Modifier.isStatic(modifiers),
                        java.lang.reflect.Modifier.isFinal(modifiers),
                        java.lang.reflect.Modifier.toString(modifiers)));
            }
        } catch (Throwable ignored) {
            // A class whose fields cannot be enumerated contributes nothing.
        }
    }

    private static void collectNames(URL url, String root, Set<String> names) {
        String prefix = root.replace('.', '/') + "/";
        try {
            String protocol = url.getProtocol();
            if ("file".equals(protocol)) {
                Path path = Path.of(url.toURI());
                if (Files.isDirectory(path)) {
                    // The URL is either the package directory itself (resource
                    // enumeration) or a class root (an anchor code source). Walking
                    // the class root with the package prefix prepended would invent
                    // names such as <pkg>.<pkg>.Foo, so resolve the package
                    // directory under the root first.
                    Path packageDir = path.resolve(Path.of(root.replace('.', '/')));
                    if (Files.isDirectory(packageDir)) {
                        collectFromDirectory(packageDir, prefix, names);
                    } else {
                        collectFromDirectory(path, prefix, names);
                    }
                } else if (path.toString().endsWith(".jar")) {
                    collectFromJar(path, List.of(root), names);
                }
                return;
            }
            if ("jar".equals(protocol)) {
                URLConnection connection = url.openConnection();
                connection.setUseCaches(false);
                if (connection instanceof JarURLConnection jarConnection) {
                    try (JarFile jar = jarConnection.getJarFile()) {
                        addJarEntries(jar, prefix, names);
                    }
                }
                return;
            }
            // Some FML class loaders expose a custom URL (union:, securejar:, ...).
            // Their connection may still be a JarURLConnection; otherwise the anchor
            // code-source path above is the fallback.
            URLConnection connection = url.openConnection();
            connection.setUseCaches(false);
            if (connection instanceof JarURLConnection jarConnection) {
                try (JarFile jar = jarConnection.getJarFile()) {
                    addJarEntries(jar, prefix, names);
                }
            }
        } catch (Throwable ignored) {
            // Discovery is best-effort and its success is measured by classCount.
        }
    }

    private static void collectFromDirectory(Path directory, String prefix, Set<String> names) {
        try (Stream<Path> stream = Files.walk(directory)) {
            stream.filter(Files::isRegularFile)
                    .map(directory::relativize)
                    .map(Path::toString)
                    .map(name -> name.replace('\\', '/'))
                    .forEach(name -> addName(prefix + name, names));
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static void collectFromJar(Path jarPath, List<String> roots, Set<String> names) {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            for (String root : roots) {
                addJarEntries(jar, root.replace('.', '/') + "/", names);
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static void addJarEntries(JarFile jar, String prefix, Set<String> names) {
        Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            addName(entries.nextElement().getName(), names, prefix);
        }
    }

    private static void addName(String entryName, Set<String> names) {
        addName(entryName, names, "");
    }

    private static void addName(String entryName, Set<String> names, String requiredPrefix) {
        if (!entryName.startsWith(requiredPrefix) || !entryName.endsWith(".class")) {
            return;
        }
        if (entryName.endsWith("module-info.class") || entryName.endsWith("package-info.class")) {
            return;
        }
        String binary = entryName.substring(0, entryName.length() - ".class".length()).replace('/', '.');
        String simple = binary.substring(binary.lastIndexOf('.') + 1);
        if (simple.matches("\\d+") || simple.contains("$$")) {
            return;
        }
        names.add(binary);
    }
}
