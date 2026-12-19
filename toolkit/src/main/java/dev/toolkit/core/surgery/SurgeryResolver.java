package dev.toolkit.core.surgery;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns a user's "Player drop" style query plus the real method rows into
 * exactly one target, or a named refusal.
 *
 * <p>Ambiguity is a refusal, never a guess: two overloads without a descriptor,
 * or a simple class name that matches two classes, return
 * {@link SurgeryRefusal#AMBIGUOUS} with the candidate count. A name that matches
 * nothing returns {@link SurgeryRefusal#NOT_FOUND}. Both are proven in
 * {@code SurgerySelfTest}.
 */
public final class SurgeryResolver {

    private SurgeryResolver() {}

    public record Resolution(MethodRef method, SurgeryRefusal refusal, String detail) {
        public boolean ok() {
            return this.method != null && this.refusal == null;
        }

        public static Resolution ok(MethodRef method) {
            return new Resolution(method, null, "");
        }

        public static Resolution refused(SurgeryRefusal refusal, String detail) {
            return new Resolution(null, refusal, detail);
        }
    }

    public static Resolution resolve(List<MethodRef> candidates, String ownerQuery,
            String methodName, String descriptor) {
        String owner = ownerQuery == null ? "" : ownerQuery.trim();
        String name = methodName == null ? "" : methodName.trim();
        String desc = descriptor == null ? "" : descriptor.trim();
        if (name.isEmpty()) {
            return Resolution.refused(SurgeryRefusal.NOT_FOUND, "method name is empty");
        }
        Map<String, MethodRef> matched = new LinkedHashMap<>();
        for (MethodRef candidate : candidates) {
            if (!candidate.name().equals(name)) {
                continue;
            }
            if (!ownerMatches(candidate.owner(), owner)) {
                continue;
            }
            if (!desc.isEmpty() && !candidate.descriptor().equals(desc)) {
                continue;
            }
            matched.put(candidate.key(), candidate);
        }
        String query = "owner='" + owner + "' method='" + name + "' descriptor='"
                + desc + "'";
        if (matched.isEmpty()) {
            return Resolution.refused(SurgeryRefusal.NOT_FOUND, query);
        }
        if (matched.size() > 1) {
            return Resolution.refused(SurgeryRefusal.AMBIGUOUS,
                    query + " candidates=" + matched.size());
        }
        MethodRef method = matched.values().iterator().next();
        if (method.isAbstract()) {
            return Resolution.refused(SurgeryRefusal.ABSTRACT, method.display());
        }
        if (method.isNative()) {
            return Resolution.refused(SurgeryRefusal.NATIVE, method.display());
        }
        if (method.isSynthetic()) {
            return Resolution.refused(SurgeryRefusal.SYNTHETIC, method.display());
        }
        return Resolution.ok(method);
    }

    private static boolean ownerMatches(String owner, String query) {
        if (query.isEmpty()) {
            return true;
        }
        String normalized = query.replace('/', '.');
        if (normalized.contains(".") || normalized.contains("$")) {
            return owner.equals(normalized);
        }
        return owner.equals(normalized) || simpleName(owner).equalsIgnoreCase(normalized);
    }

    private static String simpleName(String owner) {
        String value = owner;
        int dollar = value.lastIndexOf('$');
        if (dollar >= 0) {
            value = value.substring(dollar + 1);
        }
        int dot = value.lastIndexOf('.');
        return dot < 0 ? value : value.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
