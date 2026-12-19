package net.fabricmc.fabric.impl.resource.conditions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;

import net.fabricmc.fabric.api.resource.conditions.v1.ResourceConditions;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Unit;
import net.neoforged.neoforge.common.conditions.ConditionalOps;

/**
 * The honesty surface of {@code fabric-resource-conditions-api-v1}, and the mechanical guard the
 * module needs.
 *
 * <h2>Why this module refuses nothing</h2>
 *
 * <p>A refusal exists to stop a mod registering a callback that would <b>never be called</b>. This
 * module has exactly one registration entry point, {@link ResourceConditions#register}, and its
 * consumer is the conditional-loading path - and that path <b>works here</b>. NeoForge 26.2 routes
 * the same resource loaders through
 * {@code net.neoforged.neoforge.common.conditions.ConditionalOps}, this module wraps that one
 * factory point ({@code ConditionalOpsMixin}), and the module refuses to install if the wrap did not
 * take ({@link #verifyHostConsultation()}). A condition type registered by a mod is therefore
 * consulted, and a data file carrying {@code fabric:load_conditions} is skipped when its conditions
 * fail. {@code custom.forbric:native.not-reproduced} is an empty array because refusing
 * {@code register} would break every mod that legitimately uses it, which is the opposite lie.
 *
 * <h2>What is not reproduced</h2>
 *
 * <p>Two things, both declared here and both printed at install time by
 * {@link NativeBootstrap#install()}, so they appear in every captured run rather than only in a
 * document:
 *
 * <ul>
 *   <li>{@link #declared()} {@code fabric-overlays-in-pack-mcmeta} - conditional overlay directories
 *       declared in a {@code pack.mcmeta} with {@code fabric:overlays}.</li>
 *   <li>{@link #declared()} {@code datagen-condition-key-order} - the position of the
 *       {@code fabric:load_conditions} key in JSON that Fabric's data-generation API writes.</li>
 * </ul>
 */
public final class ResourceConditionsDivergences {

	/** The divergences this module declares, in a stable order, with their full reason. */
	private static final Map<String, String> DECLARED = new LinkedHashMap<>();

	/** Which of them have actually been reported in this run. */
	private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

	private static final AtomicBoolean ARMED = new AtomicBoolean();

	/**
	 * The one condition identifier this guard evaluates, and it is the module's own: {@code
	 * fabric:false} is registered by {@link ResourceConditionsImpl#onInitialize()}, so a green guard
	 * also proves that the default condition types are registered.
	 */
	private static final Identifier GUARD_CONDITION = Identifier.fromNamespaceAndPath("fabric", "false");

	private static final Identifier GUARD_CONDITION_TRUE = Identifier.fromNamespaceAndPath("fabric", "true");

	static {
		DECLARED.put("fabric-overlays-in-pack-mcmeta",
				"Upstream's PackMixin (@ModifyVariable on Pack.readPackMetadata) lets a pack.mcmeta declare"
						+ " \"fabric:overlays\": [{directory, condition}] and adds each directory to the pack's"
						+ " overlay set when its condition passes (ResourceConditions.OVERLAYS_KEY and"
						+ " OverlayConditionsMetadata are published by this module). NeoForge 26.2 has the same"
						+ " feature under a DIFFERENT key - \"neoforge:overlays\" with \"neoforge:conditions\" per"
						+ " entry, read by OverlayMetadataSection.forPackTypeNeoForge - and its section types are a"
						+ " fixed list read by Minecraft's own Pack.readPackMetadata, so a pack.mcmeta section named"
						+ " \"fabric:overlays\" is never read here. Observable consequence, stated exactly: a pack"
						+ " whose overlays are gated by fabric:overlays applies NONE of those overlays (rather than"
						+ " the wrong ones), and OverlayConditionsMetadata.SERIALIZER may still be constructed and"
						+ " used directly by a mod that asks a PackResources for that section itself. Reported once,"
						+ " at install: nothing at runtime can tell whether a given pack uses the key.");
		DECLARED.put("datagen-condition-key-order",
				"Upstream's DataProviderMixin injects map.put(\"fabric:load_conditions\", -100) at the HEAD of"
						+ " DataProvider's sort-order lambda, so the conditions key is written FIRST in generated"
						+ " JSON. That ordering is not reproduced. Observable consequence, stated exactly: JSON"
						+ " written by Fabric's data-generation API is byte-identical in content and differs only in"
						+ " the order of the keys inside an object, which no parser and no game behaviour depends on."
						+ " Reported once, at install, because it is unconditional.");
	}

	private ResourceConditionsDivergences() {
	}

	/** Called by NativeBootstrap once the module's own registration has run. */
	public static void arm() {
		ARMED.set(true);
	}

