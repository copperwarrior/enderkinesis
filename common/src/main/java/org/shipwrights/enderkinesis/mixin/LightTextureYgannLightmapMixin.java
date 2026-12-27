package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.client.renderer.LightTexture;
import org.shipwrights.enderkinesis.dimension.YgannAbyss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Ygann keeps the End effects for its sky, but not the End lightmap: the forced branch lifts every cell 25 %
 * toward white and drops the sky term, so the dimension's ambient_light had almost no visible effect.
 */
@Mixin(LightTexture.class)
public abstract class LightTextureYgannLightmapMixin {

    @WrapOperation(
        method = "updateLightTexture",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/DimensionSpecialEffects;forceBrightLightmap()Z"
        )
    )
    private boolean enderkinesis$ygannNormalLightmap(DimensionSpecialEffects effects, Operation<Boolean> original) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level != null && level.dimension() == YgannAbyss.INSTANCE.getLEVEL_KEY()) return false;
        return original.call(effects);
    }
}
