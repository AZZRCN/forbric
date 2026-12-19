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

/**
 * Fabric client-side extensions to the creative inventory screen.
 *
 * <p><b>This type is shipped, and ARMED for its page-navigation surface on this host.</b> All six
 * no-argument methods - {@code getSelectedTab()}, {@code getPageCount()},
 * {@code hasAdditionalPages()}, {@code getCurrentPage()}, {@code switchToNextPage()} and
 * {@code switchToPreviousPage()} - and {@code switchToPage(int)} are implemented by
 * {@code CreativeModeInventoryScreenMixin} over the host's own {@code selectedTab}, {@code pages}
 * and {@code currentPage} fields, with no injectors. The class tweaker's
 * {@code transitive-inject-interface} line makes {@code CreativeModeInventoryScreen} implement this
 * interface at runtime. The {@code getCurrentPage()I} overload was measured to coexist with the
 * host's {@code getCurrentPage()Lnet/neoforged/neoforge/client/gui/CreativeTabsScreenPage;}; both
 * descriptors are on the loaded class and each call site resolves to its own.
 *
 * <p>The PER-TAB PAGE MODEL remains refused: {@code getTabsOnPage(int)},
 * {@code getPage(CreativeModeTab)} and {@code setSelectedTab(CreativeModeTab)}, plus upstream's
 * {@code FabricCreativeGuiComponents} GUI classes. Those three methods would need upstream's
 * {@code FabricCreativeModeTabImpl.fabric_getPage()} per-tab model, which can disagree with the
 * host's page list that the wired methods use. NeoForge 26.2 has already replaced that pipeline on
 * the same class with its own {@code CreativeTabsScreenPage} pagination. See
 * {@code modules/fabric-creative-tab-api-v1/module.json} and the module's {@code fabric.mod.json}
 * under {@code custom.forbric:native.not-reproduced-methods} and {@code client-refusal} for the
 * measured reasons, and {@code NativeBootstrap} for the runtime notice this module prints.
 */
@NullMarked
package net.fabricmc.fabric.api.client.creativetab.v1;

import org.jspecify.annotations.NullMarked;
