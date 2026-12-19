package dev.toolkit.core.surgery;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory store for the <b>original bytes</b> of every class the processor
 * transformed in this JVM.
 *
 * <p>It is a plain {@link ConcurrentHashMap} keyed by binary class name and it
 * keeps a defensive copy, so a later class writer cannot mutate the retained
 * original. There is no retransformation path in this host that the toolkit can
 * reach honestly, so these bytes are evidence and a future hook, not an
 * in-session undo: the UI says exactly that. The store is bounded by the hard
 * patch cap (at most {@link SurgeryProfile#MAX_ACTIVE} classes) and a total-byte
 * ceiling, after which retention stops and the log says so.
 */
public final class SurgeryOriginalStore {

    /** 16 MB is far above the transformed-class sizes here; the cap is a rail, not a budget. */
    public static final long MAX_TOTAL_BYTES = 16L * 1024L * 1024L;

    private static final Map<String, byte[]> ORIGINALS = new ConcurrentHashMap<>();
    private static volatile long totalBytes;

    private SurgeryOriginalStore() {}

    /** Retains the original bytes unless the total-byte rail would be exceeded. */
    public static boolean keep(String owner, byte[] original) {
        if (owner == null || owner.isEmpty() || original == null) {
            return false;
        }
        if (ORIGINALS.containsKey(owner)) {
            return true;
        }
        synchronized (SurgeryOriginalStore.class) {
            if (totalBytes + original.length > MAX_TOTAL_BYTES) {
                return false;
            }
            byte[] copy = original.clone();
            ORIGINALS.put(owner, copy);
            totalBytes += copy.length;
            return true;
        }
    }

    public static byte[] get(String owner) {
        byte[] bytes = ORIGINALS.get(owner);
        return bytes == null ? null : bytes.clone();
    }

    public static boolean has(String owner) {
        return ORIGINALS.containsKey(owner);
    }

    public static int size() {
        return ORIGINALS.size();
    }

    public static long totalBytes() {
        return totalBytes;
    }

    /** Test hook; the transform layer never clears originals while it runs. */
    public static void clear() {
        synchronized (SurgeryOriginalStore.class) {
            ORIGINALS.clear();
            totalBytes = 0L;
        }
    }
}
