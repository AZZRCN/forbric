package dev.toolkit.client.surgery;

import dev.toolkit.core.surgery.MethodRef;
import dev.toolkit.core.surgery.SurgeryEntry;
import dev.toolkit.core.surgery.SurgeryMode;
import dev.toolkit.core.surgery.SurgeryOriginalStore;
import dev.toolkit.core.surgery.SurgeryProblem;
import dev.toolkit.core.surgery.SurgeryProfile;
import dev.toolkit.core.surgery.SurgeryRefusal;
import dev.toolkit.core.surgery.SurgeryRewriter;
import dev.toolkit.core.surgery.SurgeryTarget;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The load-time engine: a NeoForge {@link ClassProcessor} that rewrites exactly
 * the methods named by {@code <gameDir>/toolkit/surgery.json}.
 *
 * <p><b>Registration</b> is the FML 11 service SPI: the jar carries
 * {@code META-INF/services/net.neoforged.neoforgespi.transformation.ClassProcessorProvider}
 * naming {@link SurgeryProcessorProvider}. The loader collects providers before
 * it builds the transforming class loader, so this runs while the game classes
 * are still bytes.
 *
 * <p><b>Matching</b> is exact: the profile is indexed by internal owner, and a
 * method is only touched when {@code name} and {@code descriptor} are equal.
 * There is no prefix, substring or regex path. Platform namespaces are refused
 * here again, even if the profile was hand-edited.
 *
 * <p><b>One read, frozen:</b> the profile is read once, on the first class the
 * loader asks about. Editing the file later in the same JVM cannot change what
 * was already decided; the UI therefore says "takes effect on next launch" and
 * never claims an in-session apply.
 */
public final class SurgeryClassProcessor implements ClassProcessor {

    public static final ProcessorName NAME = new ProcessorName("toolkit", "method_surgery");
    public static final String ENABLED_PROPERTY = "toolkit.surgery.enabled";
    public static final String PROFILE_PROPERTY = "toolkit.surgery.profile";

    private static final AtomicInteger APPLIED = new AtomicInteger();
    private static volatile State state;

    private final Path explicitProfile;

    /** The no-arg constructor the service loader uses. */
    public SurgeryClassProcessor() {
        this(null);
    }

