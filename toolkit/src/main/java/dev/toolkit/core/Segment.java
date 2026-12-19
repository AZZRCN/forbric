package dev.toolkit.core;

/**
 * One step of a path from a target root to a value: a field, an array/List
 * index, or a Map key.
 *
 * <p>Structured rather than a dotted string on purpose: a Map key can contain
 * dots and brackets, and a patch has to be re-appliable without guessing how the
 * key was rendered. {@link #display()} is the human form used in the tree.
 */
public final class Segment {

    public static final String FIELD = "field";
    public static final String INDEX = "index";
    public static final String MAP_KEY = "key";

    public String kind = FIELD;
    public String field;
    public Integer index;
    public String mapKey;
    public String mapKeyType;

    public static Segment field(String name) {
        Segment s = new Segment();
        s.kind = FIELD;
        s.field = name;
        return s;
    }

    public static Segment index(int value) {
        Segment s = new Segment();
        s.kind = INDEX;
        s.index = value;
        return s;
    }

    public static Segment mapKey(String rendered, String type) {
        Segment s = new Segment();
        s.kind = MAP_KEY;
        s.mapKey = rendered;
        s.mapKeyType = type;
        return s;
    }

    public String display() {
        return switch (this.kind) {
            case INDEX -> "[" + (this.index == null ? "?" : this.index) + "]";
            case MAP_KEY -> "['" + this.mapKey + "']";
            default -> this.field == null ? "?" : this.field;
        };
    }

    @Override
    public String toString() {
        return display();
    }
}
