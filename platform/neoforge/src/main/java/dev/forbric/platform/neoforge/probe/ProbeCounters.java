package dev.forbric.platform.neoforge.probe;

import java.util.concurrent.atomic.AtomicInteger;

/** Counters for the reload/overlay probes; kept outside the mixin package, which Mixin forbids referencing. */
public final class ProbeCounters {

    public static final AtomicInteger BARRIERS_CREATED = new AtomicInteger();
    public static final AtomicInteger OVERLAYS_SEEN = new AtomicInteger();
    public static final AtomicInteger BARRIERS_WAITED = new AtomicInteger();

    private ProbeCounters() {}
}