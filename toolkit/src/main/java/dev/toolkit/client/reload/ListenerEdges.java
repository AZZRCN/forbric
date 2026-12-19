package dev.toolkit.client.reload;

import dev.toolkit.core.reload.ResourceDependencyMap;
import net.minecraft.server.packs.resources.PreparableReloadListener;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Establishes the listener-to-listener dependency edges of this exact game
 * version, from the version's own reload code.
 *
 * <p>In 26.2 a reload listener can publish data for later listeners through
 * {@code PreparableReloadListener.SharedState} and a static
 * {@code StateKey}. A key is declared as a static field on the publishing
 * listener's class, and a consumer is a listener whose own class file references
 * both the publishing class and the key's field name. The scan reads those class
 * files byte-for-byte; it does not guess from names.
 *
 * <p>The scan is deliberately conservative in one direction only: a false positive
 * adds a listener to the closure (more work, never stale state), while a class file
 * that cannot be read marks the whole map's edge scan incomplete, which makes
 * every targeted reload fall back to a full one. It cannot see a dependency that is
 * passed through a third-party helper class in a way that never names the key
 * field; that limit is stated in the docs and is the reason the failure path is a
 * full reload, not a partial one.
 */
final class ListenerEdges {

    private ListenerEdges() {}

    private record Key(String producerKey, String className, String fieldName, byte[] classBytes) {}

    /** Adds every observed edge to {@code map} and returns how many were established. */
    static int establish(LinkedHashMap<String, PreparableReloadListener> listeners,
            ResourceDependencyMap map) {
        List<Key> keys = new ArrayList<>();
        for (Map.Entry<String, PreparableReloadListener> entry : listeners.entrySet()) {
            Class<?> type = entry.getValue().getClass();
            if (isHidden(type)) {
                // A lambda / hidden class cannot declare a static StateKey, but its
                // body could still read one. It is not scanned; it is recorded, and
                // the "a listener that read nothing always runs" rule keeps it in
                // the run set. A consumer that is skipped instead fails its reload
                // loudly, which falls back to a full reload - never stale state.
                continue;
            }
            byte[] bytes = classBytes(type);
            if (bytes == null) {
                map.edgeScanIncomplete("could not read " + type.getName() + ".class for the edge scan");
                continue;
            }
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!PreparableReloadListener.StateKey.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                keys.add(new Key(entry.getKey(), type.getName(), field.getName(), bytes));
            }
        }
        if (keys.isEmpty()) {
            return 0;
        }
        int edges = 0;
        for (Map.Entry<String, PreparableReloadListener> consumer : listeners.entrySet()) {
            Class<?> consumerType = consumer.getValue().getClass();
            if (isHidden(consumerType)) {
                continue;
            }
            byte[] consumerBytes = classBytes(consumerType);
            if (consumerBytes == null) {
                map.edgeScanIncomplete("could not read " + consumerType.getName()
                        + ".class for the edge scan");
                continue;
            }
            Set<String> found = new LinkedHashSet<>();
            for (Key key : keys) {
                if (key.producerKey.equals(consumer.getKey())) {
                    continue;
                }
                if (key.className.equals(consumerType.getName())) {
                    continue;
                }
                if (contains(consumerBytes, internalName(key.className).getBytes(StandardCharsets.UTF_8))
                        && contains(consumerBytes, key.fieldName.getBytes(StandardCharsets.UTF_8))) {
                    found.add(key.producerKey);
                }
            }
            for (String producer : found) {
                // Undirected on purpose: a consumer needs its producer's shared state,
                // and a producer that re-uploads a texture needs its consumers to
                // re-derive. Either side alone leaves state stale.
                map.edge(producer, consumer.getKey());
                edges++;
            }
        }
        return edges;
    }

    private static String internalName(String className) {
        return className.replace('.', '/');
    }

    private static boolean isHidden(Class<?> type) {
        try {
            return type.isHidden();
        } catch (Throwable unavailable) {
            return type.getName().contains("$$Lambda") || type.getName().contains("/0x");
        }
    }

    private static byte[] classBytes(Class<?> type) {
        String resource = "/" + internalName(type.getName()) + ".class";
        ClassLoader loader = type.getClassLoader();
        try (InputStream stream = loader != null
                ? loader.getResourceAsStream(resource.substring(1))
                : ClassLoader.getSystemResourceAsStream(resource.substring(1))) {
            if (stream == null) {
                return null;
            }
            return stream.readAllBytes();
        } catch (Throwable failure) {
            return null;
        }
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) {
            return false;
        }
        int first = needle[0];
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            if (haystack[i] != first) {
                continue;
            }
            boolean match = true;
            for (int j = 1; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }
}
