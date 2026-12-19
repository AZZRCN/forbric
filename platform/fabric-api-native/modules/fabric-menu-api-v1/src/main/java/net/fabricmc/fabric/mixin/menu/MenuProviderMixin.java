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

package net.fabricmc.fabric.mixin.menu;

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.world.MenuProvider;

import net.fabricmc.fabric.api.menu.v1.FabricMenuProvider;

/**
 * Interface injection: {@code MenuProvider} becomes a {@code FabricMenuProvider}, so
 * {@code factory instanceof FabricMenuProvider} and a cast to it both work on any host
 * {@code MenuProvider} — exactly as upstream does it.
 *
 * <h2>The second declaration, and why it is here rather than an oversight</h2>
 *
 * <p><b>This is this module's one conflicting-default-method resolution, and it is the same shape
 * as {@code fabric-item-api-v1}'s two.</b> The deployed
 * {@code net.minecraft.world.MenuProvider} is declared
 * <pre>
 *   public interface MenuProvider extends MenuConstructor, IMenuProviderExtension
 * </pre>
 * and NeoForge's {@code net.neoforged.neoforge.common.extensions.IMenuProviderExtension} declares
 * <pre>
 *   default boolean shouldTriggerClientSideContainerClosingOnOpen()
 * </pre>
 * — <b>the same concept, the same moment and, in substance, the same default</b> as Fabric's
 * {@code FabricMenuProvider.shouldCloseCurrentScreen()}. Injecting {@code FabricMenuProvider} into
 * {@code MenuProvider} would leave the interface with two unrelated maximally-specific defaults,
 * which is not a warning: the first call throws {@code IncompatibleClassChangeError}, the class
 * still loads, and {@code ContractCheck}'s computed census is what catches it.
 *
 * <p>A concrete declaration on the target itself resolves it, and the only way an interface can
 * carry one is a mixin default — which is what the method below is. It does <b>not</b> change any
 * answer the host already gave: it asks the same object the same question, and
 * {@code FabricMenuProvider.shouldCloseCurrentScreen()} defaults to {@code true}, which is what
 * {@code IMenuProviderExtension.shouldTriggerClientSideContainerClosingOnOpen()} returns too.
 * A provider that implements neither Fabric interface is unaffected; a provider that overrides
 * either one is asked. This is the host's own hook bridged to Fabric's, which is why upstream's
 * {@code @Redirect} on {@code ServerPlayer.closeContainer} becomes <b>unnecessary</b> rather than
 * retargeted — see {@code ServerPlayerMixin}.
 */
@Mixin(MenuProvider.class)
public interface MenuProviderMixin extends FabricMenuProvider {
	/**
	 * {@return whether the server should send the close-screen packet when opening the screen}
	 *
	 * <p>The host's name for Fabric's {@code shouldCloseCurrentScreen()}, on the host's own method.
	 * The default is {@code true} in both, because the interface this mixin injects is what supplies
	 * the answer and its default is {@code true}; declaring the method concretely is what makes the
	 * JVM choose it over {@code IMenuProviderExtension}'s, rather than refusing to choose at all.
	 *
	 * <p><b>Not annotated {@code @Override} on purpose</b>, and that is not sloppiness:
	 * {@code FabricMenuProvider} does not declare this method, and javac compiles this interface
	 * against the <b>unmodified</b> {@code MenuProvider}, which does not inherit it either — NeoForge's
	 * {@code IMenuProviderExtension} is what declares it, and it is on the compile class path, but
	 * the module's own source tree does not extend it. At runtime the method overrides
	 * {@code IMenuProviderExtension}'s default, which is the whole point; the annotation would be a
	 * claim javac cannot check and would reject.
	 */
	@SuppressWarnings("unused")
	default boolean shouldTriggerClientSideContainerClosingOnOpen() {
		return shouldCloseCurrentScreen();
	}
}
