package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.shipwrights.enderkinesis.spell.GasGlow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Vanilla meshing, entities, block entities and particles read block light here; Sodium meshing uses WorldSliceGasGlowMixin. */
@Mixin(LightEngine.class)
public abstract class BlockLightEngineGasGlowMixin {

    @Shadow
    @Final
    protected LightChunkGetter chunkSource;

    @Inject(method = "getLightValue(Lnet/minecraft/core/BlockPos;)I", at = @At("RETURN"), cancellable = true)
    private void enderkinesis$gasGlow(BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (GasGlow.gasGlowEmpty() || !(((Object) this) instanceof BlockLightEngine)) return;
        // The integrated server shares this class; its light must stay vanilla for spawns and growth.
        if (chunkSource == null || !(chunkSource.getLevel() instanceof Level level) || !level.isClientSide()) return;
        int glow = GasGlow.gasGlowAt(pos.getX(), pos.getY(), pos.getZ());
        if (glow > cir.getReturnValueI()) cir.setReturnValue(glow);
    }
}
