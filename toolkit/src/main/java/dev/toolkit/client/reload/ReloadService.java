package dev.toolkit.client.reload;

import dev.toolkit.core.ReflectAccess;
import dev.toolkit.client.I18n;
import dev.toolkit.core.reload.ReloadTargeting;
import dev.toolkit.core.reload.ResourceDependencyMap;
import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import net.minecraft.util.Unit;
import net.minecraft.util.Util;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The three reload operations this lane measures, all on the game's own reload
 * machinery:
 *
 * <ol>
 *   <li><b>full</b> - calls {@code Minecraft.reloadResourcePacks()} itself, with the
 *       registered listeners wrapped in timestamp-only delegates. That is the real
 *       user path (packs re-opened, vanilla {@code CreateReload}, loading overlay,
 *       {@code LevelExtractor.allChanged()}), so it is the yardstick.</li>
 *   <li><b>map build</b> - the same call again, with the delegates also recording
 *       every resource read against the listener whose executors are running.</li>
 *   <li><b>targeted</b> - a reload instance over the closure only, built with the
 *       vanilla {@code SimpleReloadInstance.create} call, then the same completion
 *       step vanilla runs. It reports exactly which listeners ran and which were
 *       skipped, and falls back to a measured full reload when the map cannot vouch
 *       for the changed set.</li>
 * </ol>
 *
 * <p>Behaviour of a normal reload is untouched: the wrapper list exists only
 * between the trigger and the completion callback of an operation started here,
 * and the original listener list is put back before the result is reported.
 */
public final class ReloadService {

    private static final Field LISTENERS_FIELD =
            ReflectAccess.findField(ReloadableResourceManager.class, "listeners");
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    /** One listener's part of a reload, in milliseconds. */
    public record ListenerTiming(String name, String className, long prepareMs, long applyMs,
                                 int reads) {}

    /** The result of a full reload, with or without recording. */
    public record FullReload(int listenerCount, long totalMs, long prepareMs, long applyMs,
                             List<ListenerTiming> timings, int resourcesRead,
                             ResourceDependencyMap map, String mapJson) {
        public String line() {
            return I18n.s("toolkit.reload.line.fullService", this.totalMs, this.prepareMs,
                    this.applyMs, this.listenerCount);
        }
    }

    /** The result of the map-building reload. */
    public record MapBuild(ResourceDependencyMap map, String json, long buildMs, long reloadMs,
                           int listeners, int resources, int edges, int unattributed) {
        public String line() {
            return I18n.s("toolkit.reload.line.mapService", this.listeners, this.resources,
                    this.edges, this.buildMs);
        }
    }

    /** The result of one targeted attempt, including every reason to fall back. */
    public record TargetReload(boolean fallback, String reason, long wallMs, int totalListeners,
                               List<String> run, List<String> skipped, List<String> changed,
                               List<String> matchedExact, List<String> matchedByDirectory,
                               List<String> unknown, long comparisonFullMs,
                               List<String> conservativeIncludes) {
        public String line() {
            if (this.fallback) {
                return I18n.s("toolkit.reload.line.fallbackService", this.reason, this.wallMs);
            }
            return I18n.s("toolkit.reload.line.targetService", this.wallMs, this.run.size(),
                    this.totalListeners, this.conservativeIncludes.size());
        }
    }

    private static volatile FullReload lastFull;
    private static volatile FullReload baselineFull;
    private static volatile MapBuild lastMap;
    private static volatile TargetReload lastTarget;
    private static volatile TargetReload lastTargeted;
    private static volatile TargetReload lastFallback;
    private static volatile String status = I18n.s("toolkit.reload.status.none");

    private ReloadService() {}

    public static FullReload lastFull() {
        return lastFull;
    }

    /** The yardstick: the last full reload the user (or the proof) asked to measure. */
    public static FullReload baselineFull() {
        return baselineFull;
    }

    public static MapBuild lastMap() {
        return lastMap;
    }

    public static TargetReload lastTarget() {
        return lastTarget;
    }

    /** The most recent successful targeted reload: the number the UI compares with full. */
    public static TargetReload lastTargeted() {
        return lastTargeted;
    }

    /** The most recent fallback, kept separately so its reason stays on screen. */
    public static TargetReload lastFallback() {
        return lastFallback;
    }

    public static String status() {
        return status;
    }

    public static void rememberMap(MapBuild build) {
        lastMap = build;
    }

    public static boolean busy() {
        return BUSY.get();
    }

    // ------------------------------------------------------------------ full reload

