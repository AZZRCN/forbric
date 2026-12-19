package dev.forbric.bootstrap;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * The set of classes that <b>could</b> carry the defect: those with at least one constructor that
 * calls another constructor of the same class ({@code this(...)}).
 *
 * <h2>Why this exists</h2>
 *
 * <p>{@link ForwarderConstructorProcessor#handlesClass} returning {@code true} for every class made
 * FML report
 *
 * <pre>
 *   ClassTransformStatistics: Class processor forbric:fabric_forwarder_constructor
 *     transformed 100.00% of loaded class which is suspiciously high; it may be attempting mass-ASM.
 * </pre>
 *
 * <p>That number is not a measurement of this processor's effect - it counts <i>selection</i>, and with
 * repair off this processor changes nothing at all - but a processor that claims every class makes
 * FML's own statistics useless, and the claim is false in the only sense that matters.
 *
 * <h2>Why "has a {@code this(...)} constructor" is a sound necessary condition</h2>
 *
 * <p>The defect needs a constructor whose body is a bare {@code this(...)} delegation. If a class has
 * no {@code this(...)} constructor, no such constructor can exist, so no repair is possible. <b>Mixin
 * cannot add a constructor to a target class</b> - it merges methods, and constructors are not
 * mergeable that way - so the set of constructors is a property of the original class file and can be
 * computed before the transform pipeline runs at all.
 *
 * <h2>Fail open, and say so</h2>
 *
 * <p>If the game's class files cannot be located, or the scan throws, this returns {@code true} for
 * everything - the behaviour that existed before - and records the reason. A narrowing that silently
 * excluded a class the repair was needed for would be worse than a noisy statistic.
 */
final class ForwarderConstructorIndex {

    /** Proof of life: "scanned and found nothing" must not look like "never ran". */
    static final String STATE = "FORBRIC_CONSTRUCTOR_FORWARDER_INDEX";

    /** Internal names of classes with at least one {@code this(...)} constructor. */
    private static Set<String> targets = new HashSet<>();

    private static boolean built;
    private static boolean failed;
    private static String note = "not built yet";

    private ForwarderConstructorIndex() {}

    static synchronized void build() {
        if (built) {
            return;
        }
        built = true;
        try {
            GameClassSources.Source game = GameClassSources.resolve();
            if (game == null) {
                failed = true;
                note = "the game's class files could not be located; every class is claimed and the"
                        + " statistic will over-report. Attempts: " + GameClassSources.attempts();
                Trace.warn(STATE + " " + note);
                return;
            }
            Set<String> found = new HashSet<>();
            int scanned = 0;
            int unreadable = 0;
            try (ZipFile zip = new ZipFile(game.path().toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.endsWith(".class") || name.contains("$")) {
                        continue;
                    }
                    scanned++;
                    try (InputStream in = zip.getInputStream(entry)) {
                        ClassNode node = new ClassNode();
                        new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG
                                | ClassReader.SKIP_FRAMES);
                        if (hasThisConstructor(node)) {
                            found.add(node.name);
                        }
                    } catch (Throwable t) {
                        unreadable++;
                    }
                }
            }
            targets = found;
            note = "scanned=" + scanned + " withThisConstructor=" + found.size()
                    + " unreadable=" + unreadable + " discoveredBy=" + game.discoveredBy();
            Trace.info(STATE + " " + note);
        } catch (Throwable t) {
            failed = true;
            note = "index build failed (" + t + "); every class is claimed and the statistic will"
                    + " over-report";
            Trace.warn(STATE + " " + note);
        }
    }

    /**
     * A class has a {@code this(...)} constructor when one of its {@code <init>} methods contains an
     * {@code invokespecial} to {@code <init>} on <b>its own</b> type. Read with
     * {@code SKIP_CODE} off only for the constructor bodies, because that instruction is the whole
     * signal.
     */
    private static boolean hasThisConstructor(ClassNode node) {
        for (MethodNode m : node.methods) {
            if (!"<init>".equals(m.name) || m.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESPECIAL
                        && "<init>".equals(call.name)
                        && call.owner.equals(node.name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether this class can possibly carry the shape. Fail-open, with the reason recorded. */
    static boolean possible(String internalName) {
        build();
        if (failed) {
            return true;
        }
        return targets.contains(internalName);
    }

    static String note() {
        return note;
    }

    /**
     * Every class that can possibly carry the forwarder shape. The terminal audit uses this as its
     * candidate set: a class transformed in a Mixin-specific pass never reaches this processor, so it
     * can only be found by asking the loaded class whether a Mixin handler now exists on it.
     */
    static Set<String> targets() {
        build();
        return new HashSet<>(targets);
    }

    /** Guards against a build that never completes inside one transform pass. */
    private static final AtomicBoolean WARNED = new AtomicBoolean();

    static void warnOnceAboutOverReporting() {
        if (failed && WARNED.compareAndSet(false, true)) {
            Trace.warn(STATE + " running in fail-open mode: " + note);
        }
    }
}
