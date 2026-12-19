package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.jar.Manifest;
import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.fml.jarcontents.JarResource;
import net.neoforged.fml.jarcontents.JarResourceVisitor;

/**
 * A hand-written overlay {@link JarContents}: {@code overlay} shadows {@code base}.
 *
 * <h2>READ THIS BEFORE USING IT</h2>
 * This class exists <strong>only as a negative control for the decisive experiment</strong>.
 * It is <em>not</em> the production path and it makes the game fail to start.
 *
 * <p>FML 11.0.16's {@code FMLLoader.getBasePaths(JarContents, boolean)} is an exhaustive
 * type switch over the four concrete {@code JarContents} implementations FML itself can create:
 *
 * <pre>
 * switch (contents) {
 *     case CompositeJarContents c -&gt; { ...recurse into c.getDelegates()... }
 *     case EmptyJarContents ignored -&gt; {}
 *     case FolderJarContents f -&gt; result.add(f.getPrimaryPath());
 *     case JarFileContents j -&gt; result.add(j.getPrimaryPath());
 *     default -&gt; throw new IllegalStateException("Don't know how to handle " + contents);
 * }
 * </pre>
 *
 * <p>It is called unconditionally on every game-content mod file from
 * {@code FMLLoader.buildTransformingLoader} -&gt; {@code maskContentAlreadyOnClasspath}.
 * An instance of this class therefore always lands in the {@code default} arm and aborts
 * the launch with {@code IllegalStateException: Don't know how to handle ...}.
 *
 * <p>Confirm this by running with {@code -Dforbric.bootstrap.overlay=custom}. The supported
 * shape is {@code new CompositeJarContents(List.of(base, overlay))}, which the switch
 * recognises and recurses through.
 */
final class OverlayJarContents implements JarContents {
    private final JarContents base;
    private final JarContents overlay;

    OverlayJarContents(JarContents base, JarContents overlay) {
        this.base = base;
        this.overlay = overlay;
    }

    @Override
    public Optional<String> getChecksum() {
        // A synthesised overlay is not content-addressable any more, so no cache key.
        return Optional.empty();
    }

    @Override
    public Path getPrimaryPath() {
        return base.getPrimaryPath();
    }

    @Override
    public Collection<Path> getContentRoots() {
        var roots = new ArrayList<Path>();
        roots.add(base.getPrimaryPath());
        roots.addAll(overlay.getContentRoots());
        return List.copyOf(roots);
    }

    @Override
    public JarResource get(String relativePath) {
        var resource = overlay.get(relativePath);
        return resource != null ? resource : base.get(relativePath);
    }

    @Override
    public Optional<URI> findFile(String relativePath) {
        var uri = overlay.findFile(relativePath);
        return uri.isPresent() ? uri : base.findFile(relativePath);
    }

    @Override
    public InputStream openFile(String relativePath) throws IOException {
        var stream = overlay.openFile(relativePath);
        return stream != null ? stream : base.openFile(relativePath);
    }

    @Override
    public boolean containsFile(String relativePath) {
        return overlay.containsFile(relativePath) || base.containsFile(relativePath);
    }

    @Override
    public Manifest getManifest() {
        var manifest = base.getManifest();
        if (manifest != null && (!manifest.getMainAttributes().isEmpty() || !manifest.getEntries().isEmpty())) {
            return manifest;
        }
        return overlay.getManifest();
    }

    @Override
    public void visitContent(String startingFolder, JarResourceVisitor visitor) {
        var seen = new HashSet<String>();
        JarResourceVisitor dedupe = (relativePath, resource) -> {
            if (seen.add(relativePath)) {
                visitor.visit(relativePath, resource);
            }
        };
        overlay.visitContent(startingFolder, dedupe);
        base.visitContent(startingFolder, dedupe);
    }

    @Override
    public void close() throws IOException {
        IOException error = null;
        try {
            base.close();
        } catch (IOException e) {
            error = e;
        }
        try {
            overlay.close();
        } catch (IOException e) {
            if (error == null) {
                error = e;
            } else {
                error.addSuppressed(e);
            }
        }
        if (error != null) {
            throw error;
        }
    }

    @Override
    public String toString() {
        return "forbricOverlay(" + overlay + " over " + base + ")";
    }
}
