package dev.forbric.bootstrap;

import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime half of the cross-module resource bridge: the class every converted mod gets, copied into
 * that mod's own overlay under a per-mod unique name ({@code forbric/res/<id>/R}), with all calls to
 * {@code java.lang.Class.getResource}/{@code getResourceAsStream} in that mod rewritten to call it.
 *
 * <h2>This class is a TEMPLATE, not an API</h2>
 * It is never loaded as {@code dev.forbric.bootstrap.CrossModResources} at runtime. The bootstrap
 * reads its own class file, renames it into {@code forbric/res/<sanitised-mod-id>/R}, and writes the
 * renamed copy into the mod's overlay. That is why:
 * <ul>
 *   <li>it must use only {@code java.base} types - a mod module cannot read the bootstrap's module
 *       or any other mod's module, so a helper that referenced them would fail to link;</li>
 *   <li>it must not reference its own class by name anywhere - the rename is a name edit on the
 *       constant pool, and a stray self reference would either be renamed or break;</li>
 *   <li>{@link #openStream}/{@link #open} keep the ORIGINAL call's shape (a {@code Class} receiver
 *       plus a {@code String} name), so the rewrite is INVOKEVIRTUAL-to-INVOKESTATIC with the same
 *       operand stack and therefore the same stack map frames.</li>
 * </ul>
 *
 * <h2>Why the original lookup is tried first</h2>
 * Most call sites read a resource the mod itself ships, by an absolute path. Under Fabric that
 * works; under a named module it also works, because the resource is in the same module. Trying
 * {@code self.getResourceAsStream(name)} first therefore preserves the exact old behaviour,
 * including relative-name resolution against the caller's package, and only a {@code null} result
 * falls through to the launch-wide scan.
 *
 * <h2>The scan universe</h2>
 * {@code forbric.launch.jars} is published by the bootstrap during discovery: every mod jar FML
 * mounted, including the extracted nested (JiJ) jars. The list is read lazily on the first miss.
 * The scan caches both the resource-to-jar answer and the open {@link ZipFile}s, so repeating a
 * miss is cheap, and a jar is opened at most once per launch. Nothing owned by the caller is
 * closed: the returned stream is the caller's to close (exactly like the original API), and the
 * cached {@code ZipFile}s live for the launch.
 *
 * <p>Every failure returns {@code null}/{@code null}, because the rewritten call site could legally
 * have received {@code null}: a helper that throws where the original returned {@code null} would
 * turn a mod's optional-resource probe into a crash.
 */
public final class CrossModResources {

    /** Namespace used by the per-mod copies; matched by the bootstrap and by nothing else. */
    public static final String NAME_PROPERTY = "forbric.launch.jars";

    private static final Object LOCK = new Object();

    /** resource name -> jar that contains it; a {@code null} value means "searched, not found". */
    private static final Map<String, Path> FOUND = new HashMap<>();
    /** jar path -> open zip; never closed by this class. */
    private static final Map<Path, ZipFile> ZIPS = new HashMap<>();
    /** Parsed launch jar list; {@code null} until first needed. */
    private static Path[] jars;

    private CrossModResources() {
    }

    /** Drop-in replacement for {@code self.getResourceAsStream(name)}. */
    public static InputStream openStream(Class<?> self, String name) {
        InputStream own = self.getResourceAsStream(name);

        if (own != null) {
            return own;
        }

        String resource = resolve(self, name);

        if (resource == null) {
            return null;
        }

        synchronized (LOCK) {
            Path jar = locate(resource);

            if (jar == null) {
                return null;
            }

            try {
                ZipEntry entry = zip(jar).getEntry(resource);

                if (entry == null) {
                    return null;
                }

                return zip(jar).getInputStream(entry);
            } catch (Throwable failed) {
                return null;
            }
        }
    }

    /** Drop-in replacement for {@code self.getResource(name)}. */
    public static URL open(Class<?> self, String name) {
        URL own = self.getResource(name);

        if (own != null) {
            return own;
        }

        String resource = resolve(self, name);

        if (resource == null) {
            return null;
        }

        synchronized (LOCK) {
            Path jar = locate(resource);

            if (jar == null) {
                return null;
            }

            try {
                // The exact shape the JVM's own named-module lookup produces for a jar resource:
                // jar:file:/.../mod.jar!/assets/othermod/lang/en_us.json. Callers such as
                // malilib's i18nManager take this URL, call toURI() and then open it again, so it
                // must be a real jar URL and not a file URL pointing at the mod jar.
                String spec = jar.toUri().toURL().toExternalForm() + "!/" + resource;
                return java.net.URI.create("jar:" + spec).toURL();
            } catch (Throwable failed) {
                return null;
            }
        }
    }

    /** The resource path {@code name} means for a class in {@code self}'s package. */
    private static String resolve(Class<?> self, String name) {
        if (name == null) {
            return null;
        }

        if (!name.isEmpty() && name.charAt(0) == '/') {
            return name.substring(1);
        }

        String className = self.getName();
        int dot = className.lastIndexOf('.');

        if (dot < 0) {
            return name;
        }

        return className.substring(0, dot).replace('.', '/') + "/" + name;
    }

    /** Finds the jar that holds {@code resource}, or {@code null}; cached, including misses. */
    private static Path locate(String resource) {
        if (FOUND.containsKey(resource)) {
            return FOUND.get(resource);
        }

        for (Path jar : launchJars()) {
            try {
                if (zip(jar).getEntry(resource) != null) {
                    FOUND.put(resource, jar);
                    return jar;
                }
            } catch (Throwable unreadable) {
                // Not a readable jar, or closed by someone else; try the next one.
            }
        }

        FOUND.put(resource, null);
        return null;
    }

    /** Opens (once) and caches the zip for a launch jar. */
    private static ZipFile zip(Path jar) throws java.io.IOException {
        ZipFile open = ZIPS.get(jar);

        if (open == null) {
            open = new ZipFile(jar.toFile());
            ZIPS.put(jar, open);
        }

        return open;
    }

    /** The launch's jar list, parsed from the bootstrap-published property on first use. */
    private static Path[] launchJars() {
        if (jars != null) {
            return jars;
        }

        List<Path> parsed = new ArrayList<>();
        String spec = System.getProperty(NAME_PROPERTY, "");

        for (String part : spec.split(";")) {
            if (part.isEmpty()) {
                continue;
            }

            try {
                Path path = Paths.get(part);

                if (Files.isRegularFile(path)) {
                    parsed.add(path.toAbsolutePath());
                }
            } catch (Throwable malformed) {
                // A path we cannot parse cannot be a mod jar; skip it, never fail the lookup.
            }
        }

        jars = parsed.toArray(new Path[0]);
        return jars;
    }
}
