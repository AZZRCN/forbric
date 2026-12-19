package dev.toolkit.core.seedcrack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The cracker: from structure positions the client already holds, produce every
 * 48-bit seed residue consistent with them.
 *
 * <h2>What the math is, for THIS jar</h2>
 * A structure observation is a placement chunk, so the sector {@code (gx, gz)},
 * the two offsets {@code (r1, r2)} and the mix constant
 * {@code c = gx*341873128712 + gz*132897987541 + salt} are known. The game then
 * seeds a 48-bit LCG with {@code state = ((seed + c) ^ 25214903917) & (2^48-1)}
 * and draws {@code r1 = (state1 >>> 17) % n}, {@code r2 = (state2 >>> 17) % n}
 * with {@code n = spacing - separation}.
 *
 * <p>The cracker writes the first draw as {@code x1 = (r1 + n*k)*2^17 + l1} and
 * inverses the mix to get the seed residue. It chooses the reference observation
 * with the largest {@code v2(n)} because that makes low bits of the state - and
 * therefore low seed bits - testable <em>before</em> the high-bit search: for
 * an even window part, {@code (x1 >>> 17) mod 2^s} depends only on the low
 * {@code 17+s} bits of the state. Every other observation's even part is
 * checked against those same low seed bits for free, which is what makes a
 * multi-structure search cheap. The remaining odd cofactor of every window is
 * checked per candidate.
 *
 * <p>Vanilla windows are small (the largest LINEAR window is 26), so two
 * observations of one type are not enough to pin 48 bits: the result is an
 * honest candidate <em>set</em>, whose exact size this class counts. With
 * enough observations the set collapses to one residue. The top 16 bits of a
 * 64-bit world seed are never observable from structure placement (the mask is
 * 48 bits); recovery is a residue class modulo 2^48.
 */
public final class SeedCrack {

    /** Bounded scan controls. */
    public record Options(long maxIterations, long maxMillis, int maxStoredCandidates) {
        public static Options defaultOptions() {
            return new Options(4_000_000_000_000L, 600_000L, 4096);
        }

        public Options {
            if (maxIterations <= 0 || maxMillis <= 0 || maxStoredCandidates <= 0) {
                throw new IllegalArgumentException("bounds must be positive");
            }
        }
    }

    /** The measured outcome. */
    public record Result(List<Long> storedCandidates, long candidateCount, boolean complete,
                         long iterations, long elapsedMillis, boolean targetFound,
                         int verifiedStored, int failedVerification, List<String> notes) {

        public boolean empty() {
            return this.candidateCount == 0;
        }

        public boolean unique() {
            return this.candidateCount == 1;
        }

        public String summary() {
            return "candidates=" + this.candidateCount
                    + (this.candidateCount > this.storedCandidates.size()
                    ? " (stored " + this.storedCandidates.size() + ")" : "")
                    + " complete=" + this.complete
                    + " iterations=" + this.iterations
                    + " ms=" + this.elapsedMillis
                    + (this.targetFound ? " TARGET-IN-SET" : "");
        }
    }

    /** One observation reduced to the numbers the scan needs. */
    private record Calc(long c, int n, int odd, int r1, int r2, int s, long lowMask, int evenMask) {
        static Calc of(StructureObservation obs) {
            int n = obs.spec().window();
            int s = LcgMath.v2(n);
            long lowMask = (1L << (17 + s)) - 1;
            return new Calc(obs.combinedConstant(), n, n >> s, obs.offsetX(), obs.offsetZ(),
                    s, lowMask, (1 << s) - 1);
        }

        int r1Even() {
            return this.r1 & this.evenMask;
        }

        int r2Even() {
            return this.r2 & this.evenMask;
        }

        int r1Odd() {
            return this.r1 % this.odd;
        }

        int r2Odd() {
            return this.r2 % this.odd;
        }
    }

