/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.mixin.client.sound;

import java.util.concurrent.CompletableFuture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundBufferLibrary;
import net.minecraft.client.sounds.SoundEngine;

import net.fabricmc.fabric.api.client.sound.v1.FabricSoundInstance;

/**
 * Forbric native reimplementation of upstream's {@code SoundEngineMixin}.
 *
 * <p><b>This is the ONE source file in this module that is NOT upstream's text, and the reason is
 * measured rather than stylistic.</b> Upstream's {@code @At} target is
 *
 * <pre>{@code
 * Lnet/minecraft/client/sounds/SoundBufferLibrary;getStream(Lnet/minecraft/resources/Identifier;Z)Ljava/util/concurrent/CompletableFuture;
 * }</pre>
 *
 * <p>and that instruction does not occur anywhere in the deployed
 * {@code minecraft-patched-26.2.0.88} {@code SoundEngine.play(SoundInstance)}. It occurs exactly once
 * in the pre-NeoForge (NeoForm {@code preProcessJar}) Minecraft, so the displacement is NeoForge's
 * and not vanilla's: measured with the repository's own {@code MixinScope}, upstream's injector is
 * {@code LOST fatal=yes} with the note
 * <i>"at target present 1x in vanilla inside the slice, 0x in NeoForge-patched Minecraft"</i>.
 * Because this module's config is {@code required: true} with {@code injectors.defaultRequire = 1},
 * that loss is a HARD client launch failure rather than a silent one - the module exactly as
 * upstream ships it cannot be loaded on this host at all.
 *
 * <p>What NeoForge did is visible in the sources it ships
 * ({@code minecraft-patched-26.2.0.88-sources.jar}, {@code SoundInstance.java}:57-60):
 *
 * <pre>{@code
 * // Neo: Allow SoundInstances to change source of audio stream if needed
 * default CompletableFuture<AudioStream> getStream(SoundBufferLibrary soundBuffers, Sound sound, boolean looping) {
 *     return soundBuffers.getStream(sound.getPath(), looping);
 * }
 * }</pre>
 *
 * <p>and the call site inside {@code SoundEngine.play} was rewritten to use it
 * ({@code SoundEngine.java}:444): {@code soundinstance.getStream(this.soundBuffers, sound, isLooping)}.
 * NeoForge has therefore ALREADY introduced the extension point this module exists to provide, one
 * indirection earlier and on the {@code SoundInstance} receiver.
 *
 * <p>The reconciliation is a strictly-shorter path to the SAME observable behaviour: redirect the
 * call NeoForge actually emits, and send it through the interface method this module publishes.
 * {@code FabricSoundInstance.getAudioStream} reaches every {@code SoundInstance} because this module
 * injects that interface into {@code SoundInstance} (classtweaker {@code transitive-inject-interface}
 * plus {@code SoundInstanceMixin}); its own default body
 * ({@code library.getStream(id, repeatInstantly)}) is byte-for-byte the body of NeoForge's default
 * {@code SoundInstance.getStream}. A mod that overrides nothing observes exactly what NeoForge's own
 * default would have done; a mod that overrides {@code getAudioStream} - the published Fabric
 * contract, and what upstream's own testmod ({@code SineSound}) does - is now reached on the
 * streaming path.
 *
 * <p>The redirect names ONE instruction rather than replacing the whole of {@code play} with an
 * {@code @Overwrite} or a {@code @ModifyReturnValue}: a whole-method rewrite would silently take
 * ownership of NeoForge's own handling of the same call, and this module's contract is only "the
 * audio stream this instance asks for is the one it gets".
 *
 * <h2>The handler's parameter ORDER, which is the one thing Mixin refuses at apply time</h2>
 *
 * <p>Redirecting an {@code INVOKE} that has a RECEIVER (here {@code SoundInstance}) makes Mixin
 * place that receiver FIRST in the handler's parameter list, ahead of the redirected call's own
 * arguments - {@code RedirectInjector.validateParams} names it "unexpected argument type ... at
 * index 0". The first version of this file was written with the arguments in the order {@code @At}
 * spells them ({@code library, sound, looping}, then the outer method's {@code SoundInstance}) and
 * the client crashed on the FIRST live launch with
 *
 * <pre>{@code
 * InvalidInjectionException: @Redirect handler method SoundEngine::getStream ... has an invalid
 * signature. Found unexpected argument type SoundBufferLibrary at index 0, expected SoundInstance.
 * Handler signature: (SoundBufferLibrary, Sound, boolean, SoundInstance)CompletableFuture
 * Expected signature: (SoundInstance, SoundBufferLibrary, Sound, boolean)CompletableFuture
 * }</pre>
 *
 * <p>which is recorded here rather than quietly fixed, because NOTHING STATIC IN THIS PROJECT
 * CATCHES IT: MixinScope resolves the injector (it is {@code OK} for both the broken and the fixed
 * handler, because it resolves instructions and not handler arity - the project's own note that
 * {@code @WrapOperation} handler arity is unchecked statically applies to {@code @Redirect} too),
 * and ContractCheck's SS-CC-5 asserts the selector string, the {@code @At} target and the handler's
 * BODY. The handler's DESCRIPTOR is now asserted as well, by SS-CC-5b, against the shape Mixin's
 * own error message states. The live client is what proved the order.
 */
@Mixin(SoundEngine.class)
public class SoundEngineMixin {
	@Redirect(
			method = "play(Lnet/minecraft/client/resources/sounds/SoundInstance;)Lnet/minecraft/client/sounds/SoundEngine$PlayResult;",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/client/resources/sounds/SoundInstance;getStream(Lnet/minecraft/client/sounds/SoundBufferLibrary;Lnet/minecraft/client/resources/sounds/Sound;Z)Ljava/util/concurrent/CompletableFuture;"
			)
	)
	private CompletableFuture<?> getStream(SoundInstance instance, SoundBufferLibrary library, Sound sound,
			boolean looping) {
		return ((FabricSoundInstance) instance).getAudioStream(library, sound.getPath(), looping);
	}
}
