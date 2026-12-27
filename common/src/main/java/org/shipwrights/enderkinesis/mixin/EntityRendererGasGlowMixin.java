package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import org.shipwrights.enderkinesis.client.GasGlowDriver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(EntityRenderer.class)
public abstract class EntityRendererGasGlowMixin {

    @ModifyReturnValue(method = "getPackedLightCoords", at = @At("RETURN"))
    private int enderkinesis$shipGasGlow(int packedLight, Entity entity, float partialTick) {
        return GasGlowDriver.withShipGlow(packedLight, entity, partialTick);
    }
}
