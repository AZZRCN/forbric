package dev.toolkit.client.surgery;

import dev.toolkit.client.I18n;
import dev.toolkit.client.IndexService;
import dev.toolkit.core.ClassIndex;
import dev.toolkit.core.surgery.MethodRef;
import dev.toolkit.core.surgery.SurgeryEntry;
import dev.toolkit.core.surgery.SurgeryProfile;
import dev.toolkit.core.surgery.SurgeryProblem;
import dev.toolkit.core.surgery.SurgeryRefusal;
import dev.toolkit.core.surgery.SurgeryTarget;
import net.minecraft.client.Minecraft;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Client-side face of method surgery: the profile file, the method picker and
 * the honesty checks, all with no pretence of an in-session apply.
 *
 * <p>The picker reuses the existing 9,873-class discovery set from
 * {@link IndexService}; it reads a candidate class's bytes with ASM and lists the
 * real declared methods. A row therefore always carries the exact descriptor.
 *
 * <p>{@link #validateExact} checks the entry against the <b>loaded</b> class, so
 * "not found", "abstract" and "native" are refused with named reasons before a
 * row is written. The transform layer repeats the same checks at load time.
 */
public final class SurgeryService {

    private SurgeryService() {}

    /** {@code <gameDir>/toolkit/surgery.json}, or the {@code -Dtoolkit.surgery.profile} override. */
    public static Path profilePath(Minecraft minecraft) {
        String override = System.getProperty(SurgeryClassProcessor.PROFILE_PROPERTY, "");
        if (!override.isBlank()) {
            return Path.of(override.trim());
        }
        return minecraft.gameDirectory.toPath().resolve("toolkit").resolve("surgery.json");
    }

    public static SurgeryProfile.Loaded load(Minecraft minecraft) {
        return SurgeryProfile.read(profilePath(minecraft));
    }

    public static boolean hasActiveEntry(Minecraft minecraft, String key) {
        return load(minecraft).profile().hasActive(key);
    }

    /** Adds a row and writes the file. Returns {@code null} on success. */
    public static SurgeryProblem stage(Minecraft minecraft, SurgeryEntry entry) {
        Path path = profilePath(minecraft);
        SurgeryProfile.Loaded loaded = SurgeryProfile.read(path);
        SurgeryProblem problem = loaded.profile().add(entry);
        if (problem == null) {
            try {
                loaded.profile().write(path);
                System.out.println("[ToolkitSurgery] STAGED " + entry.key()
                        + " mode=" + entry.effectiveMode().id() + " path=" + path
                        + " active=" + loaded.profile().activeCount());
            } catch (IOException failure) {
                problem = new SurgeryProblem(SurgeryRefusal.PROFILE_READ,
                        path + ": " + failure);
            }
        }
        if (problem != null) {
            System.out.println("[ToolkitSurgery] STAGE-REFUSED " + entry.key()
                    + " code=" + problem.code() + " detail=" + problem.detail());
        }
        return problem;
    }

    /** Removes by exact key and writes the file. Returns {@code null} on success. */
    public static SurgeryProblem remove(Minecraft minecraft, String key) {
        Path path = profilePath(minecraft);
        SurgeryProfile.Loaded loaded = SurgeryProfile.read(path);
        boolean removed = loaded.profile().remove(key);
        if (!removed) {
            return new SurgeryProblem(SurgeryRefusal.NOT_FOUND, key);
        }
        try {
            loaded.profile().write(path);
            System.out.println("[ToolkitSurgery] REVERTED " + key + " path=" + path
                    + " active=" + loaded.profile().activeCount());
            return null;
        } catch (IOException failure) {
            return new SurgeryProblem(SurgeryRefusal.PROFILE_READ, path + ": " + failure);
        }
    }

    /** Checks one entry against the loaded class, in the same terms as the transform layer. */
    public static SurgeryProblem validateExact(SurgeryEntry entry) {
        SurgeryRefusal targetRefusal = entry.check();
        if (targetRefusal != null) {
            return new SurgeryProblem(targetRefusal, entry.key());
        }
        Class<?> type;
        try {
            type = Class.forName(entry.target().owner(), false, Minecraft.class.getClassLoader());
        } catch (Throwable failure) {
            return new SurgeryProblem(SurgeryRefusal.NOT_FOUND,
                    entry.target().owner() + " (" + failure.getClass().getSimpleName() + ")");
        }
        int matches = 0;
        int access = 0;
        try {
            for (Method method : type.getDeclaredMethods()) {
                if (method.getName().equals(entry.target().name())
                        && Type.getMethodDescriptor(method)
                                .equals(entry.target().descriptor())) {
                    matches++;
                    access = method.getModifiers();
                }
            }
        } catch (Throwable failure) {
            return new SurgeryProblem(SurgeryRefusal.NOT_FOUND,
                    entry.key() + " (" + failure.getClass().getSimpleName() + ")");
        }
        if (matches == 0) {
            return new SurgeryProblem(SurgeryRefusal.NOT_FOUND, entry.key());
        }
        if ((access & Opcodes.ACC_ABSTRACT) != 0) {
            return new SurgeryProblem(SurgeryRefusal.ABSTRACT, entry.key());
        }
        if ((access & Opcodes.ACC_NATIVE) != 0) {
            return new SurgeryProblem(SurgeryRefusal.NATIVE, entry.key());
        }
        if ((access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
            return new SurgeryProblem(SurgeryRefusal.SYNTHETIC, entry.key());
        }
        return null;
    }

    // ------------------------------------------------------------------ picker

    /**
     * Searches the existing class discovery set for method rows.
     *
     * <p>Query forms: {@code Class#method}, {@code Class method}, or
     * {@code Class#method(descriptor)}. The class token may be a simple name, a
     * full binary name, or a fragment; at most {@value #MAX_CLASS_CANDIDATES}
     * class files are parsed for one query.
     */
    public static List<MethodRef> search(String query, int limit) {
        Query parsed = Query.parse(query);
        if (parsed.classNeedle().isEmpty() || parsed.methodNeedle().isEmpty()) {
            return List.of();
        }
        ClassIndex.Discovery discovery = IndexService.discovery();
        if (discovery == null) {
            return List.of();
        }
        String needle = parsed.classNeedle().toLowerCase(Locale.ROOT);
        List<ScoredClass> classes = new ArrayList<>();
        for (String name : discovery.classNames()) {
            int score = classScore(name, needle);
            if (score >= 0) {
                classes.add(new ScoredClass(name, score));
            }
        }
        classes.sort(Comparator.comparingInt(ScoredClass::score)
                .thenComparing(ScoredClass::name));
        ClassLoader loader = Minecraft.class.getClassLoader();
        List<MethodRef> out = new ArrayList<>();
        int scanned = 0;
        for (ScoredClass candidate : classes) {
            if (out.size() >= limit || scanned >= MAX_CLASS_CANDIDATES) {
                break;
            }
            scanned++;
            List<MethodRef> methods = methodsOf(loader, candidate.name());
            for (MethodRef method : methods) {
                if (!parsed.methodNeedle().isEmpty()
                        && !method.name().toLowerCase(Locale.ROOT)
                                .contains(parsed.methodNeedle())) {
                    continue;
                }
                if (!parsed.descriptor().isEmpty()
                        && !method.descriptor().equals(parsed.descriptor())) {
                    continue;
                }
                out.add(method);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    /** Reads exactly one class's declared methods without initialising it. */
    public static List<MethodRef> methodsOf(ClassLoader loader, String binaryName) {
        String resource = binaryName.replace('.', '/') + ".class";
        try (InputStream stream = loader.getResourceAsStream(resource)) {
            if (stream == null) {
                return List.of();
            }
            ClassNode node = new ClassNode();
            new ClassReader(stream.readAllBytes()).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            List<MethodRef> out = new ArrayList<>();
            for (MethodNode method : node.methods) {
                out.add(new MethodRef(binaryName, method.name, method.desc, method.access));
            }
            return out;
        } catch (IOException | RuntimeException failure) {
            return List.of();
        }
    }

    private record ScoredClass(String name, int score) {}

    private static int classScore(String binaryName, String needle) {
        String lower = binaryName.toLowerCase(Locale.ROOT);
        String simple = lower.substring(lower.lastIndexOf('.') + 1);
        if (simple.equals(needle) || lower.equals(needle)) {
            return 0;
        }
        if (simple.startsWith(needle)) {
            return 1;
        }
        if (lower.endsWith("." + needle)) {
            return 2;
        }
        if (simple.contains(needle)) {
            return 3;
        }
        if (lower.contains(needle)) {
            return 4;
        }
        return -1;
    }

    private record Query(String classNeedle, String methodNeedle, String descriptor) {
        static Query parse(String raw) {
            String text = raw == null ? "" : raw.trim();
            String classNeedle;
            String rest;
            int hash = text.indexOf('#');
            if (hash >= 0) {
                classNeedle = text.substring(0, hash).trim();
                rest = text.substring(hash + 1).trim();
            } else {
                int space = text.lastIndexOf(' ');
                if (space > 0) {
                    classNeedle = text.substring(0, space).trim();
                    rest = text.substring(space + 1).trim();
                } else {
                    return new Query(text, "", "");
                }
            }
            int paren = rest.indexOf('(');
            if (paren >= 0) {
                return new Query(classNeedle, rest.substring(0, paren).trim(),
                        rest.substring(paren).trim());
            }
            return new Query(classNeedle, rest, "");
        }
    }

    /** The honesty line: there is no retransform path this host exposes. */
    public static String retransformLine() {
        return I18n.s("toolkit.surgery.retransform.unavailable");
    }

    /** Whether the profile file currently exists (the tab shows this, not a guess). */
    public static boolean profileExists(Minecraft minecraft) {
        return Files.exists(profilePath(minecraft));
    }

    /** Max class files parsed for one picker query. */
    public static final int MAX_CLASS_CANDIDATES = 300;
}
