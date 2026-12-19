package dev.toolkit.core;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Rendering and parsing of leaf values. No Minecraft types are referenced. */
public final class Values {

    private Values() {}

    public static String typeName(Class<?> type) {
        if (type == null) {
            return "?";
        }
        if (type.isArray()) {
            return typeName(type.getComponentType()) + "[]";
        }
        return type.getName();
    }

    public static String simpleType(Class<?> type) {
        String name = typeName(type);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    public static boolean isEditableType(Class<?> type) {
        if (type == null) {
            return false;
        }
        return type.isPrimitive()
                || type == String.class
                || type == Character.class
                || type == UUID.class
                || Number.class.isAssignableFrom(type)
                || type == Boolean.class
                || type.isEnum();
    }

    public static String render(Object value, int maxString) {
        if (value == null) {
            return "null";
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return simpleType(type.getComponentType()) + "[" + Array.getLength(value) + "]";
        }
        if (value instanceof List<?> list) {
            return "List<" + list.size() + ">";
        }
        if (value instanceof Map<?, ?> map) {
            return "Map<" + map.size() + ">";
        }
        if (value instanceof String text) {
            String quoted = "\"" + text.replace("\n", "\\n") + "\"";
            return quoted.length() <= maxString ? quoted : quoted.substring(0, maxString) + "...\"";
        }
        String text = String.valueOf(value);
        if (text.length() > maxString) {
            return text.substring(0, maxString) + "...";
        }
        return text;
    }

    public static Object parse(String text, Class<?> type) {
        if (text == null) {
            throw new IllegalArgumentException("value is null");
        }
        String trimmed = text.trim();
        if (type == String.class) {
            return text;
        }
        if (type == UUID.class) {
            // A UUID is editable text: the user types the canonical dashed form and
            // the parser is java.util.UUID's own, so no bespoke UUID syntax is invented.
            return UUID.fromString(trimmed);
        }
        if ("null".equals(trimmed) && !type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class || type == Boolean.class) {
            if (trimmed.equalsIgnoreCase("true") || trimmed.equals("1")) {
                return Boolean.TRUE;
            }
            if (trimmed.equalsIgnoreCase("false") || trimmed.equals("0")) {
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("not a boolean: " + text);
        }
        if (type == char.class || type == Character.class) {
            if (text.length() != 1) {
                throw new IllegalArgumentException("a char must be exactly one character");
            }
            return text.charAt(0);
        }
        if (type == byte.class || type == Byte.class) {
            return Byte.parseByte(stripSuffix(trimmed, "b"));
        }
        if (type == short.class || type == Short.class) {
            return Short.parseShort(stripSuffix(trimmed, "s"));
        }
        if (type == int.class || type == Integer.class) {
            return Integer.parseInt(stripSuffix(trimmed, "i"));
        }
        if (type == long.class || type == Long.class) {
            return Long.parseLong(stripSuffix(trimmed, "l"));
        }
        if (type == float.class || type == Float.class) {
            return Float.parseFloat(stripSuffix(trimmed, "f"));
        }
        if (type == double.class || type == Double.class) {
            return Double.parseDouble(stripSuffix(trimmed, "d"));
        }
        if (type.isEnum()) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class<? extends Enum>) type, trimmed);
            return value;
        }
        throw new IllegalArgumentException("unsupported editable type " + typeName(type));
    }

    private static String stripSuffix(String text, String suffix) {
        if (text.length() > 1 && text.toLowerCase(java.util.Locale.ROOT).endsWith(suffix)) {
            return text.substring(0, text.length() - 1);
        }
        return text;
    }

    /** Map a boxed type to its primitive counterpart (identity for everything else). */
    public static Class<?> unbox(Class<?> type) {
        if (type == Integer.class) {
            return int.class;
        }
        if (type == Long.class) {
            return long.class;
        }
        if (type == Float.class) {
            return float.class;
        }
        if (type == Double.class) {
            return double.class;
        }
        if (type == Boolean.class) {
            return boolean.class;
        }
        if (type == Byte.class) {
            return byte.class;
        }
        if (type == Short.class) {
            return short.class;
        }
        if (type == Character.class) {
            return char.class;
        }
        return type;
    }
}
