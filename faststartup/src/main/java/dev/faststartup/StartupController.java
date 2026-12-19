package dev.faststartup;

import dev.faststartup.cds.CdsSupport;
import dev.faststartup.pool.PoolTuning;
import dev.faststartup.prefetch.JarPrefetcher;
import dev.faststartup.probe.CanaryState;
import dev.faststartup.probe.InitCanary;
import dev.faststartup.util.FLog;
import dev.faststartup.util.Uptime;
import dev.faststartup.warm.CandidateList;
import dev.faststartup.warm.ClassWarmer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

/**
 * Owns the startup phases and the stop switch.
 *
 * <p>All three phases are started from the mod constructor and run on daemon
 * threads, so a wedged phase can never hold the JVM open and the mod
 * constructor returns promptly. The warm and prefetch pools are stopped by a
 * game milestone (first client tick / server started), by the watchdog, or by
 * the configured budget - whichever comes first.
 *
 * <p>Guarantee: if any phase throws, the exception is logged as a warning and
 * startup continues as vanilla. There is no rethrow path from this class into
 * FML.
 */
public final class StartupController {

    private static volatile StartupController instance;

    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final CountDownLatch warmFinished = new CountDownLatch(1);
    private final CountDownLatch prefetchFinished = new CountDownLatch(1);
    private volatile String stopReason = "not-stopped";
    private volatile boolean canaryTouchPending = false;
    private volatile boolean canaryTouchDone = false;

    private StartupController() {}

    public static StartupController get() {
        return instance;
    }

    public static void begin(IEventBus modBus) {
        StartupController controller = new StartupController();
        instance = controller;
        try {
            controller.start(modBus);
        } catch (Throwable t) {
            FLog.warn("startup controller failed, continuing with vanilla startup: "
                    + t.getClass().getName() + ": " + t.getMessage());
        }
    }

    private void start(IEventBus modBus) {
        if (!FastStartupConfig.enabled()) {
            FLog.marker("DISABLED", "reason=faststartup.enabled=false uptimeMs=" + Uptime.nowMs());
            return;
        }
        StartupMetrics.startUptimeMs = Uptime.nowMs();
        FLog.marker("BEGIN", FastStartupConfig.describe() + " uptimeMs=" + StartupMetrics.startUptimeMs);
        FLog.marker("CDS", CdsSupport.currentArchiveStatus(CdsSupport.inputArguments()));

        try {
            PoolTuning.configure();
        } catch (Throwable t) {
            FLog.warn("pool tuning skipped: " + t.getClass().getSimpleName());
        }

        try {
            modBus.addListener(this::onFmlLoadComplete);
            NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        } catch (Throwable t) {
            FLog.warn("lifecycle listener registration skipped: " + t.getClass().getSimpleName());
        }

        if (FastStartupConfig.prefetchEnabled()) {
            Thread prefetch = new Thread(this::runPrefetch, "faststartup-prefetch-starter");
            prefetch.setDaemon(true);
            prefetch.start();
        } else {
            FLog.marker("PREFETCH", "enabled=false");
            prefetchFinished.countDown();
        }

        if (FastStartupConfig.warmEnabled()) {
            Thread warm = new Thread(this::runWarm, "faststartup-warm-starter");
            warm.setDaemon(true);
            warm.start();
        } else {
            FLog.marker("WARM", "enabled=false");
            warmFinished.countDown();
        }
    }

    private void runWarm() {
        try {
            Path modsDir = null;
            try {
                modsDir = FMLPaths.MODSDIR.get();
            } catch (Throwable ignored) {
            }
            String classPath = System.getProperty("java.class.path", "");
            CandidateList.Discovery discovery = CandidateList.discover(classPath, modsDir,
                    FastStartupConfig.includeModClasses());
            StartupMetrics.warmDiscoveryMs.set(discovery.ms());

            List<CandidateList.Candidate> candidates = new ArrayList<>(discovery.candidates());
            if (FastStartupConfig.canaryEnabled()) {
                candidates.add(new CandidateList.Candidate("dev.faststartup.probe.InitCanary",
                        CandidateList.P_CANARY, "canary"));
                candidates.sort(Comparator.comparingInt(CandidateList.Candidate::priority)
                        .thenComparing(CandidateList.Candidate::className));
            }

            FLog.marker("CANDIDATES", "total=" + candidates.size()
                    + " loader=" + discovery.loaderCount()
                    + " game=" + discovery.gameCount()
                    + " mods=" + discovery.modCount()
                    + " gameJar=" + discovery.gameJar()
                    + " discoveryMs=" + discovery.ms()
                    + " uptimeMs=" + Uptime.nowMs());

            ClassLoader loader = StartupController.class.getClassLoader();
            BooleanSupplier stop = () -> stopping.get() || Thread.currentThread().isInterrupted();
            ClassWarmer.Result result = ClassWarmer.warm(candidates, loader,
                    FastStartupConfig.warmMaxClasses(), FastStartupConfig.warmBudgetMs(),
                    FastStartupConfig.warmThreads(), stop, () -> CanaryState.initialised,
                    "dev.faststartup.probe.InitCanary");

            StartupMetrics.warmPhaseMs.set(result.warmMs());
            StartupMetrics.warmWarmed.set(result.warmed());
            StartupMetrics.warmFailed.set(result.failed());
            StartupMetrics.warmConsidered.set(result.considered());
            StartupMetrics.warmThreads.set(result.threads());
            StartupMetrics.warmStoppedBecause = result.stoppedBecause();
            StartupMetrics.warmCanaryInitialised = result.canaryInitialised();
            StartupMetrics.warmCanaryWarmed = result.canaryWarmed();
            FLog.marker("WARM", "enabled=true discoveryMs=" + discovery.ms()
                    + " warmMs=" + result.warmMs()
                    + " warmed=" + result.warmed()
                    + " failed=" + result.failed()
                    + " considered=" + result.considered()
                    + " threads=" + result.threads()
                    + " stopped=" + result.stoppedBecause()
                    + " canaryWarmed=" + result.canaryWarmed()
                    + " canaryInitialised=" + result.canaryInitialised()
                    + " uptimeMs=" + Uptime.nowMs());
            if (result.canaryWarmed() && !result.canaryInitialised() && FastStartupConfig.canaryEnabled()) {
                canaryTouchPending = true;
            }
        } catch (Throwable t) {
            StartupMetrics.warmStoppedBecause = "error:" + t.getClass().getSimpleName();
            FLog.warn("class pre-warming failed, continuing with vanilla startup: "
                    + t.getClass().getName() + ": " + t.getMessage());
        } finally {
            warmFinished.countDown();
        }
    }

