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

package net.fabricmc.fabric.api.entity.event.v1;

import org.jspecify.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.util.EventResult;
import net.fabricmc.fabric.impl.entity.event.UnwiredEvent;

/**
 * Events about the sleep of {@linkplain LivingEntity living entities}.
 *
 * <p>These events can be categorized into three groups:
 * <ol>
 * <li>Simple listeners: {@link #START_SLEEPING} and {@link #STOP_SLEEPING}</li>
 * <li>Predicates: {@link #ALLOW_BED}, {@link #ALLOW_RESETTING_TIME},
 * {@link #ALLOW_NEARBY_MONSTERS}, {@link #ALLOW_SETTING_SPAWN} and {@link #ALLOW_SLEEPING}
 *
 * <p><b>Note:</b> Only the {@link #ALLOW_BED} event applies to non-player entities.</li>
 * <li>Modifiers: {@link #MODIFY_SLEEPING_DIRECTION}, {@link #SET_BED_OCCUPATION_STATE}
 * and {@link #MODIFY_WAKE_UP_POSITION}</li>
 * </ol>
 *
 * <p>Sleep events are useful for making custom bed blocks that do not extend {@link net.minecraft.world.level.block.BedBlock}.
 * Custom beds generally only need a custom {@link #ALLOW_BED} checker and a {@link #MODIFY_SLEEPING_DIRECTION} callback,
 * but the other events might be useful as well.
 *
 * <h2>Forbric: which of these fire on this host, and from where</h2>
 * <table border="1">
 *   <caption>Fabric sleep event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>exact?</th></tr>
 *   <tr><td>{@link #ALLOW_SLEEPING}</td><td>{@code CanPlayerSleepEvent}</td>
 *       <td><b>nearly</b> - fires once after the vanilla checks rather than at the head of
 *       {@code Player.startSleepInBed}, which on a ServerPlayer is only reached after those checks
 *       have passed, so it also fires for a sleep vanilla has already refused</td></tr>
 *   <tr><td>{@link #ALLOW_NEARBY_MONSTERS}</td><td>{@code CanPlayerSleepEvent}, driven off its
 *       {@code getVanillaProblem()}</td><td><b>no</b> - same occasion, later moment</td></tr>
 *   <tr><td>{@link #STOP_SLEEPING}</td><td>{@code PlayerWakeUpEvent}</td>
 *       <td><b>nearly</b> - players only; a non-player {@code LivingEntity.stopSleeping} has no host
 *       hook</td></tr>
 *   <tr><td>{@link #ALLOW_SETTING_SPAWN}</td><td>{@code PlayerSetSpawnEvent}</td>
 *       <td><b>superset</b> - the host event also fires for a command or an anchor, not only for the
 *       sleeping path</td></tr>
 *   <tr><td>{@link #MODIFY_WAKE_UP_POSITION}</td><td>method hook: the
 *       {@code BedBlock.findStandUpPosition} call inside {@code LivingEntity.lambda$stopSleeping$0},
 *       via this module's mixin</td><td><b>yes</b> - the same call site upstream redirects, with the
 *       same arguments and the same {@code Optional.ofNullable} return; measured with
 *       {@code javap -p -c -l} on 2026-10-25 against {@code minecraft-patched-26.2.0.88.jar}:
 *       {@code 58: invokestatic #4405 // Method
 *       net/minecraft/world/level/block/BedBlock.findStandUpPosition:(...;F)Ljava/util/Optional;},
 *       one occurrence in that lambda</td></tr>
 *   <tr><td>{@link #SET_BED_OCCUPATION_STATE}</td><td>method hook: the
 *       {@code BlockState.setBedOccupied(Level, BlockPos, LivingEntity, boolean)} call inside
 *       {@code LivingEntity.startSleeping} and inside {@code lambda$stopSleeping$0}, via this module's
 *       mixin</td><td><b>yes</b> - the virtual call that replaced vanilla's {@code Level.setBlock} on
 *       this host (upstream's redirect target), one occurrence at offset 41 of each method, measured
 *       with {@code javap -p -c -l} on 2026-10-25; the receiver is upstream's
 *       {@code originalState} and {@code occupied} is an explicit boolean</td></tr>
 *   <tr><td>{@link #ALLOW_BED}</td><td>method hook: the return of
 *       {@code LivingEntity.lambda$checkBedExists$0}, via this module's mixin</td><td><b>yes</b> -
 *       {@code vanillaResult} is that lambda's own return value, i.e. the host's per-sleeper
 *       {@code state.isBed(...)}; measured with {@code javap -p -c -l} on 2026-10-25 (single
 *       {@code 20: areturn}). Upstream's second injector, the red-bed {@code @ModifyVariable}, is
 *       obsolete here because the bed test is a virtual call - see the constant's Javadoc</td></tr>
 *   <tr><td>{@link #ALLOW_RESETTING_TIME}</td><td>method hook: the return of
 *       {@code Player.isSleepingLongEnough()}, via {@code PlayerMixin}</td><td><b>yes</b> - guarded by
 *       the vanilla result, as upstream is, so a player who has not slept long enough produces no call
 *       at all; measured with {@code javap -p -c -l} on 2026-10-25 (25 bytes, single
 *       {@code ireturn})</td></tr>
 *   <tr><td>{@link #MODIFY_SLEEPING_DIRECTION}</td><td>method hooks, TWO of them: the
 *       {@code BlockState.getBedDirection} call inside {@code LivingEntity.getBedOrientation}
 *       ({@code LivingEntityMixin}), and the {@code BlockState.getValue} call inside
 *       {@code ServerPlayer.lambda$startSleepInBed$0} ({@code ServerPlayerMixin})</td><td><b>yes,
 *       both</b> - upstream's {@code BedBlock.getBedOrientation} target is dead code here and its
 *       virtual replacement is at offset 50; the sleep-attempt read is at offset 35 of the lambda the
 *       host moved that body into. Measured with {@code javap -p -c -l} on 2026-10-25</td></tr>
 *   <tr><td colspan="3">{@link #START_SLEEPING} is wired from a method hook as well
 *       ({@code LivingEntity.startSleeping} at RETURN, since 2026-10-24). Every other event in this
 *       class is wired and carries its own measurement in its own Javadoc.</td></tr>
 * </table>
 */
