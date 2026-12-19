package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.tree.ClassNode;

/**
 * Names the Fabric-mixin-versus-NeoForge-patch layout failure <b>before</b> Mixin applies anything.
 *
 * <h2>The failure this exists for</h2>
 * A real Fabric mod dies with
 * <pre>
 * Mixing server.LevelChunkMixin from fabric-lifecycle-events-v1.mixins.json into
 *   net.minecraft.world.level.chunk.LevelChunk
 * Caused by: InjectionError: Critical injection failure: Redirector onRemoveBlockEntity(...)
 *   failed injection check, (0/1) succeeded. Scanned 0 target(s). No refMap loaded.
 * </pre>
 * which names no Fabric mod, no Minecraft method, no displaced instruction, and no reason.
 *
 * <h2>How it is positioned, and why that position is the only one available</h2>
 * This is a {@link ClassProcessor} ordered {@link #runsBefore()} {@code neoforge:mixin}, the same
 * relation {@link MixinOrderingWitness} measures and asserts on every launch. FML evaluates
 * {@code handlesClass} for the whole processor list in order and then calls {@code processClass} in
 * that same order, so for any class this processor opts into, it is handed the <b>un-mixed</b>
 * NeoForge-patched {@link ClassNode} that Mixin is about to be given -- byte-for-byte the input
 * Mixin's injection points are matched against. The install point used by the bridge
 * ({@code BridgeMixinPlugin.onLoad}) cannot do this: it runs inside Mixin's config selection, when
 * no target class node exists yet.
 *
 * <h2>Policy</h2>
 * <ul>
 *   <li>{@code -Dforbric.mixin.preflight=report} (default): the full diagnosis is emitted before
 *       Mixin runs and the launch then proceeds exactly as it would have. Mixin still reports its
 *       own {@code InjectionError} for a required injector, so both messages are present and the
 *       platform's behaviour is unchanged.</li>
 *   <li>{@code fatal}: identical reporting, and then {@link LayoutMismatch} is thrown from
 *       {@code processClass}, so the launch stops at the diagnosis instead of continuing into
 *       Mixin. This is opt-in, not the default, and the reason is evidence, not taste: during
 *       development the matcher produced two false positives (Fabric API's
 *       {@code PlayerListMixin.hookOnPlayerConnect} and {@code GameTestServerMixin}, both of which
 *       do resolve in NeoForge's Minecraft -- verified with {@code javap}). A false positive in
 *       {@code fatal} mode turns a working launch into a failing one, which is precisely the
 *       trade this project exists to avoid, so the default can only add information.</li>
 *   <li>{@code off}: do nothing at all.</li>
 *   <li>An injector that is certain to inject zero callbacks and is <b>not</b> required is always
 *       reported as a WARN naming the Fabric API behaviour that will be missing. That is the case
 *       that would otherwise be completely silent.</li>
 *   <li>{@code SILENT_SLICE_DRIFT} is always a WARN: Mixin keeps going and the injector fires at a
 *       different instruction than the author wrote, which is a wrong answer rather than a crash.</li>
 *   <li>One line names the {@code @Overwrite}-versus-NeoForge report and whether it is current for
 *       the deployed build; see {@link OverwriteDiscardPointer}. That check is a build-time pass,
 *       so nothing of it is repeated here -- and the line never claims a clean result when the
 *       report is absent, stale or unverifiable.</li>
 * </ul>
 * Every decision is delegated to {@link MixinLayoutAnalysis}, which only ever concludes failure and
 * reports {@code UNSUPPORTED} otherwise, so in the default mode this processor cannot change a
 * launch outcome at all.
 */
public final class MixinLayoutPreflight implements ClassProcessor {

    /** Thrown when a Fabric injector cannot resolve against the class NeoForge's Minecraft ships. */
    public static final class LayoutMismatch extends RuntimeException {
        private static final long serialVersionUID = 1L;

        LayoutMismatch(String message) {
            super(message);
        }
    }

    static final String TOKEN = "FORBRIC_MIXIN_LAYOUT";

    private static final String PROP = "forbric.mixin.preflight";

    private static final ProcessorName NAME = new ProcessorName("forbric", "fabric_mixin_layout");

    private static final AtomicInteger CRASHES = new AtomicInteger();

