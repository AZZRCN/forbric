package dev.toolkit.core.surgery;

import java.util.Locale;

/**
 * What a surgery entry does to the selected method body.
 *
 * <p>{@link #NOOP} makes a void method return immediately and a non-void method
 * return the JVM default ({@code 0}, {@code false}, {@code null}, ...).
 * {@link #CONSTANT} returns a user-supplied constant of the method's return
 * type. {@link #THROW} throws a new exception with a message. {@link #SKIP}
 * leaves the method untouched; it exists so an entry can be disabled without
 * deleting it (a profile is meant to be edited by hand).
 */
public enum SurgeryMode {

    NOOP,
    CONSTANT,
    THROW,
    SKIP;

    /** The token written into {@code surgery.json}, e.g. {@code noop}. */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean active() {
        return this != SKIP;
    }

    /** Parses a profile token; {@code null} when it is not one of the four modes. */
    public static SurgeryMode fromId(String id) {
        if (id == null) {
            return null;
        }
        String value = id.trim().toLowerCase(Locale.ROOT);
        for (SurgeryMode mode : values()) {
            if (mode.id().equals(value)) {
                return mode;
            }
        }
        return null;
    }
}
