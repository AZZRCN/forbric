package dev.toolkit.core;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lazy object-graph node. Children are materialised on demand, which is what
 * keeps a {@code ServerLevel} from being walked eagerly.
 *
 * <p>Guards, in one place: maximum depth, maximum children per node, a global
 * node budget, string truncation, and identity-based cycle detection along the
 * current ancestor chain (shared objects may appear twice in different
 * branches, but a cycle cannot recurse).
 */
public final class GraphNode {

    private final GraphWalker walker;
    private final GraphNode parent;
    private final Segment segment;
    private final Object value;
    private final Class<?> declaredType;
    private final Field field;
    private final Object mapKeyObject;
    private final int depth;
    private final String note;

    private List<GraphNode> children;
    private boolean expanded;

    GraphNode(GraphWalker walker, GraphNode parent, Segment segment, Object value,
            Class<?> declaredType, Field field, Object mapKeyObject, int depth, String note) {
        this.walker = walker;
        this.parent = parent;
        this.segment = segment;
        this.value = value;
        this.declaredType = declaredType == null ? (value == null ? Object.class : value.getClass()) : declaredType;
        this.field = field;
        this.mapKeyObject = mapKeyObject;
        this.depth = depth;
        this.note = note;
    }

    public GraphWalker walker() {
        return this.walker;
    }

    public GraphNode parent() {
        return this.parent;
    }

    public Segment segment() {
        return this.segment;
    }

    public Object value() {
        return this.value;
    }

    public Class<?> declaredType() {
        return this.declaredType;
    }

    public Field field() {
        return this.field;
    }

    /**
     * The live object used as this node's Map key, or {@code null} when the node
     * is not a map entry. Exposed so a caller can search the tree by key identity
     * (e.g. "the entry keyed by this UUID") without re-implementing the walk.
     */
    public Object mapKey() {
        return this.mapKeyObject;
    }

    public int depth() {
        return this.depth;
    }

    public String note() {
        return this.note;
    }

    public String path() {
        List<Segment> segments = segments();
        StringBuilder out = new StringBuilder();
        for (Segment s : segments) {
            if (s.kind.equals(Segment.FIELD)) {
                if (out.length() > 0) {
                    out.append('.');
                }
                out.append(s.field);
            } else {
                out.append(s.display());
            }
        }
        return out.toString();
    }

    public List<Segment> segments() {
        List<Segment> out = new ArrayList<>();
        for (GraphNode cursor = this; cursor != null; cursor = cursor.parent) {
            if (cursor.segment != null) {
                out.add(cursor.segment);
            }
        }
        Collections.reverse(out);
        return out;
    }

    public String displayLabel() {
        if (this.segment == null) {
            return Values.simpleType(this.declaredType);
        }
        String name = this.segment.display();
        String type = Values.simpleType(this.declaredType);
        return name + " : " + type;
    }

    public String displayValue() {
        return Values.render(this.value, this.walker.maxString());
    }

    public boolean hasChildren() {
        if (ValueKind.isLeafValue(this.value)) {
            return false;
        }
        ValueKind kind = ValueKind.of(this.value);
        if (kind == ValueKind.ARRAY || kind == ValueKind.LIST || kind == ValueKind.MAP) {
            return ValueKind.sizeOf(this.value) > 0;
        }
        return kind == ValueKind.OBJECT && !GraphWalker.isOpaque(this.value.getClass());
    }

    public List<GraphNode> children() {
        if (!this.expanded) {
            this.expanded = true;
            this.children = buildChildren();
        }
        return this.children;
    }

    /** True when {@link #write(String)} can address this node's value. */
    public boolean editable() {
        if (this.segment == null) {
            return false;
        }
        return Values.isEditableType(editType());
    }

    public Class<?> editType() {
        if (this.field != null) {
            return this.field.getType();
        }
        if (this.segment != null && this.segment.kind.equals(Segment.INDEX)) {
            if (this.parent != null && this.parent.value != null && this.parent.value.getClass().isArray()) {
                return this.parent.value.getClass().getComponentType();
            }
            if (this.value != null) {
                return this.value.getClass();
            }
            return Object.class;
        }
        if (this.value != null) {
            return this.value.getClass();
        }
        return Object.class;
    }

