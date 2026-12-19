package dev.forbric.platform.neoforge.fabric;

import java.io.IOException;
import java.lang.module.ResolvedModule;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.fml.classloading.ModuleClassLoader;
import net.neoforged.fml.loading.FMLLoader;

/**
 * Makes a root added to {@link FabricModClassLoader} at runtime visible to the loader that defines
 * game classes.
 *
 * <h2>The hole this closes</h2>
 * FML 11.0.16 defines game content in a {@code ModuleLayer} bound to a {@code TransformingClassLoader}
 * (a {@link ModuleClassLoader}). That loader is <b>not</b> the parent of {@link FabricModClassLoader};
 * it is its <b>child</b> (the Fabric loader delegates parent-first to it). Class-loader delegation only
 * runs parent-ward, so a class that exists only in a jar appended to the Fabric loader after the module
 * layer was built is invisible to the module loader: the module loader asks its own modules, then its
 * fallback loader, and the Fabric loader is in neither. That is the measured
 * {@code NoClassDefFoundError: customskinloader/fake/itf/IFakeIResourceManager$V1}.
 *
 * <h2>The seam used</h2>
 * {@link ModuleClassLoader} already has a single, public fallback seam:
 * {@link ModuleClassLoader#setFallbackClassLoader(ClassLoader)}. FML installs the early-services loader
 * there while building the layer; it is consulted exactly for the packages that no game-content module
 * provides. We compose that existing fallback with the Fabric loader (host first, Fabric roots second)
 * instead of replacing it, so the host keeps every class it could resolve before.
 *
 * <p>The composition reads the host's current fallback through the field the public setter writes.
 * That is introspection of one private field of the pinned host version (FML 11.0.16), not fabricated
 * loader state: if the read fails we refuse the late add at {@code addToClassPath} rather than silently
 * throw away the host's fallback. No host class is modified.
 *
 * <h2>What this cannot do</h2>
 * The module loader's package index wins: if a package of the late jar is also declared by a
 * game-content module, {@code ModuleClassLoader.loadClass} takes the local-module branch and never
 * consults the fallback, so classes in that package stay invisible. {@link #requireVisible} detects
 * that case structurally (from the game layer's own {@code ModuleLayer} descriptors) and refuses the
 * add loudly instead of accepting a half-visible jar.
 */
public final class GameLayerClassVisibility {

    private static final Object LOCK = new Object();

    private static volatile ClassLoader gameLayer;
    private static volatile FabricModClassLoader fabricLoader;
    private static volatile GameLayerFallbackClassLoader fallback;

    private GameLayerClassVisibility() {}

    /**
     * Installs the composed fallback into the game layer, once.
     *
     * @return {@code null} when the seam is installed, otherwise a one-line diagnosis of why the host
     *         offers no usable seam (the caller turns that into a loud refusal)
     */
    public static String install(ClassLoader gameLayerLoader, FabricModClassLoader loader) {
        if (gameLayerLoader == null) {
            return "the game-layer class loader is null, so no fallback can be installed";
        }
        synchronized (LOCK) {
            if (fallback != null) {
                if (gameLayer == gameLayerLoader) {
                    fabricLoader = loader;
                    return null;
                }
                return "game classes are defined by a different loader now (" + nameOf(gameLayerLoader)
                        + " instead of " + nameOf(gameLayer) + "), so the installed fallback does not apply";
            }
            if (!(gameLayerLoader instanceof ModuleClassLoader moduleLoader)) {
                return "the class loader that defines game classes (" + nameOf(gameLayerLoader)
                        + ") is not an FML ModuleClassLoader, so it exposes no fallback seam";
            }

            final ClassLoader hostFallback;
            try {
                hostFallback = readFallback(moduleLoader);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return "cannot read the host's current fallback from " + nameOf(gameLayerLoader)
                        + " (" + e.getClass().getSimpleName() + ": " + e.getMessage()
                        + "); refusing to replace it, because that would hide host classes";
            }
            if (hostFallback == null) {
                return "the host reports no fallback class loader; there is nothing to compose with";
            }

            GameLayerFallbackClassLoader composed =
                    new GameLayerFallbackClassLoader(hostFallback, loader);
            try {
                moduleLoader.setFallbackClassLoader(composed);
            } catch (Throwable t) {
                return "ModuleClassLoader.setFallbackClassLoader rejected the composed fallback ("
                        + t.getClass().getName() + ": " + t.getMessage() + ")";
            }

            gameLayer = gameLayerLoader;
            fabricLoader = loader;
            fallback = composed;

            System.out.println("[Forbric] GAME-LAYER-FALLBACK installed: game layer " + nameOf(gameLayerLoader)
                    + " now consults the Fabric mod class loader after its host fallback "
                    + nameOf(hostFallback)
                    + "; late-added roots become visible to game classes");
            return null;
        }
    }

