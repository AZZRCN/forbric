package dev.forbric.bootstrap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.TypeAnnotationNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Renames a set of classes inside one jar, and every reference to them that the same jar makes.
 *
 * <h2>Why this exists</h2>
 * A Fabric mod whose purpose is to provide a host API on Fabric (measured case: {@code forgeconfigapiport},
 * which ships {@code net/neoforged/fml/config/*}) ends up with two identities of the same type on this
 * platform: the FML loader defines one in the {@code app} loader, the mod defines another in its own module.
 * Both available outcomes were measured on 2026-11-21 and neither works: masking the mod's copy makes its calls
 * resolve to the host and fail with {@code NoSuchMethodError} (it was compiled against the pre-26.2
 * {@code ConfigTracker.registerConfig} signature), while keeping the copy gives
 * {@code LinkageError: ... IConfigSpec ... previously loaded by 'TRANSFORMER'} the moment a value crosses
 * between the two loaders.
 *
 * <p>The only way to satisfy both is to make the mod's copy stop being the same type: rename it into a private
 * namespace ({@code forbric/shadow/<mod>/net/neoforged/fml/config/...}) and rewrite every reference this jar
 * makes to it. The copy then keeps working exactly as written - old signature included - and never collides with
 * the host, because no two modules claim the same package any more.
 *
 * <h2>Scope rules</h2>
 * <ul>
 *   <li>Only classes that are IN this jar and INSIDE one of the relocated packages are renamed. A reference to
 *       {@code net/neoforged/fml/config/IConfigSpec} is rewritten only because that class is also being renamed
 *       here; a reference to a host class that this jar does not ship is left untouched. This is what keeps the
 *       pass from silently rebinding code to a namespace that does not exist.</li>
 *   <li>Nothing is loaded: the whole pass works on bytes, so it runs during discovery, before any class loader
 *       exists.</li>
 *   <li>Frames are remapped rather than recomputed. {@code ClassWriter(COMPUTE_FRAMES)} would resolve
 *       common superclasses through a class loader and is not usable here; frames only need their type names
 *       rewritten, because the pass never changes the shape of the stack.</li>
 * </ul>
 */
public final class PackageRelocator {

    private PackageRelocator() {
    }

    /**
     * Decides the new internal name of every class that has to move.
     *
     * @param classNames      every internal name in the jar
     * @param relocated       package prefixes (internal form, e.g. {@code net/neoforged/fml/config}) to move
     * @param shadowPrefix    namespace to move them under, e.g. {@code forbric/shadow/forgeconfigapiport}
     * @return old internal name -> new internal name, only for classes that actually move
     */
    public static Map<String, String> plan(Collection<String> classNames, Set<String> relocated,
                                           String shadowPrefix) {
        Map<String, String> plan = new LinkedHashMap<>();

        for (String name : classNames) {
            for (String pkg : relocated) {
                if (name.startsWith(pkg + "/")) {
                    plan.put(name, shadowPrefix + "/" + name);
                    break;
                }
            }
        }

        return plan;
    }

    /** Rewrites one class file against {@code plan}; returns the same bytes when nothing matched. */
    public static byte[] relocate(byte[] original, Map<String, String> plan) {
        if (plan.isEmpty()) {
            return original;
        }

        ClassNode node = new ClassNode();
        new ClassReader(original).accept(node, 0);

        boolean changed = remapClass(node, plan);

        if (!changed) {
            return original;
        }

        // 0 = no recomputation: maxs and frames are copied, only their type names were rewritten.
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);

        return writer.toByteArray();
    }

    // ---------------------------------------------------------------------------------------------------------
    // class structure
    // ---------------------------------------------------------------------------------------------------------

    private static boolean remapClass(ClassNode node, Map<String, String> plan) {
        boolean[] changed = {false};

        node.name = mapClass(node.name, plan, changed);
        node.superName = mapClass(node.superName, plan, changed);
        node.outerClass = mapClass(node.outerClass, plan, changed);
        node.nestHostClass = mapClass(node.nestHostClass, plan, changed);

        if (node.interfaces != null) {
            node.interfaces.replaceAll(name -> mapClass(name, plan, changed));
        }
        if (node.nestMembers != null) {
            node.nestMembers.replaceAll(name -> mapClass(name, plan, changed));
        }
        if (node.permittedSubclasses != null) {
            node.permittedSubclasses.replaceAll(name -> mapClass(name, plan, changed));
        }
        if (node.innerClasses != null) {
            for (InnerClassNode inner : node.innerClasses) {
                inner.name = mapClass(inner.name, plan, changed);
                inner.outerName = mapClass(inner.outerName, plan, changed);
            }
        }

        node.signature = mapSignature(node.signature, plan, changed);
        node.outerMethodDesc = mapDescriptor(node.outerMethodDesc, plan, changed);

        if (node.recordComponents != null) {
            for (var component : node.recordComponents) {
                component.descriptor = mapDescriptor(component.descriptor, plan, changed);
                component.signature = mapSignature(component.signature, plan, changed);
                remapAnnotations(component.visibleAnnotations, plan, changed);
                remapAnnotations(component.invisibleAnnotations, plan, changed);
                remapAnnotations(component.visibleTypeAnnotations, plan, changed);
                remapAnnotations(component.invisibleTypeAnnotations, plan, changed);
            }
        }
        node.sourceFile = node.sourceFile; // file names are not class identifiers

        remapAnnotations(node.visibleAnnotations, plan, changed);
        remapAnnotations(node.invisibleAnnotations, plan, changed);
        remapAnnotations(node.visibleTypeAnnotations, plan, changed);
        remapAnnotations(node.invisibleTypeAnnotations, plan, changed);
        remapAnnotationValue(node.attrs, plan, changed);

        if (node.fields != null) {
            for (FieldNode field : node.fields) {
                field.desc = mapDescriptor(field.desc, plan, changed);
                field.signature = mapSignature(field.signature, plan, changed);
                field.value = mapConstant(field.value, plan, changed);
                remapAnnotations(field.visibleAnnotations, plan, changed);
                remapAnnotations(field.invisibleAnnotations, plan, changed);
                remapAnnotations(field.visibleTypeAnnotations, plan, changed);
                remapAnnotations(field.invisibleTypeAnnotations, plan, changed);
            }
        }

        if (node.methods != null) {
            for (MethodNode method : node.methods) {
                remapMethod(node, method, plan, changed);
            }
        }

        return changed[0];
    }

    private static void remapMethod(ClassNode owner, MethodNode method, Map<String, String> plan,
                                    boolean[] changed) {
        method.desc = mapDescriptor(method.desc, plan, changed);
        method.signature = mapSignature(method.signature, plan, changed);

        if (method.exceptions != null) {
            method.exceptions.replaceAll(name -> mapClass(name, plan, changed));
        }
        if (method.parameters != null) {
            for (ParameterNode parameter : method.parameters) {
                parameter.name = parameter.name;
            }
        }
        if (method.localVariables != null) {
            for (LocalVariableNode local : method.localVariables) {
                local.desc = mapDescriptor(local.desc, plan, changed);
                local.signature = mapSignature(local.signature, plan, changed);
            }
        }
        if (method.tryCatchBlocks != null) {
            for (TryCatchBlockNode block : method.tryCatchBlocks) {
                block.type = mapClass(block.type, plan, changed);
                remapAnnotations(block.visibleTypeAnnotations, plan, changed);
                remapAnnotations(block.invisibleTypeAnnotations, plan, changed);
            }
        }

        remapAnnotations(method.visibleAnnotations, plan, changed);
        remapAnnotations(method.invisibleAnnotations, plan, changed);
        remapAnnotations(method.visibleTypeAnnotations, plan, changed);
        remapAnnotations(method.invisibleTypeAnnotations, plan, changed);
        remapAnnotations(method.visibleLocalVariableAnnotations, plan, changed);
        remapAnnotations(method.invisibleLocalVariableAnnotations, plan, changed);
        remapAnnotationValue(method.annotationDefault, plan, changed);
        remapParameterAnnotations(method.visibleParameterAnnotations, plan, changed);
        remapParameterAnnotations(method.invisibleParameterAnnotations, plan, changed);

        if (method.instructions == null) {
            return;
        }
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            remapInstruction(insn, plan, changed);
        }
    }

    private static void remapInstruction(AbstractInsnNode insn, Map<String, String> plan, boolean[] changed) {
        if (insn instanceof TypeInsnNode typed) {
            // `desc` is usually an internal name, but NEW/ANEWARRAY against an array type carries a DESCRIPTOR
            // ("[Lnet/neoforged/fml/config/ModConfig$Type;"), which the exact-name lookup would miss.
            typed.desc = mapTypeName(typed.desc, plan, changed);
        } else if (insn instanceof FieldInsnNode field) {
            field.owner = mapTypeName(field.owner, plan, changed);
            field.desc = mapDescriptor(field.desc, plan, changed);
        } else if (insn instanceof MethodInsnNode call) {
            // An OWNER is usually a plain internal name, but `arr.clone()` / `arr.length` are compiled with the
            // ARRAY descriptor as the owner ("[Lnet/neoforged/fml/config/ModConfig$Type;"). Measured 2026-11-21:
            // leaving it stale produced "Bad type on operand stack ... ModConfig$Type.values() @3: invokevirtual",
            // because the frame said shadow while the instruction still named the old array type.
            call.owner = mapTypeName(call.owner, plan, changed);
            call.desc = mapDescriptor(call.desc, plan, changed);
        } else if (insn instanceof MultiANewArrayInsnNode array) {
            array.desc = mapDescriptor(array.desc, plan, changed);
        } else if (insn instanceof LdcInsnNode ldc) {
            ldc.cst = mapConstant(ldc.cst, plan, changed);
        } else if (insn instanceof InvokeDynamicInsnNode indy) {
            indy.desc = mapDescriptor(indy.desc, plan, changed);
            indy.bsm = mapHandle(indy.bsm, plan, changed);

            if (indy.bsmArgs != null) {
                for (int i = 0; i < indy.bsmArgs.length; i++) {
                    indy.bsmArgs[i] = mapConstant(indy.bsmArgs[i], plan, changed);
                }
            }
        } else if (insn instanceof FrameNode frame) {
            // The verifier reads type names out of the stack map; leaving them stale is a VerifyError, not a
            // missing-class error, which is why this case is called out on its own.
            mapFrameEntries(frame.local, plan, changed);
            mapFrameEntries(frame.stack, plan, changed);
        }
    }

    private static void mapFrameEntries(List<Object> entries, Map<String, String> plan, boolean[] changed) {
        if (entries == null) {
            return;
        }
        for (int i = 0; i < entries.size(); i++) {
            Object entry = entries.get(i);

            if (entry instanceof String name) {
                // Frame entries are internal names, EXCEPT array types which appear as descriptors:
                // measured 2026-11-21, ConfigTracker's frame holds "[Lnet/neoforged/fml/config/ModConfig$Type;".
                // Missing that leaves a stale type name in the stack map, which surfaces as VerifyError, not as a
                // missing class.
                entries.set(i, mapTypeName(name, plan, changed));
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // values, annotations, constants
    // ---------------------------------------------------------------------------------------------------------

    private static void remapParameterAnnotations(List<AnnotationNode>[] arrays, Map<String, String> plan,
                                                  boolean[] changed) {
        if (arrays == null) {
            return;
        }
        for (List<AnnotationNode> annotations : arrays) {
            remapAnnotations(annotations, plan, changed);
        }
    }

    private static void remapAnnotations(List<? extends AnnotationNode> annotations, Map<String, String> plan,
                                         boolean[] changed) {
        if (annotations == null) {
            return;
        }
        for (AnnotationNode annotation : annotations) {
            annotation.desc = mapDescriptor(annotation.desc, plan, changed);
            remapAnnotationValue(annotation.values, plan, changed);

            if (annotation instanceof TypeAnnotationNode typed) {
                typed.typeRef = typed.typeRef;
            }
            if (annotation instanceof LocalVariableAnnotationNode local) {
                local.index = local.index;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void remapAnnotationValue(Object value, Map<String, String> plan, boolean[] changed) {
        if (value == null) {
            return;
        }

        if (value instanceof List<?> list) {
            List<Object> values = (List<Object>) list;

            for (int i = 0; i < values.size(); i++) {
                Object element = values.get(i);

                if (element instanceof AnnotationNode nested) {
                    nested.desc = mapDescriptor(nested.desc, plan, changed);
                    remapAnnotationValue(nested.values, plan, changed);
                } else {
                    values.set(i, mapConstant(element, plan, changed));
                }
            }
            return;
        }

        if (value instanceof AnnotationNode nested) {
            nested.desc = mapDescriptor(nested.desc, plan, changed);
            remapAnnotationValue(nested.values, plan, changed);
        }
    }

    private static Object mapConstant(Object value, Map<String, String> plan, boolean[] changed) {
        if (value == null) {
            return null;
        }
        if (value instanceof Type type) {
            return mapType(type, plan, changed);
        }
        if (value instanceof Handle handle) {
            return mapHandle(handle, plan, changed);
        }
        if (value instanceof ConstantDynamic dynamic) {
            return mapDynamic(dynamic, plan, changed);
        }
        if (value instanceof String text) {
            return mapStringConstant(text, plan, changed);
        }

        return value;
    }

    private static Handle mapHandle(Handle handle, Map<String, String> plan, boolean[] changed) {
        String owner = mapClass(handle.getOwner(), plan, changed);
        String desc = mapDescriptor(handle.getDesc(), plan, changed);

        if (owner.equals(handle.getOwner()) && desc.equals(handle.getDesc())) {
            return handle;
        }

        return new Handle(handle.getTag(), owner, handle.getName(), desc, handle.isInterface());
    }

    private static ConstantDynamic mapDynamic(ConstantDynamic dynamic, Map<String, String> plan,
                                              boolean[] changed) {
        String desc = mapDescriptor(dynamic.getDescriptor(), plan, changed);
        Object[] args = new Object[dynamic.getBootstrapMethodArgumentCount()];

        for (int i = 0; i < args.length; i++) {
            args[i] = mapConstant(dynamic.getBootstrapMethodArgument(i), plan, changed);
        }

        return new ConstantDynamic(dynamic.getName(), desc,
                mapHandle(dynamic.getBootstrapMethod(), plan, changed), args);
    }

    /**
     * A string constant is rewritten only when it IS a relocated class name (dotted or slashed), never when it
     * merely contains one. Substring rewriting would corrupt user-facing text and config keys; exact matching
     * still covers {@code Class.forName} and {@code getResourceAsStream} on a class name, which are the cases
     * that matter.
     */
    private static String mapStringConstant(String text, Map<String, String> plan, boolean[] changed) {
        String slashed = plan.get(text);

        if (slashed != null) {
            changed[0] = true;
            return slashed;
        }

        if (text.indexOf('.') >= 0) {
            String asInternal = text.replace('.', '/');
            String mapped = plan.get(asInternal);

            if (mapped != null) {
                changed[0] = true;
                return mapped.replace('/', '.');
            }
        }

        return text;
    }

    // ---------------------------------------------------------------------------------------------------------
    // names, descriptors, signatures
    // ---------------------------------------------------------------------------------------------------------

    private static String mapClass(String internalName, Map<String, String> plan, boolean[] changed) {
        if (internalName == null) {
            return null;
        }
        String mapped = plan.get(internalName);

        if (mapped != null) {
            changed[0] = true;
            return mapped;
        }

        return internalName;
    }

    /** A name that is EITHER an internal name or an array descriptor, depending on where it came from. */
    private static String mapTypeName(String name, Map<String, String> plan, boolean[] changed) {
        if (name == null) {
            return null;
        }
        return name.startsWith("[") ? mapDescriptor(name, plan, changed) : mapClass(name, plan, changed);
    }

    private static Type mapType(Type type, Map<String, String> plan, boolean[] changed) {
        switch (type.getSort()) {
            case Type.ARRAY:
                Type element = mapType(type.getElementType(), plan, changed);
                return element == type.getElementType() ? type : Type.getType(
                        "[".repeat(type.getDimensions()) + element.getDescriptor());
            case Type.OBJECT:
                String mapped = plan.get(type.getInternalName());
                if (mapped != null) {
                    changed[0] = true;
                    return Type.getObjectType(mapped);
                }
                return type;
            case Type.METHOD:
                Type[] arguments = type.getArgumentTypes();
                Type result = mapType(type.getReturnType(), plan, changed);
                boolean argumentsChanged = false;

                for (int i = 0; i < arguments.length; i++) {
                    Type mappedArgument = mapType(arguments[i], plan, changed);
                    if (mappedArgument != arguments[i]) {
                        arguments[i] = mappedArgument;
                        argumentsChanged = true;
                    }
                }

                return argumentsChanged || result != type.getReturnType()
                        ? Type.getMethodType(result, arguments)
                        : type;
            default:
                return type;
        }
    }

    private static String mapDescriptor(String descriptor, Map<String, String> plan, boolean[] changed) {
        if (descriptor == null || descriptor.indexOf('L') < 0) {
            return descriptor;
        }
        return mapType(Type.getType(descriptor), plan, changed).getDescriptor();
    }

    /**
     * Rewrites the class names inside a generic signature.
     *
     * <p>A signature is not a descriptor: it can contain type variables ({@code TT;}), nested type arguments and
     * inner-class suffixes ({@code Lpkg/Outer<TT;>.Inner;}). Parsing it with the descriptor parser corrupts those,
     * so this walks it character by character and only touches the {@code L...;} class-name segments.
     */
    static String mapSignature(String signature, Map<String, String> plan, boolean[] changed) {
        if (signature == null || signature.indexOf('L') < 0) {
            return signature;
        }

        StringBuilder out = new StringBuilder(signature.length() + 16);
        int i = 0;

        while (i < signature.length()) {
            char c = signature.charAt(i);

            if (c != 'L') {
                out.append(c);
                i++;
                continue;
            }

            // L <class name, possibly with .Inner and <type args>> ;
            int start = i + 1;
            int j = start;

            while (j < signature.length()) {
                char d = signature.charAt(j);

                if (d == '<' || d == ';' || d == '.') {
                    break;
                }
                j++;
            }

            String className = signature.substring(start, j);
            String mapped = plan.get(className);

            if (mapped != null) {
                changed[0] = true;
                out.append('L').append(mapped);
            } else {
                out.append('L').append(className);
            }
            i = j;

            // Copy whatever follows: type arguments (recursively mapped), '.', ';'.
            while (i < signature.length()) {
                char d = signature.charAt(i);

                if (d == '<') {
                    int depth = 0;
                    int begin = i;

                    for (; i < signature.length(); i++) {
                        char e = signature.charAt(i);

                        if (e == '<') {
                            depth++;
                        } else if (e == '>') {
                            depth--;
                            if (depth == 0) {
                                i++;
                                break;
                            }
                        }
                    }
                    out.append(mapSignature(signature.substring(begin, i), plan, changed));
                } else if (d == '.') {
                    out.append('.');
                    i++;

                    int innerStart = i;
                    while (i < signature.length() && signature.charAt(i) != '<' && signature.charAt(i) != ';'
                            && signature.charAt(i) != '.') {
                        i++;
                    }
                    out.append(signature, innerStart, i);
                } else if (d == ';') {
                    out.append(';');
                    i++;
                    break;
                } else {
                    out.append(d);
                    i++;
                }
            }
        }

        return out.toString();
    }

    /**
     * Whether a class belongs to a host API tree: {@code net/neoforged/...} (NeoForge's own API, including the FML
     * config API the loader also ships) or {@code net/minecraftforge/...} (the Forge-named compatibility tree).
     *
     * <p>A jar that emulates the host API ships these trees WHOLE - the measured sample carries 96 classes, of which
     * {@code net/neoforged/**} and {@code net/minecraftforge/**} are the entire emulation. Moving only the packages
     * that happen to collide with the host splits the tree in two: {@code ModConfigSpec} keeps implementing the
     * HOST's {@code IConfigSpec} while the relocated API asks for the shadow one, and the mismatch surfaces as
     * {@code VerifyError: Bad type on operand stack} at the first call - measured 2026-11-21 on armorstatues.
     *
     * <p>So an emulation jar moves its whole host API tree, and every other mod's references to those names follow
     * through {@link ShadowRelocation}.
     */
    static boolean isHostApiNamespace(String internalName) {
        return internalName.startsWith("net/neoforged/") || internalName.startsWith("net/minecraftforge/");
    }

    /** Every class name in the jar, so {@link #plan} can decide what moves. */
    static Set<String> classNames(Collection<String> relativePaths) {        Set<String> names = new TreeSet<>();

        for (String path : relativePaths) {
            if (path.endsWith(".class") && !path.startsWith("META-INF/") && !path.contains("module-info")) {
                names.add(path.substring(0, path.length() - ".class".length()));
            }
        }

        return names;
    }

    /** Packages (internal form) that the given classes live in. */
    static Set<String> packagesOf(Collection<String> classNames) {
        Set<String> packages = new TreeSet<>();

        for (String name : classNames) {
            int slash = name.lastIndexOf('/');

            if (slash > 0) {
                packages.add(name.substring(0, slash));
            }
        }

        return packages;
    }

    /** Only for tests: every reference to a relocated name that survived a relocation pass. */
    static List<String> leftoverReferences(byte[] bytes, Map<String, String> plan) {
        List<String> leftovers = new ArrayList<>();
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);

        for (String oldName : plan.keySet()) {
            if (node.name.equals(oldName)) {
                leftovers.add("this class: " + oldName);
            }
            if (oldName.equals(node.superName)) {
                leftovers.add("super: " + oldName);
            }
            if (node.interfaces != null && node.interfaces.contains(oldName)) {
                leftovers.add("interface: " + oldName);
            }
        }

        if (node.methods != null) {
            for (MethodNode method : node.methods) {
                if (method.instructions == null) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode call && plan.containsKey(call.owner)) {
                        leftovers.add(method.name + " calls " + call.owner);
                    }
                    if (insn instanceof FieldInsnNode field && plan.containsKey(field.owner)) {
                        leftovers.add(method.name + " reads " + field.owner);
                    }
                    if (insn instanceof TypeInsnNode typed && plan.containsKey(typed.desc)) {
                        leftovers.add(method.name + " touches " + typed.desc);
                    }
                }
            }
        }

        return leftovers;
    }
}