    /** Everything the scan needs, shared read-only by the worker threads. */
    private static final class Scan {
        final Calc ref;
        final Calc[] others;
        final List<Calc> evens;
        final List<? extends ExtraConstraint> extras;
        final long targetResidue;
        final long kCount;
        final long step;
        final int maxStored;

        Scan(Calc ref, List<Calc> others, List<Calc> evens,
             List<? extends ExtraConstraint> extras, long targetResidue, int maxStored) {
            this.ref = ref;
            this.others = others.toArray(new Calc[0]);
            this.evens = evens;
            this.extras = extras;
            this.targetResidue = targetResidue;
            this.maxStored = maxStored;
            long m = (1L << 17) * ref.n();
            this.kCount = LcgMath.drawCount(ref.n(), ref.r1());
            this.step = (m * LcgMath.MULTIPLIER_INV) & LcgMath.MASK;
        }

        /** One worker's partial output. */
        record Partial(long count, long iterations, boolean complete, boolean targetFound,
                       List<Long> stored) {}

        Partial run(int fromL1, int toL1, long iterationCap, long deadlineNanos) {
            long count = 0;
            long iterations = 0;
            boolean complete = true;
            boolean targetFound = false;
            List<Long> stored = new ArrayList<>(Math.min(this.maxStored, 1024));

            outer:
            for (int l1 = fromL1; l1 < toL1; l1++) {
                if (iterations >= iterationCap || System.nanoTime() > deadlineNanos) {
                    complete = false;
                    break;
                }
                long x = ((long) this.ref.r1() << 17) | l1;
                long x1lo = x & this.ref.lowMask();
                if (this.ref.s() > 0) {
                    long x2lo = (LcgMath.MULTIPLIER * x1lo + LcgMath.INCREMENT) & this.ref.lowMask();
                    if ((int) (x2lo >>> 17) != this.ref.r2Even()) {
                        continue;
                    }
                }
                long x0lo = ((x1lo - LcgMath.INCREMENT) & this.ref.lowMask())
                        * LcgMath.MULTIPLIER_INV & this.ref.lowMask();
                long seedLow = (((x0lo ^ LcgMath.MULTIPLIER) & this.ref.lowMask()) - this.ref.c())
                        & this.ref.lowMask();
                for (Calc even : this.evens) {
                    long low = seedLow & even.lowMask();
                    long t = (low + even.c()) & even.lowMask();
                    long y1 = (LcgMath.MULTIPLIER * (t ^ LcgMath.MULTIPLIER) + LcgMath.INCREMENT)
                            & even.lowMask();
                    if ((int) (y1 >>> 17) != even.r1Even()) {
                        continue outer;
                    }
                    long y2 = (LcgMath.MULTIPLIER * y1 + LcgMath.INCREMENT) & even.lowMask();
                    if ((int) (y2 >>> 17) != even.r2Even()) {
                        continue outer;
                    }
                }

                long x0 = ((x - LcgMath.INCREMENT) & LcgMath.MASK) * LcgMath.MULTIPLIER_INV
                        & LcgMath.MASK;
                for (long k = 0; k < this.kCount; k++, x0 = (x0 + this.step) & LcgMath.MASK) {
                    long x1 = (LcgMath.MULTIPLIER * x0 + LcgMath.INCREMENT) & LcgMath.MASK;
                    long x2 = (LcgMath.MULTIPLIER * x1 + LcgMath.INCREMENT) & LcgMath.MASK;
                    if (this.ref.odd() != 1 && modOdd((int) (x2 >>> 17), this.ref.odd()) != this.ref.r2Odd()) {
                        continue;
                    }
                    long seed = ((x0 ^ LcgMath.MULTIPLIER) - this.ref.c()) & LcgMath.MASK;
                    boolean match = true;
                    for (Calc other : this.others) {
                        long t = (seed + other.c()) & LcgMath.MASK;
                        long y1 = (LcgMath.MULTIPLIER * (t ^ LcgMath.MULTIPLIER) + LcgMath.INCREMENT)
                                & LcgMath.MASK;
                        if (other.odd() != 1 && modOdd((int) (y1 >>> 17), other.odd()) != other.r1Odd()) {
                            match = false;
                            break;
                        }
                        long y2 = (LcgMath.MULTIPLIER * y1 + LcgMath.INCREMENT) & LcgMath.MASK;
                        if (other.odd() != 1 && modOdd((int) (y2 >>> 17), other.odd()) != other.r2Odd()) {
                            match = false;
                            break;
                        }
                    }
                    if (!match) {
                        continue;
                    }
                    for (ExtraConstraint extra : this.extras) {
                        if (!extra.test(seed)) {
                            match = false;
                            break;
                        }
                    }
                    if (!match) {
                        continue;
                    }
                    count++;
                    if (stored.size() < this.maxStored) {
                        stored.add(seed);
                    }
                    if (seed == this.targetResidue) {
                        targetFound = true;
                    }
                }
                iterations += this.kCount;
            }
            return new Partial(count, iterations, complete, targetFound, stored);
        }
    }

