package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Type;

/**
 * Measures (and guards) the ordering that decides where the Fabric compatibility runtime can be
 * installed. It transforms nothing; it is consulted, it records, it returns {@code false}.
 *
 * <h2>What it is for</h2>
 * The report in {@code JE26.2-lifecycle-interface-map.md} needs the real order of
 * <blockquote>
 * {@code FMLLoader.create} → {@code buildTransformingLoader} → {@code ClassProcessor.link} →
 * Mixin config selection → the first Fabric mixin plugin → {@code @Mod} construction
 * </blockquote>
 * and "the real order" must come from the running host, not from reading FML. This processor is
 * the instrument: FML calls it from {@code ClassProcessorSet.transformersFor}
 * (ClassProcessorSet.java:88-106), which is on the path of <em>every</em> class the transforming
 * classloader considers, and it is ordered before {@code neoforge:mixin} so it is asked before
 * Mixin is given a chance to select anything.
 *
 * <h2>What it measured on FML 11.0.16 / Mixin 0.8.7 (26.2, dedicated server, sodium 0.9.2)</h2>
 * <pre>
 * [FORBRIC_SHIM] link() processorOrder=[neoforge:neoforge_dev_dist_cleaner, neoforge:computing_frames,
 *     neoforge:runtime_enum_extender, forbric:bridge_bootstrap, neoforge:access_transformer,
 *     neoforge:mixin, neoforge:simple_processors_default, ...]
 *     fmlCurrentClassLoader=ResourceMaskingClassLoader@... tcc=ResourceMaskingClassLoader@...
 *     bytecodeProviderLoader=jdk.internal.loader.ClassLoaders$AppClassLoader@...
 * [FORBRIC_SHIM] handlesClass #1 net.minecraft.server.Main
 *     currentClassLoader=TransformingClassLoader@... tcc=TransformingClassLoader@...
 * </pre>
 * Two conclusions follow, and both are load bearing for
 * {@code dev.forbric.platform.neoforge.fabric.GameLayerBootstrap}:
 * <ol>
 *   <li>{@code link} really is called before the transforming classloader is ever used, but at
 *       that moment there is <b>no handle to the game layer</b>: both
 *       {@code FMLLoader.getCurrentClassLoader()} and the thread context class loader are still
 *       the pre-game-layer loaders. {@code link} therefore cannot install anything that a
 *       Fabric mod could see, which is why the install does not live there.</li>
 *   <li>By the time {@code handlesClass} first runs, the game layer exists, but the class being
 *       loaded is {@code net.minecraft.server.Main} — i.e. the very class load that is
 *       <em>about to</em> make Mixin select configs. Loading another class from here would
 *       re-enter {@code MixinProcessor} and select configs before the bridge existed. The
 *       install must therefore happen from inside Mixin's own config selection, which is what
 *       the bridge mixin config's plugin does.</li>
 * </ol>
 *
 * <h2>Loading namespace</h2>
 * This class is loaded by FML's "FML Early Services" {@code URLClassLoader}
 * ({@code FMLLoader.appendLoader}, FMLLoader.java:656), because
 * {@code ServiceLoaderUtil.loadServices(launchContext, ClassProcessor.class, ...)} runs at
 * FMLLoader.java:449 while that loader is the thread context class loader. Its statics are
 * <b>not</b> the game layer's statics, which is exactly why it cannot install the bridge and
 * why it must reach the game layer by class loader, never by type.
 */
public final class MixinOrderingWitness implements ClassProcessor {

    /** Set to {@code false} to silence the per-launch classification entirely. */
    private static final String PROP_ENABLED = "forbric.bootstrap.witness";

    private static final ProcessorName NAME = new ProcessorName("forbric", "bridge_bootstrap");

    private volatile boolean firstClassReported;

    @Override
    public ProcessorName name() {
        return NAME;
    }

    /**
     * Be consulted before FML's Mixin processor.
     *
     * <p>{@code FMLMixinClassProcessor.handlesClass} (FMLMixinClassProcessor.java:58) is what
     * drives {@code MixinProcessor.lockAndSelect} and therefore mixin config selection. Being
     * earlier is the property this witness exists to measure, and being earlier is also what
     * makes the measurement trustworthy: the first {@code handlesClass} it observes happens
     * before Mixin has been asked about that same class.
     */
    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!enabled()) {
            return false;
        }
        if (!firstClassReported) {
            firstClassReported = true;
            Trace.shim("first handlesClass " + context.type().getClassName()
                    + " empty=" + context.empty()
                    + " fmlCurrentClassLoader=" + describe(currentGameLayerClassLoader())
                    + " tcc=" + describe(Thread.currentThread().getContextClassLoader())
                    + " -> this is the class load whose mixin selection runs next");
        }
        return false;
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        // Unreachable: handlesClass always returns false.
        return ComputeFlags.NO_REWRITE;
    }

    /**
     * Records the link-time facts: the processor order (our only guarantee) and the loader
     * identities (the reason the install cannot happen here).
     */
    @Override
    public void link(LinkContext context) {
        if (!enabled()) {
            return;
        }
        List<String> order = new ArrayList<>();
        for (ProcessorName name : context.processors().keySet()) {
            order.add(name.toString());
        }
        int self = order.indexOf(NAME.toString());
        int mixin = order.indexOf(ClassProcessorIds.MIXIN.toString());

        Trace.shim("link() processorOrder=" + order
                + " fmlCurrentClassLoader=" + describe(currentGameLayerClassLoader())
                + " tcc=" + describe(Thread.currentThread().getContextClassLoader())
                + " bytecodeProviderLoader=" + describe(context.bytecodeProvider().getClass().getClassLoader()));
        Trace.shim("link() ordering: self=" + self + " mixin=" + mixin
                + (self >= 0 && mixin >= 0 && self < mixin
                        ? " (before Mixin: OK; the install point must not depend on this, but the measurement does)"
                        : " (NOT before Mixin: the measurement's premise is broken)"));

        if (self < 0 || mixin < 0 || self >= mixin) {
            throw new IllegalStateException(
                    "Forbric's bridge-bootstrap class processor is not ordered before FML's Mixin processor:"
                            + " self=" + self + " mixin=" + mixin + " order=" + order
                            + ". The Mixin ordering premise used to explain when a Fabric mod can first query the"
                            + " loader no longer holds for this FML build; re-measure before trusting the"
                            + " install point.");
        }
    }

    private static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(PROP_ENABLED, "true"));
    }

    private static ClassLoader currentGameLayerClassLoader() {
        try {
            FMLLoader loader = FMLLoader.getCurrentOrNull();
            return loader == null ? null : loader.getCurrentClassLoader();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String describe(ClassLoader loader) {
        if (loader == null) {
            return "<null>";
        }
        return loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
    }

    @Override
    public String toString() {
        return "forbric mixin ordering witness (" + NAME + ")";
    }

    /** Keeps the SPI's ASM type on the compile classpath; see the build's compileOnly ASM dependency. */
    @SuppressWarnings("unused")
    private static void asmTypeWitness(Type type) {}
}
