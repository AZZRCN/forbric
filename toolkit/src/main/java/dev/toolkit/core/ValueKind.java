package dev.toolkit.core;

import java.lang.reflect.Array;
import java.util.List;
import java.util.Map;

/** How a value is presented and which children it has. */
public enum ValueKind {
    NULL,
    PRIMITIVE,
    STRING,
    ENUM,
    ARRAY,
    LIST,
    MAP,
    OBJECT;

    public static ValueKind of(Object value) {
        if (value == null) {
            return NULL;
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return ARRAY;
        }
        if (value instanceof List<?>) {
            return LIST;
        }
        if (value instanceof Map<?, ?>) {
            return MAP;
        }
        if (value instanceof String || value instanceof Character) {
            return STRING;
        }
        if (type.isEnum()) {
            return ENUM;
        }
        if (type.isPrimitive() || value instanceof Number || value instanceof Boolean) {
            return PRIMITIVE;
        }
        return OBJECT;
    }

    public static boolean isLeafValue(Object value) {
        ValueKind kind = of(value);
        return kind == NULL || kind == PRIMITIVE || kind == STRING || kind == ENUM;
    }

    public static int sizeOf(Object value) {
        if (value == null) {
            return 0;
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value);
        }
        if (value instanceof List<?> list) {
            return list.size();
        }
        if (value instanceof Map<?, ?> map) {
            return map.size();
        }
        return 0;
    }
}
