package dev.forbric.platform.neoforge.fabric;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Makes launch-classpath library classes that a registered mixin config targets be defined by the
 * game layer's transforming class loader, the way Fabric's Knot does for a Fabric launch.
 *
 * <h2>The hole this closes</h2>
 * FML 11.0.16 loads the game through a {@code ModuleClassLoader} whose {@code loadClass} resolves a
 * class from its own modules only when the class's <i>package</i> is in the loader's
 * {@code packageLookup} (one entry per package declared by a module of the game layer's
 * configuration). Every other package is delegated to the parent/fallback loader, which on this
 * host is the application class loader - the one that defined {@code org.lwjgl.glfw.GLFW},
 * datafixerupper, fastutil, netty and the other launch-classpath libraries. FML's Mixin processor
 * only runs over bytes that pass through the transforming loader, so a Fabric mod's mixin aimed at
 * such a library class is selected and prepared by Mixin but can never apply. (Ixeris's GLFW core
 * mixins, 2026-12-19: {@code probe/evidence/IXERIS-DEADLOCK-2026-12-19.md}.)
 *
 * <h2>The seam used, and why it is generic</h2>
 * The mixin configs that Mixin has registered for the current environment know their targets:
 * {@code org.spongepowered.asm.mixin.transformer.Config.allConfigs} -> {@code IMixinConfig.getTargets()}
 * returns the target-name set built while the config was prepared, which includes the mixins a
 * config plugin supplied (Ixeris's eight GLFW mixins exist only there, not in its JSON). This class
 * reads that set and, when the game-layer loader is asked for a package that its own modules do not
 * declare, asks whether a target class of that package is supplied by the launch class path. If so
 * the package is given a synthetic {@code ModuleClassLoader.ModuleInfo} whose reader serves the
 * application class path in its own order (multi-release aware).
 * {@code ModuleClassLoader.loadClass} then takes its local-module branch, calls
 * {@code maybeTransformClassBytes} - FML's processors, including Mixin - and defines the class in
 * the transforming loader. Mixin can apply the mixins, and their injected handler calls resolve
 * against the same loader that holds the mod's classes and static state.
 *
 * <p>There is no mod name, library name or package name in this class: the only inputs are the
 * registered mixin configs' target sets (Mixin's own data) and whether the application class path
 * supplies that class. A target whose package the game layer already declares is untouched, and a
 * target whose class is not on the launch class path (for example a class of another mod) is
 * untouched as well.
 *
 * <h2>A library unit moves whole, not one package</h2>
 * Injecting only the target's own package splits a library across two loaders. Measured on the
 * first attempt (2026-12-19 02:31): with {@code com.mojang.datafixers.types} moved to the game
 * layer but its sibling {@code com.mojang.datafixers.types.templates} left on the application
 * loader, {@code net.minecraft.util.datafix.schemas.NamespacedSchema.<clinit>} failed with
 * {@code VerifyError: com.mojang.datafixers.types.templates.Const$PrimitiveType is not assignable
 * to com.mojang.datafixers.types.Type} - two distinct {@code Type} classes. Therefore, when a
 * target's package is moved, <b>every package of the launch-classpath jar(s) that provide that
 * package</b> is moved with it, so a library's own classes all come from one loader. Packages the
 * game layer's modules already declare are left alone. Finally, a class requested later from a
 * jar that has been claimed this way is also served locally, so a race between two threads loading
 * different packages of the same library cannot split it either.
 *
 * <h2>Timing</h2>
 * Installation happens from {@link GameLayerBootstrap} when the first Fabric bridge mixin config is
 * selected, i.e. during the first game-layer class load. The package map is a lazy view, so a
 * package is decided at the moment the game layer first asks for one of its classes: by then Mixin
 * has prepared the configs whose targets matter (the target set is re-read whenever the registered
 * configs' target sizes change). {@code org.lwjgl.glfw.GLFW} is already loaded by the application
 * loader before this point because FML's early loading screen creates the window on the main
 * thread; the game layer receives its own, mixed copy, which is exactly what makes Ixeris's
 * dispatcher see the render thread's calls. Nothing in the early window path is changed.
 *
 * <h2>What is reached by reflection, and why</h2>
 * {@code ModuleClassLoader.packageLookup} is a private final {@code Map<String, ModuleInfo>} and
 * {@code ModuleInfo} is a package-private nested class of FML 11.0.16. The map is replaced with a
 * view of the same entries plus lazily injected ones, and a {@code ModuleInfo} is built with its
 * real constructor around a real {@code ModuleReference} whose reader we supply. No host class is
 * modified and no FML bytecode is patched; if the pinned host shape the reflection relies on is not
 * present the installer prints why and leaves the loader exactly as it was.
 */
public final class LaunchClasspathMixinPackages {

    private static final String MODULE_CLASS_LOADER = "net.neoforged.fml.classloading.ModuleClassLoader";
    private static final String MODULE_INFO = MODULE_CLASS_LOADER + "$ModuleInfo";
    private static final String PACKAGE_LOOKUP_FIELD = "packageLookup";
    private static final String MODULE_INFO_CACHE_FIELD = "moduleInfoCache";

    private static final String MIXIN_CONFIG = "org.spongepowered.asm.mixin.transformer.Config";
    private static final String MIXIN_CONFIG_API = "org.spongepowered.asm.mixin.extensibility.IMixinConfig";
    private static final String MIXIN_ENVIRONMENT = "org.spongepowered.asm.mixin.MixinEnvironment";

    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean();

    private LaunchClasspathMixinPackages() {}

    /**
     * Installs the lazy launch-classpath package map into the game-layer loader, once.
     *
     * @param gameLayerLoader the loader that defines game classes (FML's {@code TransformingClassLoader})
     */
    public static void install(ClassLoader gameLayerLoader) {
        if (gameLayerLoader == null) {
            System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH not installed: the game-layer loader is null");
            return;
        }
        if (!ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        try {
            Class<?> moduleClassLoader = Class.forName(MODULE_CLASS_LOADER, false, gameLayerLoader);
            if (!moduleClassLoader.isInstance(gameLayerLoader)) {
                System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH not installed: the game-layer loader "
                        + gameLayerLoader.getClass().getName() + " is not an FML ModuleClassLoader");
                return;
            }
            Field lookupField = moduleClassLoader.getDeclaredField(PACKAGE_LOOKUP_FIELD);
            lookupField.setAccessible(true);
            Object lookup = lookupField.get(gameLayerLoader);
            if (!(lookup instanceof Map)) {
                System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH not installed: " + PACKAGE_LOOKUP_FIELD
                        + " is not a Map (" + lookup + ")");
                return;
            }
            if (lookup instanceof PackageMap) {
                return;
            }
            Field cacheField = moduleClassLoader.getDeclaredField(MODULE_INFO_CACHE_FIELD);
            cacheField.setAccessible(true);
            Object cache = cacheField.get(gameLayerLoader);
            Class<?> moduleInfo = Class.forName(MODULE_INFO, false, gameLayerLoader);
            Constructor<?> moduleInfoConstructor =
                    moduleInfo.getDeclaredConstructor(ClassLoader.class, String.class, ModuleReference.class);
            moduleInfoConstructor.setAccessible(true);

            PackageMap map = new PackageMap((Map<String, Object>) lookup,
                    cache instanceof Map ? (Map<String, Object>) cache : null,
                    gameLayerLoader, moduleInfoConstructor);
            // Build the launch class-path index before the view is installed: opening the jars and
            // resolving the JDK classes that takes must not happen with the view already in charge, or
            // its own class lookups can re-enter the decision (measured: StackOverflowError, r2).
            map.buildLaunchClasspath();
            lookupField.set(gameLayerLoader, map);

            System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH installed: game layer " + gameLayerLoader.getName()
                    + " now decides a launch-classpath package itself when a registered mixin config targets a"
                    + " class in it (FML ModuleClassLoader packageLookup view; Mixin configs are read from "
                    + MIXIN_CONFIG + ".allConfigs)");
        } catch (Throwable t) {
            System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH not installed: " + t.getClass().getName() + ": "
                    + t.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // The packageLookup view
    // ------------------------------------------------------------------

    /**
     * The original map's entries, plus (lazily) one synthetic {@code ModuleInfo} per package of a
     * launch-classpath library unit that a registered mixin config's target belongs to. Reads are
     * lock-free in the steady state; injection happens under this view's monitor.
     */
    private static final class PackageMap extends AbstractMap<String, Object> {

        private final Map<String, Object> original;
        private final Map<String, Object> moduleInfoCache;
        private final ClassLoader loader;
        private final Constructor<?> moduleInfoConstructor;
        private final ConcurrentHashMap<String, Object> injected = new ConcurrentHashMap<>();
        private final Set<LaunchClasspath.Entry> claimed = Collections.newSetFromMap(new IdentityHashMap<>());

        private volatile Targets snapshot;
        private volatile LaunchClasspath launchClasspath;
        private final AtomicBoolean targetWarning = new AtomicBoolean();
        private final AtomicBoolean targetSummary = new AtomicBoolean();
        /** One decision at a time per thread: a class load made while deciding delegates to the parent. */
        private final ThreadLocal<Boolean> deciding = ThreadLocal.withInitial(() -> Boolean.FALSE);

        PackageMap(Map<String, Object> original, Map<String, Object> moduleInfoCache, ClassLoader loader,
                Constructor<?> moduleInfoConstructor) {
            this.original = original;
            this.moduleInfoCache = moduleInfoCache;
            this.loader = loader;
            this.moduleInfoConstructor = moduleInfoConstructor;
        }

        @Override
        public Object get(Object key) {
            Object value = original.get(key);
            if (value != null) {
                return value;
            }
            if (!(key instanceof String)) {
                return null;
            }
            String pkg = (String) key;
            if (pkg.isEmpty()) {
                return null;
            }
            Object existing = injected.get(pkg);
            if (existing != null) {
                return existing;
            }
            return inject(pkg);
        }

        @Override
        public boolean containsKey(Object key) {
            return get(key) != null;
        }

        @Override
        public int size() {
            return original.size() + injected.size();
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            Map<String, Object> merged = new HashMap<>(original);
            merged.putAll(injected);
            return Collections.unmodifiableMap(merged).entrySet();
        }

        /** Decides one package. Returns {@code null} when the parent loader must keep answering it. */
        private synchronized Object inject(String pkg) {
            if (deciding.get()) {
                // A class the decision itself needs (reflection, JDK types used to build the module) is
                // being resolved through this same view. Let the parent loader answer it; the decision
                // continues with the class the parent returns.
                return null;
            }
            deciding.set(Boolean.TRUE);
            try {
                return decide(pkg);
            } finally {
                deciding.set(Boolean.FALSE);
            }
        }

        private Object decide(String pkg) {
            Object existing = injected.get(pkg);
            if (existing != null) {
                return existing;
            }
            Targets targets = targets();
            if (targets == null) {
                return null;
            }
            LaunchClasspath cp = launchClasspath();
            if (cp == null) {
                return null;
            }
            boolean requestedIsTarget = false;
            List<String> names = targets.byPackage.get(pkg);
            if (names != null) {
                for (String name : names) {
                    if (cp.contains(name.replace('.', '/') + ".class")) {
                        requestedIsTarget = true;
                        break;
                    }
                }
            }
            if (!requestedIsTarget && !cp.isClaimedPackage(pkg, claimed)) {
                return null;
            }

            // Claim the library unit of every launch-classpath target currently registered: all packages
            // of the jar(s) that provide a target package move to the game layer together.
            for (Map.Entry<String, List<String>> target : targets.byPackage.entrySet()) {
                String targetPackage = target.getKey();
                boolean onLaunchClassPath = false;
                for (String name : target.getValue()) {
                    if (cp.contains(name.replace('.', '/') + ".class")) {
                        onLaunchClassPath = true;
                        break;
                    }
                }
                if (!onLaunchClassPath) {
                    continue;
                }
                List<LaunchClasspath.Entry> sources = cp.entriesWithPackage(targetPackage);
                if (sources.isEmpty()) {
                    continue;
                }
                Set<String> unit = new LinkedHashSet<>();
                for (LaunchClasspath.Entry source : sources) {
                    claimed.add(source);
                    unit.addAll(source.packages());
                }
                List<String> added = new ArrayList<>();
                for (String q : unit) {
                    if (original.containsKey(q) || injected.containsKey(q)) {
                        continue;
                    }
                    try {
                        Object info = buildModuleInfo(q, cp, targetPackage);
                        injected.put(q, info);
                        added.add(q);
                    } catch (Throwable t) {
                        System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH could not map package " + q + ": "
                                + t.getClass().getName() + ": " + t.getMessage());
                    }
                }
                if (!added.isEmpty()) {
                    System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH target " + target.getValue()
                            + " -> " + loader.getName() + "; library unit sources=" + cp.describe(targetPackage)
                            + "; packages moved to the game layer=" + added);
                }
            }
            return injected.get(pkg);
        }

        private Object buildModuleInfo(String pkg, LaunchClasspath cp, String targetPackage) throws Exception {
            String moduleName = "forbric.launch." + pkg;
            ModuleDescriptor descriptor = ModuleDescriptor.newAutomaticModule(moduleName)
                    .packages(Set.of(pkg))
                    .build();
            URI location = cp.locationForPackage(pkg);
            ModuleReference reference = new PackageModuleReference(descriptor, location, cp);
            Object info = moduleInfoConstructor.newInstance(loader, moduleName, reference);
            if (moduleInfoCache != null) {
                synchronized (moduleInfoCache) {
                    moduleInfoCache.put(moduleName, info);
                }
            }
            return info;
        }

        private LaunchClasspath launchClasspath() {
            LaunchClasspath cp = launchClasspath;
            if (cp == null) {
                synchronized (this) {
                    cp = launchClasspath;
                    if (cp == null) {
                        cp = new LaunchClasspath();
                        launchClasspath = cp;
                    }
                }
            }
            return cp;
        }

        /** Builds the index eagerly; called by {@code install} before the view is put in place. */
        void buildLaunchClasspath() {
            launchClasspath();
        }

        /**
         * The current union of the registered mixin configs' prepared target sets, keyed by target
         * package. The set is rebuilt whenever the registered configs' total target count changes, so a
         * config prepared after the first lookup is seen by the next one.
         */
        private Targets targets() {
            Targets current = snapshot;
            try {
                ClassLoader mixinLoader = loader;
                Class<?> configClass = Class.forName(MIXIN_CONFIG, false, mixinLoader);
                Field allConfigsField = configClass.getDeclaredField("allConfigs");
                allConfigsField.setAccessible(true);
                Object all = allConfigsField.get(null);
                if (!(all instanceof Map)) {
                    return current;
                }
                Class<?> environmentClass = Class.forName(MIXIN_ENVIRONMENT, false, mixinLoader);
                Object environment = environmentClass.getMethod("getCurrentEnvironment").invoke(null);
                if (environment == null) {
                    return current;
                }
                Method getPhase = environmentClass.getMethod("getPhase");
                Object phase = getPhase.invoke(environment);
                Class<?> configApi = Class.forName(MIXIN_CONFIG_API, false, mixinLoader);
                Method getConfig = configClass.getMethod("getConfig");
                Method getEnvironment = configApi.getMethod("getEnvironment");
                Method getTargets = configApi.getMethod("getTargets");

                List<Set<?>> targetSets = new ArrayList<>();
                int revision = 1;
                int configCount = 0;
                int targetCount = 0;
                for (Object wrapper : ((Map<?, ?>) all).values()) {
                    Object config = getConfig.invoke(wrapper);
                    if (config == null) {
                        continue;
                    }
                    Object configEnvironment = getEnvironment.invoke(config);
                    if (configEnvironment == null || getPhase.invoke(configEnvironment) != phase) {
                        continue;
                    }
                    Set<?> targets = (Set<?>) getTargets.invoke(config);
                    targetSets.add(targets);
                    configCount++;
                    targetCount += targets.size();
                    revision = revision * 31 + targets.size() + 7;
                }
                if (current != null && current.revision == revision && current.configCount == configCount) {
                    return current;
                }
                Map<String, List<String>> byPackage = new HashMap<>();
                for (Set<?> targets : targetSets) {
                    for (Object item : targets) {
                        if (!(item instanceof String)) {
                            continue;
                        }
                        String name = (String) item;
                        int dot = name.lastIndexOf('.');
                        if (dot <= 0) {
                            continue;
                        }
                        byPackage.computeIfAbsent(name.substring(0, dot), k -> new ArrayList<>()).add(name);
                    }
                }
                for (List<String> list : byPackage.values()) {
                    Collections.sort(list);
                }
                Targets built = new Targets(revision, configCount, targetCount, byPackage);
                snapshot = built;
                if (targetSummary.compareAndSet(false, true)) {
                    System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH targets: configs=" + configCount
                            + " targetClasses=" + targetCount + " packages=" + byPackage.size()
                            + " (Mixin " + MIXIN_ENVIRONMENT + " phase=" + phase + ")");
                }
                return built;
            } catch (Throwable t) {
                if (targetWarning.compareAndSet(false, true)) {
                    System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH cannot read registered mixin targets from "
                            + MIXIN_CONFIG + ": " + t.getClass().getName() + ": " + t.getMessage());
                }
                return current;
            }
        }
    }

    private static final class Targets {
        final int revision;
        final int configCount;
        final int targetCount;
        final Map<String, List<String>> byPackage;

        Targets(int revision, int configCount, int targetCount, Map<String, List<String>> byPackage) {
            this.revision = revision;
            this.configCount = configCount;
            this.targetCount = targetCount;
            this.byPackage = byPackage;
        }
    }

    // ------------------------------------------------------------------
    // The synthetic modules: one package each, served from the launch class path
    // ------------------------------------------------------------------

    private static final class PackageModuleReference extends ModuleReference {
        private final LaunchPackageReader reader;

        PackageModuleReference(ModuleDescriptor descriptor, URI location, LaunchClasspath cp) {
            super(descriptor, location);
            this.reader = new LaunchPackageReader(cp);
        }

        @Override
        public ModuleReader open() {
            return reader;
        }
    }

    private static final class LaunchPackageReader implements ModuleReader {
        private final LaunchClasspath cp;

        LaunchPackageReader(LaunchClasspath cp) {
            this.cp = cp;
        }

        @Override
        public Optional<InputStream> open(String name) throws IOException {
            return Optional.ofNullable(cp.open(name));
        }

        @Override
        public Optional<URI> find(String name) throws IOException {
            return Optional.ofNullable(cp.find(name));
        }

        @Override
        public Stream<String> list() throws IOException {
            return cp.list();
        }

        @Override
        public void close() {
            // The jars belong to the launch class path for the life of the JVM; do not close them here.
        }
    }

    /**
     * The application class path, in the order the application class loader searches it. A jar is
     * opened with the running feature version so {@code getEntry} resolves a multi-release jar's
     * versioned entry exactly as the application loader would.
     */
    private static final class LaunchClasspath {

        private static final class Entry {
            final JarFile jar;
            final Path directory;
            final URI uri;
            private Set<String> packages;

            Entry(JarFile jar, Path directory, URI uri) {
                this.jar = jar;
                this.directory = directory;
                this.uri = uri;
            }

            /** Packages that hold at least one class in this class-path entry. */
            synchronized Set<String> packages() {
                if (packages != null) {
                    return packages;
                }
                Set<String> out = new LinkedHashSet<>();
                if (jar != null) {
                    Enumeration<JarEntry> enumeration = jar.entries();
                    while (enumeration.hasMoreElements()) {
                        JarEntry jarEntry = enumeration.nextElement();
                        if (jarEntry.isDirectory()) {
                            continue;
                        }
                        String name = jarEntry.getName();
                        if (!name.endsWith(".class") || name.startsWith("META-INF/") || name.startsWith("module-info")) {
                            continue;
                        }
                        int slash = name.lastIndexOf('/');
                        if (slash > 0) {
                            out.add(name.substring(0, slash).replace('/', '.'));
                        }
                    }
                } else {
                    try (Stream<Path> stream = Files.walk(directory)) {
                        stream.filter(Files::isRegularFile).forEach(p -> {
                            String name = directory.relativize(p).toString().replace('\\', '/');
                            if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                                return;
                            }
                            int slash = name.lastIndexOf('/');
                            if (slash > 0) {
                                out.add(name.substring(0, slash).replace('/', '.'));
                            }
                        });
                    } catch (IOException ignored) {
                        // Same policy as lookup(): skip what cannot be read.
                    }
                }
                packages = out;
                return packages;
            }
        }

        private final List<Entry> entries = new ArrayList<>();

        LaunchClasspath() {
            String classPath = System.getProperty("java.class.path", "");
            for (String item : classPath.split(Pattern.quote(File.pathSeparator))) {
                if (item.isEmpty()) {
                    continue;
                }
                try {
                    Path path = Paths.get(item);
                    if (Files.isDirectory(path)) {
                        entries.add(new Entry(null, path, path.toUri()));
                    } else if (Files.isRegularFile(path)) {
                        JarFile jar = new JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.version());
                        entries.add(new Entry(jar, null, path.toUri()));
                    }
                } catch (Throwable t) {
                    // An unreadable class-path entry is ignored, exactly as the application loader ignores it.
                }
            }
            System.out.println("[Forbric] MIXIN-LAUNCH-CLASSPATH launch class path indexed: entries="
                    + entries.size());
        }

        /** Returns {Entry, ZipEntry-or-Path} for the first class-path entry supplying {@code name}. */
        private Object[] lookup(String name) {
            for (Entry entry : entries) {
                if (entry.jar != null) {
                    ZipEntry jarEntry = entry.jar.getEntry(name);
                    if (jarEntry != null && !jarEntry.isDirectory()) {
                        return new Object[] {entry, jarEntry};
                    }
                } else {
                    Path file = entry.directory.resolve(name);
                    if (Files.isRegularFile(file)) {
                        return new Object[] {entry, file};
                    }
                }
            }
            return null;
        }

        boolean contains(String name) {
            return lookup(name) != null;
        }

        URI location(String name) {
            Object[] found = lookup(name);
            return found == null ? null : ((Entry) found[0]).uri;
        }

        List<Entry> entriesWithPackage(String pkg) {
            List<Entry> out = new ArrayList<>();
            for (Entry entry : entries) {
                if (entry.packages().contains(pkg)) {
                    out.add(entry);
                }
            }
            return out;
        }

        boolean isClaimedPackage(String pkg, Set<Entry> claimed) {
            if (claimed.isEmpty()) {
                return false;
            }
            for (Entry entry : claimed) {
                if (entry.packages().contains(pkg)) {
                    return true;
                }
            }
            return false;
        }

        URI locationForPackage(String pkg) {
            for (Entry entry : entries) {
                if (entry.packages().contains(pkg)) {
                    return entry.uri;
                }
            }
            return null;
        }

        URI find(String name) {
            Object[] found = lookup(name);
            if (found == null) {
                return null;
            }
            Entry entry = (Entry) found[0];
            if (entry.jar != null) {
                String entryName = ((ZipEntry) found[1]).getName();
                return URI.create("jar:" + entry.uri.toASCIIString() + "!/" + entryName);
            }
            return ((Path) found[1]).toUri();
        }

        InputStream open(String name) throws IOException {
            Object[] found = lookup(name);
            if (found == null) {
                return null;
            }
            Entry entry = (Entry) found[0];
            if (entry.jar != null) {
                return entry.jar.getInputStream((ZipEntry) found[1]);
            }
            return Files.newInputStream((Path) found[1]);
        }

        Stream<String> list() {
            List<String> names = new ArrayList<>();
            for (Entry entry : entries) {
                if (entry.jar != null) {
                    Enumeration<JarEntry> enumeration = entry.jar.entries();
                    while (enumeration.hasMoreElements()) {
                        JarEntry jarEntry = enumeration.nextElement();
                        if (!jarEntry.isDirectory()) {
                            names.add(jarEntry.getName());
                        }
                    }
                } else {
                    try (Stream<Path> stream = Files.walk(entry.directory)) {
                        stream.filter(Files::isRegularFile).forEach(p ->
                                names.add(entry.directory.relativize(p).toString().replace('\\', '/')));
                    } catch (IOException ignored) {
                        // Same policy as lookup(): skip what cannot be read.
                    }
                }
            }
            return names.stream();
        }

        /** File names of the class-path entries that carry classes in {@code pkg}; for the evidence line. */
        List<String> describe(String pkg) {
            Set<String> out = new LinkedHashSet<>();
            for (Entry entry : entries) {
                if (entry.packages().contains(pkg)) {
                    Path fileName = Paths.get(entry.uri).getFileName();
                    out.add(fileName == null ? entry.uri.toString() : fileName.toString());
                }
            }
            return new ArrayList<>(out);
        }
    }
}
