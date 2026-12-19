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

package net.fabricmc.fabric.impl.menu;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.registry.RegistryEntryAddedCallback;
import net.fabricmc.fabric.api.menu.v1.ExtendedMenuProvider;
import net.fabricmc.fabric.api.menu.v1.ExtendedMenuType;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;

/**
 * Upstream's own class, transcribed with the edits listed below and otherwise character for
 * character. It is the server half of {@code fabric-menu-api-v1}: it owns the
 * {@code fabric-menu-api-v1:open_screen} payload and the {@code CODEC_BY_ID} map.
 *
 * <h2>The edits, each with its reason</h2>
 *
 * <ol>
 *   <li>{@link #codecById(Identifier)} is added and used by {@link #sendOpenPacket}. Upstream reads
 *       {@code CODEC_BY_ID.get(id)} inline. The map and its contents are unchanged; the seam exists
 *       because the map is populated once, at {@code onInitialize}, and is then read by this module
 *       <b>and directly by cyclopscore</b>, so "the table was never populated" is the one failure of
 *       this class that is otherwise silent. A miss raises the same
 *       {@code NullPointerException} with the same message upstream's
 *       {@code Objects.requireNonNull} raises.</li>
 *   <li>{@link #populatedCodecCount()} and {@link #decodeCount()} are added so this module's install
 *       guard and the acceptance drive can read what this class actually did, rather than inferring
 *       it from the map's size at a moment of their choosing.</li>
 *   <li>{@code forEachEntry}'s {@code RegistryEntryAddedCallback} import resolves to
 *       {@code fabric-registry-sync-v0}'s published type, which this module now DECLARES as a
 *       dependency. It was previously borrowed: this module shipped its own three-member copy of that
 *       type, recorded under {@code custom.forbric:native.borrowed-from}, because Forbric had not
 *       implemented that module. It has now. Keeping the copy would have been fatal rather than
 *       untidy - two top-level mod jars claiming {@code net.fabricmc.fabric.api.event.registry} are a
 *       JPMS split package, and dev.forbric.bootstrap.SplitPackagePlan repairs overlaps only WITHIN
 *       one mod and its nested jars. {@code OpenScreenPayload.fromBuf} keeps upstream's inline map
 *       read, because a decode must not throw for an unknown id: upstream returns a payload with a
 *       {@code null} codec and the client logs "Unknown menu ID", and that is the behaviour kept.</li>
 * </ol>
 *
 * <p>The record, the wire format, the payload id and {@code CODEC_BY_ID}'s declared type are
 * upstream's to the character. cyclopscore reads that field directly and its static type is part of
 * this module's contract.
 */
