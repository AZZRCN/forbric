package net.fabricmc.fabric.impl.networking;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Records which of the four channel-list dispatch branches actually run, and reports them at exit.
 *
 * <p>This exists because the four events share one seam and cannot be verified by inspecting the code: whether
 * the configuration branch fires at all depends on the host sending {@code minecraft:register} during
 * configuration, which is a fact about a real login. A silent branch would leave four constants wired but
 * never fired - the exact failure mode this project treats as worse than a refusal.
 *
 * <p>Counts only, one line per branch at first dispatch and a summary at JVM exit. No listener data, no
 * payload contents.
 */
public final class ChannelEventDispatchLog {
    private static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
    private static volatile boolean hookInstalled;

    private ChannelEventDispatchLog() {}

    /** @param branch one of play-server, config-server, play-client, config-client */
    public static void dispatched(String branch) {
        installHook();

        AtomicInteger counter = COUNTS.computeIfAbsent(branch, key -> new AtomicInteger());

        if (counter.incrementAndGet() == 1) {
            System.out.println("[Forbric] channel-events: first dispatch on branch " + branch);
        }
    }

    private static void installHook() {
        if (hookInstalled) {
            return;
        }

        synchronized (ChannelEventDispatchLog.class) {
            if (hookInstalled) {
                return;
            }

            hookInstalled = true;

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (COUNTS.isEmpty()) {
                    System.out.println("[Forbric] channel-events: NO branch fired this launch");
                    return;
                }

                StringBuilder text = new StringBuilder();

                COUNTS.forEach((branch, count) -> {
                    if (text.length() > 0) {
                        text.append(", ");
                    }

                    text.append(branch).append("=").append(count.get());
                });

                System.out.println("[Forbric] channel-events summary: " + text);
            }, "forbric-channel-events-summary"));
        }
    }
}