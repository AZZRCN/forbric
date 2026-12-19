package net.fabricmc.fabric.impl.resource.conditions;

import java.util.Optional;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.Decoder;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.MapLike;

import net.fabricmc.fabric.api.resource.conditions.v1.ResourceCondition;
import net.fabricmc.fabric.api.resource.conditions.v1.ResourceConditions;
import net.minecraft.resources.RegistryOps;
import net.neoforged.neoforge.common.conditions.ConditionalOps;
import net.neoforged.neoforge.common.conditions.ICondition;
import net.neoforged.neoforge.common.conditions.WithConditions;

/**
 * The one piece of host integration this module needs: a codec that also honours Fabric's JSON key.
 *
 * <h2>Why this exists, stated exactly</h2>
 *
 * <p>Upstream Fabric implements conditional loading with eight mixins into Minecraft's resource
 * loading path. NeoForge 26.2 has the <b>same design, at the same places, from the same
 * collaboration</b>: {@code net.neoforged.neoforge.common.conditions.ConditionalOps} wraps the same
 * codecs at the same call sites -
 * {@code SimpleJsonResourceReloadListener.scanDirectory} (recipes, advancements, predicates, item
 * modifiers, ...), {@code RegistryLoadTask.PendingRegistration.loadFromResource} (every datapack
 * registry entry), {@code LootDataType}, and {@code OverlayMetadataSection}'s per-entry conditions.
 *
 * <p>What differs is the <b>key</b> and the <b>discriminator field</b>:
 *
 * <pre>
 *   Fabric   "fabric:load_conditions": [ { "condition": "modid:my_condition", ... } ]
 *   NeoForge "neoforge:conditions":    [ { "type": "neoforge:mod_loaded", ... } ]
 * </pre>
 *
 * <p>The key is a <b>parameter</b> of {@code ConditionalOps.createConditionalCodecWithConditions},
 * but every call site inside Minecraft passes the default, so a mod-authored
 * {@code fabric:load_conditions} is invisible to the host: the resource would load unconditionally.
 * That is the silent wrong answer this module exists to prevent, and it is why the module arms the
 * wrap in {@link ConditionalOpsMixin} and <b>refuses to install if the wrap did not take</b>
 * ({@link ResourceConditionsDivergences#verifyHostConsultation()}).
 *
 * <h2>Fidelity, point by point</h2>
 *
 * <p>The evaluation order and the failure modes are upstream's, not an approximation of them:
 *
 * <ul>
 *   <li>Upstream checks the key only when the decoded element "is a map" and forwards to the owner
 *       codec otherwise; so does this (see {@code ops.getMap(input)} below).</li>
 *   <li>Upstream parses with {@code ResourceCondition.CONDITION_CODEC}, which accepts either a
 *       single condition object or an array of them; so does this, with the same constant.</li>
 *   <li><b>A condition that cannot be parsed is not a failure.</b> Upstream's
 *       {@code ResourceConditionsImpl.applyResourceConditions} logs the parse error and returns
 *       {@code true}, i.e. loads the resource - "unknown/invalid conditions will be skipped and
 *       considered successful". This does the same. It is the one place where the honest
 *       behaviour looks like a bug and is not.</li>
 *   <li>When the conditions <b>pass</b>, upstream hands the <i>unmodified</i> JSON to the owner
 *       codec - the {@code fabric:load_conditions} key stays in the map. This does the same, so a
 *       codec that would have rejected an unknown key does so here too, for the same files.</li>
 *   <li>The registry lookup a condition sees is {@code RegistryOps.lookupProvider} when the ops is
 *       a {@code RegistryOps}, and {@code null} otherwise - which is upstream's
 *       "may be null in client-side resources, or for non-vanilla pack types".</li>
 * </ul>
 */
public final class FabricConditionCodec {

	private FabricConditionCodec() {
	}

