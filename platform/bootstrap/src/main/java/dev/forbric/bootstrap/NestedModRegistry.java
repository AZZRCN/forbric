package dev.forbric.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.neoforged.neoforgespi.locating.IModFile;

/**
 * Hand-off between {@link FabricModFileReader}, which can create nested-jar mod files but cannot add
 * them to the discovery pipeline, and {@link FabricNestedJarLocator}, which can add mod files but
 * runs in a later phase.
 *
 * <h2>Why the two phases cannot simply be merged</h2>
 * A discovery-time {@link net.neoforged.neoforgespi.locating.IModFileReader} returns exactly one
 * {@link IModFile} and gets no handle on {@link net.neoforged.neoforgespi.locating.IDiscoveryPipeline};
 * the only SPI that can add further mod files during discovery is
 * {@link net.neoforged.neoforgespi.locating.IDependencyLocator}, and FML runs dependency locators
 * <em>after</em> every reader has been consulted. Producing the nested mod files in the reader and
 * adding them in the locator is what keeps the two facts separable:
 * <ul>
 *   <li>the reader owns all the knowledge (nested bytes, overlay, synthesised
 *       {@code neoforge.mods.toml}, JPMS descriptor) and can therefore state truthfully, at the time
 *       it renders the parent's TOML, which dependencies a nested jar really provides;</li>
 *   <li>the locator only adds mod files that have already been fully built and verified, so a
 *       malformed nested jar never becomes a partially-registered mod and never leaves a dangling
 *       {@code required} dependency behind.</li>
 * </ul>
 *
 * <h2>Class loader identity</h2>
 * Both services are loaded by FML's "FML Early Services" {@code URLClassLoader}
 * ({@code FMLLoader.appendLoader}) through the same thread context class loader, in the same
 * {@code ModDiscoverer} constructor, so they share these statics. That is an assumption, not a
 * certainty, so the locator does not rely on it silently: it independently inspects every loaded
 * Fabric mod for {@code META-INF/jars/} entries and reports loudly when nested jars are present but
 * this hand-off is empty (see {@link FabricNestedJarLocator}). A silent "the nested mods just never
 * appeared" outcome is what that check exists to make impossible.
 */
final class NestedModRegistry {

    /** What happened while preparing one parent jar's nested jars. Evidence, printed by the locator. */
    record Outcome(String parent, int entries, int converted, int failed, String detail) {}

    /** Built-but-not-yet-added nested mod files, keyed by the parent mod file's primary path. */
    private static final Map<Path, List<IModFile>> PENDING = new LinkedHashMap<>();

    /** Per-parent preparation outcomes, kept after {@link #take} so the locator can report them. */
    private static final Map<Path, Outcome> OUTCOMES = new LinkedHashMap<>();

    private static final Map<Path, Integer> PENDING_COUNTS = new HashMap<>();

    /**
     * Masked contents paths per prepared nested mod file, kept for the whole run.
     *
     * <p>The same nested mod id can be prepared from several parents, each with its own
     * {@link SplitPackagePlan}. The locator keeps ONE module per mod id, so when two candidates have
     * the same version it must prefer the one whose mask is the larger set: a mask is what stops a
     * package being exported twice into the layer. Identity-keyed because two conversions are two
     * distinct {@link IModFile} objects even when they describe the same library.
     */
    private static final Map<IModFile, java.util.Set<String>> MASKS = new java.util.IdentityHashMap<>();

    private NestedModRegistry() {}

    static synchronized void recordOutcome(Path parentPath, Outcome outcome) {
        if (parentPath == null || outcome == null) {
            return;
        }
        OUTCOMES.put(parentPath, outcome);
    }

    static synchronized void register(Path parentPath, IModFile nested, java.util.Set<String> maskedPaths) {
        if (parentPath == null || nested == null) {
            return;
        }
        PENDING.computeIfAbsent(parentPath, key -> new ArrayList<>()).add(nested);
        PENDING_COUNTS.merge(parentPath, 1, Integer::sum);
        MASKS.put(nested, maskedPaths == null ? java.util.Set.of() : java.util.Set.copyOf(maskedPaths));
        recordPromoted(nested);
    }

    /** {@return the contents paths this prepared nested mod file had to stop serving} */
    static synchronized java.util.Set<String> masksOf(IModFile nested) {
        return nested == null ? java.util.Set.of() : MASKS.getOrDefault(nested, java.util.Set.of());
    }

    private static boolean promotedListStarted;

    /**
     * Appends a nested mod file that will become its own FML module to a shared list, so the Fabric
     * compatibility runtime can leave those jars off its own class path. Two definitions of the same
     * class (runtime loader and FML module) make Mixin fail, so the runtime must defer to the module
     * for every jar that is promoted.
     */
    private static void recordPromoted(IModFile nested) {
        try {
            Path file = nested.getFilePath();
            if (file == null) {
                return;
            }
            Path gameDir = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get();
            if (gameDir == null) {
                return;
            }
            Path out = gameDir.resolve(".forbric").resolve("promoted-nested.txt");
            Files.createDirectories(out.getParent());
            java.nio.file.StandardOpenOption mode = promotedListStarted
                    ? java.nio.file.StandardOpenOption.APPEND
                    : java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
            Files.writeString(out, file.toAbsolutePath().normalize() + System.lineSeparator(),
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, mode);
            promotedListStarted = true;
        } catch (Throwable ignored) {
            // A missing hint file only costs the dedup; it must never fail discovery.
        }
    }

    /** Removes and returns the pending nested mod files registered for {@code parentPath}. */
    static synchronized List<IModFile> take(Path parentPath) {
        if (parentPath == null) {
            return List.of();
        }
        List<IModFile> taken = PENDING.remove(parentPath);
        PENDING_COUNTS.remove(parentPath);
        return taken == null ? List.of() : List.copyOf(taken);
    }

    static synchronized Map<Path, Outcome> outcomes() {
        return Map.copyOf(OUTCOMES);
    }

    /** Number of prepared nested mod files that nobody has taken yet. */
    static synchronized int pendingCount() {
        int total = 0;
        for (Integer count : PENDING_COUNTS.values()) {
            total += count;
        }
        return total;
    }
}