public final class EntitySleepEvents {
	/**
	 * An event that checks whether a player can start to sleep in a bed-like block.
	 * This event only applies to sleeping using {@link Player#startSleepInBed(BlockPos)}.
	 *
	 * <p><b>Note:</b> Please use the more detailed event {@link #ALLOW_NEARBY_MONSTERS}
	 * if it matches your use case! This helps with mod compatibility.
	 *
	 * <p>If this event returns a {@link net.minecraft.world.entity.player.Player.BedSleepingProblem}, it is used
	 * as the return value of {@link Player#startSleepInBed(BlockPos)} and sleeping fails. A {@code null} return value
	 * means that the player will start sleeping.
	 *
	 * <p>When this event is called, all vanilla sleeping checks have already succeeded, i.e. this event
	 * is used in addition to vanilla checks. The more detailed event {@link #ALLOW_NEARBY_MONSTERS}
	 * is also checked before this event.
	 */
	public static final Event<AllowSleeping> ALLOW_SLEEPING = EventFactory.createArrayBacked(AllowSleeping.class, callbacks -> (player, sleepingPos) -> {
		for (AllowSleeping callback : callbacks) {
			Player.BedSleepingProblem reason = callback.allowSleep(player, sleepingPos);

			if (reason != null) {
				return reason;
			}
		}

		return null;
	});

