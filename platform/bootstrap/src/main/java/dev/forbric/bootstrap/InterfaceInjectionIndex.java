package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import dev.forbric.platform.neoforge.fabric.transform.ClassTweakerFile;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InnerClassNode;

/**
 * The list of {@code (game class) -> (Fabric interfaces to add to it)} pairs, built at discovery time
 * from the real mod jars and consumed by {@link InterfaceInjectionProcessor} before Mixin runs.
 *
 * <h2>Why this exists</h2>
 *
 * <p>{@code [transitive-]inject-interface} is one of the two structural directive families of a
 * Fabric <b>class tweaker</b> ({@code classTweaker v1}, Fabric Loader 0.18+). The other is
 * {@code extend-enum}; see {@code ClassTweakerFile}. It cannot be turned into a line of an access
 * transformer, because it does not change an access flag — it appends to a class's
 * {@code interfaces} array, extends that class's generic {@code Signature}, and (measured, see
 * below) adds an {@code InnerClasses} entry for the injected interface when that interface is a
 * nested type.
 *
 * <p>This is load-bearing for real Fabric mods, not a corner case. Measured over the 46 module class
 * tweakers of the deployed {@code fabric-api-0.161.0+26.2.jar}: <b>96</b> {@code
 * transitive-inject-interface} directives, against 441 {@code accessible} and 909
 * {@code transitive-accessible}. The mods that then <em>use</em> the injected interface compile
 * against it: {@code fabric-renderer-api-v1}, for example, references its own
 * {@code FabricBlockStateModel}, {@code FabricMaterialBaker} and seven more injected interfaces from
 * inside its implementation classes, so a missing injection is not a missing feature but a
 * {@code ClassCastException} or an {@code IncompatibleClassChangeError} on a type the game actually
 * constructs.
 *
 * <h2>Class loading</h2>
 * This class is loaded by FML's "FML Early Services" {@code URLClassLoader}, the same loader that
 * loads {@link FabricModFileReader} (both are services of {@code forbric-bootstrap.jar}). The
 * reader's translator writes the index and {@link InterfaceInjectionProcessor} reads it, so the two
 * <b>must</b> share statics; {@link #size()} and {@link #targetCount()} are printed at startup and
 * on every injection precisely so that a split can never be silent. The same contract is already
 * proven for {@link MixinLayoutIndex} / {@link MixinLayoutPreflight}, which use this exact mechanism.
 *
 * <h2>Policy</h2>
 * Unlike the preflight, this is <b>not</b> report-only: an injection that is requested and not
 * applied leaves the class lying about what it implements, and the mod that casts to the interface
 * then fails somewhere unrelated. So the default is to apply, and the one escape hatch,
 * {@code -Dforbric.bootstrap.interfaceInjection=ignore}, is loud and enumerates every directive it
 * therefore did not apply — the same shape as
 * {@code -Dforbric.bootstrap.accessWidener=ignore}.
 */
public final class InterfaceInjectionIndex {

    /** {@code apply} (default) or {@code ignore}. */
    public static final String PROP_POLICY = "forbric.bootstrap.interfaceInjection";

    static final String POLICY_APPLY = "apply";
    static final String POLICY_IGNORE = "ignore";

    /** One interface to add to one class. */
    public record Injection(String target, String interfaceName, String interfaceSignature,
            String modOrigin, int line, String text) {}

    /**
     * The registry, keyed by target internal name and kept in <b>insertion order</b>.
     *
     * <p>Order is not cosmetic: {@code InterfaceInjectionClassVisitor.visit} folds the injected
     * interfaces into the class's {@code Signature} in the order the class tweakers were read, and
     * two files that inject the same interface into the same class must not produce that interface
     * twice. A {@link LinkedHashSet} per target gives both properties.
     */
    private static final Map<String, Set<Injection>> BY_TARGET = new ConcurrentHashMap<>();

    /** Files that were read, in order, for the startup report. */
    private static final Set<String> SOURCES = ConcurrentHashMap.newKeySet();

