package dev.forbric.platform.neoforge;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.forbric.adapter.FusionTraceRenderer;
import dev.forbric.adapter.LifecycleDispatcher;
import dev.forbric.adapter.LifecycleHook;
import dev.forbric.core.Framework;
import dev.forbric.core.Side;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

/**
 * First real Forbric platform host: boots the framework-neutral fusion core on
 * NeoForge 26.2.
 *
 * <p>Deliberately a plain mod rather than a replacement loader. The point of this
 * milestone is to prove the neutral adapter contract can be driven by a real
 * loader, which is a prerequisite for anything that actually fuses platforms.
 */
@Mod(ForbricNeoForge.MOD_ID)
public final class ForbricNeoForge {

    /** Mod id, shared with the metadata file and the event bridge. */
    public static final String MOD_ID = "forbric";

    /** Set {@code -Dforbric.verbose=true} to log every neutral hook body execution. */
    public static final boolean VERBOSE = Boolean.getBoolean("forbric.verbose");

    private static volatile NeoForgeAdapter adapter;

    /**
     * The physical side this host is actually running on.
     *
     * <p>Hardcoding {@link Side#DEDICATED_SERVER} here was wrong, and a real
     * client run is what exposed it: the value side-filters hook dispatch, so on
     * a client every {@code Side.CLIENT} hook -- including the
     * {@code FMLClientSetupEvent} half of node P10 and any Fabric client
     * entrypoint -- was silently dropped, while the log still claimed the
     * lifecycle was bridged. The ordering validation below was equally wrong,
     * because it was told to check the plan against the same wrong side.
     */
    private static Side detectSide() {
        String dist = String.valueOf(net.neoforged.fml.loading.FMLEnvironment.getDist());
        return dist.contains("CLIENT") ? Side.CLIENT : Side.DEDICATED_SERVER;
    }

    /** FML constructs this during GATHER/CONSTRUCT (node P06). */
    public ForbricNeoForge(IEventBus modEventBus) {
        NeoForgeAdapter created = new NeoForgeAdapter();
        Side side = detectSide();
        created.dispatchSide(side);

        // validate() enforces the §1.3 / §5 rules (no UNMAPPED, no UNSUPPORTED or
        // UNKNOWN as an implementation premise, no unobserved node, no duplicate
        // hook, non-empty capability table). A failure here is a real defect, but
        // it must not take the game down silently -- report and continue so the
        // rest of the lifecycle still produces evidence.
        String validation = "OK";
        try {
            created.validate();
        } catch (RuntimeException ex) {
            validation = "FAILED: " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        // NOTE: LifecycleDispatcher.of(adapter) *itself* invokes adapter.registerHooks()
        // and compiles the ordering constraints. Calling registerHooks() here as well
        // double-registers and is rejected as a duplicate (found in the first live run).
        LifecycleDispatcher dispatcher = null;
        String plan = "not created";
        try {
            dispatcher = LifecycleDispatcher.of(created);
            // checkOrdering's contract requires the sequence to contain only hooks
            // that may run on the given side (LifecycleDispatcher line 428). Passing
            // every registered hook while naming one side is a caller error and was
            // reported as one: the client-only FMLClientSetupEvent hook showed up as
            // a plan violation on every server run.
            List<LifecycleHook> planHooks = new ArrayList<>();
            for (LifecycleHook hook : created.registry().hooksOf(Framework.NEOFORGE)) {
                if (LifecycleDispatcher.appliesTo(hook.side(), side)) {
                    planHooks.add(hook);
                }
            }
            List<String> problems = dispatcher.checkOrdering(
                    Framework.NEOFORGE, side, planHooks);
            plan = problems.isEmpty() ? "OK" : problems.toString();
        } catch (RuntimeException ex) {
            plan = "FAILED: " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        adapter = created;

        System.out.println("[Forbric] adapter = " + created.framework()
                + "  validate() = " + validation
                + "  side = " + side);
        System.out.println("[Forbric] hooks=" + created.hookCount()
                + " dispatchOrder=" + created.registry().dispatchOrder(Framework.NEOFORGE));
        System.out.println("[Forbric] capabilities: provided=" + created.providedKinds().size()
                + " absent=" + created.absentKinds().size()
                + " absentKinds=" + created.absentKinds());
        System.out.println("[Forbric] declared-plan ordering vs LifecycleCatalog: " + plan);

        // Datagen is a separate FML entry path: DataServer -> net.minecraft.data.Main ->
        // DatagenModLoader -> GatherDataEvent. It never runs the normal P09/P10 lifecycle,
        // so Fabric's fabric-datagen entrypoints need an explicit bridge here.
        //
        // NeoForge posts GatherDataEvent on *the event bus of the mod whose data is being
        // generated*, not on a global bus. A listener installed only on this mod's bus would
        // therefore see only forbric's event and silently generate nothing for Fabric mods.
        // Register the same bridge on every already-discovered FML mod bus. The bridge itself
        // ignores buses whose mod has no fabric-datagen entrypoint, so this is not a per-mod
        // policy table and it remains generic when new mods are added.
        Set<IEventBus> datagenBuses = new HashSet<>();
        datagenBuses.add(modEventBus);
        for (net.neoforged.fml.ModContainer container : net.neoforged.fml.ModList.get().getSortedMods()) {
            IEventBus bus = container.getEventBus();
            if (bus != null) {
                datagenBuses.add(bus);
            }
        }
        for (IEventBus bus : datagenBuses) {
            bus.addListener(dev.forbric.platform.neoforge.fabric.FabricDataGenBridge::onServerGatherData);
            bus.addListener(dev.forbric.platform.neoforge.fabric.FabricDataGenBridge::onClientGatherData);
        }
    }

    /** The live adapter, or {@code null} before mod construction. */
    public static NeoForgeAdapter adapter() {
        return adapter;
    }

    /** Print the accumulated fusion trace. */
    public static void dumpTrace(String where) {
        NeoForgeAdapter current = adapter;
        if (current == null) {
            System.out.println("[Forbric] trace requested before adapter construction: " + where);
            return;
        }
        System.out.println("=========== FORBRIC FUSION TRACE (" + where + ") ===========");
        System.out.println(FusionTraceRenderer.renderWithTiming(current.trace()));
        System.out.println("----------- comparison form (matches probe vocabulary) -----------");
        System.out.println(FusionTraceRenderer.renderComparisonForm(current.trace()));
        System.out.println("=========== END FORBRIC FUSION TRACE ===========");
    }
}
