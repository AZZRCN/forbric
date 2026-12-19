package dev.forbric.bootstrap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.neoforged.neoforgespi.transformation.BytecodeProvider;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Resolves one JVM-level failure shape: a type that inherits the <b>same default method</b> from two
 * unrelated superinterfaces, so invoking it throws
 * {@code IncompatibleClassChangeError: Conflicting default methods: A.m B.m}.
 *
 * <h2>The shape, and why the host is the one to keep</h2>
 * Measured on the SkyBlock Enhanced pack, with entityculling 1.11.3: NeoForge's patched
 * {@code BlockEntityRenderer} already {@code extends IBlockEntityRendererExtension}; entityculling's
 * {@code BlockEntityRendererMixin} is an <b>interface mixin</b>
 * ({@code @Mixin(BlockEntityRenderer.class) interface ... extends BlockEntityRenderFabricExtension}),
 * so Mixin adds a second superinterface that declares the same {@code getRenderBoundingBox(T)}. Any
 * class implementing the interface then inherits two maximally-specific defaults, and the JVM refuses
 * to pick one. The client dies four seconds into the world.
 *
 * <p>The two bodies in that case are <b>byte-for-byte identical</b>
 * ({@code new AABB(blockEntity.getBlockPos())}). That is the premise this pass insists on: it only
 * acts when every competing default has the same instruction sequence, so delegating to either one is
 * provably behaviour-preserving. If two bodies differ, the pass refuses and says so — a real semantic
 * choice is not this layer's to make.
 *
 * <h2>What it does</h2>
 * It runs <b>after</b> {@code neoforge:mixin}, on the class node FML is about to define, and when it
 * finds a type that directly lists two or more superinterfaces whose transitive closure contains
 * identical defaults for the same {@code name+descriptor}, it adds one concrete declaration of that
 * method to the type, delegating to the interface that belongs to the <b>game/host</b> class files
 * (readable through {@link GameClassSources}). Declaring the method on the type makes it the most
 * specific one, which is exactly what the JVM needs; the mod's interface and its default stay
 * untouched, so nothing that implements only that interface changes.
 *
 * <h2>The delegate is the owner the type already had before Mixin</h2>
 * For a game class the pass reads the <b>original</b> class file from the source FML is transforming
 * and computes its pre-mixin interface closure. The delegate must be the single competing owner inside
 * that closure while at least one other competing owner lies outside it (i.e. a mixin added it). That
 * is a property of the class files, not of a mod id; zero or several such owners means the choice is
 * not provable here, and the pass refuses with a {@code DEFAULT-METHOD-CONFLICT ... not resolved} line.
'
 *
 * <h2>Failure policy</h2>
 * Never a launch failure: any exception is reported as one line and the class is left alone. Every
 * occurrence is printed with the type, the method, both owners and the delegate, so "the pass did not
 * run" and "the pass ran and found nothing" remain distinguishable.
 *
 * <p>The bodies compared here are the <b>declared</b> bodies from {@link BytecodeProvider}: if one of
 * the interfaces is itself rewritten by a mixin before the type is defined, the comparison is about
 * what the mixin declared, not about the final class. That is stated rather than hidden; the measured
 * case has no such interface.
 */
public final class DefaultMethodConflictResolver implements ClassProcessor {

    static final String TOKEN = "DEFAULT-METHOD-CONFLICT";

    private static final ProcessorName NAME = new ProcessorName("forbric", "default_method_conflicts");

    /** FML hands this to {@link #link}; the only way to read another class's bytes at transform time. */
    private static volatile BytecodeProvider provider;

    /** Interface nodes read through the provider, keyed by internal name. Read-only after publication. */
    private static final Map<String, ClassNode> IFACES = new ConcurrentHashMap<>();

    /** Game class source, resolved lazily; {@code null} means "could not resolve", which refuses. */
    private static volatile GameClassSources.Source game;
    private static volatile boolean gameLooked;

    private static volatile boolean announced;

    /** Opt-out switch, so the pass's cost can be measured instead of assumed. */
    static final String PROP = "forbric.bootstrap.defaultMethodConflicts";

