package dev.toolkit.core.surgery;

import org.objectweb.asm.Type;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * One staged surgery entry: an exact target, a mode, and the mode's payload.
 *
 * <p>{@link #check()} is pure and is the single validation used by the UI before
 * an entry is written, by the profile reader after it is read, and by the
 * rewriter immediately before it mutates a method. The same code therefore
 * decides "legal" in all three places.
 */
public record SurgeryEntry(SurgeryTarget target, SurgeryMode mode, String constant,
        String exceptionType, String message, boolean enabled) {

    public static final String DEFAULT_EXCEPTION = "java.lang.RuntimeException";
    private static final int MAX_CONSTANT = 200;
    private static final int MAX_MESSAGE = 500;
    private static final Pattern BINARY_NAME = Pattern.compile(
            "[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    public SurgeryEntry {
        constant = constant == null ? "" : constant;
        exceptionType = exceptionType == null || exceptionType.isBlank()
                ? DEFAULT_EXCEPTION : exceptionType.trim();
        message = message == null ? "" : message;
    }

    public static SurgeryEntry noop(SurgeryTarget target) {
        return new SurgeryEntry(target, SurgeryMode.NOOP, "", DEFAULT_EXCEPTION, "", true);
    }

    public SurgeryEntry withMode(SurgeryMode next) {
        return new SurgeryEntry(this.target, next, this.constant, this.exceptionType,
                this.message, this.enabled);
    }

    public SurgeryEntry withEnabled(boolean next) {
        return new SurgeryEntry(this.target, this.mode, this.constant, this.exceptionType,
                this.message, next);
    }

    /** The mode the rewriter sees: a disabled entry is always {@link SurgeryMode#SKIP}. */
    public SurgeryMode effectiveMode() {
        return this.enabled ? this.mode : SurgeryMode.SKIP;
    }

    public String key() {
        return this.target == null ? "" : this.target.key();
    }

    /** {@code null} when the entry is legal; otherwise the named refusal. */
    public SurgeryRefusal check() {
        if (this.target == null || this.mode == null) {
            return SurgeryRefusal.PROFILE_MALFORMED;
        }
        SurgeryRefusal targetRefusal = this.target.check();
        if (targetRefusal != null) {
            return targetRefusal;
        }
        if (this.constant.length() > MAX_CONSTANT || this.message.length() > MAX_MESSAGE) {
            return SurgeryRefusal.CONSTANT_VALUE;
        }
        return switch (this.mode) {
            case NOOP, SKIP -> null;
            case CONSTANT -> checkConstant();
            case THROW -> checkException();
        };
    }

    private SurgeryRefusal checkConstant() {
        Type returnType = this.target.returnType();
        String value = this.constant.trim();
        int sort = returnType.getSort();
        if (sort == Type.VOID || sort == Type.ARRAY) {
            return SurgeryRefusal.CONSTANT_TYPE;
        }
        if (sort == Type.OBJECT) {
            if (!"Ljava/lang/String;".equals(returnType.getDescriptor())) {
                return SurgeryRefusal.CONSTANT_TYPE;
            }
            return null;
        }
        try {
            switch (sort) {
                case Type.BOOLEAN -> {
                    String lower = value.toLowerCase(Locale.ROOT);
                    if (!lower.equals("true") && !lower.equals("false")) {
                        return SurgeryRefusal.CONSTANT_VALUE;
                    }
                }
                case Type.BYTE -> Byte.parseByte(value);
                case Type.SHORT -> Short.parseShort(value);
                case Type.CHAR -> {
                    if (value.length() != 1) {
                        int code = Integer.parseInt(value);
                        if (code < 0 || code > 0xFFFF) {
                            return SurgeryRefusal.CONSTANT_VALUE;
                        }
                    }
                }
                case Type.INT -> Integer.parseInt(value);
                case Type.LONG -> Long.parseLong(value);
                case Type.FLOAT -> {
                    float parsed = Float.parseFloat(value);
                    if (!Float.isFinite(parsed)) {
                        return SurgeryRefusal.CONSTANT_VALUE;
                    }
                }
                case Type.DOUBLE -> {
                    double parsed = Double.parseDouble(value);
                    if (!Double.isFinite(parsed)) {
                        return SurgeryRefusal.CONSTANT_VALUE;
                    }
                }
                default -> {
                    return SurgeryRefusal.CONSTANT_TYPE;
                }
            }
        } catch (RuntimeException bad) {
            return SurgeryRefusal.CONSTANT_VALUE;
        }
        return null;
    }

    private SurgeryRefusal checkException() {
        String name = this.exceptionType == null ? "" : this.exceptionType.trim();
        if (name.isEmpty() || name.length() > 300 || !BINARY_NAME.matcher(name).matches()
                || name.endsWith(".")) {
            return SurgeryRefusal.EXCEPTION_TYPE;
        }
        return null;
    }
}
