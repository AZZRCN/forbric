package net.fabricmc.fabric.mixin.entity.event;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.fabricmc.fabric.impl.entity.event.effect.MobEffectUtil;
import net.fabricmc.fabric.api.entity.event.v1.effect.ServerMobEffectEvents;
import net.minecraft.world.effect.MobEffectInstance;
import java.util.Collection;
import java.util.Optional;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import net.fabricmc.fabric.api.entity.event.v1.EntityElytraEvents;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.util.EventResult;
import net.fabricmc.fabric.impl.entity.event.AllowDeathProbe;

/**
 * Instrumentation for ALLOW_DEATH, round three.
 *
 * <p>Two probes, because one was not enough. Round two proved the redirect sits on the right instruction
 * (guard true, verdicts differing) yet a denied, healed entity was still removed at tick 214. So this class
 * also records every die() call with the first stack frame outside LivingEntity - that frame answers "who
 * killed it", and it decides whether the redirect must move or whether the event is genuinely unavailable
 * on this host.
 */
@Mixin(LivingEntity.class)
public class LivingEntityMixin {
    @Redirect(method = "hurtServer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/LivingEntity;isDeadOrDying()Z",
                    ordinal = 1))
    boolean forbric$allowDeath(LivingEntity entity, ServerLevel level, DamageSource source, float amount) {
        boolean dying = entity.isDeadOrDying();
        boolean verdict = dying
                && ServerLivingEntityEvents.ALLOW_DEATH.invoker().allowDeath(entity, source, amount);

        AllowDeathProbe.record(entity.getType().toShortString(), dying, entity.getHealth(), verdict);

        return verdict;
    }

    @Inject(method = "die", at = @At("HEAD"))
    private void forbric$onDie(DamageSource source, CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        AllowDeathProbe.recordDie(self.getType().toShortString(), self.getHealth(), firstCaller());
    }

    private static String firstCaller() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String cls = frame.getClassName();

            if (cls.equals(LivingEntityMixin.class.getName())
                    || cls.startsWith("net.minecraft.world.entity.LivingEntity")) {
                continue;
            }

            return cls + "#" + frame.getMethodName();
        }

        return "(unknown)";
    }

    /**
     * Fires {@link EntitySleepEvents#START_SLEEPING} after the entity is asleep.
     *
     * <p>Wired 2026-10-24. The sleep family was refused together, and the refusal text was about the host
     * having no sleep hook - true of EVENTS, and irrelevant for this one: {@code startSleeping} is a plain
     * public method on {@code LivingEntity}, present in the deployed jar, so the port is mechanical.
     *
     * <p>STOP_SLEEPING is deliberately NOT added here: this module already dispatches it from the host
     * {@code PlayerWakeUpEvent}, and a second dispatch would deliver every wake-up twice.
     *
     * <p>The other four sleep events stay refused for now: they need {@code lambda$checkBedExists$0},
     * {@code lambda$stopSleeping$0/1} and the {@code Level.setBlock} redirect, each of which deserves
     * its own measurement rather than being bundled into a change that claims to be finished. The one
     * exception is {@code MODIFY_WAKE_UP_POSITION}, whose anchor - {@code BedBlock.findStandUpPosition}
     * inside the same {@code lambda$stopSleeping$0} - was measured present on 2026-10-25 and is wired
     * by {@link #forbric$modifyWakeUpPosition} below.
     */
    @Inject(method = "startSleeping", at = @At("RETURN"))
    private void forbric$onStartSleeping(BlockPos pos, CallbackInfo ci) {
        EntitySleepEvents.START_SLEEPING.invoker().onStartSleeping((LivingEntity) (Object) this, pos);
    }

    /**
     * Fires {@link EntitySleepEvents#MODIFY_WAKE_UP_POSITION} where upstream does, and honours the
     * result exactly as upstream does.
     *
     * <p>Wired 2026-10-25. The refusal said the value being replaced "is not exposed by any NeoForge
     * event: PlayerWakeUpEvent carries two booleans and nothing else" - true about EVENTS, and
     * irrelevant here. Upstream's own injector is a {@code @Redirect} on
     * {@code BedBlock.findStandUpPosition} inside {@code LivingEntity.lambda$stopSleeping$0}, and that
     * call site is still there in the deployed jar, unchanged:
     *
     * <pre>{@code
     * private void lambda$stopSleeping$0(net.minecraft.core.BlockPos);
     *         58: invokestatic  #4405    // Method net/minecraft/world/level/block/BedBlock.findStandUpPosition:(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/CollisionGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;F)Ljava/util/Optional;
     * }</pre>
     *
     * <p>Measured with {@code javap -p -c -l} against
     * {@code minecraft-patched-26.2.0.88.jar}: exactly one occurrence in that lambda, and
     * {@code stopSleeping} is its only caller. So this needs no host event at all - the seam is the
     * method itself, the same way {@code START_SLEEPING} is.
     *
     * <p>{@code @WrapOperation} rather than upstream's {@code @Redirect} because the original call is
     * CONDITIONAL: upstream passes {@code null} to the event for a block that is not a vanilla
     * {@link BedBlock} rather than asking vanilla for a position that a modded bed cannot have. With
     * {@code @WrapOperation} that is one guarded {@code original.call}; with {@code @Redirect} it is a
     * second static dispatch, which is what upstream wrote (and why upstream's handler is longer than
     * the logic it performs).
     *
     * <p>The {@code level} argument is the {@link CollisionGetter} the call site passes, i.e. the
     * entity's own level, and {@code bedState} is re-read from it - upstream does the same, and the
     * re-read is not equivalent to the lambda's local {@code state}: {@code stopSleeping} writes the bed
     * back as unoccupied (offset 41) BEFORE asking for the stand-up position (offset 58), so the state
     * a listener sees already has {@code OCCUPIED=false}. That ordering is upstream's, not a choice
     * made here.
     *
     * <p>Return value: {@code Optional.ofNullable(...)}, i.e. a listener that returns {@code null}
     * supplies NO position and the host falls back to the block above the bed - upstream's
     * {@code orElseGet} at offsets 61-67. It does not mean "keep vanilla"; passing the received
     * argument through is what keeps vanilla, and with no listeners registered the invoker returns
     * that argument unchanged.
     */
    @Dynamic("lambda$stopSleeping$0: synthetic lambda body for Optional.ifPresent in stopSleeping")
    @WrapOperation(method = "lambda$stopSleeping$0(Lnet/minecraft/core/BlockPos;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/BedBlock;findStandUpPosition(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/CollisionGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;F)Ljava/util/Optional;"))
    private Optional<Vec3> forbric$modifyWakeUpPosition(EntityType<?> type, CollisionGetter level, BlockPos pos,
            Direction direction, float yaw, Operation<Optional<Vec3>> original) {
        BlockState bedState = level.getBlockState(pos);
        Optional<Vec3> vanilla = bedState.getBlock() instanceof BedBlock
                ? original.call(type, level, pos, direction, yaw)
                : Optional.empty();
        Vec3 modified = EntitySleepEvents.MODIFY_WAKE_UP_POSITION.invoker()
                .modifyWakeUpPosition((LivingEntity) (Object) this, pos, bedState, vanilla.orElse(null));

        return Optional.ofNullable(modified);
    }

    /**
     * Fires {@link EntitySleepEvents#SET_BED_OCCUPATION_STATE} at the two points where the host writes
     * the bed's occupation state, and skips that write only when a listener says it handled it.
     *
     * <p>Wired 2026-10-25. The refusal said upstream's {@code @Redirect} on {@code Level.setBlock}
     * "measures BOTH selectors as LOST" - true, and incomplete: the write did not disappear, it moved
     * into a virtual call. Measured with {@code javap -p -c -l} on
     * {@code minecraft-patched-26.2.0.88.jar}, exactly one occurrence in each of the two methods
     * upstream selects:
     *
     * <pre>{@code
     * public void startSleeping(net.minecraft.core.BlockPos);
     *         41: invokevirtual #4157    // Method net/minecraft/world/level/block/state/BlockState.setBedOccupied:(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;Z)V
     * private void lambda$stopSleeping$0(net.minecraft.core.BlockPos);
     *         41: invokevirtual #4157    // Method ...BlockState.setBedOccupied:(...;Z)V
     * }</pre>
     *
     * <p>The receiver of that call is exactly upstream's {@code originalState = level.getBlockState(pos)}
     * - the host read it a few offsets earlier and passes it as the receiver - so the state handed to a
     * listener is the real one, not the red-bed substitute upstream had to invent. {@code occupied} is
     * the boolean the host is about to write: {@code true} entering sleep, {@code false} leaving it. On
     * the wake path the state still carries {@code OCCUPIED=true} while {@code occupied} is {@code false}
     * (old state, new value), which is the contract upstream's two selectors share.
     *
     * <p>Both selectors are named with their descriptors because both are needed: one is the write on the
     * way in, the other on the way out, and a port that wired only one of them would leave the bed
     * occupied forever after an entity woke up.
     *
     * <p>Return value: {@code true} from the event means "a listener applied the occupation state
     * itself", so the host's write is skipped; {@code false} calls the original. With no listeners
     * registered the array-backed invoker returns {@code false}, so the host performs the identical
     * write it would have performed without this module - the hook is a strict pass-through then.
     */
    @Dynamic("lambda$stopSleeping$0: synthetic lambda body for Optional.ifPresent in stopSleeping")
    @WrapOperation(method = {"startSleeping(Lnet/minecraft/core/BlockPos;)V",
            "lambda$stopSleeping$0(Lnet/minecraft/core/BlockPos;)V"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;setBedOccupied(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;Z)V"))
    private void forbric$setBedOccupationState(BlockState bedState, Level level, BlockPos pos, LivingEntity sleeper,
            boolean occupied, Operation<Void> original) {
        if (EntitySleepEvents.SET_BED_OCCUPATION_STATE.invoker()
                .setBedOccupationState((LivingEntity) (Object) this, pos, bedState, occupied)) {
            return;
        }

        original.call(bedState, level, pos, sleeper, occupied);
    }

    /**
     * Fires {@link EntitySleepEvents#ALLOW_BED} where upstream does, with the host's own per-sleeper
     * answer as {@code vanillaResult}.
     *
     * <p>Wired 2026-10-25. Upstream consults this event from TWO injectors, and the refusal for this
     * event was written against the pair. Only one of them is ported, and that is complete rather than
     * partial: the second was a {@code @ModifyVariable} over {@code Level.getBlockState} that REPLACED
     * the state with {@code Blocks.BED.red().defaultBlockState()} purely so vanilla's
     * {@code instanceof BedBlock} test would pass for a custom bed. This host has no such
     * {@code instanceof} left to satisfy - both halves are virtual calls now:
     * {@code BlockState.isBed(BlockGetter, BlockPos, LivingEntity)}, whose default body is
     * {@code block instanceof BedBlock} and which a bed-like block overrides, and
     * {@code BlockState.setBedOccupied(...)} for the write. A block that overrides {@code isBed} is
     * therefore already handled by the host itself, so the substitution would be a no-op at best and a
     * behaviour change at worst - the same conclusion {@code SET_BED_OCCUPATION_STATE} reached about
     * its own red-bed injector.
     *
     * <p>The remaining seam is measured present with {@code javap -p -c -l} on
     * {@code minecraft-patched-26.2.0.88.jar}:
     *
     * <pre>{@code
     * private java.lang.Boolean lambda$checkBedExists$0(net.minecraft.core.BlockPos);
     *        ...
     *         20: areturn
     * }</pre>
     *
     * <p>One occurrence, one return, and {@code checkBedExists} is its only caller
     * ({@code getSleepingPos().map(this::lambda$checkBedExists$0).orElse(false)}, then
     * {@code EventHooks.canEntityContinueSleeping(this, hasBed ? null : OTHER_PROBLEM)}). So the value
     * this injector replaces is the host's own per-sleeper block test, which is exactly upstream's
     * {@code info.getReturnValueZ()} - not a synthesised boolean.
     *
     * <p>{@code PASS} leaves it untouched, {@code ALLOW} forces true, {@code DENY} forces false, and a
     * false result then reaches the host's own {@code CanContinueSleepingEvent} as
     * {@code OTHER_PROBLEM}, which is how a denied sleeper actually wakes.
     */
    @Dynamic("lambda$checkBedExists$0: synthetic lambda body for Optional.map in checkBedExists")
    @Inject(method = "lambda$checkBedExists$0(Lnet/minecraft/core/BlockPos;)Ljava/lang/Boolean;",
            at = @At("RETURN"), cancellable = true)
    private void forbric$allowBed(BlockPos sleepingPos, CallbackInfoReturnable<Boolean> cir) {
        LivingEntity self = (LivingEntity) (Object) this;
        BlockState bedState = self.level().getBlockState(sleepingPos);
        EventResult result = EntitySleepEvents.ALLOW_BED.invoker()
                .allowBed(self, sleepingPos, bedState, cir.getReturnValueZ());

        if (result != EventResult.PASS) {
            cir.setReturnValue(result.allowAction());
        }
    }

    /**
     * Fires {@link EntitySleepEvents#MODIFY_SLEEPING_DIRECTION} from {@code getBedOrientation}, the
     * half of upstream's pair that resolves a sleeper's direction ON DEMAND.
     *
     * <p>Wired 2026-10-25. Upstream wraps {@code BedBlock.getBedOrientation(BlockGetter, BlockPos)} at
     * this point, and that method still exists in the deployed jar - but it has NO call sites in the
     * patched sources. The host replaced it with a virtual call on the state, measured with
     * {@code javap -p -c -l} on 2026-10-25:
     *
     * <pre>{@code
     * public net.minecraft.core.Direction getBedOrientation();
     *         50: invokevirtual #4194    // Method net/minecraft/world/level/block/state/BlockState.getBedDirection:(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Direction;
     * }</pre>
     *
     * <p>Exactly one occurrence, and it is the state-level replacement - which is strictly better than
     * upstream's target, because {@code IBlockExtension.getBedDirection} is a default a bed-like block
     * can override, so a custom bed supplies its own direction before this event is even consulted. For
     * every vanilla bed the two are the same {@code FACING} read.
     *
     * <p>The receiver is the state the host read at the sleeping position, so the direction handed to a
     * listener is the host's own answer, not a synthesised one.
     */
    @WrapOperation(method = "getBedOrientation",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;getBedDirection(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Direction;"))
    private Direction forbric$modifySleepingDirection(BlockState bedState, LevelReader level, BlockPos pos,
            Operation<Direction> original) {
        Direction direction = original.call(bedState, level, pos);

        return EntitySleepEvents.MODIFY_SLEEPING_DIRECTION.invoker()
                .modifySleepDirection((LivingEntity) (Object) this, pos, direction);
    }

    /**
     * Fires {@link ServerMobEffectEvents#AFTER_ADD} at the RETURN of {@code onEffectAdded}.
     *
     * <p>Wired 2026-10-24. The module already dispatched ALLOW_ADD and BEFORE_ADD from host events, and the
     * refusal for the AFTER pair said the host has nothing at that moment - which is true: BEFORE_ADD comes
     * from {@code MobEffectEvent.Added}, posted between the map lookup and the map put, so it is by definition
     * not "after". The method that runs after the effect is in place is {@code onEffectAdded}, a protected
     * method on the entity, so the notification is a method hook.
     *
     * <p>The client guard is upstream's: these are SERVER events, and a client entity has its own effects.
     */
    @Inject(method = "onEffectAdded", at = @At("RETURN"))
    private void forbric$afterAddEffect(MobEffectInstance effectInstance, Entity source, CallbackInfo ci) {
        if (((LivingEntity) (Object) this).level().isClientSide()) {
            return;
        }

        ServerMobEffectEvents.AFTER_ADD.invoker()
                .afterAdd(effectInstance, (LivingEntity) (Object) this, MobEffectUtil.getCommandContext());
    }

    /**
     * Fires {@link ServerMobEffectEvents#AFTER_REMOVE} at the RETURN of {@code onEffectsRemoved}, once per
     * removed instance.
     *
     * <p>The host method takes the whole collection, so a single removal and a bulk {@code removeAllEffects}
     * both arrive here; looping is what makes one listener call correspond to one effect, which is what
     * upstream's contract says.
     */
    @Inject(method = "onEffectsRemoved", at = @At("RETURN"))
    private void forbric$afterRemoveEffects(Collection<MobEffectInstance> collection, CallbackInfo ci) {
        if (((LivingEntity) (Object) this).level().isClientSide()) {
            return;
        }

        for (MobEffectInstance effectInstance : collection) {
            ServerMobEffectEvents.AFTER_REMOVE.invoker()
                    .afterRemove(effectInstance, (LivingEntity) (Object) this, MobEffectUtil.getCommandContext());
        }
    }

    /**
     * Vetoes gliding where the decision is actually made, at the HEAD of {@code canGlide(boolean)}.
     *
     * <p>Wired 2026-10-25. Upstream anchors at the {@code GETSTATIC EquipmentSlot.VALUES} inside
     * {@code canGlide}, and that anchor is not merely absent from this host - it is UNREACHABLE for the
     * case the event exists for. Measured with {@code javap -p -c -l} on
     * {@code minecraft-patched-26.2.0.88.jar}:
     *
     * <pre>{@code
     * protected boolean canGlide(boolean);
     *     24: getstatic NeoForgeMod.GLIDING_FLIGHT
     *     28: getAttributeValue ... / 32: iload_1 / 33: ifeq 48
     *     47: ireturn                 <- the NeoForge-connection short-circuit
     *     48: getstatic #3548         // Field EquipmentSlot.VALUES:Ljava/util/List;   <- upstream's anchor
     * }</pre>
     *
     * <p>For a NeoForge connection - which is what a server is - {@code canGlide} returns
     * {@code glidingFlight > 0} at offset 47 and never reaches offset 48. NeoForge turns an elytra's
     * {@code GLIDER} component into a {@code +1 gliding_flight} modifier, so an elytra-wearing entity
     * ALWAYS takes the short-circuit, and an anchor at the item loop would fire for nothing that can
     * fly. Hooking the HEAD puts the veto before the attribute read, so it is a real veto; and because
     * {@code canGlide()} is a two-line delegate to this overload, the one-argument call is covered too.
     */
    @Inject(method = "canGlide(Z)Z", at = @At("HEAD"), cancellable = true)
    private void forbric$allowElytraFlight(boolean isNeoForgeConnection, CallbackInfoReturnable<Boolean> cir) {
        LivingEntity self = (LivingEntity) (Object) this;

        if (!EntityElytraEvents.ALLOW.invoker().allowElytraFlight(self)) {
            cir.setReturnValue(false);
            // Upstream returns here rather than consulting CUSTOM, and that early return IS the answer
            // to "does the veto hold when the grant says yes": for a vetoed entity the grant is never
            // even asked on this path.
            return;
        }

        if (EntityElytraEvents.CUSTOM.invoker().useCustomElytra(self, false)) {
            // A real grant: vanilla's own answer is replaced, so an entity with no glider and no
            // GLIDING_FLIGHT attribute can fly. This is the path Player.tryToStartFallFlying takes.
            cir.setReturnValue(true);
        }
    }

    /**
     * Re-checks {@link EntityElytraEvents#ALLOW} where vanilla would damage a glider, stops a flight that
     * is already in progress when a listener says no, and hands the per-tick {@code tickElytra = true}
     * consult to {@link EntityElytraEvents#CUSTOM}.
     *
     * <p>Upstream's second anchor, unchanged and measured present: the {@code Util.getRandom} INVOKE at
     * offset 93 of {@code updateFallFlying}, which vanilla reaches only while the entity is fall-flying,
     * only when its own {@code canGlide()} check passed earlier in the same call, and only inside the
     * every-20th-fall-fly-tick branch with a non-empty glider list - hence {@code allow = 1}.
     *
     * <p>Both events are consulted here in sequence, with no early return after the veto, because that
     * is how upstream's handler is written. The consequence is visible in the drive: a tick can show
     * ALLOW vetoing and CUSTOM being asked in the same breath, and the grant's {@code true} cannot undo
     * the veto - the flag is already cleared and the rest of the tick is cancelled.
     *
     * <p>Stopping uses the host's own public {@code stopFallFlying()} rather than writing the shared
     * flag directly: it is what vanilla does, and it keeps this hook off a protected member.
     */
    @Inject(method = "updateFallFlying()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/util/Util;getRandom(Ljava/util/List;Lnet/minecraft/util/RandomSource;)Ljava/lang/Object;"),
            allow = 1, cancellable = true)
    private void forbric$allowElytraTick(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;

        if (!EntityElytraEvents.ALLOW.invoker().allowElytraFlight(self)) {
            if (!self.level().isClientSide()) {
                self.stopFallFlying();
            }

            ci.cancel();
        }

        if (EntityElytraEvents.CUSTOM.invoker().useCustomElytra(self, true)) {
            // The per-tick half of a custom elytra: skip vanilla's own glider handling for this tick,
            // which is where a custom elytra consumes its own resources instead.
            ci.cancel();
        }
    }
}
