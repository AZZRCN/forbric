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

package net.fabricmc.fabric.mixin.item;

import java.util.List;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentInitializers;

import net.fabricmc.fabric.impl.item.DefaultItemComponentImpl;

/**
 * The {@link java.lang.ScopedValue} binding that carries the {@code HolderLookup.Provider} from the
 * registry pass to the anonymous {@code PendingComponents} that applies it.
 *
 * <p>Upstream binds it around {@code createInitializerForRegistry}. That method's second parameter is
 * {@code DataComponentInitializers$PendingComponentBuilders}, which is <b>private</b> in the deployed
 * jar, so no source compiled against that jar can name the method's signature - a {@code @WrapMethod}
 * handler has to repeat it exactly. This one is bound around {@code build(HolderLookup$Provider)}
 * instead, whose signature is entirely public, and that is <b>strictly wider and equally correct</b>:
 * {@code javap -p -c} on the deployed jar shows {@code createInitializerForRegistry} and the method
 * reference {@code lambda$build$2} that stands in for it are both reached only from inside
 * {@code build}, so the value is bound for every execution of the original body. A {@code ScopedValue}
 * is still a {@code ScopedValue}: it is not a global, it cannot leak past {@code build}'s return, and
 * it is not visible on any other thread.
 */
@Mixin(DataComponentInitializers.class)
public abstract class DataComponentInitializersMixin {
	@WrapMethod(method = "build")
	private List<DataComponentInitializers.PendingComponents<?>> captureLookup(HolderLookup.Provider context, Operation<List<DataComponentInitializers.PendingComponents<?>>> original) {
		return ScopedValue.where(DefaultItemComponentImpl.LOOKUP_PROVIDER_SCOPED_VALUE, context).call(() -> original.call(context));
	}
}
