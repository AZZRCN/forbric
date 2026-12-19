package dev.faststartup.prefetch;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
// (no IOException import: every file error is deliberately swallowed per file)
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Reads whole jar files straight through into a discarded buffer.
 *
 * <p>This is page-cache pre-warming, not class loading: the OS reads the bytes
 * the loader will need from disk now, while FML is still working, instead of
 * demand-paging them later on the main thread. It deliberately reads the raw
 * file sequentially rather than opening the zip: the loader's cold cost is the
 * disk read, and decompressing every entry would burn CPU for no page-cache
 * benefit.
 *
 * <p>Bounded by a byte budget and a thread count; never throws to the caller.
 * Each file is handed to exactly one worker, so N threads never read the same
 * byte twice.
 */
public final class JarPrefetcher {

    public record Result(long bytes, int files, long ms, String stoppedBecause) {}

    private JarPrefetcher() {}

    public static List<Path> jarFiles(Path gameJar, Path modsDir) {
        List<Path> files = new ArrayList<>();
        if (gameJar != null && Files.isRegularFile(gameJar)) {
            files.add(gameJar);
        }
        if (modsDir != null && Files.isDirectory(modsDir)) {
            List<Path> modJars = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(modsDir, "*.jar")) {
                stream.forEach(modJars::add);
            } catch (Throwable ignored) {
            }
            modJars.sort(Comparator.comparing(p -> p.getFileName().toString()));
            files.addAll(modJars);
        }
        return files;
    }

    public static Result run(List<Path> files, long budgetBytes, int threads, BooleanSupplier stop) {
        long started = System.nanoTime();
        if (files.isEmpty() || budgetBytes <= 0) {
            return new Result(0L, 0, 0L, "nothing-to-do");
        }
        AtomicLong read = new AtomicLong();
        AtomicLong remaining = new AtomicLong(budgetBytes);
        AtomicLong filesRead = new AtomicLong();
        AtomicInteger nextFile = new AtomicInteger();
        String[] reason = {"complete"};
        int poolSize = Math.max(1, Math.min(threads, files.size()));

        Runnable task = () -> {
            ByteBuffer buffer = ByteBuffer.allocateDirect(64 * 1024);
            while (true) {
                if (stop.getAsBoolean()) {
                    reason[0] = "milestone";
                    return;
                }
                if (remaining.get() <= 0 || Thread.currentThread().isInterrupted()) {
                    return;
                }
                int index = nextFile.getAndIncrement();
                if (index >= files.size()) {
                    return;
                }
                Path file = files.get(index);
                filesRead.incrementAndGet(); // touched, even if the byte budget stops mid-file
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                    while (true) {
                        if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                            reason[0] = "milestone";
                            return;
                        }
                        long left = remaining.get();
                        if (left <= 0) {
                            return;
                        }
                        buffer.clear();
                        if (left < buffer.capacity()) {
                            buffer.limit((int) left);
                        }
                        int n = channel.read(buffer);
                        if (n < 0) {
                            break;
                        }
                        if (n == 0) {
                            continue;
                        }
                        read.addAndGet(n);
                        remaining.addAndGet(-n);
                    }
                } catch (Throwable ignored) {
                    // A jar we cannot read is not worth failing a launch over.
                }
            }
        };

        if (poolSize <= 1) {
            task.run();
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(poolSize, r -> {
                Thread thread = new Thread(r, "faststartup-prefetch");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
            try {
                for (int i = 0; i < poolSize; i++) {
                    pool.execute(task);
                }
                pool.shutdown();
                if (!pool.awaitTermination(Math.max(10_000L, budgetBytes / 1024L + 10_000L), TimeUnit.MILLISECONDS)) {
                    reason[0] = "watchdog";
                }
            } catch (Throwable ignored) {
            } finally {
                pool.shutdownNow();
            }
        }

        long ms = (System.nanoTime() - started) / 1_000_000L;
        return new Result(read.get(), (int) filesRead.get(), ms,
                read.get() >= budgetBytes ? "budget" : reason[0]);
    }
}
