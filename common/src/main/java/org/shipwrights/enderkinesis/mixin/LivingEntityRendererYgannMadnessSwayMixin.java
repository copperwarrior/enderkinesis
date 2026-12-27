package org.shipwrights.enderkinesis.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import org.shipwrights.enderkinesis.client.YgannMadnessSignsKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** At the tail the pose is in the body frame with its origin at the feet, so a Z roll sways about the feet. */
@Mixin(LivingEntityRenderer.class)
public abstract class LivingEntityRendererYgannMadnessSwayMixin {

    @Inject(method = "setupRotations", at = @At("TAIL"))
    private void enderkinesis$ygannMadnessSway(LivingEntity entity, PoseStack pose, float ageInTicks, float rotationYaw,
                                               float partialTick, CallbackInfo ci) {
        YgannMadnessSignsKt.swayYgannMadness(entity, pose, ageInTicks, partialTick);
    }
}
