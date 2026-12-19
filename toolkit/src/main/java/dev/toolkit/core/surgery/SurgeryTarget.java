package dev.toolkit.core.surgery;

import org.objectweb.asm.Type;

import java.util.List;
import java.util.regex.Pattern;

/**
 * An exact {@code owner + name + descriptor} method target.
 *
 * <p>This is the <b>only</b> target shape the capability accepts. There is no
 * prefix, substring or regular-expression matching anywhere in the path: the
 * processor keys its lookup by the exact internal class name, and then requires
 * the exact method name and descriptor. A near miss does nothing and is logged
 * as {@code NOT_FOUND}.
 *
 * <p>Platform namespaces ({@code java.*}, {@code jdk.*}, {@code sun.*},
 * {@code org.lwjgl.*}) are refused by name, before any class is read. The
 * transform layer repeats that check defensively in case a profile was edited
 * by hand.
 */
public record SurgeryTarget(String owner, String name, String descriptor) {

    /** Namespaces whose classes are never touched, whatever the profile says. */
    public static final List<String> REFUSED_PREFIXES =
            List.of("java.", "jdk.", "sun.", "org.lwjgl.");

    private static final Pattern IDENTIFIER =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern BINARY_NAME = Pattern.compile(
            "[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    /** JVM method descriptor; a bare "(I" is not a descriptor, it is truncated. */
    private static final Pattern METHOD_DESCRIPTOR = Pattern.compile(
            "\\((\\[*(?:[ZBCSIJFD]|L[^;]+;))*\\)(\\[*(?:[ZBCSIJFD]|L[^;]+;)|V)");
    private static final int MAX_OWNER = 300;
    private static final int MAX_NAME = 100;
    private static final int MAX_DESCRIPTOR = 512;

    public SurgeryTarget {
        owner = owner == null ? "" : owner.trim();
        name = name == null ? "" : name.trim();
        descriptor = descriptor == null ? "" : descriptor.trim();
    }

    /** {@code null} when the target is legal; otherwise the named refusal. */
    public SurgeryRefusal check() {
        if (isRefusedNamespace(this.owner)) {
            return SurgeryRefusal.NAMESPACE;
        }
        if (this.owner.isEmpty() || this.owner.length() > MAX_OWNER
                || !BINARY_NAME.matcher(this.owner).matches()) {
            return SurgeryRefusal.TARGET_SYNTAX;
        }
        if (this.name.equals("<init>") || this.name.equals("<clinit>")) {
            return SurgeryRefusal.CONSTRUCTOR;
        }
        if (this.name.isEmpty() || this.name.length() > MAX_NAME
                || !IDENTIFIER.matcher(this.name).matches()) {
            return SurgeryRefusal.TARGET_SYNTAX;
        }
        if (this.descriptor.length() > MAX_DESCRIPTOR
                || this.descriptor.chars().anyMatch(Character::isWhitespace)
                || !this.descriptor.startsWith("(")
                || !METHOD_DESCRIPTOR.matcher(this.descriptor).matches()) {
            return SurgeryRefusal.DESCRIPTOR;
        }
        try {
            // Parses and validates the full descriptor, including the return type.
            // A round-trip comparison rejects a truncated descriptor such as "(I",
            // which ASM would otherwise accept as a method with an implicit void.
            Type methodType = Type.getMethodType(this.descriptor);
            if (!methodType.getDescriptor().equals(this.descriptor)) {
                return SurgeryRefusal.DESCRIPTOR;
            }
        } catch (RuntimeException bad) {
            return SurgeryRefusal.DESCRIPTOR;
        }
        return null;
    }

    public boolean valid() {
        return check() == null;
    }

    public String internalOwner() {
        return internalName(this.owner);
    }

    /** Exact lookup key used by the processor and the duplicate check. */
    public String key() {
        return this.owner + "#" + this.name + this.descriptor;
    }

    public String display() {
        return this.key();
    }

    public Type returnType() {
        return Type.getReturnType(this.descriptor);
    }

    public static String internalName(String binaryName) {
        return binaryName.replace('.', '/');
    }

    public static String binaryName(String internalName) {
        return internalName.replace('/', '.');
    }

    public static boolean isRefusedNamespace(String owner) {
        if (owner == null) {
            return true;
        }
        for (String prefix : REFUSED_PREFIXES) {
            if (owner.startsWith(prefix) || owner.equals(prefix.substring(0, prefix.length() - 1))) {
                return true;
            }
        }
        return false;
    }
}
