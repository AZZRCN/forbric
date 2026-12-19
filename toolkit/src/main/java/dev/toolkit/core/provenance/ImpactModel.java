package dev.toolkit.core.provenance;

import dev.toolkit.core.Values;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Derives the <b>impact</b> half of author mode: after changing a field, what
 * does this toolkit actually know must be re-derived, and where is the honest
 * "unknown"?
 *
 * <p>Every line is classified. {@link Kind#KNOWN} means a mechanism in this
 * codebase performs the rebuild (an {@code afterApply} hook, the UUID identity
 * repair, the save-container write-through). {@link Kind#UNKNOWN} means the
 * toolkit has no rule for this field and says so: reflection, mixin and cached
 * copies outside the repaired structures are not guessed about.
 *
 * <p>The derivation is pure and lives in {@code core}, so {@code SelfTest} can
 * assert both the known and the unknown case without a game process. Each line
 * also carries a translation key and its arguments, so the GUI can render the
 * same statement in the player's language without this class depending on any
 * game class (the offline self-test must keep loading it).
 */
public final class ImpactModel {

    public enum Kind {
        KNOWN, UNKNOWN, INFO
    }

    /**
     * One rendered impact statement. {@link Kind#UNKNOWN} is the warning case.
     * {@code text} is the stable English form used by the offline proof and the
     * log; {@code key}/{@code args} are what the GUI resolves. A plain class
     * (not a record) so the varargs constructor has no canonical clash.
     */
    public static final class Line {

        private final Kind kind;
        private final String text;
        private final String key;
        private final Object[] args;

        public Line(Kind kind, String text) {
            this(kind, text, "", new Object[0]);
        }

        public Line(Kind kind, String text, String key, Object... args) {
            this.kind = kind;
            this.text = text;
            this.key = key == null ? "" : key;
            this.args = args == null ? new Object[0] : args;
        }

        public Kind kind() {
            return this.kind;
        }

        public String text() {
            return this.text;
        }

        public String key() {
            return this.key;
        }

        public Object[] args() {
            return this.args;
        }

        public boolean unknown() {
            return this.kind == Kind.UNKNOWN;
        }
    }

    /** Identity of the selected field, independent of any live object. */
    public record FieldFacts(String className, String fieldName, String typeName,
            String modifiers, boolean isStatic, boolean isFinal, boolean isEditable) {

        public static FieldFacts of(Field field) {
            if (field == null) {
                return null;
            }
            int modifiers = field.getModifiers();
            return new FieldFacts(field.getDeclaringClass().getName(), field.getName(),
                    Values.typeName(field.getType()), Modifier.toString(modifiers),
                    Modifier.isStatic(modifiers), Modifier.isFinal(modifiers),
                    Values.isEditableType(field.getType()));
        }

        public String display() {
            return this.className + "#" + this.fieldName + " : " + this.typeName;
        }
    }

    /** What the static reference index knows. */
    public record ReaderFacts(boolean built, boolean complete, int readerSites, int readerMethods,
            int readerClasses, String note) {

        public static ReaderFacts notBuilt() {
            return new ReaderFacts(false, false, 0, 0, 0, "reference index not built yet");
        }
    }

    /** What the persistence/identity layers know for the selected target. */
    public record PersistenceFacts(String rootKind, boolean saveSide, boolean savedFormSupported,
            String savedFormKind, List<String> afterApplyHooks, Boolean lastPersistent,
            String lastRoute, List<String> lastChangedPaths) {

        public static PersistenceFacts none() {
            return new PersistenceFacts("", false, false, "", List.of(), null, "", List.of());
        }
    }

    /**
     * The saved-form label a recorded patch carries. {@code label} is already
     * localized by the GUI when the impact is derived through the screen; the
     * offline proof passes its English label.
     */
    public record PatchFacts(String label, boolean requiresMod, boolean runtimeOnly) {

        public static PatchFacts none() {
            return new PatchFacts("", false, false);
        }
    }

    public record Report(List<Line> lines, int known, int unknown) {

        public String summary() {
            return "impact: " + this.known + " known, " + this.unknown + " unknown";
        }

        public List<String> render() {
            List<String> out = new ArrayList<>();
            for (Line line : this.lines) {
                out.add(line.text());
            }
            return out;
        }

        public boolean hasUnknown() {
            return this.unknown > 0;
        }
    }

    private ImpactModel() {}

    public static Report derive(FieldFacts field, ReaderFacts readers, PersistenceFacts persistence,
            PatchFacts patch) {
        List<Line> lines = new ArrayList<>();
        int known = 0;
        int unknown = 0;

        // ---- readers: the static observation set, never "safe" by itself.
        if (readerFactsMissing(readers)) {
            lines.add(new Line(Kind.UNKNOWN,
                    "readers: unknown - the reference index has not finished building",
                    "toolkit.impact.readers.unknown"));
            unknown++;
        } else if (readers.readerSites() == 0) {
            lines.add(new Line(Kind.UNKNOWN,
                    "readers: 0 getfield/getstatic sites in the indexed classes; reflection, mixins"
                            + " and native code are not counted, so 'unused' is not claimed",
                    "toolkit.impact.readers.zero"));
            unknown++;
        } else {
            StringBuilder text = new StringBuilder("readers: ")
                    .append(readers.readerSites()).append(" site(s) in ")
                    .append(readers.readerMethods()).append(" method(s), ")
                    .append(readers.readerClasses()).append(" class(es); static reads only"
                            + " (reflection/mixins not counted)");
            lines.add(new Line(Kind.KNOWN, text.toString(), "toolkit.impact.readers",
                    readers.readerSites(), readers.readerMethods(), readers.readerClasses()));
            known++;
            if (!readers.complete()) {
                lines.add(new Line(Kind.UNKNOWN,
                        "readers: index incomplete (" + blankTo(readers.note(), "cap reached")
                                + "); more readers may exist",
                        "toolkit.impact.readers.incomplete",
                        blankTo(readers.note(), "cap reached")));
                unknown++;
            }
        }

        if (field != null) {
            if (field.isStatic()) {
                lines.add(new Line(Kind.UNKNOWN,
                        "static field: one value is shared by every instance; a copy or reload"
                                + " elsewhere that the toolkit cannot see may go stale",
                        "toolkit.impact.static"));
                unknown++;
            }
            if (field.isFinal()) {
                lines.add(new Line(Kind.UNKNOWN,
                        "final field: written through Unsafe, so the JIT may already have inlined"
                                + " its old value into compiled readers; not all readers are"
                                + " guaranteed to observe the change",
                        "toolkit.impact.final"));
                unknown++;
            }
        }

        // ---- afterApply hooks: the one rebuild step the patch owns explicitly.
        List<String> hooks = persistence == null ? List.of() : persistence.afterApplyHooks();
        if (hooks != null && !hooks.isEmpty()) {
            lines.add(new Line(Kind.KNOWN,
                    "known re-derive: afterApply hook(s) " + hooks
                            + " run on the target after the write; a failing hook fails the patch",
                    "toolkit.impact.hooks", hooks.toString()));
            known++;
        } else {
            lines.add(new Line(Kind.UNKNOWN,
                    "no afterApply hook recorded: the toolkit does not know which cache, index or"
                            + " client state must be rebuilt after this field changes",
                    "toolkit.impact.no.hooks"));
            unknown++;
        }

        // ---- identity repair: applies only to the entity UUID, and only when seen.
        if (field != null && "java.util.UUID".equals(field.typeName())
                && persistence != null && "entity".equals(persistence.rootKind())) {
            lines.add(new Line(Kind.KNOWN,
                    "known re-derive: entity UUID identity repair re-keys the cached string form and"
                            + " the UUID lookup maps/sets found by a bounded live-graph scan; a"
                            + " partial scan refuses the write instead of repairing half of it",
                    "toolkit.impact.identity"));
            known++;
        }

        // ---- saved form / write-through.
        if (persistence == null || persistence.rootKind() == null
                || persistence.rootKind().isBlank()) {
            lines.add(new Line(Kind.INFO,
                    "saved form: no live target selected, so persistence is not evaluated",
                    "toolkit.impact.saved.none"));
        } else if (persistence.savedFormSupported()) {
            lines.add(new Line(Kind.KNOWN,
                    "known re-derive: write-through marks the save container dirty and diffs the"
                            + " serialised form (" + blankTo(persistence.savedFormKind(), "unknown") + ");"
                            + " the edited leaf must appear or the edit is labelled runtime-only",
                    "toolkit.impact.saved.write", blankTo(persistence.savedFormKind(), "unknown")));
            known++;
        } else {
            lines.add(new Line(Kind.UNKNOWN,
                    "saved form: no serialiser probe for this target ("
                            + blankTo(persistence.rootKind(), "unknown")
                            + "); whether the edit reaches the save is unknown",
                    "toolkit.impact.saved.unknown", blankTo(persistence.rootKind(), "unknown")));
            unknown++;
        }
        if (persistence != null && persistence.lastPersistent() != null) {
            if (persistence.lastPersistent()) {
                lines.add(new Line(Kind.KNOWN,
                        "last write: reached the saved form via "
                                + blankTo(persistence.lastRoute(), "?")
                                + changedSuffix(persistence.lastChangedPaths()),
                        "toolkit.impact.last.saved", blankTo(persistence.lastRoute(), "?"),
                        changedList(persistence.lastChangedPaths())));
                known++;
            } else {
                lines.add(new Line(Kind.UNKNOWN,
                        "last write: RUNTIME-ONLY via " + blankTo(persistence.lastRoute(), "?")
                                + " - it was not found in the saved form",
                        "toolkit.impact.last.runtime", blankTo(persistence.lastRoute(), "?")));
                unknown++;
            }
        }

        // ---- patch saved-form status.
        if (patch != null && patch.label() != null && !patch.label().isBlank()) {
            Kind kind = patch.requiresMod() || patch.runtimeOnly() ? Kind.UNKNOWN : Kind.KNOWN;
            lines.add(new Line(kind, "patch status: " + patch.label(), "toolkit.impact.patch",
                    patch.label()));
            if (kind == Kind.UNKNOWN) {
                unknown++;
            } else {
                known++;
            }
        } else {
            lines.add(new Line(Kind.INFO,
                    "patch status: no patch record for this field yet (edit it, then re-select)",
                    "toolkit.impact.patch.none"));
        }

        if (unknown == 0) {
            lines.add(new Line(Kind.KNOWN,
                    "impact: the rebuild steps above are known; the toolkit does not claim any"
                            + " other cache is safe",
                    "toolkit.impact.all.known"));
            known++;
        }
        return new Report(List.copyOf(lines), known, unknown);
    }

    private static boolean readerFactsMissing(ReaderFacts readers) {
        return readers == null || !readers.built();
    }

    private static String changedSuffix(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "";
        }
        int shown = Math.min(paths.size(), 4);
        return "; changed=" + paths.subList(0, shown) + (paths.size() > shown ? " (+more)" : "");
    }

    /** The changed-path list as one display argument (no English punctuation invented). */
    private static String changedList(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "";
        }
        int shown = Math.min(paths.size(), 4);
        return paths.subList(0, shown) + (paths.size() > shown ? " (+more)" : "");
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
