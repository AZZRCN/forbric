package dev.toolkit.core.predict;

/**
 * Whether a prediction is exact or absent. There is deliberately no
 * "approximate" state: the toolkit either replays the game's own logic with a
 * seed it actually read, or it shows nothing and names the missing input.
 */
public enum PredictionStatus {

    /** All inputs were read; the game's own code was replayed with the same seed. */
    EXACT("EXACT"),

    /** At least one input is missing; no value is produced. */
    UNAVAILABLE("UNAVAILABLE");

    private final String label;

    PredictionStatus(String label) {
        this.label = label;
    }

    public String label() {
        return this.label;
    }

    /** Translation key of the status label, used by the GUI. */
    public String key() {
        return "toolkit.prediction.status." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