    /** Parses {@code text} as this node's own type, writes it, and re-reads. */
    public WriteOutcome write(String text) {
        if (this.segment == null || this.parent == null) {
            return WriteOutcome.failure("root node is not writable");
        }
        Class<?> type = editType();
        Object parsed;
        try {
            parsed = Values.parse(text, Values.unbox(type));
        } catch (RuntimeException badValue) {
            return WriteOutcome.failure("not a " + Values.typeName(type) + ": " + badValue.getMessage());
        }

        if (this.segment.kind.equals(Segment.FIELD)) {
            if (this.field == null) {
                return WriteOutcome.failure("no field resolved");
            }
            try {
                ReflectAccess.WriteResult result = ReflectAccess.write(this.parent.value, this.field, parsed);
                return WriteOutcome.success("wrote via " + result.mechanism()
                        + " before=" + Values.render(result.before(), 80)
                        + " after=" + Values.render(result.after(), 80),
                        result.mechanism());
            } catch (RuntimeException failure) {
                return WriteOutcome.failure(failure.getMessage());
            }
        }

        try {
            if (this.segment.kind.equals(Segment.INDEX)) {
                Object container = this.parent.value;
                if (container.getClass().isArray()) {
                    Array.set(container, this.segment.index, parsed);
                } else if (container instanceof List<?> raw) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) raw;
                    list.set(this.segment.index, parsed);
                } else {
                    return WriteOutcome.failure("parent is not an array or List");
                }
            } else if (this.segment.kind.equals(Segment.MAP_KEY)) {
                if (!(this.parent.value instanceof Map<?, ?> raw)) {
                    return WriteOutcome.failure("parent is not a Map");
                }
                @SuppressWarnings("unchecked")
                Map<Object, Object> map = (Map<Object, Object>) raw;
                map.put(this.mapKeyObject, parsed);
            } else {
                return WriteOutcome.failure("unknown segment kind " + this.segment.kind);
            }
            return WriteOutcome.success("wrote container element; new value=" + Values.render(parsed, 80), "container");
        } catch (RuntimeException failure) {
            return WriteOutcome.failure(String.valueOf(failure.getMessage()));
        }
    }

    private List<GraphNode> buildChildren() {
        List<GraphNode> out = new ArrayList<>();
        Object current = this.value;
        if (current == null) {
            return out;
        }
        if (this.depth >= this.walker.maxDepth()) {
            return out;
        }
        if (!this.walker.reserveNode()) {
            return out;
        }

        ValueKind kind = ValueKind.of(current);
        int limit = this.walker.maxChildren();
        switch (kind) {
            case ARRAY -> {
                int length = Array.getLength(current);
                int shown = Math.min(length, limit);
                for (int i = 0; i < shown; i++) {
                    Object element;
                    try {
                        element = Array.get(current, i);
                    } catch (Throwable failure) {
                        element = null;
                    }
                    out.add(child(Segment.index(i), element, current.getClass().getComponentType(), null, null));
                }
            }
            case LIST -> {
                List<?> list = (List<?>) current;
                int shown = Math.min(list.size(), limit);
                for (int i = 0; i < shown; i++) {
                    Object element;
                    try {
                        element = list.get(i);
                    } catch (Throwable failure) {
                        element = null;
                    }
                    out.add(child(Segment.index(i), element, element == null ? Object.class : element.getClass(), null, null));
                }
            }
            case MAP -> {
                Map<?, ?> map = (Map<?, ?>) current;
                int shown = Math.min(map.size(), limit);
                int i = 0;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (i++ >= shown) {
                        break;
                    }
                    Object key = entry.getKey();
                    Object element = entry.getValue();
                    String keyText = key instanceof String text ? text : Values.render(key, 40);
                    Segment seg = Segment.mapKey(keyText, key == null ? "null" : key.getClass().getName());
                    out.add(child(seg, element, element == null ? Object.class : element.getClass(), null, key));
                }
            }
            case OBJECT -> {
                if (GraphWalker.isOpaque(current.getClass())) {
                    return out;
                }
                if (parentIsAncestor(current)) {
                    return out;
                }
                List<Field> fields = new ArrayList<>();
                for (Class<?> cursor = current.getClass(); cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
                    for (Field candidate : cursor.getDeclaredFields()) {
                        if (candidate.isSynthetic()) {
                            continue;
                        }
                        if (Modifier.isStatic(candidate.getModifiers()) && !this.walker.includeStatic()) {
                            continue;
                        }
                        fields.add(candidate);
                    }
                }
                fields.sort(Comparator.comparing(Field::getName));
                for (Field candidate : fields) {
                    if (out.size() >= limit) {
                        break;
                    }
                    Object fieldValue;
                    String fieldNote = null;
                    try {
                        fieldValue = ReflectAccess.read(current, candidate);
                    } catch (Throwable failure) {
                        fieldValue = null;
                        fieldNote = "unreadable: " + failure.getClass().getSimpleName();
                    }
                    out.add(new GraphNode(this.walker, this, Segment.field(candidate.getName()), fieldValue,
                            candidate.getType(), candidate, null, this.depth + 1, fieldNote));
                }
            }
            default -> {
                // leaf
            }
        }
        return out;
    }

    private GraphNode child(Segment segment, Object value, Class<?> type, Field field, Object mapKey) {
        return new GraphNode(this.walker, this, segment, value, type, field, mapKey, this.depth + 1, null);
    }

    private boolean parentIsAncestor(Object candidate) {
        for (GraphNode cursor = this.parent; cursor != null; cursor = cursor.parent) {
            if (cursor.value == candidate) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return path() + " = " + displayValue();
    }

    public record WriteOutcome(boolean ok, String message, String mechanism) {
        public static WriteOutcome success(String message, String mechanism) {
            return new WriteOutcome(true, message, mechanism);
        }

        public static WriteOutcome failure(String message) {
            return new WriteOutcome(false, message, "none");
        }
    }
}
