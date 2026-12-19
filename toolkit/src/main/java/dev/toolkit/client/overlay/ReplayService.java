package dev.toolkit.client.overlay;

import dev.toolkit.core.worldgen.ChunkSnapshot;
import dev.toolkit.core.worldgen.LruCache;
import dev.toolkit.core.worldgen.ScratchGenerator;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The client-side scheduling half of the local worldgen replay. Chunk generation
 * is expensive (hundreds of milliseconds), so it runs on one dedicated daemon
 * worker, never on the render thread and never on the integrated server thread.
 * Results go into a bounded LRU keyed by dimension + seed + chunk, so revisiting
 * a chunk is free and moving through a few chunks does not grow memory without
 * bound.
 *
 * <p>The worker only reads immutable generation state (the generator, the
 * random state, the registries, the seed) and writes its own scratch chunks. It
 * never calls {@code ServerLevel.getChunk} and never touches the render state.
 */
public final class ReplayService {

    /** Bounded cache: a replayed chunk is ~200 KiB of palette data. */
    public static final int CACHE_CAPACITY = 16;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "toolkit-worldgen-replay");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private static final LruCache<String, ChunkSnapshot> CACHE = new LruCache<>(CACHE_CAPACITY);
    private static final Map<String, CompletableFuture<ChunkSnapshot>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final AtomicLong COLD_COUNT = new AtomicLong();
    private static final AtomicLong HIT_COUNT = new AtomicLong();
    private static final AtomicLong FAILURES = new AtomicLong();

    private static volatile String stage = "idle";
    private static volatile String lastKey = "";
    private static volatile double lastColdMillis;
    private static volatile double slowestColdMillis;
    private static volatile ChunkSnapshot latest;
    private static volatile String latestSource = "none";

    private ReplayService() {}

    /** A cache key that can never mix two seeds, two dimensions or two feature radii. */
    public static String key(ServerLevel level, ChunkPos pos) {
        return key(level, pos, ScratchGenerator.FEATURE_RADIUS);
    }

    public static String key(ServerLevel level, ChunkPos pos, int featureRadius) {
        return level.dimension().identifier() + "@" + level.getSeed() + ":"
                + pos.x() + "," + pos.z() + ":r" + featureRadius;
    }

    /** Request the default replay (feature radius 1: a fully loaded neighbourhood). */
    public static CompletableFuture<ChunkSnapshot> request(ServerLevel level, ChunkPos pos) {
        return request(level, pos, ScratchGenerator.FEATURE_RADIUS);
    }

    /**
     * Request a replay. Returns the cached snapshot immediately when present,
     * otherwise a future that completes on the worker. A second request for the
     * same key while one is running joins the same future.
     */
    public static CompletableFuture<ChunkSnapshot> request(ServerLevel level, ChunkPos pos, int featureRadius) {
        String key = key(level, pos, featureRadius);
        ChunkSnapshot cached = CACHE.get(key);
        if (cached != null) {
            HIT_COUNT.incrementAndGet();
            latest = cached;
            latestSource = "LOCAL_REPLAY cache hit " + key;
            return CompletableFuture.completedFuture(cached);
        }
        CompletableFuture<ChunkSnapshot> existing = IN_FLIGHT.get(key);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<ChunkSnapshot> answer = new CompletableFuture<>();
        CompletableFuture<ChunkSnapshot> raced = IN_FLIGHT.putIfAbsent(key, answer);
        if (raced != null) {
            return raced;
        }
        stage = "queued chunk " + pos.x() + "," + pos.z();
        WORKER.execute(() -> {
            long start = System.nanoTime();
            try {
                stage = "generating chunk " + pos.x() + "," + pos.z();
                ChunkSnapshot snapshot = ScratchGenerator.generate(level, pos, featureRadius);
                CACHE.put(key, snapshot);
                double millis = (System.nanoTime() - start) / 1_000_000.0;
                lastKey = key;
                lastColdMillis = millis;
                slowestColdMillis = Math.max(slowestColdMillis, millis);
                COLD_COUNT.incrementAndGet();
                latest = snapshot;
                latestSource = "LOCAL_REPLAY cold " + key;
                stage = String.format(java.util.Locale.ROOT,
                        "idle (last %.1f ms, %d scratch chunks)", millis, snapshot.scratchChunks());
                System.out.println("[ToolkitWorldgen] REPLAY chunk=(" + pos.x() + "," + pos.z() + ")"
                        + " featureRadius=" + featureRadius
                        + " ms=" + String.format(java.util.Locale.ROOT, "%.1f", millis)
                        + " scratchChunks=" + snapshot.scratchChunks()
                        + " oreBlocks=" + snapshot.oreTotal()
                        + " oreTypes=" + snapshot.oreCounts().size()
                        + " source=LOCAL_REPLAY"
                        + " stages=" + snapshot.stageDescription());
                answer.complete(snapshot);
            } catch (Throwable throwable) {
                FAILURES.incrementAndGet();
                stage = "failed: " + throwable;
                System.out.println("[ToolkitWorldgen] REPLAY FAILED chunk=(" + pos.x() + "," + pos.z()
                        + ") " + throwable);
                answer.completeExceptionally(throwable);
            } finally {
                IN_FLIGHT.remove(key, answer);
            }
        });
        return answer;
    }

    public static ChunkSnapshot latest() {
        return latest;
    }

    public static String latestSource() {
        return latestSource;
    }

    public static String stage() {
        return stage;
    }

    public static String lastKey() {
        return lastKey;
    }

    public static double lastColdMillis() {
        return lastColdMillis;
    }

    public static double slowestColdMillis() {
        return slowestColdMillis;
    }

    public static long coldCount() {
        return COLD_COUNT.get();
    }

    public static long hitCount() {
        return HIT_COUNT.get();
    }

    public static long failures() {
        return FAILURES.get();
    }

    public static long evictions() {
        return CACHE.evictions();
    }

    public static int cacheSize() {
        return CACHE.size();
    }

    public static boolean busy() {
        return !IN_FLIGHT.isEmpty();
    }

    public static void clear() {
        CACHE.clear();
        latest = null;
        latestSource = "none";
        stage = "idle";
    }
}
