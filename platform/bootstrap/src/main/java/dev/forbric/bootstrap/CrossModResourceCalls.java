package dev.forbric.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Bootstrap half of the cross-module resource bridge: publishes the launch jar list, generates the
 * per-mod helper class, and rewrites every {@code Class.getResource*}(String) call in the mod's
 * classes to call that helper.
 *
 * <h2>The defect, stated as bytecode</h2>
 * Real Fabric Loader puts every mod on one flat classpath, so
 * {@code SomeClass.class.getResourceAsStream("/assets/othermod/lang/en_us.json")} finds the other
 * mod's file. On FML 11 every mod jar is a JPMS named module, and {@code Class.getResourceAsStream}
 * on a class in a named module asks {@code ModuleClassLoader.findResource(name, moduleName)}, which
 * only searches that module. Disassembling the measured caller:
 *
 * <pre>
 * fi/dy/masa/malilib/util/i18n/i18nLang.load:
 *     ldc "/assets/" + modId + "/lang/" + langCode + ".json"
 *     invokevirtual java/lang/Class.getResourceAsStream:(Ljava/lang/String;)Ljava/io/InputStream;
 * </pre>
 *
 * <p>The call site is the divergence, so the call site is what is rewritten:
 * {@code INVOKEVIRTUAL java/lang/Class.getResource* → INVOKESTATIC forbric/res/<id>/R.*}. The
 * receiver {@code Class} is already on the operand stack below the {@code String} argument, which
 * is exactly the static method's first parameter, so the stack shape - and therefore every stack
 * map frame, {@code maxStack} and {@code maxLocals} - is unchanged. That is what makes
 * {@code ClassWriter(0)} (copy frames, never recompute) sufficient and safe; a class that cannot be
 * read is skipped with a loud line instead of being half-rewritten.
 *
 * <h2>No mod is named anywhere</h2>
 * The decision is the owner ({@code java/lang/Class}) and the exact descriptor of the two methods.
 * Any mod, any call site, is treated identically. The helper class is emitted into a package that is
 * unique per module ({@code forbric/res/<sanitised-mod-id>_<hash>}); the previous experiment that
 * put one package into every module failed with
 * {@code ResolutionException: Module ... contains package forbric...}, which is why uniqueness is
 * structural (derived from the mod id) rather than accidental.
 *
 * <h2>Nested jars</h2>
 * A nested (JiJ) jar that is itself a mod is converted through the same path and gets its own
 * helper in its own overlay. Every converted jar's path - top-level and extracted nested - is
 * published to {@code forbric.launch.jars}, so the runtime scan universe matches what FML mounted.
 */
final class CrossModResourceCalls {

    /** Enable/disable switch: {@code -Dforbric.bootstrap.crossModuleResources=false}. */
    static final String PROP = "forbric.bootstrap.crossModuleResources";

    private static final String GET_RESOURCE = "getResource";
    private static final byte[] GET_RESOURCE_BYTES = GET_RESOURCE.getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static final String CLASS_OWNER = "java/lang/Class";
    /** Descriptor of the ORIGINAL instance call: only the name argument. */
    private static final String STREAM_DESC = "(Ljava/lang/String;)Ljava/io/InputStream;";
    private static final String URL_DESC = "(Ljava/lang/String;)Ljava/net/URL;";
    /** Descriptor of the replacement static call: the {@code Class} receiver becomes parameter 1. */
    private static final String STATIC_STREAM_DESC = "(Ljava/lang/Class;Ljava/lang/String;)Ljava/io/InputStream;";
    private static final String STATIC_URL_DESC = "(Ljava/lang/Class;Ljava/lang/String;)Ljava/net/URL;";

    private static final Object LOCK = new Object();
    private static final Set<String> JARS = new LinkedHashSet<>();
    private static byte[] template;
    private static boolean templateLooked;

