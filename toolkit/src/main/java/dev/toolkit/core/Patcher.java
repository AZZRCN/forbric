package dev.toolkit.core;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Applies a {@link PatchRecord} to a live root object. */
public final class Patcher {

    public record ApplyResult(boolean ok, String message, String mechanism) {
        public static ApplyResult ok(String message, String mechanism) {
            return new ApplyResult(true, message, mechanism);
        }

        public static ApplyResult fail(String message) {
            return new ApplyResult(false, message, "none");
        }
    }

    private Patcher() {}

    public static ApplyResult apply(Object root, PatchRecord patch) {
        return apply(root, patch, List.of());
    }

    /**
     * Applies the value, then the patch's invalidations in order.
     *
     * <p>{@code context} is the set of live objects a hook's parameters may be
     * filled from (in the game: the server players). A hook that cannot be bound
     * or throws fails the patch, because a write whose derived effect never ran
     * is not an applied patch.
     */
    public static ApplyResult apply(Object root, PatchRecord patch, List<Object> context) {
        if (root == null) {
            return ApplyResult.fail("no live root for " + patch.rootKind + ":" + patch.rootId);
        }
        if (patch.path == null || patch.path.isEmpty()) {
            return ApplyResult.fail("patch has an empty path");
        }
        Object parent;
        try {
            parent = navigate(root, patch.path, patch.path.size() - 1);
        } catch (RuntimeException failure) {
            return ApplyResult.fail("cannot navigate to parent: " + failure.getMessage());
        }
        Segment last = patch.path.get(patch.path.size() - 1);
        Class<?> targetType = targetType(parent, last, patch.valueType);
        Object value;
        try {
            value = Values.parse(patch.value, targetType);
        } catch (RuntimeException failure) {
            return ApplyResult.fail("value '" + patch.value + "' is not a " + Values.typeName(targetType)
                    + ": " + failure.getMessage());
        }

        String written;
        String mechanism;
        try {
            if (last.kind.equals(Segment.FIELD) && parent.getClass().isRecord()) {
                // A record component is immutable: VarHandle SET is unsupported and
                // Unsafe.objectFieldOffset refuses record classes outright
                // ("can't get field offset on a record class"). The only honest
                // write is to rebuild the record through its canonical constructor
                // and store the rebuilt instance in its owner (recursively, for a
                // record nested inside a record).
                Object before = navigate(root, patch.path, patch.path.size());
                Object newRoot = rewriteRecords(root, patch.path, 0, value);
                if (newRoot != root) {
                    return ApplyResult.fail("root is a record; cannot replace it in place");
                }
                Object after = navigate(root, patch.path, patch.path.size());
                written = "record component " + last.field + " before=" + Values.render(before, 80)
                        + " after=" + Values.render(after, 80);
                mechanism = "record rebuild";
            } else if (last.kind.equals(Segment.FIELD)) {
                Field field = ReflectAccess.findField(parent.getClass(), last.field);
                if (field == null) {
                    return ApplyResult.fail("no field " + last.field + " on " + parent.getClass().getName());
                }
                ReflectAccess.WriteResult result = ReflectAccess.write(parent, field, value);
                written = "field " + last.field + " before=" + Values.render(result.before(), 80)
                        + " after=" + Values.render(result.after(), 80);
                mechanism = result.mechanism();
            } else if (last.kind.equals(Segment.INDEX)) {
                if (parent.getClass().isArray()) {
                    Array.set(parent, last.index, value);
                    written = "array index " + last.index + " = " + Values.render(value, 80);
                    mechanism = "array";
                } else if (parent instanceof List<?> raw) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) raw;
                    list.set(last.index, value);
                    written = "list index " + last.index + " = " + Values.render(value, 80);
                    mechanism = "list";
                } else {
                    return ApplyResult.fail("parent is neither array nor List");
                }
            } else if (last.kind.equals(Segment.MAP_KEY)) {
                if (!(parent instanceof Map<?, ?> raw)) {
                    return ApplyResult.fail("parent is not a Map");
                }
                @SuppressWarnings("unchecked")
                Map<Object, Object> map = (Map<Object, Object>) raw;
                Object key = parseKey(last.mapKey, last.mapKeyType);
                map.put(key, value);
                written = "map key '" + last.mapKey + "' = " + Values.render(value, 80);
                mechanism = "map";
            } else {
                return ApplyResult.fail("unknown segment kind " + last.kind);
            }
        } catch (RuntimeException failure) {
            return ApplyResult.fail(failure.getMessage());
        }

        List<String> hooks = new ArrayList<>();
        if (patch.afterApply != null) {
            for (String hook : patch.afterApply) {
                Invocation.Result invoked = Invocation.invokeByName(root, hook, context);
                if (!invoked.ok()) {
                    return ApplyResult.fail(written + "; invalidation '" + hook + "' failed: "
                            + invoked.message());
                }
                hooks.add(invoked.signature());
            }
        }
        String message = written + (hooks.isEmpty() ? "" : "; hooks=" + String.join(", ", hooks));
        return ApplyResult.ok(message, mechanism);
    }

    /**
     * Walks {@code path} and writes {@code value}; if the node holding the final
     * field is a record, rebuilds that record (and every record above it) through
     * the canonical constructor. Non-record owners are written normally, so a
     * record leaf at any depth ends up stored in the first mutable owner.
     *
     * @return the possibly-replaced {@code node} (identity for non-record nodes)
     */
    private static Object rewriteRecords(Object node, List<Segment> path, int index, Object value) {
        Segment segment = path.get(index);
        if (index == path.size() - 1) {
            if (segment.kind.equals(Segment.FIELD) && node.getClass().isRecord()) {
                return rebuildRecord(node, segment.field, value);
            }
            writeSegment(node, segment, value);
            return node;
        }
        Object child = readSegment(node, segment);
        if (child == null) {
            throw new IllegalStateException("null while descending at " + segment.display());
        }
        Object rewritten = rewriteRecords(child, path, index + 1, value);
        if (rewritten != child) {
            if (segment.kind.equals(Segment.FIELD) && node.getClass().isRecord()) {
                return rebuildRecord(node, segment.field, rewritten);
            }
            writeSegment(node, segment, rewritten);
        }
        return node;
    }

    private static Object readSegment(Object node, Segment segment) {
        return switch (segment.kind) {
            case Segment.FIELD -> {
                Field field = ReflectAccess.findField(node.getClass(), segment.field);
                if (field == null) {
                    throw new IllegalStateException("no field " + segment.field + " on "
                            + node.getClass().getName());
                }
                yield ReflectAccess.read(node, field);
            }
            case Segment.INDEX -> {
                if (node.getClass().isArray()) {
                    yield Array.get(node, segment.index);
                }
                if (node instanceof List<?> list) {
                    yield list.get(segment.index);
                }
                throw new IllegalStateException("not an array/List at " + segment.display());
            }
            case Segment.MAP_KEY -> {
                if (!(node instanceof Map<?, ?> map)) {
                    throw new IllegalStateException("not a Map at " + segment.display());
                }
                yield map.get(parseKey(segment.mapKey, segment.mapKeyType));
            }
            default -> throw new IllegalStateException("unknown segment " + segment.kind);
        };
    }

    private static void writeSegment(Object node, Segment segment, Object value) {
        switch (segment.kind) {
            case Segment.FIELD -> {
                Field field = ReflectAccess.findField(node.getClass(), segment.field);
                if (field == null) {
                    throw new IllegalStateException("no field " + segment.field + " on "
                            + node.getClass().getName());
                }
                ReflectAccess.write(node, field, value);
            }
            case Segment.INDEX -> {
                if (node.getClass().isArray()) {
                    Array.set(node, segment.index, value);
                } else if (node instanceof List<?> raw) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) raw;
                    list.set(segment.index, value);
                } else {
                    throw new IllegalStateException("not an array/List at " + segment.display());
                }
            }
            case Segment.MAP_KEY -> {
                if (!(node instanceof Map<?, ?> raw)) {
                    throw new IllegalStateException("not a Map at " + segment.display());
                }
                @SuppressWarnings("unchecked")
                Map<Object, Object> map = (Map<Object, Object>) raw;
                map.put(parseKey(segment.mapKey, segment.mapKeyType), value);
            }
            default -> throw new IllegalStateException("unknown segment " + segment.kind);
        }
    }

    private static Object rebuildRecord(Object record, String component, Object newValue) {
        try {
            Class<?> type = record.getClass();
            java.lang.reflect.RecordComponent[] components = type.getRecordComponents();
            Class<?>[] types = new Class<?>[components.length];
            Object[] args = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                args[i] = components[i].getName().equals(component)
                        ? newValue : components[i].getAccessor().invoke(record);
            }
            java.lang.reflect.Constructor<?> constructor = type.getDeclaredConstructor(types);
            constructor.setAccessible(true);
            return constructor.newInstance(args);
        } catch (ReflectiveOperationException failure) {
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException wrapped
                    ? wrapped.getTargetException() : failure;
            throw new IllegalStateException("record rebuild of " + record.getClass().getName()
                    + " failed: " + cause, cause);
        }
    }

    public static Object navigate(Object root, List<Segment> path, int count) {
        Object current = root;
        for (int i = 0; i < count; i++) {
            Segment segment = path.get(i);
            if (current == null) {
                throw new IllegalStateException("null while descending at " + segment.display());
            }
            switch (segment.kind) {
                case Segment.FIELD -> {
                    Field field = ReflectAccess.findField(current.getClass(), segment.field);
                    if (field == null) {
                        throw new IllegalStateException("no field " + segment.field + " on " + current.getClass().getName());
                    }
                    current = ReflectAccess.read(current, field);
                }
                case Segment.INDEX -> {
                    if (current.getClass().isArray()) {
                        current = Array.get(current, segment.index);
                    } else if (current instanceof List<?> list) {
                        current = list.get(segment.index);
                    } else {
                        throw new IllegalStateException("not an array/List at " + segment.display());
                    }
                }
                case Segment.MAP_KEY -> {
                    if (!(current instanceof Map<?, ?> map)) {
                        throw new IllegalStateException("not a Map at " + segment.display());
                    }
                    Object key = parseKey(segment.mapKey, segment.mapKeyType);
                    current = map.get(key);
                }
                default -> throw new IllegalStateException("unknown segment " + segment.kind);
            }
        }
        return current;
    }

    private static Class<?> targetType(Object parent, Segment last, String declaredType) {
        try {
            return classFor(declaredType);
        } catch (Throwable ignored) {
            // Fall back to the live value's type.
        }
        if (last.kind.equals(Segment.INDEX) && parent != null && parent.getClass().isArray()) {
            return parent.getClass().getComponentType();
        }
        Object existing = null;
        try {
            existing = navigate(parent, List.of(last), 1);
        } catch (RuntimeException ignored) {
            // no element
        }
        return existing == null ? Object.class : existing.getClass();
    }

    public static Class<?> classFor(String name) throws ClassNotFoundException {
        return switch (name) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "void" -> void.class;
            default -> Class.forName(name);
        };
    }

    private static Object parseKey(String rendered, String typeName) {
        if (rendered == null) {
            return null;
        }
        if (typeName == null || typeName.equals("java.lang.String") || typeName.equals("null")) {
            return rendered;
        }
        if (typeName.equals("java.util.UUID")) {
            return UUID.fromString(rendered);
        }
        Class<?> type;
        try {
            type = classFor(typeName);
        } catch (Throwable failure) {
            return rendered;
        }
        return Values.parse(rendered, Values.unbox(type));
    }
}
