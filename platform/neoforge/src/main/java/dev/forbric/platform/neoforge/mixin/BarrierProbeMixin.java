package dev.forbric.platform.neoforge.mixin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.PreparableReloadListener.PreparationBarrier;
import net.minecraft.server.packs.resources.SimpleReloadInstance;

import dev.forbric.platform.neoforge.probe.ProbeCounters;

/**
 * Counts resource-reload barriers created versus actually waited on.
 *
 * <p>The reload chain only advances when a listener calls {@code PreparationBarrier.wait(value)}; one
 * listener that skips it stalls the chain with no error and no busy thread, which is exactly the stall
 * being chased. Barrier creation is counted at the factory's head; waits are counted by wrapping the
 * barrier this factory returns, because the real implementation is an anonymous class that Mixin cannot
 * target directly.
 */
@Mixin(SimpleReloadInstance.class)
public abstract class BarrierProbeMixin {

    @Inject(method = "createBarrierForListener", at = @At("HEAD"))
    private void forbric$probeBarrier(PreparableReloadListener listener, CompletableFuture<?> future,
            Executor executor, CallbackInfoReturnable<?> cir) {
        int n = ProbeCounters.BARRIERS_CREATED.incrementAndGet();
        System.out.println("[Forbric] BARRIER-CREATE #" + n + " " + listener.getClass().getName());
    }

    @ModifyReturnValue(method = "createBarrierForListener", at = @At("RETURN"))
    private PreparationBarrier forbric$wrapBarrier(PreparationBarrier original) {
        if (original == null) {
            return null;
        }
        return new PreparationBarrier() {
            @Override
            public <T> CompletableFuture<T> wait(T value) {
                int n = ProbeCounters.BARRIERS_WAITED.incrementAndGet();
                System.out.println("[Forbric] BARRIER-WAIT #" + n);
                return original.wait(value);
            }
        };
    }
}
