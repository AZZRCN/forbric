package dev.forbric.bootstrap;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.tree.ClassNode;

/**
 * Applies the Fabric class-tweaker {@code [transitive-]inject-interface} directives recorded by
 * {@link InterfaceInjectionIndex}, by adding the interfaces to the class node Mixin is about to be
 * handed.
 *
 * <h2>Why this position, and why it is not the access transformer</h2>
 *
 * <p>An access transformer is a <em>file</em>: FML reads it while it builds the class-processor set,
 * so its contents have to exist before discovery ends, and the discovery-time
 * {@code IModFileReader} is the last place that can write them (see
 * {@code AccessWidenerTranslation}). That mechanism can only change access flags.
 *
 * <p>An interface injection is a change to the {@code interfaces} array, to the generic
 * {@code Signature}, and (when the interface is a nested class) to {@code InnerClasses}. No access
 * transformer line can express any of the three — the deployed AT format's targets are
 * {@code FIELD, METHOD, CLASS}. It therefore has to run on the class node, and the only place a
 * Forbric-owned class node exists for a game class is the {@code ClassProcessor} SPI, which is
 * exactly where {@link MixinLayoutPreflight} already sits.
 *
 * <p>Ordering is deliberate: this runs {@link #runsBefore() before} {@code neoforge:mixin}, so the
 * injected interface is part of the class Mixin's {@code @Inject} targets and preprocessors see. A
 * Fabric mixin in the same mod may well cast a Minecraft object to a Fabric API interface that the
 * same class tweaker injected; if the injection happened after Mixin, that cast would be checked
 * against a class that no longer changes.
 *
 * <h2>Policy</h2>
 * <ul>
 *   <li>Default: inject on <b>every</b> transform pass the platform presents, and print every
 *       node-level injection naming the target, the interface and the directive it came from.</li>
 *   <li>{@code -Dforbric.bootstrap.interfaceInjection=ignore}: inject nothing, and enumerate every
 *       directive that was therefore not applied. Same shape as
 *       {@code -Dforbric.bootstrap.accessTransformer=ignore}.</li>
 *   <li>A failure inside {@link InterfaceInjectionIndex#apply} is <b>not</b> swallowed: it
 *       propagates out of {@code processClass}, which FML turns into a failed launch that names the
 *       class. A half-injected class is a lie about what it implements, and the mod that casts to
 *       the missing interface would fail much later with no attribution.</li>
 * </ul>
 *
 * <h2>Every pass, not the first pass</h2>
 *
 * <p>This processor used to remember which classes it had already handled and return
 * {@code NO_REWRITE} for the rest. That is not a valid optimisation for FML's protocol, because
 * {@code ClassTransformer.transform} builds a <b>fresh</b> {@code ClassNode} from the original bytes
 * at the start of every pass ({@code ClassTransformer.java:68-79}) and a class is presented more
 * than once; {@code ClassProcessor}'s javadoc says so in as many words. The second presentation on
 * this host is the reader pass FML's Mixin service takes through
 * {@code FMLClassBytecodeProvider.getClassNode} ({@code FMLClassBytecodeProvider.java:50}) ->
 * {@code TransformingClassLoader.buildTransformedClassNodeFor} ({@code TransformingClassLoader.java:69-71}),
 * i.e. {@code transform(bytes, name, "neoforge:mixin", ...)}, whose node is discarded. When the
 * reader pass came first, the "already handled" flag made the load pass return {@code NO_REWRITE},
 * {@code ClassTransformer.transform:121-123} returned the original bytes, and the class was defined
 * with <b>none</b> of its injected interfaces while the log had already printed success.
 *
 * <p>Measured over the whole deployed corpus by
 * {@code probe/evidence/ct-work/InjectionPassProof.java}, which drives these real FML classes: with
 * a reader pass first, 94 of 94 loadable directives vanish from the loaded class and 0 are
 * observable; with no reader pass, or with the reader pass nested inside the load pass, 94 of 94 are
 * observable. The surgery in {@link InterfaceInjectionIndex#apply} is idempotent, so re-running it on
 * every pass is the correct fix rather than a repeated workaround.
 *
 * <h2>The claim</h2>
 *
 * <p>{@link #afterProcessing} is the only point in this pipeline whose output is the class that gets
 * defined: FML calls it only for the classloading pass ({@code ClassTransformer.java:113-119}) and
 * writes the same node immediately afterwards. {@link InterfaceInjectionIndex#claim} turns that into
 * a claim that can fail: it checks every recorded directive against the node about to be written and
 * throws a named {@link IllegalStateException} - which FML turns into a failed launch naming the
 * class - rather than letting a class load that lies about what it implements. The loaded
 * {@code Class} itself is not observable from here and the code says so instead of pretending.
 */
