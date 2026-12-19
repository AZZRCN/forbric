package net.fabricmc.loader.impl.metadata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.fabricmc.loader.impl.util.version.VersionPredicateParser;

/**
 * A {@link ModDependency} parsed from one {@code fabric.mod.json} dependency entry.
 *
 * <p>The version range text is interpreted with the loader's own predicate grammar: an absent
 * range, an empty range and {@code *} all mean "any version". Multiple ranges inside one
 * string may be separated by either a space (conjunction, Fabric's native form) or {@code ||}
 * (disjunction, which this project's descriptor layer produces when a mod declares an array of
 * acceptable ranges).
 */
final class ModDependencyImpl implements ModDependency {

	private final Kind kind;
	private final String modId;
	private final Collection<VersionPredicate> predicates;
	private final List<VersionInterval> intervals;

	ModDependencyImpl(Kind kind, String modId, String versionRange) {
		this.kind = Objects.requireNonNull(kind, "kind");
		this.modId = modId == null ? "" : modId;

		String range = versionRange == null ? "" : versionRange.trim();

		if (range.isEmpty() || range.equals("*")) {
			this.predicates = Collections.singletonList(VersionPredicateParser.any());
			this.intervals = List.of(VersionInterval.INFINITE);
		} else {
			Set<VersionPredicate> parsed = new LinkedHashSet<>();

			for (String alternative : range.split("\\|\\|")) {
				String single = alternative.trim();
				if (single.isEmpty()) continue;

				try {
					parsed.add(VersionPredicateParser.parse(single));
				} catch (VersionParsingException e) {
					throw new IllegalStateException("Forbric Fabric shim could not parse the version range \""
							+ versionRange + "\" of dependency on mod '" + this.modId + "'", e);
				}
			}

			this.predicates = Collections.unmodifiableCollection(parsed);

			List<VersionInterval> collected = new ArrayList<>();

			for (VersionPredicate predicate : parsed) {
				VersionInterval interval = predicate.getInterval();
				if (interval != null) collected.add(interval);
			}

			this.intervals = List.copyOf(collected);
		}
	}

	@Override
	public Kind getKind() {
		return kind;
	}

	@Override
	public String getModId() {
		return modId;
	}

	@Override
	public boolean matches(Version version) {
		for (VersionPredicate predicate : predicates) {
			if (predicate.test(version)) return true;
		}

		return false;
	}

	@Override
	public Collection<VersionPredicate> getVersionRequirements() {
		return predicates;
	}

	@Override
	public List<VersionInterval> getVersionIntervals() {
		return intervals;
	}

	@Override
	public String toString() {
		return kind.getKey() + " " + modId + " " + predicates;
	}
}
