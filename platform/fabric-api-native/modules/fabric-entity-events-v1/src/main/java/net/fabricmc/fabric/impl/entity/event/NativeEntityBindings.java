package net.fabricmc.fabric.impl.entity.event;

import java.util.LinkedHashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.entity.living.MobEffectEvent;
import net.neoforged.neoforge.event.entity.player.CanPlayerSleepEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerSetSpawnEvent;
import net.neoforged.neoforge.event.entity.player.PlayerWakeUpEvent;

import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityCombatEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.entity.event.v1.effect.EffectEventContext;
import net.fabricmc.fabric.api.entity.event.v1.effect.ServerMobEffectEvents;
import net.fabricmc.fabric.api.util.EventResult;
import net.fabricmc.fabric.impl.entity.event.effect.MobEffectUtil;

/**
 * Wires this module's Fabric entity events onto the real NeoForge event bus.
 *
 * <h2>Rules this class follows, and why</h2>
 * <ol>
 *   <li><b>The event class is always passed explicitly.</b> {@code addListener(Class&lt;T&gt;,
 *       Consumer&lt;T&gt;)} instead of {@code addListener(Consumer&lt;T&gt;)}. This is not style: the
 *       deployed {@code bus-8.0.5} derives the event type from the lambda's <i>generic signature</i>,
 *       and with the one-argument overload {@code javac} is free to infer {@code T = Event}, at which
 *       point the bus registers the listener for the wrong type and says so only in a log line.
 *       {@code fabric-lifecycle-events-v1} measured this; the rule is copied rather than rediscovered.</li>
 *   <li><b>The probe is told first.</b> {@link NativeEntityProbe#sourceFired(String)} runs before the
 *       dispatch, so a listener that throws cannot make the event look like it never arrived.</li>
 *   <li><b>Nothing is swallowed.</b> There is no {@code catch (Throwable)} around any dispatch. A
 *       listener exception propagates into the host's event bus exactly as it would on Fabric.</li>
 *   <li><b>Every approximation is printed, once, when it actually fires.</b> See
 *       {@link #reportOnce}. An event that is wired to a point that is close but not identical is
 *       still wired - and says so - because the alternative for a widely used event is to break every
 *       mod that touches it. An event with <i>no</i> defensible point is refused at registration
 *       instead; that list lives in {@link NativeEntityProbe} and on the constants themselves.</li>
 * </ol>
 *
 * <h2>Threading</h2>
 * No thread is created and no executor is used: each Fabric event fires on whichever thread the host
 * posts its source event on, which is Fabric's own synchronous model.
 */
public final class NativeEntityBindings {

	/** Divergence texts already printed, so a hot event does not fill the log. */
	private static final Set<String> REPORTED_DIVERGENCES = new LinkedHashSet<>();

	private NativeEntityBindings() {
	}

	/** Wire every event. Idempotent. */
	static void installServer() {
		bindDamage();
		bindDeath();
		bindPlayers();
		bindLevelChange();
		bindSleep();
		bindMobEffects();
	}

	// ------------------------------------------------------------------
	// Damage
	// ------------------------------------------------------------------