    private void runPrefetch() {
        try {
            Path modsDir = null;
            try {
                modsDir = FMLPaths.MODSDIR.get();
            } catch (Throwable ignored) {
            }
            Path gameJar = CandidateList.findGameJar(System.getProperty("java.class.path", ""));
            List<Path> files = JarPrefetcher.jarFiles(gameJar, modsDir);
            BooleanSupplier stop = () -> stopping.get() || Thread.currentThread().isInterrupted();
            JarPrefetcher.Result result = JarPrefetcher.run(files,
                    FastStartupConfig.prefetchBudgetBytes(), FastStartupConfig.prefetchThreads(), stop);
            StartupMetrics.prefetchBytes.set(result.bytes());
            StartupMetrics.prefetchFiles.set(result.files());
            StartupMetrics.prefetchMs.set(result.ms());
            StartupMetrics.prefetchStoppedBecause = result.stoppedBecause();
            FLog.marker("PREFETCH", "enabled=true files=" + result.files()
                    + " bytes=" + result.bytes()
                    + " ms=" + result.ms()
                    + " stopped=" + result.stoppedBecause()
                    + " budgetBytes=" + FastStartupConfig.prefetchBudgetBytes()
                    + " uptimeMs=" + Uptime.nowMs());
        } catch (Throwable t) {
            StartupMetrics.prefetchStoppedBecause = "error:" + t.getClass().getSimpleName();
            FLog.warn("jar prefetch failed, continuing with vanilla startup: "
                    + t.getClass().getName() + ": " + t.getMessage());
        } finally {
            prefetchFinished.countDown();
        }
    }

    private void onFmlLoadComplete(FMLLoadCompleteEvent event) {
        try {
            FLog.marker("FML_LOAD_COMPLETE", "uptimeMs=" + Uptime.nowMs()
                    + " warmFinished=" + (warmFinished.getCount() == 0)
                    + " prefetchFinished=" + (prefetchFinished.getCount() == 0));
        } catch (Throwable ignored) {
        }
    }

    private void onServerStarted(ServerStartedEvent event) {
        stopAtMilestone("server-started");
    }

    /** Called from the client first tick; also drives the canary's positive control. */
    public void onClientReady() {
        try {
            stopAtMilestone("client-tick");
            tryTouchCanaryOnMainThread();
        } catch (Throwable t) {
            FLog.warn("client-ready hook failed: " + t.getClass().getSimpleName());
        }
    }

    /** Called every client tick; normally a no-op after the first tick. */
    public void onClientTick() {
        try {
            if (canaryTouchPending && !canaryTouchDone) {
                tryTouchCanaryOnMainThread();
            }
        } catch (Throwable ignored) {
        }
    }

    private void tryTouchCanaryOnMainThread() {
        if (!canaryTouchPending || canaryTouchDone) {
            return;
        }
        // Never initialise the canary while the warm pool may still be running:
        // the proof must show the warm phase saw it uninitialised.
        if (warmFinished.getCount() != 0) {
            return;
        }
        canaryTouchDone = true;
        canaryTouchPending = false;
        try {
            InitCanary.touch();
            FLog.marker("CANARY_PROOF", "warmPhaseInitialised=" + StartupMetrics.warmCanaryInitialised
                    + " warmPhaseWarmed=" + StartupMetrics.warmCanaryWarmed
                    + " afterMainThreadTouch=" + CanaryState.initialised
                    + " thread=" + Thread.currentThread().getName()
                    + " uptimeMs=" + Uptime.nowMs());
        } catch (Throwable t) {
            FLog.warn("canary proof skipped: " + t.getClass().getSimpleName());
        }
    }

    public void stopAtMilestone(String reason) {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        stopReason = reason;
        StartupMetrics.milestoneReason = reason;
        StartupMetrics.milestoneUptimeMs = Uptime.nowMs();
        FLog.marker("MILESTONE", "reason=" + reason + " uptimeMs=" + StartupMetrics.milestoneUptimeMs
                + " warmFinished=" + (warmFinished.getCount() == 0)
                + " prefetchFinished=" + (prefetchFinished.getCount() == 0));
    }

    public String statusLine() {
        return "stop=" + stopReason
                + " cores=" + FastStartupConfig.cores()
                + " warmThreads=" + StartupMetrics.warmThreads.get()
                + " | " + StartupMetrics.warmSummary()
                + " | " + StartupMetrics.prefetchSummary();
    }

    public boolean isStopping() {
        return stopping.get();
    }
}