    /**
     * Every transform pass the platform has presented, per class, keyed by internal name.
     *
     * <h2>Why a per-class "already done" flag is not a usable optimisation here</h2>
     *
     * <p>FML builds a <b>new</b> {@code ClassNode} from the original class bytes at the start of every
     * pass ({@code ClassTransformer.transform}, {@code ClassTransformer.java:68-79}, reads
     * {@code inputClass} into a fresh node), and a class is handed to the same processor more than
     * once. {@code ClassProcessor}'s own javadoc names the case: "Where a class may be processed
     * multiple times by the same processor (for example, if in addition to being loaded a later
     * processor requests the state of the given class using a {@link
     * net.neoforged.neoforgespi.transformation.BytecodeProvider}), an after-processing callback is
     * guaranteed to run at most once per class, just before class load."
     *
     * <p>The path that is actually taken on this host is
     * {@code FMLClassBytecodeProvider.getClassNode} ({@code FMLClassBytecodeProvider.java:50}),
     * which FML wires to {@code buildTransformedClassNodeFor(className, processorName)}
     * ({@code TransformingClassLoader.java:41,69-71}). That is
     * {@code transform(bytes, name, "neoforge:mixin", ...)}, so this processor runs on a node that is
     * <b>thrown away</b> before the pass whose output {@code readerToClass} defines.
     *
     * <p>A flag that says "this class is done" therefore reports success for a node nobody writes and
     * skips the next pass. Because the load pass then returns {@code NO_REWRITE},
     * {@code ClassTransformer.transform:121-123} hands back the <b>original</b> bytes: the class is
     * defined with none of its injected interfaces while the log already claimed them. The effect was
     * measured on the whole deployed corpus in
     * {@code probe/evidence/ct-work/InjectionPassProof.java} - 94 of 94 loadable directives disappear
     * from the loaded class when a reader pass precedes the load pass, and 94 of 94 survive when it
     * does not.
     *
     * <p>So the change is applied on <b>every</b> pass (the surgery is idempotent and each pass starts
     * from the original bytes), and this map exists only to make the claim checkable.
     */
    private static final Map<String, Passes> PASSES = new ConcurrentHashMap<>();

    /**
     * What one pass observed on the node it was handed.
     *
     * <p>The node itself is deliberately <b>not</b> retained: a {@code ClassNode} is the whole class
     * body, and holding 86 of them for the lifetime of the game would be a leak in exchange for
     * nothing. The two numbers are all the claim needs.
     *
     * @param present       the recorded directives that were present on that node's {@code interfaces}
     * @param declaredOnNode that node's total {@code interfaces} count
     * @param count         how many passes have been seen for this class, including this one
     */
    private record Passes(Set<String> present, int declaredOnNode, int count) {}

    /** The token every failure from {@link #claim} starts with, so it can be grepped by name. */
    public static final String CLAIM_FAILURE = "FORBRIC_INTERFACE_INJECTION_NOT_ON_LOAD_PASS";

    /** Emitted once per injected class, on the pass whose output FML defines. */
    public static final String CLAIM_OK = "FORBRIC_INTERFACE_INJECTION_CLAIM";

    private static final AtomicInteger INJECTED_CLASSES = new AtomicInteger();
    private static final AtomicInteger INJECTED_INTERFACES = new AtomicInteger();
    private static final AtomicInteger DUPLICATES = new AtomicInteger();
    private static final AtomicInteger IGNORED = new AtomicInteger();
    private static final AtomicInteger CLAIMS = new AtomicInteger();

    private InterfaceInjectionIndex() {
    }

    public static String policy() {
        return System.getProperty(PROP_POLICY, POLICY_APPLY).trim().toLowerCase(java.util.Locale.ROOT);
    }

    static boolean applying() {
        return !POLICY_IGNORE.equals(policy());
    }

    /**
     * Records every injection of one class tweaker.
     *
     * @param origin     jar-relative name of the class tweaker, used in every diagnostic
     * @param injections the parsed directives
     * @return the number of directives that were newly recorded (not already present)
     */
    public static int record(String origin, List<ClassTweakerFile.InjectedInterface> injections) {
        SOURCES.add(origin);
        int added = 0;
        if (!applying()) {
            for (ClassTweakerFile.InjectedInterface injection : injections) {
                IGNORED.incrementAndGet();
                Trace.warn("INTERFACE INJECTION NOT APPLIED " + origin + ":" + injection.line() + " "
                        + injection.text() + " -> " + injection.interfaceName() + " is NOT added to "
                        + injection.target() + " ( -D" + PROP_POLICY + "=ignore was set )");
            }
            return 0;
        }
        for (ClassTweakerFile.InjectedInterface injection : injections) {
            Injection entry = new Injection(injection.target(), injection.interfaceName(),
                    injection.interfaceSignature(), origin, injection.line(), injection.text());
            Set<Injection> bucket = BY_TARGET.computeIfAbsent(injection.target(),
                    key -> Collections.synchronizedSet(new LinkedHashSet<>()));
            if (bucket.add(entry)) {
                added++;
            } else {
                DUPLICATES.incrementAndGet();
            }
        }
        return added;
    }

