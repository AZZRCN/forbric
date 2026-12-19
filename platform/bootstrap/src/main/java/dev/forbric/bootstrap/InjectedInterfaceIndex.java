package dev.forbric.bootstrap;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.neoforgespi.transformation.BytecodeProvider;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * The classes that can inherit a superinterface a mod's mixin injects.
 *
 * <h2>Why this index exists</h2>
 * A Fabric mod can add an interface to a Minecraft type with a one-line interface mixin - entityculling 1.11.3
 * does exactly that with {@code @Mixin(BlockEntityRenderer.class) interface ... extends
 * BlockEntityRenderFabricExtension}. When the added interface declares a default method that the host's own
 * superinterface also declares, every IMPLEMENTOR that does not override it inherits two maximally-specific
 * defaults and the JVM refuses to choose one ({@code IncompatibleClassChangeError: Conflicting default
 * methods}).
 *
 * <p>{@link DefaultMethodConflictResolver} can repair that by declaring the method on the type that has the
 * conflict - but only for types FML asks it about, and measurement on 2026-11-20 settled what that means: 620
 * types reached the pass, {@code BlockEntityRenderer} was not one of them, and NEITHER was any other interface
 * ({@code BlockGetter}, {@code Container}, {@code EntityGetter} all absent). Host interfaces are not routed
 * through the {@code ClassProcessor} pipeline at all, so the conflict cannot be repaired on the interface. It
 * has to be repaired on an implementor such as {@code VaultRenderer}, which is not a mixin target either and
 * therefore was never a candidate.
 *
 * <h2>What it computes, and from what</h2>
 * It reads the mixin classes that {@link MixinLayoutIndex} already indexed, takes the interfaces those classes
 * declare (that is the interface set Mixin will add), keeps the ones whose target is itself an interface, and
 * then walks the game jar once to find every class whose superinterface closure contains one of them. The
 * result is a hash set of internal names: exact, small, and derived from class files - no mod id, no module
 * name, no per-mod branch.
 *
 * <h2>Failure policy</h2>
 * Every failure path returns {@code null}, which the resolver reads as "no extra candidates" and falls back to
 * its previous behaviour. A missing index must not turn into a launch failure, and it must not silently look
 * like "nothing to repair" either: the resolver states which mode it is in on its own trace line.
 */
final class InjectedInterfaceIndex {

    private static final AtomicBoolean BUILT = new AtomicBoolean();

    private static volatile Set<String> implementors;

    private static volatile int injectedInterfaceCount = -1;

    private InjectedInterfaceIndex() {
    }

    /** Internal names ({@code a/b/C}) of types that implement an injected interface, or {@code null}. */
    static Set<String> implementors() {
        if (BUILT.compareAndSet(false, true)) {
            try {
                implementors = build();
            } catch (Throwable t) {
                Trace.warn("INJECTED-INTERFACE-INDEX unavailable (" + t + ")");
                implementors = null;
            }
        }

        return implementors;
    }

    static int injectedInterfaceCount() {
        return injectedInterfaceCount;
    }

    private static Set<String> build() throws Exception {
        Set<String> injected = injectedInterfaces();
        Set<String> seeds = interfaceTargetSeeds();

        if (seeds.isEmpty()) {
            injectedInterfaceCount = 0;
            Trace.info("INJECTED-INTERFACE-INDEX built injected=" + injected.size()
                    + " seeds=0 implementors=0 - no mixin adds an interface to a target that is itself an"
                    + " interface, so no implementor can inherit a second superinterface. This line exists"
                    + " because an empty index, a failed index and an index that simply did not match the"
                    + " failing class all read as silence.");
            return Set.of();
        }
        injectedInterfaceCount = seeds.size();

        GameClassSources.Source source = GameClassSources.resolve();

        if (source == null) {
            Trace.warn("INJECTED-INTERFACE-INDEX no game class source, seeds=" + seeds.size()
                    + " => falling back to mixin targets only");
            return null;
        }

        Map<String, ClassShape> shapes = readGameShapes(source.path());

        if (shapes.isEmpty()) {
            Trace.warn("INJECTED-INTERFACE-INDEX the game source at " + source.path()
                    + " yielded no classes, seeds=" + seeds.size() + " => falling back");
            return null;
        }

        // The seed is the TARGET interface, not the injected interface. The injected interface exists only after
        // Mixin runs, so it is absent from every original class file and a closure walk can never reach it -
        // measured: injected=3, implementors=0. What a class DOES declare in its own bytes is the target
        // (VaultRenderer implements BlockEntityRenderer), so the target is what the walk must start from.
        Set<String> out = new HashSet<>();
        Map<String, Boolean> memo = new HashMap<>();

        for (ClassShape shape : shapes.values()) {
            if (shape.interfaceName()) {
                continue; // interfaces are not routed through the processor; repairing them is impossible here
            }
            for (String direct : shape.interfaces()) {
                if (reachesInjected(direct, seeds, shapes, memo, new HashSet<>())) {
                    out.add(shape.name());
                    break;
                }
            }
        }

        Trace.info("INJECTED-INTERFACE-INDEX built injected=" + injected.size() + " implementors=" + out.size()
                + " gameClasses=" + shapes.size() + " source=" + source.path());

        return out;
    }

