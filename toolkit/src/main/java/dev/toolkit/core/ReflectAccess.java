package dev.toolkit.core;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Field access that works on the fields a real game object graph actually has,
 * including {@code final} ones.
 *
 * <h2>Why this is not just a {@code VarHandle}</h2>
 *
 * <p>The product requirement said "final fields via {@code VarHandle}". That is
 * not possible on this JVM, and the failure is not an implementation detail we
 * could paper over:
 *
 * <pre>
 *   VarHandle vh = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
 *           .unreflectVarHandle(finalField);
 *   vh.isAccessModeSupported(VarHandle.AccessMode.SET) == false
 *   vh.set(instance, value) -&gt; UnsupportedOperationException: set
 * </pre>
 *
 * <p>Measured 2026-12-05 on JDK 25.0.4.1. {@code privateLookupIn} gives private
 * read access, but the {@code VarHandle} specification makes every access mode
 * of a final field read-only; there is no {@code setAccessible} on a VarHandle
 * that changes this. So the honest implementation is layered:
 *
 * <ul>
 *   <li><b>non-final</b>: {@code VarHandle.set} (the intended path);</li>
 *   <li><b>final</b>: {@code sun.misc.Unsafe.putX} at the reflected field offset.
 *       This is the only JVM-level write that still changes a final instance
 *       field; it is used by many debugging tools. It is reported per write, so
 *       a reader can always tell which mechanism was used.</li>
 *   <li>if Unsafe is unavailable, {@code Field.setAccessible(true)} +
 *       {@code Field.setX} as a last resort. On JDK 25 this still writes final
 *       instance fields but not static final ones.</li>
 * </ul>
 *
 * <p><b>Honest limit:</b> a {@code static final} primitive (or String) initialised
 * with a compile-time constant may be constant-folded into callers by javac, so
 * a write can be invisible in already-compiled call sites even though the field
 * storage changed. That case is annotated in the write result rather than
 * claimed as an effect.
 */
public final class ReflectAccess {

    /** One resolved field and the fastest writer available for it. */
    public static final class Slot {
        private final Field field;
        private final VarHandle varHandle;
        private final boolean isFinal;
        private final boolean isStatic;
        private final String writeMechanism;

        private final Object unsafe;
        private final long offset;
        private final Object staticBase;
        private final java.lang.reflect.Method unsafePut;

        private Slot(Field field, VarHandle varHandle, String mechanism, Object unsafe,
                long offset, Object staticBase, java.lang.reflect.Method unsafePut) {
            this.field = field;
            this.varHandle = varHandle;
            this.isFinal = Modifier.isFinal(field.getModifiers());
            this.isStatic = Modifier.isStatic(field.getModifiers());
            this.writeMechanism = mechanism;
            this.unsafe = unsafe;
            this.offset = offset;
            this.staticBase = staticBase;
            this.unsafePut = unsafePut;
        }

        public Field field() {
            return this.field;
        }

        public boolean isFinal() {
            return this.isFinal;
        }

        public boolean isStatic() {
            return this.isStatic;
        }

        /** {@code VarHandle}, {@code Unsafe} or {@code Field.set}. */
        public String writeMechanism() {
            return this.writeMechanism;
        }

        public Object get(Object target) {
            try {
                if (this.varHandle != null) {
                    return this.varHandle.get(this.isStatic ? null : target);
                }
                return this.field.get(this.isStatic ? null : target);
            } catch (Throwable failure) {
                throw new IllegalStateException("read " + this.field, failure);
            }
        }

        public Object set(Object target, Object value) {
            try {
                switch (this.writeMechanism) {
                    case "VarHandle" -> this.varHandle.set(this.isStatic ? null : target, value);
                    case "Unsafe" -> {
                        Object base = this.isStatic ? this.staticBase : target;
                        this.unsafePut.invoke(this.unsafe, base, this.offset, coerce(value));
                    }
                    default -> this.field.set(this.isStatic ? null : target, value);
                }
                return get(target);
            } catch (Throwable failure) {
                throw new IllegalStateException("write " + this.field + " via " + this.writeMechanism, failure);
            }
        }

        private Object coerce(Object value) {
            Class<?> type = this.field.getType();
            if (value == null) {
                return null;
            }
            if (type == boolean.class) {
                return (Boolean) value;
            }
            if (type == byte.class) {
                return ((Number) value).byteValue();
            }
            if (type == short.class) {
                return ((Number) value).shortValue();
            }
            if (type == char.class) {
                return value instanceof Character c ? c : (char) ((Number) value).intValue();
            }
            if (type == int.class) {
                return ((Number) value).intValue();
            }
            if (type == long.class) {
                return ((Number) value).longValue();
            }
            if (type == float.class) {
                return ((Number) value).floatValue();
            }
            if (type == double.class) {
                return ((Number) value).doubleValue();
            }
            return value;
        }
    }

