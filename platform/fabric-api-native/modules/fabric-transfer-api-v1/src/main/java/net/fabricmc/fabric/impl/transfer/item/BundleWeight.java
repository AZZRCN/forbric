package net.fabricmc.fabric.impl.transfer.item;

import java.util.List;
import com.mojang.serialization.DataResult;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.item.component.Bees;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import org.apache.commons.lang3.math.Fraction;

/**
 * The weight of one item inside a bundle.
 *
 * <p>Upstream reaches this through a {@code @Invoker} mixin: {@code BundleContents.getWeight(ItemInstance)}
 * is {@code private static} in deployed 26.2 and cannot be called from outside the class. This is a
 * re-derivation of that method from the deployed source
 * ({@code net/minecraft/world/item/component/BundleContents.java} in the patched tree), not an
 * approximation:
 *
 * <pre>
 * private static DataResult&lt;Fraction&gt; getWeight(ItemInstance item) {
 *     BundleContents bundle = item.get(DataComponents.BUNDLE_CONTENTS);
 *     if (bundle != null) {
 *         return bundle.weight().map(nestedWeight -&gt; nestedWeight.add(BUNDLE_IN_BUNDLE_WEIGHT));
 *     }
 *     List&lt;BeehiveBlockEntity.Occupant&gt; bees = item.getOrDefault(DataComponents.BEES, Bees.EMPTY).bees();
 *     return !bees.isEmpty() ? BEEHIVE_WEIGHT : DataResult.success(Fraction.getFraction(1, item.getMaxStackSize()));
 * }
 * </pre>
 *
 * <p>Every input is public API and both constants are the class's own literals
 * ({@code BUNDLE_IN_BUNDLE_WEIGHT = Fraction.getFraction(1, 16)}, {@code BEEHIVE_WEIGHT = Success(ONE)}).
 * If a future Minecraft changes the rule, this method and upstream's diverge from each other; that is
 * why the rule is written here, next to the evidence, instead of being hidden behind a call.
 */
public final class BundleWeight {
	private static final Fraction BUNDLE_IN_BUNDLE_WEIGHT = Fraction.getFraction(1, 16);
	private static final DataResult<Fraction> BEEHIVE_WEIGHT = DataResult.success(Fraction.ONE);

	private BundleWeight() {
	}

	public static DataResult<Fraction> getWeight(ItemInstance item) {
		BundleContents bundle = item.get(DataComponents.BUNDLE_CONTENTS);

		if (bundle != null) {
			return bundle.weight().map(nestedWeight -> nestedWeight.add(BUNDLE_IN_BUNDLE_WEIGHT));
		}

		List<BeehiveBlockEntity.Occupant> bees = item.getOrDefault(DataComponents.BEES, Bees.EMPTY).bees();
		return !bees.isEmpty() ? BEEHIVE_WEIGHT : DataResult.success(Fraction.getFraction(1, item.getMaxStackSize()));
	}
}
