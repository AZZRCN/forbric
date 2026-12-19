package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;

import dev.forbric.platform.neoforge.fabric.BlockStateIdTable;

/**
 * Rebuilds the block-state id table after every bake of the BLOCK registry.
 *
 * <h2>Why TAIL of {@code freeze}, and why this is one hook rather than several</h2>
 * {@code MappedRegistry.freeze()} ends with {@code bakeCallbacks.forEach(onBake)}; NeoForge's own
 * {@code BlockCallbacks.onBake} is one of those and it is what seeds {@code Block.BLOCK_STATE_REGISTRY} -
 * by appending every state of the BLOCK registry again, with no check for states it has already mapped.
 * The TAIL of {@code freeze} is therefore the one place that is after that seeding for <b>every</b> path
 * that can bake this registry: vanilla's {@code Bootstrap.bootStrap()}, NeoForge's
 * {@code GameData.freezeData()}, Forbric's {@code BuiltInRegistryWindow} re-closing (which runs once per
 * Fabric entrypoint drive), {@code RegistryManager.applySnapshot}, and the client anchor's own
 * {@code BuiltInRegistries.bootStrap()}. Hooking each caller instead would be a list of call sites to keep
 * in step; hooking the registry's own freeze covers them all, including future ones.
 *
 * <p>The rebuild itself is in {@link BlockStateIdTable} and touches nothing but that one map: the
 * registries, their contents and their order are all left to the host.
 */
@Mixin(MappedRegistry.class)
public class BlockStateIdTableMixin {

	@Inject(method = "freeze()Lnet/minecraft/core/Registry;", at = @At("TAIL"))
	private void forbric$rebuildBlockStateIds(CallbackInfoReturnable<Registry<?>> cir) {
		if ((Object) this == BuiltInRegistries.BLOCK) {
			BlockStateIdTable.rebuildFromRegistry();
		}
	}
}
