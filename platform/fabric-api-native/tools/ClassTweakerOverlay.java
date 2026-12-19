package dev.forbric.fabricapi.nativecheck;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Builds a COMPILE-TIME overlay jar for one native Fabric API module, from that module's own Fabric
 * class tweaker ({@code classTweaker v1}) and the deployed patched Minecraft jar.
 *
 * <h2>The gap this closes, and why it is not an approximation</h2>
 *
 * <p>A Fabric mod that ships a class tweaker compiles against a Minecraft in which that class
 * tweaker has already been applied. That is not a convenience of Fabric's build tooling, it is what
 * the source depends on: {@code fabric-renderer-api-v1}'s {@code MultiPartModelMixin} is
 * {@code abstract class MultiPartModelMixin implements BlockStateModel} and marks
 * {@code emitQuads} {@code @Override}. There is no {@code emitQuads} on the deployed
 * {@code BlockStateModel}; it arrives through the class tweaker's
 * {@code transitive-inject-interface BlockStateModel FabricBlockStateModel}. Without the overlay,
 * javac rejects 43 members across 15 files of upstream's own, unmodified source.
 *
 * <p>The alternative - rewriting upstream's mixins against the deployed signatures - is not a port,
 * it is a different program, and it is unnecessary: Forbric already applies exactly this
 * transformation at RUNTIME ({@code dev.forbric.bootstrap.InterfaceInjectionIndex}, run by
 * {@code InterfaceInjectionProcessor} before Mixin). This tool produces the same transformation for
 * the COMPILE-TIME view, so the source that compiles is the source that runs.
 *
 * <h2>What it produces, and why an overlay rather than a rewritten jar</h2>
 *
 * <p>A jar containing ONLY the classes the class tweaker changes - typically a dozen out of ~27000.
 * It goes FIRST on that module's compile class path, so javac reads the changed definition of those
 * classes and the deployed definition of everything else. Rewriting the whole Minecraft jar would
 * cost a 30 MB copy per module and change nothing.
 *
 * <h2>Fidelity rules, each of which is a decision rather than a default</h2>
 *
 * <ul>
 *   <li><b>Only the classes the class tweaker NAMES are put in the overlay.</b> A target that is not
 *       found in the deployed jar is a hard error, not a skip: an overlay that silently omitted a
 *       target would produce exactly the misleading javac diagnostics this tool exists to remove.</li>
 *   <li><b>{@code transitive-} is applied to the named target.</b> This mirrors the runtime
 *       ({@code ClassTweakerFile.InjectedInterface.transitive} is "recorded rather than used",
 *       because Forbric applies every injection the mod declares). For an INTERFACE target that is
 *       also the whole of Fabric's semantics, since a class implementing the interface becomes an
 *       instance of the injected interface through it. For a CLASS target the two differ, and that
 *       difference belongs to the runtime, not to this tool; it is reported here by name so it
 *       cannot be mistaken for agreement.</li>
 *   <li><b>{@code extend-enum} is refused.</b> Forbric refuses it at runtime too; an overlay that
 *       ignored it would compile a mod that then cannot run.</li>
 *   <li><b>The generic {@code Signature} is extended when the class has one</b>, by the algorithm
 *       {@code InterfaceInjectionIndex.withInterfaceSignature} uses and which is proven equivalent
 *       to the deployed {@code net.fabricmc.class-tweaker} visitor. A class whose
 *       {@code interfaces} array names something its {@code Signature} does not is a class whose
 *       supertype list is simply wrong.</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>
 *   java ... ClassTweakerOverlay \
 *        --classtweaker modules/&lt;m&gt;/src/main/resources/&lt;m&gt;.classtweaker \
 *        --minecraft   platform/neoforge/build/moddev/artifacts/minecraft-patched-26.2.0.88.jar \
 *        --out         bin/&lt;m&gt;/compile-overlay.jar
 * </pre>
 */
public final class ClassTweakerOverlay {

    private static final String TOKEN = "FORBRIC-CLASS-TWEAKER-OVERLAY";

    /**
     * One {@code accessible}, {@code extendable} or {@code mutable} directive. Recovered from the class
     * file's real access flags; {@code kind} is {@code class}, {@code method}, {@code field},
     * {@code mutable}, {@code extendable-class} or {@code extendable-method}.
     */
    private record Widen(String kind, String owner, String name, String desc, int line, String text) { }

