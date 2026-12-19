package dev.toolkit.client.reload;

import dev.toolkit.core.ReflectAccess;
import net.minecraft.server.packs.resources.PreparableReloadListener;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * The delegation wrapper used while a reload is measured.
 *
 * <p>It changes no result: {@code prepareSharedState} and {@code reload} are
 * forwarded to the real listener, the barrier forwards to the real barrier, and
 * both executors forward each task unchanged. What it adds is
 * <ul>
 *   <li>a timestamp when the listener starts preparing, when it reaches the
 *       preparation barrier (the prepare/apply split) and when its future
 *       completes (apply done);</li>
 *   <li>for the map-building reload only, a {@link RecordingResourceManager}
 *       shared state and executor wrappers that mark the thread with this
 *       listener's key, so every read can be attributed to it.</li>
 * </ul>
 *
 * <p>The shared state map is copied into the replacement state, because the
 * producers ({@code AtlasManager.PENDING_STITCH}, NeoForge's animation loader)
 * publish into the state before any listener reloads; replacing it without the
 * copy would break those consumers - which is exactly the kind of "instrumentation
 * changed the behaviour" this lane must not do.
 */
final class InstrumentedListener implements PreparableReloadListener {

    private static final Field SHARED_STATE_FIELD =
            ReflectAccess.findField(PreparableReloadListener.SharedState.class, "state");

    private final PreparableReloadListener delegate;
    private final ReloadRecorder recorder;
    private final ReloadRecorder.Timing timing;

    InstrumentedListener(PreparableReloadListener delegate, ReloadRecorder recorder,
            ReloadRecorder.Timing timing) {
        this.delegate = delegate;
        this.recorder = recorder;
        this.timing = timing;
    }

    ReloadRecorder.Timing timing() {
        return this.timing;
    }

    PreparableReloadListener delegate() {
        return this.delegate;
    }

    @Override
    public String getName() {
        return this.delegate.getName();
    }

    @Override
    public void prepareSharedState(SharedState currentReload) {
        this.delegate.prepareSharedState(currentReload);
    }

    @Override
    public CompletableFuture<Void> reload(SharedState currentReload, Executor taskExecutor,
            PreparationBarrier preparationBarrier, Executor reloadExecutor) {
        this.timing.prepareStartNanos = System.nanoTime();
        SharedState state = currentReload;
        Executor tasks = taskExecutor;
        Executor reloads = reloadExecutor;
        if (this.recorder != null) {
            state = stateWithRecordingManager(currentReload);
            tasks = marked(taskExecutor);
            reloads = marked(reloadExecutor);
        }
        PreparationBarrier timedBarrier = new PreparationBarrier() {
            @Override
            public <T> CompletableFuture<T> wait(T value) {
                if (InstrumentedListener.this.timing.prepareDoneNanos == 0L) {
                    InstrumentedListener.this.timing.prepareDoneNanos = System.nanoTime();
                }
                return preparationBarrier.wait(value);
            }
        };
        CompletableFuture<Void> future;
        try {
            future = this.delegate.reload(state, tasks, timedBarrier, reloads);
        } catch (Throwable failure) {
            this.timing.failure = failure;
            throw failure;
        }
        return future.whenComplete((value, failure) -> {
            this.timing.applyDoneNanos = System.nanoTime();
            if (failure != null) {
                this.timing.failure = failure;
            }
        });
    }

    private Executor marked(Executor executor) {
        return task -> executor.execute(this.recorder.bind(this.timing.key, task));
    }

    /**
     * The real shared state with a recording resource-manager view, keeping every
     * value a producer already published.
     */
    private SharedState stateWithRecordingManager(SharedState original) {
        SharedState replacement;
        try {
            replacement = new SharedState(new RecordingResourceManager(
                    original.resourceManager(), this.recorder));
            Map<Object, Object> source = stateMap(original);
            if (source != null && !source.isEmpty()) {
                Map<Object, Object> target = stateMap(replacement);
                if (target != null) {
                    target.putAll(source);
                }
            }
        } catch (Throwable failure) {
            // If the copy is impossible, record it and delegate unchanged rather
            // than run a listener without its shared state.
            this.recorder.map().edgeScanIncomplete(
                    "shared state could not be copied for " + this.timing.key + ": " + failure);
            return original;
        }
        return replacement;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> stateMap(SharedState state) {
        if (SHARED_STATE_FIELD == null) {
            return null;
        }
        try {
            return (Map<Object, Object>) ReflectAccess.read(state, SHARED_STATE_FIELD);
        } catch (Throwable failure) {
            return null;
        }
    }
}
