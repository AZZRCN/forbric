package dev.forbric.platform.neoforge.fabric.transform;

import java.lang.reflect.Method;
import java.util.Optional;

import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

/**
 * Runtime registration of a Fabric mixin config into the host's Mixin engine, plus
 * the check that decides whether it actually took effect.
 *
 * <h2>The API exists</h2>
 *
 * <p>{@code org.spongepowered.asm.mixin.Mixins.addConfiguration(String)} is public in
 * the exact jar the host runs ({@code sponge-mixin-0.17.3+mixin.0.8.7.jar}, present in
 * the FML run log line 30), and FML itself uses it:
 * {@code MixinFacade.addMixins} calls {@code service.addMixinConfigContent(...)} followed
 * by {@code Mixins.addConfiguration(...)}.
 *
 * <h2>...but the window closes</h2>
 *
 * <p>{@code MixinProcessor.checkSelect} only re-runs config selection while the engine
 * has not yet transformed anything in the current phase. Verified against the running
 * 0.17.3 jar with {@code javap -p -c}:
 *
 * <pre>
 *   private void checkSelect(MixinEnvironment);
 *     0: getfield   currentEnvironment
 *     4: if_acmpeq   14                 // same environment -&gt; fall through
 *     8: invokespecial select(env); return
 *    14: invokestatic Mixins.getUnvisitedCount
 *    17: istore_2
 *    18: iload_2
 *    19: ifle        34                 // no unvisited configs -&gt; done
 *    22: getfield    transformedCount
 *    26: ifne        34                 // <b>any mixin already applied -&gt; done</b>
 *    29: invokespecial select(env)
 *    34: return
 * </pre>
 *
 * <p>FML drives Mixin into the {@code DEFAULT} phase from
 * {@code MixinFacade.finishInitialization} during {@code FMLLoader.create}, i.e. before
 * any mod is constructed and before Forbric can possibly know which Fabric mods exist.
 * By the time a NeoForge mod runs, game classes have been loading and being mixed for
 * seconds, so {@code transformedCount > 0} and a late {@code addConfiguration} is a
 * silent no-op. {@link #register} therefore <b>verifies</b> selection and reports
 * failure instead of pretending to have registered anything.
 *
 * <p>The supported route is the other one: make the Fabric jar an FML mod file during
 * discovery, so its configs are registered by {@code MixinFacade.addMixins} in the same
 * pass as NeoForge's own mods. See {@link FabricMixinConfig#toNeoForgeMixinsToml()}.
 */
public final class RuntimeMixinRegistrar {

    private RuntimeMixinRegistrar() {
    }

    /** A snapshot of the engine, enough to see whether late registration can work. */
    public record MixinState(String phase, int queuedConfigs, int registeredConfigs, boolean transformerVisible) {}

    /**
     * The result of one registration attempt.
     *
     * @param accepted  the config resource was readable and entered Mixin's queue
     * @param selected  the engine actually selected it for the current phase
     * @param detail    why, in either case
     */
    public record Registration(String configName, boolean accepted, boolean selected, String detail) {}

    /** Reads the current phase and queue sizes. Never throws. */
    public static MixinState state() {
        try {
            MixinEnvironment environment = MixinEnvironment.getCurrentEnvironment();
            return new MixinState(
                    environment == null ? "unknown" : environment.getPhase().toString(),
                    Mixins.getUnvisitedCount(),
                    Mixins.getConfigs().size(),
                    transformer() != null);
        } catch (Throwable t) {
            return new MixinState("unavailable: " + t, -1, -1, false);
        }
    }

    /**
     * Registers one mixin config and then forces a selection attempt to find out
     * whether it was really taken up.
     *
     * @param configName       the resource name as it appears in {@code fabric.mod.json}
     * @param configContent    the bytes of that resource, so the engine does not need it on the classpath
     * @param probeTargetClass a game class name; asking the transformer about it is what
     *                         triggers {@code checkSelect} without loading anything
     */
    public static Registration register(String configName, byte[] configContent, String probeTargetClass) {
        IMixinTransformer transformer = transformer();
        if (transformer == null) {
            return new Registration(configName, false, false,
                    "no active IMixinTransformer; Mixin is not initialised in this process");
        }

        String contentNote = injectConfigContent(configName, configContent);

        Mixins.addConfiguration(configName);

        Optional<Config> config = Mixins.getConfigs().stream()
                .filter(c -> c.getName().equals(configName))
                .findFirst();
        if (config.isEmpty()) {
            return new Registration(configName, false, false,
                    "Mixins.addConfiguration did not queue the config; Mixin could not read the resource "
                            + "(content injection: " + contentNote + ")");
        }

        // Force MixinProcessor.checkSelect to run for the current environment.
        MixinEnvironment environment = MixinEnvironment.getCurrentEnvironment();
        try {
            transformer.couldTransformClass(environment, probeTargetClass);
        } catch (Throwable t) {
            return new Registration(configName, true, false, "selection probe threw: " + t);
        }

        boolean stillQueued = Mixins.getConfigs().stream().anyMatch(c -> c.getName().equals(configName));
        if (stillQueued) {
            return new Registration(configName, true, false,
                    "queued but NOT selected: MixinProcessor.checkSelect only re-selects while "
                            + "transformedCount == 0 for the current phase (phase=" + environment.getPhase()
                            + ", queued=" + Mixins.getUnvisitedCount()
                            + "). Mixins registered this late are never applied. Content injection: " + contentNote);
        }

        return new Registration(configName, true, true,
                "selected for phase " + environment.getPhase() + ". Content injection: " + contentNote);
    }

    /**
     * Feeds the config bytes to FML's mixin service.
     *
     * <p>{@code FMLMixinService.addMixinConfigContent(String, byte[])} is public but lives in
     * {@code net.neoforged.fml.loading.mixin}, an FML-internal package, so this is done
     * reflectively and a failure is reported rather than thrown: if FML is on the module
     * path without opening that package, Mixin must instead find the resource through
     * the context classloader ({@code FMLMixinService.getResourceAsStream} already falls
     * back to it).
     */
    private static String injectConfigContent(String configName, byte[] content) {
        if (content == null) {
            return "skipped (no bytes supplied)";
        }
        IMixinService service = MixinService.getService();
        try {
            Method method = service.getClass().getMethod("addMixinConfigContent", String.class, byte[].class);
            method.invoke(service, configName, content);
            return "via " + service.getClass().getName() + ".addMixinConfigContent";
        } catch (NoSuchMethodException e) {
            return "no addMixinConfigContent on " + service.getClass().getName()
                    + "; the resource must be visible to the context classloader";
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "reflective injection failed (" + e + "); the resource must be visible to the context classloader";
        }
    }

    /** The active Mixin transformer, via public Mixin API first and FML internals second. */
    private static IMixinTransformer transformer() {
        try {
            MixinEnvironment environment = MixinEnvironment.getCurrentEnvironment();
            if (environment != null && environment.getActiveTransformer() instanceof IMixinTransformer active) {
                return active;
            }
        } catch (Throwable ignored) {
            // Fall through to the FML-internal accessor below.
        }

        try {
            IMixinService service = MixinService.getService();
            Method method = service.getClass().getMethod("getMixinTransformer");
            return (IMixinTransformer) method.invoke(service);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
