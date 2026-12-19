package net.fabricmc.fabric.api.networking.v1.context;

/**
 * Anything that can supply a packet context for a dispatch.
 *
 * <h2>Injected into the host classes, with a different body than upstream's</h2>
 * Upstream's {@code ServerConfigurationPacketListenerImplMixin} and its companion mixins make the
 * connection objects implement this interface, and the implementation they inject returns the
 * addon's own ambient context. Forbric does not patch Minecraft, so the interface is injected by
 * this module's {@code fabric-networking-api-v1.classtweaker} instead — upstream's own eight
 * {@code transitive-inject-interface} directives, unchanged — which makes
 * {@code connection instanceof PacketContextProvider} <b>true</b>, as it is upstream. The body
 * differs: it returns {@link PacketContext#get()}, the ambient context, instead of an addon-held
 * one, because this module binds the context with
 * {@code net.fabricmc.fabric.impl.networking.context.PacketContextImpl.runWith} for the duration of
 * a dispatch rather than storing it on a per-connection addon.
 *
 * <p>Outside a payload dispatch that ambient context is {@code null}; the lazily-resolved read keys
 * on {@link net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.Context} go through
 * {@link PacketContext#orElseThrow()} and therefore fail loudly rather than answer null. Upstream
 * would answer its addon's context there, so a caller that reads a key outside a dispatch gets
 * {@code null} from {@link #getPacketContext()} here and a context upstream — stated rather than
 * left to be discovered.
 */
public interface PacketContextProvider {

	default PacketContext getPacketContext() {
		return PacketContext.get();
	}
}