	/**
	 * An event that is called when an entity starts to sleep.
	 */
	public static final Event<StartSleeping> START_SLEEPING = EventFactory.createArrayBacked(StartSleeping.class,
			callbacks -> (entity, sleepingPos) -> {
				for (StartSleeping callback : callbacks) {
					callback.onStartSleeping(entity, sleepingPos);
				}
			});

	/**
	 * An event that is called when an entity stops sleeping and wakes up.
	 */
	public static final Event<StopSleeping> STOP_SLEEPING = EventFactory.createArrayBacked(StopSleeping.class, callbacks -> (entity, sleepingPos) -> {
		for (StopSleeping callback : callbacks) {
			callback.onStopSleeping(entity, sleepingPos);
		}
	});

	/**
	 * An event that is called to check whether a block is valid for sleeping.
	 *
	 * <p>Used for checking whether the block at the current sleeping position is a valid bed block.
	 * If {@code false}, the player wakes up.
	 *
	 * <p>This event is only checked <i>during</i> sleeping, so an entity can
	 * {@linkplain LivingEntity#startSleeping(BlockPos) start sleeping} on any block, but will immediately
	 * wake up if this check fails.
	 *
	 * @see LivingEntity#checkBedExists()
	 *
	 * <h2>Forbric: where this fires, and why only one of upstream's two injectors is ported</h2>
	 * <p>From this module's own mixin at the return of {@code LivingEntity.lambda$checkBedExists$0},
	 * measured present with {@code javap -p -c -l} on 2026-10-25 against
	 * {@code minecraft-patched-26.2.0.88.jar} (single {@code 20: areturn}; {@code checkBedExists} is its
	 * only caller). It fires once per sleeping entity per tick, for any sleeper - no player is needed.
	 *
	 * <p>{@code vanillaResult} is the host's own answer for THIS sleeper:
	 * {@code state.isBed(level, pos, entity)}, whose default body is {@code block instanceof BedBlock}.
	 * That is the same value upstream passes, so nothing here is synthesised.
	 *
	 * <p>Upstream consults this event from two injectors. The second one - a {@code @ModifyVariable} that
	 * replaced the block state with a vanilla red bed so {@code instanceof BedBlock} would pass for a
	 * custom bed - has no counterpart here and no purpose: the host's bed test and the occupation write
	 * are both virtual calls on the block state ({@code BlockState.isBed},
	 * {@code BlockState.setBedOccupied}), so a bed-like block that overrides {@code isBed} is already
	 * handled by the host. Porting the surviving injector is therefore the whole event, not half of it.
	 * The one difference that follows: for such a block {@code vanillaResult} arrives as {@code true}
	 * (the host already allows it), where upstream would report {@code false} and leave it to a listener
	 * to allow.
	 */
	public static final Event<AllowBed> ALLOW_BED = EventFactory.createArrayBacked(AllowBed.class, callbacks -> (entity, sleepingPos, state, vanillaResult) -> {
		for (AllowBed callback : callbacks) {
			EventResult result = callback.allowBed(entity, sleepingPos, state, vanillaResult);

			if (result != EventResult.PASS) {
				return result;
			}
		}

		return EventResult.PASS;
	});

	/**
	 * An event that checks whether players can sleep when monsters are nearby.
	 *
	 * <p>This event can also be used to force a failing result, meaning it can do custom monster checks.
	 */
	public static final Event<AllowNearbyMonsters> ALLOW_NEARBY_MONSTERS = EventFactory.createArrayBacked(AllowNearbyMonsters.class, callbacks -> (player, sleepingPos, vanillaResult) -> {
		for (AllowNearbyMonsters callback : callbacks) {
			EventResult result = callback.allowNearbyMonsters(player, sleepingPos, vanillaResult);

			if (result != EventResult.PASS) {
				return result;
			}
		}

		return EventResult.PASS;
	});

