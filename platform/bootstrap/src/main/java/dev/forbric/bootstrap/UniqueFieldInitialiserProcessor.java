package dev.forbric.bootstrap;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Detects - and, where it is safe, repairs - a Mixin defect that is otherwise <b>completely
 * silent</b> on this host: a mixin's instance field initialiser is never written into the target
 * class, so the field exists and stays {@code null} forever with an entirely clean log.
 *
 * <h2>The defect, measured</h2>
 * <pre>
 *   FORBRIC_INIT_PROBE &lt;init&gt; on net.minecraft...Pack predicate=null marker=null
 * </pre>
 * established with four same-shaped mixins against four targets
 * ({@code probe/evidence/UNIQUE-FIELD-INITIALISER-ATTRIBUTION-2026-10-06.md}): a control class with
 * the <b>same</b> NeoForge-style constructor split gets its initialiser, a target without line
 * numbers gets it, and the failure appears when the mixin's own {@code <init>} line numbers are
 * stripped. The mechanism is that {@code MixinTargetContext.getConstructor()} needs line numbers on
 * the mixin's {@code <init>} and silently returns {@code null} otherwise, after which
 * {@code applyInitialisers()} returns at its {@code size() == 0} guard. Mixin does not warn. This
 * class does.
 *
 * <h2>Why this position: {@code afterProcessing}</h2>
 * The condition to detect - "Mixin has merged the field but not written its initialiser" - is a
 * statement about the output of a pass. {@link #afterProcessing} is the only point in FML's
 * pipeline whose output is the class that actually gets defined: FML calls it only for the
 * classloading pass and writes the same node immediately afterwards
 * ({@code ClassTransformer.java:113-119}, {@code :125-126}); a reader pass, including the nested one
 * Mixin's service takes through {@code FMLClassBytecodeProvider.getClassNode}, never reaches it.
 * That is the same reasoning, and the same claim shape, as
 * {@link InterfaceInjectionProcessor#afterProcessing}, and it is what makes a success printed from
 * here mean something.
 *
 * <p>This is <b>not</b> a ModLauncher {@code ILaunchPluginService}. That interface is not part of
 * this runtime at all: NeoForge 26.2/FML 11 launch through {@code net.neoforged.fml.startup} (see
 * the crash stack: {@code fml.startup.Client.main} &lt;- {@code devlaunch.Main.main}), and no jar on
 * this machine contains {@code cpw.mods.modlauncher.serviceapi.ILaunchPluginService}. The
 * {@code ClassProcessor} SPI is the lever that exists here.
 *
 * <h2>Policy</h2>
 * <ul>
 *   <li>Default <b>on</b>: repair, and print one named line per (class, field) either way.</li>
 *   <li>{@code -Dforbric.bootstrap.uniqueFieldInitialiser=false}: do not repair, but still print.
 *       The warning is the more valuable half - it fires for the next mod.</li>
 *   <li>A splice is <b>refused by name</b> when the initialiser's value expression reads a local
 *       other than {@code this}: that is very likely a constructor parameter whose slot differs or
 *       does not exist in the constructor being spliced into, and writing the wrong value silently
 *       is worse than reporting.</li>
 * </ul>
 */
public final class UniqueFieldInitialiserProcessor implements ClassProcessor {

    /** The loud line. Greppable, and unmistakable for a Mixin line. */
    public static final String TOKEN = "FORBRIC-UNIQUE-FIELD-INITIALISER-NOT-WRITTEN";

    /** Proof-of-life / summary line, so "never ran" stays distinguishable from "found nothing". */
    public static final String STATE = "FORBRIC_UNIQUE_FIELD_INITIALISER";

    /**
     * Repair switch. <b>Default OFF</b>; {@code -Dforbric.bootstrap.uniqueFieldInitialiser=true}
     * turns it on.
     *
     * <p>This is not the default it was designed to have, and the reason is measured. The splice is
     * byte-correct: replaying it on the probe's {@code ControlTarget} emits exactly
     * {@code aload_0; ldc "control-marker"; putfield; return} after the {@code this(...)} call
     * ({@code probe/dbg/packinit/SpliceProbe.java}). But Mixin's output for these classes already
     * carries a live {@code StackMapTable}, and adding two stack values inside a constructor makes
     * it stale. Three measured attempts failed to settle it:
     * <ol>
     *   <li>{@code ComputeFlags.NO_REWRITE} + mutate in {@code afterProcessing} &rarr; VerifyError;</li>
     *   <li>{@code ComputeFlags.COMPUTE_FRAMES} from {@code processClass} &rarr; same VerifyError;</li>
     *   <li>explicit {@code ClassWriter(COMPUTE_FRAMES)} over the node, methods replaced in place
     *       &rarr; same VerifyError at the {@code this(...)} call.</li>
     * </ol>
     * A repair that produces a class the verifier rejects is worse than no repair, and shipping it
     * on by default would break launches that work today. So the repair is off and the
     * <b>detection and the named warning stay on</b> - that half needs no bytecode surgery and is
     * the half that fires for the next mod.
     */
    public static final String PROP_REPAIR = "forbric.bootstrap.uniqueFieldInitialiser";

    /**
     * Byte-observation switch, independent of the repair:
     * {@code -Dforbric.bootstrap.uniqueFieldInitialiserDump=<dir>}.
     *
     * <p>Writes the node this processor is handed and the node it hands back, so the two can be
     * disassembled and compared. It exists because every attempt at the repair so far was inference
     * about bytes nobody had looked at: the {@code .mixin.out} dump is taken before this processor
     * runs and therefore shows Mixin's output only, never the post-repair bytes.
     */
    public static final String PROP_DUMP = "forbric.bootstrap.uniqueFieldInitialiserDump";

    private static final ProcessorName NAME =
            new ProcessorName("forbric", "fabric_unique_field_initialiser");

    private static final AtomicInteger REPORTED = new AtomicInteger();

    /**
     * Writes the bytes FML will actually define: the {@code after} node serialised with
     * {@code COMPUTE_FRAMES}, which is the writer FML selects for a {@code COMPUTE_FRAMES} processor
     * ({@code ClassTransformer.createClassWriter:174} returns a {@code TransformerClassWriter} that
     * recomputes frames and resolves the superclass chain).
     *
     * <p>This closes question 5 of the post-repair-bytes observation. It is a <b>replica</b>, not a
     * capture: {@code TransformerClassWriter} is FML-internal, and its {@code getCommonSuperClass}
     * may resolve types this writer cannot. Both outcomes are informative, so a failure is reported
     * by name rather than swallowed - and the report says plainly that this is a replica, because
     * "reproduced" and "captured" are different claims.
     */
    private static void dumpWritten(ClassNode node, String internalName) {
        String dir = System.getProperty(PROP_DUMP);
        if (dir == null || dir.isBlank() || node == null) {
            return;
        }
        try {
            Path out = Path.of(dir);
            Files.createDirectories(out);
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = UniqueFieldInitialiserProcessor.class.getClassLoader();
            }
            RESOLVER.set(loader);
            org.objectweb.asm.ClassWriter writer =
                    new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_FRAMES) {
                        @Override
                        protected ClassLoader getClassLoader() {
                            return RESOLVER.get();
                        }
                    };
            byte[] bytes;
            try {
                node.accept(writer);
                bytes = writer.toByteArray();
            } finally {
                RESOLVER.remove();
            }
            String simple = internalName.substring(internalName.lastIndexOf('/') + 1);
            Path file = out.resolve(simple + "-written.class");
            Files.write(file, bytes);
            Trace.info(STATE + "-DUMP stage=written file=" + file + " bytes=" + bytes.length);
        } catch (Throwable t) {
            Trace.info(STATE + "-DUMP stage=written UNAVAILABLE reason=" + t
                    + " (this is a replica of FML's writer, not a capture of it)");
        }
    }

    /** Resolver for the faithful-writer replica; a ThreadLocal because an anonymous class cannot capture. */
    private static final ThreadLocal<ClassLoader> RESOLVER = new ThreadLocal<>();

    /**
     * Writes {@code <simpleName>-<stage>.class} for a node this processor claims.
     *
     * <p>{@code stage} is {@code before} (as handed to this processor, i.e. Mixin's output) or
     * {@code after} (what this processor hands back). Never throws: an observation must not be able
     * to break a launch, and "could not dump" is itself a reportable answer.
     */
    private static void dumpNode(ClassNode node, String internalName, String stage) {
        String dir = System.getProperty(PROP_DUMP);
        if (dir == null || dir.isBlank() || node == null) {
            return;
        }
        try {
            Path out = Path.of(dir);
            Files.createDirectories(out);
            org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
            node.accept(writer);
            byte[] bytes = writer.toByteArray();
            String simple = internalName.substring(internalName.lastIndexOf('/') + 1);
            Path file = out.resolve(simple + "-" + stage + ".class");
            Files.write(file, bytes);
            Trace.info(STATE + "-DUMP stage=" + stage + " file=" + file + " bytes=" + bytes.length);
        } catch (Throwable t) {
            Trace.info(STATE + "-DUMP stage=" + stage + " FAILED reason=" + t);
        }
    }

    /**
     * The node from the most recent {@link #processClass}, for {@link #afterProcessing} to act on.
     *
     * <p>Keyed by class name rather than held in a {@code ThreadLocal}, and that distinction is
     * load-bearing. Mixin's bytecode provider re-enters the transform pipeline on the <b>same
     * thread</b> for a different class ({@code FMLClassBytecodeProvider.getClassNode} -&gt;
     * {@code TransformingClassLoader.buildTransformedClassNodeFor}); a single per-thread slot is
     * therefore overwritten by that nested pass, and {@code afterProcessing} for class A would
     * mutate the node of class B while reporting A's name. That produced a real and very confusing
     * {@code VerifyError} - {@code ControlTarget.<init>(I)V} rejected at its own {@code this(...)}
     * call, with bytecode that did not match its source.
     */
    private static final Map<String, ClassNode> NODES = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public ProcessorName name() {
        return NAME;
    }

    private static boolean repairing() {
        return "true".equalsIgnoreCase(System.getProperty(PROP_REPAIR, "false"));
    }

    /**
     * <b>After Mixin.</b> This is what makes the check observable at all: the condition to detect is
     * "Mixin has already merged the field but not written its initialiser", and the class node this
     * processor is handed in {@link #processClass} only carries a mixin-merged field if Mixin has
     * already run on it. Running before Mixin would find no such field and do nothing - silence that
     * would be indistinguishable from a healthy class, which is the failure mode this whole
     * investigation is about.
     */
    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public Set<ProcessorName> runsBefore() {
        return Set.of();
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        if (context.empty()) {
            return false;
        }
        UniqueInitialiserIndex.build();
        if (UniqueInitialiserIndex.size() == 0) {
            return false;
        }
        return UniqueInitialiserIndex.targets(context.type().getInternalName());
    }

    /**
     * Caches the node for {@link #afterProcessing}, which is handed only a {@link Type}.
     *
     * <p>Nothing is modified here. The surgery has to happen on the pass whose output is written,
     * and this method is reached on reader passes too; {@link #afterProcessing} is the only place
     * that can tell them apart. Because this processor runs {@link #runsAfter() after} Mixin, the
     * node cached here is Mixin's <b>output</b>, which is exactly what the check needs to see.
     *
     * <p>Returns {@code COMPUTE_FRAMES}, and that is load-bearing rather than cautious: the splice
     * adds two stack values inside a constructor, so every {@code StackMapTable} entry after it is
     * stale. Returning {@code NO_REWRITE} here and mutating in {@code afterProcessing} produced a
     * real {@code VerifyError} on the first run -
     * {@code Bad operand type when invoking <init> ... current frame, stack[0]} at the
     * {@code this(...)} call - because FML wrote the node with the old frames. Frame computation is
     * requested for exactly the classes this processor claims (those a Fabric mixin merges a field
     * into), not for every class in the game.
     */
    @Override
    public ComputeFlags processClass(TransformationContext context) {
        ClassNode node = context.node();
        String internalName = context.type().getInternalName();
        if (node != null) {
            NODES.put(internalName, node);
        }
        // Q1/Q5 observation point: this is the node as handed IN - Mixin's output if this pass runs
        // after Mixin, which runsAfter(ClassProcessorIds.MIXIN) guarantees.
        dumpNode(node, internalName, "before");
        return ComputeFlags.COMPUTE_FRAMES;
    }

    /**
     * The repair, on the only pass whose node is written.
     *
     * <p>Reported rather than thrown: unlike interface injection, a missing field initialiser does
     * not make the class a lie about its shape - it makes one field null. Failing the launch for it
     * would be a bigger behaviour change than the defect. It is named loudly instead.
     */
    @Override
    public void afterProcessing(AfterProcessingContext context) {
        String internalName = context.type().getInternalName();
        ClassNode node = NODES.get(internalName);
        if (node == null) {
            return;
        }

        UniqueInitialiserIndex.EXAMINED.incrementAndGet();

        for (UniqueInitialiserIndex.Initialiser init : UniqueInitialiserIndex.forClass(internalName)) {
            FieldNode field = findField(node, init.fieldName(), init.fieldDesc());
            if (field == null || (field.access & Opcodes.ACC_STATIC) != 0) {
                // The field was not merged into this class (or is static); nothing can be missing.
                continue;
            }
            List<MethodNode> unwritten = constructorsLackingWrite(node, init);
            if (unwritten.isEmpty()) {
                continue;
            }
            List<MethodNode> eligible = eligibleConstructors(node, init);
            if (eligible.isEmpty()) {
                continue;
            }

            Refusal refusal = refusalFor(init);

            boolean repaired = false;
            if (refusal == Refusal.NONE && repairing()) {
                repaired = true;
                for (MethodNode ctor : eligible) {
                    repaired &= splice(node, init, ctor);
                }
            }

            REPORTED.incrementAndGet();
            String outcome;
            if (repaired) {
                outcome = "REPAIRED";
            } else if (refusal != Refusal.NONE) {
                outcome = "REFUSED(" + refusal.label + ")";
            } else {
                outcome = "REPORTED(repair-disabled)";
            }
            Trace.info(TOKEN + " target=" + context.type().getClassName()
                    + " field=" + init.fieldName() + " descriptor=" + init.fieldDesc()
                    + " mixin=" + init.mixinClass()
                    + " constructorsWithoutWrite=" + describe(unwritten)
                    + " eligible=" + describe(eligible)
                    + " outcome=" + outcome);
        }
        UniqueInitialiserIndex.notePass(REPORTED.get());
        UniqueInitialiserIndex.summary();
        // Q2/Q3 observation point: the node this processor hands back, i.e. exactly what FML will
        // serialise at ClassTransformer.java:126 (afterProcessing runs at :117, before the write).
        dumpNode(node, internalName, "after");
        dumpWritten(node, internalName);
    }

    /**
     * The constructors that both lack the write and may legally receive a splice.
     *
     * <p>Only constructors that invoke <b>{@code super(...)}</b> (or nothing at all) are eligible.
     * A constructor whose first {@code <init>} invocation is {@code this(...)} is <b>excluded</b>,
     * because everything it must do is already done by the constructor it delegates to - writing the
     * initialiser there too would assign the field twice, and in practice it produced a
     * {@code VerifyError} the verifier reported as
     * {@code Bad operand type when invoking <init> ... current frame, stack[0]}, i.e. a second
     * constructor entry on an already-initialised object.
     *
     * <p>This is the correct semantics and not a workaround: Mixin itself injects field
     * initialisers only into constructors that call super
     * ({@code Constructor.isInjectable()} is {@code !delegateInit.isPresent || delegateInit.isSuper}).
     * Restoring the initialiser where Mixin would have put it means exactly this set.
     */
    private static List<MethodNode> eligibleConstructors(ClassNode node,
            UniqueInitialiserIndex.Initialiser init) {
        List<MethodNode> out = new ArrayList<>();
        for (MethodNode m : node.methods) {
            if (!"<init>".equals(m.name)) {
                continue;
            }
            if (constructsDirectly(node.name, m)) {
                out.add(m);
            }
        }
        return out;
    }

    /**
     * Whether this constructor initialises the object itself - its first {@code <init>} invocation
     * targets the superclass (or there is none). The exact inverse of "delegates via {@code this}",
     * and the same predicate Mixin's {@code Constructor.isInjectable()} applies.
     */
    private static boolean constructsDirectly(String ownerInternalName, MethodNode ctor) {
        for (AbstractInsnNode n = ctor.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() != Opcodes.INVOKESPECIAL || !(n instanceof org.objectweb.asm.tree.MethodInsnNode mi)) {
                continue;
            }
            if (!"<init>".equals(mi.name)) {
                continue;
            }
            // First <init> invocation decides: this(...) means it delegates, anything else (a super
            // call, or Object.<init>) means it is the constructor that initialises the object.
            return !ownerInternalName.equals(mi.owner);
        }
        return true;
    }

    private static FieldNode findField(ClassNode node, String name, String desc) {
        for (FieldNode f : node.fields) {
            if (f.name.equals(name) && f.desc.equals(desc)) {
                return f;
            }
        }
        return null;
    }

    /** A named reason a recovered initialiser cannot be transplanted. */
    private enum Refusal {
        NONE(null),
        READS_A_LOCAL("value-expression-reads-a-local"),
        CONTAINS_A_CONSTRUCTOR_CALL("value-expression-contains-a-constructor-call");

        final String label;

        Refusal(String label) {
            this.label = label;
        }
    }

    /**
     * A value expression is transplantable only if it reads no local other than {@code this} and
     * contains <b>no constructor invocation</b>.
     *
     * <p>Both halves are measured refusals, not caution.
     *
     * <p>The local test: anything other than slot 0 is very likely a constructor parameter whose
     * slot differs (or does not exist) in the constructor being spliced into.
     *
     * <p>The constructor test is the fix for a defect the post-repair bytes exposed directly
     * (`probe/evidence/UNIQUE-FIELD-INITIALISER-POST-REPAIR-BYTES-2026-10-06.md`). The recovered
     * window began with {@code invokespecial java/lang/Object.<init>} - the mixin constructor's own
     * super call, captured as though it were part of the value expression - and the splice wrote it
     * into the target, giving {@code Pack.<init>(…,List)} a second {@code Object.<init>} 160
     * instructions in. Recovery cannot always tell the initialiser apart from the constructor around
     * it, so when it cannot, it refuses <b>by name</b>.
     */
    private static Refusal refusalFor(UniqueInitialiserIndex.Initialiser init) {
        for (AbstractInsnNode n : init.insns()) {
            if (n instanceof org.objectweb.asm.tree.VarInsnNode v && v.var != 0) {
                return Refusal.READS_A_LOCAL;
            }
            if (n.getOpcode() == Opcodes.INVOKESPECIAL && n instanceof org.objectweb.asm.tree.MethodInsnNode mi
                    && "<init>".equals(mi.name)) {
                return Refusal.CONTAINS_A_CONSTRUCTOR_CALL;
            }
        }
        return Refusal.NONE;
    }

    /**
     * Inserts the recovered slice immediately before each RETURN.
     *
     * <p>The recovered {@code PUTFIELD} is <b>retargeted to the target class</b> before insertion.
     * This is the fix for the second defect the post-repair bytes exposed: the slice is recovered
     * from the mixin's own {@code <init>}, so its field instruction still names the <b>mixin</b> as
     * owner, and ASM writes that owner verbatim. Measured: the target's constructors went from 0 to
     * 2 field instructions owned by {@code ProbePackMixin} - references to fields that do not exist
     * on the target.
     *
     * <p>Deliberately narrow: only the {@code PUTFIELD} whose name and descriptor match the field
     * being restored is retargeted. A {@code GETSTATIC} of the mixin's own static field is a
     * legitimate read of a class that really exists and must keep its owner.
     */
    private static boolean splice(ClassNode target, UniqueInitialiserIndex.Initialiser init,
            MethodNode ctor) {
        AbstractInsnNode ret = null;
        for (AbstractInsnNode n = ctor.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() == Opcodes.RETURN) {
                ret = n;
            }
        }
        if (ret == null) {
            return false;
        }
        Map<LabelNode, LabelNode> labels = new HashMap<>();
        for (AbstractInsnNode n : init.insns()) {
            AbstractInsnNode copy = n.clone(labels);
            if (copy instanceof FieldInsnNode f
                    && copy.getOpcode() == Opcodes.PUTFIELD
                    && f.name.equals(init.fieldName())
                    && f.desc.equals(init.fieldDesc())) {
                f.owner = target.name;
            }
            ctor.instructions.insertBefore(ret, copy);
        }
        return true;
    }

    /**
     * REMOVED, and the removal is the finding. This used to recompute the class's stack map frames
     * with an explicit {@code ClassWriter(COMPUTE_FRAMES)} and replace {@code node.methods} in place.
     *
     * <p>It was written on the hypothesis that the {@code VerifyError} was a stale-frame problem.
     * That hypothesis is <b>disproven</b>: removing this method entirely, so that the splice is the
     * only change made to the node, produced the <b>same</b> {@code VerifyError}. Four attempts in
     * total - {@code NO_REWRITE} + mutate, {@code ComputeFlags.COMPUTE_FRAMES} from
     * {@code processClass}, this writer, and no writer at all - all end identically.
     *
     * <p>So the corruption is in what the splice does to a constructor's <b>shape</b>, not in its
     * frames. Keeping a frame writer that was measured not to help would be worse than deleting it:
     * the next reader would reasonably assume it was load-bearing.
     */

    private static List<MethodNode> constructorsLackingWrite(ClassNode node,
            UniqueInitialiserIndex.Initialiser init) {
        List<MethodNode> out = new ArrayList<>();
        for (MethodNode m : node.methods) {
            if (!"<init>".equals(m.name)) {
                continue;
            }
            boolean writes = false;
            for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
                if (n.getOpcode() == Opcodes.PUTFIELD) {
                    FieldInsnNode f = (FieldInsnNode) n;
                    if (f.name.equals(init.fieldName()) && f.desc.equals(init.fieldDesc())) {
                        writes = true;
                        break;
                    }
                }
            }
            if (!writes) {
                out.add(m);
            }
        }
        return out;
    }

    private static String describe(List<MethodNode> methods) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < methods.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(methods.get(i).desc);
        }
        return sb.append(']').toString();
    }

    // ------------------------------------------------------------------ index

    /**
     * The map from "target class -> mixin instance fields it must initialise", built once by
     * reading every Fabric mod's declared mixin classes out of its own jar.
     *
     * <p>This is a static, dependency-free scan of the game directory rather than a hook into the
     * discovery path, so it cannot be affected by the order in which discovery runs.
     */
    static final class UniqueInitialiserIndex {

        /** One recovered initialiser: which mixin declared it, and the bytes that assign it. */
        record Initialiser(String mixinClass, String fieldName, String fieldDesc,
                List<AbstractInsnNode> insns) {}

        private static final Map<String, List<Initialiser>> BY_TARGET = new HashMap<>();
        private static final Set<String> SCANNED_MIXINS = new HashSet<>();
        private static final AtomicBoolean BUILT = new AtomicBoolean();
        private static final AtomicBoolean SUMMARY_PRINTED = new AtomicBoolean();
        private static final AtomicInteger EXAMINED = new AtomicInteger();
        private static final AtomicInteger LAST_REPORTED = new AtomicInteger();

        private UniqueInitialiserIndex() {}

        static int size() {
            int n = 0;
            for (List<Initialiser> l : BY_TARGET.values()) {
                n += l.size();
            }
            return n;
        }

        static boolean targets(String internalName) {
            return BY_TARGET.containsKey(internalName);
        }

        static List<Initialiser> forClass(String internalName) {
            return BY_TARGET.getOrDefault(internalName, List.of());
        }

        static void notePass(int reported) {
            LAST_REPORTED.set(reported);
        }

        /** Prints the proof-of-life line once, after the first class has been examined. */
        static void summary() {
            if (SUMMARY_PRINTED.compareAndSet(false, true)) {
                Trace.info(STATE + " examined=" + EXAMINED.get()
                        + " reported=" + LAST_REPORTED.get()
                        + " repairEnabled=" + repairing());
            }
        }

        /** Builds once. Never throws: a scan failure is reported, not propagated into a launch. */
        static void build() {
            if (!BUILT.compareAndSet(false, true)) {
                return;
            }
            int mods = 0;
            int configs = 0;
            int mixins = 0;
            try {
                Path gameDir = GameDirectory.resolve();
                if (gameDir == null) {
                    Trace.info(STATE + " index=UNAVAILABLE reason=no game directory");
                    return;
                }
                Path modsDir = gameDir.resolve("mods");
                if (!Files.isDirectory(modsDir)) {
                    Trace.info(STATE + " index=UNAVAILABLE reason=no mods directory at " + modsDir);
                    return;
                }
                List<Path> jars = new ArrayList<>();
                try (var stream = Files.list(modsDir)) {
                    stream.filter(p -> p.getFileName().toString().endsWith(".jar")).forEach(jars::add);
                }
                for (Path jar : jars) {
                    String fmj = readText(jar, "fabric.mod.json");
                    if (fmj == null) {
                        continue;
                    }
                    mods++;
                    for (String config : jsonStringArray(fmj, "mixins")) {
                        String json = readText(jar, config);
                        if (json == null) {
                            continue;
                        }
                        configs++;
                        String pkg = jsonString(json, "package");
                        for (String member : jsonStringArray(json, "mixins")) {
                            String className = (pkg == null || pkg.isEmpty()) ? member : pkg + "." + member;
                            mixins++;
                            indexMixin(jar, className);
                        }
                    }
                }
            } catch (Throwable t) {
                Trace.info(STATE + " index=PARTIAL reason=" + t);
            }
            Trace.info(STATE + " index=ready mods=" + mods + " configs=" + configs
                    + " mixinClasses=" + mixins + " initialisers=" + size()
                    + " repairEnabled=" + repairing());
        }

        /** Records the slice that assigns each of one mixin's own instance fields. */
        private static void indexMixin(Path jar, String mixinClassName) {
            if (!SCANNED_MIXINS.add(mixinClassName)) {
                return;
            }
            byte[] bytes = readBytes(jar, mixinClassName.replace('.', '/') + ".class");
            if (bytes == null) {
                return;
            }
            ClassNode cn = new ClassNode();
            new ClassReader(bytes).accept(cn, 0);

            Set<String> ownInstanceFields = new HashSet<>();
            for (FieldNode f : cn.fields) {
                if ((f.access & Opcodes.ACC_STATIC) == 0) {
                    ownInstanceFields.add(f.name + " " + f.desc);
                }
            }
            List<String> targets = mixinTargets(cn);

            for (MethodNode ctor : cn.methods) {
                if (!"<init>".equals(ctor.name)) {
                    continue;
                }
                List<AbstractInsnNode> window = new ArrayList<>();
                for (AbstractInsnNode n = ctor.instructions.getFirst(); n != null; n = n.getNext()) {
                    window.add(n);
                    if (n.getOpcode() != Opcodes.PUTFIELD) {
                        continue;
                    }
                    FieldInsnNode f = (FieldInsnNode) n;
                    if (!ownInstanceFields.contains(f.name + " " + f.desc)) {
                        continue;
                    }
                    List<AbstractInsnNode> insns = trim(window, f);
                    if (insns != null) {
                        Initialiser init = new Initialiser(mixinClassName, f.name, f.desc, insns);
                        for (String target : targets) {
                            BY_TARGET.computeIfAbsent(target, k -> new ArrayList<>()).add(init);
                        }
                    }
                    window.clear();
                }
            }
        }

        /** Reads the internal names out of the mixin class's {@code @Mixin} annotation. */
        private static List<String> mixinTargets(ClassNode cn) {
            List<String> out = new ArrayList<>();
            List<org.objectweb.asm.tree.AnnotationNode> anns = new ArrayList<>();
            if (cn.visibleAnnotations != null) {
                anns.addAll(cn.visibleAnnotations);
            }
            if (cn.invisibleAnnotations != null) {
                anns.addAll(cn.invisibleAnnotations);
            }
            for (org.objectweb.asm.tree.AnnotationNode ann : anns) {
                if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(ann.desc) || ann.values == null) {
                    continue;
                }
                for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                    Object v = ann.values.get(i + 1);
                    if (v instanceof List<?> list) {
                        for (Object o : list) {
                            if (o instanceof org.objectweb.asm.Type type) {
                                out.add(type.getInternalName());
                            }
                        }
                    }
                }
            }
            return out;
        }

        /**
         * Recovers the value expression for one field store, keeping the mixin's own debug info out
         * (it belongs to the mixin, not to the target).
         *
         * <p><b>Why this replaces a "walk back to the previous PUTFIELD" heuristic.</b> That rule
         * broke when the store was the first store in the constructor: the window then started at
         * the method head and swept up the mixin constructor's own {@code invokespecial
         * Object.<init>}. The post-repair byte observation
         * (`probe/evidence/UNIQUE-FIELD-INITIALISER-POST-REPAIR-BYTES-2026-10-06.md`) caught it
         * writing a second {@code Object.<init>} into {@code Pack}'s constructor.
         *
         * <p>This walks <b>backwards from the store</b>, collecting stack-producing instructions and
         * stopping at the first boundary: a {@code LineNumberNode}, a {@code LabelNode} (a jump
         * target - something else may enter here, so the stack is not ours to assume), or any
         * {@code <init>} invocation. The collected slice is then validated: it must begin with
         * {@code ALOAD 0} (the receiver for the store) and contain no constructor call. When it does
         * not, recovery returns {@code null} and the field is refused <b>by name</b> rather than
         * spliced - loudly declining beats writing a wrong value.
         */
        private static List<AbstractInsnNode> trim(List<AbstractInsnNode> window, FieldInsnNode store) {
            int storeIndex = window.indexOf(store);
            if (storeIndex < 0) {
                return null;
            }
            List<AbstractInsnNode> value = new ArrayList<>();
            for (int i = storeIndex - 1; i >= 0; i--) {
                AbstractInsnNode n = window.get(i);
                if (n instanceof LineNumberNode || n instanceof LabelNode
                        || n instanceof org.objectweb.asm.tree.FrameNode) {
                    break;
                }
                if (n.getOpcode() == Opcodes.INVOKESPECIAL && n instanceof org.objectweb.asm.tree.MethodInsnNode mi
                        && "<init>".equals(mi.name)) {
                    // The mixin constructor's own delegate call. It is not part of any value
                    // expression, and sweeping it up is the defect this method now prevents.
                    break;
                }
                value.add(0, n);
            }
            if (value.isEmpty()) {
                return null;
            }
            // The receiver must be loaded first, and it must be `this`.
            AbstractInsnNode first = value.get(0);
            if (first.getOpcode() != Opcodes.ALOAD
                    || !(first instanceof org.objectweb.asm.tree.VarInsnNode v) || v.var != 0) {
                return null;
            }
            for (AbstractInsnNode n : value) {
                if (n.getOpcode() == Opcodes.INVOKESPECIAL && n instanceof org.objectweb.asm.tree.MethodInsnNode mi
                        && "<init>".equals(mi.name)) {
                    return null;
                }
            }
            List<AbstractInsnNode> out = new ArrayList<>(value);
            out.add(store);
            if (out.get(out.size() - 1).getOpcode() != Opcodes.PUTFIELD) {
                return null;
            }
            return out;
        }

        private static String readText(Path jar, String resource) {
            byte[] bytes = readBytes(jar, resource);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        private static byte[] readBytes(Path jar, String resource) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                ZipEntry e = zip.getEntry(resource);
                if (e == null) {
                    return null;
                }
                try (InputStream in = zip.getInputStream(e)) {
                    return in.readAllBytes();
                }
            } catch (Throwable t) {
                return null;
            }
        }

        private static String jsonString(String json, String key) {
            int i = json.indexOf('"' + key + '"');
            if (i < 0) {
                return null;
            }
            int colon = json.indexOf(':', i);
            int q1 = json.indexOf('"', colon + 1);
            int q2 = json.indexOf('"', q1 + 1);
            return q1 < 0 || q2 < 0 ? null : json.substring(q1 + 1, q2);
        }

        private static List<String> jsonStringArray(String json, String key) {
            List<String> out = new ArrayList<>();
            int i = json.indexOf('"' + key + '"');
            if (i < 0) {
                return out;
            }
            int open = json.indexOf('[', i);
            int close = json.indexOf(']', open + 1);
            if (open < 0 || close < 0) {
                return out;
            }
            for (String part : json.substring(open + 1, close).split(",")) {
                String t = part.trim();
                if (t.startsWith("\"") && t.endsWith("\"") && t.length() > 1) {
                    out.add(t.substring(1, t.length() - 1));
                }
            }
            return out;
        }
    }
}
