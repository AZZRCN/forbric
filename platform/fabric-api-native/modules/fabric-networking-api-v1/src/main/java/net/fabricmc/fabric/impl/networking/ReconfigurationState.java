package net.fabricmc.fabric.impl.networking;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

import net.minecraft.network.Connection;

/**
 * The per-connection "this connection has asked to re-enter configuration" flag.
 *
 * <h2>Why the key is the {@link Connection} and not a listener</h2>
 * A reconfiguration replaces <b>both</b> listeners on one connection: the play listener calls
 * {@code switchToConfig()}, the client's acknowledgement makes the host build a
 * {@code ServerConfigurationPacketListenerImpl} over the same {@link Connection}, and the end of
 * the configuration phase builds a <b>new</b> {@code ServerGamePacketListenerImpl} over it again.
 * This module's other per-listener store ({@code NetworkingImpl.PER_LISTENER}) is keyed by listener
 * identity, so a flag kept there would disappear at the first of those two transitions - exactly the
 * fact upstream encodes by giving its play addon the flag and copying it to the configuration addon
 * in {@code ServerGamePacketListenerImplMixin}. Keying on the connection reproduces that fact
 * without an addon registry this platform does not have, and it is what makes
 * {@code ServerConfigurationNetworking.isReconfiguring} answerable from the configuration listener
 * <b>and</b> from the play listener that requested it.
 *
 * <h2>Lifecycle</h2>
 * <ul>
 *   <li><b>set</b> by {@code ServerPlayNetworking.reconfigure}, immediately before
 *       {@code switchToConfig()};</li>
 *   <li><b>cleared</b> at the HEAD of the configuration listener's
 *       {@code handleConfigurationFinished}, i.e. the moment the configuration phase completes and
 *       the host starts putting the player back in the world. Upstream has no server-side COMPLETE
 *       constant to hang this on (measured against fabric-networking-api-v1 6.3.4: its
 *       {@code ServerConfigurationConnectionEvents} declares BEFORE_CONFIGURE, CONFIGURE and
 *       DISCONNECT only), so the anchor is the host method this module already hooks, at the same
 *       instant such a constant would fire;</li>
 *   <li><b>cleared</b> from both listeners' {@code onDisconnect}, so an abandoned reconfiguration
 *       (the client never acknowledges, or the connection ends during configuration) cannot leave
 *       the connection reporting {@code true} forever.</li>
 * </ul>
 *
 * <p>Stored as an identity map rather than on the connection's channel: the connection survives
 * the transition, and the map is the smallest store that keeps the flag's lifetime tied to it.
 * Removal at completion and at both disconnects is what keeps the map from growing.
 */
public final class ReconfigurationState {

	private static final Map<Connection, Boolean> REQUESTED =
			Collections.synchronizedMap(new IdentityHashMap<>());

	private ReconfigurationState() {
	}

	/**
	 * Record a reconfiguration request for {@code connection}.
	 *
	 * @return {@code true} if this call set the flag, {@code false} if it was already set - the
	 *         caller turns the latter into upstream's exact {@code IllegalStateException}
	 */
	public static boolean request(Connection connection) {
		synchronized (REQUESTED) {
			return REQUESTED.put(connection, Boolean.TRUE) == null;
		}
	}

	/** Whether a reconfiguration was requested for {@code connection} and has not completed. */
	public static boolean requested(Connection connection) {
		if (connection == null) {
			return false;
		}

		return REQUESTED.containsKey(connection);
	}

	/** Forget {@code connection}'s flag, at completion or at either phase's disconnect. */
	public static void clear(Connection connection) {
		if (connection == null) {
			return;
		}

		REQUESTED.remove(connection);
	}

	/** How many connections currently carry the flag; used by the drive's diagnostics. */
	public static int outstanding() {
		return REQUESTED.size();
	}
}
