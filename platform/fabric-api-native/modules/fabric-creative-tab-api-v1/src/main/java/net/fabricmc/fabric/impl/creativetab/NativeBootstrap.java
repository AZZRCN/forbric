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

package net.fabricmc.fabric.impl.creativetab;

import java.util.List;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.creativetab.v1.FabricCreativeModeTab;
import net.fabricmc.fabric.api.event.Event;

/**
 * This module's entrypoint, its install guard, and the place its remaining client refusal is
 * announced.
 *
 * <h2>The wired client methods, and the guard that would otherwise not exist</h2>
 *
 * <p>This module ships a reduced {@code CreativeModeInventoryScreenMixin} that implements all six
 * no-argument methods of {@code FabricCreativeModeInventoryScreen} - {@code getSelectedTab()},
 * {@code getPageCount()}, {@code hasAdditionalPages()}, {@code getCurrentPage()},
 * {@code switchToNextPage()}, {@code switchToPreviousPage()} - and {@code switchToPage(int)} over the
 * host's own {@code selectedTab}, {@code pages} and {@code currentPage} fields, with no injectors.
 * The class tweaker's {@code transitive-inject-interface} line arms the interface on the screen class.
 *
 * <p>If either half is missing, the failure is silent in the exact shape this project exists to
 * catch: without the interface injection, {@code screen instanceof FabricCreativeModeInventoryScreen}
 * is false and a mod falls back to the plain screen; with the injection but without the mixin, every
 * call throws the interface's own {@code AssertionError("Implemented by mixin")} at the moment a mod
 * uses it. {@link #verifyClientScreenGetters()} measures both against the <b>loaded</b> class on a
 * client and throws a named failure; on a dedicated server it prints a named skip and throws
 * nothing. It never constructs the screen - that is the client acceptance probe's job, because the
 * values can only be checked against a real creative screen with a real page list.
 *
 * <h2>Why a guard exists here, and what would be silent without it</h2>
 *
 * <p>Everything this module publishes is a hook into a method the module does not own, so every one of
 * its failure modes is a hook that silently did not apply:
 *
 * <ul>
 *   <li><b>{@code CreativeModeTabMixin}'s {@code @Inject} on {@code CreativeModeTab.buildContents}.</b>
 *       If that injection is not applied - the selector stopped resolving, the mixin config lost a
 *       name, or Mixin never saw the class - then {@code MODIFY_OUTPUT_ALL} and every per-tab event
 *       simply never fire. A mod's items are absent from the creative menu, {@code
 *       modifyOutputEvent(...)} is a perfectly good {@code Event} object that nobody calls, no
 *       exception is thrown anywhere, and the log is clean. That is the exact shape this project
 *       exists to catch.</li>
 *   <li><b>{@code CreativeModeTabMixin}'s {@code @Unique} page field.</b> Upstream declares it as
 *       {@code @Unique private int page = -1;}. On this host a {@code @Unique} <b>instance</b> field's
 *       initialiser is merged as a field but never written, so the field stays {@code 0}. Nothing
 *       throws and nothing is logged; {@code fabric_getPage()} simply answers {@code 0} - "this tab
 *       is on page 0" - where upstream would have thrown. The module ships {@code Integer page} with
 *       no initialiser and {@code null} as the unset state instead, and this guard is what measures
 *       that the unset state is still observable. See {@code CreativeModeTabMixin}'s javadoc.</li>
 * </ul>
 *
 * <p>Both are measured against the <b>loaded</b> classes, after the class-tweaker translation and
 * after Mixin has run, which is the only moment at which either answer is the one a mod observes. A
 * failure throws {@code IllegalStateException} whose message starts with
 * {@code FORBRIC-CREATIVE-TAB-}, out of this module's {@code main} entrypoint, which Forbric reports
 * as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 *
 * <h2>The guard and the host's live state: a SKIP is the answer, not a fabricated drive</h2>
 *
 * <p>The drive in {@link #driveBuildContents} calls {@code CreativeModeTab.buildContents} on a
 * REGISTERED vanilla tab ({@code CreativeModeTabs.BUILDING_BLOCKS}), which reaches NeoForge's own
 * {@code EventHooks.onCreativeModeTabBuildContents}. <b>It is GATED on the host having built its
 * creative tabs</b>, and on a host that has not, it does not drive at all - it prints
 * {@code FORBRIC-CREATIVE-TAB-DRIVE-SKIPPED} and returns.
 *
 * <p>That gate is not caution, it is the correction of a measured launch failure. The first version
 * of this guard treated the host's parameters as an argument that may be null and reconstructed a
 * substitute; the guard then <b>aborted the launch on both the server and the client</b>. The
 * measured cause was not the parameters: the host's <b>items are not ready at P09</b>, so
 * {@code buildContents -> Output.accept -> new ItemStack -> Holder$Reference.components} throws
 * {@code NullPointerException: Components not bound yet}. See {@link #driveBuildContents} for the
 * stack and for the two-side table.
 *
 * <p>So, side by side, and this is the whole claim:
 *
 * <ul>
 *   <li><b>Dedicated server.</b> {@code CACHED_PARAMETERS} is {@code null} at every moment -
 *       {@code CreativeModeTabs.tryRebuildTabContents} has exactly one caller in the deployed
 *       sources and it is the client screen. The drive is <b>never attempted</b>, so this guard has
 *       <b>no side effect at all</b> here: no rebuild, no NeoForge
 *       {@code BuildCreativeModeTabContentsEvent}, no reflection write.</li>
 *   <li><b>Client.</b> At P09/P10, before any creative screen has existed, {@code CACHED_PARAMETERS}
 *       is {@code null} too, so the drive is <b>not attempted there either</b>. It becomes possible
 *       only after the host has itself built the tabs, which is exactly the moment at which the
 *       guarded rebuild is legal: the parameters are the host's own, the rebuild is idempotent, and
 *       the tab's two display collections are saved and written back in a {@code finally}, so its
 *       observable state is unchanged even if the rebuild throws.</li>
 * </ul>
 *
 * <p>What that costs is stated rather than glossed: on the acceptance runs this drive is SKIPPED, so
 * the runtime presence of this module's {@code @Inject} is <b>not</b> measured by a run. It is
 * measured instead, at build time, from the SHIPPED class file, by {@code ContractCheck}'s
 * {@code CT-INJECTION-METHOD} / {@code CT-INJECTION-AT} / {@code CT-SELECTOR-UNIQUE}. An
 * end-to-end firing of these events on a dedicated server is not reachable for the host's own
 * reasons - {@code buildContents} has exactly two callers and both are on the client screen's path
 * - so upstream Fabric API does not reach it there either.
 */
