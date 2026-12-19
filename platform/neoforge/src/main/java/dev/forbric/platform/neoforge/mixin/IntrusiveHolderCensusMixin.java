package dev.forbric.platform.neoforge.mixin;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;

import dev.forbric.platform.neoforge.fabric.RegistryHolderCensus;

/**
 * Names the objects behind {@code Some intrusive holders were not registered}.
 *
 * <p>Opt-in only: both handlers return immediately unless {@code -Dforbric.registryCensus=true}.
 * No mod, registry or value is special-cased; the census prints the registry's own key, the value's
 * class and the construction stack. See {@link RegistryHolderCensus}.
 */
@Mixin(MappedRegistry.class)
public class IntrusiveHolderCensusMixin {

    @Shadow
    private Map<Object, Object> unregisteredIntrusiveHolders;

    @Inject(method = "createIntrusiveHolder(Ljava/lang/Object;)Lnet/minecraft/core/Holder$Reference;",
            at = @At("RETURN"))
    private void forbric$censusIntrusiveHolder(Object value, CallbackInfoReturnable<Object> cir) {
        if (RegistryHolderCensus.enabled()) {
            RegistryHolderCensus.created(this, value, cir.getReturnValue());
        }
    }

    @Inject(method = "freeze()Lnet/minecraft/core/Registry;", at = @At("HEAD"))
    private void forbric$censusBeforeFreeze(CallbackInfoReturnable<Registry<?>> cir) {
        if (RegistryHolderCensus.enabled()) {
            RegistryHolderCensus.reportAtFreeze(this, unregisteredIntrusiveHolders);
        }
    }
}
