package dev.forbric.platform.neoforge.fabric;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The one place where the Fabric compatibility runtime is installed <b>in the game layer</b>.
 *
 * <h2>Why this class is separate from {@link FabricRuntimeHooks}</h2>
 * {@link FabricRuntimeHooks} installs the runtime from FML's mod lifecycle (P06,
 * {@code FMLConstructModEvent}). That is far too late: under the discovery-time
 * {@code IModFileReader} architecture a Fabric mod is a real FML mod in the game layer, and
 * Mixin selects its configs — running {@code IMixinConfigPlugin.onLoad} — while the game layer
 * is still being prepared. Sodium's plugin calls {@code FabricLoader.getInstance()} there, so
 * the first thing that must be true is that the bridge is already installed.
 *
 * <p>This class is the install entry point that the game layer can reach <em>before</em> any
 * Fabric mod code runs. It is invoked by {@link BridgeMixinPlugin}, which is
 * {@code plugin} of the {@code <modid>.forbric-bridge.mixins.json} config that the bootstrap
 * reader writes into every Fabric mod's overlay. Mixin calls a config's plugin from
 * {@code MixinProcessor.selectConfigs} (MixinProcessor.java:545) as the very first thing it
 * does for that config, and the bridge config is emitted before the mod's own configs, so
 * this runs before any Fabric mixin plugin — and, unlike the {@code @Mod} path, before the
 * first class has even been defined.
 *
 * <h2>Why this cannot be done any earlier</h2>
 * Every earlier candidate was measured, not guessed (see
 * {@code platform/bootstrap/src/main/java/dev/forbric/bootstrap/MixinOrderingWitness.java} for
 * the instrument that produced the numbers):
 * <ul>
 *   <li>FML's <i>early services</i> load into their own {@code URLClassLoader}
 *       ({@code FMLLoader.appendLoader}, FMLLoader.java:656). A static set there belongs to a
 *       different namespace than the game layer's {@code FabricBridge}, so it is invisible to
 *       a Fabric mod. Confirmed by reading and by the reader running in that loader today.</li>
 *   <li>{@code ClassProcessor.link} runs during construction of the transforming classloader
 *       (TransformingClassLoader.java:41, from FMLLoader.java:491) — genuinely before it is
 *       used — but at that instant {@code FMLLoader.currentClassLoader} is still the early
 *       services loader and the thread context class loader is a
 *       {@code ResourceMaskingClassLoader} (both measured at runtime). There is no handle to
 *       the game layer there at all.</li>
 *   <li>The {@code @Mod} dispatcher, and mod construction generally, run at P06 — after the
 *       first game-layer class load, which is exactly when Mixin selects configs
 *       ({@code Entrypoint.createMainMethodCallable}, Entrypoint.java:148).</li>
 * </ul>
 * The game layer is inert until a class is loaded from it, and the first such load is the one
 * that selects mixin configs. A mixin config's own plugin is therefore the earliest reachable
 * code in the game layer.
 *
 * <h2>Failure policy</h2>
 * Nothing here is swallowed. If the runtime cannot be built, {@link FabricCompatRuntime#bootstrap}
 * records the failure, clears {@link FabricBridge} and throws; Mixin logs the plugin failure and
 * the very next Fabric mod that queries the loader fails loudly with the recorded cause. A
 * half-installed loader is never observable.
 */
public final class GameLayerBootstrap {

    /** Guards repeated invocations from the (per-mod) bridge configs. */
    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean();

    private GameLayerBootstrap() {}

    /**
     * Installs the Fabric compatibility runtime if it is not installed yet.
     *
     * <p>Idempotent: every Fabric mod the bootstrap reader claims gets its own bridge mixin
     * config, and all of them call this. The second and later calls are no-ops, so the per-mod
     * configs cost nothing but a stack frame each.
     */
    public static void install() {
        FabricCompatRuntime existing = FabricCompatRuntime.instance();
        if (existing != null) {
            return;
        }
        if (!ATTEMPTED.compareAndSet(false, true)) {
            // Either another config is installing it right now (same thread, so impossible) or a
            // previous attempt failed and already reported itself. Re-running discovery would
            // only produce a second, less precise error.
            return;
        }

        // The game layer's loader defines only the packages its own modules declare; everything else
        // (org.lwjgl, fastutil, ...) is answered by the application loader and never reaches Mixin.
        // Let it define the launch-classpath packages that a registered mixin config targets, so a
        // Fabric mod's core/static mixins aimed at such a library class apply as they do on Knot.
        LaunchClasspathMixinPackages.install(GameLayerBootstrap.class.getClassLoader());

        String loaderName = GameLayerBootstrap.class.getClassLoader() == null
                ? "<bootstrap>"
                : GameLayerBootstrap.class.getClassLoader().getName();
        // ASCII on purpose: this line is the primary evidence that the install happened before
        // any Fabric mixin plugin, and the host logs System.out through a code page that mangles
        // non-ASCII text in captured server logs.
        System.out.println("[Forbric] INSTALL-GAME-LAYER: installing the Fabric compatibility runtime from"
                + " the game layer (triggered by the Forbric mixin config plugin, before any Fabric"
                + " mixin plugin); game-layer class loader=" + loaderName);

        FabricCompatRuntime runtime = FabricCompatRuntime.bootstrap(FabricRuntimeHooks.settingsFromFml());

        System.out.println("[Forbric] INSTALL-GAME-LAYER: done " + runtime);
    }
}
