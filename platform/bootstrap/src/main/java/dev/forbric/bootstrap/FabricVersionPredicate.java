package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates a Fabric Loader version predicate against a version string.
 *
 * <h2>Why this is a port and not "a plausible comparison"</h2>
 * The nested-jar selection must reach the same answer real Fabric Loader reaches, because a wrong
 * answer here is not cosmetic: on this pack it loads a handler compiled against a different
 * Minecraft API and the game dies with {@code NoSuchMethodError}. Fabric's semantics live in three
 * classes of the deployed loader (verified by {@code javap} against
 * {@code fabric-loader-0.20.1.jar}, and read in source in the loader checkout under
 * {@code E:\forbric\fabric-loader}):
 *
 * <ul>
 *   <li>{@code VersionPredicateParser.parse}: a predicate is one or more space-separated terms
 *       (AND); a leading operator selects the comparison, no operator means {@code =}; a version
 *       ending in a wildcard component is rewritten according to the component count
 *       ({@code 1.x -> ^1}, {@code 1.2.x -> ~1.2}, {@code 1.2.3.x -> >=1.2.3 <1.2.4}).</li>
 *   <li>{@code VersionComparisonOperator}: the operators and their exact tests, including
 *       {@code ~} ("same major AND same minor, at or above") and {@code ^} ("same major, at or
 *       above").</li>
 *   <li>{@code SemanticVersionImpl.compareTo}: compare numeric components (missing components read
 *       as 0, wildcards are skipped), then the pre-release key; <b>the build key is never
 *       compared</b>. That is why {@code 0.161.1+26.2} and {@code 0.161.1} are equal in Fabric.</li>
 * </ul>
 *
 * <p>A {@code fabric.mod.json} dependency may also be a <b>list</b> of predicates; the list is an
 * OR ({@code ModDependencyImpl.matches} returns true on the first matching predicate). The list is
 * handled by {@link NestedJarVersionSelection}, which calls {@link #satisfies} per element.
 *
 * <p>{@link #satisfies} throws {@link IllegalArgumentException} when the predicate cannot be parsed
 * the way Fabric parses it. Callers must treat that as "undecided", never as "matched" - Fabric
 * itself would have reported a metadata parse error instead of silently accepting the jar.
 */
final class FabricVersionPredicate {

    /** Fabric's {@code SemanticVersion.COMPONENT_WILDCARD}. */
    private static final int WILDCARD = -1;

    private FabricVersionPredicate() {}

    /**
     * @return whether {@code version} satisfies {@code predicate}
     * @throws IllegalArgumentException if either side is not something Fabric could parse
     */
    static boolean satisfies(String predicate, String version) {
        if (predicate == null || predicate.isBlank()) {
            return true; // Fabric: an empty predicate is "any"
        }
        List<Term> terms = parse(predicate);
        if (terms.isEmpty()) {
            return true; // "*" and the empty string both mean "any"
        }
        Version subject = Version.parse(version);
        for (Term term : terms) {
            if (!term.test(subject)) {
                return false;
            }
        }
        return true;
    }

    /** Compares two versions exactly as Fabric's {@code SemanticVersion.compareTo} does. */
    static int compare(String a, String b) {
        return Version.parse(a).compareTo(Version.parse(b));
    }

    private static List<Term> parse(String predicate) {
        List<Term> terms = new ArrayList<>();
        for (String raw : predicate.split(" ")) {
            String token = raw.trim();
            if (token.isEmpty() || token.equals("*")) {
                continue;
            }
            String operator = "=";
            // Same order as VersionComparisonOperator: longest prefix first.
            for (String candidate : List.of(">=", "<=", ">", "<", "=", "~", "^")) {
                if (token.startsWith(candidate)) {
                    operator = candidate;
                    token = token.substring(candidate.length());
                    break;
                }
            }
            if (token.isEmpty()) {
                throw new IllegalArgumentException("operator '" + operator + "' has no version in \""
                        + predicate + "\"");
            }
            terms.add(term(operator, token, predicate));
        }
        return terms;
    }

    private static Term term(String operator, String versionText, String predicate) {
        Version version;
        try {
            version = Version.parse(versionText);
        } catch (IllegalArgumentException notSemantic) {
            // VersionPredicateParser: a non-semantic version keeps an inclusive bound and is
            // otherwise compared as an exact string; a range operator on it is a metadata error.
            boolean inclusive = operator.equals("=") || operator.equals(">=") || operator.equals("<=")
                    || operator.equals("~") || operator.equals("^");
            if (!inclusive) {
                throw new IllegalArgumentException("non-semantic version \"" + versionText
                        + "\" cannot be used with operator '" + operator + "' in \"" + predicate + "\"");
            }
            return new ExactTerm(versionText);
        }

        if (version.hasWildcard()) {
            if (!operator.equals("=")) {
                throw new IllegalArgumentException("wildcard version with operator '" + operator
                        + "' in \"" + predicate + "\"");
            }
            int count = version.components.length;
            if (count <= 1) {
                throw new IllegalArgumentException("invalid wildcard version \"" + versionText + "\"");
            }
            int[] base = new int[count - 1];
            System.arraycopy(version.components, 0, base, 0, base.length);
            Version baseVersion = new Version(base, null);
            if (count == 2) {
                return new Op("^", baseVersion);
            }
            if (count == 3) {
                return new Op("~", baseVersion);
            }
            int[] upper = base.clone();
            upper[upper.length - 1]++;
            return new BetweenTerm(baseVersion, new Version(upper, null));
        }
        return new Op(operator, version);
    }

    /** One parsed predicate term. */
    private interface Term {
        boolean test(Version subject);
    }

    /** A single operator + reference version, exactly the operators of VersionComparisonOperator. */
    private static final class Op implements Term {
        private final String operator;
        private final Version reference;

        Op(String operator, Version reference) {
            this.operator = operator;
            this.reference = reference;
        }

        @Override
        public boolean test(Version subject) {
            int compared = subject.compareTo(reference);
            return switch (operator) {
                case "=" -> compared == 0;
                case ">=" -> compared >= 0;
                case ">" -> compared > 0;
                case "<=" -> compared <= 0;
                case "<" -> compared < 0;
                // VersionComparisonOperator.SAME_TO_NEXT_MINOR.test
                case "~" -> compared >= 0 && subject.component(0) == reference.component(0)
                        && subject.component(1) == reference.component(1);
                // VersionComparisonOperator.SAME_TO_NEXT_MAJOR.test
                case "^" -> compared >= 0 && subject.component(0) == reference.component(0);
                default -> throw new IllegalStateException("unknown operator " + operator);
            };
        }
    }

    /** A non-semantic version compared exactly, which is what Fabric's StringVersion path does. */
    private record ExactTerm(String text) implements Term {
        @Override
        public boolean test(Version subject) {
            return subject.friendlyName.equals(text);
        }
    }

    /** The two-sided form a {@code 1.2.3.x} wildcard expands to. */
    private record BetweenTerm(Version lower, Version upper) implements Term {
        @Override
        public boolean test(Version subject) {
            return subject.compareTo(lower) >= 0 && subject.compareTo(upper) < 0;
        }
    }

    /**
     * The Fabric superset of semantic versions: arbitrary numeric component count, wildcard as the
     * last component, optional {@code -prerelease} and {@code +build}.
     */
    private static final class Version implements Comparable<Version> {
        final int[] components;
        final String prerelease;
        final String friendlyName;

        private Version(int[] components, String prerelease) {
            this.components = components;
            this.prerelease = prerelease;
            StringBuilder name = new StringBuilder();
            for (int i = 0; i < components.length; i++) {
                if (i > 0) {
                    name.append('.');
                }
                name.append(components[i] == WILDCARD ? "x" : Integer.toString(components[i]));
            }
            if (prerelease != null) {
                name.append('-').append(prerelease);
            }
            this.friendlyName = name.toString();
        }

        static Version parse(String text) {
            if (text == null || text.isEmpty()) {
                throw new IllegalArgumentException("empty version");
            }
            String core = text;
            int plus = core.indexOf('+');
            if (plus >= 0) {
                // SemanticVersionImpl does not validate the build key at all (and never compares
                // it); an empty build key is therefore a legal version there.
                core = core.substring(0, plus);
            }
            String prerelease = null;
            int dash = core.indexOf('-');
            if (dash >= 0) {
                prerelease = core.substring(dash + 1);
                core = core.substring(0, dash);
                // SemanticVersionImpl's DOT_SEPARATED_ID regex has an empty alternative, so "26.2-"
                // is a SemanticVersion with an EMPTY pre-release key. That matters: against a
                // release (no pre-release) the empty key sorts BELOW the release, so ">=26.2-"
                // admits 26.2 - which is exactly what the pack's nested cloth_config relies on.
                if (!prerelease.isEmpty() && !prerelease.matches("[-0-9A-Za-z]+(\\.[-0-9A-Za-z]+)*")) {
                    throw new IllegalArgumentException("invalid pre-release key in \"" + text + "\"");
                }
            }
            if (core.isEmpty() || core.startsWith(".") || core.endsWith(".")) {
                throw new IllegalArgumentException("invalid version \"" + text + "\"");
            }
            String[] parts = core.split("\\.");
            int[] components = new int[parts.length];
            int firstWildcard = -1;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.equalsIgnoreCase("x") || part.equals("*")) {
                    if (prerelease != null) {
                        throw new IllegalArgumentException("pre-release versions may not use X-ranges: \""
                                + text + "\"");
                    }
                    components[i] = WILDCARD;
                    if (firstWildcard < 0) {
                        firstWildcard = i;
                    }
                    continue;
                }
                if (i > 0 && components[i - 1] == WILDCARD) {
                    throw new IllegalArgumentException("interjacent wildcard in \"" + text + "\"");
                }
                try {
                    components[i] = Integer.parseInt(part);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("non-numeric version component '" + part
                            + "' in \"" + text + "\"");
                }
                if (components[i] < 0) {
                    throw new IllegalArgumentException("negative version component in \"" + text + "\"");
                }
            }
            if (firstWildcard == 0 && components.length == 1) {
                throw new IllegalArgumentException("bare wildcard version \"" + text + "\"");
            }
            // SemanticVersionImpl strips trailing wildcards: 1.x.x behaves as 1.x.
            if (firstWildcard > 0 && components.length > firstWildcard + 1) {
                int[] shortened = new int[firstWildcard + 1];
                System.arraycopy(components, 0, shortened, 0, shortened.length);
                components = shortened;
            }
            return new Version(components, prerelease);
        }

        boolean hasWildcard() {
            for (int component : components) {
                if (component == WILDCARD) {
                    return true;
                }
            }
            return false;
        }

        /** SemanticVersionImpl.getVersionComponent: out-of-range reads as 0 (or the trailing wildcard). */
        int component(int index) {
            if (index < components.length) {
                return components[index];
            }
            return components[components.length - 1] == WILDCARD ? WILDCARD : 0;
        }

        @Override
        public int compareTo(Version other) {
            int length = Math.max(components.length, other.components.length);
            for (int i = 0; i < length; i++) {
                int first = component(i);
                int second = other.component(i);
                if (first == WILDCARD || second == WILDCARD) {
                    continue;
                }
                int compared = Integer.compare(first, second);
                if (compared != 0) {
                    return compared;
                }
            }
            if (prerelease == null && other.prerelease == null) {
                return 0; // the build key is deliberately ignored, as Fabric's compareTo does
            }
            if (prerelease == null) {
                return other.hasWildcard() ? 0 : 1;
            }
            if (other.prerelease == null) {
                return hasWildcard() ? 0 : -1;
            }
            String[] a = prerelease.split("\\.");
            String[] b = other.prerelease.split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                if (i >= a.length) {
                    return -1;
                }
                if (i >= b.length) {
                    return 1;
                }
                boolean aNumeric = a[i].matches("\\d+");
                boolean bNumeric = b[i].matches("\\d+");
                if (aNumeric && bNumeric) {
                    // Same shape as Fabric: numeric identifiers compare by (length, text), which is
                    // numeric order without overflow on very long identifiers.
                    int compared = Integer.compare(a[i].length(), b[i].length());
                    if (compared != 0) {
                        return compared;
                    }
                } else if (aNumeric != bNumeric) {
                    return aNumeric ? -1 : 1;
                }
                int compared = a[i].compareTo(b[i]);
                if (compared != 0) {
                    return compared;
                }
            }
            return 0;
        }
    }
}
