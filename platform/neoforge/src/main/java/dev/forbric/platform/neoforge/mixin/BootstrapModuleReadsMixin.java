package dev.forbric.platform.neoforge.mixin;

import java.lang.Module;
import java.lang.ModuleLayer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds JPMS read edges from the {@code minecraft} module to Fabric API modules before vanilla
 * bootstrap defines blocks. Mixin merges this method into {@code net.minecraft.server.Bootstrap},
 * so the JVM sees {@code minecraft} as the caller of {@link Module#addReads(Module)}.
 *
 * <p>FML does not turn every Fabric mod dependency into a JPMS read edge. Without this, a mixin
 * handler merged into a Minecraft class can reference a Fabric API type that exists in a resolved
 * module but is not readable from {@code minecraft}. The module names are discovered from the live
 * layer; no mod id, pack id, or class name is special-cased.
 */
@Mixin(targets = "net.minecraft.server.Bootstrap")
public abstract class BootstrapModuleReadsMixin {

    @Inject(method = "bootStrap", at = @At("HEAD"))
    private static void forbric$addFabricModuleReads(CallbackInfo ci) {
        try {
            Module minecraft = BootstrapModuleReadsMixin.class.getModule();
            // The mixin class is loaded by the Fabric/game-layer loader, so its module is not the
            // target module. Use the target class's module directly.
            minecraft = net.minecraft.server.Bootstrap.class.getModule();
            ModuleLayer layer = minecraft.getLayer();
            if (layer == null) {
                return;
            }
            int added = 0;
            for (Module module : layer.modules()) {
                String name = module.getName();
                if (name.startsWith("fabric_") || name.startsWith("fabric-")) {
                    minecraft.addReads(module);
                    added++;
                }
            }
            System.out.println("[Forbric]   module-reads: minecraft reads " + added
                    + " Fabric API module(s)");
        } catch (Throwable t) {
            System.out.println("[Forbric]   module-reads: unavailable (" + t + ")");
        }
    }
}
