package dev.forbric.bootstrap;

import net.neoforged.fml.jarcontents.JarContents;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Fabric mixin configs are written for Fabric Loader. NeoForge's Mixin build reads the Forge
 * extension {@code overwrites.requireAnnotations}, but a Fabric {@code @Accessor} can collide with
 * a host method that has the same name and a different descriptor. Treating that generated accessor
 * as an unannotated overwrite aborts the whole mixin config. The option is a host-side safety
 * extension, not Fabric metadata; removing it preserves the actual accessor semantics. This is a
 * key-based config normalization, not a mod-specific rule.
 */
final class MixinConfigCompat {
    record Entry(String configName, byte[] bytes, String note) {}

    private static final Pattern OVERWRITES = Pattern.compile(
            ",\\s*\"overwrites\"\\s*:\\s*\\{[^{}]*\\}|\\s*\"overwrites\"\\s*:\\s*\\{[^{}]*\\}\\s*,?");

    private MixinConfigCompat() {}

    static List<Entry> build(JarContents jar, String modId, List<String> configNames) {
        List<Entry> out = new ArrayList<>();
        System.out.println("[Forbric] mixinOverwritesCompat="
                + System.getProperty("forbric.bootstrap.mixinOverwritesCompat", "<unset>")
                + " mod=" + modId);
        if ("false".equalsIgnoreCase(System.getProperty(
                "forbric.bootstrap.mixinOverwritesCompat", "true"))) {
            // Experiment switch: with false the original jar config is used unchanged, which separates
            // "the rewrite breaks the config" from "the rewrite is unrelated".
            return out;
        }
        if (configNames == null || configNames.isEmpty()) return out;
        for (String config : configNames) {
            try {
                byte[] raw = jar.readFile(config);
                if (raw == null) continue;
                String text = new String(raw, StandardCharsets.UTF_8);
                if (!text.contains("\"overwrites\"")) continue;
                String rewritten = OVERWRITES.matcher(text).replaceFirst("");
                if (rewritten.equals(text)) continue;
                out.add(new Entry(config, rewritten.getBytes(StandardCharsets.UTF_8),
                        "removed overwrites.requireAnnotations for Fabric accessor compatibility"));
                Trace.info("mixin-config-compat: " + modId + " " + config
                        + " removed overwrites policy (Fabric accessor semantics preserved)");
            } catch (Throwable t) {
                Trace.warn("mixin-config-compat: could not normalize " + config + " for " + modId + ": " + t);
            }
        }
        return out;
    }
}