    private final Map<String, List<Widen>> widens = new LinkedHashMap<>();
    private final Map<String, List<Injection>> injections = new LinkedHashMap<>();
    private final Set<String> order = new LinkedHashSet<>();

    /** {@code [transitive-]inject-interface <target> <interface[signature]>}. */
    private record Injection(String target, String iface, String ifaceSignature, boolean transitive,
            int line, String text) { }

    /**
     * One conflicting default method the module resolves on the target, e.g.
     * {@code BlockStateModel#createGeometryKey(...)} between Fabric's interface and NeoForge's.
     *
     * <p>Declared rather than computed, and the reason is structural: the injected interface is the
     * MODULE'S OWN class, which does not exist yet when the overlay is built - the overlay is what
     * lets the module compile at all. So the method list cannot be read from a jar here. It is
     * therefore stated, once, next to the module, and {@code ContractCheck} checks all four halves
     * of the claim against artefacts rather than trusting this file: the deployed target really does
     * inherit two unrelated defaults for the descriptor, the module's own mixin really does declare
     * it, the module's own jar really does declare it on the injected interface, and the overlay
     * really did emit it.
     */
    private record Resolve(String target, String iface, String name, String desc) { }

    private final List<Resolve> resolutions = new ArrayList<>();

    public static void main(String[] args) throws IOException {
        Path classtweaker = null;
        Path minecraft = null;
        Path out = null;
        List<String> resolves = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--classtweaker" -> classtweaker = Paths.get(args[++i]);
                case "--minecraft" -> minecraft = Paths.get(args[++i]);
                case "--out" -> out = Paths.get(args[++i]);
                // target|interface|name|descriptor  -- repeatable
                case "--resolve" -> resolves.add(args[++i]);
                default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
            }
        }

        if (classtweaker == null || minecraft == null || out == null) {
            throw new IllegalArgumentException(
                    "usage: ClassTweakerOverlay --classtweaker <file> --minecraft <jar> --out <jar>"
                    + " [--resolve <target|interface|name|descriptor> ...]");
        }
        if (!Files.isRegularFile(classtweaker)) {
            throw new IOException(TOKEN + ": no class tweaker at " + classtweaker);
        }
        if (!Files.isRegularFile(minecraft)) {
            throw new IOException(TOKEN + ": no Minecraft jar at " + minecraft);
        }

        ClassTweakerOverlay tool = new ClassTweakerOverlay();
        for (String r : resolves) {
            String[] parts = r.split("\\|", -1);
            if (parts.length != 4) {
                throw new IllegalArgumentException(TOKEN + ": --resolve wants target|interface|name|descriptor, got: " + r);
            }
            tool.resolutions.add(new Resolve(parts[0], parts[1], parts[2], parts[3]));
            tool.order.add(parts[0]);
        }
        tool.parse(Files.readString(classtweaker, StandardCharsets.UTF_8), classtweaker.toString());
        int written = tool.write(minecraft, out);

        System.out.println(TOKEN + ": " + classtweaker.getFileName() + " over " + minecraft.getFileName()
                + " -> " + out.getFileName() + ": " + written + " class(es) rewritten");
        System.out.println(TOKEN + ": widening " + tool.widens.values().stream().mapToInt(List::size).sum()
                + " declaration(s) in " + tool.widens.size() + " class(es); injecting "
                + tool.injections.values().stream().mapToInt(List::size).sum()
                + " interface(s) into " + tool.injections.size() + " class(es); resolving "
                + tool.resolutions.size() + " conflicting default method(s)");
        for (String target : tool.order) {
            System.out.println(TOKEN + ":   " + target
                    + " widen=" + tool.widens.getOrDefault(target, List.of()).size()
                    + " inject=" + tool.injections.getOrDefault(target, List.of()).size()
                    + " resolve=" + tool.resolutions.stream().filter(r -> r.target().equals(target)).count());
        }
    }

    // ------------------------------------------------------------------ parse

    private void parse(String text, String origin) {
        String[] lines = text.split("\r\n|\n|\r", -1);
        boolean headerSeen = false;

        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash).trim();
            }
            String[] t = line.split("[ \t]+");
            int lineNo = i + 1;

            if ("classTweaker".equals(t[0])) {
                headerSeen = true;
                if (t.length < 3 || !"v1".equals(t[1])) {
                    throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                            + ": this tool only understands classTweaker v1, found: " + line);
                }
                continue;
            }
            if (!headerSeen) {
                throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                        + ": directive before the classTweaker header: " + line);
            }

            String directive = t[0];
            boolean transitive = directive.startsWith("transitive-");
            String base = transitive ? directive.substring("transitive-".length()) : directive;

            switch (base) {
                case "accessible" -> {
                    // accessible class <name>
                    // accessible method <owner> <name> <desc>
                    // accessible field  <owner> <name> <desc>
                    if (t.length < 3) {
                        throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": malformed accessible directive: " + line);
                    }
                    String kind = t[1];
                    switch (kind) {
                        case "class" -> add(kind, t[2], null, null, lineNo, line);
                        case "method", "field" -> {
                            if (t.length < 5) {
                                throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                        + ": accessible " + kind + " needs owner, name and descriptor: " + line);
                            }
                            add(kind, t[2], t[3], t[4], lineNo, line);
                        }
                        default -> throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": unknown accessible target kind '" + kind + "': " + line);
                    }
                }
                case "inject-interface" -> {
                    if (t.length < 3) {
                        throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": malformed inject-interface directive: " + line);
                    }
                    String iface = t[2];
                    // Upstream writes a bare internal name WITH its generic signature:
                    //   transitive-inject-interface .../Model .../FabricModel<TS;>
                    // (fabric-rendering-v1.classtweaker:5, and the same shape in
                    // fabric-object-builder-api-v1 for FabricEntityType$Builder<TT;>).
                    //
                    // The two uses need DIFFERENT strings, and conflating them is what used to
                    // produce an illegal class name:
                    //   * the interfaces ARRAY must hold the raw internal name, alone;
                    //   * the class SIGNATURE must hold the parameterised form, because a generic
                    //     interface written raw inside a signature is itself malformed - javac then
                    //     mis-derives the type parameters and reports an erasure clash elsewhere
                    //     (measured: TransformCopyingModel.copyTransforms(Model<?>) vs FabricModel).
                    String ifaceToken = t[2];
                    String ifaceSignature = null;
                    if (ifaceToken.startsWith("L") && ifaceToken.endsWith(";")) {
                        // Fabric's reader accepts a full signature here as well as a bare name.
                        ifaceSignature = ifaceToken;
                        iface = rawTypeOf(ifaceToken);
                    } else {
                        iface = stripGenerics(ifaceToken);
                        if (ifaceToken.indexOf('<') >= 0) { ifaceSignature = "L" + ifaceToken + ";"; }
                    }
                    Injection inj = new Injection(t[1], iface, ifaceSignature, transitive, lineNo, line);
                    order.add(t[1]);
                    injections.computeIfAbsent(t[1], k -> new ArrayList<>()).add(inj);
                }
                case "mutable" -> {
                    // mutable field <owner> <name> <desc>
                    //
                    // Added for fabric-registry-sync-v0, which is the first module here whose own
                    // classtweaker carries this directive (RegistryDataLoader.SYNCHRONIZED_REGISTRIES and
                    // RegistrySynchronization.NETWORKABLE_REGISTRIES). It is not a new concept: the
                    // RUNTIME half of this project already understands it - GameClassSources translates
                    // a `mutable field C f D` into the access-transformer line that removes ACC_FINAL,
                    // because AW's `mutable` and `accessible` are two different flags. The compile-time
                    // overlay must apply the same two flags, or javac rejects an assignment to a field the
                    // runtime makes assignable and the source that compiles is not the source that runs.
                    if (t.length < 5 || !"field".equals(t[1])) {
                        throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": mutable needs 'mutable field <owner> <name> <desc>': " + line);
                    }
                    add("mutable", t[2], t[3], t[4], lineNo, line);
                }
                case "extendable" -> {
                    // extendable class  <name>
                    // extendable method <owner> <name> <desc>
                    //
                    // Added for fabric-object-builder-api-v1, which is the first module here whose own
                    // classtweaker carries this directive:
                   //
                    //   extendable method net/minecraft/world/level/block/state/BlockBehaviour$Properties <init> ()V
                    //   extendable class  net/minecraft/world/level/block/entity/BlockEntityType$BlockEntitySupplier
                    //
                    // It is not a new concept and the mapping is not invented: the RUNTIME half of this
                    // project already translates it. dev.forbric.platform.neoforge.fabric.transform
                    // .AccessTransformerEmitter emits `public-f` for `extendable class` (makePublic plus
                    // removeFinal) and `protected-f` for `extendable method` (makeProtected plus
                    // removeFinal), and it REFUSES `extendable field` outright because AW has no such
                    // access. The compile-time overlay must apply the same two flags, or javac rejects an
                    // override or a `new Outer.Inner()` that the runtime allows and the source that
                    // compiles is not the source that runs.
                    if (t.length < 3) {
                        throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": malformed extendable directive: " + line);
                    }
                    String kind = t[1];
                    switch (kind) {
                        case "class" -> add("extendable-class", t[2], null, null, lineNo, line);
                        case "method" -> {
                            if (t.length < 5) {
                                throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                        + ": extendable method needs owner, name and descriptor: " + line);
                            }
                            add("extendable-method", t[2], t[3], t[4], lineNo, line);
                        }
                        default -> throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                                + ": unknown extendable target kind '" + kind + "'. AW defines no"
                                + " 'extendable field', and the runtime emitter refuses it by name, so this"
                                + " tool refuses it too rather than emitting a widening the runtime will not: "
                                + line);
                    }
                }
                case "extend-enum" -> throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                        + ": extend-enum is REFUSED, by name, and not silently ignored: " + line
                        + "\nForbric refuses extend-enum at runtime as well. Compiling a module against an"
                        + "\noverlay that dropped it would produce a jar that cannot run.");
                default -> throw new IllegalArgumentException(TOKEN + " " + origin + ":" + lineNo
                        + ": unresolvable class-tweaker directive '" + directive + "'. Refusing rather than"
                        + " skipping it, because a dropped directive is a compile-time view that is wrong.");
            }
        }
        if (!headerSeen) {
            throw new IllegalArgumentException(TOKEN + " " + origin + " has no classTweaker header");
        }
        if (order.isEmpty()) {
            throw new IllegalArgumentException(TOKEN + " " + origin
                    + " declares no directive that changes a class file; there would be nothing to overlay");
        }
    }

    private void add(String kind, String owner, String name, String desc, int line, String text) {
        owner = stripGenerics(owner);
        order.add(owner);
        widens.computeIfAbsent(owner, k -> new ArrayList<>()).add(new Widen(kind, owner, name, desc, line, text));
    }

    /** Drops a generic signature suffix: {@code pkg/Name<TS;>} becomes {@code pkg/Name}. */
    private static String stripGenerics(String name) {
        int lt = name.indexOf('<');
        return lt < 0 ? name : name.substring(0, lt);
    }

    /** Recovers the raw internal name from a class type signature such as {@code Lpkg/Name<TS;>;}. */
    private static String rawTypeOf(String signature) {
        int end = signature.length() - 1;
        for (int i = 0; i < signature.length(); i++) {
            char c = signature.charAt(i);
            if (c == '<') {
                end = i;
                break;
            }
        }
        String body = signature.substring(1, end);
        if (body.isEmpty()) {
            throw new IllegalArgumentException(TOKEN + ": malformed class type signature: " + signature);
        }
        return body;
    }

    // ------------------------------------------------------------------ apply

    private int write(Path minecraft, Path out) throws IOException {
        Files.createDirectories(out.toAbsolutePath().getParent());
        int written = 0;
        Set<String> missing = new TreeSet<>();

        // A nested class's real accessibility is recorded TWICE: in the class file's own
        // InnerClasses attribute, and in its OUTER class's InnerClasses attribute. javac reads the
        // OUTER one when it resolves the source form `Outer.Inner`, so widening only the inner class
        // changes nothing visible to javac - measured, `SharedBakedState has private access in
        // MultiPartModel` survives it. The outer class is therefore pulled into the overlay as well.
        Map<String, Set<String>> outerWidens = new LinkedHashMap<>();
        for (Map.Entry<String, List<Widen>> e : widens.entrySet()) {
            for (Widen w : e.getValue()) {
                if (!"class".equals(w.kind())) {
                    continue;
                }
                int dollar = e.getKey().lastIndexOf('$');
                if (dollar > 0) {
                    outerWidens.computeIfAbsent(e.getKey().substring(0, dollar), k -> new LinkedHashSet<>())
                            .add(e.getKey());
                }
            }
        }

        Set<String> allTargets = new LinkedHashSet<>(order);
        for (String outer : outerWidens.keySet()) {
            if (!allTargets.contains(outer)) {
                System.out.println(TOKEN + ":   adding outer class " + outer
                        + " so its InnerClasses entry for the widened nested class is readable by javac");
            }
            allTargets.add(outer);
        }

        try (ZipFile zip = new ZipFile(minecraft.toFile());
                ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            for (String target : allTargets) {
                ZipEntry entry = zip.getEntry(target + ".class");
                if (entry == null) {
                    missing.add(target);
                    continue;
                }
                byte[] original;
                try (InputStream in = zip.getInputStream(entry)) {
                    original = in.readAllBytes();
                }

                ClassNode node = new ClassNode();
                new ClassReader(original).accept(node, 0);

                if (!node.name.equals(target)) {
                    throw new IOException(TOKEN + ": " + target + " holds " + node.name
                            + "; the class tweaker names a class this jar does not contain");
                }
                if (!apply(target, node, outerWidens.get(target))) {
                    continue;
                }

                ClassWriter writer = new ClassWriter(0);
                node.accept(writer);
                zos.putNextEntry(new ZipEntry(target + ".class"));
                zos.write(writer.toByteArray());
                zos.closeEntry();
                written++;
            }
        }

        if (!missing.isEmpty()) {
            throw new IOException(TOKEN + ": " + missing.size() + " class-tweaker target(s) are absent from "
                    + minecraft.getFileName() + ": " + missing
                    + "\nA target that is not in the deployed jar is either a rename (the module would not"
                    + " compile) or a class the host never shipped. Refusing, rather than producing an"
                    + " overlay that silently leaves these classes at their un-tweaked access.");
        }
        if (written == 0) {
            throw new IOException(TOKEN + ": nothing was rewritten, so the overlay would be an empty jar"
                    + " on the compile class path - a declaration that does nothing.");
        }
        return written;
    }

    private boolean apply(String target, ClassNode node, Set<String> nestedToWiden) {
        boolean changed = false;

        if (nestedToWiden != null) {
            for (InnerClassNode icn : node.innerClasses) {
                if (nestedToWiden.contains(icn.name)) {
                    icn.access = (icn.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                            | Opcodes.ACC_PUBLIC;
                    System.out.println(TOKEN + ":   widened " + target + "'s InnerClasses entry for "
                            + icn.name + " (access 0x" + Integer.toHexString(icn.access) + ")");
                    changed = true;
                }
            }
        }

        for (Widen w : widens.getOrDefault(target, List.of())) {
            switch (w.kind()) {
                case "class" -> {
                    int before = node.access;
                    node.access = (node.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                            | Opcodes.ACC_PUBLIC;
                    // A nested class's REAL accessibility lives in the InnerClasses attribute, which is
                    // what javac reads to decide whether `Outer.Inner` is accessible from a source file.
                    // Widening only the class file's own flags changes nothing visible to javac; measured,
                    // the MultiPartModel$SharedBakedState error survives it.
                    for (InnerClassNode icn : node.innerClasses) {
                        if (icn.name.equals(node.name)) {
                            icn.access = (icn.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                                    | Opcodes.ACC_PUBLIC;
                        }
                    }
                    System.out.println(TOKEN + ":   widened class " + target + " (access "
                            + "0x" + Integer.toHexString(before) + " -> 0x" + Integer.toHexString(node.access)
                            + ", inner-class entry " + (node.innerClasses.isEmpty() ? "absent" : "updated") + ")");
                    changed = true;
                }
                case "method" -> {
                    MethodNode m = findMethod(node, w.name(), w.desc());
                    if (m == null) {
                        throw new IllegalStateException(TOKEN + ": " + target + " declares no method "
                                + w.name() + w.desc() + ", which the class tweaker widens (" + w.text() + ")");
                    }
                    m.access = (m.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
                    System.out.println(TOKEN + ":   widened method " + target + "." + w.name() + w.desc());
                    changed = true;
                }
                case "field" -> {
                    FieldNode f = findField(node, w.name(), w.desc());
                    if (f == null) {
                        throw new IllegalStateException(TOKEN + ": " + target + " declares no field "
                                + w.name() + " " + w.desc() + ", which the class tweaker widens (" + w.text() + ")");
                    }
                    f.access = (f.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
                    System.out.println(TOKEN + ":   widened field " + target + "." + w.name());
                    changed = true;
                }
                case "mutable" -> {
                    FieldNode f = findField(node, w.name(), w.desc());
                    if (f == null) {
                        throw new IllegalStateException(TOKEN + ": " + target + " declares no field "
                                + w.name() + " " + w.desc() + ", which the class tweaker makes mutable ("
                                + w.text() + ")");
                    }
                    boolean wasFinal = (f.access & Opcodes.ACC_FINAL) != 0;
                    f.access &= ~Opcodes.ACC_FINAL;
                    System.out.println(TOKEN + ":   made mutable " + target + "." + w.name()
                            + (wasFinal ? " (ACC_FINAL cleared)" : " (was already non-final)"));
                    changed = true;
                }
                case "extendable-class" -> {
                    // AccessTransformerEmitter: `extendable class C` -> `public-f C`.
                    int before = node.access;
                    node.access = (node.access
                            & ~(Opcodes.ACC_FINAL | Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                            | Opcodes.ACC_PUBLIC;
                    // Same InnerClasses reason as the `class` case above: javac reads the outer class's
                    // InnerClasses entry to resolve the source form Outer.Inner.
                    for (InnerClassNode icn : node.innerClasses) {
                        if (icn.name.equals(node.name)) {
                            icn.access = (icn.access
                                    & ~(Opcodes.ACC_FINAL | Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED))
                                    | Opcodes.ACC_PUBLIC;
                        }
                    }
                    System.out.println(TOKEN + ":   made extendable class " + target + " (access "
                            + "0x" + Integer.toHexString(before) + " -> 0x" + Integer.toHexString(node.access)
                            + ", inner-class entry " + (node.innerClasses.isEmpty() ? "absent" : "updated") + ")");
                    changed = true;
                }
                case "extendable-method" -> {
                    // AccessTransformerEmitter: `extendable method C mD` -> `protected-f C mD`.
                    //
                    // MEASURED 2026-10-24, and this is why the branch is written out instead of OR-ing
                    // PROTECTED unconditionally: for fabric-data-generation-api-v1's
                    // `transitive-extendable method RecipeProvider$Runner run(...)`, the method is
                    // PUBLIC|FINAL (0x11), and the old code produced 0x5 = PUBLIC|PROTECTED - an invalid
                    // access flag combination. javac then refused to read the generated class at all
                    // ("cannot access Runner"), which looked like a missing classtweaker directive and was
                    // not: the directive was there and applied.
                    //
                    // Access widener semantics do not lower visibility. `protected` means "at least
                    // protected": a private member becomes protected, a public member stays public. So the
                    // rule is: always drop FINAL (that is what makes it extendable) and PRIVATE (that is
                    // what makes it reachable), and add PROTECTED only when PUBLIC is absent.
                    MethodNode m = findMethod(node, w.name(), w.desc());
                    if (m == null) {
                        throw new IllegalStateException(TOKEN + ": " + target + " declares no method "
                                + w.name() + w.desc() + ", which the class tweaker makes extendable ("
                                + w.text() + ")");
                    }
                    int before = m.access;
                    int widened = m.access & ~(Opcodes.ACC_FINAL | Opcodes.ACC_PRIVATE);

                    if ((widened & Opcodes.ACC_PUBLIC) == 0) {
                        widened |= Opcodes.ACC_PROTECTED;
                    } else {
                        widened &= ~Opcodes.ACC_PROTECTED;
                    }

                    m.access = widened;
                    System.out.println(TOKEN + ":   made extendable method " + target + "." + w.name() + w.desc()
                            + " (access 0x" + Integer.toHexString(before) + " -> 0x"
                            + Integer.toHexString(m.access) + ")");
                    changed = true;
                }
                default -> throw new IllegalStateException(TOKEN + ": unknown widen kind " + w.kind());
            }
        }

        for (Injection inj : injections.getOrDefault(target, List.of())) {
            if (node.interfaces.contains(inj.iface())) {
                continue;
            }
            node.interfaces.add(inj.iface());
            if (node.signature != null) {
                node.signature = withInterfaceSignature(node.signature, inj.iface(), inj.ifaceSignature());
            }
            int dollar = inj.iface().lastIndexOf('$');
            if (dollar > 0) {
                String outer = inj.iface().substring(0, dollar);
                String simple = inj.iface().substring(dollar + 1);
                boolean known = false;
                for (InnerClassNode existing : node.innerClasses) {
                    if (existing.name.equals(inj.iface())) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    node.innerClasses.add(new InnerClassNode(inj.iface(), outer, simple, 1545));
                }
            }
            System.out.println(TOKEN + ":   injected " + target + " += " + inj.iface()
                    + (inj.transitive() ? "  [declared transitive-]" : ""));
            changed = true;
        }

        for (Resolve r : resolutions) {
            if (!r.target().equals(target)) {
                continue;
            }
            boolean injected = injections.getOrDefault(target, List.of()).stream()
                    .anyMatch(i -> i.iface().equals(r.iface()));
            if (!injected) {
                throw new IllegalStateException(TOKEN + ": " + target + " declares a conflicting-default"
                        + " resolution against " + r.iface() + ", but no inject-interface directive in the"
                        + " class tweaker injects it into " + target + ". A resolution without an injection"
                        + " is a declaration about nothing.");
            }
            emitResolution(node, r);
            System.out.println(TOKEN + ":   resolved " + target + "." + r.name() + r.desc()
                    + " -> " + r.iface() + ".super");
            changed = true;
        }

        return changed;
    }

    /**
     * Emits the declared forwarding {@code default} for one conflicting default method on one target.
     *
     * <p>The body is exactly one instruction sequence: {@code return Iface.super.m(args)}. It is
     * written by hand rather than compiled because the overlay is what allows the module that
     * declares {@code Iface} to be compiled at all.
     */
    private static void emitResolution(ClassNode node, Resolve r) {
        for (MethodNode existing : node.methods) {
            if (existing.name.equals(r.name()) && existing.desc.equals(r.desc())) {
                throw new IllegalStateException(TOKEN + ": " + r.target() + " ALREADY declares "
                        + r.name() + r.desc() + ", so it is not a conflicting default this module has to"
                        + " resolve, and emitting a second declaration would be a duplicate method."
                        + " Remove the declaration from modules/<module>/module.json.");
            }
        }

        MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, r.name(), r.desc(), null, null);
        org.objectweb.asm.tree.InsnList code = m.instructions;
        code.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
        int slot = 1;
        for (org.objectweb.asm.Type arg : org.objectweb.asm.Type.getArgumentTypes(r.desc())) {
            code.add(new org.objectweb.asm.tree.VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
            slot += arg.getSize();
        }
        code.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEINTERFACE, r.iface(),
                r.name(), r.desc(), true));
        code.add(new org.objectweb.asm.tree.InsnNode(
                org.objectweb.asm.Type.getReturnType(r.desc()).getOpcode(Opcodes.IRETURN)));
        m.maxStack = Math.max(2, slot);
        m.maxLocals = slot;
        node.methods.add(m);
    }

    private static MethodNode findMethod(ClassNode node, String name, String desc) {
        for (MethodNode m : node.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    private static FieldNode findField(ClassNode node, String name, String desc) {
        for (FieldNode f : node.fields) {
            if (f.name.equals(name) && f.desc.equals(desc)) {
                return f;
            }
        }
        return null;
    }

    /**
     * Extends a class signature with one more super-interface, by APPENDING it.
     *
     * <p>This is the shape {@code dev.forbric.bootstrap.InterfaceInjectionIndex} settled on after two
     * measured failures, and both are reasons it looks this simple:
     * <ul>
     *   <li>The type parameters in the header are left untouched rather than re-emitted from a scan.
     *       A first version here (and there) rebuilt the header and produced
     *       {@code ...FabricTT;} for {@code TagAppender}, because the naive scan mistook the first
     *       {@code T} of {@code TT;} for a variable name. A class tweaker is written against the
     *       target class, so the letters are already the target's.</li>
     *   <li>The interface is spliced at the END, not after the formals. Splicing it after the
     *       formals puts it in the superclass slot: ASM's {@code SignatureReader} accepts that, and
     *       HotSpot rejects the result with {@code ClassFormatError: Duplicate interface}.</li>
     * </ul>
     * Verified there on all 86 real injection targets of the deployed Fabric API bundle with 0
     * signature differences against the deployed {@code net.fabricmc.class-tweaker} visitor.
     */
    private static String withInterfaceSignature(String current, String iface, String ifaceSignature) {
        return current + ((ifaceSignature == null || ifaceSignature.isEmpty()) ? "L" + iface + ";" : ifaceSignature);
    }
}
