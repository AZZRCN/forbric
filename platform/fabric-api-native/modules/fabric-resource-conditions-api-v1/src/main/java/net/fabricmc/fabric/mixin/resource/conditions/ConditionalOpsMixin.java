package net.fabricmc.fabric.mixin.resource.conditions;

import java.util.Optional;

import com.mojang.serialization.Codec;

import net.fabricmc.fabric.impl.resource.conditions.FabricConditionCodec;
import net.neoforged.neoforge.common.conditions.ConditionalOps;
import net.neoforged.neoforge.common.conditions.WithConditions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The single point at which this module makes the host consult {@code fabric:load_conditions}.
 *
 * <h2>Why one injection point is enough</h2>
 *
 * <p>Upstream Fabric needs eight mixins because its conditional-loading logic has to be inserted
 * into eight different Minecraft methods. NeoForge 26.2 has already inserted <b>its own</b>
 * conditional-loading logic into those same methods, and every one of them obtains its codec from
 * one static factory:
 *
 * <pre>
 *   SimpleJsonResourceReloadListener.scanDirectory           -&gt; createConditionalCodec(codec)
 *   SimpleJsonResourceReloadListener.scanDirectoryWithModifier -&gt; createConditionalCodec(codec)
 *   RegistryLoadTask.PendingRegistration.loadFromResource    -&gt; createConditionalCodec(decodeOnly(decoder))
 *   LootDataType                                             -&gt; createConditionalCodec(codec)
 *   OverlayMetadataSection (per overlay entry)               -&gt; decodeListWithElementConditions -&gt; createConditionalCodec
 *   Recipe / Advancement                                     -&gt; createConditionalCodecWithConditions(codec)
 * </pre>
 *
 * <p>and <b>all</b> of those funnel into
 * {@code createConditionalCodecWithConditions(Codec, String)}. Injecting at its return therefore
 * reaches every place upstream's mixins reach, including
 * {@code RegistryLoadTask.PendingRegistration.loadFromResource} - which is the one upstream mixin
 * that <b>cannot</b> be reproduced: NeoForge's own patch moved the {@code Decoder.parse} call it
 * injects at into {@code ConditionalOps}, so upstream's selector resolves zero times in the
 * deployed game and its {@code required: true} config is a fatal launch failure.
 *
 * <p>The wrap is a pass-through for every key other than the host's own, so NeoForge's own
 * conditional loading is untouched: a file using {@code neoforge:conditions} behaves exactly as it
 * did before this module was installed.
 *
 * <h2>What happens if this does not apply</h2>
 *
 * <p>The config is {@code required: true} with {@code injectors.defaultRequire = 1}, so a target
 * that moved fails the launch loudly rather than silently. And because a launch failure is not the
 * only way this can go wrong - a mixin that applies but wraps the wrong thing would leave
 * {@code fabric:load_conditions} silently ignored - the module also asserts at install time that the
 * factory it just called really does honour the key, and throws by name if it does not. See
 * {@link net.fabricmc.fabric.impl.resource.conditions.ResourceConditionsDivergences#verifyHostConsultation()}.
 */
@Mixin(ConditionalOps.class)
public class ConditionalOpsMixin {

	@Inject(
			method = "createConditionalCodecWithConditions(Lcom/mojang/serialization/Codec;Ljava/lang/String;)Lcom/mojang/serialization/Codec;",
			at = @At("RETURN"),
			cancellable = true
	)
	private static <T> void forbric$honourFabricLoadConditions(Codec<T> ownerCodec, String conditionalsKey,
			CallbackInfoReturnable<Codec<Optional<WithConditions<T>>>> cir) {
		cir.setReturnValue(FabricConditionCodec.wrap(ownerCodec, conditionalsKey, cir.getReturnValue()));
	}
}