	/**
	 * An event that checks whether a sleeping player counts into skipping the current day and resetting the time to 0.
	 *
	 * <p>When this event is called, all vanilla time resetting checks have already succeeded, i.e. this event
	 * is used in addition to vanilla checks.
	 *
	 * <h2>Forbric: where this fires, and what the listener does and does not receive</h2>
	 * <p>From this module's {@code PlayerMixin}, at the return of {@code Player.isSleepingLongEnough()},
	 * measured present with {@code javap -p -c -l} on 2026-10-25 against
	 * {@code minecraft-patched-26.2.0.88.jar} (25 bytes, single {@code ireturn}). The injector is
	 * guarded by the vanilla result: the event is consulted only when the player genuinely "slept long
	 * enough", because the event exists to VETO that, not to grant it. A listener therefore never sees
	 * a {@code vanillaResult} argument - there is none in upstream's signature either - and the guard is
	 * observable the other way round: a player who is asleep but has not slept long enough produces no
	 * call at all.
	 *
	 * <p>Returning {@code false} makes the player stop counting towards the night skip; returning
	 * {@code true} leaves the vanilla answer. With no listeners registered the invoker returns
	 * {@code true}, i.e. exactly the value the guard already saw.
	 *
	 * <p>The effect is read through vanilla's own consumer, {@code SleepStatus.areEnoughDeepSleeping},
	 * which is the only caller of this method.
	 */
	public static final Event<AllowResettingTime> ALLOW_RESETTING_TIME = EventFactory.createArrayBacked(AllowResettingTime.class, callbacks -> player -> {
		for (AllowResettingTime callback : callbacks) {
			if (!callback.allowResettingTime(player)) {
				return false;
			}
		}

		return true;
	});

	/**
	 * An event that can be used to provide the entity's sleep direction if missing.
	 *
	 * <p>This is useful for custom bed blocks that need to determine the sleeping direction themselves.
	 * If the block is not a {@link net.minecraft.world.level.block.BedBlock}, you need to provide the sleeping direction manually
	 * with this event.
	 *
	 * <h2>Forbric: both halves are here, and both anchors were re-measured</h2>
	 * <p>Upstream consults this event from two injectors, and this module ports both:
	 *
	 * <ol>
	 *   <li><b>On demand</b>, at the direction read inside {@code LivingEntity.getBedOrientation}.
	 *       Upstream wrapped {@code BedBlock.getBedOrientation(BlockGetter, BlockPos)} there; that
	 *       method still exists in the deployed jar but has no call sites, because the host replaced it
	 *       with a virtual call on the state - {@code BlockState.getBedDirection(LevelReader, BlockPos)},
	 *       one occurrence at offset 50, measured with {@code javap -p -c -l} on 2026-10-25. That
	 *       replacement is strictly better than upstream's target: the call is a default a bed-like
	 *       block can override, so a custom bed supplies its own direction before this event is asked.</li>
	 *   <li><b>On the way in</b>, at the {@code BlockState.getValue(FACING)} inside
	 *       {@code ServerPlayer.startSleepInBed}. In the deployed jar that body has moved into the
	 *       synthetic {@code lambda$startSleepInBed$0}, one {@code getValue} at offset 35, and the
	 *       anchor is the FIRST thing after the {@code hasProperty(FACING)} guard - before the
	 *       sleeping/alive check, the bed rule, {@code bedInRange}, {@code bedBlocked} and the monster
	 *       scan. So a listener returning {@code null} cancels the whole attempt with
	 *       {@code OTHER_PROBLEM}, exactly as upstream does; a non-null direction is returned INTO
	 *       those checks, which is what a drive can observe.</li>
	 * </ol>
	 *
	 * <p>Both hooks fire the same event with the same three arguments, so a listener cannot tell which
	 * occasion it is being called from except by the entity type - that is upstream's contract too, not
	 * a difference introduced here.
	 */
	public static final Event<ModifySleepingDirection> MODIFY_SLEEPING_DIRECTION = EventFactory.createArrayBacked(ModifySleepingDirection.class, callbacks -> (entity, sleepingPos, sleepingDirection) -> {
		for (ModifySleepingDirection callback : callbacks) {
			sleepingDirection = callback.modifySleepDirection(entity, sleepingPos, sleepingDirection);
		}

		return sleepingDirection;
	});