    private final Set<String> handled = ConcurrentHashMap.newKeySet();
    private volatile boolean announced;

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (!enabled() || context.empty()) {
            return false;
        }
        String name = context.type().getClassName();
        if (!MixinLayoutIndex.targets(name) || handled.contains(name)) {
            return false;
        }
        handled.add(name);
        return true;
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        if (!enabled()) {
            return ComputeFlags.NO_REWRITE;
        }
        String className = context.type().getClassName();
        try {
            inspect(className, context.node());
        } catch (LayoutMismatch mismatch) {
            throw mismatch;
        } catch (Throwable t) {
            // The preflight must never be the reason a launch dies. If it cannot run, say so
            // once, loudly, and get out of the way.
            if (CRASHES.incrementAndGet() <= 5) {
                Trace.warn(TOKEN + " the layout preflight could not analyse " + className
                        + "; no diagnosis is available for it and the launch proceeds unchanged: " + t);
            }
        }
        return ComputeFlags.NO_REWRITE;
    }

    private void inspect(String className, ClassNode node) {
        if (node == null) {
            return;
        }
        if (!announced) {
            announced = true;
            Trace.info(TOKEN + " preflight armed: " + MixinLayoutIndex.size() + " injector binding(s) over "
                    + MixinLayoutIndex.targetClassCount() + " Minecraft class(es) from "
                    + MixinLayoutIndex.mixinClassCount() + " mixin class(es) in "
                    + MixinLayoutIndex.configCount() + " config(s); indexedWithFailures="
                    + MixinLayoutIndex.failureCount() + "; unresolvedParentChains="
                    + MixinLayoutIndex.unresolvedParentCount());
            if (MixinLayoutIndex.unresolvedParentCount() > 0) {
                Trace.warn(TOKEN + " " + MixinLayoutIndex.unresolvedParentCount() + " mixin config(s) could"
                        + " not have their `parent` chain resolved, so their inherited required/defaultRequire"
                        + " are the values the file itself carries and their fatal count may be UNDER-counted."
                        + " Mixin does resolve those chains; see the mixin-layout warnings above.");
            }
            if (MixinLayoutIndex.size() == 0) {
                Trace.warn(TOKEN + " the layout index is EMPTY, so no Fabric mixin can be diagnosed."
                        + " That is a split between the discovery-time reader (which fills the index)"
                        + " and this class processor (which reads it); they must be loaded by the same"
                        + " FML Early Services class loader.");
            }
            // The config census, added 2026-11-22 after a config left the index without a word and the
            // only symptom was a Mixin InjectionError in an unrelated-looking class. The identity is
            // declared == indexed + rejected + missing; every rejection is already named, once, by
            // `mixin-config: REJECTED` in the log this line sits in, and recorded in the ledger file.
            Trace.info(TOKEN + " mixin-config: " + MixinLayoutIndex.configCensus()
                    + " (every declared config is indexed, rejected by name, or missing by name;"
                    + " rejections also in .forbric/" + MixinLayoutIndex.MIXIN_CONFIG_REJECTED_FILE + ")");
            if (MixinLayoutIndex.rejectedCount() > 0) {
                Trace.warn(TOKEN + " " + MixinLayoutIndex.rejectedCount() + " mixin config(s) could not be"
                        + " read and are NOT covered by any repair, pin, retarget or disable decision."
                        + " Each one was named by a `mixin-config: REJECTED` line; Mixin itself may still"
                        + " load them, so an InjectionError from one of them is not a Forbric decision.");
            }
            if (!MixinLayoutIndex.accountingBalances()) {
                Trace.error(TOKEN + " the mixin-config census does NOT add up (" + MixinLayoutIndex.configCensus()
                        + "): a config was neither indexed nor named, which is exactly the silent absence"
                        + " this census exists to prevent. Treat every later mixin decision as incomplete.");
            }
            // The @Overwrite-versus-NeoForge change is a BUILD-TIME pass, not a class processor:
            // its A/B pair, corpus scan and method diff are all too expensive to run per launch.
            // All this launch side does is name the report that pass produced -- and refuse to
            // imply "we checked" when that report is absent or describes a different build.
            OverwriteDiscardPointer.announce(TOKEN);
        }

        List<MixinLayoutIndex.Candidate> candidates = MixinLayoutIndex.candidates(className);
        List<String> fatal = new ArrayList<>();
        for (MixinLayoutIndex.Candidate candidate : candidates) {
            // An injector the disable layer already removed from the overlay is not a launch problem. Without this
            // the preflight reports it FATAL from the ORIGINAL jar index and throws - measured 2026-10-25.
            if (isHandledElsewhere(candidate)) {
                continue;
            }

            MixinLayoutAnalysis.Detail detail = MixinLayoutAnalysis.analyse(node, candidate);
            switch (detail.result()) {
                case MATCHES:
                    break;
                case UNSUPPORTED:
                    break;
                case NO_TARGET:
                    if (candidate.effectiveRequire() > 0) {
                        fatal.add(report(candidate, className, detail, "FATAL"));
                    } else {
                        report(candidate, className, detail, "WARN");
                    }
                    break;
                case NEGATIVE_SLICE:
                    fatal.add(report(candidate, className, detail, "FATAL"));
                    break;
                case SILENT_SLICE_DRIFT:
                    report(candidate, className, detail, "WARN");
                    break;
                case DEAD_OVERLOAD_SELECTED: {
                    // If the opt-in repair has already repointed this selector, Mixin is NOT going to
                    // pick the dead member, and reporting FATAL (or even the dead-pick WARN) would
                    // contradict the config Mixin is actually reading. The index reads the mod's
                    // annotations and can never see a synthesised refmap, so it has to be told.
                    List<String> repointed = new ArrayList<>();
                    for (String selector : candidate.selectors()) {
                        if (MixinSelectorRepair.isRepaired(candidate.configEntry(), candidate.mixinClass(),
                                selector)) {
                            repointed.add(selector + " -> "
                                    + MixinSelectorRepair.repairedSelector(candidate.configEntry(),
                                            candidate.mixinClass(), selector));
                        }
                    }
                    if (!repointed.isEmpty()) {
                        Trace.info(TOKEN + " REPAIRED fabric mod '" + candidate.modId() + "' config "
                                + candidate.configEntry() + " mixin " + candidate.mixinDisplay()
                                + " @" + candidate.injectorKind() + " " + candidate.injectorName()
                                + candidate.injectorDesc() + System.lineSeparator()
                                + "    target class : " + className + System.lineSeparator()
                                + "    the bare-name selector was pinned before Mixin read the config, so"
                                + " the hook is NOT dead: " + repointed + System.lineSeparator()
                                + "    the preflight reads the mod's own annotations and cannot see a"
                                + " synthesised refmap; -D" + MixinSelectorRepair.PROP + " is on");
                        break;
                    }
                    // The pick is provably wrong. Whether Mixin THROWS for it is a separate, decidable
                    // question, answered by MixinLayoutAnalysis.deadMemberSatisfiesAllAts:
                    //   * proven silent (every @At resolves inside the dead member) -> WARN. Escalating
                    //     it would manufacture a launch failure Mixin does not produce, and this is the
                    //     case 7.1.14 records for sodium;
                    //   * not proven silent -> Mixin's own required-callback rule decides, as NO_TARGET.
                    // @At shapes this layer declines to resolve (HEAD/TAIL/RETURN) land in the second
                    // branch, so an unparsed hook can never be laundered into "clean".
                    List<MixinLayoutAnalysis.OverloadChoice> choices =
                            MixinLayoutAnalysis.repairs(node, candidate);
                    boolean provenSilent = !choices.isEmpty();
                    for (MixinLayoutAnalysis.OverloadChoice choice : choices) {
                        if (!MixinLayoutAnalysis.deadMemberSatisfiesAllAts(choice.mixinPicks(), candidate)) {
                            provenSilent = false;
                        }
                    }
                    if (!provenSilent && candidate.effectiveRequire() > 0) {
                        fatal.add(report(candidate, className, detail, "FATAL"));
                    } else {
                        report(candidate, className, detail, "WARN");
                    }
                    break;
                }
                case OVERLOAD_NOT_DECIDABLE:
                    // A genuine zero-match injector whose cause is the overload ambiguity rather
                    // than an absent instruction. Fatality is Mixin's own rule, unchanged.
                    if (candidate.effectiveRequire() > 0) {
                        fatal.add(report(candidate, className, detail, "FATAL"));
                    } else {
                        report(candidate, className, detail, "WARN");
                    }
                    break;
                case NO_AT_UNRESOLVED:
                    // Never clean and never a claim of loss: the injector exists and was NOT
                    // evaluated. Always a WARN, so it cannot change a launch outcome, and never
                    // silent, so it cannot be laundered into "verified".
                    report(candidate, className, detail, "WARN");
                    break;
                default:
                    break;
            }
        }
        if (!fatal.isEmpty() && fatal()) {
            StringBuilder message = new StringBuilder();
            message.append(TOKEN).append(": ").append(fatal.size())
                    .append(" Fabric mixin injector(s) cannot be applied to NeoForge's Minecraft; the")
                    .append(" launch would fail inside Mixin with an InjectionError that names none of this.")
                    .append(System.lineSeparator());
            for (String line : fatal) {
                message.append(System.lineSeparator()).append(line).append(System.lineSeparator());
            }
            message.append(System.lineSeparator())
                    .append("Cause: NeoForge's Minecraft is produced by applying neoforge-*.jar!patches/ to")
                    .append(" Minecraft's SOURCE and recompiling it (NeoForm pipeline, offline, before any")
                    .append(" class processor exists). Instruction layout therefore differs from the vanilla")
                    .append(" Minecraft these Fabric mixins were written against, and a Fabric mixin that")
                    .append(" selects an instruction by @At(target=...) or bounds it with @Slice is pinned to")
                    .append(" that layout.").append(System.lineSeparator())
                    .append("Nothing in Forbric can restore the vanilla layout without deleting NeoForge's")
                    .append(" own patches from Minecraft, so this is not a bootstrap defect and not a")
                    .append(" load-order problem. See probe/evidence/MIXIN-LAYOUT-BLOCKER-2026-10-06.md.")
                    .append(System.lineSeparator())
                    .append("Set -Dforbric.mixin.preflight=report to see these lines and still hand the mods")
                    .append(" to Mixin unchanged.");
            throw new LayoutMismatch(message.toString());
        } else if (!fatal.isEmpty()) {
            Trace.error(TOKEN + " " + fatal.size() + " injector(s) above are certain to inject zero"
                    + " callbacks and are required; Mixin will now fail on them."
                    + " (forbric.mixin.preflight=report: not throwing from the preflight)");
        }
    }

    /**
     * Whether a prior discovery pass already dealt with this injector (disabled or retargeted), read
     * from the shared files. The processor and the FML plugin layer do not share a class loader, so
     * file-backed keys are the loader-agnostic channel.
     */
    private static java.util.Set<String> handledKeys;

    private static boolean isHandledElsewhere(MixinLayoutIndex.Candidate candidate) {
        java.util.Set<String> keys = handledKeys;

        if (keys == null) {
            keys = new java.util.HashSet<>();
            try {
                java.nio.file.Path dir = GameDirectory.resolve();
                if (dir != null) {
                    for (String file : new String[] {
                            MixinHookDisable.MIXIN_DISABLED_FILE,
                            MixinRelocatedCallEdge.MIXIN_RETARGETED_FILE}) {
                        java.nio.file.Path path = dir.resolve(".forbric").resolve(file);
                        if (!java.nio.file.Files.isRegularFile(path)) {
                            continue;
                        }
                        for (String line : java.nio.file.Files.readAllLines(path,
                                java.nio.charset.StandardCharsets.UTF_8)) {
                            if (!line.isBlank()) {
                                // The ledger now carries the census class and the deciding fact after
                                // the key (mod|class|handler|CLASS|fact); the key is still the first
                                // three fields, so both the old and the new line shapes work.
                                String[] fields = line.trim().split("\\|", 5);
                                if (fields.length >= 3) {
                                    keys.add(fields[0] + "|" + fields[1] + "|" + fields[2]);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Trace.warn(TOKEN + " could not read the handled-injector lists (" + t + ")");
            }
            handledKeys = keys;
        }

        return keys.contains(candidate.modId() + "|" + candidate.mixinClass() + "|" + candidate.injectorName());
    }
    private String report(MixinLayoutIndex.Candidate candidate, String className,
            MixinLayoutAnalysis.Detail detail, String level) {
        List<String> lines = new ArrayList<>();
        lines.add(TOKEN + " " + level + " fabric mod '" + candidate.modId() + "' config "
                + candidate.configEntry() + " mixin " + candidate.mixinDisplay()
                + " @" + candidate.injectorKind() + " " + candidate.injectorName() + candidate.injectorDesc());
        lines.add("    target class : " + className);
        lines.add("    method       : " + candidate.selectors());
        lines.add("    injection pt : " + detail.atDescription());
        if (!candidate.slices().isEmpty()) {
            lines.add("    slice        : " + MixinLayoutAnalysis.describeSlice(candidate.slices().get(0)));
        }
        lines.add("    require      : " + candidate.effectiveRequire() + " (config required="
                + candidate.configRequired() + ")  matches=" + detail.matches());
        if (candidate.constantSelector()) {
            lines.add("    selector     : constant = @Constant(...) -- MixinExtras' own selector path,"
                    + " NOT Mixin's @At; this preflight does not resolve it");
        }
        lines.add("    reason       : " + detail.explanation());
        String rendered = String.join(System.lineSeparator(), lines);
        if ("FATAL".equals(level)) {
            Trace.error(rendered);
        } else {
            Trace.warn(rendered);
        }
        return rendered;
    }

    private static boolean enabled() {
        String mode = System.getProperty(PROP, "report").toLowerCase(Locale.ROOT);
        return !mode.equals("off") && !mode.equals("false") && !mode.equals("none");
    }

    /**
     * Whether a confirmed failure also stops the launch. Default {@code false}; see the class
     * javadoc for why the safer default was chosen over the more dramatic one.
     */
    private static boolean fatal() {
        String mode = System.getProperty(PROP, "report").toLowerCase(Locale.ROOT);
        return mode.equals("fatal") || mode.equals("throw");
    }

    @Override
    public String toString() {
        return "forbric fabric-mixin layout preflight (" + NAME + ", " + (enabled() ? (fatal() ? "fatal" : "report")
                : "off") + ")";
    }
}