public final class InterfaceInjectionProcessor implements ClassProcessor {

    /** Printed at every injection so the log carries the same token the evidence files grep for. */
    static final String TOKEN = "FORBRIC_INTERFACE_INJECTION";

    private static final ProcessorName NAME = new ProcessorName("forbric", "fabric_interface_injection");

    private static final AtomicInteger ANNOUNCED = new AtomicInteger();

    @Override
    public ProcessorName name() {
        return NAME;
    }

    /**
     * Before Mixin, and after the access transformer.
     *
     * <p>{@code runsAfter} is not set: declaring a relation the bootstrap cannot verify would be a
     * claim, not a fact. FML evaluates {@code handlesClass} for the whole list in order and then
     * {@code processClass} in that same order, and {@code AccessTransformerService} declares
     * {@code runsBefore() = MIXIN} as well; the relative order of the two is therefore FML's, and the
     * fact that matters here — this runs before Mixin — is declared.
     */
    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!InterfaceInjectionIndex.applying() || context.empty()) {
            return false;
        }
        String internalName = context.type().getInternalName();
        if (!InterfaceInjectionIndex.targets(internalName)) {
            return false;
        }
        if (ANNOUNCED.get() == 0 && ANNOUNCED.incrementAndGet() == 1) {
            Trace.info(TOKEN + " " + InterfaceInjectionIndex.describe());
        }
        return true;
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        String internalName = context.type().getInternalName();
        ClassNode node = context.node();
        if (node == null) {
            throw new IllegalStateException(TOKEN + ": class " + internalName
                    + " has " + InterfaceInjectionIndex.forClass(internalName).size()
                    + " recorded interface injection(s), but FML supplied no class node, so none of them"
                    + " can be applied. A Fabric mod that casts to those interfaces will fail later with"
                    + " no attribution; refusing here instead.");
        }
        if (node.name == null) {
            node.name = internalName;
        }
        // No per-class "already handled" set: every pass starts from a fresh ClassNode built from the
        // original bytes, so every pass needs the same surgery. See the class javadoc.
        java.util.List<String> added = InterfaceInjectionIndex.apply(internalName, "inject", node);
        // Observed on EVERY pass, including a pass that added nothing, because the claim is asserted
        // against the state the LAST pass left behind, and on this host the first pass is the one
        // whose node is thrown away.
        InterfaceInjectionIndex.observePass(internalName, "inject", node, added);
        return added.isEmpty() ? ComputeFlags.NO_REWRITE : ComputeFlags.SIMPLE_REWRITE;
    }

    /**
     * The claim, on the only pass whose output is the class that gets defined.
     *
     * <p>{@code ClassTransformer.transform} calls this at {@code ClassTransformer.java:113-119}, and
     * only when {@code upToTransformer == null} - the classloading pass - then writes the very node
     * this processor just saw at {@code ClassTransformer.java:125-126}. A reader pass, including the
     * nested one Mixin takes, never reaches here, which is exactly what makes this the right place to
     * assert: a success printed from a reader pass is what the original defect looked like.
     */
    @Override
    public void afterProcessing(AfterProcessingContext context) {
        String claim = InterfaceInjectionIndex.claim(context.type().getInternalName());
        if (claim != null) {
            Trace.info(claim);
        }
    }
}
