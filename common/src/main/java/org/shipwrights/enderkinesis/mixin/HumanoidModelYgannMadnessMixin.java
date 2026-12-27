package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.model.HumanoidModel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.shipwrights.enderkinesis.client.YgannMadnessSignsKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Targets {@code HumanoidModel}, so sleeves and armour, which copy the arms later, follow the twitch. */
@Mixin(HumanoidModel.class)
public abstract class HumanoidModelYgannMadnessMixin {

    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V", at = @At("TAIL"))
    private void enderkinesis$ygannMadnessPose(LivingEntity entity, float limbSwing, float limbSwingAmount, float ageInTicks,
                                               float netHeadYaw, float headPitch, CallbackInfo ci) {
        if (entity instanceof Player player) YgannMadnessSignsKt.poseYgannMadness((HumanoidModel<?>) (Object) this, player, ageInTicks);
    }
}
