package dev.toolkit.mixin;

import dev.toolkit.client.rules.XrayFilter;
import dev.toolkit.core.rules.RuleFlags;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * X-ray, as a normal NeoForge mixin, gated at runtime by
 * {@link RuleFlags#xray()}.
 *
 * <p>The chunk compiler consumes {@code getRenderShape() == MODEL}; returning
 * INVISIBLE for non-kept blocks removes them from the compiled mesh. Returning
 * {@code false} from {@code isSolidRender()} stops those blocks from culling the
 * faces of the ores that remain, so the ores are actually visible. Nothing here
 * changes block data, collision or the server.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class BlockStateBaseMixin {

    @Inject(method = "getRenderShape", at = @At("HEAD"), cancellable = true)
    private void toolkit$xrayShape(CallbackInfoReturnable<RenderShape> callback) {
        if (!RuleFlags.xray()) {
            return;
        }
        BlockState state = (BlockState) (Object) this;
        if (!XrayFilter.keep(state.getBlock())) {
            callback.setReturnValue(RenderShape.INVISIBLE);
        }
    }

    @Inject(method = "isSolidRender", at = @At("HEAD"), cancellable = true)
    private void toolkit$xrayOcclusion(CallbackInfoReturnable<Boolean> callback) {
        if (RuleFlags.xray()) {
            callback.setReturnValue(false);
        }
    }
}
