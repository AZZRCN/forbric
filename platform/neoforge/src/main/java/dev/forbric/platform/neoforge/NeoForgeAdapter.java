package dev.forbric.platform.neoforge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import dev.forbric.adapter.CapabilityBinding;
import dev.forbric.adapter.FusionContext;
import dev.forbric.adapter.FusionTrace;
import dev.forbric.adapter.HookRegistry;
import dev.forbric.adapter.LifecycleDispatcher;
import dev.forbric.adapter.LifecycleHook;
import dev.forbric.adapter.PlatformAdapter;
import dev.forbric.adapter.TraceEntry;
import dev.forbric.adapter.TraceMode;
import dev.forbric.core.Capability;
import dev.forbric.core.CapabilityKind;
import dev.forbric.core.Framework;
import dev.forbric.core.LifecycleCatalog;
import dev.forbric.core.LifecycleNode;
import dev.forbric.core.MappingStatus;
import dev.forbric.core.Side;

/**
 * The first real {@link PlatformAdapter}: binds the framework-neutral fusion core
 * to a running NeoForge.
 *
 * <h2>What this proves</h2>
 * The neutral dispatcher and hook registry were written with no dependency on
 * Minecraft or any loader. This class is the first thing that connects them to a
 * real platform, so that a neutral hook runs because a real FML event fired.
 *
 * <h2>Direction of control</h2>
 * The platform drives, the neutral model reacts: each real FML event calls
 * {@link #fire(LifecycleNode, String)}, which invokes exactly the neutral hooks
 * registered for that node. That keeps the neutral layer passive (it never polls
 * or schedules) and makes the resulting {@link FusionTrace} directly comparable
 * with runtime probe output.
 *
 * <h2>Milestone-1 scope (deliberately narrow, and honest about it)</h2>
 * Only capabilities the catalog marks {@code NATIVE} for NeoForge are bound to
 * real symbols; every other catalogued capability is registered {@code ABSENT}
 * with the catalog's own status as the reason. Nothing is claimed as implemented
 * that has not actually been wired to a real event.
 */
public final class NeoForgeAdapter implements PlatformAdapter {

    private final HookRegistry registry = HookRegistry.create();
    private final List<TraceEntry> entries = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger sequence = new AtomicInteger();

    /** Side this dispatch is running on; refined by the platform entry point. */
    private volatile Side dispatchSide = Side.DEDICATED_SERVER;

    /**
     * Trace sink. The platform event name is used verbatim as the hook id so the
     * neutral trace and the runtime probe log share one vocabulary.
     */
    private final FusionContext.FusionEventSink sink =
            (hookId, node, entrySide, thread, nanos) -> {
                int seq = sequence.incrementAndGet();
                entries.add(new TraceEntry(seq, Framework.NEOFORGE, node, hookId, thread, entrySide, nanos));
                System.out.println("FORBRIC_FUSION seq=" + seq
                        + " node=" + node
                        + " hook=" + hookId
                        + " thread=" + thread
                        + " side=" + entrySide);
            };

    @Override
    public Framework framework() {
        return Framework.NEOFORGE;
    }

    @Override
    public HookRegistry registry() {
        return registry;
    }

    /** Record which physical side this dispatch is on. */
    public void dispatchSide(Side side) {
        this.dispatchSide = side;
    }

    /** The side currently being dispatched. */
    public Side dispatchSide() {
        return dispatchSide;
    }

    /**
     * Derive the capability table from the catalog rather than hardcoding it.
     *
     * <p>A capability the catalog marks {@code NATIVE} for NeoForge is bound
     * {@code NATIVE}; anything else becomes {@code ABSENT} carrying the catalog's
     * own status. This keeps the five-state model authoritative and makes it
     * impossible for this file to silently claim more than the catalog supports.
     */
    @Override
    public Map<CapabilityKind, CapabilityBinding> bindings() {
        Map<CapabilityKind, CapabilityBinding> result = new EnumMap<>(CapabilityKind.class);
        for (CapabilityKind kind : CapabilityKind.values()) {
            Optional<Capability> declared = Capability.capabilityOf(Framework.NEOFORGE, kind);
            if (declared.isEmpty()) {
                continue;
            }
            Capability capability = declared.get();
            if (capability.status() == MappingStatus.NATIVE) {
                result.put(kind, CapabilityBinding.nativeOf(kind,
                        capability.symbol(),
                        capability.lifecycleNode(),
                        capability.side(),
                        "milestone 1: bound to the real NeoForge/FML symbol"));
            } else {
                result.put(kind, CapabilityBinding.absentOf(kind,
                        "catalog status is " + capability.status()
                                + "; not wired in milestone 1"));
            }
        }
        return result;
    }

