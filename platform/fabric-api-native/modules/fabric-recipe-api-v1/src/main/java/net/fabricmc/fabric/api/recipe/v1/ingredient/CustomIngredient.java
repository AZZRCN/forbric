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

package net.fabricmc.fabric.api.recipe.v1.ingredient;

import java.util.stream.Stream;

import org.jetbrains.annotations.ApiStatus;

import net.minecraft.core.Holder;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.display.SlotDisplay;

import net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientImpl;

/**
 * Interface that modders can implement to create new behaviors for {@link Ingredient}s.
 *
 * <p>This is not directly implemented on vanilla {@link Ingredient}s, but conversions are possible:
 * <ul>
 *     <li>{@link #toVanilla()} converts a custom ingredient to a vanilla {@link Ingredient}.</li>
 *     <li>{@link FabricIngredient} can be used to check if a vanilla {@link Ingredient} is custom,
 *     and retrieve the custom ingredient in that case.</li>
 * </ul>
 *
 * <p>The format for custom ingredients is as follows:
 * <pre>{@code
 * {
 *     "fabric:type": "<identifier of the serializer>",
 *     // extra ingredient data, dependent on the serializer
 * }
 * }</pre>
 *
 * <p>Implementors of this interface are strongly encouraged to also implement
 * {@link Object#equals(Object)} and {@link Object#hashCode()}.
 *
 * <h2>Forbric divergence, stated: this interface extends NeoForge's {@code ICustomIngredient}</h2>
 * Upstream declares {@code CustomIngredient} standalone. That cannot work here, and the reason is a
 * NAME COLLISION rather than a missing feature: the deployed {@code Ingredient} already declares
 * {@code getCustomIngredient()} returning NeoForge's {@code ICustomIngredient}, while
 * {@link FabricIngredient} declares {@code CustomIngredient getCustomIngredient()} - the same name
 * with an unrelated type, which javac rejects as an incompatible override
 * ({@code getCustomIngredient() in CustomIngredientImpl cannot override getCustomIngredient()};
 * measured 2026-10-23 when this module was first compiled).
 *
 * <p>Making this interface a subtype of {@code ICustomIngredient} makes the override covariant and
 * the collision disappears. The two interfaces are otherwise the same shape: {@code test},
 * {@code items}, {@code display} and {@code toVanilla} already match exactly. The two names that do
 * NOT match are bridged as defaults, and both mappings are exact rather than approximate:
 * <ul>
 *   <li>{@code isSimple()} is {@code !requiresTesting()} - the two are defined as opposites of each
 *       other, so this is a renamed accessor, not a judgement call;</li>
 *   <li>{@code getType()} is built from this ingredient's own serializer: NeoForge's
 *       {@code IngredientType} is a record holding a {@code MapCodec} and a {@code StreamCodec}, and
 *       {@link CustomIngredientSerializer} supplies exactly those two ({@code getCodec()} and
 *       {@code getStreamCodec()}). Serialization therefore keeps going through Fabric's codec -
 *       nothing is re-encoded and no new format is invented. Instances are cached per serializer by
 *       {@code CustomIngredientTypes} so one serializer always answers the same
 *       {@code IngredientType}.</li>
 * </ul>
 *
 * @see CustomIngredientSerializer
 */
public interface CustomIngredient extends net.neoforged.neoforge.common.crafting.ICustomIngredient {
	/**
	 * Checks if a stack matches this ingredient.
	 * The stack <strong>must not</strong> be modified in any way.
	 *
	 * @param stack the stack to test
	 * @return {@code true} if the stack matches this ingredient, {@code false} otherwise
	 */
	boolean test(ItemStack stack);

	/**
	 * {@return the list of stacks that match this ingredient.}
	 *
	 * <p>The following guidelines should be followed for good compatibility:
	 * <ul>
	 *     <li>These stacks are generally used for display purposes, and need not be exhaustive or perfectly accurate.</li>
	 *     <li>An exception is ingredients that {@linkplain #requiresTesting() don't require testing},
	 *     for which it is important that the returned stacks correspond exactly to all the accepted {@link Item}s.</li>
	 *     <li>The ingredient should try to return at least one stack with each accepted {@link Item}.
	 *     This allows mods that inspect the ingredient to figure out which stacks it might accept.</li>
	 * </ul>
	 *
	 * <p>Note: no caching needs to be done by the implementation, this is already handled by the ingredient itself.
	 */
	Stream<Holder<Item>> items();

	/**
	 * Returns whether this ingredient always requires {@linkplain #test direct stack testing}.
	 *
	 * @return {@code false} if this ingredient ignores NBT data when matching stacks, {@code true} otherwise
	 * @see FabricIngredient#requiresTesting()
	 */
	boolean requiresTesting();

	/**
	 * {@return the serializer for this ingredient}
	 *
	 * <p>The serializer must have been registered using {@link CustomIngredientSerializer#register}.
	 */
	CustomIngredientSerializer<?> getSerializer();

	/**
	 * {@inheritDoc}
	 *
	 * <p>NeoForge's name for {@link #requiresTesting()}, with the opposite sense: a simple ingredient
	 * is one that does <b>not</b> require direct stack testing. Nothing is decided here - the two
	 * accessors are each other's negation by definition.
	 */
	@Override
	default boolean isSimple() {
		return !requiresTesting();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Built from this ingredient's own {@linkplain #getSerializer() serializer}, so the encoding
	 * NeoForge uses is the encoding this ingredient already declares. See
	 * {@code CustomIngredientTypes} for why this is a rename of two codecs rather than a new format.
	 */
	@Override
	default net.neoforged.neoforge.common.crafting.IngredientType<?> getType() {
		return net.fabricmc.fabric.impl.recipe.ingredient.CustomIngredientTypes.of(getSerializer());
	}

	/**
	 * Returns a {@link SlotDisplay} representing this ingredient, this is synced to the client to display in the recipe book.
	 *
	 * @return a {@link SlotDisplay} instance.
	 */
	default SlotDisplay display() {
		// Matches the vanilla logic in Ingredient.display()
		return new SlotDisplay.Composite(items().map(Ingredient::displayForSingleItem).toList());
	}

	/**
	 * {@return a new {@link Ingredient } behaving as defined by this custom ingredient}.
	 */
	@ApiStatus.NonExtendable
	default Ingredient toVanilla() {
		return new CustomIngredientImpl(this);
	}
}
