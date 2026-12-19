package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;

import dev.forbric.platform.neoforge.fabric.LateBuiltInRegistryWrite;

/**
 * Runs before {@code MappedRegistry.register(int, ResourceKey, T, RegistrationInfo)} and, when the
 * registry is frozen, offers the write to {@link LateBuiltInRegistryWrite#admit}.
 *
 * <p>Why the {@code register} entry point and not {@code validateWrite}: the decision needs the
 * <b>key</b> (to name the admission) and it needs to unfreeze the registry <b>before</b>
 * {@code register} calls {@code validateWrite}, which is the first thing it does. Injecting at HEAD
 * of {@code register} is the one point where both are true. The helper re-checks every condition
 * itself, so a healthy process is untouched: it returns {@code false} and vanilla throws exactly as
 * before.
 */
@Mixin(MappedRegistry.class)
public abstract class LateBuiltInRegistryWriteMixin {

    @Shadow
    private boolean frozen;

    @Inject(
            method = "register(ILnet/minecraft/resources/ResourceKey;Ljava/lang/Object;"
                    + "Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;",
            at = @At("HEAD"))
    private void forbric$admitLateBuiltInWrite(int id, ResourceKey<?> key, Object value,
            RegistrationInfo registrationInfo, CallbackInfoReturnable<Holder.Reference<?>> cir) {
        if (this.frozen) {
            LateBuiltInRegistryWrite.admit((MappedRegistry<?>) (Object) this, key);
        }
    }
}
