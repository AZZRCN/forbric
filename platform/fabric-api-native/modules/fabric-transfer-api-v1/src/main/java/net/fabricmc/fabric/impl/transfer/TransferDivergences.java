package net.fabricmc.fabric.impl.transfer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.ListBackedContainer;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.material.Fluid;

/**
 * The half of this module's honesty surface that is <b>not</b> an event constant.
 *
 * <h2>Why this module has no {@code not-reproduced} list</h2>
 * The other native modules refuse event constants by name, because NeoForge has no event at the
 * moment upstream fires one and an approximated firing point would report the wrong occasion.
 * {@code fabric-transfer-api-v1} has no such hole: its contract - {@code Storage}, {@code
 * StorageView}, {@code Transaction}, {@code TransactionContext}, {@code SnapshotParticipant}, the
 * variants, the lookups - is ordinary Java plus the host's own {@code Container}/{@code ItemStack}
 * types, and it is implemented here <b>in full and exactly</b>. A mod that calls {@code
 * Transaction.openOuter()}, inserts, and commits gets the same atomicity it gets on Fabric, because
 * the transaction manager is reproduced rather than mapped.
 *
 * <h2>What is not reproducible, and why it is a runtime divergence rather than a refusal</h2>
 * What cannot be reproduced is the <b>host integration</b>: upstream's 18 mixins make <i>vanilla</i>
 * hoppers, droppers, crafters and a handful of special container block entities route their item
 * movement and their side effects through this API. Forbric does not patch Minecraft, so those
 * injections do not exist. Nothing about the API itself is lost, so refusing to accept a
 * registration would break mods that are entitled to register - the divergence is reported where a
 * mod can actually observe it:
 *
 * <ul>
 *   <li>{@link #hostItemMovement()} - once, when the module installs. Vanilla item movement never
 *       consults a Fabric {@code Storage} here; a registration is not a claim that it will.
 *   <li>{@link #containerWrapped(Container)} - once per container class that upstream mixed into,
 *       the first time such a container is wrapped.</li>
 *   <li>{@link #fluidAttributeHandlerRegistered(Fluid)} - once, the first time a mod registers a
 *       {@code FluidVariantAttributeHandler} after the module installed.</li>
 * </ul>
 *
 * <p>Nothing here throws. A refusal would have to refuse an entry point, and no entry point is
 * missing; pretending otherwise would be the opposite lie.
 */
public final class TransferDivergences {

	/** The divergences this module declares, in a stable order, with their full reason. */
	private static final Map<String, String> DECLARED = new LinkedHashMap<>();

	/** Which of them have actually been reported in this run. */
	private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

	/** Per-class latch so the special-logic report is made once per container class. */
	private static final Set<String> SPECIAL_LOGIC_REPORTED = ConcurrentHashMap.newKeySet();

	private static final AtomicBoolean ARMED = new AtomicBoolean();

