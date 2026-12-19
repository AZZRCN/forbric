package dev.forbric.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * A whole-jar invocation index over the NeoForge-patched Minecraft jar.
 *
 * <h2>Why the repair needs it and the diagnosis does not</h2>
 * {@code MixinLayoutAnalysis.callSignatures} answers "is this member called from inside its own
 * class". That is the complete question for the shape the diagnosis was built for -- a NeoForge patch
 * that keeps the old public signature as a one-line delegate -- but it is <b>not</b> the same question
 * as "is this member ever executed".
 *
 * <p>Measured on the real jar ({@code probe/evidence/overload-reach-20261006.tsv}): of the 608 rows in
 * the patched Minecraft where Mixin's classfile-order pick is uncalled <em>inside its own class</em>
 * and exactly one other member is called, <b>424 have the picked member invoked from somewhere
 * else</b> -- most often through an interface, e.g. {@code WritableRegistry.register(...)} resolving to
 * {@code MappedRegistry.register(ResourceKey, T, RegistrationInfo)}, or {@code Container.setItem}
 * resolving to {@code AbstractFurnaceBlockEntity.setItem}.
 *
 * <p>For a <b>diagnosis</b> that does not matter: it reports and moves on. For a <b>repair</b> it is
 * decisive, because pinning the selector on one of those 424 rows would <b>move a hook that is
 * currently firing</b>, which is exactly the "a repair must never make a mod that currently works stop
 * working" failure. So the repair pays for this index and the diagnosis does not.
 *
 * <h2>What it records, and the direction it errs in</h2>
 * For every {@code name+descriptor} it records the owner class names that invoke it anywhere in the
 * jar. A {@code name+descriptor} with <b>no</b> invocation at all is one this jar cannot execute
 * (module-level reflection aside). The lookup used by the repair is deliberately the coarse one --
 * "is this exact signature invoked by anything, under any owner" -- because a narrower owner-closure
 * test would miss an inherited call through a subclass, and the cost of missing one is a broken hook
 * rather than a refused repair.
 *
 * <p>Built lazily and once per process. The repair's {@code DEAD-TODAY} branch needs it on the default
 * path: the intra-class test alone cannot tell "the picked member is dead" from "it is called from
 * another class", and measured on the target pack that distinction changed 5 of 26 rows.
 */
final class GameInvocationIndex {

    /** {@code name+descriptor} -> owner class names that invoke it. */
    private final Map<String, Set<String>> ownersBySignature;

    private int classes;
    private int unreadable;

    private GameInvocationIndex(Map<String, Set<String>> ownersBySignature) {
        this.ownersBySignature = ownersBySignature;
    }

    /** How many classes carried bytecode this index could read; evidence, not a decision input. */
    int classCount() {
        return classes;
    }

    /** Classes ASM refused; their invocations are unknown, which is reported, never assumed empty. */
    int unreadableCount() {
        return unreadable;
    }

    /**
     * Every owner that invokes {@code name+descriptor} anywhere in the jar.
     *
     * @return the owners, or an empty set when nothing in the jar invokes that exact signature
     */
    Set<String> callers(String name, String descriptor) {
        return ownersBySignature.getOrDefault(name + descriptor, Set.of());
    }

    /**
     * Builds the index by streaming every class in {@code gameJar}.
     *
     * <p>Streaming (not a {@code ClassNode} per class) on purpose: this reads 11k classes and needs
     * exactly two facts from each, and a tree per class would allocate a second copy of the game.
     *
     * @return the index, or {@code null} when the jar could not be read at all -- the caller must then
     *         refuse any repair that depends on it rather than assume deadness
     */
    static GameInvocationIndex build(Path gameJar) {
        if (gameJar == null || !Files.isRegularFile(gameJar)) {
            return null;
        }
        Map<String, Set<String>> owners = new HashMap<>();
        int[] counts = { 0, 0 };
        try (ZipFile zip = new ZipFile(gameJar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                try {
                    new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                        @Override
                        public MethodVisitor visitMethod(int access, String methodName, String descriptor,
                                String signature, String[] exceptions) {
                            return new MethodVisitor(Opcodes.ASM9) {
                                @Override
                                public void visitMethodInsn(int opcode, String owner, String calledName,
                                        String calledDesc, boolean isInterface) {
                                    owners.computeIfAbsent(calledName + calledDesc, k -> new HashSet<>())
                                            .add(owner);
                                }
                            };
                        }
                    }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                    counts[0]++;
                } catch (Throwable t) {
                    // A class this index cannot read is a class whose invocations it does not know
                    // about. Counted and reported so the degradation can never be silent.
                    counts[1]++;
                }
            }
        } catch (IOException e) {
            Trace.warn("mixin-repair: could not build the whole-jar invocation index over " + gameJar
                    + " (" + e + "); repairs that need it are refused");
            return null;
        }
        GameInvocationIndex index = new GameInvocationIndex(owners);
        index.classes = counts[0];
        index.unreadable = counts[1];
        return index;
    }

    /** A one-line description of the owners, sorted, for the repair report. */
    static String describe(Set<String> owners) {
        return owners.isEmpty() ? "-" : String.join(",", new TreeSet<>(owners));
    }

    /** A sorted view, for evidence output. */
    Map<String, Set<String>> sortedSnapshot() {
        return new TreeMap<>(ownersBySignature);
    }

    private static volatile GameInvocationIndex shared;
    private static volatile boolean resolved;
    private static volatile String resolutionNote = "not attempted";

    /**
     * The index for the game's class files, built once per process on first use.
     *
     * <p>Resolved through {@link GameClassSources}, the same resolver the access-widener translator
     * already uses, so "which Minecraft" cannot differ between the two.
     */
    static GameInvocationIndex shared() {
        if (resolved) {
            return shared;
        }
        synchronized (GameInvocationIndex.class) {
            if (resolved) {
                return shared;
            }
            GameClassSources.Source source = GameClassSources.resolve();
            if (source == null) {
                resolutionNote = "the game's class files could not be located (" + GameClassSources.attempts() + ")";
                resolved = true;
                return null;
            }
            long started = System.nanoTime();
            shared = build(source.path());
            long ms = (System.nanoTime() - started) / 1_000_000L;
            resolutionNote = shared == null
                    ? "the game jar at " + source.path() + " could not be read"
                    : shared.classCount() + " class(es) read from " + source.path()
                            + " (" + source.discoveredBy() + ") in " + ms + " ms"
                            + (shared.unreadableCount() > 0
                                    ? "; " + shared.unreadableCount() + " class(es) ASM refused (their"
                                            + " invocations are unknown)"
                                    : "");
            resolved = true;
            Trace.info("mixin-repair: whole-jar invocation index: " + resolutionNote);
            return shared;
        }
    }

    static String resolutionNote() {
        return resolutionNote;
    }
}