    private static boolean reachesInjected(String interfaceName, Set<String> injected,
            Map<String, ClassShape> shapes, Map<String, Boolean> memo, Set<String> onPath) {
        if (injected.contains(interfaceName)) {
            return true;
        }

        Boolean cached = memo.get(interfaceName);

        if (cached != null) {
            return cached;
        }
        if (!onPath.add(interfaceName)) {
            return false; // a cycle: nothing new to learn down this path
        }

        boolean result = false;
        ClassShape shape = shapes.get(interfaceName);

        if (shape != null) {
            for (String parent : shape.interfaces()) {
                if (reachesInjected(parent, injected, shapes, memo, onPath)) {
                    result = true;
                    break;
                }
            }
        } else {
            ClassShape foreign = readShape(interfaceName);

            if (foreign != null) {
                for (String parent : foreign.interfaces()) {
                    if (reachesInjected(parent, injected, shapes, memo, onPath)) {
                        result = true;
                        break;
                    }
                }
            }
        }

        onPath.remove(interfaceName);
        memo.put(interfaceName, result);

        return result;
    }

    /**
     * The interfaces Mixin will add: the {@code interfaces} declared by the mixin classes of every candidate
     * whose target is itself an interface. A class target cannot pass the interface on to other types, so it is
     * not interesting here.
     */
    /** Internal names of the mixin targets that are themselves interfaces and that some mixin adds to. */
    private static Set<String> interfaceTargetSeeds() {
        Set<String> out = new HashSet<>();

        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.allMixinClasses()) {
            if (ref.internalName() == null) {
                continue;
            }
            for (String target : ref.targets()) {
                String internal = target.replace('.', '/');
                ClassShape shape = readShape(internal);

                if (shape != null && shape.interfaceName()) {
                    out.add(internal);
                }
            }
        }

