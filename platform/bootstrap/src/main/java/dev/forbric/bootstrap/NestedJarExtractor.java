package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarcontents.JarResource;

/**
 * Finds and extracts the nested jars ("jar-in-jar") of a Fabric mod jar.
 *
 * <h2>Why extraction is necessary here as well as in the runtime</h2>
 * {@code JarContents} can address an entry <em>inside</em> a jar
 * ({@code get("META-INF/jars/x.jar")}), but {@link net.neoforged.fml.loading.moddiscovery.ModFile}
 * derives the JPMS module name and version from {@code contents.getPrimaryPath()}
 * ({@code JarModuleInfo.from} -&gt; {@code ModuleDescriptorFactory.computeNameAndVersion}), and a
 * {@code JarContents} that delegates to another {@code JarContents} is exactly the shape FML
 * refuses to see nested inside itself for module derivation. Extracting each nested jar to a real
 * file on disk is therefore what makes it possible for a nested jar to become its own FML
 * {@code ModFile} with its own {@code META-INF/neoforge.mods.toml}, its own module, and its own
 * {@code [[mixins]]} - which is the whole point of this workstream.
 *
 * <h2>The cache layout is deliberately identical to the runtime's</h2>
 * {@code dev.forbric.platform.neoforge.fabric.FabricModDiscovery} already extracts nested jars to
 * {@code <gameDir>/forbric-fabric-jij/<sha256>/<original-file-name>} and reuses an existing file
 * when its size matches. This class mirrors that scheme byte for byte rather than inventing a
 * second one, so that:
 * <ul>
 *   <li>the two extractors agree on the same path, and whichever runs first wins - the second one
 *       observes the file as already present and does no work;</li>
 *   <li>a nested jar that appears in two different parent jars (or twice in the same parent) is
 *       extracted once, so it cannot end up as two distinct module roots;</li>
 *   <li>the Fabric compatibility runtime's class loader roots and the game layer's modules point at
 *       the same file, so a class is never defined twice from two copies.</li>
 * </ul>
 * The runtime's layout, which this class reproduces: SHA-256 of the nested jar's <em>bytes</em>
 * (not of the entry name), unchanged original file name, name sanitised to
 * {@code [A-Za-z0-9._+-]} with everything else replaced by {@code _}.
 */
final class NestedJarExtractor {

    /**
     * Recognised nested jar locations. Fabric's convention is {@code META-INF/jars/}; the
     * Forge/NeoForge convention {@code META-INF/jarjar/} is accepted too because jars in the wild
     * mix the two layouts, and recognising the extra prefix costs nothing. Same list as
     * {@code FabricModDiscovery.NESTED_JAR_PREFIXES}.
     */
    static final List<String> NESTED_JAR_PREFIXES = List.of("META-INF/jars/", "META-INF/jarjar/");

    /** Recursion depth limit; mirrors {@code FabricModDiscovery.DEFAULT_MAX_NESTING_DEPTH}. */
    static final int DEFAULT_MAX_DEPTH = 4;

    /** Cache directory name under the game directory; mirrors the runtime's choice. */
    static final String CACHE_DIRECTORY_NAME = "forbric-fabric-jij";

    private NestedJarExtractor() {}

    /**
     * {@return the nested jar entries of {@code jar}, in a deterministic order}
     *
     * <p>Ordering matters: the order in which nested mods are discovered is the order in which
     * they are registered with FML, and therefore the order in which their mixin configurations
     * are added to Mixin. Sorting by entry name keeps two runs on the same jar identical.
     */
    static List<String> listNestedJarEntries(JarContents jar) {
        List<String> found = new ArrayList<>();
        for (String prefix : NESTED_JAR_PREFIXES) {
            jar.visitContent(prefix, (relativePath, resource) -> {
                if (isNestedJarEntry(relativePath)) {
                    found.add(relativePath);
                }
            });
        }
        found.sort(String::compareTo);
        return found;
    }

    static boolean isNestedJarEntry(String entryName) {
        String upper = entryName.toUpperCase(Locale.ROOT);
        if (!upper.endsWith(".JAR")) {
            return false;
        }
        for (String prefix : NESTED_JAR_PREFIXES) {
            if (entryName.startsWith(prefix) && entryName.length() > prefix.length()) {
                // Entries directly under the prefix only: "META-INF/jars/sub/x.jar" is not a
                // convention Fabric or NeoForge define, and treating it as one would be a guess.
                return entryName.indexOf('/', prefix.length()) < 0;
            }
        }
        return false;
    }