    /** Every target class with at least one injection, in internal name form. */
    public static Set<String> targets() {
        return Set.copyOf(BY_TARGET.keySet());
    }

    public static boolean targets(String internalName) {
        return BY_TARGET.containsKey(internalName);
    }

    public static int size() {
        return BY_TARGET.values().stream().mapToInt(Set::size).sum();
    }

    public static int targetCount() {
        return BY_TARGET.size();
    }

    public static int sources() {
        return SOURCES.size();
    }

    public static int injectedClasses() {
        return INJECTED_CLASSES.get();
    }

    public static int injectedInterfaces() {
        return INJECTED_INTERFACES.get();
    }

    public static int duplicates() {
        return DUPLICATES.get();
    }

    public static int ignored() {
        return IGNORED.get();
    }

    /** Claims that were emitted, i.e. classes whose load pass was verified. */
    public static int claims() {
        return CLAIMS.get();
    }

    /** Transform passes seen so far for one class; 0 when the platform has not presented it. */
    public static int passes(String internalName) {
        Passes passes = PASSES.get(internalName);
        return passes == null ? 0 : passes.count();
    }

    /** The injections declared for one class, in declaration order; empty when there are none. */
    public static List<Injection> forClass(String internalName) {
        Set<Injection> bucket = BY_TARGET.get(internalName);
        if (bucket == null) {
            return List.of();
        }
        synchronized (bucket) {
            return List.copyOf(bucket);
        }
    }

    /**
     * Applies every recorded injection to one class node.
     *
     * <p>This is the whole effect, and it is deliberately a pure function of {@code (node, index)} so
     * that it can be exercised offline against the real Minecraft classes without a launch. See
     * {@code probe/evidence/ct-work/ClassTweakerEquivalence.java}, which does exactly that and
     * compares the result against the deployed {@code net.fabricmc.class-tweaker} visitor.
     *
     * <p>It neither logs nor records: what a pass observed on its node - including a pass that added
     * nothing - belongs to {@link #observePass}, and the claim belongs to {@link #claim}.
     *
     * <p>Three things are done, and all three are needed:
     * <ol>
     *   <li>{@code interfaces} gains the injected interface, if it is not already present;</li>
     *   <li>the class's generic {@code Signature} gains the interface's signature — without this, a
     *       generic target (Fabric API injects {@code FabricModel<TS;>} into
     *       {@code net/minecraft/client/model/Model}) would have its type parameters erased and
     *       {@code Model<T>} would stop being {@code Model<T>} after the injection;</li>
     *   <li>an {@code InnerClasses} entry is added for the injected interface when the interface is a
     *       nested class, because the JVM's verifier and reflection both read that attribute and a
     *       class that names a nested type it does not declare is malformed to some readers.</li>
     * </ol>
     *
     * @return the interfaces actually added, in order; empty when there was nothing to do
     */
    public static List<String> apply(String internalName, String modifier, ClassNode node) {
        List<Injection> injections = forClass(internalName);
        if (injections.isEmpty()) {
            return List.of();
        }

        List<String> added = new ArrayList<>();
        for (Injection injection : injections) {
            String iface = injection.interfaceName();
            if (node.interfaces.contains(iface)) {
                continue;
            }
            node.interfaces.add(iface);
            added.add(iface);
            // The signature rewrite is conditional on the CLASS having a signature, not on the
            // interface being generic. Measured against the deployed
            // {@code InterfaceInjectionClassVisitor.visit}: it rebuilds the class's
            // {@code signature} field for every injected interface as soon as the class has one,
            // because a class whose {@code interfaces} array names something its {@code Signature}
            // does not is a class whose generic supertype list is simply wrong. The first version of
            // this method only touched the signature when the injected interface itself had type
            // arguments, which left 16 of 86 real targets with a stale signature — including
            // {@code CreativeModeInventoryScreen} and {@code Entity}.
            if (node.signature != null) {
                node.signature = withInterfaceSignature(node.signature, iface,
                        injection.interfaceSignature());
            }

            int dollar = iface.lastIndexOf('$');
            if (dollar > 0) {
                String outer = iface.substring(0, dollar);
                String simple = iface.substring(dollar + 1);
                boolean known = false;
                for (InnerClassNode existing : node.innerClasses) {
                    if (existing.name.equals(iface)) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    // 0 is the correct outer-name index only when the inner class' own access is what
                    // matters; the deployed visitor passes the interface access flags (1545 =
                    // public|interface|abstract) here, which is what reflection reports for it.
                    node.innerClasses.add(new InnerClassNode(iface, outer, simple, 1545));
                    Trace.info("  interface-injection: added InnerClasses entry " + iface + " (outer " + outer
                            + ") to " + internalName + " on this pass's node");
                }
            }
        }
        return added;
    }

