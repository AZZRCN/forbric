package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import net.neoforged.fml.jarcontents.JarContents;

/**
 * Reads a class from the mod jar, but prefers a copy an earlier probe already wrote into the overlay.
 *
 * <h2>Why this exists (measured 2026-10-24)</h2>
 * Two independent probes both rewrite mixin classes and both write them into the same overlay directory
 * ({@code <gamedir>/.forbric/overlay/<jar>/<class>.class}). Each used to read its input straight from the
 * jar, so the second writer overwrote the first one's edit. The symptom was specific and confusing: with the
 * annotation-shape normaliser added, the MixinExtras {@code ClassCastException} disappeared (its edit landed)
 * and the local-variable capture failure came back for a class whose capture rewrite had been silently
 * discarded.
 *
 * <p>Chaining them through the overlay makes the pipeline order-independent in effect: whoever runs second
 * sees the first one's bytes.
 */
final class OverlayView {

    private OverlayView() {}

    static byte[] read(JarContents jar, Path overlayRoot, String internalNameWithSlashes) throws IOException {
        Path shadow = overlayRoot.resolve(internalNameWithSlashes + ".class");

        if (Files.isRegularFile(shadow)) {
            return Files.readAllBytes(shadow);
        }

        return jar.readFile(internalNameWithSlashes + ".class");
    }
}
