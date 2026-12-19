package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderers;
import net.minecraft.world.level.block.entity.BlockEntityType;

import dev.forbric.platform.neoforge.fabric.FabricBridge;

/**
 * Refuses a block-entity renderer whose block-entity type is not in the registry.
 *
 * <p>This is the client half of the same decision {@code BuiltInRegistryWindow} makes on the registry
 * side: Forbric continues after a Fabric entrypoint throws, and an entrypoint that threw after
 * <em>constructing</em> objects but before <em>registering</em> them leaves those objects out of every
 * registry. A mod's <b>client</b> entrypoint can still succeed and register a renderer for such an
 * object (the two entrypoints are independent), and the provider map then holds a type whose
 * {@code builtInRegistryHolder()} is unbound.
 *
 * <p>The failure is real and measured 2026-12-06 on {@code my-biome-is-so-beautiful}: the client's
 * first resource reload died in
 * {@code EntityModelFeatures -> UEntityTypes.getSpecifiedModel -> Holder.Reference.unwrapKey} with
 * {@code IllegalStateException: Trying to access unbound value '...ExtendedBlockEntityType@...' from
 * registry ... block_entity_type}, so {@code Minecraft.abortResourcePackRecovery} put the title screen
 * up and vanilla quick-play was never reached. A renderer for a type that is not in the registry can
 * never be used - no block can produce that block-entity type - so dropping it at registration is
 * the observable outcome of the half-initialised mod, not a suppression of a working feature.
 *
 * <p>Gated exactly like the registry sweep: it acts only when
 * {@link FabricBridge#failureCount()} is positive, so a healthy process keeps vanilla's registration
 * contract and any genuinely duplicate registration still fails loudly.
 */
@Mixin(BlockEntityRenderers.class)
public abstract class UnregisteredBlockEntityRendererMixin {

    @Inject(method = "register", at = @At("HEAD"), cancellable = true)
    private static void forbric$skipUnregisteredType(BlockEntityType<?> type,
            BlockEntityRendererProvider<?, ?> provider, CallbackInfo ci) {
        int failures;
        try {
            failures = FabricBridge.get().failureCount();
        } catch (Throwable bridgeNotReady) {
            // A vanilla registration that happens before Forbric installs its runtime is a normal
            // launch: there is no failed-entrypoint decision to apply yet, so leave it alone.
            return;
        }
        if (failures <= 0) {
            return;
        }
        try {
            type.builtInRegistryHolder().unwrapKey();
        } catch (IllegalStateException unbound) {
            ci.cancel();
            System.out.println("[Forbric] FORBRIC-RENDERER-SKIP block-entity-type="
                    + type.getClass().getName()
                    + " reason=unregistered -- a Fabric entrypoint failed after constructing this type and"
                    + " before registering it; a renderer for a type no block can produce is dropped");
        }
    }
}
