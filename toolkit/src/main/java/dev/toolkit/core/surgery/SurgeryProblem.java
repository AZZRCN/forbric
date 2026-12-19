package dev.toolkit.core.surgery;

/**
 * One named refusal plus the concrete detail (owner, method, index, count).
 *
 * <p>The detail is technical and is never translated: it is the raw evidence of
 * which rule fired. The UI prints the translated refusal sentence first and
 * keeps this text after it, the same way the snapshot refusals do.
 */
public record SurgeryProblem(SurgeryRefusal code, String detail) {

    public SurgeryProblem {
        if (code == null) {
            throw new IllegalArgumentException("code");
        }
        detail = detail == null ? "" : detail;
    }

    public String line() {
        return this.code.name() + ": " + this.detail;
    }
}
