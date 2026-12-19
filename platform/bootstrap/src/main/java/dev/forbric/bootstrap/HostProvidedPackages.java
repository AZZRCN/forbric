package dev.forbric.bootstrap;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Packages the HOST already provides through its own module layer.
 *
 * <h2>Why this exists</h2>
 * NeoForge ships some libraries inside its own jar as {@code META-INF/jarjar/*.jar}; FML extracts each of
 * those to {@code <gameDir>/.cache/jij/<sha>/} and turns it into a named module of the game layer. A Fabric
 * mod may bundle the FABRIC build of the same library (Fabric has no host-provided copy), and then two modules
 * export the same package:
 *
 * <pre>
 * java.lang.module.ResolutionException: Modules mixinextras.neoforge and mixinextras
 *   export package com.llamalad7.mixinextras.transformer to module transition
 * </pre>
 *
 * <p>Measured 2026-11-20 on Fresh &amp; Smooth: `neoforge-26.2.0.88-universal.jar` carries
 * `META-INF/jarjar/mixinextras-neoforge-0.5.4.jar`, and the pack also ships `mixinextras-fabric-0.5.4.jar`
 * which Forbric claims as an ordinary Fabric mod.
 *
 * <h2>What this class answers, and what it deliberately does not</h2>
 * It answers "which packages does the host already own" from the host jar's own contents - no mod id, no
 * name list. It does NOT decide what to do about a mod that overlaps: that decision belongs to
 * {@code SplitPackagePlan} and {@code FabricModFileReader}, which mask a mod's classes only when EVERY package
 * that mod provides is already host-owned (a partially overlapping library would lose classes).
 */
final class HostProvidedPackages {

    private static final AtomicBoolean BUILT = new AtomicBoolean();

    private static volatile Set<String> packages;

    /**
     * Packages provided by the FML LOADER jar itself (`net.neoforged.fml.*` and friends).
     *
     * <p>These are the one host namespace a mod is allowed to shadow: `forgeconfigapiport` is a Fabric mod that
     * EMULATES the NeoForge config API, and on Fabric it uses that emulation. Masking these out of it bound its
     * calls to the real loader class and produced `NoSuchMethodError` on the pre-26.2 `registerConfig`
     * signature. Packages from the NeoForge MODULE, by contrast, must stay masked or the module layer reports a
     * split package (`forgeconfigapiport` and `neoforge` both exporting `net.neoforged.neoforge.client.gui`).
     * Measured 2026-11-21, both halves.
     *
     * <p>Identified by CONTENT - a jar that declares `net/neoforged/fml/loading/FMLLoader.class` - so no file
     * name and no mod name is involved.
     */
    private static volatile Set<String> loaderPackages;

    /** Whether the FML loader jar provides this package; those are not masked out of a mod that ships them. */
    static boolean isLoaderPackage(String packageName) {
        if (loaderPackages == null) {
            synchronized (HostProvidedPackages.class) {
                if (loaderPackages == null) {
                    loaderPackages = buildLoaderPackages();
                }
            }
        }

        return loaderPackages.contains(packageName);
    }

    private static Set<String> buildLoaderPackages() {
        Set<String> out = new HashSet<>();
        String classPath = System.getProperty("java.class.path", "");

        for (String part : classPath.split(java.io.File.pathSeparator)) {
            if (part.isBlank() || !part.endsWith(".jar")) {
                continue;
            }
            java.nio.file.Path path = Path.of(part);

            if (!java.nio.file.Files.isRegularFile(path)) {
                continue;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                if (zip.getEntry("net/neoforged/fml/loading/FMLLoader.class") == null) {
                    continue;
                }
                var entries = zip.entries();

                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();

                    if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                        continue;
                    }
                    int slash = name.lastIndexOf('/');

                    if (slash > 0) {
                        out.add(name.substring(0, slash).replace('/', '.'));
                    }
                }
            } catch (Throwable t) {
                // A jar that cannot be opened contributes nothing.
            }
        }

        Trace.info("HOST-PACKAGES loader-owned packages=" + out.size()
                + " (these are NOT masked out of a mod that ships them)");
        return out;
    }

    /** Packages (dotted) already exported by a mod module claimed earlier in this launch. */
    private static final Set<String> MOD_EXPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Packages an earlier-claimed mod already exports, and the registration of this mod's own.
     *
     * <p>Two DIFFERENT Fabric mods can bundle the same library package. Fabric does not care - it has no module
     * layer - but JPMS gives one package one exporter, so the layer refuses:
     *
     * <pre>
     * java.lang.module.ResolutionException: Modules flashback and axiom export package
     *   org.lwjgl.util.nfd to module org_jetbrains_kotlinx_atomicfu_jvm
     * </pre>
     *
     * <p>Measured 2026-11-20 on Vanilla Perfected. The winner is decided by CLAIM ORDER, not by mod name: the
     * first mod to claim a package keeps it, and every later mod has that package masked. That is a property of
     * the discovery sequence, reproducible for a given pack and independent of who wrote which mod.
     */
    static boolean claimExportedPackage(String packageName) {
        return MOD_EXPORTED.add(packageName);
    }

    static boolean alreadyExported(String packageName) {
        return MOD_EXPORTED.contains(packageName);
    }

    private HostProvidedPackages() {
    }

    /** Host-owned packages (dotted), or an empty set when the host jar cannot be read. Never {@code null}. */
    static Set<String> get() {
        if (BUILT.compareAndSet(false, true)) {
            Set<String> built;

            try {
                built = build();
            } catch (Throwable t) {
                Trace.warn("HOST-PACKAGES unavailable (" + t + ") - a mod that bundles a host library will still"
                        + " collide in the module layer");
                built = Set.of();
            }

            packages = built;
            Trace.info("HOST-PACKAGES " + built.size() + " package(s) are already provided by the host jar's"
                    + " META-INF/jarjar modules; hostJars=" + locateHostJars().size()
                    + " classpathEntries=" + System.getProperty("java.class.path", "").split(java.io.File.pathSeparator).length
                    + " classpathLength=" + System.getProperty("java.class.path", "").length());
        }

        return packages;
    }

    private static Set<String> build() throws Exception {
        Set<String> out = new HashSet<>();

        collectClasspathPackages(out);

        for (Path host : locateHostJars()) {
            try (ZipFile zip = new ZipFile(host.toFile())) {
                var entries = zip.entries();

                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();

                    if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                        continue;
                    }
                    int slash = name.lastIndexOf('/');

                    if (slash > 0) {
                        // The host jar's OWN packages count too: the NeoForge universal jar is itself a module
                        // named `neoforge`, and measured 2026-11-20 a Fabric mod bundling
                        // net.neoforged.neoforge.client.gui collided with it directly
                        // ("Modules forgeconfigapiport and neoforge export package
                        // net.neoforged.neoforge.client.gui").
                        out.add(name.substring(0, slash).replace('/', '.'));
                    }
                }

                // ... and every library it embeds, because FML turns each META-INF/jarjar/*.jar into a module.
                entries = zip.entries();

                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();

                    if (!name.startsWith("META-INF/jarjar/") || !name.endsWith(".jar")) {
                        continue;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        collectPackages(in.readAllBytes(), out);
                    }
                }
            }
        }

        return out;
    }

    /** Packages of the class files inside one embedded jar. */
    private static void collectPackages(byte[] jarBytes, Set<String> out) throws Exception {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry entry;

            while ((entry = in.getNextEntry()) != null) {
                String name = entry.getName();

                if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                int slash = name.lastIndexOf('/');

                if (slash > 0) {
                    out.add(name.substring(0, slash).replace('/', '.'));
                }
            }
        }
    }

    /**
     * Every jar on the launch class path that carries {@code META-INF/jarjar/}, i.e. that FML turns into host
     * modules - plus the NeoForge universal jar itself, which is a module named {@code neoforge}.
     *
     * <p>Found by CONTENT, not by file name: the matrix runner, the acceptance harness and a user's launcher
     * name and place these jars differently, and a name-based lookup measured zero hits on the matrix launch
     * (HOST-PACKAGES 0) - which would have made this whole rule silently inert.
     */
    /**
     * Packages of every jar on the launch class path.
     *
     * <p>This is the {@code app} class loader's own view, and it is a host owner source in its own right: a mod
     * that bundles a class whose package the class path already defines produces
     * {@code LinkageError: loader constraint violation}. Measured 2026-11-21 on Vanilla Perfected, at the first
     * frame that ran after a mixin plugin stopped aborting:
     *
     * <pre>
     * LinkageError: loader constraint violation: when resolving method
     *   'org.slf4j.Logger com.mojang.logging.LogUtils.getLogger()'
     *   ... of the current class, net/minecraft/DetectedVersion
     * </pre>
     *
     * <p>{@code com.mojang.logging} comes from {@code logging-<ver>.jar} on the class path - it is NOT inside the
     * NeoForge universal jar nor any of its {@code META-INF/jarjar} children, so the earlier host scan could not
     * see it and the mod's copy stayed unmasked.
     *
     * <p>Only entry NAMES are read, never contents: the whole 161-jar class path costs one pass over the zip
     * central directories, which is why this can run at claim time.
     */
    private static void collectClasspathPackages(Set<String> out) {
        String classPath = System.getProperty("java.class.path", "");

        for (String part : classPath.split(java.io.File.pathSeparator)) {
            if (part.isBlank()) {
                continue;
            }
            Path path = Path.of(part);

            if (!java.nio.file.Files.isRegularFile(path) || !path.getFileName().toString().endsWith(".jar")) {
                continue;
            }
            try (ZipFile zip = new ZipFile(path.toFile())) {
                var entries = zip.entries();

                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();

                    if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                        continue;
                    }
                    int slash = name.lastIndexOf('/');

                    if (slash > 0) {
                        out.add(name.substring(0, slash).replace('/', '.'));
                    }
                }
            } catch (Throwable t) {
                // A jar that cannot be opened contributes nothing; the total is reported by the caller.
            }
        }
    }

    private static Set<String> buildFallbackUnused() {
        return Set.of();
    }

    private static java.util.List<Path> locateHostJars() {
        java.util.List<Path> out = new java.util.ArrayList<>();
        String classPath = System.getProperty("java.class.path", "");

        for (String part : classPath.split(java.io.File.pathSeparator)) {
            if (part.isBlank()) {
                continue;
            }
            Path path = Path.of(part);

            if (java.nio.file.Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")
                    && carriesJarJar(path)) {
                out.add(path);
            }
        }

        // The NeoForge jar is NOT on the class path in a production launch: the vanilla client jar is, and FML
        // loads the NeoForge-patched jar as a mod file. Measured 2026-11-20: 161 class-path entries, 0 host jars.
        // So it is derived from the one path that IS known at this point - the patched Minecraft jar resolved by
        // GameClassSources - by walking up to the `libraries` root and globbing the NeoForge artifact.
        try {
            var source = GameClassSources.resolve();

            if (source != null) {
                Path dir = source.path().toAbsolutePath().getParent();

                while (dir != null && !"libraries".equals(dir.getFileName() == null ? "" : dir.getFileName().toString())) {
                    dir = dir.getParent();
                }
                if (dir != null) {
                    Path neoforgeRoot = dir.resolve("net").resolve("neoforged").resolve("neoforge");

                    if (java.nio.file.Files.isDirectory(neoforgeRoot)) {
                        try (var versions = java.nio.file.Files.list(neoforgeRoot)) {
                            for (Path version : (Iterable<Path>) versions.sorted()::iterator) {
                                if (!java.nio.file.Files.isDirectory(version)) {
                                    continue;
                                }
                                try (var files = java.nio.file.Files.list(version)) {
                                    for (Path jar : (Iterable<Path>) files::iterator) {
                                        String name = jar.getFileName().toString();

                                        if (name.startsWith("neoforge-") && name.endsWith("-universal.jar")) {
                                            out.add(jar);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Trace.warn("HOST-PACKAGES could not derive the NeoForge jar from the game source (" + t + ")");
        }

        return out;
    }

    private static boolean carriesJarJar(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();

            while (entries.hasMoreElements()) {
                if (entries.nextElement().getName().startsWith("META-INF/jarjar/")) {
                    return true;
                }
            }
        } catch (Throwable t) {
            // not readable as a zip: not a host jar
        }

        return false;
    }
}