    /**
     * Diagnostic switch, {@code -Dforbric.bootstrap.defaultMethodConflictExplain=true}.
     *
     * <p>Per candidate method name+descriptor it prints the owners found, which of them survive the
     * ancestor filter, whether the type declares the method concretely and which owner the pre-mixin
     * hierarchy picks. Added after the pass ran at {@code processed=158} against the entityculling
     * conflict and logged nothing at all: without these four values, "the pass did not see the class",
     * "the class already declares it" and "the ancestor filter dropped one owner" are indistinguishable
     * from the log, and three separate fixes were attempted against a shape that was only guessed at.
     */
    private static final boolean EXPLAIN =
            Boolean.getBoolean("forbric.bootstrap.defaultMethodConflictExplain");

    private static final java.util.concurrent.atomic.AtomicInteger PROCESSED =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * How many types FML asked this pass about.
     *
     * <p>Added to separate two causes that look identical in the log: a type that never reaches the pass at
     * all (FML never consults {@link #handlesClass}) versus a type that is consulted and not claimed. The
     * entityculling interface conflict is the measured case - {@code BlockEntityRenderer} carries the injected
     * superinterface, 620 other classes were processed in the same run, and that class appeared in neither the
     * {@code entered} trace nor any decision line.
     */
    static final java.util.concurrent.atomic.AtomicInteger CONSULTED =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Binary names FML consulted, recorded only while {@link #EXPLAIN} is on.
     *
     * <p>This is what turns "the candidate was never reached" into a number: the shutdown line intersects it
     * with {@link MixinLayoutIndex#targetClassNames()} and reports candidates that FML never asked about,
     * with the first few named. Without that intersection, a missing class and an unclaimed class produce
     * the same empty log.
     */
    private static final Set<String> CONSULTED_NAMES = ConcurrentHashMap.newKeySet();

    /**
     * Reports, once, how much of the candidate set FML never asked this pass about.
     *
     * <p>Printed from {@link #handlesClass} rather than from a shutdown hook because a client that is killed -
     * which is how every timing-limited probe run ends - never runs shutdown hooks at all: the first version of
     * this diagnostic produced no output in the very run it was added for. Triggering at a fixed consultation
     * count costs one comparison per class and is independent of how the process dies. Being a diagnostic it is
     * gated by {@link #EXPLAIN}, and it prints an intersection of two indexes rather than a class name, so it
     * says nothing about any particular mod or class.
     */
    private static void reportUnconsultedOnce() {
        if (UNCONSULTED_REPORTED.get() >= 1) {
            return;
        }
        if (CONSULTED.get() < 400) {
            return;
        }
        if (!UNCONSULTED_REPORTED.compareAndSet(0, 1)) {
            return;
        }

        List<String> never = new ArrayList<>();

        for (String candidate : MixinLayoutIndex.targetClassNames()) {
            if (!CONSULTED_NAMES.contains(candidate)) {
                never.add(candidate);
            }
        }

        Trace.info(TOKEN + " unconsulted candidates=" + never.size() + " of "
                + MixinLayoutIndex.targetClassCount() + " after " + CONSULTED.get() + " consultations, first="
                + String.join(",", never.subList(0, Math.min(12, never.size()))));
    }

    private static final java.util.concurrent.atomic.AtomicInteger UNCONSULTED_REPORTED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger RESOLVED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger REFUSED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong NANOS =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile boolean hookInstalled;

    /**
     * ON by default since 2026-11-20; {@code -Dforbric.bootstrap.defaultMethodConflicts=off} disables it.
     *
     * <p>Why the default had flipped away and why it is back: {@link #handlesClass} used to claim every
     * object type, because {@link SelectionContext} exposes nothing but {@code type()} - no interface
     * list, not even a superclass - so "does this type have two superinterfaces" cannot be answered at
     * selection time. Claiming everything made FML report
     * {@code transformed 99.99% of loaded class which is suspiciously high; it may be attempting
     * mass-ASM} in every client log, and the selection itself cost real time on a client's class count,
     * so the pass was made opt-in and the entityculling conflict it exists for came back: the first
     * full-pack run of 2026-11-20 loaded a world and died four seconds later with
     * {@code Conflicting default methods}, because no run passes the opt-in property.
     *
     * <p>The narrowing that makes ON safe is {@link MixinLayoutIndex#targets}: a type can only acquire a
     * SECOND superinterface from a mixin, and the index built while reading the mods already names every
     * {@code @Mixin} target. That list is the exact candidate set, it is a hash lookup, and it is a
     * vanishing fraction of the classes a client loads, so neither the warning nor the cost returns.
     */
    static boolean enabled() {
        String value = System.getProperty(PROP);

        if (value == null) {
            return true;
        }

        String trimmed = value.trim();

        return !("false".equalsIgnoreCase(trimmed) || "off".equalsIgnoreCase(trimmed));
    }

    /** The transformation bytecode provider, shared with {@link InjectedInterfaceIndex} (same package). */
    static BytecodeProvider providerHandle() {
        return provider;
    }

    @Override
    public ProcessorName name() {
        return NAME;
    }

    /**
     * After Mixin, because the interface this pass has to see is the one a mixin adds. Before FML's
     * frame computation, which is a separate processor and does not need to know about this pass.
     */
    @Override
    public Set<ProcessorName> runsAfter() {
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public void link(LinkContext context) {
        provider = context.bytecodeProvider();

        if (!announced) {
            announced = true;
            Trace.info(TOKEN + " armed (after " + ClassProcessorIds.MIXIN + ", bytecodeProvider="
                    + (provider != null) + ", enabled=" + enabled() + ")");
        }

        if (enabled() && !hookInstalled) {
            hookInstalled = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    long nanos = NANOS.get();
                    int processed = PROCESSED.get();
                    Trace.info(TOKEN + " timing processed=" + processed + " resolved=" + RESOLVED.get()
                            + " refused=" + REFUSED.get() + " totalMs=" + (nanos / 1_000_000L)
                            + " avgUs=" + (processed == 0 ? 0 : nanos / 1000L / processed)
                            + " candidates=" + MixinLayoutIndex.targetClassCount()
                            + " mixinTargets=" + MixinLayoutIndex.size()
                            + " consulted=" + CONSULTED.get());

                    if (EXPLAIN) {
                        List<String> never = new ArrayList<>();

                        for (String candidate : MixinLayoutIndex.targetClassNames()) {
                            if (!CONSULTED_NAMES.contains(candidate)) {
                                never.add(candidate);
                            }
                        }

                        Trace.info(TOKEN + " unconsulted candidates=" + never.size() + " of "
                                + MixinLayoutIndex.targetClassCount() + " first="
                                + String.join(",", never.subList(0, Math.min(12, never.size()))));
                    }
                }, "forbric-default-conflict-timing"));
            } catch (Throwable t) {
                Trace.warn(TOKEN + " timing hook unavailable (" + t + ")");
            }
        }
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        CONSULTED.incrementAndGet();

        if (EXPLAIN) {
            CONSULTED_NAMES.add(context.type().getClassName());
            reportUnconsultedOnce();
        }

        if (provider == null || !enabled()) {
            return false;
        }
        if (context.empty() || context.type().getSort() != Type.OBJECT) {
            return false;
        }

        // Narrowed 2026-11-20, and this is what makes the pass affordable again. A second superinterface
        // can only arrive through a mixin, so the mixin-target index is the exact candidate list; see
        // enabled() for what claiming every object type cost. A class that the index does not name cannot
        // be rewritten by this pass anyway - processClass would return NO_REWRITE - so the narrowing
        // removes work without removing coverage.
        String name = context.type().getClassName();

        if (MixinLayoutIndex.targets(name)) {
            return true;
        }

        // A type can also be the one that BREAKS without being a mixin target: it merely implements a target
        // interface that acquired a new superinterface, and inherits both defaults. Such a type is named
        // exactly by InjectedInterfaceIndex, computed once from the mixin classes and the game jar. This is
        // the case that was missing while the pass claimed target classes only - measured 2026-11-20 on
        // entityculling, where BlockEntityRenderer is the mixin target but VaultRenderer is the class that
        // dies, and neither of them ever reached processClass.
        java.util.Set<String> implementors = InjectedInterfaceIndex.implementors();

        return implementors != null && implementors.contains(name.replace('.', '/'));
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        ClassNode node = context.node();

        if (EXPLAIN && node != null) {
            // The interface count is the value that decides this pass, and it is also the value that differs
            // between "Mixin has injected the second superinterface already" and "this pass is running before
            // that injection". Printed per claimed class so the two cases are distinguishable from one log.
            Trace.info(TOKEN + " entered " + node.name + " interfaces="
                    + (node.interfaces == null ? -1 : node.interfaces.size()));
        }

        // One direct interface is enough. Requiring two was wrong, and it was the LAST silent gate on the
        // entityculling case: measured 2026-11-20, VaultRenderer entered with interfaces=1 and returned here, while
        // the two competing defaults are both inside that single interface's closure (BlockEntityRenderer extends
        // the host extension and Mixin adds the mod one). The closure walk below is what decides whether a conflict
        // exists; a count on the type's own interface list is not a proxy for that.
        if (node == null || node.interfaces == null || node.interfaces.isEmpty()) {
            return ComputeFlags.NO_REWRITE;
        }

        long start = System.nanoTime();

        try {
            boolean changed = resolve(node);
            return changed ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
        } catch (Throwable t) {
            Trace.warn(TOKEN + " " + context.type().getClassName() + " left alone (" + t + ")");
            return ComputeFlags.NO_REWRITE;
        } finally {
            NANOS.addAndGet(System.nanoTime() - start);
            PROCESSED.incrementAndGet();
        }
    }

    /** @return whether a method was added to the node */
    private static boolean resolve(ClassNode node) {
        Map<String, ClassNode> superInterfaces = closure(node);

        if (superInterfaces.isEmpty()) {
            if (EXPLAIN) {
                Trace.info(TOKEN + " bail " + node.name + " reason=no-superinterfaces");
            }
            return false;
        }

        // name+desc -> every default declared for it, with its owner
        Map<String, List<Default>> defaults = new LinkedHashMap<>();

        for (ClassNode iface : superInterfaces.values()) {
            if (iface.methods == null) {
                continue;
            }
            for (MethodNode m : iface.methods) {
                if (!isDefault(m)) {
                    continue;
                }
                defaults.computeIfAbsent(m.name + m.desc, k -> new ArrayList<>())
                        .add(new Default(iface.name, m));
            }
        }

        boolean changed = false;

        for (Map.Entry<String, List<Default>> entry : defaults.entrySet()) {
            List<Default> group = entry.getValue();

            if (group.size() < 2) {
                continue;
            }
            String name = group.get(0).method().name;
            String desc = group.get(0).method().desc;
            List<String> owners = new ArrayList<>();

            for (Default d : group) {
                if (!owners.contains(d.owner())) {
                    owners.add(d.owner());
                }
            }

            List<String> conflicting = conflictingOwners(owners, superInterfaces);

            if (EXPLAIN) {
                Trace.info(TOKEN + " explain " + node.name + "." + name + desc + " owners="
                        + String.join(",", owners) + " conflicting=" + String.join(",", conflicting)
                        + " declaresConcrete=" + declares(node, name, desc)
                        + " preMixinOwner=" + preMixinOwner(node, conflicting));
            }

            if (conflicting.size() < 2) {
                if (EXPLAIN) {
                    Trace.info(TOKEN + " bail " + node.name + "." + name + desc
                            + " reason=not-two-competing owners=" + String.join(",", owners)
                            + " conflicting=" + String.join(",", conflicting));
                }
                continue; // one owner listed twice, or a more specific owner already wins
            }
            if (declares(node, name, desc)) {
                if (EXPLAIN) {
                    Trace.info(TOKEN + " bail " + node.name + "." + name + desc
                            + " reason=declared-concretely");
                }
                continue; // the type (or its own mixin) already resolves it
            }

            String body = methodBody(group.get(0).method());

            for (Default d : group) {
                if (!body.equals(methodBody(d.method()))) {
                    REFUSED.incrementAndGet();
                    Trace.info(TOKEN + " " + node.name + "." + name + desc
                            + " NOT resolved: bodies differ between " + String.join(" and ", conflicting)
                            + ". Choosing one would change behaviour, so the class is left alone.");
                    body = null;
                    break;
                }
            }

            if (body == null) {
                continue;
            }

            String host = preMixinOwner(node, conflicting);

            if (host == null) {
                Trace.info(TOKEN + " " + node.name + "." + name + desc
                        + " NOT resolved: the competing owners " + String.join(", ", conflicting)
                        + "; exactly one of them must be a superinterface the type already had before"
                        + " Mixin and the other(s) must have been added by a mixin, and that is not"
                        + " the case here.");
                continue;
            }

            MethodNode delegated = find(group, host, name, desc);

            // The generated body calls the host default with INVOKESPECIAL, which the JVM permits only when that
            // interface is a DIRECT superinterface (the `Iface.super.m()` form). The host owner is usually inherited
            // indirectly - VaultRenderer implements BlockEntityRenderer, which extends the NeoForge extension - and
            // the verifier rejected exactly that on 2026-11-20: "Bad invokespecial instruction: interface method to
            // invoke is not in a direct superinterface", surfacing as a Polytone init failure one frame away.
            // Listing the interface directly is legal because it is already in the type's superinterface closure,
            // and it is what makes the generated call verifiable.
            if (!node.interfaces.contains(host)) {
                node.interfaces.add(host);
            }

            node.methods.add(delegateMethod(node, delegated, host));
            changed = true;
            Trace.info(TOKEN + " " + node.name + "." + name + desc + " resolved: " + conflicting.size()
                    + " identical default bodies (" + String.join(", ", conflicting) + "), delegate=" + host
                    + " (the host one)");
        }

        return changed;
    }

    /** Transitive superinterface closure of the node, excluding the node itself. */
    private static Map<String, ClassNode> closure(ClassNode node) {
        Map<String, ClassNode> out = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>(node.interfaces);

        while (!queue.isEmpty()) {
            String name = queue.poll();

            if (name == null || name.equals(node.name) || out.containsKey(name)) {
                continue;
            }
            ClassNode iface = read(name);

            if (iface == null) {
                continue;
            }
            out.put(name, iface);

            // The edge Mixin adds at runtime: the injected superinterface is not in any original class file, so a
            // closure built from original bytes cannot reach it and the conflict stays invisible.
            for (String injected : InjectedInterfaceIndex.injectedSuperinterfaces(name)) {
                if (!out.containsKey(injected)) {
                    queue.add(injected);
                }
            }

            if (iface.interfaces != null) {
                queue.addAll(iface.interfaces);
            }
        }

        return out;
    }

    private static ClassNode read(String internalName) {
        ClassNode cached = IFACES.get(internalName);

        if (cached != null) {
            return cached;
        }

        BytecodeProvider current = provider;

        if (current != null) {
            try {
                byte[] bytes = current.getByteCode(internalName.replace('/', '.'));
                ClassNode node = new ClassNode();

                if (bytes != null) {
                    new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
                    IFACES.put(internalName, node);
                    return node;
                }
            } catch (Throwable t) {
                // falls through to the mod-jar read below
            }
        }

        // The provider serves host classes only - measured: 25 mod mixin classes, 25 null reads. Interface bytes
        // for a MOD-provided interface (the injected one) have to come from the jar the mixin was indexed from.
        byte[] fromJar = InjectedInterfaceIndex.readModClassBytes(internalName);

        if (fromJar == null) {
            return null;
        }
        try {
            ClassNode node = new ClassNode();
            new ClassReader(fromJar).accept(node, ClassReader.SKIP_FRAMES);
            IFACES.put(internalName, node);
            return node;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isDefault(MethodNode m) {
        int excluded = Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE;

        return (m.access & excluded) == 0 && !"<init>".equals(m.name) && !"<clinit>".equals(m.name);
    }

    /**
     * Whether the type already disposes of {@code name+desc} by a <b>concrete</b> declaration.
     *
     * <p>An ABSTRACT declaration does not belong here, and treating it as one is what let the pass stay silent
     * on the very case it was written for. A mixin that copies an interface's methods into the target can leave
     * the target with an abstract declaration of the contested method; implementors then still inherit two
     * maximally-specific defaults and the JVM still refuses to pick one, while this method answered "already
     * resolved" and the class was left alone. Measured 2026-11-20: the pass ran
     * ({@code processed=158 candidates=750}), logged nothing at all, and the client died on
     * {@code Conflicting default methods ... getRenderBoundingBox} four seconds into the world.
     */
    private static boolean declares(ClassNode node, String name, String desc) {
        if (node.methods == null) {
            return false;
        }
        for (MethodNode m : node.methods) {
            if (!m.name.equals(name) || !m.desc.equals(desc)) {
                continue;
            }
            if ((m.access & Opcodes.ACC_ABSTRACT) == 0) {
                return true;
            }
        }
        return false;
    }

    private static MethodNode find(List<Default> group, String owner, String name, String desc) {
        for (Default d : group) {
            if (d.owner().equals(owner) && d.method().name.equals(name) && d.method().desc.equals(desc)) {
                return d.method();
            }
        }
        return group.get(0).method();
    }

    /**
     * Drops owners that are <b>ancestors</b> of another owner in the same group.
     *
     * <p>When one superinterface extends the other, the JVM already resolves the method to the more
     * specific declaration and there is no conflict, so nothing is owed. Measured on the pack:
     * {@code Component} and {@code FormattedText} both declare {@code getString()} with different
     * bodies and this filter is what keeps that legitimate pair out of the report.
     */
    private static List<String> conflictingOwners(List<String> owners, Map<String, ClassNode> interfaces) {
        List<String> out = new ArrayList<>(owners);

        for (String a : owners) {
            for (String b : owners) {
                if (!a.equals(b) && isSubinterface(a, b, interfaces)) {
                    out.remove(b); // b is an ancestor: the JVM picks a, so b is not competing
                }
            }
        }

        return out;
    }

    private static boolean isSubinterface(String maybeChild, String maybeParent,
            Map<String, ClassNode> interfaces) {
        Deque<String> queue = new ArrayDeque<>();
        ClassNode child = interfaces.get(maybeChild);

        if (child == null) {
            child = read(maybeChild);
        }
        if (child == null || child.interfaces == null) {
            return false;
        }
        queue.addAll(child.interfaces);

        Set<String> seen = new java.util.LinkedHashSet<>();

        while (!queue.isEmpty()) {
            String name = queue.poll();

            if (name == null || !seen.add(name)) {
                continue;
            }
            if (name.equals(maybeParent)) {
                return true;
            }
            ClassNode iface = interfaces.get(name);

            if (iface == null) {
                iface = read(name);
            }
            if (iface != null && iface.interfaces != null) {
                queue.addAll(iface.interfaces);
            }
        }

        return false;
    }
    /**
     * The owner that was already in the type's hierarchy <b>before</b> Mixin ran.
     *
     * <p>This is the provable form of "the host one": the original class file is read from the game
     * source FML is transforming, its pre-mixin interface closure is computed with the same bytecode
     * provider this pass uses, and the delegate must be the single conflicting owner inside that
     * closure while at least one other conflicting owner must lie outside it (i.e. a mixin added it).
     * No mod id and no module name is involved.
     */
    private static String preMixinOwner(ClassNode node, List<String> owners) {
        Set<String> original = originalClosure(node);

        if (original == null) {
            if (EXPLAIN) {
                Trace.info(TOKEN + " preMixin " + node.name + " original=<null> (game source unavailable, or the"
                        + " class is not in the game jar) - the delegate cannot be proven, so the refusal below is"
                        + " about the PROOF and not about the conflict");
            }
            return null; // not a game class: the pre-mixin hierarchy is not available here
        }
        List<String> before = new ArrayList<>();
        List<String> after = new ArrayList<>();

        for (String owner : owners) {
            if (original.contains(owner)) {
                before.add(owner);
            } else {
                after.add(owner);
            }
        }

        if (EXPLAIN) {
            Trace.info(TOKEN + " preMixin " + node.name + " before=" + String.join(",", before) + " after="
                    + String.join(",", after) + " originalSize=" + original.size());
        }

        if (before.size() != 1 || after.isEmpty()) {
            return null;
        }
        return before.get(0);
    }

    /** Transitive superinterface closure of the class as it exists in the game jar, or null. */
    private static Set<String> originalClosure(ClassNode node) {
        GameClassSources.Source source = gameSource();

        if (source == null) {
            return null;
        }
        ClassNode original;

        try {
            original = GameClassNodes.read(source, node.name.replace('/', '.'));
        } catch (Throwable t) {
            return null;
        }
        if (original == null) {
            return null;
        }

        Set<String> out = new java.util.LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(original.interfaces == null ? List.of() : original.interfaces);

        while (!queue.isEmpty()) {
            String name = queue.poll();

            if (name == null || name.equals(node.name) || out.contains(name)) {
                continue;
            }
            // Read from the GAME JAR, never through read(). Measured 2026-11-20: read() goes through the
            // transformation bytecode provider, which hands back the CURRENT (already mixin-transformed) bytes, so
            // the "pre-mixin" closure of VaultRenderer already contained entityculling's injected interface -
            // before=[BlockEntityRenderFabricExtension, IBlockEntityRendererExtension], after=[], originalSize=4 -
            // and the pass refused to name a delegate because no owner looked mixin-added. The premise it needs is
            // "what this class looked like before Mixin", and only the jar holds that.
            ClassNode iface = GameClassNodes.read(source, name.replace('/', '.'));

            // A HOST interface can live outside the Minecraft jar: NeoForge ships its extension interfaces in
            // neoforge-<ver>-universal.jar, and measured 2026-11-20 the walk stopped on exactly that -
            // originalStep ... IBlockEntityRendererExtension read=false parents=-1 - which left the pre-mixin
            // closure without the host owner and made the pass answer before=[] after=[both] and refuse.
            // The fallback is limited to classes that are NOT mod classes: mod bytes would be contaminated by the
            // very mixin being reasoned about, and reading them here is what previously made both owners look
            // "already present".
            if (iface == null && InjectedInterfaceIndex.readModClassBytes(name) == null) {
                iface = read(name);
            }

            if (EXPLAIN) {
                Trace.info(TOKEN + " originalStep " + node.name + " -> " + name + " read="
                        + (iface != null) + " parents="
                        + (iface == null || iface.interfaces == null ? -1 : iface.interfaces.size()));
            }

            if (iface == null) {
                continue;
            }
            out.add(name);

            if (iface.interfaces != null) {
                queue.addAll(iface.interfaces);
            }
        }

        return out;
    }

    private static GameClassSources.Source gameSource() {
        if (!gameLooked) {
            synchronized (DefaultMethodConflictResolver.class) {
                if (!gameLooked) {
                    try {
                        game = GameClassSources.resolve();
                    } catch (Throwable t) {
                        game = null;
                    }
                    gameLooked = true;
                }
            }
        }
        return game;
    }

    /**
     * The instruction sequence of a method, with branch targets replaced by their position in this
     * method. Two methods with equal keys execute the same operations; that is the property the
     * delegation rests on.
     */
    static String methodBody(MethodNode m) {
        StringBuilder out = new StringBuilder();
        Map<LabelNode, Integer> labels = new HashMap<>();
        int next = 0;

        if (m.instructions != null) {
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof LabelNode label) {
                    int index = labels.computeIfAbsent(label, k -> -1);
                    if (index < 0) {
                        labels.put(label, next++);
                    }
                }
            }
        }

        if (m.instructions != null) {
            for (AbstractInsnNode insn : m.instructions) {
                int opcode = insn.getOpcode();

                if (opcode < 0) {
                    if (insn instanceof LabelNode label) {
                        out.append("L").append(labels.get(label)).append(';');
                    }
                    continue;
                }
                out.append(opcode).append(':');

                if (insn instanceof MethodInsnNode mi) {
                    out.append(mi.owner).append('.').append(mi.name).append(mi.desc);
                } else if (insn instanceof FieldInsnNode fi) {
                    out.append(fi.owner).append('.').append(fi.name).append(':').append(fi.desc);
                } else if (insn instanceof TypeInsnNode ti) {
                    out.append(ti.desc);
                } else if (insn instanceof LdcInsnNode li) {
                    out.append(li.cst);
                } else if (insn instanceof VarInsnNode vi) {
                    out.append(vi.var);
                } else if (insn instanceof IincInsnNode ii) {
                    out.append(ii.var).append(',').append(ii.incr);
                } else if (insn instanceof IntInsnNode in) {
                    out.append(in.operand);
                } else if (insn instanceof JumpInsnNode ji) {
                    out.append(labels.getOrDefault(ji.label, -1));
                }
                out.append(';');
            }
        }

        if (m.tryCatchBlocks != null) {
            for (var block : m.tryCatchBlocks) {
                out.append("try").append(labels.getOrDefault(block.start, -1)).append('-')
                        .append(labels.getOrDefault(block.end, -1)).append('>')
                        .append(labels.getOrDefault(block.handler, -1)).append(':')
                        .append(block.type).append(';');
            }
        }

        return out.toString();
    }

    private static MethodNode delegateMethod(ClassNode node, MethodNode source, String owner) {
        MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, source.name, source.desc, null,
                source.exceptions == null ? null : source.exceptions.toArray(new String[0]));

        m.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));

        int slot = 1;
        for (Type arg : Type.getArgumentTypes(source.desc)) {
            m.instructions.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
            slot += arg.getSize();
        }

        m.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, owner, source.name, source.desc, true));
        m.instructions.add(new InsnNode(Type.getReturnType(source.desc).getOpcode(Opcodes.IRETURN)));

        m.maxStack = slot;
        m.maxLocals = slot;
        return m;
    }

    private record Default(String owner, MethodNode method) {}

    public DefaultMethodConflictResolver() {}

}