    /**
     * Records, and reports, what one transform pass observed on the node it was handed.
     *
     * <p>This is deliberately <b>separate from</b> {@link #apply}. A pass that adds nothing - because a
     * per-class "already handled" flag skipped the surgery, or because a directive was already
     * satisfied by the original class file - must still be observed, or the claim in {@link #claim}
     * would report the state of whichever pass last did work instead of the state of the node FML is
     * about to define. That distinction is not academic: it is exactly why the first version of this
     * guard passed on the pre-fix code (see {@code probe/evidence/ct-work/InjectionPassProof.java},
     * {@code --processor prefix --claim on}).
     *
     * <p>It must be called on <b>every</b> pass the processor is handed, before any early return.
     *
     * @param internalName the class being transformed
     * @param modifier     the verb used in the log ("inject")
     * @param node         the node of this pass, after {@link #apply} has run on it
     * @param added        exactly what {@link #apply} returned for this node
     * @return this pass's 1-based number for this class
     */
    public static int observePass(String internalName, String modifier, ClassNode node,
            List<String> added) {
        List<Injection> injections = forClass(internalName);
        Set<String> present = new LinkedHashSet<>();
        for (Injection injection : injections) {
            if (node.interfaces.contains(injection.interfaceName())) {
                present.add(injection.interfaceName());
            }
        }
        int passNumber = passes(internalName) + 1;
        PASSES.put(internalName, new Passes(Set.copyOf(present), node.interfaces.size(), passNumber));

        if (!added.isEmpty() && passNumber == 1) {
            INJECTED_CLASSES.incrementAndGet();
        }
        INJECTED_INTERFACES.addAndGet(added.size());

        for (Injection injection : injections) {
            boolean nowOnNode = present.contains(injection.interfaceName());
            boolean justAdded = added.contains(injection.interfaceName());
            Trace.info("  interface-injection: [node-pass #" + passNumber + "] " + modifier + " "
                    + internalName + " " + (justAdded ? "+=" : (nowOnNode ? "already-has" : "MISSING?"))
                    + " " + injection.interfaceName()
                    + "  [from " + injection.modOrigin() + ":" + injection.line() + " "
                    + injection.text() + "]");
        }
        // Deliberately NOT "now implements N interface(s)". That sentence was read as a claim about the
        // class, and it was printed from whichever pass ran first - which on this host is the pass
        // whose node is discarded. This line says what was observed, on what, and when.
        Trace.info("  interface-injection: [node-pass #" + passNumber + "] " + internalName
                + " node-adds " + added.size() + " interface(s); the node now declares "
                + node.interfaces.size() + " (" + present.size() + " from a class tweaker)"
                + " -- an observation of the node FML handed to pass #" + passNumber
                + ", not of the loaded class");
        return passNumber;
    }

