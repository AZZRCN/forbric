package dev.toolkit.core.worldgen;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A bounded least-recently-used cache with hit/miss counters, used for replayed
 * chunks. Pure data structure: no game classes, so the offline self-test can
 * prove the eviction and the hit accounting.
 */
public final class LruCache<K, V> {

    private final int capacity;
    private final LinkedHashMap<K, V> entries;
    private long hits;
    private long misses;
    private long evictions;

    public LruCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
        this.entries = new LinkedHashMap<>(Math.min(16, capacity), 0.75F, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                boolean remove = size() > LruCache.this.capacity;
                if (remove) {
                    LruCache.this.evictions++;
                }
                return remove;
            }
        };
    }

    public synchronized V get(K key) {
        V value = this.entries.get(key);
        if (value == null) {
            this.misses++;
        } else {
            this.hits++;
        }
        return value;
    }

    public synchronized boolean contains(K key) {
        return this.entries.containsKey(key);
    }

    public synchronized void put(K key, V value) {
        this.entries.put(key, value);
    }

    public synchronized void clear() {
        this.entries.clear();
    }

    public synchronized int size() {
        return this.entries.size();
    }

    public int capacity() {
        return this.capacity;
    }

    public synchronized long hits() {
        return this.hits;
    }

    public synchronized long misses() {
        return this.misses;
    }

    public synchronized long evictions() {
        return this.evictions;
    }
}