    /** Measures one real full reload with timestamp-only listener delegates. */
    public static CompletableFuture<FullReload> measureFull(Minecraft mc) {
        return full(mc, false);
    }

    /**
     * Measures one real full reload and keeps it as the yardstick shown in the UI.
     * The internal fallback reload deliberately does not overwrite this number.
     */
    public static CompletableFuture<FullReload> measureBaseline(Minecraft mc) {
        CompletableFuture<FullReload> future = full(mc, false);
        future.whenComplete((result, failure) -> {
            if (failure == null) {
                baselineFull = result;
            }
        });
        return future;
    }

    /** Measures one real full reload and records every resource read into a map. */
    public static CompletableFuture<MapBuild> buildMap(Minecraft mc) {
        CompletableFuture<FullReload> future = full(mc, true);
        CompletableFuture<MapBuild> out = new CompletableFuture<>();
        future.whenComplete((full, failure) -> {
            if (failure != null) {
                out.completeExceptionally(failure);
                return;
            }
            ResourceDependencyMap map = full.map();
            LinkedHashMap<String, PreparableReloadListener> keyed =
                    ListenerKeys.of(listeners(mc));
            int edges = ListenerEdges.establish(keyed, map);
            map.registryListeners(full.listenerCount());
            map.buildMillis(full.totalMs());
            map.reloadMillis(full.totalMs());
            map.edgesEstablishedFromBytecode(edges);
            map.gameVersion(gameVersion());
            String json = map.toJson();
            MapBuild build = new MapBuild(map, json, full.totalMs(), full.totalMs(),
                    map.listenerCount(), map.resourcesRecorded(), map.edgeCount(),
                    map.unattributedReads());
            lastMap = build;
            status = build.line();
            out.complete(build);
        });
        return out;
    }

    private static CompletableFuture<FullReload> full(Minecraft mc, boolean record) {
        CompletableFuture<FullReload> out = new CompletableFuture<>();
        if (!BUSY.compareAndSet(false, true)) {
            out.completeExceptionally(new IllegalStateException("a reload measurement is already running"));
            return out;
        }
        try {
            ReloadableResourceManager manager = manager(mc);
            LinkedHashMap<String, PreparableReloadListener> keyed = ListenerKeys.of(listeners(mc));
            List<PreparableReloadListener> original = new ArrayList<>(keyed.values());
            ReloadRecorder recorder = record ? new ReloadRecorder(new ResourceDependencyMap()) : null;
            if (recorder != null) {
                for (var entry : keyed.entrySet()) {
                    recorder.map().listener(entry.getKey(), entry.getValue().getClass().getName());
                }
            }
            ReloadRecorder.Timing[] timings = new ReloadRecorder.Timing[original.size()];
            List<PreparableReloadListener> wrapped = new ArrayList<>(original.size());
            int index = 0;
            for (var entry : keyed.entrySet()) {
                ReloadRecorder.Timing timing = new ReloadRecorder.Timing(entry.getKey(),
                        entry.getValue().getClass().getName());
                timings[index++] = timing;
                wrapped.add(new InstrumentedListener(entry.getValue(), recorder, timing));
            }
            setListeners(manager, wrapped);
            long start = System.nanoTime();
            status = record ? I18n.s("toolkit.reload.status.buildingMap")
                : I18n.s("toolkit.reload.status.measuring");
            CompletableFuture<Void> done;
            try {
                done = mc.reloadResourcePacks();
            } catch (Throwable failure) {
                setListeners(manager, original);
                BUSY.set(false);
                status = I18n.s("toolkit.reload.status.fullFailed", message(failure));
                out.completeExceptionally(failure);
                return out;
            }
            done.whenComplete((value, failure) -> mc.execute(() -> {
                long end = System.nanoTime();
                setListeners(manager, original);
                try {
                    if (failure != null) {
                        status = I18n.s("toolkit.reload.status.fullFailed", message(failure));
                        out.completeExceptionally(failure);
                        return;
                    }
                    long prepareNanos = 0L;
                    List<ListenerTiming> listenerTimings = new ArrayList<>(timings.length);
                    for (ReloadRecorder.Timing timing : timings) {
                        long prepareDone = timing.prepareDoneNanos;
                        if (prepareDone != 0L) {
                            prepareNanos = Math.max(prepareNanos, prepareDone - start);
                        }
                        long prepareMs = timing.prepareMillis(start);
                        long applyMs = timing.applyMillis();
                        int reads = record && recorder != null
                                ? readCount(recorder.map(), timing.key) : 0;
                        listenerTimings.add(new ListenerTiming(timing.key, timing.className,
                                prepareMs, applyMs, reads));
                    }
                    long totalMs = (end - start) / 1_000_000L;
                    long prepareMs = prepareNanos / 1_000_000L;
                    long applyMs = Math.max(0L, totalMs - prepareMs);
                    ResourceDependencyMap map = record && recorder != null ? recorder.map() : null;
                    int resourcesRead = record
                            ? ReloadTargeting.knownResources(map).size() : 0;
                    FullReload full = new FullReload(original.size(), totalMs, prepareMs, applyMs,
                            listenerTimings, resourcesRead, map, map == null ? "" : map.toJson());
                    if (!record) {
                        // The yardstick is the plain full reload; the map build is a
                        // separate number (it carries the recording overhead).
                        lastFull = full;
                    }
                    status = full.line();                    out.complete(full);
                } finally {
                    BUSY.set(false);
                }
            }));
        } catch (Throwable failure) {
            BUSY.set(false);
            status = I18n.s("toolkit.reload.status.fullFailed", message(failure));
            out.completeExceptionally(failure);
        }
        return out;
    }

