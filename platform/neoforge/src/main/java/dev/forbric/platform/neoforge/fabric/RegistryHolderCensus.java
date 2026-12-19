package dev.forbric.platform.neoforge.fabric;

import java.util.IdentityHashMap;
import java.util.Map;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;

/**
 * Opt-in census of {@code createIntrusiveHolder} references that were never registered.
 *
 * <h2>The defect this names</h2>
 *
 * <p>{@code MappedRegistry.freeze()} throws
 *
 * <pre>
 *   java.lang.IllegalStateException: Some intrusive holders were not registered:
 *     [Reference{null=[unregistered]}, ...]
 * </pre>
 *
 * <p>when its {@code unregisteredIntrusiveHolders} map still has entries. Both {@code Item} and
 * {@code Block} constructors create such a reference; the reference is bound when the object is
 * registered ({@code Registry.register}), so an unbound one means "an object was constructed but no
 * registry key was ever assigned to it". The crash message prints only {@code Reference{null=...}},
 * which names neither the registry nor the code that constructed the object. This class records the
 * construction site (registry key, value class, stack) and prints it at the start of the
 * {@code freeze()} that is about to throw.
 *
 * <p>It is deliberately <b>inert</b> without {@code -Dforbric.registryCensus=true}: no map is
 * allocated and no hook does anything. It names no mod and has no per-mod branch; it reports the
 * registry's own key, the value's class and the caller's stack, which is the metadata the host
 * already has.
 */
public final class RegistryHolderCensus {

    /** {@code -Dforbric.registryCensus=true} turns the census on. */
    public static final String PROP = "forbric.registryCensus";

    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty(PROP, "false"));

    /** How many caller frames to print per unbound holder. */
    private static final int FRAMES = 14;

    private record Creation(String registry, StackTraceElement[] trace) {}

    /** Keyed by the {@code Holder.Reference} identity the registry handed out. */
    private static final Map<Object, Creation> CREATED = new IdentityHashMap<>();

    private RegistryHolderCensus() {}

    public static boolean enabled() {
        return ENABLED;
    }

    /** Called from the RETURN of {@code MappedRegistry.createIntrusiveHolder}. */
    public static void created(Object registry, Object value, Object reference) {
        if (!ENABLED || reference == null) {
            return;
        }
        CREATED.put(reference, new Creation(registryName(registry),
                new Throwable().getStackTrace()));
    }

    /**
     * Called from the HEAD of {@code MappedRegistry.freeze}, i.e. before the host's own
     * unregistered-holder check throws.
     */
    public static void reportAtFreeze(Object registry, Map<?, ?> holders) {
        if (!ENABLED || holders == null || holders.isEmpty()) {
            return;
        }

        printAll(registry, holders, null);
    }

    /**
     * Reports the unregistered holders of one registry and clears them, so a freeze that follows
     * can proceed. Returns how many were dropped.
     *
     * <p>Only called by {@code BuiltInRegistryWindow} when a Fabric entrypoint has actually failed
     * in this process - the situation in which the objects can belong to a half-initialised mod that
     * Forbric chose not to abort for. In a healthy process this never runs and the host's own check
     * stays a real invariant.
     */
    public static int reportAndDrop(Object registry, Map<?, ?> holders, String reason) {
        if (holders == null || holders.isEmpty()) {
            return 0;
        }

        int count = printAll(registry, holders, reason);
        holders.clear();
        return count;
    }

    private static int printAll(Object registry, Map<?, ?> holders, String reason) {
        String key = registryName(registry);
        int unbound = 0;

        for (Map.Entry<?, ?> entry : holders.entrySet()) {
            Object reference = entry.getValue();

            if (reference instanceof Holder.Reference<?> ref && ref.isBound()) {
                CREATED.remove(reference);
                continue;
            }

            unbound++;
            Creation creation = CREATED.get(reference);

            System.out.println("[Forbric] FORBRIC-INTRUSIVE-HOLDER unregistered registry=" + key
                    + " value=" + classOf(entry.getKey())
                    + (reason != null ? " reason=" + reason : "")
                    + " createdIn=" + (creation != null ? creation.registry() : "unknown(created before census)"));

            if (creation != null) {
                StackTraceElement[] trace = creation.trace();
                int printed = 0;
                for (int i = 0; i < trace.length && printed < FRAMES; i++) {
                    // created() -> mixin handler -> MappedRegistry.createIntrusiveHolder -> caller...
                    if (i < 3) {
                        continue;
                    }
                    System.out.println("[Forbric]     at " + trace[i]);
                    printed++;
                }
            }
        }

        System.out.println("[Forbric] FORBRIC-INTRUSIVE-HOLDER count=" + unbound
                + " registry=" + key
                + (reason != null ? " dropped=" + unbound + " reason=" + reason : "")
                + " -- unregistered holders are objects constructed without a registry key");

        return unbound;
    }

    private static String registryName(Object registry) {
        try {
            if (registry instanceof Registry<?> r) {
                return r.key().identifier().toString();
            }
        } catch (Throwable ignored) {
            // fall through: a registry not in the root registry has no stable key here
        }
        return "unknown(" + (registry == null ? "null" : registry.getClass().getName()) + ")";
    }

    private static String classOf(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }
}
