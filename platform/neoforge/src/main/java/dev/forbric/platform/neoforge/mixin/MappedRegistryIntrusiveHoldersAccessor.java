package dev.forbric.platform.neoforge.mixin;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.core.MappedRegistry;

/**
 * The field {@code MappedRegistry.freeze()} itself checks: the values whose intrusive holder was
 * created but never bound, i.e. objects that were constructed without ever being registered.
 *
 * <p>Used by {@code BuiltInRegistryWindow} to complete its own contract ("a Fabric entrypoint that
 * throws does not abort the launch") on the registry side: an entrypoint that throws after
 * constructing objects leaves those holders behind, and the close would otherwise be unable to
 * re-freeze the registries. The accessor is the same shape the Fabric API module already uses for
 * {@code isFrozen()} - no reflection and no access transformer.
 */
@Mixin(MappedRegistry.class)
public interface MappedRegistryIntrusiveHoldersAccessor {

    @Accessor("unregisteredIntrusiveHolders")
    Map<Object, Object> forbric$unregisteredIntrusiveHolders();
}