    // -------------------------------------------------------------- targeted reload

    /**
     * Computes the plan from the map and runs only the closure, or falls back to a
     * measured full reload when the map cannot vouch for the changed set.
     */
    public static CompletableFuture<TargetReload> targeted(Minecraft mc, List<String> changedPaths,
            ResourceDependencyMap map) {
        CompletableFuture<TargetReload> out = new CompletableFuture<>();
        if (map == null) {
            status = I18n.s("toolkit.reload.status.noMap");
            out.complete(new TargetReload(true, I18n.s("toolkit.reload.reason.noMap"),
                    0, listeners(mc).size(), List.of(), List.of(), List.copyOf(changedPaths),
                    List.of(), List.of(), List.copyOf(changedPaths), 0L, List.of()));
            return out;
        }
        LinkedHashMap<String, PreparableReloadListener> keyed = ListenerKeys.of(listeners(mc));
        ReloadTargeting.Plan computed = ReloadTargeting.includeUnmapped(
                ReloadTargeting.plan(map, changedPaths), keyed.keySet());
        if (!computed.fallback() && computed.run().size() >= keyed.size()) {
            computed = new ReloadTargeting.Plan(true,
                    I18n.s("toolkit.reload.reason.closureCoversAll", keyed.size()),
                    true, computed.run(), computed.skipped(),
                    computed.changed(), computed.matchedExact(), computed.matchedByDirectory(),
                    computed.unknown(), computed.seedCount(), computed.conservativeIncludes());
        }
        final ReloadTargeting.Plan plan = computed;
        if (plan.fallback()) {
            status = I18n.s("toolkit.reload.status.fellBack", plan.reason());
            measureFull(mc).whenComplete((full, failure) -> {
                long ms = full == null ? 0L : full.totalMs();
                TargetReload result = new TargetReload(true, plan.reason(), ms,
                        listeners(mc).size(), List.of(), List.of(), plan.changed(),
                        plan.matchedExact(), plan.matchedByDirectory(), plan.unknown(), ms,
                        plan.conservativeIncludes());
                remember(result);
                status = result.line();
                out.complete(result);
            });
            return out;
        }
        List<PreparableReloadListener> subset = new ArrayList<>();
        for (String key : plan.run()) {
            PreparableReloadListener listener = keyed.get(key);
            if (listener != null) {
                subset.add(listener);
            }
        }
        if (subset.size() != plan.run().size()) {
            status = I18n.s("toolkit.reload.status.registryChanged");
            measureFull(mc).whenComplete((full, failure) -> {
                long ms = full == null ? 0L : full.totalMs();
                TargetReload result = new TargetReload(true,
                        I18n.s("toolkit.reload.reason.registryChanged"), ms,
                        listeners(mc).size(), List.of(), List.of(), plan.changed(),
                        plan.matchedExact(), plan.matchedByDirectory(), List.of(), ms,
                        List.of());
                remember(result);
                status = result.line();
                out.complete(result);
            });
            return out;
        }
        if (!BUSY.compareAndSet(false, true)) {
            out.completeExceptionally(new IllegalStateException("a reload measurement is already running"));
            return out;
        }
        ReloadableResourceManager manager = manager(mc);
        long start = System.nanoTime();
        status = I18n.s("toolkit.reload.status.targeting", plan.run().size(), keyed.size());
        CompletableFuture<?> done;
        try {
            ReloadInstance instance = SimpleReloadInstance.create(manager, subset,
                    Util.backgroundExecutor().forName("resourceLoad"), mc,
                    CompletableFuture.completedFuture(Unit.INSTANCE), false);
            done = instance.done();
        } catch (Throwable failure) {
            BUSY.set(false);
            return fallbackAfterFailure(mc, plan, out, failure);
        }
        done.whenComplete((value, failure) -> mc.execute(() -> {
            try {
                if (failure != null) {
                    fallbackAfterFailure(mc, plan, out, failure);
                    return;
                }
                // Vanilla's own completion step after every full reload. A model or
                // atlas reload without this leaves chunk meshes pointing at the old
                // atlas layout, which is exactly the "fast but stale" failure this
                // lane must not ship.
                try {
                    mc.levelExtractor.onResourceManagerReload(manager);
                    mc.levelExtractor.allChanged();
                } catch (Throwable completionFailure) {
                    System.out.println("[ToolkitReload] completion step failed: "
                            + completionFailure);
                }
                long ms = (System.nanoTime() - start) / 1_000_000L;
                TargetReload result = new TargetReload(false, "", ms, keyed.size(),
                        List.copyOf(plan.run()), List.copyOf(plan.skipped()),
                        plan.changed(), plan.matchedExact(), plan.matchedByDirectory(),
                        plan.unknown(), baselineFull != null ? baselineFull.totalMs()
                                : (lastFull == null ? 0L : lastFull.totalMs()),
                        List.copyOf(plan.conservativeIncludes()));
                remember(result);
                status = result.line();
                System.out.println("[ToolkitReload] TARGETED wallMs=" + ms + " ran="
                        + plan.run().size() + "/" + keyed.size() + " ranNames=" + plan.run()
                        + " skipped=" + plan.skipped());
                out.complete(result);
            } finally {
                BUSY.set(false);
            }
        }));
        return out;
    }

