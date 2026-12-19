package dev.forbric.bootstrap;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * The constructor shapes a mod compiled against <b>vanilla</b> can legally call but the
 * <b>NeoForge-patched host</b> no longer declares, and the <b>neutral default</b> that reproduces the
 * missing argument.
 *
 * <h2>The measured shape (2026-12-06)</h2>
 *
 * <p>Vanilla {@code LootPool} declares one constructor:
 *
 * <pre>
 *   private LootPool(List, List, List, NumberProvider, NumberProvider)
 * </pre>
 *
 * <p>The NeoForge-patched host declares <b>only</b>:
 *
 * <pre>
 *   private LootPool(List, List, List, NumberProvider, NumberProvider, Optional&lt;String&gt;)
 * </pre>
 *
 * <p>NeoForge's patch appends a trailing {@code java.util.Optional<String>} (the pool's optional
 * name; {@code neoforge/patches/.../LootPool.java.patch}) and the constructor body is
 * {@code this.name = name.orElse(null)}. The host's own builder supplies
 * {@code Optional.ofNullable(this.name)} where {@code name} is {@code null} unless the mod called
 * {@code Builder.name(...)}, so the host itself constructs the object with {@code Optional.empty()}
 * whenever the added feature is unused. That is the default this index records: it is the host's own
 * unset value, not an invention.
 *
 * <p>A mod compiled against vanilla (bclib's {@code LootPoolMixin}, measured) calls the five-argument
 * form. The call is emitted by Mixin into {@code LootPool} itself, so the post-Mixin class node the
 * platform is handed contains a call whose owner is the class being transformed and whose descriptor
 * the class no longer declares. That is the exact condition this index detects.
 *
 * <h2>The general rule, and its boundary</h2>
 *
 * <p>The index is built by comparing the two class files of the same class, <b>vanilla against
 * patched</b>. For every vanilla constructor descriptor that the patched host does not declare, the
 * index looks for a host descriptor that has the vanilla parameter list as a <b>strict prefix</b>,
 * in the same order with identical types, where every appended parameter has a canonical neutral
 * value:
 *
 * <ul>
 *   <li>{@code java.util.Optional}, {@code OptionalInt}, {@code OptionalLong},
 *       {@code OptionalDouble} &rarr; the type's own {@code empty()};</li>
 *   <li>a primitive &rarr; its zero ({@code 0}/{@code 0L}/{@code 0.0f}/{@code 0.0d}/{@code false}).</li>
 * </ul>
 *
 * <p>If no such host descriptor exists, the divergence is recorded as a <b>named refusal</b>: the
 * vanilla constructor was removed, reordered, or a parameter's type changed, and no general mapping
 * can be invented without lying about a mod's semantics. A refusal is printed only when a real call
 * site uses that descriptor.
 *
 * <p>Comparing against vanilla is load-bearing, and a first version without it was discarded: a
 * pure prefix rule over the host alone yielded <b>3,494</b> "bridgeable" shapes, because every
 * shorter prefix of every constructor with primitive parameters qualifies. That rule would also have
 * silently bridged a mod built for another Minecraft version - the pack's second corpus hit,
 * {@code TextureTarget(String,int,int,boolean)}, is a 26.1-era call that vanilla 26.2 does not
 * declare either, and zero-filling it would be a wrong value, not a repair. With the vanilla
 * baseline the index contains exactly the shapes NeoForge itself changed.
 *
 * <p>The prefix rule is also what distinguishes an append from a <b>reorder</b>: a reordered
 * constructor has no prefix relationship, so it is refused rather than mapped. This pack's corpus
 * (253 jars, 68,538 classes, 160,036 constructor references) contains exactly one NeoForge-caused
 * host shape (this one); the scan is in {@code probe/evidence/CTOR-SHAPE-2026-12-06.md}.
 *
 * <h2>Why the index reads the patched host, not the version jar</h2>
 *
 * <p>The bridge must target the jar that will actually define the class. The launcher sets
 * {@code -Dforbric.bootstrap.gameClasses} to the staged <b>patched</b> jar
 * ({@code launch-real-client.ps1}), and {@link GameClassSources} honours that override, so this
 * index and the access-widener translator read the same bytes. The version jar
 * ({@code versions/26.2-NeoForge/26.2-NeoForge.jar}) is byte-identical to vanilla 26.2; it is the
 * <b>baseline</b> ({@link GameClassSources#resolveVanilla()}), never the host.
 */
final class HostConstructorBridgeIndex {

    /** Proof of life / summary. */
    static final String STATE = "FORBRIC_CONSTRUCTOR_BRIDGE_INDEX";

    /** A vanilla constructor the host no longer declares, and the host shape that extends it. */
    record Bridge(String owner, String oldDescriptor, String newDescriptor,
            List<String> appendedDefaults, String evidence) {}

    /** A vanilla constructor shape that is <b>not</b> bridgeable, kept so a call can be refused. */
    record Refusal(String owner, String oldDescriptor, String reason) {}

    private record Owner(Map<String, Bridge> bridges, Map<String, Refusal> refusals) {}

    private static Map<String, Owner> owners = Map.of();
    private static boolean built;
    private static boolean failed;
    private static String note = "not built yet";

    private HostConstructorBridgeIndex() {}

    static synchronized void build() {
        if (built) {
            return;
        }
        built = true;
        try {
            GameClassSources.Source hostSource = GameClassSources.resolve();
            GameClassSources.Source vanillaSource = GameClassSources.resolveVanilla();
            if (hostSource == null) {
                failed = true;
                note = "the patched host's class files could not be located; no constructor call site"
                        + " is bridged. Attempts: " + GameClassSources.attempts();
                Trace.warn(STATE + " " + note);
                return;
            }
            if (vanillaSource == null) {
                // Fail closed, loudly. Without the baseline an appended parameter cannot be told
                // apart from a Minecraft-version mismatch, and guessing would be the silent-wrong-
                // value failure this project exists to catch.
                failed = true;
                note = "the vanilla baseline jar could not be located, so a patched constructor"
                        + " cannot be told apart from a version mismatch; no constructor call site is"
                        + " bridged. Attempts: " + GameClassSources.vanillaAttempts();
                Trace.warn(STATE + " " + note);
                return;
            }

            Map<String, Set<String>> vanillaCtors = readConstructors(vanillaSource.path());
            if (vanillaCtors == null) {
                failed = true;
                note = "the vanilla baseline could not be read (" + vanillaSource.path() + ")"
                        + "; no constructor call site is bridged";
                Trace.warn(STATE + " " + note);
                return;
            }
            Map<String, Set<String>> hostCtors = readConstructors(hostSource.path());
            if (hostCtors == null) {
                failed = true;
                note = "the patched host could not be read (" + hostSource.path() + ")"
                        + "; no constructor call site is bridged";
                Trace.warn(STATE + " " + note);
                return;
            }

            Map<String, Owner> found = new HashMap<>();
            int compared = 0;
            int bridged = 0;
            int refused = 0;
            for (Map.Entry<String, Set<String>> e : vanillaCtors.entrySet()) {
                Set<String> host = hostCtors.get(e.getKey());
                if (host == null) {
                    continue; // class removed or renamed by a patch: not a constructor-shape defect
                }
                compared++;
                Map<String, Bridge> bridges = new LinkedHashMap<>();
                Map<String, Refusal> refusals = new LinkedHashMap<>();
                for (String vanillaDesc : e.getValue()) {
                    if (host.contains(vanillaDesc)) {
                        continue; // unchanged constructor: nothing to bridge
                    }
                    Bridge bridge = bridgeFor(e.getKey(), vanillaDesc, host);
                    if (bridge != null) {
                        bridges.put(vanillaDesc, bridge);
                        bridged++;
                    } else {
                        refusals.put(vanillaDesc, new Refusal(e.getKey(), vanillaDesc,
                                "vanilla declares this constructor and the patched host does not, and"
                                        + " no host constructor is this parameter list plus trailing"
                                        + " neutral-valued parameters; the change is a removal, a"
                                        + " reorder or a type change, and its old contract is not"
                                        + " recoverable by supplying a default"));
                        refused++;
                    }
                }
                if (!bridges.isEmpty() || !refusals.isEmpty()) {
                    found.put(e.getKey(), new Owner(Map.copyOf(bridges), Map.copyOf(refusals)));
                }
            }
            owners = Map.copyOf(found);
            note = "vanilla=" + vanillaSource.path().getFileName()
                    + " host=" + hostSource.path().getFileName()
                    + " classesCompared=" + compared + " bridgeableShapes=" + bridged
                    + " refusedShapes=" + refused + " owners=" + owners.size();
            Trace.info(STATE + " " + note);
        } catch (Throwable t) {
            failed = true;
            note = "index build failed (" + t + "); no constructor call site is bridged";
            Trace.warn(STATE + " " + note);
        }
    }

    /** Reads {@code class -> declared constructor descriptors} from a jar (code is skipped). */
    private static Map<String, Set<String>> readConstructors(java.nio.file.Path jar) {
        Map<String, Set<String>> out = new HashMap<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    ClassNameAndConstructors parsed = ClassNameAndConstructors.read(
                            new ClassReader(in));
                    if (parsed.name != null && !parsed.constructors.isEmpty()) {
                        out.put(parsed.name, Set.copyOf(parsed.constructors));
                    }
                } catch (Throwable t) {
                    // A single unreadable class must not disable the whole index.
                }
            }
            return out;
        } catch (Throwable t) {
            Trace.warn(STATE + " could not read " + jar + ": " + t);
            return null;
        }
    }

    /**
     * The host constructor that extends {@code vanillaDesc}, or {@code null}. A candidate must share
     * the vanilla parameter list exactly as a prefix and append only neutral-valued parameters; the
     * shortest such extension wins, so the mapping is deterministic if a patch ever produced two.
     */
    private static Bridge bridgeFor(String owner, String vanillaDesc, Set<String> host) {
        Type[] vanilla = Type.getArgumentTypes(vanillaDesc);
        Bridge best = null;
        int bestExtra = Integer.MAX_VALUE;
        for (String hostDesc : host) {
            Type[] candidate = Type.getArgumentTypes(hostDesc);
            if (candidate.length <= vanilla.length) {
                continue;
            }
            boolean prefix = true;
            for (int i = 0; i < vanilla.length; i++) {
                if (!candidate[i].equals(vanilla[i])) {
                    prefix = false;
                    break;
                }
            }
            if (!prefix) {
                continue;
            }
            List<String> defaults = new ArrayList<>();
            boolean bridgeable = true;
            for (int i = vanilla.length; i < candidate.length; i++) {
                Optional<String> neutral = neutral(candidate[i]);
                if (neutral.isEmpty()) {
                    bridgeable = false;
                    break;
                }
                defaults.add(neutral.get());
            }
            if (!bridgeable || candidate.length - vanilla.length >= bestExtra) {
                continue;
            }
            bestExtra = candidate.length - vanilla.length;
            best = new Bridge(owner, vanillaDesc, hostDesc, List.copyOf(defaults),
                    evidence(vanilla, candidate));
        }
        return best;
    }

    private static String evidence(Type[] vanilla, Type[] host) {
        StringBuilder sb = new StringBuilder("vanilla declares ");
        sb.append(Type.getMethodDescriptor(Type.VOID_TYPE, vanilla))
                .append("; the patched host declares no such constructor, and its ")
                .append(Type.getMethodDescriptor(Type.VOID_TYPE, host))
                .append(" is that parameter list plus [");
        for (int i = vanilla.length; i < host.length; i++) {
            if (i > vanilla.length) {
                sb.append(", ");
            }
            sb.append(host[i].getClassName()).append(" -> ")
                    .append(neutral(host[i]).orElse("?"));
        }
        sb.append("]; the neutral value is the type's own absence/zero, which is the state a"
                + " vanilla-shaped object had, so the prefix keeps its meaning");
        return sb.toString();
    }

    /** The canonical neutral value of a type, or empty when no such value can be proven. */
    static Optional<String> neutral(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Optional.of("0");
            case Type.LONG -> Optional.of("0L");
            case Type.FLOAT -> Optional.of("0.0f");
            case Type.DOUBLE -> Optional.of("0.0d");
            case Type.OBJECT -> switch (type.getInternalName()) {
                case "java/util/Optional" -> Optional.of("Optional.empty()");
                case "java/util/OptionalInt" -> Optional.of("OptionalInt.empty()");
                case "java/util/OptionalLong" -> Optional.of("OptionalLong.empty()");
                case "java/util/OptionalDouble" -> Optional.of("OptionalDouble.empty()");
                default -> Optional.empty();
            };
            default -> Optional.empty();
        };
    }

    /** Emits the neutral value of {@code type} as instructions. Only called for supported types. */
    static void emit(InsnList out, Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT ->
                    out.add(new InsnNode(Opcodes.ICONST_0));
            case Type.LONG -> out.add(new InsnNode(Opcodes.LCONST_0));
            case Type.FLOAT -> out.add(new InsnNode(Opcodes.FCONST_0));
            case Type.DOUBLE -> out.add(new InsnNode(Opcodes.DCONST_0));
            case Type.OBJECT -> {
                String internal = type.getInternalName();
                out.add(new MethodInsnNode(Opcodes.INVOKESTATIC, internal, "empty",
                        "()L" + internal + ";", false));
            }
            default -> throw new IllegalStateException("no neutral value for " + type);
        }
    }

    /**
     * Whether this class is the owner of a constructor shape NeoForge changed. Both bridgeable and
     * refused shapes select the class: a refused shape must be able to print its named refusal if a
     * mod call site for it exists.
     */
    static boolean possible(String internalName) {
        build();
        if (failed) {
            return false;
        }
        return owners.containsKey(internalName);
    }

    /** The bridge for a call to {@code owner.<init>(desc)}, or {@code null}. */
    static Bridge bridge(String owner, String desc) {
        build();
        Owner o = owners.get(owner);
        return o == null ? null : o.bridges.get(desc);
    }

    /** A named refusal for a call to {@code owner.<init>(desc)}, or {@code null}. */
    static Refusal refusal(String owner, String desc) {
        build();
        Owner o = owners.get(owner);
        return o == null ? null : o.refusals.get(desc);
    }

    static String note() {
        return note;
    }

    /** Distinct bridgeable shapes; printed in the processor's state line. */
    static int shapeCount() {
        build();
        int n = 0;
        for (Owner o : owners.values()) {
            n += o.bridges.size();
        }
        return n;
    }

    /** Distinct refused shapes. */
    static int refusalShapeCount() {
        build();
        int n = 0;
        for (Owner o : owners.values()) {
            n += o.refusals.size();
        }
        return n;
    }

    /** Immutable view used by the offline self-check and the evidence file. */
    static Map<String, List<Bridge>> allBridges() {
        build();
        Map<String, List<Bridge>> out = new TreeMap<>();
        for (Map.Entry<String, Owner> e : owners.entrySet()) {
            if (!e.getValue().bridges.isEmpty()) {
                out.put(e.getKey(), List.copyOf(e.getValue().bridges.values()));
            }
        }
        return out;
    }

    /** Immutable view of the refusals, for the evidence file. */
    static Map<String, List<Refusal>> allRefusals() {
        build();
        Map<String, List<Refusal>> out = new TreeMap<>();
        for (Map.Entry<String, Owner> e : owners.entrySet()) {
            if (!e.getValue().refusals.isEmpty()) {
                out.put(e.getKey(), List.copyOf(e.getValue().refusals.values()));
            }
        }
        return out;
    }

    /**
     * Offline proof used by the evidence run: prints every bridge and refusal this host yields, so
     * "found nothing" is distinguishable from "never ran". Never prints mod names - the index has no
     * mod input at all.
     */
    static String describe() {
        build();
        StringBuilder sb = new StringBuilder(STATE + " " + note);
        for (Map.Entry<String, List<Bridge>> e : allBridges().entrySet()) {
            for (Bridge b : e.getValue()) {
                sb.append('\n').append(STATE).append(" bridge owner=").append(b.owner())
                        .append(" old=").append(b.oldDescriptor())
                        .append(" new=").append(b.newDescriptor())
                        .append(" defaults=").append(b.appendedDefaults())
                        .append(" how=").append(b.evidence());
            }
        }
        for (Map.Entry<String, List<Refusal>> e : allRefusals().entrySet()) {
            for (Refusal r : e.getValue()) {
                sb.append('\n').append(STATE).append(" refusal owner=").append(r.owner())
                        .append(" old=").append(r.oldDescriptor())
                        .append(" reason=").append(r.reason());
            }
        }
        return sb.toString();
    }

    /** Reads only the class name and its constructor descriptors, without touching method code. */
    private record ClassNameAndConstructors(String name, List<String> constructors) {
        static ClassNameAndConstructors read(ClassReader reader) {
            String[] name = new String[1];
            List<String> ctors = new ArrayList<>();
            reader.accept(new org.objectweb.asm.ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String internalName, String signature,
                        String superName, String[] interfaces) {
                    name[0] = internalName;
                }

                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
                        String descriptor, String signature, String[] exceptions) {
                    if ("<init>".equals(methodName)) {
                        ctors.add(descriptor);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return new ClassNameAndConstructors(name[0], List.copyOf(ctors));
        }
    }
}