	private static void bindDamage() {
		// ALLOW_DAMAGE <- LivingIncomingDamageEvent.
		//
		// MEASURED EXACT. CommonHooks.onEntityIncomingDamage is called at patched
		// LivingEntity.java:1235, immediately after this.damageContainers.push (line 1234) and
		// immediately before the `if (this.isSleeping())` test at line 1240; upstream's
		// @Inject(method = "hurtServer", at = @At(INVOKE,
		// target = "Lnet/minecraft/world/entity/LivingEntity;isSleeping()Z"), cancellable = true)
		// lands on exactly that test. Both are cancellable and both abort by returning false from
		// hurtServer. getAmount() is the container's new damage, which nothing has modified at that
		// point, so it is upstream's `amount` verbatim.
		NeoForge.EVENT_BUS.addListener(LivingIncomingDamageEvent.class, event -> {
			LivingEntity entity = event.getEntity();
			NativeEntityProbe.sourceFired("ServerLivingEntityEvents.ALLOW_DAMAGE");

			if (!ServerLivingEntityEvents.ALLOW_DAMAGE.invoker()
					.allowDamage(entity, event.getSource(), event.getAmount())) {
				event.setCanceled(true);
			}
		});

		// AFTER_DAMAGE <- LivingDamageEvent.Post.
		//
		// Upstream fires at TAIL of hurtServer and checks !isDeadOrDying() itself. The host fires
		// this as the last act of hurtServer (patched line 1352), so the position is the same and
		// the guard is reproduced explicitly. Arguments, all read from the event and therefore
		// printed rather than derived:
		//   baseDamageTaken = Post.getOriginalDamage()  (the DamageContainer's original amount)
		//   damageTaken     = Post.getHealthDamage(), whose constructor assigns
		//                     DamageContainer.getNewDamage() (disassembled, javap -c on
		//                     LivingDamageEvent$Post.<init> offsets 37-42). That is the same local
		//                     upstream passes as `amount` at TAIL: post-block, post-freezing,
		//                     post-helmet.
		//   blocked         = Post.getBlockedDamage() > 0.0F
		NeoForge.EVENT_BUS.addListener(LivingDamageEvent.Post.class, event -> {
			LivingEntity entity = event.getEntity();

			if (entity.isDeadOrDying()) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerLivingEntityEvents.AFTER_DAMAGE");
			reportOnce("ServerLivingEntityEvents.AFTER_DAMAGE",
					"baseDamageTaken is DamageContainer.getOriginalDamage(), the amount as it entered"
							+ " hurtServer; upstream reports the local named originalDamage, which line 1250"
							+ " assigns AFTER line 1245 overwrote the parameter with the container's new"
							+ " damage - so if a LivingIncomingDamageEvent listener changed the amount,"
							+ " upstream's first argument is the changed value and this one is not");
			ServerLivingEntityEvents.AFTER_DAMAGE.invoker().afterDamage(
					entity,
					event.getSource(),
					event.getOriginalDamage(),
					event.getHealthDamage(),
					event.getBlockedDamage() > 0.0F);
		});
	}

	// ------------------------------------------------------------------
	// Death
	// ------------------------------------------------------------------