    private static CompletableFuture<TargetReload> fallbackAfterFailure(Minecraft mc,
            ReloadTargeting.Plan plan, CompletableFuture<TargetReload> out, Throwable failure) {
        BUSY.set(false);
        String reason = I18n.s("toolkit.reload.reason.targetFailed", message(failure));
        System.out.println("[ToolkitReload] FALLBACK " + reason);
        status = I18n.s("toolkit.reload.status.targetFailed", message(failure));
        measureFull(mc).whenComplete((full, fullFailure) -> {
            long ms = full == null ? 0L : full.totalMs();
            TargetReload result = new TargetReload(true, reason, ms, listeners(mc).size(),
                    List.of(), List.of(), plan == null ? List.of() : plan.changed(),
                    plan == null ? List.of() : plan.matchedExact(),
                    plan == null ? List.of() : plan.matchedByDirectory(),
                    plan == null ? List.of() : plan.unknown(), ms,
                    plan == null ? List.of() : plan.conservativeIncludes());
            remember(result);
            status = result.line();
            out.complete(result);
        });
        return out;
    }

    /** Keeps both views: the last targeted success and the last fallback with its reason. */
    private static void remember(TargetReload result) {
        lastTarget = result;
        if (result.fallback()) {
            lastFallback = result;
        } else {
            lastTargeted = result;
        }
    }

    // -------------------------------------------------------------------- helpers

    private static ReloadableResourceManager manager(Minecraft mc) {
        if (!(mc.getResourceManager() instanceof ReloadableResourceManager reloadable)) {
            throw new IllegalStateException("the client resource manager is not a ReloadableResourceManager");
        }
        return reloadable;
    }

    private static List<PreparableReloadListener> listeners(Minecraft mc) {
        return new ArrayList<>(manager(mc).getListeners());
    }

    private static void setListeners(ReloadableResourceManager manager,
            List<PreparableReloadListener> listeners) {
        if (LISTENERS_FIELD == null) {
            throw new IllegalStateException("ReloadableResourceManager.listeners is not reachable");
        }
        ReflectAccess.write(manager, LISTENERS_FIELD, new ArrayList<>(listeners));
    }

    private static int readCount(ResourceDependencyMap map, String listener) {
        ResourceDependencyMap.Reads reads = map.reads(listener);
        return reads == null ? 0 : reads.readCalls();
    }

    private static String gameVersion() {
        try {
            return net.minecraft.SharedConstants.getCurrentVersion().name();
        } catch (Throwable unavailable) {
            return I18n.s("toolkit.reload.status.unknown");
        }
    }

    public static String message(Throwable failure) {
        if (failure == null) {
            return I18n.s("toolkit.reload.status.unknown");
        }
        String text = failure.getMessage();
        return text == null || text.isBlank() ? failure.getClass().getSimpleName() : text;
    }
}
