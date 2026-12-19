package net.fabricmc.fabric.api.networking.v1;

import java.util.function.IntSupplier;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import net.fabricmc.fabric.impl.networking.PayloadTypeRegistryImpl;

/**
 * Registration of custom payload <i>types</i>, per direction and per connection phase.
 *
 * <h2>Where the codec actually goes, and what was measured about the timing</h2>
 * Upstream inserts the codec into Minecraft's payload stream codec, which it has made extensible
 * with a mixin. NeoForge's insertion point is {@code NetworkRegistry.register(...)}, which accepts a
 * call only while its {@code setup} flag is false — i.e. before it posts
 * {@code RegisterPayloadHandlersEvent} from {@code NetworkRegistry.setup()}.
 *
 * <p>Reading {@code neoforged.neoforge.internal.CommonModLoader.begin}'s init-task list suggested
 * that task runs before {@code load()}, and that a Fabric mod's {@code onInitialize} — which Forbric
 * drives from {@code FMLCommonSetupEvent} in {@code load()} ({@code FabricRuntimeHooks.onCommonSetup},
 * node P09) — would therefore always arrive too late. <b>The acceptance run measured otherwise.</b>
 * On the deployed NeoForge 26.2.0.88 the module's own entrypoint prints
 * {@code hostRegistrationWindowOpen=true}, FML's {@code runInitTask} does not run that task eagerly,
 * and every registration made at P09 takes the host's public path with no intervention. So the
 * normal case has <b>no divergence at all</b>, and none is reported.
 *
 * <p>The one case that is reported is a registration made <b>later</b> than P09 — from a deferred
 * task, or from a mod that initialises on a different node — where the window has closed. There this
 * module calls the same {@code NetworkRegistry.register} with the host's static lock released for the
 * duration of the call, and says so at runtime. The registration is the host's own, in the host's own
 * maps; only the moment differs. Whichever path is taken, the channel is resolved back through the
 * <b>public</b> {@code NetworkRegistry.getCodec} immediately afterwards and the registration throws
 * if it did not take effect, so a silent no-op is impossible either way.
 *
 * @param <B> the buffer type this registry's protocol uses
 */
public interface PayloadTypeRegistry<B extends FriendlyByteBuf> {

	/**
	 * Register a payload type.
	 *
	 * @return the type paired with the codec, as upstream returns it
	 */
	<T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> register(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec);

	/**
	 * Register a payload type together with the largest payload, in bytes, this channel may carry.
	 */
	<T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, int sizeLimit);

	/**
	 * Register a payload type with a dynamically computed size limit.
	 */
	<T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, IntSupplier sizeLimit);

	static PayloadTypeRegistry<FriendlyByteBuf> serverboundConfiguration() {
		return PayloadTypeRegistryImpl.serverboundConfiguration();
	}

	static PayloadTypeRegistry<FriendlyByteBuf> clientboundConfiguration() {
		return PayloadTypeRegistryImpl.clientboundConfiguration();
	}

	static PayloadTypeRegistry<RegistryFriendlyByteBuf> serverboundPlay() {
		return PayloadTypeRegistryImpl.serverboundPlay();
	}

	static PayloadTypeRegistry<RegistryFriendlyByteBuf> clientboundPlay() {
		return PayloadTypeRegistryImpl.clientboundPlay();
	}
}