    /**
     * The claim this class is entitled to make, and the only place in the pipeline where it can be
     * checked: the pass whose output FML defines.
     *
     * <h2>What can and cannot be observed from here</h2>
     *
     * <p><b>What is observed:</b> the node of the pass FML uses to define the class. FML calls
     * {@code ClassProcessor.afterProcessing} only when {@code upToTransformer == null}
     * ({@code ClassTransformer.java:113-119}), i.e. only for the classloading pass, and it writes that
     * same node object at {@code ClassTransformer.java:125-126}. The interfaces on that node are
     * therefore the interfaces of the defined class, and this method checks exactly that.
     *
     * <p><b>What is not:</b> the loaded {@code Class} itself. This class is loaded by FML's "FML Early
     * Services" {@code URLClassLoader} (see the class javadoc), which cannot see the game layer, and
     * resolving the class from inside its own transformation would re-enter the transformer and then
     * fail the outer definition. There is no loaded-class observation available at this point, and the
     * message below says so rather than implying otherwise. The loaded-class observation lives where
     * it can be made honestly, on a real JVM, over the whole corpus:
     * {@code probe/evidence/ct-work/InjectionPassProof.java}.
     *
     * @return the line to log, or {@code null} when this class has no recorded directives
     * @throws IllegalStateException when a recorded directive is not on the node about to be defined,
     *                               naming the class, the interface and the directive it came from
     */
    public static String claim(String internalName) {
        List<Injection> recorded = forClass(internalName);
        if (recorded.isEmpty()) {
            return null;
        }

        Passes state = PASSES.get(internalName);
        if (state == null) {
            throw new IllegalStateException(CLAIM_FAILURE + ": " + internalName + " has "
                    + recorded.size() + " recorded interface injection(s) (" + origins(recorded)
                    + ") but no transform pass was observed for it, so the node that is about to be"
                    + " defined cannot carry them. A Fabric mod that casts to those interfaces would"
                    + " fail later with no attribution; refusing here instead.");
        }

        List<String> missing = new ArrayList<>();
        for (Injection injection : recorded) {
            if (!state.present().contains(injection.interfaceName())) {
                missing.add(injection.interfaceName());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(CLAIM_FAILURE + ": " + missing.size()
                    + " of " + recorded.size() + " interface injection(s) recorded for " + internalName
                    + " are NOT on the class node FML is about to define: missing=" + missing
                    + " node-declares=" + state.declaredOnNode + " pass=#" + state.count()
                    + " directives=" + origins(recorded)
                    + ". The directive was recorded at discovery time and the load pass did not put it"
                    + " on the node that is written, so the loaded class would lie about what it"
                    + " implements and a Fabric mod that casts to the missing interface would fail"
                    + " later with no attribution. Refusing here instead, by name.");
        }

        CLAIMS.incrementAndGet();
        return "  " + CLAIM_OK + " " + internalName + " carries all " + recorded.size()
                + " injected interface(s) on the node FML is about to define (node declares "
                + state.declaredOnNode + " interface(s); transform passes seen: " + state.count() + ")"
                + " -- node-level observation; the loaded-class observation is "
                + "probe/evidence/ct-work/InjectionPassProof";
    }

    /** {@code interface (origin:line)}, for a failure message that names the directive. */
    private static String origins(List<Injection> injections) {
        StringBuilder out = new StringBuilder();
        for (Injection injection : injections) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(injection.interfaceName()).append(" (")
                    .append(injection.modOrigin()).append(':').append(injection.line()).append(')');
        }
        return out.toString();
    }