    /**
     * Register one neutral hook per mod-loading node NeoForge genuinely exposes.
     *
     * <p>Hook ids equal the FML event names, so a neutral trace can be diffed
     * against {@code RuntimeProbeCli} output without a translation table.
     */
    @Override
    public void registerHooks() {
        register("FMLConstructModEvent.dispatch", LifecycleNode.P06, Side.COMMON);
        register("FMLConstructModEvent.enqueueWork", LifecycleNode.P07, Side.COMMON);
        register("FMLCommonSetupEvent.dispatch", LifecycleNode.P09, Side.COMMON);
        register("FMLCommonSetupEvent.enqueueWork", LifecycleNode.P09, Side.COMMON);
        register("FMLDedicatedServerSetupEvent.dispatch", LifecycleNode.P10, Side.DEDICATED_SERVER);
        register("FMLClientSetupEvent.dispatch", LifecycleNode.P10, Side.CLIENT);
        register("InterModEnqueueEvent.dispatch", LifecycleNode.P12, Side.COMMON);
        register("InterModProcessEvent.dispatch", LifecycleNode.P13, Side.COMMON);
        register("FMLLoadCompleteEvent.dispatch", LifecycleNode.P14, Side.COMMON);
    }

    private void register(String hookId, LifecycleNode node, Side side) {
        register(LifecycleHook.named(hookId, Framework.NEOFORGE, node, MappingStatus.NATIVE, side,
                () -> {
                    // The interesting part is that this body runs at all: it is a
                    // neutral callback triggered by a real platform event.
                    if (ForbricNeoForge.VERBOSE) {
                        System.out.println("[Forbric] neutral hook body ran: " + hookId);
                    }
                }));
    }

    /**
     * Invoked by the platform bridge when a real FML event fires.
     *
     * <p>Selection is by <b>exact hook id</b>, which is the join key between a
     * neutral hook and the platform event it represents. A node may legitimately
     * carry several hooks (for example P09 has both a dispatch-phase and a
     * deferred-phase hook), so invoking every hook on the node would run the wrong
     * ones. The first live run did exactly that and produced a doubled P09 trace;
     * the platform was correct, the selector was not.
     *
     * @param node          the neutral node this real event maps to
     * @param platformEvent the real event name, which must equal the hook id
     */
    public void fire(LifecycleNode node, String platformEvent) {
        Side side = dispatchSide;
        List<LifecycleHook> hooks = registry.hooksOfNode(node);
        if (hooks.isEmpty()) {
            System.out.println("[Forbric] " + platformEvent + " -> " + node
                    + " (no neutral hooks for this node)");
            return;
        }

        int invoked = 0;
        int idMismatch = 0;
        int sideFiltered = 0;
        for (LifecycleHook hook : hooks) {
            if (!hook.id().equals(platformEvent)) {
                idMismatch++;
                continue;
            }
            if (!LifecycleDispatcher.appliesTo(hook.side(), side)) {
                sideFiltered++;
                continue;
            }
            hook.invoke(new FusionContext(Framework.NEOFORGE, node, side, this, sink));
            invoked++;
        }

        if (invoked == 0) {
            System.out.println("[Forbric] " + platformEvent + " -> " + node
                    + " invoked nothing (hooks on node=" + hooks.size()
                    + ", id mismatch=" + idMismatch
                    + ", side-filtered=" + sideFiltered + ")");
        }
    }

    /** Everything observed so far, as a runtime trace. */
    public FusionTrace trace() {
        synchronized (entries) {
            return FusionTrace.of(new ArrayList<>(entries), TraceMode.RUNTIME);
        }
    }
}
