package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.forbric.platform.neoforge.fabric.BuiltInRegistryWindow;

/**
 * Fabric mods may register built-in entries from mixins into {@code BuiltInRegistries.bootStrap}
 * (RRV does this for fluid items). NeoForge has already frozen the registries by the time that
 * method runs, whereas Fabric leaves them writable through bootstrap. Open the same registry
 * window Forbric uses for Fabric entrypoints and close it at RETURN.
 */
@Mixin(targets = "net.minecraft.core.registries.BuiltInRegistries")
public abstract class BuiltInRegistriesBootstrapMixin {

    @Inject(method = "bootStrap", at = @At("HEAD"))
    private static void forbric$openRegistryWindow(CallbackInfo ci) {
        BuiltInRegistryWindow.openForBootstrap();
    }

    @Inject(method = "bootStrap", at = @At("RETURN"))
    private static void forbric$closeRegistryWindow(CallbackInfo ci) {
        BuiltInRegistryWindow.closeAfterBootstrap();
    }

    /**
     * The body's own {@code freeze()} is where the host's unregistered-holder check throws, so a
     * leak created by a mod hook inside the bootstrap body has to be removed here, before the
     * check - the RETURN close is too late.
     */
    @Inject(method = "freeze()V", at = @At("HEAD"))
    private static void forbric$sweepLeakedHolders(CallbackInfo ci) {
        BuiltInRegistryWindow.sweepBeforeBootstrapFreeze();
    }
}
