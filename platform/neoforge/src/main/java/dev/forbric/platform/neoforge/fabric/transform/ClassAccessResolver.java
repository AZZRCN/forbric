package dev.forbric.platform.neoforge.fabric.transform;

import java.util.Optional;
import java.util.OptionalInt;

/**
 * Answers "what are the current access flags of this class/member?".
 *
 * <p>This is needed because Fabric access wideners are <b>not</b> a purely
 * textual transformation: three of the six class/field/method combinations have
 * semantics that depend on the flags already present in the target class file.
 * See {@link AccessTransformerEmitter} for the exact list. A translator that
 * cannot see those flags cannot be exact, so the resolver is an explicit input
 * rather than an assumption.
 *
 * <p>All names are class-file internal names ({@code net/minecraft/util/Mth}),
 * and all access values are raw JVM {@code access_flags} words.
 */
public interface ClassAccessResolver {

    OptionalInt EMPTY = OptionalInt.empty();

    /** {@code access_flags} of the class itself, or empty if the class is unknown. */
    OptionalInt classAccess(String internalName);

    /** {@code access_flags} of a field, or empty if unknown. */
    OptionalInt fieldAccess(String owner, String name, String descriptor);

    /** {@code access_flags} of a method, or empty if unknown. */
    OptionalInt methodAccess(String owner, String name, String descriptor);

    /**
     * The descriptor of the canonical constructor of a <b>record</b> class (e.g. {@code (II)V}),
     * or empty when the class is not a record or is unknown.
     *
     * <p>Measured 2026-12-19 against Fabric loader 0.20.1's own class tweaker
     * ({@code ClassTweakerImpl.createClassVisitor} -> {@code AccessWidenerClassVisitor.visitEnd}):
     * making a record class accessible ALSO makes its canonical constructor public. The rule is
     * driven by {@code AccessWidener.getCanonicalConstructorAccess()}; {@code extendable class}
     * does NOT widen it. zfastnoise's {@code accessible class PalettedContainer$Data} relies on
     * this (Data is a record; its canonical constructor is private; {@code FastNoisePaletteHelper}
     * calls it) and our AT translation used to emit only {@code public C}, which is why the pack
     * died with {@code IllegalAccessError} on new-chunk biome generation.
     */
    default Optional<String> recordCanonicalConstructorDescriptor(String internalName) {
        return Optional.empty();
    }

    /** A resolver that knows nothing; drives the strict failure path. */
    static ClassAccessResolver unknown() {
        return new ClassAccessResolver() {
            @Override
            public OptionalInt classAccess(String internalName) {
                return EMPTY;
            }

            @Override
            public OptionalInt fieldAccess(String owner, String name, String descriptor) {
                return EMPTY;
            }

            @Override
            public OptionalInt methodAccess(String owner, String name, String descriptor) {
                return EMPTY;
            }
        };
    }

    // JVM access_flags bits used by the translator (JVMS 4.1 / 4.5 / 4.6).
    int ACC_PUBLIC = 0x0001;
    int ACC_PRIVATE = 0x0002;
    int ACC_PROTECTED = 0x0004;
    int ACC_STATIC = 0x0008;
    int ACC_FINAL = 0x0010;
    int ACC_INTERFACE = 0x0200;

    /** Human-readable visibility of an {@code access_flags} word, in AT syntax. */
    static String visibilityOf(int access) {
        if ((access & ACC_PUBLIC) != 0) {
            return "public";
        }
        if ((access & ACC_PROTECTED) != 0) {
            return "protected";
        }
        if ((access & ACC_PRIVATE) != 0) {
            return "private";
        }
        return "default";
    }

    /** Whether an access word carries {@code ACC_PRIVATE}. */
    static boolean isPrivate(int access) {
        return (access & ACC_PRIVATE) != 0;
    }

    /** Whether an access word carries {@code ACC_STATIC}. */
    static boolean isStatic(int access) {
        return (access & ACC_STATIC) != 0;
    }

    /** Whether an access word carries {@code ACC_INTERFACE}. */
    static boolean isInterface(int access) {
        return (access & ACC_INTERFACE) != 0;
    }
}