	/**
	 * An event that checks whether a player's spawn can be set when sleeping.
	 *
	 * <p>Vanilla always allows this operation.
	 */
	public static final Event<AllowSettingSpawn> ALLOW_SETTING_SPAWN = EventFactory.createArrayBacked(AllowSettingSpawn.class, callbacks -> (player, sleepingPos) -> {
		for (AllowSettingSpawn callback : callbacks) {
			if (!callback.allowSettingSpawn(player, sleepingPos)) {
				return false;
			}
		}

		return true;
	});

	/**
	 * An event that sets the occupation state of a bed.
	 *
	 * <p>Note that this is <b>not</b> needed for blocks using {@link net.minecraft.world.level.block.BedBlock},
	 * which are handled automatically.
	 *
	 * <h2>Forbric: where this fires, and what the arguments are</h2>
	 * <p>From this module's own mixin at the two call sites where the host writes the occupation state -
	 * {@code BlockState.setBedOccupied(Level, BlockPos, LivingEntity, boolean)} inside
	 * {@code LivingEntity.startSleeping} and inside {@code LivingEntity.lambda$stopSleeping$0}, measured
	 * present with {@code javap -p -c -l} on 2026-10-25 against
	 * {@code minecraft-patched-26.2.0.88.jar}: exactly one occurrence in each, both under the host's
	 * {@code if (state.isBed(...))}. That virtual call is what replaced vanilla's {@code Level.setBlock}
	 * on this host, which is why upstream's {@code @Redirect} measured LOST while the seam itself is
	 * still there - the write moved, it did not disappear.
	 *
	 * <p>{@code bedState} is the receiver of that call, i.e. the state the host read from the level
	 * immediately before writing (upstream re-reads the same value). {@code occupied} is the boolean the
	 * host is about to write: {@code true} on the way into sleep, {@code false} on the way out. Because
	 * the state is read before the write, a wake-up call still carries
	 * {@code bedState.getValue(BedBlock.OCCUPIED) == true} alongside {@code occupied == false} - old
	 * state and new value, which is upstream's contract.
	 *
	 * <p>Returning {@code true} means "this listener has applied the occupation state itself" and the
	 * host's write is skipped; returning {@code false} falls through to it. With no listeners registered
	 * the invoker returns {@code false}, so the host writes exactly what it would have written without
	 * this module.
	 *
	 * <p>One consequence of the seam, stated because it is a real difference: for a bed-like block the
	 * host counts as a bed but which has no {@code OCCUPIED} property, the host's own write throws
	 * ({@code Block.setBedOccupied} does {@code state.setValue(OCCUPIED, ...)} unconditionally), where
	 * upstream's widened {@code originalState.hasProperty(OCCUPIED)} guard used to skip the write
	 * silently. A listener can now absorb that by returning {@code true}.
	 */
	public static final Event<SetBedOccupationState> SET_BED_OCCUPATION_STATE = EventFactory.createArrayBacked(SetBedOccupationState.class, callbacks -> (entity, sleepingPos, bedState, occupied) -> {
		for (SetBedOccupationState callback : callbacks) {
			if (callback.setBedOccupationState(entity, sleepingPos, bedState, occupied)) {
				return true;
			}
		}

		return false;
	});

