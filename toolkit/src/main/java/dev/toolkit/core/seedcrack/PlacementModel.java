package dev.toolkit.core.seedcrack;

import java.util.List;

/**
 * How one loaded structure set's placement relates to the invertible 48-bit LCG
 * mathematics. Recovery never assumes "vanilla": it classifies what the client
 * actually loaded.
 *
 * <ul>
 *   <li>{@link Classification#INVERTIBLE_VANILLA_MATH} - the placement is the
 *       game's own {@code RandomSpreadStructurePlacement} (or a subclass that
 *       does not override the placement computation). Only the parameters differ
 *       from vanilla, so the same inversion applies.</li>
 *   <li>{@link Classification#INVERTIBLE_OVERRIDE} - an override, but it still
 *       reproduces the same 48-bit LCG placement mathematics (proven on probe
 *       points against the mirror) and its parameters were read off the object.
 *       Inversion is a parameter variant.</li>
 *   <li>{@link Classification#NOT_INVERTIBLE} - a different random source,
 *       hash-based placement, ring placement, or no LCG relation: no candidates
 *       are fabricated. Verification is still offered through the loaded code.</li>
 * </ul>
 */
public record PlacementModel(String setId, String placementClass, Classification classification,
                             StructurePlacementSpec spec, boolean overridesComputation,
                             boolean equivalentToVanillaMath, int equivalenceProbes,
                             String detail, List<String> bytecodeReferences) {

    public enum Classification {
        INVERTIBLE_VANILLA_MATH,
        INVERTIBLE_OVERRIDE,
        NOT_INVERTIBLE
    }

    public PlacementModel {
        bytecodeReferences = List.copyOf(bytecodeReferences);
    }

    /** Can this build's inverter actually produce candidates for this placement? */
    public boolean crackableByThisInverter() {
        return this.spec != null && this.spec.crackableByLinearScan()
                && (this.classification == Classification.INVERTIBLE_VANILLA_MATH
                || this.classification == Classification.INVERTIBLE_OVERRIDE);
    }

    /** The 48-bit LCG mathematics is available, whether or not this inverter covers the spread type. */
    public boolean invertible() {
        return (this.classification == Classification.INVERTIBLE_VANILLA_MATH
                || this.classification == Classification.INVERTIBLE_OVERRIDE)
                && this.spec != null;
    }

    public String classifyLine() {
        return this.setId + " -> " + this.classification
                + (this.overridesComputation ? " (override)" : " (inherited)")
                + (this.equivalentToVanillaMath ? " equivalent-to-vanilla-math" : "")
                + (this.invertible() && !this.crackableByThisInverter() ? " (verification only)" : "")
                + ": " + this.detail;
    }
}