	/**
	 * The mechanical guard, and the reason it is worth more than a test.
	 *
	 * <p>The rule whose violation would be <b>silent</b> is: <i>the host must consult
	 * {@code fabric:load_conditions}</i>. If it does not, {@link ResourceConditions#register}
	 * succeeds, this module loads, every coverage check passes, and every resource a mod gated with a
	 * condition loads unconditionally - a wrong answer with no symptom anywhere. That is exactly the
	 * class of failure this project exists to prevent, so it is asserted at install time, in the
	 * game, through the <b>host's own factory</b> rather than through this module's own code.
	 *
	 * <p>Two directions are checked, because an always-skip wrap would be as wrong as an always-load
	 * one:
	 *
	 * <ol>
	 *   <li>a map carrying {@code fabric:load_conditions: [{"condition": "fabric:false"}]} must decode
	 *       to an <b>empty</b> Optional (the host's own "conditions were not met")</li>
	 *   <li>the same map with {@code fabric:true} must decode to a <b>present</b> value</li>
	 * </ol>
	 *
	 * @throws IllegalStateException if either direction is wrong. Forbric reports a throwing
	 *         entrypoint as {@code FORBRIC_FABRIC_FAILURE ... phase=entrypoint} and the acceptance
	 *         harness fails on that line, so a broken wrap cannot pass a run.
	 */
	public static void verifyHostConsultation() {
		String how = "net.fabricmc.fabric.impl.resource.conditions.NativeBootstrap install-time guard";

		Codec<Optional<Unit>> hostCodec = ConditionalOps.createConditionalCodec(MapCodec.unitCodec(Unit.INSTANCE));

		Optional<Unit> denied = parse(hostCodec, GUARD_CONDITION, how);
		Optional<Unit> allowed = parse(hostCodec, GUARD_CONDITION_TRUE, how);

		if (denied.isPresent()) {
			throw new IllegalStateException("FORBRIC-CONSULTATION-NOT-ARMED: fabric-resource-conditions-api-v1 is"
					+ " installed but the host does not consult " + ResourceConditions.CONDITIONS_KEY + ". A resource"
					+ " gated on the condition " + GUARD_CONDITION + " decoded as PRESENT, so this module's conditions"
					+ " are being ignored and every gated resource would load unconditionally. Checked by " + how
					+ " through the host's own ConditionalOps.createConditionalCodec; the wrap in"
					+ " net.fabricmc.fabric.mixin.resource.conditions.ConditionalOpsMixin did not take effect.");
		}

		if (allowed.isEmpty()) {
			throw new IllegalStateException("FORBRIC-CONSULTATION-WRONG-DIRECTION: fabric-resource-conditions-api-v1"
					+ " is installed and the host consults " + ResourceConditions.CONDITIONS_KEY + ", but a resource"
					+ " gated on the condition " + GUARD_CONDITION_TRUE + " was SKIPPED. The wrap is not a fall-through,"
					+ " so it would drop resources that upstream loads. Checked by " + how + ".");
		}
	}

	private static Optional<Unit> parse(Codec<Optional<Unit>> codec, Identifier condition, String how) {
		JsonObject conditionJson = new JsonObject();
		conditionJson.addProperty("condition", condition.toString());
		JsonArray conditions = new JsonArray();
		conditions.add(conditionJson);

		JsonObject file = new JsonObject();
		file.add(ResourceConditions.CONDITIONS_KEY, conditions);

		try {
			return codec.parse(JsonOps.INSTANCE, file).getOrThrow();
		} catch (RuntimeException e) {
			throw new IllegalStateException("FORBRIC-CONSULTATION-BROKEN: fabric-resource-conditions-api-v1 could not"
					+ " evaluate " + ResourceConditions.CONDITIONS_KEY + " for " + condition + " at all (checked by "
					+ how + "): " + e, e);
		}
	}

	/** Report a declared divergence by name. */
	public static void report(String name) {
		if (!REPORTED.add(name)) {
			return;
		}
		// NATIVE-DIVERGENCE is the token probe/run-native-fabric-e2e.ps1 collects, so this line
		// appears in the harness's "divergence notices actually reported at runtime" section rather
		// than only in the raw log.
		System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-resource-conditions-api-v1 " + name + ": "
				+ DECLARED.get(name));
		System.out.flush();
	}

	/** Every divergence name this module declares, whether or not it has fired. */
	public static List<String> declared() {
		return List.copyOf(DECLARED.keySet());
	}

	/** The names reported during this run, for the acceptance mod's verdict. */
	public static List<String> reported() {
		return List.copyOf(REPORTED);
	}

	public static boolean armed() {
		return ARMED.get();
	}

	/** The full ledger text, printed at JVM exit. */
	public static String report() {
		StringBuilder out = new StringBuilder();
		out.append("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-resource-conditions-api-v1\n");
		out.append("[Forbric]   declared=").append(DECLARED.size())
				.append(" reported=").append(REPORTED.size()).append('\n');

		for (Map.Entry<String, String> entry : DECLARED.entrySet()) {
			boolean fired = REPORTED.contains(entry.getKey());
			out.append("[Forbric]   ").append(fired ? "REPORTED  " : "silent    ")
					.append(entry.getKey()).append('\n');
		}

		return out.toString();
	}

	/** Print the ledger from the JVM shutdown hook, so it appears however the process ends. */
	static void printOnShutdown() {
		System.out.println(report());
		System.out.flush();
	}
}
