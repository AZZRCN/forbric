package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

/**
 * Reads the <b>NeoForge-patched</b> Minecraft class files the game is about to load, at discovery
 * time.
 *
 * <p>Same source as the access-widener translator ({@link GameClassSources}), so "which Minecraft"
 * cannot differ between the two. The archive is opened once and kept open for the life of the
 * process: the repair reads a handful of classes per candidate, and re-opening a 37 MB jar per class
 * would turn a per-mod cost into a per-class one.
 */
final class GameClassNodes {

    private static ZipFile openZip;
    private static Path openPath;

    private GameClassNodes() {}

    /**
     * @return the class, or {@code null} when the game's class files do not contain it -- never a
     *         fabricated empty node, because an absent class and an empty class must not look alike
     */
    static ClassNode read(GameClassSources.Source source, String binaryName) {
        if (source == null || binaryName == null || binaryName.isEmpty()) {
            return null;
        }
        String resource = binaryName.replace('.', '/') + ".class";
        byte[] bytes = readBytes(source, resource);
        if (bytes == null) {
            return null;
        }
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static synchronized byte[] readBytes(GameClassSources.Source source, String resource) {
        Path path = source.path();
        try {
            if (Files.isDirectory(path)) {
                Path file = path.resolve(resource);
                return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            }
            if (openZip == null || !path.equals(openPath)) {
                if (openZip != null) {
                    openZip.close();
                }
                openZip = new ZipFile(path.toFile());
                openPath = path;
            }
            ZipEntry entry = openZip.getEntry(resource);
            if (entry == null) {
                return null;
            }
            try (InputStream in = openZip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            Trace.warn("mixin-repair: could not read " + resource + " from " + path + " (" + e + ")");
            return null;
        }
    }
}
