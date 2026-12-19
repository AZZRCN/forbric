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

package net.fabricmc.fabric.impl.gamerule;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.gamerules.GameRule;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.gamerule.v1.GameRuleBuilder;
import net.fabricmc.fabric.api.gamerule.v1.GameRuleEvents;
import net.fabricmc.fabric.impl.gamerule.rpc.FabricGameRuleType;

/**
 * This module's entrypoint and its install guard. <b>Upstream has no entrypoint at all</b> - this
 * class, the enum it nests and this package's metadata are the only things the module adds to the
 * set upstream's jar ships. Its whole job is to measure, on the LOADED classes of a live game, the
 * four things this module promises, and to say so by name.
 *
 * <h2>The four things nothing static in this tree decides</h2>
 *
 * <ol>
 *   <li><b>GR1 - the built-in GAME_RULE registry really accepts a registration here.</b>
 *       {@code GameRuleBuilder.buildAndRegister} is this module's headline call and it routes
 *       through {@code Registry.register(BuiltInRegistries.GAME_RULE, id, rule)}. Whether that
 *       registry is still writable at the moment a Fabric entrypoint runs is a property of the
 *       HOST, not of this module, and it is not visible in any class file. This clause is the direct
 *       witness to the registry window.</li>
 *   <li><b>GR2 - the {@code RuleTypeExtensions} interface injection landed on the LOADED
 *       {@code GameRule}.</b> {@code GameRuleMixin} is an interface mixin; if it did not apply, the
 *       cast in {@code GameRuleBuilder.build} throws {@code ClassCastException} for every double and
 *       every enum rule while every integer and boolean rule keeps working - a partial failure that
 *       nothing reports.</li>
 *   <li><b>GR3 - the {@code @Unique} INSTANCE field initialiser really was written.</b>
 *       {@code GameRuleMixin} declares {@code @Unique private final List<T> enumSupportedValues =
 *       new ArrayList<>();} and the first thing that touches it is
 *       {@code fabric_setSupportedEnumValues}, which calls {@code clear()} on it. On this host a
 *       mixin's {@code @Unique} instance field initialiser can be dropped; for a {@code List} the
 *       dropped initialiser is a {@code NullPointerException} naming the mixin, but for an
 *       {@code int} it would leave a legitimate-looking value and be silent. Building an enum rule
 *       therefore IS the measurement: {@code GameRuleBuilder.forEnum(...).build()} reaches
 *       {@code clear()}.</li>
 *   <li><b>GR4 - the change callback is reachable AND the server really dispatches into it.</b> Two
 *       halves: (a) {@code GameRuleEvents.changeCallback(rule)} must answer with a STABLE event -
 *       the same object on every call, because {@code GameRuleEventsImpl} keys it in an
 *       {@code IdentityHashMap} and a mod that registers on one call and expects another call's
 *       event to fire would silently never be called; and (b) the LOADED {@code MinecraftServer}
 *       must declare Mixin's merged handler for {@code onGameRuleChanged}, i.e. a method taking
 *       exactly {@code (GameRule, Object, CallbackInfo)}. Without (b) the event exists and never
 *       fires.</li>
 * </ol>
 *
 * <h2>Inert but loud</h2>
 *
 * <p>Every clause distinguishes "I could not measure this" - a NAMED SKIP printed to the log and
 * never thrown - from "I measured this and it is wrong", a named failure thrown as
 * {@value #GUARD_FAILURE}. This is a direct consequence of a measured incident in this project
 * (probe/evidence/ENDGAME-2026-10-07.md section 8.2), where a guard threw on a state it had itself
 * measured as legal and failed BOTH harnesses. GR1 and GR3 are hard failures rather than skips
 * because they are this module's own published contract: if {@code buildAndRegister} or
 * {@code build()} throws, the module does not work for any mod, and saying so quietly would be the
 * dishonest answer.
 *
 * <h2>Server versus client</h2>
 *
 * <p>This is a COMMON entrypoint and the module is {@code "environment": "*"}, so it runs on BOTH
 * sides. GR1, GR3 and GR4(a) are side-independent. GR4(b) loads {@code MinecraftServer}, which
 * exists on both sides and is transformed by Mixin on both sides, so it measures on both. Nothing
 * here touches a client-only class: the module's three client mixins are listed under Mixin's own
 * {@code "client"} key and are dropped outright on a dedicated server, and their targets
 * ({@code AbstractGameRulesScreen$RuleList$1}, {@code RuleList}) do not exist in a server jar. What
 * that means for the denominator is stated in the module's evidence file and not claimed here.
 *
 * <h2>Cost</h2>
 *
 * <p>One game rule registered at entrypoint, one enum rule built and discarded (never registered),
 * one event listener on the guard's own rule, and one reflective read of {@code MinecraftServer}.
 * Nothing is registered into the game's rule map that a player sees twice, and the guard is
 * idempotent.
 */
