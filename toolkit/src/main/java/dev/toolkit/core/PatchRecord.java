package dev.toolkit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * One recorded edit: target identity + relative path + typed value.
 *
 * <p>{@code rootKind}/{@code rootId} are what makes a patch re-appliable to a
 * fresh world: for a block state the id is {@code minecraft:sandstone}, not a
 * Java object reference. For an entity the id is {@code tag:<scoreboard tag>},
 * because an entity UUID can itself be the value a patch edits and a network id
 * is only valid for one session (see {@code EntityIdentity}).
 *
 * <p>{@code afterApply} is the invalidation list: method names that are invoked
 * on the root object, in order, after the value write. The editor does not know
 * what a villager's price recomputation is called; the user (or a proof) names
 * the entry point, and {@link Invocation} resolves it generically on the live
 * object. A hook that fails makes the whole patch fail rather than reporting a
 * write whose effect never happened.
 *
 * <p>{@code beforeValue} is the value the field held when the patch was
 * recorded. It is not used to write; it is the guard that lets an identity patch
 * (a UUID) prove it applied to the entity that still had the expected old id,
 * instead of silently re-keying some other entity.
 */
public final class PatchRecord {

    public String rootKind = "unknown";
    public String rootId = "";
    public String displayPath = "";
    public List<Segment> path = new ArrayList<>();
    public String valueType = "java.lang.String";
    public String value = "";
    public String beforeValue = "";
    public List<String> afterApply = new ArrayList<>();
    public String mechanism = "";
    // --- persistence provenance (filled when the record is applied/recorded) ---
    /** True when the edit was observed in the target's own serialised form. */
    public boolean persistent = false;
    /** Which save container the write was routed through, e.g. "block entity setChanged". */
    public String persistRoute = "";
    /** The serialiser that was asked ("entity:Cow", "blockentity:ChestBlockEntity", ...). */
    public String savedFormKind = "";
    /** Serialised leaf paths that changed because of this write (capped). */
    public List<String> savedFormPaths = new ArrayList<>();

    public static PatchRecord of(String rootKind, String rootId, List<Segment> path,
            String displayPath, Class<?> type, Object value, String mechanism) {
        PatchRecord record = new PatchRecord();
        record.rootKind = rootKind;
        record.rootId = rootId;
        record.displayPath = displayPath;
        record.path = new ArrayList<>(path);
        record.valueType = type == null ? "java.lang.String" : Values.typeName(type);
        record.value = render(value);
        record.mechanism = mechanism == null ? "" : mechanism;
        return record;
    }

    /** Renders a value the way {@link Values#parse(String, Class)} accepts it back. */
    public static String render(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Enum<?> enumValue) {
            return enumValue.name();
        }
        return String.valueOf(value);
    }

    public void setBeforeValue(Object before) {
        this.beforeValue = render(before);
    }

    public void addAfterApply(String methodName) {
        if (methodName == null || methodName.isBlank()) {
            return;
        }
        if (this.afterApply == null) {
            this.afterApply = new ArrayList<>();
        }
        this.afterApply.add(methodName.trim());
    }

    /** Records what the persistence router observed for this edit. */
    public void setPersistence(boolean persistent, String route, String savedFormKind,
            List<String> savedFormPaths) {
        this.persistent = persistent;
        this.persistRoute = route == null ? "" : route;
        this.savedFormKind = savedFormKind == null ? "" : savedFormKind;
        this.savedFormPaths = savedFormPaths == null ? new ArrayList<>() : new ArrayList<>(savedFormPaths);
    }

    /** Author-mode line: identity, hooks and how the write reaches the save. */
    public String provenance() {
        StringBuilder out = new StringBuilder();
        out.append(this.rootKind).append(" ").append(this.rootId)
                .append(" path=").append(this.displayPath)
                .append(" value=").append(this.value)
                .append(" before=").append(this.beforeValue)
                .append(" mechanism=").append(this.mechanism);
        if (this.afterApply != null && !this.afterApply.isEmpty()) {
            out.append(" hooks=").append(this.afterApply);
        }
        out.append(" persistent=").append(this.persistent);
        if (this.persistRoute != null && !this.persistRoute.isBlank()) {
            out.append(" route=").append(this.persistRoute);
        }
        if (this.savedFormKind != null && !this.savedFormKind.isBlank()) {
            out.append(" savedForm=").append(this.savedFormKind)
                    .append(" changed=").append(this.savedFormPaths);
        }
        return out.toString();
    }

    public String display() {
        String hooks = this.afterApply == null || this.afterApply.isEmpty()
                ? ""
                : "  hooks=" + this.afterApply;
        // The UI must never sell a runtime-only edit as persistent. A blockstate
        // record is registry data: re-appliable, but it needs the mod at run time.
        String label;
        if ("blockstate".equals(this.rootKind)) {
            label = "  [requires the mod: registry data, not saved]";
        } else if (this.savedFormKind != null && !this.savedFormKind.isBlank() && !this.persistent) {
            label = "  [RUNTIME-ONLY: not in the saved form]";
        } else if (this.persistent) {
            label = "  [in saved form]";
        } else {
            label = "";
        }
        return this.rootKind + ":" + this.rootId + " / " + this.displayPath
                + " = " + this.value + " (" + this.valueType + ")" + hooks + label;
    }
}
