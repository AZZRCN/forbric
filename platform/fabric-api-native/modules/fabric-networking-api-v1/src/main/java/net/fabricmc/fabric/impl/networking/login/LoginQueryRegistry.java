package net.fabricmc.fabric.impl.networking.login;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import net.minecraft.resources.Identifier;

/**
 * The global login-query receivers of <b>one side</b>.
 *
 * <h2>Why each side has its own registry instead of sharing one</h2>
 * This module already has a generic receiver store, {@code NetworkingImpl}, keyed by
 * (protocol, flow, channel). Login queries cannot use it, and the reason is measured rather than
 * stylistic: {@code probe/run-native-fabric-client.ps1} runs an <b>integrated server and a real
 * client in one JVM</b>, so a server-side and a client-side registration for the same
 * (LOGIN, CLIENTBOUND, channel) key would land in the same static map. The server would then see
 * the client's receiver and answer its own query. Two registries, one per side, make that
 * impossible by construction.
 *
 * <h2>Delivery-time resolution, not registration-time copying</h2>
 * A receiver is looked up when a query arrives, so a global registered while a login is already
 * in flight takes effect for that login. Upstream pushes new globals into every tracked addon
 * instead; the observable result is the same, and resolving at delivery is the reconciliation
 * this module already uses for play-phase payload receivers ({@code NetworkingImpl}).
 *
 * @param <H> the side's handler type
 */
public final class LoginQueryRegistry<H> {

	/** Upstream's {@code GlobalReceiverRegistry.DEFAULT_CHANNEL_NAME_MAX_LENGTH}. */
	static final int MAX_CHANNEL_NAME_LENGTH = 128;

	private final String side;
	private final Map<Identifier, H> handlers = Collections.synchronizedMap(new LinkedHashMap<>());

	LoginQueryRegistry(String side) {
		this.side = side;
	}

	/**
	 * @return true when this call installed the handler, false when the channel already had one
	 *         and nothing changed (upstream's contract)
	 */
	public boolean register(Identifier channelName, H handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");
		assertChannelName(channelName);

		synchronized (handlers) {
			return handlers.putIfAbsent(channelName, handler) == null;
		}
	}

	/** @return the previous handler, or null when the channel had none */
	public H unregister(Identifier channelName) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		assertChannelName(channelName);

		synchronized (handlers) {
			return handlers.remove(channelName);
		}
	}

	public H get(Identifier channelName) {
		return handlers.get(channelName);
	}

	/** The channels that currently have a global receiver, as a copy. */
	public Set<Identifier> channels() {
		synchronized (handlers) {
			return new LinkedHashSet<>(handlers.keySet());
		}
	}

	private void assertChannelName(Identifier channelName) {
		if (channelName.toString().length() > MAX_CHANNEL_NAME_LENGTH) {
			throw new IllegalArgumentException(String.format(
					"Cannot register %s login-query handler for channel with name \"%s\" as it exceeds the"
							+ " maximum length of 128 characters",
					side, channelName));
		}
	}
}