public final class NativeBootstrap implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-game-rule-api-v1");

	/** The failure name. ContractCheck asserts this literal is in the shipped class file. */
	public static final String GUARD_FAILURE = "FORBRIC-GAME-RULE-API-NOT-ARMED";

	/** The guard's own sample rule, registered once. */
	public static final Identifier GUARD_RULE_ID = Identifier.fromNamespaceAndPath("fabric-game-rule-api-v1", "native_guard_rule");

	private static volatile boolean installed;

	public NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		if (installed) {
			return;
		}

		installed = true;
		List<String> skips = new ArrayList<>();
		List<String> failures = new ArrayList<>();

		gr1BuiltInRegistryAcceptsARegistration(skips, failures);
		gr2RuleTypeExtensionOnLoadedClass(skips, failures);
		gr3UniqueFieldInitialiserWasWritten(skips, failures);
		gr4ChangeCallbackWired(skips, failures);

		for (String skip : skips) {
			LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: NAMED SKIP {}", skip);
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException(GUARD_FAILURE + ": " + String.join("; ", failures));
		}

		LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: installed (5 common mixins: GameRuleMixin's"
				+ " RuleTypeExtensions injection onto net.minecraft.world.level.gamerules.GameRule,"
				+ " MinecraftServerMixin's @Inject at RETURN of MinecraftServer.onGameRuleChanged,"
				+ " GameRuleCommandVisitorMixin's @Inject at HEAD of GameRuleCommand$1.visit,"
				+ " GameRuleCommandAccessor's @Invoker on GameRuleCommand.queryRule, and"
				+ " GameRulesServiceGameRuleUpdateMixin's @Inject/@ModifyReturnValue on"
				+ " GameRulesService$GameRuleUpdate). 3 client mixins are gated to Mixin's own \"client\""
				+ " key and are dropped on a dedicated server. Guard clauses: GR1 (registry window),"
				+ " GR2 (interface injection on the loaded GameRule), GR3 (@Unique field initialiser),"
				+ " GR4 (change callback reachable and dispatched). Skips={}", skips);
	}

	/**
	 * GR1 - {@code GameRuleBuilder.buildAndRegister} really registers into the built-in GAME_RULE
	 * registry, and the registry really answers with the same instance afterwards.
	 *
	 * <p>This is the module's headline call, and the only reason it can be a single clause is that
	 * the whole of it is published API: build, register, read back. If the host has frozen
	 * {@code BuiltInRegistries.GAME_RULE} by the time a Fabric entrypoint runs, this throws - and
	 * that is reported as a failure rather than skipped, because a mod calling this from
	 * {@code onInitialize} is exactly what the acceptance bar says must work.
	 */
	private static void gr1BuiltInRegistryAcceptsARegistration(List<String> skips, List<String> failures) {
		GameRule<Integer> registered;

		try {
			registered = GameRuleBuilder.forInteger(7).range(0, 10).buildAndRegister(GUARD_RULE_ID);
		} catch (Throwable t) {
			failures.add("GR1: GameRuleBuilder.forInteger(7).range(0,10).buildAndRegister(" + GUARD_RULE_ID
					+ ") threw " + t.getClass().getName() + ": " + t.getMessage() + ". This is the module's"
					+ " headline call and it routes through Registry.register(BuiltInRegistries.GAME_RULE, ...);"
					+ " a throw here means a Fabric mod cannot register a game rule at its own entrypoint on"
					+ " this host at all");
			return;
		}

		GameRule<?> back;

		try {
			back = BuiltInRegistries.GAME_RULE.getValue(GUARD_RULE_ID);
		} catch (Throwable t) {
			failures.add("GR1: the registration returned " + describe(registered) + " but reading "
					+ GUARD_RULE_ID + " back out of BuiltInRegistries.GAME_RULE threw "
					+ t.getClass().getName() + ": " + t.getMessage());
			return;
		}

		if (back != registered) {
			failures.add("GR1: BuiltInRegistries.GAME_RULE.getValue(" + GUARD_RULE_ID + ") answered "
					+ describe(back) + " and the registration call answered " + describe(registered)
					+ "; the registered instance must be the instance the registry holds");
			return;
		}

		if (registered.defaultValue() == null || !registered.defaultValue().equals(7)) {
			failures.add("GR1: the registered rule's defaultValue() is " + registered.defaultValue()
					+ " and GameRuleBuilder.forInteger(7) promised 7");
			return;
		}

		LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: GR1 PASSED - the built-in GAME_RULE"
				+ " registry (net.minecraft.core.registries.BuiltInRegistries.GAME_RULE) accepted a"
				+ " registration at the entrypoint: {} -> {}, defaultValue={}, category={}, id={}",
				GUARD_RULE_ID, registered, registered.defaultValue(), registered.category(), registered.id());
	}

	/**
	 * GR2 - the {@code RuleTypeExtensions} interface injection is on the LOADED {@code GameRule}.
	 *
	 * <p>Read from {@code GameRule.class} as the game layer loaded it, which is the only place the
	 * merged interface is visible. The failure mode is asymmetric and therefore worth a clause of
	 * its own: an integer or boolean rule never casts, so every "simple" game rule keeps working
	 * while every double and every enum rule throws {@code ClassCastException} out of
	 * {@code GameRuleBuilder.build}.
	 */
	private static void gr2RuleTypeExtensionOnLoadedClass(List<String> skips, List<String> failures) {
		boolean injected;

		try {
			injected = RuleTypeExtensions.class.isAssignableFrom(GameRule.class);
		} catch (Throwable t) {
			skips.add("GR2: RuleTypeExtensions or GameRule is not resolvable from the entrypoint's class"
					+ " loader (" + t.getClass().getName() + ": " + t.getMessage() + "), so the interface"
					+ " injection cannot be measured here.");
			return;
		}

		if (!injected) {
			failures.add("GR2: the LOADED " + GameRule.class.getName() + " does NOT implement "
					+ RuleTypeExtensions.class.getName() + ", so GameRuleMixin did not apply."
					+ " Consequence: GameRuleBuilder.build()'s cast throws ClassCastException for every"
					+ " double rule (FabricGameRuleType.DOUBLE) and every enum rule, while integer and"
					+ " boolean rules keep working - so a mod that registers only an integer rule would"
					+ " never notice. The mixin config is required:true with injectors.defaultRequire=1,"
					+ " so this state means the mixin did not reach the class rather than that it failed");
			return;
		}

		LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: GR2 PASSED - the loaded {} implements {}",
				GameRule.class.getName(), RuleTypeExtensions.class.getName());
	}

	/**
	 * GR3 - the {@code @Unique} INSTANCE field initialiser on {@code GameRuleMixin} was really
	 * written.
	 *
	 * <p>{@code GameRuleMixin} declares
	 * {@code @Unique private final List<T> enumSupportedValues = new ArrayList<>();}. On this host a
	 * mixin's {@code @Unique} instance field initialiser can be dropped, and the field then holds the
	 * JVM default. For this field the default is {@code null}, and the very next thing that happens
	 * to it is {@code fabric_setSupportedEnumValues}, which calls {@code clear()} - so building an
	 * enum rule is the measurement, and the failure is an {@code NPE} naming the mixin.
	 *
	 * <p>The second half of the clause is the one that would catch a DIFFERENT wrong answer: the
	 * initialiser wrote an empty list and the enum rule's supported values were never added. The
	 * values are then read back through the published {@code RuleTypeExtensions} accessors, both
	 * directions, and the cycle is driven once.
	 */
	private static void gr3UniqueFieldInitialiserWasWritten(List<String> skips, List<String> failures) {
		GameRule<GuardEnum> rule;

		try {
			rule = GameRuleBuilder.forEnum(GuardEnum.ALPHA).supportedValues(GuardEnum.ALPHA, GuardEnum.BETA).build();
		} catch (Throwable t) {
			failures.add("GR3: GameRuleBuilder.forEnum(ALPHA).supportedValues(ALPHA, BETA).build() threw "
					+ t.getClass().getName() + ": " + t.getMessage() + ". This build reaches"
					+ " GameRuleMixin.fabric_setSupportedEnumValues, whose first statement is"
					+ " this.enumSupportedValues.clear() - so a NullPointerException here is the dropped"
					+ " @Unique instance field initialiser, measured rather than argued. For this field the"
					+ " JVM default is null and the failure is loud; the same defect on an int @Unique"
					+ " field would leave a legitimate value and be silent");
			return;
		}

		RuleTypeExtensions extensions = (RuleTypeExtensions) (Object) rule;

		if (extensions.fabric_getType() != FabricGameRuleType.ENUM) {
			failures.add("GR3: the built enum rule's fabric type is " + extensions.fabric_getType()
					+ " and GameRuleBuilder.forEnum promises " + FabricGameRuleType.ENUM);
			return;
		}

		List<GuardEnum> seen = new ArrayList<>();

		try {
			for (GuardEnum value : extensions.<GuardEnum>fabric_getSupportedEnumValues()) {
				seen.add(value);
			}
		} catch (Throwable t) {
			failures.add("GR3: fabric_getSupportedEnumValues() on a freshly built enum rule threw "
					+ t.getClass().getName() + ": " + t.getMessage() + ", and the two values passed to"
					+ " supportedValues(ALPHA, BETA) must be readable back");
			return;
		}

		if (!seen.equals(List.of(GuardEnum.ALPHA, GuardEnum.BETA))) {
			failures.add("GR3: fabric_getSupportedEnumValues() answered " + seen + " and"
					+ " supportedValues(ALPHA, BETA) promised [ALPHA, BETA]. An empty list here is the"
					+ " @Unique field initialiser written but the supported values never added - a"
					+ " different wrong answer from the null field, and silent: an enum rule with no"
					+ " supported values registers fine and then refuses every value in the command");
			return;
		}

		GuardEnum cycled;

		try {
			cycled = extensions.fabric_enumCycle(GuardEnum.ALPHA);
		} catch (Throwable t) {
			failures.add("GR3: fabric_enumCycle(ALPHA) threw " + t.getClass().getName() + ": "
					+ t.getMessage() + ", and the published cycle over [ALPHA, BETA] must answer BETA");
			return;
		}

		if (cycled != GuardEnum.BETA) {
			failures.add("GR3: fabric_enumCycle(ALPHA) answered " + cycled + " and the published cycle over"
					+ " [ALPHA, BETA] must answer BETA (index+1 modulo size)");
			return;
		}

		LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: GR3 PASSED - a freshly built enum rule's"
				+ " @Unique enumSupportedValues is non-null and holds {}, and fabric_enumCycle(ALPHA)={}",
				seen, cycled);
	}

	/**
	 * GR4 - the change callback is reachable, stable, and the server really dispatches into it.
	 *
	 * <p>(a) Stability: {@code GameRuleEventsImpl} keys the event in an {@code IdentityHashMap}, so
	 * two calls with the SAME rule must answer the SAME {@code Event} object. A listener registered
	 * through the first call and dispatched through a second one is the ordinary mod pattern, and if
	 * the two calls answered different objects the listener would silently never run.
	 *
	 * <p>The event is then fired directly through the published {@code Event.invoker()}, which is
	 * what {@code MinecraftServer.onGameRuleChanged} does - so this measures the listener path
	 * without needing a running server, and GR4(b) measures separately that the server's own call
	 * site is merged.
	 *
	 * <p>(b) The LOADED {@code MinecraftServer} must declare Mixin's merged handler: a method taking
	 * exactly {@code (GameRule, Object, CallbackInfo)}. {@code @Inject} renames the handler during
	 * merge, so the NAME is not asserted - the parameter shape is, because the parameter shape is
	 * what Mixin validates and what decides whether the call site can reach the body.
	 */
	private static void gr4ChangeCallbackWired(List<String> skips, List<String> failures) {
		GameRule<Integer> rule;

		try {
			rule = GameRuleBuilder.forInteger(3).build();
		} catch (Throwable t) {
			failures.add("GR4: building the guard's callback rule threw " + t.getClass().getName() + ": "
					+ t.getMessage() + ", so the change-callback path cannot be measured");
			return;
		}

		Event<GameRuleEvents.ValueUpdate<Integer>> first;
		Event<GameRuleEvents.ValueUpdate<Integer>> second;

		try {
			first = GameRuleEvents.changeCallback(rule);
			second = GameRuleEvents.changeCallback(rule);
		} catch (Throwable t) {
			failures.add("GR4: GameRuleEvents.changeCallback(rule) threw " + t.getClass().getName() + ": "
					+ t.getMessage() + ". This is the module's second published entry point");
			return;
		}

		if (first == null) {
			failures.add("GR4: GameRuleEvents.changeCallback(rule) answered null, so a mod cannot register"
					+ " a change callback at all");
			return;
		}

		if (first != second) {
			failures.add("GR4(a): two calls to GameRuleEvents.changeCallback with the SAME GameRule"
					+ " instance answered two different Event objects (" + first + " and " + second + "),"
					+ " and GameRuleEventsImpl keys them in an IdentityHashMap so they must be identical."
					+ " A mod that registers a listener on one call and whose callback is dispatched"
					+ " through another would never be called, silently");
			return;
		}

		AtomicInteger calls = new AtomicInteger();
		AtomicReference<Integer> seenValue = new AtomicReference<>();

		try {
			first.register((value, server) -> {
				calls.incrementAndGet();
				seenValue.set(value);
			});
		} catch (Throwable t) {
			failures.add("GR4(a): registering a listener on the change-callback event threw "
					+ t.getClass().getName() + ": " + t.getMessage());
			return;
		}

		try {
			second.invoker().onGameRuleUpdated(11, null);
		} catch (Throwable t) {
			failures.add("GR4(a): firing the change-callback event through Event.invoker() threw "
					+ t.getClass().getName() + ": " + t.getMessage() + ". MinecraftServerMixin dispatches"
					+ " through exactly this call, so a throw here is a throw at the server's call site");
			return;
		}

		if (calls.get() != 1 || !Integer.valueOf(11).equals(seenValue.get())) {
			failures.add("GR4(a): after one Event.invoker().onGameRuleUpdated(11, null) the listener had"
					+ " been called " + calls.get() + " time(s) with value " + seenValue.get()
					+ "; exactly one call carrying 11 is required");
			return;
		}

		// ---- GR4(b): Mixin's merged handler on the LOADED MinecraftServer ----
		Class<?> server;

		try {
			server = Class.forName("net.minecraft.server.MinecraftServer", false,
					NativeBootstrap.class.getClassLoader());
		} catch (Throwable t) {
			skips.add("GR4(b): net.minecraft.server.MinecraftServer is not loadable from the entrypoint's"
					+ " class loader (" + t.getClass().getName() + ": " + t.getMessage() + "), so the"
					+ " merged onGameRuleChanged handler cannot be measured here. This is a server-side"
					+ " dispatch path; on a dedicated server it must be measurable, and if this skip is"
					+ " what a server run prints then the module's change event is NOT wired there");
			return;
		}

		List<String> merged = new ArrayList<>();

		for (Method m : server.getDeclaredMethods()) {
			Class<?>[] p = m.getParameterTypes();

			if (p.length == 3
					&& p[0] == GameRule.class
					&& p[1] == Object.class
					&& p[2].getName().equals("org.spongepowered.asm.mixin.injection.callback.CallbackInfo")) {
				merged.add(m.getName() + "(GameRule, Object, CallbackInfo)");
			}
		}

		if (merged.isEmpty()) {
			failures.add("GR4(b): the LOADED " + server.getName() + " declares no Mixin-merged method with"
					+ " the MinecraftServerMixin handler's shape (GameRule, Object, CallbackInfo), so the"
					+ " @Inject at RETURN of MinecraftServer.onGameRuleChanged is not armed on the class the"
					+ " game runs. Consequence: GameRuleEvents.changeCallback works and NEVER FIRES - the"
					+ " canonical silent failure this project exists to prevent. Every declared MinecraftServer"
					+ " method whose name contains '$' is " + mergedNames(server));
			return;
		}

		LOGGER.info("[Forbric] fabric-game-rule-api-v1 native: GR4 PASSED - changeCallback is stable and"
				+ " fires through Event.invoker() ({} call, value {}), and the loaded {} carries the merged"
				+ " onGameRuleChanged handler as {}", calls.get(), seenValue.get(), server.getName(), merged);
	}

	/** Names and parameter shapes of every declared method of the loaded class whose name contains '$'. */
	private static List<String> mergedNames(Class<?> owner) {
		List<String> out = new ArrayList<>();

		for (Method m : owner.getDeclaredMethods()) {
			if (m.getName().indexOf('$') < 0) {
				continue;
			}

			StringBuilder sb = new StringBuilder(m.getName()).append('(');

			for (Class<?> p : m.getParameterTypes()) {
				if (sb.charAt(sb.length() - 1) != '(') {
					sb.append(',');
				}

				sb.append(p.getName());
			}

			out.add(sb.append(')').toString());
		}

		java.util.Collections.sort(out);
		return out;
	}

	private static String describe(Object o) {
		return o == null ? "null" : o.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(o));
	}

	/** The guard's own sample enum. A mod's enum is the real case; this is the smallest one that runs. */
	public enum GuardEnum {
		ALPHA,
		BETA
	}
}
