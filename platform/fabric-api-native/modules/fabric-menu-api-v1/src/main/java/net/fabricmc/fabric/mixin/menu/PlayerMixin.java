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
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;

import net.fabricmc.fabric.impl.menu.PlayerAccessor;

/**
 * Makes the player's open menu readable from this module's mixins.
 *
 * <h2>Why an accessor mixin and not a {@code @Shadow}</h2>
 *
 * <p>{@code containerMenu} is declared by {@code net.minecraft.world.entity.player.Player}, and a
 * {@code @Shadow} in a mixin whose target is {@code ServerPlayer} cannot find it: Mixin looks in the
 * <b>target class</b> only. That is not a guess — this module's first version shipped
 * {@code @Shadow public AbstractContainerMenu containerMenu} in {@code ServerPlayerMixin} and the
 * launch failed with
 *
 * <pre>
 *   InvalidMixinException: @Shadow field containerMenu was not located in the target class
 *   net.minecraft.server.level.ServerPlayer. No refMap loaded.
 * </pre>
 *
 * <p>The accessor is applied to {@code Player} itself rather than to {@code ServerPlayer}, which is
 * the part that matters: {@code ServerPlayer} is <b>final</b> in the deployed jar and the
 * class-tweaker's {@code extendable} line only lifts that for {@code MenuType}, so no interface may
 * be mixed into it. {@code Player} is open, so the accessor lands where the field is declared and is
 * inherited by every subclass — including the one this module actually injects into.
 *
 * <p>It carries no behaviour and changes no bytecode: one {@code getfield} on a field the host
 * already reads and writes at the same call sites.
 */
@Mixin(Player.class)
public abstract class PlayerMixin implements PlayerAccessor {
	@Accessor("containerMenu")
	public abstract AbstractContainerMenu forbric_getContainerMenu();
}