    /**
     * Extracts one nested jar into the content-addressed cache.
     *
     * @param cacheDirectory {@code <gameDir>/forbric-fabric-jij}
     * @param bytes          the nested jar's bytes, as read from the parent's {@link JarContents}
     * @param entryName      the entry name inside the parent, used only for the file name
     * @return the path of the extracted jar (possibly one that already existed)
     */
    static Path extract(Path cacheDirectory, byte[] bytes, String entryName) throws IOException {
        String hash = sha256Hex(bytes);
        String rawName = entryName.substring(entryName.lastIndexOf('/') + 1);
        String safeName = sanitizeFileName(rawName);
        Path dir = cacheDirectory.resolve(hash);
        Path target = dir.resolve(safeName);

        if (Files.isRegularFile(target) && (Files.size(target) == bytes.length
                || Files.isRegularFile(target.resolveSibling(target.getFileName() + ".forbric-patched")))) {
            return target;
        }
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, safeName + ".", ".part");
        try {
            Files.write(temp, bytes, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        return target;
    }

    /*
     * There is deliberately no "apply the overlay to the extracted jar in place" method here.
     *
     * The extracted jar is opened by {@code FabricModFileReader.prepareNestedJars} through
     * {@code JarContents.ofPath(extracted)} BEFORE the jar is converted, and FML's implementation
     * of that method (JarFileContents) keeps a java.util.jar.JarFile open for the whole life of
     * the conversion (and beyond: it is the jar the ModFile was built from). On Windows a file
     * with a live JarFile cannot be replaced, so a temp-file + Files.move rewrite of the
     * extracted jar always fails with a sharing violation in the same JVM that is doing the
     * convert. Linux would let the move succeed, which is why the old in-place pass could never
     * be right on both: the only overlay that reaches the class bytes is a separately named
     * patched copy ({@link #copyWithOverlay}) used as the module's primary path. Measured
     * 2026-12-19: 168 "could not apply overlay" warnings per launch, every single one caused by
     * our own JarFileContents handle, while the copy built immediately afterwards succeeded for
     * 149 distinct nested jars.
     */

    /**
     * Copies {@code source} to {@code destination}, replacing entries with the overlay's files.
     *
     * <p>FML derives a module's class source from {@code JarContents.getPrimaryPath()}, so an overlay
     * held in a {@code CompositeJarContents} never reaches the class bytes (measured). Giving the
     * module a primary path whose bytes already contain the overlay is what makes the rewrite real.
     * A copy is used rather than an in-place rewrite because the extracted jar is already open and
     * cannot be replaced on Windows. Every conversion must give its copy a destination of its own:
     * the same content-addressed nested jar can be reached from several parent mods, and the first
     * conversion's copy is itself opened by FML and cannot be replaced afterwards either.
     *
     * @return true when the destination was written
     */
    static boolean copyWithOverlay(Path source, Path overlayDir, Path destination) {
        return copyWithOverlay(source, overlayDir, destination, java.util.Set.of());
    }

    /**
     * As {@link #copyWithOverlay(Path, Path, Path)}, but also removes {@code masked} entries.
     *
     * <h2>Why the mask must be applied to the primary copy, not only to the composite</h2>
     * The composite's {@code PathFilter} hides a masked class from a delegate, but FML derives a
     * nested module's class source from the <b>primary path's bytes</b> (that is why this copy exists
     * at all). Measured 2026-12-05 on the polymania pack: a nested {@code map-canvas-api} was masked
     * by {@link SplitPackagePlan} because its parent {@code polyfactory} owns
     * {@code eu.pb4.mapcanvas.*}; the composite filter was in place, yet the layer still had
     * <pre>
     * SplitPackageCheck: split-package-collision package=eu.pb4.mapcanvas.impl
     *   modules=[map_canvas_api, polyfactory]
     * </pre>
     * followed by
     * <pre>
     * ResolutionException: Modules polyfactory and map_canvas_api export package
     *   eu.pb4.mapcanvas.impl to module fabric_screen_api_v1
     * </pre>
     * The masked classes were still in the {@code .forbric.jar} primary, so the module exported them
     * anyway. Removing them from the copy is the only place where "this module does not own this
     * package" becomes true for FML's own descriptor derivation. The owning module serves every
     * removed class from its overlay, so nothing is dropped from the layer.
     */
    static boolean copyWithOverlay(Path source, Path overlayDir, Path destination,
            java.util.Set<String> masked) {
        try {
            if (source == null || overlayDir == null || destination == null
                    || !Files.isRegularFile(source) || !Files.isDirectory(overlayDir)) {
                return false;
            }
    
                // The copy is rebuilt from the ORIGINAL jar plus the CURRENT overlay on every run, but a destination
        // left over from a previous run can still carry entries the overlay no longer contains - measured
        // 2026-11-21: 208 `*.jar.forbric.jar` files still held `forbric/bridge/ConfigBridge.class` from the run
        // before the bridge was renamed per mod, and the module layer then reported a split package that no
        // current code path could produce. Deleting first makes the copy a function of its inputs only.
        try {
            Files.deleteIfExists(destination);
        } catch (IOException ignored) {
            // If it cannot be deleted the write below still replaces the file, so this is not fatal.
        }
        // The SAME extracted nested jar can be reached from several top-level mods (content-addressed
        // extraction, and a library re-shipped by many parents). Each parent computes its own
        // SplitPackagePlan, and a package may collide in one parent's tree but not in another's. The
        // caller therefore gives every conversion its OWN destination copy (named after its overlay),
        // because the first copy is opened by FML and can never be replaced on Windows. Which copy
        // becomes the single module is decided by version/mask preference in
        // FabricNestedJarLocator; this method only has to make its caller's mask real for its own copy.
        java.util.Set<String> effectiveMask = new java.util.LinkedHashSet<>();
        if (masked != null) {
            effectiveMask.addAll(masked);
        }
java.util.Map<String, byte[]> replacements = new java.util.LinkedHashMap<>();
            try (var walk = Files.walk(overlayDir)) {
                walk.filter(Files::isRegularFile).forEach(path -> {
                    String relative = overlayDir.relativize(path).toString().replace('\\', '/');
                    try {
                        replacements.put(relative, Files.readAllBytes(path));
                    } catch (IOException ignored) {
                        // A file we cannot read stays as it is in the copy.
                    }
                });
            }
            if (replacements.isEmpty()) {
                return false;
            }
            Path temp = Files.createTempFile(destination.getParent(), "forbric-patched-", ".jar");
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(source.toFile());
                    var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(temp))) {
                var entries = zip.entries();
                java.util.Set<String> written = new java.util.HashSet<>();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    if (entry.isDirectory()) {
                        continue;
                    }
                    if (!effectiveMask.isEmpty() && effectiveMask.contains(entry.getName())) {
                        // The owning module serves this path from its overlay. Leaving it here would make
                        // the nested module's descriptor export the package a second time.
                        continue;
                    }
                    byte[] data = replacements.get(entry.getName());
                    if (data == null) {
                        try (var in = zip.getInputStream(entry)) {
                            data = in.readAllBytes();
                        }
                    }
                    out.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                    out.write(data);
                    out.closeEntry();
                    written.add(entry.getName());
                }
                for (var extra : replacements.entrySet()) {
                    if (written.contains(extra.getKey())) {
                        continue;
                    }
                    if (!effectiveMask.isEmpty() && effectiveMask.contains(extra.getKey())) {
                        continue;
                    }
                    out.putNextEntry(new java.util.zip.ZipEntry(extra.getKey()));
                    out.write(extra.getValue());
                    out.closeEntry();
                }
            }
            Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Throwable t) {
            Trace.warn("nested-overlay: could not build patched copy of " + source + " (" + t + ")");
            return false;
        }
    }

    /** Reads a nested entry's bytes. Returns {@code null} if the entry cannot be opened. */
    static byte[] readEntry(JarContents jar, String entry) throws IOException {
        JarResource resource = jar.get(entry);
        if (resource == null) {
            return null;
        }
        return resource.readAllBytes();
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM lacks SHA-256", e);
        }
    }

    /** Keeps only characters that are safe in a file name; mirrors the runtime's sanitiser. */
    static String sanitizeFileName(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' || c == '+';
            out.append(safe ? c : '_');
        }
        String result = out.toString();
        return result.isEmpty() ? "nested.jar" : result;
    }
}