	static {
		DECLARED.put("host-item-movement",
				"Vanilla hoppers, droppers and crafters move items through NeoForge's own"
						+ " net.neoforged.neoforge.transfer API here, not through this one. Upstream achieves the"
						+ " integration with three mixins; NeoForge-patched 26.2 removed the call sites two of them"
						+ " targeted (HopperBlockEntity.getAttachedContainer and getSourceContainer survive only as"
						+ " dead code, measured in probe/evidence/NEOFORGE-PATCHSET-REVERT-ASSESSMENT-2026-10-06.md"
						+ " section 3), and there is no event at the moments the other two inject. A Fabric mod that"
						+ " registers an ItemStorage for its block will therefore have that storage honoured by any"
						+ " mod that calls ItemStorage.SIDED.find(...), and NOT by a vanilla hopper, dropper or"
						+ " crafter. Reporting once, at install time, because this is unconditional: it does not"
						+ " depend on anything a mod does.");
		DECLARED.put("container-special-logic-suppression",
				"Upstream makes SimpleContainer, BaseContainerBlockEntity, AbstractFurnaceBlockEntity,"
						+ " JukeboxBlockEntity, ChiseledBookShelfBlockEntity, ShelfBlockEntity and ListBackedContainer"
						+ " implement net.fabricmc.fabric.impl.transfer.item.SpecialLogicContainer, which lets this API"
						+ " suppress the container's own side effects (calling setChanged, resetting a furnace's"
						+ " cooking timer when the fuel slot changes, a jukebox's setTheItem, a bookshelf's"
						+ " updateState) until the transaction's final commit. Forbric does not patch Minecraft, so no"
						+ " host container can implement that interface and container instanceof SpecialLogicContainer"
						+ " is always false. Observable consequence, stated exactly: during a transaction the wrapped"
						+ " container's setChanged() still runs for intermediate states, so an ABORTED transaction can"
						+ " leave a container marked changed and can leave an AbstractFurnaceBlockEntity's cookingTimer"
						+ " reset by a fuel insertion that was then rolled back, where upstream would not have touched"
						+ " it. Item amounts themselves are still fully transactional: they are reverted by"
						+ " SnapshotParticipant.readSnapshot. Reporting once per container class, the first time such a"
						+ " container is wrapped.");
		DECLARED.put("fluid-fill-sound",
				"TWO upstream mixins rewrite the sounds a bucket makes from a registered"
						+ " FluidVariantAttributeHandler: FluidMixin injects"
						+ " getHandlerOrDefault(fluid).getFillSound(...) into Fluid.getPickupSound, and"
						+ " BucketItemMixin uses @ModifyVariable on BucketItem.playEmptySound to replace its"
						+ " soundEvent. There is no public NeoForge hook at either point, so a handler registered"
						+ " here affects FluidVariantAttributes.getFillSound(...) and .getEmptySound(...) - which"
						+ " this module implements exactly - but does NOT affect Fluid.getPickupSound() or the"
						+ " sound a bucket makes when it is emptied. Reporting once, the first time a mod"
						+ " registers a handler after this module installed.");
		DECLARED.put("variant-cache-identity",
				"Upstream makes Item and Fluid implement ItemVariantCache/FluidVariantCache so that"
						+ " ItemVariant.of(item) and FluidVariant.of(fluid) answer a per-item cached instance. No host"
						+ " object can implement those interfaces here, so casting an Item or a Fluid to"
						+ " ItemVariantCache/FluidVariantCache throws ClassCastException - loudly and early, the same"
						+ " treatment EntityLoadData gets in fabric-lifecycle-events-v1. The caching is an allocation"
						+ " optimisation only: ItemVariantImpl.equals/hashCode are value-based (item identity plus"
						+ " componentsMatch), so two variants of the same item compare equal either way, and no"
						+ " observable behaviour of this module differs.");
	}

	private TransferDivergences() {
	}

	/** Called by NativeBootstrap after the module's own static registration has run. */
	public static void arm() {
		ARMED.set(true);
	}

	/** Report the unconditional host-item-movement divergence, once. */
	public static void hostItemMovement() {
		report("host-item-movement");
	}

	/** Report the special-logic divergence, once per container class. */
	public static void containerWrapped(Container container) {
		Class<?> type = container.getClass();

		if (!isUpstreamMixedIn(type)) {
			return;
		}
		if (SPECIAL_LOGIC_REPORTED.add(type.getName())) {
			report("container-special-logic-suppression", " for " + type.getName());
		}
	}

	/** Report the fill-sound divergence the first time a mod registers a handler. */
	public static void fluidAttributeHandlerRegistered(Fluid fluid) {
		if (ARMED.get()) {
			report("fluid-fill-sound", " (first registration: " + fluid + ")");
		}
	}

	/**
	 * The container classes upstream mixed into. If the container is a subclass of one of them,
	 * upstream's interface would have been present on it; here it never can be.
	 */
	private static boolean isUpstreamMixedIn(Class<?> type) {
		return SimpleContainer.class.isAssignableFrom(type)
				|| BaseContainerBlockEntity.class.isAssignableFrom(type)
				|| AbstractFurnaceBlockEntity.class.isAssignableFrom(type)
				|| JukeboxBlockEntity.class.isAssignableFrom(type)
				|| ChiseledBookShelfBlockEntity.class.isAssignableFrom(type)
				|| ShelfBlockEntity.class.isAssignableFrom(type)
				|| ListBackedContainer.class.isAssignableFrom(type);
	}

	private static void report(String name) {
		report(name, "");
	}

	private static void report(String name, String suffix) {
		if (!REPORTED.add(name + suffix)) {
			return;
		}
		// The NATIVE-DIVERGENCE token is the one probe/run-native-fabric-e2e.ps1 collects, so this
		// line appears in the harness's "divergence notices actually reported at runtime" section
		// rather than only in the raw log.
		System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-transfer-api-v1 " + name + suffix + ": "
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

	/** The full ledger text, printed at JVM exit. */
	public static String report() {
		StringBuilder out = new StringBuilder();
		out.append("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-transfer-api-v1\n");
		out.append("[Forbric]   declared=").append(DECLARED.size())
				.append(" reported=").append(REPORTED.size()).append('\n');

		for (Map.Entry<String, String> entry : DECLARED.entrySet()) {
			boolean fired = REPORTED.stream().anyMatch(r -> r.equals(entry.getKey()) || r.startsWith(entry.getKey() + " "));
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
