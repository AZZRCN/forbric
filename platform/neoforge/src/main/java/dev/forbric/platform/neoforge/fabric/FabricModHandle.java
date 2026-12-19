package dev.forbric.platform.neoforge.fabric;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * One discovered Fabric mod, as seen by the Forbric compatibility runtime.
 *
 * <p>This is the <b>frozen seam</b> between the runtime (which discovers and
 * loads Fabric mods) and the Fabric API shim (which answers what a Fabric mod
 * would normally ask the loader). Neither side may change these components
 * without the other being updated.
 *
 * @param id             mod id from {@code fabric.mod.json}
 * @param name           display name; falls back to the id
 * @param version        declared version; may be empty
 * @param root           the jar file or exploded directory containing the mod
 * @param entrypoints    entrypoint key (preLaunch/main/client/server/...) to target class names
 * @param mixinConfigs   declared mixin configuration resource names
 * @param accessWideners declared access widener resource names
 * @param depends        declared hard dependencies (mod id to version-range text)
 */
public record FabricModHandle(
        String id,
        String name,
        String version,
        Path root,
        Map<String, List<String>> entrypoints,
        List<String> mixinConfigs,
        List<String> accessWideners,
        Map<String, String> depends,
        java.util.Set<String> provides) {

    public FabricModHandle {
        entrypoints = entrypoints == null ? Map.of() : Map.copyOf(entrypoints);
        mixinConfigs = mixinConfigs == null ? List.of() : List.copyOf(mixinConfigs);
        accessWideners = accessWideners == null ? List.of() : List.copyOf(accessWideners);
        depends = depends == null ? Map.of() : Map.copyOf(depends);
        provides = provides == null ? java.util.Set.of() : java.util.Set.copyOf(provides);
        if (name == null || name.isBlank()) {
            name = id;
        }
    }

    /** Entrypoint targets for one key, never null. */
    public List<String> entrypoints(String key) {
        return entrypoints.getOrDefault(key, List.of());
    }

    /** Whether this mod declares any entrypoint at all. */
    public boolean hasEntrypoints() {
        return !entrypoints.isEmpty();
    }

    @Override
    public String toString() {
        return "FabricModHandle{" + id + " " + version + " @" + root + "}";
    }
}
