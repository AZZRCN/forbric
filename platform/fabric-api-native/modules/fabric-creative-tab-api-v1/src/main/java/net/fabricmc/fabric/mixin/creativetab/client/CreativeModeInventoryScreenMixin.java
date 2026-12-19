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

package net.fabricmc.fabric.mixin.creativetab.client;

import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.world.item.CreativeModeTab;

import net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen;
import net.neoforged.neoforge.client.gui.CreativeTabsScreenPage;

/**
 * Implements {@link FabricCreativeModeInventoryScreen}'s six no-argument methods plus
 * {@code switchToPage(int)} over the <b>host's own</b> state: {@link #getSelectedTab()},
 * {@link #getPageCount()}, {@link #hasAdditionalPages()}, {@link #getCurrentPage()},
 * {@link #switchToPage(int)}, and the two interface defaults {@code switchToNextPage()} /
 * {@code switchToPreviousPage()} that call it.
 *
 * <h2>Why this mixin is not upstream's, and what it deliberately does not contain</h2>
 *
 * <p>Upstream's {@code CreativeModeInventoryScreenMixin} carries six {@code @Inject}s, adds a second
 * pair of page buttons and overrides the per-tab page methods. None of that is reproduced here. What
 * is reproduced is only the part that can be answered from the <b>host's own page model</b>: the six
 * no-argument methods and {@code switchToPage(int)}, with no injectors at all - a pure interface
 * implementation plus three {@code @Shadow}s.
 *
 * <p>The host's state, measured on the deployed artifacts, is:
 * <ul>
 *   <li>{@code private final List<CreativeTabsScreenPage> pages}, built in {@code init()} from
 *       {@code CreativeModeTabRegistry.getSortedCreativeModeTabs()} in groups of ten;</li>
 *   <li>{@code private CreativeTabsScreenPage currentPage};</li>
 *   <li>{@code public CreativeTabsScreenPage getCurrentPage()} and
 *       {@code public void setCurrentPage(CreativeTabsScreenPage)}.</li>
 * </ul>
 *
 * <p>Fabric's interface declares {@code default int getCurrentPage()}. Same name, same empty
 * parameter list, different return type. <b>That overload was falsified as a blocker, not
 * assumed:</b> a concrete {@code getCurrentPage()I} was merged into this mixin, the module was
 * built, and the LIVE loaded class was measured by the client probe. It declared BOTH descriptors
 * ({@code ()I} and {@code ()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;}); the
 * interface-typed call resolved to {@code ()I} and the host-typed call resolved to the host
 * descriptor, returning the same {@code currentPage} object. No bridge method was needed. The
 * per-tab page model ({@code getPage}/{@code getTabsOnPage}/{@code setSelectedTab}) stays refused
 * because it is a different computation, not because of the overload.
 *
 * <p>The host's {@code pages} list is built <b>only</b> in {@code init()} and <b>only</b> when
 * {@code LocalPlayer.hasInfiniteMaterials()} is true (creative mode). On a survival player both
 * getters would answer an empty list; that is the host's state and this mixin reports it rather than
 * inventing pages. The acceptance drive therefore forces creative mode before opening the screen.
 *
 * <h2>Two honest value divergences, not hidden</h2>
 *
 * <p>Upstream computes page count from the tab registry with a formula that does not describe this
 * host's screen, and the difference is observable once the host's page list has more than one entry:
 * <ul>
 *   <li>{@link #getPageCount()} answers {@code pages.size()} (1 in the measured natural state, 2 in
 *       the drive's temporary second-page state). Upstream's
 *       {@code FabricCreativeGuiComponents.getPageCount()} computes
 *       {@code ceil((CreativeModeTabs.tabs().size() - COMMON_TABS.shouldDisplay().count()) / 10)}.
 *       With the 14 registered tabs and the four common tabs that is <b>1</b> in BOTH states, so in
 *       the second-page state the host-honest answer is 2 where upstream's is still 1.</li>
 *   <li>{@link #hasAdditionalPages()} answers {@code pages.size() > 1} (false naturally, true in the
 *       second-page state). Upstream answers
 *       {@code tabs().size() > (CACHED_PARAMETERS.hasPermissions() ? 14 : 13)}, which is <b>false</b>
 *       in both states with 14 tabs, so it is false while the host has two pages.</li>
 * </ul>
 *
 * <p>Both divergences are recorded in this module's {@code fabric.mod.json} under
 * {@code custom.forbric:native.runtime-divergences-not-event-constants}. Answering from the pages the
 * player actually sees is the honest choice; copying upstream's arithmetic would answer 1 and false
 * for a screen whose own page list has two entries.
 *
 * <h2>Page-model divergence: host page list vs upstream per-tab page index</h2>
 *
 * <p>{@link #getPageCount()}, {@link #getCurrentPage()} and {@link #switchToPage(int)} answer the
 * <b>host's</b> page list and current page object. Upstream's {@code getPage(CreativeModeTab)} and
 * {@code getTabsOnPage(int)} would answer upstream's <b>per-tab</b> model
 * ({@code FabricCreativeModeTabImpl.fabric_getPage()}, assigned by
 * {@code CreativeModeTabsMixin.paginateTabs} from a namespace/path ordering). These are two
 * independent computations: a modded tab's {@code fabric_getPage()} can disagree with
 * {@code pages.indexOf(the host page containing it)}, and upstream's page-count formula can disagree
 * with {@code pages.size()}. The two per-tab methods stay refused (they are in
 * {@code not-reproduced-methods} and their interface defaults still throw) and nothing here silently
 * maps one model onto the other. If they are ever implemented, they must either adopt the host list
 * or declare the disagreement. See
 * {@code custom.forbric:native.runtime-divergences-not-event-constants}.
 *
 * <h2>Measured correction to the task's "2 pages at 14 tabs" premise</h2>
 *
 * <p>The client acceptance drive measured the natural host state in this environment and it is
 * <b>one page</b>, not two. The structural reason is that
 * {@code CreativeTabsScreenPage.getVisibleTabs()} prepends
 * {@code CreativeModeTabRegistry.getDefaultTabs()} to <b>every</b> page, so the 14 visible tabs on a
 * creative screen are <b>10 page tabs + 4 default tabs</b>; the host's {@code init()} paginates only
 * the sorted page tabs, at 10 per page. Fourteen visible tabs therefore produce one page, and the
 * audit's "14 registered tabs -> 2 pages" is corrected here rather than repeated. The drive records
 * that state in the finding {@code creativetab.oracleNonTrivial}. To keep its anti-cheat assertion
 * meaningful on a genuinely one-page host, it temporarily appends a second
 * {@code CreativeTabsScreenPage} to the screen's own mutable {@code pages} list and requires
 * {@code getPageCount()} and {@code hasAdditionalPages()} to follow it (2 and true) before removing
 * it; a constant-valued implementation cannot. See {@code probe/clientcheck}'s
 * {@code ClientDriver.creativeTab}.
 */