	/**
	 * An event that can be used to provide the entity's wake-up position if missing.
	 *
	 * <p>This is useful for custom bed blocks that need to determine the wake-up position themselves.
	 * If the block is not a {@link net.minecraft.world.level.block.BedBlock}, you need to provide the wake-up position manually
	 * with this event.
	 *
	 * <h2>Forbric: where this fires, and what {@code null} means</h2>
	 * <p>From this module's own mixin at the call site upstream redirects -
	 * {@code BedBlock.findStandUpPosition} inside {@code LivingEntity.lambda$stopSleeping$0}, measured
	 * present with {@code javap -p -c -l} on 2026-10-25 against
	 * {@code minecraft-patched-26.2.0.88.jar} (exactly one occurrence, offset 58). It fires for every
	 * living entity that wakes up on a block the host counts as a bed, player or not, so no player is
	 * needed to reach it.
	 *
	 * <p>Returning {@code null} means "this listener supplies no position": the host then falls back to
	 * the block above the bed, exactly as upstream's {@code orElseGet} does. To leave the vanilla
	 * position alone, return the {@code wakeUpPos} argument unchanged - with no listeners registered the
	 * invoker returns it unchanged too.
	 *
	 * <p>The {@code bedState} argument is read back from the level at the moment of the call, which is
	 * AFTER the wake-up has marked the bed unoccupied, so it carries {@code OCCUPIED=false}. That
	 * ordering is upstream's.
	 */
	public static final Event<ModifyWakeUpPosition> MODIFY_WAKE_UP_POSITION = EventFactory.createArrayBacked(ModifyWakeUpPosition.class, callbacks -> (entity, sleepingPos, bedState, wakeUpPos) -> {
		for (ModifyWakeUpPosition callback : callbacks) {
			wakeUpPos = callback.modifyWakeUpPosition(entity, sleepingPos, bedState, wakeUpPos);
		}

		return wakeUpPos;
	});

	@FunctionalInterface
	public interface AllowSleeping {
		/**
		 * Checks whether a player can start sleeping in a bed-like block.
		 *
		 * @param player      the sleeping player
		 * @param sleepingPos the future {@linkplain LivingEntity#getSleepingPos() sleeping position} of the entity
		 * @return {@code null} if the player can sleep, or a failure reason if they cannot
		 * @see Player#startSleepInBed(BlockPos)
		 */
		Player.@Nullable BedSleepingProblem allowSleep(Player player, BlockPos sleepingPos);
	}

	@FunctionalInterface
	public interface StartSleeping {
		/**
		 * Called when an entity starts to sleep.
		 *
		 * @param entity      the sleeping entity
		 * @param sleepingPos the {@linkplain LivingEntity#getSleepingPos() sleeping position} of the entity
		 */
		void onStartSleeping(LivingEntity entity, BlockPos sleepingPos);
	}

	@FunctionalInterface
	public interface StopSleeping {
		/**
		 * Called when an entity stops sleeping and wakes up.
		 *
		 * @param entity      the sleeping entity
		 * @param sleepingPos the {@linkplain LivingEntity#getSleepingPos() sleeping position} of the entity
		 */
		void onStopSleeping(LivingEntity entity, BlockPos sleepingPos);
	}

	@FunctionalInterface
	public interface AllowBed {
		/**
		 * Checks whether a block is a valid bed for the entity.
		 *
		 * <p>Non-{@linkplain EventResult#PASS passing} return values cancel further callbacks.
		 *
		 * @param entity        the sleeping entity
		 * @param sleepingPos   the position of the block
		 * @param state         the block state to check
		 * @param vanillaResult {@code true} if vanilla allows the block, {@code false} otherwise
		 * @return {@link EventResult#ALLOW} if the bed is valid, {@link EventResult#DENY} if it's not,
		 *         {@link EventResult#PASS} to fall back to other callbacks
		 */
		EventResult allowBed(LivingEntity entity, BlockPos sleepingPos, BlockState state, boolean vanillaResult);
	}