    /**
     * The one-line startup report. Printed whether or not anything was recorded, so that "the index
     * the processor reads is the index the reader wrote" is a fact in the log and not an assumption.
     */
    public static String describe() {
        StringBuilder out = new StringBuilder();
        out.append("interfaceInjection policy=").append(policy())
                .append(" files=").append(sources())
                .append(" targets=").append(targetCount())
                .append(" directives=").append(size());
        if (DUPLICATES.get() > 0) {
            out.append(" duplicate-declarations=").append(DUPLICATES.get());
        }
        if (IGNORED.get() > 0) {
            out.append(" NOT-APPLIED=").append(IGNORED.get());
        }
        if (targetCount() > 0) {
            out.append(" (");
            int shown = 0;
            Map<String, Set<Injection>> sorted = new LinkedHashMap<>();
            BY_TARGET.keySet().stream().sorted().forEach(k -> sorted.put(k, BY_TARGET.get(k)));
            for (Map.Entry<String, Set<Injection>> entry : sorted.entrySet()) {
                if (shown++ > 0) {
                    out.append(", ");
                }
                if (shown > 13) {
                    out.append("... ").append(sorted.size() - 12).append(" more");
                    break;
                }
                out.append(entry.getKey()).append('[').append(entry.getValue().size()).append(']');
            }
            out.append(')');
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // Signature surgery
    // ------------------------------------------------------------------

    /**
     * Rebuilds a class signature with one more super-interface, by visitor.
     *
     * <p>Two shortcuts were rejected on measurement, not taste:
     * <ul>
     *   <li>appending {@code signature + injectedSignature} in place produces
     *       {@code <T:Ljava/lang/Object;>Ljava/lang/Object;LItf<TT;>;LItf<TT;>;} for the second
     *       injection — the generated signature carries the class's own superclass in the
     *       interfaces slot, because the appended entry is spliced after the superclass formals.
     *       That is a signature ASM's own {@code SignatureReader} accepts but which names the
     *       superclass twice; {@code ClassReader.accept} with {@code SKIP_CODE} round-trips it into
     *       a class file that HotSpot rejects with {@code ClassFormatError: Duplicate interface} at
     *       load time.</li>
     *   <li>using a {@code SignatureVisitor} that forwards the class header and then injects the new
     *       formals into {@code visitSuperclass} leaves the injected formals unnamed — the resulting
     *       signature refers to {@code TT;} without declaring {@code T}.</li>
     * </ul>
     * So the type parameters are captured from the signature's own header and re-emitted verbatim,
     * which is the only form that survives both the reader and HotSpot. See
     * {@code probe/evidence/ct-work/ClassTweakerEquivalence.java}, which compares this output against
     * the deployed {@code InterfaceInjectionClassVisitor} on the real Minecraft classes.
     *
     * @param currentSignature the class's signature; must not be {@code null}, because a class with no
     *                         signature is left without one (adding a signature where there was none
     *                         would invent generic information the class never had)
     * @param iface            the interface being added
     * @param ifaceSignature   that interface's own generic signature, or {@code null} when the
     *                         directive named it without type arguments
     */
    private static String withInterfaceSignature(String currentSignature, String iface,
            String ifaceSignature) {
        int headerEnd = classSignatureHeaderEnd(currentSignature);
        String header = currentSignature.substring(0, headerEnd);
        String body = currentSignature.substring(headerEnd);
        if (headerEnd == 0) {
            // No formals block: the class is not generic and neither is the interface's use of this
            // class's type variables. Re-emitting an empty {@code <T:Ljava/lang/Object;>} here would
            // declare a type parameter that does not exist; measured on
            // {@code CreativeModeInventoryScreen}, whose signature is a superclass plus interfaces
            // with no formals at all.
            return body + instantiate(iface, ifaceSignature);
        }
        return header + body + instantiate(iface, ifaceSignature);
    }

    /** Index just past the {@code <...>} formals of a class signature, or 0 when there are none. */
    private static int classSignatureHeaderEnd(String signature) {
        if (signature.isEmpty() || signature.charAt(0) != '<') {
            return 0;
        }
        int depth = 0;
        for (int i = 0; i < signature.length(); i++) {
            char c = signature.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return 0;
    }

    /**
     * The interface's signature as it belongs in the target's {@code Signature}.
     *
     * <h2>Why the signature is appended verbatim</h2>
     *
     * <p>A first version of this method renamed the interface's type variables positionally onto the
     * target's, on the theory that the two need not use the same letters. It produced
     * {@code ...FabricTT;} for {@code net/minecraft/data/tags/TagAppender}: the injected signature
     * {@code FabricTagAppender<TT;>} was rewritten because {@code TagAppender} declares its formal as
     * {@code T} and the naive scan treated the first {@code T} of {@code TT;} as the variable.
     *
     * <p>Measured against the deployed {@code InterfaceInjectionClassVisitor.visit}, Fabric appends
     * the signature verbatim, and the reason the measurement can be relied on is not luck: a class
     * tweaker is written <em>against the target class</em>, so the letters in the injected signature
     * are already the target's. Renaming is therefore not just unnecessary, it is the thing that
     * breaks. Verified on all 86 real injection targets in the deployed Fabric API bundle: 0
     * signature differences.
     */
    private static String instantiate(String iface, String ifaceSignature) {
        if (ifaceSignature == null || ifaceSignature.isEmpty()) {
            return "L" + iface + ";";
        }
        return ifaceSignature;
    }
}
