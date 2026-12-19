package dev.forbric.bootstrap;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Translates a Fabric dependency version predicate into a Maven version range, which is the
 * syntax FML's {@code ModInfo} / {@code ModSorter} actually resolve.
 *
 * <h2>Why a translation is needed at all, and why it is verified</h2>
 * A nested Fabric jar becomes a real FML mod, so a Fabric {@code depends} entry naming it becomes
 * a real FML dependency that FML <em>will</em> resolve. FML parses the range with
 * {@code org.apache.maven.artifact.versioning.VersionRange}, so the Fabric predicate text cannot be
 * passed through verbatim: Fabric's grammar ({@code >=1.2}, {@code ~1.2}, {@code 1.x}) is not
 * Maven's ({@code [1.2,)}, {@code [1.2,1.3)}, {@code [1,2)}), and an unparseable range is a hard
 * launch failure.
 *
 * <p>Grammar is not the only hazard. Fabric's {@code SemanticVersion.compareTo} (verified in
 * {@code SemanticVersionImpl.compareTo}: it compares version components and the pre-release key but
 * <strong>never the build key</strong>) treats {@code 2.0.4+ece063239c} as <em>equal to</em>
 * {@code 2.0.4}, whereas Maven's exact range does not: measured on the deployed
 * {@code maven-artifact-3.9.16}, {@code [2.0.4]} does <em>not</em> contain {@code 2.0.4+ece063239c}
 * while {@code [2.0.4,)} does. A naive faithful-looking translation can therefore turn a dependency
 * Fabric is perfectly happy with into an FML resolution failure that aborts the whole launch - which
 * is strictly worse than declaring no version constraint at all.
 *
 * <p>So every translation produced here is <strong>verified before it is emitted</strong>: the
 * range is parsed and evaluated with the very same Maven classes FML will use, against the
 * {@code actualVersion} that the nested mod really has (its FML/JPMS version, i.e. after
 * {@link ModsToml}'s sanitisation, because that is the string FML compares). If the check is
 * inconclusive, or the range would reject a version Fabric accepts, the caller is told to fall back
 * to a presence-only {@code [0,)} requirement. No translation is ever guessed.
 */
final class FabricDependencyRange {

    /** A version with an optional pre-release and build key, e.g. {@code 2.0.4+ece063239c}. */
    private static final Pattern VERSION = Pattern.compile(
            "^[0-9]+(\\.[0-9]+)*(-[0-9A-Za-z.\\-]+)?(\\+[0-9A-Za-z.\\-]+)?$");

    /** Result of a translation attempt. */
    record Translation(String mavenRange, String reason) {
        static Translation failed(String reason) {
            return new Translation(null, reason);
        }
    }

    private FabricDependencyRange() {}

    /**
     * @param fabricRange   the predicate text from {@code fabric.mod.json}
     * @param actualVersion the FML version the nested mod actually has, or {@code null} to skip the
     *                      containment verification (then only grammar is translated)
     * @return a Maven range that is known to contain {@code actualVersion}, or a failure reason
     */
    static Translation translate(String fabricRange, String actualVersion) {
        String text = fabricRange == null ? "" : fabricRange.trim();
        if (text.isEmpty() || text.equals("*")) {
            return new Translation("[0,)", "any");
        }

        String[] tokens = text.split("\\s+");
        Bound lower = null;
        Bound upper = null;

        for (String token : tokens) {
            String t = token.trim();
            if (t.isEmpty() || t.equals("*")) {
                continue;
            }
            String op = operatorOf(t);
            String value = t.substring(op.length());
            if (value.isEmpty()) {
                return Translation.failed("operator '" + op + "' without a version in \"" + text + "\"");
            }

            if (hasWildcard(value)) {
                if (!op.equals("=")) {
                    return Translation.failed("wildcard version with operator '" + op + "' in \"" + text + "\"");
                }
                Bound[] pair = wildcardBounds(value);
                if (pair == null) {
                    return Translation.failed("unsupported wildcard version \"" + value + "\"");
                }
                lower = max(lower, pair[0]);
                upper = min(upper, pair[1]);
                continue;
            }

            if (!VERSION.matcher(value).matches()) {
                return Translation.failed("version \"" + value + "\" is not a plain numeric/qualified version"
                        + " (Fabric also allows a *list* of ranges; this translation does not)");
            }

            switch (op) {
                case ">=" -> lower = max(lower, new Bound(value, true));
                case ">" -> lower = max(lower, new Bound(value, false));
                case "<=" -> upper = min(upper, new Bound(value, true));
                case "<" -> upper = min(upper, new Bound(value, false));
                case "=" -> {
                    lower = max(lower, new Bound(value, true));
                    upper = min(upper, new Bound(value, true));
                }
                case "~" -> {
                    lower = max(lower, new Bound(value, true));
                    upper = min(upper, new Bound(nextComponent(value, 1), false));
                }
                case "^" -> {
                    lower = max(lower, new Bound(value, true));
                    upper = min(upper, new Bound(nextComponent(value, 0), false));
                }
                default -> {
                    return Translation.failed("unknown operator \"" + op + "\"");
                }
            }
        }

        if (lower == null && upper == null) {
            return new Translation("[0,)", "any");
        }
        if (lower != null && lower.inclusive() && lower.version().equals("0")) {
            lower = null; // "[0," and "(," are the same restriction for our purposes
        }

        String spec = render(lower, upper);
        if (spec == null) {
            return Translation.failed("the tokens of \"" + text + "\" do not form a satisfiable range");
        }

        if (actualVersion != null && !mavenContains(spec, actualVersion)) {
            return Translation.failed("Maven range " + spec + " does not contain the bundled version "
                    + actualVersion + " (Fabric's own comparison would accept it: Fabric ignores the"
                    + " build key, Maven does not)");
        }
        return new Translation(spec, "translated");
    }

    /** Longest operator first: {@code >=} must win over {@code >}. Fabric's enum does the same. */
    private static String operatorOf(String token) {
        for (String op : List.of(">=", "<=", "=", ">", "<", "~", "^")) {
            if (token.startsWith(op)) {
                return op;
            }
        }
        return "=";
    }

    private static boolean hasWildcard(String value) {
        String withoutBuild = stripQualifiers(value).toLowerCase(Locale.ROOT);
        for (String part : withoutBuild.split("\\.")) {
            if (part.equals("x") || part.equals("*")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fabric's wildcard conventions, from the real parser
     * ({@code VersionPredicateParser}: {@code 1.x} -&gt; SAME_TO_NEXT_MAJOR, {@code 1.2.x} -&gt;
     * SAME_TO_NEXT_MINOR, {@code 1.2.3.x} -&gt; {@code >=1.2.3 <1.2.4}).
     */
    private static Bound[] wildcardBounds(String value) {
        String numeric = stripQualifiers(value);
        String[] parts = numeric.split("\\.");
        if (parts.length < 2) {
            return null; // bare "x"/"*" is handled as "any" before this point
        }
        int[] components = new int[parts.length - 1];
        for (int i = 0; i < components.length; i++) {
            if (parts[i].equalsIgnoreCase("x") || parts[i].equals("*")) {
                return null; // a wildcard may only be the last component
            }
            if (!parts[i].chars().allMatch(Character::isDigit)) {
                return null;
            }
            components[i] = Integer.parseInt(parts[i]);
        }
        if (parts[parts.length - 1].equalsIgnoreCase("x") || parts[parts.length - 1].equals("*")) {
            // fall through: the last component is the wildcard
        } else {
            return null;
        }

        String base = join(components);
        if (components.length == 1) {
            // "1.x" == same to next major
            return new Bound[] {
                    new Bound(base, true),
                    new Bound(Integer.toString(components[0] + 1), false)
            };
        }
        if (components.length == 2) {
            // "1.2.x" == same to next minor
            return new Bound[] {
                    new Bound(base, true),
                    new Bound(components[0] + "." + (components[1] + 1), false)
            };
        }
        // "1.2.3.x" == >= 1.2.3, < 1.2.4
        components[components.length - 1]++;
        return new Bound[] {
                new Bound(base, true),
                new Bound(join(components), false)
        };
    }

    /** {@code index == 0} -&gt; next major; {@code index == 1} -&gt; next minor (Fabric's maxVersion()). */
    private static String nextComponent(String version, int index) {
        int[] components = numericComponents(version);
        if (index == 0) {
            return Integer.toString(components[0] + 1);
        }
        int minor = components.length > 1 ? components[1] : 0;
        return components[0] + "." + (minor + 1);
    }

    private static int[] numericComponents(String version) {
        String numeric = stripQualifiers(version).toLowerCase(Locale.ROOT);
        String[] parts = numeric.split("\\.");
        int[] components = new int[Math.max(parts.length, 2)];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            components[i] = (p.isEmpty() || !p.chars().allMatch(Character::isDigit))
                    ? 0 : Integer.parseInt(p);
        }
        return components;
    }

    private static String stripQualifiers(String version) {
        int cut = version.length();
        int dash = version.indexOf('-');
        int plus = version.indexOf('+');
        if (dash >= 0) {
            cut = Math.min(cut, dash);
        }
        if (plus >= 0) {
            cut = Math.min(cut, plus);
        }
        return version.substring(0, cut);
    }

    private static String join(int[] components) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < components.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(components[i]);
        }
        return sb.toString();
    }

    private record Bound(String version, boolean inclusive) {}

    /** The tighter (greater) lower bound. */
    private static Bound max(Bound a, Bound b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        int cmp = MavenCompare.compare(a.version(), b.version());
        if (cmp > 0) {
            return a;
        }
        if (cmp < 0) {
            return b;
        }
        return a.inclusive() ? b : a;
    }

    /** The tighter (lesser) upper bound. */
    private static Bound min(Bound a, Bound b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        int cmp = MavenCompare.compare(a.version(), b.version());
        if (cmp < 0) {
            return a;
        }
        if (cmp > 0) {
            return b;
        }
        return a.inclusive() ? b : a;
    }

    private static String render(Bound lower, Bound upper) {
        if (lower == null && upper == null) {
            return "[0,)";
        }
        if (lower != null && upper != null) {
            int cmp = MavenCompare.compare(lower.version(), upper.version());
            if (cmp > 0) {
                return null;
            }
            if (cmp == 0 && !(lower.inclusive() && upper.inclusive())) {
                return null;
            }
            return (lower.inclusive() ? "[" : "(") + lower.version() + ","
                    + upper.version() + (upper.inclusive() ? "]" : ")");
        }
        if (lower != null) {
            return (lower.inclusive() ? "[" : "(") + lower.version() + ",)";
        }
        return "(," + upper.version() + (upper.inclusive() ? "]" : ")");
    }

    /**
     * Maven's own range evaluation, reached reflectively.
     *
     * <p>Reflection rather than a compile-time dependency on purpose: this project is deliberately
     * dependency-free, and a {@code NoClassDefFoundError} at discovery time would take the whole
     * launch down. If the classes are unreachable the answer is simply "not verified", and the
     * caller falls back to a presence-only requirement.
     */
    private static boolean mavenContains(String spec, String version) {
        try {
            ClassLoader loader = FabricDependencyRange.class.getClassLoader();
            Class<?> rangeClass = Class.forName("org.apache.maven.artifact.versioning.VersionRange", false, loader);
            Class<?> artifactVersionClass =
                    Class.forName("org.apache.maven.artifact.versioning.ArtifactVersion", false, loader);
            Class<?> defaultVersionClass =
                    Class.forName("org.apache.maven.artifact.versioning.DefaultArtifactVersion", false, loader);

            Method create = rangeClass.getMethod("createFromVersionSpec", String.class);
            Object range = create.invoke(null, spec);
            if (range == null) {
                return false;
            }
            Constructor<?> ctor = defaultVersionClass.getConstructor(String.class);
            Object artifactVersion = ctor.newInstance(version);
            Method contains = rangeClass.getMethod("containsVersion", artifactVersionClass);
            return Boolean.TRUE.equals(contains.invoke(range, artifactVersion));
        } catch (ClassNotFoundException e) {
            Trace.info("jij-range: maven-artifact is not reachable from the bootstrap class loader; "
                    + "no translation can be verified");
            return false;
        } catch (Throwable t) {
            Trace.warn("jij-range: verifying Maven range " + spec + " against " + version
                    + " failed: " + t);
            return false;
        }
    }

    /**
     * Compares two version strings with Maven's own comparator when it is reachable, and falls back
     * to a numeric-component comparison otherwise.
     *
     * <p>Only used to order bounds against each other, never to accept or reject a mod version -
     * that decision is always made by {@link #mavenContains}.
     */
    private static final class MavenCompare {
        private static final Method COMPARE_TO = resolve();

        private static Method resolve() {
            try {
                ClassLoader loader = FabricDependencyRange.class.getClassLoader();
                Class<?> defaultVersionClass =
                        Class.forName("org.apache.maven.artifact.versioning.DefaultArtifactVersion", false, loader);
                Class<?> artifactVersionClass =
                        Class.forName("org.apache.maven.artifact.versioning.ArtifactVersion", false, loader);
                return defaultVersionClass.getMethod("compareTo", artifactVersionClass);
            } catch (Throwable t) {
                return null;
            }
        }

        static int compare(String a, String b) {
            if (COMPARE_TO != null) {
                try {
                    ClassLoader loader = FabricDependencyRange.class.getClassLoader();
                    Constructor<?> ctor = Class
                            .forName("org.apache.maven.artifact.versioning.DefaultArtifactVersion", false, loader)
                            .getConstructor(String.class);
                    return (Integer) COMPARE_TO.invoke(ctor.newInstance(a), ctor.newInstance(b));
                } catch (Throwable ignored) {
                    // fall through to the numeric comparison
                }
            }
            return numericCompare(a, b);
        }

        private static int numericCompare(String a, String b) {
            int[] ca = numericComponents(a);
            int[] cb = numericComponents(b);
            for (int i = 0; i < Math.max(ca.length, cb.length); i++) {
                int va = i < ca.length ? ca[i] : 0;
                int vb = i < cb.length ? cb[i] : 0;
                if (va != vb) {
                    return Integer.compare(va, vb);
                }
            }
            return 0;
        }
    }
}