	@FunctionalInterface
	public interface AllowSleepTime {
		/**
		 * Checks whether the current time of day is valid for sleeping.
		 *
		 * <p>Non-{@linkplain EventResult#PASS passing} return values cancel further callbacks.
		 *
		 * @param player        the sleeping player
		 * @param sleepingPos   the (possibly still unset) {@linkplain LivingEntity#getSleepingPos() sleeping position} of the player
		 * @param vanillaResult {@code true} if vanilla allows the time, {@code false} otherwise
		 * @return {@link EventResult#ALLOW} if the time is valid, {@link EventResult#DENY} if it's not,
		 *         {@link EventResult#PASS} to fall back to other callbacks
		 */
		EventResult allowSleepTime(Player player, BlockPos sleepingPos, boolean vanillaResult);
	}

	@FunctionalInterface
	public interface AllowNearbyMonsters {
		/**
		 * Checks whether a player can sleep when monsters are nearby.
		 *
		 * <p>Non-{@linkplain EventResult#PASS passing} return values cancel further callbacks.
		 *
		 * @param player        the sleeping player
		 * @param sleepingPos   the (possibly still unset) {@linkplain LivingEntity#getSleepingPos() sleeping position} of the player
		 * @param vanillaResult {@code true} if vanilla's monster check succeeded (there were no monsters), {@code false} otherwise
		 * @return {@link EventResult#ALLOW} to allow sleeping, {@link EventResult#DENY} to prevent sleeping,
		 *         {@link EventResult#PASS} to fall back to other callbacks
		 */
		EventResult allowNearbyMonsters(Player player, BlockPos sleepingPos, boolean vanillaResult);
	}

	@FunctionalInterface
	public interface AllowResettingTime {
		/**
		 * Checks whether a sleeping player counts into skipping the current day and resetting the time to 0.
		 *
		 * @param player        the sleeping player
		 * @return {@code true} if allowed, {@code false} otherwise
		 */
		boolean allowResettingTime(Player player);
	}

	@FunctionalInterface
	public interface ModifySleepingDirection {
		/**
		 * Modifies or provides a sleeping direction for a block.
		 * The sleeping direction is where a player's head is pointing when they're sleeping.
		 *
		 * @param entity            the sleeping entity
		 * @param sleepingPos       the position of the block slept on
		 * @param sleepingDirection the old sleeping direction, or {@code null} if not determined by vanilla or previous callbacks
		 * @return the new sleeping direction
		 */
		@Nullable
		Direction modifySleepDirection(LivingEntity entity, BlockPos sleepingPos, @Nullable Direction sleepingDirection);
	}

	@FunctionalInterface
	public interface AllowSettingSpawn {
		/**
		 * Checks whether a player's spawn can be set when sleeping.
		 *
		 * @param player      the sleeping player
		 * @param sleepingPos the sleeping position
		 * @return {@code true} if allowed, {@code false} otherwise
		 */
		boolean allowSettingSpawn(Player player, BlockPos sleepingPos);
	}

	@FunctionalInterface
	public interface SetBedOccupationState {
		/**
		 * Sets the occupation state of a bed block.
		 *
		 * @param entity      the sleeping entity
		 * @param sleepingPos the sleeping position
		 * @param bedState    the block state of the bed
		 * @param occupied    {@code true} if occupied, {@code false} if free
		 * @return {@code true} if the occupation state was successfully modified, {@code false} to fall back to other callbacks
		 */
		boolean setBedOccupationState(LivingEntity entity, BlockPos sleepingPos, BlockState bedState, boolean occupied);
	}

	@FunctionalInterface
	public interface ModifyWakeUpPosition {
		/**
		 * Modifies or provides a wake-up position for an entity waking up.
		 *
		 * @param entity      the sleeping entity
		 * @param sleepingPos the position of the block slept on
		 * @param bedState    the block slept on
		 * @param wakeUpPos   the old wake-up position, or {@code null} if not determined by vanilla or previous callbacks
		 * @return the new wake-up position
		 */
		@Nullable
		Vec3 modifyWakeUpPosition(LivingEntity entity, BlockPos sleepingPos, BlockState bedState, @Nullable Vec3 wakeUpPos);
	}

	private EntitySleepEvents() {
	}
}