    private SeedCrack() {}

    /**
     * Enumerate the candidate residue set.
     *
     * @param observations structure constraints; duplicates are removed
     * @param extras       non-structure constraints applied to each surviving structure candidate;
     *                     they must be thread-safe and pure
     * @param targetResidue a residue whose presence in the set is reported, or -1; it never prunes
     */
    public static Result crack(List<StructureObservation> observations,
                               List<? extends ExtraConstraint> extras,
                               long targetResidue,
                               Options options) {
        return crack(observations, extras, targetResidue, options, 0);
    }

    /**
     * @param threads worker count; 0 means one per available processor (capped at 16)
     */
    public static Result crack(List<StructureObservation> observations,
                               List<? extends ExtraConstraint> extras,
                               long targetResidue,
                               Options options,
                               int threads) {
        long start = System.nanoTime();
        List<String> notes = new ArrayList<>();

        Map<String, StructureObservation> unique = new LinkedHashMap<>();
        for (StructureObservation obs : observations) {
            if (!obs.consistent()) {
                notes.add("rejected impossible observation: " + obs.describe());
                continue;
            }
            unique.putIfAbsent(obs.spec().setId() + "@" + obs.chunkX() + "," + obs.chunkZ(), obs);
        }
        List<StructureObservation> usable = new ArrayList<>();
        List<StructureObservation> trivial = new ArrayList<>();
        for (StructureObservation obs : unique.values()) {
            if (obs.spec().crackableByLinearScan()) {
                usable.add(obs);
            } else if (obs.spec().triangular()) {
                notes.add("not cracked by this route: " + obs.spec().setId()
                        + " uses spread_type=triangular (a sum of two nextInt draws)");
            } else {
                trivial.add(obs);
            }
        }
        if (usable.isEmpty()) {
            notes.add("no crackable placement: structure placement needs a LINEAR window larger than 1");
            return new Result(List.of(), 0, true, 0, elapsedSince(start), false, 0, 0, notes);
        }

        int bestRef = -1;
        long bestCost = Long.MAX_VALUE;
        long bestFilterBits = 0;
        for (int i = 0; i < usable.size(); i++) {
            Calc refc = Calc.of(usable.get(i));
            long filterBits = refc.s();
            for (int j = 0; j < usable.size(); j++) {
                if (i == j) {
                    continue;
                }
                Calc other = Calc.of(usable.get(j));
                if (other.s() <= refc.s()) {
                    filterBits += 2L * other.s();
                }
            }
            int l1Bits = (int) Math.max(0, 17 - filterBits);
            long k = LcgMath.drawCount(refc.n(), refc.r1());
            long cost = k * (1L << l1Bits);
            if (cost < bestCost) {
                bestCost = cost;
                bestFilterBits = filterBits;
                bestRef = i;
            }
        }
        StructureObservation reference = usable.get(bestRef);
        Calc ref = Calc.of(reference);
        notes.add("reference: " + reference.describe() + " window=" + ref.n()
                + " (v2=" + ref.s() + ", odd=" + ref.odd() + "); filter bits=" + bestFilterBits);
        notes.add("estimated scan: " + bestCost + " candidate draws");

        List<Calc> others = new ArrayList<>();
        List<Calc> evens = new ArrayList<>();
        for (int i = 0; i < usable.size(); i++) {
            if (i == bestRef) {
                continue;
            }
            Calc other = Calc.of(usable.get(i));
            others.add(other);
            if (other.s() <= ref.s()) {
                evens.add(other);
            }
        }

        int workerCount = threads > 0 ? threads
                : Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors()));
        Scan scan = new Scan(ref, others, evens, extras, targetResidue,
                options.maxStoredCandidates());
        long perThreadCap = Math.max(1, options.maxIterations() / workerCount);
        long deadline = start + options.maxMillis() * 1_000_000L;
        int total = 1 << 17;
        int chunk = (total + workerCount - 1) / workerCount;

        Scan.Partial[] partials = new Scan.Partial[workerCount];
        Thread[] workers = new Thread[workerCount];
        for (int t = 0; t < workerCount; t++) {
            int from = t * chunk;
            int to = Math.min(total, from + chunk);
            final int index = t;
            workers[t] = new Thread(() -> partials[index] = scan.run(from, to, perThreadCap, deadline),
                    "toolkit-seedcrack-" + t);
            workers[t].setDaemon(true);
            workers[t].start();
        }
        for (Thread worker : workers) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                notes.add("scan interrupted");
            }
        }

        long count = 0;
        long iterations = 0;
        boolean complete = true;
        boolean targetFound = false;
        List<Long> stored = new ArrayList<>();
        for (Scan.Partial partial : partials) {
            if (partial == null) {
                complete = false;
                continue;
            }
            count += partial.count();
            iterations += partial.iterations();
            complete &= partial.complete();
            targetFound |= partial.targetFound();
            for (long candidate : partial.stored()) {
                if (stored.size() < options.maxStoredCandidates()) {
                    stored.add(candidate);
                }
            }
        }
        stored.sort(Long::compare);
        if (!complete) {
            notes.add("scan stopped at the bound before covering the whole space");
        }

        int verified = 0;
        int failed = 0;
        for (long candidate : stored) {
            if (PlacementVerifier.verifyAll(candidate, usable, List.of())
                    && PlacementVerifier.verifyAll(candidate, trivial, extras)) {
                verified++;
            } else {
                failed++;
            }
        }
        if (targetResidue >= 0 && targetFound) {
            if (PlacementVerifier.verifyAll(targetResidue, usable, List.of())
                    && PlacementVerifier.verifyAll(targetResidue, trivial, extras)) {
                notes.add("target residue " + targetResidue + " verified by the game's own placement code");
            } else {
                failed++;
                notes.add("the target residue did not pass the game verifier - the observations are not"
                        + " reproducible by vanilla placement");
            }
        }
        long elapsed = elapsedSince(start);
        notes.add("scan cost: " + iterations + " candidate draws in " + elapsed
                + " ms (" + (iterations == 0 ? 0 : iterations / Math.max(1, elapsed) / 1000)
                + " M draws/s over " + workerCount + " threads)");
        return new Result(List.copyOf(stored), count, complete, iterations, elapsed,
                targetFound, verified, failed, notes);
    }

    private static long elapsedSince(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }

    /** Modulo by the small odd cofactors vanilla actually uses; a switch keeps each case constant. */
    private static int modOdd(int value, int odd) {
        return switch (odd) {
            case 3 -> value % 3;
            case 5 -> value % 5;
            case 9 -> value % 9;
            case 11 -> value % 11;
            case 13 -> value % 13;
            case 15 -> value % 15;
            case 23 -> value % 23;
            case 25 -> value % 25;
            default -> value % odd;
        };
    }
}

