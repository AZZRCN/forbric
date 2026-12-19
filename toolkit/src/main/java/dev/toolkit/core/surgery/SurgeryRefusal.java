package dev.toolkit.core.surgery;

import java.util.Locale;

/**
 * Every named reason the surgery capability refuses a target, an entry or a
 * whole profile.
 *
 * <p>The enum name is the machine code that the tests assert on and that the
 * evidence log prints ({@code REFUSED code=NAMESPACE ...}); the i18n key is the
 * translated sentence the UI shows. A refusal always carries a detail string
 * with the exact owner/method/count so the user does not have to guess which
 * rule fired.
 */
public enum SurgeryRefusal {

    /** A platform namespace ({@code java.*}, {@code jdk.*}, {@code sun.*}, {@code org.lwjgl.*}). */
    NAMESPACE,
    /** The owner/name is not a legal Java binary name (or is a constructor). */
    TARGET_SYNTAX,
    /** The method descriptor is not a legal JVM method descriptor. */
    DESCRIPTOR,
    /** The named method does not exist on the named class. */
    NOT_FOUND,
    /** A bare name matched more than one overload or class; a descriptor is required. */
    AMBIGUOUS,
    /** The same owner+name+descriptor is already in the profile. */
    DUPLICATE,
    /** More than the hard cap of entries or active patches. */
    OVER_CAP,
    /** The method is abstract and has no body to replace. */
    ABSTRACT,
    /** The method is native and has no Java body to replace. */
    NATIVE,
    /** Compiler-generated bridge/synthetic method. */
    SYNTHETIC,
    /** Constructors and class initialisers cannot be disabled this way. */
    CONSTRUCTOR,
    /** The constant does not match the method's return type. */
    CONSTANT_TYPE,
    /** The constant text cannot be parsed as the needed value. */
    CONSTANT_VALUE,
    /** The exception type is not a legal class name. */
    EXCEPTION_TYPE,
    /** The profile's version is not the supported one. */
    PROFILE_VERSION,
    /** The profile file is not the expected JSON object shape. */
    PROFILE_MALFORMED,
    /** The profile file exists but cannot be read. */
    PROFILE_READ;

    /** The translation key for this refusal. */
    public String key() {
        return "toolkit.surgery.refusal." + name().toLowerCase(Locale.ROOT);
    }
}
