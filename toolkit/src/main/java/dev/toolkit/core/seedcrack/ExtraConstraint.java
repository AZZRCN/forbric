package dev.toolkit.core.seedcrack;

/**
 * A non-structure constraint the verifier must also satisfy. The seed residue
 * (48 bits) is the input, because that is all structure placement can see.
 *
 * <p>Implementations must be pure and deterministic. {@link #provenance} records
 * how the client obtained the constraint (a block read, a biome id, an entity
 * observation); a wrong provenance assumption becomes an empty candidate set,
 * never a false "recovered".
 */
public interface ExtraConstraint {

    /** Test a recovered 48-bit residue. Must not mutate anything. */
    boolean test(long seedResidue);

    /** One line naming the constraint and its source. */
    String describe();

    String provenance();
}