public final class Networking implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-menu-api-v1/server");

	// [Packet format]
	// typeId: identifier
	// containerId: varInt
	// title: text
	// customData: buf
	public static final Identifier OPEN_ID = Identifier.fromNamespaceAndPath("fabric-menu-api-v1", "open_screen");
	public static final Map<Identifier, StreamCodec<? super RegistryFriendlyByteBuf, ?>> CODEC_BY_ID = new HashMap<>();

	/** How many extended menu types this class has put a codec in {@link #CODEC_BY_ID} for. */
	private static volatile int populatedCodecCount;

	/** How many times {@link OpenScreenPayload#fromBuf} was asked for a codec. */
	private static volatile int decodeCount;

	/**
	 * Opens an extended menu by sending a custom packet to the client.
	 *
	 * @param player  the player
	 * @param factory the menu factory
	 * @param menu the menu instance
	 * @param containerId  the container ID
	 */
	@SuppressWarnings("unchecked")
	public static <D> void sendOpenPacket(ServerPlayer player, ExtendedMenuProvider<D> factory, AbstractContainerMenu menu, int containerId) {
		Objects.requireNonNull(player, "player is null");
		Objects.requireNonNull(factory, "factory is null");
		Objects.requireNonNull(menu, "menu is null");

		Identifier typeId = BuiltInRegistries.MENU.getKey(menu.getType());

		if (typeId == null) {
			LOGGER.warn("Trying to open unregistered menu {}", menu);
			return;
		}

		StreamCodec<RegistryFriendlyByteBuf, D> codec = (StreamCodec<RegistryFriendlyByteBuf, D>) codecById(typeId);
		D data = factory.getScreenOpeningData(player);

		ServerPlayNetworking.send(player, new OpenScreenPayload<>(typeId, containerId, factory.getDisplayName(), codec, data));
	}

	@Override
	public void onInitialize() {
		PayloadTypeRegistry.clientboundPlay().register(OpenScreenPayload.ID, OpenScreenPayload.CODEC);

		forEachEntry(BuiltInRegistries.MENU, (type, id) -> {
			if (type instanceof ExtendedMenuType<?, ?> extended) {
				CODEC_BY_ID.put(id, extended.getStreamCodec());
				populatedCodecCount++;
			}
		});

		NativeBootstrap.reportCodecTable(BuiltInRegistries.MENU.size(), populatedCodecCount);
	}

	// Calls the consumer for each holder that has been registered or will be registered.
	private static <T> void forEachEntry(Registry<T> registry, BiConsumer<T, Identifier> consumer) {
		for (T type : registry) {
			consumer.accept(type, registry.getKey(type));
		}

		RegistryEntryAddedCallback.event(registry).register((rawId, id, type) -> {
			consumer.accept(type, id);
		});
	}

	/**
	 * The one guarded read of the codec table.
	 *
	 * <p>Misses throw, and they must: upstream's own {@code Objects.requireNonNull(id, supplier)}
	 * does the same, and a miss means an {@code ExtendedMenuType} was opened whose type is not in
	 * {@code BuiltInRegistries.MENU} — a mod that never registered it. The message names the id so
	 * the failure identifies the menu rather than a line number.
	 */
	public static StreamCodec<? super RegistryFriendlyByteBuf, ?> codecById(Identifier typeId) {
		return Objects.requireNonNull(CODEC_BY_ID.get(typeId), () -> "Codec for " + typeId + " is not registered!");
	}

	/** Read by the install guard: how many extended menu types were in the table when P09 ran. */
	public static int populatedCodecCount() {
		return populatedCodecCount;
	}

	/** Read by the install guard: how many decodes asked this class for a codec. */
	public static int decodeCount() {
		return decodeCount;
	}

	public record OpenScreenPayload<D>(Identifier identifier, int containerId, Component title, StreamCodec<RegistryFriendlyByteBuf, D> innerCodec, D data) implements CustomPacketPayload {
		public static final StreamCodec<RegistryFriendlyByteBuf, OpenScreenPayload<?>> CODEC = CustomPacketPayload.codec(OpenScreenPayload::write, OpenScreenPayload::fromBuf);
		public static final CustomPacketPayload.Type<OpenScreenPayload<?>> ID = new Type<>(OPEN_ID);

		@SuppressWarnings("unchecked")
		private static <D> OpenScreenPayload<D> fromBuf(RegistryFriendlyByteBuf buf) {
			Identifier id = buf.readIdentifier();
			StreamCodec<RegistryFriendlyByteBuf, D> codec = (StreamCodec<RegistryFriendlyByteBuf, D>) CODEC_BY_ID.get(id);
			decodeCount++;

			return new OpenScreenPayload<>(id, buf.readByte(), ComponentSerialization.STREAM_CODEC.decode(buf), codec, codec == null ? null : codec.decode(buf));
		}

		private void write(RegistryFriendlyByteBuf buf) {
			buf.writeIdentifier(this.identifier);
			buf.writeByte(this.containerId);
			ComponentSerialization.STREAM_CODEC.encode(buf, this.title);
			this.innerCodec.encode(buf, this.data);
		}

		@Override
		public Type<? extends CustomPacketPayload> type() {
			return ID;
		}
	}
}
