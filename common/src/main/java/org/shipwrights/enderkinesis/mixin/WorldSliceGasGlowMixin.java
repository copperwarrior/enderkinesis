package org.shipwrights.enderkinesis.mixin;

import me.jellysquid.mods.sodium.client.world.WorldSlice;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import org.shipwrights.enderkinesis.spell.GasGlow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Sodium and Embeddium LightDataAccess read light from the slice copy, not from the light engine. */
@Mixin(value = WorldSlice.class, remap = false)
public abstract class WorldSliceGasGlowMixin {

    @Inject(
        method = "getBrightness(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/BlockPos;)I",
        at = @At("RETURN"),
        cancellable = true,
        // 0: a missed name mapping on Embeddium must not stop the launch.
        require = 0,
        remap = true
    )
    private void enderkinesis$gasGlow(LightLayer layer, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (layer != LightLayer.BLOCK || GasGlow.gasGlowEmpty()) return;
        int glow = GasGlow.gasGlowAt(pos.getX(), pos.getY(), pos.getZ());
        if (glow > cir.getReturnValueI()) cir.setReturnValue(glow);
    }
}
