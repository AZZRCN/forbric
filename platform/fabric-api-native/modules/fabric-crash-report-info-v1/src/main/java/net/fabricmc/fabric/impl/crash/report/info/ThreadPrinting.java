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

import java.lang.management.LockInfo;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;

/**
 * The full {@code ThreadInfo} printer.
 *
 * <p><b>Provenance.</b> This is not a re-invention. It is the body of the JDK's historical
 * {@code ThreadInfo.toString()} - the variant that printed <i>every</i> frame plus the
 * {@code locked monitors} and {@code locked synchronizers} sections, before the JDK shortened that
 * method to keep crash reports small. Upstream Fabric copied it here so that a watchdog crash
 * report could carry the whole dump. This file was TRANSCRIBED from the deployed upstream class
 * file {@code net/fabricmc/fabric/impl/crash/report/info/ThreadPrinting.class} by reading its
 * {@code javap -p -c -constants} disassembly and its {@code BootstrapMethods} concat recipe
 * {@code \"\u0001\"\u0001 prio=\u0001 Id=\u0001 \u0001}; no decompiler was used and no upstream
 * source text was consulted, because the deployed jar is the authority this project measures
 * against.
 *
 * <h2>Why this class is still shipped although the mixin that called it is not</h2>
 *
 * <p>Upstream's {@code ServerWatchdogMixin} routed Minecraft's watchdog thread dump through
 * {@link #fullThreadInfoToString(ThreadInfo)}. On NeoForge 26.2 that injection is <b>OBSOLETED</b>:
 * the host already ships an identical function under its own name,
 * {@code net.neoforged.neoforge.logging.ThreadInfoUtil.getEntireStacktrace(ThreadInfo)}, and the
 * patched {@code ServerWatchdog.createWatchdogCrashReport} calls that instead of
 * {@code StringBuilder.append(Object)}. The mixin class is therefore <b>deleted</b>, and
 * <i>this</i> class is kept and kept reachable so that the equivalence can be
 * <b>measured rather than asserted</b>: the guard compares this method's output with the host's,
 * byte for byte, on a live {@code ThreadInfo}, on every launch.
 *
 * <p>ContractCheck makes the same comparison statically, over the two class files, by
 * instruction-level body fingerprint with only the two synthetic switch-map owners normalised
 * away (assertion CR-CC-5). If the host ever stops carrying upstream's clause, that fingerprint
 * stops matching and the build fails - which is exactly the point: an OBSOLETED verdict that
 * cannot be re-falsified is a claim, not a measurement.
 */
public class ThreadPrinting {
	public static String fullThreadInfoToString(ThreadInfo threadInfo) {
		StringBuilder sb = new StringBuilder("\"" + threadInfo.getThreadName() + "\""
				+ (threadInfo.isDaemon() ? " daemon" : "")
				+ " prio=" + threadInfo.getPriority()
				+ " Id=" + threadInfo.getThreadId()
				+ " " + threadInfo.getThreadState());

		if (threadInfo.getLockName() != null) {
			sb.append(" on ").append(threadInfo.getLockName());
		}

		if (threadInfo.getLockOwnerName() != null) {
			sb.append(" owned by \"").append(threadInfo.getLockOwnerName())
					.append("\" Id=").append(threadInfo.getLockOwnerId());
		}

		if (threadInfo.isSuspended()) {
			sb.append(" (suspended)");
		}

		if (threadInfo.isInNative()) {
			sb.append(" (in native)");
		}

		sb.append('\n');

		StackTraceElement[] stackTrace = threadInfo.getStackTrace();

		for (int i = 0; i < stackTrace.length; i++) {
			StackTraceElement ste = stackTrace[i];
			sb.append("\tat ").append(ste.toString());
			sb.append('\n');

			if (i == 0 && threadInfo.getLockInfo() != null) {
				Thread.State state = threadInfo.getThreadState();

				switch (state) {
				case BLOCKED:
					sb.append("\t-  blocked on ").append(threadInfo.getLockInfo());
					sb.append('\n');
					break;
				case WAITING:
				case TIMED_WAITING:
					sb.append("\t-  waiting on ").append(threadInfo.getLockInfo());
					sb.append('\n');
					break;
				default:
					break;
				}
			}

			for (MonitorInfo mi : threadInfo.getLockedMonitors()) {
				if (mi.getLockedStackDepth() == i) {
					sb.append("\t-  locked ").append(mi);
					sb.append('\n');
				}
			}
		}

		LockInfo[] locks = threadInfo.getLockedSynchronizers();

		if (locks.length > 0) {
			sb.append("\n\tNumber of locked synchronizers = ").append(locks.length);
			sb.append('\n');

			for (LockInfo li : locks) {
				sb.append("\t- ").append(li);
				sb.append('\n');
			}
		}

		sb.append('\n');
		return sb.toString();
	}
}
