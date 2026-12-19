package dev.forbric.bootstrap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The launch-wide record of classes that were moved into a private shadow namespace.
 *
 * <h2>Why it has to be launch-wide</h2>
 * Relocating one jar is not enough. A jar that provides a host API (measured: {@code forgeconfigapiport}) has its
 * own copy of {@code net/neoforged/fml/config/*} moved to {@code forbric/shadow/<mod>/...}, and its PUBLIC methods
 * change with it: {@code ConfigRegistry.register(String, ModConfig$Type, IConfigSpec)} now describes the shadow
 * types, because descriptors are part of the class that was rewritten.
 *
 * <p>Every mod that CALLS that method still holds the original descriptor, so it fails with
 * {@code NoSuchMethodError} naming the old signature - measured 2026-11-21 on armorstatues, cropsloverain and
 * cutthrough. The fix is not a shim: it is to apply the same mapping to those callers, so both sides describe the
 * same types. That is what a shaded library does inside one jar; this class does it across the mod set.
 *
 * <p>The mapping is filled while jars are converted. FML claims mods in dependency order, so a provider is
 * converted before its dependents; a dependent converted earlier simply keeps the old references and fails
 * loudly with the old signature, which is the observable behaviour we already had.
 *
 * <p>Ownership rule: only classes that the shadowing jar actually SHIPS are mapped. A reference to a host class
 * that no mod ships is never touched, so genuine host API use keeps working.
 */
final class ShadowRelocation {

    /** original internal name -> shadowed internal name */
    private static final Map<String, String> MAPPING = new ConcurrentHashMap<>();

    private ShadowRelocation() {
    }

    /** Records what one jar moved. Called from the pass that performs the relocation. */
    static void register(Map<String, String> plan) {
        if (!plan.isEmpty()) {
            MAPPING.putAll(plan);
        }
    }

    /** A copy, so callers cannot observe a half-updated map while they rewrite a jar. */
    static Map<String, String> snapshot() {
        return MAPPING.isEmpty() ? Map.of() : new LinkedHashMap<>(MAPPING);
    }

    static boolean isEmpty() {
        return MAPPING.isEmpty();
    }

    static String describe() {
        if (MAPPING.isEmpty()) {
            return "none";
        }
        Map<String, Integer> perPrefix = new LinkedHashMap<>();

        for (String target : MAPPING.values()) {
            int cut = target.indexOf("/net/");
            String prefix = cut > 0 ? target.substring(0, cut) : target;
            perPrefix.merge(prefix, 1, Integer::sum);
        }

        return perPrefix.toString();
    }
}
