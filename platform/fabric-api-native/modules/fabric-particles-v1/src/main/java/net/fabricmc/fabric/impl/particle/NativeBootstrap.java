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

package net.fabricmc.fabric.impl.particle;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.particle.v1.FabricBlockParticleOption;

/**
 * The module's {@code main} entrypoint, and its guard.
 *
 * <h2>Why there is a guard at all</h2>
 * Every one of this module's mixing facts is silent when it fails. The interface injection that
 * makes {@code BlockParticleOption} implement {@link FabricBlockParticleOption} is applied by
 * {@code platform/bootstrap} at discovery time and the mixin that answers {@code getBlockPos()} and
 * writes {@code pos} is merged by Mixin later; if either is missing, a mod's
 * {@code option.getBlockPos()} does not fail at startup - it throws
 * {@code AssertionError("Implemented in Mixin")} at the first particle, deep in a tick. The new
 * {@code @Shadow} on the host's {@code pos} does make Mixin fail at apply time if the field itself
 * disappears, but that is the only half it covers: the interface injection, the field being widened
 * to non-final, and the setter's mutation are all invisible to {@code required: true}. The guard is
 * therefore the only thing that measures the bridge.
 *
 * <h2>Server and client, stated explicitly</h2>
 * This is a <b>{@code main}</b> entrypoint on a module whose {@code environment} is {@code "*"}, so
 * it runs on a <b>dedicated server</b> as well as on a client - and deliberately so: the facts it
 * measures ({@code BlockParticleOption} implements the injected interface; {@code getBlockPos()}
 * answers from the host's own field; the host's three-argument constructor exists;
 * {@code fabric_setBlockPos} writes that field in place) are common, not client-only. The
 * client-only half of this module - {@code ParticleProviderRegistry},
 * {@code ParticleGroupRegistry}, {@code ParticleRenderEvents}, the four client mixins - is measured
 * by the client launch and by {@code ContractCheck}, not here, because every class it names is
 * {@code net.minecraft.client.*}.
 *
 * <h2>A guard thrown out of an event bus is fatal, so this one is not on an event bus</h2>
 * {@code install()} runs once, from Fabric's own entrypoint driver at node P09, on the thread that
 * drives mod initialisation. It registers no listener and throws only on a <i>measured</i> wrong
 * state. A state it cannot measure is printed as a NAMED SKIP and never thrown.
 */
public final class NativeBootstrap implements ModInitializer {
	public static final String TAG = "[Forbric] fabric-particles-v1 native";

	@Override
	public void onInitialize() {
		install();
	}

