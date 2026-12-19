package dev.faststartup.warm;

import dev.faststartup.util.FLog;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Loads candidate classes without initialising them.
 *
 * <p>This is the central safety rule of the mod: every load uses
 * {@code Class.forName(name, false, loader)}. {@code false} means "load and
 * link, do not run the static initialiser". Running static initialisers on a
 * background thread would change initialisation order and could deadlock or
 * observe half-built state, so it is never done here - and the offline
 * self-test compiles a canary with an observable initialiser to prove it.
 *
 * <p>All work is bounded three ways: a class cap, a wall-clock budget and an
 * external stop flag driven by a game milestone. Every individual load is
 * wrapped in a catch-all, so one class that cannot be loaded (missing optional
 * dependency, bad class file, mixin target) counts as a failure and never
 * propagates.
 */
public final class ClassWarmer {

    public record Result(int considered, int warmed, int failed, long warmMs, String stoppedBecause,
                         int threads, boolean canaryInitialised, boolean canaryWarmed) {}

    private ClassWarmer() {}

    public static Result warm(List<CandidateList.Candidate> candidates, ClassLoader loader,
                              int maxClasses, long budgetMs, int threads,
                              BooleanSupplier externalStop, BooleanSupplier canaryState) {
        return warm(candidates, loader, maxClasses, budgetMs, threads, externalStop, canaryState, null);
    }

    public static Result warm(List<CandidateList.Candidate> candidates, ClassLoader loader,
                              int maxClasses, long budgetMs, int threads,
                              BooleanSupplier externalStop, BooleanSupplier canaryState,
                              String trackedClass) {
        long started = System.nanoTime();
        int cap = Math.max(0, Math.min(maxClasses, candidates.size()));
        int poolSize = Math.max(1, Math.min(threads, cap));
        AtomicInteger next = new AtomicInteger();
        AtomicInteger warmed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicLong deadline = new AtomicLong(started + Math.max(0L, budgetMs) * 1_000_000L);
        AtomicInteger loggedFailures = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean trackedWarmed = new java.util.concurrent.atomic.AtomicBoolean(false);
        String[] stopReason = {"complete"};

        if (cap == 0) {
            return new Result(0, 0, 0, 0L, "cap", poolSize, canaryState.getAsBoolean(), false);
        }

        Runnable worker = () -> {
            while (true) {
                if (externalStop.getAsBoolean()) {
                    stopReason[0] = "milestone";
                    return;
                }
                if (System.nanoTime() >= deadline.get()) {
                    stopReason[0] = "budget";
                    return;
                }
                int index = next.getAndIncrement();
                if (index >= cap) {
                    return;
                }
                // Interrupted means the game is shutting down or the milestone already
                // forced a stop; never keep churning.
                if (Thread.currentThread().isInterrupted()) {
                    stopReason[0] = "interrupted";
                    return;
                }
                CandidateList.Candidate candidate = candidates.get(index);
                try {
                    Class.forName(candidate.className(), false, loader);
                    warmed.incrementAndGet();
                    if (trackedClass != null && trackedClass.equals(candidate.className())) {
                        trackedWarmed.set(true);
                    }
                } catch (Throwable t) {
                    failed.incrementAndGet();
                    if (loggedFailures.getAndIncrement() < 5) {
                        FLog.warn("warm-failed class=" + candidate.className() + " reason="
                                + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : (":" + t.getMessage())));
                    }
                }
            }
        };

        if (poolSize == 1) {
            worker.run();
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
                Thread thread = new Thread(r, "faststartup-warm");
                thread.setDaemon(true);
                thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                return thread;
            });
            CountDownLatch done = new CountDownLatch(poolSize);
            for (int i = 0; i < poolSize; i++) {
                pool.execute(() -> {
                    try {
                        worker.run();
                    } finally {
                        done.countDown();
                    }
                });
            }
            try {
                // Bounded wait: the budget plus a small grace period. If the pool is
                // wedged in a class-load lock, give up and let the shutdown below
                // interrupt it; the daemon threads cannot hold the JVM open.
                long waitMs = Math.max(1_000L, budgetMs + 5_000L);
                if (!done.await(waitMs, TimeUnit.MILLISECONDS)) {
                    stopReason[0] = "watchdog";
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopReason[0] = "interrupted";
            }
            pool.shutdownNow();
        }

        long warmMs = (System.nanoTime() - started) / 1_000_000L;
        boolean canary = canaryState.getAsBoolean();
        String reason = stopReason[0];
        if ("complete".equals(reason)) {
            if (externalStop.getAsBoolean()) {
                reason = "milestone";
            } else if (next.get() >= cap) {
                reason = "cap";
            } else if (System.nanoTime() >= deadline.get()) {
                reason = "budget";
            }
        }
        int attempted = Math.min(next.get(), cap);
        return new Result(attempted, warmed.get(), failed.get(), warmMs, reason, poolSize, canary,
                trackedWarmed.get());
    }
}
