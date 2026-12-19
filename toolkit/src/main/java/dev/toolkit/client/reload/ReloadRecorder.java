package dev.toolkit.client.reload;

import dev.toolkit.core.reload.ResourceDependencyMap;

/**
 * The recording side of the map build: a thread-local listener key plus the map
 * being filled in.
 *
 * <p>Attribution is structural, never guessed. Every tool-visible listener runs
 * inside a delegating listener that
 * <ol>
 *   <li>marks the calling thread with its key for the synchronous part of
 *       {@code reload(...)}, and</li>
 *   <li>hands the listener wrapped {@code taskExecutor} / {@code reloadExecutor}
 *       instances that mark the thread while each submitted task runs.</li>
 * </ol>
 * A read on a thread that carries no key - a listener that created its own
 * executor, or a read made after {@code reload} returned on an unmarked thread -
 * lands in the unattributed bucket. A changed path that only appears there forces
 * a full reload; the map never borrows another listener's attribution.
 */
final class ReloadRecorder {

    private final ResourceDependencyMap map;
    private final ThreadLocal<String> currentListener = new ThreadLocal<>();

    ReloadRecorder(ResourceDependencyMap map) {
        this.map = map;
    }

    ResourceDependencyMap map() {
        return this.map;
    }

    String currentListener() {
        return this.currentListener.get();
    }

    /** Runs {@code task} on this thread with {@code listener} as the current read owner. */
    Runnable bind(String listener, Runnable task) {
        return () -> {
            String previous = this.currentListener.get();
            this.currentListener.set(listener);
            try {
                task.run();
            } finally {
                if (previous == null) {
                    this.currentListener.remove();
                } else {
                    this.currentListener.set(previous);
                }
            }
        };
    }

    void readResource(String resourceId) {
        String listener = this.currentListener.get();
        if (listener == null) {
            this.map.unattributed(resourceId);
        } else {
            this.map.resource(listener, resourceId);
        }
    }

    void readDirectory(String directory) {
        String listener = this.currentListener.get();
        if (listener == null) {
            this.map.unattributedDirectory(directory);
        } else {
            this.map.directory(listener, directory);
        }
    }

    void readNamespaces(java.util.Set<String> namespaces) {
        String listener = this.currentListener.get();
        if (listener == null) {
            for (String namespace : namespaces) {
                this.map.unattributed("namespace:" + namespace);
            }
        } else {
            this.map.namespaces(listener, namespaces);
        }
    }

    void readPackList() {
        String listener = this.currentListener.get();
        if (listener != null) {
            this.map.packList(listener);
        }
    }

    /** One listener's timing and read count, kept for the evidence report. */
    static final class Timing {
        final String key;
        final String className;
        volatile long prepareStartNanos;
        volatile long prepareDoneNanos;
        volatile long applyDoneNanos;
        volatile Throwable failure;
        volatile int reads;

        Timing(String key, String className) {
            this.key = key;
            this.className = className == null ? "" : className;
        }

        long prepareMillis(long startNanos) {
            long end = this.prepareDoneNanos != 0 ? this.prepareDoneNanos : this.applyDoneNanos;
            return end == 0 ? -1L : Math.max(0L, (end - startNanos) / 1_000_000L);
        }

        long applyMillis() {
            if (this.prepareDoneNanos == 0 || this.applyDoneNanos == 0) {
                return -1L;
            }
            return Math.max(0L, (this.applyDoneNanos - this.prepareDoneNanos) / 1_000_000L);
        }
    }
}
