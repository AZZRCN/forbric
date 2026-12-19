package net.fabricmc.loader.api.metadata.version;

import java.util.Collection;
import java.util.function.Predicate;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.impl.util.version.VersionPredicateParser;

/**
 * A predicate over versions, as written in a {@code fabric.mod.json} dependency range.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.version.VersionPredicate}.
 */
public interface VersionPredicate extends Predicate<Version> {
	/**
	 * All terms that must be satisfied for this predicate to match.
	 *
	 * @return the required predicate terms, empty if anything matches
	 */
	Collection<? extends PredicateTerm> getTerms();

	/**
	 * The version interval covering the matched versions.
	 *
	 * @return the covered interval
	 */
	VersionInterval getInterval();

	/** One comparison term of a predicate. */
	interface PredicateTerm {
		VersionComparisonOperator getOperator();

		Version getReferenceVersion();
	}

	/**
	 * Parses a single predicate string.
	 *
	 * @throws VersionParsingException if the notation is invalid
	 */
	static VersionPredicate parse(String predicate) throws VersionParsingException {
		return VersionPredicateParser.parse(predicate);
	}

	/**
	 * Parses several predicate strings into a set.
	 *
	 * @throws VersionParsingException if any notation is invalid
	 */
	static Collection<VersionPredicate> parse(Collection<String> predicates) throws VersionParsingException {
		return VersionPredicateParser.parse(predicates);
	}
}
