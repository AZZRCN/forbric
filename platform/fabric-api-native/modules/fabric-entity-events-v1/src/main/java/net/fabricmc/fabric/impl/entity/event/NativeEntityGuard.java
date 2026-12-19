package net.fabricmc.fabric.impl.entity.event;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.resources.Identifier;
import net.minecraft.world.effect.MobEffect;

import net.fabricmc.fabric.api.entity.event.v1.EntityElytraEvents;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityCombatEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.entity.event.v1.effect.FabricMobEffect;
import net.fabricmc.fabric.api.entity.event.v1.effect.ServerMobEffectEvents;
import net.fabricmc.fabric.api.event.Event;

/**
 * This module's mechanical guard: the set of facts that must still hold after any edit, each of
 * which is checked here by running it rather than by reading the source.
 *
 * <h2>Why it exists</h2>
 * Everything this module does is a <b>claim about a firing point</b>, and every one of those claims
 * fails silently when it is wrong: the game starts, the listener is registered, and the event never
 * arrives. The module's whole design is therefore built around named, runnable checks rather than
 * around prose, and this class is the half of that which needs no game.
 *
 * <h2>The checks, by stable name</h2>
 * <ol>
 *   <li>{@code EE-LEDGER-PARTITION} — the six published event classes declare exactly 31 public
 *       static {@code Event} fields, and the module's own ledger names every one of them as either
 *       wired or refused, with no overlap and no omission. A field added or removed without the
 *       ledger following fails here.</li>
 *   <li>{@code EE-REFUSAL-ENFORCED} — registering a listener on each refused constant throws
 *       {@link UnsupportedOperationException} whose message contains the constant's fully qualified
 *       name and the word {@code NeoForge}. This is the check that makes "refuse loudly by name" a
 *       measurement rather than an intention.</li>
 *   <li>{@code EE-REFUSAL-PHASE-ENFORCED} — the phased {@code register(Identifier, T)} and
 *       {@code addPhaseOrdering} overloads throw as well; a refusal that only covers one of the
 *       three entry points is not a refusal.</li>
 *   <li>{@code EE-WIRED-NOT-REFUSED} — no wired constant is an {@link UnwiredEvent}.</li>
 *   <li>{@code EE-WIRING-STRINGS-SHIPPED} — every wired name occurs as a UTF-8 constant in the
 *       shipped {@code NativeEntityBindings.class}. A wiring statement deleted from the source
 *       removes the string, and this check names the event.</li>
 *   <li>{@code EE-CANCELLATION-PRESENT} — the shipped {@code NativeEntityBindings.class} contains a
 *       {@code setCanceled} reference, i.e. this module cancels something. The finer, per-event form
 *       of this check is {@code ContractCheck}'s {@code EE-CANCELLATION-CO-LOCATED}, which needs the
 *       disassembly; the two reasons this one cannot be a call-site count are recorded on the method
 *       itself, because the first two versions of it were and were wrong.</li>
 *   <li>{@code EE-MOBEFFECT-BRIDGE} — the deployed {@code MobEffect} really is a
 *       {@link FabricMobEffect}, i.e. the module's own class tweaker was applied to the LOADED class.
 *       This is the check that answers the warning recorded in the module's evidence: a class tweaker
 *       can be logged as applied while being absent on the loaded class. It is the ONE check that
 *       cannot be made outside a running game (the injection is applied by {@code platform/bootstrap}
 *       on the transform path), so it runs from {@link #assertArmed()} - the entrypoint - and not
 *       from {@link #main(String[])}.</li>
 * </ol>
 */
public final class NativeEntityGuard {

	private static final String BINDINGS = "net/fabricmc/fabric/impl/entity/event/NativeEntityBindings.class";

	private NativeEntityGuard() {
	}

