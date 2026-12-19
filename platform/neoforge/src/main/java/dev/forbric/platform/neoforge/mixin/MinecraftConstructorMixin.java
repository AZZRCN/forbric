package dev.forbric.platform.neoforge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfig;

import dev.forbric.platform.neoforge.fabric.FabricRuntimeHooks;

/**
 * Drives Fabric's {@code ClientModInitializer} entrypoints at the moment Fabric Loader itself does.
 *
 * <h2>Why a mixin, and why exactly this anchor</h2>
 *
 * <p>Fabric Loader does not raise an event for this. Its own patcher inserts the call into
 * {@code Minecraft.<init>} directly - {@code net.fabricmc.loader.impl.game.minecraft.patch.EntrypointPatch},
 * client branch, 1.19.4 and later:
 *
 * <pre>
 *   if (currentThreadNode != null &amp;&amp; VERSION_1_19_4.test(gameVersion)) {
 *       moveBefore(it, currentThreadNode);      // then ALOAD 0 / GETFIELD gameDirectory / ALOAD 0
 *   }                                            //      / INVOKESTATIC Hooks.startClient
 * </pre>
 *
 * <p>{@code currentThreadNode} is the {@code java/lang/Thread.currentThread()} instruction the patch
 * scan found before the "Backend library" log line. In the deployed, patched
 * {@code minecraft-patched-26.2.0.88.jar} that is <b>offset 541</b> of
 * {@code Minecraft.<init>(Lnet/minecraft/client/main/GameConfig;)V} - measured with
 * {@code javap -p -c}, not read from a source file. The next thing the constructor does with that
 * value is {@code putfield gameThread} at 544.
 *
 * <p>NeoForge has no event there. Measured, the whole of {@code Minecraft.<init>} contains exactly
 * five NeoForge calls and all of them are later: {@code ClientModLoader.setupModResourcePacks} at
 * 1553, {@code UnbakedModelParser.init} at 2012, {@code ClientHooks.onRegisterParticleProviders} at
 * 2371, {@code ClientHooks.initClientHooks} at 2881 and {@code ClientModLoader.finish} at 3081. So
 * the only way to be where Fabric is, is to put the call where Fabric puts it.
 *
 * <p>The distance to the next interesting instruction is small and it is the whole point: Sodium's
 * {@code core.MinecraftMixin} injects at {@code DebugScreenEntryList.<init>}, which is
 * <b>offset 576</b> - 35 bytes after this anchor - and reads its own config there. Anything that
 * drives the client entrypoints later than this is later than Sodium's own read.
 *
 * <h2>Failure is loud, by construction</h2>
 *
 * <p>{@code forbric-platform.mixins.json} is {@code "required": true} with
 * {@code injectors.defaultRequire = 1}, so if this anchor ever stops resolving the launch fails
 * rather than silently reverting to the late moment. The handler itself also prints the anchor it
 * fired at, so "the entrypoints were driven" and "the entrypoints were driven HERE" are two
 * separately observable claims.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftConstructorMixin {
    @Inject(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/lang/Thread;currentThread()Ljava/lang/Thread;"))
    private void forbric$driveClientEntrypointsAtFabricAnchor(GameConfig config, CallbackInfo ci) {
        FabricRuntimeHooks.driveClientAtFabricAnchor();
    }
}
