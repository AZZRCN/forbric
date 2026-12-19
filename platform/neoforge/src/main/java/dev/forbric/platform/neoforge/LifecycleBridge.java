package dev.forbric.platform.neoforge;

import java.util.concurrent.atomic.AtomicInteger;

import dev.forbric.core.LifecycleNode;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLConstructModEvent;
import net.neoforged.fml.event.lifecycle.FMLDedicatedServerSetupEvent;
import net.neoforged.fml.event.lifecycle.FMLLoadCompleteEvent;
import net.neoforged.fml.event.lifecycle.InterModEnqueueEvent;
import net.neoforged.fml.event.lifecycle.InterModProcessEvent;

/**
 * Bridges real FML lifecycle events into the framework-neutral fusion core.
 *
 * <p>Each handler does exactly one thing: tell the adapter which neutral node has
 * just been reached. All ordering, side filtering and trace production then
 * happen inside the neutral layer, which is what makes this a real integration
 * rather than a second implementation of the same logic.
 *
 * <p>{@code enqueueWork} is bridged where the platform offers it, so the neutral
 * trace records the deferred phase (P07) at the point the platform actually runs
 * it — which is a different thread from the dispatch, and therefore evidence, not
 * an assumption.
 *
 * <h2>Invocation counters (diagnostic, deliberately kept)</h2>
 * The first live run showed {@code FMLCommonSetupEvent.dispatch} reaching the
 * adapter twice, on two different threads. Two very different causes produce that
 * symptom — the listener being registered twice, versus FML posting the event once
 * per mod container — and they need opposite fixes. These counters plus the
 * container id make the distinction observable instead of guessable, so they stay
 * until the platform behaviour is settled.
 */
@EventBusSubscriber(modid = ForbricNeoForge.MOD_ID)
public final class LifecycleBridge {

    private static final AtomicInteger CONSTRUCT_CALLS = new AtomicInteger();
    private static final AtomicInteger COMMON_SETUP_CALLS = new AtomicInteger();
    private static final AtomicInteger SERVER_SETUP_CALLS = new AtomicInteger();
    private static final AtomicInteger CLIENT_SETUP_CALLS = new AtomicInteger();
    private static final AtomicInteger ENQUEUE_CALLS = new AtomicInteger();
    private static final AtomicInteger PROCESS_CALLS = new AtomicInteger();
    private static final AtomicInteger COMPLETE_CALLS = new AtomicInteger();

    private LifecycleBridge() {
    }

    private static void fire(LifecycleNode node, String event) {
        NeoForgeAdapter adapter = ForbricNeoForge.adapter();
        if (adapter == null) {
            System.out.println("[Forbric] " + event + " fired before adapter construction");
            return;
        }
        adapter.fire(node, event);
    }

    private static void trace(String handler, AtomicInteger counter, String container) {
        System.out.println("[Forbric] bridge " + handler
                + " invocation #" + counter.incrementAndGet()
                + " container=" + container
                + " thread=" + Thread.currentThread().getName());
    }

    @SubscribeEvent
    public static void onConstruct(FMLConstructModEvent event) {
        trace("onConstruct", CONSTRUCT_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P06, "FMLConstructModEvent.dispatch");
        event.enqueueWork(() -> fire(LifecycleNode.P07, "FMLConstructModEvent.enqueueWork"));
    }

    @SubscribeEvent
    public static void onCommonSetup(FMLCommonSetupEvent event) {
        trace("onCommonSetup", COMMON_SETUP_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P09, "FMLCommonSetupEvent.dispatch");
        event.enqueueWork(() -> fire(LifecycleNode.P09, "FMLCommonSetupEvent.enqueueWork"));
    }

    @SubscribeEvent
    public static void onDedicatedServerSetup(FMLDedicatedServerSetupEvent event) {
        trace("onDedicatedServerSetup", SERVER_SETUP_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P10, "FMLDedicatedServerSetupEvent.dispatch");
    }

    /**
     * The client half of node P10.
     *
     * <p>This was missing from the first version of the bridge, which only handled
     * the dedicated-server event. A real client run showed the consequence: P10
     * carried only the Fabric hook and no FML one, so the client branch of the
     * neutral lifecycle looked present when it was actually half-bridged.
     */
    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        trace("onClientSetup", CLIENT_SETUP_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P10, "FMLClientSetupEvent.dispatch");
    }

    @SubscribeEvent
    public static void onInterModEnqueue(InterModEnqueueEvent event) {
        trace("onInterModEnqueue", ENQUEUE_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P12, "InterModEnqueueEvent.dispatch");
    }

    @SubscribeEvent
    public static void onInterModProcess(InterModProcessEvent event) {
        trace("onInterModProcess", PROCESS_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P13, "InterModProcessEvent.dispatch");
    }

    @SubscribeEvent
    public static void onLoadComplete(FMLLoadCompleteEvent event) {
        trace("onLoadComplete", COMPLETE_CALLS, event.getContainer().getModId());
        fire(LifecycleNode.P14, "FMLLoadCompleteEvent.dispatch");
        ForbricNeoForge.dumpTrace("FMLLoadCompleteEvent");
    }
}