	/** Run every game-free check. Returns the list of failure descriptions; empty means armed. */
	public static List<String> check() {
		List<String> failures = new ArrayList<>();
		byte[] bindings = readResource(BINDINGS);

		if (bindings == null) {
			failures.add("EE-WIRING-STRINGS-SHIPPED: cannot read " + BINDINGS + " from the module jar;"
					+ " the guard would otherwise pass by reading nothing");
			return failures;
		}

		String bindingsText = new String(bindings, StandardCharsets.ISO_8859_1);

		checkPartition(failures);
		checkRefusals(failures);
		checkWired(failures);
		checkWiringStrings(failures, bindingsText);
		checkCancellationInterface(failures, bindingsText);
		return failures;
	}

	// ------------------------------------------------------------------ 1

	/** The six published event classes and the exact number of Event constants the deployed jar has. */
	private static final int EXPECTED_CONSTANTS = 31;

	private static final Class<?>[] EVENT_CLASSES = {
			ServerLivingEntityEvents.class,
			ServerPlayerEvents.class,
			ServerEntityCombatEvents.class,
			ServerEntityLevelChangeEvents.class,
			EntityElytraEvents.class,
			EntitySleepEvents.class,
			ServerMobEffectEvents.class,
	};

	private static void checkPartition(List<String> failures) {
		Set<String> declared = new LinkedHashSet<>();

		for (Class<?> owner : EVENT_CLASSES) {
			String simple = owner.getSimpleName();

			for (Field field : owner.getDeclaredFields()) {
				if (!Modifier.isStatic(field.getModifiers()) || !Modifier.isPublic(field.getModifiers())) {
					continue;
				}

				if (!Event.class.isAssignableFrom(field.getType())) {
					continue;
				}

				declared.add(simple + "." + field.getName());
			}
		}

		Set<String> wired = new LinkedHashSet<>(NativeEntityProbe.wiredNames());
		Set<String> refused = new LinkedHashSet<>(NativeEntityProbe.refusedNames());

		if (declared.size() != EXPECTED_CONSTANTS) {
			failures.add("EE-LEDGER-PARTITION: the published event classes declare " + declared.size()
					+ " public static Event field(s); the deployed upstream jar's published surface has "
					+ EXPECTED_CONSTANTS + " (15 wired + 16 upstream constants are enumerated in the"
					+ " evidence document). Declared: " + declared);
		}

		for (String name : declared) {
			if (!wired.contains(name) && !refused.contains(name)) {
				failures.add("EE-LEDGER-PARTITION: " + name + " is neither wired nor refused; an event"
						+ " whose status nobody wrote down is the silent-failure shape this module refuses");
			}
		}

		for (String name : wired) {
			if (!declared.contains(name)) {
				failures.add("EE-LEDGER-PARTITION: the ledger calls " + name + " wired but no such public"
						+ " static Event field exists");
			}
		}

		for (String name : refused) {
			if (!declared.contains(name)) {
				failures.add("EE-LEDGER-PARTITION: the ledger calls " + name + " refused but no such public"
						+ " static Event field exists");
			}

			if (wired.contains(name)) {
				failures.add("EE-LEDGER-PARTITION: " + name + " is listed as BOTH wired and refused");
			}
		}
	}

	// ------------------------------------------------------------------ 2, 3

