package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.core.RegistryAccess;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Lifecycle events that fire on both the client and the server.
 *
 * <p>Native reimplementation of {@code fabric-lifecycle-events-v1:4.1.3+4575b05f9c}.
 */
public final class CommonLifecycleEvents {
	private CommonLifecycleEvents() {
	}

	/**
	 * Called when tags are loaded or updated.
	 *
	 * <p><b>Wiring:</b> {@code TagsUpdatedEvent.ServerDataLoad} for the server half and
	 * {@code TagsUpdatedEvent.ClientPacketReceived} for the client half. The two upstream
	 * firing points are the server's {@code ReloadableServerResources.updateComponentsAndStaticRegistryTags}
	 * and the client's tag-packet handler; NeoForge posts from exactly those two places, so the
	 * {@code client} flag maps one-to-one and nothing is approximated here.
	 *
	 * <p><b>Known divergence, recorded and reported at runtime:</b> upstream fires <i>after</i>
	 * {@code postponedTags.apply()} but <i>before</i> {@code newComponents.apply()} (the
	 * patched {@code ReloadableServerResources} line 174 against the Fabric mixin's
	 * {@code @At("TAIL")}). A listener that reads a data component initialised by
	 * {@code newComponents} therefore sees it uninitialised on Forbric and initialised on
	 * Fabric. That is a real difference in what a listener can observe and it is not fixable
	 * from outside the class; it is reported, once, when this event is first wired.
	 */
	public static final Event<TagsLoaded> TAGS_LOADED = EventFactory.createArrayBacked(TagsLoaded.class, callbacks -> (registries, client) -> {
		for (TagsLoaded callback : callbacks) {
			callback.onTagsLoaded(registries, client);
		}
	});

	@FunctionalInterface
	public interface TagsLoaded {
		/**
		 * @param registries Up-to-date registries from which the tags can be retrieved.
		 * @param client True if the client just received a sync packet, false if the server just
		 *               (re)loaded the tags.
		 */
		void onTagsLoaded(RegistryAccess registries, boolean client);
	}
}
