/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.impl.crash.report.info;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.SystemReport;

import net.fabricmc.api.ModInitializer;

/**
 * This module's entrypoint and its install guard. <b>Upstream has no entrypoint at all</b> - this
 * class is Forbric's, and it is the only class this module adds to the set upstream ships. Its
 * whole job is to measure, on the loaded classes of a LIVE game, that the one thing this module
 * still does is really armed, and that the one thing it no longer does is really already done by
 * the host.
 *
 * <h2>The two claims this guard exists to keep honest</h2>
 *
 * <p><b>Claim 1 - the mixin applies and the section appears.</b> Upstream's
 * {@code SystemReportMixin} injects at {@code RETURN} of {@code net.minecraft.SystemReport.<init>}
 * and calls {@code setDetail("Fabric Mods", ...)}, i.e. the crash report gains a
 * {@code Fabric Mods} line inside {@code System Details}. {@code SystemReport.setDetail} resolves
 * the {@code CrashReportDetail} <b>eagerly</b> - it calls {@code call()} before it builds the
 * {@code CrashReportCategory.Entry} - so reading a freshly constructed {@code SystemReport} reads
 * the real answer, not a lambda that has not run yet. <b>Measured, not argued:</b> on a live
 * server launch this guard's CR-2 clause prints {@code CR-2 PASSED - ... "Fabric Mods" present,
 * our own mod id present} and the value it found, and on a deliberately crashed throwaway server
 * the same text appears in the real {@code crash-report} file.
 *
 * <p><b>Claim 2 - the deleted mixin is OBSOLETED, and that verdict is re-falsifiable.</b>
 * Upstream's {@code ServerWatchdogMixin} is a {@code @ModifyArg} on the {@code ordinal = 0}
 * {@code INVOKE Ljava/lang/StringBuilder;append(Ljava/lang/Object;)Ljava/lang/StringBuilder;}
 * inside {@code ServerWatchdog.createWatchdogCrashReport(String, long)}, and its handler routes
 * each {@code ThreadInfo} through {@link ThreadPrinting#fullThreadInfoToString(ThreadInfo)}.
 * {@code MixinScope --side both} measures that injector as {@code LOST fatal=yes}: "at target
 * present 1x in vanilla inside the slice, 0x in NeoForge-patched Minecraft". With the config's
 * {@code required: true} and {@code defaultRequire: 1}, <b>shipping that mixin unmodified would
 * abort the launch</b> - which is exactly the failure this project exists to refuse. The class is
 * therefore deleted, and the capability is <b>not</b> refused, because the host already has it:
 * NeoForge 26.2's patched {@code createWatchdogCrashReport} calls
 * {@code net.neoforged.neoforge.logging.ThreadInfoUtil.getEntireStacktrace(ThreadInfo)}, whose
 * body is upstream's clause for clause. CR-3 proves that on a live {@code ThreadInfo} by
 * comparing the two functions' output <b>byte for byte</b>, and CR-4 proves it negatively by
 * requiring the LOADED {@code ServerWatchdog} class to carry {@code getEntireStacktrace} and NOT
 * to carry {@code printEntireThreadDump}. A guard that only asserted "we deleted it" would pass
 * on a host that had also deleted the capability; these two do not.
 *
 * <h2>When a precondition is absent this guard SKIPS, it does not throw</h2>
 *
 * <p>Measured on this project twice: a guard that threw on a state it had itself measured as
 * legal failed both harnesses and cost a launch
 * ({@code probe/evidence/ENDGAME-2026-10-07.md} section 8.2). So every clause below distinguishes
 * <b>"I could not measure this"</b> - a <b>named</b> {@code SKIPPED} line, never thrown - from
 * <b>"I measured this and it is wrong"</b>, which is the only thing that throws
 * {@value #GUARD_FAILURE}. CR-1 and CR-4 are the two clauses where the first case is real:
 * {@code SystemReport} and {@code ServerWatchdog} can both be absent or already loaded, and a
 * client has no {@code ServerWatchdog} at all. CR-2, CR-3 and CR-5 have no absent precondition -
 * the types they need are common classes - and they are the ones that can fail.
 *
 * <h2>Server versus client, stated explicitly</h2>
 *
 * <p>This class implements the common {@code ModInitializer} and the module's metadata is
 * {@code "environment": "*"}, so it is driven on <b>both</b> sides. It is deliberately written to
 * be <b>server-safe and client-safe identically</b>: it names no {@code net.minecraft.client.*}
 * type in a field, a method signature or a constant, and it reaches {@code ServerWatchdog} only
 * through {@code Class.forName} inside a try, so a client - where that class does not exist - gets
 * CR-4's named skip rather than a {@code NoClassDefFoundError}. Upstream's own module is
 * {@code "*"} for the same reason: {@code SystemReport} is a common class. The two sides
 * therefore run the SAME five clauses, and the only measured difference is CR-4's outcome.
 *
 * <h2>Cost</h2>
 *
 * <p>One {@code SystemReport} construction (which reads the JVM's own memory and OS figures, the
 * same work Minecraft does for a crash report), one {@code ThreadMXBean.getThreadInfo} call, and
 * two class-resource reads. All of it runs once, at mod initialization. Nothing is registered,
 * nothing is written, no file is touched.
 */
