package net.fabricmc.fabric.mixin.event.interaction.client;

import java.lang.reflect.Field;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;

/**
 * Fires {@link ClientPreAttackCallback#EVENT} where the client decides to attack, and lets a listener veto it.
 *
 * <h2>Why these anchors</h2>
 * Upstream fires from inside {@code Minecraft.handleKeybinds}, at an {@code INVOKE LocalPlayer.isUsingItem} that
 * does not exist in 26.2 (javap: no such call in that method). The two places that actually decide "the player is
 * attacking" are {@code startAttack} (a click) and {@code continueAttack} (held / block breaking), and both are
 * methods on {@code Minecraft} with the player already available.
 *
 * <h2>Why reflection and not a {@code @Accessor} mixin</h2>
 * A first version read the press counter through a separate {@code @Accessor} interface mixin on the
 * client-only {@code KeyMapping}, and the dedicated-server run then lost EVERY event of this module - measured,
 * twice: with the accessor the server reported every interaction event missing, without it the server passed.
 * A client-only accessor mixin must therefore not appear in a config a server can see; reading the field
 * reflectively keeps the client mixin count at one and costs nothing, because this code only ever runs on a
 * client.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void forbric$preAttackClick(CallbackInfoReturnable<Boolean> cir) {
        Minecraft client = (Minecraft) (Object) this;

        if (client.player == null) {
            return;
        }

        if (!ClientPreAttackCallback.EVENT.invoker()
                .onClientPlayerPreAttack(client, client.player, clickCount(client))) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
    private void forbric$preAttackHold(boolean breaking, CallbackInfo ci) {
        Minecraft client = (Minecraft) (Object) this;

        if (client.player == null) {
            return;
        }

        if (!ClientPreAttackCallback.EVENT.invoker()
                .onClientPlayerPreAttack(client, client.player, clickCount(client))) {
            ci.cancel();
        }
    }

    private static int clickCount(Minecraft client) {
        try {
            Field field = KeyMapping.class.getDeclaredField("clickCount");
            field.setAccessible(true);
            return field.getInt(client.options.keyAttack);
        } catch (ReflectiveOperationException e) {
            return 0;
        }
    }
}