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

package net.fabricmc.fabric.mixin.client.rendering;

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.client.renderer.OrderedSubmitNodeCollector;

import net.fabricmc.fabric.api.client.rendering.v1.FabricOrderedSubmitNodeCollector;

/**
 * Makes {@code OrderedSubmitNodeCollector} a {@code FabricOrderedSubmitNodeCollector}.
 *
 * <p><b>This mixin is new, and it exists because a measurement said the class tweaker alone is not
 * enough on this host.</b> Upstream reaches this declaration two ways: its own
 * {@code fabric-rendering-v1.classtweaker} carries
 * {@code transitive-inject-interface net/minecraft/client/renderer/OrderedSubmitNodeCollector
 * net/fabricmc/fabric/api/client/rendering/v1/FabricOrderedSubmitNodeCollector}, and
 * {@link FabricOrderedSubmitNodeCollector}'s own javadoc says the interface is "automatically
 * implemented on all render pipelines via <b>Mixin</b> and interface injection".
 *
 * <p>Measured on the deployed host, the injection half does not arrive:
 * Forbric's {@code InterfaceInjectionIndex} logs the directive as applied and reports
 * {@code net/minecraft/client/renderer/OrderedSubmitNodeCollector now implements 3 interface(s)
 * (2 from a class tweaker)}, and yet when {@code RenderingBridgeGuard.verifyClassTweakerArmed()}
 * asks the LOADED class - {@code FabricOrderedSubmitNodeCollector.class.isAssignableFrom(
 * OrderedSubmitNodeCollector.class)} - the answer is {@code false}, while the same question is
 * {@code true} for 29 of this module's other 29 directives. A mod calling
 * {@code ((FabricOrderedSubmitNodeCollector) collector).submitCustom(...)} is therefore a
 * {@code ClassCastException} on this host.
 *
 * <p>The sibling native module {@code fabric-renderer-api-v1} already answers this in the form the
 * javadoc names: it ships
 * {@code net.fabricmc.fabric.mixin.client.renderer.submit.OrderedSubmitNodeCollectorMixin}, an empty
 * {@code @Mixin(OrderedSubmitNodeCollector.class)} interface that extends ITS
 * {@code FabricOrderedSubmitNodeCollector}. This is the same declaration for this module's interface.
 * Nothing is approximated: adding an interface to a class is exactly what the Fabric API promises,
 * and Mixin is one of the two mechanisms the API documents for it.
 *
 * <p>It is reported to the platform workstream as a finding in its own right -
 * {@code platform/bootstrap}'s interface-injection index reports success for a directive whose effect
 * is not observable on the loaded class - and it is named in this module's
 * {@code custom.forbric:native} block.
 */
@Mixin(OrderedSubmitNodeCollector.class)
interface OrderedSubmitNodeCollectorMixin extends FabricOrderedSubmitNodeCollector {
}
