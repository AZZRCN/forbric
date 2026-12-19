package net.fabricmc.fabric.impl.networking;

/**
 * Upstream's memberless marker interface: a packet listener that the networking module must not
 * track.
 *
 * <h2>Why this type lives here, and why it matters</h2>
 * {@code fabric-events-interaction-v0}'s {@code FakePlayerPacketListener} declares
 * {@code implements UntrackedPacketListener} upstream, and that is the <b>only</b> reason upstream's
 * {@code fabric.mod.json} for that module depends on {@code fabric-networking-api-v1}. Until this
 * module existed, that dependency could not be satisfied: shipping the marker from
 * {@code fabric-events-interaction-v0} would have put a foreign {@code impl} type in a package it
 * does not own, and it would have collided the day this module went native.
 *
 * <p>That day is now. The marker is owned by the module whose {@code impl} package it belongs to,
 * and {@code fabric-events-interaction-v0} declares the dependency again. The loose end is closed
 * by <b>moving the type to its owner</b>, not by making a symbol exist.
 *
 * <h2>What the marker does here</h2>
 * Upstream's only reader is this module's own {@code ServerGamePacketListenerImplMixin}, which
 * suppresses payload tracking for such a listener. This implementation has no mixin and therefore
 * no packet-tracking state to suppress: {@link NetworkingImpl} refuses to register a receiver on an
 * untracked listener's connection and reports the attempt, which is the observable half of the same
 * guarantee. The marker keeps its upstream meaning — "do not attach networking state to this
 * listener" — and is honoured at the one place this implementation attaches state.
 */
public interface UntrackedPacketListener {
}