    /** Test/evidence hook: read this profile instead of the game directory's. */
    public SurgeryClassProcessor(Path profile) {
        this.explicitProfile = profile;
    }

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        // Run after mixins so an injected body cannot survive a noop rewrite.
        return Set.of(ClassProcessorIds.MIXIN);
    }

    @Override
    public OrderingHint orderingHint() {
        return OrderingHint.LATE;
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        State current = state();
        return current != null && !current.byOwner.isEmpty()
                && current.byOwner.containsKey(context.type().getInternalName());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        State current = state();
        if (current == null || current.byOwner.isEmpty()) {
            return ComputeFlags.NO_REWRITE;
        }
        String internalOwner = context.type().getInternalName();
        List<SurgeryEntry> entries = current.byOwner.get(internalOwner);
        if (entries == null || entries.isEmpty()) {
            return ComputeFlags.NO_REWRITE;
        }
        byte[] original = readOriginal(internalOwner);
        int beforeBytes;
        if (original != null) {
            beforeBytes = original.length;
        } else {
            // The class resource is not always reachable from this layer. The
            // unmodified tree is still proof of the pre-patch shape, so it is
            // serialised and retained instead of pretending there is no original.
            byte[] serialized = null;
            try {
                serialized = SurgeryRewriter.writeClass(context.node());
            } catch (Throwable failure) {
                System.out.println("[ToolkitSurgery] ORIGINAL-SNAPSHOT-FAIL " + failure);
            }
            original = serialized;
            beforeBytes = serialized == null ? -1 : serialized.length;
        }
        List<SurgeryEntry> patched = new ArrayList<>();
        for (SurgeryEntry entry : entries) {
            if (entry.effectiveMode() == SurgeryMode.SKIP) {
                continue;
            }
            if (SurgeryTarget.isRefusedNamespace(entry.target().owner())) {
                refuse(SurgeryRefusal.NAMESPACE, entry.key());
                continue;
            }
            MethodNode method = null;
            int matches = 0;
            for (MethodNode candidate : context.node().methods) {
                if (candidate.name.equals(entry.target().name())
                        && candidate.desc.equals(entry.target().descriptor())) {
                    method = candidate;
                    matches++;
                }
            }
            if (matches != 1) {
                refuse(matches == 0 ? SurgeryRefusal.NOT_FOUND : SurgeryRefusal.AMBIGUOUS,
                        entry.key() + " matches=" + matches);
                continue;
            }
            if ((method.access & Opcodes.ACC_ABSTRACT) != 0) {
                refuse(SurgeryRefusal.ABSTRACT, entry.key());
                continue;
            }
            if ((method.access & Opcodes.ACC_NATIVE) != 0) {
                refuse(SurgeryRefusal.NATIVE, entry.key());
                continue;
            }
            if ((method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
                refuse(SurgeryRefusal.SYNTHETIC, entry.key());
                continue;
            }
            if (APPLIED.get() >= SurgeryProfile.MAX_ACTIVE) {
                refuse(SurgeryRefusal.OVER_CAP,
                        entry.key() + " applied=" + APPLIED.get()
                                + " cap=" + SurgeryProfile.MAX_ACTIVE);
                continue;
            }
            try {
                SurgeryRewriter.rewrite(method, entry);
            } catch (Throwable failure) {
                System.out.println("[ToolkitSurgery] PATCH-FAIL " + entry.key()
                        + " " + failure);
                continue;
            }
            APPLIED.incrementAndGet();
            patched.add(entry);
            System.out.println("[ToolkitSurgery] REWRITE " + entry.key()
                    + " mode=" + entry.effectiveMode().id()
                    + " applied=" + APPLIED.get() + "/" + SurgeryProfile.MAX_ACTIVE);
        }
        if (patched.isEmpty()) {
            return ComputeFlags.NO_REWRITE;
        }
        boolean held = original != null
                && SurgeryOriginalStore.keep(patched.get(0).target().owner(), original);
        int afterBytes = serializedSize(context.node());
        for (SurgeryEntry entry : patched) {
            System.out.println("[ToolkitSurgery] PATCH " + entry.key()
                    + " mode=" + entry.effectiveMode().id()
                    + " oldBytes=" + beforeBytes + " newBytes=" + afterBytes
                    + " originalHeld=" + (held ? original.length : -1)
                    + " store=" + SurgeryOriginalStore.size());
            context.audit(NAME.namespace() + ":" + NAME.path(),
                    "patched " + entry.key() + " mode=" + entry.effectiveMode().id());
        }
        // Straight-line bodies need maxStack/maxLocals, not frame recomputation.
        return ComputeFlags.COMPUTE_MAXS;
    }

    private static int serializedSize(ClassNode node) {
        try {
            return SurgeryRewriter.writeClass(node).length;
        } catch (Throwable failure) {
            return -1;
        }
    }

    private static byte[] readOriginal(String internalOwner) {
        try (InputStream stream = SurgeryClassProcessor.class.getClassLoader()
                .getResourceAsStream(internalOwner + ".class")) {
            return stream == null ? null : stream.readAllBytes();
        } catch (Throwable failure) {
            return null;
        }
    }

    private static void refuse(SurgeryRefusal code, String detail) {
        System.out.println("[ToolkitSurgery] REFUSED code=" + code.name()
                + " detail=" + detail);
    }

    // ------------------------------------------------------------------ state

    private static final class State {
        final Path path;
        final SurgeryProfile profile;
        final Map<String, List<SurgeryEntry>> byOwner;
        final List<SurgeryProblem> problems;
        final boolean wholeRefused;

        State(Path path, SurgeryProfile profile, Map<String, List<SurgeryEntry>> byOwner,
                List<SurgeryProblem> problems, boolean wholeRefused) {
            this.path = path;
            this.profile = profile;
            this.byOwner = byOwner;
            this.problems = problems;
            this.wholeRefused = wholeRefused;
        }
    }

    private State state() {
        State current = state;
        if (current != null) {
            return current;
        }
        synchronized (SurgeryClassProcessor.class) {
            if (state == null) {
                state = load(this.explicitProfile);
            }
            return state;
        }
    }

    private static State load(Path explicitProfile) {
        if ("false".equalsIgnoreCase(System.getProperty(ENABLED_PROPERTY, "true"))) {
            System.out.println("[ToolkitSurgery] DISABLED by -D" + ENABLED_PROPERTY
                    + "=false (no patches)");
            return new State(null, SurgeryProfile.empty(), Map.of(), List.of(), false);
        }
        Path path = explicitProfile != null ? explicitProfile : defaultProfilePath();
        SurgeryProfile.Loaded loaded = SurgeryProfile.read(path);
        Map<String, List<SurgeryEntry>> byOwner = new LinkedHashMap<>();
        int active = 0;
        for (SurgeryEntry entry : loaded.profile().entries()) {
            if (!entry.effectiveMode().active()) {
                continue;
            }
            if (active >= SurgeryProfile.MAX_ACTIVE) {
                refuse(SurgeryRefusal.OVER_CAP,
                        "active>=" + SurgeryProfile.MAX_ACTIVE + " at " + entry.key());
                continue;
            }
            active++;
            byOwner.computeIfAbsent(entry.target().internalOwner(), key -> new ArrayList<>())
                    .add(entry);
        }
        if (!java.nio.file.Files.exists(path)) {
            System.out.println("[ToolkitSurgery] PROFILE-MISSING path=" + path
                    + " (nothing patched)");
        } else {
            System.out.println("[ToolkitSurgery] PROFILE path=" + path
                    + " entries=" + loaded.profile().size()
                    + " active=" + active
                    + " version=" + SurgeryProfile.VERSION
                    + " wholeRefused=" + loaded.wholeRefused());
        }
        for (SurgeryProblem problem : loaded.problems()) {
            refuse(problem.code(), problem.detail());
        }
        if (loaded.wholeRefused()) {
            System.out.println("[ToolkitSurgery] PROFILE-REFUSED-ALL nothing was patched"
                    + " path=" + path);
            byOwner.clear();
        }
        System.out.println("[ToolkitSurgery] ENGINE frozen profile=" + path
                + " owners=" + byOwner.size() + " active=" + active
                + " cap=" + SurgeryProfile.MAX_ACTIVE);
        return new State(path, loaded.profile(), byOwner, loaded.problems(),
                loaded.wholeRefused());
    }

    /** The profile path: system property first, then {@code <gameDir>/toolkit/surgery.json}. */
    public static Path defaultProfilePath() {
        String override = System.getProperty(PROFILE_PROPERTY, "");
        if (!override.isBlank()) {
            return Path.of(override.trim());
        }
        try {
            return net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
                    .resolve("toolkit").resolve("surgery.json");
        } catch (Throwable failure) {
            System.out.println("[ToolkitSurgery] GAMEDIR-UNAVAILABLE " + failure
                    + " fallback=toolkit/surgery.json");
            return Path.of("toolkit", "surgery.json");
        }
    }

    /** Status for the evidence log: how many methods this JVM actually rewrote. */
    public static int appliedCount() {
        return APPLIED.get();
    }

    /** Test hook: forget the frozen profile, the counter and retained originals. */
    public static void resetForTest() {
        synchronized (SurgeryClassProcessor.class) {
            state = null;
            APPLIED.set(0);
            SurgeryOriginalStore.clear();
        }
    }

    /** Exact method list for one owner, for the picker/validator. */
    public static List<MethodRef> methodsOf(ClassNode node) {
        List<MethodRef> refs = new ArrayList<>();
        for (MethodNode method : node.methods) {
            refs.add(new MethodRef(SurgeryTarget.binaryName(node.name), method.name, method.desc,
                    method.access));
        }
        return refs;
    }
}
