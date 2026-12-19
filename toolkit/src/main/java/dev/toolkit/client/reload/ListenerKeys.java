package dev.toolkit.client.reload;

import net.minecraft.server.packs.resources.PreparableReloadListener;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * Stable listener keys, shared by the map build and the targeted reload.
 *
 * <p>The key is the listener's own {@code getName()}; a duplicate (rare, but mods
 * may register two instances of one class) gets an {@code #n} suffix in
 * registration order, so the key identifies the instance, not just the class. The
 * registry order is the reload order, which is why the map keeps insertion order.
 */
final class ListenerKeys {

    private ListenerKeys() {}

    static LinkedHashMap<String, PreparableReloadListener> of(
            List<PreparableReloadListener> listeners) {
        LinkedHashMap<String, PreparableReloadListener> keyed = new LinkedHashMap<>();
        for (PreparableReloadListener listener : listeners) {
            String base = listener.getName();
            if (base == null || base.isBlank()) {
                base = listener.getClass().getSimpleName();
            }
            String key = base;
            int suffix = 2;
            while (keyed.containsKey(key)) {
                key = base + "#" + suffix;
                suffix++;
            }
            keyed.put(key, listener);
        }
        return keyed;
    }

    static String keyOf(LinkedHashMap<String, PreparableReloadListener> keyed,
            PreparableReloadListener listener) {
        for (var entry : keyed.entrySet()) {
            if (entry.getValue() == listener) {
                return entry.getKey();
            }
        }
        return null;
    }
}
