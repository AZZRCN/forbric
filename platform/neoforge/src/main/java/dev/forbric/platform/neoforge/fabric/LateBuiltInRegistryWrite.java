package dev.forbric.platform.neoforge.fabric;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;

/**
 * Admits a <b>late</b> write into a frozen <b>built-in</b> registry, but only in a process where a
 * Fabric entrypoint already failed.
 *
 * <h2>The measured defect (2026-12-06, pack {@code my-biome-is-so-beautiful})</h2>
 *
 * <p>Four seconds after the player joined, the integrated server died ticking the player:
 *
 * <pre>
 * java.lang.ExceptionInInitializerError
 *   at kaleidoscope_tavern .../event/EffectEvent.playerTicking(EffectEvent.java:37)
 *   at ... Player.handler$...tickPost(Player.java:10766)
 *   Caused by: java.lang.IllegalStateException: Registry is already frozen
 *     (trying to add key ResourceKey[minecraft:mob_effect / kaleidoscope_tavern:slightly_tipsy])
 *     at MappedRegistry.validateWrite(MappedRegistry.java:83)
 *     at MappedRegistry.register(MappedRegistry.java:93)
 *     at Registry.registerForHolder(Registry.java:127)
 *     at kaleidoscope_tavern .../init/ModEffects.register(ModEffects.java:29)
 *     at kaleidoscope_tavern .../init/ModEffects.&lt;clinit&gt;(ModEffects.java:15)
 * </pre>
 *
 * <p>The mod's entrypoint was refused earlier (see {@code FLUID-TAG-2026-12-06.md}), so its
 * {@code ModEffects.register(...)} never ran during init. The class initialiser was deferred to the
 * first player tick, by which time {@code minecraft:mob_effect} was frozen by
 * {@code GameData.freezeData()}. On a Fabric host the same write happens during mod init, before any
 * freeze - Fabric leaves the built-in registries writable, which is exactly what
 * {@link BuiltInRegistryWindow} documents and relies on.
 *
 * <h2>Why admitting is safe <i>for this shape</i>, from the code rather than from preference</h2>
 *
 * <ul>
 *   <li>{@code MappedRegistry.validateWrite(key)} guards <b>one boolean</b>, {@code this.frozen}
 *       ({@code MappedRegistry.java:81-85}). There is no baked id table: {@code register} appends
 *       with {@code this.byId.size()} ({@code :88-92}), so existing ids do not move and the new id
 *       is deterministic.</li>
 *   <li>A <b>built-in</b> registry is not network-synchronised. {@code
 *       RegistrySynchronization.NETWORKABLE_REGISTRIES} is
 *       {@code RegistryDataLoader.SYNCHRONIZED_REGISTRIES} (dynamic registries only); the registry
 *       snapshot NeoForge retakes at freeze is for those. A built-in late append is therefore not a
 *       peer-sync change; every peer builds the same built-in list from the same mods in the same
 *       order and appends the same key in the same position.</li>
 *   <li>{@code freeze()} is idempotent ({@code if (this.frozen) return;}) and the write is a pure
 *       append.</li>
 *   <li>{@link BuiltInRegistryWindow}'s own contract: reopening a NeoForge-added freeze for a
 *       Fabric write "restores the condition the mod is written against"; Fabric hosts never close
 *       it.</li>
 * </ul>
 *
 * <p>The registry is left <b>unfrozen</b> after the admission ({@code reFrozen=false}), because
 * re-freezing can throw on intrusive holders the same aborted entrypoint left unbound
 * ({@code freeze()} -> "Some intrusive holders were not registered"); leaving it open is also what a
 * Fabric host does. The line says so, and it is printed once per key so a late write cannot be
 * silent.
 *
 * <h2>What is deliberately not done</h2>
 *
 * <p>No generic "swallow the throwable": this class does not catch a class-initialiser failure. It
 * removes the failure at its cause, and only for a built-in registry in a process that has already
 * lost a Fabric entrypoint. A healthy process keeps vanilla's freeze exactly; a late write in a
 * healthy process still throws vanilla's own {@code IllegalStateException}.
 */
public final class LateBuiltInRegistryWrite {

    /** The loud admission line. */
    public static final String ADMIT = "FORBRIC-REGISTRY-LATE-ADMIT";

    private static final java.util.Set<String> REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private LateBuiltInRegistryWrite() {}

    /**
     * Called from {@code MappedRegistry.register(int, ResourceKey, T, RegistrationInfo)} at HEAD,
     * only when that registry is currently frozen. Returns whether the write was admitted (the
     * registry is now unfrozen and the vanilla register may proceed).
     */
    public static boolean admit(MappedRegistry<?> registry, ResourceKey<?> key) {
        if (!isBuiltIn(registry)) {
            return false;
        }
        int failures;
        try {
            failures = FabricBridge.isInstalled() ? FabricBridge.get().failureCount() : 0;
        } catch (Throwable t) {
            return false;
        }
        if (failures <= 0) {
            return false;
        }
        try {
            registry.unfreeze(false);
        } catch (Throwable t) {
            System.out.println("[Forbric] " + ADMIT + "-FAILED key=" + key.identifier()
                    + " registry=" + registry.key().identifier() + " reason=unfreeze-threw:" + t);
            return false;
        }
        String from = caller();
        String reportKey = registry.key().identifier() + "/" + key.identifier();
        if (REPORTED.add(reportKey)) {
            System.out.println("[Forbric] " + ADMIT + " key=" + key.identifier()
                    + " registry=" + registry.key().identifier()
                    + " from=" + from
                    + " abortedEntrypoint=true failures=" + failures
                    + " action=unfreeze(false) reFrozen=false"
                    + " reason=built-in registry is not network-synchronised and validateWrite guards"
                    + " only the frozen boolean; the id is an append so existing ids do not move;"
                    + " re-freezing would throw on intrusive holders left unbound by the same aborted"
                    + " entrypoint, and a Fabric host leaves built-ins writable");
        }
        return true;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean isBuiltIn(MappedRegistry<?> registry) {
        try {
            Object root = BuiltInRegistries.REGISTRY;
            return ((Registry) root).getKey((Registry) registry) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String caller() {
        try {
            return StackWalker.getInstance().walk(frames -> frames
                    .map(f -> f.getClassName() + "#" + f.getMethodName())
                    .filter(s -> !s.startsWith("java.")
                            && !s.startsWith("jdk.")
                            && !s.startsWith("net.minecraft.")
                            && !s.startsWith("dev.forbric.")
                            && !s.startsWith("org.spongepowered."))
                    .findFirst()
                    .orElse("unknown"));
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