	/**
	 * Wraps the host's conditional codec so that it first honours {@code fabric:load_conditions}.
	 *
	 * @param ownerCodec     the codec being wrapped by the host
	 * @param conditionalsKey the key the host chose; only the default (NeoForge's) is wrapped, so a
	 *                        caller that deliberately asks for a different key keeps that meaning
	 * @param hostCodec      what {@code ConditionalOps} would have returned on its own
	 */
	public static <T> Codec<Optional<WithConditions<T>>> wrap(Codec<T> ownerCodec, String conditionalsKey,
			Codec<Optional<WithConditions<T>>> hostCodec) {
		if (conditionalsKey == null || !conditionalsKey.equals(ConditionalOps.DEFAULT_CONDITIONS_KEY)) {
			// A caller that named its own key is doing something NeoForge's own code does not, and
			// guessing that it meant Fabric's would be an invention. Left exactly as it was.
			return hostCodec;
		}

		return Codec.of(hostCodec, new Decoder<Optional<WithConditions<T>>>() {
			@Override
			public <V> DataResult<Pair<Optional<WithConditions<T>>, V>> decode(DynamicOps<V> ops, V input) {
				MapLike<V> map = ops.getMap(input).result().orElse(null);

				if (map == null) {
					// Not a map: upstream's mixin forwards these to the owner codec untouched.
					return hostCodec.decode(ops, input);
				}

				V carrier = map.get(ops.createString(ResourceConditions.CONDITIONS_KEY));

				if (carrier == null) {
					return hostCodec.decode(ops, input);
				}

				DataResult<ResourceCondition> parsed = ResourceCondition.CONDITION_CODEC.parse(ops, carrier);

				if (parsed.isError()) {
					// Upstream: "Failed to parse resource conditions for file of type {} with id {},
					// skipping: {}" - and then returns true, so the resource LOADS. The id is not
					// available at this point in the host's pipeline (the host's own decoder does not
					// have it either), so the message names what it does know.
					ResourceConditionsImpl.LOGGER.error(
							"Failed to parse {} conditions, skipping the check and loading the resource: {}",
							ResourceConditions.CONDITIONS_KEY, parsed.error().map(DataResult.Error::message).orElse("?"));
					return hostCodec.decode(ops, input);
				}

				adoptHostFeatureContext(ops);

				RegistryOps.RegistryInfoLookup registryInfo = ops instanceof RegistryOps<?> registryOps
						? registryOps.lookupProvider
						: null;

				if (!parsed.getOrThrow().test(registryInfo)) {
					// Exactly the host's own "conditions were not met" answer: an empty Optional,
					// which every call site already treats as "skip this file".
					return DataResult.success(Pair.of(Optional.empty(), input));
				}

				return hostCodec.decode(ops, input);
			}
		});
	}

	/**
	 * Upstream sets {@code ResourceConditionsImpl.currentFeatures} at the HEAD of
	 * {@code ReloadableServerResources.loadResources}, so that {@code fabric:features_enabled}
	 * answers with the feature set of the reload in progress.
	 *
	 * <p>NeoForge already carries exactly that set on the {@code ConditionalOps} the loader built for
	 * this reload, so it is read from there instead of from a second injection point. The value a
	 * condition observes is the same one, for the same reload; the source is the only difference, and
	 * reading it from the ops cannot go stale between reloads the way a global set once per reload
	 * can.
	 */
	@SuppressWarnings("unchecked")
	private static <V> void adoptHostFeatureContext(DynamicOps<V> ops) {
		if (!(ops instanceof ConditionalOps<?>)) {
			return;
		}

		try {
			ConditionalOps<V> conditionalOps = (ConditionalOps<V>) ops;
			ICondition.IContext context = ConditionalOps.retrieveContext().codec()
					.decode(conditionalOps, conditionalOps.emptyMap())
					.result()
					.map(Pair::getFirst)
					.orElse(null);

			if (context != null) {
				ResourceConditionsImpl.currentFeatures = context.enabledFeatures();
			}
		} catch (Throwable t) {
			// Never let a convenience for one condition type fail a resource load.
			ResourceConditionsImpl.LOGGER.warn("Could not read the host's feature set for conditions", t);
		}
	}
}