	public static void install() {
		Class<?> optionClass = BlockParticleOption.class;

		// --- PV-G1: the interface injection really happened ------------------------------------
		if (!FabricBlockParticleOption.class.isAssignableFrom(optionClass)) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G1: " + optionClass.getName() + " does not implement "
							+ FabricBlockParticleOption.class.getName() + ", so the class tweaker's"
							+ " `transitive-inject-interface net/minecraft/core/particles/BlockParticleOption"
							+ " net/fabricmc/fabric/api/particle/v1/FabricBlockParticleOption` did not reach the loaded"
							+ " class. Every mod call to FabricBlockParticleOption.getBlockPos() would fail with"
							+ " IncompatibleClassChangeError at the mod's own call site.");
		}

		// --- PV-G2: the host's own field is the single source of truth -------------------------
		Field posField;
		try {
			posField = optionClass.getDeclaredField("pos");
		} catch (NoSuchFieldException e) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G2: " + optionClass.getName() + " declares no field named `pos`;"
							+ " this module forwards FabricBlockParticleOption.getBlockPos() to it, so there is"
							+ " nothing to forward to.", e);
		}

		if (posField.getType() != BlockPos.class) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G2: " + optionClass.getName() + ".pos is of type "
							+ posField.getType().getName() + ", not " + BlockPos.class.getName()
							+ " (modifiers=" + java.lang.reflect.Modifier.toString(posField.getModifiers())
							+ "). The comparison is printed because a retyped field is exactly how this host"
							+ " breaks member lookups silently.");
		}

		// --- PV-G3: the host's three-argument constructor is the mechanism the two obsoletions rest on
		try {
			optionClass.getConstructor(ParticleType.class, BlockState.class, BlockPos.class);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G3: " + optionClass.getName() + " has no public"
							+ " (ParticleType, BlockState, BlockPos) constructor. This module's factory builds options"
							+ " through it, and the OBSOLETED verdicts on upstream's EntityMixin and LivingEntityMixin"
							+ " rest on the host's own patch using that same constructor.", e);
		}

		// --- PV-G4 / PV-G5: the bridge answers, in both directions -----------------------------
		Method getBlockPos;
		try {
			getBlockPos = optionClass.getDeclaredMethod("getBlockPos");
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G4: " + optionClass.getName() + " does not declare getBlockPos(),"
							+ " so the mixin's forwarding method was not merged and a mod's call would reach the"
							+ " interface default and throw AssertionError(\"Implemented in Mixin\").", e);
		}

		ParticleType<BlockParticleOption> type;
		BlockState state;

		try {
			type = ParticleTypes.BLOCK;
			state = Blocks.AIR.defaultBlockState();
		} catch (Throwable t) {
			// A NAMED SKIP, never a throw: this state is unmeasurable here, and "could not measure" and
			// "measured wrong" are different claims.
			System.out.println(TAG + ": PV-G4/G5 SKIPPED - ParticleTypes/Blocks could not be initialised at this"
					+ " point (" + t.getClass().getName() + ": " + t.getMessage() + "), so the bridge's answers were"
					+ " not driven. Nothing about BlockParticleOption's shape is asserted by this run.");
			return;
		}

		BlockPos sentinel = new BlockPos(1234, 56, -789);
		BlockParticleOption withPos = FabricBlockParticleOption.create(type, state, sentinel);
		BlockPos answered = withPos.getBlockPos();
		// Captured BEFORE PV-G6 mutates the option, so the success line still reports the PV-G5
		// observation rather than the post-mutation null.
		boolean answeredIsTheHostsField = answered == withPos.getPos();

		if (!sentinel.equals(answered)) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G5: FabricBlockParticleOption.create(type, state, "
							+ sentinel + ") then getBlockPos() returned " + answered + " (host getPos()="
							+ withPos.getPos() + ", sameObject=" + (answered == withPos.getPos()) + "). The published"
							+ " contract is that the position handed to create() is the position read back.");
		}

		BlockParticleOption withoutPos = FabricBlockParticleOption.create(type, state, null);

		if (withoutPos.getBlockPos() != null) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-NOT-ARMED PV-G5b: create(type, state, null) then getBlockPos() returned "
							+ withoutPos.getBlockPos() + " instead of null. An always-present answer would be as wrong"
							+ " as an always-null one - Fabric's own contract says null when the position is not"
							+ " applicable.");
		}

		// --- PV-G6: fabric_setBlockPos really MUTATES the host's own field, in place ---------------
		//
		// This member used to be refused on the claim that `pos` was final and had no forwarding
		// target. That claim was false here: the class tweaker's `mutable field .../BlockParticleOption
		// pos` clears ACC_FINAL at run time, so the mixin's @Shadow write is legal. The guard is
		// therefore the opposite of the old one, and it still fails in both directions:
		//   (a) the write must change the same object's position (a mixin that stopped applying, or a
		//       field the tweaker failed to widen, leaves it unchanged or throws), and
		//   (b) the change must stay on that ONE instance - a rebuilt option and an untouched option
		//       are the controls that separate mutation from replacement.
		if (java.lang.reflect.Modifier.isFinal(posField.getModifiers())) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: " + optionClass.getName() + ".pos still reports"
							+ " `final` on the LOADED class (modifiers="
							+ java.lang.reflect.Modifier.toString(posField.getModifiers()) + "). The class"
							+ " tweaker's `mutable field .../BlockParticleOption pos Lnet/minecraft/core/BlockPos;`"
							+ " did not reach the loaded class, so fabric_setBlockPos cannot write it in place.");
		}

		BlockPos mutatedTo = new BlockPos(-321, 7, 654);
		int identityBefore = System.identityHashCode(withPos);
		((BlockParticleOptionExtension) withPos).fabric_setBlockPos(mutatedTo);
		BlockPos mutatedPos = withPos.getBlockPos();
		BlockPos hostAfter = withPos.getPos();

		if (!mutatedTo.equals(mutatedPos)) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: fabric_setBlockPos(" + mutatedTo + ") on an"
							+ " option created with " + sentinel + " left getBlockPos()=" + mutatedPos
							+ " (host getPos()=" + hostAfter + ", sameObject="
							+ (mutatedPos == hostAfter) + "). The setter must write the host's own `pos`"
							+ " field in place; the class tweaker's `mutable field .../BlockParticleOption pos`"
							+ " directive is what makes that write legal, and a mixin that stopped applying would"
							+ " leave the position unchanged.");
		}

		// The interface answer and the HOST's own getter must agree. Without this half, a
		// getBlockPos() that invented a new position while leaving `pos` alone would pass every
		// assertion above - and would not be mutation of the host's field at all.
		if (!mutatedTo.equals(hostAfter)) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: getBlockPos() answered " + mutatedPos
							+ " after fabric_setBlockPos(" + mutatedTo + "), but the host's own getPos() still"
							+ " returns " + hostAfter + ". The write must land in the host's field; a forwarding"
							+ " method that answers independently is not the mutation upstream's contract asks for.");
		}

		if (System.identityHashCode(withPos) != identityBefore) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: the option's identity changed across"
							+ " fabric_setBlockPos (" + identityBefore + " -> "
							+ System.identityHashCode(withPos) + "). Upstream's contract is mutation of the"
							+ " option, not replacement of it.");
		}

		BlockParticleOption replacement = FabricBlockParticleOption.create(type, state, mutatedTo);

		if (replacement == withPos) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: a separately constructed option carrying "
							+ mutatedTo + " is the SAME instance as the mutated one, so this run could not"
							+ " distinguish mutation from replacement. A control that cannot differ is not a"
							+ " control.");
		}

		if (!mutatedTo.equals(replacement.getBlockPos())) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6: the replacement control with " + mutatedTo
							+ " read back " + replacement.getBlockPos() + ", so the position itself is not"
							+ " round-tripping and the identity comparison above is meaningless.");
		}

		BlockParticleOption untouched = FabricBlockParticleOption.create(type, state, sentinel);

		if (!sentinel.equals(untouched.getBlockPos())) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6b: a freshly constructed option created with "
							+ sentinel + " reads back " + untouched.getBlockPos() + " after the other option was"
							+ " mutated, so the write leaked beyond the instance it was made on.");
		}

		// The nullable direction, which upstream's @Nullable parameter also permits: a one-sided test
		// that only ever writes a non-null value would not prove the field is really assigned.
		((BlockParticleOptionExtension) withPos).fabric_setBlockPos(null);

		if (withPos.getBlockPos() != null) {
			throw new IllegalStateException(
					"FORBRIC-PARTICLES-MUTATION-NOT-ARMED PV-G6c: fabric_setBlockPos(null) left getBlockPos()="
							+ withPos.getBlockPos() + " instead of null.");
		}

		System.out.println(TAG + ": PV-G1..PV-G6 PASSED - "
				+ optionClass.getName() + " implements " + FabricBlockParticleOption.class.getSimpleName()
				+ "; pos field=" + posField.getType().getName() + " " + java.lang.reflect.Modifier.toString(posField.getModifiers())
				+ "; 3-arg ctor present; getBlockPos declared on the target=" + getBlockPos.toGenericString().replace(optionClass.getName() + ".", "")
				+ "; create(pos).getBlockPos()=" + answered + " (identical to getPos() at that point="
				+ answeredIsTheHostsField + ")"
				+ "; create(null).getBlockPos()=null; fabric_setBlockPos(" + mutatedTo + ") mutated the same instance"
				+ " to " + mutatedPos + " and the replacement control was a different instance;"
				+ " fabric_setBlockPos(null) then answered null.");
	}
}
