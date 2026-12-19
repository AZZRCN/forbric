package net.fabricmc.fabric.impl.base.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The logger for the {@code fabric-api-base} compatibility module.
 *
 * <h2>Why this is not a field on {@link net.fabricmc.fabric.api.event.Event}</h2>
 * Upstream keeps the cycle-warning logger as a static field on {@code Event}. Doing that here
 * would change the published surface: the field would have to be public (or protected, and then
 * reachable only by subclasses) in a class whose entire contract is a handful of event methods,
 * and a module that is supposed to reproduce a jar byte-for-byte in shape must not add a public
 * field to it.
 *
 * <p>So the logger lives where it is used — the implementation package — and the channel name is
 * kept identical ({@code fabric-api-base}) so a tool that diffs logs sees the same logger on both
 * platforms.
 */
public final class BaseEventLogger {

	/** The {@code fabric-api-base} channel, matching upstream. */
	public static final Logger LOGGER = LoggerFactory.getLogger("fabric-api-base");

	private BaseEventLogger() {
	}
}
