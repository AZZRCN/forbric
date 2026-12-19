package net.fabricmc.loader.impl.util.version;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionComparisonOperator;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.fabricmc.loader.api.metadata.version.VersionPredicate.PredicateTerm;

/**
 * Parses dependency version-range predicates such as {@code ">=1.19 <1.21"}, behaviourally
 * ported from Fabric Loader's internal parser of the same name.
 *
 * <p>Why this exists at all in a compatibility shim: a mod that calls
 * {@code ModDependency.matches(...)} or {@code VersionPredicate.parse(...)} is running real
 * Fabric logic against these objects. Returning a stub predicate would make dependency checks
 * silently pass or fail, which is exactly the failure mode the shim's honesty rule forbids.
 */
public final class VersionPredicateParser {

	private static final VersionComparisonOperator[] OPERATORS = VersionComparisonOperator.values();

	private VersionPredicateParser() {
	}

	/** The predicate that matches every version ({@code *}). */
	public static VersionPredicate any() {
		return AnyVersionPredicate.INSTANCE;
	}

	/**
	 * Parses a predicate string. An empty string or {@code *} means "any version".
	 *
	 * @throws VersionParsingException if the notation is invalid
	 */
	public static VersionPredicate parse(String predicate) throws VersionParsingException {
		if (predicate == null || predicate.isEmpty() || predicate.equals("*")) {
			return AnyVersionPredicate.INSTANCE;
		}

		List<SingleVersionPredicate> predicateList = new ArrayList<>();

		for (String s : predicate.split(" ")) {
			s = s.trim();

			if (s.isEmpty() || s.equals("*")) {
				continue;
			}

			VersionComparisonOperator operator = VersionComparisonOperator.EQUAL;

			for (VersionComparisonOperator op : OPERATORS) {
				if (s.startsWith(op.getSerialized())) {
					operator = op;
					s = s.substring(op.getSerialized().length());
					break;
				}
			}

			Version version = VersionParser.parse(s, true);

			if (version instanceof SemanticVersion) {
				SemanticVersion semVer = (SemanticVersion) version;

				if (semVer.hasWildcard()) { // 1.x -> derive a conventional range
					if (operator != VersionComparisonOperator.EQUAL) {
						throw new VersionParsingException("Invalid predicate: " + predicate
								+ ", version ranges with wildcards (.X) require using the equality operator or no operator at all!");
					}

					int[] newComponents = new int[semVer.getVersionComponentCount() - 1];

					for (int i = 0; i < semVer.getVersionComponentCount() - 1; i++) {
						newComponents[i] = semVer.getVersionComponent(i);
					}

					version = new SemanticVersionImpl(newComponents, "", semVer.getBuildKey().orElse(null));

					int compCount = semVer.getVersionComponentCount();

					if (compCount <= 1) {
						throw new IllegalStateException("invalid component count " + compCount + " for version " + semVer);
					} else if (compCount <= 3) { // 2, 3 -> a.x as ^a- and a.b.x as ~a.b-
						operator = compCount == 2
								? VersionComparisonOperator.SAME_TO_NEXT_MAJOR
								: VersionComparisonOperator.SAME_TO_NEXT_MINOR;
					} else { // > 3 -> a.b.c.x becomes >=a.b.c- <a.b.(c+1)-
						predicateList.add(new SingleVersionPredicate(VersionComparisonOperator.GREATER_EQUAL, version));

						newComponents = newComponents.clone();
						newComponents[newComponents.length - 1]++;
						version = new SemanticVersionImpl(newComponents, "", null);
						operator = VersionComparisonOperator.LESS;
					}
				}
			} else if (!operator.isMinInclusive() && !operator.isMaxInclusive()) {
				throw new VersionParsingException("Invalid predicate: " + predicate
						+ ", version ranges need to be semantic version compatible to use operators that exclude the bound!");
			} else {
				operator = VersionComparisonOperator.EQUAL;
			}

			predicateList.add(new SingleVersionPredicate(operator, version));
		}

		if (predicateList.isEmpty()) {
			return AnyVersionPredicate.INSTANCE;
		} else if (predicateList.size() == 1) {
			return predicateList.get(0);
		} else {
			return new MultiVersionPredicate(predicateList);
		}
	}