public final class NativeBootstrap implements ModInitializer {
	private static volatile boolean installed;

	private static volatile String pageProbeLine = "(the guard has not run)";
	private static volatile String buildContentsProbeLine = "(the guard has not run)";
	private static volatile String clientGetterProbeLine = "(the guard has not run)";

	/**
	 * What {@link #cachedParameters()} found, as text: {@code "null"}, {@code "present"} or
	 * {@code "unreadable: <reason>"}. Kept as three states rather than one nullable return, because
	 * "the host has not built its tabs yet" and "this module could not read the field" are different
	 * findings and must not print the same.
	 */
	private static volatile String parameterState = "(not read yet)";

	private NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Idempotent, and prints once per installation. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println("[Forbric] fabric-creative-tab-api-v1 native: installing; classLoader="
				+ loaderName(NativeBootstrap.class.getClassLoader()));

		verifyBridgesArmed();
		reportRefusal();

		System.out.println("[Forbric] fabric-creative-tab-api-v1 native: bridge guard PASSED - "
				+ pageProbeLine + "; " + buildContentsProbeLine + "; " + clientGetterProbeLine);
		System.out.println("[Forbric] fabric-creative-tab-api-v1 native: installed");
	}

	/**
	 * The guard: both rules, against the loaded classes.
	 *
	 * <p>Named failures, so that a run that goes wrong says which rule broke rather than printing a
	 * number nobody can act on:
	 *
	 * <ol>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-INTERFACE-NOT-MERGED} - {@code CreativeModeTab} is not
	 *       measured to implement {@code FabricCreativeModeTabImpl}, so
	 *       {@code CreativeModeTabsMixin.paginateTabs}'s cast of every registered tab to that type
	 *       would throw {@code ClassCastException} at the first tab rebuild.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-BUILDER-NOT-REACHED} - {@code FabricCreativeModeTab.builder()}
	 *       did not answer with {@code FabricCreativeModeTabBuilderImpl}, or the display-name
	 *       requirement upstream adds to {@code build()} is not enforced.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-PAGE-DEFAULT-LOST} - a freshly built tab does not report the
	 *       unset page. This is the {@code @Unique} instance field initialiser shape, measured
	 *       directly: upstream's default and the repair's unset state are both "no page yet", and the
	 *       wrong answer is {@code 0}, which is a legitimate page index.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-PAGE-NOT-STORED} - {@code fabric_setPage(int)} did not store
	 *       what {@code fabric_getPage()} read back, so the merged field is not the field the two
	 *       methods use.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-INJECTION-NOT-ARMED} - the host's own
	 *       {@code CreativeModeTab.buildContents} ran on a registered tab and the injected TAIL handler
	 *       did not fire either event. This is the module's silent-death shape: a mod's items are
	 *       absent from the creative menu, its {@code Event} object exists and nobody calls it, no
	 *       exception is thrown and the log stays clean.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-DRIVE-SKIPPED} - <b>not a failure and not a pass</b>. Printed
	 *       when the precondition below is false: the host has not built its creative tabs on this
	 *       side / at this phase, so the drive is <b>not attempted</b> and the events are not measured
	 *       by this run. The line carries the values it compared
	 *       ({@code CACHED_PARAMETERS}, registered tab count, side probe) and the measured host stack
	 *       that makes driving at that moment illegal.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-DRIVE-FAILED} - the drive WAS attempted - i.e. the host had
	 *       its own parameters, so its items had components - and it still could not be completed, with
	 *       the throwable, its message and its first six frames named. Kept distinct from the assertion
	 *       above on purpose: "the hook did not fire" and "the measurement broke" are different
	 *       findings and must not read the same.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-EVENT-NULL} / {@code -NOT-CACHED} / {@code -NOT-PER-TAB} - the
	 *       per-tab event registry answered null, answered a fresh event for a key it had already
	 *       answered for, or answered the same event for two different tabs.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-HOST-SHAPE-CHANGED} - {@code CreativeModeTabs.SEARCH} is no
	 *       longer aligned right, so {@code CreativeModeTabMixin}'s early return for the special tabs
	 *       (Search, Saved Hotbars, Survival Inventory) has stopped matching the host and every one of
	 *       them would have its output rewritten.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-CLIENT-INTERFACE-NOT-MERGED} - on a client, the loaded
	 *       {@code CreativeModeInventoryScreen} is not a {@code FabricCreativeModeInventoryScreen}.
	 *       Either the class tweaker's {@code transitive-inject-interface} line did not apply or the
	 *       class was loaded before the injection; a mod would take the plain-screen fallback while
	 *       this module claims the interface is armed.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-CLIENT-METHOD-NOT-MERGED} - the interface is present but the
	 *       loaded screen class does not DECLARE the wired methods with their published descriptors
	 *       ({@code getSelectedTab}, {@code getPageCount}, {@code hasAdditionalPages},
	 *       {@code getCurrentPage()I}, {@code switchToPage(I)Z}); or the inherited
	 *       {@code switchToNextPage()}/{@code switchToPreviousPage()} defaults do not resolve; or the
	 *       host's own {@code getCurrentPage()L...CreativeTabsScreenPage;} descriptor disappeared and
	 *       the measured overload pair is no longer complete. That is the injection-without-mixin
	 *       shape: every call would hit the interface's {@code AssertionError("Implemented by mixin")}
	 *       default.</li>
	 *   <li>{@code FORBRIC-CREATIVE-TAB-CLIENT-CHECK-SKIPPED} - <b>not a failure and not a pass.</b>
	 *       On a dedicated server {@code net.minecraft.client.Minecraft} is absent, so the client
	 *       screen class cannot exist and the client getter guard does not run. The line names the
	 *       measured reason. On a client this line is never printed.</li>
	 * </ol>
	 */
	public static void verifyBridgesArmed() {
		// (1) The mixin's interface merge.
		if (!FabricCreativeModeTabImpl.class.isAssignableFrom(CreativeModeTab.class)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-INTERFACE-NOT-MERGED: "
					+ "net.minecraft.world.item.CreativeModeTab does not implement"
					+ " net.fabricmc.fabric.impl.creativetab.FabricCreativeModeTabImpl, so"
					+ " CreativeModeTabMixin did not merge into the loaded class and"
					+ " CreativeModeTabsMixin.paginateTabs' cast of every registered tab to that type would"
					+ " throw ClassCastException at the first tab rebuild."
					+ " [target loader=" + loaderName(CreativeModeTab.class.getClassLoader())
					+ " mixin loader=" + loaderName(FabricCreativeModeTabImpl.class.getClassLoader()) + "]");
		}

		// (2) The builder, and the display-name rule it exists for.
		CreativeModeTab.Builder builder = FabricCreativeModeTab.builder();

		if (!(builder instanceof FabricCreativeModeTabBuilderImpl)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-BUILDER-NOT-REACHED: "
					+ "FabricCreativeModeTab.builder() answered with "
					+ (builder == null ? "null" : builder.getClass().getName())
					+ " instead of net.fabricmc.fabric.impl.creativetab.FabricCreativeModeTabBuilderImpl, so a"
					+ " mod's creative mode tab would silently lose the display-name requirement and the"
					+ " registry would reject it much later with an unrelated message.");
		}

		boolean nameRequired = false;

		try {
			builder.build();
		} catch (IllegalStateException expected) {
			nameRequired = "No display name set for CreativeModeTab".equals(expected.getMessage());
		}

		if (!nameRequired) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-BUILDER-NOT-REACHED: "
					+ "FabricCreativeModeTabBuilderImpl.build() accepted a builder with no title, but upstream's"
					+ " build() throws IllegalStateException(\"No display name set for CreativeModeTab\"). A mod"
					+ " that forgot its title would get a tab the game cannot label.");
		}

		// (3) A fresh tab must report the UNSET page.
		final CreativeModeTab fresh = FabricCreativeModeTab.builder()
				.title(Component.literal("forbric-creative-tab-guard"))
				.icon(() -> new ItemStack(Items.STONE))
				.build();

		if (!(fresh instanceof FabricCreativeModeTabImpl)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-INTERFACE-NOT-MERGED: a tab built through"
					+ " FabricCreativeModeTab.builder() is a " + fresh.getClass().getName()
					+ ", which does not implement FabricCreativeModeTabImpl; the interface merge is"
					+ " per-class, not per-construction-path, so this cannot happen unless the mixin applied"
					+ " to a different class than the one builder() constructs");
		}

		final FabricCreativeModeTabImpl freshImpl = (FabricCreativeModeTabImpl) fresh;
		int observedPage = Integer.MIN_VALUE;
		String observedThrown = null;

		try {
			observedPage = freshImpl.fabric_getPage();
		} catch (IllegalStateException expected) {
			observedThrown = expected.getMessage();
		}

		if (observedThrown == null) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-PAGE-DEFAULT-LOST: a freshly built"
					+ " CreativeModeTab whose page was never set answered fabric_getPage()=" + observedPage
					+ " instead of throwing IllegalStateException(\"Creative mode tab has no page\"). That is"
					+ " the @Unique instance field initialiser shape: upstream's field carries -1 and this"
					+ " host does not write a mixin's instance field initialiser into the target, so the field"
					+ " kept its JVM default. 0 is a legitimate page index, so nothing about this failure names"
					+ " itself at the point it happens.");
		}

		if (!"Creative mode tab has no page".equals(observedThrown)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-PAGE-DEFAULT-LOST: the unset page threw"
					+ " IllegalStateException with message \"" + observedThrown + "\" instead of upstream's"
					+ " \"Creative mode tab has no page\", so a mod matching on that message would not see it");
		}

		// (4) And the merged field really is the one both methods use.
		freshImpl.fabric_setPage(41);
		int readBack = freshImpl.fabric_getPage();

		if (readBack != 41) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-PAGE-NOT-STORED: fabric_setPage(41) then"
					+ " fabric_getPage() answered " + readBack + " instead of 41; the field paginateTabs"
					+ " writes is not the field the accessors read, so every modded tab would land on page 0");
		}

		pageProbeLine = "the page field is measured UNSET on a fresh tab (IllegalStateException"
				+ " \"Creative mode tab has no page\") and fabric_setPage(41) reads back as 41";

		// (5) Drive the host's own buildContents and require the injected TAIL handler to run, with both
		// events observed. Done LAST, because it is the only step that touches a live tab.
		driveBuildContents();

		// And the two event objects a mod holds are real, distinct, and cached per key.
		Event<CreativeModeTabEvents.ModifyOutput> perTab =
				CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.BUILDING_BLOCKS);

		if (perTab == null) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-EVENT-NULL:"
					+ " CreativeModeTabEvents.modifyOutputEvent(BUILDING_BLOCKS) answered null, so a mod's"
					+ " per-tab listener could not be registered at all");
		}

		if (perTab != CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.BUILDING_BLOCKS)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-EVENT-NOT-CACHED:"
					+ " CreativeModeTabEvents.modifyOutputEvent returns a NEW event for a key it has already"
					+ " answered for, so a mod that asks twice for one tab registers on an event the host"
					+ " never invokes");
		}

		if (perTab == CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.SEARCH)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-EVENT-NOT-PER-TAB:"
					+ " CreativeModeTabEvents.modifyOutputEvent answers the SAME event for two different"
					+ " creative mode tabs, so a listener for one tab would fire for another");
		}

		// Both events fire on the OTHER family of tabs too: BUILDING_BLOCKS is the tab upstream's own
		// first branch skips nothing for, but OP_BLOCKS is the one whose events are gated on
		// hasPermissions. A tab marked aligned-right is skipped entirely unless it is OP_BLOCKS.
		if (!BuiltInRegistries.CREATIVE_MODE_TAB.getValueOrThrow(CreativeModeTabs.SEARCH).isAlignedRight()) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-HOST-SHAPE-CHANGED:"
					+ " CreativeModeTabs.SEARCH is no longer aligned right. CreativeModeTabMixin.getStacks"
					+ " returns early for aligned-right tabs other than OP_BLOCKS, so the whole early-return"
					+ " branch that protects the Search / Saved Hotbars / Survival Inventory tabs has stopped"
					+ " matching the host and every one of those tabs would have its output rewritten.");
		}

		// (6) The wired client methods, on a client only; named skip on a dedicated server.
		verifyClientScreenGetters();
	}

	/**
	 * Measures the wired client methods against the LOADED client classes, and does nothing but
	 * print a named skip on a dedicated server.
	 *
	 * <p>What it proves, and why it is not a duplicate of the client acceptance probe:
	 * <ul>
	 *   <li>the class tweaker's {@code transitive-inject-interface} line really put
	 *       {@code FabricCreativeModeInventoryScreen} on the loaded
	 *       {@code CreativeModeInventoryScreen} - not merely in the tweaker file;</li>
	 *   <li>{@code CreativeModeInventoryScreenMixin} really merged the concrete methods into the target
	 *       class. The scan over {@code getDeclaredMethods} is the discriminator: an injected interface
	 *       without the mixin leaves the screen with the interface's {@code AssertionError} defaults and
	 *       NO declared methods, while a merged mixin puts the concrete methods on the class itself;</li>
	 *   <li>each method's parameter and return types are the published ones, so a mixin that merged a
	 *       method with the wrong descriptor cannot pass;</li>
	 *   <li>the loaded class carries BOTH {@code getCurrentPage} descriptors - the host's
	 *       {@code ()L...CreativeTabsScreenPage;} and the merged {@code ()I} - because the interface-
	 *       typed call and the host-typed call each need their own.</li>
	 * </ul>
	 *
	 * <p>It deliberately does NOT construct a screen or read a page count. Those are VALUE claims:
	 * they need a live creative player and a screen whose {@code init()} has run, so they are measured
	 * by the client acceptance probe ({@code probe/clientcheck}), not from this entrypoint. Saying so
	 * keeps the two instruments from being confused with each other.
	 *
	 * <p>On a dedicated server {@code net.minecraft.client.Minecraft} is genuinely absent (NeoForge's
	 * dist cleaner removes it), so {@code CreativeModeInventoryScreen} cannot be loaded and this
	 * method prints {@code FORBRIC-CREATIVE-TAB-CLIENT-CHECK-SKIPPED} with the measured reason. That
	 * is a named skip, not a pass: the line says the client getters were not measured on this side.
	 */
	private static void verifyClientScreenGetters() {
		final Class<?> screen;

		try {
			screen = Class.forName("net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen",
					false, NativeBootstrap.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError absent) {
			clientGetterProbeLine = "the client getter guard was SKIPPED on this side ("
					+ sideDescription() + ", " + absent.getClass().getSimpleName()
					+ "), so the wired client methods were not measured by this run";
			System.out.println("[Forbric] fabric-creative-tab-api-v1 native:"
					+ " FORBRIC-CREATIVE-TAB-CLIENT-CHECK-SKIPPED: the wired client methods are NOT"
					+ " measured here. Measured before deciding: thisSideLooksLike=" + sideDescription()
					+ ", CreativeModeInventoryScreen load=" + absent.getClass().getName()
					+ " (" + absent.getMessage() + "). A dedicated server has no"
					+ " net.minecraft.client.Minecraft and no client screen, so there is nothing to measure;"
					+ " the client acceptance probe measures the values on a real creative screen.");
			return;
		}

		final Class<?> iface;

		try {
			iface = Class.forName(
					"net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen",
					false, NativeBootstrap.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError broken) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-INTERFACE-NOT-MERGED: the deployed"
					+ " client screen class loaded, but this module's own"
					+ " net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen could"
					+ " not be loaded, so the wired client methods cannot be claimed.", broken);
		}

		if (!iface.isAssignableFrom(screen)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-INTERFACE-NOT-MERGED: the loaded"
					+ " net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen is NOT a"
					+ " net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen."
					+ " The class tweaker's transitive-inject-interface line did not reach the loaded class, or"
					+ " the class was loaded before the injection. A mod's instanceof would be false and it"
					+ " would fall back to the plain screen while fabric.mod.json claims the interface is"
					+ " armed. [screen loader=" + loaderName(screen.getClassLoader())
					+ " interface loader=" + loaderName(iface.getClassLoader()) + "]");
		}

		checkClientGetter(screen, "getSelectedTab", "net.minecraft.world.item.CreativeModeTab");
		checkClientGetter(screen, "getPageCount", "int");
		checkClientGetter(screen, "hasAdditionalPages", "boolean");
		checkClientGetter(screen, "getCurrentPage", "int");
		checkClientGetter(screen, "switchToPage", new Class<?>[] { int.class }, "boolean");
		checkClientInheritedMethod(screen, "switchToNextPage", "boolean");
		checkClientInheritedMethod(screen, "switchToPreviousPage", "boolean");

		// The host's own getCurrentPage()L...CreativeTabsScreenPage; must still be declared next to
		// the merged getCurrentPage()I. The client probe calls both call sites; this guard only proves
		// the descriptors are both present on the loaded class.
		boolean intGetCurrentPage = false;
		boolean hostGetCurrentPage = false;

		for (java.lang.reflect.Method method : screen.getDeclaredMethods()) {
			if (!"getCurrentPage".equals(method.getName()) || method.getParameterCount() != 0) {
				continue;
			}

			String returnType = method.getReturnType().getName();

			if ("int".equals(returnType)) {
				intGetCurrentPage = true;
			}

			if ("net.neoforged.neoforge.client.gui.CreativeTabsScreenPage".equals(returnType)) {
				hostGetCurrentPage = true;
			}
		}

		if (!intGetCurrentPage || !hostGetCurrentPage) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-METHOD-NOT-MERGED: the loaded"
					+ " CreativeModeInventoryScreen declares getCurrentPage()I=" + intGetCurrentPage
					+ " and getCurrentPage()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;="
					+ hostGetCurrentPage + ". BOTH descriptors are required: the interface-typed call needs"
					+ " ()I and the host-typed call needs the host descriptor. A mixin that dropped either one"
					+ " breaks one of the two call sites even if the other still works.");
		}

		clientGetterProbeLine = "the loaded CreativeModeInventoryScreen is a"
				+ " FabricCreativeModeInventoryScreen and DECLARES getSelectedTab()"
				+ " net.minecraft.world.item.CreativeModeTab, getPageCount()int, hasAdditionalPages()boolean,"
				+ " getCurrentPage()int AND getCurrentPage()CreativeTabsScreenPage, switchToPage(int)boolean,"
				+ " with switchToNextPage()/switchToPreviousPage() resolving as boolean defaults"
				+ " (mixin merged, not the interface defaults)";
	}

	/**
	 * One wired method must be DECLARED by the loaded screen class, with the published parameter and
	 * return types.
	 *
	 * <p>The scan is over {@code getDeclaredMethods()} rather than {@code getDeclaredMethod}: the
	 * loaded class has TWO zero-argument methods named {@code getCurrentPage} (the host's
	 * {@code ()L...CreativeTabsScreenPage;} and the merged {@code ()I}), and a name-only lookup would
	 * return an arbitrary one of the pair. {@code getDeclaredMethods} lets this guard require the
	 * descriptor it is actually asserting.
	 */
	private static void checkClientGetter(Class<?> screen, String name, String expectedReturnType) {
		checkClientGetter(screen, name, new Class<?>[0], expectedReturnType);
	}

	private static void checkClientGetter(Class<?> screen, String name, Class<?>[] parameterTypes,
			String expectedReturnType) {
		boolean found = false;
		String actual = "(no method with that name and parameter types)";

		for (java.lang.reflect.Method method : screen.getDeclaredMethods()) {
			if (!name.equals(method.getName())
					|| !java.util.Arrays.equals(parameterTypes, method.getParameterTypes())) {
				continue;
			}

			actual = method.getReturnType() == null ? "null" : method.getReturnType().getName();

			if (expectedReturnType.equals(actual)) {
				found = true;
				break;
			}
		}

		if (!found) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-METHOD-NOT-MERGED: the loaded"
					+ " CreativeModeInventoryScreen is a FabricCreativeModeInventoryScreen but does not"
					+ " DECLARE " + name + " with the published return type " + expectedReturnType
					+ " (found " + actual + "). It therefore inherits the interface's default, which throws"
					+ " AssertionError(\"Implemented by mixin\"). CreativeModeInventoryScreenMixin did not"
					+ " merge - the interface injection and the mixin are two different mechanisms and this"
					+ " guard measures both. [screen loader=" + loaderName(screen.getClassLoader()) + "]");
		}
	}

	/**
	 * An inherited interface default - {@code switchToNextPage()}/{@code switchToPreviousPage()} -
	 * must resolve on the loaded screen class with the published return type.
	 */
	private static void checkClientInheritedMethod(Class<?> screen, String name, String expectedReturnType) {
		final java.lang.reflect.Method method;

		try {
			method = screen.getMethod(name);
		} catch (NoSuchMethodException absent) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-METHOD-NOT-MERGED: the loaded"
					+ " CreativeModeInventoryScreen has no resolvable " + name + "(); the interface's"
					+ " default must be inherited by the host class once the interface is injected.",
					absent);
		}

		String actual = method.getReturnType() == null ? "null" : method.getReturnType().getName();

		if (!expectedReturnType.equals(actual)) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-CLIENT-METHOD-NOT-MERGED:"
					+ " CreativeModeInventoryScreen." + name + "() resolves with return type " + actual
					+ " and the published interface requires " + expectedReturnType + ".");
		}
	}

	/**
	 * Drives {@code CreativeModeTab.buildContents} on a REGISTERED tab and requires
	 * {@code CreativeModeTabMixin}'s injected TAIL handler to have run, witnessed by both events
	 * firing. <b>GATED</b> - see the precondition below. On a host that has never built its creative
	 * tabs this method does NOT drive, does NOT throw, and says so by name.
	 *
	 * <h2>THE PRECONDITION, and why it is a condition rather than an argument</h2>
	 *
	 * <p>This method is called from {@code install()}, i.e. from this module's {@code main} entrypoint
	 * at P09/P10 - <b>before the world exists</b>. The first version of it treated the host's own
	 * {@code CreativeModeTabs.CACHED_PARAMETERS} as an <i>argument that may be null</i> and
	 * reconstructed a substitute when it was. <b>That crashed the launch on the server AND on the
	 * client</b>, and the measured cause is not what either reading predicted:
	 *
	 * <pre>
	 * java.lang.NullPointerException: Components not bound yet
	 *   at java.util.Objects.requireNonNull
	 *   &lt;- net.minecraft.core.Holder$Reference.components
	 *   &lt;- net.minecraft.world.item.ItemStack.&lt;init&gt;
	 *   &lt;- net.minecraft.world.item.CreativeModeTab$Output.accept
	 *   &lt;- net.minecraft.world.item.CreativeModeTabs.lambda$bootstrap$1   (BUILDING_BLOCKS' generator)
	 * </pre>
	 *
	 * <p>So the parameters were never the problem. <b>The host's own items are not ready at P09.</b>
	 * The BUILDING_BLOCKS generator calls {@code items.accept(Items.OAK_LOG)}, which constructs an
	 * {@code ItemStack}, which asks its item holder for its data components - and the item registry's
	 * holders are not bound to their components at that phase. Driving {@code buildContents} at P09 is
	 * therefore <b>not a semantically legitimate action at all</b>, whatever parameters are handed to
	 * it: it is asking the host to build item stacks at a moment when the host cannot build item
	 * stacks. Reconstructing {@code feature flags}, {@code hasPermissions} and a
	 * {@code RegistryAccess} out of this module's imagination did not cause the failure, it only hid
	 * why the failure was inevitable.
	 *
	 * <p>{@code CACHED_PARAMETERS} is the only evidence this module can read that the host HAS built
	 * its tabs on this side, and therefore that item components ARE bound and the build path IS
	 * reachable. It is assigned only from {@code CreativeModeTabs.buildAllTabContents}, whose only
	 * reachable caller is {@code CreativeModeInventoryScreen.tryRebuildTabContents} - measured, one
	 * caller each in the deployed sources. So:
	 *
	 * <table>
	 *   <caption>The two sides, explicitly</caption>
	 *   <tr><th>observation</th><th>what it means</th><th>what this method does</th></tr>
	 *   <tr>
	 *     <td>{@code CACHED_PARAMETERS == null}</td>
	 *     <td>the host has not built its creative tabs on this side / at this phase; item components
	 *         may not be bound; the build path is not reachable here. This is what a
	 *         <b>dedicated server</b> answers at every moment, and what a <b>client</b> answers at
	 *         P09/P10 before any creative screen has existed.</td>
	 *     <td><b>SKIP</b>, loudly and by name. The events are NOT measured here.</td>
	 *   </tr>
	 *   <tr>
	 *     <td>{@code CACHED_PARAMETERS != null}</td>
	 *     <td>the host has already built its tabs, so its items have components and the rebuild is a
	 *         legal, idempotent re-run with the host's own flags and lookup.</td>
	 *     <td><b>DRIVE</b>, and require both events; the tab's collections are saved and restored.</td>
	 *   </tr>
	 * </table>
	 *
	 * <h2>Why a registered tab and not a throwaway one</h2>
	 *
	 * <p>{@code buildContents} reaches NeoForge's {@code EventHooks.onCreativeModeTabBuildContents},
	 * and a NeoForge mod's listener plausibly asks the event for its tab KEY - which for an
	 * unregistered tab answers {@code null} or throws inside <b>that mod's</b> handler. A guard that
	 * can fail because of a third party's perfectly reasonable listener is not a guard. So the drive
	 * uses a real vanilla tab.
	 *
	 * <h2>And why the driven case is not a mutation</h2>
	 *
	 * <p>The rebuild uses the host's OWN parameters, and the tab's two display collections are saved
	 * before the call and written back afterwards, unconditionally, in a {@code finally}. So the
	 * observable state of {@code BUILDING_BLOCKS} is the same before and after, including when the
	 * rebuild throws.
	 *
	 * <h2>What the SKIP means, and what it does not</h2>
	 *
	 * <p>A skip is not a pass. It says: <i>on this side at this phase, the host cannot be asked to
	 * rebuild a tab, so the runtime presence of this module's {@code @Inject} is not measured by this
	 * run.</i> That measurement is not lost - it is taken at build time instead, by
	 * {@code ContractCheck}'s {@code CT-INJECTION-METHOD} and {@code CT-INJECTION-AT}, which read the
	 * {@code @Inject} annotation out of the SHIPPED {@code CreativeModeTabMixin.class}, and by
	 * {@code CT-SELECTOR-UNIQUE}, which counts the overloads. What is genuinely given up on a server
	 * is a live end-to-end firing of the events, and that is given up because the HOST gives it up:
	 * upstream Fabric API's own hooks are equally unreachable on a dedicated server, because
	 * {@code buildContents} has exactly two callers and both are on the client screen's path.
	 */
	private static void driveBuildContents() {
		final CreativeModeTab tab;

		try {
			tab = BuiltInRegistries.CREATIVE_MODE_TAB.getValueOrThrow(CreativeModeTabs.BUILDING_BLOCKS);
		} catch (Throwable t) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-DRIVE-FAILED: the drive needs the registered"
					+ " CreativeModeTabs.BUILDING_BLOCKS tab and could not get it", t);
		}

		// ---- THE PRECONDITION. Read it as a gate, not as an argument that may be null.
		final CreativeModeTab.ItemDisplayParameters parameters = cachedParameters();

		if (parameters == null) {
			buildContentsProbeLine = "the drive was SKIPPED on this side and phase ("
					+ parameterState + "), so the events are NOT measured by this run";
			System.out.println("[Forbric] fabric-creative-tab-api-v1 native:"
					+ " FORBRIC-CREATIVE-TAB-DRIVE-SKIPPED: the creative-tab drive is NOT attempted."
					+ " Measured before deciding: CreativeModeTabs.CACHED_PARAMETERS=" + parameterState
					+ ", registeredTabs=" + registeredTabCount()
					+ ", thisSideLooksLike=" + sideDescription() + "."
					+ " CreativeModeTabs.buildAllTabContents has never run here, so the host has not"
					+ " produced the ItemDisplayParameters a rebuild requires AND, measured on the regression"
					+ " run's own stack, the host's items are not ready at this phase:"
					+ " buildContents -> Output.accept -> new ItemStack -> Holder$Reference.components ->"
					+ " java.lang.NullPointerException(\"Components not bound yet\"). Driving buildContents"
					+ " here is therefore not a legitimate action, whatever parameters are passed to it,"
					+ " and this module will not pass the host fabricated ones."
					+ " This is a SKIP and not a pass: nothing here says the injection is armed."
					+ " CT-INJECTION-METHOD / CT-INJECTION-AT measure the shipped CreativeModeTabMixin.class"
					+ " for the @Inject instead, and on a dedicated server an end-to-end firing of these"
					+ " events is not reachable for the host's own reasons - buildContents has exactly two"
					+ " callers and both are on the client screen's path.");
			return;
		}

		// ---- DRIVE. The host has built its tabs, so its items have components and this is legal.
		final Object savedDisplayItems = readField(tab, "displayItems");
		final Object savedSearchTabItems = readField(tab, "displayItemsSearchTab");
		final int[] perTabHits = { 0 };
		final int[] allHits = { 0 };

		Event<CreativeModeTabEvents.ModifyOutputAll> all = CreativeModeTabEvents.MODIFY_OUTPUT_ALL;
		Event<CreativeModeTabEvents.ModifyOutput> perTab =
				CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.BUILDING_BLOCKS);

		all.register((modified, output) -> {
			if (modified == tab) {
				allHits[0]++;
			}
		});
		perTab.register(output -> perTabHits[0]++);

		try {
			tab.buildContents(parameters);
		} catch (RuntimeException | Error e) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-DRIVE-FAILED: driving the host's"
					+ " CreativeModeTab.buildContents threw " + e.getClass().getName()
					+ " out of a call this module made on a registered vanilla tab, with the host's OWN"
					+ " parameters. [cause=" + describe(e) + " parametersFromHostCachedParameters="
					+ (parameterState == null ? "?" : parameterState)
					+ " registeredTabs=" + registeredTabCount()
					+ " thisSideLooksLike=" + sideDescription() + "]", e);
		} finally {
			writeField(tab, "displayItems", savedDisplayItems);
			writeField(tab, "displayItemsSearchTab", savedSearchTabItems);
		}

		if (perTabHits[0] == 0 || allHits[0] == 0) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-INJECTION-NOT-ARMED:"
					+ " CreativeModeTab.buildContents ran on a registered tab and"
					+ " CreativeModeTabMixin's injected TAIL handler did not fire the events it owns"
					+ " [modifyOutputEvent(" + CreativeModeTabs.BUILDING_BLOCKS.identifier()
					+ ") hits=" + perTabHits[0] + ", MODIFY_OUTPUT_ALL hits=" + allHits[0] + "]. With that"
					+ " injection missing, a mod's items are simply absent from the creative menu, its"
					+ " Event object is a perfectly good object nobody calls, no exception is thrown"
					+ " anywhere and the log stays clean.");
		}

		buildContentsProbeLine = "both creative-tab events are measured to fire from"
				+ " CreativeModeTab.buildContents on a registered tab (per-tab hits=" + perTabHits[0]
				+ ", MODIFY_OUTPUT_ALL hits=" + allHits[0] + "), with the tab's display collections restored"
				+ " afterwards";
	}

	/**
	 * A throwable's class, message and first few frames, as bounded text for a failure message.
	 *
	 * <p>Added because the FIRST version of this guard reported only the throwable's CLASS - and a bare
	 * {@code java.lang.NullPointerException} with no frames is not a diagnosis, it is a rumour. The
	 * regression run proved that: the message said the drive "threw java.lang.NullPointerException"
	 * and said nothing about where.
	 */
	private static String describe(Throwable t) {
		StringBuilder sb = new StringBuilder();
		sb.append(t.getClass().getName());

		if (t.getMessage() != null) {
			sb.append(": ").append(t.getMessage());
		}

		StackTraceElement[] frames = t.getStackTrace();
		sb.append(" at ");

		for (int i = 0; i < frames.length && i < 6; i++) {
			if (i > 0) {
				sb.append(" <- ");
			}
			sb.append(frames[i].getClassName()).append('.').append(frames[i].getMethodName())
					.append(':').append(frames[i].getLineNumber());
		}

		return sb.toString();
	}

	/**
	 * The host's own last creative-tab display parameters, read reflectively, or {@code null}.
	 *
	 * <p>Reflection rather than a field reference, deliberately: the compile-time view of this module
	 * does NOT have the class tweaker applied (the module declares no {@code classTweakerCompile}),
	 * because none of its three mixins needs the widened access to compile. The class tweaker's
	 * {@code accessible field CreativeModeTabs CACHED_PARAMETERS} line is applied at RUNTIME by
	 * {@code dev.forbric.bootstrap}, so a source reference would not compile here while a reflective
	 * one reads exactly the same field on the loaded class.
	 */
	private static CreativeModeTab.ItemDisplayParameters cachedParameters() {
		try {
			java.lang.reflect.Field field = CreativeModeTabs.class.getDeclaredField("CACHED_PARAMETERS");
			field.setAccessible(true);
			CreativeModeTab.ItemDisplayParameters value =
					(CreativeModeTab.ItemDisplayParameters) field.get(null);
			parameterState = value == null ? "null" : "present";
			return value;
		} catch (ReflectiveOperationException | RuntimeException e) {
			parameterState = "unreadable: " + e;
			return null;
		}
	}

	/** How many creative mode tabs are registered, as a measured fact for the skip line. */
	private static int registeredTabCount() {
		try {
			return BuiltInRegistries.CREATIVE_MODE_TAB.size();
		} catch (Throwable t) {
			return -1;
		}
	}

	/**
	 * Which side this looks like, as a MEASURED fact rather than a guess.
	 *
	 * <p>The probe is {@code net.minecraft.client.Minecraft}, which is exactly the probe four other
	 * modules in this tree use and which NeoForge's own dist cleaner makes meaningful: the dedicated
	 * server logs {@code Attempted to load class net.minecraft.client.Minecraft which is not present
	 * on the dedicated server} and the class genuinely is absent there. It is reported as a
	 * <b>description</b> and not as a branch on behaviour, because the behaviour is decided by
	 * {@code CACHED_PARAMETERS} alone - a fact about the host's progress, not about its side - and
	 * saying otherwise would be an assumption dressed as a test.
	 */
	private static String sideDescription() {
		try {
			Class.forName("net.minecraft.client.Minecraft", false, NativeBootstrap.class.getClassLoader());
			return "client-classes-present";
		} catch (Throwable t) {
			return "no-net.minecraft.client.Minecraft(" + t.getClass().getSimpleName() + ")";
		}
	}

	/** A private field of a Minecraft class, read reflectively. */
	private static Object readField(Object owner, String name) {
		try {
			java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
			field.setAccessible(true);
			return field.get(owner);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-DRIVE-FAILED: the drive cannot read "
					+ owner.getClass().getName() + "." + name + " to restore it after the rebuild", e);
		}
	}

	/** A private field of a Minecraft class, written reflectively; used only to put back what we read. */
	private static void writeField(Object owner, String name, Object value) {
		try {
			java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
			field.setAccessible(true);
			field.set(owner, value);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("FORBRIC-CREATIVE-TAB-DRIVE-FAILED: the drive cannot write "
					+ owner.getClass().getName() + "." + name + " back after the rebuild, so the drive would"
					+ " have left a live tab modified", e);
		}
	}

	/**
	 * The module's remaining client refusal, announced by name at install time.
	 *
	 * <p>It is printed rather than thrown: the refused per-tab model is a separate set of methods a
	 * mod reaches only by name, and the common half plus the wired client methods are fully armed, so
	 * refusing to install would throw away everything a normal mod uses in order to make a point
	 * about something it does not use. What is refused is stated here, in the module's
	 * {@code fabric.mod.json} under {@code custom.forbric:native.not-reproduced} /
	 * {@code not-reproduced-methods} / {@code client-refusal}, and in
	 * {@code net.fabricmc.fabric.api.client.creativetab.v1}'s package javadoc.
	 */
	public static void reportRefusal() {
		System.out.println("[Forbric] fabric-creative-tab-api-v1 native: WIRED"
				+ " net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen -"
				+ " getSelectedTab()/getPageCount()/hasAdditionalPages()/getCurrentPage()/switchToNextPage()/"
				+ "switchToPreviousPage()/switchToPage(int) are implemented over the host's own"
				+ " selectedTab/pages/currentPage fields by CreativeModeInventoryScreenMixin (no injectors),"
				+ " and the class-tweaker transitive-inject-interface line arms the interface on"
				+ " net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen. getCurrentPage()I"
				+ " was MEASURED to coexist with the host's getCurrentPage()Lnet/neoforged/neoforge/client/gui/"
				+ "CreativeTabsScreenPage; - both descriptors are on the loaded class and each call site"
				+ " resolves to its own. STILL REFUSED, by name: getTabsOnPage(int), getPage(CreativeModeTab),"
				+ " setSelectedTab(CreativeModeTab), and upstream's GUI classes"
				+ " FabricCreativeGuiComponents$CreativeModeTabButton, FabricCreativeGuiComponents$Type and"
				+ " FabricCreativeGuiComponents. Reason, by name: those three methods need upstream's PER-TAB"
				+ " page model (FabricCreativeModeTabImpl.fabric_getPage(), assigned by"
				+ " CreativeModeTabsMixin.paginateTabs), which is a different computation from the host's"
				+ " pages list that getPageCount/getCurrentPage/switchToPage use. A modded tab's"
				+ " fabric_getPage() can disagree with pages.indexOf(host page), and the two are not silently"
				+ " mapped onto each other. The GUI classes would add a second pair of page buttons and a"
				+ " second page pipeline. The value/model differences are recorded in fabric.mod.json under"
				+ " runtime-divergences-not-event-constants.");
	}

	/** The last page-probe line, or a marker saying the guard has not run. */
	public static String pageProbeLine() {
		return pageProbeLine;
	}

	/** The last buildContents-probe line, or a marker saying the guard has not run. */
	public static String buildContentsProbeLine() {
		return buildContentsProbeLine;
	}

	/** Every member this module adds to a class it does not own, for a reader who wants the list. */
	public static List<String> bridgedMembers() {
		return List.of(
				"net.minecraft.world.item.CreativeModeTab implements"
						+ " net.fabricmc.fabric.impl.creativetab.FabricCreativeModeTabImpl",
				"net.minecraft.world.item.CreativeModeTab.fabric_getPage()I / fabric_setPage(I)V",
				"net.minecraft.world.item.CreativeModeTab.buildContents(ItemDisplayParameters)V TAIL ->"
						+ " CreativeModeTabEvents.MODIFY_OUTPUT_ALL and CreativeModeTabEventsImpl's per-key event",
				"net.minecraft.world.item.CreativeModeTabs.buildAllTabContents(ItemDisplayParameters)V TAIL ->"
						+ " paginateTabs (page, row, column, overlap detection)",
				"net.minecraft.world.item.CreativeModeTabs.validate()V HEAD -> cancelled",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen implements"
						+ " net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.getSelectedTab()"
						+ "Lnet/minecraft/world/item/CreativeModeTab; -> @Shadow selectedTab",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.getPageCount()I ->"
						+ " @Shadow pages.size()",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.hasAdditionalPages()Z ->"
						+ " @Shadow pages.size() > 1",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.getCurrentPage()I ->"
						+ " pages.indexOf(@Shadow currentPage); coexists with the host's"
						+ " getCurrentPage()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;",
				"net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.switchToPage(I)Z ->"
						+ " @Shadow currentPage = pages.get(page), with the host's own bounds/no-op rules;"
						+ " switchToNextPage()/switchToPreviousPage() are the interface defaults that call it");
	}

	private static String loaderName(ClassLoader loader) {
		return loader == null ? "<bootstrap>" : loader.getClass().getSimpleName() + "@"
				+ Integer.toHexString(System.identityHashCode(loader));
	}
}