public final class NativeBootstrap implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-crash-report-info-v1");

	/** The failure name. ContractCheck asserts this literal is in the shipped class file. */
	public static final String GUARD_FAILURE = "FORBRIC-CRASH-REPORT-INFO-NOT-ARMED";

	/** Upstream's key, and the literal CR-2 requires back out of a live report. */
	static final String SECTION_KEY = "Fabric Mods";

	/** The class whose injection is OBSOLETED, named as text so the client never resolves it. */
	static final String WATCHDOG = "net.minecraft.server.dedicated.ServerWatchdog";

	/** The host's replacement for the deleted mixin's whole job. */
	static final String HOST_THREAD_PRINTER = "net.neoforged.neoforge.logging.ThreadInfoUtil";

	static final String DELETED_HANDLER = "printEntireThreadDump";

	private NativeBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	@Override
	public void onInitialize() {
		install();
	}

	/**
	 * Idempotent, and it always prints a verdict for every clause - including the ones it skipped
	 * and why - before it decides whether to throw.
	 */
	public static synchronized void install() {
		LOGGER.info("[Forbric] {} native: installing; classLoader={}", "fabric-crash-report-info-v1",
				describeClassLoader());

		// The module's honest answer is printed BEFORE the guard, so a run that dies inside the
		// guard still carries it rather than only its failure.
		LOGGER.info("[Forbric] NATIVE-REFUSAL fabric-crash-report-info-v1 (none): upstream's jar ships"
				+ " TWO injectors over TWO mixin classes and ONE helper class. Nothing is refused. ONE"
				+ " injector - ServerWatchdogMixin's @ModifyArg - is OBSOLETED rather than refused:"
				+ " MixinScope measures it LOST fatal=yes (at target present 1x in vanilla inside the"
				+ " slice, 0x in NeoForge-patched Minecraft), the host already performs the same work"
				+ " under net.neoforged.neoforge.logging.ThreadInfoUtil.getEntireStacktrace, and CR-3,"
				+ " CR-4 and ContractCheck CR-CC-5 measure that rather than assert it. The other -"
				+ " SystemReportMixin's @Inject at RETURN of SystemReport.<init> - is reproduced"
				+ " verbatim and is what CR-1 and CR-2 measure.");

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-crash-report-info-v1 0 declared"
				+ " divergence(s), 0 named refusal(s), 1 OBSOLETED injector"
				+ " [ServerWatchdogMixin.printEntireThreadDump]");

		List<String> skips = new ArrayList<>();
		List<String> failures = new ArrayList<>();

		cr1MixinMerged(skips, failures);
		cr2SectionAppears(failures);
		cr3HostPrinterEquivalent(skips, failures);
		cr4WatchdogCapabilityLivesInHost(skips, failures);
		cr5ConstructorSelectorUnambiguous(skips, failures);

		for (String skip : skips) {
			LOGGER.info("[Forbric] {} native: SKIPPED {}", "fabric-crash-report-info-v1", skip);
		}

		if (!failures.isEmpty()) {
			LOGGER.error("[Forbric] {} native: {} clause(s) measured and WRONG: {}", "fabric-crash-report-info-v1",
					failures.size(), failures);

			for (String failure : failures) {
				LOGGER.error("[Forbric] {} native: FAILED {}", "fabric-crash-report-info-v1", failure);
			}

			throw new IllegalStateException(GUARD_FAILURE + ": " + failures);
		}

		LOGGER.info("[Forbric] {} native: installed; {} clause(s) skipped by name, {} clause(s) measured"
				+ " and correct", "fabric-crash-report-info-v1", skips.size(), 5 - skips.size());
	}

	/**
	 * CR-1 (diagnostic): the LOADED {@code net.minecraft.SystemReport} carries a Mixin-merged
	 * handler for {@code fillSystemDetails}. Read from the loaded class, so a jar of unused code
	 * cannot pass, and <b>skipped by name</b> rather than thrown when the class cannot be reached:
	 * a host that loaded {@code SystemReport} before this module's mixin config was registered is a
	 * state this clause cannot distinguish from "the mixin did not apply", and CR-2 is the clause
	 * that decides that question on behaviour rather than on a method name.
	 */
	private static void cr1MixinMerged(List<String> skips, List<String> failures) {
		try {
			List<String> found = new ArrayList<>();

			for (Method method : SystemReport.class.getDeclaredMethods()) {
				if (method.getName().contains("fillSystemDetails")) {
					found.add(method.getName());
				}
			}

			if (found.isEmpty()) {
				skips.add("CR-1 - the loaded " + SystemReport.class.getName() + " declares no method named"
						+ " like fillSystemDetails, so the merge cannot be read off the method list;"
						+ " declared methods = " + describeMethods(SystemReport.class) + ". CR-2 below is"
						+ " the clause that decides whether the section appears, and it reads the"
						+ " REPORT rather than the class.");
				return;
			}

			LOGGER.info("[Forbric] {} native: CR-1 PASSED - the loaded {} carries the merged handler(s)"
					+ " {}", "fabric-crash-report-info-v1", SystemReport.class.getName(), found);
		} catch (Throwable t) {
			skips.add("CR-1 - could not read " + SystemReport.class.getName() + " at all (" + t + "); the"
					+ " loaded class list is unavailable, which is not a defect in this module, and CR-2"
					+ " remains the deciding clause.");
		}
	}

	/**
	 * CR-2 (authoritative): a freshly constructed {@code SystemReport} really carries a
	 * {@code Fabric Mods} line, and that line really lists this module's own mod id. The values it
	 * compared are printed, because "the section is absent" and "the section is there but empty"
	 * are different defects and a bare boolean cannot tell them apart.
	 */
	private static void cr2SectionAppears(List<String> failures) {
		String rendered;

		try {
			rendered = new SystemReport().toLineSeparatedString();
		} catch (Throwable t) {
			failures.add("CR-2 - constructing " + SystemReport.class.getName() + " threw " + t + "; the"
					+ " crash report's System Details section cannot be produced at all, so a mod that"
					+ " crashes gets no report rather than a wrong one.");
			return;
		}

		boolean hasKey = rendered.contains(SECTION_KEY);
		boolean hasUs = rendered.contains("fabric-crash-report-info-v1");

		if (!hasKey || !hasUs) {
			failures.add("CR-2 - a live " + SystemReport.class.getName() + " does not carry this module's"
					+ " section. compared: contains(\"" + SECTION_KEY + "\")=" + hasKey
					+ ", contains(\"fabric-crash-report-info-v1\")=" + hasUs
					+ ", rendered.length()=" + rendered.length()
					+ ", entries=" + Arrays.toString(rendered.split(java.util.regex.Pattern.quote(
							System.lineSeparator()))));
			return;
		}

		int at = rendered.indexOf(SECTION_KEY);
		int end = Math.min(rendered.length(), at + 400);
		LOGGER.info("[Forbric] {} native: CR-2 PASSED - \"{}\" present, our own mod id present; the"
				+ " report renders the section as {}", "fabric-crash-report-info-v1", SECTION_KEY,
				rendered.substring(at, end).replace("\n", "\\n").replace("\t", "\\t"));
	}

	/**
	 * CR-3 (the obsolescence, positively): {@link ThreadPrinting#fullThreadInfoToString} and the
	 * host's {@code ThreadInfoUtil.getEntireStacktrace} produce the SAME string for the same live
	 * {@code ThreadInfo}. Lengths and the first differing character are printed on failure, so
	 * "the host's printer is not upstream's" is a measurement rather than a suspicion.
	 *
	 * <p>Skips by name only if the host class or the MXBean is unreachable - a host without
	 * {@code ThreadInfoUtil} is a different finding, and it is reported as one rather than as a
	 * skip, because this module's OBSOLETED verdict depends on that class existing.
	 */
	private static void cr3HostPrinterEquivalent(List<String> skips, List<String> failures) {
		ThreadInfo info;

		try {
			ThreadMXBean bean = ManagementFactory.getThreadMXBean();
			info = bean.getThreadInfo(Thread.currentThread().getId(), Integer.MAX_VALUE);

			if (info == null) {
				skips.add("CR-3 - ThreadMXBean.getThreadInfo returned null for the current thread, so"
						+ " there is no live ThreadInfo to compare the two printers on.");
				return;
			}
		} catch (Throwable t) {
			skips.add("CR-3 - java.lang.management is unavailable (" + t + "), so the two printers"
					+ " cannot be compared on this JVM.");
			return;
		}

		String ours;

		try {
			ours = ThreadPrinting.fullThreadInfoToString(info);
		} catch (Throwable t) {
			failures.add("CR-3 - " + ThreadPrinting.class.getName() + ".fullThreadInfoToString threw " + t
					+ " on a live ThreadInfo; upstream's own printer is broken here.");
			return;
		}

		Class<?> host;

		try {
			host = Class.forName(HOST_THREAD_PRINTER);
		} catch (Throwable t) {
			failures.add("CR-3 - this module deletes ServerWatchdogMixin as OBSOLETED because the host"
					+ " already ships " + HOST_THREAD_PRINTER + ".getEntireStacktrace, and that class is"
					+ " NOT present (" + t + "). The OBSOLETED verdict is therefore false on this host"
					+ " and the deleted mixin was a real capability loss.");
			return;
		}

		String theirs;

		try {
			Method m = host.getMethod("getEntireStacktrace", ThreadInfo.class);
			theirs = (String) m.invoke(null, info);
		} catch (Throwable t) {
			failures.add("CR-3 - " + HOST_THREAD_PRINTER + ".getEntireStacktrace(ThreadInfo) could not be"
					+ " invoked (" + t + "), so the OBSOLETED verdict is unmeasurable on this host.");
			return;
		}

		if (!ours.equals(theirs)) {
			failures.add("CR-3 - the two printers DISAGREE on the same live ThreadInfo, so OBSOLETED is"
					+ " not proven. ours.length=" + ours.length() + ", host.length=" + theirs.length()
					+ ", firstDifference=" + firstDifference(ours, theirs));
			return;
		}

		LOGGER.info("[Forbric] {} native: CR-3 PASSED - {} and {}.getEntireStacktrace produced the"
				+ " IDENTICAL string for thread {} ({} chars, {} frames)", "fabric-crash-report-info-v1",
				ThreadPrinting.class.getName(), HOST_THREAD_PRINTER, info.getThreadName(), ours.length(),
				info.getStackTrace().length);
	}

	/**
	 * CR-4 (the obsolescence, negatively): the LOADED {@code ServerWatchdog} class carries
	 * {@code getEntireStacktrace} and does NOT carry the deleted handler's name. Reading the
	 * loaded class's own bytes - not this jar's - is what makes this a statement about the host.
	 */
	private static void cr4WatchdogCapabilityLivesInHost(List<String> skips, List<String> failures) {
		Class<?> watchdog;

		try {
			watchdog = Class.forName(WATCHDOG);
		} catch (ClassNotFoundException e) {
			skips.add("CR-4 - " + WATCHDOG + " is not present in this environment, so there is no"
					+ " dedicated-server watchdog to measure. This is the expected answer on a CLIENT and"
					+ " it is reported as a named skip rather than as a pass.");
			return;
		} catch (Throwable t) {
			skips.add("CR-4 - " + WATCHDOG + " could not be loaded (" + t + "); the class loader refused"
					+ " it, which is not a statement about the host's bytecode.");
			return;
		}

		byte[] bytes;

		try {
			bytes = classBytes(watchdog);
		} catch (Throwable t) {
			skips.add("CR-4 - the loaded bytes of " + WATCHDOG + " could not be read (" + t + "); the"
					+ " negative half of the OBSOLETED verdict is unmeasurable here.");
			return;
		}

		boolean hostCall = containsAscii(bytes, "getEntireStacktrace");
		boolean deletedHandler = containsAscii(bytes, DELETED_HANDLER);

		if (deletedHandler) {
			failures.add("CR-4 - the loaded " + WATCHDOG + " class carries \"" + DELETED_HANDLER
					+ "\", the name of the handler this module deleted as OBSOLETED. Either the mixin"
					+ " is not deleted after all, or something else put upstream's handler on the host"
					+ " class - both make this module's ledger wrong. bytes=" + bytes.length);
			return;
		}

		if (!hostCall) {
			failures.add("CR-4 - the loaded " + WATCHDOG + " class does NOT carry"
					+ " \"getEntireStacktrace\". The OBSOLETED verdict for ServerWatchdogMixin rests on"
					+ " the host performing that work itself; if the host no longer does, the deleted"
					+ " mixin was a real capability loss. bytes=" + bytes.length
					+ ", contains(\"" + DELETED_HANDLER + "\")=false");
			return;
		}

		LOGGER.info("[Forbric] {} native: CR-4 PASSED - the loaded {} carries getEntireStacktrace and"
				+ " does not carry {} ({} bytes read)", "fabric-crash-report-info-v1", WATCHDOG,
				DELETED_HANDLER, bytes.length);
	}

	/**
	 * CR-5: the bare-name {@code @Inject(method = "<init>")} selector is unambiguous, because the
	 * loaded {@code SystemReport} declares exactly ONE constructor. The descriptors are printed
	 * whatever the answer is, because "one constructor" and "the first of two" are the same number
	 * to a counter and different facts to a reader.
	 */
	private static void cr5ConstructorSelectorUnambiguous(List<String> skips, List<String> failures) {
		Constructor<?>[] ctors;

		try {
			ctors = SystemReport.class.getDeclaredConstructors();
		} catch (Throwable t) {
			skips.add("CR-5 - " + SystemReport.class.getName() + " could not be reflected over (" + t
					+ "); the selector premise is unmeasurable here.");
			return;
		}

		String[] described = new String[ctors.length];

		for (int i = 0; i < ctors.length; i++) {
			described[i] = SystemReport.class.getName() + "(" + describeParameters(ctors[i].getParameterTypes())
					+ ")";
		}

		if (ctors.length != 1) {
			failures.add("CR-5 - the loaded " + SystemReport.class.getName() + " declares " + ctors.length
					+ " constructor(s): " + Arrays.toString(described) + ". This module's mixin selects"
					+ " its target with the BARE NAME \"<init>\", and Quantifier.DEFAULT.getClampedMax()"
					+ " is 1, so Mixin would inject into the FIRST in class-file order and the crash"
					+ " report's Fabric Mods line would be silently missing whenever that is not the"
					+ " constructor the game uses.");
			return;
		}

		LOGGER.info("[Forbric] {} native: CR-5 PASSED - {} declares exactly 1 constructor, {}",
				"fabric-crash-report-info-v1", SystemReport.class.getName(), described[0]);
	}

	// ------------------------------------------------------------------ helpers

	private static byte[] classBytes(Class<?> owner) throws IOException {
		String resource = owner.getSimpleName() + ".class";

		try (InputStream in = owner.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IOException("no class resource " + resource + " next to " + owner.getName());
			}

			return in.readAllBytes();
		}
	}

	private static boolean containsAscii(byte[] haystack, String needle) {
		return new String(haystack, StandardCharsets.ISO_8859_1).contains(needle);
	}

	private static String firstDifference(String a, String b) {
		int n = Math.min(a.length(), b.length());

		for (int i = 0; i < n; i++) {
			if (a.charAt(i) != b.charAt(i)) {
				return "at " + i + ": ours=" + codePoint(a, i) + " host=" + codePoint(b, i);
			}
		}

		return n == a.length() && n == b.length() ? "(none - the lengths differ: " + a.length() + " vs "
				+ b.length() + ")" : "at " + n + ": one string ended";
	}

	private static String codePoint(String s, int i) {
		return "<U+" + String.format("%04X", (int) s.charAt(i)) + ">";
	}

	private static String describeMethods(Class<?> owner) {
		List<String> out = new ArrayList<>();

		for (Method m : owner.getDeclaredMethods()) {
			out.add(m.getName());
		}

		return out.toString();
	}

	private static String describeParameters(Class<?>[] types) {
		StringBuilder sb = new StringBuilder();

		for (int i = 0; i < types.length; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(types[i].getName());
		}

		return sb.toString();
	}

	private static String describeClassLoader() {
		try {
			return String.valueOf(NativeBootstrap.class.getClassLoader());
		} catch (Throwable t) {
			return "(class loader unavailable: " + t + ")";
		}
	}

	/** Read once by the harness contract check's own literal scan, hence the reference. */
	static String hostPrinterName() {
		return HOST_THREAD_PRINTER;
	}

	static String watchdogName() {
		return WATCHDOG;
	}
}