	/** Parses several predicate strings into a set. */
	public static Set<VersionPredicate> parse(Collection<String> predicates) throws VersionParsingException {
		Set<VersionPredicate> ret = new HashSet<>(predicates.size());

		for (String version : predicates) {
			ret.add(parse(version));
		}

		return ret;
	}

	static final class AnyVersionPredicate implements VersionPredicate {
		static final VersionPredicate INSTANCE = new AnyVersionPredicate();

		private AnyVersionPredicate() {
		}

		@Override
		public boolean test(Version t) {
			return true;
		}

		@Override
		public List<? extends PredicateTerm> getTerms() {
			return Collections.emptyList();
		}

		@Override
		public VersionInterval getInterval() {
			return VersionInterval.INFINITE;
		}

		@Override
		public String toString() {
			return "*";
		}
	}

	static final class SingleVersionPredicate implements VersionPredicate, PredicateTerm {
		private final VersionComparisonOperator operator;
		private final Version refVersion;

		SingleVersionPredicate(VersionComparisonOperator operator, Version refVersion) {
			this.operator = operator;
			this.refVersion = refVersion;
		}

		@Override
		public boolean test(Version version) {
			Objects.requireNonNull(version, "null version");

			return operator.test(version, refVersion);
		}

		@Override
		public List<PredicateTerm> getTerms() {
			return Collections.singletonList(this);
		}

		@Override
		public VersionInterval getInterval() {
			if (refVersion instanceof SemanticVersion) {
				SemanticVersion version = (SemanticVersion) refVersion;

				return new VersionIntervalImpl(operator.minVersion(version), operator.isMinInclusive(),
						operator.maxVersion(version), operator.isMaxInclusive());
			} else {
				return new VersionIntervalImpl(refVersion, true, refVersion, true);
			}
		}

		@Override
		public VersionComparisonOperator getOperator() {
			return operator;
		}

		@Override
		public Version getReferenceVersion() {
			return refVersion;
		}

		@Override
		public boolean equals(Object obj) {
			if (!(obj instanceof SingleVersionPredicate)) return false;

			SingleVersionPredicate o = (SingleVersionPredicate) obj;

			return operator == o.operator && refVersion.equals(o.refVersion);
		}

		@Override
		public int hashCode() {
			return operator.ordinal() * 31 + refVersion.hashCode();
		}

		@Override
		public String toString() {
			return operator.getSerialized().concat(refVersion.toString());
		}
	}

	static final class MultiVersionPredicate implements VersionPredicate {
		private final List<SingleVersionPredicate> predicates;

		MultiVersionPredicate(List<SingleVersionPredicate> predicates) {
			this.predicates = predicates;
		}

		@Override
		public boolean test(Version version) {
			Objects.requireNonNull(version, "null version");

			for (SingleVersionPredicate predicate : predicates) {
				if (!predicate.test(version)) return false;
			}

			return true;
		}

		@Override
		public List<? extends PredicateTerm> getTerms() {
			return predicates;
		}

		@Override
		public VersionInterval getInterval() {
			if (predicates.isEmpty()) return AnyVersionPredicate.INSTANCE.getInterval();

			VersionInterval ret = predicates.get(0).getInterval();

			for (int i = 1; i < predicates.size(); i++) {
				ret = VersionIntervalImpl.and(ret, predicates.get(i).getInterval());
			}

			return ret;
		}

		@Override
		public boolean equals(Object obj) {
			if (!(obj instanceof MultiVersionPredicate)) return false;

			MultiVersionPredicate o = (MultiVersionPredicate) obj;

			return predicates.equals(o.predicates);
		}

		@Override
		public int hashCode() {
			return predicates.hashCode();
		}

		@Override
		public String toString() {
			StringBuilder ret = new StringBuilder();

			for (SingleVersionPredicate predicate : predicates) {
				if (ret.length() > 0) ret.append(' ');
				ret.append(predicate.toString());
			}

			return ret.toString();
		}
	}
}
