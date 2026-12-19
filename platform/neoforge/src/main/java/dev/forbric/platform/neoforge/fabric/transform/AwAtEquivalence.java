package dev.forbric.platform.neoforge.fabric.transform;

import java.io.InputStream;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Measures whether the generated access transformer really produces the same class
 * files as Fabric's own access widener library.
 *
 * <p>Everything else in this package is argued from source. This harness is the
 * measurement: it applies the <b>real</b> {@code net.fabricmc:access-widener:2.1.0}
 * transformer and the <b>real</b> NeoForge {@code accesstransformers:11.0.2} engine to
 * the same Minecraft classes and compares the resulting {@code access_flags}.
 *
 * <p>The NeoForge engine and ASM are used directly, because both are already on this
 * project's compile classpath (verified with {@code gradlew dependencies --configuration
 * compileClasspath}: {@code net.neoforged:accesstransformers:11.0.2},
 * {@code org.ow2.asm:asm:9.10.1}). The Fabric widener library is <b>not</b> a dependency
 * and is therefore reached reflectively; the jar has to be supplied on the classpath when
 * this harness runs.
 *
 * <pre>
 * java -cp &lt;classes&gt;;&lt;access-widener-2.1.0.jar&gt;;&lt;at-parser.jar&gt;;&lt;accesstransformers.jar&gt;;&lt;asm...&gt;;&lt;slf4j&gt; \
 *      dev.forbric.platform.neoforge.fabric.transform.AwAtEquivalence \
 *      &lt;minecraft.jar&gt; &lt;mod.jar&gt; [mod.jar ...]
 * </pre>
 */
public final class AwAtEquivalence {

    private static final int REPORTED_DIFFERENCES = 20;
    private static final String FABRIC_WIDENER = "net.fabricmc.accesswidener.AccessWidener";
    private static final String FABRIC_READER = "net.fabricmc.accesswidener.AccessWidenerReader";
    private static final String FABRIC_VISITOR = "net.fabricmc.accesswidener.AccessWidenerClassVisitor";
    private static final String FABRIC_WIDENER_VISITOR = "net.fabricmc.accesswidener.AccessWidenerVisitor";

