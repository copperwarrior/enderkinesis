package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.world.entity.LivingEntity;
import org.shipwrights.enderkinesis.client.BroomstickPose;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// PlayerModel calls this first and then copies the limbs to the sleeves and pants, so the pose reaches them too.
@Mixin(HumanoidModel.class)
public abstract class HumanoidModelBroomstickPoseMixin {
    @Shadow @Final public ModelPart head;
    @Shadow @Final public ModelPart hat;
    @Unique private boolean enderkinesis$headRolled;

    // Vanilla never sets the head's roll, and all players share one model.
    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V", at = @At("HEAD"))
    private void enderkinesis$clearHeadRoll(LivingEntity entity, float limbSwing, float limbSwingAmount, float ageInTicks,
                                            float netHeadYaw, float headPitch, CallbackInfo ci) {
        if (!enderkinesis$headRolled) return;
        enderkinesis$headRolled = false;
        head.zRot = 0f;
        hat.zRot = 0f;
    }

    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V", at = @At("TAIL"))
    private void enderkinesis$broomstickPose(LivingEntity entity, float limbSwing, float limbSwingAmount, float ageInTicks,
                                             float netHeadYaw, float headPitch, CallbackInfo ci) {
        enderkinesis$headRolled = BroomstickPose.apply((HumanoidModel<?>) (Object) this, entity, ageInTicks);
    }
}