        return out;
    }

    /** Internal target interface name -> the interfaces Mixin adds to it. Filled by {@link #injectedInterfaces}. */
    private static final Map<String, Set<String>> EDGES = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The interfaces Mixin will add to {@code targetInternal}, or an empty set.
     *
     * <p>This is the edge that original class files cannot express. {@link DefaultMethodConflictResolver} walks a
     * type's superinterface closure through the transformation bytecode provider, which returns the ORIGINAL bytes
     * of every host class, so the injected superinterface is simply absent from that walk - measured: the resolver
     * claimed all 113 implementors, logged nothing, and the client still died on
     * {@code Conflicting default methods ... getRenderBoundingBox}. Modelling the edge here is what lets the
     * resolver see a conflict that only exists after Mixin has run.
     */
    static Set<String> injectedSuperinterfaces(String targetInternal) {
        Set<String> edges = EDGES.get(targetInternal);

        return edges == null ? Set.of() : edges;
    }

    /** Bytes of a MOD class, which the transformation provider does not serve; {@code null} when unknown. */
    static byte[] readModClassBytes(String internalName) {
        return readFromMixinJar(internalName);
    }

    private static Set<String> injectedInterfaces() {
        Set<String> out = new HashSet<>();
        int targets = 0;
        int interfaceTargets = 0;
        int candidatesRead = 0;
        int candidatesMissing = 0;
        Set<String> interfaceTargetNames = new HashSet<>();

        for (String target : MixinLayoutIndex.targetClassNames()) {
            targets++;
            ClassShape targetShape = readShape(target.replace('.', '/'));

            if (targetShape != null && targetShape.interfaceName()) {
                interfaceTargets++;
                interfaceTargetNames.add(target);
            }
        }

        // Iterated over the indexed mixin CLASSES rather than over the per-target candidate lists: the candidate
        // record's name field is display-oriented, and keying on it measured 0 reads out of 25 classes.
        for (MixinLayoutIndex.MixinClassRef ref : MixinLayoutIndex.allMixinClasses()) {
            ClassShape mixin = readShape(ref.internalName());

            if (mixin == null) {
                candidatesMissing++;
                continue;
            }

            List<String> added = new ArrayList<>();

            for (String iface : mixin.interfaces()) {
                if (!iface.startsWith("org/spongepowered/")) {
                    added.add(iface);
                    out.add(iface);
                }
            }

            if (added.isEmpty()) {
                continue;
            }
            candidatesRead++;

            for (String target : ref.targets()) {
                String internal = target.replace('.', '/');
                ClassShape targetShape = readShape(internal);

                if (targetShape != null && targetShape.interfaceName()) {
                    EDGES.computeIfAbsent(internal, k -> new HashSet<>()).addAll(added);
                }
            }
        }

        // Printed unconditionally: when the answer is "injected=0", these four numbers are what says whether the
        // cause is "no mixin targets an interface", "no indexed mixin class stands on an interface target", or
        // "the mixin bytes could not be read". Without them the empty result is indistinguishable, which is how
        // the first version of this index cost a whole run.
        Trace.info("INJECTED-INTERFACE-INDEX scan targets=" + targets + " interfaceTargets=" + interfaceTargets
                + " mixinClasses=" + MixinLayoutIndex.allMixinClasses().size()
                + " candidatesRead=" + candidatesRead + " candidatesMissing=" + candidatesMissing
                + " injected=" + out.size());

        return out;
    }

    /**
     * Reads one class: from the mod jar the mixin came from when known, otherwise through the transformation
     * bytecode provider (which is what host interfaces need).
     *
     * <p>The jar path comes FIRST and the provider second, in that order, because the provider cannot serve mod
     * classes - measured on the FO pack: 25 mixin classes stood on interface targets and every single read through
     * the provider returned null, so the injected set was empty and the index silently had nothing to say.
     */
    private static ClassShape readShape(String internalName) {
        byte[] fromJar = readFromMixinJar(internalName);

        if (fromJar != null) {
            ClassShape shape = parse(fromJar);

            if (shape != null) {
                return shape;
            }
        }

        BytecodeProvider provider = DefaultMethodConflictResolver.providerHandle();

        if (provider == null) {
            return null;
        }
        try {
            byte[] bytes = provider.getByteCode(internalName.replace('/', '.'));

            return bytes == null ? null : parse(bytes);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readFromMixinJar(String internalName) {
        var jar = MixinLayoutIndex.jarOfMixinClass(internalName);

        if (jar == null) {
            return null;
        }
        try {
            return jar.readFile(internalName + ".class");
        } catch (Throwable t) {
            return null;
        }
    }

    private static Map<String, ClassShape> readGameShapes(Path path) throws Exception {
        Map<String, ClassShape> out = new HashMap<>();

        if (Files.isDirectory(path)) {
            try (var stream = Files.walk(path)) {
                for (Path file : (Iterable<Path>) stream.filter(p -> p.toString().endsWith(".class"))::iterator) {
                    byte[] bytes = Files.readAllBytes(file);
                    ClassShape shape = parse(bytes);

                    if (shape != null) {
                        out.put(shape.name(), shape);
                    }
                }
            }

            return out;
        }

        try (ZipFile zip = new ZipFile(path.toFile())) {
            var entries = zip.entries();

            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();

                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    ClassShape shape = parse(in.readAllBytes());

                    if (shape != null) {
                        out.put(shape.name(), shape);
                    }
                }
            }
        }

        return out;
    }

    private static ClassShape parse(byte[] bytes) {
        ClassShape[] holder = new ClassShape[1];

        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                holder[0] = new ClassShape(name, (access & Opcodes.ACC_INTERFACE) != 0,
                        interfaces == null ? List.of() : List.of(interfaces));
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        return holder[0];
    }

    private record ClassShape(String name, boolean interfaceName, List<String> interfaces) {
    }
}
