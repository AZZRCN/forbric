package net.fabricmc.fabric.api.entity;

import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.Collections;

import com.mojang.authlib.GameProfile;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.scores.PlayerTeam;

import net.fabricmc.fabric.impl.event.interaction.FakePlayerPacketListener;

/**
 * A "fake player" is a {@link ServerPlayer} that is not a human player. They are typically used to
 * automatically perform player actions such as placing blocks.
 *
 * <p>The easiest way to obtain a fake player is with {@link FakePlayer#get(ServerLevel)} or
 * {@link FakePlayer#get(ServerLevel, GameProfile)}. It is also possible to create a subclass for
 * more control over the fake player's behavior.
 *
 * <p>For good inter-mod compatibility, fake players should have the UUID of their owning (human)
 * player. They should still have a different name to ensure the {@link GameProfile} is different.
 * For example:
 * <pre>{@code
 * UUID humanPlayerUuid = ...;
 * String humanPlayerName = ...;
 * GameProfile fakeProfile = new GameProfile(humanPlayerUuid, "[Block Breaker of " + humanPlayerName + "]");
 * }</pre>
 * If a fake player does not belong to a specific player, the {@link #DEFAULT_UUID default UUID}
 * should be used.
 *
 * <p>Fake players try to behave like regular {@link ServerPlayer} objects to a reasonable extent.
 * In some edge cases, or for gameplay considerations, it might be necessary to check whether a
 * {@link ServerPlayer} is a fake player. This can be done with an {@code instanceof} check:
 * {@code player instanceof FakePlayer}.
 *
 * <h2>Two implementation differences, both consequences of the host</h2>
 * <ol>
 *   <li><b>No Guava.</b> Upstream keeps {@link #FAKE_PLAYER_MAP} in a Guava
 *       {@code MapMaker().weakValues()}. This module uses
 *       {@code Collections.synchronizedMap(new WeakHashMap<>())}, which gives the same
 *       weak-value guarantee — an entry disappears once nothing else references the value — with
 *       no library dependency the host does not already have. The <i>key</i> is held strongly in
 *       both implementations, so both leak a key per (level, profile) pair until the value is
 *       collected; that is upstream's trade and it is kept.</li>
 *   <li><b>{@code FakePlayerPacketListener} does not implement
 *       {@code net.fabricmc.fabric.impl.networking.UntrackedPacketListener}.</b> That marker
 *       interface belongs to {@code fabric-networking-api-v1}, which is not implemented here. Its
 *       only reader is that module's own {@code ServerGamePacketListenerImplMixin}, which does not
 *       exist on this platform, so the marker has no observable effect today. Declaring it would
 *       instead require this module to ship a foreign {@code impl} type and would collide the day
 *       {@code fabric-networking-api-v1} is implemented. This is recorded in the module's
 *       {@code not-reproduced} ledger; when that module arrives, the marker must be added here in
 *       the same change.</li>
 * </ol>
 *
 * <h2>The advancement-tracker hooks are not part of this class</h2>
 * Upstream's {@code PlayerAdvancementsMixin} and {@code ServerPlayerMixin} make fake players skip
 * advancement ownership and force them into survival game mode. Those are mixins into
 * {@code PlayerAdvancements} and {@code ServerPlayer}; this module cannot inject and NeoForge
 * exposes no event at either point, so they are recorded as {@code not-reproduced} rather than
 * approximated. See the module's {@code fabric.mod.json}.
 */
public class FakePlayer extends ServerPlayer {
	/**
	 * Default UUID, for fake players not associated with a specific (human) player.
	 */
	public static final UUID DEFAULT_UUID = UUID.fromString("41C82C87-7AfB-4024-BA57-13D2C99CAE77");
	private static final GameProfile DEFAULT_PROFILE = new GameProfile(DEFAULT_UUID, "[Minecraft]");

	/**
	 * Retrieves a fake player for the specified level, using the {@link #DEFAULT_UUID default UUID}.
	 * This is suitable when the fake player is not associated with a specific (human) player.
	 * Otherwise, the UUID of the owning (human) player should be used (see class javadoc).
	 *
	 * <p>Instances are reused for the same level parameter.
	 *
	 * <p>Caution should be exerted when storing the returned value, as strong references to the
	 * fake player will keep the level loaded.
	 */
	public static FakePlayer get(ServerLevel level) {
		return get(level, DEFAULT_PROFILE);
	}

	/**
	 * Retrieves a fake player for the specified level and game profile. See the class javadoc for
	 * more information on fake player game profiles.
	 *
	 * <p>Instances are reused for the same parameters.
	 *
	 * <p>Caution should be exerted when storing the returned value, as strong references to the
	 * fake player will keep the level loaded.
	 */
	public static FakePlayer get(ServerLevel level, GameProfile profile) {
		Objects.requireNonNull(level, "Level may not be null.");
		Objects.requireNonNull(profile, "Game profile may not be null.");

		return FAKE_PLAYER_MAP.computeIfAbsent(new FakePlayerKey(level, profile), key -> new FakePlayer(key.level, key.profile));
	}

	private record FakePlayerKey(ServerLevel level, GameProfile profile) { }
	private static final Map<FakePlayerKey, FakePlayer> FAKE_PLAYER_MAP =
			Collections.synchronizedMap(new WeakHashMap<>());

	@SuppressWarnings("this-escape")
	protected FakePlayer(ServerLevel level, GameProfile profile) {
		// "this-escape" is upstream's own shape and not a defect being papered over:
		// ServerGamePacketListenerImpl's constructor assigns itself to player.connection, so the
		// listener must be constructed with `this` before this constructor can finish. The
		// superclass constructor has already run and the object is not published to any other
		// thread, so nothing can observe the half-built player.
		super(level.getServer(), level, profile, ClientInformation.createDefault());

		this.connection = new FakePlayerPacketListener(this);
	}

	@Override
	public void tick() { }

	@Override
	public void updateOptions(ClientInformation settings) { }

	@Override
	public void awardStat(Stat<?> stat, int amount) { }

	@Override
	public void resetStat(Stat<?> stat) { }

	@Override
	public boolean isInvulnerableTo(ServerLevel level, DamageSource damageSource) {
		return true;
	}

	@Override
	public PlayerTeam getTeam() {
		// Scoreboard team is checked using the gameprofile name by default, which we don't want.
		return null;
	}

	@Override
	public void startSleeping(BlockPos pos) {
		// Don't lock bed forever.
	}

	@Override
	public boolean startRiding(Entity entity, boolean force, boolean emitEvent) {
		return false;
	}

	@Override
	public void openTextEdit(SignBlockEntity sign, boolean front) { }

	@Override
	public OptionalInt openMenu(MenuProvider factory) {
		return OptionalInt.empty();
	}

	@Override
	public void openHorseInventory(AbstractHorse horse, Container inventory) { }
}