    private CrossModResourceCalls() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(PROP, "true"));
    }

    // ------------------------------------------------------------------------------------------
    // launch jar list
    // ------------------------------------------------------------------------------------------

    /** Adds one converted jar to the launch-wide list the helper scans. Idempotent. */
    static void publish(Path jar) {
        if (jar == null) {
            return;
        }

        String absolute = jar.toAbsolutePath().toString();

        synchronized (LOCK) {
            if (!JARS.add(absolute)) {
                return;
            }
            System.setProperty(CrossModResources.NAME_PROPERTY, String.join(";", JARS));
        }
    }

    // ------------------------------------------------------------------------------------------
    // the per-mod helper
    // ------------------------------------------------------------------------------------------

    /**
     * A package no other module can claim: the sanitised mod id makes it readable, the hash makes
     * it collision-free when two different ids sanitise to the same text.
     */
    static String helperInternalName(String modId) {
        StringBuilder sanitised = new StringBuilder();

        for (int i = 0; i < modId.length(); i++) {
            char c = Character.toLowerCase(modId.charAt(i));

            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                sanitised.append(c);
            } else {
                sanitised.append('_');
            }
        }

        if (sanitised.isEmpty() || Character.isDigit(sanitised.charAt(0))) {
            sanitised.insert(0, 'r');
        }

        return "forbric/res/" + sanitised + "_"
                + Integer.toUnsignedString(modId.hashCode(), 16) + "/R";
    }

    /** Writes the renamed helper class into this mod's overlay; returns its size in bytes. */
    static int writeHelper(Path overlayRoot, String helperInternal) throws java.io.IOException {
        byte[] bytes = helperBytes(helperInternal);
        Path out = overlayRoot.resolve(helperInternal + ".class");
        Files.createDirectories(out.getParent());
        Files.write(out, bytes);
        return bytes.length;
    }

    /**
     * The helper class file, renamed from {@link CrossModResources}.
     *
     * <p>The rename is a full internal-name remap, not just a {@code this_class} edit: the template
     * is a normal class and its own private methods/fields ({@code locate}, {@code zip},
     * {@code FOUND}, ...) are referenced with the declaring class as owner. Every one of those
     * owners, descriptors, signatures, frame entries and local-variable descriptors is rewritten.
     * The result is checked for a leftover reference to the template before it is returned; a
     * defect there would otherwise surface as a {@code NoClassDefFoundError} inside a mod's
     * resource lookup.
     */
    private static byte[] helperBytes(String helperInternal) {
        byte[] source = templateBytes();
        String oldInternal = "dev/forbric/bootstrap/CrossModResources";

        ClassNode node = new ClassNode();

        try {
            new ClassReader(source).accept(node, 0);
        } catch (Throwable t) {
            throw new IllegalStateException("cross-module-resources: could not read the helper template", t);
        }

        node.name = helperInternal;

        for (var field : node.fields) {
            field.desc = remap(field.desc, oldInternal, helperInternal);
            field.signature = remap(field.signature, oldInternal, helperInternal);
        }

        for (MethodNode method : node.methods) {
            method.desc = remap(method.desc, oldInternal, helperInternal);
            method.signature = remap(method.signature, oldInternal, helperInternal);

            if (method.exceptions != null) {
                for (int i = 0; i < method.exceptions.size(); i++) {
                    method.exceptions.set(i, remap(method.exceptions.get(i), oldInternal, helperInternal));
                }
            }

            if (method.localVariables != null) {
                for (var local : method.localVariables) {
                    local.desc = remap(local.desc, oldInternal, helperInternal);
                    local.signature = remap(local.signature, oldInternal, helperInternal);
                }
            }

            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                    call.owner = remap(call.owner, oldInternal, helperInternal);
                } else if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field) {
                    field.owner = remap(field.owner, oldInternal, helperInternal);
                } else if (insn instanceof org.objectweb.asm.tree.TypeInsnNode type) {
                    type.desc = remap(type.desc, oldInternal, helperInternal);
                } else if (insn instanceof org.objectweb.asm.tree.FrameNode frame) {
                    remapFrame(frame.local, oldInternal, helperInternal);
                    remapFrame(frame.stack, oldInternal, helperInternal);
                } else if (insn instanceof org.objectweb.asm.tree.MultiANewArrayInsnNode array) {
                    array.desc = remap(array.desc, oldInternal, helperInternal);
                } else if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode dynamic) {
                    dynamic.desc = remap(dynamic.desc, oldInternal, helperInternal);
                }
            }
        }

        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        byte[] renamed = writer.toByteArray();
        byte[] oldName = oldInternal.getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        if (indexOf(renamed, oldName) >= 0) {
            throw new IllegalStateException("cross-module-resources: the renamed helper still mentions "
                    + oldInternal + "; refusing to emit a self-referential helper");
        }

        return renamed;
    }

    private static String remap(String value, String oldInternal, String newInternal) {
        return value == null ? null : value.replace(oldInternal, newInternal);
    }

    private static void remapFrame(java.util.List<Object> entries, String oldInternal, String newInternal) {
        if (entries == null) {
            return;
        }

        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof String text) {
                entries.set(i, remap(text, oldInternal, newInternal));
            }
        }
    }

    private static byte[] templateBytes() {
        if (templateLooked) {
            return template;
        }

        synchronized (LOCK) {
            if (templateLooked) {
                return template;
            }

            try (var in = CrossModResources.class.getResourceAsStream("CrossModResources.class")) {
                if (in == null) {
                    throw new IllegalStateException("cross-module-resources: the bootstrap jar does not contain "
                            + "dev/forbric/bootstrap/CrossModResources.class, so no helper can be emitted");
                }
                template = in.readAllBytes();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("cross-module-resources: could not read the helper template", e);
            }

            templateLooked = true;
            return template;
        }
    }

    // ------------------------------------------------------------------------------------------
    // the call-site rewrite
    // ------------------------------------------------------------------------------------------

    /** What one mod's rewrite pass changed, for the trace. */
    record Result(int classes, int callSites) {
        boolean changed() {
            return callSites != 0;
        }
    }

    /**
     * Rewrites every {@code Class.getResource*}(String) call in the overlay's classes and in the
     * jar's classes that the overlay does not already shadow.
     *
     * @param maskedPaths class paths (e.g. {@code a/b/C.class}) hidden from this module by the
     *                    split-package/host masks. A rewritten copy of one of them must NOT be
     *                    written into the overlay: the overlay is not filtered, so that would
     *                    silently defeat the mask and reintroduce the duplicate package.
     */
    static Result rewrite(Path overlayRoot, JarContents jar, String helperInternal, String source,
            Set<String> maskedPaths) {
        Set<String> processed = new LinkedHashSet<>();
        int[] callSites = {0};
        int[] classes = {0};

        try (var stream = Files.walk(overlayRoot)) {
            for (Path file : (Iterable<Path>) stream::iterator) {
                if (!file.getFileName().toString().endsWith(".class")) {
                    continue;
                }

                String relative = overlayRoot.relativize(file).toString().replace('\\', '/');
                processed.add(relative);

                if (relative.equals(helperInternal + ".class")) {
                    continue; // the helper itself must keep its raw Class.getResource* calls
                }

                try {
                    byte[] original = Files.readAllBytes(file);
                    byte[] rewritten = rewriteCalls(original, helperInternal, callSites);

                    if (rewritten != null) {
                        Files.write(file, rewritten);
                        classes[0]++;
                    }
                } catch (Throwable t) {
                    Trace.warn("  cross-module-resources: skipped overlay class " + relative + " of " + source
                            + " (" + t + "); its Class.getResource* calls are unchanged");
                }
            }
        } catch (Throwable t) {
            Trace.warn("  cross-module-resources: could not walk the overlay of " + source + " (" + t + ")");
        }

        try {
            jar.visitContent("", (relative, resource) -> {
                if (!relative.endsWith(".class") || relative.startsWith("META-INF/")
                        || processed.contains(relative) || maskedPaths.contains(relative)
                        || relative.equals("module-info.class")) {
                    return;
                }

                try {
                    byte[] original = resource.readAllBytes();
                    byte[] rewritten = rewriteCalls(original, helperInternal, callSites);

                    if (rewritten != null) {
                        Path out = overlayRoot.resolve(relative);
                        Files.createDirectories(out.getParent());
                        Files.write(out, rewritten);
                        classes[0]++;
                    }
                } catch (Throwable t) {
                    Trace.warn("  cross-module-resources: skipped class " + relative + " of " + source
                            + " (" + t + "); its Class.getResource* calls are unchanged");
                }
            });
        } catch (Throwable t) {
            Trace.warn("  cross-module-resources: could not enumerate " + source + " (" + t + ")");
        }

        return new Result(classes[0], callSites[0]);
    }

    /**
     * Rewrites one class file; returns {@code null} when it contains no such call site (so the
     * caller writes nothing).
     *
     * <p>A cheap byte pre-filter runs before ASM: only a class whose constant pool mentions
     * {@code getResource} can contain a call site, and skipping the parse for the roughly 20,000
     * classes that do not keeps this pass at a fraction of a second for a whole pack.
     */
    private static byte[] rewriteCalls(byte[] original, String helperInternal, int[] callSites) {
        if (indexOf(original, GET_RESOURCE_BYTES) < 0) {
            return null;
        }

        ClassNode node = new ClassNode();

        try {
            new ClassReader(original).accept(node, 0);
        } catch (Throwable t) {
            return null;
        }

        if (isMixinClass(node)) {
            // A mixin class's handler bodies are MERGED into the target class by Mixin, so a call in
            // them executes in the TARGET's module, where this mod's helper package does not exist.
            // Leaving the mixin's own Class.getResource* call alone is also the pre-existing
            // behaviour for it; the mixin class is not where a mod reads its own resources at run
            // time.
            return null;
        }

        int found = 0;

        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEVIRTUAL) {
                    continue;
                }

                if (!CLASS_OWNER.equals(call.owner)) {
                    continue;
                }

                boolean stream = "getResourceAsStream".equals(call.name) && STREAM_DESC.equals(call.desc);
                boolean url = "getResource".equals(call.name) && URL_DESC.equals(call.desc);

                if (!stream && !url) {
                    continue;
                }

                // Same operand stack: (receiver Class, argument String) is exactly the static
                // signature. No frame, max or local is touched; only the callee, its NAME and the
                // descriptor change. The name must be the helper's own method name: keeping the
                // original name here and generating a differently named method produced
                // NoSuchMethodError at the first plugin that used it (measured on modernfix).
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.owner = helperInternal;
                call.name = stream ? "openStream" : "open";
                call.desc = stream ? STATIC_STREAM_DESC : STATIC_URL_DESC;
                call.itf = false;
                found++;
            }
        }

        if (found == 0) {
            return null;
        }

        ClassWriter writer = new ClassWriter(0);

        try {
            node.accept(writer);
        } catch (Throwable t) {
            Trace.warn("  cross-module-resources: could not re-emit a class (" + t
                    + "); its Class.getResource* calls are unchanged");
            return null;
        }

        callSites[0] += found;
        return writer.toByteArray();
    }

    /** True when the class carries {@code @org.spongepowered.asm.mixin.Mixin}. */
    private static boolean isMixinClass(ClassNode node) {
        return hasAnnotation(node.visibleAnnotations) || hasAnnotation(node.invisibleAnnotations);
    }

    private static boolean hasAnnotation(java.util.List<org.objectweb.asm.tree.AnnotationNode> annotations) {
        if (annotations == null) {
            return false;
        }

        for (var annotation : annotations) {
            if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc)) {
                return true;
            }
        }

        return false;
    }

    /** First index of {@code needle} in {@code haystack}, or -1. */
    private static int indexOf(byte[] haystack, byte[] needle) {
        int last = haystack.length - needle.length;

        outer:
        for (int i = 0; i <= last; i++) {
            if (haystack[i] != needle[0]) {
                continue;
            }

            for (int j = 1; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }

            return i;
        }

        return -1;
    }
}
