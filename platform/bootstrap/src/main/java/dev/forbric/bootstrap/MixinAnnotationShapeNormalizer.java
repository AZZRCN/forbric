package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Unwraps single-element annotation arrays into scalars, for Mixin's injector annotations.
 *
 * <h2>The failure this repairs (measured 2026-10-24)</h2>
 * architectury declares its injector anchors in the array form even when there is exactly one:
 *
 * <pre>
 *   &#64;Redirect(method = "...", at = &#64;At(value = "INVOKE", target = "..."))
 *   // written in bytecode as  at = [&#64;At(...)]   (a one-element List), not at = &#64;At(...)
 * </pre>
 *
 * Mixin accepts both spellings. MixinExtras 0.5.4 - the version NeoForge 26.2 ships - does not:
 *
 * <pre>
 *   ClassCastException: class java.util.ArrayList cannot be cast to class AnnotationNode
 *     at ...mixinextras.wrapper.factory.FactoryRedirectWrapperMixinTransformer.transform(...)
 * </pre>
 *
 * That transformer calls {@code Annotations.getValue(redirect, "at")} and casts the result straight to
 * {@code AnnotationNode}, so a one-element array crashes it. Measured on architectury: exactly two classes
 * carry {@code @Redirect} and BOTH use the array form.
 *
 * <h2>Why unwrapping is semantics-preserving</h2>
 * For {@code @Redirect}/{@code @Inject}/{@code @ModifyArg} the {@code at} member is singular by contract; a
 * one-element array is the same statement with extra brackets. This does not move an anchor, does not
 * rename anything, and does not change a single instruction of the handler - it only rewrites how the
 * annotation is spelled so the host's MixinExtras can read it.
 *
 * <h2>What it refuses</h2>
 * Arrays with more than one element are left exactly as they are: for {@code at} a multi-element array is
 * not a spelling difference, and this class has no business guessing which anchor was meant.
 *
 * <h2>Default</h2>
 * On. {@code -Dforbric.bootstrap.mixinAnnotationShape=off} disables it.
 */
final class MixinAnnotationShapeNormalizer {

    static final String PROP = "forbric.bootstrap.mixinAnnotationShape";
    private static final String OFF = "off";
    private static final String INJECTION = "Lorg/spongepowered/asm/mixin/injection/";

    record Entry(String className, byte[] bytes, String note) {}

    private MixinAnnotationShapeNormalizer() {}

    private static boolean enabled() {
        String value = System.getProperty(PROP);
        return value == null || !(OFF.equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    static List<Entry> build(JarContents jar, java.nio.file.Path overlayRoot, String modId, List<String> configNames) {
        List<Entry> out = new ArrayList<>();

        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return out;
        }

        for (String configName : configNames) {
            byte[] configBytes;

            try {
                configBytes = jar.readFile(configName);
            } catch (IOException unreadable) {
                continue;
            }

            if (configBytes == null) {
                continue;
            }

            Object parsed;

            try {
                parsed = Json.parse(new String(configBytes, StandardCharsets.UTF_8));
            } catch (Throwable t) {
                continue;
            }

            if (!(parsed instanceof Map<?, ?> raw)) {
                continue;
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) raw;
            String pkg = Json.optString(config, "package");
            pkg = pkg == null ? "" : pkg.replace('.', '/') + "/";

            for (String listName : List.of("mixins", "client", "server")) {
                if (!(config.get(listName) instanceof List<?> names)) {
                    continue;
                }

                for (Object name : names) {
                    if (!(name instanceof String mixinName)) {
                        continue;
                    }

                    try {
                        Entry entry = buildOne(jar, overlayRoot, modId, pkg, mixinName);

                        if (entry != null) {
                            out.add(entry);
                        }
                    } catch (Throwable t) {
                        Trace.error("mixin-annotation-shape: " + mixinName + " of " + modId
                                + " left untouched (" + t + ")");
                    }
                }
            }
        }

        return out;
    }

    private static Entry buildOne(JarContents jar, java.nio.file.Path overlayRoot, String modId, String pkg, String mixinName)
            throws IOException {
        String internal = pkg + mixinName.replace('.', '/');
        byte[] original = OverlayView.read(jar, overlayRoot, internal);

        if (original == null) {
            return null;
        }

        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);

        List<String> notes = new ArrayList<>();

        if (node.visibleAnnotations != null) {
            notes.addAll(unwrapAll(node.visibleAnnotations));
        }

        if (node.invisibleAnnotations != null) {
            notes.addAll(unwrapAll(node.invisibleAnnotations));
        }

        for (MethodNode method : node.methods) {
            String where = "#" + method.name;

            if (method.visibleAnnotations != null) {
                notes.addAll(unwrapAll(method.visibleAnnotations, where));
            }

            if (method.invisibleAnnotations != null) {
                notes.addAll(unwrapAll(method.invisibleAnnotations, where));
            }
        }

        if (notes.isEmpty()) {
            return null;
        }

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Trace.info("mixin-annotation-shape: " + modId + " / " + internal + " -> " + notes);
        return new Entry(internal + ".class", bytes, String.join("; ", notes));
    }

    private static List<String> unwrapAll(List<AnnotationNode> annotations) {
        return unwrapAll(annotations, "");
    }

    private static List<String> unwrapAll(List<AnnotationNode> annotations, String where) {
        List<String> notes = new ArrayList<>();

        for (AnnotationNode annotation : annotations) {
            if (!annotation.desc.startsWith(INJECTION)) {
                continue;
            }

            notes.addAll(unwrapValues(annotation, where));
        }

        return notes;
    }

    /**
     * Rewrites {@code key = [X]} to {@code key = X} where X is a single annotation node.
     *
     * <p>Walks the values pairwise (key, value) as ASM stores them, and recurses into nested annotations so
     * {@code @At} inside {@code @Inject} inside … is covered too.
     */
    private static List<String> unwrapValues(AnnotationNode annotation, String where) {
        List<String> notes = new ArrayList<>();

        if (annotation.values == null) {
            return notes;
        }

        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            Object key = annotation.values.get(i);
            Object value = annotation.values.get(i + 1);

            if (value instanceof List<?> list && list.size() == 1 && list.get(0) instanceof AnnotationNode only) {
                annotation.values.set(i + 1, only);
                notes.add(shortName(annotation.desc) + where + "." + key + " [1] -> scalar");
                continue;
            }

            if (value instanceof AnnotationNode nested) {
                notes.addAll(unwrapValues(nested, where));
            }

            if (value instanceof List<?> list) {
                for (Object element : list) {
                    if (element instanceof AnnotationNode nested) {
                        notes.addAll(unwrapValues(nested, where));
                    }
                }
            }
        }

        return notes;
    }

    private static String shortName(String descriptor) {
        return descriptor.substring(descriptor.lastIndexOf('/') + 1, descriptor.length() - 1);
    }
}