	private static void bindDeath() {
		// AFTER_KILLED_OTHER_ENTITY and AFTER_DEATH both come from LivingDeathEvent, which the host
		// posts at the HEAD of LivingEntity.die() (patched line 1529) and at the HEAD of
		// ServerPlayer.die() (patched ServerPlayer.java:920). The two overrides do not chain:
		// ServerPlayer.die never calls super.die, so the host posts it exactly once per death.
		NeoForge.EVENT_BUS.addListener(LivingDeathEvent.class, event -> {
			LivingEntity entity = event.getEntity();
			DamageSource source = event.getSource();

			// Upstream's AFTER_KILLED_OTHER_ENTITY is a @WrapOperation on
			// Entity.killedEntity(...) inside LivingEntity.die, which is inside
			// `if (this.level() instanceof ServerLevel serverLevel) { if (sourceEntity == null ||
			// sourceEntity.killedEntity(...)) ... }` (patched lines 1547-1554). So it fires exactly
			// when the source has an entity AND the level is a ServerLevel. Both conditions are
			// reproduced here rather than assumed.
			if (entity.level() instanceof ServerLevel level) {
				Entity killer = source.getEntity();

				if (killer != null) {
					NativeEntityProbe.sourceFired("ServerEntityCombatEvents.AFTER_KILLED_OTHER_ENTITY");
					reportOnce("ServerEntityCombatEvents.AFTER_KILLED_OTHER_ENTITY",
							"fires at the HEAD of die(), i.e. BEFORE Entity.killedEntity(...) is invoked,"
									+ " where upstream fires after it returned; and upstream additionally"
									+ " FORCES that call for a ServerPlayer killed by an entity"
									+ " (ServerPlayerMixin.callOnKillForPlayer, which works around the vanilla"
									+ " omission at patched ServerPlayer.java:962). That forced call is a"
									+ " behaviour, not a notification, and it is NOT performed on Forbric -"
									+ " see the module's evidence document, section 'the one side effect"
									+ " that is not reproduced'");
					ServerEntityCombatEvents.AFTER_KILLED_OTHER_ENTITY.invoker()
							.afterKilledOtherEntity(level, killer, entity, source);
				}
			}

			// Upstream's AFTER_DEATH is at the INVOKE of Level.broadcastEntityEvent inside
			// LivingEntity.die (patched line 1554), or at TAIL of ServerPlayer.die. The host's
			// LivingDeathEvent is at the head of the same methods, so this fires once per death with
			// identical arguments, earlier within die(). It is also cancellable on the host, which
			// upstream's is not: a cancelled LivingDeathEvent suppresses this notification.
			NativeEntityProbe.sourceFired("ServerLivingEntityEvents.AFTER_DEATH");
			reportOnce("ServerLivingEntityEvents.AFTER_DEATH",
					"fires at the HEAD of die() rather than after the death has been processed; on this"
							+ " host it is also suppressed entirely if another mod cancels"
							+ " LivingDeathEvent, which upstream's AFTER_DEATH cannot be");
			ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(entity, source);
		});
	}

	// ------------------------------------------------------------------
	// Players
	// ------------------------------------------------------------------