    private AwAtEquivalence() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: AwAtEquivalence <minecraft.jar> <mod.jar> [mod.jar ...]");
            System.exit(2);
        }

        Path minecraftJar = Path.of(args[0]);

        int comparedClasses = 0;
        int comparedMembers = 0;
        List<String> innerClassDifferences = new ArrayList<>();
        List<String> accessFlagDifferences = new ArrayList<>();

        try (ClassFileAccessReader resolver = ClassFileAccessReader.of(minecraftJar);
                ZipFile minecraft = new ZipFile(minecraftJar.toFile())) {

            for (int i = 1; i < args.length; i++) {
                Path modJar = Path.of(args[i]);
                try (ZipFile zip = new ZipFile(modJar.toFile())) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (!entry.getName().endsWith(".accesswidener")) {
                            continue;
                        }

                        byte[] bytes;
                        try (InputStream in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }

                        System.out.println();
                        System.out.println("=== " + modJar.getFileName() + " :: " + entry.getName() + " ===");

                        AccessWidenerBridge.Result translated = AccessWidenerBridge.translate(
                                entry.getName(), bytes, AccessWidenerBridge.Options.strict(resolver));

                        Object fabricWidener = readFabricWidener(bytes);

                        AccessTransformerEngine engine = AccessTransformerEngine.newEngine();
                        engine.loadAT(new StringReader(translated.accessTransformerText()),
                                entry.getName() + ".generated.cfg");

                        int[] counters = compare(minecraft, fabricWidener, engine, innerClassDifferences,
                                accessFlagDifferences);
                        comparedClasses += counters[0];
                        comparedMembers += counters[1];
                        System.out.println("targets: fabric=" + targetCount(fabricWidener)
                                + " neoforge=" + engine.getTargets().size()
                                + " | classes compared=" + counters[0]
                                + " members compared=" + counters[1]
                                + " access-flag differences=" + counters[2]);
                    }
                }
            }
        }

        System.out.println();
        System.out.println("=== EQUIVALENCE SUMMARY ===");
        System.out.println("classes compared            : " + comparedClasses);
        System.out.println("members compared            : " + comparedMembers);
        System.out.println("access-flag differences     : " + accessFlagDifferences.size());
        for (int i = 0; i < Math.min(REPORTED_DIFFERENCES, accessFlagDifferences.size()); i++) {
            System.out.println("  DIFF " + accessFlagDifferences.get(i));
        }
        System.out.println("inner-class attribute diffs : " + innerClassDifferences.size());
        for (int i = 0; i < Math.min(REPORTED_DIFFERENCES, innerClassDifferences.size()); i++) {
            System.out.println("  NOTE " + innerClassDifferences.get(i));
        }
    }

    private static Object readFabricWidener(byte[] bytes) throws Exception {
        Class<?> widenerClass = Class.forName(FABRIC_WIDENER);
        Object widener = widenerClass.getDeclaredConstructor().newInstance();
        Class<?> readerClass = Class.forName(FABRIC_READER);
        Class<?> visitorInterface = Class.forName(FABRIC_WIDENER_VISITOR);
        Object reader = readerClass.getConstructor(visitorInterface).newInstance(widener);
        readerClass.getMethod("read", byte[].class, String.class).invoke(reader, bytes, null);
        return widener;
    }

    private static int targetCount(Object fabricWidener) throws Exception {
        return ((Set<?>) fabricWidener.getClass().getMethod("getTargets").invoke(fabricWidener)).size();
    }

    /** @return {classesCompared, membersCompared, accessFlagDifferences} */
    private static int[] compare(ZipFile minecraft, Object fabricWidener, AccessTransformerEngine engine,
            List<String> innerClassDifferences, List<String> accessFlagDifferences) throws Exception {

        Map<String, Boolean> targets = new TreeMap<>();
        @SuppressWarnings("unchecked")
        Set<String> fabricTargets = (Set<String>) fabricWidener.getClass().getMethod("getTargets")
                .invoke(fabricWidener);
        for (String dotted : fabricTargets) {
            targets.put(dotted.replace('.', '/'), Boolean.TRUE);
        }
        for (Type type : engine.getTargets()) {
            targets.put(type.getInternalName(), Boolean.TRUE);
        }

        int classes = 0;
        int members = 0;
        int flagDiffs = 0;

        for (String internal : targets.keySet()) {
            ZipEntry entry = minecraft.getEntry(internal + ".class");
            if (entry == null) {
                continue;
            }
            byte[] bytes;
            try (InputStream in = minecraft.getInputStream(entry)) {
                bytes = in.readAllBytes();
            }

            Recorded fabric = applyFabric(fabricWidener, bytes);
            Recorded neoforge = applyNeoForge(engine, internal, bytes);
            classes++;

            if (fabric.classAccess != neoforge.classAccess) {
                flagDiffs++;
                accessFlagDifferences.add(internal + " class: fabric=0x"
                        + Integer.toHexString(fabric.classAccess) + " neoforge=0x"
                        + Integer.toHexString(neoforge.classAccess));
            }

            flagDiffs += compareMembers(internal, "field", fabric.fields, neoforge.fields, accessFlagDifferences);
            flagDiffs += compareMembers(internal, "method", fabric.methods, neoforge.methods, accessFlagDifferences);
            members += fabric.fields.size() + fabric.methods.size();

            if (!fabric.innerClasses.equals(neoforge.innerClasses)) {
                innerClassDifferences.add(internal + " innerClasses: fabric=" + fabric.innerClasses
                        + " neoforge=" + neoforge.innerClasses);
            }
        }

        return new int[] {classes, members, flagDiffs};
    }

    private static int compareMembers(String internal, String kind, Map<String, Integer> fabric,
            Map<String, Integer> neoforge, List<String> differences) {
        int diffs = 0;
        for (Map.Entry<String, Integer> entry : fabric.entrySet()) {
            Integer other = neoforge.get(entry.getKey());
            if (other == null) {
                diffs++;
                differences.add(internal + " " + kind + " " + entry.getKey() + ": missing in neoforge result");
            } else if (!other.equals(entry.getValue())) {
                diffs++;
                differences.add(internal + " " + kind + " " + entry.getKey() + ": fabric=0x"
                        + Integer.toHexString(entry.getValue()) + " neoforge=0x" + Integer.toHexString(other));
            }
        }
        return diffs;
    }

    private static Recorded applyFabric(Object widener, byte[] classBytes) throws Exception {
        Class<?> widenerClass = Class.forName(FABRIC_WIDENER);
        Class<?> visitorClass = Class.forName(FABRIC_VISITOR);
        Method create = visitorClass.getMethod("createClassVisitor", int.class, ClassVisitor.class, widenerClass);

        Recorded recorded = new Recorded();
        ClassVisitor visitor = (ClassVisitor) create.invoke(null, Opcodes.ASM9, recorded, widener);
        new ClassReader(classBytes).accept(visitor, ClassReader.SKIP_FRAMES);
        return recorded;
    }

    private static Recorded applyNeoForge(AccessTransformerEngine engine, String internalName, byte[] classBytes) {
        ClassNode node = new ClassNode();
        new ClassReader(classBytes).accept(node, ClassReader.SKIP_FRAMES);
        engine.transform(node, Type.getObjectType(internalName));

        Recorded recorded = new Recorded();
        recorded.classAccess = node.access;
        for (FieldNode field : node.fields) {
            recorded.fields.put(field.name + field.desc, field.access);
        }
        for (MethodNode method : node.methods) {
            recorded.methods.put(method.name + method.desc, method.access);
        }
        for (InnerClassNode inner : node.innerClasses) {
            recorded.innerClasses.put(inner.name, inner.access);
        }
        return recorded;
    }

    /** Collects the access flags the transform chain produced. */
    private static final class Recorded extends ClassVisitor {

        final Map<String, Integer> fields = new LinkedHashMap<>();
        final Map<String, Integer> methods = new LinkedHashMap<>();
        final Map<String, Integer> innerClasses = new LinkedHashMap<>();
        int classAccess;

        Recorded() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName,
                String[] interfaces) {
            this.classAccess = access;
        }

        @Override
        public void visitInnerClass(String name, String outerName, String innerName, int access) {
            innerClasses.put(name, access);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            fields.put(name + descriptor, access);
            return null;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                String[] exceptions) {
            methods.put(name + descriptor, access);
            return null;
        }
    }
}