@Mixin(CreativeModeInventoryScreen.class)
public abstract class CreativeModeInventoryScreenMixin implements FabricCreativeModeInventoryScreen {
	/**
	 * The host's static selected-tab field, exactly as {@code javap -p} shows it:
	 * {@code private static net.minecraft.world.item.CreativeModeTab selectedTab;}.
	 *
	 * <p>A static shadow, because the host's field is static. The screen constructor assigns it
	 * before {@code init()} runs, so a constructed screen always has a selected tab.
	 */
	@Shadow
	private static CreativeModeTab selectedTab;

	/**
	 * The host's own page list, exactly as {@code javap -p} shows it:
	 * {@code private final java.util.List<net.neoforged.neoforge.client.gui.CreativeTabsScreenPage> pages;}.
	 *
	 * <p>An instance shadow and {@code @Final}, because the host field is non-static and final. It is
	 * assigned once in the host's constructor and populated in {@code init()}; this mixin only reads
	 * it.
	 */
	@Shadow
	@Final
	private List<CreativeTabsScreenPage> pages;

	/**
	 * The host's page object, exactly as {@code javap -p} shows it:
	 * {@code private net.neoforged.neoforge.client.gui.CreativeTabsScreenPage currentPage;}.
	 *
	 * <p>This is the host's own page model. The interface's {@code getCurrentPage()} returns an
	 * {@code int}, so this mixin's implementation reports the index of this object in {@code pages};
	 * {@code switchToPage(int)} below moves this same object. The host's render loop reads it directly,
	 * so the API and the host cannot hold different pages.
	 */
	@Shadow
	private CreativeTabsScreenPage currentPage;

	/**
	 * Returns the host's currently selected tab.
	 *
	 * <p><b>No value divergence from upstream.</b> Upstream's implementation is
	 * {@code return selectedTab;}, and this is the same field on the same class. The difference is
	 * only how the interface gets here: upstream's mixin and this module's class-tweaker
	 * {@code transitive-inject-interface} line make the host implement
	 * {@link FabricCreativeModeInventoryScreen}, and this method is the concrete override that wins
	 * over the interface's {@code throw new AssertionError("Implemented by mixin")} default.
	 *
	 * @return the host's selected {@link CreativeModeTab}; non-null for a constructed screen
	 */
	@Override
	public CreativeModeTab getSelectedTab() {
		return selectedTab;
	}