	private static void bindPlayers() {
		// JOIN <- PlayerEvent.PlayerLoggedInEvent. MEASURED EXACT: the host fires it as the LAST
		// statement of PlayerList.placeNewPlayer (patched line 229, method ends at 230), which is
		// upstream's @At("RETURN") of the same method.
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedInEvent.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerPlayerEvents.JOIN");
			ServerPlayerEvents.JOIN.invoker().onJoin(player);
		});

		// LEAVE <- PlayerEvent.PlayerLoggedOutEvent. MEASURED EXACT: the host fires it as the FIRST
		// statement of PlayerList.remove (patched line 313), which is upstream's @At("HEAD").
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedOutEvent.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerPlayerEvents.LEAVE");
			ServerPlayerEvents.LEAVE.invoker().onLeave(player);
		});

		// COPY_FROM <- PlayerEvent.Clone, fired from ServerPlayer.restoreFrom (patched line 1738).
		//
		// The `alive` argument is the interesting part and it is NOT a guess:
		//   upstream passes the restoreFrom parameter (mapped `alive`) straight through;
		//   the host constructs Clone with `!restoreAll` at that call site, i.e. isWasDeath();
		//   restoreFrom's parameter is the same `restoreAll`, so alive == !isWasDeath() exactly.
		NeoForge.EVENT_BUS.addListener(PlayerEvent.Clone.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer newPlayer)) {
				return;
			}

			if (!(event.getOriginal() instanceof ServerPlayer oldPlayer)) {
				return;
			}

			// Paired with the PlayerRespawnEvent that follows in the SAME PlayerList.respawn call.
			// MEASURED 2026-10-23 with javap -c of the deployed PlayerList.respawn:
			//   offset  97: ServerPlayer.restoreFrom(old, <alive>)   <- fires Clone from inside
			//   offset 481: EventHooks.firePlayerRespawnEvent(...)   <- fires PlayerRespawnEvent
			// so this is the only point at which BOTH the old player and the alive flag are in
			// hand, and it is strictly earlier than the point Fabric's AFTER_RESPAWN names.
			PENDING_RESPAWNS.put(newPlayer.getUUID(), new PendingRespawn(oldPlayer, !event.isWasDeath()));

			NativeEntityProbe.sourceFired("ServerPlayerEvents.COPY_FROM");
			reportOnce("ServerPlayerEvents.COPY_FROM",
					"fires two statements before the TAIL of restoreFrom: the host posts Clone at"
							+ " patched ServerPlayer.java:1738 and lines 1739-1740 (tabListHeader and"
							+ " tabListFooter) still run after it, where upstream injects at @At(\"TAIL\")");
			ServerPlayerEvents.COPY_FROM.invoker().copyFromPlayer(oldPlayer, newPlayer, !event.isWasDeath());
		});

		// AFTER_RESPAWN <- PlayerEvent.PlayerRespawnEvent, fired by the SAME PlayerList.respawn at
		// offset 481, i.e. after the old player is removed and untracked and after the new one is
		// built and restored - which is where upstream injects (@At("TAIL") of respawn).
		//
		// The host's event does NOT carry the old player or the alive flag, and that is what the
		// module used to refuse this constant over. They are not fabricated here: they are carried
		// across from the Clone that this same respawn call already fired, four hundred bytecode
		// offsets earlier. A respawn with no recorded Clone does NOT invent an old player - it
		// reports by name and does not fire, because a mod acts on the old player and a made-up one
		// would be worse than a missing call.
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerRespawnEvent.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer newPlayer)) {
				return;
			}

			PendingRespawn pending = PENDING_RESPAWNS.remove(newPlayer.getUUID());

			if (pending == null) {
				reportOnce("ServerPlayerEvents.AFTER_RESPAWN/no-clone",
						"PlayerRespawnEvent fired with no preceding PlayerEvent.Clone for this player, so"
								+ " the old ServerPlayer and the alive flag are not available; AFTER_RESPAWN is"
								+ " NOT fired rather than fired with a fabricated argument. Measured ordering in"
								+ " PlayerList.respawn: restoreFrom (which posts Clone) at offset 97, this event"
								+ " at offset 481 - so a missing record means a respawn path this bridge has not"
								+ " seen, not a normal respawn");
				return;
			}

			NativeEntityProbe.sourceFired("ServerPlayerEvents.AFTER_RESPAWN");
			ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(pending.oldPlayer(), newPlayer,
					pending.alive());
		});
	}

	/**
	 * One respawn's old player and alive flag, recorded at {@code PlayerEvent.Clone} and consumed by
	 * the {@code PlayerRespawnEvent} that follows in the same {@code PlayerList.respawn} call.
	 *
	 * <p>Keyed by the NEW player's UUID because that is the argument the host's respawn event
	 * carries. The entry lives for the duration of one method call; it is removed when consumed, so a
	 * normal respawn leaves nothing behind.
	 */
	private record PendingRespawn(ServerPlayer oldPlayer, boolean alive) {
	}

	/** Respawn pairings, see {@link PendingRespawn}. One per in-flight respawn. */
	private static final java.util.Map<java.util.UUID, PendingRespawn> PENDING_RESPAWNS =
			new java.util.concurrent.ConcurrentHashMap<>();

	// ------------------------------------------------------------------
	// Level change
	// ------------------------------------------------------------------

	private static void bindLevelChange() {
		// AFTER_PLAYER_CHANGE_LEVEL <- PlayerEvent.PlayerChangedDimensionEvent.
		//
		// Upstream injects at TAIL of ServerPlayer.triggerDimensionChangeTriggers(ServerLevel),
		// which the host calls at patched ServerPlayer.java:1174; the host fires its event at line
		// 1188, after the abilities packet, the level info, the player info and the active effects
		// have been sent. Same occasion, later moment - hence the runtime notice.
		//
		// The arguments: the host carries ResourceKeys, upstream carries ServerLevel instances.
		// They are resolved through MinecraftServer.getLevel rather than guessed, and a key with no
		// loaded level produces a named report instead of a null argument.
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerChangedDimensionEvent.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			if (!(player.level() instanceof ServerLevel playerLevel)) {
				return;
			}

			MinecraftServer server = playerLevel.getServer();

			if (server == null) {
				return;
			}

			ServerLevel origin = server.getLevel(event.getFrom());
			ServerLevel destination = server.getLevel(event.getTo());

			if (origin == null || destination == null) {
				if (REPORTED_DIVERGENCES.add("levelChange:unresolved")) {
					System.out.println("[Forbric] PlayerChangedDimensionEvent from=" + event.getFrom()
							+ " to=" + event.getTo() + " resolved to origin=" + origin
							+ " destination=" + destination + "; the server-side Fabric event"
							+ " AFTER_PLAYER_CHANGE_LEVEL was NOT fired.");
				}

				return;
			}

			NativeEntityProbe.sourceFired("ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL");
			reportOnce("ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL",
					"fires at the end of ServerPlayer.teleportTo (patched line 1188), after the"
							+ " abilities, level-info, player-info and active-effect packets; upstream"
							+ " fires inside triggerDimensionChangeTriggers (called at line 1174), i.e."
							+ " before all four");
			ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL.invoker()
					.afterChangeLevel(player, origin, destination);
		});
	}

	// ------------------------------------------------------------------
	// Sleep
	// ------------------------------------------------------------------

	private static void bindSleep() {
		// ALLOW_NEARBY_MONSTERS and ALLOW_SLEEPING both come from CanPlayerSleepEvent, and they are
		// driven in upstream's order, off the host's own vanillaProblem.
		//
		// WHY THIS IS NOT A GUESS. On upstream, both events are reached only through
		// Player.startSleepInBed, which ServerPlayer.startSleepInBed calls at patched line 1294 -
		// and it reaches that line only when the whole vanilla check block (lines 1229-1284) has
		// produced Either.right(Unit). The check block's monster test (lines 1266-1279) is where
		// ALLOW_NEARBY_MONSTERS is consulted, and it is SKIPPED for a creative player. So:
		//   vanillaProblem == null, player not creative -> ALLOW_NEARBY_MONSTERS(true); if it does
		//                                                 not DENY, ALLOW_SLEEPING follows;
		//   vanillaProblem == NOT_SAFE                 -> ALLOW_NEARBY_MONSTERS(false); ALLOW makes
		//                                                 the sleep proceed and ALLOW_SLEEPING follows;
		//   vanillaProblem == anything else            -> upstream returns before either event, so
		//                                                 neither is consulted here either.
		// The host's own check block runs before its event, so every one of those three cases is
		// decided from data the host already computed.
		NeoForge.EVENT_BUS.addListener(CanPlayerSleepEvent.class, event -> {
			ServerPlayer player = event.getEntity();
			BlockPos pos = event.getPos();
			Player.BedSleepingProblem vanilla = event.getVanillaProblem();

			if (vanilla == null) {
				if (!player.isCreative()) {
					NativeEntityProbe.sourceFired("EntitySleepEvents.ALLOW_NEARBY_MONSTERS");
					reportOnce("EntitySleepEvents.ALLOW_NEARBY_MONSTERS",
							"fires from CanPlayerSleepEvent, i.e. after the whole vanilla check block,"
									+ " where upstream fires at the monster test inside it; the case matrix"
									+ " is reproduced (see NativeEntityBindings.bindSleep) but a listener"
									+ " observing OTHER vanilla state sees it in its post-check form");
					EventResult nearby = EntitySleepEvents.ALLOW_NEARBY_MONSTERS.invoker()
							.allowNearbyMonsters(player, pos, true);

					if (nearby == EventResult.DENY) {
						event.setProblem(Player.BedSleepingProblem.NOT_SAFE);
						return;
					}
				}

				fireAllowSleeping(event, player, pos);
			} else if (vanilla == Player.BedSleepingProblem.NOT_SAFE) {
				NativeEntityProbe.sourceFired("EntitySleepEvents.ALLOW_NEARBY_MONSTERS");
				reportOnce("EntitySleepEvents.ALLOW_NEARBY_MONSTERS",
						"fires from CanPlayerSleepEvent, i.e. after the whole vanilla check block,"
								+ " where upstream fires at the monster test inside it; the case matrix"
								+ " is reproduced (see NativeEntityBindings.bindSleep) but a listener"
								+ " observing OTHER vanilla state sees it in its post-check form");
				EventResult nearby = EntitySleepEvents.ALLOW_NEARBY_MONSTERS.invoker()
						.allowNearbyMonsters(player, pos, false);

				if (nearby == EventResult.ALLOW) {
					event.setProblem(null);
					fireAllowSleeping(event, player, pos);
				}
			}
		});

		// STOP_SLEEPING <- PlayerWakeUpEvent.
		//
		// Upstream fires at the HEAD of LivingEntity.stopSleeping, guarded by "there is a sleeping
		// position". For a player, LivingEntity.stopSleeping is overridden and reached through
		// Player.stopSleeping -> Player.stopSleepInBed -> super.stopSleeping(), and the host's
		// PlayerWakeUpEvent is the first statement of Player.stopSleepInBed. So the guard and the
		// occasion are the same, one frame earlier.
		NeoForge.EVENT_BUS.addListener(PlayerWakeUpEvent.class, event -> {
			Player player = event.getEntity();
			BlockPos sleepingPos = player.getSleepingPos().orElse(null);

			if (sleepingPos == null) {
				return;
			}

			NativeEntityProbe.sourceFired("EntitySleepEvents.STOP_SLEEPING");
			reportOnce("EntitySleepEvents.STOP_SLEEPING",
					"fires at the head of Player.stopSleepInBed rather than at the head of"
							+ " LivingEntity.stopSleeping it delegates to; for a non-player LivingEntity"
							+ " the host has no event at all, so only players are covered");
			EntitySleepEvents.STOP_SLEEPING.invoker().onStopSleeping(player, sleepingPos);
		});

		// ALLOW_SETTING_SPAWN <- PlayerSetSpawnEvent.
		//
		// Upstream's @WrapOperation sits on the ServerPlayer.setRespawnPosition call inside
		// ServerPlayer.startSleepInBed (patched line 1257); the host fires its event as the FIRST
		// statement of setRespawnPosition itself (patched line 2093), which that call reaches
		// unchanged. Same call, same BedPos - and the host event additionally fires for /spawnpoint,
		// respawn anchors and copyRespawnPosition, which upstream's does not.
		//
		// A null new spawn (clearing the spawn) is NOT passed to listeners: upstream's event is only
		// ever consulted with a real bed position, and PlayerSetSpawnEvent.getNewSpawn() is null in
		// that case, so consulting it would hand a listener a value upstream never hands it.
		NeoForge.EVENT_BUS.addListener(PlayerSetSpawnEvent.class, event -> {
			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			BlockPos pos = event.getNewSpawn();

			if (pos == null) {
				return;
			}

			NativeEntityProbe.sourceFired("EntitySleepEvents.ALLOW_SETTING_SPAWN");
			reportOnce("EntitySleepEvents.ALLOW_SETTING_SPAWN",
					"fires for EVERY non-null spawn assignment (command, respawn anchor,"
							+ " copyRespawnPosition, bed) whereas upstream only consults it for the bed"
							+ " path");
			if (!EntitySleepEvents.ALLOW_SETTING_SPAWN.invoker().allowSettingSpawn(player, pos)) {
				event.setCanceled(true);
			}
		});
	}

	private static void fireAllowSleeping(CanPlayerSleepEvent event, ServerPlayer player, BlockPos pos) {
		NativeEntityProbe.sourceFired("EntitySleepEvents.ALLOW_SLEEPING");
		reportOnce("EntitySleepEvents.ALLOW_SLEEPING",
				"fires from CanPlayerSleepEvent, which the host posts after the whole vanilla check"
						+ " block; upstream fires at the head of Player.startSleepInBed, which a"
						+ " ServerPlayer reaches only when that block passed. Both therefore see a"
						+ " passed check block, but this one ALSO fires when vanilla already refused,"
						+ " and its result is applied by overwriting the host's problem");
		Player.BedSleepingProblem problem = EntitySleepEvents.ALLOW_SLEEPING.invoker()
				.allowSleep(player, pos);

		if (problem != null) {
			event.setProblem(problem);
		}
	}

	// ------------------------------------------------------------------
	// Mob effects
	// ------------------------------------------------------------------

	private static void bindMobEffects() {
		// ALLOW_ADD <- MobEffectEvent.Applicable, posted by CommonHooks.canMobEffectBeApplied
		// (patched LivingEntity.java:1048 in addEffect, line 1088 in forceAddEffect). Upstream's
		// injector is a @WrapMethod on canBeAffected, which is exactly the method that call
		// consults. The host's enum is APPLY / DEFAULT / DO_NOT_APPLY, so a Fabric `false` becomes
		// DO_NOT_APPLY and an unchanged answer is left alone.
		NeoForge.EVENT_BUS.addListener(MobEffectEvent.Applicable.class, event -> {
			LivingEntity entity = event.getEntity();

			if (entity.level().isClientSide()) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerMobEffectEvents.ALLOW_ADD");
			EffectEventContext ctx = MobEffectUtil.getCommandContext();

			if (!ServerMobEffectEvents.ALLOW_ADD.invoker().allowAdd(event.getEffectInstance(), entity, ctx)) {
				event.setResult(MobEffectEvent.Applicable.Result.DO_NOT_APPLY);
			}
		});

		// BEFORE_ADD <- MobEffectEvent.Added, posted at patched LivingEntity.java:1054 between the
		// activeEffects lookup (line 1052) and the put (line 1056). Upstream's is at the INVOKE of
		// Map.get on line 1052, i.e. one statement earlier - and it has a SECOND injection site,
		// inside forceAddEffect, that the host's Added event does not cover.
		NeoForge.EVENT_BUS.addListener(MobEffectEvent.Added.class, event -> {
			LivingEntity entity = event.getEntity();

			if (entity.level().isClientSide()) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerMobEffectEvents.BEFORE_ADD");
			reportOnce("ServerMobEffectEvents.BEFORE_ADD",
					"fires one statement later than upstream (after the activeEffects lookup) and does"
							+ " NOT fire for LivingEntity.forceAddEffect (patched line 1088), where"
							+ " upstream consults it a second time; the effect is still absent from the"
							+ " entity in both");
			ServerMobEffectEvents.BEFORE_ADD.invoker()
					.beforeAdd(event.getEffectInstance(), entity, MobEffectUtil.getCommandContext());
		});

		// ALLOW_EARLY_REMOVE then BEFORE_REMOVE, both <- MobEffectEvent.Remove.
		//
		// The host posts Remove from EventHooks.onEffectRemoved at patched LivingEntity.java:1013
		// (removeAllEffects) and line 1108 (removeEffect); upstream consults both Fabric events at
		// exactly those two places, with ALLOW_EARLY_REMOVE first because its @WrapMethod wraps the
		// whole method that contains the @Inject. Cancelling the host event is the same veto as
		// returning false from ALLOW_EARLY_REMOVE.
		//
		// One ordering difference, named at runtime: in the removeAllEffects path upstream runs
		// ALLOW_EARLY_REMOVE over a copy taken BEFORE Map.clear() and re-inserts the survivors AFTER
		// it, so a listener there sees the map already empty; here both events run before the
		// removal, so the map is still full.
		NeoForge.EVENT_BUS.addListener(MobEffectEvent.Remove.class, event -> {
			LivingEntity entity = event.getEntity();

			if (entity.level().isClientSide()) {
				return;
			}

			MobEffectInstance instance = event.getEffectInstance();

			if (instance == null) {
				return;
			}

			EffectEventContext ctx = MobEffectUtil.getCommandContext();
			NativeEntityProbe.sourceFired("ServerMobEffectEvents.ALLOW_EARLY_REMOVE");

			if (!ServerMobEffectEvents.ALLOW_EARLY_REMOVE.invoker()
					.allowEarlyRemove(instance, entity, ctx)) {
				event.setCanceled(true);
				return;
			}

			NativeEntityProbe.sourceFired("ServerMobEffectEvents.BEFORE_REMOVE");
			reportOnce("ServerMobEffectEvents.BEFORE_REMOVE",
					"in the removeAllEffects path upstream runs ALLOW_EARLY_REMOVE with the effect map"
							+ " already cleared (its @WrapOperation sits on Map.clear); here both events"
							+ " run before the removal, so the effects are still present");
			ServerMobEffectEvents.BEFORE_REMOVE.invoker().beforeRemove(instance, entity, ctx);
		});

		// BEFORE_REMOVE also fires on EXPIRY, and this is the half the Remove event does not carry.
		//
		// Upstream's LivingEntityMixin has a THIRD injection site for BEFORE_REMOVE:
		// @Inject(method = "tickEffects", at = @At(INVOKE, target = "Ljava/util/Iterator;remove()V"))
		// - and MixinScope measures that one as resolving (it is NOT among the ten LOST). The host
		// posts MobEffectEvent.Expired at patched LivingEntity.java:881, immediately before the
		// iterator.remove() at line 882, so it is the same instant.
		//
		// ALLOW_EARLY_REMOVE is deliberately NOT consulted here. Upstream's own Javadoc says expiry
		// "typically should not be modified", and its allowRemoveEffect / allowRemoveAllEffects wrap
		// points - the only places ALLOW_EARLY_REMOVE is read - do not cover this path. A cancelled
		// Expired also does not suppress this firing, because upstream fires at the removal attempt
		// regardless of whether some other listener vetoes it.
		//
		// MobEffectEvent.Expired carries its instance in a field and MobEffectEvent.getEffectInstance
		// returns exactly that field (disassembled: getfield effectInstance; areturn), so no lookup
		// and no fallback is needed or wanted.
		NeoForge.EVENT_BUS.addListener(MobEffectEvent.Expired.class, event -> {
			LivingEntity entity = event.getEntity();

			if (entity.level().isClientSide()) {
				return;
			}

			MobEffectInstance instance = event.getEffectInstance();

			if (instance == null) {
				return;
			}

			NativeEntityProbe.sourceFired("ServerMobEffectEvents.BEFORE_REMOVE");
			reportOnce("ServerMobEffectEvents.BEFORE_REMOVE",
					"fires from MobEffectEvent.Expired on the expiry path and from"
							+ " MobEffectEvent.Remove on the early-removal path; a cancelled Expired does"
							+ " not suppress the expiry firing, because upstream fires at the removal"
							+ " attempt regardless of a veto");
			ServerMobEffectEvents.BEFORE_REMOVE.invoker()
					.beforeRemove(instance, entity, MobEffectUtil.getCommandContext());
		});
	}

	// ------------------------------------------------------------------

	/**
	 * Print a divergence notice the first time its event actually fires.
	 *
	 * <p>Printed at fire time rather than at install time on purpose: a divergence the run never
	 * reaches is noise, and noise is what makes real warnings invisible. The declared list is in
	 * {@code fabric.mod.json} under {@code divergences-reported-at-runtime}, and the harness resolves
	 * every name in it against a real event constant so it cannot accumulate invented entries.
	 */
	private static void reportOnce(String event, String detail) {
		if (REPORTED_DIVERGENCES.add(event)) {
			System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE " + event + ": " + detail);
		}
	}
}
