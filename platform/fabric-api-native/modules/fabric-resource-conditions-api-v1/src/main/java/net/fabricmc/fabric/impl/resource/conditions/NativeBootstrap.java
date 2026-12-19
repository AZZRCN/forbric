package net.fabricmc.fabric.impl.resource.conditions;

import java.util.List;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.resource.conditions.v1.ResourceConditionType;
import net.fabricmc.fabric.api.resource.conditions.v1.ResourceConditions;
import net.minecraft.resources.Identifier;

/**
 * This module's Fabric {@code main} entrypoint, driven by Forbric's runtime at node P09.
 *
 * <p>Upstream declares its {@code main} entrypoint as {@code ResourceConditionsImpl} itself, which
 * does one thing: register the ten default condition types. That registration is reproduced exactly
 * and is still done by that class. This entrypoint exists on top of it because two things must
 * happen at a <b>known</b> moment rather than in a static initialiser:
 *
 * <ol>
 *   <li><b>The guard.</b> {@link ResourceConditionsDivergences#verifyHostConsultation()} asserts,
 *       in the game, through the host's own {@code ConditionalOps} factory, that a resource gated on
 *       {@code fabric:load_conditions} is really skipped. If the module's one mixin did not take
 *       effect, this throws <b>here</b>, by name, and Forbric reports it as
 *       {@code FORBRIC_FABRIC_FAILURE ... phase=entrypoint}, which the acceptance harness fails on.
 *       Without it, a broken wrap would leave every gated resource loading unconditionally and no
 *       check anywhere would notice.</li>
 *   <li><b>The divergence ledger.</b> The two things this module cannot reproduce are printed at
 *       install and again in a {@code NATIVE-DIVERGENCE-LEDGER} line at JVM exit, so they appear in
 *       every captured run.</li>
 * </ol>
 */
public final class NativeBootstrap implements ModInitializer {

	private static volatile boolean installed;

	public NativeBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Register this module's condition types, arm the guard, report the divergences. Idempotent. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		System.out.println("[Forbric] fabric-resource-conditions-api-v1 native: installing; classLoader="
				+ describeClassLoader());

		// 1. Upstream's own entrypoint, verbatim: the ten default condition types.
		new ResourceConditionsImpl().onInitialize();

		System.out.println("[Forbric] fabric-resource-conditions-api-v1 native: registered"
				+ " fabric:true=" + describe(Identifier.fromNamespaceAndPath("fabric", "true"))
				+ " fabric:false=" + describe(Identifier.fromNamespaceAndPath("fabric", "false"))
				+ " fabric:tags_populated=" + describe(Identifier.fromNamespaceAndPath("fabric", "tags_populated"))
				+ " fabric:registry_contains=" + describe(Identifier.fromNamespaceAndPath("fabric", "registry_contains")));

		// 2. THE GUARD, before anything is allowed to believe this module works.
		ResourceConditionsDivergences.verifyHostConsultation();

		System.out.println("[Forbric] fabric-resource-conditions-api-v1 native: consultation guard PASSED -"
				+ " a resource gated on " + ResourceConditions.CONDITIONS_KEY + " with fabric:false is skipped and"
				+ " with fabric:true is loaded, measured through the host's own"
				+ " ConditionalOps.createConditionalCodec before this line was printed");

		// 3. The divergences that hold from this moment on.
		ResourceConditionsDivergences.arm();

		for (String name : ResourceConditionsDivergences.declared()) {
			ResourceConditionsDivergences.report(name);
		}

		System.out.println("[Forbric] fabric-resource-conditions-api-v1 native: declared divergences="
				+ ResourceConditionsDivergences.declared());

		installed = true;
		System.out.println("[Forbric] fabric-resource-conditions-api-v1 native: installed");
	}

	private static String describe(Identifier id) {
		ResourceConditionType<?> type = ResourceConditions.getConditionType(id);
		return type == null ? "<MISSING>" : type.id().toString();
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}

	/** Divergence names this module declares, whether or not they have fired. For the acceptance mod. */
	public static List<String> declaredDivergences() {
		return ResourceConditionsDivergences.declared();
	}

	/** Divergence names reported so far in this run. For the acceptance mod. */
	public static List<String> reportedDivergences() {
		return ResourceConditionsDivergences.reported();
	}

	static {
		// The ledger must survive however the process ends: the harness kills the server, and Ctrl-C
		// is the normal way a developer stops one, so neither may be the moment the record is lost.
		Runtime.getRuntime().addShutdownHook(new Thread(ResourceConditionsDivergences::printOnShutdown,
				"forbric-native-resource-conditions-ledger"));
	}
}