    /**
     * Proves that the just-added root is actually reachable through the game layer, and refuses
     * loudly when it is not.
     *
     * <p>Two independent checks, both structural (no class is defined or initialised):
     * <ol>
     *   <li>every class package in the root must be absent from the game layer's module descriptors;
     *       a package the module layer owns can never be served by the fallback;</li>
     *   <li>a class entry from the root must resolve through {@code gameLayer.getResource(...)} and
     *       the URL must belong to this root, which exercises the whole fallback chain end to end.</li>
     * </ol>
     *
     * @throws IllegalStateException when the root cannot be made visible; the message names the path
     *                               and the concrete reason
     */
    public static void requireVisible(Path root) {
        ClassLoader layer = gameLayer;
        GameLayerFallbackClassLoader installed = fallback;
        if (layer == null || installed == null) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_NO_SEAM: cannot verify " + root
                            + " because no game-layer fallback was installed");
        }

        Set<String> packages = new LinkedHashSet<>();
        List<String> classEntries = new ArrayList<>();
        try {
            collectClasses(root, packages, classEntries);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_UNREADABLE: cannot enumerate " + root + ": " + e, e);
        }

        Set<String> modulePackages = gameLayerPackages();
        if (modulePackages != null) {
            List<String> shadowed = new ArrayList<>();
            for (String pkg : packages) {
                if (modulePackages.contains(pkg)) {
                    shadowed.add(pkg);
                }
            }
            if (!shadowed.isEmpty()) {
                throw new IllegalStateException(
                        "FORBRIC_LATE_CLASSPATH_SHADOWED: " + root + " contains classes in "
                                + shadowed.size() + " package(s) that the game layer's own modules already"
                                + " declare " + shadowed + ". ModuleClassLoader.loadClass resolves a declared"
                                + " package from its module and never consults the fallback, so those classes"
                                + " cannot be made visible by adding a class-path root; refusing the add instead"
                                + " of leaving a half-visible jar");
            }
        } else {
            System.out.println("[Forbric] GAME-LAYER-FALLBACK shadow-check=UNAVAILABLE"
                    + " (the game ModuleLayer could not be read); resource visibility is still checked");
        }

        if (classEntries.isEmpty()) {
            System.out.println("[Forbric] GAME-LAYER-FALLBACK " + root
                    + " visibility=resource-only (no class entries to sample)");
            return;
        }

        String sample = classEntries.get(0);
        URL expected = fabricLoader.findResourceInRoots(sample);
        if (expected == null) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_UNREADABLE: " + root + " was added, but its entry " + sample
                            + " is not readable through the Fabric mod class loader either");
        }
        URL url = layer.getResource(sample);
        if (url == null) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_INVISIBLE: " + root + " was added, but the game layer "
                            + nameOf(layer) + " still cannot resolve its entry " + sample
                            + "; the late add would fail later with an unrecognisable NoClassDefFoundError");
        }
        if (!url.toExternalForm().equals(expected.toExternalForm())) {
            throw new IllegalStateException(
                    "FORBRIC_LATE_CLASSPATH_WRONG_SOURCE: the game layer resolves " + sample
                            + " to " + url + ", but the added root resolves it to " + expected
                            + "; the class would come from a different source than the added root");
        }

        System.out.println("[Forbric] GAME-LAYER-FALLBACK visible=true sample=" + sample
                + " via=" + url + " classes=" + classEntries.size() + " packages=" + packages.size());
    }

    /** The composed fallback currently installed, or {@code null}. Diagnostic accessor. */
    public static ClassLoader installedFallback() {
        return fallback;
    }

    // ------------------------------------------------------------------
    // Host-state access
    // ------------------------------------------------------------------

    /**
     * Reads {@code ModuleClassLoader.fallbackClassLoader}. The field is private, but it is exactly the
     * state the public setter writes and the only way to compose instead of replace. A failure here is
     * reported to the caller, which refuses the late add.
     */
    private static ClassLoader readFallback(ModuleClassLoader loader) throws ReflectiveOperationException {
        Field field = ModuleClassLoader.class.getDeclaredField("fallbackClassLoader");
        field.setAccessible(true);
        return (ClassLoader) field.get(loader);
    }

    /** Packages declared by the game layer's modules, or {@code null} when the layer is not readable. */
    private static Set<String> gameLayerPackages() {
        try {
            FMLLoader fml = FMLLoader.getCurrentOrNull();
            if (fml == null) {
                return null;
            }
            Set<String> out = new LinkedHashSet<>();
            for (ResolvedModule module : fml.getGameLayer().configuration().modules()) {
                out.addAll(module.reference().descriptor().packages());
            }
            return out;
        } catch (Throwable t) {
            System.out.println("[Forbric] GAME-LAYER-FALLBACK could not read the game ModuleLayer: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Root enumeration (no class is loaded)
    // ------------------------------------------------------------------

    private static void collectClasses(Path root, Set<String> packages, List<String> classEntries)
            throws IOException {
        if (Files.isDirectory(root)) {
            try (Stream<Path> stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    acceptClassEntry(rel, packages, classEntries);
                });
            }
            return;
        }
        try (ZipFile zip = new ZipFile(root.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                acceptClassEntry(entry.getName(), packages, classEntries);
            }
        }
    }

    private static void acceptClassEntry(String path, Set<String> packages, List<String> classEntries) {
        if (!path.endsWith(".class") || path.startsWith("META-INF/")) {
            return;
        }
        int slash = path.lastIndexOf('/');
        if (slash <= 0) {
            return; // default package: nothing for the module layer to shadow
        }
        String simple = path.substring(slash + 1);
        if (simple.equals("module-info.class") || simple.equals("package-info.class")) {
            return;
        }
        packages.add(path.substring(0, slash).replace('/', '.'));
        classEntries.add(path);
    }

    private static String nameOf(ClassLoader loader) {
        if (loader == null) {
            return "<null>";
        }
        String name = loader.getName();
        return name == null || name.isBlank() ? loader.getClass().getName() : name;
    }

    /**
     * The game layer's fallback, composed as host-first, Fabric-roots-second.
     *
     * <p>It never delegates back into the game layer: the Fabric side is reached through
     * {@link FabricModClassLoader#findClassInRoots(String)}, which searches only the Fabric roots and
     * cannot recurse into this loader. This is what makes the composition safe for the class whose
     * defining loader asked the question in the first place.
     */
    static final class GameLayerFallbackClassLoader extends ClassLoader {

        static {
            ClassLoader.registerAsParallelCapable();
        }

        private final ClassLoader hostFallback;
        private final FabricModClassLoader fabric;
        private final java.util.concurrent.atomic.AtomicInteger served = new java.util.concurrent.atomic.AtomicInteger();

        /** How many family-of-class diagnostics a single launch prints before falling silent. */
        private static final int DIAGNOSTIC_LIMIT = 32;

        GameLayerFallbackClassLoader(ClassLoader hostFallback, FabricModClassLoader fabric) {
            super("forbric-game-layer-fallback", hostFallback);
            this.hostFallback = hostFallback;
            this.fabric = fabric;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            try {
                return super.loadClass(name, resolve);
            } catch (ClassNotFoundException hostMiss) {
                Class<?> loaded = fabric.findClassInRoots(name);
                if (resolve) {
                    resolveClass(loaded);
                }
                // Bounded, structural evidence that a game-layer resolution was answered by the
                // Fabric roots: this is the exact seam that used to throw NoClassDefFoundError.
                if (served.incrementAndGet() <= DIAGNOSTIC_LIMIT) {
                    System.out.println("[Forbric] GAME-LAYER-CLASS " + name
                            + " definedBy=" + fabric.description());
                }
                return loaded;
            }
        }

        @Override
        public URL getResource(String name) {
            URL host = hostFallback.getResource(name);
            if (host != null) {
                return host;
            }
            return fabric.findResourceInRoots(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            List<URL> merged = new ArrayList<>();
            Enumeration<URL> host = hostFallback.getResources(name);
            while (host.hasMoreElements()) {
                merged.add(host.nextElement());
            }
            Enumeration<URL> own = fabric.findResourcesInRoots(name);
            while (own.hasMoreElements()) {
                merged.add(own.nextElement());
            }
            return Collections.enumeration(merged);
        }

        @Override
        public String toString() {
            return "forbric-game-layer-fallback{host=" + nameOf(hostFallback)
                    + ", fabric=" + fabric + "}";
        }
    }
}
