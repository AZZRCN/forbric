package net.fabricmc.loader.api.metadata.version;

import java.util.Collection;
import java.util.List;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.impl.util.version.VersionIntervalImpl;

/**
 * A contiguous version interval, closed or open, as used by dependency ranges.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.version.VersionInterval}.
 */
public interface VersionInterval {
	/** The interval covering every version. */
	VersionInterval INFINITE = new VersionIntervalImpl(null, false, null, false);

	/**
	 * Whether the interval uses {@link net.fabricmc.loader.api.SemanticVersion} compatible bounds.
	 */
	boolean isSemantic();

	/**
	 * The lower limit, or null if none.
	 */
	Version getMin();

	/**
	 * Whether the lower limit is inclusive.
	 */
	boolean isMinInclusive();

	/**
	 * The upper limit, or null if none.
	 */
	Version getMax();

	/**
	 * Whether the upper limit is inclusive.
	 */
	boolean isMaxInclusive();

	default VersionInterval and(VersionInterval o) {
		return and(this, o);
	}

	default List<VersionInterval> or(Collection<VersionInterval> o) {
		return or(o, this);
	}

	default List<VersionInterval> not() {
		return not(this);
	}

	/** The intersection of two intervals, or null when they are disjoint. */
	static VersionInterval and(VersionInterval a, VersionInterval b) {
		return VersionIntervalImpl.and(a, b);
	}

	/** The intersection of two sets of intervals. */
	static List<VersionInterval> and(Collection<VersionInterval> a, Collection<VersionInterval> b) {
		return VersionIntervalImpl.and(a, b);
	}

	/** The union of a set of intervals and one more interval. */
	static List<VersionInterval> or(Collection<VersionInterval> a, VersionInterval b) {
		return VersionIntervalImpl.or(a, b);
	}

	static List<VersionInterval> not(VersionInterval interval) {
		return VersionIntervalImpl.not(interval);
	}

	static List<VersionInterval> not(Collection<VersionInterval> intervals) {
		return VersionIntervalImpl.not(intervals);
	}
}
