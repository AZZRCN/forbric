package dev.forbric.platform.neoforge.fabric;

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * The Mixin config plugin that puts the Fabric compatibility runtime into the game layer.
 *
 * <h2>What it is attached to</h2>
 * The bootstrap reader writes {@code <modid>.forbric-bridge.mixins.json} into every Fabric
 * mod's overlay and declares it as the mod file's <b>first</b> {@code [[mixins]]} entry. That
 * config declares no mixins; its only purpose is this plugin, named in the config's
 * {@code "plugin"} field.
 *
 * <h2>Why a config plugin is the earliest reachable hook</h2>
 * Mixin instantiates the config plugin and calls {@link #onLoad} as the first action of
 * {@code MixinConfig.onSelect} (MixinConfig.java:788-790), driven from
 * {@code MixinProcessor.selectConfigs} (MixinProcessor.java:545) on the first call to
 * {@code couldTransformClass}. Measured order for this host (FML 11.0.16, Mixin 0.8.7,
 * sodium 0.9.2):
 *
 * <pre>
 * Entrypoint.createMainMethodCallable:148  Class.forName("net.minecraft.server.Main", true, TCL)
 *   -&gt; ModuleClassLoader.loadClass:245
 *   -&gt; ClassProcessorSet.transformersFor:101 -&gt; FMLMixinClassProcessor.handlesClass:58
 *   -&gt; MixinProcessor.couldTransformClass:397 -&gt; lockAndSelect:437 -&gt; checkSelect:485
 *   -&gt; select:507 -&gt; selectConfigs:545
 *   -&gt; (this config first) MixinConfig.onSelect:790 -&gt; this.onLoad
 *   -&gt; (then the Fabric mod's own configs) ... -&gt; SodiumMixinPlugin.onLoad
 * </pre>
 *
 * so the install completes strictly before any Fabric mod's mixin plugin can ask the loader
 * anything, and before any class of the Fabric mod has been defined.
 *
 * <h2>Why the plugin class lives in the {@code forbric} module</h2>
 * Mixin resolves a plugin through {@code FMLClassProvider.findClass}, which is
 * {@code Class.forName(name, true, FMLLoader.getCurrentClassLoader())} — the transforming
 * classloader, i.e. the game layer. This class is therefore loaded and initialised by the
 * game layer, and it can call {@link GameLayerBootstrap} and
 * {@link FabricBridge} with no reflection at all. That is the whole point: the runtime object
 * it installs and the runtime object a Fabric mod later reads through
 * {@code FabricLoader.getInstance()} are the same static, in the same namespace.
 *
 * <h2>Deliberately inert elsewhere</h2>
 * Every other method of {@link IMixinConfigPlugin} is implemented as the most conservative
 * possible value. The config declares no mixins, so Mixin never calls
 * {@link #shouldApplyMixin}, {@link #preApply} or {@link #postApply} for it; the guard against
 * silently becoming a real transformation path is that {@link #getMixins()} returns an empty
 * list, not a fabricated one.
 */
public final class BridgeMixinPlugin implements IMixinConfigPlugin {

    /** No-arg constructor is required by {@code PluginHandle}; nothing to initialise. */
    public BridgeMixinPlugin() {}

    /**
     * Installs the Fabric compatibility runtime.
     *
     * <p>{@code mixinPackage} is the bridge config's own (unused) package. It is ignored on
     * purpose: this plugin must not react to the Fabric mod's package layout.
     */
    @Override
    public void onLoad(String mixinPackage) {
        GameLayerBootstrap.install();
    }

    /** No refmap: the bridge config declares no mixins, so there is nothing to remap. */
    @Override
    public String getRefMapperConfig() {
        return null;
    }

    /** Unreachable for this config (it declares no mixins); the honest default is "do not veto". */
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    /** Unreachable for this config. */
    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        // no mixins owned by this config
    }

    /** Never contributes a mixin; this is what keeps the bridge config from transforming anything. */
    @Override
    public List<String> getMixins() {
        return List.of();
    }

    /** Unreachable for this config. */
    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName,
            IMixinInfo mixinInfo) {
        // no mixins owned by this config
    }

    /**
     * Unreachable for this config - and this is a <b>measured</b> statement, not an assumption.
     *
     * <p>I wired cross-cutting detection in here (Mixin's own applicator is the only place that
     * sees a target class with every pass finished, and the bridge config is emitted for every
     * Fabric mod), and a counter in the callee reported that it is <b>never entered</b>. The reason
     * is {@code MixinInfo.postApply} (MixinInfo.java:1388-1400): it dispatches to
     * {@code this.plugin} - the plugin handle of the config that <em>owns that mixin</em> - and to
     * {@code this.parent} (the parent mixin config). A config plugin is therefore only ever called
     * for the mixins of its own config, and the bridge config declares no mixins. A mod that names
     * its own {@code plugin} (Sodium does) additionally replaces plugin selection for its configs.
     *
     * <p>Consequence, and the reason this method stays empty: a config plugin is the wrong lever
     * for a cross-cutting mixin fix. The correct lever is a ModLauncher
     * {@code ILaunchPluginService} registering for the {@code AFTER} phase <b>for reason
     * {@code "mixin"} only</b>. That reason is an exact hand-off from Mixin rather than a hope about
     * plugin ordering: Mixin's own launch plugin is named {@code "mixin"}
     * ({@code MixinLaunchPluginLegacy.name()}), and {@code LaunchPluginHandler
     * .offerClassNodeToPlugins} iterates same-phase plugins in {@code HashMap} order.
     *
     * <p>That plugin is <b>written but not buildable on this machine</b>:
     * {@code cpw.mods.modlauncher.serviceapi.ILaunchPluginService} is in no jar here - FML's loader
     * jar does not contain it, no modlauncher artifact is in the Gradle module cache, and a disk
     * search found none - so the interface cannot be compiled against offline. The source is kept
     * at {@code probe/dbg/packinit/ForbricMixinInitialiserPlugin.java.uncompiled}.
     */
    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName,
            IMixinInfo mixinInfo) {
        // no mixins owned by this config
    }
}
