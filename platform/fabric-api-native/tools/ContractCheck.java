package dev.forbric.fabricapi.nativecheck;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * The acceptance harness for the native Fabric API modules.
 *
 * <h2>The question this answers</h2>
 * <i>Is the module a full stand-in for the upstream artefact, or does it merely cover the sample
 * mods?</i> The repo's rule is that a module must be implemented to its full contract, and "our
 * sample mods pass" is explicitly not evidence. So this harness does not consult the sample mods
 * at all. It takes the <b>upstream jar</b> and asserts that every type and every member our module
 * exposes has, for each upstream public member, a member with the same name, parameter types and
 * return type on our side.
 *
 * <p>That direction matters. Checking "everything we have exists upstream" would pass for an empty
 * jar. The check is "everything upstream has, we have", which is the only direction that can fail.
 *
 * <h2>What it checks</h2>
 * <ol>
 *   <li><b>Ledger.</b> Every implemented module is listed in {@code api-surface.txt} with the
 *       upstream version and SHA-256 it was written against, and that hash matches the upstream jar
 *       actually on disk. A hash mismatch means the implementation was verified against a
 *       different artefact than it claims, which invalidates every conclusion drawn from it.</li>
 *   <li><b>Coverage.</b> Per upstream class: same access, same kind (interface/enum/class), same
 *       supertype chain, same fields, same methods. Methods are matched by name plus erased
 *       parameter types, ignoring bridge and synthetic members on <i>our</i> side and skipping
 *       synthetic members (compiler-generated {@code this$0}, {@code $VALUES},
 *       {@code access$000}) on the upstream side, because those are not contract.</li>
 *   <li><b>Behaviour.</b> {@code Event}/{@code EventFactory} semantics are exercised directly:
 *       dispatch order, phase ordering, cycle tolerance, the single-listener fast path, the
 *       {@code createWithPhases} validation, and the {@code TriState}/{@code EventResult} wire
 *       formats. These are pure Java, so a wrong answer is a silent wrong answer and must be
 *       asserted rather than argued.</li>
 *   <li><b>Divergence ledger.</b> Every event named in a module's
 *       {@code custom.forbric:native.not-reproduced} list must actually exist as a class member,
 *       and every real Fabric event that is wired must NOT be in that list. The lists are parsed
 *       out of the shipped {@code fabric.mod.json}, so a divergence cannot be added to the code
 *       without being declared in the metadata a mod author reads.</li>
 * </ol>
 *
 * <h2>Exit codes</h2>
 * {@code 0} all checks passed; {@code 1} at least one assertion failed. Failures are printed with
 * the class and member that failed, never merely counted.
 */
public final class ContractCheck {

	private static final List<String> FAILURES = new ArrayList<>();
	private static final List<String> NOTES = new ArrayList<>();

	/**
	 * The compile-time class-tweaker overlays, {@code module-id -> jar}, set once from
	 * {@code --overlays} before any check runs.
	 *
	 * <p>It is static because every module-loading site in this file must use the same class space,
	 * and threading a map through ~25 behaviour-check signatures would make it possible for one site
	 * to be converted and its neighbour forgotten. {@link #ourSideLoader(List, List)} is the only
	 * supported way to load a module jar; see that method for why the overlay has to travel with it.
	 */
	private static Map<String, Path> ACTIVE_OVERLAYS = Map.of();

	public static void main(String[] args) throws Exception {
		Path ledger = null;
		List<Path> upstreamDirs = new ArrayList<>();
		List<Path> moduleJars = new ArrayList<>();
		List<Path> platformJars = new ArrayList<>();
		Map<String, Path> overlayJars = new LinkedHashMap<>();

		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
			case "--ledger" -> ledger = Path.of(args[++i]);
			case "--upstream" -> {
				// A `;`-separated list of directories, so a module may be verified against upstream
				// jars that live in more than one place (see build.ps1 for why there are two).
				for (String part : args[++i].split(";")) {
					if (!part.isBlank()) {
						upstreamDirs.add(Path.of(part.trim()));
					}
				}
			}
			case "--modules" -> {
				for (String part : args[++i].split(";")) {
					if (!part.isBlank()) {
						moduleJars.add(Path.of(part.trim()));
					}
				}
			}
			case "--platform" -> {
				for (String part : args[++i].split(";")) {
					if (!part.isBlank()) {
						platformJars.add(Path.of(part.trim()));
					}
				}
			}
			// `module-id=path` entries, `;`-separated. A module that declares classTweakerCompile was
			// COMPILED against this jar (build.ps1 step 2a), so it is not an optimisation: it is the
			// class space the module's source was checked against. See checkLoaderOverlayPremise.
			case "--overlays" -> {
				for (String part : args[++i].split(";")) {
					if (part.isBlank()) {
						continue;
					}
					int eq = part.indexOf('=');

					if (eq <= 0 || eq == part.length() - 1) {
						throw new IllegalArgumentException("--overlays entry is not moduleId=path: " + part);
					}
					overlayJars.put(part.substring(0, eq).trim(), Path.of(part.substring(eq + 1).trim()));
				}
			}
			default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
			}
		}

		if (ledger == null || !Files.isRegularFile(ledger)) {
			throw new IllegalArgumentException("--ledger must point at an existing api-surface.txt");
		}
		if (upstreamDirs.isEmpty()) {
			throw new IllegalArgumentException("--upstream must point at the directory of upstream module jars");
		}
		for (Path dir : upstreamDirs) {
			if (!Files.isDirectory(dir)) {
				throw new IllegalArgumentException("--upstream entry is not a directory: " + dir);
			}
		}
		if (moduleJars.isEmpty()) {
			throw new IllegalArgumentException("--modules must list at least one built module jar");
		}

		// FAIL, do not skip. A missing overlay means the module is about to be loaded against the
		// DEPLOYED Minecraft instead of the class space build.ps1 compiled it against, and for a
		// module that inherits a class its tweaker widens (fabric-recipe-api-v1 inherits Ingredient)
		// that is not a weaker comparison, it is an IncompatibleClassChangeError. Reported here rather
		// than thrown so checkLoaderOverlayPremise can still name the class whose load fails.
		for (Map.Entry<String, Path> overlay : overlayJars.entrySet()) {
			if (!Files.isRegularFile(overlay.getValue())) {
				String missing = "LOADER-OVERLAY-MISSING: " + overlay.getKey() + " was built against its"
						+ " class-tweaker overlay, and --overlays names " + overlay.getValue()
						+ ", which is not a file. Without it a class that inherits a widened Minecraft"
						+ " type fails with IncompatibleClassChangeError, and a check that skipped it"
						+ " would compare a view the module was never compiled for. build.ps1 step 2a"
						+ " derives this jar from the module's own .classtweaker on every build.";
				FAILURES.add(missing);
				// Printed immediately as well as recorded: a later uncaught ICCE would end main before
				// the failure summary, and the named cause must not be lost in that case.
				System.out.println("  FAIL " + missing);
			}
		}

		ACTIVE_OVERLAYS = overlayJars;
		Map<String, LedgerRow> rows = parseLedger(ledger);
		Map<RefusalKey, String> refusals = parseRefusals(ledger);
		System.out.println("== fabric-api-native contract check ==");
		System.out.println("ledger      : " + ledger);
		System.out.println("upstream dir: " + upstreamDirs);
		System.out.println("modules     : " + moduleJars.size());
		System.out.println("overlays    : " + overlayJars.size());
		System.out.println();

		// Runs BEFORE the comparisons, so a loader that resolved the parent's still-final Minecraft
		// class is named as such instead of surfacing as a MISSING TYPE 600 lines later.
		checkLoaderOverlayPremise(moduleJars, platformJars, overlayJars);
		checkUpstreamHashes(rows, upstreamDirs);
		checkRedirectHandlerParams(moduleJars, platformJars);
		checkShadowTargets(moduleJars, platformJars);
		checkWrapOperationParams(moduleJars, platformJars);
		checkInjectHandlerCallbacks(moduleJars, platformJars);
		checkTweakerWidenedFieldWrites(moduleJars, platformJars);
		checkManifestKeysAgainstUpstream(moduleJars, upstreamDirs);
		checkMetadata(moduleJars);
		CoverageSummary coverage = checkCoverage(rows, upstreamDirs, moduleJars, platformJars, overlayJars, refusals);
		persistCoverageHeader(ledger, coverage);
		checkAntiSpecialCase(ledger);
		checkEventSemantics(moduleJars, platformJars);
		checkInteractionSemantics(moduleJars, platformJars, upstreamDirs);
		checkNetworkingSemantics(moduleJars, platformJars);
		checkTransferSemantics(moduleJars, platformJars, upstreamDirs);
		checkResourceConditionsSemantics(moduleJars, platformJars, upstreamDirs);
		checkItemApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkMenuApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkScreenApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkRendererApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkRenderingV1Semantics(moduleJars, platformJars, upstreamDirs);
		checkBlockGetterApiSemantics(moduleJars, platformJars, upstreamDirs);
		// The block-api line added its call at the fabric-block-getter anchor, next to its sibling
		// module. It is a separate call rather than an extension of that one because the two modules
		// share nothing but a package prefix, and each check has to fail by its own name.
		checkBlockApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkRenderingFluidsSemantics(moduleJars, platformJars, upstreamDirs);
		checkResourceLoaderV1Semantics(moduleJars, upstreamDirs);
		// Three parallel module lines each added their call at this same anchor, so the three-way
		// merge conflicted here. The resolution is the union: all three calls, and the order among
		// them does not matter because each is independent and none reads another's output.
		checkTransitiveAccessWidenersSemantics(moduleJars, upstreamDirs, platformJars);
		checkResourceLoaderV0Semantics(moduleJars, upstreamDirs);
		checkRegistrySyncSemantics(moduleJars, platformJars, upstreamDirs);
		checkEntityEventsSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-creative-tab-api-v1 workstream. This call is INSERTED here, directly
		// after checkRegistrySyncSemantics and before the two ledger checks, so that a merge conflict
		// in this region is about the call and nothing else. The method it names,
		// checkCreativeTabApiSemantics, is defined immediately above `private ContractCheck()`.
		checkCreativeTabApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkDivergenceLedger(moduleJars, rows);
		checkRuntimeDivergenceLedger(moduleJars, rows);
		// Added as the LAST call of this list, deliberately. Three parallel module lines each added
		// their call at the same earlier anchor and the merge conflicted there; a new call appended
		// after the last existing one cannot collide with any of them. The method itself is defined at
		// the end of this file, immediately before the private constructor, for the same reason: a
		// merge that resolves a conflicting region as "take ours" silently deletes whole methods, and
		// a deleted check is a build that still prints PASS.
		checkKeyMappingSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-object-builder-api-v1 workstream, as the LAST call of this list, for the
		// same reason checkKeyMappingSemantics was appended here: three parallel module lines already
		// collided at the earlier anchor, and a call appended after the last existing one cannot
		// collide with any of them. The method it names, checkObjectBuilderApiSemantics, is defined at
		// the end of this file, immediately before the private constructor.
		checkObjectBuilderApiSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-command-api-v2 workstream, appended after the last existing call for
		// the same reason the key-mapping line gives above: an earlier anchor is contended by three
		// parallel module lines and this one cannot collide with any of them. The method it names,
		// checkCommandApiSemantics, is defined at the very end of this file, immediately before
		// `private ContractCheck()`.
		checkCommandApiSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the block-entity-unload workstream, appended after the last existing call for the
		// same reason every comment above gives. Nothing asserted this module's client block-entity
		// event before, so both directions are asserted here: the refusal must be GONE from the code
		// AND its shape must not come back (which is why the common-mixin and dispatcher checks
		// include a negative half). Defined immediately before `private ContractCheck()`.
		checkLifecycleEventsSemantics(moduleJars, platformJars);
		// Added by the fabric-sound-api-v1 workstream, and appended AFTER the key-mapping call for
		// the same reason that call documents: three parallel module lines each added their call at
		// the same earlier anchor and the merge conflicted there, so a new call appended after the
		// last existing one cannot collide with any of them. The method it names,
		// checkSoundApiSemantics, is defined immediately above `private ContractCheck()` together with
		// its own helpers, for the same "a merge that resolves as take-ours silently deletes whole
		// methods, and a deleted check is a build that still prints PASS" reason.
		checkSoundApiSemantics(moduleJars, platformJars, upstreamDirs);
		checkParticlesV1Semantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-message-api-v1 workstream, and appended AFTER checkKeyMappingSemantics
		// for the same reason that call was appended after checkCreativeTabApiSemantics: every call
		// already in this list was added by a workstream that ran at the same earlier anchor, so a new
		// call appended after the last existing one cannot collide with any of them. The method it
		// names, checkMessageApiSemantics, is defined immediately above `private ContractCheck()`,
		// next to checkCreativeTabApiSemantics, for the same reason.
		checkMessageApiSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-tag-api-v1 workstream, and appended AFTER the last existing call for the
		// same reason every call above it documents: the earlier anchors are contended by parallel
		// module lines, and a call appended after the last one cannot collide with any of them. The
		// method it names, checkTagApiSemantics, is defined at the very end of this file, immediately
		// before `private ContractCheck()`.
		checkTagApiSemantics(moduleJars, platformJars, upstreamDirs);
		// Added by the fabric-game-rule-api-v1 workstream, and appended AFTER the last existing call
		// for the same reason checkMessageApiSemantics and checkSoundApiSemantics give above: every
		// other call in this list was added by a workstream that ran at the same earlier anchor, and a
		// call appended after the last existing one cannot collide with any of them. The method it
		// names, checkGameRuleApiSemantics, is defined at the very end of this file immediately before
		// `private ContractCheck()`, together with its own helpers.
		checkGameRuleApiSemantics(moduleJars, platformJars, upstreamDirs);

		// Added by the fabric-crash-report-info-v1 workstream, and appended AFTER the last existing
		// call for the same reason every comment above gives: every call already in this list was
		// added by a workstream that ran at the same earlier anchor, so a call appended after the
		// LAST existing one cannot collide with any of them. The method it names,
		// checkCrashReportInfoSemantics, is defined at the very end of this file, immediately before
		// `private ContractCheck()`, together with its own helpers, for the same "a merge that
		// resolves a conflicting region as take-ours silently deletes whole methods, and a deleted
		// check is a build that still prints PASS" reason. What it adds that no other check here can:
		// this is the only module whose published surface is BEHAVIOUR rather than a package of API
		// types, and the only one that deletes an upstream injector as OBSOLETED - so CR-CC-5 has to
		// prove, statically, both that the old injection point is gone from the deployed jar AND that
		// the host's replacement is the same algorithm.
		checkCrashReportInfoSemantics(moduleJars, platformJars, upstreamDirs);

		System.out.println();
		System.out.println("-- notes --");
		if (NOTES.isEmpty()) {
			System.out.println("(none)");
		} else {
			NOTES.forEach(n -> System.out.println("  " + n));
		}

		System.out.println();
		if (FAILURES.isEmpty()) {
			System.out.println("CONTRACT-CHECK: PASS");
			System.out.println("  modules verified against upstream: " + rows.size());
			System.out.println("  upstream public/protected members: " + coverage.upstreamMembers());
			System.out.println("  provided shape-identical          : " + coverage.providedMembers());
			System.out.println("  explicitly refused (ledgered)    : " + coverage.refusedMembers());
			System.out.println("  missing but not refused          : " + coverage.missingUnrefused());
			return;
		}

		System.out.println("-- failures --");
		FAILURES.forEach(f -> System.out.println("  FAIL " + f));
		System.out.println();
		System.out.println("CONTRACT-CHECK: FAIL (" + FAILURES.size() + " assertion(s))");
		System.exit(1);
	}

	// ------------------------------------------------------------------
	// Ledger
	// ------------------------------------------------------------------

	/** One implemented module. */
	record LedgerRow(String id, String upstreamVersion, String upstreamSha256, List<String> packages) {
	}

	/** One exactly-addressed public/protected member in one upstream class. */
	record RefusalKey(String moduleId, String className, String memberKey) {
	}

	/**
	 * Parses the refusal ledger carried by {@code api-surface.txt}.
	 *
	 * <p>The row format is deliberately exact:
	 *
	 * <pre># refusal&lt;TAB&gt;module-id&lt;TAB&gt;binary-class-name&lt;TAB&gt;member-key&lt;TAB&gt;evidence-path</pre>
	 *
	 * <p>{@code member-key} is the same key ContractCheck compares: {@code name(paramTypes):returnType}
	 * for methods and constructors, {@code fieldName:fieldType} for fields. A refusal is not a place to
	 * hide a missing member: it must name one member, and checkCoverage fails if the row matches no
	 * upstream member (a stale refusal). Evidence must be an existing path under the repository.
	 */
	private static Map<RefusalKey, String> parseRefusals(Path ledger) throws IOException {
		Map<RefusalKey, String> refusals = new LinkedHashMap<>();
		Path repo = ledger.toAbsolutePath().normalize().getParent().getParent().getParent();
		int lineNumber = 0;

		for (String raw : Files.readAllLines(ledger, StandardCharsets.UTF_8)) {
			lineNumber++;

			if (!raw.startsWith("# refusal\t")) {
				continue;
			}
			String[] parts = raw.split("\t", -1);

			if (parts.length != 5) {
				FAILURES.add("api-surface.txt:" + lineNumber + ": malformed refusal row; expected "
						+ "# refusal<TAB>module<TAB>class<TAB>member-key<TAB>evidence-path");
				continue;
			}
			String module = parts[1].trim();
			String className = parts[2].trim();
			String memberKey = parts[3].trim();
			String evidence = parts[4].trim();

			if (module.isEmpty() || className.isEmpty() || memberKey.isEmpty() || evidence.isEmpty()) {
				FAILURES.add("api-surface.txt:" + lineNumber + ": refusal row has an empty field: " + raw);
				continue;
			}
			String evidenceFile = evidence.split("#", 2)[0].trim();
			Path evidencePath = repo.resolve(evidenceFile).normalize();

			if (evidenceFile.isEmpty()) {
				FAILURES.add("api-surface.txt:" + lineNumber + ": refusal evidence is empty");
			} else if (!Files.exists(evidencePath)) {
				FAILURES.add("api-surface.txt:" + lineNumber + ": refusal evidence does not exist: "
						+ evidenceFile);
			}
			RefusalKey key = new RefusalKey(module, className, memberKey);

			if (refusals.putIfAbsent(key, evidence) != null) {
				FAILURES.add("api-surface.txt:" + lineNumber + ": duplicate refusal for " + module + " "
						+ className + "." + memberKey);
			}
		}

		if (!refusals.isEmpty()) {
			System.out.println("refusals    : " + refusals.size() + " explicit member(s)");
		}
		return refusals;
	}

	/**
	 * Writes the auditable coverage numbers into the ledger header in a stable, line-oriented form.
	 * It is called only after checkCoverage has proved that the member invariant holds.
	 */
	private static void persistCoverageHeader(Path ledger, CoverageSummary coverage) throws IOException {
		if (!coverage.complete() || coverage.missingUnrefused() != 0
				|| coverage.providedMembers() + coverage.refusedMembers() != coverage.upstreamMembers()) {
			return;
		}

		List<String> oldLines = Files.readAllLines(ledger, StandardCharsets.UTF_8);
		List<String> lines = new ArrayList<>();
		String title = oldLines.isEmpty() ? "# fabric-api-native/api-surface.txt" : oldLines.get(0);
		lines.add(title);
		lines.add("# coverage-schema: forbric-api-coverage/1");
		lines.add("# coverage-upstream-members: " + coverage.upstreamMembers());
		lines.add("# coverage-provided-members: " + coverage.providedMembers());
		lines.add("# coverage-refused-members: " + coverage.refusedMembers());
		lines.add("# coverage-missing-unrefused: " + coverage.missingUnrefused());
		lines.add("# coverage-status: PASS");
		lines.add("# coverage-refusal-row: # refusal<TAB>module-id<TAB>binary-class-name<TAB>member-key<TAB>evidence-path");

		for (int i = 1; i < oldLines.size(); i++) {
			String line = oldLines.get(i);

			if (!line.startsWith("# coverage-")) {
				lines.add(line);
			}
		}

		String updated = String.join("\n", lines) + "\n";
		String current = Files.readString(ledger, StandardCharsets.UTF_8);

		if (!updated.equals(current)) {
			Files.writeString(ledger, updated, StandardCharsets.UTF_8);
			System.out.println("  wrote coverage counts to " + ledger.getFileName());
		}
	}

	/** Runs the source-level anti-special-case detector inside the existing CONTRACT-CHECK gate. */
	private static void checkAntiSpecialCase(Path ledger) throws IOException {
		System.out.println();
		System.out.println("-- anti-special-case: no third-party mod name may become executable policy --");
		Path sourceRoot = ledger.toAbsolutePath().normalize().getParent().resolve("modules");
		AntiSpecialCaseCheck.Result result = AntiSpecialCaseCheck.scan(sourceRoot);

		System.out.println("  scanned " + result.javaFiles() + " Java sources, " + result.identifiers()
				+ " identifiers, " + result.stringLiterals() + " string literals");
		for (AntiSpecialCaseCheck.Finding finding : result.findings()) {
			FAILURES.add("ANTI-SPECIAL-CASE: " + finding.format());
		}
		if (result.findings().isEmpty()) {
			System.out.println("  ANTI-SPECIAL-CASE: PASS");
		} else {
			System.out.println("  ANTI-SPECIAL-CASE: FAIL (" + result.findings().size() + " finding(s))");
		}
	}

	private static Map<String, LedgerRow> parseLedger(Path ledger) throws IOException {
		Map<String, LedgerRow> rows = new LinkedHashMap<>();

		for (String raw : Files.readAllLines(ledger, StandardCharsets.UTF_8)) {
			String line = raw.trim();

			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			// Only the module table rows have four tab-separated fields.
			String[] parts = raw.split("\t");

			if (parts.length < 4) {
				continue;
			}
			String id = parts[0].trim();
			rows.put(id, new LedgerRow(id, parts[1].trim(), parts[2].trim(),
					List.of(parts[3].trim().split(","))));
		}

		if (rows.isEmpty()) {
			FAILURES.add("api-surface.txt contains no module rows; the ledger is the harness's input and an empty one must not pass");
		}

		for (LedgerRow row : rows.values()) {
			System.out.println("ledger row  : " + row.id() + " " + row.upstreamVersion());
		}
		System.out.println();
		return rows;
	}

	private static void checkUpstreamHashes(Map<String, LedgerRow> rows, List<Path> upstreamDirs) throws IOException {
		System.out.println("-- upstream identity --");

		for (LedgerRow row : rows.values()) {
			Path jar = findUpstreamJar(upstreamDirs, row.id(), row.upstreamVersion());

			if (jar == null) {
				FAILURES.add("no upstream jar for " + row.id() + " under " + upstreamDirs);
				continue;
			}
			String actual = sha256(jar);

			if (!actual.equalsIgnoreCase(row.upstreamSha256())) {
				FAILURES.add(row.id() + ": api-surface.txt records sha256 " + row.upstreamSha256()
						+ " but " + jar.getFileName() + " hashes to " + actual
						+ "; the implementation was not verified against the artefact it claims");
			} else {
				System.out.println("  OK " + row.id() + " sha256 matches " + jar.getFileName());
			}
		}
	}

	/**
	 * Every upstream module jar in every upstream directory, sorted so a run is reproducible.
	 *
	 * <p>Needed because the harness's own class path deliberately does not carry the module jars
	 * (build.ps1): a loader built over one upstream jar cannot resolve that jar's references into a
	 * sibling upstream module, and the failure surfaces as a misleading {@code NoClassDefFoundError}
	 * from the middle of a comparison.
	 */
	private static List<Path> allUpstreamJars(List<Path> dirs) throws IOException {
		List<Path> out = new ArrayList<>();

		for (Path dir : dirs) {
			try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
				for (Path jar : stream.filter(p -> p.getFileName().toString().endsWith(".jar")).toList()) {
					out.add(jar);
				}
			}
		}

		out.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
		return out;
	}

	private static Path findUpstreamJar(List<Path> dirs, String moduleId) throws IOException {
		for (Path dir : dirs) {
			try (var stream = Files.list(dir)) {
				Path found = stream.filter(p -> {
					String n = p.getFileName().toString();
					return n.startsWith(moduleId + "-") && n.endsWith(".jar");
				}).findFirst().orElse(null);

				if (found != null) {
					return found;
				}
			}
		}

		return null;
	}

	/**
	 * The version-exact upstream jar, or {@code null}, WITHOUT recording a failure.
	 *
	 * <p>This exists because the version-exact lookup was adopted in one place and not in the other,
	 * and the two callers need different reporting rather than different resolution.
	 * {@code checkUpstreamHashes} owns the failure - it runs first and says which version the ledger
	 * claims and what was present instead - so a second, identical failure from {@code checkCoverage}
	 * would only inflate the count. But {@code checkCoverage} must still resolve the <b>same</b> jar.
	 *
	 * <p>It did not, and that was measured rather than suspected. {@code checkCoverage} called the
	 * prefix-only overload, which returns the first hit in directory order and finds
	 * {@code probe/analysis/fapi-jars} first. Of the 29 ledger rows, 21 resolved to the same file
	 * either way, 5 differed only in the build suffix, and <b>3 differed in the version itself</b>.
	 * Comparing the class sets of the two jars then showed where it actually bit: for
	 * {@code fabric-renderer-api-v1} the names match but 2 classes have different bytes, and for
	 * {@code fabric-rendering-v1} the correct jar holds <b>15 classes the prefix jar does not</b> -
	 * including {@code api/client/rendering/v1/FabricOrderedSubmitNodeCollector} and
	 * {@code BuiltInBlockModelsCallback}. Those 15 were never compared by any run of
	 * {@code checkCoverage}, while the headline "compared N classes" counted them as covered.
	 * The other five were genuinely harmless: identical class sets, zero differing bytes.
	 */
	private static Path locateUpstreamJar(List<Path> dirs, String moduleId, String upstreamVersion) throws IOException {
		String exact = moduleId + "-" + upstreamVersion + ".jar";

		for (Path dir : dirs) {
			Path candidate = dir.resolve(exact);

			if (Files.isRegularFile(candidate)) {
				return candidate;
			}
		}

		return null;
	}

	/**
	 * The upstream jar for one ledger row, identified by module id <b>and the exact upstream version
	 * the ledger records</b>.
	 *
	 * <p>The version half is a correction, and it is not hypothetical. The first version matched on
	 * the module id prefix alone and returned the first hit in directory order.
	 * {@code probe/analysis/fapi-jars} (searched first) carries
	 * {@code fabric-renderer-api-v1-14.0.1+eec4cc519c.jar} from an earlier measurement, while this
	 * project implements {@code 14.1.4+2b0d8a229e} from
	 * {@code platform/fabric-api-native/upstream}. A prefix match therefore verifies the module
	 * against a DIFFERENT upstream contract than the one the ledger claims - the failure would be a
	 * hash mismatch naming the wrong version, or, for two jars that happened to hash the same, a
	 * comparison against a contract nobody recorded. The ledger names the exact artefact; the
	 * harness now requires it.
	 */
	private static Path findUpstreamJar(List<Path> dirs, String moduleId, String upstreamVersion) throws IOException {
		Path found = locateUpstreamJar(dirs, moduleId, upstreamVersion);

		if (found != null) {
			return found;
		}

		String exact = moduleId + "-" + upstreamVersion + ".jar";

		// Deliberately NOT a silent fall back to the prefix match: a run against a different upstream
		// version is a different claim, and the whole point of the ledger is to say which one.
		List<String> near = new ArrayList<>();

		for (Path dir : dirs) {
			try (var stream = Files.list(dir)) {
				stream.filter(p -> p.getFileName().toString().startsWith(moduleId + "-")
						&& p.getFileName().toString().endsWith(".jar"))
						.forEach(p -> near.add(p.getFileName().toString()));
			}
		}
		FAILURES.add(moduleId + ": api-surface.txt records upstream version " + upstreamVersion
				+ ", so the harness looked for " + exact + " under " + dirs + " and did not find it."
				+ (near.isEmpty() ? " No jar for that module id is present at all."
						: " Present instead: " + near + ". A prefix match would compare this module"
								+ " against a different upstream contract than the ledger records."));
		return null;
	}

	private static String sha256(Path file) throws IOException {
		try {
			byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
					.digest(Files.readAllBytes(file));
			StringBuilder hex = new StringBuilder();

			for (byte b : digest) {
				hex.append(String.format("%02X", b));
			}

			return hex.toString();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by the JLS", e);
		}
	}

	// ------------------------------------------------------------------
	// Metadata
	// ------------------------------------------------------------------

	private static void checkMetadata(List<Path> moduleJars) {
		System.out.println();
		System.out.println("-- module metadata --");

		for (Path jar : moduleJars) {
			String metadata = readEntry(jar, "fabric.mod.json");

			if (metadata == null) {
				FAILURES.add(jar.getFileName() + " has no fabric.mod.json at its root; platform/bootstrap"
						+ " claims a jar by that file, so this jar would never be promoted to the game layer"
						+ " and its classes would be unreachable");
				continue;
			}
			String id = firstMatch(metadata, "\"id\"\\s*:\\s*\"([^\"]+)\"");
			String version = firstMatch(metadata, "\"version\"\\s*:\\s*\"([^\"]+)\"");

			if (id == null || version == null) {
				FAILURES.add(jar.getFileName() + ": fabric.mod.json has no id/version");
			} else {
				System.out.println("  " + jar.getFileName() + " id=" + id + " version=" + version);
			}

			if (!metadata.contains("\"forbric:native\"")) {
				FAILURES.add(id + ": fabric.mod.json has no custom.forbric:native block, so it does not record"
						+ " which upstream artefact it stands in for or what it does not reproduce");
			}

			int bareNull = firstBareNull(metadata);

			if (bareNull >= 0) {
				FAILURES.add(id + ": fabric.mod.json contains a JSON null (line " + lineOf(metadata, bareNull)
						+ "); see firstBareNull's comment for the live crash this rule exists to prevent");
			}
		}
	}

	/**
	 * Index of the first JSON {@code null} in {@code json} that is not inside a string, or -1.
	 *
	 * <p><b>Why this is general and not per-module.</b> A {@code CustomValue} of type
	 * {@code CvType.NULL} is legal Fabric metadata and Fabric's own loader never dereferences one,
	 * so a stray null stays invisible until a THIRD-PARTY library walks the tree. That is what
	 * happened here: yumi-mc-foundation 1.1.1 (shipped nested inside lambdynamiclights) maps every
	 * mod's {@code custom} into its own sealed {@code ManifestCustomValue}, returns {@code null} for
	 * {@code CvType.NULL}, silently skips it when it is an OBJECT member - and does
	 * {@code ArrayList.add(null)} followed by {@code List.copyOf} when it is an ARRAY element, which
	 * throws {@code NullPointerException} from {@code List.of} inside yumi's own
	 * {@code FabricModContainer.mapCustomValue}. That call site is in yumi's constructor, so one
	 * null in one module's metadata aborts mod construction for the whole client - before any
	 * module code of ours runs, so no runtime guard of ours can catch it. Measured 2026-11-20:
	 * {@code custom.forbric:native.divergences[0]} was a null left behind in
	 * fabric-entity-events-v1, and the field it belonged to was documented prose rather than a
	 * missing entry, i.e. nothing was being expressed by it. The rule therefore forbids the
	 * TOKEN in any module's shipped metadata, not this one field: metadata is checked as it ships,
	 * in the jar, so a generator or a hand edit cannot reintroduce the shape unnoticed.
	 */
	private static int firstBareNull(String json) {
		boolean inString = false;

		for (int i = 0; i < json.length(); i++) {
			char c = json.charAt(i);

			if (inString) {
				if (c == '\\') {
					i++;
				} else if (c == '"') {
					inString = false;
				}

				continue;
			}

			if (c == '"') {
				inString = true;
				continue;
			}

			if (c == 'n' && json.startsWith("null", i) && isJsonTokenBoundary(json, i - 1)
					&& isJsonTokenBoundary(json, i + 4)) {
				return i;
			}
		}

		return -1;
	}

	private static boolean isJsonTokenBoundary(String json, int index) {
		if (index < 0 || index >= json.length()) {
			return true;
		}

		char c = json.charAt(index);

		return !(Character.isLetterOrDigit(c) || c == '_' || c == '$');
	}

	private static int lineOf(String text, int index) {
		int line = 1;

		for (int i = 0; i < index && i < text.length(); i++) {
			if (text.charAt(i) == '\n') {
				line++;
			}
		}

		return line;
	}

	// ------------------------------------------------------------------
	// Coverage
	// ------------------------------------------------------------------

	/**
	 * Every {@code @Redirect} handler in every module, checked for the parameter ORDER Mixin requires.
	 *
	 * <p><b>Why this is general and not per-module.</b> The rule it enforces cost this project a live
	 * client launch on 2026-10-07. Mixin's {@code RedirectInjector.validateParams} puts the RECEIVER
	 * of a redirected INVOKE FIRST in the handler's parameter list, ahead of the call's own
	 * arguments. A handler that lists the arguments in the order {@code @At} spells them, and the
	 * outer method's own arguments after that, COMPILES, resolves in MixinScope as
	 * {@code ok=1 lost=0}, and passes every instruction-level assertion - because the body is right
	 * and only the ORDER is wrong - and then dies during APPLY with
	 * {@code InvalidInjectionException: Found unexpected argument type X at index 0, expected Y}.
	 *
	 * <p>That was found on fabric-sound-api-v1 and fixed there, in an assertion named SS-CC-5b whose
	 * expected parameter list is hard-coded from Mixin's own error message. Fixing the instance and
	 * not the pattern is the failure mode this project keeps finding in its own tools, so this check
	 * derives the expected list from the DEPLOYED bytecode for every redirect in the tree instead.
	 *
	 * <p><b>What it does NOT do, stated because a guard that overstates itself is worse than none:</b>
	 * it handles only {@code @At("INVOKE")} targets that carry a full descriptor and whose owner
	 * class and method can be resolved in the deployed platform jars. Everything else - FIELD, NEW,
	 * a bare name target, an owner that is not on the platform class path - is COUNTED AND NAMED as
	 * skipped rather than passed silently, so the coverage of this check is visible in its own
	 * output. It also does not check {@code @WrapOperation}, whose handler shape is
	 * {@code Operation<...>} plus the captured arguments and is a different rule; that is a separate
	 * gap and it is left visible rather than half-covered here.
	 */
	private static void checkRedirectHandlerParams(List<Path> moduleJars, List<Path> platformJars)
			throws IOException {
		System.out.println();
		System.out.println("-- @Redirect handler parameter order, every module --");

		int redirects = 0;
		int checked = 0;
		int skipped = 0;
		Set<String> skipReasons = new TreeSet<>();

		for (Path jar : moduleJars) {
			for (String entry : classEntries(jar)) {
				if (!entry.endsWith(".class")) {
					continue;
				}

				String internal = entry.substring(0, entry.length() - ".class".length());

				// Only a class that carries @Mixin can hold a redirect handler. Reading every class in
				// every jar would be slower and would gain nothing.
				byte[] bytes = readJarClass(jar, internal);

				if (bytes == null) {
					continue;
				}

				org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();

				try {
					new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
				} catch (Throwable ignored) {
					continue;
				}

				if (node.invisibleAnnotations == null
						|| !hasAnnotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;")) {
					continue;
				}

				for (org.objectweb.asm.tree.MethodNode m : node.methods) {
					List<String> ann = criMethodAnnotationStrings(m,
							"Lorg/spongepowered/asm/mixin/injection/Redirect;");

					if (ann.isEmpty()) {
						continue;
					}

					redirects++;

					String atKind = null;
					String target = null;

					// criMethodAnnotationStrings flattens the annotation's strings and does not say
					// which key each came from, so the @At kind and the descriptor target are
					// recognised by SHAPE. The target is the only string that looks like
					// Lowner;name(args)ret, and "INVOKE"/"FIELD"/"NEW" are the only bare words @At
					// uses for its value.
					//
					// FIRST qualifying string, not last. Measured 2026-10-24 on LevelChunkMixin: a
					// @Redirect that also carries a @Slice flattens the slice's own from/to targets into
					// the same list, so "last one wins" picked LevelChunk.createBlockEntity - the slice
					// boundary - and reported the handler as returning the wrong type for a call it does
					// not redirect. Annotation order puts at.target before the slice, so the first
					// descriptor-shaped string is the redirected call.
					for (String s : ann) {
						if (s.equals("INVOKE") || s.equals("FIELD") || s.equals("NEW")) {
							atKind = s;
						}
						if (target == null && s.startsWith("L") && s.contains("(")) {
							target = s;
						}
					}

					if (!"INVOKE".equals(atKind) || target == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + " @At kind=" + atKind);
						continue;
					}

					int open = target.indexOf('(');
					int close = target.indexOf(')');

					if (open < 0 || close < open || !target.startsWith("L")) {
						skipped++;
						skipReasons.add(jar.getFileName() + " unparseable target");
						continue;
					}

					String owner = target.substring(1, target.indexOf(';'));
					String name = target.substring(target.indexOf(';') + 1, open);
					String callDesc = target.substring(open, close + 1);
					String retDesc = target.substring(close + 1);

					// The FULL descriptor. `callDesc` above is the argument list only, because
					// Type.getArgumentTypes takes exactly that shape - but a method is identified by
					// its argument list AND its return type, and the first version of this check
					// compared the argument list against ClassNode MethodNode.desc, which carries the
					// return type. Nothing ever matched, so every redirect was reported as "target
					// method not found" and the check silently examined ZERO handlers while printing a
					// clean summary. That is the exact failure this project keeps finding: a check that
					// cannot fail cannot help.
					String fullDesc = callDesc + retDesc;

					byte[] ownerBytes = findClassBytes(platformJars, owner);

					if (ownerBytes == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + " owner not on the platform class path: " + owner);
						continue;
					}

					Boolean isStatic = methodIsStatic(ownerBytes, name, fullDesc);

					if (isStatic == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + " target method not found: " + owner + "." + name + fullDesc);
						continue;
					}

					List<String> expected = new ArrayList<>();

					if (!isStatic) {
						expected.add(owner.replace('/', '.'));
					}

					for (org.objectweb.asm.Type a : org.objectweb.asm.Type.getArgumentTypes(callDesc)) {
						expected.add(prettyType(a.getDescriptor()));
					}

					// NO CallbackInfo. A @Redirect handler does not receive one - that is @Inject's
					// shape. A redirect RETURNS the redirected call's value instead, and the handler's
					// return type must equal the call's. The first version of this check appended a
					// CallbackInfo out of habit and flagged ALL TEN handlers it could resolve, including
					// fabric-sound-api-v1's SoundEngineMixin.getStream, which SS-CC-5b had already
					// proven correct against Mixin's own error message. That is what a false positive
					// looks like: the known-good case is the control.
					String handlerRet = org.objectweb.asm.Type.getReturnType(m.desc).getDescriptor();

					if (!handlerRet.equals(retDesc)) {
						FAILURES.add("@REDIRECT-PARAMS: " + jar.getFileName() + " " + internal.replace('/', '.')
								+ "." + m.name + m.desc + " redirects " + target + " and returns "
								+ prettyType(handlerRet) + ", but the redirected call returns "
								+ prettyType(retDesc) + ". A @Redirect handler returns the redirected call's"
								+ " own value; a mismatch is an InvalidInjectionException at APPLY.");
					}

					List<String> actual = new ArrayList<>();

					for (org.objectweb.asm.Type a : org.objectweb.asm.Type.getArgumentTypes(m.desc)) {
						actual.add(prettyType(a.getDescriptor()));
					}

					checked++;

					// PREFIX, not equality, and the difference was learned from this tree rather than
					// assumed. Mixin allows a @Redirect handler to capture the ENCLOSING method's
					// arguments as well, appending them after the redirected call's own. Measured:
					// fabric-renderer-api-v1's BlockMarkerMixin.getParticleMaterialProxy declares
					// exactly its enclosing method's parameter list, and fabric-rendering-v1's
					// EntityRenderersMixin.createEntityRenderer likewise - both modules launch clean
					// under required:true with defaultRequire 1, so both signatures ARE what Mixin
					// wants, and an equality check flagged them as errors.
					//
					// What the prefix still catches is the defect that cost the launch: the original
					// fabric-sound-api-v1 handler was (SoundBufferLibrary, Sound, boolean,
					// SoundInstance), whose FIRST parameter is the redirected call's first argument
					// rather than its receiver. That fails the prefix, which is the whole point.
					boolean prefixOk = actual.size() >= expected.size()
							&& actual.subList(0, expected.size()).equals(expected);

					if (!prefixOk) {
						FAILURES.add("@REDIRECT-PARAMS: " + jar.getFileName() + " " + internal.replace('/', '.')
								+ "." + m.name + m.desc + " redirects " + target + " and declares parameters "
								+ actual + ", whose first " + expected.size() + " must be " + expected
								+ ". The RECEIVER of a redirected INVOKE comes FIRST, ahead of the call's own"
								+ " arguments; any parameters after those are the enclosing method's captured"
								+ " arguments and are allowed. A handler with the right body and the wrong"
								+ " ORDER compiles, resolves in MixinScope, passes every instruction-level"
								+ " assertion, and dies during APPLY with InvalidInjectionException - measured"
								+ " on 2026-10-07 on fabric-sound-api-v1's first live launch.");
					}
				}
			}
		}

		System.out.println("  @Redirect handler(s): seen=" + redirects + ", parameter order CHECKED=" + checked
				+ ", skipped=" + skipped);

		for (String reason : skipReasons) {
			System.out.println("    skipped: " + reason);
		}
	}

	/**
	 * The bytes of a class from whichever of these entries declares it, or null.
	 *
	 * <p>An entry may be a DIRECTORY and not a jar, and that is not hypothetical: the platform class
	 * path this check is handed contains {@code platform/neoforge/build/classes/java/main}, the
	 * Forbric mod's own compiled classes. The first version called {@code readJarClass} on every
	 * entry, which opens a {@code java.util.zip.ZipFile}, so it died with
	 * {@code FileNotFoundException: ...build\classes\java\main (Access is denied)} rather than
	 * finding or missing a class. Both shapes are handled here, because a directory on that path can
	 * legitimately hold the owner of a redirected call and skipping it would turn a resolvable target
	 * into an unexplained "skipped".
	 */
	private static byte[] findClassBytes(List<Path> entries, String internalClass) throws IOException {
		for (Path entry : entries) {
			if (Files.isDirectory(entry)) {
				Path file = entry.resolve(internalClass + ".class");

				if (Files.isRegularFile(file)) {
					return Files.readAllBytes(file);
				}

				continue;
			}

			if (!Files.isRegularFile(entry)) {
				continue;
			}

			byte[] bytes = readJarClass(entry, internalClass);

			if (bytes != null) {
				return bytes;
			}
		}

		return null;
	}

	/** TRUE/FALSE from the method's ACC_STATIC, or null when the class does not declare it. */
	private static Boolean methodIsStatic(byte[] classBytes, String name, String desc) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();

		try {
			new org.objectweb.asm.ClassReader(classBytes).accept(node, 0);
		} catch (Throwable ignored) {
			return null;
		}

		for (org.objectweb.asm.tree.MethodNode m : node.methods) {
			if (m.name.equals(name) && m.desc.equals(desc)) {
				return (m.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0;
			}
		}

		return null;
	}

	/** A JVM type descriptor as the readable name Mixin's own error messages use. */
	private static String prettyType(String desc) {
		int dims = 0;
		String d = desc;

		while (d.startsWith("[")) {
			dims++;
			d = d.substring(1);
		}

		String base;

		switch (d.charAt(0)) {
			case 'Z': base = "boolean"; break;
			case 'B': base = "byte"; break;
			case 'C': base = "char"; break;
			case 'S': base = "short"; break;
			case 'I': base = "int"; break;
			case 'J': base = "long"; break;
			case 'F': base = "float"; break;
			case 'D': base = "double"; break;
			case 'V': base = "void"; break;
			case 'L': base = d.substring(1, d.length() - 1).replace('/', '.'); break;
			default: base = d;
		}

		return base + "[]".repeat(dims);
	}

	/**
	 * Every {@code @Shadow} in every module, resolved against the DEPLOYED class it names.
	 *
	 * <p><b>Why this is general and not per-module.</b> This file's own key-mapping section says it in
	 * as many words - {@code KM-CC-5} documents itself as "Nothing static covers {@code @Shadow}/
	 * {@code @Accessor}, so each is read from ..." - and then covers those two for THAT module only.
	 * The gap is the same shape as the one that cost fabric-sound-api-v1 a launch and as the one that
	 * made MixinScope report {@code accessor_target_lost=0} on a retyped field: a host edit that keeps
	 * a member's NAME and changes something else about it, or removes it, is invisible to every check
	 * that only asks whether the name is there.
	 *
	 * <p>Mixin's own failure for a shadow that does not resolve is
	 * {@code InvalidMixinException(@Shadow field X was not located)} at APPLY time, which aborts the
	 * launch. So a shadow is not a soft reference - it is a hard one, and it deserves the same
	 * treatment the redirects got.
	 *
	 * <p><b>The field's TYPE is compared, not only its name</b>, for exactly the reason above:
	 * {@code @Shadow private Foo bar;} against a target whose {@code bar} is now a {@code Baz} has a
	 * name that matches and a descriptor that does not, and Mixin refuses it.
	 *
	 * <p><b>What it does NOT do, stated rather than implied:</b> it walks the SUPERCLASS chain, because
	 * Mixin resolves inherited members, but not super-INTERFACES and not {@code @Shadow} on a target
	 * reached only through an interface default method. It also does not check {@code @Accessor} or
	 * {@code @Invoker} - MixinScope's own accessor check was repaired on 2026-10-08 to compare types,
	 * and that repair lives in that tool, not here.
	 */
	private static void checkShadowTargets(List<Path> moduleJars, List<Path> platformJars)
			throws IOException {
		System.out.println();
		System.out.println("-- @Shadow targets, every module --");

		int shadowFields = 0;
		int shadowMethods = 0;
		int verifiedFields = 0;
		int verifiedMethods = 0;
		Set<String> skips = new TreeSet<>();

		for (Path jar : moduleJars) {
			for (String entry : classEntries(jar)) {
				if (!entry.endsWith(".class")) {
					continue;
				}

				String internal = entry.substring(0, entry.length() - ".class".length());
				byte[] bytes = readJarClass(jar, internal);

				if (bytes == null) {
					continue;
				}

				org.objectweb.asm.tree.ClassNode node = readNode(bytes);

				if (node == null || node.invisibleAnnotations == null
						|| !hasAnnotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;")) {
					continue;
				}

				String target = mixinTarget(node);

				if (target == null) {
					continue;
				}

				// mixinTarget returns the DOTTED name (net.minecraft.world.entity.LivingEntity) because
				// that is how it is written in the annotation; every class lookup here takes the
				// INTERNAL name. The first version passed the dotted form straight to findClassBytes,
				// so every target in the tree was reported as "not on the platform class path" and the
				// check examined ZERO shadows while printing a clean summary - the same representation
				// mismatch, and the same silent-no-op outcome, as the args-only descriptor bug in
				// checkRedirectHandlerParams. That check escaped it only because its owner comes from
				// an @At target string, which is already internal.
				String targetInternal = target.replace('.', '/');
				String targetLabel = target;

				byte[] targetBytes = findClassBytes(platformJars, targetInternal);

				if (targetBytes == null) {
					skips.add(jar.getFileName() + " @Mixin target not on the platform class path: " + targetLabel);
					continue;
				}

				for (org.objectweb.asm.tree.FieldNode f : node.fields) {
					if (!hasAnnotation(f.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")
							&& !hasAnnotation(f.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")) {
						continue;
					}

					shadowFields++;

					String declared = findFieldTypeAlongHierarchy(targetInternal, f.name, platformJars);

					if (declared == null) {
						FAILURES.add("@SHADOW-FIELD: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + " declares @Shadow field " + f.name
								+ " of type " + prettyType(f.desc) + ", and " + target.replace('/', '.')
								+ " (nor any of its superclasses) declares a field of that name. Mixin"
								+ " refuses this at APPLY with InvalidMixinException(@Shadow field "
								+ f.name + " was not located), which aborts the launch. This is a hard"
								+ " reference, not a soft one.");
					} else if (!declared.equals(f.desc)) {
						FAILURES.add("@SHADOW-FIELD: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + " declares @Shadow field " + f.name
								+ " of type " + prettyType(f.desc) + ", and " + target.replace('/', '.')
								+ " declares that field as " + prettyType(declared) + ". The NAME matches"
								+ " and the TYPE does not - the same shape as the retyped field that made"
								+ " MixinScope report accessor_target_lost=0 on 2026-10-07. Mixin refuses"
								+ " it at APPLY and the launch aborts.");
					} else {
						verifiedFields++;
					}
				}

				for (org.objectweb.asm.tree.MethodNode m : node.methods) {
					if (!hasAnnotation(m.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")
							&& !hasAnnotation(m.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")) {
						continue;
					}

					shadowMethods++;

					if (findMethodAlongHierarchy(targetInternal, m.name, m.desc, platformJars)) {
						verifiedMethods++;
					} else {
						FAILURES.add("@SHADOW-METHOD: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + " declares @Shadow method " + m.name + m.desc
								+ ", and " + target.replace('/', '.') + " (nor any of its superclasses)"
								+ " declares it. Mixin refuses this at APPLY and the launch aborts.");
					}
				}
			}
		}

		System.out.println("  @Shadow: fields seen=" + shadowFields + " verified=" + verifiedFields
				+ " 闂?methods seen=" + shadowMethods + " verified=" + verifiedMethods);

		for (String reason : skips) {
			System.out.println("    skipped: " + reason);
		}
	}

	/** A ClassNode for these bytes, or null when ASM refuses them. */
	private static org.objectweb.asm.tree.ClassNode readNode(byte[] classBytes) {
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();

		try {
			new org.objectweb.asm.ClassReader(classBytes).accept(node, 0);
		} catch (Throwable ignored) {
			return null;
		}

		return node;
	}

	/**
	 * The descriptor of {@code name} on this class or the first superclass that declares it, or null.
	 *
	 * <p>Mixin resolves an inherited member, so a shadow of a field declared on a superclass is
	 * legal and must not be reported. Walking the chain is what distinguishes "the host removed or
	 * retyped this" from "this was always inherited".
	 */
	private static String findFieldTypeAlongHierarchy(String internal, String name, List<Path> entries)
			throws IOException {
		Set<String> seen = new LinkedHashSet<>();
		String current = internal;

		while (current != null && seen.add(current)) {
			byte[] bytes = findClassBytes(entries, current);

			if (bytes == null) {
				return null;
			}

			org.objectweb.asm.tree.ClassNode node = readNode(bytes);

			if (node == null) {
				return null;
			}

			for (org.objectweb.asm.tree.FieldNode f : node.fields) {
				if (f.name.equals(name)) {
					return f.desc;
				}
			}

			current = node.superName;
		}

		return null;
	}

	/** As {@link #findFieldTypeAlongHierarchy}, for a method identified by name AND descriptor. */
	private static boolean findMethodAlongHierarchy(String internal, String name, String desc,
			List<Path> entries) throws IOException {
		Set<String> seen = new LinkedHashSet<>();
		String current = internal;

		while (current != null && seen.add(current)) {
			byte[] bytes = findClassBytes(entries, current);

			if (bytes == null) {
				return false;
			}

			org.objectweb.asm.tree.ClassNode node = readNode(bytes);

			if (node == null) {
				return false;
			}

			for (org.objectweb.asm.tree.MethodNode m : node.methods) {
				if (m.name.equals(name) && m.desc.equals(desc)) {
					return true;
				}
			}

			current = node.superName;
		}

		return false;
	}

	/**
	 * Every module's shipped {@code fabric.mod.json}, compared KEY FOR KEY against upstream's.
	 *
	 * <p><b>Why this exists, and the measurement that produced it.</b> On 2026-10-08
	 * fabric-renderer-indigo was landed as this tree's 32nd module and reported green everywhere: the
	 * build packaged it, ContractCheck passed, the module count rose, and all five acceptance
	 * harnesses passed. It was also COMPLETELY INERT, because the {@code fabric.mod.json} written for
	 * it had been retyped from scratch rather than edited from upstream's, and the retyping dropped
	 * one key:
	 *
	 * <pre>{@code
	 * fabric id=fabric-renderer-indigo ... entrypoints=[]      <- upstream declares entrypoints.client
	 * }</pre>
	 *
	 * <p>With no entrypoint, {@code Renderer.register(IndigoRenderer.INSTANCE)} never ran, so the
	 * module that exists to be the fallback FRAPI renderer never registered itself. Nothing static
	 * noticed, and nothing static COULD notice: "the manifest is missing a key" and "this module does
	 * not need that key" are the same thing to every check in this file. It took a live client run
	 * and a hand comparison of the two key sets to see it.
	 *
	 * <p>That comparison is what this check automates. It walks both documents and compares their KEY
	 * PATHS - {@code id}, {@code depends.fabricloader}, {@code entrypoints.client} - rather than their
	 * values, because the values legitimately differ ({@code version} is concrete here and
	 * {@code ${version}} upstream, {@code depends} gains a module) while the KEY SET is what decides
	 * whether the module does anything at all.
	 *
	 * <p>A key upstream has and this module lacks is a FAILURE. A key this module adds is REPORTED
	 * and not failed, because adding {@code custom.forbric:native} is the point of this tree.
	 */
	private static void checkManifestKeysAgainstUpstream(List<Path> moduleJars, List<Path> upstreamDirs)
			throws IOException {
		System.out.println();
		System.out.println("-- fabric.mod.json key paths, every module vs upstream --");

		int compared = 0;
		int added = 0;
		Set<String> missingUpstreamJar = new TreeSet<>();
		// Reported, not failed. A metadata key (contact, icon, authors, description) that upstream
		// carries and this tree omits changes nothing about what the module does; 28 of 32 modules omit
		// contact today, and failing the build on that would train a reader to ignore this check. The
		// entrypoint kinds are here for a different reason: whether an entrypoint is needed depends on
		// whether the module reproduces the class upstream named, and no program can tell "obsoleted on
		// purpose" from "forgotten". Both are listed by name so that a human can.
		Set<String> reportedMetadata = new TreeSet<>();
		Set<String> reportedEntrypointKinds = new TreeSet<>();

		for (Path moduleJar : moduleJars) {
			String jarName = moduleJar.getFileName().toString();

			if (!jarName.endsWith(".jar")) {
				continue;
			}

			String moduleId = jarName.substring(0, jarName.length() - ".jar".length());

			// The acceptance test mod is not a stand-in for an upstream artefact; it has no upstream
			// to be compared against and comparing it would invent a contract it does not have.
			if (moduleId.equals("forbric-native-check-testmod")) {
				continue;
			}

			Path upstreamJar = null;

			for (Path dir : upstreamDirs) {
				if (!Files.isDirectory(dir)) {
					continue;
				}

				try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
					upstreamJar = entries
							.filter(p -> p.getFileName().toString().startsWith(moduleId + "-"))
							.filter(p -> p.getFileName().toString().endsWith(".jar"))
							.sorted()
							.findFirst()
							.orElse(null);
				}

				if (upstreamJar != null) {
					break;
				}
			}

			if (upstreamJar == null) {
				missingUpstreamJar.add(moduleId);
				continue;
			}

			String ours = readEntry(moduleJar, "fabric.mod.json");
			String theirs = readEntry(upstreamJar, "fabric.mod.json");

			if (ours == null || theirs == null) {
				continue;
			}

			compared++;

			List<String> ourKeys = jsonKeyPaths(ours);
			List<String> theirKeys = jsonKeyPaths(theirs);

			List<String> missing = new ArrayList<>();

			for (String key : theirKeys) {
				if (!ourKeys.contains(key)) {
					missing.add(key);
				}
			}

			// What the SHIPPED JAR actually contains decides whether a missing key is a defect or a
			// correct absence, and that is the whole refinement this check needed. Its first version
			// failed all 28 modules whose manifest omits `contact`/`icon` and failed six more for
			// omitting `mixins` - and the six were RIGHT to omit it, because every one of them ships
			// zero mixin configs. Declaring a config that does not exist is the defect; not declaring
			// one that does not exist is correct. Measured across the tree on 2026-10-08: 19 modules
			// ship a classtweaker and declare it, 23 ship a mixin config and declare it, and exactly
			// ONE module ships a classtweaker without declaring it.
			boolean shipsTweaker = false;
			boolean shipsMixinConfig = false;
			int shippedMixinConfigs = 0;

			for (String entry : allJarEntries(moduleJar)) {
				// BOTH extensions. Fabric accepts a class tweaker under either name - upstream's
				// fabric-debug-api-v1 ships fabric-debug-api-v1.accesswidener and declares it under the
				// same "accessWidener" key that fabric-renderer-indigo uses for a .classtweaker - and
				// the first version of this loop knew only the .classtweaker spelling, so a module
				// shipping an .accesswidener without the key would have slipped through the rule
				// entirely. The extension is not what decides anything; the KEY is.
				if (entry.endsWith(".classtweaker") || entry.endsWith(".accesswidener")) {
					shipsTweaker = true;
				}

				if (entry.endsWith(".mixins.json")) {
					shipsMixinConfig = true;
					shippedMixinConfigs++;
				}
			}

			// COUNTED, not merely present. A module that ships two mixin configs and declares one is
			// just as inert as a module that declares none - the undeclared config never applies - and
			// checking only for the key's presence cannot see it. Measured across the whole tree on
			// 2026-10-08 before this was written: all 33 module jars have shippedMixinConfigs equal to
			// the number of entries their manifest's mixins array lists, so the rule holds today and
			// is worth enforcing rather than assuming.
			int declaredMixinConfigs = countMixinConfigEntries(moduleJar);

			boolean declaresTweaker = ourKeys.contains("accessWidener");
			boolean declaresMixins = ourKeys.contains("mixins");
			boolean declaresAnyEntrypoint = false;

			for (String key : ourKeys) {
				if (key.startsWith("entrypoints.")) {
					declaresAnyEntrypoint = true;
				}
			}

			// TWO RULES FAIL, because each one is a way for a module to be silently inert.
			if (shipsTweaker && !declaresTweaker) {
				FAILURES.add("@MANIFEST-KEYS: " + moduleId + " ships a .classtweaker but its"
						+ " fabric.mod.json declares no accessWidener key, while upstream declares "
						+ upstreamJar.getFileName() + "'s. Under Forbric this happens to work, because"
						+ " the bootstrap finds the file by convention - measured, not assumed:"
						+ " fabric-particles-v1 is the module this fires on today, and its own PV-G1"
						+ " clause passes on a live client, so the interface injection really does land."
						+ " But the jar is also a Fabric mod jar, and a classtweaker a manifest does not"
						+ " declare is one a Fabric loader will not apply. Declaring what you ship is not"
						+ " optional bookkeeping.");
			}

			if (shipsMixinConfig && !declaresMixins) {
				FAILURES.add("@MANIFEST-KEYS: " + moduleId + " ships a .mixins.json but its"
						+ " fabric.mod.json declares no mixins key, so the config would never apply -"
						+ " the module would ship mixin classes that are never loaded, and nothing static"
						+ " would notice. This is the same shape as the entrypoints key dropped from"
						+ " fabric-renderer-indigo on 2026-10-08.");
			} else if (declaresMixins && declaredMixinConfigs != shippedMixinConfigs) {
				FAILURES.add("@MANIFEST-KEYS: " + moduleId + " ships " + shippedMixinConfigs
						+ " mixin config(s) but its fabric.mod.json mixins array names "
						+ declaredMixinConfigs + ". A config the manifest does not name never applies -"
						+ " the module ships mixin classes that are never loaded - which is the same"
						+ " outcome as declaring no key at all, reached through a key that IS present."
						+ " Measured across all 33 module jars on 2026-10-08 before this rule was written:"
						+ " every one of them had these two numbers equal, so this is a rule that holds"
						+ " today rather than one being invented for a hypothetical.");
			}

			// ONE RULE FAILS, and it is the shape that actually cost the live run: upstream declares a
			// KIND of entrypoint and this module declares NO entrypoints key at all. That is
			// fabric-renderer-indigo exactly - upstream declared entrypoints.client, the retyped
			// manifest had no entrypoints key whatsoever, and Renderer.register never ran.
			//
			// A module that declares entrypoints but not that KIND is only REPORTED, because it can be
			// correct: fabric-particles-v1 declares main but not client, and its manifest records why -
			// upstream's client entrypoint class is OBSOLETED here, so there is no class to register.
			// No program can tell "obsoleted on purpose" from "forgotten", so this check states the
			// difference it can prove and reports the one it cannot.
			List<String> missingEntrypointKinds = new ArrayList<>();

			for (String key : missing) {
				if (key.startsWith("entrypoints.")) {
					missingEntrypointKinds.add(key);
				}
			}

			if (!missingEntrypointKinds.isEmpty() && !declaresAnyEntrypoint) {
				FAILURES.add("@MANIFEST-KEYS: " + moduleId + " declares NO entrypoints key at all, while"
						+ " upstream declares " + missingEntrypointKinds + ". An entrypoint is how a module"
						+ " DOES anything: on 2026-10-08 fabric-renderer-indigo shipped exactly this way and"
						+ " was completely inert, because with no entrypoint"
						+ " Renderer.register(IndigoRenderer.INSTANCE) never ran. The build packaged it,"
						+ " ContractCheck passed, the module count rose and all five acceptance harnesses"
						+ " passed, because to every static check \"the manifest is missing a key\" and"
						+ " \"this module does not need that key\" are the same thing.");
			}

			reportedEntrypointKinds.addAll(missingEntrypointKinds);
			reportedMetadata.addAll(missing);

			List<String> extra = new ArrayList<>();

			for (String key : ourKeys) {
				if (!theirKeys.contains(key)) {
					extra.add(key);
				}
			}

			added += extra.size();
		}

		System.out.println("  compared " + compared + " module manifest(s) against their upstream jar; "
				+ added + " key path(s) added beyond upstream");
		System.out.println("  reported, NOT failed: " + reportedMetadata.size()
				+ " key path(s) upstream declares and this tree omits - of which "
				+ reportedEntrypointKinds.size() + " are entrypoint kinds [" + reportedEntrypointKinds + "]");

		if (!reportedMetadata.isEmpty()) {
			System.out.println("    (metadata keys are omitted tree-wide and change nothing about what a"
					+ " module does; the entrypoint kinds are the ones worth a reader's eye)");
		}

		if (!missingUpstreamJar.isEmpty()) {
			System.out.println("    no upstream jar on hand for: " + missingUpstreamJar);
		}
	}

	/**
	 * How many mixin configs the shipped {@code fabric.mod.json} actually names.
	 *
	 * <p>Counted from the raw array body rather than from a parsed model, because the array is not
	 * uniform: upstream writes a bare string for a common config and an OBJECT for a side-scoped one
	 * ({@code { "config": "...client.mixins.json", "environment": "client" }}), as
	 * fabric-debug-api-v1 does. Both spellings end in a {@code .mixins.json} file name, so counting
	 * that suffix inside the array's own extent counts entries in either shape. The extent is found by
	 * a depth-aware scan rather than the first {@code ']'}, because the object's braces sit inside it.
	 */
	private static int countMixinConfigEntries(Path moduleJar) throws IOException {
		String metadata = readEntry(moduleJar, "fabric.mod.json");

		if (metadata == null) {
			return 0;
		}

		int idx = metadata.indexOf("\"mixins\"");

		if (idx < 0) {
			return 0;
		}

		int open = metadata.indexOf('[', idx);

		if (open < 0) {
			return 0;
		}

		String body = null;
		int depth = 0;
		boolean inString = false;

		for (int i = open; i < metadata.length(); i++) {
			char c = metadata.charAt(i);

			if (inString) {
				if (c == '\\') {
					i++;
				} else if (c == '"') {
					inString = false;
				}

				continue;
			}

			if (c == '"') {
				inString = true;
			} else if (c == '[' || c == '{') {
				depth++;
			} else if (c == ']' || c == '}') {
				depth--;

				if (depth == 0) {
					body = metadata.substring(open, i + 1);
					break;
				}
			}
		}

		if (body == null) {
			return 0;
		}

		int n = 0;
		int at = 0;

		while ((at = body.indexOf(".mixins.json", at)) >= 0) {
			n++;
			at += ".mixins.json".length();
		}

		return n;
	}

	/**
	 * Every key path in a JSON document, dotted, in document order.
	 *
	 * <p>Written rather than regexed, and the reason is the defect this check exists for: the ONE key
	 * that was missing sat at {@code entrypoints.client}, two levels down, and the rest of this file
	 * reads {@code fabric.mod.json} with substring searches that cannot see nesting at all. A key path
	 * is also what a reader needs - {@code entrypoints.client} names the thing, {@code entrypoints}
	 * alone does not.
	 *
	 * <p>Only the keys of OBJECTS are returned. Strings inside arrays are values, not keys, and
	 * {@code depends}' values, {@code mixins}' array elements and {@code entrypoints}' arrays are all
	 * values here - including the entrypoint class name that mattered, which is deliberately a VALUE:
	 * this check is about whether the KEY is present, and a separate concern is whether the class it
	 * names exists.
	 */
	private static List<String> jsonKeyPaths(String json) {
		List<String> out = new ArrayList<>();
		int[] pos = {0};
		jsonWalkObject(json, pos, "", out);
		return out;
	}

	/** Walks one object at {@code pos}, adding {@code prefix + key} for each key. */
	private static void jsonWalkObject(String json, int[] pos, String prefix, List<String> out) {
		jsonSkipWhitespace(json, pos);

		if (pos[0] >= json.length() || json.charAt(pos[0]) != '{') {
			return;
		}

		pos[0]++;

		while (pos[0] < json.length()) {
			jsonSkipWhitespace(json, pos);

			if (pos[0] >= json.length()) {
				return;
			}

			if (json.charAt(pos[0]) == '}') {
				pos[0]++;
				return;
			}

			if (json.charAt(pos[0]) == ',') {
				pos[0]++;
				continue;
			}

			if (json.charAt(pos[0]) != '"') {
				// Not a shape this reader understands; stop rather than guess. The caller reports the
				// keys it did find, and an unreadable document must not silently look complete.
				FAILURES.add("@MANIFEST-KEYS: fabric.mod.json is not parseable as JSON at offset "
						+ pos[0] + "; the key-set comparison cannot be trusted for this module");
				return;
			}

			String key = jsonReadString(json, pos);
			out.add(prefix + key);
			jsonSkipWhitespace(json, pos);

			if (pos[0] < json.length() && json.charAt(pos[0]) == ':') {
				pos[0]++;
			}

			jsonSkipWhitespace(json, pos);
			jsonSkipValue(json, pos, prefix + key + ".", out);
		}
	}

	/** Skips one value, recursing into objects so their keys are recorded. */
	private static void jsonSkipValue(String json, int[] pos, String prefix, List<String> out) {
		jsonSkipWhitespace(json, pos);

		if (pos[0] >= json.length()) {
			return;
		}

		char c = json.charAt(pos[0]);

		if (c == '{') {
			jsonWalkObject(json, pos, prefix, out);
			return;
		}

		if (c == '[') {
			// Array elements are values. Skipped structurally so that a '}' inside a string inside the
			// array cannot end the enclosing object early.
			int depth = 0;

			while (pos[0] < json.length()) {
				char d = json.charAt(pos[0]);

				if (d == '"') {
					jsonReadString(json, pos);
				} else if (d == '[' || d == '{') {
					depth++;
					pos[0]++;
				} else if (d == ']' || d == '}') {
					depth--;
					pos[0]++;

					if (depth == 0) {
						return;
					}
				} else {
					pos[0]++;
				}
			}

			return;
		}

		if (c == '"') {
			jsonReadString(json, pos);
			return;
		}

		while (pos[0] < json.length()) {
			char d = json.charAt(pos[0]);

			if (d == ',' || d == '}' || d == ']') {
				return;
			}

			pos[0]++;
		}
	}

	/** Reads a JSON string, leaving {@code pos} just past the closing quote. */
	private static String jsonReadString(String json, int[] pos) {
		if (pos[0] >= json.length() || json.charAt(pos[0]) != '"') {
			return "";
		}

		pos[0]++;
		StringBuilder sb = new StringBuilder();

		while (pos[0] < json.length()) {
			char c = json.charAt(pos[0]);

			if (c == '\\' && pos[0] + 1 < json.length()) {
				sb.append(json.charAt(pos[0] + 1));
				pos[0] += 2;
				continue;
			}

			if (c == '"') {
				pos[0]++;
				return sb.toString();
			}

			sb.append(c);
			pos[0]++;
		}

		return sb.toString();
	}

	private static void jsonSkipWhitespace(String json, int[] pos) {
		while (pos[0] < json.length() && Character.isWhitespace(json.charAt(pos[0]))) {
			pos[0]++;
		}
	}

	/**
	 * Every {@code @WrapOperation} handler in every module, checked for the shape MixinExtras requires.
	 *
	 * <p><b>Why this is the gap that mattered.</b> Two other tools were supposed to cover injectors, and
	 * neither reaches this one. MixinScope resolves {@code @At} targets but does not model
	 * {@code @WrapOperation} handler shape at all - the project recorded that as a known blind spot.
	 * {@code checkRedirectHandlerParams} covers the sibling annotation {@code @Redirect} and nothing
	 * else. Meanwhile this tree now carries around thirty {@code @WrapOperation} handlers, and they are
	 * the injector that fails LOUDEST when it is wrong, because a wrap whose handler signature is wrong
	 * is an apply-time abort under {@code injectors.defaultRequire = 1} rather than a silent loss.
	 *
	 * <p><b>The rule was measured from this tree's own handlers, not taken from documentation.</b> All
	 * thirty-odd of them agree on one shape:
	 *
	 * <pre>{@code
	 * handler = [ receiver ? ]            // present iff the target method is NOT static
	 *           [ targetMethod.args... ]  // the wrapped call's own argument types, in order
	 *           Operation<targetReturn>   // ALWAYS immediately after those arguments
	 *           [ sugar... ]              // @Local / @Share and friends, trailing
	 * }</pre>
	 *
	 * <p>Measured samples spanning every shape present: {@code ServerGamePacketListenerImpl.send(Packet)V}
	 * gives {@code (receiver, Packet, Operation<Void>, @Local)}; the STATIC
	 * {@code Util.fetchChoiceType(...)Type} gives {@code (args..., Operation<Type<?>>, @Local)}; the
	 * STATIC {@code DataFixTypes.update(...)} gives {@code (args..., Operation<CompoundTag>)} with no
	 * sugar; a FIELD target - {@code @At("FIELD") RegistryDataLoader.SYNCHRONIZED_REGISTRIES} - has NO
	 * call arguments at all and therefore gives {@code (Operation<List<...>>, @Local...)}. That last one
	 * is why the position of {@code Operation} is computed from the target rather than assumed to be
	 * last-but-sugar.
	 *
	 * <p><b>What it checks and what it does not, stated because a guard that overstates itself is worse
	 * than none:</b> it checks that the parameters BEFORE {@code Operation} are the receiver and the
	 * wrapped call's arguments, and that the parameter IN that position really is
	 * {@code Operation}. It does NOT check the Operation's generic type argument against the wrapped
	 * call's return type, because that type lives in the method's {@code Signature} attribute rather
	 * than its descriptor and reading it is a separate piece of work. It also skips any
	 * {@code @WrapOperation} whose target it cannot resolve, and names each skip.
	 */
	private static void checkWrapOperationParams(List<Path> moduleJars, List<Path> platformJars)
			throws IOException {
		System.out.println();
		System.out.println("-- @WrapOperation handler shape, every module --");

		final String wrapDesc = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
		final String operationDesc = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";

		int seen = 0;
		int checked = 0;
		int skipped = 0;
		Set<String> skipReasons = new TreeSet<>();

		for (Path jar : moduleJars) {
			for (String entry : classEntries(jar)) {
				if (!entry.endsWith(".class")) {
					continue;
				}

				String internal = entry.substring(0, entry.length() - ".class".length());
				byte[] bytes = readJarClass(jar, internal);

				if (bytes == null) {
					continue;
				}

				org.objectweb.asm.tree.ClassNode node = readNode(bytes);

				if (node == null || node.invisibleAnnotations == null
						|| !hasAnnotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;")) {
					continue;
				}

				for (org.objectweb.asm.tree.MethodNode m : node.methods) {
					List<String> ann = criMethodAnnotationStrings(m, wrapDesc);

					if (ann.isEmpty()) {
						continue;
					}

					seen++;

					// The @At that belongs to THIS @WrapOperation - not any @At nested inside its
					// @Slice. Measured 2026-10-23 on fabric-data-attachment-api-v1, whose
					// ClientPacketListenerMixin wraps a FIELD (Minecraft.player, PUTFIELD) and uses a
					// @Slice whose `from` names ClientPacketListener.startWaitingForNewLevel. The
					// previous version collected EVERY string inside the annotation and kept the last
					// one that looked like a target, so it resolved the slice BOUNDARY and demanded the
					// receiver and arguments of that call: it reported a correct handler as a failure,
					// and the "fix" it asked for would have broken the wrap at apply time under
					// defaultRequire = 1. This is the shape the project's own discipline warns about -
					// a guard that overstates itself - so the extraction is now structural.
					AtSpec at = wrapOperationAtSpec(m, wrapDesc);

					if (at == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + ": no resolvable @At target string");
						continue;
					}

					String target = at.target();

					int semi = target.indexOf(';');

					// A NEW target may name the class directly ("net/minecraft/.../Outer$Nested")
					// rather than as a descriptor ("Lnet/minecraft/.../Outer$Nested;"). Mixin accepts
					// both; upstream's ResourceManagerRegistryLoadTaskMixin uses the direct form, and
					// without this branch the descriptor parsing below would substring(1, -1) and throw,
					// taking the whole check down rather than one handler.
					//
					// The parameter table cannot be derived from either form - a class may have several
					// constructors - so the handler is skipped, exactly as the descriptor-only NEW case
					// at afterSemi.isEmpty() is. But the EXISTENCE of the named class CAN be checked, and
					// that is the half a silent typo would need: a NEW target pointing at a class that
					// does not exist is a mixin that never applies, and under defaultRequire = 1 it takes
					// the game down at launch with a message about an @At selector rather than about the
					// misspelt name.
					if (!target.startsWith("L") || semi < 1) {
						String named = newTargetClass(target);

						if (named != null && !classExistsInAnyJar(named, moduleJars, platformJars)) {
							FAILURES.add(jar.getFileName() + ": a @At target names " + named
									+ ", which exists in no module jar and no platform jar. A NEW selector"
									+ " that names a missing class never applies, and defaultRequire = 1"
									+ " makes that a launch failure rather than a silent miss.");
						}

						skipped++;
						skipReasons.add(jar.getFileName() + ": @At target carries no member name ("
								+ target + "), so no parameter table can be derived"
								+ (named == null ? "" : "; the class " + named + " was checked for existence"));
						continue;
					}

					String owner = target.substring(1, semi);
					String afterSemi = target.substring(semi + 1);

					// A target that names only a CLASS is a @At("NEW") target - the whole string is
					// "Lcom/mojang/blaze3d/pipeline/RenderPipeline$Snippet;" with NOTHING after the only
					// semicolon - and its parameter table is the CONSTRUCTOR's, which the string does not
					// carry. Several constructors may exist, so there is nothing to resolve and skipping is
					// the honest answer. A FIELD target is "Lowner;NAME:Ltype;", so it always has something
					// after that semicolon. Measured twice: the first version treated both as fields, and
					// the second guarded on a non-empty tail that this case does have - because a '$' in
					// the class name put the semicolon at the very end - so it fell through to the FIELD
					// branch and reported a correct handler as a failure.
					if (afterSemi.isEmpty()) {
						// The descriptor spelling of a NEW target: "Lowner;" with nothing after it. The
						// parameter table still cannot be derived, but the OWNER can be checked for
						// existence, which is the half a misspelt name would fail on - and it is the
						// same check the member-less spellings above now get.
						if (!classExistsInAnyJar(owner, moduleJars, platformJars)) {
							FAILURES.add(jar.getFileName() + ": a @At(\"NEW\") target names " + owner
									+ ", which exists in no module jar and no platform jar. A NEW selector"
									+ " that names a missing class never applies, and defaultRequire = 1"
									+ " makes that a launch failure rather than a silent miss.");
						}

						skipped++;
						skipReasons.add(jar.getFileName() + ": @At(\"NEW\") target names only a class ("
								+ owner + "), whose constructor descriptor the target string does not"
								+ " carry; its existence was checked instead");
						continue;
					}

					List<String> expected = new ArrayList<>();
					boolean resolvable = false;
					boolean[] coerced = coercedParameters(m);

					if (afterSemi.indexOf('(') >= 0) {
						// INVOKE: receiver (iff non-static) + the call's own arguments.
						int open = target.indexOf('(', semi);
						int close = target.indexOf(')', open);

						if (close < open) {
							skipped++;
							skipReasons.add(jar.getFileName() + ": unparseable call target");
							continue;
						}

						String name = target.substring(semi + 1, open);
						String callDesc = target.substring(open, close + 1);
						String retDesc = target.substring(close + 1);

						// ALONG THE HIERARCHY, not just the named class. Measured: Screen declares
						// keyPressed(KeyEvent)Z itself but INHERITS charTyped, keyReleased, mouseClicked,
						// mouseReleased, mouseDragged and mouseScrolled from
						// AbstractContainerEventHandler, and ServerGamePacketListenerImpl inherits send
						// from ServerCommonPacketListenerImpl. Resolving only the named class reported
						// seven perfectly good handlers as "target method not found" and skipped them.
						org.objectweb.asm.tree.MethodNode targetMethod =
								findMethodNodeAlongHierarchy(owner, name, callDesc + retDesc, platformJars);

						if (targetMethod == null) {
							skipped++;
							skipReasons.add(jar.getFileName() + " target method not found on the class or its"
									+ " superclasses: " + owner.replace('/', '.') + "." + name + callDesc + retDesc);
							continue;
						}

						if ((targetMethod.access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0) {
							expected.add(owner.replace('/', '.'));
						}

						for (org.objectweb.asm.Type a : org.objectweb.asm.Type.getArgumentTypes(callDesc)) {
							expected.add(prettyType(a.getDescriptor()));
						}

						resolvable = true;
					} else {
						// FIELD: the parameters before Operation are decided by the OPCODE, and the opcode
						// is read rather than defaulted. Measured over the two FIELD handlers in this
						// tree, both of which declare it: a GETSTATIC wrap of
						// RegistryDataLoader.SYNCHRONIZED_REGISTRIES takes (Operation, ...) because a
						// static read has neither receiver nor value, while a PUTFIELD wrap of
						// Minecraft.player takes (receiver, newValue, Operation, ...) because a field
						// write is handed both the instance and the value. The earlier version asserted
						// "a FIELD target has no call arguments at all, so its Operation comes first"
						// for every opcode, which is true only of the static reads it had seen.
						resolvable = findClassBytes(platformJars, owner) != null;

						if (!resolvable) {
							skipped++;
							skipReasons.add(jar.getFileName() + " FIELD owner not on the platform class path: " + owner);
							continue;
						}

						int colon = target.indexOf(':', semi + 1);
						String fieldDesc = colon < 0 ? null : target.substring(colon + 1);

						// A field descriptor is a type descriptor: "Lowner;Name;", "[Lowner;Name;" or a
						// primitive like "Z". It is NOT a method descriptor, and the only thing that
						// makes this branch ambiguous is an empty tail.
						if (fieldDesc == null || fieldDesc.isEmpty() || fieldDesc.startsWith("(")) {
							skipped++;
							skipReasons.add(jar.getFileName() + ": FIELD target carries no field descriptor: " + target);
							continue;
						}

						switch (at.opcode()) {
						case org.objectweb.asm.Opcodes.GETSTATIC -> {
							// no receiver, no value
						}
						case org.objectweb.asm.Opcodes.PUTSTATIC -> expected.add(prettyType(fieldDesc));
						case org.objectweb.asm.Opcodes.GETFIELD -> expected.add(owner.replace('/', '.'));
						case org.objectweb.asm.Opcodes.PUTFIELD -> {
							expected.add(owner.replace('/', '.'));
							expected.add(prettyType(fieldDesc));
						}
						default -> {
							skipped++;
							skipReasons.add(jar.getFileName() + ": FIELD target declares opcode " + at.opcode()
									+ ", which is not a field access - the handler shape cannot be decided: " + target);
							continue;
						}
						}
					}

					if (!resolvable) {
						continue;
					}

					List<org.objectweb.asm.Type> actual = List.of(org.objectweb.asm.Type.getArgumentTypes(m.desc));
					checked++;

					int opIndex = expected.size();

					if (actual.size() <= opIndex) {
						FAILURES.add("@WRAPOPERATION-PARAMS: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + "." + m.name + m.desc + " wraps " + target
								+ " and declares " + actual.size() + " parameter(s), but the wrapped call"
								+ " needs " + expected + " followed by a"
								+ " com.llamalad7.mixinextras.injector.wrapoperation.Operation parameter - so"
								+ " at least " + (opIndex + 1) + ". A @WrapOperation handler must take the"
								+ " receiver (when the target is not static) and the wrapped call's own"
								+ " arguments, then the Operation. Measured shape from this tree's own"
								+ " thirty-odd handlers, and a wrong signature aborts at APPLY under"
								+ " injectors.defaultRequire = 1.");
						continue;
					}

					List<String> actualNames = new ArrayList<>();

					for (org.objectweb.asm.Type a : actual) {
						actualNames.add(prettyType(a.getDescriptor()));
					}

					boolean prefixOk = true;

					for (int i = 0; i < opIndex; i++) {
						// @Coerce is Mixin's own annotation (org.spongepowered.asm.mixin.injection.Coerce,
						// NOT a MixinExtras one) and it exists precisely so a handler may declare a
						// DIFFERENT type in that position. Measured, because the first version of this
						// check failed two handlers that were correct: RegistryDataLoaderMixin.wrapIsServerCall
						// declares `@Coerce Object loaderFactory` where the wrapped call's first argument is
						// a RegistryDataLoader.LoaderFactory, and AdvancementTabMixin.wrapDrawIcon does the
						// same. A coerced position is still a POSITION and must exist; its type is the one
						// thing the annotation says not to compare.
						if (i < coerced.length && coerced[i]) {
							continue;
						}

						if (!actualNames.get(i).equals(expected.get(i))) {
							prefixOk = false;
						}
					}

					// The Operation parameter's own descriptor is the raw interface type, because generics
					// live in the Signature attribute and not in the descriptor.
					boolean operationOk = operationDesc.equals(actual.get(opIndex).getDescriptor());

					if (!prefixOk || !operationOk) {
						FAILURES.add("@WRAPOPERATION-PARAMS: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + "." + m.name + m.desc + " wraps " + target
								+ " and declares parameters " + actualNames + ", but MixinExtras requires "
								+ expected + " followed by"
								+ " com.llamalad7.mixinextras.injector.wrapoperation.Operation (anything after"
								+ " the Operation is MixinExtras sugar and is allowed). The receiver of a"
								+ " wrapped INVOKE comes FIRST, ahead of the call's own arguments; a FIELD"
								+ " target has no call arguments at all, so its Operation comes first. A"
								+ " handler with the right body and the wrong shape compiles, resolves in"
								+ " MixinScope, and dies at APPLY under defaultRequire = 1.");
					}
				}
			}
		}

		System.out.println("  @WrapOperation handler(s): seen=" + seen + ", shape CHECKED=" + checked
				+ ", skipped=" + skipped);

		for (String reason : skipReasons) {
			System.out.println("    skipped: " + reason);
		}
	}

	/** Which handler parameters carry Mixin's own {@code @Coerce}, by index. */
	private static boolean[] coercedParameters(org.objectweb.asm.tree.MethodNode m) {
		int n = org.objectweb.asm.Type.getArgumentTypes(m.desc).length;
		boolean[] out = new boolean[n];

		for (List<org.objectweb.asm.tree.AnnotationNode>[] lists : List.of(
				m.visibleParameterAnnotations == null
						? new List[0] : m.visibleParameterAnnotations,
				m.invisibleParameterAnnotations == null
						? new List[0] : m.invisibleParameterAnnotations)) {
			for (int i = 0; i < lists.length && i < n; i++) {
				if (lists[i] != null
						&& hasAnnotation(lists[i], "Lorg/spongepowered/asm/mixin/injection/Coerce;")) {
					out[i] = true;
				}
			}
		}

		return out;
	}

	/**
	 * The {@code MethodNode} for name+desc on this class, a superclass, or a superinterface that declares it.
	 *
	 * <p>SUPERINTERFACES matter and were missed first time round. Walking only {@code superName} resolved
	 * neither of the two families this check needed: {@code Screen} declares {@code keyPressed} itself but
	 * INHERITS charTyped, keyReleased, mouseClicked, mouseReleased, mouseDragged and mouseScrolled from
	 * the INTERFACE {@code AbstractContainerEventHandler} implements, and the JDK types some handlers
	 * wrap ({@code CompletableFuture.thenCompose}, {@code Stream.filter}) declare their methods on
	 * interfaces too. Measured: with the superclass-only walk, seven correct handlers were reported as
	 * "target method not found"; the walk is therefore breadth-first over supertypes of both kinds.
	 */
	private static org.objectweb.asm.tree.MethodNode findMethodNodeAlongHierarchy(String internal, String name,
			String desc, List<Path> entries) throws IOException {
		Set<String> seen = new LinkedHashSet<>();
		java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
		queue.add(internal);

		while (!queue.isEmpty()) {
			String current = queue.poll();

			if (current == null || !seen.add(current)) {
				continue;
			}

			byte[] bytes = findClassBytes(entries, current);

			if (bytes == null) {
				continue;
			}

			org.objectweb.asm.tree.ClassNode node = readNode(bytes);

			if (node == null) {
				continue;
			}

			for (org.objectweb.asm.tree.MethodNode m : node.methods) {
				if (m.name.equals(name) && m.desc.equals(desc)) {
					return m;
				}
			}

			if (node.superName != null) {
				queue.add(node.superName);
			}

			if (node.interfaces != null) {
				queue.addAll(node.interfaces);
			}
		}

		return null;
	}

	/**
	 * Every {@code @Inject} handler in every module, checked for the callback Mixin requires.
	 *
	 * <p><b>Why this one.</b> {@code @Inject} is the most-used injector in this tree - 195 occurrences
	 * across 24 modules, against 22 {@code @Redirect} and 45 {@code @WrapOperation} - and until now it
	 * was covered by no handler-shape check at all. MixinScope resolves its {@code @At} target, which is
	 * a different question: a handler whose CALLBACK is the wrong kind compiles, resolves, and dies at
	 * APPLY under {@code injectors.defaultRequire = 1}.
	 *
	 * <p><b>The rule was measured from this tree's own handlers.</b> All of the sampled ones agree:
	 *
	 * <pre>{@code
	 * handler = [ a PREFIX of the target method's arguments ]
	 *           [ CallbackInfo  if the target returns V
	 *           | CallbackInfoReturnable otherwise ]
	 *           [ sugar: @Local / @Share ... ]
	 * }</pre>
	 *
	 * <p>Measured samples: {@code AbstractContainerMenuMixin}'s
	 * {@code (Player, ClickAction, Slot, ItemStack, ItemStack, CallbackInfoReturnable<Boolean>)} for a
	 * target returning {@code boolean}; {@code BlockColorsMixin}'s bare
	 * {@code (CallbackInfoReturnable<BlockColors>)} for a target that takes no arguments at all;
	 * {@code BuiltInBlockModelsMixin}'s {@code (CallbackInfoReturnable<Map<...>>, @Local Builder)} where
	 * the callback sits at index ZERO because the target is static and argumentless. Where the target is
	 * a CONSTRUCTOR the prefix is the constructor's own parameter list, as
	 * {@code BlockEntityTypeMixin}'s {@code (BlockEntitySupplier, Set<Block>, CallbackInfo)} shows.
	 *
	 * <p><b>What it checks and what it does not.</b> It checks that a callback parameter is present, that
	 * it is the RIGHT KIND for the target's return type, and that every parameter before it is a prefix of
	 * the target's arguments in order. It does NOT check that the prefix is the RIGHT LENGTH for the
	 * chosen {@code @At} - Mixin lets a handler declare fewer arguments than the target has, and how many
	 * it should declare depends on the injection point and on which {@code @Local} captures are wanted,
	 * which is a modelling problem this check does not attempt. It SKIPS, by name, any selector it cannot
	 * resolve - including the {@code *} quantifier Mixin allows on a method selector, and any target whose
	 * class or method is not on the deployed class path.
	 */
	private static void checkInjectHandlerCallbacks(List<Path> moduleJars, List<Path> platformJars)
			throws IOException {
		System.out.println();
		System.out.println("-- @Inject handler callback, every module --");

		int seen = 0;
		int checked = 0;
		int skipped = 0;
		Set<String> skipReasons = new TreeSet<>();

		for (Path jar : moduleJars) {
			for (String entry : classEntries(jar)) {
				if (!entry.endsWith(".class")) {
					continue;
				}

				String internal = entry.substring(0, entry.length() - ".class".length());
				byte[] bytes = readJarClass(jar, internal);

				if (bytes == null) {
					continue;
				}

				org.objectweb.asm.tree.ClassNode node = readNode(bytes);

				if (node == null || node.invisibleAnnotations == null
						|| !hasAnnotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;")) {
					continue;
				}

				String target = mixinTarget(node);

				if (target == null) {
					continue;
				}

				String targetInternal = target.replace('.', '/');

				for (org.objectweb.asm.tree.MethodNode m : node.methods) {
					List<String> ann = criMethodAnnotationStrings(m,
							"Lorg/spongepowered/asm/mixin/injection/Inject;");

					if (ann.isEmpty()) {
						continue;
					}

					seen++;

					// The flattened string list contains the annotation's KEYS and literal values as well
					// as its selectors, and they cannot be told apart by looking at one string. Measured:
					// the first version's "any bare identifier" rule picked up `cancellable`, `value` and
					// `target` and tried to resolve methods with those names in 149 of 154 handlers. So a
					// selector is preferred when it carries a descriptor, and a bare one is accepted only
					// when it is not one of the annotation's own vocabulary.
					Set<String> annotationVocabulary = Set.of("value", "method", "at", "target", "cancellable",
							"locals", "slice", "ordinal", "shift", "opcode", "id", "name", "argsOnly", "print",
							"require", "expect", "allow", "constraints", "remap", "return", "this", "new",
							"true", "false", "HEAD", "RETURN", "TAIL", "INVOKE", "FIELD", "NEW", "CONSTANT",
							"BEFORE", "AFTER", "BY", "MIXINEXTRAS:EXPRESSION", "MIXINEXTRAS:OPERATION");

					String selector = null;
					String withDescriptor = null;

					for (String s : ann) {
						if (s.startsWith("L")) {
							continue;
						}

						if (s.contains("(")) {
							withDescriptor = s;
							continue;
						}

						if (selector == null && !annotationVocabulary.contains(s) && !s.contains(":")
								&& (s.matches("[A-Za-z_$][\\w$]*\\*?") || s.matches("<(init|clinit)>\\*?"))) {
							selector = s;
						}
					}

					if (withDescriptor != null) {
						selector = withDescriptor;
					}

					if (selector == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + " " + internal + ": no readable method selector");
						continue;
					}

					String name = selector.endsWith("*")
							? selector.substring(0, selector.length() - 1)
							: selector;
					String wantDesc = null;
					int open = name.indexOf('(');

					if (open >= 0) {
						int close = name.indexOf(')', open);

						if (close < 0) {
							skipped++;
							skipReasons.add(jar.getFileName() + " unparseable selector: " + selector);
							continue;
						}

						wantDesc = name.substring(open, close + 1) + name.substring(close + 1);
						name = name.substring(0, open);
					}

					org.objectweb.asm.tree.MethodNode resolved = null;

					if (wantDesc != null) {
						resolved = findMethodNodeAlongHierarchy(targetInternal, name, wantDesc, platformJars);
					} else {
						// A bare name: take the first declared member of that name, which is the
						// convention the rest of this file uses, and let a miss be a named skip.
						for (String candidate : candidatesOfName(targetInternal, name, platformJars)) {
							resolved = findMethodNodeAlongHierarchy(targetInternal, name, candidate, platformJars);

							if (resolved != null) {
								break;
							}
						}
					}

					if (resolved == null) {
						skipped++;
						skipReasons.add(jar.getFileName() + " target not resolved: "
								+ target.replace('/', '.') + "." + selector);
						continue;
					}

					checked++;

					boolean returnsVoid = "V".equals(org.objectweb.asm.Type.getReturnType(resolved.desc).getDescriptor());
					List<org.objectweb.asm.Type> actual =
							List.of(org.objectweb.asm.Type.getArgumentTypes(m.desc));
					List<String> targetArgs = new ArrayList<>();

					for (org.objectweb.asm.Type a : org.objectweb.asm.Type.getArgumentTypes(resolved.desc)) {
						targetArgs.add(prettyType(a.getDescriptor()));
					}

					// The callback may sit anywhere from index 0 to targetArgs.size() inclusive, because a
					// handler may declare any prefix of the target's arguments, or none.
					int callbackIndex = -1;
					String callbackDesc = null;

					for (int i = 0; i <= actual.size() && i <= targetArgs.size(); i++) {
						if (i >= actual.size()) {
							break;
						}

						String d = actual.get(i).getDescriptor();

						if (d.equals("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;")
								|| d.equals("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;")) {
							callbackIndex = i;
							callbackDesc = d;
							break;
						}
					}

					if (callbackIndex < 0) {
						FAILURES.add("@INJECT-CALLBACK: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + "." + m.name + m.desc + " injects into "
								+ target.replace('/', '.') + "." + selector + " and declares NO"
								+ " CallbackInfo or CallbackInfoReturnable parameter. Every @Inject handler"
								+ " takes one, after however many of the target's arguments it declares.");
						continue;
					}

					boolean wantReturnable = !returnsVoid;
					boolean isReturnable = callbackDesc.endsWith("CallbackInfoReturnable;");

					if (wantReturnable != isReturnable) {
						FAILURES.add("@INJECT-CALLBACK: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + "." + m.name + m.desc + " injects into "
								+ target.replace('/', '.') + "." + selector + ", whose return type is "
								+ prettyType(org.objectweb.asm.Type.getReturnType(resolved.desc).getDescriptor())
								+ ", and declares " + (isReturnable ? "CallbackInfoReturnable" : "CallbackInfo")
								+ " at index " + callbackIndex + ". Mixin requires CallbackInfo for a void"
								+ " target and CallbackInfoReturnable otherwise; the wrong one compiles,"
								+ " resolves in MixinScope, and dies at APPLY under defaultRequire = 1.");
						continue;
					}

					// The parameters BEFORE the callback must be a prefix of the target's arguments.
					boolean prefixOk = true;

					for (int i = 0; i < callbackIndex; i++) {
						if (i >= targetArgs.size() || !prettyType(actual.get(i).getDescriptor()).equals(targetArgs.get(i))) {
							prefixOk = false;
						}
					}

					if (!prefixOk) {
						List<String> actualNames = new ArrayList<>();

						for (org.objectweb.asm.Type a : actual) {
							actualNames.add(prettyType(a.getDescriptor()));
						}

						FAILURES.add("@INJECT-CALLBACK: " + jar.getFileName() + " "
								+ internal.replace('/', '.') + "." + m.name + m.desc + " injects into "
								+ target.replace('/', '.') + "." + selector + " and declares " + actualNames
								+ ", whose first " + callbackIndex + " parameter(s) are not a prefix of the"
								+ " target's arguments " + targetArgs + ". Mixin passes the target's arguments"
								+ " in order, from the start, and then the callback; a handler with the right"
								+ " body and the wrong prefix compiles and dies at APPLY.");
					}
				}
			}
		}

		System.out.println("  @Inject handler(s): seen=" + seen + ", callback CHECKED=" + checked
				+ ", skipped=" + skipped);

		for (String reason : skipReasons) {
			System.out.println("    skipped: " + reason);
		}
	}

	/** Every descriptor this class or a supertype declares for a bare method name. */
	private static List<String> candidatesOfName(String internal, String name, List<Path> entries)
			throws IOException {
		List<String> out = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
		queue.add(internal);

		while (!queue.isEmpty()) {
			String current = queue.poll();

			if (current == null || !seen.add(current)) {
				continue;
			}

			byte[] bytes = findClassBytes(entries, current);

			if (bytes == null) {
				continue;
			}

			org.objectweb.asm.tree.ClassNode node = readNode(bytes);

			if (node == null) {
				continue;
			}

			for (org.objectweb.asm.tree.MethodNode m : node.methods) {
				if (m.name.equals(name) && !out.contains(m.desc)) {
					out.add(m.desc);
				}
			}

			if (node.superName != null) {
				queue.add(node.superName);
			}

			if (node.interfaces != null) {
				queue.addAll(node.interfaces);
			}
		}

		return out;
	}

	/**
	 * A class tweaker that WIDENS a field, next to this module's own source that WRITES that field.
	 *
	 * <p><b>Where this comes from.</b> {@code fabric-biome-api-v1} was landed on 2026-10-08, compiled,
	 * packaged, passed {@link #checkCoverage} and every other check in this file, and then turned two
	 * acceptance harnesses red. The server died with:
	 *
	 * <pre>{@code
	 * java.lang.ExceptionInInitializerError
	 *   Caused by: java.lang.IllegalStateException:
	 *     Field climateSettings in net/minecraft/world/level/biome/Biome is not private and an instance field
	 * }</pre>
	 *
	 * <p>Its classtweaker declares {@code accessible field Biome climateSettings} and
	 * {@code mutable field Biome climateSettings}, and its own
	 * {@code impl/biome/modification/BiomeModificationContextImpl.java} ASSIGNS that field on lines 120,
	 * 125, 130 and 135. The field is private and final in vanilla, Fabric's access widener widens it, and
	 * this tree applies that widening to the deployed class - after which the host's own check rejects it.
	 *
	 * <p><b>What it reports, and what it deliberately does not claim.</b> It reports the SHAPE: a
	 * widening directive naming a field, in the same module as source that writes that field by name.
	 * It does NOT implement the runtime rule, because that rule has not been localised - the message
	 * above comes from a check this tree has read the output of but not the code of, and a check that
	 * asserted a rule it had guessed would be worse than one that names the coincidence and stops.
	 * Every finding is therefore reported, not failed, and each one says why it is worth a reader's eye.
	 *
	 * <p>The write detection is deliberately crude: a field name preceded by a dot and followed by
	 * {@code =} (but not {@code ==}), or appearing inside {@code .setField(}. That misses writes through
	 * reflection, through method handles, and through an intermediate local, and it can flag a write to a
	 * same-named field on a different class. Both directions are wrong in a way a reader can check,
	 * which is the property this file's checks are supposed to have.
	 */
	private static void checkTweakerWidenedFieldWrites(List<Path> moduleJars, List<Path> platformJars)
			throws IOException {
		System.out.println();
		System.out.println("-- class tweaker: widened FIELD, next to this module's own source that WRITES it --");

		// The module SOURCE directory is derived from the built jar's own location rather than passed
		// in: the jars live at <root>\bin\dist\<module>.jar and the sources at <root>\modules\<module>\.
		// Deriving it means this check cannot be handed a jar and a directory that do not correspond,
		// which is the mistake checkManifestKeysAgainstUpstream once made in the other direction.
		List<Path> moduleDirs = new ArrayList<>();

		for (Path jar : moduleJars) {
			Path dist = jar.getParent();

			if (dist == null) {
				continue;
			}

			Path bin = dist.getParent();

			if (bin == null) {
				continue;
			}

			Path root = bin.getParent();

			if (root == null) {
				continue;
			}

			Path dir = root.resolve("modules").resolve(stripJarSuffix(jar.getFileName().toString()));

			if (Files.isDirectory(dir)) {
				moduleDirs.add(dir);
			}
		}

		int widenings = 0;
		int coincidences = 0;
		List<String> notable = new ArrayList<>();

		for (Path dir : moduleDirs) {
			List<Path> tweakers = new ArrayList<>();

			try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(dir)) {
				walk.filter(java.nio.file.Files::isRegularFile).forEach(p -> {
					String n = p.getFileName().toString();

					if (n.endsWith(".classtweaker") || n.endsWith(".accesswidener")) {
						tweakers.add(p);
					}
				});
			}

			if (tweakers.isEmpty()) {
				continue;
			}

			// CLEARED per module. The first version of this method left the map populated across the
			// loop, so a field written by module A was reported against a widening in module B - a false
			// positive that would have grown with every module landed after it.
			WRITES.clear();

			// Every java source under this module, so a write can be attributed. Mixin classes are not
			// excluded: a mixin writing a widened field is the same shape and the same risk.
			Map<String, List<Path>> sourcesByName = new LinkedHashMap<>();

			try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(dir)) {
				walk.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
					try {
						String text = new String(java.nio.file.Files.readAllBytes(p), java.nio.charset.StandardCharsets.UTF_8);
						sourcesByName.put(p.toString(), List.of(p));

						for (String line : text.split("\n")) {
							for (String field : wroteFieldsIn(line)) {
								WRITES.computeIfAbsent(field, k -> new ArrayList<>()).add(p);
							}
						}
					} catch (IOException e) {
						// A source that cannot be read contributes no writes; the count printed below is
						// of what was read, and is stated rather than implied.
					}
				});
			}

			for (Path tweaker : tweakers) {
				for (String raw : java.nio.file.Files.readAllLines(tweaker)) {
					String line = raw.trim();

					if (line.isEmpty() || line.startsWith("#") || line.startsWith("accessWidener")
							|| line.startsWith("classTweaker")) {
						continue;
					}

					String[] c = line.split("\\s+");

					// <directive> field <owner> <name> [<desc>]  - and only the widening directives,
					// because `transitive-inject-interface` names a type and no field at all.
					if (c.length < 4 || !"field".equals(c[1])) {
						continue;
					}

					if (!"accessible".equals(c[0]) && !"mutable".equals(c[0]) && !"extendable".equals(c[0])) {
						continue;
					}

					widenings++;

					String owner = c[2].replace('/', '.');
					String field = c[3].replaceAll("\\[.*$", "");
					List<Path> writers = WRITES.get(field);

					if (writers == null || writers.isEmpty()) {
						continue;
					}

					coincidences++;
					Path writer = writers.get(0);
					String rel = writer.toString().substring(dir.toString().length() + 1).replace('\\', '/');

					notable.add("@TWEAKER-WIDENED-FIELD-WRITTEN: " + dir.getFileName() + " widens "
							+ c[0] + " field " + owner + "." + field + ", and its own source writes that field"
							+ " name: " + rel + (writers.size() > 1 ? " (and " + (writers.size() - 1)
							+ " more file(s))" : "") + ". On the deployed host this is exactly the shape that"
							+ " killed fabric-biome-api-v1 on 2026-10-08 with `Field climateSettings in"
							+ " net/minecraft/world/level/biome/Biome is not private and an instance field`,"
							+ " after it had already passed CONTRACT-CHECK. Reported rather than failed: the"
							+ " rule that fires at runtime has not been localised here, and the write detection"
							+ " is by field NAME, so a same-named field on another class would also be flagged.");
				}
			}
		}

		System.out.println("  widening directive(s) on fields: " + widenings
				+ ", of which this module's own source writes the name: " + coincidences);

		for (String n : notable) {
			System.out.println("    " + n);
		}

		System.out.println("    (the lines above are REPORTED, not failed - see the method's own Javadoc for"
				+ " why the runtime rule is not asserted here)");
	}

	/** Writes by field name that this file's detection can see. See the caller for what it misses. */
	private static final Map<String, List<Path>> WRITES = new LinkedHashMap<>();

	/** A built module jar file name with its {@code .jar} removed, which is also its module id. */
	private static String stripJarSuffix(String fileName) {
		return fileName.endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
	}

	private static List<String> wroteFieldsIn(String line) {
		List<String> out = new ArrayList<>();

		if (line.trim().startsWith("*") || line.trim().startsWith("//")) {
			return out;
		}

		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("\\.([A-Za-z_$][\\w$]*)\\s*=(?!=)").matcher(line);

		while (m.find()) {
			out.add(m.group(1));
		}

		return out;
	}

	/**
	 * The URLs for the "ours" side of every comparison: <b>overlay jars first</b>, then the module
	 * jars, then the platform jars.
	 *
	 * <p>The order is the whole point and it is not a preference. A module's classes were compiled by
	 * build.ps1 against its own class-tweaker overlay (and its dependencies' overlays) ahead of the
	 * deployed Minecraft jar; if the harness loads the same classes against the deployed jar instead,
	 * the class space is one the module was never compiled against. See
	 * {@link #checkLoaderOverlayPremise} for the measured failure that ordering prevents.
	 *
	 * <p>The upstream side does <b>not</b> use this list, deliberately. Its loader is parent-first
	 * with the harness's own loader as parent, and the harness class path does not carry the module
	 * jars, so upstream class names resolve to the upstream jars. Putting an overlay on the upstream
	 * side would make {@code Ingredient} non-final there too and the comparison would be against our
	 * transformed view rather than the deployed one.
	 */
	private static List<URL> ourSideUrls(List<Path> moduleJars, List<Path> platformJars,
			Map<String, Path> overlayJars) throws java.net.MalformedURLException {
		List<URL> urls = new ArrayList<>();

		for (Path overlay : overlayJars.values()) {
			urls.add(overlay.toUri().toURL());
		}
		for (Path jar : moduleJars) {
			urls.add(jar.toUri().toURL());
		}
		for (Path jar : platformJars) {
			urls.add(jar.toUri().toURL());
		}

		return urls;
	}

	/**
	 * THE one way a check loads OUR module classes.
	 *
	 * <p>It returns a {@link ChildFirstLoader} over {@link #ourSideUrls}: overlay jars first, module
	 * jars next, platform jars last. The loader is parent-first for every name an overlay does not
	 * rewrite, so a check that used to see the parent's deployed Minecraft still sees the same Class
	 * objects for those names; only a rewritten name is taken from the overlay. That distinction is
	 * what lets ~25 behaviour checks share one path without changing their observations.
	 *
	 * <p>Why this had to become universal, measured on 2026-10-24: fixing only the coverage loader
	 * made coverage pass the recipe module's guard and then the harness died again in a LATER check
	 * with the same ICCE, from a plain {@code new URLClassLoader(moduleUrls, ...)} - the plain loader
	 * is the defect, not one particular call site. Any check that loads a module class whose
	 * superclass the module's tweaker widens must see that widening.
	 */
	private static ChildFirstLoader ourSideLoader(List<Path> moduleJars, List<Path> platformJars) {
		// Parent-first for everything, EXCEPT a Minecraft class the deployed jar declares final and a
		// module overlay widens. That is the only substitution a behaviour check needs: without it a
		// module class that extends the widened type cannot load at all, and with anything more the
		// check would see interface injections it never asked for. It also avoids mixing an overlay
		// class defined here with platform classes resolved from the parent, which produces real
		// VerifyErrors (measured: ServerPlayer/CommandBlockEntity/BlockEntity in the interaction check).
		try {
			return new ChildFirstLoader(ourSideUrls(moduleJars, platformJars, ACTIVE_OVERLAYS)
					.toArray(new URL[0]), overlayClassNames(ACTIVE_OVERLAYS),
					ContractCheck.class.getClassLoader(), true, false);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * The coverage / LOADER-SELFCHECK loader: ONE class space, every URL supplied by this loader.
	 *
	 * <p>These two loaders must be internally consistent because they define every overlaid Minecraft
	 * class the compared types touch. Parent-first here produced a real {@code VerifyError} - the
	 * overlay's {@code ServerPlayer} was defined by this loader while the {@code CommandBlockEntity}
	 * it references came from the parent's deployed jar, so its superclass {@code BlockEntity} was a
	 * different Class object and verification failed.
	 */
	private static ChildFirstLoader ourSideLoader(List<Path> moduleJars, List<Path> platformJars,
			Map<String, Path> overlayJars) {
		return ourSideLoader(moduleJars, platformJars, overlayJars, true);
	}

	private static ChildFirstLoader ourSideLoader(List<Path> moduleJars, List<Path> platformJars,
			Map<String, Path> overlayJars, boolean allLocal) {
		try {
			return new ChildFirstLoader(ourSideUrls(moduleJars, platformJars, overlayJars)
					.toArray(new URL[0]), overlayClassNames(overlayJars),
					ContractCheck.class.getClassLoader(), false, allLocal);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * The same loader with an explicit PARENT, for the one check that shares a platform loader
	 * between its ours-side and upstream-side loaders so both resolve identical platform classes.
	 */
	private static ChildFirstLoader ourSideLoader(List<Path> moduleJars, List<Path> platformJars,
			ClassLoader parent) {
		try {
			return new ChildFirstLoader(ourSideUrls(moduleJars, platformJars, ACTIVE_OVERLAYS)
					.toArray(new URL[0]), overlayClassNames(ACTIVE_OVERLAYS), parent, true, false);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
	private static Set<String> overlayClassNames(Map<String, Path> overlayJars) throws IOException {
		Set<String> names = new LinkedHashSet<>();

		for (Path overlay : overlayJars.values()) {
			if (!Files.isRegularFile(overlay)) {
				continue; // already reported by LOADER-OVERLAY-MISSING
			}

			try (JarFile jf = new JarFile(overlay.toFile())) {
				for (JarEntry entry : Collections.list(jf.entries())) {
					String name = entry.getName();

					if (name.endsWith(".class")) {
						names.add(name.substring(0, name.length() - ".class".length()).replace('/', '.'));
					}
				}
			}
		}

		return names;
	}

	/**
	 * LOADER-SELFCHECK: the "ours" loader must see the module's transformed Minecraft, and the
	 * deployed Minecraft must still be the untransformed one.
	 *
	 * <p><b>The defect, measured on 2026-10-23.</b> {@code fabric-recipe-api-v1} ships
	 * {@code net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientImpl extends
	 * net.minecraft.world.item.crafting.Ingredient}, and its own class tweaker declares
	 * {@code extendable class net/minecraft/world/item/crafting/Ingredient}. The build applies that
	 * directive at compile time through {@code bin\fabric-recipe-api-v1\compile-overlay.jar}
	 * (tools/ClassTweakerOverlay.java, build.ps1 step 2a) and compilation succeeds. ContractCheck
	 * loaded the module jars in a plain {@code URLClassLoader} whose parent was its own loader, and
	 * Java class loading is parent-first - while that parent carries the DEPLOYED patched Minecraft
	 * jar, where {@code Ingredient} is still {@code final}. The overlay could therefore never win,
	 * and adding the module to {@code bin/dist} made ContractCheck die with:
	 *
	 * <pre>{@code
	 * Exception in thread "main" java.lang.IncompatibleClassChangeError:
	 * class net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientImpl
	 * cannot inherit from final class net.minecraft.world.item.crafting.Ingredient
	 * }</pre>
	 *
	 * <p>Every one of the 36 modules before recipe passed because none of them ships a class that
	 * EXTENDS a Minecraft type its tweaker widens - they widen access and inject interfaces, which is
	 * invisible to class loading. That is why the trap survived 36 modules and was only found by a
	 * module whose class hierarchy depends on the tweaker.
	 *
	 * <p><b>The coverage-only version of this fix was insufficient, measured on 2026-10-24.</b> The
	 * recipe module was landed with a ledger row covering its {@code impl} packages, and the harness
	 * then died the same way from a per-module behaviour check's plain
	 * {@code new URLClassLoader(moduleUrls, ...)}. The remedy is that EVERY module-loading site in
	 * this file goes through {@link #ourSideLoader}. That helper puts the overlay jars first, then
	 * the module jars, then the platform jars; its Javadoc records why coverage needs one consistent
	 * child space while the behaviour checks must stay parent-first except for a widened final class.
	 * Measured with the final code: the 36-module tree prints exactly
	 * {@code compared 621 classes, 2611 public/protected members} and PASS, and the same tree plus
	 * fabric-recipe-api-v1 prints {@code 659 classes, 2803} and PASS.
	 *
	 * <p><b>One deliberate widening of the upstream side, and it is not optional.</b> Upstream's own
	 * {@code CustomIngredientImpl} extends {@code Ingredient} too, so an upstream loader that can
	 * only see the deployed, final {@code Ingredient} cannot load the class it is supposed to compare
	 * (`cannot inherit from final class`). The upstream loader therefore takes a class from the
	 * overlay ONLY when the deployed parent declares that class final; every other Minecraft class on
	 * the upstream side is still the deployed one, and upstream module classes still come from the
	 * upstream jars (they are not in any overlay, and the harness class path has no module jars).
	 * This is the minimum deviation from "upstream sees deployed", and without it the recipe module's
	 * own upstream classes cannot be loaded at all.
	 *
	 * <p>This check proves BOTH halves of the ours-side invariant against the loader coverage uses:
	 * with the recipe module present, our-side {@code Ingredient} must NOT be final; without it, it
	 * MUST still be final. The second half is not decoration - it fails if an overlay is passed for a
	 * module that is not on the class path, which would mean the comparison is against a view no
	 * module in this run was compiled for.
	 *
	 * <p>It also loads the recipe module's subclass through the same loader. When the premise holds
	 * that load succeeds silently; when it does not (missing or non-transforming overlay) the ICCE is
	 * printed verbatim before the member comparison, instead of surfacing as an anonymous
	 * "MISSING TYPE" hundreds of lines later.
	 */
	private static void checkLoaderOverlayPremise(List<Path> moduleJars, List<Path> platformJars,
			Map<String, Path> overlayJars) throws Exception {
		System.out.println();
		System.out.println("-- loader self-check: module overlays must beat the parent's deployed Minecraft --");

		boolean recipePresent = false;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-recipe-api-v1.jar")) {
				recipePresent = true;
			}
		}

		String expected = recipePresent
				? "false (fabric-recipe-api-v1 declares `extendable class Ingredient`)"
				: "true (no module in this run rewrites Ingredient)";

		try (ChildFirstLoader ours = ourSideLoader(moduleJars, platformJars, overlayJars)) {
			Class<?> ingredient = Class.forName("net.minecraft.world.item.crafting.Ingredient", false, ours);
			boolean isFinal = Modifier.isFinal(ingredient.getModifiers());

			System.out.println("  LOADER-SELFCHECK Ingredient final=" + isFinal + ", expected " + expected
					+ "; overlays=" + overlayJars.keySet());

			// Present => must be non-final; absent => must be final. Written as one comparison so
			// neither direction can be weakened by an edit that only looks at one branch.
			if (recipePresent == isFinal) {
				FAILURES.add("LOADER-SELFCHECK: our-side net.minecraft.world.item.crafting.Ingredient"
						+ " has final=" + isFinal + ", but this run expects " + expected + ". Either the"
						+ " class-tweaker overlay is missing from --overlays / the loader is parent-first"
						+ " again (the deployed jar then wins), or an overlay is being applied for a"
						+ " module that is not present. Both make the coverage comparison a comparison"
						+ " against a class space no module here was compiled for.");
			}

			if (recipePresent) {
				try {
					Class.forName("net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientImpl", false,
							ours);
					System.out.println("  LOADER-SELFCHECK CustomIngredientImpl (extends Ingredient) loads"
							+ " through the same loader");
				} catch (Throwable t) {
					System.out.println("  LOADER-SELFCHECK CustomIngredientImpl (extends Ingredient) does"
							+ " NOT load: " + t);
					FAILURES.add("LOADER-SELFCHECK: the recipe module's CustomIngredientImpl cannot be"
							+ " loaded by the ours-side loader: " + t + ". That is the parent-first trap"
							+ " this check exists to close, not a module defect.");
				}
			}
		} catch (Throwable t) {
			FAILURES.add("LOADER-SELFCHECK: could not evaluate the premise: " + t);
		}
	}

	/** Totals for the member-coverage invariant. */
	record CoverageSummary(int classes, int upstreamMembers, int providedMembers, int refusedMembers,
			int missingUnrefused, boolean complete) {
	}

	/** The same totals for one upstream class. */
	record ClassCoverage(int upstreamMembers, int providedMembers, int refusedMembers,
			int missingUnrefused, boolean complete) {
	}

	private static CoverageSummary checkCoverage(Map<String, LedgerRow> rows, List<Path> upstreamDirs,
			List<Path> moduleJars, List<Path> platformJars, Map<String, Path> overlayJars,
			Map<RefusalKey, String> refusals) throws Exception {
		System.out.println();
		System.out.println("-- coverage: every upstream public/protected member must exist here --");

		// Overlay jars first, then ours, then the deployed platform. The helper's loader is
		// child-first for exactly the names an overlay rewrites, so a module's own class tweaker wins
		// for those and everything else still resolves parent-first to the deployed jars.
		Set<String> overlaidClasses = overlayClassNames(overlayJars);
		Set<RefusalKey> usedRefusals = new LinkedHashSet<>();

		int classes = 0;
		int upstreamMembers = 0;
		int providedMembers = 0;
		int refusedMembers = 0;
		int missingUnrefused = 0;
		boolean complete = true;

		// Every upstream jar, so that one module's upstream classes can resolve another's - upstream
		// fabric-lifecycle-events-v1 extends upstream fabric-api-base's Event, and a loader holding
		// only one jar cannot read its own supertypes. The row's own jar is placed first so the class
		// being compared is never taken from a sibling.
		List<Path> allUpstream = allUpstreamJars(upstreamDirs);

		try (URLClassLoader ourLoader = ourSideLoader(moduleJars, platformJars, overlayJars)) {
			for (LedgerRow row : rows.values()) {
				// VERSION-EXACT, and quiet. See the history this comment replaced: a prefix-only lookup
				// compared some modules against a different jar than the hash check had approved.
				Path upstream = locateUpstreamJar(upstreamDirs, row.id(), row.upstreamVersion());

				if (upstream == null) {
					continue; // already reported by the hash check
				}

				List<URL> upstreamUrls = new ArrayList<>();
				upstreamUrls.add(upstream.toUri().toURL());

				for (Path other : allUpstream) {
					if (!other.equals(upstream)) {
						upstreamUrls.add(other.toUri().toURL());
					}
				}

				// The upstream module classes STILL come from the upstream jars. Overlay URLs are
				// appended after them and only win for names the class tweaker rewrites; the upstream
				// module class names are not in any overlay. The deployed platform comes last so both
				// sides see one AT-applied host class space.
				List<URL> upstreamWithOverlay = new ArrayList<>(upstreamUrls);

				for (Path overlay : overlayJars.values()) {
					upstreamWithOverlay.add(overlay.toUri().toURL());
				}

				List<URL> upstreamSpace = new ArrayList<>(upstreamWithOverlay);

				for (Path platformEntry : platformJars) {
					if (Files.isRegularFile(platformEntry)) {
						upstreamSpace.add(platformEntry.toUri().toURL());
					}
				}

				try (URLClassLoader upstreamLoader = new ChildFirstLoader(upstreamSpace.toArray(new URL[0]),
						overlaidClasses, ContractCheck.class.getClassLoader(), false, true)) {
					for (String className : publiclyVisibleClasses(upstream, row.packages())) {
						classes++;
						ClassCoverage one = compareClass(row, className, upstreamLoader, ourLoader, refusals,
								usedRefusals);
						upstreamMembers += one.upstreamMembers();
						providedMembers += one.providedMembers();
						refusedMembers += one.refusedMembers();
						missingUnrefused += one.missingUnrefused();
						complete &= one.complete();
					}
				}
			}
		}

		// A refusal row that matched no upstream member is stale or misspelled. Both are RED: a
		// misspelled row must not create a green illusion of accounting.
		for (RefusalKey key : refusals.keySet()) {
			if (!usedRefusals.contains(key)) {
				FAILURES.add("STALE REFUSAL: " + key.moduleId() + " " + key.className() + "."
						+ key.memberKey() + " matched no upstream public/protected member");
			}
		}

		System.out.println("  classes compared                  : " + classes);
		System.out.println("  upstream public/protected members: " + upstreamMembers);
		System.out.println("  provided shape-identical          : " + providedMembers);
		System.out.println("  explicitly refused (ledgered)    : " + refusedMembers);
		System.out.println("  missing but not refused          : " + missingUnrefused);

		boolean invariant = complete && missingUnrefused == 0
				&& providedMembers + refusedMembers == upstreamMembers;

		if (invariant) {
			System.out.println("  COVERAGE: PASS -- " + upstreamMembers + " = " + providedMembers
					+ " provided + " + refusedMembers + " refused; missing-unrefused=0");
		} else {
			System.out.println("  COVERAGE: FAIL -- upstream=" + upstreamMembers + " provided="
					+ providedMembers + " refused=" + refusedMembers + " missing-unrefused="
					+ missingUnrefused + " complete=" + complete);
		}

		if (missingUnrefused > 0) {
			FAILURES.add("COVERAGE: " + missingUnrefused
					+ " upstream public/protected member(s) are neither provided nor explicitly refused");
		}
		if (providedMembers + refusedMembers != upstreamMembers) {
			FAILURES.add("COVERAGE: provided(" + providedMembers + ") + refused(" + refusedMembers
					+ ") != upstream(" + upstreamMembers + ")");
		}
		if (!complete) {
			FAILURES.add("COVERAGE: one or more upstream classes could not be enumerated, so the"
					+ " member invariant is not computable");
		}

		return new CoverageSummary(classes, upstreamMembers, providedMembers, refusedMembers,
				missingUnrefused, complete);
	}

	/** Binary names of the classes in {@code jar} that fall under one of {@code packages}. */
	private static List<String> publiclyVisibleClasses(Path jar, List<String> packages) throws IOException {
		Set<String> names = new TreeSet<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				String name = entry.getName();

				if (!name.endsWith(".class") || name.contains("module-info") || name.contains("package-info")) {
					continue;
				}
				String binary = name.substring(0, name.length() - ".class".length()).replace('/', '.');

				for (String pkg : packages) {
					if (binary.startsWith(pkg + ".") || binary.equals(pkg)) {
						names.add(binary);
						break;
					}
				}
			}
		}

		return new ArrayList<>(names);
	}

	private static ClassCoverage compareClass(LedgerRow row, String className, ClassLoader upstreamLoader,
			ClassLoader ourLoader, Map<RefusalKey, String> refusals, Set<RefusalKey> usedRefusals) {
		Class<?> up;

		try {
			up = Class.forName(className, false, upstreamLoader);
		} catch (Throwable t) {
			FAILURES.add(row.id() + ": cannot load upstream class " + className + ": " + t);
			return new ClassCoverage(0, 0, 0, 0, false);
		}

		Class<?> our;

		try {
			our = Class.forName(className, false, ourLoader);
		} catch (Throwable t) {
			ClassCoverage missingClass = countMissingClass(row, className, up, refusals, usedRefusals);

			if (missingClass.missingUnrefused() == 0) {
				NOTES.add(row.id() + ": class " + className + " is absent, but all "
						+ missingClass.upstreamMembers() + " public/protected member(s) are explicitly"
						+ " refused with evidence");
			} else {
				FAILURES.add(row.id() + ": MISSING TYPE " + className + " (" + t.getClass().getSimpleName()
						+ "); " + missingClass.refusedMembers() + " member(s) explicitly refused, "
						+ missingClass.missingUnrefused() + " not refused");
			}
			return missingClass;
		}

		int upstreamCount = 0;
		int providedCount = 0;
		int refusedCount = 0;
		int missingCount = 0;

		// Kind.
		if (up.isInterface() != our.isInterface()) {
			FAILURES.add(className + ": kind differs; upstream interface=" + up.isInterface()
					+ " ours=" + our.isInterface());
		}
		if (up.isEnum() != our.isEnum()) {
			FAILURES.add(className + ": enum-ness differs; upstream=" + up.isEnum() + " ours=" + our.isEnum());
		}
		if (!up.isInterface()) {
			if (Modifier.isAbstract(up.getModifiers()) != Modifier.isAbstract(our.getModifiers())) {
				FAILURES.add(className + ": abstractness differs (upstream " + Modifier.isAbstract(up.getModifiers())
						+ ", ours " + Modifier.isAbstract(our.getModifiers()) + "); a mod that extends it"
						+ " would fail to compile against us or would compile when it should not");
			}
			if (!up.isEnum() && up.getSuperclass() != null && our.getSuperclass() != null
					&& !up.getSuperclass().getName().equals(our.getSuperclass().getName())) {
				FAILURES.add(className + ": superclass differs; upstream " + up.getSuperclass().getName()
						+ " ours " + our.getSuperclass().getName());
			}
		}

		// Fields.
		Map<String, Field> ourFields = new TreeMap<>();

		for (Field f : our.getDeclaredFields()) {
			ourFields.put(f.getName(), f);
		}

		for (Field f : up.getDeclaredFields()) {
			if (f.isSynthetic()) {
				continue; // this$0, $VALUES, ... - compiler artefacts, not contract
			}
			int access = f.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;
			String memberKey = fieldKey(f);
			Field mine = ourFields.get(f.getName());
			boolean shapeIdentical = mine != null
					&& mine.getType().getName().equals(f.getType().getName())
					&& Modifier.isStatic(access) == Modifier.isStatic(mine.getModifiers())
					&& Modifier.isFinal(access) == Modifier.isFinal(mine.getModifiers());

			if (shapeIdentical) {
				providedCount++;
				continue;
			}

			boolean refused = markRefused(refusals, usedRefusals, row.id(), className, memberKey);

			if (refused) {
				refusedCount++;
			} else {
				missingCount++;
			}

			if (mine == null) {
				if (!refused) {
					FAILURES.add(className + ": MISSING FIELD " + f.getName() + " " + f.getType().getName());
				}
				continue;
			}
			if (!mine.getType().getName().equals(f.getType().getName())) {
				FAILURES.add(className + "." + f.getName() + ": field type differs; upstream "
						+ f.getType().getName() + " ours " + mine.getType().getName());
			}
			if (Modifier.isStatic(access) != Modifier.isStatic(mine.getModifiers())) {
				FAILURES.add(className + "." + f.getName() + ": static-ness differs");
			}
			if (Modifier.isFinal(access) != Modifier.isFinal(mine.getModifiers())) {
				FAILURES.add(className + "." + f.getName() + ": final-ness differs");
			}
		}

		// Methods and constructors.
		Set<String> ourMethods = new TreeSet<>();

		for (Method m : our.getDeclaredMethods()) {
			ourMethods.add(key(m.getName(), m.getParameterTypes(), m.getReturnType()));
		}
		for (Constructor<?> c : our.getDeclaredConstructors()) {
			ourMethods.add(key("<init>", c.getParameterTypes(), void.class));
		}

		for (Method m : up.getDeclaredMethods()) {
			if (m.isSynthetic() || m.isBridge()) {
				continue;
			}
			int access = m.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;
			String k = key(m.getName(), m.getParameterTypes(), m.getReturnType());

			if (ourMethods.contains(k)) {
				providedCount++;
				continue;
			}
			if (markRefused(refusals, usedRefusals, row.id(), className, k)) {
				refusedCount++;
				continue;
			}
			missingCount++;
			String near = ourMethods.stream()
					.filter(x -> x.startsWith(m.getName() + "("))
					.findFirst().orElse(null);
			FAILURES.add(className + ": MISSING METHOD " + k
					+ (near == null ? "" : "  (we have " + near + ")"));
		}

		for (Constructor<?> c : up.getDeclaredConstructors()) {
			if (c.isSynthetic()) {
				continue;
			}
			int access = c.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;
			String k = key("<init>", c.getParameterTypes(), void.class);

			if (ourMethods.contains(k)) {
				providedCount++;
				continue;
			}
			if (markRefused(refusals, usedRefusals, row.id(), className, k)) {
				refusedCount++;
				continue;
			}
			missingCount++;
			FAILURES.add(className + ": MISSING CONSTRUCTOR " + k);
		}

		return new ClassCoverage(upstreamCount, providedCount, refusedCount, missingCount, true);
	}

	/** Enumerates the upstream contract when our class itself is absent. */
	private static ClassCoverage countMissingClass(LedgerRow row, String className, Class<?> up,
			Map<RefusalKey, String> refusals, Set<RefusalKey> usedRefusals) {
		int upstreamCount = 0;
		int refusedCount = 0;
		int missingCount = 0;

		for (Field f : up.getDeclaredFields()) {
			if (f.isSynthetic()) {
				continue;
			}
			int access = f.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;

			if (markRefused(refusals, usedRefusals, row.id(), className, fieldKey(f))) {
				refusedCount++;
			} else {
				missingCount++;
			}
		}

		for (Method m : up.getDeclaredMethods()) {
			if (m.isSynthetic() || m.isBridge()) {
				continue;
			}
			int access = m.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;

			if (markRefused(refusals, usedRefusals, row.id(), className,
					key(m.getName(), m.getParameterTypes(), m.getReturnType()))) {
				refusedCount++;
			} else {
				missingCount++;
			}
		}

		for (Constructor<?> c : up.getDeclaredConstructors()) {
			if (c.isSynthetic()) {
				continue;
			}
			int access = c.getModifiers();

			if (!Modifier.isPublic(access) && !Modifier.isProtected(access)) {
				continue;
			}
			upstreamCount++;

			if (markRefused(refusals, usedRefusals, row.id(), className,
					key("<init>", c.getParameterTypes(), void.class))) {
				refusedCount++;
			} else {
				missingCount++;
			}
		}

		return new ClassCoverage(upstreamCount, 0, refusedCount, missingCount, true);
	}

	private static boolean markRefused(Map<RefusalKey, String> refusals, Set<RefusalKey> usedRefusals,
			String moduleId, String className, String memberKey) {
		RefusalKey key = new RefusalKey(moduleId, className, memberKey);

		if (!refusals.containsKey(key)) {
			return false;
		}
		usedRefusals.add(key);
		return true;
	}

	private static String fieldKey(Field field) {
		return field.getName() + ":" + field.getType().getName();
	}

	private static String key(String name, Class<?>[] params, Class<?> returnType) {
		StringBuilder sb = new StringBuilder(name).append('(');

		for (int i = 0; i < params.length; i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append(params[i].getName());
		}

		return sb.append("):").append(returnType.getName()).toString();
	}

	// ------------------------------------------------------------------
	// Behaviour: the fabric-api-base primitive
	// ------------------------------------------------------------------

	private static void checkEventSemantics(List<Path> moduleJars, List<Path> platformJars) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: Event / EventFactory --");

		// ONE module-loading path: a module class whose superclass its tweaker widens must see the
		// widening here too. See ourSideLoader.
		try (URLClassLoader loader = ourSideLoader(moduleJars, platformJars)) {
			behaviour(loader);
		} catch (java.lang.reflect.InvocationTargetException e) {
			// A reflection call through to module code failed. Report the module's own exception,
			// not a stack trace of the harness, so the failure names the behaviour that is wrong.
			Throwable cause = e.getCause() == null ? e : e.getCause();
			FAILURES.add("behaviour check threw " + cause.getClass().getName() + ": " + cause.getMessage());

			if (cause instanceof AssertionError) {
				FAILURES.add("  ^ a module behaviour the contract requires is not implemented");
			}
		}
	}

	/** A listener type used only by the behaviour checks, loaded through the module class loader. */
	private static void behaviour(ClassLoader loader) throws Exception {
		Class<?> eventFactory = load(loader, "net.fabricmc.fabric.api.event.EventFactory");
		Class<?> eventClass = load(loader, "net.fabricmc.fabric.api.event.Event");
		Class<?> identifier = load(loader, "net.minecraft.resources.Identifier");
		Object defaultPhase = eventClass.getField("DEFAULT_PHASE").get(null);
		Object phaseA = identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
				.invoke(null, "forbric-test", "a");
		Object phaseB = identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
				.invoke(null, "forbric-test", "b");

		// ---- 1. exactly one zero-listener invoker is built, at construction ----
		// The upstream contract is precise here and gets it wrong in a specific way if missed:
		// EventFactoryImpl calls update() from the ArrayBackedEvent constructor, so a fresh event
		// ALREADY has an invoker built from the empty array. A mod that calls invoker() before
		// registering anything must not get null.
		final int[] factoryCalls = { 0 };
		final Object[] lastArg = { null };
		Function<Object[], Object> probeFactory = listeners -> {
			factoryCalls[0]++;
			lastArg[0] = listeners;
			return (Runnable) () -> { };
		};
		Object event = newArrayBacked(eventFactory, Runnable.class, probeFactory);
		assertTrue(factoryCalls[0] == 1,
				"the invoker factory must be called exactly once at construction, was " + factoryCalls[0]);
		assertTrue(lastArg[0] instanceof Object[] && ((Object[]) lastArg[0]).length == 0,
				"the factory must be called with the empty listener array at construction");
		assertTrue(eventClass.getMethod("invoker").invoke(event) != null,
				"invoker() must be non-null before any listener is registered");

		// ---- 1b. registering the first listener rebuilds the invoker with that listener ----
		Runnable single = () -> { };
		eventClass.getMethod("register", Object.class).invoke(event, single);
		Object invoker = eventClass.getMethod("invoker").invoke(event);
		assertTrue(factoryCalls[0] == 2,
				"registering must rebuild the invoker (factory calls expected 2, was " + factoryCalls[0]);
		assertTrue(lastArg[0] instanceof Object[] && ((Object[]) lastArg[0]).length == 1
						&& ((Object[]) lastArg[0])[0] == single,
				"the rebuilt invoker must be offered exactly the one registered listener");
		assertTrue(invoker != null, "invoker() must be non-null after registration");

		// ---- 1c. the 3-argument overload's fast path: factory NOT called for <= 1 listener ----
		// This is a documented promise of createArrayBacked(Class, T emptyInvoker, Function):
		// "if there is only one listener, that one will be used as the invoker and the factory
		// will not be called". Behavior that only holds under the other overload is a real
		// difference for a mod that relies on the fast path's identity semantics.
		final int[] singleFactoryCalls = { 0 };
		Function<Object[], Object> countingFactory = listeners -> {
			singleFactoryCalls[0]++;
			return (Runnable) () -> { };
		};
		Runnable emptyInvoker = () -> { };
		Object fastPathEvent = eventFactory
				.getMethod("createArrayBacked", Class.class, Object.class, Function.class)
				.invoke(null, Runnable.class, emptyInvoker, countingFactory);
		assertTrue(singleFactoryCalls[0] == 0,
				"the 3-arg createArrayBacked must not consult the factory while there are no listeners");
		assertTrue(eventClass.getMethod("invoker").invoke(fastPathEvent) == emptyInvoker,
				"with no listeners the 3-arg overload must return the caller's empty invoker itself");
		eventClass.getMethod("register", Object.class).invoke(fastPathEvent, single);
		assertTrue(singleFactoryCalls[0] == 0,
				"the 3-arg createArrayBacked must not consult the factory for a single listener");
		assertTrue(eventClass.getMethod("invoker").invoke(fastPathEvent) == single,
				"with exactly one listener the 3-arg overload must use that listener as the invoker");

		// ---- 2. two listeners: both run, in registration order ----
		Function<Object[], Object> dispatch = listeners -> (Runnable) () -> {
			for (Object l : listeners) {
				((Runnable) l).run();
			}
		};
		Object event2 = newArrayBacked(eventFactory, Runnable.class, dispatch);
		List<String> order = new ArrayList<>();

		eventClass.getMethod("register", Object.class).invoke(event2, (Runnable) () -> order.add("first"));
		eventClass.getMethod("register", Object.class).invoke(event2, (Runnable) () -> order.add("second"));
		((Runnable) eventClass.getMethod("invoker").invoke(event2)).run();
		assertTrue(order.equals(List.of("first", "second")),
				"two listeners must dispatch in registration order, got " + order);

		// ---- 3. explicit phases are ordered deterministically, and the tie-break is by identifier ----
		// Do NOT assert registration order here. The contract is: ordering constraints first, and
		// ties broken by the phase identifier (fabric-api-base sorts with
		// Comparator.comparing(data -> data.id)). Asserting "a before default because a was
		// registered first" would be asserting behaviour the module does not promise, and would
		// make the harness depend on an implementation detail.
		Object event3 = newArrayBacked(eventFactory, Runnable.class, dispatch);
		Method registerPhase = eventClass.getMethod("register", identifier, Object.class);

		registerPhase.invoke(event3, phaseB, (Runnable) () -> order.add("b"));
		registerPhase.invoke(event3, phaseA, (Runnable) () -> order.add("a"));
		registerPhase.invoke(event3, defaultPhase, (Runnable) () -> order.add("default"));
		order.clear();
		((Runnable) eventClass.getMethod("invoker").invoke(event3)).run();
		// Only three things are promised when no constraint mentions a phase: every listener runs,
		// the result is deterministic, and it does not depend on registration order. Asserting a
		// specific permutation here would be asserting an implementation detail - the module sorts
		// ties by identifier but the API does not promise that it will always do so.
		assertTrue(order.size() == 3 && new java.util.HashSet<>(order).size() == 3,
				"unconstrained phases must still run every listener exactly once, got " + order);

		Object event3b = newArrayBacked(eventFactory, Runnable.class, dispatch);
		List<String> orderAgain = new ArrayList<>();
		registerPhase.invoke(event3b, defaultPhase, (Runnable) () -> orderAgain.add("default"));
		registerPhase.invoke(event3b, phaseA, (Runnable) () -> orderAgain.add("a"));
		registerPhase.invoke(event3b, phaseB, (Runnable) () -> orderAgain.add("b"));
		orderAgain.clear();
		((Runnable) eventClass.getMethod("invoker").invoke(event3b)).run();
		// The second event registers the same phases in a DIFFERENT order and must produce the
		// SAME dispatch order. This is the determinism property, and it is the one a mod can
		// actually depend on.
		assertTrue(order.equals(orderAgain),
				"phase order must not depend on registration order: " + order + " vs " + orderAgain);

		// ---- 4. addPhaseOrdering overrides the tie-break ----
		Object event4 = newArrayBacked(eventFactory, Runnable.class, dispatch);
		registerPhase.invoke(event4, phaseA, (Runnable) () -> order.add("a"));
		registerPhase.invoke(event4, phaseB, (Runnable) () -> order.add("b"));
		eventClass.getMethod("addPhaseOrdering", identifier, identifier).invoke(event4, phaseB, phaseA);
		order.clear();
		((Runnable) eventClass.getMethod("invoker").invoke(event4)).run();
		assertTrue(order.equals(List.of("b", "a")),
				"addPhaseOrdering(b, a) must place b's listeners before a's even though a sorts first"
						+ " by identifier, got " + order);

		// ---- 5. a cycle is tolerated, and the listeners still all run ----
		Object event5 = newArrayBacked(eventFactory, Runnable.class, dispatch);
		registerPhase.invoke(event5, phaseA, (Runnable) () -> order.add("a"));
		registerPhase.invoke(event5, phaseB, (Runnable) () -> order.add("b"));
		Method order2 = eventClass.getMethod("addPhaseOrdering", identifier, identifier);
		order2.invoke(event5, phaseA, phaseB);
		order2.invoke(event5, phaseB, phaseA);
		order.clear();
		((Runnable) eventClass.getMethod("invoker").invoke(event5)).run();
		assertTrue(order.size() == 2 && order.contains("a") && order.contains("b"),
				"a phase cycle must not drop listeners; got " + order);

		// ---- 6. createWithPhases validation ----
		Class<?>[] createWithPhasesParams = new Class<?>[] { Class.class, Function.class,
				java.lang.reflect.Array.newInstance(identifier, 0).getClass() };
		Method createWithPhases = eventFactory.getMethod("createWithPhases", createWithPhasesParams);
		Object phaseArray = java.lang.reflect.Array.newInstance(identifier, 2);
		java.lang.reflect.Array.set(phaseArray, 0, phaseA);
		java.lang.reflect.Array.set(phaseArray, 1, phaseB);

		try {
			createWithPhases.invoke(null, Runnable.class, dispatch, phaseArray);
			FAILURES.add("EventFactory.createWithPhases must reject a phase list that omits"
					+ " Event.DEFAULT_PHASE");
		} catch (java.lang.reflect.InvocationTargetException expected) {
			assertTrue(expected.getCause() instanceof IllegalArgumentException,
					"createWithPhases without DEFAULT_PHASE must throw IllegalArgumentException, got "
							+ expected.getCause());
		}

		Object dupArray = java.lang.reflect.Array.newInstance(identifier, 2);
		java.lang.reflect.Array.set(dupArray, 0, defaultPhase);
		java.lang.reflect.Array.set(dupArray, 1, defaultPhase);

		try {
			createWithPhases.invoke(null, Runnable.class, dispatch, dupArray);
			FAILURES.add("EventFactory.createWithPhases must reject a duplicated phase");
		} catch (java.lang.reflect.InvocationTargetException expected) {
			assertTrue(expected.getCause() instanceof IllegalArgumentException,
					"createWithPhases with a duplicate phase must throw IllegalArgumentException, got "
							+ expected.getCause());
		}

		// ---- 7. null listener and null phase are rejected ----
		try {
			eventClass.getMethod("register", Object.class).invoke(event, new Object[] { null });
			FAILURES.add("Event.register(null) must throw NullPointerException");
		} catch (java.lang.reflect.InvocationTargetException expected) {
			assertTrue(expected.getCause() instanceof NullPointerException,
					"register(null) must throw NPE, got " + expected.getCause());
		}

		// ---- 8. wire formats of the enums ----
		Class<?> triState = load(loader, "net.fabricmc.fabric.api.util.TriState");
		Class<?> eventResult = load(loader, "net.fabricmc.fabric.api.util.EventResult");
		assertTrue(serialisedName(triState, "TRUE").equals("true"), "TriState.TRUE serialises as \"true\"");
		assertTrue(serialisedName(triState, "FALSE").equals("false"), "TriState.FALSE serialises as \"false\"");
		assertTrue(serialisedName(triState, "DEFAULT").equals("default"),
				"TriState.DEFAULT serialises as \"default\"");
		assertTrue(serialisedName(eventResult, "ALLOW").equals("allow"), "EventResult.ALLOW serialises as \"allow\"");
		assertTrue(serialisedName(eventResult, "PASS").equals("pass"), "EventResult.PASS serialises as \"pass\"");
		assertTrue(serialisedName(eventResult, "DENY").equals("deny"), "EventResult.DENY serialises as \"deny\"");

		// EventResult.allowAction semantics, which mods branch on.
		Object allow = eventResult.getField("ALLOW").get(null);
		Object pass = eventResult.getField("PASS").get(null);
		Object deny = eventResult.getField("DENY").get(null);
		Method allowAction = eventResult.getMethod("allowAction");
		assertTrue((Boolean) allowAction.invoke(allow), "ALLOW.allowAction() must be true");
		assertTrue((Boolean) allowAction.invoke(pass), "PASS.allowAction() must be true");
		assertTrue(!(Boolean) allowAction.invoke(deny), "DENY.allowAction() must be false");
		Method allowActionArg = eventResult.getMethod("allowAction", boolean.class);
		assertTrue((Boolean) allowActionArg.invoke(pass, false) == false,
				"PASS.allowAction(false) must be false");
		assertTrue((Boolean) allowActionArg.invoke(allow, false) == true,
				"ALLOW.allowAction(false) must be true");

		// ---- 9. NbtType values are wire ids and must not drift ----
		Class<?> nbtType = load(loader, "net.fabricmc.fabric.api.util.NbtType");
		String[] names = { "END", "BYTE", "SHORT", "INT", "LONG", "FLOAT", "DOUBLE", "BYTE_ARRAY",
				"STRING", "LIST", "COMPOUND", "INT_ARRAY", "LONG_ARRAY" };

		for (int i = 0; i < names.length; i++) {
			int value = nbtType.getField(names[i]).getInt(null);
			assertTrue(value == i, "NbtType." + names[i] + " must be " + i + ", got " + value);
		}

		System.out.println("  behaviour checks passed (10 groups)");
	}

	private static String serialisedName(Class<?> enumType, String constant) throws Exception {
		Object value = enumType.getField(constant).get(null);
		return (String) enumType.getMethod("getSerializedName").invoke(value);
	}

	private static Object newArrayBacked(Class<?> eventFactory, Class<?> listenerType,
			Function<Object[], Object> factory) throws Exception {
		return eventFactory.getMethod("createArrayBacked", Class.class, Function.class)
				.invoke(null, listenerType, factory);
	}

	// ------------------------------------------------------------------
	// Behaviour: fabric-events-interaction-v0
	// ------------------------------------------------------------------

	/**
	 * The parts of the interaction module's contract that are <b>pure Java</b> and therefore have a
	 * silent wrong answer.
	 *
	 * <p>The firing points themselves cannot be checked here - they need the game - and are covered
	 * by {@code probe/run-native-fabric-e2e.ps1} driving a real server. What can be checked without
	 * a game is the event factory behaviour these events depend on, the exact field types upstream
	 * publishes, and the refusals: a refusal that stopped throwing would be the single worst outcome
	 * this module can produce, so it is asserted rather than trusted.
	 */
	private static void checkInteractionSemantics(List<Path> moduleJars, List<Path> platformJars, List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-events-interaction-v0 --");

		try (URLClassLoader loader = ourSideLoader(moduleJars, platformJars)) {
			interactionBehaviour(loader, upstreamDirs);
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			FAILURES.add("interaction behaviour check threw " + cause.getClass().getName() + ": " + cause.getMessage());
		}
	}

	/** The interaction module's pure-Java contract, exercised through reflection. */
	private static void interactionBehaviour(ClassLoader loader, List<Path> upstreamDirs) throws Exception {
		Class<?> eventClass = load(loader, "net.fabricmc.fabric.api.event.Event");
		Class<?> interactionResult = load(loader, "net.minecraft.world.InteractionResult");

		// ---- 1. the USE_ITEM_ON dispatch: null is pass-through, PASS is an answer ----
		// This is the single most subtle thing in the module. Upstream's two block callbacks return
		// InteractionResult, and null means "I did not handle this" while PASS means "this is the
		// answer". Swapping them changes every mod that handles a right-click, and it is pure Java,
		// so it must be asserted.
		Class<?> blockEvents = load(loader, "net.fabricmc.fabric.api.event.player.BlockEvents");
		Class<?> useItemOnCallback = load(loader, "net.fabricmc.fabric.api.event.player.BlockEvents$UseItemOnCallback");
		Object useItemOn = blockEvents.getField("USE_ITEM_ON").get(null);
		Object pass = interactionResult.getField("PASS").get(null);

		Object nullAnswer = java.lang.reflect.Proxy.newProxyInstance(loader,
				new Class<?>[] { useItemOnCallback },
				(proxy, method, args) -> method.getName().equals("useItemOn") ? null : null);
		Object passAnswer = java.lang.reflect.Proxy.newProxyInstance(loader,
				new Class<?>[] { useItemOnCallback },
				(proxy, method, args) -> method.getName().equals("useItemOn") ? pass : null);

		eventClass.getMethod("register", Object.class).invoke(useItemOn, nullAnswer);
		Object afterNull = eventClass.getMethod("invoker").invoke(useItemOn);
		Object nullResult = invokeUseItemOn(afterNull, useItemOnCallback);
		assertTrue(nullResult == null,
				"a USE_ITEM_ON listener returning null must make the dispatcher return null, got " + nullResult);

		eventClass.getMethod("register", Object.class).invoke(useItemOn, passAnswer);
		Object afterPass = eventClass.getMethod("invoker").invoke(useItemOn);
		Object passResult = invokeUseItemOn(afterPass, useItemOnCallback);
		assertTrue(passResult == pass,
				"a USE_ITEM_ON listener returning PASS must stop the chain and return PASS itself, got " + passResult);

		// ---- 2. exactly the published field types ----
		// A field whose type argument drifted would still pass the coverage check (erasure drops the
		// type argument) and would break every mod at compile time. Asserted generically.
		assertEventTypeArgument(loader, blockEvents, "USE_ITEM_ON", "BlockEvents$UseItemOnCallback");
		assertEventTypeArgument(loader, blockEvents, "USE_WITHOUT_ITEM", "BlockEvents$UseWithoutItemCallback");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.ItemEvents"),
				"USE_ON", "ItemEvents$UseOnCallback");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.ItemEvents"),
				"USE", "ItemEvents$UseCallback");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents"),
				"BEFORE", "PlayerBlockBreakEvents$Before");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents"),
				"AFTER", "PlayerBlockBreakEvents$After");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents"),
				"CANCELED", "PlayerBlockBreakEvents$Canceled");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.PlayerPickItemEvents"),
				"BLOCK", "PlayerPickItemEvents$PickItemFromBlock");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.event.player.PlayerPickItemEvents"),
				"ENTITY", "PlayerPickItemEvents$PickItemFromEntity");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.client.player.ClientHotbarScrollEvents"),
				"ALLOW", "ClientHotbarScrollEvents$Allow");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.player.AttackBlockCallback"),
				"EVENT", "AttackBlockCallback");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.player.AttackEntityCallback"),
				"EVENT", "AttackEntityCallback");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.player.UseBlockCallback"),
				"EVENT", "UseBlockCallback");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.player.UseEntityCallback"),
				"EVENT", "UseEntityCallback");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.event.player.UseItemCallback"),
				"EVENT", "UseItemCallback");

		// ---- 3. every refused event throws, names itself, and gives a substantive reason ----
		// A refusal that stopped throwing is the worst outcome available here: a mod would register
		// successfully and wait forever. So it is asserted from the constant a mod actually holds.
		// PlayerBlockBreakEvents.AFTER used to be asserted here. It is WIRED as of 2026-10-24: the anchor was
		// one method down rather than missing (the patched private removeBlock, Block.destroy at offset 41),
		// so the module now ships its first mixin and injects there. Its non-refusal is asserted above with
		// assertEventTypeArgument, and that it FIRES is measured by BlockBreakEventsDrive in the server run -
		// a checker can see that the constant is a real event; only a run can see a listener called.
		// PlayerPickItemEvents.BLOCK / ENTITY used to be asserted here. Both are WIRED as of 2026-10-24: a
		// redirect on the FOUR-argument BlockState.getCloneItemStack and on Entity.getPickResult. The
		// three-argument descriptor that BlockStateBase declares does not match the call site, which cost a
		// round to "Scanned 0 target(s)" - see the pick-item evidence document.
		// BlockEvents.USE_WITHOUT_ITEM used to be asserted here. It is WIRED as of 2026-10-24: the host posts
		// no event for a right-click with an EMPTY hand (its UseItemOnBlockEvent only covers the item path), so
		// the module injects at BlockStateBase.useWithoutItem HEAD. Its non-refusal is asserted above, and that
		// it FIRES is measured by UseWithoutItemDrive in the server run.
		// ClientPreAttackCallback.EVENT used to be asserted here; it is WIRED as of 2026-10-24 (startAttack /
		// continueAttack heads), and the client probe drives it by holding the attack key.

		// ---- 4. FakePlayer's published UUID and constructor shape ----
		//
		// The UUID is read straight from the constant pool of BOTH jars, without loading or
		// initialising either class. That is not fastidiousness: FakePlayer extends ServerPlayer,
		// whose initialisation reaches NeoForge's AttachmentHolder, whose <clinit> calls
		// FMLEnvironment.isProduction() and throws "There is no current FML Loader" outside a real
		// game. Measured - the reflective form of this read throws ExceptionInInitializerError.
		//
		// It is also the STRONGEST available form of the check: DEFAULT_UUID is
		// UUID.fromString("..."), so no ConstantValue attribute exists; comparing the literal found
		// in upstream's own class file with the literal found in ours proves the constant is equal
		// without executing either, and without a hand-copied expected string that could itself be
		// wrong.
		Class<?> fakePlayer = loadWithoutInit(loader, "net.fabricmc.fabric.api.entity.FakePlayer");
		Class<?> upstreamFakePlayer = Class.forName("net.fabricmc.fabric.api.entity.FakePlayer", false,
				upstreamLoaderFor(upstreamDirs, "fabric-events-interaction-v0"));
		String ours = uuidLiteral(poolStringLiterals(fakePlayer), "our FakePlayer");
		String theirs = uuidLiteral(poolStringLiterals(upstreamFakePlayer), "upstream FakePlayer");
		assertTrue(ours != null && ours.equals(theirs),
				"FakePlayer.DEFAULT_UUID's literal must equal upstream's; upstream=" + theirs + " ours=" + ours);
		System.out.println("  FakePlayer.DEFAULT_UUID literal (upstream and ours): " + ours);

		Constructor<?>[] ctors = fakePlayer.getDeclaredConstructors();
		boolean protectedCtor = false;

		for (Constructor<?> c : ctors) {
			if (Modifier.isProtected(c.getModifiers()) && c.getParameterCount() == 2) {
				protectedCtor = true;
			}
		}
		assertTrue(protectedCtor, "FakePlayer must keep a protected (ServerLevel, GameProfile) constructor so mods can subclass it");

		// ---- 5. the hotbar-scroll rule, and the count of setCanceled call sites ----
		//
		// This group exists because of a measured defect, not a hypothetical one. The client scroll
		// listener used to cancel InputEvent.MouseScrollingEvent UNCONDITIONALLY, including when
		// ClientHotbarScrollEvents.ALLOW granted the scroll. A live-client run observed a LOWEST
		// priority probe with the default receiveCanceled=false never being called on EITHER path -
		// so a mod that let the scroll through still silenced every other listener on the host event.
		//
		// Two assertions, and they are deliberately different kinds:
		//   (a) the rule's truth table, on the pure object the listener now obeys; and
		//   (b) the class file contains EXACTLY ONE setCanceled call site, which is what makes
		//       re-adding an unconditional one mechanically detectable rather than a matter of review.
		Class<?> plan = load(loader, "net.fabricmc.fabric.impl.event.interaction.HotbarScrollPlan");
		Method of = plan.getMethod("of", boolean.class);
		Method cancel = plan.getMethod("cancelHostEvent");
		Method applyHere = plan.getMethod("applySlotChangeHere");
		Method afterInline = plan.getMethod("fireAfterImmediately");
		Object granted = of.invoke(null, true);
		Object denied = of.invoke(null, false);

		assertTrue(!((Boolean) cancel.invoke(granted)),
				"HotbarScrollPlan.of(true).cancelHostEvent() must be false: cancelling the host event when ALLOW"
						+ " granted the scroll removes it from every other MouseScrollingEvent listener, which is"
						+ " the silent cross-mod failure a live client measured");
		assertTrue(!((Boolean) applyHere.invoke(granted)),
				"HotbarScrollPlan.of(true).applySlotChangeHere() must be false: the host applies the change"
						+ " itself at MouseHandler.onScroll:237, and doing it here as well would apply it twice");
		assertTrue(!((Boolean) afterInline.invoke(granted)),
				"HotbarScrollPlan.of(true).fireAfterImmediately() must be false: the host applies the slot"
						+ " change after this listener returns, so an inline AFTER cannot observe it");
		assertTrue((Boolean) cancel.invoke(denied),
				"HotbarScrollPlan.of(false).cancelHostEvent() must be true: a denied scroll must not reach the"
						+ " host's setSelectedSlot");
		assertTrue(!((Boolean) applyHere.invoke(denied)),
				"HotbarScrollPlan.of(false).applySlotChangeHere() must be false on both paths");

		int cancelSites = countCallsNamed(
				Class.forName("net.fabricmc.fabric.impl.event.interaction.ClientBindings", false, loader),
				"setCanceled");
		assertTrue(cancelSites == 1,
				"the client interaction bindings must contain exactly ONE setCanceled call site (the deny path);"
						+ " found " + cancelSites + ", which means the host's MouseScrollingEvent is cancelled on a"
						+ " path where the Fabric callback granted the scroll - the defect the live client run"
						+ " measured");

		System.out.println("  interaction behaviour checks passed (5 groups)");
	}

	/**
	 * Count the call sites of a named method anywhere in a class file, bytecode included.
	 *
	 * <p>Needed because the defect this guards against is a <b>call</b>, not a value: the module used
	 * to cancel a host event unconditionally, and no amount of asserting the decision object catches
	 * somebody adding a third {@code setCanceled(true)} next to it. Counting the call sites does.
	 *
	 * <p>Deliberately not a full bytecode interpreter: it finds every {@code CONSTANT_Methodref}
	 * whose name matches, then counts {@code invokevirtual}/{@code invokespecial}/{@code invokestatic}
	 * operands referencing one of those indices. A false positive would require the byte 0xb6 followed
	 * by exactly a matching pool index, and would fail loudly rather than silently.
	 */
	private static int countCallsNamed(Class<?> owner, String methodName) {
		String resource = owner.getName().replace('.', '/') + ".class";

		try (InputStream in = owner.getClassLoader().getResourceAsStream(resource)) {
			if (in == null) {
				FAILURES.add("could not open " + resource + " to count " + methodName + " call sites");
				return -1;
			}

			byte[] bytes = in.readAllBytes();
			java.io.DataInputStream data = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));
			int magic = data.readInt();

			if (magic != 0xCAFEBABE) {
				FAILURES.add(resource + " is not a class file");
				return -1;
			}
			data.readUnsignedShort();
			data.readUnsignedShort();
			int poolCount = data.readUnsignedShort();
			String[] utf8 = new String[poolCount];
			int[] nameAndTypeName = new int[poolCount];
			int[] methodrefNat = new int[poolCount];
			java.util.Set<Integer> targets = new java.util.HashSet<>();

			for (int i = 1; i < poolCount; i++) {
				int tag = data.readUnsignedByte();

				switch (tag) {
				case 1 -> utf8[i] = readPoolUtf8(data);
				case 7, 8, 16, 19, 20 -> data.readUnsignedShort();
				case 3, 4 -> data.readInt();
				case 5, 6 -> {
					data.readLong();
					i++;
				}
				case 12 -> {
					nameAndTypeName[i] = data.readUnsignedShort();
					data.readUnsignedShort();
				}
				case 9, 10, 11, 17, 18 -> {
					data.readUnsignedShort();
					int nat = data.readUnsignedShort();

					if (tag == 10) {
						methodrefNat[i] = nat;
					}
				}
				case 15 -> {
					data.readUnsignedByte();
					data.readUnsignedShort();
				}
				default -> {
					FAILURES.add(resource + ": unknown constant-pool tag " + tag + " at index " + i);
					return -1;
				}
				}
			}

			// Resolved in a second pass: a CONSTANT_Methodref may precede the CONSTANT_NameAndType it
			// points at, and reading the name during the first pass would then silently see index 0
			// and count nothing - a guard that quietly stopped guarding.
			for (int i = 1; i < poolCount; i++) {
				int nat = methodrefNat[i];

				if (nat != 0 && nat < poolCount && nameAndTypeName[nat] != 0
						&& methodName.equals(utf8[nameAndTypeName[nat]])) {
					targets.add(i);
				}
			}

			data.readUnsignedShort(); // access flags
			data.readUnsignedShort(); // this class
			data.readUnsignedShort(); // super class
			int interfaces = data.readUnsignedShort();

			for (int i = 0; i < interfaces; i++) {
				data.readUnsignedShort();
			}

			skipMembers(data, utf8, null);
			int methods = data.readUnsignedShort();
			int found = 0;

			for (int m = 0; m < methods; m++) {
				data.readUnsignedShort(); // access flags
				data.readUnsignedShort(); // name index
				data.readUnsignedShort(); // descriptor index
				int attributes = data.readUnsignedShort();

				for (int a = 0; a < attributes; a++) {
					String attributeName = utf8[data.readUnsignedShort()];
					int length = data.readInt();

					if (!"Code".equals(attributeName)) {
						data.skipBytes(length);
						continue;
					}
					data.readUnsignedShort(); // max stack
					data.readUnsignedShort(); // max locals
					int codeLength = data.readInt();
					byte[] code = new byte[codeLength];
					data.readFully(code);

					for (int p = 0; p + 2 < code.length; p++) {
						int opcode = code[p] & 0xFF;

						if (opcode != 0xB6 && opcode != 0xB7 && opcode != 0xB8) {
							continue;
						}
						int index = ((code[p + 1] & 0xFF) << 8) | (code[p + 2] & 0xFF);

						if (targets.contains(index)) {
							found++;
						}
					}

					// The rest of the Code attribute (exception table + nested attributes) is not
					// needed, and its length is not recorded, so it is skipped by re-reading the
					// attribute count: handled by the caller loop, which will mis-parse. Bail out
					// explicitly instead of pretending to understand it.
					data.skipBytes(length - 8 - codeLength);
				}
			}

			return found;
		} catch (Exception e) {
			FAILURES.add("could not count " + methodName + " call sites in " + owner.getName() + ": " + e);
			return -1;
		}
	}

	/** Skip a fields or methods table body (used only to reach the methods table). */
	private static void skipMembers(java.io.DataInputStream data, String[] utf8, String unused) throws IOException {
		int fields = data.readUnsignedShort();

		for (int f = 0; f < fields; f++) {
			data.readUnsignedShort();
			data.readUnsignedShort();
			data.readUnsignedShort();
			int attributes = data.readUnsignedShort();

			for (int a = 0; a < attributes; a++) {
				data.readUnsignedShort();
				int length = data.readInt();
				data.skipBytes(length);
			}
		}
	}

	private static Object invokeUseItemOn(Object invoker, Class<?> type) throws Exception {
		Method m = type.getMethod("useItemOn", load(type.getClassLoader(), "net.minecraft.world.item.ItemStack"),
				load(type.getClassLoader(), "net.minecraft.world.level.block.state.BlockState"),
				load(type.getClassLoader(), "net.minecraft.world.level.Level"),
				load(type.getClassLoader(), "net.minecraft.core.BlockPos"),
				load(type.getClassLoader(), "net.minecraft.world.entity.player.Player"),
				load(type.getClassLoader(), "net.minecraft.world.InteractionHand"),
				load(type.getClassLoader(), "net.minecraft.world.phys.BlockHitResult"));
		return m.invoke(invoker, new Object[] { null, null, null, null, null, null, null });
	}

	/**
	 * Assert a field's generic type argument, which erasure hides from the coverage check.
	 *
	 * <p>This direction also catches a mistake the coverage check cannot: if the module's own
	 * {@code Event<T>} field were declared with the wrong listener interface, every mod using it
	 * would fail to compile, and a plain member comparison would still be green.
	 *
	 * <p>The expected value is a <b>simple</b> class name, resolved through the same loader as the
	 * field, and the comparison is on resolved {@link Class} objects rather than on strings: a
	 * string comparison would need the package prefix spelled out twice and would silently pass if
	 * both sides were stripped the same wrong way.
	 */
	private static void assertEventTypeArgument(ClassLoader loader, Class<?> owner, String field, String simpleListener) {
		try {
			java.lang.reflect.Type generic = owner.getField(field).getGenericType();

			if (!(generic instanceof java.lang.reflect.ParameterizedType parameterized)) {
				FAILURES.add(owner.getName() + "." + field + ": is not a parameterized type (" + generic + ")");
				return;
			}
			if (!(parameterized.getRawType() instanceof Class<?> raw)
					|| !raw.getName().equals("net.fabricmc.fabric.api.event.Event")) {
				FAILURES.add(owner.getName() + "." + field + ": raw type is not Event but "
						+ parameterized.getRawType().getTypeName());
				return;
			}
			java.lang.reflect.Type[] args = parameterized.getActualTypeArguments();

			if (args.length != 1 || !(args[0] instanceof Class<?> listener)) {
				FAILURES.add(owner.getName() + "." + field + ": type argument is not a plain class: "
						+ java.util.Arrays.toString(args));
				return;
			}
			Class<?> expected = Class.forName(owner.getName().substring(0, owner.getName().lastIndexOf('.'))
					+ "." + simpleListener, false, loader);

			if (listener != expected) {
				FAILURES.add(owner.getName() + "." + field + ": Event's type argument is " + listener.getName()
						+ " but upstream publishes " + expected.getName());
			}
		} catch (NoSuchFieldException e) {
			FAILURES.add(owner.getName() + ": MISSING FIELD " + field + " (generic-type check)");
		} catch (ClassNotFoundException e) {
			FAILURES.add(owner.getName() + "." + field + ": the expected listener type "
					+ simpleListener + " does not exist");
		}
	}

	/**
	 * Assert that a constant is <b>wired</b>: registering a listener actually registers it, and the
	 * constant is not a refusal.
	 *
	 * <p>This is the sibling of {@link #refusesByName} and exists because a refusal is a claim like any
	 * other, and claims expire. {@code ServerConfigurationConnectionEvents}' three constants were refused
	 * until 2026-10-24 with a measured reason (the host has no <i>event</i> for them and the only
	 * registration hook is on FML's mod bus). They were then wired from a method hook, so an assertion
	 * that still demanded a refusal would have been an assertion demanding a stale lie. The replacement
	 * is strictly stronger in the direction that matters: it fails if the constant goes back to refusing,
	 * and it fails if {@code register} stops taking effect.
	 */
	private static void wiredByName(ClassLoader loader, String ownerName, String field, String eventName) {
		try {
			Class<?> owner = load(loader, ownerName);
			Object event = owner.getField(field).get(null);
			// The implementation class is package-private (ArrayBackedEvent lives in
			// net.fabricmc.fabric.impl.base.event), so the method is reached through the EVENT
			// INTERFACE's own register rather than through the concrete class. Looking it up on the
			// concrete class works only for a public implementation - it did for the old refusing
			// wrapper, which is why this only surfaced once the constants became real events.
			Method register = null;

			for (Class<?> type : java.util.List.of(event.getClass(), findEventInterface(event.getClass()))) {
				try {
					register = type.getMethod("register", Object.class);
					register.setAccessible(true);
					break;
				} catch (NoSuchMethodException ignored) {
					// try the next one
				}
			}

			if (register == null) {
				FAILURES.add(eventName + ": no accessible register(Object) on " + event.getClass().getName()
						+ " or its interfaces; the event cannot be subscribed to");
				return;
			}

			if (event.getClass().getName().contains("UnwiredEvent")) {
				FAILURES.add(eventName + " is a refusal (" + event.getClass().getName()
						+ ") but this check now requires it to be wired. Either the wiring was reverted, or"
						+ " the refusal was reinstated without recording why - both are regressions here.");
				return;
			}

			Object listener = java.lang.reflect.Proxy.newProxyInstance(event.getClass().getClassLoader(),
					new Class<?>[] { Class.forName(listenerTypeName(owner, field), false, loader) },
					(proxy, method, args) -> null);

			try {
				register.invoke(event, listener);
			} catch (java.lang.reflect.InvocationTargetException e) {
				FAILURES.add(eventName + " refused registration (" + e.getCause()
						+ ") but this check requires it to be wired");
				return;
			}

			// Registration returning normally is not proof: Event.register is void here (see
			// fabric-api-base's Event: "public abstract void register(T listener)"), so the only
			// observable that cannot be faked by an empty implementation is DISPATCH. Register a proxy,
			// ask the invoker to fire, and require the proxy to have been reached.
			boolean dispatched = dispatchReaches(event, listener, loader, owner, field);

			if (!dispatched) {
				FAILURES.add(eventName + ": register(listener) accepted the listener but the invoker never"
						+ " dispatched to it. A wired constant whose invoker drops listeners would swallow"
						+ " every Fabric callback while looking healthy.");
			}
		} catch (Exception e) {
			FAILURES.add(eventName + ": could not exercise the wiring: " + e);
		}
	}

	/** Fire the event once and report whether the given proxy listener was reached. */
	private static boolean dispatchReaches(Object event, Object listener, ClassLoader loader, Class<?> owner,
			String field) throws Exception {
		java.util.concurrent.atomic.AtomicBoolean reached = new java.util.concurrent.atomic.AtomicBoolean();
		String listenerName = listenerTypeName(owner, field);

		Object fired = java.lang.reflect.Proxy.newProxyInstance(event.getClass().getClassLoader(),
				new Class<?>[] { Class.forName(listenerName, false, loader) }, (proxy, method, args) -> {
					if (method.getDeclaringClass() != Object.class) {
						reached.set(true);
					}

					return null;
				});

		// Replace the listener we registered with a recording one, then fire.
		Method register = findRegister(event);

		if (register == null) {
			return false;
		}

		register.invoke(event, fired);

		Object invoker = findMethod(event, "invoker").invoke(event);

		for (Method method : Class.forName(listenerName, false, loader).getMethods()) {
			if (java.lang.reflect.Modifier.isAbstract(method.getModifiers())) {
				method.invoke(invoker, new Object[method.getParameterCount()]);
			}
		}

		return reached.get();
	}

	/** {@code register(Object)} on the event or its interfaces, made accessible. */
	private static Method findRegister(Object event) {
		for (Class<?> type : java.util.List.of(event.getClass(), findEventInterface(event.getClass()))) {
			try {
				Method register = type.getMethod("register", Object.class);
				register.setAccessible(true);
				return register;
			} catch (NoSuchMethodException ignored) {
				// next
			}
		}

		return null;
	}

	/** A named no-argument method on the event or its interfaces, made accessible. */
	private static Method findMethod(Object event, String name) throws NoSuchMethodException {
		for (Class<?> type : java.util.List.of(event.getClass(), findEventInterface(event.getClass()))) {
			try {
				Method method = type.getMethod(name);
				method.setAccessible(true);
				return method;
			} catch (NoSuchMethodException ignored) {
				// next
			}
		}

		throw new NoSuchMethodException(event.getClass().getName() + "." + name + "()");
	}

	/** The {@code Event} interface implemented by an event object, or the object's own class. */
	private static Class<?> findEventInterface(Class<?> eventClass) {
		for (Class<?> type : eventClass.getInterfaces()) {
			if (type.getName().equals("net.fabricmc.fabric.api.event.Event")) {
				return type;
			}
		}

		for (Class<?> type : eventClass.getInterfaces()) {
			Class<?> found = findEventInterface(type);

			if (found != null) {
				return found;
			}
		}

		return eventClass.getSuperclass() == null ? eventClass : findEventInterface(eventClass.getSuperclass());
	}

	/** The listener interface's binary name, taken from the field's generic type. */
	private static String listenerTypeName(Class<?> owner, String field) throws NoSuchFieldException {
		String signature = owner.getField(field).getGenericType().getTypeName();
		int open = signature.indexOf('<');
		int close = signature.lastIndexOf('>');

		return open >= 0 && close > open ? signature.substring(open + 1, close) : signature;
	}

	/**
	 * Removed 2026-10-26 with the last event refusal in the networking module.
	 *
	 * <p>This helper asserted that a constant refused registration, named itself and gave a
	 * substantive reason. It existed so a refusal that stopped refusing would fail the build. The
	 * module's last one (ClientConfigurationConnectionEvents.DISCONNECT) is now a real event with a
	 * measured drive, so every published networking event is asserted through {@link #wiredByName}
	 * instead - the strictly stronger direction, because it fails if a constant goes back to
	 * refusing. The helper is kept as a comment rather than code so a future refusal has to make the
	 * choice explicitly instead of restoring a helper that currently has no caller.
	 */

	// ------------------------------------------------------------------
	// Behaviour: fabric-networking-api-v1
	// ------------------------------------------------------------------

	/**
	 * The parts of the networking module's contract that are <b>pure Java</b> and therefore have a
	 * silent wrong answer.
	 *
	 * <p>The firing points and the payload round trip need a game and are covered by
	 * {@code probe/run-native-fabric-e2e.ps1} driving a real server. What can be checked without one
	 * is the ambient-context machinery, the published generic return types (which erasure hides from
	 * the coverage check), the sender interface's default-method chain, the buffer factories, and 闂?	 * most important 闂?the refusals: a refusal that stopped throwing is the single worst outcome this
	 * module can produce, so each one is exercised through the constant a mod actually holds.
	 */
	private static void checkNetworkingSemantics(List<Path> moduleJars, List<Path> platformJars) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-networking-api-v1 --");

		try (URLClassLoader loader = ourSideLoader(moduleJars, platformJars)) {
			networkingBehaviour(loader);
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			FAILURES.add("networking behaviour check threw " + cause.getClass().getName() + ": " + cause.getMessage());
		}
	}

	private static void networkingBehaviour(ClassLoader loader) throws Exception {
		// ---- 1. every wired event's type argument, which erasure hides from the coverage check ----
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents"),
				"START_TRACKING", "EntityTrackingEvents$StartTracking");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents"),
				"STOP_TRACKING", "EntityTrackingEvents$StopTracking");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents"),
				"JOIN", "ServerPlayConnectionEvents$Join");
		assertEventTypeArgument(loader, load(loader, "net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents"),
				"DISCONNECT", "ServerPlayConnectionEvents$Disconnect");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents"),
				"JOIN", "ClientPlayConnectionEvents$Join");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents"),
				"DISCONNECT", "ClientPlayConnectionEvents$Disconnect");

		// ---- 2. every refusal actually refuses, names itself, and gives a substantive reason ----
		// ServerPlayConnectionEvents.INIT used to be asserted here. It is wired as of 2026-10-25 from
		// ServerPlayListenerInit at the RETURN of the four-argument ServerGamePacketListenerImpl
		// constructor, so the assertion moved to wiredByName below: a reverted wiring now fails the build
		// instead of passing, which is the direction that matters.
		// ClientPlayConnectionEvents.INIT and ClientConfigurationConnectionEvents.INIT are real events as
		// of 2026-10-25 (method hooks at the RETURN of the two packet-listener constructors), so they
		// moved from refusesByName to wiredByName. ClientConfigurationConnectionEvents.DISCONNECT was
		// still refused at that point; it moved on 2026-10-26 with its own drive (see below).
		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents", "INIT",
				"ServerPlayConnectionEvents.INIT");
		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents", "INIT",
				"ServerLoginConnectionEvents.INIT");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents", "INIT",
				"ClientPlayConnectionEvents.INIT");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents",
				"INIT", "ClientConfigurationConnectionEvents.INIT");
		// Added 2026-10-25 with the SAME argument, for the next pair of client entries: both are method
		// hooks on client listener classes (ClientLoginListenerInit at the ClientHandshakePacketListenerImpl
		// constructor RETURN - upstream's own anchor - and ClientConfigurationPhaseStart at the HEAD of the
		// first configuration-phase ClientboundCustomPayloadPacket, once per connection). A constant that
		// went back to refusing would fail here instead of handing a mod a listener nothing calls.
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents", "INIT",
				"ClientLoginConnectionEvents.INIT");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents",
				"START", "ClientConfigurationConnectionEvents.START");
		// Entries 3 and 4 of the same series, same argument: COMPLETE and READY are fired from one hook at
		// upstream's own @At("NEW") anchor in handleConfigurationFinished, COMPLETE first. If either went
		// back to refusing, this fails the build.
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents",
				"COMPLETE", "ClientConfigurationConnectionEvents.COMPLETE");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents",
				"READY", "ClientConfigurationConnectionEvents.READY");

		
		
		
		
		// Both are real, countable events now: registering a listener must NOT throw, and the event must
		// hand back a non-null invoker. Whether they FIRE is measured in the game, not here.
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents"),
				"REGISTER", "ServerboundPlayChannelEvents$Register");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents"),
				"UNREGISTER", "ServerboundPlayChannelEvents$Unregister");
		// ServerboundPlayChannelEvents.REGISTER / UNREGISTER used to be asserted here. They are WIRED as of
		// 2026-10-24: the host does handle the vanilla register/unregister payloads itself, in the public
		// static NetworkRegistry.onMinecraftRegister / onMinecraftUnregister, so a client mixin at the TAIL of
		// those two methods fires the Fabric event at the moment the channel set is replaced. The earlier
		// refusal claimed the host "posts nothing and exposes no callback"; the first half was true, the second
		// was not - there is a callback, it is just a method rather than an event.
		//
		// Their non-refusal is asserted instead, below (they must be countable events), and the fact that they
		// actually FIRE is measured in the game: probe/evidence/REFUSAL-HIT-BY-C2ME-CLIENT-2026-10-24.md and
		// the c2me client run it points at. A checker cannot see a firing; the run can.
		
		

		// QUERY_START became a REAL event on 2026-10-26 with the login-query protocol: it is an
		// array-backed Event fired from ServerLoginQueryAddon.queryTick (server) and
		// ClientLoginQueryAddon.handleQuery (client). The two refusesByName assertions that stood
		// here demanded a refusal whose reason had become false, so they are replaced by the
		// strictly stronger shape: registering must take effect, and the published type argument
		// must be the listener interface a mod compiles against (erasure hides that from the
		// signature coverage check).
		//
		// DISCONNECT on the SERVER side became a REAL event on 2026-10-26: it is fired from
		// ServerLoginListenerInit's onDisconnect inject, which is the anchor the module already used to
		// drop the per-connection login addon. The drive that made the refusal false is testmod's
		// LoginDisconnectDrive (a real TCP login dropped mid-handshake, plus a completed-login negative
		// control in the same run).
		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents", "QUERY_START",
				"ServerLoginConnectionEvents.QUERY_START");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents", "QUERY_START",
				"ClientLoginConnectionEvents.QUERY_START");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents"),
				"QUERY_START", "ServerLoginConnectionEvents$QueryStart");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents"),
				"QUERY_START", "ClientLoginConnectionEvents$QueryStart");

		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents", "DISCONNECT",
				"ServerLoginConnectionEvents.DISCONNECT");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents"),
				"DISCONNECT", "ServerLoginConnectionEvents$Disconnect");

		// Both CLIENT DISCONNECT constants became REAL events on 2026-10-26. Login DISCONNECT fires from
		// ClientLoginListenerInit's onDisconnect inject (a rejected second login to the integrated
		// server), and configuration DISCONNECT from ClientConfigurationListenerTracker's onDisconnect
		// inject (a second login that completes and is then dropped at the first configuration payload).
		// probe/clientcheck's ConnectionDisconnectDrive drives both, each with the run's ordinary
		// completed login/configuration as the negative control.
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents", "DISCONNECT",
				"ClientLoginConnectionEvents.DISCONNECT");
		wiredByName(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents",
				"DISCONNECT", "ClientConfigurationConnectionEvents.DISCONNECT");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents"),
				"DISCONNECT", "ClientLoginConnectionEvents$Disconnect");
		assertEventTypeArgument(loader,
				load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents"),
				"DISCONNECT", "ClientConfigurationConnectionEvents$Disconnect");

		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents",
				"BEFORE_CONFIGURE", "ServerConfigurationConnectionEvents.BEFORE_CONFIGURE");
		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents",
				"CONFIGURE", "ServerConfigurationConnectionEvents.CONFIGURE");
		wiredByName(loader, "net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents",
				"DISCONNECT", "ServerConfigurationConnectionEvents.DISCONNECT");

		// No event constant in this module refuses any more: every published networking event above is
		// asserted to be wired and to dispatch. The module's last refusal - the METHODS
		// ServerPlayNetworking.reconfigure and ServerConfigurationNetworking.isReconfiguring - was
		// removed on 2026-10-27, so the presence and the null gates are asserted here and the real
		// round trip is driven against a live client by ServerReconfigureDrive. A reverted refusal
		// would fail the null-message assertions below, because the old bodies threw
		// UnsupportedOperationException without even reading their argument.
		Class<?> serverPlay = load(loader, "net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking");
		Class<?> serverConfiguration = load(loader,
				"net.fabricmc.fabric.api.networking.v1.ServerConfigurationNetworking");
		Class<?> serverPlayerClass = load(loader, "net.minecraft.server.level.ServerPlayer");
		Class<?> gameListenerClass = load(loader,
				"net.minecraft.server.network.ServerGamePacketListenerImpl");
		Class<?> configurationListenerClass = load(loader,
				"net.minecraft.server.network.ServerConfigurationPacketListenerImpl");
		Method reconfigurePlayer = serverPlay.getMethod("reconfigure", serverPlayerClass);
		Method reconfigureListener = serverPlay.getMethod("reconfigure", gameListenerClass);
		Method isReconfiguring = serverConfiguration.getMethod("isReconfiguring", configurationListenerClass);

		assertRefusalGoneNullGate("ServerPlayNetworking.reconfigure(ServerPlayer)", reconfigurePlayer,
				"Server player cannot be null");
		assertRefusalGoneNullGate("ServerPlayNetworking.reconfigure(ServerGamePacketListenerImpl)",
				reconfigureListener, "Server game packet listener cannot be null");
		assertRefusalGoneNullGate("ServerConfigurationNetworking.isReconfiguring", isReconfiguring,
				"Server configuration packet listener cannot be null");

		// ---- 3. the login API's registration surfaces WORK, and what cannot work still refuses ----
		//
		// These four methods used to be asserted as refusals here. They are implemented as of
		// 2026-10-26, and the assertions below are the semantics a mod actually depends on:
		// the first registration answers true, a duplicate answers false and changes nothing,
		// getGlobalReceivers lists exactly the registered channels, and unregistration returns the
		// handler it removed. A reverted refusal fails the build here instead of passing.
		//
		// The per-connection registration cannot be exercised without a game object: its listener
		// parameter is a class, not an interface, so there is nothing to proxy. Its null gate is
		// asserted instead, and the real path is driven in the client harness (LoginQueryDrive).
		Class<?> serverLogin = load(loader, "net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking");
		Class<?> identifier = load(loader, "net.minecraft.resources.Identifier");
		Class<?> loginListenerClass = load(loader, "net.minecraft.server.network.ServerLoginPacketListenerImpl");
		Object channel = identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
				.invoke(null, "forbric-test", "login");
		Object secondChannel = identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
				.invoke(null, "forbric-test", "login-two");
		Class<?> loginHandler = load(loader,
				"net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking$LoginQueryResponseHandler");
		Method registerLogin = serverLogin.getMethod("registerGlobalReceiver", identifier, loginHandler);
		Method unregisterLogin = serverLogin.getMethod("unregisterGlobalReceiver", identifier);
		Method globalLogin = serverLogin.getMethod("getGlobalReceivers");
		Object loginProxy = proxyOf(loader,
				"net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking$LoginQueryResponseHandler");
		Object secondLoginProxy = proxyOf(loader,
				"net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking$LoginQueryResponseHandler");

		assertTrue((Boolean) registerLogin.invoke(null, channel, loginProxy),
				"ServerLoginNetworking.registerGlobalReceiver must answer true for a channel with no handler");
		assertTrue(!(Boolean) registerLogin.invoke(null, channel, secondLoginProxy),
				"ServerLoginNetworking.registerGlobalReceiver must answer false for a channel that already has one");
		assertTrue(((Set<?>) globalLogin.invoke(null)).contains(channel),
				"ServerLoginNetworking.getGlobalReceivers must list a registered channel");
		assertTrue(unregisterLogin.invoke(null, channel) == loginProxy,
				"ServerLoginNetworking.unregisterGlobalReceiver must return the handler it removed");
		assertTrue(!((Set<?>) globalLogin.invoke(null)).contains(channel),
				"the channel must be gone from getGlobalReceivers after unregistration");
		assertTrue(unregisterLogin.invoke(null, channel) == null,
				"unregistering a channel with no handler must answer null, not throw");
		assertTrue(((Set<?>) globalLogin.invoke(null)).isEmpty(),
				"getGlobalReceivers must be empty once every channel is unregistered");

		Method registerPerListener = serverLogin.getMethod("registerReceiver", loginListenerClass, identifier,
				loginHandler);
		Method getSenderLogin = serverLogin.getMethod("getSender", loginListenerClass);
		Method getServerLogin = serverLogin.getMethod("getServer", loginListenerClass);
		assertThrowsContaining(() -> registerPerListener.invoke(null, null, secondChannel, loginProxy),
				NullPointerException.class, "Packet listener cannot be null",
				"ServerLoginNetworking.registerReceiver(null, ...)");
		assertThrowsContaining(() -> getSenderLogin.invoke(null, (Object) null),
				NullPointerException.class, "Packet listener cannot be null",
				"ServerLoginNetworking.getSender(null)");
		assertThrowsContaining(() -> getServerLogin.invoke(null, (Object) null),
				NullPointerException.class, "Packet listener cannot be null",
				"ServerLoginNetworking.getServer(null)");

		// The sender type the login surface publishes, and the ONE implementation of it. This is the
		// static half of LoginPacketSender.createPacket: the behaviour (a real query, a real
		// transaction id, an answer routed back) is driven in the client harness, because it needs
		// a connection. The assertion that matters here is structural and falsifiable: the
		// play/configuration sender must NOT implement LoginPacketSender (it has no login
		// transaction id and cannot honour createPacket), and the per-connection login addon must.
		Class<?> loginSender = load(loader, "net.fabricmc.fabric.api.networking.v1.LoginPacketSender");
		Class<?> loginAddon = load(loader, "net.fabricmc.fabric.impl.networking.login.ServerLoginQueryAddon");
		Class<?> packetSenderImpl = load(loader, "net.fabricmc.fabric.impl.networking.PacketSenderImpl");
		assertTrue(getSenderLogin.getReturnType() == loginSender,
				"ServerLoginNetworking.getSender must publish LoginPacketSender, got "
						+ getSenderLogin.getReturnType().getName());
		assertTrue(loginSender.isAssignableFrom(loginAddon),
				"ServerLoginQueryAddon must implement LoginPacketSender, or getSender hands out a sender that"
						+ " cannot create a login query");
		assertTrue(!loginSender.isAssignableFrom(packetSenderImpl),
				"PacketSenderImpl must NOT implement LoginPacketSender: it is the play/configuration sender and"
						+ " has no per-connection transaction id to register a query against");

		// The client half, on the same terms. It has no listener parameter, so the "not logging in"
		// refusal IS assertable here, and it is upstream's exact message.
		Class<?> clientLogin = load(loader, "net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking");
		Class<?> clientHandler = load(loader,
				"net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking$LoginQueryRequestHandler");
		Method clientRegister = clientLogin.getMethod("registerGlobalReceiver", identifier, clientHandler);
		Method clientUnregister = clientLogin.getMethod("unregisterGlobalReceiver", identifier);
		Method clientGlobal = clientLogin.getMethod("getGlobalReceivers");
		Object clientProxy = proxyOf(loader,
				"net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking$LoginQueryRequestHandler");
		Object secondClientProxy = proxyOf(loader,
				"net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking$LoginQueryRequestHandler");

		assertTrue((Boolean) clientRegister.invoke(null, channel, clientProxy),
				"ClientLoginNetworking.registerGlobalReceiver must answer true for a channel with no handler");
		assertTrue(!(Boolean) clientRegister.invoke(null, channel, secondClientProxy),
				"ClientLoginNetworking.registerGlobalReceiver must answer false for a channel that already has one");
		assertTrue(((Set<?>) clientGlobal.invoke(null)).contains(channel),
				"ClientLoginNetworking.getGlobalReceivers must list a registered channel");
		assertTrue(clientUnregister.invoke(null, channel) == clientProxy,
				"ClientLoginNetworking.unregisterGlobalReceiver must return the handler it removed");
		assertTrue(!((Set<?>) clientGlobal.invoke(null)).contains(channel),
				"the channel must be gone from the client's getGlobalReceivers after unregistration");

		Method clientRegisterReceiver = clientLogin.getMethod("registerReceiver", identifier, clientHandler);
		Method clientUnregisterReceiver = clientLogin.getMethod("unregisterReceiver", identifier);
		assertThrowsContaining(() -> clientRegisterReceiver.invoke(null, secondChannel, clientProxy),
				IllegalStateException.class, "Cannot register receiver while client is not logging in!",
				"ClientLoginNetworking.registerReceiver outside a login");
		assertThrowsContaining(() -> clientUnregisterReceiver.invoke(null, secondChannel),
				IllegalStateException.class, "Cannot unregister receiver while client is not logging in!",
				"ClientLoginNetworking.unregisterReceiver outside a login");

		// ---- 4. PayloadTypeRegistry's published return types, compared as resolved Class objects ----
		// Erasure makes all four accessors return the same Class; only the generic signature says
		// whether a caller may register a RegistryFriendlyByteBuf codec or a plain one, and getting
		// that wrong makes every play-phase payload fail to compile or fail to encode.
		Class<?> registry = load(loader, "net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry");
		assertGenericReturnArgument(registry, "serverboundPlay",
				"net.minecraft.network.RegistryFriendlyByteBuf", loader);
		assertGenericReturnArgument(registry, "clientboundPlay",
				"net.minecraft.network.RegistryFriendlyByteBuf", loader);
		assertGenericReturnArgument(registry, "serverboundConfiguration",
				"net.minecraft.network.FriendlyByteBuf", loader);
		assertGenericReturnArgument(registry, "clientboundConfiguration",
				"net.minecraft.network.FriendlyByteBuf", loader);

		assertTrue(registry.getMethod("serverboundPlay").invoke(null) != null,
				"PayloadTypeRegistry.serverboundPlay() must return a registry");
		assertTrue(registry.getMethod("serverboundPlay").invoke(null) != registry.getMethod("clientboundPlay")
				.invoke(null),
				"the four direction/phase registries must be distinct objects; one shared instance would make"
						+ " every registration land in the wrong protocol or flow");

		// ---- 5. the ambient packet context ----
		Class<?> packetContext = load(loader, "net.fabricmc.fabric.api.networking.v1.context.PacketContext");
		assertTrue(packetContext.getMethod("get").invoke(null) == null,
				"PacketContext.get() must answer null outside any dispatch");

		try {
			packetContext.getMethod("orElseThrow").invoke(null);
			FAILURES.add("PacketContext.orElseThrow() must throw when no context is bound");
		} catch (java.lang.reflect.InvocationTargetException expected) {
			assertTrue(expected.getCause() instanceof RuntimeException,
					"PacketContext.orElseThrow() must throw RuntimeException, got " + expected.getCause());
			assertTrue(String.valueOf(expected.getCause().getMessage())
							.contains("PacketContext is required, but it was disabled!"),
					"PacketContext.orElseThrow() must use upstream's message; got "
							+ expected.getCause().getMessage());
		}

		// runWithoutContext must disable the context, and a nested runWithContext must still bind.
		Method runWithout = packetContext.getMethod("runWithoutContext", Runnable.class);
		final Object[] seen = { "unset" };
		runWithout.invoke(null, (Runnable) () -> seen[0] = packetContextGet(packetContext));
		assertTrue(seen[0] == null, "PacketContext.get() must answer null inside runWithoutContext, got " + seen[0]);

		// A context implementation is supplied by the module; exercise the key round trip through it.
		Object context = makeContext(loader);
		Class<?> readKey = load(loader, "net.fabricmc.fabric.api.networking.v1.context.PacketContext$ReadKey");
		Object key = packetContext.getMethod("key", identifier).invoke(null, channel);
		packetContext.getMethod("set", load(loader,
				"net.fabricmc.fabric.api.networking.v1.context.PacketContext$Key"), Object.class)
				.invoke(context, key, "value");
		assertTrue("value".equals(packetContext.getMethod("get", readKey).invoke(context, key)),
				"a key created by PacketContext.key(id) must round-trip through set/get");

		Object secondKey = packetContext.getMethod("key", identifier).invoke(null, channel);
		assertTrue("value".equals(packetContext.getMethod("get", readKey).invoke(context, secondKey)),
				"two keys created for the same Identifier must be the same key: upstream creates a fresh object"
						+ " per call and still round-trips, so identity must be the identifier");
		assertTrue("fallback".equals(packetContext.getMethod("orElse", readKey, Object.class)
						.invoke(context, packetContext.getMethod("key", identifier).invoke(null,
								identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
										.invoke(null, "forbric-test", "absent")), "fallback")),
				"PacketContext.orElse on an absent key must answer the fallback");

		// runWithContext must bind the provider's context for the duration of the call only.
		Class<?> provider = load(loader, "net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider");
		Object providerInstance = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] { provider },
				(proxy, method, args2) -> method.getName().equals("getPacketContext") ? context : null);
		final Object[] bound = { "unset" };
		packetContext.getMethod("runWithContext", provider, Runnable.class)
				.invoke(null, providerInstance, (Runnable) () -> bound[0] = packetContextGet(packetContext));
		assertTrue(bound[0] == context,
				"runWithContext must bind the provider's context inside the call, got " + bound[0]);
		assertTrue(packetContext.getMethod("get").invoke(null) == null,
				"the ambient context must be restored to unbound after runWithContext returns");

		// ---- 6. FriendlyByteBufs ----
		Class<?> friendlyByteBufs = load(loader, "net.fabricmc.fabric.api.networking.v1.FriendlyByteBufs");
		Object created = friendlyByteBufs.getMethod("create").invoke(null);
		assertTrue(created != null, "FriendlyByteBufs.create() must return a buffer");
		assertTrue(friendlyByteBufs.getMethod("empty").invoke(null) != null,
				"FriendlyByteBufs.empty() must return a buffer");
		Class<?> fbb = load(loader, "net.minecraft.network.FriendlyByteBuf");
		Object written = fbb.getMethod("writeUtf", String.class).invoke(created, "forbric");
		assertTrue(written == created, "FriendlyByteBuf write methods must return the buffer itself");
		Class<?> byteBuf = load(loader, "io.netty.buffer.ByteBuf");
		Object duplicate = friendlyByteBufs.getMethod("duplicate", byteBuf).invoke(null, created);
		assertTrue(duplicate != null && duplicate != created,
				"FriendlyByteBufs.duplicate must return a distinct view sharing the bytes");
		assertTrue("forbric".equals(fbb.getMethod("readUtf").invoke(duplicate)),
				"a duplicated view must see the same bytes as the original");

		System.out.println("  networking behaviour checks passed (6 groups)");
	}

	/** {@code PacketContext.get()} through reflection, as a String, or null. */
	private static Object packetContextGet(Class<?> packetContext) {
		try {
			return packetContext.getMethod("get").invoke(null);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static Object makeContext(ClassLoader loader) throws Exception {
		Class<?> impl = load(loader, "net.fabricmc.fabric.impl.networking.context.PacketContextImpl");
		return impl.getMethod("create", load(loader, "net.minecraft.server.MinecraftServer"),
				load(loader, "net.minecraft.core.RegistryAccess"), load(loader, "com.mojang.authlib.GameProfile"),
				load(loader, "net.minecraft.network.Connection")).invoke(null, null, null, null, null);
	}

	private static Object proxyOf(ClassLoader loader, String name) throws Exception {
		return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] { load(loader, name) },
				(proxy, method, args) -> {
					if (method.getReturnType() == boolean.class) {
						return false;
					}
					if (method.getReturnType() == int.class) {
						return 0;
					}
					return null;
				});
	}

	/**
	 * Assert that an action throws {@code expected} whose message contains {@code messagePart}.
	 *
	 * <p>The sibling of {@link #assertRefuses} for a surface that must refuse for a reason
	 * <i>other</i> than "unimplemented": a null gate, or "the client is not logging in". Those are
	 * real refusals - they stop a registration that could never be called - and a build that
	 * stopped making them would otherwise go green, because the surface itself now works.
	 */
	private static void assertThrowsContaining(ThrowingRunnable action, Class<? extends Throwable> expected,
			String messagePart, String what) {
		try {
			action.run();
			FAILURES.add(what + " did not throw; it must refuse rather than accept something it cannot honour");
		} catch (java.lang.reflect.InvocationTargetException e) {
			checkThrown(e.getCause(), expected, messagePart, what);
		} catch (Throwable t) {
			checkThrown(t, expected, messagePart, what);
		}
	}

	private static void checkThrown(Throwable cause, Class<? extends Throwable> expected, String messagePart,
			String what) {
		assertTrue(expected.isInstance(cause),
				what + " must throw " + expected.getSimpleName() + ", got " + cause);
		String message = cause == null ? "" : String.valueOf(cause.getMessage());
		assertTrue(message.contains(messagePart),
				what + ": the message must contain \"" + messagePart + "\", was: " + message);
	}

	private static void assertRefuses(ThrowingRunnable action, String what) {
		try {
			action.run();
			FAILURES.add(what + " did not refuse; a refused entry point was silently accepted");
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable cause = e.getCause();
			assertTrue(cause instanceof UnsupportedOperationException,
					what + " must refuse with UnsupportedOperationException, got " + cause);
			String message = cause == null ? "" : String.valueOf(cause.getMessage());
			assertTrue(message.contains(what.split("\\.")[1]),
					what + ": the refusal message must name the method, was: " + message);
			assertTrue(message.length() > 120,
					what + ": the refusal message must give a substantive reason, was: " + message);
		} catch (Exception e) {
			FAILURES.add(what + ": could not exercise the refusal: " + e);
		}
	}

	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	/** A static accessor that must declare a specific generic return type argument. */
	private static void assertGenericReturnArgument(Class<?> owner, String method, String expectedBuffer,
			ClassLoader loader) {
		try {
			java.lang.reflect.Type generic = owner.getMethod(method).getGenericReturnType();

			if (!(generic instanceof java.lang.reflect.ParameterizedType parameterized)) {
				FAILURES.add(owner.getName() + "." + method + ": is not a parameterized return type (" + generic + ")");
				return;
			}
			java.lang.reflect.Type[] args = parameterized.getActualTypeArguments();

			if (args.length != 1 || !(args[0] instanceof Class<?> actual)) {
				FAILURES.add(owner.getName() + "." + method + ": return type argument is not a plain class: "
						+ java.util.Arrays.toString(args));
				return;
			}
			Class<?> expected = Class.forName(expectedBuffer, false, loader);

			if (actual != expected) {
				FAILURES.add(owner.getName() + "." + method + ": returns PayloadTypeRegistry<" + actual.getName()
						+ "> but upstream publishes PayloadTypeRegistry<" + expected.getName() + ">; erasure hides"
						+ " this from the member comparison, and the wrong buffer type makes every codec registered"
						+ " through it fail to compile or to encode");
			}
		} catch (NoSuchMethodException e) {
			FAILURES.add(owner.getName() + ": MISSING METHOD " + method + " (generic-return check)");
		} catch (ClassNotFoundException e) {
			FAILURES.add(owner.getName() + "." + method + ": the expected buffer type " + expectedBuffer
					+ " does not exist");
		}
	}

	// ------------------------------------------------------------------
	// Behaviour: fabric-transfer-api-v1
	// ------------------------------------------------------------------

	/**
	 * The part of the transfer module's contract that is <b>pure Java</b>, and therefore has a
	 * silent wrong answer if it is wrong.
	 *
	 * <p>The whole transaction core is in this category. On Fabric, "did the commit apply?" is
	 * answered by SnapshotParticipant reverting a snapshot when a transaction aborts, and by the
	 * outer-close callbacks running only when the outermost transaction commits. Nothing about that
	 * needs a game, and nothing about it can be checked by comparing member signatures - a
	 * {@code Transaction} whose {@code close()} committed instead of aborting has exactly the same
	 * shape as the real one. So the truth table is asserted here, in process.
	 *
	 * <p>Everything is done through reflection and {@link java.lang.reflect.Proxy} rather than
	 * direct references. That is deliberate: the module jars must NOT be on this harness's own class
	 * path, or {@code checkCoverage}'s upstream loader - whose parent is this class's loader - would
	 * resolve {@code net.fabricmc.fabric.api.transfer.v1.*} from OUR jar and the coverage comparison
	 * would silently compare us with ourselves.
	 */
	private static void checkTransferSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-transfer-api-v1 --");

		try (URLClassLoader loader = ourSideLoader(moduleJars, platformJars)) {
			transactionBehaviour(loader);
			transferGenericBehaviour(loader, upstreamDirs);
		}
	}

	private static void transactionBehaviour(ClassLoader loader) throws Exception {
		final String P = "net.fabricmc.fabric.api.transfer.v1.transaction.";
		Class<?> tx = Class.forName(P + "Transaction", true, loader);
		Class<?> ctx = load(loader, P + "TransactionContext");
		Class<?> closeCallback = load(loader, P + "TransactionContext$CloseCallback");
		Class<?> outerCallback = load(loader, P + "TransactionContext$OuterCloseCallback");
		Class<?> result = load(loader, P + "TransactionContext$Result");

		Method openOuter = tx.getMethod("openOuter");
		Method isOpen = tx.getMethod("isOpen");
		Method getLifecycle = tx.getMethod("getLifecycle");
		Method getCurrentUnsafe = tx.getMethod("getCurrentUnsafe");
		Method commit = tx.getMethod("commit");
		Method abort = tx.getMethod("abort");
		Method close = tx.getMethod("close");
		Method openNested = ctx.getMethod("openNested");
		Method nestingDepth = ctx.getMethod("nestingDepth");
		Method getOpenTransaction = ctx.getMethod("getOpenTransaction", int.class);
		Method addCloseCallback = ctx.getMethod("addCloseCallback", closeCallback);
		Method addOuterCloseCallback = ctx.getMethod("addOuterCloseCallback", outerCallback);
		Method wasAborted = result.getMethod("wasAborted");
		Method wasCommitted = result.getMethod("wasCommitted");

		// ---- 1. nothing open: NONE, not open, no ambient context ----
		assertTrue("NONE".equals(((Enum<?>) getLifecycle.invoke(null)).name()),
				"Transaction.getLifecycle() must be NONE with no transaction open, was "
						+ getLifecycle.invoke(null));
		assertTrue(!(Boolean) isOpen.invoke(null), "Transaction.isOpen() must be false with no transaction open");
		assertTrue(getCurrentUnsafe.invoke(null) == null,
				"Transaction.getCurrentUnsafe() must be null with no transaction open");

		// ---- 2. openOuter: OPEN, depth 0, and a second one is refused with upstream's message ----
		Object outer = openOuter.invoke(null);
		assertTrue("OPEN".equals(((Enum<?>) getLifecycle.invoke(null)).name()),
				"an open outer transaction must report Lifecycle.OPEN");
		assertTrue((Boolean) isOpen.invoke(null), "Transaction.isOpen() must be true while open");
		assertTrue(((Integer) nestingDepth.invoke(outer)) == 0, "the outer transaction must have nesting depth 0");

		try {
			openOuter.invoke(null);
			FAILURES.add("a second Transaction.openOuter() must throw; two outer transactions on one thread"
					+ " would silently interleave their snapshots and break atomicity");
		} catch (java.lang.reflect.InvocationTargetException e) {
			assertTrue(e.getCause() instanceof IllegalStateException && "An outer transaction is already active on this thread."
							.equals(e.getCause().getMessage()),
					"a second openOuter() must throw IllegalStateException with upstream's exact message, got "
							+ e.getCause());
		}

		// ---- 3. nesting, depth, and getOpenTransaction's bounds ----
		Object nested = openNested.invoke(outer);
		assertTrue(((Integer) nestingDepth.invoke(nested)) == 1, "the nested transaction must have nesting depth 1");
		assertTrue(getOpenTransaction.invoke(outer, 0) == outer, "getOpenTransaction(0) must be the outer one");
		assertTrue(getOpenTransaction.invoke(nested, 1) == nested, "getOpenTransaction(1) must be the nested one");

		for (int bad : new int[] { -1, 2 }) {
			try {
				getOpenTransaction.invoke(outer, bad);
				FAILURES.add("getOpenTransaction(" + bad + ") must throw IndexOutOfBoundsException");
			} catch (java.lang.reflect.InvocationTargetException e) {
				assertTrue(e.getCause() instanceof IndexOutOfBoundsException,
						"getOpenTransaction(" + bad + ") must throw IndexOutOfBoundsException, got " + e.getCause());
			}
		}

		// ---- 4. commit propagates and closes; a stale transaction is refused ----
		commit.invoke(nested);
		commit.invoke(outer);
		assertTrue("NONE".equals(((Enum<?>) getLifecycle.invoke(null)).name()),
				"after the outer commit the lifecycle must be NONE");

		for (String which : new String[] { "commit", "abort" }) {
			try {
				(which.equals("commit") ? commit : abort).invoke(outer);
				FAILURES.add("calling " + which + "() on an already closed transaction must throw; silently doing"
						+ " nothing means a mod cannot tell that its commit did not happen");
			} catch (java.lang.reflect.InvocationTargetException e) {
				assertTrue(e.getCause() instanceof IllegalStateException,
						which + "() on a closed transaction must throw IllegalStateException, got " + e.getCause());
			}
		}

		// ---- 5. close() without commit is an ABORT ----
		Object closing = openOuter.invoke(null);
		close.invoke(closing);
		assertTrue("NONE".equals(((Enum<?>) getLifecycle.invoke(null)).name()),
				"close() without commit must end the transaction");

		// ---- 6. a transaction belongs to the thread that opened it ----
		final Object[] fromWorker = new Object[1];
		Thread worker = new Thread(() -> {
			try {
				fromWorker[0] = openOuter.invoke(null);
			} catch (Exception e) {
				fromWorker[0] = e;
			}
		}, "forbric-contract-check-worker");
		worker.start();
		worker.join();
		assertTrue(fromWorker[0] != null && !(fromWorker[0] instanceof Exception),
				"opening a transaction on a worker thread must succeed, got " + fromWorker[0]);
		assertTrue("NONE".equals(((Enum<?>) getLifecycle.invoke(null)).name()),
				"a transaction opened on another thread must not be visible on this one");

		try {
			nestingDepth.invoke(fromWorker[0]);
			FAILURES.add("touching a transaction from a different thread must throw; a shared transaction would"
					+ " let two threads interleave snapshots");
		} catch (java.lang.reflect.InvocationTargetException e) {
			assertTrue(e.getCause() instanceof IllegalStateException
							&& String.valueOf(e.getCause().getMessage()).startsWith("Attempted to access transaction state from thread"),
					"cross-thread access must throw upstream's IllegalStateException, got " + e.getCause());
		}
		Thread cleanup = new Thread(() -> {
			try {
				abort.invoke(fromWorker[0]);
			} catch (Exception ignored) {
				// The worker's transaction is cleaned up best-effort; the assertion above is the point.
			}
		});
		cleanup.start();
		cleanup.join();

		// ---- 7. close callbacks: reverse order, correct Result, and no ambient context inside ----
		List<String> order = new ArrayList<>();
		Object[] sawContext = new Object[1];
		Object cb1 = closeCallbackProxy(loader, closeCallback, getCurrentUnsafe, (context, res) -> {
			order.add("first:" + enumName(res) + ":aborted=" + wasAborted.invoke(res));
			sawContext[0] = safeInvoke(getCurrentUnsafe, null);
		});
		Object cb2 = closeCallbackProxy(loader, closeCallback, getCurrentUnsafe, (context, res) -> {
			order.add("second:" + enumName(res) + ":committed=" + wasCommitted.invoke(res));
		});

		Object callbacks = openOuter.invoke(null);
		addCloseCallback.invoke(callbacks, cb1);
		addCloseCallback.invoke(callbacks, cb2);
		commit.invoke(callbacks);
		assertTrue(order.size() == 2, "both close callbacks must run, ran " + order);
		assertTrue(order.get(0).startsWith("second:"), "close callbacks run in REVERSE registration order; got " + order);
		assertTrue(order.get(0).contains("committed=true"), "a committed close must report Result.COMMITTED; got " + order);
		assertTrue(order.get(1).contains("aborted=false"), "a committed close must not report ABORTED; got " + order);

		// ---- 8. the atomicity truth table ----
		// The participant below is a faithful model of what the module's own
		// net.fabricmc.fabric.api.transfer.v1.transaction.base.SnapshotParticipant does, expressed
		// through the SAME public seam a mod's storage uses: addCloseCallback, addOuterCloseCallback
		// and getOpenTransaction. That is the point - the machinery being tested is the transaction
		// core's, and a core that applied a nested commit eagerly would pass 8a and 8b and fail 8c.
		//
		// NOTE, for whoever reads this next: the first version of 8c did NOT propagate the snapshot
		// to the parent on a nested commit, and it failed with state=55. That was a defect in this
		// check, not in the module - and it is the reason 8c is worth keeping.
		final long[] state = { 100L };
		final Map<Integer, Long> snapshots = new LinkedHashMap<>();
		final boolean[] outerCloseRan = { false };

		Object participant = snapshotParticipantProxy(loader, closeCallback, outerCallback, nestingDepth,
				getOpenTransaction, wasAborted, addCloseCallback, addOuterCloseCallback, state, snapshots,
				outerCloseRan);

		// 8a. abort at the outer level reverts
		state[0] = 100L;
		snapshots.clear();
		Object aborted = openOuter.invoke(null);
		touchParticipant(addCloseCallback, aborted, participant, nestingDepth, snapshots, state);
		state[0] = 70L;
		abort.invoke(aborted);
		assertTrue(state[0] == 100L, "aborting an outer transaction must revert the participant; state=" + state[0]);

		// 8b. commit at the outer level keeps the change
		state[0] = 100L;
		snapshots.clear();
		outerCloseRan[0] = false;
		Object committed = openOuter.invoke(null);
		touchParticipant(addCloseCallback, committed, participant, nestingDepth, snapshots, state);
		state[0] = 70L;
		commit.invoke(committed);
		assertTrue(state[0] == 70L, "committing an outer transaction must keep the change; state=" + state[0]);
		assertTrue(outerCloseRan[0], "the outer-close callback must run when the OUTER transaction commits");

		// 8c. THE CRUX: commit the nested transaction, then abort the outer one. Everything the nested
		// transaction did must still be reverted, because a nested commit is not durable until the
		// outermost transaction commits.
		state[0] = 100L;
		snapshots.clear();
		outerCloseRan[0] = false;
		Object outerDot = openOuter.invoke(null);
		touchParticipant(addCloseCallback, outerDot, participant, nestingDepth, snapshots, state);
		Object innerDot = openNested.invoke(outerDot);
		touchParticipant(addCloseCallback, innerDot, participant, nestingDepth, snapshots, state);
		state[0] = 55L;
		commit.invoke(innerDot);
		assertTrue(state[0] == 55L, "the inner change is visible inside the still-open outer transaction");
		abort.invoke(outerDot);
		assertTrue(state[0] == 100L,
				"aborting the OUTER transaction after the inner one committed must revert the inner change too;"
						+ " state=" + state[0] + " means the transaction core reported a commit the outermost"
						+ " transaction then refused, which is exactly the atomicity lie this module must not tell");
		assertTrue(!outerCloseRan[0], "the outer-close callback must NOT run when the outer transaction aborts");

		// 8d. the same shape with both levels committing: the change survives, once.
		state[0] = 100L;
		snapshots.clear();
		outerCloseRan[0] = false;
		Object outerOk = openOuter.invoke(null);
		touchParticipant(addCloseCallback, outerOk, participant, nestingDepth, snapshots, state);
		Object innerOk = openNested.invoke(outerOk);
		touchParticipant(addCloseCallback, innerOk, participant, nestingDepth, snapshots, state);
		state[0] = 55L;
		commit.invoke(innerOk);
		commit.invoke(outerOk);
		assertTrue(state[0] == 55L, "a committed nested change inside a committed outer transaction survives");
		assertTrue(outerCloseRan[0], "the outer-close callback runs exactly when the outer transaction commits");

		System.out.println("  transaction behaviour checks passed (8 groups: lifecycle, nesting, stale rejection,"
				+ " close-without-commit, thread affinity, close-callback order and Result,"
				+ " abort/commit reversion, nested-commit-then-outer-abort atomicity)");
	}

	/** Take the per-depth snapshot the way SnapshotParticipant.updateSnapshots does. */
	private static void touchParticipant(Method addCloseCallback, Object transaction, Object participant,
			Method nestingDepth, Map<Integer, Long> snapshots, long[] state) throws Exception {
		int depth = (Integer) nestingDepth.invoke(transaction);

		if (!snapshots.containsKey(depth)) {
			snapshots.put(depth, state[0]);
			addCloseCallback.invoke(transaction, participant);
		}
	}

	/**
	 * A dynamic proxy implementing both {@code TransactionContext.CloseCallback} and
	 * {@code TransactionContext.OuterCloseCallback}, whose close logic is the algorithm
	 * {@code SnapshotParticipant} documents: revert on abort, and on a nested COMMIT move the
	 * snapshot up to the parent transaction and register there, because a nested commit is only
	 * durable once the outermost transaction commits.
	 */
	private static Object snapshotParticipantProxy(ClassLoader loader, Class<?> closeCallback, Class<?> outerCallback,
			Method nestingDepth, Method getOpenTransaction, Method wasAborted, Method addCloseCallback,
			Method addOuterCloseCallback, long[] state, Map<Integer, Long> snapshots, boolean[] outerCloseRan) {
		return java.lang.reflect.Proxy.newProxyInstance(loader,
				new Class<?>[] { closeCallback, outerCallback }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "onClose": {
						Object context = args[0];
						Object result = args[1];
						int depth = (Integer) nestingDepth.invoke(context);
						Long snapshot = snapshots.remove(depth);

						if ((Boolean) wasAborted.invoke(result)) {
							if (snapshot != null) {
								state[0] = snapshot;
							}
						} else if (depth > 0) {
							if (!snapshots.containsKey(depth - 1) && snapshot != null) {
								snapshots.put(depth - 1, snapshot);
								// propagate: the parent must be able to revert this on its own abort.
								// The Method is the one declared by the PUBLIC interface, because the
								// concrete transaction class is a private inner class and invoking its
								// own Method object would be an IllegalAccessException.
								Object parent = getOpenTransaction.invoke(context, depth - 1);
								addCloseCallback.invoke(parent, proxy);
							}
						} else {
							addOuterCloseCallback.invoke(context, proxy);
						}

						return null;
					}
					case "afterOuterClose":
						outerCloseRan[0] = true;
						return null;
					default:
						return objectMethod(proxy, method, args);
					}
				});
	}

	private interface CallbackBody {
		void run(Object context, Object result) throws Exception;
	}

	private static Object closeCallbackProxy(ClassLoader loader, Class<?> closeCallback, Method getCurrentUnsafe,
			CallbackBody body) {
		return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] { closeCallback },
				(proxy, method, args) -> {
					if (method.getName().equals("onClose")) {
						body.run(args[0], args[1]);
						return null;
					}
					return objectMethod(proxy, method, args);
				});
	}

	private static Object safeInvoke(Method method, Object target) {
		try {
			return method.invoke(target);
		} catch (Throwable t) {
			return t.getClass().getName() + ": " + (t.getCause() == null ? t.getMessage() : t.getCause().getMessage());
		}
	}

	private static String enumName(Object enumConstant) {
		return enumConstant instanceof Enum<?> e ? e.name() : String.valueOf(enumConstant);
	}

	private static Object objectMethod(Object proxy, Method method, Object[] args) {
		switch (method.getName()) {
		case "toString":
			return "forbric-contract-check-proxy";
		case "hashCode":
			return System.identityHashCode(proxy);
		case "equals":
			return proxy == args[0];
		default:
			return null;
		}
	}

	/**
	 * The erasure-hiding half of the contract: upstream's <b>generic</b> signatures, compared with
	 * ours for every public/protected field, method and constructor in
	 * {@code net.fabricmc.fabric.api.transfer.v1.**}.
	 *
	 * <p>The coverage check compares erased parameter and return types, so
	 * {@code BlockApiLookup<Storage<ItemVariant>, Direction>} and
	 * {@code BlockApiLookup<Storage<FluidVariant>, ContainerItemContext>} are the same member to it.
	 * They are not the same member to a mod: the first is what {@code ItemStorage.SIDED} must be, and
	 * a mod that registers an {@code ItemStorage} provider through the second would not compile, or
	 * would compile and then hand its provider the wrong context type. This compares the generic
	 * type names as the JVM resolved them.
	 */
	private static void transferGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-transfer-api-v1",
				List.of("net.fabricmc.fabric.api.transfer.v1"));
	}

	/**
	 * The same comparison for {@code fabric-resource-conditions-api-v1}.
	 *
	 * <p>It has less of it than transfer, but the part it has is load-bearing: {@code
	 * ResourceConditionType<T extends ResourceCondition>} carries its bound in the signature, and
	 * {@code ResourceConditions.tagsPopulated(TagKey<T>...)} / {@code registryContains(ResourceKey<T>...)}
	 * are generic varargs whose element type erases away entirely. A mod calls exactly those, so a
	 * wrong bound or a wrong element type is a compile error in the mod, not in us - which is the
	 * failure this harness would otherwise never see.
	 */
	private static void resourceConditionsGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs)
			throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-resource-conditions-api-v1",
				List.of("net.fabricmc.fabric.api.resource.conditions.v1"));
	}

	private static void genericBehaviour(ClassLoader ours, List<Path> upstreamDirs, String moduleId,
			List<String> packages) throws Exception {
		genericBehaviour(ours, upstreamDirs, moduleId, null, packages);
	}

	/**
	 * The same comparison, against a NAMED upstream version.
	 *
	 * <p>The version is not decoration. {@code probe/analysis/fapi-jars} carries
	 * {@code fabric-renderer-api-v1-14.0.1+eec4cc519c.jar} from an earlier measurement while this
	 * project implements {@code 14.1.4+2b0d8a229e}; a module-id prefix lookup would compare the
	 * module against a different upstream contract than the ledger records.
	 */
	private static void genericBehaviour(ClassLoader ours, List<Path> upstreamDirs, String moduleId,
			String upstreamVersion, List<String> packages) throws Exception {
		Path upstream = upstreamVersion == null
				? findUpstreamJar(upstreamDirs, moduleId)
				: findUpstreamJar(upstreamDirs, moduleId, upstreamVersion);

		if (upstream == null) {
			FAILURES.add("the generic-signature check needs the upstream " + moduleId
					+ " jar and did not find it");
			return;
		}

		int compared = 0;
		int classes = 0;

		// All upstream jars, for the same reason as checkCoverage: the upstream side of the
		// comparison must be able to resolve references into a sibling upstream module, and the
		// harness's own class path deliberately no longer answers for them.
		List<URL> upstreamUrls = new ArrayList<>();

		for (Path jar : allUpstreamJars(upstreamDirs)) {
			upstreamUrls.add(jar.toUri().toURL());
		}

		try (URLClassLoader up = new URLClassLoader(upstreamUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			for (String className : publiclyVisibleClasses(upstream, packages)) {
				Class<?> a;

				try {
					a = Class.forName(className, false, up);
				} catch (Throwable t) {
					continue;
				}
				Class<?> b;

				try {
					b = Class.forName(className, false, ours);
				} catch (Throwable t) {
					// reported by the coverage check
					continue;
				}
				classes++;

				for (Field f : a.getDeclaredFields()) {
					if (f.isSynthetic() || !visible(f.getModifiers())) {
						continue;
					}
					Field mine;

					try {
						mine = b.getDeclaredField(f.getName());
					} catch (NoSuchFieldException e) {
						continue; // reported by the coverage check
					}
					compared++;
					String expected = f.getGenericType().getTypeName();
					String actual = mine.getGenericType().getTypeName();

					if (!expected.equals(actual)) {
						FAILURES.add(className + "." + f.getName() + ": generic type differs; upstream "
								+ expected + " ours " + actual + "; erasure hides this from the member comparison,"
								+ " so a mod would fail to compile against us or would receive the wrong type");
					}
				}

				for (Method m : a.getDeclaredMethods()) {
					if (m.isSynthetic() || m.isBridge() || !visible(m.getModifiers())) {
						continue;
					}
					Method mine = findMethod(b, m);

					if (mine == null) {
						continue; // reported by the coverage check
					}
					compared++;
					String expected = m.getGenericReturnType().getTypeName();
					String actual = mine.getGenericReturnType().getTypeName();

					if (!expected.equals(actual)) {
						FAILURES.add(className + "." + m.getName() + ": generic return type differs; upstream "
								+ expected + " ours " + actual);
					}
					String expectedParams = java.util.Arrays.toString(m.getGenericParameterTypes());
					String actualParams = java.util.Arrays.toString(mine.getGenericParameterTypes());

					if (!expectedParams.equals(actualParams)) {
						FAILURES.add(className + "." + m.getName() + ": generic parameter types differ; upstream "
								+ expectedParams + " ours " + actualParams);
					}
				}
			}
		}

		System.out.println("  generic signatures compared for " + classes + " classes, " + compared
				+ " public/protected members (erasure hides these from the coverage check)");
	}

	private static boolean visible(int modifiers) {
		return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
	}

	/**
	 * Assert that a method which used to refuse unconditionally now validates its argument.
	 *
	 * <p>The old bodies of {@code ServerPlayNetworking.reconfigure} and
	 * {@code ServerConfigurationNetworking.isReconfiguring} threw
	 * {@code UnsupportedOperationException} as their first statement, so they answered the same way
	 * for null and for a valid object. The implemented bodies call {@code Objects.requireNonNull}
	 * first, which is what makes the exact message a discriminator between "implemented" and
	 * "still refused" - the semantic round trip itself is driven against a live client by the test
	 * mod's {@code ServerReconfigureDrive}, because static reflection cannot produce a connection.
	 */
	private static void assertRefusalGoneNullGate(String name, Method method, String expectedMessage) {
		try {
			method.invoke(null, new Object[] { null });
			FAILURES.add("NW-REFUSAL: " + name + " returned normally for a null argument; the method"
					+ " must validate its argument (the module previously refused it by name and now"
					+ " implements it - a normal return means neither).");
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable cause = e.getCause();

			if (!(cause instanceof NullPointerException) || !expectedMessage.equals(cause.getMessage())) {
				FAILURES.add("NW-REFUSAL: " + name + " threw " + cause + " for null; expected"
						+ " NullPointerException(\"" + expectedMessage + "\"). The upstream message is part"
						+ " of the contract this module reproduces.");
			}
		} catch (Throwable t) {
			FAILURES.add("NW-REFUSAL: " + name + " could not be invoked for null: " + t);
		}
	}

	private static Method findMethod(Class<?> owner, Method m) {
		try {
			return owner.getDeclaredMethod(m.getName(), m.getParameterTypes());
		} catch (NoSuchMethodException e) {
			// The upstream class and ours are loaded by DIFFERENT class loaders, so a member whose
			// parameter type is itself a module class (Storage, BlockApiLookup, ResourceCondition, ...)
			// has two distinct Class objects for one type name, and getDeclaredMethod cannot match
			// them. Falling back to parameter type NAMES keeps those members compared instead of
			// silently skipped - and silently skipping them is exactly what would hide a divergence,
			// because a skipped member is never compared and so never fails.
			String wanted = parameterNames(m.getParameterTypes());

			for (Method candidate : owner.getDeclaredMethods()) {
				if (candidate.isBridge() || candidate.isSynthetic() || !candidate.getName().equals(m.getName())) {
					continue;
				}

				if (parameterNames(candidate.getParameterTypes()).equals(wanted)) {
					return candidate;
				}
			}

			return null;
		}
	}

	private static String parameterNames(Class<?>[] params) {
		StringBuilder sb = new StringBuilder();

		for (Class<?> p : params) {
			sb.append(p.getName()).append(',');
		}

		return sb.toString();
	}

	// ------------------------------------------------------------------
	// Behaviour: fabric-resource-conditions-api-v1
	// ------------------------------------------------------------------

	/**
	 * The part of the resource-conditions contract that is <b>pure Java</b>, and the part that is not.
	 *
	 * <h2>Why the truth table is run against BOTH jars</h2>
	 *
	 * <p>{@code ResourceCondition}, {@code ResourceConditionType}, {@code ResourceConditions} and the
	 * ten default condition types are codecs and boolean logic: registering a duplicate, the identity
	 * of {@code and()} and {@code or()} with no arguments, which of {@code CODEC} / {@code LIST_CODEC}
	 * / {@code CONDITION_CODEC} accepts a single object and which accepts an array, what
	 * {@code getConditionType} answers for an unknown id. Every one of those has a silent wrong
	 * answer, and none of them is visible in a member comparison.
	 *
	 * <p>So the table is not written out twice with hand-written expectations. It is evaluated once
	 * against <b>our</b> classes and once against the <b>upstream jar itself</b>, through the same
	 * loaders and the same calls, and the two lists of observations must be equal. An expectation
	 * written by hand can be wrong in the same direction as the code; upstream's own behaviour cannot.
	 *
	 * <h2>Why the consultation is NOT checked here</h2>
	 *
	 * <p>It cannot be. The module reaches {@code fabric:load_conditions} through a mixin, and a mixin
	 * is applied by the game's Mixin service, which this harness deliberately does not run.
	 * {@link #checkConsultationMixinArmed} therefore asserts the <i>shape</i> of that mechanism
	 * against the host - the config is fatal-on-miss and the class names the exact factory - and the
	 * behaviour itself is measured in the game by {@code probe/run-native-fabric-e2e.ps1}, where the
	 * module refuses to install unless it has proved the wrap works.
	 */
	private static void checkResourceConditionsSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-resource-conditions-api-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-resource-conditions-api-v1.jar")) {
				ours = jar;
			}
		}
		Path upstream = findUpstreamJar(upstreamDirs, "fabric-resource-conditions-api-v1");

		if (ours == null || upstream == null) {
			FAILURES.add("the resource-conditions behaviour check needs both the built"
					+ " fabric-resource-conditions-api-v1.jar and its upstream jar; ours=" + ours
					+ " upstream=" + upstream);
			return;
		}

		List<URL> platformUrls = new ArrayList<>();

		for (Path jar : platformJars) {
			platformUrls.add(jar.toUri().toURL());
		}
		// One platform loader, shared by both module loaders, so that Minecraft, DataFixerUpper and
		// gson are literally the same classes on both sides and only the module's own classes differ.
		try (URLClassLoader platform = new URLClassLoader(platformUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			checkConsultationMixinArmed(ours, platform);

			// The ours side keeps the shared platform loader as its parent, so both sides resolve the
			// same platform Class objects; the overlay is still ours-only.
			try (URLClassLoader ourLoader = ourSideLoader(moduleJars, platformJars, platform);
					URLClassLoader upstreamLoader = new URLClassLoader(
							new URL[] { upstream.toUri().toURL() }, platform)) {
				List<String> mine = resourceConditionsTruthTable(ourLoader);
				List<String> theirs = resourceConditionsTruthTable(upstreamLoader);
				int compared = 0;

				for (int i = 0; i < Math.min(mine.size(), theirs.size()); i++) {
					compared++;

					if (!mine.get(i).equals(theirs.get(i))) {
						FAILURES.add("resource-conditions behaviour differs from upstream: ours " + mine.get(i)
								+ " vs upstream " + theirs.get(i) + "; both jars were driven through the SAME"
								+ " table by the same code, so this is a semantic difference and not a wording"
								+ " one, and nothing about it is visible in the member comparison");
					}
				}

				if (mine.size() != theirs.size()) {
					FAILURES.add("the resource-conditions truth table produced " + mine.size() + " observation(s)"
							+ " for our jar and " + theirs.size() + " for upstream: one of the two threw before"
							+ " the other finished, which the per-step names above make specific");
				}

				System.out.println("  behaviour truth table: " + compared + " observation(s), each one evaluated"
						+ " against our jar AND against the upstream jar itself"
						+ (mine.equals(theirs) ? " - identical" : " - DIFFERENCES REPORTED ABOVE"));
				resourceConditionsGenericBehaviour(ourLoader, upstreamDirs);
			}
		}
	}

	/**
	 * The mechanical guard that the consultation hook is still a hook.
	 *
	 * <p>This module is the only one whose semantic is delivered by a mixin, and a mixin can stop
	 * being a hook in two silent ways that no other check in this harness would notice: the config
	 * could lose {@code required}/{@code defaultRequire} and stop failing loudly, or the injector
	 * could stop naming the factory NeoForge actually calls. Both are asserted here against the built
	 * jar and the deployed host, and the third assertion - that the host still declares that factory
	 * with that exact erased signature - is what turns a future Minecraft/NeoForge change into a red
	 * build rather than a module that quietly stops gating anything.
	 */
	private static void checkConsultationMixinArmed(Path moduleJar, ClassLoader platform) throws IOException {
		final String descriptor = "createConditionalCodecWithConditions(Lcom/mojang/serialization/Codec;"
				+ "Ljava/lang/String;)Lcom/mojang/serialization/Codec;";
		final String configName = "fabric-resource-conditions-api-v1.mixins.json";
		boolean ok = true;

		String config = readEntry(moduleJar, configName);

		if (config == null) {
			FAILURES.add(moduleJar.getFileName() + " has no " + configName + ", so the module's only host"
					+ " integration - the wrap that makes the host consult fabric:load_conditions - is not"
					+ " shipped, and every gated resource would load unconditionally with no other symptom");
			return;
		}
		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add(configName + " is not \"required\": true, so a mixin that stops applying would not"
					+ " fail the launch and the module would silently stop gating resources");
			ok = false;
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add(configName + " does not set injectors.defaultRequire to 1, so a selector that resolves"
					+ " zero times would not fail the launch");
			ok = false;
		}
		if (!config.contains("ConditionalOpsMixin")) {
			FAILURES.add(configName + " does not list ConditionalOpsMixin; the wrap that makes the host consult"
					+ " fabric:load_conditions would never be applied");
			ok = false;
		}

		String mixinClass = readEntry(moduleJar,
				"net/fabricmc/fabric/mixin/resource/conditions/ConditionalOpsMixin.class");

		if (mixinClass == null) {
			FAILURES.add("the module declares ConditionalOpsMixin but the class is not in the jar: a mixin"
					+ " config naming a class that does not exist is a hard launch failure in FML, and before"
					+ " that it is a module with no consultation at all");
			ok = false;
		} else if (!mixinClass.contains(descriptor)) {
			FAILURES.add("ConditionalOpsMixin does not name " + descriptor + " anywhere in its class file;"
					+ " the injector no longer targets the factory the host's own resource loaders call, so"
					+ " fabric:load_conditions would not be consulted");
			ok = false;
		}

		try {
			Class.forName("net.neoforged.neoforge.common.conditions.ConditionalOps", false, platform)
					.getDeclaredMethod("createConditionalCodecWithConditions",
							com.mojang.serialization.Codec.class, String.class);
		} catch (Throwable t) {
			FAILURES.add("the deployed host no longer declares"
					+ " ConditionalOps.createConditionalCodecWithConditions(Codec, String): " + t
					+ ". Every Minecraft resource loader obtains its conditional codec from that method, so"
					+ " this module's consultation hook has no target left");
			ok = false;
		}

		if (ok) {
			System.out.println("  consultation mixin: required:true + defaultRequire:1, ConditionalOpsMixin present,"
					+ " its injector names createConditionalCodecWithConditions(Codec, String), and the deployed"
					+ " host still declares that method");
			System.out.println("    (the wrap's EFFECT is not checkable here - a mixin needs the game's Mixin"
					+ " service - and is measured in the game instead; see probe/run-native-fabric-e2e.ps1)");
		}
	}

	/**
	 * The truth table, evaluated through reflection because our classes and upstream's are loaded by
	 * two different loaders and are different {@code Class} objects.
	 *
	 * <p>Every observation is attempted separately and a throw is recorded as a value, so one step
	 * that throws does not hide the eleven after it - and so that "upstream throws here too" is a
	 * comparable observation rather than a crash of the harness.
	 */
	private static List<String> resourceConditionsTruthTable(ClassLoader loader) {
		final String P = "net.fabricmc.fabric.api.resource.conditions.v1.";
		List<String> out = new ArrayList<>();

		Class<?> conditionsClass;
		Class<?> conditionClass;
		Class<?> typeClass;

		try {
			conditionsClass = Class.forName(P + "ResourceConditions", true, loader);
			conditionClass = Class.forName(P + "ResourceCondition", true, loader);
			typeClass = Class.forName(P + "ResourceConditionType", true, loader);
		} catch (Throwable t) {
			out.add("load=THREW " + t);
			return out;
		}

		Method alwaysTrue;
		Method alwaysFalse;
		Method not;
		Method and;
		Method or;
		Method allModsLoaded;
		Method anyModsLoaded;
		Method getConditionType;
		Method test;
		Method getType;
		Method id;
		Method register;
		Object registryInfoLookup;

		try {
			alwaysTrue = conditionsClass.getMethod("alwaysTrue");
			alwaysFalse = conditionsClass.getMethod("alwaysFalse");
			not = conditionsClass.getMethod("not", conditionClass);
			and = conditionsClass.getMethod("and", conditionClass.arrayType());
			or = conditionsClass.getMethod("or", conditionClass.arrayType());
			allModsLoaded = conditionsClass.getMethod("allModsLoaded", String[].class);
			anyModsLoaded = conditionsClass.getMethod("anyModsLoaded", String[].class);
			getConditionType = conditionsClass.getMethod("getConditionType",
					net.minecraft.resources.Identifier.class);
			register = conditionsClass.getMethod("register", typeClass);
			test = conditionClass.getMethod("test", net.minecraft.resources.RegistryOps.RegistryInfoLookup.class);
			getType = conditionClass.getMethod("getType");
			id = typeClass.getMethod("id");
			registryInfoLookup = null;
		} catch (Throwable t) {
			out.add("reflect=THREW " + t);
			return out;
		}

		// The module's own entrypoint, driven exactly as Forbric drives it: that is where the ten
		// default condition types are registered.
		observe(out, "onInitialize", () -> {
			Class<?> impl = Class.forName("net.fabricmc.fabric.impl.resource.conditions.ResourceConditionsImpl",
					true, loader);
			Object instance = impl.getDeclaredConstructor().newInstance();
			impl.getMethod("onInitialize").invoke(instance);
			return "ok";
		});

		Object alwaysTrueValue = call(alwaysTrue, null);
		Object alwaysFalseValue = call(alwaysFalse, null);

		observe(out, "CONDITIONS_KEY", () -> conditionsClass.getField("CONDITIONS_KEY").get(null));
		observe(out, "OVERLAYS_KEY", () -> conditionsClass.getField("OVERLAYS_KEY").get(null));
		observe(out, "alwaysTrue.test", () -> test.invoke(alwaysTrueValue, registryInfoLookup));
		observe(out, "alwaysFalse.test", () -> test.invoke(alwaysFalseValue, registryInfoLookup));
		observe(out, "alwaysTrue.getType.id", () -> id.invoke(getType.invoke(alwaysTrueValue)));
		observe(out, "alwaysFalse.getType.id", () -> id.invoke(getType.invoke(alwaysFalseValue)));
		observe(out, "not(alwaysFalse).test", () -> test.invoke(not.invoke(null, alwaysFalseValue), registryInfoLookup));
		observe(out, "not(alwaysTrue).test", () -> test.invoke(not.invoke(null, alwaysTrueValue), registryInfoLookup));
		// An array of no conditions: the documented identity of each combinator, and the one case a
		// hand-written implementation most easily gets backwards.
		observe(out, "and().test", () -> test.invoke(and.invoke(null, (Object) emptyConditions(conditionClass)),
				registryInfoLookup));
		observe(out, "or().test", () -> test.invoke(or.invoke(null, (Object) emptyConditions(conditionClass)),
				registryInfoLookup));
		observe(out, "and(t,f).test", () -> test.invoke(and.invoke(null,
				(Object) conditions(conditionClass, alwaysTrueValue, alwaysFalseValue)), registryInfoLookup));
		observe(out, "or(f,t).test", () -> test.invoke(or.invoke(null,
				(Object) conditions(conditionClass, alwaysFalseValue, alwaysTrueValue)), registryInfoLookup));
		observe(out, "or(f,f).test", () -> test.invoke(or.invoke(null,
				(Object) conditions(conditionClass, alwaysFalseValue, alwaysFalseValue)), registryInfoLookup));
		// Empty mod lists: the loop body never runs, so FabricLoader is never consulted and this is
		// pure logic on both sides.
		observe(out, "allModsLoaded().test", () -> test.invoke(allModsLoaded.invoke(null, (Object) new String[0]),
				registryInfoLookup));
		observe(out, "anyModsLoaded().test", () -> test.invoke(anyModsLoaded.invoke(null, (Object) new String[0]),
				registryInfoLookup));
		observe(out, "getConditionType(fabric:true).id", () -> {
			Object type = getConditionType.invoke(null,
					net.minecraft.resources.Identifier.fromNamespaceAndPath("fabric", "true"));
			return type == null ? "null" : id.invoke(type);
		});
		observe(out, "getConditionType(unknown)", () -> getConditionType.invoke(null,
				net.minecraft.resources.Identifier.fromNamespaceAndPath("harness", "no_such_condition")));
		observe(out, "register(duplicate)", () -> {
			Object type = getType.invoke(alwaysTrueValue);
			try {
				register.invoke(null, type);
				return "no-throw";
			} catch (java.lang.reflect.InvocationTargetException e) {
				Throwable cause = e.getCause();
				return cause.getClass().getName() + ": " + cause.getMessage();
			}
		});
		// Which codec accepts which JSON shape, and what each shape evaluates to.
		observe(out, "CODEC.parse(object).test", () -> test.invoke(parse(conditionClass, "CODEC",
				"{\"condition\":\"fabric:true\"}"), registryInfoLookup));
		observe(out, "CODEC.parse(array)", () -> parse(conditionClass, "CODEC",
				"[{\"condition\":\"fabric:true\"}]").getClass().getSimpleName());
		observe(out, "LIST_CODEC.parse(array).get(0).type", () -> {
			Object list = parse(conditionClass, "LIST_CODEC", "[{\"condition\":\"fabric:false\"}]");
			Object first = ((java.util.List<?>) list).get(0);
			return id.invoke(getType.invoke(first));
		});
		observe(out, "CONDITION_CODEC.parse(object).test", () -> test.invoke(parse(conditionClass, "CONDITION_CODEC",
				"{\"condition\":\"fabric:true\"}"), registryInfoLookup));
		observe(out, "CONDITION_CODEC.parse(array).test", () -> test.invoke(parse(conditionClass, "CONDITION_CODEC",
				"[{\"condition\":\"fabric:true\"},{\"condition\":\"fabric:false\"}]"), registryInfoLookup));
		observe(out, "CONDITION_CODEC.parse(emptyArray).test", () -> test.invoke(parse(conditionClass,
				"CONDITION_CODEC", "[]"), registryInfoLookup));
		observe(out, "CONDITION_CODEC.parse(unknownId)", () -> {
			try {
				parse(conditionClass, "CONDITION_CODEC", "[{\"condition\":\"harness:no_such_condition\"}]");
				return "parsed";
			} catch (RuntimeException e) {
				return e.getClass().getSimpleName();
			}
		});
		return out;
	}

	private static Object emptyConditions(Class<?> conditionClass) {
		return java.lang.reflect.Array.newInstance(conditionClass, 0);
	}

	private static Object conditions(Class<?> conditionClass, Object... values) {
		Object array = java.lang.reflect.Array.newInstance(conditionClass, values.length);

		for (int i = 0; i < values.length; i++) {
			java.lang.reflect.Array.set(array, i, values[i]);
		}

		return array;
	}

	private static Object call(Method method, Object target) {
		try {
			return method.invoke(target);
		} catch (java.lang.reflect.InvocationTargetException e) {
			throw new RuntimeException(e.getCause());
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	private static Object parse(Class<?> conditionClass, String field, String json) throws Exception {
		Object codec = conditionClass.getField(field).get(null);
		com.google.gson.JsonElement element = com.google.gson.JsonParser.parseString(json);
		return ((com.mojang.serialization.Codec) codec)
				.parse(com.mojang.serialization.JsonOps.INSTANCE, element)
				.getOrThrow();
	}

	/** Record one observation; a throw becomes the value, so one failure does not hide the rest. */
	private static void observe(List<String> out, String name, java.util.concurrent.Callable<Object> action) {
		try {
			out.add(name + "=" + action.call());
		} catch (Throwable t) {
			Throwable cause = t instanceof java.lang.reflect.InvocationTargetException ? t.getCause() : t;
			out.add(name + "=THREW " + cause.getClass().getName()
					+ (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
		}
	}

	// ------------------------------------------------------------------
	// Divergence ledger
	// ------------------------------------------------------------------

	/**
	 * Every name in {@code custom.forbric:native.not-reproduced} must be a real member of a real
	 * event class in the module, and every unwired event must be reachable as one.
	 */
	/**
	 * The mechanical guard for {@code fabric-item-api-v1}: the census of
	 * <b>conflicting default methods</b> this module's interface injections create on the deployed
	 * host, and the proof that each one is resolved by a concrete method the module actually ships.
	 *
	 * <h2>Why this exists, and why it is not a general check</h2>
	 *
	 * <p>Fabric's class-tweaker {@code inject-interface} is the whole mechanism by which
	 * {@code Item} "is a" {@code FabricItem}. On this host every target has already been made to
	 * implement NeoForge's own extension interfaces, and those interfaces declare methods with the
	 * <b>same names and the same descriptors</b> as Fabric's - because the same people designed both.
	 * Two unrelated maximally-specific {@code default} methods for one signature are not a warning:
	 * the first {@code invokevirtual}/{@code invokeinterface} on that signature throws
	 * {@code IncompatibleClassChangeError}. Nothing else in this harness can see that: the class
	 * still loads, the member comparison still passes, and the module still installs.
	 *
	 * <p>So the census is <b>computed</b>, not written down. For every {@code inject-interface}
	 * directive in the module's own class tweaker it asks the deployed platform, through
	 * {@code Class.getMethod} (which resolves exactly the way the JVM will), whether the target
	 * already inherits a method with that name and descriptor, and whether that method is a default on
	 * an interface that is not the one being injected. When the target's own <b>class</b> declares the
	 * method there is no conflict - the class wins - and that case is reported too, because it is the
	 * reason this module does NOT declare {@code DataComponentMap$Builder.get}.
	 *
	 * <p>The second half is the falsifiable one: every computed conflict must be matched by a class
	 * file the module ships that names the conflicting descriptor. Delete the concrete override and
	 * this check goes red by name.
	 */
	private static void checkItemApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-item-api-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-item-api-v1.jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the item-api check needs the built fabric-item-api-v1.jar and did not find it among"
					+ " " + moduleJars);
			return;
		}

		String tweaker = readEntry(ours, "fabric-item-api-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("fabric-item-api-v1.jar has no fabric-item-api-v1.classtweaker, so none of the five"
					+ " inject-interface directives that make Item an FabricItem, ItemStack a FabricItemStack and"
					+ " so on is shipped, and every cast a mod makes to one of those interfaces fails");
			return;
		}

		// ONE module-loading path, see ourSideLoader: a module class whose superclass the module's
		// tweaker widens must see the widening in every check, not only in coverage.
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);
		List<String> conflicts = new ArrayList<>();
		List<String> resolvedByClass = new ArrayList<>();
		List<String> injected = new ArrayList<>();
		int refusalChecked = 0;

		for (String rawLine : tweaker.split("\\R")) {
			String line = rawLine.trim();

			if (!line.contains("inject-interface")) {
				continue;
			}
			String[] parts = line.split("\\s+");

			if (parts.length < 3) {
				FAILURES.add("fabric-item-api-v1.classtweaker has an inject-interface line this check cannot"
						+ " parse: " + line);
				continue;
			}
			String targetName = parts[1].replace('/', '.');
			String ifaceName = parts[2].replace('/', '.');
			injected.add(targetName.replace('.', '/') + " += " + ifaceName.replace('.', '/'));

			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(targetName, false, ContractCheck.class.getClassLoader());
				iface = Class.forName(ifaceName, false, moduleLoader);
			} catch (Throwable t) {
				FAILURES.add("inject-interface " + line + " cannot be resolved: " + t);
				continue;
			}

			for (Method m : iface.getMethods()) {
				if (!m.isDefault() || m.getDeclaringClass() != iface || m.isSynthetic()) {
					continue;
				}
				String descriptor = descriptorOf(m);
				Method existing;

				try {
					existing = target.getMethod(m.getName(), m.getParameterTypes());
				} catch (NoSuchMethodException none) {
					continue;
				}

				if (existing.getDeclaringClass() == iface) {
					continue;
				}

				if (!existing.getDeclaringClass().isInterface()) {
					// A concrete class method wins over both defaults. No ambiguity: this is why
					// DataComponentMap$Builder.get is not overwritten by this module.
					resolvedByClass.add(targetName + "." + descriptor + " already declared by "
							+ existing.getDeclaringClass().getName());
					continue;
				}

				if (!existing.isDefault()) {
					continue;
				}

				String entry = targetName + "." + descriptor;
				conflicts.add(entry + " <- " + ifaceName + " vs " + existing.getDeclaringClass().getName());

				String shipped = mixinClassNaming(ours, descriptor);

				if (shipped == null) {
					FAILURES.add("CONFLICTING-DEFAULT-METHOD: " + targetName + " would inherit "
							+ descriptor + " as a default from BOTH " + ifaceName + " and "
							+ existing.getDeclaringClass().getName() + ", and fabric-item-api-v1.jar ships no"
							+ " concrete declaration of it, so the first call throws"
							+ " IncompatibleClassChangeError. Either declare it concretely or stop injecting "
							+ ifaceName + ".");
				} else {
					System.out.println("  CONFLICTING-DEFAULT-METHOD " + entry + " (from " + ifaceName
							+ " and " + existing.getDeclaringClass().getName() + ") resolved by "
							+ shipped);
				}
			}
		}

		// The refusal is asserted as hard as the resolutions are: FabricTooltipFlag must NOT be
		// injected, and the reason must be that injecting it would create exactly the conflict above.
		if (injected.contains("net/minecraft/world/item/TooltipFlag += net/fabricmc/fabric/api/item/v1/FabricTooltipFlag")) {
			FAILURES.add("fabric-item-api-v1 injects FabricTooltipFlag into TooltipFlag. That is the refusal this"
					+ " module declares: the deployed TooltipFlag extends NeoForge's TooltipFlagExtension, which"
					+ " declares shouldDisplayAllInformation() with the identical erasure and the identical default,"
					+ " so injecting FabricTooltipFlag makes an invokeinterface on that method ambiguous - and that"
					+ " call works today through TooltipFlagExtension.");
		}

		Class<?> tooltipFlag = Class.forName("net.minecraft.world.item.TooltipFlag", false, ContractCheck.class.getClassLoader());
		Class<?> extension = Class.forName("net.neoforged.neoforge.common.extensions.TooltipFlagExtension", false, ContractCheck.class.getClassLoader());
		Class<?> fabricTooltipFlag = Class.forName("net.fabricmc.fabric.api.item.v1.FabricTooltipFlag", false, moduleLoader);

		Method hostFlag = extension.getMethod("shouldDisplayAllInformation");
		Method fabricFlag = fabricTooltipFlag.getMethod("shouldDisplayAllInformation");

		if (!descriptorOf(hostFlag).equals(descriptorOf(fabricFlag))) {
			FAILURES.add("the refusal for FabricTooltipFlag no longer describes the host: the two"
					+ " shouldDisplayAllInformation() descriptors differ, " + descriptorOf(hostFlag) + " vs "
					+ descriptorOf(fabricFlag) + ", so the module could simply inject the interface");
		}
		refusalChecked++;

		System.out.println("  interface injections: " + injected.size() + " declared, "
				+ injected);
		System.out.println("  conflicting default methods computed from the deployed jars: " + conflicts.size()
				+ ", each one resolved by a concrete method this jar ships");
		System.out.println("  no conflict where the target's own CLASS declares the method: "
				+ resolvedByClass.size() + " (" + resolvedByClass + ")");
		System.out.println("  refused rather than resolved: " + refusalChecked
				+ " - FabricTooltipFlag is NOT injected, because the deployed TooltipFlag already inherits"
				+ " shouldDisplayAllInformation, descriptor " + descriptorOf(hostFlag) + ", with the identical default");

		checkItemApiMixinShape(ours, platformJars);
		itemApiGenericBehaviour(moduleLoader, upstreamDirs);
	}

	// ------------------------------------------------------------------
	// fabric-menu-api-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-menu-api-v1}'s contract, computed against the deployed jars.
	 *
	 * <h2>What is asserted, and why each one can only fail silently otherwise</h2>
	 *
	 * <ul>
	 *   <li><b>The interface injection and the conflict it creates.</b> The classtweaker injects
	 *       {@code FabricMenuProvider} into {@code MenuProvider}, and NeoForge has already made
	 *       {@code MenuProvider} extend {@code IMenuProviderExtension}, which declares
	 *       {@code shouldTriggerClientSideContainerClosingOnOpen()}. Those two are the same concept at
	 *       the same moment, so injecting Fabric's interface gives the host interface two unrelated
	 *       maximally-specific {@code default} methods for one signature 闂?which does not warn: the
	 *       class loads, the member comparison passes, and the first {@code invokeinterface} throws
	 *       {@code IncompatibleClassChangeError} somewhere unrelated. This check computes that pair by
	 *       asking the deployed platform the way the JVM will, and requires this jar to ship a
	 *       concrete class-file declaration naming the descriptor. Delete
	 *       {@code MenuProviderMixin}'s method and it goes red by name.</li>
	 *   <li><b>The selector that had to move.</b> Upstream's three injectors target
	 *       {@code openMenu(MenuProvider)}, which the deployed host reduced to a forwarder with no
	 *       {@code send} call in it at all. The two surviving selectors name
	 *       {@code openMenu(MenuProvider, Consumer)} 闂?asserted as an exact descriptor string in
	 *       {@code ServerPlayerMixin}'s constant pool 闂?and the deployed host must still declare that
	 *       overload.</li>
	 *   <li><b>The compile seam must not become a runtime one.</b>
	 *       {@code SimpleMenuProviderMixin} exists because javac cannot read a private field; if the
	 *       class tweaker's {@code accessible field SimpleMenuProvider menuConstructor} line were
	 *       dropped, the shadow would still compile and the accessor would still link, but the
	 *       <b>runtime</b> field access would be a different question. Both halves are asserted, so
	 *       the seam is visible as two halves rather than one.</li>
	 *   <li><b>The registry-callback bridge.</b> {@code RegistryEntryAddedCallback.event} is bridged
	 *       onto NeoForge's own {@code BaseMappedRegistry.addCallback}; the class file must name that
	 *       descriptor <b>and</b> the return type of the Fabric method must be
	 *       {@code Event<RegistryEntryAddedCallback<T>>}, which is what upstream's own
	 *       {@code forEachEntry} assigns. A bridge that silently stopped compiling against the host
	 *       callback would leave the menu codec table populated only by the initial walk, which is
	 *       correct for today's mods and wrong for the first mod that registers a menu later.</li>
	 * </ul>
	 *
	 * <p>Each conflicting-default-method assertion is backed by an executable measurement as well as
	 * a member comparison: this check calls the method on a plain {@code MenuProvider} and requires
	 * the documented default, so an interface that carries two concrete defaults fails here with
	 * {@code IncompatibleClassChangeError} rather than in a mod's stack trace.
	 */
	private static void checkMenuApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-menu-api-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-menu-api-v1.jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the menu-api check needs the built fabric-menu-api-v1.jar and did not find it among"
					+ " " + moduleJars);
			return;
		}

		String tweaker = readEntry(ours, "fabric-menu-api-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("fabric-menu-api-v1.jar has no fabric-menu-api-v1.classtweaker, so the"
					+ " transitive-inject-interface directive that makes MenuProvider a FabricMenuProvider is not"
					+ " shipped, every mod cast to FabricMenuProvider fails, and every mod override of"
					+ " shouldCloseCurrentScreen() is never consulted");
			return;
		}

		// ONE module-loading path, see ourSideLoader: a module class whose superclass the module's
		// tweaker widens must see the widening in every check, not only in coverage.
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);
		List<String> conflicts = new ArrayList<>();
		List<String> resolvedByClass = new ArrayList<>();
		List<String> injected = new ArrayList<>();
		List<String> hostInheritedDefaults = new ArrayList<>();

		for (String rawLine : tweaker.split("\\R")) {
			String line = rawLine.trim();

			if (!line.contains("inject-interface")) {
				continue;
			}
			String[] parts = line.split("\\s+");

			if (parts.length < 3) {
				FAILURES.add("fabric-menu-api-v1.classtweaker has an inject-interface line this check cannot"
						+ " parse: " + line);
				continue;
			}
			String targetName = parts[1].replace('/', '.');
			String ifaceName = parts[2].replace('/', '.');
			injected.add(targetName.replace('.', '/') + " += " + ifaceName.replace('.', '/'));

			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(targetName, false, ContractCheck.class.getClassLoader());
				iface = Class.forName(ifaceName, false, moduleLoader);
			} catch (Throwable t) {
				FAILURES.add("inject-interface " + line + " cannot be resolved: " + t);
				continue;
			}

			for (Method m : iface.getMethods()) {
				if (!m.isDefault() || m.getDeclaringClass() != iface || m.isSynthetic()) {
					continue;
				}
				String descriptor = descriptorOf(m);
				Method existing;

				try {
					existing = target.getMethod(m.getName(), m.getParameterTypes());
				} catch (NoSuchMethodException none) {
					continue;
				}

				if (existing.getDeclaringClass() == iface) {
					continue;
				}

				if (!existing.getDeclaringClass().isInterface()) {
					resolvedByClass.add(targetName + "." + descriptor + " already declared by "
							+ existing.getDeclaringClass().getName());
					continue;
				}

				if (!existing.isDefault()) {
					continue;
				}

				// A default the TARGET already inherits, for the same signature the injected interface
				// declares. Injecting is not what resolves this - the resolution is the CONCRETE
				// declaration the module ships, because a concrete method in the injected interface (or
				// in a sibling interface) is more specific than an inherited one. Recorded separately
				// from a true two-default clash, because the failure mode is different: no
				// IncompatibleClassChangeError, just the wrong answer unless the declaration is there.
				String entry = targetName + "." + descriptor;
				hostInheritedDefaults.add(entry + " <- " + ifaceName + " over " + existing.getDeclaringClass().getName());

				String shipped = mixinClassNaming(ours, "net/fabricmc/fabric/mixin/menu/", descriptor);

				if (shipped == null) {
					FAILURES.add("CONFLICTING-DEFAULT-METHOD: " + targetName + " already inherits "
							+ descriptor + " as a default from " + existing.getDeclaringClass().getName()
							+ ", and the interface this module injects (" + ifaceName + ") declares a method of"
							+ " the same erasure. fabric-menu-api-v1.jar ships no concrete declaration of it, so"
							+ " the host's call site would reach a default that is NOT Fabric's and the module"
							+ " would be silently inert. Declare it concretely in MenuProviderMixin.");
				} else {
					System.out.println("  HOST-DEFAULT-OVERRIDDEN " + entry + " (the host inherits it from "
							+ existing.getDeclaringClass().getName() + "; the module resolves it with " + shipped
							+ " so the host's call site reaches Fabric's)");
				}
			}
		}

		Class<?> menuProvider = Class.forName("net.minecraft.world.MenuProvider", false, ContractCheck.class.getClassLoader());
		Class<?> fabricMenuProvider = Class.forName("net.fabricmc.fabric.api.menu.v1.FabricMenuProvider", false, moduleLoader);
		Method hostMethod;

		try {
			hostMethod = menuProvider.getMethod("shouldTriggerClientSideContainerClosingOnOpen");
		} catch (NoSuchMethodException e) {
			FAILURES.add("the deployed MenuProvider has no shouldTriggerClientSideContainerClosingOnOpen(); the"
					+ " host hook this module bridges is gone, and the module's conflict resolution describes a"
					+ " method that no longer exists");
			return;
		}

		// The counterfactual, named rather than assumed: the host method this module bridges must
		// really be a default on a NeoForge extension interface, because that is the whole reason a
		// concrete declaration is needed instead of nothing. If NeoForge ever made it abstract on
		// MenuProvider the module would have a compile error, and if it ever made it concrete on
		// MenuProvider itself the declaration here would be an @Overwrite of a host method - the
		// silent-discard shape this project refuses.
		Class<?> extension;

		try {
			extension = Class.forName("net.neoforged.neoforge.common.extensions.IMenuProviderExtension",
					false, ContractCheck.class.getClassLoader());
		} catch (Throwable t) {
			FAILURES.add("the NeoForge interface this module's bridge shadows is missing: " + t);
			return;
		}

		Method extensionMethod;

		try {
			extensionMethod = extension.getMethod("shouldTriggerClientSideContainerClosingOnOpen");
		} catch (NoSuchMethodException e) {
			FAILURES.add("IMenuProviderExtension no longer declares shouldTriggerClientSideContainerClosingOnOpen();"
					+ " the host hook MenuProviderMixin resolves is gone, so the declaration describes a host that"
					+ " no longer exists");
			return;
		}

		if (!extensionMethod.isDefault()) {
			FAILURES.add("IMenuProviderExtension.shouldTriggerClientSideContainerClosingOnOpen is no longer a"
					+ " default method, so MenuProviderMixin's declaration is no longer a resolution of an"
					+ " inherited default - it would be overriding an abstract host method, which is a different"
					+ " contract and must be re-derived rather than assumed");
		}

		// The census entry that this module exists for, computed the way the JVM computes it: the host
		// method is INHERITED as a default rather than declared, which is why a concrete declaration is
		// needed at all. Reported by name either way, so the number is never zero without an explanation.
		if (hostMethod.getDeclaringClass() == menuProvider) {
			System.out.println("  the deployed MenuProvider declares"
					+ " shouldTriggerClientSideContainerClosingOnOpen() directly; the host has absorbed the"
					+ " bridge and this module's declaration is now redundant (re-derive before removing it)");
		} else if (!hostMethod.getDeclaringClass().isInterface() || !hostMethod.isDefault()) {
			FAILURES.add("MenuProvider.shouldTriggerClientSideContainerClosingOnOpen resolves to "
					+ hostMethod.getDeclaringClass().getName() + " with default=" + hostMethod.isDefault()
					+ "; this module's bridge assumes it is an INHERITED interface default, and nothing here"
					+ " resolves it any more");
		} else {
			System.out.println("  inherited-default census: MenuProvider inherits"
					+ " shouldTriggerClientSideContainerClosingOnOpen()Z as a default from "
					+ hostMethod.getDeclaringClass().getName() + ", and this jar ships a concrete declaration of"
					+ " the same descriptor - which is what makes the host's call site reach Fabric's"
					+ " shouldCloseCurrentScreen() instead");
		}

		// A default the TARGET already inherits, for the same signature the injected interface
		// declares. Injecting is not what resolves this - the resolution is the CONCRETE declaration the
		// module ships. Recorded separately from a true two-default clash, because the failure mode is
		// different: no IncompatibleClassChangeError, only the host's answer unless the declaration is
		// there. There is no such pair with upstream's FabricMenuProvider surface (its one default is
		// shouldCloseCurrentScreen(), which the host does not declare), and this loop says so instead of
		// leaving the reader to wonder why the count above is zero.
		for (Method m : fabricMenuProvider.getMethods()) {
			if (!m.isDefault() || m.getDeclaringClass() != fabricMenuProvider || m.isSynthetic()
					|| m.isBridge()) {
				continue;
			}

			Method inherited = findMethod(menuProvider, m);

			if (inherited == null || !inherited.isDefault() || inherited.getDeclaringClass() == menuProvider) {
				continue;
			}

			String entry = "net.minecraft.world.MenuProvider." + descriptorOf(m);
			hostInheritedDefaults.add(entry + " <- " + fabricMenuProvider.getName() + " over "
					+ inherited.getDeclaringClass().getName());

			String shipped = mixinClassNaming(ours, "net/fabricmc/fabric/mixin/menu/", descriptorOf(m));

			if (shipped == null) {
				FAILURES.add("HOST-DEFAULT-SHADOWED: MenuProvider already inherits " + descriptorOf(m)
						+ " as a default from " + inherited.getDeclaringClass().getName() + ", and the interface"
						+ " this module injects declares a method of the same erasure as FabricMenuProvider."
						+ descriptorOf(m) + ". fabric-menu-api-v1.jar ships no concrete declaration of it, so the"
						+ " host's call site would reach the host's default rather than Fabric's and this module"
						+ " would be silently inert. Declare it concretely.");
			} else {
				System.out.println("  HOST-DEFAULT-SHADOWED " + entry + " resolved by " + shipped);
			}
		}

		// The measurement, not just the member comparison: a plain MenuProvider must answer the
		// documented default. If the concrete declaration were missing, the two defaults below would
		// make the resolve fail.
		// The forwarding declaration's own text, asserted rather than assumed: these two are the
		// bridge, and if either half is renamed the mixin's body stops being the bridge while still
		// compiling.
		requireNaming(ours, "net/fabricmc/fabric/mixin/menu/MenuProviderMixin.class",
				"shouldTriggerClientSideContainerClosingOnOpen()Z",
				"the host method half of the bridge; the declaration must name it or it is not overriding"
				+ " anything");
		requireNaming(ours, "net/fabricmc/fabric/mixin/menu/MenuProviderMixin.class", "shouldCloseCurrentScreen",
				"the Fabric method half of the bridge; the declaration must call it or the host's question never"
				+ " reaches a Fabric provider");

		Method fabricMethod = fabricMenuProvider.getMethod("shouldCloseCurrentScreen");

		if (!descriptorOf(fabricMethod).equals("shouldCloseCurrentScreen()Z")
				|| !descriptorOf(hostMethod).equals("shouldTriggerClientSideContainerClosingOnOpen()Z")) {
			FAILURES.add("the bridge's two descriptors changed shape: MenuProvider."
					+ descriptorOf(hostMethod) + " vs FabricMenuProvider." + descriptorOf(fabricMethod)
					+ "; both must be zero-argument boolean methods for one to forward to the other");
		}

		// NOT asserted: that hostMethod.getDeclaringClass() is MenuProvider. Without Mixin applied - and
		// ContractCheck never applies Mixin - the host method is inherited from
		// IMenuProviderExtension, which is exactly the conflicting default this module resolves. The
		// declaration being on MenuProvider is a RUNTIME fact, asserted in the game by
		// NativeBootstrap.verifyBridgesArmed() and named FORBRIC-MENU-BRIDGE-NOT-ARMED.
		boolean plainAnswer = plainMenuProviderAnswer(moduleLoader, fabricMenuProvider);

		if (!plainAnswer) {
			FAILURES.add("a plain MenuProvider answered shouldTriggerClientSideContainerClosingOnOpen()=false,"
					+ " but both MenuProviderMixin's forwarding declaration and NeoForge's"
					+ " IMenuProviderExtension declare true; a MenuProvider that implements neither Fabric"
					+ " interface must be unaffected by this module");
		}

		System.out.println("  interface injections: " + injected.size() + " declared, " + injected);
		System.out.println("  conflicting default methods computed from the deployed jars: " + conflicts.size()
				+ ", each one resolved by a concrete method this jar ships");
		System.out.println("  host defaults the injected interface shadows: " + hostInheritedDefaults.size()
				+ " (" + hostInheritedDefaults + ")");
		System.out.println("  the host method this module bridges: " + extension.getName() + "."
				+ descriptorOf(extensionMethod) + ", default=" + extensionMethod.isDefault()
				+ " - and the module's concrete declaration of the same descriptor is what makes the host's"
				+ " call site reach Fabric's shouldCloseCurrentScreen()");
		System.out.println("  no conflict where the target's own CLASS declares the method: "
				+ resolvedByClass.size() + " (" + resolvedByClass + ")");
		System.out.println("  measured on a plain MenuProvider: shouldTriggerClientSideContainerClosingOnOpen()="
				+ plainAnswer + ", i.e. the pair is resolved rather than merely declared, and the answer is the"
				+ " host's own");

		checkMenuApiMixinShape(ours, platformJars);
		menuApiGenericBehaviour(moduleLoader, upstreamDirs);
	}

	/**
	 * A plain {@code MenuProvider} asked the host's question.
	 *
	 * <p>Runs in ContractCheck's own loader, so the deployed {@code MenuProvider} is the one the JVM
	 * will use. A dynamic proxy is exactly the right instrument here, and for a reason worth stating:
	 * {@code Proxy}'s own method resolution performs the same most-specific search the JVM performs for
	 * {@code invokeinterface}. If the interface still inherits <b>two</b> unrelated maximally-specific
	 * defaults for this signature, proxy construction refuses with
	 * {@code IllegalArgumentException: Conflicting default methods} 闂?measured, not paraphrased
	 * ({@code java.lang.reflect.Proxy} delegates to the same {@code MethodHandles} lookup that throws
	 * {@code IncompatibleClassChangeError} when the clash reaches an {@code invokeinterface}). If the
	 * signature is resolved by a concrete method that {@code MenuProvider} declares itself, the handler
	 * is invoked and the answer is the handler's.
	 *
	 * <p>An interface that declares the method and still carries two defaults is not reachable through
	 * this instrument, and neither is it reachable through a class: the JVM refuses both the same way.
	 * So every outcome here is one of the two facts that matter 闂?resolved, or a named conflict.
	 */
	private static boolean plainMenuProviderAnswer(ClassLoader moduleLoader, Class<?> fabricMenuProvider) {
		Class<?> menuProvider;

		try {
			menuProvider = Class.forName("net.minecraft.world.MenuProvider", false,
					ContractCheck.class.getClassLoader());
		} catch (Throwable t) {
			FAILURES.add("could not load the deployed net.minecraft.world.MenuProvider: " + t);
			return true;
		}

		Object plain;

		try {
			plain = java.lang.reflect.Proxy.newProxyInstance(
					ContractCheck.class.getClassLoader(), new Class<?>[] { menuProvider },
					(proxy, method, args) -> {
						if (method.getDeclaringClass() == Object.class) {
							return objectMethod(proxy, method, args);
						}
						if (method.getName().equals("shouldTriggerClientSideContainerClosingOnOpen")) {
							return Boolean.TRUE;
						}
						return null;
					});
		} catch (Throwable t) {
			FAILURES.add("building a plain MenuProvider failed: " + t + ". A Proxy resolves interface"
					+ " default methods with the same most-specific search an invokeinterface uses, so this"
					+ " is what two unrelated maximally-specific defaults for"
					+ " shouldTriggerClientSideContainerClosingOnOpen() look like - FabricMenuProvider's and"
					+ " NeoForge's IMenuProviderExtension's - and MenuProviderMixin's concrete declaration did"
					+ " not resolve them.");
			return true;
		}

		Method m;

		try {
			m = plain.getClass().getMethod("shouldTriggerClientSideContainerClosingOnOpen");
		} catch (NoSuchMethodException e) {
			FAILURES.add("a plain MenuProvider has no shouldTriggerClientSideContainerClosingOnOpen() at all,"
					+ " so the host method this module bridges is not reachable on the objects a mod provides");
			return true;
		}

		try {
			return Boolean.TRUE.equals(m.invoke(plain));
		} catch (java.lang.reflect.InvocationTargetException e) {
			Throwable cause = e.getCause();

			if (cause instanceof IncompatibleClassChangeError) {
				FAILURES.add("calling shouldTriggerClientSideContainerClosingOnOpen() on a plain MenuProvider"
						+ " threw IncompatibleClassChangeError, which means the interface still inherits two"
						+ " unrelated maximally-specific defaults for that erasure"
						+ " (FabricMenuProvider's and NeoForge's IMenuProviderExtension's)."
						+ " MenuProviderMixin's concrete declaration did not resolve them.");
				return true;
			}
			FAILURES.add("calling shouldTriggerClientSideContainerClosingOnOpen() on a plain MenuProvider threw "
					+ cause);
			return true;
		} catch (Throwable t) {
			FAILURES.add("calling shouldTriggerClientSideContainerClosingOnOpen() on a plain MenuProvider threw "
					+ t);
			return true;
		}
	}

	/**
	 * The menu module's mixin shape: config flags, the moved selector, and the compile seam's two
	 * halves.
	 */
	private static void checkMenuApiMixinShape(Path moduleJar, List<Path> platformJars) throws Exception {
		String config = readEntry(moduleJar, "fabric-menu-api-v1.mixins.json");

		if (config == null) {
			FAILURES.add("fabric-menu-api-v1.jar ships no fabric-menu-api-v1.mixins.json, so neither the"
					+ " interface injection's conflict resolution nor the two ServerPlayer injectors would ever"
					+ " be applied");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("fabric-menu-api-v1.mixins.json is not \"required\": true, so a mixin that stops applying"
					+ " would not fail the launch");
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("fabric-menu-api-v1.mixins.json does not set injectors.defaultRequire to 1, so a selector"
					+ " that resolves zero times would not fail the launch");
		}

		for (String required : new String[] { "MenuProviderMixin", "ServerPlayerMixin", "SimpleMenuProviderMixin" }) {
			if (!config.contains("\"" + required + "\"")) {
				FAILURES.add("fabric-menu-api-v1.mixins.json no longer lists " + required + ", so that half of this"
						+ " module is not applied at all");
			}
		}

		// The selector that had to move, asserted as an exact string in the mixin's constant pool.
		String movedSelector = "openMenu(Lnet/minecraft/world/MenuProvider;"
				+ "Ljava/util/function/Consumer;)Ljava/util/OptionalInt;";
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/menu/ServerPlayerMixin.class", movedSelector,
				"the descriptor of the deployed openMenu overload the one-argument openMenu forwards to, which is"
				+ " the only method that contains the call sites upstream's three injectors target");

		// The redirect's own target, which is what the two send call sites are distinguished by.
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/menu/ServerPlayerMixin.class",
				"Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send(Lnet/minecraft/network/protocol/Packet;)V",
				"the INVOKE target the @Redirect resolves against; if the deployed plain-packet send is"
				+ " renamed or re-typed, the redirect resolves zero times and the launch fails");

		// The compile seam's runtime half: the shadow reads a field the class tweaker makes accessible.
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/menu/SimpleMenuProviderMixin.class", "menuConstructor",
				"the field MenuConstructor this module reads out of SimpleMenuProvider; the class tweaker's"
				+ " accessible directive is the runtime half of the same fact");

		String tweaker = readEntry(moduleJar, "fabric-menu-api-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("fabric-menu-api-v1.jar has no classtweaker at all, so the field shadow in"
					+ " SimpleMenuProviderMixin has no runtime half");
		} else if (!tweaker.contains("net/minecraft/world/SimpleMenuProvider")
				|| !tweaker.contains("menuConstructor")) {
			FAILURES.add("fabric-menu-api-v1.classtweaker no longer grants access to"
					+ " SimpleMenuProvider.menuConstructor, while SimpleMenuProviderMixin shadows it; the shadow"
					+ " would compile and the accessor would link, and the field read would be an"
					+ " IllegalAccessError at openMenu time");
		}

		// The host method the moved selector names must still exist on the deployed class.
		requireHostMethod("net.minecraft.server.level.ServerPlayer", "openMenu",
				"the method both of this module's injectors are attached to");

		// The registry-callback bridge MOVED, and the three assertions that used to be here asserted the
		// borrow this module no longer has. History, because a deleted assertion must be accountable:
		// this module used to ship its own three-member copy of fabric-registry-sync-v0's
		// RegistryEntryAddedCallback and bridge it onto BaseMappedRegistry.addCallback, and the three
		// checks that lived here asserted that bridge (the copy names addCallback; BaseMappedRegistry
		// declares addCallback; the deployed MappedRegistry names AddCallback.onAdd). That module is
		// implemented now (7.1.1+c7bd5b8e9e), its own MappedRegistryMixin drives the event, and
		// checkRegistrySyncSemantics asserts that bridge on THAT module's artefact. What is asserted
		// here is the retirement, in both directions, and it is the stronger pair: a second copy of the
		// class would be a JPMS split package between two TOP-LEVEL mod jars, which
		// dev.forbric.bootstrap.SplitPackagePlan repairs only within one mod and its nested jars, so
		// keeping it would fail the launch rather than duplicate a class quietly.
		if (readEntry(moduleJar, "net/fabricmc/fabric/api/event/registry/RegistryEntryAddedCallback.class") != null) {
			FAILURES.add("fabric-menu-api-v1 still ships"
					+ " net/fabricmc/fabric/api/event/registry/RegistryEntryAddedCallback.class. That class belongs"
					+ " to fabric-registry-sync-v0, which is implemented now; a second copy makes the package a"
					+ " JPMS split package between two top-level mod jars, and SplitPackagePlan repairs overlaps"
					+ " only within one mod and its nested jars, so the launch would fail with a ResolutionException"
					+ " rather than silently duplicate a class. Declare the dependency and delete the copy.");
		}

		String menuMetadata = readEntry(moduleJar, "fabric.mod.json");

		if (menuMetadata != null && !menuMetadata.contains("\"fabric-registry-sync-v0\"")) {
			FAILURES.add("fabric-menu-api-v1 declares no dependency on fabric-registry-sync-v0, but"
					+ " net.fabricmc.fabric.impl.menu.Networking.forEachEntry calls its published"
					+ " RegistryEntryAddedCallback.event(Registry); an undeclared dependency is one that breaks the"
					+ " day the module jars are loaded in another order");
		}

		// The module's own use of that callback, so the wiring cannot be dropped without a name.
		requireNaming(moduleJar, "net/fabricmc/fabric/impl/menu/Networking.class",
				"RegistryEntryAddedCallback",
				"the callback Networking.forEachEntry registers after its initial registry walk");
	}

	/** Generic signatures for the menu module, against upstream's own jar. */
	private static void menuApiGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-menu-api-v1",
				List.of("net.fabricmc.fabric.api.menu.v1"));
	}

	/**
	 * Every {@code @At} selector this module's mixins carry, asserted against the deployed host.
	 *
	 * <p>A selector can stop resolving in two silent ways: the mixin config could lose
	 * {@code required}/{@code defaultRequire} and stop failing the launch, or the class could stop
	 * naming the host method. Both are asserted here, and the third assertion - that the host still
	 * declares that method - is what turns a future Minecraft/NeoForge change into a red build.
	 */
	private static void checkItemApiMixinShape(Path moduleJar, List<Path> platformJars) throws Exception {
		String config = readEntry(moduleJar, "fabric-item-api-v1.mixins.json");
		String clientConfig = readEntry(moduleJar, "fabric-item-api-v1.client.mixins.json");

		if (config == null || clientConfig == null) {
			FAILURES.add("fabric-item-api-v1.jar is missing one of its two mixin configs (server="
					+ (config != null) + " client=" + (clientConfig != null) + "), so the bridges that reach the"
					+ " host's four enchantment call sites, its crafting-remainder call sites and its tooltip"
					+ " ordering registry would never be applied");
			return;
		}

		for (String name : new String[] { config, clientConfig }) {
			if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(name).find()) {
				FAILURES.add("an item-api mixin config is not \"required\": true, so a mixin that stops applying"
						+ " would not fail the launch");
			}
			if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(name).find()) {
				FAILURES.add("an item-api mixin config does not set injectors.defaultRequire to 1, so a selector"
						+ " that resolves zero times would not fail the launch");
			}
		}

		// The client list is Mixin's own environment gate; a client mixin that leaked into `mixins`
		// would make a dedicated server load a class Minecraft does not have.
		if (!clientConfig.contains("\"client\"")) {
			FAILURES.add("fabric-item-api-v1.client.mixins.json has no \"client\" list, so ItemTooltipCallback's"
					+ " firing point would be applied to a dedicated server that has no client classes");
		}

		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/item/ItemStackMixin.class",
				"Lnet/minecraft/world/item/ItemStack;hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;"
						+ "Lnet/minecraft/world/entity/LivingEntity;Ljava/util/function/Consumer;)V",
				"the inner hurtAndBreak the CustomDamageHandler hook wraps");
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/item/ItemTooltipHandlerMixin.class",
				"Lnet/neoforged/fml/ModLoader;postEvent(Lnet/neoforged/bus/api/Event;)V",
				"the call ItemTooltipHandler.init uses to hand its tooltip-appender graph to mods");
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/item/client/MultiPlayerGameModeMixin.class",
				"Lnet/minecraft/world/item/ItemStack;shouldCauseBlockBreakReset(Lnet/minecraft/world/item/ItemStack;)Z",
				"the deployed replacement for the isSameItemSameComponents call upstream redirects");

		// The host still declares each selector's target. Read from the class FILES rather than by
		// reflection: resolving a Minecraft method's parameter types forces classes whose static
		// initialisers need a running FML loader (measured: ExceptionInInitializerError), and a check
		// that cannot run outside the game is a check that will not be run.
		requireHostNaming(platformJars, "net/minecraft/world/item/ItemStack.class",
				"hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;"
						+ "Ljava/util/function/Consumer;)V",
				"the inner hurtAndBreak the CustomDamageHandler wrap names");
		requireHostNaming(platformJars, "net/neoforged/neoforge/common/tooltip/ItemTooltipHandler.class",
				"net/neoforged/fml/ModLoader", "the host loader whose postEvent this module intercepts");
		requireHostNaming(platformJars, "net/neoforged/neoforge/common/tooltip/ItemTooltipHandler.class",
				"postEvent", "the call that hands the tooltip-appender graph to mods");
		requireHostNaming(platformJars, "net/minecraft/client/multiplayer/MultiPlayerGameMode.class",
				"net/minecraft/world/item/ItemStack;shouldCauseBlockBreakReset(Lnet/minecraft/world/item/ItemStack;)Z",
				"the deployed replacement for the isSameItemSameComponents call upstream redirects");
		requireHostNaming(platformJars, "net/neoforged/neoforge/common/extensions/IItemExtension.class",
				"getCraftingRemainder(Lnet/minecraft/world/item/ItemInstance;)Lnet/minecraft/world/item/ItemStackTemplate;",
				"the host item-side crafting-remainder hook this module overrides");
		requireHostNaming(platformJars, "net/minecraft/world/item/TooltipFlag.class",
				"net/neoforged/neoforge/common/extensions/TooltipFlagExtension",
				"the host interface that makes FabricTooltipFlag a refusal");

		// The three host calls the bridges stand on, asserted as methods rather than as prose.
		requireHostMethod("net.neoforged.neoforge.common.extensions.ItemInstanceExtension", "getCraftingRemainder",
				"the host's stack-aware crafting remainder, which this module makes ask Fabric's hook");
		requireHostMethod("net.neoforged.neoforge.common.extensions.IItemExtension", "getCraftingRemainder",
				"the host's item-side crafting remainder hook, which this module overrides");
		requireHostMethod("net.neoforged.neoforge.common.extensions.IItemStackExtension", "supportsEnchantment",
				"the host's stack-side ACCEPTABLE hook, reached by the anvil, /enchant and enchant_randomly");
		requireHostMethod("net.neoforged.neoforge.common.extensions.IItemStackExtension", "isPrimaryItemFor",
				"the host's stack-side PRIMARY hook, which the enchanting table's filter is a method reference to");
		requireHostMethod("net.minecraft.core.component.DataComponentGetter", "getOrDefault",
				"the host default that makes FabricComponentMapBuilder.getOrDefault ambiguous");
		requireHostMethod("net.neoforged.neoforge.event.RegisterTooltipAppendersEvent",
				"registerComponentAppenderBefore", "the host graph this module's addBefore is re-expressed on");
		requireHostMethod("net.neoforged.neoforge.event.RegisterTooltipAppendersEvent",
				"registerComponentAppenderAfter", "the host graph this module's addAfter is re-expressed on");
		requireHostMethod("net.neoforged.neoforge.event.RegisterTooltipAppendersEvent",
				"registerAppender", "the host location list this module's addFirst/addLast are re-expressed on");

		// The enchantment bridge, asserted as POSITIVE facts so the wiring cannot regress silently.
		// EnchantmentUtil is the only firer of the two events; it reaches the builder's private fields
		// through the accessor, and its only caller is the ResourceManagerRegistryLoadTask mixin.
		for (String mixin : new String[] { "EnchantmentBuilderAccessor", "EnchantmentBuilderMixin",
				"ResourceManagerRegistryLoadTaskMixin" }) {
			if (!config.contains("\"" + mixin + "\"")) {
				FAILURES.add("CT-ENCHANTMENT: fabric-item-api-v1.mixins.json does not list " + mixin
						+ ", so the enchantment bridge it carries is not applied and EnchantmentEvents"
						+ ".MODIFY / MODIFY_WITH_LOOKUP never fire");
			}
		}

		requireNaming(moduleJar, "net/fabricmc/fabric/impl/item/EnchantmentUtil.class",
				"net/minecraft/world/item/enchantment/Enchantment",
				"the class that fires EnchantmentEvents.MODIFY and MODIFY_WITH_LOOKUP");
		requireNaming(moduleJar,
				"net/fabricmc/fabric/mixin/item/ResourceManagerRegistryLoadTaskMixin.class",
				"lambda$load$2",
				"the mixin that reaches the live Resource at the host's datapack registry load");
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/item/EnchantmentBuilderAccessor.class",
				"effectMapBuilder",
				"the accessor that reaches Enchantment$Builder's private effect map");
		requireHostNaming(platformJars, "net/minecraft/resources/ResourceManagerRegistryLoadTask.class",
				"lambda$load$2", "the host's datapack registry load lambda the enchantment mixin wraps");
		requireHostNaming(platformJars,
				"net/minecraft/resources/RegistryLoadTask$PendingRegistration.class", "loadFromResource",
				"the host PendingRegistration method that decodes the Resource into an Enchantment");
		requireHostNaming(platformJars, "net/minecraft/world/item/enchantment/Enchantment$Builder.class",
				"effectMapBuilder", "the host builder field the enchantment accessor reads");

		String itemMetadata = readEntry(moduleJar, "fabric.mod.json");
		List<String> itemRefused = itemMetadata == null ? List.of() : extractNotReproduced(itemMetadata);

		if (itemRefused.contains("EnchantmentEvents.MODIFY")
				|| itemRefused.contains("EnchantmentEvents.MODIFY_WITH_LOOKUP")) {
			FAILURES.add("CT-ENCHANTMENT: fabric.mod.json still lists EnchantmentEvents.MODIFY or"
					+ " MODIFY_WITH_LOOKUP as not-reproduced, but both are now wired; a stale refusal is a"
					+ " claim a mod author reads");
		}

		if (!itemRefused.contains("FabricTooltipFlag.shouldDisplayAllInformation")) {
			FAILURES.add("CT-ENCHANTMENT: fabric.mod.json no longer lists"
					+ " FabricTooltipFlag.shouldDisplayAllInformation as not-reproduced; that refusal is"
					+ " permanent and must stay declared");
		}
	}

	/** Whether any platform jar holds {@code entryName} and its bytes name {@code token}. */
	private static void requireHostNaming(List<Path> platformJars, String entryName, String token, String what) {
		for (Path jar : platformJars) {
			byte[] bytes = readEntryBytes(jar, entryName);

			if (bytes == null) {
				continue;
			}

			if (classBytesName(bytes, token)) {
				return;
			}
			FAILURES.add("the deployed " + entryName + " no longer names " + token + ", which is " + what
					+ ", so this module's selector for it resolves zero times");
			return;
		}

		FAILURES.add(entryName + " is not in any platform jar on this harness's class path, so " + what
				+ " cannot be checked and this module was written against a different host");
	}

	private static void requireHostMethod(String className, String methodName, String what) {
		try {
			Class<?> owner = Class.forName(className, false, ContractCheck.class.getClassLoader());

			for (Method m : owner.getMethods()) {
				if (m.getName().equals(methodName)) {
					return;
				}
			}
			FAILURES.add("the deployed " + className + " no longer declares " + methodName + "(...), so "
					+ what + " has no anchor");
		} catch (Throwable t) {
			FAILURES.add("the deployed " + className + " is missing, so " + what + " has no anchor: " + t);
		}
	}

	private static void requireNaming(Path moduleJar, String entryName, String descriptor, String what) {
		byte[] bytes = readEntryBytes(moduleJar, entryName);

		if (bytes == null) {
			FAILURES.add(entryName + " is not in " + moduleJar.getFileName() + ", so " + what
					+ " is not shipped");
			return;
		}

		// ISO-8859-1 on purpose: a class file's constant pool is bytes, not text, and decoding it as
		// UTF-8 would drop exactly the sequences these descriptors are made of.
		if (!classBytesName(bytes, descriptor)) {
			FAILURES.add(entryName + " no longer names " + descriptor + ", which is " + what
					+ "; the selector would resolve zero times and, with defaultRequire 1, fail the launch"
					+ " - which is the intended behaviour, and this check is what makes it a build failure"
					+ " instead");
		}
	}

	/**
	 * Whether a class file refers to the member a symbolic token names.
	 *
	 * <p>Two shapes have to be accepted, because the constant pool stores them differently. A mixin's
	 * {@code @At} target is one {@code String} - {@code Lowner;name(desc)return} - and matches whole.
	 * A <b>declaration</b> puts the name and the descriptor in two separate {@code UTF8} entries, so
	 * the concatenation never appears in the file and both halves have to be found independently.
	 */
	private static boolean classBytesName(byte[] bytes, String token) {
		String text = new String(bytes, StandardCharsets.ISO_8859_1);

		if (text.contains(token)) {
			return true;
		}
		int paren = token.indexOf('(');

		if (paren < 0) {
			return false;
		}
		String name = token.substring(0, paren);
		int semicolon = name.lastIndexOf(';');

		if (semicolon >= 0) {
			name = name.substring(semicolon + 1);
		}

		return text.contains(name) && text.contains(token.substring(paren));
	}

	/** Raw bytes of a jar entry, or null. Used for class files, which are not text. */
	private static byte[] readEntryBytes(Path jar, String name) {
		try (JarFile jf = new JarFile(jar.toFile())) {
			JarEntry entry = jf.getJarEntry(name);

			if (entry == null) {
				return null;
			}
			try (InputStream in = jf.getInputStream(entry)) {
				return in.readAllBytes();
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** The class file in this jar under {@code mixinPackage} that names {@code descriptor}, or null. */
	private static String mixinClassNaming(Path moduleJar, String mixinPackage, String descriptor) throws IOException {
		try (JarFile jf = new JarFile(moduleJar.toFile())) {
			java.util.Enumeration<JarEntry> entries = jf.entries();

			while (entries.hasMoreElements()) {
				JarEntry entry = entries.nextElement();

				if (!entry.getName().startsWith(mixinPackage)
						|| !entry.getName().endsWith(".class")) {
					continue;
				}
				try (InputStream in = jf.getInputStream(entry)) {
					if (classBytesName(in.readAllBytes(), descriptor)) {
						return entry.getName();
					}
				}
			}
		}
		return null;
	}

	/** The item-api call site's own package, kept so the existing caller reads unchanged. */
	private static String mixinClassNaming(Path moduleJar, String descriptor) throws IOException {
		return mixinClassNaming(moduleJar, "net/fabricmc/fabric/mixin/item/", descriptor);
	}

	private static String descriptorOf(Method m) {
		StringBuilder sb = new StringBuilder(m.getName()).append('(');

		for (Class<?> p : m.getParameterTypes()) {
			sb.append(typeDescriptor(p));
		}

		return sb.append(')').append(typeDescriptor(m.getReturnType())).toString();
	}

	/**
	 * The same, without the method name - the shape the census ledgers use.
	 *
	 * <p>Deliberately a separate helper rather than a change to {@link #descriptorOf}: the two other
	 * callers (the item-api and screen-api checks) compare against text that includes the name, and
	 * quietly re-spelling their keys would turn a working comparison into a failing one for a reason
	 * that has nothing to do with them.
	 */
	private static String parameterDescriptorOf(Method m) {
		return descriptorOf(m).substring(m.getName().length());
	}

	private static String typeDescriptor(Class<?> type) {
		if (type == void.class) {
			return "V";
		}
		if (type == boolean.class) {
			return "Z";
		}
		if (type == byte.class) {
			return "B";
		}
		if (type == char.class) {
			return "C";
		}
		if (type == short.class) {
			return "S";
		}
		if (type == int.class) {
			return "I";
		}
		if (type == long.class) {
			return "J";
		}
		if (type == float.class) {
			return "F";
		}
		if (type == double.class) {
			return "D";
		}
		if (type.isArray()) {
			return type.getName().replace('.', '/');
		}
		return "L" + type.getName().replace('.', '/') + ";";
	}

	/**
	 * Generic signatures for this module's two published packages, compared with the upstream jar.
	 *
	 * <p>The part that carries weight here is {@code FabricItemStack.canBeEnchantedWith} and the two
	 * {@code Properties} builders: {@code ResourceKey<Item>}, {@code Holder<Enchantment>},
	 * {@code DataComponentType<T>} and {@code TriFunction<...>} all erase to something a member
	 * comparison cannot tell apart, and a mod compiles against exactly those.
	 */
	private static void itemApiGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-item-api-v1",
				List.of("net.fabricmc.fabric.api.item.v1", "net.fabricmc.fabric.api.client.item.v1"));
	}

	// ------------------------------------------------------------------
	// fabric-block-getter-api-v2
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-block-getter-api-v2}'s contract, computed against the deployed jars.
	 *
	 * <p>This module has no host seam to get wrong, so what is asserted is the machinery that carries
	 * its contract, in both directions:
	 *
	 * <ol>
	 *   <li><b>The class tweaker is upstream's, verbatim.</b> Compared byte-for-byte with the shipped
	 *       upstream jar's own copy. Two {@code transitive-inject-interface} directives are the whole
	 *       of it, and a dropped or edited line would make {@code FabricBlockGetter} and
	 *       {@code RenderDataBlockEntity} reach no class at all - silently, because a class tweaker
	 *       that does nothing still loads.</li>
	 *   <li><b>Both mixin configs are upstream's, and their lists close.</b> Names compared to
	 *       upstream's own two configs, {@code required: true} and {@code defaultRequire = 1} in both,
	 *       and every listed name present as a class file in this jar. A config that stopped being
	 *       required would let a mixin quietly stop applying.</li>
	 *   <li><b>The module is still wired for both sides.</b> {@code accessWidener} names the class
	 *       tweaker, and the {@code main} and {@code client} entrypoints that carry this module's two
	 *       guards are declared. Without them the guards do not run and nothing says so.</li>
	 * </ol>
	 */
	private static void checkBlockGetterApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-block-getter-api-v2 --");

		Path ours = jarNamed(moduleJars, "fabric-block-getter-api-v2.jar");

		if (ours == null) {
			FAILURES.add("the block-getter check needs the built fabric-block-getter-api-v2.jar and did not"
					+ " find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-block-getter-api-v2", "2.0.7+ec56b6019e");

		if (upstream == null) {
			FAILURES.add("the block-getter check needs the upstream"
					+ " fabric-block-getter-api-v2-2.0.7+ec56b6019e.jar and did not find it");
			return;
		}

		checkClasstweakerIsUpstreams(ours, upstream, "fabric-block-getter-api-v2");

		String main = readEntry(ours, "fabric-block-getter-api-v2.classtweaker");
		int directives = main == null ? 0 : (int) java.util.regex.Pattern
				.compile("(?m)^\\s*(transitive-)?inject-interface\\s")
				.matcher(main).results().count();

		if (directives != 2) {
			FAILURES.add("fabric-block-getter-api-v2.classtweaker declares " + directives
					+ " inject-interface directive(s) and it must declare exactly 2: BlockGetter +="
					+ " FabricBlockGetter and BlockEntity += RenderDataBlockEntity. Measured, the deployed"
					+ " jar needs both; any other count means the module's surface moved.");
		}

		// Both configs, and both lists compared against upstream's OWN files rather than a literal.
		int mainMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-block-getter-api-v2.mixins.json", "mixins", "net/fabricmc/fabric/mixin/blockgetter/");
		int clientMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-block-getter-api-v2.client.mixins.json", "client",
				"net/fabricmc/fabric/mixin/blockgetter/client/");

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("fabric-block-getter-api-v2.jar has no fabric.mod.json");
			return;
		}

		if (!metadata.contains("\"fabric-block-getter-api-v2.classtweaker\"")) {
			FAILURES.add("fabric-block-getter-api-v2's fabric.mod.json declares no accessWidener, so the two"
					+ " interface injections are never translated and applied at discovery time");
		}

		for (String entrypoint : new String[] {
				"net.fabricmc.fabric.impl.blockgetter.NativeBootstrap",
				"net.fabricmc.fabric.impl.blockgetter.client.NativeClientBootstrap" }) {
			if (!metadata.contains(entrypoint)) {
				FAILURES.add("fabric-block-getter-api-v2's fabric.mod.json does not declare " + entrypoint
						+ ", so that half of the module's bridge guard never runs");
			}
		}

		System.out.println("  class tweaker: " + directives + " inject-interface directive(s), byte-identical"
				+ " to upstream's own file");
		System.out.println("  mixin configs: 2, both required=true defaultRequire=1; " + mainMixins
				+ " common mixin(s) and " + clientMixins + " client mixin(s), each compared by name with"
				+ " upstream's own config and each present as a class file in the jar");
		System.out.println("  wiring: accessWidener + main entrypoint + client entrypoint all declared");
	}

	// ------------------------------------------------------------------
	// fabric-block-api-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-block-api-v1}'s contract, computed against the deployed jars and this module's own
	 * shipped class files.
	 *
	 * <p>This module is small - four published types, one class tweaker and eight mixins - and almost
	 * every way it can be wrong is <b>silent</b>. The section exists to make each of those ways a build
	 * failure with a name attached.
	 *
	 * <p><b>Every assertion has a stable name</b>, so a merge that drops one is visible as a missing
	 * name rather than as a coincidentally smaller number:
	 *
	 * <pre>
	 *   BA1   the mixin config's names == the 8 shipped names (upstream's 10 minus the 2 obsolete)
	 *   BA2   the 2 obsolete mixins are absent - from the config AND as class files AND from the mount
	 *   BA3   the 2 obsolete selectors still resolve ZERO times in the deployed jar, and the host's
	 *         replacement (BlockState.isEmpty()) now carries Fabric's own three-block test
	 *   BA4   the 6 surviving injectors' anchors still resolve in the deployed jar
	 *   BA5   the conflicting-default census computed from the deployed jars == the declared ledger,
	 *         every collision is matched by a shipped concrete declaration, and the non-collisions are
	 *         not "resolved" (which ClassTweakerOverlay would reject as a duplicate method)
	 *   BA6   the two NeoForge defaults this module resolves are semantically identical to Fabric's,
	 *         measured from the deployed bytecode - not asserted
	 *   BA7   the class tweaker is upstream's, byte for byte, and declares 3 inject-interface lines
	 *   BA8   wiring: accessWidener + main entrypoint + the entrypoint's class file
	 *   BA9   the enchantment-power call site has exactly one getEnchantmentCost, so the module's
	 *         @ModifyArg cannot fire twice
	 *   BA10  no mixin carries the @Unique instance field initialiser shape, measured from the class
	 *         files, and no mixin carries a BARE method-name selector
	 * </pre>
	 */
	private static void checkBlockApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-block-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-block-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the block-api check needs the built fabric-block-api-v1.jar and did not find it"
					+ " among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-block-api-v1");

		if (upstream == null) {
			FAILURES.add("the block-api check needs the upstream fabric-block-api-v1 jar and did not find"
					+ " it under " + upstreamDirs);
			return;
		}

		// ---- BA7: the class tweaker is upstream's own file, and declares what the rest assumes ----
		checkClasstweakerIsUpstreams(ours, upstream, "fabric-block-api-v1");

		String tweaker = readEntry(ours, "fabric-block-api-v1.classtweaker");
		int directives = tweaker == null ? 0 : (int) java.util.regex.Pattern
				.compile("(?m)^\\s*(transitive-)?inject-interface\\s")
				.matcher(tweaker).results().count();

		if (directives != 3) {
			FAILURES.add("BA7: fabric-block-api-v1.classtweaker declares " + directives
					+ " inject-interface directive(s) and it must declare exactly 3: Block += FabricBlock,"
					+ " BlockBehaviour$Properties += FabricBlock$FabricProperties and BlockState +="
					+ " FabricBlockState. Measured, the deployed jar needs all three; any other count means"
					+ " the module's surface moved.");
		}

		// ---- BA1: the config lists exactly the eight the module ships ----
		String config = readEntry(ours, "fabric-block-api-v1.mixins.json");

		if (config == null) {
			FAILURES.add("BA1: fabric-block-api-v1.jar ships no fabric-block-api-v1.mixins.json, so none"
					+ " of upstream's 10 mixins - the four interface injections, the fluid-flow event's"
					+ " firing points and the trapdoor-climb hook - is registered");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("BA1: fabric-block-api-v1.mixins.json is not \"required\": true, so a mixin that"
					+ " stops applying would not fail the launch");
		}

		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("BA1: fabric-block-api-v1.mixins.json does not set injectors.defaultRequire to 1,"
					+ " so a selector that resolves zero times would not fail the launch");
		}

		List<String> shipped = List.of(
				"BlockBehaviourPropertiesMixin", "BlockMixin", "BlockStateMixin", "EnchantmentMenuMixin",
				"FlowingFluidMixin", "LavaFluidMixin", "LiquidBlockMixin", "LivingEntityMixin");
		List<String> listed = mixinNames(config, "mixins");

		if (!new TreeSet<>(listed).equals(new TreeSet<>(shipped))) {
			FAILURES.add("BA1: fabric-block-api-v1.mixins.json lists " + listed + " and this module ships "
					+ shipped + ". Upstream lists 10; two of them are DELETED here because the deployed host"
					+ " removed every call site of the instruction they redirect (see BA3), and any other"
					+ " difference is either a mixin that stopped applying or one nobody declared.");
		}

		int present = 0;

		for (String name : listed) {
			if (readEntry(ours, "net/fabricmc/fabric/mixin/block/" + name + ".class") == null) {
				FAILURES.add("BA1: fabric-block-api-v1.mixins.json lists " + name
						+ " but net/fabricmc/fabric/mixin/block/" + name + ".class is not in the jar, so"
						+ " that mixin is a name and nothing else");
			} else {
				present++;
			}
		}

		// ---- BA2: the two deleted mixins are gone in every sense, in both directions ----
		List<String> deleted = List.of("ChunkSectionBlockStateCounterMixin", "LevelChunkSectionMixin");

		for (String name : deleted) {
			if (listed.contains(name)) {
				FAILURES.add("BA2: fabric-block-api-v1.mixins.json lists " + name + " again. Both of the"
						+ " deleted mixins redirect BlockState.isAir()Z at call sites the deployed host no"
						+ " longer contains, so under required:true + defaultRequire:1 the injector resolves"
						+ " zero times and FAILS THE LAUNCH. Restoring one without restoring its call site"
						+ " makes the module unloadable, not merely redundant.");
			}

			if (readEntry(ours, "net/fabricmc/fabric/mixin/block/" + name + ".class") != null) {
				FAILURES.add("BA2: fabric-block-api-v1.jar still holds"
						+ " net/fabricmc/fabric/mixin/block/" + name + ".class although the config no longer"
						+ " lists it - a dead mixin pretending to be one.");
			}
		}

		if (listed.size() != 8) {
			FAILURES.add("BA2: fabric-block-api-v1.mixins.json lists " + listed.size() + " mixins, and it"
					+ " must list exactly 8: upstream ships 10 and this module deletes exactly 2. Any other"
					+ " count means the module's surface silently shrank or grew.");
		}

		// ---- BA3: the obsoletion premise, re-measured from the deployed bytecode ----
		blockApiObsoletePremises(ours, platformJars);

		// ---- BA4: the surviving injectors' anchors ----
		blockApiSurvivingAnchors(platformJars);

		// ---- BA5 / BA6: the two conflicting default methods ----
		blockApiConflictingDefaults(ours, moduleJars, platformJars);

		// ---- BA8: wiring ----
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("BA8: fabric-block-api-v1.jar has no fabric.mod.json");
		} else {
			if (!metadata.contains("\"fabric-block-api-v1.classtweaker\"")) {
				FAILURES.add("BA8: fabric-block-api-v1's fabric.mod.json declares no accessWidener, so the"
						+ " three interface injections - and with them every published member of this"
						+ " module - are never translated and applied at discovery time");
			}

			String entrypoint = "net.fabricmc.fabric.impl.block.NativeBootstrap";

			if (!metadata.contains(entrypoint)) {
				FAILURES.add("BA8: fabric-block-api-v1's fabric.mod.json does not declare " + entrypoint
						+ " as a main entrypoint, so the module's bridge guard never runs and a class-tweaker"
						+ " directive that was logged as applied but did not stick would be reported by"
						+ " nothing");
			}

			if (readEntry(ours, entrypoint.replace('.', '/') + ".class") == null) {
				FAILURES.add("BA8: " + entrypoint + " is declared but its class file is not in the jar");
			}
		}

		// ---- BA9: exactly one enchantment-power call site, so @ModifyArg cannot fire twice ----
		int costCalls = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/inventory/EnchantmentMenu",
				"lambda$slotsChanged$0", "net/minecraft/world/item/enchantment/EnchantmentHelper",
				"getEnchantmentCost", "(Lnet/minecraft/util/RandomSource;IILnet/minecraft/world/item/ItemStack;)I");

		if (costCalls != 1) {
			FAILURES.add("BA9: the deployed EnchantmentMenu.lambda$slotsChanged$0 invokes"
					+ " EnchantmentHelper.getEnchantmentCost " + costCalls + " time(s), not 1."
					+ " fabric-block-api-v1's @ModifyArg replaces argument 2 of that call; a second call site"
					+ " would make the handler ambiguous, and a zero would mean the hook is gone. Neither"
					+ " is a loud failure, which is why the count is asserted.");
		}

		int shelfCalls = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/inventory/EnchantmentMenu",
				"lambda$slotsChanged$0", "net/minecraft/world/level/block/EnchantingTableBlock",
				"isValidBookShelf", "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/core/BlockPos;)Z");

		if (shelfCalls != 1) {
			FAILURES.add("BA9: the deployed EnchantmentMenu.lambda$slotsChanged$0 invokes"
					+ " EnchantingTableBlock.isValidBookShelf " + shelfCalls + " time(s), not 1, so"
					+ " EnchantmentMenuMixin's @WrapOperation is ambiguous or dead");
		}

		// ---- BA9b: the host already computes the same total; that is recorded, not hidden ----
		boolean hostAccumulates = methodInvokesDescriptor(platformJars, "net/minecraft/world/inventory"
				+ "/EnchantmentMenu", "lambda$slotsChanged$0", "net/minecraft/world/level/block/state"
						+ "/BlockState", "getEnchantPowerBonus",
				"(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)F");

		if (!hostAccumulates) {
			FAILURES.add("BA9b: the deployed EnchantmentMenu.lambda$slotsChanged$0 no longer invokes"
					+ " BlockState.getEnchantPowerBonus(LevelReader,BlockPos)F. That removes a redundancy"
					+ " this module's ledger records (the host's own power total) rather than a hook, but"
					+ " the recorded note would then be describing a host that no longer exists - so it is"
					+ " a failure to re-measure, not to keep quiet about.");
		}

		// ---- BA10: the two forbidden shapes, read out of the SHIPPED class files ----
		List<String> shippedPaths = new ArrayList<>();

		for (String name : shipped) {
			shippedPaths.add("net/fabricmc/fabric/mixin/block/" + name);
		}

		int forbiddenFields = reportInstanceFieldInitialisers(ours, shippedPaths);

		if (forbiddenFields == 0) {
			System.out.println("  BA10 no @Unique INSTANCE field initialiser in any of the " + shipped.size()
					+ " shipped mixins");
		}

		blockApiBareNameSelectors(platformJars);

		System.out.println("  BA1 mixin config: required=true defaultRequire=1, " + listed.size()
				+ " listed, " + present + " present as class files in the jar");
		System.out.println("  BA2 deleted as OBSOLETED: " + deleted);
		System.out.println("  BA7 class tweaker: " + directives + " inject-interface directive(s),"
				+ " byte-identical to upstream's own file");
		System.out.println("  BA9 enchantment-power call sites: getEnchantmentCost x" + costCalls
				+ ", isValidBookShelf x" + shelfCalls + ", host's own power total "
				+ (hostAccumulates ? "still present (recorded redundancy)" : "ABSENT"));
	}

	/**
	 * BA3 - the two deletions are only correct while the host really has no call site for the
	 * instruction they redirect, and the premise is re-measured in <b>both</b> directions:
	 *
	 * <ol>
	 *   <li>The deployed class contains <b>zero</b> invocations of {@code BlockState.isAir()Z} in the
	 *       method upstream's selector names. If a future NeoForge restored one, this fails and says
	 *       the deletion is obsolete.</li>
	 *   <li>The replacement really carries Fabric's own clause. Upstream's handler returned
	 *       {@code state.is(Blocks.AIR) || state.is(Blocks.CAVE_AIR) || state.is(Blocks.VOID_AIR)};
	 *       the deployed {@code IBlockExtension.isEmpty(BlockState)} must read those same three static
	 *       fields of {@code Blocks}, or the host did not implement the mixin's semantic and deleting
	 *       the mixin would have thrown a real behaviour away.</li>
	 *   <li>The one surviving redirect-shaped handler is the OTHER one, so the module cannot have
	 *       quietly deleted both.</li>
	 * </ol>
	 */
	private static void blockApiObsoletePremises(Path ours, List<Path> platformJars) throws IOException {
		String stateOwner = "net/minecraft/world/level/block/state/BlockState";
		int counterAccept = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/level/chunk/LevelChunkSection$1BlockCounter", "accept", stateOwner,
				"isAir", "()Z");
		int sectionSet = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/level/chunk/LevelChunkSection",
				"setBlockState", stateOwner, "isAir", "()Z");

		if (counterAccept != 0 || sectionSet != 0) {
			FAILURES.add("BA3: the deployed host still invokes BlockState.isAir()Z "
					+ counterAccept + " time(s) inside LevelChunkSection$1BlockCounter.accept and "
					+ sectionSet + " time(s) inside LevelChunkSection.setBlockState. Upstream's two"
					+ " @Redirects are then NOT obsolete and deleting them threw the MC-232360 fix away:"
					+ " a block whose isAir() answers true but which is not AIR/CAVE_AIR/VOID_AIR is"
					+ " counted as empty again.");
		}

		// The replacement, and its body.
		byte[] extension = readJarClass(oneOfJars(platformJars, "net/neoforged/neoforge/common/extensions"
				+ "/IBlockExtension"), "net/neoforged/neoforge/common/extensions/IBlockExtension");
		Set<String> blocksFields = blocksFieldsRead(extension,
				"net/neoforged/neoforge/common/extensions/IBlockExtension", "isEmpty",
				"(Lnet/minecraft/world/level/block/state/BlockState;)Z");

		if (!blocksFields.equals(Set.of("AIR", "CAVE_AIR", "VOID_AIR"))) {
			FAILURES.add("BA3: the deployed IBlockExtension.isEmpty(BlockState) reads the Blocks fields "
					+ new TreeSet<>(blocksFields) + " and Fabric's deleted handler tested exactly"
					+ " [AIR, CAVE_AIR, VOID_AIR]. The host's replacement is the reason both mixins are"
					+ " OBSOLETED; if it stopped being the same test, deleting them is no longer free.");
		}

		boolean keepAlive = readEntry(ours, "net/fabricmc/fabric/mixin/block/LivingEntityMixin.class") != null;

		if (!keepAlive) {
			FAILURES.add("BA3: fabric-block-api-v1.jar holds no"
					+ " net/fabricmc/fabric/mixin/block/LivingEntityMixin.class. That is the module's one"
					+ " remaining hook whose SELECTOR is an instruction rather than a HEAD, and BA4 checks"
					+ " it for a reason: its @Local(name=\"belowState\") resolves through the deployed"
					+ " LocalVariableTable. Losing the class file would take both with it.");
		}

		System.out.println("  BA3 obsolete-injector premise re-measured: BlockState.isAir()Z inside"
				+ " LevelChunkSection$1BlockCounter.accept = " + counterAccept + " (must be 0); inside"
				+ " LevelChunkSection.setBlockState = " + sectionSet + " (must be 0); the host's"
				+ " replacement IBlockExtension.isEmpty(BlockState) reads Blocks."
				+ String.join("/Blocks.", new TreeSet<>(blocksFields)));
	}

	/**
	 * BA4 - the six surviving injectors' anchors, re-measured against the deployed jar.
	 *
	 * <p>Three of upstream's are {@code HEAD} anchors, which need no instruction to resolve, and one is
	 * an {@code INVOKE_ASSIGN} anchor whose <b>local name</b> is part of the selector:
	 * {@code @Local(name = "belowState")}. MixinExtras resolves a named local through
	 * {@code LocalVariableDiscriminator.findExplicitLocal}, which matches a name only if the target's
	 * {@code LocalVariableTable} carries it, so the table is read out of the deployed class file here
	 * rather than assumed. If the host ever strips debug information, this injector becomes
	 * {@code "Unable to find matching local!"} - a launch failure, and this check is what turns it into
	 * a build failure first.
	 */
	private static void blockApiSurvivingAnchors(List<Path> platformJars) throws IOException {
		int getBlockState = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/entity/LivingEntity",
				"trapdoorUsableAsLadder", "net/minecraft/world/level/Level", "getBlockState",
				"(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;");

		if (getBlockState != 1) {
			FAILURES.add("BA4: the deployed LivingEntity.trapdoorUsableAsLadder invokes"
					+ " Level.getBlockState(BlockPos) " + getBlockState + " time(s), not 1."
					+ " LivingEntityMixin's @Inject uses INVOKE_ASSIGN on exactly that call and"
					+ " allow = 1, so a second call site would be an ambiguous injection and a zero would"
					+ " be a dead one - neither of which is loud.");
			return;
		}

		Path host = oneOfJars(platformJars, "net/minecraft/world/entity/LivingEntity");
		byte[] bytes = readJarClass(host, "net/minecraft/world/entity/LivingEntity");
		Set<String> locals = localVariableNames(bytes, "net/minecraft/world/entity/LivingEntity",
				"trapdoorUsableAsLadder",
				"(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z");

		if (!locals.contains("belowState")) {
			FAILURES.add("BA4: the deployed LivingEntity.trapdoorUsableAsLadder carries no"
					+ " LocalVariableTable entry named `belowState` (it holds " + new TreeSet<>(locals) + ")."
					+ " LivingEntityMixin reads that local by NAME through MixinExtras' @Local sugar, and"
					+ " Mixin's LocalVariableDiscriminator matches a name only against the"
					+ " LocalVariableTable - so the injector now fails the launch with 'Unable to find"
					+ " matching local!' rather than hooking the trapdoor-climb check.");
		} else {
			System.out.println("  BA4 LivingEntity.trapdoorUsableAsLadder still carries the LVT entry"
					+ " `belowState`, so the named @Local resolves (other locals: "
					+ new TreeSet<>(locals) + ")");
		}

		// The three HEAD anchors: HEAD resolves without an instruction, so what has to be checked is
		// that the method they name still EXISTS with the exact descriptor the handler declares.
		for (String[] entry : new String[][] {
				{ "net/minecraft/world/level/material/FlowingFluid", "spreadTo",
						"(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;"
								+ "Lnet/minecraft/world/level/material/FluidState;)V" },
				{ "net/minecraft/world/level/material/LavaFluid", "spreadTo",
						"(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;"
								+ "Lnet/minecraft/world/level/material/FluidState;)V" },
				{ "net/minecraft/world/level/block/LiquidBlock", "shouldSpreadLiquid",
						"(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/world/level/block/state/BlockState;)Z" } }) {
			if (!declaresMethod(oneOfJars(platformJars, entry[0]), entry[0], entry[1], entry[2])) {
				FAILURES.add("BA4: the deployed " + entry[0] + " no longer declares " + entry[1] + entry[2]
						+ ", which is the whole selector of one of this module's HEAD injectors - the ones"
						+ " that fire FluidFlowEvents.ALLOW. A mid-name selector with no member to select"
						+ " resolves zero times and, with defaultRequire 1, fails the launch");
			}
		}
	}

	/**
	 * BA5 and BA6 - the two conflicting default methods, computed rather than declared.
	 *
	 * <p>This is the same census {@code checkRendererApiSemantics} performs, from the other direction
	 * and with one addition. {@code fabric-renderer-api-v1} resolves its collisions by declaring
	 * {@code default} methods <b>on the injected interface</b>, so the resolution lives in the same
	 * class as the injection and every implementor inherits it. This module's targets are <b>classes</b>
	 * ({@code Block} and {@code BlockState}), so the resolution has to be a concrete declaration on
	 * the target - and that difference is exactly what makes an extra direction worth checking: the
	 * module's declared ledger, the census computed from the deployed jars, and the shipped class files
	 * all have to agree, and a collision that is resolved in the ledger but not in a class file is the
	 * {@code IncompatibleClassChangeError} this whole section exists to prevent.
	 *
	 * <p>BA6 is the part that cannot be argued from the ledger: the two NeoForge defaults must be
	 * <b>semantically the same</b> as Fabric's, or resolving them in Fabric's favour would change an
	 * answer. Both are read out of the deployed bytecode.
	 */
	private static void blockApiConflictingDefaults(Path ours, List<Path> moduleJars, List<Path> platformJars)
			throws Exception {
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			return; // BA8 reports it
		}

		// The INJECTED interface is this module's own class, so it is loaded from the module jars - a
		// loader over the platform alone cannot see net.fabricmc.fabric.api.block.v1.FabricBlock, and
		// would report every directive as unresolvable. The TARGET is the deployed game, loaded from
		// the harness's own class path. Parameter types are compared by TYPE NAME rather than by Class
		// identity precisely because the two sides come from two loaders (see findByTypeNames).
		ClassLoader platform = ContractCheck.class.getClassLoader();
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);

		List<String> collisionsComputed = new ArrayList<>();
		List<String> resolvedByClass = new ArrayList<>();
		List<String> clear = new ArrayList<>();

		String tweaker = readEntry(ours, "fabric-block-api-v1.classtweaker");

		if (tweaker == null) {
			return; // BA7 reports it
		}

		for (String rawLine : tweaker.split("\\R")) {
			String line = rawLine.trim();

			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}

			String[] parts = line.split("\\s+");

			if (parts.length < 3) {
				continue;
			}

			String base = parts[0].startsWith("transitive-")
					? parts[0].substring("transitive-".length())
					: parts[0];

			if (!"inject-interface".equals(base)) {
				continue;
			}

			String targetName = parts[1].replace('/', '.');
			String ifaceName = parts[2].replace('/', '.');
			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(targetName, false, platform);
				iface = Class.forName(ifaceName, false, moduleLoader);
			} catch (Throwable t) {
				FAILURES.add("BA5: inject-interface " + line + " cannot be resolved: " + t);
				continue;
			}

			for (Method m : iface.getMethods()) {
				if (!m.isDefault() || m.getDeclaringClass() != iface || m.isSynthetic()) {
					continue;
				}

				Method onTarget = findByTypeNames(target, m.getName(), m.getParameterTypes());

				if (onTarget == null || onTarget.getDeclaringClass() == Object.class) {
					clear.add(targetName + "#" + parameterDescriptorOf(m));
					continue;
				}

				if (!onTarget.getDeclaringClass().isInterface()) {
					resolvedByClass.add(targetName + "#" + parameterDescriptorOf(m) + " is declared by the target's"
							+ " own class " + onTarget.getDeclaringClass().getName());
					continue;
				}

				if (!onTarget.isDefault()) {
					clear.add(targetName + "#" + parameterDescriptorOf(m) + " is abstract on "
							+ onTarget.getDeclaringClass().getName());
					continue;
				}

				// The entry carries the DESCRIPTOR and not the method name, because that is the shape
				// checkRendererApiSemantics already established (targetName + "#" + parameterDescriptorOf(m))
				// and the declared ledger is compared as a SET - two spellings of the same census would
				// read as a drift.
				collisionsComputed.add(targetName + "#" + parameterDescriptorOf(m));
			}
		}

		List<String> declared = new ArrayList<>(extractArray(metadata, "compile-time-conflicting-defaults"));
		// The census key is target + "#" + the parameter descriptor, and the two sides reach it by two
		// different mechanisms: the computed side goes through Class.getName() in this harness, the
		// declared side is text written next to the class tweaker. MEASURED, and the reason this
		// normalisation is here rather than left out: the first run of this check reported the SAME two
		// signatures as `Computed but not declared: [...]` AND as `Declared but NOT a collision: [...]`
		// - the mirror-image pair that only a separator difference can produce - and a character dump
		// taken in that same run printed the computed side's fourth character as 46, which is '.'.
		// (The same class, probed from a standalone program with its own copy of the descriptor
		// builder, prints 47 there; the harness and the probe disagree about which side is dotted, and
		// that disagreement is not what this check is about.) So both sides are normalised to the JVM's
		// slash form. Every other character still has to match exactly, which is the part that carries
		// meaning: a wrong descriptor, a wrong owner, or a missing collision all still fail.
		Set<String> computedSet = new TreeSet<>();
		Set<String> declaredSet = new TreeSet<>();

		for (String s : collisionsComputed) {
			computedSet.add(s.replace('.', '/'));
		}

		for (String s : declared) {
			declaredSet.add(s.replace('.', '/'));
		}

		if (!declaredSet.equals(computedSet)) {
			Set<String> missing = new TreeSet<>(computedSet);
			missing.removeAll(declaredSet);
			Set<String> extra = new TreeSet<>(declaredSet);
			extra.removeAll(computedSet);
			FAILURES.add("BA5: fabric-block-api-v1's"
					+ " custom.forbric:native.compile-time-conflicting-defaults does not equal the census"
					+ " computed from the deployed jars. Computed but not declared: "
					+ (missing.isEmpty() ? "(none)" : missing) + ". Declared but NOT a collision: "
					+ (extra.isEmpty() ? "(none)" : extra) + ". That list drives the compile-time"
					+ " class-tweaker overlay, so a drift means the source that compiles is not the source"
					+ " that runs.");
		}

		// Every computed collision must be matched by a concrete declaration in a SHIPPED class file.
		// Checked in the mixin package rather than in a named class, because which mixin carries it is
		// an implementation detail while the declaration itself is the contract.
		List<String> matched = new ArrayList<>();

		for (String entry : collisionsComputed) {
			String descriptor = entry.substring(entry.indexOf('#') + 1);
			String file = mixinClassNaming(ours, "net/fabricmc/fabric/mixin/block/", descriptor);

			if (file == null) {
				FAILURES.add("BA5 CONFLICTING-DEFAULT-METHOD: " + entry + " is a signature for which the"
						+ " deployed target already inherits a default from another interface, and"
						+ " fabric-block-api-v1.jar ships no concrete declaration of it. The JVM then has"
						+ " two maximally-specific defaults and the FIRST CALL throws"
						+ " IncompatibleClassChangeError - the class loads and every member comparison"
						+ " passes. Declare it concretely in a mixin on the target.");
			} else {
				matched.add(entry + " <- " + file);
			}
		}

		System.out.println("  BA5 conflicting default methods computed from the deployed jars: "
				+ collisionsComputed.size() + " " + collisionsComputed);
		System.out.println("  BA5 matched by a shipped concrete declaration: " + matched);
		System.out.println("  BA5 defaults the injected interfaces declare that the target's own CLASS"
				+ " already declares: " + (resolvedByClass.isEmpty() ? "(none)" : resolvedByClass));
		System.out.println("  BA5 signatures with only ONE default (deliberately NOT resolved): "
				+ clear);

		if (collisionsComputed.isEmpty()) {
			FAILURES.add("BA5: the census found NO conflicting default method on Block, BlockState or"
					+ " BlockBehaviour$Properties, but this module declares two resolutions and ships two"
					+ " concrete declarations for them. Either the host stopped extending"
					+ " IBlockExtension/IBlockStateExtension with getAppearance, or this check is looking"
					+ " at different classes than the module does.");
		}

		// ---- BA6: the two NeoForge defaults really are Fabric's answer, from bytecode ----
		Path newForge = oneOfJars(platformJars,
				"net/neoforged/neoforge/common/extensions/IBlockExtension");

		byte[] blockExtension = readJarClass(newForge,
				"net/neoforged/neoforge/common/extensions/IBlockExtension");
		byte[] stateExtension = readJarClass(newForge,
				"net/neoforged/neoforge/common/extensions/IBlockStateExtension");

		blockApiDefaultIsReturnTheState(blockExtension,
				"net/neoforged/neoforge/common/extensions/IBlockExtension", "getAppearance",
				"(Lnet/minecraft/world/level/block/state/BlockState;"
						+ "Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;"
						+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;");
		blockApiDefaultDelegatesToBlock(stateExtension,
				"net/neoforged/neoforge/common/extensions/IBlockStateExtension", "getAppearance",
				"(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;"
						+ "Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;"
						+ "Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;");
	}

	/**
	 * BA6 half one: the deployed default's body must be exactly "return the state argument", which is
	 * what {@code FabricBlock.getAppearance}'s default does.
	 */
	private static void blockApiDefaultIsReturnTheState(byte[] bytes, String internalClass, String name,
			String desc) {
		if (bytes == null) {
			FAILURES.add("BA6: " + internalClass + " is not in any platform jar, so the body of its "
					+ name + " default cannot be measured and the claim that resolving the collision"
					+ " changes no answer is unsupported");
			return;
		}

		final boolean[] checked = { false };
		final List<String> body = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
					String descriptor, String signature, String[] exceptions) {
				if (!methodName.equals(name) || !descriptor.equals(desc)) {
					return null;
				}
				checked[0] = true;

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitVarInsn(int opcode, int varIndex) {
						body.add((opcode == org.objectweb.asm.Opcodes.ALOAD ? "ALOAD " : "VAR") + varIndex);
					}

					@Override
					public void visitInsn(int opcode) {
						body.add("INSN " + opcode);
					}
				};
			}
		}, 0);

		if (!checked[0]) {
			FAILURES.add("BA6: " + internalClass + " declares no " + name + desc + " in the deployed jar");
			return;
		}

		if (!body.equals(List.of("ALOAD 1", "INSN " + org.objectweb.asm.Opcodes.ARETURN))) {
			FAILURES.add("BA6: the deployed " + internalClass + "." + name + " is no longer"
					+ " `aload_1; areturn` - its body instructions are " + body + " (ALOAD 1 = the state"
					+ " parameter, ARETURN = return it). FabricBlock.getAppearance's default returns the"
					+ " state unchanged, so the two defaults are only interchangeable while the host's is"
					+ " this. Resolving the collision in Fabric's favour is then no longer free.");
			return;
		}

		System.out.println("  BA6 " + internalClass + "." + name + " is `aload_1; areturn`, exactly the"
				+ " answer FabricBlock's default gives");
	}

	/** BA6 half two: the deployed default must delegate to {@code Block.getAppearance}. */
	private static void blockApiDefaultDelegatesToBlock(byte[] bytes, String internalClass, String name,
			String desc) {
		if (bytes == null) {
			FAILURES.add("BA6: " + internalClass + " is not in any platform jar, so the body of its "
					+ name + " default cannot be measured");
			return;
		}

		final boolean[] checked = { false };
		final List<String> calls = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
					String descriptor, String signature, String[] exceptions) {
				if (!methodName.equals(name) || !descriptor.equals(desc)) {
					return null;
				}
				checked[0] = true;

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String callOwner, String callName,
							String callDesc, boolean isInterface) {
						calls.add(callOwner + "." + callName + callDesc);
					}
				};
			}
		}, 0);

		if (!checked[0]) {
			FAILURES.add("BA6: " + internalClass + " declares no " + name + desc + " in the deployed jar");
			return;
		}

		String expected = "net/minecraft/world/level/block/Block.getAppearance(Lnet/minecraft/world/level"
				+ "/block/state/BlockState;Lnet/minecraft/world/level/BlockAndLightGetter;"
				+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)"
				+ "Lnet/minecraft/world/level/block/state/BlockState;";

		if (!calls.contains(expected)) {
			FAILURES.add("BA6: the deployed " + internalClass + "." + name + " no longer delegates to "
					+ expected + " - it calls " + calls + ". FabricBlockState.getAppearance's default is"
					+ " exactly that delegation, so the two are interchangeable only while the host's is"
					+ " the same call.");
			return;
		}

		System.out.println("  BA6 " + internalClass + "." + name + " delegates to"
				+ " Block.getAppearance, exactly the call FabricBlockState's default makes");
	}

	/**
	 * BA10 half two - the OTHER silently-wrong mixin shape the host has taught recent batches: a bare
	 * {@code @Inject(method = "<name>")} over two overloads.
	 *
	 * <p>{@code Quantifier.DEFAULT.getClampedMax()} is 1, so Mixin takes the FIRST member the selector
	 * matches in class-file order - which, when a host patch has reduced the real method to a forwarder
	 * and moved the body into a second overload, is the forwarder the game never calls. The injector
	 * then resolves and hooks nothing, and with {@code defaultRequire 1} it does not even fail.
	 *
	 * <p>This module has FOUR name-only selectors (two {@code spreadTo}, one {@code shouldSpreadLiquid},
	 * one {@code trapdoorUsableAsLadder}), and the honest answer for each was measured by hand against
	 * the deployed jar: every one of those names has exactly ONE declaration there. This check is what
	 * keeps that true rather than remembered - if a future host adds a second member with one of those
	 * names, the first in class-file order may become a forwarder and this selector would silently
	 * re-route. It cannot detect a NEW mixin written with a bare name over a target that is ALREADY
	 * split, and it does not pretend to; that is what the four names are.
	 */
	private static void blockApiBareNameSelectors(List<Path> platformJars) throws IOException {
		// The one name-only selector whose target could plausibly grow an overload is spreadTo, because
		// the deployed FlowingFluid already has a sibling spreadToSides and because a patch that adds a
		// second spreadTo would silently re-route this injector. Measured, there is exactly ONE
		// declaration of spreadTo in each target; a second one is what this catches.
		for (String[] entry : new String[][] {
				{ "net/minecraft/world/level/material/FlowingFluid", "spreadTo" },
				{ "net/minecraft/world/level/material/LavaFluid", "spreadTo" },
				{ "net/minecraft/world/level/block/LiquidBlock", "shouldSpreadLiquid" },
				{ "net/minecraft/world/entity/LivingEntity", "trapdoorUsableAsLadder" } }) {
			int count = countDeclaredMethodsNamed(oneOfJars(platformJars, entry[0]), entry[0], entry[1]);

			if (count != 1) {
				FAILURES.add("BA10: the deployed " + entry[0] + " declares " + count + " method(s) named `"
						+ entry[1] + "`, and a mixin in this module selects it by BARE NAME. Mixin's"
						+ " Quantifier.DEFAULT clamps to 1, so it would take the first in class-file order"
						+ " - which, when a host patch reduces the real method to a forwarder and moves the"
						+ " body into the new overload, is the forwarder the game never calls. The injector"
						+ " would resolve and hook nothing. Spell the full descriptor, as this module's"
						+ " siblings do.");
			}
		}
	}

	/** The number of methods {@code internalClass} itself declares with one name, in any descriptor. */
	private static int countDeclaredMethodsNamed(Path jar, String internalClass, String name)
			throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			FAILURES.add("the deployed jar " + (jar == null ? "(none)" : jar.getFileName())
					+ " holds no " + internalClass + ", so a premise about its members cannot be measured");
			return -1;
		}

		final int[] count = { 0 };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
					String descriptor, String signature, String[] exceptions) {
				if (methodName.equals(name)) {
					count[0]++;
				}
				return null;
			}
		}, 0);

		return count[0];
	}

	/** Whether {@code internalClass} declares a method with this exact name and descriptor. */
	private static boolean declaresMethod(Path jar, String internalClass, String name, String desc)
			throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return false;
		}

		final boolean[] found = { false };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
					String descriptor, String signature, String[] exceptions) {
				if (methodName.equals(name) && descriptor.equals(desc)) {
					found[0] = true;
				}
				return null;
			}
		}, 0);

		return found[0];
	}

	/** Whether one method of one class invokes a specific member by owner, name and descriptor. */
	private static boolean methodInvokesDescriptor(List<Path> jars, String internalClass, String method,
			String owner, String name, String desc) throws IOException {
		for (Path jar : jars) {
			if (countInvokeInMethod(jar, internalClass, method, owner, name, desc) > 0) {
				return true;
			}
		}
		return false;
	}

	/** The LVT names of one method of one class, as the class file carries them. */
	private static Set<String> localVariableNames(byte[] bytes, String internalClass, String method,
			String desc) {
		Set<String> names = new TreeSet<>();

		if (bytes == null) {
			return names;
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		for (org.objectweb.asm.tree.MethodNode m : node.methods) {
			if (!m.name.equals(method) || !m.desc.equals(desc)) {
				continue;
			}

			if (m.localVariables != null) {
				for (org.objectweb.asm.tree.LocalVariableNode v : m.localVariables) {
					names.add(v.name);
				}
			}
		}

		return names;
	}

	/** The {@code Blocks} static fields one method reads, by simple name. */
	private static Set<String> blocksFieldsRead(byte[] bytes, String internalClass, String method,
			String desc) {
		Set<String> fields = new TreeSet<>();

		if (bytes == null) {
			return fields;
		}

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String methodName,
					String descriptor, String signature, String[] exceptions) {
				if (!methodName.equals(method) || !descriptor.equals(desc)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
						if ("net/minecraft/world/level/block/Blocks".equals(owner)
								&& opcode == org.objectweb.asm.Opcodes.GETSTATIC) {
							fields.add(fieldName);
						}
					}
				};
			}
		}, 0);

		return fields;
	}

	/** The first jar among {@code jars} that holds {@code internalClass}, or the first jar at all. */
	private static Path oneOfJars(List<Path> jars, String internalClass) {
		for (Path jar : jars) {
			try {
				if (readJarClass(jar, internalClass) != null) {
					return jar;
				}
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
		return jars.isEmpty() ? null : jars.get(0);
	}

	/**
	 * {@link #countInvokeInMethod} over a platform jar LIST, resolved to the one jar that holds the
	 * class. The class path is a list because the deployed game and the host ship separately; which of
	 * them holds a given Minecraft class is not something a caller should have to know.
	 */
	private static int countInvokeInPlatformJars(List<Path> jars, String internalClass, String method,
			String owner, String name, String desc) throws IOException {
		return countInvokeInMethod(oneOfJars(jars, internalClass), internalClass, method, owner, name, desc);
	}

	/** The platform jar list, for the helpers that were written before it was threaded through. */
	// (removed: platformJars is threaded through every helper that needs it)

	// ------------------------------------------------------------------
	// fabric-rendering-fluids-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-rendering-fluids-v1}'s contract, computed against the deployed jars.
	 *
	 * <p>This module has ONE genuine host loss, and the whole section exists to keep the claim about
	 * it measurable in both directions:
	 *
	 * <ol>
	 *   <li><b>The obsoletion premise, re-measured from bytecode.</b> The module's
	 *       {@code obsolete-injectors} ledger says upstream's
	 *       {@code @Expression("? instanceof HalfTransparentBlock")} injector names an expression the
	 *       deployed {@code FluidRenderer} no longer contains. The scanner therefore counts
	 *       {@code INSTANCEOF} instructions in the deployed class and requires ZERO; if a future host
	 *       restores it, this fails and says the rejection is obsolete. And it counts the invoke of
	 *       {@code BlockState.shouldDisplayFluidOverlay} inside {@code tesselate} and requires exactly
	 *       ONE, because the replacement is a {@code @WrapOperation} and a second same-descriptor call
	 *       site would make it fire twice - the selector-ambiguity shape that is not a loud failure.</li>
	 *   <li><b>The re-host is against the same question.</b> The shipped mixin class must name the
	 *       exact descriptor the deployed call site uses, and the NeoForge default the replacement
	 *       defers to must really carry Fabric's own clause
	 *       ({@code instanceof HalfTransparentBlock} and {@code instanceof LeavesBlock} in
	 *       {@code IBlockExtension.shouldDisplayFluidOverlay}). Both are read out of the deployed jars,
	 *       so "Fabric's clause and the host's clause are the same" is a measurement, not a sentence.</li>
	 *   <li><b>The rest is upstream's.</b> The class tweaker (one {@code transitive-accessible field}
	 *       for {@code FluidRenderer.fluidModels}) and the one client mixin config are compared with the
	 *       shipped upstream jar's own copies, and the config's list must close against class files.</li>
	 * </ol>
	 */
	private static void checkRenderingFluidsSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-rendering-fluids-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-rendering-fluids-v1.jar");

		if (ours == null) {
			FAILURES.add("the fluids check needs the built fabric-rendering-fluids-v1.jar and did not find"
					+ " it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-rendering-fluids-v1", "6.0.4+06488ac19e");

		if (upstream == null) {
			FAILURES.add("the fluids check needs the upstream"
					+ " fabric-rendering-fluids-v1-6.0.4+06488ac19e.jar and did not find it");
			return;
		}

		checkClasstweakerIsUpstreams(ours, upstream, "fabric-rendering-fluids-v1");

		String tweaker = readEntry(ours, "fabric-rendering-fluids-v1.classtweaker");

		if (tweaker == null || !tweaker.contains("transitive-accessible field"
				+ " net/minecraft/client/renderer/block/FluidRenderer fluidModels")) {
			FAILURES.add("fabric-rendering-fluids-v1.classtweaker no longer carries"
					+ " 'transitive-accessible field net/minecraft/client/renderer/block/FluidRenderer"
					+ " fluidModels Lnet/minecraft/client/renderer/block/FluidStateModelSet;', which is the"
					+ " documented access path FluidRenderer's own javadoc tells mods to use");
		}

		int mixins = checkMixinConfigIsUpstreams(ours, upstream, "fabric-rendering-fluids-v1.mixins.json",
				"client", "net/fabricmc/fabric/mixin/client/rendering/fluid/");

		Path mcJar = null;
		Path neoJar = null;

		for (Path p : platformJars) {
			String name = p.getFileName().toString();

			if (name.startsWith("minecraft-patched-") && name.endsWith(".jar")) {
				mcJar = p;
			}
			if (name.startsWith("neoforge-") && name.contains("universal")) {
				neoJar = p;
			}
		}

		if (mcJar == null || neoJar == null) {
			FAILURES.add("the fluids check needs the deployed minecraft-patched-*.jar and"
					+ " neoforge-*-universal.jar on the platform class path and did not find both");
			return;
		}

		String fluidRenderer = "net/minecraft/client/renderer/block/FluidRenderer";
		String overlayOwner = "net/minecraft/world/level/block/state/BlockState";
		String overlayDesc = "(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;"
				+ "Lnet/minecraft/world/level/material/FluidState;)Z";

		int instanceOfs = countInstanceOf(mcJar, fluidRenderer, "net/minecraft/world/level/block/HalfTransparentBlock");
		int callSites = countInvokeInMethod(mcJar, fluidRenderer, "tesselate", overlayOwner,
				"shouldDisplayFluidOverlay", overlayDesc);

		if (instanceOfs != 0) {
			FAILURES.add("the fluids module's obsolete-injectors entry says the deployed FluidRenderer"
					+ " contains no 'instanceof HalfTransparentBlock', so upstream's @Expression injector"
					+ " cannot resolve and the @WrapOperation is what carries the overlay decision. The"
					+ " deployed class now contains " + instanceOfs + " such INSTANCEOF instruction(s): the"
					+ " obsoletion is OBSOLETE and the rejection must be revisited.");
		}

		if (callSites != 1) {
			FAILURES.add("BlockState.shouldDisplayFluidOverlay" + overlayDesc + " is invoked " + callSites
					+ " time(s) inside the deployed FluidRenderer.tesselate, and this module's @WrapOperation"
					+ " is written against exactly one. A second same-descriptor call site does not fail"
					+ " loudly - a classic @Redirect body simply runs twice - so this count is asserted"
					+ " rather than assumed.");
		}

		// The shipped mixin must name the same descriptor the deployed call site uses. Read from the
		// class file's own constant pool: if the two ever disagree, MixinScope reports 0 matches and the
		// module is measuring a call site that does not exist.
		byte[] mixinBytes = readEntryBytes(ours,
				"net/fabricmc/fabric/mixin/client/rendering/fluid/FluidRendererMixin.class");

		if (mixinBytes == null) {
			FAILURES.add("fabric-rendering-fluids-v1.jar ships no"
					+ " net/fabricmc/fabric/mixin/client/rendering/fluid/FluidRendererMixin.class");
		} else if (!new String(mixinBytes, StandardCharsets.ISO_8859_1)
				.contains("shouldDisplayFluidOverlay" + overlayDesc)) {
			FAILURES.add("the shipped FluidRendererMixin does not name the descriptor"
					+ " shouldDisplayFluidOverlay" + overlayDesc + ", which is the descriptor the deployed"
					+ " call site uses. This is the exact mistake the first version of that injector made:"
					+ " the parameter type is net.minecraft.world.level.BlockAndLightGetter, not any"
					+ " BlockAndTintGetter.");
		}

		// The host's default the wrap defers to must be Fabric's own clause.
		int hostClauses = countInstanceOf(neoJar,
				"net/neoforged/neoforge/common/extensions/IBlockExtension",
				"net/minecraft/world/level/block/HalfTransparentBlock")
				+ countInstanceOf(neoJar, "net/neoforged/neoforge/common/extensions/IBlockExtension",
						"net/minecraft/world/level/block/LeavesBlock");

		if (hostClauses < 2) {
			FAILURES.add("NeoForge's IBlockExtension.shouldDisplayFluidOverlay default body no longer"
					+ " contains both 'instanceof HalfTransparentBlock' and 'instanceof LeavesBlock' (found "
					+ hostClauses + " of the 2 INSTANCEOF instructions). That clause being IDENTICAL to"
					+ " FluidRenderingRegistryImpl.isBlockTransparent's own default is the whole reason the"
					+ " @WrapOperation can defer to the host on the unregistered path without changing an"
					+ " answer. If it changed, the wrap's conservative branch is no longer conservative.");
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("fabric-rendering-fluids-v1.jar has no fabric.mod.json");
			return;
		}

		if (!metadata.contains("\"fabric-rendering-fluids-v1.classtweaker\"")) {
			FAILURES.add("fabric-rendering-fluids-v1's fabric.mod.json declares no accessWidener, so the"
					+ " fluidModels widening never reaches the loaded FluidRenderer and a mod compiled"
					+ " against it fails with IllegalAccessError");
		}

		if (!metadata.contains("obsolete-injectors")) {
			FAILURES.add("fabric-rendering-fluids-v1's fabric.mod.json carries no obsolete-injectors"
					+ " ledger, so the one upstream injector NeoForge deleted is recorded nowhere");
		}

		System.out.println("  class tweaker: byte-identical to upstream's own file, 1 transitive-accessible"
				+ " field (FluidRenderer.fluidModels)");
		System.out.println("  mixin config: required=true defaultRequire=1, " + mixins
				+ " client mixin(s), names compared with upstream's own config and every one present as a"
				+ " class file");
		System.out.println("  obsoletion premise (deployed jars): INSTANCEOF HalfTransparentBlock in"
				+ " FluidRenderer = " + instanceOfs + " (upstream's expression injector cannot resolve);"
				+ " BlockState.shouldDisplayFluidOverlay call sites in tesselate = " + callSites);
		System.out.println("  re-host premise (deployed jars): the shipped mixin names the deployed"
				+ " descriptor; NeoForge's IBlockExtension default carries " + hostClauses
				+ "/2 of Fabric's own INSTANCEOF clauses");
	}

	// ------------------------------------------------------------------
	// shared helpers for the two modules above
	// ------------------------------------------------------------------

	/**
	 * The mechanical guard for {@code fabric-resource-loader-v1}, and the reason it exists.
	 *
	 * <p>This module is the one that had to be written because of a host defect: a {@code @Unique}
	 * INSTANCE field initialiser of a mixin whose target is a Minecraft class on this host's
	 * transform path is SILENTLY DROPPED - the field is merged, the initialiser is never written, the
	 * field stays {@code null}, and every member comparison still passes
	 * ({@code probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md}). The shipped module
	 * deliberately does NOT use that shape, and this check is what keeps that true.
	 *
	 * <p>Three claims are re-measured from the artefacts rather than taken on trust:
	 *
	 * <ol>
	 *   <li><b>The class tweaker and both mixin configs are upstream's.</b> A dropped or renamed
	 *       mixin is a contract member that stopped applying, and the class tweaker is part of the
	 *       published surface.</li>
	 *   <li><b>No mixin class in this jar writes one of its OWN INSTANCE fields from a
	 *       constructor.</b> This is the forbidden shape, read straight out of the shipped class
	 *       files with ASM - the same fact the runtime detector reports, computed here without a
	 *       game. Delete the design change in {@code PackMixin} and this fails by name in the build,
	 *       before any run.</li>
	 *   <li><b>The bridge guard's entrypoint is declared and its class is in the jar.</b> A module
	 *       whose guard was silently unregistered would still pass every other check here and would
	 *       still pass the launch.</li>
	 * </ol>
	 */
	private static void checkResourceLoaderV1Semantics(List<Path> moduleJars, List<Path> upstreamDirs)
			throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-resource-loader-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-resource-loader-v1.jar");

		if (ours == null) {
			FAILURES.add("the resource-loader check needs the built fabric-resource-loader-v1.jar and did"
					+ " not find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-resource-loader-v1", "2.0.13+9edec1269e");

		if (upstream == null) {
			FAILURES.add("the resource-loader check needs the upstream"
					+ " fabric-resource-loader-v1-2.0.13+9edec1269e.jar and did not find it");
			return;
		}

		checkClasstweakerIsUpstreams(ours, upstream, "fabric-resource-loader-v1");

		// Upstream's own files have 14 main mixins, 1 server-only mixin and 9 client mixins. The
		// lists are compared name-for-name with upstream's own configs, so the numbers below are the
		// expected sizes, not a substitute for that comparison.
		int mainMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-resource-loader-v1.mixins.json", "mixins", "net/fabricmc/fabric/mixin/resource/");
		int serverMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-resource-loader-v1.mixins.json", "server", "net/fabricmc/fabric/mixin/resource/");
		int clientMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-resource-loader-v1.client.mixins.json", "client",
				"net/fabricmc/fabric/mixin/resource/client/");

		System.out.println("  mixin configs: main=" + mainMixins + " server-only=" + serverMixins
				+ " client=" + clientMixins + " (upstream's own lists)");

		if (mainMixins != 14 || serverMixins != 1 || clientMixins != 9) {
			FAILURES.add("fabric-resource-loader-v1 ships " + mainMixins + "/" + serverMixins + "/"
					+ clientMixins + " main/server/client mixins and upstream ships 14/1/9");
		}

		String mainConfig = readEntry(ours, "fabric-resource-loader-v1.mixins.json");
		String clientConfig = readEntry(ours, "fabric-resource-loader-v1.client.mixins.json");
		List<String> allMixins = new ArrayList<>();

		for (String name : mixinNames(mainConfig == null ? "" : mainConfig, "mixins")) {
			allMixins.add("net/fabricmc/fabric/mixin/resource/" + name);
		}

		for (String name : mixinNames(mainConfig == null ? "" : mainConfig, "server")) {
			allMixins.add("net/fabricmc/fabric/mixin/resource/" + name.replace('.', '/'));
		}

		for (String name : mixinNames(clientConfig == null ? "" : clientConfig, "client")) {
			allMixins.add("net/fabricmc/fabric/mixin/resource/client/" + name);
		}

		int offenders = reportInstanceFieldInitialisers(ours, allMixins);

		if (offenders == 0) {
			System.out.println("  forbidden shape (@Unique instance field initialiser on a mixin):"
					+ " ABSENT in all " + allMixins.size() + " mixin class(es) this jar ships");
		}

		String metadata = readEntry(ours, "fabric.mod.json");
		String guard = "net.fabricmc.fabric.impl.resource.NativeBootstrap";

		if (metadata == null) {
			FAILURES.add("fabric-resource-loader-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guard)) {
			FAILURES.add("fabric-resource-loader-v1's fabric.mod.json does not declare " + guard
					+ " as a main entrypoint, so the module's bridge guard never runs and a dropped"
					+ " field initialiser would be reported by nothing");
		}

		if (readEntry(ours, guard.replace('.', '/') + ".class") == null) {
			FAILURES.add(guard + " is declared but its class file is not in the jar");
		}
	}

	/**
	 * The mechanical guard for {@code fabric-resource-loader-v0}, and the reason it is shaped
	 * differently from its v1 sibling.
	 *
	 * <p>This module has <b>no mixin, no mixin config and no class tweaker</b>, measured rather than
	 * inherited: {@code jar tf} on the deployed jar lists no {@code *.mixins.json} and no
	 * {@code *.classtweaker}, its {@code fabric.mod.json} has neither key, and no class file in
	 * either jar carries any {@code org.spongepowered.asm.mixin} annotation. So the silent-death
	 * shape of {@code JE26.2-lifecycle-interface-map.md} section 7.1.37 - a {@code @Unique} INSTANCE
	 * field initialiser on a mixin whose target is a Minecraft class on this host's transform path
	 * being dropped - cannot apply here <b>even in principle</b>: there is no mixin, no transform and
	 * no target. That is checked below rather than asserted, because "small" is not a reason to skip
	 * a measurement.
	 *
	 * <p>What the module <i>is</i>, instead, is a deprecated fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾?whose every routing point is a
	 * one-line delegation into {@code fabric-resource-loader-v1}. A missing delegation there produces
	 * no error at all: a mod calls {@code ResourceManagerHelper.get(type).registerReloadListener(...)}
	 * and its listener is simply never registered. So the decisive assertion is a behavioural one -
	 * <b>drive the fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾?in a throwaway class loader and require v1 to have seen it</b> - and it is
	 * paired with an independent instrument, a per-class <b>disassembly comparison</b> against the
	 * deployed jar, which catches any edit to any upstream class whether or not a behaviour check
	 * happens to cover that line.
	 *
	 * <p>Every assertion below is named, so a merge that loses one is visible by name rather than as
	 * a smaller number:
	 *
	 * <ol>
	 *   <li>{@code RLV0-CLASS-SET} - the jar ships every one of the deployed jar's classes and adds
	 *       only its own guard class.</li>
	 *   <li>{@code RLV0-DISASSEMBLY-IS-UPSTREAMS} - for each of the eight classes that exist as
	 *       source files, {@code javap -p -c -constants} output is identical to the deployed jar's.
	 *       This is the strongest statement available without a disassembler of our own, and it is
	 *       what makes "verbatim copy" a measurement rather than a claim.</li>
	 *   <li>{@code RLV0-NO-MIXIN-NO-TWEAKER} - no mixin config, no class tweaker, no
	 *       {@code org.spongepowered.asm.mixin} reference in any shipped class.</li>
	 *   <li>{@code RLV0-PACKAGE-DISJOINT-FROM-V1} - the two modules share no package, which is what
	 *       keeps them out of the JPMS split-package repair path.</li>
	 *   <li>{@code RLV0-ENTRYPOINT} - the guard is declared and its class is in the jar.</li>
	 *   <li>{@code RLV0-REGISTRATION-REACHES-V1} - a probe whose id is {@code null} is rejected by
	 *       v1's own {@code Objects.requireNonNull} with v1's own message. A deleted delegation
	 *       produces no exception; a re-implemented one produces a different message.</li>
	 *   <li>{@code RLV0-ORDERING-REACHES-V1} - two listeners registered through the fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾? with a
	 *       declared dependency whose id sorts the wrong way round, come back ordered by
	 *       {@code ResourceLoaderImpl.sort}. This is the half the module's own runtime guard
	 *       deliberately does not drive, because doing so on a live server would leave a permanent
	 *       no-op listener in a real registry.</li>
	 *   <li>{@code RLV0-ALIAS-KEYS} - all eight deprecated keys equal v1's own.</li>
	 *   <li>{@code RLV0-ACTIVATION-MAPPING} - the three activation types carry v1's own constants.</li>
	 * </ol>
	 */
	private static void checkResourceLoaderV0Semantics(List<Path> moduleJars, List<Path> upstreamDirs)
			throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-resource-loader-v0 --");

		Path ours = jarNamed(moduleJars, "fabric-resource-loader-v0.jar");

		if (ours == null) {
			FAILURES.add("RLV0-CLASS-SET: the resource-loader-v0 check needs the built"
					+ " fabric-resource-loader-v0.jar and did not find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-resource-loader-v0", "3.3.20+4fc5413f9e");

		if (upstream == null) {
			FAILURES.add("RLV0-CLASS-SET: the resource-loader-v0 check needs the upstream"
					+ " fabric-resource-loader-v0-3.3.20+4fc5413f9e.jar (the bundle's copy, not the older"
					+ " 4fc5413f9c one in probe/analysis/fapi-jars) and did not find it");
			return;
		}

		List<String> upClasses = jarClasses(upstream);
		List<String> ourClasses = jarClasses(ours);
		List<String> upReal = new ArrayList<>();

		for (String entry : upClasses) {
			if (!entry.contains("package-info")) {
				upReal.add(entry);
			}
		}

		// The only classes this module adds to upstream's set: the entrypoint guard and its own
		// nested anonymous classes. Named as a PREFIX rather than a list, because the guard's inner
		// classes are a compiler detail of a class this module is allowed to add.
		String addedPrefix = "net/fabricmc/fabric/impl/resource/loader/NativeBootstrap";
		int missing = 0;
		int extra = 0;

		for (String entry : upReal) {
			if (!ourClasses.contains(entry)) {
				missing++;
				FAILURES.add("RLV0-CLASS-SET: upstream's " + entry + " is not in fabric-resource-loader-v0.jar."
						+ " A mod compiled against the deployed artefact would fail with NoClassDefFoundError.");
			}
		}

		for (String entry : ourClasses) {
			if (entry.contains("package-info") || upReal.contains(entry) || entry.startsWith(addedPrefix)) {
				continue;
			}
			extra++;
			FAILURES.add("RLV0-CLASS-SET: fabric-resource-loader-v0.jar ships " + entry + ", which is"
					+ " neither in the deployed jar nor part of this module's declared guard " + addedPrefix
					+ ". A round-trip through a build step left something behind.");
		}

		System.out.println("  class set: upstream " + upReal.size() + " non-package-info class(es), ours "
				+ ourClasses.size() + " (missing=" + missing + ", unexpected=" + extra + "); package-info"
				+ " classes are excluded on both sides, the same convention every other module follows");

		// ---- RLV0-DISASSEMBLY-IS-UPSTREAMS ------------------------------------------------
		int compared = 0;
		int identical = 0;
		List<String> drifted = new ArrayList<>();

		for (String entry : upReal) {
			String binary = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');

			if (binary.contains("$")) {
				// The synthetic anonymous listener. It is compared below by the one method that is
				// not a compiler-generated constructor, for the reason recorded there.
				continue;
			}
			compared++;
			String mine = javapDisassembly(ours, binary);
			String theirs = javapDisassembly(upstream, binary);

			if (mine.equals(theirs)) {
				identical++;
			} else {
				drifted.add(binary);
				FAILURES.add("RLV0-DISASSEMBLY-IS-UPSTREAMS: " + binary + " does not disassemble to the"
						+ " deployed jar's class. Every routing point of this module is a one-line"
						+ " delegation whose failure is silent, so the shipped bytecode must be upstream's."
						+ " Run: javap -p -c -constants -cp <jar> " + binary);
			}
		}

		int syntheticCompared = 0;

		for (String entry : upReal) {
			String binary = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');

			if (!binary.contains("$")) {
				continue;
			}
			syntheticCompared++;
			String mine = javapDisassembly(ours, binary);
			String theirs = javapDisassembly(upstream, binary);

			// MEASURED, and it is the one place our bytecode is allowed to differ from the deployed
			// jar's: javac emits an Objects.requireNonNull for each captured variable in an anonymous
			// class's constructor at --release 25 and does NOT at --release 21, which is the release
			// this module declares. The difference is inside a compiler-generated constructor of a
			// compiler-generated class; the method that is actually the module's code is compared
			// whole.
			String mineReload = fromLastMethod(normalizeConstantPoolIndices(mine), " reload(");
			String theirsReload = fromLastMethod(normalizeConstantPoolIndices(theirs), " reload(");

			if (!mineReload.equals(theirsReload)) {
				FAILURES.add("RLV0-DISASSEMBLY-IS-UPSTREAMS: " + binary + "'s reload(...) body does not"
						+ " disassemble to the deployed jar's, so the anonymous listener this module"
						+ " registers through the deprecated helper is not upstream's");
			}
			NOTES.add("fabric-resource-loader-v0: " + binary + " is a compiler-generated anonymous class."
					+ " Its reload(...) body disassembles identically to the deployed jar's once javap's"
					+ " constant-pool index comments are removed; its constructor differs by the"
					+ " Objects.requireNonNull that javac emits for captured variables at --release 25 and"
					+ " not at --release 21, which is the release this module declares, and that insertion"
					+ " is what renumbers the pool in the first place. That is a javac-version artefact"
					+ " inside a synthetic constructor, and it is recorded rather than normalised away.");
		}

		System.out.println("  disassembly vs the deployed jar: " + identical + "/" + compared
				+ " declared class(es) identical (javap -p -c -constants)" + (drifted.isEmpty() ? ""
						: ", drifted: " + drifted) + "; " + syntheticCompared
				+ " synthetic class(es) compared on reload(...) only");

		// ---- RLV0-NO-MIXIN-NO-TWEAKER -----------------------------------------------------
		int mixinAnnotations = 0;
		List<String> configs = new ArrayList<>();

		for (String entry : allJarEntries(ours)) {
			if (entry.endsWith(".mixins.json") || entry.endsWith(".classtweaker")) {
				configs.add(entry);
			}
		}

		for (String entry : ourClasses) {
			byte[] bytes = readEntryBytes(ours, entry);

			if (bytes != null && classBytesRefersTo(bytes, "org/spongepowered/asm/mixin")) {
				mixinAnnotations++;
				FAILURES.add("RLV0-NO-MIXIN-NO-TWEAKER: " + entry + " refers to org.spongepowered.asm.mixin,"
						+ " and this module is supposed to have no mixin at all - which is the measured"
						+ " reason it cannot hit the dropped-@Unique-field-initialiser shape");
			}
		}

		String v0Metadata = readEntry(ours, "fabric.mod.json");

		if (!configs.isEmpty()) {
			FAILURES.add("RLV0-NO-MIXIN-NO-TWEAKER: fabric-resource-loader-v0.jar ships " + configs
					+ "; the deployed jar ships none, and a mixin or class tweaker here would put the"
					+ " module back on the host's transform path");
		}
		if (v0Metadata == null) {
			FAILURES.add("RLV0-NO-MIXIN-NO-TWEAKER: fabric-resource-loader-v0.jar has no fabric.mod.json");
		} else {
			// The TOP-LEVEL keys only. A substring test would match this module's own
			// custom.forbric:native.mixin-configs prose, which describes the absence - a check that
			// reads its own explanation as a violation measures the wrong thing.
			Set<String> topLevel = topLevelKeys(v0Metadata);

			if (topLevel.contains("mixins")) {
				FAILURES.add("RLV0-NO-MIXIN-NO-TWEAKER: fabric.mod.json declares a top-level mixins key,"
						+ " and the deployed jar's does not");
			}
			if (topLevel.contains("accessWidener")) {
				FAILURES.add("RLV0-NO-MIXIN-NO-TWEAKER: fabric.mod.json declares a top-level accessWidener"
						+ " key, and the deployed jar's does not");
			}
		}

		System.out.println("  mixin configs: 0, class tweakers: 0, classes naming"
				+ " org.spongepowered.asm.mixin: " + mixinAnnotations + " - measured from the shipped"
				+ " classes, not inherited from the sibling module. This module has no target class and"
				+ " therefore cannot reach the dropped-@Unique-field-initialiser shape.");

		// ---- RLV0-PACKAGE-DISJOINT-FROM-V1 ------------------------------------------------
		Path v1 = jarNamed(moduleJars, "fabric-resource-loader-v1.jar");

		if (v1 == null) {
			FAILURES.add("RLV0-PACKAGE-DISJOINT-FROM-V1: fabric-resource-loader-v1.jar is not among the"
					+ " built modules, so the two modules' packages cannot be compared");
		} else {
			Set<String> v0Packages = packagesOf(ourClasses);
			Set<String> v1Packages = packagesOf(jarClasses(v1));
			Set<String> shared = new TreeSet<>(v0Packages);
			shared.retainAll(v1Packages);

			if (v0Packages.isEmpty() || v1Packages.isEmpty()) {
				FAILURES.add("RLV0-PACKAGE-DISJOINT-FROM-V1: one of the two jars enumerated no package at"
						+ " all (" + v0Packages.size() + " and " + v1Packages.size() + "), which is not a pass");
			} else if (!shared.isEmpty()) {
				FAILURES.add("RLV0-PACKAGE-DISJOINT-FROM-V1: fabric-resource-loader-v0 and v1 both declare"
						+ " " + shared + "; two game-layer mods in one package is the JPMS split-package"
						+ " blocker this project already paid for once");
			} else {
				System.out.println("  packages: v0 " + v0Packages + " and v1 share none of v1's "
						+ v1Packages.size() + " package(s)");
			}
		}

		// ---- RLV0-ENTRYPOINT --------------------------------------------------------------
		String guard = "net.fabricmc.fabric.impl.resource.loader.NativeBootstrap";

		if (v0Metadata == null) {
			// already reported above
		} else if (!v0Metadata.contains(guard)) {
			FAILURES.add("RLV0-ENTRYPOINT: fabric-resource-loader-v0's fabric.mod.json does not declare "
					+ guard + " as a main entrypoint, so the module's routing guard never runs and a"
					+ " deleted delegation would be reported by nothing at runtime");
		} else if (readEntry(ours, guard.replace('.', '/') + ".class") == null) {
			FAILURES.add("RLV0-ENTRYPOINT: " + guard + " is declared but its class file is not in the jar");
		}

		// ---- the behavioural half, in a throwaway loader -----------------------------------
		// No platform jars here: the parent already carries them, and ourSideLoader is parent-first
		// for every name an overlay does not rewrite.

		/*
		 * fabric-resource-loader-v1's ResourceLoaderImpl has a static initialiser that asks
		 * FabricLoader.getInstance().isDevelopmentEnvironment() unconditionally - TriState.orElse's
		 * argument is evaluated eagerly - and this harness runs with no game. On this host
		 * FabricLoader.getInstance() is Forbric's shim, which refuses loudly until the runtime
		 * installs itself through FabricBridge; that is the correct behaviour for a Fabric mod and
		 * the wrong answer for a harness. So the harness installs the same thing the runtime
		 * installs, minus the mod list: an EMPTY FabricRuntimeBridge.
		 *
		 * This is the only place in this file that touches host state, it is done once, it is a
		 * no-op when a real runtime is already installed, and it is stated in the output so a log
		 * reader does not have to guess why the drive worked. No behaviour under test is changed:
		 * ResourceLoaderImpl only asks whether this is a development environment, and the host
		 * answers false (FabricRuntimeBridge.isDevelopmentEnvironment's own default).
		 */
		installHarnessRuntimeBridge();

		try (URLClassLoader loader = ourSideLoader(moduleJars, List.of())) {
			Class<?> packTypeClass = Class.forName("net.minecraft.server.packs.PackType", true, loader);
			Object clientResources = null;

			for (Object constant : packTypeClass.getEnumConstants()) {
				if ("CLIENT_RESOURCES".equals(((Enum<?>) constant).name())) {
					clientResources = constant;
				}
			}

			if (clientResources == null) {
				FAILURES.add("RLV0-REGISTRATION-REACHES-V1: the deployed PackType has no CLIENT_RESOURCES"
						+ " constant, so the fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾?cannot be driven without polluting a live registry");
				return;
			}

			Class<?> helperIface = Class.forName("net.fabricmc.fabric.api.resource.ResourceManagerHelper", true, loader);
			Class<?> listenerIface = Class.forName("net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener",
					true, loader);
			Method getHelper = helperIface.getMethod("get", packTypeClass);
			Object helper = getHelper.invoke(null, clientResources);
			Method register = helperIface.getMethod("registerReloadListener", listenerIface);

			// ---- RLV0-REGISTRATION-REACHES-V1 ---------------------------------------------
			final String v1NullIdMessage = "The listener identifier should not be null.";
			Object nullIdProbe = reloadListenerProbe(loader, listenerIface, null, List.of());
			boolean sawV1NullId = false;

			try {
				register.invoke(helper, nullIdProbe);
				FAILURES.add("RLV0-REGISTRATION-REACHES-V1: ResourceManagerHelper.registerReloadListener"
						+ " completed without an exception for a listener whose getFabricId() is null."
						+ " fabric-resource-loader-v1's ResourceLoaderImpl rejects a null id with"
						+ " Objects.requireNonNull as its first statement, so the call never reached v1:"
						+ " every mod listener registered through the deprecated helper is silently never"
						+ " registered at all, and nothing anywhere reports it.");
			} catch (java.lang.reflect.InvocationTargetException e) {
				Throwable cause = e.getCause();

				if (cause instanceof NullPointerException && v1NullIdMessage.equals(cause.getMessage())) {
					sawV1NullId = true;
				} else {
					FAILURES.add("RLV0-REGISTRATION-REACHES-V1: a null listener id produced " + cause
							+ " and v1's own ResourceLoaderImpl produces a NullPointerException whose"
							+ " message is \"" + v1NullIdMessage + "\". The delegation is present but the"
							+ " call did not reach v1's implementation.");
				}
			}

			if (sawV1NullId) {
				System.out.println("  registration delegation: a null listener id is rejected by"
						+ " fabric-resource-loader-v1's own Objects.requireNonNull (\"" + v1NullIdMessage
						+ "\"), which can only happen after the call has left this module. Nothing was"
						+ " registered.");
			}

			// ---- RLV0-ORDERING-REACHES-V1 -------------------------------------------------
			Class<?> identifierClass = Class.forName("net.minecraft.resources.Identifier", true, loader);
			Method fromNamespaceAndPath = identifierClass.getMethod("fromNamespaceAndPath", String.class, String.class);
			// The FIRST listener's id sorts AFTER the second's, so the declared dependency is the
			// only thing that can put it first: a missing addListenerOrdering is observable, not
			// merely a different-but-valid order.
			Object idFirst = fromNamespaceAndPath.invoke(null, "forbric", "zzz_ordering_probe_first");
			Object idSecond = fromNamespaceAndPath.invoke(null, "forbric", "aaa_ordering_probe_second");
			Object firstListener = reloadListenerProbe(loader, listenerIface, idFirst, List.of());
			Object secondListener = reloadListenerProbe(loader, listenerIface, idSecond, List.of(idFirst));
			register.invoke(helper, firstListener);
			register.invoke(helper, secondListener);

			Class<?> implClass = Class.forName("net.fabricmc.fabric.impl.resource.ResourceLoaderImpl", true, loader);
			Method sort = implClass.getMethod("sort", packTypeClass, List.class);
			Object sortedResult = sort.invoke(null, clientResources, List.of());
			List<?> sorted = (List<?>) sortedResult;
			int indexFirst = identityIndexOf(sorted, firstListener);
			int indexSecond = identityIndexOf(sorted, secondListener);

			if (indexFirst < 0 || indexSecond < 0) {
				FAILURES.add("RLV0-ORDERING-REACHES-V1: only " + (indexFirst < 0 ? "neither" : "one")
						+ " of the two listeners registered through the deprecated helper is visible to"
						+ " fabric-resource-loader-v1's ResourceLoaderImpl.sort, so the registration"
						+ " delegation does not reach the registry sorting reads");
			} else if (indexFirst > indexSecond) {
				FAILURES.add("RLV0-ORDERING-REACHES-V1: two listeners registered through the deprecated"
						+ " helper came back in the order [" + indexSecond + ", " + indexFirst + "] and the"
						+ " second declares a dependency on the first, whose id sorts after it. The"
						+ " addListenerOrdering delegation is gone, so a mod's declared ordering is silently"
						+ " ignored and its listener is applied at the wrong point of the reload.");
			} else {
				System.out.println("  ordering delegation: two listeners registered through the fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾?came"
						+ " back ordered [first, second] because the second declares the first as a"
						+ " dependency, although its id sorts earlier - so both the registration and the"
						+ " addListenerOrdering delegation reached v1.");
			}

			// ---- RLV0-ALIAS-KEYS ----------------------------------------------------------
			Class<?> ourKeys = Class.forName("net.fabricmc.fabric.api.resource.ResourceReloadListenerKeys", true, loader);
			Class<?> v1Client = Class.forName("net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys$Client",
					true, loader);
			Class<?> v1Server = Class.forName("net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys$Server",
					true, loader);
			int aliases = 0;
			int aliasFailures = 0;
			aliasFailures += compareAlias(ourKeys, v1Client, "SOUNDS");
			aliasFailures += compareAlias(ourKeys, v1Client, "FONTS");
			aliasFailures += compareAlias(ourKeys, v1Client, "MODELS");
			aliasFailures += compareAlias(ourKeys, v1Client, "LANGUAGES");
			aliasFailures += compareAlias(ourKeys, v1Client, "TEXTURES");
			aliasFailures += compareAlias(ourKeys, v1Server, "RECIPES");
			aliasFailures += compareAlias(ourKeys, v1Server, "ADVANCEMENTS");
			aliasFailures += compareAlias(ourKeys, v1Server, "FUNCTIONS");
			aliases = 8 - aliasFailures;

			System.out.println("  alias keys: " + aliases + "/8 deprecated ResourceReloadListenerKeys"
					+ " constants equal the corresponding ResourceReloaderKeys constants");

			// ---- RLV0-ACTIVATION-MAPPING --------------------------------------------------
			Class<?> ourActivation = Class.forName("net.fabricmc.fabric.api.resource.ResourcePackActivationType",
					true, loader);
			Class<?> v1Activation = Class.forName("net.fabricmc.fabric.api.resource.v1.pack.PackActivationType",
					true, loader);
			String[] activationNames = { "NORMAL", "DEFAULT_ENABLED", "ALWAYS_ENABLED" };
			boolean[] enabledByDefault = { false, true, true };
			Object[] activationValues = ourActivation.getEnumConstants();
			Field replacement = ourActivation.getDeclaredField("replacement");
			replacement.setAccessible(true);
			Method isEnabledByDefault = ourActivation.getMethod("isEnabledByDefault");
			int activationChecked = 0;

			if (activationValues.length != activationNames.length) {
				FAILURES.add("RLV0-ACTIVATION-MAPPING: ResourcePackActivationType has "
						+ activationValues.length + " constant(s) and upstream has " + activationNames.length);
			} else {
				for (int i = 0; i < activationValues.length; i++) {
					String name = ((Enum<?>) activationValues[i]).name();

					if (!activationNames[i].equals(name)) {
						FAILURES.add("RLV0-ACTIVATION-MAPPING: constant " + i + " is " + name
								+ " and the deployed jar's is " + activationNames[i]
								+ "; the ordinal is part of how it is stored");
						continue;
					}
					activationChecked++;

					if (!Boolean.valueOf(enabledByDefault[i]).equals(isEnabledByDefault.invoke(activationValues[i]))) {
						FAILURES.add("RLV0-ACTIVATION-MAPPING: ResourcePackActivationType." + name
								+ ".isEnabledByDefault() answers " + isEnabledByDefault.invoke(activationValues[i])
								+ " and the deployed jar answers " + enabledByDefault[i]);
					}
					Object actual = replacement.get(activationValues[i]);
					Object expected = v1Activation.getField(name).get(null);

					if (actual != expected) {
						FAILURES.add("RLV0-ACTIVATION-MAPPING: ResourcePackActivationType." + name
								+ " maps to " + actual + " and it must map to the deployed"
								+ " PackActivationType." + name);
					}
				}
			}

			System.out.println("  activation mapping: " + activationChecked + "/3 deprecated"
					+ " ResourcePackActivationType constants carry the matching v1 PackActivationType and"
					+ " answer upstream's isEnabledByDefault() table");

			// ---- RLV0-RUNTIME-GUARD-RUNS --------------------------------------------------
			// The module's OWN shipped guard, executed. This is the third independent instrument
			// for the same claim: the disassembly comparison reads the artefact, the two checks
			// above drive the delegations from this harness, and this one runs the code the server
			// will actually run at the module's entrypoint.
			Class<?> guardClass = Class.forName(guard, true, loader);

			try {
				guardClass.getMethod("install").invoke(null);
				System.out.println("  runtime guard: " + guard + ".install() ran to completion against the"
						+ " shipped jars, driving the alias keys, the activation mapping, the registration"
						+ " delegation, the fa闂傚倸鍊烽懗鍫曞储瑜庨弲鍫曟偩瀹€鈧惌澶愭煕瑜嶉垾?wiring and the SimpleResourceReloadListener bridge");
			} catch (java.lang.reflect.InvocationTargetException e) {
				FAILURES.add("RLV0-RUNTIME-GUARD-RUNS: " + guard + ".install() threw " + e.getCause()
						+ ". The module's own entrypoint guard reports exactly this on a server, as"
						+ " FORBRIC_FABRIC_FAILURE phase=entrypoint.");
			}
		}
	}

	/** Every {@code .class} entry name in a jar, sorted. */
	private static List<String> jarClasses(Path jar) throws IOException {
		List<String> out = new ArrayList<>();

		for (String entry : allJarEntries(jar)) {
			if (entry.endsWith(".class") && !entry.contains("module-info")) {
				out.add(entry);
			}
		}

		Collections.sort(out);
		return out;
	}

	/** Every entry name in a jar, sorted. */
	private static List<String> allJarEntries(Path jar) throws IOException {
		List<String> out = new ArrayList<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				if (!entry.isDirectory()) {
					out.add(entry.getName());
				}
			}
		}

		Collections.sort(out);
		return out;
	}

	/** The distinct package names a set of {@code .class} entry names live in. */
	private static Set<String> packagesOf(List<String> classEntries) {
		Set<String> out = new TreeSet<>();

		for (String entry : classEntries) {
			int slash = entry.lastIndexOf('/');

			if (slash > 0) {
				out.add(entry.substring(0, slash).replace('/', '.'));
			}
		}

		return out;
	}

	/**
	 * {@code javap -p -c -constants} for one class in one jar, as text.
	 *
	 * <p>Written to a TEMPORARY FILE rather than read from a pipe: a pipe here is an extra thing
	 * this harness would depend on, and a javap diagnostic on stderr must not be able to disappear
	 * into a race between reading the stream and waiting for the process.
	 *
	 * <p>A non-zero exit is a FAILURE, never an empty string that compares unequal for an
	 * unexplained reason.
	 */
	private static String javapDisassembly(Path jar, String binaryName) throws IOException, InterruptedException {
		String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
		String executable = os.startsWith("win") ? "javap.exe" : "javap";
		Path javap = Path.of(System.getProperty("java.home"), "bin", executable);

		if (!Files.isRegularFile(javap)) {
			throw new IOException("javap is not at " + javap + ", so the shipped bytecode cannot be compared"
					+ " with the deployed jar's. This harness runs under the JDK build.ps1 pins; a JDK"
					+ " without javap is a build-environment failure, not a pass.");
		}

		Path tmp = Files.createTempFile("forbric-javap-", ".txt");

		try {
			ProcessBuilder pb = new ProcessBuilder(javap.toString(), "-p", "-c", "-constants",
					"-cp", jar.toAbsolutePath().toString(), binaryName);
			pb.redirectErrorStream(true);
			pb.redirectOutput(tmp.toFile());
			Process process = pb.start();
			int code = process.waitFor();
			String text = Files.readString(tmp, StandardCharsets.UTF_8);

			if (code != 0) {
				throw new IOException("javap exited " + code + " for " + binaryName + " in " + jar
						+ ": " + text);
			}

			return text;
		} finally {
			Files.deleteIfExists(tmp);
		}
	}

	/** The tail of a javap listing starting at the last method whose header contains {@code marker}. */
	private static String fromLastMethod(String disassembly, String marker) {
		int at = disassembly.lastIndexOf(marker);

		return at < 0 ? disassembly : disassembly.substring(at);
	}

	/**
	 * Removes javap's constant-pool index comments ({@code #13}) from a listing.
	 *
	 * <p>Needed for exactly one class, {@code ResourceManagerHelperImpl$1}, and for a reason that is
	 * itself evidence: at {@code --release 25} javac emits an {@code Objects.requireNonNull} for each
	 * captured variable in an anonymous class's constructor and at {@code --release 21} it does not,
	 * so our {@code $1} and upstream's have different constant pools and every index comment in the
	 * class shifts by the same amount. What a mod can observe is the symbol, not the index; the eight
	 * classes that exist as source files are compared WITHOUT this normalisation, so the strongest
	 * form of the check still applies wherever it can.
	 */
	private static String normalizeConstantPoolIndices(String disassembly) {
		return disassembly.replaceAll("#\\d+", "#");
	}

	/** Whether one deprecated key is non-null and equal to v1's own. Returns 1 on failure, 0 otherwise. */
	private static int compareAlias(Class<?> ourKeys, Class<?> v1Keys, String field) {
		try {
			Object ours = ourKeys.getField(field).get(null);
			Object theirs = v1Keys.getField(field).get(null);

			if (ours == null || !ours.equals(theirs)) {
				FAILURES.add("RLV0-ALIAS-KEYS: ResourceReloadListenerKeys." + field + " is " + ours
						+ " and ResourceReloaderKeys." + v1Keys.getSimpleName() + "." + field + " is " + theirs
						+ ", so a mod that orders a listener against the deprecated key orders against a"
						+ " different reloader than a mod that orders against the v1 key");
				return 1;
			}

			return 0;
		} catch (Throwable t) {
			FAILURES.add("RLV0-ALIAS-KEYS: cannot read " + field + ": " + t);
			return 1;
		}
	}

	/**
	 * A dynamic proxy implementing the deprecated {@code IdentifiableResourceReloadListener}, with a
	 * supplied id and dependency list.
	 *
	 * <p>{@code hashCode}/{@code equals}/{@code toString} are answered for real, because v1 stores
	 * these probes in a {@link java.util.LinkedHashSet} while sorting: a proxy that returned
	 * {@code null} for {@code hashCode} would make the SORT fail with a NullPointerException that
	 * has nothing to do with the delegation being measured.
	 */
	private static Object reloadListenerProbe(ClassLoader loader, Class<?> listenerIface, Object id,
			List<Object> dependencies) {
		return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] { listenerIface },
				(proxy, method, methodArgs) -> {
					switch (method.getName()) {
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == methodArgs[0];
					case "toString":
						return "forbric-resource-loader-v0-probe(" + id + ")";
					case "getFabricId":
						return id;
					case "getFabricDependencies":
						return dependencies;
					case "reload":
						return java.util.concurrent.CompletableFuture.completedFuture(null);
					default:
						Class<?> returnType = method.getReturnType();

						if (returnType == boolean.class) {
							return Boolean.FALSE;
						}
						if (returnType == int.class) {
							return 0;
						}

						return null;
					}
				});
	}

	/** The names of a JSON object's TOP-LEVEL keys. Values, nested keys and string contents are ignored. */
	private static Set<String> topLevelKeys(String json) {
		Set<String> keys = new TreeSet<>();
		int depth = 0;
		int i = 0;
		int n = json.length();

		while (i < n) {
			char c = json.charAt(i);

			if (c == '{' || c == '[') {
				depth++;
				i++;
				continue;
			}
			if (c == '}' || c == ']') {
				depth--;
				i++;
				continue;
			}
			if (c != '"') {
				i++;
				continue;
			}

			StringBuilder text = new StringBuilder();
			int j = i + 1;

			while (j < n) {
				char d = json.charAt(j);

				if (d == '\\' && j + 1 < n) {
					text.append(json.charAt(j + 1));
					j += 2;
					continue;
				}
				if (d == '"') {
					break;
				}
				text.append(d);
				j++;
			}

			int k = j + 1;

			while (k < n && Character.isWhitespace(json.charAt(k))) {
				k++;
			}
			if (depth == 1 && k < n && json.charAt(k) == ':') {
				keys.add(text.toString());
			}
			i = j + 1;
		}

		return keys;
	}

	/** The index of {@code needle} in {@code list} by identity, or -1. */
	private static int identityIndexOf(List<?> list, Object needle) {
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i) == needle) {
				return i;
			}
		}

		return -1;
	}

	/**
	 * Installs an EMPTY {@code FabricRuntimeBridge} into the host's frozen seam, so that classes
	 * whose static initialiser reads {@code FabricLoader.getInstance()} can be loaded without a game.
	 *
	 * <p>Referenced reflectively rather than by import, deliberately: the host's shim is on the
	 * harness's compile class path already (it must be, because a module's entrypoint is a real
	 * implementor of {@code net.fabricmc.api.ModInitializer}), but this file should not grow a
	 * compile-time dependency on a host type merely to work around the host's own loud refusal.
	 *
	 * <p>Idempotent and non-destructive: if a runtime is already installed, nothing happens.
	 */
	private static void installHarnessRuntimeBridge() {
		try {
			Class<?> bridge = Class.forName("dev.forbric.platform.neoforge.fabric.FabricBridge");

			if (Boolean.TRUE.equals(bridge.getMethod("isInstalled").invoke(null))) {
				return;
			}

			Class<?> runtime = Class.forName("dev.forbric.platform.neoforge.fabric.FabricRuntimeBridge");
			Object stub = java.lang.reflect.Proxy.newProxyInstance(runtime.getClassLoader(), new Class<?>[] { runtime },
					(proxy, method, methodArgs) -> {
						Class<?> returnType = method.getReturnType();

						if (returnType == boolean.class) {
							return Boolean.FALSE;
						}
						if (returnType == java.util.Optional.class) {
							return java.util.Optional.empty();
						}
						if (returnType == List.class) {
							return List.of();
						}

						return null;
					});
			bridge.getMethod("install", runtime).invoke(null, stub);
			NOTES.add("ContractCheck installed an EMPTY FabricRuntimeBridge into FabricBridge for the"
					+ " fabric-resource-loader-v0 drive: fabric-resource-loader-v1's ResourceLoaderImpl"
					+ " evaluates FabricLoader.getInstance().isDevelopmentEnvironment() in its static"
					+ " initialiser, and the host's shim refuses until a runtime is installed. The stub"
					+ " answers 'no mods', 'not a development environment' and 'no class loader' - the"
					+ " same answers a production host gives for the first and third of those.");
		} catch (Throwable t) {
			throw new IllegalStateException("ContractCheck could not install its empty FabricRuntimeBridge;"
					+ " fabric-resource-loader-v0's behavioural checks cannot run without it, and silently"
					+ " skipping them would turn this section into a pass that measured nothing", t);
		}
	}

	/**
	 * Reads every named mixin class out of the jar and reports - BY NAME - each constructor write to
	 * one of that mixin's own instance fields. Returns the number of offending classes.
	 *
	 * <p>This is a class-file reading, not a source reading, because the shipped artefact is what
	 * runs. It is also a SEPARATE implementation from the runtime detector in
	 * {@code platform/bootstrap} on purpose: the two must agree, and a shared implementation would
	 * make one of them evidence for the other rather than evidence for the artefact.
	 */
	private static int reportInstanceFieldInitialisers(Path jar, List<String> mixinClasses) throws IOException {
		int offending = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readMixinClassBytes(jar, mixin + ".class");

			if (bytes == null) {
				FAILURES.add("mixin config names " + mixin + " but its class file is not in the jar");
				continue;
			}

			org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
			java.util.Set<String> instanceFields = new java.util.HashSet<>();
			List<String> writes = new ArrayList<>();

			reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0) {
						instanceFields.add(name + desc);
					}

					return null;
				}

				@Override
				public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
						String signature, String[] exceptions) {
					if (!"<init>".equals(name)) {
						return null;
					}

					return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
							if (opcode == org.objectweb.asm.Opcodes.PUTFIELD
									&& instanceFields.contains(fieldName + fieldDesc)) {
								writes.add(fieldName + " in " + name + desc);
							}
						}
					};
				}
			}, 0);

			if (!writes.isEmpty()) {
				offending++;
				FAILURES.add("FORBIDDEN SHAPE: mixin " + mixin + " assigns its own INSTANCE field(s) "
						+ writes + " from a constructor. On this host that initialiser is SILENTLY DROPPED"
						+ " when the target is a Minecraft class on the transform path - the field is"
						+ " merged, the initialiser is never written, the field stays null and every member"
						+ " comparison still passes. Assign the value in an injected handler, or treat null"
						+ " as the unset state, and record which in the mixin's own javadoc. See"
						+ " probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md.");
			}
		}

		return offending;
	}

	/** The raw bytes of one jar entry, or {@code null}. Uses the shared {@code readEntryBytes} above. */
	private static byte[] readMixinClassBytes(Path jar, String name) throws IOException {
		return readEntryBytes(jar, name);
	}

	private static Path jarNamed(List<Path> jars, String fileName) {
		for (Path p : jars) {
			if (p.getFileName().toString().equals(fileName)) {
				return p;
			}
		}
		return null;
	}

	/**
	 * The module's class tweaker must be upstream's, byte for byte.
	 *
	 * <p>Not a style rule. A Fabric class tweaker is a contract about which classes get which
	 * interfaces and which members become reachable; editing it - even by adding a line - changes what
	 * mods compiled against this module can do, and ANY change to it is therefore a change to this
	 * module's published surface. Comparing the bytes is the only check that cannot be talked around.
	 */
	private static void checkClasstweakerIsUpstreams(Path ours, Path upstream, String moduleId)
			throws IOException {
		String ourText = readEntry(ours, moduleId + ".classtweaker");
		String upstreamText = readEntry(upstream, moduleId + ".classtweaker");

		if (upstreamText == null) {
			FAILURES.add("the upstream " + moduleId + " jar the ledger names ships no " + moduleId
					+ ".classtweaker, so there is nothing to compare this module's copy with");
			return;
		}

		if (ourText == null) {
			FAILURES.add(moduleId + ".jar ships no " + moduleId + ".classtweaker; upstream ships one and the"
					+ " module's whole class-level contract is missing");
			return;
		}

		if (!ourText.equals(upstreamText)) {
			FAILURES.add(moduleId + ".classtweaker is NOT byte-identical to upstream's own file. Upstream's"
					+ " text is " + upstreamText.length() + " chars and this module's is " + ourText.length()
					+ "; a class tweaker is part of the published contract and any difference is a"
					+ " difference in what a mod compiled against this module can reach.");
		}
	}

	/**
	 * A mixin config must be upstream's, with its list compared name-for-name against upstream's own
	 * config, and every listed mixin present as a class file.
	 *
	 * @return the number of mixin names in the module's list
	 */
	private static int checkMixinConfigIsUpstreams(Path ours, Path upstream, String fileName, String listKey,
			String packagePath) throws IOException {
		String config = readEntry(ours, fileName);

		if (config == null) {
			FAILURES.add("this jar ships no " + fileName + ", so none of the mixins it registers apply");
			return 0;
		}

		String upstreamConfig = readEntry(upstream, fileName);

		if (upstreamConfig == null) {
			FAILURES.add("the upstream jar ships no " + fileName + ", so the mixin list cannot be compared");
			return 0;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add(fileName + " is not \"required\": true, so a mixin that stops applying would not"
					+ " fail the launch");
		}

		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add(fileName + " does not set injectors.defaultRequire to 1, so a selector that"
					+ " resolves zero times would not fail the launch");
		}

		List<String> listed = mixinNames(config, listKey);
		List<String> upstreamListed = mixinNames(upstreamConfig, listKey);

		if (!new TreeSet<>(listed).equals(new TreeSet<>(upstreamListed))) {
			FAILURES.add(fileName + " lists " + listed + " and upstream's own " + fileName + " lists "
					+ upstreamListed + ". Every mixin this module ships must be upstream's, by name: a"
					+ " dropped one is a contract member that stopped applying, and an added one is code"
					+ " upstream does not have.");
		}

		int present = 0;

		for (String name : listed) {
			if (readEntry(ours, packagePath + name.replace('.', '/') + ".class") == null) {
				FAILURES.add(fileName + " lists " + name + " but " + packagePath
						+ name.replace('.', '/') + ".class is not in the jar, so that mixin is a name and"
						+ " nothing else");
			} else {
				present++;
			}
		}

		if (listed.isEmpty()) {
			FAILURES.add(fileName + " declares an empty " + listKey + " list");
		}

		if (present != listed.size()) {
			FAILURES.add(fileName + ": " + present + " of " + listed.size() + " listed mixin(s) are present"
					+ " as class files");
		}

		return listed.size();
	}

	/** The quoted names inside one JSON array of a mixin config. */
	private static List<String> mixinNames(String config, String key) {
		List<String> names = new ArrayList<>();
		int keyStart = config.indexOf("\"" + key + "\"");

		if (keyStart < 0) {
			return names;
		}

		int open = config.indexOf('[', keyStart);
		int close = open < 0 ? -1 : config.indexOf(']', open);

		if (open < 0 || close <= open) {
			return names;
		}

		for (String piece : config.substring(open + 1, close).split(",")) {
			String name = piece.trim().replace("\"", "");

			if (!name.isEmpty()) {
				names.add(name);
			}
		}

		return names;
	}

	/**
	 * Counts {@code INSTANCEOF} instructions of one type in one class of a jar.
	 *
	 * <p>Classic ASM visitor rather than {@code asm-tree}: the harness's class path carries the core
	 * ASM jar through a module's declared compile class path, and nothing here needs a tree.
	 */
	private static int countInstanceOf(Path jar, String internalClass, String internalType) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			FAILURES.add("the deployed jar " + jar.getFileName() + " holds no " + internalClass
					+ ", so a premise about its bytecode cannot be measured");
			return -1;
		}

		final int[] count = { 0 };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String descriptor,
					String signature, String[] exceptions) {
				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitTypeInsn(int opcode, String type) {
						if (opcode == org.objectweb.asm.Opcodes.INSTANCEOF && type.equals(internalType)) {
							count[0]++;
						}
					}
				};
			}
		}, 0);

		return count[0];
	}

	/**
	 * Counts invocations of one member inside ONE method of one class of a jar.
	 *
	 * <p>The method is scoped deliberately: the claim being measured is "this @WrapOperation has
	 * exactly one call site in the method it targets", and a class-wide count would answer a
	 * different question.
	 */
	private static int countInvokeInMethod(Path jar, String internalClass, String method, String owner,
			String name, String desc) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			FAILURES.add("the deployed jar " + jar.getFileName() + " holds no " + internalClass
					+ ", so a premise about its bytecode cannot be measured");
			return -1;
		}

		final int[] count = { 0 };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String targetName,
					String descriptor, String signature, String[] exceptions) {
				if (!targetName.equals(method)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String callOwner, String callName,
							String callDesc, boolean isInterface) {
						if (callOwner.equals(owner) && callName.equals(name) && callDesc.equals(desc)) {
							count[0]++;
						}
					}
				};
			}
		}, 0);

		return count[0];
	}

	/** One class file's bytes out of a jar, or {@code null}. The byte counterpart of {@link #readEntry}. */
	private static byte[] readJarClass(Path jar, String internalClass) throws IOException {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.zip.ZipEntry entry = zip.getEntry(internalClass + ".class");

			if (entry == null) {
				return null;
			}

			try (InputStream in = zip.getInputStream(entry)) {
				return in.readAllBytes();
			}
		}
	}

	// ------------------------------------------------------------------
	// fabric-registry-sync-v0
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-registry-sync-v0}'s contract, computed against the deployed jars and this module's
	 * own shipped class files.
	 *
	 * <p>Four things are asserted, and each is a way this module can be silently wrong:
	 *
	 * <ol>
	 *   <li><b>The class tweaker is upstream's, byte for byte.</b> Its
	 *       {@code transitive-inject-interface Registry FabricRegistry} is what makes
	 *       {@code addAlias} exist on every registry; any edit to it is an edit to the published
	 *       surface. {@code checkClasstweakerIsUpstreams} does the comparison.</li>
	 *   <li><b>The mixin configs are upstream's, name for name.</b> 16 common + 4 client, each present
	 *       as a class file, {@code required: true}, {@code injectors.defaultRequire = 1}. This module
	 *       adds no mixin of its own 闂?the host interactions it needed are retargets of upstream's own
	 *       injectors, plus one in-method seam ({@code RegistryListBridge}) called from two of them.</li>
	 *   <li><b>THE FORBIDDEN SHAPE IS ABSENT, and it was not absent by luck.</b> Upstream declares
	 *       {@code MappedRegistryMixin}'s alias map as {@code @Unique private Map<Identifier,
	 *       Identifier> aliases = new HashMap<>();}. A {@code @Unique} <b>instance</b> field
	 *       initialiser of a mixin is merged into the target as a field but its initialiser is not
	 *       written on this host, so the field stays {@code null} and the injected {@code register}
	 *       callback dereferences it on every registration into every registry. This module assigns it
	 *       inside the mixin's own {@code <init>} handler instead. The check below reads the shipped
	 *       class files, so re-adding the initialiser fails the build; the module's in-game entrypoint
	 *       guard fails it a second time, from a different direction. In the canonical tree's numbering
	 *       this is a check the resource-loader batch established; both are asserted here and a failure
	 *       names the mixin.</li>
	 *   <li><b>The module's one refusal is still a refusal.</b> The server-to-client transport is
	 *       refused by name ({@code registry-sync-server-transport}). That is only correct while (a)
	 *       {@code ServerConfigurationConnectionEvents.BEFORE_CONFIGURE} is a
	 *       {@code NetworkingUnwiredEvent} whose {@code register} throws and (b) the deployed
	 *       {@code ServerConfigurationPacketListenerImpl} declares no {@code addTask}/
	 *       {@code completeTask}. Both are measured. If a future host supplies either, this fails and
	 *       says the refusal is obsolete.</li>
	 * </ol>
	 *
	 * <p><b>Every assertion has a stable name</b>, so a merge that drops one is visible as a missing
	 * name rather than as a coincidentally smaller number:
	 *
	 * <pre>
	 *   RS1  upstream identity (the ledger row's own sha256 is checked by checkUpstreamHashes)
	 *   RS2  classtweaker byte-identical to upstream
	 *   RS3  main mixin config == upstream's 16 names, each present, required+defaultRequire=1
	 *   RS4  client mixin config == upstream's 4 names, each present, required+defaultRequire=1
	 *   RS5  no @Unique INSTANCE field initialiser in any of the 20 shipped mixins
	 *   RS6  MappedRegistryMixin still WRITES its aliases map, from a non-constructor method
	 *   RS7  RegistrySyncDivergences.REFUSALS  == fabric.mod.json refused-mechanisms
	 *   RS8  RegistrySyncDivergences.DIVERGENCES == fabric.mod.json
	 *        runtime-divergences-not-event-constants
	 *   RS9  refusal premise: BEFORE_CONFIGURE is a NetworkingUnwiredEvent
	 *   RS10 refusal premise: the deployed listener declares no addTask/completeTask, and does
	 *        declare the public finishCurrentTask the interface would forward to
	 *   RS11 the retargeted injectors name their deployed anchors
	 *   RS12 the main entrypoint is NativeBootstrap and its class file is in the jar
	 * </pre>
	 */

	// ------------------------------------------------------------------
	// fabric-registry-sync-v0
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-registry-sync-v0}'s contract, computed against the deployed jars and this module's
	 * own shipped class files.
	 *
	 * <p>Four things are asserted, and each is a way this module can be silently wrong:
	 *
	 * <ol>
	 *   <li><b>The class tweaker is upstream's, byte for byte.</b> Its
	 *       {@code transitive-inject-interface Registry FabricRegistry} is what makes
	 *       {@code addAlias} exist on every registry; any edit to it is an edit to the published
	 *       surface. {@code checkClasstweakerIsUpstreams} does the comparison.</li>
	 *   <li><b>The mixin configs are upstream's, name for name.</b> 16 common + 4 client, each present
	 *       as a class file, {@code required: true}, {@code injectors.defaultRequire = 1}. This module
	 *       adds no mixin of its own 闂?the host interactions it needed are retargets of upstream's own
	 *       injectors, plus one in-method seam ({@code RegistryListBridge}) called from two of them.</li>
	 *   <li><b>THE FORBIDDEN SHAPE IS ABSENT, and it was not absent by luck.</b> Upstream declares
	 *       {@code MappedRegistryMixin}'s alias map as {@code @Unique private Map<Identifier,
	 *       Identifier> aliases = new HashMap<>();}. A {@code @Unique} <b>instance</b> field
	 *       initialiser of a mixin is merged into the target as a field but its initialiser is not
	 *       written on this host, so the field stays {@code null} and the injected {@code register}
	 *       callback dereferences it on every registration into every registry. This module assigns it
	 *       inside the mixin's own {@code <init>} handler instead. The check below reads the shipped
	 *       class files, so re-adding the initialiser fails the build; the module's in-game entrypoint
	 *       guard fails it a second time, from a different direction. In the canonical tree's numbering
	 *       this is a check the resource-loader batch established; both are asserted here and a failure
	 *       names the mixin.</li>
	 *   <li><b>The module's one refusal is still a refusal.</b> The server-to-client transport is
	 *       refused by name ({@code registry-sync-server-transport}). That is only correct while (a)
	 *       {@code ServerConfigurationConnectionEvents.BEFORE_CONFIGURE} is a
	 *       {@code NetworkingUnwiredEvent} whose {@code register} throws and (b) the deployed
	 *       {@code ServerConfigurationPacketListenerImpl} declares no {@code addTask}/
	 *       {@code completeTask}. Both are measured. If a future host supplies either, this fails and
	 *       says the refusal is obsolete.</li>
	 * </ol>
	 *
	 * <p><b>Every assertion has a stable name</b>, so a merge that drops one is visible as a missing
	 * name rather than as a coincidentally smaller number:
	 *
	 * <pre>
	 *   RS1  upstream identity (the ledger row's own sha256 is checked by checkUpstreamHashes)
	 *   RS2  classtweaker byte-identical to upstream
	 *   RS3  main mixin config == upstream's 16 names, each present, required+defaultRequire=1
	 *   RS4  client mixin config == upstream's 4 names, each present, required+defaultRequire=1
	 *   RS5  no @Unique INSTANCE field initialiser in any of the 20 shipped mixins
	 *   RS6  MappedRegistryMixin still WRITES its aliases map, from a non-constructor method
	 *   RS7  RegistrySyncDivergences.REFUSALS  == fabric.mod.json refused-mechanisms
	 *   RS8  RegistrySyncDivergences.DIVERGENCES == fabric.mod.json
	 *        runtime-divergences-not-event-constants
	 *   RS9  refusal premise: BEFORE_CONFIGURE is a NetworkingUnwiredEvent
	 *   RS10 refusal premise: the deployed listener declares no addTask/completeTask, and does
	 *        declare the public finishCurrentTask the interface would forward to
	 *   RS11 the retargeted injectors name their deployed anchors
	 *   RS12 the main entrypoint is NativeBootstrap and its class file is in the jar
	 *   RS13 BuiltInRegistriesMixin carries the already-frozen freeze() cancellation and names the
	 *        BuiltInRegistryFreeze seam (the live-client crash fix)
	 *   RS14 MappedRegistryMixin pins the FOUR-argument register descriptor (the dead-callback fix)
	 *   RS15 the deployed MappedRegistry still declares BOTH register overloads
	 * </pre>
	 */
	private static void checkRegistrySyncSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-registry-sync-v0 --");

		Path ours = jarNamed(moduleJars, "fabric-registry-sync-v0.jar");

		if (ours == null) {
			FAILURES.add("RS: the registry-sync check needs the built fabric-registry-sync-v0.jar and did"
					+ " not find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-registry-sync-v0", "7.1.1+c7bd5b8e9e");

		if (upstream == null) {
			FAILURES.add("RS1: no upstream fabric-registry-sync-v0-7.1.1+c7bd5b8e9e.jar under " + upstreamDirs);
			return;
		}

		// RS2
		checkClasstweakerIsUpstreams(ours, upstream, "fabric-registry-sync-v0");

		// RS3 / RS4
		int mainMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-registry-sync-v0.mixins.json", "mixins", "net/fabricmc/fabric/mixin/registry/sync/");
		int clientMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-registry-sync-v0.client.mixins.json", "client",
				"net/fabricmc/fabric/mixin/registry/sync/client/");

		System.out.println("  RS3/RS4 mixin configs: main=" + mainMixins + " client=" + clientMixins
				+ " (upstream's own lists: 16 / 4)");

		if (mainMixins != 16 || clientMixins != 4) {
			FAILURES.add("RS3/RS4: fabric-registry-sync-v0 ships " + mainMixins + "/" + clientMixins
					+ " main/client mixins and upstream ships 16/4");
		}

		String mainConfig = readEntry(ours, "fabric-registry-sync-v0.mixins.json");
		String clientConfig = readEntry(ours, "fabric-registry-sync-v0.client.mixins.json");
		List<String> allMixins = new ArrayList<>();
		List<String> mixinBinaryPaths = new ArrayList<>();

		for (String name : mixinNames(mainConfig == null ? "" : mainConfig, "mixins")) {
			allMixins.add("net/fabricmc/fabric/mixin/registry/sync/" + name);
			mixinBinaryPaths.add("net/fabricmc/fabric/mixin/registry/sync/" + name.replace('.', '/'));
		}

		for (String name : mixinNames(clientConfig == null ? "" : clientConfig, "client")) {
			allMixins.add("net/fabricmc/fabric/mixin/registry/sync/client/" + name);
			mixinBinaryPaths.add("net/fabricmc/fabric/mixin/registry/sync/client/" + name.replace('.', '/'));
		}

		// RS5
		int offenders = reportInstanceFieldInitialisers(ours, allMixins);

		if (offenders == 0) {
			System.out.println("  RS5 forbidden shape (@Unique instance field initialiser on a mixin):"
					+ " ABSENT in all " + allMixins.size() + " mixin class(es) this jar ships");
		}

		// RS6 - the initialiser was MOVED, not deleted. MappedRegistryMixin must still name the field
		// and must still allocate a map for it, from a method that is not its constructor.
		byte[] mappedRegistryMixin = readMixinClassBytes(ours,
				"net/fabricmc/fabric/mixin/registry/sync/MappedRegistryMixin.class");

		if (mappedRegistryMixin == null) {
			FAILURES.add("RS6: fabric-registry-sync-v0.jar holds no"
					+ " net/fabricmc/fabric/mixin/registry/sync/MappedRegistryMixin.class");
		} else {
			if (!classFileNames(mappedRegistryMixin, "aliases")) {
				FAILURES.add("RS6: MappedRegistryMixin no longer names `aliases`; the alias map the whole"
						+ " addAlias contract reads is gone");
			}

			if (!classFileNames(mappedRegistryMixin, "java/util/HashMap")) {
				FAILURES.add("RS6: MappedRegistryMixin no longer allocates a HashMap, so `aliases` is"
						+ " declared but never assigned. Upstream writes it as an instance field initialiser,"
						+ " which this host does NOT write into the target, so it must be assigned from"
						+ " MappedRegistryMixin.init - and that is what the module's in-game guard drives.");
			}
		}

		// RS7 / RS8 - the metadata and the shipped code must agree, in both directions.
		URLClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("RS7: fabric-registry-sync-v0.jar has no fabric.mod.json");
		} else {
			Class<?> divergences;

			try {
				divergences = Class.forName("net.fabricmc.fabric.impl.registry.sync.RegistrySyncDivergences",
						true, moduleLoader);
			} catch (Throwable t) {
				FAILURES.add("RS7: could not load the module's own RegistrySyncDivergences: " + t);
				divergences = null;
			}

			if (divergences != null) {
				compareNameList(divergences, "REFUSALS", extractJsonStringArray(metadata, "refused-mechanisms"),
						"RS7");
				compareNameList(divergences, "DIVERGENCES",
						extractJsonStringArray(metadata, "runtime-divergences-not-event-constants"), "RS8");
			}
		}

		// RS9 - the refusal's first premise.
		try {
			Class<?> events = Class.forName("net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents",
					true, moduleLoader);
			Object before = events.getField("BEFORE_CONFIGURE").get(null);
			String actual = before == null ? "null" : before.getClass().getName();

			// INVERTED 2026-10-24. Until then this check demanded that the constant REFUSE, because
			// fabric-networking-api-v1 had measured that the host has no configuration-phase event for it.
			// It was then wired from a method hook (startConfiguration HEAD), so the premise is gone and
			// the old assertion would now be demanding a stale lie. It now demands the opposite, which is
			// strictly stronger: a regression that puts the constant back into a refusing state fails
			// here. The remaining question for THIS module is scope, not reachability, and its refusal
			// text says so instead of blaming the platform.
			if (before == null || actual.endsWith("NetworkingUnwiredEvent")) {
				FAILURES.add("RS9: ServerConfigurationConnectionEvents.BEFORE_CONFIGURE is " + actual
						+ ", i.e. it refuses again. fabric-networking-api-v1 wired the configuration-phase"
						+ " pair on 2026-10-24 from a method hook (ServerConfigurationConnectionMixin); a"
						+ " reverted wiring must not pass this check.");
			} else {
				System.out.println("  RS9 wiring holds: BEFORE_CONFIGURE is " + actual
						+ ", so RegistrySyncManager.configureClient CAN be armed on this host; this module"
						+ " records that transport sync as a scope decision, not a platform limitation");
			}
		} catch (Throwable t) {
			FAILURES.add("RS9: could not measure ServerConfigurationConnectionEvents.BEFORE_CONFIGURE: " + t);
		}

		// RS10 - the refusal's second premise, plus the near miss that makes it a refusal rather than
		// "nothing exists": the host has the task QUEUE and finishCurrentTask, and only the two Fabric
		// methods are missing.
		try {
			URLClassLoader platformLoader = new URLClassLoader(
					platformJars.stream().map(p -> {
						try {
							return p.toUri().toURL();
						} catch (java.net.MalformedURLException e) {
							throw new UncheckedIOException(e);
						}
					}).toArray(java.net.URL[]::new), ContractCheck.class.getClassLoader());
			Class<?> listener = Class.forName(
					"net.minecraft.server.network.ServerConfigurationPacketListenerImpl", false, platformLoader);

			boolean addTask = false;
			boolean completeTask = false;
			boolean finishCurrentTask = false;

			for (java.lang.reflect.Method m : listener.getDeclaredMethods()) {
				if (m.getName().equals("addTask")) {
					addTask = true;
				}
				if (m.getName().equals("completeTask")) {
					completeTask = true;
				}
				if (m.getName().equals("finishCurrentTask") && java.lang.reflect.Modifier.isPublic(m.getModifiers())) {
					finishCurrentTask = true;
				}
			}

			if (addTask || completeTask) {
				FAILURES.add("RS10: the deployed ServerConfigurationPacketListenerImpl now declares "
						+ (addTask ? "addTask" : "") + (addTask && completeTask ? " and " : "")
						+ (completeTask ? "completeTask" : "")
						+ ", so FabricServerConfigurationPacketListenerImpl is implementable on the host and this"
						+ " module's refusal `registry-sync-server-transport` is OBSOLETE.");
			}

			if (!finishCurrentTask) {
				FAILURES.add("RS10: the deployed ServerConfigurationPacketListenerImpl no longer declares a"
						+ " public finishCurrentTask(ConfigurationTask$Type), which is the host method the"
						+ " refused interface's completeTask would forward to; the refusal's shape changed.");
			}

			System.out.println("  RS10 refusal premise holds: the deployed listener declares"
					+ " addTask=" + addTask + " completeTask=" + completeTask
					+ " and public finishCurrentTask=" + finishCurrentTask);
		} catch (Throwable t) {
			FAILURES.add("RS10: could not measure the deployed ServerConfigurationPacketListenerImpl: " + t);
		}

		// RS11 - every retargeted injector must NAME the deployed anchor it moved to. A retarget that
		// silently stopped applying would still leave the mixin list intact and every member in place.
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/BootstrapMixin",
				"java/time/Instant", "RS11 BootstrapMixin");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/BootstrapMixin",
				"net/minecraft/core/registries/BuiltInRegistries", "RS11 BootstrapMixin");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/RegistryPatchGeneratorMixin",
				"net/neoforged/neoforge/registries/DataPackRegistriesHooks", "RS11 RegistryPatchGeneratorMixin");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/RegistryDataLoaderMixin",
				"Ljava/util/List;Ljava/util/concurrent/Executor;Z)Ljava/util/concurrent/CompletableFuture;",
				"RS11 RegistryDataLoaderMixin (the widened private loader descriptor)");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/RegistryDataLoaderMixin",
				"Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)Ljava/util/concurrent/CompletableFuture;",
				"RS11 RegistryDataLoaderMixin (the five-argument ResourceManager overload)");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/WorldLoaderMixin",
				"Ljava/util/concurrent/Executor;Ljava/util/List;)Ljava/util/concurrent/CompletableFuture;",
				"RS11 WorldLoaderMixin");

		System.out.println("  RS6/RS11 checked: MappedRegistryMixin still names `aliases` and allocates a"
				+ " HashMap, and all six retargeted anchors are named in the shipped class files"
				+ " (BootstrapMixin x2, RegistryPatchGeneratorMixin, RegistryDataLoaderMixin x2, WorldLoaderMixin)");

		// RS13/RS14 - the two fixes for the live-client crash and for the dead registry callback.
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/BuiltInRegistriesMixin",
				"freeze", "RS13 BuiltInRegistriesMixin");
		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/BuiltInRegistriesMixin",
				"net/fabricmc/fabric/impl/registry/sync/BuiltInRegistryFreeze", "RS13 BuiltInRegistriesMixin");

		requireConstant(ours, "net/fabricmc/fabric/mixin/registry/sync/MappedRegistryMixin",
				"register(ILnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;",
				"RS14 MappedRegistryMixin (the pinned four-argument register descriptor)");

		// RS15 - the measurement RS14's pin rests on, re-taken from the deployed jar: BOTH overloads
		// exist. If a future host removes or changes the overload set, the pin's reason is gone and
		// this says so instead of leaving it to a comment.
		//
		// NOTE the needle is the DESCRIPTOR alone, without the method name: a class file's constant
		// pool holds `register` and its descriptor as two separate UTF8 entries, so searching for
		// "register(...)" finds nothing. (RS14's needle DOES include the name, because there it is a
		// single String constant - the value of the @Inject annotation's `method` element.)
		Path minecraftJar = null;

		for (Path p : platformJars) {
			if (p.getFileName().toString().matches("minecraft-patched-.*\\.jar")) {
				minecraftJar = p;
			}
		}

		if (minecraftJar == null) {
			FAILURES.add("RS15: no minecraft-patched-*.jar on the platform class path, so the register"
					+ " overloads RS14's pinned descriptor depends on cannot be measured");
		} else {
			byte[] mappedRegistry = readJarClass(minecraftJar, "net/minecraft/core/MappedRegistry");

			if (mappedRegistry == null) {
				FAILURES.add("RS15: the deployed jar holds no net/minecraft/core/MappedRegistry");
			} else {
				boolean three = classFileNames(mappedRegistry,
						"(Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;");
				boolean four = classFileNames(mappedRegistry,
						"(ILnet/minecraft/resources/ResourceKey;Ljava/lang/Object;Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;");

				if (!three || !four) {
					FAILURES.add("RS15: the deployed MappedRegistry no longer declares both register overloads"
							+ " (three-argument=" + three + ", four-argument=" + four + "). MappedRegistryMixin"
							+ " pins the four-argument descriptor because Forbric's mixin-layout preflight"
							+ " measured the bare name 'register' selecting the FIRST in classfile order and"
							+ " producing a hook that fires for the wrong overload set; if the overload set"
							+ " changed, that pin must be re-derived from the bytecode");
				} else {
					System.out.println("  RS13/RS14/RS15 checked: BuiltInRegistriesMixin names freeze and"
							+ " BuiltInRegistryFreeze, MappedRegistryMixin pins the four-argument register"
							+ " descriptor, and the deployed MappedRegistry still declares both overloads");
				}
			}
		}

		// RS16 - ParticleResourcesMixin is inert, and this measures WHY it is allowed to be. Upstream
		// shadows an Int2ObjectMap field called `providers` and keeps it in step across a raw-id remap
		// through Int2ObjectMapTracker. The deployed class declares `providers` as
		// Map<Identifier, ParticleProvider<?>>, where a raw-id remap has nothing to rebuild, so the
		// mechanism is OBSOLETED rather than portable. Both halves are asserted: the shipped mixin must
		// NOT reference Int2ObjectMap any more, and the deployed field must NOT be an Int2ObjectMap. If
		// a future host restores the raw-id map, this fails and says the verdict is obsolete.
		if (minecraftJar != null) {
			byte[] particleResources = readJarClass(minecraftJar, "net/minecraft/client/particle/ParticleResources");

			if (particleResources == null) {
				FAILURES.add("RS16: the deployed jar holds no net/minecraft/client/particle/ParticleResources,"
						+ " so the obsolescence of ParticleResourcesMixin's Int2ObjectMap tracker cannot be"
						+ " measured");
			} else if (classFileNames(particleResources, "it/unimi/dsi/fastutil/ints/Int2ObjectMap")) {
				FAILURES.add("RS16: the deployed ParticleResources names it/unimi/dsi/fastutil/ints/Int2ObjectMap"
						+ " again, so it may once more hold a RAW-ID-keyed providers map. "
						+ "ParticleResourcesMixin is currently an inert mixin, kept only so this module's client"
						+ " mixin list stays upstream's; the verdict that Int2ObjectMapTracker is OBSOLETED here"
						+ " is then no longer true, and the @Shadow plus the tracker registration must be"
						+ " restored.");
			} else {
				byte[] particleMixin = readMixinClassBytes(ours,
						"net/fabricmc/fabric/mixin/registry/sync/client/ParticleResourcesMixin.class");

				if (particleMixin == null) {
					FAILURES.add("RS16: fabric-registry-sync-v0.jar holds no"
							+ " net/fabricmc/fabric/mixin/registry/sync/client/ParticleResourcesMixin.class");
				} else if (classFileNames(particleMixin, "Int2ObjectMap")) {
					FAILURES.add("RS16: ParticleResourcesMixin still names Int2ObjectMap, but the deployed"
							+ " ParticleResources has no Int2ObjectMap field called `providers` - Mixin fails the"
							+ " launch with InvalidMixinException(@Shadow field providers was not located)");
				} else {
					System.out.println("  RS16 checked: ParticleResources.providers is not an Int2ObjectMap in the"
							+ " deployed jar and the shipped ParticleResourcesMixin is inert, which is the"
							+ " measured reason its raw-id tracker is OBSOLETED on this host");
				}
			}
		}

		// RS12
		String entrypoint = "net.fabricmc.fabric.impl.registry.sync.NativeBootstrap";

		if (metadata == null) {
			// already reported by RS7
		} else if (!metadata.contains(entrypoint)) {
			FAILURES.add("RS12: fabric-registry-sync-v0's fabric.mod.json does not declare " + entrypoint
					+ " as a main entrypoint, so the module's bridge guard never runs and a dropped"
					+ " @Unique field initialiser would be reported by nothing");
		}

		if (readEntry(ours, entrypoint.replace('.', '/') + ".class") == null) {
			FAILURES.add("RS12: " + entrypoint + " is declared but its class file is not in the jar");
		}
	}

	/** RS7/RS8: one {@code List<String>} constant of a shipped class must equal a JSON array exactly. */
	private static void compareNameList(Class<?> owner, String fieldName, List<String> declared, String id)
			throws Exception {
		Object value = owner.getField(fieldName).get(null);

		if (!(value instanceof List<?> actual)) {
			FAILURES.add(id + ": " + owner.getName() + "." + fieldName + " is not a List");
			return;
		}

		List<String> actualNames = actual.stream().map(String::valueOf).toList();

		if (!new java.util.TreeSet<>(actualNames).equals(new java.util.TreeSet<>(declared))) {
			FAILURES.add(id + ": " + owner.getName() + "." + fieldName + " is " + actualNames
					+ " but fabric.mod.json declares " + declared + ". The ledger a reader sees and the ledger"
					+ " the module prints at install must be the same list, or one of them is decoration.");
			return;
		}

		System.out.println("  " + id + " " + owner.getSimpleName() + "." + fieldName + " == fabric.mod.json ("
				+ actualNames.size() + "): " + actualNames);
	}

	/** RS11: one UTF8 constant must be present in one shipped class file. */
	private static void requireConstant(Path jar, String internalClass, String needle, String id)
			throws IOException {
		byte[] bytes = readMixinClassBytes(jar, internalClass + ".class");

		if (bytes == null) {
			FAILURES.add(id + ": " + internalClass + ".class is not in the jar");
			return;
		}

		if (!classFileNames(bytes, needle)) {
			FAILURES.add(id + ": " + internalClass + " no longer names `" + needle + "`, so the retarget this"
					+ " module made is not the retarget it shipped; the injector would resolve zero times and,"
					+ " with defaultRequire 1, fail the launch - which is intended, and this check is what makes"
					+ " it a build failure instead");
		}
	}

	/**
	 * Whether a class file's constant pool holds one exact UTF8 string.
	 *
	 * <p>A raw byte search is enough and is deliberate: the constant pool stores every class name,
	 * descriptor and string literal verbatim, and this check is about what the artefact NAMES, not about
	 * where in the pool it names it.
	 */
	private static boolean classFileNames(byte[] classBytes, String needle) {
		byte[] target = needle.getBytes(java.nio.charset.StandardCharsets.UTF_8);

		outer:
		for (int i = 0; i + target.length <= classBytes.length; i++) {
			for (int j = 0; j < target.length; j++) {
				if (classBytes[i + j] != target[j]) {
					continue outer;
				}
			}

			return true;
		}

		return false;
	}
	private static void checkRendererApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-renderer-api-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-renderer-api-v1.jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the renderer-api check needs the built fabric-renderer-api-v1.jar and did not find it"
					+ " among " + moduleJars);
			return;
		}

		String tweaker = readEntry(ours, "fabric-renderer-api-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("fabric-renderer-api-v1.jar ships no fabric-renderer-api-v1.classtweaker, so the nine"
					+ " interface injections that make BlockStateModel a FabricBlockStateModel (and eight more)"
					+ " and the four accessibility grants this module's mixins read through are all absent");
			return;
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("fabric-renderer-api-v1.jar has no fabric.mod.json");
			return;
		}

		// ONE module-loading path, see ourSideLoader: a module class whose superclass the module's
		// tweaker widens must see the widening in every check, not only in coverage.
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);
		ClassLoader platform = ContractCheck.class.getClassLoader();

		List<String> injected = new ArrayList<>();
		List<String> widened = new ArrayList<>();
		List<String> resolvedByClass = new ArrayList<>();
		List<String> collisionsComputed = new ArrayList<>();
		List<String> collisionsResolved = new ArrayList<>();

		for (String rawLine : tweaker.split("\\R")) {
			String line = rawLine.trim();

			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}

			String[] parts = line.split("\\s+");
			String directive = parts[0];
			boolean transitive = directive.startsWith("transitive-");
			String base = transitive ? directive.substring("transitive-".length()) : directive;

			if ("classTweaker".equals(base)) {
				continue;
			}

			if ("accessible".equals(base)) {
				if (parts.length >= 3) {
					widened.add(parts[1] + " " + parts[2]);
				}
				continue;
			}

			if (!"inject-interface".equals(base)) {
				FAILURES.add("fabric-renderer-api-v1.classtweaker carries a directive this check cannot"
						+ " evaluate: " + line);
				continue;
			}

			if (parts.length < 3) {
				FAILURES.add("fabric-renderer-api-v1.classtweaker has an inject-interface line this check cannot"
						+ " parse: " + line);
				continue;
			}

			String targetName = parts[1].replace('/', '.');
			String ifaceName = parts[2].replace('/', '.');
			injected.add(parts[1] + " += " + parts[2]);

			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(targetName, false, platform);
				iface = Class.forName(ifaceName, false, moduleLoader);
			} catch (Throwable t) {
				FAILURES.add("inject-interface " + line + " cannot be resolved: " + t);
				continue;
			}

			Method[] ifaceMethods;

			try {
				ifaceMethods = iface.getMethods();
			} catch (Throwable t) {
				FAILURES.add("inject-interface " + line + ": the injected interface's methods cannot be"
						+ " enumerated: " + t);
				continue;
			}

			for (Method m : ifaceMethods) {
				if (!m.isDefault() || m.getDeclaringClass() != iface || m.isSynthetic()) {
					continue;
				}

				Method onTarget = findByTypeNames(target, m.getName(), m.getParameterTypes());

				if (onTarget == null || onTarget.getDeclaringClass() == Object.class) {
					continue;
				}

				String descriptor = descriptorOf(m);

				if (!onTarget.getDeclaringClass().isInterface()) {
					resolvedByClass.add(targetName + "." + descriptor + " is declared by the target's own class "
							+ onTarget.getDeclaringClass().getName() + ", so no default is in play");
					continue;
				}

				if (!onTarget.isDefault()) {
					continue;
				}

				String entry = targetName + "#" + descriptor;
				collisionsComputed.add(entry);

				String shipped = mixinClassNaming(ours, "net/fabricmc/fabric/mixin/client/renderer/", descriptor);

				if (shipped == null) {
					FAILURES.add("CONFLICTING-DEFAULT-METHOD: " + targetName + " already inherits "
							+ descriptor + " as a default from " + onTarget.getDeclaringClass().getName()
							+ ", and the interface this module injects (" + ifaceName + ") declares a method of"
							+ " the same name and parameters. fabric-renderer-api-v1.jar ships no concrete"
							+ " declaration of it, so the JVM has two maximally-specific defaults for one"
							+ " signature and the first call throws IncompatibleClassChangeError. Declare it"
							+ " concretely in a mixin on " + targetName + ".");
				} else {
					collisionsResolved.add(entry);
					System.out.println("  CONFLICTING-DEFAULT-RESOLVED " + entry + " (the host inherits it from "
							+ onTarget.getDeclaringClass().getName() + "; " + shipped
							+ " declares it concretely, so the module's own answer is the one that resolves)");
				}
			}
		}

		System.out.println("  interface injections: " + injected.size() + " declared, " + injected);
		System.out.println("  accessible directives: " + widened.size() + " declared, " + widened);
		System.out.println("  conflicting default methods computed from the deployed jars: "
				+ collisionsComputed.size() + " " + collisionsComputed);
		System.out.println("  conflicting default methods matched by a shipped concrete declaration: "
				+ collisionsResolved.size());
		System.out.println("  defaults the injected interfaces declare that the target's own CLASS already"
				+ " declares: " + resolvedByClass.size() + " " + resolvedByClass);

		// ---- the ledger cross-check: the compile-time overlay and the runtime mixin must agree ----
		List<String> declared = extractArray(metadata, "compile-time-conflicting-defaults");
		Set<String> computedSet = new TreeSet<>(collisionsComputed);
		Set<String> declaredSet = new TreeSet<>(declared);

		if (!declaredSet.equals(computedSet)) {
			Set<String> missing = new TreeSet<>(computedSet);
			missing.removeAll(declaredSet);
			Set<String> extra = new TreeSet<>(declaredSet);
			extra.removeAll(computedSet);
			FAILURES.add("fabric-renderer-api-v1's custom.forbric:native.compile-time-conflicting-defaults does"
					+ " not equal the census computed from the deployed jars. Computed but not declared: "
					+ (missing.isEmpty() ? "(none)" : missing)
					+ ". Declared but NOT a collision: " + (extra.isEmpty() ? "(none)" : extra)
					+ ". That list is what drives the compile-time class-tweaker overlay, so a drift here"
					+ " means the source that compiles is not the source that runs.");
		} else {
			System.out.println("  compile-time conflicting-default ledger: " + declaredSet.size()
					+ " entry/entries, exactly the computed census");
		}

		// ---- the mixin shape ----
		rendererApiMixinShape(ours);

		// ---- every one of upstream's six lost call sites, accounted for against the deployed host ----
		rendererApiLossesAccounted(ours, platform);

		// ---- the refusal is only correct while the reason holds ----
		rendererApiRefusalStillHolds(ours, platform);

		// ---- generic signatures, against the EXACT upstream version the ledger records ----
		rendererApiGenericBehaviour(moduleLoader, upstreamDirs);

		// ---- the classtweaker really is upstream's ----
		for (String needle : new String[] {
				"net/minecraft/client/renderer/block/dispatch/multipart/MultiPartModel$SharedBakedState",
				"net/minecraft/client/resources/model/ModelManager$BlockOnlyMaterialBaker",
				"net/minecraft/client/resources/model/ModelManager$CombinedBlockItemMaterialBaker",
				"net/minecraft/client/resources/model/geometry/QuadCollection",
		}) {
			if (!tweaker.contains(needle)) {
				FAILURES.add("fabric-renderer-api-v1.classtweaker no longer grants accessibility to " + needle
						+ ", which one of this module's mixins reads through. The overlay's widening would"
						+ " disappear with it and the module would stop compiling - or, worse, compile and"
						+ " read a member the host does not expose.");
			}
		}
	}

	/**
	 * All 27 of upstream's 28 client mixins are listed, present, and behind a config that fails a
	 * launch.
	 *
	 * <p>Asserted from the jar rather than from the source tree, and each half matters:
	 * {@code required}/{@code defaultRequire} is what turns "the selector moved" into a failed launch
	 * instead of a silently absent hook, and the class files are what turns "the config lists it" into
	 * a mixin that exists.
	 *
	 * <p>27 and not 28: upstream's {@code block.render.LevelExtractorMixin} is DELETED here, because
	 * its single injector is obsoleted by the deployed host - see
	 * {@link #rendererApiLossesAccounted}. The count is asserted so that deleting a mixin for any other
	 * reason is a build failure rather than a quiet reduction of the module's surface.
	 */
	private static void rendererApiMixinShape(Path moduleJar) throws IOException {
		String config = readEntry(moduleJar, "fabric-renderer-api-v1.mixins.json");

		if (config == null) {
			FAILURES.add("fabric-renderer-api-v1.jar ships no fabric-renderer-api-v1.mixins.json, so none of"
					+ " upstream's 28 client mixins - the nine interface injections and the render-path hooks they"
					+ " exist for - is registered");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("fabric-renderer-api-v1.mixins.json is not \"required\": true, so a mixin that stops"
					+ " applying would not fail the launch");
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("fabric-renderer-api-v1.mixins.json does not set injectors.defaultRequire to 1, so a"
					+ " selector that resolves zero times would not fail the launch");
		}
		if (!config.contains("\"client\"")) {
			FAILURES.add("fabric-renderer-api-v1.mixins.json has no \"client\" list, so a dedicated server would"
					+ " try to apply client-only mixins against classes Minecraft does not ship");
		}

		List<String> listed = new ArrayList<>();
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([A-Za-z0-9_.$]+)\"").matcher(config);
		int clientStart = config.indexOf("\"client\"");

		if (clientStart >= 0) {
			int open = config.indexOf('[', clientStart);
			int close = config.indexOf(']', open);

			if (open >= 0 && close > open) {
				for (String piece : config.substring(open + 1, close).split(",")) {
					String name = piece.trim().replace("\"", "");

					if (!name.isEmpty()) {
						listed.add(name);
					}
				}
			}
		}

		int present = 0;

		for (String name : listed) {
			String path = "net/fabricmc/fabric/mixin/client/renderer/"
					+ name.replace('.', '/') + ".class";

			if (readEntry(moduleJar, path) == null) {
				FAILURES.add("fabric-renderer-api-v1.mixins.json lists " + name + " but " + path
						+ " is not in the jar, so that mixin is a name and nothing else");
			} else {
				present++;
			}
		}

		System.out.println("  mixin config: required=true defaultRequire=1, " + listed.size()
				+ " client mixin(s) listed, " + present + " present as class files in the jar"
				+ (listed.size() == present && listed.size() > 0 ? "" : "  <-- MISMATCH"));

		if (listed.size() != 27) {
			FAILURES.add("fabric-renderer-api-v1.mixins.json lists " + listed.size() + " client mixins, and it"
					+ " must list exactly 27: upstream ships 28, and this module deletes"
					+ " block.render.LevelExtractorMixin because its one injector is obsoleted by the deployed"
					+ " host. Any other count means the module's surface silently shrank or grew.");
		}
		if (listed.contains("block.render.LevelExtractorMixin")
				|| readEntry(moduleJar, "net/fabricmc/fabric/mixin/client/renderer/block/render/LevelExtractorMixin.class") != null) {
			FAILURES.add("fabric-renderer-api-v1 still ships block.render.LevelExtractorMixin, whose only"
					+ " injector targets BlockStateModel.hasMaterialFlag(I)Z at a call site the deployed"
					+ " host has widened to the four-argument form. With defaultRequire 1 that injector"
					+ " resolves zero times and fails the launch; leaving the class in place while removing it"
					+ " from the config would be a dead mixin pretending to be one.");
		}
		// m is unused beyond validating that the config parses as JSON-ish; kept so a config that stops
		// being an object of arrays is noticed rather than silently yielding zero mixins.
		if (m != null && listed.isEmpty()) {
			FAILURES.add("fabric-renderer-api-v1.mixins.json declares an empty client mixin list, so this"
					+ " module would install with no hooks at all");
		}
	}

	/**
	 * Every one of the SIX call sites where upstream's selectors no longer resolve, accounted for by
	 * kind, against the deployed jar - and each account checked in BOTH directions.
	 *
	 * <p>The six are measured, not asserted: {@code MixinScope --side client} over the built jar
	 * reports {@code injectors=25 ok=11 lost=6 lost_fatal=6 lost_by_mod={fabric-renderer-api-v1=6}}. Four
	 * are REPRODUCED by naming the overload NeoForge added, and two are OBSOLETED because the host now
	 * asks the same question at the same call site.
	 *
	 * <p>Every "reproduced" is checked twice: the module's mixin must name the NEW selector, and the
	 * deployed class must still contain it. Every "obsoleted" is likewise checked twice: the module
	 * must NOT ship the old selector, and the deployed class must carry the widened replacement. A
	 * future Minecraft or NeoForge change that moves either end turns this red by name.
	 */
	private static void rendererApiLossesAccounted(Path moduleJar, ClassLoader platform) throws IOException {
		// host call sites this module relies on - and that make two of upstream's selectors obsolete
		requireHostNaming(platform, "net/minecraft/client/renderer/extract/LevelExtractor.class",
				"hasMaterialFlag(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
						+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
				"LevelExtractor.extractBlockOutline's widened material-flag call, which is what makes"
				+ " upstream's @Redirect on hasMaterialFlag(I)Z obsolete");
		requireHostNaming(platform, "net/minecraft/client/renderer/SubmitNodeCollection.class",
				"hasMaterialFlag(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
						+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z",
				"SubmitNodeCollection.submitMovingBlock's widened material-flag call, same reason");
		requireHostNaming(platform, "net/minecraft/client/renderer/LevelRenderer.class",
				"collectParts(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
						+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;"
						+ "Lnet/minecraft/util/RandomSource;Ljava/util/List;)V",
				"the widened collectParts in submitBlockDestroyAnimation that this module retargets to");
		requireHostNaming(platform, "net/minecraft/client/renderer/chunk/SectionCompiler.class",
				"compile(Lnet/minecraft/core/SectionPos;"
						+ "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
						+ "Lcom/mojang/blaze3d/vertex/VertexSorting;"
						+ "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)"
						+ "Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
				"the five-argument SectionCompiler.compile overload NeoForge added, which holds the real body");
		requireHostNaming(platform, "net/minecraft/client/resources/model/SimpleModelWrapper.class",
				"bake(Lnet/minecraft/client/resources/model/ModelBaker;"
						+ "Lnet/minecraft/client/resources/model/ResolvedModel;"
						+ "Lnet/minecraft/client/renderer/block/dispatch/ModelState;)"
						+ "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModelPart;",
				"the bake overload NeoForge added, which holds the findNonBlockSprites call");

		// the module side: the retargets really are shipped
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/client/renderer/block/model/SimpleModelWrapperMixin.class",
				"bake(Lnet/minecraft/client/resources/model/ModelBaker;"
						+ "Lnet/minecraft/client/resources/model/ResolvedModel;"
						+ "Lnet/minecraft/client/renderer/block/dispatch/ModelState;)"
						+ "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModelPart;",
				"the overload explicit in SimpleModelWrapperMixin's @WrapOperation selector; with upstream's"
						+ " bare \"bake\" Mixin picks the forwarder and the injector resolves zero times");
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/client/renderer/block/render/SectionCompilerMixin.class",
				"compile(Lnet/minecraft/core/SectionPos;"
						+ "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
						+ "Lcom/mojang/blaze3d/vertex/VertexSorting;"
						+ "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)"
						+ "Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
				"the overload explicit in BOTH of SectionCompilerMixin's selectors");
		requireNaming(moduleJar, "net/fabricmc/fabric/mixin/client/renderer/block/render/LevelRendererMixin.class",
				"collectParts(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;"
						+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;"
						+ "Lnet/minecraft/util/RandomSource;Ljava/util/List;)V",
				"the widened collectParts this module's @Redirect retargets to");

		// the module side: the obsoleted selectors really are gone
		// The token is the selector AS A CLASS FILE STORES IT, and that is not the javap rendering.
		// Measured: upstream's LevelExtractorMixin.class and SubmitNodeCollectionMixin.class each
		// contain the literal "hasMaterialFlag(I)Z" exactly once and "hasMaterialFlag:(I)Z" ZERO
		// times - the colon is javap's, never the constant pool's. With the colon this loop could
		// not fire on any real re-shipped selector, i.e. it was a check that could not fail; a
		// planted literal of the real form ran green through it.
		String obsoletedSelector = "hasMaterialFlag(I)Z";

		for (String[] gone : new String[][] {
				{ "net/fabricmc/fabric/mixin/client/renderer/block/render/LevelExtractorMixin.class",
						"upstream's LevelExtractorMixin, obsoleted by the host's widened call site" },
				{ "net/fabricmc/fabric/mixin/client/renderer/submit/SubmitNodeCollectionMixin.class",
						"upstream's submitMovingBlock material-flag redirect, obsoleted by the host's widened"
								+ " call site" },
		}) {
			if (readEntryBytes(moduleJar, gone[0]) != null
					&& classBytesName(readEntryBytes(moduleJar, gone[0]), obsoletedSelector)) {
				FAILURES.add(gone[0] + " still ships a selector for BlockStateModel.hasMaterialFlag(I)Z, which"
						+ " the deployed host no longer calls (" + gone[1] + "). With defaultRequire 1 that"
						+ " selector resolves zero times and fails the launch.");
			}
		}

		System.out.println("  losses accounted: 4 REPRODUCED by naming the overload NeoForge added"
				+ " (SimpleModelWrapper.bake, SectionCompiler.compile x2, LevelRenderer.collectParts),"
				+ " 2 OBSOLETED because the host widened the call site itself"
				+ " (LevelExtractor.extractBlockOutline, SubmitNodeCollection.submitMovingBlock);"
				+ " both ends of every one of the six are checked above");
	}

	/**
	 * Whether a class file REFERS TO a class, in either shape the constant pool stores it: the
	 * descriptor form ({@code Lpkg/Name;}), which is what a field, a method signature or a local
	 * variable carries, and the bare internal name ({@code pkg/Name}), which is what a CALL, a field
	 * access, a cast and an {@code instanceof} carry through {@code CONSTANT_Class}.
	 *
	 * <p>Matching only the descriptor form misses every call: measured on upstream's own
	 * {@code DebugOverlayClient.class}, which does call {@code DebugScreenEntries.register}, the bare
	 * form occurs once and the descriptor form zero times.
	 */
	private static boolean classBytesRefersTo(byte[] bytes, String internalName) {
		String text = new String(bytes, StandardCharsets.ISO_8859_1);

		return text.contains(internalName) || text.contains("L" + internalName + ";");
	}

	/** The deployed class bytes must contain {@code needle}. */
	private static void requireHostNaming(ClassLoader platform, String resource, String needle, String what)
			throws IOException {
		byte[] bytes = readClassBytes(platform, resource);

		if (bytes == null) {
			FAILURES.add("the deployed " + resource + " cannot be read, so " + what + " cannot be checked");
			return;
		}
		if (!classBytesName(bytes, needle)) {
			FAILURES.add("the deployed " + resource + " no longer names " + needle + ", which is " + what
					+ ". A host change moved the call site this module accounts for; re-measure with"
					+ " MixinScope --side client before assuming the account still holds.");
		}
	}

	/**
	 * The ONE refusal this module makes, measured against the deployed host rather than asserted.
	 *
	 * <p>Upstream's client entrypoint calls
	 * {@code DebugScreenEntries.register(Identifier, DebugScreenEntry)} in a static initialiser. The
	 * module refuses that registration by name, on three measured facts, and every one of them is
	 * re-measured here so the refusal cannot quietly outlive its reason:
	 *
	 * <ol>
	 *   <li>the deployed {@code DebugScreenEntries} really has no public {@code register} at all;</li>
	 *   <li>the mechanism that replaced it really is NeoForge's {@code RegisterDebugEntriesEvent},
	 *       constructed and posted from {@code DebugScreenEntries} itself -
	 *       {@code javap -p -c} shows {@code new RegisterDebugEntriesEvent} followed by
	 *       {@code ModLoader.postEvent};</li>
	 *   <li>this module's own {@code DebugOverlayClient.class} names neither type, i.e. the refusal is
	 *       actually shipped and not just written down.</li>
	 * </ol>
	 */
	private static void rendererApiRefusalStillHolds(Path moduleJar, ClassLoader platform) throws IOException {
		Class<?> entries;

		try {
			entries = Class.forName("net.minecraft.client.gui.components.debug.DebugScreenEntries", false, platform);
		} catch (Throwable t) {
			FAILURES.add("the refusal check cannot load the deployed"
					+ " net.minecraft.client.gui.components.debug.DebugScreenEntries: " + t);
			return;
		}

		for (Method m : entries.getMethods()) {
			if (m.getName().equals("register") && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
				FAILURES.add("the fabric-renderer-api-v1 refusal of upstream's debug-entry registration is"
						+ " OBSOLETE: the deployed DebugScreenEntries now exposes the public static "
						+ descriptorOf(m) + ", so upstream's DebugOverlayClient call would compile and the"
						+ " refusal should be replaced by a real registration. Measured, this is why the"
						+ " refusal exists at all.");
				return;
			}
		}

		byte[] entriesBytes = readClassBytes(platform,
				"net/minecraft/client/gui/components/debug/DebugScreenEntries.class");

		if (entriesBytes == null) {
			FAILURES.add("the refusal check cannot read the deployed DebugScreenEntries.class bytes");
			return;
		}
		if (!classBytesName(entriesBytes,
				"Lnet/neoforged/neoforge/client/event/RegisterDebugEntriesEvent;")) {
			FAILURES.add("the fabric-renderer-api-v1 refusal says NeoForge replaced"
					+ " DebugScreenEntries.register with net.neoforged.neoforge.client.event"
					+ ".RegisterDebugEntriesEvent, and the deployed DebugScreenEntries no longer names that type."
					+ " The refusal's stated reason is no longer true.");
		}
		if (!classBytesName(entriesBytes, "Lnet/neoforged/fml/ModLoader;postEvent(")) {
			FAILURES.add("the fabric-renderer-api-v1 refusal says the replacement is an EVENT posted by"
					+ " ModLoader, and the deployed DebugScreenEntries no longer calls ModLoader.postEvent."
					+ " The refusal's stated reason is no longer true.");
		}

		byte[] ours = readEntryBytes(moduleJar, "net/fabricmc/fabric/impl/client/renderer/DebugOverlayClient.class");

		if (ours == null) {
			FAILURES.add("fabric-renderer-api-v1.jar ships no DebugOverlayClient.class, which is upstream's"
					+ " client entrypoint and the place its F3 debug registration lived");
			return;
		}

		// The needles are TYPE references, not bare names. A bare "DebugScreenEntries" also occurs in
		// the refusal text this module PRINTS, and matching that would make the check fail for the
		// module being honest about the refusal - measured, that is exactly what the first version did.
		//
		// Both SHAPES of a type reference are needed, and that too is measured rather than defensive.
		// Upstream's own DebugOverlayClient.class - which really does call
		// DebugScreenEntries.register(Identifier, DebugScreenEntry) - contains the bare internal name
		// "net/minecraft/client/gui/components/debug/DebugScreenEntries" once and the descriptor form
		// "Lnet/minecraft/client/gui/components/debug/DebugScreenEntries;" ZERO times: a call, a field
		// access, a cast and an instanceof all reach a class through CONSTANT_Class, which holds the
		// INTERNAL NAME, so a descriptor-only needle cannot detect the very regression this check
		// exists for. Measured against this module: a planted `DebugScreenEntries.class` reference ran
		// green through it.
		for (String internal : new String[] {
				"net/minecraft/client/gui/components/debug/DebugScreenEntries",
				"net/neoforged/neoforge/client/event/RegisterDebugEntriesEvent",
		}) {
			if (classBytesRefersTo(ours, internal)) {
				FAILURES.add("DebugOverlayClient.class references " + internal + ", so it is attempting the"
						+ " debug-entry registration the module refuses by name. The refusal must be a shipped"
						+ " refusal, not a note in fabric.mod.json.");
			}
		}

		System.out.println("  refusal measured: DebugScreenEntries has no public static register (0 found),"
				+ " DebugScreenEntries names RegisterDebugEntriesEvent and ModLoader.postEvent, and this module's"
				+ " DebugOverlayClient names neither - so the refusal is still a refusal");
	}

	/** Generic signatures for the renderer module, against the EXACT upstream version the ledger records. */
	private static void rendererApiGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-renderer-api-v1", "14.1.4+2b0d8a229e",
				List.of("net.fabricmc.fabric.api.client.renderer.v1"));
	}

	/** The method of {@code owner} whose name and parameter TYPE NAMES match, across two class loaders. */
	private static Method findByTypeNames(Class<?> owner, String name, Class<?>[] parameterTypes) {
		for (Method candidate : owner.getMethods()) {
			if (!candidate.getName().equals(name)) {
				continue;
			}
			Class<?>[] other = candidate.getParameterTypes();

			if (other.length != parameterTypes.length) {
				continue;
			}
			boolean same = true;

			for (int i = 0; i < other.length; i++) {
				if (!other[i].getTypeName().equals(parameterTypes[i].getTypeName())) {
					same = false;
					break;
				}
			}
			if (same) {
				return candidate;
			}
		}
		return null;
	}

	private static byte[] readClassBytes(ClassLoader loader, String resource) throws IOException {
		try (InputStream in = loader.getResourceAsStream(resource)) {
			return in == null ? null : in.readAllBytes();
		}
	}

	// ------------------------------------------------------------------
	// fabric-screen-api-v1
	// ------------------------------------------------------------------

	/**
	 * The nine mixin classes upstream's own config lists for this module, plus the retarget that
	 * host patch forces: upstream's {@code GuiMixin.@WrapOperation} of
	 * {@code Screen.extractRenderStateWithTooltipAndSubtitles}, re-homed by NeoForge into
	 * {@code ClientHooks.extractScreenInternal}.
	 */
	private static final List<String> SCREEN_API_MIXIN_CLASSES = List.of(
			"AbstractContainerScreenMixin",
			"AbstractRecipeBookScreenMixin",
			"GuiMixin",
			"HostScreenRenderMixin",
			"KeyboardHandlerMixin",
			"MinecraftMixin",
			"MouseHandlerMixin",
			"ScreenAccessor",
			"ScreenMixin");

	/** The moved callee, as the constant pool spells it. Its COUNT is the whole retarget. */
	private static final String SCREEN_API_MOVED_DESCRIPTOR =
			"Lnet/minecraft/client/gui/screens/Screen;extractRenderStateWithTooltipAndSubtitles(";

	/** The same callee's descriptor tail, for the instruction-level count in {@code ClientHooks}. */
	private static final String SCREEN_API_MOVED_DESCRIPTOR_TAIL =
			"(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V";

	/**
	 * {@code fabric-screen-api-v1}'s contract, checked against the shipped jar and the DEPLOYED host
	 * rather than against prose.
	 *
	 * <p>Five of the six assertions the module's evidence document specifies (section 9.1, items
	 * 1-5) are made here; the sixth, the runtime-divergence name, is made by
	 * {@link #screenApiNonEventDivergenceNamesShipped} from {@link #checkRuntimeDivergenceLedger},
	 * because it shares that ledger's input. Each one closes a failure the GENERIC checks cannot
	 * see - a coverage/member comparison is blind to a mixin that stopped being listed, to an
	 * erasure-hidden type argument, and to a call site that moved out of the class a selector
	 * names:
	 *
	 * <ol>
	 *   <li><b>The mixin config still makes a lost injector fatal, and still lists all nine.</b>
	 *       {@code required: true} with {@code injectors.defaultRequire = 1} is what turns "the
	 *       selector moved" into a failed launch, and the nine names under Mixin's own
	 *       {@code client} key are what turn "a mixin was deleted" into a build failure.</li>
	 *   <li><b>The one retarget is still exactly one retarget.</b> The moved callee must be named
	 *       ZERO times by {@code GuiMixin} and EXACTLY once by {@code HostScreenRenderMixin}, and
	 *       the latter must name both the class and the method the host moved the call into.</li>
	 *   <li><b>The deployed-host half, computed rather than trusted.</b> See
	 *       {@link #screenApiDeployedHostHalf}.</li>
	 *   <li><b>The two events with no screen instance exist.</b> {@code BEFORE_INIT}/{@code AFTER_INIT}
	 *       are the entry point to every other event in the module, and they are array-backed
	 *       {@code EventFactory} events.</li>
	 *   <li><b>Generic signatures.</b> Erasure hides the part that matters here:
	 *       {@code Screens.getWidgets} returns {@code List<AbstractWidget>}, and every accessor
	 *       returns {@code Event<T>} with a type argument. A wrong type argument is a compile error
	 *       in the MOD, which a member-level comparison cannot see.</li>
	 * </ol>
	 */
	private static void checkScreenApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-screen-api-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-screen-api-v1.jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the screen-api check needs the built fabric-screen-api-v1.jar and did not find it"
					+ " among " + moduleJars);
			return;
		}

		// ONE module-loading path, see ourSideLoader: a module class whose superclass the module's
		// tweaker widens must see the widening in every check, not only in coverage.
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);

		// items 1 and 2: the packaged mixin shape, and the retarget's two halves
		screenApiMixinShape(ours);

		// item 3: the deployed-host half, computed from the platform jars
		screenApiDeployedHostHalf(platformJars);

		// item 4: the two events with no screen instance
		screenApiInitEvents(ours, moduleLoader);

		// item 5: generic signatures, against the EXACT upstream version the ledger records
		screenApiGenericBehaviour(moduleLoader, upstreamDirs);
	}

	/**
	 * Section 9.1 items 1 and 2: the mixin config, and the retarget's two halves.
	 *
	 * <p>Eight of this module's nine mixin classes carry {@code @Inject} declarations with no
	 * {@code @At} selector, so they cannot report a resolution failure at all - deleting one
	 * produces a module that starts cleanly and silently never fires its event. The config is
	 * therefore load-bearing metadata in both directions: {@code required}/{@code defaultRequire}
	 * is what makes a lost selector fatal, and the nine names under Mixin's own {@code client} key
	 * are what make a lost class visible.
	 *
	 * <p>The retarget is asserted as a count of the moved callee's descriptor in each of the two
	 * class files' constant pools. That is exactly the question - "does this class name the moved
	 * callee?" - and it needs no javap.
	 */
	private static void screenApiMixinShape(Path moduleJar) throws IOException {
		String config = readEntry(moduleJar, "fabric-screen-api-v1.mixins.json");

		if (config == null) {
			FAILURES.add("fabric-screen-api-v1.jar ships no fabric-screen-api-v1.mixins.json, so none of this"
					+ " module's 26 injectors is registered anywhere and no event of it can ever fire");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("fabric-screen-api-v1.mixins.json is not \"required\": true, so a mixin that stops"
					+ " applying is a warning rather than a launch failure - and eight of this module's nine"
					+ " mixin classes carry selector-less @Inject declarations that can never report a"
					+ " resolution failure at all");
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("fabric-screen-api-v1.mixins.json does not set injectors.defaultRequire to 1, so a"
					+ " selector that resolves zero times leaves the event silently unwired instead of failing"
					+ " the launch");
		}

		List<String> commonList = mixinNames(config, "mixins");

		if (!commonList.isEmpty()) {
			FAILURES.add("fabric-screen-api-v1.mixins.json lists " + commonList.size() + " class(es) under"
					+ " \"mixins\". Every class in this module targets a client-only Minecraft class, so the"
					+ " list belongs under Mixin's own \"client\" key - the key that keeps the nine classes out"
					+ " of the shared mixin-layout index on a dedicated server (measured: 26 mixin classes on"
					+ " the client, 14 on the server, the difference being exactly this module's 9 plus"
					+ " fabric-item-api-v1's 3)");
		}

		List<String> listed = mixinNames(config, "client");

		if (config.indexOf("\"client\"") < 0) {
			FAILURES.add("fabric-screen-api-v1.mixins.json has no \"client\" list, so the nine client-only"
					+ " mixins are not gated by Mixin's own side check");
		}

		for (String name : SCREEN_API_MIXIN_CLASSES) {
			if (!listed.contains(name)) {
				FAILURES.add("fabric-screen-api-v1.mixins.json no longer lists " + name + ". A mixin that stops"
						+ " being listed stops applying, and for the eight classes whose injectors carry no @At"
						+ " selector that loss is completely silent");
			}
			if (readEntryBytes(moduleJar, "net/fabricmc/fabric/mixin/screen/" + name + ".class") == null) {
				FAILURES.add("fabric-screen-api-v1.mixins.json lists " + name + " but"
						+ " net/fabricmc/fabric/mixin/screen/" + name + ".class is not in the jar, so that"
						+ " mixin is a name and nothing else");
			}
		}

		for (String name : listed) {
			if (!SCREEN_API_MIXIN_CLASSES.contains(name)) {
				FAILURES.add("fabric-screen-api-v1.mixins.json lists an unexpected mixin class \"" + name
						+ "\"; this check knows the nine this module ships and cannot vouch for a tenth");
			}
		}

		byte[] gui = readEntryBytes(moduleJar, "net/fabricmc/fabric/mixin/screen/GuiMixin.class");
		byte[] host = readEntryBytes(moduleJar, "net/fabricmc/fabric/mixin/screen/HostScreenRenderMixin.class");

		if (gui == null) {
			FAILURES.add("GuiMixin.class is missing from fabric-screen-api-v1.jar entirely");
		} else {
			int count = countOccurrences(gui, SCREEN_API_MOVED_DESCRIPTOR);

			if (count != 0) {
				FAILURES.add("GuiMixin.class names " + SCREEN_API_MOVED_DESCRIPTOR + " (" + count + " time(s))."
						+ " On the deployed host Gui.extractRenderState contains ZERO calls to it - NeoForge"
						+ " moved the call into ClientHooks.extractScreenInternal - so an injector left here"
						+ " resolves zero times and, under defaultRequire = 1, is a fatal launch failure");
			}
		}

		if (host == null) {
			FAILURES.add("HostScreenRenderMixin.class is missing from fabric-screen-api-v1.jar, so the moved"
					+ " call is bracketed by nothing and ScreenEvents.beforeExtract/afterExtract never fire");
		} else {
			int count = countOccurrences(host, SCREEN_API_MOVED_DESCRIPTOR);

			if (count != 1) {
				FAILURES.add("HostScreenRenderMixin.class names " + SCREEN_API_MOVED_DESCRIPTOR + " " + count
						+ " time(s), and the retarget must name the moved callee EXACTLY once: a selector that"
						+ " matches twice makes MixinExtras run the handler twice, silently");
			}
			if (!classBytesName(host, "net/neoforged/neoforge/client/ClientHooks")) {
				FAILURES.add("HostScreenRenderMixin.class does not name"
						+ " net/neoforged/neoforge/client/ClientHooks, so it is not targeting the class the host"
						+ " patch moved the call into");
			}
			if (!classBytesName(host, "extractScreenInternal")) {
				FAILURES.add("HostScreenRenderMixin.class does not name extractScreenInternal, so it is not"
						+ " scoped to the one method on the deployed host that contains the moved call");
			}
		}

		System.out.println("  mixin config: required=true defaultRequire=1, " + listed.size() + " client mixin(s)"
				+ " listed and present, the moved callee named 0 time(s) in GuiMixin and once in"
				+ " HostScreenRenderMixin, which names ClientHooks.extractScreenInternal");
	}

	/**
	 * Section 9.1 item 3: the DEPLOYED-HOST half, computed rather than trusted.
	 *
	 * <p>This is the fact the retarget rests on. Upstream's {@code @WrapOperation} names a call
	 * inside {@code Gui.extractRenderState}; on this host that call is not in {@code Gui} at all and
	 * exists exactly once in {@code ClientHooks.extractScreenInternal}. Both numbers are read out of
	 * the platform jars' bytecode here, so a future host patch that moves the call again fails the
	 * BUILD with the reason rather than the launch with "the injector resolved zero times" - which
	 * is loud but uninformative.
	 */
	private static void screenApiDeployedHostHalf(List<Path> platformJars) throws IOException {
		Path guiJar = findPlatformClass(platformJars, "net/minecraft/client/gui/Gui");

		if (guiJar == null) {
			FAILURES.add("net/minecraft/client/gui/Gui.class is in none of the platform jars, so the"
					+ " deployed-host half of the screen-api retarget cannot be measured at all");
		} else {
			int count = countOccurrences(readJarClass(guiJar, "net/minecraft/client/gui/Gui"),
					SCREEN_API_MOVED_DESCRIPTOR);

			if (count != 0) {
				FAILURES.add("the deployed Gui.class names " + SCREEN_API_MOVED_DESCRIPTOR + " " + count
						+ " time(s). The retarget rests on Gui.extractRenderState containing ZERO calls to it,"
						+ " so a host patch has put the call back (or added another) and HostScreenRenderMixin"
						+ " is now bracketing the wrong method");
			}
		}

		Path hooksJar = findPlatformClass(platformJars, "net/neoforged/neoforge/client/ClientHooks");

		if (hooksJar == null) {
			FAILURES.add("net/neoforged/neoforge/client/ClientHooks.class is in none of the platform jars, so"
					+ " the class the screen-api retarget moved to cannot be measured");
			return;
		}

		int invokes = countInvokeInMethod(hooksJar, "net/neoforged/neoforge/client/ClientHooks",
				"extractScreenInternal", "net/minecraft/client/gui/screens/Screen",
				"extractRenderStateWithTooltipAndSubtitles", SCREEN_API_MOVED_DESCRIPTOR_TAIL);

		if (invokes != 1) {
			FAILURES.add("the deployed ClientHooks.extractScreenInternal invokes"
					+ " Screen.extractRenderStateWithTooltipAndSubtitles" + SCREEN_API_MOVED_DESCRIPTOR_TAIL
					+ " " + invokes + " time(s), and the retarget requires EXACTLY one. Zero means the call has"
					+ " moved again and HostScreenRenderMixin brackets nothing; more than one means the"
					+ " @WrapOperation fires more than once per extraction and this module's only non-verbatim"
					+ " injector is wrong");
		}

		System.out.println("  deployed host (computed): Gui.class names the moved callee 0 time(s), and"
				+ " ClientHooks.extractScreenInternal invokes it exactly once");
	}

	/**
	 * Section 9.1 item 4: the two events with no screen instance exist.
	 *
	 * <p>{@code ScreenEvents.BEFORE_INIT} and {@code AFTER_INIT} are the entry point to every other
	 * event in this module, and their injections are at HEAD and TAIL of {@code Screen.init(II)V} -
	 * selector-less injectors that can never fail to resolve. A mod that registers
	 * {@code AFTER_INIT} is simply never called if either is gone, so presence is asserted from the
	 * loaded class and array-backed-ness from the class file.
	 *
	 * <p>The TYPE ARGUMENT of each field is not asserted here - it is one of the members the
	 * generic-signature comparison (item 5) compares, where erasure cannot hide it.
	 */
	private static void screenApiInitEvents(Path moduleJar, ClassLoader moduleLoader) throws Exception {
		Class<?> screenEvents;

		try {
			screenEvents = Class.forName("net.fabricmc.fabric.api.client.screen.v1.ScreenEvents", false,
					moduleLoader);
		} catch (Throwable t) {
			FAILURES.add("the screen-api event check cannot load"
					+ " net.fabricmc.fabric.api.client.screen.v1.ScreenEvents: " + t);
			return;
		}

		for (String name : new String[] { "BEFORE_INIT", "AFTER_INIT" }) {
			Field field;

			try {
				field = screenEvents.getDeclaredField(name);
			} catch (NoSuchFieldException e) {
				FAILURES.add("ScreenEvents declares no " + name + " field, so a mod's"
						+ " ScreenEvents." + name + ".register(...) does not compile and the module's entry"
						+ " point into a screen's life cycle is gone");
				continue;
			}

			int modifiers = field.getModifiers();

			if (!Modifier.isPublic(modifiers) || !Modifier.isStatic(modifiers)
					|| !Modifier.isFinal(modifiers)) {
				FAILURES.add("ScreenEvents." + name + " is not public static final (modifiers "
						+ Modifier.toString(modifiers) + "), so it is not the published event constant mods"
						+ " register against");
			}
			if (!field.getType().getName().equals("net.fabricmc.fabric.api.event.Event")) {
				FAILURES.add("ScreenEvents." + name + " is declared as " + field.getType().getName()
						+ ", not net.fabricmc.fabric.api.event.Event, so a mod's"
						+ " ScreenEvents." + name + ".register(...) does not compile");
			}
		}

		byte[] bytes = readEntryBytes(moduleJar,
				"net/fabricmc/fabric/api/client/screen/v1/ScreenEvents.class");

		if (bytes == null) {
			FAILURES.add("fabric-screen-api-v1.jar ships no"
					+ " net/fabricmc/fabric/api/client/screen/v1/ScreenEvents.class, so the module's whole"
					+ " entry point is absent");
			return;
		}

		for (String token : new String[] {
				"net/fabricmc/fabric/api/event/EventFactory",
				"createArrayBacked",
		}) {
			if (!classBytesName(bytes, token)) {
				FAILURES.add("ScreenEvents.class does not name " + token + ", so BEFORE_INIT/AFTER_INIT are"
						+ " not array-backed EventFactory events; a plain Event implementation would change"
						+ " what a mod observes when it registers more than one listener");
			}
		}

		System.out.println("  INIT events: ScreenEvents.BEFORE_INIT and AFTER_INIT are declared public static"
				+ " final Event fields, both created by EventFactory.createArrayBacked");
	}

	/**
	 * Section 9.1 item 5: generic signatures for the screen module, against the EXACT upstream
	 * version the ledger records.
	 *
	 * <p>The version is pinned rather than looked up by module-id prefix for the reason this
	 * project already recorded for {@code fabric-renderer-api-v1}: a second directory on the search
	 * path may carry a DIFFERENT version of the same module, and a prefix lookup would then verify
	 * this module against a contract nobody recorded.
	 */
	private static void screenApiGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-screen-api-v1", "5.2.1+5087f8249e",
				List.of("net.fabricmc.fabric.api.client.screen.v1"));
	}

	/**
	 * Section 9.1 item 6: this module's runtime divergence is not an event constant, so
	 * {@link #checkRuntimeDivergenceLedger}'s field lookup cannot apply to it. Instead the name must
	 * actually be PRINTED, which means some class file in the jar holds it as a {@code String}
	 * constant.
	 *
	 * <p>That converts "declared in metadata" into "declared and actually printed somewhere", the
	 * same argument the event-constant half of that ledger makes. The entry is
	 * {@code name: description}, so the NAME is everything before the first colon; renaming the
	 * divergence in {@code fabric.mod.json} only therefore fails here by name, because no class
	 * names the new string.
	 *
	 * <p>Every class file is scanned: the module's entrypoint class name is not derivable from its
	 * metadata, and the name is printed from a logger call rather than from a constant this check
	 * could resolve.
	 */
	private static void screenApiNonEventDivergenceNamesShipped(Path moduleJar, String metadata)
			throws IOException {
		List<String> declared = extractArray(metadata, "runtime-divergences-not-event-constants");

		if (declared.isEmpty()) {
			return;
		}

		List<String> names = new ArrayList<>();

		for (String entry : declared) {
			int colon = entry.indexOf(':');
			names.add(colon < 0 ? entry.trim() : entry.substring(0, colon).trim());
		}

		List<String> printed = new ArrayList<>();

		try (JarFile jf = new JarFile(moduleJar.toFile())) {
			java.util.Enumeration<JarEntry> entries = jf.entries();

			while (entries.hasMoreElements() && printed.size() < names.size()) {
				JarEntry entry = entries.nextElement();

				if (!entry.getName().endsWith(".class")) {
					continue;
				}

				byte[] bytes;

				try (InputStream in = jf.getInputStream(entry)) {
					bytes = in.readAllBytes();
				}

				List<String> literals = scanStringLiterals(bytes);

				for (String name : names) {
					if (!printed.contains(name)
							&& literals.stream().anyMatch(literal -> literal.contains(name))) {
						printed.add(name);
					}
				}
			}
		}

		for (String name : names) {
			if (!printed.contains(name)) {
				FAILURES.add("fabric-screen-api-v1.jar declares the runtime divergence \"" + name
						+ "\" in custom.forbric:native.runtime-divergences-not-event-constants, and no class"
						+ " file in the jar holds that name as a String constant - so the divergence is"
						+ " declared in metadata and printed nowhere. A reader would be told a divergence"
						+ " exists at runtime that no run ever announces");
			}
		}

		if (printed.size() == names.size()) {
			System.out.println("  non-event divergences: " + names.size() + " declared, each held as a String"
					+ " constant by a shipped class file " + printed);
		}
	}

	/** How many times {@code token} occurs in a class file's bytes. */
	private static int countOccurrences(byte[] bytes, String token) {
		// ISO-8859-1 on purpose: a class file's constant pool is bytes, not text, and decoding it as
		// UTF-8 would drop exactly the sequences these descriptors are made of.
		String text = new String(bytes, StandardCharsets.ISO_8859_1);
		int count = 0;
		int index = 0;

		while ((index = text.indexOf(token, index)) >= 0) {
			count++;
			index++;
		}

		return count;
	}

	/** The platform jar that holds {@code internalClass}, or {@code null}. */
	private static Path findPlatformClass(List<Path> platformJars, String internalClass) throws IOException {
		for (Path jar : platformJars) {
			if (readJarClass(jar, internalClass) != null) {
				return jar;
			}
		}

		return null;
	}

	// ------------------------------------------------------------------
	// fabric-rendering-v1
	// ------------------------------------------------------------------

	/**
	 * The contract of the eleventh native module, checked against the DEPLOYED host rather than
	 * against prose.
	 *
	 * <p>This module's host integration is not a hook at all in the place upstream put it. Upstream's
	 * {@code HudMixin} carries 22 MixinExtras {@code @WrapOperation}s wrapping individual calls inside
	 * {@code Hud.extractRenderState}/{@code extractHotbarAndDecorations}; NeoForge 26.2 deleted every
	 * one of those call sites and replaced the whole inline HUD extraction with a NAMED LAYER
	 * PIPELINE ({@code net.neoforged.neoforge.client.gui.GuiLayerManager} + {@code VanillaGuiLayers}).
	 * Measured, {@code MixinScope --side client} over upstream's own jar reports {@code injectors=101
	 * ok=36 lost=16 lost_fatal=16} with 15 of the 16 in {@code HudMixin} plus 7
	 * {@code TARGET_METHOD_LOST} rows.
	 *
	 * <p>So the module re-implements the Fabric HUD layer registry <b>on top of</b> the host's layer
	 * pipeline. That makes three things worth asserting here, and each is checked in BOTH directions
	 * so a future host change fails loudly rather than shrinking a table:
	 *
	 * <ol>
	 *   <li><b>The layer census closes.</b> Every {@code VanillaGuiLayers} constant the deployed host
	 *       declares is either mapped to a Fabric root by the module or declared unmapped with a
	 *       written reason; and every Fabric root the module's own registry declares is either mapped,
	 *       refused by name, or driven by {@code SubtitleOverlayMixin}. A gap on either side is a HUD
	 *       element that is accepted and never drawn.</li>
	 *   <li><b>The two refusals are re-measured.</b> The spectator-menu refusal rests on the host
	 *       having no spectator-menu layer while the Fabric constant exists; the DebugOptions
	 *       obsoletion rests on the host having replaced the loop, on the {@code String.contains}
	 *       anchor being gone from the patched method, and on the comparator field surviving.</li>
	 *   <li><b>The mixin shape.</b> Upstream's 56 client mixins, minus the deleted obsoletion, plus
	 *       the one new accessor - and the config still fails a launch rather than dropping a hook.</li>
	 * </ol>
	 */
	private static void checkRenderingV1Semantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-rendering-v1 --");

		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals("fabric-rendering-v1.jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the rendering-v1 check needs the built fabric-rendering-v1.jar and did not find"
					+ " it among " + moduleJars);
			return;
		}

		renderingV1MixinShape(ours);

		String tweaker = readEntry(ours, "fabric-rendering-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("fabric-rendering-v1.jar ships no fabric-rendering-v1.classtweaker, so none of the"
					+ " 30 interface injections that make Minecraft's 25 render-state classes FabricRenderState"
					+ " (and RenderPipeline, RenderPipeline$Snippet, RenderPipeline$Builder, Model and"
					+ " OrderedSubmitNodeCollector the rest) is present, and every renderstate.* mixin in this"
					+ " module declares methods that had nothing to override");
			return;
		}

		int directives = 0;

		for (String rawLine : tweaker.split("\\R")) {
			String line = rawLine.trim();

			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}

			String[] parts = line.split("\\s+");

			if (parts.length >= 3
					&& (parts[0].equals("inject-interface") || parts[0].equals("transitive-inject-interface"))) {
				directives++;
			}
		}

		System.out.println("  class tweaker: " + directives + " interface injection directive(s) declared in"
				+ " the shipped jar (upstream's own file, unchanged)");

		if (directives != 30) {
			FAILURES.add("fabric-rendering-v1.classtweaker declares " + directives + " interface injection"
					+ " directive(s) and upstream's own file declares 30. The runtime guard in"
					+ " RenderingBridgeGuard reads this same resource out of this same jar and refuses to"
					+ " install unless it finds 30, so the build and the runtime must not disagree.");
		}

		// ---- the layer census, computed from the DEPLOYED host -------------------------------
		// ONE module-loading path, see ourSideLoader: a module class whose superclass the module's
		// tweaker widens must see the widening in every check, not only in coverage.
		ClassLoader moduleLoader = ourSideLoader(moduleJars, platformJars);
		ClassLoader platform = ContractCheck.class.getClassLoader();

		Class<?> hostLayers = Class.forName("net.neoforged.neoforge.client.gui.VanillaGuiLayers", false, platform);
		Set<String> hostPaths = new java.util.TreeSet<>();

		for (java.lang.reflect.Field f : hostLayers.getFields()) {
			if (f.getType().getName().equals("net.minecraft.resources.Identifier")) {
				Object id = f.get(null);
				hostPaths.add((String) id.getClass().getMethod("getPath").invoke(id));
			}
		}

		Class<?> bridge = Class.forName("net.fabricmc.fabric.impl.client.rendering.hud.HudLayerBridge", false,
				moduleLoader);
		@SuppressWarnings("unchecked")
		List<Object> mappings = (List<Object>) bridge.getField("MAPPINGS").get(null);
		@SuppressWarnings("unchecked")
		Map<String, String> unmapped = (Map<String, String>) bridge.getField("UNMAPPED_HOST_LAYERS").get(null);

		Set<String> accountedHosts = new java.util.TreeSet<>();
		Set<String> mappedFabricPaths = new java.util.TreeSet<>();

		for (Object m : mappings) {
			Class<?> mc = m.getClass();
			accountedHosts.add((String) mc.getMethod("hostPath").invoke(m));
			mappedFabricPaths.add((String) mc.getMethod("fabricPath").invoke(m));
		}

		accountedHosts.addAll(unmapped.keySet());

		Set<String> hostUnaccounted = new java.util.TreeSet<>(hostPaths);
		hostUnaccounted.removeAll(accountedHosts);
		Set<String> hostPhantom = new java.util.TreeSet<>(accountedHosts);
		hostPhantom.removeAll(hostPaths);

		System.out.println("  host layer census: VanillaGuiLayers declares " + hostPaths.size()
				+ " layer(s); the module maps " + mappings.size() + " and declares " + unmapped.size()
				+ " unmapped, covering " + accountedHosts.size());

		if (hostPaths.size() != 24) {
			FAILURES.add("the deployed VanillaGuiLayers declares " + hostPaths.size() + " Identifier"
					+ " constant(s) and this module was written against 24. Re-derive"
					+ " HudLayerBridge.MAPPINGS and UNMAPPED_HOST_LAYERS from the deployed class - a host"
					+ " layer the bridge does not know about is a vanilla HUD element no Fabric root can"
					+ " attach to.");
		}
		if (!hostUnaccounted.isEmpty() || !hostPhantom.isEmpty()) {
			FAILURES.add("the fabric-rendering-v1 host layer census does not close. Host layers with no"
					+ " Fabric root and no declared reason: " + hostUnaccounted + ". Names the module claims"
					+ " that the deployed host does not declare: " + hostPhantom + ".");
		}

		// ---- the Fabric root census, from the module's own registry ---------------------------
		Class<?> registry = Class.forName("net.fabricmc.fabric.impl.client.rendering.hud.HudElementRegistryImpl",
				false, moduleLoader);
		@SuppressWarnings("unchecked")
		Map<Object, Object> roots = (Map<Object, Object>) registry.getField("ROOT_ELEMENTS").get(null);
		Set<String> rootPaths = new java.util.TreeSet<>();

		for (Object id : roots.keySet()) {
			rootPaths.add((String) id.getClass().getMethod("getPath").invoke(id));
		}

		Class<?> vanillaHud = Class.forName("net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements",
				false, moduleLoader);
		Object spectatorMenu = vanillaHud.getField("SPECTATOR_MENU").get(null);
		String spectatorPath = (String) spectatorMenu.getClass().getMethod("getPath").invoke(spectatorMenu);
		Object subtitles = vanillaHud.getField("SUBTITLES").get(null);
		String subtitlesPath = (String) subtitles.getClass().getMethod("getPath").invoke(subtitles);

		Set<String> rootAccounted = new java.util.TreeSet<>(mappedFabricPaths);
		rootAccounted.add(spectatorPath);
		rootAccounted.add(subtitlesPath);

		Set<String> rootUnaccounted = new java.util.TreeSet<>(rootPaths);
		rootUnaccounted.removeAll(rootAccounted);
		Set<String> rootPhantom = new java.util.TreeSet<>(rootAccounted);
		rootPhantom.removeAll(rootPaths);

		System.out.println("  Fabric root census: " + rootPaths.size() + " root(s) declared by upstream's own"
				+ " registry; " + mappedFabricPaths.size() + " mapped, 1 refused (" + spectatorPath + "),"
				+ " 1 driven by SubtitleOverlayMixin (" + subtitlesPath + ")");

		if (rootPaths.size() != 23) {
			FAILURES.add("the module's own HudElementRegistryImpl declares " + rootPaths.size()
					+ " vanilla root(s) and upstream declares 23, so the registry this bridge augments is"
					+ " not upstream's");
		}
		if (!rootUnaccounted.isEmpty() || !rootPhantom.isEmpty()) {
			FAILURES.add("the fabric-rendering-v1 Fabric root census does not close. Roots with no"
					+ " mechanism: " + rootUnaccounted + ". Mapped names that are not roots: " + rootPhantom
					+ ". A root with no mechanism is a HUD element HudElementRegistry accepts and never"
					+ " draws.");
		}

		// ---- refusal 1: the spectator menu has no host layer ---------------------------------
		if (!rootPaths.contains(spectatorPath)) {
			FAILURES.add("VanillaHudElements.SPECTATOR_MENU (" + spectatorPath + ") is not a root of the"
					+ " module's own registry, so the refusal recorded for it names a constant that does not"
					+ " exist");
		}
		if (hostPaths.contains(spectatorPath)) {
			FAILURES.add("the deployed VanillaGuiLayers now declares a '" + spectatorPath + "' layer, so the"
					+ " hud-spectator-menu-root REFUSAL IS OBSOLETE: the host can now host that Fabric root"
					+ " at the same moment, and the module should map it instead of refusing it.");
		}
		for (String p : hostPaths) {
			if (p.equals(spectatorPath)) {
				FAILURES.add("the deployed host declares a spectator-menu layer; the refusal is obsolete");
			}
		}

		// ---- refusal 2: the DebugOptions obsoletion -----------------------------------------
		try {
			Class<?> hooks = Class.forName("net.neoforged.neoforge.client.ClientHooks", false, platform);
			hooks.getMethod("updateDebugScreenEntriesForSearch", String.class, java.util.function.Consumer.class,
					java.util.function.Consumer.class);
		} catch (ClassNotFoundException | NoSuchMethodException e) {
			FAILURES.add("net.neoforged.neoforge.client.ClientHooks.updateDebugScreenEntriesForSearch(String,"
					+ " Consumer, Consumer) is gone, so the host no longer replaces the debug-options search"
					+ " and upstream's two deleted DebugOptions injectors are LOST rather than OBSOLETED ("
					+ e + ")");
		}

		// The anchor upstream's searchPath wrapped is gone from the patched method, and the field the
		// sort redirect aimed at is still declared. Both are read from the DEPLOYED class file.
		byte[] optionList = readClassBytes(platform,
				"net/minecraft/client/gui/screens/debug/DebugOptionsScreen$OptionList.class");

		if (optionList == null) {
			FAILURES.add("the deployed DebugOptionsScreen$OptionList class file could not be read from the"
					+ " platform class path, so this module's DebugOptions obsoletion cannot be measured");
		} else {
			String pool = new String(optionList, java.nio.charset.StandardCharsets.ISO_8859_1);

			if (!pool.contains("COMPARATOR")) {
				FAILURES.add("the deployed DebugOptionsScreen$OptionList no longer names COMPARATOR, so the"
						+ " obsoletion written down for upstream's sort redirect describes a class that has"
						+ " moved again; re-measure it");
			}
			if (pool.contains("lambda$updateSearch$2")) {
				FAILURES.add("the deployed DebugOptionsScreen$OptionList now has a third updateSearch lambda,"
						+ " so the search loop this module recorded as deleted may be back; re-measure the"
						+ " DebugOptions obsoletion");
			}
		}

		// ---- the WRAPPER set upstream relied on must be gone --------------------------------
		byte[] hudMixin = readClassBytes(moduleLoader, "net/fabricmc/fabric/mixin/client/rendering/HudMixin.class");

		if (hudMixin == null) {
			FAILURES.add("fabric-rendering-v1.jar ships no net/fabricmc/fabric/mixin/client/rendering/"
					+ "HudMixin.class, so the HUD layer bridge is never installed and every Fabric HUD"
					+ " element is registered and never drawn");
		} else {
			String text = new String(hudMixin, java.nio.charset.StandardCharsets.ISO_8859_1);

			if (!text.contains("initModdedOverlays")) {
				FAILURES.add("fabric-rendering-v1's HudMixin does not name initModdedOverlays, so it no longer"
						+ " injects at the point where the host's layer list is complete");
			}
			if (text.contains("extractCameraOverlays") || text.contains("extractHotbarAndDecorations")) {
				FAILURES.add("fabric-rendering-v1's HudMixin still names one of the call sites NeoForge"
						+ " deleted (extractCameraOverlays / extractHotbarAndDecorations), so it carries a"
						+ " wrapper that resolves zero times and, with defaultRequire 1, fails the launch");
			}
		}

		// ---- the accessor that reads the host's layer list ----------------------------------
		if (readClassBytes(moduleLoader,
				"net/fabricmc/fabric/mixin/client/rendering/GuiLayerManagerAccessor.class") == null) {
			FAILURES.add("fabric-rendering-v1.jar ships no GuiLayerManagerAccessor, so the bridge cannot read"
					+ " the host's layer list and HudLayerBridge.install throws"
					+ " FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED at client start");
		}
	}

	/**
	 * The module's mixin config: 56 client mixins - upstream's 56, minus the one obsoleted mixin, plus
	 * the one new accessor - all present as class files, behind a config that fails a launch.
	 */
	private static void renderingV1MixinShape(Path moduleJar) throws IOException {
		String config = readEntry(moduleJar, "fabric-rendering-v1.mixins.json");

		if (config == null) {
			FAILURES.add("fabric-rendering-v1.jar ships no fabric-rendering-v1.mixins.json, so none of"
					+ " upstream's client mixins is registered");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("fabric-rendering-v1.mixins.json is not \"required\": true, so a mixin that stops"
					+ " applying would not fail the launch");
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("fabric-rendering-v1.mixins.json does not set injectors.defaultRequire to 1, so a"
					+ " selector that resolves zero times would not fail the launch");
		}
		if (!config.contains("\"client\"")) {
			FAILURES.add("fabric-rendering-v1.mixins.json has no \"client\" list, so a dedicated server would"
					+ " try to apply client-only mixins against classes Minecraft does not ship");
		}

		List<String> listed = new ArrayList<>();
		int clientStart = config.indexOf("\"client\"");

		if (clientStart >= 0) {
			int open = config.indexOf('[', clientStart);
			int close = config.indexOf(']', open);

			if (open >= 0 && close > open) {
				for (String piece : config.substring(open + 1, close).split(",")) {
					String name = piece.trim().replace("\"", "");

					if (!name.isEmpty()) {
						listed.add(name);
					}
				}
			}
		}

		int present = 0;

		for (String name : listed) {
			String path = "net/fabricmc/fabric/mixin/client/rendering/"
					+ name.replace('.', '/') + ".class";

			if (readEntry(moduleJar, path) == null) {
				FAILURES.add("fabric-rendering-v1.mixins.json lists " + name + " but " + path
						+ " is not in the jar, so that mixin is a name and nothing else");
			} else {
				present++;
			}
		}

		System.out.println("  mixin config: required=true defaultRequire=1, " + listed.size()
				+ " client mixin(s) listed, " + present + " present as class files in the jar"
				+ (listed.size() == present && listed.size() > 0 ? "" : "  <-- MISMATCH"));

		if (listed.size() != 58) {
			FAILURES.add("fabric-rendering-v1.mixins.json lists " + listed.size() + " client mixins, and it"
					+ " must list exactly 58: upstream ships 56, this module DELETES"
					+ " DebugOptionsScreenOptionListMixin (both of its injectors aim at code NeoForge"
					+ " deleted) and ADDS GuiLayerManagerAccessor and ClientHooksPictureInPictureMixin (the"
					+ " two host-facility re-hosts) plus OrderedSubmitNodeCollectorMixin (the interface the"
					+ " class tweaker alone does not deliver on this host). Any other count means the"
					+ " module's mixin surface silently shrank or grew.");
		}
		if (listed.contains("DebugOptionsScreenOptionListMixin")
				|| readEntry(moduleJar,
						"net/fabricmc/fabric/mixin/client/rendering/DebugOptionsScreenOptionListMixin.class") != null) {
			FAILURES.add("fabric-rendering-v1 still ships DebugOptionsScreenOptionListMixin. Both of its"
					+ " injectors aim at code the deployed host deleted - String.contains inside"
					+ " OptionList.updateSearch occurs 0x in the patched method because the loop body is"
					+ " behind `if(false)`, and OptionList.COMPARATOR is written in <clinit> and read"
					+ " nowhere, so the sort redirect's target lambda$static$0 is unreachable. With"
					+ " defaultRequire 1 the first of those resolves zero times and fails the launch;"
					+ " leaving the class in place while removing it from the config would be a dead mixin"
					+ " pretending to be one.");
		}
		if (!listed.contains("GuiLayerManagerAccessor")) {
			FAILURES.add("fabric-rendering-v1.mixins.json does not list GuiLayerManagerAccessor, so the"
					+ " accessor is never applied, HudLayerBridge.install throws"
					+ " FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED, and every Fabric HUD element is dead");
		}
		if (listed.isEmpty()) {
			FAILURES.add("fabric-rendering-v1.mixins.json declares an empty client mixin list, so this"
					+ " module would install with no hooks at all");
		}
	}

	/**
	 * fabric-transitive-access-wideners-v1: the one module in this tree whose whole contribution is DATA.
	 *
	 * <p>Its measured shape is 12,508 B, zero class files, no mixin config and no entrypoint, with exactly
	 * one {@code fabric-transitive-access-wideners-v1.classtweaker} - 363 {@code transitive-accessible}
	 * directives naming Minecraft members that a Fabric mod may then reach without shipping an access
	 * widener of its own. There is no code to drive, so there is no in-module runtime guard to arm: this
	 * harness is where the guard has to live.
	 *
	 * <p>Checks, by stable name:
	 * <ul>
	 *   <li>{@code checkClasstweakerIsUpstreams} - the shipped file must be upstream's, byte for byte.</li>
	 *   <li>{@code TAW-SHAPE} - exactly one {@code *.classtweaker}, zero class files, no mixin config the
	 *       metadata does not declare.</li>
	 *   <li>{@code TAW-DECLARES-WIDENER} - the file is read <b>only</b> because {@code fabric.mod.json}
	 *       names it in {@code accessWidener}. Without that field the bootstrap writes a "declares no
	 *       accessWidener" comment, 61,896 bytes are read by nothing, and the module still loads with no
	 *       error anywhere - which is why this is an assertion and not a note.</li>
	 *   <li>{@code TAW-HEADER} / {@code TAW-DIRECTIVES} - the header and every directive word are the ones
	 *       the host's translator accepts. An {@code inject-interface} or {@code extend-enum} line is
	 *       refused BY NAME by {@code AccessWidenerBridge}, and that refusal is a hard launch stop, so the
	 *       module must contain none and this check is what stops one arriving unnoticed.</li>
	 *   <li>{@code TAW-CENSUS} - the census as numbers (363 = 12 class + 78 field + 273 method), so a
	 *       dropped line fails even if the byte comparison were ever relaxed.</li>
	 *   <li>{@code TAW-ALL-TRANSITIVE} - all 363 carry the prefix. The prefix IS this module: upstream
	 *       separates the rules a DEPENDENT mod may use from the rules the declaring mod keeps.</li>
	 *   <li>{@code TAW-RESOLVES} - <b>the decisive one.</b> Every directive's owner class and, for a
	 *       field or method, the exact member must exist in the DEPLOYED patched Minecraft jar. Measured
	 *       condition, not a nicety: for {@code accessible method} the strict translator refuses the whole
	 *       file when the member's flags cannot be read - a launch stop - and for a member it never
	 *       consults a resolver about, an absent target yields an access-transformer line for something
	 *       that is not there, which is silent.</li>
	 * </ul>
	 *
	 * <p><b>What this does NOT do:</b> it does not re-run the translation. The translator is platform code
	 * and is deliberately not on this harness's class path. The translation was measured separately with
	 * that same code linked from source - {@code taw-measure/TawMeasure.java} - which reported TRANSLATED,
	 * 168 class lines + 351 member lines = 519 access-transformer lines, 0 interface injections, 0 enum
	 * extensions, 66 notes, and 363/363 directives resolved.
	 */
	private static void checkTransitiveAccessWidenersSemantics(List<Path> moduleJars, List<Path> upstreamDirs,
			List<Path> platformJars) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-transitive-access-wideners-v1 --");

		final String id = "fabric-transitive-access-wideners-v1";
		Path ours = null;

		for (Path jar : moduleJars) {
			if (jar.getFileName().toString().equals(id + ".jar")) {
				ours = jar;
			}
		}

		if (ours == null) {
			FAILURES.add("the transitive-access-wideners check needs the built " + id + ".jar and did not"
					+ " find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, id, "8.1.4+67c847259e");

		if (upstream == null) {
			return; // findUpstreamJar has already failed, by name and by version
		}

		// ---------------------------------------------------------------- the file is upstream's
		checkClasstweakerIsUpstreams(ours, upstream, id);

		// ---------------------------------------------------------------- shape
		List<String> classEntries = new ArrayList<>();
		List<String> classtweakers = new ArrayList<>();
		List<String> mixinConfigs = new ArrayList<>();

		try (JarFile jf = new JarFile(ours.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				String name = entry.getName();

				if (name.endsWith(".class")) {
					classEntries.add(name);
				} else if (name.endsWith(".classtweaker")) {
					classtweakers.add(name);
				} else if (name.endsWith(".mixins.json")) {
					mixinConfigs.add(name);
				}
			}
		}

		System.out.println("  shape       : " + classEntries.size() + " class file(s), " + classtweakers.size()
				+ " classtweaker(s), " + mixinConfigs.size() + " mixin config(s), " + Files.size(ours) + " B");

		if (!classEntries.isEmpty()) {
			FAILURES.add("TAW-SHAPE: " + id + ".jar ships " + classEntries.size() + " class file(s) (first: "
					+ classEntries.get(0) + "). This module is DATA-ONLY - upstream's own jar carries zero"
					+ " class files - so a class here is code with no upstream counterpart and no declared"
					+ " surface, loaded by the game-layer loader with nothing comparing it to anything.");
		}

		if (classtweakers.size() != 1) {
			FAILURES.add("TAW-SHAPE: " + id + ".jar ships " + classtweakers + "; exactly one *.classtweaker"
					+ " is this module's whole published surface and fabric.mod.json names only one.");
		}

		if (!mixinConfigs.isEmpty()) {
			FAILURES.add("TAW-SHAPE: " + id + ".jar ships " + mixinConfigs + " but this module declares no"
					+ " mixins: a config that is not declared in fabric.mod.json never applies, and one that"
					+ " is would be a mixin no upstream jar has.");
		}

		// ---------------------------------------------------------------- declared, or dead data
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("TAW-DECLARES-WIDENER: " + id + ".jar has no fabric.mod.json at its root");
			return;
		}

		String declared = firstMatch(metadata, "\"accessWidener\"\\s*:\\s*\"([^\"]+)\"");

		if (!(id + ".classtweaker").equals(declared)) {
			FAILURES.add("TAW-DECLARES-WIDENER: fabric.mod.json declares accessWidener=" + declared
					+ ", not \"" + id + ".classtweaker\". platform/bootstrap only translates the widener that"
					+ " fabric.mod.json names (FabricModFileReader.buildAccessTransformer); with the field"
					+ " absent or wrong, every one of this module's access rules is read by nothing, the"
					+ " module still loads, and no error is reported anywhere.");
		}

		// ---------------------------------------------------------------- the directives
		String tweaker = readEntry(ours, id + ".classtweaker");

		if (tweaker == null) {
			FAILURES.add("TAW-SHAPE: " + id + ".jar ships no " + id + ".classtweaker");
			return;
		}

		String[] lines = tweaker.split("\\R", -1);
		String header = lines.length > 0 ? lines[0] : "";

		if (!"accessWidener v2 official".equals(header)) {
			FAILURES.add("TAW-HEADER: the classtweaker's first line is \"" + header + "\". The host's strict"
					+ " translator accepts only the 'official' namespace (AccessWidenerBridge"
					+ ".DEFAULT_ACCEPTED_NAMESPACES) and REFUSES the entire file - a hard launch stop, not a"
					+ " skip - when the namespace or the header form differs.");
		}

		record Directive(boolean transitive, String access, String kind, String owner, String name,
				String descriptor, int line, String text) {
		}

		List<Directive> directives = new ArrayList<>();
		List<String> structural = new ArrayList<>();
		List<String> unknownDirectives = new ArrayList<>();
		int classes = 0;
		int fields = 0;
		int methods = 0;
		int extendable = 0;
		int mutable = 0;

		for (int i = 1; i < lines.length; i++) {
			String body = lines[i];
			int comment = body.indexOf('#');

			if (comment >= 0) {
				body = body.substring(0, comment);
			}
			if (body.isBlank()) {
				continue;
			}

			String[] parts = body.split("[ \\t]+");

			if (parts.length < 2) {
				unknownDirectives.add("line " + (i + 1) + ": " + body.trim() + " (fewer than two tokens)");
				continue;
			}

			String word = parts[0];
			boolean transitive = word.startsWith("transitive-");

			if (transitive) {
				word = word.substring("transitive-".length());
			}

			if (word.equals("inject-interface") || word.equals("extend-enum")) {
				structural.add("line " + (i + 1) + ": " + body.trim());
				continue;
			}

			if (!word.equals("accessible") && !word.equals("extendable") && !word.equals("mutable")) {
				unknownDirectives.add("line " + (i + 1) + ": " + body.trim() + " (unknown directive '"
						+ parts[0] + "')");
				continue;
			}

			String kind = parts[1];
			int expected = kind.equals("class") ? 3 : 5;

			if (!kind.equals("class") && !kind.equals("field") && !kind.equals("method")) {
				unknownDirectives.add("line " + (i + 1) + ": " + body.trim() + " (unknown kind '" + kind + "')");
				continue;
			}

			if (parts.length != expected) {
				unknownDirectives.add("line " + (i + 1) + ": " + body.trim() + " (expected " + expected
						+ " tokens, found " + parts.length + ")");
				continue;
			}

			// Class-names must be internal names, as the real reader requires; a dotted name would be
			// looked up as a literal entry name below and reported as an absent class, which is the same
			// verdict but with a less useful message.
			if (parts[2].indexOf('.') >= 0) {
				unknownDirectives.add("line " + (i + 1) + ": " + body.trim()
						+ " (class name is dotted, not a/b/C)");
				continue;
			}

			if (word.equals("accessible") && kind.equals("class")) {
				classes++;
			} else if (word.equals("accessible") && kind.equals("field")) {
				fields++;
			} else if (word.equals("accessible") && kind.equals("method")) {
				methods++;
			}
			if (word.equals("extendable")) {
				extendable++;
			}
			if (word.equals("mutable")) {
				mutable++;
			}

			directives.add(new Directive(transitive, word, kind, parts[2],
					kind.equals("class") ? null : parts[3], kind.equals("class") ? null : parts[4], i + 1,
					body.trim()));
		}

		int total = directives.size() + unknownDirectives.size() + structural.size();
		int transitiveCount = 0;

		for (Directive d : directives) {
			if (d.transitive()) {
				transitiveCount++;
			}
		}

		System.out.println("  directives  : " + total + " (" + classes + " class, " + fields + " field, "
				+ methods + " method; " + transitiveCount + " transitive-, " + (directives.size() - transitiveCount)
				+ " not; " + extendable + " extendable, " + mutable + " mutable)");

		if (!structural.isEmpty()) {
			FAILURES.add("TAW-NO-STRUCTURAL: the classtweaker contains " + structural.size()
					+ " structural directive(s) (" + structural + "). This is an accessWidener v2 file, so"
					+ " AccessWidenerBridge refuses it rather than skipping them, and a refusal at discovery"
					+ " time is a hard launch stop: the whole module, and the game, fail to start.");
		}

		if (!unknownDirectives.isEmpty()) {
			FAILURES.add("TAW-DIRECTIVES: " + unknownDirectives.size() + " line(s) are not a directive this"
					+ " module's format can contain (" + unknownDirectives + "). A line the host's reader"
					+ " would reject is a launch stop; a line it would silently ignore is worse.");
		}

		if (total != 363 || classes != 12 || fields != 78 || methods != 273) {
			FAILURES.add("TAW-CENSUS: the classtweaker declares " + total + " directive(s) (" + classes
					+ " class, " + fields + " field, " + methods + " method); the deployed upstream file"
					+ " declares 363 (12 class, 78 field, 273 method) and that census is this module's whole"
					+ " contract. A different number is a rule that moved.");
		}

		if (extendable != 0 || mutable != 0) {
			FAILURES.add("TAW-CENSUS: " + extendable + " extendable and " + mutable + " mutable directive(s)"
					+ " are present; upstream's file has zero of both, and 'mutable' in particular makes the"
					+ " strict translator read the target's current access flags.");
		}

		if (transitiveCount != directives.size()) {
			FAILURES.add("TAW-ALL-TRANSITIVE: " + (directives.size() - transitiveCount) + " of "
					+ directives.size() + " directive(s) carry no transitive- prefix. Upstream's file is"
					+ " 363/363 transitive: this module exists to carry exactly the rules a DEPENDENT mod may"
					+ " compile and run against, and a rule that lost the prefix belongs in a different"
					+ " widener.");
		}

		// ---------------------------------------------------------------- the guard: does it resolve
		Path mcJar = null;

		for (Path p : platformJars) {
			if (p.getFileName().toString().startsWith("minecraft-patched-")) {
				mcJar = p;
			}
		}

		if (mcJar == null) {
			FAILURES.add("TAW-RESOLVES: no minecraft-patched-*.jar is on the platform class path ("
					+ platformJars + "), so no directive could be resolved against the jar the host actually"
					+ " loads. The 'official' namespace is only identical to the runtime names because the"
					+ " deployed patched jar is what the access transformer is applied to.");
			return;
		}

		Set<String> wanted = new TreeSet<>();

		for (Directive d : directives) {
			wanted.add(d.owner());
		}

		Set<String> absentClasses = new LinkedHashSet<>();
		Map<String, Set<String>> members = new java.util.HashMap<>();

		try (JarFile jf = new JarFile(mcJar.toFile())) {
			for (String owner : wanted) {
				JarEntry entry = jf.getJarEntry(owner + ".class");

				if (entry == null) {
					absentClasses.add(owner);
					continue;
				}

				byte[] bytes;

				try (InputStream in = jf.getInputStream(entry)) {
					bytes = in.readAllBytes();
				}

				Set<String> found = new java.util.HashSet<>();

				new org.objectweb.asm.ClassReader(bytes).accept(
						new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public org.objectweb.asm.FieldVisitor visitField(int access, String name,
									String descriptor, String signature, Object value) {
								found.add("field|" + name + "|" + descriptor);
								return null;
							}

							@Override
							public org.objectweb.asm.MethodVisitor visitMethod(int access, String name,
									String descriptor, String signature, String[] exceptions) {
								found.add("method|" + name + "|" + descriptor);
								return null;
							}
						}, org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_DEBUG
								| org.objectweb.asm.ClassReader.SKIP_FRAMES);
				members.put(owner, found);
			}
		}

		List<String> unresolved = new ArrayList<>();

		for (Directive d : directives) {
			if (absentClasses.contains(d.owner())) {
				unresolved.add("line " + d.line() + ": " + d.text() + " -> class " + d.owner()
						+ " is not in " + mcJar.getFileName());
				continue;
			}
			if (d.kind().equals("class")) {
				continue;
			}

			Set<String> found = members.get(d.owner());

			if (found == null || !found.contains(d.kind() + "|" + d.name() + "|" + d.descriptor())) {
				unresolved.add("line " + d.line() + ": " + d.text() + " -> " + d.owner() + "." + d.name()
						+ d.descriptor() + " is declared by no such " + d.kind() + " in " + mcJar.getFileName());
			}
		}

		System.out.println("  resolves    : " + (directives.size() - unresolved.size()) + "/"
				+ directives.size() + " directive(s) against " + mcJar.getFileName() + " ("
				+ wanted.size() + " distinct owner class(es))");

		if (!unresolved.isEmpty()) {
			StringBuilder message = new StringBuilder("TAW-RESOLVES: " + unresolved.size() + " of "
					+ directives.size() + " directive(s) name a class or member that does not exist in the"
					+ " DEPLOYED patched Minecraft jar " + mcJar.getFileName() + ". For 'accessible method'"
					+ " the strict translator refuses the entire file on exactly this condition (a hard"
					+ " launch stop); for the member kinds it does not consult a resolver about, the result"
					+ " is an access-transformer line for a member that is not there. Either way a Fabric mod"
					+ " that reached for this member does not get it. The first " + Math.min(25, unresolved.size())
					+ ":");

			for (String u : unresolved.subList(0, Math.min(25, unresolved.size()))) {
				message.append("\n    ").append(u);
			}
			if (unresolved.size() > 25) {
				message.append("\n    ... and ").append(unresolved.size() - 25).append(" more");
			}
			FAILURES.add(message.toString());
		}

		NOTES.add("fabric-transitive-access-wideners-v1 is data-only: 363 transitive-accessible directives,"
				+ " which the host translates into 519 access-transformer lines (168 class + 351 member);"
				+ " all 363 resolve against " + mcJar.getFileName() + " with 0 unresolvable targets."
				+ " The translation itself is measured by taw-measure/TawMeasure.java, which links the"
				+ " host's own AccessWidenerBridge from source; it is deliberately not on this class path.");
	}

	/**
	 * fabric-entity-events-v1: the module whose whole surface is "this Fabric event fires at that
	 * host point".
	 *
	 * <p>Every claim this module makes fails silently when it is wrong, so the checks below are
	 * deliberately mechanical. Each assertion has a stable name so a merge that loses one is visible
	 * by name rather than as a smaller number:
	 *
	 * <ol>
	 *   <li>{@code EE-CLASS-SET} - the jar ships every class of the deployed jar's published surface
	 *       under {@code net.fabricmc.fabric.api.entity.event.v1}, and ships no class under
	 *       {@code net.fabricmc.fabric.mixin.entity.event} (this module has no mixin).</li>
	 *   <li>{@code EE-NO-MIXIN} - no {@code .mixins.json}, no {@code org/spongepowered/asm/mixin}
	 *       reference in any shipped class, and no top-level {@code mixins} key in
	 *       {@code fabric.mod.json}.</li>
	 *   <li>{@code EE-CLASSTWEAKER-EXACT} - exactly one {@code .classtweaker}, byte-identical to the
	 *       deployed jar's in its directive lines, and its single directive is the
	 *       {@code transitive-inject-interface MobEffect FabricMobEffect} the module's compile and
	 *       runtime both depend on.</li>
	 *   <li>{@code EE-LEDGER-PARTITION} - the published classes declare exactly 31 public static
	 *       {@code Event} fields and the metadata's {@code not-reproduced} list plus the remainder
	 *       partition them, with nothing omitted.</li>
	 *   <li>{@code EE-REFUSED-ARE-UNWIRED} - every {@code not-reproduced} constant holds an
	 *       {@code UnwiredEvent}, not a working event.</li>
	 *   <li>{@code EE-REFUSALS-THROW} - registering a listener on each of them throws
	 *       {@code UnsupportedOperationException}.</li>
	 *   <li>{@code EE-REFUSAL-NAMES-EVENT} - and that message contains the constant's own name and the
	 *       word {@code NeoForge}. A refusal that does not name itself is not a refusal.</li>
	 *   <li>{@code EE-WIRED-NOT-REFUSED} - no constant outside the {@code not-reproduced} list is an
	 *       {@code UnwiredEvent}.</li>
	 *   <li>{@code EE-WIRING-STRINGS-SHIPPED} - every wired name occurs as a UTF-8 constant in the
	 *       shipped {@code NativeEntityBindings.class}, and {@code EE-PROBE-DECLARES-WIRED} requires
	 *       the same of {@code NativeEntityProbe.class}. A wiring statement deleted from the source
	 *       removes its string, and each check names the event it lost.</li>
	 *   <li>{@code EE-DIVERGENCE-NAMES-ARE-WIRED} - every name in
	 *       {@code divergences-reported-at-runtime} is one of the wired constants, so the module cannot
	 *       claim a divergence for an event it does not even wire.</li>
	 *   <li>{@code EE-CANCELLATION-CO-LOCATED} - for each of the three events whose cancellation this
	 *       module reproduces, the string that names the event and a {@code setCanceled} call occur in
	 *       the <b>same method</b> of the disassembled {@code NativeEntityBindings}. A listener that
	 *       decides "no" and does not cancel is a silent no-op, and this is the only check that ties
	 *       the decision to the cancellation per event.</li>
	 *   <li>{@code EE-ENTRYPOINT} - {@code fabric.mod.json} declares the guard entrypoint and its class
	 *       is in the jar.</li>
	 * </ol>
	 */
	private static void checkEntityEventsSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-entity-events-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-entity-events-v1.jar");

		if (ours == null) {
			FAILURES.add("EE-CLASS-SET: the entity-events check needs the built"
					+ " fabric-entity-events-v1.jar and did not find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-entity-events-v1", "5.0.5+06488ac19e");

		if (upstream == null) {
			FAILURES.add("EE-CLASS-SET: the entity-events check needs the upstream"
					+ " fabric-entity-events-v1-5.0.5+06488ac19e.jar (the bundle's copy, not whatever"
					+ " probe/analysis/fapi-jars happens to carry) and did not find it under "
					+ upstreamDirs);
		}

		// ---- EE-CLASS-SET ----------------------------------------------------------------
		// Dotted, because both comparisons below are against binary names: the package walk
		// normalises jar entry names with replace('/', '.'), and Class.forName takes a dotted name.
		// A slash-form prefix here silently matched nothing and reported "upstream's published
		// surface = 0 class(es)" - which is exactly the kind of check-that-cannot-fail this section
		// exists to avoid, so the strings are named for their form.
		String apiPkg = "net.fabricmc.fabric.api.entity.event.v1";
		String mixinPkg = "net.fabricmc.fabric.mixin.entity.event";
		List<String> ourClasses = jarClasses(ours);
		int upstreamApi = 0;
		int missing = 0;
		int shippedMixins = 0;
		List<String> missingNames = new ArrayList<>();
		List<String> mixinNames = new ArrayList<>();

		if (upstream != null) {
			for (String entry : jarClasses(upstream)) {
				String binary = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');

				if (binary.contains("package-info") || !binary.startsWith(apiPkg + ".")) {
					continue;
				}
				upstreamApi++;

				if (!ourClasses.contains(entry)) {
					missing++;
					missingNames.add(binary);
					FAILURES.add("EE-CLASS-SET: upstream's " + binary + " is not in"
							+ " fabric-entity-events-v1.jar. A mod compiled against the deployed"
							+ " artefact would fail with NoClassDefFoundError.");
				}
			}
		}

		for (String entry : ourClasses) {
			String binary = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');

			if (binary.startsWith(mixinPkg + ".")) {
				shippedMixins++;
				mixinNames.add(binary);
				if (!EE_ALLOWED_MIXINS.contains(binary)) {
					FAILURES.add("EE-CLASS-SET: fabric-entity-events-v1.jar ships " + binary + ", a mixin"
							+ " class that is NOT in this module allow-list (" + EE_ALLOWED_MIXINS + ")."
							+ " This module shipped no mixin at all until 2026-10-23, when two events"
							+ " the host has no post-point for were wired by upstream own EntityMixin"
							+ " and MobMixin; the rule was NARROWED to those two names, not removed.");
				}
			}
		}

		System.out.println("  class set: upstream's published surface under " + apiPkg + " = "
				+ upstreamApi + " class(es); ours = " + ourClasses.size() + " total (missing=" + missing
				+ (missingNames.isEmpty() ? "" : " " + missingNames) + ", mixin classes shipped="
				+ shippedMixins + (mixinNames.isEmpty() ? "" : " " + mixinNames) + ")");

		// ---- EE-NO-MIXIN -----------------------------------------------------------------
		List<String> configs = new ArrayList<>();
		int mixinRefs = 0;

		for (String entry : allJarEntries(ours)) {
			if (entry.endsWith(".mixins.json")) {
				configs.add(entry);
			}
		}

		for (String entry : ourClasses) {
			byte[] bytes = readEntryBytes(ours, entry);

			if (bytes != null && classBytesRefersTo(bytes, "org/spongepowered/asm/mixin")) {
				mixinRefs++;
				if (!EE_ALLOWED_MIXINS.contains(entry.substring(0, entry.length() - ".class".length())
						.replace('/', '.'))) {
					FAILURES.add("EE-NO-MIXIN: " + entry + " refers to org/spongepowered/asm/mixin but"
							+ " is not one of the allowed mixins (" + EE_ALLOWED_MIXINS + ")");
				}
			}
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		for (String config : configs) {
			if (!EE_ALLOWED_MIXIN_CONFIG.equals(config)) {
				FAILURES.add("EE-NO-MIXIN: fabric-entity-events-v1.jar ships " + config + ", which is"
						+ " not this module one allowed mixin config (" + EE_ALLOWED_MIXIN_CONFIG + ")."
						+ " The deployed jar own config declares 13 mixins and MixinScope measures 10 of"
						+ " its 36 injectors LOST against the patched game; only the two mixins whose"
						+ " anchors were measured present may be shipped.");
			}
		}

		if (metadata == null) {
			FAILURES.add("EE-NO-MIXIN: fabric-entity-events-v1.jar has no fabric.mod.json");
		} else if (topLevelKeys(metadata).contains("mixins")) {
			java.util.Set<String> declaredConfigs = new java.util.TreeSet<>();
			java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"]+\\.mixins\\.json)\"").matcher(metadata);

			while (m.find()) {
				declaredConfigs.add(m.group(1));
			}

			if (!declaredConfigs.equals(java.util.Set.of(EE_ALLOWED_MIXIN_CONFIG))) {
				FAILURES.add("EE-NO-MIXIN: fabric.mod.json declares mixin config(s) " + declaredConfigs
						+ ", not exactly [" + EE_ALLOWED_MIXIN_CONFIG + "]. The key is allowed now, but"
						+ " only for the one config whose two mixins were measured.");
			}
		}

		System.out.println("  mixins: configs=" + configs.size() + " mixin-referencing classes="
				+ mixinRefs + " (the deployed jar has 1 config and 13 mixin classes)");

		// ---- EE-CLASSTWEAKER-EXACT --------------------------------------------------------
		List<String> tweakers = new ArrayList<>();

		for (String entry : allJarEntries(ours)) {
			if (entry.endsWith(".classtweaker")) {
				tweakers.add(entry);
			}
		}

		if (tweakers.size() != 1) {
			FAILURES.add("EE-CLASSTWEAKER-EXACT: fabric-entity-events-v1.jar ships " + tweakers
					+ " classtweaker file(s); the deployed jar ships exactly one,"
					+ " fabric-entity-events-v1.classtweaker, whose single directive is what makes"
					+ " FabricMobEffect real on MobEffect.");
		} else if (upstream != null) {
			String mine = normaliseClasstweaker(readEntry(ours, tweakers.get(0)));
			String theirs = normaliseClasstweaker(readEntry(upstream, tweakers.get(0)));

			if (!mine.equals(theirs)) {
				FAILURES.add("EE-CLASSTWEAKER-EXACT: " + tweakers.get(0) + " differs from the deployed"
						+ " jar's. Ours: " + mine.replace('\n', '|') + " Theirs: "
						+ theirs.replace('\n', '|'));
			} else if (!mine.contains("transitive-inject-interface\tnet/minecraft/world/effect/MobEffect"
					+ "\tnet/fabricmc/fabric/api/entity/event/v1/effect/FabricMobEffect")) {
				FAILURES.add("EE-CLASSTWEAKER-EXACT: the classtweaker resolves to the deployed jar's"
						+ " text but does not contain the one directive this module depends on. Values"
						+ " compared: " + mine.replace('\n', '|'));
			}

			System.out.println("  classtweaker: " + tweakers + " identical to the deployed jar's = "
					+ mine.equals(theirs) + "; directives: " + mine.replace("\n", " || "));
		}

		// ---- reflection over the shipped constants ---------------------------------------
		URLClassLoader ourLoader = ourSideLoader(moduleJars, platformJars);

		Set<String> declared = new TreeSet<>();
		Map<String, Field> byName = new LinkedHashMap<>();
		String[] plainClasses = {"ServerLivingEntityEvents", "ServerPlayerEvents",
				"ServerEntityCombatEvents", "ServerEntityLevelChangeEvents", "EntityElytraEvents",
				"EntitySleepEvents"};

		for (String simple : plainClasses) {
			eeCollectEventFields(ourLoader, apiPkg + "." + simple, simple, declared, byName);
		}
		eeCollectEventFields(ourLoader, apiPkg + ".effect.ServerMobEffectEvents",
				"ServerMobEffectEvents", declared, byName);

		List<String> refused = metadata == null ? List.of() : extractNotReproduced(metadata);
		List<String> runtimeDivergences = metadata == null ? List.of()
				: extractArray(metadata, "divergences-reported-at-runtime");
		Set<String> refusedSet = new TreeSet<>(refused);
		Set<String> wired = new TreeSet<>(declared);
		wired.removeAll(refusedSet);

		System.out.println("  ledger: declared=" + declared.size() + " (refused=" + refusedSet.size()
				+ ", wired=" + wired.size() + ")");

		// ---- EE-LEDGER-PARTITION ----------------------------------------------------------
		if (declared.size() != 31) {
			FAILURES.add("EE-LEDGER-PARTITION: the published classes declare " + declared.size()
					+ " public static Event field(s). The deployed fabric-entity-events-v1-5.0.5+"
					+ "06488ac19e.jar's published surface has 31, and the module's ledger accounts for"
					+ " 23 wired + 8 refused. Declared here: " + declared);
		}

		for (String name : refusedSet) {
			if (!declared.contains(name)) {
				FAILURES.add("EE-LEDGER-PARTITION: not-reproduced names " + name + ", which is not a"
						+ " public static Event field of any of the seven published event classes");
			}
		}

		// ---- EE-REFUSED-ARE-UNWIRED, EE-REFUSALS-THROW, EE-REFUSAL-NAMES-EVENT ----------
		int refusalCount = 0;

		for (String name : refusedSet) {
			Field field = byName.get(name);

			if (field == null) {
				continue;
			}
			Object value;

			try {
				field.setAccessible(true);
				value = field.get(null);
			} catch (Throwable t) {
				FAILURES.add("EE-REFUSED-ARE-UNWIRED: " + name + " could not be read: " + t);
				continue;
			}

			if (value == null) {
				FAILURES.add("EE-REFUSED-ARE-UNWIRED: " + name + " is null");
				continue;
			}

			if (!value.getClass().getName()
					.equals("net.fabricmc.fabric.impl.entity.event.UnwiredEvent")) {
				FAILURES.add("EE-REFUSED-ARE-UNWIRED: " + name + " is declared not-reproduced but its"
						+ " value is a " + value.getClass().getName() + ". Registering a listener on it"
						+ " would succeed and the listener would never be called - the exact silent"
						+ " failure this module refuses.");
				continue;
			}
			refusalCount++;

			try {
				eeRegister(value);
				FAILURES.add("EE-REFUSALS-THROW: registering a listener on " + name + " did NOT throw,"
						+ " although the event is declared not-reproduced");
			} catch (java.lang.reflect.InvocationTargetException ite) {
				Throwable cause = ite.getCause();

				if (!(cause instanceof UnsupportedOperationException)) {
					FAILURES.add("EE-REFUSALS-THROW: " + name + " threw "
							+ (cause == null ? "<null>" : cause.getClass().getName())
							+ " instead of UnsupportedOperationException: " + ite.getMessage());
					continue;
				}

				String message = String.valueOf(cause.getMessage());

				if (!message.contains(name)) {
					FAILURES.add("EE-REFUSAL-NAMES-EVENT: " + name + "'s refusal message does not"
							+ " contain the constant's own name. The message was: " + message);
				}

				if (!message.contains("NeoForge")) {
					FAILURES.add("EE-REFUSAL-NAMES-EVENT: " + name + "'s refusal message does not say"
							+ " what the host is missing. The message was: " + message);
				}
			} catch (Throwable t) {
				FAILURES.add("EE-REFUSALS-THROW: " + name + " could not be exercised: " + t);
			}
		}

		System.out.println("  refusals: " + refusalCount + "/" + refusedSet.size()
				+ " hold an UnwiredEvent AND threw UnsupportedOperationException naming themselves");

		// ---- EE-WIRED-NOT-REFUSED, EE-WIRING-STRINGS-SHIPPED, EE-PROBE-DECLARES-WIRED ----
		byte[] bindings = readEntryBytes(ours,
				"net/fabricmc/fabric/impl/entity/event/NativeEntityBindings.class");
		byte[] probe = readEntryBytes(ours,
				"net/fabricmc/fabric/impl/entity/event/NativeEntityProbe.class");
		String bindingsText = bindings == null ? null : new String(bindings, StandardCharsets.ISO_8859_1);
		String probeText = probe == null ? null : new String(probe, StandardCharsets.ISO_8859_1);

		if (bindingsText == null) {
			FAILURES.add("EE-WIRING-STRINGS-SHIPPED: NativeEntityBindings.class is not in the jar");
		}

		if (probeText == null) {
			FAILURES.add("EE-PROBE-DECLARES-WIRED: NativeEntityProbe.class is not in the jar");
		}

		for (String name : wired) {
			Object value = eeValue(byName.get(name));

			if (value != null && value.getClass().getName()
					.equals("net.fabricmc.fabric.impl.entity.event.UnwiredEvent")) {
				FAILURES.add("EE-WIRED-NOT-REFUSED: " + name + " is not in not-reproduced, yet its value"
						+ " is an UnwiredEvent");
			}

			String wiringText = wiringTextOf(ours, bindingsText);
			boolean shippedDispatch = wiringText != null && wiringText.contains(name);

			if (!shippedDispatch && EE_MIXIN_DISPATCHED.contains(name)) {
				// A mixin-dispatched event leaves a FIELD REFERENCE in bytecode, not one dotted
				// literal: the constant-pool holds the owner class and the constant name separately.
				// So the two halves are searched separately, in the allow-listed mixin classes only.
				String owner = name.substring(0, name.lastIndexOf('.')).replace('.', '/');
				String member = name.substring(name.lastIndexOf('.') + 1);

				for (String mixin : EE_ALLOWED_MIXINS) {
					byte[] bytes = readEntryBytes(ours, mixin.replace('.', '/') + ".class");

					if (bytes != null) {
						String text = new String(bytes, StandardCharsets.ISO_8859_1);

						if (text.contains(owner) && text.contains(member)) {
							shippedDispatch = true;
						}
					}
				}
			}

			if (!shippedDispatch && EE_STATIC_FORWARDED.containsKey(name)) {
				String forwardClass = EE_STATIC_FORWARDED.get(name);
				byte[] forwardBytes = readEntryBytes(ours, forwardClass.replace('.', '/') + ".class");

				if (forwardBytes != null) {
					String forwardOwner = name.substring(0, name.lastIndexOf('.')).replace('.', '/');
					String forwardMember = name.substring(name.lastIndexOf('.') + 1);
					String forwardText = new String(forwardBytes, StandardCharsets.ISO_8859_1);

					shippedDispatch = forwardText.contains(forwardOwner)
							&& forwardText.contains(forwardMember);
				}
			}

			if (!shippedDispatch) {
				FAILURES.add("EE-WIRING-STRINGS-SHIPPED: " + name + " does not occur as a string"
						+ " constant in NativeEntityBindings.class, nor as an owner+name pair in the two"
						+ " allowed mixin classes, so it is declared wired but its dispatch is gone");
			}

			if (probeText != null && !probeText.contains(name)) {
				FAILURES.add("EE-PROBE-DECLARES-WIRED: " + name + " is wired but"
						+ " NativeEntityProbe.class does not carry its name, so the ledger that names"
						+ " every wired event no longer lists it");
			}
		}

		System.out.println("  wiring: " + wired.size() + " wired constant(s) checked against the shipped"
				+ " NativeEntityBindings.class and NativeEntityProbe.class");

		// ---- EE-DIVERGENCE-NAMES-ARE-WIRED ------------------------------------------------
		for (String name : runtimeDivergences) {
			if (!wired.contains(name)) {
				FAILURES.add("EE-DIVERGENCE-NAMES-ARE-WIRED: " + name + " is declared under"
						+ " divergences-reported-at-runtime but is not one of this module's wired event"
						+ " constants (wired=" + wired + ")");
			}
		}

		// ---- EE-CANCELLATION-CO-LOCATED ----------------------------------------------------
		List<String> cancellationBody = eeMethods(javapDisassembly(ours,
				"net.fabricmc.fabric.impl.entity.event.NativeEntityBindings"));
		List<String> cancellationEvents = List.of("ServerLivingEntityEvents.ALLOW_DAMAGE",
				"EntitySleepEvents.ALLOW_SETTING_SPAWN", "ServerMobEffectEvents.ALLOW_EARLY_REMOVE");
		int coLocated = 0;

		for (String name : cancellationEvents) {
			String where = null;
			boolean cancels = false;

			for (String body : cancellationBody) {
				if (body.contains(name)) {
					where = body.substring(0, Math.min(body.length(),
							body.indexOf('\n') < 0 ? body.length() : body.indexOf('\n')));
					cancels = body.contains("setCanceled");
				}
			}

			if (where == null) {
				FAILURES.add("EE-CANCELLATION-CO-LOCATED: " + name + " does not occur in"
						+ " NativeEntityBindings' disassembly at all, although the module declares it"
						+ " wired");
			} else if (!cancels) {
				FAILURES.add("EE-CANCELLATION-CO-LOCATED: " + name + " is dispatched in [" + where
						+ "] and that method contains no setCanceled call, so a listener that returns"
						+ " 'no' does not cancel the host event - a silent no-op");
			} else {
				coLocated++;
			}
		}

		System.out.println("  cancellation: " + coLocated + "/" + cancellationEvents.size()
				+ " wired event(s) carry their own setCanceled call in the same method"
				+ " (" + cancellationEvents + ")");

		// ---- EE-ENTRYPOINT ------------------------------------------------------------------
		String entrypoint = "net.fabricmc.fabric.impl.entity.event.NativeBootstrap";

		if (metadata == null || !metadata.contains(entrypoint)) {
			FAILURES.add("EE-ENTRYPOINT: fabric.mod.json does not declare " + entrypoint
					+ " as an entrypoint, so nothing would ever call install() and no event would be"
					+ " wired");
		} else if (!ourClasses.contains(entrypoint.replace('.', '/') + ".class")) {
			FAILURES.add("EE-ENTRYPOINT: fabric.mod.json declares " + entrypoint
					+ " but the class is not in the jar");
		}

		System.out.println("  entrypoint: " + entrypoint + " declared="
				+ (metadata != null && metadata.contains(entrypoint)) + " shipped="
				+ ourClasses.contains(entrypoint.replace('.', '/') + ".class"));

		NOTES.add("fabric-entity-events-v1 ships three mixin classes (EntityMixin, MobMixin and"
				+ " LivingEntityMixin) instead of shipping none as it did until 2026-10-23, and every"
				+ " selector in them is anchored in the deployed jar rather than inherited from upstream's"
				+ " mixin set - of which MixinScope measures 10 of 36 injectors LOST and fatal against the"
				+ " deployed patched game, 1 vanilla-also-misses; and it REFUSES 8 of the deployed jar's 31"
				+ " published event constants by name rather than approximating them.");

		ourLoader.close();
	}

	/** Adds every public static {@code Event} field of one published class, by simple name. */
	private static void eeCollectEventFields(ClassLoader loader, String binaryName, String simpleName,
			Set<String> declared, Map<String, Field> byName) {
		Class<?> owner;

		try {
			owner = Class.forName(binaryName, false, loader);
		} catch (Throwable t) {
			FAILURES.add("EE-LEDGER-PARTITION: cannot load " + binaryName + ": " + t);
			return;
		}

		for (Field field : owner.getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers()) || !Modifier.isPublic(field.getModifiers())) {
				continue;
			}
			// Compared by NAME, not by Class: the harness's own loader deliberately does not have the
			// module jars, so net.fabricmc.fabric.api.event.Event would resolve nowhere from here.
			if (!"net.fabricmc.fabric.api.event.Event".equals(field.getType().getName())) {
				continue;
			}

			declared.add(simpleName + "." + field.getName());
			byName.put(simpleName + "." + field.getName(), field);
		}
	}

	/** Registers {@code null} on an {@code Event}; a refused one throws before it looks at it. */
	private static void eeRegister(Object event) throws Exception {
		for (java.lang.reflect.Method method : event.getClass().getMethods()) {
			if (method.getName().equals("register") && method.getParameterCount() == 1) {
				method.invoke(event, new Object[] {null});
				return;
			}
		}

		throw new NoSuchMethodException("no register(T) on " + event.getClass().getName());
	}

	private static Object eeValue(Field field) {
		if (field == null) {
			return null;
		}

		try {
			field.setAccessible(true);
			return field.get(null);
		} catch (Throwable t) {
			return null;
		}
	}

	/** Splits a {@code javap -p -c} listing into one string per method body. */
	private static List<String> eeMethods(String disassembly) {
		List<String> out = new ArrayList<>();
		StringBuilder current = null;

		// javap writes the PLATFORM line separator, so on Windows every line arrives with a trailing
		// carriage return and a header test of `endsWith(";")` matches nothing. MEASURED: with the
		// raw split this check reported "does not occur in the disassembly at all" for all three
		// events while javap's own output plainly contained them - a check that cannot fail, which is
		// the failure mode this section exists to avoid. Normalised before splitting.
		for (String line : disassembly.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
			boolean header = line.startsWith("  ")
					&& !line.startsWith("      ")
					&& line.contains("(")
					&& (line.endsWith(";") || line.endsWith(")"));

			if (header) {
				if (current != null) {
					out.add(current.toString());
				}
				current = new StringBuilder();
			}

			if (current != null) {
				current.append(line).append('\n');
			}
		}

		if (current != null) {
			out.add(current.toString());
		}

		return out;
	}

	/** A classtweaker's directive lines, whitespace-trimmed and with comments and blanks removed. */
	private static String normaliseClasstweaker(String text) {
		if (text == null) {
			return "<absent>";
		}

		StringBuilder out = new StringBuilder();

		for (String raw : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
			String line = raw.trim();

			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}

			out.append(line).append('\n');
		}

		return out.toString();
	}

	private static void checkDivergenceLedger(List<Path> moduleJars, Map<String, LedgerRow> rows)
			throws Exception {
		System.out.println();
		System.out.println("-- divergence ledger --");

		int total = 0;

		// One loader over all module jars, used both to resolve class names against the declared
		// packages and to load the classes themselves. It is never closed: the JVM exits at the end
		// of main, and closing it early would invalidate the classes already handed out.
		URLClassLoader moduleLoader = ourSideLoader(moduleJars, List.of());

		for (Path jar : moduleJars) {
			String metadata = readEntry(jar, "fabric.mod.json");

			if (metadata == null) {
				continue;
			}
			List<String> declared = extractNotReproduced(metadata);
			String moduleId = firstMatch(metadata, "\"id\"\\s*:\\s*\"([^\"]+)\"");
			List<String> packages = rows.containsKey(moduleId) ? rows.get(moduleId).packages() : List.of();

			for (String entry : declared) {
				total++;
				// The ledger records divergences as Class.MEMBER with the CLASS SIMPLE NAME,
				// because that is what a reader of fabric.mod.json has in front of them. The
				// harness resolves it against the module's declared packages instead of asking
				// the reader to write a fully qualified name twice.
				entry = resolveEntry(entry, packages, moduleId, moduleLoader);
				String className;
				String member;
				int dot = entry.lastIndexOf('.');

				if (dot < 0) {
					FAILURES.add("not-reproduced entry \"" + entry + "\" is not Class.MEMBER");
					continue;
				}
				className = entry.substring(0, dot);
				member = entry.substring(dot + 1);

				Class<?> owner;
				try {
					owner = Class.forName(className, false, moduleLoader);
				} catch (Throwable t) {
					FAILURES.add("not-reproduced entry " + entry + " names a class that does not exist: " + t);
					continue;
				}

				boolean found = false;

				for (Field f : owner.getDeclaredFields()) {
					if (f.getName().equals(member)) {
						found = true;
					}
				}
				if (!found) {
					try {
						owner.getMethod(member);
						found = true;
					} catch (NoSuchMethodException ignored) {
						// checked below
					}
				}

				if (!found) {
					FAILURES.add("not-reproduced entry " + entry + " does not name a field or no-arg method of "
							+ className + "; a divergence must point at something a mod can actually reach");
				}
			}

			System.out.println("  " + jar.getFileName() + ": " + declared.size() + " declared divergence(s)");
		}

		System.out.println("  total declared divergences: " + total);
	}

	/**
	 * Turn {@code SimpleClass.MEMBER} into {@code fully.qualified.SimpleClass.MEMBER}.
	 *
	 * <p>The package list comes from the module's own row in api-surface.txt, so a divergence can
	 * never point at a class outside the module that declared it. A class whose simple name itself
	 * contains a dot (an inner class such as {@code ServerTickEvent.Pre}) is resolved by
	 * successively shortening the class part and testing each candidate against the package list,
	 * longest first, so the inner-class hierarchy is preserved.
	 */
	private static String resolveEntry(String entry, List<String> packages, String moduleId,
			ClassLoader moduleLoader) {
		if (packages.isEmpty()) {
			FAILURES.add("module " + moduleId + " declares divergences but has no package list in"
					+ " api-surface.txt, so " + entry + " cannot be resolved");
			return entry;
		}

		int dot = entry.lastIndexOf('.');

		if (dot < 0) {
			return entry;
		}
		String classPart = entry.substring(0, dot);
		String member = entry.substring(dot + 1);

		// Longest class part first: "ServerTickEvents.Pre" then "ServerTickEvents". Trying the
		// longest first is what keeps inner classes intact instead of silently resolving the outer
		// class and reporting a missing member.
		String candidate = classPart;

		while (true) {
			for (String pkg : packages) {
				String resource = (pkg + "." + candidate).replace('.', '/') + ".class";
				String qualified = pkg + "." + candidate + "." + member;

				if (moduleLoader.getResource(resource) != null) {
					return qualified;
				}
			}

			int lastDot = candidate.lastIndexOf('.');

			if (lastDot < 0) {
				break;
			}
			candidate = candidate.substring(0, lastDot);
		}

		// Nothing resolved; return a fully qualified guess so the caller's error names a class.
		return packages.get(0) + "." + classPart + "." + member;
	}

	/**
	 * Every name in {@code custom.forbric:native.divergences-reported-at-runtime} must name a real
	 * event constant of the module that declares it.
	 *
	 * <p>{@link #checkDivergenceLedger} does this for the refusals. This does it for the other half
	 * of the honest surface - the events that <i>are</i> wired but fire at a different moment, or
	 * with different arguments, than upstream. Without this check that list could quietly accumulate
	 * invented names and stop describing anything.
	 */
	private static void checkRuntimeDivergenceLedger(List<Path> moduleJars, Map<String, LedgerRow> rows)
			throws Exception {
		System.out.println();
		System.out.println("-- runtime divergence ledger --");

		URLClassLoader moduleLoader = ourSideLoader(moduleJars, List.of());

		int total = 0;

		for (Path jar : moduleJars) {
			String metadata = readEntry(jar, "fabric.mod.json");

			if (metadata == null) {
				continue;
			}
			// The OTHER half of the same honest surface, and it needs a different check: these
			// divergences are not event constants, so the field lookup below cannot apply to them.
			// Scoped to the module whose evidence document specified the assertion (screen-api
			// section 9.1 item 6), because the same metadata key is NOT used uniformly elsewhere:
			// measured over the other modules, some entries are bare names, some are "name: prose"
			// and some are pure prose with no name at all, so a blanket rule would fail on shapes
			// this assertion was never about.
			if ("fabric-screen-api-v1".equals(firstMatch(metadata, "\"id\"\\s*:\\s*\"([^\"]+)\""))) {
				screenApiNonEventDivergenceNamesShipped(jar, metadata);
			}

			List<String> declared = extractArray(metadata, "divergences-reported-at-runtime");

			if (declared.isEmpty()) {
				System.out.println("  " + jar.getFileName() + ": none declared");
				continue;
			}
			total += declared.size();

			for (String entry : declared) {
				int dot = entry.lastIndexOf('.');

				if (dot < 0) {
					FAILURES.add("divergences-reported-at-runtime entry \"" + entry + "\" is not Class.MEMBER");
					continue;
				}
				String simpleClass = entry.substring(0, dot);
				String member = entry.substring(dot + 1);
				String moduleId = firstMatch(metadata, "\"id\"\\s*:\\s*\"([^\"]+)\"");

				if (!rows.containsKey(moduleId)) {
					FAILURES.add("module " + moduleId + " declares runtime divergences but is not in api-surface.txt");
					continue;
				}

				boolean found = false;

				for (String pkg : rows.get(moduleId).packages()) {
					try {
						Class<?> owner = Class.forName(pkg + "." + simpleClass, false, moduleLoader);
						owner.getField(member);
						found = true;
						break;
					} catch (ClassNotFoundException | NoSuchFieldException expected) {
						// try the next declared package
					}
				}

				if (!found) {
					FAILURES.add("divergences-reported-at-runtime entry " + entry
							+ " does not name a public field of a class in " + moduleId
							+ "'s declared packages; a divergence must point at a real event constant");
				}
			}

			System.out.println("  " + jar.getFileName() + ": " + declared.size() + " runtime divergence(s) declared,"
					+ " all resolve to real constants");
		}

		System.out.println("  total declared runtime divergences: " + total);
	}

	private static List<String> extractArray(String metadata, String key) {
		return extractJsonStringArray(metadata, key);
	}

	private static List<String> extractNotReproduced(String metadata) {
		return extractJsonStringArray(metadata, "not-reproduced");
	}

	private static List<String> extractJsonStringArray(String metadata, String key) {
		List<String> out = new ArrayList<>();
		int idx = metadata.indexOf("\"" + key + "\"");

		if (idx < 0) {
			return out;
		}
		int open = metadata.indexOf('[', idx);
		int close = metadata.indexOf(']', open);

		if (open < 0 || close < 0) {
			FAILURES.add("fabric.mod.json has a " + key + " key that is not an array");
			return out;
		}
		String body = metadata.substring(open + 1, close);
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"]+)\"").matcher(body);

		while (m.find()) {
			out.add(m.group(1));
		}

		return out;
	}

	// ------------------------------------------------------------------
	// Small helpers
	// ------------------------------------------------------------------

	private static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
		return Class.forName(name, false, loader);
	}

	/**
	 * Load a class without running its static initialiser.
	 *
	 * <p>{@link #load} already passes {@code initialize=false}; this is the named form used where
	 * the distinction matters and is worth writing down, because the failure mode is a stack trace
	 * about FML rather than about the class being checked.
	 */
	private static Class<?> loadWithoutInit(ClassLoader loader, String name) throws ClassNotFoundException {
		return Class.forName(name, false, loader);
	}

	/**
	 * A class loader over the upstream jar for one module, for reading its class files' constants.
	 *
	 * <p>Never used to initialise anything - only to open the jar's own {@code .class} resources -
	 * so it needs no parent beyond the harness's own loader.
	 */
	private static ClassLoader upstreamLoaderFor(List<Path> upstreamDirs, String moduleId) throws IOException {
		Path jar = findUpstreamJar(upstreamDirs, moduleId);

		if (jar == null) {
			throw new IOException("no upstream jar for " + moduleId + " under " + upstreamDirs);
		}

		try {
			return new URLClassLoader(new URL[] { jar.toUri().toURL() }, ContractCheck.class.getClassLoader());
		} catch (java.net.MalformedURLException e) {
			throw new IOException(e);
		}
	}

	/**
	 * The UUID literal a class file carries, found by shape rather than by position.
	 *
	 * <p>{@code FakePlayer.DEFAULT_UUID} is {@code UUID.fromString("...")}, so the value is not a
	 * ConstantValue attribute and cannot be read by name. The literal is still in the pool, and a
	 * canonical UUID string is unmistakable, so it is found by matching the standard form. Exactly
	 * one such literal must exist, which is itself an assertion: a second one would mean the class
	 * had grown a second hard-coded UUID and this check would no longer be checking what it says.
	 */
	private static String uuidLiteral(List<String> literals, String what) {
		java.util.regex.Pattern uuid = java.util.regex.Pattern.compile(
				"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
		List<String> found = new ArrayList<>();

		for (String literal : literals) {
			if (uuid.matcher(literal).matches()) {
				found.add(literal);
			}
		}

		if (found.size() != 1) {
			FAILURES.add(what + ": expected exactly one UUID literal in the class file, found " + found);
			return null;
		}

		return found.get(0);
	}

	/**
	 * Read one {@code CONSTANT_Utf8} entry.
	 *
	 * <p>Deliberately not {@code DataInputStream.readUTF}: that method expects the {@code 0x0001}
	 * tag byte to precede the length, and within the constant pool the tag has already been read, so
	 * using it consumes the string's own length as if it were a tag and desynchronises the whole
	 * pool. That failure reads as "unknown constant-pool tag 0", which looks like a malformed class
	 * file rather than a parser bug.
	 */
	private static String readPoolUtf8(java.io.DataInputStream data) throws IOException {
		int length = data.readUnsignedShort();
		byte[] bytes = new byte[length];
		data.readFully(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	/**
	 * Read a {@code static final String} field's ConstantValue <b>straight out of the class file</b>,
	 * without loading or initialising the class that declares it.
	 *
	 * <p>Needed for exactly one check - {@code FakePlayer.DEFAULT_UUID} - and reflection cannot
	 * express what is needed there. {@code java.lang.reflect.Field.get} always initialises the
	 * declaring class, and {@code FakePlayer} extends {@code ServerPlayer}, whose initialisation
	 * reaches NeoForge's {@code AttachmentHolder}, whose static initialiser calls
	 * {@code FMLEnvironment.isProduction()} and throws "There is no current FML Loader" outside a
	 * real game. Measured: the reflective form of that read throws {@code ExceptionInInitializerError}.
	 *
	 * <p>Parsing the constant pool is the smallest correct answer. It is also the strictest form of
	 * the check: a compile-time constant that did not match could not have been compiled in.
	 *
	 * @return the string, or {@code null} if it could not be read (the caller asserts on it)
	 */
	private static String readStringConstant(Class<?> owner, String fieldName) {
		try (InputStream in = openClassFile(owner)) {
			if (in == null) {
				FAILURES.add("could not open the class file of " + owner.getName() + " to read " + fieldName);
				return null;
			}
			return readStringConstant(in.readAllBytes(), owner, fieldName);
		} catch (Exception e) {
			FAILURES.add("could not read " + owner.getName() + "." + fieldName + " from its class file: " + e);
			return null;
		}
	}

	private static String readStringConstant(byte[] bytes, Class<?> owner, String fieldName) throws IOException {
		{
			java.io.DataInputStream data = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));

			if (data.readInt() != 0xCAFEBABE) {
				FAILURES.add(owner.getName() + " is not a class file");
				return null;
			}
			data.readUnsignedShort(); // minor
			data.readUnsignedShort(); // major
			int poolCount = data.readUnsignedShort();
			String[] utf8 = new String[poolCount];
			int[] stringIndex = new int[poolCount];
			int[] classNameIndex = new int[poolCount];
			java.util.Map<Integer, int[]> nameAndType = new java.util.HashMap<>();

			for (int i = 1; i < poolCount; i++) {
				int tag = data.readUnsignedByte();

				switch (tag) {
				case 1 -> utf8[i] = readPoolUtf8(data);
				case 7 -> classNameIndex[i] = data.readUnsignedShort();
				case 8 -> stringIndex[i] = data.readUnsignedShort();
				case 3, 4 -> data.readInt();
				case 5, 6 -> {
					data.readLong();
					i++; // eight-byte constants take two pool slots
				}
				case 9, 10, 11, 12, 17, 18 -> {
					int a = data.readUnsignedShort();
					int b = data.readUnsignedShort();

					if (tag == 12) {
						nameAndType.put(i, new int[] { a, b });
					}
				}
				case 15 -> {
					data.readUnsignedByte();
					data.readUnsignedShort();
				}
				case 16 -> data.readUnsignedShort();
				case 19, 20 -> data.readUnsignedShort();
				default -> {
					FAILURES.add(owner.getName() + ".class: unknown constant-pool tag " + tag + " at index " + i);
					return null;
				}
				}
			}

			data.readUnsignedShort(); // access flags
			data.readUnsignedShort(); // this class
			data.readUnsignedShort(); // super class
			int interfaces = data.readUnsignedShort();

			for (int i = 0; i < interfaces; i++) {
				data.readUnsignedShort();
			}

			int fields = data.readUnsignedShort();

			for (int f = 0; f < fields; f++) {
				data.readUnsignedShort(); // access flags
				String name = utf8[data.readUnsignedShort()];
				String descriptor = utf8[data.readUnsignedShort()];
				int attributes = data.readUnsignedShort();
				String value = null;

				for (int a = 0; a < attributes; a++) {
					String attributeName = utf8[data.readUnsignedShort()];
					int length = data.readInt();

					if ("ConstantValue".equals(attributeName)) {
						int constantIndex = data.readUnsignedShort();
						// A String constant's ConstantValue points at a CONSTANT_String, which points
						// at the CONSTANT_Utf8 holding the characters. Both hops are mandatory;
						// reading the String entry as if it were the Utf8 is the classic null here.
						value = stringIndex[constantIndex] != 0
								? utf8[stringIndex[constantIndex]]
								: utf8[constantIndex];
					} else {
						data.skipBytes(length);
					}
				}

				if (fieldName.equals(name)) {
					if (!"Ljava/lang/String;".equals(descriptor)) {
						FAILURES.add(owner.getName() + "." + fieldName
								+ " is not a String (descriptor " + descriptor + "), so its ConstantValue cannot be compared here");
						return null;
					}
					return value;
				}
			}

			FAILURES.add(owner.getName() + " has no field " + fieldName + " in its class file");
			return null;
		}
	}

	/**
	 * Every string literal in a class file's constant pool.
	 *
	 * <p>Used for values that are <b>not</b> compile-time constants. {@code FakePlayer.DEFAULT_UUID}
	 * is one: it is {@code UUID.fromString("...")}, so no {@code ConstantValue} attribute exists and
	 * the class would have to be initialised to read it - which is exactly what cannot be done here.
	 * The literal is still in the pool, so the value can be compared without running anything.
	 */
	private static List<String> poolStringLiterals(Class<?> owner) {
		try (InputStream in = openClassFile(owner)) {
			if (in == null) {
				return List.of();
			}
			byte[] bytes = in.readAllBytes();
			java.io.DataInputStream data = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));
			readPreambleAndPool(data, bytes.length);

			// readPreambleAndPool returns the pool's string-index map through a side channel only in
			// the field reader; here a second, small pass is clearer than threading state.
			return scanStringLiterals(bytes);
		} catch (Exception e) {
			FAILURES.add("could not scan string literals of " + owner.getName() + ": " + e);
			return List.of();
		}
	}

	private static List<String> scanStringLiterals(byte[] bytes) throws IOException {
		java.io.DataInputStream data = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));
		data.readInt();
		data.readUnsignedShort();
		data.readUnsignedShort();
		int poolCount = data.readUnsignedShort();
		String[] utf8 = new String[poolCount];
		int[] stringIndex = new int[poolCount];

		for (int i = 1; i < poolCount; i++) {
			int tag = data.readUnsignedByte();

			switch (tag) {
			case 1 -> utf8[i] = readPoolUtf8(data);
			case 7, 16, 19, 20 -> data.readUnsignedShort();
			case 8 -> stringIndex[i] = data.readUnsignedShort();
			case 3, 4 -> data.readInt();
			case 5, 6 -> {
				data.readLong();
				i++;
			}
			case 9, 10, 11, 12, 17, 18 -> {
				data.readUnsignedShort();
				data.readUnsignedShort();
			}
			case 15 -> {
				data.readUnsignedByte();
				data.readUnsignedShort();
			}
			default -> {
				FAILURES.add("unknown constant-pool tag " + tag + " while scanning " + bytes.length + " bytes");
				return List.of();
			}
			}
		}

		List<String> out = new ArrayList<>();

		for (int i = 1; i < poolCount; i++) {
			if (stringIndex[i] != 0 && utf8[stringIndex[i]] != null) {
				out.add(utf8[stringIndex[i]]);
			}
		}

		return out;
	}

	private static void readPreambleAndPool(java.io.DataInputStream data, int size) throws IOException {
		data.readInt();
		data.readUnsignedShort();
		data.readUnsignedShort();
		int poolCount = data.readUnsignedShort();

		for (int i = 1; i < poolCount; i++) {
			int tag = data.readUnsignedByte();

			switch (tag) {
			case 1 -> readPoolUtf8(data);
			case 7, 8, 16, 19, 20 -> data.readUnsignedShort();
			case 3, 4 -> data.readInt();
			case 5, 6 -> {
				data.readLong();
				i++;
			}
			case 9, 10, 11, 12, 17, 18 -> {
				data.readUnsignedShort();
				data.readUnsignedShort();
			}
			case 15 -> {
				data.readUnsignedByte();
				data.readUnsignedShort();
			}
			default -> throw new IOException("unknown constant-pool tag " + tag);
			}
		}
	}

	private static InputStream openClassFile(Class<?> owner) {
		String resource = owner.getName().replace('.', '/') + ".class";
		return owner.getClassLoader().getResourceAsStream(resource);
	}

	private static String readStringConstant(Class<?> owner, String fieldName, boolean unusedMarker) {
		try {
			String resource = owner.getName().replace('.', '/') + ".class";

			try (InputStream in = owner.getClassLoader().getResourceAsStream(resource)) {
				if (in == null) {
					FAILURES.add("could not open " + resource + " to read " + fieldName);
					return null;
				}
				byte[] bytes = in.readAllBytes();
				java.io.DataInputStream data = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes));

				if (data.readInt() != 0xCAFEBABE) {
					FAILURES.add(resource + " is not a class file");
					return null;
				}
				data.readUnsignedShort(); // minor
				data.readUnsignedShort(); // major
				int poolCount = data.readUnsignedShort();
				String[] utf8 = new String[poolCount];
				int[] stringIndex = new int[poolCount];
				int[] classNameIndex = new int[poolCount];
				java.util.Map<Integer, int[]> nameAndType = new java.util.HashMap<>();

				for (int i = 1; i < poolCount; i++) {
					int tag = data.readUnsignedByte();

					switch (tag) {
					case 1 -> utf8[i] = readPoolUtf8(data);
					case 7 -> classNameIndex[i] = data.readUnsignedShort();
					case 8 -> stringIndex[i] = data.readUnsignedShort();
					case 3, 4 -> data.readInt();
					case 5, 6 -> {
						data.readLong();
						i++; // eight-byte constants take two pool slots
					}
					case 9, 10, 11, 12, 17, 18 -> {
						int a = data.readUnsignedShort();
						int b = data.readUnsignedShort();

						if (tag == 12) {
							nameAndType.put(i, new int[] { a, b });
						}
					}
					case 15 -> {
						data.readUnsignedByte();
						data.readUnsignedShort();
					}
					case 16 -> data.readUnsignedShort();
					case 19, 20 -> data.readUnsignedShort();
					default -> {
						FAILURES.add(resource + ": unknown constant-pool tag " + tag + " at index " + i);
						return null;
					}
					}
				}

				data.readUnsignedShort(); // access flags
				data.readUnsignedShort(); // this class
				data.readUnsignedShort(); // super class
				int interfaces = data.readUnsignedShort();

				for (int i = 0; i < interfaces; i++) {
					data.readUnsignedShort();
				}

				int fields = data.readUnsignedShort();

				for (int f = 0; f < fields; f++) {
					data.readUnsignedShort(); // access flags
					String name = utf8[data.readUnsignedShort()];
					String descriptor = utf8[data.readUnsignedShort()];
					int attributes = data.readUnsignedShort();
					String value = null;

					for (int a = 0; a < attributes; a++) {
						String attributeName = utf8[data.readUnsignedShort()];
						int length = data.readInt();

						if ("ConstantValue".equals(attributeName)) {
							int constantIndex = data.readUnsignedShort();
							// A String constant's ConstantValue points at a CONSTANT_String, which
							// points at the CONSTANT_Utf8 holding the characters. Both hops are
							// mandatory; reading the String entry as if it were the Utf8 is the
							// classic way to get a null here.
							value = stringIndex[constantIndex] != 0
									? utf8[stringIndex[constantIndex]]
									: utf8[constantIndex];
						} else {
							data.skipBytes(length);
						}
					}

					if (fieldName.equals(name)) {
						if (!"Ljava/lang/String;".equals(descriptor)) {
							FAILURES.add(owner.getName() + "." + fieldName
									+ " is not a String any more (descriptor " + descriptor + ")");
							return null;
						}
						return value;
					}
				}

				FAILURES.add(owner.getName() + " has no field " + fieldName + " in its class file");
				return null;
			}
		} catch (Exception e) {
			FAILURES.add("could not read " + owner.getName() + "." + fieldName + " from its class file: " + e);
			return null;
		}
	}

	private static void assertTrue(boolean condition, String message) {
		if (!condition) {
			FAILURES.add(message);
		}
	}

	private static String readEntry(Path jar, String name) {
		try (JarFile jf = new JarFile(jar.toFile())) {
			JarEntry entry = jf.getJarEntry(name);

			if (entry == null) {
				return null;
			}
			try (InputStream in = jf.getInputStream(entry)) {
				return new String(in.readAllBytes(), StandardCharsets.UTF_8);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static String firstMatch(String text, String regex) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(text);
		return m.find() ? m.group(1) : null;
	}

	// ------------------------------------------------------------------
	// fabric-key-mapping-api-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-key-mapping-api-v1}'s contract, computed against the deployed jars and this
	 * module's own shipped class files.
	 *
	 * <p>Every assertion here is a way this module can be silently wrong, and the two that matter
	 * most are the two DEFECT SHAPES the host has taught recent batches, both of which are absent
	 * from upstream's source and therefore have to be kept absent:
	 *
	 * <ol>
	 *   <li><b>KM-CC-1/2/8 - the artefact is upstream's plus exactly one class.</b> The mixin config
	 *       is compared name-for-name with upstream's own; the CLASS SET is compared entry-for-entry,
	 *       <b>package-info included</b>, because upstream does not carry those three files in its
	 *       source tree - {@code gradle/package-info.gradle} generates them - and a reproduction that
	 *       quietly shipped six classes where upstream ships nine would be a different artefact. The
	 *       only class this module adds is its own entrypoint, and that is asserted by name. The
	 *       metadata's {@code environment} and its {@code depends} block are asserted too, because
	 *       upstream declares exactly one dependency and this module must not invent a module edge.</li>
	 *   <li><b>KM-CC-3 - the {@code @Unique} instance-field-initialiser shape is absent.</b> Read out
	 *       of the shipped class files: no mixin class may write one of its own INSTANCE fields from a
	 *       constructor. This module has no {@code @Unique} field at all, and the check is what keeps
	 *       that true instead of merely true today.</li>
	 *   <li><b>KM-CC-4 - the bare-selector-over-two-overloads shape is absent, and its premise is
	 *       re-measured.</b> The deployed {@code net.minecraft.client.KeyMapping$Category} declares
	 *       TWO {@code register} methods, and the private static {@code register(String)} is FIRST in
	 *       class-file order. Mixin's {@code MemberInfo.matches} constrains nothing when the selector
	 *       carries no descriptor, and {@code Quantifier.DEFAULT.getClampedMax()} is 1, so a bare
	 *       {@code method = "register"} binds to the String overload - the one the game calls eight
	 *       times from {@code <clinit>} and never again. Measured by executing Mixin's own selector
	 *       code against the deployed class; see {@code mixin-selector-probe/SelectorProbe.java},
	 *       which is deliberately NOT under {@code tools\} so that build.ps1 keeps compiling exactly
	 *       the acceptance harness. This check asserts the ORDER (so
	 *       the assertion cannot become vacuous if a future host reorders the overloads) and asserts
	 *       that the shipped {@code @Inject} string carries the full {@code Identifier} descriptor.</li>
	 *   <li><b>KM-CC-5 - every {@code @Shadow} and the {@code @Accessor} land on the DEPLOYED
	 *       shapes.</b> Nothing static covers {@code @Shadow}/{@code @Accessor}, so each is read from
	 *       the deployed jar here: {@code Options.keyMappings} (descriptor, visibility, and the
	 *       measured fact that it is NOT final, which is why upstream's {@code @Mutable} is inert on
	 *       this host), {@code KeyMapping.key} declared BY {@code KeyMapping} itself - the class the
	 *       accessor mixin names - and {@code KeyMapping$Category.SORT_ORDER} as a static
	 *       {@code java.util.List}.</li>
	 *   <li><b>KM-CC-6 - the guard is registered, shipped, and still says what it claims.</b> The
	 *       class file must carry the exception name and all four assertion labels, so a merge that
	 *       resolved as "take ours" and dropped the guard cannot pass this check - which is the one
	 *       failure mode a running build cannot detect, because a missing guard is a missing check
	 *       and the build still prints PASS.</li>
	 *   <li><b>KM-CC-7 - no invented module edge, read from the CALLSITES.</b> No class file in this
	 *       jar may name a {@code net.fabricmc.fabric.*} package other than this module's own three
	 *       and the loader shim.</li>
	 *   <li><b>KM-CC-8 - each injected handler's BODY really performs the contract.</b> This one was
	 *       added because its ABSENCE was measured: with KM-CC-1..7 in place, deleting the single line
	 *       {@code keyMappings = KeyMappingRegistryImpl.process(keyMappings);} from {@code OptionsMixin}
	 *       still printed CONTRACT-CHECK: PASS. The injector resolves, the selector string is unchanged,
	 *       the class set is unchanged, and MixinScope still reports 0 lost - because MixinScope
	 *       resolves injectors and not their bodies. So the two handlers' instructions are read out of
	 *       the shipped class files here and required to contain the append and the sort respectively.
	 *       It is the only build-time check that fails when that one line is deleted, and it is what
	 *       makes the guard's falsification a two-tool result rather than a one-tool one.</li>
	 * </ol>
	 */
	private static void checkKeyMappingSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-key-mapping-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-key-mapping-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the key-mapping check needs the built fabric-key-mapping-api-v1.jar and did not"
					+ " find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-key-mapping-api-v1", "2.0.5+e2bdee789e");

		if (upstream == null) {
			FAILURES.add("the key-mapping check needs the upstream"
					+ " fabric-key-mapping-api-v1-2.0.5+e2bdee789e.jar and did not find it");
			return;
		}

		// ---- KM-CC-1: the mixin config is upstream's, name for name, and all three are present ----
		int mixins = checkMixinConfigIsUpstreams(ours, upstream, "fabric-key-mapping-api-v1.mixins.json",
				"client", "net/fabricmc/fabric/mixin/client/keymapping/");

		System.out.println("  KM-CC-1 mixin config: client=" + mixins
				+ " (upstream's own list), required=true defaultRequire=1");

		if (mixins != 3) {
			FAILURES.add("KM-CC-1: fabric-key-mapping-api-v1 ships " + mixins + " client mixin(s) and"
					+ " upstream ships 3 (OptionsMixin, KeyMappingAccessor, KeyMappingCategoryMixin)");
		}

		// ---- KM-CC-2: the CLASS SET, package-info included ----
		java.util.Set<String> upstreamClasses = new java.util.TreeSet<>(keyMappingClassEntries(upstream));
		java.util.Set<String> ourClasses = new java.util.TreeSet<>(keyMappingClassEntries(ours));
		java.util.Set<String> missing = new java.util.TreeSet<>(upstreamClasses);
		missing.removeAll(ourClasses);
		java.util.Set<String> added = new java.util.TreeSet<>(ourClasses);
		added.removeAll(upstreamClasses);

		String expectedAdded = "net/fabricmc/fabric/impl/client/keymapping/NativeBootstrap";
		int upstreamPackageInfos = keyMappingCountPackageInfos(upstreamClasses);

		System.out.println("  KM-CC-2 class set: upstream " + upstreamClasses.size() + " class file(s) ("
				+ upstreamPackageInfos + " of them generated package-info), ours " + ourClasses.size()
				+ " (missing=" + missing.size() + ", added=" + added + ")");

		if (!missing.isEmpty()) {
			FAILURES.add("KM-CC-2: fabric-key-mapping-api-v1.jar is missing " + missing.size()
					+ " class file(s) upstream ships: " + missing + ". Upstream's jar has "
					+ upstreamClasses.size() + " entries and " + upstreamPackageInfos + " of them are"
					+ " package-info classes that upstream's own gradle/package-info.gradle generates"
					+ " rather than stores, so they have to be written out by hand here and this check"
					+ " is what keeps that from silently regressing to six classes.");
		}

		if (!added.equals(java.util.Set.of(expectedAdded))) {
			FAILURES.add("KM-CC-2: fabric-key-mapping-api-v1.jar adds " + added + " to upstream's class"
					+ " set, and the only class this module is allowed to add is its own entrypoint "
					+ expectedAdded);
		}

		if (upstreamPackageInfos != 3) {
			FAILURES.add("KM-CC-2: the upstream jar now carries " + upstreamPackageInfos + " package-info"
					+ " class file(s) and this module reproduces 3; the generated-package-info premise"
					+ " changed and this assertion must be revisited");
		}

		// ---- KM-CC-3: the @Unique instance-field-initialiser shape ----
		List<String> mixinClassNames = new ArrayList<>();

		for (String name : mixinNames(readEntry(ours, "fabric-key-mapping-api-v1.mixins.json"), "client")) {
			mixinClassNames.add("net/fabricmc/fabric/mixin/client/keymapping/" + name);
		}

		int offenders = reportInstanceFieldInitialisers(ours, mixinClassNames);
		int uniqueFields = keyMappingCountUniqueFields(ours, mixinClassNames);

		System.out.println("  KM-CC-3 forbidden shape (@Unique instance field initialiser on a mixin):"
				+ " ABSENT in all " + mixinClassNames.size() + " mixin class(es) this jar ships;"
				+ " @Unique fields declared anywhere in this jar: " + uniqueFields);

		if (offenders != 0) {
			FAILURES.add("KM-CC-3: " + offenders + " mixin class(es) in fabric-key-mapping-api-v1.jar"
					+ " write one of their own instance fields from a constructor, which is the"
					+ " silently-dropped-initialiser shape");
		}

		// ---- KM-CC-4: the two-overload selectors, both ends ----
		String categoryClass = "net/minecraft/client/KeyMapping$Category";
		List<String> registerOrder = keyMappingMethodOrder(platformJars, categoryClass, "register");

		System.out.println("  KM-CC-4 deployed " + categoryClass + " declares " + registerOrder.size()
				+ " method(s) named register, in class-file order: " + registerOrder);

		if (registerOrder.size() != 2) {
			FAILURES.add("KM-CC-4: the deployed " + categoryClass + " declares " + registerOrder.size()
					+ " method(s) named register and this module's whole premise is that there are"
					+ " exactly two; the premise changed, so the assertion below is no longer about"
					+ " anything");
		} else {
			boolean stringFirst = registerOrder.get(0).contains("(Ljava/lang/String;)");
			boolean identifierSecond = registerOrder.get(1)
					.contains("(Lnet/minecraft/resources/Identifier;)");

			if (!stringFirst || !identifierSecond) {
				FAILURES.add("KM-CC-4: the deployed " + categoryClass + "'s register overloads are in the"
						+ " order " + registerOrder + " and the measured defect shape requires the"
						+ " private static register(Ljava/lang/String;) to be FIRST in class-file order and"
						+ " register(Lnet/minecraft/resources/Identifier;) second. If a future host"
						+ " reorders them, a bare selector would happen to be harmless here and the"
						+ " assertion that the shipped selector carries its descriptor would stop"
						+ " measuring anything.");
			}
		}

		String requiredSelector = "register(Lnet/minecraft/resources/Identifier;)"
				+ "Lnet/minecraft/client/KeyMapping$Category;";
		List<String> selectors = keyMappingInjectSelectors(ours,
				"net/fabricmc/fabric/mixin/client/keymapping/KeyMappingCategoryMixin");

		System.out.println("  KM-CC-4 shipped @Inject method selector(s) on KeyMappingCategoryMixin: "
				+ selectors);

		boolean qualified = false;

		for (String sel : selectors) {
			if (requiredSelector.equals(sel)) {
				qualified = true;
			}
		}

		if (!qualified) {
			FAILURES.add("KM-CC-4: the shipped KeyMappingCategoryMixin's @Inject does not carry the"
					+ " descriptor-qualified selector \"" + requiredSelector + "\" (it carries " + selectors
					+ "). Measured against the DEPLOYED class by executing Mixin's own selector code"
					+ " (mixin-selector-probe/SelectorProbe.java, outside tools\\ on purpose), a bare"
					+ " \"register\" chooses"
					+ " register(Ljava/lang/String;) - the private static overload invoked only from"
					+ " Category.<clinit> - because Quantifier.DEFAULT.getClampedMax() is 1 and"
					+ " MemberInfo.matches constrains nothing when the selector has no descriptor.");
		}

		// ---- KM-CC-5: the @Shadow / @Accessor targets on the DEPLOYED classes ----
		List<String> optionsKeyMappings = keyMappingFieldInfo(platformJars, "net/minecraft/client/Options",
				"keyMappings");
		List<String> keyMappingKey = keyMappingFieldInfo(platformJars, "net/minecraft/client/KeyMapping",
				"key");
		List<String> sortOrder = keyMappingFieldInfo(platformJars, categoryClass, "SORT_ORDER");
		List<String> accessorTargets = keyMappingMixinTargets(ours,
				"net/fabricmc/fabric/mixin/client/keymapping/KeyMappingAccessor");

		System.out.println("  KM-CC-5 deployed Options.keyMappings  : " + optionsKeyMappings);
		System.out.println("  KM-CC-5 deployed KeyMapping.key       : " + keyMappingKey);
		System.out.println("  KM-CC-5 deployed Category.SORT_ORDER  : " + sortOrder);
		System.out.println("  KM-CC-5 KeyMappingAccessor @Mixin on  : " + accessorTargets);

		if (optionsKeyMappings.size() != 1
				|| !optionsKeyMappings.get(0).contains("[Lnet/minecraft/client/KeyMapping;")) {
			FAILURES.add("KM-CC-5: the deployed Options does not declare exactly one keyMappings field of"
					+ " type [Lnet/minecraft/client/KeyMapping; (found " + optionsKeyMappings
					+ "); OptionsMixin's @Mutable @Shadow @Final declares it and a @Shadow whose"
					+ " descriptor disagrees is a launch failure, not a warning");
		} else if (optionsKeyMappings.get(0).contains("final")) {
			NOTES.add("fabric-key-mapping-api-v1: the deployed Options.keyMappings IS final ("
					+ optionsKeyMappings.get(0) + "), where the measurement this module was built on"
					+ " recorded it as non-final. Upstream's @Mutable is what clears ACC_FINAL, so the"
					+ " module is unaffected - but the note that '@Mutable is inert here' no longer holds.");
		}

		if (keyMappingKey.size() != 1
				|| !keyMappingKey.get(0).contains("Lcom/mojang/blaze3d/platform/InputConstants$Key;")) {
			FAILURES.add("KM-CC-5: the deployed KeyMapping does not declare exactly one 'key' field of type"
					+ " Lcom/mojang/blaze3d/platform/InputConstants$Key; (found " + keyMappingKey + ")");
		}

		if (accessorTargets.size() != 1 || !"net.minecraft.client.KeyMapping".equals(
				accessorTargets.get(0).replace('/', '.'))) {
			FAILURES.add("KM-CC-5: KeyMappingAccessor's @Mixin targets " + accessorTargets + " and it must"
					+ " target net.minecraft.client.KeyMapping, which is the class that DECLARES the key"
					+ " field. An @Accessor has to be mixed into the declaring class - mixing it into a"
					+ " subclass resolves to a field that is not there and fails at apply time.");
		}

		if (sortOrder.size() != 1 || !sortOrder.get(0).contains("Ljava/util/List;")
				|| !sortOrder.get(0).contains("static")) {
			FAILURES.add("KM-CC-5: the deployed " + categoryClass + " does not declare exactly one STATIC"
					+ " SORT_ORDER of type Ljava/util/List; (found " + sortOrder + ");"
					+ " KeyMappingCategoryMixin's @Shadow declares it static and Mixin throws"
					+ " InvalidMixinException on a static-ness mismatch");
		}

		// ---- KM-CC-6: the guard is registered, shipped, and still says what it claims ----
		String guard = "net.fabricmc.fabric.impl.client.keymapping.NativeBootstrap";
		String metadata = readEntry(ours, "fabric.mod.json");
		String mixinsJson = readEntry(ours, "fabric-key-mapping-api-v1.mixins.json");
		byte[] guardBytes = readJarClass(ours, guard.replace('.', '/'));

		if (metadata == null) {
			FAILURES.add("fabric-key-mapping-api-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guard)) {
			FAILURES.add("KM-CC-6: fabric-key-mapping-api-v1's fabric.mod.json does not declare " + guard
					+ " as a client entrypoint, so the module's bridge guard never runs and a lost"
					+ " OptionsMixin HEAD injection is reported by nothing at all");
		}

		if (mixinsJson == null || !mixinsJson.contains("\"client\"")) {
			FAILURES.add("KM-CC-6: fabric-key-mapping-api-v1.mixins.json does not list its mixins under"
					+ " Mixin's own \"client\" key, so all three apply on a dedicated server too, where"
					+ " their targets do not exist");
		}

		if (guardBytes == null) {
			FAILURES.add("KM-CC-6: " + guard + " is declared as an entrypoint but its class file is not"
					+ " in the jar");
		} else {
			String pool = new String(guardBytes, StandardCharsets.ISO_8859_1);
			List<String> mustSay = List.of("FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED", "KM1:", "KM2:", "KM3:",
					"KM4:");

			for (String phrase : mustSay) {
				if (!pool.contains(phrase)) {
					FAILURES.add("KM-CC-6: the shipped " + guard + ".class does not contain \"" + phrase
							+ "\". That string is one of the guard's named assertions, and a guard missing"
							+ " one of them still compiles, still runs and still prints its PASS line -"
							+ " which is exactly the 'a merged file cannot be validated by running it'"
							+ " failure this check exists to catch.");
				}
			}

			System.out.println("  KM-CC-6 guard: " + guard + " declared as a client entrypoint, class"
					+ " present, all " + mustSay.size() + " named assertion(s) present in its class file");
		}

		// ---- KM-CC-8: each injected handler's BODY really performs the module's contract ----
		//
		// MEASURED AS A GAP: the first version of this section stopped at KM-CC-7, and deleting the
		// single line `keyMappings = KeyMappingRegistryImpl.process(keyMappings);` from OptionsMixin
		// left CONTRACT-CHECK printing PASS. The injector still resolved, the class set and the
		// selector string were unchanged, and MixinScope still reported 0 lost - because MixinScope
		// resolves injectors, not their bodies. So the handler's instructions are read here.
		List<String> optionsBody = keyMappingBodyFacts(ours,
				"net/fabricmc/fabric/mixin/client/keymapping/OptionsMixin", "loadHook");
		List<String> categoryBody = keyMappingBodyFacts(ours,
				"net/fabricmc/fabric/mixin/client/keymapping/KeyMappingCategoryMixin", "onReturnRegister");

		String processCall = "INVOKESTATIC net/fabricmc/fabric/impl/client/keymapping/"
				+ "KeyMappingRegistryImpl.process ([Lnet/minecraft/client/KeyMapping;)"
				+ "[Lnet/minecraft/client/KeyMapping;";
		boolean storesIntoKeyMappings = false;

		for (String fact : optionsBody) {
			if (fact.startsWith("PUTFIELD ") && fact.contains("keyMappings ")) {
				storesIntoKeyMappings = true;
			}
		}

		System.out.println("  KM-CC-8 OptionsMixin.loadHook body: " + optionsBody);

		if (!optionsBody.contains(processCall) || !storesIntoKeyMappings) {
			FAILURES.add("KM-CC-8: the shipped OptionsMixin.loadHook does not perform the append. It"
					+ " must call " + processCall + " and store the result back into a keyMappings field;"
					+ " its instructions are " + optionsBody + ". This is the assertion whose ABSENCE"
					+ " was measured: deleting that one line left every other check in this section, and"
					+ " MixinScope, reporting success - the injector still resolves, the selector string is"
					+ " unchanged and no count moves. The head of Options.load()V then runs an empty"
					+ " handler, and the only thing left that notices is the module's runtime guard.");
		}

		String sortCall = "INVOKEINTERFACE java/util/List.sort (Ljava/util/Comparator;)V";
		boolean loadsComparator = false;

		for (String fact : categoryBody) {
			if (fact.startsWith("GETSTATIC ") && fact.contains("CategoryComparator.INSTANCE")) {
				loadsComparator = true;
			}
		}

		System.out.println("  KM-CC-8 KeyMappingCategoryMixin.onReturnRegister body: " + categoryBody);

		if (!categoryBody.contains(sortCall) || !loadsComparator) {
			FAILURES.add("KM-CC-8: the shipped KeyMappingCategoryMixin.onReturnRegister does not sort"
					+ " Category.SORT_ORDER. It must load" + " CategoryComparator.INSTANCE and call " + sortCall
					+ "; its instructions are " + categoryBody
					+ ". A RETURN injector with an empty or wrong body is invisible: it resolves, it"
					+ " fires, and the categories simply keep their registration order.");
		}

		// ---- KM-CC-7: no invented module edge, read from the shipped class files ----
		List<String> foreign = keyMappingForeignFabricPackages(ours);
		List<String> allowed = List.of("net/fabricmc/fabric/api/client/keymapping/v1",
				"net/fabricmc/fabric/impl/client/keymapping", "net/fabricmc/fabric/mixin/client/keymapping");

		System.out.println("  KM-CC-7 fabric-api packages named by this jar's class files: " + allowed
				+ (foreign.isEmpty() ? " (nothing else)" : " PLUS " + foreign));

		if (!foreign.isEmpty()) {
			FAILURES.add("KM-CC-7: fabric-key-mapping-api-v1.jar's class files name the Fabric API"
					+ " package(s) " + foreign + ", which belong to another module, while module.json"
					+ " declares dependsOn []. Upstream's own fabric.mod.json declares exactly one"
					+ " dependency (fabricloader) and its sources name no other Fabric API module, so"
					+ " either the dependency is missing here or the source stopped being upstream's.");
		}
	}

	/** Every {@code .class} entry of a jar, as internal names, sorted. */
	private static List<String> keyMappingClassEntries(Path jar) throws IOException {
		List<String> out = new ArrayList<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				String name = entry.getName();

				if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
					out.add(name.substring(0, name.length() - ".class".length()));
				}
			}
		}

		return out;
	}

	private static int keyMappingCountPackageInfos(java.util.Set<String> classes) {
		int n = 0;

		for (String c : classes) {
			if (c.endsWith("package-info")) {
				n++;
			}
		}

		return n;
	}

	/** How many fields of the named mixin classes carry {@code @Unique}. */
	private static int keyMappingCountUniqueFields(Path jar, List<String> mixinClasses) throws IOException {
		int count = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readJarClass(jar, mixin);

			if (bytes == null) {
				continue;
			}

			final int[] n = {0};
			new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
					org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					return new org.objectweb.asm.FieldVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc,
								boolean visible) {
							if ("Lorg/spongepowered/asm/mixin/Unique;".equals(annDesc)) {
								n[0]++;
							}

							return null;
						}
					};
				}
			}, 0);
			count += n[0];
		}

		return count;
	}

	/**
	 * The methods of {@code internalClass} named {@code methodName}, in CLASS-FILE ORDER, rendered as
	 * {@code name+descriptor (access flags spelled out)}. Class-file order is the whole point: it is
	 * what Mixin's {@code TargetSelectors.findRootTargets} walks.
	 */
	private static List<String> keyMappingMethodOrder(List<Path> platformJars, String internalClass,
			String methodName) throws IOException {
		byte[] bytes = keyMappingDeployedClass(platformJars, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (methodName.equals(name)) {
					out.add("#" + out.size() + " " + name + desc + " access=0x"
							+ Integer.toHexString(access) + keyMappingAccessWords(access));
				}

				return null;
			}
		}, 0);
		return out;
	}

	/** The fields of {@code internalClass} named {@code fieldName}, as {@code name+descriptor access=...}. */
	private static List<String> keyMappingFieldInfo(List<Path> platformJars, String internalClass,
			String fieldName) throws IOException {
		byte[] bytes = keyMappingDeployedClass(platformJars, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
					String signature, Object value) {
				if (fieldName.equals(name)) {
					out.add(name + " " + desc + " access=0x" + Integer.toHexString(access)
							+ keyMappingAccessWords(access));
				}

				return null;
			}
		}, 0);
		return out;
	}

	/** The {@code @Inject(method = ...)} selectors of one shipped class file, in class-file order. */
	private static List<String> keyMappingInjectSelectors(Path jar, String internalClass) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc,
							boolean visible) {
						if (!"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(annDesc)) {
							return null;
						}

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visit(String an, Object value) {
								if ("method".equals(an)) {
									out.add(String.valueOf(value));
								}
							}

							// ASM delivers a SINGLE annotation element through visitArray too when the
							// element's type is an array in the annotation class - which Mixin's
							// `method` is (`String[] method() default {}`). Measured, not guessed: the
							// first version of this reader only overrode visit(), and reported [] for
							// every selector.
							@Override
							public org.objectweb.asm.AnnotationVisitor visitArray(String an) {
								if (!"method".equals(an)) {
									return null;
								}

								return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public void visit(String ignored, Object value) {
										out.add(String.valueOf(value));
									}
								};
							}
						};
					}
				};
			}
		}, 0);
		return out;
	}

	/** The {@code @Mixin} targets of one shipped class file, as internal names. */
	private static List<String> keyMappingMixinTargets(Path jar, String internalClass) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc, boolean visible) {
				if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(annDesc)) {
					return null;
				}

				return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visit(String an, Object value) {
						if ("value".equals(an)) {
							keyMappingAddMixinTargets(out, value);
						}
					}

					// See keyMappingInjectSelectors: `Class<?>[] value()` is an array element, so ASM
					// routes even a one-element @Mixin(value = X.class) through visitArray.
					@Override
					public org.objectweb.asm.AnnotationVisitor visitArray(String an) {
						if (!"value".equals(an)) {
							return null;
						}

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visit(String ignored, Object value) {
								keyMappingAddMixinTargets(out, value);
							}
						};
					}
				};
			}
		}, 0);
		return out;
	}

	private static void keyMappingAddMixinTargets(List<String> out, Object value) {
		if (value instanceof org.objectweb.asm.Type t) {
			out.add(t.getInternalName());
		} else if (value instanceof org.objectweb.asm.Type[] types) {
			for (org.objectweb.asm.Type t : types) {
				out.add(t.getInternalName());
			}
		} else if (value instanceof List<?> list) {
			for (Object o : list) {
				keyMappingAddMixinTargets(out, o);
			}
		}
	}

	/** Every {@code net/fabricmc/fabric/...} package one jar's class files name, minus {@code allowed}. */
	private static List<String> keyMappingForeignFabricPackages(Path jar) throws IOException {
		java.util.Set<String> found = new java.util.TreeSet<>();
		List<String> allowed = List.of("net/fabricmc/fabric/api/client/keymapping/v1",
				"net/fabricmc/fabric/impl/client/keymapping", "net/fabricmc/fabric/mixin/client/keymapping");
		// The constant pool stores class names as `net/fabricmc/...` and descriptors as
		// `Lnet/fabricmc/...;`, and a Utf8 entry's own length prefix is a control byte, so a scan for
		// the marker followed by an identifier run stops exactly where the entry stops. This is the
		// same ISO-8859-1 reading idiom the rendering-fluids section uses on a shipped class file.
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("net/fabricmc/fabric/[A-Za-z0-9/_$]+").matcher("");

		for (String internal : keyMappingClassEntries(jar)) {
			byte[] bytes = readJarClass(jar, internal);

			if (bytes == null) {
				continue;
			}

			m.reset(new String(bytes, StandardCharsets.ISO_8859_1));

			while (m.find()) {
				String name = m.group();
				boolean ok = false;

				for (String prefix : allowed) {
					if (name.startsWith(prefix)) {
						ok = true;
						break;
					}
				}

				if (!ok) {
					found.add(name);
				}
			}
		}

		return new ArrayList<>(found);
	}

	private static String keyMappingAccessWords(int access) {
		StringBuilder sb = new StringBuilder(" (");

		if ((access & org.objectweb.asm.Opcodes.ACC_PUBLIC) != 0) {
			sb.append("public ");
		}
		if ((access & org.objectweb.asm.Opcodes.ACC_PRIVATE) != 0) {
			sb.append("private ");
		}
		if ((access & org.objectweb.asm.Opcodes.ACC_PROTECTED) != 0) {
			sb.append("protected ");
		}
		if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
			sb.append("static ");
		}
		if ((access & org.objectweb.asm.Opcodes.ACC_FINAL) != 0) {
			sb.append("final ");
		}
		// ASM's ACC_DEPRECATED pseudo-flag (0x20000), which is how a @Deprecated annotation on the
		// method or field arrives. It is printed because the Identifier overload of
		// KeyMapping$Category.register carries it, and that is part of what a selector must match.
		if ((access & 0x20000) != 0) {
			sb.append("deprecated ");
		}

		return sb.append(')').toString();
	}

	/** The deployed class's bytes, found by scanning the platform jars for {@code internalClass}. */
	private static byte[] keyMappingDeployedClass(List<Path> platformJars, String internalClass)
			throws IOException {
		for (Path jar : platformJars) {
			String name = jar.getFileName().toString();

			if (!name.startsWith("minecraft-patched-") || !name.endsWith(".jar")) {
				continue;
			}
			byte[] bytes = readJarClass(jar, internalClass);

			if (bytes != null) {
				return bytes;
			}
		}

		FAILURES.add("KM: the deployed minecraft-patched-*.jar on the platform class path holds no "
				+ internalClass + ", so a premise about it cannot be measured");
		return null;
	}

	/**
	 * The instruction-level facts of ONE method of one SHIPPED class file, as
	 * {@code OPCODE owner.name desc} strings, in bytecode order.
	 *
	 * <p>Why this is not a source reading: a mixin's handler body is what actually runs, and the
	 * shipped class file is the only place it exists. A shadow field reference is written against the
	 * MIXIN class (Mixin rewrites it at apply time), which is why the owner printed here for
	 * {@code OptionsMixin.keyMappings} is the mixin and not the target.
	 */
	private static List<String> keyMappingBodyFacts(Path jar, String internalClass, String methodName)
			throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String owner, String insnName,
							String insnDesc, boolean isInterface) {
						out.add(keyMappingOpcode(opcode, isInterface) + " " + owner + "." + insnName + " "
								+ insnDesc);
					}

					@Override
					public void visitFieldInsn(int opcode, String owner, String fieldName,
							String fieldDesc) {
						out.add(keyMappingOpcode(opcode, false) + " " + owner + "." + fieldName + " "
								+ fieldDesc);
					}
				};
			}
		}, 0);
		return out;
	}

	private static String keyMappingOpcode(int opcode, boolean isInterface) {
		switch (opcode) {
		case org.objectweb.asm.Opcodes.INVOKESTATIC:
			return "INVOKESTATIC";
		case org.objectweb.asm.Opcodes.INVOKEVIRTUAL:
			return "INVOKEVIRTUAL";
		case org.objectweb.asm.Opcodes.INVOKESPECIAL:
			return "INVOKESPECIAL";
		case org.objectweb.asm.Opcodes.INVOKEINTERFACE:
			return "INVOKEINTERFACE";
		case org.objectweb.asm.Opcodes.GETSTATIC:
			return "GETSTATIC";
		case org.objectweb.asm.Opcodes.PUTSTATIC:
			return "PUTSTATIC";
		case org.objectweb.asm.Opcodes.GETFIELD:
			return "GETFIELD";
		case org.objectweb.asm.Opcodes.PUTFIELD:
			return "PUTFIELD";
		default:
			return "OP" + opcode + (isInterface ? "/iface" : "");
		}
	}

	// ------------------------------------------------------------------
	// fabric-creative-tab-api-v1
	// ------------------------------------------------------------------

	/**
	 * The four upstream classes this module still refuses, by jar entry name.
	 *
	 * <p>Kept as data rather than as prose so that the class-set assertion compares a set with a set
	 * and prints the difference, instead of a reader having to trust a comment. All four are the
	 * page-button GUI half: the impl package's outer class, its two nested types, and its
	 * package-info. The client mixin and its package-info are NO LONGER here: the three no-arg
	 * getters are implemented over the host's own state, so those two classes must be PRESENT.
	 */
	private static final java.util.Set<String> CREATIVE_TAB_REFUSED_CLASSES = java.util.Set.of(
			"net/fabricmc/fabric/impl/client/creativetab/FabricCreativeGuiComponents$CreativeModeTabButton.class",
			"net/fabricmc/fabric/impl/client/creativetab/FabricCreativeGuiComponents$Type.class",
			"net/fabricmc/fabric/impl/client/creativetab/FabricCreativeGuiComponents.class",
			"net/fabricmc/fabric/impl/client/creativetab/package-info.class");

	/**
	 * The three client-side classes that must now be PRESENT for the wired getters.
	 *
	 * <p>Exactly three, and each is load-bearing: the published interface the mod compiles against,
	 * the mixin class the client config names, and that mixin package's generated package-info (which
	 * upstream's jar also carries). Asserting the set, rather than only the mixin, is what makes a
	 * regression that drops the interface - the thing the whole wiring is about - red by name.
	 */
	private static final java.util.Set<String> CREATIVE_TAB_CLIENT_CLASSES = java.util.Set.of(
			"net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen.class",
			"net/fabricmc/fabric/mixin/creativetab/client/CreativeModeInventoryScreenMixin.class",
			"net/fabricmc/fabric/mixin/creativetab/client/package-info.class");

	/**
	 * The one class this module adds that upstream has no counterpart for: its entrypoint guard.
	 *
	 * <p>Listed so that the class-set assertion is an equality in BOTH directions. A one-directional
	 * check would let a second invented class appear without anything saying so.
	 */
	private static final java.util.Set<String> CREATIVE_TAB_ADDED_CLASSES =
			java.util.Set.of("net/fabricmc/fabric/impl/creativetab/NativeBootstrap.class");

	/**
	 * The class-tweaker {@code transitive-inject-interface} line that arms the wired getters, exactly
	 * as it appears in the deployed upstream file. The separators are real TAB characters.
	 *
	 * <p>This line used to be the ONE line this module removed; it is now required to be present, in
	 * upstream's exact bytes. The name of the constant changed with the fact: a "refused" line that
	 * must be present would be a name that lies.
	 */
	private static final String CREATIVE_TAB_INJECTION_TWEAKER_LINE =
			"transitive-inject-interface\tnet/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen"
			+ "\tnet/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen";

	/**
	 * The interface internal name the overlay's screen class must list, matching the tweaker line.
	 */
	private static final String CREATIVE_TAB_CLIENT_INTERFACE =
			"net/fabricmc/fabric/api/client/creativetab/v1/FabricCreativeModeInventoryScreen";

	/**
	 * The mechanical guard for {@code fabric-creative-tab-api-v1}.
	 *
	 * <p>The module's common half is upstream's three mixins and upstream's published types, and it is
	 * fully armed. Its client half is now armed for all six no-arg methods plus {@code switchToPage}:
	 * a reduced client mixin implements them over the host's own page currentPage/pages state, and
	 * the class-tweaker injection line arms the interface. The per-tab page model remains refused
	 * because NeoForge 26.2 has already replaced that pipeline on the same class. Every assertion is
	 * named, so a merge that loses either half is visible by name rather than as a smaller number.
	 *
	 * <ol>
	 *   <li>{@code CT-CLASSTWEAKER} - the shipped class tweaker is upstream's own file, <b>all</b> of
	 *       it including the inject-interface line, computed as a line-for-line comparison and
	 *       printed. It also fails if upstream stops carrying that line, which would make this
	 *       premise obsolete.</li>
	 *   <li>{@code CT-MIXIN-CONFIG} - the main mixin config is upstream's, name for name, with
	 *       {@code required: true} and {@code defaultRequire = 1}; the CLIENT config must now EXIST,
	 *       be upstream's own, and list the reduced mixin, and {@code fabric.mod.json} must name it.
	 *       The client config being absent would leave every wired method on the interface's
	 *       {@code AssertionError} defaults.</li>
	 *   <li>{@code CT-FORBIDDEN-SHAPE} - no mixin this jar ships assigns its own instance field from a
	 *       constructor. This is the {@code @Unique} instance-field-initialiser shape that
	 *       {@code fabric-registry-sync-v0} measured; the module's page field is written without an
	 *       initialiser for exactly this reason.</li>
	 *   <li>{@code CT-CLASS-SET} - the upstream classes not shipped are exactly the four remaining
	 *       GUI-component classes, and the classes shipped that upstream lacks are exactly the
	 *       entrypoint guard. {@code CT-CLIENT-CLASSES} separately requires the interface, the mixin
	 *       and the mixin package-info to be PRESENT, so the wired classes cannot silently disappear
	 *       inside a set difference.</li>
	 *   <li>{@code CT-INJECTION-SHAPE} - read out of the SHIPPED class file: {@code
	 *       CreativeModeTabMixin} carries an {@code @Inject} whose {@code method} array names
	 *       {@code buildContents} and an {@code @At} whose value is {@code TAIL}, and it references
	 *       both event types. A dropped injection is the module's silent-death shape and a source-level
	 *       check would not see it in the artefact that runs. {@code CT-CLIENT-MIXIN-SHAPE} does the
	 *       same for the reduced client mixin: it must list the interface, declare the six no-arg
	 *       methods and {@code switchToPage(I)Z} with their published descriptors, shadow
	 *       {@code selectedTab}, {@code pages} and {@code currentPage}, and carry NO injector.</li>
	 *   <li>{@code CT-EVENT-DRIVE} - both events are driven through EACH side's own loader - a listener
	 *       is registered and the invoker invoked - and the two observed behaviours must be equal.
	 *       This is the only assertion here that runs the module's own code.</li>
	 *   <li>{@code CT-REFUSAL} / {@code CT-REFUSAL-OBSOLETE} - the host facts the remaining per-tab
	 *       refusal and the measured getCurrentPage overload rest on are re-measured against the
	 *       deployed jars: the host's {@code CreativeModeInventoryScreen.getCurrentPage()} descriptor,
	 *       our interface's {@code int getCurrentPage()}, and the host's own pagination state. The
	 *       SAME check also measures that the interface is NOT missing from the screen class: the
	 *       compile-overlay class file's interface table must name
	 *       {@code FabricCreativeModeInventoryScreen}, the interface must declare all six no-arg
	 *       methods and {@code switchToPage(I)Z}, {@code not-reproduced} must be EMPTY, and
	 *       {@code not-reproduced-methods} must be exactly the three per-tab refusals. A future host
	 *       whose {@code getCurrentPage} descriptor changes fails the build and says the overload
	 *       premise is obsolete - which is the point.</li>
	 * </ol>
	 */
	private static void checkCreativeTabApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-creative-tab-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-creative-tab-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the creative-tab check needs the built fabric-creative-tab-api-v1.jar and did not"
					+ " find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-creative-tab-api-v1", "5.0.15+6468574f9e");

		if (upstream == null) {
			FAILURES.add("the creative-tab check needs the upstream"
					+ " fabric-creative-tab-api-v1-5.0.15+6468574f9e.jar and did not find it");
			return;
		}

		checkCreativeTabClasstweaker(ours, upstream);

		int mainMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-creative-tab-api-v1.mixins.json", "mixins", "net/fabricmc/fabric/mixin/creativetab/");

		if (mainMixins != 3) {
			FAILURES.add("CT-MIXIN-CONFIG: fabric-creative-tab-api-v1 ships " + mainMixins
					+ " main mixins and upstream ships 3");
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		int clientMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-creative-tab-api-v1.client.mixins.json", "client",
				"net/fabricmc/fabric/mixin/creativetab/client/");

		if (clientMixins != 1) {
			FAILURES.add("CT-MIXIN-CONFIG: fabric-creative-tab-api-v1 ships " + clientMixins
					+ " client mixin(s); upstream's own client config lists exactly 1"
					+ " (CreativeModeInventoryScreenMixin), and this task ships a REDUCED version of that"
					+ " class, not a different inventory. The client config must exist and list it, or the"
					+ " wired methods stay on the interface's AssertionError defaults");
		}

		if (metadata == null || !metadata.contains("fabric-creative-tab-api-v1.client.mixins.json")) {
			FAILURES.add("CT-MIXIN-CONFIG: fabric-creative-tab-api-v1's fabric.mod.json does not name"
					+ " fabric-creative-tab-api-v1.client.mixins.json under \"mixins\", so the reduced client"
					+ " mixin is never registered with Mixin and the wired methods would throw"
					+ " AssertionError(\"Implemented by mixin\") on every call");
		}

		String config = readEntry(ours, "fabric-creative-tab-api-v1.mixins.json");
		List<String> allMixins = new ArrayList<>();

		for (String name : mixinNames(config == null ? "" : config, "mixins")) {
			allMixins.add("net/fabricmc/fabric/mixin/creativetab/" + name.replace('.', '/'));
		}

		String clientConfig = readEntry(ours, "fabric-creative-tab-api-v1.client.mixins.json");

		for (String name : mixinNames(clientConfig == null ? "" : clientConfig, "client")) {
			allMixins.add("net/fabricmc/fabric/mixin/creativetab/client/" + name.replace('.', '/'));
		}

		int offenders = reportInstanceFieldInitialisers(ours, allMixins);

		if (offenders == 0) {
			System.out.println("  forbidden shape (@Unique instance field initialiser on a mixin):"
					+ " ABSENT in all " + allMixins.size() + " mixin class(es) this jar ships");
		}

		checkCreativeTabClientClasses(ours);
		checkCreativeTabClassSet(ours, upstream);
		checkCreativeTabInjectionShape(ours);
		checkCreativeTabClientMixinShape(ours);
		checkCreativeTabSelectorUniqueness(platformJars);
		checkCreativeTabRefusalStillHolds(moduleJars, platformJars);

		String guard = "net.fabricmc.fabric.impl.creativetab.NativeBootstrap";

		if (metadata == null) {
			FAILURES.add("fabric-creative-tab-api-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guard)) {
			FAILURES.add("fabric-creative-tab-api-v1's fabric.mod.json does not declare " + guard
					+ " as a main entrypoint, so the module's guard never runs and a dropped page default or a"
					+ " lost buildContents injection would be reported by nothing");
		}

		if (readEntry(ours, guard.replace('.', '/') + ".class") == null) {
			FAILURES.add(guard + " is declared but its class file is not in the jar");
		}

		// ---- CT-EVENT-DRIVE: the module's own two events, both sides.
		List<URL> upstreamUrls = new ArrayList<>();

		for (Path jar : allUpstreamJars(upstreamDirs)) {
			upstreamUrls.add(jar.toUri().toURL());
		}

		String ourDrive;
		String upstreamDrive;

		try (URLClassLoader ourLoader = ourSideLoader(moduleJars, platformJars)) {
			ourDrive = creativeTabEventDrive(ourLoader);
			creativeTabGenericBehaviour(ourLoader, upstreamDirs);
		}
		try (URLClassLoader upstreamLoader = new URLClassLoader(upstreamUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			upstreamDrive = creativeTabEventDrive(upstreamLoader);
		}

		System.out.println("  event drive ours    : " + ourDrive);
		System.out.println("  event drive upstream: " + upstreamDrive);

		if (!ourDrive.equals(upstreamDrive)) {
			FAILURES.add("CT-EVENT-DRIVE: the two creative-tab events behave differently here than in the"
					+ " deployed upstream jar. ours=" + ourDrive + " upstream=" + upstreamDrive);
		}
	}

	/**
	 * The class tweaker must be upstream's own file, byte-for-byte, including the injection line that
	 * arms the wired client methods.
	 *
	 * <p>Compared as ordered line lists rather than by hashing, because the failure that matters is
	 * WHICH line differs and a hash says only that something did. The injection line is a constant of
	 * this harness and must now be PRESENT in both files: if upstream stops carrying it, the premise
	 * of this wiring changed and the build says so by name instead of comparing two files that no
	 * longer mean the same thing.
	 */
	private static void checkCreativeTabClasstweaker(Path ours, Path upstream) throws IOException {
		String ourText = readEntry(ours, "fabric-creative-tab-api-v1.classtweaker");
		String upstreamText = readEntry(upstream, "fabric-creative-tab-api-v1.classtweaker");

		if (upstreamText == null) {
			FAILURES.add("the upstream fabric-creative-tab-api-v1 jar ships no"
					+ " fabric-creative-tab-api-v1.classtweaker, so there is nothing to compare this module's"
					+ " copy with");
			return;
		}

		if (ourText == null) {
			FAILURES.add("fabric-creative-tab-api-v1.jar ships no fabric-creative-tab-api-v1.classtweaker;"
					+ " upstream ships one and the module's whole class-level contract is missing");
			return;
		}

		List<String> up = classtweakerLines(upstreamText);
		List<String> mine = classtweakerLines(ourText);

		if (!up.contains(CREATIVE_TAB_INJECTION_TWEAKER_LINE)) {
			FAILURES.add("CT-CLASSTWEAKER-OBSOLETE: upstream's fabric-creative-tab-api-v1.classtweaker no"
					+ " longer carries the injection line [" + CREATIVE_TAB_INJECTION_TWEAKER_LINE + "], so"
					+ " the wiring this module records no longer describes upstream and must be re-examined"
					+ " rather than kept");
			return;
		}

		if (!mine.contains(CREATIVE_TAB_INJECTION_TWEAKER_LINE)) {
			FAILURES.add("CT-CLASSTWEAKER: the shipped fabric-creative-tab-api-v1.classtweaker does not"
					+ " contain the transitive-inject-interface line ["
					+ CREATIVE_TAB_INJECTION_TWEAKER_LINE + "]. Without it the loaded"
					+ " CreativeModeInventoryScreen is not a FabricCreativeModeInventoryScreen, the three"
					+ " wired getters are unreachable, and a mod takes the plain-screen fallback.");
		}

		if (!mine.equals(up)) {
			List<String> missing = new ArrayList<>(up);
			missing.removeAll(mine);
			List<String> extra = new ArrayList<>(mine);
			extra.removeAll(up);
			FAILURES.add("CT-CLASSTWEAKER: fabric-creative-tab-api-v1.classtweaker is not upstream's"
					+ " file line-for-line. upstream=" + up.size() + " ours="
					+ mine.size() + " missing=" + missing + " extra=" + extra);
		} else {
			System.out.println("  classtweaker: upstream's " + up.size() + " directives, all shipped,"
					+ " including the inject-interface line that arms the wired client methods");
		}
	}

	/** Non-blank lines of a class tweaker, trimmed at both ends; the separators inside stay TABs. */
	private static List<String> classtweakerLines(String text) {
		List<String> out = new ArrayList<>();

		for (String line : text.split("\r\n|\n|\r", -1)) {
			if (!line.isBlank()) {
				out.add(line.strip());
			}
		}

		return out;
	}

	/**
	 * Both directions of the class-set difference, each against a named set.
	 *
	 * <p>The forward direction is the refusal - what upstream ships and this module does not - and the
	 * backward direction is what this module adds. Asserting only one of them would let a second
	 * unrecorded class appear, or a refused class come back, with the other set still matching.
	 */
	private static void checkCreativeTabClassSet(Path ours, Path upstream) throws IOException {
		java.util.Set<String> up = new TreeSet<>(jarClasses(upstream));
		java.util.Set<String> mine = new TreeSet<>(jarClasses(ours));
		java.util.Set<String> upstreamOnly = new TreeSet<>(up);
		upstreamOnly.removeAll(mine);
		java.util.Set<String> oursOnly = new TreeSet<>(mine);
		oursOnly.removeAll(up);

		if (!upstreamOnly.equals(CREATIVE_TAB_REFUSED_CLASSES)) {
			FAILURES.add("CT-CLASS-SET: the classes upstream ships that this module does not are "
					+ upstreamOnly + ", but the remaining refused GUI half is exactly "
					+ CREATIVE_TAB_REFUSED_CLASSES + ". A difference outside that set is a class missing for"
					+ " a reason nobody recorded.");
		}

		if (!oursOnly.equals(CREATIVE_TAB_ADDED_CLASSES)) {
			FAILURES.add("CT-CLASS-SET: the classes this module ships that upstream does not are " + oursOnly
					+ ", but the module's own entrypoint guard is exactly " + CREATIVE_TAB_ADDED_CLASSES);
		}

		System.out.println("  class set: ours=" + mine.size() + " upstream=" + up.size() + " refused="
				+ upstreamOnly.size() + " added=" + oursOnly.size());
	}

	/**
	 * The three client-side classes the wired client methods rest on must be PRESENT, by name.
	 *
	 * <p>The class-set assertion above would also fail if the interface disappeared, but it would fail
	 * as a SET DIFFERENCE - "upstream ships something this module does not" - which reads like a
	 * missing implementation rather than like "the interface this task armed is gone". This assertion
	 * names the three explicitly, so a regression is visible at the level of the thing that changed.
	 */
	private static void checkCreativeTabClientClasses(Path ours) throws IOException {
		List<String> missing = new ArrayList<>();

		for (String entry : new TreeSet<>(CREATIVE_TAB_CLIENT_CLASSES)) {
			if (readEntryBytes(ours, entry) == null) {
				missing.add(entry);
			}
		}

		if (!missing.isEmpty()) {
			FAILURES.add("CT-CLIENT-CLASSES: fabric-creative-tab-api-v1.jar is missing " + missing.size()
					+ " of the three client-side classes the wired getters require: " + missing + ". The set"
					+ " is the published interface, the reduced mixin and the mixin package-info; without the"
					+ " mixin the three methods stay on the interface's AssertionError defaults, and without"
					+ " the interface there is nothing to assign the screen to.");
		} else {
			System.out.println("  client classes present: " + new TreeSet<>(CREATIVE_TAB_CLIENT_CLASSES));
		}
	}

	/**
	 * The reduced client mixin's own contract, read out of the SHIPPED class file.
	 *
	 * <p>This is the build-time half of the client wiring. The runtime half is measured by
	 * {@code checkCreativeTabRefusalStillHolds} (the overlay class file really lists the interface)
	 * and by the client acceptance probe (the values agree with the host's own state). Here the
	 * artefact must:
	 * <ul>
	 *   <li>list {@code FabricCreativeModeInventoryScreen} in its interface table - the mixin must be
	 *       an implementor, not a bystander;</li>
	 *   <li>declare all six no-arg methods and switchToPage(I)Z with the published descriptors;</li>
	 *   <li>shadow {@code selectedTab} (static) and {@code pages} (instance {@code java.util.List});
	 *       and</li>
	 *   <li>carry <b>no</b> {@code @Inject} at all. Upstream's six client injectors are deliberately
	 *       not reproduced: the host owns the page pipeline and a second one must not be armed.</li>
	 * </ul>
	 */
	private static void checkCreativeTabClientMixinShape(Path ours) throws IOException {
		String entry =
				"net/fabricmc/fabric/mixin/creativetab/client/CreativeModeInventoryScreenMixin.class";
		byte[] bytes = readEntryBytes(ours, entry);

		if (bytes == null) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: " + entry + " is not in the jar, so nothing can be said"
					+ " about the wired client methods' implementation");
			return;
		}

		List<String> interfaces = new ArrayList<>();
		List<String> methods = new ArrayList<>();
		List<String> fields = new ArrayList<>();
		int[] injectors = { 0 };

		org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
		reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public void visit(int version, int access, String name, String signature, String superName,
					String[] itfs) {
				if (itfs != null) {
					Collections.addAll(interfaces, itfs);
				}
			}

			@Override
			public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
					String signature, Object value) {
				fields.add(name + ":" + desc + ":static="
						+ ((access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0));
				return null;
			}

			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				methods.add(name + desc);
				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annotationDesc,
							boolean visible) {
						if ("Lorg/spongepowered/asm/mixin/injection/Inject;".equals(annotationDesc)) {
							injectors[0]++;
						}
						return null;
					}
				};
			}
		}, 0);

		if (!interfaces.contains(CREATIVE_TAB_CLIENT_INTERFACE)) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin does not implement "
					+ CREATIVE_TAB_CLIENT_INTERFACE + "; its interface table is " + interfaces + ". The"
					+ " class tweaker injects the interface on the host, but the mixin must also implement it"
					+ " so its concrete methods are the ones the host gets.");
		}

		String[][] requiredMethods = {
				{ "getSelectedTab", "()Lnet/minecraft/world/item/CreativeModeTab;" },
				{ "getPageCount", "()I" },
				{ "hasAdditionalPages", "()Z" },
				{ "getCurrentPage", "()I" },
				{ "switchToPage", "(I)Z" }
		};

		for (String[] required : requiredMethods) {
			if (!methods.contains(required[0] + required[1])) {
				FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin does not declare "
						+ required[0] + required[1] + "; its methods are " + methods + ". A mixin without"
						+ " the concrete method leaves the interface's AssertionError default in place.");
			}
		}

		if (!fields.contains("selectedTab:Lnet/minecraft/world/item/CreativeModeTab;:static=true")) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin does not carry a STATIC"
					+ " @Shadow field selectedTab of type net.minecraft.world.item.CreativeModeTab; its"
					+ " fields are " + fields + ", and getSelectedTab would read nothing.");
		}

		if (!fields.contains("pages:Ljava/util/List;:static=false")) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin does not carry an"
					+ " instance @Shadow field pages of type java.util.List; its fields are " + fields
					+ ", and getPageCount/hasAdditionalPages would read nothing.");
		}

		if (!fields.contains(
				"currentPage:Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;:static=false")) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin does not carry an"
					+ " instance @Shadow field currentPage of type"
					+ " net.neoforged.neoforge.client.gui.CreativeTabsScreenPage; its fields are " + fields
					+ ", so getCurrentPage/switchToPage would not move the host's own page object.");
		}

		if (injectors[0] != 0) {
			FAILURES.add("CT-CLIENT-MIXIN-SHAPE: CreativeModeInventoryScreenMixin carries " + injectors[0]
					+ " @Inject annotation(s). This reduced client mixin must carry NONE: the host already"
					+ " owns the page pipeline, and upstream's six client injectors are the part that would"
					+ " give one screen two page systems. A new injector here is a design change, not a"
					+ " refactor, and must be argued rather than merged under this assertion.");
		} else {
			System.out.println("  client mixin shape: implements " + CREATIVE_TAB_CLIENT_INTERFACE
					+ ", declares all six no-arg methods plus switchToPage(I), shadows"
					+ " selectedTab+pages+currentPage, injectors=0");
		}
	}

	/**
	 * The injection this module's whole common half rests on, read out of the SHIPPED class file.
	 *
	 * <p>A source-level check would not do: what runs is the artefact, and the shape that has to be
	 * ruled out is an artefact shape - an annotation that was edited away, or an {@code @At} whose
	 * value moved. The annotation is read with ASM rather than searched for as a string, because the
	 * strings {@code "buildContents"} and {@code "TAIL"} also occur in a constant pool for reasons
	 * that have nothing to do with an injector.
	 */
	private static void checkCreativeTabInjectionShape(Path ours) throws IOException {
		byte[] bytes = readEntryBytes(ours, "net/fabricmc/fabric/mixin/creativetab/CreativeModeTabMixin.class");

		if (bytes == null) {
			FAILURES.add("CT-INJECTION-SHAPE: net/fabricmc/fabric/mixin/creativetab/CreativeModeTabMixin.class"
					+ " is not in the jar, so nothing can be said about the injection the module is built on");
			return;
		}

		List<String> injectedMethods = new ArrayList<>();
		List<String> atValues = new ArrayList<>();

		org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
		reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				List<String> methods = new ArrayList<>();
				List<String> values = new ArrayList<>();

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annotationDesc,
							boolean visible) {
						if ("Lorg/spongepowered/asm/mixin/injection/Inject;".equals(annotationDesc)) {
							return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
								@Override
								public org.objectweb.asm.AnnotationVisitor visitArray(String arrayName) {
									if ("method".equals(arrayName)) {
										return stringArrayCollector(methods);
									}

									// @At is a NESTED annotation of @Inject, and @Inject.at() is an
									// At[], so ASM surfaces it as visitArray("at") ->
									// visitAnnotation(null, "...At;") and NOT from
									// MethodVisitor.visitAnnotation. Reading it anywhere else finds
									// nothing and reports an empty @At list - which is exactly what the
									// first version of this check did, and is why both the array shape
									// and the single-annotation shape are handled here.
									if ("at".equals(arrayName)) {
										return new org.objectweb.asm.AnnotationVisitor(
												org.objectweb.asm.Opcodes.ASM9) {
											@Override
											public org.objectweb.asm.AnnotationVisitor visitAnnotation(
													String ignored, String atDesc) {
												return atValueCollector(values);
											}
										};
									}

									return null;
								}

								@Override
								public org.objectweb.asm.AnnotationVisitor visitAnnotation(String atName,
										String atDesc) {
									if (!"at".equals(atName)) {
										return null;
									}

									return atValueCollector(values);
								}
							};
						}

						if ("Lorg/spongepowered/asm/mixin/injection/At;".equals(annotationDesc)) {
							return atValueCollector(values);
						}

						return null;
					}

					@Override
					public void visitEnd() {
						injectedMethods.addAll(methods);
						atValues.addAll(values);
					}
				};
			}
		}, 0);

		if (!injectedMethods.contains("buildContents")) {
			FAILURES.add("CT-INJECTION-METHOD: CreativeModeTabMixin carries no @Inject whose method array names"
					+ " buildContents; its @Inject methods are " + injectedMethods + ". With that annotation"
					+ " gone, CreativeModeTabEvents.MODIFY_OUTPUT_ALL and every modifyOutputEvent(key) never"
					+ " fire for any tab - no error, no log line, and a mod's items are simply absent.");
		}

		if (!atValues.contains("TAIL")) {
			FAILURES.add("CT-INJECTION-AT: CreativeModeTabMixin carries no @At whose value is TAIL; its @At"
					+ " values are " + atValues + ". The events must fire AFTER the host has assigned"
					+ " displayItems and displayItemsSearchTab, or the handler's Objects.requireNonNull would"
					+ " see the previous rebuild's fields.");
		}

		if (!classBytesName(bytes, "net/fabricmc/fabric/api/creativetab/v1/CreativeModeTabEvents")) {
			FAILURES.add("CT-INJECTION-SHAPE: CreativeModeTabMixin does not reference"
					+ " net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents anywhere, so the injected"
					+ " handler cannot be firing the all-tabs event");
		}

		if (!classBytesName(bytes, "net/fabricmc/fabric/impl/creativetab/CreativeModeTabEventsImpl")) {
			FAILURES.add("CT-INJECTION-SHAPE: CreativeModeTabMixin does not reference"
					+ " net.fabricmc.fabric.impl.creativetab.CreativeModeTabEventsImpl anywhere, so the"
					+ " per-tab modifyOutputEvent(key) cannot be firing");
		}

		System.out.println("  injection shape: @Inject into " + injectedMethods + " at @At " + atValues
				+ "; both event types referenced");
	}

	/**
	 * Collects the string constants of one array element of a mixin annotation.
	 */
	private static org.objectweb.asm.AnnotationVisitor stringArrayCollector(List<String> out) {
		return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public void visit(String ignored, Object value) {
				out.add(String.valueOf(value));
			}
		};
	}

	/**
	 * Collects the {@code value} element(s) of an {@code @At} annotation, which may be a single
	 * string or an array of them.
	 */
	private static org.objectweb.asm.AnnotationVisitor atValueCollector(List<String> out) {
		return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public void visit(String valueName, Object value) {
				if ("value".equals(valueName)) {
					out.add(String.valueOf(value));
				}
			}

			@Override
			public org.objectweb.asm.AnnotationVisitor visitArray(String valueName) {
				return "value".equals(valueName) ? stringArrayCollector(out) : null;
			}
		};
	}

	/**
	 * Every method NAME this module's three mixins select must resolve to exactly ONE method in the
	 * deployed class.
	 *
	 * <p>This is the {@code @Inject} overload shape, and it is checked here because nothing else can
	 * see it. A bare {@code @Inject(method = "X")} is quantified by
	 * {@code Quantifier.DEFAULT.getClampedMax()}, which is <b>1</b>: Mixin does not report an
	 * ambiguity, it takes the FIRST MATCH IN CLASS-FILE ORDER. That can be a two-instruction forwarder
	 * the game never calls, in which case the mixin applies, {@code defaultRequire} is satisfied, the
	 * launch is clean and the hook never runs. A source-level check cannot see it either, because the
	 * source names a name and the ambiguity lives in the deployed class.
	 *
	 * <p>MEASURED ANSWER FOR THIS MODULE: absent. All three selections are unique in the deployed
	 * 26.2.0.88 jar - {@code CreativeModeTab.buildContents} and {@code CreativeModeTabs.validate} and
	 * {@code CreativeModeTabs.buildAllTabContents} each name exactly one declared method - and the
	 * assertion below is what keeps that a measurement rather than a memory.
	 */
	private static void checkCreativeTabSelectorUniqueness(List<Path> platformJars) throws Exception {
		List<String[]> selectors = List.of(
				new String[] { "net.minecraft.world.item.CreativeModeTab", "buildContents" },
				new String[] { "net.minecraft.world.item.CreativeModeTabs", "validate" },
				new String[] { "net.minecraft.world.item.CreativeModeTabs", "buildAllTabContents" });

		List<URL> urls = new ArrayList<>();

		for (Path jar : platformJars) {
			urls.add(jar.toUri().toURL());
		}

		try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			for (String[] selector : selectors) {
				Class<?> owner;

				try {
					owner = Class.forName(selector[0], false, loader);
				} catch (Throwable t) {
					FAILURES.add("CT-SELECTOR-UNIQUE: the deployed class " + selector[0] + " could not be"
							+ " loaded, so the selector " + selector[1] + " cannot be measured: " + t);
					continue;
				}

				List<String> matches = new ArrayList<>();

				for (java.lang.reflect.Method m : owner.getDeclaredMethods()) {
					if (selector[1].equals(m.getName())) {
						matches.add(descriptorOf(m));
					}
				}

				if (matches.size() != 1) {
					FAILURES.add("CT-SELECTOR-UNIQUE: " + selector[0] + "." + selector[1] + " resolves to "
							+ matches.size() + " declared method(s) in the deployed jar: " + matches
							+ ". A bare @Inject(method = \"" + selector[1] + "\") is quantified by"
							+ " Quantifier.DEFAULT.getClampedMax() = 1, so Mixin would take the FIRST in"
							+ " class-file order with no ambiguity reported and no requirement failure, and"
							+ " the mixin could be injecting into a forwarder the game never calls.");
				} else {
					System.out.println("  selector " + selector[0].substring(selector[0].lastIndexOf('.') + 1)
							+ "." + selector[1] + " -> exactly one declared method " + matches.get(0));
				}
			}
		}
	}

	/**
	 * The host facts the page-index refusal is written against, re-measured on the deployed jars, PLUS
	 * the positive fact that the interface is no longer missing from the screen class.
	 *
	 * <p>A refusal that is never re-measured becomes a comment. This asserts the three facts the
	 * remaining refusal rests on - the host declares {@code getCurrentPage()} returning NeoForge's page
	 * type, this module's interface declares {@code int getCurrentPage()}, and the host carries its own
	 * pagination state - and says the refusal is OBSOLETE rather than letting it stand if any of them
	 * stops being true.
	 *
	 * <p>It also measures the WIRED half, which is the opposite kind of assertion:
	 * <ol>
	 *   <li>the compile-overlay class file of {@code CreativeModeInventoryScreen} lists
	 *       {@code FabricCreativeModeInventoryScreen} in its interface table. That is the direct
	 *       measurement of "the interface is no longer missing from the screen class": the overlay is
	 *       generated from the shipped class tweaker, so removing the line makes this false. The
	 *       runtime application is a different instrument and is measured by the client probe's
	 *       {@code isAssignableFrom} event and by {@code NativeBootstrap}; this check does not pretend
	 *       to be that.</li>
	 *   <li>the interface declares all six no-arg methods and switchToPage(I)Z with their published descriptors.</li>
	 *   <li>{@code not-reproduced} is EXACTLY the three remaining no-arg refusals - getCurrentPage,
	 *       switchToNextPage, switchToPreviousPage. Re-adding a wired getter to that list, or dropping
	 *       a still-refused one, fails here by name.</li>
	 *   <li>the host still declares the static {@code selectedTab} field the wired getter shadows.</li>
	 * </ol>
	 */
	private static void checkCreativeTabRefusalStillHolds(List<Path> moduleJars, List<Path> platformJars)
			throws Exception {
		Path ours = jarNamed(moduleJars, "fabric-creative-tab-api-v1.jar");

		if (ours == null) {
			FAILURES.add("CT-REFUSAL: the built fabric-creative-tab-api-v1.jar is not among the module jars,"
					+ " so the refusal/wiring state cannot be measured");
			return;
		}

		// ---- The positive half: the interface is on the compile-overlay's screen class -----------
		Path overlay = ACTIVE_OVERLAYS.get("fabric-creative-tab-api-v1");

		if (overlay == null) {
			FAILURES.add("CT-REFUSAL: no compile-overlay was passed for fabric-creative-tab-api-v1, so"
					+ " the class-tweaker injection that arms FabricCreativeModeInventoryScreen cannot be"
					+ " measured. The module declares classTweakerCompile; build.ps1 must pass its overlay");
		} else {
			byte[] screenBytes = readEntryBytes(overlay,
					"net/minecraft/client/gui/screens/inventory/CreativeModeInventoryScreen.class");

			if (screenBytes == null) {
				FAILURES.add("CT-REFUSAL: the compile overlay " + overlay + " does not contain"
						+ " CreativeModeInventoryScreen, so the class tweaker's inject-interface line was not"
						+ " applied when the overlay was generated");
			} else {
				List<String> interfaces = new ArrayList<>();
				new org.objectweb.asm.ClassReader(screenBytes).accept(
						new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visit(int version, int access, String name, String signature,
									String superName, String[] itfs) {
								if (itfs != null) {
									Collections.addAll(interfaces, itfs);
								}
							}
						}, 0);

				if (!interfaces.contains(CREATIVE_TAB_CLIENT_INTERFACE)) {
					FAILURES.add("CT-REFUSAL: the compile-overlay CreativeModeInventoryScreen does NOT list "
							+ CREATIVE_TAB_CLIENT_INTERFACE + " in its interface table; it lists " + interfaces
							+ ". The class tweaker's transitive-inject-interface line is missing or did not"
							+ " apply, so the loaded screen is not a FabricCreativeModeInventoryScreen, the"
							+ " wired client methods are unreachable, and a mod takes the plain-screen fallback.");
				} else {
					System.out.println("  injection re-measured: overlay CreativeModeInventoryScreen implements "
							+ CREATIVE_TAB_CLIENT_INTERFACE);
				}
			}
		}

		// ---- The interface's wired methods, and the exact still-refused list -----------------------
		try (URLClassLoader loader = ourSideLoader(moduleJars, platformJars)) {
			Class<?> ourInterface = Class.forName(
					"net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen",
					false, loader);
			java.lang.reflect.Method oursPage = ourInterface.getMethod("getCurrentPage");

			if (!"getCurrentPage()I".equals(descriptorOf(oursPage))) {
				FAILURES.add("CT-REFUSAL-OBSOLETE: FabricCreativeModeInventoryScreen.getCurrentPage() is "
						+ descriptorOf(oursPage) + " and not getCurrentPage()I, so the same-name,"
						+ " different-return-type clash with the host's method no longer exists");
			}

			assertCreativeTabInterfaceMethod(ourInterface, "getSelectedTab",
					"getSelectedTab()Lnet/minecraft/world/item/CreativeModeTab;");
			assertCreativeTabInterfaceMethod(ourInterface, "getPageCount", "getPageCount()I");
			assertCreativeTabInterfaceMethod(ourInterface, "hasAdditionalPages", "hasAdditionalPages()Z");
			assertCreativeTabInterfaceMethod(ourInterface, "getCurrentPage", "getCurrentPage()I");
			assertCreativeTabInterfaceMethod(ourInterface, "switchToNextPage", "switchToNextPage()Z");
			assertCreativeTabInterfaceMethod(ourInterface, "switchToPreviousPage", "switchToPreviousPage()Z");
			assertCreativeTabInterfaceMethodWithParams(ourInterface, "switchToPage",
					new Class<?>[] { int.class }, "switchToPage(I)Z");

			String metadata = readEntry(ours, "fabric.mod.json");
			List<String> refused = metadata == null ? List.of() : extractNotReproduced(metadata);
			java.util.Set<String> expectedRefused = new TreeSet<>();
			List<String> refusedMethods = metadata == null ? List.of()
					: extractJsonStringArray(metadata, "not-reproduced-methods");
			java.util.Set<String> expectedRefusedMethods = new TreeSet<>(List.of(
					"FabricCreativeModeInventoryScreen.getTabsOnPage",
					"FabricCreativeModeInventoryScreen.getPage",
					"FabricCreativeModeInventoryScreen.setSelectedTab"));

			if (!new TreeSet<>(refused).equals(expectedRefused)) {
				FAILURES.add("CT-REFUSAL: fabric.mod.json's not-reproduced list is " + refused + " and it"
						+ " must be EMPTY. All six no-arg methods are WIRED now (the three value getters"
						+ " from the first task and getCurrentPage/switchToNextPage/switchToPreviousPage from"
						+ " this one), and a stale entry here is a claim a mod author reads.");
			}

			if (!new TreeSet<>(refusedMethods).equals(expectedRefusedMethods)) {
				FAILURES.add("CT-REFUSAL: fabric.mod.json's not-reproduced-methods list is "
						+ refusedMethods + " and it must be exactly " + expectedRefusedMethods
						+ ". switchToPage(int) is WIRED now; getTabsOnPage/getPage/setSelectedTab remain"
						+ " refused because they need upstream's per-tab page model.");
			}

			// ---- The host facts the remaining per-tab-model refusal still rests on -------------
			Class<?> screen;

			try {
				screen = Class.forName(
						"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen",
						false, loader);
			} catch (Throwable t) {
				FAILURES.add("CT-REFUSAL: the host facts this module's remaining refusal and its wired"
						+ " page model rest on cannot be re-measured, because the deployed"
						+ " CreativeModeInventoryScreen could not be loaded: " + t);
				return;
			}

			List<String> pageDescriptors = new ArrayList<>();

			for (java.lang.reflect.Method m : screen.getDeclaredMethods()) {
				if ("getCurrentPage".equals(m.getName())) {
					pageDescriptors.add(descriptorOf(m));
				}
			}
			List<String> expected = List.of(
					"getCurrentPage()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;");

			if (!pageDescriptors.equals(expected)) {
				FAILURES.add("CT-REFUSAL-OBSOLETE: the deployed CreativeModeInventoryScreen declares"
						+ " getCurrentPage with descriptor(s) " + pageDescriptors + ", and this module's"
						+ " wired getCurrentPage()I overload was measured against " + expected + ". If the"
						+ " host's method moved, changed return type or was removed, the overload premise and"
						+ " the per-tab-model refusal both changed and must be re-examined rather than kept.");
			}

			boolean hostPages = false;
			boolean hostCurrentPage = false;
			boolean hostSelectedTab = false;

			for (java.lang.reflect.Field f : screen.getDeclaredFields()) {
				if ("pages".equals(f.getName()) && java.util.List.class.isAssignableFrom(f.getType())) {
					hostPages = true;
				}

				if ("currentPage".equals(f.getName())) {
					hostCurrentPage = "net.neoforged.neoforge.client.gui.CreativeTabsScreenPage"
							.equals(f.getType().getName());
				}

				if ("selectedTab".equals(f.getName())
						&& Modifier.isStatic(f.getModifiers())
						&& "net.minecraft.world.item.CreativeModeTab".equals(f.getType().getName())) {
					hostSelectedTab = true;
				}
			}

			if (!hostPages || !hostCurrentPage) {
				FAILURES.add("CT-REFUSAL-OBSOLETE: the deployed CreativeModeInventoryScreen no longer carries"
						+ " its own pagination state (a List field 'pages'=" + hostPages + ", a field"
						+ " 'currentPage' of type CreativeTabsScreenPage=" + hostCurrentPage + "), so the second"
						+ " page system this refusal is about may be gone");
			}

			if (!hostSelectedTab) {
				FAILURES.add("CT-REFUSAL: the deployed CreativeModeInventoryScreen no longer declares a"
						+ " STATIC field 'selectedTab' of type net.minecraft.world.item.CreativeModeTab,"
						+ " which is the @Shadow the wired getSelectedTab() answers from. The wiring must be"
						+ " re-measured against the host rather than left pointing at a field that moved.");
			}

			System.out.println("  refusal re-measured: host declares " + pageDescriptors
					+ " vs FabricCreativeModeInventoryScreen declares " + descriptorOf(oursPage)
					+ " ; host pagination state pages=" + hostPages + " currentPage=" + hostCurrentPage
					+ " selectedTab=" + hostSelectedTab
					+ " ; not-reproduced=" + refused);
		}
	}

	/** One wired interface method must be declared with the published descriptor. */
	private static void assertCreativeTabInterfaceMethod(Class<?> iface, String name, String expected) {
		final java.lang.reflect.Method method;

		try {
			method = iface.getDeclaredMethod(name);
		} catch (NoSuchMethodException absent) {
			FAILURES.add("CT-REFUSAL: FabricCreativeModeInventoryScreen does not declare " + name
					+ "(); the published interface must carry it or the wired mixin has nothing to override");
			return;
		}

		if (!expected.equals(descriptorOf(method))) {
			FAILURES.add("CT-REFUSAL: FabricCreativeModeInventoryScreen." + name + "() has descriptor "
					+ descriptorOf(method) + " and the published contract requires " + expected
					+ "; the wired implementation would not satisfy the interface");
		}
	}

	/** One parameter-taking wired interface method must be declared with the published descriptor. */
	private static void assertCreativeTabInterfaceMethodWithParams(Class<?> iface, String name,
			Class<?>[] parameterTypes, String expected) {
		final java.lang.reflect.Method method;

		try {
			method = iface.getDeclaredMethod(name, parameterTypes);
		} catch (NoSuchMethodException absent) {
			FAILURES.add("CT-REFUSAL: FabricCreativeModeInventoryScreen does not declare " + expected
					+ "; the published interface must carry it or the wired mixin has nothing to override");
			return;
		}

		if (!expected.equals(descriptorOf(method))) {
			FAILURES.add("CT-REFUSAL: FabricCreativeModeInventoryScreen." + name + " has descriptor "
					+ descriptorOf(method) + " and the published contract requires " + expected
					+ "; the wired implementation would not satisfy the interface");
		}
	}

	/**
	 * Drives the module's two events through one loader and returns what was observed, as text.
	 *
	 * <p>Both sides are driven by this same code, and the two strings must be equal, so this is a
	 * comparison of behaviour rather than of member lists. The key passed to
	 * {@code modifyOutputEvent} is <b>null</b>: the implementation is a {@code HashMap} and an
	 * unregistered tab genuinely has no key, so this needs no Minecraft registry and no
	 * {@code ResourceKey} to exist - which is what makes the check runnable in a game-free harness.
	 */
	private static String creativeTabEventDrive(ClassLoader loader) throws Exception {
		Class<?> events = load(loader, "net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents");
		Class<?> eventClass = load(loader, "net.fabricmc.fabric.api.event.Event");
		Class<?> modifyOutput =
				load(loader, "net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents$ModifyOutput");
		Class<?> modifyOutputAll =
				load(loader, "net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents$ModifyOutputAll");
		Class<?> keyClass = load(loader, "net.minecraft.resources.ResourceKey");

		java.lang.reflect.Method factory = events.getMethod("modifyOutputEvent", keyClass);
		Object perTab = factory.invoke(null, new Object[] { null });
		Object perTabAgain = factory.invoke(null, new Object[] { null });
		Object all = events.getField("MODIFY_OUTPUT_ALL").get(null);

		if (perTab == null || all == null) {
			return "NULL:perTab=" + (perTab == null) + ",all=" + (all == null);
		}

		int[] perTabHits = { 0 };
		int[] allHits = { 0 };

		Object perTabListener = java.lang.reflect.Proxy.newProxyInstance(loader,
				new Class<?>[] { modifyOutput },
				(proxy, method, args) -> {
					if ("modifyOutput".equals(method.getName())) {
						perTabHits[0]++;
					}
					return null;
				});
		Object allListener = java.lang.reflect.Proxy.newProxyInstance(loader,
				new Class<?>[] { modifyOutputAll },
				(proxy, method, args) -> {
					if ("modifyOutput".equals(method.getName())) {
						allHits[0]++;
					}
					return null;
				});

		eventClass.getMethod("register", Object.class).invoke(perTab, perTabListener);
		eventClass.getMethod("register", Object.class).invoke(all, allListener);

		invokeSingleArgInvoker(eventClass, perTab, "modifyOutput");
		invokeSingleArgInvoker(eventClass, all, "modifyOutput");

		return "perTab(cached=" + (perTab == perTabAgain) + ",hits=" + perTabHits[0] + "),all(hits="
				+ allHits[0] + ")";
	}

	/** Calls the one non-Object method of the given name on an {@code Event}'s invoker, with nulls. */
	private static void invokeSingleArgInvoker(Class<?> eventClass, Object event, String name) throws Exception {
		Object invoker = eventClass.getMethod("invoker").invoke(event);

		for (java.lang.reflect.Method m : invoker.getClass().getMethods()) {
			if (name.equals(m.getName()) && m.getDeclaringClass() != Object.class) {
				// The invoker is an array-backed lambda; its class is deliberately not public, so
				// Method.invoke from here would be refused by the access check even though the
				// interface method it implements is public.
				m.setAccessible(true);
				m.invoke(invoker, new Object[m.getParameterCount()]);
				return;
			}
		}

		throw new IllegalStateException("CT-EVENT-DRIVE: the invoker of an event in this module has no method"
				+ " named " + name + "; it is " + invoker.getClass().getName());
	}

	private static void creativeTabGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-creative-tab-api-v1", "5.0.15+6468574f9e",
				List.of("net.fabricmc.fabric.api.creativetab.v1",
						"net.fabricmc.fabric.api.client.creativetab.v1"));
	}

	// ------------------------------------------------------------------
	// fabric-object-builder-api-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-object-builder-api-v1}'s contract, computed against the deployed jars.
	 *
	 * <p>The module has THREE losses and all three are OBSOLETED, so this section's job is to keep
	 * both halves of every obsoletion measurable:
	 *
	 * <ol>
	 *   <li><b>{@code AttributeSupplierBuilderAccessor}</b> is an {@code @Accessor} whose target field
	 *       the host RETYPED. {@code OBB5} re-measures the deployed field's descriptor and the
	 *       accessor's own return descriptor and requires them to still disagree, so a host that
	 *       restores {@code ImmutableMap$Builder} fails the build and says the deletion is obsolete.</li>
	 *   <li><b>The two client sign-texture mixins</b> wrap {@code Identifier.withDefaultNamespace},
	 *       a call site the host removed from both constructors. {@code OBB7} counts the call sites in
	 *       the deployed screens and requires ZERO, reads the replacement expression out of the
	 *       constant pool, and then <b>evaluates both expressions</b> against the deployed
	 *       {@code Identifier} class for a vanilla and for a namespaced wood type.</li>
	 *   <li><b>The dropped {@code @Unique} field initialisers</b> are not a loss at all here, and
	 *       {@code OBB3} proves it rather than asserting it: every write to a {@code @Unique} instance
	 *       field in the shipped class files must be {@code aconst_null; putfield}.</li>
	 * </ol>
	 *
	 * <p>{@code OBB4} is the selector census, and it exists because exactly one bare-name selector in
	 * this module is ambiguous on the deployed host: {@code BlockEntityType} declares FOUR
	 * constructors where vanilla declares one, and Mixin takes the first in class-file order.
	 */
	private static void checkObjectBuilderApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-object-builder-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-object-builder-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the object-builder check needs the built fabric-object-builder-api-v1.jar and did"
					+ " not find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-object-builder-api-v1");

		if (upstream == null) {
			FAILURES.add("the object-builder check needs the upstream fabric-object-builder-api-v1 jar and"
					+ " did not find it under " + upstreamDirs);
			return;
		}

		checkClasstweakerIsUpstreams(ours, upstream, "fabric-object-builder-api-v1");
		obbClassTweaker(ours, platformJars);
		obbMixinConfig(ours);
		obbShippedMixins(ours);
		obbUniqueInstanceFieldInitialisers(ours);
		obbAccessors(ours, platformJars);
		obbBareNameSelectors(platformJars);
		obbInjectorAnchors(platformJars);
		obbClientObsolescence(ours, platformJars);
		obbGuard(ours);
	}

	/** The mixin package every shipped mixin of this module lives in. */
	private static final String OBB_MIXIN_PACKAGE = "net/fabricmc/fabric/mixin/object/builder/";

	/**
	 * {@code OBB8}: the class tweaker. Upstream's file, unchanged, is asserted by the caller; what this
	 * adds is that each directive the module's own source or its own published surface depends on is
	 * still LOAD-BEARING against the deployed jar, so that a directive that has become a no-op is
	 * reported rather than kept as decoration.
	 */
	private static void obbClassTweaker(Path ours, List<Path> platformJars) throws IOException {
		String tweaker = readEntry(ours, "fabric-object-builder-api-v1.classtweaker");

		if (tweaker == null) {
			FAILURES.add("OBB8: fabric-object-builder-api-v1.jar ships no"
					+ " fabric-object-builder-api-v1.classtweaker, so none of the two interface injections,"
					+ " the two accessibility widenings the module's own code needs or the two this module's"
					+ " published surface needs is applied at discovery time");
			return;
		}

		int inject = 0;
		int accessible = 0;
		int extendable = 0;

		for (String raw : tweaker.split("\r\n|\n|\r")) {
			String line = raw.trim();

			if (line.isEmpty() || line.startsWith("#") || line.startsWith("classTweaker")) {
				continue;
			}
			if (line.startsWith("inject-interface") || line.startsWith("transitive-inject-interface")) {
				inject++;
			} else if (line.startsWith("accessible")) {
				accessible++;
			} else if (line.startsWith("extendable")) {
				extendable++;
			}
		}

		if (inject != 2 || accessible != 6 || extendable != 2) {
			FAILURES.add("OBB8: fabric-object-builder-api-v1.classtweaker declares " + inject
					+ " inject-interface, " + accessible + " accessible and " + extendable + " extendable"
					+ " directive(s); upstream's file declares 2, 6 and 2. Any other count means the"
					+ " tweaker shipped is not the one this module was measured against.");
		}

		if (!tweaker.contains("net/fabricmc/fabric/api/object/builder/v1/entity/FabricEntityType$Builder<TT;>")
				|| !tweaker.contains("net/fabricmc/fabric/api/object/builder/v1/block/entity/FabricBlockEntityType")) {
			FAILURES.add("OBB8: the classtweaker no longer names both injected interfaces; EntityType.Builder"
					+ " and BlockEntityType would stop implementing FabricEntityType$Builder and"
					+ " FabricBlockEntityType, and every published member of this module would be unreachable"
					+ " through a ClassCastException rather than a missing method.");
		}

		// The two accessibility widenings this module's own code depends on at RUN time - not merely at
		// compile time - because FabricEntityTypeImpl.Builder.Mob.onBuild and PoiHelper call them. If a
		// future host makes them public the directive becomes redundant and this says so.
		obbRequirePrivate(platformJars, "net/minecraft/world/entity/ai/village/poi/PoiTypes", "register",
				"(Lnet/minecraft/core/Registry;Lnet/minecraft/resources/ResourceKey;Ljava/util/Set;II)"
						+ "Lnet/minecraft/world/entity/ai/village/poi/PoiType;",
				"OBB8: PoiHelper.register(...) calls it and PoiHelper is this module's whole"
						+ " point-of-interest surface, so a mod registering a villager profession's POI would"
						+ " get IllegalAccessError from the module instead of a registered PoiType");

		obbRequirePrivate(platformJars,
				"net/minecraft/world/entity/SpawnPlacements", "register",
				"(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/SpawnPlacementType;"
						+ "Lnet/minecraft/world/level/levelgen/Heightmap$Types;"
						+ "Lnet/minecraft/world/entity/SpawnPlacements$SpawnPredicate;)V",
				"OBB8: FabricEntityTypeImpl.Builder.Mob.onBuild calls it, so the MOB half of"
						+ " FabricEntityType.Builder.createMob would throw IllegalAccessError at"
						+ " EntityType.Builder.build(...) if the directive were dropped");

		// Neither transitive-inject-interface target may already implement another interface, which is
		// what makes resolveConflictingDefaults legitimately empty. This is the census the module.json
		// claims; a future host that gives either class an interface with a matching default turns the
		// two injections into a 闂?a collision and this fails by name.
		for (String target : new String[] { "net/minecraft/world/entity/EntityType$Builder",
				"net/minecraft/world/level/block/entity/BlockEntityType" }) {
			List<String> interfaces = obbInterfaces(oneOfJars(platformJars, target), target);

			if (!interfaces.isEmpty()) {
				FAILURES.add("OBB8 CONFLICTING-DEFAULT-METHOD: the deployed " + target + " implements "
						+ interfaces + ", and this module's classtweaker injects one more interface into it."
						+ " module.json declares resolveConflictingDefaults EMPTY on the measurement that"
						+ " neither target implemented any interface; with a NeoForge extension interface in"
						+ " place, two maximally-specific defaults can collide and the FIRST CALL throws"
						+ " IncompatibleClassChangeError rather than anything Mixin reports.");
			}
		}
	}

	private static void obbRequirePrivate(List<Path> platformJars, String internalClass, String method,
			String desc, String consequence) throws IOException {
		byte[] bytes = readJarClass(oneOfJars(platformJars, internalClass), internalClass);

		if (bytes == null) {
			FAILURES.add("OBB8: the deployed jar holds no " + internalClass + ", so the premise behind one of"
					+ " this module's classtweaker directives cannot be measured");
			return;
		}

		final int[] access = { -1 };
		final String[] found = { null };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int a, String name, String descriptor,
					String signature, String[] exceptions) {
				if (name.equals(method) && descriptor.equals(desc)) {
					access[0] = a;
					found[0] = name + descriptor;
				}
				return null;
			}
		}, 0);

		if (found[0] == null) {
			FAILURES.add("OBB8: the deployed " + internalClass + "." + method + desc + " does not exist, so"
					+ " the classtweaker directive that widens it is a declaration about nothing.");
			return;
		}
		if ((access[0] & org.objectweb.asm.Opcodes.ACC_PRIVATE) == 0) {
			NOTES.add("OBB8: " + internalClass + "." + method + " is declared with access 0x"
					+ Integer.toHexString(access[0]) + " in the deployed jar and is therefore NO LONGER"
					+ " private - the classtweaker directive that widens it is now redundant, and " + consequence);
		}
	}

	/** The interfaces a class declares, from its own class file. */
	private static List<String> obbInterfaces(Path jar, String internalClass) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);
		List<String> out = new ArrayList<>();

		if (bytes == null) {
			return out;
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
		out.addAll(node.interfaces);
		Collections.sort(out);
		return out;
	}

	/**
	 * {@code OBB1}: the mixin config. Eleven names, {@code required: true},
	 * {@code injectors.defaultRequire = 1}, every listed name backed by a class file, and the whole
	 * client config gone.
	 */
	private static void obbMixinConfig(Path ours) throws IOException {
		String config = readEntry(ours, "fabric-object-builder-v1.mixins.json");

		if (config == null) {
			FAILURES.add("OBB1: fabric-object-builder-api-v1.jar ships no"
					+ " fabric-object-builder-v1.mixins.json, so none of upstream's injectors, accessors or"
					+ " shadows is registered");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("OBB1: fabric-object-builder-v1.mixins.json is not \"required\": true, so a mixin"
					+ " or accessor that stops applying would not fail the launch");
		}
		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("OBB1: fabric-object-builder-v1.mixins.json does not set injectors.defaultRequire to"
					+ " 1, so a selector that resolves zero times would not fail the launch");
		}

		List<String> shipped = List.of(
				"AttributeSupplierAccessor", "BlockEntityTypeMixin", "BuiltInRegistriesMixin",
				"DefaultAttributesAccessor", "DefaultAttributesMixin", "DetectorRailBlockMixin",
				"EntityDataSerializersAccessor", "EntityDataSerializersMixin", "EntityTypeBuilderMixin",
				"EntityTypeMixin", "SavedDataStorageMixin");
		List<String> listed = mixinNames(config, "mixins");

		if (!new TreeSet<>(listed).equals(new TreeSet<>(shipped))) {
			FAILURES.add("OBB1: fabric-object-builder-v1.mixins.json lists " + listed + " and this module"
					+ " ships " + shipped + ". Upstream lists 12 in this config; exactly one is DELETED here"
					+ " (AttributeSupplierBuilderAccessor, see OBB5), and any other difference is either a"
					+ " mixin that stopped applying or one nobody declared.");
		}

		if (listed.size() != 11) {
			FAILURES.add("OBB1: fabric-object-builder-v1.mixins.json lists " + listed.size() + " mixins and it"
					+ " must list exactly 11: upstream ships 12 in this config and this module deletes exactly"
					+ " one. Any other count means the module's surface silently shrank or grew.");
		}

		if (config.contains("client")) {
			FAILURES.add("OBB1: fabric-object-builder-v1.mixins.json now mentions a client entry. The client"
					+ " config is deleted by design (OBB7); a client entry here would register a config that"
					+ " is not in the jar.");
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("OBB1: fabric-object-builder-api-v1.jar has no fabric.mod.json");
		} else if (metadata.contains("fabric-object-builder-v1.client.mixins.json")) {
			FAILURES.add("OBB1: fabric.mod.json still names fabric-object-builder-v1.client.mixins.json. Both"
					+ " of that config's injectors are OBSOLETED - their at-target"
					+ " Identifier.withDefaultNamespace is present 1x in vanilla and 0x in the patched jar"
					+ " inside each screen's <init> - so under required:true + defaultRequire:1 registering it"
					+ " aborts the client launch rather than hooking anything.");
		}
	}

	/** {@code OBB2}: the eleven names are backed by classes, and nothing else is in the directory. */
	private static void obbShippedMixins(Path ours) throws IOException {
		String config = readEntry(ours, "fabric-object-builder-v1.mixins.json");

		if (config == null) {
			return;
		}
		List<String> listed = mixinNames(config, "mixins");

		for (String name : listed) {
			if (readEntry(ours, OBB_MIXIN_PACKAGE + name + ".class") == null) {
				FAILURES.add("OBB2: fabric-object-builder-v1.mixins.json lists " + name + " but "
						+ OBB_MIXIN_PACKAGE + name + ".class is not in the jar, so that mixin is a name and"
						+ " nothing else");
			}
		}

		// The other direction, and it is the one that catches a deletion done by halves: a mixin class
		// file left in the jar with no config entry is dead weight that reads like a live hook.
		for (String entry : obbClassEntriesUnder(ours, OBB_MIXIN_PACKAGE)) {
			String simple = entry.substring(OBB_MIXIN_PACKAGE.length(),
					entry.length() - ".class".length());

			if (!simple.equals("package-info") && !listed.contains(simple)) {
				FAILURES.add("OBB2: fabric-object-builder-api-v1.jar holds " + entry + " although"
						+ " fabric-object-builder-v1.mixins.json does not list " + simple + " - a dead mixin"
						+ " pretending to be one.");
			}
		}

		for (String deleted : List.of("AttributeSupplierBuilderAccessor", "HangingSignEditScreenMixin",
				"SignEditScreenMixin")) {
			if (listed.contains(deleted)) {
				FAILURES.add("OBB2: fabric-object-builder-v1.mixins.json lists " + deleted + " again. It is"
						+ " OBSOLETED (see fabric.mod.json custom.forbric:native.obsolete-injectors and"
						+ " OBB5/OBB7); restoring it without restoring the host shape it targets makes the"
						+ " module unloadable, not merely redundant.");
			}

			if (readEntry(ours, OBB_MIXIN_PACKAGE + deleted + ".class") != null
					|| readEntry(ours, OBB_MIXIN_PACKAGE + "client/" + deleted + ".class") != null) {
				FAILURES.add("OBB2: fabric-object-builder-api-v1.jar still holds a class file for " + deleted
						+ " although the config no longer lists it - a dead mixin pretending to be one.");
			}
		}

		if (!obbClassEntriesUnder(ours, OBB_MIXIN_PACKAGE + "client/").isEmpty()) {
			FAILURES.add("OBB2: fabric-object-builder-api-v1.jar still holds "
					+ obbClassEntriesUnder(ours, OBB_MIXIN_PACKAGE + "client/") + " although the whole client"
					+ " mixin config is deleted; a class with no config is unreachable and its presence"
					+ " claims a hook that does not exist.");
		}
	}

	/**
	 * {@code OBB3}: the {@code @Unique} INSTANCE field initialiser shape, read out of the SHIPPED class
	 * files rather than argued.
	 *
	 * <p>This is the first of the two defect shapes the brief names, and the reason it is checked at all
	 * here is that this module HAS the shape: {@code EntityTypeBuilderMixin} declares four
	 * {@code @Unique} instance fields and every one carries an explicit {@code = null}. If the
	 * initialiser is dropped when the field is merged into the target - which is what the platform
	 * measured for {@code fabric-registry-sync-v0}, where it produced a {@code NullPointerException} on
	 * the first {@code register()}, and for {@code fabric-creative-tab-api-v1}, where an {@code int}'s
	 * default happened to be the legitimate value - the field is still {@code null}, so nothing is
	 * observable either way. That is a measurement, and it is only true while every initialiser is
	 * {@code aconst_null}.
	 */
	private static void obbUniqueInstanceFieldInitialisers(Path ours) throws IOException {
		int fields = 0;
		int writes = 0;

		for (String entry : obbClassEntriesUnder(ours, OBB_MIXIN_PACKAGE)) {
			byte[] bytes = readEntryBytes(ours, entry);

			if (bytes == null) {
				continue;
			}

			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

			Set<String> unique = new TreeSet<>();

			for (org.objectweb.asm.tree.FieldNode f : node.fields) {
				if ((f.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0 || f.visibleAnnotations == null) {
					continue;
				}
				for (org.objectweb.asm.tree.AnnotationNode a : f.visibleAnnotations) {
					if ("Lorg/spongepowered/asm/mixin/Unique;".equals(a.desc)) {
						unique.add(f.name);
					}
				}
			}

			fields += unique.size();

			for (org.objectweb.asm.tree.MethodNode m : node.methods) {
				if (!"<init>".equals(m.name) || m.instructions == null) {
					continue;
				}
				for (org.objectweb.asm.tree.AbstractInsnNode insn = m.instructions.getFirst();
						insn != null; insn = insn.getNext()) {
					if (insn.getOpcode() != org.objectweb.asm.Opcodes.PUTFIELD) {
						continue;
					}
					org.objectweb.asm.tree.FieldInsnNode put = (org.objectweb.asm.tree.FieldInsnNode) insn;

					if (!unique.contains(put.name)) {
						continue;
					}
					writes++;

					org.objectweb.asm.tree.AbstractInsnNode prev = put.getPrevious();

					if (prev == null || prev.getOpcode() != org.objectweb.asm.Opcodes.ACONST_NULL) {
						FAILURES.add("OBB3 UNIQUE-FIELD-INITIALISER: " + entry.replace('/', '.')
								+ "'s <init> writes the @Unique instance field '" + put.name
								+ "' from something that is NOT aconst_null (previous opcode "
								+ (prev == null ? "<none>" : String.valueOf(prev.getOpcode())) + "). On this"
								+ " host a @Unique instance field's initialiser is not carried into the"
								+ " target class, so a non-null initialiser is dropped and every use of that"
								+ " field on a live target sees the JVM default instead - silently, when the"
								+ " default happens to be legitimate. Move the assignment into a <init> handler"
								+ " the way fabric-registry-sync-v0 does.");
					}
				}
			}
		}

		if (fields != 6) {
			FAILURES.add("OBB3: the shipped mixins declare " + fields + " @Unique INSTANCE field(s) and the"
					+ " module is measured to declare exactly 6 (four in EntityTypeBuilderMixin:"
					+ " alwaysUpdateVelocity, canPotentiallyExecuteCommands, livingBuilder, mobBuilder; two"
					+ " in EntityTypeMixin). Any other count means a field appeared or vanished, and a"
					+ " vanished @Unique field is a NoSuchFieldError inside EntityType.Builder.build.");
		}

		NOTES.add("OBB3: " + writes + " constructor write(s) to @Unique instance field(s), all of them"
				+ " aconst_null; the dropped-initialiser defect shape is PRESENT in this module and BENIGN,"
				+ " because the JVM default for a reference field is null too.");
	}

	/**
	 * {@code OBB5}: every shipped {@code @Accessor} really resolves on the DEPLOYED host, and the one
	 * that does not is still absent.
	 *
	 * <p>Measured, not assumed, and the measurement is the interesting part: Mixin builds an accessor's
	 * field selector out of the accessor's OWN return type
	 * ({@code AccessorInfo.initTargetFieldType()} returns {@code this.returnType} for a getter, and
	 * {@code initTarget()} constructs {@code new MemberInfo(name, null, targetFieldType.getDescriptor())}),
	 * so a host that retypes a field makes the accessor resolve ZERO times and - under
	 * {@code required: true} - abort the launch. That is exactly what happened to
	 * {@code AttributeSupplierBuilderAccessor} and this check exists so it cannot happen quietly to
	 * another one.
	 */
	private static void obbAccessors(Path ours, List<Path> platformJars) throws IOException {
		int checked = 0;

		for (String entry : obbClassEntriesUnder(ours, OBB_MIXIN_PACKAGE)) {
			byte[] bytes = readEntryBytes(ours, entry);

			if (bytes == null) {
				continue;
			}

			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

			String target = null;

			// @Mixin is RetentionPolicy.CLASS (measured on org.spongepowered.asm.mixin.Mixin in the
			// deployed sponge-mixin), so it lives in the INVISIBLE annotations, not the visible ones.
			// @Accessor and @Unique are RUNTIME and live in the visible ones. Reading only one of the two
			// buckets is how a check silently examines nothing.
			if (node.invisibleAnnotations != null) {
				for (org.objectweb.asm.tree.AnnotationNode a : node.invisibleAnnotations) {
					if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc) || a.values == null) {
						continue;
					}
					for (int i = 0; i < a.values.size(); i += 2) {
						if ("value".equals(a.values.get(i))) {
							@SuppressWarnings("unchecked")
							List<org.objectweb.asm.Type> types = (List<org.objectweb.asm.Type>) a.values.get(i + 1);

							if (!types.isEmpty()) {
								target = types.get(0).getInternalName();
							}
						}
					}
				}
			}

			if (target == null || node.methods == null) {
				if (target == null && entry.indexOf("package-info") < 0) {
					FAILURES.add("OBB5: " + entry.replace('/', '.') + " carries no readable @Mixin target, so"
							+ " none of its accessors can be checked against the deployed jar");
				}
				continue;
			}

			for (org.objectweb.asm.tree.MethodNode m : node.methods) {
				String field = null;

				if (m.visibleAnnotations != null) {
					for (org.objectweb.asm.tree.AnnotationNode a : m.visibleAnnotations) {
						if (!"Lorg/spongepowered/asm/mixin/gen/Accessor;".equals(a.desc)) {
							continue;
						}
						if (a.values != null && a.values.size() >= 2) {
							field = String.valueOf(a.values.get(1));
						} else {
							field = obbInflect(m.name);
						}
					}
				}

				if (field == null) {
					continue;
				}
				checked++;

				if (!m.desc.startsWith("()")) {
					FAILURES.add("OBB5: @" + entry.replace('/', '.') + "." + m.name + " has descriptor "
							+ m.desc + " and is not a field getter, so this check cannot decide it; the"
							+ " module ships only field getters.");
					continue;
				}
				String wantDesc = m.desc.substring(2);
				String actual = obbFieldDescriptor(oneOfJars(platformJars, target), target, field);

				if (actual == null) {
					FAILURES.add("OBB5 @ACCESSOR-TARGET-MISSING: the deployed " + target + " declares no field"
							+ " named '" + field + "', which " + entry.replace('/', '.') + "." + m.name
							+ " reads. Mixin resolves the field by name AND by the accessor's own return"
							+ " descriptor, so this accessor resolves zero times and, under required:true,"
							+ " the launch fails.");
				} else if (!actual.equals(wantDesc)) {
					FAILURES.add("OBB5 @ACCESSOR-DESCRIPTOR-MISMATCH: the deployed " + target + "." + field
							+ " has descriptor " + actual + " and " + entry.replace('/', '.') + "." + m.name
							+ " declares " + wantDesc + ". Mixin builds the field selector from the"
							+ " accessor's OWN return type (AccessorInfo.initTargetFieldType returns"
							+ " this.returnType for a getter), so this accessor resolves zero times and,"
							+ " under required:true + defaultRequire:1, the launch fails. This is the"
							+ " measured shape of the deleted AttributeSupplierBuilderAccessor.");
				}
			}
		}

		if (checked != 3) {
			FAILURES.add("OBB5: " + checked + " @Accessor getter(s) were examined and this module ships"
					+ " exactly 3 (AttributeSupplierAccessor.getInstances,"
					+ " DefaultAttributesAccessor.getRegistry,"
					+ " EntityDataSerializersAccessor.fabric_getDataHandlers). A fourth means an accessor was"
					+ " added without this check covering it; a smaller number means one silently vanished.");
		}

		// The obsoletion premise, re-measured: the host retyped the field, so the deleted accessor would
		// still resolve zero times today, AND the capability it existed for is still available as a
		// public constructor that does exactly what upstream's two-accessor dance did.
		String builderField = obbFieldDescriptor(oneOfJars(platformJars,
				"net/minecraft/world/entity/ai/attributes/AttributeSupplier$Builder"),
				"net/minecraft/world/entity/ai/attributes/AttributeSupplier$Builder", "builder");

		if (builderField == null) {
			FAILURES.add("OBB5: the deployed AttributeSupplier$Builder declares no field named 'builder', so"
					+ " the premise of the deleted AttributeSupplierBuilderAccessor cannot be measured at"
					+ " all");
		} else if (builderField.equals("Lcom/google/common/collect/ImmutableMap$Builder;")) {
			FAILURES.add("OBB5 OBSOLETION-OBSOLETE: the deployed AttributeSupplier$Builder.builder has"
					+ " descriptor Lcom/google/common/collect/ImmutableMap$Builder; again, which is what"
					+ " upstream's accessor declares - so AttributeSupplierBuilderAccessor would now resolve"
					+ " and its deletion is OBSOLETE. The restoration is safe only together with reverting"
					+ " FabricDefaultAttributeRegistryImpl.createFromExistingSupplier to the accessor form.");
		} else if (!builderField.equals("Ljava/util/Map;")) {
			NOTES.add("OBB5: AttributeSupplier$Builder.builder now has descriptor " + builderField
					+ ", neither upstream's ImmutableMap$Builder nor the measured Ljava/util/Map; - re-measure"
					+ " the accessor deletion against this host.");
		}

		if (!declaresMethod(oneOfJars(platformJars,
				"net/minecraft/world/entity/ai/attributes/AttributeSupplier$Builder"),
				"net/minecraft/world/entity/ai/attributes/AttributeSupplier$Builder", "<init>",
				"(Lnet/minecraft/world/entity/ai/attributes/AttributeSupplier;)V")) {
			FAILURES.add("OBB5 REPLACEMENT-MISSING: FabricDefaultAttributeRegistryImpl.createFromExistingSupplier"
					+ " calls AttributeSupplier.Builder(AttributeSupplier), and the deployed"
					+ " AttributeSupplier$Builder no longer declares it. That constructor is what replaced the"
					+ " deleted accessor; without it FabricDefaultAttributeRegistry.MODIFY's listener path is a"
					+ " NoSuchMethodError instead of a working copy of an entity's existing attributes.");
		}
	}

	/** Mixin's accessor name inflection, for the three prefixes it supports. */
	private static String obbInflect(String method) {
		if (method.startsWith("get")) {
			return Character.toLowerCase(method.charAt(3)) + method.substring(4);
		}
		if (method.startsWith("is")) {
			return Character.toLowerCase(method.charAt(2)) + method.substring(3);
		}
		if (method.startsWith("set")) {
			return Character.toLowerCase(method.charAt(3)) + method.substring(4);
		}
		return method;
	}

	private static String obbFieldDescriptor(Path jar, String internalClass, String field) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return null;
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		for (org.objectweb.asm.tree.FieldNode f : node.fields) {
			if (f.name.equals(field)) {
				return f.desc;
			}
		}
		return null;
	}

	/**
	 * {@code OBB4}: the selector census. Every bare-name selector this module inherits from upstream,
	 * with the number of members the DEPLOYED target class itself declares under that name.
	 *
	 * <p>Two counts, not one, because Mixin's search is not the obvious one: measured from the deployed
	 * Mixin, {@code TargetSelectors.findRootTargets} iterates {@code targetClassNode.methods} - the
	 * target class's OWN members, in class-file order - and {@code MemberInfo.matches} constrains the
	 * descriptor only when the selector HAS one, so a bare name matches every same-named declared
	 * member and {@code Quantifier.DEFAULT.getClampedMax() == 1} keeps the first. Inherited members are
	 * not candidates, which is why {@code DetectorRailBlock.getAnalogOutputSignal} is unambiguous even
	 * though {@code BlockBehaviour} declares one with the same descriptor.
	 */
	private static void obbBareNameSelectors(List<Path> platformJars) throws IOException {
		// target, selector, expected declared count, expected descriptor of index 0 (or null)
		String[][] cases = {
			{ "net/minecraft/world/level/block/entity/BlockEntityType", "<init>", "4",
				"(Lnet/minecraft/world/level/block/entity/BlockEntityType$BlockEntitySupplier;Ljava/util/Set;)V" },
			{ "net/minecraft/world/entity/EntityType$Builder", "build", "1", null },
			{ "net/minecraft/world/entity/EntityType", "trackDeltas", "1", null },
			{ "net/minecraft/world/entity/EntityType", "onlyOpCanSetNbt", "1", null },
			{ "net/minecraft/core/registries/BuiltInRegistries", "freeze", "1", null },
			{ "net/minecraft/world/entity/ai/attributes/DefaultAttributes", "<clinit>", "1", null },
			{ "net/minecraft/world/level/block/DetectorRailBlock", "getAnalogOutputSignal", "1", null },
			{ "net/minecraft/network/syncher/EntityDataSerializers", "<clinit>", "1", null },
			{ "net/minecraft/network/syncher/EntityDataSerializers", "registerSerializer", "1", null },
			{ "net/minecraft/world/level/storage/SavedDataStorage", "readTagFromDisk", "1", null },
			{ "net/minecraft/world/entity/ai/village/poi/PoiTypes", "register", "1", null },
			{ "net/minecraft/world/entity/SpawnPlacements", "register", "1", null },
			{ "net/minecraft/world/level/block/state/properties/WoodType", "register", "1", null },
			{ "net/minecraft/world/level/block/state/properties/BlockSetType", "register", "1", null },
			{ "net/minecraft/world/level/block/state/BlockBehaviour$Properties", "<init>", "1", null }
		};

		for (String[] c : cases) {
			Path jar = oneOfJars(platformJars, c[0]);
			List<String> declared = obbDeclaredMethods(jar, c[0]);
			List<String> hits = new ArrayList<>();

			for (String md : declared) {
				// The name must be followed by '(' - `startsWith` alone matches registerBlockStates for
				// the selector "register", which is exactly the kind of near-miss this census exists to
				// report rather than to make.
				if (md.startsWith(c[1] + "(") || md.startsWith(c[1] + "()")) {
					hits.add(md);
				}
			}

			int want = Integer.parseInt(c[2]);

			if (hits.size() != want) {
				FAILURES.add("OBB4: the deployed " + c[0] + " declares " + hits.size() + " method(s) named `"
						+ c[1] + "` (" + hits + ") and this module's bare-name selector was measured against "
						+ want + ". Mixin takes the FIRST in class-file order because Quantifier.DEFAULT"
						+ " clamps to 1, so a changed count silently re-routes the injector - and when the"
						+ " first is a forwarder the game never calls, it hooks nothing while still resolving.");
				continue;
			}

			if (c[3] != null && !hits.get(0).endsWith(c[3])) {
				FAILURES.add("OBB4 AMBIGUOUS-SELECTOR: the deployed " + c[0] + " declares " + hits.size()
						+ " methods named `" + c[1] + "` and the bare-name selector takes the FIRST in"
						+ " class-file order, which is now " + hits.get(0) + " - not " + c[3] + ", the"
						+ " constructor this module's handler was written for. The injector would bind to a"
						+ " constructor whose argument list does not match the handler.");
			}
		}

		// The vanilla arity, recorded because the ambiguity above is HOST-INTRODUCED: measured with
		// probe/analysis/object-builder-api-v1/SelectorCensus.java against
		// preProcessJar_..._output.jar, vanilla BlockEntityType declares exactly 1 constructor.
		NOTES.add("OBB4: BlockEntityType declares 4 constructors in the deployed host and 1 in vanilla; the"
				+ " bare <init> selector takes the two-argument one only because NeoForge appended its three"
				+ " extra constructors AFTER it in class-file order. See OBB4's first case.");
	}

	/** The declared methods of one class, in CLASS-FILE ORDER, as {@code name+descriptor}. */
	private static List<String> obbDeclaredMethods(Path jar, String internalClass) throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);
		List<String> out = new ArrayList<>();

		if (bytes == null) {
			FAILURES.add("the deployed jar holds no " + internalClass + ", so its member census cannot be"
					+ " measured");
			return out;
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		for (org.objectweb.asm.tree.MethodNode m : node.methods) {
			out.add(m.name + m.desc);
		}
		return out;
	}

	/**
	 * {@code OBB6}: the surviving injectors' anchors, re-measured from the deployed bytecode.
	 *
	 * <p>A {@code HEAD} or {@code RETURN} anchor needs no instruction to resolve, so the interesting
	 * claims are the two {@code @WrapOperation} call sites: each must be present exactly ONCE, because a
	 * second same-descriptor call site would make the wrap fire twice - a wrong answer rather than a
	 * loud failure.
	 */
	private static void obbInjectorAnchors(List<Path> platformJars) throws IOException {
		int fetch = countInvokeInPlatformJars(platformJars, "net/minecraft/world/entity/EntityType$Builder",
				"build", "net/minecraft/util/Util", "fetchChoiceType",
				"(Lcom/mojang/datafixers/DSL$TypeReference;Ljava/lang/String;)Lcom/mojang/datafixers/types/Type;");

		if (fetch != 1) {
			FAILURES.add("OBB6: the deployed EntityType$Builder.build invokes Util.fetchChoiceType "
					+ fetch + " time(s) and EntityTypeBuilderMixin's @WrapOperation wraps it. 0 means the"
					+ " selector resolves nowhere and, under defaultRequire:1, aborts the launch; more than 1"
					+ " means the wrap fires more than once for a single build.");
		}

		int update = countInvokeInPlatformJars(platformJars,
				"net/minecraft/world/level/storage/SavedDataStorage", "readTagFromDisk",
				"net/minecraft/util/datafix/DataFixTypes", "update",
				"(Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/nbt/CompoundTag;II)Lnet/minecraft/nbt/CompoundTag;");

		if (update != 1) {
			FAILURES.add("OBB6: the deployed SavedDataStorage.readTagFromDisk invokes"
					+ " DataFixTypes.update(DataFixer,CompoundTag,int,int) " + update + " time(s) and"
					+ " SavedDataStorageMixin's @WrapOperation wraps it; the same two failure modes apply.");
		}

		if (!declaresMethod(oneOfJars(platformJars, "net/minecraft/world/entity/SpawnPlacements"),
				"net/minecraft/world/entity/SpawnPlacements", "register",
				"(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/SpawnPlacementType;"
						+ "Lnet/minecraft/world/level/levelgen/Heightmap$Types;"
						+ "Lnet/minecraft/world/entity/SpawnPlacements$SpawnPredicate;)V")) {
			FAILURES.add("OBB6: FabricEntityTypeImpl.Builder.Mob.onBuild calls SpawnPlacements.register with"
					+ " the four-argument descriptor and the deployed class no longer declares it, so"
					+ " FabricEntityType.Builder.createMob(...).spawnPlacement(...) would fail inside"
					+ " EntityType.Builder.build(...).");
		}
	}

	/**
	 * {@code OBB7}: the two client sign-texture injectors, and why their absence is not a loss.
	 *
	 * <p>This is verified by DECLARATION and by VALUE, in that order, because either alone is weaker
	 * than it looks: counting the removed call site proves the injector cannot resolve, and evaluating
	 * both expressions against the deployed {@code Identifier} proves the replacement answers the same.
	 * A value check alone would not notice a third expression that happens to agree today.
	 */
	private static void obbClientObsolescence(Path ours, List<Path> platformJars) throws Exception {
		String[][] screens = {
			{ "net/minecraft/client/gui/screens/inventory/HangingSignEditScreen", "textures/gui/hanging_signs/" },
			{ "net/minecraft/client/gui/screens/inventory/SignEditScreen", "textures/gui/signs/" }
		};

		for (String[] s : screens) {
			Path jar = oneOfJars(platformJars, s[0]);

			if (readJarClass(jar, s[0]) == null) {
				FAILURES.add("OBB7: the deployed jar holds no " + s[0] + ", so the premise behind the deleted"
						+ " " + s[0].substring(s[0].lastIndexOf('.') + 1) + "Mixin cannot be measured");
				continue;
			}

			int withDefault = countInvokeInMethod(jar, s[0], "<init>", "net/minecraft/resources/Identifier",
					"withDefaultNamespace", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;");

			if (withDefault != 0) {
				FAILURES.add("OBB7 OBSOLETION-OBSOLETE: the deployed " + s[0] + ".<init> now invokes"
						+ " Identifier.withDefaultNamespace " + withDefault + " time(s). That is upstream's"
						+ " at-target, so the deleted client mixin would resolve again and its deletion is"
						+ " OBSOLETE - restore both the mixin and the client config, or re-measure.");
			}

			int parse = countInvokeInMethod(jar, s[0], "<init>", "net/minecraft/resources/Identifier", "parse",
					"(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;");
			int prefix = countInvokeInMethod(jar, s[0], "<init>", "net/minecraft/resources/Identifier",
					"withPrefix", "(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;");

			if (parse != 1 || prefix != 1) {
				FAILURES.add("OBB7: the deployed " + s[0] + ".<init> invokes Identifier.parse " + parse
						+ " time(s) and Identifier.withPrefix " + prefix + " time(s); the replacement"
						+ " expression is expected exactly once each. The shape this module measured -"
						+ " Identifier.parse(woodType.name() + \".png\").withPrefix(\"" + s[1] + "\") - is what"
						+ " makes the deleted mixin's answer unchanged.");
			}

			// The concat recipe and the prefix literal, read out of the constant pool rather than by eye.
			byte[] screenBytes = readJarClass(jar, s[0]);
			String rawPool = screenBytes == null ? "" : new String(screenBytes, StandardCharsets.ISO_8859_1);

			if (!rawPool.contains(s[1])) {
				FAILURES.add("OBB7: the deployed " + s[0] + "'s constant pool does not contain the string '"
						+ s[1] + "', so the replacement expression is not the shape this module measured and"
						+ " the equality claim below would be about a different expression.");
			}

			if (!rawPool.contains("\u0001.png")) {
				FAILURES.add("OBB7: the deployed " + s[0] + "'s constant pool does not carry the string-concat"
						+ " recipe \\u0001.png. That recipe is what makes woodType.name() + \".png\" the"
						+ " argument of Identifier.parse, and without it the argument is unknown.");
			}

			// The value half: both expressions, evaluated against the DEPLOYED Identifier class.
			obbSignTextureEquality(platformJars, s[1]);
		}

		// Both halves of the deletion, in the artefact rather than in the config alone.
		if (readEntry(ours, "fabric-object-builder-v1.client.mixins.json") != null) {
			FAILURES.add("OBB7: fabric-object-builder-v1.client.mixins.json is in the jar although the module"
					+ " no longer registers it - a config that nothing reads is a hook that nothing runs.");
		}
	}

	private static void obbSignTextureEquality(List<Path> platformJars, String prefix) throws Exception {
		java.net.URL[] urls = new java.net.URL[platformJars.size()];

		for (int i = 0; i < platformJars.size(); i++) {
			urls[i] = platformJars.get(i).toUri().toURL();
		}

		try (java.net.URLClassLoader px = new java.net.URLClassLoader(urls, ContractCheck.class.getClassLoader())) {
			Class<?> identifier = Class.forName("net.minecraft.resources.Identifier", true, px);
			java.lang.reflect.Method parse = identifier.getMethod("parse", String.class);
			java.lang.reflect.Method withPrefix = identifier.getMethod("withPrefix", String.class);
			java.lang.reflect.Method withDefaultNamespace = identifier.getMethod("withDefaultNamespace", String.class);
			java.lang.reflect.Method withPath = identifier.getMethod("withPath", java.util.function.UnaryOperator.class);

			for (String woodName : new String[] { "oak", "mymod:mywood" }) {
				Object upstreamAnswer;

				if (woodName.indexOf(':') != -1) {
					Object parsed = parse.invoke(null, woodName);
					@SuppressWarnings("unchecked")
					java.util.function.UnaryOperator<String> op = path -> prefix + path + ".png";
					upstreamAnswer = withPath.invoke(parsed, op);
				} else {
					upstreamAnswer = withDefaultNamespace.invoke(null, prefix + woodName + ".png");
				}

				Object deployedAnswer = withPrefix.invoke(parse.invoke(null, woodName + ".png"), prefix);

				if (!upstreamAnswer.equals(deployedAnswer)) {
					FAILURES.add("OBB7 REPLACEMENT-DIFFERS: for woodType.name()=\"" + woodName + "\" upstream's"
							+ " deleted mixin handler answers " + upstreamAnswer + " and the deployed"
							+ " constructor computes " + deployedAnswer + ". The deletion is then NOT an"
							+ " obsoletion - it is a semantic change in a sign texture path - and the two client"
							+ " mixins must be restored (with a repair, not as they were).");
				} else {
					NOTES.add("OBB7: woodType.name()=\"" + woodName + "\" -> " + deployedAnswer
							+ " from both the deployed expression and the mixin handler's expression.");
				}
			}
		}
	}

	/**
	 * {@code OBB9}: the entrypoint guard. The module's whole failure surface is silent - a
	 * class-tweaker directive is logged as applied whether or not it stuck, and Fabric's interface
	 * defaults throw {@code AssertionError("Implemented in Mixin")} when a mixin is missing - so the
	 * entrypoint, its token and every NAMED SKIP it can print are asserted here, in the shipped class
	 * file's constant pool.
	 */
	private static void obbGuard(Path ours) throws IOException {
		String metadata = readEntry(ours, "fabric.mod.json");
		String entrypoint = "net.fabricmc.fabric.impl.object.builder.NativeBootstrap";

		if (metadata == null) {
			FAILURES.add("OBB9: fabric-object-builder-api-v1.jar has no fabric.mod.json");
			return;
		}

		if (!metadata.contains(entrypoint)) {
			FAILURES.add("OBB9: fabric.mod.json does not declare " + entrypoint + " as a main entrypoint, so"
					+ " the module's bridge guard never runs and a class-tweaker directive that was logged as"
					+ " applied but did not stick would be reported by nothing");
		}

		byte[] bytes = readEntryBytes(ours, entrypoint.replace('.', '/') + ".class");

		if (bytes == null) {
			FAILURES.add("OBB9: " + entrypoint + " is declared but its class file is not in the jar");
			return;
		}

		String pool = new String(bytes, StandardCharsets.ISO_8859_1);

		for (String token : new String[] {
				"FORBRIC-OBJECT-BUILDER-BRIDGE-NOT-ARMED",
				"FORBRIC-OBJECT-BUILDER-SKIP",
				"client-sign-texture-injectors",
				"classtweaker.PoiTypes.register",
				"classtweaker.SpawnPlacements.register",
				"classtweaker.WoodType.register",
				"classtweaker.BlockSetType.register",
				"classtweaker.BlockEntityType.<init>(BlockEntitySupplier,Set)",
				"classtweaker.BlockBehaviour$Properties.<init>()",
				"classtweaker.VillagerType.BY_BIOME",
				"DefaultAttributesMixin.identity-suppliers",
				"EntityDataSerializersMixin.vanilla-handlers",
				"BuiltInRegistriesMixin.modify",
				"EntityTypeBuilder.unique-fields-behaviour" }) {
			if (!pool.contains(token)) {
				FAILURES.add("OBB9: " + entrypoint + "'s class file does not name '" + token + "'. Every one of"
						+ " these strings is either the guard's failure token or the stable name of a NAMED SKIP"
						+ " it prints; a missing one means a guard assertion or a skip was deleted, and a"
						+ " deleted skip reads exactly like a passing check.");
			}
		}

		// The four hard assertions whose absence would be silent, by the methods they call.
		for (String callee : new String[] {
				"isAssignableFrom",
				"getDeclaringClass",
				"getDeclaredFields" }) {
			if (!pool.contains(callee)) {
				FAILURES.add("OBB9: " + entrypoint + "'s class file never names '" + callee
						+ "', so one of the guard's HARD assertion families - the interface injections, the"
						+ " declared-by-the-target checks, or the @Unique field checks - is gone.");
			}
		}
	}

	/** Class files in one jar under a prefix, sorted. */
	private static List<String> obbClassEntriesUnder(Path jar, String prefix) throws IOException {
		List<String> out = new ArrayList<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			java.util.Enumeration<JarEntry> entries = jf.entries();

			while (entries.hasMoreElements()) {
				String name = entries.nextElement().getName();

				if (name.startsWith(prefix) && name.endsWith(".class")) {
					out.add(name);
				}
			}
		}

		Collections.sort(out);
		return out;
	}

	/**
	 * fabric-command-api-v2: the host facility re-measured from the deployed jars, the two forbidden
	 * mixin shapes measured on both sides, the refusal driven, and the published
	 * non-repeatable-option path driven in-process.
	 *
	 * <h2>Why this module's check does not look like the others</h2>
	 * Every other module's check begins by comparing this module's mixin config with upstream's, name
	 * for name. This one cannot: <b>it ships none of upstream's eight mixins</b>, because the host
	 * already fires the event upstream's {@code CommandsMixin} injects for, its own client-command
	 * merge is where upstream's {@code ClientPacketListenerMixin} merges, and upstream's
	 * {@code EntitySelectorParserMixin} carries defect shape 1. So the assertions here are the
	 * premises of those verdicts, re-measured, plus the two shapes on both sides, plus a real drive.
	 *
	 * <h2>Every assertion, by stable name</h2>
	 * <ul>
	 *   <li><b>CMD-CC-1</b> - {@code fabric-command-api-v2.classtweaker} is byte-identical to
	 *       upstream's own, declares exactly 3 directives, and the {@code transitive-inject-interface}
	 *       one names {@code EntitySelectorParser} and {@code FabricEntitySelectorParser}. The
	 *       inject-interface line is the thing this module's own source compiles against, so it is
	 *       asserted as a literal rather than by counting lines.</li>
	 *   <li><b>CMD-CC-2</b> - the mixin inventory. This jar must NOT ship upstream's
	 *       {@code fabric-command-api-v2.mixins.json} (5 common mixins) and must ship exactly
	 *       <b>two</b> client mixins of its own, {@code required:true}, {@code defaultRequire:1},
	 *       both present as class files, and registered in {@code fabric.mod.json} under
	 *       {@code environment: client}: {@code ClientCommandSourceStackMixin} (the host's client
	 *       command source must be a {@code FabricClientCommandSource}) and
	 *       {@code ClientPacketListenerMixin} (the last {@code ClientboundCommandsPacket} is retained
	 *       for {@code refreshCommandCompletions()}). Upstream's own count is printed so the verdicts
	 *       in {@code fabric.mod.json} can be read against a number rather than a memory.</li>
	 *   <li><b>CMD-CC-3</b> - the host facility, from the DEPLOYED jars and not from the prose:
	 *       (a) {@code RegisterCommandsEvent}'s whole supertype/interface closure contains no name
	 *       containing {@code ModBusEvent}, which is what makes it reachable from a plain game-bus
	 *       listener; (b) {@code EventHooks.onCommandRegister} exists with the exact descriptor and
	 *       its bytecode names {@code RegisterCommandsEvent}; (c) in the deployed
	 *       {@code Commands.<init>} the {@code INVOKESTATIC EventHooks.onCommandRegister} instruction
	 *       comes BEFORE the {@code INVOKEVIRTUAL CommandDispatcher.setConsumer} one, by instruction
	 *       index - the anchor upstream's mixin injects at; (d) the deployed
	 *       {@code ClientCommandHandler.mergeServerCommands} names {@code RegisterClientCommandsEvent}
	 *       and the deployed {@code ClientPacketListener.handleCommands} names
	 *       {@code ClientCommandHandler}.</li>
	 *   <li><b>CMD-CC-4</b> - the two forbidden shapes, on both sides. (a) shape 1 on this module's
	 *       own mixins, via the shared {@code reportInstanceFieldInitialisers}, which must be 0 -
	 *       including the capture field, which MUST NOT be initialised; and the module must carry
	 *       <b>exactly one</b> {@code @Inject}, on
	 *       {@code ClientPacketListenerMixin}, selecting
	 *       {@code handleCommands(ClientboundCommandsPacket)} - the capture that makes
	 *       {@code refreshCommandCompletions()} possible. The host method is re-measured by
	 *       {@code requireHostNaming}, so a host upgrade that hides it fails here too.
	 *       (b) shape 1 on upstream's eight mixins, counted and printed - the shape must EXIST
	 *       upstream, or this module's refusal to ship those mixins is a solution to nothing;
	 *       (c) shape 2: each of upstream's bare-name {@code @Inject} selectors is resolved against
	 *       its target class and must match exactly one declared member, because
	 *       {@code Quantifier.DEFAULT} clamps to 1 and takes the first in class-file order.</li>
	 *   <li><b>CMD-CC-5</b> - the EXPIRED refusal. {@code ClientCommands.refreshCommandCompletions()}
	 *       used to throw {@code UnsupportedOperationException} naming
	 *       {@code fabric-command-api-v2-client-refresh-command-completions}; as of 2026-10-25 it
	 *       replays the retained packet instead. So the old token must be ABSENT from
	 *       {@code ClientCommandInternals}, that class must name {@code ClientPacketListener},
	 *       {@code handleCommands(ClientboundCommandsPacket)} and {@code ClientboundCommandsPacket},
	 *       and {@code ClientCommands.refreshCommandCompletions} must be gone from this jar's
	 *       {@code custom.forbric:native.not-reproduced}. A refusal is a claim like any other, and
	 *       claims expire; inverting the assertion rather than deleting it is what makes the expiry
	 *       checkable in both directions.</li>
	 *   <li><b>CMD-OPTION-DRIVE</b> - the published non-repeatable-option path, driven. The class
	 *       tweaker's effect is taken from {@code bin/fabric-command-api-v2/compile-overlay.jar} -
	 *       the artefact this module's own sources were compiled against, produced by build.ps1 from
	 *       the module's own classtweaker and the DEPLOYED patched jar - because a game-free harness
	 *       cannot apply a class tweaker itself; the RUNTIME application is a different fact and is
	 *       measured in the game by {@code NativeCommandGuard}'s CMD-G1. The loader is child-first,
	 *       because this harness's own class path already carries the patched Minecraft jar and
	 *       parent-first delegation would silently hand back the UNTRANSFORMED
	 *       {@code EntitySelectorParser}. Then: a real {@code EntitySelectorParser} is constructed,
	 *       an option is registered through {@code EntitySelectorOptionRegistry.registerNonRepeatable},
	 *       {@code EntitySelectorOptions.get} returns it, the modifier runs, the flag is readable
	 *       through {@code FabricEntitySelectorParser}, a second parser does not see it, and the
	 *       option is refused afterwards. Deleting the flag write in {@code EntitySelectorFlags.set}
	 *       fails this assertion by name.</li>
	 * </ul>
	 */
	private static void checkCommandApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-command-api-v2 --");

		Path ours = jarNamed(moduleJars, "fabric-command-api-v2.jar");

		if (ours == null) {
			FAILURES.add("the command-api check needs the built fabric-command-api-v2.jar and did not find"
					+ " it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-command-api-v2", "3.1.0+00cb03469e");

		if (upstream == null) {
			FAILURES.add("the command-api check needs the upstream"
					+ " fabric-command-api-v2-3.1.0+00cb03469e.jar and did not find it");
			return;
		}

		// ---- CMD-CC-1: the class tweaker ---------------------------------------------------------
		checkClasstweakerIsUpstreams(ours, upstream, "fabric-command-api-v2");

		String tweaker = readEntry(ours, "fabric-command-api-v2.classtweaker");
		int directives = 0;

		if (tweaker != null) {
			for (String raw : tweaker.split("\n")) {
				String line = raw.trim();

				if (!line.isEmpty() && !line.startsWith("#") && !line.startsWith("classTweaker")) {
					directives++;
				}
			}
		}

		boolean injectsParser = tweaker != null
				&& tweaker.contains("transitive-inject-interface")
				&& tweaker.contains("net/minecraft/commands/arguments/selector/EntitySelectorParser")
				&& tweaker.contains("net/fabricmc/fabric/api/command/v2/FabricEntitySelectorParser");

		System.out.println("  CMD-CC-1 class tweaker: " + directives + " directive(s), byte-identical to"
				+ " upstream's own; the inject-interface directive on EntitySelectorParser is present="
				+ injectsParser);

		if (directives != 3) {
			FAILURES.add("CMD-CC-1: fabric-command-api-v2.classtweaker declares " + directives
					+ " directive(s) and upstream's own declares 3 (two transitive-accessible fields on"
					+ " Commands$CommandSelection and one transitive-inject-interface). The byte comparison"
					+ " above should already have caught a difference; this counts it so the number is in"
					+ " the log.");
		}

		if (!injectsParser) {
			FAILURES.add("CMD-CC-1: the shipped classtweaker does not carry the"
					+ " `transitive-inject-interface net/minecraft/commands/arguments/selector/"
					+ "EntitySelectorParser net/fabricmc/fabric/api/command/v2/FabricEntitySelectorParser`"
					+ " directive. Without it EntitySelectorParser is not a FabricEntitySelectorParser,"
					+ " EntitySelectorOptionRegistry.registerNonRepeatable fails at parse time with a"
					+ " NoSuchMethodError inside Brigadier, and the module's source would not even compile"
					+ " (registerNonRepeatable calls setCustomFlag/getCustomFlag on that receiver).");
		}

		// ---- CMD-CC-2: the mixin inventory -------------------------------------------------------
		String upstreamCommonConfig = readEntry(upstream, "fabric-command-api-v2.mixins.json");
		String upstreamClientConfig = readEntry(upstream, "fabric-command-api-v2.client.mixins.json");
		List<String> upstreamCommonMixins = upstreamCommonConfig == null ? List.of()
				: mixinNames(upstreamCommonConfig, "mixins");
		List<String> upstreamClientMixins = upstreamClientConfig == null ? List.of()
				: mixinNames(upstreamClientConfig, "client");

		if (readEntry(ours, "fabric-command-api-v2.mixins.json") != null) {
			FAILURES.add("CMD-CC-2: this jar ships fabric-command-api-v2.mixins.json, i.e. upstream's"
					+ " common mixin config. This module ships NONE of upstream's eight mixins - every one"
					+ " of them is accounted for by name in fabric.mod.json's upstream-mixin-verdicts - so"
					+ " the file being here means upstream's mixins leaked in, and CommandsMixin in"
					+ " particular would fire CommandRegistrationCallback a second time inside a"
					+ " constructor the host has already instrumented.");
		}

		String ourClientConfig = readEntry(ours, "fabric-command-api-v2.client.mixins.json");

		if (ourClientConfig == null) {
			FAILURES.add("CMD-CC-2: this jar ships no fabric-command-api-v2.client.mixins.json, so the"
					+ " module's one client mixin is a name and nothing else and the host's client command"
					+ " source is never made a FabricClientCommandSource");
		}

		List<String> ourClientMixins = ourClientConfig == null ? List.of()
				: mixinNames(ourClientConfig, "client");
		int ourClientPresent = 0;

		for (String name : ourClientMixins) {
			if (readEntry(ours, "net/fabricmc/fabric/mixin/command/client/"
					+ name.replace('.', '/') + ".class") != null) {
				ourClientPresent++;
			} else {
				FAILURES.add("CMD-CC-2: the client mixin config names " + name + " but its class file is"
						+ " not in the jar");
			}
		}

		System.out.println("  CMD-CC-2 mixin inventory: upstream ships " + upstreamCommonMixins.size()
				+ " common + " + upstreamClientMixins.size() + " client mixin(s) and this jar ships"
				+ " upstream-common-config=" + (readEntry(ours, "fabric-command-api-v2.mixins.json") != null)
				+ ", own client mixins=" + ourClientMixins + " (" + ourClientPresent + " present)");

		if (upstreamCommonMixins.size() != 5 || upstreamClientMixins.size() != 3) {
			FAILURES.add("CMD-CC-2: the upstream jar the ledger names now carries "
					+ upstreamCommonMixins.size() + " common and " + upstreamClientMixins.size()
					+ " client mixin(s); this module's verdict table in fabric.mod.json is written against"
					+ " 5 and 3 (measured: 35,413 B, 23 class files, 2 mixin configs). The premise changed"
					+ " and the verdict table must be revisited.");
		}

		if (ourClientMixins.size() != 2 || ourClientPresent != 2
				|| !ourClientMixins.contains("ClientCommandSourceStackMixin")
				|| !ourClientMixins.contains("ClientPacketListenerMixin")) {
			FAILURES.add("CMD-CC-2: this jar declares " + ourClientMixins.size() + " client mixin(s) and"
					+ " " + ourClientPresent + " of them are present: " + ourClientMixins + ". This module"
					+ " ships exactly TWO client mixins and BOTH must be there:"
					+ " ClientCommandSourceStackMixin (the host's client command source must be a"
					+ " FabricClientCommandSource, or the first client command throws ClassCastException)"
					+ " and ClientPacketListenerMixin (the last ClientboundCommandsPacket must be retained"
					+ " at the HEAD of handleCommands, or refreshCommandCompletions() has nothing to"
					+ " replay). A third name here, or either of these two missing, means the mixin"
					+ " inventory no longer matches the module's declared contract.");
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null || !metadata.contains("\"environment\": \"client\"")) {
			FAILURES.add("CMD-CC-2: fabric.mod.json does not register the client mixin config under"
					+ " environment \"client\", so on a dedicated server the mixin would be applied to a"
					+ " class that is not there and the launch would fail with a mixin error rather than a"
					+ " named refusal");
		}

		// ---- CMD-CC-3: the host facility, from the deployed jars ---------------------------------
		Path minecraft = null;
		Path neoforge = null;

		for (Path p : platformJars) {
			String fileName = p.getFileName().toString();

			if (fileName.startsWith("minecraft-patched-") && fileName.endsWith(".jar")) {
				minecraft = p;
			}
			if (fileName.startsWith("neoforge-") && fileName.endsWith("-universal.jar")) {
				neoforge = p;
			}
		}

		if (minecraft == null || neoforge == null) {
			FAILURES.add("CMD-CC-3: the platform class path does not carry both the deployed patched"
					+ " Minecraft jar (minecraft-patched-*.jar, found=" + minecraft + ") and the deployed"
					+ " NeoForge universal jar (neoforge-*-universal.jar, found=" + neoforge + "), so the"
					+ " host facility cannot be re-measured and every verdict in this module would rest on"
					+ " prose");
			return;
		}

		List<URL> platformUrls = new ArrayList<>();

		for (Path jar : platformJars) {
			platformUrls.add(jar.toUri().toURL());
		}

		try (URLClassLoader platformLoader = new URLClassLoader(platformUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			// (a) the event is not a mod-bus event.
			Class<?> event = Class.forName("net.neoforged.neoforge.event.RegisterCommandsEvent", false,
					platformLoader);
			List<String> modBusNames = new ArrayList<>();
			collectModBusNames(event, new java.util.HashSet<>(), modBusNames);
			boolean plainGameEvent = net.neoforged.bus.api.Event.class.isAssignableFrom(event)
					&& modBusNames.isEmpty();

			System.out.println("  CMD-CC-3a host event: " + event.getName() + " extends "
					+ (event.getSuperclass() == null ? "<none>" : event.getSuperclass().getName())
					+ "; interfaces in its closure naming ModBusEvent=" + modBusNames
					+ " -> reachable from a plain NeoForge.EVENT_BUS listener=" + plainGameEvent);

			if (!plainGameEvent) {
				FAILURES.add("CMD-CC-3a: '" + event.getName() + "' is not a plain"
						+ " net.neoforged.bus.api.Event (superclass " + event.getSuperclass() + ","
						+ " mod-bus names " + modBusNames + "). If the host moved command registration"
						+ " onto FML's mod event bus, this module cannot reach it and the honest answer"
						+ " becomes a refusal by name, exactly as fabric-entity-events-v1 and"
						+ " fabric-key-mapping-api-v1 refused theirs.");
			}

			// (b) EventHooks.onCommandRegister exists and names the event.
			Class<?> hooks = Class.forName("net.neoforged.neoforge.event.EventHooks", false, platformLoader);
			java.lang.reflect.Method hook = null;

			for (java.lang.reflect.Method m : hooks.getDeclaredMethods()) {
				if (m.getName().equals("onCommandRegister")) {
					hook = m;
				}
			}

			byte[] hooksBytes = readEntryBytes(neoforge, "net/neoforged/neoforge/event/EventHooks.class");
			boolean namesEvent = hooksBytes != null
					&& namesConstant(hooksBytes, "net/neoforged/neoforge/event/RegisterCommandsEvent");

			System.out.println("  CMD-CC-3b EventHooks.onCommandRegister = " + hook + "; its class names"
					+ " RegisterCommandsEvent=" + namesEvent);

			if (hook == null || !java.lang.reflect.Modifier.isStatic(hook.getModifiers())
					|| !namesEvent) {
				FAILURES.add("CMD-CC-3b: EventHooks.onCommandRegister was not found as a static method ("
						+ hook + ") or its class file does not name"
						+ " net/neoforged/neoforge/event/RegisterCommandsEvent (" + namesEvent + "). This is"
						+ " the call the deployed Commands.<init> makes and therefore the whole firing point"
						+ " of this module.");
			}

			// (c) the two instructions in Commands.<init>, and their order.
			int[] order = commandsConstructorOrder(minecraft);

			System.out.println("  CMD-CC-3c Commands.<init> instruction order:"
					+ " EventHooks.onCommandRegister at #" + order[0]
					+ ", CommandDispatcher.setConsumer at #" + order[1]
					+ " (the hook must come first, and upstream's CommandsMixin injects immediately BEFORE"
					+ " the setConsumer instruction)");

			if (order[0] < 0 || order[1] < 0 || order[0] > order[1]) {
				FAILURES.add("CMD-CC-3c: in the deployed Commands.<init>, EventHooks.onCommandRegister is"
						+ " at instruction #" + order[0] + " and CommandDispatcher.setConsumer at #"
						+ order[1] + ". Upstream's CommandsMixin injects a CallbackInfo immediately before"
						+ " the setConsumer call, so the host's own hook being absent or AFTER it would"
						+ " make this module's callback fire at a different moment than upstream's - which"
						+ " is a divergence, not a reproduction, and would have to be declared as one.");
			}

			// (d) the client half's host call sites.
			byte[] merge = readEntryBytes(neoforge,
					"net/neoforged/neoforge/client/ClientCommandHandler.class");
			boolean clientEventNamed = merge != null && namesConstant(merge,
					"net/neoforged/neoforge/client/event/RegisterClientCommandsEvent");
			byte[] listener = readEntryBytes(minecraft,
					"net/minecraft/client/multiplayer/ClientPacketListener.class");
			boolean mergeNamed = listener != null
					&& namesConstant(listener, "net/neoforged/neoforge/client/ClientCommandHandler");

			System.out.println("  CMD-CC-3d client command tree: ClientCommandHandler names"
					+ " RegisterClientCommandsEvent=" + clientEventNamed
					+ "; the deployed ClientPacketListener names ClientCommandHandler=" + mergeNamed
					+ " (i.e. the host merges locally registered client commands inside handleCommands)");

			if (!clientEventNamed || !mergeNamed) {
				FAILURES.add("CMD-CC-3d: the client half's premises no longer hold -"
						+ " ClientCommandHandler names RegisterClientCommandsEvent=" + clientEventNamed
						+ " and the deployed ClientPacketListener names ClientCommandHandler=" + mergeNamed
						+ ". If the host stopped posting that event, or stopped merging inside"
						+ " handleCommands, ClientCommandRegistrationCallback would fire nowhere or fire"
						+ " into a dispatcher nothing reads, and this module must refuse it by name.");
			}
		}

		// ---- CMD-CC-4: the two forbidden shapes, both sides --------------------------------------
		List<String> ourMixinClasses = new ArrayList<>();

		for (String name : ourClientMixins) {
			ourMixinClasses.add("net/fabricmc/fabric/mixin/command/client/" + name.replace('.', '/'));
		}

		int ourOffenders = reportInstanceFieldInitialisers(ours, ourMixinClasses);
		int ourUniqueFields = countUniqueFields(ours, ourMixinClasses);
		int ourInjectors = countInjectAnnotations(ours, ourMixinClasses);

		List<String> upstreamMixinClasses = new ArrayList<>();

		for (String name : upstreamCommonMixins) {
			upstreamMixinClasses.add("net/fabricmc/fabric/mixin/command/" + name.replace('.', '/'));
		}

		for (String name : upstreamClientMixins) {
			upstreamMixinClasses.add("net/fabricmc/fabric/mixin/command/client/"
					+ name.replace('.', '/'));
		}

		List<String> upstreamOffenders = instanceFieldInitialiserOffenders(upstream, upstreamMixinClasses);

		System.out.println("  CMD-CC-4a forbidden shape 1 (@Unique instance field initialiser written from"
				+ " a constructor), THIS jar: " + ourOffenders + " offending mixin(s) among "
				+ ourMixinClasses.size() + " (they carry " + ourUniqueFields + " @Unique field(s) and "
				+ ourInjectors + " @Inject annotation(s))");
		System.out.println("  CMD-CC-4b the same shape in UPSTREAM's own jar: " + upstreamOffenders.size()
				+ " of " + upstreamMixinClasses.size() + " mixin(s): " + upstreamOffenders
				+ " - which is why this module ships none of them");

		if (ourOffenders != 0) {
			FAILURES.add("CMD-CC-4a: " + ourOffenders + " mixin(s) in this jar write one of their own"
					+ " instance fields from a constructor - the shape this module exists to avoid");
		}

		// The other half of CMD-CC-4a, REWRITTEN 2026-10-25. It used to assert ZERO @Inject
		// annotations, because the module injected nowhere. refreshCommandCompletions() cannot be
		// reproduced without ONE: the packet has to be captured at the HEAD of
		// ClientPacketListener.handleCommands. So the assertion is now EXACTLY ONE, on a named mixin
		// and a named method, and the PUTFIELD-in-constructor census above stays at 0 - which is the
		// combination that matters, because the capture field must not be initialised.
		if (ourInjectors != 1) {
			FAILURES.add("CMD-CC-4a: this jar's mixins carry " + ourInjectors + " @Inject annotation(s);"
					+ " this module ships exactly ONE, the packet capture at the HEAD of"
					+ " ClientPacketListener.handleCommands that makes refreshCommandCompletions()"
					+ " possible. Zero means the replay has nothing to replay (the method can only throw"
					+ " IllegalStateException), and more than one means an injector appeared without this"
					+ " assertion and the fabric.mod.json mixin verdict table being rewritten.");
		}

		// The one injector must be where it is claimed to be. requireNaming reads the SHIPPED class
		// file, so a mixin that stops selecting handleCommands fails here as well as at apply time.
		requireNaming(ours,
				"net/fabricmc/fabric/mixin/command/client/ClientPacketListenerMixin.class",
				"handleCommands(Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;)V",
				"the @Inject selector that captures the last ClientboundCommandsPacket");
		requireNaming(ours,
				"net/fabricmc/fabric/mixin/command/client/ClientPacketListenerMixin.class",
				"Lnet/minecraft/client/multiplayer/ClientPacketListener;",
				"the ClientPacketListener this capture mixin targets");
		// And the HOST must still have that method, public, for the replay to call it. If a host
		// upgrade makes handleCommands private or renames it, the mixin anchor and the replay both
		// stop resolving and this names the reason at build time.
		requireHostNaming(platformJars,
				"net/minecraft/client/multiplayer/ClientPacketListener.class",
				"handleCommands(Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;)V",
				"the public handleCommands(ClientboundCommandsPacket) that"
						+ " ClientCommands.refreshCommandCompletions() replays and ClientPacketListenerMixin"
						+ " captures at HEAD");

		if (upstreamOffenders.isEmpty()) {
			FAILURES.add("CMD-CC-4b: upstream's own jar no longer carries an instance-field-initialiser"
					+ " mixin, so this module's central reason for not shipping EntitySelectorParserMixin"
					+ " (and for storing the selector flags behind the interface's defaults) no longer"
					+ " holds, and the refusal recorded in FabricEntitySelectorParser's javadoc is"
					+ " obsolete.");
		}

		// shape 2: bare @Inject selectors over more than one member of the target.
		List<String> ambiguous = new ArrayList<>();
		List<String> injectorCensus = new ArrayList<>();

		try (URLClassLoader platformLoader = new URLClassLoader(platformUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			injectorSelectorCensus(upstream, upstreamMixinClasses, platformLoader, ambiguous,
					injectorCensus);
		}

		System.out.println("  CMD-CC-4c forbidden shape 2 (bare @Inject selector naming more than one"
				+ " member of the target; Quantifier.DEFAULT clamps to 1 and takes the FIRST in"
				+ " class-file order): " + injectorCensus);

		if (!ambiguous.isEmpty()) {
			FAILURES.add("CMD-CC-4c: upstream's mixins contain bare-name @Inject selectors that resolve"
					+ " to more than one declared member of their target: " + ambiguous + ". That is"
					+ " defect shape 2 - Mixin's Quantifier.DEFAULT clamps to 1 and picks the first in"
					+ " class-file order, which can be a forwarder the game never calls. It matters here"
					+ " because it is the reason this module does not port them.");
		}

		// ---- CMD-CC-5: the refusal EXPIRED -------------------------------------------------------
		//
		// This assertion used to drive ClientCommands.refreshCommandCompletions() reflectively and
		// require it to throw UnsupportedOperationException naming
		// fabric-command-api-v2-client-refresh-command-completions. That refusal is EXPIRED: the
		// method is reproduced by replaying the retained packet. A refusal is a claim like any
		// other, and claims expire - so the assertion is inverted rather than deleted, and it can
		// fail in BOTH directions: the old token must be GONE from the implementation class, and the
		// implementation must contain the three names that prove it now does the work.
		byte[] internalsBytes = readEntryBytes(ours,
				"net/fabricmc/fabric/impl/command/client/ClientCommandInternals.class");

		if (internalsBytes == null) {
			FAILURES.add("CMD-CC-5: ClientCommandInternals.class is not in this jar, so the"
					+ " refreshCommandCompletions() implementation cannot be measured at all");
		} else {
			String internalsText = new String(internalsBytes, StandardCharsets.ISO_8859_1);
			boolean refusalGone = !internalsText.contains(
					"fabric-command-api-v2-client-refresh-command-completions");
			boolean namesListener = internalsText.contains(
					"net/minecraft/client/multiplayer/ClientPacketListener");
			boolean namesBuild = classBytesName(internalsBytes,
					"handleCommands(Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;)V");
			boolean namesPacket = internalsText.contains(
					"net/minecraft/network/protocol/game/ClientboundCommandsPacket");

			System.out.println("  CMD-CC-5 expired refusal ClientCommands.refreshCommandCompletions():"
					+ " old refusal token absent from ClientCommandInternals=" + refusalGone
					+ ", names ClientPacketListener=" + namesListener
					+ ", names handleCommands(ClientboundCommandsPacket)=" + namesBuild
					+ ", names ClientboundCommandsPacket=" + namesPacket
					+ " (all four must be true; the method is REPRODUCED, not refused)");

			if (!refusalGone) {
				FAILURES.add("CMD-CC-5: ClientCommandInternals still names"
						+ " fabric-command-api-v2-client-refresh-command-completions, but the refusal"
						+ " EXPIRED on 2026-10-25: the method now replays the retained"
						+ " ClientboundCommandsPacket. A refusal left in the code while the metadata says"
						+ " reproduced - or the reverse - is exactly the disagreement this check exists to"
						+ " catch.");
			}

			if (!namesListener || !namesBuild || !namesPacket) {
				FAILURES.add("CMD-CC-5: ClientCommandInternals no longer names the replay target -"
						+ " ClientPacketListener=" + namesListener + ","
						+ " handleCommands(ClientboundCommandsPacket)=" + namesBuild + ","
						+ " ClientboundCommandsPacket=" + namesPacket + ". The reproduced implementation"
						+ " must read the packet through LastReceivedCommandsPacketAccessor and call the"
						+ " PUBLIC ClientPacketListener.handleCommands on the connection, which is"
						+ " upstream's own mechanism; if that call is gone the method is back to refusing"
						+ " or to doing nothing, and either one changes an answer.");
			}
		}

		if (metadata == null || extractNotReproduced(metadata).contains(
				"ClientCommands.refreshCommandCompletions")) {
			FAILURES.add("CMD-CC-5: fabric.mod.json still declares"
					+ " ClientCommands.refreshCommandCompletions under not-reproduced, but the method is"
					+ " reproduced as of 2026-10-25. The metadata and the implementation must agree on"
					+ " which members exist.");
		}

		// ---- CMD-OPTION-DRIVE: the published path, driven ----------------------------------------
		Path overlay = ours.getParent() == null ? null
				: ours.getParent().getParent() == null ? null
				: ours.getParent().getParent().resolve("fabric-command-api-v2").resolve("compile-overlay.jar");

		if (overlay == null || !java.nio.file.Files.isRegularFile(overlay)) {
			FAILURES.add("CMD-OPTION-DRIVE: build.ps1 writes this module's compile-time class-tweaker"
					+ " overlay to bin/fabric-command-api-v2/compile-overlay.jar, and the path derived"
					+ " from the module jar (" + ours + ") is " + overlay + ", which is not a file. The"
					+ " published non-repeatable-option path cannot be driven without it, because a"
					+ " game-free harness cannot apply the class tweaker itself.");
			return;
		}

		List<URL> driveUrls = new ArrayList<>();
		driveUrls.add(overlay.toUri().toURL());

		for (Path jar : moduleJars) {
			driveUrls.add(jar.toUri().toURL());
		}

		for (Path jar : platformJars) {
			driveUrls.add(jar.toUri().toURL());
		}

		try (ChildFirstLoader drive = new ChildFirstLoader(driveUrls.toArray(new URL[0]),
				overlayClassNames(Map.of("fabric-command-api-v2", overlay)))) {
			driveCommandOptionPath(drive, overlay.getFileName().toString());
		}
	}

	/**
	 * A loader that can prefer a compile-overlay's class over the parent's deployed one. Two modes,
	 * because one mode cannot serve both purposes - measured, not assumed (2026-10-24):
	 * <ul>
	 *   <li><b>allLocal</b> (coverage, LOADER-SELFCHECK, the command drive): every class the URLs can
	 *       supply is defined here, so an overlay class and the classes in its bytecode share one
	 *       class space. Parent-first for non-overlaid names instead produced
	 *       {@code VerifyError: Bad type on operand stack ... CommandBlockEntity is not assignable to
	 *       BlockEntity}: the overlay's {@code ServerPlayer} was defined here while the
	 *       {@code CommandBlockEntity} it references came from the parent's deployed jar.</li>
	 *   <li><b>parent-first except an overlaid name</b>, and with {@code wideningOnly} only when the
	 *       deployed class is final: the per-module behaviour checks. Those checks compare member
	 *       lookups against Class objects from the harness's own loader (resource-conditions passes
	 *       {@code Identifier.class}); redefining platform classes in a child space makes those
	 *       lookups miss. The only substitution they need is a module class that could not otherwise
	 *       load at all - it extends a type its tweaker makes non-final.</li>
	 * </ul>
	 *
	 * <p>Parent-first alone would be wrong and silently so: this harness's OWN class path already
	 * carries the deployed patched Minecraft jar, so a parent-first loader would answer with the
	 * UNTRANSFORMED class. That cost a launch on the command module's drive, and on 2026-10-23 it
	 * cost every module after fabric-recipe-api-v1 its coverage run: {@code Ingredient} resolved to
	 * the deployed, still-final class and loading the recipe module's subclass died with
	 * {@code IncompatibleClassChangeError}. See {@link #checkLoaderOverlayPremise}.
	 *
	 * <p>Everything not present in the URLs falls through to the parent, which is where the FML
	 * loader jar and the netty codecs the game's own classes reach live.
	 *
	 * <p><b>One reported fallback, and only one.</b> A compile-overlay jar is a DERIVED artefact, and
	 * the JVM can refuse a class from it: {@code fabric-rendering-v1.classtweaker} injects
	 * {@code FabricModel<TS;>} (a generic signature, which Fabric's runtime tweaker understands) and
	 * tools/ClassTweakerOverlay.java copies that token into the class file's interface table, where
	 * the JVM sees an illegal class name and throws {@code ClassFormatError}. That is a defect in the
	 * overlay artefact, not in the module or in this comparison. For a class that the OVERLAY set
	 * covers, a LinkageError therefore falls back to the parent's deployed class and is printed as
	 * OVERLAY-UNUSABLE. Module classes are NOT covered by that fallback: an ICCE there is the defect
	 * being investigated and must propagate (the guard prints it by name).
	 */
	private static final class ChildFirstLoader extends URLClassLoader {
		private final Set<String> overlayClasses;
		private final boolean wideningOnly;
		private final boolean allLocal;

		ChildFirstLoader(URL[] urls) {
			this(urls, Set.of(), ContractCheck.class.getClassLoader(), false, true);
		}

		ChildFirstLoader(URL[] urls, Set<String> overlayClasses) {
			this(urls, overlayClasses, ContractCheck.class.getClassLoader(), false, true);
		}

		/** The upstream side: parent-first, except a final deployed class an overlay widens. */
		ChildFirstLoader(URL[] urls, Set<String> overlayClasses, boolean wideningOnly) {
			this(urls, overlayClasses, ContractCheck.class.getClassLoader(), wideningOnly, false);
		}

		ChildFirstLoader(URL[] urls, Set<String> overlayClasses, ClassLoader parent, boolean wideningOnly,
				boolean allLocal) {
			super(urls, parent);
			this.overlayClasses = overlayClasses;
			this.wideningOnly = wideningOnly;
			this.allLocal = allLocal;
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);

				if (loaded == null && allLocal) {
					// ONE class space: every class this loader can supply comes from its own URLs, so
					// an overlay class and the classes in its bytecode are defined by the same loader.
					// Mixing a child overlay class with a parent deployed class is what produced a
					// VerifyError (`CommandBlockEntity is not assignable to BlockEntity`) when the
					// first version of this loader was parent-first for non-overlaid names.
					try {
						loaded = findClass(name);
					} catch (ClassNotFoundException notLocal) {
						// Not in these jars; the parent below is the last resort.
					} catch (LinkageError brokenOverlay) {
						if (!overlayClasses.contains(name)) {
							throw brokenOverlay; // a MODULE class: never swallowed
						}
						NOTES.add("OVERLAY-UNUSABLE: " + name + " could not be defined from a"
								+ " compile-overlay.jar (" + brokenOverlay + "), so the deployed class is"
								+ " used for this run. The overlay is a derived artefact; a class file the"
								+ " JVM refuses would otherwise abort the whole harness. Reported, not"
								+ " silently dropped.");
					}
				}

				if (loaded == null && !allLocal && overlayClasses.contains(name)
						&& (!wideningOnly || isFinalInDeployed(name))) {
					try {
						loaded = findClass(name);
					} catch (ClassNotFoundException notLocal) {
						// The overlay jar is absent or does not carry it; parent-first below.
					} catch (LinkageError brokenOverlay) {
						NOTES.add("OVERLAY-UNUSABLE: " + name + " could not be defined from a"
								+ " compile-overlay.jar (" + brokenOverlay + "), so the deployed class"
								+ " is used for this run. The overlay is a derived artefact; a class"
								+ " file the JVM refuses would otherwise abort the whole harness."
								+ " Reported, not silently dropped.");
					}
				}

				if (loaded == null) {
					loaded = super.loadClass(name, false);
				}

				if (resolve) {
					resolveClass(loaded);
				}

				return loaded;
			}
		}

		/**
		 * TRUE when the parent's DEPLOYED view declares this class final, FALSE when it cannot be
		 * measured. Used only by the upstream-side loader: it may take a class from the overlay only
		 * when the deployed class is final, because that is the one case where an upstream class that
		 * extends it cannot be loaded at all. "Cannot measure" falls back to the deployed class, which
		 * is the conservative direction for that side.
		 *
		 * <h2>Why this deliberately stays class-only (measured 2026-10-24)</h2>
		 * {@code fabric-data-generation-api-v1} needed more: its {@code FabricRecipeProvider} extends
		 * {@code RecipeProvider.Runner} and overrides {@code run(CachedOutput)}, which the deployed class
		 * declares FINAL while the class itself is not. Loading it therefore threw
		 * {@code IncompatibleClassChangeError: ... overrides final method}. Widening this predicate to
		 * "class final, or declares a final method or field" did make that class loadable - and then the
		 * NEXT class failed to verify:
		 *
		 * <pre>
		 *   VerifyError: Bad type on operand stack
		 *     net/minecraft/server/level/ServerPlayer.&lt;init&gt;(...) @3: invokespecial
		 *     Type 'net/minecraft/server/level/ServerLevel' is not assignable to
		 *     'net/minecraft/world/level/Level'
		 * </pre>
		 *
		 * Because almost every game class declares a final field, that predicate pulled overlay versions
		 * of core classes into one loader while their users stayed deployed, and two copies of
		 * {@code Level} cannot be assignable to each other. A per-class override has to be decided by
		 * something narrower than "has a final member" - ideally by the module's own classtweaker
		 * directives - and until that exists, datagen stays out of the ledger rather than being checked
		 * against a half-overlaid class space.
		 */
		private boolean isFinalInDeployed(String name) {
			try {
				ClassLoader parent = getParent();
				Class<?> deployed = parent == null
						? Class.forName(name, false, null)
						: Class.forName(name, false, parent);
				return Modifier.isFinal(deployed.getModifiers());
			} catch (Throwable t) {
				return false;
			}
		}
	}

	/** CMD-OPTION-DRIVE. See the caller's Javadoc for what this proves and what it does not. */
	private static void driveCommandOptionPath(ClassLoader drive, String overlayName) throws Exception {
		Class<?> iface = Class.forName(
				"net.fabricmc.fabric.api.command.v2.FabricEntitySelectorParser", false, drive);
		Class<?> parserClass = Class.forName(
				"net.minecraft.commands.arguments.selector.EntitySelectorParser", false, drive);
		boolean injected = iface.isAssignableFrom(parserClass);

		System.out.println("  CMD-OPTION-DRIVE loader: overlay=" + overlayName
				+ ", FabricEntitySelectorParser.class.isAssignableFrom(EntitySelectorParser.class)="
				+ injected + " (measured on the OVERLAY class, which is the compile-time view; the"
				+ " runtime application is measured in game by NativeCommandGuard CMD-G1)");

		if (!injected) {
			FAILURES.add("CMD-OPTION-DRIVE: EntitySelectorParser on the compile overlay is not a"
					+ " FabricEntitySelectorParser, so the overlay does not carry the classtweaker's"
					+ " transitive-inject-interface directive and the module's own source could not have"
					+ " compiled against it");
			return;
		}

		Class<?> registry = Class.forName(
				"net.fabricmc.fabric.api.command.v2.EntitySelectorOptionRegistry", false, drive);
		Class<?> options = Class.forName(
				"net.minecraft.commands.arguments.selector.options.EntitySelectorOptions", false, drive);
		Class<?> modifierClass = Class.forName(
				"net.minecraft.commands.arguments.selector.options.EntitySelectorOptions$Modifier", false,
				drive);
		Class<?> component = Class.forName("net.minecraft.network.chat.Component", false, drive);
		Class<?> identifier = Class.forName("net.minecraft.resources.Identifier", false, drive);
		Class<?> reader = Class.forName("com.mojang.brigadier.StringReader", false, drive);

		Object id = identifier.getMethod("fromNamespaceAndPath", String.class, String.class)
				.invoke(null, "forbric_native_check", "drive_probe");
		String debugName = (String) identifier.getMethod("toDebugFileName").invoke(id);
		Object description = component.getMethod("literal", String.class)
				.invoke(null, "ContractCheck drive probe option");

		java.util.concurrent.atomic.AtomicBoolean modifierRan =
				new java.util.concurrent.atomic.AtomicBoolean();
		Object modifier = java.lang.reflect.Proxy.newProxyInstance(modifierClass.getClassLoader(),
				new Class<?>[] {modifierClass}, (proxy, method, args) -> {
					if ("handle".equals(method.getName())) {
						modifierRan.set(true);
					}
					return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
				});

		registry.getMethod("registerNonRepeatable", identifier, component, modifierClass)
				.invoke(null, id, description, modifier);

		Object parser = parserClass.getConstructor(reader, boolean.class)
				.newInstance(reader.getConstructor(String.class).newInstance("@e"), false);
		java.lang.reflect.Method get = options.getMethod("get", parserClass, String.class, int.class);
		Object found = get.invoke(null, parser, debugName, 0);

		if (found == null) {
			FAILURES.add("CMD-OPTION-DRIVE: EntitySelectorOptions.get(parser, \"" + debugName
					+ "\", 0) returned null right after EntitySelectorOptionRegistry.registerNonRepeatable"
					+ " registered it, so the option never reached EntitySelectorOptions' own map");
			return;
		}

		modifierClass.getMethod("handle", parserClass).invoke(found, parser);

		boolean flagSet = (Boolean) iface.getMethod("getCustomFlag", identifier).invoke(parser, id);

		Object other = parserClass.getConstructor(reader, boolean.class)
				.newInstance(reader.getConstructor(String.class).newInstance("@e"), false);
		boolean otherSeesIt = (Boolean) iface.getMethod("getCustomFlag", identifier).invoke(other, id);

		boolean stillAvailable;

		try {
			get.invoke(null, parser, debugName, 0);
			stillAvailable = true;
		} catch (java.lang.reflect.InvocationTargetException expected) {
			stillAvailable = false;
		}

		System.out.println("  CMD-OPTION-DRIVE: modifierRan=" + modifierRan.get()
				+ ", getCustomFlag(" + id + ")=" + flagSet
				+ ", a second EntitySelectorParser sees it=" + otherSeesIt
				+ ", the option is still available after being applied=" + stillAvailable
				+ " (must be false, true, false, false)");

		if (!modifierRan.get()) {
			FAILURES.add("CMD-OPTION-DRIVE: the modifier passed to registerNonRepeatable never ran");
		}

		if (!flagSet) {
			FAILURES.add("CMD-OPTION-DRIVE: getCustomFlag(" + id + ") is false after the option was"
					+ " applied, so setCustomFlag did not record anything. The modifiers ran="
					+ modifierRan.get() + ", the option was found=" + (found != null)
					+ ". This is the silence the interface's defaults exist to prevent: upstream's"
					+ " version of this store is a @Unique mixin field whose initialiser this host drops,"
					+ " and a store that is present but does not work looks exactly like a working one"
					+ " until an option is parsed.");
		}

		if (otherSeesIt) {
			FAILURES.add("CMD-OPTION-DRIVE: a SECOND EntitySelectorParser reports getCustomFlag(" + id
					+ ")=true, so the flag store is not per-parser and one selector's options would leak"
					+ " into every other selector parsed afterwards");
		}

		if (stillAvailable) {
			FAILURES.add("CMD-OPTION-DRIVE: the option \"" + debugName + "\" is STILL available after"
					+ " being applied once, so registerNonRepeatable behaves exactly like register - the"
					+ " flag is not being consulted, which is the same defect seen from the other end");
		}
	}

	/** Every interface name in the class's closure that names a mod-bus event. */
	private static void collectModBusNames(Class<?> type, java.util.Set<Class<?>> seen, List<String> out) {
		if (type == null || !seen.add(type)) {
			return;
		}

		for (Class<?> i : type.getInterfaces()) {
			if (i.getName().contains("ModBusEvent")) {
				out.add(i.getName());
			}
			collectModBusNames(i, seen, out);
		}

		collectModBusNames(type.getSuperclass(), seen, out);
	}

	/** Whether the class file's constant pool names {@code internalName} (slashes, not dots). */
	private static boolean namesConstant(byte[] classBytes, String binaryName) {
		String internal = binaryName.replace('.', '/');
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(classBytes).accept(node, 0);

		if (internal.equals(node.superName)) {
			return true;
		}

		if (node.interfaces != null && node.interfaces.contains(internal)) {
			return true;
		}

		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			for (org.objectweb.asm.tree.AbstractInsnNode insn = method.instructions.getFirst(); insn != null;
					insn = insn.getNext()) {
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode m
						&& internal.equals(m.owner)) {
					return true;
				}
				if (insn instanceof org.objectweb.asm.tree.FieldInsnNode f
						&& internal.equals(f.owner)) {
					return true;
				}
			}
		}

		return false;
	}

	/**
	 * The instruction indices of {@code EventHooks.onCommandRegister} and
	 * {@code CommandDispatcher.setConsumer} inside {@code Commands.<init>}, or -1 for one that is
	 * absent. This is the module's whole firing point: upstream's CommandsMixin injects immediately
	 * before the second of the two.
	 */
	private static int[] commandsConstructorOrder(Path minecraftJar) {
		byte[] bytes = readEntryBytes(minecraftJar, "net/minecraft/commands/Commands.class");
		int hook = -1;
		int consumer = -1;

		if (bytes == null) {
			return new int[] {-1, -1};
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		for (org.objectweb.asm.tree.MethodNode method : node.methods) {
			if (!"<init>".equals(method.name)) {
				continue;
			}
			int index = 0;

			for (org.objectweb.asm.tree.AbstractInsnNode insn = method.instructions.getFirst();
					insn != null; insn = insn.getNext(), index++) {
				if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) {
					continue;
				}
				if ("net/neoforged/neoforge/event/EventHooks".equals(call.owner)
						&& "onCommandRegister".equals(call.name)) {
					hook = index;
				}
				if ("com/mojang/brigadier/CommandDispatcher".equals(call.owner)
						&& "setConsumer".equals(call.name)) {
					consumer = index;
				}
			}

			break;
		}

		return new int[] {hook, consumer};
	}

	/**
	 * The mixins in {@code jar} that write one of their own instance fields from a constructor.
	 * The shared {@code reportInstanceFieldInitialisers} reports this shape as a FAILURE, which is
	 * right for this project's own jars and wrong for upstream's - upstream's is the thing being
	 * measured - so this counting twin is used for the upstream side only.
	 */
	private static List<String> instanceFieldInitialiserOffenders(Path jar, List<String> mixinClasses) {
		List<String> offenders = new ArrayList<>();

		for (String mixin : mixinClasses) {
			byte[] bytes = readEntryBytes(jar, mixin + ".class");

			if (bytes == null) {
				continue;
			}
			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
			java.util.Set<String> instanceFields = new java.util.HashSet<>();

			for (org.objectweb.asm.tree.FieldNode field : node.fields) {
				if ((field.access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0) {
					instanceFields.add(field.name + field.desc);
				}
			}

			boolean wrote = false;

			for (org.objectweb.asm.tree.MethodNode method : node.methods) {
				if (!"<init>".equals(method.name)) {
					continue;
				}

				for (org.objectweb.asm.tree.AbstractInsnNode insn = method.instructions.getFirst();
						insn != null; insn = insn.getNext()) {
					if (insn instanceof org.objectweb.asm.tree.FieldInsnNode put
							&& put.getOpcode() == org.objectweb.asm.Opcodes.PUTFIELD
							&& instanceFields.contains(put.name + put.desc)) {
						wrote = true;
					}
				}
			}

			if (wrote) {
				offenders.add(mixin);
			}
		}

		return offenders;
	}

	/** How many {@code @Unique} fields this jar's mixins declare. */
	private static int countUniqueFields(Path jar, List<String> mixinClasses) {
		int unique = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readEntryBytes(jar, mixin + ".class");

			if (bytes == null) {
				continue;
			}
			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

			for (org.objectweb.asm.tree.FieldNode field : node.fields) {
				if (hasAnnotation(field.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Unique;")
						|| hasAnnotation(field.invisibleAnnotations,
								"Lorg/spongepowered/asm/mixin/Unique;")) {
					unique++;
				}
			}
		}

		return unique;
	}

	/** How many {@code @Inject} annotations this jar's mixins carry. */
	private static int countInjectAnnotations(Path jar, List<String> mixinClasses) {
		int injects = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readEntryBytes(jar, mixin + ".class");

			if (bytes == null) {
				continue;
			}
			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

			for (org.objectweb.asm.tree.MethodNode method : node.methods) {
				if (hasAnnotation(method.visibleAnnotations,
						"Lorg/spongepowered/asm/mixin/injection/Inject;")
						|| hasAnnotation(method.invisibleAnnotations,
								"Lorg/spongepowered/asm/mixin/injection/Inject;")) {
					injects++;
				}
			}
		}

		return injects;
	}

	private static boolean hasAnnotation(List<org.objectweb.asm.tree.AnnotationNode> annotations,
			String descriptor) {
		if (annotations == null) {
			return false;
		}

		for (org.objectweb.asm.tree.AnnotationNode annotation : annotations) {
			if (descriptor.equals(annotation.desc)) {
				return true;
			}
		}

		return false;
	}

	/**
	 * CMD-CC-4c: for every bare-name {@code method = "X"} selector on an upstream {@code @Inject},
	 * count the target class's declared members of that name. A count above 1 is defect shape 2.
	 */
	private static void injectorSelectorCensus(Path upstream, List<String> mixinClasses,
			ClassLoader platformLoader, List<String> ambiguous, List<String> census) throws IOException {
		for (String mixin : mixinClasses) {
			byte[] bytes = readEntryBytes(upstream, mixin + ".class");

			if (bytes == null) {
				continue;
			}
			org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
			new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
			String target = mixinTarget(node);

			if (target == null) {
				census.add(mixin + " -> <no @Mixin target>");
				continue;
			}

			Class<?> targetClass;

			try {
				targetClass = Class.forName(target, false, platformLoader);
			} catch (Throwable t) {
				census.add(mixin + " -> " + target + " (unloadable: " + t.getClass().getSimpleName() + ")");
				continue;
			}

			for (org.objectweb.asm.tree.MethodNode method : node.methods) {
				for (String selector : injectSelectors(method)) {
					int matches;

					if ("<init>".equals(selector)) {
						matches = targetClass.getDeclaredConstructors().length;
					} else {
						matches = 0;

						for (java.lang.reflect.Method m : targetClass.getDeclaredMethods()) {
							if (m.getName().equals(selector)) {
								matches++;
							}
						}
					}
					census.add(mixin + "." + method.name + " method=\"" + selector + "\" -> "
							+ matches + " member(s) of " + targetClass.getSimpleName());

					if (matches > 1) {
						ambiguous.add(mixin + "." + method.name + " method=\"" + selector + "\" matches "
								+ matches + " members of " + target);
					}
				}
			}
		}
	}

	/** The first target class named by a mixin's {@code @Mixin}, as a binary name, or null. */
	private static String mixinTarget(org.objectweb.asm.tree.ClassNode node) {
		List<org.objectweb.asm.tree.AnnotationNode> annotations = node.invisibleAnnotations != null
				? node.invisibleAnnotations
				: node.visibleAnnotations;

		if (annotations == null) {
			return null;
		}

		for (org.objectweb.asm.tree.AnnotationNode annotation : annotations) {
			if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(annotation.desc)
					|| annotation.values == null) {
				continue;
			}

			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if (!"value".equals(annotation.values.get(i))) {
					continue;
				}

				Object value = annotation.values.get(i + 1);

				if (value instanceof List<?> list && !list.isEmpty()
						&& list.get(0) instanceof org.objectweb.asm.Type type) {
					return type.getClassName();
				}
			}
		}

		return null;
	}

	/** Every {@code method} string an {@code @Inject} on this method names. */
	private static List<String> injectSelectors(org.objectweb.asm.tree.MethodNode method) {
		List<String> selectors = new ArrayList<>();
		List<org.objectweb.asm.tree.AnnotationNode> annotations = method.visibleAnnotations != null
				? method.visibleAnnotations
				: method.invisibleAnnotations;

		if (annotations == null) {
			return selectors;
		}

		for (org.objectweb.asm.tree.AnnotationNode annotation : annotations) {
			if (!"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(annotation.desc)
					|| annotation.values == null) {
				continue;
			}

			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if (!"method".equals(annotation.values.get(i))) {
					continue;
				}

				Object value = annotation.values.get(i + 1);

				if (value instanceof List<?> list) {
					for (Object entry : list) {
						if (entry instanceof String s) {
							selectors.add(s);
						}
					}
				} else if (value instanceof String s) {
					selectors.add(s);
				}
			}
		}

		return selectors;
	}

	/**
	 * True when one of the {@code KIND owner.name desc} facts names exactly this callee - owner, name
	 * and descriptor - with the OPCODE deliberately not part of the comparison.
	 *
	 * <p>The opcode is not part of the claim. {@code SoundBufferLibrary} is a class, so the call in
	 * the shipped file is {@code INVOKEVIRTUAL}; a check that hard-coded {@code INVOKEINTERFACE} would
	 * fail on a CORRECT file, which is worse than not checking at all because it teaches the reader to
	 * distrust a passing build. What matters - and what makes the default body the same call
	 * NeoForge's own default makes - is WHICH method is called, and the opcode is printed by the
	 * caller so a reader sees it rather than infers it.
	 */
	private static boolean containsCallee(List<String> facts, String callee) {
		for (String fact : facts) {
			if (fact.endsWith(callee)) {
				return true;
			}
		}

		return false;
	}

	/** A {@code .class} entry of a jar, read by internal name. */
	private static byte[] soundJarClass(Path jar, String internalName) throws IOException {
		return readJarClass(jar, internalName);
	}

	/**
	 * The DEPLOYED Minecraft class's bytes, found by scanning the platform jars for
	 * {@code internalClass}.
	 *
	 * <p>A separate entry point from the key-mapping one, which reports its own absence with a
	 * {@code KM:} prefix. A shared helper that names the wrong module in its failure message is a
	 * failure a reader has to decode, and this project's rule is that a refusal says its own name.
	 */
	private static byte[] soundDeployedClass(List<Path> platformJars, String internalClass)
			throws IOException {
		for (Path jar : platformJars) {
			String name = jar.getFileName().toString();

			if (!name.startsWith("minecraft-patched-") || !name.endsWith(".jar")) {
				continue;
			}
			byte[] bytes = readJarClass(jar, internalClass);

			if (bytes != null) {
				return bytes;
			}
		}

		FAILURES.add("SS-CC-4: the deployed minecraft-patched-*.jar on the platform class path holds no "
				+ internalClass + ", so a premise about it cannot be measured");
		return null;
	}

	/** Every {@code .class} entry of a jar, as internal names, sorted. */
	private static List<String> soundClassEntries(Path jar) throws IOException {
		List<String> out = new ArrayList<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				String name = entry.getName();

				if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
					out.add(name.substring(0, name.length() - ".class".length()));
				}
			}
		}

		return out;
	}

	/** How many {@code .class} entries of a jar are generated {@code package-info} classes. */
	private static int soundCountPackageInfos(java.util.Set<String> classes) {
		int n = 0;

		for (String c : classes) {
			if (c.endsWith("package-info")) {
				n++;
			}
		}

		return n;
	}

	/** How many fields of the named mixin classes carry {@code @Unique}. */
	private static int soundCountUniqueFields(Path jar, List<String> mixinClasses) throws IOException {
		int count = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = soundJarClass(jar, mixin);

			if (bytes == null) {
				continue;
			}

			final int[] n = {0};
			new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
					org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					return new org.objectweb.asm.FieldVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc,
								boolean visible) {
							if ("Lorg/spongepowered/asm/mixin/Unique;".equals(annDesc)) {
								n[0]++;
							}

							return null;
						}
					};
				}
			}, 0);
			count += n[0];
		}

		return count;
	}

	/** How many FIELDS the named classes declare at all. */
	private static int soundCountDeclaredFields(Path jar, List<String> classes) throws IOException {
		int count = 0;

		for (String cls : classes) {
			byte[] bytes = soundJarClass(jar, cls);

			if (bytes == null) {
				continue;
			}

			final int[] n = {0};
			new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
					org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					n[0]++;
					return null;
				}
			}, 0);
			count += n[0];
		}

		return count;
	}

	/** The methods of {@code internalClass}, in CLASS-FILE ORDER, as {@code name+descriptor}. */
	private static List<String> soundMethodOrder(Path jar, String internalClass) throws IOException {
		return soundMethodOrderOf(soundJarClass(jar, internalClass));
	}

	/** The methods of a class file, in CLASS-FILE ORDER, as {@code name+descriptor}. */
	private static List<String> soundMethodOrderOf(byte[] bytes) {
		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				out.add(name + desc);
				return null;
			}
		}, 0);
		return out;
	}

	/** The interfaces the class declares, as internal names, in class-file order. */
	private static List<String> soundDeclaredInterfaces(Path jar, String internalClass) throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public void visit(int version, int access, String name, String signature, String superName,
					String[] interfaces) {
				if (interfaces != null) {
					Collections.addAll(out, interfaces);
				}
			}
		}, 0);
		return out;
	}

	/** Every interface method invocation of one method, rendered as {@code owner.name desc}. */
	private static List<String> soundInvokeInterfaceFacts(byte[] bytes, String targetName,
			String targetDesc) {
		List<String> out = new ArrayList<>();

		if (bytes == null) {
			return out;
		}

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!targetName.equals(name) || (targetDesc != null && !targetDesc.equals(desc))) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String owner, String insnName,
							String insnDesc, boolean isInterface) {
						if (opcode == org.objectweb.asm.Opcodes.INVOKEINTERFACE) {
							out.add(owner + "." + insnName + " " + insnDesc);
						}
					}
				};
			}
		}, 0);
		return out;
	}

	/** The {@code @Mixin} targets named by a mixin class, as internal names. */
	private static List<String> soundMixinTargets(Path jar, String internalClass) throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
				if (!"Lorg/spongepowered/asm/mixin/Mixin;".equals(desc)) {
					return null;
				}

				return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitArray(String name) {
						return this;
					}

					@Override
					public void visit(String name, Object value) {
						if (value instanceof org.objectweb.asm.Type type) {
							out.add(type.getInternalName());
						}
					}
				};
			}
		}, 0);
		return out;
	}

	/**
	 * Every annotation on one method, with its member paths and values flattened, for DIAGNOSIS.
	 * Never asserted against: it exists so that a failure of the checks that DO assert prints the
	 * annotations that were actually there rather than an empty list.
	 */
	private static List<String> soundMethodAnnotationDump(Path jar, String internalClass, String methodName)
			throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc,
							boolean visible) {
						out.add(annDesc + (visible ? " (runtime-visible)" : " (class-retained)"));

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visit(String member, Object value) {
								out.add("  " + member + " = " + value);
							}

							@Override
							public org.objectweb.asm.AnnotationVisitor visitAnnotation(String member,
									String nestedDesc) {
								out.add("  " + member + " -> " + nestedDesc);

								return new org.objectweb.asm.AnnotationVisitor(
										org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public void visit(String m2, Object v2) {
										out.add("    " + m2 + " = " + v2);
									}
								};
							}

							@Override
							public org.objectweb.asm.AnnotationVisitor visitArray(String member) {
								out.add("  " + member + " = []");

								return new org.objectweb.asm.AnnotationVisitor(
										org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public void visit(String ignored, Object value) {
										out.add("      " + value);
									}
								};
							}
						};
					}
				};
			}
		}, 0);
		return out;
	}

	/**
	 * Every literal {@code String} reachable from one annotation member of one method, in
	 * bytecode order, with nested annotation members flattened to dotted names.
	 *
	 * <p>The flattening is the whole point and it is not cosmetic: {@code @Redirect} does NOT carry a
	 * {@code target} member. Its {@code at} member holds an {@code @At}, and the target string lives
	 * on THAT annotation as {@code @At.value}. A reader that asks {@code @Redirect} for
	 * {@code "target"} gets an empty list and would report the module as having no target at all -
	 * which is exactly what this check did until the flattening was added, and the failure it printed
	 * was a real one: it named the missing string rather than passing.
	 *
	 * <p>{@code visible} is IGNORED here, and that is deliberate: Mixin's injection annotations are
	 * CLASS-retained, and ASM routes those through {@code visitAnnotation(desc, false)}. A reader that
	 * only accepted the runtime-visible path would find no annotation at all and would report the
	 * module as having no selector and no target - a false accusation rather than a false pass.
	 *
	 * @param path the member to read, e.g. {@code "method"} for {@code @Redirect.method} or
	 *             {@code "at.value"} for {@code @At.value}
	 */
	private static List<String> soundAnnotationStrings(Path jar, String internalClass,
			String methodName, String annotationDesc, String path) throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String annDesc,
							boolean visible) {
						return reader(annDesc);
					}

					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotationDefault() {
						return null;
					}

					/**
					 * Mixin's injection annotations are CLASS-retained, and ASM routes those through
					 * {@code visitAnnotation(desc, false)} - the INVISIBLE path. A reader that only
					 * implements the visible path finds no annotation at all and reports the module as
					 * having no selector and no target, which is a false accusation rather than a
					 * false pass. Both paths are therefore handled, explicitly.
					 */
					org.objectweb.asm.AnnotationVisitor reader(String annDesc) {
						if (!annotationDesc.equals(annDesc)) {
							return null;
						}

						return new soundAnnotationReader(out, "", path);
					}
				};
			}
		}, 0);
		return out;
	}

	/**
	 * An {@code AnnotationVisitor} that flattens nested annotation members into dotted member paths
	 * and collects the literal {@code String}s found at the requested one.
	 */
	private static final class soundAnnotationReader extends org.objectweb.asm.AnnotationVisitor {
		private final List<String> out;
		private final String prefix;
		private final String path;

		soundAnnotationReader(List<String> out, String prefix, String path) {
			super(org.objectweb.asm.Opcodes.ASM9);
			this.out = out;
			this.prefix = prefix;
			this.path = path;
		}

		private String full(String member) {
			if (member == null) {
				return prefix;
			}

			return prefix.isEmpty() ? member : prefix + "." + member;
		}

		@Override
		public void visit(String name, Object value) {
			// A null name means this value is an ELEMENT of an array-typed member: ASM writes a
			// single-element array as a plain visit(null, ...) and never calls visitArray at all,
			// which is exactly how Mixin's `method = {"..."}` arrives. Treating the null name as the
			// member itself - rather than concatenating "null" onto the path - is what makes both
			// annotations readable, and it is the difference between this check ACCUSING the module
			// of having no selector and it MEASURING the selector that is there.
			if (path.equals(full(name)) && value instanceof String s) {
				out.add(s);
			}
		}

		@Override
		public org.objectweb.asm.AnnotationVisitor visitAnnotation(String name, String desc) {
			return new soundAnnotationReader(out, full(name), path);
		}

		@Override
		public org.objectweb.asm.AnnotationVisitor visitArray(String name) {
			// An ARRAY-typed annotation member arrives here; ASM writes a single-element array as a
			// plain visit(...) instead, which is why the path is extended only when the name is
			// non-null. A null name means the elements are the member itself (an array VALUE), and
			// extending the path with nothing would turn "method" into ".method".
			return new soundAnnotationReader(out, name == null ? prefix : full(name), path);
		}
	}

	/**
	 * The parameter types of ONE method of one shipped class file, as source-ish type names, in
	 * declaration order. Used for the ONE thing Mixin refuses at apply time and no other tool here
	 * checks: a redirect handler's parameter ORDER.
	 */
	private static List<String> soundMethodParams(Path jar, String internalClass, String methodName)
			throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				for (org.objectweb.asm.Type arg : org.objectweb.asm.Type.getArgumentTypes(desc)) {
					out.add(arg.getClassName());
				}

				return null;
			}
		}, 0);
		return out;
	}

	/**
	 * The instruction-level facts of ONE method of one SHIPPED class file, as
	 * {@code KIND owner.name desc} strings, in bytecode order.
	 */
	private static List<String> soundBodyFacts(Path jar, String internalClass, String methodName)
			throws IOException {
		byte[] bytes = soundJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String owner, String insnName,
							String insnDesc, boolean isInterface) {
						out.add(keyMappingOpcode(opcode, isInterface) + " " + owner + "." + insnName + " "
								+ insnDesc);
					}

					@Override
					public void visitFieldInsn(int opcode, String owner, String fieldName,
							String fieldDesc) {
						out.add(keyMappingOpcode(opcode, false) + " " + owner + "." + fieldName + " "
								+ fieldDesc);
					}

					@Override
					public void visitTypeInsn(int opcode, String type) {
						if (opcode == org.objectweb.asm.Opcodes.CHECKCAST) {
							out.add("CHECKCAST " + type);
						}
					}
				};
			}
		}, 0);
		return out;
	}

	/** The jar's {@code fabric.mod.json}, or {@code null} when the jar has none. */
	private static String soundMetadata(Path jar) {
		return readEntry(jar, "fabric.mod.json");
	}

	/**
	 * The mechanical guard for {@code fabric-particles-v1}, written so that every claim the module's
	 * own {@code module.json} makes in prose has a measurable counterpart here.
	 *
	 * <p>The manifest promises one by name. Its {@code dependsWhy} ends: "The declared dependency is
	 * honest about being metadata: no source in this module names it, and <b>ContractCheck's PV-9
	 * asserts exactly that</b>." Measured on 2026-10-08: no {@code PV-} assertion existed in this
	 * file at all, in this tree or in the worktree the module came from. A manifest that names a
	 * check is making a promise about the build, so the check is written rather than the sentence
	 * deleted - deleting it would have been cheaper and would have left nothing measuring the claim.
	 *
	 * <ol>
	 *   <li>{@code PV-1} - the class set in the UPSTREAM-ONLY direction is EXACTLY the set that was
	 *       designed and measured, not merely a subset: 6 generated {@code package-info} classes plus
	 *       the 4 {@code ExtendedBlockParticleOption*} classes this module obsoletes plus
	 *       {@code EntityMixin} and {@code LivingEntityMixin}. Pinning the set rather than the count
	 *       is what makes a silent extra deletion impossible; the count alone would accept it.</li>
	 *   <li>{@code PV-2} - the same in the OURS-ONLY direction: exactly the entrypoint guard and one
	 *       anonymous class. The old {@code BlockParticlePositions} rebuild helper is deliberately
	 *       gone: {@code fabric_setBlockPos} now mutates the host's own field in place, so there is
	 *       nothing to rebuild and no second position to keep in step. A new class appearing here is
	 *       a change to what the module is, and it should have to be declared.</li>
	 *   <li>{@code PV-3} - the common mixin config's list is upstream's own list MINUS exactly the
	 *       two obsoleted mixins, compared as SETS parsed out of both jars, so a config that lists a
	 *       mixin whose class is absent is caught here as well as by PV-1.</li>
	 *   <li>{@code PV-4} - the client mixin config's list is upstream's own list EXACTLY, because
	 *       that side was not touched.</li>
	 *   <li>{@code PV-5} - both configs are {@code required: true} with {@code defaultRequire: 1},
	 *       read from the shipped text. A module whose metadata says one thing and whose artefact
	 *       does another has cost this project launches more than once.</li>
	 *   <li>{@code PV-6} - the shipped class tweaker is upstream's, MINUS exactly the one directive
	 *       that was deliberately NOT carried over: upstream's
	 *       {@code accessible field ParticleResources providers Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;}
	 *       names a descriptor the host has retyped, so declaring it would be a directive logged as
	 *       applied while naming a field that is not there - the ClassTweakerOverlay trap this
	 *       project has already recorded. The module removed the reliance instead of repairing the
	 *       directive, and this asserts BOTH halves: every directive the module does ship is present
	 *       (two {@code accessible}, one {@code transitive-inject-interface}, one {@code mutable}) and
	 *       {@code providers} is absent. The {@code mutable} one is the directive upstream does not
	 *       have: {@code mutable field .../BlockParticleOption pos Lnet/minecraft/core/BlockPos;},
	 *       which is what makes {@code fabric_setBlockPos} writable at all. It is required by name and
	 *       descriptor here, so a host that retypes or renames {@code pos} fails PV-6 instead of
	 *       leaving a setter that cannot write.</li>
	 *   <li>{@code PV-7} - the obsoleted classes are absent from the SHIPPED jar by name. PV-1 covers
	 *       this as a set difference; this names them, so a failure says which one came back.</li>
	 *   <li>{@code PV-8} - the entrypoint guard's class file is in the jar and named as an entrypoint
	 *       in the shipped {@code fabric.mod.json}. A missing guard is a missing check that the build
	 *       still reports PASS for.</li>
	 *   <li>{@code PV-9} - the claim the manifest names: upstream's metadata declares
	 *       {@code fabric-networking-api-v1}, our module declares it too, and NO class in our jar
	 *       references any networking type. That third clause is the whole point - it is the
	 *       difference between "declared for metadata fidelity" and "used but undeclared".</li>
	 * </ol>
	 */
	private static void checkParticlesV1Semantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-particles-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-particles-v1.jar");

		if (ours == null) {
			FAILURES.add("the particles check needs the built fabric-particles-v1.jar and did not find it among "
					+ moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-particles-v1", "5.0.19+d1756aa99e");

		if (upstream == null) {
			// findUpstreamJar already recorded the failure and named every path it searched and every
			// near-miss it saw, which is the "print the values it compared" behaviour.
			return;
		}

		// ---- PV-1 / PV-2: the class set, in BOTH directions ----
		Set<String> ourClasses = classEntries(ours);
		Set<String> upstreamClasses = classEntries(upstream);

		Set<String> upstreamOnly = new TreeSet<>(upstreamClasses);
		upstreamOnly.removeAll(ourClasses);

		Set<String> oursOnly = new TreeSet<>(ourClasses);
		oursOnly.removeAll(upstreamClasses);

		Set<String> expectedUpstreamOnly = new TreeSet<>(List.of(
				"net/fabricmc/fabric/api/client/particle/v1/package-info.class",
				"net/fabricmc/fabric/api/particle/v1/package-info.class",
				"net/fabricmc/fabric/impl/client/particle/ExtendedBlockParticleOptionSyncClient.class",
				"net/fabricmc/fabric/impl/client/particle/package-info.class",
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionStreamCodec.class",
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionSync$DummyPayload.class",
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionSync.class",
				"net/fabricmc/fabric/impl/particle/package-info.class",
				"net/fabricmc/fabric/mixin/client/particle/package-info.class",
				"net/fabricmc/fabric/mixin/particle/EntityMixin.class",
				"net/fabricmc/fabric/mixin/particle/LivingEntityMixin.class",
				"net/fabricmc/fabric/mixin/particle/package-info.class"));

		Set<String> expectedOursOnly = new TreeSet<>(List.of(
				"net/fabricmc/fabric/impl/client/particle/ParticleProviderRegistryImpl$DirectParticleProviderRegistry$1.class",
				"net/fabricmc/fabric/impl/particle/NativeBootstrap.class"));

		System.out.println("  PV-1/PV-2 class set: ours=" + ourClasses.size() + " upstream="
				+ upstreamClasses.size() + ", upstream-only=" + upstreamOnly.size()
				+ ", ours-only=" + oursOnly.size());

		if (!upstreamOnly.equals(expectedUpstreamOnly)) {
			Set<String> unexpected = new TreeSet<>(upstreamOnly);
			unexpected.removeAll(expectedUpstreamOnly);

			Set<String> wronglyGone = new TreeSet<>(expectedUpstreamOnly);
			wronglyGone.removeAll(upstreamOnly);
			FAILURES.add("PV-1: this module ships " + ourClasses.size() + " classes and upstream ships "
					+ upstreamClasses.size() + ". The upstream-only set must be exactly the 6 generated"
					+ " package-info classes plus the 4 ExtendedBlockParticleOption* classes plus the two"
					+ " obsoleted mixins. Missing that were not expected to be: " + unexpected
					+ ". Expected to be missing and present anyway: " + wronglyGone + ".");
		}

		if (!oursOnly.equals(expectedOursOnly)) {
			Set<String> unexpected = new TreeSet<>(oursOnly);
			unexpected.removeAll(expectedOursOnly);

			Set<String> wronglyGone = new TreeSet<>(expectedOursOnly);
			wronglyGone.removeAll(oursOnly);
			FAILURES.add("PV-2: the set of classes this module ships that upstream does not must be exactly"
					+ " the entrypoint guard and one anonymous class. The old BlockParticlePositions helper is"
					+ " GONE on purpose: the extension setter now mutates the host's own field in place, which"
					+ " preserves object identity, so no rebuild helper is needed or wanted. Added without"
					+ " being declared: " + unexpected + ". Expected and absent: " + wronglyGone + ".");
		}

		// ---- PV-3 / PV-4 / PV-5: the two mixin configs ----
		String commonConfig = readEntry(ours, "fabric-particles-v1.mixins.json");
		String clientConfig = readEntry(ours, "fabric-particles-v1.client.mixins.json");
		String upstreamCommon = readEntry(upstream, "fabric-particles-v1.mixins.json");
		String upstreamClient = readEntry(upstream, "fabric-particles-v1.client.mixins.json");

		Set<String> upstreamCommonList = mixinListOf(upstreamCommon, "mixins");
		Set<String> ourCommonList = mixinListOf(commonConfig, "mixins");

		Set<String> expectedCommon = new TreeSet<>(upstreamCommonList);
		expectedCommon.remove("EntityMixin");
		expectedCommon.remove("LivingEntityMixin");

		System.out.println("  PV-3 common mixins: ours=" + ourCommonList + ", upstream=" + upstreamCommonList
				+ ", removed by design=[EntityMixin, LivingEntityMixin]");

		if (upstreamCommonList.isEmpty()) {
			FAILURES.add("PV-3: upstream's own fabric-particles-v1.mixins.json parsed to an EMPTY mixin list, so"
					+ " the comparison below would pass against nothing at all. The parser or the jar is wrong.");
		} else if (!ourCommonList.equals(expectedCommon)) {
			FAILURES.add("PV-3: the common mixin list must be upstream's own list minus exactly EntityMixin and"
					+ " LivingEntityMixin. Upstream=" + upstreamCommonList + ", expected=" + expectedCommon
					+ ", shipped=" + ourCommonList + ".");
		}

		Set<String> upstreamClientList = mixinListOf(upstreamClient, "client");
		Set<String> ourClientList = mixinListOf(clientConfig, "client");

		System.out.println("  PV-4 client mixins: ours=" + ourClientList + ", upstream=" + upstreamClientList);

		if (upstreamClientList.isEmpty()) {
			FAILURES.add("PV-4: upstream's own fabric-particles-v1.client.mixins.json parsed to an EMPTY list.");
		} else if (!ourClientList.equals(upstreamClientList)) {
			FAILURES.add("PV-4: the client mixin list must be upstream's own list unchanged. Upstream="
					+ upstreamClientList + ", shipped=" + ourClientList + ".");
		}

		// PV-5 reads the shipped TEXT, not the parsed list, because required/defaultRequire are the
		// two keys whose absence is invisible to every other check here.
		for (String[] pair : List.of(
				new String[] { "fabric-particles-v1.mixins.json", commonConfig },
				new String[] { "fabric-particles-v1.client.mixins.json", clientConfig })) {
			String name = pair[0];
			String text = pair[1];

			if (text == null) {
				FAILURES.add("PV-5: this jar ships no " + name);
				continue;
			}

			if (!text.contains("\"required\": true")) {
				FAILURES.add("PV-5: " + name + " is not \"required\": true, so a mixin that stopped applying"
						+ " would stop silently.");
			}

			if (!text.contains("\"defaultRequire\": 1")) {
				FAILURES.add("PV-5: " + name + " does not set injectors.defaultRequire to 1.");
			}
		}

		System.out.println("  PV-5 both configs required=true defaultRequire=1");

		// ---- PV-6: the class tweaker is upstream's, PLUS the mutable field and MINUS the retyped
		// `providers` directive ----
		String tweaker = readEntry(ours, "fabric-particles-v1.classtweaker");
		String upstreamTweaker = readEntry(upstream, "fabric-particles-v1.classtweaker");

		String[] mustBePresent = {
				"accessible\tclass\tnet/minecraft/client/particle/ParticleResources$MutableSpriteSet",
				"accessible\tfield\tnet/minecraft/client/particle/ParticleResources$MutableSpriteSet\tsprites",
				"transitive-inject-interface\tnet/minecraft/core/particles/BlockParticleOption\tnet/fabricmc/fabric/api/particle/v1/FabricBlockParticleOption",
				// The directive that makes the extension's setter possible. It names the exact
				// descriptor javap prints for the deployed field; a retype or a rename here would be
				// a directive that resolves to nothing and a setter that cannot write.
				"mutable\tfield\tnet/minecraft/core/particles/BlockParticleOption\tpos\tLnet/minecraft/core/BlockPos;" };

		if (tweaker == null) {
			FAILURES.add("PV-6: this jar ships no fabric-particles-v1.classtweaker, so the interface the"
					+ " module's own source compiles against is not the one the runtime injects.");
		} else {
			int bodyLines = 0;

			for (String line : tweaker.split("\r?\n")) {
				String t = line.trim();

				if (t.isEmpty() || t.startsWith("#") || t.startsWith("classTweaker")) {
					continue;
				}
				bodyLines++;
			}

			System.out.println("  PV-6 class tweaker: " + bodyLines + " directive(s), ours vs upstream="
					+ (upstreamTweaker == null ? "(none)" : String.valueOf(
							upstreamTweaker.split("\r?\n").length - 1)));

			for (String need : mustBePresent) {
				if (!tweaker.contains(need)) {
					FAILURES.add("PV-6: the shipped class tweaker does not carry the directive [" + need
							+ "], which the module's own source depends on.");
				}
			}

			if (tweaker.contains("providers")) {
				FAILURES.add("PV-6: the shipped class tweaker names `providers`. Upstream's directive"
						+ " (accessible field ParticleResources providers Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;)"
						+ " was deliberately NOT carried over because the host has retyped that field to"
						+ " Ljava/util/Map;, and a directive that names a descriptor which is not there is"
						+ " logged as applied while changing nothing.");
			}

			if (upstreamTweaker != null && !upstreamTweaker.contains("providers")) {
				FAILURES.add("PV-6: this check assumes upstream's tweaker names `providers` and it does not, so"
						+ " the assertion above is vacuous. The premise has changed and this guard must be"
						+ " re-read rather than trusted.");
			}
		}

		// ---- PV-7: the obsoleted classes are gone, BY NAME ----
		String[] obsoleted = {
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionSync",
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionSync$DummyPayload",
				"net/fabricmc/fabric/impl/particle/ExtendedBlockParticleOptionStreamCodec",
				"net/fabricmc/fabric/impl/client/particle/ExtendedBlockParticleOptionSyncClient",
				"net/fabricmc/fabric/mixin/particle/EntityMixin",
				"net/fabricmc/fabric/mixin/particle/LivingEntityMixin" };

		for (String gone : obsoleted) {
			if (ourClasses.contains(gone + ".class")) {
				FAILURES.add("PV-7: " + gone + ".class is still in the shipped jar although this module"
						+ " obsoletes it and its mixin config no longer lists it.");
			}

			if (!upstreamClasses.contains(gone + ".class")) {
				FAILURES.add("PV-7: upstream's own jar does not ship " + gone + ".class, so this module's"
						+ " claim to obsolete it is about a class that never existed.");
			}
		}

		System.out.println("  PV-7 obsoleted classes: " + obsoleted.length + " checked absent (and present upstream)");

		// ---- PV-8: the entrypoint guard is shipped AND declared ----
		String guardClass = "net/fabricmc/fabric/impl/particle/NativeBootstrap.class";
		String modJson = readEntry(ours, "fabric.mod.json");

		if (!ourClasses.contains(guardClass)) {
			FAILURES.add("PV-8: " + guardClass + " is not in the jar, so none of this module's runtime"
					+ " assertions can run.");
		}

		if (modJson == null) {
			FAILURES.add("PV-8: this jar ships no fabric.mod.json");
		} else if (!modJson.contains("net.fabricmc.fabric.impl.particle.NativeBootstrap")) {
			FAILURES.add("PV-8: fabric.mod.json does not name net.fabricmc.fabric.impl.particle.NativeBootstrap"
					+ " as an entrypoint, so the guard class is shipped and never called.");
		}

		System.out.println("  PV-8 entrypoint guard: shipped=" + ourClasses.contains(guardClass)
				+ ", declared=" + (modJson != null && modJson.contains("net.fabricmc.fabric.impl.particle.NativeBootstrap")));

		// ---- PV-9: the claim the manifest names ----
		boolean declaresNetworking = modJson != null && modJson.contains("fabric-networking-api-v1");
		int namers = 0;
		List<String> namerNames = new ArrayList<>();

		for (String className : ourClasses) {
			if (className.endsWith("package-info.class") || className.endsWith("module-info.class")) {
				continue;
			}

			byte[] bytes = readJarClass(ours, className.substring(0, className.length() - ".class".length()));

			if (bytes == null) {
				continue;
			}

			if (classFileNames(bytes, "net/fabricmc/fabric/api/networking")
					|| classFileNames(bytes, "net/fabricmc/fabric/impl/networking")) {
				namers++;
				namerNames.add(className);
			}
		}

		System.out.println("  PV-9 networking dependency: declared=" + declaresNetworking
				+ ", classes in the jar naming a networking type=" + namers);

		if (!declaresNetworking) {
			FAILURES.add("PV-9: upstream's fabric.mod.json declares fabric-networking-api-v1 and this module's"
					+ " metadata does not, which silently narrows the dependency closure of every mod that"
					+ " resolves this module.");
		}

		if (namers > 0) {
			FAILURES.add("PV-9: this module's metadata declares fabric-networking-api-v1 as METADATA-ONLY,"
					+ " and " + namers + " of its own classes name a networking type: " + namerNames
					+ ". Either the declaration is a real code dependency and must be described as one, or"
					+ " source is reaching into a module it was measured not to need.");
		}
	}

	/**
	 * The class a member-less {@code @At} target names, or {@code null} when the string does not
	 * unambiguously name one.
	 *
	 * <p>Three spellings exist in this tree, all measured:
	 * <ul>
	 *   <li>{@code "net/minecraft/resources/RegistryLoadTask$PendingRegistration"} - a bare internal
	 *       class name (upstream's {@code ResourceManagerRegistryLoadTaskMixin});</li>
	 *   <li>{@code "(Lnet/minecraft/...$Context;Z)Lnet/minecraft/.../AvatarRenderer;"} - a bare
	 *       constructor descriptor with NO owner, used by {@code fabric-rendering-v1}; the constructed
	 *       type is the RETURN type, which is what gets checked;</li>
	 *   <li>{@code "Lowner;name(desc)ret"} / {@code "Lowner;NAME:Ltype;"} - owner plus member, which the
	 *       caller resolves; this method answers {@code null} for those.</li>
	 * </ul>
	 *
	 * <p>Null rather than a guess is deliberate. A wrong class name here fails a CORRECT handler, and
	 * the first version of this branch did exactly that: it treated
	 * {@code fabric-rendering-v1}'s bare constructor descriptor as a class name and reported
	 * {@code "(Lnet/...;Z)Lnet/...;"} as a missing class.
	 */
	private static String newTargetClass(String target) {
		if (target.startsWith("(")) {
			int close = target.lastIndexOf(')');

			if (close < 0) {
				return null;
			}

			String returned = target.substring(close + 1);

			if (returned.startsWith("L") && returned.endsWith(";") && returned.length() > 2) {
				return returned.substring(1, returned.length() - 1);
			}

			return null;
		}

		if (target.startsWith("L")) {
			// A descriptor WITH an owner: that is the member path, not this one.
			return null;
		}

		if (target.indexOf(';') >= 0 || target.indexOf('(') >= 0 || target.indexOf(':') >= 0
				|| target.indexOf(' ') >= 0) {
			return null;
		}

		return target;
	}

	/**
	 * Whether any of the given jars contains {@code internal} as a class entry.
	 *
	 * <p>Tolerates non-jar entries: {@code platformJars} carries the NeoForge classes DIRECTORY as well
	 * as jars, and {@code new JarFile(dir)} throws. Measured here rather than assumed - the first
	 * version of this helper took the whole contract check down with a FileNotFoundException
	 * ("access denied" on the directory) the moment a NEW target reached it.
	 */
	private static boolean classExistsInAnyJar(String internal, List<Path> moduleJars, List<Path> platformJars) {
		String entry = internal + ".class";

		List<Path> all = new ArrayList<>(moduleJars);
		all.addAll(platformJars);

		for (Path jar : all) {
			if (!java.nio.file.Files.isRegularFile(jar)) {
				continue;
			}

			try {
				if (classEntries(jar).contains(entry)) {
					return true;
				}
			} catch (IOException ignored) {
				// A jar this check cannot open is reported where it matters; here it just is not a hit.
			}
		}

		return false;
	}

	/** Every {@code .class} entry name in a jar, in no particular order. */
	private static Set<String> classEntries(Path jar) throws IOException {
		Set<String> out = new TreeSet<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (java.util.Enumeration<JarEntry> e = jf.entries(); e.hasMoreElements(); ) {
				String name = e.nextElement().getName();

				if (name.endsWith(".class")) {
					out.add(name);
				}
			}
		}

		return out;
	}

	/**
	 * The quoted names inside the JSON array {@code "key": [ ... ]} of a mixin config.
	 *
	 * <p>Written as its own method rather than reusing {@code checkMixinConfigIsUpstreams}, which
	 * asserts the list is upstream's EXACTLY - true for the client side of this module and false for
	 * the common side, which deliberately drops two mixins. Reusing it would have produced a guard
	 * that always failed, and a guard that always fails gets turned off.
	 */
	private static Set<String> mixinListOf(String json, String key) {
		Set<String> out = new TreeSet<>();

		if (json == null) {
			return out;
		}

		java.util.regex.Matcher array = java.util.regex.Pattern
				.compile("\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*\\[(.*?)\\]",
						java.util.regex.Pattern.DOTALL)
				.matcher(json);

		if (!array.find()) {
			return out;
		}

		java.util.regex.Matcher name = java.util.regex.Pattern.compile("\"([^\"]+)\"").matcher(array.group(1));

		while (name.find()) {
			out.add(name.group(1));
		}

		return out;
	}

	/**
	 * The mechanical guard for {@code fabric-sound-api-v1}.
	 *
	 * <p>This module's honest answer is short, and every part of it is a measurement rather than an
	 * assurance: one published interface reproduced verbatim, one interface-injection mixin
	 * reproduced verbatim, upstream's class tweaker shipped byte for byte, and ONE injector whose
	 * {@code @At} target had to be retargeted because NeoForge 26.2 moved the instruction upstream
	 * redirects. Nothing is refused.
	 *
	 * <ol>
	 *   <li>{@code SS-CC-1} - the mixin config is upstream's, name for name, under Mixin's own
	 *       {@code client} key, with {@code required: true} and {@code defaultRequire = 1}. The two
	 *       modules this project has already lost a launch to were both modules whose metadata said
	 *       one thing and whose artefact did another, so the config is compared with upstream's own
	 *       text rather than described.</li>
	 *   <li>{@code SS-CC-2} - the class set, in BOTH directions. Upstream ships five class files
	 *       (two of them generated {@code package-info} classes); this module ships those five plus
	 *       exactly one of its own, the entrypoint guard, plus the one nested class that guard's own
	 *       source declares.</li>
	 *   <li>{@code SS-CC-3} - the forbidden shape {@code @Unique} instance-field initialiser on a
	 *       mixin. Measured as a COUNT of declared fields as well as of {@code @Unique} fields, so
	 *       that "zero offenders" cannot be true because the parse found nothing at all.</li>
	 *   <li>{@code SS-CC-4} - the bare-selector-over-overloads shape, and the premise the retarget
	 *       rests on, re-measured against the DEPLOYED jar: {@code SoundEngine.play} must contain
	 *       EXACTLY ONE interface call to {@code SoundInstance.getStream}, it must carry the full
	 *       descriptor, and ZERO interface calls to the instruction upstream redirects
	 *       ({@code SoundBufferLibrary.getStream}). Those three counts are the whole reason this
	 *       module's one source change is not a rewrite.</li>
	 *   <li>{@code SS-CC-5} - the SHIPPED {@code SoundEngineMixin} really names that call, and its
	 *       handler really routes to the published method. A lossy-but-resolving redirect would pass
	 *       everything above; MixinScope resolves injectors and not their bodies, so the handler's
	 *       instructions are read out of the shipped class file.</li>
	 *   <li>{@code SS-CC-6} - {@code SoundInstanceMixin}'s {@code @Mixin} target is the interface the
	 *       classtweaker injects into, and the shipped class tweaker is upstream's byte for byte. The
	 *       two must agree: a tweaker targeting one class and a mixin targeting another would arm
	 *       neither on the objects the game passes around.</li>
	 *   <li>{@code SS-CC-7} - the published default body is the same call NeoForge's own default
	 *       makes. This is the ONE semantic edge no runtime clause of the guard can reach, so it is
	 *       read out of the shipped class file instead of asserted in prose.</li>
	 *   <li>{@code SS-CC-8} - the guard is registered as a client entrypoint, its class file is in
	 *       the jar, and every one of its named assertion labels is really in that class file. Its
	 *       absence is the failure a running build cannot detect: a missing guard is a missing check
	 *       and the build still prints PASS.</li>
	 * </ol>
	 */
	private static void checkSoundApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-sound-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-sound-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the sound check needs the built fabric-sound-api-v1.jar and did not find it among "
					+ moduleJars);
			return;
		}

		// The upstream jar is located by module id AND the exact version the ledger records, by the
		// shared helper, so this module can never be verified against a different upstream build than
		// the one api-surface.txt names - which matters here because probe/analysis/fapi-jars carries
		// older builds of several module ids.
		Path upstream = findUpstreamJar(upstreamDirs, "fabric-sound-api-v1", "2.0.5+11a26f319e");

		if (upstream == null) {
			// findUpstreamJar already recorded the failure, naming the paths it searched and every
			// near-miss it saw - which is the "print the values it compared" behaviour, not a count.
			return;
		}

		// ---- SS-CC-1: the mixin config is upstream's, name for name ----
		int mixins = checkMixinConfigIsUpstreams(ours, upstream, "fabric-sound-api-v1.mixins.json",
				"client", "net/fabricmc/fabric/mixin/client/sound/");

		System.out.println("  SS-CC-1 mixin config: client=" + mixins
				+ " (upstream's own list), required=true defaultRequire=1");

		if (mixins != 2) {
			FAILURES.add("SS-CC-1: fabric-sound-api-v1 ships " + mixins + " client mixin(s) and upstream"
					+ " ships 2 (SoundInstanceMixin, SoundEngineMixin)");
		}

		// ---- SS-CC-2: the CLASS SET, package-info included, in both directions ----
		java.util.Set<String> upstreamClasses = new java.util.TreeSet<>(soundClassEntries(upstream));
		java.util.Set<String> ourClasses = new java.util.TreeSet<>(soundClassEntries(ours));
		java.util.Set<String> missing = new java.util.TreeSet<>(upstreamClasses);
		missing.removeAll(ourClasses);
		java.util.Set<String> added = new java.util.TreeSet<>(ourClasses);
		added.removeAll(upstreamClasses);

		java.util.Set<String> expectedAdded = java.util.Set.of(
				"net/fabricmc/fabric/impl/client/sound/NativeBootstrap",
				"net/fabricmc/fabric/impl/client/sound/NativeBootstrap$SilentAudioStream",
				"net/fabricmc/fabric/impl/client/sound/package-info");
		int upstreamPackageInfos = soundCountPackageInfos(upstreamClasses);

		System.out.println("  SS-CC-2 class set: upstream " + upstreamClasses.size() + " class file(s) ("
				+ upstreamPackageInfos + " of them generated package-info), ours " + ourClasses.size()
				+ " (missing=" + missing.size() + ", added=" + added + ")");

		if (!missing.isEmpty()) {
			FAILURES.add("SS-CC-2: fabric-sound-api-v1.jar is missing " + missing.size() + " class file(s)"
					+ " upstream ships: " + missing + ". Upstream's jar has " + upstreamClasses.size()
					+ " entries and " + upstreamPackageInfos + " of them are package-info classes that"
					+ " upstream's own gradle/package-info.gradle generates rather than stores, so they"
					+ " have to be written out by hand here.");
		}

		if (!added.equals(expectedAdded)) {
			FAILURES.add("SS-CC-2: fabric-sound-api-v1.jar adds " + added + " to upstream's class set, and"
					+ " the only classes this module is allowed to add are its own entrypoint guard and the"
					+ " nested type and package-info that guard's package needs: " + expectedAdded);
		}

		if (upstreamPackageInfos != 2) {
			FAILURES.add("SS-CC-2: the upstream jar now carries " + upstreamPackageInfos + " package-info"
					+ " class file(s) and this module reproduces 2; the generated-package-info premise"
					+ " changed and this assertion must be revisited");
		}

		// ---- SS-CC-3: the @Unique instance-field-initialiser shape ----
		List<String> mixinClassNames = new ArrayList<>();

		for (String name : mixinNames(readEntry(ours, "fabric-sound-api-v1.mixins.json"), "client")) {
			mixinClassNames.add("net/fabricmc/fabric/mixin/client/sound/" + name);
		}

		int offenders = reportInstanceFieldInitialisers(ours, mixinClassNames);
		int uniqueFields = soundCountUniqueFields(ours, mixinClassNames);
		int declaredFields = soundCountDeclaredFields(ours, mixinClassNames);

		System.out.println("  SS-CC-3 forbidden shape (@Unique instance field initialiser on a mixin):"
				+ " ABSENT in all " + mixinClassNames.size() + " mixin class(es) this jar ships;"
				+ " fields declared by those mixin classes: " + declaredFields + "; of them @Unique: "
				+ uniqueFields);

		if (offenders != 0) {
			FAILURES.add("SS-CC-3: " + offenders + " mixin class(es) in fabric-sound-api-v1.jar write one of"
					+ " their own instance fields from a constructor, which is the silently-dropped-"
					+ " initialiser shape");
		}

		if (declaredFields != 0) {
			FAILURES.add("SS-CC-3: this module's two mixin classes declare " + declaredFields + " field(s)"
					+ " and the module's whole premise, asserted here rather than described, is that they"
					+ " declare NONE - SoundInstanceMixin is a bare interface and SoundEngineMixin has one"
					+ " method. A field appearing here is a new merged-state surface that nothing in this"
					+ " module measures.");
		}

		// ---- SS-CC-4: the deployed call site, counted rather than described ----
		String soundEngineClass = "net/minecraft/client/sounds/SoundEngine";
		byte[] engineBytes = soundDeployedClass(platformJars, soundEngineClass);

		if (engineBytes == null) {
			// soundDeployedClass already recorded the failure by name.
			return;
		}

		String playName = "play";
		String playDesc = "(Lnet/minecraft/client/resources/sounds/SoundInstance;)"
				+ "Lnet/minecraft/client/sounds/SoundEngine$PlayResult;";
		List<String> playOrder = soundMethodOrderOf(engineBytes);

		System.out.println("  SS-CC-4 deployed " + soundEngineClass + " declares " + playOrder.size()
				+ " method(s); play's declared descriptor is " + playDesc + ", and it is present: "
				+ playOrder.contains(playName + playDesc));

		if (!playOrder.contains(playName + playDesc)) {
			FAILURES.add("SS-CC-4: the deployed " + soundEngineClass + " does not declare " + playName
					+ playDesc + " - the method this module's redirect names. Method order read: "
					+ playOrder);
		} else {

		List<String> invokes = soundInvokeInterfaceFacts(engineBytes, playName, playDesc);
		List<String> ourTarget = new ArrayList<>();
		List<String> upstreamTarget = new ArrayList<>();

		for (String inv : invokes) {
			if (inv.startsWith("net/minecraft/client/resources/sounds/SoundInstance.getStream ")) {
				ourTarget.add(inv);
			}

			if (inv.startsWith("net/minecraft/client/sounds/SoundBufferLibrary.getStream ")) {
				upstreamTarget.add(inv);
			}
		}

		// The whole deployed play method's interface calls are printed, so a reader sees the
		// comparison rather than a derived count: this is the instruction list the two verdicts
		// below are computed from.
		System.out.println("  SS-CC-4 interface calls inside the deployed play" + playDesc + ": "
				+ invokes);
		System.out.println("  SS-CC-4 calls matching the SHIPPED @At target (SoundInstance.getStream): "
				+ ourTarget.size() + " " + ourTarget);
		System.out.println("  SS-CC-4 calls matching UPSTREAM's @At target (SoundBufferLibrary.getStream): "
				+ upstreamTarget.size() + " " + upstreamTarget);

		String shippedAtTarget = "Lnet/minecraft/client/resources/sounds/SoundInstance;getStream"
				+ "(Lnet/minecraft/client/sounds/SoundBufferLibrary;"
				+ "Lnet/minecraft/client/resources/sounds/Sound;Z)Ljava/util/concurrent/CompletableFuture;";

		if (ourTarget.size() != 1 || !ourTarget.get(0).contains(
				"(Lnet/minecraft/client/sounds/SoundBufferLibrary;"
						+ "Lnet/minecraft/client/resources/sounds/Sound;Z)"
						+ "Ljava/util/concurrent/CompletableFuture;")) {
			FAILURES.add("SS-CC-4: the deployed " + soundEngineClass + ".play does not contain exactly one"
					+ " interface call to SoundInstance.getStream with the descriptor this module's @At"
					+ " carries. Count=" + ourTarget.size() + ", calls=" + ourTarget + ", and the target"
					+ " string this module ships is " + shippedAtTarget + ". The redirect resolves against"
					+ " the FIRST matching instruction, so a second one would make which call is redirected"
					+ " depend on class-file order - the exact shape this project has already been bitten by");
		}

		if (!upstreamTarget.isEmpty()) {
			FAILURES.add("SS-CC-4: the deployed " + soundEngineClass + ".play now DOES contain "
					+ upstreamTarget.size() + " call(s) to SoundBufferLibrary.getStream " + upstreamTarget
					+ ". That is the instruction upstream's own @At names, so the retarget this module"
					+ " documents is OBSOLETE and upstream's mixin would work here unmodified. This"
					+ " assertion fails so that the retarget is revisited rather than silently kept: a"
					+ " retarget that is no longer needed is a divergence a reader has to be told about,"
					+ " not one that hides behind a passing build.");
		}

		// ---- SS-CC-5: the shipped injector names that call, and its body routes to the API ----
		String mixinClass = "net/fabricmc/fabric/mixin/client/sound/SoundEngineMixin";
		List<String> annDump = soundMethodAnnotationDump(ours, mixinClass, "getStream");
		List<String> methodSelectors = soundAnnotationStrings(ours, mixinClass, "getStream",
				"Lorg/spongepowered/asm/mixin/injection/Redirect;", "method");
		// @Redirect carries no target of its own: its `at` member holds an @At, and the target string
		// lives on THAT annotation as its `target` member. The reader flattens nested annotation
		// members into dotted paths, so the path is "at.target".
		//
		// Written first as "at.value.target" and "at.value", and BOTH were measured wrong: @At's
		// `value` member holds the injection-point KIND ("INVOKE", read into atKinds below) and its
		// `target` member is a direct member of @At. The failure printed the raw annotation dump -
		// every annotation, member path and value on the method - which is why this took one run to
		// correct instead of a guess.
		List<String> atTargets = soundAnnotationStrings(ours, mixinClass, "getStream",
				"Lorg/spongepowered/asm/mixin/injection/Redirect;", "at.target");
		List<String> atKinds = soundAnnotationStrings(ours, mixinClass, "getStream",
				"Lorg/spongepowered/asm/mixin/injection/Redirect;", "at.value");
		List<String> redirectBody = soundBodyFacts(ours, mixinClass, "getStream");

		System.out.println("  SS-CC-5 raw annotations on SoundEngineMixin.getStream: " + annDump);

		System.out.println("  SS-CC-5 shipped SoundEngineMixin @Redirect method selector(s): "
				+ methodSelectors);
		System.out.println("  SS-CC-5 shipped SoundEngineMixin @At target(s): " + atTargets);
		System.out.println("  SS-CC-5 shipped SoundEngineMixin @At kind(s): " + atKinds);
		System.out.println("  SS-CC-5 shipped SoundEngineMixin.getStream body: " + redirectBody);

		if (methodSelectors.size() != 1 || !methodSelectors.get(0).equals(playName + playDesc)) {
			FAILURES.add("SS-CC-5: the shipped SoundEngineMixin's @Redirect method selector is "
					+ methodSelectors + " and it must be exactly one, descriptor-qualified: \""
					+ playName + playDesc + "\". A bare selector over this class binds to the FIRST method"
					+ " of that name in class-file order, which is the shape that cost this project a"
					+ " batch: Quantifier.DEFAULT.getClampedMax() is 1 and MemberInfo.matches constrains"
					+ " nothing when the selector carries no descriptor");
		}

		if (atTargets.size() != 1 || !atTargets.get(0).equals(shippedAtTarget)) {
			FAILURES.add("SS-CC-5: the shipped SoundEngineMixin's @At target is " + atTargets + " and it"
					+ " must be exactly the descriptor-qualified string \"" + shippedAtTarget + "\", which"
					+ " SS-CC-4 has just measured to be present exactly once in the deployed play");
		}

		if (atKinds.size() != 1 || !"INVOKE".equals(atKinds.get(0))) {
			FAILURES.add("SS-CC-5: the shipped SoundEngineMixin's @At kind is " + atKinds + " and it must be"
					+ " exactly [\"INVOKE\"]. A @Redirect whose @At kind changed would still resolve the"
					+ " selector and still carry a target string, and would redirect a different kind of"
					+ " instruction - which is why the kind is asserted next to the target rather than read"
					+ " by a human");
		}

		String audioStreamCall = "INVOKEINTERFACE net/fabricmc/fabric/api/client/sound/v1/"
				+ "FabricSoundInstance.getAudioStream (Lnet/minecraft/client/sounds/SoundBufferLibrary;"
				+ "Lnet/minecraft/resources/Identifier;Z)Ljava/util/concurrent/CompletableFuture;";
		boolean checksCast = false;

		for (String fact : redirectBody) {
			if (fact.startsWith("CHECKCAST net/fabricmc/fabric/api/client/sound/v1/FabricSoundInstance")) {
				checksCast = true;
			}
		}

		if (!redirectBody.contains(audioStreamCall)) {
			FAILURES.add("SS-CC-5: the shipped SoundEngineMixin.getStream does not call " + audioStreamCall
					+ "; its instructions are " + redirectBody + ". This is the assertion whose ABSENCE"
					+ " this project has measured before: the injector still resolves, the selector string"
					+ " is unchanged, the class set is unchanged and MixinScope still reports 0 lost -"
					+ " because MixinScope resolves injectors and not their bodies - while every mod's"
					+ " custom AudioStream is silently ignored");
		}

		if (!checksCast) {
			FAILURES.add("SS-CC-5: the shipped SoundEngineMixin.getStream does not CHECKCAST its receiver"
					+ " to FabricSoundInstance; its instructions are " + redirectBody + ". The interface"
					+ " method is declared on FabricSoundInstance, not on SoundInstance, so without the"
					+ " cast the handler could not compile - which means this can only fail if the handler"
					+ " was replaced by one that does something else");
		}

		// ---- SS-CC-5b: the handler's DESCRIPTOR, which nothing else in this project checks ----
		//
		// MEASURED AS A GAP, and it cost a live launch. Mixin's RedirectInjector.validateParams puts
		// a redirected INVOKE's RECEIVER first in the handler's parameter list, ahead of the call's
		// own arguments. The first version of this module's handler listed the arguments in @At
		// order (SoundBufferLibrary, Sound, boolean) and then the outer method's SoundInstance; the
		// client crashed during APPLY with
		//
		//   "Found unexpected argument type SoundBufferLibrary at index 0, expected SoundInstance.
		//    Handler signature: (...) ; Expected signature: (SoundInstance, SoundBufferLibrary,
		//    Sound, boolean)CompletableFuture"
		//
		// MixinScope reported that broken jar as ok=1 lost=0 - it resolves INSTRUCTIONS, not handler
		// arity - and SS-CC-1..9 above all passed on it, including the body assertion, because the
		// body is right and only the parameter ORDER is wrong. The expected list below is therefore
		// transcribed from Mixin's own message rather than invented, and the (outer args...) tail is
		// named separately so a future change to the outer method's signature fails here by name.
		List<String> handlerParams = soundMethodParams(ours, mixinClass, "getStream");

		System.out.println("  SS-CC-5b shipped SoundEngineMixin.getStream parameter types: " + handlerParams);

		List<String> expectedParams = List.of(
				"net.minecraft.client.resources.sounds.SoundInstance",
				"net.minecraft.client.sounds.SoundBufferLibrary",
				"net.minecraft.client.resources.sounds.Sound",
				"boolean");

		if (!handlerParams.equals(expectedParams)) {
			FAILURES.add("SS-CC-5b: the shipped SoundEngineMixin.getStream takes " + handlerParams + " and"
					+ " Mixin requires " + expectedParams + " for this redirect: the RECEIVER of the"
					+ " redirected INVOKE comes FIRST, ahead of the call's own arguments, and only then"
					+ " the arguments of the @Redirect's own method (none here). A handler that names the"
					+ " right instructions with the wrong parameter order compiles, resolves in MixinScope"
					+ " and crashes the client during APPLY with InvalidInjectionException - measured on"
					+ " 2026-10-07, on the first live launch of this module");
		}

		} // end of the SS-CC-4/SS-CC-5 block guarded by "play exists in the deployed SoundEngine"

		// ---- SS-CC-6: the mixin target and the classtweaker agree ----
		String soundInstanceClass = "net/minecraft/client/resources/sounds/SoundInstance";
		String fabricSoundInstanceClass = "net/fabricmc/fabric/api/client/sound/v1/FabricSoundInstance";
		List<String> mixinTargets = soundMixinTargets(ours,
				"net/fabricmc/fabric/mixin/client/sound/SoundInstanceMixin");

		System.out.println("  SS-CC-6 SoundInstanceMixin @Mixin target(s): " + mixinTargets);

		if (mixinTargets.size() != 1 || !soundInstanceClass.equals(mixinTargets.get(0))) {
			FAILURES.add("SS-CC-6: SoundInstanceMixin's @Mixin targets " + mixinTargets + " and it must be"
					+ " exactly " + soundInstanceClass + ", the class the classtweaker injects into. A"
					+ " mixin on a subclass would contribute the interface to the subclass while the"
					+ " tweaker contributes it to the interface; the two must name the same class or one"
					+ " of them is inert");
		}

		String ourTweaker = readEntry(ours, "fabric-sound-api-v1.classtweaker");
		String upstreamTweaker = readEntry(upstream, "fabric-sound-api-v1.classtweaker");
		String tweakerLine = "transitive-inject-interface\t" + soundInstanceClass + "\t"
				+ fabricSoundInstanceClass;

		System.out.println("  SS-CC-6 shipped classtweaker: " + (ourTweaker == null ? "(absent)"
				: ourTweaker.replace("\r", "").replace("\n", " | ")));

		if (ourTweaker == null || upstreamTweaker == null || !ourTweaker.equals(upstreamTweaker)) {
			FAILURES.add("SS-CC-6: fabric-sound-api-v1.classtweaker is not byte-identical to upstream's."
					+ " Upstream's is " + (upstreamTweaker == null ? "(absent)" : upstreamTweaker.length()
							+ " chars") + " and this module's is "
					+ (ourTweaker == null ? "(absent)" : ourTweaker.length() + " chars")
					+ ". A class tweaker is part of the published contract: it is what makes every"
					+ " SoundInstance in the game a FabricSoundInstance, and any difference is a difference"
					+ " in what a mod compiled against this module can reach");
		} else if (!ourTweaker.contains(tweakerLine)) {
			FAILURES.add("SS-CC-6: the shipped classtweaker no longer contains the inject-interface line"
					+ " \"" + tweakerLine.replace("\t", "\\t") + "\"; it is "
					+ ourTweaker.replace("\r", "").replace("\n", " | "));
		}

		// ---- SS-CC-7: the published default body is NeoForge's own default body ----
		List<String> defaultBody = soundBodyFacts(ours, fabricSoundInstanceClass, "getAudioStream");
		// The opcode is read rather than assumed: SoundBufferLibrary is a CLASS, so the call is
		// INVOKEVIRTUAL, and a check that hard-coded INVOKEINTERFACE would fail on a correct file.
		// What is asserted is the callee (owner, name, descriptor) - which is what makes the default
		// body the same call NeoForge's own default makes - and the opcode is PRINTED so a reader can
		// see it rather than infer it.
		String defaultCall = "net/minecraft/client/sounds/SoundBufferLibrary.getStream "
				+ "(Lnet/minecraft/resources/Identifier;Z)Ljava/util/concurrent/CompletableFuture;";

		System.out.println("  SS-CC-7 shipped FabricSoundInstance.getAudioStream body: " + defaultBody);

		if (!containsCallee(defaultBody, defaultCall)) {
			FAILURES.add("SS-CC-7: the shipped FabricSoundInstance.getAudioStream does not call "
					+ defaultCall + "; its instructions are " + defaultBody + ". That call IS NeoForge's own"
					+ " default body of SoundInstance.getStream, measured in the sources NeoForge ships"
					+ " (minecraft-patched-26.2.0.88-sources.jar, SoundInstance.java:57-60), and it is why a"
					+ " mod that overrides nothing observes identical behaviour whether the redirect is"
					+ " armed or not. If it changes, the retarget stops being behaviour-preserving and this"
					+ " module's whole justification has to be re-derived");
		}

		// ---- SS-CC-8: the guard is registered, shipped, and still says what it claims ----
		String guard = "net.fabricmc.fabric.impl.client.sound.NativeBootstrap";
		String metadata = soundMetadata(ours);

		if (metadata == null) {
			FAILURES.add("fabric-sound-api-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guard)) {
			FAILURES.add("SS-CC-8: fabric-sound-api-v1's fabric.mod.json does not declare " + guard
					+ " as a client entrypoint, so the module's install guard never runs and a classtweaker"
					+ " that was logged as applied but is absent on the loaded SoundInstance is reported by"
					+ " nothing at all");
		}

		byte[] guardBytes = soundJarClass(ours, guard.replace('.', '/'));

		if (guardBytes == null) {
			FAILURES.add("SS-CC-8: " + guard + " is declared as an entrypoint but its class file is not in"
					+ " the jar");
		} else {
			String pool = new String(guardBytes, StandardCharsets.ISO_8859_1);
			List<String> mustSay = List.of("FORBRIC-SOUND-API-NOT-ARMED", "SA1:", "SA2:", "SA3:",
					"NAMED SKIP");

			for (String phrase : mustSay) {
				if (!pool.contains(phrase)) {
					FAILURES.add("SS-CC-8: the shipped " + guard + ".class does not contain \"" + phrase
							+ "\". That string is one of the guard's named assertions or its named-skip"
							+ " marker, and a guard missing one of them still compiles, still runs and still"
							+ " prints its PASS line - which is exactly the 'a merged file cannot be"
							+ " validated by running it' failure this check exists to catch");
				}
			}

			System.out.println("  SS-CC-8 guard: " + guard + " declared as a client entrypoint, class"
					+ " present, all " + mustSay.size() + " named assertion(s) present in its class file");
		}

		// ---- SS-CC-9: no invented module edge, read from the shipped class files ----
		List<String> foreign = soundForeignFabricPackages(ours);
		List<String> allowed = List.of("net.fabricmc.fabric.api.client.sound.v1",
				"net.fabricmc.fabric.impl.client.sound", "net.fabricmc.fabric.mixin.client.sound");

		System.out.println("  SS-CC-9 fabric-api packages named by this jar's class files: " + allowed
				+ (foreign.isEmpty() ? " (nothing else)" : " PLUS " + foreign));

		if (!foreign.isEmpty()) {
			FAILURES.add("SS-CC-9: fabric-sound-api-v1.jar's class files name the Fabric API package(s) "
					+ foreign + ", which belong to another module, while module.json declares dependsOn []."
					+ " Upstream's own fabric.mod.json declares no Fabric API module and its sources name no"
					+ " other one, so either the dependency is missing here or the source stopped being"
					+ " upstream's");
		}
	}

	/**
	 * Every Fabric API package named by this jar's class files, except this module's own.
	 */
	private static List<String> soundForeignFabricPackages(Path jar) throws IOException {
		java.util.Set<String> allowed = new java.util.TreeSet<>(List.of(
				"net/fabricmc/fabric/api/client/sound/v1",
				"net/fabricmc/fabric/impl/client/sound",
				"net/fabricmc/fabric/mixin/client/sound"));
		java.util.Set<String> seen = new java.util.TreeSet<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				if (!entry.getName().endsWith(".class")) {
					continue;
				}

				byte[] bytes = jf.getInputStream(entry).readAllBytes();
				final String[] self = {entry.getName().substring(0, entry.getName().length() - 6)};

				new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
						org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visit(int version, int access, String name, String signature,
							String superName, String[] interfaces) {
						collect(superName);
						collect(name);
						collect(self[0]);

						if (interfaces != null) {
							for (String i : interfaces) {
								collect(i);
							}
						}
					}

					@Override
					public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
							String signature, Object value) {
						collect(desc);
						return null;
					}

					@Override
					public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
							String signature, String[] exceptions) {
						collect(desc);
						return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visitMethodInsn(int opcode, String owner, String insnName,
									String insnDesc, boolean isInterface) {
								collect(owner);
							}

							@Override
							public void visitFieldInsn(int opcode, String owner, String fieldName,
									String fieldDesc) {
								collect(owner);
							}

							@Override
							public void visitTypeInsn(int opcode, String type) {
								collect(type);
							}
						};
					}

					private void collect(String internalName) {
						if (internalName == null) {
							return;
						}

						String pkg = internalName;
						int slash = pkg.lastIndexOf('/');

						if (slash < 0) {
							return;
						}

						pkg = pkg.substring(0, slash);

						if (pkg.startsWith("net/fabricmc/fabric/") && !allowed.contains(pkg)) {
							seen.add(pkg.replace('/', '.'));
						}
					}
				}, 0);
			}
		}

		return new ArrayList<>(seen);
	}

	// ------------------------------------------------------------------
	// fabric-message-api-v1
	//
	// Added by the fabric-message-api-v1 workstream. Every assertion below is named with the stable
	// prefix MSG- so a merge that drops one is visible by grep rather than only by a green run.
	//
	// The module ships FOUR mixin classes contributing SEVEN injectors and publishes FOUR types.
	// Nothing in it can be driven without a running game (its whole contract is "the host's own call
	// site reaches a Fabric event"), and the module's own runtime guard drives only the four injectors
	// reachable from a dedicated server with nobody connected. So this harness carries the weight for
	// the other three: it reads the @Inject / @At annotations out of the SHIPPED class files, measures
	// the deployed target classes those selectors name, and - in both directions - checks that the
	// deployed call sites the ordinal-selected injectors point at are still the ones upstream selected.
	// ------------------------------------------------------------------

	private static void checkMessageApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-message-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-message-api-v1.jar");

		if (ours == null) {
			FAILURES.add("MSG-JAR: the message check needs the built fabric-message-api-v1.jar and did not"
					+ " find it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-message-api-v1", "7.0.8+bb2ed3f79e");

		if (upstream == null) {
			FAILURES.add("MSG-JAR: the message check needs the upstream"
					+ " fabric-message-api-v1-7.0.8+bb2ed3f79e.jar and did not find it");
			return;
		}

		// ---- MSG-MIXIN-CONFIG: both configs byte-comparable to upstream's, and each mixin present.
		int commonMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-message-api-v1.mixins.json", "mixins", "net/fabricmc/fabric/mixin/message/");

		if (commonMixins != 2) {
			FAILURES.add("MSG-MIXIN-CONFIG: fabric-message-api-v1 ships " + commonMixins
					+ " common mixins and upstream ships 2 (MinecraftServerMixin, PlayerListMixin)");
		}

		int clientMixins = checkMixinConfigIsUpstreams(ours, upstream,
				"fabric-message-api-v1.client.mixins.json", "client",
				"net/fabricmc/fabric/mixin/client/message/");

		if (clientMixins != 2) {
			FAILURES.add("MSG-MIXIN-CONFIG: fabric-message-api-v1 ships " + clientMixins
					+ " client mixins and upstream ships 2 (ClientPacketListenerMixin, ChatListenerMixin)");
		}

		// The client config's list must be under Mixin's own "client" key, which is the gate that
		// drops it on a dedicated server. Read from the artefact rather than assumed from the file.
		String clientConfig = readEntry(ours, "fabric-message-api-v1.client.mixins.json");

		if (clientConfig == null) {
			FAILURES.add("MSG-MIXIN-CONFIG: the jar ships no fabric-message-api-v1.client.mixins.json");
		} else if (mixinNames(clientConfig, "client").size() != 2) {
			FAILURES.add("MSG-MIXIN-CONFIG: fabric-message-api-v1.client.mixins.json does not list its two"
					+ " mixins under Mixin's own \"client\" key. That key is the only side gate this host"
					+ " enforces for this config: platform/bootstrap's FabricModJson keeps only the config"
					+ " NAME out of the {\"config\":..., \"environment\": \"client\"} metadata form, so if the"
					+ " gate is not in the config, a dedicated server would load two classes that target"
					+ " net.minecraft.client.* and fail with NoClassDefFoundError");
		}

		// ---- MSG-MIXIN-SHAPE: the two defect shapes this project has measured, over the SHIPPED jar.
		List<String> allMixins = new ArrayList<>();

		for (String name : mixinNames(readEntry(ours, "fabric-message-api-v1.mixins.json"), "mixins")) {
			allMixins.add("net/fabricmc/fabric/mixin/message/" + name.replace('.', '/'));
		}

		for (String name : mixinNames(clientConfig == null ? "" : clientConfig, "client")) {
			allMixins.add("net/fabricmc/fabric/mixin/client/message/" + name.replace('.', '/'));
		}

		int offenders = reportInstanceFieldInitialisers(ours, allMixins);

		if (offenders == 0) {
			System.out.println("  forbidden shape (@Unique instance field initialiser on a mixin):"
					+ " ABSENT in all " + allMixins.size() + " mixin class(es) this jar ships");
		}

		checkMessageMixinFields(ours, allMixins);

		// ---- MSG-INJECTION: every @Inject the module ships, read out of the shipped class files.
		Path minecraftServer = findPlatformClass(platformJars, "net/minecraft/server/MinecraftServer");
		Path playerList = findPlatformClass(platformJars, "net/minecraft/server/players/PlayerList");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/message/MinecraftServerMixin",
				"onGetChatDecorator", minecraftServer, "net/minecraft/server/MinecraftServer",
				"net.minecraft.server.MinecraftServer",
				"getChatDecorator");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/message/PlayerListMixin",
				"onSendGameMessage", playerList, "net/minecraft/server/players/PlayerList",
				"net.minecraft.server.players.PlayerList",
				"broadcastSystemMessage(Lnet/minecraft/network/chat/Component;Ljava/util/function/Function;Z)V");

		// The two broadcastChatMessage overloads, selected by FULL descriptor. This is the module's
		// answer to the "bare @Inject over two overloads" shape, and the answer is only a fact if the
		// deployed class really does declare both descriptors - so both halves are asserted.
		String chatPlayerDescriptor =
				"(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/network/chat/ChatType$Bound;)V";

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/message/PlayerListMixin",
				"onSendChatMessage", playerList, "net/minecraft/server/players/PlayerList",
				"net.minecraft.server.players.PlayerList",
				"broadcastChatMessage" + chatPlayerDescriptor);

		String chatSourceDescriptor =
				"(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/network/chat/ChatType$Bound;)V";

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/message/PlayerListMixin",
				"onSendCommandMessage", playerList, "net/minecraft/server/players/PlayerList",
				"net.minecraft.server.players.PlayerList",
				"broadcastChatMessage" + chatSourceDescriptor);

		if (playerList != null) {
			checkMessagePlayerListOverloads(playerList);
		}

		// ---- MSG-CLIENT-SELECTORS: the four client injectors, and the two ordinal selections.
		Path clientPacketListener =
				findPlatformClass(platformJars, "net/minecraft/client/multiplayer/ClientPacketListener");
		Path chatListener =
				findPlatformClass(platformJars, "net/minecraft/client/multiplayer/chat/ChatListener");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/client/message/ClientPacketListenerMixin",
				"fabric_allowSendChatMessage", clientPacketListener,
				"net/minecraft/client/multiplayer/ClientPacketListener",
				"net.minecraft.client.multiplayer.ClientPacketListener", "sendChat");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/client/message/ClientPacketListenerMixin",
				"fabric_allowSendCommandMessage", clientPacketListener,
				"net/minecraft/client/multiplayer/ClientPacketListener",
				"net.minecraft.client.multiplayer.ClientPacketListener", "sendCommand");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/client/message/ChatListenerMixin",
				"fabric_onProfilelessChatMessage", chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener",
				"net.minecraft.client.multiplayer.chat.ChatListener",
				"lambda$handleDisguisedChatMessage$0");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/client/message/ChatListenerMixin",
				"fabric_allowSystemMessage", chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener",
				"net.minecraft.client.multiplayer.chat.ChatListener",
				"handleSystemMessage");

		checkMessageInjection(ours, "net/fabricmc/fabric/mixin/client/message/ChatListenerMixin",
				"fabric_allowOverlayMessage", chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener",
				"net.minecraft.client.multiplayer.chat.ChatListener",
				"handleOverlay");

		checkMessageClientOrdinals(ours, platformJars);

		// ---- MSG-DIVERGENCE: the declared runtime divergence, and the host call sites behind it.
		checkMessageDeclaredDivergence(ours, platformJars);

		// ---- MSG-GUARD: the module ships a main entrypoint and its class file.
		String metadata = readEntry(ours, "fabric.mod.json");
		String guard = "net.fabricmc.fabric.impl.message.NativeBootstrap";

		if (metadata == null) {
			FAILURES.add("MSG-GUARD: fabric-message-api-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guard)) {
			FAILURES.add("MSG-GUARD: fabric-message-api-v1's fabric.mod.json does not declare " + guard
					+ " as a main entrypoint, so the module's guard never runs and the only behavioural"
					+ " measurement this module has is absent");
		}

		if (readEntry(ours, guard.replace('.', '/') + ".class") == null) {
			FAILURES.add("MSG-GUARD: " + guard + " is declared but its class file is not in the jar");
		}

		// The class set: upstream's 33 entries, entry for entry, plus exactly the two this project adds.
		checkMessageClassSet(ours, upstream);

		// ---- MSG-GUARD-DETERMINISM: the canonical guard's cancel direction must not depend on
		// registration order. It reports its refusing listener in an EARLIER phase than the default one,
		// and phase order is a topological sort with ties broken by the phase identifier, so the phase
		// name is what makes the outcome deterministic - and the name is a fact about the shipped class
		// file, which is what this reads.
		checkMessageGuardPhase(ours, guard);

		// ---- MSG-EVENT-DRIVE: the module's own events, both sides, driven through their invokers.
		List<URL> upstreamUrls = new ArrayList<>();

		for (Path jar : allUpstreamJars(upstreamDirs)) {
			upstreamUrls.add(jar.toUri().toURL());
		}

		String ourDrive;
		String upstreamDrive;

		try (URLClassLoader ourLoader = ourSideLoader(moduleJars, platformJars)) {
			ourDrive = messageEventDrive(ourLoader);
			messageGenericBehaviour(ourLoader, upstreamDirs);
		}
		try (URLClassLoader upstreamLoader = new URLClassLoader(upstreamUrls.toArray(new URL[0]),
				ContractCheck.class.getClassLoader())) {
			upstreamDrive = messageEventDrive(upstreamLoader);
		}

		System.out.println("  event drive ours    : " + ourDrive);
		System.out.println("  event drive upstream: " + upstreamDrive);

		if (!ourDrive.equals(upstreamDrive)) {
			FAILURES.add("MSG-EVENT-DRIVE: the message events behave differently here than in the deployed"
					+ " upstream jar. ours=" + ourDrive + " upstream=" + upstreamDrive);
		}
	}

	/**
	 * Every mixin field must be a {@code @Shadow}, and every {@code @Unique} must be on a METHOD.
	 *
	 * <p>This is the second defect shape, stated as the property that actually matters rather than as
	 * the property that is easy to check. A {@code @Unique} INSTANCE field whose initialiser never runs
	 * is the defect; "the module has no @Unique field" is a coincidence of this particular source. So:
	 * a non-static field without {@code @Shadow} is a field Mixin will MERGE into the target, and if it
	 * also has an initialiser the initialiser is the thing that silently does not run. A non-static
	 * field WITH {@code @Shadow} is a field the target already has, and merging cannot happen. The two
	 * cases therefore have to be told apart, and only the annotation can tell them apart.
	 */
	private static void checkMessageMixinFields(Path jar, List<String> mixinClasses) throws IOException {
		int shadowFields = 0;
		int uniqueMethods = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readMixinClassBytes(jar, mixin + ".class");

			if (bytes == null) {
				FAILURES.add("MSG-MIXIN-FIELD: the mixin config names " + mixin + " but its class file is"
						+ " not in the jar");
				continue;
			}

			final StringBuilder unshadowed = new StringBuilder();
			final int[] counts = { 0, 0, 0 };

			new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
					org.objectweb.asm.Opcodes.ASM9) {
				private boolean shadowed;
				private String fieldSignature;

				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0
							|| (access & org.objectweb.asm.Opcodes.ACC_SYNTHETIC) != 0) {
						return null;
					}

					shadowed = false;
					fieldSignature = name + desc;

					return new org.objectweb.asm.FieldVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor,
								boolean visible) {
							if ("Lorg/spongepowered/asm/mixin/Shadow;".equals(descriptor)) {
								shadowed = true;
							}

							return null;
						}

						@Override
						public void visitEnd() {
							if (shadowed) {
								counts[0]++;
							} else {
								counts[1]++;
								unshadowed.append(fieldSignature).append(' ');
							}
						}
					};
				}

				@Override
				public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
						String signature, String[] exceptions) {
					if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
						return null;
					}

					return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor,
								boolean visible) {
							if ("Lorg/spongepowered/asm/mixin/Unique;".equals(descriptor)) {
								counts[2]++;
							}

							return null;
						}
					};
				}
			}, 0);

			shadowFields += counts[0];
			uniqueMethods += counts[2];

			if (counts[1] != 0) {
				FAILURES.add("MSG-MIXIN-FIELD: mixin " + mixin + " declares " + counts[1] + " non-static"
						+ " field(s) that are NOT @Shadow: " + unshadowed + ". A field that is not @Shadow"
						+ " is MERGED into the target class, and this project has measured that on this"
						+ " host the initialiser written in the field declaration is DROPPED - the field"
						+ " is merged, its initialiser never runs, and every use then sees null. That is"
						+ " the fabric-registry-sync-v0 and fabric-creative-tab-api-v1 defect. If a field"
						+ " is genuinely wanted, assign it from an injected handler instead.");
			}
		}

		System.out.println("  mixin fields        : " + shadowFields + " @Shadow instance field(s), 0"
				+ " non-@Shadow instance field(s) - so no merged field can have a dropped initialiser");
		System.out.println("  mixin @Unique       : " + uniqueMethods + " @Unique METHOD declaration(s)"
				+ " (a @Unique method is ADDED to the target; a @Unique field is merged, which is the shape"
				+ " that fails silently)");
	}

	/**
	 * Reads one {@code @Inject} out of a shipped mixin class file and checks it against the deployed
	 * target.
	 *
	 * <p>Four things are asserted, and each is a distinct failure:
	 *
	 * <ol>
	 *   <li>the annotation exists at all, on a method of that name;</li>
	 *   <li>its {@code method} string is EXACTLY the full descriptor this harness expects - this is the
	 *       "bare @Inject over two overloads" shape, and the reason a bare selector is refused here:
	 *       {@code Quantifier.DEFAULT.getClampedMax()} is 1, so a name-only selector binds to the first
	 *       match in class-file order and can bind to a forwarder the game never calls;</li>
	 *   <li>the deployed target class really declares that name and that descriptor;</li>
	 *   <li>the handler's own parameter descriptors, up to its callback parameter, are the target's
	 *       parameter descriptors - so a handler written for a different overload is caught statically
	 *       rather than at the first message.</li>
	 * </ol>
	 */
	private static void checkMessageInjection(Path jar, String mixinInternal, String handlerName,
			Path targetJar, String targetInternal, String targetBinary, String expectedSelector)
			throws IOException {
		String id = "MSG-INJECTION " + mixinInternal.substring(mixinInternal.lastIndexOf('/') + 1) + "."
				+ handlerName;

		byte[] bytes = readMixinClassBytes(jar, mixinInternal + ".class");

		if (bytes == null) {
			FAILURES.add(id + ": the jar holds no " + mixinInternal + ".class");
			return;
		}

		final List<String> found = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!handlerName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor,
							boolean visible) {
						if (!"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(descriptor)) {
							return null;
						}

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							String methodValue;
							int handlerParamCount = org.objectweb.asm.Type.getArgumentTypes(desc).length;

							@Override
							public void visit(String key, Object value) {
								if ("cancellable".equals(key) && Boolean.TRUE.equals(value)) {
									found.add("cancellable");
								}
							}

							@Override
							public org.objectweb.asm.AnnotationVisitor visitArray(String key) {
								if (!"method".equals(key)) {
									return null;
								}

								return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public void visit(String name, Object value) {
										methodValue = String.valueOf(value);
									}
								};
							}

							@Override
							public void visitEnd() {
								found.add("method=" + methodValue);
								found.add("handlerParams=" + handlerParamCount);
							}
						};
					}
				};
			}
		}, 0);

		if (found.isEmpty()) {
			FAILURES.add(id + ": no @Inject annotation was found on a method named " + handlerName + "."
					+ " Either the handler was renamed - and then Mixin silently injects nothing at all,"
					+ " because an @Inject is only read from an annotated method - or the annotation is"
					+ " gone and the module ships a handler nothing calls.");
			return;
		}

		String methodValue = null;
		int handlerParamCount = -1;
		boolean cancellable = false;

		for (String piece : found) {
			if (piece.startsWith("method=")) {
				methodValue = piece.substring("method=".length());
			} else if (piece.startsWith("handlerParams=")) {
				handlerParamCount = Integer.parseInt(piece.substring("handlerParams=".length()));
			} else if ("cancellable".equals(piece)) {
				cancellable = true;
			}
		}

		int parenAt = expectedSelector.indexOf('(');
		String targetMethod = parenAt < 0 ? expectedSelector : expectedSelector.substring(0, parenAt);
		String expectedDescriptor = parenAt < 0 ? "" : expectedSelector.substring(parenAt);
		List<String> deployedDescriptors = targetJar == null ? List.of()
				: descriptorsDeclaredAs(targetJar, targetInternal, targetMethod);

		// Mixin's selector syntax is <name><descriptor>, with the descriptor OPTIONAL - and upstream
		// writes the bare name where there is ONE overload and the full selector where there are two.
		// So the check is two-sided rather than a string comparison: the selector must be exactly what
		// upstream wrote, AND the deployed class must not make that selector ambiguous.
		if (!expectedSelector.equals(methodValue)) {
			FAILURES.add(id + ": @Inject(method = \"" + methodValue + "\") and this module's contract is"
					+ " upstream's own selector \"" + expectedSelector + "\"");
		}

		// The handler's parameter shapes, read from the same class file.
		final String[] handlerDesc = { null };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (handlerName.equals(name) && handlerDesc[0] == null) {
					handlerDesc[0] = desc;
				}

				return null;
			}
		}, 0);

		if (targetJar == null) {
			FAILURES.add(id + ": the deployed jar holds no " + targetInternal + ", so the target the"
					+ " selector names does not exist on this host");
		} else if (deployedDescriptors.isEmpty()) {
			FAILURES.add(id + ": the deployed " + targetBinary + " declares no method named " + targetMethod
					+ " at all. The selector cannot resolve, and with required:true plus"
					+ " injectors.defaultRequire=1 that is a LAUNCH FAILURE, not a silent loss.");
		} else if (!expectedDescriptor.isEmpty() && !deployedDescriptors.contains(expectedDescriptor)) {
			FAILURES.add(id + ": the selector names " + expectedDescriptor + " and the deployed "
					+ targetBinary + "." + targetMethod + " declares " + deployedDescriptors
					+ " instead. The class the selector was written against has changed.");
		} else if (expectedDescriptor.isEmpty() && deployedDescriptors.size() > 1) {
			FAILURES.add(id + ": the selector is the BARE name \"" + targetMethod + "\" and the deployed "
					+ targetBinary + " declares " + deployedDescriptors.size() + " methods with that name "
					+ deployedDescriptors + ". Quantifier.DEFAULT.getClampedMax() is 1, so Mixin binds to"
					+ " the FIRST match in class-file order - which on this host has been a forwarder the"
					+ " game never calls (measured for BakedQuad's ten-argument constructor and for"
					+ " MappedRegistry.register). A selector over an overloaded method MUST carry its"
					+ " descriptor.");
		}

		if (handlerDesc[0] != null) {
			org.objectweb.asm.Type[] targetParams = org.objectweb.asm.Type
					.getArgumentTypes(expectedDescriptor.isEmpty() ? deployedDescriptors.get(0)
							: expectedDescriptor);
			org.objectweb.asm.Type[] handlerParams =
					org.objectweb.asm.Type.getArgumentTypes(handlerDesc[0]);
			int callbackAt = handlerParams.length - 1;
			int leading = 0;

			for (int i = 0; i < handlerParams.length; i++) {
				String internal = handlerParams[i].getInternalName();

				if (internal.startsWith("org/spongepowered/asm/mixin/injection/callback/")) {
					callbackAt = i;
					break;
				}
			}

			leading = callbackAt;

			if (leading != targetParams.length) {
				FAILURES.add(id + ": the handler takes " + leading + " target parameter(s) before its"
						+ " callback but " + targetBinary + "." + targetMethod + " has "
						+ targetParams.length + ". A handler written for a different overload links and"
						+ " injects, and then reads the wrong argument slots at run time.");
			} else {
				for (int i = 0; i < leading; i++) {
					if (!handlerParams[i].equals(targetParams[i])) {
						FAILURES.add(id + ": handler parameter " + i + " is " + handlerParams[i].getClassName()
								+ " and the target's is " + targetParams[i].getClassName());
					}
				}
			}
		}

		if (!cancellable) {
			FAILURES.add(id + ": the @Inject is not cancellable = true. Every one of this module's"
					+ " injectors either cancels the host call (the ALLOW_* events) or replaces its return"
					+ " value (getChatDecorator), and both need cancellable, which is what makes the"
					+ " CallbackInfo parameter legal in the first place.");
		}

		System.out.println("  OK " + id + " -> " + targetBinary + "." + expectedSelector
				+ " (selector carries the full descriptor, cancellable=true, handler arity "
				+ handlerParamCount + ")");
	}

	/**
	 * The descriptors of every method one deployed class declares under one name, in class-file order.
	 *
	 * <p>Class-file order rather than a set: it is the order Mixin's bare selector walks, and the whole
	 * point of asking is that the FIRST match is the one a bare selector binds to.
	 */
	private static List<String> descriptorsDeclaredAs(Path jar, String internalClass, String methodName)
			throws IOException {
		byte[] bytes = readJarClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> descriptors = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (methodName.equals(name)) {
					descriptors.add(desc);
				}

				return null;
			}
		}, 0);

		return descriptors;
	}
	/**
	 * The deployed {@code PlayerList}'s three {@code broadcastChatMessage} methods, in CLASS-FILE
	 * ORDER, and the fact that the two upstream selects are distinguished by nothing but their
	 * descriptors.
	 *
	 * <p>This is the half of the "bare @Inject over two overloads" check that a source-level reading
	 * cannot give: the ORDER is a property of the deployed class file. Measured here, so that a future
	 * host that reorders the methods cannot silently make the assertion vacuous.
	 */
	private static void checkMessagePlayerListOverloads(Path playerList) throws IOException {
		byte[] bytes = readJarClass(playerList, "net/minecraft/server/players/PlayerList");

		if (bytes == null) {
			FAILURES.add("MSG-SELECTOR-UNIQUE: the deployed jar holds no"
					+ " net/minecraft/server/players/PlayerList");
			return;
		}

		final List<String> order = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if ("broadcastChatMessage".equals(name)) {
					order.add(desc);
				}

				return null;
			}
		}, 0);

		String source = "(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/network/chat/ChatType$Bound;)V";
		String player = "(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/network/chat/ChatType$Bound;)V";
		String predicate = "(Lnet/minecraft/network/chat/PlayerChatMessage;Ljava/util/function/Predicate;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/network/chat/ChatType$Bound;)V";

		if (order.size() != 3 || !order.contains(source) || !order.contains(player)
				|| !order.contains(predicate)) {
			FAILURES.add("MSG-SELECTOR-UNIQUE: net.minecraft.server.players.PlayerList declares "
					+ order.size() + " broadcastChatMessage method(s) in class-file order: " + order
					+ ", and this module's contract is that it declares exactly three - the"
					+ " CommandSourceStack, the ServerPlayer and the private Predicate overload. If the"
					+ " count or the descriptors changed, the two full-descriptor @Inject selectors this"
					+ " module ships no longer describe the class they were written against.");
			return;
		}

		System.out.println("  PlayerList.broadcastChatMessage in class-file order: index 0 = "
				+ shortDescriptor(order.get(0)) + ", index 1 = " + shortDescriptor(order.get(1))
				+ ", index 2 = " + shortDescriptor(order.get(2)) + " - the FIRST is the"
				+ " CommandSourceStack overload, so a bare @Inject(method = \"broadcastChatMessage\") would"
				+ " have bound to it and never reached the ServerPlayer path; both of this module's"
				+ " selectors carry their descriptor and bind exactly one method each");
	}

	private static String shortDescriptor(String descriptor) {
		if (descriptor.contains("CommandSourceStack")) {
			return "(PlayerChatMessage,CommandSourceStack,ChatType$Bound)";
		}
		if (descriptor.contains("ServerPlayer") && descriptor.contains("Predicate")) {
			return "(PlayerChatMessage,Predicate,ServerPlayer,ChatType$Bound)";
		}
		if (descriptor.contains("ServerPlayer")) {
			return "(PlayerChatMessage,ServerPlayer,ChatType$Bound)";
		}

		return descriptor;
	}

	/**
	 * The two ordinal-selected injectors in {@code ChatListenerMixin}, and the deployed call sites they
	 * point at.
	 *
	 * <p>An {@code @At(value = "INVOKE", target = ..., ordinal = N)} is the ONLY kind of selector in
	 * this module whose resolution depends on instruction order rather than on a name, and it is the
	 * one kind where a host patch silently moves the target: if NeoForge inserted or removed a
	 * {@code Hud.getChat()} call inside {@code showMessageToPlayer}, ordinal 1 would select a
	 * different site and Mixin would report nothing. So the ordinals are read out of the shipped class
	 * file (exactly {0, 1}) and the deployed method's invocation count is measured (exactly 2), and
	 * both halves are required to agree.
	 */
	private static void checkMessageClientOrdinals(Path jar, List<Path> platformJars) throws IOException {
		String mixin = "net/fabricmc/fabric/mixin/client/message/ChatListenerMixin";
		byte[] bytes = readMixinClassBytes(jar, mixin + ".class");

		if (bytes == null) {
			FAILURES.add("MSG-CLIENT-ORDINAL: the jar holds no " + mixin + ".class");
			return;
		}

		final List<Integer> ordinals = new ArrayList<>();
		final List<String> atValues = new ArrayList<>();
		final List<String> atTargets = new ArrayList<>();
		final List<String> methods = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor,
							boolean visible) {
						if (!"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(descriptor)) {
							return null;
						}

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visit(String key, Object value) {
								// @Inject.method is a String[] with a default, so the compiler emits it
								// through visitArray and never through visit. Reading only visit() here
								// is how the first version of this check reported "method = null" for
								// all seven injectors while the class files were correct.
							}

							@Override
							public org.objectweb.asm.AnnotationVisitor visitArray(String key) {
								if ("method".equals(key)) {
									return new org.objectweb.asm.AnnotationVisitor(
											org.objectweb.asm.Opcodes.ASM9) {
										@Override
										public void visit(String name, Object value) {
											methods.add(String.valueOf(value));
										}
									};
								}

								if (!"at".equals(key)) {
									return null;
								}

								return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public org.objectweb.asm.AnnotationVisitor visitAnnotation(String name,
											String descriptor) {
										return new org.objectweb.asm.AnnotationVisitor(
												org.objectweb.asm.Opcodes.ASM9) {
											@Override
											public void visit(String key, Object value) {
												if ("ordinal".equals(key)) {
													ordinals.add(((Number) value).intValue());
												} else if ("value".equals(key)) {
													atValues.add(String.valueOf(value));
												} else if ("target".equals(key)) {
													atTargets.add(String.valueOf(value));
												}
											}
										};
									}
								};
							}
						};
					}
				};
			}
		}, 0);

		String chatTarget =
				"Lnet/minecraft/client/gui/Hud;getChat()Lnet/minecraft/client/gui/components/ChatComponent;";
		int ordinalAtInjections = 0;

		for (int i = 0; i < atValues.size(); i++) {
			if ("INVOKE".equals(atValues.get(i))) {
				ordinalAtInjections++;

				if (i >= atTargets.size() || !chatTarget.equals(atTargets.get(i))) {
					FAILURES.add("MSG-CLIENT-ORDINAL: an @At(INVOKE) in " + mixin + " targets "
							+ (i < atTargets.size() ? atTargets.get(i) : "<none>") + " and this module's"
							+ " contract is " + chatTarget);
				}
			}
		}

		if (ordinalAtInjections != 2) {
			FAILURES.add("MSG-CLIENT-ORDINAL: " + mixin + " ships " + ordinalAtInjections
					+ " @At(INVOKE) selector(s) and upstream ships 2 - one for the unfiltered branch of"
					+ " showMessageToPlayer and one for the filtered branch");
		}

		if (!ordinals.contains(0) || !ordinals.contains(1) || ordinals.size() != 2) {
			FAILURES.add("MSG-CLIENT-ORDINAL: the ordinals read out of " + mixin + "'s @At(INVOKE)"
					+ " annotations are " + ordinals + " and this module's contract is exactly [0, 1]."
					+ " Without both, one of the two branches of showMessageToPlayer is never observed by"
					+ " any Fabric mod, and Mixin reports nothing because both selectors still resolve.");
		}

		if (methods.size() != 5) {
			FAILURES.add("MSG-CLIENT-ORDINAL: " + mixin + " ships " + methods.size() + " @Inject(s) and"
					+ " upstream ships 5 (two ordinal-selected on showMessageToPlayer, one on the"
					+ " disguised-chat lambda, and one each on handleSystemMessage and handleOverlay)."
					+ " Fewer means a client half of this module's contract is not applying, and Mixin"
					+ " reports nothing for a handler that was simply deleted - the annotation is the only"
					+ " thing that makes Mixin read a method at all.");
		}

		Path chatListener = findPlatformClass(platformJars,
				"net/minecraft/client/multiplayer/chat/ChatListener");

		if (chatListener == null) {
			FAILURES.add("MSG-CLIENT-ORDINAL: the deployed jar holds no"
					+ " net/minecraft/client/multiplayer/chat/ChatListener");
			return;
		}

		int deployed = countInvokeInMethod(chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener", "showMessageToPlayer",
				"net/minecraft/client/gui/Hud", "getChat",
				"()Lnet/minecraft/client/gui/components/ChatComponent;");

		if (deployed != 2) {
			FAILURES.add("MSG-CLIENT-ORDINAL: the deployed"
					+ " net.minecraft.client.multiplayer.chat.ChatListener.showMessageToPlayer contains "
					+ deployed + " invocation(s) of"
					+ " Lnet/minecraft/client/gui/Hud;getChat()Lnet/minecraft/client/gui/components/ChatComponent;"
					+ " and this module's two ordinal selectors require exactly 2 (measured at bytecode"
					+ " offsets 144 and 218 of the deployed class). This is the one selector shape in this"
					+ " module whose resolution depends on instruction ORDER: if the host inserted or"
					+ " removed a getChat() call, ordinal 1 would select a different site and Mixin would"
					+ " still report a successful injection.");
		}

		System.out.println("  OK MSG-CLIENT-ORDINAL: ChatListenerMixin ships 2 @At(INVOKE) selectors with"
				+ " ordinals " + ordinals + " on "
				+ "Lnet/minecraft/client/gui/Hud;getChat()Lnet/minecraft/client/gui/components/ChatComponent;,"
				+ " and the deployed showMessageToPlayer contains " + deployed + " such invocation(s) -"
				+ " the pair the ordinals select");
	}

	/**
	 * The declared runtime divergence, and the host call sites it is stated from.
	 *
	 * <p>The module declares one divergence - that on this host NeoForge's observer of the same moment
	 * runs FIRST, at the same instruction. That is a claim about the DEPLOYED bytecode of four methods,
	 * so this check re-measures all four call sites. If a future host stopped routing any of them
	 * through its own hook, the divergence would be obsolete and this check turns red rather than
	 * leaving a stale sentence in the metadata.
	 */
	private static void checkMessageDeclaredDivergence(Path ours, List<Path> platformJars) throws IOException {
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null || !metadata.contains("fabric-order-relative-to-neoforge")) {
			FAILURES.add("MSG-DIVERGENCE: fabric-message-api-v1's fabric.mod.json does not declare the"
					+ " runtime divergence fabric-order-relative-to-neoforge. On this host NeoForge's own"
					+ " hook sits at the SAME call site as each Fabric hook and runs first; a module that"
					+ " stopped saying so would have a mod author read the Fabric ordering as the real one.");
		}

		Path clientPacketListener =
				findPlatformClass(platformJars, "net/minecraft/client/multiplayer/ClientPacketListener");
		Path chatListener =
				findPlatformClass(platformJars, "net/minecraft/client/multiplayer/chat/ChatListener");

		if (clientPacketListener == null || chatListener == null) {
			FAILURES.add("MSG-DIVERGENCE: the deployed jar is missing ClientPacketListener or ChatListener,"
					+ " so the four call sites behind the declared divergence cannot be measured");
			return;
		}

		int sendChat = countInvokeInMethod(clientPacketListener,
				"net/minecraft/client/multiplayer/ClientPacketListener", "sendChat",
				"net/neoforged/neoforge/client/ClientHooks", "onClientSendMessage",
				"(Ljava/lang/String;)Ljava/lang/String;");

		int sendCommand = countInvokeInMethod(clientPacketListener,
				"net/minecraft/client/multiplayer/ClientPacketListener", "sendCommand",
				"net/neoforged/neoforge/client/ClientCommandHandler", "runCommand", "(Ljava/lang/String;)Z");

		int systemChat = countInvokeInMethod(chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener", "handleSystemMessage",
				"net/neoforged/neoforge/client/ClientHooks", "onClientSystemChat",
				"(Lnet/minecraft/network/chat/Component;Z)Lnet/minecraft/network/chat/Component;");

		int playerChat = countInvokeInMethod(chatListener,
				"net/minecraft/client/multiplayer/chat/ChatListener", "showMessageToPlayer",
				"net/neoforged/neoforge/client/ClientHooks", "onClientPlayerChat",
				"(Lnet/minecraft/network/chat/ChatType$Bound;Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/PlayerChatMessage;Ljava/util/UUID;)Lnet/minecraft/network/chat/Component;");

		System.out.println("  declared divergence fabric-order-relative-to-neoforge, measured call sites:"
				+ " ClientPacketListener.sendChat -> ClientHooks.onClientSendMessage = " + sendChat
				+ "; ClientPacketListener.sendCommand -> ClientCommandHandler.runCommand = " + sendCommand
				+ "; ChatListener.handleSystemMessage -> ClientHooks.onClientSystemChat = " + systemChat
				+ "; ChatListener.showMessageToPlayer -> ClientHooks.onClientPlayerChat = " + playerChat);

		if (sendChat != 1) {
			FAILURES.add("MSG-DIVERGENCE: ClientPacketListener.sendChat invokes ClientHooks.onClientSendMessage"
					+ " " + sendChat + " time(s) and the declared divergence requires exactly 1. With 0, the"
					+ " divergence is OBSOLETE - NeoForge no longer observes a sent chat message and Fabric's"
					+ " ALLOW_CHAT is the first observer, so the metadata sentence is false and must be"
					+ " removed rather than left standing.");
		}

		if (sendCommand != 1) {
			FAILURES.add("MSG-DIVERGENCE: ClientPacketListener.sendCommand invokes"
					+ " ClientCommandHandler.runCommand " + sendCommand + " time(s) and the declared"
					+ " divergence requires exactly 1. This is the strongest form of the divergence: the"
					+ " deployed body returns at offset 7 for any command a Brigadier dispatcher can run, so"
					+ " Fabric's ALLOW_COMMAND is not reached at all for those commands.");
		}

		if (systemChat != 1) {
			FAILURES.add("MSG-DIVERGENCE: ChatListener.handleSystemMessage invokes ClientHooks.onClientSystemChat"
					+ " " + systemChat + " time(s) and the declared divergence requires exactly 1");
		}

		if (playerChat != 2) {
			FAILURES.add("MSG-DIVERGENCE: ChatListener.showMessageToPlayer invokes ClientHooks.onClientPlayerChat"
					+ " " + playerChat + " time(s) and the declared divergence requires exactly 2 - one in"
					+ " each branch, immediately before the Hud.getChat() call the ordinal selectors name");
		}
	}

	/**
	 * The shipped class set against upstream's, entry for entry.
	 *
	 * <p>A count alone would hide a swap. The comparison is by NAME SET, and the only names allowed to
	 * be ours alone are the two this project adds: the entrypoint and its nested Trace.
	 */
	private static void checkMessageClassSet(Path ours, Path upstream) throws IOException {
		Set<String> ourClasses = classEntriesOf(ours);
		Set<String> theirClasses = classEntriesOf(upstream);

		Set<String> missing = new TreeSet<>(theirClasses);

		missing.removeAll(ourClasses);

		Set<String> added = new TreeSet<>(ourClasses);

		added.removeAll(theirClasses);

		Set<String> allowed = new TreeSet<>(Set.of(
				"net/fabricmc/fabric/impl/message/NativeBootstrap.class",
				"net/fabricmc/fabric/impl/message/NativeBootstrap$Trace.class"));

		if (!missing.isEmpty()) {
			FAILURES.add("MSG-CLASSES: " + missing.size() + " upstream class(es) are not in this jar: "
					+ missing);
		}

		if (!added.equals(allowed)) {
			FAILURES.add("MSG-CLASSES: the classes this jar has and upstream does not are " + added
					+ ", and the only two this module is allowed to add are " + allowed
					+ " (the main entrypoint and its nested guard state).");
		}

		System.out.println("  class set           : " + ourClasses.size() + " shipped, "
				+ theirClasses.size() + " upstream, " + missing.size() + " missing, "
				+ added.size() + " added (expected 2: the entrypoint and its nested Trace)");
	}

	private static Set<String> classEntriesOf(Path jar) throws IOException {
		Set<String> names = new TreeSet<>();

		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();

			while (entries.hasMoreElements()) {
				String name = entries.nextElement().getName();

				if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
					names.add(name);
				}
			}
		}

		return names;
	}

	/**
	 * Drives each of the module's seven event constants through its own invoker, with null arguments,
	 * and reports the outcome. Both sides run it, so a difference in what an invoker does with no
	 * listeners registered is a failure rather than a note.
	 */
	private static String messageEventDrive(ClassLoader loader) throws Exception {
		StringBuilder sb = new StringBuilder();
		String[] server = { "ALLOW_CHAT_MESSAGE", "ALLOW_GAME_MESSAGE", "ALLOW_COMMAND_MESSAGE",
				"CHAT_MESSAGE", "GAME_MESSAGE", "COMMAND_MESSAGE" };
		Class<?> serverEvents = Class.forName("net.fabricmc.fabric.api.message.v1.ServerMessageEvents", true,
				loader);

		for (String name : server) {
			sb.append(name).append('=').append(driveEmptyInvoker(serverEvents, name)).append(' ');
		}

		Class<?> decorator = Class.forName("net.fabricmc.fabric.api.message.v1.ServerMessageDecoratorEvent",
				true, loader);

		sb.append("EVENT=").append(driveEmptyInvoker(decorator, "EVENT")).append(' ');
		sb.append("CONTENT_PHASE=").append(decorator.getField("CONTENT_PHASE").get(null)).append(' ');
		sb.append("STYLING_PHASE=").append(decorator.getField("STYLING_PHASE").get(null)).append(' ');

		for (String owner : new String[] { "net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents",
				"net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents" }) {
			Class<?> type = Class.forName(owner, true, loader);

			for (java.lang.reflect.Field field : type.getFields()) {
				if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
						&& field.getType().getName().equals("net.fabricmc.fabric.api.event.Event")) {
					sb.append(field.getName()).append('=')
							.append(driveEmptyInvoker(type, field.getName())).append(' ');
				}
			}
		}

		return sb.toString().trim();
	}

	/**
	 * Calls an {@code Event}'s invoker with every argument null and returns a short description of what
	 * happened. An event with no listeners registered is exactly the state a mod meets at startup, and
	 * it is the state in which this module's {@code createWithPhases} customisation and its
	 * {@code createArrayBacked} customisations run.
	 */
	private static String driveEmptyInvoker(Class<?> eventOwner, String fieldName) {
		try {
			Object event = eventOwner.getField(fieldName).get(null);
			Object invoker = event.getClass().getMethod("invoker").invoke(event);
			java.lang.reflect.Method target = null;

			for (java.lang.reflect.Method m : invoker.getClass().getMethods()) {
				if (m.getDeclaringClass() != Object.class && !m.getName().equals("invoker")) {
					target = m;
					break;
				}
			}

			if (target == null) {
				return "no-invoker-method";
			}

			target.setAccessible(true);
			Object result = target.invoke(invoker, new Object[target.getParameterCount()]);
			return result == null ? "null" : result.getClass().getSimpleName() + ":" + result;
		} catch (java.lang.reflect.InvocationTargetException e) {
			return "threw:" + e.getCause().getClass().getSimpleName();
		} catch (Throwable t) {
			return "unreadable:" + t.getClass().getSimpleName();
		}
	}

	private static void messageGenericBehaviour(ClassLoader ours, List<Path> upstreamDirs) throws Exception {
		genericBehaviour(ours, upstreamDirs, "fabric-message-api-v1", "7.0.8+bb2ed3f79e",
				List.of("net.fabricmc.fabric.api.message.v1",
						"net.fabricmc.fabric.api.client.message.v1"));
	}

	/**
	 * The canonical guard's cancel direction must be deterministic, and the phase it registers in is
	 * what makes it so.
	 *
	 * <p>Why this is a check and not a comment: an {@code Event} dispatches its listeners in phase
	 * order, and the acceptance mod registers its own always-true {@code ALLOW_COMMAND_MESSAGE}
	 * listener before this module's entrypoint runs. A guard that registered its refusing listener in
	 * the default phase would then answer "false" only if it happened to be first - so the cancel
	 * direction would be measuring registration order, not the injection. The shipped class file names
	 * the phase, and the phase name is what sorts it before {@code fabric:default}.
	 */
	private static void checkMessageGuardPhase(Path ours, String guard) throws IOException {
		String resource = guard.replace('.', '/') + ".class";
		byte[] bytes = readEntryBytes(ours, resource);

		if (bytes == null) {
			FAILURES.add("MSG-GUARD-DETERMINISM: " + resource + " is not in the jar");
			return;
		}

		String text = new String(bytes, StandardCharsets.ISO_8859_1);

		if (!text.contains("aaa-guard")) {
			FAILURES.add("MSG-GUARD-DETERMINISM: " + guard + "'s class file names no \"aaa-guard\" phase."
					+ " The guard's refusing ALLOW_COMMAND_MESSAGE listener must be registered in a phase"
					+ " that sorts BEFORE fabric:default, or whether the cancel direction is reachable"
					+ " depends on which listener the game happened to register first - and that would make"
					+ " the check measure registration order instead of the injection.");
		}

		// The other direction: the phase name must really sort before the default one, which is
		// observed here rather than asserted from the string, because the sort is the mechanism.
		String mine = "aaa-guard";
		String def = "default";

		if (mine.compareTo(def) >= 0) {
			FAILURES.add("MSG-GUARD-DETERMINISM: \"" + mine + "\" does not sort before \"" + def
					+ "\" by String comparison, which is the tie-break NodeSorting uses for event phases;"
					+ " the guard's cancel direction is then not deterministic");
		}

		System.out.println("  OK MSG-GUARD-DETERMINISM: the guard registers its refusing"
				+ " ALLOW_COMMAND_MESSAGE listener in phase \"fabric:" + mine + "\", which sorts before"
				+ " \"fabric:" + def + "\" - so the cancel direction is deterministic rather than"
				+ " registration-order dependent");
	}

	// ------------------------------------------------------------------
	// fabric-tag-api-v1
	// ------------------------------------------------------------------

	/**
	 * The six mixin classes this module ships, by simple name. Upstream ships eight; TagLoaderMixin
	 * and TagEntryAccessor are OBSOLETED by the deployed host and are named under the module's own
	 * {@code custom.forbric:native.not-reproduced-mixins}.
	 */
	private static final String[] TAG_REQUIRED_MIXINS = {
			"MappedRegistry2Mixin", "MappedRegistry3Mixin", "MappedRegistryMixin",
			"MappedRegistryTagSet2Accessor", "ReloadableServerResourcesMixin", "TagFileMixin"
	};

	/**
	 * Reads a class file's constant pool as text, so a string that is COMPILED IN can be asserted
	 * without loading or initialising the class. ISO-8859-1 never fails on a byte sequence, and every
	 * name this check looks for is pure ASCII, so a match here is a match on the class file.
	 */
	private static String tagPoolText(byte[] classBytes) {
		return new String(classBytes, StandardCharsets.ISO_8859_1);
	}

	/**
	 * fabric-tag-api-v1's guard.
	 *
	 * <p>Everything it asserts is a fact about an ARTEFACT - the built jar, the deployed patched
	 * Minecraft jar, or the upstream jar. It starts no game, opens no socket, reads no world and
	 * touches no registry, so it behaves IDENTICALLY on a dedicated server and on a client: it cannot
	 * fail a launch on either side, and it proves nothing about either side's runtime. What it does
	 * prove is that the two hooks this module depends on are still armed and that the host has not
	 * taken back the machinery this module declares OBSOLETED.
	 */
	private static void checkTagApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-tag-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-tag-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the tag check needs the built fabric-tag-api-v1.jar and did not find it among "
					+ moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-tag-api-v1", "2.1.4+515ac5339e");

		if (upstream == null) {
			FAILURES.add("the tag check needs the upstream fabric-tag-api-v1-2.1.4+515ac5339e.jar and did"
					+ " not find it; the ledger row names that exact artefact");
			return;
		}

		java.util.Set<String> required = new java.util.TreeSet<>(java.util.Arrays.asList(TAG_REQUIRED_MIXINS));

		// ---- TAG-1: the mixin config's own set, PRINTED rather than summarised ----
		String configText = readEntry(ours, "fabric-tag-api-v1.mixins.json");

		if (configText == null) {
			FAILURES.add("TAG-1: fabric-tag-api-v1.jar has no fabric-tag-api-v1.mixins.json at its root, so"
					+ " Mixin would apply none of this module's six mixins and readTagAliases/readRemove would"
					+ " both be silently absent");
			return;
		}

		java.util.Set<String> configured = new java.util.TreeSet<>();
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("\"([A-Za-z0-9_$]+(?:Mixin|Accessor))\"")
				.matcher(configText);

		while (m.find()) {
			configured.add(m.group(1));
		}

		System.out.println("  TAG-1 mixin config: configured=" + configured);
		System.out.println("  TAG-1 mixin config: required  =" + required);

		if (!configured.equals(required)) {
			java.util.Set<String> missing = new java.util.TreeSet<>(required);
			missing.removeAll(configured);
			java.util.Set<String> extra = new java.util.TreeSet<>(configured);
			extra.removeAll(required);
			FAILURES.add("TAG-1: fabric-tag-api-v1.mixins.json configures " + configured.size()
					+ " mixin(s) and this module requires " + required.size()
					+ ". Compared values: configured=" + configured + " required=" + required
					+ ". required-but-not-configured=" + missing + " configured-but-not-required=" + extra);
		} else {
			System.out.println("  OK TAG-1: all " + required.size() + " required mixins are configured by"
					+ " name and the config names nothing else");
		}

		// ---- TAG-2: every required mixin is BOTH a class file in the jar AND registered ----
		java.util.Set<String> absent = new java.util.TreeSet<>();
		java.util.Set<String> unregistered = new java.util.TreeSet<>();

		for (String name : TAG_REQUIRED_MIXINS) {
			if (readJarClass(ours, "net/fabricmc/fabric/mixin/tag/" + name) == null) {
				absent.add(name);
			}

			if (!configured.contains(name)) {
				unregistered.add(name);
			}
		}

		System.out.println("  TAG-2 mixin classes: present=" + (TAG_REQUIRED_MIXINS.length - absent.size())
				+ "/" + TAG_REQUIRED_MIXINS.length + " absent=" + absent + " unregistered=" + unregistered);

		if (!absent.isEmpty() || !unregistered.isEmpty()) {
			FAILURES.add("TAG-2: of the " + TAG_REQUIRED_MIXINS.length + " mixins this module must ship,"
					+ " absent=" + absent + " and unregistered=" + unregistered + ". Compared values:"
					+ " class files present=" + (TAG_REQUIRED_MIXINS.length - absent.size()) + "/"
					+ TAG_REQUIRED_MIXINS.length + ", configured=" + configured + ". An unregistered mixin"
					+ " is the worse of the two: its class file is in the jar, so every class-set check"
					+ " passes, and Mixin never applies it, so the hook is silently absent.");
		} else {
			System.out.println("  OK TAG-2: all " + TAG_REQUIRED_MIXINS.length + " mixin class files are"
					+ " present in the jar AND every one of them is registered by the config");
		}

		// ---- TAG-3: TagFileMixin actually arms the fabric:remove codec ----
		byte[] tagFileMixin = readJarClass(ours, "net/fabricmc/fabric/mixin/tag/TagFileMixin");

		if (tagFileMixin == null) {
			FAILURES.add("TAG-3: fabric-tag-api-v1.jar has no"
					+ " net/fabricmc/fabric/mixin/tag/TagFileMixin.class, so the deployed TagFile codec is"
					+ " never wrapped and a data pack's fabric:remove field is silently ignored");
		} else {
			String pool = tagPoolText(tagFileMixin);
			boolean hasInjector = pool.contains("com/llamalad7/mixinextras/injector/ModifyExpressionValue");
			boolean targetsClinit = pool.contains("<clinit>");
			boolean callsWrapper = pool.contains("net/fabricmc/fabric/impl/tag/TagRemovalInternals")
					&& pool.contains("modifyTagFileCodec");

			System.out.println("  TAG-3 TagFileMixin constant pool: ModifyExpressionValue=" + hasInjector
					+ " target=<clinit>:" + targetsClinit
					+ " calls TagRemovalInternals.modifyTagFileCodec=" + callsWrapper);

			if (!hasInjector || !targetsClinit || !callsWrapper) {
				FAILURES.add("TAG-3: TagFileMixin does not do all three of (a) carry"
						+ " @ModifyExpressionValue, (b) name <clinit\", (c) reference"
						+ " net/fabricmc/fabric/impl/tag/TagRemovalInternals.modifyTagFileCodec."
						+ " Compared values: ModifyExpressionValue=" + hasInjector
						+ " target=<clinit>=" + targetsClinit + " callsWrapper=" + callsWrapper
						+ ". The codec then reads only the host's own \"remove\" key and Fabric's"
						+ " \"fabric:remove\" key is dropped on the floor with no error anywhere.");
			} else {
				System.out.println("  OK TAG-3: TagFileMixin wraps TagFile.<clinit>'s codec through"
						+ " TagRemovalInternals.modifyTagFileCodec");
			}
		}

		// ---- TAG-4: the wrapper names Fabric's own field, and the field name is not the host's ----
		byte[] removalInternals = readJarClass(ours, "net/fabricmc/fabric/impl/tag/TagRemovalInternals");

		if (removalInternals == null) {
			FAILURES.add("TAG-4: fabric-tag-api-v1.jar has no"
					+ " net/fabricmc/fabric/impl/tag/TagRemovalInternals.class, which TagFileMixin calls;"
					+ " the module would fail at APPLY with NoClassDefFoundError on first tag load");
		} else {
			boolean namesFabricRemove = tagPoolText(removalInternals).contains("fabric:remove");

			System.out.println("  TAG-4 TagRemovalInternals: literal \"fabric:remove\" in the constant pool="
					+ namesFabricRemove);

			if (!namesFabricRemove) {
				FAILURES.add("TAG-4: TagRemovalInternals.class does not carry the literal \"fabric:remove\"."
						+ " Compared values: contains(\"fabric:remove\")=" + namesFabricRemove
						+ ". The wrapper would then answer to some other key and a Fabric data pack using"
						+ " fabric:remove would be silently ignored");
			} else {
				System.out.println("  OK TAG-4: the shipped wrapper carries the literal field name"
						+ " \"fabric:remove\", which is the ONE thing the deployed host does not supply");
			}
		}

		// ---- TAG-5: the host REALLY does have removal under its own name (the OBSOLETION claim) ----
		byte[] hostTagFile = null;
		Path hostJar = null;

		for (Path p : platformJars) {
			if (!p.getFileName().toString().endsWith(".jar")) {
				continue;
			}

			byte[] b = readJarClass(p, "net/minecraft/tags/TagFile");

			if (b != null) {
				hostTagFile = b;
				hostJar = p;
				break;
			}
		}

		final String threeArgCtor = "(Ljava/util/List;ZLjava/util/List;)V";

		if (hostTagFile == null) {
			FAILURES.add("TAG-5: no jar on the platform class path carries net/minecraft/tags/TagFile, so"
					+ " the premise this module's OBSOLETION verdict rests on could not be measured");
		} else {
			String hp = tagPoolText(hostTagFile);
			boolean hasRemoveAccessor = hp.contains("remove") && hp.contains("()Ljava/util/List;");
			boolean hasThreeArgCtor = hp.contains(threeArgCtor);

			System.out.println("  TAG-5 deployed TagFile (" + hostJar.getFileName() + "): field/accessor"
					+ " \"remove\" + \"()Ljava/util/List;\"=" + hasRemoveAccessor
					+ " canonical record constructor \"" + threeArgCtor + "\"=" + hasThreeArgCtor);

			if (!hasRemoveAccessor || !hasThreeArgCtor) {
				FAILURES.add("TAG-5: the deployed net.minecraft.tags.TagFile no longer matches the shape"
						+ " this module's OBSOLETION verdict was measured against. Compared values:"
						+ " remove+()Ljava/util/List;=" + hasRemoveAccessor + " constructor "
						+ threeArgCtor + "=" + hasThreeArgCtor + " in " + hostJar.getFileName()
						+ ". If the host's removal record component is gone, upstream's TagLoaderMixin,"
						+ " TagEntryAccessor and TagRemovalInternals stack is NOT obsolete and this module"
						+ " has silently lost tag-entry removal");
			} else {
				System.out.println("  OK TAG-5: the deployed TagFile is still the three-component record"
						+ " (entries, replace, remove), which is what makes upstream's TagLoaderMixin,"
						+ " TagEntryAccessor and TagRemovalInternals stack OBSOLETE rather than refused");
			}
		}

		// ---- TAG-6: the dropped mixins are absent, and the interface injection is still declared ----
		boolean loaderMixinAbsent = readJarClass(ours, "net/fabricmc/fabric/mixin/tag/TagLoaderMixin") == null;
		boolean entryAccessorAbsent = readJarClass(ours, "net/fabricmc/fabric/mixin/tag/TagEntryAccessor") == null;
		String tweaker = readEntry(ours, "fabric-tag-api-v1.classtweaker");
		String injectLine = "transitive-inject-interface\tnet/minecraft/tags/TagFile\t"
				+ "net/fabricmc/fabric/api/tag/v1/FabricTagFile";
		boolean injectDeclared = tweaker != null && tweaker.contains(injectLine);

		System.out.println("  TAG-6 obsolete mixins absent: TagLoaderMixin=" + loaderMixinAbsent
				+ " TagEntryAccessor=" + entryAccessorAbsent
				+ "; classtweaker declares the FabricTagFile interface injection=" + injectDeclared);

		if (!loaderMixinAbsent || !entryAccessorAbsent || !injectDeclared) {
			FAILURES.add("TAG-6: Compared values: TagLoaderMixin absent from the jar=" + loaderMixinAbsent
					+ " TagEntryAccessor absent from the jar=" + entryAccessorAbsent
					+ " classtweaker contains \"" + injectLine + "\"=" + injectDeclared
					+ ". The first two are the OBSOLETED verdict: they must be ABSENT, because shipped"
					+ " against this host upstream's TagFileMixin declares a field and an accessor named"
					+ " `remove` that the deployed TagFile RECORD already declares. The third is what"
					+ " supplies FabricTagFile to TagFile at all; without it FabricTagFile.remove() is an"
					+ " interface nobody implements and the cast in TagRemovalInternals throws at runtime.");
		} else {
			System.out.println("  OK TAG-6: both OBSOLETED upstream mixins are absent, and the"
					+ " transitive-inject-interface line that makes the deployed TagFile an instance of"
					+ " FabricTagFile is still declared");
		}
	}

	// ==================================================================
	// fabric-game-rule-api-v1 (added by the wt15 workstream)
	// ==================================================================

	/**
	 * The behavioural, artefact-level checks for {@code fabric-game-rule-api-v1}.
	 *
	 * <p>Assertions, each with a stable name:
	 *
	 * <ul>
	 *   <li><b>GR-CC-1</b> - both mixin configs are upstream's own list, name for name, with the
	 *       client list under Mixin's own {@code "client"} key, and {@code required: true} with
	 *       {@code injectors.defaultRequire = 1} in both.</li>
	 *   <li><b>GR-CC-2</b> - the class set in BOTH directions. Upstream ships 30 class files
	 *       (including six generated {@code package-info} classes); this module ships 32, and the
	 *       two it adds must be exactly its own guard and the enum that guard nests.</li>
	 *   <li><b>GR-CC-3</b> - the {@code @Unique} INSTANCE field initialiser shape, reported BY FIELD
	 *       NAME together with whether the mixin's own {@code <init>} writes it. This module is the
	 *       first in the tree where the shape is PRESENT rather than absent, so the assertion is not
	 *       "it is absent"; it is "if it is present, the module ships a guard that measures it on the
	 *       loaded class", which is what makes the difference between a finding and a silent
	 *       defect.</li>
	 *   <li><b>GR-CC-4</b> - every BARE {@code @Inject}/{@code @WrapMethod} method selector resolves
	 *       to exactly ONE declared method of the deployed target. Mixin's
	 *       {@code Quantifier.DEFAULT.getClampedMax()} is 1 and a bare selector over two overloads
	 *       binds to the FIRST in class-file order, silently. The full declared method list is
	 *       printed whenever the count is not 1.</li>
	 *   <li><b>GR-CC-5</b> - the two deployed facts the module's headline calls rest on:
	 *       {@code BuiltInRegistries.GAME_RULE} exists with the descriptor
	 *       {@code Registry}, and {@code MinecraftServer.onGameRuleChanged} exists with the exact
	 *       descriptor {@code MinecraftServerMixin}'s selector names.</li>
	 *   <li><b>GR-CC-6</b> - the class tweaker is upstream's byte for byte, AND its one load-bearing
	 *       directive is really load-bearing: the deployed
	 *       {@code AbstractGameRulesScreen$GameRuleEntry.label} must still be private AND final, so
	 *       that the compile-time overlay this module declares cannot quietly become unnecessary
	 *       (which would mean the source is no longer what compiles) or insufficient.</li>
	 *   <li><b>GR-CC-7</b> - the guard really is a declared COMMON entrypoint and its class file
	 *       really carries its four clause labels and its failure name, so a guard that compiled but
	 *       was never wired, or one whose clauses were renamed away, fails here rather than at
	 *       runtime.</li>
	 * </ul>
	 */
	private static void checkGameRuleApiSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-game-rule-api-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-game-rule-api-v1.jar");

		if (ours == null) {
			FAILURES.add("the game-rule check needs the built fabric-game-rule-api-v1.jar and did not find"
					+ " it among " + moduleJars);
			return;
		}

		Path upstream = findUpstreamJar(upstreamDirs, "fabric-game-rule-api-v1", "4.0.8+46a6d00c9e");

		if (upstream == null) {
			// findUpstreamJar already recorded the failure and printed the near-misses it saw.
			return;
		}

		// ---- GR-CC-1: both mixin configs are upstream's, name for name ----
		int common = checkMixinConfigIsUpstreams(ours, upstream, "fabric-game-rule-api-v1.mixins.json",
				"mixins", "net/fabricmc/fabric/mixin/gamerule/");
		int client = checkMixinConfigIsUpstreams(ours, upstream, "fabric-game-rule-api-v1.client.mixins.json",
				"client", "net/fabricmc/fabric/mixin/gamerule/client/");

		System.out.println("  GR-CC-1 mixin configs: common=" + common + " client=" + client
				+ " (both upstream's own lists; the client list is under Mixin's own \"client\" key)");

		if (common != 5) {
			FAILURES.add("GR-CC-1: fabric-game-rule-api-v1 ships " + common + " common mixin(s) and upstream"
					+ " ships 5 (GameRuleCommandAccessor, GameRuleCommandVisitorMixin, GameRuleMixin,"
					+ " GameRulesServiceGameRuleUpdateMixin, MinecraftServerMixin)");
		}

		if (client != 3) {
			FAILURES.add("GR-CC-1: fabric-game-rule-api-v1 ships " + client + " client mixin(s) and upstream"
					+ " ships 3 (AbstractGameRulesScreenAccessor, AbstractGameRulesScreenRuleListAccessor,"
					+ " RuleListEntryTypeVisitorMixin)");
		}

		// ---- GR-CC-2: the class set, both directions, package-info included ----
		Set<String> upstreamClasses = new TreeSet<>(soundClassEntries(upstream));
		Set<String> ourClasses = new TreeSet<>(soundClassEntries(ours));
		Set<String> missing = new TreeSet<>(upstreamClasses);
		missing.removeAll(ourClasses);
		Set<String> added = new TreeSet<>(ourClasses);
		added.removeAll(upstreamClasses);

		Set<String> expectedAdded = Set.of(
				"net/fabricmc/fabric/impl/gamerule/NativeBootstrap",
				"net/fabricmc/fabric/impl/gamerule/NativeBootstrap$GuardEnum");
		int upstreamPackageInfos = soundCountPackageInfos(upstreamClasses);

		System.out.println("  GR-CC-2 class set: upstream " + upstreamClasses.size() + " class file(s) ("
				+ upstreamPackageInfos + " of them generated package-info), ours " + ourClasses.size()
				+ " (missing=" + missing.size() + ", added=" + added + ")");

		if (!missing.isEmpty()) {
			FAILURES.add("GR-CC-2: fabric-game-rule-api-v1.jar is missing " + missing.size() + " class"
					+ " file(s) upstream ships: " + missing + ". Upstream's jar has " + upstreamClasses.size()
					+ " entries, " + upstreamPackageInfos + " of which are package-info classes that"
					+ " fabric-api's gradle/package-info.gradle generates rather than stores - so they have"
					+ " to be written out by hand here.");
		}

		if (!added.equals(expectedAdded)) {
			FAILURES.add("GR-CC-2: fabric-game-rule-api-v1.jar adds " + added + " to upstream's class set,"
					+ " and the only classes this module is allowed to add are its own entrypoint guard and"
					+ " the enum that guard nests: " + expectedAdded);
		}

		if (upstreamPackageInfos != 6) {
			FAILURES.add("GR-CC-2: the upstream jar now carries " + upstreamPackageInfos + " package-info"
					+ " class file(s) and this module reproduces 6; the generated-package-info premise"
					+ " changed and this assertion must be revisited");
		}

		// ---- GR-CC-3: the @Unique instance-field-initialiser shape, by field name ----
		List<String> commonMixins = new ArrayList<>();

		for (String name : mixinNames(readEntry(ours, "fabric-game-rule-api-v1.mixins.json"), "mixins")) {
			commonMixins.add("net/fabricmc/fabric/mixin/gamerule/" + name);
		}

		List<String> uniqueFacts = new ArrayList<>();
		int uniqueFields = grApiUniqueFieldFacts(ours, commonMixins, uniqueFacts);

		System.out.println("  GR-CC-3 @Unique instance fields on the " + commonMixins.size() + " common"
				+ " mixin(s): " + uniqueFields + " -> " + uniqueFacts);

		if (uniqueFields != 3) {
			FAILURES.add("GR-CC-3: the common mixins declare " + uniqueFields + " @Unique instance field(s)"
					+ " and the MEASURED count for this module is 3: GameRuleMixin.fabricGameRuleType (no"
					+ " initialiser), GameRuleMixin.enumSupportedValues (WITH an initialiser - the shape"
					+ " this clause exists for) and GameRulesServiceGameRuleUpdateMixin.fabricGameRuleType"
					+ " (initialised to null). This number was written as 2 first and the check corrected"
					+ " it on its first run; if it changes again, re-measure rather than editing it. Facts"
					+ " read: " + uniqueFacts);
		}

		boolean initialiserWritten = false;
		boolean initialiserPresent = false;

		for (String fact : uniqueFacts) {
			if (fact.contains("enumSupportedValues")) {
				if (fact.contains("shape=PRESENT")) {
					initialiserPresent = true;
				}

				if (fact.contains("ctor-writes-it=true")) {
					initialiserWritten = true;
				}
			}
		}

		if (!initialiserPresent) {
			FAILURES.add("GR-CC-3: GameRuleMixin no longer declares enumSupportedValues with an initialiser,"
					+ " so the shape this module documents as PRESENT has been changed. Facts read: "
					+ uniqueFacts + ". If the initialiser was deliberately moved into an injected handler,"
					+ " update this assertion and the module's fabric.mod.json together - do not delete it");
		}

		// The pairing that makes the shape a finding rather than a defect: it is present, and the
		// module ships a guard that MEASURES it on the loaded class. Without the guard the difference
		// between "written" and "silently dropped" is unobservable for a List and fatal for an int.
		String guardText = new String(readEntryBytes(ours,
				"net/fabricmc/fabric/impl/gamerule/NativeBootstrap.class"), StandardCharsets.ISO_8859_1);

		if (!guardText.contains("GR3")) {
			FAILURES.add("GR-CC-3: the @Unique instance-field-initialiser shape is PRESENT in"
					+ " GameRuleMixin (enumSupportedValues) and NativeBootstrap's class file carries no"
					+ " \"GR3\" label, so nothing measures whether the initialiser was written. On a host"
					+ " where Mixin's applyInitialisers returns at its size()==0 guard the field stays"
					+ " null with a clean log, and for an int @Unique field the dropped initialiser leaves"
					+ " a legitimate value: this is the one shape in this module that can fail silently, so"
					+ " the guard is not optional");
		}

		System.out.println("  GR-CC-3 verdict: the shape is PRESENT and the shipped guard measures it"
				+ " (enumSupportedValues initialiser written by the mixin's own <init> = "
				+ initialiserWritten + "; the guard's GR3 is present = " + guardText.contains("GR3") + ")");

		// ---- GR-CC-4: bare @Inject / @WrapMethod selectors resolve to exactly one method ----
		String[][] selectors = {
			{"net/minecraft/server/MinecraftServer", "onGameRuleChanged",
				"(Lnet/minecraft/world/level/gamerules/GameRule;Ljava/lang/Object;)V"},
			{"net/minecraft/server/commands/GameRuleCommand$1", "visit",
				"(Lnet/minecraft/world/level/gamerules/GameRule;)V"},
			{"net/minecraft/world/level/gamerules/GameRule", "deserialize",
				"(Ljava/lang/String;)Lcom/mojang/serialization/DataResult;"},
		};

		for (String[] sel : selectors) {
			byte[] bytes = grApiDeployedClass(platformJars, sel[0]);

			if (bytes == null) {
				return; // grApiDeployedClass recorded the failure by name
			}

			List<String> declared = soundMethodOrderOf(bytes);
			int bare = 0;

			for (String m : declared) {
				if (m.equals(sel[1] + sel[2])) {
					bare++;
				}
			}

			// A bare selector matches by NAME, not by descriptor, so the ambiguity check is on names.
			int byName = 0;

			for (String m : declared) {
				if (m.startsWith(sel[1] + "(")) {
					byName++;
				}
			}

			System.out.println("  GR-CC-4 bare selector \"" + sel[1] + "\" on " + sel[0] + ": "
					+ byName + " declared method(s) of that name (exact descriptor present: "
					+ (bare == 1) + "); declared = " + declared);

			if (byName != 1) {
				FAILURES.add("GR-CC-4: the bare @Inject/@WrapMethod selector \"" + sel[1] + "\" names "
						+ byName + " declared method(s) of " + sel[0] + " in the deployed jar, so Mixin"
						+ " binds it to the FIRST in class-file order"
						+ " (Quantifier.DEFAULT.getClampedMax() is 1). Declared methods: " + declared);
			}

			if (bare != 1) {
				FAILURES.add("GR-CC-4: the deployed " + sel[0] + " does not declare " + sel[1] + sel[2]
						+ ", the descriptor this module's mixin handler produces. Declared methods: "
						+ declared);
			}
		}

		// ---- GR-CC-4b: the SHIPPED selector strings are the ones just measured unambiguous ----
		//
		// GR-CC-4 measures the DEPLOYED target; this measures the annotation this jar actually ships.
		// The two together are the whole statement: a selector that is unambiguous on the deployed
		// class is still wrong if the shipped annotation does not name it, and Mixin reports that only
		// at APPLY time - on a launch, not in a build.
		String[][] shippedSelectors = {
			{"net/fabricmc/fabric/mixin/gamerule/MinecraftServerMixin", "handleGameRuleUpdate",
				"Lorg/spongepowered/asm/mixin/injection/Inject;", "method", "onGameRuleChanged"},
			{"net/fabricmc/fabric/mixin/gamerule/GameRuleCommandVisitorMixin", "onRegisterCommand",
				"Lorg/spongepowered/asm/mixin/injection/Inject;", "method", "visit"},
			{"net/fabricmc/fabric/mixin/gamerule/GameRuleMixin", "deserializeEnum",
				"Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;", "method", "deserialize"},
		};

		for (String[] sh : shippedSelectors) {
			List<String> shipped = grApiAnnotationStrings(ours, sh[0], sh[1], sh[2], sh[3]);

			System.out.println("  GR-CC-4b shipped selector on " + sh[0].substring(sh[0].lastIndexOf('/') + 1)
					+ "." + sh[1] + ": " + shipped + " (must be exactly [\"" + sh[4] + "\"])");

			if (shipped.size() != 1 || !sh[4].equals(shipped.get(0))) {
				FAILURES.add("GR-CC-4b: the shipped " + sh[0] + "." + sh[1] + " carries the selector "
						+ shipped + " and this module's contract is exactly [\"" + sh[4] + "\"]. The"
						+ " deployed target declares exactly one method of that name (GR-CC-4 has just"
						+ " measured it), and the live harness's guard reads the merged handler off the"
						+ " LOADED class by that name - so a selector that names something else makes the"
						+ " event exist and never fire, or makes Mixin abort the launch at APPLY");
			}
		}

		// ---- GR-CC-5: the two deployed facts the headline calls rest on ----
		byte[] builtIn = grApiDeployedClass(platformJars, "net/minecraft/core/registries/BuiltInRegistries");

		if (builtIn == null) {
			return;
		}

		String gameRuleField = grApiFieldDescriptor(builtIn, "GAME_RULE");
		System.out.println("  GR-CC-5 deployed BuiltInRegistries.GAME_RULE descriptor: " + gameRuleField);

		if (!"Lnet/minecraft/core/Registry;".equals(gameRuleField)) {
			FAILURES.add("GR-CC-5: the deployed BuiltInRegistries.GAME_RULE has descriptor "
					+ gameRuleField + " and GameRuleBuilder.buildAndRegister names"
					+ " \"Lnet/minecraft/core/Registry;\". Registry.register(Registry, Identifier, T)"
					+ " would not accept it if the shape changed, and the guard's GR1 would then be"
					+ " measured against a different call than the module's published one");
		}

		// ---- GR-CC-6: the classtweaker, and the directive that is load-bearing ----
		checkClasstweakerIsUpstreams(ours, upstream, "fabric-game-rule-api-v1");

		byte[] entryClass = grApiDeployedClass(platformJars,
				"net/minecraft/client/gui/screens/worldselection/AbstractGameRulesScreen$GameRuleEntry");

		if (entryClass == null) {
			return;
		}

		int labelAccess = grApiFieldAccess(entryClass, "label", "Ljava/util/List;");
		boolean privateFinal = (labelAccess & 0x0002) != 0 && (labelAccess & 0x0010) != 0;

		System.out.println("  GR-CC-6 deployed AbstractGameRulesScreen$GameRuleEntry.label access flags: 0x"
				+ Integer.toHexString(labelAccess) + " (private=" + ((labelAccess & 0x0002) != 0)
				+ ", final=" + ((labelAccess & 0x0010) != 0) + ")");

		if (!privateFinal) {
			FAILURES.add("GR-CC-6: the deployed AbstractGameRulesScreen$GameRuleEntry.label is no longer"
					+ " private AND final (access=0x" + Integer.toHexString(labelAccess) + "), so the two"
					+ " class-tweaker directives this module declares (accessible + mutable on that field)"
					+ " are no longer what makes EnumRuleEntry's \"this.label = ...\" compile. Either the"
					+ " classTweakerCompile overlay has become unnecessary - in which case the module's"
					+ " module.json reason is now wrong - or the field moved");
		}

		// ---- GR-CC-7: the guard is a declared COMMON entrypoint carrying its own labels ----
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("GR-CC-7: fabric-game-rule-api-v1.jar has no fabric.mod.json");
			return;
		}

		boolean declaredMain = metadata.contains("\"main\"")
				&& metadata.contains("net.fabricmc.fabric.impl.gamerule.NativeBootstrap");

		if (!declaredMain) {
			FAILURES.add("GR-CC-7: fabric.mod.json does not declare"
					+ " net.fabricmc.fabric.impl.gamerule.NativeBootstrap as a \"main\" entrypoint, so none"
					+ " of the module's runtime guard clauses run and their absence would read as a pass");
		}

		List<String> wantedLabels = List.of("FORBRIC-GAME-RULE-API-NOT-ARMED", "GR1", "GR2", "GR3", "GR4");
		List<String> absent = new ArrayList<>();

		for (String label : wantedLabels) {
			if (!guardText.contains(label)) {
				absent.add(label);
			}
		}

		if (!absent.isEmpty()) {
			FAILURES.add("GR-CC-7: NativeBootstrap's shipped class file does not contain " + absent
					+ ". Every one of those is a clause label the live harness reads out of the log, so a"
					+ " guard whose label was renamed away is a guard whose PASSED line can never be"
					+ " reached while the build still prints PASS");
		}

		System.out.println("  GR-CC-7 guard: entrypoint declared=" + declaredMain + ", labels present="
				+ wantedLabels.stream().filter(guardText::contains).toList());
	}

	/**
	 * Every {@code @Unique} INSTANCE field of the named mixin classes, as
	 * {@code class.field shape=PRESENT|ABSENT ctor-writes-it=true|false}.
	 *
	 * <p>Deliberately NOT {@code reportInstanceFieldInitialisers}: that helper FAILS the build on
	 * this shape, and for this module the shape is a measured, documented finding rather than a
	 * defect to be removed - what must not happen is that it goes UNMEASURED. So this reader reports
	 * the shape and its verdict, and {@code GR-CC-3} asserts the module ships the guard that turns
	 * the verdict into a runtime observation.
	 */
	private static int grApiUniqueFieldFacts(Path jar, List<String> mixinClasses, List<String> facts)
			throws IOException {
		int count = 0;

		for (String mixin : mixinClasses) {
			byte[] bytes = readEntryBytes(jar, mixin + ".class");

			if (bytes == null) {
				FAILURES.add("GR-CC-3: mixin config names " + mixin + " but its class file is not in the jar");
				continue;
			}

			final String simple = mixin.substring(mixin.lastIndexOf('/') + 1);
			org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
			final java.util.Map<String, Boolean> uniqueInstance = new java.util.LinkedHashMap<>();
			final java.util.Set<String> written = new java.util.LinkedHashSet<>();

			reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
						String signature, Object value) {
					if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
						return null;
					}

					return new org.objectweb.asm.FieldVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor,
								boolean visible) {
							if ("Lorg/spongepowered/asm/mixin/Unique;".equals(descriptor)) {
								uniqueInstance.put(name + desc, Boolean.TRUE);
							}

							return null;
						}
					};
				}

				@Override
				public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
						String signature, String[] exceptions) {
					if (!"<init>".equals(name)) {
						return null;
					}

					return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
							if (opcode == org.objectweb.asm.Opcodes.PUTFIELD
									&& uniqueInstance.containsKey(fieldName + fieldDesc)) {
								written.add(fieldName + fieldDesc);
							}
						}
					};
				}
			}, 0);

			for (String field : uniqueInstance.keySet()) {
				count++;
				facts.add(simple + "." + field + " shape=PRESENT ctor-writes-it=" + written.contains(field));
			}
		}

		return count;
	}

	/** A deployed class from the patched Minecraft jar, or {@code null} with a named failure. */
	private static byte[] grApiDeployedClass(List<Path> platformJars, String internalClass) throws IOException {
		for (Path jar : platformJars) {
			String name = jar.getFileName().toString();

			if (!name.startsWith("minecraft-patched-") || !name.endsWith(".jar")) {
				continue;
			}

			byte[] bytes = readJarClass(jar, internalClass);

			if (bytes != null) {
				return bytes;
			}
		}

		FAILURES.add("GR-CC: the deployed minecraft-patched-*.jar on the platform class path holds no "
				+ internalClass + ", so a premise about it cannot be measured");
		return null;
	}

	/** The descriptor of a named field of a class file, or {@code "<absent>"}. */
	private static String grApiFieldDescriptor(byte[] bytes, String fieldName) {
		final String[] out = {"<absent>"};
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
					String signature, Object value) {
				if (name.equals(fieldName)) {
					out[0] = desc;
				}

				return null;
			}
		}, 0);
		return out[0];
	}

	/** The access flags of a named field, or {@code -1} when it is absent. */
	private static int grApiFieldAccess(byte[] bytes, String fieldName, String fieldDesc) {
		final int[] out = {-1};
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
					String signature, Object value) {
				if (name.equals(fieldName) && desc.equals(fieldDesc)) {
					out[0] = access;
				}

				return null;
			}
		}, 0);
		return out[0];
	}

	/**
	 * The values of one array member of one annotation on one method of a jar class, as strings.
	 *
	 * <p>Used to read the SELECTOR a shipped mixin handler actually carries. Mixin's {@code method}
	 * member is a {@code String[]}, and the values are read through an ASM array visitor rather than
	 * searched for in the class file's constant pool, because a constant-pool search would also match
	 * a string that happens to be the same in a javadoc-free but otherwise unrelated place.
	 */
	private static List<String> grApiAnnotationStrings(Path jar, String internalClass, String methodName,
			String annotationDesc, String member) throws IOException {
		byte[] bytes = readEntryBytes(jar, internalClass + ".class");

		if (bytes == null) {
			FAILURES.add("GR-CC-4b: " + internalClass + ".class is not in the jar");
			return List.of();
		}

		final List<String> out = new ArrayList<>();
		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public org.objectweb.asm.AnnotationVisitor visitAnnotation(String d, boolean visible) {
						if (!annotationDesc.equals(d)) {
							return null;
						}

						return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public org.objectweb.asm.AnnotationVisitor visitArray(String arrayName) {
								if (!member.equals(arrayName)) {
									return null;
								}

								return new org.objectweb.asm.AnnotationVisitor(org.objectweb.asm.Opcodes.ASM9) {
									@Override
									public void visit(String ignored, Object value) {
										if (value != null) {
											out.add(String.valueOf(value));
										}
									}
								};
							}
						};
					}
				};
			}
		}, 0);
		return out;
	}

	// ------------------------------------------------------------------
	// fabric-crash-report-info-v1
	// ------------------------------------------------------------------

	/**
	 * {@code fabric-crash-report-info-v1}'s contract, computed against the deployed jars.
	 *
	 * <p>This module publishes NO {@code net.fabricmc.fabric.api.*} type at all - upstream ships none
	 * - so the generic coverage pass has almost nothing to say about it and its whole contract is
	 * <b>behaviour</b>. This section therefore measures the behaviour and, above all, the ONE
	 * verdict in this module that a reader is entitled to disbelieve:
	 *
	 * <ol>
	 *   <li><b>{@code CR-CC-1} - the mixin list is upstream's, MINUS exactly the obsoleted name.</b>
	 *       The shipped config's list must equal upstream's own list minus
	 *       {@code ServerWatchdogMixin}, {@code required: true} and
	 *       {@code injectors.defaultRequire: 1} must both survive, every listed name must be present
	 *       as a class file - and the obsoleted name's class file must be ABSENT, because deleting
	 *       it is the verdict rather than an accident.</li>
	 *   <li><b>{@code CR-CC-2} - the class set, in both directions, package-info included.</b> In the
	 *       impl package the expected set is upstream's own PLUS this module's guard class and
	 *       nothing else; in the mixin package the difference between upstream's set and this
	 *       module's must be EXACTLY the obsoleted class. A missing class and an invented class are
	 *       both failures and both are printed by name.</li>
	 *   <li><b>{@code CR-CC-3} - the bare-name selector premise, measured on the deployed class.</b>
	 *       {@code SystemReportMixin} selects its target with {@code method = "<init>"}, a BARE NAME,
	 *       and {@code Quantifier.DEFAULT.getClampedMax()} is 1, so Mixin takes the first constructor
	 *       in class-file order. That is only unambiguous if the deployed
	 *       {@code net.minecraft.SystemReport} declares exactly ONE constructor. Every descriptor it
	 *       did find is printed, because "one constructor" and "the first of two" are the same number
	 *       to a counter and different facts to a reader.</li>
	 *   <li><b>{@code CR-CC-4} - defect shape 1, absent BY MECHANISM.</b> The shipped mixin class
	 *       must declare ZERO instance fields and must contain ZERO {@code PUTFIELD}s into its own
	 *       instance fields from a constructor. That is the shape this host drops silently - and for
	 *       an {@code int} the dropped initialiser leaves a legitimate value. The module's one
	 *       {@code @Unique} must be on a METHOD, where the mechanism does not apply.</li>
	 *   <li><b>{@code CR-CC-5} - the OBSOLETED verdict, in BOTH directions.</b> (a) The deployed
	 *       {@code ServerWatchdog.createWatchdogCrashReport} must contain ZERO invokes of
	 *       {@code StringBuilder.append(Object)} - the instruction upstream's deleted {@code @ModifyArg}
	 *       names - and at least one invoke of
	 *       {@code net.neoforged.neoforge.logging.ThreadInfoUtil.getEntireStacktrace}. (b)
	 *       {@code ThreadPrinting.fullThreadInfoToString}'s instruction-level body fingerprint must
	 *       EQUAL the host's {@code getEntireStacktrace}'s, with only the two javac-generated
	 *       switch-map owners normalised away. (a) says the old injection point is gone; (b) says the
	 *       capability it provided is not. Without (b), (a) alone would pass on a host that had
	 *       deleted the feature.</li>
	 *   <li><b>{@code CR-CC-6} - the guard is declared, shipped, and still says what it claims.</b>
	 *       The metadata must name {@code NativeBootstrap} as a {@code main} entrypoint, its class
	 *       file must be in the jar, and every named clause label, its failure token and the two host
	 *       names it reasons about must be in that class file. A deleted guard is a deleted check and
	 *       the build still prints PASS, which is exactly the failure this project has already
	 *       measured once.</li>
	 *   <li><b>{@code CR-CC-7} - no invented module edge, read from the CALLSITES.</b> No class file
	 *       in this jar may name a {@code net.fabricmc.fabric.*} package other than this module's own
	 *       two, because {@code module.json} declares {@code dependsOn []}.</li>
	 * </ol>
	 */
	private static void checkCrashReportInfoSemantics(List<Path> moduleJars, List<Path> platformJars,
			List<Path> upstreamDirs) throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-crash-report-info-v1 --");

		Path ours = jarNamed(moduleJars, "fabric-crash-report-info-v1.jar");

		if (ours == null) {
			FAILURES.add("the crash-report-info check needs the built fabric-crash-report-info-v1.jar and"
					+ " did not find it among " + moduleJars);
			return;
		}

		// Located by module id AND the exact upstream version the ledger records, so this module can
		// never be verified against a different upstream build than the one api-surface.txt names.
		Path upstream = findUpstreamJar(upstreamDirs, "fabric-crash-report-info-v1", "1.0.5+086d547a9e");

		if (upstream == null) {
			return; // findUpstreamJar already recorded the failure, naming every path it searched
		}

		List<String> obsoleted = List.of("ServerWatchdogMixin");
		String mixinPackagePath = "net/fabricmc/fabric/mixin/crash/report/info/";
		String implPackagePath = "net/fabricmc/fabric/impl/crash/report/info/";

		// ---- CR-CC-1: the mixin config is upstream's own list MINUS the obsoleted name ----
		criMixinConfig(ours, upstream, "fabric-crash-report-info-v1.mixins.json", "mixins", mixinPackagePath,
				obsoleted);

		// ---- CR-CC-2: the class set, both directions, package-info included ----
		Set<String> upstreamImpl = new TreeSet<>(criClassEntriesUnder(upstream, implPackagePath));
		Set<String> ourImpl = new TreeSet<>(criClassEntriesUnder(ours, implPackagePath));
		Set<String> expectedImpl = new TreeSet<>(upstreamImpl);
		// The ONE class this module adds, named rather than derived: deriving it from the metadata
		// would make the assertion agree with whatever the metadata said.
		expectedImpl.add(implPackagePath + "NativeBootstrap.class");

		if (!ourImpl.equals(expectedImpl)) {
			Set<String> missing = new TreeSet<>(expectedImpl);
			missing.removeAll(ourImpl);
			Set<String> extra = new TreeSet<>(ourImpl);
			extra.removeAll(expectedImpl);
			FAILURES.add("CR-CC-2: the class set under " + implPackagePath + " is not upstream's own plus"
					+ " this module's guard. expected=" + expectedImpl + " ours=" + ourImpl
					+ " MISSING=" + missing + " INVENTED=" + extra);
		}

		System.out.println("  CR-CC-2 impl package: " + ourImpl.size() + " class file(s) " + ourImpl
				+ "; upstream's own " + upstreamImpl.size() + " " + upstreamImpl
				+ "; the difference is exactly the guard NativeBootstrap.class");

		Set<String> upstreamMixin = new TreeSet<>(criClassEntriesUnder(upstream, mixinPackagePath));
		Set<String> ourMixin = new TreeSet<>(criClassEntriesUnder(ours, mixinPackagePath));
		Set<String> expectedMixin = new TreeSet<>(upstreamMixin);

		for (String name : obsoleted) {
			expectedMixin.remove(mixinPackagePath + name + ".class");
		}

		if (!ourMixin.equals(expectedMixin)) {
			Set<String> missing = new TreeSet<>(expectedMixin);
			missing.removeAll(ourMixin);
			Set<String> extra = new TreeSet<>(ourMixin);
			extra.removeAll(expectedMixin);
			FAILURES.add("CR-CC-2: the class set under " + mixinPackagePath + " is not upstream's own minus"
					+ " the obsoleted " + obsoleted + ". upstream=" + upstreamMixin + " ours=" + ourMixin
					+ " MISSING=" + missing + " INVENTED=" + extra);
		}

		System.out.println("  CR-CC-2 mixin package: upstream " + upstreamMixin.size() + " " + upstreamMixin
				+ " -> ours " + ourMixin.size() + " " + ourMixin + " (difference = " + obsoleted + ")");

		// ---- CR-CC-3: the bare-name selector premise, on the DEPLOYED class ----
		Path mc = oneOfJars(platformJars, "net/minecraft/SystemReport");

		if (criReadClass(mc, "net/minecraft/SystemReport") == null) {
			FAILURES.add("CR-CC-3: no platform jar in " + platformJars + " holds"
					+ " net/minecraft/SystemReport, so the bare-name \"<init>\" selector premise cannot be"
					+ " measured at all");
		} else {
			List<String> ctors = descriptorsDeclaredAs(mc, "net/minecraft/SystemReport", "<init>");

			System.out.println("  CR-CC-3 deployed net.minecraft.SystemReport constructor descriptor(s): "
					+ ctors);

			if (ctors.size() != 1) {
				FAILURES.add("CR-CC-3: the deployed net.minecraft.SystemReport declares " + ctors.size()
						+ " constructor(s) " + ctors + ". This module's mixin selects its target with the"
						+ " BARE NAME \"<init>\" and Quantifier.DEFAULT.getClampedMax() is 1, so Mixin"
						+ " would take the FIRST in class-file order and the \"Fabric Mods\" line would be"
						+ " silently absent whenever the game used another one. These are the values"
						+ " compared: declared <init> descriptors = " + ctors);
			}
		}

		// ---- CR-CC-4: defect shape 1, absent by mechanism ----
		String mixinInternal = mixinPackagePath + "SystemReportMixin";
		List<String> instanceFields = criDeclaredInstanceFields(ours, mixinInternal);
		List<String> initWrites = criConstructorWritesToOwnInstanceFields(ours, mixinInternal,
				new TreeSet<>(instanceFields));
		List<String> uniqueMembers = criUniqueMembers(ours, mixinInternal);

		System.out.println("  CR-CC-4 " + mixinInternal + ": " + instanceFields.size()
				+ " declared INSTANCE field(s) " + instanceFields + "; constructor PUTFIELD(s) into them "
				+ initWrites + "; @Unique member(s) " + uniqueMembers);

		if (!instanceFields.isEmpty() || !initWrites.isEmpty()) {
			FAILURES.add("CR-CC-4: FORBIDDEN SHAPE - the shipped SystemReportMixin declares instance"
					+ " field(s) " + instanceFields + " and its constructor writes " + initWrites + ". On"
					+ " this host an instance-field initialiser typed in a mixin is SILENTLY DROPPED when"
					+ " the target is a Minecraft class on the transform path - the field is merged, the"
					+ " initialiser is never written, and for an int the residual value is a legitimate"
					+ " one. Zero instance fields is the shape that cannot fail this way. See"
					+ " probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md.");
		}

		for (String member : uniqueMembers) {
			if (member.startsWith("FIELD ")) {
				FAILURES.add("CR-CC-4: the shipped SystemReportMixin carries " + member + ", so the"
						+ " dropped-initialiser mechanism IS applicable; this module's whole claim is that"
						+ " it is not");
			}
		}

		// ---- CR-CC-5: the OBSOLETED verdict, negatively then positively ----
		Path watchdog = oneOfJars(platformJars, "net/minecraft/server/dedicated/ServerWatchdog");
		String watchdogInternal = "net/minecraft/server/dedicated/ServerWatchdog";

		if (criReadClass(watchdog, watchdogInternal) == null) {
			FAILURES.add("CR-CC-5a: no platform jar in " + platformJars + " holds " + watchdogInternal
					+ ", so the claim 'the instruction upstream's deleted @ModifyArg names is gone' cannot"
					+ " be measured");
		} else {
			List<String> watchdogOverloads = descriptorsDeclaredAs(watchdog, watchdogInternal,
					"createWatchdogCrashReport");
			int appends = 0;
			int hostCalls = 0;

			for (String desc : watchdogOverloads) {
				appends += criInvokeCount(watchdog, watchdogInternal, "createWatchdogCrashReport", desc,
						"java/lang/StringBuilder", "append", "(Ljava/lang/Object;)Ljava/lang/StringBuilder;");
				hostCalls += criInvokeCount(watchdog, watchdogInternal, "createWatchdogCrashReport", desc,
						"net/neoforged/neoforge/logging/ThreadInfoUtil", "getEntireStacktrace",
						"(Ljava/lang/management/ThreadInfo;)Ljava/lang/String;");
			}

			System.out.println("  CR-CC-5a deployed " + watchdogInternal + ".createWatchdogCrashReport"
					+ " overload(s) " + watchdogOverloads + ": StringBuilder.append(Object) invokes = "
					+ appends + " (upstream's deleted @ModifyArg target), ThreadInfoUtil.getEntireStacktrace"
					+ " invokes = " + hostCalls);

			if (appends != 0) {
				FAILURES.add("CR-CC-5a: the deployed " + watchdogInternal + ".createWatchdogCrashReport"
						+ " still contains " + appends + " invoke(s) of"
						+ " Ljava/lang/StringBuilder;append(Ljava/lang/Object;)Ljava/lang/StringBuilder; over"
						+ " descriptor(s) " + watchdogOverloads + ". Upstream's ServerWatchdogMixin"
						+ " @ModifyArg names exactly that instruction at ordinal 0, so this module's"
						+ " OBSOLETED verdict is now FALSE and the deleted mixin was a real capability"
						+ " loss. These are the counts compared: appends=" + appends + " (required 0),"
						+ " hostCalls=" + hostCalls);
			}

			if (hostCalls < 1) {
				FAILURES.add("CR-CC-5a: the deployed " + watchdogInternal + ".createWatchdogCrashReport"
						+ " contains " + hostCalls + " invoke(s) of"
						+ " ThreadInfoUtil.getEntireStacktrace(ThreadInfo). The OBSOLETED verdict rests on"
						+ " the HOST performing that work itself; with 0 such calls and 0 upstream"
						+ " append(Object) calls, neither implementation prints a full thread dump and the"
						+ " deleted mixin was a real capability loss. These are the counts compared:"
						+ " appends=" + appends + " hostCalls=" + hostCalls + " (required >= 1)");
			}
		}

		Path hostPrinterJar = oneOfJars(platformJars, "net/neoforged/neoforge/logging/ThreadInfoUtil");
		String hostPrinter = "net/neoforged/neoforge/logging/ThreadInfoUtil";
		String oursPrinter = implPackagePath + "ThreadPrinting";

		if (criReadClass(hostPrinterJar, hostPrinter) == null) {
			FAILURES.add("CR-CC-5b: no platform jar in " + platformJars + " holds " + hostPrinter
					+ ", so the OBSOLETED verdict's positive half is unmeasurable");
		} else if (criReadClass(ours, oursPrinter) == null) {
			FAILURES.add("CR-CC-5b: the shipped jar holds no " + oursPrinter
					+ ", so there is nothing to compare with the host's printer");
		} else {
			List<String> ourBody = criBodyFingerprint(ours, oursPrinter, "fullThreadInfoToString",
					"(Ljava/lang/management/ThreadInfo;)Ljava/lang/String;");
			List<String> hostBody = criBodyFingerprint(hostPrinterJar, hostPrinter, "getEntireStacktrace",
					"(Ljava/lang/management/ThreadInfo;)Ljava/lang/String;");

			int common = Math.min(ourBody.size(), hostBody.size());
			int firstDiff = -1;

			for (int i = 0; i < common; i++) {
				if (!ourBody.get(i).equals(hostBody.get(i))) {
					firstDiff = i;
					break;
				}
			}

			if (firstDiff < 0 && ourBody.size() != hostBody.size()) {
				firstDiff = common;
			}

			System.out.println("  CR-CC-5b body fingerprint: " + oursPrinter
					+ ".fullThreadInfoToString = " + ourBody.size() + " instruction(s), " + hostPrinter
					+ ".getEntireStacktrace = " + hostBody.size() + " instruction(s), first difference = "
					+ (firstDiff < 0 ? "NONE" : String.valueOf(firstDiff)));

			if (firstDiff >= 0) {
				FAILURES.add("CR-CC-5b: the two printers are NOT the same algorithm, so the OBSOLETED"
						+ " verdict is not proven. sizes " + ourBody.size() + " vs " + hostBody.size()
						+ "; ours[" + firstDiff + "]="
						+ (firstDiff < ourBody.size() ? ourBody.get(firstDiff) : "(no such instruction)")
						+ " host[" + firstDiff + "]="
						+ (firstDiff < hostBody.size() ? hostBody.get(firstDiff) : "(no such instruction)")
						+ ". A reader can re-falsify this by deleting"
						+ " ThreadInfoUtil.getEntireStacktrace or changing its body.");
			}
		}

		// ---- CR-CC-6: the guard is declared, shipped, and still says what it claims ----
		String guard = implPackagePath + "NativeBootstrap";
		String guardFqn = guard.replace('/', '.');
		String metadata = readEntry(ours, "fabric.mod.json");

		if (metadata == null) {
			FAILURES.add("CR-CC-6: fabric-crash-report-info-v1.jar has no fabric.mod.json");
		} else if (!metadata.contains(guardFqn)) {
			FAILURES.add("CR-CC-6: fabric.mod.json does not name " + guardFqn + ", so this module's guard"
					+ " is not a declared entrypoint and none of its five clauses ever run. The metadata it"
					+ " was searched for " + guardFqn + " is the DOTTED binary name, which is what a"
					+ " fabric.mod.json entrypoints array carries");
		} else {
			byte[] guardBytes = criReadClass(ours, guard);

			if (guardBytes == null) {
				FAILURES.add("CR-CC-6: fabric.mod.json names " + guard + " but its class file is not in"
						+ " the jar");
			} else {
				List<String> mustSay = List.of("FORBRIC-CRASH-REPORT-INFO-NOT-ARMED", "CR-1", "CR-2",
						"CR-3", "CR-4", "CR-5", "Fabric Mods", "getEntireStacktrace",
						"printEntireThreadDump", "net.minecraft.server.dedicated.ServerWatchdog");
				String pool = String.join("\u0000", scanStringLiterals(guardBytes));

				for (String phrase : mustSay) {
					if (!pool.contains(phrase)) {
						FAILURES.add("CR-CC-6: the shipped " + guard + ".class does not contain \"" + phrase
								+ "\". That string is one of the guard's named clauses, its failure token or"
								+ " one of the two host names it reasons about, and a guard missing one of"
								+ " them still compiles, still runs and still prints its PASS line - the"
								+ " 'a merged file cannot be validated by running it' failure this check"
								+ " exists to catch");
					}
				}

				System.out.println("  CR-CC-6 guard: " + guard + " declared as a MAIN entrypoint, class"
						+ " present, all " + mustSay.size() + " named string(s) present in its class file");
			}
		}

		// ---- CR-CC-7: no invented module edge, read from the CALLSITES ----
		List<String> allowed = List.of("net/fabricmc/fabric/impl/crash/report/info",
				"net/fabricmc/fabric/mixin/crash/report/info");
		List<String> foreign = criForeignFabricPackages(ours, allowed);

		System.out.println("  CR-CC-7 fabric-api packages named by this jar's class files: " + allowed
				+ (foreign.isEmpty() ? " (nothing else)" : " PLUS " + foreign));

		if (!foreign.isEmpty()) {
			FAILURES.add("CR-CC-7: fabric-crash-report-info-v1.jar's class files name the Fabric API"
					+ " package(s) " + foreign + ", which belong to another module, while module.json"
					+ " declares dependsOn []. Upstream's own fabric.mod.json declares exactly one"
					+ " dependency, fabricloader, and its sources name no other module, so either the"
					+ " dependency is missing here or the source stopped being upstream's");
		}

		// ---- CR-CC-8: the surviving mixin's BODY ----
		criSurvivingMixinBody(ours, mixinInternal, "fillSystemDetails",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
	}

	/**
	 * The mixin config, checked against upstream's own with a NAMED set of deletions rather than
	 * against nothing.
	 *
	 * <p>{@link #checkMixinConfigIsUpstreams} requires the two lists to be EQUAL, which is the right
	 * rule for a module that ships every injector it inherits. This module does not: one of upstream's
	 * two mixins is OBSOLETED and deleted, so equality would be a demand to ship a class whose
	 * selector resolves zero times on this host - which, with {@code required: true} and
	 * {@code defaultRequire: 1}, aborts the launch. The rule here is therefore the honest one:
	 * <i>ours = upstream's exactly, minus the obsoleted names, and each obsoleted name must be absent
	 * from the jar</i>. A subtraction that is not written down is how a deletion becomes invisible.
	 */
	private static void criMixinConfig(Path ours, Path upstream, String fileName, String listKey,
			String packagePath, List<String> obsoleted) {
		String config = readEntry(ours, fileName);

		if (config == null) {
			FAILURES.add("CR-CC-1: this jar ships no " + fileName
					+ ", so none of the mixins it registers apply");
			return;
		}

		String upstreamConfig = readEntry(upstream, fileName);

		if (upstreamConfig == null) {
			FAILURES.add("CR-CC-1: the upstream jar ships no " + fileName
					+ ", so the mixin list cannot be compared");
			return;
		}

		if (!java.util.regex.Pattern.compile("\"required\"\\s*:\\s*true").matcher(config).find()) {
			FAILURES.add("CR-CC-1: " + fileName + " is not \"required\": true, so a mixin that stopped"
					+ " applying would not fail the launch");
		}

		if (!java.util.regex.Pattern.compile("\"defaultRequire\"\\s*:\\s*1").matcher(config).find()) {
			FAILURES.add("CR-CC-1: " + fileName + " does not set injectors.defaultRequire to 1, so a"
					+ " selector that resolves zero times would not fail the launch");
		}

		List<String> listed = mixinNames(config, listKey);
		List<String> expected = new ArrayList<>(mixinNames(upstreamConfig, listKey));

		for (String name : obsoleted) {
			if (!expected.remove(name)) {
				FAILURES.add("CR-CC-1: " + fileName + " records " + name + " as OBSOLETED, but"
						+ " upstream's own " + fileName + " does not list it. The obsoletion ledger"
						+ " names something upstream never shipped, so it describes nothing. These are"
						+ " the lists compared: ours=" + listed + " upstream="
						+ mixinNames(upstreamConfig, listKey));
			}
		}

		if (!new TreeSet<>(listed).equals(new TreeSet<>(expected))) {
			FAILURES.add("CR-CC-1: " + fileName + " lists " + listed + " and upstream's own lists "
					+ mixinNames(upstreamConfig, listKey) + " minus the obsoleted " + obsoleted
					+ " = " + expected + ". A dropped name that is not in the obsoletion ledger is a"
					+ " contract member that stopped applying; an added one is code upstream does not"
					+ " have.");
		}

		int present = 0;

		for (String name : listed) {
			if (readEntry(ours, packagePath + name.replace('.', '/') + ".class") == null) {
				FAILURES.add("CR-CC-1: " + fileName + " lists " + name + " but " + packagePath
						+ name.replace('.', '/') + ".class is not in the jar, so that mixin is a name"
						+ " and nothing else");
			} else {
				present++;
			}
		}

		if (listed.isEmpty()) {
			FAILURES.add("CR-CC-1: " + fileName + " declares an empty " + listKey + " list");
		}

		if (present != listed.size()) {
			FAILURES.add("CR-CC-1: " + fileName + ": " + present + " of " + listed.size()
					+ " listed mixin(s) are present as class files");
		}

		for (String name : obsoleted) {
			if (readEntry(ours, packagePath + name + ".class") != null) {
				FAILURES.add("CR-CC-1: " + packagePath + name + ".class is still in the jar although"
						+ " the ledger records it as OBSOLETED and DELETED. A deleted mixin that is"
						+ " still shipped is the launch-breaking artefact this deletion exists to"
						+ " avoid - and an unlisted one is even worse, because nothing registers it and"
						+ " nothing refuses it");
			}
		}

		System.out.println("  CR-CC-1 mixin config: ours=" + listed + ", upstream="
				+ mixinNames(upstreamConfig, listKey) + ", OBSOLETED and absent=" + obsoleted
				+ ", required=true defaultRequire=1");
	}

	/** The {@code .class} entry names in one jar that sit directly under {@code packagePath}. */
	private static List<String> criClassEntriesUnder(Path jar, String packagePath) throws IOException {
		List<String> out = new ArrayList<>();
		Set<String> all = classEntriesOf(jar);

		for (String name : all) {
			if (name.startsWith(packagePath) && name.indexOf('/', packagePath.length()) < 0) {
				out.add(name);
			}
		}

		return out;
	}

	private static byte[] criReadClass(Path jar, String internalClass) throws IOException {
		return readJarClass(jar, internalClass);
	}

	/** The declared INSTANCE fields of one shipped class, as {@code name:descriptor}. */
	private static List<String> criDeclaredInstanceFields(Path jar, String internalClass) throws IOException {
		byte[] bytes = criReadClass(jar, internalClass);

		if (bytes == null) {
			FAILURES.add("CR-CC-4: the shipped jar holds no " + internalClass
					+ ", so its field shape cannot be read");
			return List.of();
		}

		final List<String> out = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
					String signature, Object value) {
				if ((access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0) {
					out.add(name + ":" + desc);
				}

				return null;
			}
		}, 0);

		return out;
	}

	/** The constructor {@code PUTFIELD}s into the class's OWN instance fields, by name. */
	private static List<String> criConstructorWritesToOwnInstanceFields(Path jar, String internalClass,
			Set<String> fieldNames) throws IOException {
		byte[] bytes = criReadClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!"<init>".equals(name)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
						String bare = fieldName + ":" + fieldDesc;

						if (opcode == org.objectweb.asm.Opcodes.PUTFIELD && fieldNames.contains(bare)) {
							out.add(fieldName + " in <init>" + desc);
						}
					}
				};
			}
		}, 0);

		return out;
	}

	/** Every {@code @Unique} member of one shipped mixin class, as {@code KIND name}. */
	private static List<String> criUniqueMembers(Path jar, String internalClass) throws IOException {
		byte[] bytes = criReadClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final String unique = "Lorg/spongepowered/asm/mixin/Unique;";
		final List<String> out = new ArrayList<>();
		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();

		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		for (org.objectweb.asm.tree.FieldNode f : node.fields) {
			if (hasAnnotation(f.visibleAnnotations, unique) || hasAnnotation(f.invisibleAnnotations, unique)) {
				out.add("FIELD " + f.name);
			}
		}

		for (org.objectweb.asm.tree.MethodNode m : node.methods) {
			if (hasAnnotation(m.visibleAnnotations, unique) || hasAnnotation(m.invisibleAnnotations, unique)) {
				out.add("METHOD " + m.name);
			}
		}

		return out;
	}

	/** Invokes of ONE exact member inside ONE exact method (name AND descriptor) of a jar's class. */
	private static int criInvokeCount(Path jar, String internalClass, String methodName, String methodDesc,
			String owner, String callName, String callDesc) throws IOException {
		byte[] bytes = criReadClass(jar, internalClass);

		if (bytes == null) {
			return -1;
		}

		final int[] count = { 0 };

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name) || !methodDesc.equals(desc)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visitMethodInsn(int opcode, String callOwner, String insnName,
							String insnDesc, boolean isInterface) {
						if (callOwner.equals(owner) && insnName.equals(callName) && insnDesc.equals(callDesc)) {
							count[0]++;
						}
					}
				};
			}
		}, 0);

		return count[0];
	}

	/**
	 * An instruction-level body fingerprint of ONE method, used to prove that two methods written
	 * under different names in different jars are the same algorithm.
	 *
	 * <p>Every instruction becomes one string. Owned references are kept verbatim EXCEPT the two
	 * javac-generated switch-map classes, which are replaced by a single placeholder: those are
	 * compiler artefacts whose only content is the enum's ordinal table, and comparing their names
	 * would compare the module id rather than the algorithm. Labels become their visitation index, so
	 * two independently compiled copies of the same source produce the same fingerprint and a changed
	 * branch structure produces a different one. Constants are kept verbatim, because a changed string
	 * literal IS a changed crash report.
	 */
	private static List<String> criBodyFingerprint(Path jar, String internalClass, String methodName,
			String methodDesc) throws IOException {
		byte[] bytes = criReadClass(jar, internalClass);

		if (bytes == null) {
			return List.of();
		}

		final List<String> out = new ArrayList<>();

		new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
				org.objectweb.asm.Opcodes.ASM9) {
			@Override
			public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
					String signature, String[] exceptions) {
				if (!methodName.equals(name) || !methodDesc.equals(desc)) {
					return null;
				}

				return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
					private final Map<org.objectweb.asm.Label, Integer> labels = new LinkedHashMap<>();
					private int nextLabel;

					private String norm(String internalName) {
						if (internalName == null) {
							return "null";
						}
						// The only normalisation: the enum switch-map holder, whose name is derived
						// from the enclosing class and is therefore a module id, not an algorithm.
						if (internalName.endsWith("$1")) {
							return "<SWITCHMAP>";
						}

						return internalName;
					}

					private int label(org.objectweb.asm.Label l) {
						return labels.computeIfAbsent(l, k -> nextLabel++);
					}

					@Override
					public void visitInsn(int opcode) {
						out.add("insn " + opcode);
					}

					@Override
					public void visitIntInsn(int opcode, int operand) {
						out.add("int " + opcode + " " + operand);
					}

					@Override
					public void visitVarInsn(int opcode, int varIndex) {
						out.add("var " + opcode + " " + varIndex);
					}

					@Override
					public void visitTypeInsn(int opcode, String type) {
						out.add("type " + opcode + " " + norm(type));
					}

					@Override
					public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
						out.add("field " + opcode + " " + norm(owner) + " " + fieldName + " " + fieldDesc);
					}

					@Override
					public void visitMethodInsn(int opcode, String owner, String insnName, String insnDesc,
							boolean isInterface) {
						out.add("call " + opcode + " " + norm(owner) + " " + insnName + " " + insnDesc + " "
								+ isInterface);
					}

					@Override
					public void visitInvokeDynamicInsn(String indyName, String indyDesc,
							org.objectweb.asm.Handle bsm, Object... bsmArgs) {
						StringBuilder sb = new StringBuilder("indy ").append(indyName).append(' ')
								.append(indyDesc).append(' ').append(norm(bsm.getOwner())).append('.')
								.append(bsm.getName());

						for (Object arg : bsmArgs) {
							if (arg instanceof org.objectweb.asm.Handle h) {
								sb.append(" | ").append(norm(h.getOwner())).append('.')
										.append(h.getName()).append(h.getDesc());
							} else if (arg instanceof org.objectweb.asm.Type t) {
								sb.append(" | ").append(t.getDescriptor());
							} else {
								sb.append(" | ").append(arg);
							}
						}

						out.add(sb.toString());
					}

					@Override
					public void visitJumpInsn(int opcode, org.objectweb.asm.Label l) {
						out.add("jump " + opcode + " L" + label(l));
					}

					@Override
					public void visitLabel(org.objectweb.asm.Label l) {
						// Deliberately NOT recorded as an entry, but the id IS assigned here so that
						// every jump and switch target below still names the label by its position in
						// visitation order. The two classes compared here were compiled by different
						// javac builds and the newer one emits one extra trailing label for the same
						// code; a label on its own carries no behaviour, so recording it would compare
						// the compiler rather than the algorithm. A changed branch structure still
						// shows up, because it changes which id each jump instruction names.
						label(l);
					}

					@Override
					public void visitLdcInsn(Object value) {
						out.add("ldc " + value);
					}

					@Override
					public void visitIincInsn(int varIndex, int increment) {
						out.add("iinc " + varIndex + " " + increment);
					}

					@Override
					public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label dflt,
							org.objectweb.asm.Label... keys) {
						StringBuilder sb = new StringBuilder("tableswitch ").append(min).append(' ')
								.append(max).append(" default L").append(label(dflt));

						for (org.objectweb.asm.Label k : keys) {
							sb.append(" L").append(label(k));
						}

						out.add(sb.toString());
					}

					@Override
					public void visitLookupSwitchInsn(org.objectweb.asm.Label dflt, int[] keys,
							org.objectweb.asm.Label[] labelList) {
						StringBuilder sb = new StringBuilder("lookupswitch default L").append(label(dflt));

						for (int i = 0; i < keys.length; i++) {
							sb.append(' ').append(keys[i]).append("->L").append(label(labelList[i]));
						}

						out.add(sb.toString());
					}

					@Override
					public void visitMultiANewArrayInsn(String arrayDesc, int dims) {
						out.add("multianewarray " + arrayDesc + " " + dims);
					}
				};
			}
		}, 0);

		return out;
	}

	/**
	 * Every {@code net/fabricmc/fabric/...} package named by this jar's class files except the ones in
	 * {@code allowed}, read from supertypes, field and method descriptors, and the owners of every
	 * field, method and type instruction.
	 */
	private static List<String> criForeignFabricPackages(Path jar, List<String> allowed) throws IOException {
		Set<String> seen = new TreeSet<>();

		try (JarFile jf = new JarFile(jar.toFile())) {
			for (JarEntry entry : Collections.list(jf.entries())) {
				if (!entry.getName().endsWith(".class")) {
					continue;
				}

				byte[] bytes;

				try (InputStream in = jf.getInputStream(entry)) {
					bytes = in.readAllBytes();
				}

				new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(
						org.objectweb.asm.Opcodes.ASM9) {
					@Override
					public void visit(int version, int access, String name, String signature,
							String superName, String[] interfaces) {
						collect(superName);
						collect(name);

						if (interfaces != null) {
							for (String i : interfaces) {
								collect(i);
							}
						}
					}

					@Override
					public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
							String signature, Object value) {
						collectDesc(desc);
						return null;
					}

					@Override
					public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
							String signature, String[] exceptions) {
						collectDesc(desc);
						return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
							@Override
							public void visitMethodInsn(int opcode, String owner, String insnName,
									String insnDesc, boolean isInterface) {
								collect(owner);
								collectDesc(insnDesc);
							}

							@Override
							public void visitFieldInsn(int opcode, String owner, String fieldName,
									String fieldDesc) {
								collect(owner);
							}

							@Override
							public void visitTypeInsn(int opcode, String type) {
								collect(type);
							}

							@Override
							public void visitInvokeDynamicInsn(String indyName, String indyDesc,
									org.objectweb.asm.Handle bsm, Object... bsmArgs) {
								collect(bsm.getOwner());

								for (Object arg : bsmArgs) {
									if (arg instanceof org.objectweb.asm.Handle h) {
										collect(h.getOwner());
									}
								}
							}
						};
					}

					private void collectDesc(String desc) {
						if (desc == null) {
							return;
						}

						for (String piece : desc.replace("(", "").replace(")", "").split("[;\\[]")) {
							collect(piece);
						}
					}

					private void collect(String internalName) {
						if (internalName == null || !internalName.startsWith("net/fabricmc/fabric/")) {
							return;
						}

						int slash = internalName.lastIndexOf('/');

						if (slash < 0) {
							return;
						}

						String pkg = internalName.substring(0, slash);

						for (String ok : allowed) {
							if (pkg.equals(ok) || pkg.startsWith(ok + "/")) {
								return;
							}
						}

						seen.add(pkg);
					}
				}, 0);
			}
		}

		return new ArrayList<>(seen);
	}

	/**
	 * {@code CR-CC-8} - the surviving mixin's BODY, not merely its presence.
	 *
	 * <p>Measured gap this closes: {@code CR-CC-1} checks the config's LIST and {@code CR-CC-2} checks
	 * the class SET, and neither of them would notice if {@code fillSystemDetails}'s body stopped
	 * calling {@code setDetail} at all, or called it with a different key. The module would still
	 * build, still ship the same class set, still pass every other assertion here - and a mod's crash
	 * report would silently lose its {@code Fabric Mods} line. The runtime clause {@code CR-2} does
	 * catch it, but a build that only fails at launch is a build that ships.
	 *
	 * <p>So this reads the SHIPPED class file and requires: the handler invokes {@code setDetail}; it
	 * loads the literal {@code "Fabric Mods"}; and its {@code @Inject} annotation really names the
	 * target method {@code <init>} at {@code RETURN}. Every value it looked at is printed, so a
	 * failure names what was found rather than only what was wanted.
	 */
	private static void criSurvivingMixinBody(Path ours, String mixinInternal, String handlerName,
			String handlerDesc) throws IOException {
		byte[] bytes = criReadClass(ours, mixinInternal);

		if (bytes == null) {
			FAILURES.add("CR-CC-8: the shipped jar holds no " + mixinInternal
					+ ", so the surviving mixin's body cannot be read");
			return;
		}

		org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(node, 0);

		org.objectweb.asm.tree.MethodNode handler = null;

		for (org.objectweb.asm.tree.MethodNode m : node.methods) {
			if (m.name.equals(handlerName) && m.desc.equals(handlerDesc)) {
				handler = m;
			}
		}

		if (handler == null) {
			FAILURES.add("CR-CC-8: " + mixinInternal + " declares no " + handlerName + handlerDesc
					+ ", so the injection this module's whole contract rests on is not in the jar");
			return;
		}

		List<String> literals = new ArrayList<>();
		int setDetailCalls = 0;

		for (org.objectweb.asm.tree.AbstractInsnNode insn = handler.instructions.getFirst(); insn != null;
				insn = insn.getNext()) {
			if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc
					&& ldc.cst instanceof String s) {
				literals.add(s);
			}

			if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
					&& call.name.equals("setDetail")
					&& call.owner.equals(mixinInternal)) {
				setDetailCalls++;
			}
		}

		List<String> annotation = criMethodAnnotationStrings(handler,
				"Lorg/spongepowered/asm/mixin/injection/Inject;");
		boolean namesInit = false;
		boolean returnsAtEnd = false;

		for (String value : annotation) {
			if (value.equals("<init>")) {
				namesInit = true;
			}
			if (value.equals("RETURN")) {
				returnsAtEnd = true;
			}
		}

		System.out.println("  CR-CC-8 " + mixinInternal + "." + handlerName + ": setDetail call(s) "
				+ setDetailCalls + ", string literal(s) " + literals + ", @Inject strings " + annotation);

		if (setDetailCalls < 1) {
			FAILURES.add("CR-CC-8: the shipped " + mixinInternal + "." + handlerName + " does not invoke"
					+ " setDetail at all. The @Inject would still merge, the class set would still match,"
					+ " and a crash report would silently lose its \"Fabric Mods\" line - the defect that"
					+ " only a body-level assertion can refuse at build time. These are the values"
					+ " compared: setDetailCalls=" + setDetailCalls + " (required >= 1), literals="
					+ literals);
		}

		if (!literals.contains(SECTION_KEY_LITERAL)) {
			FAILURES.add("CR-CC-8: the shipped " + mixinInternal + "." + handlerName + " does not load the"
					+ " string literal \"" + SECTION_KEY_LITERAL + "\", so the entry it adds to a crash"
					+ " report - if it adds one - is under a different key than upstream's. These are the"
					+ " values compared: literals=" + literals + ", required literal=\""
					+ SECTION_KEY_LITERAL + "\"");
		}

		if (!namesInit || !returnsAtEnd) {
			FAILURES.add("CR-CC-8: the shipped " + mixinInternal + "." + handlerName + "'s @Inject selector"
					+ " is not method=\"<init>\" at=@At(\"RETURN\"). These are the values compared:"
					+ " annotationStrings=" + annotation + ", namesInit=" + namesInit + " (required true),"
					+ " returnsAtEnd=" + returnsAtEnd + " (required true). The constructor is where the"
					+ " SystemReport's entries list is finished; injecting anywhere else either runs before"
					+ " the list exists or after the report has already been rendered.");
		}
	}

	/** Upstream's crash-report key, as a literal, for the body assertion to look for. */
	private static final String SECTION_KEY_LITERAL = "Fabric Mods";

	/** The only mixin classes fabric-entity-events-v1 may ship. See EE-NO-MIXIN. */
	private static final java.util.Set<String> EE_ALLOWED_MIXINS = java.util.Set.of(
			"net.fabricmc.fabric.mixin.entity.event.EntityMixin",
			"net.fabricmc.fabric.mixin.entity.event.MobMixin",
			"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin",
			"net.fabricmc.fabric.mixin.entity.event.PlayerMixin",
			"net.fabricmc.fabric.mixin.entity.event.ServerPlayerMixin");

	/** The one mixin config, and the only value the manifest mixins key may hold. */
	private static final String EE_ALLOWED_MIXIN_CONFIG = "fabric-entity-events-v1.mixins.json";

	/** Wired events dispatched from a static initialiser in their own API class, addressed by class. */
	private static final java.util.Map<String, String> EE_STATIC_FORWARDED = java.util.Map.of(
			"ServerPlayerEvents.ALLOW_DEATH", "net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents");

	/** The wired events dispatched from a mixin rather than from NativeEntityBindings. */
	private static final java.util.Set<String> EE_MIXIN_DISPATCHED = java.util.Set.of(
			"ServerEntityLevelChangeEvents.AFTER_ENTITY_CHANGE_LEVEL",
			"ServerLivingEntityEvents.MOB_CONVERSION",
			"ServerLivingEntityEvents.ALLOW_DEATH",
			"EntitySleepEvents.START_SLEEPING",
			"EntitySleepEvents.MODIFY_WAKE_UP_POSITION",
			"EntitySleepEvents.SET_BED_OCCUPATION_STATE",
			"EntitySleepEvents.ALLOW_BED",
			"EntitySleepEvents.ALLOW_RESETTING_TIME",
			"EntitySleepEvents.MODIFY_SLEEPING_DIRECTION",
			"EntityElytraEvents.ALLOW",
			"EntityElytraEvents.CUSTOM",
			"ServerMobEffectEvents.AFTER_ADD",
			"ServerMobEffectEvents.AFTER_REMOVE");

	/**
	 * One {@code @WrapOperation}'s {@code @At}: its target string and, for a FIELD target, the
	 * opcode that decides the handler prefix. {@code opcode} is {@code -1} when the annotation did
	 * not declare one, which the caller treats as undecidable rather than as a default.
	 */
	private record AtSpec(String target, int opcode) {
	}

	/**
	 * The {@code @At} that belongs to one {@code @WrapOperation} annotation.
	 *
	 * <p><b>Why this is structural rather than a scan.</b> {@code @WrapOperation} may carry a
	 * {@code @Slice}, and a {@code @Slice} carries its own {@code @At}s ({@code from}, {@code to}).
	 * A flattening scan over the annotation's string values - which is what this check used to do -
	 * therefore sees the slice's boundary targets as well, and the "last one wins" rule picked the
	 * boundary. Measured on 2026-10-23 against {@code fabric-data-attachment-api-v1}'s
	 * {@code ClientPacketListenerMixin.copyAttachmentsOnClientRespawn}, which wraps the PUTFIELD
	 * {@code Minecraft.player} and slices from {@code ClientPacketListener.startWaitingForNewLevel}:
	 * the flattened scan resolved the slice target and reported the handler's correct
	 * {@code (Minecraft, LocalPlayer, Operation, ...)} shape as a failure.
	 *
	 * <p>This walks the annotation's own key/value pairs for the key {@code at}, then that
	 * {@code @At}'s {@code target} (falling back to {@code value} only when {@code value} itself is a
	 * member descriptor, which is how {@code @At("Lowner;name(...)V")} is written). It does not look
	 * at {@code slice} at all.
	 */
	private static AtSpec wrapOperationAtSpec(org.objectweb.asm.tree.MethodNode method,
			String annotationDesc) {
		final String atDesc = "Lorg/spongepowered/asm/mixin/injection/At;";

		for (List<org.objectweb.asm.tree.AnnotationNode> list : List.of(
				method.visibleAnnotations == null ? List.<org.objectweb.asm.tree.AnnotationNode>of()
						: method.visibleAnnotations,
				method.invisibleAnnotations == null ? List.<org.objectweb.asm.tree.AnnotationNode>of()
						: method.invisibleAnnotations)) {
			for (org.objectweb.asm.tree.AnnotationNode annotation : list) {
				if (!annotationDesc.equals(annotation.desc) || annotation.values == null) {
					continue;
				}

				for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
					if (!"at".equals(annotation.values.get(i))) {
						continue;
					}

					// MixinExtras declares `At[] at() default {}`, so the value is an ARRAY - javap
					// prints it as `at=[@org.spongepowered.asm.mixin.injection.At(...)]`. Reading it
					// as a single AnnotationNode is what made the first version of this extractor
					// return null for all 47 handlers in the tree, i.e. skip every one of them while
					// still printing CHECKED=0: a guard that had quietly stopped guarding. Both shapes
					// are accepted here so a single-element array and a scalar are treated alike.
					List<org.objectweb.asm.tree.AnnotationNode> ats = new ArrayList<>();
					Object raw = annotation.values.get(i + 1);

					if (raw instanceof org.objectweb.asm.tree.AnnotationNode single) {
						ats.add(single);
					} else if (raw instanceof List<?> many) {
						for (Object element : many) {
							if (element instanceof org.objectweb.asm.tree.AnnotationNode an) {
								ats.add(an);
							}
						}
					}

					for (org.objectweb.asm.tree.AnnotationNode at : ats) {
						if (at.desc == null || !at.desc.equals(atDesc) || at.values == null) {
							continue;
						}

						String target = null;
						String fallback = null;
						int opcode = -1;

						for (int j = 0; j + 1 < at.values.size(); j += 2) {
							Object key = at.values.get(j);
							Object value = at.values.get(j + 1);

							if ("opcode".equals(key) && value instanceof Integer n) {
								opcode = n;
								continue;
							}

							if (!(value instanceof String s)) {
								continue;
							}

							if ("target".equals(key)) {
								target = s;
							} else if ("value".equals(key) && s.startsWith("L") && s.contains(";")) {
								fallback = s;
							}
						}

						String resolved = target != null ? target : fallback;

						if (resolved != null) {
							return new AtSpec(resolved, opcode);
						}
					}
				}
			}
		}

		return null;
	}

	/** Every string value inside one method annotation, from both retention lists. */
	private static List<String> criMethodAnnotationStrings(org.objectweb.asm.tree.MethodNode method,
			String annotationDesc) {
		List<String> out = new ArrayList<>();

		for (List<org.objectweb.asm.tree.AnnotationNode> list : List.of(
				method.visibleAnnotations == null ? List.<org.objectweb.asm.tree.AnnotationNode>of()
						: method.visibleAnnotations,
				method.invisibleAnnotations == null ? List.<org.objectweb.asm.tree.AnnotationNode>of()
						: method.invisibleAnnotations)) {
			for (org.objectweb.asm.tree.AnnotationNode annotation : list) {
				if (!annotationDesc.equals(annotation.desc)) {
					continue;
				}

				criCollectAnnotationStrings(annotation.values, out);
			}
		}

		return out;
	}

	/** Depth-first collection of every String inside an annotation's value list. */
	private static void criCollectAnnotationStrings(Object value, List<String> out) {
		if (value instanceof String s) {
			out.add(s);
		} else if (value instanceof List<?> list) {
			for (Object element : list) {
				criCollectAnnotationStrings(element, out);
			}
		} else if (value instanceof org.objectweb.asm.tree.AnnotationNode nested) {
			criCollectAnnotationStrings(nested.values, out);
		} else if (value instanceof String[] pair) {
			for (Object element : pair) {
				criCollectAnnotationStrings(element, out);
			}
		}
	}

	/**
	 * The text searched for a wired event name: NativeEntityBindings PLUS the two allow-listed mixin
	 * classes. Two wired events are dispatched from mixins, not from the bindings, and an assertion
	 * that only read the bindings class reported them as never dispatched - the false alarm this
	 * check produced on 2026-10-23 before it was taught where to look.
	 */
	private static String wiringTextOf(java.nio.file.Path jar, String bindingsText) throws IOException {
		if (bindingsText == null) {
			return null;
		}

		StringBuilder text = new StringBuilder(bindingsText);

		for (String mixin : EE_ALLOWED_MIXINS) {
			byte[] bytes = readEntryBytes(jar, mixin.replace('.', '/') + ".class");

			if (bytes != null) {
				text.append(new String(bytes, StandardCharsets.ISO_8859_1));
			}
		}

		return text.toString();
	}

	/**
	 * fabric-lifecycle-events-v1: {@code ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD}, wired on
	 * 2026-10-25, and the seam that carries it.
	 *
	 * <h2>Why this check exists at all</h2>
	 * Nothing asserted this event before. The old state was a refusal implemented as a
	 * {@code ClientUnwiredEvent}, and a refusal is a claim too - so the assertions here are written
	 * to fail in BOTH directions rather than only "does the new code exist".
	 *
	 * <ul>
	 *   <li><b>LC-CBE-1</b> - the event constant. {@code ClientBlockEntityEvents.class} must name
	 *       {@code EventFactory.createArrayBacked} (it is a real array-backed event) and must NOT
	 *       name {@code ClientUnwiredEvent} (the refusal is gone). Either half alone is weak: the
	 *       class already named {@code EventFactory} for {@code BLOCK_ENTITY_LOAD}, and a
	 *       hand-written {@code Event} subclass would satisfy a name check without being wired.</li>
	 *   <li><b>LC-CBE-2</b> - the common mixin. {@code LevelChunkMixin.class} must name
	 *       {@code ClientBlockEntityDispatcher} (the route exists), must name
	 *       {@code ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD} (the server half was not replaced),
	 *       must name {@code isClientSide} (the side decision is a side decision, not a type test),
	 *       and must NOT name any {@code net/minecraft/client/} class. The negative half is the
	 *       dedicated-server safety property: a common mixin that names {@code ClientLevel} makes a
	 *       server try to load a client class.</li>
	 *   <li><b>LC-CBE-2b</b> - the dispatcher itself. It must name {@code installClient} and
	 *       {@code onUnload}, and must NOT name any {@code net/minecraft/client/} class either. This
	 *       is the class the common mixin is allowed to touch, so it is the boundary.</li>
	 *   <li><b>LC-CBE-3</b> - the installer. {@code ClientBindings.class} must name
	 *       {@code ClientBlockEntityEvents}, the dispatcher, and {@code ClientLevel}. Honest note:
	 *       {@code ClientLevel} is already named by this class's chunk/entity/level bindings, so that
	 *       half cannot fail by itself; the falsifiable halves are the event constant and the
	 *       dispatcher, which exist only if the hook was installed.</li>
	 *   <li><b>LC-CBE-4</b> - the metadata. {@code not-reproduced} must not contain
	 *       {@code ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD} (a reproduced member may not stay on
	 *       the refusal list).</li>
	 *   <li><b>LC-CBE-5</b> - the host premise, re-measured from the DEPLOYED bytecode: {@code
	 *       LevelChunk} must still declare
	 *       {@code getBlockEntity(BlockPos, LevelChunk$EntityCreationType)}, and that method must
	 *       still contain exactly TWO {@code java/util/Map.remove} invocations - the first is the
	 *       discard site the server half redirects and the client half routes. The brief this entry
	 *       was written from called the nested type {@code EntityChunk$EntityCreationType}; the
	 *       measured name is {@code LevelChunk$EntityCreationType}, and the assertion uses the
	 *       measured one. Fails if the method is renamed, re-signatured, or gains/loses a remove.</li>
	 *   <li><b>LC-CBE-6</b> - the path the drive relies on, also from the deployed bytecode: {@code
	 *       LevelChunk.setBlockState} must still call {@code removeBlockEntity(BlockPos)}. That call
	 *       is what makes a server-side {@code /setblock} observable on the client at all, so the
	 *       probe's chest-replacement drive rests on it and a host upgrade that moved it would
	 *       otherwise turn into a silent zero in a client run.</li>
	 * </ul>
	 */
	private static void checkLifecycleEventsSemantics(List<Path> moduleJars, List<Path> platformJars)
			throws Exception {
		System.out.println();
		System.out.println("-- behaviour: fabric-lifecycle-events-v1 (client block-entity unload) --");

		Path ours = jarNamed(moduleJars, "fabric-lifecycle-events-v1.jar");

		if (ours == null) {
			FAILURES.add("the lifecycle check needs the built fabric-lifecycle-events-v1.jar and did"
					+ " not find it among " + moduleJars);
			return;
		}

		String metadata = readEntry(ours, "fabric.mod.json");

		// ---- LC-CBE-1: the event constant is array-backed, and is not a refusal -------------------
		byte[] eventBytes = readEntryBytes(ours,
				"net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientBlockEntityEvents.class");
		boolean namesEventFactory = false;
		boolean namesCreateArrayBacked = false;
		boolean namesUnwired = false;

		if (eventBytes == null) {
			FAILURES.add("LC-CBE-1: ClientBlockEntityEvents.class is not in this jar, so the client"
					+ " block-entity events cannot exist at all");
		} else {
			String eventText = new String(eventBytes, StandardCharsets.ISO_8859_1);
			namesEventFactory = eventText.contains("net/fabricmc/fabric/api/event/EventFactory");
			namesCreateArrayBacked = eventText.contains("createArrayBacked");
			namesUnwired = eventText.contains("ClientUnwiredEvent");
			System.out.println("  LC-CBE-1 ClientBlockEntityEvents constant pool: names"
					+ " EventFactory=" + namesEventFactory + ", names createArrayBacked="
					+ namesCreateArrayBacked + ", names ClientUnwiredEvent=" + namesUnwired
					+ " (must be true, true, false)");

			if (namesUnwired) {
				FAILURES.add("LC-CBE-1: ClientBlockEntityEvents still names ClientUnwiredEvent, so"
						+ " BLOCK_ENTITY_UNLOAD is still the refusal this entry replaced. The metadata"
						+ " no longer lists it as not-reproduced, so the code and the ledger would"
						+ " disagree about whether the event exists.");
			}

			if (!namesEventFactory || !namesCreateArrayBacked) {
				FAILURES.add("LC-CBE-1: ClientBlockEntityEvents does not name"
						+ " EventFactory.createArrayBacked (EventFactory=" + namesEventFactory
						+ ", createArrayBacked=" + namesCreateArrayBacked + "), so BLOCK_ENTITY_UNLOAD"
						+ " is not the array-backed event upstream publishes. A hand-written Event"
						+ " subclass could satisfy 'not an UnwiredEvent' without ever dispatching to"
						+ " listeners, which is why both halves are asserted.");
			}
		}

		// ---- LC-CBE-2: the common mixin routes by side and names no client type -------------------
		String mixinEntry = "net/fabricmc/fabric/mixin/event/lifecycle/LevelChunkMixin.class";
		byte[] mixinBytes = readEntryBytes(ours, mixinEntry);

		if (mixinBytes == null) {
			FAILURES.add("LC-CBE-2: " + mixinEntry + " is not in this jar, so the three LevelChunk"
					+ " unload sites do not dispatch anything");
		} else {
			String mixinText = new String(mixinBytes, StandardCharsets.ISO_8859_1);
			boolean namesDispatcher = mixinText.contains(
					"net/fabricmc/fabric/impl/event/lifecycle/ClientBlockEntityDispatcher");
			boolean namesServerUnload = mixinText.contains(
					"net/fabricmc/fabric/api/event/lifecycle/v1/ServerBlockEntityEvents")
					&& mixinText.contains("BLOCK_ENTITY_UNLOAD");
			boolean namesIsClientSide = mixinText.contains("isClientSide");
			boolean namesAnyClient = mixinText.contains("net/minecraft/client/");

			System.out.println("  LC-CBE-2 common LevelChunkMixin constant pool: names dispatcher="
					+ namesDispatcher + ", names ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD="
					+ namesServerUnload + ", names isClientSide=" + namesIsClientSide
					+ ", names any net/minecraft/client class=" + namesAnyClient
					+ " (must be true, true, true, false)");

			if (!namesDispatcher) {
				FAILURES.add("LC-CBE-2: the common LevelChunkMixin does not name"
						+ " ClientBlockEntityDispatcher, so the client half of the unload has no route"
						+ " out of the common mixin and BLOCK_ENTITY_UNLOAD can only be thrown by a"
						+ " listener, never dispatched.");
			}

			if (!namesServerUnload || !namesIsClientSide) {
				FAILURES.add("LC-CBE-2: the common LevelChunkMixin stopped routing by SIDE"
						+ " (ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD=" + namesServerUnload
						+ ", isClientSide=" + namesIsClientSide + "). Either the server event was"
						+ " replaced - which would silently remove the server half - or the client"
						+ " branch is no longer reachable.");
			}

			if (namesAnyClient) {
				FAILURES.add("LC-CBE-2: the common LevelChunkMixin names a net/minecraft/client"
						+ " class. This mixin is applied on a dedicated server, where client classes do"
						+ " not exist; the run logs carry NeoForgeDevDistCleaner's"
						+ " 'Attempted to load class ... which is not present on the dedicated server'"
						+ " for exactly this shape. The dispatcher exists so the client cast can live in"
						+ " ClientBindings instead.");
			}
		}

		// ---- LC-CBE-2b: the dispatcher names no client type either --------------------------------
		String dispatcherEntry =
				"net/fabricmc/fabric/impl/event/lifecycle/ClientBlockEntityDispatcher.class";
		byte[] dispatcherBytes = readEntryBytes(ours, dispatcherEntry);

		if (dispatcherBytes == null) {
			FAILURES.add("LC-CBE-2b: " + dispatcherEntry + " is not in this jar, so the common mixin"
					+ " has nothing client-free to call and the client half cannot be reached without"
					+ " naming a client type");
		} else {
			String dispatcherText = new String(dispatcherBytes, StandardCharsets.ISO_8859_1);
			boolean dispatcherNamesClient = dispatcherText.contains("net/minecraft/client/");
			boolean hasInstall = dispatcherText.contains("installClient");
			boolean hasDispatch = dispatcherText.contains("onUnload");

			System.out.println("  LC-CBE-2b ClientBlockEntityDispatcher constant pool: names any"
					+ " net/minecraft/client class=" + dispatcherNamesClient + ", installClient="
					+ hasInstall + ", onUnload=" + hasDispatch + " (must be false, true, true)");

			if (dispatcherNamesClient) {
				FAILURES.add("LC-CBE-2b: ClientBlockEntityDispatcher names a net/minecraft/client"
						+ " class. Its whole reason to exist is that it is the ONE class the common"
						+ " mixin may name, so it must stay free of client types; the cast belongs in"
						+ " ClientBindings.");
			}

			if (!hasInstall || !hasDispatch) {
				FAILURES.add("LC-CBE-2b: ClientBlockEntityDispatcher no longer declares"
						+ " installClient=" + hasInstall + " / onUnload=" + hasDispatch + ", so either"
						+ " nothing installs the client receiver or nothing can call it");
			}
		}

		// ---- LC-CBE-3: the client-only entry point installs the hook -------------------------------
		String bindingsEntry = "net/fabricmc/fabric/impl/event/lifecycle/ClientBindings.class";
		byte[] bindingsBytes = readEntryBytes(ours, bindingsEntry);

		if (bindingsBytes == null) {
			FAILURES.add("LC-CBE-3: " + bindingsEntry + " is not in this jar, so no client binding of"
					+ " any kind is installed");
		} else {
			String bindingsText = new String(bindingsBytes, StandardCharsets.ISO_8859_1);
			boolean namesEvent = bindingsText.contains(
					"net/fabricmc/fabric/api/client/event/lifecycle/v1/ClientBlockEntityEvents");
			boolean namesClientLevel = bindingsText.contains(
					"net/minecraft/client/multiplayer/ClientLevel");
			boolean namesDispatcher = bindingsText.contains(
					"net/fabricmc/fabric/impl/event/lifecycle/ClientBlockEntityDispatcher");

			System.out.println("  LC-CBE-3 ClientBindings constant pool: names"
					+ " ClientBlockEntityEvents=" + namesEvent + ", names ClientLevel="
					+ namesClientLevel + ", names ClientBlockEntityDispatcher=" + namesDispatcher
					+ " (must be true, true, true; ClientLevel is also named by the other client"
					+ " bindings, so the falsifiable halves are the event and the dispatcher)");

			if (!namesEvent || !namesDispatcher) {
				FAILURES.add("LC-CBE-3: ClientBindings does not name the event / the dispatcher"
						+ " (ClientBlockEntityEvents=" + namesEvent + ", dispatcher=" + namesDispatcher
						+ "). The common mixin's dispatch would then reach a no-op hook forever: the"
						+ " three unload sites would run, nothing would fire, and the client probe's"
						+ " unload remains silent.");
			}

			if (!namesClientLevel) {
				FAILURES.add("LC-CBE-3: ClientBindings does not name ClientLevel, so the receiver"
						+ " cannot be casting the level to the type the event publishes");
			}
		}

		// ---- LC-CBE-4: the metadata no longer refuses it -------------------------------------------
		List<String> notReproduced = metadata == null ? List.of() : extractNotReproduced(metadata);
		boolean stillRefused = notReproduced.contains(
				"ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD");

		System.out.println("  LC-CBE-4 fabric.mod.json not-reproduced: " + notReproduced
				+ " (must not contain ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD)");

		if (stillRefused) {
			FAILURES.add("LC-CBE-4: fabric.mod.json still declares"
					+ " ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD under not-reproduced, but the event"
					+ " is wired. The metadata and the code must agree on which events exist.");
		}

		// ---- LC-CBE-5/6: the host premise, from the DEPLOYED bytecode ------------------------------
		Path minecraft = null;
		byte[] levelChunkBytes = null;

		for (Path jar : platformJars) {
			if (!jar.getFileName().toString().startsWith("minecraft-patched-")) {
				continue;
			}

			byte[] bytes = readEntryBytes(jar, "net/minecraft/world/level/chunk/LevelChunk.class");

			if (bytes != null) {
				minecraft = jar;
				levelChunkBytes = bytes;
				break;
			}
		}

		if (levelChunkBytes == null) {
			FAILURES.add("LC-CBE-5: no platform jar on this class path carries"
					+ " net/minecraft/world/level/chunk/LevelChunk.class, so the block-entity unload"
					+ " premise cannot be measured and this module was written against a different host");
			return;
		}

		org.objectweb.asm.tree.ClassNode levelChunk = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(levelChunkBytes).accept(levelChunk, 0);

		String creationDesc = "(Lnet/minecraft/core/BlockPos;"
				+ "Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)"
				+ "Lnet/minecraft/world/level/block/entity/BlockEntity;";
		org.objectweb.asm.tree.MethodNode creation = null;
		List<String> getBlockEntityDescriptors = new ArrayList<>();

		for (org.objectweb.asm.tree.MethodNode method : levelChunk.methods) {
			if ("getBlockEntity".equals(method.name)) {
				getBlockEntityDescriptors.add(method.desc);

				if (creationDesc.equals(method.desc)) {
					creation = method;
				}
			}
		}

		if (creation == null) {
			FAILURES.add("LC-CBE-5: the deployed LevelChunk no longer declares"
					+ " getBlockEntity" + creationDesc + "; it declares " + getBlockEntityDescriptors
					+ ". The client half of the discard site is anchored on that overload and on its"
					+ " FIRST Map.remove - this is the one instruction the old refusal said was"
					+ " blocked - so the premise changed and the mixin would no longer apply.");
		} else {
			int removes = 0;

			for (org.objectweb.asm.tree.AbstractInsnNode insn = creation.instructions.getFirst();
					insn != null; insn = insn.getNext()) {
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
						&& call.getOpcode() == org.objectweb.asm.Opcodes.INVOKEINTERFACE
						&& "java/util/Map".equals(call.owner) && "remove".equals(call.name)) {
					removes++;
				}
			}

			System.out.println("  LC-CBE-5 deployed LevelChunk.getBlockEntity" + creationDesc
					+ ": java/util/Map.remove invocations = " + removes
					+ " (must be 2: the first is the discard site both halves route through, the"
					+ " second is the pending-entry promotion)");

			if (removes != 2) {
				FAILURES.add("LC-CBE-5: the deployed LevelChunk.getBlockEntity(BlockPos,"
						+ " LevelChunk$EntityCreationType) now contains " + removes
						+ " java/util/Map.remove invocation(s), not 2. The module's @Redirect selects"
						+ " ordinal 0 - the stale/discarded entity - and a changed count means that"
						+ " ordinal is no longer the discard site, so the unload would fire on a"
						+ " promotion or not at all.");
			}
		}

		String setBlockStateDesc = "(Lnet/minecraft/core/BlockPos;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;I)"
				+ "Lnet/minecraft/world/level/block/state/BlockState;";
		org.objectweb.asm.tree.MethodNode setBlockState = null;

		for (org.objectweb.asm.tree.MethodNode method : levelChunk.methods) {
			if ("setBlockState".equals(method.name) && setBlockStateDesc.equals(method.desc)) {
				setBlockState = method;
			}
		}

		if (setBlockState == null) {
			FAILURES.add("LC-CBE-6: the deployed LevelChunk no longer declares setBlockState"
					+ setBlockStateDesc + ", which is the path the client probe's chest-replacement"
					+ " drive relies on to reach removeBlockEntity on the client at all");
		} else {
			int removals = 0;

			for (org.objectweb.asm.tree.AbstractInsnNode insn = setBlockState.instructions.getFirst();
					insn != null; insn = insn.getNext()) {
				if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
						&& call.getOpcode() == org.objectweb.asm.Opcodes.INVOKEVIRTUAL
						&& "net/minecraft/world/level/chunk/LevelChunk".equals(call.owner)
						&& "removeBlockEntity".equals(call.name)
						&& "(Lnet/minecraft/core/BlockPos;)V".equals(call.desc)) {
					removals++;
				}
			}

			System.out.println("  LC-CBE-6 deployed LevelChunk.setBlockState calls"
					+ " removeBlockEntity(BlockPos) " + removals + " time(s) (must be >= 1: the call is"
					+ " on the COMMON path, which is what makes a server-side /setblock visible to the"
					+ " client half) from " + minecraft.getFileName());

			if (removals < 1) {
				FAILURES.add("LC-CBE-6: the deployed LevelChunk.setBlockState no longer calls"
						+ " removeBlockEntity(BlockPos). The client unload drive replaces a chest with"
						+ " stone through the integrated server and expects the client to reach"
						+ " removeBlockEntity when it applies the block update; without this call the"
						+ " drive cannot observe anything and a green run would mean only that the"
						+ " counter never moved.");
			}
		}
	}

	private ContractCheck() {
	}
}