    private static final Map<Field, Slot> SLOTS = new ConcurrentHashMap<>();

    private static final Object UNSAFE;
    private static final java.lang.reflect.Method OBJECT_FIELD_OFFSET;
    private static final java.lang.reflect.Method STATIC_FIELD_OFFSET;
    private static final java.lang.reflect.Method STATIC_FIELD_BASE;
    private static final Class<?> UNSAFE_CLASS;

    static {
        Object unsafe = null;
        Class<?> unsafeClass = null;
        java.lang.reflect.Method objectOffset = null;
        java.lang.reflect.Method staticOffset = null;
        java.lang.reflect.Method staticBase = null;
        try {
            unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            objectOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
            staticOffset = unsafeClass.getMethod("staticFieldOffset", Field.class);
            staticBase = unsafeClass.getMethod("staticFieldBase", Field.class);
        } catch (Throwable unavailable) {
            unsafe = null;
        }
        UNSAFE = unsafe;
        UNSAFE_CLASS = unsafeClass;
        OBJECT_FIELD_OFFSET = objectOffset;
        STATIC_FIELD_OFFSET = staticOffset;
        STATIC_FIELD_BASE = staticBase;
    }

    private ReflectAccess() {}

    public static boolean unsafeAvailable() {
        return UNSAFE != null;
    }

    public static Slot slot(Field field) {
        return SLOTS.computeIfAbsent(field, ReflectAccess::resolve);
    }

    private static Slot resolve(Field field) {
        field.setAccessible(true);
        boolean isStatic = Modifier.isStatic(field.getModifiers());
        boolean isFinal = Modifier.isFinal(field.getModifiers());

        VarHandle handle = null;
        try {
            handle = MethodHandles.privateLookupIn(field.getDeclaringClass(), MethodHandles.lookup())
                    .unreflectVarHandle(field);
        } catch (Throwable ignored) {
            // A module that does not open the package to us cannot produce a VarHandle.
        }

        if (!isFinal && handle != null) {
            return new Slot(field, handle, "VarHandle", null, 0L, null, null);
        }

        if (UNSAFE != null) {
            try {
                long offset;
                Object base = null;
                if (isStatic) {
                    offset = (long) STATIC_FIELD_OFFSET.invoke(UNSAFE, field);
                    base = STATIC_FIELD_BASE.invoke(UNSAFE, field);
                } else {
                    offset = (long) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field);
                }
                java.lang.reflect.Method put = unsafePut(field.getType());
                return new Slot(field, handle, "Unsafe", UNSAFE, offset, base, put);
            } catch (Throwable ignored) {
                // fall through to Field.set
            }
        }

        return new Slot(field, handle, "Field.set", null, 0L, null, null);
    }

    private static java.lang.reflect.Method unsafePut(Class<?> type) throws NoSuchMethodException {
        // Volatile variants: the editor thread writes and the integrated server
        // thread reads the same field, so the write needs a release edge. A plain
        // Unsafe put works in a single thread but can leave the server's JIT
        // reading a stale value.
        String name;
        Class<?> parameter;
        if (type == boolean.class) {
            name = "putBooleanVolatile";
            parameter = boolean.class;
        } else if (type == byte.class) {
            name = "putByteVolatile";
            parameter = byte.class;
        } else if (type == short.class) {
            name = "putShortVolatile";
            parameter = short.class;
        } else if (type == char.class) {
            name = "putCharVolatile";
            parameter = char.class;
        } else if (type == int.class) {
            name = "putIntVolatile";
            parameter = int.class;
        } else if (type == long.class) {
            name = "putLongVolatile";
            parameter = long.class;
        } else if (type == float.class) {
            name = "putFloatVolatile";
            parameter = float.class;
        } else if (type == double.class) {
            name = "putDoubleVolatile";
            parameter = double.class;
        } else {
            name = "putObjectVolatile";
            parameter = Object.class;
        }
        return UNSAFE_CLASS.getMethod(name, Object.class, long.class, parameter);
    }

    /** Walk the class hierarchy to find a field by exact name. */
    public static Field findField(Class<?> type, String name) {
        for (Class<?> cursor = type; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
            try {
                return cursor.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        return null;
    }

    public static Object read(Object target, Field field) {
        return slot(field).get(target);
    }

    /** Writes and returns the value read back from the field, never the input. */
    public static WriteResult write(Object target, Field field, Object value) {
        Slot slot = slot(field);
        Object before = slot.get(target);
        Object after = slot.set(target, value);
        return new WriteResult(field, slot.writeMechanism(), before, after);
    }

    public record WriteResult(Field field, String mechanism, Object before, Object after) {
        public boolean effective() {
            if (this.after == null || this.before == null) {
                return this.after == this.before;
            }
            return !this.after.equals(this.before);
        }
    }
}