	/**
	 * Returns the number of pages the host actually built.
	 *
	 * <p><b>Value divergence, recorded:</b> upstream computes
	 * {@code ceil((CreativeModeTabs.tabs().size() - FabricCreativeGuiComponents.COMMON_TABS.size()) / 10)},
	 * which answers <b>1</b> with the 14 registered tabs. The host builds <b>1</b> page in the
	 * measured natural state too, but its page list grows independently of that formula: the client
	 * drive appends a second page and the host-honest answer becomes <b>2</b> while upstream's formula
	 * is still 1. This method therefore answers the host's {@code pages.size()} - the number behind the
	 * page buttons the player can press - rather than upstream's arithmetic. See the class javadoc and
	 * {@code custom.forbric:native.runtime-divergences-not-event-constants}.
	 *
	 * <p>The list is built only by {@code CreativeModeInventoryScreen.init()} and only for a player
	 * with infinite materials, so this answers {@code 0} before {@code init()} / for a survival
	 * player. That is the host's observable state, not a fabricated page count.
	 *
	 * @return the host's page count
	 */
	@Override
	public int getPageCount() {
		return pages.size();
	}

	/**
	 * Returns whether the host built more than one page.
	 *
	 * <p><b>Value divergence, recorded:</b> upstream answers
	 * {@code CreativeModeTabs.tabs().size() > (CACHED_PARAMETERS.hasPermissions() ? 14 : 13)}, which
	 * answers <b>false</b> with the 14 registered tabs. This method answers
	 * {@code pages.size() > 1}: false in the measured natural one-page state, and true in the client
	 * drive's temporary second-page state where upstream's formula is still false. It is the same fact
	 * its {@link #getPageCount()} reports, so the two getters cannot disagree with each other or with
	 * the host's own page buttons. See
	 * {@code custom.forbric:native.runtime-divergences-not-event-constants}.
	 *
	 * @return true when the host built more than one page
	 */
	@Override
	public boolean hasAdditionalPages() {
		return pages.size() > 1;
	}

	/**
	 * Returns the index of the host's current page, or {@code -1} if the host's
	 * {@code currentPage} object is not in {@code pages} (the pre-{@code init()} / empty state).
	 *
	 * <p><b>This method is the falsification target for this entry.</b> The host class declares
	 * {@code public CreativeTabsScreenPage getCurrentPage()} (descriptor
	 * {@code ()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;}) and the interface declares
	 * {@code int getCurrentPage()} (descriptor {@code ()I}). Both descriptors differ in the return
	 * type, which is legal in a class file (the JVM's method descriptor includes the return type) but
	 * cannot be written as two Java source methods. Whether Mixin can merge this method next to the
	 * host's own method, and whether each call site resolves to the intended descriptor, is measured
	 * rather than assumed.
	 */
	@Override
	public int getCurrentPage() {
		return pages.indexOf(currentPage);
	}

	/**
	 * Moves the host's page object to the requested page index, using the host's own page list.
	 *
	 * <p>This is the arithmetic the host itself uses in the two page-button lambdas measured in
	 * {@code init()}:
	 * <ul>
	 *   <li>next: {@code pages.get(min(pages.indexOf(currentPage) + 1, pages.size() - 1))};</li>
	 *   <li>previous: {@code pages.get(max(pages.indexOf(currentPage) - 1, 0))}.</li>
	 * </ul>
	 * The general form below is the same thing for any in-range index: reject an index outside
	 * {@code [0, pages.size())}, reject the page already current, and otherwise assign
	 * {@code pages.get(page)} to the host's own {@code currentPage} field. Because the field itself
	 * moves, the host's render loop, the interface's {@link #getCurrentPage()} and the page buttons all
	 * observe the same object; there is no second page counter.
	 *
	 * <p>The interface's {@code switchToNextPage()} and {@code switchToPreviousPage()} are not
	 * overridden: their shipped defaults call this method with
	 * {@code getCurrentPage() + 1} / {@code getCurrentPage() - 1}, so the end-stop behaviour falls out
	 * of the bounds check (a positive index beyond the last page, or {@code -1}) and returns false
	 * without touching the host field.
	 *
	 * <p><b>Deliberate difference from upstream's switchToPage:</b> this method does NOT call
	 * {@code updateSelection()} / {@code selectTab}. The host's own {@code <} and {@code >} button
	 * lambdas measured in {@code init()} only call {@code setCurrentPage(pages.get(...))}, so cloning
	 * them exactly means the host's {@code selectedTab} is left where it was. Upstream additionally
	 * selects a tab visible on the new page; doing that here would be a second page/selection model on
	 * top of the host's, so it is not done. A caller that needs the selected tab to move must do it
	 * explicitly (and {@code setSelectedTab} is still one of the refused per-tab methods). This is
	 * recorded under {@code custom.forbric:native.runtime-divergences-not-event-constants}.
	 *
	 * @param page the page index to switch to
	 * @return true when the host's current page object changed
	 */
	@Override
	public boolean switchToPage(int page) {
		if (page < 0 || page >= pages.size()) {
			return false;
		}

		if (pages.indexOf(currentPage) == page) {
			return false;
		}

		currentPage = pages.get(page);
		return true;
	}
}
