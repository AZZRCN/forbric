package net.fabricmc.fabric.impl.recipe.ingredient;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.neoforged.neoforge.common.crafting.IngredientType;

import net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredient;
import net.fabricmc.fabric.api.recipe.v1.ingredient.CustomIngredientSerializer;

/**
 * Bridges a Fabric {@link CustomIngredientSerializer} to the NeoForge {@link IngredientType} that
 * {@link CustomIngredient#getType()} has to answer with.
 *
 * <h2>Why this is a rename rather than a new format</h2>
 * {@code IngredientType} is a record of exactly two codecs:
 *
 * <pre>
 *   public record IngredientType&lt;T extends ICustomIngredient&gt;(
 *           MapCodec&lt;T&gt; codec, StreamCodec&lt;? super RegistryFriendlyByteBuf, T&gt; streamCodec)
 * </pre>
 *
 * and {@link CustomIngredientSerializer} supplies exactly those two, under different names:
 * {@code getCodec()} and {@code getStreamCodec()}. So the type handed to NeoForge serializes with
 * Fabric's own codec - the JSON shape a Fabric mod's recipes already use, and the same stream codec
 * its client already understands. Nothing is re-encoded, and no Forbric-invented format exists.
 *
 * <h2>Why the instances are cached</h2>
 * NeoForge compares ingredient types, and it is reasonable for it to compare by identity. Building a
 * fresh {@code IngredientType} per call would make one serializer answer with many unequal type
 * objects, so one is built per serializer and kept.
 *
 * <p>Registered serializers are unique by identifier ({@code CustomIngredientSerializer.register}
 * refuses a duplicate), which is what makes the map's key meaningful.
 */
public final class CustomIngredientTypes {

	private static final Map<CustomIngredientSerializer<?>, IngredientType<?>> BY_SERIALIZER =
			new ConcurrentHashMap<>();

	private CustomIngredientTypes() {
	}

	/** The {@link IngredientType} for one serializer, built once and reused. */
	public static IngredientType<?> of(CustomIngredientSerializer<?> serializer) {
		return BY_SERIALIZER.computeIfAbsent(serializer, CustomIngredientTypes::build);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static IngredientType<?> build(CustomIngredientSerializer<?> serializer) {
		// The two-argument constructor, NOT the MapCodec-only one: the stream codec is what carries
		// this ingredient through recipe synchronization, and dropping it would silently narrow the
		// contract to "works in single player".
		//
		// The raw type is deliberate and local. The wildcard in CustomIngredientSerializer<?> cannot
		// be captured into IngredientType<T> from a static helper without either a raw cast or a
		// recursive generic method, and this is the honest form: the two values really are that
		// serializer's own codec and stream codec, for its own T.
		CustomIngredientSerializer raw = serializer;
		return new IngredientType(raw.getCodec(), raw.getStreamCodec());
	}

	/**
	 * The Fabric custom ingredient inside a NeoForge {@code Ingredient}, or {@code null} when that
	 * ingredient is not one of ours.
	 *
	 * <h2>Why a null-returning conversion instead of a cast</h2>
	 * On this host {@code Ingredient} already carries NeoForge's {@code getCustomIngredient()}
	 * returning {@code ICustomIngredient}, and the class's own method wins over the injected
	 * interface's {@code CustomIngredient getCustomIngredient()} - so every call site in this module
	 * now sees the wider type. Casting would be the short fix and the wrong one: a NeoForge-native
	 * custom ingredient is a perfectly valid {@code ICustomIngredient} that is <b>not</b> a Fabric
	 * custom ingredient, and a cast turns "this is not mine" into a {@code ClassCastException}.
	 *
	 * <p>{@code null} is the answer the rest of this module already understands: it is exactly what
	 * upstream's accessor returns for a non-custom ingredient, {@code shouldEncodeFallback(null)}
	 * answers {@code true}, and the ingredient is then encoded with the plain vanilla codec. That is
	 * the same bytes a NeoForge-native ingredient would have produced anyway.
	 */
	@org.jspecify.annotations.Nullable
	public static CustomIngredient customOrNull(
			net.neoforged.neoforge.common.crafting.@org.jspecify.annotations.Nullable ICustomIngredient candidate) {
		return candidate instanceof CustomIngredient custom ? custom : null;
	}

	/** How many distinct serializer -&gt; type mappings exist, for the module's own guards. */
	public static int size() {
		return BY_SERIALIZER.size();
	}
}