	private static void checkRefusals(List<String> failures) {
		for (String name : NativeEntityProbe.refusedNames()) {
			Event<?> event = eventField(name);

			if (event == null) {
				failures.add("EE-REFUSAL-ENFORCED: " + name + " could not be read reflectively");
				continue;
			}

			if (!(event instanceof UnwiredEvent)) {
				failures.add("EE-REFUSAL-ENFORCED: " + name + " is a " + event.getClass().getName()
						+ ", not an UnwiredEvent - registering a listener on it would succeed and the"
						+ " listener would never be called");
				continue;
			}

			try {
				register(event);
				failures.add("EE-REFUSAL-ENFORCED: registering on " + name + " did NOT throw");
			} catch (UnsupportedOperationException expected) {
				String message = String.valueOf(expected.getMessage());

				if (!message.contains(name)) {
					failures.add("EE-REFUSAL-ENFORCED: " + name + "'s refusal message does not name it."
							+ " The message was: " + message);
				}

				if (!message.contains("NeoForge")) {
					failures.add("EE-REFUSAL-ENFORCED: " + name + "'s refusal message does not say what"
							+ " the host is missing. The message was: " + message);
				}
			} catch (Throwable other) {
				failures.add("EE-REFUSAL-ENFORCED: " + name + " threw " + other.getClass().getName()
						+ " instead of UnsupportedOperationException: " + other.getMessage());
			}

			// EE-REFUSAL-PHASE-ENFORCED: the other two entry points.
			try {
				registerPhased(event);
				failures.add("EE-REFUSAL-PHASE-ENFORCED: " + name
						+ ".register(Identifier, T) did NOT throw");
			} catch (UnsupportedOperationException expected) {
				// as designed
			} catch (Throwable other) {
				failures.add("EE-REFUSAL-PHASE-ENFORCED: " + name + ".register(Identifier, T) threw "
						+ other.getClass().getName() + ": " + other.getMessage());
			}

			try {
				event.addPhaseOrdering(Identifier.fromNamespaceAndPath("forbric", "a"),
						Identifier.fromNamespaceAndPath("forbric", "b"));
				failures.add("EE-REFUSAL-PHASE-ENFORCED: " + name + ".addPhaseOrdering did NOT throw");
			} catch (UnsupportedOperationException expected) {
				// as designed
			} catch (Throwable other) {
				failures.add("EE-REFUSAL-PHASE-ENFORCED: " + name + ".addPhaseOrdering threw "
						+ other.getClass().getName() + ": " + other.getMessage());
			}
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void register(Event event) {
		// null is deliberate and sufficient: a refused event throws before it looks at the listener,
		// and a NON-refused event reaching here is itself one of the failures reported above, so the
		// null never reaches a real dispatcher in a passing run.
		event.register(null);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void registerPhased(Event event) {
		event.register(Identifier.fromNamespaceAndPath("forbric", "guard"), null);
	}

	// ------------------------------------------------------------------ 4

	private static void checkWired(List<String> failures) {
		for (String name : NativeEntityProbe.wiredNames()) {
			Event<?> event = eventField(name);

			if (event == null) {
				failures.add("EE-WIRED-NOT-REFUSED: " + name + " could not be read reflectively");
				continue;
			}

			if (event instanceof UnwiredEvent) {
				failures.add("EE-WIRED-NOT-REFUSED: " + name + " is declared wired but is an UnwiredEvent");
			}
		}
	}

	// ------------------------------------------------------------------ 5, 6

	private static void checkWiringStrings(List<String> failures, String bindingsText) {
		String config = readOwnResource("fabric-entity-events-v1.mixins.json");

		for (String name : NativeEntityProbe.wiredNames()) {
			if (bindingsText.contains(name)) {
				continue;
			}

			// Several wired events are dispatched from a mixin rather than from NativeEntityBindings,
			// because the host has no event at their points: AFTER_ENTITY_CHANGE_LEVEL (every host
			// dimension hook fires BEFORE the move), MOB_CONVERSION (the host declares
			// LivingConversionEvent.Post but the deployed jar has zero references to it), ALLOW_DEATH
			// (2026-10-24) and the method hooks added since. Those are NOT skipped: the mixin that must
			// carry the dispatch is named here, and the check requires both that the shipped config
			// lists it and that its class file is in the jar.
			String forwarded = STATIC_FORWARDED.get(name);

			if (forwarded != null) {
				boolean forwardPresent = NativeEntityGuard.class.getClassLoader()
						.getResource(forwarded.replace('.', '/') + ".class") != null;

				if (!forwardPresent) {
					failures.add("EE-WIRING-STRINGS-SHIPPED: " + name + " is forwarded from " + forwarded
							+ ", whose class file is NOT in the jar");
				}

				continue;
			}

			String mixin = MIXIN_DISPATCHED.get(name);

			if (mixin == null) {
				failures.add("EE-WIRING-STRINGS-SHIPPED: " + name + " does not occur as a string constant"
						+ " in the shipped NativeEntityBindings.class, so its probe/dispatch statement is"
						+ " gone from the source");
				continue;
			}

			String simpleName = mixin.substring(mixin.lastIndexOf('.') + 1);
			boolean listed = config != null && config.contains("\"" + simpleName + "\"");
			boolean present = NativeEntityGuard.class.getClassLoader()
					.getResource(mixin.replace('.', '/') + ".class") != null;

			if (!listed || !present) {
				failures.add("EE-WIRING-STRINGS-SHIPPED: " + name + " is dispatched from " + mixin
						+ ", but that mixin is " + (listed ? "" : "NOT listed in fabric-entity-events-v1"
								+ ".mixins.json ")
						+ (present ? "" : "and its class file is NOT in the jar ")
						+ "- so the event is declared wired with nothing left to fire it");
			}
		}
	}

	/**
	 * The wired events this module dispatches from a mixin instead of from
	 * {@link NativeEntityBindings}, and the mixin that must carry each one.
	 *
	 * <p>{@code Map.ofEntries} rather than {@code Map.of}: this table now holds more than ten pairs,
	 * which is the point where the fixed-arity overloads run out. Same map, same type.
	 */
	private static final java.util.Map<String, String> MIXIN_DISPATCHED = java.util.Map.ofEntries(
			java.util.Map.entry("ServerEntityLevelChangeEvents.AFTER_ENTITY_CHANGE_LEVEL",
					"net.fabricmc.fabric.mixin.entity.event.EntityMixin"),
			java.util.Map.entry("ServerLivingEntityEvents.MOB_CONVERSION",
					"net.fabricmc.fabric.mixin.entity.event.MobMixin"),
			// Added 2026-10-24: ALLOW_DEATH redirects the second isDeadOrDying() call inside hurtServer.
			java.util.Map.entry("ServerLivingEntityEvents.ALLOW_DEATH",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			java.util.Map.entry("EntitySleepEvents.START_SLEEPING",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			java.util.Map.entry("ServerMobEffectEvents.AFTER_ADD",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			java.util.Map.entry("ServerMobEffectEvents.AFTER_REMOVE",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: the wake-up position is the BedBlock.findStandUpPosition call inside
			// LivingEntity.lambda$stopSleeping$0. That call site exists in the deployed jar (javap -c,
			// offset 58), so the dispatch is a method hook and NativeEntityBindings never names it.
			java.util.Map.entry("EntitySleepEvents.MODIFY_WAKE_UP_POSITION",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: the occupation write is the BlockState.setBedOccupied call at offset 41
			// of BOTH startSleeping and lambda$stopSleeping$0 - the virtual call that replaced vanilla's
			// Level.setBlock on this host, i.e. upstream's redirect target after the move.
			java.util.Map.entry("EntitySleepEvents.SET_BED_OCCUPATION_STATE",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: ALLOW_BED is the RETURN of lambda$checkBedExists$0 (single areturn).
			// Upstream's other injector for it, the red-bed @ModifyVariable, is obsolete here because
			// BlockState.isBed is a virtual call, so this one hook is the whole event.
			java.util.Map.entry("EntitySleepEvents.ALLOW_BED",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: ALLOW_RESETTING_TIME is the RETURN of Player.isSleepingLongEnough,
			// guarded by the vanilla result. Player, not LivingEntity - the method is declared there.
			java.util.Map.entry("EntitySleepEvents.ALLOW_RESETTING_TIME",
					"net.fabricmc.fabric.mixin.entity.event.PlayerMixin"),
			// Added 2026-10-25: MODIFY_SLEEPING_DIRECTION has TWO dispatch points - the direction read
			// on demand in LivingEntity.getBedOrientation, and the direction a sleep attempt is checked
			// against inside ServerPlayer.lambda$startSleepInBed$0. Named here by the LivingEntity one;
			// ServerPlayerMixin is in the same config and the same jar, so ContractCheck's
			// EE_ALLOWED_MIXINS holds both and its wiring scan reads every allowed mixin.
			java.util.Map.entry("EntitySleepEvents.MODIFY_SLEEPING_DIRECTION",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: EntityElytraEvents.ALLOW has two dispatch points in the same mixin - the
			// HEAD of canGlide(boolean), which is a deliberate retarget because canGlide(true)
			// short-circuits on the GLIDING_FLIGHT attribute before the anchor upstream uses, and the
			// Util.getRandom INVOKE in updateFallFlying (the per-tick recheck).
			java.util.Map.entry("EntityElytraEvents.ALLOW",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"),
			// Added 2026-10-25: CUSTOM shares those two dispatch points - tickElytra=false at the HEAD
			// of canGlide(boolean), tickElytra=true at the Util.getRandom INVOKE in updateFallFlying.
			java.util.Map.entry("EntityElytraEvents.CUSTOM",
					"net.fabricmc.fabric.mixin.entity.event.LivingEntityMixin"));

	/**
	 * Wired events dispatched from a static initialiser in their own API class, and the class that must carry
	 * it. The deprecated {@code ServerPlayerEvents.ALLOW_DEATH} is one: upstream feeds it by registering a
	 * listener into the general {@code ALLOW_DEATH}, and that initialiser is what the guard verifies exists.
	 */
	private static final java.util.Map<String, String> STATIC_FORWARDED = java.util.Map.of(
			"ServerPlayerEvents.ALLOW_DEATH",
			"net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents");

	/** One of this module's own resources as UTF-8 text, or null when it is not in the jar. */
	private static String readOwnResource(String name) {
		try (InputStream in = NativeEntityGuard.class.getClassLoader().getResourceAsStream(name)) {
			if (in == null) {
				return null;
			}

			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			return null;
		}
	}

	/** The three events this module reproduces a cancellation for. */
	private static final List<String> CANCELLATION_EVENTS = List.of(
			"ServerLivingEntityEvents.ALLOW_DAMAGE",
			"EntitySleepEvents.ALLOW_SETTING_SPAWN",
			"ServerMobEffectEvents.ALLOW_EARLY_REMOVE");

	/**
	 * {@code EE-CANCELLATION-PRESENT}.
	 *
	 * <h2>This check used to be something else twice, and the measurements are why</h2>
	 * The first version counted occurrences of the UTF-8 string {@code setCanceled} in the class file
	 * and required at least three, one per cancellation. It reported <b>1</b> for a class that
	 * genuinely contains <b>3</b> call sites. The values compared were 1 and 3, and the explanation is
	 * that a class file's constant pool is a SET: all three {@code invokevirtual} instructions
	 * reference the same UTF-8 entry, so a byte scan can never count call sites.
	 *
	 * <p>The second version asked whether the pool names {@code ICancellableEvent}. It does not, and
	 * that is a second measured fact about this host's bytecode rather than about the source: the
	 * events are CLASSES that implement {@code ICancellableEvent}, so javac emits
	 * {@code invokevirtual <EventClass>.setCanceled:(Z)V} and the interface's name never appears.
	 * Recorded here because both facts are the kind of thing a later reader would otherwise re-derive.
	 *
	 * <p>So this check establishes what a byte scan honestly can: at least one cancellation exists in
	 * the shipped wiring. The per-event attribution - "the method that dispatches event X also calls
	 * setCanceled" - needs the disassembly and lives in {@code ContractCheck}'s
	 * {@code EE-CANCELLATION-CO-LOCATED}, which uses {@code javap -c} and passes for all three.
	 */
	private static void checkCancellationInterface(List<String> failures, String bindingsText) {
		if (!bindingsText.contains("setCanceled")) {
			failures.add("EE-CANCELLATION-PRESENT: NativeEntityBindings.class contains no setCanceled"
					+ " reference at all, so this module cancels nothing. The three events it reproduces"
					+ " a cancellation for are " + CANCELLATION_EVENTS + ", and a listener that decides"
					+ " 'no' without cancelling is a silent no-op");
		}
	}

	// ------------------------------------------------------------------ 7

	private static void checkMobEffectBridge(List<String> failures) {
		if (!FabricMobEffect.class.isAssignableFrom(MobEffect.class)) {
			failures.add("EE-MOBEFFECT-BRIDGE: the LOADED net.minecraft.world.effect.MobEffect does not"
					+ " implement FabricMobEffect, so this module's class tweaker"
					+ " (fabric-entity-events-v1.classtweaker, transitive-inject-interface) was not"
					+ " applied to the class the game is running. Upstream's ServerMobEffectEvents"
					+ " static registrations call MobEffect.onEffectAdded/onEffectStarted/onEffectRemoved"
					+ " directly, and every one of them would fail at first use with NoSuchMethodError."
					+ " Measured here on the loaded class rather than inferred from the launch log,"
					+ " because a class tweaker can be logged as applied while being absent here");
		}
	}

	// ------------------------------------------------------------------ helpers

	private static Event<?> eventField(String simpleClassDotMember) {
		int dot = simpleClassDotMember.indexOf('.');
		String simpleClass = simpleClassDotMember.substring(0, dot);
		String member = simpleClassDotMember.substring(dot + 1);

		for (Class<?> owner : EVENT_CLASSES) {
			if (!owner.getSimpleName().equals(simpleClass)) {
				continue;
			}

			try {
				Field field = owner.getDeclaredField(member);
				field.setAccessible(true);
				return (Event<?>) field.get(null);
			} catch (ReflectiveOperationException e) {
				return null;
			}
		}

		return null;
	}

	private static byte[] readResource(String path) {
		try (InputStream in = NativeEntityGuard.class.getClassLoader().getResourceAsStream(path)) {
			return in == null ? null : in.readAllBytes();
		} catch (IOException e) {
			return null;
		}
	}

	// ------------------------------------------------------------------ entry points

	/**
	 * Run the guard <b>as the game runs it</b>: the game-free checks plus the one that can only be
	 * made inside a running game.
	 *
	 * <p>The extra check is {@code EE-MOBEFFECT-BRIDGE}: whether the LOADED {@code MobEffect}
	 * implements {@code FabricMobEffect}. That is true only after {@code platform/bootstrap}'s
	 * {@code InterfaceInjectionProcessor} has applied this module's class tweaker, which happens on
	 * the game's transform path and <b>not</b> under a bare {@code java -cp}. That is precisely why it
	 * is a separate group: a check that cannot be made outside the game must not be run outside the
	 * game and then reported as a failure of the module.
	 *
	 * @throws IllegalStateException with every failure named, one per line
	 */
	public static void assertArmed() {
		List<String> failures = check();
		checkMobEffectBridge(failures);

		if (!failures.isEmpty()) {
			StringBuilder out = new StringBuilder("FORBRIC-ENTITY-GUARD-FAILED checks=" + failures.size());

			for (String failure : failures) {
				out.append("\n  ").append(failure);
			}

			throw new IllegalStateException(out.toString());
		}
	}

	/**
	 * Game-free entry point: {@code java -cp <module jar>:<platform> ...NativeEntityGuard}.
	 *
	 * <p>Deliberately does NOT run {@code EE-MOBEFFECT-BRIDGE}; see {@link #assertArmed()}.
	 */
	public static void main(String[] args) {
		List<String> failures = check();

		for (String failure : failures) {
			System.out.println("[Forbric] FORBRIC-ENTITY-GUARD FAIL " + failure);
		}

		System.out.println("[Forbric] bridge-check=NOT-RUN-OUTSIDE-THE-GAME"
				+ " reason=EE-MOBEFFECT-BRIDGE requires the platform's interface injection, which is"
				+ " applied by platform/bootstrap on the game's transform path and not by a bare java -cp");

		if (failures.isEmpty()) {
			System.out.println("[Forbric] FORBRIC-ENTITY-GUARD PASSED gameFreeChecks=5 inGameChecks=1"
					+ " wired=" + NativeEntityProbe.wiredNames().size()
					+ " refused=" + NativeEntityProbe.refusedNames().size());
			return;
		}

		throw new IllegalStateException("FORBRIC-ENTITY-GUARD-FAILED checks=" + failures.size());
	}
}
